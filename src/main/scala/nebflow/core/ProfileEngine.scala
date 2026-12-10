// scalafix:off DisableSyntax.return
package nebflow.core

import io.circe.Json
import io.circe.syntax.*

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.time.format.DateTimeFormatter
import java.time.{OffsetDateTime, ZoneOffset}

import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.util.matching.Regex

/**
 * `stand profile` 引擎（原生迁移自 `tools/stand-profile`）：
 * 读写 `<dataRoot>/profile-db/<ns>/<dim>.md`、`_decisions.md`、`CODES.md`、`INDEX.md`，
 * 提供 `get` / `list` / `match` / `evidence` / `calibrate` / `decide` / `check`。
 */
object ProfileEngine:

  final class ProfileError(message: String, val exitCode: Int = 1) extends RuntimeException(message)

  val Certificates: Set[String] = Set("verified", "supported", "contradicted", "insufficient")
  val Sources: Set[String] = Set("explicit", "inferred")
  val ConfidenceRank: Map[String, Int] = Map("low" -> 0, "medium" -> 1, "high" -> 2)
  val FourPieceTop: List[String] = List("dim", "name", "updated_at", "encoding", "update_mechanism", "fields")
  val FourPieceField: List[String] = List("value", "certificate", "confidence", "source", "evidence")
  val QuoteMax: Int = 80

  private val ObsRe: Regex =
    """^- (\d{4}-\d{2}-\d{2}) \[(verified|supported|contradicted|insufficient)\] (.+?)\s*—\s*quote:「(.+?)」\s*ptr:(.+?)\s*$""".r
  private val DLineRe: Regex = """(?m)^D-(\d+) \|""".r
  private val CodesRowRe: Regex = """(?m)^\| ([\w.*]+) \| (.+?) \|""".r
  private val DumpQuoteRe: Regex = """[:#\[\]{}&*!|>'\"%@`,]|^[-?]""".r

  final case class Observation(date: String, certificate: String, claim: String, quote: String, ptr: String):

    def asJson: Json = Json.obj(
      "date" -> date.asJson,
      "certificate" -> certificate.asJson,
      "claim" -> claim.asJson,
      "quote" -> quote.asJson,
      "ptr" -> ptr.asJson
    )

  /**
   * 保留键序的 frontmatter 模型：
   * scalars: top-level key -> String (or nested map in `nested`)
   */
  final case class Frontmatter(
    topOrder: ListBuffer[String],
    topScalars: mutable.Map[String, String],
    fieldsOrder: ListBuffer[String],
    fields: mutable.Map[String, mutable.LinkedHashMap[String, String]]
  ):
    def getTop(k: String): String = topScalars.getOrElse(k, "")
    def hasTop(k: String): Boolean = topScalars.contains(k) || (k == "fields" && topOrder.contains("fields"))

    def asJson: Json =
      val pairs = topOrder.toList.distinct.map { k =>
        if k == "fields" then
          val fPairs = fieldsOrder.toList.distinct.flatMap { fk =>
            fields.get(fk).map { m =>
              fk -> Json.obj(m.toList.map { case (ak, av) => ak -> av.asJson }*)
            }
          }
          k -> Json.obj(fPairs*)
        else k -> topScalars.getOrElse(k, "").asJson
      }
      Json.obj(pairs*)

  private def dbRoot(dataRoot: os.Path): os.Path = dataRoot / "profile-db"

  private def ensureDbRoot(dataRoot: os.Path): os.Path =
    val root = dbRoot(dataRoot)
    if !os.isDir(root) then throw ProfileError(s"profile-db directory not found: $root", 1)
    root

  private def parseScalar(s: String): String =
    val t = s.trim
    if t.length >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) then
      t.substring(1, t.length - 1).replace("\\\"", "\"")
    else t

  private def dumpScalar(v: String): String =
    if v.isEmpty || DumpQuoteRe.findFirstIn(v).isDefined || v != v.trim || v.contains(": ") then
      "\"" + v.replace("\"", "\\\"") + "\""
    else v

  def parseFrontmatter(text: String): (Option[Frontmatter], String) =
    val lines = text.split("\r?\n", -1).toList
    if lines.isEmpty || lines.head.trim != "---" then return (None, text)
    val endIdx = lines.indexWhere(_.trim == "---", 1)
    if endIdx < 0 then return (None, text)

    val topOrder = ListBuffer.empty[String]
    val topScalars = mutable.Map.empty[String, String]
    val fieldsOrder = ListBuffer.empty[String]
    val fields = mutable.Map.empty[String, mutable.LinkedHashMap[String, String]]

    var stack0 = ""
    var stack1 = ""

    lines.slice(1, endIdx).foreach { raw =>
      if raw.trim.nonEmpty then
        val indent = raw.takeWhile(_ == ' ').length
        val trimmed = raw.trim
        val colonIdx = trimmed.indexOf(':')
        val (key, valPart) =
          if colonIdx >= 0 then (trimmed.substring(0, colonIdx), trimmed.substring(colonIdx + 1))
          else (trimmed, "")
        if indent == 0 then
          if !topOrder.contains(key) then topOrder += key
          if valPart.trim.nonEmpty then
            topScalars(key) = parseScalar(valPart)
            stack0 = ""
            stack1 = ""
          else
            stack0 = key
            stack1 = ""
        else if indent == 2 && stack0.nonEmpty then
          if valPart.trim.nonEmpty then
            // two-level map (non-fields if any)
            stack1 = ""
          else
            if stack0 == "fields" && !fieldsOrder.contains(key) then
              fieldsOrder += key
              fields.getOrElseUpdate(key, mutable.LinkedHashMap.empty)
            stack1 = key
        else if indent == 4 && stack0 == "fields" && stack1.nonEmpty then
          val m = fields.getOrElseUpdate(stack1, mutable.LinkedHashMap.empty)
          m(key) = parseScalar(valPart)
    }

    val body = lines.drop(endIdx + 1).mkString("\n").dropWhile(_ == '\n')
    (Some(Frontmatter(topOrder, topScalars, fieldsOrder, fields)), body)
  end parseFrontmatter

  def dumpFrontmatter(fm: Frontmatter): String =
    val sb = new StringBuilder("---\n")
    fm.topOrder.toList.distinct.foreach { k =>
      if k == "fields" then
        sb.append("fields:\n")
        fm.fieldsOrder.toList.distinct.foreach { fk =>
          fm.fields.get(fk).foreach { attrs =>
            sb.append(s"  $fk:\n")
            attrs.foreach { case (ak, av) =>
              sb.append(s"    $ak: ${dumpScalar(av)}\n")
            }
          }
        }
      else sb.append(s"$k: ${dumpScalar(fm.topScalars.getOrElse(k, ""))}\n")
    }
    sb.append("---\n")
    sb.toString

  private def dimFiles(dataRoot: os.Path, nsFilter: Option[String] = None): List[os.Path] =
    val root = ensureDbRoot(dataRoot)
    os.list(root)
      .filter(p => os.isDir(p) && !p.last.startsWith("_") && nsFilter.forall(_ == p.last))
      .toList
      .sortBy(_.last)
      .flatMap { nsDir =>
        os.list(nsDir).filter(f => os.isFile(f) && f.last.endsWith(".md")).toList.sortBy(_.last)
      }

  private def findDim(dataRoot: os.Path, dimId: String): Option[(os.Path, Frontmatter, String, String)] =
    val dotIdx = dimId.indexOf('.')
    if dotIdx <= 0 then None
    else
      val ns = dimId.substring(0, dotIdx)
      val nsDir = ensureDbRoot(dataRoot) / ns
      if !os.isDir(nsDir) then None
      else
        os.list(nsDir)
          .filter(f => os.isFile(f) && f.last.endsWith(".md"))
          .toList
          .sortBy(_.last)
          .view
          .flatMap { f =>
            val raw = os.read(f)
            val (fmOpt, body) = parseFrontmatter(raw)
            fmOpt.filter(_.getTop("dim") == dimId).map(fm => (f, fm, body, raw))
          }
          .headOption

  private def parseObservations(body: String): List[Observation] =
    val out = ListBuffer.empty[Observation]
    var inObs = false
    body.split("\r?\n", -1).foreach { line =>
      if line.startsWith("## ") then inObs = line.startsWith("## 待裁定观测")
      else if inObs then
        line match
          case ObsRe(date, cert, claim, quote, ptr) =>
            out += Observation(date, cert, claim, quote, ptr)
          case _ => ()
    }
    out.toList

  private def nowIso(): String =
    OffsetDateTime.now(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'+08:00'"))

  private def todayStr(): String =
    OffsetDateTime.now(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))

  // ── Subcommands ───────────────────────────────────────────────────────

  def get(dataRoot: os.Path, dimId: String, field: Option[String], jsonMode: Boolean): Either[String, (Boolean, Any)] =
    findDim(dataRoot, dimId) match
      case None => Left(s"未找到维度：$dimId（stand profile list 看总目）")
      case Some((_, fm, _, raw)) =>
        field match
          case Some(fk) =>
            fm.fields.get(fk) match
              case None =>
                Left(s"维度 $dimId 无字段 $fk；现有字段：${fm.fieldsOrder.mkString(", ")}")
              case Some(attrs) =>
                if jsonMode then
                  Right((true, Json.obj(fk -> Json.obj(attrs.toList.map { case (k, v) => k -> v.asJson }*))))
                else Right((false, List(attrs.getOrElse("value", ""))))
          case None =>
            if jsonMode then Right((true, fm.asJson))
            else Right((false, List(raw.replaceAll("""\s+$""", ""))))

  def list(dataRoot: os.Path, nsFilter: Option[String], jsonMode: Boolean): (Boolean, Any) =
    val files = dimFiles(dataRoot, nsFilter)
    val rows = files.flatMap { f =>
      val (fmOpt, _) = parseFrontmatter(os.read(f))
      fmOpt.map { fm =>
        val dim = fm.getTop("dim")
        val name = fm.getTop("name")
        val updated = fm.getTop("updated_at")
        val high = fm.fields.count { case (_, attrs) => attrs.get("confidence").contains("high") }
        (dim, name, updated, fm.fields.size, high)
      }
    }
    if jsonMode then
      val arr = rows.map { case (dim, name, updated, totalF, high) =>
        Json.obj(
          "dim" -> dim.asJson,
          "name" -> name.asJson,
          "updated_at" -> updated.asJson,
          "fields" -> totalF.asJson,
          "high_confidence_fields" -> high.asJson
        )
      }
      (true, Json.arr(arr*))
    else
      val lines =
        if rows.isEmpty then List("(no dimensions)")
        else
          val hdr = "DIM | NAME | FIELDS (HIGH) | UPDATED_AT"
          hdr :: rows.map { case (d, n, u, f, h) => s"$d | $n | $f ($h) | $u" }
      (false, lines)

  def matchPattern(dataRoot: os.Path, pattern: String): (List[String], Option[String]) =
    val files = dimFiles(dataRoot)
    val eqIdx = pattern.indexOf('=')
    val (keyOpt, needle) =
      if eqIdx >= 0 then
        (Some(pattern.substring(0, eqIdx).trim.toLowerCase), pattern.substring(eqIdx + 1).trim.toLowerCase)
      else (None, pattern.trim.toLowerCase)

    val hits = ListBuffer.empty[String]
    var note: Option[String] = None

    def scan(matchByKey: Boolean): Unit =
      files.foreach { f =>
        val (fmOpt, _) = parseFrontmatter(os.read(f))
        fmOpt.foreach { fm =>
          val dim = fm.getTop("dim")
          fm.fieldsOrder.foreach { fk =>
            fm.fields.get(fk).foreach { attrs =>
              val v = attrs.getOrElse("value", "")
              val keyMatch = !matchByKey || keyOpt.forall(k => fk.toLowerCase == k || fk.toLowerCase.contains(k))
              if keyMatch && (v.toLowerCase.contains(needle) || fk.toLowerCase.contains(needle)) then
                hits += s"$dim.$fk = $v [${attrs.getOrElse("certificate", "")}/${attrs.getOrElse("confidence", "")}]"
            }
          }
        }
      }

    scan(matchByKey = keyOpt.isDefined)
    if hits.isEmpty && keyOpt.isDefined then
      note = Some(s"no field matching key '${keyOpt.get}'; falling back to all-field value match")
      scan(matchByKey = false)

    (hits.toList, note)

  def evidence(dataRoot: os.Path, target: String): Either[String, List[String]] =
    val files = dimFiles(dataRoot)
    val dotIdx = target.indexOf('.')
    val maybeExactDim = findDim(dataRoot, target)
    if maybeExactDim.isDefined then
      val (_, fm, body, _) = maybeExactDim.get
      val out =
        ListBuffer(s"== ${fm.getTop("dim")} (${fm.getTop("name")}) ==", s"updated_at: ${fm.getTop("updated_at")}")
      fm.fieldsOrder.foreach { fk =>
        fm.fields.get(fk).foreach { attrs =>
          out += s"  $fk = ${attrs.getOrElse("value", "")} [${attrs.getOrElse("certificate", "")}/${attrs.getOrElse("confidence", "")}/${attrs.getOrElse("source", "")}]"
          out += s"    evidence: ${attrs.getOrElse("evidence", "")}"
        }
      }
      val obs = parseObservations(body)
      if obs.nonEmpty then
        out += "  pending observations:"
        obs.foreach(o => out += s"    - ${o.date} [${o.certificate}] ${o.claim} — quote:「${o.quote}」 ptr:${o.ptr}")
      Right(out.toList)
    else if dotIdx > 0 then
      // Could be dim.field
      val matched = files.flatMap { f =>
        val (fmOpt, body) = parseFrontmatter(os.read(f))
        fmOpt.flatMap { fm =>
          val dim = fm.getTop("dim")
          if target.startsWith(dim + ".") then
            val fk = target.substring(dim.length + 1)
            fm.fields.get(fk).map(attrs => (fm, fk, attrs, parseObservations(body)))
          else None
        }
      }
      matched.headOption match
        case None => Left(s"未找到目标：$target")
        case Some((fm, fk, attrs, obs)) =>
          val ev = attrs.getOrElse("evidence", "")
          val out = ListBuffer(
            s"${fm.getTop("dim")}.$fk = ${attrs.getOrElse("value", "")}",
            s"  certificate: ${attrs.getOrElse("certificate", "")} | confidence: ${attrs.getOrElse("confidence", "")} | source: ${attrs.getOrElse("source", "")}",
            s"  evidence: $ev",
            "  trace: stand recall --readonly \"裁定\" | grep 'D-' ~/.stand/profile-db/_decisions.md"
          )
          if obs.nonEmpty then
            out += "  pending observations:"
            obs.foreach(o => out += s"    - ${o.date} [${o.certificate}] ${o.claim} — quote:「${o.quote}」 ptr:${o.ptr}")
          Right(out.toList)
    else Left(s"未找到目标：$target")

  def calibrate(dataRoot: os.Path, nsFilter: Option[String], jsonMode: Boolean): (Boolean, Any) =
    val items = dimFiles(dataRoot, nsFilter).flatMap { f =>
      val (fmOpt, body) = parseFrontmatter(os.read(f))
      fmOpt.toList.flatMap { fm =>
        val dim = fm.getTop("dim")
        parseObservations(body).map(o => (dim, o))
      }
    }
    if jsonMode then
      val arr = items.map { case (dim, o) =>
        Json.obj(
          "dim" -> dim.asJson,
          "date" -> o.date.asJson,
          "certificate" -> o.certificate.asJson,
          "claim" -> o.claim.asJson,
          "quote" -> o.quote.asJson,
          "ptr" -> o.ptr.asJson
        )
      }
      (true, Json.arr(arr*))
    else
      val lines =
        if items.isEmpty then List("(no pending observations)")
        else
          items.map { case (dim, o) =>
            s"$dim | ${o.date} [${o.certificate}] ${o.claim} — quote:「${o.quote}」 ptr:${o.ptr}"
          }
      (false, lines)

  def decide(
    dataRoot: os.Path,
    dimId: String,
    field: String,
    value: String,
    quote: String,
    source: String,
    confidence: String,
    certificateOpt: Option[String],
    note: Option[String]
  ): Either[String, String] =
    if quote.trim.isEmpty then return Left("judge 协议：裁定入库必须带 --quote（原文摘录），拒绝空 quote")
    val cert = certificateOpt.filter(_.nonEmpty).getOrElse(if source == "explicit" then "verified" else "supported")
    if !Certificates.contains(cert) then return Left(s"certificate 必须是 ${Certificates.toList.sorted.mkString("/")} 之一")
    if source == "inferred" && cert == "verified" then
      return Left("四值证书纪律：推断封顶 supported——source=inferred 不得给 verified（要 verified 请走显式裁定路）")
    if !ConfidenceRank.contains(confidence) then
      return Left(s"confidence 必须是 ${ConfidenceRank.keys.toList.sorted.mkString("/")} 之一")
    if !Sources.contains(source) then return Left(s"source 必须是 ${Sources.toList.sorted.mkString("/")} 之一")

    findDim(dataRoot, dimId) match
      case None => Left(s"未找到维度：$dimId")
      case Some((path, fm, body, _)) =>
        fm.fields.get(field) match
          case None => Left(s"维度 $dimId 无字段 $field（一期字段已建全；新字段请先手编文件）")
          case Some(old) =>
            decideWithField(dataRoot, dimId, field, value, quote, source, confidence, cert, note, path, fm, body, old)

  private def decideWithField(
    dataRoot: os.Path,
    dimId: String,
    field: String,
    value: String,
    quote: String,
    source: String,
    confidence: String,
    cert: String,
    note: Option[String],
    path: os.Path,
    fm: Frontmatter,
    body: String,
    old: mutable.LinkedHashMap[String, String]
  ): Either[String, String] =
    val oldConf = old.getOrElse("confidence", "low")
    if ConfidenceRank(confidence) < ConfidenceRank.getOrElse(oldConf, 0) then
      return Left(s"置信纪律：只升不降不隐——$dimId.$field 现为 $oldConf，降至 $confidence 被拒；降级请走 _archive/ 尸档（旧值同刻归档后重裁）")

    val contradicted = cert == "contradicted"
    val decPath = ensureDbRoot(dataRoot) / "_decisions.md"
    os.makeDir.all(decPath / os.up)

    val ch = FileChannel.open(
      decPath.toNIO,
      StandardOpenOption.CREATE,
      StandardOpenOption.READ,
      StandardOpenOption.WRITE
    )
    val did =
      try
        val lock = ch.lock()
        try
          val existing =
            if ch.size() == 0 then ""
            else
              ch.position(0)
              val buf = ByteBuffer.allocate(ch.size().toInt)
              while buf.hasRemaining && ch.read(buf) > 0 do ()
              new String(buf.array(), StandardCharsets.UTF_8)
          val nums = DLineRe.findAllMatchIn(existing).map(_.group(1).toInt).toList
          val dnum = if nums.isEmpty then 1 else nums.max + 1
          val id = f"D-$dnum%03d"
          val today = todayStr()
          val target = s"$dimId.$field"
          val oldVal = old.getOrElse("value", "")
          val effect =
            if contradicted then s"不覆盖现行值（旧值 '$oldVal' 保持有效）；矛盾证据留轴，旧值若被推翻走 _archive/ 尸档 + ⇢ 新裁"
            else
              val base = s"改写 $target：'$oldVal' → '$value'"
              note.filter(_.nonEmpty).map(n => s"$base；$n").getOrElse(base)
          val line = s"$id | $today | 裁定 | $target=$value [$cert] quote:「$quote」 | $effect\n"
          ch.position(ch.size())
          ch.write(ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)))
          ch.force(true)
          id
        finally lock.release()
      finally ch.close()

    if !contradicted then
      val quoteShort = if quote.length <= QuoteMax then quote else quote.take(QuoteMax) + "…"
      val oldEv = old.getOrElse("evidence", "")
      old("value") = value
      old("certificate") = cert
      old("confidence") = confidence
      old("source") = source
      old("evidence") = if oldEv.nonEmpty then s"$oldEv；$did quote:「$quoteShort」" else s"$did quote:「$quoteShort」"
      fm.topScalars("updated_at") = nowIso()
      os.write.over(path, dumpFrontmatter(fm) + body)
      Right(s"$did 已落轴；$dimId.$field 改写完成（$cert/$confidence/$source）")
    else Right(s"$did 已落轴（contradicted 不覆盖现行值；见决策轴）")
  end decideWithField

  private def loadCodeDomains(dataRoot: os.Path): Map[String, Map[String, Set[String]]] =
    val codesPath = ensureDbRoot(dataRoot) / "CODES.md"
    if !os.isFile(codesPath) then Map.empty
    else
      val text = os.read(codesPath)
      val out = mutable.Map.empty[String, mutable.Map[String, Set[String]]]
      CodesRowRe.findAllMatchIn(text).foreach { m =>
        val pat = m.group(1)
        val domain = m.group(2)
        val vals = domain.split("\\|").map(_.trim).filter(v => v.nonEmpty && !v.startsWith("…")).toSet
        val dot = pat.indexOf('.')
        if dot > 0 then
          val dimId = pat.substring(0, dot)
          val fname = pat.substring(dot + 1)
          out.getOrElseUpdate(dimId, mutable.Map.empty)(fname) = vals
      }
      out.view.mapValues(_.toMap).toMap

  def check(dataRoot: os.Path): (Int, List[String]) =
    val root = ensureDbRoot(dataRoot)
    val domains = loadCodeDomains(dataRoot)
    val files = dimFiles(dataRoot)
    val indexPath = root / "INDEX.md"
    val indexText = if os.isFile(indexPath) then os.read(indexPath) else ""

    val problems = ListBuffer.empty[String]
    files.foreach { f =>
      val tag = f.last
      val (fmOpt, body) = parseFrontmatter(os.read(f))
      fmOpt match
        case None => problems += s"$tag: frontmatter 缺失或无法解析"
        case Some(fm) =>
          FourPieceTop.foreach { k =>
            if !fm.hasTop(k) then problems += s"$tag: 四件套缺顶层字段 $k（编码形态/更新机制/置信度/时态）"
          }
          val dimId = fm.getTop("dim")
          if dimId.nonEmpty then
            val dot = dimId.indexOf('.')
            val ns = if dot > 0 then dimId.substring(0, dot) else ""
            val short = if dot > 0 then dimId.substring(dot + 1) else ""
            if !indexText.contains(dimId) && !indexText.contains(s"$ns/$short-") then
              problems += s"$tag: INDEX.md 未登记 $dimId"
          fm.fieldsOrder.foreach { fk =>
            fm.fields.get(fk).foreach { fv =>
              FourPieceField.foreach { k =>
                if fv.getOrElse(k, "").trim.isEmpty then problems += s"$tag: $dimId.$fk 四件套缺 $k"
              }
              val cert = fv.getOrElse("certificate", "")
              val src = fv.getOrElse("source", "")
              if cert.nonEmpty && !Certificates.contains(cert) then
                problems += s"$tag: $dimId.$fk certificate=$cert 非四值之一"
              if src.nonEmpty && !Sources.contains(src) then
                problems += s"$tag: $dimId.$fk source=$src 非 explicit/inferred 之一"
              if src == "inferred" && cert == "verified" then problems += s"$tag: $dimId.$fk 推断封顶 supported，不得 verified"
              val v = fv.getOrElse("value", "")
              val dimDomains = domains.getOrElse(dimId, Map.empty)
              dimDomains.foreach { case (fname, vals) =>
                if (fname == "*" || fname == fk) && v.nonEmpty && !vals.contains(v) && !v.startsWith("证据待补") then
                  problems += s"$tag: $dimId.$fk=$v 超出 CODES.md 值域 ${vals.toList.sorted}"
              }
            }
          }
          parseObservations(body).foreach { o =>
            if o.quote.trim.isEmpty then problems += s"$tag: 待裁定观测缺 quote（judge 协议）"
          }
    }

    val lines = problems.map(p => s"FAIL $p").toList :+
      s"— check 完成：${files.size} 个维度文件，${problems.size} 个问题（退出码 ${if problems.nonEmpty then 1 else 0}）"
    (if problems.nonEmpty then 1 else 0, lines)
  end check

end ProfileEngine
