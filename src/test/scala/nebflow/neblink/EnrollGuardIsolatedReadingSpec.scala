package nebflow.neblink

import munit.FunSuite
import nebflow.shared.{Branding, PathUtil}
import nebflow.neblink.identity.EnrollGuard

import java.nio.file.Files

/**
 * 缺陷 1（作者 2026-12-11 令）机械钉：`/api/neblink/status.enrollIsolated` 的取值面
 * （[[EnrollGuard.isolatedDataRoot]]）只判**数据根隔离**，**不随入网放行开关翻转**。
 *
 * 现场（本机实测，feat/base 915050156）：`--home <isolated>` 实例
 *   · `NEBFLOW_ALLOW_PROD_ENROLL` 未设 ⇒ `{"loggedIn":false,"enrollIsolated":true}`（不弹官网，正确）
 *   · `NEBFLOW_ALLOW_PROD_ENROLL=1`  ⇒ `{"loggedIn":false,"enrollIsolated":false}`（**弹 mystand.space，
 *     取证/隔离演示/CI 截图全被带走**）
 * 根因 = 该读数原由入网闸派生（`prodFallbackRefusal` / `enrollRefusal` 含放行开关语义），
 * 把「可不可以往生产网注册设备」错当「要不要把浏览器弹到产线官网」。
 *
 * 判据（本 spec）：
 *   D1 默认数据根 ⇒ `false`（主实例「未登录 ⇒ 跳官网」逐字不变）
 *   D2 隔离数据根（`--home` / `<PREFIX>_HOME` 同一条 `PathUtil` 链）⇒ `true`
 *   D3 隔离数据根 + 放行开关 ⇒ **仍是 `true`**（导航闸不翻转 —— 本缺陷的回归钉）
 *   D4 D3 同时证明两闸已分家：入网闸此时已放行（`prodFallbackRefusal == None`），
 *      导航读数不受其影响
 *
 * 台账：#缺陷1（2026-12-11 作者 4 项缺陷令第 1 条）。
 */
class EnrollGuardIsolatedReadingSpec extends FunSuite:

  /** 换根 + 无条件还原（既有 spec 同一夹具形态：`setDataRoot` 同时钉机器层与有效根）。 */
  private def withRoot[A](root: os.Path)(f: => A): A =
    val saved = PathUtil.dataRoot
    PathUtil.setDataRoot(root)
    try f
    finally PathUtil.setDataRoot(saved)

  /** 放行开关的**测试缝**（读环境会随本机 User 级 env 漂移，判据必须确定）。 */
  private def withExplicitAllow[A](v: Boolean)(f: => A): A =
    val saved = EnrollGuard.explicitAllowOverrideForTests
    EnrollGuard.explicitAllowOverrideForTests = Some(v)
    try f
    finally EnrollGuard.explicitAllowOverrideForTests = saved

  private def isolatedRoot(): os.Path =
    os.Path(Files.createTempDirectory("nb-enroll-isolated-reading"), os.pwd)

  test("D1 默认数据根 ⇒ enrollIsolated 读数 false（主实例零行为变化）") {
    withExplicitAllow(false) {
      withRoot(os.home / Branding.homeDirName) {
        assertEquals(EnrollGuard.isolatedDataRoot, false, "默认机器根不是隔离根")
        assertEquals(EnrollGuard.prodFallbackRefusal, None, "默认根照样拿生产默认目标")
      }
    }
  }

  test("D2 隔离数据根（--home 同链）⇒ enrollIsolated 读数 true") {
    withExplicitAllow(false) {
      withRoot(isolatedRoot()) {
        assertEquals(EnrollGuard.isolatedDataRoot, true, "重定向机器根 = 隔离根")
        assert(EnrollGuard.prodFallbackRefusal.nonEmpty, "隔离根不得继承生产默认目标（案 b①原样）")
      }
    }
  }

  test("D3 隔离数据根 + 放行开关 ⇒ 读数仍 true（导航闸不随入网放行翻转）") {
    withExplicitAllow(true) {
      withRoot(isolatedRoot()) {
        assertEquals(
          EnrollGuard.isolatedDataRoot,
          true,
          "置 NEBFLOW_ALLOW_PROD_ENROLL=1 不得把隔离实例判成「可弹官网」（缺陷 1 回归钉）"
        )
      }
    }
  }

  test("D4 同一处境下入网闸已放行 ⇒ 两闸分家（D3 成立不是因为入网闸被拦）") {
    withExplicitAllow(true) {
      withRoot(isolatedRoot()) {
        assertEquals(EnrollGuard.prodFallbackRefusal, None, "放行开关 ⇒ 入网闸放行")
        assertEquals(EnrollGuard.isolatedDataRoot, true, "导航闸仍报隔离 ⇒ 二者互不派生")
      }
    }
  }

end EnrollGuardIsolatedReadingSpec
