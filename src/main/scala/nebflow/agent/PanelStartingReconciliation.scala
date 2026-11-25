package nebflow.agent

object PanelStartingReconciliation:
  enum Status:
    case Starting, Running
    case Failed(reason: String)
  enum Observation:
    case Present, Absent, Unknown

  def reconcile(status: Status, observation: Observation): Status = status
