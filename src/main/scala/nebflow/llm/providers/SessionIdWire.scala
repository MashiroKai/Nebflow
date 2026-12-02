package nebflow.llm.providers

import io.circe.Json
import io.circe.syntax.*

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * Pure session-ID normalization for outbound LLM HTTP headers and request bodies.
 *
 *   - Standard UUIDs (e.g. main/fork session IDs) are preserved in lowercase.
 *   - Non-standard IDs (e.g. `delegate-nebflow-88c4d96a`, `ask-xxxx`, `dd-xxxx`) are
 *     deterministically mapped to an RFC 4122 v5-style UUID via SHA-256 over a fixed
 *     namespace + raw ID, with no prefix (`s2a-` / `delegate-`).
 *   - Empty, null, blank, or non-conversational auxiliary IDs (`health-check`,
 *     `llm-probe`, `selection-explain`) return `None`.
 */
object SessionIdWire:

  private val UuidRegex =
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$".r

  // Fixed namespace UUID for deterministic Stand wire session-ID derivation.
  private val NamespaceBytes: Array[Byte] =
    val ns = UUID.fromString("7d4c9a10-6e3f-4b82-9a51-2c8e4f0d1b3a")
    val msb = ns.getMostSignificantBits
    val lsb = ns.getLeastSignificantBits
    Array(
      (msb >>> 56).toByte,
      (msb >>> 48).toByte,
      (msb >>> 40).toByte,
      (msb >>> 32).toByte,
      (msb >>> 24).toByte,
      (msb >>> 16).toByte,
      (msb >>> 8).toByte,
      msb.toByte,
      (lsb >>> 56).toByte,
      (lsb >>> 48).toByte,
      (lsb >>> 40).toByte,
      (lsb >>> 32).toByte,
      (lsb >>> 24).toByte,
      (lsb >>> 16).toByte,
      (lsb >>> 8).toByte,
      lsb.toByte
    )

  private val AuxiliaryIds: Set[String] = Set(
    "health-check",
    "llm-probe",
    "selection-explain"
  )

  lazy val defaultDeviceId: String =
    val raw =
      try Option(java.net.InetAddress.getLocalHost.getHostName).filter(_.trim.nonEmpty).getOrElse("stand-local")
      catch case _: Throwable => "stand-local"
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))
    digest.take(16).map(b => f"${b & 0xff}%02x").mkString

  def normalize(raw: Option[String]): Option[String] =
    raw.flatMap(s => Option(s)).map(_.trim).filter(_.nonEmpty).flatMap { id =>
      if AuxiliaryIds.contains(id) then None
      else if UuidRegex.matches(id) then Some(id.toLowerCase)
      else Some(deterministicUuidV5(id))
    }

  private def deterministicUuidV5(rawId: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.update(NamespaceBytes)
    md.update(rawId.getBytes(StandardCharsets.UTF_8))
    val hash = md.digest()
    val bytes = new Array[Byte](16)
    System.arraycopy(hash, 0, bytes, 0, 16)
    // RFC 4122 version 5 (bits 4-7 of byte 6 = 0101) & variant 10xx (bits 6-7 of byte 8 = 10)
    bytes(6) = ((bytes(6) & 0x0f) | 0x50).toByte
    bytes(8) = ((bytes(8) & 0x3f) | 0x80).toByte
    var msb = 0L
    var lsb = 0L
    var i = 0
    while i < 8 do
      msb = (msb << 8) | (bytes(i) & 0xffL)
      i += 1
    while i < 16 do
      lsb = (lsb << 8) | (bytes(i) & 0xffL)
      i += 1
    new UUID(msb, lsb).toString

  def anthropicUserIdJson(sessionUuid: String, deviceId: String = defaultDeviceId): String =
    Json
      .obj(
        "device_id" -> deviceId.asJson,
        "account_uuid" -> "".asJson,
        "session_id" -> sessionUuid.asJson
      )
      .noSpaces

end SessionIdWire
