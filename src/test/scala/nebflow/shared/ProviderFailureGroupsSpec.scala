package nebflow.shared

class ProviderFailureGroupsSpec extends munit.FunSuite:
  import ProviderFailureGroups.*

  private def detail(reason: String, request: String) =
    s"All providers failed:\n [auth] p/model: Auth — $reason request_id=$request"

  test("same provider and reason counts distinct tasks, not attempts") {
    val a = detail("permission denied", "one")
    val groups = snapshot(List(Task("a", a + "\n" + a), Task("b", detail("permission denied", "two"))))
    assertEquals(groups.map(_.count), List(2))
    assertEquals(groups.head.taskIds, List("a", "b"))
  }

  test("different causes stay separate; recovered tasks disappear") {
    val tasks = List(Task("a", detail("permission denied", "one")), Task("b", detail("subscription expired", "two")))
    assertEquals(snapshot(tasks).size, 2)
    assertEquals(snapshot(tasks.tail).map(_.taskIds), List(List("b")))
    assertEquals(snapshot(Nil), Nil)
  }

  // 族区分呈现（2026-11-21 作者裁定）：format ≠ 服务商不可用。
  test("family is parsed from the attempt label and drives presentation") {
    def line(family: String, reason: String) =
      s"All providers failed (1 attempt(s)):\n  [$family] p/model: $reason"
    val shape = snapshot(List(Task("a", line("format", "Format — bad shape (400)")))).head
    assertEquals(shape.family, "format")
    assertEquals(shape.presentation, "shape")

    val infra = snapshot(List(Task("b", line("server", "ServerError — 503")))).head
    assertEquals(infra.family, "server")
    assertEquals(infra.presentation, "availability")

    val config = snapshot(List(Task("c", line("auth", "Auth — 401")))).head
    assertEquals(config.presentation, "config")

    // 未知标签不臆测：归 unknown，沿用可用性文案。
    val odd = snapshot(List(Task("d", line("wire-ish", "weird")))).head
    assertEquals(odd.family, "unknown")
    assertEquals(odd.presentation, "availability")
  }

  // error-freeze 的 compact 详情只有摘要行（无 `[family] provider/model:` 明细）：
  // 族仍须从 `families: X` 摘要读出，否则面板一律 unknown、族区分文案失效。
  test("summary-only detail still yields the family from 'families:'") {
    val g = snapshot(List(Task("e", "All providers failed (2 attempt(s); families: format)"))).head
    assertEquals(g.family, "format")
    assertEquals(g.presentation, "shape")
    val infra = snapshot(List(Task("f", "all providers down: none recovered within 120000ms"))).head
    assertEquals(infra.family, "unknown")
    // 无归因（#3343，2026-11-29）：既无已知族标签、正文也无 provider 段 ⇒ 不再宣称「服务商
    // 不可用」，改呈现「未归因 / 等待恢复」（120s 无输出不等于已证服务商宕机）。
    assertEquals(infra.presentation, "unattributed")
  }

  // provider-notice-card-unify 批（2026-11-23，作者报障「通知里服务商显示 unknown」）：
  // 无逐行明细时 provider 不再恒 unknown——正文携带 provider/model 形状即提取。
  test("schedule-restricted detail yields the real provider instead of unknown") {
    val g = snapshot(List(Task("g", "当前时段（06:00-01:00）全部候选模型受限：UTSC/glm-5.3-flash — 所有候选都在其不可用时段内，已按规则跳过"))).head
    assertEquals(g.provider, "UTSC")
  }

  test("disposition-led detail yields the provider from the [skipped] line") {
    val g = snapshot(
      List(
        Task(
          "h",
          "No candidate was tried (0 attempt(s)) — every candidate was skipped (2 skipped)\n" +
            "  [skipped] zhipu/glm-5.3-flash — schedule-window (14:00-18:00)"
        )
      )
    ).head
    assertEquals(g.provider, "zhipu")
  }

  test("no provider-shaped text keeps the unknown fallback (no guessing)") {
    val g = snapshot(List(Task("i", "all providers down: none recovered within 120000ms"))).head
    assertEquals(g.provider, "unknown")
  }

  // ── provider-unknown-live-regression 批（2026-11-29 作者令「内部工具循环与传输中断
  // 按可证类别区分」）───────────────────────────────────────────────────────────

  // 可证传输中断：流无输出看门狗 / JDK chunked 流读错误是**引擎自己写出的**传输层证据，
  // 呈现 transport——比 unattributed 精确，绝不宣称「服务商不可用」。
  test("provable transport interruptions present as transport (live 2026-11-29 shapes)") {
    val stream = snapshot(List(Task("s1", "LLM stream inactive for 120s"))).head
    assertEquals(stream.family, "unknown")
    assertEquals(stream.presentation, "transport")

    val chunked = snapshot(List(Task("s2", "chunked transfer encoding, state: READING_LENGTH"))).head
    assertEquals(chunked.presentation, "transport")
  }

  test("unattributed without transport evidence stays unattributed (markers are the only upgrade path)") {
    val g = snapshot(List(Task("u1", "all providers down: none recovered within 120000ms"))).head
    assertEquals(g.presentation, "unattributed")
  }

  // 内部工具循环不是 provider 故障：LoopGuard 判词词面的任务整体剔除出失败分组
  // （面板 items 仍完整可见——可见性不丢，只是不再冒充服务商不可用）。
  test("internal tool-loop tasks are excluded from provider failure groups") {
    val loop =
      "trigger=failed-event; errorType=LlmFailed; loop-detected: tool 'Bash' has now been called 10 times " +
        "in a row with identical arguments — turn terminated to avoid spinning. Change the approach."
    assertEquals(snapshot(List(Task("l1", loop))), Nil)
    assertEquals(isInternalToolLoop(loop), true)
    // 真 provider 故障正文不受词面误伤。
    assertEquals(isInternalToolLoop("LLM stream inactive for 120s"), false)
    assertEquals(snapshot(List(Task("l2", "LLM stream inactive for 120s"))).map(_.count), List(1))
  }

  test("provider-attributed connection failures keep the availability family") {
    val g = snapshot(
      List(Task("p1", "All providers failed (1 attempt(s)):\n  [conn-reset] zhipu/glm-5: connection reset by peer"))
    ).head
    assertEquals(g.provider, "zhipu")
    assertEquals(g.presentation, "availability")
  }

end ProviderFailureGroupsSpec
