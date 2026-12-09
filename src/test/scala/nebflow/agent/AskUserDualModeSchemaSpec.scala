package nebflow.agent

import io.circe.Json
import munit.FunSuite
import nebflow.actor.{AgentDef, RootAgentIdentity}
import nebflow.core.tools.{AskUserQuestionTool, ToolRegistry}
import nebflow.shared.{AttachContract, ToolDefinition}

/**
 * **非阻塞-only 零变体** 定义层验收（root 2026-10-02 令 #462 裁①/②；改写自
 * 「工具面按角色分化批」的定义层验收，**强度不降**）：
 *
 *  ① **核心断言（全身份）**：`AskUserQuestion` 的工具定义在**任何**身份下都
 *     **不含** `mode`（属性缺席），且与注册表基线**逐字节相同**（description +
 *     inputSchema）—— 历史的两份变体（基础 / root）已整体退场。
 *  ② **机制退场断言**：schema 变体面**不存在**了 —— `AgentCore.schemaVariantFor`
 *     的 AskUser 分支已删除，`ToolFaceVariantSchemaSpec` 的 AskUser 豁免同步收紧为
 *     `Set.empty`；`RootAgentIdentity` 判据单点仍在（pop / 提示词段仍消费它），但
 *     **不再**有 AskUser 消费点（`AskUserQuestionTool` 不再读 `ctx.isRootAgent`）。
 *  ③ **`mode` 参数拒绝面**：携带 `mode` 的调用在**工具层**得到显式可判读
 *     `ToolError`（不静默忽略、不按取值分叉）。
 *  ④ **无残留**：已退役符号（`modePropertySchema` / `rootVariant` / `parseMode` /
 *     `AskMode` 等）在工具源文件里**零出现**。
 *  ⑤ **附件参数在位**：`attachments` 在基线 schema 内（顶层、array/string、
 *     `maxItems` = 全仓单点常量）。
 *
 * 跑法：单测直调 `AgentCore.buildToolList`（protected ⇒ 经先例
 * `AllowedToolSetSpec` 的 `CoreProbe extends AgentCore` 暴露）。
 */
class AskUserDualModeSchemaSpec extends FunSuite:

  /** protected `buildToolList` 的探针（先例：`AllowedToolSetSpec.CoreProbe`）。 */
  private object CoreProbe extends AgentCore:

    def face(
      defn: AgentDef,
      depth: Int = 0,
      flowNodeSession: Boolean = false,
      tempSession: Boolean = false
    ): List[ToolDefinition] =
      buildToolList(defn, depth, flowNodeSession = flowNodeSession, tempSession = tempSession).getOrElse(Nil)

  private def defNamed(name: String, tools: List[String] = Nil): AgentDef =
    AgentDef(name = name, description = "", tools = tools)

  /** 注册表里的**基线定义**（= 所有身份现在看到的那一份）。 */
  private val baseline: ToolDefinition =
    ToolRegistry.ALL_TOOLS.find(_.name == AskUserQuestionTool.Name) match
      case Some(td) => td
      case None => fail(s"AskUserQuestion 不在注册表：${ToolRegistry.ALL_TOOLS.map(_.name)}")

  private def askOf(tds: List[ToolDefinition]): ToolDefinition =
    tds.find(_.name == AskUserQuestionTool.Name) match
      case Some(td) => td
      case None => fail(s"AskUserQuestion 不在该会话工具面内：${tds.map(_.name).sorted}")

  /** `properties.mode` 的**缺席判据**（① 的判红面）。 */
  private def modeOf(td: ToolDefinition): Option[Json] =
    td.inputSchema("properties").flatMap(_.asObject).flatMap(_.apply("mode"))

  // 身份横断面（含历史分化人格：root / 节点 / 退役名 / 按名冒充 root 的节点）
  //
  // P1-3 归因修正批（2026-10-03）：节点身份轴改用**现行执行 agent 名**
  // （`BuiltinAgents.ExecutorName`，builtin-merge 批合并 kernel+general 后的名）。
  // 旧断言用手搓 AgentDef("general")/("kernel")——两名都不在
  // `BuiltinAgents.Names` ⇒ 落 `legacyFixedTools` catch-all（BaseTools 六件，
  // 无 AskUserQuestion）⇒ 本 spec 的「工具面必含 AskUserQuestion」全部假红。
  // 生产路径也不再构造这样的 def（`EntityLoader.loadAgent` 对退役名回落内建
  // 执行器条目），故对齐名集即修根因，不是放宽断言。
  //
  // 过时测试修复（2026-11-15，随基线 c6329920e「Restrict AskUserQuestion to root
  // tool face」补齐漏改面）：执行 agent 面的提问件 = **AskHost**（correlated
  // request slice，问 root），AskUserQuestion（非阻塞问用户卡）**收归 root 面**——
  // 同提交已更新 AllowedToolSetSpec / AskUserDualModeRuntimeSpec，本 spec 的
  // 四身份成员矩阵漏改。定义纯度断言（mode 缺席 / 基线逐字节）保留在仍持卡
  // 的身份上，强度不降；executor 面新增「AUQ 缺席 + AskHost 在位」限根钉。
  private val executorName = nebflow.core.entity.BuiltinAgents.ExecutorName
  private val rootFace = CoreProbe.face(defNamed("Nebula"), depth = 0)
  private val executorNodeFace = CoreProbe.face(defNamed(executorName), depth = 1, flowNodeSession = true)
  private val executorPlainFace = CoreProbe.face(defNamed(executorName), depth = 1)
  private val nebulaNamedNodeFace = CoreProbe.face(defNamed("Nebula"), depth = 1, flowNodeSession = true)

  // 仍持 AskUserQuestion 的身份横断面（root 判据 = 名 ∧ depth，按名成员资格）
  private val askHoldingFaces = List(
    "Nebula-root" -> rootFace,
    "按名冒充 root 的 depth=1 节点(Nebula)" -> nebulaNamedNodeFace
  )

  // ============================================================
  // ① 核心断言：全身份 mode 缺席 + 与基线逐字节相同
  // ============================================================

  test("① 核心断言: 持卡身份的工具定义里 mode 全缺席 + 与基线定义逐字节相同") {
    for (name, face) <- askHoldingFaces
    do
      val td = askOf(face)
      assert(modeOf(td).isEmpty, s"$name 的 AskUserQuestion 定义里出现了 mode（裁② 未落地）：${modeOf(td)}")
      // 属性缺席而非「enum 收窄」——properties 整体仍存在且含 questions
      assert(
        td.inputSchema("properties").flatMap(_.asObject).exists(_.contains("questions")),
        s"$name: properties.questions 缺失 —— 基础 schema 结构被破坏"
      )
      assertEquals(td.description, baseline.description, s"$name 的 description 漂移")
      assertEquals(td.inputSchema, baseline.inputSchema, s"$name 的 inputSchema 漂移")
      assertEquals(td, baseline, s"$name 的 AskUserQuestion 定义不再是基线定义本身")
      assertEquals(td.description, AskUserQuestionTool.descriptionBase)
  }

  test("① 限根钉: 执行 agent 面 AskUserQuestion 缺席、AskHost 在位（c6329920e 2026-11-10）") {
    for (name, face) <- List(
        s"$executorName(depth=1, flowNodeSession)" -> executorNodeFace,
        s"$executorName(depth=1)" -> executorPlainFace
      )
    do
      val names = face.map(_.name)
      assert(
        !names.contains(AskUserQuestionTool.Name),
        s"$name 不得持 AskUserQuestion（限根裁定：问用户卡收归 root 面），实得：${names.sorted}"
      )
      assert(names.contains("AskHost"), s"$name 应持 AskHost（correlated request 提问件）: ${names.sorted}")
    end for
    // 限根的另一面：root 判据单点照旧（ Nebula ∧ depth=0 才是 root，fail-closed）
    assert(!RootAgentIdentity.isRootAgent(Some(defNamed(executorName)), 0), "执行名 depth=0 也不是 root")
  }

  test("① 附件参数: attachments 在基线 schema 内（顶层可选、array/string、maxItems=9）") {
    val props = baseline.inputSchema("properties").flatMap(_.asObject).getOrElse(fail("基线 schema 无 properties"))
    val att = props("attachments").getOrElse(fail(s"基线 schema 无 attachments：${props.keys.toList.sorted}"))
    assertEquals(att.hcursor.downField("type").as[String], Right("array"))
    assertEquals(att.hcursor.downField("maxItems").as[Int], Right(AttachContract.MaxAttachmentsPerMessage))
    assertEquals(att.hcursor.downField("items").downField("type").as[String], Right("string"))
    // 值域对齐：件数上限与全仓消息附件口径同一常量（禁第二份数值）
    assertEquals(AskUserQuestionTool.MaxAttachmentBytes, 100L * 1024 * 1024)
    // 顶层 = 与 `questions` 平级（不在 question item 内）
    assert(props.contains("questions"), "questions 应从顶层可见")
    // 散文里的数字钉常量（description 与 parameter description 双处）
    val attDesc = att.hcursor.downField("description").as[String].getOrElse("")
    assert(attDesc.contains(s"${AttachContract.MaxAttachmentsPerMessage} entries"), s"schema 描述未钉件数上限：$attDesc")
    assert(attDesc.contains("100 MB each"), s"schema 描述未钉单件上限：$attDesc")
    assert(
      AskUserQuestionTool.description.contains(s"at most ${AttachContract.MaxAttachmentsPerMessage} entries"),
      "工具 description 的 attachments 段未钉件数上限"
    )
  }

  test("① 无变体: 历史 root 变体符号不再存在（防「顺手写回」）") {
    val src = os.read(os.pwd / "src" / "main" / "scala" / "nebflow" / "core" / "tools" / "AskUserQuestionTool.scala")
    for retired <- List(
        "modePropertySchema",
        "schemaRoot",
        "baseHasModeProperty",
        "rootVariant",
        "descriptionRoot",
        "rootExtraDescription",
        "parseMode",
        "BadModeCode",
        "NonBlockingNotRootCode",
        "NoRootWindowCode",
        "AskMode",
        "restoreRegistryAfterAnswer",
        "rootWindowReachable",
        "isRootAgent"
      )
    do assert(!src.contains(retired), s"已退役符号 `$retired` 又出现在工具源文件里（变体面残留）")
    end for
  }

  // ============================================================
  // ② 按 Temp 会话身份分化描述（schema 零漂移）+ 判据单点仍在
  // ============================================================

  test("② Temp 阻塞描述分化: schemaVariantFor 仅对 Temp 替换阻塞 description，inputSchema 保持零漂移") {
    val src = os.read(os.pwd / "src" / "main" / "scala" / "nebflow" / "agent" / "AgentCore.scala")
    val iVariant = src.indexOf("def schemaVariantFor(")
    assert(iVariant > 0, "schemaVariantFor 定义未找到")
    val body = src.substring(iVariant, math.min(src.length, iVariant + 1200))
    assert(body.contains("AskUserQuestionTool.Name"), "schemaVariantFor 未按 Temp 身份分化 AskUserQuestion 描述")
    assert(body.contains("identity.isTempSession"), "AskUserQuestion 描述分化必须门控在 identity.isTempSession")
    assert(!body.contains("roleVariant"), "schemaVariantFor 仍特判按角色分叉（申报工具退役批未落地）")
    assert(body.contains("MailTool.addressFaceVariant"), "Mail 变体面被误删")

    val tempTd = askOf(CoreProbe.face(defNamed("temp"), depth = 0, tempSession = true))
    val botTd = askOf(CoreProbe.face(defNamed("custom-bot"), depth = 0, tempSession = false))
    assertEquals(tempTd.description, AskUserQuestionTool.blockingDescription)
    assert(tempTd.description.contains("Blocking:"), tempTd.description)
    assert(!tempTd.description.contains("Non-blocking:"), tempTd.description)
    assertEquals(tempTd.inputSchema, baseline.inputSchema)
    assertEquals(botTd.description, AskUserQuestionTool.description)
    assert(botTd.description.contains("Non-blocking:"), botTd.description)
    assertEquals(botTd.inputSchema, baseline.inputSchema)
  }

  test("② 判据单点: 四个身份组合的真值表（含 depth 分量与 fail-closed）") {
    val nebula = Some(defNamed("Nebula"))
    // P1-3 归因修正（2026-10-03）：节点身份轴改用现行执行 agent 名（见上）。
    val executor = Some(defNamed(executorName))
    assertEquals(RootAgentIdentity.isRootAgent(nebula, 0), true, "Nebula+depth=0 必须是 root")
    assertEquals(RootAgentIdentity.isRootAgent(nebula, 1), false, "Nebula+depth=1（节点会话）不是 root")
    assertEquals(RootAgentIdentity.isRootAgent(executor, 0), false, "非 Nebula 的 depth=0 根会话不是 root（T1=(a)）")
    assertEquals(RootAgentIdentity.isRootAgent(None, 0), false, "agentDef=None fail-closed")
    // ToolContext 派生 def 委托同一真值（运行期求值面；AskUserQuestionTool 已不再消费它）
    val ctxRoot = nebflow.core.tools.ToolContext(projectRoot = "", agentDef = nebula, depth = 0)
    val ctxNode = nebflow.core.tools.ToolContext(projectRoot = "", agentDef = nebula, depth = 1)
    val ctxNoDef = nebflow.core.tools.ToolContext(projectRoot = "", agentDef = None, depth = 0)
    assert(ctxRoot.isRootAgent, "ToolContext.isRootAgent 未委托单点（root 侧）")
    assert(!ctxNode.isRootAgent, "ToolContext.isRootAgent 未委托单点（depth 分量丢失）")
    assert(!ctxNoDef.isRootAgent, "ToolContext.isRootAgent 未 fail-closed")
  }

  test("变异②钉子: NodeDef.agent=\"Nebula\" 的 depth=1 节点会话拿【基础】变体") {
    val face = CoreProbe.face(defNamed("Nebula"), depth = 1, flowNodeSession = true)
    val td = askOf(face) // 成员资格按名判 ⇒ 该形态照样持卡
    assert(modeOf(td).isEmpty, "depth=1 的 Nebula 节点会话拿到了 root 变体 —— 谓词丢了 depth 分量（静默放行）")
    assertEquals(td, baseline)
  }

  test("无变体: 按名冒充 root 的 depth=1 节点与未登记形态一律落**同一份**定义（无变体可分）") {
    // 历史分化面（按名判 vs 按「名 ∧ depth」判）在本批已无对象：四个身份全部拿到
    // 注册表基线定义 ⇒ 任何「按名放行」的实现方式都不可能造成差异。
    assert(modeOf(askOf(nebulaNamedNodeFace)).isEmpty)
    assertEquals(askOf(nebulaNamedNodeFace), baseline)
    val unknown = CoreProbe.face(defNamed("some-future-agent", tools = List(AskUserQuestionTool.Name)), depth = 0)
    assert(modeOf(askOf(unknown)).isEmpty)
    assertEquals(askOf(unknown), baseline)
    assert(!RootAgentIdentity.isRootAgent(None, 0), "agentDef=None 时判据必须 fail-closed")
  }

  test("成员资格零改动: 四例的工具面组成与基线一致（无插删元素；提问件按 c6329920e 分面）") {
    val baselineNames = ToolRegistry.ALL_TOOLS.map(_.name)
    for (name, face) <- List(
        "Nebula" -> rootFace,
        s"$executorName node" -> executorNodeFace,
        s"$executorName plain" -> executorPlainFace,
        "Nebula-named node" -> nebulaNamedNodeFace
      )
    do
      val names = face.map(_.name)
      // 顺序：扁平化自 ALL_TOOLS ⇒ 必然是注册表序的子序列（逐位不变）
      assertEquals(names, baselineNames.filter(names.contains), s"$name 的工具序不再是注册表序的子序列")
      assertEquals(names.distinct.size, names.size, s"$name 的工具面出现重复元素")
      // 成员资格按 2026-11-10 限根裁定分面：root/按名节点持问用户卡；
      // 执行面持 AskHost（correlated request 件）
      val expectAsk =
        if name == s"$executorName node" || name == s"$executorName plain" then "AskHost"
        else AskUserQuestionTool.Name
      assert(names.contains(expectAsk), s"$name 丢了 $expectAsk 成员资格")
    end for
  }

  test("禁第二份表达式: 谓词字面量只许出现在单点文件内 + 消费点均为委托") {
    val root = os.pwd
    val mainSrc = root / "src" / "main" / "scala"
    assert(os.exists(mainSrc), s"源码根不存在：$mainSrc（本 spec 必须在仓根运行）")

    val files = os.walk(mainSrc).filter(p => p.ext == "scala").toList
    // 只扫**可执行代码**：注释里引用判据表达式（例如「这里不得重写 ...」）不算第二份实现。
    def stripComments(src: String): String =
      val noBlock = """(?s)/\*.*?\*/""".r.replaceAllIn(src, " ")
      noBlock.linesIterator
        .map { l =>
          val i = l.indexOf("//")
          if i < 0 then l else l.take(i)
        }
        .mkString("\n")
    // `...name == RootAgentIdentity.Name...)` 紧跟 `&&` 再跟 `depth == 0`（同一表达式）——
    // 这是判据本体；SandboxPolicy 的 `depth == 0 && agentName == RootAgentIdentity.Name`
    // 是另一种语义（含 sandboxEnabled 分量，规格 §3.1 明确不合并），不命中。
    val predicate = """(?s)name\s*==\s*RootAgentIdentity\.Name\s*\)?\s*&&\s*[^\n]{0,40}depth\s*==\s*0""".r
    val holders = files
      .filter(f => predicate.findFirstIn(stripComments(os.read(f))).isDefined)
      .map(_.last)
      .sorted
    assertEquals(
      holders,
      List("RootAgentIdentity.scala"),
      "谓词 `name == RootAgentIdentity.Name && depth == 0` 出现了第二份实现（一处实现、消费点委托）"
    )

    val byName = files.map(f => f.last -> os.read(f)).toMap
    val delegating = List(
      "AgentCore.scala" -> "isRootAgent(Some(agentDef), depth)", // 定义期：变体选择身份
      "types.scala" -> "RootAgentIdentity.isRootAgent(agentDef, depth)", // 运行期求值面
      "PopTool.scala" -> "RootAgentIdentity.isRootAgent(ctx.agentDef, ctx.depth)" // Pop 身份闸
    )
    for (file, needle) <- delegating do
      assert(
        byName.getOrElse(file, "").contains(needle),
        s"$file 未委托判据单点（缺 '$needle'）—— 第二个谓词实现或消费点掉线"
      )
    // 🔴 本批：AskUserQuestionTool 不再是消费点（`ctx.isRootAgent` 已随分叉面退场）
    assert(
      !byName.getOrElse("AskUserQuestionTool.scala", "").contains("ctx.isRootAgent"),
      "AskUserQuestionTool 仍在消费 root 判据（分叉面残留）"
    )
  }

  test("无等待态: AgentProcessing 的 AskUser 分支不再有 parksTurn 门控（源码级 pin）") {
    // re-pin（2026-09-25 processing 域迁移）：AskUser 分支随 processing 行为自
    // AgentActor 迁至 AgentProcessing.scala；本批（root 2026-10-02 令 #462 裁①）
    // 再把门控判据由 `AskMode.parksTurn(askMode)` 换成命令面客观事实 `awaitsAnswer`。
    val src = os.read(os.pwd / "src" / "main" / "scala" / "nebflow" / "agent" / "AgentProcessing.scala")
    val iBranch =
      src.indexOf("case AgentCommand.AskUser(requestId, items, replyToOpt, askAttachments, awaitsAnswer) =>")
    assert(iBranch > 0, "AgentProcessing 的 AskUser 分支未承接 attachments/awaitsAnswer（本批未接线）")
    // `parksTurn` 只许作为**注释里的历史叙述**出现（本批起无该调用）——扫可执行码面。
    val codeOnly = """(?s)/\*.*?\*/""".r
      .replaceAllIn(src, " ")
      .linesIterator
      .map { l =>
        val i = l.indexOf("//"); if i < 0 then l else l.take(i)
      }
      .mkString("\n")
    assert(!codeOnly.contains("parksTurn"), "AgentProcessing 仍在调用 parksTurn（等待态门控未退场）")
    val iCond = src.indexOf("if awaitsAnswer then", iBranch)
    val iTouch = src.indexOf("touchRegistryActivity(resources, state.sessionId, AgentStatus.WaitingForUser)", iBranch)
    val iPause = src.indexOf("DelegateBudget.pause(srcSession)", iBranch)
    val iRequest = src.indexOf("(hub ! InteractionHubCommand.Request(", iBranch)
    assert(iCond > iBranch, "等待态标记未被 `awaitsAnswer` 门控")
    assert(iTouch > iCond, "WaitingForUser 标注不在 `awaitsAnswer` 条件内")
    assert(iPause > iTouch, "DelegateBudget.pause 不在 `awaitsAnswer` 条件内")
    assert(iRequest > iPause, "hub 派发位置异常（应在标记之后）")
    // 反向：条件分支必须带 else IO.unit（否则非阻塞路径仍然执行标记）
    assert(
      src.substring(iCond, iRequest).contains("else IO.unit"),
      "`awaitsAnswer` 条件缺 else 分支 —— 非阻塞路径仍会落到标记"
    )
    // 非阻塞工具侧（askUserNonBlocking）绝不设 awaitsAnswer=true；
    // 阻塞侧仅限 Temp 会话（askUserBlocking）与 ProjectTool.pathPanel，且均配对 answerLanded(ctx)。
    val toolSrc =
      os.read(os.pwd / "src" / "main" / "scala" / "nebflow" / "core" / "tools" / "AskUserQuestionTool.scala")
    val iNb = toolSrc.indexOf("private def askUserNonBlocking(")
    val iBk = toolSrc.indexOf("private def askUserBlocking(")
    assert(iNb > 0 && iBk > iNb, "askUserNonBlocking / askUserBlocking 定义顺序异常")
    val nbBody = toolSrc.substring(iNb, iBk)
    assert(
      !nbBody.contains("awaitsAnswer = true"),
      "非阻塞工具侧（Bot / Nebula）出现了 awaitsAnswer=true（造出永不解除的等待）"
    )
    val bkBody = toolSrc.substring(iBk, math.min(toolSrc.length, iBk + 600))
    assert(bkBody.contains("awaitsAnswer = true"), "Temp 阻塞侧未标注 awaitsAnswer = true")
    assert(bkBody.contains("answerLanded(ctx)"), "Temp 阻塞侧未配对调用 answerLanded(ctx)")
    val panelSrc = os.read(os.pwd / "src" / "main" / "scala" / "nebflow" / "core" / "tools" / "ProjectTool.scala")
    assert(panelSrc.contains("awaitsAnswer = true"), "ProjectTool.pathPanel 的等待面未被标注（会永不解除等待）")
  }

end AskUserDualModeSchemaSpec
