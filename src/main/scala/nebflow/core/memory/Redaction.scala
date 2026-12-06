package nebflow.core.memory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.regex.Pattern

/**
 * 脱敏关卡（设计件审核意见 8「脱敏关卡」的写入侧实现）：凭据**值**不得以明文进库，
 * 只留引用名、指纹或哈希。
 *
 * == 两条关卡 ==
 *   1. **声明式**：调用方在 [[StructuredMemoryStore.Entry.credentialValue]] 给出的原始
 *      值，由写入器逐处替换成 `[REDACTED:credential:<指纹前12>]`，完整 sha256 另存
 *      `value_fp`——原值一次都不写进任何列。
 *   2. **形态式**：[[mask]] 对正文里「看起来就是凭据」的子串打码（`sk-…` / `pk-…` /
 *      `Bearer …` / `password=…` 等键值对 / 40 位以上 hex / 32 位以上 base64 串）。
 *      这一条兜住「调用方忘了声明」的情形。
 *
 * 打码形态 `[REDACTED:<kind>:<指纹前12>]` 自身不含任何凭据形态（不含长 hex / 长
 * base64 连续段），故 [[mask]] **幂等**：重复打码不再变化（有 spec 钉住）。指纹取
 * sha256 前 12 位：够做「同一个值 vs 不同值」的机械核对，又不足以还原原值。
 */
object Redaction:

  final case class Rule(kind: String, pattern: Pattern, valueGroup: Int)

  private val Rules: List[Rule] = List(
    // 供应商密钥前缀形态（OpenAI/Irical 风格 sk-/pk-/rk-）。
    Rule("key", Pattern.compile("""\b(?:sk|pk|rk)-[A-Za-z0-9_\-]{16,}"""), 0),
    // Authorization: Bearer <长串>。
    Rule("bearer", Pattern.compile("""(?i)\bbearer\s+[A-Za-z0-9._\-+/=]{12,}"""), 0),
    // 键值形态：保留键名，只打码值。`(?!\[REDACTED)` 跳过已打码的值，保证幂等。
    Rule(
      "kv",
      Pattern.compile(
        """(?i)\b(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key)\b\s*[:=]\s*(?!\[REDACTED)("[^"]{3,}"|'[^']{3,}'|[^\s,;)\]]{3,})"""
      ),
      1
    ),
    // 长 hex（git sha-1 是 40 位、sha256 是 64 位；短 sha 前缀不受影响）。
    Rule("hex", Pattern.compile("""\b[0-9a-fA-F]{40,}\b"""), 0),
    // 长 base64/URL-safe 串（32 位以上连续 base64 字符集）。
    Rule("b64", Pattern.compile("""\b[A-Za-z0-9+/]{32,}={0,2}"""), 0)
  )

  /** 把正文里所有凭据形态子串替换为 `[REDACTED:<kind>:<指纹前12>]`。 */
  def mask(text: String): String =
    if text == null || text.isEmpty then text
    else Rules.foldLeft(text) { (acc, rule) => applyRule(acc, rule) }

  /** 检测正文是否仍包含未脱敏的凭据形态（用于 §2.4 第 ⑥ 关「脱敏关」：命中即拒收）。 */
  def containsCredential(text: String): Boolean =
    text != null && text.nonEmpty && Rules.exists(_.pattern.matcher(text).find())

  /** 一个值的指纹（sha256 hex，全长；库里只存这一串，不存值）。 */
  def fingerprint(value: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.digest(value.getBytes(StandardCharsets.UTF_8)).map(b => f"$b%02x").mkString

  def marker(kind: String, value: String): String = s"[REDACTED:$kind:${fingerprint(value).take(12)}]"

  private def applyRule(text: String, rule: Rule): String =
    val matcher = rule.pattern.matcher(text)
    val sb = new java.lang.StringBuilder()
    var last = 0
    var changed = false
    while matcher.find() do
      val start = if rule.valueGroup > 0 then matcher.start(rule.valueGroup) else matcher.start()
      val end = if rule.valueGroup > 0 then matcher.end(rule.valueGroup) else matcher.end()
      if start >= last then
        sb.append(text, last, start)
        sb.append(marker(rule.kind, text.substring(start, end)))
        last = end
        changed = true
    if !changed then text
    else
      sb.append(text, last, text.length)
      sb.toString

end Redaction
