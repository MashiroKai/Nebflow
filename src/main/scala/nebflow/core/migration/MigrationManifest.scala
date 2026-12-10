package nebflow.core.migration

import io.circe.generic.semiauto.*
import io.circe.{Decoder, Encoder}

import java.security.MessageDigest

object MigrationManifest:

  val FormatVersion: Int = 1
  val ManifestFileName: String = "manifest.json"
  val SecretsBundleFileName: String = "secrets.enc"

  final case class ManifestItem(
    archivePath: String,
    category: String,
    sizeBytes: Long,
    sha256: String
  )

  final case class SessionStats(
    residentCount: Int,
    ephemeralIncludedCount: Int,
    ephemeralExcludedCount: Int,
    orphanCount: Int,
    totalSessionBytes: Long,
    excludedSessionBytes: Long
  )

  final case class SecretMetaEntry(
    name: String,
    purpose: String,
    updatedAt: Long
  )

  final case class EncryptionMeta(
    secretsEncrypted: Boolean,
    kdf: String,
    iterations: Int,
    cipher: String,
    saltBase64: String
  )

  final case class Manifest(
    formatVersion: Int,
    createdAt: Long,
    sourceDeviceId: Option[String],
    sourceHostName: String,
    retentionDays: Int,
    allSessions: Boolean,
    items: List[ManifestItem],
    sessionStats: SessionStats,
    secretsMetadata: List[SecretMetaEntry],
    encryption: Option[EncryptionMeta] = None,
    sourceAccountDir: Option[String] = None
  )

  given Encoder[ManifestItem] = deriveEncoder
  given Decoder[ManifestItem] = deriveDecoder
  given Encoder[SessionStats] = deriveEncoder
  given Decoder[SessionStats] = deriveDecoder
  given Encoder[SecretMetaEntry] = deriveEncoder
  given Decoder[SecretMetaEntry] = deriveDecoder
  given Encoder[EncryptionMeta] = deriveEncoder
  given Decoder[EncryptionMeta] = deriveDecoder
  given Encoder[Manifest] = deriveEncoder
  given Decoder[Manifest] = deriveDecoder

  def sha256Hex(bytes: Array[Byte]): String =
    val md = MessageDigest.getInstance("SHA-256")
    md.update(bytes)
    md.digest().map(b => f"${b & 0xff}%02x").mkString

end MigrationManifest
