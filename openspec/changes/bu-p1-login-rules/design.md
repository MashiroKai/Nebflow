# Design — bu-p1-login-rules

权威依据：vault 审计文档主线二 P1「会话健康探针：任务起跑先探页面状态（守卫/有密码框/有验证码，读数已有）；判定需登录即转人在环登录（login.mjs 已有），登录回执后放行任务」；现状审计 §三「login-rules→自动转登录，未开始」，§五#5 验证方法「登录墙任务自动转登录回执放行」。

## 核心决策：纯判据层 + 薄探测壳 + 两段式动词

- **纯层 `BrowserLoginRules`**（无 IO 可单测）：`LoginRule(name?, hostPattern, successUrl?, successSelector?)` 装载（circe，缺文件/坏 JSON→空，坏正则条目丢）；`matchRule`（URI host 对正则，首条命中即用，seed 同序；坏 URL→None）；`criteriaFor`（优先序显式>规则>启发式；显式坏正则 Left）；`Criteria(source, successUrl: Option[Regex], successSelector)`；`met`（url 正则命中→成；否则 selector 在场读数→成；都未设→`state=="OK"`）。
- **薄壳 `BrowserSessions.login`**：ensure/导航 → `loginProbe`（PageStateJs 复用＋selector 在场 evaluate，非法 selector 一律 false→判据永不满足→超时如实上报）→ criteriaFor → 500ms 轮询（budget 封顶 MaxWaitMs 30s）→ `LOGIN_OK` / `LOGIN_ASSISTANCE_NEEDED` JSON（source/url 脱敏/state/how）。
- **动词 `BrowserLoginTool`**：session/url/success_url/success_selector/wait_ms（默认 0＝纯探测）；十→十一名单经 `BrowserVerbNames.All` 单点，plugin.json `org.nebflow/engine-tools` 同步加名。
- 与种子共享 `config/login-rules.json` 一份文件：daemon 与 seed 脚本判据永远一致（审计「两侧读写同一批会话」先例的判据版）。

## 为什么两段式而不阻塞轮询

工具调用是模型循环的单步：阻塞等 300 秒占死一步且无进度可见。detect（ASSISTANCE_NEEDED，带判据来源与 how）→ 模型转告人 → 人操作 → 模型再调（可 wait_ms 短轮询）→ LOGIN_OK 回执放行。每步短平快、状态如实。

## 测试与负控

`BrowserLoginRulesSpec` 5 用例：装载三态（合法/缺文件/坏 JSON/坏正则条目）、按主机匹配（命中/不匹配/坏 URL）、优先序三源＋显式坏正则 Left、判据求值三分支（含 ANTIBOT 不放行）、注册面十一名。负控（定点）：突变 `matchRule` 无视主机取首条 → 恰「按主机匹配」「判据优先序」2 条红 → 还原复绿。红两步：E006 → stub 断言红 4/4 → 绿。
