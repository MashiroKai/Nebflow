package nebflow.prompts

import munit.FunSuite
import nebflow.core.entity.BuiltinAgents

/**
 * 马斯克五步法提示词防退化单测（任务 #3272）：
 *
 *  1. Root / Nebula（Spider）：强化 Step 1 质疑需求 + 收集信息
 *     （`stand-profile` / `stand-recall` 查证、不盲从模糊假设、复述对齐边界）。
 *  2. 执行面（Flow Node & Delegate）：共享单源 `PromptCatalog.Shared.ExecutionFiveStepDiscipline`，
 *     强化 Step 2 删除为第一原则（"Don't optimize things that should not exist."、git 兜底不怕删、
 *     tmp/`.nebflow/` 及时清理），其次 Step 3 简化、Step 4 加速循环、Step 5 自动化（先删后自动化）。
 *  3. 分发面（project-dispatcher）：删除冗余步骤与不必要拓扑，简化加速并先删后自动化。
 *  4. 侦察面（subagent）：删除噪声、标记死代码与冗余步骤。
 */
class MuskFiveStepPromptSpec extends FunSuite:

  private def promptOf(name: String): String =
    BuiltinAgents
      .entry(name)
      .map(_.systemPrompt)
      .getOrElse(fail(s"BuiltinAgents missing '$name'"))

  test("Nebula (Root) enforces Step 1 Question every requirement and Gather facts"):
    val text = promptOf("Nebula")
    assert(text.contains("First-principles intake (Step 1: Question & Gather)"))
    assert(text.contains("Question every requirement"))
    assert(text.contains("don't optimize what should not exist"))
    assert(text.contains("tools/stand-profile"))
    assert(text.contains("tools/stand-recall --readonly"))
    assert(text.contains("Paraphrase & align boundaries"))
    assert(text.contains("AskUserQuestion"))

  test("Flow Node and Delegate share ExecutionFiveStepDiscipline with Delete first and Automate last"):
    val nodeText = promptOf(BuiltinAgents.ExecutorName)
    val delegateText = BuiltinAgents
      .delegateEntry(BuiltinAgents.ExecutorName)
      .map(_.systemPrompt)
      .getOrElse(fail("BuiltinAgents missing delegateEntry for nebflow"))

    for (face, text) <- Seq("node" -> nodeText, "delegate" -> delegateText) do
      assert(text.contains("## Five-step engineering discipline"), s"$face missing heading")
      assert(text.contains("Step 2 — Delete first (primary rule)"), s"$face missing Step 2 primary rule")
      assert(text.contains("Don't optimize things that should not exist."), s"$face missing Musk delete motto")
      assert(text.contains("git is your safety net"), s"$face missing git safety net")
      assert(text.contains("tmp/`.nebflow/`"), s"$face missing tmp cleanup rule")
      assert(text.contains("Step 3 — Simplify & optimize"), s"$face missing Step 3")
      assert(text.contains("Step 4 — Accelerate cycle time"), s"$face missing Step 4")
      assert(text.contains("Step 5 — Automate (only after Steps 2–4)"), s"$face missing Step 5")
      assert(
        text.contains("Never automate a step you haven't tried to delete first."),
        s"$face missing automate-after-delete guard"
      )

    assert(nodeText != delegateText, "node and delegate prompts must remain distinct")

  test("Flow Node and Delegate share DocFiguresDiscipline (inline figures with relative paths)"):
    val nodeText = promptOf(BuiltinAgents.ExecutorName)
    val delegateText = BuiltinAgents
      .delegateEntry(BuiltinAgents.ExecutorName)
      .map(_.systemPrompt)
      .getOrElse(fail("BuiltinAgents missing delegateEntry for nebflow"))

    for (face, text) <- Seq("node" -> nodeText, "delegate" -> delegateText) do
      assert(text.contains("Document figures (iron rule):"), s"$face missing DocFiguresDiscipline")
      assert(text.contains("RELATIVE paths ONLY"), s"$face missing relative path rule")
      assert(text.contains("Never use absolute paths"), s"$face missing absolute path ban")

  test("project-dispatcher enforces Step 2 delete unnecessary steps and automate after deletion"):
    val text = promptOf("project-dispatcher")
    assert(text.contains("## Five-step dispatch discipline"))
    assert(text.contains("Delete unnecessary steps first (Step 2)"))
    assert(text.contains("Don't optimize things that should not exist."))
    assert(text.contains("Simplify & accelerate (Steps 3–4)"))
    assert(text.contains("Automate after deletion (Step 5)"))

  test("subagent enforces Step 2 delete noise during recon"):
    val text = promptOf("subagent")
    assert(text.contains("Delete noise (Step 2)"))
    assert(text.contains("flag dead code, redundant steps, or unverified assumptions"))

end MuskFiveStepPromptSpec
