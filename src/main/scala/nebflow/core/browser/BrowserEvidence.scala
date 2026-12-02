package nebflow.core.browser

import nebflow.shared.EvidenceTemp

import java.nio.file.{Files, Path, StandardCopyOption}

import scala.util.Try
import scala.util.control.NonFatal

/*
 * BU P1 · evidence 接线（权威依据：vault 审计文档主线二 P1「取证链：截图与下载产物统一写
 * stand-evidence 命名空间，manifest.json 由 scripts/check-evidence-manifests.mjs 契约守卫
 * 对账（fail-closed 已实现）；浏览器任务零改造接入既有门禁」）。
 *
 * 形态：每张截图 / 每个下载产物一个自足 EvidenceTemp 批次（createBatch → 落文件 →
 * finishBatch），manifest.json 随批、无 .active ⇒ 7 天 TTL 可清扫；下载的持久原件留在
 * downloads/<session>/ 不动，stand-evidence 里是对账副本。失败路径也 finish（删 .active），
 * 杜绝「批次无文件也永不清扫」的滞留缺口。
 */
object BrowserEvidence:

  private val Project = "browser-use"
  private val MaxName = 80

  /** 证据文件名清洗：段白名单 [A-Za-z0-9][A-Za-z0-9._-]{0,79}（EvidenceTemp 段校验同形）。 */
  def evidenceName(raw: String): String =
    val cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_")
    val trimmed = if cleaned.length > MaxName then cleaned.take(MaxName) else cleaned
    if trimmed.isEmpty || !trimmed.substring(0, 1).matches("[A-Za-z0-9]") then
      ("e_" + trimmed).take(MaxName)
    else trimmed

  /** 截图取证：PNG 落进 stand-evidence 命名空间，返回绝对路径（失败上抛，调用方兜底旧目录）。 */
  def evidencePng(session: String, bytes: Array[Byte]): Path =
    withBatch("screenshot") { batch =>
      val file = batch.resolve(evidenceName(s"$session-${BrowserSessions.stamp()}.png"))
      Files.write(file, bytes)
      file
    }.fold(throw _, identity)

  /** 下载取证副本：副本写进 stand-evidence，源文件不动；失败给 None（调用方如实注记）。 */
  def evidenceCopy(task: String, source: Path, name: String): Option[Path] =
    withBatch(task) { batch =>
      val dest = batch.resolve(evidenceName(name))
      Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING)
      dest
    }.toOption

  /** 自足批次写入：createBatch → body 落文件 → finishBatch；失败路径同样 finish（防滞留批次）。 */
  private def withBatch[A](task: String)(body: Path => A): Either[Throwable, A] =
    var batch: Path = null
    try
      batch = EvidenceTemp.createBatch(Project, task)
      val result = body(batch)
      EvidenceTemp.finishBatch(batch)
      Right(result)
    catch
      case NonFatal(e) =>
        if batch != null then Try(EvidenceTemp.finishBatch(batch))
        Left(e)

end BrowserEvidence
