package nebflow.shared

import munit.FunSuite

class PreviewPlainTextSpec extends FunSuite:

  test("expanded quote block extracts short name without raw markers") {
    val onlyQuote =
      "[引用 · 收工令 · 来自 作者 · 2026-12-09 22:26 · 共 3 字]\n先到这\n[引用结束 · 4127caaf-000004 · 共 3 字]"
    assertEquals(PreviewPlainText.toPlainPreview(onlyQuote), "[引用: 收工令]")
    assertEquals(PreviewPlainText.toPlainPreview(s"$onlyQuote\n收到"), "[引用: 收工令] 收到")
  }

  test("unresolved quote marker strips diagnostic and keeps short name") {
    val spaceBad =
      "[引用未能解析：{{msg:4127caaf-000004 收工令}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写十六进制会话短码 + `-` + 6 位序号（可选 `|短名`，短名 1-40 字、禁花括号/竖线/换行）。请让发送方按「双花括号 + msg:sid8-seq6」重写。 收工。"
    assertEquals(PreviewPlainText.toPlainPreview(spaceBad), "[引用: 收工令] 收工。")

    val pipeBad = "[引用未能解析：{{msg:4127caaf-000004|收工令}}] 原因：映射缺失"
    assertEquals(PreviewPlainText.toPlainPreview(pipeBad), "[引用: 收工令]")

    val noShort = "[引用未能解析：{{msg:4127caaf-000004}}] 原因：格式残缺"
    assertEquals(PreviewPlainText.toPlainPreview(noShort), "[引用消息]")
  }

  test("truncated msg, delegate, takeover tokens are sanitized") {
    assertEquals(PreviewPlainText.toPlainPreview("请看 {{msg:4127caaf"), "请看")
    assertEquals(PreviewPlainText.toPlainPreview("已派发 {{delegate:del-123|任务名}}"), "已派发 任务名")
    assertEquals(PreviewPlainText.toPlainPreview("查看 {{delegate:del-123}}"), "查看 [任务]")
    assertEquals(PreviewPlainText.toPlainPreview("处理 {{takeover:corr-1}}"), "处理 [浏览器接管]")
  }

  test("report, details, inline HTML, and Markdown are sanitized") {
    val raw =
      "过程<details><summary>思考</summary>细节</details><report><span style=\"color:red\">结论</span>：**完成** [链接](https://a.com) ![图](https://a.png) 🎉</report>"
    assertEquals(PreviewPlainText.toPlainPreview(raw), "结论：完成 链接 [图片] 🎉")
    assertEquals(PreviewPlainText.toPlainPreview("```mermaid\ngraph TD\n```"), "[图表]")
    assertEquals(PreviewPlainText.toPlainPreview("```uicard\n{}\n```"), "[卡片]")
    assertEquals(PreviewPlainText.toPlainPreview("# 标题\n- 项1\n1. 项2"), "标题 项1 项2")
  }

  test("toSnippet truncates after sanitizing so tokens are never cut in half") {
    val raw =
      "[引用未能解析：{{msg:4127caaf-000004 收工令}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写十六进制会话短码 + `-` + 6 位序号（可选 `|短名`，短名 1-40 字、禁花括号/竖线/换行）。请让发送方按「双花括号 + msg:sid8-seq6」重写。 收工。"
    val snippet = PreviewPlainText.toSnippet(raw, 80)
    assertEquals(snippet, "[引用: 收工令] 收工。")
    assert(!snippet.contains("{{msg:"))
    assert(!snippet.contains("引用未能解析"))
  }
