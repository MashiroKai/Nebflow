package nebflow.core.wiki

import io.circe.Json
import io.circe.syntax.*

import scala.collection.mutable.ListBuffer

/**
 * Pure parsing layer for the project wiki graph (Obsidian-compatible vaults).
 *
 * A vault is a `docs/` folder inside a project workspace. Documents are plain
 * markdown files; attachments live in `docs/attachments/` (Obsidian's default
 * attachment layout). Links follow Obsidian conventions:
 *   - `[[target]]` / `[[target|alias]]` — wikilinks
 *   - `[[target#Heading]]`              — heading anchor
 *   - `[[target#^blockid]]`             — block reference
 *   - `![[target]]`                     — embed
 *   - `[text](rel.md)` / `[text](rel.md#L42)` — standard markdown links
 *     (with a line-anchor extension `L<n>` for precise jumps)
 *
 * Everything here is synchronous and side-effect free: the callers hand in raw
 * document text, this object returns nodes/edges. Keeping the parser pure lets
 * the same code path serve local vaults (direct disk reads) and remote vaults
 * (bytes pulled over the NebLink peer channel) with zero drift.
 */
object WikiIndex:

  val VaultDirName = "docs"
  val AttachmentsDirName = "attachments"

  /** Scan budgets — a runaway vault must not stall a graph request. */
  val MaxFilesPerVault = 2000
  val MaxScanDepth = 8
  val MaxDocBytes = 4L * 1024 * 1024

  /** A document in the graph. */
  final case class WikiDocNode(
    id: String, // "<project>:<rel-path-with-forward-slashes>"
    project: String,
    device: String, // "self" or the peer deviceId
    rel: String, // vault-relative path, forward slashes
    title: String, // first H1, else file basename
    headings: List[WikiHeading],
    blocks: List[WikiBlockAnchor],
    stub: Boolean, // true = project-level placeholder / unresolved phantom
    kind: String = "doc", // "doc" | "attachment"
    docType: Option[String] = None, // YAML frontmatter `type:` (scenario pack)
    status: Option[String] = None, // YAML frontmatter `status:` (open/solved/…)
    summary: Option[String] = None, // graph-preview summary (summaryOf — wiki-graph redesign)
    external: Boolean = false, // true = cross-vault placeholder (#744-B): the target
    // lives in ANOTHER vault of the same project — counted
    // in stats, never drawn, never a broken-link entry
    paragraphs: List[WikiParagraph] = Nil, // paragraph index (段落级引用批 — docs only)
    terms: List[WikiTerm] = Nil // terms DECLARED by this document (词条引用批 — docs only)
  )

  /**
   * A sub-vault discovered inside a vault (#744-B hierarchy): `rel` is the
   * vault-relative path of the sub vault root (e.g. "sub/docs"), `name` the
   * sub-project label, `docCount` a listing-level file count (no parsing).
   */
  final case class ChildVault(name: String, rel: String, docCount: Int)

  final case class WikiHeading(text: String, line: Int)

  /** A `^blockid` found in a document (line is 1-based, source coordinates). */
  final case class WikiBlockAnchor(id: String, line: Int)

  /**
   * One indexable paragraph of a document (wiki-graph 段落级引用批, 台账
   * #744-A; design doc `docs/design/wiki-graph-paragraph-ref-design.zh-CN.md`
   * §3 — the Python exporter `check_wiki_docs.py` mirrors this field by
   * field). `anchor` is the EDGE-anchor form (`"#^id"` / `"#Heading"`), so a
   * client resolves `edge.anchor` against `node.paragraphs` with a plain
   * equality lookup — no transformation.
   */
  final case class WikiParagraph(
    anchor: String, // edge-anchor form: "#^blk" | "#Heading"
    kind: String, // "block" | "heading"
    title: String, // term part (block) or heading text
    line: Int, // 1-based FULL-FILE coordinates (frontmatter included)
    endLine: Int,
    text: String // inline-markup-stripped excerpt, capped at [[ParagraphMaxChars]]
  )

  final case class WikiEdge(
    from: String,
    to: String, // resolved node id (may be an unresolved-phantom node)
    kind: String, // "link" | "embed"
    anchor: Option[String], // raw anchor as authored: "^blk" | "#Heading" | "L42"
    line: Int // source line of the link in `from`
  )

  final case class VaultScan(
    nodes: List[WikiDocNode],
    edges: List[WikiEdge],
    warnings: List[String],
    terms: List[WikiTerm] = Nil
  )

  // ── File classification (docs vs attachments) ───────────────────

  /**
   * Document extensions indexed as first-class graph nodes. `.md` is the
   * primary face; `.html` covers visual-report HTML deliverables so they get
   * the same node treatment the author mandated.
   */
  val DocExtensions: Set[String] = Set(".md", ".markdown", ".html")

  /**
   * Attachment extensions indexed as `kind=attachment` nodes — exactly the
   * files a canvas viewer can open, so a literature PDF cited from a document
   * is one click away. Unknown extensions are skipped entirely.
   */
  val AttachmentExtensions: Set[String] = Set(
    ".pdf",
    ".docx",
    ".pptx",
    ".xlsx",
    ".epub",
    ".png",
    ".jpg",
    ".jpeg",
    ".gif",
    ".webp",
    ".svg",
    ".mp4",
    ".webm",
    ".mov",
    ".mp3",
    ".wav",
    ".csv"
  )

  def extOf(rel: String): String =
    val lower = rel.toLowerCase
    val dot = lower.lastIndexOf('.')
    if dot < 0 then "" else lower.substring(dot)

  // ── Frontmatter (scenario packs: type / status / tags) ───────────

  /**
   * A leading `--- … ---` block's key/value pairs (flat scalars only — the
   * vault convention keeps frontmatter tiny), the text AFTER it, and the
   * number of lines it occupied (body line numbers stay in FULL-FILE
   * coordinates so anchors agree with the authoring view).
   */
  def frontmatterOf(text: String): (Option[Map[String, String]], String, Int) =
    val lines = text.linesIterator.toVector
    if lines.isEmpty || lines.head.trim != "---" then (None, text, 0)
    else
      var endIdx = -1
      var i = 1
      while i < lines.length && endIdx < 0 do
        if lines(i).trim == "---" then endIdx = i
        i += 1
      if endIdx < 0 then (None, text, 0)
      else
        val fields = lines
          .slice(1, endIdx)
          .flatMap { l =>
            val idx = l.indexOf(':')
            if idx <= 0 then None
            else Some(l.substring(0, idx).trim -> l.substring(idx + 1).trim.stripPrefix("\"").stripSuffix("\""))
          }
          .toMap
        val body = lines.drop(endIdx + 1).mkString("\n")
        (Some(fields), body, endIdx + 1)
    end if
  end frontmatterOf

  // ── 读者提要（reader summary · canvas-popup-unify 批 2026-11-22）──────

  /**
   * 读者提要的**唯一读序**（作者裁定：正典落位 2026-11-19 11:30 + 落位补充
   * 2026-11-22 09:23「frontmatter summary: 优先 → 旧文档回退读正文
   * `<!-- reader-summary -->` 后完整段落 → 两者皆无给可读空态」）：
   *
   *   ① frontmatter `summary:` —— 新文档的**唯一**正典落位；
   *   ② 旧文档：正文 `<!-- reader-summary -->` 标记之后的完整段落（历史兼容，
   *      不再新增）；
   *   ③ 皆无 ⇒ None（由显示层给可读空态并具名，绝不显示纯空白）。
   *
   * 为什么读序落在解析层：同一份提要有三个消费者（canvas 点文件的说明弹窗、
   * 词条索引库 tools/stand-terms 的 extract_document_summary、词条面）。谁自己
   * 挑一处读，就会出现「弹窗空、库里空、正文明明有」的三方分裂 —— 那正是作者
   * 报障的形态（2026-11-22「现在点击还是空的」）。
   *
   * 长度口径不在这里判：R21 的 40–100 计数口径归校验器（check_wiki_docs，本批
   * 不动插件脚本）；显示端照原文显示，来源经 `source` 显式回报。
   *
   * @return (提要正文, 来源) —— 来源 ∈ {"frontmatter", "marker", "none"}。
   */
  def readerSummary(text: String): (Option[String], String) =
    val (fm, body, _) = frontmatterOf(text)
    val fromFrontmatter = fm.flatMap(_.get("summary")).map(_.trim).filter(_.nonEmpty)
    fromFrontmatter match
      case Some(v) => (Some(v), "frontmatter")
      case None =>
        markerParagraph(body) match
          case Some(p) => (Some(p), "marker")
          case None => (None, "none")

  /** 旧文档的提要标记（历史形态，只读不写）。 */
  val ReaderSummaryMarker = "<!-- reader-summary -->"

  /**
   * `<!-- reader-summary -->` 之后的**完整段落**：跳过标记后的空行与其它 HTML
   * 注释，收连续的正文行，遇空行 / 标题 / 围栏 / 下一个注释即止。
   *
   * 「完整段落」是硬要求：收半句话（例如被下一个标题截断的残句）比空态更糟 ——
   * 读者无从知道后面还有。围栏内的行不算提要（代码不是提要），围栏内的标记也不
   * 算标记（示例代码里的字面量不是约定）。
   */
  private def markerParagraph(body: String): Option[String] =
    val lines = body.linesIterator.toVector
    if lines.isEmpty then None
    else
      val fenced = fencedMask(lines)
      val start = lines.indices.find(i => !fenced(i) && lines(i).contains("reader-summary"))
      start match
        case None => None
        case Some(s) =>
          val buf = ListBuffer.empty[String]
          var i = s + 1
          var done = false
          while i < lines.length && !done do
            val raw = lines(i)
            val t = raw.trim
            if t.isEmpty then done = buf.nonEmpty
            else if t.startsWith("<!--") then done = buf.nonEmpty
            else if fenced(i) then done = buf.nonEmpty // 围栏出现 = 段落已结束
            else if HeadingRe.findFirstMatchIn(raw).isDefined then done = true
            else buf += t
            i += 1
          val text = buf.mkString(" ").trim
          if text.isEmpty then None else Some(text)
  end markerParagraph

  /**
   * 绝对/相对路径 → (项目, vault 相对路径)。唯一认可的落位形态 =
   * `<anything>/<project>/.stand/docs/<rel>`（注册目录 vault，与
   * [[ProjectStore.ledgerDocsDir]] 同口径）；不在这里猜第二套目录约定。
   */
  def splitVaultPath(raw: String): Option[(String, String)] =
    val p = Option(raw).getOrElse("").replace('\\', '/').trim
    val marker = s"/.stand/${VaultDirName}/"
    val at = p.indexOf(marker)
    if at <= 0 then None
    else
      val project = p.substring(0, at).split('/').filter(_.nonEmpty).lastOption.getOrElse("")
      val rel = p.substring(at + marker.length).trim
      if project.isEmpty || rel.isEmpty || rel.contains("..") then None else Some((project, rel))
  end splitVaultPath

  // ── Link extraction ──────────────────────────────────────────────

  private val WikilinkRe = raw"(!?)\[\[([^\[\]]+?)\]\]".r
  private val MarkdownLinkRe = raw"\[([^\]]*)\]\(([^)\s]+\.md(?:#[^\)\s]*)?)\)".r
  private val HeadingRe = raw"^(#{1,6})\s+(.+?)\s*#*\s*$$".r
  private val BlockIdRe = raw"^(.*\S)\s+\^([A-Za-z0-9][A-Za-z0-9-]*)\s*$$".r
  private val FenceRe = raw"^\s*(```+|~~~+)".r

  /**
   * Split a document into lines, remembering which lines are inside a fenced
   * code block — links in code samples are not graph edges.
   */
  private def fencedMask(lines: Vector[String]): Vector[Boolean] =
    val inFence = Array.fill(lines.length)(false)
    var fenceOpen = false
    var fenceMarker = ""
    var i = 0
    while i < lines.length do
      FenceRe.findFirstMatchIn(lines(i)) match
        case Some(m) if !fenceOpen =>
          fenceOpen = true
          fenceMarker = m.group(1).take(3)
        case Some(m) if fenceOpen && m.group(1).startsWith(fenceMarker) =>
          fenceOpen = false
          fenceMarker = ""
        case _ => ()
      inFence(i) = fenceOpen || (FenceRe.findFirstMatchIn(lines(i)).isDefined && !fenceOpen)
      i += 1
    Vector.from(inFence)

  end fencedMask

  /** Strip the alias segment and split `target#anchor`. Returns (target, anchor). */
  private def splitWikilink(inner: String): (String, Option[String]) =
    val noAlias = inner.split('|').headOption.getOrElse(inner)
    val idx = noAlias.indexOf('#')
    if idx < 0 then (noAlias.trim, None)
    else (noAlias.substring(0, idx).trim, Some(noAlias.substring(idx + 1).trim))

  /**
   * Percent-decode a link destination WITHOUT the `+`→space rewrite.
   * `java.net.URLDecoder` is form-encoding (a literal `+` in a URL path is a
   * plus sign, not a space) — the same trap `nfTicket.decodePathParam`
   * documents for the query-string face. Authoring tools emit spaces as `%20`
   * and pluses as `%2B`, so a strict `%XX` pass is always correct here.
   */
  private def percentDecode(s: String): String =
    if !s.contains('%') then s
    else
      // Segment-wise: raw substrings pass through verbatim; each %XX run is
      // decoded to bytes and UTF-8-decoded as a group (multi-byte sequences
      // must be decoded together, not per byte).
      val sb = new StringBuilder(s.length)
      val bytes = new scala.collection.mutable.ArrayBuffer[Byte](8)
      def flushBytes(): Unit =
        if bytes.nonEmpty then
          sb.append(new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8))
          bytes.clear()
      var i = 0
      while i < s.length do
        if s.charAt(i) == '%' && i + 2 < s.length then
          try
            bytes += Integer.parseInt(s.substring(i + 1, i + 3), 16).toByte
            i += 3
          catch
            case _: Exception =>
              flushBytes()
              sb.append(s.charAt(i))
              i += 1
        else
          flushBytes()
          sb.append(s.charAt(i))
          i += 1
      flushBytes()
      sb.toString

  /** Split a markdown-link destination into (path, anchor). */
  private def splitMdDest(dest: String): (String, Option[String]) =
    val decoded = percentDecode(dest)
    val idx = decoded.indexOf('#')
    if idx < 0 then (decoded.trim, None)
    else (decoded.substring(0, idx).trim, Some(decoded.substring(idx + 1).trim))

  /**
   * One parsed document: headings, block anchors, outgoing links and the
   * graph summary.
   */
  final case class ParsedDoc(
    title: String,
    headings: List[WikiHeading],
    blocks: List[WikiBlockAnchor],
    links: List[(String, Option[String], String, Int)], // (target, anchor, kind, line)
    summary: Option[String],
    paragraphs: List[WikiParagraph] = Nil,
    // Raw body of every BLOCK paragraph, keyed by its edge anchor ("#^id"):
    // inline markup INTACT, trailing `^block-id` stripped, NOT capped. The term
    // tag window (词条标签 v2) reads THIS face — a cleaned paragraph loses its
    // backticks (an inline-code `#x` would look like a tag) and a capped one
    // truncates tail tags away. Mirrors check_wiki_docs.py `tag_window`. Never
    // serialized: the paragraph JSON face stays field-for-field with Python.
    rawBlocks: Map[String, String] = Map.empty
  )

  /**
   * Parse raw markdown text into headings / block anchors / outgoing links /
   * summary. A leading frontmatter block is metadata, not content — its lines
   * are excluded from heading/block/link/summary extraction.
   */
  def parseDoc(rel: String, text: String): ParsedDoc =
    val (_, body, fmOffset) = frontmatterOf(text)
    val lines = body.linesIterator.toVector
    val mask = fencedMask(lines)
    val headings = ListBuffer.empty[WikiHeading]
    val blocks = ListBuffer.empty[WikiBlockAnchor]
    val links = ListBuffer.empty[(String, Option[String], String, Int)]
    var title = basename(rel).stripSuffix(".md")
    var afterFirstH1 = -1
    var i = 0
    while i < lines.length do
      val line = lines(i)
      val lineNo = i + 1 + fmOffset // full-file coordinates (frontmatter included)
      if !mask(i) then
        // Headings take precedence over block-id detection (a `^id` on a
        // heading line addresses the heading itself, not a separate block).
        HeadingRe.findFirstMatchIn(line) match
          case Some(m) =>
            val headingText = m.group(2).trim
            if headingText.nonEmpty then
              headings += WikiHeading(headingText, lineNo)
              if line.startsWith("# ") then
                title = headingText // (unchanged legacy behavior: last H1 wins)
                if afterFirstH1 < 0 then afterFirstH1 = i + 1
          case None =>
            BlockIdRe.findFirstMatchIn(line).foreach { m =>
              blocks += WikiBlockAnchor(m.group(2), lineNo)
            }
        WikilinkRe.findAllMatchIn(line).foreach { m =>
          val (target, anchor) = splitWikilink(m.group(2))
          if target.nonEmpty then
            val kind = if m.group(1).nonEmpty then "embed" else "link"
            links += ((target, anchor, kind, lineNo))
        }
        MarkdownLinkRe.findAllMatchIn(line).foreach { m =>
          val (target, anchor) = splitMdDest(m.group(2))
          if target.nonEmpty then links += ((target, anchor, "link", lineNo))
        }
      end if
      i += 1
    end while
    val (paragraphs, rawBlocks) = paragraphIndex(lines, mask, headings.toList, fmOffset)
    ParsedDoc(
      title,
      headings.toList,
      blocks.toList,
      links.toList,
      summaryOf(lines, mask, afterFirstH1),
      paragraphs,
      rawBlocks
    )
  end parseDoc

  // ── Graph summary (wiki-graph redesign §5) ──────────────────────

  /** Summary cap — the graph surfaces exactly one preview line per document. */
  val SummaryMaxChars = 140

  /**
   * A line the summary scan may not start from or continue through: blank,
   * any heading (the first paragraph AFTER the H1 — later headings bound the
   * paragraph), or a fence marker line. Fenced CONTENT is masked separately
   * by `mask`.
   */
  private def summaryBreak(line: String): Boolean =
    val t = line.trim
    t.isEmpty || t.startsWith("#") || FenceRe.findFirstMatchIn(t).isDefined

  /**
   * First non-empty non-heading paragraph after the first H1, inline markup
   * stripped, capped at [[SummaryMaxChars]]. No H1 ⇒ no summary (the graph
   * shows the title only). Multi-line paragraphs join with a space; per-line
   * blockquote/list prefixes are stripped before the join so a quoted first
   * paragraph reads like prose.
   */
  def summaryOf(lines: Vector[String], mask: Vector[Boolean], fromIdx: Int): Option[String] =
    if fromIdx < 0 || fromIdx >= lines.length then None
    else
      var i = fromIdx
      val buf = ListBuffer.empty[String]
      while i < lines.length && (mask(i) || summaryBreak(lines(i))) do i += 1
      while i < lines.length && !mask(i) && !summaryBreak(lines(i)) do
        buf += lines(i).replaceAll(raw"^\s*>\s?", "").replaceAll(raw"^\s*(?:[-*+]|\d+[.)])\s+", "")
        i += 1
      val cleaned = cleanSummaryText(buf.mkString(" "))
      if cleaned.isEmpty then None else Some(truncateSummary(cleaned, SummaryMaxChars))

  /**
   * Strip inline markdown from a summary candidate: images → alt, links and
   * wikilinks → their text/alias, emphasis/strikethrough markers and inline
   * backticks removed, whitespace collapsed. Plain prose passes verbatim.
   */
  def cleanSummaryText(s: String): String =
    s.replaceAll(raw"!\[([^\]]*)\]\([^)]*\)", "$1") // image → alt
      .replaceAll(raw"\[([^\]]*)\]\([^)]*\)", "$1") // md link → text
      .replaceAll(raw"!?\[\[[^\]\|]+\|([^\]]+)\]\]", "$1") // aliased wikilink → alias
      .replaceAll(raw"!?\[\[([^\]]+)\]\]", "$1") // plain wikilink/embed → target
      .replaceAll(raw"\*\*([^*]+)\*\*", "$1")
      .replaceAll(raw"__([^_]+)__", "$1")
      .replaceAll(raw"\*([^*]+)\*", "$1")
      .replaceAll(raw"~~([^~]+)~~", "$1")
      .replaceAll("`", "")
      .replaceAll(raw"\s+", " ")
      .trim

  private def truncateSummary(s: String, max: Int): String =
    if s.length <= max then s
    else s.substring(0, s.offsetByCodePoints(0, max - 1)) + "…" // never split a code point

  private def basename(rel: String): String =
    val norm = rel.replace('\\', '/')
    norm.substring(norm.lastIndexOf('/') + 1)

  // ── Paragraph index (wiki-graph 段落级引用批; design §3) ──────────
  // Mirrored field-by-field by the Python exporter check_wiki_docs.py —
  // the two producers MUST stay isomorphic (anchor form, coordinates,
  // caps). A fence line or a heading always breaks a paragraph run.

  val ParagraphMaxChars = 280
  val ParagraphTitleMaxChars = 60
  val ParagraphMaxPerDoc = 64

  private def truncateAt(s: String, max: Int): String =
    if s.length <= max then s
    else s.substring(0, s.offsetByCodePoints(0, max - 1)) + "…" // never split a code point

  /**
   * Term-part title of a block paragraph: the text before the first
   * ` —`/`：` separator (glossary-entry convention), else the cleaned
   * first-line prefix; falls back to the anchor id when the line is empty.
   */
  private def blockTitle(rawFirstLine: String, id: String): String =
    val base = rawFirstLine.replaceAll(raw"(?s)^(.*\S)\s+\^[A-Za-z0-9][A-Za-z0-9-]*\s*$$", "$1").trim
    val term = cleanSummaryText(base.split(raw"\s*[—–]\s*|\s*[:：]\s*", 2).head)
      .replaceAll(raw"^[#*-]+\s*", "")
      .trim
    val fallback = cleanSummaryText(base)
    val candidate =
      if term.nonEmpty && term.length <= ParagraphTitleMaxChars then term
      else if fallback.nonEmpty then truncateAt(fallback, ParagraphTitleMaxChars)
      else id
    candidate

  /**
   * Content runs of the body (fenced lines masked out, blanks/headings break
   * runs) as (bodyIdx, text) groups in document order. A NON-CONTENT line
   * always flushes the open run — an intervening blank/fence/heading ends the
   * paragraph even if the next content line is index-adjacent (the Python
   * exporter breaks the same way; keep the two isomorphic).
   */
  private val BulletStartRe = raw"^\s*(?:[-*+]|\d+[.)])\s+".r

  private def contentRuns(lines: Vector[String], mask: Vector[Boolean]): List[List[(Int, String)]] =
    val runs = ListBuffer.empty[List[(Int, String)]]
    var cur = ListBuffer.empty[(Int, String)]
    var prevIdx = -2
    def flush(): Unit =
      if cur.nonEmpty then
        runs += cur.toList
        cur = ListBuffer.empty[(Int, String)]
    for i <- lines.indices do
      val line = lines(i)
      val content = !mask(i) && line.trim.nonEmpty && HeadingRe.findFirstMatchIn(line).isEmpty
      if content then
        val hasBlockId = BlockIdRe.findFirstMatchIn(line).isDefined
        val isBulletBlock = hasBlockId && BulletStartRe.findFirstMatchIn(line).isDefined
        if cur.nonEmpty && i == prevIdx + 1 && !isBulletBlock then cur += ((i, line))
        else
          flush()
          cur = ListBuffer((i, line))
        if hasBlockId then flush()
      else flush() // blank / fence / heading — run boundary (parity with check_wiki_docs.py)
      prevIdx = i
    flush()
    runs.toList

  end contentRuns

  /**
   * Block paragraphs: content runs whose LAST line carries a `^blockid`, each
   * paired with its RAW joined body (block id stripped, inline markup intact,
   * uncapped) — the term tag window face.
   */
  private def blockParagraphsRaw(runs: List[List[(Int, String)]], fmOffset: Int): List[(WikiParagraph, String)] =
    runs.flatMap { group =>
      val (lastIdx, lastLine) = group.last
      BlockIdRe.findFirstMatchIn(lastLine).map { m =>
        val id = m.group(2)
        val body = group
          .map { case (idx, t) =>
            if idx == lastIdx then t.replaceAll(raw"(?s)^(.*\S)\s+\^[A-Za-z0-9][A-Za-z0-9-]*\s*$$", "$1") else t
          }
          .mkString(" ")
        val para = WikiParagraph(
          anchor = "#^" + id,
          kind = "block",
          title = blockTitle(group.head._2, id),
          line = group.head._1 + 1 + fmOffset,
          endLine = lastIdx + 1 + fmOffset,
          text = truncateAt(cleanSummaryText(body), ParagraphMaxChars)
        )
        (para, body)
      }
    }

  /**
   * Heading sections: heading line through the line before the next
   * heading (any level) or end of body.
   */
  private def headingParagraphs(
    lines: Vector[String],
    mask: Vector[Boolean],
    headings: List[WikiHeading],
    fmOffset: Int
  ): List[WikiParagraph] =
    headings.zipWithIndex.map { case (h, i) =>
      val startIdx = h.line - 1 - fmOffset
      val endIdx = headings.lift(i + 1) match
        case Some(nh) => math.min(nh.line - 1 - fmOffset - 1, lines.length - 1)
        case None => lines.length - 1
      val text =
        if startIdx + 1 > endIdx then ""
        else
          (startIdx + 1 to endIdx)
            .filter(j =>
              !mask(j) && lines(j).trim.nonEmpty &&
                HeadingRe.findFirstMatchIn(lines(j)).isEmpty
            )
            .map(lines)
            .mkString(" ")
      WikiParagraph(
        anchor = "#" + h.text,
        kind = "heading",
        title = h.text,
        line = h.line,
        endLine = endIdx + 1 + fmOffset,
        text = truncateAt(cleanSummaryText(text), ParagraphMaxChars)
      )
    }

  /**
   * Full paragraph index of one document: block paragraphs + heading
   * sections, line-ordered, capped at [[ParagraphMaxPerDoc]].
   */
  def paragraphsOf(
    lines: Vector[String],
    mask: Vector[Boolean],
    headings: List[WikiHeading],
    fmOffset: Int
  ): List[WikiParagraph] =
    paragraphIndex(lines, mask, headings, fmOffset)._1

  /**
   * Paragraph index PLUS the raw block face (edge anchor → raw paragraph body)
   * that only the term tag parser consumes.
   */
  private def paragraphIndex(
    lines: Vector[String],
    mask: Vector[Boolean],
    headings: List[WikiHeading],
    fmOffset: Int
  ): (List[WikiParagraph], Map[String, String]) =
    if lines.isEmpty then (Nil, Map.empty)
    else
      val runs = contentRuns(lines, mask)
      val blocks = blockParagraphsRaw(runs, fmOffset)
      val index = (blocks.map(_._1) ++ headingParagraphs(lines, mask, headings, fmOffset))
        .sortBy(_.line)
        .take(ParagraphMaxPerDoc)
      (index, blocks.iterator.map { case (p, raw) => p.anchor -> raw }.toMap)

  /** Raw-anchor (`"^blk"` | `"#Heading"` | `"L42"`) → edge-anchor form. */
  def edgeAnchorForm(anchor: String): String =
    if anchor.startsWith("#") || anchor.startsWith("^") then "#" + anchor.stripPrefix("#")
    else "#" + anchor

  // ── Term registry (词条引用批, design 20261029_111029 term-citation §4.2-A) ──
  // A term = an EXPLICITLY declared, block-anchored definition. Two sources,
  // both derived from the same block-paragraph index (zero extra parsing):
  //   (a) "glossary" — every block-anchored paragraph of a glossary document
  //       (rel basename stem contains "glossary" — the R3 single definition
  //       source, mirrored field-for-field by check_wiki_docs.py);
  //   (b) "doc" — block paragraphs whose block id carries the `term-` prefix
  //       (`^term-<slug>`); the SKILL's doc-intro block convention (`## 词条`
  //       section, one `- Name — definition ^term-<slug>` per line) uses these.
  // Ordinary anchored paragraphs never become terms (noise control — design
  // §4.2-A: terms are the intersection of explicit declaration + convention).
  // Frontmatter `terms:` was REJECTED (design §4.2-B: second source of truth
  // drifts from the body anchors).

  /**
   * One registered term. `anchor` is the edge-anchor form (`"#^id"`) so a
   * consumer resolves it against the SAME document's `paragraphs` index with
   * a plain equality lookup; `definition` is the ≤280-char cleaned paragraph
   * text (the hover-preview payload).
   */
  final case class WikiTerm(
    name: String, // primary name — the ` —`/`：`-prefix segment of the block
    aliases: List[String], // derived lookup keys (trailing parenthetical groups)
    rel: String, // containing document, vault-relative
    anchor: String, // edge form "#^<block-id>"
    line: Int, // 1-based full-file coordinates
    endLine: Int,
    source: String, // "glossary" | "doc"
    definition: String, // cleaned block text, ≤ParagraphMaxChars (hover payload)
    tags: List[WikiTermTag] = Nil // 词条标签 v2 — the three buckets, sorted; NEVER a lookup key
  )

  // ── Term tags (词条标签 v2, term-system batch;口径 = check_wiki_docs.py) ──
  // Syntax (fixed by the dispatch side, this is the execution face):
  //   `- 词条名（别名1，别名2） — 一句话定义。 #proj/stand #topic/term-index ^term-<slug>`
  // • exactly one `#proj/<slug>` and at least one `#topic/<slug>`, everything
  //   else `#<facet>/<value>` goes to `extra` (stored as "facet/value");
  // • the tag window is the stretch between the definition text and the
  //   trailing `^block-id` — a tag written AFTER the block id is not seen
  //   (Obsidian does not treat a mid-line `^id` as a block anchor at all, so
  //   that paragraph does not even become a term ⇒ violation `term-tag-missing`);
  // • `#x` inside an inline-code span is not a tag (and fenced lines never
  //   enter the paragraph index);
  // • buckets are deduplicated and sorted, so the JSON face is byte-identical
  //   across the Scala engine and the Python check script.
  // Tags are DECORATION: termKeys / selectTerm / the three resolution legs
  // never read them (existing contract preserved — tags must not change which
  // document a citation lands on).

  /**
   * One facet of a term's tag set. `facet` ∈ [[TagFacetProject]] |
   * [[TagFacetTopic]] | [[TagFacetExtra]]; `value` is the slug after the `/`
   * for project/topic and the whole `"facet/value"` (no `#`) for extra.
   */
  final case class WikiTermTag(facet: String, value: String)

  val TagFacetProject = "project"
  val TagFacetTopic = "topic"
  val TagFacetExtra = "extra"

  /**
   * Every `#<ns>/<value>` occurrence — two path segments only (`#facet/a/b`
   * yields `facet/a`, exactly like the Python `TERM_TAG_RE`). Assessment-order
   * parity matters: both sides scan left to right, non-overlapping.
   */
  private val TermTagRe = raw"#([A-Za-z0-9_\u4e00-\u9fa5.-]+)/([A-Za-z0-9_\u4e00-\u9fa5.-]+)".r
  private val InlineCodeSpanRe = raw"`[^`\n]*`".r

  /**
   * Tag window of one declaration: the RAW block body after its first
   * ` —`/`–`/`:`/`：` separator, i.e. exactly the stretch between the
   * definition text and the `^block-id` (the raw body handed in here already
   * has the block id stripped). No separator ⇒ empty window (that block is
   * no term anyway — `term-format` reports it).
   */
  def tagWindow(rawBlockBody: String): String =
    TermNameSepRe.findFirstMatchIn(rawBlockBody) match
      case Some(m) => rawBlockBody.substring(m.end)
      case None => ""

  /**
   * Tag window → the three-bucket tag list (project, then topic, then extra;
   * each bucket deduplicated and sorted). Inline-code spans are blanked out
   * first, so `#proj/x` written inside backticks is documentation, not a tag.
   */
  def termTagsOf(window: String): List[WikiTermTag] =
    val text = InlineCodeSpanRe.replaceAllIn(if window == null then "" else window, " ")
    val project = ListBuffer.empty[String]
    val topic = ListBuffer.empty[String]
    val extra = ListBuffer.empty[String]
    TermTagRe.findAllMatchIn(text).foreach { m =>
      val ns = m.group(1)
      val value = m.group(2)
      if ns == "proj" then project += value
      else if ns == "topic" then topic += value
      else extra += s"$ns/$value"
    }
    def bucket(facet: String, values: ListBuffer[String]): List[WikiTermTag] =
      values.distinct.sorted.map(v => WikiTermTag(facet, v)).toList
    bucket(TagFacetProject, project) ++ bucket(TagFacetTopic, topic) ++ bucket(TagFacetExtra, extra)

  end termTagsOf

  /**
   * The fixed three-bucket JSON face — all three keys always present, arrays
   * sorted, so the cross-language assertion compares field against field.
   */
  def termTagsJson(tags: List[WikiTermTag]): Json =
    Json.obj(
      TagFacetProject -> tags.filter(_.facet == TagFacetProject).map(_.value).asJson,
      TagFacetTopic -> tags.filter(_.facet == TagFacetTopic).map(_.value).asJson,
      TagFacetExtra -> tags.filter(_.facet == TagFacetExtra).map(_.value).asJson
    )

  /**
   * Inverse of [[termTagsJson]]; a payload without `tags` (older graph cache)
   * decodes to no tags.
   */
  def decodeTermTags(j: Json): List[WikiTermTag] =
    val c = j.hcursor
    def bucket(facet: String): List[WikiTermTag] =
      c.downField(facet).as[List[String]].toOption.getOrElse(Nil).map(v => WikiTermTag(facet, v))
    bucket(TagFacetProject) ++ bucket(TagFacetTopic) ++ bucket(TagFacetExtra)

  private val TermNameSepRe = raw"\s*[—–]\s*|\s*[:：]\s*".r

  /**
   * Glossary-document test — same rule as check_wiki_docs.py (R3): the rel's
   * basename stem (last extension stripped) contains "glossary".
   */
  def isGlossaryRel(rel: String): Boolean =
    val b = basename(rel)
    val dot = b.lastIndexOf('.')
    val stem = (if dot <= 0 then b else b.substring(0, dot)).toLowerCase
    stem.contains("glossary")

  /**
   * Terms declared by one parsed document. Glossary docs contribute every
   * block paragraph; other docs contribute only `^term-*` blocks. A block
   * whose text has no ` —`/`–`/`:`/`：` separator yields no name ⇒ NOT a term
   * (the check script flags it as `term-format`; the registry stays clean).
   */
  def termsOf(rel: String, parsed: ParsedDoc): List[WikiTerm] =
    val glossary = isGlossaryRel(rel)
    parsed.paragraphs.flatMap { p =>
      val declared = p.kind == "block" && p.anchor.startsWith("#^") &&
        (glossary || p.anchor.startsWith("#^term-"))
      if !declared then None
      else
        termFromParagraph(p, rel, if glossary then "glossary" else "doc", parsed.rawBlocks.getOrElse(p.anchor, p.text))
    }

  /**
   * One declaration → a term. `rawBlockBody` is the RAW paragraph body (block
   * id stripped, uncapped) the tag window is read from; `p.text` (cleaned,
   * capped) names the term and carries the hover definition.
   */
  private def termFromParagraph(p: WikiParagraph, rel: String, source: String, rawBlockBody: String): Option[WikiTerm] =
    // p.text is the cleaned, whitespace-collapsed block with the ^id already
    // stripped — the name segment is the text before the FIRST separator, with
    // list/heading markers stripped (same `^[#*-]+` rule as blockTitle and the
    // Python exporter; `- GCR — …` names the term GCR, not "- GCR").
    TermNameSepRe.findFirstMatchIn(p.text).flatMap { m =>
      val name = p.text.substring(0, m.start).trim.replaceAll(raw"^[#*-]+\s*", "").trim
      if name.isEmpty then None
      else
        Some(
          WikiTerm(
            name,
            termAliasKeys(name),
            rel,
            p.anchor,
            p.line,
            p.endLine,
            source,
            p.text,
            termTagsOf(tagWindow(rawBlockBody))
          )
        )
      end if
    }

  /**
   * Derived lookup keys from a primary name's TRAILING parenthetical group —
   * the glossary convention `名（全称）` / `Name (expansion)`. `DCL（DOMContentLoaded
   * 事件）` registers "dcl" and "domcontentloaded 事件" alongside the full
   * name, so the author's short form `[[DCL]]` resolves. Explicit `|` aliases
   * in DECLARATIONS were rejected — the pipe is the wikilink reference alias
   * separator; declarations keep zero new syntax.
   */
  private def termAliasKeys(name: String): List[String] =
    val t = name.trim
    val pairs = List('（' -> '）', '(' -> ')')
    pairs
      .collectFirst {
        case (open, close) if t.endsWith(close.toString) && t.lastIndexOf(open) > 0 =>
          val start = t.lastIndexOf(open)
          List(t.substring(0, start).trim, t.substring(start + 1, t.length - 1).trim)
            .filter(k => k.nonEmpty && k != t)
      }
      .getOrElse(Nil)
      .distinct

  /** All case-insensitive lookup keys of a term: primary + derived aliases. */
  def termKeys(t: WikiTerm): List[String] =
    (t.name :: t.aliases).map(_.trim.toLowerCase).distinct

  // ── Term selection (消解优先级裁定, design §4.1-A) ────────────────
  // `[[X]]` falls through to the term registry ONLY after every document leg
  // failed (exact rel → case-insensitive → unique basename — unchanged). The
  // registry itself rules ambiguity: a UNIQUE glossary hit wins over doc-intro
  // hits (R3 single-definition-source discipline); otherwise a unique hit
  // anywhere resolves; multiple same-tier hits never guess (same rule as the
  // basename leg — unresolved, tooltip candidates are the batch-2 face).

  sealed trait TermSelection

  object TermSelection:
    final case class Resolved(term: WikiTerm) extends TermSelection
    final case class Ambiguous(candidates: List[WikiTerm]) extends TermSelection
    case object NotFound extends TermSelection

  def selectTerm(name: String, terms: List[WikiTerm]): TermSelection =
    val key = name.trim.toLowerCase
    if key.isEmpty then TermSelection.NotFound
    else
      val hits = terms.filter(t => termKeys(t).contains(key))
      val glossaryHits = hits.filter(_.source == "glossary")
      if glossaryHits.sizeIs == 1 then TermSelection.Resolved(glossaryHits.head)
      else if glossaryHits.sizeIs > 1 then TermSelection.Ambiguous(glossaryHits)
      else if hits.sizeIs == 1 then TermSelection.Resolved(hits.head)
      else if hits.sizeIs > 1 then TermSelection.Ambiguous(hits)
      else TermSelection.NotFound

  /**
   * Link target → registry lookup key: the normalized target with a trailing
   * document extension stripped (`[[GCR]]` → "GCR.md" → "gcr").
   */
  def termTargetKey(normalizedTarget: String): String =
    val low = normalizedTarget.toLowerCase
    if low.endsWith(".markdown") then normalizedTarget.dropRight(".markdown".length)
    else if low.endsWith(".md") then normalizedTarget.dropRight(".md".length)
    else normalizedTarget

  def termJson(t: WikiTerm): Json =
    Json.obj(
      "name" -> t.name.asJson,
      "aliases" -> t.aliases.asJson,
      "source" -> t.source.asJson,
      "rel" -> t.rel.asJson,
      "anchor" -> t.anchor.asJson,
      "line" -> t.line.asJson,
      "endLine" -> t.endLine.asJson,
      "definition" -> t.definition.asJson,
      "tags" -> termTagsJson(t.tags)
    )

  /**
   * Inverse of [[termJson]] — the service-level term lookup rules over the
   * TTL-cached graph payload (no second scan path). A payload predating the
   * tag face (no `tags` key) decodes to an empty tag set, never to a failure.
   */
  def decodeTerm(j: Json): Option[WikiTerm] =
    val c = j.hcursor
    for
      name <- c.downField("name").as[String].toOption
      aliases <- c.downField("aliases").as[List[String]].toOption
      rel <- c.downField("rel").as[String].toOption
      anchor <- c.downField("anchor").as[String].toOption
      line <- c.downField("line").as[Int].toOption
      endLine <- c.downField("endLine").as[Int].toOption
      source <- c.downField("source").as[String].toOption
      definition <- c.downField("definition").as[String].toOption
    yield
      val tags = c.downField("tags").as[Json].toOption.map(decodeTermTags).getOrElse(Nil)
      WikiTerm(name, aliases, rel, anchor, line, endLine, source, definition, tags)

  // ── Graph assembly ───────────────────────────────────────────────

  /**
   * Normalize a link target to a vault-relative doc path (forward slashes,
   * leading "./" stripped, `.md` added when the target has no extension).
   */
  def normalizeTarget(target: String): String =
    var t = target.replace('\\', '/')
    while t.startsWith("./") do t = t.substring(2)
    if !t.toLowerCase.endsWith(".md") && !t.contains('.') then t + ".md"
    else t

  /**
   * Resolve one document's links against the vault's file list and build edges.
   * Resolution order (Obsidian-like): exact vault-relative path, then unique
   * basename match, then (词条引用批) the TERM REGISTRY — a target every
   * document leg failed, carrying no explicit anchor, uniquely hits a
   * registered term resolves to the term's document + its block anchor, so
   * `[[GCR]]` lands on the definition paragraph instead of a phantom node.
   * Unresolved targets still become phantom nodes (`stub=true`) so the graph
   * still shows the reference — Obsidian draws them the same way.
   */
  def buildEdges(
    project: String,
    device: String,
    fromRel: String,
    parsed: ParsedDoc,
    knownRels: Set[String],
    terms: List[WikiTerm] = Nil
  ): List[WikiEdge] =
    val byBasename = knownRels.groupBy(r => basename(r).stripSuffix(".md").toLowerCase)
    parsed.links.flatMap { case (rawTarget, anchor, kind, line) =>
      val target = normalizeTarget(rawTarget)
      val targetKey = target.toLowerCase
      val resolved =
        if knownRels.contains(target) || knownRels.contains(targetKey) then Some(target)
        else if knownRels.exists(_.toLowerCase == targetKey) then knownRels.find(_.toLowerCase == targetKey)
        else
          byBasename.get(basename(target).stripSuffix(".md").toLowerCase) match
            case Some(matches) if matches.sizeIs == 1 => Some(matches.head)
            case _ => None
      // Term fallback (third priority): only when EVERY document leg failed and
      // the author wrote no explicit anchor (`[[X#…]]` is a doc+anchor intent,
      // never a term citation). Doc priority is untouched — a same-name doc
      // resolved above and the term leg never runs.
      val (toId, termAnchor) = resolved match
        case Some(rel) => (nodeId(project, rel), None)
        case None =>
          if anchor.isDefined then (nodeId(project, target), None)
          else
            selectTerm(termTargetKey(target), terms) match
              case TermSelection.Resolved(t) => (nodeId(project, t.rel), Some(t.anchor))
              case _ => (nodeId(project, target), None)
      Some(WikiEdge(nodeId(project, fromRel), toId, kind, anchor.map(a => "#" + a).orElse(termAnchor), line))
    }
  end buildEdges

  def nodeId(project: String, rel: String): String = s"$project:${rel.replace('\\', '/')}"

  /** Node id for a phantom (unresolved) target — same namespace, flagged stub. */
  def phantomNode(project: String, device: String, rel: String): WikiDocNode =
    WikiDocNode(nodeId(project, rel), project, device, rel, basename(rel).stripSuffix(".md"), Nil, Nil, stub = true)

  /**
   * Cross-vault placeholder (#744-B): same shape as a phantom, but flagged
   * `external` so consumers count it as a cross-vault reference instead of a
   * broken link. `rel` is the target AS AUTHORED (vault-relative to the source
   * vault, e.g. "sub/docs/x.md" or a sibling vault's "glossary.md").
   */
  def externalNode(project: String, device: String, rel: String): WikiDocNode =
    phantomNode(project, device, rel).copy(external = true)

  /**
   * Classify a single-vault scan's phantom targets into cross-vault references
   * vs true broken links (#744-B). `foreignRels` = every rel reachable in OTHER
   * vaults of the same project, in BOTH forms: vault-relative ("glossary.md")
   * and vault-qualified ("sub/docs/x.md"). Phantom nodes whose authored rel
   * matches either form flip to `external=true`; the rest stay broken.
   */
  def classifyExternals(scan: VaultScan, foreignRels: Set[String]): VaultScan =
    if foreignRels.isEmpty then scan
    else
      val nodes =
        scan.nodes.map(n => if n.stub && !n.external && foreignRels.contains(n.rel) then n.copy(external = true) else n)
      scan.copy(nodes = nodes)

  /**
   * Build a full vault scan from (rel -> raw text) document pairs plus the
   * vault's attachment files (rel paths; content is never read). Attachments
   * join the resolution namespace so `[[paper.pdf]]` cites resolve like any
   * Obsidian link. Two passes (词条引用批): every document is parsed first,
   * the TERM REGISTRY derives from the paragraph indexes, then edges build
   * with the registry available for the third-priority term fallback. The
   * registry is per-vault — a term only resolves within its own vault
   * (cross-vault references stay on the external/broken classification).
   */
  def buildVaultScan(
    project: String,
    device: String,
    docs: List[(String, String)],
    attachments: List[String] = Nil
  ): VaultScan =
    val knownRels = docs.map(_._1).toSet ++ attachments.toSet
    val parsed = docs.map { case (rel, text) =>
      val (frontmatter, _, _) = frontmatterOf(text)
      val p = parseDoc(rel, text)
      (rel, frontmatter, p, termsOf(rel, p))
    }
    val allTerms = parsed.flatMap { case (_, _, _, ts) => ts }
    val nodes = ListBuffer.empty[WikiDocNode]
    val edges = ListBuffer.empty[WikiEdge]
    val phantom = scala.collection.mutable.LinkedHashMap.empty[String, WikiDocNode]
    parsed.foreach { case (rel, frontmatter, p, nodeTerms) =>
      nodes += WikiDocNode(
        id = nodeId(project, rel),
        project = project,
        device = device,
        rel = rel,
        title = p.title,
        headings = p.headings,
        blocks = p.blocks,
        stub = false,
        kind = "doc",
        docType = frontmatter.flatMap(_.get("type")).filter(_.nonEmpty),
        status = frontmatter.flatMap(_.get("status")).filter(_.nonEmpty),
        summary = p.summary,
        paragraphs = p.paragraphs,
        terms = nodeTerms
      )
      edges ++= buildEdges(project, device, rel, p, knownRels, allTerms)
    }
    attachments.foreach { rel =>
      nodes += WikiDocNode(
        id = nodeId(project, rel),
        project = project,
        device = device,
        rel = rel,
        title = basename(rel),
        headings = Nil,
        blocks = Nil,
        stub = false,
        kind = "attachment"
      )
    }
    edges.foreach { e =>
      if !nodes.exists(_.id == e.to) && !phantom.contains(e.to) then
        phantom(e.to) = phantomNode(project, device, e.to.drop(project.length + 1))
    }
    nodes ++= phantom.values
    VaultScan(nodes.toList, edges.toList, Nil, allTerms)
  end buildVaultScan

  // ── JSON encoding ────────────────────────────────────────────────

  def paragraphJson(p: WikiParagraph): Json =
    Json.obj(
      "anchor" -> p.anchor.asJson,
      "kind" -> p.kind.asJson,
      "title" -> p.title.asJson,
      "line" -> p.line.asJson,
      "endLine" -> p.endLine.asJson,
      "text" -> p.text.asJson
    )

  def nodeJson(n: WikiDocNode): Json =
    Json.obj(
      "id" -> n.id.asJson,
      "project" -> n.project.asJson,
      "device" -> n.device.asJson,
      "rel" -> n.rel.asJson,
      "pointer" -> (if !nebflow.core.project.ProjectStore.isSelfDevice(n.device) && !n.stub then
                      Json.obj("device" -> n.device.asJson, "path" -> n.rel.asJson)
                    else Json.Null),
      "title" -> n.title.asJson,
      "headings" -> n.headings.map(h => Json.obj("t" -> h.text.asJson, "line" -> h.line.asJson)).asJson,
      "blocks" -> n.blocks.map(b => Json.obj("id" -> b.id.asJson, "line" -> b.line.asJson)).asJson,
      "stub" -> n.stub.asJson,
      "kind" -> n.kind.asJson,
      "type" -> n.docType.map(_.asJson).getOrElse(Json.Null),
      "status" -> n.status.map(_.asJson).getOrElse(Json.Null),
      "summary" -> n.summary.map(_.asJson).getOrElse(Json.Null),
      "external" -> n.external.asJson,
      "paragraphs" -> n.paragraphs.map(paragraphJson).asJson,
      "terms" -> n.terms.map(termJson).asJson
    )

  def edgeJson(e: WikiEdge): Json =
    Json.obj(
      "from" -> e.from.asJson,
      "to" -> e.to.asJson,
      "kind" -> e.kind.asJson,
      "anchor" -> e.anchor.map(_.asJson).getOrElse(Json.Null),
      "line" -> e.line.asJson
    )
end WikiIndex
