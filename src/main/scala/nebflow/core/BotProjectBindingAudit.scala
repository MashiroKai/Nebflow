package nebflow.core

import cats.effect.IO
import cats.syntax.all.*
import io.circe.{Encoder, Json}
import io.circe.syntax.*
import nebflow.core.project.{ProjectDef, ProjectRuntimeRegistry, ProjectStore}
import nebflow.shared.NebflowLogger

/**
 * Bot↔项目绑定悬空自检与结构化告警单点：
 * 扫描全部 `BotRecord.projectIds`，对照 `ProjectStore.listAll()`（及可选的运行期挂载表）
 * 识别 `missing` / `unmounted` / `archived` / `not_mounted` 悬空引用并输出明细。
 */
object BotProjectBindingAudit:
  private val logger = NebflowLogger.forName("nebflow.bot.binding.audit")

  final case class DanglingBinding(
    botId: String,
    botName: String,
    ref: String,
    reason: String
  )

  object DanglingBinding:
    given Encoder[DanglingBinding] = Encoder.instance { d =>
      Json.obj(
        "botId" -> d.botId.asJson,
        "botName" -> d.botName.asJson,
        "ref" -> d.ref.asJson,
        "reason" -> d.reason.asJson
      )
    }

  final case class AuditReport(
    scannedBots: Int,
    scannedBindings: Int,
    dangling: List[DanglingBinding]
  ):
    def hasDangling: Boolean = dangling.nonEmpty

  object AuditReport:
    given Encoder[AuditReport] = Encoder.instance { r =>
      Json.obj(
        "scannedBots" -> r.scannedBots.asJson,
        "scannedBindings" -> r.scannedBindings.asJson,
        "danglingCount" -> r.dangling.size.asJson,
        "dangling" -> r.dangling.asJson
      )
    }

  def scan(
    bots: List[BotRecord],
    allProjects: List[ProjectDef],
    mountedProjectIdsOrNames: Option[Set[String]] = None
  ): AuditReport =
    var totalBindings = 0
    val dangling = List.newBuilder[DanglingBinding]
    bots.foreach { bot =>
      bot.projectIds.map(_.trim).filter(_.nonEmpty).foreach { ref =>
        totalBindings += 1
        allProjects.find(p => ProjectStore.matchesProjectRef(p, ref)) match
          case None =>
            dangling += DanglingBinding(bot.id, bot.name, ref, "missing")
          case Some(p) if p.archived.contains(true) =>
            dangling += DanglingBinding(bot.id, bot.name, ref, "archived")
          case Some(p) if p.unmounted.contains(true) =>
            dangling += DanglingBinding(bot.id, bot.name, ref, "unmounted")
          case Some(p) =>
            mountedProjectIdsOrNames.foreach { mounted =>
              val isMounted = mounted.contains(p.name.trim) || mounted.contains(ProjectStore.effectiveId(p))
              if !isMounted then
                dangling += DanglingBinding(bot.id, bot.name, ref, "not_mounted")
            }
      }
    }
    AuditReport(
      scannedBots = bots.size,
      scannedBindings = totalBindings,
      dangling = dangling.result()
    )

  def scanStores(
    botStore: BotStore = BotStore.default,
    includeUnmountedCheck: Boolean = false
  ): IO[AuditReport] =
    for
      bots <- botStore.list
      allProjects <- ProjectStore.listAll()
      mountedOpt <-
        if includeUnmountedCheck then
          ProjectRuntimeRegistry.all.map(rts =>
            Some(rts.flatMap(rt => List(rt.project.name.trim, ProjectStore.effectiveId(rt.project))).toSet)
          )
        else IO.pure(None)
      report = scan(bots, allProjects, mountedOpt)
      _ <-
        if report.hasDangling then
          report.dangling.traverse_ { d =>
            logger.warn(
              s"bot_project_binding_dangling_audit botId=${d.botId} botName=${d.botName} ref=${d.ref} reason=${d.reason}"
            )
          }
        else IO.unit
    yield report
end BotProjectBindingAudit
