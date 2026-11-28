package nebflow.agent

import cats.effect.IO
import nebflow.core.tools.ToolContext
import nebflow.shared.{ToolCall, ToolExecResult}

/**
 * 工具总闸的**测试宿主**（delegate 项目绑定 + S1 批验收件，2026-11-29）。
 *
 * `AgentSessionExecution.executeTool` 是 `protected`、trait 本身 `private[agent]`——
 * 包外（如 `nebflow.neblink` 的受控对端 spec）要驱动**同一条生产代码路径**，只能经
 * 本对象转一次手：`run` 里调的就是 `executeTool` 本身，不复制任何路由/门/工具逻辑。
 */
object ToolGateHarness extends AgentSessionExecution:

  def run(call: ToolCall, ctx: ToolContext): IO[ToolExecResult] = executeTool(call, ctx)

end ToolGateHarness
