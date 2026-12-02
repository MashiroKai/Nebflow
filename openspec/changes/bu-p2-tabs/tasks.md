# Tasks — bu-p2-tabs

## Engine

- [x] `BrowserTabPool`（纯层）：TabEntry/TabPlan、originOf（归一）、findReusable（按站复用）、planEviction（闲置优先→LRU）、planOpen（复用/腾位建签）、maxTabs（env 钳制）、renderList（全列表协议）
- [x] `BrowserSessions`：PoolState（内存池态）、attachTo（钉 target id）、closeTab（browser 级 Target.closeTarget）、tabsList / tabsOpen / tabsClose；attach 记录活动签；close 清池态
- [x] `BrowserTools`：BrowserTabsListTool / BrowserTabsOpenTool / BrowserTabsCloseTool；BrowserVerbNames.All 单点 11→14
- [x] plugin.json `org.nebflow/engine-tools` 增三名

## Tests

- [x] `BrowserTabPoolSpec` 8 用例（origin/复用/回收/计划/钳制/协议/防串号缝/注册面）
- [x] 既有数量断言同步：BrowserVerbsSpec、BrowserDownloadBatchSpec、BrowserLoginRulesSpec 11→14
- [x] 定点负控：findReusable 无视 origin 取首条 → 恰 3 条红（按站复用/开签计划/防串号）→ 还原复绿

## Not in this branch

每站限速器（落为结构性同站单签，理由见 design）· 录制 · 真实站点 E2E · 面板页签 UI
