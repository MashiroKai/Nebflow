package nebflow.agent

object PanelStartingReconciliation:
  enum Status:
    case Starting, Running
    case Failed(reason: String)
  enum Observation:
    case Present, Absent, Unknown

  def reconcile(status: Status, observation: Observation): Status =
    (status, observation) match
      case (Status.Starting, Observation.Present) => Status.Running
      case (Status.Starting, Observation.Absent) => Status.Failed("启动未完成，确认执行体不存在")
      case _ => status
