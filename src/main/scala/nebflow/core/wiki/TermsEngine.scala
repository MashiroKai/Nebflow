package nebflow.core.wiki

import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, parser}

import java.sql.{Connection, DriverManager, PreparedStatement, Statement}
import java.time.Instant

import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/**
 * `stand terms` 引擎（原生迁移自 `tools/stand-terms`）：
 * 复用 [[TermDb]] 的 schema 常量、路径口径与归一口径（`cleanName` / `nameKey` / `tagValue`），
 * 提供 `rebuild` / `list` / `show` / `doc` / `refs` / `stats` 六项操作。
 */
object TermsEngine:

  final class TermsError(message: String, val exitCode: Int = 1) extends RuntimeException(message)

  final case class RebuildStats(
    vaults: Int,
    documents: Int,
    terms: Int,
    aliases: Int,
    tags: Int,
    refs: Int,
    dbPath: String,
    skippedVaults: List[String] = Nil,
    warnings: List[String] = Nil
  ):

    def asJson: Json = Json.obj(
      "vaults" -> vaults.asJson,
      "documents" -> documents.asJson,
      "terms" -> terms.asJson,
      "aliases" -> aliases.asJson,
      "tags" -> tags.asJson,
      "refs" -> refs.asJson,
      "db_path" -> dbPath.asJson,
      "skipped_vaults" -> skippedVaults.asJson,
      "warnings" -> warnings.asJson
    )

  final case class DocTermsResult(
    project: String,
    rel: String,
    absPath: String,
    title: String,
    docType: String,
    status: String,
    terms: List[TermRecord]
  ):

    def asJson: Json = Json.obj(
      "project" -> project.asJson,
      "rel" -> rel.asJson,
      "abs_path" -> absPath.asJson,
      "title" -> title.asJson,
      "doc_type" -> docType.asJson,
      "status" -> status.asJson,
      "count" -> terms.size.asJson,
      "terms" -> Json.arr(terms.map(_.asJson)*)
    )

  final case class ExtendedStats(
    base: TermDbStats,
    bySource: List[(String, Int)],
    byProjectTag: List[(String, Int)],
    byTopicTag: List[(String, Int)]
  ):

    def asJson: Json = Json.obj(
      "db_path" -> base.dbPath.asJson,
      "schema_version" -> base.schemaVersion.asJson,
      "last_rebuild" -> base.lastRebuild.asJson,
      "totals" -> Json.obj(
        "documents" -> base.documents.asJson,
        "terms" -> base.terms.asJson,
        "aliases" -> base.aliases.asJson,
        "tags" -> base.tags.asJson,
        "refs" -> base.refs.asJson,
        "refs_resolved" -> base.refsResolved.asJson
      ),
      "projects" -> Json.obj(base.projects.map { case (k, v) => k -> v.asJson }*),
      "by_source" -> Json.obj(bySource.map { case (k, v) => k -> v.asJson }*),
      "by_project_tag" -> Json.obj(byProjectTag.map { case (k, v) => k -> v.asJson }*),
      "by_topic_tag" -> Json.obj(byTopicTag.map { case (k, v) => k -> v.asJson }*)
    )

  def resolveDbPath(dataRoot: os.Path, dbOverride: Option[String]): os.Path =
    dbOverride
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(os.Path(_, os.pwd))
      .orElse(sys.env.get(TermDb.EnvOverride).map(_.trim).filter(_.nonEmpty).map(os.Path(_, os.pwd)))
      .getOrElse(dataRoot / TermDb.DbDirName / TermDb.DbFileName)

  private val SchemaStatements: List[String] = List(
    """CREATE TABLE IF NOT EXISTS meta (
      |  key TEXT PRIMARY KEY,
      |  value TEXT NOT NULL
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS documents (
      |  id INTEGER PRIMARY KEY AUTOINCREMENT,
      |  project TEXT NOT NULL,
      |  rel TEXT NOT NULL,
      |  abs_path TEXT NOT NULL,
      |  title TEXT NOT NULL DEFAULT '',
      |  doc_type TEXT NOT NULL DEFAULT '',
      |  status TEXT NOT NULL DEFAULT '',
      |  mtime REAL NOT NULL DEFAULT 0,
      |  size INTEGER NOT NULL DEFAULT 0,
      |  UNIQUE(project, rel)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS terms (
      |  id INTEGER PRIMARY KEY AUTOINCREMENT,
      |  doc_id INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
      |  name TEXT NOT NULL,
      |  name_key TEXT NOT NULL,
      |  anchor TEXT NOT NULL DEFAULT '',
      |  line INTEGER NOT NULL DEFAULT 0,
      |  end_line INTEGER NOT NULL DEFAULT 0,
      |  definition TEXT NOT NULL DEFAULT '',
      |  source TEXT NOT NULL DEFAULT 'glossary',
      |  updated_at TEXT NOT NULL DEFAULT '',
      |  UNIQUE(doc_id, anchor)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS term_aliases (
      |  term_id INTEGER NOT NULL REFERENCES terms(id) ON DELETE CASCADE,
      |  alias TEXT NOT NULL,
      |  alias_key TEXT NOT NULL,
      |  PRIMARY KEY(term_id, alias_key)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS term_tags (
      |  term_id INTEGER NOT NULL REFERENCES terms(id) ON DELETE CASCADE,
      |  facet TEXT NOT NULL,
      |  value TEXT NOT NULL,
      |  PRIMARY KEY(term_id, facet, value)
      |)""".stripMargin,
    """CREATE TABLE IF NOT EXISTS term_refs (
      |  id INTEGER PRIMARY KEY AUTOINCREMENT,
      |  from_rel TEXT NOT NULL,
      |  line INTEGER NOT NULL DEFAULT 0,
      |  raw TEXT NOT NULL,
      |  term_id INTEGER REFERENCES terms(id) ON DELETE SET NULL,
      |  resolved INTEGER NOT NULL DEFAULT 0
      |)""".stripMargin,
    "CREATE INDEX IF NOT EXISTS idx_terms_name_key ON terms(name_key)",
    "CREATE INDEX IF NOT EXISTS idx_term_aliases_key ON term_aliases(alias_key)",
    "CREATE INDEX IF NOT EXISTS idx_term_tags_fv ON term_tags(facet, value)",
    "CREATE INDEX IF NOT EXISTS idx_term_refs_tid ON term_refs(term_id)",
    """CREATE VIEW IF NOT EXISTS v_term_summary AS
      |SELECT t.id, t.name, t.name_key, t.anchor, t.line, t.end_line, t.definition,
      |       t.source, t.updated_at, d.project, d.rel, d.abs_path, d.title, d.doc_type, d.status
      |  FROM terms t JOIN documents d ON d.id = t.doc_id""".stripMargin
  )

  private def ensureReadableDb(dbPath: os.Path): Unit =
    if !os.exists(dbPath) then
      throw TermsError(s"terms database not found: $dbPath (run `stand terms rebuild` first)", 3)
    var conn: Connection = null
    try
      val cfg = new org.sqlite.SQLiteConfig()
      cfg.setReadOnly(true)
      conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString, cfg.toProperties)
      val st = conn.createStatement()
      try
        val rs = st.executeQuery(s"SELECT value FROM meta WHERE key = '${TermDb.SchemaVersionKey}'")
        val ver = if rs.next() then rs.getString(1) else ""
        if !TermDb.SupportedSchemas.contains(ver) then
          throw TermsError(s"unsupported schema_version '$ver' in $dbPath", 3)
      finally st.close()
    catch
      case e: TermsError => throw e
      case NonFatal(e) => throw TermsError(s"failed to open terms database $dbPath: ${e.getMessage}", 3)
    finally
      if conn != null then
        try conn.close()
        catch case NonFatal(_) => ()

  private def findCheckWikiDocs(dataRoot: os.Path, scriptsOverride: Option[os.Path]): os.Path =
    val candidates = ListBuffer.empty[os.Path]
    scriptsOverride.foreach(d => candidates += d / "check_wiki_docs.py")
    sys.env.get("STAND_WIKI_DOCS_SCRIPTS").map(_.trim).filter(_.nonEmpty).foreach { d =>
      candidates += os.Path(d, os.pwd) / "check_wiki_docs.py"
    }
    candidates += dataRoot / "plugins" / "visual-report" / "skills" / "wiki-docs" / "scripts" / "check_wiki_docs.py"
    candidates += os.pwd / "src" / "main" / "resources" / "seed" / "plugins" / "visual-report" / "skills" / "wiki-docs" / "scripts" / "check_wiki_docs.py"

    candidates
      .find { p =>
        os.isFile(p) && (try os.read(p).contains("--dump-terms")
        catch case NonFatal(_) => false)
      }
      .getOrElse(
        throw TermsError(
          "check_wiki_docs.py (with --dump-terms) not found; pass --scripts DIR or set STAND_WIKI_DOCS_SCRIPTS",
          4
        )
      )

  private def discoverVaults(
    dataRoot: os.Path,
    project: Option[String],
    rootVault: Option[os.Path]
  ): List[(String, os.Path)] =
    rootVault match
      case Some(v) =>
        if !os.isDir(v) then throw TermsError(s"vault directory not found: $v", 2)
        val projName = project.getOrElse {
          val parent = v / os.up
          if parent.last == ".stand" then (parent / os.up).last else v.last
        }
        List(projName -> v)
      case None =>
        val projectsDir = dataRoot / "projects"
        if !os.isDir(projectsDir) then Nil
        else
          os.list(projectsDir)
            .filter(os.isDir)
            .flatMap { pDir =>
              val name = pDir.last
              val vault = pDir / ".stand" / "docs"
              val hasProj = os.isFile(pDir / "project.json")
              if hasProj && os.isDir(vault) && project.forall(_ == name) then Some(name -> vault)
              else None
            }
            .toList
            .sortBy(_._1)

  private def parseFrontmatterAndTitle(file: os.Path): (String, String, String, String) =
    val lines =
      try os.read.lines(file).toList
      catch case NonFatal(_) => Nil
    var docType = ""
    var status = ""
    var summary = ""
    var bodyStart = 0
    if lines.headOption.exists(_.trim == "---") then
      val endIdx = lines.indexWhere(_.trim == "---", 1)
      if endIdx > 0 then
        lines.slice(1, endIdx).foreach { line =>
          val idx = line.indexOf(':')
          if idx > 0 then
            val k = line.substring(0, idx).trim.toLowerCase
            val v = line.substring(idx + 1).trim.stripPrefix("\"").stripSuffix("\"").stripPrefix("'").stripSuffix("'")
            k match
              case "type" => docType = v
              case "status" => status = v
              case "summary" => summary = v
              case _ => ()
        }
        bodyStart = endIdx + 1
    var inFence = false
    var title = ""
    lines.drop(bodyStart).foreach { line =>
      val trimmed = line.trim
      if trimmed.startsWith("```") then inFence = !inFence
      else if !inFence && title.isEmpty && trimmed.startsWith("# ") then title = trimmed.drop(2).trim
    }
    (title, docType, status, summary)

  private def queryProjectTermCounts(conn: Connection): Map[String, Int] =
    val out = mutable.Map.empty[String, Int]
    val st = conn.createStatement()
    try
      val rs = st.executeQuery(
        "SELECT d.project, count(t.id) FROM terms t JOIN documents d ON d.id = t.doc_id GROUP BY d.project"
      )
      try
        while rs.next() do out(rs.getString(1)) = rs.getInt(2)
      finally rs.close()
    finally st.close()
    out.toMap

  def rebuild(
    dataRoot: os.Path,
    dbPath: os.Path,
    project: Option[String],
    rootVault: Option[os.Path],
    scriptsOverride: Option[os.Path]
  ): RebuildStats =
    val vaults = discoverVaults(dataRoot, project, rootVault)
    if vaults.isEmpty then throw TermsError("no vaults found to index", 1)
    val script = findCheckWikiDocs(dataRoot, scriptsOverride)

    os.makeDir.all(dbPath / os.up)
    var conn: Connection = null
    try
      conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString)
      val st = conn.createStatement()
      try
        st.execute("PRAGMA journal_mode=WAL")
        st.execute("PRAGMA foreign_keys=ON")
        SchemaStatements.foreach(st.execute)
      finally st.close()

      conn.setAutoCommit(false)
      val beforeCounts = queryProjectTermCounts(conn)
      val isScoped = project.isDefined || rootVault.isDefined
      val targetProjects = vaults.map(_._1).toSet ++ project.toSet

      if !isScoped then
        val delStmt = conn.createStatement()
        try
          delStmt.execute("DELETE FROM term_refs")
          delStmt.execute("DELETE FROM term_tags")
          delStmt.execute("DELETE FROM term_aliases")
          delStmt.execute("DELETE FROM terms")
          delStmt.execute("DELETE FROM documents")
        finally delStmt.close()
      else
        val delRefsPs = conn.prepareStatement(
          "DELETE FROM term_refs WHERE from_rel IN (SELECT rel FROM documents WHERE project = ?)"
        )
        val delDocsPs = conn.prepareStatement("DELETE FROM documents WHERE project = ?")
        try
          targetProjects.foreach { p =>
            delRefsPs.setString(1, p)
            delRefsPs.executeUpdate()
            delDocsPs.setString(1, p)
            delDocsPs.executeUpdate()
          }
        finally
          delRefsPs.close()
          delDocsPs.close()

      var indexedVaults = 0
      var docCount = 0
      var termCount = 0
      var aliasCount = 0
      var tagCount = 0
      var refCount = 0
      val skippedVaults = ListBuffer.empty[String]
      val warnings = ListBuffer.empty[String]

      val insDoc = conn.prepareStatement(
        "INSERT INTO documents(project, rel, abs_path, title, doc_type, status, mtime, size) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        Statement.RETURN_GENERATED_KEYS
      )
      val insTerm = conn.prepareStatement(
        "INSERT INTO terms(doc_id, name, name_key, anchor, line, end_line, definition, source, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        Statement.RETURN_GENERATED_KEYS
      )
      val insAlias =
        conn.prepareStatement("INSERT OR IGNORE INTO term_aliases(term_id, alias, alias_key) VALUES (?, ?, ?)")
      val insTag = conn.prepareStatement("INSERT OR IGNORE INTO term_tags(term_id, facet, value) VALUES (?, ?, ?)")
      val insRef =
        conn.prepareStatement("INSERT INTO term_refs(from_rel, line, raw, term_id, resolved) VALUES (?, ?, ?, ?, ?)")

      val termIdByKey = mutable.Map.empty[String, Long]
      val pendingRefs = ListBuffer.empty[(String, Int, String, String, Int)]

      try
        vaults.foreach { case (projName, vaultPath) =>
          val docFiles = os.walk(vaultPath).filter { p =>
            os.isFile(p) && {
              val n = p.last.toLowerCase
              n.endsWith(".md") || n.endsWith(".markdown") || n.endsWith(".html")
            }
          }

          if docFiles.isEmpty then
            val msg = s"WARN: skipping empty vault '$projName' ($vaultPath: no indexable documents)"
            System.err.println(msg)
            warnings += msg
            skippedVaults += projName
          else
            val res = os
              .proc(
                "python3",
                script.toString,
                "--root",
                vaultPath.toString,
                "--project",
                projName,
                "--dump-terms",
                "--json"
              )
              .call(check = false)
            if res.exitCode != 0 && res.out.text().trim.isEmpty then
              val errText = res.err.text().trim
              if errText.contains("未发现任何文档") then
                val msg = s"WARN: skipping empty vault '$projName' ($vaultPath: $errText)"
                System.err.println(msg)
                warnings += msg
                skippedVaults += projName
              else throw TermsError(s"check_wiki_docs.py failed for $projName: $errText", 1)
            else
              val dumpJson = parser
                .parse(res.out.text())
                .getOrElse(
                  throw TermsError(s"invalid JSON from check_wiki_docs.py for $projName", 1)
                )

              indexedVaults += 1
              val docIdByRel = mutable.Map.empty[String, Long]

              docFiles.foreach { file =>
                val rel = file.relativeTo(vaultPath).toString.replace('\\', '/')
                val (title, docType, status, summary) = parseFrontmatterAndTitle(file)
                val mtime = os.mtime(file).toDouble / 1000.0
                val size = os.size(file)
                insDoc.setString(1, projName)
                insDoc.setString(2, rel)
                insDoc.setString(3, file.toString)
                insDoc.setString(4, title)
                insDoc.setString(5, docType)
                insDoc.setString(6, status)
                insDoc.setDouble(7, mtime)
                insDoc.setLong(8, size)
                insDoc.executeUpdate()
                val gk = insDoc.getGeneratedKeys
                val docId = if gk.next() then gk.getLong(1) else 0L
                gk.close()
                docIdByRel(rel) = docId
                docCount += 1

                if summary.length >= 40 && summary.length <= 100 && title.nonEmpty then
                  val clean = TermDb.cleanName(title)
                  val key = TermDb.nameKey(clean)
                  if key.nonEmpty then
                    insTerm.setLong(1, docId)
                    insTerm.setString(2, clean)
                    insTerm.setString(3, key)
                    insTerm.setString(4, "")
                    insTerm.setInt(5, 1)
                    insTerm.setInt(6, 1)
                    insTerm.setString(7, summary)
                    insTerm.setString(8, "document_summary")
                    insTerm.setString(9, Instant.now().toString)
                    insTerm.executeUpdate()
                    val tgk = insTerm.getGeneratedKeys
                    val tid = if tgk.next() then tgk.getLong(1) else 0L
                    tgk.close()
                    termIdByKey.getOrElseUpdate(key, tid)
                    termCount += 1
              }

              val seenAnchor = mutable.Set.empty[(Long, String)]
              val termsArr = dumpJson.hcursor.downField("terms").as[List[Json]].getOrElse(Nil)
              termsArr.foreach { tJson =>
                val c = tJson.hcursor
                val rel = c.downField("rel").as[String].getOrElse("").replace('\\', '/')
                val docIdOpt = docIdByRel.get(rel)
                docIdOpt.foreach { docId =>
                  val rawName = c.downField("name").as[String].getOrElse("")
                  val clean = TermDb.cleanName(rawName)
                  val key = TermDb.nameKey(clean)
                  val anchor = c.downField("anchor").as[String].getOrElse("")
                  if key.nonEmpty && !seenAnchor.contains((docId, anchor)) then
                    seenAnchor += ((docId, anchor))
                    val line = c.downField("line").as[Int].getOrElse(0)
                    val endLine = c.downField("end_line").as[Int].getOrElse(line)
                    val defn = c.downField("definition").as[String].getOrElse("")
                    val source = c.downField("source").as[String].getOrElse("glossary")
                    val updatedAt = c.downField("updated_at").as[String].getOrElse("")

                    insTerm.setLong(1, docId)
                    insTerm.setString(2, clean)
                    insTerm.setString(3, key)
                    insTerm.setString(4, anchor)
                    insTerm.setInt(5, line)
                    insTerm.setInt(6, endLine)
                    insTerm.setString(7, defn)
                    insTerm.setString(8, source)
                    insTerm.setString(9, updatedAt)
                    insTerm.executeUpdate()
                    val tgk = insTerm.getGeneratedKeys
                    val tid = if tgk.next() then tgk.getLong(1) else 0L
                    tgk.close()
                    termIdByKey.getOrElseUpdate(key, tid)
                    termCount += 1

                    val aliases = c.downField("aliases").as[List[String]].getOrElse(Nil)
                    aliases.foreach { aRaw =>
                      val aClean = TermDb.cleanName(aRaw)
                      val aKey = TermDb.nameKey(aClean)
                      if aKey.nonEmpty && aKey != key then
                        insAlias.setLong(1, tid)
                        insAlias.setString(2, aClean)
                        insAlias.setString(3, aKey)
                        if insAlias.executeUpdate() > 0 then aliasCount += 1
                        termIdByKey.getOrElseUpdate(aKey, tid)
                    }

                    val tagsCursor = c.downField("tags")
                    List("project", "topic", "extra").foreach { facet =>
                      tagsCursor.downField(facet).as[List[String]].getOrElse(Nil).foreach { v =>
                        val norm = if facet == "extra" then v.trim else TermDb.tagValue(v, facet)
                        if norm.nonEmpty then
                          insTag.setLong(1, tid)
                          insTag.setString(2, facet)
                          insTag.setString(3, norm)
                          if insTag.executeUpdate() > 0 then tagCount += 1
                      }
                    }
                }
              }

              val refsArr = dumpJson.hcursor.downField("refs").as[List[Json]].getOrElse(Nil)
              refsArr.foreach { rJson =>
                val c = rJson.hcursor
                val fromRel = c
                  .downField("from_rel")
                  .as[String]
                  .orElse(c.downField("rel").as[String])
                  .getOrElse("")
                  .replace('\\', '/')
                docIdByRel.get(fromRel).foreach { _ =>
                  val line = c.downField("line").as[Int].getOrElse(0)
                  val raw = c.downField("raw").as[String].getOrElse("")
                  val nameKey = c.downField("name_key").as[String].getOrElse("").trim.toLowerCase
                  val resolved = if c.downField("resolved").as[Boolean].getOrElse(false) then 1 else 0
                  if raw.nonEmpty then pendingRefs += ((fromRel, line, raw, nameKey, resolved))
                }
              }
        }

        if isScoped then
          val loadSt = conn.createStatement()
          try
            val rsTerms = loadSt.executeQuery("SELECT name_key, id FROM terms")
            try
              while rsTerms.next() do termIdByKey.getOrElseUpdate(rsTerms.getString(1), rsTerms.getLong(2))
            finally rsTerms.close()
            val rsAliases = loadSt.executeQuery("SELECT alias_key, term_id FROM term_aliases")
            try
              while rsAliases.next() do termIdByKey.getOrElseUpdate(rsAliases.getString(1), rsAliases.getLong(2))
            finally rsAliases.close()
          finally loadSt.close()

        pendingRefs.foreach { case (fromRel, line, raw, nameKey, resolved) =>
          val tidOpt =
            Option(nameKey).filter(_.nonEmpty).flatMap(termIdByKey.get).orElse(termIdByKey.get(TermDb.nameKey(raw)))
          val effectiveResolved = if resolved == 1 || tidOpt.isDefined then 1 else 0
          insRef.setString(1, fromRel)
          insRef.setInt(2, line)
          insRef.setString(3, raw)
          tidOpt match
            case Some(tid) => insRef.setLong(4, tid)
            case None => insRef.setNull(4, java.sql.Types.INTEGER)
          insRef.setInt(5, effectiveResolved)
          insRef.executeUpdate()
          refCount += 1
        }

        val metaPs = conn.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)")
        try
          metaPs.setString(1, TermDb.SchemaVersionKey)
          metaPs.setString(2, TermDb.SupportedSchemas.head)
          metaPs.executeUpdate()
          metaPs.setString(1, TermDb.LastRebuildKey)
          metaPs.setString(2, Instant.now().toString)
          metaPs.executeUpdate()
        finally metaPs.close()

        val afterCounts = queryProjectTermCounts(conn)
        beforeCounts.toList.sortBy(_._1).foreach { case (proj, beforeN) =>
          if beforeN > 0 && project.forall(_ != proj) then
            val afterN = afterCounts.getOrElse(proj, 0)
            if afterN < beforeN then
              val msg = s"WARN: 项目 $proj 词条 $beforeN→$afterN"
              System.err.println(msg)
              warnings += msg
        }

        conn.commit()
        RebuildStats(
          indexedVaults,
          docCount,
          termCount,
          aliasCount,
          tagCount,
          refCount,
          dbPath.toString,
          skippedVaults.toList,
          warnings.toList
        )
      catch
        case e: Throwable =>
          try conn.rollback()
          catch case NonFatal(_) => ()
          throw e
      finally
        insDoc.close()
        insTerm.close()
        insAlias.close()
        insTag.close()
        insRef.close()
    finally
      if conn != null then
        try conn.close()
        catch case NonFatal(_) => ()
  end rebuild

  def list(
    dbPath: os.Path,
    project: Option[String],
    topic: Option[String],
    source: Option[String],
    limit: Int
  ): TermQueryResult =
    ensureReadableDb(dbPath)
    val effectiveLimit = if limit <= 0 then TermDb.MaxLimit else limit
    new TermDb(dbPath).terms(project = project, topic = topic, source = source, limit = effectiveLimit).unsafeRunSync()

  def search(
    dbPath: os.Path,
    query: String,
    project: Option[String] = None,
    topic: Option[String] = None,
    source: Option[String] = None,
    limit: Int = TermDb.DefaultLimit
  ): TermQueryResult =
    ensureReadableDb(dbPath)
    val q = query.trim
    if q.isEmpty then throw TermsError("search query must not be empty", 2)
    val effectiveLimit = if limit <= 0 then TermDb.MaxLimit else limit
    new TermDb(dbPath)
      .terms(q = Some(q), project = project, topic = topic, source = source, limit = effectiveLimit)
      .unsafeRunSync()

  def show(dbPath: os.Path, name: String, fuzzy: Boolean): List[TermDetail] =
    ensureReadableDb(dbPath)
    val db = new TermDb(dbPath)
    val exact = db.termByName(name).unsafeRunSync()
    if exact.nonEmpty || !fuzzy then exact
    else
      val res = db.terms(q = Some(name), limit = TermDb.MaxLimit).unsafeRunSync()
      res.terms.flatMap(r => db.termByName(r.name).unsafeRunSync()).distinctBy(_.term.id)

  def doc(dbPath: os.Path, target: String, project: Option[String]): DocTermsResult =
    ensureReadableDb(dbPath)
    var conn: Connection = null
    val docs = ListBuffer.empty[(String, String, String, String, String, String)]
    try
      val cfg = new org.sqlite.SQLiteConfig()
      cfg.setReadOnly(true)
      conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString, cfg.toProperties)
      val sql =
        if project.exists(_.nonEmpty) then
          "SELECT project, rel, abs_path, title, doc_type, status FROM documents WHERE project = ? ORDER BY project, rel"
        else "SELECT project, rel, abs_path, title, doc_type, status FROM documents ORDER BY project, rel"
      val ps = conn.prepareStatement(sql)
      try
        project.filter(_.nonEmpty).foreach(ps.setString(1, _))
        val rs = ps.executeQuery()
        while rs.next() do
          docs += ((
            rs.getString(1),
            rs.getString(2),
            rs.getString(3),
            rs.getString(4),
            rs.getString(5),
            rs.getString(6)
          ))
      finally ps.close()
    finally
      if conn != null then
        try conn.close()
        catch case NonFatal(_) => ()

    val needle = target.trim.replace('\\', '/').stripPrefix("./").toLowerCase
    val scored = docs.toList
      .flatMap { case d @ (_, rel, _, _, _, _) =>
        val relL = rel.toLowerCase
        val base = relL.split('/').lastOption.getOrElse(relL)
        val stem = base.lastIndexOf('.') match
          case i if i > 0 => base.substring(0, i)
          case _ => base
        val score =
          if relL == needle then 100
          else if base == needle || stem == needle then 90
          else if relL.contains(needle) then 60
          else 0
        if score > 0 then Some(score -> d) else None
      }
      .sortBy(-_._1)

    scored.headOption match
      case None => throw TermsError(s"no document matching '$target'", 1)
      case Some((_, (proj, rel, absPath, title, docType, status))) =>
        val res =
          new TermDb(dbPath).terms(project = Some(proj), doc = Some(rel), limit = TermDb.MaxLimit).unsafeRunSync()
        DocTermsResult(proj, rel, absPath, title, docType, status, res.terms)
  end doc

  def stats(dbPath: os.Path): ExtendedStats =
    ensureReadableDb(dbPath)
    val base = new TermDb(dbPath).stats
      .unsafeRunSync()
      .getOrElse(
        throw TermsError(s"failed to read stats from $dbPath", 3)
      )
    var conn: Connection = null
    val bySource = ListBuffer.empty[(String, Int)]
    val byProjTag = ListBuffer.empty[(String, Int)]
    val byTopicTag = ListBuffer.empty[(String, Int)]
    try
      val cfg = new org.sqlite.SQLiteConfig()
      cfg.setReadOnly(true)
      conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString, cfg.toProperties)
      val st = conn.createStatement()
      try
        val rs1 = st.executeQuery("SELECT source, count(*) FROM terms GROUP BY source ORDER BY count(*) DESC, source")
        while rs1.next() do bySource += (rs1.getString(1) -> rs1.getInt(2))
        rs1.close()
        val rs2 = st.executeQuery(
          "SELECT value, count(*) FROM term_tags WHERE facet = 'project' GROUP BY value ORDER BY count(*) DESC, value"
        )
        while rs2.next() do byProjTag += (rs2.getString(1) -> rs2.getInt(2))
        rs2.close()
        val rs3 = st.executeQuery(
          "SELECT value, count(*) FROM term_tags WHERE facet = 'topic' GROUP BY value ORDER BY count(*) DESC, value"
        )
        while rs3.next() do byTopicTag += (rs3.getString(1) -> rs3.getInt(2))
        rs3.close()
      finally st.close()
    finally
      if conn != null then
        try conn.close()
        catch case NonFatal(_) => ()
    ExtendedStats(base, bySource.toList, byProjTag.toList, byTopicTag.toList)
  end stats

end TermsEngine
