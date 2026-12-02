# Changelog

## Unreleased — visual-report 1.7.0

### Changes

- Add the ELI5 conclusion/report writing principle and a creation-stamp-gated validator rule; existing documents are not newly failed by this rule.
- Portal 压缩降流量 B2/B3/B4（契约 v1.4 增量）：`body_frame` 加可选 `enc`（none|gzip，缺省缺字段＝none，旧帧逐字节不变；v2 协商＋请求方 `x-neblink-body-enc: gzip` 声明双门控才压，类型表＋512B 小帧门＋4MiB 发送/解压同钳帽）；`relay_response` 输出压缩通道（请求方 `relay_request.params` 声明 `respEnc: "gzip"`，应答方达标才把 output 换成 `NEBGZ1:` 标记形态，16MiB 帽，解码失败按协议错整请求报错）；面板解码模块 `portalEnc.js`（DecompressionStream 解 gzip 帧循环＋同帽同纪律，能力缺失即不声明、面板照常工作）。向量文件升 v1.4（v1.3 的 50 条逐字节保头＋4 条 body_frame enc 向量）；今天线上 relay echo 门未放开 ⇒ 全链行为与历史逐字一致、零流量变化。


## 2026.12.02-beta.2

### 修复

- **NebLink 中继隧道稳定性修复**（`bug/neblink-relay-rc` → `47a592563`）：
  - 控制帧优先发送、心跳经发送出口串行化，避免并发写帧交错或阻塞控制面。
  - 死信重放增加节流控制，防止重连恢复期发生重放自激。
- **配置快照容错恢复与 Windows ACL 自锁修复**（`bug/config-acl-selflock` → `be5f65728`）：
  - `ConfigSnapshot` 逐文件容错恢复，避免将不可读的配置文件误判为损坏而触发整套覆盖或拒绝启动。
  - `CredentialFileAcl` 在 Windows 文件所有者为 `Administrators` 时保留当前交互式用户的访问权限，防止高权/普通权切换后配置与凭据文件自锁不可读。
  - `GatewayMain` 启动阶段对配置快照与权限自愈链路做防锁护栏。
- **Windows 启动脚本编码修复与 CLI 控制台出口统一**（`bug/windows-launcher-encoding` → `b07a9b9c2`）：
  - 安装器与 `stand.ps1`/`stand.cmd` 内联模板固定 `-Dstdout.encoding=UTF-8` / `-Dstderr.encoding=UTF-8` 并正确引号转义。
  - 统一 `CliConsole` 控制台输出回退路径，新增 `LauncherRefresh` 自动刷新已安装启动脚本，解决 Windows 中文乱码。
- **Windows 计划任务与重启彻底无窗化**（`bug/no-console-window` → `a6005924f`）：
  - 统一经 `WindowlessTaskAction` 无窗出口创建 Windows 计划任务与重启助手，修复 `stand restart` 触发 `schtasks` 报错。
  - 新增 `check-windowless-win` 静态闸与规则文档约束，阻断退回弹窗调用。

### 改进

- **Desktop Control（CU）阶段 2 收尾与权限分级**（`feat/cu-stage2-p2-longtail` → `9c2eb8cdf`、`feat/cu-allow-all` → `66e6f0418`）：
  - 新增 P2 长尾写类管理面接口（`/api/desktop-write/{status,kill,unlock}` 全局/会话急停与熔断计数解锁）与桌面录制两动词 `desktop_record` / `desktop_record_stop`。
  - 新增两档 `AllowAll` 模式用于 CU 写类动词全部放行（默认关闭）。
- **工程质量基线清理**：
  - 全树 `scalafmt` 债务清偿（`c5ad43afe`、`6b9a3cc47`），`scalafmtCheckAll` 恢复通过。

### 已知问题

- `NodeBgReclaimSpec.R1` 在 `H_final2`（`47a592563`）单跑两轮均红（取消节点后带存活后台任务的会话未在销毁窗口到期后被回收），H1 通过，根因在查。
- Windows 上 `nebflow.cli.RestartCommandSpec` 两条用例卡在按命令行查进程那一步、各超时一次（H1 与 `H_final2` 均复现，已对称排除并单独留证）。
- `PluginSourceInstallSpec` 4 项 git 腿用例在本地直连境外仓库不通环境下与 H1 同因同红。
- `script-tests` 中 2 项浏览器级测试（`portalEnc.js` 面板解码闸、`md` 长图腿）因隔离工作树未安装 playwright 而跳过（未跑）。
- 云 CI 打包作业保持 FROZEN（本地构建为权威产物），本版由发布负责人手动发布。
- 磁盘 B 档（低水位主动清理）未裁，本版只落 A 档告警＋写闸。
- 浏览器 E2E 在本机以 `chrome-headless-shell` 兼容执行（headed 浏览器 re-exec 环境面）；手机端中继自愈实机验证留作者。
- `scala-layers` 两处环边（`shared→net` 单池合一、`net→shared` 0b 观测面）具名登记豁免，待阶段 4 退役。


## 2026.12.02-beta.1

### 界面

- 后台面板新增浏览器围观入口：面板行围观钮（未挂载/无会话/接管中三态投影）、围观签只读模式（输入面不渲染、1–3x 缩放保留）、接管请求 Pop 卡（短名/URL/理由事实行＋「在 Canvas 打开」＋状态行）。
- 主会话补页账本去重与 Ask 缝行位移补偿：修复消息重复显示与底锚定列盒跳动。
- 引用 chip 居中结构性修与右键菜单范围收紧（无内容盒回退行矩形、盒外整菜单不弹）；Ask 代码块加复制按钮。
- 手机端中继票过期自愈：乐观打开失败接静默重座伞（重试恰一次，不可用才落红字）、临期票可见期静默续期；中继门拒与引擎凭据判定拒文案分流。
- 后台面板终态可读、逐行删除/恢复、服务端真删除与一键清账。
- 浏览器动词面扩到 16 名：页签池三动词与录制两动词入口同步面板。

### 能力

- 浏览器工具：browser_login 两段式人在环登录（判据与 seed 同源）；browser_download_batch 清单驱动批量下载（预探针/断点续传/终局对账）；页签池 tabsList/tabsOpen/tabsClose（按站复用、闲置 TTL+LRU 回收）；recordStart/recordStop 录制 WebM（CDP 截帧＋ffmpeg 编码）；BrowserEvidence 证据批次（截图/下载产物随批 manifest、TTL 可清扫）；完成桥迟答 outbox 化（认领即入箱、已投递幂等、启动扫重投）。
- 桌面控制：写类五动词（点击/键入/按键/滚动/聚焦）带逐条确认卡；macOS 写类执行体（osascript/System Events 语义面＋Quartz CGEvent 坐标备选、密码框双层红线）。
- 登录架构落地：网关有界多槽＋boot 登录腿；CLI authorizeUrl 两入口＋槽轮询＋409 接管确认；控制台零登录 UI。
- LLM 失败静默自恢复：静默退避阶梯（5s→300s 封顶无放弃轮）、AgentControl 台账、Mail 门双文案、重启对账缺口（未答卡重挂/requesterGone 闸）；Irical 条目请求 gzip 与首字节前短退避重试。
- 统一出站网络层：阶段 0b/1/2/3 全量收编（构造进层、消费留腿、行为逐字节不变），阶段 3 豁免清零；新增 conn-event 连接事件观测（p2p/回退状态机/更新检查）与诊断面（legFacts/NetLayerDiagnostics）。
- 宿主保护第一期：守护默认在岗＋去版本化＋boot 对账改写权闸门；自启动作直启 java 化＋ps1 解析闸＋清账闸活账保全；堆上限可调（缺省自动档）；磁盘 A 档水位闸（低水位告警＋新附件上传写闸＋GET /api/health/disk 读数面，探测失败 fail-open、判低含等号、回升即恢复）。
- 中继压缩降流量：body_frame 可选 gzip 与 relay_response 压缩输出（契约 v1.4；v2 协商＋声明头双门控，缺省行为与历史逐字一致）＋面板 portalEnc.js 解码。
- 其他：缓存保温与冷态小模型预压缩；Canvas 记忆阶段一；个人主页；agent 跨设备文件传输（scope=xfer）；stand-plugins Windows 安装/回滚 CLI；视觉报告 ELI5 原则与创建戳闸。

### 修复

- Windows Canvas 页签同文件去重点段身份边界（标签无法切换）；历史消息引用入口；上滑补页注入事件漏显；Enter 发送后焦点留在输入框。
- LLM 失败卡片不再错标陈旧 preferred；provider unknown 归组缺口（内部工具循环归引擎故障、传输中断可证呈现）；跨机 Pop 交付 filePath {device,path} 引用对象。
- 远端 Bash 后台取消/等待不再注入执行 timeout；Delegate 空转终轮不再提前 Completed；Windows 任务台账写入 AccessDenied 退避重试。
- webpageshot root escape；NebLink 恢复期负缓存；worker-executor-only 收口；录制 isLive 改端口即真相（Edge 自重启换主进程误判）。

### 已知问题

- 云 CI 打包作业保持 FROZEN（本地构建为权威产物），本版由发布负责人手动发布。
- 磁盘 B 档（低水位主动清理）未裁，本版只落 A 档告警＋写闸。
- 浏览器 E2E 在本机以 chrome-headless-shell 兼容执行（headed 浏览器 re-exec 环境面）；手机端中继自愈实机验证留作者。
- scala-layers 两处环边（shared→net 单池合一、net→shared 0b 观测面）具名登记豁免，待阶段 4 退役。
- 静态闸基点既有红（Windows 环境面：TIME_WAIT 分类/poll/8s occupant/404/400/sweep/os-lib 盘符等）照台账保留。

## 2026.11.26-beta.1

### 界面

- 主会话采用 Ask 式显示：去除 badge、单行流式展示，并直接显示子 agent 的过程。
- Canvas Ask：处理中只显示一行状态，完成后不留可展开的残留，回答整条逐条出现。
- 点击数量 badge 即可展开或收起内容，不再需要单独的展开按钮。
- 改进移动端布局、搜索、代码滚动、选项触控高亮和收藏路径展示。
- 新增面板外观基线工具，各面板外观仍需逐个批准。

### 能力

- 文档配图统一使用仓内 PNG、公式使用 LaTeX，visual-report 的 17 张示例图可通过脚本重建。
- 改进提醒的时区和夏令时处理，以及插件引擎授权与动态工具加载的衔接。
- 完善术语阅读与文档来源导航。
- Ask 工具平权：Canvas 与文件 Ask 的 bash 和基础工具与普通会话一致，不再额外限制；受保护模式下仍然失败关闭，暂停原因可经恢复接口读取。

### 修复

- 修复 Ask 交互中的卡片隔离、选项图片点击、图片凭据和中断恢复问题。
- 修复文件分片上传失败时的残留与资源占用，以及首次登录同意流程的会话问题。
- 修复移动端联系人焦点、界面重叠和部分视觉状态问题。

### 已知问题

- 后台面板生命周期 v3 未包含在本版中，清除操作的安全边界仍在完善。
- CI 发布链尚未修复，本版由发布负责人手动发布。
- #3160 的四条已登记但尚未复现的风险继续保留登记，其中包括外部进程逐 run 登记等风险。
- Ask 暂不挂载插件（没有声明来源，待指定）。
- Ask 平权的两条读法待作者确认：以普通会话为参照、不继承编排身份。

## 2026.11.24-beta.1

### Changes

- Restore the archive-revive batch and unify installer handling.
- Improve canvas favorites (r2 and r3), the model rule engine, and multi-selection Ask interactions.
- Include the integrated six-fix batch and repair twelve historical test failures.

### Known issue and verification

- The full Scala suite reported one failure in `DelegateFreezeE2ESpec.scala:419` (10,978 total, 10,948 passed, 29 skipped; 16 ignored). The same test passed on an isolated rerun (1/1). The reported attribution is a suite-run difference; this does not establish that the underlying issue is fixed. The release owner accepted this residual risk.
- Local evidence: `/Users/kaiyu/.stand/bg-task-logs/b262b06d.log` (full suite) and `/Users/kaiyu/.stand/bg-task-logs/f706cc22.log` (isolated rerun).

## Unreleased — beta candidate (source tip not finalized)

Candidate baseline `beed5aa486bed847f086a98258903dc42f7d6c60`, compared with `v2026.10.24-beta.1`. This is a review candidate, not a release approval or a statement about the eventual release tip. Assign the version from the release-day date only after the final source tip and duplicate-tag check are known.

### Added and changed

- Todo and scheduled-task entries now support separate name and detail text in the web UI; the backend continues to carry the detail field. This describes the name/detail split only, not completion of pending Task-query or passive-reminder work.
- The CLI and configuration use the `stand` identity in selected entry points. Existing `~/.nebflow` data-root and `nebflow.json` configuration fallback paths remain available; migration/rename behavior is not automatic in every path. See the compatibility notes in the evidence matrix before changing existing installations.
- Release workflow evidence in this baseline specifies the assembled jar as the beta artifact; desktop installer jobs are disabled. No installer/platform availability beyond that workflow was assessed.

### Fixed

- Attachment previews have an explicit supported-name/local-path contract and dedicated attachment preview contract tests; this does not claim that every attachment transport or remote path is covered.
- Search scope and chat-search routes have route-level tests. This does not claim every search provider or UI flow is regression-free.

### Compatibility and release gates

- This summary does not claim “no breaking changes.” Renamed CLI entry points, config/data-root naming, on-disk stores, and API/tool contracts have migration or compatibility surfaces that require release-owner review. The evidence matrix records concrete known transitions and unverified boundaries; retain a release hold if any applicable user migration action is unresolved.
- Unmerged T1/T2/T3 work, lifecycle production fixes, and Task query/passive-reminder changes are not represented as completed. Recheck the final integrated tip before release; do not infer their status from this baseline.
- No full build, full suite, end-to-end release rehearsal, or full compatibility audit was run for this changelog review. The old remote CI run is not evidence for this tip. Desktop installers remain disabled; the release workflow’s jar-only contract is the scoped statement.
