package nebflow.gateway

import cats.effect.{Deferred, IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.ProviderHealthPort
import nebflow.core.hotrestart.HealthPayload
import nebflow.shared.{Branding, NebflowLogger}
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

/**
 * Layered fast-readiness gate (Zone A / Zone B):
 *
 * - Zone A (`liveAppRef == None`, `phase = "warming"`):
 *   HTTP port is bound immediately after port/pid gates, serving:
 *     - `GET /api/health` & `GET /health` -> `200 OK` with `status: "ok", phase: "warming"`
 *     - `OPTIONS /api/health` & `OPTIONS /health` -> `204 No Content` (same CORS/PNA rules)
 *     - `GET/POST /api/shutdown` -> graceful drain/exit door (so `stand stop` works during warmup)
 *     - All other routes -> `503 Service Unavailable` with `Retry-After: 1`
 *
 * - Zone B (`liveAppRef == Some(fullApp)`, `phase = "ready"`):
 *   All requests delegate directly to the full `gatewayApp`, and `/api/health`
 *   reports `phase: "ready"`.
 */
private[gateway] object GatewayReadiness:

  enum Phase(val wire: String):
    case Warming extends Phase("warming")
    case Ready extends Phase("ready")

  val RetryAfterHeader: Header.Raw = Header.Raw(CIString("Retry-After"), "1")

  def warmingUnavailableResponse: IO[Response[IO]] =
    ServiceUnavailable(
      Json.obj(
        "error" -> "gateway warming up".asJson,
        "phase" -> Phase.Warming.wire.asJson,
        "retryAfterSec" -> 1.asJson
      )
    ).map(_.putHeaders(RetryAfterHeader))

  def warmingHealthResponse(monitor: ProviderHealthPort, req: Request[IO]): IO[Response[IO]] =
    HealthPayload
      .build(monitor, Json.obj("phase" -> Phase.Warming.wire.asJson))
      .flatMap(HealthRoutes.nearPathProbePayload(req, _))
      .flatMap(Ok(_).map(_.putHeaders(HealthRoutes.probeCorsHeaders(req)*)))

  def warmingRoutes(
    monitor: ProviderHealthPort,
    tokenRef: Ref[IO, String],
    gatewayShutdown: Deferred[IO, Unit],
    gatewayPort: Int,
    logger: NebflowLogger
  ): HttpApp[IO] =
    val emptySessions = GatewaySessionStore.unsafeCreate()
    HttpApp[IO] { req =>
      (req.method, req.uri.path) match
        case (Method.GET, p) if p == Root / "api" / "health" || p == Root / "health" =>
          warmingHealthResponse(monitor, req)
        case (Method.OPTIONS, p) if p == Root / "api" / "health" || p == Root / "health" =>
          NoContent().map(_.putHeaders(HealthRoutes.probeCorsHeaders(req)*))
        case (Method.GET, p) if p == Root / "api" / "shutdown" =>
          if !HealthRoutes.isLoopbackAdminProbe(req, gatewayPort) then
            Forbidden(Json.obj("error" -> "Unauthorized".asJson))
          else
            gatewayShutdown.tryGet.flatMap { pending =>
              Ok(
                Json.obj(
                  "product" -> Branding.lowerName.asJson,
                  "door" -> "drain-exit".asJson,
                  "draining" -> pending.isDefined.asJson,
                  "pid" -> ProcessHandle.current().pid().asJson
                )
              )
            }
        case (Method.POST, p) if p == Root / "api" / "shutdown" =>
          if !HealthRoutes.isLoopbackAdminProbe(req, gatewayPort) then
            Forbidden(Json.obj("error" -> "Unauthorized".asJson))
          else
            tokenRef.get
              .flatMap(t => GatewayAuth.authenticate(req, t, emptySessions, GatewayAuth.Rails.BearerFileOnly))
              .flatMap {
                case None => Forbidden(Json.obj("error" -> "Unauthorized".asJson))
                case Some(_) =>
                  gatewayShutdown.complete(()).attempt.flatMap {
                    case Right(first) =>
                      val body = Json.obj(
                        "draining" -> true.asJson,
                        "pid" -> ProcessHandle.current().pid().asJson,
                        "already" -> (!first).asJson
                      )
                      if first then
                        logger.info(
                          s"shutdown door (warming): drain/exit requested (pid=${ProcessHandle.current().pid()})"
                        ) *> Accepted(body)
                      else Accepted(body)
                    case Left(error) =>
                      logger.warn(s"shutdown door (warming): gatewayShutdown.complete failed: ${error.getMessage}") *>
                        InternalServerError(Json.obj("error" -> "shutdown request failed".asJson))
                  }
              }
        case _ =>
          warmingUnavailableResponse
    }

  def httpApp(
    liveAppRef: Ref[IO, Option[HttpApp[IO]]],
    monitor: ProviderHealthPort,
    tokenRef: Ref[IO, String],
    gatewayShutdown: Deferred[IO, Unit],
    gatewayPort: Int,
    logger: NebflowLogger
  ): HttpApp[IO] =
    val fallback = warmingRoutes(monitor, tokenRef, gatewayShutdown, gatewayPort, logger)
    HttpApp[IO] { req =>
      liveAppRef.get.flatMap {
        case Some(readyApp) => readyApp(req)
        case None => fallback(req)
      }
    }

end GatewayReadiness
