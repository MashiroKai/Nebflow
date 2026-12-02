package nebflow.shared

import java.net.http.HttpConnectTimeoutException
import java.net.{
  ConnectException,
  NoRouteToHostException,
  Proxy,
  ProxySelector,
  SocketException,
  SocketTimeoutException,
  URI,
  UnknownHostException
}
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

import scala.jdk.CollectionConverters.*

/**
 * 直连失败时的系统代理回退状态机（抗外网直连路径波动）：
 *   - 默认保持直连（`isFallbackActive == false`）。
 *   - 当直连连续发生连接超时 / 网络不可达达到 `threshold` 次，且系统/默认代理可用时，
 *     切换为代理回退（`isFallbackActive == true`），持续 `cooldownMs` 毫秒后自动恢复直连探测。
 *   - 一旦直连成功，清零连续失败计数并退出回退态。
 *   - 状态事件只保留脱敏字段（channel / streak / cooldownSec / exceptionSimpleName），严禁携带凭据/token/带参 URL。
 */
final class DirectProxyFallback(
  val channel: String,
  thresholdFn: () => Int = () => Defaults.ProxyFallbackThreshold,
  cooldownMsFn: () => Long = () => Defaults.ProxyFallbackCooldownSec.toLong * 1000L,
  enabledFn: () => Boolean = () => true,
  clockMs: () => Long = () => System.currentTimeMillis()
):
  private val consecutiveFailures = new AtomicInteger(0)
  private val fallbackUntilMs = new AtomicLong(0L)
  /**
   * 冷却到期转移闩（阶段 0b 观测收口，2026-12-02）：`isFallbackActive` 的到期 CAS
   * 把回退态翻回直连——这一转移此前零可观测（恢复行只在「直连在回退态内成功」时发）。
   * CAS 成功置闩；层在选腿拍消费（[[consumeCooldownExpiry]]，消费型只回一次 true）。
   * 纯观测闩：判定与清零语义一字不动，不读它行为零变化（LlmProxyRouting 腿不消费 ⇒ 恒置不消费）。
   */
  private var cooldownExpiryLatch: Boolean = false

  def currentFailureStreak: Int = consecutiveFailures.get()

  /** 取走并清掉「冷却到期」转移标记（true 至多一次/次到期；纯观测，不动状态）。
    * 观测缝：唯一定期消费者 = 统一网络层选腿拍（`nebflow.net.DefaultNetLayer`）；
    * LlmProxyRouting 腿不消费 ⇒ 闩恒置不取，行为零变化。 */
  def consumeCooldownExpiry(): Boolean =
    val v = cooldownExpiryLatch
    cooldownExpiryLatch = false
    v

  def isFallbackActive: Boolean =
    if !enabledFn() then false
    else
      val until = fallbackUntilMs.get()
      if until <= 0L then false
      else if clockMs() < until then true
      else
        if fallbackUntilMs.compareAndSet(until, 0L) then cooldownExpiryLatch = true
        false

  /** Record a successful connection/request; returns true if it exited fallback mode. */
  def recordSuccess(): Boolean =
    consecutiveFailures.set(0)
    fallbackUntilMs.getAndSet(0L) > 0L

  /**
   * Record a transport error. Only connect-timeout / network-unreachable errors count,
   * and fallback only activates when `proxyAvailable` is true.
   * Returns `Some(Activated)` only on the transition into fallback mode (low-noise logging).
   */
  def recordFailure(err: Throwable, proxyAvailable: => Boolean): Option[DirectProxyFallback.Activated] =
    if !enabledFn() || !DirectProxyFallback.isConnectOrUnreachable(err) then None
    else
      val streak = consecutiveFailures.incrementAndGet()
      val threshold = thresholdFn().max(1)
      if streak >= threshold && !isFallbackActive && proxyAvailable then
        val cooldownMs = cooldownMsFn().max(1000L)
        val until = clockMs() + cooldownMs
        fallbackUntilMs.set(until)
        Some(DirectProxyFallback.Activated(channel, streak, cooldownMs / 1000L, DirectProxyFallback.shortReason(err)))
      else None

end DirectProxyFallback

object DirectProxyFallback:

  final case class Activated(channel: String, streak: Int, cooldownSec: Long, reason: String)

  def isConnectOrUnreachable(err: Throwable): Boolean =
    var cur = err
    var depth = 0
    var matched = false
    while cur != null && depth < 16 && !matched do
      cur match
        case _: HttpConnectTimeoutException => matched = true
        case _: ConnectException            => matched = true
        case _: NoRouteToHostException      => matched = true
        case _: UnknownHostException        => matched = true
        case _: TimeoutException            => matched = true
        case st: SocketTimeoutException =>
          val msg = Option(st.getMessage).map(_.toLowerCase).getOrElse("")
          if msg.contains("connect") then matched = true
        case se: SocketException =>
          val msg = Option(se.getMessage).map(_.toLowerCase).getOrElse("")
          if msg.contains("unreachable") || msg.contains("network") || msg.contains("timed out") then matched = true
        case _ => ()
      cur = cur.getCause
      depth += 1
    matched

  def shortReason(err: Throwable): String =
    var cur = err
    var last = err
    var depth = 0
    while cur != null && depth < 16 do
      last = cur
      cur = cur.getCause
      depth += 1
    if last == null then "unknown" else last.getClass.getSimpleName

  def hasSystemProxy(selector: ProxySelector, probeUri: Option[URI] = None): Boolean =
    if selector == null then false
    else
      try
        val uri = probeUri.getOrElse(URI.create("https://example.com/"))
        val proxies = selector.select(uri)
        proxies != null && proxies.asScala.exists(p => p != null && p.`type`() != Proxy.Type.DIRECT)
      catch case _: Throwable => false

  def sanitizeHost(uri: Option[URI]): String =
    uri.flatMap(u => Option(u.getHost)).map(_.trim).filter(_.nonEmpty).getOrElse("-")

end DirectProxyFallback
