/* 从 WebSocketRoutes 迁出(行为保持重构,2026-09-24)。 */
package nebflow.gateway

import cats.effect.std.{Dispatcher, Queue}
import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import fs2.{Pipe, Stream}
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.{ActorSystem as RootActorSystem, sessionId}
import nebflow.agent.*
import nebflow.core.*
import nebflow.core.entity.EntityLoader
import nebflow.core.eventtask.*
import nebflow.core.mcp.McpManager
import nebflow.core.project.{CancelSource as ChainCancelSource, *}
import nebflow.core.schedule.FreezeSchedule.given
import nebflow.core.skill.SkillService
import nebflow.core.tools.{ScheduleTool, ToolContext, ToolRegistry}
import nebflow.gateway.NfFilePolicy.*
import nebflow.gateway.WsDispatch.{inboundEnvelope, parsedJson}
import nebflow.llm.*
import nebflow.service.*
import nebflow.shared.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.http4s.headers.`Content-Type`
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame

import scala.concurrent.duration.*
import scala.io.Source

/** 任务与工作区域(tasks/workspace):定时任务、任务清单、工作区知识、目录选择链。 */
private[gateway] object WsTasksWorkspaceHandlers:

  private[gateway] val handlers: Map[String, WsDispatch.WsHandler] = Map(
    "pickWorkspaceDir" -> handlePickWorkspaceDir,
    "wsBrowse.list" -> handleWsBrowseList,
    "wsBrowse.mkdir" -> handleWsBrowseMkdir,
    "previewEventTask" -> handlePreviewEventTask,
    "getTaskList" -> handleGetTaskList,
    "completeTask" -> handleCompleteTask,
    "listWorkspaceItems" -> handleListWorkspaceItems,
    "deleteWorkspaceItem" -> handleDeleteWorkspaceItem,
    "projectCreate" -> handleProjectCreate,
    "listEventTasks" -> handleListEventTasks,
    "createEventTask" -> handleCreateEventTask,
    "updateEventTask" -> handleUpdateEventTask,
    "toggleEventTask" -> handleToggleEventTask,
    "deleteEventTask" -> handleDeleteEventTask,
    "fireEventTaskNow" -> handleFireEventTaskNow
  )

  /**
   * `projectCreate` — the direct frontend creation face of the projects panel
   * (projcreate-redesign `372b54d54`, main-side): the panel's create dialog
   * sends the workspace returned by the picker chain above, and this leg turns
   * it into a project through the ONE creation core
   * ([[nebflow.core.project.ProjectCreateService]]) the agent/tool face also
   * uses, so occupancy gates, idempotent re-mount and the per-file scaffold
   * report cannot drift between the two faces.
   *
   * IDENTITY IS VERIFIED, NEVER FABRICATED (freshinstall-rootsessionid ruling):
   * the frame's `sessionId` is only accepted after the server-side session index
   * confirms it exists, and the delivery root then comes from the server-side
   * agent registry via `resolveRootSessionId` — never from a frame field, never
   * a placeholder.
   */
  private def handleProjectCreate(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val hc = json.hcursor
    val pcSessionId = hc.downField("sessionId").as[String].getOrElse("")
    val pcWorkspaceRaw = hc.downField("workspace").as[String].getOrElse("").trim
    val pcName = hc.downField("name").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    val pcDesc = hc.downField("description").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    // v2.1 §A.5（2026-10-09 实施批）：可选 `device` = 项目放哪台设备（缺省 self =
    // 现状零变化；对端设备 = 远端创建腿，G.13 半态回滚序，见 ProjectCreateService）。
    val pcDevice = hc.downField("device").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    val pcBotId = hc.downField("botId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    val pcBotIds = hc.downField("botIds").as[List[String]].toOption.getOrElse(Nil).map(_.trim).filter(_.nonEmpty)
    val explicitBotIds = (pcBotId.toList ++ pcBotIds).distinct
    val pcWs = PathUtil.expandTilde(pcWorkspaceRaw)
    if pcSessionId.nonEmpty && pcWs.nonEmpty then
      (for
        // Fail-closed identity check (the session must really exist).
        metaOpt <- sharedResources.sessionStore.getSessionMeta(pcSessionId)
        _ <- IO.raiseUnless(metaOpt.isDefined)(
          new RuntimeException(
            s"unknown session '$pcSessionId' — refusing to attribute the project's delivery root"
          )
        )
        // Absolute-path check mirrors the tool face / the panel answer parser
        // (PathUtil.isAbsolute: POSIX, Windows drive, UNC). A project workspace
        // is by design unrestricted in location — the frontend picker hands
        // back an absolute directory — so the only shape rejected here is
        // "not an absolute path".
        _ <- IO.raiseUnless(PathUtil.isAbsolute(pcWs))(
          new RuntimeException(s"workspace must be an absolute path (got '$pcWorkspaceRaw')")
        )
        root <- resolveRootSessionId(pcSessionId)
        outcome <- nebflow.core.project.ProjectCreateService.create(
          pcName,
          pcWs,
          pcDesc,
          nebflow.core.project.ProjectCreateService.CreateIdentity(
            actorSystem = Some(sharedResources.actorSystem),
            sharedResources = Some(sharedResources),
            // The server-resolved root, not the raw frame field: the same
            // upline-root semantics the tool face has.
            rootSessionId = Some(root),
            sessionId = Some(pcSessionId),
            wsSend = Some(projectCreateBroadcast),
            botIds = explicitBotIds
          ),
          device = pcDevice
        )
        _ <- outcome match
          case Right(msg) =>
            wsSend(
              io.circe.Json.obj(
                "type" -> "projectCreateResult".asJson,
                "ok" -> true.asJson,
                "message" -> msg.asJson
              )
            )
          case Left(err) =>
            wsSend(
              io.circe.Json.obj(
                "type" -> "projectCreateResult".asJson,
                "ok" -> false.asJson,
                "error" -> err.message.asJson
              )
            )
      yield ())
        .handleErrorWith { e =>
          logger.warn(s"projectCreate failed: ${e.getMessage}")
          wsSend(
            io.circe.Json.obj(
              "type" -> "projectCreateResult".asJson,
              "ok" -> false.asJson,
              "error" -> e.getMessage.asJson
            )
          )
        }
    else
      logger.warn(
        "projectCreate: dropped frame missing sessionId or workspace " +
          s"(sessionId=${if pcSessionId.nonEmpty then "present" else "absent"}, " +
          s"workspace=${if pcWorkspaceRaw.nonEmpty then "present" else "absent"})"
      ) *> IO.unit
    end if
  end handleProjectCreate

  private def handlePickWorkspaceDir(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // ── 工作区目录选择链（2026-09-05 作者裁定，workspace-picker 批次）──
    // ProjectCreate「选择工作区」卡片点击 → 后端原生目录对话框（Route A）；
    // headless/异常时 WorkspaceDirPicker 回 fallback 事件 → 前端降级应用内
    // 浏览器（Route C，wsBrowse.list / wsBrowse.mkdir）。
    // 关键：WS 帧串行（evalMap），对话框阻塞必须 `.start` 独立 fiber，
    // 否则冻结整条连接（卡片后续 askUserAnswer 无法处理）。
    val hc = parsedJson(text).hcursor
    // 未走信封助手:sessionId/requestId 组成 Option 元组匹配(缺席走显式回退分支),非单值空串回退同形,保持原样(2026-09-24)
    (hc.downField("sessionId").as[String].toOption, hc.downField("requestId").as[String].toOption) match
      case (Some(sid), Some(rid)) =>
        WorkspaceDirPicker.pick(sid, rid, wsSend).start.void
      case _ =>
        logger.warn(s"pickWorkspaceDir: missing sessionId/requestId — dropped")
  end handlePickWorkspaceDir

  private[gateway] def browseLocalDirsWithEnv(
    raw: String,
    includeFiles: Boolean,
    isWindows: Boolean,
    homeDir: os.Path,
    windowsRoots: () => List[String]
  ): (String, Option[String], List[String], List[String], Option[String]) =
    val trimmed = raw.trim
    if isWindows && (trimmed == "/" || trimmed == "\\") then
      val drives = windowsRoots().map(_.trim).filter(_.nonEmpty).distinct.sorted
      ("/", None, drives, Nil, None)
    else
      val expanded = PathUtil.normalizeBareDrive(PathUtil.expandTilde(trimmed), isWindows)
      scala.util.Try(PathUtil.resolvePath(expanded, homeDir)).toOption match
        case None => (raw, None, List.empty[String], List.empty[String], Some("invalid path"))
        case Some(dir) =>
          if !os.isDir(dir) then (dir.toString, None, Nil, Nil, Some("not a directory"))
          else
            // 2026-09-09 作者裁定：默认显示隐藏文件夹（dot 目录不过滤）——
            // 选目录模式须能进入 ~/.nebflow/projects/（隐藏目录嵌套路径）。
            val listing = os.list(dir).toList
            val entries = listing
              .filter(p => scala.util.Try(os.isDir(p)).getOrElse(false))
              .map(_.last)
              .sorted
            val files =
              if includeFiles then
                listing
                  .filter(p => scala.util.Try(os.isFile(p)).getOrElse(false))
                  .map(_.last)
                  .sorted
              else Nil
            // Windows 盘符根（segmentCount==0，如 C:\）的上一级指向虚拟驱动器列表 "/"；
            // POSIX 根 "/" 无上级（None）。其余经 os.up 规范化。
            val parent =
              if dir.segmentCount > 0 then Some((dir / os.up).toString)
              else if isWindows then Some("/")
              else None
            (dir.toString, parent, entries, files, None)

  private def handleWsBrowseList(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val hc = parsedJson(text).hcursor
    // ui-device-faces 批（2026-10-10 · 设计稿 §6 后端①，开放题⑤）：可选 `device` 键
    // —— 缺省/缺键 = 本机腿逐字节（存量零回归）；对端设备 = 远端**只读**目录列举
    // （scope=browse 元数据，零字节流动、零 mkdir——G.13 序要求目录已存在）。
    // 解析复用 WsFileOpsHandlers.resolveBrowseTarget（listDir/readFile 同一单点）。
    val browseDevice = hc.downField("device").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    val includeFiles = hc.downField("includeFiles").as[Boolean].getOrElse(false)
    hc.downField("path").as[String].toOption.filter(_.nonEmpty) match
      case None => IO.unit
      case Some(raw) =>
        browseDevice match
          case Some(dev) => browseRemoteDirs(ctx, dev, raw, wsSend)
          case None =>
            IO.blocking {
              browseLocalDirsWithEnv(
                raw,
                includeFiles,
                PathUtil.isWindowsOs,
                os.Path(sys.props("user.home")),
                () => PathUtil.windowsDriveRoots()
              )
            }.flatMap { case (path, parent, entries, files, errOpt) =>
              val base = wsBrowseEvent("wsBrowseList", path, parent, entries, errOpt)
              val frame =
                if includeFiles then
                  base.deepMerge(io.circe.Json.obj("files" -> io.circe.Json.arr(files.map(io.circe.Json.fromString)*)))
                else base
              wsSend(frame)
            }.handleErrorWith { e =>
              wsSend(wsBrowseEvent("wsBrowseList", raw, None, Nil, Some(e.getMessage)))
            }
    end match
  end handleWsBrowseList

  /**
   * `wsBrowse.list` 远端腿（ui-device-faces 批 2026-10-10）：对端目录**元数据列举**
   * （direction=list scope=browse——零字节），帧形与本地腿同构 + additive `device`；
   * **只读面**：仅目录名（选目录模式语义）、无 mkdir 对应腿（G.13 目录须已存在）。
   * 不带 `home`（远端盘无本机 home 语义——前端面包屑自根展开 + 设备 chip 前缀）。
   * 任何失败 = 显式 error 帧（fail-closed，G.12：绝不静默落本机）。
   *
   * additive `resolvedPath`（2026-10-30 三修①）：对端解析后的**真实绝对路径**——
   * 初始 `~` 由接收端展开为它对家目录（如 `C:\Users\name`），前端面包屑/上级行
   * 以真实路径展开（老帧无该键 ⇒ 前端回退原 path，逐字节零回归）。
   */
  private def browseRemoteDirs(
    ctx: WsDispatchCtx,
    device: String,
    raw: String,
    wsSend: io.circe.Json => IO[Unit]
  ): IO[Unit] =
    import ctx.*
    def frame(entries: List[String], err: Option[String], resolved: Option[String] = None): io.circe.Json =
      val fields = scala.collection.mutable.ListBuffer[(String, io.circe.Json)](
        "type" -> io.circe.Json.fromString("wsBrowseList"),
        "path" -> io.circe.Json.fromString(raw),
        "entries" -> io.circe.Json.arr(entries.map(io.circe.Json.fromString)*),
        "device" -> io.circe.Json.fromString(device)
      )
      resolved.foreach(r => fields += "resolvedPath" -> io.circe.Json.fromString(r))
      err.foreach(e => fields += "error" -> io.circe.Json.fromString(e))
      io.circe.Json.obj(fields.toList*)
    WsFileOpsHandlers
      .resolveBrowseTarget(device)(using ctx)
      .flatMap {
        case Left(err) => wsSend(frame(Nil, Some(err)))
        case Right(None) =>
          // 防御分支（与 listDir/readFile 同语义）：self 目标应由调用方去掉 device 键。
          wsSend(frame(Nil, Some(s"'$device' resolved to this device — re-send without the device key")))
        case Right(Some(peer)) =>
          nebflow.core.tools.RemoteExecutor.current match
            case None =>
              wsSend(frame(Nil, Some("remote executor not initialized (NebLink disabled?)")))
            case Some(re) =>
              re.transferListScoped(peer, raw).flatMap {
                case Left(err) =>
                  logger.warn(s"wsBrowse.list remote leg failed for ${peer.deviceName}: $err")
                  wsSend(frame(Nil, Some(err)))
                case Right(json) =>
                  // 选目录模式语义 = 仅目录（本地腿同款 dirs-only），按名排序。
                  val names = json.hcursor
                    .downField("entries")
                    .as[List[io.circe.Json]]
                    .toOption
                    .getOrElse(Nil)
                    .flatMap { e =>
                      val isDir = e.hcursor.downField("type").as[String].toOption.contains("dir")
                      val name = e.hcursor.downField("name").as[String].toOption
                      if isDir then name else None
                    }
                    .sorted
                  // 对端解析后的真实绝对路径（其 handleList 响应体的 `path` 键）——
                  // additive 透传，初始 `~` 的面包屑展开点（见本函数头注）。
                  val resolved = json.hcursor.downField("path").as[String].toOption
                  wsSend(frame(names, None, resolved))
              }
      }
      .handleErrorWith { e =>
        logger.warn(s"wsBrowse.list remote leg failed: ${e.getMessage}")
        wsSend(frame(Nil, Some(e.getMessage)))
      }
  end browseRemoteDirs

  private def handleWsBrowseMkdir(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val hc = parsedJson(text).hcursor
    (hc.downField("path").as[String].toOption, hc.downField("name").as[String].toOption.map(_.trim)) match
      case (Some(raw), Some(name))
          if name.nonEmpty && name != "." && name != ".." && !name.contains('/') && !name.contains('\\') =>
        IO.blocking {
          val expanded = PathUtil.normalizeBareDrive(expandTilde(raw.trim))
          val base = PathUtil.resolvePath(expanded, os.Path(sys.props("user.home")))
          os.makeDir(base / name)
          base / name
        }.flatMap { created =>
          wsSend(
            Json.obj(
              "type" -> Json.fromString("wsBrowseMkdir"),
              "path" -> Json.fromString(created.toString),
              "ok" -> Json.fromBoolean(true)
            )
          )
        }.handleErrorWith { e =>
          wsSend(
            Json.obj(
              "type" -> Json.fromString("wsBrowseMkdir"),
              "path" -> Json.fromString(raw),
              "ok" -> Json.fromBoolean(false),
              "error" -> Json.fromString(Option(e.getMessage).getOrElse("mkdir failed"))
            )
          )
        }
      case _ => IO.unit
    end match
  end handleWsBrowseMkdir

  private enum EventValidationMode:
    case Create, Update

  private def validateEventFields(json: Json, mode: EventValidationMode, now: Long): Either[String, Unit] =
    val c = json.hcursor
    val condition = c.downField("condition")
    val time = c.downField("triggerAt")
    val repeat = c.downField("repeat")
    val priority = c.downField("priority")
    if condition.succeeded && !condition.focus.exists(_.isNull) && condition.as[String].isLeft then
      Left("condition must be a string or null")
    else if mode == EventValidationMode.Create && condition.as[String].toOption.exists(_.isBlank) then
      Left("condition must not be blank")
    else if time.succeeded && time.as[Long].toOption.forall(_ <= now) then
      Left("triggerAt must be a future epoch-ms integer")
    else if mode == EventValidationMode.Create && !time.succeeded then Left("triggerAt is required")
    else if repeat.succeeded && !repeat.focus.exists(_.isNull) && repeat.as[String].toOption.forall { r =>
        !(mode == EventValidationMode.Update && r.trim.isEmpty) && !ScheduleTool.validRepeat.contains(
          r.trim.toLowerCase
        )
      }
    then Left("invalid repeat")
    else if priority.succeeded && !(mode == EventValidationMode.Update && priority.focus
        .exists(_.isNull)) && priority.as[Int].toOption.forall(p => p < 0 || p > 3)
    then Left("priority must be an integer from 0 to 3")
    else Right(())

  private def handlePreviewEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val json = parsedJson(text)
    val c = json.hcursor
    val cronOpt = c.get[Option[String]]("cron").toOption.flatten.map(_.trim).filter(_.nonEmpty)
    val original = c.get[String]("originalInput").getOrElse(cronOpt.getOrElse("")).trim
    if original.isEmpty then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "previewEventTask".asJson,
          "message" -> "originalInput is required".asJson
        )
      )
    else
      val zoneStrOpt = nebflow.core.eventtask.DeviceZone.deviceZoneFromFrame(json)
      val zoneId = zoneStrOpt.flatMap(z => scala.util.Try(java.time.ZoneId.of(z)).toOption)
      val isCronMode = cronOpt.isDefined || original.split("\\s+").length == 5
      if isCronMode then
        val expr = cronOpt.getOrElse(original)
        val effectiveZone = zoneId.getOrElse(java.time.ZoneId.systemDefault())
        val now = System.currentTimeMillis()
        nebflow.core.eventtask.CronExpression.parse(expr) match
          case Right(parsedCron) =>
            val nextFires = parsedCron.nextNFires(now, 5, effectiveZone)
            nextFires.headOption match
              case Some(firstAt) =>
                wsSend(
                  Json.obj(
                    "type" -> "eventTaskPreview".asJson,
                    "originalInput" -> original.asJson,
                    "cron" -> parsedCron.raw.asJson,
                    "triggerAt" -> firstAt.asJson,
                    "nextTriggers" -> nextFires.asJson,
                    "timeZone" -> effectiveZone.getId.asJson
                  )
                )
              case None =>
                wsSend(
                  Json.obj(
                    "type" -> "eventTaskFormFallback".asJson,
                    "originalInput" -> original.asJson,
                    "error" -> "Cron expression has no future trigger time".asJson
                  )
                )
          case Left(err) =>
            wsSend(
              Json.obj(
                "type" -> "eventTaskFormFallback".asJson,
                "originalInput" -> original.asJson,
                "error" -> err.asJson
              )
            )
      else
        val parsed = zoneStrOpt.toRight("A valid time zone is required").flatMap { z =>
          val now = System.currentTimeMillis()
          ScheduleTool
            .parseTriggerAt(Some(original.asJson), now, java.time.ZoneId.of(z))
            .flatMap(at => Either.cond(at > now, at, "Time must be in the future"))
        }
        parsed match
          case Right(at) =>
            wsSend(
              Json.obj(
                "type" -> "eventTaskPreview".asJson,
                "originalInput" -> original.asJson,
                "triggerAt" -> at.asJson,
                "timeZone" -> zoneStrOpt.asJson
              )
            )
          case Left(_) => wsSend(Json.obj("type" -> "eventTaskFormFallback".asJson, "originalInput" -> original.asJson))

  private def handleGetTaskList(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // ===== Task List (fetch on session switch / reconnect) =====

    val tlsSessionId = inboundEnvelope(text).sessionId
    if tlsSessionId.nonEmpty then
      sharedResources.taskStore.listVisible(tlsSessionId).flatMap { tasks =>
        wsSend(
          io.circe.Json.obj(
            "type" -> "taskListUpdate".asJson,
            "sessionId" -> tlsSessionId.asJson,
            "tasks" -> tasks.asJson
          )
        )
      }
    else IO.unit
  end handleGetTaskList

  private def handleCompleteTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // ===== Complete Task (user clicks the todos-panel circle, todo-panel §7.1) =====

    val ctSessionId = inboundEnvelope(text).sessionId
    val ctTaskId = parse(text).flatMap(_.hcursor.downField("taskId").as[String]).getOrElse("")
    if ctSessionId.nonEmpty && ctTaskId.nonEmpty then
      sharedResources.taskStore.complete(ctSessionId, ctTaskId, by = "user").attempt.flatMap {
        case Right(Some(_)) =>
          // Return updated task list — completed items vanish from the
          // panel ([U3] complete = disappear), so the authoritative
          // refresh is what converges every client.
          sharedResources.taskStore.listVisible(ctSessionId).flatMap { tasks =>
            wsSend(
              io.circe.Json.obj(
                "type" -> "taskListUpdate".asJson,
                "sessionId" -> ctSessionId.asJson,
                "tasks" -> tasks.asJson
              )
            )
          }
        case Right(None) =>
          wsSend(io.circe.Json.obj("type" -> "error".asJson, "message" -> s"Task not found: $ctTaskId".asJson))
        case Left(err) =>
          // IllegalStateException — terminal task cannot be re-completed
          wsSend(
            io.circe.Json.obj(
              "type" -> "taskError".asJson,
              "error" -> s"Cannot complete: ${err.getMessage}".asJson,
              "taskId" -> ctTaskId.asJson
            )
          )
      }
    else IO.unit
    end if
  end handleCompleteTask

  private def handleListWorkspaceItems(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // ===== Workspace Knowledge =====

    val wsSessionId = inboundEnvelope(text).sessionId
    if wsSessionId.nonEmpty then
      sharedResources.knowledgeStore.loadItems(wsSessionId).flatMap { items =>
        val itemJsons = items.map { it =>
          io.circe.Json.obj(
            "id" -> it.id.asJson,
            "sessionId" -> it.sessionId.asJson,
            "title" -> it.title.asJson,
            "itemType" -> it.itemType.asJson,
            "content" -> it.content.asJson,
            "createdAt" -> it.createdAt.asJson
          )
        }
        wsSend(
          io.circe.Json.obj(
            "type" -> "workspaceItemList".asJson,
            "items" -> itemJsons.asJson,
            "sessionId" -> wsSessionId.asJson
          )
        )
      }
    else IO.unit
    end if
  end handleListWorkspaceItems

  private def handleDeleteWorkspaceItem(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val delSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val delId = json.hcursor.downField("id").as[String].getOrElse("")
    if delSessionId.nonEmpty && delId.nonEmpty then
      sharedResources.knowledgeStore.deleteItem(delSessionId, delId).flatMap { _ =>
        wsSend(
          io.circe.Json.obj(
            "type" -> "workspaceItemDeleted".asJson,
            "id" -> delId.asJson,
            "sessionId" -> delSessionId.asJson
          )
        )
      }
    else IO.unit
  end handleDeleteWorkspaceItem

  // ===== HumanTodo (纯面向人待办) =====

  private def resolveDefaultSpiderSession(ctx: WsDispatchCtx, requested: Option[String]): IO[String] =
    import ctx.*
    val req = requested.map(_.trim).filter(_.nonEmpty)
    req match
      case Some(sid) =>
        sessionStore.getSessionMeta(sid).flatMap {
          case Some(_) => IO.pure(sid)
          case None => sessionStore.getActiveId
        }
      case None => sessionStore.getActiveId

  private def handleListEventTasks(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    for
      tasks <- ctx.sharedResources.eventTaskStore.listAll()
      _ <- wsSend(
        Json.obj(
          "type" -> "eventTaskList".asJson,
          "tasks" -> tasks.asJson
        )
      )
    yield ()
  end handleListEventTasks

  private def buildEventTriggerSpec(
    kind: EventTaskKind,
    triggerAtOpt: Option[Long],
    repeatOpt: Option[String],
    cronOpt: Option[String],
    probeKindRaw: Option[String],
    probeParamRaw: Option[String],
    intervalMsOpt: Option[Long],
    now: Long
  ): Either[String, EventTriggerSpec] =
    val cleanRepeat = repeatOpt.map(_.trim).filter(r => r.nonEmpty && r != "none")
    val cleanCron = cronOpt.map(_.trim).filter(_.nonEmpty)
    kind match
      case EventTaskKind.Scheduled =>
        cleanCron match
          case Some(expr) =>
            nebflow.core.eventtask.CronExpression.parse(expr).flatMap { parsed =>
              parsed.nextFireAfter(now, java.time.ZoneId.systemDefault()) match
                case Some(nextAt) =>
                  Right(EventTriggerSpec.Scheduled(triggerAt = nextAt, repeat = None, cron = Some(parsed.raw)))
                case None =>
                  Left(s"Cron expression has no future trigger time: $expr")
            }
          case None =>
            Right(
              EventTriggerSpec.Scheduled(triggerAt = triggerAtOpt.getOrElse(now + 3_600_000L), repeat = cleanRepeat)
            )
      case EventTaskKind.Conditional =>
        val rawParam = probeParamRaw.map(_.trim).filter(_.nonEmpty).getOrElse("true")
        val (detectedKind, _) = ConditionalProbeKind.detectFromCondition(rawParam)
        val pk = probeKindRaw.flatMap(s => ConditionalProbeKind.fromWire(s).toOption).getOrElse(detectedKind)
        val intervalMs = math.max(60_000L, intervalMsOpt.getOrElse(15 * 60 * 1000L))
        Right(
          EventTriggerSpec.Conditional(
            probeKind = pk,
            probeParam = rawParam,
            intervalMs = intervalMs,
            nextCheckAt = triggerAtOpt.getOrElse(now + intervalMs),
            repeat = cleanRepeat
          )
        )
      case EventTaskKind.Heartbeat =>
        val intervalMs = math.max(60_000L, intervalMsOpt.getOrElse(30 * 60 * 1000L))
        Right(EventTriggerSpec.Heartbeat(intervalMs = intervalMs, nextBeatAt = now + intervalMs))

  private def handleCreateEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val content = c.get[String]("content").getOrElse("").trim
    val rawTitle = c.get[String]("title").getOrElse("").trim
    val title = if rawTitle.nonEmpty then rawTitle else content.linesIterator.nextOption().map(_.trim).getOrElse("")
    if content.isEmpty && title.isEmpty then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createEventTask".asJson,
          "message" -> "content is required".asJson
        )
      )
    else
      val kindRaw = c.get[String]("kind").getOrElse("scheduled")
      val kind = EventTaskKind.fromWire(kindRaw).getOrElse(EventTaskKind.Scheduled)
      val triggerAtOpt = c.get[Long]("triggerAt").toOption.filter(_ > 0L)
      val repeatOpt = c.get[Option[String]]("repeat").toOption.flatten
      val cronOpt = c.get[Option[String]]("cron").toOption.flatten.map(_.trim).filter(_.nonEmpty)
      val probeKindRaw = c.get[String]("probeKind").toOption
      val probeParamRaw = c.get[String]("probeParam").toOption
      val intervalMsOpt = c.get[Long]("intervalMs").toOption
      val reqSid = c.get[String]("targetSessionId").toOption.orElse(c.get[String]("sessionId").toOption)
      val botIdOpt = c.get[Option[String]]("botId").toOption.flatten.map(_.trim).filter(_.nonEmpty)
      val now = System.currentTimeMillis()
      buildEventTriggerSpec(
        kind,
        triggerAtOpt,
        repeatOpt,
        cronOpt,
        probeKindRaw,
        probeParamRaw,
        intervalMsOpt,
        now
      ) match
        case Left(err) =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "createEventTask".asJson,
              "message" -> err.asJson
            )
          )
        case Right(spec) =>
          for
            sid <- resolveDefaultSpiderSession(ctx, reqSid)
            task = EventTask.create(
              title = if title.nonEmpty then title else content,
              content = if content.nonEmpty then content else title,
              targetSessionId = sid,
              kind = kind,
              triggerSpec = spec,
              source = EventTaskSource.System,
              now = now,
              botId = botIdOpt
            )
            saved <- ctx.sharedResources.eventTaskStore.create(task)
            _ <- ctx.sharedResources.eventTaskService.traverse_(_.notifyTaskChange())
            _ <- wsSend(Json.obj("type" -> "eventTaskCreated".asJson, "task" -> saved.asJson))
          yield ()
  end handleCreateEventTask

  private def handleUpdateEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val id = c.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "updateEventTask".asJson, "message" -> "id is required".asJson)
      )
    else
      val titleOpt = c.get[String]("title").toOption.map(_.trim).filter(_.nonEmpty)
      val contentOpt = c.get[String]("content").toOption.map(_.trim).filter(_.nonEmpty)
      val kindOpt = c.get[String]("kind").toOption.flatMap(s => EventTaskKind.fromWire(s).toOption)
      val triggerAtOpt = c.get[Long]("triggerAt").toOption.filter(_ > 0L)
      val repeatOpt =
        if c.downField("repeat").succeeded then Some(c.get[Option[String]]("repeat").toOption.flatten) else None
      val cronFieldOpt =
        if c.downField("cron").succeeded then Some(c.get[Option[String]]("cron").toOption.flatten) else None
      val probeParamOpt = c.get[String]("probeParam").toOption.map(_.trim).filter(_.nonEmpty)
      val intervalMsOpt = c.get[Long]("intervalMs").toOption
      val now = System.currentTimeMillis()
      val preValidateCron = cronFieldOpt.flatten.map(_.trim).filter(_.nonEmpty) match
        case Some(expr) => nebflow.core.eventtask.CronExpression.parse(expr).map(_ => ())
        case None => Right(())
      preValidateCron match
        case Left(err) =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "updateEventTask".asJson,
              "message" -> err.asJson
            )
          )
        case Right(()) =>
          ctx.sharedResources.eventTaskStore
            .updateById(id) { cur =>
              val nextKind = kindOpt.getOrElse(cur.kind)
              val nextTriggerAt = triggerAtOpt.orElse(cur.nextTriggerAt)
              val nextRepeat = repeatOpt.getOrElse(cur.repeatPattern)
              val nextCron = cronFieldOpt.getOrElse(cur.cronExpression)
              val nextSpec = buildEventTriggerSpec(
                nextKind,
                nextTriggerAt,
                nextRepeat,
                nextCron,
                None,
                probeParamOpt.orElse(cur.triggerSpec match
                  case cc: EventTriggerSpec.Conditional => Some(cc.probeParam)
                  case _ => None),
                intervalMsOpt,
                now
              ).getOrElse(cur.triggerSpec)
              val computedNext = nextSpec match
                case EventTriggerSpec.Scheduled(at, _, _, _) => Some(at)
                case EventTriggerSpec.Conditional(_, _, _, at, _, _, _, _) => Some(at)
                case EventTriggerSpec.Heartbeat(_, at, _) => Some(at)
              cur.copy(
                title = titleOpt.getOrElse(cur.title),
                content = contentOpt.getOrElse(cur.content),
                kind = nextKind,
                triggerSpec = nextSpec,
                nextTriggerAt = if cur.status == EventTaskStatus.Running then computedNext else cur.nextTriggerAt,
                updatedAt = now,
                revision = cur.revision + 1
              )
            }
            .flatMap {
              case Some(updated) =>
                ctx.sharedResources.eventTaskService.traverse_(_.notifyTaskChange()) *>
                  wsSend(Json.obj("type" -> "eventTaskUpdated".asJson, "task" -> updated.asJson))
              case None =>
                wsSend(
                  Json.obj(
                    "type" -> "error".asJson,
                    "msgType" -> "updateEventTask".asJson,
                    "message" -> s"EventTask $id not found".asJson
                  )
                )
            }
  end handleUpdateEventTask

  private def handleToggleEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "toggleEventTask".asJson, "message" -> "id is required".asJson)
      )
    else
      ctx.sharedResources.eventTaskStore.findById(id).flatMap {
        case None =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "toggleEventTask".asJson,
              "message" -> s"EventTask $id not found".asJson
            )
          )
        case Some(cur) =>
          val op =
            if cur.status == EventTaskStatus.Running then ctx.sharedResources.eventTaskStore.pause(id)
            else ctx.sharedResources.eventTaskStore.resume(id)
          op.flatMap {
            case Some(updated) =>
              ctx.sharedResources.eventTaskService.traverse_(_.notifyTaskChange()) *>
                wsSend(Json.obj("type" -> "eventTaskUpdated".asJson, "task" -> updated.asJson))
            case None => IO.unit
          }
      }
  end handleToggleEventTask

  private def handleDeleteEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "deleteEventTask".asJson, "message" -> "id is required".asJson)
      )
    else
      ctx.sharedResources.eventTaskStore.delete(id).flatMap { _ =>
        ctx.sharedResources.eventTaskService.traverse_(_.notifyTaskChange()) *>
          wsSend(Json.obj("type" -> "eventTaskDeleted".asJson, "id" -> id.asJson))
      }
  end handleDeleteEventTask

  private def handleFireEventTaskNow(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "fireEventTaskNow".asJson, "message" -> "id is required".asJson)
      )
    else
      val fireIO = ctx.sharedResources.eventTaskService match
        case Some(svc) => svc.fireNow(id)
        case None =>
          val now = System.currentTimeMillis()
          ctx.sharedResources.eventTaskStore.updateById(id)(cur =>
            cur.copy(
              lastFiredAt = Some(now),
              lastTriggeredAt = Some(now),
              lastResultSummary = Some("已立即转发至 Bot 会话"),
              updatedAt = now,
              revision = cur.revision + 1
            )
          )
      fireIO.flatMap {
        case Some(updated) =>
          wsSend(Json.obj("type" -> "eventTaskUpdated".asJson, "task" -> updated.asJson))
        case None =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "fireEventTaskNow".asJson,
              "message" -> s"EventTask $id not found".asJson
            )
          )
      }
  end handleFireEventTaskNow
