package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import nebflow.shared.ToolCall

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/**
 * 审批卡「真实 diff」预演器（authoritative-diff 批）：
 * 弹卡当刻读取目标设备上的现文件字节，按 Edit / Write / MultiEdit 的真实语义
 * 预演结果并计算 unified diff（[[DiffUtil.makeUnifiedDiff]] + [[EditResult.renderHunks]]）。
 *
 * - 新文件：全部为 `+` 行并标 `NewFile`
 * - 目标设备不可达 / 文件读不到 / 无法预演（如 Bash 命令）：返回 `Unavailable(reason)`，
 *   由前端如实标注原因并回退显示请求载荷
 */
object RealDiffPreview:

  val MaxPreviewBytes: Long = 4L * 1024 * 1024

  enum FileReadOutcome:
    case Found(content: String)
    case NotFound
    case Failed(reason: String)

  enum PreviewResult:
    case UnifiedDiff(text: String, added: Int, removed: Int)
    case NewFile(text: String, added: Int)
    case Unavailable(reason: String)

  private val FilePreviewTools = Set("Edit", "Write", "MultiEdit")

  def targetPathOf(call: ToolCall): String =
    val keys = List("file_path", "path", "target", "notebook_path")
    keys.flatMap(k => call.input(k).flatMap(_.asString)).find(_.trim.nonEmpty).map(_.trim).getOrElse("")

  def computeFromContent(call: ToolCall, outcome: FileReadOutcome): PreviewResult =
    call.name match
      case "Edit" => computeEdit(call.input, targetPathOf(call), outcome)
      case "Write" => computeWrite(call.input, outcome)
      case "MultiEdit" => computeMultiEdit(call.input, targetPathOf(call), outcome)
      case "Bash" =>
        PreviewResult.Unavailable("Bash 命令无法静态预演文件变更，回退显示请求载荷")
      case other =>
        PreviewResult.Unavailable(s"工具 $other 不支持文件 diff 预演")

  private def renderNewFile(content: String): PreviewResult.NewFile =
    val normalized = content.replace("\r\n", "\n")
    val lines = DiffUtil.splitLines(normalized)
    val diffText =
      if lines.isEmpty then "@@ -0,0 +0,0 @@"
      else s"@@ -0,0 +1,${lines.length} @@\n" + lines.map("+" + _).mkString("\n")
    PreviewResult.NewFile(diffText, lines.length)

  private def renderDiff(oldRaw: String, newNorm: String): PreviewResult =
    val oldNorm = oldRaw.replace("\r\n", "\n")
    val (added, removed) = DiffUtil.lineStats(oldNorm, newNorm)
    val hunks = DiffUtil.makeUnifiedDiff(oldNorm, newNorm)
    val text =
      if hunks.isEmpty then "(文件内容无变化)"
      else EditResult.renderHunks(hunks)
    PreviewResult.UnifiedDiff(text, added, removed)

  private def computeEdit(input: JsonObject, path: String, outcome: FileReadOutcome): PreviewResult =
    val oldString = input("old_string").flatMap(_.asString).getOrElse("")
    val newString = input("new_string").flatMap(_.asString).getOrElse("")
    val replaceAll = input("replace_all").flatMap(_.asBoolean).getOrElse(false)

    if oldString.isEmpty then
      outcome match
        case FileReadOutcome.NotFound => renderNewFile(newString)
        case FileReadOutcome.Found(raw) if raw.trim.isEmpty => renderNewFile(newString)
        case FileReadOutcome.Found(_) =>
          PreviewResult.Unavailable("目标文件已存在且非空，无法以空 old_string 创建")
        case FileReadOutcome.Failed(reason) => PreviewResult.Unavailable(reason)
    else
      outcome match
        case FileReadOutcome.NotFound =>
          PreviewResult.Unavailable(s"目标文件不存在：$path")
        case FileReadOutcome.Failed(reason) =>
          PreviewResult.Unavailable(reason)
        case FileReadOutcome.Found(raw) =>
          val content = raw.replace("\r\n", "\n")
          EditTool.applyEditToBuffer(content, oldString, newString, replaceAll) match
            case Right(updated) => renderDiff(content, updated)
            case Left(EditFailure.OldStringNotFound) =>
              PreviewResult.Unavailable("当前文件中未找到匹配的 old_string")
            case Left(EditFailure.NotUnique(count)) =>
              PreviewResult.Unavailable(s"old_string 在当前文件中匹配了 $count 处（需唯一或开启 replace_all）")
            case Left(EditFailure.EmptyOldString) =>
              PreviewResult.Unavailable("old_string 为空")

  private def computeWrite(input: JsonObject, outcome: FileReadOutcome): PreviewResult =
    input("content").flatMap(_.asString) match
      case None => PreviewResult.Unavailable("Write 缺少 content 参数")
      case Some(newContent) =>
        outcome match
          case FileReadOutcome.NotFound => renderNewFile(newContent)
          case FileReadOutcome.Failed(reason) => PreviewResult.Unavailable(reason)
          case FileReadOutcome.Found(raw) =>
            renderDiff(raw, newContent.replace("\r\n", "\n"))

  private def computeMultiEdit(input: JsonObject, path: String, outcome: FileReadOutcome): PreviewResult =
    val edits = input("edits").flatMap(_.asArray).getOrElse(Vector.empty)
    if edits.isEmpty then PreviewResult.Unavailable("MultiEdit 缺少 edits 列表")
    else
      outcome match
        case FileReadOutcome.NotFound => PreviewResult.Unavailable(s"目标文件不存在：$path")
        case FileReadOutcome.Failed(reason) => PreviewResult.Unavailable(reason)
        case FileReadOutcome.Found(raw) =>
          val init: Either[PreviewResult.Unavailable, String] = Right(raw.replace("\r\n", "\n"))
          val finalBuf = edits.foldLeft(init) { (acc, item) =>
            acc.flatMap { buf =>
              val obj = item.asObject.getOrElse(JsonObject.empty)
              val oldS = obj("old_string").flatMap(_.asString).getOrElse("")
              val newS = obj("new_string").flatMap(_.asString).getOrElse("")
              val repAll = obj("replace_all").flatMap(_.asBoolean).getOrElse(false)
              EditTool.applyEditToBuffer(buf, oldS, newS, repAll).left.map {
                case EditFailure.OldStringNotFound =>
                  PreviewResult.Unavailable("当前文件中未找到匹配的 old_string")
                case EditFailure.NotUnique(n) =>
                  PreviewResult.Unavailable(s"old_string 在当前文件中匹配了 $n 处")
                case EditFailure.EmptyOldString =>
                  PreviewResult.Unavailable("MultiEdit 中存在空 old_string")
              }
            }
          }
          finalBuf match
            case Left(unavail) => unavail
            case Right(updated) => renderDiff(raw, updated)

  def readLocalFile(pathStr: String): IO[FileReadOutcome] = IO.blocking {
    if pathStr.trim.isEmpty then FileReadOutcome.Failed("未提供目标文件路径")
    else
      try
        val p = Paths.get(pathStr)
        if !Files.exists(p) then FileReadOutcome.NotFound
        else if Files.isDirectory(p) then FileReadOutcome.Failed(s"目标路径是目录而非文件：$pathStr")
        else
          val size = Files.size(p)
          if size > MaxPreviewBytes then
            FileReadOutcome.Failed(s"目标文件过大（$size 字节 > 预演上限 $MaxPreviewBytes 字节）")
          else
            FileReadOutcome.Found(DiffUtil.readFile(p))
      catch
        case e: Throwable =>
          FileReadOutcome.Failed(s"读取本机文件失败：${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}")
  }

  def readRemoteFile(deviceName: String, remotePath: String): IO[FileReadOutcome] =
    RemoteExecutor.current match
      case None =>
        IO.pure(FileReadOutcome.Failed(s"目标设备 $deviceName 不可达（跨设备执行器未初始化）"))
      case Some(exec) =>
        exec.resolvePeerByName(deviceName).flatMap {
          case None =>
            IO.pure(FileReadOutcome.Failed(s"目标设备 $deviceName 不可达或未在线"))
          case Some(peer) =>
            exec.transferGetScoped(peer, remotePath).map {
              case Right(bytes) =>
                if bytes.length.toLong > MaxPreviewBytes then
                  FileReadOutcome.Failed(s"远端文件过大（${bytes.length} 字节 > 预演上限 $MaxPreviewBytes 字节）")
                else FileReadOutcome.Found(new String(bytes, StandardCharsets.UTF_8))
              case Left(err) =>
                val lower = err.toLowerCase
                if lower.contains("no such file") || lower.contains("not found") ||
                  lower.contains("does not exist") || lower.contains("nosuchfile")
                then FileReadOutcome.NotFound
                else FileReadOutcome.Failed(s"读取远端设备 $deviceName 文件失败：$err")
            }
        }

  def resolveTargetDevice(call: ToolCall, ctxOpt: Option[ToolContext]): Option[String] =
    val explicitRaw = call.input("device").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val explicitLocal = explicitRaw.exists(_.equalsIgnoreCase("local"))
    val explicitDevice = explicitRaw.filterNot(_.equalsIgnoreCase("local"))
    if explicitLocal then None
    else explicitDevice.orElse(ctxOpt.flatMap(_.defaultDevice))

  def previewIO(
    call: ToolCall,
    targetDeviceOpt: Option[String],
    isSelfDevice: String => Boolean = isSelfDeviceName,
    remoteFetcher: (String, String) => IO[FileReadOutcome] = readRemoteFile,
    includeBashUnavailable: Boolean = false
  ): IO[Option[PreviewResult]] =
    if FilePreviewTools.contains(call.name) then
      val path = targetPathOf(call)
      if path.isEmpty then IO.pure(Some(PreviewResult.Unavailable("未提供目标文件路径")))
      else
        val effectiveRemote = targetDeviceOpt.map(_.trim).filter(d => d.nonEmpty && !isSelfDevice(d))
        val fetchIO = effectiveRemote match
          case Some(dev) => remoteFetcher(dev, path)
          case None => readLocalFile(path)
        fetchIO.map(outcome => Some(computeFromContent(call, outcome)))
    else if call.name == "Bash" && includeBashUnavailable then
      IO.pure(Some(computeFromContent(call, FileReadOutcome.NotFound)))
    else IO.pure(None)

  private def isSelfDeviceName(deviceName: String): Boolean =
    try
      val selfName = nebflow.neblink.core.DeviceIdentity.selfDeviceNameOrHost
      deviceName.equalsIgnoreCase("local") || (selfName.nonEmpty && deviceName.equalsIgnoreCase(selfName))
    catch case _: Throwable => deviceName.equalsIgnoreCase("local")

end RealDiffPreview
