package nebflow.gateway

import org.http4s.Header
import org.typelevel.ci.CIString

/**
 * /ws 升级被拒时的脱敏头摘要（假死座位批 2026-12-03 ⑤）：
 *
 * 缺陷（作者令⑤「记录被拒的 /ws 升级的脱敏头，下次能直接定位」）：修前拒绝行只有
 * 来源 IP（`WebSocket auth failed from 127.0.0.1`）——2026-12-03 08:43:42 生产
 * 现场无法定位是哪条腿（portal 隧道腿 / CLI Bearer 腿 / 过期 cookie 的浏览器腿）
 * 携了什么凭据形态。本对象是拒绝路径唯一的新留痕面：
 *
 *   · 白名单头**记值**（不含凭据语义）：user-agent / origin / referer /
 *     x-forwarded-for / sec-websocket-* / accept-language / host —— 定位
 *     「哪条腿、什么客户端、经哪条转发链」所需的最小集；
 *   · 其余头**只记在场 + 值长度**（`Cookie<present:312>` /
 *     `Authorization<present:41>` 等）——凭据值永不落日志（secrets 铁律）；
 *     连 token/query 也一样：本面只收 headers，不触 URL；
 *   · 头清单封顶 12 个（防畸形握手灌日志），每值截断 200 字符。
 *
 * 纯函数、零副作用；spec（WsHandshakeDiagnosticsSpec）钉「凭据头不漏值」红线。
 */
private[gateway] object WsHandshakeDiagnostics:

  /** 记值白名单（小写比较）；语义 = 定位「哪条腿/什么客户端」所需的最小集。 */
  private val ValueWhitelist: Set[String] = Set(
    "user-agent",
    "origin",
    "referer",
    "x-forwarded-for",
    "x-forwarded-proto",
    "x-real-ip",
    "sec-websocket-version",
    "sec-websocket-protocol",
    "accept-language",
    "host"
  )

  private val MaxHeaders = 12
  private val MaxValueChars = 200

  /** 单条头渲染：白名单 ⇒ `name=value`（截断）；其余 ⇒ `name<present:len>`。 */
  private def render(h: Header.Raw): String =
    val name = h.name.toString.toLowerCase
    if ValueWhitelist.contains(name) then
      val v = h.value.take(MaxValueChars)
      s"$name=$v"
    else s"$name<present:${h.value.length}>"

  /** 摘要单点：`k1=v1; k2<present:n>; …`（输入无凭据值 ⇒ 输出无凭据值）。 */
  def sanitizedHeaders(headers: org.http4s.Headers): String =
    if headers.headers.isEmpty then "<none>"
    else
      headers.headers.take(MaxHeaders).map(render).mkString("; ")

  /** 测试缝：白名单判定单点（spec 钉「Cookie/Authorization 永不记值」）。 */
  private[gateway] def valueLoggedFor(name: String): Boolean =
    ValueWhitelist.contains(name.toLowerCase)

end WsHandshakeDiagnostics
