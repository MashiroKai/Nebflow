package nebflow.cli

import munit.FunSuite

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class CliConsoleSpec extends FunSuite:

  private val gbk: Charset = Charset.forName("GBK")

  test("sanitizeForCharset maps unmappable symbols cleanly in GBK without '?'") {
    val input = "✓ [NebflowAutoStart] 登记指向品牌 launcher — 状态正常 ● \u2580\u2584\u2588 ✗"
    val out = CliConsole.sanitizeForCharset(input, gbk)
    assert(!out.contains('?'), s"unexpected '?' in: $out")
    assert(out.startsWith("+ [NebflowAutoStart] 登记指向品牌 launcher — 状态正常"))
    assert(out.contains("#"))
    assert(!out.contains('\u2580'))
    assert(out.endsWith("x"))
  }

  test("sanitizeForCharset preserves all glyphs in UTF-8") {
    val input = "✓ ✗ \u2580\u2584\u2588 ● — 中文"
    assertEquals(CliConsole.sanitizeForCharset(input, StandardCharsets.UTF_8), input)
  }

  test("safePrintStream eliminates '?' replacement on GBK PrintStream (with negative control)") {
    val line = "✓ Gateway running — 正常\n"

    // Negative control: raw GBK PrintStream turns ✓ into '?'
    val rawBaos = new ByteArrayOutputStream()
    val rawPs = new PrintStream(rawBaos, true, gbk)
    rawPs.print(line)
    rawPs.flush()
    val rawDecoded = new String(rawBaos.toByteArray, gbk)
    assert(rawDecoded.startsWith("?"), s"expected raw GBK PrintStream to emit '?', got: $rawDecoded")

    // Positive: CliConsole.safePrintStream emits '+' and preserves Chinese
    val safeBaos = new ByteArrayOutputStream()
    val safeTarget = new PrintStream(safeBaos, true, gbk)
    val safePs = CliConsole.safePrintStream(safeTarget, gbk)
    safePs.print(line)
    safePs.flush()
    val safeBytes = safeBaos.toByteArray
    assert(!safeBytes.contains('?'.toByte), "safePrintStream must never emit '?' (0x3f)")
    val safeDecoded = new String(safeBytes, gbk)
    assertEquals(safeDecoded, "+ Gateway running — 正常\n")
  }
end CliConsoleSpec
