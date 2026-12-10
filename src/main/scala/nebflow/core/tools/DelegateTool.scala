package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.actor.*
import nebflow.agent.*
import nebflow.core.AgentRuntimePort
import nebflow.core.delegate.*
import nebflow.core.executor.ExecutorRegistry
import nebflow.core.node.NodeRunner
import nebflow.core.project.*
import nebflow.shared.*
import nebflow.shared.project.{ProjectBinding, TargetEnvironment}

/**
 * DelegateTool —— Nebula 唯一的派发入口（unified-delegate 批 2026-10-03）。
 *
 * 大改后的形态（作者令）：**只填 `task` 与 `project`（选填）**——
 *   - 执行器 = 主 agent 动态选择（external-executors 批 #1225，S14 运行时半）：
 *     可选 `executor` 参数为唯一显式选择输入，缺省 = 内置执行器（[[ExecutorRegistry.DefaultId]]）；可用集 =
 *     [[ExecutorRegistry]] 检测面（GET /api/executors 快照）；不可用的显式
 *     选择 = 显式报错——不静默回落。
 *   - 工作目录 = `project` 挂载项目的 workspace；缺省 = 默认工作目录
 *     `<dataRoot>/general/`（首次派发现建）。
 *   - 台账 = 每次派发在 TaskLedger 落一条（task #N 随回执返回，地址面与
 *     任务列表共用这个号码）。
 *   - 地址 = `delegate:<id>`（[[DelegateRegistry]] 持久记录）——Mail 续聊、
 *     AgentControl 地址列、任务列表的唯一地址形态。旧 `kernel:<id>` 面
 *     由 MailTool 侧 tombstone（同一批）。
 *
 * 语义保留：后台一次性执行、结果以 `source="delegate"` 系统消息回投父会话、
 * BackoffSupervisor 拥有崩溃重启与 3600s 预算（DelegateBudget）、无并发上限
 * （2026-09-26 作者裁定，退休注释保留在 spawnBackground）。
 */
object DelegateTool extends Tool:
  private val logger = NebflowLogger(getClass)

  /** 内置执行器 spawn 的 agent 定义名（builtin-merge 批：kernel+general ⇒ [[BuiltinAgents.ExecutorName]]）。 */
  val KernelAgentName = nebflow.core.entity.BuiltinAgents.ExecutorName

  /** 默认工作目录名（`project` 缺省时的工作座位）。 */
  val DefaultWorkspaceName = "general"

  /** Sub-agent 深度上限（与 `AgentCore.MaxDepth` 同值；执行会话是叶子）。 */
  val MaxDepth: Int = 5

  /**
   * brief 终态语义行（提示词来源拆分批 2026-10-08 上提为公开常量——上提只为
   * 判据门可钉：`PromptFaceSplitSpec` 断言本行 = delegate 终态语义且模型可见面
   * 零申报工具指令）。终态申报工具通道退役（T2 批）后本行钉的是**纯文本语义**：
   * 回合结束 = 完成事件，交付 = 末条正文本体。
   * S7/S8「node 同款提醒（防忘记交付）」的最小形态——delegate 常为单 turn 会话，
   * 提醒落在 brief 而非中途 ladder；blocked 类别已随结构化通道退役——做不成
   * 的腿照常收尾，阻塞事实写进终稿正文。
   */
  val BriefReportLine: String =
    """[report] For implementation tasks, reconnaissance and a decision are intermediate steps: continue the authorized implementation and checks, and map each acceptance criterion to its artifact and verification before ending. Your final assistant text IS the deliverable: end the task by writing the work result as your final text — self-contained, the work result first, verification evidence included. Commit changes on your branch before wrapping up when the task produces them. If the task could not be completed, say the blocker plainly in the same final text — there is no separate blocked channel. Your identity and workspace remain open for Mail after this round. Once your branch passes full green verification, merge it promptly into the local baseline branch (`feat/base` or the project's local integration line) by default unless the task specifies otherwise, and state plainly what landed or sits on which branch. Do not push, publish, tag, promote to `main`/release lines, or restart production services without explicit author approval. Wrapping up while your own scope still has nonterminal nodes is refused by the engine: finish or cancel them first."""

  /**
   * D12-b reset 警示行（delegate reset 零闸治理，作者裁定 2026-10-23）：就地腿
   * delegate 与根会话/人/其他会话共享检出区座位，任意一方一条 reset 系命令即
   * 清掉**未持久化**的进行中工作（auto-all 顶档下危险命令清单是死信——闸面
   * 不拦，只审计 + 本警示行，消灭「无人知晓」）。brief 头部位形：工作座行之后、
   * [[BriefReportLine]] 之前——单 turn 会话的第一屏即见（[[assembleBrief]]
   * 布局钉由 spec 承重）。
   */
  val ResetHazardLine: String =
    "[reset hazard] This checkout is shared with other live sessions (root, other delegates) — any party's `git reset --hard` / `checkout .` / `clean -f` / `branch -D` instantly discards every session's unpersisted in-progress work here (each one is written to the audit log). Work already committed or otherwise persisted to disk is unaffected. Never run reset-family commands in this workspace."

  val name = "Delegate"

  // 模型可见文案。语义 = 「executor 由主 agent 动态选择；参数缺省 ⇒
  // `executor.default` 的配置默认（未配置 ⇒ 内置执行器）」。
  val description =
    """Delegate a task to a background executor (built-in internal executor by default, or an installed external CLI). Runs asynchronously and delivers its result back to your session as a system message when finished.

**Parameters:**
- `task` (required): self-contained brief — goal, constraints, absolute paths, exact commands/limits, and acceptance criteria. The executor starts with a clean context.
- `name` (optional): short batch name (at most 12 characters) shown at the front of its row in the background-agents panel. Longer values are clamped to 12 characters.
- `project` (optional): mounted project name; runs in that project's workspace (omit for default general workspace).
- `executor` (optional): executor id from your "Available executors" section (omit for `executor.default` / internal executor). Unavailable id fails explicitly with no fallback.
- `mode` (optional): `kernel` (default when omitted — minimal single-session executor, no orchestration tools) or `dispatcher` (chain-orchestrating dispatcher using ChainWrite/NodeEdit). `auto` is rejected explicitly. Lifetime property — changing mode requires re-dispatch.
- `attachments` (optional): array of up to 9 absolute local file paths, each ≤ 1 GiB (1,073,741,824 bytes); exceeding limits or invalid paths fails the whole dispatch with an EXPLICIT error. Accepted files are copied to `<dataRoot>/delegate-attachments/<taskId>/` with sha256 verified (originals are never moved or deleted) and listed in an appended `[附件清单 · attachments manifest]` for the delegate to `Read` (images ≤ 10 MiB are vision-ready). Cross-device projects receive chunked sha256-verified copies under `<device workspace>/.nebflow/attachments/<taskId>/` (all-or-nothing).

**Worktree & Continuation:** the engine allocates no worktrees — delegates run in the dispatch workspace and manage their own `git worktree`/branch if needed. The ACK returns `task #N` and continuation address `delegate:<id>`; send follow-ups via `Mail(address="delegate:<id>", message=...)` instead of starting a second Delegate.

**Rules:**
- Do not duplicate the delegate's work; the ACK is not the result.
- Knowledge docs (designs, audits, research) land in `<dataRoot>/projects/<project>/.stand/docs/` (Obsidian frontmatter + ≥1 wikilink; validate via `check_wiki_docs.py --project <project>`).
- **Limits:** No hard concurrency limit — in-flight delegates run concurrently.
- **Safety:** Protect running instances by PID/port/data root; never use `pkill -f java`, `killall java`, or `pkill sbt`. For isolated instances you created, record PID, run `kill -TERM <pid>`, verify the PID is gone and the port has no listener (escalate to `kill -KILL <pid>` if needed), and retain verification output. Guarded restart (`~/.stand/bin/stand-restart.sh --canary` with compile/canary/idle checks intact; idle checks are not a guarantee; never `--hot`, `--force`, or `--no-compile`) requires explicit user authorization and higher-priority runtime/tool permission; otherwise ask the user to run it manually."""

  def inputSchema = JsonObject.fromIterable(
    List(
      "type" -> "object".asJson,
      "properties" -> io.circe.Json.obj(
        "task" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Self-contained task brief: goal, constraints, absolute paths, exact commands/limits, what \"done\" looks like. The executor starts with a clean context and no conversation history.".asJson
        ),
        "name" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "maxLength" -> 12.asJson,
          "description" -> "Optional short batch name (≤12 chars) summarizing this dispatch in a glance — shown at the front of the batch's row in the background-agents panel so batches are distinguishable at a glance (e.g. \"液体玻璃批\"). Omit to fall back to the truncated task title; longer values are clamped to 12 characters.".asJson
        ),
        "project" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Optional mounted project name — the task runs in that project's workspace. Omit for the default general workspace.".asJson
        ),
        "executor" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Optional executor id — you pick dynamically per task (see the \"Available executors\" section). Omit for the configured default executor (`executor.default`); when unset or unusable, the built-in internal executor is used. An unavailable id fails explicitly; there is no silent fallback.".asJson
        ),
        "mode" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "enum" -> DualModeConfig.ModeWords.asJson,
          "description" -> "Optional execution form — YOU pick it from the task context; no allocator and no model call decides it. \"kernel\" (the default when omitted) = minimal single-session executor (no orchestration tools); \"dispatcher\" = chain-orchestrating dispatcher (composes a per-delegate flow map via ChainWrite/NodeEdit, gets zero plugins itself, and its chain nodes work inside the dispatcher's seat). Omit it and the mode is deterministically \"kernel\". \"auto\" is rejected explicitly — the mode allocator has been removed; pass kernel or dispatcher directly. Mode is a spawn-time lifetime property — changing it means re-dispatch.".asJson
        ),
        "attachments" -> io.circe.Json.obj(
          "type" -> "array".asJson,
          "items" -> io.circe.Json.obj("type" -> "string".asJson),
          "maxItems" -> nebflow.shared.AttachContract.MaxAttachmentsPerMessage.asJson,
          "description" -> ("Optional array of ABSOLUTE paths of files on this machine to hand the delegate (e.g. the images the " +
            "author gave you) — the delegate reads them from disk; their bytes never enter YOUR context either. " +
            s"Limits: at most ${nebflow.shared.AttachContract.MaxAttachmentsPerMessage} files, each up to " +
            s"${nebflow.shared.AttachContract.MaxFileBytesLabel} — exceeding either is an explicit error, never a silent " +
            "truncation. Validated at dispatch time: a relative path / missing path / non-regular file / unreadable file / " +
            "over-limit file FAILS the whole dispatch and names the path (nothing is spawned). Each accepted file is copied to " +
            "a stable per-dispatch directory (<dataRoot>/delegate-attachments/<taskId>/) with sha256 verified against the " +
            "original; the original is only read, " +
            "never moved or deleted. A \"[附件清单 · attachments manifest]\" paragraph is appended at the END of the brief " +
            "(per file: copy path + original path + MIME + image flag + bytes + sha256; hand-written paths in `task` stay " +
            "verbatim). Images are visible to the delegate through Read (vision-ready); an image above the 10 MiB Read cap is " +
            "refused explicitly and the manifest says so. A project that executes on another device is DELIVERED, not refused: " +
            "the files are pushed to that device in verified chunks (the device re-computes each chunk digest and the " +
            "whole-file sha256 — both must match the original) into <device workspace>/.nebflow/attachments/<taskId>/, and the " +
            "manifest lists those DEVICE absolute paths (the local path stays as provenance only). Device offline / refused / " +
            "disk full / digest mismatch / engine too old = the WHOLE dispatch fails and names the file and the reason — never " +
            "a silent 'path in the brief'.").asJson
        )
      ),
      "required" -> io.circe.Json.arr("task".asJson)
    )
  )

  /** UI 标签 = 任务首行清洗 markdown 符号后截断（schema 已无 description 参数）。 */
  private[tools] def labelOf(task: String): String =
    task.linesIterator
      .map(DelegateRegistry.cleanHeading)
      .find(_.nonEmpty)
      .getOrElse("delegate") match
      case s if s.length > 60 => s.take(57) + "..."
      case s => s

  /**
   * 批次短名解析（后台任务面板层级/命名/版式批 2026-10-31 · 作者令②）：Delegate
   * 工具 `name` 参数——≤12 字的扫读名（面板 delegate 组头行首显示）。trim 后空 =
   * None（回落既有标题截断显示）；超 12 字钳位截断（schema maxLength 是模型面约束，
   * 引擎侧再钳一次——REST/旧调用面可能绕开 schema）。
   */
  private[tools] def shortNameOf(input: JsonObject): Option[String] =
    input("name")
      .flatMap(_.asString)
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(n => if n.length > DelegateRegistry.ShortNameMaxChars then n.take(DelegateRegistry.ShortNameMaxChars) else n)

  /**
   * delegate brief 装配单点（sleep-poll 禁令批 C 段抽纯函数——spec 判红锚）。
   * 布局：工作座行（+ 绑定行）→ reset 警示行（D12-b）→ 终态语义行
   * （[[BriefReportLine]]）→ 交付落点纪律行（[[Defaults.DeliveryLandingLine]]，
   * worktree/tmp 落点批 2026-11-19）→ 等待纪律铁律（[[Defaults.NoSleepPollRule]]）→
   * 插件能力查询行（[[Defaults.PluginDiscoveryLine]]，stand-plugins 批）→
   * output 块纪律行（[[Defaults.OutputBlockRule]]，作者令 2026-10-31）→
   * 空行 → 任务全文（→ 插件注入块）。
   * 铁律置于任务正文之前：单 turn 会话的第一屏即见（747cd36a 形态的启动面
   * 防线——与其在长轮询后靠 LoopGuard 兜底，不如开局立规）。
   *
   * report 块可见性批（2026-11-20）：旧的 `outputBlock.enabled` 总闸**整体退役**
   * （设计稿 proposal 逐字：the kill switch is retired rather than allowing a
   * full-text leak）——纪律行**恒注入**，不再有闸态分支（原来那个
   * `includeOutputRule=false` 口子在生产侧从无调用点，只服务离线两态 spec）。
   */
  private[tools] def assembleBrief(
    workspaceLine: String,
    bindingLine: Option[String],
    task: String,
    injectedBlock: String,
    /** 双模式批：dispatcher 腿编排纪律段（None = brief 逐字节不变——spec 判红锚）。 */
    dispatcherDiscipline: Option[String] = None,
    /**
     * 附件清单段（附件传输批 2026-11-05）：非空 ⇒ 追加在 **brief 末尾**（插件注入块
     * 之后）——固定段落，与作者手写的 `task` 正文**结构可分**（作者写在正文里的路径
     * 逐字保留，本段只追加不改写）。空串 = 本次未带附件 ⇒ brief 逐字节不变。
     */
    attachmentSection: String = "",
    reportLine: String = BriefReportLine
  ): String =
    val outputRuleBlock = s"\n${Defaults.OutputBlockRule}"
    val attachmentBlock = if attachmentSection.isEmpty then "" else s"\n\n$attachmentSection"
    s"""$workspaceLine${bindingLine.map(l => s"\n$l").getOrElse("")}
${ResetHazardLine}
${nebflow.prompts.PromptCatalog.Shared.WorktreeDiscipline}
${reportLine}

${Defaults.DeliveryLandingLine}

${Defaults.NoSleepPollRule}

${Defaults.PluginDiscoveryLine}${outputRuleBlock}${dispatcherDiscipline.map(l => s"\n\n$l").getOrElse("")}

$task${if injectedBlock.isEmpty then "" else s"\n\n$injectedBlock"}$attachmentBlock"""

  end assembleBrief

  /**
   * Dispatcher-only brief section overriding the shared executor framing.
   * Blocking reconnaissance with foreground shell lookups uses Subagent; task execution still uses
   * chain nodes. The section also defines chain composition, result collection
   * and shared-workspace ordering without changing the legacy project dispatcher.
   */
  val DispatcherDisciplineLine: String =
    """Dispatcher mode: pure orchestration (this section overrides the executor framing of your seat)
You orchestrate a chain; you never execute it yourself. In this mode the executor tier of your seat is OFF: the seat prompt's "simple work → you do it yourself" reads as "simple work → a one-node chain" here, and any Write/Edit/Bash call that performs task work is a mode violation, not a shortcut — your own calls only read the map, the files and git facts.

Reconnaissance: use Subagent for blocking lookups and analysis, including foreground shell-backed reconnaissance, that inform your orchestration. Give it a self-contained question; it has only Read/Glob/Grep/WebSearch/WebFetch/Bash, and its findings return as this tool call's result. Bash uses the normal execution and permission pipeline, not a read-only sandbox. Reconnaissance is role policy; no separate Write/Edit, messaging or recursive agent tools are granted. It must finish shell work and include its result before answering, without starting background work. Use chain nodes for task execution, not Subagent.

Decompose: one node = the smallest unit one agent can finish in one session; every node task is SELF-CONTAINED (goal + constraints + acceptance — a node sees only its own task text, none of your context). Size the topology to the work: reconnaissance may use Subagent; implementation and other task execution use chain nodes; a micro change = one node that implements, self-verifies and lands; multi-part work = parallel legs feeding a verify step before anything lands.

Dispatch: compose the ENTIRE chain in ONE ChainWrite call — multi-node complex chains included; never assemble a chain node-by-node through repeated NodeEdit calls (NodeEdit is for refining an existing chain's edges and parameters, not for building it). Never name plugins and never pass a plugins key: node plugins are allocated automatically per-node from each node's task at chain registration, so the [plugin discovery] line above is query-only for you — you never declare plugins. Judgment is verdict-driven: a step needing judgment gets a verifier node with a (fail)<worker>:loop back edge — never re-run blind, and never rule "done" yourself (no self-declared-goal loops).

Collect: end-node results are delivered back to this session as completion notifications — never poll. On arrival synthesize across nodes: name contradictions, keep the evidence (paths + facts), and make your final text the conclusion-first dispatch summary the parent session reads — not a node transcript.

Advance: the chain's nodes run in THIS session's workspace by default (that is sharing, not nesting); a node follows the target repository's branch and commit rules and the branch named in its task, and when its task needs an isolated checkout it creates and manages its own branch/worktree with git. Order tasks whose file writes may overlap through `deps` (serialize them); only write-disjoint tasks may run in parallel. On a node failure or a supplement order: inventory the in-flight chain first (NodeList), then dispose of every affected node explicitly — a correction rides Mail(node:<id>) / NodeEdit / NodeCancel, and state is read with NodeList — the repair is a chain edit, never your own hands."""

  def summarize(input: JsonObject): String =
    s"Delegate(${labelOf(input("task").flatMap(_.asString).getOrElse(""))})"

  def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 200 then result.take(197) + "..." else result

  private def routeWsSend(
    wsSend: Option[io.circe.Json => IO[Unit]],
    parentSessionId: Option[String],
    subagentId: String,
    /**
     * 批次短名（面板命名批 2026-10-31）：随 agentStart 注入 delegateName——live 行
     *  即时拿到短名，不等快照回填；None = 无名旧形态逐字。
     */
    delegateName: Option[String] = None
  ): io.circe.Json => IO[Unit] =
    val base = wsSend.getOrElse((_: io.circe.Json) => IO.unit)
    parentSessionId match
      case Some(sid) =>
        json =>
          json.asObject match
            case Some(obj) =>
              // 面板树批（2026-10-29 ①）：agentStart（面板入口帧）注入
              // parentSessionId——前端按它把本子会话缩进挂到父 delegate 行下
              // （快照面 activeAgentEntryJson.parentSessionId 同契约）。仅
              // agentStart 注入：流事件族零载荷膨胀（routeSubagentWsSend 的
              // project/taskId 注入判据同律）。
              val isStart = obj("type").exists(_.asString.contains("agentStart"))
              val withParent =
                if !isStart || obj.contains("parentSessionId") then obj
                else obj.add("parentSessionId", sid.asJson)
              // 面板命名批：同判据注入 delegateName（短名 live 面）。
              val withName =
                if !isStart || delegateName.isEmpty || withParent.contains("delegateName") then withParent
                else withParent.add("delegateName", delegateName.get.asJson)
              // name/address 批（2026-11-05）：agentStart 同判据注入 mailAddress——live
              // 行即时拿到可复制地址，不等快照回填（形态由 MailAddress 单点推导，与快照
              // face / AgentControl list 逐字同源）。只在「有短名 = 本派发路径确为 Delegate
              // 批次」时注入：subtask-/legacy 腿不该被贴上 delegate: 地址。
              val withAddr =
                if !isStart || delegateName.isEmpty || withName.contains("mailAddress") then withName
                else
                  nebflow.core.delegate.MailAddress.of(AgentKind.Delegate, subagentId) match
                    case Some(addr) => withName.add("mailAddress", addr.asJson)
                    case None => withName
              val builder = withAddr.add("rootSessionId", sid.asJson).add("sessionId", sid.asJson)
              val finalObj =
                if obj.contains("nodeSessionId") then builder
                else builder.add("nodeSessionId", subagentId.asJson)
              base(Json.fromJsonObject(finalObj))
            case None => base(json)
      case None =>
        json =>
          json.asObject match
            case Some(obj) => base(Json.fromJsonObject(obj.add("nodeSessionId", subagentId.asJson)))
            case None => base(json)
    end match
  end routeWsSend

  /** 供 BlockingSubagent 复用的路由包装（nodeSessionId 戳 + 根会话索引）。 */
  /**
   * 监督链自动恢复批（2026-10-22）：boot 复活腿（DelegateRevival）同款路由——
   * 可见域从 tools 放宽到本工程（复活腿在 agent 层，路由单点不二写）。
   */
  private[nebflow] def routeWsSendFor(
    subagentId: String,
    parentSessionId: Option[String],
    wsSend: Option[io.circe.Json => IO[Unit]]
  ): io.circe.Json => IO[Unit] = routeWsSend(wsSend, parentSessionId, subagentId)

  /**
   * 工作座位解析（v2.1 §A.3 路由语义，2026-10-09 实施批）：
   *
   *   - `Local`：本机座位——project 缺省（默认 general 目录）或 origin 缺省/self
   *     的挂载项目。**存量语义逐字节**（同一路径、同一 makeDir、同一错误）。
   *   - `RemoteRoute`：project 的 `origin.device` 绑在对端设备 ⇒ 本地 workspace
   *     解析**替换为路由判定**——派活投递给 origin 设备（DeviceExecutor 语义，
   *     [[nebflow.core.delegate.DeviceDelegate.dispatch]]）。模型面零新参数零新
   *     概念（project 名即派生事实，§A.2 理由 1-3）。
   *
   * 挂载项目仍走 [[ProjectRuntimeRegistry.get]]（现行单点）；**remote-origin 项目
   * 不在 host 挂载**（挂载面拒绝——G.12 路径错觉防护），故远端路由的解析顺序 =
   * 运行时注册表 miss ⇒ 项目注册表现读（ProjectStore.load）命中 remote-origin
   * 定义 ⇒ 路由。**未挂载的本机项目仍 = DELEGATE_PROJECT_UNMOUNTED 显式错误不变**
   * （验收 #3）。origin 设备离线/未知 ⇒ `DELEGATE_DEVICE_OFFLINE` 显式失败并列
   * 在线设备，**绝不静默落 host**（G.12）。
   */
  private[tools] sealed trait WorkspaceResolution

  private[tools] object WorkspaceResolution:

    /**
     * 本机座位：workspace（**引擎侧本机座位**——设备项目 = 本机 brain 根）+ 挂载
     * 项目名（缺省派发 = None）+ 会话默认设备上下文（跨设备批 2026-10-25：设备
     * 项目 = (设备, 设备盘 workspace)，六件工具默认路由设备；本机项目 None）。
     */
    final case class Local(
      workspace: String,
      project: Option[String],
      sessionDevice: Option[String] = None,
      sessionDeviceWorkspace: Option[String] = None,
      /**
       * **项目绑定**（delegate 项目绑定 + S1 批，2026-11-29）：解析并**校验**后的
       * 「项目 × 设备 × 该设备上的项目根」。Some = 本会话的工具默认目标由绑定授权
       * （fleet 强制门被满足、默认 cwd = 项目根、环境提示取目标设备实测值）；
       * None = 一般 workspace 派发（无项目 ⇒ 无绑定 ⇒ 旧门逐字不变）。
       */
      binding: Option[nebflow.shared.project.ProjectBinding] = None
    ) extends WorkspaceResolution

    /**
     * 远端路由：origin 设备 + 项目名 + origin 盘 workspace（对端本地直达零取件）。
     * 跨设备批后服务面收窄 = **未挂载**的 remote-origin 定义（DeviceDelegate 整会话
     * 派设备——hook 保留）；已挂载设备项目走 Local（挂载语义，大脑在引擎侧）。
     */
    final case class RemoteRoute(peer: PeerInfo, deviceName: String, project: String, workspace: String)
        extends WorkspaceResolution
  end WorkspaceResolution

  private[tools] def resolveWorkspace(
    project: Option[String],
    ctx: ToolContext
  ): IO[Either[ToolError, WorkspaceResolution]] =
    project match
      case None =>
        IO.blocking {
          val ws = PathUtil.dataRoot / DefaultWorkspaceName
          os.makeDir.all(ws)
          Right(WorkspaceResolution.Local(ws.toString, None))
        }.handleErrorWith(e => IO.pure(Left(ToolError(s"Delegate: default workspace unavailable: ${e.getMessage}"))))
      case Some(name) =>
        // 本机设备身份（deviceName, platform）——绑定的「本机」一栏与自指判定用；
        // 名册不可用 = 空表（绑定仍成立，只是设备名留空/按 info 降级）。
        def localIdentity: IO[Option[(String, String)]] =
          ctx.sharedResources.flatMap(_.neblinkService) match
            case None => IO.pure(None)
            case Some(neblink) =>
              neblink.identity.attempt.map(_.toOption.map(id => (id.deviceName, id.platform)))

        /** 目标设备环境事实（**实测/名册值**，绝不取宿主）——brief 环境行数据源。 */
        def environmentOf(deviceName: String, deviceId: String, platform: String): TargetEnvironment =
          val profile =
            try nebflow.core.tools.DeviceProfile.loadSyncSafe().get(deviceId)
            catch case _: Exception => None
          def field(k: String): String =
            profile.flatMap(_.fields.get(k)).map(_.value).filter(v => v.nonEmpty && v != "unknown").getOrElse("")
          TargetEnvironment(
            deviceName = deviceName,
            platform = platform,
            os = field("kernel"),
            shell =
              // 与 DeviceProfile 的名册渲染同形（`shell=bash <版本>`），空值不留「bash 」尾巴。
              val b = field("bash")
              if b.isEmpty then "" else if b.toLowerCase.startsWith("bash") then b else s"bash $b"
          )

        /** 本机（含「origin 就写成本机 deviceId」的自指形态）绑定：项目根本机可用即绑定。 */
        def localOf(
          rt: ProjectRuntime,
          projectRootOverride: Option[String] = None
        ): IO[Either[ToolError, WorkspaceResolution]] =
          val ws = os.Path(rt.project.workspace)
          IO.blocking(os.makeDir.all(ws)).attempt.flatMap {
            case Left(e) =>
              IO.pure(Left(ToolError(s"Delegate: project '$name' workspace unavailable: ${e.getMessage}")))
            case Right(_) =>
              localIdentity.map { ident =>
                val env = TargetEnvironment(
                  deviceName = ident.map(_._1).getOrElse(""),
                  platform = ident.map(_._2).getOrElse(sys.props.getOrElse("os.name", "")),
                  os = s"${sys.props.getOrElse("os.name", "")} ${sys.props.getOrElse("os.version", "")}".trim,
                  shell = "bash"
                )
                ProjectBinding
                  .local(name, env.deviceName, projectRootOverride.getOrElse(ws.toString), env)
                  .left
                  .map(err => ToolError(s"Delegate: ${err.render} (DELEGATE_PROJECT_BINDING_INVALID)"))
                  .map(b => WorkspaceResolution.Local(ws.toString, Some(name), binding = Some(b)))
              }
          }

        /** 设备显示名解析（deviceId → 名册现查；名册不可用 = 原样 id，防御一致）。 */
        def deviceNameOf(deviceId: String): IO[String] =
          ctx.sharedResources.flatMap(_.neblinkService) match
            case None => IO.pure(deviceId)
            case Some(neblink) =>
              neblink.peers.map(_.find(_.deviceId == deviceId).map(_.deviceName).getOrElse(deviceId))

        /**
         * **设备项目绑定腿**（2026-11-29）：解析并**校验**设备身份与该设备上的项目根。
         *   - 名册不可用（NebLink 未配置）= 无可判：按登记 id 构造绑定，投递面逐调用
         *     显式失败（不落宿主）；
         *   - origin 就是本机 deviceId ⇒ 本机绑定（项目根 = origin.path，真的在本机）；
         *   - 对端在线 ⇒ 设备绑定（路由目标 = 名册名，项目根 = origin.path，环境 = 实测）；
         *   - 对端不在名册 ⇒ **`DELEGATE_DEVICE_OFFLINE` 显式失败**（列在线设备），
         *     绝不静默落 host，也不「先派出去再说」——绑定失效必须当场可见。
         */
        def deviceBound(
          rt: ProjectRuntime,
          originDevice: String,
          originPath: String
        ): IO[Either[ToolError, WorkspaceResolution]] =
          val brainWs = nebflow.core.project.ProjectStore.brainWorkspace(rt.project)
          def build(
            deviceId: String,
            deviceName: String,
            platform: String,
            selfDevice: Boolean
          ): IO[Either[ToolError, WorkspaceResolution]] =
            val env = environmentOf(deviceName, deviceId, platform)
            val made =
              if selfDevice then ProjectBinding.local(name, deviceName, originPath, env)
              else ProjectBinding.forDevice(name, deviceId, deviceName, originPath, env)
            IO.pure(
              made.left
                .map(err => ToolError(s"Delegate: ${err.render} (DELEGATE_PROJECT_BINDING_INVALID)"))
                .map(b =>
                  WorkspaceResolution.Local(
                    brainWs,
                    Some(name),
                    sessionDevice = if selfDevice then None else Some(deviceName),
                    sessionDeviceWorkspace = if selfDevice then None else Some(originPath),
                    binding = Some(b)
                  )
                )
            )
          ctx.sharedResources.flatMap(_.neblinkService) match
            case None =>
              build(originDevice, originDevice, "", selfDevice = false)
            case Some(neblink) =>
              (neblink.identity.attempt, neblink.peers.attempt)
                .mapN { (self, peers) =>
                  val selfId = self.toOption.map(_.deviceId).getOrElse("")
                  if selfId.nonEmpty && selfId.equalsIgnoreCase(originDevice) then
                    build(
                      selfId,
                      self.toOption.map(_.deviceName).getOrElse(""),
                      self.toOption.map(_.platform).getOrElse(""),
                      selfDevice = true
                    )
                  else
                    peers.getOrElse(Nil).find(_.deviceId.equalsIgnoreCase(originDevice)) match
                      case Some(peer) => build(peer.deviceId, peer.deviceName, peer.platform, selfDevice = false)
                      case None =>
                        val online = peers.getOrElse(Nil).map(p => s"${p.deviceName}(${p.deviceId.take(8)})")
                        IO.pure(
                          Left(
                            ToolError(
                              s"Delegate: project '$name' is bound to device '$originDevice', which is not in the device " +
                                s"roster (offline / unpaired). Online devices: ${
                                    if online.isEmpty then "(none)" else online.mkString(", ")
                                  }. " +
                                "The delegate would have no reachable project root — no host fallback. (DELEGATE_DEVICE_OFFLINE)"
                            )
                          ): Either[ToolError, WorkspaceResolution]
                        )
                }
                .flatMap(identity)
        ProjectRuntimeRegistry.get(name).flatMap {
          case Some(rt) =>
            // 已挂载项目：
            //   - origin 缺省/self = 现状（本机座位 + makeDir）。
            //   - 绑对端（跨设备批 2026-10-25 语义收口）：**挂载语义** = 引擎侧大脑
            //     ——座位 = 本机 brain 根（[[ProjectStore.brainWorkspace]]，🔴 零
            //     makeDir：设备路径不是本机盘路径），会话默认设备上下文随座位（六件
            //     工具默认路由设备）。不再整会话派设备（那是未挂载 remote-origin 的
            //     DeviceDelegate 腿；挂载面已接管设备项目）。
            nebflow.core.project.ProjectStore.deviceOrigin(rt.project) match
              case None => localOf(rt)
              case Some(o) =>
                // 设备项目（含从旧主机迁移的项目）：解析并校验设备身份 + 该设备上的项目根
                // （项目绑定批 2026-11-29）。离线/未知 = 显式失败，不落宿主、不先派后错。
                deviceBound(rt, o.device, o.path)
            end match
          case None =>
            // 运行时注册表 miss：查注册表定义（remote-origin 项目不挂载的权威落点）。
            ProjectStore.load(name).flatMap {
              case None =>
                IO.pure(
                  Left(
                    ToolError(
                      s"Delegate: project '$name' is not mounted — check the exact name (mounted projects list: TaskInfo / project panel). (DELEGATE_PROJECT_UNMOUNTED)"
                    )
                  )
                )
              case Some(pd) =>
                nebflow.core.project.ProjectStore.deviceOrigin(pd) match
                  case Some(o) =>
                    // remote-origin 定义（未挂载是**预期形态**）→ 派生路由（非 UNMOUNTED）。
                    routeRemote(o.device, name, o.path, ctx)
                  case None =>
                    // 本机定义但未挂载：现行显式错误**逐字不变**。
                    IO.pure(
                      Left(
                        ToolError(
                          s"Delegate: project '$name' is not mounted — check the exact name (mounted projects list: TaskInfo / project panel). (DELEGATE_PROJECT_UNMOUNTED)"
                        )
                      )
                    )
            }
        }
    end match
  end resolveWorkspace

  /**
   * 路由判定腿：origin 设备解析（精确 deviceId 优先 → 名册解析单点）。
   * 离线/未知 = `DELEGATE_DEVICE_OFFLINE` 显式失败（G.12：列在线设备，绝不静默落
   * host——静默回落会制造「以为在 D 的 workspace 跑、实际在 host 跑」的路径错觉）。
   * NebLink 未配置 = 同类显式失败（无设备网络 = 无路由标的）。
   */
  private def routeRemote(
    device: String,
    projectName: String,
    workspace: String,
    ctx: ToolContext
  ): IO[Either[ToolError, WorkspaceResolution]] =
    ctx.sharedResources.flatMap(_.neblinkService) match
      case None =>
        IO.pure(
          Left(
            ToolError(
              s"Delegate: project '$projectName' is bound to device '$device' but NebLink is not configured on this host — " +
                "no device network, no route. (DELEGATE_DEVICE_OFFLINE)"
            )
          )
        )
      case Some(neblink) =>
        neblink.peers.flatMap { peers =>
          val exact = peers.find(_.deviceId == device)
          (exact match
            case Some(p) => Right(p)
            case None => RemoteExecutor.resolvePeer(device, peers)
          ) match
            case Left(_) =>
              val online = peers.map(p => s"${p.deviceName}(${p.deviceId.take(8)})")
              IO.pure(
                Left(
                  ToolError(
                    s"project '$projectName' 的设备 '$device' 不在线（在线设备：${
                        if online.isEmpty then "（无）" else online.mkString(", ")
                      }）。" +
                      "任务不会落回本机执行——等该设备上线后重试。 (DELEGATE_DEVICE_OFFLINE)"
                  )
                )
              )
            case Right(peer) =>
              IO.pure(Right(WorkspaceResolution.RemoteRoute(peer, peer.deviceName, projectName, workspace)))
          end match
        }
    end match
  end routeRemote

  private[tools] def admitProtectedCandidate(
    params: NodeRunner.SpawnParams,
    admission: nebflow.shared.ExecutionAdmission
  ): IO[Either[String, NodeRunner.SpawnParams]] =
    NodeRunner.admitProtected(params, admission)

  private lazy val recoveryMode = Option(System.getProperty("nebflow.delegate.recovery"))

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    callWithRecoveryMode(input, ctx, ctx.sharedResources.fold(recoveryMode)(_.delegateRecoveryMode))

  private[tools] def callWithRecoveryMode(
    input: JsonObject,
    ctx: ToolContext,
    mode: Option[String]
  ): IO[Either[ToolError, String]] =
    mode match
      case None | Some("") | Some("off") => callLegacy(input, ctx)
      case Some("local-leaf-b1") if !ctx.sharedResources.exists(_.executionCommitPort.supportsProtectedExecution) =>
        IO.pure(Left(ToolError("Delegate recovery B1 is unavailable; admission is disabled (unsupported-boundary).")))
      case Some("local-leaf-b1") => callLegacy(input, ctx)
      case Some(_) => IO.pure(Left(ToolError("Invalid Delegate recovery mode; admission is disabled.")))

  private def callLegacy(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val task = input("task").flatMap(_.asString).getOrElse("")
    val project = input("project").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val description = labelOf(task)
    // 面板命名批（2026-10-31 · 作者令②）：批次短名随三条 spawn 腿落台账记录。
    val shortName = shortNameOf(input)
    // 工作座政策（托管树退场）：引擎不建/不续 delegate worktree——`worktree`/`force`
    // 参数已随托管树机制一并退役，在场即显式拒（不静默吞不存在的参数）。
    val retiredSeatParams = List("worktree", "force").filter(input.contains)

    if task.trim.isEmpty then
      IO.pure(
        Left(
          ToolError(
            "Missing required parameter: task. Give the executor a self-contained brief — goal, constraints, absolute paths, what \"done\" looks like."
          )
        )
      )
    else if ctx.depth >= MaxDepth then
      IO.pure(Left(ToolError(s"Maximum sub-agent depth ($MaxDepth) reached. Cannot delegate further.")))
    else if retiredSeatParams.nonEmpty then
      IO.pure(
        Left(
          ToolError(
            s"Delegate: the parameter(s) ${retiredSeatParams.map(p => s"'$p'").mkString(", ")} no longer exist — the engine " +
              "allocates no delegate worktrees. The delegate runs in the dispatch workspace and creates its own git " +
              "worktree/branch with its shell face when the task needs one; state directory and branch expectations in the " +
              "brief. Drop the parameter(s). (DELEGATE_WORKTREE_PARAM_RETIRED)"
          )
        )
      )
    else
      // 附件面（附件传输批 2026-11-05）：**形态 + 全部投递前判据都在这里跑完**——
      // 台账条目、会话一个都还没建（零副作用）。任一不过 ⇒ 派发失败并指名
      // 路径（[[DelegateAttachments.validate]] 的判据序），绝不带病发出。
      DelegateAttachments.parse(input) match
        case Left(err) => IO.pure(Left(err))
        case Right(rawPaths) =>
          DelegateAttachments.validate(rawPaths).flatMap {
            case Left(err) => IO.pure(Left(err))
            case Right(attachmentPaths) =>
              dispatchLeg(input, task, project, description, shortName, attachmentPaths, ctx)
          }
    end if
  end callLegacy

  /** 执行器腿分叉（附件判据之后；`attachmentPaths` 已通过全部投递前判据）。 */
  private def dispatchLeg(
    input: JsonObject,
    task: String,
    project: Option[String],
    description: String,
    shortName: Option[String],
    attachmentPaths: List[String],
    ctx: ToolContext
  ): IO[Either[ToolError, String]] =
    // 执行器选择：显式 `executor` 参数是唯一选择输入，参数缺省 ⇒ 配置默认
    // （executor.default；未配置/不可用 ⇒ 内置执行器）。
    // fail-closed：不可用的选择 = 显式错误，零静默回落。
    ExecutorRegistry.resolveRequested(input("executor").flatMap(_.asString)) match
      case Left(err) => IO.pure(Left(ToolError(err)))
      case Right(ExecutorRegistry.ResolvedSelection.Internal) =>
        // 模式参数（delegate-param-decisions 批 2026-11-04）：词表解析单点 = 纯函数
        // [[nebflow.core.delegate.ModeParam.resolve]]——不填 ⇒ 确定性 kernel；
        // `auto` ⇒ 显式报错（分配器已删除，不静默映射）；其它词 ⇒ 显式报错。
        // dispatcher-seal 批 2026-11-18：解析外面套封存闸
        // [[nebflow.core.delegate.DispatcherSeal.resolveForDispatch]]——封存态
        // （缺省）下 `mode=dispatcher` 显式拒（绝不静默降级 kernel）；开关 =
        // stand.json `delegate.dispatcherMode`（"sealed"/"enabled"），此处热读
        // （Try 护体先例 = BackoffSupervisor 的 delegateProgressNotifications），
        // 词表解析本身仍零模型调用。
        val modeParam = input("mode").flatMap(_.asString).map(_.trim.toLowerCase).filter(_.nonEmpty)
        val dispatcherSealMode = nebflow.core.delegate.DispatcherSeal.modeFromConfigNode(
          scala.util.Try(nebflow.shared.Config.loadServiceConfig().delegate).toOption.flatten
        )
        nebflow.core.delegate.DispatcherSeal.resolveForDispatch(modeParam, dispatcherSealMode) match
          case Right(modeDecision) =>
            internalSpawn(
              project,
              task,
              description,
              ctx,
              input("executor").flatMap(_.asString),
              modeDecision,
              shortName,
              attachmentPaths
            )
          case Left(err) => IO.pure(Left(ToolError(err)))
        end match
      case Right(ExecutorRegistry.ResolvedSelection.External(defn, binPath)) =>
        // 外部执行器腿不参与双模式（Q5 裁定：恒单会话执行形态 = kernel 语义）；
        // mode 参数在场 = 显式拒（语义不存在的参数不静默吞）。
        if input("mode").exists(_.asString.exists(_.trim.nonEmpty)) then
          IO.pure(
            Left(
              ToolError(
                "Delegate: the mode parameter applies to the built-in executor only — external executors are always single-session (kernel semantics). Drop the parameter or omit executor."
              )
            )
          )
        else externalSpawn(project, task, description, defn, binPath, ctx, shortName, attachmentPaths)
  end dispatchLeg

  /** 派发台账一条（fail-soft：失败不阻断派发，回执无号码）。 */
  private def createLedgerEntry(
    resolvedProject: Option[String],
    description: String
  ): IO[Option[String]] =
    IO.blocking {
      TaskLedgerStore
        .open()
        .createSyncReturningId(
          title = s"${resolvedProject.getOrElse(DefaultWorkspaceName)} — $description",
          // 🔴 project 字段随派发面落库（#506 过滤字段错位修复，2026-10-18）：此前 tag
          // 只进标题前缀（上方遗留编码），字段恒 None ⇒ `Task list project=<名>` 精确
          // 过滤返空。标题前缀保留（面板/回执既有显示契约），字段成为权威 tag。
          project = resolvedProject,
          actor = TaskLedgerHistory.Actors.Nebula
        )
    }.attempt
      .map {
        case Right(Right(id)) => Some(id)
        case Right(Left(toolErr)) =>
          // 防断链片 1b：开条失败不再静默——留痕到日志，派发仍继续（台账是记账面，
          // 不能因记账失败拖垮派发本身），但「本次派发未绑定 taskId」必须可查。
          logger.warn(
            s"[delegate-dispatch] task ledger entry NOT created for '${description.take(60)}': ${toolErr.message}"
          )
          None
        case Left(err) =>
          logger.warn(
            s"[delegate-dispatch] task ledger entry NOT created for '${description.take(60)}': ${err.getClass.getSimpleName}: ${err.getMessage}"
          )
          None
      }

  /** 调用者根会话解析（回投链与面板归桶锚点）。 */
  private def callerRootOf(ctx: ToolContext, resources: AgentRuntimePort): IO[String] =
    ctx.sessionId match
      case Some(sid) =>
        resources.agentRegistry.get.map(_.get(sid).map(_.rootSessionId).filter(_.nonEmpty).getOrElse(sid))
      case None => IO.pure("")

  /** 内置执行器腿（[[ExecutorRegistry.DefaultId]]）：actor spawn ＋ BackoffSupervisor 监督（原路径）；远端路由 = 设备投递。 */
  private def internalSpawn(
    project: Option[String],
    task: String,
    description: String,
    ctx: ToolContext,
    executorParam: Option[String] = None,
    /** 模式判定（[[nebflow.core.delegate.ModeParam.resolve]] 的纯函数产物——确定性、零模型调用）。 */
    modeDecision: nebflow.core.delegate.ModeDecision = nebflow.core.delegate.ModeParam.default,
    /** 面板命名批（2026-10-31）：批次短名（≤12 字）随 Record 落盘 + agentStart 注入。 */
    shortName: Option[String] = None,
    /**
     * 附件原文（附件传输批 2026-11-05）：已过 [[DelegateAttachments.validate]] 的
     * 绝对路径清单。空 = 本次不带附件（全链路逐字节零改动）。稳定副本在台账条目
     * 之后落地（taskId 已知 ⇒ 目录名与回执同号）。
     */
    attachmentPaths: List[String] = Nil
  ): IO[Either[ToolError, String]] =
    resolveWorkspace(project, ctx).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(
            WorkspaceResolution.Local(workspace, resolvedProject, sessionDevice, sessionDeviceWorkspace, binding)
          ) =>
        (ctx.actorSystem, ctx.sharedResources) match
          case (Some(system), Some(resources)) =>
            // 工作座政策（托管树退场）：座位恒 = 派发 workspace（设备项目 = 设备盘
            // workspace 的会话默认设备上下文），引擎不再建/续 delegate worktree——
            // 需要隔离检出时 delegate 自建自管。
            //
            // 附件 × 设备座位（跨设备附件批 2026-11-05，作者令「这个也要支持」）：**不再拒**
            // —— 附件先经 [[nebflow.core.delegate.RemoteAttachments]] 逐块送到**设备盘**的
            // `<设备 workspace>/.nebflow/attachments/<id>/`（接收端自算块/整件摘要，本机
            // sha256 与对端重算值逐件等值），清单里给的是**对端绝对路径**。
            for
              rootSid <- callerRootOf(ctx, resources)
              taskId <- createLedgerEntry(resolvedProject, description)
              // 附件目标（跨设备腿）：设备座位 ⇒ 先解析设备名册 + 设备盘 workspace
              // （缺 workspace = 显式 DELEGATE_ATTACHMENT_REMOTE_NO_DEVICE_DIR）。
              attachmentTarget <-
                if attachmentPaths.isEmpty then
                  IO.pure[Either[ToolError, Option[RemoteAttachments.Target]]](Right(None))
                else
                  sessionDevice match
                    case None => IO.pure[Either[ToolError, Option[RemoteAttachments.Target]]](Right(None))
                    case Some(dev) =>
                      remoteAttachmentTarget(dev, sessionDeviceWorkspace, ctx).map(_.map(Some(_)))
              // 附件稳定副本落地 + （设备腿）跨设备送达（跨设备附件批 2026-11-05）：
              // **先于一切 spawn**——复制/校验/送达任一失败即成显式失败（会话没建，
              // 只留一条台账行说明发生过什么）。目录名用 taskId（与回执同号）；
              // 台账缺席时退回落一个 UUID 片段。
              staged <- attachmentTarget match
                case Left(err) =>
                  IO.pure[Either[ToolError, DelegateAttachments.Plan]](Left(err))
                case Right(devTarget) =>
                  stageAndDeliver(
                    attachmentPaths,
                    taskId.getOrElse("dispatch-" + java.util.UUID.randomUUID().toString.take(8)),
                    devTarget
                  )
              preSubagentId = s"delegate-$KernelAgentName-${java.util.UUID.randomUUID().toString.take(8)}"
              ensuredRes <-
                if sessionDevice.isEmpty && resolvedProject.isDefined then
                  ensureWorkspaceForDispatch(
                    workspace = workspace,
                    project = resolvedProject,
                    taskId = taskId,
                    delegateId = preSubagentId,
                    originDevice = binding.map(_.deviceId).filter(_.nonEmpty).getOrElse("local"),
                    owner = resolvedProject.getOrElse("stand")
                  )
                else IO.pure(Right(None))
              result <- ensuredRes match
                case Left(err) => IO.pure(Left(err))
                case Right(ensuredOpt) =>
                  staged match
                    case Left(err) => IO.pure[Either[ToolError, String]](Left(err))
                    case Right(attachmentPlan) =>
                      for
                        safetyMode <- resources.effectiveSafetyMode.map(nebflow.core.SafetyMode.toString)
                        r <- spawnKernel(
                          task = task,
                          description = description,
                          workspace = workspace,
                          project = resolvedProject,
                          taskId = taskId,
                          system = system,
                          resources = resources,
                          parentDepth = ctx.depth,
                          parentRef = ctx.agentActorRef,
                          wsSend = ctx.wsSend,
                          parentSessionId = ctx.sessionId,
                          safetyMode = safetyMode,
                          rootSessionId = rootSid,
                          // 模式判定（纯函数产物——零模型调用）。
                          modeDecision = modeDecision,
                          // 跨设备批（2026-10-25）：设备项目的会话默认设备上下文透传——
                          // 六件工具默认路由设备 + brief 设备 workspace 行。
                          sessionDevice = sessionDevice,
                          sessionDeviceWorkspace = sessionDeviceWorkspace,
                          // 项目绑定批（2026-11-29）：可信绑定透传——工具路由门/默认 cwd/
                          // 环境提示的唯一授权来源（None = 一般 workspace 派发，旧门不变）。
                          projectBinding = binding,
                          // 面板命名批（2026-10-31）：批次短名透传（Record 落盘 + agentStart 注入）。
                          shortName = shortName,
                          // 附件传输批：稳定副本计划（清单在 brief 末尾渲染）。
                          attachmentPlan = attachmentPlan,
                          ensuredWorkspace = ensuredOpt,
                          subagentIdOverride = Some(preSubagentId)
                        )
                      yield r
            yield result
          case _ =>
            IO.pure(Left(ToolError("Delegate requires ActorSystem and SharedResources")))
      case Right(remote @ WorkspaceResolution.RemoteRoute(peer, deviceName, projectName, workspace)) =>
        // 显式 `executor` 选择与远端路由冲突 = fail-closed（执行器选择是 host 本地
        // 语义；对端用自己的执行器集原生执行——§A.3）。缺省（无 executor 参数）
        // 不进此分支（resolveRequested 已折叠为 Internal）。
        //
        // 附件 × 设备执行（跨设备附件批 2026-11-05）：**不再拒** —— 附件先送到**设备盘**
        // 的 `<origin workspace>/.nebflow/attachments/<id>/`（逐块 + 接收端自算摘要，
        // 整批失败则 nothing is spawned），清单随 task 文本进 delegate-spawn 载荷，
        // 里面是对端绝对路径；本机路径只作溯源行。
        executorParam.map(_.trim).filter(_.nonEmpty) match
          case Some(_) =>
            IO.pure(
              Left(
                ToolError(
                  s"Delegate: explicit executor selection applies to host-local execution only — " +
                    s"project '$projectName' executes on device '$deviceName' with THAT device's own executors. " +
                    "Drop the executor parameter to dispatch to the device. (DELEGATE_EXECUTOR_REMOTE_CONFLICT)"
                )
              )
            )
          case None =>
            if attachmentPaths.isEmpty then dispatchRemote(remote, task, description, ctx, shortName)
            else
              ctx.sharedResources match
                case None => IO.pure(Left(ToolError("Delegate requires SharedResources")))
                case Some(resources) =>
                  // 台账条目先开（附件目录名 = task 号，与回执同号）⇒ 再送达 ⇒ 再派发。
                  for
                    rootSid <- callerRootOf(ctx, resources)
                    taskId <- createLedgerEntry(Some(projectName), description)
                    staged <- stageAndDeliver(
                      attachmentPaths,
                      taskId.getOrElse("dispatch-" + java.util.UUID.randomUUID().toString.take(8)),
                      Some(RemoteAttachments.Target(peer, workspace))
                    )
                    result <- staged match
                      case Left(err) => IO.pure(Left(err))
                      case Right(plan) =>
                        dispatchRemote(
                          remote,
                          withAttachmentManifest(task, plan),
                          description,
                          ctx,
                          shortName,
                          taskId = taskId,
                          rootSid = rootSid,
                          attachmentLine = attachmentReceiptLine(Right(plan))
                        )
                  yield result
    }
  end internalSpawn

  /**
   * 远端投递腿（v2.1 §A.3 变化二）：origin 设备 = 执行地。台账/任务面/回执与本地
   * 腿同构（task #N + delegate 地址面）；完成结果经 delegate-result 回投父会话
   * （`source="delegate(project:<名> @ <设备名>)"`）。spawnId 幂等 + HMAC 设备签名
   * （[[nebflow.core.delegate.DeviceDelegate]]）。
   */
  private def dispatchRemote(
    route: WorkspaceResolution.RemoteRoute,
    task: String,
    description: String,
    ctx: ToolContext,
    /** 面板命名批（2026-10-31）：批次短名随 host 侧 dispatch 记录落盘。 */
    shortName: Option[String] = None,
    /**
     * 调用方已开的台账条目（跨设备附件批 2026-11-05：附件目录名 = task 号 ⇒ 开条在送达
     * 之前；`None` = 开条失败，仍派发）。缺省 = 本方法自己开（无附件腿的旧形态）。
     */
    taskId: Option[String] = None,
    /** 调用者根会话（缺省 = 现查；附件腿已在送达前查好，避免重复读注册表）。 */
    rootSid: String = "",
    /** 附件回执行（空串 = 本次不带附件，回执逐字节不变）。 */
    attachmentLine: String = ""
  ): IO[Either[ToolError, String]] =
    ctx.sharedResources match
      case Some(resources) =>
        for
          root <- if rootSid.nonEmpty then IO.pure(rootSid) else callerRootOf(ctx, resources)
          tid <- taskId match
            case Some(_) => IO.pure(taskId)
            case None => createLedgerEntry(Some(route.project), description)
          dispatchAck <- nebflow.core.delegate.DeviceDelegate.dispatch(
            resources = resources,
            peer = route.peer,
            projectName = route.project,
            workspace = route.workspace,
            task = task,
            title = description,
            parentSessionId = ctx.sessionId.getOrElse(""),
            rootSessionId = root,
            taskId = tid
          )
          result <- dispatchAck match
            case Left(err) =>
              tid.foreach { id =>
                nebflow.core.project.TaskLedgerStore
                  .open()
                  .appendNoteSync(
                    id,
                    s"Device dispatch FAILED: $err",
                    from = nebflow.core.project.TaskLedgerHistory.Origins.Nebula,
                    actor = nebflow.core.project.TaskLedgerHistory.Actors.Nebula
                  )
              }
              IO.pure(Left(ToolError(s"Delegate: device dispatch failed — $err")))
            case Right(payload) =>
              val spawnId = payload.hcursor.downField("spawnId").as[String].getOrElse("")
              // Host-side dispatch record (result-injection anchor): DeviceDelegate
              // .handleResult resolves the delegate-result's live injection (parent
              // -session ExternalEvent, task-ledger note, report slot) through
              // DelegateRegistry.find(spawnId). Without this row the device's
              // result arrives and is dropped with a log line only.
              if spawnId.nonEmpty then
                nebflow.core.delegate.DelegateRegistry.put(
                  nebflow.core.delegate.DelegateRegistry.Record(
                    id = spawnId,
                    executor = s"device:${route.deviceName}",
                    cwd = route.workspace,
                    project = Some(route.project),
                    taskId = tid,
                    parentSessionId = ctx.sessionId.getOrElse(""),
                    title = description,
                    createdAt = System.currentTimeMillis(),
                    name = shortName
                  )
                )
              // 派发即落账（防断链片 1b）：跨设备腿同样走共用函数（host 侧座位路径 =
              // 对端 workspace 形态；git 读不到就留空，绝不猜）。
              DelegateLedgerReconcile.recordDispatchSync(
                tid,
                spawnId,
                route.workspace,
                s"device:${route.deviceName}"
              ) match
                case Right(_) => ()
                case Left(reason) =>
                  logger.warn(
                    s"[delegate-dispatch] ledger binding miss for '$spawnId' (device ${route.deviceName}): $reason"
                  )
              val ack =
                s"""Delegate task dispatched to device '${route.deviceName}' (project '${route.project}', task ${tid
                    .map(n => s"#$n")
                    .getOrElse("n/a")}, spawnId $spawnId).
The session runs on that device with its own executors (workspace there: ${route.workspace}); its result will be delivered back to this session when it completes, and artifacts stay on the device (registered as pointers).
No queueing: if the device goes offline mid-run the result will NOT arrive — re-dispatch after it returns.""" +
                  (if attachmentLine.isEmpty then "" else "\n" + attachmentLine)
              IO.pure(Right(ack))
        yield result
      case None => IO.pure(Left(ToolError("Delegate requires SharedResources")))
    end match
  end dispatchRemote

  /**
   * 附件**落地 + （可选）跨设备送达**的单点（跨设备附件批 2026-11-05）。
   *
   * 顺序不可换：先 [[DelegateAttachments.stage]] 落本机稳定副本并逐件校验 sha256（本机腿
   * 的全部语义原样保留），设备腿再把这批**已校验的字节**送到目标设备并让对端重算摘要
   * （[[RemoteAttachments.deliver]]）。任一环失败 ⇒ `Left`，调用方**零 spawn**。
   *
   * `device = None` ⇒ 本机腿，plan 原样返回（brief 与本回执逐字节不变）。
   */
  private def stageAndDeliver(
    attachmentPaths: List[String],
    dispatchId: String,
    device: Option[RemoteAttachments.Target]
  ): IO[Either[ToolError, DelegateAttachments.Plan]] =
    DelegateAttachments.stage(attachmentPaths, dispatchId, PathUtil.dataRoot.toNIO).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(plan) =>
        device match
          case None => IO.pure(Right(plan))
          case Some(target) => RemoteAttachments.deliver(plan, target)
    }

  /**
   * 附件设备目标解析（跨设备附件批）：设备名 + **设备盘 workspace** → 送达目标。
   *
   * 名册解析复用 [[RemoteExecutor.resolvePeer]]（分层匹配单点，歧义即拒绝）；设备不在线
   * ⇒ [[RemoteAttachments.CodeOffline]]。设备盘 workspace 缺席/非绝对 ⇒
   * [[RemoteAttachments.CodeNoDeviceDir]]（无处安放就显式失败，绝不猜一个目录）。
   */
  private def remoteAttachmentTarget(
    deviceName: String,
    deviceWorkspace: Option[String],
    ctx: ToolContext
  ): IO[Either[ToolError, RemoteAttachments.Target]] =
    deviceWorkspace.map(_.trim).filter(_.nonEmpty) match
      case None =>
        IO.pure(
          Left(
            ToolError(
              s"Delegate: project executes on device '$deviceName' but its origin path is empty — there is no device-side " +
                "workspace to place the attachments in deterministically. Nothing was dispatched. " +
                s"(${RemoteAttachments.CodeNoDeviceDir})"
            )
          )
        )
      case Some(ws) if !PathUtil.isAbsolute(ws) =>
        IO.pure(
          Left(
            ToolError(
              s"Delegate: device '$deviceName' workspace '$ws' is not an absolute path on that device — attachments need a " +
                s"deterministic device-side directory. Nothing was dispatched. (${RemoteAttachments.CodeNoDeviceDir})"
            )
          )
        )
      case Some(ws) =>
        ctx.sharedResources.flatMap(_.neblinkService) match
          case None =>
            IO.pure(
              Left(
                ToolError(
                  s"Delegate: attachments must reach device '$deviceName' but NebLink is not configured on this host — no " +
                    s"device channel exists. Nothing was dispatched. (${RemoteAttachments.CodeOffline})"
                )
              )
            )
          case Some(neblink) =>
            neblink.peers.map { peers =>
              RemoteExecutor.resolvePeer(deviceName, peers) match
                case Right(peer) => Right(RemoteAttachments.Target(peer, ws))
                case Left(err) =>
                  Left(
                    ToolError(
                      s"Delegate: attachment delivery needs device '$deviceName', which is not reachable: ${err.message}. " +
                        s"Nothing was dispatched — wait for the device to come online and re-dispatch. " +
                        s"(${RemoteAttachments.CodeOffline})"
                    )
                  )
            }

  /**
   * 外部执行器腿（#1225 真适配器）：ExternalSessionRunner 一条通路——子进程、
   * 流帧、终态回投、续聊、取消全部在 runner；此处只做选座、台账与回执。
   */
  private def externalSpawn(
    project: Option[String],
    task: String,
    description: String,
    defn: nebflow.core.executor.ExecutorRegistry.ExecutorDef,
    binPath: String,
    ctx: ToolContext,
    /** 面板命名批（2026-10-31）：批次短名随外部腿 SpawnSpec 落 Record。 */
    shortName: Option[String] = None,
    /** 附件原文（附件传输批 2026-11-05）：外部腿不建座位树 ⇒ 副本只落 dataRoot 分支。 */
    attachmentPaths: List[String] = Nil
  ): IO[Either[ToolError, String]] =
    resolveWorkspace(project, ctx).flatMap {
      case Left(err) => IO.pure(Left(err))
      // 外部执行器 + 远端路由 = 同 internalSpawn 的 fail-closed 判（执行器选择是
      // host 本地语义；对端用自己的执行器集）。
      case Right(_: WorkspaceResolution.RemoteRoute) =>
        IO.pure(
          Left(
            ToolError(
              "Delegate: explicit executor selection applies to host-local execution only — " +
                "the selected project executes on its origin device with THAT device's own executors. " +
                "Drop the executor parameter to dispatch to the device. (DELEGATE_EXECUTOR_REMOTE_CONFLICT)"
            )
          )
        )
      // 外部执行器腿不吃项目绑定：它起的是**本机子进程**、不经过平台工具面
      // （工具路由门/默认 cwd/环境提示都在内核腿与设备腿里），故绑定在此只做位形占位。
      case Right(
            WorkspaceResolution.Local(workspace, resolvedProject, sessionDevice, sessionDeviceWorkspace, _binding)
          ) =>
        ctx.sharedResources match
          case Some(resources) =>
            // 附件 × 设备项目（跨设备附件批 2026-11-05）：外部执行器**是本机进程**
            // （`ExternalSessionRunner.spawn` 起子进程，workspace = 本机引擎座位），所以
            // 本机路径对它是可读的 ⇒ 走纯本地腿（清单给本机副本路径），不再沿用上一批
            // 那句一刀切的拒绝。真跨设备送达只属于内核腿/设备路由腿。
            for
              rootSid <- callerRootOf(ctx, resources)
              taskId <- createLedgerEntry(resolvedProject, description)
              // 附件稳定副本（外部腿同样落地 + 校验；清单拼进 task 文本末尾——
              // 外部 runner 只吃一个 prompt 串，没有 brief 装配点）。
              staged <- stageAndDeliver(
                attachmentPaths,
                taskId.getOrElse("dispatch-" + java.util.UUID.randomUUID().toString.take(8)),
                None
              )
              spawned <- staged match
                case Left(err) => IO.pure(Left(err.message))
                case Right(attachmentPlan) =>
                  nebflow.core.executor.ExternalSessionRunner.spawn(
                    nebflow.core.executor.ExternalSessionRunner.SpawnSpec(
                      executorId = defn.id,
                      binPath = binPath,
                      task = withAttachmentManifest(task, attachmentPlan),
                      title = description,
                      workspace = workspace,
                      project = resolvedProject,
                      taskId = taskId,
                      parentSessionId = ctx.sessionId.getOrElse(""),
                      rootSessionId = rootSid,
                      parentRef = ctx.agentActorRef,
                      wsSend = ctx.wsSend,
                      resources = resources,
                      // 面板命名批（2026-10-31）：批次短名随外部腿落 Record。
                      name = shortName,
                      // 归属修复批（2026-10-30）：设备项目 + 外部执行器 = host 本地进程——
                      // 跳过本机 git 判定腿（设备仓 worktree 归属设备，外部腿不建）。
                      deviceProject = sessionDevice.isDefined
                    )
                  )
            yield
              // 派发即落账（防断链片 1b）：外部执行器腿与内置腿/跨设备腿同源。
              spawned.foreach { case (sessionId, _) =>
                DelegateLedgerReconcile.recordDispatchSync(taskId, sessionId, workspace, defn.id) match
                  case Right(_) => ()
                  case Left(reason) =>
                    logger.warn(s"[delegate-dispatch] ledger binding miss for '$sessionId': $reason")
              }
              spawned
                .map { case (sessionId, ack) =>
                  ack + attachmentReceiptLine(staged) + DelegateRegistry.continuationLine(sessionId)
                }
                .left
                .map(ToolError(_))
          case None =>
            IO.pure(Left(ToolError("Delegate requires SharedResources")))
    }

  /** 外部腿的回执附件行（`staged` 可能是 Left——那一路不会走到回执，取空即可）。 */
  private def attachmentReceiptLine(
    staged: Either[ToolError, DelegateAttachments.Plan]
  ): String =
    staged.toOption.filterNot(_.isEmpty).map(p => "\n" + DelegateAttachments.receiptLine(p)).getOrElse("")

  /** 附件清单拼进单串 prompt（外部执行器腿：没有 brief 装配点）。 */
  private def withAttachmentManifest(task: String, plan: DelegateAttachments.Plan): String =
    if plan.isEmpty then task else task + "\n\n" + DelegateAttachments.render(plan)

  private[nebflow] def ensureWorkspaceForDispatch(
    workspace: String,
    project: Option[String],
    taskId: Option[String],
    delegateId: String,
    originDevice: String = "local",
    owner: String = "stand"
  ): IO[Either[ToolError, Option[nebflow.core.project.ChangeAcceptanceEngine.EnsuredWorkspace]]] =
    IO.blocking {
      val wsPath = os.Path(workspace)
      if !nebflow.core.GitWorktrees.isGitRepo(wsPath) then Right(None)
      else
        val tid = taskId.map(_.trim).filter(_.nonEmpty).getOrElse(s"dispatch-${delegateId.takeRight(8)}")
        nebflow.core.project.ChangeAcceptanceEngine.ensureWorkspace(
          repoWorkspace = java.nio.file.Paths.get(workspace),
          taskId = tid,
          delegateId = delegateId,
          originDevice = originDevice,
          owner = owner
        ) match
          case Left(err) =>
            Left(ToolError(s"Delegate: ensureWorkspace failed — $err"))
          case Right(ensured) =>
            scala.util.Try {
              TaskLedgerStore.open().recordEvidenceSync(
                tid,
                branch = Some(ensured.sourceBranch),
                worktree = Some(ensured.worktreePath),
                commit = Some(ensured.baseSha),
                delegateAddress = Some(s"delegate:$delegateId")
              )
            }
            Right(Some(ensured))
    }

  private def spawnKernel(
    task: String,
    description: String,
    workspace: String,
    project: Option[String],
    taskId: Option[String],
    system: ActorSystem,
    resources: AgentRuntimePort,
    parentDepth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    wsSend: Option[io.circe.Json => IO[Unit]],
    parentSessionId: Option[String],
    safetyMode: String,
    rootSessionId: String,
    /** 模式判定（纯函数产物——确定性、零模型调用）。 */
    modeDecision: nebflow.core.delegate.ModeDecision = nebflow.core.delegate.ModeParam.default,
    /** 跨设备批：会话默认设备上下文（设备项目 delegate）。None = 本机（零变化）。 */
    sessionDevice: Option[String] = None,
    sessionDeviceWorkspace: Option[String] = None,
    /** 项目绑定批（2026-11-29）：可信「项目 × 设备 × 项目根」。None = 一般 workspace 派发。 */
    projectBinding: Option[ProjectBinding] = None,
    /** 面板命名批（2026-10-31）：批次短名透传（Record 落盘 + agentStart 注入）。 */
    shortName: Option[String] = None,
    /** 附件传输批（2026-11-05）：已落地的稳定副本计划（空 = 本次不带附件）。 */
    attachmentPlan: DelegateAttachments.Plan = DelegateAttachments.empty,
    ensuredWorkspace: Option[nebflow.core.project.ChangeAcceptanceEngine.EnsuredWorkspace] = None,
    subagentIdOverride: Option[String] = None
  ): IO[Either[ToolError, String]] =
    // 提示词来源拆分批（2026-10-08）：delegate spawn 走 **delegate 面解析路径**
    // `delegateEntry`（= delegate 终态语义的系统提示词；节点面恒走
    // `EntityLoader.loadAgent` → `entry`，两来源机械可分）。判据门 =
    // `nebflow.core.entity.PromptFaceSplitSpec`。
    IO.blocking(nebflow.core.entity.BuiltinAgents.delegateEntry(KernelAgentName).map(_.toAgentDef).get).flatMap {
      agentDef =>
        spawnBackground(
          agentDef = agentDef,
          task = task,
          description = description,
          workspace = workspace,
          project = project,
          taskId = taskId,
          system = system,
          resources = resources,
          parentDepth = parentDepth,
          parentRef = parentRef,
          wsSend = wsSend,
          parentSessionId = parentSessionId,
          safetyMode = safetyMode,
          rootSessionId = rootSessionId,
          modeDecision = modeDecision,
          sessionDevice = sessionDevice,
          sessionDeviceWorkspace = sessionDeviceWorkspace,
          projectBinding = projectBinding,
          shortName = shortName,
          attachmentPlan = attachmentPlan,
          ensuredWorkspace = ensuredWorkspace,
          subagentIdOverride = subagentIdOverride
        ).map(_.map { case (subagentId, ack) => ack + DelegateRegistry.continuationLine(subagentId) })
    }

  /**
   * Spawn one background executor instance. Returns `(subagentId, ack)` —
   * the id is the `delegate:<id>` continuation-address payload.
   * `private[nebflow]`: the Mail delegate leg's continue path reuses this
   * single spawn point (no parallel spawn path); 引擎加固批 2026-10-09（P2-5）
   * 起 boot 对账腿的内部恢复通道同点
   * 复用——仍无第二 spawn 路径，仅可见域从 tools 放宽到本工程。
   *
   * worktree-judge-fifo 批（#1224）：`judgeWorkspace = true` 仅新鲜派发腿
   * （`call`）传入——判定机跑 R6 worktree 判定 + S13 分支纪律（无论判否一律建
   * 分支 `delegate/<id>`，建权在判定机）。Mail continue 复活腿缺省 false =
   * 旧形态逐字（cwd 沿 record.cwd，不重判、不再建分支）。
   */
  private[nebflow] def spawnBackground(
    agentDef: AgentDef,
    task: String,
    description: String,
    workspace: String,
    project: Option[String],
    taskId: Option[String],
    system: ActorSystem,
    resources: AgentRuntimePort,
    parentDepth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    wsSend: Option[io.circe.Json => IO[Unit]],
    parentSessionId: Option[String] = None,
    safetyMode: String = "confirm-edits",
    rootSessionId: String = "",
    /**
     * origin 标记（v2.1 阶段 1，2026-10-09）：**执行设备侧** delegate（受委托形态）
     * 随记录落 `delegated-by:<hostDeviceId>`（DelegateRegistry.Record.delegatedBy）。
     * 本地/受控 spawn 腿 = None（缺省，零变化）。唯一非缺省调用方 =
     * [[nebflow.core.delegate.DeviceDelegate.spawnLocalDelegate]]。
     */
    delegatedBy: Option[String] = None,
    /** 跨设备批（2026-10-25）：会话默认设备上下文（设备项目 delegate）。None = 本机。 */
    sessionDevice: Option[String] = None,
    sessionDeviceWorkspace: Option[String] = None,
    /**
     * **项目绑定**（delegate 项目绑定 + S1 批，2026-11-29）：可信「项目 × 设备 × 该设备
     * 项目根」。spawn 与**续聊/复活**腿都必须带上它（续聊腿从 delegate 记录复原，
     * 见 DelegateRegistry.Record.projectBinding）——否则续聊会话会退回「无绑定」的旧门。
     */
    projectBinding: Option[ProjectBinding] = None,
    /** 模式判定（[[nebflow.core.delegate.ModeParam]] 的纯函数产物；缺省 = 确定性 kernel）。 */
    modeDecision: nebflow.core.delegate.ModeDecision = nebflow.core.delegate.ModeParam.default,
    /** 面板命名批（2026-10-31）：批次短名（Record 落盘 + agentStart 帧注入）。 */
    shortName: Option[String] = None,
    /** 附件传输批（2026-11-05）：稳定副本计划（空 = 本次不带附件，全链路零改动）。 */
    attachmentPlan: DelegateAttachments.Plan = DelegateAttachments.empty,
    /**
     * 续命血缘（会话续命名与位修正批 2026-11-03 · 作者 16:51 裁定②）：本派生是
     * 续命兜底腿（原位续不可恢复）时 = 被继承的原 delegate 会话 id——Record 落盘
     * `resumedFrom`（审计 + AgentControl/面板显示面）。None = 新鲜派发/原位续
     * （原位续同一身份，无血缘）。
     */
    resumedFrom: Option[String] = None,
    ensuredWorkspace: Option[nebflow.core.project.ChangeAcceptanceEngine.EnsuredWorkspace] = None,
    subagentIdOverride: Option[String] = None
  ): IO[Either[ToolError, (String, String)]] =
    val childDepth = parentDepth + 1
    val agentName = agentDef.name
    val subagentId = subagentIdOverride.getOrElse(s"delegate-$agentName-${java.util.UUID.randomUUID().toString.take(8)}")
    val childWsSend = routeWsSend(wsSend, parentSessionId, subagentId, delegateName = shortName)
    val resolvedRoot = if rootSessionId.nonEmpty then rootSessionId else parentSessionId.getOrElse(subagentId)

    // 模式判定（delegate-param-decisions 批 2026-11-04）：**参数即权威，零模型调用**。
    // 判定值由调用方经 [[nebflow.core.delegate.ModeParam.resolve]] 求好后传入
    // （不填 ⇒ 确定性 kernel；`auto` 在参数解析点已显式报错，到不了这里）；本处
    // 只做记账与分叉，没有任何端口调用——这是「spawn 路径零模型调用」的落点。
    val isDispatcher = modeDecision.mode == DualModeConfig.ModeDispatcher
    // mode-decision 审计行（设计 §3.2）：总闸开才写（Inert 零审计行）。
    val modeAudit: IO[Unit] =
      IO
        .blocking(
          ChainStore.appendSync(
            ChainStore.keyFor(taskId, subagentId),
            "mode-decision",
            io.circe.Json.obj(
              "delegateId" -> subagentId.asJson,
              "mode" -> modeDecision.mode.asJson,
              "leg" -> modeDecision.leg.asJson,
              "reason" -> modeDecision.reason.asJson
            )
          )
        )
        .handleErrorWith(e => logger.warn(s"mode-decision chain line failed: ${e.getMessage}").void)

    // ── 插件腿（双模式分叉 · 设计 §4.3/§5.1）────────────────────────────
    // kernel/未判定：spawn 时对整 brief 一次分配（现状逐字）；
    // dispatcher：本体零插件——跳过 allocatePreparation，审计行记
    // allocation=dispatcher-off（Inert 族新词：模式性豁免，非故障）。
    val pluginLeg: IO[Either[String, (NodeEngine.PluginPreparation, PluginInjection.AllocatedSet)]] =
      if isDispatcher then
        modeAudit.as(
          Right(NodeEngine.PluginPreparation.empty -> PluginInjection.AllocatedSet(Nil, "dispatcher-off"))
        )
      else modeAudit *> PluginInjection.allocatePreparation(subject = subagentId, taskText = task, project = project)

    pluginLeg.flatMap {
      case Left(err) =>
        IO.pure(Left(ToolError(s"Delegate: plugin allocation refused — $err (DELEGATE_PLUGINS_REFUSED)")))
      case Right((preparation, allocated)) =>
        val grantIo: IO[Either[String, nebflow.core.plugin.PluginMcpManager.Grant]] =
          if preparation.mcpPlugins.isEmpty then IO.pure(Right(nebflow.core.plugin.PluginMcpManager.Grant(Nil)))
          else resources.pluginMcp.acquire(subagentId, preparation.mcpPlugins)
        grantIo.flatMap {
          // pluginMcp.acquire 失败 → 本腿已启动者已被 manager 回滚停用；spawn 显式
          // 拒（零 running 残留——NodeStarter 同款口径）。
          case Left(err) => IO.pure(Left(ToolError(s"Delegate: plugin MCP startup failed — $err")))
          case Right(grant) =>
            val effectiveDef =
              if grant.serverIds.isEmpty && preparation.builtinTools.isEmpty then agentDef
              else agentDef.copy(pluginMcpServers = grant.serverIds, pluginTools = preparation.builtinTools)
            spawnWithPlugins(
              effectiveDef,
              task,
              description,
              workspace,
              project,
              taskId,
              system,
              resources,
              childDepth,
              parentRef,
              childWsSend,
              parentSessionId,
              safetyMode,
              resolvedRoot,
              subagentId,
              preparation,
              allocated,
              delegatedBy,
              sessionDevice,
              sessionDeviceWorkspace,
              projectBinding = projectBinding,
              modeDecision = modeDecision,
              shortName = shortName,
              resumedFrom = resumedFrom,
              attachmentPlan = attachmentPlan,
              ensuredWorkspace = ensuredWorkspace
            )
        }
    }

  end spawnBackground

  /**
   * 分配后的 spawn 本体（原 spawnBackground for-推导逐字，两处注入：brief 尾部
   * `<injected-plugins>` 块 + agentDef 运行时授予；记账两行：DelegateRegistry
   * plugins 集 + ChainStore delegate-spawn 行 plugins/allocation 字段）。
   */
  private def spawnWithPlugins(
    agentDef: AgentDef,
    task: String,
    description: String,
    workspace: String,
    project: Option[String],
    taskId: Option[String],
    system: ActorSystem,
    resources: AgentRuntimePort,
    childDepth: Int,
    parentRef: Option[ActorRef[AgentCommand]],
    childWsSend: io.circe.Json => IO[Unit],
    parentSessionId: Option[String],
    safetyMode: String,
    resolvedRoot: String,
    subagentId: String,
    preparation: nebflow.core.project.NodeEngine.PluginPreparation,
    allocated: nebflow.core.project.PluginInjection.AllocatedSet,
    delegatedBy: Option[String] = None,
    /** 跨设备批（2026-10-25）：会话默认设备上下文（设备项目 delegate）。None = 本机。 */
    sessionDevice: Option[String] = None,
    sessionDeviceWorkspace: Option[String] = None,
    /** 项目绑定批（2026-11-29）：可信「项目 × 设备 × 项目根」（见 spawnBackground）。 */
    projectBinding: Option[ProjectBinding] = None,
    /** 模式判定（参数决定的确定性产物；恒在场——模式是每个 delegate 都有的属性）。 */
    modeDecision: nebflow.core.delegate.ModeDecision = nebflow.core.delegate.ModeParam.default,
    /**
     * 面板命名批（2026-10-31）：批次短名——Record 落盘；None = 旧形态（且复活腿
     *  不丢名：落盘时回读存量记录补保）。
     */
    shortName: Option[String] = None,
    /**
     * 续命血缘（会话续命名与位修正批 2026-11-03）：派生腿 = 原 delegate id；
     *  新鲜派发 = None（Record 落盘 `resumedFrom`，审计与显示面数据源）。
     */
    resumedFrom: Option[String] = None,
    /**
     * 附件传输批（2026-11-05）：已落地的稳定副本计划（空 = 本次不带附件，
     * brief 与回执逐字节不变）。
     */
    attachmentPlan: DelegateAttachments.Plan = DelegateAttachments.empty,
    ensuredWorkspace: Option[nebflow.core.project.ChangeAcceptanceEngine.EnsuredWorkspace] = None
  ): IO[Either[ToolError, (String, String)]] =
    val agentName = agentDef.name
    val isDispatcher = modeDecision.mode == DualModeConfig.ModeDispatcher
    cats.effect.Ref.of[IO, IO[Unit]](resources.pluginMcp.release(subagentId)).flatMap { cleanup =>
      val effectiveWs = ensuredWorkspace.map(_.worktreePath).getOrElse(workspace)
      val repoWorkspaceOpt = ensuredWorkspace.map(_ => workspace)
      // 设备项目的默认设备 cwd（会话默认设备 workspace 的生效值）= origin 盘
      // workspace（直用工作区形态）。本机项目恒 None（零变化）。
      val effectiveDevWs = sessionDeviceWorkspace
      val params = NodeRunner.SpawnParams(
        agentDef = agentDef,
        resources = resources,
        sessionId = subagentId,
        sessionName = description,
        depth = childDepth,
        parentRef = parentRef,
        wsSend = childWsSend,
        // 工作座位 = 项目 workspace 或默认 general 目录（unified-delegate 批）。
        // 任务产物留在任务的工作目录里。
        projectRoot = Some(effectiveWs),
        safetyMode = safetyMode,
        rootSessionId = resolvedRoot,
        // 跨设备批（2026-10-25）：设备项目 delegate 的会话默认设备上下文——六件
        // 工具未显式带 device 默认路由设备（cwd 注入 = 设备盘 workspace）。
        sessionDevice = sessionDevice,
        sessionDeviceWorkspace = effectiveDevWs,
        // 项目绑定批（2026-11-29）：随会话状态透传到 ToolContext（工具路由门授权 /
        // 默认 cwd / 每次调用的授权再校验的唯一来源）。
        projectBinding = projectBinding
      )
      // brief：工作座行 + 终态语义行（[[BriefReportLine]]，来源拆分批上提为公开
      // 常量以便判据门钉住）+ sleep-poll 禁令批 C 段：等待纪律铁律
      // （Defaults.NoSleepPollRule 单点文本）。装配单点 = [[assembleBrief]]（spec
      // 判红锚）。
      val reportLine = BriefReportLine
      // 设备项目 workspace 行（跨设备批）：真实工作区在设备本盘——行里给设备盘
      // 路径 + 默认路由语义（本机座位 = brain 根仅是引擎侧锚点，非项目文件）。
      // 台账 #913 ③（2026-10-26）：host 开了强制显式设备 ⇒ 行尾追加纪律句
      // （缺省 device 的调用会被引擎直接拒绝——brief 与引擎行为同源，防模型
      // 依赖「by default」措辞撞墙）。
      // fleet 强制门的 brief 面（与引擎行为同源）：**有有效项目绑定**时，绑定本身就是
      // 授权事件——六件工具不带 `device` 也照常路由到绑定目标（不是放宽全局开关：无绑定
      // 的会话仍逐字拒绝，显式 `device` 仍是逃生门）。无绑定 ⇒ 旧纪律文案逐字不变。
      val fleetEnforceNote =
        if nebflow.core.device.FleetConfig.enforceExplicitDevice then
          projectBinding match
            case Some(b) =>
              s" fleet.enforceExplicitDevice is ON on this host, and this session carries a PROJECT BINDING to " +
                s"'${b.deviceName}': Bash/Read/Write/Edit/Glob/Grep WITHOUT an explicit device already go there " +
                "(the binding is the authorization — you do not have to repeat it). An explicit device=\"<name>\" " +
                "overrides it for that one call; device=\"local\" is this engine's machine."
            case None =>
              " fleet.enforceExplicitDevice is ON on this host: pass device=\"" +
                sessionDevice.getOrElse(
                  "local"
                ) + "\" on EVERY Bash/Read/Write/Edit/Glob/Grep call — calls without it are refused."
        else ""
      val deviceWorkspaceLine =
        (sessionDevice, effectiveDevWs) match
          case (Some(dev), Some(ws)) =>
            s"[workspace] $ws (on device $dev — Bash/Read/Write/Edit/Glob/Grep run on that device by " +
              "default; paths are device-local absolute paths. Pass device=\"local\" explicitly for a " +
              s"local-engine command. This session's local engine seat is $effectiveWs — it holds only " +
              "the flow map and ledgers, not the project files)" + fleetEnforceNote
          case _ =>
            s"[workspace] $effectiveWs (file tools need absolute paths; Bash cwd is not guaranteed)" +
              (if nebflow.core.device.FleetConfig.enforceExplicitDevice then
                 " fleet.enforceExplicitDevice is ON: pass device=\"<name>\" on every Bash/Read/Write/Edit/Glob/Grep call (device=\"local\" for this machine) — calls without it are refused."
               else "")
      // jev-plugins 批 #1226：分配集注入 = prepareNodePlugins 等价路径（注入块
      // 追加在 brief 尾部——NodeStarter 首条消息同款位形；空分配 = 旧 brief 逐字）。
      // 双模式批：dispatcher 腿追加编排纪律段（写域相交任务用 deps 串行化等——
      // 设计 §5.7 三层防线的纪律层；kernel/未判定 = None，brief 逐字节不变）。
      // 目标环境提示（项目绑定批）：把「默认跑在哪台机器、那台机器真实的 OS/shell、
      // 路径是哪一侧的」写进 brief——模型最容易犯的错是拿宿主环境套设备。数据源 =
      // 名册 + 设备画像实测值（缺项省略，绝不猜）。无绑定 ⇒ 空串（brief 逐字节不变）。
      val environmentLine = projectBinding.map(ProjectBinding.renderEnvironmentLine).getOrElse("")
      val workspaceBlock =
        if environmentLine.isEmpty then deviceWorkspaceLine else s"$deviceWorkspaceLine\n$environmentLine"
      val brief = assembleBrief(
        workspaceLine = workspaceBlock,
        bindingLine = None,
        task = task,
        injectedBlock = preparation.injectedBlock,
        dispatcherDiscipline = if isDispatcher then Some(DispatcherDisciplineLine) else None,
        // 附件清单段（附件传输批）：**brief 末尾**的固定段落——与作者手写正文结构可分，
        // 手写路径逐字保留；空计划 ⇒ 空串（旧 brief 逐字节不变）。
        attachmentSection = DelegateAttachments.render(attachmentPlan),
        reportLine = reportLine
      )
      // 回执 = ACK 三行 + 模式行（参数即权威的读面）+ 附件行（附件传输批：
      // 「带了几个、叫什么、多大」，空计划 ⇒ 无此段）。
      val attachmentLine = DelegateAttachments.receiptLine(attachmentPlan)
      // 引用卡回执行（delegate-ref-card 批片 1，2026-12-05 作者令「让它的结果可以返回可以
      // 引用的 delegate 的块」）：回执里给出**可直接粘进回复**的引用牌面，取短名（无短名 =
      // 任务摘要首行，字符集按牌面语法清洗：禁 {} | 换行、≤24 字）。前端把它渲染成可点的
      // delegate 小牌，点开 = 任务原文 + 现读状态。
      val quotableName =
        shortName
          .orElse(Some(description))
          .map(s => s.replaceAll("[{}\n|]", " ").replaceAll("\\s+", " ").trim.take(24).trim)
          .filter(_.nonEmpty)
      val quotableToken = quotableName.fold(s"{{delegate:$subagentId}}")(n => s"{{delegate:$subagentId|$n}}")
      val bindingAckLine = ensuredWorkspace.fold("") { ew =>
        s"\nBinding: workspace=${ew.worktreePath} | branch=${ew.sourceBranch} | baseSha=${ew.baseSha} | targetLine=${ew.targetLine}"
      }
      val ack =
        s"""Delegate task started in the background${taskId.map(n => s" (task #$n)").getOrElse("")}.
Executor: ${agentName}; workspace: $effectiveWs${project.map(p => s" (project '$p')").getOrElse("")}.$bindingAckLine
Mode: ${modeDecision.mode} (${modeDecision.leg} — ${modeDecision.reason}).${
            if attachmentLine.isEmpty then "" else "\n" + attachmentLine
          }
It runs in session $subagentId with no project context and no memory; the brief is its entire context.
Quotable: $quotableToken — paste this token into a reply to reference this run (the author taps the chip to see the brief and its live status).
You will be notified when it completes via a system message. Do NOT duplicate this task — wait for the result or work on something unrelated."""
      // 消息身份牌消解（msgtokens 批 2026-10-31）：brief 里的 {{msg:sid8-seq6}} 在
      // 进入子会话前展开为消息全文（映射缺失 = 显式报错行注入）。装配侧单点——
      // assembleBrief 本体（spec 判红锚）逐字节不动；initialPrompt 与首条 UserInput
      // 同吃消解后文本。机制关 = 原样透传。
      val spawnRunId = java.util.UUID.randomUUID().toString
      val protectedMode = resources.delegateRecoveryMode.contains("local-leaf-b1")
      final case class PreparedSpawn(
        params: NodeRunner.SpawnParams,
        initialMessages: List[Message],
        continueOnSpawn: Boolean
      )
      val attempt = for
        resolvedBrief <- resources.msgTokens.resolveForAgent(brief)
        prepared <-
          if !protectedMode then IO.pure(PreparedSpawn(params, Nil, continueOnSpawn = false))
          else
            val admission = nebflow.shared.ExecutionAdmission(
              subagentId,
              spawnRunId,
              java.util.UUID.randomUUID().toString,
              java.util.UUID.randomUUID().toString,
              java.util.UUID.randomUUID().toString,
              java.util.UUID.randomUUID().toString,
              parentSessionId.getOrElse(resolvedRoot),
              spawnRunId,
              ProtectedAgentExecution.configBinding(agentDef),
              Json.obj("text" -> resolvedBrief.asJson),
              java.util.UUID.randomUUID().toString
            )
            admitProtectedCandidate(params, admission).flatMap {
              case Left(reason) => IO.raiseError[PreparedSpawn](new IllegalStateException(reason))
              case Right(bound) =>
                val handle =
                  bound.protectedExecution.getOrElse(throw new IllegalStateException("protected-handle-unavailable"))
                val startCommand = nebflow.shared.ExecutionTransition(
                  admission.sessionId,
                  admission.executionId,
                  java.util.UUID.randomUUID().toString,
                  java.util.UUID.randomUUID().toString,
                  handle.ref,
                  admission.attemptId,
                  admission.incarnationId,
                  nebflow.shared.ExecutionEvent.AttemptStarted
                )
                for
                  shared <- resources match
                    case value: SharedResources => IO.pure(value)
                    case _ =>
                      IO.raiseError[SharedResources](
                        new IllegalStateException("protected-execution-requires-shared-resources")
                      )
                  started <- handle.authority.transition(startCommand)
                  startRef <- started match
                    case nebflow.shared.ExecutionCommitResult.Committed(ref) => IO.pure(ref)
                    case nebflow.shared.ExecutionCommitResult.Duplicate(ref) => IO.pure(ref)
                    case other =>
                      IO.raiseError[nebflow.shared.ExecutionCommitRef](
                        new IllegalStateException(s"attempt-start-unconfirmed: $other")
                      )
                  registered <- resources.executionCommitPort match
                    case store: ExecutionCommitStore =>
                      store
                        .registerRunner(
                          ExecutionRunner.Attempt(
                            admission.sessionId,
                            admission.executionId,
                            admission.attemptId,
                            admission.incarnationId
                          )
                        )
                        .allocated
                    case _ =>
                      IO.raiseError[(Either[String, ExecutionCommitStore#RunnerHandle], IO[Unit])](
                        new IllegalStateException("protected-authority-unavailable")
                      )
                  (runnerResult, release) = registered
                  runner <- runnerResult match
                    case Right(value) => IO.pure(value)
                    case Left(reason) =>
                      release *> IO.raiseError[ExecutionCommitStore#RunnerHandle](
                        new IllegalStateException(s"runner-registration-failed: $reason")
                      )
                  runtime = shared.copy(
                    protectedExecutions = shared.protectedExecutions.updated(subagentId, handle),
                    protectedRunners = shared.protectedRunners.updated(subagentId, runner)
                  )
                  _ <- runtime.retainProtectedExecution(
                    handle,
                    runner,
                    release,
                    nebflow.shared.ProtectedRecoveryResult(
                      admission.sessionId,
                      admission.executionId,
                      admission.attemptId,
                      admission.incarnationId,
                      startRef,
                      duplicate = false
                    )
                  )
                  _ <- cleanup.update(previous => release *> previous)
                  taskRow = SubAgentTask(
                    taskId = subagentId,
                    parentSessionId = parentSessionId.getOrElse(""),
                    agentName = agentName,
                    prompt = task,
                    description = description,
                    status = "running",
                    retryCount = 0,
                    spawnedAt = System.currentTimeMillis(),
                    completedAt = None,
                    lastError = None,
                    source = "delegate",
                    mode = Some(modeDecision.mode)
                  )
                  _ <- resources.subAgentTaskStore
                    .beginRun(taskRow, spawnRunId, resolvedRoot, ExecutorRegistry.DefaultId)
                    .flatMap(_.fold(reason => IO.raiseError(new IllegalStateException(reason)), IO.pure))
                yield PreparedSpawn(
                  bound.copy(resources = runtime),
                  List(Message(MessageRole.User, Left(resolvedBrief), messageId = Some(admission.initialInputId))),
                  continueOnSpawn = true
                )
                end for
            }
        _ <-
          if protectedMode then IO.unit
          else
            resources.subAgentTaskStore
              .beginRun(
                SubAgentTask(
                  taskId = subagentId,
                  parentSessionId = parentSessionId.getOrElse(""),
                  agentName = agentName,
                  prompt = task,
                  description = description,
                  status = "running",
                  retryCount = 0,
                  spawnedAt = System.currentTimeMillis(),
                  completedAt = None,
                  lastError = None,
                  source = "delegate",
                  // 执行形态随行落任务行（参数决定，恒有值）。
                  mode = Some(modeDecision.mode)
                ),
                spawnRunId,
                resolvedRoot,
                ExecutorRegistry.DefaultId
              )
              .flatMap(_.fold(reason => IO.raiseError(new IllegalStateException(reason)), _ => IO.unit))
        subagentRef <- NodeRunner.spawnAgentActor(
          system,
          prepared.params.copy(initialMessages = prepared.initialMessages, continueOnSpawn = prepared.continueOnSpawn)
        )
        _ <- cleanup.update(previous => system.stop(subagentRef).attempt.void *> previous)
        adapterRef <- NodeRunner.spawnSupervisedAdapter(
          system = system,
          params = prepared.params,
          childRef = subagentRef,
          childName = subagentId,
          description = description,
          agentName = agentName,
          subagentId = subagentId,
          parentSessionId = parentSessionId.getOrElse(""),
          initialPrompt = resolvedBrief,
          source = "delegate",
          wsSend = Some(childWsSend)
        )
        _ <- cleanup.update(previous => system.stop(adapterRef).attempt.void *> previous)
        _ = logger.info(
          s"Spawned supervised delegate session: $subagentId (depth=$childDepth, workspace=$effectiveWs, project=${project.getOrElse(
              "-"
            )}${if allocated.names.nonEmpty then s", plugins=${allocated.names.mkString(",")}" else ""})"
        )
        regNow <- resources.agentRegistry.get
        ownerBotIdOpt <- BotIdentityResolver.resolveBotIdForHierarchy(
          sessionId = subagentId,
          parentSessionId = parentSessionId.getOrElse(""),
          rootSessionId = resolvedRoot,
          registry = regNow,
          sessionStore = resources.sessionStore
        )
        _ <- NodeRunner.registerAgent(
          resources,
          id = subagentId,
          ref = subagentRef,
          kind = AgentKind.Delegate,
          rootSessionId = resolvedRoot,
          parentRef = parentRef,
          startedAt = System.currentTimeMillis(),
          lastActivityMs = System.currentTimeMillis(),
          supervisorRef = Some(adapterRef),
          parentSessionId = parentSessionId.getOrElse(""),
          ownerBotId = ownerBotIdOpt
        )
        _ <- IO
          .blocking {
            // Round model: spawn opens round 1 — the roundId doubles as the
            // completion-debt generation for this round (terminal mailbox identity
            // `<id>#<roundId>`), and the round ledger row carries the diff baseline.
            val spawnRoundId = spawnRunId
            DelegateRegistry.put(
              DelegateRegistry.Record(
                id = subagentId,
                executor = ExecutorRegistry.DefaultId,
                cwd = effectiveWs,
                project = project,
                taskId = taskId,
                parentSessionId = parentSessionId.getOrElse(""),
                title = description,
                createdAt = System.currentTimeMillis(),
                // 面板命名批（2026-10-31）：批次短名落盘；None（Mail 复活腿等不经
                // call 的腿）回读存量记录补保——复活不丢名。
                name = shortName.orElse(DelegateRegistry.find(subagentId).flatMap(_.name)),
                branch = ensuredWorkspace.map(_.sourceBranch),
                worktree = ensuredWorkspace.map(_.worktreePath),
                baseBranch = ensuredWorkspace.map(_.targetLine),
                baseSha = ensuredWorkspace.map(_.baseSha),
                projectWorkspace = repoWorkspaceOpt,
                // 分配集记账（#1226 可查面）：分配动作发生即记（空集也是显式空）；
                // disabled/off（未发生）= None。
                plugins = if allocated.actionRan then Some(allocated.names) else None,
                // 项目绑定批（2026-11-29）：绑定随记录落盘——续聊/复活腿据此**复原**
                // 同一绑定（否则续聊会话会退回「无绑定」的旧门，设备项目立刻被拒）。
                projectBinding = projectBinding,
                // origin 标记（v2.1 阶段 1）：受委托腿随记录落 delegated-by。
                delegatedBy = delegatedBy,
                // G1 编排模式初值（delegate-ui 批 2026-10-08）：内置腿 spawn 恒 single
                // （delegate 内首调 Subagent/Subtask/AgentFlow 后由记账点惰性升级——
                // 写点见 DelegateRegistry.upgradeOrchestrationMode）。Mail 续聊复活腿
                // 同点复用（本函数是唯一 spawn 记录点）⇒ 新会话同样拿到初值。
                orchestrationMode = Some(DelegateRegistry.ModeSingle),
                // 执行形态落记录（spawn 时终身属性；本批起参数决定 ⇒ 恒有值）。
                mode = Some(modeDecision.mode),
                // 续命血缘（会话续命名与位修正批 2026-11-03）：派生腿落原 delegate id
                // （审计 + 显示面）；新鲜派发/原位续 = None（零字段，旧行字节不变）。
                resumedFrom = resumedFrom,
                roundNo = Some(1),
                roundId = Some(spawnRoundId)
              )
            )
            DelegateRoundLedger.openSpawnRound(subagentId, spawnRoundId, effectiveWs)
          }
          .handleErrorWith(e => logger.warn(s"DelegateRegistry.put failed: ${e.getMessage}").void)
        // ⑤A 链存储：spawn 行（cwd/执行器——N1 与 #1228 的数据源）；#1226 增分配
        // 摘要字段（plugins 集 + 模式词——结构帧可查，零新建存储）。
        _ <- IO
          .blocking(
            ChainStore.appendSync(
              ChainStore.keyFor(taskId, subagentId),
              "delegate-spawn",
              ChainStore
                .delegateSpawnPayload(
                  subagentId,
                  ExecutorRegistry.DefaultId,
                  project,
                  effectiveWs,
                  plugins = if allocated.actionRan then Some(allocated.names) else None,
                  // 双模式批：dispatcher 本体零插件 = 显式 dispatcher-off 审计词
                  // （Inert 族——「模式性豁免」非故障；kernel 未判定腿保持旧规则）。
                  allocation =
                    if allocated.actionRan then Some(allocated.mode)
                    else if isDispatcher then Some("dispatcher-off")
                    else None,
                  // 归属修复批（2026-10-30）：设备项目直用 workspace 座位落行
                  // （additive 键 workspaceSeat——执行形态面板「直接使用工作区」标注
                  // 的数据源；本机项目恒 None，旧行字节不变）。
                  workspaceSeat =
                    if sessionDevice.isDefined then sessionDeviceWorkspace
                    else None
                )
                .deepMerge(
                  // 续命血缘（会话续命名与位修正批 2026-11-03）：派生腿落 resumedFrom 键
                  // （链账本可查「这一代派生自谁」）；新鲜派发零键（旧行字节不变）。
                  resumedFrom.map(r => io.circe.Json.obj("resumedFrom" -> r.asJson)).getOrElse(io.circe.Json.obj())
                )
                .deepMerge(
                  // 附件传输批（2026-11-05）：台账/面板可观测面——本 delegate 带了哪些附件
                  // （名字 + 字节数 + sha256 + 类型 + 图片旗 + 副本落点）。空计划零键
                  // （未带附件的旧行字节不变）。
                  if attachmentPlan.isEmpty then io.circe.Json.obj()
                  else io.circe.Json.obj("attachments" -> DelegateAttachments.summaryJson(attachmentPlan))
                )
            )
          )
          .handleErrorWith(e => logger.warn(s"ChainStore delegate-spawn line failed: ${e.getMessage}").void)
        // N1 刀1（v3 §6/A3 宿主挂载腿）：spawn 成功即挂 delegate 作用域宿主——FlowMapStore
        // openScope（`<基工作区>/.nebflow/flow-maps/<会话id>/`）＋ NodeEngine 实例（自根：
        // rootSessionId = 会话 id，节点 out=Nebula 投 delegate 本人）。存储锚 = 基工作区
        // （`workspace` 参数——判是腿的 worktree 只作座位不作存储根，台账寿命长于 worktree）。
        // fail-soft：挂载失败只 WARN，绝不拖垮 delegate 本体（刀1 面 additive——工具面在刀2
        // 接入作用域；「查无作用域图」在刀2 有显式报错形态）。
        _ <-
          nebflow.core.project.DelegateFlowHosts
            .mount(
              delegateId = subagentId,
              project = project,
              baseWorkspace = workspace,
              engineCwd = effectiveWs,
              system = system,
              resources = resources,
              wsSend = Some(childWsSend)
            )
            .handleErrorWith(e =>
              logger
                .warn(s"delegate flow-host mount failed (delegate continues without a scope map): ${e.getMessage}")
                .as(None)
            )
        // 派发即落账（防断链片 1b）：与外部执行器腿、跨设备腿共用同一函数
        // `DelegateLedgerReconcile.recordDispatchSync`（锚点解析口径只有一处）；
        // 写入失败/条目缺失必须留痕，不再静默吞掉。
        _ <- IO
          .blocking(
            DelegateLedgerReconcile.recordDispatchSync(
              taskId,
              subagentId,
              effectiveWs,
              ExecutorRegistry.DefaultId
            )
          )
          .flatMap {
            case Right(_) => IO.unit
            case Left(reason) =>
              logger.warn(s"[delegate-dispatch] ledger binding miss for '$subagentId': $reason")
          }
        _ <-
          if protectedMode then IO.unit
          else
            resources.subAgentTaskStore
              .updateRun(parentSessionId.getOrElse(""), subagentId, spawnRunId, executionStatus = Some("running"))
              .flatMap(_.fold(reason => IO.raiseError(new IllegalStateException(reason)), _ => IO.unit))
        _ <-
          if protectedMode then IO.unit
          else subagentRef ! AgentCommand.UserInput(resolvedBrief, Some(adapterRef))
      yield Right((subagentId, ack))
      attempt
        .onError { case error =>
          val protectedFailure =
            if !protectedMode then IO.unit
            else
              resources match
                case shared: SharedResources =>
                  val reason = s"spawn failed: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}"
                  shared.activeProtectedAttempt(subagentId).flatMap {
                    case Some((handle, runner)) =>
                      ProtectedAgentExecution.suspendOwned(handle, runner, reason).attempt *>
                        shared.subAgentTaskStore
                          .projectProtectedInterrupted(parentSessionId.getOrElse(""), subagentId, spawnRunId, reason)
                          .attempt
                          .void
                    case None => IO.unit
                  }
                case _ => IO.unit
          (if protectedMode then protectedFailure
           else
             resources.subAgentTaskStore
               .completeRun(
                 parentSessionId.getOrElse(""),
                 subagentId,
                 spawnRunId,
                 "failed",
                 reason = Some(s"spawn failed: ${error.getMessage}"),
                 incomplete = true,
                 notifyParent = false
               )
               .attempt
               .void
          ) *> cleanup.get.flatten.void
        }
        .onCancel(
          (if protectedMode then IO.unit
           else
             resources.subAgentTaskStore
               .completeRun(
                 parentSessionId.getOrElse(""),
                 subagentId,
                 spawnRunId,
                 "failed",
                 reason = Some("Spawn admission cancelled"),
                 incomplete = true,
                 notifyParent = false
               )
               .attempt
               .void
          ) *> cleanup.get.flatten.void
        )
    }

  end spawnWithPlugins

end DelegateTool
