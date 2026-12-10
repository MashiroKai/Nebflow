package nebflow.neblink.social

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import nebflow.neblink.core.MessageSummary
import org.slf4j.LoggerFactory

import scala.concurrent.duration.*

final case class HarvestTarget(
  conversationId: String,
  kind: String,
  peerId: String,
  title: String
)

final case class HarvestOutcome(
  conversationsProcessed: Int,
  messagesIngested: Int,
  completed: Boolean,
  cancelled: Boolean
)

final class SocialHistoryHarvester(
  store: SocialHistoryStore,
  pageSize: Int = 100,
  maxPagesPerRun: Int = 500,
  pageDelay: FiniteDuration = 50.millis
):
  private val logger = LoggerFactory.getLogger(getClass)

  def harvestAll(
    targets: List[HarvestTarget],
    fetchPage: (String, Long, Int) => IO[Either[String, List[MessageSummary]]],
    cancelSignal: Ref[IO, Boolean]
  ): IO[Either[SocialStoreError, HarvestOutcome]] =
    store.isGlobalHarvestDone.flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(true) =>
        IO.pure(Right(HarvestOutcome(0, 0, completed = true, cancelled = false)))
      case Right(false) =>
        def loop(
          remaining: List[HarvestTarget],
          convCount: Int,
          msgCount: Int,
          allCompleted: Boolean
        ): IO[Either[SocialStoreError, HarvestOutcome]] =
          cancelSignal.get.flatMap {
            case true =>
              IO.pure(Right(HarvestOutcome(convCount, msgCount, completed = false, cancelled = true)))
            case false =>
              remaining match
                case Nil =>
                  val markDone =
                    if allCompleted then store.markGlobalHarvestDone()
                    else IO.pure(Right(()))
                  markDone.map(
                    _.map(_ => HarvestOutcome(convCount, msgCount, completed = allCompleted, cancelled = false))
                  )
                case target :: rest =>
                  harvestConversation(target, fetchPage, cancelSignal).flatMap {
                    case Left(err) => IO.pure(Left(err))
                    case Right((ingested, done, cancelled)) =>
                      if cancelled then
                        IO.pure(
                          Right(
                            HarvestOutcome(
                              convCount + 1,
                              msgCount + ingested,
                              completed = false,
                              cancelled = true
                            )
                          )
                        )
                      else loop(rest, convCount + 1, msgCount + ingested, allCompleted && done)
                  }
          }

        loop(targets, 0, 0, allCompleted = true)
    }

  def harvestConversation(
    target: HarvestTarget,
    fetchPage: (String, Long, Int) => IO[Either[String, List[MessageSummary]]],
    cancelSignal: Ref[IO, Boolean]
  ): IO[Either[SocialStoreError, (Int, Boolean, Boolean)]] =
    store.getDeliveryState(target.conversationId).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(Some(ds)) if ds.harvestDone =>
        IO.pure(Right((0, true, false)))
      case Right(dsOpt) =>
        val startAfter = dsOpt.map(_.harvestedUpto).getOrElse(0L)
        def step(after: Long, pages: Int, totalIngested: Int): IO[Either[SocialStoreError, (Int, Boolean, Boolean)]] =
          cancelSignal.get.flatMap {
            case true =>
              IO.pure(Right((totalIngested, false, true)))
            case false if pages >= maxPagesPerRun =>
              IO.pure(Right((totalIngested, false, false)))
            case false =>
              val delayIo = if pages > 0 && pageDelay > Duration.Zero then IO.sleep(pageDelay) else IO.unit
              delayIo *> fetchPage(target.conversationId, after, pageSize).flatMap {
                case Left(err) =>
                  logger.warn(
                    s"social_harvest_fetch_failed conversationId=${target.conversationId} after=$after err=$err"
                  )
                  IO.pure(Right((totalIngested, false, false)))
                case Right(msgs) if msgs.isEmpty =>
                  store.updateHarvestProgress(target.conversationId, after, harvestDone = true).map {
                    case Left(e) => Left(e)
                    case Right(_) => Right((totalIngested, true, false))
                  }
                case Right(msgs) =>
                  val valid = msgs.filter(_.id > 0L)
                  val maxId = valid.map(_.id).maxOption.getOrElse(after)
                  val isLastPage = msgs.size < pageSize || maxId <= after
                  store
                    .upsertMessages(
                      conversationId = target.conversationId,
                      kind = target.kind,
                      peerId = target.peerId,
                      title = target.title,
                      messages = valid,
                      advanceDeliveryWatermark = false
                    )
                    .flatMap {
                      case Left(e) => IO.pure(Left(e))
                      case Right(upserted) =>
                        store.updateHarvestProgress(target.conversationId, maxId, harvestDone = isLastPage).flatMap {
                          case Left(e) => IO.pure(Left(e))
                          case Right(_) =>
                            if isLastPage then IO.pure(Right((totalIngested + upserted, true, false)))
                            else step(maxId, pages + 1, totalIngested + upserted)
                        }
                    }
              }
          }

        step(startAfter, 0, 0)
    }
end SocialHistoryHarvester
