package nebflow.neblink.social

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import nebflow.neblink.core.MessageSummary

class SocialSearchScanSpec extends munit.FunSuite:

  test("bounded scans collect all hits in small conversations without false truncation") {
    (1 to 20).foreach { _ =>
      val calls = new java.util.concurrent.atomic.AtomicInteger(0)
      val result = SocialSearchScan
        .search(
          List("a", "b"),
          "planning",
          (id, after, limit) =>
            IO {
              calls.incrementAndGet()
              assertEquals(limit, 200)
              Right(
                List(
                  MessageSummary(1L, "sender", "text", s"Planning $id 1", 1L),
                  MessageSummary(2L, "sender", "text", s"Planning $id 2", 2L)
                )
              )
            }
        )
        .unsafeRunSync()
      assertEquals(calls.get(), 2)
      assertEquals(result.hits.size, 4)
      assertEquals(result.hits.map(_.conversationId).distinct, List("a", "b"))
      assert(!result.truncated)
      assert(!result.failed)
    }
  }

  test("scans latest window when conversation exceeds 2000 messages and reports truncation") {
    val total = 2500
    val allMsgs = (1 to total).toList.map { i =>
      val body =
        if i == 2450 then "planning recent hit 1"
        else if i == 2500 then "planning recent hit 2"
        else s"filler $i"
      MessageSummary(i.toLong, "sender", "text", body, i.toLong)
    }
    val result = SocialSearchScan
      .search(
        List("conv-large"),
        "planning",
        (_, after, limit) =>
          IO.pure(Right(allMsgs.filter(_.id > after).take(limit)))
      )
      .unsafeRunSync()
    assertEquals(result.hits.map(_.message.id), List(2450L, 2500L))
    assert(result.truncated)
    assert(!result.failed)
  }

  test("conversation count cap at 24 reports truncated") {
    val ids = (1 to 30).toList.map(i => s"conv-$i")
    val result = SocialSearchScan
      .search(
        ids,
        "hit",
        (id, _, _) => IO.pure(Right(List(MessageSummary(1L, "s", "text", s"hit $id", 1L))))
      )
      .unsafeRunSync()
    assertEquals(result.hits.size, 24)
    assert(result.truncated)
    assert(!result.failed)
  }

  test("failure and page limit are visible") {
    (1 to 20).foreach { _ =>
      val failure = SocialSearchScan.search(List("a"), "x", (_, _, _) => IO.pure(Left("offline"))).unsafeRunSync()
      assert(failure.failed && failure.truncated)
      val bounded = SocialSearchScan
        .search(
          List("a"),
          "missing",
          (_, after, _) =>
            IO.pure(
              Right(
                (1 to 200).toList.map(i => MessageSummary(after + i, "s", "text", "other", 1L))
              )
            )
        )
        .unsafeRunSync()
      assertEquals(bounded.pages, 10)
      assert(bounded.truncated)
    }
  }
end SocialSearchScanSpec
