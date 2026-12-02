package nebflow.gateway.ws

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.actor.{ActorRef, AgentCommand, AgentKind, AgentRecord}
import nebflow.gateway.*
import nebflow.shared.SessionMeta

/**
 * Contract tests for the activeAgents restore reply entry
 * (WebSocketRoutes.activeAgentEntryJson).
 *
 * The frontend keys its bg-agent map by the agentId of BOTH this restore
 * reply and live agentStart events. Live events carry the ACTOR PATH NAME
 * (ctx.self.path.name), so the two key spaces only merge when every
 * subagent spawn path names its actor by the session id — the Mail path
 * used to spawn "mail-<sid8>", and after a browser refresh the restore
 * reply (agentId=sid) plus the next live agentStart (agentId=mail-<sid8>)
 * filed TWO running rows for ONE session: the Teams panel double-entry
 * ghost (2026-08-17 report, Mail-activation path).
 *
 * `task` mirrors the live agentStart taskDescription (= session display
 * name, "team/agent" for mounted team sessions) so restored rows render
 * with the same root attribution as live ones.
 */
class ActiveAgentsEntrySpec extends FunSuite:

  // activeAgentEntryJson never touches the actor ref — null is safe here
  // (same pattern as ActiveAgentsFilterSpec).
  private def rec(sessionId: String, kind: AgentKind, root: String = "root-1"): AgentRecord =
    AgentRecord(
      sessionId = sessionId,
      ref = null.asInstanceOf[ActorRef[AgentCommand]],
      kind = kind,
      rootSessionId = root
    )

  private def meta(
    id: String,
    name: String,
    agentName: Option[String]
  ): SessionMeta =
    SessionMeta(
      id = id,
      name = name,
      createdAt = 0L,
      updatedAt = 0L,
      hasUnread = false,
      agentName = agentName
    )

  test("contract: agentId equals sessionId — restore and live key spaces merge") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-123", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("agentId"), Right("sid-123"))
    assertEquals(json.hcursor.get[String]("sessionId"), Right("sid-123"))
  }

  test("mounted team session restores with root attribution (task = session name)") {
    val m = meta("sid-123", "nebflow-project/Frontend", Some("Frontend"))
    // B5：Mail 激活的挂载会话登记为 Root（Team 枚举值已删）。
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-123", AgentKind.Root), Some(m))
    assertEquals(json.hcursor.get[String]("agentName"), Right("Frontend"))
    assertEquals(json.hcursor.get[String]("task"), Right("nebflow-project/Frontend"))
    assertEquals(json.hcursor.get[String]("kind"), Right("Root"))
  }

  test("missing meta falls back: agentName = sessionId, task empty") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-xyz", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("agentName"), Right("sid-xyz"))
    assertEquals(json.hcursor.get[String]("task"), Right(""))
  }

  // ── 2026-08-22 缺口 2：快照自带可刷新恢复三字段 ───────────

  test("panel refresh fields: status/startedAt/retryCount present with defaults") {
    // 不传 retryCount（默认）——Ephemeral/无 taskStore 记录 → 0
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-r1", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("status"), Right("Idle"))
    assertEquals(json.hcursor.get[Long]("startedAt"), Right(0L))
    assertEquals(json.hcursor.get[Int]("retryCount"), Right(0))
    // 向后兼容：六字段不变（旧前端无感）
    assertEquals(json.hcursor.get[String]("agentId"), Right("sid-r1"))
    assertEquals(json.hcursor.get[String]("kind"), Right("Delegate"))
  }

  test("panel refresh fields: status/startedAt/retryCount reflect record+taskStore") {
    val r = rec("sid-r2", AgentKind.Delegate).copy(
      status = nebflow.actor.AgentStatus.Processing,
      startedAt = 1724336000000L
    )
    val json = WebSocketRoutes.activeAgentEntryJson(r, None, retryCount = Some(3))
    assertEquals(json.hcursor.get[String]("status"), Right("Processing"))
    assertEquals(json.hcursor.get[Long]("startedAt"), Right(1724336000000L))
    assertEquals(json.hcursor.get[Int]("retryCount"), Right(3))
  }

  test("panel refresh fields: Error status renders with message (toString wire form)") {
    val r = rec("sid-r3", AgentKind.Delegate)
      .copy(status = nebflow.actor.AgentStatus.Error("boom"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("status"), Right("Error(boom)"))
  }

  // ── 2026-09-06 项目归属徽标：恢复路径 project 字段 ───────────

  test("project badge field: default empty (non-project agents render no badge)") {
    // Delegate/SubTask/Team/Ephemeral 等注册点不带 project → 空串（前端 falsy）
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-p0", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("project"), Right(""))
  }

  test("project badge field: project-domain record echoes project name") {
    // node-*/dispatcher-* 注册点写 AgentRecord.project（NodeEngine/ProjectActor）
    val r = rec("node-ab12cd34", AgentKind.Flow).copy(project = Some("nebflow"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("project"), Right("nebflow"))
  }

  // ── 20260907 节点名刷新持久化：agentName 三档链（meta → displayName → sessionId）──

  test("project node session without meta restores agentName = displayName (Flow Map node name)") {
    // node-/dispatcher- 会话从不过 SessionStore.createSession（index 恒无条目）——
    // 修复前此处 fallback sessionId，subagent 面板刷新后行显「node-xx 默认名」。
    val r = rec("node-ab12cd34", AgentKind.Flow).copy(displayName = Some("实施-节点命名验证"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("agentName"), Right("实施-节点命名验证"))
  }

  test("indexed meta takes precedence over displayName (root attribution unchanged)") {
    // team/主会话既有归属语义零回归：meta.agentName 恒优先。
    val m = meta("sid-team", "nebflow-project/Frontend", Some("Frontend"))
    val r = rec("sid-team", AgentKind.Delegate).copy(displayName = Some("不应胜出"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, Some(m))
    assertEquals(json.hcursor.get[String]("agentName"), Right("Frontend"))
  }

  test("no meta + no displayName falls back to sessionId (legacy behavior intact)") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("delegate-x-12345678", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("agentName"), Right("delegate-x-12345678"))
  }

  test("dispatcher session restores agentName = dispatcher/<project>") {
    val r = rec("dispatcher-ab12cd34", AgentKind.Flow).copy(displayName = Some("dispatcher/e2e-proj"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("agentName"), Right("dispatcher/e2e-proj"))
  }

  // ── 显示名契约批（2026-10-22 · 子智能体面板行显示名修复）：delegateTitle 第四档 ──
  // 症状：面板行「先批次长名、某时刻收缩成 delegate-nebflow-2c2db017 短 id」——
  // 恢复脸（activeAgentEntryJson）对 delegate 会话 meta/displayName 恒缺席 ⇒ 直落
  // sessionId；live 脸 agentId == sessionId，同 key 合并「快照为准」每次把 live
  // 长名行覆盖成短 id（每次开面板 getActiveAgents 即触发，重启后全行 id）。

  test("display-name contract: delegate row restores agentName = delegateTitle (batch title), not sessionId") {
    // DelegateRegistry.Record.title / SubAgentTask.description 解析产物（handleGetActiveAgents 薄调用）。
    val json = WebSocketRoutes.activeAgentEntryJson(
      rec("delegate-nebflow-2c2db017", AgentKind.Delegate),
      None,
      delegateTitle = Some("【delegate 监督链自动恢复机制批】（作者令，引擎机制补全）")
    )
    assertEquals(
      json.hcursor.get[String]("agentName"),
      Right("【delegate 监督链自动恢复机制批】（作者令，引擎机制补全）")
    )
    // task 保持空（meta 缺席）——行渲染纯标题，无「标题 · 标题」重复。
    assertEquals(json.hcursor.get[String]("task"), Right(""))
  }

  test("display-name contract: precedence meta > displayName > delegateTitle > sessionId (node/team face untouched)") {
    val m = meta("sid-team", "nebflow-project/Frontend", Some("Frontend"))
    val r = rec("sid-team", AgentKind.Delegate).copy(displayName = Some("不应胜出"))
    val json = WebSocketRoutes.activeAgentEntryJson(r, Some(m), delegateTitle = Some("也不应胜出"))
    assertEquals(json.hcursor.get[String]("agentName"), Right("Frontend"))
    // displayName 档仍压 delegateTitle（Project 域行零回归）
    val r2 = rec("node-ab12cd34", AgentKind.Flow).copy(displayName = Some("实施-节点命名验证"))
    val json2 = WebSocketRoutes.activeAgentEntryJson(r2, None, delegateTitle = Some("不应胜出"))
    assertEquals(json2.hcursor.get[String]("agentName"), Right("实施-节点命名验证"))
  }

  test("display-name contract: delegateTitle absent → sessionId fallback intact (legacy rows)") {
    // 缺省 delegateTitle = None：既有「no meta + no displayName → sessionId」行为逐字节不变。
    val json = WebSocketRoutes.activeAgentEntryJson(rec("delegate-x-12345678", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("agentName"), Right("delegate-x-12345678"))
  }

  // ── delegateDisplayTitle 解析缝（纯函数）：DelegateRegistry 主源 → 任务记录回填 ──

  test("delegateDisplayTitle: Delegate kind — registry title wins, store description backfills") {
    assertEquals(
      WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, Some("注册表批名"), Some("任务记录批名")),
      Some("注册表批名")
    )
    assertEquals(
      WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, None, Some("任务记录批名")),
      Some("任务记录批名")
    )
  }

  test("delegateDisplayTitle: blank values never surface; SubTask takes store description only") {
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, Some("   "), Some("任务记录批名")), Some("任务记录批名"))
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, Some(""), None), None)
    // B5：SubTask 分支删除后，子代理会话（Delegate kind、DelegateRegistry 无记录）走
    // registryTitle=None → orElse(storeDescription)，效果与原 SubTask 分支逐字相同。
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, None, Some("任务记录批名")), Some("任务记录批名"))
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Delegate, None, None), None)
  }

  test("delegateDisplayTitle: non-task kinds untouched (Team/Flow/External → None)") {
    // B5：Team 枚举值已删，非 Delegate kind 的 None 分支改由 Flow 承载（同一判据）。
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Flow, Some("X"), Some("Y")), None)
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.Flow, Some("X"), Some("Y")), None)
    // 裁定4：外部 CLI 腿（ref=null，无 actor）也不参与批名解析
    assertEquals(WebSocketRoutes.delegateDisplayTitle(AgentKind.External, Some("X"), Some("Y")), None)
  }

  // ── 面板树批（2026-10-29 ① · 后台智能体面板三修）：快照 face 携带 parentSessionId ──

  test("panel tree: parentSessionId echoes the registry record (frontend derivation key)") {
    // Delegate/SubTask/BlockingSubagent/FlowDag(dag-) 注册点均写 parentSessionId；
    // 快照 face 原样出帧——前端按它建派生树（delegate 组头 + 缩进子行）。
    val r = rec("subagent-ab12cd34", AgentKind.Delegate).copy(parentSessionId = "delegate-nebflow-12345678")
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("parentSessionId"), Right("delegate-nebflow-12345678"))
  }

  test("panel tree: parentSessionId defaults empty (no attribution → frontend falsy contract)") {
    // 与 project/taskId 同契约：空串 = 无归属（前端零认领零徽标，旧行为零回归）。
    val json = WebSocketRoutes.activeAgentEntryJson(rec("delegate-x-12345678", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("parentSessionId"), Right(""))
  }

  // ── #752 空闲细分（在等什么可见化）：快照恢复字段 ──────────────────

  test("#752 idle-subdivision fields: defaults empty/zero on a bare record") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("delegate-n752-1", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("currentTool"), Right(""))
    assertEquals(json.hcursor.get[Long]("lastActivityMs"), Right(0L))
    assertEquals(json.hcursor.get[Int]("outstandingSubagents"), Right(0))
    assertEquals(json.hcursor.get[Vector[Json]]("bgWaiting"), Right(Vector.empty))
  }

  test("#752 idle-subdivision fields: record fields echo through (currentTool/lastActivityMs/outstanding)") {
    val r = rec("delegate-n752-2", AgentKind.Delegate).copy(
      currentToolName = Some("Bash"),
      lastActivityMs = 1724336000123L,
      outstandingSubagents = 2,
      pendingEventCount = 3,
      unreadReceiptCount = 1
    )
    val json = WebSocketRoutes.activeAgentEntryJson(r, None)
    assertEquals(json.hcursor.get[String]("currentTool"), Right("Bash"))
    assertEquals(json.hcursor.get[Long]("lastActivityMs"), Right(1724336000123L))
    assertEquals(json.hcursor.get[Int]("outstandingSubagents"), Right(2))
    // 回执两族字段（既有批）不被 #752 改动面触碰
    assertEquals(json.hcursor.get[Int]("heldReceipts"), Right(3))
    assertEquals(json.hcursor.get[Int]("unreadReceipts"), Right(1))
  }

  test("#752 bgWaiting carries (taskId, description, startedAt, health, ownerName) tuples") {
    val json = WebSocketRoutes.activeAgentEntryJson(
      rec("delegate-n752-3", AgentKind.Delegate),
      None,
      bgWaiting = List(
        ("job-1", "background waiter 67", 1724336000456L, "healthy", ""),
        ("job-2", "sbt test", 1724336000789L, "suspect", "液体玻璃批")
      )
    )
    val arr = json.hcursor.downField("bgWaiting").values.map(_.toVector).getOrElse(Vector.empty)
    assertEquals(arr.size, 2)
    assertEquals(arr(0).hcursor.get[String]("taskId"), Right("job-1"))
    assertEquals(arr(0).hcursor.get[String]("description"), Right("background waiter 67"))
    assertEquals(arr(0).hcursor.get[Long]("startedAt"), Right(1724336000456L))
    // P0 面板投影批（设计稿 §3.4）：健康色随行——值由调用方从 registry 行经
    // BgHealth.of 派生传入，本帧逐字透传（前端兜底容错）。
    assertEquals(arr(0).hcursor.get[String]("health"), Right("healthy"))
    assertEquals(arr(1).hcursor.get[String]("description"), Right("sbt test"))
    assertEquals(arr(1).hcursor.get[String]("health"), Right("suspect"))
    // 归属批（2026-10-31）：ownerName 随行透传——空 = 前端回退现显示，非空 =
    // 等待行归属短名（与后台任务行 ownerName 同链同源）。
    assertEquals(arr(0).hcursor.get[String]("ownerName"), Right(""))
    assertEquals(arr(1).hcursor.get[String]("ownerName"), Right("液体玻璃批"))
  }

  // ── 面板命名批（2026-10-31 · 作者令②）：快照面 delegateName 键 ─────────────

  test("delegateName: default empty (unnamed/old records render the truncated-title fallback)") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-dn0", AgentKind.Delegate), None)
    assertEquals(json.hcursor.get[String]("delegateName"), Right(""))
  }

  test("delegateName: caller-resolved batch short name rides the snapshot frame") {
    // 值由调用方（WsSessionChatHandlers.handleGetActiveAgents）从
    // DelegateRegistry.Record.name 解析传入——本帧逐字透传。
    val json = WebSocketRoutes.activeAgentEntryJson(
      rec("delegate-n31-x", AgentKind.Delegate),
      None,
      delegateName = Some("液体玻璃批")
    )
    assertEquals(json.hcursor.get[String]("delegateName"), Right("液体玻璃批"))
    // 既有键零回归：agentName 链不受影响。
    assertEquals(json.hcursor.get[String]("agentName"), Right("delegate-n31-x"))
  }

  // ── BU 按需围观入口批 · 支1（2026-12-02）：快照行 browserWatch 三态块 ─────────

  test("browserWatch: default None block frames all-false (legacy callers, frontend renders no button)") {
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-bw0", AgentKind.Delegate), None)
    val cur = json.hcursor.downField("browserWatch")
    assertEquals(cur.get[Boolean]("available"), Right(false))
    assertEquals(cur.get[Boolean]("session"), Right(false))
    assertEquals(cur.get[Boolean]("takingOver"), Right(false))
  }

  test("browserWatch: mounted + live session + takeover lease frames the full tri-state") {
    val watch = WebSocketRoutes.BrowserWatchRow.of(mounted = true, sessions = List((true, true)))
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-bw1", AgentKind.Delegate), None, browserWatch = watch)
    val cur = json.hcursor.downField("browserWatch")
    assertEquals(cur.get[Boolean]("available"), Right(true))
    assertEquals(cur.get[Boolean]("session"), Right(true))
    assertEquals(cur.get[Boolean]("takingOver"), Right(true))
  }

  test("browserWatch aggregation: three flags are independent (no cross-derivation)") {
    // 挂载但会话已关：available=true、session=false（禁用态钮的口径）。
    assertEquals(WebSocketRoutes.BrowserWatchRow.of(true, Nil), WebSocketRoutes.BrowserWatchRow(true, false, false))
    // 有在线会话但无接管：session=true、takingOver=false。
    assertEquals(
      WebSocketRoutes.BrowserWatchRow.of(true, List((true, false))),
      WebSocketRoutes.BrowserWatchRow(true, true, false)
    )
    // 未挂载行即便名下有会话也 available=false（引擎不诚实投影的字段前端不渲染钮）。
    assertEquals(
      WebSocketRoutes.BrowserWatchRow.of(false, List((true, true))),
      WebSocketRoutes.BrowserWatchRow(false, true, true)
    )
    // 接管中读数只在在线会话上成立（死记录上的陈旧租约不计）。
    assertEquals(
      WebSocketRoutes.BrowserWatchRow.of(true, List((false, true))),
      WebSocketRoutes.BrowserWatchRow(true, false, false)
    )
    // 多会话：任一在线即 session=true；接管位只在「在线 ∧ 租约」的会话上成立。
    assertEquals(
      WebSocketRoutes.BrowserWatchRow.of(true, List((false, true), (true, false))),
      WebSocketRoutes.BrowserWatchRow(true, true, false)
    )
  }

  // ── BU 按需围观入口批 · 支3（2026-12-02）：pendingRequest 投影（接入接管桥读数）──

  test("browserWatch: pendingRequest absent by default (legacy callers, JSON null = falsy bridge)") {
    val json = WebSocketRoutes.activeAgentEntryJson(
      rec("sid-bw2", AgentKind.Delegate),
      None,
      browserWatch = WebSocketRoutes.BrowserWatchRow.of(mounted = true, sessions = List((true, false)))
    )
    val cur = json.hcursor.downField("browserWatch")
    assertEquals(cur.get[Option[String]]("pendingRequest"), Right(None))
  }

  test("browserWatch: in-flight correlation id frames through the row (bridge presence reading)") {
    val watch = WebSocketRoutes.BrowserWatchRow.of(
      mounted = true,
      sessions = List((true, false)),
      pendingRequest = Some("req-watch-1")
    )
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-bw3", AgentKind.Delegate), None, browserWatch = watch)
    assertEquals(
      json.hcursor.downField("browserWatch").get[String]("pendingRequest"),
      Right("req-watch-1")
    )
    // 聚合位与桥读数相互独立：pendingRequest 不改变三态判据。
    assertEquals(watch, WebSocketRoutes.BrowserWatchRow(true, true, false, Some("req-watch-1")))
  }

  test("browserWatch: windows list frames WindowSummary entries and defaults to empty") {
    val emptyWatch = WebSocketRoutes.BrowserWatchRow.of(mounted = true, sessions = List((true, false)))
    val emptyJson =
      WebSocketRoutes.activeAgentEntryJson(rec("sid-bw4", AgentKind.Delegate), None, browserWatch = emptyWatch)
    assertEquals(emptyJson.hcursor.downField("browserWatch").get[List[io.circe.Json]]("windows"), Right(Nil))

    val win1 = WebSocketRoutes.WindowSummary(
      session = "bs-1",
      tabId = "tab-a",
      title = "GitHub",
      url = "https://github.com/org/repo",
      takingOver = false,
      pendingRequest = Some("req-tab-a")
    )
    val win2 = WebSocketRoutes.WindowSummary(
      session = "bs-1",
      tabId = "tab-b",
      title = "Docs",
      url = "https://docs.example.com",
      takingOver = true,
      pendingRequest = None
    )
    val watch = WebSocketRoutes.BrowserWatchRow.of(
      mounted = true,
      sessions = List((true, true)),
      pendingRequest = Some("req-tab-a"),
      windows = List(win1, win2)
    )
    val json = WebSocketRoutes.activeAgentEntryJson(rec("sid-bw5", AgentKind.Delegate), None, browserWatch = watch)
    val wins = json.hcursor.downField("browserWatch").downField("windows").values.get.toList
    assertEquals(wins.size, 2)
    assertEquals(wins(0).hcursor.get[String]("tabId"), Right("tab-a"))
    assertEquals(wins(0).hcursor.get[Option[String]]("pendingRequest"), Right(Some("req-tab-a")))
    assertEquals(wins(1).hcursor.get[String]("tabId"), Right("tab-b"))
    assertEquals(wins(1).hcursor.get[Boolean]("takingOver"), Right(true))
    assertEquals(wins(1).hcursor.get[Option[String]]("pendingRequest"), Right(None))
  }

end ActiveAgentsEntrySpec
