package nebflow.core

import munit.FunSuite

import java.nio.file.Files
import java.nio.file.attribute.*

import scala.jdk.CollectionConverters.*

/**
 * cfgwrite ⑤（2026-12-01）— 滞留写残迹清理腿的判据。
 *
 * 缺陷形态（provider-add-save E2E + rev2 报告 ③）：`AtomicJson` 受限写失败的
 * tmp（`<name>.tmp.<uuid>`）在外层兜底 `os.remove` 同因失败时**永久滞留、无人
 * 清理**——隔离 home 实物 15 枚（数据根层 8 + backups 7）。本 spec 钉
 * [[AtomicJson.cleanupStaleTmp]] 的四条边界：
 *   U1 陈旧阈：只删 mtime ≥ maxAge 的件（在飞写者的新鲜 tmp 永不误删）；
 *   U2 旧 ACE 自愈：无 DELETE 位的缺陷批残留件（Modify 形目录，无目录 DC 可借）
 *      走 restrict-满位-ACE 再删——这条腿是负控环境清场唯一的自愈路径；
 *   U3 命名形态：非 `<anything>.tmp.<uuid>`（非十六进制 uuid / 无后缀）一律不动；
 *   U4 只删文件：同名目录一律不动。
 *
 * U2 是 Windows 专属（NTFS ACL 语义）；POSIX 宿主显式 skip 并标注原因。
 * 「拔掉清理腿 ⇒ 滞留用例红」的 jar 级负控见 E2E（RUN-E：①②③ jar 无清理腿，
 * 滞留 tmp 跨重启存活）；本 spec 钉的是清理腿自身的边界与自愈路径。
 */
class StaleTmpCleanupSpec extends FunSuite:

  private def uuid: String = java.util.UUID.randomUUID().toString

  /** 把 mtime 拨回陈旧侧（缺省阈的 2 倍）——jdk-io 形（os-lib 版本无 set.mtime）。 */
  private def backdate(p: os.Path): Unit =
    java.nio.file.Files.setLastModifiedTime(
      p.toNIO,
      java.nio.file.attribute.FileTime.fromMillis(
        System.currentTimeMillis() - 2 * AtomicJson.StaleTmpMaxAgeMs
      )
    )

  test("U1 陈旧阈：只删陈旧件，在飞写者的新鲜 tmp 不动") {
    val dir = os.temp.dir()
    val stale = dir / s"config.json.tmp.$uuid"
    os.write.over(stale, "{}")
    backdate(stale)
    val fresh = dir / s"config.json.tmp.$uuid"
    os.write.over(fresh, "{}")
    val removed = AtomicJson.cleanupStaleTmp(dir)
    assertEquals(removed, 1, s"exactly the stale one; dir=${dir}")
    assert(!os.exists(stale), "stale tmp removed")
    assert(os.exists(fresh), "fresh tmp (an in-flight writer's) must never be removed")
  }

  test("U3 命名形态：非 `<anything>.tmp.<uuid>` 一律不动（十六进制严格匹配）") {
    val dir = os.temp.dir()
    val strangers = List(
      "config.json.tmp.notauuid",
      "config.json.tmp.zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz", // 非十六进制
      "config.json.tmp",
      "other.json"
    )
    strangers.foreach { n =>
      val p = dir / n
      os.write.over(p, "{}")
      backdate(p)
    }
    val removed = AtomicJson.cleanupStaleTmp(dir)
    assertEquals(removed, 0, s"nothing matches the product's residue shape")
    strangers.foreach(n => assert(os.exists(dir / n), s"$n must be untouched"))
  }

  test("U4 只删文件：同名目录一律不动") {
    val dir = os.temp.dir()
    val dirLike = dir / s"config.json.tmp.$uuid"
    os.makeDir.all(dirLike)
    os.write.over(dirLike / "inside", "{}")
    backdate(dirLike)
    val removed = AtomicJson.cleanupStaleTmp(dir)
    assertEquals(removed, 0, "a directory matching the shape is not a residue file")
    assert(os.exists(dirLike), "the directory stays")
  }

  // U2（Windows 专属）：缺陷批残留件的真实盘面 = owner-only ACE 无 DELETE +
  // 目录 Modify 形（无 FILE_DELETE_CHILD）——直接 os.remove 被拒，唯一自愈路径
  // 是「restrict 补满位 owner ACE（owner 隐式 WRITE_DAC 恒在）→ 再删」。
  test("U2 旧 ACE 自愈：无 DELETE 的残留件在 Modify 形目录上也能被清理腿清掉") {
    assume(
      CredentialFileAcl.isWindows(CredentialFileAcl.currentOsName),
      "Windows-only: the stranded tmp's pre-fix ACE (no DELETE) + a Modify-like dir (no delete-child) is an NTFS ACL state — POSIX hosts have no such state, skipped by design"
    )
    val nioDir = Files.createTempDirectory("stale-tmp-red")
    val dir = os.Path(nioDir, os.pwd)
    narrowDirLikeModify(nioDir)
    val staleNio = nioDir.resolve(s"config.json.tmp.$uuid")
    Files.write(staleNio, "{}".getBytes("UTF-8"))
    Files
      .getFileAttributeView(staleNio, classOf[AclFileAttributeView])
      .setAcl(java.util.List.of(ownerAceFor(Files.getOwner(staleNio), preFixPerms)))
    val stale = os.Path(staleNio, os.pwd)
    backdate(stale)
    // 红面先证：直接删必被拒（这条路径就是缺陷批滞留 15 枚的机制）
    val direct =
      try
        Files.delete(staleNio); None
      catch case e: java.nio.file.AccessDeniedException => Some(e)
    println(s"[U2] direct delete denial = ${direct.map(_.getClass.getSimpleName)}")
    assert(direct.isDefined, "fixture must reproduce the stranded state (direct delete denied)")
    // 清理腿：restrict 满位 ACE 再删
    val removed = AtomicJson.cleanupStaleTmp(dir)
    assertEquals(removed, 1, s"the stranded tmp must be cleaned via restrict-then-remove; dir=$dir")
    assert(!os.exists(stale), "stranded tmp gone")
    restoreFullAce(staleNio)
    restoreFullAce(nioDir)
    Files.deleteIfExists(staleNio)
    val stream = Files.walk(nioDir)
    try stream.iterator().asScala.toList.reverse.foreach(p => Files.deleteIfExists(p))
    finally stream.close()
  }

  // ── 夹具（与 AclRestrictedMoveSpec 同形的最小集：Modify 形目录 + 修前形 ACE）──

  private def ownerAceFor(owner: UserPrincipal, perms: java.util.EnumSet[AclEntryPermission]): AclEntry =
    AclEntry
      .newBuilder()
      .setType(AclEntryType.ALLOW)
      .setPrincipal(owner)
      .setPermissions(perms)
      .build()

  private def preFixPerms: java.util.EnumSet[AclEntryPermission] =
    val set = CredentialFileAcl.ownerPermissions.clone().asInstanceOf[java.util.EnumSet[AclEntryPermission]]
    set.remove(AclEntryPermission.DELETE)
    set

  private def narrowDirLikeModify(dir: java.nio.file.Path): Unit =
    val view = Files.getFileAttributeView(dir, classOf[AclFileAttributeView])
    val perms = java.util.EnumSet.of(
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
    view.setAcl(java.util.List.of(ownerAceFor(view.getOwner, perms)))

  private def restoreFullAce(p: java.nio.file.Path): Unit =
    try
      val view = Files.getFileAttributeView(p, classOf[AclFileAttributeView])
      if view != null then
        view.setAcl(java.util.List.of(ownerAceFor(view.getOwner, CredentialFileAcl.ownerPermissions)))
    catch case _: Exception => ()

end StaleTmpCleanupSpec
