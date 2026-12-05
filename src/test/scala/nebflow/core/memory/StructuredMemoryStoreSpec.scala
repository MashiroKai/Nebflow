package nebflow.core.memory

import nebflow.core.memory.StructuredMemoryStore.*
import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.collection.mutable

/**
 * 结构化记忆库（账本双库片 1c）回归钉。逐条对应本片八条硬要求：
 *
 *   1. 单一写入路径：读接口**物理上写不了**（只读连接）——「读一整轮 ⇒ 库文件字节
 *      哈希不变、库不存在时读不建库」是机械判据；
 *   2. 幂等：同窗口重放零写入；同条目换窗口重来零新版本；并发两连接同窗口只生效一次；
 *   3. superseded：同键更新旧版本标 superseded 且不删，当前版本唯一；
 *   4. 整批原子：第 3 条注入失败 ⇒ 前 2 条（含一次 superseded 更新）全部回退，条目数
 *      与版本号与调用前逐项一致；
 *   5. 体积读数：字节数 / 条目数 / 每族条目数 / 24h 增量可重复获取；
 *   6. 脱敏：声明式与形态式两条关卡，值不出现在库文件字节里；
 *   7. 只读面：按窗口 / 按族 / 按时间范围，写仍只经 apply；
 *   8. 零行为变化：物理分离在 `structured-memory/` 下，绝不落进 `memory-db/`。
 */
class StructuredMemoryStoreSpec extends FunSuite:

  private val T0: Long = 1764568800000L // 2025-12-01 18:00 +08
  private val rootBase = os.pwd / "target" / "test-structured-memory"
  private var root: os.Path = null

  override def beforeEach(context: munit.BeforeEach): Unit =
    root = rootBase / context.test.name.filter(c => c.isLetterOrDigit).take(40)
    os.remove.all(root)
    os.makeDir.all(root)

  private def e(
    claim: String,
    entityId: String = "3988",
    aspect: String = "phase",
    observedAt: Long = T0,
    sourceMsgId: String = "msg-1",
    family: Family = Family.Task,
    confidence: Double = 0.9,
    staleAfterDays: Int = 7,
    sessionId: Option[String] = Some("sess-1"),
    secretRef: Option[String] = None,
    credentialValue: Option[String] = None
  ): Entry =
    Entry(
      family = family,
      entityId = entityId,
      aspect = aspect,
      claim = claim,
      observedAt = observedAt,
      sourceMsgId = sourceMsgId,
      confidence = confidence,
      staleAfterDays = staleAfterDays,
      sessionId = sessionId,
      secretRef = secretRef,
      credentialValue = credentialValue
    )

  private def sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  /** 主库文件字节指纹（读不可写判据）。 */
  private def mainDbHash: Option[String] =
    val db = dbPathOf(root)
    if os.isFile(db) then Some(sha256(os.read.bytes(db))) else None

  /**
   * `-wal` 状态。WAL 库里读连接会建出空的 `-wal`/`-shm`（共享内存索引，属 SQLite
   * 打开机制、不含用户数据）；判据只在「有内容」时逐字节比较——真的有写就会长字节。
   */
  private def walState: (Boolean, Long, String) =
    val wal = os.Path(dbPathOf(root).toString + "-wal")
    if os.isFile(wal) then (true, os.size(wal), sha256(os.read.bytes(wal))) else (false, 0L, "")

  private def stateSnapshot: (Int, Int, Int, Map[String, Int]) =
    val v = volume(root)
    val keys = List("task:3988:phase", "task:3988:blocker", "project:stand:goal")
    (
      v.versionsTotal,
      v.currentTotal,
      v.supersededTotal,
      keys.map(k => k -> current(root, k).map(_.versionNo).getOrElse(0)).toMap
    )

  private def windowsCount: Int = volume(root).windows

  // ── 1. 单一写入路径（读不可写）───────────────────────────────────────────

  test("read surface cannot write: every read API leaves the db bytes untouched and never creates the db") {
    // (a) 库不存在时读：不建库、不建目录。
    assertEquals(byWindow(root, "w-none"), Nil)
    assertEquals(byFamily(root, Family.Task), Nil)
    assertEquals(byObservedRange(root, 0L, Long.MaxValue), Nil)
    assertEquals(current(root, "task:3988:phase"), None)
    assertEquals(versionsOf(root, "task:3988:phase"), Nil)
    assertEquals(volume(root).versionsTotal, 0)
    assert(!os.exists(dbPathOf(root)), "reads must not create the database file")

    // (b) 库存在时读一整轮：主库字节不变，WAL 不长字节（读连接只会建出空的 -wal/-shm）。
    StructuredMemoryStore(root, "w-1", List(e("任务 #3988 进入设计定稿")))
    val beforeMain = mainDbHash
    val beforeWal = walState
    val reads =
      List(
        byWindow(root, "w-1"),
        byFamily(root, Family.Task),
        byObservedRange(root, T0 - 1, T0 + 1),
        current(root, "task:3988:phase").toList,
        versionsOf(root, "task:3988:phase")
      ).flatten
    assertEquals(reads.size, 5)
    volume(root)
    assertEquals(mainDbHash, beforeMain, "read-only connections must not modify the database file")
    // WAL 库里读连接会「建出」空的 -wal（共享内存机制）；有字节才等于有写。
    val afterWal = walState
    assertEquals(afterWal._2, 0L, "read-only connections must not append to the write-ahead log")
    if beforeWal._1 then assertEquals(afterWal, beforeWal, "an existing WAL must be left byte-identical")
  }

  // ── 2. 幂等 ────────────────────────────────────────────────────────────

  test("idempotency: same window replay is a no-op; same entry under another window adds no version") {
    val batch = List(e("任务 #3988 已提交设计稿"), e("等待作者裁定 5 个参数", aspect = "blocker"))
    val first = StructuredMemoryStore(root, "sess-1:100-200:v1", batch)
    assertEquals(first.outcome, Outcome.Applied)
    assertEquals(first.inserted, 2)
    val afterFirst = stateSnapshot

    // (a) 同窗口重放（崩溃重跑 / 重试 / 请求重发）：零写入。
    val replay = StructuredMemoryStore(root, "sess-1:100-200:v1", batch)
    assertEquals(replay.outcome, Outcome.Replayed)
    assertEquals(replay.inserted, 0)
    assertEquals(stateSnapshot, afterFirst)

    // (b) 同一批条目从另一个窗口重来：条目级幂等键拦下，不产生新版本。
    val otherWindow = StructuredMemoryStore(root, "sess-1:100-200:v2", batch)
    assertEquals(otherWindow.outcome, Outcome.Applied)
    assertEquals(otherWindow.inserted, 0)
    assertEquals(otherWindow.skippedDuplicateEntries, 2)
    assertEquals(stateSnapshot, afterFirst)
    assertEquals(windowsCount, 2, "a new window identity is recorded, but it adds no version")

    // (c) 同窗口不同内容 = 窗口身份不自洽，明确报错而不是静默接受。
    val conflict = intercept[StructuredMemoryError](
      StructuredMemoryStore(root, "sess-1:100-200:v1", List(e("换了一句", aspect = "other")))
    )
    assert(conflict.getMessage.contains("different batch"), conflict.getMessage)
    assertEquals(stateSnapshot, afterFirst)
  }

  test("idempotency holds across concurrent writers (two independent connections, same window)") {
    val batch = List(e("任务 #3988 并发写入只应生效一次"))
    val started = new CountDownLatch(1)
    val results = mutable.ArrayBuffer.empty[Either[Throwable, ApplyReport]]
    val threads: List[Thread] = (1 to 4).toList.map { _ =>
      val body: Runnable = () =>
        started.await(30, TimeUnit.SECONDS)
        val r =
          try Right(StructuredMemoryStore(root, "sess-1:100-200:v1", batch))
          catch case x: Throwable => Left(x)
        synchronized { results += r }
        ()
      val t = new Thread(body)
      t.start()
      t
    }
    started.countDown()
    threads.foreach(_.join(60000))
    assertEquals(results.count(_.exists(_.outcome == Outcome.Applied)), 1, s"exactly one writer applies: $results")
    assertEquals(volume(root).versionsTotal, 1, "the batch must exist exactly once")
    assertEquals(volume(root).windows, 1)
    assertEquals(byWindow(root, "sess-1:100-200:v1").size, 1)
  }

  // ── 3. superseded / 当前版本判定 ─────────────────────────────────────────

  test("superseded: updating the same key keeps the old version (marked), current version stays unique") {
    val v1 = StructuredMemoryStore(root, "w-1", List(e("任务 #3988 处于需求拆解")))
    assertEquals(v1.inserted, 1)
    val first = current(root, "task:3988:phase").getOrElse(fail("current version must exist"))
    assertEquals(first.versionNo, 1)
    assertEquals(first.status, "active")

    StructuredMemoryStore(root, "w-2", List(e("任务 #3988 进入设计定稿", observedAt = T0 + 1000, sourceMsgId = "msg-2")))
    val chain = versionsOf(root, "task:3988:phase")
    assertEquals(chain.map(_.versionNo), List(2, 1), "version chain is append-only, newest first")

    val oldVersion = chain.find(_.versionNo == 1).getOrElse(fail("v1 must be kept, not deleted"))
    assertEquals(oldVersion.status, "superseded")
    assertEquals(oldVersion.supersededBy, Some(chain.head.versionId))
    assert(oldVersion.supersededAt.exists(_ > 0), "superseded rows carry the supersede time")
    assertEquals(oldVersion.claim, "任务 #3988 处于需求拆解", "the old text is preserved verbatim")

    val cur = current(root, "task:3988:phase").getOrElse(fail("current version must exist"))
    assertEquals(cur.versionNo, 2)
    assertEquals(cur.claim, "任务 #3988 进入设计定稿")

    // 默认读只见当前版本；历史版本必须显式索取。
    assertEquals(byFamily(root, Family.Task).map(_.versionNo), List(2))
    assertEquals(byFamily(root, Family.Task, includeSuperseded = true).map(_.versionNo), List(2, 1))
    assertEquals(byWindow(root, "w-1"), Nil, "the window's version is no longer current")
    assertEquals(byWindow(root, "w-1", includeSuperseded = true).map(_.versionNo), List(1))
    assertEquals(versionsOf(root, "task:3988:phase").count(_.status == "active"), 1)
  }

  // ── 4. 整批原子（失败注入）──────────────────────────────────────────────

  test("atomic batch: a failure at entry[2] rolls back the earlier inserts AND the supersede they caused") {
    // 前置状态：一条已存在的当前版本（v1），用来验证 rollback 也回退 superseded 标记。
    StructuredMemoryStore(root, "w-base", List(e("任务 #3988 处于需求拆解")))
    val before = stateSnapshot
    val beforeChain = versionsOf(root, "task:3988:phase").map(f => (f.versionNo, f.status, f.supersededBy))

    // 注入：entry[1] 是 task:3988:phase 的新版本（会先 supersede v1），entry[2] 校验必失败。
    val injected = List(
      e("任务 #3988 新增依赖项", aspect = "dependency", sourceMsgId = "msg-2"),
      e("任务 #3988 进入设计定稿", observedAt = T0 + 1000, sourceMsgId = "msg-3"),
      e("任务 #3988 置信度写坏的条目", aspect = "risk", observedAt = T0 + 2000, sourceMsgId = "msg-4", confidence = 1.5),
      e("任务 #3988 这一条不应被处理到", aspect = "next", observedAt = T0 + 3000, sourceMsgId = "msg-5")
    )
    val err = intercept[StructuredMemoryError](StructuredMemoryStore(root, "w-fail", injected))
    assert(err.getMessage.startsWith("entry[2]"), err.getMessage)
    assert(err.getMessage.contains("confidence"), err.getMessage)

    // 两态读数：条目数、每键版本号、状态分布、窗口数、版本链——逐项与调用前一致。
    assertEquals(stateSnapshot, before, "batch must be all-or-nothing")
    assertEquals(versionsOf(root, "task:3988:phase").map(f => (f.versionNo, f.status, f.supersededBy)), beforeChain)
    assertEquals(byWindow(root, "w-fail").size, 0, "the failed window left no rows behind")
    assertEquals(volume(root).windows, 1, "the failed window is not recorded as applied")
    assertEquals(current(root, "task:3988:dependency"), None)
  }

  // ── 5. 体积读数 ─────────────────────────────────────────────────────────

  test("volume readings: db bytes, entry counts, per-family counts and 24h growth are computable on demand") {
    StructuredMemoryStore(
      root,
      "w-1",
      List(
        e("任务 #3988 进入设计定稿"),
        e(
          "决定：压缩边界提炼记忆",
          family = Family.Decision,
          entityId = "4021",
          aspect = "memory-extraction",
          staleAfterDays = 90,
          sourceMsgId = "msg-2"
        ),
        e(
          "preference：长答案首句必须是结论",
          family = Family.Preference,
          entityId = "kai",
          aspect = "answer-shape",
          staleAfterDays = 180,
          sourceMsgId = "msg-3"
        ),
        e(
          "stand 项目的记忆库独立建库",
          family = Family.Project,
          entityId = "stand",
          aspect = "goal",
          staleAfterDays = 90,
          sourceMsgId = "msg-4"
        )
      )
    )
    StructuredMemoryStore(root, "w-2", List(e("任务 #3988 进入设计定稿（复核）", observedAt = T0 + 5000, sourceMsgId = "msg-5")))

    val v = volume(root)
    assertEquals(v.dbPath, dbPathOf(root).toString)
    assert(v.dbBytes > 0, "the db file has bytes")
    assert(v.schemaVersion == SchemaVersion)
    assertEquals(v.windows, 2)
    assertEquals(v.versionsTotal, 5)
    assertEquals(v.currentTotal, 4)
    assertEquals(v.supersededTotal, 1)
    assertEquals(v.families.map(_.family).sorted, List("decision", "preference", "project", "task"))
    assertEquals(v.families.find(_.family == "task").map(_.current), Some(1))
    assertEquals(v.growth24hVersions, 5, "all five versions were applied within the last 24h")
    assertEquals(v.growth24hCurrent, 4)

    val text = renderVolume(v)
    assert(text.contains("bytes: main="), text)
    assert(text.contains("families(current/superseded/versions):"), text)
    assert(text.contains("growth24h(current/versions): 4/5"), text)
    assert(volumeJson(v).noSpaces.contains("\"growth24h\""), volumeJson(v).noSpaces)

    // 空库读数：全零且不抛（CLI 在库未建时的形态）。
    os.remove.all(root)
    val empty = volume(root)
    assertEquals(empty.dbBytes, 0L)
    assertEquals(empty.versionsTotal, 0)
    assertEquals(empty.families.map(_.current).sum, 0)
  }

  // ── 6. 脱敏 ────────────────────────────────────────────────────────────

  test("redaction: credential values never reach the database bytes — only refs, fingerprints and markers") {
    val apiKey = "sk-live-7f3d9a2c4e6b8d10f2a4"
    val password = "Hunter2-Unicorn-Passw0rd"

    StructuredMemoryStore(
      root,
      "w-1",
      List(
        // (a) 声明式：原始值经 credentialValue 给出，正文里出现该值。
        e(
          s"作者配置的 Irical 密钥是 $apiKey",
          entityId = "irical",
          aspect = "api-key",
          family = Family.Project,
          secretRef = Some("irical-api"),
          credentialValue = Some(apiKey)
        ),
        // (b) 形态式：未声明但长得就像凭据。
        e(s"部署脚本用 password=$password 连库", entityId = "stand", aspect = "deploy", family = Family.Project),
        // (c) 形态式：sk- 前缀、Bearer、长 hex。
        e(
          "调用头 Authorization: Bearer abcdefghijklmnopqrstuvwx",
          entityId = "stand",
          aspect = "header",
          family = Family.Project
        ),
        e(
          "提交 4f2a9c81b3d7e6f0a1b2c3d4e5f60718293a4b5c 已落地",
          entityId = "stand",
          aspect = "commit",
          family = Family.Project
        )
      )
    )

    // 值不在库文件（含 -wal）的任何可读字符串里。
    assert(!containsPlaintext(root, apiKey), s"$apiKey leaked into the db bytes")
    assert(!containsPlaintext(root, password), s"$password leaked into the db bytes")
    assert(!containsPlaintext(root, "4f2a9c81b3d7e6f0a1b2c3d4e5f60718293a4b5c"), "long hex leaked")
    assert(!containsPlaintext(root, "abcdefghijklmnopqrstuvwx"), "bearer token leaked")

    // 只留引用名 + 指纹 + 打码标记。
    val keyFact = current(root, "project:irical:api-key").getOrElse(fail("credential fact must be stored"))
    assertEquals(keyFact.secretRef, Some("irical-api"))
    assertEquals(keyFact.valueFingerprint, Some(Redaction.fingerprint(apiKey)))
    assert(keyFact.claim.contains("[REDACTED:credential:"), keyFact.claim)
    assert(keyFact.claim.startsWith("作者配置的 Irical 密钥是 [REDACTED"))

    val deploy = current(root, "project:stand:deploy").getOrElse(fail("deploy fact must be stored"))
    assert(deploy.claim.contains("[REDACTED:kv:"), deploy.claim)
    assert(deploy.claim.contains("password="), "the key name survives, only the value is masked")

    val header = current(root, "project:stand:header").getOrElse(fail("header fact must be stored"))
    assertEquals(
      header.claim,
      "调用头 Authorization: [REDACTED:bearer:" + Redaction.fingerprint("Bearer abcdefghijklmnopqrstuvwx").take(12) + "]"
    )
    assert(current(root, "project:stand:commit").exists(_.claim.contains("[REDACTED:hex:")))
  }

  test("redaction masking is idempotent and fingerprinted (mask(mask(x)) == mask(x))") {
    val samples = List(
      "sk-live-7f3d9a2c4e6b8d10f2a4",
      "token=abc123def456",
      "Authorization: Bearer zzzzyyyyxxxxwwwwvvvvuuuu",
      "4f2a9c81b3d7e6f0a1b2c3d4e5f60718293a4b5c",
      "no credential at all"
    )
    samples.foreach { s =>
      val once = Redaction.mask(s)
      assertEquals(Redaction.mask(once), once, s"mask must be idempotent for: $s")
      if once != s then assert(once.contains("[REDACTED:"), once)
    }
    assertEquals(Redaction.fingerprint("x").length, 64)
    assert(!Redaction.mask("no credential at all").contains("REDACTED"))
  }

  // ── 7. 最小只读面 ───────────────────────────────────────────────────────

  test("read-only queries: by window / by family / by observed range return current versions only") {
    StructuredMemoryStore(
      root,
      "w-a",
      List(
        e("任务 #3988 进入设计定稿", observedAt = T0),
        e(
          "决定：独立建库",
          family = Family.Decision,
          entityId = "4021",
          aspect = "store",
          observedAt = T0 + 1000,
          sourceMsgId = "msg-2"
        )
      )
    )
    StructuredMemoryStore(root, "w-b", List(e("任务 #3988 进入实施", observedAt = T0 + 9000, sourceMsgId = "msg-3")))

    assertEquals(byWindow(root, "w-a").map(_.family), List(Family.Decision))
    assertEquals(byWindow(root, "w-b").map(_.versionNo), List(2))
    assertEquals(byFamily(root, Family.Decision).size, 1)
    assertEquals(byFamily(root, Family.Task, limit = 1).size, 1)
    assertEquals(byObservedRange(root, T0, T0 + 2000).map(_.aspect), List("store"))
    assertEquals(byObservedRange(root, T0, T0 + 20000).map(_.aspect), List("store", "phase"))
    assertEquals(byObservedRange(root, T0 - 5000, T0 - 1), Nil)
    assertEquals(current(root, "task:3988:phase").map(_.versionNo), Some(2))

    // 逻辑键与幂等键是纯函数（可审计、可复算），不是库内状态。
    val sample = e("任务 #3988 进入实施", observedAt = T0 + 9000, sourceMsgId = "msg-3")
    assertEquals(logicalKeyOf(sample), "task:3988:phase")
    assertEquals(idempotencyKeyOf(sample).length, 64)
    assertEquals(idempotencyKeyOf(sample), idempotencyKeyOf(sample.copy(claim = "任务 #3988 进入实施")))
    assert(idempotencyKeyOf(sample) != idempotencyKeyOf(sample.copy(observedAt = T0 + 9001)))
  }

  // ── 8. 零行为变化 / 物理分离 ─────────────────────────────────────────────

  test("physical separation: the store lives under structured-memory/ and never writes into memory-db/") {
    val expected = root / "structured-memory" / "structured-memory.db"
    assertEquals(dbPathOf(root), expected)
    StructuredMemoryStore(root, "w-1", List(e("任务 #3988 进入设计定稿")))
    assert(os.isFile(expected), "structured db must exist at its own path")
    assert(!os.exists(root / "memory-db"), "the conversation-history directory must stay untouched")
    volume(root)
    assertEquals(volume(root).dbPath, expected.toString)
  }

  test("boundary guards: window key and per-entry validation reject with entry[N] prefixed messages") {
    val err = intercept[StructuredMemoryError](StructuredMemoryStore(root, "  ", List(e("x"))))
    assert(err.getMessage.contains("windowKey"), err.getMessage)

    val badId = intercept[StructuredMemoryError](StructuredMemoryStore(root, "w-1", List(e("x", entityId = "a:b"))))
    assert(badId.getMessage.startsWith("entry[0]"), badId.getMessage)

    val noAnchor = intercept[StructuredMemoryError](StructuredMemoryStore(root, "w-1", List(e("x", sourceMsgId = ""))))
    assert(noAnchor.getMessage.contains("sourceMsgId"), noAnchor.getMessage)

    val noTime = intercept[StructuredMemoryError](StructuredMemoryStore(root, "w-1", List(e("x", observedAt = 0L))))
    assert(noTime.getMessage.contains("observedAt"), noTime.getMessage)

    assert(!os.exists(dbPathOf(root)) || volume(root).windows == 0, "rejected batches leave no window row")

    // 空批合法（设计件 §2.2「允许零产出」）：只推进窗口水位线，不产生条目。
    val empty = StructuredMemoryStore(root, "w-empty", Nil)
    assertEquals(empty.outcome, Outcome.Applied)
    assertEquals(empty.inserted, 0)
    assertEquals(volume(root).windows, 1)
    assertEquals(volume(root).versionsTotal, 0)
    assertEquals(StructuredMemoryStore(root, "w-empty", Nil).outcome, Outcome.Replayed)
  }

end StructuredMemoryStoreSpec
