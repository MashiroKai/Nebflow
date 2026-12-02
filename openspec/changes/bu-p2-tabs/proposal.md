# BU P2 · 页签池（browser_tabs_list / browser_tabs_open / browser_tabs_close）

## Change

引擎动词面新增三个页签池动词（浏览器动词面 11→14 名，经 browser-use 插件 engine-tools 声明挂载）：`browser_tabs_list`（全列表协议：会话 Chrome 全部页面 target，稳定 `tabId`＝CDP target id＋脱敏 url＋origin＋标题＋active 标记，按最近使用排序）；`browser_tabs_open`（按站复用：同 origin 存活页签直接附着并导航，最近使用优先——结构性「每站单签」，池不为已有同站签的站点开第二签；未命中建新签，建签前惰性回收闲置超 TTL 的签、超 `max_tabs`（NEBFLOW_BROWSER_MAX_TABS 覆盖，钳制 1..8，缺省 4）再按 LRU 压回；返回页面读数＋tabId＋reused 旗）；`browser_tabs_close`（按 tab_id 关签，绝不按位置猜；关活动签则交还活动标记）。经典动词（snapshot/click/fill/download/…）随 tabs_open 附着切换到该签、句柄钉在 target id 上不被其他页签漂移带走（防串号）。

## Identity and honesty

- 全列表协议防串号：tabId 原样透传（稳定 id），动词按 id 定位、找不到即显式报错（绝不静默换签）。
- 经典动词既有语义逐字节保持：未走页签池的会话仍按旧口径附着（末个页面，无页面则新开）；`attach` 只是顺手把附着页记为活动签（内存读数，不改任何行为）。
- 池状态（最近使用时刻、活动签）只在内存：引擎重启即失，下次附着按旧口径重连——同接管/围观「重启后归属全失」口径，不虚报持久性。
- BrowserRecord 注册表格式零改动（与 seed 脚本共享同一份 sessions/<name>.json）。
- 输出 URL 脱敏沿用 BrowserPolicy.redactUrl（查询串整段替换）。

## Not done here

- 「每站限速」不做限速器/节流面：落法为结构性同站单签复用（design.md 明示理由）；批量下载仍串行（download_batch 未变）。
- 跨 agent 的会话共享语义不动（BU 名称全局共享是既有口径，归属/授权面属接管链已裁定范围）。
- 真实站点 E2E、录制、面板页签 UI 不在本支（录制见 bu-p2-record；canvas 浏览器页签属面板批）。
