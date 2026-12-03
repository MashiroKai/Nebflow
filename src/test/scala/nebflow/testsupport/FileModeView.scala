package nebflow.testsupport

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions

import nebflow.core.CredentialFileAcl

/**
 * 平台忠实的文件权限读数（debt-scala-final 批 2026-12-03）。
 *
 * Windows 无 POSIX 视图：`Files.getPosixFilePermissions` 抛
 * `UnsupportedOperationException`（消息为 null）——这是基线 POSIX readback 簇
 * （AskUserSecretSinkSpec / ConfigCredentialStoreSpec / DaemonPanelStoreSpec /
 * SecretsRoutesSpec / ProviderCredentialHttpSpec / ScheduledTaskRearmSpec）的共同
 * 根因。生产写侧在 Windows 走 [[CredentialFileAcl.restrict]] 的 owner-only DACL 梯，
 * 故 Windows 的「0600」验收 = DACL 只含覆盖期望位集的 owner ALLOW ACE 且真开证明
 * 通过（[[CredentialFileAcl.windowsTight]]，fail-closed：证不出给显式非紧串）。
 * POSIX 宿主 = 原权限串读回，断言语义逐字不变。
 */
object FileModeView:

  /** 文件 mode 读数：POSIX 权限串 / Windows DACL 判定（紧 = "rw-------"）。 */
  def modeOf(p: Path): String =
    try PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
    catch case _: UnsupportedOperationException =>
      if CredentialFileAcl.windowsTight(p) then "rw-------" else "<windows-dacl-not-tight>"

  /**
   * 目录 mode 读数：POSIX 权限串 / Windows 无目录收权面
   * （[[CredentialFileAcl.restrictDirectory]] 在 Windows 是显式 no-op）⇒
   * `"<windows-dir-view-unavailable>"`（调用方按平台前提分支，不做假装读数）。
   */
  def dirModeOf(p: Path): String =
    try PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
    catch case _: UnsupportedOperationException => "<windows-dir-view-unavailable>"

  /**
   * 注入「不可读」形态（unreadable 夹具单源）：
   *   - POSIX：mode `---------`（读数据被拒，语义同向）；
   *   - Windows：无 chmod 面 ⇒ 换 DACL 为「owner ALLOW、缺 READ_DATA 但带 DELETE」——
   *     读被拒（unreadable ✓）而删除仍可行（夹具后段的清理腿不炸）。证不出注入 ⇒
   *     显式抛异常，绝不静默。
   */
  def makeUnreadable(p: Path): Unit =
    try Files.setPosixFilePermissions(p, java.util.Set.of())
    catch
      case _: UnsupportedOperationException =>
        val view = Files.getFileAttributeView(p, classOf[java.nio.file.attribute.AclFileAttributeView])
        if view == null then
          throw new UnsupportedOperationException(s"no ACL view to inject unreadable: $p")
        val withoutRead = java.util.EnumSet.copyOf(CredentialFileAcl.ownerPermissions)
        withoutRead.remove(java.nio.file.attribute.AclEntryPermission.READ_DATA)
        val owner = view.getOwner
        view.setAcl(
          java.util.List
            .of(
              java.nio.file.attribute.AclEntry
                .newBuilder()
                .setType(java.nio.file.attribute.AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(withoutRead)
                .build()
            )
        )
end FileModeView

