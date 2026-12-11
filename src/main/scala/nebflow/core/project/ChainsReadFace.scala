package nebflow.core.project

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.delegate.{ChainStore, DelegateRegistry}
import nebflow.shared.PathUtil

/**
 * ChainsReadFace —— **per-task 只读读面**（N1 刀3 · 设计 v3 §3 A8 / §9；#1228 stub
 * §四.3「per-task 读面」的唯一硬依赖落位）。两条 REST 臂（挂载见 PresenceRoutes
 * `/api/chains*`，本件只做投影、零 HTTP 语义）：
 *
 *   - [[rowsJson]]（`GET /api/chains`）：任务行投影 = [[DelegateRegistry]] 持久记录
 *     全量 × agentRegistry **活性提示**（stub §四.4「live.status 提示位 = agentRegistry
 *     快照投影，A8 同面携带」）× 最新 `terminal-verdict` 判词行（v3 §9 逐字：
 *     「ready-to-merge 由 terminal-verdict 判词行供给——#1224 既有，不新增映射权威」；
 *     其余状态仍由前端既有适配层 rowFromRegistry 的 reportStatus/live 推导，本面不
 *     抢权威）。行 JSON = Record 原样编码 + 可选 `live` / `verdict` 附加键——**接口
 *     形状（read port / setSource）零改动**，字段差异由前端适配层吸收（v3 §9）。
 *   - [[chainJson]]（`GET /api/chains/:key`）：键 = ChainStore.keyFor 口径（台账号
 *     优先，delegateId 回落）。响应 = `record`（[[ChainStore]] 三行族原样 JSON——前端
 *     既有 chainFromStoreRecord 适配层的直接输入）+ `chain`（delegate 作用域
 *     **FlowMap 衍生投影**：已挂载宿主现读；未挂载 = 盘面探针式 open 只读——崩溃恢复
 * 「探针式 open 幂等收敛」同款；作用域目录不存在（外部执行器/从未建图）= null，
 *     视图降级为三行族投影）。节点态映射 = v3 §9 逐字表（[[rowStatusOf]] 单点）：
 *     pending/wiring→pending、running/interrupted→running、completed/blocked/failed/
 *     cancelled 直映；ChainView 形（taskId/delegateId/nodes/worktree/verdict/
 *     frames）不变。
 *
 * == 纪律 ==
 *  - **只读**：本件零写盘（探针 open 的目录已存在性先行检查，防无目录副作用建目录；
 *    openScope 对已存在目录的 ledger 载入幂等——ProjectCrashRecovery 探针先例）。
 *  - **零第二权威**：节点投影 = 已挂载腿只取活动区快照（归档成员的终态故事由三行族
 *    verdict/spawn 投影承载）；未挂载探针腿读活动区 ∪ 归档区（R3 flowmap 退役批：
 *    宽限窗只读补拉窗，见 [[scopeProjection]] 注）。不合成 chain-registered/
 *    chain-node-state 帧行（候定集透传纪律不破——前端禁造第二权威，后端同守）。
 *  - **fail-soft**：单行/单键坏形只降级该行（WARN），绝不让整面 500。
 */

object ChainsReadFace:

  /** Discover durable descendants without requiring their parent to be active. */
  def scopedTaskRows(
    rootSessionId: String,
    tasks: List[nebflow.shared.SubAgentTask],
    registry: Map[String, nebflow.actor.AgentRecord]
  ): List[nebflow.shared.SubAgentTask] =
    val byId = tasks.map(t => t.taskId -> t).toMap
    def belongs(id: String, visited: Set[String]): Boolean =
      if id == rootSessionId then true
      else if id.isEmpty || visited.contains(id) then false
      else
        val next = visited + id
        byId.get(id) match
          case Some(t) =>
            t.rootSessionId.filter(_.nonEmpty) match
              case Some(root) => root == rootSessionId
              case None => belongs(t.parentSessionId, next)
          case None =>
            registry.get(id).exists(r => r.rootSessionId == rootSessionId || belongs(r.parentSessionId, next))
    tasks
      .filter(t => t.taskId != rootSessionId && belongs(t.taskId, Set.empty))
      .sortBy(t => (t.spawnedAt, t.taskId))

  end scopedTaskRows

  /**
   * Discovery metadata only: transcripts stay behind the existing history face.
   *
   * `stale`（面板残行清理批 2026-12-05）：**已失效（重启前会话）**位——判据单点
   * [[nebflow.core.delegate.DelegateStaleness]]，由调用方持 agentRegistry 快照给结论
   * （本面零推导）；缺省 `false` = 键缺席（旧行/旧引擎，前端零行为变化）。
   */
  def taskVisibilityJson(task: nebflow.shared.SubAgentTask, stale: Boolean = false): Json =
    task.asJson.mapObject(_.filter { case (key, _) =>
      Set(
        "taskId",
        "parentSessionId",
        "rootSessionId",
        "agentName",
        "description",
        "source",
        "status",
        "spawnedAt",
        "completedAt",
        "retryCount",
        "runId",
        "committedRevision",
        "executor",
        "executionStatus",
        "activityAt",
        "activityKind",
        "activityLabel",
        "resultRef",
        "terminalReason",
        "suspectedLostTerminal",
        "incomplete",
        "chainLoss"
      ).contains(key)
    }).mapObject(obj =>
      val filtered = obj.filter { case (k, v) => k != "chainLoss" || !v.isNull }
      if stale then filtered.add("stale", Json.True) else filtered
    )

  /**
   * 任务行投影（rows 臂）。`registry` = agentRegistry 快照（活性提示单源）。
   * `taskStatuses`（#566 修复批 · 行终态权威）：delegateId → 引擎任务行终态
   * （SubAgentTaskStore 值域：running/completed/failed/cancelled/restarting/
   * ready-to-merge）——delegate 终态后 reportStatus/live 双缺席时前端回落 running
   * 渲染的陈旧行根因修补（行必须在 UI 反映终态）；由调用方批量供给
   * （findAllTasks 单遍扫），缺席 = 旧投影（字段缺键，前端回落既有推导）。
   * `archived`（delegate-ui 批 2026-10-08 · G6 历史窗）：`false`（缺省）= 在册窗
   * （`archivedAt` 缺席的记录）；`true` = 历史窗（`?archived=1`，只出已归档）——
   * 两窗互补零重叠，归档旗零删除（记录本体原样）。
   *
   * 🔴 现役窗**世界座位闸**（面板退役台账泄漏微批 2026-10-18，#506）：在册窗只投影
   * 座位（[[seatOf]]）落在本实例世界（[[activeWorldSeats]]：dataRoot 子树 ∪ 各未归档/
   * 未卸载项目定义的 workspace 子树）的记录——registry 是实例级共享地址簿，隔离实例
   * （coldstart 腿，座位 `/tmp/nebflow-coldstart/general`）的遗留记录也会落进来；它们
   * 的 taskNo/title 是**退役台账**派发时刻的快照（同号不同物实证：#33-#86 vs 现役 v2
   * 台账），reportStatus 缺席 ⇒ 前端按 running 渲染 ⇒「阻塞/进行中」旧任务混进现役
   * 面板。历史窗（archived=true）**零过滤**——归档抽屉是记录的全量查看窗，零删除
   * 纪律不破。世界解析失败 = fail-open（不过滤，宁见旧勿丢现役——显示面不因读盘抖动
   * 清空）。
   *
   * `taskRows`（任务列表行重启对账批 2026-10-22）：SubAgentTask 全量行（调用方
   * findAllTasks 单遍扫的**原文行**——rowsJson 内部做接续引用推导 [[continuationLinks]]
   * 的文本源）。缺席 = 无接续推导（旧行投影，缺键容忍）。
   */
  def rowsJson(
    registry: Map[String, nebflow.actor.AgentRecord],
    archived: Boolean = false,
    taskStatuses: Map[String, String] = Map.empty,
    taskRows: List[nebflow.shared.SubAgentTask] = Nil,
    adoptedIds: Set[String] = Set.empty
  ): IO[Json] =
    IO.blocking(DelegateRegistry.list()).flatMap { records =>
      val continuations = continuationLinks(records, taskRows)
      // 阶段②（delegate-lifecycle-reform）：两窗划分改由**状态派生可见性**供给
      // （[[nebflow.core.delegate.DelegateVisibility.Reading.historyWindow]] = 收口 ∧
      // （非破坏性确认/忽略旗 ∨ 存量归档旗））——存储式归档写点已退役，读面不再看旗本身。
      val readings: Map[String, nebflow.core.delegate.DelegateVisibility.Reading] =
        records.map(r => r.id -> nebflow.core.delegate.DelegateVisibility.readOf(r.id)).toMap
      // 面板残行清理批（2026-12-05）：**已失效（重启前会话）**判定——现读、零写盘，
      // 判据单点 [[nebflow.core.delegate.DelegateStaleness]]。活性取本实例在册快照
      // （与 [[rowJson]] 的 live 读数同一单点：`adopted` ∧ Processing/WaitingForUser）；
      // 自身任务行状态只对「不在跑」的记录读一次盘（在跑的行用不着——它必然不失效）。
      val liveRunningOf: String => Boolean = id =>
        nebflow.core.delegate.DelegateLiveness.verdictOf(registry.get(id), adoptedIds.contains(id)).running
      val staleIds: Set[String] = records
        .filterNot(rec => liveRunningOf(rec.id))
        .filter(rec => nebflow.core.delegate.DelegateStaleness.ofRecord(rec, liveRunning = false))
        .map(_.id)
        .toSet
      // 已失效 ∧ 用户已表态（disposition 在场）⇒ 退出现役窗（与 historyWindow 同一
      // 派生纪律的**已失效延伸**：一条没有任何终态的尸体行永远等不到「收口」，若仍
      // 要求收口才可退窗，它的清理按钮就永远是摆设——作者报障的正脸）。
      val dismissedStale = records.filter(r => staleIds.contains(r.id) && r.disposition.isDefined).map(_.id).toSet
      val scoped = records.filter(rec =>
        !nebflow.core.delegate.LegacySettledManifest.contains(rec.id) &&
          (readings.get(rec.id).exists(_.historyWindow) || dismissedStale.contains(rec.id)) == archived
      )
      val windowed: IO[List[DelegateRegistry.Record]] =
        if archived then IO.pure(scoped) // 历史窗：全量（零删除展示纪律）
        else activeWorldSeatFilter(scoped)
      val chainLosses: Map[String, nebflow.shared.ChainLossSummary] =
        taskRows.flatMap(t => t.chainLoss.map(t.taskId -> _)).toMap
      windowed
        .flatMap(_.traverse { rec =>
          rowJson(
            registry,
            taskStatuses,
            continuations,
            readings,
            adoptedIds,
            stale = staleIds.contains(rec.id),
            chainLoss = chainLosses.get(rec.id)
          )(rec)
        })
        .map(rows => Json.obj("rows" -> rows.asJson))
    }

  /**
   * 接续引用推导（任务列表行重启对账批 2026-10-22 · 纯函数单点）：重启打断记录
   * （`restartInterruptedAt` 在旗 ∧ 在册未归档）← **后被派发的新 delegate 引用**
   * （候选记录的 title ∪ 台账任务原文含被打断记录的 id）⇒ oldId → 接续者 id。
   * 同一被打断记录多个引用者 = 最新者胜（(createdAt, id) 序，确定性收尾）；候选
   * 时间闸 = 晚于被打断记录的 createdAt（引用必然后于原派发）。这是**读面推导**
   * 零新存储：接续关系在盘面上只有「新 brief 引用旧 id」这一事实形态（断点续作
   * 的既有派发纪律），读面把它结构化供前端折叠显示——不改写任何记录。
   */
  private[project] def continuationLinks(
    records: List[DelegateRegistry.Record],
    taskRows: List[nebflow.shared.SubAgentTask]
  ): Map[String, String] =
    val taskText: Map[String, String] = taskRows
      .groupBy(_.taskId)
      .view
      .mapValues(_.map(t => s"${t.description}\n${t.prompt}").mkString("\n"))
      .toMap
    val interrupted =
      records.filter(r => r.restartInterruptedAt.isDefined && !nebflow.core.delegate.DelegateVisibility.settledOf(r))
    interrupted.flatMap { r =>
      val needle = r.id
      val candidates = records.filter { c =>
        c.id != r.id && c.createdAt >= r.createdAt && {
          val hay = s"${c.title}\n${taskText.getOrElse(c.id, "")}"
          hay.contains(needle)
        }
      }
      candidates
        .sortBy(c => (c.createdAt, c.id))
        .lastOption
        .map(c => r.id -> c.id)
    }.toMap

  end continuationLinks

  /** 记录的「座位」：项目 workspace 优先，回落派发 cwd（scopeProjection 同款取序）。 */
  private[project] def seatOf(rec: DelegateRegistry.Record): String =
    rec.projectWorkspace.getOrElse(rec.cwd)

  /** 现役窗世界闸（fail-open：世界解析失败 = 不过滤）。 */
  private def activeWorldSeatFilter(records: List[DelegateRegistry.Record]): IO[List[DelegateRegistry.Record]] =
    activeWorldSeats.map {
      case None => records
      case Some(world) => records.filter(rec => inActiveWorld(world, seatOf(rec)))
    }

  /**
   * 本实例「现役世界」座位集：dataRoot 本身（缺省 general 座位与其余引擎侧工作区）∪
   * 各未归档/未卸载项目定义的 workspace（挂载单源 = [[ProjectStore.list]]，与面板项目
   * 列表/启动挂载同源）。读盘失败 = `None`（调用方 fail-open）。
   */
  private def activeWorldSeats: IO[Option[Set[String]]] =
    ProjectStore.list().attempt.map {
      case Right(defs) => Some((PathUtil.dataRoot.toString +: defs.map(_.workspace)).toSet)
      case Left(e) =>
        nebflow.shared.NebflowLogger
          .forName("nebflow.core.project.chains-read-face")
          .warnSync(s"chains rows: active-world resolution failed — showing unscoped rows: ${e.getMessage}")
        None
    }

  /**
   * 座位 ∈ 世界：canonical 化后的相等/子树判定（symlink 稳——`Nebflow → Stand` 改名
   * 后旧记录 cwd 仍走旧名实证）。canonical 化 = [[canonicalPath]]（确定性解析：现存
   * 最深祖先 `toRealPath`（symlink 全解）+ 不存在尾巴词面回接——JDK `getCanonicalPath`
   * 对「新建 symlink + 不存在尾巴」的解析有未定义态，弃用）。空座位恒 false（保守
   * 剔除，cwd 陷阱不进判定）。
   */
  private[project] def inActiveWorld(world: Set[String], seat: String): Boolean =
    if seat.trim.isEmpty then false
    else
      val seatCanon = canonicalPath(seat)
      world.exists { root =>
        root.trim.nonEmpty && {
          val rootCanon = canonicalPath(root)
          seatCanon == rootCanon || seatCanon.startsWith(rootCanon + java.io.File.separator)
        }
      }

  /** 确定性 canonical：现存最深祖先 `toRealPath`（symlink 全解）+ 不存在尾巴词面回接。 */
  private def canonicalPath(path: String): String =
    try
      val p = java.nio.file.Paths.get(path)
      var anchor = p
      while !java.nio.file.Files.exists(anchor) && anchor.getParent != null do anchor = anchor.getParent
      if !java.nio.file.Files.exists(anchor) then p.toString
      else
        val realAnchor = anchor.toRealPath()
        val tail = anchor.relativize(p)
        if tail.toString.isEmpty then realAnchor.toString else realAnchor.resolve(tail).toString
    catch case _: Throwable => path

  /**
   * 单行投影：Record 原样 + live 提示 + 最新 terminal-verdict 判词（行状态判词供给源）
   * + G1 mode（Record 字段随 asJson 原样透出，None = null ⇒ 前端过渡启发兜底）+
   * #566 `taskStatus`（引擎任务行终态——行状态权威，前端终态判定的
   * 直接读数；缺席 = 旧投影）+ 对账批 `continuedBy`（重启打断行**已被接续**的接续者
   * id——[[continuationLinks]] 推导命中才落键，未被打断/未被接续 = 键缺席）。
   */
  private def rowJson(
    registry: Map[String, nebflow.actor.AgentRecord],
    taskStatuses: Map[String, String],
    continuations: Map[String, String] = Map.empty,
    readings: Map[String, nebflow.core.delegate.DelegateVisibility.Reading] = Map.empty,
    adoptedIds: Set[String] = Set.empty,
    stale: Boolean = false,
    chainLoss: Option[nebflow.shared.ChainLossSummary] = None
  )(rec: DelegateRegistry.Record): IO[Json] =
    IO.blocking {
      val key = ChainStore.keyFor(rec.taskId, rec.id)
      // 「真活」判定的唯一派生单点（legacy-delegate-settle 批）：持久记录 × 本实例在册
      // 快照 → running | interrupted。零逐行 resolve；旧投影的「键缺席 ⇒ 前端兜底 running」
      // 是本批要收口的陈旧面板根因——读面现在**总是**给显式读数。
      val live =
        nebflow.core.delegate.DelegateLiveness.verdictOf(registry.get(rec.id), adoptedIds.contains(rec.id)).json
      val verdict = latestVerdict(key)
      rec.asJson.asObject match
        case Some(obj) =>
          val withLive = obj.add("live", live)
          val withVerdict = verdict.fold(withLive)(v => withLive.add("verdict", v))
          val withTask = taskStatuses.get(rec.id).fold(withVerdict) { s =>
            withVerdict.add("taskStatus", s.asJson)
          }
          val withCont = continuations.get(rec.id).fold(withTask) { succ =>
            withTask.add("continuedBy", succ.asJson)
          }
          // 阶段②：状态派生可见性读数随行透出（面板/审计单点；缺读数 = 键缺席，
          // 旧前端诚实降级——不造第二权威）。
          val withVisibility = readings.get(rec.id).fold(withCont) { rd =>
            withCont
              .add("visibility", rd.windowWord.asJson)
              .add("settled", rd.settled.asJson)
          }
          // 面板残行清理批（2026-12-05）：已失效位随行透出（键缺席 = 不失效——条件键
          // 缺省纪律，前端按缺席走既有呈现，零行为变化）。
          val withStale = if stale then withVisibility.add("stale", Json.True) else withVisibility
          val withChainLoss = chainLoss.fold(withStale)(cl => withStale.add("chainLoss", cl.asJson))
          Json.fromJsonObject(withChainLoss)
        case None => rec.asJson
      end match
    }.handleErrorWith(e =>
      nebflow.shared.NebflowLogger
        .forName("nebflow.core.project.chains-read-face")
        .warn(s"chains rows: row projection failed for '${rec.id}': ${e.getMessage}")
        .as(rec.asJson)
    )

  /** 某键的最新 `terminal-verdict` 行投影（{verdict,reason,source,at}；无行 = None）。 */
  private def latestVerdict(key: String): Option[Json] =
    ChainStore.readSync(key).flatMap { rec =>
      rec.entries
        .filter(_.kind == VerdictRowKind)
        .sortBy(_.at)
        .lastOption
        .map(e =>
          Json.obj(
            "verdict" -> payloadString(e, "verdict").asJson,
            "reason" -> payloadString(e, "reason").asJson,
            "source" -> payloadString(e, "source").asJson,
            "at" -> e.at.asJson
          )
        )
    }

  private val VerdictRowKind = "terminal-verdict"

  private def payloadString(e: ChainStore.Entry, field: String): String =
    e.payload.hcursor.get[String](field).getOrElse("")

  /**
   * delegates 列表投影（delegate 视图重设计实施批 2026-10-21 · 引擎 UI 最小集）：
   * [[rowsJson]] 全量投影的加宽臂——行集完全同源，只多两个面：
   *   - `project` 过滤参数（`?project=`，G4 最小臂）：精确匹配 Record.project（挂载
   *     项目名）；`None` = 不过滤（全量）。
   *   - 行内 `topology` 子过程拓扑载荷（G5 批量面最小集）：编排模式为
   *     subagent-star / agentflow 的行附 `{mode, children[], steps[]}`——
   *     `children` = [[nebflow.shared.SubAgentTask]] 星扇全集（`childrenOf` 由路由侧
   *     注入 SubAgentTaskStore.findByParent——store 实例在 SharedResources，本面不持，
   *     零第二读取路径；失败 = 空集 fail-soft）；`steps` = agentflow 行的作用域
   *     FlowMap 活动区节点紧凑形 `{id,label,status,deps}`（状态映射复用 [[rowStatusOf]]
   *     同一单点；作用域图缺席 = 空集）。single / 旧盘（mode 缺失）行**零 topology
   *     键**（条件键缺省纪律）。
   */
  def delegatesJson(
    registry: Map[String, nebflow.actor.AgentRecord],
    archived: Boolean = false,
    taskStatuses: Map[String, String] = Map.empty,
    project: Option[String] = None,
    childrenOf: String => IO[List[nebflow.shared.SubAgentTask]] = _ => IO.pure(Nil),
    taskRows: List[nebflow.shared.SubAgentTask] = Nil,
    adoptedIds: Set[String] = Set.empty
  ): IO[Json] =
    rowsJson(registry, archived, taskStatuses, taskRows, adoptedIds).flatMap { body =>
      val rows = body.hcursor.downField("rows").as[List[Json]].getOrElse(Nil)
      val scoped = project.fold(rows)(p => rows.filter(rowProjectOf(_).contains(p)))
      scoped.traverse(withTopology(_, childrenOf, registry, adoptedIds)).map(rs => Json.obj("rows" -> rs.asJson))
    }

  /** 行的挂载项目名（Record.project 透传键；缺席 = ""——缺省座位行）。 */
  private def rowProjectOf(row: Json): String =
    row.hcursor.get[String]("project").getOrElse("")

  /**
   * 行 + 子过程拓扑（delegates 臂专属）：编排模式非 single / 旧盘才附 `topology` 键
   * （🔴 缺键纪律：不加空壳键）。children/steps 双腿各自 fail-soft（单腿失败 = 该腿
   * 空集，行本体零损）。
   */
  private def withTopology(
    row: Json,
    childrenOf: String => IO[List[nebflow.shared.SubAgentTask]],
    registry: Map[String, nebflow.actor.AgentRecord],
    adoptedIds: Set[String]
  ): IO[Json] =
    val id = row.hcursor.get[String]("id").getOrElse("")
    val mode = row.hcursor.get[String]("orchestrationMode").getOrElse("")
    if id.isEmpty || (mode != DelegateRegistry.ModeSubagentStar && mode != DelegateRegistry.ModeAgentflow) then
      IO.pure(row)
    else
      val childrenIO = childrenOf(id)
        .map(children => Json.obj("children" -> children.map(topologyChildJson).asJson))
        .handleErrorWith(e =>
          nebflow.shared.NebflowLogger
            .forName("nebflow.core.project.chains-read-face")
            .warn(s"delegates topology: children read failed for '$id': ${e.getMessage}")
            .as(Json.obj("children" -> List.empty[Json].asJson))
        )
      val stepsIO: IO[Json] =
        if mode != DelegateRegistry.ModeAgentflow then IO.pure(Json.obj("steps" -> List.empty[Json].asJson))
        else
          IO.blocking(DelegateRegistry.find(id)).flatMap {
            case None => IO.pure(Json.obj("steps" -> List.empty[Json].asJson))
            case Some(rec) =>
              scopeProjection(rec, registry, adoptedIds)
                .map { chain =>
                  val nodes =
                    chain.flatMap(_.hcursor.downField("nodes").as[List[Json]].toOption).getOrElse(Nil)
                  val steps = nodes.flatMap { n =>
                    for
                      nid <- n.hcursor.get[String]("id").toOption
                      label <- n.hcursor.get[String]("label").toOption
                      status <- n.hcursor.get[String]("status").toOption
                      deps <- n.hcursor.downField("deps").as[List[String]].toOption
                    yield Json.obj(
                      "id" -> nid.asJson,
                      "label" -> label.asJson,
                      "status" -> status.asJson,
                      "deps" -> deps.asJson
                    )
                  }
                  Json.obj("steps" -> steps.asJson)
                }
                .handleErrorWith(e =>
                  nebflow.shared.NebflowLogger
                    .forName("nebflow.core.project.chains-read-face")
                    .warn(s"delegates topology: steps read failed for '$id': ${e.getMessage}")
                    .as(Json.obj("steps" -> List.empty[Json].asJson))
                )
          }
      (childrenIO, stepsIO).mapN { (ch, st) =>
        row.mapObject(_.add("topology", Json.obj("mode" -> mode.asJson).deepMerge(ch).deepMerge(st)))
      }
    end if
  end withTopology

  /** 星扇子条目紧凑投影（SubAgentTask → {taskId,agentName,description,status,spawnedAt,completedAt}）。 */
  private def topologyChildJson(t: nebflow.shared.SubAgentTask): Json =
    Json.obj(
      "taskId" -> t.taskId.asJson,
      "agentName" -> t.agentName.asJson,
      "description" -> t.description.asJson,
      "status" -> t.status.asJson,
      "spawnedAt" -> t.spawnedAt.asJson,
      "completedAt" -> t.completedAt.asJson
    )

  /**
   * 批量链摘要面（`GET /api/chain-digests`·重启重连风暴修复批 2026-11-21）：**一次
   * 请求**给出全部链键的内容摘要，取代「逐键 `GET /api/chains/:key`」的 N+1 重放。
   *
   * 语义：`digests` = 键 → 摘要（[[ChainStore.digestsSync]] sha256 前 16 位——只作
   * **变更检测器**，不是读面权威，前端据此决定「哪几个键要取详情」）；`fingerprint`
   * = 全部 (key,digest) 的排序摘要。请求带 `since=<上次 fingerprint>` 且未变 ⇒
   * 只回 `{v,fingerprint,unchanged:true}`（零 digests 体——重连稳态的零增量路径）。
   *
   * 纪律：**零解析**（只读字节算 hash，坏/超大文件跳过，见 [[ChainStore.digestsSync]]）、
   * 零写盘、零新权威——摘要变了只意味着「取一次详情」，绝不据摘要删改任何视图。
   */
  def chainDigestsJson(since: Option[String] = None): IO[Json] =
    IO.blocking {
      val entries = ChainStore.digestsSync().map((k, d) => k -> d.take(16))
      val fingerprint = ChainStore
        .sha256Hex(entries.map((k, d) => s"$k:$d").mkString("\n").getBytes("UTF-8"))
        .take(16)
      if since.contains(fingerprint) then
        Json.obj("v" -> DigestFaceVersion.asJson, "fingerprint" -> fingerprint.asJson, "unchanged" -> true.asJson)
      else
        Json.obj(
          "v" -> DigestFaceVersion.asJson,
          "fingerprint" -> fingerprint.asJson,
          "count" -> entries.size.asJson,
          "digests" -> Json.fromFields(entries.map((k, d) => k -> d.asJson))
        )
    }

  /** 摘要面载荷版本（前端按此判形状；旧引擎无此路由 = 404 ⇒ 前端回落到逐键腿）。 */
  val DigestFaceVersion: Int = 1

  /**
   * per-task 链视图投影（chains/:key 臂）。`None` = 查无 delegate 记录（HTTP 404 面）；
   * `Some` 的 `chain` 字段可为 null（作用域图不存在 = 三行族降级投影）。
   */
  def chainJson(
    key: String,
    registry: Map[String, nebflow.actor.AgentRecord],
    adoptedIds: Set[String] = Set.empty
  ): IO[Option[Json]] =
    if !ChainStore.validKey(key) then IO.pure(None)
    else
      IO.blocking(findRecord(key)).flatMap {
        case None => IO.pure(None)
        case Some(rec) =>
          val storeRecord = IO.blocking(ChainStore.readSync(key)).map {
            case Some(r) => r.asJson
            case None => Json.obj("taskId" -> key.asJson, "entries" -> List.empty[Json].asJson)
          }
          scopeProjection(rec, registry, adoptedIds).flatMap { chain =>
            storeRecord.map(record =>
              Some(
                Json.obj(
                  "key" -> key.asJson,
                  "record" -> record,
                  // chain 缺席 = JSON null（作用域图不存在——视图降级为三行族投影）。
                  "chain" -> chain.getOrElse(Json.Null)
                )
              )
            )
          }
      }

  /**
   * delegate 聚合单查投影（delegate-ui 批 2026-10-08 · G4，`GET /api/delegates/:id`
   * 读面——视图④详情首绘单缝）：`record` 全量 + `live` 活性提示（rows 臂同源同形）+
   * `verdict` 最新判词 + `task` 台账全文（taskId → TaskLedger；无号/查无 = null）+
   * `childrenCount`（星型子代理计数，由路由侧经 [[nebflow.agent.SubAgentTaskStore]]
   * .findByParent 供给——本面不持 store，零第二读取路径）。`None` = 查无记录/非法 id
   * （HTTP 404/400 面）。`output` 头（外部执行器增量读首窗）由路由侧并挂（与
   * `/delegates/:id/output` 同源单点，本面零触碰 executor 域）。**零新存储**：全部
   * 现读既有面。
   */
  def delegateJson(
    id: String,
    registry: Map[String, nebflow.actor.AgentRecord],
    childrenCount: Int,
    adoptedIds: Set[String] = Set.empty
  ): IO[Option[Json]] =
    if !DelegateRegistry.validId(id) then IO.pure(None)
    else
      IO.blocking(DelegateRegistry.find(id)).flatMap {
        case None => IO.pure(None)
        case Some(rec) =>
          IO.blocking {
            val verdict = latestVerdict(ChainStore.keyFor(rec.taskId, rec.id))
            val task = rec.taskId.flatMap(tid => TaskLedgerStore.open().findSync(tid))
            (verdict, task)
          }.map { case (verdict, task) =>
            Some(
              Json.obj(
                "record" -> rec.asJson,
                "live" -> nebflow.core.delegate.DelegateLiveness
                  .verdictOf(registry.get(id), adoptedIds.contains(id))
                  .json,
                // 面板残行清理批（2026-12-05）：详情面同一位（判据单点，零第二权威）。
                "stale" -> nebflow.core.delegate.DelegateStaleness
                  .ofRecord(rec, liveRunning = nebflow.core.delegate.DelegateLiveness.verdictOf(registry.get(id), adoptedIds.contains(id)).running)
                  .asJson,
                "verdict" -> verdict.getOrElse(Json.Null),
                "task" -> task.map(_.asJson).getOrElse(Json.Null),
                "childrenCount" -> childrenCount.asJson
              )
            )
          }
      }

  /** 键 → 记录：台账号（taskId）优先命中，delegateId 等价命中（keyFor 同口径双向）。 */
  private def findRecord(key: String): Option[DelegateRegistry.Record] =
    DelegateRegistry.list().find(r => r.taskId.contains(key) || r.id == key)

  /**
   * delegate 作用域的 FlowMap 衍生投影：已挂载宿主现读 → 未挂载盘面探针（作用域目录
   * 在才开——防读面建目录副作用）→ 目录也无 = null。
   *
   * 读区差异（R3 flowmap 退役批 2026-10-29 · 设计 §5.6 第 3 步「宽限窗内结果文件仍
   * 可经本面盘面探针只读补拉」）：**已挂载腿照旧只取活动区快照**（零第二权威纪律，
   * 活动面板投影不变）；**未挂载探针腿读活动区 ∪ 归档区**（[[FlowMapStore.combinedNodes]]
   * 同源单点）——退役作用域在宽限窗内的出库成员（含 result 全文载体）只有归档区还
   * 持有，探针不读归档区 = 「宽限窗可补拉」的承诺空转。目录删除后本面照旧 null
   * （三行族降级投影）——窗口有界，纪律不变。
   */
  private def scopeProjection(
    rec: DelegateRegistry.Record,
    registry: Map[String, nebflow.actor.AgentRecord],
    adoptedIds: Set[String]
  ): IO[Option[Json]] =
    DelegateFlowHosts.get(rec.id).flatMap {
      case Some(h) => h.store.snapshot.map(s => Some(chainNodesJson(rec.id, mounted = true, s, registry, adoptedIds)))
      case None =>
        val baseWs = rec.projectWorkspace.getOrElse(rec.cwd)
        IO.blocking {
          val dir =
            os.Path(baseWs, nebflow.shared.PathUtil.dataRoot) / ".nebflow" / FlowMapStore.FlowMapsDirName / rec.id
          if os.exists(dir) && os.isDir(dir) then Some(dir) else None
        }.flatMap {
          case None => IO.pure(None)
          case Some(_) =>
            val projectName = rec.project.getOrElse(os.Path(baseWs).last)
            FlowMapStore
              .openScope(rec.id, projectName, baseWs)
              .flatMap { probe =>
                probe.combinedNodes.map(nodes =>
                  Some(
                    chainNodesJson(
                      rec.id,
                      mounted = false,
                      FlowMapState(project = projectName, updatedAt = 0L, nodes = nodes),
                      registry,
                      adoptedIds
                    )
                  )
                )
              }
              .handleErrorWith { e =>
                nebflow.shared.NebflowLogger
                  .forName("nebflow.core.project.chains-read-face")
                  .warn(s"chains/:key probe open failed for scope '${rec.id}': ${e.getMessage}")
                  .as(None)
              }
        }
    }

  /**
   * 活动区节点 → ChainNode 形 JSON（label=任务首行，description=短描述，状态经
   * [[rowStatusOf]] v3 §9 映射表单点；执行器 = ''（继承链——ChainNode 契约））。
   */
  private def chainNodesJson(
    scope: String,
    mounted: Boolean,
    s: FlowMapState,
    registry: Map[String, nebflow.actor.AgentRecord],
    adoptedIds: Set[String]
  ): Json =
    Json.obj(
      "scope" -> scope.asJson,
      "mounted" -> mounted.asJson,
      "nodes" ->
        s.nodes.values.toList
          .sortBy(_.createdAt)
          .map { n =>
            val label = n.task
              .map(_.linesIterator.nextOption().getOrElse("").trim.take(NodePayload.TaskPreviewMaxChars))
              .filter(_.nonEmpty)
              .getOrElse(n.name)
            Json.obj(
              "id" -> n.id.asJson,
              "kind" -> "flow-step".asJson,
              "label" -> label.asJson,
              "description" -> n.description.getOrElse("").asJson,
              "status" -> (if n.status == "running" && !n.sessionRef.exists(id =>
                               nebflow.core.delegate.DelegateLiveness
                                 .verdictOf(registry.get(id), adoptedIds.contains(id))
                                 .running
                             )
                           then "interrupted"
                           else rowStatusOf(n.status)).asJson,
              "deps" -> n.deps.asJson,
              "executor" -> "".asJson
            )
          }
          .asJson
    )

  /**
   * 底座节点态 → ROW_STATUS 映射（v3 §9 逐字表；interrupted = 运行族休眠态归
   * running——sendNodeMessage 同判据先例；未知态归 pending 非终态保守侧）。
   */
  private[project] def rowStatusOf(nodeStatus: String): String = nodeStatus match
    case "pending" | "wiring" => "pending"
    case "running" | "interrupted" => "running"
    case "completed" => "completed"
    case "blocked" => "blocked"
    case "failed" => "failed"
    case "cancelled" => "cancelled"
    case _ => "pending"

end ChainsReadFace
