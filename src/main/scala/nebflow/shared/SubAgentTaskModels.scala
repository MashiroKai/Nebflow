/* 严格DAG第⑥步第三批A裁定(dwfq-5c7a31ea-1,R-G/M4):本文件为 shared 承载件——SubAgentTask
 * 案例类与伴生 codec 自 nebflow/agent/SubAgentTaskStore.scala 剪出下沉(整块逐字,含字段注释;
 * 零 nebflow 运行时依赖,先例 PeerModels/DropboxModels)。斩断 core→agent 边;agent/core 内
 * 引用改指本包。 */
package nebflow.shared

import io.circe.{Codec, Decoder, Encoder}

case class ChainLossMember(
  taskId: String,
  description: String,
  status: String,
  lastErrorFirstLine: String,
  at: Option[Long] = None
)

object ChainLossMember:
  given Encoder[ChainLossMember] = Encoder.derived

  given Decoder[ChainLossMember] = Decoder.instance { c =>
    for
      taskId <- c.get[String]("taskId")
      description <- c.get[Option[String]]("description").map(_.getOrElse(""))
      status <- c.get[Option[String]]("status").map(_.getOrElse("failed"))
      lastErrorFirstLine <- c.get[Option[String]]("lastErrorFirstLine").map(_.getOrElse(""))
      at <- c.get[Option[Long]]("at")
    yield ChainLossMember(taskId, description, status, lastErrorFirstLine, at)
  }

case class ChainLossSummary(
  count: Int,
  members: List[ChainLossMember]
)

object ChainLossSummary:
  given Encoder[ChainLossSummary] = Encoder.derived

  given Decoder[ChainLossSummary] = Decoder.instance { c =>
    for
      count <- c.get[Int]("count")
      members <- c.get[Option[List[ChainLossMember]]]("members").map(_.getOrElse(Nil))
    yield ChainLossSummary(count, members)
  }

/**
 * Persisted metadata for a sub-agent task (Delegate family — the SubTask *kind*
 *  is retired as of 批次 B3/B4; `source` still distinguishes the tracks).
 *
 * Written at spawn time, updated on completion/failure, used for:
 *  - Crash recovery: if the process restarts, tasks in `Running` status
 *    can be resumed or their parent agent notified.
 *  - Observability: the frontend can show sub-agent task status.
 *  - Auto-retry: the parent agent can look up the original prompt to
 *    re-delegate after a retryable failure.
 */
case class SubAgentTask(
  taskId: String, // = subagentId (delegate-xxx / subtask-xxx)
  parentSessionId: String,
  agentName: String,
  prompt: String,
  description: String,
  status: String, // "running" | "completed" | "failed" | "restarting" | "ready-to-merge" | "cancelled"
  retryCount: Int, // how many times restarted by supervisor
  spawnedAt: Long, // epoch millis
  completedAt: Option[Long], // epoch millis
  lastError: Option[String], // last error message if failed
  source: String, // "delegate" | "subagent" (子代理轨) | "subtask"（历史工人轨，旧盘行兼容）
  /**
   * #692（网络不可达退避等待修批，2026-10-21 作者令）：**当前 status 的写入时刻**
   * （epoch millis）。重启屏障 watchdog 的判据输入——status=restarting 且 statusAt
   * 距今超阈值且 registry 无活体 ⇒ 重启屏障僵死（10-21 实测 7.5h 僵尸：引擎在
   * respawn 半途重启，"restarting" 行既无 actor 接管也无人终态化）。每次
   * updateStatus 刷新。Option + 缺键容忍解码（旧盘文件无此键 = None ⇒ watchdog
   * 跳过该行，保守不误杀）。
   */
  statusAt: Option[Long] = None,
  /**
   * 监督链自动恢复批（2026-10-22 作者令）：**boot 复活腿已用次数**。引擎重启时在飞
   * 的 delegate 由 SubAgentStartupRecovery 复活腿从 transcript checkpoint 续跑（同
   * id），每次复活 +1；达 `Defaults.DelegateRevivalMaxPerTask` 后不再复活、落既有
   * 收殓链（running → failed + 父通知）。Option + 缺键容忍解码（旧盘文件无此键 =
   * None ⇒ 视为 0，存量行全额预算）。
   */
  revivalCount: Option[Int] = None,
  /** 最近一次 boot 复活时刻（epoch millis；observability 读数面，判据不用）。 */
  revivedAt: Option[Long] = None,
  /**
   * 双模式批（2026-10-28 · 设计 §7.3）：spawn 时判定的执行形态（kernel|dispatcher）
   * ——与 DelegateRegistry.Record.mode 同源同值（spawn 点双写）。`None` = 未判定
   * （总闸关时代存量行）＝消费方按 kernel 折叠（缺省解码 kernel，存量零迁移）。
   */
  mode: Option[String] = None,
  /**
   * Silent-completion diagnostics: the structured terminal diagnostic written on
   * the completed leg when the final assistant turn carried no usable text, e.g.
   * "[delegate-diagnostic] no-final-text; turns=3; toolCalls=0; commits=0;
   * changedFiles=0; empty-run" ("empty-run" suffix = completed with zero tool
   * calls, zero commits and zero text — an empty run, not a clean completion).
   * `None` = the final turn had real text. Lives beside `lastError` (which stays
   * None on completed rows). Option + missing-key tolerant decode (older on-disk
   * files lack the key = None; zero migration).
   */
  diagnostic: Option[String] = None,
  /** Execution identity, independent of report delivery generations. */
  runId: Option[String] = None,
  committedRevision: Option[Long] = None,
  rootSessionId: Option[String] = None,
  executor: Option[String] = None,
  /** Execution completion is not a business-success assertion. */
  executionStatus: Option[String] = None,
  activityAt: Option[Long] = None,
  activityKind: Option[String] = None,
  activityLabel: Option[String] = None,
  /** References existing session/output storage; never a second result body. */
  resultRef: Option[String] = None,
  terminalReason: Option[String] = None,
  incomplete: Option[Boolean] = None,
  notificationId: Option[String] = None,
  notificationPending: Option[Boolean] = None,
  toolCallId: Option[String] = None,
  suspectedLostTerminal: Option[Boolean] = None,
  /**
   * 失败账本注入消费时间戳（epoch millis；监督链下回合随单注入批）：
   * `None` = 尚未向调用者下一回合注入；写入一次即不再重复注入（幂等）。
   */
  lossDeliveredAt: Option[Long] = None,
  /**
   * 有损完成判词（tainted done）：delegate 完成收尾时从其子台账实读到的
   * `failed`/`interrupted` 成员摘要；子台账无丢失或缺失/不可读时为 `None`。
   */
  chainLoss: Option[ChainLossSummary] = None
)

object SubAgentTask:
  given Encoder[SubAgentTask] = Encoder.derived

  /**
   * 手写 Decoder（不用 derived）：`statusAt` 是后加字段，derived 解码对**缺键**
   * 会判失败（circe Scala 3 派生不吃 Scala 默认值）⇒ 旧盘任务文件整文件解析失败
   * = 该父会话全部任务行被静默丢弃（readTasksSync 失败回 Nil）。`c.get[Option[...]]`
   * 对缺键天然得 None（DelegateRegistry 手写游标同款先例）——旧文件零迁移照读。
   */
  given Decoder[SubAgentTask] = Decoder.instance { c =>
    for
      taskId <- c.get[String]("taskId")
      parentSessionId <- c.get[String]("parentSessionId")
      agentName <- c.get[String]("agentName")
      prompt <- c.get[String]("prompt")
      description <- c.get[String]("description")
      status <- c.get[String]("status")
      retryCount <- c.get[Int]("retryCount")
      spawnedAt <- c.get[Long]("spawnedAt")
      completedAt <- c.get[Option[Long]]("completedAt")
      lastError <- c.get[Option[String]]("lastError")
      source <- c.get[String]("source")
      statusAt <- c.get[Option[Long]]("statusAt")
      revivalCount <- c.get[Option[Int]]("revivalCount")
      revivedAt <- c.get[Option[Long]]("revivedAt")
      mode <- c.get[Option[String]]("mode")
      diagnostic <- c.get[Option[String]]("diagnostic")
      runId <- c.get[Option[String]]("runId")
      committedRevision <- c.get[Option[Long]]("committedRevision")
      rootSessionId <- c.get[Option[String]]("rootSessionId")
      executor <- c.get[Option[String]]("executor")
      executionStatus <- c.get[Option[String]]("executionStatus")
      activityAt <- c.get[Option[Long]]("activityAt")
      activityKind <- c.get[Option[String]]("activityKind")
      activityLabel <- c.get[Option[String]]("activityLabel")
      resultRef <- c.get[Option[String]]("resultRef")
      terminalReason <- c.get[Option[String]]("terminalReason")
      incomplete <- c.get[Option[Boolean]]("incomplete")
      notificationId <- c.get[Option[String]]("notificationId")
      notificationPending <- c.get[Option[Boolean]]("notificationPending")
      toolCallId <- c.get[Option[String]]("toolCallId")
      suspectedLostTerminal <- c.get[Option[Boolean]]("suspectedLostTerminal")
      lossDeliveredAt <- c.get[Option[Long]]("lossDeliveredAt")
      chainLoss <- c.get[Option[ChainLossSummary]]("chainLoss")
    yield SubAgentTask(
      taskId,
      parentSessionId,
      agentName,
      prompt,
      description,
      status,
      retryCount,
      spawnedAt,
      completedAt,
      lastError,
      source,
      statusAt,
      revivalCount,
      revivedAt,
      mode,
      diagnostic,
      runId,
      committedRevision,
      rootSessionId,
      executor,
      executionStatus,
      activityAt,
      activityKind,
      activityLabel,
      resultRef,
      terminalReason,
      incomplete,
      notificationId,
      notificationPending,
      toolCallId,
      suspectedLostTerminal,
      lossDeliveredAt,
      chainLoss
    )
  }
end SubAgentTask
