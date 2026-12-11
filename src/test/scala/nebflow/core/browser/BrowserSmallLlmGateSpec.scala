package nebflow.core.browser

import io.circe.JsonObject
import munit.CatsEffectSuite
import nebflow.actor.AgentDef
import nebflow.core.tools.*
import nebflow.shared.AgentModelConfig

/**
 * 小 LLM 档门（作者 2026-12-11 裁定 ④，方案 A「按已配置的 small-llm 槽比对」）契约。
 *
 * 钉死：
 *  1. `small-llm` 槽**显式配置**且会话生效模型 == 该槽首选 ⇒ 九动词拒绝（覆盖
 *     temp（主会话槽）/ bot（定义自带模型）/ subagent（subagent 槽）三层）；
 *  2. 已配置但会话模型不同 ⇒ 放行（调用面照常走）；
 *  3. 槽未配置（`SchemePolicy.smallLlmModel()` 回落主模型）⇒ **不误杀**——即使回退值
 *     与会话模型相同；
 *  4. 会话级显式覆盖（`sessionModelOverrides` → `ToolContext.sessionModelOverride`）
 *     优先于槽链：切到 small-llm 被拒、切回标准档放行；
 *  5. 判据域只覆盖九动词（身份门与档位门正交：身份放行的三层仍可被档位门拒）。
 */
class BrowserSmallLlmGateSpec extends CatsEffectSuite:

  private val previousRoot = nebflow.shared.PathUtil.dataRoot
  private var root: os.Path = previousRoot

  override def beforeEach(context: BeforeEach): Unit =
    root = os.temp.dir(prefix = "bv-small-llm-")
    nebflow.shared.PathUtil.setDataRoot(root)

  override def afterEach(context: AfterEach): Unit =
    nebflow.shared.PathUtil.setDataRoot(previousRoot)

  /** 写一个模型槽的 agent.json（`preferred` 即 `provider/model` 引用）。 */
  private def writeSlot(slot: String, preferred: String): Unit =
    val dir = root / "agents" / slot
    os.makeDir.all(dir)
    os.write.over(dir / "agent.json", s"""{"model":{"preferred":"$preferred"}}""")

  private def ctxFor(
    agentName: String,
    sessionId: String,
    role: String,
    depth: Int = 0,
    overrideModel: Option[String] = None,
    defModel: Option[String] = None
  ): ToolContext =
    ToolContext(
      projectRoot = "/tmp",
      sessionId = Some(sessionId),
      depth = depth,
      agentDef = Some(
        AgentDef(
          name = agentName,
          description = "",
          tools = Nil,
          model = defModel.map(m => AgentModelConfig(preferred = Some(m)))
        )
      ),
      executionIdentity = Some(ToolExecutionIdentity.issue(agentName, role)),
      sessionModelOverride = overrideModel
    )

  private def refusalOf(ctx: ToolContext): Option[String] =
    BrowserSmallLlmGate.refusalForSession(
      ctx.sessionId,
      ctx.sessionModelOverride,
      ctx.agentDef.flatMap(_.model).flatMap(_.preferred)
    )

  test("small-llm 槽已配置且会话生效模型命中 ⇒ 九动词全拒（temp / bot / subagent 三层）") {
    writeSlot("small-llm", "prov/small")
    writeSlot("Nebula", "prov/small") // temp/ask 归主会话槽
    writeSlot("subagent", "prov/small") // delegate/subagent 归 subagent 槽

    val layers = List(
      "temp" -> ctxFor("temp", "temp-abc", "temp"),
      "bot" -> ctxFor("custom-bot", "bot-1", "bot", defModel = Some("prov/small")),
      "subagent" -> ctxFor("subagent-worker", "delegate-x", "subagent", depth = 1)
    )

    layers.foreach { case (layer, ctx) =>
      // 身份门仍放行（与档位门正交）
      BrowserVerbNames.All.foreach { n =>
        assert(ToolRegistry.TOOL_MAP(n).admitsExecutionIdentity(ctx), s"$n identity gate must stay open for $layer")
      }
      assertEquals(refusalOf(ctx), Some("prov/small"), s"$layer must hit the small-LLM gate")
    }

    // 调用面：拒绝发生在碰浏览器之前（左值 + 明确的档位文案）
    val tempCtx = layers.head._2
    BrowserStateTool.call(JsonObject.empty, tempCtx).map { res =>
      assert(res.isLeft)
      val msg = res.left.toOption.get.message
      assert(msg.contains(BrowserSmallLlmGate.Code), msg)
      assert(msg.contains("prov/small"), msg)
      assert(msg.contains("小 LLM"), msg)
    }
  }

  test("small-llm 槽已配置但会话模型不同 ⇒ 九动词照常放行（调用面走到离线态）") {
    writeSlot("small-llm", "prov/small")
    writeSlot("Nebula", "prov/big")

    val tempCtx = ctxFor("temp", "temp-abc", "temp")
    assertEquals(refusalOf(tempCtx), None)
    assertEquals(BrowserSmallLlmGate.configuredSmallLlmModel(), Some("prov/small"))
    BrowserStateTool.call(JsonObject.empty, tempCtx).map { res =>
      assert(res.isRight, s"expected the verb to run, got $res")
    }
  }

  test("small-llm 槽未配置（smallLlmModel 回落主链）⇒ 不误杀——即使回退值与会话模型相同") {
    writeSlot("Nebula", "prov/flash") // 主链与会话模型
    // 回退口径确实给出"某个小模型引用"（= 主链），这就是误判陷阱的来源
    assert(nebflow.core.SchemePolicy.smallLlmModel().preferred.nonEmpty)
    // 但显式配置判据为空 ⇒ 不拦
    assertEquals(BrowserSmallLlmGate.configuredSmallLlmModel(), None)
    val tempCtx = ctxFor("temp", "temp-abc", "temp")
    assertEquals(refusalOf(tempCtx), None)
    BrowserStateTool.call(JsonObject.empty, tempCtx).map { res =>
      assert(res.isRight, s"unconfigured small-llm slot must not block, got $res")
    }
  }

  test("会话显式切换模型覆盖：切到 small-llm 被拒、切回标准档放行，且覆盖压过槽链") {
    writeSlot("small-llm", "prov/small")
    writeSlot("Nebula", "prov/big")

    val toSmall = ctxFor("temp", "temp-abc", "temp", overrideModel = Some("prov/small"))
    val toStandard = ctxFor("temp", "temp-abc", "temp", overrideModel = Some("prov/big"))
    val noOverride = ctxFor("temp", "temp-abc", "temp")
    assertEquals(refusalOf(toSmall), Some("prov/small"))
    assertEquals(refusalOf(toStandard), None)
    assertEquals(refusalOf(noOverride), None) // 槽链 = prov/big

    // 槽链命中但覆盖指向标准档 ⇒ 仍放行（覆盖优先）
    writeSlot("Nebula", "prov/small")
    assertEquals(refusalOf(noOverride), Some("prov/small"))
    assertEquals(refusalOf(toStandard), None)

    BrowserStateTool.call(JsonObject.empty, toSmall).map { res =>
      assert(res.isLeft)
      assert(res.left.toOption.get.message.contains(BrowserSmallLlmGate.Code))
    }
  }

  test("纯判据矩阵：未配置 / 空值不拦，相等才拦（禁第二份判据）") {
    assertEquals(BrowserSmallLlmGate.refusal(Some("prov/small"), None), None)
    assertEquals(BrowserSmallLlmGate.refusal(Some("prov/small"), Some("  ")), None)
    assertEquals(BrowserSmallLlmGate.refusal(None, Some("prov/small")), None)
    assertEquals(BrowserSmallLlmGate.refusal(Some("prov/big"), Some("prov/small")), None)
    assertEquals(BrowserSmallLlmGate.refusal(Some("prov/small"), Some("prov/small")), Some("prov/small"))
    assertEquals(BrowserSmallLlmGate.refusal(Some(" prov/small "), Some("prov/small")), Some("prov/small"))
  }

  test("判据域只覆盖九动词：computer-use 动词与其它工具不经过本门") {
    assert(BrowserPluginTools.All.values.forall(_.isInstanceOf[BrowserVerbTool]))
    (DesktopVerbNames.All ++ DesktopRecordVerbNames.All ++ DesktopWriteVerbNames.All).foreach { n =>
      val tool = ToolRegistry.TOOL_MAP(n)
      assert(!tool.isInstanceOf[BrowserVerbTool], s"$n must not be routed through the browser tier gate")
    }
    assert(!ToolRegistry.TOOL_MAP(AskUserQuestionTool.Name).isInstanceOf[BrowserVerbTool])
  }
end BrowserSmallLlmGateSpec
