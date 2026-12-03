package nebflow.core

import munit.FunSuite

import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.*
import scala.jdk.CollectionConverters.*

/**
 * 定向验证（config-acl-selflock 批 2b）：
 *  Windows 上 owner-only 收窄在写入方为提权身份（file owner = BUILTIN\Administrators）时，
 *  受限 DACL 仍须显式授予当前交互用户（如 DESKTOP-SPE3UDA\admin）完整 ownerPermissions，
 *  使同机非提权的同一用户仍可读写；同时仍剥离 Everyone / BUILTIN\Users 等第三方 ACE。
 */
class CredentialFileAclElevatedSpec extends FunSuite:

  private final case class StubPrincipal(getName: String) extends UserPrincipal

  private final class RecordingAclView(owner: UserPrincipal) extends AclFileAttributeView:
    private var currentOwner: UserPrincipal = owner
    var writtenAcl: List[AclEntry] = Nil

    override def name(): String = "acl"
    override def getOwner: UserPrincipal = currentOwner
    override def setOwner(newOwner: UserPrincipal): Unit = currentOwner = newOwner
    override def getAcl: java.util.List[AclEntry] = writtenAcl.asJava

    override def setAcl(acl: java.util.List[AclEntry]): Unit =
      writtenAcl = acl.asScala.toList

  test("2b-1 提权写入(owner=BUILTIN\\Administrators != 当前交互用户)时受限DACL须同时授予交互用户完整权限"):
    val adminsGroup = StubPrincipal("BUILTIN\\Administrators")
    val interactiveUser = StubPrincipal("DESKTOP-SPE3UDA\\admin")
    val view = new RecordingAclView(adminsGroup)

    CredentialFileAcl.installOwnerOnlyAce(view, Some(interactiveUser))

    val principals = view.writtenAcl.map(_.principal)
    assert(principals.contains(adminsGroup), "owner (Administrators) ACE must be present")
    assert(
      principals.contains(interactiveUser),
      "interactive user ACE must be present so unelevated same-user can read/write"
    )
    assertEquals(view.writtenAcl.size, 2, "must not grant any third-party principals")
    view.writtenAcl.foreach { entry =>
      assertEquals(entry.`type`, AclEntryType.ALLOW)
      assert(entry.flags.isEmpty, "must remain non-inheriting")
      assertEquals(entry.permissions.asScala.toSet, CredentialFileAcl.expectedBits)
    }

  test("2b-2 非提权写入(owner == 当前交互用户)时保持单条 owner ACE"):
    val user = StubPrincipal("DESKTOP-SPE3UDA\\admin")
    val view = new RecordingAclView(user)

    CredentialFileAcl.installOwnerOnlyAce(view, Some(user))

    assertEquals(view.writtenAcl.size, 1)
    assertEquals(view.writtenAcl.head.principal, user)
    assertEquals(view.writtenAcl.head.permissions.asScala.toSet, CredentialFileAcl.expectedBits)

  test("2b-3 allowedPrincipals 去重且保留 owner 与不同交互用户"):
    val adminsGroup = StubPrincipal("BUILTIN\\Administrators")
    val interactiveUser = StubPrincipal("DESKTOP-SPE3UDA\\admin")

    assertEquals(
      CredentialFileAcl.allowedPrincipals(adminsGroup, Some(interactiveUser)),
      List(adminsGroup, interactiveUser)
    )
    assertEquals(
      CredentialFileAcl.allowedPrincipals(interactiveUser, Some(interactiveUser)),
      List(interactiveUser)
    )
    assertEquals(
      CredentialFileAcl.allowedPrincipals(adminsGroup, None),
      List(adminsGroup)
    )

  test("2b-4 Windows实机ACL收窄后仍对当前交互用户可读写且无第三方ACE（非Windows跳过）"):
    assume(
      CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName),
      "Windows-only real NTFS ACL assertion (skipped on non-Windows hosts)"
    )
    val dir = Files.createTempDirectory("nb-win-elevated-acl")
    val file = dir.resolve("config.json")
    try
      Files.writeString(file, """{"ok":true}""")
      CredentialFileAcl.restrict(file)

      assert(CredentialFileAcl.windowsTight(file), "restricted file must satisfy windowsTight")
      val ch = Files.newByteChannel(file, java.util.EnumSet.of(StandardOpenOption.READ, StandardOpenOption.WRITE))
      ch.close()

      val view = Files.getFileAttributeView(file, classOf[AclFileAttributeView])
      val interactive = CredentialFileAcl.resolveInteractiveUser(file)
      assert(interactive.isDefined, "current interactive user must resolve on Windows")
      val acl = view.getAcl.asScala.toList
      assert(
        acl.exists(e => e.`type` == AclEntryType.ALLOW && e.principal == interactive.get),
        s"DACL must explicitly allow interactive user ${interactive.get.getName}, got: ${acl.map(_.principal.getName)}"
      )
      assert(
        !acl.exists(e =>
          val n = e.principal.getName
          n.equalsIgnoreCase("Everyone") || n.equalsIgnoreCase("BUILTIN\\Users")
        ),
        "DACL must remain tightened (no Everyone / BUILTIN\\Users)"
      )
    finally
      try Files.deleteIfExists(file)
      catch case _: Exception => ()
      try Files.deleteIfExists(dir)
      catch case _: Exception => ()
