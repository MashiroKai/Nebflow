package nebflow.cli

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.ask.AskBashGuard
import nebflow.core.wiki.TermDb
import nebflow.shared.PathUtil

import java.sql.DriverManager

class MigratedCliCommandsSpec extends FunSuite:

  private def withTempRoot[A](f: os.Path => A): A =
    val dir = os.temp.dir(prefix = "migrated-cli-spec-")
    val prev = PathUtil.dataRoot
    PathUtil.setDataRoot(dir)
    try f(dir)
    finally
      PathUtil.setDataRoot(prev)
      os.remove.all(dir)

  test("messages, terms, and profile are registered in CommandRegistry and CliRouter.OfflineCommands"):
    for cmd <- List("messages", "terms", "profile") do
      assert(CommandRegistry.get(cmd).isDefined, s"CommandRegistry missing '$cmd'")
      assert(CliRouter.isOfflineCommand(cmd), s"CliRouter.OfflineCommands missing '$cmd'")

  test("stand messages queries retained sessions and supports filters + json"):
    withTempRoot { root =>
      val sessions = root / "sessions"
      os.makeDir.all(sessions)
      os.write(
        sessions / "_index.json",
        """{"sessions":[{"id":"w1","name":"Nebula","meta":{"bridges":{"wechat":{}}}}]}"""
      )
      os.write(
        sessions / "w1.ui.json",
        """[
          |  {"role":"user","sender":"kai","timestamp":1700000001000,"text":"planning meeting at 3pm"},
          |  {"role":"ai","sender":"assistant","timestamp":1700000002000,"text":"secret password=123456"},
          |  {"role":"agent","agentId":"worker-1","timestamp":1700000003000,"text":"unrelated note"}
          |]""".stripMargin
      )

      val sub = MessagesCommand.subcommands.head
      val ctx = CliContext(
        args = Map("window" -> "Nebula", "channel" -> "wechat", "keyword" -> "planning"),
        positionalArgs = Nil,
        json = true,
        quiet = false,
        client = None,
        configDir = root
      )
      sub.run(ctx).unsafeRunSync() match
        case CliResult.Json(j) =>
          val arr = j.asArray.getOrElse(fail("expected JSON array"))
          assertEquals(arr.size, 1)
          assertEquals(arr.head.hcursor.downField("sender").as[String], Right("kai"))
        case other => fail(s"unexpected result: $other")

      // Invalid since > until returns error
      val badCtx = ctx.copy(args = Map("since" -> "2000", "until" -> "1000"))
      sub.run(badCtx).unsafeRunSync() match
        case CliResult.Error(msg, _) => assert(msg.contains("--since"))
        case other => fail(s"expected Error, got $other")
    }

  test("stand terms list/show/doc/refs/stats work against terms.db and fail closed with exit 3 when missing"):
    withTempRoot { root =>
      val dbPath = root / TermDb.DbDirName / TermDb.DbFileName
      os.makeDir.all(dbPath / os.up)
      val conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString)
      try
        val st = conn.createStatement()
        st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        st.execute(
          "CREATE TABLE documents (id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, rel TEXT NOT NULL, abs_path TEXT NOT NULL, title TEXT NOT NULL DEFAULT '', doc_type TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT '', mtime REAL NOT NULL DEFAULT 0, size INTEGER NOT NULL DEFAULT 0, UNIQUE(project, rel))"
        )
        st.execute(
          "CREATE TABLE terms (id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL, anchor TEXT NOT NULL DEFAULT '', line INTEGER NOT NULL DEFAULT 0, end_line INTEGER NOT NULL DEFAULT 0, definition TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT 'glossary', updated_at TEXT NOT NULL DEFAULT '', UNIQUE(doc_id, anchor))"
        )
        st.execute(
          "CREATE TABLE term_aliases (term_id INTEGER NOT NULL, alias TEXT NOT NULL, alias_key TEXT NOT NULL, PRIMARY KEY(term_id, alias_key))"
        )
        st.execute(
          "CREATE TABLE term_tags (term_id INTEGER NOT NULL, facet TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(term_id, facet, value))"
        )
        st.execute(
          "CREATE TABLE term_refs (id INTEGER PRIMARY KEY AUTOINCREMENT, from_rel TEXT NOT NULL, line INTEGER NOT NULL DEFAULT 0, raw TEXT NOT NULL, term_id INTEGER, resolved INTEGER NOT NULL DEFAULT 0)"
        )
        st.execute("INSERT INTO meta VALUES ('schema_version', '1'), ('last_rebuild', '2026-12-10T00:00:00Z')")
        st.execute(
          "INSERT INTO documents(id, project, rel, abs_path, title, doc_type, status) VALUES (1, 'stand', 'arch.md', '/tmp/arch.md', 'Architecture', 'design', 'active')"
        )
        st.execute(
          "INSERT INTO terms(id, doc_id, name, name_key, anchor, line, end_line, definition, source) VALUES (1, 1, 'Flow Map', 'flow map', 'flow-map', 10, 12, 'Directed task graph', 'glossary')"
        )
        st.execute("INSERT INTO term_tags VALUES (1, 'project', 'stand')")
        st.execute(
          "INSERT INTO term_refs(from_rel, line, raw, term_id, resolved) VALUES ('arch.md', 20, 'Flow Map', 1, 1)"
        )
        st.close()
      finally conn.close()

      def runSub(name: String, args: Map[String, String] = Map.empty, pos: List[String] = Nil, json: Boolean = false) =
        val sub = TermsCommand.subcommands.find(_.name == name).get
        sub.run(CliContext(args, pos, json, quiet = false, client = None, configDir = root)).unsafeRunSync()

      runSub("list", json = true) match
        case CliResult.Json(j) => assertEquals(j.hcursor.downField("count").as[Int], Right(1))
        case other => fail(s"list failed: $other")

      runSub("show", pos = List("Flow Map")) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("Directed task graph")))
        case other => fail(s"show failed: $other")

      runSub("doc", pos = List("arch.md")) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("Flow Map")))
        case other => fail(s"doc failed: $other")

      runSub("refs", pos = List("Flow Map")) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("arch.md:20")))
        case other => fail(s"refs failed: $other")

      runSub("stats", json = true) match
        case CliResult.Json(j) => assertEquals(j.hcursor.downField("totals").downField("terms").as[Int], Right(1))
        case other => fail(s"stats failed: $other")

      // Missing DB returns exit code 3
      runSub("stats", args = Map("db" -> (root / "missing.db").toString)) match
        case CliResult.Error(_, code) => assertEquals(code, 3)
        case other => fail(s"expected exit 3, got $other")
    }

  test("stand profile list/get/match/evidence/calibrate/decide/check work end-to-end"):
    withTempRoot { root =>
      val pdb = root / "profile-db"
      os.makeDir.all(pdb / "kai")
      os.write(pdb / "INDEX.md", "- kai.K1 -> kai/K1-style.md\n")
      os.write(pdb / "CODES.md", "| kai.K1.style | compact | verbose |\n")
      os.write(
        pdb / "kai" / "K1-style.md",
        """---
          |dim: kai.K1
          |name: 视觉风格
          |updated_at: 2026-12-01T10:00:00+08:00
          |encoding: enum
          |update_mechanism: explicit
          |fields:
          |  style:
          |    value: compact
          |    certificate: supported
          |    confidence: medium
          |    source: inferred
          |    evidence: D-000 quote:「compact」
          |---
          |## 待裁定观测
          |- 2026-12-09 [supported] prefers dark — quote:「use dark mode」 ptr:sess-1
          |""".stripMargin
      )

      def runSub(name: String, args: Map[String, String] = Map.empty, pos: List[String] = Nil, json: Boolean = false) =
        val sub = ProfileCommand.subcommands.find(_.name == name).get
        sub.run(CliContext(args, pos, json, quiet = false, client = None, configDir = root)).unsafeRunSync()

      runSub("list", json = true) match
        case CliResult.Json(j) => assertEquals(j.asArray.map(_.size), Some(1))
        case other => fail(s"list failed: $other")

      runSub("get", args = Map("field" -> "style"), pos = List("kai.K1")) match
        case CliResult.Text(lines) => assertEquals(lines, List("compact"))
        case other => fail(s"get failed: $other")

      runSub("match", pos = List("compact")) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("kai.K1.style = compact")))
        case other => fail(s"match failed: $other")

      runSub("evidence", pos = List("kai.K1.style")) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("D-000")))
        case other => fail(s"evidence failed: $other")

      runSub("calibrate", json = true) match
        case CliResult.Json(j) => assertEquals(j.asArray.map(_.size), Some(1))
        case other => fail(s"calibrate failed: $other")

      // Negative control: inferred + verified must be rejected
      runSub(
        "decide",
        args = Map(
          "dim" -> "kai.K1",
          "field" -> "style",
          "value" -> "verbose",
          "quote" -> "be verbose",
          "source" -> "inferred",
          "certificate" -> "verified"
        )
      ) match
        case CliResult.Error(msg, _) => assert(msg.contains("supported"))
        case other => fail(s"expected inferred+verified error, got $other")

      // Valid decide allocates D-001 and updates field
      runSub(
        "decide",
        args = Map(
          "dim" -> "kai.K1",
          "field" -> "style",
          "value" -> "verbose",
          "quote" -> "be verbose",
          "source" -> "explicit",
          "confidence" -> "high",
          "certificate" -> "verified"
        )
      ) match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("D-001")))
        case other => fail(s"decide failed: $other")

      runSub("check") match
        case CliResult.Text(lines) => assert(lines.exists(_.contains("0 个问题")))
        case other => fail(s"check failed: $other")
    }

  test("AskBashGuard allows native stand recall and stand messages, refuses arbitrary stand subcommands"):
    assert(AskBashGuard.validate("stand recall --readonly planning").isRight)
    assert(AskBashGuard.validate("stand messages --window Nebula").isRight)
    assert(AskBashGuard.validate("stand secrets list").isLeft)

end MigratedCliCommandsSpec
