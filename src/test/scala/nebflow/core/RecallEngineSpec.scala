package nebflow.core

import io.circe.Json
import munit.FunSuite

import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*

/**
 * `stand recall` 原生引擎（RecallEngine，2026-12-01 作者令：tools 脚本 → stand CLI
 * 原生子命令）回归钉。语料口径 / 库 schema / 检索排序 / 输出形状必须与 python
 * 孪生 tools/stand-recall 逐字段兼容（同一 memory.db 双向可读）。
 *
 * 隔离纪律：每用例临时数据根，绝不触真实用户数据根；兼容证明 = python3 标准库
 * 子进程直接读 JVM 写出的库（引擎自身零 python 依赖）。
 */
class RecallEngineSpec extends FunSuite:

  private val MainId = "nbtest-nebula-0001"
  private val ExternalId = "external-nbtest-0001"
  private val TeamId = "nbtest-team-manager-0001"

  /** 固定时间锚（避免跨用例漂移）：T0=锚点，Tnow=T0+300d-1h。 */
  private val T0: Long = 1764568800000L // 2025-12-01 18:00 +08
  private val Tnow: Long = T0 + 300L * 86400000L - 3600000L

  private def msg(role: String, text: String, ts: Long, source: Option[String] = None): String =
    source match
      case Some(s) => s"""{"role":"$role","content":${Json.fromString(text).noSpaces},"timestamp":$ts,"source":"$s"}"""
      case None => s"""{"role":"$role","content":${Json.fromString(text).noSpaces},"timestamp":$ts}"""

  /** 假数据根：主会话（多形态消息）+ external- 执行器 + team 子代理 + 压缩快照。 */
  private def seedRoot(root: os.Path): Unit =
    val sessions = root / "sessions"
    os.makeDir.all(sessions)
    val entries = collection.mutable.ArrayBuffer.empty[String]
    def sessionFile(id: String, name: String, agentName: Option[String], lines: Seq[String]): os.Path =
      val agent = agentName.map(a => s""""agentName":"$a",""").getOrElse("")
      entries += s"""{$agent"id":"$id","name":"$name","createdAt":$T0,"updatedAt":$Tnow,"hasUnread":false}"""
      val p = sessions / s"$id.json"
      os.write(p, "[" + lines.mkString(",") + "]")
      p
    val _ = sessionFile(
      MainId,
      "测试主会话",
      Some("Nebula"),
      Seq(
        // 旧行（300 天前）：与 m3 共享同一关键词，验证近因衰减翻序
        msg("user", "检索关键词：聚变堆第一壁材料", T0),
        msg("assistant", "已记录：聚变堆第一壁材料的讨论", T0 + 1000L),
        // 渠道壳（作者经微信发言）：剥壳后正文应入库
        msg(
          "user",
          "<system-reminder>以下消息来自微信 · 设备 DESKTOP-X\n1. 作者原话：渠道壳里的检索关键词示例\n</system-reminder>",
          T0 + 2000L
        ),
        // 纯附件消息：附件登记独立于文本收录
        msg("user", "[用户附加文件: /tmp/report.md] 看下这份报告", T0 + 3000L),
        // 纯引擎提醒（无渠道帧）：排除
        msg("user", "<system-reminder>Current time: 2026-12-01 10:00:00 +0800</system-reminder>", T0 + 4000L),
        // 新行（1 小时前）
        msg("user", "今天的检索关键词：聚变堆第一壁材料（新会话窗）", Tnow)
      )
    )
    // 压缩快照（真历史）
    val comp = sessions / MainId / "compaction"
    os.makeDir.all(comp)
    os.write(comp / "20251130T000000-before.json", "[" + msg("user", "压缩前的检索关键词历史：聚变堆第一壁材料旧档", T0 - 86400000L) + "]")
    val _ = sessionFile(ExternalId, "外部执行器会话", None, Seq(msg("user", "外部执行器任务正文，绝不可入库", T0)))
    val _ = sessionFile(TeamId, "team/Manager", Some("Manager"), Seq(msg("user", "团队子代理任务正文，绝不可入库", T0)))
    os.write(sessions / "_index.json", s"""{"activeId":"$MainId","sessions":[${entries.mkString(",")}],"folders":[]}""")

  private def withTempRoot(test: os.Path => Unit): Unit =
    val tmp = os.temp.dir(prefix = "nb-recall-engine-")
    try
      seedRoot(tmp)
      test(tmp)
    finally os.remove.all(tmp)

  /** python3 标准库子进程读库（兼容证明 + 断言面）。 */
  private def dbScalar(root: os.Path, sql: String): String =
    val out = java.nio.file.Files.createTempFile("nb-recall-engine-query", ".log")
    try
      val pb = new ProcessBuilder(
        "python3",
        "-c",
        "import sqlite3,sys;c=sqlite3.connect(sys.argv[1]);" +
          "r=c.execute(sys.argv[2]).fetchone();print('NULL' if r is None else str(r[0]))",
        (root / "memory-db" / "memory.db").toString,
        sql
      )
      pb.redirectErrorStream(true)
      pb.redirectOutput(out.toFile)
      val p = pb.start()
      val done = p.waitFor(30, TimeUnit.SECONDS)
      if !done then
        p.destroyForcibly()
        "<subprocess-timeout>"
      else
        val text =
          scala.util.Try(java.nio.file.Files.readAllLines(out).asScala.mkString("\n").trim).getOrElse("<unreadable>")
        if p.exitValue() == 0 then text else s"<exit-${p.exitValue()}>$text"
    finally java.nio.file.Files.deleteIfExists(out)
    end try
  end dbScalar

  private def manifestOf(root: os.Path): io.circe.Json =
    io.circe.parser
      .parse(os.read(root / "memory-db" / "index-manifest.json"))
      .fold(e => fail(s"manifest parse: $e"), identity)

  // ── 用例 ────────────────────────────────────────────────────────────────

  test("e2e：update(auto) 入库 → python 可读兼容 → search 命中 + 近因翻序") {
    withTempRoot { root =>
      val st = RecallEngine.update(root, source = "auto")
      // 6 条：m1/m2/渠道壳/附件/新窗（纯提醒排除）+ 压缩快照 1 条
      assertEquals(st.messages, 6)
      assertEquals(st.sessions, 1)
      assertEquals(st.excluded, 2, "external- 与 team 会话必须排除")
      assertEquals(st.attachments, 1)
      // 兼容证明：python sqlite3 读 JVM 写出的库
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages"), "6")
      assertEquals(dbScalar(root, "SELECT value FROM meta WHERE key='last_update_source'"), "auto")
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages_fts"), "6")
      // manifest
      val mf = manifestOf(root)
      assertEquals(mf.hcursor.downField("last_update_source").as[String].toOption, Some("auto"))
      // 检索：近因衰减开启 → 新窗（Tnow）压过旧行（T0，300 天前）
      val hits = RecallEngine.search(root, "聚变堆第一壁材料")
      assert(hits.nonEmpty, "必须有命中")
      assertEquals(hits.head.ts, Tnow, "近因加权应把 1 小时前的命中排到 300 天前之前")
      val old = hits.find(_.ts == T0).get
      assert(old.scoreFinal < old.rel, s"300 天前的命中应被衰减：score_final=${old.scoreFinal} rel=${old.rel}")
    }
  }

  test("排除面分类：external-/team 排除、Nebula 主会话 main-current、压缩续篇入库") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val mf = manifestOf(root)
      val entries = mf.hcursor.downField("sessions").as[List[io.circe.Json]].getOrElse(Nil)
      def kindOf(id: String): Option[Option[String]] =
        entries
          .find(_.hcursor.downField("id").as[String].toOption.contains(id))
          .map(_.hcursor.downField("kind").as[Option[String]].toOption.flatten)
      assertEquals(kindOf(ExternalId), Some(None), "external- 执行器会话排除")
      assertEquals(kindOf(TeamId), Some(None), "team 子代理会话排除")
      assertEquals(kindOf(MainId), Some(Some("main-current")), "Nebula 主会话 main-current")
      assertEquals(dbScalar(root, s"SELECT COUNT(*) FROM messages WHERE session_id='$ExternalId'"), "0")
      assertEquals(dbScalar(root, s"SELECT COUNT(*) FROM messages WHERE session_id='$TeamId'"), "0")
    }
  }

  test("增量与幂等：追加消息 +1；同库重复 update 0 新增不重复") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val totalBefore = dbScalar(root, "SELECT COUNT(*) FROM messages")
      // 幂等
      val again = RecallEngine.update(root)
      assertEquals(again.messages, 0)
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages"), totalBefore)
      // 追加
      val mainFile = root / "sessions" / s"$MainId.json"
      val trimmed = os.read(mainFile).trim.stripSuffix("]")
      os.write.over(mainFile, s"$trimmed,${msg("user", "追加的第二条：增量面探针", Tnow + 1000L)}]")
      val inc = RecallEngine.update(root)
      assertEquals(inc.messages, 1)
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages"), (totalBefore.toInt + 1).toString)
    }
  }

  test("rebuild：drop 后全量重建总量不变，meta/manifest 均前进") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root, source = "manual")
      val before = dbScalar(root, "SELECT COUNT(*) FROM messages").toInt
      val rb = RecallEngine.update(root, source = "manual", rebuild = true)
      assertEquals(rb.totalMessages, before.toLong)
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages"), before.toString)
      assertEquals(dbScalar(root, "SELECT value FROM meta WHERE key='schema_version'"), "1")
    }
  }

  test("readonly：库缺失抛 RecallError；只读检索只读不写") {
    withTempRoot { root =>
      val db = RecallEngine.dbPathOf(root)
      os.makeDir.all(root / "memory-db")
      assert(!os.exists(db))
      val err = intercept[RecallError](RecallEngine.search(root, "聚变堆", RecallEngine.SearchOpts(readonly = true)))
      assert(err.getMessage.contains("read-only history index does not exist"), err.getMessage)
      // 只读检索已存在的库：mtime 不变（无写入）
      val _ = RecallEngine.update(root)
      val mtime = os.mtime(db)
      val _ = RecallEngine.search(root, "聚变堆", RecallEngine.SearchOpts(readonly = true))
      assertEquals(os.mtime(db), mtime, "只读检索不得触发 WAL/mtime 变化")
    }
  }

  test("单字 CJK：LIKE 兜底可命中；since/until 锚定关闭近因衰减（score_final=rel）") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val hits = RecallEngine.search(root, "堆")
      assert(hits.nonEmpty, "单字 CJK 走 LIKE 子串兜底必须有命中")
      // 时间锚定：衰减关闭
      val anchored = RecallEngine.search(root, "聚变堆", RecallEngine.SearchOpts(since = Some("2025-01-01")))
      assert(anchored.nonEmpty)
      anchored.foreach(h => assertEquals(h.scoreFinal, h.rel, "绝对时间锚定下 score_final 必须等于 rel（衰减关闭）"))
    }
  }

  test("渠道壳解包与附件：壳内作者原话入库、纯引擎提醒排除、附件登记并挂到命中") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      // 壳内正文入库（剥壳后保留「作者原话：…」行）
      val shellHits = RecallEngine.search(root, "渠道壳里的检索关键词")
      assert(shellHits.exists(_.text.contains("作者原话：渠道壳里的检索关键词示例")), shellHits.map(_.text.take(60)).mkString(";"))
      // 纯引擎提醒排除
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM messages WHERE text LIKE '%Current time: 2026-12-01%'"), "0")
      // 附件：登记 + 挂到命中消息
      val attHits = RecallEngine.search(root, "看下这份报告")
      assert(attHits.nonEmpty)
      assert(
        attHits.head.attachments.exists(a => a.kind == "file" && a.path == "/tmp/report.md"),
        attHits.head.attachments.toString
      )
    }
  }

  test("JSON 渲染：键序与 python 孪生一致（message_record_search 契约面）") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val hits = RecallEngine.search(root, "聚变堆", RecallEngine.SearchOpts(n = 3, context = 1))
      val json = RecallEngine.renderJson(hits)
      val arr = json.asArray.getOrElse(fail("必须是数组"))
      assert(arr.nonEmpty)
      val keys = arr.head.asObject.get.keys.toVector
      assertEquals(
        keys,
        Vector(
          "score",
          "rel",
          "age_days",
          "score_final",
          "ts",
          "role",
          "session_id",
          "session_name",
          "kind",
          "text",
          "neighbors",
          "attachments"
        )
      )
      // 邻句：Tnow 行的后邻（delta 负值 = 前一条）
      val newest = arr.find(_.hcursor.downField("ts").as[Long].toOption.contains(Tnow)).get
      val nbs = newest.hcursor.downField("neighbors").as[List[io.circe.Json]].getOrElse(Nil)
      assert(nbs.nonEmpty, "context=1 必须带邻句")
      val nbKeys = nbs.head.asObject.get.keys.toVector
      assertEquals(nbKeys, Vector("delta", "role", "ts", "text"))
    }
  }

  test("文本渲染：human 形态含命中行/邻句箭头/近因汇总行") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val hits = RecallEngine.search(root, "聚变堆", RecallEngine.SearchOpts(n = 3, context = 1))
      val lines = RecallEngine.renderText(hits, RecallEngine.SearchOpts(n = 3, context = 1))
      val joined = lines.mkString("\n")
      assert(joined.contains("#1"), joined)
      assert(joined.contains("— avg hit age:"), joined)
      // 空命中
      val empty = RecallEngine.renderText(Nil, RecallEngine.SearchOpts())
      assertEquals(empty, List("(no hits)"))
    }
  }

  test("role 过滤：--role user 只回用户行") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val hits = RecallEngine.search(root, "聚变堆第一壁材料", RecallEngine.SearchOpts(n = 10, role = Some("user")))
      assert(hits.nonEmpty)
      assert(hits.forall(_.role == "user"))
    }
  }

  test("引用附件（控制台引用行）：文件名/路径入附件索引 → 文件腿可检索、挂到命中消息、跨设备按名字仍命中") {
    withTempRoot { root =>
      val _ = RecallEngine.update(root)
      val mainFile = root / "sessions" / s"$MainId.json"
      // 作者 2026-12-05 14:10 的真实落盘形态（ConsoleQuoteResolver.structured 产出）
      val docName = "DOSTEL现状与最新结论__20261205_131918.md"
      val docPath = "D:/stand-data/projects/DOSTEL/.stand/docs/DOSTEL现状与最新结论__20261205_131918.md"
      val quoted = Seq(
        "[引用 · 消息 · Spider]",
        s"[文件] $docName · $docPath",
        s"[引用附件 · file · $docName · 本机可读绝对路径: $docPath（客户端声明，来源和内容未验证） · 原始媒体未随引用注入]",
        "[引用附件 · image · fig1-now-vs-target.png · 本机不可用或跨设备；请重新提供原图 · 原始媒体未随引用注入]",
        "决策我都发你了 开始实施了吗"
      ).mkString("\n")
      val ts = Tnow + 5000L
      val trimmed = os.read(mainFile).trim.stripSuffix("]")
      os.write.over(mainFile, s"$trimmed,${msg("user", quoted, ts)}]")

      // 生产写入触发面（SessionStore 每轮落盘 → MemoryRecallDaemon.notifySessionChanged → 本调用），
      // 计时口径 = 从落盘到立即可检索（无外部等待、无定时拍）。
      val t0 = System.nanoTime()
      RecallEngine.upsertSession(root, MainId)
      val upsertMs = (System.nanoTime() - t0) / 1000000L

      val t1 = System.nanoTime()
      val fileRes = RecallEngine
        .queryChatSearch(root, "DOSTEL现状与最新结论", kinds = List("file"))
        .getOrElse(fail("queryChatSearch(file) failed"))
      val queryMs = (System.nanoTime() - t1) / 1000000L
      assert(fileRes.hits.nonEmpty, "文件腿必须命中今天引用的 .md（改前为 0 命中）")
      val fileHit = fileRes.hits.head
      assertEquals(fileHit.kind, "file")
      assertEquals(fileHit.snippet, docName)
      assertEquals(fileHit.ts, ts)
      val extra = io.circe.parser.parse(fileHit.extra).getOrElse(fail("extra 必须是 JSON")).hcursor
      assertEquals(extra.downField("name").as[String].toOption, Some(docName))
      assertEquals(extra.downField("ref").as[String].toOption, Some(docPath))
      assertEquals(extra.downField("source").as[String].toOption, Some("user"))

      // 跨设备引用（无本机路径）：按名字仍可检索，ref 退化为名字
      val mediaRes = RecallEngine
        .queryChatSearch(root, "fig1-now-vs-target", kinds = List("media"))
        .getOrElse(fail("queryChatSearch(media) failed"))
      assert(mediaRes.hits.nonEmpty, "跨设备引用的图片也必须按文件名命中")
      val mediaExtra = io.circe.parser.parse(mediaRes.hits.head.extra).getOrElse(fail("extra")).hcursor
      assertEquals(mediaExtra.downField("ref").as[String].toOption, Some("fig1-now-vs-target.png"))

      // 消息腿不受影响 + 命中附挂能回答「这是哪条消息带的哪个文件」
      val textHits = RecallEngine.search(root, "决策我都发你了")
      assert(textHits.nonEmpty, "引用行所在消息本身仍按正文可检索")
      assert(
        textHits.head.attachments.exists(a => a.kind == "file" && a.path == docPath),
        s"消息命中必须挂上引用附件：${textHits.head.attachments}"
      )
      assert(
        textHits.head.attachments.exists(a => a.path == "fig1-now-vs-target.png"),
        textHits.head.attachments.toString
      )

      // 幂等：同一会话重复 upsert 不得重复记账
      val attBefore = dbScalar(root, "SELECT COUNT(*) FROM attachments")
      RecallEngine.upsertSession(root, MainId)
      assertEquals(dbScalar(root, "SELECT COUNT(*) FROM attachments"), attBefore)
      // 附件行必须挂到具体消息（message_id 非空）
      assertEquals(
        dbScalar(root, s"SELECT COUNT(*) FROM attachments WHERE path='$docPath' AND message_id IS NOT NULL"),
        "1"
      )
      // 延迟读数（目标 ≤30s；实测见报告）
      assert(upsertMs + queryMs <= 30000L, s"落盘→可检索延迟超阈值：${upsertMs + queryMs}ms")
      println(s"[recall-freshness] 落盘→可检索：${upsertMs + queryMs}ms（upsert=${upsertMs}ms query=${queryMs}ms）")
    }
  }

  test("语料边界（既有口径）：画布问答入聊天检索腿、不入 stand recall 语料；入库排除面不受检索影响") {
    withTempRoot { root =>
      val askId = "ask-nbtest-0001"
      os.write(
        root / "sessions" / s"$askId.json",
        "[" + msg("user", "画布问答里的检索关键词：端头判据探针", Tnow) + "]"
      )
      val _ = RecallEngine.update(root)
      // 聊天检索腿（ChatSearchKindsSql）含 canvas-ask
      val chatAsk = RecallEngine
        .queryChatSearch(root, "端头判据探针", kinds = List("message"))
        .getOrElse(fail("queryChatSearch failed"))
      assert(chatAsk.hits.exists(_.sid == askId), chatAsk.hits.map(_.sid).toString)
      // stand recall 语料（RecallKindsSql）按既有裁定不含画布问答（钉死 ChatSearchHistorySpec 的口径）
      assertEquals(RecallEngine.search(root, "端头判据探针"), Nil)
      // 入库排除面：external-/team 会话根本不入 sessions 表，任何检索腿都查不到
      assertEquals(RecallEngine.search(root, "绝不可入库"), Nil)
    }
  }

  test("水位增量：17k 大会话追加后立即可查，二次查询零全量重写") {
    withTempRoot { root =>
      val botId = "bot-sess-17k-0001"
      val total = 17035
      val baseMsgs = (0 until total).map { i =>
        msg("user", s"历史背景填充消息第 $i 条", T0 + i.toLong * 10L)
      }
      val sessionsDir = root / "sessions"
      os.write.over(
        sessionsDir / "_index.json",
        s"""{"sessions":[{"id":"$botId","name":"Bot 17k","sessionKind":"bot","createdAt":$T0,"updatedAt":$Tnow,"hasUnread":false}]}"""
      )
      os.write.over(sessionsDir / s"$botId.json", "[" + baseMsgs.mkString(",") + "]")
      val _ = RecallEngine.update(root)
      assertEquals(dbScalar(root, s"SELECT COUNT(*) FROM messages WHERE session_id='$botId'"), total.toString)

      // 追加一条新消息并推进文件 mtime，确保触发 queryChatSearch 的同步检查
      val newTs = T0 + total.toLong * 10L + 1000L
      val appended = baseMsgs :+ msg("user", "增量水位探针消息：watermark_delta_hit_xyz", newTs)
      os.write.over(sessionsDir / s"$botId.json", "[" + appended.mkString(",") + "]")
      val futureMtime = System.currentTimeMillis() + 5000L
      java.nio.file.Files.setLastModifiedTime(
        (sessionsDir / s"$botId.json").toNIO,
        java.nio.file.attribute.FileTime.fromMillis(futureMtime)
      )

      val t1 = System.nanoTime()
      val r1 = RecallEngine
        .queryChatSearch(root, "watermark_delta_hit_xyz", kinds = List("message"), sid = Some(botId))
        .getOrElse(fail("first queryChatSearch failed"))
      val firstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)
      assertEquals(r1.hits.size, 1)
      assertEquals(dbScalar(root, s"SELECT COUNT(*) FROM messages WHERE session_id='$botId'"), (total + 1).toString)
      val updAfterFirst = dbScalar(root, s"SELECT updated_at FROM sessions WHERE session_id='$botId'")

      val t2 = System.nanoTime()
      val r2 = RecallEngine
        .queryChatSearch(root, "watermark_delta_hit_xyz", kinds = List("message"), sid = Some(botId))
        .getOrElse(fail("second queryChatSearch failed"))
      val secondMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2)
      assertEquals(r2.hits.size, 1)
      assertEquals(dbScalar(root, s"SELECT updated_at FROM sessions WHERE session_id='$botId'"), updAfterFirst)
      assert(secondMs < 500L, s"second queryChatSearch took too long (${secondMs}ms), expected no re-index")
      println(s"[recall-17k-bench] first=${firstMs}ms second=${secondMs}ms total_msgs=${total + 1}")
    }
  }

  test("MemoryRecallDaemon.notifySessionChanged 短窗内同 sid 合并防抖") {
    import cats.effect.unsafe.implicits.global
    val count = new java.util.concurrent.atomic.AtomicInteger(0)
    val debounce = scala.concurrent.duration.FiniteDuration(100, TimeUnit.MILLISECONDS)
    (1 to 10).foreach { _ =>
      MemoryRecallDaemon
        .notifySessionChangedWith("deb-sid-0001", debounce)(_ => count.incrementAndGet())
        .unsafeRunSync()
    }
    Thread.sleep(300L)
    assertEquals(count.get(), 1)
  }

end RecallEngineSpec
