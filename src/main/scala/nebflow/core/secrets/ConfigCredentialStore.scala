package nebflow.core.secrets

import nebflow.core.CredentialFileAcl

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, StandardCopyOption, StandardOpenOption}
import java.util.UUID

/** Draft primitive for config credentials. Callers must not log values or exception messages. */
object ConfigCredentialStore:
  private val Prefix = "secret:config-"
  private val Name = "config-[a-f0-9]{32}".r

  /** Mint a new immutable reference; publication happens only after a complete atomic write. */
  def mint(root: os.Path, value: String): String =
    val dir = (root / "secrets").toNIO
    Files.createDirectories(dir)
    CredentialFileAcl.restrictDirectory(dir)
    val name = "config-" + UUID.randomUUID().toString.replace("-", "")
    val tmp = dir.resolve("." + name + ".tmp")
    val target = dir.resolve(name)
    try
      try Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      catch
        // 无 POSIX 属性视图（Windows）：先用继承 ACL 建空文件，随后的
        // CredentialFileAcl.restrict 是声明的收窄步（与 SecretsStore.createOwnerOnly 同形）。
        case _: UnsupportedOperationException =>
          try Files.deleteIfExists(tmp)
          catch case _: Exception => ()
          Files.createFile(tmp)
      Files.write(tmp, value.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE)
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
      // 收窄步（无 POSIX 视图时这是唯一收紧点：ACL 面 owner-only）——与 SecretsStore 同形。
      CredentialFileAcl.restrict(target)
      AccountCloudSyncHooks.notifySecretChanged(root, name)
      "secret:" + name
    finally Files.deleteIfExists(tmp)

  def persist(root: os.Path, value: String): String =
    if value.isEmpty || value.startsWith("secret:") then value else mint(root, value)

  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.config.credentials")

  def resolveManaged(root: os.Path, value: String, reader: String): String =
    resolve(root, value, reader, (who, ref) => logger.infoSync(s"credential read: reader=$who reference=$ref"))

  /** Managed reads are audited; arbitrary reads by a same-identity shell are not interceptable here. */
  def resolve(root: os.Path, input: String, reader: String, audit: (String, String) => Unit): String =
    if !input.startsWith(Prefix) then input
    else
      val name = input.stripPrefix("secret:")
      if !Name.matches(name) then throw new IllegalArgumentException("Invalid credential reference")
      audit(reader, input)
      val path = (root / "secrets" / name).toNIO
      try
        if !Files.exists(path) then throw new java.nio.file.NoSuchFileException(name)
        // 无 POSIX 属性视图（Windows）时跳过 mode 检查：收窄由 ACL 面负责，读面只认
        // 「存在且可读」。不能直接调 getPosixFilePermissions —— Windows 会抛
        // UnsupportedOperationException，令每个 secret: 引用（含全部 provider key）
        // 在运行与探针路径上一起失败。
        if path.getFileSystem.supportedFileAttributeViews().contains("posix") then
          val permissions = Files.getPosixFilePermissions(path)
          if !permissions.contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ) then
            throw new java.nio.file.AccessDeniedException(name)
        new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
      catch
        case _: java.nio.file.NoSuchFileException =>
          throw new IllegalStateException("Credential reference is missing")
        case _: java.nio.file.AccessDeniedException =>
          throw new IllegalStateException("Credential reference is unreadable")
end ConfigCredentialStore
