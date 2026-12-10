package nebflow.core.secrets

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.{Arrays, Base64}
import javax.crypto.{AEADBadTagException, Cipher, SecretKeyFactory}
import javax.crypto.spec.{GCMParameterSpec, PBEKeySpec, SecretKeySpec}

/**
 * 账号级端到端加密（E2EE）信封原语（M1）。
 *
 * 复用 [[nebflow.core.migration.SecretsCrypto]] 同款纯 JDK 参数：
 *   - KDF：`PBKDF2WithHmacSHA256`（≥ 600,000 次迭代）从独立同步主密码派生 256-bit `KEK`；
 *   - DEK：随机 256-bit `AES-256-GCM` 数据密钥，由 `KEK` 包裹（`wrappedDekB64` + `dekNonceB64`）；
 *   - 业务密文：由 `DEK` 加密（12B 随机 nonce + 128-bit GCM auth tag + AAD 绑定）；
 *   - 主密码、`KEK` 与明文 `DEK` 仅驻留内存并在 `finally` 中清零，永不上行、永不落明文盘。
 */
object E2eeEnvelopeCrypto:

  val KdfName: String = "PBKDF2WithHmacSHA256"
  val CipherName: String = "AES-256-GCM"
  val MinIterations: Int = 600_000
  val DefaultIterations: Int = 600_000
  val SaltBytes: Int = 16
  val NonceBytes: Int = 12
  val DekBytes: Int = 32
  val KeyBits: Int = 256
  val GcmTagBits: Int = 128

  final case class WrappedDek(wrappedDekB64: String, dekNonceB64: String)
  final case class EncryptedBlob(ciphertextB64: String, nonceB64: String)

  private val rng = new SecureRandom()

  def generateSalt(): Array[Byte] =
    val out = new Array[Byte](SaltBytes)
    rng.nextBytes(out)
    out

  def generateDek(): Array[Byte] =
    val out = new Array[Byte](DekBytes)
    rng.nextBytes(out)
    out

  def generateNonce(): Array[Byte] =
    val out = new Array[Byte](NonceBytes)
    rng.nextBytes(out)
    out

  def zeroize(bytes: Array[Byte]): Unit =
    if bytes != null then Arrays.fill(bytes, 0.toByte)

  def zeroizeChars(chars: Array[Char]): Unit =
    if chars != null then Arrays.fill(chars, '\u0000')

  def dekWrapAad(kekVersion: Int): String = s"stand-e2ee:dek:v$kekVersion"

  def deriveKek(
    masterPassword: Array[Char],
    salt: Array[Byte],
    iterations: Int = DefaultIterations
  ): Either[String, Array[Byte]] =
    if masterPassword == null || masterPassword.isEmpty then Left("Master password must not be empty")
    else if salt == null || salt.length < SaltBytes then Left("Invalid KDF salt")
    else if iterations < MinIterations then Left(s"KDF iterations must be >= $MinIterations")
    else
      val spec = new PBEKeySpec(masterPassword, salt, iterations, KeyBits)
      try Right(SecretKeyFactory.getInstance(KdfName).generateSecret(spec).getEncoded)
      catch case e: Exception => Left(s"KEK derivation failed: ${e.getMessage}")
      finally spec.clearPassword()

  def wrapDek(
    dek: Array[Byte],
    kek: Array[Byte],
    kekVersion: Int = 1
  ): Either[String, WrappedDek] =
    if dek == null || dek.length != DekBytes then Left("Invalid DEK length")
    else if kek == null || kek.length != DekBytes then Left("Invalid KEK length")
    else
      encryptItem(dek, kek, dekWrapAad(kekVersion)).map { blob =>
        WrappedDek(wrappedDekB64 = blob.ciphertextB64, dekNonceB64 = blob.nonceB64)
      }

  def unwrapDek(
    wrappedDekB64: String,
    dekNonceB64: String,
    kek: Array[Byte],
    kekVersion: Int = 1
  ): Either[String, Array[Byte]] =
    if kek == null || kek.length != DekBytes then Left("Invalid KEK length")
    else
      decryptItem(wrappedDekB64, dekNonceB64, kek, dekWrapAad(kekVersion)).flatMap { dek =>
        if dek.length != DekBytes then
          zeroize(dek)
          Left("Unwrapped DEK has invalid length")
        else Right(dek)
      }

  def encryptItem(
    plaintext: Array[Byte],
    dek: Array[Byte],
    aad: String
  ): Either[String, EncryptedBlob] =
    if dek == null || dek.length != DekBytes then Left("Invalid DEK length")
    else if plaintext == null then Left("Plaintext must not be null")
    else
      val nonce = generateNonce()
      try
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(GcmTagBits, nonce))
        if aad != null && aad.nonEmpty then cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8))
        val cipherText = cipher.doFinal(plaintext)
        Right(
          EncryptedBlob(
            ciphertextB64 = Base64.getEncoder.encodeToString(cipherText),
            nonceB64 = Base64.getEncoder.encodeToString(nonce)
          )
        )
      catch case e: Exception => Left(s"E2EE encryption failed: ${e.getMessage}")

  def decryptItem(
    ciphertextB64: String,
    nonceB64: String,
    dek: Array[Byte],
    aad: String
  ): Either[String, Array[Byte]] =
    if dek == null || dek.length != DekBytes then Left("Invalid DEK length")
    else if ciphertextB64 == null || ciphertextB64.isBlank || nonceB64 == null || nonceB64.isBlank then
      Left("Encrypted payload or nonce is empty")
    else
      try
        val nonce = Base64.getDecoder.decode(nonceB64)
        val cipherText = Base64.getDecoder.decode(ciphertextB64)
        if nonce.length != NonceBytes then Left(s"Invalid GCM nonce length: ${nonce.length}")
        else if cipherText.length < 16 then Left("Truncated GCM ciphertext")
        else
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(GcmTagBits, nonce))
          if aad != null && aad.nonEmpty then cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8))
          Right(cipher.doFinal(cipherText))
      catch
        case _: AEADBadTagException =>
          Left("Decryption failed: wrong master password or corrupted/tampered ciphertext")
        case e: IllegalArgumentException =>
          Left(s"Invalid base64 ciphertext/nonce: ${e.getMessage}")
        case e: Exception =>
          Left(s"E2EE decryption failed: ${e.getMessage}")

end E2eeEnvelopeCrypto
