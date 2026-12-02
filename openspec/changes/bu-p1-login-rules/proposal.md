# BU P1 · login-rules 接 daemon（browser_login 两段式人在环登录）

## Change

种子 browser-session 技能的判据体系（`login-rules.json`）接到引擎 daemon：新增动词 `browser_login`。判据与 seed `lib.mjs` 同形同优先序——显式旗标（`success_url` / `success_selector`）> `<browser-use home>/config/login-rules.json` 按主机 `hostPattern` 正则匹配（与种子脚本共享同一份文件）> 内置弱启发式（`state == OK`）。动词两段式：探测（可选先导航）返回 `LOGIN_OK`（登录回执，任务放行）或 `LOGIN_ASSISTANCE_NEEDED`（请人在可见 Chrome 窗口完成登录/验证码，再次调用直至 LOGIN_OK，可带 `wait_ms` ≤ 30s 轮询）；`browser_state` 描述同步引流 browser_login。

## Identity and honesty

- 登录永远由人完成：本动词不填任何凭据、不碰 password 字段（browser_fill 凭据红线不动）；不读真实密钥；测试零真实登录。
- 判据读数用真实 URL（正则要看全 URL），对外输出仍走 `redactUrl` 脱敏——既有纪律不变。
- 反爬不放行：ANTIBOT / CAPTCHA 在启发式下天然非 OK，规则文件也救不了一个拦截页（如实上报，由人处理）。
- 装载 fail-open 到空（缺文件 / 坏 JSON / 坏 hostPattern 条目丢弃）＝seed `catch → []` 同口径；显式旗标坏正则显式报错（不静默降级）。
- 边界：只做「规则接到 daemon」的接线——控制台登录 UI、CLI 两入口、网关单飞槽（登录架构批在改）零触碰。

## Not done here

- 自动转登录后「继续原任务」的编排不在此（模型侧按 LOGIN_OK 回执自行续跑）。
- 登录辅助截图流（seed login.mjs 的 watch 截图）不复制进引擎——人在本机可见窗口直接看。
- 真实登录 E2E 不跑（边界明令）；判据体系全以纯层单测＋突变负控钉死。
