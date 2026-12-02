package nebflow.net

import scala.util.Try

/**
 * 本机回环探测面——出站闸（`scripts/check-outbound-net.mjs`）的落位点：
 * 建连客户端的语法命中只许出现在 `nebflow/net/` 层内。这里承载对**本机
 * sidecar 进程**的存活/健康探测（`127.0.0.1` 回环，不出网、不走路由选择、
 * 不涉及代理腿），实现自 `nebflow/social/WeixinSidecarSupervisor.scala`
 * 原样迁入（net-layer-followups 支，2026-12-02；闸外两红 :527 裸 Socket 与
 * :535 HttpClient 的处置——迁移优先于豁免，作者裁定 2026-12-01 23:18）。
 *
 * 阶段 1 的 `selfCheck` 面成形后由此吸收（设计稿 §2.2/§三·阶段 1）；在那
 * 之前这两支是层内唯一的回环探测原语，语义保持与迁移前逐字节一致：
 * 探测失败读作安全方向（无监听/不健康），绝不外抛。
 */
object LoopbackProbes:

  /**
   * `true` = 有进程 LISTEN 在 `127.0.0.1:port`（裸 TCP connect，1.5s 超时；
   * 失败/超时/拒绝 ⇒ `false`）。
   */
  def portListening(port: Int): Boolean =
    val s = new java.net.Socket()
    try
      s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1500)
      true
    catch case _: Exception => false
    finally Try(s.close())

  /**
   * `true` = `http://127.0.0.1:port/healthz` 答 2xx **且** body 带 `"ok":true`
   * （ensure-shim.ps1 的采纳判据——裸 2xx 的外来监听读作不健康）。
   * 请求超时 2s；连接失败/超时 ⇒ `false`。
   */
  def healthzOk(port: Int): Boolean =
    val client = java.net.http.HttpClient.newHttpClient()
    val req = java.net.http.HttpRequest
      .newBuilder(java.net.URI.create(s"http://127.0.0.1:$port/healthz"))
      .timeout(java.time.Duration.ofSeconds(2))
      .GET()
      .build()
    val resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString())
    resp.statusCode() / 100 == 2 && resp.body().contains("\"ok\":true")

end LoopbackProbes
