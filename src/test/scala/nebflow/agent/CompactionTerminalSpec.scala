package nebflow.agent

import munit.FunSuite
import nebflow.core.compact.{CompactConfig, CompactService, FullCompact}
import nebflow.shared.{Message, MessageRole}

/**
 * 压缩失败终局的单点事实源（P0-1/P0-2/P2，2026-12-12 作者令）纯判据 spec。
 *
 * 本轮事故的失效链逐环在此钉死：
 *   1. 生产者写「失败终稿」⇒ 必须带机读锚 + `compact_failed` 原因码（P0-2 第一环）；
 *   2. 监督者判据只认**本轮终稿**（turnFinal 在场即只看它，绝不向前回扫）——
 *      上一轮的失败文案不得替本轮收据；
 *   3. 失败结算载荷/lastError 必含原因码（监督面/stuck 面唯一信号源）；
 *   4. P2 监督告警模式『压缩失败却标 completed』的正负控；
 *   5. P0-1 降级摘要：无模型可用时的机械兜底，尾部保真 + 解析可用 + 有界。
 */
class CompactionTerminalSpec extends FunSuite:

  private val thinkingOnlyErr =
    "Compact phase returned no text (thinking-only response) — the summary must be written as text, not reasoning"

  // ── 1. 失败终稿文本与判据 ─────────────────────────────────────────────

  test("failureText carries the machine-readable marker and the compact_failed reason code") {
    val text = CompactionTerminal.failureText(thinkingOnlyErr)
    assert(text.startsWith(CompactionTerminal.Marker), text)
    assert(text.contains(CompactionTerminal.ReasonCode), text)
    assert(text.contains("Context compaction failed"), text)
    assert(CompactionTerminal.isFailureText(text))
  }

  test("failureText tolerates an empty/blank error detail without losing the reason code") {
    for err <- List("", "   ") do
      val text = CompactionTerminal.failureText(err)
      assert(CompactionTerminal.isFailureText(text), s"err=[$err] text=$text")
      assert(text.contains(CompactionTerminal.ReasonCode), text)
  }

  test("failureText tolerates a null error detail") {
    val text = CompactionTerminal.failureText(null)
    assert(CompactionTerminal.isFailureText(text), text)
    assert(text.contains(CompactionTerminal.ReasonCode), text)
  }

  test("isFailureText: only the marker-headed text counts (leading blanks tolerated, prose does not)") {
    assert(CompactionTerminal.isFailureText("   " + CompactionTerminal.Marker + " Context compaction failed: x"))
    assert(!CompactionTerminal.isFailureText(""))
    assert(!CompactionTerminal.isFailureText("plain final answer"))
    assert(
      !CompactionTerminal.isFailureText("Context compaction failed: something happened"),
      "the old unmarked wording is NOT a compaction-failure terminal (no silent reclassification of history)"
    )
  }

  // ── 2. 监督者判据（本轮终稿权威，绝不回扫）──────────────────────────────

  test("failureReason: a compact-failure turnFinal is detected") {
    val msgs = List(
      Message(MessageRole.User, Left("keep shooting v4")),
      Message(MessageRole.Assistant, Left(CompactionTerminal.failureText(thinkingOnlyErr)))
    )
    assertEquals(
      CompactionTerminal.failureReason(msgs, Some(msgs.last)).map(_.trim),
      Some(CompactionTerminal.failureText(thinkingOnlyErr).trim)
    )
  }

  test("failureReason: a substantive turnFinal wins over an older failure in the payload tail") {
    val msgs = List(
      Message(MessageRole.User, Left("keep shooting v4")),
      Message(MessageRole.Assistant, Left(CompactionTerminal.failureText(thinkingOnlyErr))),
      Message(MessageRole.User, Left("retry the shots")),
      Message(MessageRole.Assistant, Left("v4 rendered: 7/7 shots"))
    )
    assertEquals(
      CompactionTerminal.failureReason(msgs, Some(msgs.last)),
      None,
      "the current turn's own final is authoritative — no backward scan for an older failure"
    )
  }

  test("failureReason: legacy payload without turnFinal reads only the tail Assistant (never a User boundary)") {
    val failure = Message(MessageRole.Assistant, Left(CompactionTerminal.failureText(thinkingOnlyErr)))
    assert(CompactionTerminal.failureReason(List(failure), None).isDefined)
    assert(
      CompactionTerminal
        .failureReason(List(failure, Message(MessageRole.User, Left("next instruction"))), None)
        .isEmpty,
      "a trailing User means this turn produced no assistant output yet — not a compaction terminal"
    )
    assert(CompactionTerminal.failureReason(Nil, None).isEmpty)
  }

  // ── 3. 失败结算载荷（lastError 唯一信号源）──────────────────────────────

  test("settlementPayload names the reason code and the description (lastError must not be blank)") {
    val payload = CompactionTerminal.settlementPayload("v4 演示拍摄", thinkingOnlyErr)
    assert(payload.contains(CompactionTerminal.ReasonCode), payload)
    assert(payload.contains("v4 演示拍摄"), payload)
    assert(payload.trim.nonEmpty)
    val noDesc = CompactionTerminal.settlementPayload("   ", thinkingOnlyErr)
    assert(noDesc.contains(CompactionTerminal.ReasonCode), noDesc)
  }

  test("settlementPayload re-heads an unmarked reason with the marker (single readable form)") {
    val payload = CompactionTerminal.settlementPayload("d", "Compact model unexpectedly called tools")
    assert(payload.contains(CompactionTerminal.Marker), payload)
    assert(payload.contains(CompactionTerminal.ReasonCode), payload)
  }

  test("failureMetadata carries failureType=compact_failed and retryable=true") {
    val meta = CompactionTerminal.failureMetadata
    assertEquals(meta("failureType").flatMap(_.asString), Some(CompactionTerminal.ReasonCode))
    assertEquals(meta("retryable").flatMap(_.asBoolean), Some(true))
  }

  // ── 4. P2 监督告警模式：『压缩失败却标 completed』──────────────────────

  test("P2 alarm: completed + payload naming compact_failed is an alarm") {
    val alarm = CompactionTerminal.falseCompleteAlarm(
      "completed",
      s""""v4 拍摄": ${CompactionTerminal.ReasonCode} — no usable result""",
      None
    )
    assert(alarm.exists(_.contains(CompactionTerminal.FalseCompletePattern)), alarm)
  }

  test("P2 alarm: completed with a non-empty lastError is an alarm (contradictory row)") {
    val alarm = CompactionTerminal.falseCompleteAlarm("completed", "\"d\": fine", Some("compact_failed: boom"))
    assert(alarm.isDefined, "a completed row must not carry failure residue")
  }

  test("P2 alarm: clean completed and honest failed rows are NOT alarms (zero noise)") {
    assertEquals(CompactionTerminal.falseCompleteAlarm("completed", "\"d\": did the work", None), None)
    assertEquals(
      CompactionTerminal.falseCompleteAlarm("failed", s"${CompactionTerminal.ReasonCode}: boom", Some("boom")),
      None
    )
    assertEquals(CompactionTerminal.falseCompleteAlarm("cancelled", "", None), None)
  }

  // ── 5. P0-1 降级摘要（机械兜底）────────────────────────────────────────

  private val incidentTranscript: List[Message] = List(
    Message(MessageRole.User, Left("先建 demo 项目")),
    Message(MessageRole.Assistant, Left("created D:/XHSDemoProject")),
    Message(MessageRole.User, Left("按 v4 脚本拍摄 7 个镜头")),
    Message(MessageRole.Assistant, Left("shot v02-projects.png saved")),
    CompactService.buildCompactReminder(depth = 0, isLead = false, sessionId = Some("s1"))
  )

  test("degradedSummary keeps the LAST user instruction verbatim (tail fidelity) and is parseable") {
    val text = FullCompact.degradedSummary(incidentTranscript)
    assert(text.contains("DEGRADED SUMMARY"), text)
    assert(text.contains("<summary>") && text.trim.endsWith("</summary>"), text)
    assert(text.contains("按 v4 脚本拍摄 7 个镜头"), "the active task (last user message) must ride verbatim")
    assert(
      FullCompact.parseResponseDetailed(text, incidentTranscript).isRight,
      "a degraded summary must parse through the normal full-mode compaction parser"
    )
  }

  test("degradedSummary drops the trailing compact reminder (instruction, not conversation)") {
    val text = FullCompact.degradedSummary(incidentTranscript)
    assert(
      !text.contains("Context compaction required — the conversation has grown too large"),
      "the compact reminder must not be summarized as if it were content"
    )
  }

  test("degradedSummary is bounded by the budget (degrade must never re-create the overflow)") {
    val long = List(
      Message(MessageRole.User, Left("x" * 5_000)),
      Message(MessageRole.Assistant, Left("y" * 5_000)),
      Message(MessageRole.User, Left("z" * 5_000))
    )
    val text = FullCompact.degradedSummary(long, budgetChars = 2_000)
    assert(text.length <= 2_200, s"length=${text.length}")
    assert(text.contains("truncated"), text.take(500))
  }

  test("degradedSummary on an empty transcript still yields a parseable summary") {
    val text = FullCompact.degradedSummary(Nil)
    assert(text.contains("DEGRADED SUMMARY"), text)
    assert(FullCompact.parseResponseDetailed(text, List(Message(MessageRole.User, Left("a")))).isRight)
  }

  test("summaryTextRetries knob is a positive retry budget (P0-1 mechanism precondition)") {
    assert(CompactConfig().summaryTextRetries >= 2, "the author ruling requires >= 2 explicit retries")
  }

  test("the retry reminder stays a compact reminder (dropped on abandon, never in a preserved tail)") {
    val reminder = Message(MessageRole.User, Left(nebflow.prompts.PromptCatalog.Compact.TextRetryReminder))
    assert(CompactService.isCompactReminder(reminder), "CompactionAbandon.dropScratch must recognise it")
  }
