package nebflow.gateway

import org.w3c.dom.{Document, Element}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets
import java.util.zip.{ZipEntry, ZipInputStream, ZipOutputStream}
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import javax.xml.transform.{OutputKeys, TransformerFactory}

import scala.collection.mutable
import scala.util.Try

/**
 * JVM 标准库（java.util.zip + javax.xml）实现的 OOXML 轻量写回修补器。
 * 保留原始压缩包内的样式表、图片资源、主题与未修改的部件，仅修补目标 XML 节点。
 */
private[gateway] object OfficeOoxmlPatcher:

  final case class DocxRun(text: String, bold: Boolean = false, italic: Boolean = false, highlight: Boolean = false)
  final case class DocxBlock(kind: String, runs: List[DocxRun])
  final case class XlsxCellEdit(sheetIndex: Int, row: Int, col: Int, value: String, isNumber: Boolean = false)

  private val WordNs = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
  private val XmlNs = XMLConstants.XML_NS_URI
  private val SpreadsheetNs = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
  private val PresentationNs = "http://schemas.openxmlformats.org/presentationml/2006/main"
  private val DrawingNs = "http://schemas.openxmlformats.org/drawingml/2006/main"
  private val RelsNs = "http://schemas.openxmlformats.org/package/2006/relationships"
  private val OfficeRelsNs = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
  private val ContentTypesNs = "http://schemas.openxmlformats.org/package/2006/content-types"

  private def newDocumentBuilder() =
    val dbf = DocumentBuilderFactory.newInstance()
    dbf.setNamespaceAware(true)
    dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    dbf.setFeature("http://xml.org/sax/features/external-general-entities", false)
    dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    dbf.setXIncludeAware(false)
    dbf.setExpandEntityReferences(false)
    dbf.newDocumentBuilder()

  private def parseXml(bytes: Array[Byte]): Document =
    newDocumentBuilder().parse(new ByteArrayInputStream(bytes))

  private def serializeXml(doc: Document): Array[Byte] =
    val tf = TransformerFactory.newInstance()
    Try(tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, ""))
    Try(tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, ""))
    val t = tf.newTransformer()
    t.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    t.setOutputProperty(OutputKeys.INDENT, "no")
    val out = new ByteArrayOutputStream()
    t.transform(new DOMSource(doc), new StreamResult(out))
    out.toByteArray

  private def readZipEntries(bytes: Array[Byte]): Either[String, mutable.LinkedHashMap[String, Array[Byte]]] =
    Try {
      val map = mutable.LinkedHashMap.empty[String, Array[Byte]]
      val zis = new ZipInputStream(new ByteArrayInputStream(bytes))
      try
        var entry = zis.getNextEntry
        val buf = new Array[Byte](8192)
        while entry != null do
          if !entry.isDirectory then
            val baos = new ByteArrayOutputStream()
            var n = zis.read(buf)
            while n > 0 do
              baos.write(buf, 0, n)
              n = zis.read(buf)
            map.put(entry.getName, baos.toByteArray)
          zis.closeEntry()
          entry = zis.getNextEntry
      finally zis.close()
      map
    }.toEither.left.map(e => s"Invalid OOXML zip archive: ${e.getMessage}")

  private def writeZipEntries(entries: mutable.LinkedHashMap[String, Array[Byte]]): Array[Byte] =
    val baos = new ByteArrayOutputStream()
    val zos = new ZipOutputStream(baos)
    try
      entries.foreach { case (name, data) =>
        val ze = new ZipEntry(name)
        zos.putNextEntry(ze)
        zos.write(data)
        zos.closeEntry()
      }
    finally zos.close()
    baos.toByteArray

  private def childElements(parent: Element): List[Element] =
    val list = parent.getChildNodes
    (0 until list.getLength).flatMap { i =>
      list.item(i) match
        case el: Element => Some(el)
        case _ => None
    }.toList

  private def firstElementByLocal(parent: Element, local: String): Option[Element] =
    val list = parent.getElementsByTagNameNS("*", local)
    if list.getLength > 0 then Some(list.item(0).asInstanceOf[Element]) else None

  // ── 1. Word (.docx) ────────────────────────────────────────────────────────

  def patchDocx(bytes: Array[Byte], blocks: List[DocxBlock]): Either[String, Array[Byte]] =
    readZipEntries(bytes).flatMap { entries =>
      entries.get("word/document.xml") match
        case None => Left("Missing word/document.xml in docx archive")
        case Some(docXmlBytes) =>
          Try {
            val doc = parseXml(docXmlBytes)
            val body = firstElementByLocal(doc.getDocumentElement, "body")
              .getOrElse(throw new IllegalStateException("Missing w:body in word/document.xml"))

            val sectPrOpt = childElements(body).find(_.getLocalName == "sectPr")
            childElements(body).foreach(child => body.removeChild(child))

            blocks.foreach { block =>
              val p = doc.createElementNS(WordNs, "w:p")
              val kind = block.kind.trim.toLowerCase(java.util.Locale.ROOT)

              kind match
                case "h1" =>
                  val pPr = doc.createElementNS(WordNs, "w:pPr")
                  val pStyle = doc.createElementNS(WordNs, "w:pStyle")
                  pStyle.setAttributeNS(WordNs, "w:val", "Heading1")
                  pPr.appendChild(pStyle)
                  p.appendChild(pPr)
                case "h2" =>
                  val pPr = doc.createElementNS(WordNs, "w:pPr")
                  val pStyle = doc.createElementNS(WordNs, "w:pStyle")
                  pStyle.setAttributeNS(WordNs, "w:val", "Heading2")
                  pPr.appendChild(pStyle)
                  p.appendChild(pPr)
                case "li" =>
                  val pPr = doc.createElementNS(WordNs, "w:pPr")
                  val pStyle = doc.createElementNS(WordNs, "w:pStyle")
                  pStyle.setAttributeNS(WordNs, "w:val", "ListParagraph")
                  pPr.appendChild(pStyle)
                  p.appendChild(pPr)
                case "callout" =>
                  val pPr = doc.createElementNS(WordNs, "w:pPr")
                  val shd = doc.createElementNS(WordNs, "w:shd")
                  shd.setAttributeNS(WordNs, "w:val", "clear")
                  shd.setAttributeNS(WordNs, "w:color", "auto")
                  shd.setAttributeNS(WordNs, "w:fill", "EEF2FA")
                  val pBdr = doc.createElementNS(WordNs, "w:pBdr")
                  val left = doc.createElementNS(WordNs, "w:left")
                  left.setAttributeNS(WordNs, "w:val", "single")
                  left.setAttributeNS(WordNs, "w:sz", "18")
                  left.setAttributeNS(WordNs, "w:space", "8")
                  left.setAttributeNS(WordNs, "w:color", "5B7FBF")
                  pBdr.appendChild(left)
                  pPr.appendChild(pBdr)
                  pPr.appendChild(shd)
                  p.appendChild(pPr)
                case _ => ()

              val effectiveRuns =
                if kind == "li" then
                  val firstText = block.runs.headOption.map(_.text).getOrElse("")
                  if firstText.startsWith("• ") then block.runs
                  else DocxRun("• ") :: block.runs
                else block.runs

              effectiveRuns.foreach { run =>
                val r = doc.createElementNS(WordNs, "w:r")
                val needBold = run.bold || kind == "h1" || kind == "h2"
                if needBold || run.italic || run.highlight then
                  val rPr = doc.createElementNS(WordNs, "w:rPr")
                  if needBold then rPr.appendChild(doc.createElementNS(WordNs, "w:b"))
                  if run.italic then rPr.appendChild(doc.createElementNS(WordNs, "w:i"))
                  if run.highlight then
                    val hl = doc.createElementNS(WordNs, "w:highlight")
                    hl.setAttributeNS(WordNs, "w:val", "yellow")
                    rPr.appendChild(hl)
                  r.appendChild(rPr)
                val t = doc.createElementNS(WordNs, "w:t")
                t.setAttributeNS(XmlNs, "xml:space", "preserve")
                t.setTextContent(run.text)
                r.appendChild(t)
                p.appendChild(r)
              }

              body.appendChild(p)
            }

            sectPrOpt.foreach(body.appendChild)
            entries.put("word/document.xml", serializeXml(doc))
            writeZipEntries(entries)
          }.toEither.left.map(e => s"Failed to patch docx: ${e.getMessage}")
    }

  // ── 2. Excel (.xlsx) ───────────────────────────────────────────────────────

  private[gateway] def colLetters(col0: Int): String =
    val sb = new StringBuilder
    var n = col0 + 1
    while n > 0 do
      val rem = (n - 1) % 26
      sb.append(('A' + rem).toChar)
      n = (n - 1) / 26
    sb.reverse.toString

  private def colIndexFromRef(ref: String): Int =
    var col = 0
    val letters = ref.takeWhile(_.isLetter).toUpperCase(java.util.Locale.ROOT)
    letters.foreach { ch =>
      col = col * 26 + (ch - 'A' + 1)
    }
    math.max(0, col - 1)

  private def resolveXlsxSheetPaths(entries: mutable.LinkedHashMap[String, Array[Byte]]): Map[Int, String] =
    val fromWorkbook = for
      wbBytes <- entries.get("xl/workbook.xml")
      relsBytes <- entries.get("xl/_rels/workbook.xml.rels")
    yield
      val relDoc = parseXml(relsBytes)
      val relMap = childElements(relDoc.getDocumentElement)
        .filter(_.getLocalName == "Relationship")
        .flatMap { rel =>
          val id = rel.getAttribute("Id")
          val target = rel.getAttribute("Target")
          Option.when(id.nonEmpty && target.nonEmpty) {
            val normalized =
              if target.startsWith("/") then target.stripPrefix("/")
              else if target.startsWith("xl/") then target
              else s"xl/$target"
            id -> normalized
          }
        }
        .toMap

      val wbDoc = parseXml(wbBytes)
      val sheetsEl = firstElementByLocal(wbDoc.getDocumentElement, "sheets")
      sheetsEl.toList
        .flatMap(childElements)
        .filter(_.getLocalName == "sheet")
        .zipWithIndex
        .flatMap { case (sheetEl, idx) =>
          val rid = sheetEl.getAttributeNS(OfficeRelsNs, "id")
          val fallbackRid = if rid.nonEmpty then rid else sheetEl.getAttribute("r:id")
          relMap.get(fallbackRid).map(idx -> _)
        }
        .toMap

    fromWorkbook.filter(_.nonEmpty).getOrElse {
      entries.keys
        .filter(k => k.startsWith("xl/worksheets/sheet") && k.endsWith(".xml"))
        .toList
        .sorted
        .zipWithIndex
        .map { case (p, i) => i -> p }
        .toMap
    }

  def patchXlsx(bytes: Array[Byte], edits: List[XlsxCellEdit]): Either[String, Array[Byte]] =
    if edits.isEmpty then Right(bytes)
    else
      readZipEntries(bytes).flatMap { entries =>
        Try {
          val sheetMap = resolveXlsxSheetPaths(entries)
          val grouped = edits.groupBy(_.sheetIndex)
          grouped.foreach { case (sheetIdx, sheetEdits) =>
            val targetPath = sheetMap.getOrElse(sheetIdx, s"xl/worksheets/sheet${sheetIdx + 1}.xml")
            val sheetBytes = entries
              .getOrElse(
                targetPath,
                throw new IllegalArgumentException(s"Sheet index $sheetIdx ($targetPath) not found")
              )
            val doc = parseXml(sheetBytes)
            val sheetData = firstElementByLocal(doc.getDocumentElement, "sheetData")
              .getOrElse(throw new IllegalStateException(s"Missing sheetData in $targetPath"))

            sheetEdits.foreach { edit =>
              val row1 = edit.row + 1
              val ref = s"${colLetters(edit.col)}$row1"
              val existingRows = childElements(sheetData).filter(_.getLocalName == "row")
              val rowEl = existingRows.find(_.getAttribute("r").toIntOption.contains(row1)).getOrElse {
                val created = doc.createElementNS(SpreadsheetNs, "row")
                created.setAttribute("r", row1.toString)
                val insertBefore = existingRows.find(_.getAttribute("r").toIntOption.exists(_ > row1))
                insertBefore match
                  case Some(next) => sheetData.insertBefore(created, next)
                  case None => sheetData.appendChild(created)
                created
              }

              val existingCells = childElements(rowEl).filter(_.getLocalName == "c")
              val cellEl = existingCells.find(_.getAttribute("r").equalsIgnoreCase(ref)).getOrElse {
                val created = doc.createElementNS(SpreadsheetNs, "c")
                created.setAttribute("r", ref)
                val insertBefore = existingCells.find(c => colIndexFromRef(c.getAttribute("r")) > edit.col)
                insertBefore match
                  case Some(next) => rowEl.insertBefore(created, next)
                  case None => rowEl.appendChild(created)
                created
              }

              val styleAttr = Option(cellEl.getAttribute("s")).filter(_.nonEmpty)
              while cellEl.hasChildNodes do cellEl.removeChild(cellEl.getFirstChild)
              styleAttr.foreach(s => cellEl.setAttribute("s", s))

              val parsedNum =
                if edit.isNumber then
                  val trimmed = edit.value.trim
                  trimmed.toDoubleOption.filter(d => !d.isNaN && !d.isInfinite).map(_ => trimmed)
                else None

              parsedNum match
                case Some(numStr) =>
                  cellEl.removeAttribute("t")
                  val v = doc.createElementNS(SpreadsheetNs, "v")
                  v.setTextContent(numStr)
                  cellEl.appendChild(v)
                case None =>
                  cellEl.setAttribute("t", "inlineStr")
                  val isEl = doc.createElementNS(SpreadsheetNs, "is")
                  val tEl = doc.createElementNS(SpreadsheetNs, "t")
                  tEl.setAttributeNS(XmlNs, "xml:space", "preserve")
                  tEl.setTextContent(edit.value)
                  isEl.appendChild(tEl)
                  cellEl.appendChild(isEl)
            }

            entries.put(targetPath, serializeXml(doc))
          }
          writeZipEntries(entries)
        }.toEither.left.map(e => s"Failed to patch xlsx: ${e.getMessage}")
      }

  // ── 3. PowerPoint (.pptx) Speaker Notes ────────────────────────────────────

  private def resolvePptxSlidePaths(entries: mutable.LinkedHashMap[String, Array[Byte]]): Map[Int, String] =
    val fromPres = for
      presBytes <- entries.get("ppt/presentation.xml")
      relsBytes <- entries.get("ppt/_rels/presentation.xml.rels")
    yield
      val relDoc = parseXml(relsBytes)
      val relMap = childElements(relDoc.getDocumentElement)
        .filter(_.getLocalName == "Relationship")
        .flatMap { rel =>
          val id = rel.getAttribute("Id")
          val target = rel.getAttribute("Target")
          Option.when(id.nonEmpty && target.nonEmpty) {
            val normalized =
              if target.startsWith("/") then target.stripPrefix("/")
              else if target.startsWith("ppt/") then target
              else s"ppt/$target"
            id -> normalized
          }
        }
        .toMap

      val presDoc = parseXml(presBytes)
      val sldIdLst = firstElementByLocal(presDoc.getDocumentElement, "sldIdLst")
      sldIdLst.toList
        .flatMap(childElements)
        .filter(_.getLocalName == "sldId")
        .zipWithIndex
        .flatMap { case (sldIdEl, idx) =>
          val rid = sldIdEl.getAttributeNS(OfficeRelsNs, "id")
          val fallbackRid = if rid.nonEmpty then rid else sldIdEl.getAttribute("r:id")
          relMap.get(fallbackRid).map(p => (idx + 1) -> p)
        }
        .toMap

    fromPres.filter(_.nonEmpty).getOrElse {
      entries.keys
        .filter(k => k.startsWith("ppt/slides/slide") && k.endsWith(".xml"))
        .toList
        .sortBy(k => k.stripPrefix("ppt/slides/slide").stripSuffix(".xml").toIntOption.getOrElse(Int.MaxValue))
        .zipWithIndex
        .map { case (p, i) => (i + 1) -> p }
        .toMap
    }

  private def resolveZipTarget(baseFilePath: String, relTarget: String): String =
    if relTarget.startsWith("/") then relTarget.stripPrefix("/")
    else
      val baseParts = baseFilePath.split("/").dropRight(1).toList
      val relParts = relTarget.split("/").toList
      val resolved = (baseParts ++ relParts).foldLeft(List.empty[String]) { (acc, seg) =>
        seg match
          case "" | "." => acc
          case ".." => if acc.nonEmpty then acc.dropRight(1) else acc
          case other => acc :+ other
      }
      resolved.mkString("/")

  private def updateNotesSlideXml(doc: Document, noteText: String): Unit =
    val spList = doc.getElementsByTagNameNS("*", "sp")
    val shapes = (0 until spList.getLength).map(spList.item(_).asInstanceOf[Element]).toList
    val bodySp = shapes
      .find { sp =>
        firstElementByLocal(sp, "ph").exists(_.getAttribute("type") == "body")
      }
      .orElse(shapes.lift(1))
      .orElse(shapes.headOption)
      .getOrElse(throw new IllegalStateException("No text shape in notesSlide"))

    val txBody = firstElementByLocal(bodySp, "txBody").getOrElse {
      val created = doc.createElementNS(PresentationNs, "p:txBody")
      created.appendChild(doc.createElementNS(DrawingNs, "a:bodyPr"))
      created.appendChild(doc.createElementNS(DrawingNs, "a:lstStyle"))
      bodySp.appendChild(created)
      created
    }

    childElements(txBody).filter(_.getLocalName == "p").foreach(p => txBody.removeChild(p))
    val lines = noteText.replace("\r\n", "\n").split("\n", -1).toList
    lines.foreach { line =>
      val p = doc.createElementNS(DrawingNs, "a:p")
      val r = doc.createElementNS(DrawingNs, "a:r")
      val rPr = doc.createElementNS(DrawingNs, "a:rPr")
      rPr.setAttribute("lang", "zh-CN")
      r.appendChild(rPr)
      val t = doc.createElementNS(DrawingNs, "a:t")
      t.setTextContent(line)
      r.appendChild(t)
      p.appendChild(r)
      txBody.appendChild(p)
    }

  private def minimalNotesSlideXml(noteText: String): Array[Byte] =
    val template =
      """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        |<p:notes xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
        |  <p:cSld>
        |    <p:spTree>
        |      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
        |      <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
        |      <p:sp>
        |        <p:nvSpPr><p:cNvPr id="2" name="Notes Placeholder"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
        |        <p:spPr/>
        |        <p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody>
        |      </p:sp>
        |    </p:spTree>
        |  </p:cSld>
        |</p:notes>""".stripMargin.getBytes(StandardCharsets.UTF_8)
    val doc = parseXml(template)
    updateNotesSlideXml(doc, noteText)
    serializeXml(doc)

  def patchPptxNotes(bytes: Array[Byte], notesBySlide1Based: Map[Int, String]): Either[String, Array[Byte]] =
    if notesBySlide1Based.isEmpty then Right(bytes)
    else
      readZipEntries(bytes).flatMap { entries =>
        Try {
          val slideMap = resolvePptxSlidePaths(entries)
          notesBySlide1Based.foreach { case (slideNum, noteText) =>
            val slidePath = slideMap.getOrElse(
              slideNum,
              throw new IllegalArgumentException(s"Slide $slideNum not found in presentation")
            )
            val slideFileName = slidePath.split("/").last
            val slideRelsPath = s"ppt/slides/_rels/$slideFileName.rels"
            val existingRelsDoc = entries.get(slideRelsPath).map(parseXml).getOrElse {
              val d = newDocumentBuilder().newDocument()
              val root = d.createElementNS(RelsNs, "Relationships")
              d.appendChild(root)
              d
            }

            val existingNotesRel = childElements(existingRelsDoc.getDocumentElement)
              .filter(_.getLocalName == "Relationship")
              .find(_.getAttribute("Type").endsWith("/notesSlide"))

            existingNotesRel match
              case Some(relEl) =>
                val notesPath = resolveZipTarget(slidePath, relEl.getAttribute("Target"))
                val notesBytes = entries.getOrElse(notesPath, minimalNotesSlideXml(noteText))
                val notesDoc = parseXml(notesBytes)
                updateNotesSlideXml(notesDoc, noteText)
                entries.put(notesPath, serializeXml(notesDoc))
              case None =>
                val notesPath = s"ppt/notesSlides/notesSlide$slideNum.xml"
                val notesRelsPath = s"ppt/notesSlides/_rels/notesSlide$slideNum.xml.rels"
                entries.put(notesPath, minimalNotesSlideXml(noteText))

                val nRelsDoc = newDocumentBuilder().newDocument()
                val nRoot = nRelsDoc.createElementNS(RelsNs, "Relationships")
                nRelsDoc.appendChild(nRoot)
                val sRel = nRelsDoc.createElementNS(RelsNs, "Relationship")
                sRel.setAttribute("Id", "rId1")
                sRel.setAttribute("Type", s"$OfficeRelsNs/slide")
                sRel.setAttribute("Target", s"../slides/$slideFileName")
                nRoot.appendChild(sRel)
                entries.put(notesRelsPath, serializeXml(nRelsDoc))

                val existingIds = childElements(existingRelsDoc.getDocumentElement)
                  .map(_.getAttribute("Id"))
                  .toSet
                var idx = 1
                while existingIds.contains(s"rId$idx") do idx += 1
                val newRel = existingRelsDoc.createElementNS(RelsNs, "Relationship")
                newRel.setAttribute("Id", s"rId$idx")
                newRel.setAttribute("Type", s"$OfficeRelsNs/notesSlide")
                newRel.setAttribute("Target", s"../notesSlides/notesSlide$slideNum.xml")
                existingRelsDoc.getDocumentElement.appendChild(newRel)
                entries.put(slideRelsPath, serializeXml(existingRelsDoc))

                entries.get("[Content_Types].xml").foreach { ctBytes =>
                  val ctDoc = parseXml(ctBytes)
                  val partName = s"/$notesPath"
                  val already = childElements(ctDoc.getDocumentElement)
                    .filter(_.getLocalName == "Override")
                    .exists(_.getAttribute("PartName") == partName)
                  if !already then
                    val ov = ctDoc.createElementNS(ContentTypesNs, "Override")
                    ov.setAttribute("PartName", partName)
                    ov.setAttribute(
                      "ContentType",
                      "application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"
                    )
                    ctDoc.getDocumentElement.appendChild(ov)
                    entries.put("[Content_Types].xml", serializeXml(ctDoc))
                }
          }
          writeZipEntries(entries)
        }.toEither.left.map(e => s"Failed to patch pptx notes: ${e.getMessage}")
      }

end OfficeOoxmlPatcher
