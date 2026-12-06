# 交付截图（座位误判批 2026-12-06）

viewport: 390×844 @2x（手机档，`hasTouch: true`）—— 与判据里手机档同参数
scenario: 单客户端已持有座位；服务端推一帧 `takeover`（`reason=interrupted`，
即「无法证明另有设备」的那一腿）。两张图同一帧型、同一视口，只换 web 树。
fixture or command:

```
node tests/seat-takeover-copy-shots.mjs \
  --before-root .stand/tmp/seat-false-takeover-20261206/before-tree/src/main/resources/web \
  --out .stand/tmp/seat-false-takeover-20261206/delivery/seat-false-takeover-20261206
```

## before.png（改前树 = 基线 `4076464f2` 的 web 树）

文案实测：`您在其他地方登录了控制台，此窗口已让出控制权。可退出，或重新接管。`
—— 「被另一台设备接管」与「连接中断后自愈」**共用这一句**（作者令点名的缺陷）。

![before](before.png)

## after.png（本批树）

文案实测：`连接中断期间此窗口让出了控制权（并非另一台设备接管）。点「重新接管」继续。`
—— 同一帧型按 `reason` 分流；`reason=other-device` 的另一腿文案为
`另一台设备（手机）已于 14:35 接管控制台…`（held at 判据 N2 的实测读数里）。

![after](after.png)

## 行为面（不是截图能表达的，给读数）

- 后台期零 ping（P1 实测：hidden=120000ms，上收 2 帧 `listDir,takeoverAck`，ping=0）；
- 回前台申报（P2 实测：同一 clientId + `hiddenMs=120528`）；
- 卡被定向收回（P3 实测：`cardVisible=false`，此前 `true`）；
- 零整页刷新（P5：`framenavigated=1`）、输入照常（P4：出站帧带 `clientMessageId`）。
