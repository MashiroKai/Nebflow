package nebflow.social.outbound

import munit.FunSuite

class ReportBlockSpec extends FunSuite:

  test("only report bodies are extracted on the root face, independent of the retired gate") {
    assertEquals(
      OutputBlock.extractGated("secret <report> A </report> middle <report>B</report>", rootSession = true),
      OutputBlock.Extracted("A\n\nB")
    )
    assertEquals(OutputBlock.extract("<output>old</output>"), OutputBlock.NoBlocks)
    assertEquals(OutputBlock.extract("<report></report>"), OutputBlock.Extracted(""))
  }

  test("the non-root face ships the text verbatim minus the markers (2026-12-05 ruling)") {
    val raw = "secret <report> A </report> middle <report>B</report>"
    assertEquals(
      OutputBlock.extractGated(raw, rootSession = false),
      OutputBlock.Extracted("secret  A  middle B")
    )
    // Nothing else is reshaped: a text without markers is byte-identical.
    val noTags = "叙述 <span style=\"color:red\">红</span>\n```mermaid\ngraph TD\n```\n尾述"
    assertEquals(OutputBlock.extractGated(noTags, rootSession = false), OutputBlock.Extracted(noTags))
  }

  test("an outbound payload never carries the markers: the bodies survive whole (one and several blocks)") {
    val one =
      "前言\n<report>\n主机就是 DESKTOP-SPE3UDA，<span style=\"color:#3c3\">绿点</span>。\n第二行 su 换行\n</report>\n后记"
    val several =
      "叙述A\n<report>第一块\n第二行</report>\n\n<report>第二块 <span style=\"x\">内联</span></report>\n尾述"
    val Marker = "</?report>".r

    def bodyOf(text: String, root: Boolean): String =
      OutputBlock.extractGated(text, root) match
        case OutputBlock.Extracted(inner) => inner
        case other => fail(s"expected a deliverable body, got $other for $text")

    for root <- List(false, true) do
      val single = bodyOf(one, root)
      assert(Marker.findFirstIn(single).isEmpty, s"root=$root leaked a marker: $single")
      assert(single.contains("主机就是 DESKTOP-SPE3UDA"), s"root=$root lost the body: $single")
      assert(
        single.contains("<span style=\"color:#3c3\">绿点</span>。"),
        s"root=$root lost the inline markup: $single"
      )
      assert(single.contains("第二行 su 换行"), s"root=$root lost the body's own newline: $single")

      val multi = bodyOf(several, root)
      assert(Marker.findFirstIn(multi).isEmpty, s"root=$root leaked a marker: $multi")
      val first = multi.indexOf("第一块\n第二行")
      val second = multi.indexOf("第二块 <span style=\"x\">内联</span>")
      assert(first >= 0 && second > first, s"root=$root reordered or glued the blocks: $multi")
    end for

    // Inside a fence / blockquote / inline code a tag is content, not a marker:
    // the same reading [[OutputBlock.extract]] applies (one rule, no second parser).
    val quoted = "> <report>引用</report>\n`<report>行内码</report>`\n```html\n<report>围栏</report>\n```"
    assertEquals(OutputBlock.stripMarkers(quoted), quoted)
  }

  test("strip markers keeps the surrounding blank lines — blocks are never run together") {
    assertEquals(
      OutputBlock.stripMarkers("前\n<report>\n甲\n\n乙\n</report>\n\n<report>丙</report>\n后"),
      "前\n\n甲\n\n乙\n\n\n丙\n后"
    )
  }

  test("invalid structures fail closed") {
    assertEquals(OutputBlock.extract("<report>unfinished"), OutputBlock.Unbalanced)
    assertEquals(OutputBlock.extract("<report><report>x</report></report>"), OutputBlock.Unbalanced)
    assertEquals(OutputBlock.extract("</report>"), OutputBlock.Unbalanced)
  }

  test("quoted and code examples are not structural tags") {
    assertEquals(
      OutputBlock.extract(
        "> <report>quoted</report>\n`<report>inline</report>`\n```html\n<report>fenced</report>\n```"
      ),
      OutputBlock.NoBlocks
    )
    assertEquals(OutputBlock.extract("`<report>x</report>` <report>visible</report>"), OutputBlock.Extracted("visible"))
  }
end ReportBlockSpec
