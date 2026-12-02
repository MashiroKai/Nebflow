package nebflow.core.browser

import io.circe.Json
import io.circe.syntax.*
import io.circe.parser.parse

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant

import scala.util.Try

/*
 * BU P1 · 批量下载清单驱动（权威依据：vault 审计文档主线二 P1「批量下载器：清单驱动——
 * 任务清单进队列，逐项过 paper-download 状态机（状态集复用），失败重试与断点续传，
 * 终局产出对账清单（沿用 MANIFEST 纪律）」）。
 *
 * 形态：清单是 ref 清单——引擎定位纪律是快照即真相，清单条目的 ref 必须来自当前会话
 * 最近一次 browser_snapshot；不做 url 条目（导航即杀 ref）。多页任务由模型分批提交
 * （每页 snapshot → 提交该页清单 → 同 batch_id 续跑）。
 *
 * 状态集复用 seed paper-download 六态中的五态；NO_PDF（页面上找不到 PDF 目标）属
 * 种子页爬路径，引擎 ref 驱动流不产生该态。
 */
object BrowserDownloadBatch:

  val StateSet: List[String] =
    List("SUCCESS", "NEEDS_LOGIN", "BLOCKED_ANTIBOT", "INVALID_PDF", "DOWNLOAD_FAILED")

  /** 不可自愈态：登录墙与反爬拦截不会因重试消失，一次即终态。 */
  val NoRetryStatuses: Set[String] = Set("NEEDS_LOGIN", "BLOCKED_ANTIBOT", "INVALID_PDF", "SUCCESS")

  final case class BatchItem(id: String, ref: String, expectMinBytes: Option[Long], expectPrefix: Option[String])

  final case class ItemRecord(
    index: Int,
    id: String,
    request: String,
    status: String,
    detail: String,
    file: Option[String],
    size: Long,
    attempts: Int,
    evidence: Option[String] = None
  ):
    def toJson: Json = Json.obj(
      "index" -> index.asJson,
      "id" -> id.asJson,
      "request" -> request.asJson,
      "status" -> status.asJson,
      "attempts" -> attempts.asJson,
      "file" -> file.fold(Json.Null)(_.asJson),
      "size" -> size.asJson,
      "detail" -> detail.asJson,
      "evidence" -> evidence.fold(Json.Null)(_.asJson)
    )

  final case class BatchReport(
    batchId: String,
    session: String,
    startedAt: String,
    finishedAt: String,
    manifestItems: Int,
    records: List[ItemRecord]
  ):
    def summary: Map[String, Int] =
      records.groupMapReduce(_.status)(_ => 1)(_ + _)
    def complete: Boolean =
      records.nonEmpty && records.forall(_.status == "SUCCESS")
    def toJson: Json = Json.obj(
      "batch" -> batchId.asJson,
      "session" -> session.asJson,
      "startedAt" -> startedAt.asJson,
      "finishedAt" -> finishedAt.asJson,
      "manifestItems" -> manifestItems.asJson,
      "summary" -> Json.obj(summary.map((k, v) => k -> v.asJson).toSeq*),
      "complete" -> complete.asJson,
      "records" -> Json.fromValues(records.map(_.toJson))
    )

  private val IdPattern = "^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$".r

  /** 清单解析：数组或 {"items":[...]}。任一条目非法即整单拒绝（fail-closed）。 */
  def parseManifest(text: String): Either[String, List[BatchItem]] =
    parse(text) match
      case Left(err) => Left(s"清单不是合法 JSON：${err.message.take(120)}")
      case Right(json) =>
        val value = json.hcursor.downField("items").focus.getOrElse(json)
        value.asArray match
          case None => Left("清单须为 JSON 数组或 {\"items\":[...]}。")
          case Some(items) =>
            if items.isEmpty then Left("清单为空。")
            else
              val decoded = items.map(decodeItem)
              val bad = decoded.collectFirst { case Left(m) => m }
              bad match
                case Some(m) => Left(m)
                case None =>
                  val list = decoded.collect { case Right(i) => i }.toList
                  val dup = list.map(_.id).groupBy(identity).collect { case (id, n) if n.size > 1 => id }
                  if dup.nonEmpty then Left(s"清单 id 重复：${dup.mkString(", ")}。")
                  else Right(list)

  private def decodeItem(j: Json): Either[String, BatchItem] =
    val c = j.hcursor
    for
      id <- c.get[String]("id").toOption.toRight("清单条目缺 id。")
      _ <- if IdPattern.matches(id) then Right(())
        else Left(s"清单条目 id 非法（须 [A-Za-z0-9][A-Za-z0-9._-]{0,79}）：${id.take(20)}。")
      _ <- if c.get[String]("url").toOption.isEmpty then Right(())
        else Left("清单条目不接受 url（导航即杀快照 ref）：先 browser_open+browser_snapshot，再以当前快照的 ref 提交清单。")
      refRaw <- c.get[String]("ref").toOption.toRight(s"清单条目缺 ref：$id（ref 须来自最近一次 browser_snapshot）。")
      ref <- BrowserPolicy.parseRef(refRaw).toRight(s"清单条目 ref 形状非法（须 e+数字）：$id。")
      minB = c.get[Long]("expect_min_bytes").toOption
      _ <- minB match
        case Some(m) if m < 1 => Left(s"清单条目 expect_min_bytes 须 ≥1：$id。")
        case _                => Right(())
      prefix = c.get[String]("expect_prefix").toOption
      _ <- prefix match
        case Some(p) if p.isEmpty || p.length > 16 => Left(s"清单条目 expect_prefix 须非空且 ≤16 字符：$id。")
        case _                                     => Right(())
    yield BatchItem(id, ref, minB, prefix)

  /**
   * 单文件校验（对账口径同 seed pdf-validate 的最小引擎面）：None = 过；Some = 不过。
   * 口径：0 字节即败；expect_min_bytes 不足败；expect_prefix 与文件头不符败。
   */
  def validate(size: Long, head: String, item: BatchItem): Option[String] =
    if size <= 0 then Some("empty file")
    else
      item.expectMinBytes.filter(size < _).map(min => s"size $size < expect_min_bytes $min").orElse {
        item.expectPrefix.filter(p => !head.startsWith(p)).map(p => s"head mismatch expect_prefix $p")
      }

  /** attempts 基线之上的续跑判定：仅 SUCCESS 跳过。 */
  def needsAttempt(rec: ItemRecord): Boolean = rec.status != "SUCCESS"

  /** 重试判定：不可自愈态不重试；可重试态在 attempts < retries+1 内再试（首跑+retries 次）。 */
  def shouldRetry(status: String, attempts: Int, retries: Int): Boolean =
    !NoRetryStatuses.contains(status) && attempts < retries + 1

  /**
   * 编排（纯）：逐条串行；续跑态 SUCCESS 直接沿用；其余按重试判定过 execute；
   * 每次尝试后 onProgress（按 id 覆盖的最新态列表，调用方落状态文件）；终局 BatchReport
   * （每条恰好一个终态记录，顺序同清单）。
   */
  def run(
    items: List[BatchItem],
    retries: Int,
    resumed: Map[String, ItemRecord],
    now: () => String,
    execute: (BatchItem, Int) => ItemRecord,
    onProgress: List[ItemRecord] => Unit,
    batchId: String,
    session: String
  ): BatchReport =
    val startedAt = now()
    val byId = scala.collection.mutable.LinkedHashMap.empty[String, ItemRecord]
    items.zipWithIndex.foreach { case (item, idx) =>
      val base = resumed.get(item.id)
      base.filterNot(needsAttempt) match
        case Some(done) => byId(item.id) = done
        case None =>
          var attempts = base.map(_.attempts).getOrElse(0)
          var latest = base.getOrElse(ItemRecord(idx, item.id, "-", "DOWNLOAD_FAILED", "pending", None, 0L, 0))
          var running = true
          while running do
            attempts += 1
            latest = execute(item, attempts).copy(index = idx)
            byId(item.id) = latest
            onProgress(byId.values.toList)
            if !shouldRetry(latest.status, attempts, retries) then running = false
    }
    BatchReport(batchId, session, startedAt, now(), items.size, byId.values.toList)

  // ── 状态文件（断点续传） ───────────────────────────────────────────

  /** 逐条落盘：批状态文件 downloads/<session>/batch-<batchId>.state.json。 */
  def saveState(file: Path, batchId: String, session: String, records: List[ItemRecord]): Unit =
    val json = Json.obj(
      "batchId" -> batchId.asJson,
      "session" -> session.asJson,
      "updatedAt" -> Instant.now.toString.asJson,
      "records" -> Json.fromValues(records.map(_.toJson))
    )
    Files.createDirectories(file.getParent)
    Files.writeString(file, json.spaces2, StandardCharsets.UTF_8)

  /** 读续跑态：按 id 索引；缺失 / 损坏 → 空（从头跑，不吞进度错误）。 */
  def loadState(file: Path): Map[String, ItemRecord] =
    if !Files.isRegularFile(file) then Map.empty
    else
      Try(parse(Files.readString(file, StandardCharsets.UTF_8))).toEither.flatMap(j => j) match
        case Right(json) =>
          val recs = json.hcursor.downField("records").values.getOrElse(Vector.empty)
          recs.flatMap(decodeRecord).map(r => r.id -> r).toMap
        case Left(_) => Map.empty

  private def decodeRecord(j: Json): Option[ItemRecord] =
    val c = j.hcursor
    for
      index <- c.get[Int]("index").toOption
      id <- c.get[String]("id").toOption
      status <- c.get[String]("status").toOption
      attempts <- c.get[Int]("attempts").toOption
    yield ItemRecord(
      index = index,
      id = id,
      request = c.get[String]("request").getOrElse("-"),
      status = status,
      detail = c.get[String]("detail").getOrElse(""),
      file = c.get[String]("file").toOption,
      size = c.get[Long]("size").getOrElse(0L),
      attempts = attempts,
      evidence = c.get[String]("evidence").toOption
    )

end BrowserDownloadBatch
