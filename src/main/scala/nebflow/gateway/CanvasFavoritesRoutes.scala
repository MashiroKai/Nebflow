/* 文档收藏引擎侧存储（2026-11-23 项 5：收藏不显示根因 = 存储按 origin 隔离的 localStorage，
 * 桌面 localhost 与手机 mystand.space 各一份，跨端必空）。 */
package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.PathUtil
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.io.*

/**
 * `/api/canvas-favorites` — Canvas 文档收藏的引擎侧单源存储。
 *
 * - `GET`：`{ "list": [ {path,title,savedAt}, … ] }`；文件缺席 = 空列表（不是错误）。
 * - `PUT` body `{ "list": [...] }`：整表替换。服务端校验 `list` 为数组、条目为对象、`path` 为
 *   非空绝对路径（与前端 normalizeList 同口径）、去重、上限 [[MaxEntries]]；非法条目丢弃、
 *   不因单条脏数据拒整表。写盘 = 临时文件 + 原子 move，不留半截文件。
 *
 * 文件：`<dataRoot>/canvas-favorites.json`（数据根 = 有效根，与其它用户态文件同约定）。
 * 两端（桌面 / 手机）同走本路由 ⇒ 同一份收藏，不再依赖 origin。
 */
private[gateway] object CanvasFavoritesRoutes:

  val MaxEntries: Int = 200

  private def storeFile: os.Path = PathUtil.dataRoot / "canvas-favorites.json"

  /**
   * 绝对路径判据（纯，pop-favorite-star 批 2026-12-01 放宽）：POSIX `/` 前缀
   *  **或** Windows 盘符形 `[A-Za-z]:[/\\]…`。背景：Pop 交付行 footer 星标收藏
   *  （作者令 2026-12-01 20:01「pop 的文件 以及图片视频 都可以直接收藏」）把
   *  Windows 引擎上的文件以盘符路径写入引擎真源；原 `startsWith("/")` 把它们
   *  静默丢弃 ⇒ Windows 端收藏不持久（PUT 归一化丢、GET 同步覆盖本地镜像）。
   *  与前端归一口径同宽（canvasPath.normalizeWindowsPath 认盘符形）。
   */
  private[gateway] def isAcceptedAbsolutePath(p: String): Boolean =
    p.startsWith("/") || p.matches("""(?i)[a-z]:[/\\].+""")

  /** 单条校验（纯）：返回归一化条目或 None（丢弃）。 */
  def normalizeEntry(item: Json): Option[Json] =
    val c = item.hcursor
    c.downField("path").as[String].toOption.map(_.trim).filter(p => p.nonEmpty && isAcceptedAbsolutePath(p)).map {
      path =>
        val title = c
          .downField("title")
          .as[String]
          .toOption
          .map(_.trim)
          .filter(_.nonEmpty)
          .getOrElse(path.split("[\\\\/]").lastOption.filter(_.nonEmpty).getOrElse(path))
        val savedAt = c.downField("savedAt").as[Long].toOption.getOrElse(0L)
        Json.obj("path" -> path.asJson, "title" -> title.asJson, "savedAt" -> savedAt.asJson)
    }

  /** 整表归一化（纯）：去重（按 path，保首见）、丢非法、截上限。 */
  def normalizeList(raw: Vector[Json]): Vector[Json] =
    val seen = scala.collection.mutable.Set.empty[String]
    raw
      .flatMap(normalizeEntry)
      .filter { e =>
        val p = e.hcursor.downField("path").as[String].getOrElse("")
        if seen.contains(p) then false
        else
          seen += p; true
      }
      .take(MaxEntries)

  // 收藏档 IO 单飞锁：客户端连点星标会并发发 PUT，两条写腿的 atomic move 在 Windows 上
  // 撞同一目标文件（replace 中的句柄冲突）⇒ 偶发 500（realhost E2E 2026-12-01 实测，
  // 叠卡 +3 连发必撞）；GET 读腿与 move 并发也会顶住 rename。锁内串行后冲突消失；语义
  // 不变（整表替换、最后写者赢，读恒见完整旧档或完整新档）。KB 级小档，锁无竞争之忧。
  private val storeIoLock = new java.util.concurrent.locks.ReentrantLock()

  private def readList(): Vector[Json] =
    storeIoLock.lock()
    try
      val f = storeFile
      if !os.isFile(f) then Vector.empty
      else
        io.circe.parser
          .parse(os.read(f))
          .toOption
          .flatMap(_.hcursor.downField("list").focus)
          .flatMap(_.asArray)
          .map(_.toVector)
          .getOrElse(Vector.empty)
    finally storeIoLock.unlock()

  private def writeList(list: Vector[Json]): Unit =
    storeIoLock.lock()
    try
      val f = storeFile
      os.makeDir.all(f / os.up)
      // tmp 名每次唯一：即使有锁，唯一名也让任何绕开锁的写腿互不可见（纵深防御）。
      val tmp = f / os.up / s"${f.last}.${java.util.UUID.randomUUID()}.tmp"
      os.write.over(tmp, Json.obj("list" -> Json.arr(list*)).spaces2)
      os.move(tmp, f, replaceExisting = true, atomicMove = true)
    finally storeIoLock.unlock()

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "canvas-favorites" =>
        withAuth(req) {
          IO.blocking(readList()).flatMap(l => Ok(Json.obj("list" -> Json.arr(l*))))
        }
      case req @ PUT -> Root / "canvas-favorites" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            body.hcursor.downField("list").focus.flatMap(_.asArray) match
              case None => BadRequest(Json.obj("error" -> "list must be an array".asJson))
              case Some(arr) =>
                val cleaned = normalizeList(arr.toVector)
                IO.blocking(writeList(cleaned)) *>
                  Ok(Json.obj("ok" -> true.asJson, "count" -> cleaned.size.asJson))
          }
        }
    }

end CanvasFavoritesRoutes
