# 微信（iLink）渠道

> 本文承接旧 `README.md` 的「Weixin (iLink) channel」整段实现细节（2026-12-12 批 1 迁出）。README 只留一句口径与本文链接，协议级内容在这一页。

Stand 通过官方 ClawBot 插件接入微信。插件挂在你的 OpenClaw host 上，Stand 只提供接缝：它不实现 iLink 协议（长轮询、认证头、媒体解密、游标与会话退避全在官方插件里）。

## 前置条件

- 跑插件的那台机器上有 Node.js **≥ 22.13.0**。
- OpenClaw host **≥ 2026.5.12**（插件声明的最低版本）。
- 该 host 里已安装并启用插件包 **`@tencent-weixin/openclaw-weixin`，版本 2.4.9**。

## 运行方式

插件进程常驻在 host 侧，微信这一摊全归它管，包括账号凭据：凭据放在 host 状态目录（`~/.openclaw/openclaw-weixin/accounts/<ilink_bot_id>.json`）。Stand **不保存任何凭据副本**——`weixin-ilink` 渠道卡只存 `bot_token` 的路径引用，从不渲染、回显或下发密钥值；每次探测只回答三件事：该路径是否存在、权限是否正确、是否可读。微信侧暂停一个账号（`-14` 响应，封停一小时）只发生在插件自己的腿上，不会打断 Stand 的其它工作。

## 接入：扫码，和飞书一样

1. 在 host 里安装并启用插件。**host 必须与 Stand 网关跑在同一台机器上**——它产出的凭据是从该机器的 host 状态目录读出来的。
2. 打开社交面板，选 **微信（iLink）** 卡片：二维码直接在卡内出现（面板打开时自动加载）。用微信扫码并在手机上确认——凭据三元组（`bot_token`、`ilink_bot_id`、`ilink_user_id`）走正常保存路径（`bot_token` 落进 `secrets/` 作为 owner-only 文件，配置里只留路径），卡片翻到已创建态，入站接缝注册完成。这与飞书卡片是同一套 begin/status 扫码绑定流程；已完成的扫码可用卡片的 **Unbind** 动作撤销（凭据保留，不删任何东西）。
3. 二维码本身由官方插件的 side-car 产出。扫码绑定腿在**控制端点**上与它会合：卡片上的 `sidecar_url`（可选，默认 `http://127.0.0.1:8787`）必须由 side-car 提供
   - `GET {sidecar_url}/login/begin` → `200 {"qrUrl": …, "userCode"?: …, "expireIn"?: seconds}` —— 开启（或重启）side-car 的登录会话；
   - `GET {sidecar_url}/login/status` → `200 {"state": "starting"|"qr_ready"|"polling"|"done"|"failed", "qrUrl"?, "userCode"?, "expireIn"?, "error"?, "credentials"?}` —— 轮询到终态；到 `done` 时 body 携带一次 `"credentials": {"bot_token", "ilink_bot_id", "ilink_user_id"}`。side-car 自身不做发送方准入；token 不出现在任何其它响应里。
4. 把允许跟机器人说话的发送方 id 填进 `allowed_ilink_user_ids`（REST `POST /api/social/channels/weixin-ilink`，逗号分隔）。**留空等于放行所有能到达插件的发送方；填了就 fail-closed**——只有列出的发送方通过，发送方身份解析不出来的消息按非成员丢弃。渠道启用并验证后卡片显示为已连接。

入站腿是 `POST /api/social/channels/weixin-ilink/ingress`，在网关常规鉴权闸之后：插件侧 side-car 一次投递一条消息，响应就是可观测的判定（`injected` 带目标会话，或 `dropped` 带原因）。在这个接缝上限制发送方是有意义的，因为官方插件自身不做发送方准入。
