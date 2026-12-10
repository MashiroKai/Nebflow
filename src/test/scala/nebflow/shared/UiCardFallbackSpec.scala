package nebflow.shared

import nebflow.social.outbound.OutboundText

final class UiCardFallbackSpec extends munit.FunSuite:

  test("flow-v and flow-h downgrade to ordered lists with title and cap"):
    val md =
      """Intro text
        |```uicard
        |{
        |  "type": "flow-v",
        |  "title": "消息流转",
        |  "steps": [
        |    {"t": "输入接收", "s": "WS / 渠道接入", "icon": "search"},
        |    {"t": "语义路由", "s": "模型生成 uicard", "icon": "cpu"},
        |    {"t": "客户端渲染", "icon": "code"}
        |  ],
        |  "cap": "结构化消息流转完成"
        |}
        |```
        |Outro text""".stripMargin
    val out = UiCardFallback.downgrade(md)
    assert(out.contains("**消息流转**"))
    assert(out.contains("1. **输入接收** — WS / 渠道接入"))
    assert(out.contains("2. **语义路由** — 模型生成 uicard"))
    assert(out.contains("3. **客户端渲染**"))
    assert(out.contains("> 结构化消息流转完成"))
    assert(!out.contains("```uicard"))
    assert(out.contains("Intro text") && out.contains("Outro text"))

  test("tree downgrades to 2-level indented list"):
    val md =
      """```uicard
        |{
        |  "type": "tree",
        |  "title": "会话矩阵",
        |  "root": {"t": "uicard 协议", "icon": "box"},
        |  "children": [
        |    {"t": "Ask 会话", "s": "uicard + Card"},
        |    {"t": "Bot 会话", "s": "uicard + Pop"},
        |    {"t": "临时会话", "s": "uicard + Pop"}
        |  ]
        |}
        |```""".stripMargin
    val out = UiCardFallback.downgrade(md)
    assert(out.contains("- **uicard 协议**"))
    assert(out.contains("  - Ask 会话 — uicard + Card"))
    assert(out.contains("  - Bot 会话 — uicard + Pop"))
    assert(out.contains("  - 临时会话 — uicard + Pop"))

  test("compare downgrades to two-column markdown table"):
    val md =
      """```uicard
        |{
        |  "type": "compare",
        |  "title": "FPGA vs SoC",
        |  "left": {"t": "FPGA", "points": ["可编程逻辑", "超低确定性延迟"]},
        |  "right": {"t": "SoC", "points": ["通用算力强", "生态工具链完善"]},
        |  "cap": "按延迟与吞吐权衡选型"
        |}
        |```""".stripMargin
    val out = UiCardFallback.downgrade(md)
    assert(out.contains("| FPGA | SoC |"))
    assert(out.contains("|---|---|"))
    assert(out.contains("| 可编程逻辑 | 通用算力强 |"))
    assert(out.contains("| 超低确定性延迟 | 生态工具链完善 |"))
    assert(out.contains("> 按延迟与吞吐权衡选型"))

  test("kv downgrades to Key/Value markdown table"):
    val md =
      """```uicard
        |{
        |  "type": "kv",
        |  "items": [
        |    {"k": "Spacing", "v": "8pt grid", "s": "s1..s4"},
        |    {"k": "Radius", "v": "16px / 12px"}
        |  ]
        |}
        |```""".stripMargin
    val out = UiCardFallback.downgrade(md)
    assert(out.contains("| Key | Value |"))
    assert(out.contains("| Spacing | 8pt grid (s1..s4) |"))
    assert(out.contains("| Radius | 16px / 12px |"))

  test("hard rules: unknown type, >6 steps, >2 tree levels, >4 compare points, invalid JSON preserve code block"):
    val overSteps =
      """```uicard
        |{"type":"flow-h","steps":[{"t":"1"},{"t":"2"},{"t":"3"},{"t":"4"},{"t":"5"},{"t":"6"},{"t":"7"}]}
        |```""".stripMargin
    assertEquals(UiCardFallback.downgrade(overSteps), overSteps)

    val deepTree =
      """```uicard
        |{"type":"tree","root":{"t":"r"},"children":[{"t":"c1","children":[{"t":"grand"}]}]}
        |```""".stripMargin
    assertEquals(UiCardFallback.downgrade(deepTree), deepTree)

    val overCompare =
      """```uicard
        |{"type":"compare","left":{"t":"L","points":["1","2","3","4","5"]},"right":{"t":"R","points":["a"]}}
        |```""".stripMargin
    assertEquals(UiCardFallback.downgrade(overCompare), overCompare)

    val unknownType =
      """```uicard
        |{"type":"timeline","items":[]}
        |```""".stripMargin
    assertEquals(UiCardFallback.downgrade(unknownType), unknownType)

    val invalidJson =
      """```uicard
        |{not valid json
        |```""".stripMargin
    assertEquals(UiCardFallback.downgrade(invalidJson), invalidJson)

  test("OutboundText.toPlain downgrades uicard before stripping markdown"):
    val md =
      """```uicard
        |{"type":"flow-h","title":"引牌生命周期","steps":[{"t":"生成"},{"t":"引用"},{"t":"归档"}]}
        |```""".stripMargin
    val plain = OutboundText.toPlain(md)
    assert(!plain.contains("```uicard"))
    assert(plain.contains("引牌生命周期"))
    assert(plain.contains("生成"))
    assert(plain.contains("归档"))

  test(
    "link layer downgrade: inline bare URL -> [title](url), standalone URL -> title + link line, Sources -> markdown list"
  ):
    val md =
      """刚看了 https://xiaohu.ai/article/chatgpt-intelligent-ui 这篇文章。
        |
        |https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt
        |
        |Sources:
        |https://xiaohu.ai/article/chatgpt-intelligent-ui
        |https://www.openui.com/blog/how-chatgpt-intelligent-ui-works""".stripMargin
    val out = UiCardFallback.downgrade(md)
    assert(out.contains("[xiaohu.ai](https://xiaohu.ai/article/chatgpt-intelligent-ui)"))
    assert(out.contains("**help.openai.com**\nhttps://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt"))
    assert(out.contains("- [xiaohu.ai](https://xiaohu.ai/article/chatgpt-intelligent-ui)"))
    assert(out.contains("- [openui.com](https://www.openui.com/blog/how-chatgpt-intelligent-ui-works)"))

  test("link layer downgrade with known titles preserves code blocks and existing markdown links"):
    val md =
      """参见 [官方FAQ](https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt) 与 https://xiaohu.ai/article/chatgpt-intelligent-ui
        |```
        |https://raw-in-code.example.com/keep-literal
        |```""".stripMargin
    val out = UiCardFallback.downgradeLinks(
      md,
      Map("https://xiaohu.ai/article/chatgpt-intelligent-ui" -> "ChatGPT Intelligent UI 技术拆解")
    )
    assert(out.contains("[官方FAQ](https://help.openai.com/en/articles/20001598-intelligent-ui-in-chatgpt)"))
    assert(out.contains("[ChatGPT Intelligent UI 技术拆解](https://xiaohu.ai/article/chatgpt-intelligent-ui)"))
    assert(out.contains("https://raw-in-code.example.com/keep-literal"))
