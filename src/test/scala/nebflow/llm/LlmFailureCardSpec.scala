package nebflow.llm

import io.circe.Json
import munit.FunSuite
import nebflow.shared.{
  CandidateDisposition,
  CandidateSkipCause,
  ErrorPermanence,
  FailoverReason,
  FallbackAttempt,
  FallbackExhaustedError,
  ModelScheduleRestrictedError,
  StreamInactivityTimeout
}

/**
 * LlmFailureCard 非阻塞运行时回归（卡片批 2026-11-21；聚合键「层级+模型」第 3 轮）。
 * 钉死：聚合键 = (layer, modelRef)；同键多代理只出一张组快照；逐个恢复收窄；清空收卡；
 * 无失败态 ⇒ 零帧。
 */
class LlmFailureCardSpec extends FunSuite:

  private def str(j: Json, k: String): Option[String] = j.hcursor.downField(k).as[String].toOption
  private def agents(j: Json): List[String] = j.hcursor.downField("agents").as[List[String]].toOption.getOrElse(Nil)

  test("失败登记：llmFailure 帧携带 layer / modelRef / agents / summary / failureClass") {
    val f = LlmFailureCard.recordFailure("s-1", "agent-a", "HTTP 503 overloaded", "llm-overloaded", "root", "p/m-1")
    assertEquals(str(f, "type"), Some("llmFailure"))
    assertEquals(str(f, "sessionId"), Some("s-1"))
    assertEquals(str(f, "layer"), Some("root"))
    assertEquals(str(f, "modelRef"), Some("p/m-1"))
    assertEquals(agents(f), List("agent-a"))
    assertEquals(str(f, "summary"), Some("HTTP 503 overloaded"))
    assertEquals(str(f, "failureClass"), Some("llm-overloaded"))
    assert(LlmFailureCard.activeAgents.contains("agent-a"))
    LlmFailureCard.recordSuccess("s-1", "agent-a")
  }

  test("同层级 + 同模型的多个代理失败：只出一张卡（组快照列出全部代理）") {
    LlmFailureCard.recordFailure("s-2", "agent-b1", "t", "llm-timeout", "team", "p/shared")
    val second = LlmFailureCard.recordFailure("s-2", "agent-b2", "t2", "llm-timeout", "team", "p/shared")
    assertEquals(agents(second), List("agent-b1", "agent-b2"))
    assertEquals(str(second, "summary"), Some("t2"))
    LlmFailureCard.recordSuccess("s-2", "agent-b1")
    LlmFailureCard.recordSuccess("s-2", "agent-b2")
  }

  test("同模型不同层级 ⇒ 分开两张卡（键不同）") {
    LlmFailureCard.recordFailure("s-3", "agent-c1", "x", "llm-timeout", "root", "p/m-x")
    val sub = LlmFailureCard.recordFailure("s-3", "agent-c2", "x", "llm-timeout", "subtask", "p/m-x")
    assertEquals(agents(sub), List("agent-c2"))
    assertEquals(str(sub, "layer"), Some("subtask"))
    LlmFailureCard.recordSuccess("s-3", "agent-c1")
    LlmFailureCard.recordSuccess("s-3", "agent-c2")
  }

  test("组内逐个恢复：仍有成员 ⇒ 收窄的 llmFailure 快照；清空 ⇒ llmFailureRecovered") {
    LlmFailureCard.recordFailure("s-4", "agent-d1", "x", "llm-auth", "team", "p/m-d")
    LlmFailureCard.recordFailure("s-4", "agent-d2", "x", "llm-auth", "team", "p/m-d")
    val narrowed = LlmFailureCard.recordSuccess("s-4", "agent-d1")
    assert(narrowed.isDefined)
    assertEquals(str(narrowed.get, "type"), Some("llmFailure"))
    assertEquals(agents(narrowed.get), List("agent-d2"))
    val done = LlmFailureCard.recordSuccess("s-4", "agent-d2")
    assertEquals(str(done.get, "type"), Some("llmFailureRecovered"))
    assertEquals(str(done.get, "layer"), Some("team"))
    assertEquals(str(done.get, "modelRef"), Some("p/m-d"))
    assert(!LlmFailureCard.activeAgents.contains("agent-d2"))
  }

  test("无失败态的成功调用不刷帧（recordSuccess = None）") {
    assertEquals(LlmFailureCard.recordSuccess("s-5", "agent-clean"), None)
  }

  test("同代理二次失败覆盖为最新摘要（组内同一代理至多一条）") {
    LlmFailureCard.recordFailure("s-6", "agent-e", "first", "llm-timeout", "root", "p/m-e")
    val second = LlmFailureCard.recordFailure("s-6", "agent-e", "second", "llm-timeout", "root", "p/m-e")
    assertEquals(str(second, "summary"), Some("second"))
    assertEquals(agents(second), List("agent-e"))
    assertEquals(LlmFailureCard.activeAgents.count(_ == "agent-e"), 1)
    LlmFailureCard.recordSuccess("s-6", "agent-e")
  }

  test("层级判定：深度 0 = root；无 replyTo 的有父 = team；其余 = subtask") {
    assertEquals(LlmFailureCard.layerOf(0, teamMember = false), "root")
    assertEquals(LlmFailureCard.layerOf(1, teamMember = true), "team")
    assertEquals(LlmFailureCard.layerOf(1, teamMember = false), "subtask")
  }

  test("卡片帧声明可等待 / 可换模型两个动作") {
    val f = LlmFailureCard.failureFrame("s-7", "agent-f", "x", "llm-auth")
    assertEquals(f.hcursor.downField("waitable").as[Boolean].toOption, Some(true))
    assertEquals(f.hcursor.downField("switchable").as[Boolean].toOption, Some(true))
  }

  // ── 窗口受限型（provider-notice-card-unify 批 2026-11-23）─────────────────

  private def scheduleError =
    new ModelScheduleRestrictedError(List("UTSC/glm-5.3-flash", "zhipu/glm-4.7"), "06:00-01:00")

  test("时段窗全受限：failureClassOf = llm-schedule-window；windowDescOf 带窗口描述") {
    assertEquals(LlmFailureCard.failureClassOf(scheduleError, "Unknown"), "llm-schedule-window")
    assertEquals(LlmFailureCard.windowDescOf(scheduleError), Some("06:00-01:00"))
    // 非时段窗错误：分类回退调用方值、窗口 None（零行为变化）。
    assertEquals(LlmFailureCard.failureClassOf(new RuntimeException("boom"), "ServerError"), "ServerError")
    assertEquals(LlmFailureCard.windowDescOf(new RuntimeException("boom")), None)
  }

  test("时段窗全受限：modelRefOf 取受限清单首个（provider id 不再丢成 unknown）") {
    assertEquals(LlmFailureCard.modelRefOf(scheduleError, None), "UTSC/glm-5.3-flash")
    assertEquals(LlmFailureCard.modelRefOf(scheduleError, Some("p/preferred")), "UTSC/glm-5.3-flash")
  }

  test("窗口受限卡：waitable / switchable 双 false；帧携带 windowDesc 与分类线值") {
    val f = LlmFailureCard.recordFailure(
      "s-8",
      "agent-w",
      "当前时段（06:00-01:00）全部候选模型受限",
      "llm-schedule-window",
      "root",
      "UTSC/glm-5.3-flash",
      "06:00-01:00"
    )
    assertEquals(f.hcursor.downField("waitable").as[Boolean].toOption, Some(false))
    assertEquals(f.hcursor.downField("switchable").as[Boolean].toOption, Some(false))
    assertEquals(f.hcursor.downField("failureClass").as[String].toOption, Some("llm-schedule-window"))
    assertEquals(f.hcursor.downField("windowDesc").as[String].toOption, Some("06:00-01:00"))
    LlmFailureCard.recordSuccess("s-8", "agent-w")
  }

  test("普通失败卡：windowDesc 空串缺省，waitable / switchable 仍双 true") {
    val f = LlmFailureCard.failureFrame("s-9", "agent-n", "x", "llm-auth")
    assertEquals(f.hcursor.downField("windowDesc").as[String].toOption, Some(""))
    assertEquals(f.hcursor.downField("waitable").as[Boolean].toOption, Some(true))
    assertEquals(f.hcursor.downField("switchable").as[Boolean].toOption, Some(true))
  }

  // ── 无实际发起候选（attempts 为空 / 全跳过；#3362 错标修复）─────────────────

  private def allSkippedExhausted =
    new FallbackExhaustedError(
      Nil,
      disposition = Some(
        CandidateDisposition(
          chain = List("Irical/DeepSeek-V4.1-Flash-1017"),
          tried = Nil,
          skipped = List(
            "Irical/DeepSeek-V4.1-Flash-1017" -> CandidateSkipCause.HealthDown("HTTP 502"),
            "IricalClaude/claude-haiku-5-5" -> CandidateSkipCause.NotConfigured("disabled")
          )
        )
      )
    )

  test("候选全跳过（attempts 为空）：modelRefOf 不回退陈旧 preferred，返回空串且 noAttemptOf=true") {
    assertEquals(LlmFailureCard.modelRefOf(allSkippedExhausted, Some("IricalClaude/claude-haiku-5-5")), "")
    assertEquals(LlmFailureCard.modelRefOf(allSkippedExhausted, None), "")
    assertEquals(LlmFailureCard.noAttemptOf(allSkippedExhausted), true)
  }

  test("实际已尝试失败（attempts 非空）：modelRefOf 仍返回真实尝试的模型且 noAttemptOf=false") {
    val tried = new FallbackExhaustedError(
      List(
        FallbackAttempt(
          "Irical",
          "DeepSeek-V4.1-Flash-1017",
          Some(FailoverReason.ServerError),
          Some(ErrorPermanence.Transient),
          1200L,
          0,
          "2026-11-29T02:56:18Z",
          Some("HTTP 502")
        )
      )
    )
    assertEquals(
      LlmFailureCard.modelRefOf(tried, Some("IricalClaude/claude-haiku-5-5")),
      "Irical/DeepSeek-V4.1-Flash-1017"
    )
    assertEquals(LlmFailureCard.noAttemptOf(tried), false)
  }

  test("非 FallbackExhaustedError 异常：modelRefOf 仍回退 preferred 且 noAttemptOf=false") {
    val err = new RuntimeException("stream stall")
    assertEquals(LlmFailureCard.modelRefOf(err, Some("p/preferred")), "p/preferred")
    assertEquals(LlmFailureCard.noAttemptOf(err), false)
  }

  test("无实际发起候选的聚合、重试去重与恢复收卡，且不吞真实模型告警") {
    val f1 = LlmFailureCard.recordFailure(
      "s-skip",
      "sub-a",
      allSkippedExhausted.getMessage.take(300),
      "Timeout",
      "subtask",
      LlmFailureCard.modelRefOf(allSkippedExhausted, Some("IricalClaude/claude-haiku-5-5")),
      noAttempt = LlmFailureCard.noAttemptOf(allSkippedExhausted)
    )
    assertEquals(str(f1, "modelRef"), Some(""))
    assertEquals(f1.hcursor.downField("noAttempt").as[Boolean].toOption, Some(true))
    assertEquals(f1.hcursor.downField("waitable").as[Boolean].toOption, Some(true))
    assertEquals(f1.hcursor.downField("switchable").as[Boolean].toOption, Some(true))
    assertEquals(agents(f1), List("sub-a"))

    // 同层级无模型候选再失败一个代理：聚合成一张卡，不重复出卡。
    val f2 = LlmFailureCard.recordFailure("s-skip", "sub-b", "still skipped", "Timeout", "subtask", "")
    assertEquals(agents(f2), List("sub-a", "sub-b"))

    // 同代理重试再败：覆盖摘要但不重复列代理。
    val fRetry = LlmFailureCard.recordFailure("s-skip", "sub-a", "retry still skipped", "Timeout", "subtask", "")
    assertEquals(agents(fRetry), List("sub-b", "sub-a"))
    assertEquals(str(fRetry, "summary"), Some("retry still skipped"))

    // 真实尝试模型的告警独立成组，不被吞。
    val realFail = LlmFailureCard.recordFailure(
      "s-skip",
      "sub-real",
      "HTTP 502",
      "ServerError",
      "subtask",
      "Irical/DeepSeek-V4.1-Flash-1017"
    )
    assertEquals(str(realFail, "modelRef"), Some("Irical/DeepSeek-V4.1-Flash-1017"))
    assertEquals(agents(realFail), List("sub-real"))

    val rec1 = LlmFailureCard.recordSuccess("s-skip", "sub-a")
    assertEquals(rec1.flatMap(str(_, "type")), Some("llmFailure"))
    val rec2 = LlmFailureCard.recordSuccess("s-skip", "sub-b")
    assertEquals(rec2.flatMap(str(_, "type")), Some("llmFailureRecovered"))
    val recReal = LlmFailureCard.recordSuccess("s-skip", "sub-real")
    assertEquals(recReal.flatMap(str(_, "type")), Some("llmFailureRecovered"))
  }

  // ── 失败阶段与可证原因投影（作者令 2026-11-29 18:45：错误原因显示不清楚）──

  test("reasonCardClass：FailoverReason 映射到前端 FAILURE_CLASS 同键；无键类原样透传（不造词）") {
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.Timeout), "llm-timeout")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.NetworkUnreachable), "llm-network")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.ConnectionReset), "llm-network")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.Auth), "llm-auth")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.RateLimit), "llm-ratelimit")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.Overloaded), "llm-overloaded")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.ServerError), "llm-transient")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.EmptyStream), "llm-transient")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.Format), "Format")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.ModelNotFound), "ModelNotFound")
    assertEquals(LlmFailureCard.reasonCardClass(FailoverReason.Unknown), "Unknown")
  }

  private def timeoutAttempt: FallbackAttempt = FallbackAttempt(
    "UTSC",
    "glm-5.3-flash",
    Some(FailoverReason.Timeout),
    Some(ErrorPermanence.Transient),
    20000L,
    0,
    "2026-11-29T18:45:00Z",
    Some("timeout")
  )

  test("summaryOf：已尝试候选带耗时与失败阶段；未知原因写未知") {
    val unknown = FallbackAttempt(
      "zhipu",
      "glm-5.4",
      None,
      None,
      1200L,
      0,
      "2026-11-29T18:45:00Z",
      None
    )
    val s = LlmFailureCard.summaryOf(new FallbackExhaustedError(List(timeoutAttempt, unknown)))
    assert(s.contains("已尝试 2 个候选全部失败"), s)
    assert(s.contains("UTSC/glm-5.3-flash（20.0s，等待响应超时"), s)
    assert(s.contains("zhipu/glm-5.4（1.2s，原因未知"), s)
    assert(s.length <= 300, "摘要上限与旧口径一致（≤300）")
  }

  test("summaryOf：跳过候选写「未发起请求即被跳过（不计入调用失败）」，绝不写成调用失败") {
    val err = new FallbackExhaustedError(
      List(timeoutAttempt),
      disposition = Some(
        CandidateDisposition(
          chain = List("UTSC/glm-5.3-flash", "kimi/k2", "Irical/gpt-x"),
          tried = List("UTSC/glm-5.3-flash"),
          skipped = List(
            "kimi/k2" -> CandidateSkipCause.HealthDown("HTTP 502"),
            "Irical/gpt-x" -> CandidateSkipCause.NotConfigured("disabled")
          )
        )
      )
    )
    val s = LlmFailureCard.summaryOf(err)
    assert(s.contains("另有 2 个候选未发起请求即被跳过（不计入调用失败）"), s)
    assert(s.contains("kimi/k2（健康面判死：HTTP 502）"), s)
    assert(s.contains("Irical/gpt-x（未配置：disabled）"), s)
    assert(!s.contains("kimi/k2 调用失败") && !s.contains("kimi/k2：失败"), s)
  }

  test("summaryOf：全跳过（attempts 空）= 未发起任何请求，不是模型调用失败") {
    val s = LlmFailureCard.summaryOf(allSkippedExhausted)
    assert(s.contains("未发起任何请求"), s)
    assert(s.contains("不是模型调用失败"), s)
    assert(s.contains("Irical/DeepSeek-V4.1-Flash-1017（健康面判死：HTTP 502）"), s)
  }

  test("summaryOf：流中断带最后分片年龄；普通异常沿用旧口径逐字") {
    val s1 = LlmFailureCard.summaryOf(StreamInactivityTimeout(61000L, "stall after 12 chunks"))
    assert(s1.contains("流中断"), s1)
    assert(s1.contains("61000ms"), s1)
    val plain = new RuntimeException("boom boom")
    assertEquals(LlmFailureCard.summaryOf(plain), "boom boom")
  }

  test("summaryOf：上游原话过 ProviderFailureDetail 脱敏（key 材料不出卡片面）") {
    val leaking = FallbackAttempt(
      "kimi",
      "k2",
      Some(FailoverReason.Auth),
      Some(ErrorPermanence.Permanent),
      300L,
      0,
      "2026-11-29T18:45:00Z",
      Some("HTTP 401: invalid Bearer sk-live-abc12345 for account")
    )
    val s = LlmFailureCard.summaryOf(new FallbackExhaustedError(List(leaking)))
    assert(!s.contains("sk-live-abc12345"), s"key 材料泄漏进卡片摘要: $s")
    assert(s.contains("[redacted]"), s)
  }

  // ── 全灭闸超时（AllProvidersDownTimeout）：现网「候选全 skip」形态的归属 ─────
  //
  // 作者令 2026-12-05 08:48 逐字：「不是应该报实际在用然后无法使用的那个模型吗」。
  // 现网形态（2026-12-05 08:32–08:34，D:/stand-data/logs/stand.log）：delegate 子任务
  // 腿在役模型 Irical/deepseek-flash 超时 ⇒ soft-avoid 45s；其余 19 个候选
  // not-configured ⇒ interface.scala 抛 AllProvidersDownTimeout ⇒ 卡头曾错挂
  // agents/nebflow/agent.json 的 preferred（IricalClaude/claude-haiku-5-5，本次调用
  // 一次都没参与），真实在役模型只在 skip 表里。

  private def allProvidersDownAllSkipped: AllProvidersDownTimeout =
    val disp = CandidateDisposition(
      chain = List("Irical/deepseek-flash"),
      tried = Nil,
      skipped = List(
        "Irical/deepseek-flash" -> CandidateSkipCause.SoftAvoid(44000L, "soft-avoid"),
        "Irical/deepseek-v4.1-flash-1017" -> CandidateSkipCause.NotConfigured("not-configured"),
        "IricalClaude/claude-haiku-5-5" -> CandidateSkipCause.NotConfigured("not-configured")
      ) ++ (1 to 17).toList.map(i => s"IricalGpt/gpt-6-$i" -> CandidateSkipCause.NotConfigured("not-configured")),
      expected = List("Irical/deepseek-flash")
    )
    new AllProvidersDownTimeout(120000L, Some(disp.render()), disposition = Some(disp))

  test("全灭闸 20 候选全跳过（0 试）：卡头不挂未参与的 preferred —— modelRefOf 空 + noAttemptOf=true") {
    val stalePreferred = Some("IricalClaude/claude-haiku-5-5")
    assertEquals(LlmFailureCard.modelRefOf(allProvidersDownAllSkipped, stalePreferred), "")
    assertEquals(LlmFailureCard.noAttemptOf(allProvidersDownAllSkipped), true)
  }

  test("全灭闸 20 候选全跳过：摘要先写「未发起任何请求」，在役软回避候选排在 not-configured 之前") {
    val s = LlmFailureCard.summaryOf(allProvidersDownAllSkipped)
    assert(s.contains("未发起任何请求"), s)
    assert(s.contains("Irical/deepseek-flash（软回避窗内"), s)
    assert(s.length <= 300, s"摘要上限与旧口径一致（≤300）: ${s.length}")
    val inPlay = s.indexOf("Irical/deepseek-flash")
    val noise = s.indexOf("Irical/deepseek-v4.1-flash-1017")
    assert(inPlay >= 0 && noise > inPlay, s"在役候选必须排在 not-configured 噪声之前: $s")
    // 未参与的 preferred（haiku）只允许以「未配置」身份出现在噪声段，绝不能占据摘要首位
    assert(!s.startsWith("IricalClaude/claude-haiku-5-5"), s)
    if s.contains("claude-haiku") then assert(inPlay < s.indexOf("claude-haiku"), s"haiku 若出现必须在在役候选之后: $s")
  }

  test("全灭闸 20 候选全跳过：落帧 modelRef 空串 + noAttempt=true（前端据此显式「未发起请求」）") {
    val f = LlmFailureCard.recordFailure(
      "s-down",
      "nebflow",
      LlmFailureCard.summaryOf(allProvidersDownAllSkipped),
      "llm-timeout",
      "subtask",
      LlmFailureCard.modelRefOf(allProvidersDownAllSkipped, Some("IricalClaude/claude-haiku-5-5")),
      noAttempt = LlmFailureCard.noAttemptOf(allProvidersDownAllSkipped)
    )
    assertEquals(str(f, "modelRef"), Some(""))
    assertEquals(f.hcursor.downField("noAttempt").as[Boolean].toOption, Some(true))
    LlmFailureCard.recordSuccess("s-down", "nebflow")
  }

  test("全灭闸但未带账本（老调用点）：行为逐字不变 —— 回退 preferred、noAttempt=false、摘要走原错误串") {
    val legacy = new AllProvidersDownTimeout(120000L)
    assertEquals(LlmFailureCard.modelRefOf(legacy, Some("p/preferred")), "p/preferred")
    assertEquals(LlmFailureCard.noAttemptOf(legacy), false)
    assertEquals(LlmFailureCard.summaryOf(legacy), "all providers down: none recovered within 120000ms")
  }

end LlmFailureCardSpec
