package nebflow.neblink.social

import cats.effect.IO
import cats.syntax.all.*
import nebflow.neblink.core.MessageSummary

import scala.concurrent.duration.*

/** Bounded, explicitly partial social search; never stores message bodies on disk. */
private[nebflow] object SocialSearchScan:
  final case class Hit(conversationId: String, message: MessageSummary)
  final case class Result(hits: List[Hit], pages: Int, truncated: Boolean, failed: Boolean)
  private val PageSize = 200
  private val MaxPagesPerConversation = 10
  private val WindowSize = PageSize.toLong * MaxPagesPerConversation.toLong
  private val MaxConversations = 24
  private val Concurrency = 6
  private val MaxProbeSteps = 32

  def search(
    ids: List[String],
    query: String,
    fetch: (String, Long, Int) => IO[Either[String, List[MessageSummary]]]
  ): IO[Result] =
    val needle = query.toLowerCase(java.util.Locale.ROOT)
    def matches(m: MessageSummary): Boolean =
      m.body.toLowerCase(java.util.Locale.ROOT).contains(needle)

    def scanForward(
      id: String,
      after: Long,
      pages: Int,
      accHits: List[Hit],
      skippedOlder: Boolean
    ): IO[Result] =
      if pages >= MaxPagesPerConversation then
        IO.pure(Result(accHits, pages, truncated = true, failed = false))
      else
        fetch(id, after, PageSize).flatMap {
          case Left(_) =>
            IO.pure(Result(accHits, pages + 1, truncated = true, failed = true))
          case Right(msgs) =>
            val hits = msgs.filter(matches).map(Hit(id, _))
            val nextHits = accHits ++ hits
            if msgs.size < PageSize then
              IO.pure(Result(nextHits, pages + 1, truncated = skippedOlder, failed = false))
            else if msgs.last.id <= after then
              IO.pure(Result(nextHits, pages + 1, truncated = true, failed = true))
            else scanForward(id, msgs.last.id, pages + 1, nextHits, skippedOlder)
        }

    def bracketTail(id: String, lo: Long, step: Long, steps: Int): IO[Either[Unit, (Long, Long)]] =
      if steps >= MaxProbeSteps || lo > Long.MaxValue - step then IO.pure(Right((lo, lo)))
      else
        val probeAfter = lo + step
        fetch(id, probeAfter, 1).flatMap {
          case Left(_)         => IO.pure(Left(()))
          case Right(Nil)      => IO.pure(Right((lo, probeAfter)))
          case Right(m :: _) =>
            if m.id <= lo then IO.pure(Right((lo, probeAfter)))
            else
              val nextStep = if step > Long.MaxValue / 4L then Long.MaxValue / 4L else step * 4L
              bracketTail(id, m.id, nextStep, steps + 1)
        }

    def narrowTail(id: String, lo: Long, hi: Long, steps: Int): IO[Either[Unit, Long]] =
      if hi - lo <= PageSize || steps >= MaxProbeSteps then IO.pure(Right(hi))
      else
        val mid = lo + (hi - lo) / 2L
        fetch(id, mid, 1).flatMap {
          case Left(_)       => IO.pure(Left(()))
          case Right(Nil)    => narrowTail(id, lo, mid, steps + 1)
          case Right(m :: _) =>
            val nextLo = if m.id > lo then m.id else mid + 1L
            narrowTail(id, nextLo, math.max(nextLo, hi), steps + 1)
        }

    def scanLatestWindow(id: String): IO[Result] =
      fetch(id, 0L, PageSize).flatMap {
        case Left(_) => IO.pure(Result(Nil, 1, truncated = true, failed = true))
        case Right(msgs) if msgs.size < PageSize =>
          IO.pure(Result(msgs.filter(matches).map(Hit(id, _)), 1, truncated = false, failed = false))
        case Right(msgs) =>
          val page1LastId = msgs.last.id
          val page1Hits = msgs.filter(matches).map(Hit(id, _))
          if page1LastId <= 0L then scanForward(id, page1LastId, 1, page1Hits, skippedOlder = false)
          else
            bracketTail(id, page1LastId, WindowSize, 0).flatMap {
              case Left(_) => IO.pure(Result(Nil, 1, truncated = true, failed = true))
              case Right((lo, hi)) =>
                narrowTail(id, lo, hi, 0).flatMap {
                  case Left(_) => IO.pure(Result(Nil, 1, truncated = true, failed = true))
                  case Right(tailHi) =>
                    val startAfter = math.max(0L, tailHi - WindowSize)
                    if startAfter <= page1LastId then
                      scanForward(id, page1LastId, 1, page1Hits, skippedOlder = false)
                    else scanForward(id, startAfter, 0, Nil, skippedOlder = true)
                }
            }
      }

    val selected = ids.distinct.take(MaxConversations)
    selected
      .grouped(Concurrency)
      .toList
      .traverse { group =>
        group.parTraverse(id => scanLatestWindow(id).timeoutTo(8.seconds, IO.pure(Result(Nil, 0, true, true))))
      }
      .map { batches =>
        val results = batches.flatten
        Result(
          results.flatMap(_.hits),
          results.map(_.pages).sum,
          ids.distinct.size > MaxConversations || results.exists(_.truncated),
          results.exists(_.failed)
        )
      }
      .timeoutTo(15.seconds, IO.pure(Result(Nil, 0, true, true)))
  end search
end SocialSearchScan
