package nebflow.neblink

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite
import nebflow.core.hotrestart.RestartMode
import nebflow.core.hotupdate.*
import nebflow.neblink.relay.{NeblinkRelayTunnel, RelayWsListener}

import java.util.UUID

class RemoteUpdateTunnelSpec extends FunSuite:

  test("NeblinkRelayTunnel.remoteUpdateStatusFrame: 封装完整状态回执帧供中继/官网消费") {
    val framesRef = Ref.unsafe[IO, List[Json]](Nil)
    val orch = new UpdateOrchestrator(
      hotRestart = None,
      broadcast = _ => IO.unit,
      currentVersion = () => "2026.12.1",
      latestVersion = () => IO.pure(Some("2026.12.2")),
      install = _ => IO.pure(Right("ok"))
    )
    val req = UpdateRequest(
      source = UpdateSource.Website,
      confirm = true,
      channel = UpdateChannel.Stable,
      mode = RestartMode.RejectIfBusy,
      idempotencyKey = Some(s"site-${UUID.randomUUID()}")
    )
    val program = for
      adm <- orch.request(
        req,
        onProgress = f => framesRef.update(_ :+ NeblinkRelayTunnel.remoteUpdateStatusFrame("req-website-01", f))
      )
      _ <- waitUntilSettled(orch)
      receipts <- framesRef.get
    yield (adm, receipts)

    val (adm, receipts) = program.unsafeRunSync()
    assert(adm.isInstanceOf[UpdateAdmission.Accepted])
    assert(receipts.nonEmpty)
    assert(receipts.forall(_.hcursor.downField("type").as[String].toOption.contains("remote_update_status")))
    assert(receipts.forall(_.hcursor.downField("requestId").as[String].toOption.contains("req-website-01")))
    assert(receipts.forall(_.hcursor.downField("source").as[String].toOption.contains("website")))
    val last = receipts.last.hcursor
    assertEquals(last.downField("phase").as[String].toOption, Some("aborted"))
    assertEquals(last.downField("state").as[String].toOption, Some("failed"))
    assertEquals(last.downField("reason").as[String].toOption, Some("freeze-busy"))
    assertEquals(last.downField("currentVersion").as[String].toOption, Some("2026.12.1"))
    assertEquals(last.downField("latestVersion").as[String].toOption, Some("2026.12.2"))
  }

  test("RelayWsListener.BenignUnknownFrameTypes 包含 remote_update_status（回授降噪）") {
    assert(RelayWsListener.BenignUnknownFrameTypes.contains("remote_update_status"))
  }

  private def waitUntilSettled(orch: UpdateOrchestrator, attempts: Int = 50): IO[Unit] =
    orch.status.flatMap {
      case Some(active) if active.phase == UpdatePhase.Aborted || active.phase == UpdatePhase.Completed => IO.unit
      case None => IO.unit
      case _ if attempts <= 0 => IO.raiseError(new AssertionError("orchestrator did not settle"))
      case _ => IO.sleep(scala.concurrent.duration.DurationInt(20).millis) *> waitUntilSettled(orch, attempts - 1)
    }
