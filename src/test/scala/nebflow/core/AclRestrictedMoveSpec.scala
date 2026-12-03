package nebflow.core

import munit.FunSuite

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.*
import java.util.EnumSet

import scala.jdk.CollectionConverters.*

/**
 * cfgwrite 批（2026-12-01）— Windows rename 面的 DELETE 位判据（缺陷①的机制钉）。
 *
 * 缺陷形态（provider-add-save E2E + AclMoveTest 因果实验实测）：`CredentialFileAcl.
 * ownerPermissions` 的 owner-only ACE 原先不含 `DELETE`；`AtomicJson.
 * writeSyncRestricted` 第③步 `Files.move(tmp, target, REPLACE_EXISTING,
 * ATOMIC_MOVE)` 在「父目录无 FILE_DELETE_CHILD」的数据根上被 tmp 自己的 DACL 拒
 * （Windows rename 需要被移文件的 DELETE 位，或父目录的 DC 位）。`Authenticated
 * Users:(M)`（Modify 不含 DC）即触发——隔离 home 全部受限写（boot 收敛/seed/写前
 * 快照/配置本体）逐笔必败、tmp 永久滞留；生产 `admin:(OI)(CI)(F)`（F 含 DC）靠
 * 目录位侥幸通过。
 *
 * 本 spec 在真实 Windows 文件系统上钉五条：
 *   R1 缺陷形（红面）：目录 Modify 形（无 DC）+ tmp 修前形 ACE（无 DELETE）⇒ move 被拒；
 *   R2 换目标面（红面）：tmp 带 DELETE、target 是无 DELETE 的旧受限文件 ⇒ 同因被拒；
 *   R3 期望形（绿面）：同目录、tmp ACE 带 DELETE ⇒ move 成功；
 *   R4 生产链（绿面）：[[AtomicJson.writeSyncRestricted]] 全链在 Modify 形目录上
 *      两连写成功、无 tmp 残留、target 位集合 == [[CredentialFileAcl.expectedBits]]；
 *   R5 期望位集合含 DELETE 且 mask == 0x17019f（任意宿主可跑的定义层互钉）。
 *
 * Windows 专属：ACL 视图与 rename 语义都是 NTFS 的；POSIX 宿主无该缺陷面，
 * 显式 skip（munit assume，跳过时打印原因）。目录 DACL 只动本 spec 的私有临时
 * 目录；每个用例 try/finally 恢复满位 ACE（无 DC 的目录里删文件需要文件自身的
 * DELETE 位），再按「子先父后」清树。
 */
class AclRestrictedMoveSpec extends FunSuite:

  private def windowsOnly(): Unit =
    assume(
      CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName),
      "Windows-only: the rename/DELETE face is an NTFS ACL semantics defect (POSIX hosts have no NTFS ACL view and no such failure mode) — skipped by design, not by omission"
    )

  /** owner-only ACE 构造（与生产 [[CredentialFileAcl.ownerOnlyAce]] 同形，位集合可指定）。 */
  private def ownerAce(owner: UserPrincipal, perms: EnumSet[AclEntryPermission]): AclEntry =
    AclEntry
      .newBuilder()
      .setType(AclEntryType.ALLOW)
      .setPrincipal(owner)
      .setPermissions(perms)
      .build()

  /**
   * 「目录只有 Modify」的形态：owner 对目录自身的全套数据/属性/控制位（icacls
   * Modify 语义含对目录自身的 D），**刻意不带 FILE_DELETE_CHILD** —— Modify 与
   * Full control 的判别位，也是缺陷①的触发条件。调用后目录 DACL = 保护形 +
   * 仅此一条 owner ACE。
   */
  private def narrowDirLikeModify(dir: java.nio.file.Path): Unit =
    val view = Files.getFileAttributeView(dir, classOf[AclFileAttributeView])
    val perms = EnumSet.of(
      AclEntryPermission.READ_DATA,
      AclEntryPermission.WRITE_DATA,
      AclEntryPermission.APPEND_DATA,
      AclEntryPermission.READ_NAMED_ATTRS,
      AclEntryPermission.WRITE_NAMED_ATTRS,
      AclEntryPermission.READ_ATTRIBUTES,
      AclEntryPermission.WRITE_ATTRIBUTES,
      AclEntryPermission.DELETE, // 对目录自身的 D（Modify 含），无 DELETE_CHILD
      AclEntryPermission.READ_ACL,
      AclEntryPermission.WRITE_ACL,
      AclEntryPermission.SYNCHRONIZE
    )
    view.setAcl(java.util.List.of(ownerAce(view.getOwner, perms)))

  /** 修前形文件 ACE：[[CredentialFileAcl.ownerPermissions]] 去 DELETE（缺陷①的形态）。 */
  private def preFixFilePerms: EnumSet[AclEntryPermission] =
    val set = CredentialFileAcl.ownerPermissions.clone().asInstanceOf[EnumSet[AclEntryPermission]]
    set.remove(AclEntryPermission.DELETE)
    set

  /** 把文件/目录 DACL 恢复成满位 owner ACE（清场可删）。best-effort，不遮蔽断言。 */
  private def restoreFullAce(p: java.nio.file.Path): Unit =
    try
      val view = Files.getFileAttributeView(p, classOf[AclFileAttributeView])
      if view != null then view.setAcl(java.util.List.of(ownerAce(view.getOwner, CredentialFileAcl.ownerPermissions)))
    catch case _: Exception => ()

  /** 在 Modify 形目录里建一枚带指定 ACE 的文件。 */
  private def seededFile(
    dir: java.nio.file.Path,
    name: String,
    content: String,
    perms: EnumSet[AclEntryPermission]
  ): java.nio.file.Path =
    val p = dir.resolve(name)
    Files.write(p, content.getBytes("UTF-8"))
    Files
      .getFileAttributeView(p, classOf[AclFileAttributeView])
      .setAcl(java.util.List.of(ownerAce(Files.getOwner(p), perms)))
    p

  /** 同目录里本产品命名形态的残留清单（tmp / aclrebuild），流式读后即关（句柄不滞留）。 */
  private def residue(dir: java.nio.file.Path): List[String] =
    val stream = Files.newDirectoryStream(dir)
    try
      stream
        .iterator()
        .asScala
        .map(_.getFileName.toString)
        .filter(n => n.contains(".tmp.") || n.contains(".aclrebuild-"))
        .toList
        .sorted
    finally stream.close()

  /** jdk-io 清树：先恢复满位 ACE 再「子先父后」删（流式遍历用完即关）。 */
  private def cleanup(dir: java.nio.file.Path, restore: java.nio.file.Path*): Unit =
    restore.foreach(restoreFullAce)
    restoreFullAce(dir)
    val stream = Files.walk(dir)
    try
      stream.iterator().asScala.toList.reverse.foreach { p =>
        try Files.deleteIfExists(p)
        catch case _: Exception => () // 残留由宿主临时目录策略兜底
      }
    finally stream.close()

  test("R1 缺陷形：Modify 形目录 + 修前形 tmp ACE（无 DELETE）⇒ Files.move 被拒") {
    windowsOnly()
    val dir = Files.createTempDirectory("acl-move-red1")
    narrowDirLikeModify(dir)
    val src = seededFile(dir, "config.json.tmp.red1", """{"v":1}""", preFixFilePerms)
    val dst = dir.resolve("config.json")
    try
      val e = intercept[Exception] {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      }
      println(s"[R1] denial = ${e.getClass.getName}: ${e.getMessage}")
      e match
        case fse: java.nio.file.FileSystemException =>
          // #3581 形状观测（Windows 上 getMessage 只有 src -> dst，原因文本缺席）
          println(s"[R1] message shape: reason=${fse.getReason} file=${fse.getFile} other=${fse.getOtherFile}")
          assert(
            Option(fse.getReason).forall(_.trim.isEmpty),
            "本机预期形状：Windows move 拒绝的 message 不带原因文本（#3581 的直接成因）"
          )
        case other => fail(s"expected FileSystemException family, got ${other.getClass.getName}: $other")
      assert(!Files.exists(dst), "被拒的 move 不得留下半成品目标")
      assert(Files.exists(src), "被拒的 move 不得删源")
    finally cleanup(dir, src)
  }

  test("R2 换目标面：target 是无 DELETE 的旧受限文件 + Modify 形目录 ⇒ REPLACE_EXISTING move 同因被拒") {
    windowsOnly()
    val dir = Files.createTempDirectory("acl-move-red2")
    narrowDirLikeModify(dir)
    // 生产第二次保存的真实盘面：target = 上一笔成功受限写落下的文件（旧 ACE 无 DELETE）
    val dst = seededFile(dir, "config.json", """{"v":"old"}""", preFixFilePerms)
    // 新 tmp 已按（修复后的）新 ACE 装 DELETE —— 排除源面，只钉目标面
    val src = seededFile(dir, "config.json.tmp.red2", """{"v":"new"}""", CredentialFileAcl.ownerPermissions)
    try
      val e = intercept[Exception] {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      }
      println(s"[R2] denial = ${e.getClass.getName}: ${e.getMessage}")
      assert(Files.exists(dst) && Files.readString(dst) == """{"v":"old"}""", "旧目标原样")
      assert(Files.exists(src), "被拒的 move 不得删源")
    finally cleanup(dir, src, dst)
  }

  test("R3 期望形：同目录、tmp ACE 带 DELETE ⇒ move 成功且 tmp 消失") {
    windowsOnly()
    val dir = Files.createTempDirectory("acl-move-green")
    narrowDirLikeModify(dir)
    val src = seededFile(dir, "config.json.tmp.green", """{"v":2}""", CredentialFileAcl.ownerPermissions)
    val dst = dir.resolve("config.json")
    try
      Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      assertEquals(Files.readString(dst), """{"v":2}""", "内容随 rename 落到目标")
      assert(!Files.exists(src), "源 tmp 已消失")
      // 落地文件的位集合 == 期望集合（rename 原样带过 tmp 的 DACL）
      val view = Files.getFileAttributeView(dst, classOf[AclFileAttributeView])
      val bits = view.getAcl.asScala
        .find(e => e.`type` == AclEntryType.ALLOW && e.principal == view.getOwner)
        .map(_.permissions.asScala.toSet)
        .getOrElse(Set.empty)
      assertEquals(bits, CredentialFileAcl.expectedBits, "rename 带过的新 ACE 位集合 == ownerPermissions")
    finally cleanup(dir, dst)
  }

  test("R4 生产链：writeSyncRestricted 全链在 Modify 形目录上两连写成功、零残留、target 位集合到位") {
    windowsOnly()
    val dir = Files.createTempDirectory("acl-move-chain")
    narrowDirLikeModify(dir)
    val targetNio = dir.resolve("config.json")
    val target = os.Path(targetNio, os.pwd)
    try
      // 首写（创建）+ 再写（REPLACE_EXISTING 换旧）—— 生产「保存两次」的两张脸
      AtomicJson.writeSyncRestricted(target, """{"apiKey":"sk-first"}""")
      AtomicJson.writeSyncRestricted(target, """{"apiKey":"sk-second"}""")
      assertEquals(Files.readString(targetNio), """{"apiKey":"sk-second"}""", "第二笔保存生效")
      // target 位集合 == 期望集合（第②步 restrict 是收窄权威）
      val view = Files.getFileAttributeView(targetNio, classOf[AclFileAttributeView])
      val bits = view.getAcl.asScala
        .find(e => e.`type` == AclEntryType.ALLOW && e.principal == view.getOwner)
        .map(_.permissions.asScala.toSet)
        .getOrElse(Set.empty)
      assertEquals(bits, CredentialFileAcl.expectedBits, s"target ACE = ${CredentialFileAcl.AclMask.names(bits)}")
      // 零 tmp 残留（改前这里每笔写泄一枚）
      assertEquals(residue(dir), List.empty, "无 tmp/aclrebuild 残留")
    finally cleanup(dir, targetNio)
  }

  test("R5 期望位集合含 DELETE 且 mask == 0x17019f（定义层互钉，任意宿主可跑）") {
    assert(
      CredentialFileAcl.expectedBits.contains(AclEntryPermission.DELETE),
      "DELETE 必须在期望集合内（cfgwrite 批 rename 面判据）"
    )
    assertEquals(CredentialFileAcl.maskOf(CredentialFileAcl.expectedBits), 0x17019fL)
  }

end AclRestrictedMoveSpec
