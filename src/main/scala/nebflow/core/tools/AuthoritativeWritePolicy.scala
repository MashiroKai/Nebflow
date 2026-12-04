package nebflow.core.tools

/**
 * Spider 裁定待作者确认：
 *   - 除根会话（Nebula）外所有会话（delegate / node / project-dispatcher / kernel / 外部执行器）
 *     改受保护清单内文件一律弹卡；
 *   - 根会话（Nebula）直接写根层记忆文件（Soul.md / User.md）不过卡，但真实 diff 照样落审计记录；
 *   - 根会话改 AGENTS.md 或其它自定义权威文件仍弹卡；
 *   - 人类控制台直调（HumanConsole）不过卡。
 *
 * 做成单一策略点，后续作者若调整口径只需改 [[decide]] 一处。
 */
object AuthoritativeWritePolicy:

  enum SessionRole:
    case RootNebula, NonRootAgent, HumanConsole

  object SessionRole:

    def fromToolContext(ctx: ToolContext): SessionRole =
      if ctx.agentDef.isEmpty && !ctx.isDispatcher && !ctx.isRemoteExec then SessionRole.HumanConsole
      else if ctx.isNebulaRoot && !ctx.isDispatcher && !ctx.isRemoteExec then SessionRole.RootNebula
      else SessionRole.NonRootAgent

  enum WritePolicyDecision:
    case Allow
    case AllowWithAudit(matched: AuthoritativeFiles.ProtectedMatch)
    case RequireCard(matched: AuthoritativeFiles.ProtectedMatch)

  def decide(
    role: SessionRole,
    matchedOpt: Option[AuthoritativeFiles.ProtectedMatch]
  ): WritePolicyDecision =
    matchedOpt match
      case None => WritePolicyDecision.Allow
      case Some(matched) =>
        role match
          case SessionRole.HumanConsole => WritePolicyDecision.Allow
          case SessionRole.RootNebula =>
            matched.kind match
              case AuthoritativeFiles.ProtectedKind.MemoryFile =>
                WritePolicyDecision.AllowWithAudit(matched)
              case AuthoritativeFiles.ProtectedKind.MemoryIndex =>
                WritePolicyDecision.RequireCard(matched)
              case AuthoritativeFiles.ProtectedKind.AgentsDoc | AuthoritativeFiles.ProtectedKind.Custom =>
                WritePolicyDecision.RequireCard(matched)
          case SessionRole.NonRootAgent =>
            WritePolicyDecision.RequireCard(matched)

end AuthoritativeWritePolicy
