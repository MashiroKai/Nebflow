package nebflow.core.xfer

import cats.effect.IO
import nebflow.core.project.ProjectStore
import nebflow.shared.{NebflowLogger, PathUtil}

import scala.util.Try

/**
 * 浏览面**出口白名单**（v2 §C.4 / v2.1 阶段 1 §C.1-3）。
 *
 * `scope = "browse"` 的 FileTransfer 请求（direction=list 元数据列举 / direction=get
 * 单件取件）只服务白名单根内的路径——「防止被编排设备的任意盘读取」（v2 §C.4 原文
 * 判据）。缺省根（spec 定值）：
 *   1. 登记过的项目 workspace 目录——本机定义（origin 缺省/self）+ **绑到本机的**
 *      origin（`origin.device == 本机 deviceId` 或字面 `self`）；
 *   2. `captures/` 两个落盘根（fix3617，2026-12-01）——`dataRoot/neblink/captures`
 *      （CapturePull 回拉根）与数据根顶层 `dataRoot/captures`（DesktopObserve 截图根
 *      `captures/desktop` 的父根，工具面 "captures/" 的落盘区）；
 *   3. `uploads/`（网页附件上传根，`dataRoot/uploads`）。
 *
 * 双轨纪律：白名单**只对显式 `scope="browse"` 生效**——无 scope 键的既有调用
 * （capture 回拉 / A1 读图回拉 / 既有 FileTransfer get/put/probe）逐字节不变，
 * 存量零回归。可配追加根 = nebflow.json 顶层 `deviceShare.extraPaths`（字符串数组，
 * 宽容解码）。
 *
 * 判据核 = 纯函数（segment 前缀匹配 + canonical 单点规整），`isAllowed` 直接可测；
 * 根集 `collectRoots` 是 IO（项目注册表热读），拒绝理由**不外泄**白名单表内容。
 */
object EgressWhitelist:

  private val log = NebflowLogger.forName("nebflow.neblink.egress")

  // #3491 M2：selfId 读缝（本文件迁 core.xfer 后不可直引 neblink DeviceIdentity）。
  // 组合根（GatewayMain.runGateway）boot 一次性接线；None = 未接线 ⇒ origin.device
  // 的 contains-match 腿跳过（fail-closed：只少放行不多放行；字面 self 判据不受影响）。
  private[nebflow] var selfIdRead: Option[Option[String]] = None
  private val selfIdWarned = new java.util.concurrent.atomic.AtomicBoolean(false)

  private def currentSelfId: Option[String] =
    selfIdRead match
      case Some(v) => v
      case None =>
        if selfIdWarned.compareAndSet(false, true) then
          log.warnSync("[egress] selfId provider 未接线——origin.device contains-match 腿降级跳过（字面 self 判据不受影响）")
        None

  /** captures 根（与 `CapturePull.capturesRoot` 同值——彼处 private[tools]，此处按 spec 定值复刻并加锚点注释）。 */
  def capturesRoot: os.Path = PathUtil.dataRoot / "neblink" / "captures"

  /**
   * 数据根顶层 captures 根（fix3617，2026-12-01）：`DesktopObserve.captureDir`
   * （`<dataRoot>/captures/desktop`）的父根——工具面文案承诺的 "captures/" 落盘区
   * （派发现场 2026-12-01 04:55 拉取目标 `D:\stand-data\captures\nsim-20261201\` 即在此根下，
   * 却只因固定根表缺它被拒）。与 [[capturesRoot]]（CapturePull 回拉根）并存：
   * 设计原文 "captures/" 从未区分两个落盘区，两根都在白名单。
   */
  def dataCapturesRoot: os.Path = PathUtil.dataRoot / "captures"

  /** uploads 根（WebSocketRoutes 上传腿 `Config.NebflowHome / "uploads"` 同值）。 */
  def uploadsRoot: os.Path = PathUtil.dataRoot / "uploads"

  /** 可配追加根（nebflow.json 顶层 `deviceShare.extraPaths`；宽容解码 = Nil）。 */
  def extraPaths: List[String] =
    try
      val p = PathUtil.configJsonReadPath(PathUtil.dataRoot)
      if !os.exists(p) then Nil
      else
        io.circe.parser
          .parse(os.read(p))
          .toOption
          .flatMap(_.hcursor.downField("deviceShare").focus)
          .flatMap(_.hcursor.downField("extraPaths").as[List[String]].toOption)
          .getOrElse(Nil)
    catch case _: Throwable => Nil

  /**
   * 白名单根集（每次现算——项目注册表与配置都是热读面；量级小，无缓存需求）。
   * 不可解析的根（Try 失败）跳过并留 WARN——禁静默扩大、也禁整表失败。
   */
  def collectRoots: IO[List[os.Path]] =
    ProjectStore.listAll().flatMap { defs =>
      IO.blocking {
        val selfId = currentSelfId
        val projectRoots = defs.flatMap { pd =>
          pd.origin match
            case None => Some(pd.workspace)
            case Some(o) if nebflow.core.project.ProjectOrigin.isSelfLiteral(o.device) => Some(o.path)
            case Some(o) if selfId.contains(o.device) => Some(o.path)
            case Some(_) => None // 绑在别的设备上的项目：其 origin.path 不在本机白名单
        }
        val fixed = List(capturesRoot.toString, dataCapturesRoot.toString, uploadsRoot.toString)
        (projectRoots ++ fixed ++ extraPaths).flatMap { p =>
          Try(os.Path(PathUtil.expandTilde(p), PathUtil.dataRoot)).toOption match
            case Some(dir) => Some(normalize(dir))
            case None =>
              log.warnSync(s"[egress] whitelist root unresolvable, skipped: $p")
              None
        }
      }
    }
  end collectRoots

  /**
   * 判据（纯函数核，`allowedRoots` 注入供 spec 驱动）：路径的 segment 前缀等于某根
   * 或与某根相同 ⇒ 放行。segment 比较（os-lib 平台归一）= 目录前缀语义，天然防
   * `..`/后缀串编（`/a/bc` 不是 `/a/b` 的前缀命中）。
   */
  /**
   * 判据（纯函数核，`allowedRoots` 注入供 spec 驱动）：路径的 segment 前缀等于某根
   * 或与某根相同 ⇒ 放行。segment 比较（os-lib 平台归一）= 目录前缀语义，天然防
   * `..`/后缀串编（`/a/bc` 不是 `/a/b` 的前缀命中）。
   *
   * 🔴 实施批修正（2026-10-09，spec 承重断言抓到的真缺陷）：os-lib 的
   * `Path.segments` 是**一次性 iterator 视图**——视图 `take(...) == 视图` 是
   * 两个不同实例的恒 false 比较 ⇒ 修正前的 isAllowed 对**一切**路径（含白名单
   * 内）返回 false。修正 = 两侧 `toList` 物化后比较（ProbeIsAllowedSpec 实证
   * `taken == segs = false`、`toList == toList = true`）。
   */
  def isAllowed(path: os.Path, allowedRoots: List[os.Path]): Boolean =
    val real = normalize(path).segments.toList
    allowedRoots.exists { root =>
      val r = normalize(root).segments.toList
      real.take(r.length) == r
    }
  end isAllowed

  /**
   * browse 请求闸（FileTransferAction 的 scope=browse 分支单点）。
   * `None` = 放行；`Some(reason)` = 拒绝（可读、不外泄白名单表）。
   */
  def checkBrowseAccess(path: os.Path): IO[Option[String]] =
    collectRoots.map(roots => judge(path, roots, "browse"))

  // ===== xfer 作用域（agent 跨设备文件传输批 #3425，2026-11-29）=====

  /**
   * 🔴 测试缝：注入 xfer 根表，绕过 `collectRoots` 的生产热读（ProjectStore /
   * dataRoot / 配置文件）。`None` = 生产行为（热读）；`Some(roots)` = 纯注入
   * （离线 spec 驱动，绝不触生产数据根）。spec 在 setup 注入、teardown 复位——
   * 生产调用点从不写本缝（private[nebflow] 只为 core.tools 侧 spec 可达；登记面 =
   * agent 跨设备文件传输批 #3425）。
   */
  private[nebflow] var xferRootsOverride: Option[List[os.Path]] = None

  /**
   * xfer 请求闸（FileTransferAction 的 scope=xfer 分支单点；**读闸与写闸同一道**——
   * 设计裁定②「读写共用同一张共享根表」，与 browse 同源但语义分立：browse 只读，
   * xfer 读写双向）。
   * `None` = 放行；`Some(reason)` = 拒绝（可读、不外泄白名单表；零字节零元数据外泄）。
   */
  def checkXferAccess(path: os.Path): IO[Option[String]] =
    xferRootsOverride match
      case Some(roots) => IO.pure(judge(path, roots, "xfer"))
      case None => collectRoots.map(roots => judge(path, roots, "xfer"))

  /** 闸核（browse 与 xfer 共用；scope 词只进日志与拒绝文案）。 */
  private def judge(path: os.Path, roots: List[os.Path], scope: String): Option[String] =
    if isAllowed(path, roots) then None
    else
      log.warnSync(s"[egress] $scope request DENIED (path outside share whitelist): ${normalize(path)}")
      Some(
        s"path is outside the device share whitelist: ${normalize(path)} " +
          s"($scope scope is limited to registered project workspaces, captures and uploads)"
      )

  // ===== project: 寻址（xfer 批；目标端/本端注册表解析单点） =====

  /**
   * `project:<名>/<相对>` 寻址解析（xfer 批设计 §4.4）：
   *
   *   - **Right(None)**：不是 `project:` 形态 ⇒ 调用方按普通路径继续（逐字节不变的
   *     既有行为）；
   *   - **Right(Some(p))**：解析成功 ⇒ 返回规范化绝对路径；
   *   - **Left(reason)**：是 `project:` 形态但解析不出（未知项目名 / 该项目 origin
   *     绑在**别的设备**上——它的 workspace 在那台机器的盘上，本机注册表无权代答）
   *     ⇒ 显式结构化拒绝，禁静默回落。
   *
   * 解析判据与共享根表同源（origin 绑定：None / self 字面 / 绑到本机 deviceId 三态
   * 可用，其余拒绝）。相对段判据：拒绝 `..` / `.` / 空段 / 反斜杠段（穿越先拒词法，
   * canonical 白名单闸兜底）。
   */
  def resolveProjectAddress(spec: String): IO[Either[String, Option[os.Path]]] =
    val trimmed = Option(spec).getOrElse("").trim
    if !trimmed.startsWith("project:") then IO.pure(Right(None))
    else
      val body = trimmed.stripPrefix("project:")
      val (name, rel) = body.indexOf('/') match
        case -1 => (body, "")
        case i =>
          val n = body.substring(0, i)
          val r = body.substring(i + 1)
          val rr = if r.endsWith("/") then r.substring(0, r.length - 1) else r
          (n, rr)
      val nameOk = name.nonEmpty
      val relSegs = if rel.isEmpty then Nil else rel.split("/").toList
      val relOk = relSegs.forall(s => s.nonEmpty && s != "." && s != ".." && !s.contains('\\'))
      if !nameOk || !relOk then
        IO.pure(
          Left(
            s"invalid project address '$spec' (expect project:<name>/<relative-path>; " +
              "relative path segments must be non-empty and must not contain '..', '.', or backslashes)"
          )
        )
      else
        ProjectStore.listAll().flatMap { defs =>
          val hit = defs.filter(_.name == name) match
            case Nil => defs.filter(_.name.equalsIgnoreCase(name))
            case exact => exact
          hit match
            case Nil =>
              IO.pure(Left(s"project:<name> '$name' is not registered on this device — nothing to resolve"))
            case pd :: Nil =>
              val selfId = currentSelfId
              pd.origin match
                case None => IO.pure(Right(Some(join(pd.workspace, relSegs))))
                case Some(o) if nebflow.core.project.ProjectOrigin.isSelfLiteral(o.device) =>
                  IO.pure(Right(Some(join(o.path, relSegs))))
                case Some(o) if selfId.contains(o.device) => IO.pure(Right(Some(join(o.path, relSegs))))
                case Some(o) =>
                  IO.pure(
                    Left(
                      s"project '$name' is bound to device '${o.device}' — its workspace lives on that machine's disk " +
                        "and is not addressable as project:<name> from this device"
                    )
                  )
            // 收尾兜底（Nil 与单件已被上文接收 ⇒ 此处必 ≥2 件）——编译器可证的穷尽形态。
            case many =>
              IO.pure(
                Left(s"project:<name> '$name' matches ${many.size} registered projects (case fold) — refusing to guess")
              )
          end match
        }
    end if
  end resolveProjectAddress

  /** workspace/origin 根 + 相对段拼接（根先 expandTilde，段已过词法闸）。 */
  private def join(root: String, relSegs: List[String]): os.Path =
    relSegs.foldLeft(os.Path(PathUtil.expandTilde(root.trim), PathUtil.dataRoot))((acc, s) => acc / s)

  /**
   * 单点规整：canonical 化（解 `..`/别名差异归一，前缀比较防穿越的既定手法）。
   *
   * 🔴 fix3617（2026-12-01）：`File.getCanonicalPath` 在 Windows 上**不解析 NTFS
   * junction**（现场实测：`C:\Users\admin\.stand` → `D:\stand-data` 是 junction，
   * reparse tag 0xa0000003，`Files.isSymbolicLink=false`，canonical **原样返回**；
   * MSYS bash 的 `lrwxrwxrwx` 展示造成「符号链接已解析」的错觉）。生产 dataRoot 取
   * `~/.stand` junction 拼写 ⇒ 根表全是 junction 拼写，真实侧拼写的请求路径永远
   * 匹配不上（别名两侧不一致，`D:\stand-data\captures\…` 被误拒）。
   * 修正 = 最深**存在**祖先 `Files.toRealPath`（junction/symlink 穿透）+ 不存在尾段
   * 拼回——白名单闸判据先行、常在落盘前跑，目标文件往往还没建，不能直接对整条路径
   * toRealPath。解析失败（盘不存在等）回退既有 getCanonicalPath（行为不回退）。
   */
  def normalize(p: os.Path): os.Path =
    Try(realPath(p)).getOrElse(Try(os.Path(p.toIO.getCanonicalPath)).getOrElse(p))

  /** 穿透别名（junction/symlink）的规整：最深存在祖先 toRealPath，尾段原样拼回。 */
  private def realPath(p: os.Path): os.Path =
    val nio = p.toNIO.normalize()
    var cur = nio
    var tail = List.empty[String]
    while !java.nio.file.Files.exists(cur) && cur.getParent != null do
      tail = cur.getFileName.toString :: tail
      cur = cur.getParent
    val real = cur.toRealPath() // 整条存在 = 一步穿透；部分存在 = 祖先穿透（其余是纯拼写尾段）
    os.Path(tail.foldLeft(real)((acc, s) => acc.resolve(s)))
  end realPath

end EgressWhitelist
