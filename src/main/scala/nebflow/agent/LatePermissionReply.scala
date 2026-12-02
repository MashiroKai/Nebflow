package nebflow.agent

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.actor.{AgentCommand, InteractionAnswered}
import nebflow.core.AgentRuntimePort
import nebflow.core.delegate.{DelegateRegistry, SessionResumption}
import nebflow.core.executor.ExecutorRegistry
import nebflow.core.mail.SessionMailbox
import nebflow.shared.NebflowLogger

/**
 * permission-card-timeout 批（2026-12-02）：工具权限卡超时后的迟到答复投递。
 *
 * 与 AskHostReplyTool.deliverLateReply 共用同一套唤醒基础设施（SessionMailbox.mailOnce +
 * AgentCommand.MailboxArrived + SessionResumption.resumeInPlace）：
 * - 若原请求会话仍存活（Idle/Processing/Frozen）：投递进 SessionMailbox 并发送 MailboxArrived
 *   唤醒（Idle 会话立即触发新轮次继续执行；Processing 会话在回合边界排空）；
 * - 若原请求会话已结束（默认执行器 delegate）：调用 SessionResumption.resumeInPlace 原位
 *   唤醒同一会话并注入迟到答复，无需作者重新发起；
 * - 若需人工恢复或非默认执行器：持久化进 SessionMailbox 待恢复时读取。
 */
object LatePermissionReply:

  private val logger = NebflowLogger.forName("nebflow.agent.latePermission")

  def buildPayload(p: InteractionHub.PendingRequest, ans: InteractionAnswered): String =
    val approved = ans.payload.hcursor.downField("approved").as[Boolean].getOrElse(false)
    val upgradeMode = ans.payload.hcursor.downField("upgradeMode").as[String].toOption.filter(_.nonEmpty)
    val toolName = p.payload.hcursor
      .downField("toolName")
      .as[String]
      .orElse(p.payload.hcursor.downField("tool").as[String])
      .getOrElse("unknown")
    val summary = p.payload.hcursor
      .downField("summary")
      .as[String]
      .orElse(p.payload.hcursor.downField("input").as[String])
      .getOrElse("")
      .take(400)
    val decisionText = if approved then "允许 (approved=true)" else "拒绝 (approved=false)"
    val upgradeNote = upgradeMode.map(m => s"，并已将安全模式切换为 $m").getOrElse("")
    val summaryPart = if summary.nonEmpty then s"（操作摘要：$summary）" else ""
    s"[PERMISSION-LATE-REPLY]\n" +
      s"工具权限请求 (requestId=${ans.requestId}, tool=$toolName$summaryPart) 在等待超时后已收到作者的迟到答复：$decisionText$upgradeNote。\n" +
      (if approved then "作者已授权该操作，请结合当前上下文继续处理或重新执行对应工具调用。"
       else "作者已拒绝该操作，请勿继续尝试该操作，并据此调整方案或向用户说明。")

  def deliver(
    resources: AgentRuntimePort
  )(p: InteractionHub.PendingRequest, ans: InteractionAnswered): IO[Unit] =
    val targetSession =
      if p.sourceSession.nonEmpty then p.sourceSession else p.rootSessionId
    if targetSession.isEmpty then IO.unit
    else
      val payload = buildPayload(p, ans)
      val approved = ans.payload.hcursor.downField("approved").as[Boolean].getOrElse(false)
      val toolName = p.payload.hcursor
        .downField("toolName")
        .as[String]
        .orElse(p.payload.hcursor.downField("tool").as[String])
        .getOrElse("unknown")
      val metadata = JsonObject(
        "requestId" -> ans.requestId.asJson,
        "toolName" -> toolName.asJson,
        "approved" -> approved.asJson,
        "sourceSession" -> p.sourceSession.asJson,
        "lateReply" -> true.asJson
      )
      val event = AgentCommand.ExternalEvent("permission", "late-reply", payload, metadata, Some(ans.requestId))
      val identity = s"permission-late-reply-${ans.requestId}"
      def enqueue: IO[SessionMailbox.MailResult] =
        SessionMailbox.mailOnce(
          targetSession,
          event,
          "permission-late-reply",
          identity,
          coalesce = false,
          producer = "permission-late-reply",
          deduplicateReceipts = true
        )
      resources.agentRegistry.get.flatMap { registry =>
        registry.get(targetSession) match
          case Some(rec) =>
            enqueue.flatMap {
              case SessionMailbox.MailResult.Failed(cause) =>
                logger.warn(s"Late permission reply mailOnce failed for $targetSession (${ans.requestId}): $cause")
              case _ =>
                (rec.ref ! AgentCommand.MailboxArrived) *>
                  logger.info(
                    s"Late permission reply queued and MailboxArrived sent to live session $targetSession (requestId=${ans.requestId}, approved=$approved)"
                  )
            }
          case None =>
            IO.blocking(DelegateRegistry.find(targetSession)).flatMap {
              case Some(record) if record.executor == ExecutorRegistry.DefaultId =>
                resources.subAgentTaskStore.findByTaskId(targetSession).flatMap { task =>
                  if SessionResumption.requiresManual(Some(record), task, None) then
                    enqueue.void *>
                      logger.info(
                        s"Late permission reply queued (manual recovery gate) for $targetSession (requestId=${ans.requestId})"
                      )
                  else
                    SessionResumption
                      .resumeInPlace(
                        SessionResumption.Deps(resources, resources.actorSystem, None),
                        record,
                        payload
                      )
                      .flatMap {
                        case Right(_) =>
                          logger.info(
                            s"Late permission reply resumed finished delegate $targetSession in place (requestId=${ans.requestId}, approved=$approved)"
                          )
                        case Left(err) =>
                          enqueue.void *>
                            logger.warn(
                              s"Late permission resumeInPlace declined for $targetSession ($err); queued in mailbox (requestId=${ans.requestId})"
                            )
                      }
                }
              case _ =>
                enqueue.void *>
                  logger.info(
                    s"Late permission reply queued in mailbox for offline session $targetSession (requestId=${ans.requestId})"
                  )
            }
      }
