package nebflow.core

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import munit.FunSuite

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

class UsageRecordStoreSpec extends FunSuite:

  private def store(dir: os.Path) = new UsageRecordStore(dir)

  private def record(
    ts: Long,
    provider: String = "deepseek",
    model: String = "deepseek-v4-flash",
    agent: String = "Backend",
    input: Int = 1000,
    output: Int = 100,
    cacheRead: Int = 900,
    cacheWrite: Int = 0,
    sessionId: Option[String] = Some("s1")
  ): LlmUsageRecord =
    LlmUsageRecord(ts, provider, model, agent, sessionId, input, output, cacheRead, cacheWrite)

  test("record then loadAll round-trips all fields") {
    val dir = os.temp.dir()
    val s = store(dir)
    val r = record(1000L, "107", "glm-5.2-107", "Nebula", 500, 50, 450, 10)
    s.record(r).unsafeRunSync()
    val loaded = s.loadAll().unsafeRunSync()
    assertEquals(loaded.size, 1)
    assertEquals(loaded.head, r)
  }

  test("aggregate totals sum all token buckets and cost equivalent") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, input = 1000, output = 100, cacheRead = 900)).unsafeRunSync()
    s.record(
      record(2000L, provider = "kimi", model = "k3-256k", agent = "Frontend", input = 2000, output = 200, cacheRead = 0)
    ).unsafeRunSync()
    val agg = s.aggregate(None, None, None).unsafeRunSync()
    assertEquals(agg.count, 2)
    assertEquals(agg.totalInput, 3000L)
    assertEquals(agg.totalOutput, 300L)
    assertEquals(agg.totalCacheRead, 900L)
    assertEquals(agg.totalCacheWrite, 0L)
    // cost = (input - cacheRead) + cacheRead*0.1 = (3000 - 900) + 90 — inputTokens
    // already contains cacheRead (v1.2 §1.2), so the cached portion is billed
    // once at 0.1x, not 1x + 0.1x
    assertEquals(agg.costEquivalent, 2190L)
    assertEquals(agg.buckets, Nil) // no dim = totals only
  }

  test("costEquivalent bills cacheRead portion once at 0.1x (no double count)") {
    val dir = os.temp.dir()
    val s = store(dir)
    // Single record: input 1000 of which 900 cache-read → 100 at 1x + 900 at 0.1x = 190.
    // The pre-fix formula (input + cr*0.1) would give 1090 — 1.1x on the cached portion.
    s.record(record(1000L, input = 1000, output = 100, cacheRead = 900)).unsafeRunSync()
    val agg = s.aggregate(None, None, None).unsafeRunSync()
    assertEquals(agg.costEquivalent, 190L)
    // No cache: equivalent = raw input
    val dir2 = os.temp.dir()
    val s2 = store(dir2)
    s2.record(record(1000L, input = 500, output = 50, cacheRead = 0)).unsafeRunSync()
    assertEquals(s2.aggregate(None, None, None).unsafeRunSync().costEquivalent, 500L)
    // Fully cached input: 0 at 1x + all at 0.1x
    val dir3 = os.temp.dir()
    val s3 = store(dir3)
    s3.record(record(1000L, input = 500, output = 50, cacheRead = 500)).unsafeRunSync()
    assertEquals(s3.aggregate(None, None, None).unsafeRunSync().costEquivalent, 50L)
    // Output excluded from the input-side equivalent
    val dir4 = os.temp.dir()
    val s4 = store(dir4)
    s4.record(record(1000L, input = 100, output = 10_000, cacheRead = 0)).unsafeRunSync()
    assertEquals(s4.aggregate(None, None, None).unsafeRunSync().costEquivalent, 100L)
  }

  test("aggregate by provider groups correctly") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, provider = "deepseek", input = 1000)).unsafeRunSync()
    s.record(record(2000L, provider = "deepseek", input = 2000)).unsafeRunSync()
    s.record(record(3000L, provider = "kimi", input = 4000)).unsafeRunSync()
    s.record(record(4000L, provider = "107", input = 8000)).unsafeRunSync()
    val agg = s.aggregate(Some("provider"), None, None).unsafeRunSync()
    assertEquals(agg.count, 4)
    assertEquals(agg.totalInput, 15000L)
    val buckets = agg.buckets.map(b => b.key -> b.inputTokens).toMap
    assertEquals(buckets("deepseek"), 3000L)
    assertEquals(buckets("kimi"), 4000L)
    assertEquals(buckets("107"), 8000L)
    // sorted by key
    assertEquals(agg.buckets.map(_.key), List("107", "deepseek", "kimi"))
  }

  test("aggregate by model, agent groups correctly") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, model = "a", agent = "X", input = 100)).unsafeRunSync()
    s.record(record(2000L, model = "a", agent = "Y", input = 200)).unsafeRunSync()
    s.record(record(3000L, model = "b", agent = "X", input = 300)).unsafeRunSync()
    val byModel = s.aggregate(Some("model"), None, None).unsafeRunSync()
    assertEquals(byModel.buckets.map(b => b.key -> b.inputTokens).toMap, Map("a" -> 300L, "b" -> 300L))
    val byAgent = s.aggregate(Some("agent"), None, None).unsafeRunSync()
    assertEquals(byAgent.buckets.map(b => b.key -> b.inputTokens).toMap, Map("X" -> 400L, "Y" -> 200L))
  }

  test("aggregate from/to filters by timestamp (inclusive lower, exclusive upper)") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, input = 100)).unsafeRunSync()
    s.record(record(2000L, input = 200)).unsafeRunSync()
    s.record(record(3000L, input = 300)).unsafeRunSync()
    val agg = s.aggregate(None, Some(2000L), Some(3000L)).unsafeRunSync()
    assertEquals(agg.count, 1)
    assertEquals(agg.totalInput, 200L)
    // from inclusive
    val agg2 = s.aggregate(None, Some(1000L), Some(3000L)).unsafeRunSync()
    assertEquals(agg2.count, 2)
    assertEquals(agg2.totalInput, 300L)
  }

  test("unknown dim falls back to totals only (backward safe)") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, input = 100)).unsafeRunSync()
    val agg = s.aggregate(Some("bogus"), None, None).unsafeRunSync()
    assertEquals(agg.count, 1)
    assertEquals(agg.totalInput, 100L)
    assertEquals(agg.buckets, Nil)
  }

  test("provider filter narrows totals and buckets (D1: filter before group)") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, provider = "107", model = "m-a", agent = "Nebula", input = 100, output = 10, cacheRead = 90))
      .unsafeRunSync()
    s.record(record(2000L, provider = "107", model = "m-b", agent = "Backend", input = 200, output = 20, cacheRead = 0))
      .unsafeRunSync()
    s.record(
      record(3000L, provider = "deepseek", model = "m-a", agent = "Nebula", input = 400, output = 40, cacheRead = 0)
    ).unsafeRunSync()
    // dim=day + provider=107: buckets only cover provider 107's records
    val agg = s.aggregate(Some("day"), None, None, provider = Some("107")).unsafeRunSync()
    assertEquals(agg.count, 2)
    assertEquals(agg.totalInput, 300L)
    assertEquals(agg.totalOutput, 30L)
    assertEquals(agg.totalCacheRead, 90L)
    assertEquals(agg.buckets.map(_.inputTokens).sum, 300L, "buckets aggregate the filtered set")
    // same-dim grouping on the filtered field collapses to one bucket
    val byProvider = s.aggregate(Some("provider"), None, None, provider = Some("107")).unsafeRunSync()
    assertEquals(byProvider.buckets.map(_.key), List("107"))
    // no filter = full set (backward compatible defaults)
    val unfiltered = s.aggregate(Some("provider"), None, None).unsafeRunSync()
    assertEquals(unfiltered.count, 3)
    assertEquals(unfiltered.totalInput, 700L)
  }

  test("filter is orthogonal to dim: dim=agent within provider subset") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, provider = "107", agent = "Nebula", input = 100)).unsafeRunSync()
    s.record(record(2000L, provider = "107", agent = "Backend", input = 200)).unsafeRunSync()
    s.record(record(3000L, provider = "107", agent = "Nebula", input = 300)).unsafeRunSync()
    s.record(record(4000L, provider = "kimi", agent = "Nebula", input = 4000)).unsafeRunSync()
    val agg = s.aggregate(Some("agent"), None, None, provider = Some("107")).unsafeRunSync()
    val buckets = agg.buckets.map(b => b.key -> b.inputTokens).toMap
    assertEquals(
      buckets,
      Map("bot:bot-default" -> 400L, "Backend" -> 200L),
      "kimi records excluded before grouping"
    )
  }

  test("model and agent filters, and combined filters") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, provider = "107", model = "m-a", agent = "Nebula", input = 100)).unsafeRunSync()
    s.record(record(2000L, provider = "107", model = "m-b", agent = "Nebula", input = 200)).unsafeRunSync()
    s.record(record(3000L, provider = "kimi", model = "m-a", agent = "Backend", input = 400)).unsafeRunSync()
    val byModel = s.aggregate(None, None, None, model = Some("m-a")).unsafeRunSync()
    assertEquals(byModel.count, 2)
    assertEquals(byModel.totalInput, 500L)
    val byAgent = s.aggregate(None, None, None, agent = Some("Backend")).unsafeRunSync()
    assertEquals(byAgent.count, 1)
    assertEquals(byAgent.totalInput, 400L)
    // combined: all three must match (AND)
    val combined = s
      .aggregate(None, None, None, provider = Some("107"), model = Some("m-a"), agent = Some("bot:bot-default"))
      .unsafeRunSync()
    assertEquals(combined.count, 1)
    assertEquals(combined.totalInput, 100L)
  }

  test("non-matching filter yields empty aggregate, not an error") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, input = 100)).unsafeRunSync()
    val agg = s.aggregate(Some("provider"), None, None, provider = Some("nonexistent")).unsafeRunSync()
    assertEquals(agg.count, 0)
    assertEquals(agg.totalInput, 0L)
    assertEquals(agg.buckets, Nil)
  }

  test("provider filter composes with from/to boundary (inclusive lower, exclusive upper)") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, provider = "107", input = 100)).unsafeRunSync()
    s.record(record(2000L, provider = "107", input = 200)).unsafeRunSync()
    s.record(record(3000L, provider = "107", input = 400)).unsafeRunSync()
    s.record(record(2000L, provider = "kimi", input = 8000)).unsafeRunSync()
    // [2000, 3000): includes ts=2000 (provider 107), excludes ts=3000 and kimi
    val agg = s.aggregate(None, Some(2000L), Some(3000L), provider = Some("107")).unsafeRunSync()
    assertEquals(agg.count, 1)
    assertEquals(agg.totalInput, 200L)
  }

  test("concurrent appends do not lose records or interleave lines") {
    val dir = os.temp.dir()
    val s = store(dir)
    val n = 200
    val pool = Executors.newFixedThreadPool(8)
    val latch = new CountDownLatch(n)
    try
      val futures: List[java.util.concurrent.Future[?]] = (0 until n).map { i =>
        val runnable: Runnable = () =>
          try s.record(record(i.toLong * 10L, provider = s"p$i", agent = s"a$i", input = i)).unsafeRunSync()
          finally latch.countDown()
        pool.submit(runnable)
      }.toList
      assert(latch.await(30, TimeUnit.SECONDS), "records should complete within 30s")
      futures.foreach(_.get())
    finally pool.shutdown()
    val loaded = s.loadAll().unsafeRunSync()
    assertEquals(loaded.size, n, s"all $n records persisted")
    val providers = loaded.map(_.provider).toSet
    assertEquals(providers.size, n, "no provider lost/duplicated")
  }

  test("hour and day dimensions produce time buckets") {
    val dir = os.temp.dir()
    val s = store(dir)
    // Fixed epoch millis for known local times: 2026-08-18 00:00 local is timezone-dependent;
    // use two timestamps 1 hour apart from a base.
    val base = 1787054400000L // arbitrary
    s.record(record(base, input = 100)).unsafeRunSync()
    s.record(record(base + 3600_000L, input = 200)).unsafeRunSync()
    s.record(record(base + 2 * 3600_000L, input = 300)).unsafeRunSync()
    val byHour = s.aggregate(Some("hour"), None, None).unsafeRunSync()
    assertEquals(byHour.count, 3)
    assertEquals(byHour.buckets.size, 3, "three distinct hour buckets")
    assertEquals(byHour.buckets.map(_.inputTokens).sum, 600L)
    val byDay = s.aggregate(Some("day"), None, None).unsafeRunSync()
    assertEquals(byDay.buckets.size, 1, "all three records in one local day (1h apart)")
    assertEquals(byDay.buckets.head.inputTokens, 600L)
  }

  test("lastActivityMs: 0 for unknown agent, updates after record (cold-start routing)"):
    val s = store(os.temp.dir())
    assertEquals(s.lastActivityMs("Backend"), 0L, "no records yet → treated as idle")
    val ts = 1787054400000L
    s.record(record(ts, input = 10, agent = "Backend")).unsafeRunSync()
    assertEquals(s.lastActivityMs("Backend"), ts)
    assertEquals(s.lastActivityMs("Other"), 0L, "different agent unaffected")
    // Later record bumps the timestamp
    s.record(record(ts + 60_000L, input = 20, agent = "Backend")).unsafeRunSync()
    assertEquals(s.lastActivityMs("Backend"), ts + 60_000L)

  // ── tokenpanel-incremental (2026-09-17): the cache path added by this batch ──

  test("aggregate serves the cache it persists under baseDir, equal to the full recompute") {
    val dir = os.temp.dir()
    val s = store(dir)
    (1 to 5).foreach(i => s.record(record(i * 1000L, input = i * 10, cacheRead = i * 3)).unsafeRunSync())
    val inc = s.aggregate(Some("provider"), None, None).unsafeRunSync()
    val full = s.aggregateFull(Some("provider"), None, None).unsafeRunSync()
    assertEquals(inc, full)
    assert(os.exists(dir / "usage-agg-v1.json"), s"cache must live beside the ledger, got ${os.list(dir).map(_.last)}")
    assertEquals(s.cacheDiagnostics.unsafeRunSync().fallbacks, 0L)
  }

  test("records appended between requests are never missed by the cache") {
    val dir = os.temp.dir()
    val s = store(dir)
    s.record(record(1000L, input = 100, cacheRead = 90)).unsafeRunSync()
    val first = s.aggregate(None, None, None).unsafeRunSync()
    assertEquals(first.count, 1)
    s.record(record(2000L, provider = "kimi", agent = "Frontend", input = 200, cacheRead = 0)).unsafeRunSync()
    s.record(record(3000L, provider = "zhipu", agent = "Coder", input = 300, cacheRead = 30)).unsafeRunSync()
    val second = s.aggregate(None, None, None).unsafeRunSync()
    assertEquals(second.count, 3, "an append must be picked up by the incremental merge")
    assertEquals(second, s.aggregateFull(None, None, None).unsafeRunSync())
    assertEquals(second.totalInput, 600L)
  }

  test("sessionUsage incrementally aggregates per-session tokens and tracks latest model") {
    val dir = os.temp.dir()
    val s = store(dir)
    assertEquals(s.sessionUsage("delegate-1").unsafeRunSync(), None)

    s.record(
      LlmUsageRecord(
        timestamp = 1000L,
        provider = "anthropic",
        model = "claude-sonnet-4",
        agent = "Delegate",
        sessionId = Some("delegate-1"),
        inputTokens = 1000,
        outputTokens = 400,
        cacheReadTokens = 200,
        cacheWriteTokens = 50
      )
    ).unsafeRunSync()
    s.record(
      LlmUsageRecord(
        timestamp = 2000L,
        provider = "openai",
        model = "gpt-5",
        agent = "Other",
        sessionId = Some("delegate-2"),
        inputTokens = 500,
        outputTokens = 100,
        cacheReadTokens = 0,
        cacheWriteTokens = 0
      )
    ).unsafeRunSync()

    val first = s.sessionUsage("delegate-1").unsafeRunSync()
    assertEquals(
      first,
      Some(
        SessionUsageSummary(
          model = Some("claude-sonnet-4"),
          inputTokens = 1000L,
          outputTokens = 400L,
          cacheReadTokens = 200L,
          cacheWriteTokens = 50L,
          totalTokens = 1400L,
          rounds = 1
        )
      )
    )

    // Append another round for delegate-1 with a new model
    s.record(
      LlmUsageRecord(
        timestamp = 3000L,
        provider = "google",
        model = "gemini-4-neon",
        agent = "Delegate",
        sessionId = Some("delegate-1"),
        inputTokens = 2000,
        outputTokens = 600,
        cacheReadTokens = 300,
        cacheWriteTokens = 0
      )
    ).unsafeRunSync()

    val second = s.sessionUsage("delegate-1").unsafeRunSync()
    assertEquals(
      second,
      Some(
        SessionUsageSummary(
          model = Some("gemini-4-neon"),
          inputTokens = 3000L,
          outputTokens = 1000L,
          cacheReadTokens = 500L,
          cacheWriteTokens = 50L,
          totalTokens = 4000L,
          rounds = 2
        )
      )
    )
  }

  test("canonicalAgent unifies delegate/legacy slots into subagent, separates bots, and groups main sessions") {
    val dir = os.temp.dir()
    val s = store(dir)
    val mainUuid = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
    // 根会话（历史记成 Nebula）-> bot:bot-default
    s.record(record(1000L, agent = "Nebula", sessionId = Some(mainUuid), input = 100)).unsafeRunSync()
    s.record(record(2000L, agent = "Nebula", sessionId = Some("ask-1234"), input = 200)).unsafeRunSync()
    s.record(record(3000L, agent = mainUuid, sessionId = Some(mainUuid), input = 300)).unsafeRunSync()
    // Bot session -> bot:<id>
    s.record(record(4000L, agent = "Nebula", sessionId = Some("bot-sess-bot-alpha"), input = 400)).unsafeRunSync()
    // Subagents & legacy hidden slots -> subagent
    s.record(record(5000L, agent = "nebflow", sessionId = Some("delegate-nebflow-11112222"), input = 500))
      .unsafeRunSync()
    s.record(record(6000L, agent = "kernel", sessionId = Some("delegate-kernel-33334444"), input = 600)).unsafeRunSync()
    s.record(record(7000L, agent = "project-dispatcher", sessionId = Some("dispatcher-5555"), input = 700))
      .unsafeRunSync()
    s.record(record(8000L, agent = "node", sessionId = Some("dag-6666"), input = 800)).unsafeRunSync()
    s.record(record(9000L, agent = "delegate-nebflow-9999", sessionId = None, input = 900)).unsafeRunSync()
    s.record(record(10000L, agent = "general", sessionId = None, input = 1000)).unsafeRunSync()
    // Kernel auxiliary call site stays distinct
    s.record(record(11000L, agent = "session-auto-title", sessionId = None, input = 50)).unsafeRunSync()

    val byAgent = s.aggregate(Some("agent"), None, None).unsafeRunSync()
    assertEquals(
      byAgent.buckets.map(b => b.key -> b.inputTokens).toMap,
      Map(
        "bot:bot-default" -> 600L,
        "bot:bot-alpha" -> 400L,
        "subagent" -> 4500L,
        "session-auto-title" -> 50L
      )
    )
    val subOnly = s.aggregate(None, None, None, agent = Some("subagent")).unsafeRunSync()
    assertEquals(subOnly.count, 6)
    assertEquals(subOnly.totalInput, 4500L)
    assertEquals(byAgent, s.aggregateFull(Some("agent"), None, None).unsafeRunSync())
  }

  // ── three-class usage convergence (2026-12-11): auxiliary small-LLM call sites ──
  //
  // The auxiliary kernel legs (`delegate-card-digest` / `delegate-judge` /
  // `cold-pre-compact` / `session-auto-title` / `plugin-alloc` / `loop-judge` /
  // `rule-judge` / `selection-explain` / `health-check`) are small-llm calls, NOT
  // subagents — even when their attribution token starts with `delegate-`. The
  // auxiliary-site rules must run before `delegate-` → subagent, on both the
  // historical (no usageClass/siteId) and the explicit (usageClass/siteId) row
  // shape, and the cached (aggregate) and full-recompute paths must agree.
  test(
    "auxiliary small-LLM sites (delegate-card:*, delegate-judge, cold-pre-compact, etc.) never classify as subagent"
  ) {
    // The cache schema version is part of the contract: a canonical-agent change
    // invalidates every persisted cell table, so rows written under v2 would keep
    // the old (subagent-folded) keys. v4 adds the category dimension + bot keys.
    assertEquals(UsageAggCache.SchemaVersion, 4)

    val dir = os.temp.dir()
    val s = store(dir)

    // (1) Historical rows — no usageClass/siteId, so only the agent/session token is
    // available. Each auxiliary site must resolve to its OWN id, never "subagent".
    val historical: List[(String, String)] = List(
      "delegate-card:xyz" -> "delegate-card-digest",
      "delegate-judge" -> "delegate-judge",
      "session-auto-title" -> "session-auto-title",
      "plugin-alloc" -> "plugin-alloc",
      "loop-judge" -> "loop-judge",
      "rule-judge" -> "rule-judge",
      "selection-explain" -> "selection-explain",
      "health-check" -> "health-check"
    )
    historical.foreach { case (agent, expected) =>
      assertEquals(UsageAggCache.canonicalAgent(agent, Some(agent)), expected, s"historical '$agent'")
      assertNotEquals(
        UsageAggCache.canonicalAgent(agent, Some(agent)),
        ModelRoles.SubagentWire,
        s"historical '$agent' must not fold into subagent"
      )
    }
    historical.zipWithIndex.foreach { case ((agent, _), i) =>
      s.record(record(1000L + i * 1000L, agent = agent, sessionId = Some(agent), input = 10, cacheRead = 0))
        .unsafeRunSync()
    }

    // (2) Explicit rows — usageClass = small-llm + siteId. The session id is a
    // delegate-* id (or a delegate-card:* pseudo id) and must NOT win over the site.
    val preCompact = LlmUsageRecord(
      timestamp = 90_000L,
      provider = "deepseek",
      model = "deepseek-v4-flash",
      agent = "nebflow",
      sessionId = Some("delegate-nebflow-1234"),
      inputTokens = 20,
      outputTokens = 2,
      cacheReadTokens = 0,
      cacheWriteTokens = 0,
      usageClass = Some(ModelRoles.SmallLlmWire),
      siteId = Some("cold-pre-compact")
    )
    assertEquals(UsageAggCache.canonicalAgent(preCompact), "cold-pre-compact")
    assertNotEquals(UsageAggCache.canonicalAgent(preCompact), ModelRoles.SubagentWire)
    s.record(preCompact).unsafeRunSync()

    val digest = LlmUsageRecord(
      timestamp = 91_000L,
      provider = "deepseek",
      model = "deepseek-v4-flash",
      agent = "delegate-card-digest",
      sessionId = Some("delegate-card:999"),
      inputTokens = 30,
      outputTokens = 3,
      cacheReadTokens = 0,
      cacheWriteTokens = 0,
      usageClass = Some(ModelRoles.SmallLlmWire),
      siteId = Some("delegate-card-digest")
    )
    assertEquals(UsageAggCache.canonicalAgent(digest), "delegate-card-digest")
    assertNotEquals(UsageAggCache.canonicalAgent(digest), ModelRoles.SubagentWire)
    s.record(digest).unsafeRunSync()

    // (3) End to end: the bucket table carries exactly the auxiliary site ids.
    val expectedKeys = (historical.map(_._2) :+ "cold-pre-compact").distinct.sorted
    val byAgent = s.aggregate(Some("agent"), None, None).unsafeRunSync()
    assertEquals(byAgent.buckets.map(_.key).sorted, expectedKeys, "auxiliary sites keep their own buckets")
    assert(!byAgent.buckets.exists(_.key == ModelRoles.SubagentWire), s"no subagent bucket: ${byAgent.buckets}")
    val inputsByKey = byAgent.buckets.map(b => b.key -> b.inputTokens).toMap
    val countsByKey = byAgent.buckets.map(b => b.key -> b.count).toMap
    assertEquals(countsByKey("delegate-card-digest"), 2)
    assertEquals(inputsByKey("delegate-card-digest"), 40L)
    assertEquals(byAgent.count, historical.size + 2)
    assertEquals(byAgent.totalInput, historical.size * 10L + 20L + 30L)
    assertEquals(inputsByKey("cold-pre-compact"), 20L)

    // The agent filter uses the same canonicalization: the small-llm rows are
    // reachable under their site id and empty under "subagent".
    assertEquals(s.aggregate(None, None, None, agent = Some("cold-pre-compact")).unsafeRunSync().count, 1)
    assertEquals(s.aggregate(None, None, None, agent = Some("delegate-card-digest")).unsafeRunSync().count, 2)
    assertEquals(s.aggregate(None, None, None, agent = Some(ModelRoles.SubagentWire)).unsafeRunSync().count, 0)

    // (4) Cache path and full recompute must agree.
    assertEquals(byAgent, s.aggregateFull(Some("agent"), None, None).unsafeRunSync())
  }

end UsageRecordStoreSpec
