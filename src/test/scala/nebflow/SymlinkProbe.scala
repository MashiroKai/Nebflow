package nebflow

import java.nio.file.{Files, Path}

/**
 * symlink 脚手架能力探针（Windows 测试批 2026-10-25）。
 *
 * WHY：Windows 上 `Files.createSymbolicLink` 需要 SeCreateSymbolicLinkPrivilege
 * （开发者模式/管理员），无特权时抛 `FileSystemException: …客户端没有所需的特权`
 * （ERROR_1314）。依赖 symlink 脚手架的测试在无特权 Windows 主机上**全部红**——
 * 失败面是主机能力，不是引擎行为。Mac/有特权 Windows 上探针恒真，零行为变化。
 *
 * 用法：symlink 脚手架 helper（或用例体首行）调 [[assumeSymlinks]]——
 * munit 假设失败 ⇒ 该用例记 **Skipped/ignored**（非 failed），与仓内
 * `posixOnly()`（SecretsStoreSpec）同一平台门惯例。
 *
 * C5 窄修（Gate F 共因分批 2026-11-30 批2 §五）：本 object 里的裸 `assume` 解析到
 * **Predef.assume**（AssertionError ⇒ 用例记 FAILED —— Gate F 的 21 条「assumption
 * failed」硬红）。单点修法 = 让本 object 混入 `munit.Assertions`，`assume` 走 munit
 * 假设语义（`org.junit.AssumptionViolatedException` ⇒ munit runner 映射
 * `fireTestAssumptionFailed` ⇒ sbt `Status.Skipped`；munit 1.1.0 jar 字节码实证）。
 * 有 symlink 特权的宿主：`canCreate()` 恒真 ⇒ 零行为变化，用例照跑。
 */
object SymlinkProbe extends munit.Assertions:

  /** 进程级缓存（Test / parallelExecution := false，顺序执行，无竞态）。 */
  private var cached: Option[Boolean] = None

  def canCreate(): Boolean =
    cached.getOrElse:
      val probe: Path = Files.createTempFile("nb-symlink-probe", ".txt")
      val link: Path = probe.resolveSibling("nb-symlink-probe-link")
      val ok =
        try
          Files.deleteIfExists(link)
          Files.createSymbolicLink(link, probe)
          true
        catch case _: Throwable => false
        finally
          Files.deleteIfExists(link)
          Files.deleteIfExists(probe)
      cached = Some(ok)
      ok

  /** 依赖 symlink 脚手架的用例首行调用；无特权 ⇒ ignore 该用例。 */
  def assumeSymlinks(): Unit =
    assume(
      canCreate(),
      "symlink scaffolding needs symlink privilege (enable Windows Developer Mode to run this leg)"
    )
end SymlinkProbe
