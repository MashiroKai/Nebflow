package nebflow.neblink.attachment

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import nebflow.neblink.core.*
import nebflow.neblink.misc.*
import nebflow.neblink.social.*
import nebflow.shared.{AttachContract, TransferContract}

import scala.concurrent.duration.*

/**
 * 附件上传的**唯一**分块驱动（attachcl 批，2026-09-16）。
 *
 * ## 为什么本件存在（同源性硬钉）
 *
 * 附件腿现在有**两条**发起面，字节源不同、驱动必须同一份：
 *
 *  1. **桌面腿**（既有）：agent/工具发起，字节源 = 本机磁盘文件
 *     （[[FriendService]] `sendAsAgent` → `doSend` → 本对象）。
 *  2. **网页腿**（本批）：浏览器整件一次请求 → 网关把请求体流式落临时件 →
 *     **同一本对象**（`AttachUpload.pushFile`）驱动 E1 + E2×n。
 *
 * 🔴 本件是 `FriendService.uploadAll` 里那段 `pushChunks` 的**逐字搬移**（同一次
 * 提交内抽此件，桌面腿改为调用本件），不是第二套实现：分块计划仍由
 * [[nebflow.dropbox.AttachContract.plan]] 单一给定（块大小 4 MiB =
 * `AttachContract.ChunkSize`），单块读法仍是 [[NeblinkFiles.readRange]]，单块摘要
 * 仍由 [[nebflow.dropbox.ChunkedTransfer.sha256Hex]] 计算，失败重试仍是「同 offset
 * 幂等重发一次」。改本件 = 两条腿同时改 —— 这正是本批要的同源性。
 *
 * ## 断点续传同源
 *
 * 计划**恒从 offset 0 起**（与桌面腿逐字一致）：续传语义在**服务端**（E2 的
 * `offset <= receivedBytes` 截断重写），客户端不维护本地续传指针 ⇒ 无第二份状态机。
 *
 * ## 进度与取消（硬钉②：禁假进度 / 失败必须可见）
 *
 * [[Hooks.onChunk]] 只在**服务端确认**一块之后被调用（`uploadAttachmentChunk` 返回
 * `Right` 才推进）⇒ 进度是真实分块确认的产物，不存在「到点即 100%」。
 * [[Hooks.cancelled]] 在**下一块发出前**求值 ⇒ 取消 = 不再发出后续分块，且返回
 * [[Failure.Cancelled]]（**不是** `Right`）⇒ 终态诚实、不可能被读成完成。
 */
object AttachUpload:

  /** 上传失败的**可判读终态**（不折叠成裸串：取消与失败在调用侧必须可分）。 */
  enum Failure:
    /** 调用方取消：后续分块已停止，**未完成**（禁报成完成）。 */
    case Cancelled

    /** 真实失败：上游拒绝 / 传输失败 / 缺字段，原因逐字带出。 */
    case Failed(message: String)

    /** 人可读文案（两条腿共用同一渲染，禁各处另写一套）。 */
    def render: String = this match
      case Cancelled => "Upload cancelled before completion — nothing was completed and no message was sent."
      case Failed(m) => m

  /** 真实分块确认推进一条（`bytesSent` = 该块确认后服务端持有的前缀长度）。 */
  final case class Progress(chunkIndex: Int, bytesSent: Long, totalBytes: Long)

  /** 驱动钩子（两条腿都经此注入；缺省 = 零行为，桌面腿因此逐字不变）。 */
  final case class Hooks(
    onChunk: Progress => IO[Unit] = (_: Progress) => IO.unit,
    cancelled: IO[Boolean] = IO.pure(false),
    /**
     * 统一传输幂等续传（§3.3 #2）注入面：账本里持久化的能力证据
     * （`initialIdempotencyKnown`）与亲眼所见能力头的上报缝（`onCapabilities`）。
     * 缺省 = 进程内无先验、不上报 —— 与改前逐字同形。
     */
    initialIdempotencyKnown: Boolean = false,
    onCapabilities: Set[String] => IO[Unit] = (_: Set[String]) => IO.unit
  )

  object Hooks:
    val none: Hooks = Hooks()

  /** 单块重试策略（仅用于 [[TransferContract.RetryClass.Retryable]] 瞬态错误；永久拒绝零重试）。 */
  final case class RetryPolicy(
    maxRetries: Int = DefaultMaxChunkRetries,
    delay: Int => IO[Unit] = defaultRetryDelay
  )

  val DefaultMaxChunkRetries: Int = 2

  def defaultRetryDelay(attempt: Int): IO[Unit] =
    val ms = math.min(500L << math.max(0, attempt), 4000L)
    IO.sleep(ms.millis)

  object RetryPolicy:
    val default: RetryPolicy = RetryPolicy()

  /** 一条上传的成功回执。 */
  final case class Uploaded(attachmentId: String, name: String, size: Long, sha256: String)

  /**
   * 桌面腿入口：字节源 = 本机磁盘件（size 与整件摘要由本函数自盘上取）。
   * 桌面腿（agent 代发 `os.Path` 件）**不产预览**（预览只能由浏览器端生成器产出）
   * ⇒ 固定 `preview = None`，E1 申报体与改前逐字节相同。
   *
   * == 统一传输幂等续传（§3.3 #1，本批增量）==
   *
   * `opKeys` 在场 ⇒ 本函数从账本解析**逻辑上传操作键**（同绑定五元组
   * conversation/name/size/sha256 的活着 pending 条目复用其键，否则铸新 UUIDv4
   * ——键是操作 id，内容哈希只是绑定属性，永不冒充 id），随 E1 发送，并按结果
   * 收口：成功 ⇒ completed；永久拒绝（409 冲突/摘要不符等）⇒ abandoned（重试
   * 必须取新键）；其余 ⇒ 保持 pending（跨进程重启后同键找回会话续传）。账本里
   * 的能力证据随钩子注入门控重试；亲见能力头回写账本（跨进程 24 h 有效）。
   */
  def uploadFile(
    cli: NeblinkClient,
    conversationId: String,
    path: os.Path,
    displayName: String,
    hooks: Hooks = Hooks.none,
    retryPolicy: RetryPolicy = RetryPolicy.default,
    opKeys: Option[UploadOpKeyStore] = None
  ): IO[Either[Failure, Uploaded]] =
    for
      size <- IO.blocking(os.stat(path).size)
      whole <- IO.blocking(NeblinkFiles.sha256OfFile(path))
      keyOpt <- opKeys match
        case None => IO.pure(None)
        case Some(s) => s.resolveOpKey(conversationId, displayName, size, whole).map(Some.apply).handleError(_ => None)
      capKnown <- opKeys match
        case None => IO.pure(false)
        case Some(s) => s.capabilityKnown(cli.serverOrigin)
      wiredHooks = hooks.copy(
        initialIdempotencyKnown = capKnown,
        onCapabilities = caps =>
          hooks.onCapabilities(caps) *> (opKeys match
            case None => IO.unit
            case Some(s) => s.noteCapability(cli.serverOrigin))
      )
      out <- pushFile(
        cli,
        conversationId,
        displayName,
        size,
        whole,
        path,
        preview = None,
        hooks = wiredHooks,
        retryPolicy = retryPolicy,
        idempotencyKey = keyOpt
      )
      _ <- (keyOpt, opKeys, out) match
        case (Some(k), Some(s), Right(_)) => s.markCompleted(k)
        case (Some(k), Some(s), Left(f: Failure.Failed))
            if UploadOpKeyStore.abandonCodeWords.exists(word => f.render.contains(word)) =>
          s.markAbandoned(k)
        case _ => IO.unit
    yield out

  /**
   * E1 + E2×n（**两条腿的唯一上传链**）。
   *
   * `size`/`whole` 由调用方给定（桌面腿 = 盘上现算；网页腿 = 落临时件的同一遍流式
   * 写出顺带算），此后逐字同链：E1 建会话 → 取 `attachmentId` → 依据服务端权威
   * `receivedBytes`（若支持）通过 [[TransferContract.decideResume]] 裁决续传起点 →
   * 按 [[nebflow.shared.AttachContract.plan]] 逐块 E2。能力不足时不伪装续传。
   *
   * == 统一传输幂等续传（`unified-transfer-idempotency` §3.3，本批增量）==
   *
   * `idempotencyKey` 在场 ⇒ E1 带 `X-Idempotency-Key`（create-or-status）；缺席
   * （网页腿缺省）⇒ 请求线与改前逐字节相同。在此之上新增两条编排（纯逻辑全部
   * 复用 [[TransferContract]] 既有函数，不另立第二套判定）：
   *
   *  1. **门控建会话重试**（§3.3 #2）：能力已被证实（本进程旗标 / 钩子注入的
   *     账本证据 / **本条响应**携带能力头）且失败属瞬态（408/429/5xx/无状态码）⇒
   *     以**同键**按 [[RetryPolicy]] 有界重试；能力未知 ⇒ 保持现状保守失败
   *     （禁盲重试 = 禁孤儿会话）。409 永久拒绝零重试。
   *  2. **末块 404 有界探测**（§3.3 #3）：末块回执丢失后（重试分类 = Permanent，
   *     现状直接判死）以同键重发一次 E1，按权威视图分流——
   *     `staged/stored + 摘要验证` ⇒ AlreadyComplete；`uploading` ⇒ 权威偏移续传；
   *     全新会话/键已消亡 ⇒ 有界全量回退一次；再 404 ⇒ 永久失败。
   *     🔴 红线不变：**绝不**把 404 本身当成功——完成的唯一判据 = 服务端实算
   *     `wholeSha256` 回显通过 [[TransferContract.verifyOptionalWholeSha256]]。
   */
  def pushFile(
    cli: NeblinkClient,
    conversationId: String,
    displayName: String,
    size: Long,
    whole: String,
    path: os.Path,
    preview: Option[AttachmentPreview] = None,
    previewDialectId: String = AttachmentPreviewContract.DefaultSendDialectId,
    hooks: Hooks = Hooks.none,
    retryPolicy: RetryPolicy = RetryPolicy.default,
    idempotencyKey: Option[String] = None
  ): IO[Either[Failure, Uploaded]] =
    def capsFromErr(err: AttachmentCreateErr): Set[String] =
      TransferContract.parseCapabilities(err.transferCapabilities)

    def capsFromReply(reply: AttachmentCreateReply): Set[String] =
      TransferContract.parseCapabilities(reply.transferCapabilities)

    def noteCaps(caps: Set[String]): IO[Unit] =
      if caps.isEmpty then IO.unit else hooks.onCapabilities(caps)

    /** E1 一次（含门控同键重试，§3.3 #2）；Left = 失败文本（既有左值形态）。 */
    def createWithGate(attempt: Int): IO[Either[String, E1View]] =
      cli
        .createAttachmentIdempotent(
          conversationId,
          displayName,
          size,
          whole,
          preview,
          previewDialectId,
          idempotencyKey
        )
        .flatMap {
          case Left(err) =>
            val caps = capsFromErr(err)
            noteCaps(caps) *> {
              TransferContract.classifyHttpError(AttachmentCapability.httpStatus(err.text), err.text) match
                case TransferContract.RetryClass.Permanent =>
                  IO.pure(Left(err.text))
                case TransferContract.RetryClass.Retryable =>
                  // 能力三源：本进程旗标 / 账本先验 / 本条响应自带 —— 任一即可同键重试。
                  val licensed =
                    IO(
                      cli.e1IdempotencyCapabilityKnown || hooks.initialIdempotencyKnown ||
                        TransferContract.supportsKeyedCreate(caps)
                    )
                  licensed.flatMap {
                    case true if attempt < retryPolicy.maxRetries =>
                      retryPolicy.delay(attempt) *> createWithGate(attempt + 1)
                    case _ => IO.pure(Left(err.text))
                  }
            }
          case Right(reply) =>
            val caps = capsFromReply(reply)
            noteCaps(caps) *>
              IO.pure(
                reply.json.hcursor.get[String]("attachmentId").toOption match
                  case None =>
                    Left(
                      s"attachment upload failed for '$displayName': server response has no attachmentId (${reply.json.noSpaces})"
                    )
                  case Some(id) =>
                    Right(E1View(id, received = viewBytes(reply.json), serverWhole = viewSha(reply.json)))
              )
        }

    /** 探测后的续传/回退驱动（预算随行：probes = 末块探测余量，restarts = 全量回退余量）。 */
    def drive(
      sessionId: String,
      startOffset: Long,
      probesLeft: Int,
      restartsLeft: Int
    ): IO[Either[Failure, Uploaded]] =
      pushChunksDetailed(
        cli,
        sessionId,
        path,
        size,
        displayName,
        hooks,
        startOffset = startOffset,
        expectedWholeSha256 = Some(whole),
        retryPolicy = retryPolicy
      ).flatMap {
        case Right(()) => IO.pure(Right(Uploaded(sessionId, displayName, size, whole)))
        case Left(Broke.Cancelled) => IO.pure(Left(Failure.Cancelled))
        case Left(Broke.Failed(msg)) => IO.pure(Left(Failure.Failed(msg)))
        case Left(Broke.FinalChunkGone(offset, err)) if probesLeft > 0 =>
          // 有界探测：同键重发一次 E1，按权威视图分流（复用 decideResume，零新判定）。
          cli
            .createAttachmentIdempotent(
              conversationId,
              displayName,
              size,
              whole,
              preview,
              previewDialectId,
              idempotencyKey
            )
            .flatMap {
              case Right(reply) =>
                val caps = capsFromReply(reply)
                noteCaps(caps) *>
                  (reply.json.hcursor.get[String]("attachmentId").toOption match
                    case None =>
                      IO.pure(
                        Left(
                          Failure.Failed(
                            s"attachment upload failed for '$displayName': probe response has no attachmentId (${reply.json.noSpaces})"
                          )
                        )
                      )
                    case Some(pid) =>
                      val received = viewBytes(reply.json)
                      val serverWhole = viewSha(reply.json)
                      TransferContract.decideResume(received, serverWhole, size, whole) match
                        case TransferContract.ResumeDecision.AlreadyComplete(sha) =>
                          // 摘要在手、验证已过：完成的唯一合法形态（404 从未被映射为成功）。
                          IO.pure(Right(Uploaded(pid, displayName, size, sha)))
                        case TransferContract.ResumeDecision.ResumeAt(n) =>
                          drive(pid, n, probesLeft - 1, restartsLeft)
                        case TransferContract.ResumeDecision.StartFresh(_, _) =>
                          // 全新会话（旧服务端 / 键已消亡）或同会话从 0：有界全量回退。
                          drive(pid, 0L, probesLeft - 1, restartsLeft - 1)
                        case TransferContract.ResumeDecision.InvalidResumeState(code, reason) =>
                          IO.pure(
                            Left(Failure.Failed(s"attachment upload failed for '$displayName' ($code): $reason"))
                          ))
              case Left(perr) =>
                // 推测预算未耗（探测没发成不耗预算）：如实报原失败，下一次重试可再探。
                IO.pure(
                  Left(
                    Failure.Failed(
                      s"attachment upload failed for '$displayName' at final offset $offset (probe did not converge: ${perr.text}): $err"
                    )
                  )
                )
            }
        case Left(Broke.FinalChunkGone(_, err)) =>
          // 预算耗尽：永久失败（绝不把 404 映射成成功）。
          IO.pure(Left(Failure.Failed(err)))
      }

    createWithGate(0).flatMap {
      case Left(err) =>
        IO.pure(Left(Failure.Failed(s"attachment upload failed for '$displayName' (create): $err")))
      case Right(view) =>
        TransferContract.decideResume(view.received, view.serverWhole, size, whole) match
          case TransferContract.ResumeDecision.InvalidResumeState(code, reason) =>
            IO.pure(Left(Failure.Failed(s"attachment upload failed for '$displayName' ($code): $reason")))
          case TransferContract.ResumeDecision.AlreadyComplete(verifiedSha) =>
            IO.pure(Right(Uploaded(view.attachmentId, displayName, size, verifiedSha)))
          case TransferContract.ResumeDecision.ResumeAt(offset) =>
            drive(view.attachmentId, offset, TransferContract.ProbeBudget, TransferContract.FreshRestartBudget)
          case TransferContract.ResumeDecision.StartFresh(_, _) =>
            drive(view.attachmentId, 0L, TransferContract.ProbeBudget, TransferContract.FreshRestartBudget)
    }

  /** E1 应答读数（幂等批加法小件；缺键 ⇒ None ⇒ decideResume 诚实 StartFresh）。 */
  private def viewBytes(json: io.circe.Json): Option[Long] =
    json.hcursor.get[Long]("receivedBytes").toOption

  private def viewSha(json: io.circe.Json): Option[String] =
    json.hcursor.get[String]("wholeSha256").toOption.orElse(json.hcursor.get[String]("sha256").toOption)

  /** E1 命中视图（幂等批内部小件）。 */
  private final case class E1View(attachmentId: String, received: Option[Long], serverWhole: Option[String])

  /**
   * 分块链内部失败（结构化）：探测编排需要区分「末块 404」（可探测）与其它失败
   * （不可探测）。公开出口 [[pushChunks]] 把它折叠回既有 [[Failure]] 形态（文本
   * 逐字同形，既有调用方/测试零感知）。
   */
  private enum Broke:
    case Cancelled
    case FinalChunkGone(offset: Long, err: String)
    case Failed(message: String)

  /** 分块推送（本批唯一一份；`sent` 只在**服务端确认后**推进，按 [[TransferContract.classifyHttpError]] 分类重试）。 */
  def pushChunks(
    cli: NeblinkClient,
    id: String,
    path: os.Path,
    size: Long,
    displayName: String,
    hooks: Hooks = Hooks.none,
    startOffset: Long = 0L,
    expectedWholeSha256: Option[String] = None,
    retryPolicy: RetryPolicy = RetryPolicy.default
  ): IO[Either[Failure, Unit]] =
    pushChunksDetailed(cli, id, path, size, displayName, hooks, startOffset, expectedWholeSha256, retryPolicy).map {
      case Right(()) => Right(())
      case Left(Broke.Cancelled) => Left(Failure.Cancelled)
      case Left(Broke.Failed(m)) => Left(Failure.Failed(m))
      case Left(Broke.FinalChunkGone(offset, err)) =>
        // 无探测编排的裸调用（公开出口）：折叠回既有失败文本形态（逐字同形）。
        Left(Failure.Failed(s"attachment upload failed for '$displayName' at offset $offset: $err"))
    }

  /** [[pushChunks]] 的结构化内层：失败带末块 404 语义（探测编排的唯一判据点）。 */
  private def pushChunksDetailed(
    cli: NeblinkClient,
    id: String,
    path: os.Path,
    size: Long,
    displayName: String,
    hooks: Hooks = Hooks.none,
    startOffset: Long = 0L,
    expectedWholeSha256: Option[String] = None,
    retryPolicy: RetryPolicy = RetryPolicy.default
  ): IO[Either[Broke, Unit]] =
    val plan = AttachContract.plan(size).filter(c => c.offset + c.bytes > startOffset)

    def sendChunkWithRetry(
      chunk: AttachContract.ChunkPlan,
      retriesLeft: Int,
      attempt: Int
    ): IO[Either[String, Unit]] =
      IO.blocking {
        val bytes = NeblinkFiles.readRange(path, chunk.offset, chunk.bytes)
        bytes -> nebflow.dropbox.ChunkedTransfer.sha256Hex(bytes)
      }.flatMap { case (bytes, sha) =>
        cli.uploadAttachmentChunk(id, chunk.offset, bytes, sha).flatMap {
          case Right(ackJson) =>
            val isFinal = chunk.offset + chunk.bytes >= size
            if isFinal && expectedWholeSha256.isDefined then
              val serverWholeOpt = ackJson.hcursor
                .get[String]("wholeSha256")
                .toOption
                .orElse(ackJson.hcursor.get[String]("sha256").toOption)
              IO.pure(TransferContract.verifyOptionalWholeSha256(expectedWholeSha256.get, serverWholeOpt))
            else IO.pure(Right(()))
          case Left(err) =>
            TransferContract.classifyHttpError(AttachmentCapability.httpStatus(err), err) match
              case TransferContract.RetryClass.Permanent =>
                IO.pure(Left(err))
              case TransferContract.RetryClass.Retryable =>
                if retriesLeft > 0 then
                  retryPolicy.delay(attempt) *> sendChunkWithRetry(chunk, retriesLeft - 1, attempt + 1)
                else IO.pure(Left(err))
        }
      }

    def loop(rest: List[AttachContract.ChunkPlan]): IO[Either[Broke, Unit]] =
      rest match
        case Nil => IO.pure(Right(()))
        case chunk :: tail =>
          hooks.cancelled.flatMap {
            case true => IO.pure(Left(Broke.Cancelled))
            case false =>
              sendChunkWithRetry(chunk, math.max(0, retryPolicy.maxRetries), 0).flatMap {
                case Left(err) =>
                  val isFinal = chunk.offset + chunk.bytes >= size
                  val status = AttachmentCapability.httpStatus(err)
                  if isFinal && status.contains(404) then
                    // 末块 404 ≠ 成功：交给探测编排（budget 在 pushFile 手里）。
                    IO.pure(Left(Broke.FinalChunkGone(chunk.offset, err)))
                  else
                    IO.pure(
                      Left(
                        Broke.Failed(
                          s"attachment upload failed for '$displayName' at offset ${chunk.offset}: $err"
                        )
                      )
                    )
                case Right(_) =>
                  hooks.onChunk(Progress(chunk.index, chunk.offset + chunk.bytes, size)) *> loop(tail)
              }
          }
    loop(plan)

  end pushChunksDetailed

  /**
   * 上传链失败 → `(code, 可判读文案)`（网关路由按 code 定状态码/前端按 code 分态）。
   *
   * `code` 取自失败文本里的上游 HTTP 码（[[AttachmentCapability.httpStatus]]，与
   * 能力探测**同一**解析点，禁第二套）：403 关系/成员闸、413/422 参数与上限、429
   * 限速、404 路由缺失（= 服务端不支持附件），其余 = 传输层/未知。
   */
  private val EmbeddedHttpStatusRe = """(?s).*?\bHTTP (\d{3})\b.*""".r

  private def extractHttpStatus(msg: String): Option[Int] =
    AttachmentCapability.httpStatus(msg).orElse {
      msg match
        case EmbeddedHttpStatusRe(code) => code.toIntOption
        case _ => None
    }

  def errorCode(f: Failure): String = f match
    case Failure.Cancelled => "cancelled"
    case Failure.Failed(msg) =>
      extractHttpStatus(msg) match
        case Some(404) => "attachment_unsupported"
        case Some(403) => "forbidden"
        case Some(409) => "idempotency_key_mismatch"
        case Some(413) => "attach_too_large"
        case Some(422) => "invalid_attachment"
        case Some(429) => "rate_limited"
        case Some(503) => "quota_exceeded"
        case Some(code) if code >= 500 => "upstream_error"
        case Some(_) => "upstream_rejected"
        case None =>
          if msg.contains(AttachContract.Codes.WholeDigestMismatch) then "whole_digest_mismatch"
          else if msg.contains("INVALID_RESUME_OFFSET") then "invalid_attachment"
          else "upload_failed"
end AttachUpload
