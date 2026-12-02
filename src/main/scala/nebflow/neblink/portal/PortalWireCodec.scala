package nebflow.neblink.portal

import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.neblink.relay.*

import java.util.Base64

/**
 * Production codec for the portal wire contract (v1.4 additive re-freeze,
 * 2026-12-02; v1.1 phase 3c / v1.2 errata / v1.3 ws-shard re-freeze remain the
 * historical records). Single source:
 * `src/test/resources/neblink/portal-wire-contract-v1.4.md`
 * and its companion vector file `portal-wire-vectors-v1.4.json`; the
 * link-server relay repo holds byte-identical copies and runs its own Rust
 * conformance suite against the same vectors.
 *
 * v1.3 additions (zero breakage — one new frame family, negotiated): the
 * `ws_data_frame` family (contract 2.14) streams ONE ws_open-cycle message as
 * 1..n frames under the body_frame seq/more discipline, with a per-message
 * `enc` (none|gzip). It is legal only on a tunnel whose upgrade negotiated the
 * `neblink.portal.v2` subprotocol (contract 2.15); a v1 reader rejects the
 * unknown type (`unknown_type`) — fail-closed, never a silent truncation. The
 * 13 pre-v1.3 frames are byte-for-byte unchanged. Senders gate the new family
 * on the negotiated readiness — freeze first, then send (contract 2.15).
 *
 * v1.4 additions (zero breakage — one optional field + one application-level
 * face): `body_frame` gains the SAME optional whole-cycle `enc` (none|gzip,
 * contract 2.5) — absent is encoded by omission, so an enc-absent body_frame
 * is exactly a v1.3 frame and the 50 frozen v1.3 vectors keep their bytes.
 * Senders gate `enc: gzip` on BOTH the tunnel negotiation (contract 2.15, the
 * relay ingress is the reader that must understand it) AND the end-consumer
 * declaration on the `http_request` headers (`x-neblink-body-enc: gzip`,
 * contract 2.15 v1.4 extension); a reader without a gzip decoder rejects the
 * enc it cannot decode — fail-closed. The `relay_response` output compression
 * face (contract 2.16) is application-level: the compressed payload rides the
 * `output` STRING under a self-describing marker (the exec HTTP aggregation
 * rebuilds `{output, error}` on the server, so a new frame field would be
 * silently dropped there), pinned by unit suites rather than wire vectors.
 *
 * Scope (phase 3a design section 3.1): the tunnel's outbound frames for the
 * NEW fourteen contract frames are encoded here (canonical key order single
 * point — the same discipline as `NeblinkRelayTunnel.ackFrame`) and always
 * carry `proto: 1`. The pre-v1 legacy `relay_request` / `relay_response`
 * construction paths stay byte-for-byte unchanged (no `proto` key); rolling
 * those two frames onto `proto` belongs to the deployment batch, not here.
 *
 * Judgment parity: the test-side model (`PortalWireContractV1Spec`) and this
 * production codec run the SAME frozen 50-vector file with the same
 * assertions — model face and production face cross-checked on identical
 * verdicts. The decoding rules below therefore mirror the frozen contract
 * mechanically:
 *
 *  - envelope: `type` must be in the 14-frame inventory (`unknown_type`
 *    otherwise); `proto` is required (`missing_required_field`) and must not
 *    exceed the supported version (`proto_unsupported`);
 *  - unknown extra keys are ignored (forward compatibility);
 *  - `data` fields are RFC 4648 section 4 standard alphabet, padded base64;
 *  - UUID fields are lowercase hyphenated 8-4-4-4-12 with RFC 4122
 *    version/variant nibbles;
 *  - `ConsoleTicketResult` success and failure shapes are mutually exclusive
 *    (`field_conflict`); so are `http_response` frames carrying `set-cookie`
 *    inside `headers` together with a `setCookie` array (a lone legacy
 *    `set-cookie` entry in `headers` stays acceptable).
 *
 * Runtime rejection semantics (contract section 1): the nine codes are a
 * conformance vocabulary, NOT wire error frames — the caller drops the frame
 * with a structured diagnostic and never partially processes it.
 */
object PortalWireCodec:

  val SupportedProto: Int = 1

  /**
   * Contract 2.15: the portal-v2 capability token a host tunnel OFFERS on
   * upgrade; the relay echoes it only through its rollout gates. Echoed ⇒ the
   * `ws_data_frame` family is legal on that tunnel; empty ⇒ v1 whole-frame
   * face, zero behavioral drift.
   */
  val PortalV2Subprotocol: String = "neblink.portal.v2"

  /** Contract "Frame inventory": all 14 frames, exactly (v1.3). */
  val FrameInventory: Set[String] = Set(
    "relay_request",
    "relay_response",
    "http_request",
    "http_response",
    "body_frame",
    "ws_open",
    "ws_open_result",
    "ws_frame",
    "ws_data_frame",
    "ws_close",
    "ConsoleTicketMint",
    "ConsoleTicketResult",
    "BindingControl",
    "MigrationChunk"
  )

  private val WsFrameKinds = List("text", "binary")
  private val WsDataEncodings = List("none", "gzip")
  private val ReqOrigins = List("portal")
  private val TicketMintErrors = List("rate_limited", "quiesced", "unbound")
  private val BindingKinds = List("revoked", "stand-down", "quiesce", "quiesce-renew", "quiesce-lift")

  /** `headers` keeps insertion order so canonical encoding stays byte-stable. */
  type Headers = Vector[(String, String)]

  sealed trait PortalFrame

  final case class RelayRequest(
    requestId: String,
    action: String,
    params: JsonObject,
    projectRoot: Option[String]
  ) extends PortalFrame

  final case class RelayResponse(requestId: String, output: String, error: String) extends PortalFrame

  final case class HttpRequest(requestId: String, method: String, path: String, headers: Headers) extends PortalFrame

  /**
   * Contract 2.4 (v1.1 D8): `setCookie` carries one element per `Set-Cookie`
   * occurrence, in first-seen order; an empty vector encodes as absence
   * (optional field, omitted — never an empty array). `set-cookie` must never
   * appear in `headers` on this model's outbound face.
   */
  final case class HttpResponse(requestId: String, status: Int, headers: Headers, setCookie: Vector[String])
      extends PortalFrame

  /**
   * Contract 2.5 (v1.4): one slice of an HTTP body cycle. `enc` pins the
   * cycle-wide body byte-stream encoding — `None` (absent on the wire, encoded
   * by omission) is exactly a v1.3 frame and means `none`; with `Some("gzip")`
   * the concatenation of the cycle's payloads in seq order is a complete gzip
   * member stream and decompression happens once, at reassembly completion —
   * never per frame (same discipline as [[WsDataFrame]]). Legal only on a
   * negotiated tunnel with the end-consumer declaration (contract 2.15 v1.4);
   * stream-level discipline (seq series, same-cycle enc agreement) is the
   * reassembler's face, not a per-frame codec verdict.
   */
  final case class BodyFrame(requestId: String, seq: Int, more: Boolean, enc: Option[String], data: Array[Byte])
      extends PortalFrame

  /** Contract 2.6 (v1.1 D9): optional bridge `headers`, cookie carried verbatim. */
  final case class WsOpen(
    requestId: String,
    path: String,
    subprotocol: Option[String],
    headers: Option[Headers]
  ) extends PortalFrame

  final case class WsOpenResult(requestId: String, accepted: Boolean, status: Int) extends PortalFrame

  final case class WsFrame(requestId: String, kind: String, data: Array[Byte], fin: Boolean) extends PortalFrame

  /**
   * Contract 2.14 (v1.3): one shard frame of a ws_open-cycle message. `seq` is
   * the cycle's per-direction ordinal (0-based across the whole cycle, strictly
   * +1, NOT restarted at message boundaries); `more=false` terminates the
   * message; `enc` pins the message-wide byte-stream encoding — the
   * concatenation of one message's payloads in seq order is the complete
   * encoded stream (decompression is the reassembler's job, never per frame).
   * Same-message `enc`/`kind` agreement and the seq series are STREAM-level
   * discipline (the bridge drops the whole cycle on violation), not per-frame
   * codec verdicts.
   */
  final case class WsDataFrame(
    requestId: String,
    seq: Int,
    more: Boolean,
    kind: String,
    enc: String,
    data: Array[Byte]
  ) extends PortalFrame

  final case class WsClose(requestId: String, code: Int, reason: String) extends PortalFrame

  final case class ConsoleTicketMint(requestId: String, mintId: String, accountSub: String, reqOrigin: String)
      extends PortalFrame

  final case class ConsoleTicketResult(
    requestId: String,
    mintId: String,
    ticket: Option[String],
    expiresInSec: Option[Int],
    error: Option[String]
  ) extends PortalFrame

  final case class BindingControl(kind: String, migrationId: Option[String], ttlSec: Option[Int]) extends PortalFrame

  final case class MigrationChunk(
    migrationId: String,
    manifestPath: String,
    chunkIndex: Int,
    sha256: String,
    data: Array[Byte]
  ) extends PortalFrame

  /**
   * Structured rejection, mirroring the conformance vocabulary of contract
   * section 1 (`unknown_type`, `unparseable_json`, `proto_unsupported`,
   * `missing_required_field`, `type_mismatch`, `invalid_enum`, `invalid_format`,
   * `invalid_base64`, `field_conflict`).
   */
  final case class Rejection(
    code: String,
    field: Option[String] = None,
    fields: Option[List[String]] = None,
    expected: Option[String] = None,
    allowed: Option[List[String]] = None
  )

  // ────────────────────────── decoding ──────────────────────────

  /** Parses one relay WS message text into a frame, or rejects with a contract code. */
  def decode(text: String): Either[Rejection, PortalFrame] =
    parse(text).left.map(_ => Rejection("unparseable_json")).flatMap(decodeJson)

  /** Decode an already-parsed JSON message (the tunnel parses once, dispatches twice). */
  def decodeJson(json: Json): Either[Rejection, PortalFrame] =
    for
      obj <- json.asObject.toRight(Rejection("unparseable_json"))
      tpe <- reqString(obj, "type")
      _ <- Either.cond(FrameInventory.contains(tpe), (), Rejection("unknown_type"))
      _ <- checkProto(obj)
      frame <- decodeBody(tpe, obj)
    yield frame

  /** Receiver duty, contract section 1: reject any proto above the supported version. */
  private def checkProto(obj: JsonObject): Either[Rejection, Unit] =
    req(obj, "proto")(jsonInt(_, "proto")).flatMap { p =>
      if p > SupportedProto then Left(Rejection("proto_unsupported"))
      else Right(())
    }

  private def decodeBody(tpe: String, o: JsonObject): Either[Rejection, PortalFrame] =
    tpe match
      case "relay_request" =>
        for
          requestId <- reqUuid(o, "requestId")
          action <- reqString(o, "action")
          params <- req(o, "params")(jsonObject(_, "params"))
          projectRoot <- optString(o, "projectRoot")
        yield RelayRequest(requestId, action, params, projectRoot)

      case "relay_response" =>
        for
          requestId <- reqUuid(o, "requestId")
          output <- reqString(o, "output")
          error <- reqString(o, "error")
        yield RelayResponse(requestId, output, error)

      case "http_request" =>
        for
          requestId <- reqUuid(o, "requestId")
          method <- req(o, "method")(jsonMethod(_, "method"))
          path <- reqString(o, "path")
          headers <- req(o, "headers")(jsonHeaders(_, "headers"))
        yield HttpRequest(requestId, method, path, headers)

      case "http_response" =>
        for
          requestId <- reqUuid(o, "requestId")
          status <- reqInt(o, "status")
          headers <- req(o, "headers")(jsonHeaders(_, "headers"))
          setCookie <- opt(o, "setCookie")(jsonStringArray(_, "setCookie"))
          // Contract 2.4 (D8): `set-cookie` must ride the setCookie array only;
          // a frame carrying it in `headers` together with a `setCookie` array
          // is a field_conflict. A v1-era frame with a LONE `set-cookie` entry
          // in `headers` stays acceptable (legacy tolerance — single-value
          // semantics are loss-free).
          _ <- Either.cond(
            !(headers.exists(_._1 == "set-cookie") && setCookie.nonEmpty),
            (),
            Rejection("field_conflict", fields = Some(List("headers", "setCookie")))
          )
        yield HttpResponse(requestId, status, headers, setCookie.getOrElse(Vector.empty))

      case "body_frame" =>
        for
          requestId <- reqUuid(o, "requestId")
          seq <- reqInt(o, "seq")
          // Contract 2.5: `seq` is a 0-based in-cycle ordinal — a negative seq
          // can never be in-cycle order and is rejected PER FRAME. In-cycle
          // duplicates/regressions are the stream-level face: the bridge drops
          // the whole cycle with a diagnostic (never a partial body).
          _ <- Either.cond(seq >= 0, (), Rejection("invalid_format", field = Some("seq")))
          more <- reqBool(o, "more")
          // Contract 2.5 (v1.4): optional cycle-wide `enc`, absent = none.
          // Canonical omission keeps every enc-absent frame byte-identical to
          // v1.3; an unknown value (zstd et al) is invalid_enum — fail-closed.
          enc <- opt(o, "enc")(jsonEnum(_, "enc", WsDataEncodings))
          data <- req(o, "data")(jsonBase64(_, "data"))
        yield BodyFrame(requestId, seq, more, enc, data)

      case "ws_open" =>
        for
          requestId <- reqUuid(o, "requestId")
          path <- req(o, "path")(jsonAbsolutePath(_, "path"))
          subprotocol <- optString(o, "subprotocol")
          headers <- opt(o, "headers")(jsonHeaders(_, "headers"))
        yield WsOpen(requestId, path, subprotocol, headers)

      case "ws_open_result" =>
        for
          requestId <- reqUuid(o, "requestId")
          accepted <- reqBool(o, "accepted")
          status <- reqInt(o, "status")
        yield WsOpenResult(requestId, accepted, status)

      case "ws_frame" =>
        for
          requestId <- reqUuid(o, "requestId")
          kind <- reqEnum(o, "kind", WsFrameKinds)
          data <- req(o, "data")(jsonBase64(_, "data"))
          fin <- reqBool(o, "fin")
        yield WsFrame(requestId, kind, data, fin)

      case "ws_data_frame" =>
        for
          requestId <- reqUuid(o, "requestId")
          seq <- reqInt(o, "seq")
          // Contract 2.14: a negative seq can never be in-cycle order —
          // rejected PER FRAME (mirrors body_frame 2.5). In-cycle
          // duplicates/regressions and same-message enc/kind mismatches are
          // the stream-level face: the bridge drops the whole cycle.
          _ <- Either.cond(seq >= 0, (), Rejection("invalid_format", field = Some("seq")))
          more <- reqBool(o, "more")
          kind <- reqEnum(o, "kind", WsFrameKinds)
          enc <- reqEnum(o, "enc", WsDataEncodings)
          data <- req(o, "data")(jsonBase64(_, "data"))
        yield WsDataFrame(requestId, seq, more, kind, enc, data)

      case "ws_close" =>
        for
          requestId <- reqUuid(o, "requestId")
          code <- reqInt(o, "code")
          reason <- reqString(o, "reason")
        yield WsClose(requestId, code, reason)

      case "ConsoleTicketMint" =>
        for
          requestId <- reqUuid(o, "requestId")
          mintId <- reqUuid(o, "mintId")
          accountSub <- reqString(o, "accountSub")
          reqOrigin <- reqEnum(o, "reqOrigin", ReqOrigins)
        yield ConsoleTicketMint(requestId, mintId, accountSub, reqOrigin)

      case "ConsoleTicketResult" =>
        for
          requestId <- reqUuid(o, "requestId")
          mintId <- reqUuid(o, "mintId")
          ticket <- optString(o, "ticket")
          expiresInSec <- optInt(o, "expiresInSec")
          error <- optEnum(o, "error", TicketMintErrors)
          // Contract 2.11: the success shape (ticket + expiresInSec, no error)
          // and the failure shape (error only) are mutually exclusive. The
          // conflict is checked before the iff-completeness checks so a frame
          // carrying both sides reports field_conflict (the frozen negative
          // vector's verdict). BOTH members of the success pair are "present
          // if and only if the mint succeeded": expiresInSec without ticket
          // claims success while ticket's absence claims failure — the two
          // fields contradict each other, so that combo is also a
          // field_conflict (no frozen vector covers it; the model-side spec
          // decodes identically so both faces keep agreeing).
          _ <- (ticket.isDefined, expiresInSec.isDefined, error.isDefined) match
            case (true, _, true) | (_, true, true) =>
              Left(Rejection("field_conflict", fields = Some(List("ticket", "error"))))
            case (false, true, false) =>
              Left(Rejection("field_conflict", fields = Some(List("ticket", "expiresInSec"))))
            case (true, false, false) =>
              Left(Rejection("missing_required_field", field = Some("expiresInSec")))
            case (false, false, false) =>
              Left(Rejection("missing_required_field", field = Some("ticket")))
            case _ => Right(())
        yield ConsoleTicketResult(requestId, mintId, ticket, expiresInSec, error)

      case "BindingControl" =>
        for
          kind <- reqEnum(o, "kind", BindingKinds)
          migrationId <- optUuid(o, "migrationId")
          ttlSec <- optInt(o, "ttlSec")
        yield BindingControl(kind, migrationId, ttlSec)

      case "MigrationChunk" =>
        for
          migrationId <- reqUuid(o, "migrationId")
          manifestPath <- reqString(o, "manifestPath")
          chunkIndex <- reqInt(o, "chunkIndex")
          sha256 <- req(o, "sha256")(jsonSha256(_, "sha256"))
          data <- req(o, "data")(jsonBase64(_, "data"))
        yield MigrationChunk(migrationId, manifestPath, chunkIndex, sha256, data)

      case other =>
        Left(Rejection("unknown_type"))

  // ────────────────────────── encoding ──────────────────────────

  /**
   * Canonical serialization: `type` + `proto` envelope first, then schema
   * fields in contract order; absent optionals are omitted (never emitted as
   * null); compact separators.
   */
  def encodeJson(frame: PortalFrame): Json =
    envelopeOf(frame)

  /** Canonical wire text (one relay WS message). */
  def encode(frame: PortalFrame): String = encodeJson(frame).noSpaces

  private def envelope(tpe: String, fields: (String, Option[Json])*): Json =
    val all =
      ("type", Some(Json.fromString(tpe)))
        :: ("proto", Some(Json.fromInt(SupportedProto)))
        :: fields.toList
    Json.fromJsonObject(JsonObject.fromIterable(all.collect { case (k, Some(v)) => (k, v) }))

  private def headersJson(headers: Headers): Json =
    Json.fromJsonObject(JsonObject.fromIterable(headers.map((k, v) => k -> Json.fromString(v))))

  private def b64Encode(bytes: Array[Byte]): String = Base64.getEncoder.encodeToString(bytes)

  private def envelopeOf(frame: PortalFrame): Json =
    frame match
      case fr: RelayRequest =>
        envelope(
          "relay_request",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "action" -> Some(Json.fromString(fr.action)),
          "params" -> Some(Json.fromJsonObject(fr.params)),
          "projectRoot" -> fr.projectRoot.map(Json.fromString)
        )
      case fr: RelayResponse =>
        envelope(
          "relay_response",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "output" -> Some(Json.fromString(fr.output)),
          "error" -> Some(Json.fromString(fr.error))
        )
      case fr: HttpRequest =>
        envelope(
          "http_request",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "method" -> Some(Json.fromString(fr.method)),
          "path" -> Some(Json.fromString(fr.path)),
          "headers" -> Some(headersJson(fr.headers))
        )
      case fr: HttpResponse =>
        envelope(
          "http_response",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "status" -> Some(Json.fromInt(fr.status)),
          "headers" -> Some(headersJson(fr.headers)),
          // Optional, absent omitted (an empty vector is never emitted).
          "setCookie" -> Option.when(fr.setCookie.nonEmpty)(
            Json.fromValues(fr.setCookie.map(Json.fromString))
          )
        )
      case fr: BodyFrame =>
        envelope(
          "body_frame",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "seq" -> Some(Json.fromInt(fr.seq)),
          "more" -> Some(Json.fromBoolean(fr.more)),
          // Contract 2.5 (v1.4): optional, absent omitted — an enc-absent frame
          // keeps its exact v1.3 bytes (vector prefix discipline).
          "enc" -> fr.enc.map(Json.fromString),
          "data" -> Some(Json.fromString(b64Encode(fr.data)))
        )
      case fr: WsOpen =>
        envelope(
          "ws_open",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "path" -> Some(Json.fromString(fr.path)),
          "subprotocol" -> fr.subprotocol.map(Json.fromString),
          // Contract 2.6 (D9): schema order places `headers` after `subprotocol`;
          // absent is encoded by omission (old frames keep their exact bytes).
          "headers" -> fr.headers.map(headersJson)
        )
      case fr: WsOpenResult =>
        envelope(
          "ws_open_result",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "accepted" -> Some(Json.fromBoolean(fr.accepted)),
          "status" -> Some(Json.fromInt(fr.status))
        )
      case fr: WsFrame =>
        envelope(
          "ws_frame",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "kind" -> Some(Json.fromString(fr.kind)),
          "data" -> Some(Json.fromString(b64Encode(fr.data))),
          "fin" -> Some(Json.fromBoolean(fr.fin))
        )
      case fr: WsDataFrame =>
        envelope(
          "ws_data_frame",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "seq" -> Some(Json.fromInt(fr.seq)),
          "more" -> Some(Json.fromBoolean(fr.more)),
          "kind" -> Some(Json.fromString(fr.kind)),
          "enc" -> Some(Json.fromString(fr.enc)),
          "data" -> Some(Json.fromString(b64Encode(fr.data)))
        )
      case fr: WsClose =>
        envelope(
          "ws_close",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "code" -> Some(Json.fromInt(fr.code)),
          "reason" -> Some(Json.fromString(fr.reason))
        )
      case fr: ConsoleTicketMint =>
        envelope(
          "ConsoleTicketMint",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "mintId" -> Some(Json.fromString(fr.mintId)),
          "accountSub" -> Some(Json.fromString(fr.accountSub)),
          "reqOrigin" -> Some(Json.fromString(fr.reqOrigin))
        )
      case fr: ConsoleTicketResult =>
        envelope(
          "ConsoleTicketResult",
          "requestId" -> Some(Json.fromString(fr.requestId)),
          "mintId" -> Some(Json.fromString(fr.mintId)),
          "ticket" -> fr.ticket.map(Json.fromString),
          "expiresInSec" -> fr.expiresInSec.map(Json.fromInt),
          "error" -> fr.error.map(Json.fromString)
        )
      case fr: BindingControl =>
        envelope(
          "BindingControl",
          "kind" -> Some(Json.fromString(fr.kind)),
          "migrationId" -> fr.migrationId.map(Json.fromString),
          "ttlSec" -> fr.ttlSec.map(Json.fromInt)
        )
      case fr: MigrationChunk =>
        envelope(
          "MigrationChunk",
          "migrationId" -> Some(Json.fromString(fr.migrationId)),
          "manifestPath" -> Some(Json.fromString(fr.manifestPath)),
          "chunkIndex" -> Some(Json.fromInt(fr.chunkIndex)),
          "sha256" -> Some(Json.fromString(fr.sha256)),
          "data" -> Some(Json.fromString(b64Encode(fr.data)))
        )

  // ────────────────────────── field decoders ──────────────────────────

  private def req[A](o: JsonObject, name: String)(decode: Json => Either[Rejection, A]): Either[Rejection, A] =
    o(name).toRight(Rejection("missing_required_field", field = Some(name))).flatMap(decode)

  private def opt[A](o: JsonObject, name: String)(decode: Json => Either[Rejection, A]): Either[Rejection, Option[A]] =
    o(name) match
      case None => Right(None)
      case Some(j) => decode(j).map(Some(_))

  private def reqString(o: JsonObject, name: String): Either[Rejection, String] = req(o, name)(jsonString(_, name))
  private def reqInt(o: JsonObject, name: String): Either[Rejection, Int] = req(o, name)(jsonInt(_, name))
  private def reqBool(o: JsonObject, name: String): Either[Rejection, Boolean] = req(o, name)(jsonBool(_, name))
  private def reqUuid(o: JsonObject, name: String): Either[Rejection, String] = req(o, name)(jsonUuid(_, name))

  private def reqEnum(o: JsonObject, name: String, allowed: List[String]): Either[Rejection, String] =
    req(o, name)(jsonEnum(_, name, allowed))

  private def optString(o: JsonObject, name: String): Either[Rejection, Option[String]] =
    opt(o, name)(jsonString(_, name))

  private def optInt(o: JsonObject, name: String): Either[Rejection, Option[Int]] =
    opt(o, name)(jsonInt(_, name))

  private def optUuid(o: JsonObject, name: String): Either[Rejection, Option[String]] =
    opt(o, name)(jsonUuid(_, name))

  private def optEnum(o: JsonObject, name: String, allowed: List[String]): Either[Rejection, Option[String]] =
    opt(o, name)(jsonEnum(_, name, allowed))

  private def jsonString(j: Json, name: String): Either[Rejection, String] =
    j.asString.toRight(Rejection("type_mismatch", field = Some(name), expected = Some("string")))

  private def jsonInt(j: Json, name: String): Either[Rejection, Int] =
    j.asNumber.flatMap(_.toInt).toRight(Rejection("type_mismatch", field = Some(name), expected = Some("int")))

  private def jsonBool(j: Json, name: String): Either[Rejection, Boolean] =
    j.asBoolean.toRight(Rejection("type_mismatch", field = Some(name), expected = Some("bool")))

  private def jsonObject(j: Json, name: String): Either[Rejection, JsonObject] =
    j.asObject.toRight(Rejection("type_mismatch", field = Some(name), expected = Some("object")))

  /** Contract section 1: lowercase hyphenated 8-4-4-4-12 with RFC 4122 version/variant nibbles. */
  private def jsonUuid(j: Json, name: String): Either[Rejection, String] =
    jsonString(j, name).flatMap { s =>
      val wellFormed =
        s.length == 36 && s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
      Either.cond(wellFormed, s, Rejection("invalid_format", field = Some(name)))
    }

  private def jsonEnum(j: Json, name: String, allowed: List[String]): Either[Rejection, String] =
    jsonString(j, name).flatMap { s =>
      Either.cond(
        allowed.contains(s),
        s,
        Rejection("invalid_enum", field = Some(name), allowed = Some(allowed))
      )
    }

  /** Contract 2.3: `method` is the uppercase HTTP method. */
  private def jsonMethod(j: Json, name: String): Either[Rejection, String] =
    jsonString(j, name).flatMap { m =>
      val upper = m.nonEmpty && m == m.toUpperCase(java.util.Locale.ROOT)
      Either.cond(upper, m, Rejection("invalid_format", field = Some(name)))
    }

  /** Contract 2.6: `path` is absolute (leading '/'). */
  private def jsonAbsolutePath(j: Json, name: String): Either[Rejection, String] =
    jsonString(j, name).flatMap(p => Either.cond(p.startsWith("/"), p, Rejection("invalid_format", field = Some(name))))

  /** Contract 2.13: `sha256` is 64 lowercase hex chars. */
  private def jsonSha256(j: Json, name: String): Either[Rejection, String] =
    jsonString(j, name).flatMap(s =>
      Either.cond(s.matches("[0-9a-f]{64}"), s, Rejection("invalid_format", field = Some(name)))
    )

  /**
   * Contract section 1: base64, RFC 4648 section 4 standard alphabet, padded.
   * The canonical re-encode check pins both the alphabet (java.util.Base64
   * rejects stray characters) and the mandatory padding (an unpadded input
   * would not survive re-encoding unchanged).
   */
  private def jsonBase64(j: Json, name: String): Either[Rejection, Array[Byte]] =
    jsonString(j, name).flatMap { s =>
      try
        val bytes = Base64.getDecoder.decode(s)
        if Base64.getEncoder.encodeToString(bytes) == s then Right(bytes)
        else Left(Rejection("invalid_base64", field = Some(name)))
      catch case _: IllegalArgumentException => Left(Rejection("invalid_base64", field = Some(name)))
    }

  private def jsonHeaders(j: Json, name: String): Either[Rejection, Headers] =
    jsonObject(j, name).flatMap { ho =>
      ho.toIterable.foldLeft[Either[Rejection, Headers]](Right(Vector.empty)) { (acc, kv) =>
        acc.flatMap(vs => jsonString(kv._2, name).map(v => vs :+ (kv._1 -> v)))
      }
    }

  /** Contract 2.4 (D8): `setCookie` is an array of strings, one per occurrence. */
  private def jsonStringArray(j: Json, name: String): Either[Rejection, Vector[String]] =
    j.asArray
      .toRight(Rejection("type_mismatch", field = Some(name), expected = Some("array")))
      .flatMap(_.foldLeft[Either[Rejection, Vector[String]]](Right(Vector.empty)) { (acc, el) =>
        acc.flatMap(vs => jsonString(el, name).map(v => vs :+ v))
      })

end PortalWireCodec
