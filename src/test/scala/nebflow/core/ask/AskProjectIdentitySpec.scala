package nebflow.core.ask

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.core.BotRecord

/* ═══════════════════════════════════════════════════════════════════════════
 * 转交通道统一批（作者 2026-12-12 裁定②③）· ask 项目身份段红面
 *
 * 作者裁定逐字要点：
 *   ② `ask` 会话要有项目身份标识：文档归属项目 → ask 上下文包含所属项目 + 绑定
 *      Bot 信息；
 *   ③ 不确定（0 个或多个绑定 Bot）时用 `selection_required` 让用户点选，**绝不猜、
 *      无绑定时候选 = 全部 Bot 点选，绝不回落 default Bot**。
 *
 * 本 spec 钉死提示词侧的三个态与一个降级：
 *   S1 有项目 + 恰绑 1 个 Bot ⇒ 身份段给出项目名/Bot 名/id/intro + 「自动送达」口径；
 *   S2 无项目（解析不到归属）⇒ **无身份段**（提示词其余部分逐字不变）；
 *   S3 多 Bot / 0 Bot ⇒ 身份段列名单 + 「由用户点选，不要自己猜」口径（0 Bot 明说
 *      候选 = 全部 Bot）；
 *   S4 解析失败（异常）⇒ 降级为无身份段，问答不阻塞（`projectIdentityFor` 的语义）。
 * ═══════════════════════════════════════════════════════════════════════════ */
final class AskProjectIdentitySpec extends CatsEffectSuite:

  private def bot(id: String, name: String, intro: String): BotRecord =
    BotRecord(id = id, name = name, intro = intro, createdAt = 0L, updatedAt = 0L)

  private val oneBot = AskSessions.ProjectBotResolution(Some("stand"), List(bot("bot-alpha", "Alpha", "代码实施")))

  private val twoBots = AskSessions.ProjectBotResolution(
    Some("stand"),
    List(bot("bot-alpha", "Alpha", "代码实施"), bot("bot-beta", "Beta", "部署"))
  )
  private val noBots = AskSessions.ProjectBotResolution(Some("stand"), Nil)

  test("S1 有项目 + 恰绑 1 个 Bot：身份段给项目名、Bot 名/id/intro 与自动送达口径") {
    val identity = AskContextAssembler.identityFrom(Some(oneBot))
    assert(identity.isDefined, "归属项目存在 ⇒ 必须有身份快照")
    assert(identity.exists(_.projectName == "stand"), clue(identity))
    val section = AskContextAssembler.identitySection(identity)
    assert(section.contains("【项目身份】"), section)
    assert(section.contains("stand"), "身份段必须给出项目名")
    assert(section.contains("Alpha"), "身份段必须给出 Bot 名")
    assert(section.contains("bot-alpha"), "身份段必须给出 Bot id")
    assert(section.contains("代码实施"), "身份段必须给出 Bot 一句 intro")
    assert(section.contains("自动送达"), "恰绑 1 个时必须说明自动送达")
    assert(section.contains("HandoffToBot"), "转交通道必须点名 HandoffToBot")
    assert(section.contains("""SendMessage(to="bot:"""), "转交通道必须点名 SendMessage(to=\"bot:...\")")
    // 提示词挂载点：身份段在系统提示里（contextBlock 之前）
    val prompt = AskContextAssembler.promptFor("notes.md", "/vault/notes.md", "CONTEXT", identity)
    assert(prompt.contains("【项目身份】"), "身份段必须进系统提示")
    assert(prompt.indexOf("【项目身份】") < prompt.indexOf("CONTEXT"), "身份段在上下文块之前")
    assert(!prompt.contains("send_message"), "旧的 ask 专属转交工具不得再出现在提示词里")
  }

  test("S2 无项目归属：无身份段，提示词其余部分不变") {
    assertEquals(AskContextAssembler.identityFrom(None), None)
    assertEquals(
      AskContextAssembler.identityFrom(Some(AskSessions.ProjectBotResolution(None, List(bot("bot-x", "X", ""))))),
      None,
      "项目名为空 = 无归属（即便名册解析出 Bot，也不该自称某个项目）"
    )
    val withNone = AskContextAssembler.promptFor("notes.md", "/vault/notes.md", "CONTEXT", None)
    val legacy = AskContextAssembler.promptFor("notes.md", "/vault/notes.md", "CONTEXT")
    assertEquals(withNone, legacy, "缺省（None）必须与旧调用逐字等价")
    assert(!withNone.contains("【项目身份】"), "无归属不得出现空身份段")
  }

  test("S3 多 Bot / 0 Bot：列名单并要求用户点选（0 时候选 = 全部 Bot），不猜") {
    val multi = AskContextAssembler.identitySection(AskContextAssembler.identityFrom(Some(twoBots)))
    assert(multi.contains("Alpha") && multi.contains("Beta"), multi)
    assert(multi.contains("多个 Bot"), multi)
    assert(multi.contains("点选"), multi)
    assert(multi.contains("不要自己猜") || multi.contains("别替用户选"), multi)
    assert(!multi.contains("自动送达"), "多绑定时不得承诺自动送达")

    val zero = AskContextAssembler.identitySection(AskContextAssembler.identityFrom(Some(noBots)))
    assert(zero.contains("【项目身份】"), zero)
    assert(zero.contains("stand"), zero)
    assert(zero.contains("暂未绑定 Bot"), zero)
    assert(zero.contains("全部 Bot"), "0 绑定时候选必须说明 = 全部 Bot")
    assert(zero.contains("不要自己猜"), zero)
  }

  test("S4 解析失败降级为无身份段：问答不阻塞（异常不冒泡）") {
    // 生产路径 = AskServices.projectIdentityFor：resolve 失败 → None（不 raiseError）。
    // 本 spec 用同一表达式形态验证降级语义（IO 失败不得毒化提示词组装）。
    val failing: IO[Option[AskProjectIdentity]] = IO
      .raiseError[AskSessions.ProjectBotResolution](new RuntimeException("project store unavailable"))
      .map(res => AskContextAssembler.identityFrom(Some(res)))
      .handleErrorWith(_ => IO.pure(None))
    failing.map { identity =>
      assertEquals(identity, None, "解析失败 = 无身份段")
      val prompt = AskContextAssembler.promptFor("notes.md", "/vault/notes.md", "CONTEXT", identity)
      assert(prompt.contains("CONTEXT"), "失败降级后提示词照常组装（问答继续）")
      assert(!prompt.contains("【项目身份】"), prompt)
    }
  }

end AskProjectIdentitySpec
