# Design — bu-p2-tabs

权威依据：vault 审计文档《Stand 与 ZCode 浏览器控制能力审计与追平方案》主线三（P2）「页签池：并发批下载用页签池——LRU 上限、每站限速、全列表协议防串号（协议形状同 ZCode 页签面）」；同文 §三「页签句柄跨多次工具调用存活…`browser.tabs.list` 全列表协议＋稳定 id；`agent.browsers.open` 按 URL 复用同站页签」；现状审计 §五#6「BU P2：页签池、录制 | BrowserSessions（多 target 池） | 并发任务防串号断言」。

## 核心决策：纯策略层 + IO 薄壳 + 内存池态

- **纯层 `BrowserTabPool`**（core/browser，无 IO 可单测）：`TabEntry{tabId,url,title,lastUsedMs}`；`originOf`（http(s) 归一 scheme://host，80/443 显式端口归一省略；非 http(s)/坏 url → 空，永不复用）；`findReusable`（同 origin 最近使用优先）；`planEviction`（闲置超 TTL 全回收、未知近期 0 最先；超上限按闲置优先→LRU 取足压回）；`planOpen`（命中即复用不淘汰；未命中按 cap-1 预留一位淘汰后建新签）；`maxTabs`（env 覆盖、非法回缺省 4、钳制 1..8）；`renderList`（全列表协议 JSON：tabId 透传、url 脱敏、origin、active、最近使用降序稳定排序）。
- **IO 薄壳 `BrowserSessions`**：`tabsList`（只读 /json/list ＋池态投影，不碰页签）；`tabsOpen`（withVerb 串行 → ensure → planOpen 执行：evict 逐个 Target.closeTarget → reuse 附着或 newPageTarget 建签 → attachTo 钉 id → navigate → 活动标记与最近使用时刻落池态）；`tabsClose`（withVerb → 校验 tabId 在当前列表 → closeTarget → 关活动签则交还活动标记并掉手柄）。
- **防串号的实现点**：`attachTo(rec, tabId)` 只认精确 target id，找不到显式报错（绝不静默换签）；Handle 钉在该 target 的 wsUrl 上，人开新页签/列表顺序变化都不影响经典动词的落点。池态（`PoolState`：lastUsed 表＋活动签）在内存、随 `close()` 清除；重启即失、按旧口径重连（同接管「重启后归属全失」口径）。
- **attach 语义保持**：旧路径（未走池）保持「末个页面，无则新开」逐字节不变；attach 顺手记录活动签与最近使用（纯内存读数，无行为变化）。
- **注册面**：`BrowserVerbNames.All` 单点 11→14（EngineToolWhitelist/EngineToolsByPlugin 派生自它）；plugin.json `org.nebflow/engine-tools` 同步加三名；TOOL_MAP 经 `BrowserPluginTools.All` 自动入表（builtinToolNames 过滤不进前端内建清单——既有机制零改动）。

## 为什么「每站限速」落成结构性同站单签

审计原文的语境是「并发批下载用页签池」：批下载器（download_batch）当前串行、逐签点击，串号风险来自「同站多签互相导航杀 ref」与「会话附着漂移」。结构上保证同 origin 至多一条池内页签（命中即复用）已经消除了这两类串号源；再加每站请求节流器属于网络层批的面（本批边界明示不碰出站网络层）。若后续真实并发批出现，限速器加在池策略层即可（planOpen 单点），不动动词面。

## 测试与负控

`BrowserTabPoolSpec` 8 用例：origin 归一（含 80/443 归一、非 http(s)/坏 url 空）、按站复用（最近用优先、blank 不复用）、上限与闲置回收（未超上限只回收闲置、超上限先闲置后 LRU、闲置数超出压回所需全回收）、开签计划（命中复用不淘汰、未命中腾位建签）、max_tabs 钳制、全列表协议（稳定 id 透传/脱敏/active/排序）、防串号编排缝（同站连开复用同签、异站独立签、id 全程不重）、注册面（三名进 TOOL_MAP/ALL_TOOLS/白名单/可信身份；动词面十四名；既有三处 11→14 数量断言同步）。负控（定点）：突变 `findReusable` 无视 origin 取首条 → 恰「按站复用」「防串号同站复用」「开签计划命中复用」3 条红、其余绿 → 还原复绿。红两步：run-001 E006 编译红（44 errors，引用不存在 API）→ run-002 外壳断言红 → 绿。
