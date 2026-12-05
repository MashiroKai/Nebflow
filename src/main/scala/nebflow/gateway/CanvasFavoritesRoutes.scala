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
   * 绝对路径判据（与前端 canvasPath.normalizeWindowsPath 对齐）：
   *  1) POSIX：`/` 开头（排除 `//?/` 扩展前缀，后者走扩展路径校验）；
   *  2) Windows 盘符：`D:\…` / `D:/…`；
   *  3) Windows 扩展长度路径：`\\?\D:\…` / `//?/D:/…` / `\\?\UNC\server\share…` / `//?/UNC/server/share…`；
   *  4) Windows UNC：`\\server\share` / `\\server\share\…`。
   */
  private[gateway] def isAcceptedAbsolutePath(p: String): Boolean =
    val s = p.trim
    (s.startsWith("/") && !s.startsWith("//")) ||
    s.matches("""(?i)[a-z]:[/\\].+""") ||
    s.matches("""(?i)(?:\\\\\?\\|//\?/)(?:[a-z]:[/\\].+|unc[/\\][^/\\]+[/\\][^/\\].*)""") ||
    (!s.startsWith("\\\\?\\") && !s.startsWith("//?/") && s.matches("""\\\\[^/\\]+[/\\][^/\\]+(?:[/\\].*)?"""))

  /** 收藏条目的归一键（账号级同步面 `AccountSyncStore` 复用同一份实现，禁第二套归一）。 */
  private[gateway] def canonicalFavKey(raw: String): String =
    var s = raw.trim
    val extUnc = """(?i)^(?:\\\\\?\\|//\?/)UNC[\\/](.*)$""".r
    val extDrive = """(?i)^(?:\\\\\?\\|//\?/)([a-z]:[\\/].*)$""".r
    s = s match
      case extUnc(rest) => "\\\\" + rest
      case extDrive(rest) => rest
      case _ => s
    if s.matches("""(?i)^[a-z]:[/\\].*""") then s.replace('\\', '/').toLowerCase
    else if s.matches("""^\\\\[^\\/]+[\\/][^\\/]+.*""") then s.replace('\\', '/').toLowerCase
    else s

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

  private def writeStateUnlocked(list: Vector[Json], version: Long): Unit =
    val f = storeFile
    os.makeDir.all(f / os.up)
    // tmp 名每次唯一：即使有锁，唯一名也让任何绕开锁的写腿互不可见（纵深防御）。
    val tmp = f / os.up / s"${f.last}.${java.util.UUID.randomUUID()}.tmp"
    os.write.over(tmp, Json.obj("version" -> version.asJson, "list" -> Json.arr(list*)).spaces2)
    os.move(tmp, f, replaceExisting = true, atomicMove = true)

  private def readStateUnlocked(): (Long, Vector[Json]) =
    val f = storeFile
    if !os.isFile(f) then (0L, Vector.empty)
    else
      val parsed = io.circe.parser.parse(os.read(f)).toOption
      val ver = parsed.flatMap(_.hcursor.downField("version").as[Long].toOption).getOrElse(0L)
      val list = parsed
        .flatMap(_.hcursor.downField("list").focus)
        .flatMap(_.asArray)
        .map(_.toVector)
        .getOrElse(Vector.empty)
      (ver, list)

  private def readState(): (Long, Vector[Json]) =
    storeIoLock.lock()
    try readStateUnlocked()
    finally storeIoLock.unlock()

  private def writeListVersioned(
    list: Vector[Json],
    expectedVersion: Option[Long],
    ifEmpty: Boolean
  ): Either[(Long, Vector[Json]), (Long, Vector[Json])] =
    storeIoLock.lock()
    try
      val (curVer, curList) = readStateUnlocked()
      if expectedVersion.exists(
          _ != curVer
        ) || (ifEmpty && curList.nonEmpty) || (expectedVersion.isEmpty && curList.nonEmpty)
      then Left((curVer, curList))
      else
        val nextVer = curVer + 1L
        writeStateUnlocked(list, nextVer)
        Right((nextVer, list))
    finally storeIoLock.unlock()

  private[gateway] def mutateEntry(op: String, entryJson: Json): Either[String, (Long, Vector[Json])] =
    op match
      case "add" =>
        normalizeEntry(entryJson) match
          case None => Left("invalid entry path")
          case Some(norm) =>
            val path = norm.hcursor.downField("path").as[String].getOrElse("")
            val key = canonicalFavKey(path)
            storeIoLock.lock()
            try
              val (curVer, cur) = readStateUnlocked()
              val prevSavedAt = cur
                .find(e => e.hcursor.downField("path").as[String].exists(p => canonicalFavKey(p) == key))
                .flatMap(_.hcursor.downField("savedAt").as[Long].toOption)
              val merged = prevSavedAt.fold(norm)(ts => norm.deepMerge(Json.obj("savedAt" -> ts.asJson)))
              val rest =
                cur.filterNot(e => e.hcursor.downField("path").as[String].exists(p => canonicalFavKey(p) == key))
              val next = (merged +: rest).take(MaxEntries)
              val nextVer = curVer + 1L
              writeStateUnlocked(next, nextVer)
              Right((nextVer, next))
            finally storeIoLock.unlock()
      case "remove" =>
        val rawPath = entryJson.hcursor.downField("path").as[String].toOption.map(_.trim).getOrElse("")
        if rawPath.isEmpty then Left("missing path")
        else
          val key = canonicalFavKey(rawPath)
          storeIoLock.lock()
          try
            val (curVer, cur) = readStateUnlocked()
            val next = cur.filterNot(e => e.hcursor.downField("path").as[String].exists(p => canonicalFavKey(p) == key))
            val nextVer = curVer + 1L
            writeStateUnlocked(next, nextVer)
            Right((nextVer, next))
          finally storeIoLock.unlock()
      case _ => Left("unsupported op")

  def routes(ctx: RestApiCtx): HttpRoutes[IO] =
    import ctx.*
    def changedFrame(ver: Long) = Json.obj("type" -> "canvasFavoritesChanged".asJson, "version" -> ver.asJson)
    HttpRoutes.of[IO] {
      case req @ GET -> Root / "canvas-favorites" =>
        withAuth(req) {
          IO.blocking(readState()).flatMap { (ver, l) =>
            Ok(Json.obj("version" -> ver.asJson, "list" -> Json.arr(l*)))
          }
        }
      case req @ POST -> Root / "canvas-favorites" / "mutate" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val op = c.downField("op").as[String].getOrElse("")
            val entry = c.downField("entry").focus.getOrElse(body)
            IO.blocking(mutateEntry(op, entry)).flatMap {
              case Left(err) => BadRequest(Json.obj("error" -> err.asJson))
              case Right((ver, next)) =>
                wsHub.broadcast(changedFrame(ver)) *>
                  Ok(Json.obj("ok" -> true.asJson, "version" -> ver.asJson, "list" -> Json.arr(next*)))
            }
          }
        }
      case req @ PUT -> Root / "canvas-favorites" =>
        withAuth(req) {
          req.as[Json].flatMap { body =>
            val c = body.hcursor
            val expectedVer = c.downField("expectedVersion").as[Long].toOption
            val ifEmpty = c.downField("ifEmpty").as[Boolean].getOrElse(false)
            c.downField("list").focus.flatMap(_.asArray) match
              case None => BadRequest(Json.obj("error" -> "list must be an array".asJson))
              case Some(arr) =>
                val cleaned = normalizeList(arr.toVector)
                IO.blocking(writeListVersioned(cleaned, expectedVer, ifEmpty)).flatMap {
                  case Left((curVer, existing)) =>
                    Conflict(
                      Json.obj(
                        "error" -> "favorites version conflict".asJson,
                        "version" -> curVer.asJson,
                        "list" -> Json.arr(existing*)
                      )
                    )
                  case Right((ver, written)) =>
                    wsHub.broadcast(changedFrame(ver)) *>
                      Ok(Json.obj("ok" -> true.asJson, "version" -> ver.asJson, "count" -> written.size.asJson))
                }
          }
        }
    }

end CanvasFavoritesRoutes
