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
import nebflow.core.todo.*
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
    "createScheduledTask" -> handleCreateScheduledTask,
    "listScheduledTasks" -> handleListScheduledTasks,
    "deleteScheduledTask" -> handleDeleteScheduledTask,
    "updateScheduledTask" -> handleUpdateScheduledTask,
    "toggleScheduledTask" -> handleToggleScheduledTask,
    "setEventTaskState" -> handleSetEventTaskState,
    "previewEventTask" -> handlePreviewEventTask,
    "completeTodo" -> handleCompleteTodo,
    "answerTodoDecision" -> handleAnswerTodoDecision,
    "uncompleteTodo" -> handleUncompleteTodo,
    "getTaskList" -> handleGetTaskList,
    "completeTask" -> handleCompleteTask,
    "listWorkspaceItems" -> handleListWorkspaceItems,
    "deleteWorkspaceItem" -> handleDeleteWorkspaceItem,
    "projectCreate" -> handleProjectCreate,
    "listHumanTodos" -> handleListHumanTodos,
    "createHumanTodo" -> handleCreateHumanTodo,
    "updateHumanTodo" -> handleUpdateHumanTodo,
    "completeHumanTodo" -> handleCompleteHumanTodo,
    "uncompleteHumanTodo" -> handleUncompleteHumanTodo,
    "deleteHumanTodo" -> handleDeleteHumanTodo,
    "forwardTodoToSpider" -> handleForwardTodoToSpider,
    "listEventTasks" -> handleListEventTasks,
    "createEventTask" -> handleCreateEventTask,
    "updateEventTask" -> handleUpdateEventTask,
    "toggleEventTask" -> handleToggleEventTask,
    "deleteEventTask" -> handleDeleteEventTask,
    "fireEventTaskNow" -> handleFireEventTaskNow,
    "claimLegacyTask" -> handleClaimLegacyTask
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

  private def handleCreateScheduledTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    // ===== Scheduled Task Management =====

    val json = parsedJson(text)
    val hc = json.hcursor
    val crSessionId = hc.downField("sessionId").as[String].getOrElse("")
    val createRequestId = hc
      .downField("requestId")
      .as[Option[String]]
      .getOrElse(None)
      .filter(_.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"))
    val crContent = hc.downField("content").as[String].getOrElse("")
    val crTriggerAt = hc.downField("triggerAt").as[Long].getOrElse(0L)
    val crRefPath = hc.downField("referencePath").as[Option[String]].getOrElse(None)
    val crRepeat = hc.downField("repeat").as[Option[String]].getOrElse(None)
    val crName = hc.downField("name").as[Option[String]].getOrElse(None).map(_.trim).filter(_.nonEmpty)
    // 两段化批（2026-11-05）：detail = 待办第二段（长内容），只对待办面生效。
    // 缺键/空白串 ⇒ None（前端据"有无 detail"分流：有则直用，无则读时投影）。
    val crDetail = hc.downField("detail").as[Option[String]].getOrElse(None).map(_.trim).filter(_.nonEmpty)
    // 待办分家批（2026-10-30）：kind="todo" = 待办面创建（侧边栏待办面板）——
    // 无固定触发时间，triggerAt 由引擎侧固定策略算（下一次 09:00 浮出），客户端
    // 时间不采信；repeat 无待办语义。缺省/其它值 = 定时任务面（现状逐字节不变）。
    // 改版批追加令（2026-10-31 23:14）：project = 事项归属标签（UI 分组/筛选维度）。
    val crKindTodo = hc
      .downField("kind")
      .as[Option[String]]
      .getOrElse(None)
      .map(_.trim.toLowerCase)
      .contains(nebflow.core.scheduler.ScheduledTask.KindTodo)
    val crProject = hc
      .downField("project")
      .as[Option[String]]
      .getOrElse(None)
      .map(_.trim)
      .filter(_.nonEmpty)
    // 待办体系统一批（2026-11-04）：priority 0..3（缺键/null/非数字 = 0；越界钳位
    // 在 ScheduledTask.clampPriority 单点，库内不出现 4/‑1）。定时任务面不消费。
    val crPriority = hc
      .downField("priority")
      .as[Int]
      .toOption
      .map(nebflow.core.scheduler.ScheduledTask.clampPriority)
      .getOrElse(0)
    // 待办数据模型与命名规范批（2026-11-18）：可选 decision（选项集）。
    // 🔴 本腿恒为**作者自建**（服务端记 source="user"）⇒ 判定 = 提醒（选项不必备）；
    //    带了 decision 则形态必须成立（≥1 选项、逐条 title 非空白、媒体引用成形），
    //    否则拒绝。前端**不能**伪造 source（身份不采信帧内值）⇒ 前端也创建不出「待办」
    //    （待办 = agent 派发，只走 Schedule 工具面 ⇒ 选项必备）。
    val crDecision = nebflow.core.scheduler.TodoTaxonomy.decodeDecision(json)
    val crDecisionViolation = crDecision.left.toOption.orElse(
      nebflow.core.scheduler.TodoTaxonomy
        .validateCreate(
          Option.when(crKindTodo)(nebflow.core.scheduler.ScheduledTask.KindTodo),
          Some(nebflow.core.scheduler.TodoTaxonomy.SourceUser),
          crDecision.toOption.flatten
        )
        .left
        .toOption
    )
    val eventTaskRequested = hc.get[Boolean]("eventTask").getOrElse(false)
    val executionPolicy = hc.get[String]("executionPolicy").toOption
    val validation = validateEventFields(json, EventValidationMode.Create, System.currentTimeMillis())
    if eventTaskRequested && validation.isLeft then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "message" -> validation.left.toOption.get.asJson
        )
      )
    else if eventTaskRequested && crRepeat.exists(r => !ScheduleTool.validRepeat.contains(r)) then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "message" -> "Invalid repeat".asJson
        )
      )
    else if eventTaskRequested && executionPolicy.exists(_ != "notification") then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "message" -> "Unknown execution policy".asJson
        )
      )
    else if crDecisionViolation.isDefined then
      val v = crDecisionViolation.get
      logger.warnSync(s"Rejected createScheduledTask(decision): ${v.code} (session=$crSessionId)")
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "code" -> v.code.asJson,
          "requestId" -> createRequestId.asJson,
          "message" -> v.message.asJson
        )
      )
    else if crKindTodo && crTriggerAt != 0L && nebflow.core.scheduler.TodoDue
        .requireCreationZone(None, nebflow.core.scheduler.TodoDue.deviceZoneFromFrame(json))
        .isLeft
    then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "requestId" -> createRequestId.asJson,
          "message" -> "Please clarify the creation time zone".asJson
        )
      )
    else if crKindTodo && crTriggerAt != 0L && crRepeat.exists(r => r != "once" && r != "weekly") then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "requestId" -> createRequestId.asJson,
          "message" -> "Todo repeat must be once or weekly".asJson
        )
      )
    else if crKindTodo && crTriggerAt != 0L && crRepeat.contains("weekly") && crTriggerAt % 60000L != 0L then
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "requestId" -> createRequestId.asJson,
          "code" -> "weekly-requires-whole-minute".asJson,
          "message" -> s"Please clarify triggerAt=$crTriggerAt: weekly deadlines require a whole minute".asJson
        )
      )
    else if crKindTodo && crSessionId.nonEmpty && crContent.nonEmpty then
      val surfaceAt = nebflow.core.scheduler.ScheduledTask.nextTodoSurfaceAt(
        System.currentTimeMillis(),
        java.time.ZoneId.systemDefault()
      )
      val todo = nebflow.core.scheduler.ScheduledTask.create(
        crSessionId,
        crContent,
        surfaceAt,
        None,
        None,
        crName,
        Some(nebflow.core.scheduler.ScheduledTask.KindTodo),
        None,
        crProject,
        crPriority,
        crDetail,
        crDecision.toOption.flatten.map(nebflow.core.scheduler.TodoTaxonomy.normalizeDecision)
      )
      val due = Option.when(crTriggerAt != 0L) {
        val zone = nebflow.core.scheduler.TodoDue.deviceZoneFromFrame(json).get
        val wall =
          java.time.Instant.ofEpochMilli(crTriggerAt).atZone(java.time.ZoneId.of(zone)).toLocalDateTime.toString
        if crRepeat.contains("weekly") then
          val local = java.time.LocalDateTime.parse(wall)
          nebflow.core.scheduler.TodoDue.Weekly(local.getDayOfWeek.getValue, local.toLocalTime.toString, zone, wall)
        else nebflow.core.scheduler.TodoDue.Once(crTriggerAt, zone, wall, None)
      }
      val userTodo = todo.copy(
        id = createRequestId.getOrElse(todo.id),
        source = Some(nebflow.core.scheduler.TodoTaxonomy.SourceUser),
        due = due,
        nextDueAt = due.map(_ => crTriggerAt)
      )
      val reqBotId = hc.get[String]("botId").toOption
      (for
        bots <- nebflow.core.BotStore.default.list.handleError(_ => Nil)
        resolvedBotId = nebflow.core.BotTaskIsolation.resolveBotId(reqBotId, crSessionId, bots)
        todoWithBot = userTodo.copy(botId = resolvedBotId)
        saved <- createRequestId match
          case Some(_) => sharedResources.scheduledTaskStore.addUserTodoOnce(todoWithBot, requireFutureDue = true)
          case None =>
            if crTriggerAt != 0L && crTriggerAt <= System.currentTimeMillis() then
              IO.raiseError(new IllegalArgumentException("Please clarify a future reminder time"))
            else sharedResources.scheduledTaskStore.addTask(todoWithBot).as(todoWithBot)
        removed = List.empty[nebflow.core.scheduler.ScheduledTask]
        _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
        _ <- removed.traverse_(old =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "scheduledTaskDeleted".asJson,
              "id" -> old.id.asJson,
              "sessionId" -> old.sessionId.asJson
            )
          )
        )
        _ <- wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskCreated".asJson,
            "sessionId" -> crSessionId.asJson,
            "requestId" -> createRequestId.asJson,
            "task" -> io.circe.Json.obj(
              "id" -> saved.id.asJson,
              "sessionId" -> Option(saved.sessionId).filter(_.nonEmpty).asJson,
              "creator" -> io.circe.Json.Null,
              "content" -> saved.content.asJson,
              "triggerAt" -> saved.triggerAt.asJson,
              "due" -> saved.due.asJson,
              "nextDueAt" -> saved.nextDueAt.asJson,
              "createdAt" -> saved.createdAt.asJson,
              "referencePath" -> io.circe.Json.Null,
              "repeat" -> io.circe.Json.Null,
              "name" -> saved.name.asJson,
              "detail" -> saved.detail.asJson,
              "kind" -> nebflow.core.scheduler.ScheduledTask.KindTodo.asJson,
              "project" -> saved.project.asJson,
              // 待办体系统一批（2026-11-04）：纯增量三键（老前端零感知）。
              // 全部取自 saved：同一 requestId 在创建后又被完成/编辑时，重试回执必须
              // 报告库里真实的完成态，不能回显请求里的初始快照。
              "priority" -> saved.priority.asJson,
              "completed" -> saved.isCompleted.asJson,
              "completedAt" -> saved.completedAt.asJson,
              // 待办数据模型批（2026-11-18）：类判（reminder/todo/task/engine_mirror）
              // 与决策选项集——同一判定函数 classify，各入口不再各判各的。
              "todoClass" -> nebflow.core.scheduler.TodoClass
                .wire(nebflow.core.scheduler.TodoTaxonomy.classify(saved))
                .asJson,
              "decision" -> saved.decision.asJson
            )
          )
        )
      yield ()).handleErrorWith(e =>
        logger.warn(s"createScheduledTask(kind=todo) failed: ${e.getMessage}") *>
          wsSend(
            io.circe.Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "createScheduledTask".asJson,
              "requestId" -> createRequestId.asJson,
              "message" -> "Unable to confirm todo creation".asJson
            )
          )
      )
    else if crSessionId.nonEmpty && crContent.nonEmpty && crTriggerAt > System.currentTimeMillis() then
      // 定时任务两段化（schedule-todo-unify 批 2026-11-06 作者令「定时任务也要按
      // name description 来添加 点击展开可以查看细节」）：detail = 描述第二段，
      // **对定时任务面生效**（两段化批 2026-11-05 的「task 面 detail 恒 None」口
      // 径由本批扩大：行为可逆——旧调用方不传 detail，detail 恒 None，逐字节不变）。
      // name 仍是 upsert 键（不参与展示），不在此设。
      // 迁移批（Slice 3'）：agent 侧新写入已全部走 ScheduleTool→EventTaskTool；
      // 本帧保留原语义（非待办 create 仍落旧 store），旧客户端与既有 spec 零感知。
      val eventTask = hc.get[Boolean]("eventTask").getOrElse(false)
      val reqBotId = hc.get[String]("botId").toOption
      val baseTask = nebflow.core.scheduler.ScheduledTask
        .create(
          crSessionId,
          crContent,
          crTriggerAt,
          crRefPath,
          crRepeat,
          name = Option.when(eventTask)(crName).flatten,
          condition = Option.when(eventTask)(hc.get[String]("condition").toOption).flatten,
          project = Option.when(eventTask)(crProject).flatten,
          priority = if eventTask then crPriority else 0,
          detail = crDetail
        )
        .copy(
          source = Option.when(eventTask)(nebflow.core.scheduler.TodoTaxonomy.SourceUser),
          originalInput = Option.when(eventTask)(hc.get[String]("originalInput").toOption).flatten,
          executionPolicy = Option.when(eventTask)(executionPolicy).flatten
        )
      nebflow.core.BotStore.default.list.handleError(_ => Nil).flatMap { bots =>
        val resolvedBotId = nebflow.core.BotTaskIsolation.resolveBotId(reqBotId, crSessionId, bots)
        val task = baseTask.copy(botId = resolvedBotId)
        sharedResources.scheduledTaskStore.addTask(task).flatMap { _ =>
          logger.infoSync(
            s"Scheduled task created: ${task.id} session=${task.sessionId} " +
              s"triggerAt=${task.triggerAt} content=${task.content.take(40)}"
          )
          sharedResources.scheduledTaskService.foreach(_.notifyTaskChange())
          wsSend(
            io.circe.Json.obj(
              "type" -> "scheduledTaskCreated".asJson,
              "task" -> io.circe.Json.obj(
                "id" -> task.id.asJson,
                "content" -> task.content.asJson,
                "triggerAt" -> task.triggerAt.asJson,
                "createdAt" -> task.createdAt.asJson,
                "referencePath" -> task.referencePath.asJson,
                "repeat" -> task.repeat.asJson,
                "sessionId" -> Option(task.sessionId).filter(_.nonEmpty).asJson,
                "botId" -> task.botId.asJson
              )
            )
          )
        }
      }
    else
      val reason =
        if crSessionId.isEmpty then "missing sessionId"
        else if crContent.isEmpty then "missing content"
        else if crTriggerAt <= System.currentTimeMillis() then "triggerAt must be in the future"
        else "unknown"
      // Rejections must be loud: the client treats creates as fire-and-forget with
      // an optimistic row, so a silent reject reads as "task set" until it never
      // fires. Log it, and tag the error with the originating msgType so the
      // frontend can route it back to the scheduled-task panel.
      logger.warnSync(
        s"Rejected createScheduledTask: $reason (session=$crSessionId " +
          s"triggerAt=$crTriggerAt content=${crContent.take(40)})"
      )
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createScheduledTask".asJson,
          "requestId" -> createRequestId.asJson,
          "message" -> s"Invalid scheduled task: $reason".asJson
        )
      )
    end if
  end handleCreateScheduledTask

  /**
   * `listScheduledTasks` — 单会话全量（现状）+ 改版批（2026-10-31）`scope:"all"`
   *  跨会话待办收件箱（仅 kind=todo 语义，用户面聚合，数据源 =
   *  store.getAllTodos）。all 路径逐行带 sessionId（行级操作帧 completeTodo /
   *  deleteScheduledTask 据此跨会话寻址；completeTodo 后端按 id 查库取真值，
   *  帧内值仅兜底）；响应回显 scope 供前端路由（收件箱列表 vs 提醒面列表分态，
   *  互不漏行）。单会话路径逐字节不变（无 scope 字段的旧前端零感知）。
   *
   *  待办体系统一批（2026-11-04）：scope:"all" 增两件——① 排序**服务端权威**
   *  （`ScheduledTask.todoSortKey`：未完成优先 → priority 降序 → triggerAt 升序）；
   *  ② 已完成行的返回策略 = **默认不出**（收件箱语义，等价改前「删行即消失」），
   *  需要看归档/撤销面时帧内显式传 `includeCompleted:true` opt-in（默认路径一字
   *  不改）。行 JSON 增 priority / completed / completedAt 三键（纯增量）。
   */
  private def handleListScheduledTasks(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val lrSessionId = inboundEnvelope(text).sessionId
    val json = parsedJson(text)
    val scopeAll = json.hcursor
      .downField("scope")
      .as[String]
      .toOption
      .map(_.trim.equalsIgnoreCase("all"))
      .getOrElse(false)
    val scopeEventTasks = json.hcursor.get[String]("scope").toOption.exists(_.trim.equalsIgnoreCase("event-tasks"))
    val filterBotId = json.hcursor.get[String]("botId").toOption
    val filterSessionId =
      json.hcursor.get[String]("targetSessionId").toOption.orElse(Option(lrSessionId).filter(_.nonEmpty))
    if scopeEventTasks then
      for
        rows <- sharedResources.scheduledTaskStore.getAllPendingTasks
        bots <- nebflow.core.BotStore.default.list.handleError(_ => Nil)
        filtered = rows.filterNot(_.isTodo).filter { t =>
          nebflow.core.BotTaskIsolation.matchesScope(t.botId, t.sessionId, filterBotId, filterSessionId, bots)
        }
        tasks = filtered.sortBy(t => (t.triggerAt, t.createdAt, t.id)).map { t =>
          val origin = t.source match
            case Some("user") => "user"
            case Some("tool") => "agent"
            case _ => "unknown"
          listTaskJson(t).deepMerge(
            io.circe.Json.obj(
              "source" -> origin.asJson,
              "condition" -> t.condition.asJson
            )
          )
        }
        _ <- wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskList".asJson,
            "tasks" -> tasks.asJson,
            "sessionId" -> lrSessionId.asJson,
            "botId" -> filterBotId.asJson,
            "scope" -> "event-tasks".asJson
          )
        )
      yield ()
    else if scopeAll then
      val includeCompleted = json.hcursor
        .downField("includeCompleted")
        .as[Boolean]
        .toOption
        .getOrElse(false)
      val todosIO =
        if includeCompleted then sharedResources.scheduledTaskStore.getAllTodosIncludingCompleted
        else sharedResources.scheduledTaskStore.getAllTodos
      todosIO.flatMap { todos =>
        // 排序服务端权威（可从每行数据算出）：前端只消费顺序，不许内存重排。
        val taskJsons = todos.sortBy(nebflow.core.scheduler.ScheduledTask.todoSortKey).map(listTaskJson)
        wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskList".asJson,
            "tasks" -> taskJsons.asJson,
            "sessionId" -> lrSessionId.asJson,
            "scope" -> "all".asJson,
            // 回显过滤口径（前端据此知道「没收到已完成行」是过滤而非空库）。
            "includeCompleted" -> includeCompleted.asJson
          )
        )
      }
    else if lrSessionId.nonEmpty then
      sharedResources.scheduledTaskStore.loadTasks(lrSessionId).flatMap { allTasks =>
        // Only return pending (untriggered) tasks — triggered tasks are
        // deleted from storage on firing, but filter as a safety net.
        val tasks = allTasks.filterNot(_.triggered)
        val taskJsons = tasks.map(listTaskJson)
        wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskList".asJson,
            "tasks" -> taskJsons.asJson,
            "sessionId" -> lrSessionId.asJson
          )
        )
      }
    else IO.unit
    end if
  end handleListScheduledTasks

  /**
   * 列表行 JSON 单点（两条 list 路共用）：字段 = 现状全集 + 改版批行级
   *  sessionId（跨会话收件箱寻址面；单会话路径同帧回带，纯增量）。
   */
  private def listTaskJson(t: nebflow.core.scheduler.ScheduledTask): io.circe.Json =
    io.circe.Json.obj(
      "id" -> t.id.asJson,
      "content" -> t.content.asJson,
      "triggerAt" -> t.triggerAt.asJson,
      "createdAt" -> t.createdAt.asJson,
      "triggered" -> t.triggered.asJson,
      "triggeredAt" -> t.triggeredAt.asJson,
      "lastTriggered" -> t.lastFiredAt.asJson,
      "referencePath" -> t.referencePath.asJson,
      "repeat" -> t.repeat.asJson,
      "enabled" -> t.enabled.asJson,
      // 双面化（2026-10-24）：kind ∈ null/"task"（定时）| "todo"（待办）
      "kind" -> t.kind.asJson,
      // 待办分家批（2026-10-30）：稳定 upsert 名随列表下发——前端据
      // ask-<requestId> 前缀识别「待答镜像行」（点击跳回提问卡，不走打卡）。
      "name" -> t.name.asJson,
      // 两段化批（2026-11-05）：detail = 待办第二段（长内容）。存量行恒 null ⇒
      // 前端 todoText.projectTodoText 走读时投影（零写、零丢失）。
      "detail" -> t.detail.asJson,
      // 认知二期产品批③打卡缺卡调整流：缺卡计数随列表下发（UI 据此给
      // 连续未销卡条目的调整建议）。
      "missCount" -> t.missCount.asJson,
      // 改版批（2026-10-31）：行级会话归属（scope:all 收件箱的跨会话寻址面）。
      "sessionId" -> Option(t.sessionId).filter(_.nonEmpty).asJson,
      // No creator identity is recorded by ScheduledTask; do not infer it from session.
      "creator" -> io.circe.Json.Null,
      // 改版批追加令（2026-10-31 23:14）：项目维度（UI 分组/筛选主维度；None=未分组）。
      "project" -> t.project.asJson,
      // 待办体系统一批（2026-11-04）：重要度 + 完成态（纯增量三键；老前端零感知）。
      // `completed` 是 `completedAt.isDefined` 的布尔镜像——避免前端各自判 null。
      "priority" -> t.priority.asJson,
      "completed" -> t.isCompleted.asJson,
      "completedAt" -> t.completedAt.asJson,
      // 待办数据模型批（2026-11-18）：三面判定单点（提醒/待办/定时任务；引擎镜像
      // 用户面显示为「待办」）——前端据 `todoClass` 分流文案与入口，不再自己从
      // kind+source 推。纯增量键，老前端零感知。
      "todoClass" -> nebflow.core.scheduler.TodoClass
        .wire(nebflow.core.scheduler.TodoTaxonomy.classify(t))
        .asJson,
      "decision" -> t.decision.asJson,
      "due" -> t.due.asJson,
      "nextDueAt" -> t.nextDueAt.asJson
    )

  private def handleDeleteScheduledTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val drSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val drId = json.hcursor.downField("id").as[String].getOrElse("")
    if drSessionId.nonEmpty && drId.nonEmpty then
      sharedResources.scheduledTaskStore.deleteTask(drSessionId, drId).flatMap { _ =>
        sharedResources.scheduledTaskService.foreach(_.notifyTaskChange())
        wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskDeleted".asJson,
            "id" -> drId.asJson,
            "sessionId" -> drSessionId.asJson
          )
        )
      }
    else IO.unit
  end handleDeleteScheduledTask

  private def handleToggleScheduledTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val tgSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val tgId = json.hcursor.downField("id").as[String].getOrElse("")
    if tgSessionId.nonEmpty && tgId.nonEmpty then
      sharedResources.scheduledTaskStore.toggleTask(tgSessionId, tgId).flatMap { newEnabled =>
        sharedResources.scheduledTaskService.foreach(_.notifyTaskChange())
        wsSend(
          io.circe.Json.obj(
            "type" -> "scheduledTaskToggled".asJson,
            "id" -> tgId.asJson,
            "sessionId" -> tgSessionId.asJson,
            "enabled" -> newEnabled.asJson
          )
        )
      }
    else IO.unit
  end handleToggleScheduledTask

  /**
   * `updateScheduledTask` — 改版批追加令（2026-10-31 23:14 ②「修改与删除都要有」）
   * 用户面编辑腿：字段级 patch（content / project / **priority**；project 传 "" =
   * 清空归属，priority 传 0 = 清空重要度）。帧内 sessionId 仅兜底——按 id 全库
   * 寻址（completeTodo 同法）。广播 scheduledTaskUpdated 帧型（全量 task JSON，
   * 前端就地替换/重渲）。
   *
   * 为什么「改重要度」走本帧而不新开 `setTodoPriority`（待办体系统一批 2026-11-04）：
   * 一行一字段的修改已经有唯一入口（同一 findTaskById → updateTask → notify →
   * 全量行广播序列），新开帧等于把同一条副作用链复制两遍——两条链未来必然漂移
   * （一条改了广播字段、另一条没改）。扩 patch 面 = 零新增副作用路径：既有
   * 「行不在 ⇒ 回 deleted 帧收敛」的幂等宽容、跨会话寻址、全量广播全部原样复用。
   * 🔴 priority 只对待办面生效（`t.isTodo`），定时任务面传 priority 不改任何字段
   * ——定时任务面语义零改动。
   */
  private def handlePreviewEventTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val original = parsedJson(text).hcursor.get[String]("originalInput").getOrElse("")
    if original.isBlank then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "previewEventTask".asJson,
          "message" -> "originalInput is required".asJson
        )
      )
    else
      val zone = nebflow.core.scheduler.TodoDue.deviceZoneFromFrame(parsedJson(text))
      val parsed = zone.toRight("A valid time zone is required").flatMap { z =>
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
              "timeZone" -> zone.asJson
            )
          )
        case Left(_) => wsSend(Json.obj("type" -> "eventTaskFormFallback".asJson, "originalInput" -> original.asJson))

  private def handleSetEventTaskState(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val id = c.get[String]("id").getOrElse("").trim
    val action = c.get[String]("action").getOrElse("")
    val store = ctx.sharedResources.scheduledTaskStore
    val operation = action match
      case "pause" if id.nonEmpty => store.setEventTaskEnabled(id, false)
      case "resume" if id.nonEmpty => store.setEventTaskEnabled(id, true)
      case "cancel" if id.nonEmpty => store.cancelEventTask(id)
      case _ => IO.pure(false)
    operation.flatMap { success =>
      if !success then
        wsSend(
          Json.obj(
            "type" -> "error".asJson,
            "msgType" -> "setEventTaskState".asJson,
            "message" -> "Invalid action or task not found".asJson
          )
        )
      else
        ctx.sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange()) *>
          wsSend(Json.obj("type" -> "eventTaskState".asJson, "id" -> id.asJson, "action" -> action.asJson))
    }

  private def handleUpdateScheduledTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val upId = json.hcursor.downField("id").as[String].getOrElse("").trim
    val upSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val contentOpt = json.hcursor
      .downField("content")
      .as[String]
      .toOption
      .map(_.trim)
      .filter(_.nonEmpty)
    // project 提供即生效（"" 清空）；缺席不改。
    val projectOpt: Option[Option[String]] =
      json.hcursor.downField("project").as[String].toOption.map(raw => Some(raw.trim).filter(_.nonEmpty))
    // priority 提供即生效（钳位 0..3；0 = 清空重要度）；缺席不改。
    val priorityOpt: Option[Int] =
      if json.hcursor.get[Boolean]("eventTask").getOrElse(false) &&
        json.hcursor.downField("priority").focus.exists(_.isNull)
      then Some(0)
      else json.hcursor.downField("priority").as[Int].toOption.map(nebflow.core.scheduler.ScheduledTask.clampPriority)
    // 两段化批（2026-11-05）：name / detail 进 patch 面（detail 传 "" = 清空）。
    val nameOpt: Option[Option[String]] =
      if !json.hcursor.downField("name").succeeded then None
      else json.hcursor.downField("name").as[Option[String]].toOption.map(_.map(_.trim).filter(_.nonEmpty))
    val eventEdit = json.hcursor.get[Boolean]("eventTask").getOrElse(false)
    val conditionOpt: Option[Option[String]] =
      if eventEdit && json.hcursor.downField("condition").succeeded then
        json.hcursor.get[Option[String]]("condition").toOption.map(_.map(_.trim).filter(_.nonEmpty))
      else None
    val detailOpt: Option[Option[String]] =
      json.hcursor
        .downField("detail")
        .as[Option[String]]
        .toOption
        .map(raw => Option(raw.map(_.trim).filter(_.nonEmpty)).flatten)
    // schedule-created-card 批（2026-11-05 作者令「卡片上能原地改、能取消」）：
    // 定时任务面的**时间维度**进 patch —— triggerAt（触发时间）与 repeat（重复）。
    // 为什么加在这里而不是新开帧：见本方法头「扩 patch 面 = 零新增副作用路径」。
    //   · triggerAt：只收**已解析的绝对值**（epoch-ms 数字 / 纯数字串）。自然语言
    //     解析器（parseTriggerAt/parseTimeString）的单点在 ScheduleTool —— 在这里
    //     复刻一份 = 两条解析路必然漂移。收 "" / null = 不提供（缺席）。非数字 ⇒
    //     错误帧（自愈提示），绝不静默忽略。
    //   · repeat："" = 改回一次性（clear）；其余必须命中 ScheduleTool.validRepeat
    //     同一白名单（单源引用，不复制字符串）。
    val triggerAtRaw: Option[String] =
      json.hcursor
        .downField("triggerAt")
        .as[BigDecimal]
        .toOption
        .map(_.toBigInt.toString)
        .orElse(json.hcursor.downField("triggerAt").as[String].toOption.map(_.trim))
        .filter(_.nonEmpty)
    val triggerAtOpt: Either[String, Option[Long]] = triggerAtRaw match
      case None => Right(None)
      case Some(raw) =>
        raw.toLongOption match
          case Some(ms) => Right(Some(ms))
          case None => Left(s"triggerAt must be an epoch-ms integer (got \"$raw\") — send the absolute time in ms.")
    // repeat 提供即生效；"" = 一次性（clear）；缺席不改。
    val repeatOpt: Either[String, Option[Option[String]]] =
      json.hcursor.downField("repeat").as[String].toOption match
        case None => Right(None)
        case Some(raw) =>
          val v = raw.trim.toLowerCase
          if v.isEmpty then Right(Some(None))
          else if ScheduleTool.validRepeat.contains(v) then Right(Some(Some(v)))
          else
            Left(
              s"repeat must be one of ${ScheduleTool.validRepeat.toList.sorted.mkString("/")}, or \"\" for one-shot (got \"$raw\")"
            )
    // 自愈错误帧单点（卡片据此就地显示错误态并保留用户输入，不渲染成已保存）。
    val failUpdate: String => IO[Unit] = msg =>
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "updateScheduledTask".asJson,
          "id" -> upId.asJson,
          "message" -> msg.asJson
        )
      )
    val eventValidation = validateEventFields(json, EventValidationMode.Update, System.currentTimeMillis())
    if eventEdit && eventValidation.isLeft then failUpdate(eventValidation.left.toOption.get)
    else if upId.isEmpty then
      failUpdate("updateScheduledTask requires id — call listScheduledTasks first, then pass the entry's id.")
    else if json.hcursor.downField("creationZone").succeeded then
      val zone = json.hcursor.get[String]("creationZone").toOption.map(_.trim)
      val mixed = List("content", "project", "priority", "name", "detail", "triggerAt", "repeat")
        .exists(key => json.hcursor.downField(key).succeeded)
      if mixed then failUpdate("creationZone correction must be submitted separately from other edits")
      else if !zone.exists(java.time.ZoneId.getAvailableZoneIds.contains) then
        failUpdate("creationZone must be a valid IANA region")
      else
        sharedResources.scheduledTaskStore.findTaskById(upId).flatMap {
          case None => failUpdate(s"No entry with id $upId")
          case Some(task) if !task.isTodo || task.due.isEmpty => failUpdate("entry has no todo due rule")
          case Some(_) =>
            (for
              _ <- sharedResources.scheduledTaskStore.changeCreationZone(upId, zone.get, System.currentTimeMillis())
              saved <- sharedResources.scheduledTaskStore.findTaskById(upId)
              _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
              _ <- saved match
                case Some(task) =>
                  wsSend(
                    io.circe.Json.obj(
                      "type" -> "scheduledTaskUpdated".asJson,
                      "sessionId" -> task.sessionId.asJson,
                      "task" -> listTaskJson(task)
                    )
                  )
                case None => failUpdate("entry no longer exists")
            yield ()).handleErrorWith(e => failUpdate(s"creationZone correction failed: ${e.getMessage}"))
        }
    else
      triggerAtOpt match
        case Left(msg) => failUpdate(msg)
        case Right(ta) =>
          repeatOpt match
            case Left(msg) => failUpdate(msg)
            case Right(rp) =>
              applyUpdate(
                sharedResources,
                upId,
                upSessionId,
                contentOpt,
                projectOpt,
                priorityOpt,
                nameOpt,
                detailOpt,
                ta,
                rp,
                eventEdit,
                conditionOpt,
                failUpdate,
                wsSend
              )
    end if
  end handleUpdateScheduledTask

  /**
   * `updateScheduledTask` 的应用半步（单点：校验 → 寻址 → patch → 通知 → 广播）。
   *  校验失败一律走 failUpdate 错误帧 —— 调用方零重复。
   */
  private def applyUpdate(
    sharedResources: SharedResources,
    upId: String,
    upSessionId: String,
    contentOpt: Option[String],
    projectOpt: Option[Option[String]],
    priorityOpt: Option[Int],
    nameOpt: Option[Option[String]],
    detailOpt: Option[Option[String]],
    triggerAtOpt: Option[Long],
    repeatOpt: Option[Option[String]],
    eventEdit: Boolean,
    conditionOpt: Option[Option[String]],
    failUpdate: String => IO[Unit],
    wsSend: io.circe.Json => IO[Unit]
  ): IO[Unit] =
    val now = System.currentTimeMillis()
    val noFields = contentOpt.isEmpty && projectOpt.isEmpty && priorityOpt.isEmpty &&
      nameOpt.isEmpty && detailOpt.isEmpty && triggerAtOpt.isEmpty && repeatOpt.isEmpty && conditionOpt.isEmpty
    if noFields then
      failUpdate(
        "updateScheduledTask requires at least one field to change: content / project / priority / name / detail / triggerAt / repeat."
      )
    else if triggerAtOpt.exists(_ <= now) then
      failUpdate(
        s"triggerAt must be in the future (got ${triggerAtOpt.getOrElse(now)}) — pick a later time."
      )
    else
      sharedResources.scheduledTaskStore
        .updateTaskAndGet(upId) { t =>
          t.copy(
            content = contentOpt.getOrElse(t.content),
            project = projectOpt.getOrElse(t.project),
            priority = if t.isTodo || eventEdit then priorityOpt.getOrElse(t.priority) else t.priority,
            // 时间维度只对定时任务面生效（待办无固定触发时间：triggerAt 是「下次
            // 浮出」的内部值，repeat 无待办语义）——待办面收到这两键 = 零改动。
            triggerAt = if t.isTodo then t.triggerAt else triggerAtOpt.getOrElse(t.triggerAt),
            repeat = if t.isTodo then t.repeat else repeatOpt.getOrElse(t.repeat),
            // 两段化只对待办面生效：定时任务面 name 是 upsert 键，不算展示面。
            name = if t.isTodo || eventEdit then nameOpt.getOrElse(t.name) else t.name,
            condition = conditionOpt.getOrElse(t.condition),
            // 定时任务面 detail = description（schedule-todo-unify 批 2026-11-06：
            // 原口径「task 面恒不变」由本批合并，两面同 patch 语义；"" = 清空）。
            detail = detailOpt.getOrElse(t.detail)
          )
        }
        .flatMap {
          case Some(updated) =>
            for
              _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
              // 单点行 JSON（listTaskJson）：新增三键自动随广播带出，且与 list
              // 面逐字段同形——两处各自手写 JSON 是漂移源。
              _ <- wsSend(
                io.circe.Json.obj(
                  "type" -> "scheduledTaskUpdated".asJson,
                  "sessionId" -> updated.sessionId.asJson,
                  "task" -> (if eventEdit then
                               listTaskJson(updated).deepMerge(
                                 Json.obj(
                                   "condition" -> updated.condition.asJson
                                 )
                               )
                             else listTaskJson(updated))
                )
              )
            yield ()
          case None =>
            // 幂等宽容：行已不在 ⇒ 回 deleted 帧让 UI 收敛到同态；**同时**回错误帧
            // （schedule-created-card 批）：卡片必须就地说「条目已不存在」，不许把
            // 这次编辑渲染成「已保存」（失败可见 = 本批验收第 5 条）。
            wsSend(
              io.circe.Json.obj(
                "type" -> "scheduledTaskDeleted".asJson,
                "id" -> upId.asJson,
                "sessionId" -> upSessionId.asJson
              )
            ) *> failUpdate(
              s"No entry with id \"$upId\" — it was cancelled or completed elsewhere; nothing was saved."
            )
        }
    end if
  end applyUpdate

  /**
   * `completeTodo` — 打卡 UI 销账腿（认知二期产品批③）：与 delete 的区别 =
   * **留 done 痕**（done-records JSONL，周报数据源）。
   *
   * 待办体系统一批（2026-11-04）改语义：**软删**——不再 `deleteTask`，而是置
   * `completedAt`。理由：① 取消完成（`uncompleteTodo`）要能一键回退，行删了就
   * 无从回退；② DoneRecord 是周报数据源，但「完成」这件事本身也必须留在真源里
   * （完成态、完成时刻、归档视图都要它），删行等于把唯一副本销毁；③ 已完成行被
   * 读口（getAllTodos/getAllDueTodos/getAllPendingTasks）排除 ⇒ 不进收件箱、不被
   * scheduler 浮出，用户面与改前「行消失」表现一致。
   *
   * 广播兼容策略 = **新帧 + 老帧同发**：
   *   - `scheduledTaskCompleted {id, sessionId, completedAt, task}` 新帧——新前端
   *     据此区分「完成」（可撤销、可进归档）与「删除」（不可逆）；
   *   - `scheduledTaskDeleted {id, sessionId}` 老帧照发——`js/scheduled-task.js`
   *     现有消费点是「把行从收件箱摘掉」，对完成语义**恰好同形**，故老前端零改动
   *     即正确（双发不会二次摘行：摘行幂等）。老帧不删的原因：删了就要求所有前端
   *     同一批升级，跨版本实例会把完成行留在面上。
   * 幂等：重复打卡不重复记 done 痕、不改已记录的完成时刻；行已不在（他窗已硬
   * 删）⇒ 照发 deleted 帧收敛（改前口径不变）。
   */
  private def handleCompleteTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val cpSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val cpId = json.hcursor.downField("id").as[String].getOrElse("")
    if cpSessionId.nonEmpty && cpId.nonEmpty then
      sharedResources.scheduledTaskStore.findTaskById(cpId).flatMap {
        case Some(t) if t.isTodo && t.decision.exists(_.answer.isEmpty) =>
          // 期 1 完成门控：决策待办未作答不可完成（作答过的放行，走下方正常完成腿）。
          // secret 题本期不可作答 ⇒ 给出专属码，客户端据码禁用而非弹串。
          val d = t.decision.get
          val (code, msg) =
            if d.secret then nebflow.core.scheduler.DecisionAnswerRules.CodeSecret -> "这是敏感决策题，本期不能在待办里完成；请走原始会话。"
            else nebflow.core.scheduler.DecisionAnswerRules.CodeUnanswered -> "先作答再完成：这是决策待办，请先选择或填写答案。"
          wsSend(
            io.circe.Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "completeTodo".asJson,
              "code" -> code.asJson,
              "id" -> t.id.asJson,
              "message" -> msg.asJson
            )
          )
        case Some(t) if t.isTodo =>
          val now = System.currentTimeMillis()
          // 幂等：已完成的再次打卡沿用首次完成时刻，不重复写 done 痕（周报不虚涨）。
          val completedAt = t.completedAt.getOrElse(now)
          for
            _ <-
              if t.isCompleted then IO.unit
              else
                sharedResources.doneRecordStore.record(
                  nebflow.core.scheduler.DoneRecord(
                    taskId = t.id,
                    name = t.name,
                    content = t.content,
                    sessionId = t.sessionId,
                    doneAt = now,
                    via = nebflow.core.scheduler.DoneRecord.ViaWs
                  )
                )
            _ <- sharedResources.scheduledTaskStore
              .updateTask(t.sessionId, t.id)(_.copy(completedAt = Some(completedAt)))
              .void
            completed = t.copy(completedAt = Some(completedAt))
            _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
            // 新帧（完成语义，可撤销）
            _ <- wsSend(
              io.circe.Json.obj(
                "type" -> "scheduledTaskCompleted".asJson,
                "id" -> completed.id.asJson,
                "sessionId" -> completed.sessionId.asJson,
                "completedAt" -> completed.completedAt.asJson,
                "task" -> listTaskJson(completed)
              )
            )
            // 老帧（既有前端唯一消费点：摘行；与完成语义同形，双发零冲突）
            _ <- wsSend(
              io.circe.Json.obj(
                "type" -> "scheduledTaskDeleted".asJson,
                "id" -> completed.id.asJson,
                "sessionId" -> completed.sessionId.asJson
              )
            )
          yield ()
          end for
        case Some(t) =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "completeTodo".asJson,
              "message" -> s"Id ${t.id} is a scheduled task, not a todo — use deleteScheduledTask.".asJson
            )
          )
        case None =>
          // 幂等宽容：行已不在（他窗已销/已删）⇒ 照发 deleted 帧，UI 收敛到同态。
          wsSend(
            io.circe.Json.obj(
              "type" -> "scheduledTaskDeleted".asJson,
              "id" -> cpId.asJson,
              "sessionId" -> cpSessionId.asJson
            )
          )
      }
    else IO.unit
    end if
  end handleCompleteTodo

  /**
   * 作答注入正文（模型面）：选项取 title（不取 id，agent 读人话）；自由文本单列。
   * 纯函数，供 mailbox 载荷与单测共用。
   */
  private[gateway] def decisionAnswerPayload(
    t: nebflow.core.scheduler.ScheduledTask,
    ans: nebflow.core.scheduler.DecisionAnswer
  ): String =
    val d = t.decision.getOrElse(nebflow.core.scheduler.TodoDecision())
    val titles = ans.selectedOptionIds.flatMap(id => d.options.find(_.id == id).map(_.title.trim))
    val picked = if titles.isEmpty then "（无）" else titles.mkString("、")
    val other = ans.otherText.filter(_.nonEmpty).map(s => s"\n补充文字：$s").getOrElse("")
    val title = t.name.map(_.trim).filter(_.nonEmpty).getOrElse(t.content.trim)
    s"[TODO-DECISION-ANSWER] 作者已作答待办决策「$title」（id=${t.id}）。\n" +
      s"问题：${d.question}\n所选：$picked$other"

  /**
   * `answerTodoDecision`（待办决策统一批 2026-11-22，期 1）：决策作答写**真源**
   * （`decision.answer`），不是聊天文本。帧 `{sessionId, id, selectedOptionIds[], otherText?, via?}`。
   * 校验走 [[nebflow.core.scheduler.DecisionAnswerRules]]；拒绝回 error 帧带 `code`，
   * 客户端据码渲染。成功：写回 → notifyTaskChange → 回执 `todoDecisionAnswered`。
   * 作答**不改完成态**；「作答即完成」由客户端编排 answer + completeTodo 两帧。
   * 已完成的待办不接受改答（回 `decision_completed`）。
   */
  private def handleAnswerTodoDecision(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val ansId = json.hcursor.downField("id").as[String].getOrElse("")
    val ansSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val selected = json.hcursor.downField("selectedOptionIds").as[List[String]].getOrElse(Nil)
    val otherText = json.hcursor.downField("otherText").as[Option[String]].getOrElse(None)
    val via = json.hcursor.downField("via").as[String].getOrElse("")
    def fail(code: String, msg: String): IO[Unit] =
      wsSend(
        io.circe.Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "answerTodoDecision".asJson,
          "code" -> code.asJson,
          "id" -> ansId.asJson,
          "message" -> msg.asJson
        )
      )
    if ansSessionId.isEmpty || ansId.isEmpty then fail("decision_bad_request", "作答帧缺 sessionId 或 id。")
    else
      sharedResources.scheduledTaskStore.findTaskById(ansId).flatMap {
        case Some(t) if t.isTodo && t.decision.nonEmpty && t.isCompleted =>
          fail("decision_completed", "该待办已完成，不能再作答。")
        case Some(t) if t.isTodo && t.decision.nonEmpty && t.decision.exists(_.answer.nonEmpty) =>
          fail("decision_already_answered", "该决策已作答，不能重复作答。")
        case Some(t) if t.isTodo && t.decision.nonEmpty =>
          val now = System.currentTimeMillis()
          nebflow.core.scheduler.DecisionAnswerRules
            .validate(t.decision.get, selected, otherText, now, via) match
            case Left((code, msg)) => fail(code, msg)
            case Right(ans) =>
              val updated = t.copy(decision = t.decision.map(_.copy(answer = Some(ans))))
              val event = nebflow.actor.AgentCommand.ExternalEvent(
                source = "todo",
                eventType = "decision-answer",
                payload = decisionAnswerPayload(updated, ans),
                metadata = io.circe.JsonObject(
                  "todoId" -> t.id.asJson,
                  "engineOwned" -> true.asJson
                ),
                correlationId = Some(t.id)
              )
              // 先入箱（I1 必达）：入箱失败 ⇒ 不写作答、显式报错，不留「答了但 agent 没收到」。
              nebflow.core.mail.SessionMailbox
                .mailOnce(
                  t.sessionId,
                  event,
                  "todo-decision-answer",
                  s"todo-decision-answer-${t.id}",
                  coalesce = false,
                  producer = "todo-decision",
                  deduplicateReceipts = true
                )
                .flatMap {
                  case nebflow.core.mail.SessionMailbox.MailResult.Failed(cause) =>
                    fail("decision_not_persisted", s"作答未送达（$cause），请重试。")
                  case _ =>
                    for
                      _ <- sharedResources.scheduledTaskStore
                        .updateTask(t.sessionId, t.id)(x =>
                          x.copy(decision = x.decision.map(_.copy(answer = Some(ans))))
                        )
                        .void
                      // 门铃（尽力而为；信已在盘上，会话任何唤醒点都会扫箱）。
                      _ <- sharedResources.agentRegistry.get.flatMap(reg =>
                        reg.get(t.sessionId).traverse_(r => r.ref ! nebflow.actor.AgentCommand.MailboxArrived)
                      )
                      _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
                      _ <- wsSend(
                        io.circe.Json.obj(
                          "type" -> "todoDecisionAnswered".asJson,
                          "id" -> updated.id.asJson,
                          "sessionId" -> updated.sessionId.asJson,
                          "answer" -> ans.asJson,
                          "task" -> listTaskJson(updated)
                        )
                      )
                    yield ()
                }
        case Some(_) =>
          fail("decision_not_decision", "该条目不是决策待办，不能作答。")
        case None =>
          fail("decision_not_found", "条目已不存在，未保存作答。")
      }
    end if
  end handleAnswerTodoDecision

  /**
   * `uncompleteTodo` — 取消完成（待办体系统一批 2026-11-04 新增帧）：清
   * `completedAt`（行回到未完成面），DoneRecord 追加一条 `via:"undo"` 反向事件
   * 抵销（**只增不改**契约不变，见 [[nebflow.core.scheduler.DoneRecord.ViaUndo]]；
   * 周报按净额解释）。
   *
   * 幂等语义：
   *   - 已未完成 ⇒ 不再写 undo 痕（避免重复抵销把周报算歪），仍回
   *     `scheduledTaskUpdated` 让各端收敛到同态；
   *   - 行已被硬删 ⇒ 回 `scheduledTaskDeleted`（与 update 腿同款宽容，UI 自行收敛）；
   *   - 定时任务面 ⇒ 显式 error 帧（本帧只接受待办）。
   */
  private def handleUncompleteTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: io.circe.Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val json = parsedJson(text)
    val ucSessionId = json.hcursor.downField("sessionId").as[String].getOrElse("")
    val ucId = json.hcursor.downField("id").as[String].getOrElse("")
    if ucSessionId.nonEmpty && ucId.nonEmpty then
      sharedResources.scheduledTaskStore.findTaskById(ucId).flatMap {
        case Some(t) if t.isTodo =>
          val restored = t.copy(completedAt = None)
          if !t.isCompleted then
            // 幂等：本来就未完成 ⇒ 无 undo 痕，只回全量行让各端收敛。
            wsSend(
              io.circe.Json.obj(
                "type" -> "scheduledTaskUpdated".asJson,
                "sessionId" -> t.sessionId.asJson,
                "task" -> listTaskJson(t)
              )
            )
          else
            for
              _ <- sharedResources.scheduledTaskStore
                .updateTask(t.sessionId, t.id)(_.copy(completedAt = None))
                .void
              _ <- sharedResources.doneRecordStore.record(
                nebflow.core.scheduler.DoneRecord(
                  taskId = t.id,
                  name = t.name,
                  content = t.content,
                  sessionId = t.sessionId,
                  doneAt = System.currentTimeMillis(),
                  via = nebflow.core.scheduler.DoneRecord.ViaUndo
                )
              )
              _ <- sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange())
              _ <- wsSend(
                io.circe.Json.obj(
                  "type" -> "scheduledTaskUpdated".asJson,
                  "sessionId" -> restored.sessionId.asJson,
                  "task" -> listTaskJson(restored)
                )
              )
            yield ()
          end if
        case Some(t) =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "uncompleteTodo".asJson,
              "message" -> s"Id ${t.id} is a scheduled task, not a todo.".asJson
            )
          )
        case None =>
          wsSend(
            io.circe.Json.obj(
              "type" -> "scheduledTaskDeleted".asJson,
              "id" -> ucId.asJson,
              "sessionId" -> ucSessionId.asJson
            )
          )
      }
    else IO.unit
    end if
  end handleUncompleteTodo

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

  private def handleListHumanTodos(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val includeCompleted = c.get[Boolean]("includeCompleted").getOrElse(true)
    ctx.sharedResources.humanTodoStore.listAll(includeCompleted = includeCompleted).flatMap { items =>
      wsSend(
        Json.obj(
          "type" -> "humanTodoList".asJson,
          "items" -> items.asJson
        )
      )
    }
  end handleListHumanTodos

  private def handleCreateHumanTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val title = c.get[String]("title").getOrElse("").trim
    if title.isEmpty then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "createHumanTodo".asJson,
          "message" -> "title is required".asJson
        )
      )
    else
      val notes = c.get[Option[String]]("notes").toOption.flatten
      val listName = c.get[String]("listName").getOrElse("默认")
      val dueAt = c.get[Option[Long]]("dueAt").toOption.flatten
      val pinned = c.get[Boolean]("pinned").getOrElse(false)
      val todo = HumanTodo.create(title = title, notes = notes, listName = listName, dueAt = dueAt, pinned = pinned)
      ctx.sharedResources.humanTodoStore.create(todo).flatMap { saved =>
        wsSend(Json.obj("type" -> "humanTodoCreated".asJson, "item" -> saved.asJson))
      }
  end handleCreateHumanTodo

  private def handleUpdateHumanTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val c = parsedJson(text).hcursor
    val id = c.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "updateHumanTodo".asJson, "message" -> "id is required".asJson)
      )
    else
      val titleOpt = c.get[String]("title").toOption.map(_.trim).filter(_.nonEmpty)
      val notesOpt =
        if c.downField("notes").succeeded then
          Some(c.get[Option[String]]("notes").toOption.flatten.map(_.trim).filter(_.nonEmpty))
        else None
      val listNameOpt = c.get[String]("listName").toOption.map(_.trim).filter(_.nonEmpty)
      val dueAtOpt =
        if c.downField("dueAt").succeeded then Some(c.get[Option[Long]]("dueAt").toOption.flatten)
        else None
      val pinnedOpt = c.get[Boolean]("pinned").toOption
      val now = System.currentTimeMillis()
      ctx.sharedResources.humanTodoStore
        .update(id) { cur =>
          cur.copy(
            title = titleOpt.getOrElse(cur.title),
            notes = notesOpt.getOrElse(cur.notes),
            listName = listNameOpt.getOrElse(cur.listName),
            dueAt = dueAtOpt.getOrElse(cur.dueAt),
            pinned = pinnedOpt.getOrElse(cur.pinned),
            updatedAt = now
          )
        }
        .flatMap {
          case Some(updated) =>
            wsSend(Json.obj("type" -> "humanTodoUpdated".asJson, "item" -> updated.asJson))
          case None =>
            wsSend(
              Json.obj(
                "type" -> "error".asJson,
                "msgType" -> "updateHumanTodo".asJson,
                "message" -> s"Todo $id not found".asJson
              )
            )
        }
  end handleUpdateHumanTodo

  private def handleCompleteHumanTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json
          .obj("type" -> "error".asJson, "msgType" -> "completeHumanTodo".asJson, "message" -> "id is required".asJson)
      )
    else
      ctx.sharedResources.humanTodoStore.complete(id).flatMap {
        case Some(updated) => wsSend(Json.obj("type" -> "humanTodoUpdated".asJson, "item" -> updated.asJson))
        case None =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "completeHumanTodo".asJson,
              "message" -> s"Todo $id not found".asJson
            )
          )
      }
  end handleCompleteHumanTodo

  private def handleUncompleteHumanTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "uncompleteHumanTodo".asJson,
          "message" -> "id is required".asJson
        )
      )
    else
      ctx.sharedResources.humanTodoStore.uncomplete(id).flatMap {
        case Some(updated) => wsSend(Json.obj("type" -> "humanTodoUpdated".asJson, "item" -> updated.asJson))
        case None =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "uncompleteHumanTodo".asJson,
              "message" -> s"Todo $id not found".asJson
            )
          )
      }
  end handleUncompleteHumanTodo

  private def handleDeleteHumanTodo(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "deleteHumanTodo".asJson, "message" -> "id is required".asJson)
      )
    else
      ctx.sharedResources.humanTodoStore.delete(id).flatMap { _ =>
        wsSend(Json.obj("type" -> "humanTodoDeleted".asJson, "id" -> id.asJson))
      }
  end handleDeleteHumanTodo

  private def handleForwardTodoToSpider(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    import ctx.*
    val c = parsedJson(text).hcursor
    val id = c.get[String]("id").getOrElse("").trim
    val reqSessionId = c.get[String]("targetSessionId").toOption.orElse(c.get[String]("sessionId").toOption)
    if id.isEmpty then
      wsSend(
        Json.obj(
          "type" -> "error".asJson,
          "msgType" -> "forwardTodoToSpider".asJson,
          "message" -> "id is required".asJson
        )
      )
    else
      sharedResources.humanTodoStore.findById(id).flatMap {
        case None =>
          wsSend(
            Json.obj(
              "type" -> "error".asJson,
              "msgType" -> "forwardTodoToSpider".asJson,
              "message" -> s"Todo $id not found".asJson
            )
          )
        case Some(todo) =>
          resolveDefaultSpiderSession(ctx, reqSessionId).flatMap { targetSid =>
            if targetSid.isEmpty then
              wsSend(
                Json.obj(
                  "type" -> "error".asJson,
                  "msgType" -> "forwardTodoToSpider".asJson,
                  "message" -> "No active Bot session".asJson
                )
              )
            else
              val now = System.currentTimeMillis()
              val notePart = todo.notes.map(n => s"\n备注：$n").getOrElse("")
              val payload = s"[来自待办的转发] ${todo.title}$notePart"
              val meta =
                Json.obj("todoId" -> todo.id.asJson, "forwardedAt" -> now.asJson, "source" -> "human-todo".asJson)
              val row = UiMessage.User(
                payload,
                injected = true,
                timestamp = now,
                source = Some("human-todo"),
                eventType = Some("forward"),
                schedule = Some(meta)
              )
              val extra = JsonObject("timestamp" -> now.asJson, "schedule" -> meta)
              val event = nebflow.actor.AgentCommand.ExternalEvent(
                source = "human-todo",
                eventType = "forward",
                payload = payload,
                metadata = JsonObject("todoId" -> todo.id.asJson, "forwardedAt" -> now.asJson),
                correlationId = Some(s"human-todo:${todo.id}:$now")
              )
              for
                targetLabel <- nebflow.agent.BotIdentityResolver
                  .resolveForSession(Some(targetSid), sessionStore)
                  .map(_.map(_.name).getOrElse("Bot 会话"))
                  .handleError(_ => "Bot 会话")
                _ <- InjectionChannel
                  .deliver(sessionStore, projectCreateBroadcast, targetSid, row, extra = extra)
                  .handleError(_ => ())
                _ <- ensureAgent(targetSid)(actor => IO(actor ! event)).handleError(_ => ())
                updatedOpt <- sharedResources.humanTodoStore.markForwarded(todo.id, targetSid, targetLabel, now)
                _ <- updatedOpt
                  .traverse_(u => wsSend(Json.obj("type" -> "humanTodoUpdated".asJson, "item" -> u.asJson)))
              yield ()
          }
      }
  end handleForwardTodoToSpider

  // ===== EventTask (自动任务：面向 Spider) =====

  private def handleListEventTasks(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    for
      tasks <- ctx.sharedResources.eventTaskStore.listAll()
      legacyRows <- ctx.sharedResources.scheduledTaskStore.getAllPendingTasks.map(_.filterNot(_.isTodo))
      legacyTasks = legacyRows.sortBy(t => (t.triggerAt, t.createdAt, t.id)).map { t =>
        Json.obj(
          "id" -> t.id.asJson,
          "title" -> t.name
            .filter(_.trim.nonEmpty)
            .getOrElse(t.content.linesIterator.nextOption().getOrElse(""))
            .asJson,
          "content" -> t.content.asJson,
          "triggerAt" -> t.triggerAt.asJson,
          "repeat" -> t.repeat.asJson,
          "condition" -> t.condition.asJson,
          "sessionId" -> t.sessionId.asJson,
          "enabled" -> t.enabled.asJson,
          "readOnly" -> true.asJson,
          "isLegacy" -> true.asJson
        )
      }
      _ <- wsSend(
        Json.obj(
          "type" -> "eventTaskList".asJson,
          "tasks" -> tasks.asJson,
          "legacyTasks" -> legacyTasks.asJson
        )
      )
    yield ()
  end handleListEventTasks

  private def buildEventTriggerSpec(
    kind: EventTaskKind,
    triggerAtOpt: Option[Long],
    repeatOpt: Option[String],
    probeKindRaw: Option[String],
    probeParamRaw: Option[String],
    intervalMsOpt: Option[Long],
    now: Long
  ): EventTriggerSpec =
    val cleanRepeat = repeatOpt.map(_.trim).filter(r => r.nonEmpty && r != "none")
    kind match
      case EventTaskKind.Scheduled =>
        EventTriggerSpec.Scheduled(triggerAt = triggerAtOpt.getOrElse(now + 3_600_000L), repeat = cleanRepeat)
      case EventTaskKind.Conditional =>
        val rawParam = probeParamRaw.map(_.trim).filter(_.nonEmpty).getOrElse("true")
        val (detectedKind, _) = ConditionalProbeKind.detectFromCondition(rawParam)
        val pk = probeKindRaw.flatMap(s => ConditionalProbeKind.fromWire(s).toOption).getOrElse(detectedKind)
        val intervalMs = math.max(60_000L, intervalMsOpt.getOrElse(15 * 60 * 1000L))
        EventTriggerSpec.Conditional(
          probeKind = pk,
          probeParam = rawParam,
          intervalMs = intervalMs,
          nextCheckAt = triggerAtOpt.getOrElse(now + intervalMs),
          repeat = cleanRepeat
        )
      case EventTaskKind.Heartbeat =>
        val intervalMs = math.max(60_000L, intervalMsOpt.getOrElse(30 * 60 * 1000L))
        EventTriggerSpec.Heartbeat(intervalMs = intervalMs, nextBeatAt = now + intervalMs)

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
      val probeKindRaw = c.get[String]("probeKind").toOption
      val probeParamRaw = c.get[String]("probeParam").toOption
      val intervalMsOpt = c.get[Long]("intervalMs").toOption
      val reqSid = c.get[String]("targetSessionId").toOption.orElse(c.get[String]("sessionId").toOption)
      val now = System.currentTimeMillis()
      for
        sid <- resolveDefaultSpiderSession(ctx, reqSid)
        spec = buildEventTriggerSpec(kind, triggerAtOpt, repeatOpt, probeKindRaw, probeParamRaw, intervalMsOpt, now)
        task = EventTask.create(
          title = if title.nonEmpty then title else content,
          content = if content.nonEmpty then content else title,
          targetSessionId = sid,
          kind = kind,
          triggerSpec = spec,
          source = EventTaskSource.System,
          now = now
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
      val probeParamOpt = c.get[String]("probeParam").toOption.map(_.trim).filter(_.nonEmpty)
      val intervalMsOpt = c.get[Long]("intervalMs").toOption
      val now = System.currentTimeMillis()
      ctx.sharedResources.eventTaskStore
        .updateById(id) { cur =>
          val nextKind = kindOpt.getOrElse(cur.kind)
          val nextTriggerAt = triggerAtOpt.orElse(cur.nextTriggerAt)
          val nextRepeat = repeatOpt.getOrElse(cur.repeatPattern)
          val nextSpec = buildEventTriggerSpec(
            nextKind,
            nextTriggerAt,
            nextRepeat,
            None,
            probeParamOpt.orElse(cur.triggerSpec match
              case cc: EventTriggerSpec.Conditional => Some(cc.probeParam)
              case _ => None),
            intervalMsOpt,
            now
          )
          val computedNext = nextSpec match
            case EventTriggerSpec.Scheduled(at, _, _) => Some(at)
            case EventTriggerSpec.Conditional(_, _, _, at, _, _, _) => Some(at)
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

  private def handleClaimLegacyTask(
    ctx: WsDispatchCtx,
    text: String,
    wsSend: Json => IO[Unit],
    watchSession: ExplorerWatchSession
  ): IO[Unit] =
    val id = parsedJson(text).hcursor.get[String]("id").getOrElse("").trim
    if id.isEmpty then
      wsSend(
        Json.obj("type" -> "error".asJson, "msgType" -> "claimLegacyTask".asJson, "message" -> "id is required".asJson)
      )
    else
      TodoEventMigration
        .claimLegacyTask(
          id,
          ctx.sharedResources.scheduledTaskStore,
          ctx.sharedResources.eventTaskStore,
          ctx.sharedResources.humanTodoStore
        )
        .flatMap {
          case Left(err) =>
            wsSend(
              Json.obj("type" -> "error".asJson, "msgType" -> "claimLegacyTask".asJson, "message" -> err.asJson)
            )
          case Right(claimed) =>
            val notifyAndEmit = claimed.eventTask match
              case Some(ev) =>
                ctx.sharedResources.eventTaskService.traverse_(_.notifyTaskChange()) *>
                  wsSend(Json.obj("type" -> "eventTaskCreated".asJson, "task" -> ev.asJson))
              case None =>
                claimed.humanTodo match
                  case Some(ht) => wsSend(Json.obj("type" -> "humanTodoCreated".asJson, "item" -> ht.asJson))
                  case None => IO.unit
            ctx.sharedResources.scheduledTaskService.traverse_(_.notifyTaskChange()) *>
              notifyAndEmit *>
              wsSend(Json.obj("type" -> "legacyTaskClaimed".asJson, "id" -> id.asJson))
        }
  end handleClaimLegacyTask

end WsTasksWorkspaceHandlers
