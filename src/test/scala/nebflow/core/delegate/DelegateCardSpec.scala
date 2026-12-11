package nebflow.core.delegate

import munit.FunSuite

/**
 * delegate 引用卡的**状态判定单点**（delegate-ref-card 批片 1，2026-12-05 作者令：
 * 「点击就可以查看那次 delegate 的任务具体内容是什么。目前状态如何」+ 硬要求
 * 「状态不得撒谎」）。
 *
 * 本 spec 钉的是 [[DelegateCard.readingOf]] 的**优先级表**——它是「卡片显示运行中时点开
 * 必须是运行中」的唯一实现点（前端只做文案映射）。任何判据顺序的调整都必须同步改这里：
 *
 *   1. 任务行终态（completed/failed/cancelled/ready-to-merge）**优先于**活性提示
 *      （重启后 agentRegistry 必然无活体，但昨天已完成的任务不许显示成「中断」）；
 *   2. 活体在册 ⇒ running（这是「运行中」唯一的真来源）；
 *   3. 任务行 running/restarting 但无活体 ⇒ interrupted / restarting（**不冒充运行中**）；
 *   4. 记录状态槽（reportStatus：finish/merge/standby/blocked）；
 *   5. 判词行（terminal-verdict）；
 *   6. 全无 ⇒ unknown（**不猜 running**——任务行被剪掉时这就是事实）。
 *
 * 另钉降级文案（片 2 的「小模型不可用必须降级为 brief 首行 + 执行器名，不许空着」）。
 */
class DelegateCardSpec extends FunSuite:

  // ── ① 任务行终态优先（终态是既成事实）────────────────────────────────

  test("task-row terminal beats a stale live reading (completed)") {
    val r = DelegateCard.readingOf(Some("finish"), Some("completed"), liveRunning = true, None)
    assertEquals(r.status, DelegateCard.Status.Completed)
    assertEquals(r.source, DelegateCard.Source.TaskRow)
  }

  test("task-row terminal states map one-to-one (failed / cancelled / ready-to-merge)") {
    assertEquals(DelegateCard.readingOf(None, Some("failed"), false, None).status, DelegateCard.Status.Failed)
    assertEquals(DelegateCard.readingOf(None, Some("cancelled"), false, None).status, DelegateCard.Status.Cancelled)
    assertEquals(
      DelegateCard.readingOf(None, Some("ready-to-merge"), false, None).status,
      DelegateCard.Status.ReadyToMerge
    )
  }

  // ── ② 活体在册 = 运行中的唯一真来源 ─────────────────────────────────

  test("live actor is the only source of 'running'") {
    val r = DelegateCard.readingOf(None, Some("running"), liveRunning = true, None)
    assertEquals(r.status, DelegateCard.Status.Running)
    assertEquals(r.source, DelegateCard.Source.AgentRegistry)
  }

  test("live actor with no task row still reads running (never downgrade to unknown)") {
    assertEquals(DelegateCard.readingOf(None, None, liveRunning = true, None).status, DelegateCard.Status.Running)
  }

  // ── ③ 无活体的 running 行 = 中断（不撒谎）────────────────────────────

  test("task-row running without a live actor reads interrupted, not running") {
    val r = DelegateCard.readingOf(None, Some("running"), liveRunning = false, None)
    assertEquals(r.status, DelegateCard.Status.Interrupted)
    assertEquals(r.source, DelegateCard.Source.TaskRow)
  }

  test("task-row restarting without a live actor reads restarting") {
    assertEquals(
      DelegateCard.readingOf(None, Some("restarting"), liveRunning = false, None).status,
      DelegateCard.Status.Restarting
    )
  }

  // ── ④ 记录状态槽 ────────────────────────────────────────────────────

  test("record status slot maps (finish / merge / standby / blocked)") {
    assertEquals(DelegateCard.readingOf(Some("finish"), None, false, None).status, DelegateCard.Status.Completed)
    assertEquals(DelegateCard.readingOf(Some("merge"), None, false, None).status, DelegateCard.Status.ReadyToMerge)
    assertEquals(DelegateCard.readingOf(Some("standby"), None, false, None).status, DelegateCard.Status.Standby)
    assertEquals(DelegateCard.readingOf(Some("blocked"), None, false, None).status, DelegateCard.Status.Blocked)
    assertEquals(DelegateCard.readingOf(Some("merge"), None, false, None).source, DelegateCard.Source.Record)
  }

  // ── ⑤ 判词行 ────────────────────────────────────────────────────────

  test("terminal verdict row is the last non-unknown source") {
    val r = DelegateCard.readingOf(None, None, false, Some("blocked"))
    assertEquals(r.status, DelegateCard.Status.Blocked)
    assertEquals(r.source, DelegateCard.Source.Verdict)
    assertEquals(DelegateCard.readingOf(None, None, false, Some("completed")).status, DelegateCard.Status.Completed)
  }

  // ── ⑥ 全无 = unknown（不猜）────────────────────────────────────────

  test("nothing on record reads unknown (never guesses running)") {
    val r = DelegateCard.readingOf(None, None, liveRunning = false, None)
    assertEquals(r.status, DelegateCard.Status.Unknown)
    assertEquals(r.source, DelegateCard.Source.None_)
  }

  test("blank strings are absent readings, not values") {
    assertEquals(DelegateCard.readingOf(Some(""), Some("  "), false, Some("")).status, DelegateCard.Status.Unknown)
  }

  // ── 失败原因首行（卡片「失败要有失败原因首行」）──────────────────────

  test("failure first line takes the first non-empty candidate and only its first line") {
    val line = DelegateCard.firstLineOf(List(None, Some("  "), Some("sbt 编译失败：A.scala:1\nstack line 2"), Some("其它")))
    assertEquals(line, "sbt 编译失败：A.scala:1")
    assertEquals(DelegateCard.firstLineOf(List(None, Some(""))), "")
  }

  // ── 片 2：小模型失败必降级（brief 首行 + 执行器名），永不为空 ──────────

  test("digest degradation always yields title + executor, even with an empty brief") {
    val (title, summary) = nebflow.llm.decision.DelegateCardDigest.degraded("", "nebflow")
    assert(title.nonEmpty, "empty brief must still produce a title")
    assertEquals(summary, "执行器 nebflow（小模型不可用，已降级为 brief 首行）")
  }

  test("digest degradation trims a long brief to its first line") {
    val (title, _) = nebflow.llm.decision.DelegateCardDigest.degraded("第一行任务\n第二行细节", "nebflow")
    assertEquals(title, "第一行任务")
  }

  test("digest reply parsing keeps the 2-line protocol and falls back per line") {
    val brief = "给消息加 delegate 引用卡\n要点若干"
    val (title, summary) =
      nebflow.llm.decision.DelegateCardDigest.parseReply("卡片说明\n让作者点开就能看到任务与真实状态。", brief, "nebflow")
    assertEquals(title, "卡片说明")
    assertEquals(summary, "让作者点开就能看到任务与真实状态。")
    val (t2, s2) = nebflow.llm.decision.DelegateCardDigest.parseReply("只有一行", brief, "nebflow")
    assertEquals(t2, "只有一行")
    assert(s2.contains("执行器 nebflow"), "missing second line degrades to the executor line")
  }

  test("brief hash is stable and brief-versioned (cache key discipline)") {
    val a = nebflow.llm.decision.DelegateCardDigest.briefHashOf("brief-A")
    assertEquals(a, nebflow.llm.decision.DelegateCardDigest.briefHashOf("brief-A"))
    assertNotEquals(a, nebflow.llm.decision.DelegateCardDigest.briefHashOf("brief-B"))
    assertEquals(a.length, 32)
  }

  // ── ⑦ 等待 / 冻结 / 待恢复区分（不把正常等待误标为待恢复）──────────────────

  test("liveWaiting reads waiting (not interrupted or pending-recovery)") {
    val r = DelegateCard.readingOf(
      reportStatus = None,
      taskStatus = Some("running"),
      liveRunning = false,
      verdict = None,
      liveWaiting = true,
      frozen = false
    )
    assertEquals(r.status, DelegateCard.Status.Waiting)
    assertEquals(r.source, DelegateCard.Source.AgentRegistry)
  }

  test("pending-recovery task row reads pending-recovery only when not live") {
    val r = DelegateCard.readingOf(
      reportStatus = None,
      taskStatus = Some("pending-recovery"),
      liveRunning = false,
      verdict = None,
      liveWaiting = false,
      frozen = false
    )
    assertEquals(r.status, DelegateCard.Status.PendingRecovery)
    assertEquals(r.source, DelegateCard.Source.TaskRow)
  }

  test("frozen record without live actor reads frozen") {
    val r = DelegateCard.readingOf(
      reportStatus = None,
      taskStatus = None,
      liveRunning = false,
      verdict = None,
      liveWaiting = false,
      frozen = true
    )
    assertEquals(r.status, DelegateCard.Status.Frozen)
    assertEquals(r.source, DelegateCard.Source.Record)
  }

  // ── ⑧ cardJson 元数据（model / diffStats / tokenUsage / waitingReason）──

  test("cardJson includes model, diffStats, tokenUsage, waitingReason and stays backward-compatible") {
    val rec = DelegateRegistry.Record(
      id = "delegate-test-meta",
      executor = "nebflow",
      cwd = "/tmp",
      project = Some("stand"),
      projectBinding = None,
      taskId = None,
      parentSessionId = "sess-root",
      title = "test-meta",
      createdAt = 1000L,
      externalModel = Some("external-fallback-model")
    )
    val usage = nebflow.core.SessionUsageSummary(
      model = Some("claude-sonnet-4"),
      inputTokens = 12100L,
      outputTokens = 6300L,
      cacheReadTokens = 4000L,
      cacheWriteTokens = 500L,
      totalTokens = 18400L,
      rounds = 3
    )
    val diff = DelegateWorkReport.DiffSummary(additions = 42L, deletions = 9L, files = 3, source = "worktree")
    val json = DelegateCard.cardJson(
      rec = rec,
      task = None,
      liveRunning = false,
      verdict = None,
      archived = false,
      model = usage.model,
      diffStats = Some(diff),
      tokenUsage = Some(usage),
      liveWaiting = true,
      waitingReason = Some("bg-task")
    )
    val c = json.hcursor
    assertEquals(c.get[String]("status").toOption, Some("waiting"))
    assertEquals(c.get[String]("waitingReason").toOption, Some("bg-task"))
    assertEquals(c.get[String]("model").toOption, Some("claude-sonnet-4"))
    assertEquals(c.downField("diffStats").get[Long]("additions").toOption, Some(42L))
    assertEquals(c.downField("diffStats").get[Long]("deletions").toOption, Some(9L))
    assertEquals(c.downField("diffStats").get[Int]("files").toOption, Some(3))
    assertEquals(c.downField("tokenUsage").get[Long]("totalTokens").toOption, Some(18400L))
    assertEquals(c.downField("tokenUsage").get[Long]("netTokens").toOption, Some(14400L))
    assertEquals(c.downField("tokenUsage").get[Long]("inputTokens").toOption, Some(12100L))
    assertEquals(c.downField("tokenUsage").get[Long]("outputTokens").toOption, Some(6300L))

    val wsFrame = DelegateCard.statsUpdateFrame(
      diffStats = Some(DelegateCard.diffStatsJson(diff)),
      tokenUsage = Some(DelegateCard.tokenUsageJson(usage))
    )
    assertEquals(wsFrame.hcursor.get[String]("type").toOption, Some("delegateStatsUpdate"))
    assertEquals(wsFrame.hcursor.downField("diffStats").get[Long]("additions").toOption, Some(42L))
    assertEquals(wsFrame.hcursor.downField("tokenUsage").get[Long]("netTokens").toOption, Some(14400L))

    // Legacy / absent metadata: externalModel fallback works and null fields don't error
    val legacyJson = DelegateCard.cardJson(rec, None, liveRunning = false, None, archived = false)
    val lc = legacyJson.hcursor
    assertEquals(lc.get[String]("model").toOption, Some("external-fallback-model"))
    assert(lc.downField("diffStats").focus.exists(_.isNull))
    assert(lc.downField("tokenUsage").focus.exists(_.isNull))
  }

  test("worktreeDiffStat uses closest integration merge-base and filters lockfiles") {
    val root = os.temp.dir()
    def git(args: String*): String =
      val res = os.proc("git", "-C", root.toString, args).call(check = true, mergeErrIntoOut = true)
      res.out.trim()

    git("init", "-b", "main")
    git("config", "user.email", "test@stand.local")
    git("config", "user.name", "Stand Test")
    os.write(root / "base.txt", "line1\n")
    git("add", "base.txt")
    git("commit", "-m", "init main")
    val mainSha = git("rev-parse", "HEAD")

    // Advance feat/base far ahead of main
    git("checkout", "-b", "feat/base")
    os.write(root / "history.txt", (1 to 50).map(i => s"hist-$i").mkString("\n") + "\n")
    git("add", "history.txt")
    git("commit", "-m", "feat/base advance")
    val featBaseSha = git("rev-parse", "HEAD")

    // Delegate worktree branches off feat/base even though rec.baseSha recorded mainSha
    val wtDir = os.temp.dir()
    os.remove.all(wtDir)
    git("worktree", "add", "-b", "delegate/task-1", wtDir.toString, featBaseSha)
    os.write(wtDir / "app.scala", "val a = 1\nval b = 2\nval c = 3\n")
    os.write(wtDir / "package-lock.json", (1 to 40).map(i => s""""k$i": $i""").mkString("\n") + "\n")
    os.proc("git", "-C", wtDir.toString, "add", "app.scala", "package-lock.json").call(check = true)
    os.proc("git", "-C", wtDir.toString, "commit", "-m", "delegate edit").call(check = true)

    val rec = DelegateRegistry.Record(
      id = "delegate-wt-diff",
      executor = "nebflow",
      cwd = root.toString,
      worktree = Some(wtDir.toString),
      baseBranch = Some("main"),
      baseSha = Some(mainSha),
      project = Some("stand"),
      projectBinding = None,
      taskId = None,
      parentSessionId = "sess-root",
      title = "wt-diff",
      createdAt = 1000L
    )

    val summary = DelegateWorkReport.worktreeDiffStat(rec)
    assertEquals(
      summary,
      Some(DelegateWorkReport.DiffSummary(additions = 3L, deletions = 0L, files = 1, source = "worktree"))
    )

    scala.util.Try(
      os.proc("git", "-C", root.toString, "worktree", "remove", "--force", wtDir.toString).call(check = false)
    )
    scala.util.Try(os.remove.all(root))
  }

end DelegateCardSpec
