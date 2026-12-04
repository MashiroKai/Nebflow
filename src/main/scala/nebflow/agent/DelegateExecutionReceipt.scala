package nebflow.agent

import nebflow.shared.{ContentBlock, Message}

/**
 * Delegate 终态工具轨迹客观回执（#4008 D）：
 * 从真实 `ToolUse` / `ToolResult` 消息块聚合本轮执行设备、平台与成功/失败计数，
 * 附在交付给父会话的 delegate 终态载荷头部：
 *   `[Execution Receipt: device=..., platform=..., bash_ok=N, write_ok=N, errors=M]`
 * 仅当 `errors > 0 && bash_ok == 0 && write_ok == 0` 时附加 `ENGINE_VERIFICATION_WARNING`，
 * 禁止父会话将零成功执行的任务转述为「已处理」；纯只读问答零误伤。
 */
object DelegateExecutionReceipt:

  final case class Summary(
    devices: List[String],
    platform: Option[String],
    bashOk: Int,
    writeOk: Int,
    errors: Int
  )

  private val ExecutedDevicePattern = """\[executed on device=([^,\]]+)(?:,\s*platform=([^\]]+))?\]""".r

  private def localPlatformName: String =
    val osLower = sys.props.getOrElse("os.name", "").toLowerCase
    if osLower.contains("win") then "windows"
    else if osLower.contains("mac") then "macos"
    else if osLower.contains("nux") || osLower.contains("nix") then "linux"
    else "unknown"

  def summarize(
    messages: List[Message],
    defaultDevice: Option[String] = None,
    defaultPlatform: Option[String] = None
  ): Summary =
    val toolCalls = scala.collection.mutable.Map.empty[String, (String, Option[String])]
    val devices = scala.collection.mutable.LinkedHashSet.empty[String]
    var detectedPlatform: Option[String] = defaultPlatform.map(_.trim).filter(_.nonEmpty)
    var bashOk = 0
    var writeOk = 0
    var errors = 0

    messages.foreach { msg =>
      msg.content match
        case Right(blocks) =>
          blocks.foreach {
            case ContentBlock.ToolUse(id, name, input, _) =>
              val dev = input("device").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
              toolCalls.update(id, (name, dev))
              dev.foreach(devices.add)
            case ContentBlock.ToolResult(toolUseId, content, isErrorOpt) =>
              ExecutedDevicePattern.findFirstMatchIn(content).foreach { m =>
                val d = Option(m.group(1)).map(_.trim).filter(_.nonEmpty)
                val p = Option(m.group(2)).map(_.trim).filter(_.nonEmpty)
                d.foreach(devices.add)
                if detectedPlatform.isEmpty then detectedPlatform = p
              }
              val (toolName, devOpt) = toolCalls.getOrElse(toolUseId, ("", None))
              if devOpt.isEmpty && devices.isEmpty then
                defaultDevice.map(_.trim).filter(_.nonEmpty).foreach(devices.add)
              val isErr = isErrorOpt.getOrElse(false)
              if isErr then errors += 1
              else
                toolName match
                  case "Bash" => bashOk += 1
                  case "Write" | "Edit" => writeOk += 1
                  case _ => ()
            case _ => ()
          }
        case Left(_) => ()
    }

    val finalDevices =
      if devices.nonEmpty then devices.toList
      else List(defaultDevice.map(_.trim).filter(_.nonEmpty).getOrElse("local"))

    val finalPlatform = detectedPlatform.orElse {
      if finalDevices == List("local") then Some(localPlatformName) else None
    }

    Summary(
      devices = finalDevices,
      platform = finalPlatform,
      bashOk = bashOk,
      writeOk = writeOk,
      errors = errors
    )
  end summarize

  def formatPrefix(
    messages: List[Message],
    defaultDevice: Option[String] = None,
    defaultPlatform: Option[String] = None
  ): String =
    val s = summarize(messages, defaultDevice, defaultPlatform)
    val devStr = s.devices.mkString(",")
    val platStr = s.platform.getOrElse("unknown")
    val receipt =
      s"[Execution Receipt: device=$devStr, platform=$platStr, bash_ok=${s.bashOk}, write_ok=${s.writeOk}, errors=${s.errors}]"
    val warning =
      if s.errors > 0 && s.bashOk == 0 && s.writeOk == 0 then
        s"\n[ENGINE_VERIFICATION_WARNING: This delegate recorded 0 successful write/bash tool executions (errors=${s.errors}, device=$devStr). Do NOT report this task as completed to the user.]"
      else ""
    s"$receipt$warning\n"

end DelegateExecutionReceipt
