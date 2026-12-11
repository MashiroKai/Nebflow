package nebflow.shared

import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}

case class SessionMeta(
  id: String,
  name: String,
  createdAt: Long,
  updatedAt: Long,
  hasUnread: Boolean,
  agentName: Option[String] = None,
  modelRef: Option[String] = None,
  bridges: Map[String, Json] = Map.empty,
  folderId: Option[String] = None,
  // ⚠ **非权威字段**（2026-09-13 permshield S1；2026-09-12 全局单一权威源批已降级）：
  // 本键（`sessions/_index.json` 的逐会话 `safetyMode`）**不被任何权威读取点消费**
  // ——有效档位 = 应用级全局持久档位（`SharedResources.effectiveSafetyMode` ⇒
  // `nebflow.json` 的 `safety.defaultMode`），已无会话覆盖面。
  // 存量字节一字不动（读时忽略），但**不得**把它接回权威读取点：
  // meta 取任何值都不改变有效档位（`SafetyModeGlobalOnlySpec` 承重钉住）。
  //
  // 启动默认 = 全部放行（2026-09-12 作者令）历史沿革：未显式传 mode 的构造点
  // （createDefaultSession / migrateFromLegacy / ensureAgentSession）曾把顶档写进
  // 新建会话。新模型下新建通路**不再写 meta**（SessionService / REST POST
  // /sessions 去 safetyMode 参数），此默认值只作为构造缺省保留；Decoder 侧的
  // 缺省（`absent ⇒ confirm-edits`）也**不再有权威意义**（历史会话的盘上值照旧）。
  safetyMode: String = "confirm-edits",
  gitBranch: Option[String] = None,
  flowName: Option[String] = None,
  /**
   * **会话级压缩阈值比例覆盖**（ctxthresh 批，2026-09-15 方案 A）：键
   * `compactThresholdRatio` 落 `<dataRoot>/sessions/_index.json`（与 `modelRef`
   * 同处，`:13`）。`None` = 无覆盖 ⇒ 判定/上报走现值函数
   * （[[nebflow.agent.CompactThresholdOverride]]，口径②）。
   *
   * 跨重启**保留**（作者卡答采纳设计 §9-O4(a)）：**不**照抄
   * `clearAllSessionModels()` 的启动清零——比例是纯标量、无「旧配置快照」陈旧
   * 风险；用户显式设定不应每次重启失效。老会话无该键 ⇒ Decoder 得 `None` ⇒
   * 走现值函数（零格式迁移，向后兼容）。
   *
   * 🔴 **位置刻意置末**（`flowName` 之后）：本 case class 存在**位置参数**构造点
   * （下方 Decoder 的 `SessionMeta(...)` 逐位置列表），插在中间会把旧实参错位
   * ⇒ 置末使既有位置调用逐字保持可编译。
   */
  compactThresholdRatio: Option[Double] = None,
  /**
   * **Task attribution** (taskbadge batch 2026-09-27: subagent panel task badge) --
   * the task id + task title carried by the session payload. **Wire-only**:
   * backfilled at read time only by the session-list **exit** overlay
   * ([[withTaskAttribution]], via SharedResources.overlaySessionList;
   * attribution = AgentRegistry's AgentRecord.taskId + TaskLedgerStore titles).
   * Must **never** enter the SessionStore.saveIndex persisted serialization
   * (on-disk bytes unchanged; attribution is engine-side dynamic state --
   * persisting it would freeze it stale).
   *
   * Empty state = `None` (kernel instances / system sessions / legacy sessions /
   * dispatcher slot already cleared) => the Encoder omits both keys => old
   * consumers unaffected; existing `_index.json` (no new keys) decodes with zero
   * migration (both keys default to None, same discipline as `flowName` /
   * `compactThresholdRatio`).
   * 🔴 **Deliberately positioned last** (after `compactThresholdRatio`): this
   * class has **positional-argument** construction sites (the Decoder's
   * positional `SessionMeta(...)` argument list); appending keeps every existing
   * positional call compiling verbatim.
   */
  taskId: Option[String] = None,
  taskTitle: Option[String] = None,
  /** Bot v2 P0: `"temp"` for chatbot-style temporary sessions, `"bot"` for resident bots, `None` for standard sessions. */
  sessionKind: Option[String] = None,
  /**
   * 会话保留钉住标记（host-migration S2 / 会话保留口径）：`Some(true)` 时该会话
   * 视为常驻（永不进入 7 天清理集且 `stand pack` 必带）；`None` / `Some(false)`
   * 时按常规前缀与索引判据处理。置末保持位置构造兼容。
   */
  pinned: Option[Boolean] = None,
  /** Bot unify Phase 1: optional Bot ID for `"bot"` sessions (fast O(1) resolution). */
  botId: Option[String] = None,
  /** Per-session thinking override (`None` = inherit global default). */
  thinking: Option[ThinkingConfig] = None,
  /** Whether the session is archived (server-authoritative persistence in `_index.json`). */
  archived: Option[Boolean] = None,
  /** Epoch ms when the session was archived (`None` when unarchived). */
  archivedAt: Option[Long] = None,
  /** Per-session safety mode override (`None` = inherit Bot default / global default). */
  safetyModeOverride: Option[String] = None
)

object SessionMeta:

  /**
   * 会话列表**出口**的权威 overlay（公共 helper 本体）；调用方经
   * `SharedResources.overlaySessionList` 取全局档位后落到这里，全仓只此一处
   * 构造这个 JSON。逐会话 `safetyMode` **显式写出**（三档值在 wire 上恒存在，
   * 不再依赖 Encoder「= confirm-edits 时省略键」的隐式契约），取值 = 有效档位
   * = **应用级全局值**（permshield S1：已无会话覆盖面，故无 per-session 入参）。
   *
   * ⚠ 线上出口专用，**禁**用于 `SessionStore.saveIndex` 的落盘序列化（盘上零改动）。
   */
  def withEffectiveSafetyModes(
    sessions: List[SessionMeta],
    global: String
  ): Json =
    withEffectiveSafetyModesFor(sessions, _ => global)

  def withEffectiveSafetyModesFor(
    sessions: List[SessionMeta],
    resolveFor: SessionMeta => String
  ): Json =
    import io.circe.syntax.*
    sessions
      .map(s => s.asJson.deepMerge(Json.obj("safetyMode" -> resolveFor(s).asJson)))
      .asJson

  /**
   * taskbadge batch 2026-09-27: **task-attribution enrichment** for the
   * session-list exit (wire-only, same face as [[withEffectiveSafetyModes]] --
   * 🔴 must not be used for the SessionStore.saveIndex persisted serialization).
   * **Pure function, zero class deps** (same standalone-testable discipline as
   * filterActiveAgents: attribution/titles are both resolved by the caller into
   * plain Maps; this function performs no IO).
   *
   * @param sessionsJson output of `withEffectiveSafetyModes` (session JSON array)
   * @param attribution  sessionId -> taskId (resolved by the caller via AgentRegistry)
   * @param titles       taskId -> title (resolved by the caller via the unified ledger)
   *
   * With attribution => per-session deepMerge of `taskId` (plus `taskTitle` when
   * a title exists); without => that session's JSON stays **byte-identical**
   * (both keys absent = the empty-state contract). Non-array input is returned
   * as-is.
   */
  def withTaskAttribution(
    sessionsJson: Json,
    attribution: Map[String, String],
    titles: Map[String, String]
  ): Json =
    sessionsJson.asArray.fold(sessionsJson) { arr =>
      Json.fromValues(arr.map { s =>
        val enriched = for
          sid <- s.hcursor.get[String]("id").toOption
          taskIdOpt <- attribution.get(sid)
        yield
          val withId = s.deepMerge(Json.obj("taskId" -> taskIdOpt.asJson))
          titles.get(taskIdOpt).fold(withId)(t => withId.deepMerge(Json.obj("taskTitle" -> t.asJson)))
        enriched.getOrElse(s)
      })
    }

  /** Wire-only preview enrichment for Bot / Temp sessions (`lastPreview` + `lastMessageAt`). */
  def withLastPreviews(
    sessionsJson: Json,
    previews: Map[String, (String, Long)]
  ): Json =
    if previews.isEmpty then sessionsJson
    else
      sessionsJson.asArray.fold(sessionsJson) { arr =>
        Json.fromValues(arr.map { s =>
          val enriched =
            for
              sid <- s.hcursor.get[String]("id").toOption
              (preview, ts) <- previews.get(sid)
            yield s.deepMerge(
              Json.obj(
                "lastPreview" -> preview.asJson,
                "lastMessageAt" -> ts.asJson
              )
            )
          enriched.getOrElse(s)
        })
      }

  given Encoder[SessionMeta] = Encoder.instance { m =>
    val base = Json.obj(
      "id" -> m.id.asJson,
      "name" -> m.name.asJson,
      "createdAt" -> m.createdAt.asJson,
      "updatedAt" -> m.updatedAt.asJson,
      "hasUnread" -> m.hasUnread.asJson
    )
    val withAgent = m.agentName.fold(base)(n => base.deepMerge(Json.obj("agentName" -> n.asJson)))
    val withModel = m.modelRef.fold(withAgent)(r => withAgent.deepMerge(Json.obj("modelRef" -> r.asJson)))
    val withFolder = m.folderId.fold(withModel)(f => withModel.deepMerge(Json.obj("folderId" -> f.asJson)))
    val withSafety =
      if m.safetyMode != "confirm-edits" then withFolder.deepMerge(Json.obj("safetyMode" -> m.safetyMode.asJson))
      else withFolder
    val withGit = m.gitBranch.fold(withSafety)(b => withSafety.deepMerge(Json.obj("gitBranch" -> b.asJson)))
    val withFlow = m.flowName.fold(withGit)(f => withGit.deepMerge(Json.obj("flowName" -> f.asJson)))
    val withRatio =
      m.compactThresholdRatio.fold(withFlow)(r => withFlow.deepMerge(Json.obj("compactThresholdRatio" -> r.asJson)))
    // taskbadge batch: the two task-attribution keys -- None => the key is
    // omitted entirely (old consumers unaffected).
    val withTaskId = m.taskId.fold(withRatio)(t => withRatio.deepMerge(Json.obj("taskId" -> t.asJson)))
    val withTaskTitle =
      m.taskTitle.fold(withTaskId)(s => withTaskId.deepMerge(Json.obj("taskTitle" -> s.asJson)))
    val withSessionKind =
      m.sessionKind.fold(withTaskTitle)(k => withTaskTitle.deepMerge(Json.obj("sessionKind" -> k.asJson)))
    val withPinned =
      m.pinned.fold(withSessionKind)(p => withSessionKind.deepMerge(Json.obj("pinned" -> p.asJson)))
    val withBotId =
      m.botId.fold(withPinned)(b => withPinned.deepMerge(Json.obj("botId" -> b.asJson)))
    val withThinking =
      m.thinking.fold(withBotId)(tc => withBotId.deepMerge(Json.obj("thinking" -> tc.asJson)))
    val withArchived =
      if m.archived.contains(true) then
        val a = withThinking.deepMerge(Json.obj("archived" -> true.asJson))
        m.archivedAt.fold(a)(ts => a.deepMerge(Json.obj("archivedAt" -> ts.asJson)))
      else withThinking
    val withSafetyOverride =
      m.safetyModeOverride.fold(withArchived)(s => withArchived.deepMerge(Json.obj("safetyModeOverride" -> s.asJson)))
    if m.bridges.nonEmpty then withSafetyOverride.deepMerge(Json.obj("bridges" -> m.bridges.asJson))
    else withSafetyOverride
  }

  given Decoder[SessionMeta] = Decoder.instance { c =>
    for
      id <- c.downField("id").as[String]
      name <- c.downField("name").as[String]
      createdAt <- c
        .downField("createdAt")
        .as[Option[Long]]
        .map(
          _.orElse(
            c.downField("updatedAt").as[Option[Long]].toOption.flatten
          ).getOrElse(0L)
        )
      updatedAt <- c.downField("updatedAt").as[Long]
      hasUnread <- c.downField("hasUnread").as[Option[Boolean]].map(_.getOrElse(false))
      agentName <- c.downField("agentName").as[Option[String]]
      modelRef <- c.downField("modelRef").as[Option[String]]
      folderId <- c.downField("folderId").as[Option[String]]
      bridges <- c.downField("bridges").as[Option[Map[String, Json]]].map(_.getOrElse(Map.empty))
      // Migrate: bypass=true → safetyMode=auto-all, bypass=false → confirm-edits
      legacyBypass <- c.downField("bypass").as[Option[Boolean]]
      safetyMode <- c.downField("safetyMode").as[Option[String]]
      gitBranch <- c.downField("gitBranch").as[Option[String]]
      flowName <- c.downField("flowName").as[Option[String]]
      // ctxthresh 批：老会话无该键 ⇒ None ⇒ 走现值函数（零格式迁移）。
      compactThresholdRatio <- c.downField("compactThresholdRatio").as[Option[Double]]
      // taskbadge batch: the two task-attribution keys, default None (existing
      // on-disk bytes decode with zero migration; wire-only -- the persisted
      // serialization never carries them).
      taskId <- c.downField("taskId").as[Option[String]]
      taskTitle <- c.downField("taskTitle").as[Option[String]]
      sessionKind <- c.downField("sessionKind").as[Option[String]]
      pinned <- c.downField("pinned").as[Option[Boolean]]
      botId <- c.downField("botId").as[Option[String]]
      thinking <- c.downField("thinking").as[Option[ThinkingConfig]]
      archived <- c.downField("archived").as[Option[Boolean]]
      archivedAt <- c.downField("archivedAt").as[Option[Long]]
      safetyModeOverride <- c.downField("safetyModeOverride").as[Option[String]]
    yield
      val mode = safetyMode.getOrElse(if legacyBypass.getOrElse(false) then "auto-all" else "confirm-edits")
      SessionMeta(
        id,
        name,
        createdAt,
        updatedAt,
        hasUnread,
        agentName,
        modelRef,
        bridges,
        folderId,
        mode,
        gitBranch,
        flowName,
        compactThresholdRatio,
        taskId,
        taskTitle,
        sessionKind,
        pinned,
        botId,
        thinking,
        archived.filter(identity),
        if archived.contains(true) then archivedAt else None,
        safetyModeOverride.map(_.trim).filter(_.nonEmpty)
      )
  }

end SessionMeta
