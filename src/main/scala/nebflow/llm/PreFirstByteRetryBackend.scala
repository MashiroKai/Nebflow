package nebflow.llm

import cats.effect.IO
import nebflow.shared.{Defaults, NebflowLogger}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{GenericRequest, Response, StreamBackend}
import sttp.monad.MonadError

import java.io.IOException
import java.net.http.HttpConnectTimeoutException
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*
import scala.util.matching.Regex

/**
 * 首字节前短退避重试——host 级传输档案（irical-gzip-retry 批 2026-12-02，任务书 A2）。
 *
 * 只作用于白名单 host（[[Defaults.LlmPreFirstByteRetryHosts]]，缺省 `sub.lrical.com`，同 host 全部
 * provider 条目共享）：传输层 `send` 抛错（= 响应头未达，即首字节前）且 err ∈
 * {RemoteDisconnected 族（对端关闭／重置／EOF），HttpConnectTimeoutException（建连超时）} 时，
 * 按短退避 [[Defaults.LlmPreFirstByteRetryBackoffsMs]]（缺省 1s／3s）重发，最多
 * [[Defaults.LlmPreFirstByteRetryMaxRetries]] 次（缺省 2）。
 *
 * 不变量：
 *   - **send 一旦返回（响应头已达）绝不重试**——包装只覆写 `send` 的异常路径，首字节后的流中断
 *     沿用既有失败面（不重发、不重复计费）。
 *   - 请求级 readTimeout 抛的 `HttpTimeoutException`（非 Connect 子类）不在重试面：挂死腿单发
 *     已是既有行为上限，纳入重试会把总耗时放大 3 倍。连接拒绝（Connection refused）同样不重试
 *     （严格边界：仅 RemoteDisconnected 族 + 建连超时，任务书 A2 触发条件）。
 *   - 总预算 3 发 × 30s 建连超时 + 1s + 3s = 94s < 120s（并发矩阵 §一超时口径）。
 *
 * 维护者依据（2026-12-01）：中转层对超时请求会主动 FIN、失败请求未达后端（访问日志）⇒ 重试不会
 * 重复处理。其它提供方逐字节不变。
 */
object PreFirstByteRetryBackend:

  private val logger = NebflowLogger.forName("nebflow.llm")

  /** 对端断连族消息（JDK HttpClient 在响应头到达前收到 FIN/RST 抛 IOException 族，Windows 中英文面都覆盖）。 */
  private val DisconnectFamily: Regex =
    "(?i)(connection reset|forcibly closed|远程主机强迫|header parser received no bytes|remote (end|host) (closed|disconnect)|connection.*(closed|abort)|premature eof|broken pipe|\\beof\\b)".r

  /** 建连超时与对端断连族可重试；请求级超时（挂死）与连接拒绝不可。 */
  def isPreFirstByteRetryable(t: Throwable): Boolean =
    // sttp 把 JDK IOException 包成 SttpClientException.ReadException，且原始异常存
    // 独立字段（`cause()` 访问器，getCause 为 null）——解包必须双路：sttp cause 访问器
    // 与常规 getCause，逐层下钻到原始 IOException 族（首字节前 FIN/RST/建连超时）。
    var cur: Throwable = t
    var depth = 0
    var hit = false
    while !hit && depth < 5 && (cur ne null) do
      cur match
        case _: HttpConnectTimeoutException => hit = true
        case e: IOException => hit = msgMatches(e)
        case _ => ()
      cur = nextOf(cur)
      depth += 1
    hit

  private def nextOf(e: Throwable): Throwable = e match
    case s: sttp.client4.SttpClientException => s.cause
    case other => other.getCause

  private def msgMatches(e: IOException): Boolean =
    val m = e.getMessage
    (m ne null) && DisconnectFamily.findFirstIn(m).isDefined

  /** 重试回调（retriesSoFar 从 1 起；backoffMs 本轮退避毫秒）——测试与运行记账共用。 */
  type RetryHook = (Long, Throwable, Long) => Unit

  private val noopHook: RetryHook = (_, _, _) => ()

  /**
   * 重试档案（host 白名单／次数／退避）。None = 每次 send 期读 [[Defaults]]
   * （sys.props 可当場覆写，与 gzip 白名单同语义）；Some = 显式注入——**测试用**，
   * 避免 suite 并发下的全局属性竞态（实测 propNow=None 的根因，2026-12-02）。
   */
  final case class RetryProfile(
    hosts: Set[String],
    maxRetries: Int,
    backoffsMs: List[Long]
  )

  /** StreamBackend[IO, Fs2Streams[IO]] 的实际 capability（send 的类型参数上界）。 */
  private type Cap = Fs2Streams[IO] & sttp.capabilities.Effect[IO]

  /** 包装后端：仅白名单 host 的请求进入重试面，其余逐字节直达底层后端。 */
  def retryingBackend(
    under: StreamBackend[IO, Fs2Streams[IO]],
    onRetry: RetryHook = noopHook,
    profile: Option[RetryProfile] = None
  ): StreamBackend[IO, Fs2Streams[IO]] =
    val retryCounter = new AtomicLong(0)
    new StreamBackend[IO, Fs2Streams[IO]]:
      def send[T](request: GenericRequest[T, Cap]): IO[Response[T]] =
        if !enabledFor(request, profile) then under.send(request)
        else retryLoop(under, request, attempt = 0, retryCounter, onRetry, profile)

      def close(): IO[Unit] = under.close()

      def monad: MonadError[IO] = under.monad

  private def enabledFor(request: GenericRequest[?, ?], profile: Option[RetryProfile]): Boolean =
    val hosts = profile.map(_.hosts).getOrElse(Defaults.LlmPreFirstByteRetryHosts)
    request.uri.host.exists(h => hosts.contains(h.toLowerCase(java.util.Locale.ROOT)))

  private def backoffFor(attempt: Int, profile: Option[RetryProfile]): Long =
    val seq = profile.map(_.backoffsMs).getOrElse(Defaults.LlmPreFirstByteRetryBackoffsMs)
    if seq.isEmpty then 0L else seq(math.min(attempt, seq.length - 1))

  private def retryLoop[T](
    under: StreamBackend[IO, Fs2Streams[IO]],
    request: GenericRequest[T, Cap],
    attempt: Int,
    retryCounter: AtomicLong,
    onRetry: RetryHook,
    profile: Option[RetryProfile]
  ): IO[Response[T]] =
    under.send(request).handleErrorWith {
      case err
          if attempt < profile
            .map(_.maxRetries)
            .getOrElse(Defaults.LlmPreFirstByteRetryMaxRetries) && isPreFirstByteRetryable(err) =>
        val backoffMs = backoffFor(attempt, profile)
        val n = retryCounter.incrementAndGet()
        logger.warn(
          s"pre-first-byte retry #$n on ${request.uri.host} after send failure " +
            s"(${err.getClass.getSimpleName}: ${Option(err.getMessage).getOrElse("")}) — retrying in ${backoffMs}ms"
        )
        IO(onRetry(n, err, backoffMs)) *> IO
          .sleep(backoffMs.millis) *> retryLoop(under, request, attempt + 1, retryCounter, onRetry, profile)
      case err =>
        if attempt > 0 then
          val n = retryCounter.incrementAndGet()
          logger.warn(
            s"pre-first-byte retry exhausted after $n retries on ${request.uri.host}: ${err.getClass.getSimpleName}"
          )
        IO.raiseError(err)
    }
end PreFirstByteRetryBackend
