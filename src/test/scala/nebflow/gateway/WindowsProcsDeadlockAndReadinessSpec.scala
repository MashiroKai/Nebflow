package nebflow.gateway

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.ProviderHealthPort
import nebflow.shared.{HealthState, NebflowLogger, SearchApiHealth}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

class WindowsProcsDeadlockAndReadinessSpec extends FunSuite:

  private val stubMonitor: ProviderHealthPort = new ProviderHealthPort:
    def getStates: IO[Map[String, HealthState]] = IO.pure(Map.empty)
    def getSearchHealth: IO[SearchApiHealth] = IO.pure(SearchApiHealth.Unconfigured)
    def recordSearchFailure(reason: String): IO[Unit] = IO.unit
    def recordSearchSuccess(): IO[Unit] = IO.unit

  test("WindowsProcs.runCapturing drains >128KB stdout+stderr without pipe deadlock"):
    val targetBytes = 256 * 1024 // 256 KB (> 64KB / 128KB Windows anonymous pipe buffer)
    val cmd =
      if nebflow.shared.OsFamily.isWindows then
        Seq(
          "powershell",
          "-NoProfile",
          "-NonInteractive",
          "-Command",
          s"[Console]::Out.Write(('X' * $targetBytes)); [Console]::Error.Write('STDERR-TAIL')"
        )
      else
        Seq(
          "sh",
          "-c",
          s"python3 -c 'import sys; sys.stdout.write(\"X\" * $targetBytes); sys.stderr.write(\"STDERR-TAIL\")' || (dd if=/dev/zero bs=$targetBytes count=1 2>/dev/null | tr '\\0' 'X'; echo STDERR-TAIL >&2)"
        )
    val t0 = System.nanoTime()
    val outOpt = WindowsProcs.runCapturing(cmd, timeoutMs = 8_000L)
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    assert(outOpt.isDefined, s"expected output without timeout deadlock (elapsed=${elapsedMs}ms)")
    val out = outOpt.get
    assert(out.length >= targetBytes, s"expected >= $targetBytes chars, got ${out.length}")
    assert(out.contains("STDERR-TAIL"), "expected merged stderr output")

  test("WindowsProcs.parseCimPidCommandLines parses batch CIM output and skips invalid lines"):
    val raw =
      "1234\t\"C:\\Program Files\\Java\\bin\\java.exe\" -jar stand-assembly-1.0.jar --home D:\\a\n" +
        "5678\t   \n" +
        "notapid\tsome cmd\n" +
        "9012\tstand.exe --port 6138\n"
    val parsed = WindowsProcs.parseCimPidCommandLines(raw)
    assertEquals(parsed.keySet, Set(1234L, 9012L))
    assert(parsed(1234L).contains("stand-assembly-1.0.jar"))
    assertEquals(parsed(9012L), "stand.exe --port 6138")

  test(
    "GatewayReadiness serves 200 warming on /api/health, 503 Retry-After: 1 on business routes, then transitions to ready"
  ):
    val liveAppRef = Ref.unsafe[IO, Option[HttpApp[IO]]](None)
    val phaseRef = Ref.unsafe[IO, String](GatewayReadiness.Phase.Warming.wire)
    val tokenRef = Ref.unsafe[IO, String]("test-token")
    val gatewayShutdown = Deferred.unsafe[IO, Unit]
    val logger = NebflowLogger.forName("nebflow.test.readiness")

    val app = GatewayReadiness.httpApp(
      liveAppRef = liveAppRef,
      monitor = stubMonitor,
      tokenRef = tokenRef,
      gatewayShutdown = gatewayShutdown,
      gatewayPort = 16138,
      logger = logger
    )

    // 1. Warming phase: /api/health -> 200 OK with status=ok, phase=warming
    val healthWarm = app(Request[IO](Method.GET, Uri.unsafeFromString("/api/health"))).unsafeRunSync()
    assertEquals(healthWarm.status, Status.Ok)
    val healthWarmJson = healthWarm.as[Json].unsafeRunSync()
    assertEquals(healthWarmJson.hcursor.downField("status").as[String], Right("ok"))
    assertEquals(healthWarmJson.hcursor.downField("phase").as[String], Right("warming"))

    // 2. Warming phase: /health -> 200 OK with status=ok, phase=warming
    val rootHealthWarm = app(Request[IO](Method.GET, Uri.unsafeFromString("/health"))).unsafeRunSync()
    assertEquals(rootHealthWarm.status, Status.Ok)
    assertEquals(rootHealthWarm.as[Json].unsafeRunSync().hcursor.downField("phase").as[String], Right("warming"))

    // 3. Warming phase: business route -> 503 Service Unavailable + Retry-After: 1
    val bizWarm = app(Request[IO](Method.GET, Uri.unsafeFromString("/api/sessions"))).unsafeRunSync()
    assertEquals(bizWarm.status, Status.ServiceUnavailable)
    assertEquals(
      bizWarm.headers.get(CIString("Retry-After")).map(_.head.value),
      Some("1")
    )
    assertEquals(bizWarm.as[Json].unsafeRunSync().hcursor.downField("phase").as[String], Right("warming"))

    // 4. Transition to ready
    val readyRoutes = HttpRoutes
      .of[IO] {
        case GET -> Root / "api" / "health" =>
          phaseRef.get.flatMap(p => Ok(Json.obj("status" -> "ok".asJson, "phase" -> p.asJson)))
        case GET -> Root / "api" / "sessions" =>
          Ok(Json.obj("sessions" -> Json.arr()))
      }
      .orNotFound

    (phaseRef.set(GatewayReadiness.Phase.Ready.wire) *> liveAppRef.set(Some(readyRoutes))).unsafeRunSync()

    // 5. Ready phase: /api/health -> 200 OK with phase=ready, business route -> 200 OK
    val healthReady = app(Request[IO](Method.GET, Uri.unsafeFromString("/api/health"))).unsafeRunSync()
    assertEquals(healthReady.status, Status.Ok)
    assertEquals(healthReady.as[Json].unsafeRunSync().hcursor.downField("phase").as[String], Right("ready"))

    val bizReady = app(Request[IO](Method.GET, Uri.unsafeFromString("/api/sessions"))).unsafeRunSync()
    assertEquals(bizReady.status, Status.Ok)
