package nebflow.core.delegate

/**
 * DelegateStaleness —— 「已失效（重启前会话）」判定单点（面板残行清理批 2026-12-05 ·
 * 作者报障「有一条 delegate 一直卡在后台智能体面板，我即使清理了也不好使」）。
 *
 * == 判什么 ==
 * 「已失效」= **无终态事实 ∧ 无待办动作 ∧ 会话不在活会话注册表**——三条同时成立。
 * 它既不是「进行中」（进程早就没了），也不是「已冻结（等唤醒）」（没有人会去唤醒它），
 * 更不是终态（没有任何完成/失败/取消事件）。旧读面把这种行折成 `frozen`/`active`，
 * 于是面板上出现一条 84 小时、点 × 还要弹「取消这个后台智能体？」的僵尸行。
 *
 * == 为什么不写盘 ==
 * 判据的每一个输入都是**现读**（注册表快照 / 任务行状态 / 记录报告槽），零新存储、
 * 零迁移：一条重启前会话的行只要被同样的事实重新判成「已失效」就恒为「已失效」，
 * 用户清理它的动作改走**非破坏性**的 `disposition` 旗（[[DelegateRegistry.setDisposition]]，
 * 记录本体原样留存）。
 *
 * == 唯一判据面 ==
 * 本件是全仓唯一的「已失效」实现：读面投影（`/api/chains` 行、`/subagent-tasks/:root`
 * 行）与清理端点（`remove-task` / `clear-stale`）共用本判据，前端**零推导**（只读
 * 投影透出的 `stale` 位）。
 */
object DelegateStaleness:

  /** 终态 status 值域（与 `SubAgentTaskStore` 的行投影同值域）。 */
  val TerminalStatuses: Set[String] = Set("completed", "failed", "cancelled")

  /**
   * 仍然「有主」的 status 值域——这些行不许判「已失效」：
   *   · `running` / `restarting`——真在飞（或引擎正在拉起）；
   *   · `pending-recovery`——**待你恢复**的动作面（面板有恢复钮；判失效等于把
   *     丢掉的恢复入口藏起来）。
   */
  val ActionableStatuses: Set[String] = Set("running", "restarting", "pending-recovery")

  def isTerminalStatus(status: String): Boolean = TerminalStatuses.contains(status)

  def isActionableStatus(status: String): Boolean = ActionableStatuses.contains(status)

  /**
   * 唯一判据（纯函数，三输入全是现读事实）。
   *
   * @param liveRunning 会话在活会话注册表里（[[DelegateLiveness]] 的 running 读数）
   * @param terminal    已有终态事实（完成/失败/取消的落定，或交付报告槽在场）
   * @param actionable  仍有待办动作（在飞 / 正在拉起 / 待人工恢复）
   */
  def of(liveRunning: Boolean, terminal: Boolean, actionable: Boolean): Boolean =
    !liveRunning && !terminal && !actionable

  /** store 任务行形态（`/api/subagent-tasks/:root` 行投影、清理端点共用）。 */
  def ofStoreRow(liveRunning: Boolean, status: String, executionStatus: Option[String]): Boolean =
    of(
      liveRunning = liveRunning,
      terminal = isTerminalStatus(status),
      actionable = isActionableStatus(status) || executionStatus.exists(isActionableStatus)
    )

  /** delegate 记录形态（`/api/chains` / `/api/delegates` 行投影、清理端点共用）。 */
  def ofRecord(liveRunning: Boolean, ownTaskStatus: Option[String], reportStatus: Option[String]): Boolean =
    of(
      liveRunning = liveRunning,
      terminal = reportStatus.exists(_.nonEmpty) || ownTaskStatus.exists(isTerminalStatus),
      actionable = ownTaskStatus.exists(isActionableStatus)
    )

  /**
   * 记录形态的现读包装：自身任务行状态取自盘面（[[DelegateVisibility.ownTaskStatusOf]]
   * 同源单点，纯读）。`liveRunning` 由调用方给（它持有 agentRegistry 快照——本件不持）。
   */
  def ofRecord(record: DelegateRegistry.Record, liveRunning: Boolean): Boolean =
    ofRecord(
      liveRunning = liveRunning,
      ownTaskStatus = DelegateVisibility.ownTaskStatusOf(record),
      reportStatus = record.reportStatus
    )

end DelegateStaleness
