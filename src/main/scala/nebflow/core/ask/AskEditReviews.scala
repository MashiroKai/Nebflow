package nebflow.core.ask

import cats.effect.IO
import com.github.difflib.DiffUtils.diff
import nebflow.shared.NebflowLogger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/* ═══════════════════════════════════════════════════════════════════════════
 * File-bound Canvas Ask · 内联审阅账本（canvas-inline-diff-review 批，
 * 2026-11-16；调研结论见 delivery/canvas-inline-diff-review/research-inline-diff.md）。
 *
 * 模型 = Cursor 式「先应用、后审阅」（作者原话「agent编辑都是直接成功的。它
 * 可以每条同意 也可以一起统一」）：
 *   ask_edit / ask_write 调用即**直接落盘**（capture 闸全保留），同时入账一条
 *   待审变更；WS `askEditApplied` 推**聚合审阅态**（baseText=审阅基线、
 *   currentText=盘上现文、hunks=可审块表）→ 前端在 canvas 文件面渲染原文档
 *   内联 diff。审阅动作（WsAskHandlers 域）：
 *     accept（缺省 hunkId）= 全部接受：清账零写盘；
 *     accept(hunkId)       = 逐块接受：基线前移（该块标记已审，零写盘）；
 *     reject（缺省 hunkId）= 全部拒绝：回写 baseText（整体回退）；
 *     reject(hunkId)       = 逐块拒绝：回写「current 去掉该块」；
 *     dismiss              = 保留盘上现状、清账（冲突逃生口，零写盘）。
 *
 * 过期/并发闸（承接 canvas-ask-restricted-edit 的 stale 纪律）：任何 resolve
 * 动作前先验「盘上内容 == currentText」——审阅期间文件被外部改动（agent 他
 * 腿/用户编辑器/他机）即显式 stale 拒（Left 带 retry 指引），**绝不静默覆
 * 盖**。外部改动后的**下一次** ask_edit/ask_write 落盘前会把基线 rebase 到
 * 外部改后的内容（旧基线对应的回退已不安全——回写会抹掉外部改动）。
 *
 * 路径纪律（ask 写面收窄批 2026-11-18 修订；原 CAE-SCN-002 的「逐字相等 + 拒软链」
 * 换装为**身份归一**）：目标判决单一来源 = [[AskPathBoundary]]——`..` / 相对拼写 /
 * 绝对拼写 / 符号链接 / 大小写变体 / 别名挂载全部先归一（realpath + isSameFile），
 * 归一后 == 绑定文档 ⇒ 放行，其余一律拒（拒绝文案带「只编辑绑定文档」规则 + 转交
 * 主会话建议）。二进制/超帽/不存在仍拒；不创建、不删除、不移动文件。
 * 每条判决（放行 ∧ 拒绝）经 [[AskWriteAudit]] 落 `<dataRoot>/ask/audit.jsonl`。
 * 账本只在内存（进程重启即清——未决审阅是会话内语义）。
 * ═══════════════════════════════════════════════════════════════════════════ */

/** 一条已落盘的变更（审计行；审阅面看的是聚合态）。 */
final case class AskEditChange(
  id: String,
  sessionId: String,
  path: String,
  fileName: String,
  oldText: String,
  newText: String,
  createdAt: Long
)

/**
 * 一个可审块（0 起行号，按 base/current 各自文本切片；跨度含并块夹缝的
 * 未变行——夹缝两侧同文，回退无害；added/removed 仅计数面）。
 */
final case class AskEditHunk(
  id: String,
  oldStart: Int,
  oldCount: Int,
  newStart: Int,
  newCount: Int
):
  def added: Int = newCount
  def removed: Int = oldCount

/** 一个 ask 会话（= 一个绑定文件）的聚合审阅态。 */
final case class AskEditReview(
  path: String,
  fileName: String,
  baseText: String,
  currentText: String,
  changes: List[AskEditChange],
  updatedAt: Long,
  device: Option[String] = None
):
  def hunks: List[AskEditHunk] = AskEditReviews.hunksOf(baseText, currentText)

object AskEditReviews:

  /** 每会话在审变更上限（内存面防灌爆；超出要求先了结在审变更）。 */
  val MaxPendingChanges: Int = 20

  /** 单文件读写帽（chars；超过直接拒）。 */
  val MaxFileChars: Int = 512 * 1024

  /** 相邻 delta 间未变行 ≤ 此值并入同一可审块（与 unified diff context=2 直觉一致）。 */
  val HunkMergeGap: Int = 2

  private val logger = NebflowLogger.forName("nebflow.ask.edits")

  /** Device-aware remote Ask read/write delegate; installed by gateway with browse authorization. */
  trait RemoteBindingIo:
    def read(device: String, path: String): IO[Either[String, String]]
    def write(device: String, path: String, content: String): IO[Either[String, Unit]]
  @volatile var remoteBindingIo: Option[RemoteBindingIo] = None

  private val seq = new AtomicLong(0L)
  private val store = new ConcurrentHashMap[String, AskEditReview]().asScala
  private val locks = new ConcurrentHashMap[String, AnyRef]().asScala

  private def lockOf(sid: String): AnyRef = locks.getOrElseUpdate(sid, new Object)

  /** resolve 结果：仍在审（余下态）或已了结。 */
  sealed trait ResolveResult

  object ResolveResult:
    final case class Kept(review: AskEditReview) extends ResolveResult
    final case class Cleared(path: String) extends ResolveResult

  // ── capture：目标闸 + 快照 ────────────────────────────────────────────────
  // 目标闸（ask 写面收窄批 2026-11-18）：路径判决**单一来源** =
  // AskPathBoundary.decide（归一后同一份文档才放行；`..` / 相对 / 绝对 / 软链 /
  // 大小写 / 别名挂载全部收成同一身份读数）。本函数不再持任何字符串相等或
  // startsWith 判据——那是绕过面（静态闸 check-ask-write-scope.mjs 钉住）。
  // 每条判决（放行 ∧ 拒绝）都经 AskWriteAudit 留痕：身份/工具/目标/时间/结果。

  final case class Capture(path: String, fileName: String, oldText: String)

  def capture(sid: String, binding: AskBinding, path: String, tool: String): IO[Either[String, Capture]] =
    IO.blocking {
      def audit(canonical: String, allowed: Boolean, reason: String): Unit =
        AskWriteAudit.record(
          identity = sid,
          tool = tool,
          requested = Option(path).map(_.trim).getOrElse(""),
          canonical = canonical,
          allowed = allowed,
          reason = reason
        )
      def refuseMsg(msg: String, canonical: String): Left[String, Capture] =
        audit(canonical, allowed = false, reason = msg)
        Left(msg)
      def refuse(why: String, canonical: String = ""): Left[String, Capture] =
        refuseMsg(AskPathBoundary.refusal(why), canonical)
      if sid != binding.id then refuse("session does not own this binding")
      else if binding.device.nonEmpty then Left("remote Ask capture requires device-scoped byte service")
      else
        AskPathBoundary.decideSync(binding.file, path) match
          case d if d.refused => refuseMsg(d.reason, d.canonical)
          case d =>
            try
              val p: Path = Path.of(d.canonical)
              if !Files.isRegularFile(p) then refuse("the bound document is not a regular file", d.canonical)
              else
                val bytes = Files.readAllBytes(p)
                if bytes.length > MaxFileChars then
                  refuse(s"the document is larger than ${MaxFileChars} chars (ask edit face cap)", d.canonical)
                else if bytes.contains(0.toByte) then refuse("binary content (NUL byte) is not editable", d.canonical)
                else
                  val decoder = StandardCharsets.UTF_8.newDecoder()
                  try
                    val text = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString
                    audit(d.canonical, allowed = true, reason = "")
                    Right(Capture(d.canonical, binding.fileName, text))
                  catch case NonFatal(_) => refuse("binary content (not valid UTF-8) is not editable", d.canonical)
            catch
              case NonFatal(e) =>
                logger.warn(s"ask edit capture failed: ${e.getMessage}")
                refuse(
                  s"could not read the bound document (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})",
                  d.canonical
                )
      end if
    }
  end capture

  // ── 行机制（split 语义 = DiffUtil.splitLines 同式；core.ask 不引 core.tools，
  //    机制内联保持模块边界）──────────────────────────────────────────────────

  private def splitLines(content: String): List[String] =
    content.split("\\r?\\n", -1).toList

  private def detectLineSep(content: String): String =
    if content.contains("\r\n") then "\r\n" else "\n"

  /**
   * tmp + 原子 rename 写盘（分隔符随基线检测——split 已吃掉 \r\n，join 用原
   * 分隔符还原；混合退化为主导分隔符，DiffUtil.writeFile 同语义）。
   */
  private def writeAtomic(path: Path, content: String, lineSep: String): Unit =
    val tmp = Files.createTempFile(path.getParent, "ask-edit-", ".tmp")
    Files.write(tmp, content.getBytes(StandardCharsets.UTF_8))
    Files.move(
      tmp,
      path,
      java.nio.file.StandardCopyOption.REPLACE_EXISTING,
      java.nio.file.StandardCopyOption.ATOMIC_MOVE
    )

  private def writeBinding(
    binding: AskBinding,
    path: String,
    content: String,
    lineSep: String
  ): IO[Either[String, Unit]] =
    binding.device match
      case Some(device) =>
        remoteBindingIo match
          case Some(remote) => remote.write(device, path, content)
          case None => IO.pure(Left("remote Ask write is unavailable; source was not changed"))
      case None =>
        IO.blocking {
          try
            writeAtomic(Path.of(path), content, lineSep)
            Right(())
          catch
            case NonFatal(e) =>
              Left(s"could not write $path (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})")
        }

  /**
   * 可审块表：difflib deltas → 相邻未变行 ≤ HunkMergeGap 并块。**确定性单源**
   * ——askEditApplied 推送与 resolve 重算同一函数，同输入必同输出（id 序
   * h0..hN 稳定，前端逐块动作的 hunkId 由此对齐）。纯函数（局部可变量）。
   */
  def hunksOf(base: String, current: String): List[AskEditHunk] =
    val oldLines = splitLines(base).asJava
    val newLines = splitLines(current).asJava
    val deltas = diff(oldLines, newLines).getDeltas.asScala.toList.sortBy(_.getSource.getPosition)
    val out = ListBuffer.empty[AskEditHunk]
    var prevSrcEnd = -1
    deltas.foreach { delta =>
      val srcPos = delta.getSource.getPosition
      val srcEnd = srcPos + delta.getSource.size()
      val tgtPos = delta.getTarget.getPosition
      val tgtEnd = tgtPos + delta.getTarget.size()
      if prevSrcEnd >= 0 && srcPos - prevSrcEnd <= HunkMergeGap then
        // 并块：把上一块跨度拉到本 delta 尾（夹缝未变行进上下文，两侧同文，
        // 回退无害）。
        val prev = out.last
        out(out.length - 1) = prev.copy(
          oldCount = srcEnd - prev.oldStart,
          newCount = tgtEnd - prev.newStart
        )
      else out += AskEditHunk(s"h${out.length}", srcPos, srcEnd - srcPos, tgtPos, tgtEnd - tgtPos)
      prevSrcEnd = srcEnd
    }
    out.toList
  end hunksOf

  /** apply：capture → transform → **直接落盘** → 入账聚合审阅态。 */
  def applyChange(
    sid: String,
    binding: AskBinding,
    path: String,
    tool: String,
    transform: String => Either[String, String]
  ): IO[Either[String, AskEditReview]] =
    if binding.device.nonEmpty then
      IO.pure(Left("remote inline review is not available; use device-aware Edit/Write on the source pointer"))
    else
      capture(sid, binding, path, tool).flatMap {
        case Left(why) => IO.pure(Left(why))
        case Right(cap) =>
          IO.blocking {
            transform(cap.oldText) match
              case Left(why) => Left(why)
              case Right(newText) =>
                if newText == cap.oldText then Left("ask edit refused: no change (old and new content are identical)")
                else if newText.length > MaxFileChars then
                  Left(s"ask edit refused: new content exceeds ${MaxFileChars} chars cap")
                else
                  lockOf(sid).synchronized {
                    val prev = store.get(sid)
                    val chain = prev.map(_.changes).getOrElse(Nil)
                    if chain.size >= MaxPendingChanges then
                      Left(
                        s"ask edit refused: ${MaxPendingChanges} changes already awaiting review — resolve them first"
                      )
                    else
                      try
                        writeAtomic(Path.of(cap.path), newText, detectLineSep(cap.oldText))
                        val change = AskEditChange(
                          id = s"e${seq.incrementAndGet()}",
                          sessionId = sid,
                          path = cap.path,
                          fileName = cap.fileName,
                          oldText = cap.oldText,
                          newText = newText,
                          createdAt = System.currentTimeMillis()
                        )
                        // 基线续链：盘上仍 == 上一链顶 ⇒ 基线不动（聚合 diff 跨多次
                        // 编辑）；外部改动过 ⇒ rebase 到外部改后内容。
                        val baseText = prev match
                          case Some(p) if p.currentText == cap.oldText => p.baseText
                          case _ => cap.oldText
                        val review = AskEditReview(
                          path = cap.path,
                          fileName = cap.fileName,
                          baseText = baseText,
                          currentText = newText,
                          changes = (chain :+ change).takeRight(MaxPendingChanges),
                          updatedAt = change.createdAt,
                          device = binding.device
                        )
                        store.update(sid, review)
                        logger.info(s"ask edit applied: ${change.id} -> ${cap.path}")
                        Right(review)
                      catch
                        case NonFatal(e) =>
                          Left(
                            s"ask edit failed: could not write ${cap.path} (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})"
                          )
                    end if
                  }
          }
      }
  end applyChange

  /** 在列审阅态（askState 回放面）。 */
  def reviewFor(sid: String): Option[AskEditReview] = store.get(sid)

  private def readDisk(path: String): String =
    new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8)

  /**
   * 外部改动吸收（rebase）：agent 块 = diff(base, cur)；外部改动 = diff(cur, disk)。
   * 外部改动与任一 agent 块（cur 侧）重叠 ⇒ 无法安全分离 ⇒ Left（显式冲突，不覆盖）；
   * 否则把外部改动平移到 base 坐标施加到 base 上得新基线 base'（= 原基线 + 外部改动），
   * 于是 diff(base', disk) 只剩 agent 块：拒绝只撤 agent 块，外部改动行保留。
   */
  private[ask] def rebaseOnExternal(base: String, cur: String, disk: String): Either[String, String] =
    val bL = splitLines(base)
    val cL = splitLines(cur)
    val dL = splitLines(disk)
    // agent 块：(cur 侧起, cur 侧长, base 侧起, base 侧长)
    val agent = diff(bL.asJava, cL.asJava).getDeltas.asScala.toList
      .sortBy(_.getSource.getPosition)
      .map(d => (d.getTarget.getPosition, d.getTarget.size(), d.getSource.getPosition, d.getSource.size()))
    val ext = diff(cL.asJava, dL.asJava).getDeltas.asScala.toList.sortBy(_.getSource.getPosition)
    // cur 索引 → base 索引（仅在 agent 块之间的等同段内有效；调用方已排除重叠）。
    def mapIdx(p: Int): Int =
      agent.filter { case (cp, ct, _, _) => cp + ct <= p }.lastOption match
        case Some((cp, ct, bp, bs)) => p + (bp + bs) - (cp + ct)
        case None => p
    def clashes(ep: Int, es: Int): Boolean =
      agent.exists { case (cp, ct, _, _) =>
        val aEnd = cp + ct
        val eEnd = ep + es
        if es == 0 then cp < ep && ep < aEnd
        else if ct == 0 then ep < cp && cp < eEnd
        else ep < aEnd && cp < eEnd
      }
    if ext.exists(d => clashes(d.getSource.getPosition, d.getSource.size())) then
      Left(
        "file changed during review and the external edit overlaps a pending block — " +
          "cannot separate it safely; dismiss the review to keep the on-disk state, or resolve the file manually"
      )
    else
      val edits = ext
        .map { d =>
          val ep = d.getSource.getPosition
          val es = d.getSource.size()
          val dp = d.getTarget.getPosition
          val ds = d.getTarget.size()
          (mapIdx(ep), es, dL.slice(dp, dp + ds))
        }
        .sortBy(e => -e._1)
      val out = edits.foldLeft(bL) { case (acc, (bs, bl, repl)) =>
        acc.slice(0, bs) ++ repl ++ acc.slice(bs + bl, acc.length)
      }
      Right(out.mkString(detectLineSep(base)))

  /**
   * 盘上现文同步（零写盘）：盘上 == currentText ⇒ 原样；否则吸收外部改动（见
   * rebaseOnExternal）并把 currentText 换成盘上现文、入账。
   */
  private def resyncLocked(sid: String, review: AskEditReview): Either[String, AskEditReview] =
    try
      val disk = readDisk(review.path)
      if disk == review.currentText then Right(review)
      else
        rebaseOnExternal(review.baseText, review.currentText, disk).map { nb =>
          val u = review.copy(baseText = nb, currentText = disk, updatedAt = System.currentTimeMillis())
          store.update(sid, u)
          u
        }
    catch
      case NonFatal(e) =>
        Left(s"could not read ${review.path} (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})")

  /**
   * 动作前置（一律先同步盘上，零写盘）：
   *   · 整体动作（hunkId=None）⇒ 用同步后的审阅；
   *   · 逐块动作 ⇒ 按**内容**（base 侧 + cur 侧文本对）把旧块映射到同步后的块 id；
   *     同步后找不到或不唯一 ⇒ 显式拒绝（要求在新块表上重选），绝不猜。
   * 同步后无块 ⇒ None（审阅已了结）。
   */
  private def freshReview(
    sid: String,
    review0: AskEditReview,
    hunkId: Option[String]
  ): Either[String, Option[(AskEditReview, Option[String])]] =
    resyncLocked(sid, review0).flatMap { r =>
      if r.hunks.isEmpty then Right(None)
      else
        hunkId match
          case None => Right(Some((r, None)))
          case Some(hid) =>
            review0.hunks.find(_.id == hid) match
              case None => Right(Some((r, Some(hid)))) // 交由调用方报「无此块」
              case Some(old) =>
                val oldCur = splitLines(review0.currentText)
                val oldBase = splitLines(review0.baseText)
                val newCur = splitLines(r.currentText)
                val newBase = splitLines(r.baseText)
                def sig(h: AskEditHunk, base: List[String], cur: List[String]) =
                  (base.slice(h.oldStart, h.oldStart + h.oldCount), cur.slice(h.newStart, h.newStart + h.newCount))
                val want = sig(old, oldBase, oldCur)
                val found = r.hunks.filter(h => sig(h, newBase, newCur) == want)
                found match
                  case List(h) => Right(Some((r, Some(h.id))))
                  case _ =>
                    Left("file changed during review — the block list was refreshed from disk; pick the block again")
    }

  /**
   * 全部/逐块接受：hunkId=None 全收（清账零写盘）；Some(h)=该块标记已审
   * （基线前移，零写盘）。接受前同验盘上 == current——接受动作对过期审阅
   * 先同步盘上（freshReview）：过期审阅不再冲突，而是吸收外部改动后按新块表操作。
   */
  def accept(sid: String, hunkId: Option[String]): IO[Either[String, ResolveResult]] =
    IO.blocking {
      lockOf(sid).synchronized {
        store.get(sid) match
          case None => Left("accept failed: no pending review for this session")
          case Some(review0) =>
            freshReview(sid, review0, hunkId) match
              case Left(why) => Left(why)
              case Right(None) =>
                store.remove(sid)
                Right(ResolveResult.Cleared(review0.path))
              case Right(Some((review, hid))) =>
                hid match
                  case None =>
                    store.remove(sid)
                    Right(ResolveResult.Cleared(review.path))
                  case Some(hid) =>
                    review.hunks.find(_.id == hid) match
                      case None => Left(s"accept failed: no such hunk '$hid' in the pending review")
                      case Some(hunk) =>
                        val oldL = splitLines(review.baseText)
                        val newL = splitLines(review.currentText)
                        val newBase = (
                          oldL.slice(0, hunk.oldStart)
                            ++ newL.slice(hunk.newStart, hunk.newStart + hunk.newCount)
                            ++ oldL.slice(hunk.oldStart + hunk.oldCount, oldL.length)
                        ).mkString(detectLineSep(review.baseText))
                        val updated = review.copy(baseText = newBase, updatedAt = System.currentTimeMillis())
                        if updated.hunks.isEmpty then
                          store.remove(sid)
                          Right(ResolveResult.Cleared(review.path))
                        else
                          store.update(sid, updated)
                          Right(ResolveResult.Kept(updated))
      }
    }
  end accept

  /**
   * 全部/逐块拒绝：hunkId=None 整体回退（回写 baseText）；Some(h)=回写
   * 「current 去掉该块」。写前先同步盘上（freshReview）：外部改动已并入基线，
   * 拒绝只撤审阅块，外部改动行保留；与审阅块重叠的外部改动显式拒绝（绝不覆盖）。
   */
  def reject(sid: String, hunkId: Option[String]): IO[Either[String, ResolveResult]] =
    IO.blocking {
      lockOf(sid).synchronized {
        store.get(sid) match
          case None => Left("reject failed: no pending review for this session")
          case Some(review0) =>
            freshReview(sid, review0, hunkId) match
              case Left(why) => Left(why)
              case Right(None) =>
                store.remove(sid)
                Right(ResolveResult.Cleared(review0.path))
              case Right(Some((review, hid))) =>
                hid match
                  case None =>
                    try
                      writeAtomic(Path.of(review.path), review.baseText, detectLineSep(review.baseText))
                      store.remove(sid)
                      logger.info(s"ask edit review rejected (all reverted): ${review.path}")
                      Right(ResolveResult.Cleared(review.path))
                    catch
                      case NonFatal(e) =>
                        Left(
                          s"reject failed: could not write ${review.path} (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})"
                        )
                  case Some(hid) =>
                    review.hunks.find(_.id == hid) match
                      case None => Left(s"reject failed: no such hunk '$hid' in the pending review")
                      case Some(hunk) =>
                        val oldL = splitLines(review.baseText)
                        val newL = splitLines(review.currentText)
                        val newCurrent = (
                          newL.slice(0, hunk.newStart)
                            ++ oldL.slice(hunk.oldStart, hunk.oldStart + hunk.oldCount)
                            ++ newL.slice(hunk.newStart + hunk.newCount, newL.length)
                        ).mkString(detectLineSep(review.baseText))
                        try
                          writeAtomic(Path.of(review.path), newCurrent, detectLineSep(review.baseText))
                          val updated = review.copy(currentText = newCurrent, updatedAt = System.currentTimeMillis())
                          if updated.hunks.isEmpty then
                            store.remove(sid)
                            Right(ResolveResult.Cleared(review.path))
                          else
                            store.update(sid, updated)
                            Right(ResolveResult.Kept(updated))
                        catch
                          case NonFatal(e) =>
                            Left(
                              s"reject failed: could not write ${review.path} (${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)})"
                            )
      }
    }
  end reject

  /**
   * resync（审阅期间文件被外部改动后的「重试」= 重拉盘上 + 吸收外部改动 + 重算
   * 块表，零写盘）：盘上 == currentText ⇒ 原样（Kept）；否则外部改动并入基线
   * （见 rebaseOnExternal），agent 块原样保留可审；无块 ⇒ 了结（Cleared）。
   * 外部改动与 agent 块重叠 ⇒ 显式 Left（不覆盖、不猜）。
   */
  def resync(sid: String): IO[Either[String, ResolveResult]] =
    IO.blocking {
      lockOf(sid).synchronized {
        store.get(sid) match
          case None => Left("resync failed: no pending review for this session")
          case Some(review) =>
            resyncLocked(sid, review).flatMap { r =>
              if r.hunks.isEmpty then
                store.remove(sid)
                Right(ResolveResult.Cleared(r.path))
              else Right(ResolveResult.Kept(r))
            }
      }
    }

  /** dismiss：保留盘上现状、清账（冲突逃生口，零写盘）。 */
  def dismiss(sid: String): IO[Either[String, ResolveResult]] =
    IO.blocking {
      lockOf(sid).synchronized {
        store.get(sid) match
          case None => Left("dismiss failed: no pending review for this session")
          case Some(review) =>
            store.remove(sid)
            Right(ResolveResult.Cleared(review.path))
      }
    }

  /** spec 注入/卫生口：清某会话在审账。 */
  def resetForTest(sid: String): Unit = store.remove(sid)

end AskEditReviews
