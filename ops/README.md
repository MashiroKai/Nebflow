# ops — Mac 部署资产（权威副本 · ops 入库纪律）

> 本目录是 Mac 侧部署脚本的**权威版本库**。live 副本（`~/.stand/bin/…`）只是部署物：
> 修脚本先修这里、commit，再部署出去；禁止只改 live 副本（否则下次 OS 重启 / 换机就丢，
> 2026-10-25 修复批病根之一）。

## 文件清单

| 权威副本（这里） | live 部署位 | 用途 |
|---|---|---|
| `ops/bin/stand` | `~/.stand/bin/stand` | stand CLI 入口（薄品牌壳）：只管辖 `~/.stand`（6138 缺省）实例 |
| `ops/bin/nebflow` | `~/.nebflow/bin/nebflow` | nebflow CLI 入口（薄品牌壳）：只管辖 `~/.nebflow`（6140 缺省，双生分家批 2026-10-31）实例（2026-10-27 隔离批） |
| `ops/bin/stand-cli-lib.sh` | `~/.stand/bin/` 与 `~/.nebflow/bin/` **各一份** | 两入口的**共享实现库**（隔离契约/守卫/横幅/`restart --detached` 全在此；单一代码路径） |
| `ops/bin/stand-jdk` | `~/.stand/bin/stand-jdk` | pinned JDK（`$STAND_HOME/jdk-21`）自愈 installer（装 / 修 / 体检） |
| `ops/stand-autostart.sh` | `~/.stand/bin/stand-autostart.sh` | 开机自启入口（v2：从 main 树 `sbt run` 起，带 6138 端口守卫；2026-11-03 双根分家批由 `nebflow-autostart.sh` git mv 改名——stand 的自启住 stand 家，旧名留弃用垫片转发） |
| `ops/bin/nebflow-autostart-shim` | `~/.stand/bin/nebflow-autostart.sh` | **旧名弃用垫片**（2026-11-03 双根分家批）：打印弃用提示后 `exec` 转发同目录 `stand-autostart.sh`，参数逐字透传。launchd 现挂 `com.nebflow.gateway` 作业的 ProgramArguments 仍指旧名路径，经垫片继续工作（改 plist 属 launchd 操作，须作者裁定） |
| `ops/stand-restart.sh` | `~/.stand/bin/stand-restart.sh` | 开发实例自重启工具 v4.4（**开发者/编排侧**；v4.4 主路径 `--hot` = 直接热重启：编译预检 + 隔离 canary → 立即重启，跳过四信号/观察窗——断点续跑兜底〔作者令 2026-11-03 17:59〕；`--canary`/`--watch`/`--wait-idle` 守候语义保留；`--force` 语义收敛=等同 `--hot`；2026-11-03 改名批由 `nebflow-restart.sh` git mv 而来，verbatim 入库，改动仍走它自己的版本纪律） |
| `ops/bin/nebflow-restart-shim` | `~/.stand/bin/nebflow-restart.sh` | **旧名弃用垫片**（2026-11-03 改名批）：打印 `nebflow-restart.sh is deprecated — use stand-restart.sh` 后 `exec` 转发同目录 `stand-restart.sh "$@"`，参数逐字透传（与 CLI 改名「老 nebflow 命令留垫片转发」同一手法） |
| `ops/release.sh` | —（不入 live：与仓绑定，从仓内跑） | **发版流水线（工程化 M2）**：`stage` → `approve` → `rollback` / `tag`，显式批准门（见下节） |
| `ops/bin/stand-jar-pull` | —（不入 live：与仓绑定，从仓内跑） | **KAI → Mac jar 流转（KAI 主线迁移批 2026-10-26）**：拉 KAI 出包位最新 jar → SHA 对账 → 原子落位 → 切指针 → start 指针解析验证（`--verify`/`--dry-run` 零触碰预演；用法一页：`ops/stand-jar-pull.md`） |
| `release/install.sh` `release/install.ps1` | release 出包路径 | release 安装器：`stand` 主命令 + `nebflow` legacy 转发垫片（与本目录 CLI 的隔离契约分工见 REBRAND「双命令并存」） |
| `ops/test/stand-lifecycle.test.sh` | —（不入 live） | 守卫的纯 bash 断言测试（沙箱化，零真实 daemon；覆盖 stand+nebflow 两品牌隔离、`restart --dry-run` 假点火、`restart --help` 三面口径、`stand-restart.sh`/`stand-autostart.sh` 弃用垫片的零副作用面） |
| `ops/memsample.sh` | `~/.stand/bin/memsample.sh` | 60s 内存环形采样器（M4，2026-11-04）：宿主端口**从运行实例解析**（`.pid` → `lsof`；不再写死 8080），列追加 `hostPid,hostPort,compressedMB,totalMemMB`（压缩内存此前完全不在任何 RSS 里）。launchd 作业 `com.nebflow.memsample`（StartInterval=60） |
| `ops/com.nebflow.watchdog.plist` | `~/Library/LaunchAgents/com.nebflow.watchdog.plist` | **launchd 作业正源（2026-11-05 运维批，作者裁定「挂 launchd」）**：`com.nebflow.watchdog`，`StartInterval=120`（取脚本自身设计节拍 `nebflow-watchdog.sh` 头注释），`EnvironmentVariables` 带全 `NEBFLOW_WD_PORT=6138` / `NEBFLOW_WD_NF_HOME=/Users/kaiyu/.stand` / `NEBFLOW_WD_LOG_CANDIDATES=<stand.log>:<nebflow.log>`（失聪判别日志候选，运维修复批 ①）。**首装为观察态**（`NEBFLOW_WD_FAIL_THRESHOLD=999999` ⇒ 只记失败行、永不升级 Stage1/Stage2）；开启自动恢复 = 该键改回 `3` 并 `launchctl bootout` + `bootstrap` 重载 |
| `ops/bin/nebflow-watchdog.sh` | `~/.stand/bin/nebflow-watchdog.sh` | **Tier-2 外部监督看门狗 v3（2026-11-05 运维修复批 verbatim 入库——此前是孤儿脚本，门禁覆盖不到）**：健康探针 → 失聪/真死鉴别 → Stage1 优雅重启（`--restart-if-idle`，非 `--force`）→ Stage2 外部 agent 修复（6h 冷却）。v3 修两处生产失配：**①失聪探针**改多日志候选（`NEBFLOW_WD_LOG_CANDIDATES`，取最近 mtime 更新者；全不可读 ⇒ 判「判据不可用」且**禁判 DEAD**）；**②执行顺序**日志哨兵移到健康探针**之后**且只在健康轮跑（宕轮不再先付 find 的账）。三态夹具 `ops/test/watchdog-deaf-probe.test.sh` |
| `ops/bin/nebflow-log-sentinel.sh` | `~/.stand/bin/nebflow-log-sentinel.sh` | **日志失控哨兵 v2（2026-11-05 运维修复批 verbatim 入库——此前是孤儿脚本）**：只读告警腿（判据①噪声型 >10MB 且单行重复、判据②窗口内增长 >5MB），由看门狗调用、自带 30min 节流。v2 收窄扫描面：**尺寸闸** `SENTINEL_SCAN_MIN_MB=1`（<1MB 的文件触发不了任何判据）+ **剪 `history/`**（19,646 目录 / 151,091 文件 / 单文件最大 26KB 的本地历史快照树 = 纯遍历成本），逃生口 `SENTINEL_SCAN_FULL=1` 逐字回到改前全量口径 |
| `ops/test/watchdog-deaf-probe.test.sh` | —（不入 live） | 失聪鉴别三态隔离夹具（2026-11-05 运维修复批，24 断言）：C0 健康 / C1 DEAF(`stand.log` 新) / C2 DEAF(`nebflow.log` 新) / C3 DEAD(无监听) / C4 DEAD(日志陈旧) / C5 判据不可用(禁判 DEAD) / C6 FOREIGN；全沙箱化（夹具端口独立、`CLAUDE_BIN=/usr/bin/false` 挡死真 claude），收尾断言真实 6138 监听 pid 前后一致 |
| `src/main/resources/nebflow-watchdog.win.ps1` | `<安装目录>\nebflow-watchdog.win.ps1`（`stand autostart enable` 从 jar 资源写出到 launcher 旁） | **Windows Tier-2 守护巡检（宿主保护第一期 2026-12-02，guard 支）**：v3 语义的 Windows 形态（五态鉴别/限速/冷却/暂停旗标；start-only 宁漏勿杀——见「宿主保护第一期落地记录」段）。登记任务 `NebflowGuard`（非提权）由 `stand autostart enable` 同装、`disable` 同卸 |
| `ops/test/release-pipeline.test.sh` | —（不入 live） | release.sh 的纯 bash 断言测试（沙箱化：假构建/假冒烟/假 java + fixture git 仓） |
| `ops/stand-restart-os.sh` | `~/.stand/bin/stand-restart-os.sh` | **`stand-restart.sh` 的 OS adapter（POSIX/macOS，2026-11-28 跨平台复用批）**：只承载平台原语（端口→pid / 进程表 / 信号 / 脱离启动 / mtime），逐字取自 v4.6 脚本原实现；编排与护栏仍在 `stand-restart.sh`，本件不含判定。契约（两侧必须同函数集）见该文件头 |
| `ops/stand-restart-os.win.sh` | `%USERPROFILE%\.stand\bin\stand-restart-os.win.sh` | **同上，Windows 实现**：netstat/Toolhelp 进程原语 + 无 fork/setsid 的启动器；与 POSIX 侧的六条实测差异（无 lsof、`kill` 只认自家 pid、无收养语义、读不到别的进程 cwd、无 SIGTERM、GNU stat）逐条写在该文件头 |
| `ops/stand-restart-winproc.py` | 同目录 | Windows 进程原语 helper（ctypes Toolhelp + OpenProcess/TerminateProcess + CreateProcess）——`stand-restart-os.win.sh` 的外部进程层，只回答事实、不做重启判定 |
| `ops/test/restart-hot-portable.test.py` | —（不入 live） | **同命令入口的隔离端到端验收**（2026-11-28）：驱动真的 `ops/stand-restart.sh --hot`，只把 sbt/实例换成夹具；用例 ok / bad-compile / abort-window / abort-window-bad / detach，两侧（macOS、Windows）都可跑 |

## 本机构建预算（**不在本仓** · 指针）

sbt 重活串行闸 + 默认堆帽**属本机设置层**（作者裁定 2026-11-04 14:31：「本机的构建预算跟我们
产品是无关的，它应该是我们本机的一个设置，跟我们 stand 应该是隔离的，不影响 stand」）。
实现、自测、配置都不在本仓：

- 权威副本 `~/.local/share/nebflow-local/bin/sbt-gate`，自测 `…/bin/sbt-gate.test.sh`，装/卸 `…/bin/local-install.sh`
- 配置 `~/.config/nebflow/local-budget.conf`（默认堆帽 `-Xmx1500m`、等锁超时 900s，逃生口 `SBT_GATE=off`）
- 部署位 `~/.stand/bin/sbt` → symlink 到上者（PATH 首位，遮蔽 `/opt/homebrew/bin/sbt`）
- 边界判据与正反例：`~/.local/share/nebflow-local/README.md`

本仓**不持有**该实现、不检测、不假设它存在。产品侧只有**只读消费方**：
`ops/stand-restart.sh` 起 sbt 时「垫片存在就用它、不存在就用系统 `sbt`」，两条腿都正常工作。

## 部署（Mac 侧）

```bash
REPO="/Users/kaiyu/Claude code/Stand"        # 或任意 stand 仓 checkout
# stand 根: 入口 + 库 + JDK 体检（PATH 垫片已退役——2026-11-03 作者令，见下节）
cp "$REPO/ops/bin/stand"       ~/.stand/bin/stand       && chmod +x ~/.stand/bin/stand
cp "$REPO/ops/bin/stand-cli-lib.sh" ~/.stand/bin/stand-cli-lib.sh
cp "$REPO/ops/bin/stand-jdk"   ~/.stand/bin/stand-jdk   && chmod +x ~/.stand/bin/stand-jdk
cp "$REPO/ops/stand-autostart.sh" ~/.stand/bin/stand-autostart.sh && chmod +x ~/.stand/bin/stand-autostart.sh
cp "$REPO/ops/bin/nebflow-autostart-shim" ~/.stand/bin/nebflow-autostart.sh && chmod +x ~/.stand/bin/nebflow-autostart.sh
# 开发实例自重启工具（2026-11-03 改名批）+ 旧名弃用垫片
cp "$REPO/ops/stand-restart.sh"  ~/.stand/bin/stand-restart.sh  && chmod +x ~/.stand/bin/stand-restart.sh
cp "$REPO/ops/bin/nebflow-restart-shim" ~/.stand/bin/nebflow-restart.sh && chmod +x ~/.stand/bin/nebflow-restart.sh
# 开发重启工具的两个 helper（2026-11-03 双根分家批由 nebflow-* 改名；live 专属件，
# 仓内无权威副本——与 stand-restart.sh 同目录部署）
#   ~/.stand/bin/stand-setsid-exec.py / ~/.stand/bin/stand-daemonize.py（chmod +x）
# nebflow 根 (9.19 自有根): 真入口 + 库
cp "$REPO/ops/bin/nebflow"     ~/.nebflow/bin/nebflow   && chmod +x ~/.nebflow/bin/nebflow
cp "$REPO/ops/bin/stand-cli-lib.sh" ~/.nebflow/bin/stand-cli-lib.sh
# 内存即时缓解批（2026-11-04）: 内存采样器（权威副本 = 仓内）
# 注: 同批的 sbt 全局闸垫片**已外置到本机设置层**（2026-11-04 剥离批，见上节「本机构建预算」），
#     本仓不再持有它，部署本目录时也无需安装它——缺它是正常状态。
cp "$REPO/ops/memsample.sh"    ~/.stand/bin/memsample.sh && chmod +x ~/.stand/bin/memsample.sh
bash ~/.stand/bin/stand-jdk check        # pinned JDK 体检
bash "$REPO/ops/test/stand-lifecycle.test.sh"   # 回归：全绿再部署
```

**品牌隔离契约（2026-10-27 作者令）**：`stand` 只动 `~/.stand`（端口 `--port > STAND_GATEWAY_PORT > 6138`），
`nebflow` 只动 `~/.nebflow`（`--port > NEBFLOW_GATEWAY_PORT > 6140`；分家批后引擎侧解析链同为 --port > env > config "port" > 品牌缺省）——互不拉起、互不探活、互不误杀；
home/端口/JDK 覆写 env 各只认自家变量，stop 双探针（自家端口 ∪ 自家 `.pid`）+ 身份门按品牌收窄。
**PATH 与双根（2026-11-03 作者令，替代旧「不编辑用户 shell rc」口径）**：`~/.zshrc` 同时收两个根——
`~/.stand/bin`（stand 命令）与 `~/.nebflow/bin`（nebflow 命令）；两目录互不放对方文件。
原 PATH 垫片 `~/.stand/bin/nebflow`（转投 `~/.nebflow/bin/nebflow`）同批退役删除，
删除时 sha256 = `6df461b3c714b94d710822dbd6beddd90804e35d24fcbe234a4a8815bbc79e2d`（留档，文件已不存在）。

> **2026-11-03 作者令（双根分家）**：nebflow 命令住自己的家（`~/.nebflow/bin` 进 PATH），
> stand 家里不再放 nebflow 任何文件。

改 live 前先备份（沿用该目录既有 `.bak-YYYYMMDD` 惯例）：

```bash
cp ~/.stand/bin/stand ~/.stand/bin/stand.bak-$(date +%Y%m%d-%H%M%S)
```

## sbt 常驻 server（`sbt --client`）—— 条件性建议 · **默认不启用**（2026-11-04 复核批）

> **归属**：本主题属「本机构建预算」（见上节指针）。**实现与配置在 `~/.local/share/nebflow-local/`**，
> 本节只留**复核记录与判定**（读数、机制坑、重启判据），供将来条件变化时直接复用；
> 采集器 `~/.local/share/nebflow-local/bin/sbt-server-bench.sh`。
>
> **结论：本机（16GB / swap 已用 61%）实测净负，默认维持现状（每次冷启）。本节是条件性建议，
> 不是推荐配置**。什么时候再考虑启用，见本节末「重启判据」。

### 机制（先钉三条会被踩的物理事实）

1. **server 按「构建根」注册与寻址**：每个构建根自己一份 `<build>/project/target/active.json`
   指向 `~/.sbt/1.0/server/<hash>/sock`。**两个 worktree = 两个 server**，不是「6 个 worktree
   共享一个编译进程」。能共享的只有「同一 worktree 内的多次调用」。
2. **常驻 server 必须用「真 sbt」启动，不能经闸垫片** `~/.stand/bin/sbt`：闸会把重活锁
   （`~/.stand/run/sbt.lock`）交给它 exec 的真 sbt 子进程，而 server 常驻不退 ⇒ **锁被永久占用**，
   全机器下一次编译就卡在 waiting（本批复核时实测踩到，闸日志见 `waiting for …sbt.lock`）。
   正确起法是绕开垫片直接用 `/opt/homebrew/bin/sbt`（或 `SBT_GATE=off`）。
3. `sbt --client` 需要 sbtn 原生客户端（`~/.cache/sbt/boot/sbtn/<版本>/sbtn`），首次使用会联网
   下载；离线或代理不可用时 `--client` 整条路不可用，只能冷启。

### 手工启用（不需要任何新代码）

```bash
WT=/path/to/worktree
# 起常驻 server（绕开闸垫片；堆帽沿用闸口径 1500m）
( cd "$WT" && nohup bash -c "exec sleep infinity | exec env SBT_OPTS='-Xmx1500m' /opt/homebrew/bin/sbt" \
      >/tmp/sbt-server.log 2>&1 & )
# 之后同一个 worktree 内的调用走热 server（~0.6s 往返，而不是每次约 5s 冷启）
( cd "$WT" && /opt/homebrew/bin/sbt --client compile )
# 关掉（内存立刻回吐；不关就一直常驻）
( cd "$WT" && /opt/homebrew/bin/sbt --client shutdown )
```

闸的并发=1 语义不受影响的前提是：**走 server 的调用必须仍受闸串行**。手工上面这套是**绕过闸**的
（`--client` 不经垫片），多会话并发时会出现「server 在编译 + 另一个会话的闸调用也在编译」，
即闸的并发=1 失效——这也是本批**没有把它接进闸**的原因之一（接线版需要闸翻译命令 + 超时旁路，
设计见知识文档，未落地）。

### 实测读数（2026-11-04 14:2x，本机 16GB / 12 核 / JDK23 / sbt 1.10.10）

| 场景 | 现状（每次冷启） | 常驻 server | 备注 |
|---|---|---|---|
| 同 worktree 重复调用（目标已热） | **6.7 / 4.9 / 5.1 s**（mean 5.6s） | **1.6 s（首连）/ 0.6 / 0.6 s** | 收益 ≈ **4.5–5 s/次**，即这类短调用快 ~8 倍 |
| 新 worktree 首次调用（全量编译 741 源） | 98.7 / 84.0 / 88.5 s | server 帮不上（编译时间一分不省）；聚合形态下首次触达反而 **+3~4 s** | 收益在这一类为 **0** |
| 常驻内存（每构建根一个 server） | 调用结束即退出，常驻 **0** | 空闲 **369 MB** → 编译后 **617–636 MB** | 6 个活跃 worktree ⇒ **2.2–3.8 GB 常驻** |
| server 冷启动（单构建根） | — | **4.0 s**（boot → ready） | 聚合多构建根形态：**3 个构建根 116.6 s** |
| 聚合形态（一个 JVM 承载多构建根，`RootProject`） | — | 3 构建根空闲 **587 MB**、每构建根首触达 **8.4–9.5 s**、重复 0.6–0.9 s | 见下节，**不建议** |

按闸日志真实流量折算（本机今日 n=68 次调用、median 11 s、≤15 s 短调用占 59%、总墙钟 3 429 s）：
全量命中热 server 约省 **240 s ≈ 7%** 的 sbt 墙钟，换成「每次调用省 4.5 s × 短调用次数」也是同一量级。
**7% 的墙钟换 2.2–3.8 GB 常驻**，在本机（swap 2519/4096 MB = 61%、压缩内存约 4.2 GB、load1 12）是净负——
这正是 M1 闸当初要压的同一类内存压力。

### 跨 worktree 共享（聚合形态）：技术可行，但**不建议**

`RootProject(file("<worktree>"))` 聚合可以把多个构建根装进**同一个 JVM**，各自加载自己的
`project/` 定义、各自写自己的 `target/`（实测见知识文档 §4），因此「物理上不可能共享」要修正为
「sbt server 原生不支持跨根，但可用聚合 build 绕过」。不采用的理由是实测出来的：

- **冷启 116.6 s**（3 个构建根），每多一个活跃 worktree 都要付这份加载成本；
- 每构建根**首次触达 8.4–9.5 s**，比冷启（5–6.7 s）更慢；
- 对 build 定义有硬要求：`build.sbt` 里任何 **CWD 相对路径**（本仓 `IO.read(file("VERSION"))`）
  在聚合根下会 `FileNotFoundException`，必须在聚合根摆副本（实测踩到并绕过）；
- 注册表一变就要 `reload` 或重建 server，新 worktree 频繁出现的场景下抖动明显。

### 复测方法（数字变了先复测再决定）

```bash
# 采集器在本机设置层（与本机预算同属一处，不进产品仓）
BENCH=~/.local/share/nebflow-local/bin/sbt-server-bench.sh
bash "$BENCH" baseline-3wt -- /tmp/wt1 "compile" -- /tmp/wt2 "compile"
# 输出 /tmp/sbt-server-bench/<label>.log（原始输出）与 .summary.tsv（wall/sbtRssMB/allRssMB/gateWait/rc）
```

### 重启判据（满足任一条再谈启用）

- 机器内存 ≥ 32 GB，或 `sysctl vm.swapusage` 的 used 长期 < 20%；
- 或 sbt 调用量级再上一个数量级（例如常驻 > 200 次/小时），使 4.5 s/次 × N 的绝对收益压过常驻成本；
- 或将来 sbt 2.x 提供原生多构建根 server（届时「每 worktree 一个 400–600 MB」这条成本项消失）。

## 2026-10-25 修复批（双病）

**病1 · 双启动无守卫**（病历：`stand start` ×2 → 双 daemon 86244/86479，第二个
strictBoot 崩溃 `SessionStore.scala:376 → Main.scala:237`；随后 `stand stop` 报
not running —— pid 记账失配）：

- `start`：探端口（`lsof -ti tcp:$PORT -sTCP:LISTEN`，与 autostart v2 同源守卫）。
  已有 stand listener → `stand is already running (pid X)` **exit 0**，不进 JVM。
  端口被外姓进程占 → 拒启 exit 1（镜像应用侧 `ForeignOccupant`）。
- 端口一致性：守卫把探的端口钉进子进程 env（`STAND_GATEWAY_PORT` +
  `NEBFLOW_GATEWAY_PORT`）。引擎默认口自端口对调落地批（2026-10-25）起 = 6138
  （`Defaults.GatewayPort` 单一来源），env 注入保留为双保险——裸 jar、旧版本
  jar 与 ops 脚本间任何一环不对齐时守卫仍成立。
  优先级与 `GatewayConfig`/`paths.scala` 对齐：`--port` > `STAND_GATEWAY_PORT` >
  `NEBFLOW_GATEWAY_PORT` > 6138。
- `stop`：**双探针**（lsof listener + `$STAND_HOME/.pid` 文件并集）→ 身份门
  （cmdline 须含 `stand-assembly` / `nebflow` / `sbt`，`--force` 跳过）→
  TERM → ≤10s 宽限 → KILL → 清陈年 pid 记账。双空（真没在跑）→
  `stand is not running` exit 0（幂等，与应用侧 `StopOutcome.NotRunning` 同语义）。
  `--tree`（sbt 链止损）仍透传给应用侧 `ProcessManager`。
- 非生命周期子命令（version/status/…）零改动直透。
- **守卫面在 JDK 门之前**（2026-10-25 横幅批顺带强化）：already-running / stop /
  not-running 面零 JVM 依赖——java 全坏也能 `stop` 真停、也能识别已启动，
  这些面也不再先吃 JDK WARN 噪声。

**Brand banner**:

- All CLI logos use the installer's official `stand-horizontal` lockup (symbol +
  wordmark), not a standalone S. `scripts/render-install-banner.py` generates the
  installer artwork and the shared JVM resource
  `src/main/resources/brand/stand-terminal-banner.properties` from the same vector
  assets. There are no A/B/C variants; `STAND_BANNER` and `STAND_BANNER_COLS` are
  ignored.
- The shell launcher prints no banner. Runtime `Splash.printBanner()` renders it
  after the startup port gate allows daemon or foreground startup; already-running,
  refused-start and stop paths do not print it. The interactive CLI uses the same
  renderer. URL/PID output follows the startup banner.
- Rendering requires terminal stdout. Non-TTY/pipe output, `--quiet`, `--json`, and
  any nonempty `CI` value suppress the startup banner. `COLUMNS` overrides detected
  terminal width (fallback 80); below 74 columns the runtime prints plain `Stand`
  instead of artwork.
- `STAND_BANNER_IMAGE` selects `auto` (default), `osc`/`iterm`, `sixel`/`wt`, or
  `off`/`0`/`no`. `auto` detects supported image terminals, otherwise using text
  artwork; `yes`/`1`/`on` also select auto. Disabling images preserves text artwork.
- `STAND_BANNER_THEME=dark|light` overrides automatic theme detection from
  `COLORFGBG` (default dark). `STAND_UI_LEVEL=0|1|2|3` selects plain ASCII, ANSI,
  256-color, or truecolor text artwork; otherwise the level follows `TERM` and
  `COLORTERM`. Nonempty `NO_COLOR` or `TERM=dumb` forces uncolored ASCII artwork
  and disables images, without suppressing an interactive banner.
- `NEBFLOW_BANNER_IMAGE`, `NEBFLOW_BANNER_THEME`, and `NEBFLOW_UI_LEVEL` are runtime
  aliases; the corresponding `STAND_*` setting takes precedence.

**病2 · pinned JDK 缺失路径**（合同：作者令 2026-09-21「缺了不得静默降级」）：

- launcher 缺 `$STAND_HOME/jdk-21/bin/java` 时：**WARN 不静默**，回落 PATH java
  （仍受 Java≥21 版本门约束，exit 11 拒旧 JVM），但修复指引改为可执行动作：
  `bash ~/.stand/bin/stand-jdk install`（或仓内 `ops/bin/stand-jdk install`）。
- `stand-jdk install` 路线（无 sudo，不动系统 JVM）：brew `openjdk@21` →
  symlink `$STAND_HOME/jdk-21` → keg home；Linux 走包管理器；兜底 Adoptium
  Temurin 21 tarball 直落 `$STAND_HOME`。
- `STAND_JAVA_BIN` env：显式钉死 java（测试沙箱 / ops 逃生门），设置则跳过 pinned 探测。
- 路径全部 `STAND_HOME` 感知（`STAND_HOME` > `NEBFLOW_HOME` > `~/.stand`，
  与 `shared/paths.scala` dataRoot 同优先级）——数据根迁移不破 launcher。

## 发版流水线（工程化 M2 · `ops/release.sh`）

一条命令流水线 + 显式批准门（发布纪律红线：staged 自动化、**晋级必须作者逐次显式批准**）。
对齐 `scripts/boot-smoke.sh`（M1）契约：stage/approve 都吃它的 exit code 与
`BOOT-SMOKE: PASS/FAIL` 结论行作闸。

```bash
bash ops/release.sh stage     # 预检(main 干净/origin 齐平——不阻塞但列漂移) → sbt assembly
                              # → boot-smoke(FAIL 即中止, 零候选) → 装 versions/<v>/ + staged-release.json
bash ops/release.sh approve   # 作者逐次批准唯一入口: 对 staged jar 再跑一次 boot-smoke 探针
                              # (FAIL = 拒晋级, 指针不动) → 原子切 current-version/previous-version → 打印回退指令
bash ops/release.sh rollback  # 指针回退上一版(staged-release.json 记 previous), 幂等
bash ops/release.sh tag       # 只在 approve 之后; tag 名 == VERSION@approved commit == jar 内 runtime version
                              # 三方对账, 不匹配即拒(10-24 死 tag 教训的机械卡点); 永不 push
bash ops/release.sh status    # 只读: 指针 / previous / staged 状态
```

- 发布根 = `~/.stand/bin`（`--root`/`STAND_RELEASE_ROOT` 可沙箱化），即
  `ops/bin/stand` 的 POINTER-SELECT 读的同一布局：`current-version` +
  `previous-version` + `versions/<v>/stand-assembly-<v>.jar` + `staged-release.json`。
- **换手只写文件**：approve/rollback 零信号——重启交给 `bin/stand`
  （already-running 守卫），本脚本绝不触碰在产进程 / 6138。
- 版本包不可变：`versions/<v>` 已存在即拒（要发请 bump VERSION）。
- 可测接缝（env）：`STAND_RELEASE_ROOT` / `STAND_RELEASE_REPO` /
  `STAND_RELEASE_BUILD_CMD` / `STAND_RELEASE_SMOKE_CMD` / `STAND_RELEASE_JAVA_BIN`。
- 完整证据链见 `reports/20261025_142200_release-pipeline-m2__delegate-nebflow-187d2ff9/REPORT.md`。

## KAI 主线构建约定（2026-10-26 正式切换 · 作者令 00:55「把STAND的开发转移到Kai上去」）

- **切换事实**：引擎构建主线自本批起 = **KAI**（`C:\Users\Kai\stand`，ssh alias `kai`，git-bash）；
  Mac 本地 sbt 构建**退役**，仅作 KAI 不可用（Tailscale 断 / 机器关）时的紧急兜底。
  迁移基线 `38b81eb4f`（2026-10-26 凌晨，含回执去重修复批）。
- **首替事实与更正**（2026-10-26 01:03→01:07）：delegate 首次真替换误用 release 版名
  `2026.10.21-beta.2` 落位，把 Mac 侧原发布包挤进 `.bak`；revival 后当批更正——
  原发布包字节级还原（SHA256 `502fcf04…`，runtime 探针复核）→ dev 版名重建重拉。
  现行指针：`current-version = 2026.10.26-dev.38b81eb4f`（KAI @`38b81eb4f` 出包，
  SHA256 `fa94a929…`，jar 内 runtime == 指针名一致），`previous-version = 2026.10.21-beta.2`。
  详见 `reports/20261026_010800_kai-migration-phase2/REPORT.md` §3。
- **版本名纪律**（首替事故后写死）：KAI 日常出包**构建时覆写**仓 VERSION 为 dev 版名
  `YYYY.MM.DD-dev.<main HEAD 短sha>`（sbt 启动时读 VERSION，jar 文件名与 jar 内 runtime
  version 一并生效；**打包完立即还原**，tree 保持干净）。dev 构建**不得挂 release 版名**——
  release 名包在 Mac 侧不可变（`ops/release.sh` 口径），错挂会被 `stand-jar-pull`
  落进 release 版本目录、把原发布包挤去 `.bak`（即上面首替事故）。
- **日常流（引擎构建三步，顺序固定）**：
  1. **bundle 同步**（Mac → KAI）：Mac 读当前 main HEAD →
     `git bundle create /tmp/kai-sync.bundle <KAI当前HEAD>..main`（薄包）→
     `scp` 到 KAI（如 `kai:C:/Users/Kai/kai-phase2/`）→ KAI 侧
     `git fetch <bundle> main && git merge --ff-only FETCH_HEAD`，完事 `git status` 核干净。
     （SSH 直 push 在 Windows 非交互 PATH 下不可用，bundle 通道是唯一约定通道——
     见 `reports/20261026_002700_kai-migration-phase1/REPORT.md` §2。）
  2. **KAI 出包**：KAI 仓跑 `sbt -batch compile [快验面 testOnly] assembly`
     （前台 + 心跳落盘纪律；testOnly 红会 fail-fast 短路 assembly，assembly 单独补跑——两段各有日志落
     `/c/Users/Kai/kai-phase2/` 惯例位）。固定出包位 =
     `C:/Users/Kai/stand/target/scala-3.5.2/stand-assembly-<VERSION>.jar`（版名=仓 VERSION 文件）。
  3. **Mac 拉取替换**：仓内 `ops/bin/stand-jar-pull`（certutil↔shasum SHA256 双端对账 →
     `.part` 原子落位 → 旧包 `.bak-时间戳` 备份 → `current-version` 指针原子切换 →
     `stand start` 指针解析只读复演）。新包**下次 stop/start 生效**；
     脚本绝不触碰在产 daemon / 6138。用法一页：`ops/stand-jar-pull.md`。
- **测试电池约定**：白天全量电池在 **KAI** 跑（批名 `test7`，对照 2026-10-26 凌晨基线：
  phase-1 18:24 终验账 Total 1365/Failed 157 @`4c866d61d` + phase-2 快验族读数 @`38b81eb4f`，
  见 `reports/20261026_*_kai-migration-phase2/REPORT.md`）；Mac 侧不再跑全量电池。
  快验固定面：`ImageGenSpec` + agent 三锚（`RootSixBaseToolsSpec`/`FriendsSealSpec`/`Phase2dToolRefactorSpec`）
  + `PerceptionCoreSpec`（末者 KAI 上有 4 稳定红，Windows 环境差定因候选见 phase-2 报告，非合并回归判读）。
- **Mac 本地构建（紧急兜底）**：仅 KAI 不可用时走 `ops/release.sh stage` 老路；恢复后回到三步主线流。

## 内建分离式重启/两阶段更新（台账 #916 · 2026-10-26）

引擎内建（`nebflow.cli.DetachedApply`），设计件：`~/.stand/projects/stand/.stand/docs/design/detached-apply-restart-update-spec__20261026_000000.zh-CN.md`（文档库落位 = 项目注册目录 `.stand/docs/`，不在仓库 `docs/`，见「文档落位」条）。

**`stand restart` 三条腿（作者裁定 2026-11-03 07:45：restart 的 CLI 从用户角度设计，用户不用编译版 stand）**

| 腿 | 命令 | 适用场景 | 依赖 |
|---|---|---|---|
| 用户面（默认） | `stand restart`（= `--jar-apply`） | 装了官网发布版的终端用户：热重启当前已装版本 | 引擎活着才能注册 OS 作业（需可用 java） |
| 自救面 | `stand restart --detached` / `--dry-run` | 引擎挂死、jar 面注册不了时 | **零 JVM 依赖**，只要 shell 能跑 |
| 开发面 | `~/.stand/bin/stand-restart.sh`（**不进 bare 路径、CLI 不暴露开发旗标**） | 本机有源码树、在跑开发实例 | sbt + canary 端口，属开发者/编排侧工具 |

`stand restart --help` 即按此三段渲染（用户面刻意不出现 sbt/编译/canary 字样；用户面文字：
`ops/bin/stand-cli-lib.sh` 的 `stand_restart_help`）。开发面工具 2026-11-03 由
`nebflow-restart.sh` 改名 `stand-restart.sh`，旧名保留为弃用垫片转发（见部署表）。

- **`stand restart`（默认 detached）**：CLI 只向 OS 注册一次性 apply 作业
  （macOS = launchd agent bootstrap+kickstart；Windows = schtasks 固定名任务
  `/Create /F` + `/Run`）后立即返回——stop→start→健康闸由 **OS 托管的作业**执行，
  任何调用形态（ssh/console/引擎树内）注册后即可死，绝不落在垂死进程树里
  （2026-10-26 12:06 Mac 事故的直接修法）。`--inline` = 旧同步面。
  日志：`<dataRoot>/logs/apply-restart.log`；状态相：`<dataRoot>/apply/state.json`。
- **`stand update --from <jar>`（两阶段）**：Phase1 stage+verify（sha256、`.part`
  原子落位、版本目录不可变：同版同 sha 幂等命中、异 sha 拒绝；不碰指针不碰引擎）
  → Phase2 指针晋升 + 注册 detached apply（健康闸含版本断言，失败自动回滚旧版）。
  `--stage-only` = 只做 Phase1。裸 `stand update`/`--beta`/`--device` 行为不变。
- **选取面**：launcher 目录含 `current-version` = 指针布局（Mac 生产）；否则
  winsort 扁平（KAI `AppData\Local\stand` 现状，最大版本胜）。中断安全锚：
  指针原子写 / 包只经同卷 ATOMIC_MOVE 进选取面——任何时刻断电，重启后非旧版
  可用即新版可用。
- **引擎 boot 对账**：发现上一 apply 死在中途 → WARN + state 记 `interrupted`，
  只留证据不自作主张。

**用户面语义（作者裁定 2026-11-03 07:45）**：`stand restart` 只重跑当前已安装的版本，
不涉及编译与 staging——用户装的官网发布版没有源码树，sbt 编译预检对他们不适用。
失败语义按引擎实况（`DetachedApply` 渲染脚本 `do_apply`，`src/main/scala/nebflow/cli/DetachedApply.scala:512-540`）：
restart 失败 = `phase=failed` + 写因留证（stop 腿失败 rc=3 / start 健康闸失败 rc=4），
**服务保持停止**；**只有 `stand update` 才有回滚腿**（切回旧指针并起回旧版）。
`--jar-apply` = 同一用户面的显式具名（与 bare 同路径，落 `RestartCommand.runDetached`），
供脚本化调用自证意图；与 `--detached`/`--dry-run` 互斥（rc=2）。

### CLI 零 JVM detached 面（`restart --detached` / `--dry-run`，2026-10-27 批）

与上节 jar 面**互补不冲突**（设计件：`~/.stand/projects/stand/.stand/docs/design/cli-isolation-and-detached-restart-spec__20261027_000000.zh-CN.md`）：

- `stand restart --detached`：CLI 层双 fork 孤儿化点火器（过继 launchd，ppid=1）
  + 点火前自检 ppid=1（不达标 ABORT rc=3，引擎分毫未动）+ stop 腿（launcher
  硬化 stop 同语义）→ 端口空闲闸 → `exec java -jar … start`。全程日志
  `<dataRoot>/logs/restart-detached-*.log`。**零 JVM 依赖**：JDK 坏/缺也能点火
  （jar 面注册作业需要 java 可用）。防双点火：`<dataRoot>/.restart-detached.pid`
  （活点火器在飞 ⇒ 拒绝；陈年记账 ⇒ WARN 覆写）。
- `stand restart --dry-run`（隐含 detached）：**假点火** —— 只写「自身 ppid +
  引擎树可达探针（双探针 pids、signal 权限、点火器祖先链、引擎是否在链内）」
  进日志，不停不启。验证判据：日志见 `ppid=1 OK` 且 `engine pid in igniter
  ancestor chain: NO` ⇒ 树杀不可达，机制成立。
- bare `stand restart`（含 `run --inline --force/--tree`）**逐字透传 jar 面**，
  #916 语义零改动。`nebflow restart --detached/--dry-run` 同代码路径
  （9.19 jar 无 restart 命令，bare 报错 rc=2 并指路 detached 面）。
- **三腿关系（2026-11-03 裁定批）**：jar 面（用户面）要求引擎活着才能注册 OS 作业；
  `--detached`/`--dry-run` 是引擎挂死时**用户唯一的自救腿**（零 JVM），因此帮助文本里
  排在用户面之后、开发面之前。`stand-restart.sh`（原 `nebflow-restart.sh`）是**第四个面**：
  开发护栏工具（编译预检 + canary + 四信号 + 观察窗），CLI **刻意不接进 bare 路径**，
  只在帮助的「开发面」段与本节指路。

## 测试

```bash
bash ops/test/stand-lifecycle.test.sh
bash ops/test/release-pipeline.test.sh        # 89 断言全绿; RELEASE_TEST_REAL_SMOKE=1 追加真冒烟用例
```

纯 bash 断言（无 bats 依赖），沙箱化：假 java（`STAND_JAVA_BIN`）+ 假 jar +
随机空闲端口 + C 编译的标记监听器（macOS ps 只认真实可执行路径，`exec -a` 假
argv[0] 对 .app 二进制无效——测试基建里踩过的坑）。覆盖：start 命中/外姓拒启/
未命中放行（子命令与端口 env 钉一致）、stop 双探针命中/失配态（pid 腿）/双空幂等/
身份门拒杀/`--force`/`--tree` 透传、Java 版本门 rc=11、passthrough。

**改名批 2026-11-03**（作者令 2026-10-29「这个脚本是不是也改改名为stand了」+ 裁定 2026-11-03 07:45
「restart 的 CLI 从用户角度设计」）新增断言：弃用垫片 `nebflow-restart.sh` 打印弃用提示并逐字
转发（含未知旗标透传、正文缺失时 rc=66 指路）；`stand restart --dry-run` 与
`stand-restart.sh --check` **双零终止**实证（活监听器前后仍在、零 java exec、不留 watchdog
暂停标志）；`stand restart --help` 三面齐全且**用户面段落不含 sbt/canary 字样**；
`--jar-apply` 透传与 `--detached/--dry-run` 互斥。

**双实例并存批 2026-10-30**（作者令「和 nebflow 隔离，同时可用」）在此基础上新增：
默认值解析断言（`stand`→`~/.stand`+6138、`nebflow`→`~/.nebflow`+6140，经隐藏探针
`__brand-defaults`，零 JVM）；start 撞**对家品牌实例**占口时 rc=1、报错点名「另一实例」
（含其默认家/口与共存提示）。引擎侧对账 spec 见 `src/test/scala/nebflow/cli/CliBrandDefaultsSpec.scala` 等。

## 故障恢复批 2026-11-05（`stand-restart.sh` v4.6：重启脚本把实例弄死后没起来）

**事故**：2026-11-04 23:29 作者令热重启，脚本走完 编译预检 / canary / 杀旧实例 / 端口排空，
**在「起新腿」那一行崩掉**，实例从 23:30 躺到次日 08:17 作者手动拉起（**8h45m**）。
现场 `~/.stand/logs/restart-detach-20261104-232943-25813.log` 末行：
`stand-restart.sh: line 834: PORT<乱码>: unbound variable`。

**双重根因**：

1. *直接*：macOS 自带 **bash 3.2.57**（`/bin/bash`，不是 brew 5.x）+ 脚本顶部 `set -u`。
   `$PORT` 后面紧贴全角「（」时，3.2 把「（」的 UTF-8 首字节并进变量名，去查 `PORT<byte>`，
   未定义 ⇒ 终止。最小复现（`bash -uc`，不碰实例）：
   `PORT=6138; echo "x $PORT（日志 y"` ⇒ `PORT<byte>: unbound variable`；改成 `${PORT}` ⇒ 正常。
2. *结构*（更要紧）：「杀」与「起」之间无兜底，且各终态行都写在杀之前的分支里
   ⇒ 杀之后任何意外终止都只留一行 unbound，日志里没有「已停未起」的交代。

**修法**（v4.6）：① 全脚本同类（`$VAR` 紧贴非 ASCII 字节）一律 `${VAR}`，可执行代码命中数 0；
② `LEG_WINDOW` 窗口（旧树进程表验证消亡 → 新腿 spawn 完成）内任何原因的退出都走 EXIT trap →
`abort_guard` 复用唯一 spawn 点 `start_new_leg` 尝试拉起（幂等：已有 pid/监听者则不起第二个）+
写 `~/.stand/logs/restart-abort-<ts>.marker`（崩溃行号 / `$?` / 时间 / 实例实测在跑与否）+
终态行明写「已停未起」。**结论只认实测**（端口探针），不认 spawn 返回码。

**演练**（假 pid / 假端口 / 沙箱 `STAND_HOME`，绝不碰真实例）：

```bash
bash ops/test/restart-abort-guard.test.sh                    # 仓内权威副本
bash ops/test/restart-abort-guard.test.sh ~/.stand/bin/stand-restart.sh   # 已部署 live 副本
# 26 断言全绿；含 T4 回归扫描（同类命中数必须 0）
```

**T4 扫描面（2026-11-05 小修批扩展）**：T4 不再只扫「被测脚本」一个文件，口径为**全仓 shell
脚本** —— `git ls-files '*.sh'`（排除 `reports-evidence/` 纯过程证据树）+ 无后缀但首行是
sh/bash/zsh shebang 的入库脚本（`ops/bin/*`、`tools/*`、`scripts/nebflow-bin/*`），本机实测
72 个文件。扩展前口径（单文件）命中 0，扩展后**一次就照出 3 处真缺陷**（`scripts/coldstart.sh`
2 处、`scripts/sandbox-poc/60-qa-container-e2e.sh` 1 处），已同批修为 `${VAR}`；扩展后读数
= 0 命中（唯一豁免是本测试脚本里的「改前形态」复现样本，靠行内 `T4-EXEMPT(<理由>)` 标注，
不接受整文件豁免）。同类缺陷已扫清：三处 + 孤儿 live 脚本 `~/.stand/bin/coldstart-8080.sh`
（5 处，仅 live 侧修复 —— **该脚本无仓内正源，属孤儿脚本**，仓内任何门禁都覆盖不到它）。
注意 `bash -n` 对这类缺陷恒为 0（语法合法，只在运行期展开时崩），静态扫描是唯一机械拦口。

**同批查清（未改行为）**：Tier-2 外部看门狗 `~/.stand/bin/nebflow-watchdog.sh` 整晚没动作，
根因是**没有任何调度器在跑它**——`~/Library/LaunchAgents`、`/Library/LaunchAgents`、
`/Library/LaunchDaemons` 均无对应 plist，`launchctl list | grep -iE "stand|nebflow|watchdog"`
无该作业，`crontab -l` 为空；其自身日志 `~/.stand/logs/watchdog.log` **最后一条是
2026-10-05 15:16:50**（Stage1 成功恢复），此后 31 天零写入。不是 `watchdog-paused` 残留在作祟
（两处旗标均不存在，且 11-04 崩溃日志末行证明 restart 的 EXIT trap 已删除旗标）。
`~/.stand/logs/watchdog/` 下的 `stuck-detected` 事件属**进程内** TaskStuckWatcher，
按设计只管「agent 楔死但 HTTP 正常」，与「进程已死」正交，不可能救这次。
详见 vault 报告 `restart-script-abort-and-watchdog-gap__*.md`。

**调度已恢复（2026-11-05 运维批，作者裁定「挂 launchd」）**：plist 正源入库
`ops/com.nebflow.watchdog.plist`（此前 launchd 侧零正源——全部 `com.nebflow.*` 作业 plist 都只存在于
`~/Library/LaunchAgents/`），装载为 `com.nebflow.watchdog`，`StartInterval=120` 取脚本自身设计节拍，
环境变量按硬前提带全（缺省会去探 8080 并调用不存在的重启脚本路径）。**首装跑观察态**（阈值键
`NEBFLOW_WD_FAIL_THRESHOLD=999999`），自动恢复未开启。

**两处生产失配已修（2026-11-05 当日晚间「运维修复批」）**：① 失聪鉴别曾探 `$NF_HOME/logs/nebflow.log`
（该文件 mtime 冻结在 2026-10-18），而实例实际写 `~/.stand/logs/stand.log` ⇒ `DEAF` 恒不命中、
「活着但 HTTP 不可达」会被判 `DEAD` 进 Stage1 ⇒ v2 的失聪根治在生产失效。现改为
`NEBFLOW_WD_LOG_CANDIDATES` 多候选（取最近 mtime、全不可读则判「判据不可用」且**禁判 DEAD**），
缺省值已钉进 plist；② 每轮先跑的全量 `find ~/.stand`（实测 25–47s、冷缓存 367s）：哨兵改为
**健康探针之后、只跑健康轮**（宕轮发现延迟与扫描成本彻底解耦）+ 哨兵加尺寸闸（`SENTINEL_SCAN_MIN_MB=1`）
与剪 `history/`（19,646 目录/151,091 文件的本地历史快照树）⇒ 扫描腿 43.2s → 20.0s、find 腿 25–28s → 4–5s。
两脚本已 verbatim 入库（`ops/bin/nebflow-watchdog.sh`、`ops/bin/nebflow-log-sentinel.sh`），
**不再是门禁覆盖不到的孤儿**。三态夹具 `ops/test/watchdog-deaf-probe.test.sh`（27 断言，全沙箱化）。
**Stage2 腿仍有 3 处生产失配**（PROMPT 让 agent 跑 `~/.nebflow/bin/nebflow-restart.sh --force`，
该文件不存在；诊断路径同指旧根；且会 `--dangerously-skip-permissions` 自行 `--force` 重启）
⇒ 开自动恢复前请先裁定：只解锁 Stage1（把 `NEBFLOW_WD_CLAUDE_BIN` 指向不存在路径让 Stage2 走不可用分支）
或先修 Stage2。详见 vault 报告 `watchdog-probe-fixes__20261105_101428.md`。

## 跨平台复用批 2026-11-28（`stand-restart.sh` v4.7：Windows 走同一个 `--hot` 入口）

**作者裁定**：「我们应该复用 mac 的 `stand-restart.sh --hot` 作为我们的重启方案」。本批据此
把**编排留在原处**、把**平台原语抽成 adapter**，让 Windows 有同一个入口，而不是并排再造一套
热重启编排，也不把 `ops/swap-jar.ps1`（冷换装）改名冒充热重启。

**共用面（一行判定都没复制）**：编译预检 → 隔离 canary 真启动验证 → 在册会话快照 →
TERM 进程树 → 进程表验证死亡（非端口验证）→ TW 排空/严格 bind → 起新腿 → 自适应就绪等待 →
`LEG_WINDOW` 兜底（`abort_guard` 复用唯一 spawn 点）→ 通知 → 逐阶段记账。四信号/观察窗/终检
本就不在 `--hot` 路径上，未动。

**适配面（只替换 OS 原语）**：端口→pid、进程表/树、信号、脱离启动、`mtime`/大小、缺省路径、
`sbt` 解析。mac 侧实现逐字搬移（行为等价由 `ops/test/restart-source-guard.test.py` 的
36 探针 + 6 个负向变异在 bash 3.2.57 上复验）；Windows 侧实现见
`ops/stand-restart-os.win.sh` 头注 1–6（无 lsof、`kill` 只认自家 pid、无收养语义、
读不到别的进程 cwd、无 SIGTERM、GNU stat）。

**新增注入口（缺省不变）**：`NEBFLOW_RESTART_DIR`、`NEBFLOW_RESTART_CANARY_PORT`、
`NEBFLOW_RESTART_CANARY_HOME`、`NEBFLOW_RESTART_OS_ADAPTER`。

**验收（隔离，不碰生产 6138）**：

```bash
# 同一条命令入口，只换数据根/端口/夹具；两侧都可跑
RESTART_HOT_TMP=<隔离目录> python3 ops/test/restart-hot-portable.test.py --case ok          # 正常接管
RESTART_HOT_TMP=<隔离目录> python3 ops/test/restart-hot-portable.test.py --case bad-compile # 坏候选：零动作
RESTART_HOT_TMP=<隔离目录> python3 ops/test/restart-hot-portable.test.py --case abort-window
RESTART_HOT_TMP=<隔离目录> python3 ops/test/restart-hot-portable.test.py --case abort-window-bad
RESTART_HOT_TMP=<隔离目录> python3 ops/test/restart-hot-portable.test.py --case detach
# Mac 静态/夹具回归（不重启实例）:
/usr/bin/python3 -B ops/test/restart-source-guard.test.py
```

**未过的门（如实）**：① Windows 侧「优雅停机」只是尝试——无控制台的目标收不到 CTRL_BREAK，
实际停机走既有 TERM→KILL 升级梯次（实测约 45s），因此「draining 后同轮续跑」在 Windows 上
不可由本脚本保证；② 本批只在隔离数据根/端口上验收，生产切换与 live 部署（`cp` 到
`~/.stand/bin/`）由作者另裁；③ Windows 生产实例目前是 jar 形态，`--hot` 的起腿命令仍沿用
脚本既有语义（`$SBT_BIN run --port`），jar 形态的起腿是否改走 `stand start` 留待裁定。

## jar 形态适配批 2026-11-29（`stand-restart.sh` v4.8：真 assembly + 真装机 argv + 排水门）

**收口的是 v4.7 的未过门 ③**：v4.7 的五个 Windows 用例全部是夹具（假 sbt + 假实例，起腿走
`sbt run`），「夹具全绿」不等于「生产 jar 形态可切」。本批让**同一个 `--hot` 入口**能接管
**已安装形态**，并把 #3310（`b331a452b`）的安全步骤收进本编排——不是并第二套入口。

**新增注入口（缺省不变，mac 行为等价）**：`NEBFLOW_RESTART_LAUNCH=sbt|jar`（缺省 sbt，
逐字不变）、`NEBFLOW_RESTART_CANDIDATE_JAR`、`NEBFLOW_RESTART_CANDIDATE_SHA256`（jar 形态
必填）、`NEBFLOW_RESTART_ROLLBACK_JAR`、`NEBFLOW_RESTART_JAVA`、`NEBFLOW_RESTART_STOP_MODE`
（auto|door|term|kill）、`NEBFLOW_RESTART_REQUIRE_GRACEFUL`（1=无在带排水门即拒绝交权）。

**共用面（仍是一条判定都没复制）**：唯一 spawn 点 `start_new_leg` 与唯一 canary 点共用
`app_launch_argv`；jar 形态 argv 与本机现网实例的命令行**逐字同形**：
`java --add-opens=java.base/java.lang=ALL-UNNAMED -cp <jar> nebflow.Main --home <home>
--port <port> --daemon-child`（不是 `-jar`：那是 CLI 控制台面）。

**接管自证（吸收 #3310 的安全步骤）**：交权前闸 = 装机形态可起 + java≥21 + 候选 SHA-256
指纹 + canary 真启动；交权后 = 新腿身份按 **SHA-256 + 新 boot**（`pid@进程创建时刻`）核验，
不符即隔离坏候选、按 SHA 复原**已知可用旧包**并受监督拉起；四段状态（generation / phase /
recoveryPoint / detail）落 `stand-restart-state.json`，同代已终态不重放。**身份不看版本号**：
本机现网包与候选同为 `2026.11.28-beta.1`，SHA 是
`40fa20dc…` vs `7fbdd778…`——同版号不同产物是常态。

**受支持的退出路径（产品面临时前提）**：`POST /api/shutdown`（环回腿）＝ 完成
`gatewayShutdown` Deferred，走与 HotRestart [8] 步**同一个**收尾链（不 spawn 后继、不做版本
判断）。`GET /api/shutdown` 是零副作用能力探测。**没有这道门时**，Windows 分离 JVM
（`DETACHED_PROCESS`，无控制台）收不到任何控制台控制事件，实际停机只能硬杀：JVM 关机钩子
不跑 ⇒ 不写 `shutdown-marker.json`、在途节点不翻 `interrupted`。此时
`NEBFLOW_RESTART_REQUIRE_GRACEFUL=1` 会在**动旧实例之前**放弃（exit 3，旧实例零信号）——
这就是「首跳升级阻塞」，不拿硬杀冒充热重启。

**验收（隔离，真 jar，不碰生产 6138）**：

```bash
# 现网旧包（无门）+ 新候选（有门），五条用例全部真 jar
RESTART_JAR_TMP=<隔离目录> python3 ops/test/restart-hot-jar.test.py \
  --case hop1-blocked   --old-jar <已装机 jar> --candidate <新 assembly>
#   hop1-hardstop / hop2-graceful / bad-fingerprint / rollback 同一条命令换 --case
# 夹具回归（编排纪律，不重启实例）+ 源码守卫:
python3 -B ops/test/restart-hot-portable.test.py --case ok
python3 -B ops/test/restart-source-guard.test.py
```

**未过的门（如实）**：① 生产切换与 live 部署（把三件新脚本与 jar 摆到 `~/.stand/bin/`）由
作者另裁，本批零部署；② Windows 侧「优雅停机」现在**能**做到，但只对**带门**的包成立——
现网在跑的包没有门，所以第一次升级必然是 TERM→KILL；③ `--hot` 仍不做版本比对：
它比的是 SHA 与 boot，版本号留给人读。

### Windows 脱钩拉起规范与 `STAND_HOME` 提醒（2026-12-07 实踩避坑）

1. **禁止内联长命令**：在 Windows 上从代理 Bash 经 PowerShell `Start-Process` 脱钩拉起 `ops/stand-restart.sh` 时，严禁通过 `-ArgumentList @('-lc', 'sleep 4; ... NEBFLOW_RESTART_CANDIDATE_JAR="..." ...')` 传递含引号和环境变量赋值的长内联命令。PowerShell / Git Bash 参数转义极易吞掉引号或解析失败，导致脚本静默未执行、旧进程纹丝不动。
2. **临时 `.sh` 包装脚本（铁律）**：必须先将重启命令落盘为一个独立的临时 `.sh` 包装脚本（如 `C:\Users\admin\.stand\logs\do-hot-restart-<ts>.sh`，头部写 `exec >> "<log>" 2>&1` 落盘日志，内部 `export` 各环境变量后再执行 `bash ops/stand-restart.sh --hot --no-compile`），再用以下命令拉起：
   ```powershell
   Start-Process -FilePath 'C:\Program Files\Git\bin\bash.exe' -ArgumentList 'C:\Users\admin\.stand\logs\do-hot-restart-<ts>.sh' -WindowStyle Hidden -PassThru
   ```
3. **数据根变量名**：`ops/stand-restart.sh` 读取数据根的环境变量是 `STAND_HOME`（缺省 `$HOME/.stand`），**不是** `NEBFLOW_HOME`（传 `NEBFLOW_HOME` 会被静默忽略）。

## 宿主保护第一期落地记录（2026-12-02 · heap/guard/audit 三支）

方案稿 `宿主保护策略-方案稿__20261201_150804.md`（vault）第一期的仓内落地记录。三支各自
独立合入 feat/base（heap → autodoc → guard 顺序），验收证据在各支工作树 evidence 目录。

**① 堆上限进发行面（feat/hostprotect-heap）**：产品内单点 `nebflow.cli.JvmHeapPlan`
（解析链 env `STAND_HEAP_MB` > `jvm.heapMb` > `jvm.heapPercent`（不夹取）> 自动
`clamp(12.5%, 1, 4) GiB` > 回落 2 GiB；`ExitOnOutOfMemoryError` 默认开；HeapDump 默认开且受
磁盘水位闸 free > 2×heap 约束、探测失败 fail-open）。消费方：`DaemonSpawn` 子进程拼装
（继承面无任何堆形参时才补，显式 `-Xmx` 的隔离实例不受影响）+ `stand jvm-args` 只读对账口 +
设置面板「内存堆上限（%）」行（写 `jvm.heapPercent`，null 删键回落自动档）。生效时机 =
**下一次引擎子进程拉起**（重启/换包/开机自启/守护拉起），对已在跑的进程零影响。dev 面
`build.sbt` javaOptions 注释已指向新单点；`NeblinkClient` 附件上限推导前提复核注释已更新
（流式落盘仍是后续正修）。

**② 守护默认在岗 · Windows 先行（feat/hostprotect-guard）**：巡检脚本
`src/main/resources/nebflow-watchdog.win.ps1`（jar 资源随包分发，登记时写到 launcher 所在
安装目录）+ 登记面 `nebflow.cli.GuardPlan`。语义照抄 v3（`ops/bin/nebflow-watchdog.sh`）：
节拍 120s × 阈值 3 ⇒ 发现窗约 6 分钟、Stage1 限速每小时 2 次、拉起失败冷却 6h、暂停旗标
TTL 2h、日志新鲜窗 600s、锁陈旧 45min。**start-only 边界（宁漏勿杀）**：只有
DEAD（无引擎进程，含「开机后引擎没起来」形态）才经 launcher 拉起；DEAF/NOJUDGE/FOREIGN/
WEDGED（本实例进程活着：失聪/判据不可用/外人占口/楔死）一律不杀不拉只 WARN——v3 的
Stage1 是 restart.sh 杀树重启，Windows 无 SIGTERM，第一期不引杀。登记任务 `NebflowGuard`
（非提权、显式 LeastPrivilege、LogonTrigger+Repetition）。`stand autostart enable` 同装守护
（`guard.enabled=false` 可关）、disable 同卸。

**②′ 拉起入口去版本化**：`stand autostart enable`（Windows）登记命令优先指向品牌
launcher（`stand.cmd`，install.ps1 的 WINSORT v1 数值序永远选最新包），不再写死 jar 路径；
launcher 解析不出回退 jar 形态（自检面照出）。`stand stop` 成功路径（含幂等 NotRunning）、
apply 窗（`DetachedApply.register`）落 `<home>/logs/watchdog-paused`（沿用 v3 旗标名），
`stand start` 成功路径（DaemonSpawn.Launched）清除——守护默认在岗不再跟「作者手动停/
apply 窗」打架。boot 对账（GatewayMain 引导链，fire-and-forget）：登记指向的包 ≠ 在役包
⇒ 告警 + **自动重登记为 launcher 形态**（apply 成功后自动重登记的落法）；非产品/提权
登录自启任务 ⇒ 告警。macOS launchd 侧（plist 参数化 + 在岗安装）**本批未落**——本机
Windows、零实机可验，不投未测代码（后续批）。

**③ 自启自检面（feat/hostprotect-autostart-doctor）**：`stand autostart audit`（纯读，
离线可用）——列出登记指向的包/运行级别/是否提权/与在役包是否一致、非产品登录自启任务
（分级：引擎形态 high；系统组件/普通任务 info）、并给重登记命令。派发席删除旁路任务与
重登记照它的输出执行。`AutoStartAudit` 的纯解析面（任务 XML 解析/形态判定/winsort 排名/
分级矩阵）spec 直测；实采 XML 样张进 spec。

**未过/后续（如实）**：① macOS 侧守护与去版本化登记未落（见上）；② Linux systemd unit
未落（方案稿 P1-6，第二期）；③ scalafmtCheckAll 全仓 87 文件基点既有漂移 + scalafmt
rewrite 破坏语法实证（WeixinSidecarSupervisor `catch{}` 改写后编译红）——格式对齐需要专门
批＋人工过目，不塞进功能支；④ WSL 未验（方案稿同口径）。

**实机演练与事故（guard 支，隔离实例 guard-iso-home/39152，产品登记全程未触碰——事故即时还原）**：
三场景全过：A 崩溃→两轮探测→DEAD→launcher 拉起（winsort 正确选真包 2026.11.28-beta.1，
落选 22 字节假包陷阱 2026.9.19；拉起进程命令行同程带堆腿 JVM 参数 -Xmx4096m/ExitOnOOM/
HeapDumpPath——①②两支联运实证）；B stop→旗标→连续 5 发现窗「暂停中——健康不管，不动作」
引擎保持死；C start→旗标清→恢复。演练前修出两脚本缺陷：.ps1 无 BOM 被 PowerShell 5.1 按
GBK 解析炸语法（资源加 UTF-8 BOM＋spec 钉死不变量）、`-Home` 参数撞 PowerShell 只读自动
变量（改名 `-EngineHome`，scriptArgs/spec 同步）。**事故与修复**：演练实例 boot 对账把产品
任务「登记 30.4 ≠ 在役 beta.1」当成自己的失配，改写 \NebflowAutoStart 为演练 home/port 并
连带装出 \NebflowGuard（生产登记被劫持）——以演练前基线 XML 原样还原＋清残留后，guard 支
加「改写权归属闸门」（AutoStartService.ownsRegistration：登记 --home/--port 与本进程身份
同实例才许自动重登记；解析不出/不同/身份残缺一律只告警）；负控复验：同一失配场景
daemon.out 前后对照（10:32「已自动重登记」→10:48「不属于本实例——不改写」），产品任务
与基线逐行一致。XML 细节备忘：Windows 计划任务 Repetition Interval 下限 PT1M（PT30S
被拒）；powershell 管道输出编码不定→枚举腿 -EncodedCommand＋强制 UTF-8（autodoc 支同教训）。
## apply 通道与登录自启事故批（2026-12-01/02，进当晚 beta）

**三起事故，两族根因，全部 Windows 实机证实。**

### 事故时间线（只读证据：apply 日志／state／计划任务快照；本批 evidence 目录存捕获文本）

1. **12-01 00:35 update ／ 12-02 01:20 restart**：apply 的 stop 腿在计划任务
   （RunLevel=Limited）里跑 `stand stop`，对**提权**引擎 `ProcessHandle.isAlive`
   假阴性 → 旧面把活账判过期并 `removePid()` → 之后只能报 `stand is not running`
   → 端口 6138 仍被占 90 s → apply 失败回滚。feat/base 六态裁决
   （`ProcessManager.ledgerVerdict`，#3606 阶段二）已挡住「端口有主」分支，但
   **端口上下文缺失（port=None）时仍会清账**——12-02 01:20 正是此形。
2. **12-02 01:10 restart**：`apply-restart.ps1` 无 BOM 且模板带中文注释
   （提交 14cce1b84 引入）→ PS 5.1 按 ANSI(GBK) 读 → 第 71 行语法错 →
   任务 exit 1、零动作。XML 腿当时已正确带 BOM（写出点只漏了 ps1 腿）。
3. **12-02 02:53 登录自启**：`\NebflowAutoStart`（02:06 注册，从无成功记录）
   Arguments＝powershell 包装 `-Command ""<带空格 java 路径>" …"`——
   powershell.exe 的去引号规则把 `C:\Program Files\…` 按空格裂开 ⇒
   CommandNotFoundException ⇒ exit 1，**java 从未执行**（stand.log／daemon.out
   双零、端口静默）⇒ 引擎没起来，机器空转 4 h20 m，07:14 才由重建的提权任务拉起。
   真实计划任务复现（隔离 home＋隔离口）：坏形 LastTaskResult=1＋端口静默；
   修形（call 运算符／直启 java）LastTaskResult=0＋引擎起＋health OK。

### 修法（五件，全部进产品）

| # | 面 | 修法 |
|---|---|---|
| 1 | `DetachedApply.renderPowerShell`／写点 | 模板纯 ASCII（中文注释与 em-dash 外移，12-01 日志 `鈥?` 乱码即 em-dash 实锤）；写点 `ps1Bytes` 契约：非 ASCII ⇒ 强制 UTF-8 BOM（与 XML 腿同待遇的兜底闸） |
| 2 | `DetachedApply.registerWindows` | 注册前解析闸：`Parser::ParseFile` errors>0 ⇒ 不注册、零 schtasks 调用，FATAL 落日志＋state（坏脚本从「运行时事故」变成「注册时刻显式失败」） |
| 3 | `ProcessManager.ledgerVerdict` | 清账闸：`isRunning` 假阴性 ≠ 死——OS 进程表复核（Windows tasklist／POSIX /proc），「在表但打不开」＝第七态 `LedgerPidInaccessible`：零信号、零清账，如实报「实例以更高权限运行，请从提权终端停」；探测失败 fail-closed 同样拒不删 |
| 4 | apply ps1 `StopOld` | 身份核对兜底：超时后 netstat 反查监听 pid ＝ Plan.oldPid 才允许 `Stop-Process -Force`（硬化停机已走完 TERM→KILL 仍未见进程的唯一可纠形状）；Stop-Process 被拒（提权）如实记日志；身份不配或无 oldPid ⇒ 零信号零强杀 |
| 5 | `AutoStartService`（Windows 发射器） | 登录自启任务**直启 java**（Command=javaBin 全路径、Arguments=纯参数串），整层删除 powershell 包装——少一层进程、一层解析、一层失败面；XML 逐字面保参不回归（11-21 缺陷④） |

外加 `StartAttemptLog`：启动臂各出口（就绪／子进程先死／就绪超时／端口裁决拒启）
一行落 `<机器层>/logs/start-attempt.log`——无控制台宿主里唯一可对账面
（best-effort，恒不拦启动主链）。

### 排除面（同样重要）

工作目录 System32、`--no-browser`、Limited 令牌、跨盘 junction home、
「任务计划程序触发 vs 手工」：修正形任务在**完全相同的宿主形状**下 rc=0 且引擎起
——以上全部排除。任务计划程序运转日志未启用、事故窗口无 java WER／资源耗尽事件
（环境性杀因排除）。复现与证据：坏形／修形驱动脚本、verbatim 捕获文本、事件窗口
导出，均在本批 evidence 目录。

## 版本纪律

1. 改动只发生在本目录（commit 进 stand 仓）。
2. 部署 = `cp`（先 `.bak-时间戳` 备份 live）。
3. `ops/stand-restart.sh` 为 verbatim 入库（2026-11-03 由 `ops/nebflow-restart.sh` git mv 改名，
   `git log --follow` 保完整历史）：它的真正开发流仍在 live 侧按其自身头注释的版本纪律走；
   入库目的是换机/灾备有源可寻。旧名 `nebflow-restart.sh` 的自造副本在 live 侧已被
   `ops/bin/nebflow-restart-shim` 的弃用垫片取代（打印一行提示后 exec 转发），
   老调用点/老脚本/老文档里的旧名一律继续可用。

## 热重启防回滚规范（双同步 + 双核验门禁）

针对「仅替换/拉起 `target/scala-3.5.2/` 产包而未同步 CLI 安装目录，导致 `stand version` / `stand restart` 扫到旧包回滚」的分裂风险，`ops/stand-restart.sh`（v4.9 起）在 `jar` 形态热切 `:6138` 时强制执行：

1. **双同步（`sync_cli_install_dir`）**：在 `preflight_canary` 通过后、停止旧实例前，自动解析 `PATH` 命中的 CLI 安装目录（Windows 默认 `%LOCALAPPDATA%\stand\`，macOS/Linux 默认 `~/.stand/bin` 或 `which stand` 所在目录，可用 `NEBFLOW_RESTART_CLI_DIR` 覆盖、`NEBFLOW_RESTART_SKIP_CLI_SYNC=1` 显式跳过），将目标产包原子落盘（同版本不同 SHA 时先备份至 `backups/jar-sync-<ts>/`），并更新 `current-version`（同时写 `previous-version`）。
2. **双核验门禁（`verify_dual_version_gate`）**：新实例就绪且 SHA+boot 身份自证后，同时校验 ① `GET http://127.0.0.1:6138/api/health` 的 `version` 与目标版本一致，且 ② 终端 `stand version` 输出与目标版本一致；任一不符立即触发回滚并恢复 `current-version` 指针。
3. **对应单测**：`python3 ops/test/restart-cli-sync-gate.test.py`。
