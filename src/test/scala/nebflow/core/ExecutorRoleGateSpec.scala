package nebflow.core

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite

import java.nio.file.Files

/**
 * worker-executor-only 批：引擎层角色门状态机/映射/审计的离线合成回归。
 *
 * 钉死：未安装=放行（spec 树零回归面）；follower/migrating/歧义/解析失败
 * 全部判拒绝（fail-closed）；审计 journal 落行；拒绝异常可分类。
 */
class ExecutorRoleGateSpec extends CatsEffectSuite:

  private def tmpRoot(): os.Path = os.Path(Files.createTempDirectory("nb-executor-gate-"))

  override def afterEach(context: munit.AfterEach): Unit =
    ExecutorRoleGate.resetForSpec()

  // ── 状态机 ────────────────────────────────────────────────────────────────

  test("Uninstalled (nothing installed) allows — spec-tree zero-regression default"):
    assertEquals(ExecutorRoleGate.allowed, true)
    assertEquals(ExecutorRoleGate.current.statusWire, "uninstalled")
    ExecutorRoleGate.check("any.site").map(_ => assert(true))

  test("Closed refuses via check (IO) with a classifiable ExecutorRoleDenied"):
    ExecutorRoleGate.install(
      ExecutorRoleGate.Closed("follower", "instance role 'follower' closes autonomous capability", 1L),
      tmpRoot()
    )
    assertEquals(ExecutorRoleGate.allowed, false)
    for
      outcome <- ExecutorRoleGate.check("llm.runtime.send:s1").attempt
      denied = ExecutorRoleGate.checkSync("probe.face")
      _ <- IO(assert(outcome.isLeft, "closed gate must deny"))
      _ <- IO(assert(denied.isLeft, "checkSync must deny when closed"))
      _ <- IO {
        denied.fold(
          d =>
            assertEquals(d.site, "probe.face")
            assertEquals(d.statusWire, "follower")
            assert(d.getMessage.contains("pure executor"), "denial message must name the executor boundary")
          ,
          _ => fail("expected denial")
        )
      }
    yield ()

  test("Open allows and carries the role wire"):
    ExecutorRoleGate.install(ExecutorRoleGate.Open("standalone", 2L), tmpRoot())
    assertEquals(ExecutorRoleGate.allowed, true)
    assertEquals(ExecutorRoleGate.current.roleWire, Some("standalone"))
    ExecutorRoleGate.check("scheduler.fireDueTasks").map(_ => assert(true))

  // ── resolution 映射（纯函数）─────────────────────────────────────────────

  test(
    "forResolution maps social-allowed resolutions to Open (unregistered legacy standalone + registered standalone/primary)"
  ):
    val open1 = ExecutorRoleGate.forResolution(
      allowed = true,
      roleWire = Some("standalone"),
      statusWire = "unregistered",
      reasonOpt = None,
      nowMs = 10L
    )
    assertEquals(open1, ExecutorRoleGate.Open("standalone", 10L))
    val open2 = ExecutorRoleGate.forResolution(
      allowed = true,
      roleWire = Some("primary"),
      statusWire = "registered",
      reasonOpt = None,
      nowMs = 11L
    )
    assertEquals(open2, ExecutorRoleGate.Open("primary", 11L))

  test("forResolution maps every non-allowed shape to Closed with its reason (fail-closed)"):
    val shapes = List(
      (Some("follower"), "registered", Some("instance role 'follower' closes social channels")),
      (Some("migrating"), "registered", Some("instance role 'migrating' closes social channels")),
      (None, "device_mismatch", Some("fingerprint mismatch")),
      (None, "invalid", Some("corrupt record"))
    )
    shapes.foreach { case (roleWire, statusWire, reason) =>
      val st = ExecutorRoleGate.forResolution(
        allowed = false,
        roleWire = roleWire,
        statusWire = statusWire,
        reasonOpt = reason,
        nowMs = 12L
      )
      st match
        case ExecutorRoleGate.Closed(s, r, _) =>
          assertEquals(s, statusWire)
          assertEquals(r, reason.getOrElse(""))
        case other => fail(s"expected Closed for $statusWire, got $other")
    }

  test("failClosed is a Closed state with resolve_failed status"):
    val st = ExecutorRoleGate.failClosed(99L)
    assertEquals(st, ExecutorRoleGate.Closed("resolve_failed", st.reason, 99L))
    assertEquals(st.allowed, false)

  // ── 审计 ─────────────────────────────────────────────────────────────────

  test("install/deny append to the role-gate audit journal (jsonl)"):
    val root = tmpRoot()
    ExecutorRoleGate.install(ExecutorRoleGate.Open("primary", 5L), root)
    ExecutorRoleGate.install(ExecutorRoleGate.Closed("follower", "closes autonomy", 6L), root)
    // first denial always written (throttle window starts empty per key)
    ExecutorRoleGate.checkSync("llm.kernel.run:health")
    val f = root / "role-gate-audit.jsonl"
    assert(os.exists(f), "audit file must exist after install+deny")
    val lines = os.read(f).split("\n").filter(_.trim.nonEmpty).toList
    assert(lines.size >= 3, s"expected install+refresh+deny rows, got ${lines.size}")
    val parsed = lines.map(io.circe.parser.parse)
    assert(parsed.forall(_.isRight), "every audit row must be valid JSON")
    val events = parsed.flatMap(_.toOption.get.hcursor.downField("event").as[String].toOption)
    assert(events.contains("install"), "first install must be audited")
    assert(events.contains("refresh"), "re-install must be audited as refresh")
    assert(events.contains("deny"), "denial must be audited")

  test("noteSkipped is throttled but records the skip while closed"):
    val root = tmpRoot()
    ExecutorRoleGate.install(ExecutorRoleGate.Closed("migrating", "migration", 7L), root)
    ExecutorRoleGate.noteSkipped("boot.crashSweep")
    val f = root / "role-gate-audit.jsonl"
    val first = os.read(f).split("\n").filter(_.trim.nonEmpty).count(_.contains("\"event\":\"skip\""))
    assertEquals(first, 1, "first skip must be journaled")

end ExecutorRoleGateSpec
