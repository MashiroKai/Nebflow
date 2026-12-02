package nebflow.agent

import cats.effect.IO

/**
 * PendingAskSessionGate —— pending-ask 启动对账的「请求方会话死活」判定面（fix3618）。
 *
 * 判定依据（任务书钉死）：**请求方会话终态或查无此会话** ⇒ 死（可清除）；绝不是
 * 「重启过」或「年龄大」。仍非终态（running / pending-recovery / interrupted / 冻结
 * 座位等）⇒ 存活——迟到答复与复活会话仍可能唤醒该请求，条目必须保留（现行
 * 「slot retained for a late answer」语义与 D-8 重装数据面对存活条目逐字节不变）。
 *
 * 按 sourceSession 形态分流（前缀权威单点引用）：
 *   - `delegate-`（DelegateSessions.Prefix，DelegateJudge.scala）：任务行
 *     SubAgentTaskStore.findByTaskId（全目录盘扫）——行 status 终态
 *     （completed/failed/cancelled/removed）⇒ 死；running/pending-recovery/restarting
 *     等非终态 ⇒ 活（interrupted 投影为 pending-recovery，可复活 ⇒ 活）。
 *     查无任务行时看登记表 DelegateRegistry.find：取消墓碑（cancelRequestedAt）⇒ 死；
 *     在册无行（persistent 座位）⇒ 保守活；两处皆无 ⇒ 查无此会话 ⇒ 死。
 *   - `node-` / `dispatcher-`（NodeEngine.SessionPrefix / ProjectActor.DispatcherSessionPrefix）：
 *     flow-map 落盘事实探针（[[nebflow.core.project.FlowMapNodeProbe]]）——终态
 *     节点（NodeLifecycle.Terminal）⇒ 死；非终态 ⇒ 活；查无节点 ⇒ 死。
 *   - 其余形态（root 会话等，无盘面台账）：**保守判活**（None）＝现行行为，不误清。
 */
object PendingAskSessionGate:

  /** delegate 任务行死集（SubAgentTaskStore.projectedStatus 投影后的行值域）。 */
  private val delegateTerminalStatuses = Set("completed", "failed", "cancelled", "removed")

  private val DelegatePrefix = nebflow.core.delegate.DelegateSessions.Prefix
  private val NodePrefix = nebflow.core.project.NodeEngine.SessionPrefix
  private val DispatcherPrefix = nebflow.core.project.ProjectActor.DispatcherSessionPrefix

  /**
   * 生产装配：disk 探针一次构建 + 任务行面注入（nebflow.core.SubAgentTaskStorePort = 生产
   * SharedResources.subAgentTaskStore；测试可注入桩）。
   */
  def production(subTasks: nebflow.core.SubAgentTaskStorePort): IO[String => IO[Option[String]]] =
    nebflow.core.project.FlowMapNodeProbe.diskProbe().map(probe => requesterGone(subTasks, probe))

  /**
   * 判定面：`Some(detail)` = 请求方会话已终态／查无此会话（detail 供审计与回执行）；
   * `None` = 存活或判据外（保守保留）。逐腿 best-effort：判定面自身异常按 None（活）
   * 处理——清除是删数据的事，判不准时绝不删。
   */
  def requesterGone(
    subTasks: nebflow.core.SubAgentTaskStorePort,
    nodeProbe: String => IO[Option[String]]
  ): String => IO[Option[String]] =
    sid =>
      if sid.startsWith(DelegatePrefix) then delegateGone(subTasks, sid)
      else if sid.startsWith(NodePrefix) || sid.startsWith(DispatcherPrefix) then nodeGone(nodeProbe, sid)
      else IO.pure(None)

  /** delegate 腿：任务行 status 终态 ⇒ 死；非终态 ⇒ 活；查无行看登记表（墓碑死/在册活/皆无死）。 */
  private def delegateGone(subTasks: nebflow.core.SubAgentTaskStorePort, sid: String): IO[Option[String]] =
    subTasks
      .findByTaskId(sid)
      .handleErrorWith(_ => IO.pure(None))
      .flatMap {
        case Some(row) =>
          if delegateTerminalStatuses.contains(row.status) then
            IO.pure(Some(s"task-row-terminal(status=${row.status})"))
          else IO.pure(None) // running / pending-recovery / restarting … ⇒ 可复活/在飞，保守活
        case None =>
          IO
            .blocking { nebflow.core.delegate.DelegateRegistry.find(sid) }
            .handleErrorWith(_ => IO.pure(None))
            .map {
              case Some(rec) if rec.cancelRequestedAt.isDefined => Some("cancel-tombstone")
              case Some(_)                                      => None // 在册 persistent 座位，保守活
              case None                                         => Some("not-found") // 查无此会话
            }
      }

  /** node/dispatcher 腿：flow-map 落盘节点终态 ⇒ 死；非终态 ⇒ 活；查无 ⇒ 死。 */
  private def nodeGone(nodeProbe: String => IO[Option[String]], sid: String): IO[Option[String]] =
    nodeProbe(sid)
      .handleErrorWith(_ => IO.pure(None))
      .map {
        case Some(status) if nebflow.core.project.NodeLifecycle.Terminal.contains(status) =>
          Some(s"flowmap-terminal(status=$status)")
        case Some(_) => None
        case None    => Some("not-found")
      }

end PendingAskSessionGate
