package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.{Version as EngineVersion}
import org.http4s.*
import org.typelevel.ci.CIString

/**
 * 客户端版本握手面（去主机化与设备级控制台设计稿 §6.1「老客户端兼容 + 提示升级」，
 * 作者 2026-12-05 17:36 裁定逐字：「加版本握手，能提示升级」）。
 *
 * 为什么需要它：设计稿要求老客户端**不硬拦、不给 401 裸错**，只给一句可读的
 * 「请升级」；但引擎侧此前**没有任何版本上报面**，外部（官网/门户）只能按 HTTP
 * 状态码猜「这是不是一台老引擎」。本面补的是那条读数腿，不是第二套鉴权。
 *
 * 三条铁律（本文件的存在边界，逐条对应验收）：
 *  1. **缺头即老客户端**：不带 [[HeaderName]] 的请求 ⇒ 本面**什么都不做**（不加键、
 *     不加头、不打日志）⇒ `/api/health` 载荷与响应逐字节同基线。固守仓内既有
 *     「有状态才出现」纪律（同 `update` / `deviceId` / `throttle` 键）。
 *  2. **只加不删**：带头的请求只在载荷里**并一个键** [[Key]]，既有键名/字段语义
 *     一字不改；老客户端不认识该键 ⇒ 读不到 ⇒ 静默（前端据此不提示，绝不报错）。
 *  3. **判定不猜**：客户端版本与服务端最低版本的比较走
 *     [[nebflow.Version.compareVersions]]，任一侧不可解析（`dev` 构建回退串、
 *     未来换形态）⇒ 不提示。假阳（把正常客户端报成老版本）比漏报更糟。
 *
 * 最低可接受版本从哪来：**就是本引擎包版本**（`VERSION` / assembly 生成物）——
 * 「你应当跑的是这台引擎自己带的那份前端」。不引入第二个版本常量：WEB 面的读数
 * 由 [[StaticRoutes]] 在 index 注入点取同一个 `Version.string`（前端零手写版本串）。
 */
object ClientVersionHandshake:

  /** 客户端自报版本请求头（缺头 = 老客户端腿）。 */
  val HeaderName: String = "X-Nf-Client-Version"

  /** 服务端在 `/api/health` 载荷里并出的读数组（仅带头的请求可见）。 */
  val Key: String = "clientCompat"

  /** 服务端声明的最低可接受客户端版本 = 本引擎包版本（唯一真源，见文件头）。 */
  def minClientVersion: String = EngineVersion.string

  private val log = nebflow.shared.NebflowLogger.forName("nebflow.gateway.ClientVersionHandshake")

  /** 请求头读数（缺头 / 空白 / 超长 ⇒ None = 老客户端腿，按基线逐字应答）。 */
  def reported(req: Request[IO]): Option[String] =
    req.headers.headers
      .find(_.name == CIString(HeaderName))
      .map(_.value.trim)
      .filter(v => v.nonEmpty && v.length <= 64)

  /**
   * 「客户端落后于最低可接受版本」判定单点（比较器 + 不可解析 ⇒ false）。
   * `upgrade = true` **只**在「客户端版本可解析 ∧ 低于最低版本」时成立；
   * 相等/更高/任一侧不可解析 ⇒ false（前端此时静默）。
   */
  def isOutdated(reported: String): Boolean =
    EngineVersion.compareVersions(reported, minClientVersion).exists(_ < 0)

  /**
   * 相容读数（纯函数）：`{min, latest, reported, upgrade}`。`latest` 与 `min` 同值
   * ——本引擎伺服的前端就是应有版本（客户端升级后的目标），不另立第二个来源。
   */
  def compatJson(reported: String): Json =
    Json.obj(
      "min" -> minClientVersion.asJson,
      "latest" -> minClientVersion.asJson,
      "reported" -> reported.asJson,
      "upgrade" -> isOutdated(reported).asJson
    )

  /**
   * 一行记录（验收①「服务端记录到版本」的落点）。INFO 级：这条读数不是异常
   * （老客户端是正常形态，设计稿 §6.1 明写不硬拦），记 WARN 会让真告警淹掉。
   * 请求头是不可信输入 ⇒ [[reported]] 已裁剪（非空、≤64 字符）后才记。
   */
  def record(reported: String, req: Request[IO]): IO[Unit] =
    val verdict = if isOutdated(reported) then "upgrade" else "ok"
    log.info(
      s"client version handshake: reported=$reported min=$minClientVersion verdict=$verdict " +
        s"path=${req.uri.path.renderString}"
    )

  /**
   * 带头请求的完整腿：记录 + 返回待并键。**缺头 ⇒ 空对象且零日志**（铁律 1：
   * 老客户端腿的载荷/日志与基线逐字一致）。
   */
  def readout(req: Request[IO]): IO[Json] =
    reported(req) match
      case None => IO.pure(Json.obj())
      case Some(v) => record(v, req).as(Json.obj(Key -> compatJson(v)))
end ClientVersionHandshake
