package nebflow.neblink.misc

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.xfer.EgressWhitelist
import nebflow.dropbox.{ChunkedTransfer, DropboxUtil}
import nebflow.neblink.core.*
import nebflow.neblink.relay.*
import nebflow.shared.{AttachContract, PathUtil}

/**
 * Handler for the "FileTransfer" action — direct file IO that bypasses ToolRegistry.
 *
 * Used by both the relay tunnel (NeblinkRelayTunnel.handleRelayRequest) and the
 * P2P remote-exec endpoint (RestApiRoutes) so cross-network file transfers work
 * via relay when the direct P2P HTTP endpoints are unreachable.
 *
 * Params（**legacy 形态，逐字节不变**）:
 *   - direction: "get" (read file, return base64) or "put" (write base64 to file)
 *   - path: file path (relative to project root, or absolute after tilde expansion)
 *   - content: base64-encoded content (required for "put")
 *   - overwrite: whether to overwrite existing file (default false)
 *
 * 附件腿批（2026-09-12）新增**分块形态**（同 action，靠 params 是否带分块键区分）:
 *   - `chunkIndex` / `totalBytes` / `chunkSize` / `chunkSha256` / `wholeSha256` ⇒ 分块 put；
 *   - `direction = "probe"` ⇒ 断点续传探针（返回权威 offset + 重算前缀摘要）。
 *
 * **向后兼容**：不带分块键的 `put` 走的就是原来的整件路径（含 `overwrite` 语义与
 * `Missing content for put` 文案）——旧发送端零回归（兼容矩阵 §3.9）。
 *
 * 语义**收紧**（不变量 I2/I3/I4）：分块 put 必须**接收端自算**块摘要与整件摘要，
 * 禁「内容相同所以摘要相等」的自证；一切失败路径返回结构化错误（不静默）。
 *
 * 通道能力**保留**：本 action、`NeblinkClient.relayTransferGet|Put`、
 * `/api/neblink/transfer`、`NeblinkService.receiveFile|sendFile` 一个不删。
 *
 * ── v2.1 阶段 1（spec §C.1-3 / §C.2 / §C.4）新增 `direction=list` ──
 *
 *   - `direction=list` ⇒ **元数据目录列举**（name/type/size/mtime/broken），
 *     **不传字节、不拉全量内容**——文件浏览器远端目录面的接收端（无感面②）。
 *   - **出口白名单**（v2 §C.4）：`scope = "browse"` 的请求（list 与 get 同闸）只
 *     服务白名单根内的路径——登记过的项目 workspace（本机定义 + 绑到本机的
 *     origin）+ captures/ + uploads/（+ 配置追加根）。**无 `scope` 键的既有调用
 *     逐字节不变**（capture 回拉 / A1 读图回拉等既有腿零回归——双轨灰度）。
 */
object FileTransferAction:

  private val log = nebflow.shared.NebflowLogger.forName("nebflow.neblink.xfer")

  /** 浏览面 scope 键（新面专用；缺省无键 = legacy 语义零变化）。 */
  val ScopeBrowse = "browse"

  /**
   * xfer 作用域键（agent 跨设备文件传输批 #3425，2026-11-29）：带此键的
   * get/list/probe/put 请求在**本端**各过一道共享根白名单闸（`EgressWhitelist`
   * 与 browse 同源一张表），put 另走 temp 落盘 + 整件摘要校验后 commit 的安全落盘
   * 分支；**不带此键的既有调用逐字节不变**（双轨灰度，browse 批先例）。
   */
  // #3491 M2 层修复：ScopeXfer / xferPartName / XferConflictPolicy 上提至
  // nebflow.core.xfer.FileTransferAction 单源（core.tools 改引 core；本对象经
  // export 保持 API 逐字节不变——neblink 内部与测试零涟漪）。
  export nebflow.core.xfer.FileTransferAction.{ScopeXfer, xferPartName, XferConflictPolicy}

  /** xfer part 文件判据（词法；孤儿清点用——`<名>.__xfer-<tid8>.part`）。 */
  private def isXferPartName(name: String): Boolean =
    val idx = name.lastIndexOf(".__xfer-")
    idx > 0 && name.endsWith(".part")

  def handle(params: JsonObject): IO[Either[String, Json]] =
    val direction = params("direction").flatMap(_.asString).getOrElse("get")
    val pathStr = params("path").flatMap(_.asString).getOrElse("")
    val contentB64 = params("content").flatMap(_.asString).getOrElse("")
    val overwrite = params("overwrite").flatMap(_.asBoolean).getOrElse(false)
    val scope = params("scope").flatMap(_.asString).getOrElse("")

    if pathStr.isEmpty then IO.pure(Left("Missing path"))
    else if direction == "list" then handleList(pathStr, scope, params)
    else
      val expanded = PathUtil.expandTilde(pathStr)
      val pathEither =
        if PathUtil.isAbsolute(expanded) then
          try Right(PathUtil.resolvePath(expanded))
          catch case e: Exception => Left(s"Invalid path: $expanded")
        else
          try Right(os.pwd / os.RelPath(expanded))
          catch case e: Exception => Left(s"Invalid path: $expanded")

      pathEither match
        case Left(err) => IO.pure(Left(err))
        case Right(path) =>
          // v2 §C.4 出口白名单：只对**显式 browse scope** 生效（新浏览器面专用）。
          // 判据拒绝先行（在既有分支之前——白名单外的 browse 请求零字节、零元数据外泄）。
          if scope == ScopeBrowse then
            EgressWhitelist.checkBrowseAccess(path).flatMap {
              case Some(reason) => IO.pure(Left(reason))
              case None => handleLegacyAndChunked(direction, path, pathStr, contentB64, overwrite, params)
            }
          // xfer 作用域（#3425）：读闸/写闸 + put 走 temp→commit 分支（与 legacy 双轨，
          // 无 scope 键的调用在本分支之前就已按原样路由——零回归）。
          else if scope == ScopeXfer then handleXfer(direction, path, pathStr, contentB64, overwrite, params)
          else handleLegacyAndChunked(direction, path, pathStr, contentB64, overwrite, params)

      end match

    end if

  end handle

  /** 既有 get/put/probe/分块分支（原 handle 体逐字，行为零变化）。 */
  private def handleLegacyAndChunked(
    direction: String,
    path: os.Path,
    pathStr: String,
    contentB64: String,
    overwrite: Boolean,
    params: JsonObject
  ): IO[Either[String, Json]] =
    direction match
      case "probe" =>
        // 续传探针：权威 offset = 落盘实际长度；前缀摘要**重算**（不信任何持久化字段）。
        IO.blocking {
          val size = if os.exists(path) && os.isFile(path) then os.size(path) else 0L
          Right(
            Json.obj(
              "bytesReceived" -> size.asJson,
              "totalBytes" -> params("totalBytes").flatMap(_.asNumber).flatMap(_.toLong).getOrElse(size).asJson,
              "prefixSha256" -> ChunkedTransfer.hashFileStreaming(path, size).asJson
            )
          )
        }.handleErrorWith(e => IO.pure(Left(msgOf(e))))
      case "get" if hasChunkParams(params) =>
        // M2（2026-10-20）：浏览取件**分块拉取腿**的服务端（收端 = RemoteExecutor
        // BrowseGetLoop 逐块拉）。键集与分块 put 同族（chunkIndex/chunkSize），另加
        // `wantWholeSha256`（会话首请求 ⇒ 对端流式自算整件摘要一次付清）。旧发送端
        // 从不带这些键 ⇒ 本分支不可达，legacy 整件 get 逐字节不变（零回归）。
        IO.blocking(chunkedGet(path, pathStr, params)).handleErrorWith(e => IO.pure(Left(msgOf(e))))
      case "put" if hasChunkParams(params) =>
        IO.blocking(chunkedPut(params, path, contentB64, overwrite)).handleErrorWith(e => IO.pure(Left(msgOf(e))))
      case _ =>
        // ===== legacy 整件路径（**与今天逐字节一致**）=====
        IO.blocking {
          direction match
            case "get" =>
              if !os.exists(path) || !os.isFile(path) then Left(s"File not found: $pathStr")
              else
                val content = os.read.bytes(path)
                val b64 = java.util.Base64.getEncoder.encodeToString(content)
                Right(Json.obj("content" -> b64.asJson, "size" -> content.length.asJson))
            case "put" =>
              if contentB64.isEmpty then Left("Missing content for put")
              else
                val content = java.util.Base64.getDecoder.decode(contentB64)
                if !overwrite && os.exists(path) then Left(s"File exists: $pathStr (use overwrite)")
                else legacyPutPreservingExisting(path, content)
            case other => Left(s"Unknown direction: $other")
        }.handleErrorWith(e => IO.pure(Left(msgOf(e))))
  end handleLegacyAndChunked

  // ===== xfer 作用域（agent 跨设备文件传输批 #3425，2026-11-29）=====
  //
  // 设计：agent-cross-device-file-transfer-design__20261129_155541（设计 §4.1-§4.4）。
  // 授权分层 L0 ≠ L1：设备级鉴权（legacy get/put 的既有面，本文件对其零改动）不等于
  // 传输作用域授权——xfer 请求在**本端**各过一道共享根白名单闸（`EgressWhitelist`
  // .checkXferAccess，与 browse 同源一张表），put 另走「temp 落盘（归属 token 内嵌名中）
  // → 末块整件摘要（接收端自算）→ commit（同目录 move）」的安全落盘分支。
  // 回执一律带 `scopeApplied="xfer"`（**对端引擎支持判据**——旧引擎无此键，发送侧据此
  // 显式 `PEER_TOO_OLD`，禁静默降级 legacy 任意路径腿）。

  // （XferConflictPolicy 已随上方 export 单源化至 nebflow.core.xfer.FileTransferAction。）

  /** xfer 结构化错误体（`AttachError` JSON 串；禁裸文案——发送侧按码分类）。 */
  private def xferError(
    code: String,
    message: String,
    phase: String = "gate",
    path: Option[String] = None
  ): String =
    AttachContract.AttachError(code, message, phase = phase, path = path).toJson.noSpaces

  /** 放行回执统一带 `scopeApplied="xfer"`（对端能力判据，发送侧单点检查）。 */
  private val XferAppliedMarker: Json = Json.obj("scopeApplied" -> "xfer".asJson)

  /**
   * xfer 分支单点：① `project:<名>/<相对>` 寻址（**本端**注册表解析，设计 §4.4——
   * 调用方不必知道本端绝对路径）；② 共享根白名单闸（读与写同一道）；③ 按 direction
   * 分派：put 走 temp→commit 安全落盘，get/probe/list 复用既有分支 + `scopeApplied`
   * 标记（结构化错误原样透传，不带标记——发送侧的 PEER_TOO_OLD 判据只在放行回执上）。
   */
  private def handleXfer(
    direction: String,
    path: os.Path,
    pathStr: String,
    contentB64: String,
    overwrite: Boolean,
    params: JsonObject
  ): IO[Either[String, Json]] =
    EgressWhitelist.resolveProjectAddress(pathStr).flatMap {
      case Left(reason) =>
        IO.pure(
          Left(xferError(AttachContract.Codes.InvalidArgument, reason, phase = "address", path = Some(pathStr)))
        )
      case Right(resolved) =>
        val effectivePath = resolved.getOrElse(path)
        EgressWhitelist.checkXferAccess(effectivePath).flatMap {
          case Some(reason) =>
            IO.pure(
              Left(
                xferError(
                  AttachContract.Codes.XferScopeDenied,
                  reason,
                  phase = "gate",
                  path = Some(EgressWhitelist.normalize(effectivePath).toString)
                )
              )
            )
          case None =>
            direction match
              case "put" =>
                IO
                  .blocking(xferPut(effectivePath, pathStr, contentB64, overwrite, params))
                  .handleErrorWith(e => IO.pure(Left(msgOf(e))))
              case "get" =>
                handleLegacyAndChunked("get", effectivePath, pathStr, "", false, params).map(markXferReply)
              case "probe" =>
                handleLegacyAndChunked("probe", effectivePath, pathStr, "", false, params).map(markXferReply)
              case other => IO.pure(Left(s"Unknown direction: $other"))
            end match
        }
    }
  end handleXfer

  /** 放行回执补 `scopeApplied="xfer"`；结构化错误原样透传（判据只在放行回执上）。 */
  private def markXferReply(out: Either[String, Json]): Either[String, Json] = out match
    case Right(json) => Right(json.deepMerge(XferAppliedMarker))
    case left => left

  /** 孤儿 part 的 TTL（与 .stand/tmp 同一个作者给定数：7 天）。 */
  private val XferPartTtlMs: Long = 7L * 24 * 60 * 60 * 1000

  /**
   * 目录级孤儿 part 清点（惰性、有界）：xfer **新建** part 时，同目录里 mtime 早于
   * TTL 的 `.__xfer-*.part` 清掉。best-effort（单件失败不中断、不掩盖主路径结果）；
   * 绝不触碰本流 part（`keep`）与非 part 文件。不做启动全库扫描（工作区体量不可控）：
   * 孤儿只在有过写入的目录产生 ⇒ 清点责任随写入点走（DropboxService 清孤儿先例的
   * 「活跃引用表」在 xfer 无对应物，mtime TTL 是保守替代——在传 part 的 mtime 随块推进）。
   */
  private def sweepStaleXferParts(dir: os.Path, keep: String): Unit =
    var removed = 0
    try
      val cutoff = System.currentTimeMillis() - XferPartTtlMs
      os.list(dir).foreach { p =>
        val name = p.last
        if name != keep && isXferPartName(name) then
          try
            if os.mtime(p) < cutoff then
              os.remove(p)
              removed += 1
          catch case _: Exception => ()
      }
    catch case _: Exception => ()
    if removed > 0 then log.infoSync(s"[xfer] swept $removed stale xfer part file(s) in ${dir.toString}")

  /**
   * xfer 作用域 put：**先校验、temp 落盘、末块整件摘要通过后 commit**。
   *   - 形态闸：只收分块形态（整件 base64 put 是 legacy 形态——无 scope 键轨道，不混轨）；
   *   - `transferId` 必带（temp part 名内嵌前 8 位 = 归属自证，跨接收端重启可续）；
   *   - 分块语义**原样复用** [[chunkedPut]]（先校验后落盘、幂等 no-op、gap 拒绝、
   *     接收端自算块/整件摘要、不符删 part）——本方法只加：part 命名、fail 策略的
   *     首块早判（fail-fast 零浪费）、末块 commit（冲突三策略）与 `landedPath` 回执；
   *   - 默认不覆盖：`onConflict` 缺省 fail ⇒ commit 点目标已存在 ⇒ 拒 `FILE_EXISTS`
   *     （零写零删目标；part 保留，同 transferId 重试可续）。
   */
  private def xferPut(
    path: os.Path,
    pathStr: String,
    contentB64: String,
    overwrite: Boolean,
    params: JsonObject
  ): Either[String, Json] =
    if !hasChunkParams(params) then
      Left(
        xferError(
          AttachContract.Codes.InvalidArgument,
          "xfer scope put requires the chunked form (chunkIndex/chunkSize/totalBytes); the whole-file base64 put is the legacy no-scope shape",
          phase = "transfer",
          path = Some(pathStr)
        )
      )
    else
      val tidOpt = transferIdToken(params)
      val policy = XferConflictPolicy.parse(params, overwrite)
      (tidOpt, policy) match
        case (None, _) =>
          Left(
            xferError(
              AttachContract.Codes.InvalidArgument,
              "xfer scope put requires transferId — the temp part name embeds its first 8 chars as the ownership token (resume across receiver restarts depends on it)",
              phase = "transfer",
              path = Some(pathStr)
            )
          )
        case (_, Left(reason)) =>
          Left(xferError(AttachContract.Codes.InvalidArgument, reason, phase = "transfer", path = Some(pathStr)))
        case (Some(tid), Right(pol)) =>
          // 线上路两种形态（同一闸、同一 commit 纪律）：
          //   ① **目标实名**——对端引擎自行派生 temp（直连 agent 客户端形态）；
          //   ② **part 实名**——temp 命名由发送端单点持有（DeviceXferService 直驱形态：
          //      服务端 probe/续传/幂等末块全链围绕 part 路径，禁双源算名）。
          // 形态②下 temp = 请求路径本身，dest = 同目录去记号实名（闸已覆盖该目录）。
          val parent = path / os.up
          val partShaped = isXferPartName(path.last)
          val temp = if partShaped then path else parent / xferPartName(path.last, tid)
          val dest =
            if partShaped then
              val idx = path.last.lastIndexOf(".__xfer-")
              parent / path.last.substring(0, idx)
            else path
          if os.exists(dest) && os.isDir(dest) then
            Left(
              xferError(
                AttachContract.Codes.InvalidArgument,
                s"target $pathStr is a directory — xfer put writes a file",
                phase = "transfer",
                path = Some(dest.toString)
              )
            )
          else
            val chunkIndex = params("chunkIndex").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(0)
            val freshPart = !os.exists(temp)
            // 首块早判（fail 策略 fail-fast：目标已存在 ⇒ 第一块就拒，零字节浪费；
            // commit 点仍复核——首判与 commit 之间的窗口由 commit 点兜住）。
            if pol == XferConflictPolicy.Fail && chunkIndex == 0 && freshPart && os.exists(dest) && os.isFile(dest) then
              Left(
                xferError(
                  AttachContract.Codes.FileExists,
                  s"target already exists: ${dest.toString} and onConflict=fail (the default) — nothing written, nothing deleted; " +
                    "pass onConflict=overwrite or autoRename explicitly to replace/keep-both",
                  phase = "commit",
                  path = Some(dest.toString)
                )
              )
            else
              ensureParentDir(temp) match
                case Left(reason) => Left(reason)
                case Right(_) =>
                  if freshPart && chunkIndex == 0 then sweepStaleXferParts(parent, keep = temp.last)
                  // 分块语义原样复用 chunkedPut（overwrite=true：part 名带 token = 本流自证；
                  // R5 的「不存在且 overwrite=false」拒绝支因此不可达——xfer 的续传语义
                  // 由归属判据而非 overwrite 键承载）。
                  val patched = params.deepMerge(JsonObject("overwrite" -> true.asJson))
                  chunkedPut(patched, temp, contentB64, overwrite = true) match
                    case Left(err) => Left(err)
                    case Right(ack) =>
                      val bytesNow = ack.hcursor.downField("bytesReceived").as[Long].getOrElse(0L)
                      val totalBytes = params("totalBytes").flatMap(_.asNumber).flatMap(_.toLong).getOrElse(0L)
                      if bytesNow >= totalBytes && totalBytes >= 0L then commitXferTemp(temp, dest, pol, ack)
                      else Right(ack.deepMerge(XferAppliedMarker))
                  end match
            end if
      end match

    end if
  end xferPut

  /**
   * commit（temp → 目标名，同目录 move）：冲突三策略的**唯一执行点**。
   *   - Fail：目标已存在 ⇒ 拒 `FILE_EXISTS`（零写零删目标；part 保留）；
   *   - Overwrite：`os.move(replaceExisting)` 显式覆盖（调用方显式要求过）；
   *   - AutoRename：唯一算名点 `DropboxUtil.occupyConflictFreeName`（原件零损）。
   * 回执在末块 ack 之上补 `scopeApplied` + `landedPath`（canonical 实名——G2 关闭）+
   * `renamed`（autoRename 真改了名才 true——回执实名与请求名不同的显式标志）。
   */
  private def commitXferTemp(
    temp: os.Path,
    target: os.Path,
    policy: XferConflictPolicy,
    ack: Json
  ): Either[String, Json] =
    try
      val resolved: Either[String, os.Path] = policy match
        case XferConflictPolicy.Fail =>
          if os.exists(target) then
            Left(
              xferError(
                AttachContract.Codes.FileExists,
                s"target appeared during the transfer: ${target.toString} and onConflict=fail (the default) — " +
                  "nothing written, nothing deleted; the temp part is kept for a same-transferId retry",
                phase = "commit",
                path = Some(target.toString)
              )
            )
          else Right(target)
        case XferConflictPolicy.Overwrite => Right(target)
        case XferConflictPolicy.AutoRename =>
          if !os.exists(target) then Right(target)
          else DropboxUtil.occupyConflictFreeName(target / os.up, target.last, java.time.ZonedDateTime.now())
      resolved.flatMap { dest =>
        // AutoRename 的 dest 是 occupyConflictFreeName 刚以 CREATE_NEW 占下的**本流占位空件**
        // ——move 必须替换它；「原件零损」由新名唯一性保证，不押在 replaceExisting 上。
        os.move(temp, dest, replaceExisting = policy != XferConflictPolicy.Fail)
        val landed = EgressWhitelist.normalize(dest).toString
        Right(
          ack
            .deepMerge(XferAppliedMarker)
            .deepMerge(
              Json.obj(
                "landedPath" -> landed.asJson,
                "renamed" -> (dest.last != target.last).asJson
              )
            )
        )
      }
    catch
      case e: Exception =>
        // commit 失败：part 保留（可续），目标零触碰，结构化报错（禁静默）。
        Left(
          xferError(
            AttachContract.Codes.InvalidArgument,
            s"commit failed for ${target.toString}: ${msgOf(e)} (the temp part is kept — a same-transferId retry resumes)",
            phase = "commit",
            path = Some(target.toString)
          )
        )
  end commitXferTemp

  /**
   * `direction=list`（v2.1 阶段 1 §C.1-3）：远端目录**仅元数据**——逐件独立 stat
   * （坏件降级 broken=true，同 gateway `FsOps.listDirEntries` 的容错先例），返回
   * `entries[{name,type,size,mtime,broken}]`。**零字节流动**：目录面永远只有元数据
   * （C.2 批量边界：「系统从不因浏览目录而预取」）。
   *
   * ── 增量化（file-list-incremental 批 2026-12-01）──
   *   - 全量响应 additive 附 `listDigest`：排序后条目序列（name/type/size/mtime）
   *     的稳定哈希（sha256 hex 前 32 位）；
   *   - 请求带 `ifListDigest` 且与当前摘要一致 ⇒ **304 语义空响应**：
   *     `{path, listDigest, notModified:true}`，**零 entries**（计费腿 ~百字节）；
   *   - **老对端兼容（双向）**：旧发起端从不带探针键 ⇒ 永远全量（additive 字段被
   *     忽略，零回归）；新发起端对旧执行端 ⇒ 旧执行端忽略未知键全量返回（无
   *     `listDigest` 字段，发起端当全量用，优雅退回，零报错）。
   *   - stat 仍在执行端发生（摘要必须基于「现在」的目录态）——省的是**网络字节**，
   *     不是执行端 IO。
   */
  private def defaultWindowsRoots(): Seq[String] =
    Option(java.io.File.listRoots())
      .map(_.toSeq.filter(f => f.exists() && f.isDirectory).map(_.getAbsolutePath))
      .getOrElse(Seq.empty)

  private[neblink] def handleListWithEnv(
    pathStr: String,
    scope: String,
    params: JsonObject,
    isWindows: Boolean,
    windowsRoots: () => Seq[String]
  ): IO[Either[String, Json]] =
    val trimmed = pathStr.trim
    if isWindows && (trimmed == "/" || trimmed == "\\") then
      handleWindowsDriveRoots(scope, params, windowsRoots)
    else
      val rawExpanded = PathUtil.expandTilde(trimmed)
      // Bare drive letter (e.g. "C:") must normalize to "C:\" on Windows so
      // java.nio.file.Paths.get does not treat it as a drive-relative path.
      val expanded =
        if isWindows && rawExpanded.length == 2 && rawExpanded.charAt(1) == ':' && rawExpanded.charAt(0).isLetter then
          s"$rawExpanded\\"
        else rawExpanded
      val pathEither =
        if PathUtil.isAbsolute(expanded) then
          try Right(PathUtil.resolvePath(expanded))
          catch case e: Exception => Left(s"Invalid path: $expanded")
        else
          try Right(os.pwd / os.RelPath(expanded))
          catch case e: Exception => Left(s"Invalid path: $expanded")

      pathEither match
        case Left(err) => IO.pure(Left(err))
        case Right(path) =>
          val gate: IO[Option[String]] =
            if scope == ScopeBrowse then EgressWhitelist.checkBrowseAccess(path)
            else if scope == ScopeXfer then EgressWhitelist.checkXferAccess(path)
            else IO.pure(None) // legacy list（无 scope 键）：不设白名单（新方向，无存量调用方）
          gate.flatMap {
            case Some(reason) =>
              IO.pure(
                Left(
                  if scope == ScopeXfer then
                    xferError(
                      AttachContract.Codes.XferScopeDenied,
                      reason,
                      phase = "gate",
                      path = Some(EgressWhitelist.normalize(path).toString)
                    )
                  else reason
                )
              )
            case None =>
              IO.blocking {
                if !os.exists(path) then Left(s"Directory not found: $pathStr")
                else if !os.isDir(path) then Left(s"Not a directory: $pathStr")
                else
                  val rows = os
                    .list(path)
                    .map { p =>
                      val stat = scala.util.Try {
                        val isDir = os.isDir(p)
                        if isDir then (isDir, 0L, 0L) else (isDir, os.size(p), os.mtime(p))
                      }.toOption
                      stat match
                        case Some((isDir, size, mtime)) => (p.last, isDir, size, mtime, false)
                        case None => (p.last, false, 0L, 0L, true)
                    }
                    .sortBy { case (name, isDir, _, _, _) => (if isDir then 0 else 1, name.toLowerCase) }
                    .toSeq
                  val digest = listDigestOf(rows)
                  val entries = rows
                    .map { case (name, isDir, size, mtime, broken) =>
                      Json.obj(
                        "name" -> name.asJson,
                        "type" -> (if isDir then "dir" else "file").asJson,
                        "size" -> size.asJson,
                        "mtime" -> mtime.asJson,
                        "broken" -> broken.asJson
                      )
                    }
                  params("ifListDigest").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
                    case Some(probe) if probe == digest =>
                      // 304 语义：摘要一致 ⇒ 目录自上次列举以来未变 ⇒ 零 entries。
                      Right(
                        Json.obj(
                          "path" -> path.toString.asJson,
                          "listDigest" -> digest.asJson,
                          "notModified" -> true.asJson
                        )
                      )
                    case _ =>
                      // 全量（含：不带探针键的老发起端 / 摘要不符的过期探针）——additive 摘要。
                      Right(
                        Json.obj(
                          "path" -> path.toString.asJson,
                          "entries" -> entries.asJson,
                          "listDigest" -> digest.asJson
                        )
                      )
              }.handleErrorWith(e => IO.pure(Left(msgOf(e))))
          }
      end match
    end if
  end handleListWithEnv

  private def handleWindowsDriveRoots(
    scope: String,
    params: JsonObject,
    windowsRoots: () => Seq[String]
  ): IO[Either[String, Json]] =
    val allowedDrivesIO: IO[Option[Set[String]]] =
      if scope == ScopeBrowse then
        EgressWhitelist.collectRoots.map { roots =>
          Some(roots.flatMap { r =>
            val s = r.toString
            if s.length >= 2 && s.charAt(1) == ':' then Some(s.take(2).toUpperCase) else None
          }.toSet)
        }
      else if scope == ScopeXfer then
        val rootsIO = EgressWhitelist.xferRootsOverride match
          case Some(roots) => IO.pure(roots)
          case None => EgressWhitelist.collectRoots
        rootsIO.map { roots =>
          Some(roots.flatMap { r =>
            val s = r.toString
            if s.length >= 2 && s.charAt(1) == ':' then Some(s.take(2).toUpperCase) else None
          }.toSet)
        }
      else IO.pure(None)

    allowedDrivesIO.flatMap { allowedOpt =>
      IO.blocking {
        val drives = windowsRoots()
          .map(_.trim)
          .filter(_.nonEmpty)
          .distinct
          .filter { d =>
            allowedOpt match
              case None => true
              case Some(allowed) => d.length >= 2 && allowed.contains(d.take(2).toUpperCase)
          }
          .sortBy(_.toLowerCase)

        val rows = drives.map(d => (d, true, 0L, 0L, false))
        val digest = listDigestOf(rows)
        val entries = rows.map { case (name, _, size, mtime, broken) =>
          Json.obj(
            "name" -> name.asJson,
            "type" -> "dir".asJson,
            "size" -> size.asJson,
            "mtime" -> mtime.asJson,
            "broken" -> broken.asJson
          )
        }
        params("ifListDigest").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
          case Some(probe) if probe == digest =>
            Right(
              Json.obj(
                "path" -> "/".asJson,
                "listDigest" -> digest.asJson,
                "notModified" -> true.asJson
              )
            )
          case _ =>
            Right(
              Json.obj(
                "path" -> "/".asJson,
                "entries" -> entries.asJson,
                "listDigest" -> digest.asJson
              )
            )
      }.handleErrorWith(e => IO.pure(Left(msgOf(e))))
    }
  end handleWindowsDriveRoots

  private def handleList(pathStr: String, scope: String, params: JsonObject): IO[Either[String, Json]] =
    handleListWithEnv(pathStr, scope, params, PathUtil.isWindowsOs, defaultWindowsRoots)

  /**
   * list 摘要（增量化批）：排序后条目序列的稳定哈希——逐条 `name\ntype\nsize\nmtime\n`
   * 喂入 sha256，hex 前 32 位。排序复用 handleList 的既有键（目录先 + 名次典序），
   * 增删/改名/size 变/mtime 变任一即破摘要；broken 条目以 size=0/mtime=0 参与
   * （stat 恢复成功后 size/mtime 变化同样破摘要）。32 位 hex（128 bit）对目录条目
   * 序列的碰撞面与全量哈希同阶（生日界 ~2^64 目录版本，远超现实）。
   */
  private def listDigestOf(rows: Seq[(String, Boolean, Long, Long, Boolean)]): String =
    val md = java.security.MessageDigest.getInstance("SHA-256")
    rows.foreach { case (name, isDir, size, mtime, _) =>
      md.update(s"$name\n${if isDir then "dir" else "file"}\n$size\n$mtime\n".getBytes("UTF-8"))
    }
    md.digest().map("%02x".format(_)).mkString.take(32)

  /**
   * legacy 整件 put 的**撞名保护**（dropnam 批 · 作者 2026-09-19 裁定② 明确要求本分支也在保护面内）：
   *   - 目标不存在（或不是普通文件）⇒ 与今天**逐字节一致**（原样写入 / 原样报错）；
   *   - 目标**是已存在的普通文件** ⇒ **改名保留新件、原件零损** —— 既有的 `os.write` 会
   *     truncate 覆盖它（分块腿的 `os.remove.all` 与它同族），本函数改为写入一个
   *     **冲突无关的新名**（唯一算名点 `DropboxUtil.occupyConflictFreeName`，名字生成仍只在
   *     `DropboxUtil.finalNameCandidate` 一处）。
   *
   * ⚠️ 已知面（登记，非静默）：改写后的落点**不是**调用方请求的那个名字（这正是「原件零损」的
   * 代价）；收端台账/通报面因该腿不经 `commitTempFile` 而无从观测此新名 ⇒ 该兼容格的
   * `savedPath` 为空串（前端保持不可点）。数据零损优先。
   */
  private def legacyPutPreservingExisting(path: os.Path, content: Array[Byte]): Either[String, Json] =
    if !os.exists(path) || !os.isFile(path) then
      os.write(path, content, createFolders = true)
      Right(Json.obj("size" -> content.length.asJson))
    else
      DropboxUtil.occupyConflictFreeName(path / os.up, path.last, java.time.ZonedDateTime.now()) match
        case Left(reason) => Left(reason)
        case Right(fresh) =>
          try
            os.write.over(fresh, content)
            Right(Json.obj("size" -> content.length.asJson))
          catch
            case e: Exception =>
              // 刚占据的 0 字节新名 ⇒ 清掉（既有件自始至终未被触碰）。
              try os.remove(fresh)
              catch case _: Exception => ()
              Left(msgOf(e))

  /**
   * 分块 get（M2 浏览取件分块拉取腿 · 服务端）：读 `[index×size, +min(size, 剩余))`，
   * 对端（本端 = 服务角色）**自算**块摘要回传；`wantWholeSha256=1` ⇒ 流式自算整件摘要
   * （发送端算 + 逐块校验链绑定——v1 Q3 推荐口径的发送端算法，接收端仍整件复核）。
   * 全部失败显式结构化错误（禁静默）。
   */
  private def chunkedGet(path: os.Path, pathStr: String, params: JsonObject): Either[String, Json] =
    if !os.exists(path) || !os.isFile(path) then Left(s"File not found: $pathStr")
    else
      val total = os.size(path)
      val index = params("chunkIndex").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(0)
      // 块大小对端声明不信任：夹取 [1KiB, AttachContract.MaxChunkSize]（防 0/负/巨值把
      // 本端读爆；上限 = 分块契约上限 4 MiB，不放大既有线上块长）。
      val asked = params("chunkSize").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(AttachContract.ChunkSize)
      val chunkSize = math.max(1024, math.min(AttachContract.MaxChunkSize, asked))
      val totalChunks = if total == 0L then 0L else (total + chunkSize - 1) / chunkSize
      val offset = AttachContract.offsetForIndex(index, chunkSize)
      if offset >= total then
        Left(
          AttachContract
            .AttachError(
              AttachContract.Codes.OffsetOutOfRange,
              s"Chunk $index (offset $offset) is past the end of $pathStr ($total bytes, $totalChunks chunks of $chunkSize)",
              phase = "transfer",
              chunkIndex = Some(index),
              expectedIndex = Some(math.max(0, (total - 1) / chunkSize).toInt),
              actualIndex = Some(index),
              bytesReceived = Some(total)
            )
            .toJson
            .noSpaces
        )
      else
        val want = math.min(chunkSize.toLong, total - offset).toInt
        val payload = readSlice(path, offset, want)
        val base = Json.obj(
          "content" -> java.util.Base64.getEncoder.encodeToString(payload).asJson,
          "size" -> total.asJson,
          "chunkIndex" -> index.asJson,
          "chunkBytes" -> payload.length.asJson,
          "chunkSha256" -> ChunkedTransfer.sha256Hex(payload).asJson,
          "totalChunks" -> totalChunks.asJson
        )
        // 会话首请求：整件摘要流式自算（禁整件驻留）。之后每块不带（O(文件) 每会话一次）。
        if params("wantWholeSha256").flatMap(_.asBoolean).getOrElse(false) then
          Right(base.deepMerge(Json.obj("wholeSha256" -> ChunkedTransfer.hashFileStreaming(path).asJson)))
        else Right(base)

      end if

  /** 读文件的一个字节窗（有界：≤ chunkSize 驻留，禁整件读入——分块契约 I4 同规）。 */
  private def readSlice(path: os.Path, offset: Long, want: Int): Array[Byte] =
    val buf = new Array[Byte](want)
    val in = os.read.inputStream(path)
    try
      var skipped = 0L
      while skipped < offset do
        val s = in.skip(offset - skipped)
        if s <= 0 then skipped = offset else skipped += s
      var read = 0
      while read < want do
        val n = in.read(buf, read, want - read)
        if n <= 0 then read = want else read += n
    finally in.close()
    buf

  private def msgOf(e: Throwable): String =
    Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)

  /**
   * 分块 put 的**父目录建位**（跨设备附件批 2026-11-05）。
   *
   * WHY：接收腿用 `os.write.append`，os-lib 的 append **不建父目录** ⇒ 目标落在尚不存在的
   * 目录里时首块必 `NoSuchFileException`（改前：跨设备附件无法送进任何新目录）。legacy
   * 整件 put 早就带 `createFolders = true`，本方法把分块腿对齐到同一语义。
   *
   * 纪律：**只建目录，绝不碰既有文件**；建不出来 ⇒ 结构化错误（`INSUFFICIENT_DISK` 易判，
   * 否则 `INVALID_ARGUMENT` 带原文），不静默。
   */
  private def ensureParentDir(path: os.Path): Either[String, Unit] =
    val parent = path / os.up
    try
      if parent != path && !os.exists(parent) then os.makeDir.all(parent)
      Right(())
    catch
      case e: Exception =>
        val text = msgOf(e)
        val code =
          if text.toLowerCase.contains("no space") || text.toLowerCase.contains("not enough space") then
            AttachContract.Codes.InsufficientDisk
          else AttachContract.Codes.InvalidArgument
        Left(
          AttachContract
            .AttachError(
              code,
              s"Cannot create the parent directory $parent for $path: $text",
              phase = "transfer",
              path = Some(path.toString)
            )
            .toJson
            .noSpaces
        )

    end try

  end ensureParentDir

  private def hasChunkParams(params: JsonObject): Boolean =
    params("chunkIndex").flatMap(_.asNumber).isDefined && params("chunkSize").flatMap(_.asNumber).isDefined

  // ===== 归属判据（dropnam 批 · 收端全保护）=====
  //
  // 问题：分块 put 是「按 offset 追加」语义，而它的目标路径**由发送端指定**。无 token 时，
  // 「目标上已有的字节」既可能是本次续传的前缀，也可能是**别人的件**：
  //   - 追加到别人的件上 = 污染它；
  //   - 末块整件摘要不符 ⇒ `os.remove.all(path)` 删掉的是**别人的件**（生产块长 4 MiB 下
  //     「既有件 = k × 4 MiB 且 < 来件 total」即触发，见方案件 D3/D4）。
  // 收端**永不**覆盖/删除既有件（作者 2026-09-19 裁定②）⇒ 只有**归属明确**的路径才可写/可清。

  /**
   * 进程内 claim 表：记录「本进程在某路径上**从零开始**写入过的那条流」。
   * 跨重启失效（重启后旧流本就断了 ⇒ 保守方向 = 对已存在目标 fail-closed 拒绝）。
   * 键 = 路径字符串；值 = 流标识（`totalBytes/chunkSize`）。完成/失败清理时移除。
   */
  private val streamClaims = new java.util.concurrent.ConcurrentHashMap[String, String]()

  private def streamKey(totalBytes: Long, chunkSize: Int): String = s"$totalBytes/$chunkSize"

  /** 请求自带的归属 token（可选键）。旧接收端忽略未知键 ⇒ 向后兼容。 */
  private def transferIdToken(params: JsonObject): Option[String] =
    params("transferId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)

  /**
   * 归属判据：① 请求自带 `transferId`，且**路径里内嵌的 `<tid8>` 与之相符**
   * （路径自证 —— 落名本身由发送端从 transferId 生成，声明与路径同源）；
   * ② 或本进程曾在该路径上从零写入过同一条流（无 token 的合法多块续传）。
   *
   * xfer 批（#3425）扩充 ①：dropbox temp（`.dropbox-<tid8>`）之外承认 xfer temp
   * （`.__xfer-<tid8>.part`）——两族 token 判据各自只匹配自己后缀（dropbox 请求从不
   * 带 `.__xfer-` 落名、xfer 请求从不带 `.dropbox-` 落名 ⇒ 互不放大）。
   */
  private def pathOwnedBy(params: JsonObject, path: os.Path, totalBytes: Long, chunkSize: Int): Boolean =
    val tokenOwns = transferIdToken(params).exists { tid =>
      path.last.endsWith(s".dropbox-${tid.take(8)}") || path.last.endsWith(xferPartName("", tid))
    }
    tokenOwns || Option(streamClaims.get(path.toString)).contains(streamKey(totalBytes, chunkSize))

  /**
   * 分块 put：**先校验、再落盘、后推进 offset**。
   *   1. 权威 offset = 落盘实际长度（不信持久化）；
   *   2. 幂等（index < 期望）⇒ no-op 回当前 offset，不重放、不报错；
   *   3. gap（index > 期望）⇒ `OFFSET_OUT_OF_RANGE` + `expectedIndex`；
   *   4. 块摘要不符 ⇒ **不写**、`CHUNK_DIGEST_MISMATCH`；
   *   5. 末块 ⇒ 接收端**自算**整件摘要比对，不符 ⇒ **删文件** + `WHOLE_DIGEST_MISMATCH`。
   */
  private[neblink] trait ChunkPutOps:
    def ensureParent(path: os.Path): Either[String, Unit] = ensureParentDir(path)
    def append(path: os.Path, bytes: Array[Byte]): Unit = os.write.append(path, bytes)
    def hash(path: os.Path): String = ChunkedTransfer.hashFileStreaming(path)
    def remove(path: os.Path): Unit = os.remove.all(path)

    def restore(path: os.Path, backup: java.nio.file.Path): Unit =
      java.nio.file.Files.copy(backup, path.toNIO, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      ()

    def release(path: os.Path): Unit =
      streamClaims.remove(path.toString); ()

  private object DefaultChunkPutOps extends ChunkPutOps

  private[neblink] def chunkedPut(
    params: JsonObject,
    path: os.Path,
    contentB64: String,
    overwrite: Boolean,
    ops: ChunkPutOps = DefaultChunkPutOps
  ): Either[String, Json] =
    // 零块形态（跨设备附件批 2026-11-05）：`totalBytes == 0` 的整件 = **空文件**，此时
    // `content` 缺席是**合法**的（base64("") = ""）——不能当成缺参拒绝，否则 0 字节附件
    // 永远落不了盘。判据只看「请求**显式声明** totalBytes == 0」（键缺席 = 老形态，仍然报
    // `Missing content for put`，逐字不变）。
    val declaresZeroBytes = params("totalBytes").flatMap(_.asNumber).flatMap(_.toLong).contains(0L)
    if contentB64.isEmpty && !declaresZeroBytes then Left("Missing content for put")
    else
      val chunkIndex = params("chunkIndex").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(0)
      val totalBytes = params("totalBytes").flatMap(_.asNumber).flatMap(_.toLong).getOrElse(0L)
      val chunkSize = params("chunkSize").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(AttachContract.ChunkSize)
      val chunkSha = params("chunkSha256").flatMap(_.asString).getOrElse("")
      val wholeSha = params("wholeSha256").flatMap(_.asString).getOrElse("")

      val zeroChunks = totalBytes == 0L
      val existing = if os.exists(path) && os.isFile(path) then os.size(path) else 0L
      val alreadyAtOrPastTotal = totalBytes > 0L && existing >= totalBytes
      val owned = pathOwnedBy(params, path, totalBytes, chunkSize)
      // 本流**从零创建**该文件 ⇒ 本流拥有它（与 `owned` 合起来 = 「这个文件是我们的」）。
      val ownsNow = owned || existing == 0L
      // 接收端**自算**的块摘要（禁自证，R4）：回执一律回传这个值，不回显 `chunkSha`
      // 请求参数 —— 回显会让发送端的 `ack.chunkSha256 == frame.chunkSha256` 比对恒真。
      val computedChunk = ChunkedTransfer.sha256Hex(java.util.Base64.getDecoder.decode(contentB64))
      if existing > 0L && !owned then
        // 🔴 收端全保护（裁定②）：目标上已有非空文件，而本次请求**声明不了归属**
        // ⇒ 那不是「本次的续传」，是**别人的件** ⇒ 显式拒绝：零写、零删、结构化原因。
        // （改前：D1 形态回**成功 ack**（进度面 100%、零字节写入）；D3/D4 形态 append 污染后
        //   `os.remove.all` **删掉对端原件** —— 两者都是本批要消灭的静默失败。）
        Left(
          AttachContract
            .AttachError(
              AttachContract.Codes.FileExistsRefusingAppend,
              s"Refusing to append to existing $path ($existing bytes): this request declares no ownership of it " +
                "(no matching transferId token, and this process did not create that file) — the existing file is left untouched (zero write, zero delete)",
              phase = "transfer",
              chunkIndex = Some(chunkIndex),
              bytesReceived = Some(existing),
              expected = Some(totalBytes.toString),
              path = Some(path.toString)
            )
            .toJson
            .noSpaces
        )
      else if zeroChunks then
        // 零块形态（跨设备附件批 2026-11-05）：`totalBytes == 0` 的整件 = **空文件**。
        // 改前该支是「什么都不写、回 0 字节 ack」⇒ 空附件永远落不了盘（发送侧只看到
        // 一个「成功」）。现在：**幂等建出空件**并把接收端自算的整件摘要回传（空文件的
        // 摘要），使 0 字节附件同样可被验证。既有发送方从不发零块帧（`plan(0)` = 空），
        // 故对存量调用零影响。
        ensureParentDir(path) match
          case Left(reason) => Left(reason)
          case Right(_) =>
            try
              if !os.exists(path) then os.write(path, Array.emptyByteArray)
              Right(
                chunkAckJson(0L, computedChunk, Some(ChunkedTransfer.hashFileStreaming(path)), totalBytes)
              )
            catch
              case e: Exception =>
                Left(
                  AttachContract
                    .AttachError(
                      AttachContract.Codes.InvalidArgument,
                      s"Cannot create the empty target $path: ${msgOf(e)}",
                      phase = "transfer",
                      chunkIndex = Some(chunkIndex),
                      path = Some(path.toString)
                    )
                    .toJson
                    .noSpaces
                )
      else if alreadyAtOrPastTotal then
        // 幂等：整件已落盘 ⇒ 回当前 offset + 自算整件摘要（重放安全）。
        Right(chunkAckJson(existing, computedChunk, Some(ChunkedTransfer.hashFileStreaming(path)), totalBytes))
      else if !overwrite && !os.exists(path) then
        // R5：此前的 `chunkAckJson(0L, …)` **不回写却回执 0 字节** ⇒ 首块静默停滞
        // （发送端以为已应用 0 字节，次块因 gap 报 OFFSET_OUT_OF_RANGE）。
        // 分块 put 是「按 offset 追加」语义，本就不该在 overwrite=false 下走 —— 显式拒绝。
        Left(
          AttachContract
            .AttachError(
              AttachContract.Codes.InvalidArgument,
              s"Chunked put requires overwrite=true (path $path does not exist yet and overwrite=false would silently apply nothing)",
              phase = "transfer",
              chunkIndex = Some(chunkIndex),
              bytesReceived = Some(existing)
            )
            .toJson
            .noSpaces
        )
      else
        val expectedIndex = AttachContract.indexForOffset(existing, chunkSize)
        if chunkIndex < expectedIndex then
          // 幂等 no-op：不重放、不报错、不重复写（摘要同样是自算的）。
          Right(chunkAckJson(existing, computedChunk, None, totalBytes))
        else if chunkIndex > expectedIndex then
          Left(
            AttachContract
              .AttachError(
                AttachContract.Codes.OffsetOutOfRange,
                s"Chunk $chunkIndex arrives out of order: expected index $expectedIndex (bytesReceived=$existing)",
                phase = "transfer",
                chunkIndex = Some(chunkIndex),
                expectedIndex = Some(expectedIndex),
                actualIndex = Some(chunkIndex),
                bytesReceived = Some(existing)
              )
              .toJson
              .noSpaces
          )
        else
          val payload = java.util.Base64.getDecoder.decode(contentB64)
          // 帧自洽（offset 由 index 推导；bytes 符合计划）
          val derivedOffset = AttachContract.offsetForIndex(chunkIndex, chunkSize)
          val expectedBytes = math.min(chunkSize.toLong, totalBytes - derivedOffset)
          if derivedOffset > existing then
            Left(
              AttachContract
                .AttachError(
                  AttachContract.Codes.OffsetOutOfRange,
                  s"Chunk $chunkIndex declares offset $derivedOffset but the target already holds $existing bytes",
                  phase = "transfer",
                  chunkIndex = Some(chunkIndex),
                  expected = Some(existing.toString),
                  actual = Some(derivedOffset)
                )
                .toJson
                .noSpaces
            )
          else if expectedBytes != payload.length.toLong then
            Left(
              AttachContract
                .AttachError(
                  AttachContract.Codes.OffsetOutOfRange,
                  s"Chunk $chunkIndex carries ${payload.length} bytes but the plan says $expectedBytes",
                  phase = "transfer",
                  chunkIndex = Some(chunkIndex),
                  expected = Some(expectedBytes.toString),
                  actual = Some(payload.length.toLong)
                )
                .toJson
                .noSpaces
            )
          else
            // **接收端自算**块摘要（禁自证）
            val computedChunk = ChunkedTransfer.sha256Hex(payload)
            if computedChunk != chunkSha then
              Left(
                AttachContract
                  .AttachError(
                    AttachContract.Codes.ChunkDigestMismatch,
                    s"Chunk $chunkIndex digest mismatch: declared $chunkSha, computed $computedChunk",
                    phase = "transfer",
                    chunkIndex = Some(chunkIndex),
                    expected = Some(chunkSha),
                    actualHash = Some(computedChunk)
                  )
                  .toJson
                  .noSpaces
              )
            else
              // ===== 续传对齐（xferb 批 · P0-2）=====
              // `derivedOffset < existing` 且 index 等于期望 index ⇒ 目标上存的是**非整块尾**
              // （上一次 append 被中断，或上一次会话用了另一个块大小）。此时**必须**先截到
              // `derivedOffset` 再 append —— 否则同一段字节落两遍，末块整件摘要必然不符
              // （改前 = 显式 `OFFSET_OUT_OF_RANGE` 拒绝 ⇒ 该腿的断点续传物理不可行）。
              // 🔴 只在**本次流拥有该文件**时截（上方 `existing > 0 && !owned` 已 fail-closed 拒绝
              // 别人的件）——「收端永不覆盖/删除既有件」的口径不放松。
              var settled = false
              def releaseOnce(): Unit =
                if !settled then
                  settled = true
                  ops.release(path)
              try
                ops.ensureParent(path) match
                  case Left(reason) =>
                    releaseOnce()
                    Left(reason)
                  case Right(_) =>
                    val existedBefore = os.exists(path)
                    val backup =
                      if existedBefore then
                        val tmp = java.nio.file.Files.createTempFile("stand-chunk-rollback-", ".tmp")
                        try java.nio.file.Files.copy(path.toNIO, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        catch
                          case e: Exception =>
                            try java.nio.file.Files.deleteIfExists(tmp)
                            catch case cleanup: Exception => e.addSuppressed(cleanup)
                            throw e
                        Some(tmp)
                      else None
                    def rollback(): Unit =
                      var failure: Exception = null
                      try
                        backup match
                          case Some(saved) => ops.restore(path, saved)
                          case None => if os.exists(path) then os.remove(path)
                      catch case e: Exception => failure = e
                      try releaseOnce()
                      catch
                        case e: Exception =>
                          if failure == null then failure = e else failure.addSuppressed(e)
                      if failure != null then throw failure
                    var primary: Throwable = null
                    try
                      val baseBytes =
                        if derivedOffset < existing then
                          val raf = new java.io.RandomAccessFile(path.toNIO.toFile, "rw")
                          try raf.setLength(derivedOffset)
                          finally raf.close()
                          derivedOffset
                        else existing
                      // 跨设备附件批（2026-11-05）：建父目录（`os.write.append` 不建 ⇒ 改前嵌套路径
                      // 首块必 `NoSuchFileException`）。与 legacy 整件 put 的 `createFolders = true`
                      // 语义对齐；**只在缺目录时建**，既有件零触碰（收端全保护口径不变）。
                      ops.append(path, payload)
                      // 本流从零创建了该文件 ⇒ 登记归属（后续块 / 末块清理才敢动它）。
                      if baseBytes == 0L then streamClaims.put(path.toString, streamKey(totalBytes, chunkSize))
                      val nowBytes = baseBytes + payload.length
                      if nowBytes >= totalBytes then
                        // 唯一比对点：自算整件摘要（流式），不符 ⇒ 删文件（绝不 commit）。
                        val computedWhole = ops.hash(path)
                        if computedWhole != wholeSha then
                          if ownsNow then
                            ops.remove(path)
                            releaseOnce()
                            Left(
                              AttachContract
                                .AttachError(
                                  AttachContract.Codes.WholeDigestMismatch,
                                  s"Whole-file digest mismatch: declared $wholeSha, receiver computed $computedWhole",
                                  phase = "commit",
                                  expected = Some(wholeSha),
                                  actualHash = Some(computedWhole),
                                  bytesReceived = Some(nowBytes)
                                )
                                .toJson
                                .noSpaces
                            )
                          else
                            // 防御性分支（正常不可达：非归属目标已在入口被拒）—— 禁删别人的件。
                            Left(
                              AttachContract
                                .AttachError(
                                  AttachContract.Codes.WholeDigestMismatch,
                                  s"Whole-file digest mismatch: declared $wholeSha, receiver computed $computedWhole; " +
                                    "the pre-existing file was left untouched (not created by this transfer stream)",
                                  phase = "commit",
                                  expected = Some(wholeSha),
                                  actualHash = Some(computedWhole),
                                  bytesReceived = Some(nowBytes)
                                )
                                .toJson
                                .noSpaces
                            )
                        else
                          releaseOnce()
                          Right(chunkAckJson(nowBytes, computedChunk, Some(computedWhole), totalBytes))
                        end if
                      else Right(chunkAckJson(nowBytes, computedChunk, None, totalBytes))

                      end if
                    catch
                      case e: Exception =>
                        primary = e
                        try rollback()
                        catch case cleanup: Exception => e.addSuppressed(cleanup)
                        throw e
                    finally
                      backup.foreach { saved =>
                        try java.nio.file.Files.deleteIfExists(saved)
                        catch
                          case cleanup: Exception =>
                            if primary != null then primary.addSuppressed(cleanup) else throw cleanup
                      }
              catch
                case e: Exception =>
                  try releaseOnce()
                  catch case cleanup: Exception => e.addSuppressed(cleanup)
                  throw e

            end if

          end if

        end if

      end if

    end if

  end chunkedPut

  private def chunkAckJson(
    bytesReceived: Long,
    chunkSha256: String,
    wholeSha256: Option[String],
    totalBytes: Long
  ): Json =
    Json.obj(
      "size" -> bytesReceived.asJson,
      "bytesReceived" -> bytesReceived.asJson,
      "totalBytes" -> totalBytes.asJson,
      "chunkSha256" -> chunkSha256.asJson,
      "wholeSha256" -> wholeSha256.map(_.asJson).getOrElse(Json.Null)
    )

end FileTransferAction
