/* 从 RestApiRoutes 迁出(行为保持重构,2026-09-24)。 */
package nebflow.gateway

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.*
import nebflow.core.schedule.FreezeSchedule.given
import nebflow.service.ConfigService
import nebflow.shared.PathUtil
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * 配置域(config,F 步 2026-09-24):原 RestApiRoutes.routes 巨型 match 的
 * /config(GET+PATCH)、/safety 全族、/canvas-tabs 全族 case 逐字迁入(域内
 * 保持原 case 相对目录顺序),行为保持;经 RestApiRoutes.routes 级联挂载,
 * 各臂首段路径字面量(config/safety/canvas-tabs)与其余域互不重叠。
 */
private[gateway] object ConfigRoutes:

  /** P6 保存期校验目录：provider → 模型 id 集（取自配置；只读 id，不碰 key）。 */
  private[gateway] def modelRuleCatalog(cfgStr: String): nebflow.llm.rules.ModelRuleDsl.Catalog =
    val providers = io.circe.parser
      .parse(cfgStr)
      .toOption
      .flatMap(_.hcursor.downField("llm").downField("providers").focus)
      .flatMap(_.asObject)
      .map(_.toList)
      .getOrElse(Nil)
    nebflow.llm.rules.ModelRuleDsl.Catalog(providers.map { case (pid, pj) =>
      val ids = pj.hcursor
        .downField("models")
        .focus
        .flatMap(_.asArray)
        .getOrElse(Vector.empty)
        .flatMap(_.hcursor.downField("id").as[String].toOption)
        .toSet
      pid -> ids
    }.toMap)

  private def modelRuleDraftJson(d: nebflow.llm.rules.ModelRuleStaging.Draft): Json =
    Json.obj(
      "id" -> d.id.asJson,
      "revision" -> d.revision.asJson,
      "path" -> d.path.toString.asJson,
      "base" -> d.base.asJson,
      "candidate" -> d.candidate.asJson,
      "hunks" -> nebflow.llm.rules.ModelRuleStaging
        .hunks(d)
        .map(h =>
          Json.obj(
            "id" -> h.id.asJson,
            "oldStart" -> h.oldStart.asJson,
            "oldCount" -> h.oldCount.asJson,
            "newStart" -> h.newStart.asJson,
            "newCount" -> h.newCount.asJson
          )
        )
        .asJson
    )

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {
      // 保温闭锁状态：只返回分类原因、计数和 epoch 时间；失败文本/密钥不出进程。
      case req @ GET -> Root / "config" / "keep-warm" / "status" =>
        withAuth(req) {
          for
            cfg <- sharedResources.cacheGovernanceRef.get
            runtime = nebflow.llm.KeepWarmRuntime.installed
            state = runtime.map(_.lockoutState)
            retryAt = runtime.flatMap(rt => rt.lockoutState.retryAtMs.orElse(rt.sessionRetryAtMs))
            reason = runtime.flatMap(_.failureReason)
            resp <- Ok(
              Json.obj(
                "enabled" -> cfg.keepWarmSendsEnabled.asJson,
                "sessionLockouts" -> state.map(_.sessionCount).getOrElse(0).asJson,
                "globalReason" -> state.flatMap(_.globalReason).asJson,
                "sessionReason" -> reason.asJson,
                "retryAtMs" -> retryAt.asJson,
                "pricingCalibrated" -> cfg.pricing.entries.nonEmpty.asJson
              )
            )
          yield resp
        }

      case req @ POST -> Root / "config" / "keep-warm" / "retry" =>
        withAuth(req) {
          nebflow.llm.KeepWarmRuntime.installed.foreach(_.retryNow())
          Ok(Json.obj("retried" -> true.asJson))
        }

      case req @ PUT -> Root / "config" / "keep-warm" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.get[Boolean]("enabled") match
              case Left(_) => BadRequest(Json.obj("error" -> "enabled must be boolean".asJson))
              case Right(enabled) =>
                ConfigService.setKeepWarmEnabled(enabled) *>
                  ConfigService.getConfig.flatMap { raw =>
                    val loaded = io.circe.parser
                      .parse(raw)
                      .toOption
                      .flatMap(_.hcursor.downField("cacheGovernance").focus)
                      .map(json => nebflow.llm.CacheGovernanceConfig.load(Some(json)))
                      .getOrElse(nebflow.llm.CacheGovernanceConfig.default)
                    sharedResources.cacheGovernanceRef.set(loaded) *>
                      IO(nebflow.llm.KeepWarmRuntime.installed.foreach(_.reconfigure(loaded))) *>
                      wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                      Ok(Json.obj("updated" -> true.asJson, "enabled" -> enabled.asJson))
                  }
          }
        }

      // Config
      case req @ GET -> Root / "config" =>
        withAuth(req) {
          ConfigService.getConfig.flatMap { cfg =>
            ConfigService.isConfigured.flatMap { configured =>
              // P0（2026-08-30）：freezeState 进 REST 通道——前端刷新/重连若走
              // REST 拉配置（而非仅依赖 WS serverConfig 推送），也能读到当前
              // 冻结态（含 skip 语义：skipped=true/frozen=false）。
              for
                wsCfg <- sharedResources.freezeScheduleRef.get
                skipUntil <- sharedResources.freezeSkipUntilRef.get
                resp <- Ok(
                  Json.obj(
                    "config" -> cfg.asJson,
                    "configured" -> configured.asJson,
                    "freezeState" -> nebflow.core.schedule.FreezeSchedule
                      .freezeStateNode(wsCfg, skipUntil, System.currentTimeMillis())
                      .asJson
                  )
                )
              yield resp
            }
          }
        }

      // ── 权限模式（应用级全局单一来源；permshield S1 / 2026-09-13 作者重裁）──────
      // GET /api/safety —— 全局权限模式的**权威观测面**（QA/CLI 可 curl 判定）：
      //   defaultMode = 当前生效值（读不到有效值 ⇒ 启动默认顶档，见 GlobalSafety）；
      //   configured  = 配置文件里是否写了**可识别**的显式值（三档之一）。键缺失 /
      //                 类型不符 / 值不可识别 / 文件不可解析 一律 false。
      case req @ GET -> Root / "safety" =>
        withAuth(req) {
          val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
          (for
            mode <- nebflow.core.GlobalSafety.defaultMode
            rawValue <- IO
              .blocking {
                if !os.exists(configPath) then None
                else
                  io.circe.parser
                    .parse(os.read(configPath))
                    .toOption
                    .flatMap(_.hcursor.downField("safety").downField("defaultMode").as[String].toOption)
              }
              .handleErrorWith(_ => IO.pure(None))
          yield Json.obj(
            "defaultMode" -> nebflow.core.SafetyMode.toString(mode).asJson,
            "configured" -> rawValue.exists(v => nebflow.core.SafetyMode.fromWire(v).isDefined).asJson,
            "source" -> configPath.toString.asJson
          )).flatMap(Ok(_))
        }

      // PUT /api/safety/mode —— 全局权限模式的 REST 写入口（定向写，不走
      // `PATCH /api/config` 的全量快照语义，避免陈旧底稿回滚无关键）。
      // permshield S1 起这是**两个写入口之一**：另一个是 WS `setSafetyMode`（盾牌），
      // 二者共用同一个 `ConfigService.setSafetyDefaultMode` ⇒ 同一条持久路径。
      // 非三档显式值 ⇒ 400 且**不落盘**（不静默兜底）。
      case req @ PUT -> Root / "safety" / "mode" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val rawMode = body.hcursor.downField("mode").as[String].toOption.getOrElse("")
            nebflow.core.SafetyMode.fromWire(rawMode) match
              case None =>
                BadRequest(
                  Json.obj(
                    "error" -> s"unknown mode '$rawMode' — valid: confirm-edits, auto-edits, auto-all".asJson
                  )
                )
              case Some(mode) =>
                val modeStr = nebflow.core.SafetyMode.toString(mode)
                ConfigService.setSafetyDefaultMode(modeStr) *>
                  wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                  Ok(Json.obj("updated" -> true.asJson, "defaultMode" -> modeStr.asJson))
          }
        }

      // ── Canvas tabs 服务端持久化（F1 根治，2026-08-30）────────────────────
      // 作者报告「JVM 重启后标签页丢失」——浏览器 localStorage 不可靠（Safari
      // 无痕/多窗口 removeItem 竞态/清理）。服务端存档 ~/.nebflow/canvas_tabs.json
      // 与 sessionStore 同生命周期，JVM 重启保留；前端 restoreTabs 优先拉这里。
      // 契约（与 Frontend 同步）：GET → 200 {v:2,tabs:[...],tombstones?} 或 404
      // （无存档）；PUT body {v:2,tabs:[...],tombstones?,reopened?} → 200 {ok:true}
      // —— #910（2026-10-26）起 PUT 不再整档覆盖：锁内 load→merge→save 落墓碑
      // 语义（关闭意图优先，显式重开才恢复，TTL 30d/上限 500）；非法输入 400 /
      // 超限 413 不落盘。
      // 跨设备实时同步（canvas-tab-sync 批 2026-11-17）：作者报障「各端 canvas
      // 页签不同步——单实例的本意就是任一端开/关/切其他端一致」。此前存档只在
      // 页面加载时被 GET（restoreTabs），运行中无推送腿。修法=补最小广播：PUT
      // 接受落盘后把**合并后的权威存档**经既有 wsHub.broadcast 外推一帧
      // `canvasTabsChanged`（configUpdated / projectArchived 同面零第二套推送），
      // 各端按 #910 墓碑语义就地收敛（详见 js/canvas.js applyLiveTabsFrame）。
      case req @ GET -> Root / "canvas-tabs" =>
        withAuth(req) {
          val store = new CanvasTabStore(PathUtil.dataRoot / "canvas_tabs.json")
          (
            nebflow.core.project.ProjectStore.list().handleError(_ => Nil),
            BotStore.default.list.handleError(_ => Nil)
          ).parTupled.flatMap { (projects, bots) =>
            store.backfillProjects(projects, PathUtil.dataRoot, bots).flatMap {
              case Some(json) => Ok(json)
              case None => NotFound(Json.obj("error" -> "no canvas tabs archive".asJson))
            }
          }
        }

      case req @ GET -> Root / "canvas-writer" =>
        withRecoveryPrincipal(req) { principal =>
          canvasTakeover
            .canvasRole(principal, req.params.getOrElse("clientId", ""), req.params.getOrElse("tabInstanceId", ""))
            .flatMap {
              case Some(epoch) => Ok(Json.obj("role" -> "writer".asJson, "epoch" -> epoch.asJson))
              case None => Ok(Json.obj("role" -> "reader".asJson, "epoch" -> Json.Null))
            }
        }

      case req @ POST -> Root / "canvas-writer" / action if action == "claim" || action == "release" =>
        withRecoveryPrincipal(req) { principal =>
          req.attemptAs[Json].value.flatMap {
            case Left(_) => BadRequest(Json.obj("error" -> "invalid_body".asJson))
            case Right(body) =>
              val c = body.hcursor
              val client = c.get[String]("clientId").toOption.filter(s => s.trim.nonEmpty && s.length <= 128)
              val tab = c.get[String]("tabInstanceId").toOption.filter(s => s.trim.nonEmpty && s.length <= 128)
              (client, tab) match
                case (Some(id), Some(t)) if action == "claim" =>
                  canvasTakeover.claimCanvas(principal, id, t, c.get[Long]("expectedEpoch").toOption).flatMap {
                    case Some(epoch) =>
                      wsHub.broadcast(ConsoleTakeover.writerChangedFrame(epoch)) *>
                        Ok(Json.obj("role" -> "writer".asJson, "epoch" -> epoch.asJson))
                    case None =>
                      // 唯一拒绝面 = `expectedEpoch` 不匹配（严格 compare-and-set）。正常 claim
                      // 不带 expectedEpoch ⇒ 恒授予（静默抢占，2026-11-19 作者令）；这里仍是
                      // 真实「保存失败」文案，不含任何接管/让出措辞。
                      Conflict(
                        Json.obj(
                          "error" -> "writer_already_held".asJson,
                          "message" -> "保存失败，本次修改未保存到服务器。".asJson,
                          "role" -> "reader".asJson
                        )
                      )
                  }
                case (Some(id), Some(t)) =>
                  c.get[Long]("epoch").toOption match
                    case Some(epoch) =>
                      canvasTakeover.releaseCanvas(principal, id, t, epoch).flatMap {
                        case true => Ok(Json.obj("role" -> "reader".asJson))
                        case false => Conflict(Json.obj("error" -> "stale_writer_epoch".asJson))
                      }
                    case None => BadRequest(Json.obj("error" -> "invalid_epoch".asJson))
                case _ => BadRequest(Json.obj("error" -> "invalid_writer_identity".asJson))
              end match
          }
        }

      case req @ PUT -> Root / "canvas-tabs" =>
        withRecoveryPrincipal(req) { principal =>
          // 读 body 有界：take(max+1) 后超限即 413，防大 payload 拉爆内存。
          val maxBytes = CanvasTabs.MaxBodyBytes
          req.body.take(maxBytes.toLong + 1).compile.toVector.flatMap { bytes =>
            val raw = bytes.toArray
            val parsed =
              if raw.length <= maxBytes then
                io.circe.parser.parse(new String(raw, java.nio.charset.StandardCharsets.UTF_8)).toOption
              else None
            val cursor = parsed.map(_.hcursor)
            val client =
              cursor.flatMap(_.get[String]("clientId").toOption).filter(s => s.trim.nonEmpty && s.length <= 128)
            val tab =
              cursor.flatMap(_.get[String]("tabInstanceId").toOption).filter(s => s.trim.nonEmpty && s.length <= 128)
            val epoch = cursor.flatMap(_.get[Long]("epoch").toOption)
            val operation = parsed.filter(_.hcursor.downField("operationId").succeeded)
            def save: IO[Response[IO]] = if operation.nonEmpty then
              val json = operation.get
              new CanvasTabStore(PathUtil.dataRoot / "canvas_tabs.json").applyOperation(json).flatMap {
                case Left(reason) =>
                  logger.warn(
                    s"canvas tab operation rejected: $reason source=${req.remoteAddr} operationId=${json.hcursor.get[String]("operationId").getOrElse("invalid")}"
                  ) *>
                    BadRequest(Json.obj("error" -> reason.asJson))
                case Right((result, duplicate)) =>
                  val ack = Json.obj(
                    "ok" -> true.asJson,
                    "operationId" -> result.hcursor.downField("operationId").focus.getOrElse(Json.Null),
                    "writeVersion" -> result.hcursor.downField("writeVersion").focus.getOrElse(Json.Null)
                  )
                  (if duplicate then IO.unit
                   else wsHub.broadcast(result.deepMerge(Json.obj("type" -> "canvasTabsChanged".asJson)))) *> Ok(ack)
              }
            else
              CanvasTabs.parseBody(raw, maxBytes) match
                case Left((status, msg)) =>
                  val st = org.http4s.Status.fromInt(status).getOrElse(Status.BadRequest)
                  IO.pure(Response[IO](status = st).withEntity(Json.obj("error" -> msg.asJson)))
                case Right(json) =>
                  (logger.warn(s"canvas tabs legacy PUT deprecated; missing tabs ignored, source=${req.remoteAddr}") *>
                    new CanvasTabStore(PathUtil.dataRoot / "canvas_tabs.json")
                      .mergeSave(json, source = req.remoteAddr.fold("unknown")(_.toString)))
                    .flatMap { merged =>
                      // 写穿即外推（canvas-tab-sync 批 2026-11-17）：合并后的权威
                      // 存档广播给全部已连端，他端开/关/切/排序即时跟随，不等刷新。
                      // 帧载荷 = GET 同构（v/tabs/tombstones/activeTabId）+ type 键。
                      wsHub.broadcast(
                        merged.deepMerge(Json.obj("type" -> "canvasTabsChanged".asJson))
                      ) *> Ok(ApiJson.ok)
                    }
                    .handleErrorWith { e =>
                      logger.error(s"canvas tabs save failed: ${e.getMessage}") *>
                        IO.pure(
                          Response[IO](status = Status.InternalServerError)
                            .withEntity(Json.obj("error" -> s"save failed: ${e.getMessage}".asJson))
                        )
                    }
            (client, tab, epoch) match
              case (Some(id), Some(t), Some(e)) =>
                canvasTakeover.withCanvasWriter(principal, id, t, e)(save).flatMap {
                  case Some(response) => IO.pure(response)
                  case None =>
                    Conflict(
                      Json.obj(
                        "error" -> "stale_writer_epoch".asJson,
                        "message" -> "保存失败，本次修改未保存到服务器。".asJson,
                        "role" -> "reader".asJson
                      )
                    )
                }
              case _ =>
                Conflict(
                  Json.obj(
                    "error" -> "canvas_read_only".asJson,
                    "message" -> "保存失败，本次修改未保存到服务器。".asJson,
                    "role" -> "reader".asJson
                  )
                )
            end match
          }
        }

      // ── Executors（executor-registry 批 2026-10-03）──────────────────────
      // GET /api/executors —— 统一 delegate 的执行器快照：全部在册执行器 +
      // 文件系统检测（外部 CLI：PATH + 常用前缀）+ 配置态（default/disabled）。
      // 每次调用现检测（外部 CLI 安装/卸载即时反映），配置块热读。
      case req @ GET -> Root / "executors" =>
        withAuth(req) {
          Ok(nebflow.core.executor.ExecutorRegistry.snapshotJson)
        }

      case req @ GET -> Root / "executors" / id / "model" =>
        withAuth(req) {
          val supported = Set("claude-code", "codex").contains(id)
          if !nebflow.core.executor.ExecutorRegistry.defs.exists(d => d.id == id && d.external) then
            NotFound(Json.obj("error" -> "unknown executor".asJson))
          else
            Ok(
              Json.obj(
                "model" -> nebflow.core.executor.ExecutorRegistry.configuredModel(id).asJson,
                "supported" -> supported.asJson,
                "suggestions" -> (if id == "claude-code" then List("sonnet", "opus")
                                  else if id == "codex" then List("o3")
                                  else Nil) .asJson
              )
            )
        }

      case req @ PUT -> Root / "executors" / id / "model" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.get[String]("model") match
              case Left(_) => BadRequest(Json.obj("error" -> "model must be a string".asJson))
              case Right(model) =>
                ConfigService.setExecutorModel(id, model).flatMap {
                  case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                  case Right(_) => Ok(Json.obj("updated" -> true.asJson, "model" -> model.trim.asJson))
                }
          }
        }

      // PUT /api/executors/default —— 设默认执行器。body {"id": "<executorId>"};
      // 未在册 ⇒ 400 不落盘。内置执行器不可 disabled（无 disabled 臂——面板
      // 只切 default；disabled 白名单写入留给后续批）。
      case req @ PUT -> Root / "executors" / "default" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val id = body.hcursor.downField("id").as[String].toOption.getOrElse("")
            if !nebflow.core.executor.ExecutorRegistry.defs.exists(_.id == id) then
              BadRequest(
                Json.obj(
                  "error" -> s"unknown executor id '$id' — valid: ${nebflow.core.executor.ExecutorRegistry.defs.map(_.id).mkString(", ")}".asJson
                )
              )
            else
              ConfigService.setExecutorSection(Map("default" -> id.asJson)).flatMap {
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                case Right(_) =>
                  wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                    Ok(Json.obj("updated" -> true.asJson, "default" -> id.asJson))
              }
          }
        }

      // P6 模型规则脚本（设计 §4）：GET 源码 + 三态模式 + 框图 JSON；PUT 保存期校验（带行号，不合格不落盘）；
      // PUT mode 写三态侧车（follow / slots / rules）。
      case req @ GET -> Root / "model-rules" =>
        withAuth(req) {
          IO.blocking {
            val root = PathUtil.dataRoot
            val f = nebflow.llm.rules.ModelRuleStore.scriptOf(root)
            val src = if os.exists(f) then os.read(f) else ""
            val loaded = nebflow.llm.rules.ModelRuleStore.load(root)
            val diagram = loaded.error match
              case None =>
                io.circe.parser
                  .parse(nebflow.llm.rules.ModelRuleDsl.diagramJson(loaded.script))
                  .toOption
                  .getOrElse(Json.Null)
              case Some(_) => Json.Null
            Json.obj(
              "source" -> src.asJson,
              "mode" -> nebflow.llm.rules.ModelRuleStore.mode(root).asJson,
              "error" -> loaded.error.asJson,
              "diagram" -> diagram
            )
          }.flatMap(j => Ok(j))
        }

      // Validate a candidate without changing the live script or its evaluation cache.
      case req @ POST -> Root / "model-rules" / "validate" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.downField("source").as[String] match
              case Left(_) => BadRequest(Json.obj("error" -> "source must be a string".asJson))
              case Right(src) =>
                ConfigService.getConfig.flatMap { cfgStr =>
                  IO.blocking(nebflow.llm.rules.ModelRuleDsl.check(src, modelRuleCatalog(cfgStr))).flatMap {
                    case Left(errs) =>
                      UnprocessableEntity(
                        Json.obj(
                          "errors" -> errs
                            .map(e => Json.obj("line" -> e.line.asJson, "message" -> e.message.asJson))
                            .asJson
                        )
                      )
                    case Right(script) =>
                      Ok(
                        Json.obj(
                          "valid" -> true.asJson,
                          "warnings" -> nebflow.llm.rules.ModelRuleDsl
                            .warnings(script)
                            .map(e => Json.obj("line" -> e.line.asJson, "message" -> e.message.asJson))
                            .asJson
                        )
                      )
                  }
                }
          }
        }

      case req @ POST -> Root / "model-rules" / "staging" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.get[String]("source") match
              case Left(_) => BadRequest(Json.obj("error" -> "source must be a string".asJson))
              case Right(source) =>
                IO.blocking(nebflow.llm.rules.ModelRuleStaging.create(PathUtil.dataRoot, source)).flatMap {
                  case Left(error) => BadRequest(Json.obj("error" -> error.asJson))
                  case Right(d) => Ok(modelRuleDraftJson(d))
                }
          }
        }

      // 运维：仅隔离验收实例可设置 STAND_RULES_TEST_MODE=1；生产不得设置。
      // 此驱动可改写 staging 并广播 ask 帧；验收结束关闭实例并清除该环境变量。
      // 缺省不注册，返回与不存在相同的 404；端点仍受 withAuth 保护。
      case req @ POST -> Root / "test-model-rules" / "staging" / id / "ask-write"
          if sys.env.get("STAND_RULES_TEST_MODE").contains("1") =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.get[String]("source") match
              case Left(_) => BadRequest(Json.obj("error" -> "source required".asJson))
              case Right(source) =>
                nebflow.llm.rules.ModelRuleStaging.get(id) match
                  case None => NotFound()
                  case Some(draft) =>
                    nebflow.core.ask.AskGatewayServices.instance match
                      case None => ServiceUnavailable()
                      case Some(svc) =>
                        val path = draft.path.toString
                        svc.registry.bind(path, draft.path.last).flatMap { binding =>
                          nebflow.core.ask.AskEditReviews
                            .applyChange(binding.id, binding, path, "ask_write", _ => Right(source))
                            .flatMap {
                              case Left(error) => BadRequest(Json.obj("error" -> error.asJson))
                              case Right(review) =>
                                val toolContext = nebflow.core.tools
                                  .ToolContext(projectRoot = PathUtil.dataRoot.toString, wsSend = Some(wsHub.broadcast))
                                nebflow.core.tools.AskEditTools
                                  .pushAppliedFrame(review, toolContext) *> Ok(Json.obj("written" -> true.asJson))
                            }
                        }
          }
        }

      case req @ GET -> Root / "model-rules" / "staging" / id =>
        withAuth(req) {
          IO.blocking(nebflow.llm.rules.ModelRuleStaging.get(id)).flatMap {
            case Some(draft) => Ok(modelRuleDraftJson(draft))
            case None => NotFound(Json.obj("error" -> "unknown draft".asJson))
          }
        }

      case req @ POST -> Root / "model-rules" / "staging" / id / "resolve" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val cursor = body.hcursor
            (cursor.get[String]("action"), cursor.get[Long]("revision")) match
              case (Right(action), Right(revision)) if action == "accept" || action == "reject" =>
                val hunk = cursor.get[Option[String]]("hunkId").getOrElse(None)
                ConfigService.getConfig.flatMap { cfgStr =>
                  IO.blocking {
                    val store = nebflow.llm.rules.ModelRuleStaging
                    if action == "accept" then
                      store.accept(PathUtil.dataRoot, id, revision, hunk, modelRuleCatalog(cfgStr))
                    else store.reject(id, revision, hunk).map(Right(_))
                  }.flatMap {
                    case Left(error) => Conflict(Json.obj("error" -> error.asJson))
                    case Right(Left(errs)) =>
                      UnprocessableEntity(
                        Json.obj(
                          "errors" -> errs
                            .map(e => Json.obj("line" -> e.line.asJson, "message" -> e.message.asJson))
                            .asJson
                        )
                      )
                    case Right(Right(draft)) =>
                      Ok(draft.map(modelRuleDraftJson).getOrElse(Json.obj("resolved" -> true.asJson)))
                  }
                }
              case _ => BadRequest(Json.obj("error" -> "action and revision required".asJson))
          }
        }

      case req @ PUT -> Root / "model-rules" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            (body.hcursor.downField("source").as[String], body.hcursor.downField("expectedSource").as[String]) match
              case (Right(src), Right(expected)) =>
                ConfigService.getConfig.flatMap { cfgStr =>
                  IO.blocking(
                    nebflow.llm.rules.ModelRuleStore
                      .saveIfUnchanged(PathUtil.dataRoot, expected, src, modelRuleCatalog(cfgStr))
                  ).flatMap {
                    case Left(error) => Conflict(Json.obj("error" -> error.asJson))
                    case Right(Left(errs)) =>
                      UnprocessableEntity(
                        Json.obj(
                          "errors" -> errs
                            .map(e => Json.obj("line" -> e.line.asJson, "message" -> e.message.asJson))
                            .asJson
                        )
                      )
                    case Right(Right(_)) => Ok(Json.obj("saved" -> true.asJson))
                  }
                }
              case _ => BadRequest(Json.obj("error" -> "source and expectedSource must be strings".asJson))
          }
        }

      case req @ PUT -> Root / "model-rules" / "mode" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val m = body.hcursor.downField("mode").as[String].getOrElse("")
            IO.blocking(nebflow.llm.rules.ModelRuleStore.setMode(PathUtil.dataRoot, m)).flatMap {
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              case Right(_) => Ok(Json.obj("mode" -> m.asJson))
            }
          }
        }

      // Single-provider explicit reveal. Audit the event without logging caller-controlled text.
      case req @ GET -> Root / "config" / "provider-keys" / id =>
        withAuth(req) {
          ConfigService
            .revealProviderApiKey(id)
            .flatMap {
              case Some(value) =>
                nebflow.shared.NebflowLogger
                  .forName("nebflow.gateway.config")
                  .info("Provider credential revealed")
                  .flatMap { _ =>
                    Ok(Json.obj("value" -> value.asJson)).map(
                      _.putHeaders(
                        Header.Raw(org.typelevel.ci.CIString("Cache-Control"), "no-store")
                      )
                    )
                  }
              case None => NotFound(Json.obj("error" -> "Provider credential not found".asJson))
            }
            .handleErrorWith(_ => BadRequest(Json.obj("error" -> "Provider credential unavailable".asJson)))
        }

      // GET /api/config/provider-keys —— 设置页 apikey 明文回读（作者令
      // 2026-10-27 10:33「设置里配置的 apikey 直接显示」：JeV 配置节 + LLM API
      // 配置节明文直显）。owner 鉴权与设置写同门槛（withAuth = GatewayAuth
      // Rails.ApiFull，与下方 PUT /config/jev 同一面），不新增无鉴权端点；
      // 载荷只含 llm.providers.<id>.apiKey 真值（ConfigService.revealProviderApiKeys
      // 单点投影）——通用读面 GET /api/config 的 keyaudit-quickfix ③ 打码维持
      // 不动（掩码 round-trip 语义照旧）。🔴 日志零 key 值：本臂不打任何日志，
      // 值的唯一出现位置是响应体。
      case req @ GET -> Root / "config" / "provider-keys" =>
        withAuth(req) {
          ConfigService.revealProviderApiKeys.flatMap(Ok(_)).handleErrorWith {
            case e: IllegalStateException if e.getMessage == "Credential reference is missing" =>
              BadRequest(Json.obj("error" -> "Credential reference is missing".asJson))
            case e: IllegalStateException if e.getMessage == "Credential reference is unreadable" =>
              BadRequest(Json.obj("error" -> "Credential reference is unreadable".asJson))
            case e => IO.raiseError(e)
          }
        }

      // GET /api/config/candidates —— 候选集与配置一致性自查面
      // （provider-config-vs-runtime-mismatch 批，2026-11-05 作者令
      // 「作者要能自查是不是漏了/多了」）。
      //
      // 与**请求路径同一个**取链函数（ProviderRegistry.getCandidatesForAgentUnfiltered）
      // 的有序投影，逐项标注 origin=chain|reserve；同时给出：
      //   · chainRefsDropped —— 链里写了但配置里没有（运行期被跳过）；
      //   · configProviders / disabledProviders —— 运行期实际持有的配置面；
      //   · drift —— 盘上 nebflow.json 与内存 configRef 的差集
      //     （inSync=false + onlyOnDisk 名单 = 「删了还在被调」/「加了还没生效」）。
      // 只读、零副作用；owner 鉴权与设置写同门槛（withAuth）。载荷零密钥。
      case req @ GET -> Root / "config" / "candidates" =>
        withAuth(req) {
          sharedResources.providerRegistry
            .candidateReport(nebflow.core.SchemePolicy.BotDefaultName, None)
            .flatMap(json => Ok(json))
        }

      // GET /api/config/provider-types —— 服务商面板的类型域 / 协议适配器枚举
      // 投影（provider-add-tabs 批 2026-11-06，作者令「添加服务商统一成标签
      // 切换类型 + 单一服务商面板」）。类型枚举的**唯一出生地**在后端
      // （ProviderDomains / LlmProtocol / ImageGenAdapters / DecisionProvider），
      // 前端只消费不拼写——这是本批退役前端两份硬编码适配器表后的取数面。
      // 载荷纯枚举（零配置值、零密钥），owner 鉴权与其它 config GET 同门槛。
      case req @ GET -> Root / "config" / "provider-types" =>
        withAuth(req) {
          ConfigService.providerTypes.flatMap(Ok(_))
        }

      // PUT /api/config/embedding —— Embedding 配置定向写（task-rag 批 #1227 /
      // §Batch 7 检索面设置区写通道；形态照 jev 路由：键白名单在
      // ConfigService.embeddingWritableKeys 单点，越界/空体 400；keyRef 是
      // secrets 名指针、值型凭据键不在册）。
      case req @ PUT -> Root / "config" / "embedding" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.asObject match
              case None => BadRequest(Json.obj("error" -> "expected a JSON object body".asJson))
              case Some(o) =>
                val values = o.toMap.collect {
                  case (k, v) if ConfigService.embeddingWritableKeys.contains(k) => k -> v
                }
                if values.isEmpty then
                  BadRequest(
                    Json.obj(
                      "error" -> s"no writable embedding keys given — writable: ${ConfigService.embeddingWritableKeys.mkString(", ")}".asJson
                    )
                  )
                else
                  ConfigService.setEmbeddingSection(values).flatMap {
                    case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                    case Right(_) =>
                      wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                        Ok(Json.obj("updated" -> true.asJson))
                  }
          }
        }

      // ── 生图（imagegen）设置面（settings-panel-jev-imagegen 批 2026-10-28）────
      // GET /api/config/imagegen —— 面板两形态的状态投影（ConfigService.
      // imagegenStatus 单点：compiledIn seal 常量 + 配置热读 + keyRef 在位性，
      // 永不回传 key 值）。owner 鉴权与 jev/embedding 读写同门槛（withAuth）。
      // 🔴 边界：这是**设置/状态面**——seal=OFF 的 release 构建照常在（面板的
      // 「未编入」提示位正需要它）；零痕迹锚（ImageGenRoutes / 工具注册段 /
      // 前端 imagegen.js DCE）不经过这里（ConfigService 处已申报）。
      case req @ GET -> Root / "config" / "imagegen" =>
        withAuth(req) {
          ConfigService.imagegenStatus.flatMap(Ok(_))
        }

      // PUT /api/config/imagegen —— 生图节定向写（**整节替换**：面板每次提交
      // 全量目标形态；校验单点 ConfigService.validateImagegenSection——白名单
      // 越界 / 不可解码 / 适配器缺席的 type 一律 400 不落盘）。key 值永不走本
      // 路由（secrets 面专属）。
      case req @ PUT -> Root / "config" / "imagegen" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            ConfigService.setImagegenSection(body).flatMap {
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              case Right(_) =>
                nebflow.core.tools.ToolRegistry.syncImageGenTool()
                wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                  Ok(Json.obj("updated" -> true.asJson))
            }
          }
        }

      // ── 联网工具（search）设置面（2026-12-07）─────────────────────────────────
      case req @ GET -> Root / "config" / "search" =>
        withAuth(req) {
          ConfigService.searchStatus(sharedResources.healthMonitor.getSearchHealth).flatMap(Ok(_))
        }

      case req @ GET -> Root / "config" / "search" / "keys" / name =>
        withAuth(req) {
          ConfigService.revealSearchApiKey(name).flatMap {
            case Some(value) => Ok(Json.obj("value" -> value.asJson))
            case None => NotFound(Json.obj("error" -> s"no apiKey configured for search provider '$name'".asJson))
          }
        }

      case req @ PUT -> Root / "config" / "search" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            ConfigService.setSearchSection(body).flatMap {
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              case Right(_) =>
                val active = ConfigService.isSearchConfiguredFromFile
                sharedResources.healthMonitor.syncSearchConfig(active, resetDown = true) *>
                  wsHub.broadcast(Json.obj("type" -> "configUpdated".asJson, "success" -> true.asJson)) *>
                  Ok(Json.obj("updated" -> true.asJson))
            }
          }
        }

      case req @ POST -> Root / "config" / "search" / "test" =>
        withAuth(req) {
          req.bodyText.compile.string.flatMap { rawBody =>
            val jsonOpt = if rawBody.trim.isEmpty then None else io.circe.parser.parse(rawBody).toOption
            val payloadType =
              jsonOpt.flatMap(_.hcursor.downField("type").as[String].toOption).map(_.trim).filter(_.nonEmpty)
            payloadType match
              case Some(tpe) =>
                val providerName =
                  jsonOpt.flatMap(_.hcursor.downField("provider").as[String].toOption).map(_.trim).filter(_.nonEmpty)
                val rawKey = jsonOpt
                  .flatMap(_.hcursor.downField("apiKey").as[String].toOption)
                  .map(_.trim)
                  .filter(k => k.nonEmpty && k != "***")
                val baseUrl =
                  jsonOpt.flatMap(_.hcursor.downField("baseUrl").as[String].toOption).map(_.trim).filter(_.nonEmpty)
                val plan =
                  jsonOpt.flatMap(_.hcursor.downField("plan").as[String].toOption).map(_.trim).filter(_.nonEmpty)
                val resolveKeyIO: IO[Option[String]] = rawKey match
                  case Some(k) => IO.pure(Some(k))
                  case None =>
                    providerName match
                      case Some(p) => ConfigService.revealSearchApiKey(p)
                      case None => IO.pure(None)
                resolveKeyIO.flatMap {
                  case None =>
                    Ok(Json.obj("ok" -> false.asJson, "error" -> "请先填写 API Key".asJson))
                  case Some(key) =>
                    nebflow.llm.SearchProviderResolver.standaloneConfigForEntry(tpe, key, baseUrl, plan = plan) match
                      case None =>
                        Ok(Json.obj("ok" -> false.asJson, "error" -> s"不支持的联网协议类型: $tpe".asJson))
                      case Some(sc) =>
                        IO.blocking(nebflow.llm.SearchProviderResolver.executeStandaloneSearch("stand test", sc))
                          .flatMap {
                            case Right(_) =>
                              Ok(
                                Json.obj(
                                  "ok" -> true.asJson,
                                  "provider" -> providerName.getOrElse(sc.provider).asJson,
                                  "message" -> s"${providerName.getOrElse(sc.provider)} 联网搜索连接正常".asJson
                                )
                              )
                            case Left(err) =>
                              Ok(
                                Json.obj(
                                  "ok" -> false.asJson,
                                  "provider" -> providerName.getOrElse(sc.provider).asJson,
                                  "error" -> err.asJson
                                )
                              )
                          }
                }
              case None =>
                IO.blocking {
                  val searchCfg = nebflow.llm.SearchProviderResolver.loadStandaloneSearchConfig()
                  val fetchCfg = nebflow.llm.SearchProviderResolver.loadStandaloneFetchConfig()
                  (searchCfg, fetchCfg)
                }.flatMap {
                  case (None, None) =>
                    Ok(
                      Json.obj(
                        "ok" -> true.asJson,
                        "mode" -> "builtin".asJson,
                        "message" -> "未启用外部联网提供方，当前使用系统自带联网工具（WebSearch / WebFetch）".asJson
                      )
                    )
                  case (Some(sc), _) =>
                    IO.blocking(nebflow.llm.SearchProviderResolver.executeStandaloneSearch("stand test", sc)).flatMap {
                      case Right(_) =>
                        sharedResources.healthMonitor.recordSearchSuccess() *>
                          Ok(
                            Json.obj(
                              "ok" -> true.asJson,
                              "provider" -> sc.provider.asJson,
                              "message" -> s"${sc.provider} 联网搜索连接正常".asJson
                            )
                          )
                      case Left(err) =>
                        sharedResources.healthMonitor.recordSearchFailure(err) *>
                          Ok(Json.obj("ok" -> false.asJson, "provider" -> sc.provider.asJson, "error" -> err.asJson))
                    }
                  case (None, Some(fc)) =>
                    IO.blocking(
                      nebflow.llm.SearchProviderResolver.executeStandaloneFetch("https://example.com", fc, 500)
                    ).flatMap {
                      case Right(_) =>
                        sharedResources.healthMonitor.recordSearchSuccess() *>
                          Ok(
                            Json.obj(
                              "ok" -> true.asJson,
                              "provider" -> fc.provider.asJson,
                              "message" -> s"${fc.provider} 网页抓取连接正常".asJson
                            )
                          )
                      case Left(err) =>
                        sharedResources.healthMonitor.recordSearchFailure(err) *>
                          Ok(Json.obj("ok" -> false.asJson, "provider" -> fc.provider.asJson, "error" -> err.asJson))
                    }
                }
          }
        }

      // GET /api/decision/health —— 分配决策通道探活（jev-plugins 批 #1226；设置页
      // Jev 区探活显示的读通道）。读 sharedResources.decisionHealth 单实例（写腿 =
      // 插件分配器两腿）。凭证无关：payload 只含 status/reason/since + 可选 legs
      // 分腿块（jev-panel-threefix 三改③，2026-10-09——有分腿记账才出现；reason
      // 为分类诊断词，永不携带任务文本或密钥）。
      case req @ GET -> Root / "decision" / "health" =>
        withAuth(req) {
          sharedResources.decisionHealth.toJson.flatMap(h => Ok(Json.obj("decision" -> h)))
        }

      // Update config
      case req @ PATCH -> Root / "config" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val cfgStr = body.hcursor.downField("config").as[String].getOrElse(body.noSpaces)
            // 冻结修复（2026-08-27）：runtime 热更键以内存 ref 为权威（镜像 WS
            // updateConfig 分支）——PATCH 快照陈旧时不得回滚这些键。
            (
              sharedResources.freezeScheduleRef.get,
              sharedResources.thinkingConfigRef.get,
              sharedResources.toolResultTtlRef.get,
              sharedResources.cacheGovernanceRef.get
            ).mapN { (wsCfg, thCfg, ttlCfg, cgCfg) =>
              Map[String, io.circe.Json](
                "workSchedule" -> wsCfg.asJson,
                "thinkingConfig" -> thCfg.asJson,
                "toolResultTtl" -> ttlCfg.asJson,
                "cacheGovernance" -> nebflow.llm.CacheGovernanceConfig.toJson(cgCfg)
              )
            }.flatMap { runtimeOverrides =>
              ConfigService.updateConfig(cfgStr, runtimeOverrides).flatMap {
                case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
                case Right(_) =>
                  sharedResources.providerRegistry
                    .reloadConfig(Some(sharedResources.sessionModelOverrides))
                    .attempt
                    .flatMap {
                      case Right(staleIds) =>
                        // #33: keep the persisted session meta in sync (see
                        // WebSocketRoutes updateConfig — same cleanup).
                        staleIds.traverse_(id => sessionStore.updateSessionModel(id, None)) *>
                          logger.info("Config hot-reloaded via REST")
                      case Left(e) => logger.warn(s"Config hot-reload failed: ${e.getMessage}")
                    } *> Ok(Json.obj("updated" -> true.asJson))
              }
            }
          }
        }

    }
  end routes

end ConfigRoutes
