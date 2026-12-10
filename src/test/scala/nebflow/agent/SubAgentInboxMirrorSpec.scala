package nebflow.agent

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.parser.decode
import munit.FunSuite
import nebflow.core.SessionStore
import nebflow.shared.UiMessage

import scala.io.Source

/**
 * 子代理收件（卡08 裁点 2，作者 2026-09-20 07:33 批「建」；缺省关＋标记副本 =
 * Mail 根收件串显修复批裁定 A 2026-12-01）—— **路由表 + 落盘形态 + 禁越面**三重契约门。
 *
 * 三层断言（禁自查自证：每层都给可复算读数）：
 *   ① **纯路由**（[[InjectedInboxMirror.targets]]）：**缺省关 ⇒ 一切入参归零**（裁定 A；
 *      若本层在裸跑 JVM 红 = 后端缺省被回退为开，即负控 B 的红）；显式置开 ⇒ 白名单族
 *      命中 / 豁免族零命中 / 跨 root 反例 / 自身排除 / 族前缀判据。
 *   ② **真落盘**（真 `SessionStore` + 临时目录 + 真 `appendUiMessages`）：缺省关 ⇒ 目标
 *      会话流**零行**；显式置开 ⇒ 镜像行以**标记副本**落目标流（`mirrorOf` = 发射者
 *      sid、`mirror` = `root-inbox`，其余字段与发射者那份同源逐字不变；发射者自身行
 *      **零标记零增量**）；无关根的子代理**零行**。
 *   ③ **禁越面 / 单点**：镜像腿在唯一发射点收口（`"injected" -> true` 仍单命中、调用点
 *      零改）；镜像件零 `wsSend` / 零 `AgentCommand`（只落会话流、不投 agent、零 WS 帧）；
 *      后端族前缀表与前端 `isBgAgentId` **逐值同源**（两侧对账）；前端 builder 读
 *      `mirror` 键渲染「根收件镜像」标签、两处历史恢复腿透传（裁定 A 标记面）。
 *
 * **开关纪律（裁定 A 后）**：裸跑本 spec = 缺省关形态（全零）；置开形态在用例内经
 * `toggleOn` 显式进入并恢复 —— 两个态在同一份 spec 内断言**相反**的数据面读数
 * （关 ⇒ 全零；开 ⇒ 逐族命中 + 目标会话流恰 1 行带标记）⇒「读数真在看镜像面」。
 * 演练形：`NEBFLOW_SUBINBOX_MIRROR=on <buildgate> run -- sbt … testOnly …`（置开跑
 * 全量；缺省跑全量时 ①-1 的缺省关断言即负控 B 的红位）。
 */
class SubAgentInboxMirrorSpec extends FunSuite:

  private val repoRoot = os.pwd

  private def read(rel: String): String =
    val p = repoRoot / os.RelPath(rel).segments
    assert(os.exists(p), s"源码不存在：$p（本 spec 必须在仓根运行）")
    val src = Source.fromFile(p.toIO, "UTF-8")
    try src.mkString
    finally src.close()

  private lazy val agentActor: String = read("src/main/scala/nebflow/agent/AgentActor.scala")
  // re-pin（2026-09-25 收尾族迁移）：finishTurnCont 连同其 2 处 emitInjectedUserEvent
  // 调用点迁至 AgentFinishTurn.scala —— ③-2 的计数判据改为跨文件聚合（见该测试内注释）。
  private lazy val agentFinishTurn: String = read("src/main/scala/nebflow/agent/AgentFinishTurn.scala")
  // re-pin（2026-09-25 冻结域迁移）：frozen 的 SkillActivate 唤醒分支连同其 1 处
  // emitInjectedUserEvent 调用点迁至 AgentFrozen.scala —— ③-2 的计数判据再扩一文件。
  private lazy val agentFrozen: String = read("src/main/scala/nebflow/agent/AgentFrozen.scala")
  // re-pin（2026-09-25 idle 域迁移）：idle 行为（UserInput 注入判源 /
  // SkillActivate / ExternalEvent 三分支）连同其 3 处 emitInjectedUserEvent
  // 调用点迁至 AgentIdle.scala —— ③-2 的计数判据再扩一文件。
  private lazy val agentIdle: String = read("src/main/scala/nebflow/agent/AgentIdle.scala")
  // re-pin（2026-09-25 processing 域迁移）：processing 行为的 3 处调用
  // （recoverable-abort 注入 / tools-complete 注入 / external-event 气泡）随实现
  // 迁至 AgentProcessing.scala，聚合再扩该文件（合计仍 12 = 11 处调用 + 1 处
  // def，调用点文本逐字未动）。
  private lazy val agentProcessing: String = read("src/main/scala/nebflow/agent/AgentProcessing.scala")
  private lazy val mirrorSrc: String = read("src/main/scala/nebflow/agent/InjectedInboxMirror.scala")

  /** 注入帧/落盘/广播单点（外部注入统一通道批 2026-11-05；pin 随单点迁移）。 */
  private lazy val injectionChannel: String = read("src/main/scala/nebflow/core/InjectionChannel.scala")
  private lazy val utilsJs: String = read("src/main/resources/web/js/utils.js")
  // 2026-09-28 FE 组件化批次三拆分：source 标签表随注入行族迁到 js/chat/injectedRows.js
  // （chat.js 只留转发 export）；本 tripwire 随迁到真实落点（先例 1c4cbb0）。
  private lazy val injectedRowsJs: String = read("src/main/resources/web/js/chat/injectedRows.js")
  // 裁定 A 标记面：注入行历史恢复腿（缓存恢复 + 后端分页）——两处都要透传镜像标记。
  private lazy val persistenceJs: String = read("src/main/resources/web/js/persistence.js")

  /** 去注释后的**代码面**（禁越面判据只吃代码，注释里的说明文字不算命中）。 */
  private def codeOf(src: String): String =
    src.linesIterator
      .filterNot { l =>
        val t = l.trim
        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") || t.startsWith("*/")
      }
      .mkString("\n")

  /** 开关置位助手（裁定 A 后开关读法 = system property 优先；保存/恢复现场）。 */
  private def setSwitch[A](value: String)(body: => A): A =
    val prev = sys.props.get(InjectedInboxMirror.SwitchProp)
    try
      sys.props(InjectedInboxMirror.SwitchProp) = value
      body
    finally
      prev match
        case Some(v) => sys.props(InjectedInboxMirror.SwitchProp) = v
        case None => sys.props.remove(InjectedInboxMirror.SwitchProp)

  private def toggleOn[A](body: => A): A = setSwitch("on")(body)
  private def toggleOff[A](body: => A): A = setSwitch("off")(body)

  /**
   * 缺省态（移除 system property；测试 JVM 不设环境变量——若外部设了 on，①-1 即红
   *  = 负控 B 的红位）。
   */
  private def defaultState[A](body: => A): A =
    val prev = sys.props.get(InjectedInboxMirror.SwitchProp)
    try
      sys.props.remove(InjectedInboxMirror.SwitchProp)
      body
    finally
      prev match
        case Some(v) => sys.props(InjectedInboxMirror.SwitchProp) = v
        case None => sys.props.remove(InjectedInboxMirror.SwitchProp)

  // ============================================================
  // ① 纯路由（路由表逐行）
  // ============================================================

  /**
   * 注册表候选集（`sessionId -> rootSessionId`）——覆盖全部族前缀 + 两个 root + 非族会话。
   *
   * P1-3 归因修正批（2026-10-03）：`subagent-` / `workflow-` 两族补入候选集——
   * builtin-merge 批新增的 `SubagentTool` 会话即用 `subagent-` 前缀（ex-Workflow 的
   * 内联 DAG 工具已随 tool-face-agentflow-retire 批 2026-11-05 整体退役，`workflow-`
   * 前缀留作存量会话的身份兼容），前端 `utils.js#isBgAgentId` 早已收录，后端本表此前漏收（真产品缺陷，
   * 同批补齐）。夹具不覆盖这两族时，`targets` 的路由表 pin 会漏掉它们。
   */
  private val candidates: List[(String, String)] = List(
    "root-1" -> "root-1", // 发射者自身：永不入选
    "delegate-A" -> "root-1", // 命中（delegate- 族）
    "node-B" -> "root-1", // 命中（node- 族）
    "subtask-D" -> "root-1", // 命中（subtask- 族）
    "subagent-G" -> "root-1", // 命中（subagent- 族，builtin-merge 批新增）
    "workflow-H" -> "root-1", // 命中（workflow- 族，builtin-merge 批新增）
    "dispatcher-E" -> "root-1", // 命中（dispatcher- 族）
    "external-kai-9" -> "root-1", // 命中（external- 族，#1225/37a5b37d8 前端单侧扩面，2026-10-14 redfix 后端补齐）
    "delegate-C" -> "root-2", // 反例：别的 root 的子代理 ⇒ 不入选
    "node-F" -> "", // 反例：无 root 归属 ⇒ 不入选
    "7f0d0e3a-1111-2222-3333-444455556666" -> "root-1", // 反例：非子代理族前缀（team 成员等）
    "team-abc" -> "root-1" // 反例：team- 不在前端 isBgAgentId 内
  )

  private val hitSet =
    List("delegate-A", "dispatcher-E", "node-B", "subtask-D", "subagent-G", "workflow-H", "external-kai-9")

  test("① -1 缺省关（裁定 A）：无开关输入 ⇒ enabled=false 且任何族 targets 归零；开关名/关值/标记常量 pin") {
    defaultState {
      assertEquals(
        InjectedInboxMirror.enabled,
        false,
        "缺省必须为关（裁定 A 2026-12-01）——此处红 = 后端缺省被回退为开（负控 B 的红位）"
      )
      assertEquals(InjectedInboxMirror.targets("root-1", "mail", candidates), Nil, "缺省态下 mail 不得镜像")
      assertEquals(InjectedInboxMirror.targets("root-1", "mail-queue", candidates), Nil, "缺省态下 mail-queue 不得镜像")
      assertEquals(InjectedInboxMirror.targets("root-2", "mail", candidates), Nil, "缺省态下任何 root 的镜像集必须为空")
    }
    // 开关定名 pin（读法 = system property → 环境变量）与关值表不变（改前同义）。
    assertEquals(InjectedInboxMirror.SwitchProp, "nebflow.subinbox.mirror")
    assertEquals(InjectedInboxMirror.SwitchEnv, "NEBFLOW_SUBINBOX_MIRROR")
    assertEquals(InjectedInboxMirror.OffValues, Set("off", "false", "0"))
    // 裁定 A 标记面 pin：唯一标记常量 + 唯一标记写者面（[[User.mirror]] 的合法值）。
    assertEquals(InjectedInboxMirror.Marker, "root-inbox")
    // 白名单 pin（唯一来源；改集合 ⇒ 必须同步批报告路由表）
    assertEquals(InjectedInboxMirror.MirrorSources, Set("mail", "mail-queue"))
    assertEquals(
      InjectedInboxMirror.SubAgentIdPrefixes,
      // external-（2026-10-14 redfix，报告 #8）：37a5b37d8 前端单侧扩面后端的
      // 同源补齐——与 ③-1 前端逐值同源钉同一张表（夹具命中族同步扩，P1-3 先例）。
      List("delegate-", "subtask-", "subagent-", "workflow-", "node-", "dispatcher-", "external-")
    )
  }

  test("① -2 开关开：白名单族（mail / mail-queue）逐族命中：目标集 = parent 链 π 子代理族前缀，去重且稳定") {
    toggleOn {
      assertEquals(InjectedInboxMirror.enabled, true)
      assertEquals(InjectedInboxMirror.targets("root-1", "mail", candidates), hitSet.sorted)
      assertEquals(InjectedInboxMirror.targets("root-1", "mail-queue", candidates), hitSet.sorted)
    }
  }

  test("① -3 开关开：反例——豁免族逐族零命中（原生族 / node / ask / 非注入族）") {
    toggleOn {
      for src <- List(
          "tool",
          "system",
          "delegate",
          "subtask",
          "task",
          "dispatch",
          "flow",
          "background",
          "skill",
          "node",
          "ask",
          "chain",
          "deviceMail",
          ""
        )
      do
        assertEquals(
          InjectedInboxMirror.targets("root-1", src, candidates),
          Nil,
          s"豁免族 '$src' 被镜像 —— 路由表白名单漂移"
        )
    }
  }

  test("① -4 开关开：反例——不相关子代理不收到（跨 root / 无归属 / 非子代理族）；发射者是子代理 ⇒ 零目标") {
    toggleOn {
      val t = InjectedInboxMirror.targets("root-1", "mail", candidates)
      assert(!t.contains("delegate-C"), "别的 root 的子代理被镜像（跨 root 串流）")
      assert(!t.contains("node-F"), "无 root 归属的子代理被镜像（归属判据失效）")
      assert(!t.contains("7f0d0e3a-1111-2222-3333-444455556666"), "非子代理族会话被镜像（越出弹窗承载面）")
      assert(!t.contains("team-abc"), "team- 前缀会话被镜像（越出 isBgAgentId 外延）")
      assert(!t.contains("root-1"), "发射者自身被镜像（同一窗口重复显示）")
      // 对偶读数：另一 root 的镜像集恰为其自己的子代理。
      assertEquals(InjectedInboxMirror.targets("root-2", "mail", candidates), List("delegate-C"))
      // 发射者本身是子代理会话 ⇒ 零目标（镜像只在主控/根侧发射时生效）。
      for emitter <- List("delegate-A", "subtask-D", "node-B", "dispatcher-E") do
        assertEquals(
          InjectedInboxMirror.targets(emitter, "mail", candidates),
          Nil,
          s"发射者 $emitter 是子代理会话 —— 不应再向下镜像"
        )
    }
    assertEquals(InjectedInboxMirror.isSubAgentSession("delegate-A"), true)
    assertEquals(InjectedInboxMirror.isSubAgentSession("node-1"), true)
    assertEquals(InjectedInboxMirror.isSubAgentSession("root-1"), false)
    assertEquals(InjectedInboxMirror.isSubAgentSession("team-abc"), false)
    assertEquals(InjectedInboxMirror.isSubAgentSession(""), false)
    assertEquals(InjectedInboxMirror.isMirrorSource("mail"), true)
    assertEquals(InjectedInboxMirror.isMirrorSource("tool"), false)
  }

  test("① -5 变异验红（开关）：缺省 ⇒ 归零；置开 ⇒ 命中；复关 ⇒ 重新归零（证明读数在看开关面）") {
    val on = toggleOn(InjectedInboxMirror.targets("root-1", "mail", candidates))
    assert(on.nonEmpty, "置开态必须命中（能力保留面）")
    defaultState {
      assertEquals(
        InjectedInboxMirror.targets("root-1", "mail", candidates),
        Nil,
        "缺省态（无开关输入）仍未归零 —— 缺省关未生效（裁定 A 被回退，假绿风险）"
      )
      assertEquals(InjectedInboxMirror.enabled, false)
    }
    toggleOff {
      assertEquals(
        InjectedInboxMirror.targets("root-1", "mail", candidates),
        Nil,
        "开关=off 仍未归零 —— 开关未被判据读取（假绿风险）"
      )
      assertEquals(InjectedInboxMirror.enabled, false)
    }
    assertEquals(toggleOn(InjectedInboxMirror.targets("root-1", "mail", candidates)), on, "复开后未回到命中态")
  }

  // ============================================================
  // ② 真落盘形态（数据面 Δ）
  // ============================================================

  test("mirror append failure is not reported completed（开关开态）") {
    toggleOn {
      val row = UiMessage.User("failure probe", injected = true, timestamp = 1L, source = Some("mail"))
      val append: InjectedInboxMirror.Append =
        (target, _) =>
          if target == "delegate-A" then IO.raiseError(new RuntimeException("disk unavailable")) else IO.unit
      val result = InjectedInboxMirror
        .mirror(
          List("delegate-A" -> "root-1", "node-B" -> "root-1"),
          "root-1",
          "mail",
          row,
          append
        )
        .unsafeRunSync()
      assertEquals(result.completed, List("node-B"))
      assertEquals(result.failed, List(InjectedInboxMirror.Failure("delegate-A", "disk unavailable")))
    }
  }

  test("② 缺省关 ⇒ 目标流零行；开关开 ⇒ 标记副本恰 1 行（mirrorOf/mirror 两标记键，其余字段同源；发射者自身行零标记）") {
    val evidenceOverride = sys.env.get("NEBFLOW_SUBINBOX_EVIDENCE_DIR").map(d => os.Path(d))
    val tempRoot = evidenceOverride match
      case Some(d) => d / "green_store"
      case None => os.pwd / "target" / "test-subinbox-mirror"
    if os.exists(tempRoot) then os.remove.all(tempRoot)
    os.makeDir.all(tempRoot)

    val store = SessionStore(tempRoot / "sessions", tempRoot / "tasks")
    val row = UiMessage.User(
      "MIRROR-PROBE mail body (chain-subinbox acceptance 2)",
      injected = true,
      timestamp = 1700000000123L,
      source = Some("mail"),
      eventType = Some("result"),
      sender = Some("KAI"),
      senderTeam = None,
      delivery = Some("immediate"),
      intake = None,
      header = None
    )
    val records = List(
      "root-1" -> "root-1",
      "delegate-A" -> "root-1",
      "node-B" -> "root-1",
      "delegate-C" -> "root-2"
    )
    val append: InjectedInboxMirror.Append =
      (target, r) => store.appendUiMessages(target, List(r))

    def rowsOrEmpty(sid: String): List[UiMessage] =
      val f = tempRoot / "sessions" / s"$sid.ui.json"
      if !os.exists(f) then Nil
      else decode[List[UiMessage]](os.read(f)).fold(e => fail(s"$sid.ui.json 解码失败：$e"), identity)

    def rawJsonOf(sid: String): String =
      val f = tempRoot / "sessions" / s"$sid.ui.json"
      if !os.exists(f) then ""
      else os.read(f)

    // ── 相位一：缺省关（裸跑形态）——镜像腿零写。
    val programOff: IO[InjectedInboxMirror.Result] =
      for
        // 发射者自身会话的既有落盘腿（root 自己那份照写，与镜像腿无关）
        _ <- store.appendUiMessages("root-1", List(row.copy(text = "ROOT-OWN-ROW")))
        // 无关根的子代理先落一行，证明它只受自己的 root 影响
        _ <- store.appendUiMessages("delegate-C", List(row.copy(text = "OTHER-ROOT-ROW")))
        hit <- defaultState(InjectedInboxMirror.mirror(records, "root-1", "mail", row, append))
        _ <- store.flushPendingUiWrites
      yield hit
    val offResult = programOff.unsafeRunSync()
    assertEquals(offResult.completed, Nil, "缺省关态下镜像腿不得写任何目标")
    assertEquals(offResult.failed, Nil)
    assertEquals(rowsOrEmpty("delegate-A"), Nil, "缺省关态下目标子代理会话流出现镜像行（裁定 A 被回退）")
    assertEquals(rowsOrEmpty("node-B"), Nil, "缺省关态下第二目标出现镜像行")

    // ── 相位二：开关开（能力保留面）——标记副本恰 1 行 / 目标。
    val programOn: IO[InjectedInboxMirror.Result] =
      for
        hit <- toggleOn(InjectedInboxMirror.mirror(records, "root-1", "mail", row, append))
        _ <- store.flushPendingUiWrites
      yield hit
    val result = programOn.unsafeRunSync()
    val hits = result.completed
    assertEquals(result.failed, Nil)
    assertEquals(hits, List("delegate-A", "node-B"))

    val rootOwn = rowsOrEmpty("root-1").collect { case u: UiMessage.User => u }
    assertEquals(rootOwn.map(_.text), List("ROOT-OWN-ROW"), "发射者自身会话被镜像腿改动（主控回归）")
    // 发射者自身行**零标记**（标记只存在于镜像副本）。
    rootOwn.foreach { u =>
      assertEquals(u.mirrorOf, None, "发射者自身行不得带镜像来源标记")
      assertEquals(u.mirror, None, "发射者自身行不得带镜像种类标记")
    }
    val otherRoot = rowsOrEmpty("delegate-C").collect { case u: UiMessage.User => u }
    assertEquals(otherRoot.map(_.text), List("OTHER-ROOT-ROW"), "无关根的子代理被串流")

    val target = rowsOrEmpty("delegate-A").collect { case u: UiMessage.User => u }
    assertEquals(target.size, 1, "目标子代理会话流的镜像行数 ≠ 1（重复/漏写）")
    // 标记副本：两枚标记键在场 + 其余字段与发射者那份同源逐字不变。
    assertEquals(target.head.mirrorOf, Some("root-1"), "镜像行必带来源标记 mirrorOf=发射者 sid（裁定 A）")
    assertEquals(target.head.mirror, Some(InjectedInboxMirror.Marker), "镜像行必带种类标记 mirror=root-inbox（裁定 A）")
    assertEquals(target.head.text, row.text)
    assertEquals(target.head.timestamp, row.timestamp)
    assertEquals(target.head.injected, true)
    assertEquals(target.head.source, Some("mail"))
    assertEquals(target.head.eventType, Some("result"))
    assertEquals(target.head.sender, Some("KAI"))
    assertEquals(target.head.delivery, Some("immediate"))
    assertEquals(target.head.intake, None)
    assertEquals(target.head.header, None)
    val nodeRows = rowsOrEmpty("node-B").collect { case u: UiMessage.User => u }
    assertEquals(nodeRows.map(_.text), List(row.text), "多目标并发时每个窗口各得一行")
    assertEquals(nodeRows.head.mirrorOf, Some("root-1"), "第二目标镜像行缺来源标记")
    assertEquals(nodeRows.head.mirror, Some(InjectedInboxMirror.Marker), "第二目标镜像行缺种类标记")

    // 条件编码 pin（缺席即不落键）：发射者行原文**不含**镜像键（字节形态不变）；
    // 镜像行原文**含**两枚标记键。
    val rootRaw = rawJsonOf("root-1")
    assert(!rootRaw.contains("\"mirrorOf\""), "发射者自身行落了镜像键（缺席即不落键被破坏）")
    assert(!rootRaw.contains("\"mirror\""), "发射者自身行落了镜像种类键（缺席即不落键被破坏）")
    val targetRaw = rawJsonOf("delegate-A")
    assert(targetRaw.contains("\"mirrorOf\":\"root-1\""), "镜像行原文缺 mirrorOf 键（条件编码未落键）")
    assert(targetRaw.contains("\"mirror\":\"root-inbox\""), "镜像行原文缺 mirror 键（条件编码未落键）")

    // ②-变异（同批次内）：复关 ⇒ 零目标 + 目标会话流零新增。
    val before = rowsOrEmpty("delegate-A").size
    toggleOff {
      assertEquals(
        InjectedInboxMirror.mirror(records, "root-1", "mail", row.copy(text = "MUTANT"), append).unsafeRunSync(),
        InjectedInboxMirror.Result(Nil, Nil)
      )
    }
    store.flushPendingUiWrites.unsafeRunSync()
    assertEquals(rowsOrEmpty("delegate-A").size, before, "变异关闭后目标会话流出现新行")

    evidenceOverride.foreach { d =>
      val readings = s"""{
  "batch": "mail-root-inbox-mirror-fix / subagent-inbox-mirror",
  "ruling": "A (2026-12-01): default off + marked mirror copy",
  "switch": ${if InjectedInboxMirror.enabled then "\"on\"" else "\"off\""},
  "sessions_dir": "${(tempRoot / "sessions").toString}",
  "emitter": "root-1",
  "mirror_source": "mail",
  "mirror_targets_hit": ${hits.map(h => s""""$h"""").mkString("[", ",", "]")},
  "mirror_rows_per_target": ${target.size},
  "mirror_marked": true,
  "root_own_rows": ${rootOwn.size},
  "unrelated_root_subagent_rows": ${otherRoot.size}
}
"""
      os.write.over(tempRoot / "mirror_readings.json", readings, createFolders = true)
      println(s"SUBINBOX-MIRROR-EVIDENCE ${(tempRoot / "mirror_readings.json").toString}")
    }
  }

  // ============================================================
  // ③ 禁越面 / 单点 / 两侧同源
  // ============================================================

  test("③ -1 前端登记面逐值同源：后端族前缀表 == utils.js#isBgAgentId 字面量") {
    val jsStart = utilsJs.indexOf("export function isBgAgentId")
    assert(jsStart > 0, "utils.js 未找到 isBgAgentId")
    val body = utilsJs.substring(jsStart, utilsJs.indexOf("\n}", jsStart))
    for p <- InjectedInboxMirror.SubAgentIdPrefixes do
      assert(body.contains(s"startsWith('$p')"), s"前端 isBgAgentId 缺前缀 '$p'（两侧表已漂移）")
    val jsPrefixes = "'([a-z]+-)'".r.findAllMatchIn(body).map(_.group(1)).toList.distinct
    assertEquals(
      jsPrefixes.sorted,
      InjectedInboxMirror.SubAgentIdPrefixes.sorted,
      "前端 isBgAgentId 前缀集与后端 SubAgentIdPrefixes 不一致（禁单侧扩面）"
    )
  }

  test("③ -2 单点收口：注入行唯一发射点仍在，调用点零改（含 idle 窗载体腿），镜像腿挂在发射点内") {
    // re-pin（外部注入统一通道批 2026-11-05）：帧组装 + 落盘 + 广播三面**整体迁入**
    // `nebflow/core/InjectionChannel`（`"injected" -> true.asJson` 的单锤唯一写者随迁）。
    // 判据语义不变：全仓只有**一处**组装注入帧、只有**一处**发射点。故此处改判
    // 「AgentActor 内 0 命中 ∧ InjectionChannel 内恰 1 命中」。
    assertEquals(
      "\"injected\" -> true.asJson".r.findAllMatchIn(agentActor).size,
      0,
      "AgentActor 内又出现 `\"injected\" -> true.asJson` —— 注入帧出现第二个写者（单点在 InjectionChannel）"
    )
    assertEquals(
      "\"injected\" -> true.asJson".r.findAllMatchIn(injectionChannel).size,
      1,
      "InjectionChannel 内 `\"injected\" -> true.asJson` 不再单命中 —— 注入帧写者漂移"
    )
    // re-pin（2026-09-25 收尾族迁移）：finishTurnCont 的 2 处调用随实现迁至
    // AgentFinishTurn.scala，计数改为 AgentActor + AgentFinishTurn 两文件聚合
    // （合计仍 12 = 11 处调用 + 1 处 def，调用点文本逐字未动）；def 前缀随
    // private → private[agent] 放宽同步改写，def 本体仍留驻 AgentActor。
    // re-pin（2026-09-25 冻结域迁移）：frozen 的 SkillActivate 唤醒分支 1 处调用
    // 随实现迁至 AgentFrozen.scala，聚合再扩该文件（合计仍 12 = 11 处调用 +
    // 1 处 def，调用点文本逐字未动）。
    // re-pin（2026-09-25 idle 域迁移）：idle 行为的 3 处调用（UserInput 注入
    // 判源 / SkillActivate / ExternalEvent）随实现迁至 AgentIdle.scala，聚合
    // 再扩该文件（合计仍 12 = 11 处调用 + 1 处 def，调用点文本逐字未动）。
    // re-pin（2026-09-25 processing 域迁移）：processing 行为的 3 处调用
    // （recoverable-abort 注入 / tools-complete 注入 / external-event 气泡）
    // 随实现迁至 AgentProcessing.scala，聚合再扩该文件（合计仍 12 = 11 处
    // 调用 + 1 处 def，调用点文本逐字未动）。
    // re-pin (w3-r4 rework, 2026-09-30): the idle window-carrier expansion leg
    // (notifypack, 03724bd1d 2026-09-24) added a 12th CALL SITE inside the idle
    // branch of AgentActor. That commit raised the tree-wide call-site count
    // 11 -> 12. The pin below is therefore re-stated as settlement:
    //   call sites = 12 (11 pinned by b32fbdee5 + 1 from the idle window leg),
    //   plus 1 `def` = 13 occurrences tree-wide.
    // The 12 constant was never re-synced after 03724bd1d (stale on every rev
    // from that commit on, including pre-W1 main); the 2026-09-25 domain moves
    // preserved the call sites verbatim and merely re-homed them across the
    // five files below.
    // re-pin（revive-mech 批 2026-10-25，对现 main 重钉）：13 钉在 main 已漂移
    // ——2474349c6（投递屏障扣留回执缺陷直修批）等已并批新增 2 个调用点（现值
    // 15 = 14 调用 + 1 def：AgentActor 5 / AgentFinishTurn 2 / AgentFrozen 1 /
    // AgentIdle 4 / AgentProcessing 3），钉值未随批重同步（main 裸跑同红）。
    // 本批（b73c3e73 复活）零调用点改动——两值同为 15，纯基线重钉非放宽。
    // re-pin（2026-10-30 存量红清欠批，对现 main 重钉）：15 钉又漂移 ——
    // 90a9d7b42（台账 #939 Mail 注入时机提前到 ToolsComplete 边界，2026-10-26）
    // 在 AgentProcessing.scala 新增 1 调用点；d5ba67e59（回执补投静默化批，
    // 2026-10-29）整体退役 AgentActor.emitForceDrainVisibility 摘除其 2 个调用点。
    // 两批均为已落 main 的合法行为批 ⇒ 现值 14 = 13 调用 + 1 def
    // （AgentActor 3 / AgentFinishTurn 2 / AgentFrozen 1 / AgentIdle 4 /
    // AgentProcessing 4），纯基线重钉非放宽；镜像腿单点收口语义（下发射点内、
    // wsSend 之后、rootSessionId 解析）不变。
    // re-pin（外部注入统一通道批 2026-11-05，对现 HEAD 重钉）：14 钉在本分支 HEAD
    // **改前已红**（纯存量漂移，非本批引入）——实测 HEAD 逐文件计数为
    // AgentActor 3 / AgentFinishTurn 3 / AgentFrozen 1 / AgentIdle 4 /
    // AgentProcessing 5 = 16（16 = 15 调用 + 1 def）。本批**零调用点增删**
    // （只加了一个缺省参数 `dedup`，不改 `emitInjectedUserEvent(` 的出现面）
    // ⇒ 改前改后同为 16，纯基线重钉非放宽。
    // 72d7cde20 added held-receipt and background-ledger replay visibility through
    // the same emitter; neither call is introduced by the hermetic test merge.
    // Pin each baseline call surface separately so additions and removals cannot cancel out.
    // re-pin（本批 2026-12-01 对现 HEAD 复核）：本批（Mail 根收件串显修复）零调用点
    // 增删——只改镜像腿注释与 [[InjectedInboxMirror]] 内部（缺省关＋标记副本），
    // `emitInjectedUserEvent(` 出现面不改 ⇒ 各文件计数与上一钉相同，纯复核非放宽。
    val expectedOccurrences = List(
      ("AgentActor", agentActor, 5),
      ("AgentFinishTurn", agentFinishTurn, 2),
      ("AgentFrozen", agentFrozen, 1),
      ("AgentIdle", agentIdle, 4),
      ("AgentProcessing", agentProcessing, 4)
    )
    expectedOccurrences.foreach { case (name, source, expected) =>
      assertEquals(
        "emitInjectedUserEvent\\s*\\(".r.findAllMatchIn(source).size,
        expected,
        s"$name injection call surface drifted from the verified baseline"
      )
    }
    val emitStart = agentActor.indexOf("private[agent] def emitInjectedUserEvent(")
    val applyStart = agentActor.indexOf("\n  def apply(", emitStart)
    assert(emitStart > 0 && applyStart > emitStart, "发射点边界定位失败")
    val emitBody = agentActor.substring(emitStart, applyStart)
    assert(
      emitBody.contains("InjectedInboxMirror.mirror("),
      "镜像腿未挂在唯一发射点内 —— 11 处调用点的镜像扩展落点漂移"
    )
    assert(
      emitBody.contains("ctx.forkTurn(deliver.flatMap {") &&
        emitBody.contains("case InjectionChannel.Outcome.Collapsed => IO.unit") &&
        emitBody.contains("case InjectionChannel.Outcome.Failed(true, _) => IO.unit") &&
        emitBody.contains("case _ => inboxMirror"),
      "镜像须在投递结果之后运行，折叠或落盘失败时不得镜像"
    )
    assert(
      emitBody.contains("reg.iterator.map((s, rec) => (s, rec.rootSessionId))"),
      "镜像目标解析未走注册表 parent 链（rootSessionId）"
    )
  }

  test("③ -3 禁越面：镜像件零 WS 帧、零 agent 投递、零注入文案/生成面改动") {
    val mirrorCode = codeOf(mirrorSrc)
    for banned <- List("wsSend", "wsHub", "broadcast", "AgentCommand", "ImmediateInput", "UserInput") do
      assertEquals(
        mirrorCode.contains(banned),
        false,
        s"镜像件代码面出现 '$banned' —— 越出「只落会话流」面（禁 WS 帧 / 禁投 agent）"
      )
    assert(mirrorCode.contains("UiMessage.User"), "镜像行类型漂移（禁新造行类型）")
    assert(mirrorCode.contains("append"), "镜像件未走既有落盘入口 append（禁新造写面）")
    // 裁定 A：标记副本收口在镜像件内（唯一写点）——标记构造面必须出现在镜像件
    // 代码面（若漂移到发射点/别处即为第二写者）。
    assert(mirrorCode.contains("mirrorOf = Some(emitterSid)"), "镜像标记构造面漂移（必须收口在 mirror 内）")
    assert(mirrorCode.contains(s"""Some(Marker)"""), "镜像种类标记未走 Marker 常量")
    // 既有注入文案面 tripwire：header 帧字段与前端 source 标签表语义未动
    // （外部注入统一通道批 2026-11-05：header 帧键的组装面随单点迁入
    // InjectionChannel.frame —— 判据从「在 AgentActor 内」改为「在唯一帧组装点内」，
    // 且 AgentActor 不得残留第二份）。
    assert(
      injectionChannel.contains("""Json.obj("header" -> h.asJson)"""),
      "header 帧字段被改动（InjectionChannel.frame 是唯一组装点）"
    )
    assert(
      !agentActor.contains("""Json.obj("header" -> h.asJson)"""),
      "AgentActor 又出现第二份 header 帧组装 —— 帧组装必须单点"
    )
    assert(injectedRowsJs.contains("mail: 'Mail'"), "前端 source 标签表被改动 —— 渲染侧零改是本批硬边界")
  }

  test("③ -4 前端标记面（裁定 A）：builder 读 mirror 键渲染镜像标签；两处历史恢复腿透传") {
    assert(
      injectedRowsJs.contains("appendMirrorBadge(label, mirrorOf, mirror)"),
      "builder 未接线镜像标签（裁定 A 标记面漂移）"
    )
    assert(injectedRowsJs.contains("mirror-badge"), "镜像标签 CSS 类漂移")
    assert(injectedRowsJs.contains("mirrorBadge.rootInbox"), "镜像标签 i18n 键漂移")
    // 历史恢复腿（缓存恢复 + 后端分页）各一处透传 `m.mirrorOf, m.mirror`。
    assertEquals(
      "m\\.mirrorOf, m\\.mirror\\)".r.findAllMatchIn(persistenceJs).size,
      2,
      "历史恢复腿镜像标记透传面漂移（必须恰两处：缓存恢复 + 后端分页）"
    )
  }
end SubAgentInboxMirrorSpec
