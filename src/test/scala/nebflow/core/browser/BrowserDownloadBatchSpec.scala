package nebflow.core.browser

import io.circe.parser.parse
import munit.FunSuite

import java.nio.file.{Files, Path}

/*
 * BU P1 · 批量下载清单驱动契约（权威依据：vault 审计文档主线二 P1「批量下载器：清单驱动——
 * 任务清单进队列，逐项过 paper-download 状态机（状态集复用），失败重试与断点续传，
 * 终局产出对账清单」；现状审计 §五#5 改动范围 BrowserSessions/BrowserTools（清单动词），
 * 验证方法「清单驱动任务对账 manifest」）。
 *
 * 钉死：
 *  1. 清单解析：数组或 {"items":[...]}；id 必填且唯一、ref 形状、url 可选须 http(s)、
 *     expect_min_bytes ≥1、expect_prefix 非空 ≤16；非法条目整单拒绝（fail-closed）。
 *  2. 校验：无期望 + 非空文件 → 过；expect_min_bytes 不足 / expect_prefix 不符 / 0 字节 → 不过。
 *  3. 断点续传：续跑态里 SUCCESS 跳过（execute 一次都不调）；非 SUCCESS 重跑。
 *  4. 重试：可重试态按 retries 上限重试；NEEDS_LOGIN / BLOCKED_ANTIBOT 不可自愈、不重试。
 *  5. 对账清单：逐条与清单顺序对齐、summary 计数、complete 全成旗。
 *  6. 状态文件：saveState/loadState 往返；缺失/损坏 → 空（从头跑，绝不吞进度错误）。
 *  7. 注册面：browser_download_batch 进 TOOL_MAP / ALL_TOOLS / 引擎白名单，要求可信执行身份。
 */
class BrowserDownloadBatchSpec extends FunSuite:

  private val items = List(
    BrowserDownloadBatch.BatchItem("a", "e1", None, None),
    BrowserDownloadBatch.BatchItem("b", "e2", Some(10L), Some("%PDF-"))
  )

  // ── 1. 清单解析 ────────────────────────────────────────────────────

  test("清单解析：数组与 items 包装两形都收；字段往返一致") {
    val arr = """[{"id":"a","ref":"e1"},{"id":"b","ref":"e2","expect_min_bytes":10,"expect_prefix":"%PDF-"}]"""
    assertEquals(BrowserDownloadBatch.parseManifest(arr), Right(items))
    val wrapped = """{"items":[{"id":"a","ref":"e1"},{"id":"b","ref":"e2","expect_min_bytes":10,"expect_prefix":"%PDF-"}]}"""
    assertEquals(BrowserDownloadBatch.parseManifest(wrapped), Right(items))
  }

  test("清单解析：非法条目整单拒绝——缺 id / 缺 ref / ref 形状错 / url 条目 / 重复 id / 空清单") {
    List(
      """[{"ref":"e1"}]""",
      """[{"id":"a"}]""",
      """[{"id":"a","ref":"#submit"}]""",
      """[{"id":"a","ref":"e1","url":"https://x/p"}]""",
      """[{"id":"a","ref":"e1"},{"id":"a","ref":"e2"}]""",
      """[]"""
    ).foreach { m =>
      assert(BrowserDownloadBatch.parseManifest(m).isLeft, s"must reject: $m")
    }
  }

  // ── 2. 校验 ────────────────────────────────────────────────────────

  test("校验：无期望非空过；min 不足 / prefix 不符 / 0 字节 / prefix 相符 各归其位") {
    assertEquals(BrowserDownloadBatch.validate(100L, "%PDF-1.4", items(0)), None)
    assertEquals(BrowserDownloadBatch.validate(0L, "", items(0)), Some("empty file"))
    assertEquals(BrowserDownloadBatch.validate(5L, "%PDF-", items(1)), Some("size 5 < expect_min_bytes 10"))
    assertEquals(BrowserDownloadBatch.validate(10L, "<html>", items(1)), Some("head mismatch expect_prefix %PDF-"))
    assertEquals(BrowserDownloadBatch.validate(10L, "%PDF-1.7 x", items(1)), None)
  }

  // ── 3. 断点续传 ────────────────────────────────────────────────────

  test("断点续传：SUCCESS 跳过（execute 不调）；其余重跑且 attempts 从续跑态累加") {
    val resumed = Map(
      "a" -> BrowserDownloadBatch.ItemRecord(0, "a", "-", "SUCCESS", "", Some("/f/a"), 10L, 1),
      "b" -> BrowserDownloadBatch.ItemRecord(1, "b", "-", "DOWNLOAD_FAILED", "timeout", None, 0L, 2)
    )
    var executed = List.empty[(String, Int)]
    val report = BrowserDownloadBatch.run(
      items,
      retries = 0,
      resumed = resumed,
      now = () => "T",
      execute = (it, att) => {
        executed = executed :+ (it.id -> att)
        BrowserDownloadBatch.ItemRecord(items.indexWhere(_.id == it.id), it.id, "-", "SUCCESS", "", Some("/f"), 1L, att)
      },
      onProgress = _ => (),
      batchId = "b1",
      session = "s"
    )
    assertEquals(executed.map(_._1), List("b"), "SUCCESS 续跑项不得再执行")
    assertEquals(report.records(0).status, "SUCCESS")
    assertEquals(report.records(0).attempts, 1)
    assertEquals(report.records(1).id, "b")
    assertEquals(report.records(1).attempts, 3, "非 SUCCESS 续跑项重跑：attempts 从 2 累加")
  }

  // ── 4. 重试 ────────────────────────────────────────────────────────

  test("重试：DOWNLOAD_FAILED 按 retries 上限重试；NEEDS_LOGIN / BLOCKED_ANTIBOT 不可自愈不重试") {
    var calls = 0
    def failExec(it: BrowserDownloadBatch.BatchItem, att: Int): BrowserDownloadBatch.ItemRecord = {
      calls += 1
      BrowserDownloadBatch.ItemRecord(0, it.id, "-", "DOWNLOAD_FAILED", "timeout", None, 0L, att)
    }
    val r1 = BrowserDownloadBatch.run(List(items(0)), 2, Map.empty, () => "T", failExec, _ => (), "b", "s")
    assertEquals(r1.records(0).attempts, 3, "retries=2 ⇒ 首跑+2 重试")
    val loginExec = (it: BrowserDownloadBatch.BatchItem, att: Int) => {
      calls += 1
      BrowserDownloadBatch.ItemRecord(0, it.id, "-", "NEEDS_LOGIN", "login wall", None, 0L, att)
    }
    val r2 = BrowserDownloadBatch.run(List(items(0)), 2, Map.empty, () => "T", loginExec, _ => (), "b", "s")
    assertEquals(r2.records(0).attempts, 1, "登录墙不可自愈：一次即终态")
  }

  // ── 5. 对账清单 ────────────────────────────────────────────────────

  test("对账清单：顺序与清单对齐、summary 计数、complete 旗如实") {
    val resumed = Map.empty[String, BrowserDownloadBatch.ItemRecord]
    val exec = (it: BrowserDownloadBatch.BatchItem, att: Int) =>
      if it.id == "a" then BrowserDownloadBatch.ItemRecord(0, "a", "-", "SUCCESS", "", Some("/f/a"), 8L, att)
      else BrowserDownloadBatch.ItemRecord(1, "b", "-", "BLOCKED_ANTIBOT", "cloudflare", None, 0L, att)
    val report = BrowserDownloadBatch.run(items, 0, resumed, () => "T", exec, _ => (), "b9", "s")
    assertEquals(report.records.map(_.id), List("a", "b"))
    assertEquals(report.summary.get("SUCCESS"), Some(1))
    assertEquals(report.summary.get("BLOCKED_ANTIBOT"), Some(1))
    assert(!report.complete)
    val json = parse(report.toJson.spaces2).toOption.get.hcursor
    assertEquals(json.get[Int]("manifestItems").toOption, Some(2))
    assertEquals(json.downField("summary").get[Int]("SUCCESS").toOption, Some(1))
  }

  // ── 6. 状态文件 ────────────────────────────────────────────────────

  test("状态文件：saveState/loadState 往返；缺失/损坏 → 空表（不吞错误）") {
    val dir = Files.createTempDirectory("bu-batch-state")
    try
      val f = dir.resolve("batch-b1.state.json")
      val recs = List(BrowserDownloadBatch.ItemRecord(0, "a", "-", "SUCCESS", "", Some("/f/a"), 8L, 1))
      BrowserDownloadBatch.saveState(f, "b1", "s", recs)
      val loaded = BrowserDownloadBatch.loadState(f)
      assertEquals(loaded.get("a").map(_.status), Some("SUCCESS"))
      assertEquals(loaded.get("a").map(_.attempts), Some(1))
      assertEquals(BrowserDownloadBatch.loadState(dir.resolve("nope.json")), Map.empty)
      Files.writeString(dir.resolve("bad.json"), "{not json")
      assertEquals(BrowserDownloadBatch.loadState(dir.resolve("bad.json")), Map.empty)
    finally
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(Files.deleteIfExists(_))
  }

  // ── 7. 注册面 ──────────────────────────────────────────────────────

  test("注册面：browser_download_batch 进 TOOL_MAP / ALL_TOOLS / 白名单，可信身份；动词面十一名") {
    import nebflow.core.tools.*
    val n = BrowserDownloadBatchTool.Name
    assert(ToolRegistry.TOOL_MAP.contains(n))
    assert(ToolRegistry.TOOL_MAP(n).requiresTrustedExecutionIdentity)
    assert(ToolRegistry.ALL_TOOLS.exists(_.name == n))
    assert(nebflow.core.plugin.PluginRegistry.EngineToolWhitelist.contains(n))
    assert(BrowserVerbNames.All.size == 11)
    val schema = ToolRegistry.TOOL_MAP(n).inputSchema
    assert(schema("properties").flatMap(_.asObject).exists(p => p.contains("manifest") && p.contains("batch_id")))
  }

end BrowserDownloadBatchSpec
