# LLM 失败静默自恢复 · 设计初衷固化与现状差距

本文固化作者关于「LLM 失败的静默自恢复」的设计初衷（原话逐字＋时刻），并对照现状给出差距表。本篇是**设计记录**：只固化意图与现状，不改行为；后续实施另行拆批（见 §十）。现状核对基于 feat/base 基点 c7ec7bb28 的只读代码核对，全部论断带路径＋行号锚点。

## 一、作者原话（逐字）

2026-12-02 00:43（控制台渠道）：

> 「我知道我们之前为什么llm失败没有通知你了 这是我设计使然 因为我觉得这种失败你是无能为力的 所以我设置了llm卡片 让用户要么切provider 要么就等着恢复 然后我觉得可以等着恢复的退避的最长时间就5分钟 同时网络波动而导致的LLM失败 这个也应该纳入 反正就是自己静默尝试恢复 以及加上用户手动恢复加上切provider的设计 都不需要通知你 但是agentcontrol可以查就行 并且这个设计要固化下来记录我的设计初衷」

## 二、设计初衷

（本节为派发席理解，与上节原话分栏。）

LLM 调用失败是**基础设施故障，不是任务失败**：主会话（Nebula）对这类失败无能为力——它既修不了网络，也换不了供应商——所以通知它没有意义，反而把一件引擎自己能闭环的事变成上游的负担。作者的设计是把恢复责任放在三处：

- **引擎侧**：自己静默尝试恢复——自动退避重试，「可以等着恢复的退避的最长时间就 5 分钟」，网络波动导致的失败（连接重置、分块流读断、超时）同样纳入这个静默恢复面；
- **用户侧**：一张 LLM 卡片，用户要么切 provider、要么等着恢复，另加用户手动恢复入口；
- **上游侧**：整个恢复过程不通知主会话；可观测不靠通知，靠 AgentControl 查询。

这句话同时是对既有设计方向的**收口确认**：#692 网络不可达退避等待（2026-10-21 作者令）、provider 故障零向上通知（2026-11-05 作者令）、LLM 失败卡片（2026-11-21 卡片批）、配置变更自动唤醒（2026-12-01 frozen-auto-wake 批）都是同一初衷的分步落地。本令把它们固化成一句权威表述，并把当时尚未覆盖的面（整流静默、监督回执注入面）划进来。

## 三、六条要求

按派发席理解，原话拆成六条可核对的要求：

1. **适用范围**：LLM 调用失败——服务商不可用／报错／限流／模型流停摆，以及**网络波动导致的失败**（连接重置、分块流读断如 `chunked transfer encoding, state: READING_LENGTH`、超时）。
2. **不通知主会话（Nebula）**：不注入系统提醒、不发冻结通知、不进它的收件箱。作者初衷：这类失败 agent 无能为力，通知它没有意义。
3. **引擎静默自恢复**：自动重试，退避最长 5 分钟（派发席理解＝**单次退避间隔上限 5 分钟**；到顶后按 5 分钟一次继续试，直到恢复或用户改选）。
4. **用户面**：一张 LLM 卡片，三个动作——切 provider／等着恢复／手动恢复。
5. **可观测**：AgentControl list／status 能查到会话的恢复状态（退避等待、第几次、自何时、最后一次错误）。
6. **根会话与后台会话同一套口径。**

## 四、术语定义

| 术语 | 定义与判定单点 |
|---|---|
| LLM 卡片 | LLM 失败卡片，非阻塞卡：后端发 `llmFailure` 组快照帧即返回、不等用户答复；恢复（组内代理下一次成功调用）发 `llmFailureRecovered` 收卡。前端渲染 `src/main/resources/web/js/llmFailureCard.js`，后端运行时 `src/main/scala/nebflow/llm/LlmFailureCard.scala` |
| 服务商不可用 | 引擎侧有两张归因表：① 卡面失败分类（`llm-network`／`llm-transient`／`llm-overloaded`／`llm-ratelimit`／`llm-auth`／`llm-timeout`／`llm-schedule-window`，LlmFailureCard.reasonCardClass）；② delegate 冻结收容码 `llm-failure` 内的故障族（`model-unavailable`／`auth-subscription`／`quota-balance`／`upstream-5xx`／`connect-timeout`／`format-rejected`／`rate-limited`，ProviderFault.Family） |
| 静默自恢复 | 引擎不经主会话、不经作者的自动恢复链：退避等待（waiting-network）或错误冻结到期自动续跑（ErrorFrozen + CheckFreezeGate），恢复即继续原会话 |
| 错误冻结（ErrorFrozen） | transient 类 LLM 失败不 fail-fast，转冻结态：冻结期间零 LLM 调用，`resumeAt` 到期由 CheckFreezeGate 续跑，条件未消除再入冻结（天然闭环） |
| waiting-network | 网络不可达＋上游 5xx 的统一「可等待」判据（Fallback.isWaitingRetryableExhaustion）：不进终态、不烧重试预算，进指数退避等待（5s 起 ×3，封顶 300s），面板显式状态 `waiting-network` |
| 整流静默守卫（600s） | 整条流无进展的外层看门狗（Defaults.LlmStreamNoProgressTimeoutSec=600）：抛裸 TimeoutException，在 per-provider 错误处理之外——现分类 Permanent，整轮 fail-fast |
| 内层看门狗 | per-provider 两相看门狗：首 token 90s＋流内静默 120s，第二相抛类型化 StreamInactivityTimeout＝Transient（可整轮干净重发） |
| seam guard | 中途已出内容禁换槽护栏：已产出分片不可召回，同流禁 provider 拼接（interface.scala:1477-1488） |
| 监督回执 | 带 `supervisionReceipt` 标记的 delegate 冻结回执（2026-11-29 监督回执批）：作为监督数据注入父会话邮箱，重放面/丢弃面豁免 |
| FreezeNotice 静默族 | provider 故障族（`llm-failure`／`cancelled-by-quota`）＝零向上通知（Tier.Silent）；确定性缺陷（tool-failure／engine-fault）＝升级一条聚合告警（Tier.Escalate） |
| AgentControl | Nebula 专用后台 agent 管控工具（list／status／cancel／restart），与控制台面板快照同一冻结真相单点（FreezeTruth） |

## 五、现状核对：差距总表

### 5.0 作者裁定 × 现状 × 差距

| # | 作者裁定 | 现状 | 判定 | 差距/证据 |
|---|---|---|---|---|
| 1 | 网络波动导致的 LLM 失败纳入静默自恢复 | 两面在位：网络不可达＋5xx ⇒ waiting-network 退避等待；传输类断流（chunked/reading_length 等）⇒ error-freeze 10-30s 自动续跑 | **已符合** | AgentProcessing.scala:209-256、402-430；fallback.scala:191-215、414-430 |
| 2 | 可以等着恢复的退避最长 5 分钟（到顶按 5min 继续试） | waiting-network 退避 5s→15s→45s→135s→**封顶 300s 且收敛在 max 不再增长**，每轮到点续跑、绝不终态化 | **已符合** | AgentActor.scala:154-178（WaitingNetworkBackoffBaseMs=5_000、Max=300_000） |
| 3 | 自己静默尝试恢复（服务商不可用/限流/流停摆族） | 过载/限流 ⇒ 重试 1 次＋冻结续跑；typed 流停摆（120s）⇒ 同重试链；全链临时性穷尽 ⇒ 冻结等待。**例外：600s 整流静默判 Permanent 直接 fatal，零恢复腿** | **部分符合** | 差距见 7.2③；AgentActor.scala:44-96；interface.scala:1791-1812；fallback.scala:410-411 |
| 4 | 不需要通知你（主会话） | FreezeNotice 静默族零向上通知在位；**但 2026-11-29 监督回执批把带标记的冻结回执注入父会话**；600s fatal 也走 WS error/失败通知 | **不符（监督回执注入面与本令冲突）** | 差距见 7.2①；FreezeNotice.scala:28-37、198-227；DelegateFreeze.scala:374-437 |
| 5 | 用户手动恢复＋切 provider 的设计 | 卡片：等待✓＋换模型✓（组级切换）；手动恢复在**面板/错误族 UI**（唤醒钮、重试/放弃、配置变更自动唤醒），卡片上无手动恢复钮 | **部分符合** | 差距见 6.1④；llmFailureCard.js:381-427；freezeState.js:94-99；errorRecovery.js:1-27 |
| 6 | agentcontrol 可以查就行 | list/status 有 status/stuck?/phase/retries/last error＋冻结块（frozen/kind/needsHuman/autoRecoverable/wakeable/reasonWire/since），与面板同一 FreezeTruth 单点；**600s fatal 后 actor 归 idle，无「上轮以 llm-failed 终」的恢复状态行可查** | **部分符合** | 差距见 8.1②；AgentControlTool.scala:22-61；WebSocketRoutes.scala:3966-4089 |
| 7 | 根会话与后台会话同一套口径 | 冻结/续跑机制 root/ask/delegate 通用（同会话两断法两命运为铁证）；但 root 无 boot 断点续跑腿、turn 级 fatal 后无半自动续跑 | **部分符合** | 差距见 7.2④；P0 报告 §2.5（ask-8346 铁证）；core/ResumeHandoff.scala 接线四处全在 agent/delegate 侧 |

## 六、现状核对展开：卡片与「服务商不可用」归类

### 6.1 LLM 卡片（前后端实现）

① **后端运行时**（`src/main/scala/nebflow/llm/LlmFailureCard.scala`）：

- 非阻塞设计：与阻塞式 ModelUnavailableCard（raiseAndAwait 等用户答复）对照，本运行时**发帧即返回**，调用方（引擎重试/冻结）不等用户（:15-31）。这正是「要么切 provider 要么就等着恢复」都不阻塞引擎的机械基础。
- 聚合键＝层级＋模型（作者第 3 轮裁定）：同层级同模型多代理只出一张卡（:21-22、:47）；层级判定 layerOf（root/team/subtask，:50-51）。
- 恢复闭环：组内代理下一次成功调用 ⇒ 移出组；组清空发 `llmFailureRecovered` 收卡（recordSuccess，:232-244）。收卡钩子接在 LlmComplete（AgentProcessing.scala:126-133）。
- 失败分类投影单点：reasonCardClass（:83-91）、时段窗受限 llm-schedule-window 单点（:153、:159-166）。

② **前端卡片**（`src/main/resources/web/js/llmFailureCard.js`）：

- 三个动作面：**等待**按钮（点下只改状态行「已选择等待，引擎继续自动重试」，不发任何答复，:385-389）；**模型下拉＋换模型**（经 saveModel＝modelPanel.saveSlotPreferredModel 同一写入口落盘，同层级同模型的所有代理组级一并切换，:393-424）；**复制**（脱敏完整错误，:114-131、:282-333）。
- 卡面分类七值 FAILURE_CLASS（:13-23）；窗口受限型专用卡态（等待/换模型都不给，规则＝等待不降级；窗口结束引擎重试成功自动清卡，:429-536）。
- 显式关闭控件（.llm-failure-close）＋同组失败期内不再复出（dismiss store，:195-203、:228-231）。

③ **后台任务服务商失败组卡**（`src/main/resources/web/js/providerFailureStatus.js`）：后台任务的 provider 失败组已收编进 llm 卡族（作者令「这些通知不都应该用 llm 卡吗」，:6-15），呈现五型标题 availability／shape／config／transport／unattributed（:33-47）；恢复即整组摘除。

④ **差距（手动恢复）**：作者三动作中的「手动恢复」目前在**面板/错误族 UI** 而不在卡片上——面板行唤醒钮（freezeState.js:94-99 wakeableOf；store 台账行 wakeable 恒 true，:334-347）、错误族 amber UI 的重试/放弃按钮（errorRecovery.js:1-27）、配置变更自动唤醒（FrozenAutoWake.scala，2026-12-01 批）。LLM 卡片本身只有等待/换模型/复制/关闭，无「立即手动恢复」按钮。是否把手动恢复上卡（对等待中的会话发一次立即续跑）属实施批裁定项。

### 6.2 哪些错误被归为「服务商不可用」

① **卡面分类**（LlmFailureCard.reasonCardClass，LlmFailureCard.scala:83-91）：

| 判定输入（FailoverReason） | 卡面线值 |
|---|---|
| Auth | llm-auth |
| RateLimit | llm-ratelimit |
| Overloaded | llm-overloaded |
| Timeout | llm-timeout |
| NetworkUnreachable／ConnectionReset | llm-network |
| ServerError／EmptyStream／ProviderError | llm-transient |
| 时段窗全受限（ModelScheduleRestrictedError） | llm-schedule-window |

② **delegate 冻结收容码 `llm-failure` 的故障族**（ProviderFault.scala:41-105，判定表 Table :124 起）：model-unavailable（配置失效，不是供应商挂了）、auth-subscription、quota-balance、upstream-5xx、connect-timeout、format-rejected、rate-limited；裁定两值：可恢复（零通知、原地冻结、退避重试至恢复）vs 真失败（DeterministicDefect，照常通知）。

③ **分类源头**（Fallback.classifyError，fallback.scala:164-468）：结构化 HttpError 按状态码（401/403→Auth、404→ModelNotFound、429→RateLimit、5xx→ServerError、529→Overloaded、400→Format）；类型化网络不可达判据不看关键词、沿 cause 链下钻 JDK 异常（:191-215）；传输类文本判据含 `chunked`／`transfer encoding`／`reading_length`／`unexpected eof` 等（:414-424）；**裸 java.util.concurrent.TimeoutException→Permanent**（:410-411）——600s 整流守卫的终态判处点；配额类分层（429＋上游码 1308/1310＝计划性额度，Permanent＋quota 标志，:116-173）。

## 七、现状核对展开：退避与走别的路径的失败

### 7.1 退避策略与上限实际数值

| 恢复族 | 触发判据 | 退避/预算 | 封顶 | 证据 |
|---|---|---|---|---|
| waiting-network 退避等待 | 网络不可达＋5xx 全链穷尽（isWaitingRetryableExhaustion） | 5s 起 ×3（5/15/45/135/300s） | **300s＝5min，收敛后每轮 5min 一次继续试，无放弃轮** | AgentActor.scala:154-178；AgentProcessing.scala:239-256 |
| 传输类 error-freeze | ConnectionReset 族（chunked/reading_length…） | 10s＋0-20s jitter | 10-30s 短退避，同 reason 连续 ≥3 次升级父干预 | AgentActor.scala:129、139；AgentProcessing.scala:412-430 |
| 过载/限流重试 | 429/529（llmFailureRetryable） | ≥5s 指数（基 2s、上限 10s）＋jitter | **OverloadRetryMax=1**；预算耗尽转冻结续跑 | AgentActor.scala:89、110-116；AgentProcessing.scala:257-297 |
| typed 流停摆重试 | StreamInactivityTimeout（120s 内层看门狗，Transient） | ≥30s | 同一 OverloadRetryMax 预算 | AgentActor.scala:71-107；interface.scala:1353-1362 |
| LlmTransient 冻结 | 预算耗尽的临时性错误 | 5-10s＋jitter | 同 reason 连续 ≥3 升级 | AgentProcessing.scala:424-430；AgentActor.scala:129 |
| ProviderDown 冻结 | 全灭闸 AllProvidersDownTimeout | 120s＋jitter | ≈探测周期 | AgentActor.scala:142 |
| 时段窗受限 | ModelScheduleRestrictedError | 等窗口 | 无退避（窗口结束引擎重试自愈） | LlmFailureCard.scala:159-166 |
| **整流静默（600s）** | 外层 no-progress 守卫 | **无退避——裸 TimeoutException→Permanent→fatal，无恢复腿** | — | interface.scala:1791-1812；fallback.scala:410-411；AgentProcessing.scala:457-520 |
| 链内单候选瞬时重试 | ConnectionReset/ReadException/Unknown 断链 | 500ms 起、×2、4s 封顶 | 默认 4 次（可 -D 覆盖） | Defaults.scala:2372-2381；fallback.scala:516-607 |
| 链轮次上限 | 全链重投 | MaxChainRounds=2；MaxTurnLlmCalls=4 | — | fallback.scala:76-88 |

**与裁定 2 的对照**：作者「可以等着恢复的退避的最长时间就 5 分钟」在 waiting-network 族已逐字落地（封顶 300s＝5min，且注释自述作者教训「等待要有节律，但绝不终态化」，AgentActor.scala:160-166）。其余族的封顶数值各不相同（10s/30s/120s），它们是「短退避多轮」的等待族而非「最长 5min」语义的适用对象；600s 停摆族完全不走退避，是本条最大的落差（见 7.2③）。

### 7.2 现在走别的路径的失败（差距集中区）

① **冻结通知注入主会话——与本令正面冲突**：

- 基线口径在位：provider 故障族（`llm-failure`／`cancelled-by-quota`）零向上通知（FreezeNotice.scala:12-37 作者令 2026-11-05 10:23/10:36 逐字入档；Tier.Silent :50-52）；解冻重放面同样丢弃静默回执（:142-196，11-06 批）。
- **2026-11-29 监督回执批**把带 `supervisionReceipt` 标记的冻结回执定为「监督数据」：重放面/丢弃面绝不碰它，**一次性注入父会话**（FreezeNotice.scala:198-205；DelegateFreeze.scala:374-382 构建单点）。产生点三处：冻结转移现场（BackoffSupervisor.scala:1438）、暂不可达/崩溃后补投（FreezeAlertSweep.scala:329）、受监督恢复后的迟到补投（DelegateFreeze.scala:502-520）。
- 时序裁定链：11-05「provider 故障不需要向上通知」→ 11-06 静默回执整段丢弃 → 11-29「静默失败没通知你是不可接受的，不满足我们的actor设计思想」引入监督回执豁免 → **12-02 00:43（本批）「都不需要通知你 但是agentcontrol可以查就行」**。后者是最新裁定：LLM 失败恢复过程连监督回执注入也不需要，可观测统一走 AgentControl。11-29 与 12-02 两令的适用边界（监督回执是否还保留给非 provider 族）需要实施批收口；对 provider 故障族，本令口径明确＝不注入。
- 今晚实测与该注入面吻合：多批 `chunked transfer encoding, state: READING_LENGTH` 冻结后主会话收到冻结通知（监督回执腿），多数自行续跑——「通知」不是恢复失败，而是注入面尚未按新令收窄。

② **看门狗 L2（TaskStuckWatcher）**：对本类失败刻意**不介入**——类④ provider-hang 判据＝本会话有在飞 LLM 请求 ⇒ 交 LLM 层三档看护（内层 120s typed 看门狗→外层 600s 整流守卫→agent 层 llm-fail 处置链），watcher 扣下破坏档（TaskStuckWatcher.scala:162-163、:201-207）。即「LLM 停摆的恢复责任在 LLM 层」是 watcher 侧的明文分工。

③ **根会话流停摆 600s 直接断轮——零自恢复**：外层整流守卫 600s（Defaults.LlmStreamNoProgressTimeoutSec=600，Defaults.scala:325；守卫接线 interface.scala:1791-1812）抛裸 TimeoutException，落在 per-provider 错误处理之外，分类 Permanent（fallback.scala:410-411）⇒ llmFailureRetryable=false（AgentActor.scala:63-65）⇒ shouldErrorFreeze=false ⇒ fatal：turn 收 Error(llm-failed)，actor 归 idle，**没有任何腿监视「上轮以 llm-failed 终」**，下一次推进只能靠外部事件（AgentProcessing.scala:457-520）。外层守卫的 Permanent 是设计选择（首块未至的 intake 盲窗要严格 fail-fast），但它同时盖住了「已收到首块后的 mid-stream 停摆」——后者按本令应纳入静默退避恢复。今晚根会话 23:01「LLM stream inactive for 600s」断轮后无自恢复即此格。旁证报告：`D:/projects/general/.batch-reports/热重启与续跑面-P0根因与P2方案__20261202_005214.md` §2.3（处置链表）、§2.5（root 无续跑腿）、§2.6（修法建议）。

④ **根会话与后台会话同一口径的残余缺口**：冻结/续跑机制本身 root/ask/delegate 通用（冻结是 actor 层语义，P0 报告 §2.5 铁证：ask-8346 同会话 22:14 网络类断流→26s 自动续跑、22:33 600s 停摆→零动作，差别只在错误分类）。缺口有二：root 会话引擎重启后的 boot 断点续跑腿不存在（ResumeHandoff 四处接线全在 agent/delegate 侧，`src/main/scala/nebflow/core/ResumeHandoff.scala`）；turn 级 fatal 后 root 无半自动续跑（同③）。

⑤ **候选台账 stale（次要）**：自动续跑腿不调 DelegateFreeze.onWoken，task-row 只在人工唤醒/复活腿归位；Mail 拒收门 canned 文案「MANUAL_RECOVERY_REQUIRED」与自动恢复现状失真（AgentFrozen.scala:335-384 续跑腿无台账回写；P0 报告 §2.6-4）。

## 八、现状核对展开：AgentControl 可见性

### 8.1 AgentControl 现在能看到什么

① **在位面**：list 表格列 sessionId/address/name/kind/status/stuck?/phase/uptime/idle/retries/task（AgentControlTool.scala:22-24）；status 详情含 state、timings、in-flight tool phase、task 摘录、retry count、last error、孤儿任务检测（:52）。冻结真相与面板同源：快照行携带 FreezeTruth 单点派生的 freeze 块（frozen/kind/needsHuman/autoRecoverable/wakeable/reasonWire/since）＋扁平兼容字段（frozenSince/frozenReason/wakeAddress）＋权威活性位 active/activeState（frozen 是其中一值）（WebSocketRoutes.scala:3966-4089；freezeState.js:25-41）。waiting-network 是显式状态（agentFrozen 帧 reason=waiting-network、registry Frozen＋frozenReason，AgentProcessing.scala:221-223）——「等待是显式状态，不是静默卡死」。

② **差距**：作者要查的四元组「退避等待、第几次、自何时、最后一次错误」中，自何时（frozenSince/since）✓、第几次（retryCount，缺省 0 且来自 taskStore；waiting-network 的等待轮数在日志行 round=、未进快照行）、最后一次错误（delegate 冻结有 frozenDetail；actor 级冻结只有 reasonWire 无 detail 槽）大体可查但 **waiting-network 的轮数/下次续跑时刻（resumeAt）不在 AgentControl 行上**；**600s fatal 后 actor 归 idle，「上轮以 llm-failed 终」无任何恢复状态行可查**（同 7.2③，恢复面与可观测面一起缺）。

## 九、今晚实测旁证（12-01 深夜—12-02 凌晨）

| 形态 | 错误文本 | 实例 | 结局 |
|---|---|---|---|
| A·传输断流 | `chunked transfer encoding, state: READING_LENGTH` | 22:14:51 起多批（ask、delegate、panel-width、canvasdiff、审计、net-layer-followups 等 7+ 例） | error-freeze(reason=network)→10-30s 退避→自动续跑；主会话收到冻结通知（7.2① 注入面） |
| B·整流静默 | `LLM stream inactive for 600s` | 22:33:14 ask-8346、23:01:52 根会话 d7c3cb54（均 glm-5.4） | 判 Permanent，零恢复，停摆到下一外部事件 |

形态 A 全部自动续跑＝静默自恢复机制在位且有效；形态 B 全部停摆＝7.2③ 差距。旁证全文见 P0 报告 §2.1/§2.3。

## 十、后续实施拆批建议（只建议，不实施）

按「先堵零恢复的格、再收通知面、最后补可观测」排序，全部须另批实施并过各自验收：

1. **600s mid-stream 停摆降级为可等待类**（对应差距 7.2③）：外层守卫 Permanent 只保留给 intake 盲窗（首块未至），「已收到首块后的 mid-stream 静默」（判据＝既有 gotFirst 信号）改判 waiting-network 式冻结退避，复用既有 CheckFreezeGate 闭环；按作者 5min 语义，其退避封顶应统一到 300s 一族（现全引擎唯 waiting-network 达标）。风险：整轮重发大上下文的 token 烧耗（2026-08-18 定 OverloadRetryMax=1 的理由）——封顶次数需显式设限（P0 报告 §2.6-1 建议 ≤2）并跑负控。
2. **内层 typed 看门狗先响**：内层 120s StreamInactivityTimeout→Transient→既有 ≥30s 退避重试链自动接管，根本轮不到外层 600s；前提＝先定位「内层异常零上浮」的消费侧压制点（P0 报告 §2.6-2，属修 bug 不是改设计）。
3. **通知面按本令收口**（对应差距 7.2①）：provider 故障族的监督回执注入面按 12-02 令收窄（不注入、AgentControl 可查）；与 11-29 令的边界（非 provider 族的监督回执保留与否）请作者裁。同步核 600s fatal 的 WS error/失败通知是否也归静默族。
4. **AgentControl 补恢复四元组**（对应差距 8.1②）：快照行补 resumeAt（下次续跑时刻）与等待轮数；fatal 后留「上轮以 llm-failed 终」的查询行（actor 已 idle 的形态要想好承载位置）。
5. **根会话 fatal 半自动续跑＋boot 续跑腿**（对应差距 7.2④）：轻方案＝resume 提示腿（下次外部事件时带人话横幅，不自动开轮）；重方案＝root 纳入 error-freeze（FreezeScheduler 已全局扫描，驱动现成）；boot 断点续跑可评估已有未并实现（feat/hot-restart-restore 91ded6dcb，P0 报告 §六）。手动门不动。
6. **手动恢复上卡（裁定项）**：作者三动作含手动恢复；现状在面板不在卡片。是否在 LLM 卡片对等待中的组加「立即恢复」动作（触发一次即时续跑），属 UX 裁定，实施批前请作者点头。
7. **台账回写**（对应差距 7.2⑤）：自动续跑腿补 DelegateFreeze.onWoken 或最小 task-row 归位；Mail 拒收门文案如实读现值分叉（P0 报告 §2.6-4，低风险机械补写）。
8. **故障转移面不翻案**：fallback 废除批（2026-11-18）是设计裁定，preferred 单根维持；若要开「同 provider 姊妹模型」受限槽（仅整轮边界换、seam guard 不破），需作者单独裁定（P0 报告 §2.6-5）。

## 十一、固化口径

本设计初衷自本文件落仓起为权威表述：LLM 调用失败（含网络波动）＝引擎静默自恢复、退避最长 5 分钟、用户卡片三动作（切 provider／等着恢复／手动恢复）、不通知主会话、AgentControl 可查、根会话与后台同一套口径。既有实现与本口径不一致处，以 §五差距总表为准逐项收口；新改动不得重新引入「向上通知 provider 故障」「等待族终态化」两个方向的行为。
