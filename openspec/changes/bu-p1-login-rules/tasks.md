# Tasks — bu-p1-login-rules

## Engine

- [x] `BrowserLoginRules`（纯层）：loadRules / matchRule / criteriaFor / met＋LoginProbe 读数类型
- [x] `BrowserSessions.login`：loginProbe（真实 URL＋selector 在场读数，输出脱敏）＋500ms 轮询（封顶 30s）＋LOGIN_OK / LOGIN_ASSISTANCE_NEEDED 回执
- [x] `BrowserLoginTool`：session/url/success_url/success_selector/wait_ms；十一动词注册面（单点扩名）；plugin.json 声明同步
- [x] `browser_state` 描述引流：LOGIN → browser_login，ANTIBOT → 停手上报

## Tests

- [x] `BrowserLoginRulesSpec` 5 用例（装载/匹配/优先序/求值/注册面）
- [x] `BrowserVerbsSpec`、`BrowserDownloadBatchSpec` 动词面数量契约 10→11 同步
- [x] 定点负控：matchRule 无视主机匹配突变 → 恰 2 条匹配用例红 → 还原复绿

## Not in this branch

自动续跑编排 · 登录 watch 截图流引擎化 · 真实登录 E2E · 登录架构批三处（控制台 UI／CLI 入口／网关单飞槽）
