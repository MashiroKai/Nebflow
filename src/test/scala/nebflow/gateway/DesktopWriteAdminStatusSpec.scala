package nebflow.gateway

import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.desktop.DesktopWriteGate

/*
 * cu-stage2（2026-12-02）· 写类管理面状态载荷（急停钮/解锁/会话计数面板的数据契约）。
 *
 * 只测 statusJson 纯函数（路由臂是薄接线：withAuth + JSON 解码 + 委托 KillSwitch/
 * DesktopWriteBreaker——状态转移判定已在 DesktopWriteGateSpec 钉死）。
 * 钉死：
 *  1. 键集契约：enabled/killAll/stoppedSessions/sessions 四键恒在（新增键只能走新端点）。
 *  2. sessions 行：session/approved/limit/consecFail/consecFailLimit/pausedForSec/stopped。
 *  3. 急停态读数：killAll/stopped 随 KillSwitch 状态翻转；测试零跨测残留（beforeEach 复位）。
 */
class DesktopWriteAdminStatusSpec extends FunSuite:

  override def beforeEach(context: munit.BeforeEach): Unit =
    DesktopWriteGate.DesktopWriteBreaker.reset()
    DesktopWriteGate.DesktopWriteBreaker.clockMillis = () => System.currentTimeMillis()
    DesktopWriteGate.KillSwitch.reset()
    DesktopWriteGate.AllowAll.reset()

  test("statusJson：空态——四键恒在，sessions 空，killAll=false，allowAll=false") {
    val j = DesktopWriteAdminRoutes.statusJson(enabled = false)
    assert(j.hcursor.downField("enabled").as[Boolean].toOption.contains(false))
    assert(j.hcursor.downField("killAll").as[Boolean].toOption.contains(false))
    assert(j.hcursor.downField("allowAll").as[Boolean].toOption.contains(false))
    assert(j.hcursor.downField("allowedSessions").as[List[String]].toOption.contains(Nil))
    assert(j.hcursor.downField("stoppedSessions").as[List[String]].toOption.contains(Nil))
    assert(j.hcursor.downField("sessions").as[List[io.circe.Json]].toOption.contains(Nil))
  }

  test("statusJson：会话行字段齐备（approved/limit/consecFail/pausedForSec/stopped/allowAll）＋急停/放行态读数") {
    DesktopWriteGate.DesktopWriteBreaker.recordApproved("s-1")
    DesktopWriteGate.DesktopWriteBreaker.recordApproved("s-1")
    DesktopWriteGate.DesktopWriteBreaker.recordExecuted("s-1", ok = false)
    DesktopWriteGate.KillSwitch.stopSession("s-1")
    DesktopWriteGate.KillSwitch.stopAll()
    DesktopWriteGate.AllowAll.enableSession("s-1")
    DesktopWriteGate.AllowAll.enableAll()
    val j = DesktopWriteAdminRoutes.statusJson(enabled = true)
    assert(j.hcursor.downField("enabled").as[Boolean].toOption.contains(true))
    assert(j.hcursor.downField("killAll").as[Boolean].toOption.contains(true))
    assert(j.hcursor.downField("allowAll").as[Boolean].toOption.contains(true))
    assertEquals(j.hcursor.downField("stoppedSessions").as[List[String]].toOption, Some(List("s-1")))
    assertEquals(j.hcursor.downField("allowedSessions").as[List[String]].toOption, Some(List("s-1")))
    val rows = j.hcursor.downField("sessions").as[List[io.circe.Json]].toOption.getOrElse(Nil)
    assertEquals(rows.length, 1)
    val row = rows.head
    assertEquals(row.hcursor.downField("session").as[String].toOption, Some("s-1"))
    assertEquals(row.hcursor.downField("approved").as[Int].toOption, Some(2))
    assertEquals(row.hcursor.downField("limit").as[Int].toOption, Some(DesktopWriteGate.SessionLimit))
    assertEquals(row.hcursor.downField("consecFail").as[Int].toOption, Some(1))
    assertEquals(
      row.hcursor.downField("consecFailLimit").as[Int].toOption,
      Some(DesktopWriteGate.ConsecutiveFailureLimit)
    )
    assertEquals(row.hcursor.downField("pausedForSec").as[Long].toOption, Some(0L))
    assertEquals(row.hcursor.downField("stopped").as[Boolean].toOption, Some(true))
    assertEquals(row.hcursor.downField("allowAll").as[Boolean].toOption, Some(true))
  }

end DesktopWriteAdminStatusSpec
