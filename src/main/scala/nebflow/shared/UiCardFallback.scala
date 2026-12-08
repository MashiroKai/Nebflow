package nebflow.shared

import io.circe.{Json, JsonObject, parser}

/**
 * Catalog v0 `uicard` schema validator and plain-markdown fallback converter.
 *
 * Used by text-only / non-Console channels (Mail, OutboundText for Feishu/Weixin, etc.)
 * to downgrade valid ```` ```uicard ```` blocks into readable Markdown:
 *   - `flow-h` / `flow-v` (<= 6 steps) -> ordered list
 *   - `tree` (2 levels)                 -> indented list
 *   - `compare` (<= 4 points/col)       -> two-column table
 *   - `kv`                              -> two-column table
 *   - Unknown type / over-limit / parse failure -> original fenced code block preserved verbatim.
 */
object UiCardFallback:

  private val MaxFlowSteps = 6
  private val MaxComparePoints = 4

  def downgrade(text: String): String =
    if text == null || !text.contains("```") then text
    else
      val lines = text.split("\n", -1)
      val out = new StringBuilder(text.length)
      var i = 0
      while i < lines.length do
        val line = lines(i)
        val trimmed = line.trim
        val tickCount = leadingBackticks(trimmed)
        if tickCount >= 3 && trimmed.substring(tickCount).trim.equalsIgnoreCase("uicard") then
          val bodyLines = scala.collection.mutable.ListBuffer.empty[String]
          var j = i + 1
          var closed = false
          while j < lines.length && !closed do
            val closeTrimmed = lines(j).trim
            val closeTicks = leadingBackticks(closeTrimmed)
            if closeTicks >= tickCount && closeTrimmed.substring(closeTicks).trim.isEmpty then
              closed = true
            else
              bodyLines += lines(j)
              j += 1
          if closed then
            val rawJson = bodyLines.mkString("\n")
            val replacement = toFallbackMarkdown(rawJson).getOrElse {
              lines.slice(i, j + 1).mkString("\n")
            }
            if out.nonEmpty then out.append('\n')
            out.append(replacement)
            i = j + 1
          else
            if out.nonEmpty then out.append('\n')
            out.append(line)
            i += 1
        else
          if out.nonEmpty then out.append('\n')
          out.append(line)
          i += 1
      end while
      out.toString

  def toFallbackMarkdown(rawJson: String): Option[String] =
    parser.parse(rawJson).toOption.flatMap(_.asObject).flatMap(renderObject)

  private def leadingBackticks(s: String): Int =
    var n = 0
    while n < s.length && s.charAt(n) == '`' do n += 1
    n

  private def nonEmptyStr(obj: JsonObject, key: String): Option[String] =
    obj(key).flatMap(_.asString).map(_.trim).filter(_.nonEmpty)

  private def scalarStr(json: Json): Option[String] =
    if json.isString then json.asString.map(_.trim).filter(_.nonEmpty)
    else if json.isNumber || json.isBoolean then Some(json.noSpaces)
    else None

  private def escapeCell(s: String): String =
    s.replace("|", "\\|").replace("\r", "").replace("\n", " ")

  private def renderObject(obj: JsonObject): Option[String] =
    val cardType = nonEmptyStr(obj, "type")
    val title = nonEmptyStr(obj, "title")
    val cap = nonEmptyStr(obj, "cap")
    val bodyOpt: Option[String] = cardType.flatMap {
      case "flow-h" | "flow-v" => renderFlow(obj)
      case "tree"              => renderTree(obj)
      case "compare"           => renderCompare(obj)
      case "kv"                => renderKv(obj)
      case _                   => None
    }
    bodyOpt.map { body =>
      val sb = new StringBuilder
      title.foreach(t => sb.append("**").append(t).append("**\n\n"))
      sb.append(body)
      cap.foreach(c => sb.append("\n\n> ").append(c))
      sb.toString
    }

  private def renderFlow(obj: JsonObject): Option[String] =
    for
      steps <- obj("steps").flatMap(_.asArray)
      if steps.nonEmpty && steps.size <= MaxFlowSteps
      parsed <- traverseOpt(steps.toList) { stepJson =>
        for
          sObj <- stepJson.asObject
          t <- nonEmptyStr(sObj, "t")
          s = nonEmptyStr(sObj, "s")
        yield (t, s)
      }
    yield parsed.zipWithIndex
      .map { case ((t, sOpt), idx) =>
        sOpt match
          case Some(s) => s"${idx + 1}. **$t** — $s"
          case None    => s"${idx + 1}. **$t**"
      }
      .mkString("\n")

  private def renderTree(obj: JsonObject): Option[String] =
    for
      rootObj <- obj("root").flatMap(_.asObject)
      rootT <- nonEmptyStr(rootObj, "t")
      children <- obj("children").flatMap(_.asArray)
      parsedChildren <- traverseOpt(children.toList) { childJson =>
        for
          cObj <- childJson.asObject
          if cObj("children").isEmpty // v0: strictly 2 levels
          t <- nonEmptyStr(cObj, "t")
          s = nonEmptyStr(cObj, "s")
        yield (t, s)
      }
    yield
      val header = s"- **$rootT**"
      val rows = parsedChildren.map {
        case (t, Some(s)) => s"  - $t — $s"
        case (t, None)    => s"  - $t"
      }
      (header :: rows).mkString("\n")

  private def parseColumn(colJson: Json): Option[(String, List[String])] =
    for
      cObj <- colJson.asObject
      t <- nonEmptyStr(cObj, "t")
      pts <- cObj("points").flatMap(_.asArray)
      if pts.size <= MaxComparePoints
      parsedPts <- traverseOpt(pts.toList) { p =>
        scalarStr(p).orElse {
          p.asObject.flatMap { po =>
            nonEmptyStr(po, "t").map { pt =>
              nonEmptyStr(po, "s").fold(pt)(ps => s"$pt ($ps)")
            }
          }
        }
      }
    yield (t, parsedPts)

  private def renderCompare(obj: JsonObject): Option[String] =
    for
      leftJson <- obj("left")
      rightJson <- obj("right")
      (lt, lPts) <- parseColumn(leftJson)
      (rt, rPts) <- parseColumn(rightJson)
    yield
      val rows = lPts.size.max(rPts.size)
      val header = s"| ${escapeCell(lt)} | ${escapeCell(rt)} |"
      val sep = "|---|---|"
      val body = (0 until rows).map { i =>
        val l = if i < lPts.size then escapeCell(lPts(i)) else ""
        val r = if i < rPts.size then escapeCell(rPts(i)) else ""
        s"| $l | $r |"
      }
      (header :: sep :: body.toList).mkString("\n")

  private def renderKv(obj: JsonObject): Option[String] =
    for
      items <- obj("items").flatMap(_.asArray)
      if items.nonEmpty
      parsed <- traverseOpt(items.toList) { itemJson =>
        for
          iObj <- itemJson.asObject
          k <- nonEmptyStr(iObj, "k")
          v <- iObj("v").flatMap(scalarStr)
          s = nonEmptyStr(iObj, "s")
        yield (k, v, s)
      }
    yield
      val header = "| Key | Value |"
      val sep = "|---|---|"
      val rows = parsed.map { case (k, v, sOpt) =>
        val valCell = sOpt.fold(v)(s => s"$v ($s)")
        s"| ${escapeCell(k)} | ${escapeCell(valCell)} |"
      }
      (header :: sep :: rows).mkString("\n")

  private def traverseOpt[A, B](xs: List[A])(f: A => Option[B]): Option[List[B]] =
    val buf = scala.collection.mutable.ListBuffer.empty[B]
    var ok = true
    val it = xs.iterator
    while it.hasNext && ok do
      f(it.next()) match
        case Some(b) => buf += b
        case None    => ok = false
    if ok then Some(buf.toList) else None
