package nebflow.core.wiki

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import nebflow.shared.PathUtil

import scala.concurrent.duration.*

/**
 * #744-B multi-vault service spec — two fixture projects on a temp data root:
 *
 *   alpha  → docs/{a.md,b.md} + sub-vault docs/sub/docs/child.md
 *            a.md links [[b]] (in-vault) and [[sub/docs/child.md]] (cross-vault);
 *            child.md links [[a.md]] (cross-vault back to the root vault).
 *   beta   → no docs/ vault at all (missing-vault face).
 *
 * Pins: per-vault isolation (parent scans never absorb child docs), the vault
 * manifest, drill-in breadcrumbs, external-vs-broken classification, the
 * merged view's byte-compatible shape, and the `__user__` C-batch placeholder.
 */
class WikiServiceSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val tempRoot: os.Path = os.pwd / "target" / "test-wiki-service"
  private val originalRoot = PathUtil.dataRoot

  PathUtil.setDataRoot(tempRoot)
  os.remove.all(tempRoot)
  os.makeDir.all(tempRoot / "projects")

  private val alphaWs = tempRoot / "alpha-ws"
  private val betaWs = tempRoot / "beta-ws"

  os.makeDir.all(alphaWs / "docs" / "sub" / "docs")
  os.write.over(alphaWs / "docs" / "a.md", "# A\n\nSee [[b]] and [[sub/docs/child.md]] and [[GCR]] and [[DCL]].\n")
  os.write.over(alphaWs / "docs" / "b.md", "# B\n\nBack to [[a]].\n\nDCL — DOMContentLoaded 事件，本档词条样例。 ^term-dcl\n")

  os.write.over(
    alphaWs / "docs" / "glossary.md",
    """---
      |type: glossary
      |status: current
      |---
      |
      |# 词汇表
      |
      |GCR（银河宇宙线） — 来自银河系的高能粒子流，词条样例。 ^gcr
      |
      |重试风暴 — 失败触发重试、重试放大失败的反馈循环。 ^retry-storm
      |""".stripMargin
  )
  os.write.over(alphaWs / "docs" / "sub" / "docs" / "child.md", "# Child\n\nParent [[a.md]].\n")
  os.makeDir.all(betaWs)

  writeProject("alpha", alphaWs)
  writeProject("beta", betaWs)

  override def afterAll(): Unit = PathUtil.setDataRoot(originalRoot)

  private def writeProject(name: String, ws: os.Path): Unit =
    os.makeDir.all(tempRoot / "projects" / name)
    val w = ws.toString.replace("\\", "\\\\")
    os.write.over(
      tempRoot / "projects" / name / "project.json",
      s"""{"name":"$name","workspace":"$w","agentFile":"$w/AGENTS.md","createdAt":1}"""
    )

  /** Fresh instance per test — the TTL cache lives on the instance. */
  private def svc = new WikiService()

  private def str(json: io.circe.Json, field: String): Option[String] =
    json.hcursor.downField(field).as[String].toOption

  private def long(json: io.circe.Json, field: String): Option[Long] =
    json.hcursor.downField(field).as[Long].toOption

  test("remoteBytes rejects unsafe pointer paths before peer lookup or local access") {
    val svc = new WikiService()
    val unsafe =
      List("", "/workspace/../secret", "/workspace/%2e%2e/secret", "/workspace\\\\secret", "/workspace/%00secret")
    unsafe
      .traverse(path => svc.remoteBytes("device-A", path))
      .map { results =>
        assert(results.forall(_.isLeft), s"unsafe pointers must fail closed: $results")
        results.foreach(result => assert(result.left.toOption.exists(_.nonEmpty)))
      }
      .flatMap { _ =>
        svc.remoteBytes("", "/workspace/a.png").map(result => assert(result.isLeft, "empty device must fail closed"))
      }
  }

  test("WS-1 merged view stays byte-compatible in shape and excludes sub-vault docs") {
    svc.graph().map { g =>
      val projects = g.hcursor.downField("projects").as[List[io.circe.Json]].getOrElse(Nil)
      assertEquals(projects.map(p => str(p, "name").get).sorted, List("alpha", "beta"))
      val alphaNodes = g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      val alphaDoc = alphaNodes.find(n => str(n, "rel").contains("a.md")).get
      assertEquals(alphaDoc.hcursor.downField("pointer").focus, Some(io.circe.Json.Null))
      // beta has no vault → stub project (legacy face preserved)
      val beta = projects.find(p => str(p, "name").contains("beta")).get
      assertEquals(beta.hcursor.get[Boolean]("stub").toOption, Some(true))
      // sub-vault isolation: child.md is NOT a real node of the merged graph
      val nodes = g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      val realRels = nodes
        .filterNot(n => n.hcursor.get[Boolean]("stub").toOption.contains(true))
        .flatMap(n => str(n, "rel"))
        .sorted
      assertEquals(realRels, List("a.md", "b.md", "glossary.md"))
    }
  }

  test("WS-2 project view: isolated root-vault graph + childVaults aggregates + cross-vault stats") {
    svc.graph(Some("alpha")).map { g =>
      assertEquals(g.hcursor.downField("view").downField("project").as[String].toOption, Some("alpha"))
      val crumbs = g.hcursor.downField("view").downField("breadcrumb").as[List[io.circe.Json]].getOrElse(Nil)
      assertEquals(crumbs.map(c => str(c, "name")), List(Some("alpha")))

      val nodes = g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      val realRels = nodes
        .filterNot(n => n.hcursor.get[Boolean]("stub").toOption.contains(true))
        .flatMap(n => str(n, "rel"))
        .sorted
      assertEquals(realRels, List("a.md", "b.md", "glossary.md")) // child.md isolated

      val children = g.hcursor.downField("childVaults").as[List[io.circe.Json]].getOrElse(Nil)
      assertEquals(children.map(c => str(c, "name")), List(Some("sub")))
      assertEquals(children.map(c => str(c, "rel")), List(Some("sub/docs")))
      assertEquals(children.flatMap(c => long(c, "docCount")), List(1L))

      // stats: a→b, b→a, a→glossary ([[GCR]] term edge), a→b ([[DCL]] term edge) in-vault;
      // a→sub/docs/child.md external
      val stats = g.hcursor.downField("stats")
      assertEquals(stats.downField("docs").as[Long].toOption, Some(3L))
      assertEquals(stats.downField("edges").as[Long].toOption, Some(4L))
      assertEquals(stats.downField("crossVault").as[Long].toOption, Some(1L))
      assertEquals(stats.downField("unresolved").as[Long].toOption, Some(0L))
      // 词条引用批: each doc node embeds its declared terms[]; the [[GCR]] edge
      // resolves to the glossary term's doc+anchor (no phantom gcr.md node)
      val glossTerms = nodes
        .find(n => str(n, "rel").contains("glossary.md"))
        .get
        .hcursor
        .downField("terms")
        .as[List[io.circe.Json]]
        .toOption
        .getOrElse(Nil)
      assertEquals(glossTerms.map(_.hcursor.downField("name").as[String].toOption.get), List("GCR（银河宇宙线）", "重试风暴"))
      val gcrEdge = g.hcursor
        .downField("edges")
        .as[List[io.circe.Json]]
        .getOrElse(Nil)
        .find(e => str(e, "from").exists(_.endsWith(":a.md")) && str(e, "to").exists(_.endsWith(":glossary.md")))
      assertEquals(gcrEdge.flatMap(e => str(e, "anchor")), Some("#^gcr"))
      // the external placeholder rides the nodes with external=true
      val ext = nodes.filter(n => n.hcursor.get[Boolean]("external").toOption.contains(true))
      assertEquals(ext.flatMap(n => str(n, "rel")), List("sub/docs/child.md"))
    }
  }

  test("WS-3 drill-in: sub-vault view has its own graph, breadcrumb back, external parent link") {
    svc.graph(Some("alpha"), Some("sub/docs")).map { g =>
      assertEquals(g.hcursor.downField("view").downField("vault").as[String].toOption, Some("sub/docs"))
      val crumbs = g.hcursor.downField("view").downField("breadcrumb").as[List[io.circe.Json]].getOrElse(Nil)
      assertEquals(
        crumbs.map(c => (str(c, "name"), str(c, "vault"))),
        List((Some("alpha"), Some("docs")), (Some("sub"), Some("sub/docs")))
      )

      val nodes = g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      val realRels = nodes
        .filterNot(n => n.hcursor.get[Boolean]("stub").toOption.contains(true))
        .flatMap(n => str(n, "rel"))
        .sorted
      assertEquals(realRels, List("child.md"))
      val ext = nodes.filter(n => n.hcursor.get[Boolean]("external").toOption.contains(true))
      assertEquals(ext.flatMap(n => str(n, "rel")), List("a.md"))

      val stats = g.hcursor.downField("stats")
      assertEquals(stats.downField("docs").as[Long].toOption, Some(1L))
      assertEquals(stats.downField("crossVault").as[Long].toOption, Some(1L))
      assertEquals(stats.downField("unresolved").as[Long].toOption, Some(0L))
      assertEquals(g.hcursor.downField("childVaults").as[List[io.circe.Json]].getOrElse(Nil), Nil)
    }
  }

  test("WS-4 missing faces: unknown project, unsafe vault rel, vault-less project") {
    svc.graph(Some("nope")).map { g =>
      assertEquals(str(g, "error"), Some("project 'nope' not found"))
    } *>
      svc.graph(Some("alpha"), Some("../escape")).map { g =>
        assertEquals(str(g, "error"), Some("invalid vault path '../escape'"))
      } *>
      svc.graph(Some("beta")).map { g =>
        assert(str(g, "error").exists(_.contains("not found")))
      }
  }

  test("WS-5 __user__ is the reserved C-batch placeholder (empty view, no error)") {
    svc.graph(Some("__user__")).map { g =>
      assertEquals(str(g, "error"), None)
      assertEquals(g.hcursor.downField("reserved").as[Boolean].toOption, Some(true))
      assertEquals(g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil), Nil)
      assertEquals(g.hcursor.downField("stats").downField("docs").as[Long].toOption, Some(0L))
    }
  }

  private def termOf(json: io.circe.Json): io.circe.Json =
    json.hcursor.downField("term").as[io.circe.Json].toOption.get

  test("WS-7 term lookup API: glossary hit, paren alias, doc-intro hit, scoping, 404 face") {
    // blank name → Left (the route answers 400 before this, the service keeps its own guard)
    svc.term("", None).map {
      case Left(_) => ()
      case other => fail(s"expected Left, got $other")
    } *>
      // glossary term resolves with definition + location anchor
      svc.term("GCR", None).map {
        case Right(json) =>
          assertEquals(json.hcursor.get[Boolean]("resolved").toOption, Some(true))
          val t = termOf(json)
          assertEquals(str(t, "source"), Some("glossary"))
          assertEquals(str(t, "rel"), Some("glossary.md"))
          assertEquals(str(t, "anchor"), Some("#^gcr"))
          assert(str(t, "definition").exists(_.startsWith("GCR（银河宇宙线）")))
        case other => fail(s"expected Right, got $other")
      } *>
      // paren-inner alias key hits, scoped to the project
      svc.term("银河宇宙线", Some("alpha")).map {
        case Right(json) => assertEquals(str(termOf(json), "anchor"), Some("#^gcr"))
        case other => fail(s"expected Right, got $other")
      } *>
      // doc-intro term, case-insensitive name
      svc.term("dcl", Some("alpha")).map {
        case Right(json) =>
          val t = termOf(json)
          assertEquals(str(t, "source"), Some("doc"))
          assertEquals(str(t, "rel"), Some("b.md"))
          assertEquals(str(t, "anchor"), Some("#^term-dcl"))
        case other => fail(s"expected Right, got $other")
      } *>
      // unregistered name → Left (route answers 404)
      svc.term("不存在的词", Some("alpha")).map {
        case Left(err) => assert(err.contains("not registered"))
        case other => fail(s"expected Left, got $other")
      }
  }

  test("WS-9 term 同闸（第三批）：非 md/html 宿主文档不做词条消解，md/html 照常（零回归）") {
    // 非白名单宿主：直接 Left + 统一拒绝措辞（走 WikiRoutes 的 400 通道，不静默）。
    svc.term("GCR", None, Some("/vault/notes.txt")).map {
      case Left(err) =>
        assert(err.startsWith(MdHtmlGate.RejectPrefix), clue(err))
        assert(err.contains("ext=.txt"), clue(err))
      case other => fail(s"expected Left, got $other")
    } *>
      // .pdf / 无扩展名同样被拒。
      svc.term("GCR", Some("alpha"), Some("/vault/paper.pdf")).map {
        case Left(err) => assert(err.contains("ext=.pdf"), clue(err))
        case other => fail(s"expected Left, got $other")
      } *>
      svc.term("GCR", Some("alpha"), Some("/vault/noext")).map {
        case Left(err) => assert(err.contains("ext=<none>"), clue(err))
        case other => fail(s"expected Left, got $other")
      } *>
      // 大小写 + query/锚点归一后照常消解（与 ask 侧同一单点）。
      svc.term("GCR", Some("alpha"), Some("/vault/a.MD?tab=1#^gcr")).map {
        case Right(json) => assertEquals(str(termOf(json), "anchor"), Some("#^gcr"))
        case other => fail(s"expected Right, got $other")
      } *>
      // 不带 doc（纯注册表查询）不受闸影响——既有 wiki-graph 面零回归。
      svc.term("GCR", None).map {
        case Right(json) => assertEquals(str(termOf(json), "source"), Some("glossary"))
        case other => fail(s"expected Right, got $other")
      }
  }

  test("WS-8 ambiguity ruling: same-name doc-intro terms in two docs → resolved:false + candidates") {
    // fixture write scoped to this last test: c.md declares its own DCL intro term
    os.write.over(alphaWs / "docs" / "c.md", "# C\n\nDCL — C 档自己的 DCL 词条。 ^term-dcl\n")
    svc.term("DCL", Some("alpha")).map {
      case Right(json) =>
        assertEquals(json.hcursor.get[Boolean]("resolved").toOption, Some(false))
        assertEquals(json.hcursor.get[Boolean]("ambiguous").toOption, Some(true))
        val candidates = json.hcursor.downField("candidates").as[List[io.circe.Json]].getOrElse(Nil)
        assertEquals(candidates.flatMap(c => str(c, "rel")).sorted, List("b.md", "c.md"))
      case other => fail(s"expected Right, got $other")
    }
  }

  test("WS-9 落位单源（作者令 2026-11-03）：注册目录 .stand/docs 有文档即为该项目的 vault") {
    // beta 原本无 vault（legacy stub 面）——本测试把它的 vault 建在**注册目录**，
    // 断言图谱读的是新落位而非 workspace（alpha 仍留在 workspace docs/ = 未迁移回落面，
    // 由既有 WS-* 各条持续覆盖）。
    val betaLedger = tempRoot / "projects" / "beta" / ".stand" / "docs"
    os.makeDir.all(betaLedger)
    os.write.over(betaLedger / "ledger-note.md", "# Ledger note\n\nSee [[alpha-note]].\n")
    os.write.over(betaLedger / "alpha-note.md", "# Alpha note\n\nBack to [[ledger-note]].\n")
    svc.graph(Some("beta")).map { g =>
      val nodes = g.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      val rels = nodes.flatMap(n => str(n, "rel")).filter(_.endsWith(".md")).sorted
      assertEquals(rels, List("alpha-note.md", "ledger-note.md"), "注册目录 vault 被识别为 beta 的文档库")
      assert(
        str(g.hcursor.downField("view").as[io.circe.Json].getOrElse(io.circe.Json.Null), "id").isDefined ||
          g.hcursor.downField("stats").downField("docs").as[Long].toOption.contains(2L),
        "beta 不再是 stub 项目（docs 计数 = 2）"
      )
      // 反向断言：vault 根 = 注册目录（不是 workspace/docs）
      assertEquals(nebflow.core.project.ProjectStore.ledgerDocsDir("beta"), betaLedger)
    }
  }

  // ── canvas-popup-unify 批 ④：文档元数据端点（点击说明弹窗的数据腿）──
  test("WS-DOC-META: doc metadata read order (frontmatter → marker → none) + path resolution") {
    // 夹具只在这条测试的生命周期内存在：测试结束即删，图谱断言（WS-1/WS-2）不受污染。
    val fmDoc = alphaWs / "docs" / "meta-frontmatter.md"
    val mkDoc = alphaWs / "docs" / "meta-marker.md"
    // 落位形态（`<project>/.stand/docs/<rel>`）另用一个临时项目 gamma：
    // alpha 的文档库是 workspace/docs（无 `.stand` 段），路径形态在它身上不存在。
    val gammaRoot = tempRoot / "projects" / "gamma"
    val gammaDoc = gammaRoot / ".stand" / "docs" / "meta-ledger.md"
    os.write.over(
      fmDoc,
      """---
        |type: audit
        |status: accepted
        |tags: [canvas, popup, unify]
        |summary: 本批把 canvas 文件说明弹窗与词条弹窗收敛到同一套表面令牌。
        |---
        |
        |# 元数据端点样例
        |
        |正文。
        |""".stripMargin
    )
    os.write.over(
      mkDoc,
      """---
        |type: research-log
        |---
        |
        |# 旧文档样例
        |
        |<!-- reader-summary -->
        |
        |旧文档的读者提要在正文标记之后，整段一起读。
        |""".stripMargin
    )
    os.makeDir.all(gammaRoot)
    os.write.over(
      gammaRoot / "project.json",
      s"""{"name":"gamma","workspace":"${alphaWs.toString.replace("\\", "\\\\")}","agentFile":"","createdAt":1}"""
    )
    os.makeDir.all(gammaDoc / os.up)
    os.write.over(
      gammaDoc,
      """---
        |type: note
        |summary: 注册目录 vault 的文档元数据按路径形态读取，不需要显式项目参数。
        |---
        |
        |# 路径形态样例
        |""".stripMargin
    )
    // ⚠ 清理必须挂在 IO 上（`.guarantee`），不能写成 try/finally —— CatsEffectSuite 的
    // 测试体只**构造** IO，effect 在套件运行时才执行；try/finally 会在 effect 开跑前
    // 就把夹具删掉（本批实测：弹窗读到 available:false 的假红灯）。
    (for
      fm <- svc.docMeta(Some("alpha"), Some("meta-frontmatter.md"), None)
      mk <- svc.docMeta(None, None, Some(gammaDoc.toString)) // 走路径形态的档
      mkRel <- svc.docMeta(Some("alpha"), Some("meta-marker.md"), None)
      none0 <- svc.docMeta(Some("alpha"), Some("a.md"), None)
      outside <- svc.docMeta(None, None, Some("/tmp/not-a-vault/x.md"))
    yield
      val fmj = fm.toOption.get
      assert(
        fmj.hcursor.get[String]("summarySource").toOption.contains("frontmatter"),
        s"payload=${fmj.spaces2} file=$fmDoc"
      )
      assertEquals(fmj.hcursor.get[String]("type").toOption, Some("audit"))
      assertEquals(fmj.hcursor.get[String]("status").toOption, Some("accepted"))
      assertEquals(fmj.hcursor.get[List[String]]("tags").toOption, Some(List("canvas", "popup", "unify")))
      assert(fmj.hcursor.get[String]("summary").toOption.exists(_.startsWith("本批把 canvas")))
      assert(fmj.hcursor.get[String]("updated").toOption.isDefined)

      // 路径形态（绝对落位）也认：gamma 的注册目录 vault
      val mkj = mk.toOption.get
      assertEquals(mkj.hcursor.get[String]("project").toOption, Some("gamma"))
      assertEquals(mkj.hcursor.get[String]("summarySource").toOption, Some("frontmatter"))

      // 旧文档：正文标记 + 完整段落
      val mkRelJ = mkRel.toOption.get
      assertEquals(mkRelJ.hcursor.get[String]("summarySource").toOption, Some("marker"))

      // 无提要 = summary:null + source none（显示层据此给可读空态，不画空白）
      val nj = none0.toOption.get
      assertEquals(nj.hcursor.get[String]("summarySource").toOption, Some("none"))
      assertEquals(nj.hcursor.get[Option[String]]("summary").toOption.flatten, None)
      assertEquals(nj.hcursor.get[Boolean]("available").toOption, Some(true))

      // vault 外的路径 ⇒ 明确报错，不猜
      assert(outside.isLeft)
    ).guarantee(IO {
      os.remove(fmDoc)
      os.remove(mkDoc)
      os.remove.all(gammaRoot)
    })
  }

  test(
    "createTerm auto-initializes vault, writes GLOSSARY.md, enforces 100-char limit, deduplicates idempotently, and invalidates graph cache"
  ) {
    val s = svc
    val betaVault = tempRoot / "projects" / "beta" / ".stand" / "docs"
    val term100 = "x" * 100
    val term101 = "x" * 101
    (for
      // Pre-warm graph cache on beta (no vault / no GLOSSARY.md yet)
      g0 <- s.graph(Some("beta"))
      _ = assert(
        !g0.hcursor
          .downField("nodes")
          .as[List[io.circe.Json]]
          .getOrElse(Nil)
          .exists(n => str(n, "rel").contains("GLOSSARY.md"))
      )

      // 101 chars -> TooLong, not written
      tooLong <- s.createTerm("beta", term101, "Should not be written")
      _ = assert(tooLong == Left(WikiService.CreateTermError.TooLong(101, 100)))
      _ = assert(!os.exists(betaVault / "GLOSSARY.md"))

      // 100 chars -> allowed and auto-initializes vault
      ok100 <- s.createTerm("beta", term100, "Exact boundary term")
      _ = assertEquals(ok100.toOption.flatMap(_.hcursor.downField("created").as[Boolean].toOption), Some(true))

      // Normal ASCII + CJK term creation
      res1 <- s.createTerm("beta", "Context Fence", "Encapsulates selected text and surrounding context.\nSecond line.")
      j1 = res1.toOption.get
      _ = assertEquals(j1.hcursor.downField("created").as[Boolean].toOption, Some(true))
      _ = assertEquals(j1.hcursor.downField("existed").as[Boolean].toOption, Some(false))
      _ = assertEquals(j1.hcursor.downField("term").downField("slug").as[String].toOption, Some("context-fence"))
      _ = assertEquals(j1.hcursor.downField("term").downField("rel").as[String].toOption, Some("GLOSSARY.md"))

      // Case-insensitive idempotent duplicate skip
      dup <- s.createTerm("beta", "context fence", "Another definition")
      dj = dup.toOption.get
      _ = assertEquals(dj.hcursor.downField("created").as[Boolean].toOption, Some(false))
      _ = assertEquals(dj.hcursor.downField("existed").as[Boolean].toOption, Some(true))
      _ = assertEquals(dj.hcursor.downField("term").downField("name").as[String].toOption, Some("Context Fence"))

      // Verify GLOSSARY.md is parseable by WikiIndex
      raw = os.read(betaVault / "GLOSSARY.md")
      parsed = WikiIndex.parseDoc("GLOSSARY.md", raw)
      parsedTerms = WikiIndex.termsOf("GLOSSARY.md", parsed)
      _ = assert(parsedTerms.exists(_.name == "Context Fence"), s"parsedTerms=$parsedTerms")
      _ = assert(parsedTerms.exists(_.anchor == "#^term-context-fence"))

      // Verify WikiService.graph immediately sees the new term (cache invalidated)
      g1 <- s.graph(Some("beta"))
      nodes = g1.hcursor.downField("nodes").as[List[io.circe.Json]].getOrElse(Nil)
      glossaryNode = nodes.find(n => str(n, "rel").contains("GLOSSARY.md"))
      _ = assert(glossaryNode.isDefined, s"GLOSSARY.md node missing in graph: ${g1.spaces2}")
      graphTerms = glossaryNode.get.hcursor.downField("terms").as[List[io.circe.Json]].getOrElse(Nil)
      _ = assert(graphTerms.exists(t => str(t, "name").contains("Context Fence")), s"graphTerms=$graphTerms")
    yield ()).guarantee(IO {
      os.remove.all(tempRoot / "projects" / "beta" / ".stand")
    })
  }

end WikiServiceSpec
