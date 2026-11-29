package nebflow.core

import ch.qos.logback.classic.Level
import munit.FunSuite

/**
 * 断连最小诊断（#3343，2026-11-29）：`WsTimeoutFilter` 的良性中断分类器此前只认英文
 * 子串，Windows 中文环境的 `WSAECONNABORTED 10053`（「你的主机中的软件中止了一个已建立
 * 的连接。」）与信号灯超时（「信号灯超时时间已到」）逃过过滤，于是 32 条无害中断全打了
 * 整段堆栈——把真正的链路问题埋在噪声里。本 spec 是**先红后绿**的红面：断言中文良性
 * 中断被 DENY（抑制堆栈、只留连接审计行）。绿面 = 分类器补中文/等价英文子串。
 */
class WsTimeoutFilterBenignSpec extends FunSuite:

  private val Terminated = "WebSocket connection terminated with exception"

  private def decide(message: String): String =
    new WsTimeoutFilter()
      .decide(null, null, Level.INFO, Terminated, Array.empty[Object], new java.io.IOException(message))
      .toString

  test("Windows WSAECONNABORTED localized abort is classified benign (stack trace suppressed)") {
    assertEquals(decide("你的主机中的软件中止了一个已建立的连接。"), "DENY")
  }

  test("semaphore-timeout localized message is classified benign") {
    assertEquals(decide("信号灯超时时间已到"), "DENY")
  }

  test("English WSAECONNABORTED phrasing is classified benign") {
    assertEquals(decide("An established connection was aborted by the software in your host machine"), "DENY")
  }

end WsTimeoutFilterBenignSpec
