# 截图说明 — `#` 关联项目弹窗（Bot 归属图标统一 + 去 token 地址）

## viewport

- before / after 两张均为桌面档 1440×900、`deviceScaleFactor=1`、zh-CN、亮色主题；弹层位置随输入框（`#input-area` 内 `#mention-dropdown`）。

## scenario

- 场景 = 在临时会话 composer 输入单个 `#`，触发 `#` 关联项目补全弹层，弹层稳定后整页截图。
- before 图在本批基线提交 `437710ecc` 上取（独立 worktree `tmp-baseline-4658`，同一探针脚本、同一夹具）；after 图在分支 `fix/unify-bot-owner-icon-mention-20261212` 上取。
- 差异点（同夹具逐字节对照）：改前每行 = `项目名 + 纯文字 Bot 徽标 + "D:\stand\proj-alpha · 5c5118fd"`；改后 = `项目名 + 统一 Bot 身份胶囊（头像 + 名字）+ 项目简介`，路径与设备 token 不再出现在可见文本里。

## fixture or command

- 命令（after）：`npx playwright test tests/mention-bot-owner-icon.spec.mjs`（四档：桌面/手机 × 亮/暗；本图为其中 desktop-light 档的 `01-hash-project-dropdown-*.png`）。
- 命令（before）：同一 worktree 内 `node tests/_probe-mention-dump.mjs`（无断言取证件，落 `01-hash-project-dropdown.png`）。
- 夹具：`/api/projects` 两行（本机项目 `device=5c5118fd-503e-5e9c-b20e-2e17c048c58d` 为真机 `project.json` 的取值形状；远端项目 `device=c4a9bee4-…`）、`/api/bots` 两枚（像素头像 pattern）、`/api/neblink/status` 带 self/peer 设备名；WS 桩仅 `configData` / `sessionList` / `historyPage`。
