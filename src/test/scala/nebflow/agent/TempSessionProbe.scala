package nebflow.agent

import nebflow.actor.AgentDef
import nebflow.core.DynamicToolLoadConfig

private[nebflow] object TempSessionProbe extends AgentCore:

  def allowed(defn: AgentDef, tempSession: Boolean, sessionId: Option[String]): Set[String] =
    buildAllowedToolSet(defn, tempSession = tempSession, sessionId = sessionId)

  def wirePlan(defn: AgentDef, tempSession: Boolean, sessionId: Option[String]): nebflow.llm.DynamicToolLoad.Plan =
    buildToolPlan(
      defn,
      tempSession = tempSession,
      dynCfg = DynamicToolLoadConfig.DefaultOn,
      sessionId = sessionId
    )
