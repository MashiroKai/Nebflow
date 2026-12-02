package nebflow.gateway.static

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import nebflow.gateway.*

/**
 * 文档收藏引擎侧归一化纯函数钉（项 5 · 2026-11-23）：
 *  - 非绝对路径 / 空路径 / 非对象条目丢弃；
 *  - 同 path 去重（保首见）；
 *  - 缺失 title 回落 basename；savedAt 缺省 0；
 *  - 整表截上限 MaxEntries（200，与前端 FAVORITES_MAX 同口径）。
 */
class CanvasFavoritesRoutesSpec extends FunSuite:

  private def entry(path: String, title: Option[String] = None): Json =
    Json.obj("path" -> path.asJson).deepMerge(title.fold(Json.obj())(t => Json.obj("title" -> t.asJson)))

  test("非法条目丢弃：相对路径 / 空串 / 非对象") {
    val out = CanvasFavoritesRoutes.normalizeList(
      Vector(entry("relative/a.md"), entry("   "), Json.fromString("oops"), entry("/abs/ok.md"))
    )
    assertEquals(out.size, 1)
    assertEquals(out.head.hcursor.downField("path").as[String].toOption, Some("/abs/ok.md"))
  }

  test("同 path 去重，保首见") {
    val out =
      CanvasFavoritesRoutes.normalizeList(Vector(entry("/x/a.md", Some("first")), entry("/x/a.md", Some("second"))))
    assertEquals(out.size, 1)
    assertEquals(out.head.hcursor.downField("title").as[String].toOption, Some("first"))
  }

  test("缺 title 回落 basename；savedAt 缺省 0") {
    val out = CanvasFavoritesRoutes.normalizeList(Vector(entry("/x/dir/notes.md")))
    assertEquals(out.head.hcursor.downField("title").as[String].toOption, Some("notes.md"))
    assertEquals(out.head.hcursor.downField("savedAt").as[Long].toOption, Some(0L))
  }

  test("整表截上限 MaxEntries") {
    val raw = Vector.tabulate(CanvasFavoritesRoutes.MaxEntries + 25)(i => entry(s"/f/$i.md"))
    assertEquals(CanvasFavoritesRoutes.normalizeList(raw).size, CanvasFavoritesRoutes.MaxEntries)
  }

  // ── pop-favorite-star 批（2026-12-01）：Windows 盘符绝对路径必须接受 ────────
  // 背景：Pop 交付行的收藏（消息 footer 星标钮）写入引擎真源时，Windows 引擎上的
  // 文件路径是盘符形态（`D:/…` / `D:\…`）。原校验 `path.startsWith("/")` 把它们
  // 静默丢弃 ⇒ Windows 端收藏不持久（PUT 归一化丢、GET 同步覆盖本地镜像）。
  test("Windows 盘符绝对路径接受：正斜杠与反斜杠两形") {
    val out =
      CanvasFavoritesRoutes.normalizeList(Vector(entry("D:/popdemo/交付/报告.md"), entry("D:\\popdemo\\影\\clip.mp4")))
    assertEquals(out.size, 2)
    val paths: Set[Option[String]] =
      out.map(_.hcursor.downField("path").as[String].toOption).toSet
    assertEquals(
      paths,
      Set[Option[String]](Some("D:/popdemo/交付/报告.md"), Some("D:\\popdemo\\影\\clip.mp4"))
    )
  }

  test("Windows 路径缺 title 回落 basename（反斜杠也认）") {
    val out = CanvasFavoritesRoutes.normalizeList(Vector(entry("D:\\popdemo\\影\\clip.mp4")))
    assertEquals(out.head.hcursor.downField("title").as[String].toOption, Some("clip.mp4"))
  }

  test("仍拒绝：纯盘符 / 盘符无分隔 / 相对路径 / 非法扩展前缀") {
    val out = CanvasFavoritesRoutes.normalizeList(
      Vector(
        entry("C:"),
        entry("D:no-slash.md"),
        entry("relative/a.md"),
        entry("\\\\?\\invalid"),
        entry("//?/invalid"),
        entry("\\\\onlyhost")
      )
    )
    assertEquals(out.size, 0)
  }

  test("四类绝对路径全放行：POSIX / 盘符 / 扩展长度路径 / UNC") {
    val inputs = Vector(
      entry("/abs/posix/a.md"),
      entry("D:\\win\\drive\\b.md"),
      entry("\\\\?\\D:\\ext\\drive\\c.md"),
      entry("//?/D:/ext/slash/d.md"),
      entry("\\\\server\\share\\unc\\e.md"),
      entry("\\\\?\\UNC\\server\\share\\ext-unc\\f.md"),
      entry("//?/UNC/server/share/ext-unc-slash/g.md")
    )
    val out = CanvasFavoritesRoutes.normalizeList(inputs)
    assertEquals(out.size, 7)
  }
