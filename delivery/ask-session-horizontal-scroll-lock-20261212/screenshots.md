# Ask 会话横轴锁定 — 实拍对照（batch: ask-session-horizontal-scroll-lock-20261212）

## Viewport

- before.png / after.png：手机层 **375×812**、`hasTouch`、暗色（`prefers-color-scheme: dark`）、`deviceScaleFactor 1`。
  取景 = `.ask-dock` 元素截图（Canvas 文件 ask 会话浮窗）。
- 同批另外两档存于 `<dataRoot>` 之外的临时取证目录（evidence/after、evidence/before）：
  `mobile-light-1-ask.png`（375×812 亮色）、`mobile-*-3-table-scrolled.png`（宽表局部横滚到 240px 的可读性取证）。
  桌面 1440×900 亮/暗两档不截图，只走读数判据（同 spec 的 L1/L2/L5/L6）。

## Scenario

1. `workspace-open-item` 打开一张 markdown 文档卡（`.canvas-tab-pane.active .canvas-md-viewer` 在场）；
2. 点 `.ask-fab` 开 ask 会话浮窗；
3. 引擎帧 `askState` 回放一段真实会话：用户问句 + AI 回答（宽 8 列表格 + 超长无空格路径 + 宽代码块 + 长无空格串）；
4. **追加一个未进滚动壳的宽表**（8 列 nowrap，宽度 ≫ 列宽）——这是「任何宽内容都不得拖动会话」这条不变量的现实形态；
5. 模拟作者手机上的那一下横拖：`col.scrollLeft = 300`，然后截图。

- **before（改前 CSS）**：`.ask-col` 的 `overflow-y: auto` 让 `overflow-x` 计算成 `auto` ⇒ 列是横向滚动容器，
  `scrollWidth 913 ≫ clientWidth 325`，`scrollLeft` 真的停在 300 —— 消息流整块左移、正文从面板左缘被裁掉、
  右缘露出大片空白（= 作者 2026-12-12 截图 IMG_2497 的现场）。
- **after（本批）**：列壳 `.ask-colwrap` 是 `overflow-x: clip` 的纯裁剪层（不进滚动容器集合），
  列与气泡各自 `overflow-x: clip` ⇒ `scrollLeft` 恒 0，画面与横拖前逐像素相同；
  宽表仍在自己的 `.md-table-wrap` 里独立横滚（见 evidence 的 `-3-table-scrolled.png`）。

## Fixture or command

```sh
# 改后（预期绿）
node tests/ask-dock-no-horizontal-overflow.spec.mjs
# → PASS ask-dock-no-horizontal-overflow: 4 matrix cases (mobile 375 / desktop 1440 × light/dark)

# 改前（预期红）：把改前 web 根喂给同一件
git show <base>:src/main/resources/web/css/ask.css > /tmp/hlock/before-web/css/ask.css   # 其余文件为源树的拷贝
NEBFLOW_WEB_ROOT=/tmp/hlock/before-web ASK_HLOCK_EVIDENCE=/tmp/hlock/evidence-before \
  node tests/ask-dock-no-horizontal-overflow.spec.mjs
# → exit 1：4 档全红，判据 = .ask-col overflow-x not locked / .ask-colwrap not the clip layer /
#   hostile: .ask-col widened / hostile: .ask-col scrollable
```

截图生成 = 同一 spec 的取证腿（`ASK_HLOCK_EVIDENCE` 指向目录），非手工截屏；
before/after 两张取自同一次矩阵运行的第 1 张（`mobile-dark-1-ask.png`）。
