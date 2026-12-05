package nebflow.gateway.static

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.gateway.*

import java.nio.charset.StandardCharsets

/**
 * 客户端版本握手批（作者令 2026-12-05 17:36「加版本握手，能提示升级」）——服务端
 * half 的注入面钉死。
 *
 * 钉两件事：
 *  ① **注入形态**（`window.__NF_CLIENT_VERSION__` 与 `__WEB_FINGERPRINT__` /
 *    `__BRAND__` 同族，前端消费面按这个全局名读）：形态一改，前端静默失明
 *    （读不到版本 = 永不发握手头 = 本批能力整体失效而不报错），所以逐字钉；
 *  ② **版本号单一真源**：注入值必须恒等于 `Version.string`（= `VERSION` / assembly
 *    生成物），不是 web/ 里手写的第二份版本串。前端侧零版本字面量由
 *    `scripts/tests/client-version-gate.test.mjs` 的「no hand-written version」用例
 *    对照守卫（两侧同一纪律，各钉各的半边）。
 */
class ClientVersionInjectSpec extends FunSuite:

  private val served =
    val resp = StaticRoutes.indexWithBrand("web/index.html").unsafeRunSync()
    new String(resp.body.compile.toList.unsafeRunSync().toArray, StandardCharsets.UTF_8)

  test("clientVersionScriptTag: 形态钉死，值 = Version.string（唯一真源）"):
    assertEquals(
      StaticRoutes.clientVersionScriptTag,
      s"""<script>window.__NF_CLIENT_VERSION__="${nebflow.Version.string}";</script>""",
      "注入形态与前端读取点（js/clientHandshake.js）配对，改形即静默失明"
    )

  test("served index carries the client version exactly once (the client's only version source)"):
    val tag = StaticRoutes.clientVersionScriptTag
    assertEquals(served.sliding(tag.length).count(_ == tag), 1, "注入恰好一次（重复注入 = 第二份真源）")
    assert(served.contains(s""""${nebflow.Version.string}""""), "注入值就是本引擎包版本")

  test("注入发生在 head 内、可执行脚本形态（不是注释/属性）"):
    val at = served.indexOf(StaticRoutes.clientVersionScriptTag)
    assert(at >= 0, "served body 必须带该注入件")
    assert(at < served.indexOf("</head>"), "注入点 = head 关闭前（boot 前可用）")
    assert(!served.substring(0, at).stripTrailing.endsWith("<!--"), "不得落进 HTML 注释里")
end ClientVersionInjectSpec
