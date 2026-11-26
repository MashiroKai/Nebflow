package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.core.DeviceIdentity

/**
 * 回环契约 **v2** 的网关自报面（2026-11-26 批 ②，作者定稿「网关自报 `deviceId` /
 * `deviceName`，`deviceId` 为必需字段」）。
 *
 * 唯一实现，两处消费：
 *  - `GET /api/health` 的**环回腿**载荷（本批接线；`deviceId` 修前已在披露，v2 只
 *    追加 `deviceName`）；
 *  - 回环自动登录状态面（`GET /api/neblink/local/auto-login/status`，实现分支
 *    `bug/login-auto-enroll` 的 `LocalAutoLoginRoutes`）：合并时把本对象的
 *    [[json]] 并进它 `loggedIn:true` 的 200 应答即完成 v2（官网侧 `v2-sim.cjs:54`
 *    的冻结形状 = `{loggedIn, accountSub, deviceId, deviceName}`）。
 *
 * 键纪律（与官网侧的降级行为**必须**一致 —— 官网原文：「缺 deviceId 就只用账号
 * 列表」）：
 *  - `deviceId` 是**必需**键：没有本机身份（无 `device.json` / 未登录层 /
 *    坏文件）⇒ **整个对象为空**，两个键都不出现 ⇒ 旧客户端/旧官网读到的是与
 *    修前逐字节相同的载荷（零回归）。
 *  - `deviceName` 只在 `deviceId` 成立且显示名可读时出现（缺失不伪造主机名：
 *    「本机自报」不猜，宁可让官网按缺键降级）。
 *
 * 稳定性（`deviceId` 必需字段的另一半含义）：值来自 `device.json` 的
 * `DeviceIdentity.deviceId`，而它是 `UUIDv5(机器码|scope)` 的**确定性派生**
 * （见 `NeblinkModel` 的 `deviceIdScope` / `isolatedHomeScope`）⇒ 同一台机器
 * 的同一数据根多次上报恒同值；隔离实例（非默认 home）有意派生不同 id。
 * 本对象**只读**（`readDeviceIdOnly` / `readDeviceNameOnly`，零铸造零写盘）。
 */
private[gateway] object LocalDeviceReport:

  /** 自报载荷（`{}` = 本机尚无身份 ⇒ 两个键都不出现）。 */
  def json: IO[Json] = IO.blocking {
    DeviceIdentity.readDeviceIdOnly match
      case None => Json.obj()
      case Some(id) =>
        val base = Json.obj("deviceId" -> id.asJson)
        DeviceIdentity.readDeviceNameOnly.fold(base)(name => base.deepMerge(Json.obj("deviceName" -> name.asJson)))
  }

  /** 键名（跨面引用单源；测试与官网对接文档都读它）。 */
  val DeviceIdKey: String = "deviceId"
  val DeviceNameKey: String = "deviceName"

end LocalDeviceReport
