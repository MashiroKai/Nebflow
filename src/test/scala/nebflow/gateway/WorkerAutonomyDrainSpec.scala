package nebflow.gateway

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import munit.CatsEffectSuite
import nebflow.core.ExecutorRoleGate

import java.nio.file.Files
import scala.concurrent.duration.*

/** worker-executor-only 批：降级臂本地自主排水（gate 先关、漏斗在飞计数有界排空）
  * 的离线合成回归。排不净 ⇒ false（路由面据此答 503 autonomous_drain_incomplete，
  * 绝不谎报降级成功）；排净 ⇒ true。
  */
class WorkerAutonomyDrainSpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.Path(Files.createTempDirectory("nb-autonomy-drain-"))

  override def afterEach(context: munit.AfterEach): Unit =
    ExecutorRoleGate.resetForSpec()

  private def closeState = ExecutorRoleGate.Closed("follower", "synthetic demote", System.currentTimeMillis())

  test("close-then-drain: gate is CLOSED before the first inflight sample (no new LLM can start mid-drain)"):
    val samples = Ref.unsafe[IO, List[Int]](Nil)
    val inflight: IO[Int] = samples.get.flatMap { seen =>
      val n = 3 - seen.size
      samples.update(_ :+ n).as(n)
    }
    for
      settled <- WorkerAutonomyDrain.closeAndDrain(
        closeState = closeState,
        dataRoot = tmpRoot(),
        bound = 10.seconds,
        poll = 1.milli,
        inflight = inflight,
        sleepMs = _ => IO.unit
      )
      _ <- IO {
        assertEquals(settled, true, "counter drains 3→2→1→0 within bound")
        assertEquals(ExecutorRoleGate.allowed, false, "gate must stay closed after the drain")
        assertEquals(ExecutorRoleGate.current.statusWire, "follower")
      }
    yield ()

  test("unsettled drain answers false — an unfinished shutdown is never reported as success"):
    for
      settled <- WorkerAutonomyDrain.closeAndDrain(
        closeState = closeState,
        dataRoot = tmpRoot(),
        bound = 1.milli,
        poll = 1.milli,
        inflight = IO.pure(1), // a leg that never finishes within the bound
        sleepMs = _ => IO.unit
      )
      _ <- IO {
        assertEquals(settled, false)
        assertEquals(ExecutorRoleGate.allowed, false, "gate closed even when the drain did not settle")
      }
    yield ()

  test("zero inflight at close settles immediately"):
    for
      settled <- WorkerAutonomyDrain.closeAndDrain(
        closeState = closeState,
        dataRoot = tmpRoot(),
        inflight = IO.pure(0),
        sleepMs = _ => IO.unit
      )
    yield assertEquals(settled, true)

end WorkerAutonomyDrainSpec
