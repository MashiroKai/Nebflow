package nebflow.core.browser

import io.circe.syntax.*
import io.circe.{Json, parser}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * 会话注册表记录。字段与格式同种子插件 `sessions/<name>.json`（port/pid/chromePath/
 * userDataDir/startedAt），两侧读写同一份文件：守护进程与种子脚本共享同一批会话。
 */
final case class BrowserRecord(
  name: String,
  port: Int,
  pid: Option[Long],
  chromePath: String,
  userDataDir: String,
  startedAt: String
):

  def toJson: Json = Json.obj(
    "name" -> name.asJson,
    "port" -> port.asJson,
    "pid" -> pid.asJson,
    "chromePath" -> chromePath.asJson,
    "userDataDir" -> userDataDir.asJson,
    "startedAt" -> startedAt.asJson
  )

/**
 * 守护进程侧常驻浏览器会话管理器（P0 一等工具面的运行期核心）。
 *
 * 机制复用种子 browser-session：有头本机 Chrome + 专用 profile（登录态留存于 profile）+
 * `--remote-debugging-port` CDP 接管 + sessions/<name>.json 注册表。区别在于：CDP 直接由
 * 本 JVM 经 [[CdpConnection]] 驱动，不再每次起 node 子进程。页内定位只认最近一次快照的
 * ref（快照即真相）；ref 失效即显式报错，绝不凭旧引用盲点。
 *
 * 目录约定不变：`$NEBFLOW_BROWSER_USE_HOME`，缺省 `~/.nebflow/browser-use`。
 * 同名会话的生命周期操作（open/close/句柄获取）串行；动作本身在句柄上并发安全。
 */
object BrowserSessions:
  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.browser.session")
  val takeoverRegistry = new BrowserTakeoverRegistry
  private val creator = new ThreadLocal[String]()

  def withCreator[A](owner: Option[String])(body: => A): A =
    owner.foreach(creator.set)
    try body
    finally creator.remove()

  /** 运行期句柄：页面 CDP 连接 + 最近一次快照的 ref → backendDOMNodeId 映射。 */
  final class Handle(val record: BrowserRecord, val page: CdpConnection):
    val refs: AtomicReference[Map[String, Int]] = new AtomicReference(Map.empty[String, Int])

  private val handles = new ConcurrentHashMap[String, Handle]()
  private val tabHandles = new ConcurrentHashMap[(String, String), Handle]()

  /**
   * 页签池内存态（BU P2）：tabId → 最近使用时刻，＋活动签标记。只在内存：引擎重启即失，
   * 下次附着按旧口径重连（同接管/围观「重启后归属全失」口径）；会话 close 时清除。
   */
  private final class PoolState:
    val lastUsed = new ConcurrentHashMap[String, Long]()
    val active = new AtomicReference[Option[String]](None)

  private val pools = new ConcurrentHashMap[String, PoolState]()

  private def poolOf(name: String): PoolState = pools.computeIfAbsent(name, _ => new PoolState)

  private val Utf8 = StandardCharsets.UTF_8

  // 页面状态读数（口径同种子 lib.mjs pageState 的 evaluate 段；纯读，不改页面）。
  private val PageStateJs: String = """(function () {
  var body = document.body ? String(document.body.innerText || '') : '';
  var html = String(document.documentElement ? document.documentElement.innerHTML : '').slice(0, 60000);
  var q = function (s) { return document.querySelector(s); };
  var vis = function (el) { return !!el && (el.offsetParent !== null || el.getClientRects().length > 0); };
  var title = String(document.title || '');
  var markers = [];
  var push = function (c, m) { if (c) markers.push(m); };
  push(!!q('#challenge-form') || !!q('#challenge-running') || /cf-challenge|cdn-cgi\/challenge-platform|__cf_chl/i.test(html), 'cloudflare');
  push(!!q('#px-captcha') || /_pxAppId|px-captcha|captcha-delivery\.com|press.*and.*hold/i.test(html + ' ' + body.slice(0, 6000)), 'perimeterx');
  push(/datadome\.co|ddv1|geo-captcha/i.test(html), 'datadome');
  push(/just a moment|attention required|请稍候|安全检查|确认您是真人|verify you are human|confirm you are a human/i.test(title + ' ' + body.slice(0, 600)), 'challenge-text');
  push(/radware bot manager|we apologize for the inconvenience/i.test(title + ' ' + body), 'radware');
  var hasPassword = Array.prototype.some.call(document.querySelectorAll('input[type=password]'), vis);
  var hasCaptcha = !!q('iframe[src*="captcha"], iframe[src*="recaptcha"], iframe[src*="hcaptcha"], iframe[title*="captcha" i]') || !!q('.g-recaptcha, .h-captcha, [class*="captcha" i]');
  return {url: location.href, docTitle: title, hasPassword: hasPassword, hasCaptcha: hasCaptcha, markers: markers, textLen: body.trim().length};
})()"""

  // ── 路径与注册表 ────────────────────────────────────────────────────

  def homeRoot(): Path =
    sys.env
      .get("NEBFLOW_BROWSER_USE_HOME")
      .filter(_.nonEmpty)
      .map(p => Paths.get(p))
      .getOrElse(Paths.get(System.getProperty("user.home"), ".nebflow", "browser-use"))

  private def sessionFile(home: Path, name: String): Path =
    home.resolve("sessions").resolve(name + ".json")

  def readRecord(home: Path, name: String): Option[BrowserRecord] =
    val f = sessionFile(home, name)
    if !Files.isRegularFile(f) then None
    else
      Try(Files.readString(f, Utf8)).toOption
        .flatMap(parser.parse(_).toOption)
        .map(_.hcursor)
        .flatMap { h =>
          h.get[Int]("port").toOption.map { port =>
            BrowserRecord(
              name = name,
              port = port,
              pid = h.get[Long]("pid").toOption,
              chromePath = h.get[String]("chromePath").getOrElse(""),
              userDataDir = h.get[String]("userDataDir").getOrElse(""),
              startedAt = h.get[String]("startedAt").getOrElse("")
            )
          }
        }

  def writeRecord(home: Path, rec: BrowserRecord): Unit =
    val f = sessionFile(home, rec.name)
    Files.createDirectories(f.getParent)
    Files.writeString(f, rec.toJson.spaces2, Utf8)

  private def deleteRecord(home: Path, name: String): Unit =
    Try(Files.deleteIfExists(sessionFile(home, name)))

  // ── 进程探测 ────────────────────────────────────────────────────────

  def pidAlive(pid: Long): Boolean =
    val h = ProcessHandle.of(pid)
    h.isPresent && h.get.isAlive

  private def commandOf(pid: Long): String =
    val h = ProcessHandle.of(pid)
    if h.isPresent then h.get.info().command().orElse("") else ""

  /**
   * 会话在线 = CDP 端口可达（端口即真相）。本机实测（BU P2 支2 门控 E2E，Edge 158）：
   * Chromium 系浏览器起动后会自重启换主进程——launcher pid 退出、子进程按原命令行接管
   * 同一调试端口；旧 pidAlive 判据因此把活会话误判为死，ensure 随即对同一 profile 重起：
   * 新进程把参数委托给在跑实例后退出，新端口永不绑定，动词恒「30 秒未就绪」。
   * pid 仍作为 close 的 SIGTERM 防误杀护栏保留（那里另有命令行核验），在线判定不再依赖它。
   */
  private def isLive(rec: BrowserRecord): Boolean =
    CdpConnection.cdpAlive(rec.port)

  private def waitUntil(timeoutMs: Long)(cond: => Boolean): Boolean =
    val deadline = System.currentTimeMillis + timeoutMs
    var ok = cond
    while !ok && System.currentTimeMillis < deadline do
      Thread.sleep(250)
      ok = cond
    ok

  // ── 启动 / 附着 / 关闭 ─────────────────────────────────────────────

  def findChrome(): Option[String] =
    BrowserPolicy
      .chromeCandidates(k => sys.env.get(k).filter(_.nonEmpty), System.getProperty("os.name"))
      .find(p => Files.isExecutable(Paths.get(p)))

  /** 启动有头 Chrome（专用 profile，远程调试端口随机）。30 秒内 CDP 不就绪即失败。 */
  private def launch(name: String, home: Path): BrowserRecord =
    val chrome = findChrome().getOrElse(
      throw new IllegalStateException(
        "未找到本机 Chrome/Edge。请设置环境变量 NEBFLOW_BROWSER_USE_CHROME 指向浏览器可执行文件。"
      )
    )
    val profile = home.resolve("profiles").resolve(name)
    Files.createDirectories(profile)
    val port = CdpConnection.freePort()
    val cmd = List(
      chrome,
      s"--user-data-dir=${profile.toString}",
      s"--remote-debugging-port=$port",
      "--no-first-run",
      "--no-default-browser-check",
      "--hide-crash-restore-bubble",
      "--disable-session-crashed-bubble",
      "--window-size=1400,900"
    )
    val pb = new ProcessBuilder(cmd.asJava)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
    val proc = pb.start()
    if !waitUntil(30000L)(CdpConnection.cdpAlive(port)) then
      throw new IllegalStateException(s"Chrome 已启动但 CDP 端口 $port 30 秒内未就绪（pid=${proc.pid()}）。")
    logger.infoSync("browser session launched", "session" -> name, "port" -> port.toString)
    BrowserRecord(name, port, Some(proc.pid()), chrome, profile.toString, Instant.now.toString)

  /** 附着页面目标（末个页面；无则新开）。附着即 enable 所需域，之后动作直接可用。 */
  private def attach(rec: BrowserRecord): Handle =
    val target = CdpConnection
      .pageTargets(rec.port)
      .lastOption
      .orElse(CdpConnection.newPageTarget(rec.port))
      .getOrElse(throw new IllegalStateException("CDP 无可用页面目标"))
    val conn = CdpConnection.connect(target.wsUrl)
    List("Page.enable", "DOM.enable", "Accessibility.enable", "Runtime.enable").foreach(m => conn.send(m))
    val h = new Handle(rec, conn)
    handles.put(rec.name, h)
    // 页签池态顺手记录（纯内存读数，不改附着行为）：附着页即活动签。
    val pool = poolOf(rec.name)
    pool.active.set(Some(target.id))
    pool.lastUsed.put(target.id, System.currentTimeMillis())
    h

  /** 附着指定 target id 的页面目标（页签池路径）：找不到即显式报错——绝不静默换签（防串号）。 */
  private def attachTo(rec: BrowserRecord, tabId: String): Handle =
    val target = CdpConnection
      .pageTargets(rec.port)
      .find(_.id == tabId)
      .getOrElse(
        throw new IllegalArgumentException(
          s"页签 $tabId 不在会话 '${rec.name}' 的页签列表中（可能已被关闭）。先调用 browser_tabs_list 取新列表。"
        )
      )
    val conn = CdpConnection.connect(target.wsUrl)
    List("Page.enable", "DOM.enable", "Accessibility.enable", "Runtime.enable").foreach(m => conn.send(m))
    val h = new Handle(rec, conn)
    handles.put(rec.name, h)
    h

  /** 附着指定 target id 的页面目标（独立 tabHandle 槽）：不覆盖默认句柄，供多窗口围观/接管并发使用。 */
  private def attachTabHandle(rec: BrowserRecord, tabId: String): Handle =
    val target = CdpConnection
      .pageTargets(rec.port)
      .find(_.id == tabId)
      .getOrElse(
        throw new IllegalArgumentException(
          s"页签 $tabId 不在会话 '${rec.name}' 的页签列表中（可能已被关闭）。先调用 browser_tabs_list 取新列表。"
        )
      )
    val conn = CdpConnection.connect(target.wsUrl)
    List("Page.enable", "DOM.enable", "Accessibility.enable", "Runtime.enable").foreach(m => conn.send(m))
    val h = new Handle(rec, conn)
    tabHandles.put((rec.name, tabId), h)
    h

  /** browser 级 CDP 连接上的 Target.closeTarget（短连接，用完即关）。 */
  private def closeTab(port: Int, tabId: String): Unit =
    val wsUrl = CdpConnection.browserWsUrl(port).getOrElse(throw new IllegalStateException("无浏览器级 CDP 目标"))
    val c = CdpConnection.connect(wsUrl)
    try c.send("Target.closeTarget", Json.obj("targetId" -> tabId.asJson))
    finally c.close()

  private def closeHandle(name: String): Unit =
    Option(handles.remove(name)).foreach(h => Try(h.page.close()))

  private def closeTabHandle(name: String, tabId: String): Unit =
    Option(tabHandles.remove((name, tabId))).foreach(h => Try(h.page.close()))

  private def closeTabHandlesForSession(name: String): Unit =
    tabHandles.keys().asScala.filter(_._1 == name).toList.foreach { k =>
      Option(tabHandles.remove(k)).foreach(h => Try(h.page.close()))
    }

  /** 已有在线会话则复用（必要时重连页面），否则启动新浏览器。 */
  def ensure(name: String, home: Path = homeRoot()): Handle =
    readRecord(home, name) match
      case Some(rec) if isLive(rec) =>
        Option(handles.get(name)).filter(h => h.page.isOpen && h.record.port == rec.port) match
          case Some(h) => h
          case None =>
            closeHandle(name)
            attach(rec)
      case _ =>
        closeHandle(name)
        closeTabHandlesForSession(name)
        takeoverRegistry.remove(name)
        val rec = launch(name, home)
        Option(creator.get()).filter(_.nonEmpty).foreach(owner => takeoverRegistry.created(name, owner))
        writeRecord(home, rec)
        attach(rec)

  /** 取既有会话句柄（不启动新浏览器）。daemon 重启后据注册表重连。 */
  def existing(name: String, home: Path = homeRoot()): Handle =
    val rec = readRecord(home, name).getOrElse(
      throw new IllegalStateException(s"浏览器会话 '$name' 不存在。先调用 browser_open 打开它。")
    )
    if !isLive(rec) then
      throw new IllegalStateException(
        s"浏览器会话 '$name' 已不在线（进程或调试端口已退出）。调用 browser_open 重开；登录态保存在其 profile 中。"
      )
    Option(handles.get(name)).filter(h => h.page.isOpen && h.record.port == rec.port).getOrElse {
      closeHandle(name)
      attach(rec)
    }

  /** 取指定 tabId 的既有会话句柄（不覆盖默认 handles，不启动新浏览器）。 */
  private def existingForTab(name: String, tabId: String, home: Path = homeRoot()): Handle =
    val rec = readRecord(home, name).getOrElse(
      throw new IllegalStateException(s"浏览器会话 '$name' 不存在。先调用 browser_open 打开它。")
    )
    if !isLive(rec) then
      throw new IllegalStateException(
        s"浏览器会话 '$name' 已不在线（进程或调试端口已退出）。调用 browser_open 重开；登录态保存在其 profile 中。"
      )
    Option(tabHandles.get((name, tabId))).filter(h => h.page.isOpen && h.record.port == rec.port).getOrElse {
      closeTabHandle(name, tabId)
      attachTabHandle(rec, tabId)
    }

  /** Caller must already hold a takeover lease; callbacks must not block the CDP listener. */
  private[nebflow] def takeoverPage(name: String, tabId: Option[String] = None): CdpConnection =
    if !takeoverRegistry.isTakingOver(name) then throw new IllegalStateException("接管未授权")
    tabId.map(_.trim).filter(_.nonEmpty) match
      case Some(tid) => existingForTab(name, tid).page
      case None => existing(name).page

  /**
   * BU 按需围观入口批 · 支1（2026-12-02）：围观会话是否在线（记录在册 + pid/端口活）。
   * 快照行 `browserWatch` 投影与围观票发放共用的唯一在线读数（纯读，零副作用）。
   */
  def isSessionLive(name: String): Boolean =
    readRecord(homeRoot(), name).exists(isLive)

  /**
   * BU 按需围观入口批 · 支1：某 agent 会话名下**在线**的浏览器会话名——归属登记为
   * 主（`sessionsOwnedBy`，登记 ≈ 开着）、在线探测为辅（兜引擎重启后登记被清的窗口，
   * 与接管同款「重启后归属全失」口径）。围观票发放判据：空集 = 暂无活跃浏览器会话。
   */
  def watchableSessionsOf(owner: String): List[String] =
    takeoverRegistry.sessionsOwnedBy(owner).filter(isSessionLive)

  /**
   * BU 按需围观入口批 · 支1：围观路径的页面获取——闸 = 可信归属登记（`isOwned`，
   * 无主会话拒围观，同接管口径），**不读接管租约**（围观不持租约、不挡动词）。
   * Caller must pass the watch gate; callbacks must not block the CDP listener.
   */
  private[nebflow] def watchPage(name: String, tabId: Option[String] = None): CdpConnection =
    if !takeoverRegistry.isOwned(name) then throw new IllegalStateException("该浏览器会话没有归属记录")
    tabId.map(_.trim).filter(_.nonEmpty) match
      case Some(tid) => existingForTab(name, tid).page
      case None => existing(name).page

  /** 枚举在线会话的所有 CDP 页面目标（只读，不建 Handle；用于 E2 windows 列表投影）。 */
  def livePageTargets(name: String, home: Path = homeRoot()): List[PageTarget] =
    readRecord(home, name).filter(isLive).map(rec => CdpConnection.pageTargets(rec.port)).getOrElse(Nil)

  /** Fixed, read-only query; caller must hold the request's input lease. */
  private[nebflow] def takeoverElements(
    name: String,
    request: String,
    tabId: Option[String] = None
  ): Either[String, Json] =
    takeoverElementsWith(takeoverRegistry, name, request)(page =>
      evalValue(takeoverPage(page, tabId), takeoverElementsExpression)
    )

  private[nebflow] def takeoverElementsWith(registry: BrowserTakeoverRegistry, name: String, request: String)(
    query: String => Json
  ): Either[String, Json] =
    registry.withInput(name, request)(query(name))

  private val takeoverElementsExpression =
    """(() => Array.from(document.querySelectorAll('a,button,input,select,textarea,[role=button],[onclick]')).slice(0,500).flatMap(e => { const r=e.getBoundingClientRect(), s=getComputedStyle(e); if (!r.width || !r.height || s.visibility==='hidden' || s.display==='none' || r.bottom<=0 || r.right<=0 || r.top>=innerHeight || r.left>=innerWidth) return []; return [{x:r.x,y:r.y,w:r.width,h:r.height,label:(e.getAttribute('aria-label') || e.innerText || e.getAttribute('placeholder') || e.tagName).slice(0,160),role:e.getAttribute('role') || e.tagName.toLowerCase()}]; }))()"""

  // ── 页面读数 ────────────────────────────────────────────────────────

  private def evalValue(page: CdpConnection, expr: String): Json =
    val res = page.send(
      "Runtime.evaluate",
      Json.obj("expression" -> expr.asJson, "returnByValue" -> true.asJson)
    )
    res.hcursor.downField("result").downField("value").focus.getOrElse(Json.Null)

  private def pageInfoJson(session: String, h: Handle): Json =
    val v = evalValue(h.page, PageStateJs).hcursor
    val url = v.get[String]("url").getOrElse("")
    val markers = v.get[List[String]]("markers").getOrElse(Nil)
    val hasPassword = v.get[Boolean]("hasPassword").getOrElse(false)
    val hasCaptcha = v.get[Boolean]("hasCaptcha").getOrElse(false)
    val textLen = v.get[Int]("textLen").getOrElse(0)
    val state = BrowserPolicy.classify(markers, textLen, hasPassword, url, hasCaptcha)
    Json.obj(
      "session" -> session.asJson,
      "alive" -> true.asJson,
      "url" -> BrowserPolicy.redactUrl(url).asJson,
      "title" -> v.get[String]("docTitle").getOrElse("").asJson,
      "state" -> state.asJson,
      "hasPassword" -> hasPassword.asJson,
      "hasCaptcha" -> hasCaptcha.asJson,
      "guardMarkers" -> markers.asJson,
      "textLen" -> textLen.asJson
    )

  private def navigate(h: Handle, url: String): Unit =
    val res = h.page.send("Page.navigate", Json.obj("url" -> url.asJson), 30.seconds)
    res.hcursor.get[String]("errorText").toOption.foreach { e =>
      throw new CdpException(s"导航失败（${BrowserPolicy.redactUrl(url)}）：$e")
    }
    h.refs.set(Map.empty)
    waitUntil(20000L) {
      val rs = evalValue(h.page, "document.readyState").asString.getOrElse("")
      rs == "complete" || rs == "interactive"
    }

  // ── 动词实现 ────────────────────────────────────────────────────────

  /** browser_open：打开/复用会话；url 非空则导航。返回页面读数（脱敏）。 */
  def open(name: String, url: Option[String], home: Path = homeRoot()): String =
    takeoverRegistry.withVerb(name) {
      val h = ensure(name, home)
      url.foreach(u => navigate(h, u))
      pageInfoJson(name, h).spaces2
    }

  /** browser_snapshot：无障碍树 + ref 映射（替换上一份映射——旧 ref 即刻失效）。 */
  def snapshot(name: String, maxNodes: Int, home: Path = homeRoot()): String =
    val h = existing(name, home)
    val res = h.page.send("Accessibility.getFullAXTree", Json.obj(), 20.seconds)
    val nodes = BrowserPolicy.parseAx(res.hcursor.get[List[Json]]("nodes").getOrElse(Nil))
    val rendered = BrowserPolicy.renderAx(nodes, BrowserPolicy.clampInt(maxNodes, 1, BrowserPolicy.MaxSnapshotNodes))
    h.refs.set(rendered.refs)
    val info = pageInfoJson(name, h).hcursor
    val header =
      s"# ${info.get[String]("title").getOrElse("")} (${info.get[String]("url").getOrElse("")}) state=${info.get[String]("state").getOrElse("")}"
    header + "\n" + rendered.text

  private def backendIdOf(h: Handle, ref: String): Int =
    BrowserPolicy
      .parseRef(ref)
      .flatMap(r => h.refs.get().get(r))
      .getOrElse(
        throw new IllegalArgumentException(
          s"ref '$ref' 不在最近一次快照中（快照即真相：页面可能已变化，先调用 browser_snapshot 取新快照再定位）。"
        )
      )

  private def staleRef(): Nothing =
    throw new IllegalStateException("该 ref 对应元素已不在页面上（页面可能已变化），先 browser_snapshot 取新快照。")

  private def clickAt(h: Handle, bid: Int): Unit =
    Try(h.page.send("DOM.scrollIntoViewIfNeeded", Json.obj("backendNodeId" -> bid.asJson)))
    val box = Try(h.page.send("DOM.getBoxModel", Json.obj("backendNodeId" -> bid.asJson))).getOrElse(staleRef())
    val quad = box.hcursor.downField("model").get[List[Double]]("content").getOrElse(Nil)
    if quad.size < 8 then throw new IllegalStateException("元素无几何信息（可能隐藏或不在视口内）。先 browser_snapshot 或滚动后重试。")
    val x = (quad(0) + quad(2) + quad(4) + quad(6)) / 4
    val y = (quad(1) + quad(3) + quad(5) + quad(7)) / 4
    def mouse(kind: String, extra: (String, Json)*): Unit =
      h.page.send(
        "Input.dispatchMouseEvent",
        Json.fromFields(Seq("type" -> kind.asJson, "x" -> x.asJson, "y" -> y.asJson) ++ extra)
      )
    mouse("mouseMoved")
    mouse("mousePressed", "button" -> "left".asJson, "clickCount" -> 1.asJson)
    mouse("mouseReleased", "button" -> "left".asJson, "clickCount" -> 1.asJson)

  /** browser_click：以快照 ref 定位，真实鼠标事件点中元素中心。 */
  def click(name: String, ref: String, home: Path = homeRoot()): String =
    val h = existing(name, home)
    clickAt(h, backendIdOf(h, ref))
    s"clicked $ref (page may have changed: re-snapshot before the next locate)"

  private def objectIdOf(h: Handle, bid: Int): String =
    val r = Try(h.page.send("DOM.resolveNode", Json.obj("backendNodeId" -> bid.asJson))).getOrElse(staleRef())
    r.hcursor.downField("object").get[String]("objectId").getOrElse(staleRef())

  private def callOn(h: Handle, objectId: String, fn: String): Json =
    h.page
      .send(
        "Runtime.callFunctionOn",
        Json.obj(
          "objectId" -> objectId.asJson,
          "functionDeclaration" -> fn.asJson,
          "returnByValue" -> true.asJson
        )
      )
      .hcursor
      .downField("result")
      .downField("value")
      .focus
      .getOrElse(Json.Null)

  /**
   * browser_fill：向快照 ref 的元素输入 text（先全选再替换）。
   * 凭据红线：`type=password` 字段一律拒绝（登录由人在可见浏览器完成，P1 再接 secret 引用）；
   * `secret:` 保留语法拒绝；成功回执只报长度，绝不回显 text。
   */
  /**
   * allowPassword：仅当 text 来自 secret 引用注入（BrowserSecretRef）时为真；模型直接键入的 password 字段仍拒绝。
   * 调用方应在此之前已解析引用，text 为明文值（不回显）。
   */
  def fill(name: String, ref: String, text: String, home: Path = homeRoot(), allowPassword: Boolean = false): String =
    BrowserPolicy.fillRefusal(text).foreach(msg => throw new IllegalArgumentException(msg))
    val h = existing(name, home)
    val bid = backendIdOf(h, ref)
    val oid = objectIdOf(h, bid)
    val kind = callOn(h, oid, "function () { return String(this.type || '').toLowerCase(); }").asString.getOrElse("")
    if allowPassword then
      // secret 注入只许进入 password 字段：防止凭据被填进普通输入框后经页面外泄。
      if kind != "password" then throw new IllegalArgumentException("secret 引用只能注入 password 字段（凭据不得进入普通输入框）。")
    else if kind == "password" then
      throw new IllegalArgumentException(
        "凭据类字段（type=password）不接受模型直接键入。请改用 secret 引用（text=\"secret:<name>\"）由引擎注入，或由人在可见浏览器中完成登录。"
      )
    h.page.send("DOM.focus", Json.obj("backendNodeId" -> bid.asJson))
    callOn(
      h,
      oid,
      "function () { try { if (typeof this.select === 'function') { this.select(); } else { document.execCommand('selectAll'); } } catch (e) {} return true; }"
    )
    h.page.send("Input.insertText", Json.obj("text" -> text.asJson))
    s"filled $ref (${text.length} chars)"

  /**
   * browser_wait：等待 text 出现在页面正文 / url_contains 出现在地址中（两者 AND）；
   * 二者皆空则仅停顿 ms。预算上限 30 秒，超时显式报错（不静默通过）。
   */
  def wait(
    name: String,
    text: Option[String],
    urlContains: Option[String],
    ms: Option[Long],
    home: Path = homeRoot()
  ): String =
    val h = existing(name, home)
    val budget = BrowserPolicy.clampLong(ms.getOrElse(BrowserPolicy.DefaultWaitMs), 0L, BrowserPolicy.MaxWaitMs)
    if text.isEmpty && urlContains.isEmpty then
      Thread.sleep(budget)
      s"waited ${budget}ms"
    else
      val expr = waitExpr(text, urlContains)
      if waitUntil(budget)(evalValue(h.page, expr).asBoolean.getOrElse(false)) then "condition met"
      else throw new IllegalStateException(s"等待超时（${budget}ms）条件未满足。")

  private def waitExpr(text: Option[String], urlContains: Option[String]): String =
    val t = text.getOrElse("").asJson.noSpaces
    val u = urlContains.getOrElse("").asJson.noSpaces
    "(function(t,u){var b=(document.body&&document.body.innerText)||'';" +
      "var okT=!t||b.indexOf(t)>=0;var okU=!u||location.href.indexOf(u)>=0;return okT&&okU;})(" +
      t + "," + u + ")"

  private[browser] def stamp(): String =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").format(java.time.LocalDateTime.now)

  private[browser] def writePrivateScreenshot(file: Path, bytes: Array[Byte]): Unit =
    import java.nio.file.attribute.PosixFilePermissions
    if Files.getFileStore(file.getParent).supportsFileAttributeView("posix") then
      val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
      Files.createFile(file, attrs)
      Files.write(file, bytes)
    else Files.write(file, bytes)
    ()

  /**
   * browser_screenshot：PNG 落盘到 stand-evidence 命名空间（manifest 契约＋7 天 TTL 可清扫），
   * 返回绝对路径（视觉判定请用 Read 打开）。取证批次写入失败时兜底回旧 screenshots/<session>/
   * 目录（browser-use home），如实降级、不让截图动词整体失败。
   */
  def screenshot(name: String, fullPage: Boolean, home: Path = homeRoot()): String =
    val h = existing(name, home)
    val res = h.page.send(
      "Page.captureScreenshot",
      Json.obj("format" -> "png".asJson, "captureBeyondViewport" -> fullPage.asJson),
      30.seconds
    )
    val data = res.hcursor.get[String]("data").getOrElse(throw new IllegalStateException("截图无数据"))
    val bytes = Base64.getDecoder.decode(data)
    Try(BrowserEvidence.evidencePng(name, bytes))
      .getOrElse {
        val dir = home.resolve("screenshots").resolve(name)
        Files.createDirectories(dir)
        val file = dir.resolve(stamp() + ".png")
        writePrivateScreenshot(file, bytes)
        file
      }
      .toAbsolutePath
      .toString

  /**
   * 文件快照：名字 → (大小, mtime)。按名字比较会漏掉「同名覆盖」的新下载（上次运行留下的同名文件），
   * 所以新增 / 大小或 mtime 变化都视为本次下载产物。
   */
  private def listFiles(dir: Path): Map[String, (Long, Long)] =
    val st = Files.list(dir)
    try
      st.iterator.asScala.toList
        .filter(p => Files.isRegularFile(p))
        .map(p => p.getFileName.toString -> (Files.size(p), Files.getLastModifiedTime(p).toMillis))
        .toMap
    finally st.close()

  private def listNew(dir: Path, before: Map[String, (Long, Long)]): List[Path] =
    val st = Files.list(dir)
    try
      st.iterator.asScala.toList.filter { p =>
        val n = p.getFileName.toString
        val sig = (Files.size(p), Files.getLastModifiedTime(p).toMillis)
        !n.endsWith(".crdownload") && Files.isRegularFile(p) && !before.get(n).contains(sig)
      }
    finally st.close()

  /**
   * browser_download：点击 ref 触发下载，浏览器下载行为固定到 downloads/<session>/，
   * 等待出现新的完成文件（大小连续两次采样不变）。超时显式报错。
   * 下载行为是浏览器级设置：finally 中恢复为 default，避免影响用户其它会话。
   */
  def download(name: String, ref: String, timeoutMs: Long, home: Path = homeRoot()): String =
    val h = existing(name, home)
    val staging = downloadStaging(name, home)
    withDownloadStaging(h.record.port, staging) {
      val before = listFiles(staging)
      clickAt(h, backendIdOf(h, ref))
      awaitDownload(staging, before, timeoutMs) match
        case Some(p) =>
          val base = s"downloaded ${p.toAbsolutePath} (${Files.size(p)} bytes)"
          BrowserEvidence.evidenceCopy("download", p, p.getFileName.toString) match
            case Some(ev) => s"$base\nevidence ${ev.toAbsolutePath}"
            case None => s"$base\nevidence copy failed"
        case None =>
          throw new IllegalStateException(downloadTimeoutMsg(timeoutMs))
    }

  private def downloadStaging(name: String, home: Path): Path =
    val staging = home.resolve("downloads").resolve(name)
    Files.createDirectories(staging)
    staging

  private def downloadTimeoutMsg(timeoutMs: Long): String =
    s"下载超时（${BrowserPolicy.clampLong(timeoutMs, 1000L, BrowserPolicy.MaxDownloadTimeoutMs)}ms）：未出现完成的新文件。"

  /** 浏览器级下载行为设置：进 setting → body → finally 恢复 default（不影响用户其它会话）。 */
  private def withDownloadStaging[T](port: Int, staging: Path)(body: => T): T =
    val wsUrl = CdpConnection.browserWsUrl(port).getOrElse(throw new IllegalStateException("无浏览器级 CDP 目标"))
    val bconn = CdpConnection.connect(wsUrl)
    try
      bconn.send(
        "Browser.setDownloadBehavior",
        Json.obj(
          "behavior" -> "allow".asJson,
          "downloadPath" -> staging.toAbsolutePath.toString.asJson,
          "eventsEnabled" -> true.asJson
        )
      )
      body
    finally
      Try(bconn.send("Browser.setDownloadBehavior", Json.obj("behavior" -> "default".asJson)))
      bconn.close()

  /** 下载等待：轮询 staging 的新完成文件（.crdownload 排除、大小两次采样不变）。None = 预算内未出现。 */
  private def awaitDownload(staging: Path, before: Map[String, (Long, Long)], timeoutMs: Long): Option[Path] =
    val budget = BrowserPolicy.clampLong(timeoutMs, 1000L, BrowserPolicy.MaxDownloadTimeoutMs)
    val deadline = System.currentTimeMillis + budget
    var prev = Map.empty[Path, Long]
    var done = Option.empty[Path]
    while done.isEmpty && System.currentTimeMillis < deadline do
      Thread.sleep(500)
      val now = listNew(staging, before).map(p => p -> Files.size(p)).toMap
      done = now.collectFirst { case (p, s) if s > 0 && prev.get(p).contains(s) => p }
      prev = now
    done

  /** 文件头 n 字节（清单 expect_prefix 校验用；读不满给多少算多少）。 */
  private def headBytes(p: Path, n: Int): Array[Byte] =
    val in = Files.newInputStream(p)
    try
      val buf = new Array[Byte](n)
      val read = in.read(buf)
      if read <= 0 then Array.emptyByteArray else java.util.Arrays.copyOf(buf, read)
    finally in.close()

  /**
   * browser_download_batch（BU P1 清单驱动批量下载）：串行逐条点击下载；每次尝试后落
   * 批状态文件（断点续传：同 batch_id 重跑跳过 SUCCESS）；终局返回对账清单 JSON。
   * 开跑先探页面状态：LOGIN / ANTIBOT / CAPTCHA 时未完成条目直接终态（不可自愈，如实报）。
   */
  def downloadBatch(
    name: String,
    batchId: String,
    items: List[BrowserDownloadBatch.BatchItem],
    retries: Int,
    timeoutMs: Long,
    home: Path = homeRoot()
  ): String = takeoverRegistry.withVerb(name) {
    val h = ensure(name, home)
    val staging = downloadStaging(name, home)
    val stateFile = staging.resolve(s"batch-$batchId.state.json")
    val preState =
      Try(pageInfoJson(name, h).hcursor.get[String]("state").getOrElse("OK")).getOrElse("OK")
    def preProbeTerminal(
      item: BrowserDownloadBatch.BatchItem,
      idx: Int,
      attempt: Int
    ): BrowserDownloadBatch.ItemRecord =
      val status = if preState == "LOGIN" then "NEEDS_LOGIN" else "BLOCKED_ANTIBOT"
      BrowserDownloadBatch.ItemRecord(
        idx,
        item.id,
        "-",
        status,
        s"batch pre-probe: page state=$preState（不可自愈，未点击）",
        None,
        0L,
        attempt
      )
    def execute(item: BrowserDownloadBatch.BatchItem, attempt: Int): BrowserDownloadBatch.ItemRecord =
      val idx = items.indexWhere(_.id == item.id)
      if preState == "LOGIN" || preState == "ANTIBOT" || preState == "CAPTCHA" then preProbeTerminal(item, idx, attempt)
      else
        try
          val before = listFiles(staging)
          clickAt(h, backendIdOf(h, item.ref))
          awaitDownload(staging, before, timeoutMs) match
            case Some(p) =>
              val size = Files.size(p)
              val head = Try(new String(headBytes(p, 16), StandardCharsets.ISO_8859_1)).getOrElse("")
              val (ev, evNote) =
                BrowserEvidence.evidenceCopy("download", p, s"${item.id}-${p.getFileName.toString}") match
                  case Some(e) => (Some(e.toAbsolutePath.toString), "")
                  case None => (None, "；evidence 副本失败")
              BrowserDownloadBatch.validate(size, head, item) match
                case None =>
                  BrowserDownloadBatch.ItemRecord(
                    idx,
                    item.id,
                    "-",
                    "SUCCESS",
                    s"attempt=$attempt$evNote",
                    Some(p.toAbsolutePath.toString),
                    size,
                    attempt,
                    ev
                  )
                case Some(reason) =>
                  BrowserDownloadBatch.ItemRecord(
                    idx,
                    item.id,
                    "-",
                    "INVALID_PDF",
                    s"$reason$evNote",
                    Some(p.toAbsolutePath.toString),
                    size,
                    attempt,
                    ev
                  )
            case None =>
              pageTerminal(name, h, item, idx, attempt, downloadTimeoutMsg(timeoutMs))
        catch
          case scala.util.control.NonFatal(e) =>
            pageTerminal(name, h, item, idx, attempt, Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    val report = BrowserDownloadBatch.run(
      items,
      BrowserPolicy.clampInt(retries, 0, 2),
      BrowserDownloadBatch.loadState(stateFile),
      () => Instant.now.toString,
      execute,
      recs => Try(BrowserDownloadBatch.saveState(stateFile, batchId, name, recs)),
      batchId,
      name
    )
    report.toJson.spaces2
  }

  /** 下载落空后的页面态终判：LOGIN → NEEDS_LOGIN；ANTIBOT/CAPTCHA → BLOCKED_ANTIBOT；其余 DOWNLOAD_FAILED。 */
  private def pageTerminal(
    name: String,
    h: Handle,
    item: BrowserDownloadBatch.BatchItem,
    idx: Int,
    attempt: Int,
    detail: String
  ): BrowserDownloadBatch.ItemRecord =
    val state = Try(pageInfoJson(name, h).hcursor.get[String]("state").getOrElse("OK")).getOrElse("OK")
    val status = state match
      case "LOGIN" => "NEEDS_LOGIN"
      case "ANTIBOT" | "CAPTCHA" => "BLOCKED_ANTIBOT"
      case _ => "DOWNLOAD_FAILED"
    BrowserDownloadBatch.ItemRecord(idx, item.id, "-", status, detail, None, 0L, attempt)

  /** browser_state：健康与登录态探针（纯读）。DEAD = 注册表有记录但进程/端口已退出；NONE = 无记录。 */
  def state(name: String, home: Path = homeRoot()): String =
    readRecord(home, name) match
      case None =>
        Json.obj("session" -> name.asJson, "alive" -> false.asJson, "state" -> "NONE".asJson).spaces2
      case Some(rec) if !isLive(rec) =>
        Json.obj("session" -> name.asJson, "alive" -> false.asJson, "state" -> "DEAD".asJson).spaces2
      case Some(_) =>
        pageInfoJson(name, existing(name, home)).spaces2

  // ── login-rules 接 daemon（BU P1：判定需登录即转人在环，登录回执后放行） ──────

  /**
   * 判据求值读数：真实 URL（正则判据要看全 URL，输出仍走脱敏的 pageInfoJson）＋页面状态
   * ＋success selector 在场读数（非法 selector 一律 false——判据永不满足即超时如实上报）。
   */
  private def loginProbe(h: Handle, selector: Option[String]): BrowserLoginRules.LoginProbe =
    val v = evalValue(h.page, PageStateJs).hcursor
    val url = v.get[String]("url").getOrElse("")
    val markers = v.get[List[String]]("markers").getOrElse(Nil)
    val hasPassword = v.get[Boolean]("hasPassword").getOrElse(false)
    val hasCaptcha = v.get[Boolean]("hasCaptcha").getOrElse(false)
    val textLen = v.get[Int]("textLen").getOrElse(0)
    val state = BrowserPolicy.classify(markers, textLen, hasPassword, url, hasCaptcha)
    val selectorPresent = selector.map { sel =>
      val expr =
        "(function(){try{return !!document.querySelector(" + sel.asJson.noSpaces + ")}catch(e){return false}})()"
      evalValue(h.page, expr).asBoolean.getOrElse(false)
    }
    BrowserLoginRules.LoginProbe(url, state, selectorPresent)

  /**
   * browser_login：login-rules 接 daemon 的人在环登录两段式（BU P1）。
   * 判据优先序 seed 同：显式旗标 > <home>/config/login-rules.json 按主机正则 > 启发式。
   * wait_ms=0 纯探测；>0 轮询至判据满足或预算用尽（封顶 30 秒）。登录永远由人在可见
   * Chrome 窗口完成（本动词不填任何凭据）；返回 LOGIN_OK 即登录回执放行。
   */
  def login(
    name: String,
    url: Option[String],
    successUrl: Option[String],
    successSelector: Option[String],
    waitMs: Long,
    home: Path = homeRoot()
  ): String = takeoverRegistry.withVerb(name) {
    val h = ensure(name, home)
    url.foreach(u => navigate(h, u))
    val initial = loginProbe(h, None)
    val criteria = BrowserLoginRules.criteriaFor(
      initial.url,
      successUrl,
      successSelector,
      BrowserLoginRules.loadRules(home.resolve("config"))
    ) match
      case Right(c) => c
      case Left(msg) => throw new IllegalArgumentException(msg)
    val budget = BrowserPolicy.clampLong(waitMs, 0L, BrowserPolicy.MaxWaitMs)
    val deadline = System.currentTimeMillis + budget
    var probe = loginProbe(h, criteria.successSelector)
    var metNow = BrowserLoginRules.met(criteria, probe)
    while !metNow && System.currentTimeMillis < deadline do
      Thread.sleep(500)
      probe = loginProbe(h, criteria.successSelector)
      metNow = BrowserLoginRules.met(criteria, probe)
    val phase = if metNow then "LOGIN_OK" else "LOGIN_ASSISTANCE_NEEDED"
    val how =
      if metNow then "登录判据已满足（登录回执）：任务放行。"
      else "登录/验证码需人工完成：请人在可见 Chrome 窗口操作，然后再次调用本动词（可带 wait_ms 轮询）直至 phase=LOGIN_OK。"
    Json
      .obj(
        "phase" -> phase.asJson,
        "source" -> criteria.source.asJson,
        "url" -> BrowserPolicy.redactUrl(probe.url).asJson,
        "state" -> probe.state.asJson,
        "wait_ms" -> budget.asJson,
        "how" -> how.asJson
      )
      .spaces2
  }

  // ── 页签池（BU P2：多 target 池——全列表协议＋按站复用＋上限与闲置回收） ──────

  private def liveRecord(name: String, home: Path): BrowserRecord =
    readRecord(home, name) match
      case Some(r) if isLive(r) => r
      case None =>
        throw new IllegalStateException(s"浏览器会话 '$name' 不存在。先调用 browser_open 打开它。")
      case Some(_) =>
        throw new IllegalStateException(
          s"浏览器会话 '$name' 已不在线（进程或调试端口已退出）。调用 browser_open 重开；登录态保存在其 profile 中。"
        )

  /** 会话当前页签读数（含未知近期 0 值的同步投影）。 */
  private def poolEntries(rec: BrowserRecord): List[BrowserTabPool.TabEntry] =
    val pool = poolOf(rec.name)
    CdpConnection
      .pageTargets(rec.port)
      .map(t => BrowserTabPool.TabEntry(t.id, t.url, t.title, pool.lastUsed.getOrDefault(t.id, 0L)))

  /**
   * browser_tabs_list：全列表协议（稳定 tabId＋脱敏 url＋origin＋active 标记）。只读，
   * 不触碰页签、不改池态时刻（回收只在开签时机惰性发生）。
   */
  def tabsList(name: String, home: Path = homeRoot()): String =
    val rec = liveRecord(name, home)
    val pool = poolOf(name)
    Json
      .obj("session" -> name.asJson)
      .deepMerge(BrowserTabPool.renderList(poolEntries(rec), pool.active.get))
      .spaces2

  /**
   * browser_tabs_open：按站复用——同 origin 存活页签直接附着并导航（最近使用优先；
   * 结构性「每站单签」，池不为已有同站签的站点开第二签），否则建新签。建签前按池策略
   * 惰性回收（闲置超 TTL 先回收，超 max_tabs 再按 LRU 压回）。会话经典动词随本动词
   * 附着切换到该签（句柄钉 target id，不被其他页签漂移带走——防串号）。
   * 返回页面读数＋tabId＋reused 旗。
   */
  def tabsOpen(name: String, url: String, home: Path = homeRoot()): String = takeoverRegistry.withVerb(name) {
    val rec = ensure(name, home).record
    val pool = poolOf(name)
    val now = System.currentTimeMillis()
    val cap = BrowserTabPool.maxTabs(k => sys.env.get(k))
    val plan = BrowserTabPool.planOpen(poolEntries(rec), url, cap, now, BrowserTabPool.IdleTtlMs)
    plan.evict.foreach { id =>
      closeTab(rec.port, id)
      pool.lastUsed.remove(id)
      if pool.active.get.contains(id) then pool.active.set(None)
    }
    val tabId = plan.reuse.getOrElse {
      val t = CdpConnection
        .newPageTarget(rec.port)
        .getOrElse(
          throw new IllegalStateException("CDP 无法新建页签（浏览器无响应或目标上限）。")
        )
      pool.lastUsed.put(t.id, now)
      t.id
    }
    val h = attachTo(rec, tabId)
    navigate(h, url)
    pool.active.set(Some(tabId))
    pool.lastUsed.put(tabId, now)
    pageInfoJson(name, h)
      .deepMerge(Json.obj("tabId" -> tabId.asJson, "reused" -> plan.reuse.isDefined.asJson))
      .spaces2
  }

  /**
   * browser_tabs_close：按 tab_id 关签（绝不按位置猜）。关的是活动签时交还活动标记并
   * 掉手柄——经典动词下次使用按旧口径重新附着（末个页面，无页面则新开）。
   */
  def tabsClose(name: String, tabId: String, home: Path = homeRoot()): String = takeoverRegistry.withVerb(name) {
    val rec = liveRecord(name, home)
    val pool = poolOf(name)
    if !CdpConnection.pageTargets(rec.port).exists(_.id == tabId) then
      throw new IllegalArgumentException(
        s"页签 $tabId 不在会话 '$name' 的页签列表中。先调用 browser_tabs_list 取新列表再关。"
      )
    closeTab(rec.port, tabId)
    closeTabHandle(name, tabId)
    pool.lastUsed.remove(tabId)
    if pool.active.get.contains(tabId) then
      pool.active.set(None)
      closeHandle(name)
    val left = CdpConnection.pageTargets(rec.port).size
    s"closed tab $tabId; tabs_left=$left"
  }

  private val busyCanvasTabs = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

  def markCanvasTabBusy(tabId: String): Unit =
    if tabId != null && tabId.nonEmpty then busyCanvasTabs.add(tabId)

  def unmarkCanvasTabBusy(tabId: String): Unit =
    if tabId != null && tabId.nonEmpty then
      busyCanvasTabs.remove(tabId)
      Option(pools.get("canvas")).foreach(_.lastUsed.put(tabId, System.currentTimeMillis()))

  /** Opens a dedicated Chrome tab for a Canvas `url` pane (no origin-reuse so tabs stay isolated). */
  def openCanvasTab(name: String, owner: String, url: String, home: Path = homeRoot()): (String, String, String) =
    val rec = withCreator(Some(owner))(ensure(name, home)).record
    val pool = poolOf(name)
    val now = System.currentTimeMillis()
    reapIdleTabs(name, BrowserTabPool.IdleTtlMs, home, now)
    val target = CdpConnection
      .newPageTarget(rec.port)
      .getOrElse(
        throw new IllegalStateException("CDP 无法新建页签（浏览器无响应或目标上限）。")
      )
    val tabId = target.id
    pool.lastUsed.put(tabId, now)
    val h = attachTo(rec, tabId)
    try
      navigate(h, url)
      pool.lastUsed.put(tabId, System.currentTimeMillis())
      val info = pageInfoJson(name, h).hcursor
      val finalUrl = info.get[String]("url").getOrElse(url)
      val title = info.get[String]("title").getOrElse("")
      (tabId, finalUrl, title)
    catch
      case e: Throwable =>
        closeCanvasTab(name, tabId, home)
        throw e

  /** Idempotently closes a Canvas-opened Chrome tab by tabId. */
  def closeCanvasTab(name: String, tabId: String, home: Path = homeRoot()): Boolean =
    busyCanvasTabs.remove(tabId)
    scala.util.Try(liveRecord(name, home)).toOption match
      case None => false
      case Some(rec) =>
        val pool = poolOf(name)
        pool.lastUsed.remove(tabId)
        if pool.active.get.contains(tabId) then
          pool.active.set(None)
          closeHandle(name)
        val exists = CdpConnection.pageTargets(rec.port).exists(_.id == tabId)
        if exists then
          closeTab(rec.port, tabId)
          closeTabHandle(name, tabId)
          true
        else
          closeTabHandle(name, tabId)
          false

  /** Closes idle Canvas tabs that have no active stream and exceeded maxIdleMs. */
  def reapIdleTabs(
    name: String,
    maxIdleMs: Long,
    home: Path = homeRoot(),
    now: Long = System.currentTimeMillis()
  ): Int =
    scala.util.Try(liveRecord(name, home)).toOption match
      case None => 0
      case Some(_) =>
        val pool = poolOf(name)
        val expired = pool.lastUsed.asScala.collect {
          case (tabId, ts) if (now - ts) > maxIdleMs && !busyCanvasTabs.contains(tabId) => tabId
        }.toList
        expired.count(id => closeCanvasTab(name, id, home))

  // ── 录制（BU P2：CDP screencast → WebM，任务回放存证） ──────────────

  private val recordings = new ConcurrentHashMap[String, RecordingSession]()

  private def recordingsRoot(home: Path): Path = home.resolve("recordings")

  /** ffmpeg 探测（fail-fast）：`-version` 跑通才算可用；缺席/起不来显式报错（不空跑）。 */
  private def requireFfmpeg(): Path =
    val exe = BrowserRecording
      .ffmpegExecutable(k => sys.env.get(k), System.getProperty("os.name"))
      .getOrElse(Paths.get("ffmpeg"))
    val pb = new ProcessBuilder(List(exe.toString, "-version").asJava)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
    val proc =
      try pb.start()
      catch case scala.util.control.NonFatal(_) => throw new IllegalStateException(BrowserRecording.NoEncoderMsg)
    if !proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) then
      proc.destroyForcibly()
      throw new IllegalStateException(BrowserRecording.NoEncoderMsg)
    if proc.exitValue() != 0 then throw new IllegalStateException(BrowserRecording.NoEncoderMsg)
    exe

  /** ffmpeg 编码：JPEG 帧序经 stdin image2pipe → libvpx WebM。进程 120s 预算。 */
  private def ffmpegEncode(frames: List[Path], out: Path): Unit =
    val exe = BrowserRecording
      .ffmpegExecutable(k => sys.env.get(k), System.getProperty("os.name"))
      .getOrElse(Paths.get("ffmpeg"))
    val pb = new ProcessBuilder((List(exe.toString) ++ BrowserRecording.ffmpegArgs(out)).asJava)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
    val proc = pb.start()
    try
      val in = proc.getOutputStream
      frames.foreach(f => Files.copy(f, in))
      in.close()
      if !proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS) then
        proc.destroyForcibly()
        throw new IllegalStateException("WebM 编码超时（ffmpeg 120s 预算）。")
      if proc.exitValue() != 0 then throw new IllegalStateException(s"WebM 编码失败（ffmpeg exit=${proc.exitValue()}）。")
    finally if proc.isAlive then proc.destroyForcibly()

  /**
   * browser_record_start：起录会话活动页签（CDP screencast jpeg，损伤驱动出帧）。单会话单
   * 录制；编码器 `-version` fail-fast；帧帽到达内部停流（回执注记 capped）；崩溃残留帧目录
   * （>1h）起录时惰性清扫。录制态只在内存（重启即失，同池态口径）。
   */
  def recordStart(name: String, home: Path = homeRoot()): String = takeoverRegistry.withVerb(name) {
    if recordings.containsKey(name) then throw new IllegalStateException(BrowserRecording.alreadyRecordingMsg(name))
    val h = ensure(name, home)
    requireFfmpeg()
    val root = recordingsRoot(home)
    Files.createDirectories(root)
    BrowserRecording.sweepStale(root, System.currentTimeMillis(), 3600_000L)
    val dir = root.resolve(s"$name-${stamp()}")
    Files.createDirectories(dir)
    val conn = CdpConnection.connect(h.page.url)
    conn.send("Page.enable")
    val buffer = new RecordingBuffer
    val rec = new RecordingSession(conn, dir, System.currentTimeMillis(), buffer)
    val unsub: () => Unit = conn.subscribe("Page.screencastFrame") { params =>
      try
        BrowserRecording.parseScreencastFrame(params).foreach { f =>
          buffer.offer(f.sessionId, f.dataBase64)
          rec.executor.execute(() => rec.drain())
        }
      catch
        case scala.util.control.NonFatal(e) =>
          if rec.failed.isEmpty then rec.failed = Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    }
    try conn.send("Page.startScreencast", BrowserRecording.startScreencastParams)
    catch
      case e: Throwable =>
        unsub()
        rec.executor.shutdown()
        conn.close()
        BrowserRecording.deleteTree(dir)
        throw e
    recordings.put(name, rec)
    Json
      .obj("session" -> name.asJson, "state" -> "recording".asJson, "frame_cap" -> BrowserRecording.MaxFrames.asJson)
      .spaces2
  }

  /**
   * browser_record_stop：停流→排空→ffmpeg image2pipe→libvpx WebM→stand-evidence 批次
   * （evidenceCopy；批次失败路径也 finish 防滞留）。任何失败路径都清帧目录——不留半成品。
   * 无帧/编码失败/画面流中断显式报错（不产空视频、不误报成功）；副本失败时原件移至
   * recordings 根留存并在回执注记。
   */
  def recordStop(name: String, home: Path = homeRoot()): String = takeoverRegistry.withVerb(name) {
    val rec = Option(recordings.remove(name)).getOrElse(
      throw new IllegalStateException(s"会话 '$name' 没有进行中的录制。")
    )
    val startedAt = rec.startedAtMs
    try
      scala.util.Try(rec.conn.send("Page.stopScreencast", Json.obj()))
      rec.conn.close()
      rec.executor.shutdown()
      rec.executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
      rec.failed.foreach { f =>
        BrowserRecording.deleteTree(rec.dir)
        throw new IllegalStateException(s"录制失败（画面流中断）：$f。未产出 WebM。")
      }
      val frames =
        val st = Files.list(rec.dir)
        try
          st.iterator.asScala.toList
            .filter(p => p.getFileName.toString.endsWith(".jpg"))
            .sortBy(_.getFileName.toString)
        finally st.close()
      if frames.isEmpty then
        BrowserRecording.deleteTree(rec.dir)
        throw new IllegalStateException("录制无帧（录制期间页面无任何画面变化）——未产出 WebM。")
      val pad = BrowserRecording.padFrames(frames.size)
      val ordered = frames ++ frames.take(pad)
      val webm = rec.dir.resolve("recording.webm")
      ffmpegEncode(ordered, webm)
      val bytes = Files.size(webm)
      val durationMs = System.currentTimeMillis - startedAt
      val artifact = s"$name-${stamp()}.webm"
      BrowserEvidence.evidenceCopy("recording", webm, artifact) match
        case Some(ev) =>
          BrowserRecording.deleteTree(rec.dir)
          BrowserRecording
            .receipt(name, ev.toAbsolutePath.toString, frames.size, durationMs, bytes, rec.capped, "")
            .spaces2
        case None =>
          val kept = recordingsRoot(home).resolve(artifact)
          Files.move(webm, kept, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          BrowserRecording.deleteTree(rec.dir)
          BrowserRecording
            .receipt(
              name,
              kept.toAbsolutePath.toString,
              frames.size,
              durationMs,
              bytes,
              rec.capped,
              "evidence 副本失败；原件留存于回执路径"
            )
            .spaces2
    catch
      case e: Throwable =>
        BrowserRecording.deleteTree(rec.dir)
        throw e
  }

  /**
   * browser_close：优雅 Browser.close → 仅当 pid 仍是本会话记录的 Chrome 可执行文件时发 SIGTERM
   * （防 pid 复用误杀）→ 校验 pid 消失与端口无监听，把校验结果写进回执。profile 保留。
   */
  def close(name: String, home: Path = homeRoot()): String = takeoverRegistry.withVerb(name) {
    takeoverRegistry.remove(name)
    closeHandle(name)
    closeTabHandlesForSession(name)
    pools.remove(name)
    readRecord(home, name) match
      case None => s"no session '$name' (nothing to close)"
      case Some(r) =>
        if CdpConnection.cdpAlive(r.port) then
          CdpConnection.browserWsUrl(r.port).foreach { u =>
            Try {
              val c = CdpConnection.connect(u)
              try c.send("Browser.close")
              finally c.close()
            }
          }
        waitUntil(5000L)(!r.pid.exists(pidAlive))
        r.pid.foreach { pid =>
          if pidAlive(pid) && commandOf(pid) == r.chromePath then ProcessHandle.of(pid).get.destroy()
        }
        val pidGone = waitUntil(3000L)(!r.pid.exists(pidAlive))
        val portFree = waitUntil(3000L)(!CdpConnection.cdpAlive(r.port))
        deleteRecord(home, name)
        logger.infoSync("browser session closed", "session" -> name, "pidGone" -> pidGone.toString)
        s"closed session=$name pid_gone=$pidGone port_listener=${!portFree}"
  }

end BrowserSessions
