package nebflow.core.browser

import io.circe.Json

/**
 * BU 按需围观入口批 · 支1（2026-12-02）：接管连接的画面源抽象——单泵多订核
 * （[[BrowserWatchHub]]）的订户句柄面。`TakeoverSettler.Active._3` 的类型从
 * 具体 `BrowserScreencast` 改为本接口后，接管与围观可共用同一会话泵（一条
 * `Page.screencast` 订阅 + 单点 Ack，避免双泵双 Ack）。
 *
 * 语义契约（与原 `BrowserScreencast` 直连用法逐字同型）：
 *   - `input(event)`：受控输入直发页面（`BrowserTakeoverInput` 校验在泵内）。
 *     只有接管路径触达——围观连接的服务端分支根本不转发 input。
 *   - `take()`：取走本订户的最新帧（`{"data":…,"metadata":…}` JSON 字符串），
 *     取走即清；订户之间互不消费。
 *   - `close()`：退订本订户；尾订停泵（`Page.stopScreencast`）。
 */
private[nebflow] trait BrowserFrameSource:
  def input(event: Json): Unit
  def take(): Option[String]
  def close(): Unit

/**
 * 页面接线（hub 与 `CdpConnection` 的解耦缝）：单泵所需的两个页面动作。
 * 生产侧由 `/ws/browser-takeover`、`/ws/browser-watch` 路由从真实页面构造；
 * 测试侧以收集函数伪造（`CdpConnection` 构造私有，不可直建）。
 *
 * `subscribeFrame`：订阅 `Page.screencastFrame`（回调 = 泵的 frame 入口），
 * 返回退订函数。`send`：CDP 命令直发（startScreencast / screencastFrameAck /
 * stopScreencast）。
 */
private[nebflow] final case class PumpWire(
  send: (String, Json) => Unit,
  subscribeFrame: (Json => Unit) => () => Unit
)
