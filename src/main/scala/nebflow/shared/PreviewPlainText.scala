package nebflow.shared

/**
 * Single-source plain-text sanitizer for session list previews (`lastPreview`).
 * Mirrors `web/js/chat/previewPlainText.js` so backend pre-truncation never slices
 * Stand tokens, `<report>`/`<details>` blocks, or Markdown syntax in half.
 */
object PreviewPlainText:

  private val ReportClosed = "(?is)<report\\b[^>]*>([\\s\\S]*?)</report>".r
  private val ReportTag = "(?is)</?report\\b[^>]*>".r
  private val DetailsClosed = "(?is)<details\\b[^>]*>[\\s\\S]*?</details>".r
  private val DetailsUnclosed = "(?is)<details\\b[^>]*>[\\s\\S]*$".r

  private val QuoteExpanded = "(?s)\\[引用\\s*·\\s*([^·\\n]+?)\\s*·[^\\n]*\\][\\s\\S]*?\\[引用结束\\s*·[^\\n]*\\]".r
  private val QuoteExpandedOpen = "(?s)\\[引用\\s*·\\s*([^·\\n]+?)\\s*·[^\\n]*\\][\\s\\S]*$".r

  private val UnresolvedQuote =
    "(?i)\\[(?:引用未能解析|unresolved\\s+quote)[：:]\\s*([^\\]]*)\\](?:[ \\t]*(?:原因|reason)[：:](?:[^\\n]*?请让发送方[^\\n]*?(?:重写|修正)[。！？]?|[^\\n]*))?".r
  private val UnresolvedQuoteOpen = "(?i)\\[(?:引用未能解析|unresolved\\s+quote)[：:]([^\\n]*)$".r

  private val MsgToken = "(?i)\\{\\{msg[：:]([^{}\\n]*)\\}\\}".r
  private val MsgTokenOpen = "(?i)\\{\\{msg[：:]([^\\n]*)$".r

  private val DelegateToken = "(?i)\\{\\{delegate[：:]([^{}\\n]*)\\}\\}".r
  private val DelegateTokenOpen = "(?i)\\{\\{delegate[：:]([^\\n]*)$".r

  private val TakeoverToken = "(?i)\\{\\{takeover[：:][^{}\\n]*\\}\\}".r
  private val TakeoverTokenOpen = "(?i)\\{\\{takeover[：:][^\\n]*$".r

  private val FenceClosed = "(?s)```([^\\n`]*)\\n?([\\s\\S]*?)```".r
  private val FenceOpen = "(?s)```([^\\n`]*)\\n?([\\s\\S]*)$".r

  private val HtmlBlockTag =
    "(?i)</?(?:p|div|br|hr|li|tr|td|th|h[1-6]|blockquote|pre|section|article|header|footer)\\b[^>]*>".r
  private val HtmlInlineTag = "(?i)</?[a-zA-Z][a-zA-Z0-9:-]*(?:\\s+[^>]*)?>".r
  private val HtmlOpenTail = "(?i)<[a-zA-Z][a-zA-Z0-9:-]*(?:\\s+[^>\\n]*)?$".r

  private val InlineCode = "`([^`\\n]+)`".r
  private val MdImage = "!\\[([^\\]]*)\\]\\([^)]*\\)".r
  private val MdLink = "\\[([^\\]]+)\\]\\([^)]*\\)".r
  private val MdBoldStar = "\\*\\*([^*\\n]+)\\*\\*".r
  private val MdBoldUnder = "__([^_\\n]+)__".r
  private val MdStrike = "~~([^~\\n]+)~~".r
  private val MdItalicStar = "(^|[\\s(（【「])\\*([^*\\n]+)\\*(?=$|[\\s.,!?;:，。！？；：)）】」])".r
  private val MdItalicUnder = "(^|[\\s(（【「])_([^_\\n]+)_(?=$|[\\s.,!?;:，。！？；：)）】」])".r
  private val MdTableSep = "(?m)^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*$".r
  private val MdHeading = "(?m)^\\s{0,3}#{1,6}\\s+".r
  private val MdQuote = "(?m)^\\s{0,3}>\\s?".r
  private val MdListUl = "(?m)^\\s{0,3}[-*+]\\s+".r
  private val MdListOl = "(?m)^\\s{0,3}\\d+\\.\\s+".r

  private def extractMsgShortName(inner: String): String =
    val s = Option(inner).getOrElse("").trim
    if s.isEmpty then ""
    else
      val pipeIdx = s.indexOf('|')
      if pipeIdx >= 0 then
        val raw = s.substring(pipeIdx + 1).replaceFirst("^\\\\+", "").trim
        if raw.isEmpty || raw == "未知" || raw.equalsIgnoreCase("unknown") then "" else raw
      else
        val spacePat = "^\\S+\\s+(.+)$".r
        s match
          case spacePat(rest) =>
            val raw = rest.trim
            if raw.isEmpty || raw == "未知" || raw.equalsIgnoreCase("unknown") then "" else raw
          case _ => ""

  private def formatMsgReplacement(inner: String): String =
    val shortName = extractMsgShortName(inner)
    if shortName.nonEmpty then s"[引用: $shortName]" else "[引用消息]"

  private def formatDelegateReplacement(inner: String): String =
    val s = Option(inner).getOrElse("").trim
    val pipeIdx = s.indexOf('|')
    if pipeIdx >= 0 then
      val name = s.substring(pipeIdx + 1).replaceFirst("^\\\\+", "").trim
      if name.nonEmpty then name else "[任务]"
    else "[任务]"

  private def formatFenceReplacement(lang: String, body: String): String =
    val l = Option(lang).getOrElse("").trim.toLowerCase
    if l == "mermaid" || l == "svg" then " [图表] "
    else if l == "uicard" then " [卡片] "
    else
      val firstLine = Option(body)
        .getOrElse("")
        .split("\\r?\\n")
        .iterator
        .map(_.trim)
        .find(_.nonEmpty)
      firstLine.fold(" [代码] ")(line => s" $line ")

  def toPlainPreview(text: String): String =
    if text == null || text.isEmpty then ""
    else
      var out = text

      // 1. Prefer <report>...</report> body when present
      val reportBodies = ReportClosed.findAllMatchIn(out).map(_.group(1).trim).filter(_.nonEmpty).toList
      out =
        if reportBodies.nonEmpty then reportBodies.mkString(" ")
        else ReportTag.replaceAllIn(out, " ")

      // 2. Strip <details>...</details>
      out = DetailsClosed.replaceAllIn(out, " ")
      out = DetailsUnclosed.replaceAllIn(out, " ")

      // 3. Stand card & command tokens
      out = QuoteExpanded.replaceAllIn(
        out,
        m =>
          val name = m.group(1).trim
          java.util.regex.Matcher.quoteReplacement(if name.nonEmpty then s" [引用: $name] " else " [引用消息] ")
      )
      out = QuoteExpandedOpen.replaceAllIn(
        out,
        m =>
          val name = m.group(1).trim
          java.util.regex.Matcher.quoteReplacement(if name.nonEmpty then s" [引用: $name] " else " [引用消息] ")
      )

      val innerMsg = "(?i)\\{\\{msg[：:]([^{}\\n]*)\\}\\}".r
      val innerMsgOpen = "(?i)\\{\\{msg[：:]([^}\\n]*)".r
      out = UnresolvedQuote.replaceAllIn(
        out,
        m =>
          val inner = Option(m.group(1)).getOrElse("")
          val rep = innerMsg.findFirstMatchIn(inner) match
            case Some(mm) => s" ${formatMsgReplacement(mm.group(1))} "
            case None => " [引用消息] "
          java.util.regex.Matcher.quoteReplacement(rep)
      )
      out = UnresolvedQuoteOpen.replaceAllIn(
        out,
        m =>
          val tail = Option(m.group(1)).getOrElse("")
          val rep =
            innerMsgOpen.findFirstMatchIn(tail).map(mm => extractMsgShortName(mm.group(1))).filter(_.nonEmpty) match
              case Some(sn) => s" [引用: $sn] "
              case None => " [引用消息] "
          java.util.regex.Matcher.quoteReplacement(rep)
      )

      out = MsgToken.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(s" ${formatMsgReplacement(m.group(1))} ")
      )
      out = MsgTokenOpen.replaceAllIn(
        out,
        m =>
          val sn = extractMsgShortName(m.group(1))
          java.util.regex.Matcher.quoteReplacement(if sn.nonEmpty then s" [引用: $sn] " else "")
      )

      out = DelegateToken.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(s" ${formatDelegateReplacement(m.group(1))} ")
      )
      out = DelegateTokenOpen.replaceAllIn(
        out,
        m =>
          val tail = Option(m.group(1)).getOrElse("")
          val pipeIdx = tail.indexOf('|')
          val rep =
            if pipeIdx >= 0 then
              val name = tail.substring(pipeIdx + 1).trim
              if name.nonEmpty then s" $name " else ""
            else ""
          java.util.regex.Matcher.quoteReplacement(rep)
      )

      out = TakeoverToken.replaceAllIn(out, " [浏览器接管] ")
      out = TakeoverTokenOpen.replaceAllIn(out, " [浏览器接管] ")

      // 4. Fenced code blocks
      out = FenceClosed.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(formatFenceReplacement(m.group(1), m.group(2)))
      )
      out = FenceOpen.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(formatFenceReplacement(m.group(1), m.group(2)))
      )

      // 5. HTML tags
      out = HtmlBlockTag.replaceAllIn(out, " ")
      out = HtmlInlineTag.replaceAllIn(out, "")
      out = HtmlOpenTail.replaceAllIn(out, "")

      // 6. Markdown syntax
      out = InlineCode.replaceAllIn(out, m => java.util.regex.Matcher.quoteReplacement(m.group(1)))
      out = MdImage.replaceAllIn(out, "[图片]")
      out = MdLink.replaceAllIn(out, m => java.util.regex.Matcher.quoteReplacement(m.group(1)))
      out = MdBoldStar.replaceAllIn(out, m => java.util.regex.Matcher.quoteReplacement(m.group(1)))
      out = MdBoldUnder.replaceAllIn(out, m => java.util.regex.Matcher.quoteReplacement(m.group(1)))
      out = MdStrike.replaceAllIn(out, m => java.util.regex.Matcher.quoteReplacement(m.group(1)))
      out = MdItalicStar.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(m.group(1) + m.group(2))
      )
      out = MdItalicUnder.replaceAllIn(
        out,
        m => java.util.regex.Matcher.quoteReplacement(m.group(1) + m.group(2))
      )
      out = MdTableSep.replaceAllIn(out, " ")
      out = MdHeading.replaceAllIn(out, "")
      out = MdQuote.replaceAllIn(out, "")
      out = MdListUl.replaceAllIn(out, "")
      out = MdListOl.replaceAllIn(out, "")
      out = out.replace('|', ' ')

      // 7. Collapse whitespace
      out.replaceAll("\\s+", " ").trim

  def toSnippet(text: String, maxLen: Int = 80): String =
    val cleaned = toPlainPreview(text)
    if cleaned.length > maxLen then cleaned.take(maxLen) + "…" else cleaned
