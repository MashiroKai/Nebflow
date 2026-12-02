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
 * 隔离纪律：每用例临时数据根，绝不触真 ~/.stand；兼容证明 = python3 标准库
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
end RecallEngineSpec
