package nebflow.core.migration

import nebflow.core.migration.MigrationManifest.EncryptionMeta
import java.nio.file.Files
import java.security.SecureRandom
import java.util.{Arrays, Base64}
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.{GCMParameterSpec, PBEKeySpec, SecretKeySpec}

/**
 * 迁移包凭据加密器（PBKDF2WithHmacSHA256 + AES-256-GCM，纯 JDK 实现，零第三方依赖）。
 *
 * 格式：`secrets.enc` = `[12-byte GCM IV || ciphertext + 16-byte GCM auth tag]`，
 * 明文负载为标准 `.tar.gz` 归档（含 `secrets/`、`secrets/.askuser/`、`secrets-meta.json`、`secrets-catalog.md`）。
 * 口令与派生密钥仅驻留内存并在 `finally` 中清零，绝不落盘、不打日志。
 */
object SecretsCrypto:

  val KdfName: String = "PBKDF2WithHmacSHA256"
  val CipherName: String = "AES-256-GCM"
  val DefaultIterations: Int = 600_000
  private val SaltBytes = 16
  private val IvBytes = 12
  private val KeyBits = 256
  private val GcmTagBits = 128

  private val rng = new SecureRandom()

  def encrypt(
    entries: Seq[TarGzArchive.ArchiveEntry],
    passphrase: Array[Char],
    iterations: Int = DefaultIterations
  ): Either[String, (Array[Byte], EncryptionMeta)] =
    if passphrase == null || passphrase.isEmpty then Left("Passphrase must not be empty")
    else
      val tmpTar = os.Path(Files.createTempFile("stand-secrets-", ".tar.gz"))
      val salt = new Array[Byte](SaltBytes)
      val iv = new Array[Byte](IvBytes)
      rng.nextBytes(salt)
      rng.nextBytes(iv)
      var keyBytes: Array[Byte] = null
      try
        TarGzArchive.write(tmpTar, entries)
        val plainTarBytes = Files.readAllBytes(tmpTar.toNIO)
        keyBytes = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GcmTagBits, iv))
        val cipherText = cipher.doFinal(plainTarBytes)
        val out = new Array[Byte](IvBytes + cipherText.length)
        System.arraycopy(iv, 0, out, 0, IvBytes)
        System.arraycopy(cipherText, 0, out, IvBytes, cipherText.length)
        val meta = EncryptionMeta(
          secretsEncrypted = true,
          kdf = KdfName,
          iterations = iterations,
          cipher = CipherName,
          saltBase64 = Base64.getEncoder.encodeToString(salt)
        )
        Right((out, meta))
      catch case e: Exception => Left(s"Secrets encryption failed: ${e.getMessage}")
      finally
        if keyBytes != null then Arrays.fill(keyBytes, 0.toByte)
        try os.remove(tmpTar)
        catch case _: Throwable => ()

  def decrypt(
    encBytes: Array[Byte],
    passphrase: Array[Char],
    meta: EncryptionMeta,
    targetStagingDir: os.Path
  ): Either[String, List[String]] =
    if passphrase == null || passphrase.isEmpty then Left("Passphrase must not be empty")
    else if encBytes.length <= IvBytes + 16 then Left("Encrypted secrets payload is truncated or invalid")
    else if meta.kdf != KdfName || meta.cipher != CipherName then
      Left(s"Unsupported secrets encryption: kdf=${meta.kdf}, cipher=${meta.cipher}")
    else
      val tmpTar = os.Path(Files.createTempFile("stand-secrets-dec-", ".tar.gz"))
      var keyBytes: Array[Byte] = null
      try
        val salt = Base64.getDecoder.decode(meta.saltBase64)
        val iv = Arrays.copyOfRange(encBytes, 0, IvBytes)
        val cipherText = Arrays.copyOfRange(encBytes, IvBytes, encBytes.length)
        keyBytes = deriveKey(passphrase, salt, meta.iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GcmTagBits, iv))
        val plainTarBytes = cipher.doFinal(cipherText)
        Files.write(tmpTar.toNIO, plainTarBytes)
        val extracted = TarGzArchive.extractTo(tmpTar, targetStagingDir)
        Right(extracted)
      catch
        case _: javax.crypto.AEADBadTagException =>
          Left("Decryption failed: incorrect passphrase or corrupted/tampered secrets.enc")
        case e: Exception =>
          Left(s"Secrets decryption failed: ${e.getMessage}")
      finally
        if keyBytes != null then Arrays.fill(keyBytes, 0.toByte)
        try os.remove(tmpTar)
        catch case _: Throwable => ()

  private def deriveKey(passphrase: Array[Char], salt: Array[Byte], iterations: Int): Array[Byte] =
    val spec = new PBEKeySpec(passphrase, salt, iterations, KeyBits)
    try SecretKeyFactory.getInstance(KdfName).generateSecret(spec).getEncoded
    finally spec.clearPassword()

end SecretsCrypto
