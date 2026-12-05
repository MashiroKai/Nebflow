# 末条消息被底部 chrome（输入条 + 五栏底 dock）遮挡

- **Viewport:** 手机 390 × 844 CSS px（device scale factor 1，深色档）用于
  `before.png` / `after.png` / `social-before.png` / `social-after.png`；桌面
  1440 × 900 的读数在 `tests/mobile-bottom-chrome-reserve.spec.mjs` 的 M4 两腿
  （浅/深），无独立截图。真实像素尺寸 = 390 × 844（Playwright `viewport` 即 CSS 像素）。
- **Scenario:** 作者 2026-12-05 17:18 手机截图（自己发出的长消息最下沿整段压在
  绿色悬浮输入条里，下圆角完全不可见）的几何复现。`before.png` = 改前树
  （基线上 `src/main/resources/web`，由 `NEB_BOTTOM_CHROME_WEB_ROOT` 指向），
  `after.png` = 本分支同一条腿。两层 chrome 各占一条带的形状（dock 实测高
  200px + 输入卡不替 dock 装座位）是**同一失效类**的显式取形：只量输入卡一层的
  实现会少算 dock 这一段。`social-before.png` / `social-after.png` 是社交对话页
  同一条腿（输入条带一条附件预览 ⇒ 输入条真实高 76.4px）。
- **Fixture or command:**
  `NEB_BOTTOM_CHROME_WEB_ROOT=<改前 web 根> node tests/mobile-bottom-chrome-reserve.spec.mjs`
  （改前红）→ `node tests/mobile-bottom-chrome-reserve.spec.mjs`（本分支绿）。
  零端口夹具：本地静态根 + Playwright `route` 桩 + `routeWebSocket` 帧序列
  （sessionList → configData → historyPage），页面只访问 `http://localhost:1/`。

## 改前 / 改后几何读数（同一闸、同一判据；CSS px，视口坐标）

主会话（`#chat` 的底部让位），`chromeTop` = 在场底部 chrome 各层上缘的最小值
（两层 = `#input-area` + `#mobile-dock`）；`限` = 末条气泡下沿到 `chromeTop` 的净空，
验收界线 = `≥ 2`（产品同档呼吸缝）。

| 腿 | 形状 | chromeTop | reserve 改前 | reserve 改后 | 末条 bottom 改前 | 末条 bottom 改后 | 净空 改前 | 净空 改后 | 判定 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 深 | 单层输入条 + dock（默认） | 714 | 132 | 132 | 684.8 | 684.8 | 29.2 | 29.2 | 绿 → 绿 |
| M1 浅 | 同上 | 714 | 132 | 132 | 684.8 | 684.8 | 29.2 | 29.2 | 绿 → 绿 |
| M2 深 | 附件预览 ×2（输入条 148.4） | 695.6 | 150.4 | 150.4 | 666.8 | 666.8 | 28.8 | 28.8 | 绿 → 绿 |
| M2 浅 | 同上 | 695.6 | 150.4 | 150.4 | 666.8 | 666.8 | 28.8 | 28.8 | 绿 → 绿 |
| M2 深 | 6 行草稿（输入条 228） | 616 | 230 | 230 | 586.8 | 586.8 | 29.2 | 29.2 | 绿 → 绿 |
| M3 深 | **dock 实测 200 + 输入卡不装座位** | 636 | **132** | **210** | 684.8 | 606.8 | **−48.8** | **29.2** | **红 → 绿** |
| M4 深 | 桌面 1440×900（无 dock） | 812 | 80 | 80 | 783.1 | 783.1 | 28.9 | 28.9 | 绿 → 绿 |
| M4 浅 | 同上 | 812 | 80 | 80 | 783.1 | 783.1 | 28.9 | 28.9 | 绿 → 绿 |
| N1 负控 | 冻结底让位在 36px | 714 | 36 | 36 | 780.8 | 780.8 | **−66.8** | **−66.8** | 红（按设计） |

社交对话页（页壳 `--mobile-scroll-end` 的输入条层），`need` = 两层并集到页底的整段 + 2：

| 腿 | 输入条真实高 | 净空改前 | 净空改后 | 末条净空改前 | 末条净空改后 | 判定 |
| --- | --- | --- | --- | --- | --- | --- |
| S1 深（基线） | 58.0 | 134 | 132 | 25.5 | 23.5 | 绿 → 绿 |
| S2 深（附件 ×2） | 76.4 | **134 < 150.4** | **150.4** | **7.1** | **23.1** | **红 → 绿** |
| S2 浅（附件 ×2） | 76.4 | **134 < 150.4** | **150.4** | **7.1** | **23.1** | **红 → 绿** |
| N2 负控（足迹发布冻结） | 76.4 | 134 < 150.4 | 136 < 150.4 | 7.1 | 9.1 | 红（按设计） |

改前 reserve 在 M3 停在 132px 的机理（实测，不是推断）：`ResizeObserver` 默认观察
**content box**，输入卡的座位内距（= dock 那一层）变化时 content box 恒 58px 不变
⇒ 回调不触发、reserve 永不重算；dock 高 54 → 200 时输入卡外框 130 → 272，而
reserve 一直是 132。

这些截图证明「滚到底时末条完整停在两层 chrome 上缘之上（含自身底部留白）」，
不证明真机安全区（`env(safe-area-inset-bottom)`）下的像素——那一段由
`--mobile-dock-clearance` 的既有测量链承担，本批不改其取值方式。

---

# 同族第二报障：后台智能体对话弹窗「底部一大段截断 + 内容像被切」

- **Viewport:** 手机 390 × 844 CSS px（`popup-mobile-*.png`，深色档，`isMobile`
  触屏档 = `body.mobile-layer` 激活）与桌面 1440 × 900 CSS px（`popup-desktop-*.png`，
  浅色档，`#chat` 同族蓝本，本弹窗桌面层 720×720 居中）。真实像素尺寸 = 其上 CSS 像素
  （Playwright `viewport` 即 CSS 像素，device scale factor 1）。
- **Scenario:** 作者 2026-12-05 21:01 报障（截图 `96959084359800_image.jpg`：弹窗内
  末条工具卡之下、页脚「Session frozen / 运行 3h 10m / 停止钮」之上一条死白带，滚动条
  已在末端）。复现 = 弹窗里一条助手长文 + 40 张工具卡（工具卡实测 30px 高，虚拟列表
  估算按 72px 记），滚到底后量。`*-before.png` = 改前树（`git archive HEAD` 的
  `src/main/resources/web`，由 `NEB_BOTTOM_CHROME_WEB_ROOT` 指向），`*-after.png` =
  本分支同一条腿。`popup-mobile-long-*` 是长流腿（真溢出、死白可见），
  `popup-mobile-*`（6 张卡）是作者实拍形状（流短于视口，死白在滚动区底部不可见）。
- **Fixture or command:**
  `NEB_BOTTOM_CHROME_WEB_ROOT=<改前 web 根> node tests/bgagent-popup-tail-reserve.spec.mjs`
  （改前红：P1/P2/P5/P6）→ `node tests/bgagent-popup-tail-reserve.spec.mjs`（绿，
  负对照 N1 按设计红）。零端口夹具：本地静态根 + `route` 桩 +
  `/api/delegates`/`/api/agents` 打桩 + `routeWebSocket` 帧序列（sessionList →
  configData → historyPage → activeAgents），页面只访问 `http://localhost:1/`。

## 改前 / 改后几何读数（同一闸、同一判据；CSS px，视口坐标）

`blank` = 滚动容器底 − 末行 bottom − 末行自身 margin（扣掉内容自带的间距，只算死白）。

| 腿 | 容器 | clientH | scrollH 改前/改后 | scrollTop 改前/改后 | 净空 pb 改前/改后 | 末行 bottom 改前/改后 | 死白改前/改后 | 判定 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| P1 手机冻结 深（钮缺席） | `.flow-agent-chat` 73–843 | 770 | 770 / 770 | 0 / 0 | **84 / 12** | 488.4 / 488.4 | 0 / 0（流不溢出） | **红 → 绿** |
| P2 手机冻结 浅 | 同上 | 770 | 770 / 770 | 0 / 0 | **84 / 12** | 488.4 / 488.4 | 0 / 0 | **红 → 绿** |
| P3 手机在飞 深（钮在场） | 同上 | 770 | 770 / 770 | 0 / 0 | 84 / **83**（实测足迹 71+12） | 488.4 / 488.4 | 0 / 0 | 绿 → 绿（视觉零变化，1px 收紧） |
| P4 桌面在飞 深 | `.flow-agent-chat` 187.9–748 | 560 | 560 / 560 | 0 / 0 | 12 / 12 | 580.8 / 580.8 | 0 / 0 | 绿 → 绿（桌面零变化） |
| P5 手机冻结 深 · 长流 | 73–843 | 770 | **1847 / 1721** | 1077 / 951 | **84 / 12** | **273 / 825** | **564 / 12** | **红 → 绿** |
| P6 桌面在飞 · 长流 | 187.9–748 | 560 | **2087 / 2015** | 1527 / 1455 | 12 / 12 | **369.9 / 729.9** | **372.1 / 12.1** | **红 → 绿** |
| N1 负控（净空钉回常量 84） | 73–843 | 770 | 770 / 770 | 0 / 0 | 84 / 84 | 488.4 / 488.4 | 0 / 0 | 红（按设计） |

读数含义：改前 P5/P6 的 `scrollTop` 已经等于 `scrollHeight − clientHeight`（滚动条在
末端、`tail` 0），但末行 bottom 离容器底还有 372–564px —— 那一段是虚拟列表按
`DEFAULT_ROW_HEIGHT = 72` 估算、却**永远不会被渲染**的尾部占位（工具卡实测 30px，
估算偏大 ⇒ 窗口落在真实末行之前）。这就是作者看到的「一大段截断 + 内容像被切」。
改后窗口取「最后 MAX_WINDOW_ROWS 行」并把视口钉回实测末端 ⇒ 同一格死白 = 12px
（= 容器内垫，内容无法进入）。
