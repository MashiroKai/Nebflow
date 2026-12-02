package nebflow.core

import io.circe.{Json, JsonObject}
import munit.FunSuite
import nebflow.actor.AgentCommand
import nebflow.shared.{ContentBlock, Message, MessageRole, PathUtil}

/**
 * recovery-rollback 批验收 spec：[[ResumeHandoff]] 的正常边界回退、旁证落盘与有界重试判据。
 */
class ResumeHandoffSpec extends FunSuite:

  private val LegacyRestartNotice =
    "[system] The engine process restarted while your task was in flight. Your work so far (1 transcript " +
      "messages) is loaded below — continue the task from where you left off."

  private def userText(s: String): Message =
    Message(MessageRole.User, Left(s))

  private def assistantText(s: String): Message =
    Message(MessageRole.Assistant, Left(s))

  private def assistantToolUse(calls: (String, String)*): Message =
    Message(
      MessageRole.Assistant,
      Right(calls.toList.map { case (id, name) => ContentBlock.ToolUse(id, name, JsonObject.empty) })
    )

  private def userToolResults(results: (String, String)*): Message =
    Message(
      MessageRole.User,
      Right(results.toList.map { case (id, out) => ContentBlock.ToolResult(id, out, Some(false)) })
    )

  // ══════════════════════════════════════════════════════════════════════════
  // A. 正常边界回退（悬空调用 / 截断 JSON / 部分完成 / 连续两轮残缺 / 纯文本完整尾部）
  // ══════════════════════════════════════════════════════════════════════════

  test("A1 悬空工具调用：回退去掉悬空 assistant(tool_use)，停在上一正常边界，不生成 [tool-call interrupted]") {
    val transcript = List(
      userText("refactor the parser"),
      assistantToolUse("t1" -> "Edit", "t2" -> "Bash")
    )
    val p = ResumeHandoff.plan(transcript, ResumeHandoff.Cause.EngineRestart, legacyText = LegacyRestartNotice)

    assert(!p.atToolBoundary, "must roll back instead of synthesizing tool_result")
    assertEquals(p.droppedCount, 1)
    assertEquals(p.rollbackReason, Some("dangling-tool-call"))
    assertEquals(p.transcript, transcript.take(1))
    assert(p.continueFromBoundary, "ends at User boundary and continues directly")
    assertEquals(p.injectText, "", "must not inject crash/restart notice at User boundary")
    assert(
      !p.injectBlocks.toList.flatten.exists {
        case ContentBlock.ToolResult(_, c, _) => c.contains(ResumeHandoff.InterruptedToken)
        case _                                => false
      },
      "must never synthesize [tool-call interrupted]"
    )
    assert(ResumeHandoff.dispatchCommand(p).isInstanceOf[AgentCommand.ResumeFromBoundary])
  }

  test("A2 已完成工具回合原样保留，只去掉尾部悬空的一轮"):
    val transcript = List(
      userText("go"),
      assistantToolUse("done-1" -> "Read"),
      userToolResults("done-1" -> "file contents"),
      assistantToolUse("hanging-1" -> "Bash")
    )
    val p = ResumeHandoff.plan(transcript, ResumeHandoff.Cause.Crash, legacyText = "legacy")
    assertEquals(p.droppedCount, 1)
    assertEquals(p.rollbackReason, Some("dangling-tool-call"))
    assertEquals(p.transcript, transcript.take(3), "completed round stays untouched")
    assert(p.continueFromBoundary)
    assertEquals(p.injectText, "")

  test("A3 截断的工具调用 JSON：整轮去掉，停在最近正常边界"):
    val truncatedCall = Message(
      MessageRole.Assistant,
      Right(
        List(
          ContentBlock.ToolUse(
            "t-trunc",
            "Write",
            JsonObject("__truncated" -> Json.fromBoolean(true))
          )
        )
      )
    )
    val transcript = List(
      userText("step 1"),
      assistantToolUse("ok-1" -> "Read"),
      userToolResults("ok-1" -> "ok"),
      truncatedCall
    )
    val rb = ResumeHandoff.rollbackToNormalBoundary(transcript)
    assertEquals(rb.kept, transcript.take(3))
    assertEquals(rb.dropped, List(truncatedCall))
    assertEquals(rb.reason, "truncated-tool-json")

  test("A4 工具批部分完成：把未完整配对的那一轮整批去掉，回退到上一正常边界"):
    val transcript = List(
      userText("run batch"),
      assistantToolUse("done-1" -> "Read"),
      userToolResults("done-1" -> "ok"),
      assistantToolUse("b1" -> "Edit", "b2" -> "Bash"),
      userToolResults("b1" -> "partial only")
    )
    val rb = ResumeHandoff.rollbackToNormalBoundary(transcript)
    assertEquals(rb.kept, transcript.take(3))
    assertEquals(rb.dropped.size, 2)
    assertEquals(rb.reason, "partial-tool-batch")

  test("A5 纯文本完整尾部：零改动、零回退"):
    val clean: List[Message] = List(
      userText("go"),
      assistantToolUse("x1" -> "Read"),
      userToolResults("x1" -> "ok"),
      assistantText("done")
    )
    val rb = ResumeHandoff.rollbackToNormalBoundary(clean)
    assertEquals(rb.kept, clean)
    assertEquals(rb.dropped, Nil)
    assertEquals(rb.reason, "clean")

    val p = ResumeHandoff.plan(clean, ResumeHandoff.Cause.Continuation, legacyText = "n")
    assertEquals(p.transcript, clean)
    assertEquals(p.droppedCount, 0)

  test("A6 连续两轮残缺（残缺工具调用 + 空助手消息）：全部剥掉，停在最近正常边界"):
    val transcript = List(
      userText("go"),
      assistantToolUse("ok-1" -> "Read"),
      userToolResults("ok-1" -> "ok"),
      assistantToolUse("bad-1" -> "Bash"),
      assistantText("   ")
    )
    val rb = ResumeHandoff.rollbackToNormalBoundary(transcript)
    assertEquals(rb.kept, transcript.take(3))
    assertEquals(rb.dropped.size, 2)
    assertEquals(rb.reason, "dangling-tool-call")

  // ══════════════════════════════════════════════════════════════════════════
  // B. 带新指令与普通中断
  // ══════════════════════════════════════════════════════════════════════════

  test("B1 带新指令时先回退到正常边界再把新指令作为 UserInput 注入"):
    val transcript = List(userText("go"), assistantToolUse("t7" -> "Bash"))
    val p = ResumeHandoff.plan(
      transcript,
      ResumeHandoff.Cause.Continuation,
      instruction = "also update the changelog",
      legacyText = "[system] legacy"
    )
    assertEquals(p.transcript, List(userText("go")))
    assertEquals(p.droppedCount, 1)
    assertEquals(p.injectText, "also update the changelog")
    val cmd = ResumeHandoff.dispatchCommand(p)
    assert(cmd.isInstanceOf[AgentCommand.UserInput])
    assertEquals(cmd.asInstanceOf[AgentCommand.UserInput].text, "also update the changelog")

  test("B2 普通中断（末条是 assistant 文本）：无回退，回落既有文案"):
    val transcript = List(userText("do the thing"), assistantText("I was halfway through…"))
    val p = ResumeHandoff.plan(transcript, ResumeHandoff.Cause.EngineRestart, legacyText = LegacyRestartNotice)
    assertEquals(p.droppedCount, 0)
    assertEquals(p.injectBlocks, None)
    assertEquals(p.injectText, LegacyRestartNotice)
    assertEquals(p.transcript, transcript)

  test("B3 空历史：同样零回退"):
    val p = ResumeHandoff.plan(Nil, ResumeHandoff.Cause.EngineRestart, legacyText = "original prompt")
    assertEquals(p.droppedCount, 0)
    assertEquals(p.injectBlocks, None)
    assertEquals(p.injectText, "original prompt")
    assertEquals(p.transcript, Nil)

  // ══════════════════════════════════════════════════════════════════════════
  // C. 旁证落盘与有界重试（默认上限 3 次，第 4 次冻结）
  // ══════════════════════════════════════════════════════════════════════════

  test("C1 旁证落盘记录条数/原因/摘要，同一边界连续回退超过上限 3 次后触发 limitExceeded，边界前进后重置"):
    val tmp = os.temp.dir()
    val prevRoot = PathUtil.dataRoot
    PathUtil.setDataRoot(tmp)
    try
      val sid = "spec-rollback-bounded"
      val bad1 = List(userText("go"), assistantToolUse("d1" -> "Bash"))
      val rb1 = ResumeHandoff.rollbackToNormalBoundary(bad1)

      val o1 = ResumeHandoff.recordRollbackEvidence(sid, rb1, ResumeHandoff.Cause.Crash).unsafeRunSync()
      val o2 = ResumeHandoff.recordRollbackEvidence(sid, rb1, ResumeHandoff.Cause.Crash).unsafeRunSync()
      val o3 = ResumeHandoff.recordRollbackEvidence(sid, rb1, ResumeHandoff.Cause.Crash).unsafeRunSync()
      val o4 = ResumeHandoff.recordRollbackEvidence(sid, rb1, ResumeHandoff.Cause.Crash).unsafeRunSync()

      assert(o1.recorded && o1.evidencePath.exists(os.exists))
      assertEquals((o1.attempt, o1.limitExceeded), (1, false))
      assertEquals((o2.attempt, o2.limitExceeded), (2, false))
      assertEquals((o3.attempt, o3.limitExceeded), (3, false))
      assertEquals((o4.attempt, o4.limitExceeded), (4, true))

      val jsonText = os.read(o4.evidencePath.get)
      assert(jsonText.contains("dangling-tool-call"), s"evidence must contain reason: $jsonText")
      assert(jsonText.contains("tool_use(Bash:d1)"), s"evidence must contain summary: $jsonText")
      assert(jsonText.contains("\"droppedCount\" : 1"), s"evidence must contain droppedCount: $jsonText")

      // 边界推进（新的一轮正常完成）后再遇到异常，计数从 1 重新开始
      val clean = List(userText("go"), assistantToolUse("d1" -> "Bash"), userToolResults("d1" -> "ok"))
      val rbClean = ResumeHandoff.rollbackToNormalBoundary(clean)
      val oClean = ResumeHandoff.recordRollbackEvidence(sid, rbClean, ResumeHandoff.Cause.Crash).unsafeRunSync()
      assertEquals(oClean.attempt, 0)
      assert(!oClean.limitExceeded)

      val badNext = clean :+ assistantToolUse("d2" -> "Edit")
      val rbNext = ResumeHandoff.rollbackToNormalBoundary(badNext)
      val oNext = ResumeHandoff.recordRollbackEvidence(sid, rbNext, ResumeHandoff.Cause.Crash).unsafeRunSync()
      assertEquals((oNext.attempt, oNext.limitExceeded), (1, false))
    finally
      PathUtil.setDataRoot(prevRoot)
      os.remove.all(tmp)

  private implicit val runtime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
end ResumeHandoffSpec
