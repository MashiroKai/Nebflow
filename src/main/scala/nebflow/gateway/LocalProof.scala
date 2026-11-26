package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import nebflow.shared.NebflowLogger

import java.util.concurrent.atomic.AtomicReference

/**
 * 回环退出面（`POST /api/neblink/local/logout`）的**证明令牌**校验 —— 唯一实现。
 *
 * 作者 2026-11-26 18:18 定稿（原文：「有 `proof` 时按 Logto **JWKS 离线验签**并比对
 * `sub`」）：官网拿不到本机凭据、也不会把站 cookie 送进回环，所以退出请求的
 * **身份证明** = 用户本人的 Logto access token（官网 `/api/auth/account-token`
 * 现成那一张）。本对象只回答一个问题：
 *
 *   > 「这张令牌是**谁**的？」—— 验签通过的 `sub`，或者 None（无法证明）。
 *
 * 三条硬约束（逐条）：
 *  - **离线**：验签全在本机（JWKS 公钥缓存 + 有界刷新，复用 [[PatAuth.Verifier]]
 *    的同一实现与同一 TTL 口径）；调用方等待的是本地计算，不是每次网络往返。
 *  - **零密钥回显**：令牌明文、签名材料、JWKS 材料都不进日志；只有日志里的
 *    分类原因（`no-issuer` / `unverified`）。
 *  - **fail-closed**：issuer 不可知 ⇒ 无法验签 ⇒ None。**不**把「没有 JWKS」降级成
 *    「信任这张令牌」——降级只发生在**无 proof**（请求方不发证明）那一支，由
 *    [[LocalLogoutRoutes]] 显式分流，不在本对象里偷偷放行。
 *
 * JWKS 位置的单源 = 本机 `neblink/config.json` 的 `logto.endpoint` + `/oidc` + `/jwks`
 * （既有「一个 URL 决定两者」纪律，见 [[PatAuth.defaultIssuer]]）。因此**不**读
 * `pat.json`：证明面与本机是否配置了 PAT 无关。
 *
 * 🔴 真机实测（2026-11-26，生产租户）：令牌里的 `iss` 是 `https://auth.mystand.space/oidc`，
 * 而本机 `logto.endpoint` 是 `https://auth.nebflow.space` —— 同一租户的两个主机名，
 * **`iss` 与本机推导出的 issuer 逐字不等**。若按「iss 必须等于本机推导值」判定，
 * 官网送来的真实令牌会被一律 401（本对象第一版正是如此，被这次真机往返打红）。
 * 因此判定改为**以钉住的 JWKS 为信任锚**：公钥取自本机配置的那个 endpoint，令牌的
 * `iss` 只做「非空 http(s) URL」的形态校验并参与时间窗判定，不再要求与本机派生值逐字
 * 相等——别的租户的令牌签不过我们这套公钥，安全属性不变（验签不可伪造）。
 */
private[gateway] object LocalProof:

  private val logger = NebflowLogger.forName("nebflow.gateway.local-proof")

  /**
   * 生产取数面的**稳定单例**（缓存键的一部分）：`PatAuth.httpJwksFetch` 是 `def`，
   * 每次 eta-expansion 都是新 lambda ⇒ 若直接传它，verifier 缓存的键永不相等，
   * 于是每次退出请求都会重建 verifier、丢掉 JWKS 公钥缓存（有界刷新下限也随之失效）。
   * 这里固定一次引用，缓存才真的生效。
   */
  private val productionFetch: String => Either[String, String] = url => PatAuth.httpJwksFetch(url)

  /** 生产入口：`String => IO[Option[String]]`（路由的默认验签器；测试可注入替身）。 */
  def subOf(raw: String): IO[Option[String]] =
    IO.blocking(subOfBlocking(raw, issuer = PatAuth.defaultIssuer, fetch = productionFetch))

  /**
   * 可注入版本（离线单测/隔离实例直读：issuer、JWKS 取数、时钟三者都可换）。
   *
   * `issuer=None` ⇒ None（见类头 fail-closed 第 3 条）。`raw` 形态不合 JWS ⇒
   * **不取数、不读盘**直接 None（[[PatAuth.looksLikeJws]] 同款预筛）。
   */
  private[gateway] def subOfBlocking(
    raw: String,
    issuer: Option[String],
    fetch: String => Either[String, String],
    nowSec: () => Long = () => System.currentTimeMillis() / 1000L
  ): Option[String] =
    val token = Option(raw).map(_.trim).filter(_.nonEmpty)
    token match
      case None => None
      case Some(t) if !PatAuth.looksLikeJws(t) =>
        logger.debug("local logout proof is not a JWS shape — nothing to verify")
        None
      case Some(t) =>
        issuer.map(trimSlash) match
          case None =>
            logger.warn("local logout proof present but the Logto issuer is unknown — fail-closed (no local change)")
            None
          case Some(jwksBase) =>
            // 令牌自称的 iss（未验签，仅用于时间窗/形态；信任锚是下面钉住的 JWKS 公钥）
            val claimed = nebflow.neblink.logto.LogtoAuthCode
              .decodeIdTokenClaims(t, Seq("iss"))
              .get("iss")
              .map(trimSlash)
              .filter(v => v.startsWith("https://") || v.startsWith("http://"))
            claimed match
              case None =>
                logger.info("local logout proof carries no usable iss — fail-closed")
                None
              case Some(iss) =>
                val subject = verifierFor(jwksBase, iss, fetch, nowSec).verifiedSubject(t)
                if subject.isEmpty then logger.info("local logout proof failed offline verification — fail-closed")
                subject

  private def trimSlash(s: String): String = s.trim.replaceAll("/+$", "")

  /** 验签器缓存：同 issuer + 同取数面复用（JWKS 公钥缓存/有界刷新才有意义）。 */
  private val holder =
    new AtomicReference[Option[(String, String, String => Either[String, String], PatAuth.Verifier)]](None)

  private def verifierFor(
    jwksBase: String,
    claimedIssuer: String,
    fetch: String => Either[String, String],
    nowSec: () => Long
  ): PatAuth.Verifier =
    def build(): PatAuth.Verifier =
      new PatAuth.Verifier(
        // audience/scope 在证明面上不参与判定（见 PatAuth.Verifier.verifiedSubject）；
        // 空串是显式「不声明」，不是缺省值。issuer 用令牌自称值（见类头真机注），
        // 信任锚是 jwksBase 指向的公钥集。
        PatAuth.Config(issuer = claimedIssuer, jwksUrl = s"$jwksBase/jwks", audience = "", scope = ""),
        fetch,
        nowSec,
        PatAuth.noRevocation
      )
    holder
      .updateAndGet {
        // 缓存键含**取数面**（引用比较）：生产入口是同一个单例 ⇒ 复用其 JWKS 缓存；
        // 单测注入的替身各自成键，不串味。两个键（JWKS 基址 + 自称 iss）都要相等。
        case cur @ Some((base, iss, f, v)) if base == jwksBase && iss == claimedIssuer && (f eq fetch) => cur
        case _ => Some((jwksBase, claimedIssuer, fetch, build()))
      }
      .get
      ._4

end LocalProof
