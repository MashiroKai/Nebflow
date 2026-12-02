package nebflow.gateway

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.neblink.core.DeviceIdentity
import nebflow.shared.PathUtil
import org.http4s.{Method, Request, Uri}

import java.nio.file.Files

/**
 * 回环契约 **v2**（网关自报 `deviceId` / `deviceName`）的判据钉死
 * （2026-11-26 批 ②，作者定稿：「`deviceId` 为必需字段」；官网侧原文：「缺
 * `deviceId` 就只用账号列表」）。
 *
 * 判据：
 *  a. 有本机身份 ⇒ 自报载荷含 **两个**键，`deviceId` 与其盘上值逐字相等；
 *  b. `deviceId` **稳定**：多次读取恒同值（确定性派生 = `UUIDv5(机器码|scope)`，
 *     见 `NeblinkModel.deviceIdScope`），这正是「同一台机器多次上报同值」的机制依据；
 *  c. 无本机身份 ⇒ **空对象**（两个键都不出现）⇒ 环回 `/api/health` 载荷与修前
 *     逐字节相同（旧客户端/旧官网零回归）；LAN 腿照旧不披露；
 *  d. 身份文件坏档 ⇒ 与「无身份」同权（fail-closed，不抛）；
 *  e. 环回探测面（`HealthRoutes.nearPathProbePayload`）只在环回腿上并入自报键。
 */
class LocalDeviceReportSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedData: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedData = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("local-device-report-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedData)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def identityPath: os.Path = os.Path(tmpDir, os.pwd) / "device.json"

  private def seedIdentity(id: String, name: String): Unit =
    os.write.over(
      identityPath,
      s"""{"deviceId":"$id","deviceName":"$name","platform":"macos","deviceSecret":"secret","capabilities":{}}"""
    )

  test("a locally registered machine reports deviceId AND deviceName"):
    seedIdentity("11111111-2222-3333-4444-555555555555", "Mashiro 的 MacBook Pro")
    LocalDeviceReport.json.map { json =>
      assertEquals(
        json.hcursor.get[String](LocalDeviceReport.DeviceIdKey).toOption,
        Some("11111111-2222-3333-4444-555555555555")
      )
      assertEquals(json.hcursor.get[String](LocalDeviceReport.DeviceNameKey).toOption, Some("Mashiro 的 MacBook Pro"))
    }

  test("deviceId is stable across reports (same machine ⇒ same value, every time)"):
    seedIdentity("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "同样的这台机器")
    for
      first <- LocalDeviceReport.json
      second <- LocalDeviceReport.json
      // 同一个值也必须是**盘上原值**：重读 `device.json` 不改写法、不重铸。
      third <- IO(DeviceIdentity.readDeviceIdOnly)
    yield
      val id = first.hcursor.get[String](LocalDeviceReport.DeviceIdKey).toOption
      assertEquals(id, Some("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"))
      assertEquals(second.hcursor.get[String](LocalDeviceReport.DeviceIdKey).toOption, id)
      assertEquals(third, id)

  test(
    "no local identity ⇒ an empty object (v1 payload stays byte-identical; the site falls back to the account list)"
  ):
    LocalDeviceReport.json.map { json =>
      assert(json.asObject.exists(_.isEmpty), s"expected {} but got $json")
      assertEquals(json.hcursor.get[String](LocalDeviceReport.DeviceIdKey).toOption, None)
    }

  test("a corrupt identity file degrades exactly like 'no identity' (fail-closed, never throws)"):
    os.write.over(identityPath, "{not json")
    LocalDeviceReport.json.map { json =>
      assert(json.asObject.exists(_.isEmpty), s"expected {} but got $json")
    }

  test("the loopback probe payload gains both keys on the loopback leg only"):
    seedIdentity("99999999-8888-7777-6666-555555555555", "环回腿本机")
    val base = Json.obj("status" -> "ok".asJson)
    val req = SpecRequests.withRemote(
      Request[IO](Method.GET, Uri.unsafeFromString("/health")),
      Some(SpecRequests.LoopbackV4)
    )
    val lan = SpecRequests.withRemote(
      Request[IO](Method.GET, Uri.unsafeFromString("/health")),
      Some(SpecRequests.Lan)
    )
    for
      loopback <- HealthRoutes.nearPathProbePayload(req, base)
      offLeg <- HealthRoutes.nearPathProbePayload(lan, base)
    yield
      assertEquals(
        loopback.hcursor.get[String](LocalDeviceReport.DeviceIdKey).toOption,
        Some("99999999-8888-7777-6666-555555555555")
      )
      assertEquals(loopback.hcursor.get[String](LocalDeviceReport.DeviceNameKey).toOption, Some("环回腿本机"))
      assertEquals(offLeg, base, "非环回腿一个键都不多披露")

  test("the loopback probe payload is unchanged when this machine has no identity yet"):
    val base = Json.obj("status" -> "ok".asJson)
    val req = SpecRequests.withRemote(
      Request[IO](Method.GET, Uri.unsafeFromString("/health")),
      Some(SpecRequests.LoopbackV4)
    )
    HealthRoutes.nearPathProbePayload(req, base).map(out => assertEquals(out, base))

end LocalDeviceReportSpec
