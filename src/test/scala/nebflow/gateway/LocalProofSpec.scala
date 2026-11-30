package nebflow.gateway

import munit.FunSuite

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.spec.{ECGenParameterSpec, ECParameterSpec, ECPoint, ECPublicKeySpec, RSAPublicKeySpec}
import java.security.{AlgorithmParameters, KeyFactory, KeyPair, KeyPairGenerator, Signature}
import java.util.Base64

/**
 * 回环退出的**证明令牌离线验签**单测（2026-11-26 批 ①，作者定稿：「有 `proof` 时按
 * Logto **JWKS 离线验签**并比对 `sub`」）。
 *
 * 全部离线：只能用**真密码学**的读数（真密钥对签名、真 JWKS 文档解析、真验签），
 * 因为要钉的正是「解出的 sub 不可伪造」。JWKS 取数面用替身（`String =>
 * Either[String, String]`），时钟面用固定值 ⇒ 无网络、无盘、可重复。
 *
 * 红态登记（测试纪律）：修前仓内无任何「证明令牌」面 ⇒ 这些用例对修前代码**编译不过**
 * （结构性红）；接线后转绿。判据里最关键的是 **aud/scope 不参与**（否则普通
 * access token 会被 PAT 的单档口径整片误拒）与 **None 的每一种来源都 fail-closed**。
 */
class LocalProofSpec extends FunSuite:

  private val Issuer = "https://auth.example/oidc"
  private val NowSec = 1_800_000_000L

  // ── 密钥与 JWKS（RS256 / ES384 两条真实路径） ─────────────────────────────

  private def rsaPair(): KeyPair =
    val g = KeyPairGenerator.getInstance("RSA")
    g.initialize(2048)
    g.generateKeyPair()

  private def ecPair(): KeyPair =
    val g = KeyPairGenerator.getInstance("EC")
    g.initialize(new ECGenParameterSpec("secp384r1"))
    g.generateKeyPair()

  private def b64(bytes: Array[Byte]): String = Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  private def b64Int(v: BigInteger): String = b64(stripLeadingZero(v.toByteArray))

  private def stripLeadingZero(b: Array[Byte]): Array[Byte] =
    if b.length > 1 && b(0) == 0.toByte then b.drop(1) else b

  private def rsaJwks(kid: String, pub: java.security.interfaces.RSAPublicKey): String =
    s"""{"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"$kid",
       |"n":"${b64Int(pub.getModulus)}","e":"${b64Int(pub.getPublicExponent)}"}]}""".stripMargin

  private def ecJwks(kid: String, pub: java.security.interfaces.ECPublicKey): String =
    val w = pub.getW
    s"""{"keys":[{"kty":"EC","use":"sig","alg":"ES384","kid":"$kid",
       |"x":"${b64Int(w.getAffineX)}","y":"${b64Int(w.getAffineY)}"}]}""".stripMargin

  private def jwt(header: String, payload: String, sign: Array[Byte] => Array[Byte]): String =
    val signingInput =
      s"${b64(header.getBytes(StandardCharsets.UTF_8))}.${b64(payload.getBytes(StandardCharsets.UTF_8))}"
    s"$signingInput.${b64(sign(signingInput.getBytes(StandardCharsets.UTF_8)))}"

  private def claims(sub: String, iss: String = Issuer, exp: Long = NowSec + 300, extra: String = ""): String =
    s"""{"iss":"$iss","sub":"$sub","exp":$exp,"iat":$NowSec$extra}"""

  private def rsaToken(pair: KeyPair, kid: String, payload: String): String =
    jwt(
      s"""{"alg":"RS256","kid":"$kid","typ":"JWT"}""",
      payload,
      { input =>
        val s = Signature.getInstance("SHA256withRSA")
        s.initSign(pair.getPrivate)
        s.update(input)
        s.sign()
      }
    )

  private def ecToken(pair: KeyPair, kid: String, payload: String): String =
    jwt(
      s"""{"alg":"ES384","kid":"$kid","typ":"JWT"}""",
      payload,
      { input =>
        val s = Signature.getInstance("SHA384withECDSA")
        s.initSign(pair.getPrivate)
        s.update(input)
        derToRawEcdsa(s.sign())
      }
    )

  /** JCA 输出 DER（SEQUENCE{d INTEGER r, INTEGER s}）⇒ JWS 要的裸 r‖s（各 48 B）。 */
  private def derToRawEcdsa(der: Array[Byte]): Array[Byte] =
    var i = 0
    assertEquals(der(i), 0x30.toByte)
    i += 1
    if (der(i) & 0x80) != 0 then i += 1 + (der(i) & 0x7f) else i += 1
    def readInt(): Array[Byte] =
      assertEquals(der(i), 0x02.toByte)
      i += 1
      val len = der(i) & 0xff
      i += 1
      val body = der.slice(i, i + len)
      i += len
      val trimmed = if body.length > 1 && body(0) == 0.toByte then body.drop(1) else body
      val out = new Array[Byte](48)
      System.arraycopy(trimmed, 0, out, 48 - trimmed.length, trimmed.length)
      out
    val r = readInt()
    val s = readInt()
    r ++ s

  private def verify(
    raw: String,
    jwks: String,
    issuer: Option[String] = Some(Issuer),
    now: Long = NowSec
  ): Option[String] =
    LocalProof.subOfBlocking(raw, issuer, _ => Right(jwks), () => now)

  // ── 绿：真签名验得过 ⇒ 解出 sub（且 aud/scope 不参与判定） ────────────────

  test("a genuinely RS256-signed proof yields its subject regardless of aud/scope"):
    val pair = rsaPair()
    val jwks = rsaJwks("k-rsa", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    // 刻意带一个与本机 pat.json 无关的 aud 与任意 scope：证明面不断言这两项。
    val token = rsaToken(
      pair,
      "k-rsa",
      claims(
        "logto|user-42",
        extra = ",\"aud\":\"https://anything.example/api\",\"scope\":\"whatever read\""
      )
    )
    assertEquals(verify(token, jwks), Some("logto|user-42"))

  test("the ES384 path (Logto's modern key pool) verifies too — DER is converted, not faked"):
    val pair = ecPair()
    val jwks = ecJwks("k-ec", pair.getPublic.asInstanceOf[java.security.interfaces.ECPublicKey])
    assertEquals(verify(ecToken(pair, "k-ec", claims("logto|user-ec")), jwks), Some("logto|user-ec"))

  test("the same token verifies repeatedly (stable subject — the value the endpoint compares)"):
    val pair = rsaPair()
    val jwks = rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k1", claims("logto|user-A"))
    val first = verify(token, jwks)
    val second = verify(token, jwks)
    assertEquals(first, Some("logto|user-A"))
    assertEquals(second, first, "同一张令牌两次验签必须同值")

  // ── 红：每一种「不能证明」都必须 fail-closed ────────────────────────────

  test("a signature from a different key ⇒ None (the subject cannot be forged)"):
    val signer = rsaPair()
    val other = rsaPair()
    val jwks = rsaJwks("k1", other.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    assertEquals(verify(rsaToken(signer, "k1", claims("logto|user-A")), jwks), None)

  test("an expired token ⇒ None"):
    val pair = rsaPair()
    val jwks = rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k1", claims("logto|user-A", exp = NowSec - 1))
    assertEquals(verify(token, jwks), None)

  // 🔴 真机实测定下的判据（2026-11-26，生产租户）：令牌 iss 与本机配置的 endpoint
  // 主机名不同（auth.mystand.space vs auth.nebflow.space）**不是**拒绝理由 ——
  // 信任锚是钉住的 JWKS 公钥，别的租户签不过我们的公钥。
  test("real deployment shape: iss host ≠ configured endpoint host, signed by OUR key ⇒ accepted"):
    val pair = rsaPair()
    val jwks = rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k1", claims("logto|user-A", iss = "https://auth.mystand.space/oidc"))
    assertEquals(verify(token, jwks, issuer = Some("https://auth.nebflow.space/oidc")), Some("logto|user-A"))

  test("a foreign tenant's token is still refused — its key is not in our pinned JWKS"):
    val ours = rsaPair()
    val theirs = rsaPair()
    val jwks = rsaJwks("k1", ours.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(theirs, "k1", claims("logto|user-A", iss = "https://evil.example/oidc"))
    assertEquals(verify(token, jwks), None)

  test("a token whose iss is not an http(s) URL ⇒ None (shape guard, fail-closed)"):
    val pair = rsaPair()
    val jwks = rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k1", claims("logto|user-A", iss = "not-a-url"))
    assertEquals(verify(token, jwks), None)

  test("a token with no sub ⇒ None (nothing to compare)"):
    val pair = rsaPair()
    val jwks = rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k1", s"""{"iss":"$Issuer","exp":${NowSec + 60}}""")
    assertEquals(verify(token, jwks), None)

  test("an unknown kid ⇒ None and the JWKS document is fetched (bounded refresh path)"):
    val pair = rsaPair()
    val fetched = new java.util.concurrent.atomic.AtomicInteger(0)
    val jwks = rsaJwks("k-other", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey])
    val token = rsaToken(pair, "k-missing", claims("logto|user-A"))
    val result = LocalProof.subOfBlocking(
      token,
      Some(Issuer),
      _ =>
        fetched.incrementAndGet(); Right(jwks)
      ,
      () => NowSec
    )
    assertEquals(result, None)
    assert(fetched.get() >= 1, "陌生 kid 必须触发一次取数（否则设置好的密钥永远用不上）")

  test("a garbage / non-JWS value ⇒ None without touching the JWKS fetch"):
    val fetched = new java.util.concurrent.atomic.AtomicInteger(0)
    val result = LocalProof.subOfBlocking(
      "not-a-jwt",
      Some(Issuer),
      _ =>
        fetched.incrementAndGet(); Right("""{"keys":[]}""")
      ,
      () => NowSec
    )
    assertEquals(result, None)
    assertEquals(fetched.get(), 0, "非 JWS 形态不做任何取数（零成本预筛）")

  test("an unknown issuer (no Logto config) ⇒ None and no fetch — fail-closed, never 'trust by default'"):
    val pair = rsaPair()
    val fetched = new java.util.concurrent.atomic.AtomicInteger(0)
    val token = rsaToken(pair, "k1", claims("logto|user-A"))
    val result = LocalProof.subOfBlocking(
      token,
      None,
      _ =>
        fetched.incrementAndGet();
        Right(rsaJwks("k1", pair.getPublic.asInstanceOf[java.security.interfaces.RSAPublicKey]))
      ,
      () => NowSec
    )
    assertEquals(result, None)
    assertEquals(fetched.get(), 0)

  test("a JWKS fetch failure ⇒ None (fail-closed, no cached-trust upgrade)"):
    val pair = rsaPair()
    val token = rsaToken(pair, "k1", claims("logto|user-A"))
    assertEquals(
      LocalProof.subOfBlocking(token, Some(Issuer), _ => Left("HTTP 503"), () => NowSec),
      None
    )

  test("an alg/key-type mismatch (HS/RSA confusion attempt) ⇒ None"):
    // 声称 RS256 但用 EC 密钥签：签名材料与密钥类型不匹配 ⇒ 拒。
    val ec = ecPair()
    val rsa = rsaPair()
    val jwks = ecJwks("k1", ec.getPublic.asInstanceOf[java.security.interfaces.ECPublicKey])
    val token = rsaToken(rsa, "k1", claims("logto|user-A"))
    assertEquals(verify(token, jwks), None)

end LocalProofSpec
