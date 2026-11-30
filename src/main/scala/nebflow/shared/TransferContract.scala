package nebflow.shared

/**
 * 统一传输契约（#3356 统一传输契约 · 共享纯逻辑层）。
 *
 * 好友附件 HTTPS（E1/E2/E3/E4）与设备 P2P/Relay（`probe`/`put`）不强制同一种 wire protocol，
 * 但共用同一套完成条件（整件 SHA-256 完整性校验）、诚实断点裁决（能力不足不伪装续传）与
 * 显式重试分类（永久拒绝零重试，瞬态错误有界退避）。
 */
object TransferContract:

  /** 显式重试分类：永久拒绝立即失败，瞬态错误在有界退避下重试。 */
  enum RetryClass:
    case Retryable
    case Permanent

  /**
   * 权威断点裁决结果。
   *
   * @note 能力不足（如服务端未返回 `receivedBytes`，或返回 `receivedBytes == totalBytes`
   *       却无 `wholeSha256` 可验）时，绝不伪装成已续传或已完成。
   */
  enum ResumeDecision:
    /** 从 0 开始（`supported = false` 表示服务端未提供权威断点能力）。 */
    case StartFresh(supported: Boolean, reason: String)

    /** 从服务端确认的权威偏移量继续（`0 < offset < totalBytes`）。 */
    case ResumeAt(offset: Long)

    /** 服务端已持有全部字节且整件 SHA-256 校验通过，可幂等完成。 */
    case AlreadyComplete(verifiedSha256: String)

    /** 服务端返回的断点状态非法或整件摘要不匹配，必须立即拒绝。 */
    case InvalidResumeState(code: String, reason: String)

  /** 设备 P2P/Relay 不可重试的 `AttachContract.Codes` 集合（与 `ChunkedSendLoop` 共源）。 */
  val NonRetryableAttachCodes: Set[String] = Set(
    AttachContract.Codes.AttachTooLarge,
    AttachContract.Codes.AttachTooMany,
    AttachContract.Codes.WholeDigestMismatch,
    AttachContract.Codes.UnsupportedProtocol,
    AttachContract.Codes.QueueFull,
    AttachContract.Codes.InvalidArgument
  )

  def isRetryableCode(code: String): Boolean =
    !NonRetryableAttachCodes.contains(code)

  /**
   * 基于 HTTP 状态码与错误文本对传输失败进行分类。
   *
   *   - `408` / `429` / `>= 500`：瞬态，可重试；
   *   - 其余 `HTTP <code>`（400/401/403/404/409/410/413/415/422 等）：永久拒绝，零重试；
   *   - 无 HTTP 状态码（`None`）：本地前置参数/会话缺失判 `Permanent`，其余网络/IO 判 `Retryable`。
   */
  def classifyHttpError(statusOpt: Option[Int], errorMessage: String): RetryClass =
    statusOpt match
      case Some(408) | Some(429) => RetryClass.Retryable
      case Some(code) if code >= 500 => RetryClass.Retryable
      case Some(_) => RetryClass.Permanent
      case None =>
        if errorMessage == "Not logged in" ||
          errorMessage.startsWith("unknown preview dialect") ||
          errorMessage.startsWith("preview not expressible")
        then RetryClass.Permanent
        else RetryClass.Retryable

  /**
   * 依据服务端声明的权威断点与整件摘要裁决续传起点。
   *
   * 共同完成条件 = 整件 SHA-256 校验：只有在 `receivedBytes == totalBytes` 且服务端
   * 同时返回与本地一致的 `wholeSha256` 时才允许 `AlreadyComplete`；若服务端缺少
   * `wholeSha256`，宁可诚实回退 `StartFresh` 重传校验也不伪装完成。
   */
  def decideResume(
    receivedBytesOpt: Option[Long],
    serverWholeSha256Opt: Option[String],
    totalBytes: Long,
    expectedWholeSha256: String
  ): ResumeDecision =
    if totalBytes < 0L then
      ResumeDecision.InvalidResumeState(
        AttachContract.Codes.InvalidArgument,
        s"totalBytes must be non-negative, got $totalBytes"
      )
    else
      receivedBytesOpt match
        case None =>
          ResumeDecision.StartFresh(
            supported = false,
            reason = "server did not report authoritative receivedBytes; starting from offset 0"
          )
        case Some(received) if received < 0L || received > totalBytes =>
          ResumeDecision.InvalidResumeState(
            "INVALID_RESUME_OFFSET",
            s"server reported out-of-bounds receivedBytes=$received for totalBytes=$totalBytes"
          )
        case Some(0L) =>
          ResumeDecision.StartFresh(
            supported = true,
            reason = "server reported receivedBytes=0; starting from offset 0"
          )
        case Some(received) if received == totalBytes =>
          serverWholeSha256Opt.map(_.trim.toLowerCase) match
            case Some(actual) if actual.nonEmpty && actual == expectedWholeSha256.trim.toLowerCase =>
              ResumeDecision.AlreadyComplete(actual)
            case Some(actual) =>
              ResumeDecision.InvalidResumeState(
                AttachContract.Codes.WholeDigestMismatch,
                s"server reported receivedBytes=$totalBytes but wholeSha256='$actual' != expected='$expectedWholeSha256'"
              )
            case None =>
              ResumeDecision.StartFresh(
                supported = false,
                reason =
                  s"server reported receivedBytes=$totalBytes without wholeSha256; cannot verify integrity without re-uploading"
              )
        case Some(received) =>
          ResumeDecision.ResumeAt(received)

  /** 校验最终整件 SHA-256（若服务端在回执中提供了 `wholeSha256`）。 */
  def verifyOptionalWholeSha256(
    expectedWholeSha256: String,
    serverWholeSha256Opt: Option[String]
  ): Either[String, Unit] =
    serverWholeSha256Opt.map(_.trim.toLowerCase) match
      case None => Right(())
      case Some(actual) if actual.nonEmpty && actual == expectedWholeSha256.trim.toLowerCase => Right(())
      case Some(actual) =>
        Left(
          s"${AttachContract.Codes.WholeDigestMismatch}: server wholeSha256='$actual' != expected='$expectedWholeSha256'"
        )

  // ===== 统一传输幂等续传 · 加法面（设计件 `unified-transfer-idempotency` §3.1/§3.3）=====
  //
  // 本节只新增常量与纯函数；上方既有纯逻辑（decideResume / classifyHttpError /
  // verifyOptionalWholeSha256 / RetryClass）保持逐字不动（候选 4f19d0a5 语义冻结）。

  /** E1 幂等键请求头（可选；服务端无效形态按无键处理）。 */
  val IdempotencyKeyHeader: String = "X-Idempotency-Key"

  /** E1 能力明示响应头（成功与错误响应都携带）。 */
  val CapabilitiesHeader: String = "X-Transfer-Capabilities"

  val CapabilityE1Idempotency: String = "e1-idempotency"
  val CapabilityAuthoritativeOffset: String = "authoritative-offset"
  val CapabilityWholeSha256Echo: String = "whole-sha256-echo"

  /** 「该服务端支持幂等建会话」的完整能力集（三者齐备才放开同键重试）。 */
  val RequiredCapabilities: Set[String] =
    Set(CapabilityE1Idempotency, CapabilityAuthoritativeOffset, CapabilityWholeSha256Echo)

  /** `X-Transfer-Capabilities: a,b,c` → 小写集合；头缺席/不可读 ⇒ 空集（能力未知）。 */
  def parseCapabilities(raw: Option[String]): Set[String] =
    raw match
      case None => Set.empty
      case Some(v) =>
        v.split(',').map(_.trim.toLowerCase).filter(_.nonEmpty).toSet

  /** 能力明示是否证明「带键 E1 可以安全地 create-or-status + 同键重试」。 */
  def supportsKeyedCreate(caps: Set[String]): Boolean =
    RequiredCapabilities.subsetOf(caps)

  /**
   * 有界预算（设计 §3.3 #3，固定值，不配置化）：
   *   - 末块回执丢失后的探测预算 = 1 次（同键重发 E1）；
   *   - 全量回退（全新会话从 0 重传）预算 = 1 次；重传后再遇末块 404 ⇒ 永久失败。
   * 孤立 worst case 额外建会话 ≤ 2 次、字节开销 ≤ 2× 文件大小（设计 §3.3 末段）。
   */
  val ProbeBudget: Int = 1
  val FreshRestartBudget: Int = 1

end TransferContract
