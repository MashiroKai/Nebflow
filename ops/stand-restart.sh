#!/bin/bash
# stand-restart.sh — stand 开发实例自重启工具 v4.8（外部工具，不属于 stand 源码）
#   v4.4（2026-11-03 作者令 17:59）主路径 = **直接热重启**（--hot）：跳过四信号空闲守候与
#   300s 观察窗，护栏一条不删。旧「等全部在飞工作做完再重启」路径降为显式可选。
# 改名沿革（2026-11-03 落地，作者令 2026-10-29「这个脚本是不是也改改名为stand了」）:
#   本脚本原名 nebflow-restart.sh，git mv 保历史改名 stand-restart.sh；旧名
#   ~/.stand/bin/nebflow-restart.sh 保留为弃用垫片（打印弃用提示后 exec 转发本脚本，
#   与 CLI 改名「老 nebflow 命令留垫片转发」同一手法）。历史事故纪年里的旧名/旧日志
#   路径按当时原样保留，加「改名前旧名」注记。
#   同批（2026-11-03 双根分家批）: 两个 helper 随本工具归属 stand 改名——
#   nebflow-setsid-exec.py → stand-setsid-exec.py、nebflow-daemonize.py → stand-daemonize.py
#   （live 侧 mv 改名，内容零改动；正文内 9 处引用同步）。
# 定位: 开发者/编排侧工具（v4.4 主路径 --hot = 直接热重启: sbt 编译预检 + 隔离 canary →
#   立即重启；四信号空闲 + 观察窗为 --canary/--watch/--wait-idle 的显式可选项），
#   服务对象是「本机有源码树、在跑开发实例」的场景——终端用户（官网安装版）的重启面
#   是 `stand restart`（jar 面 #916 detached apply），与本脚本无关。
# ⚠️ 调用方式: 必须以路径直接调用（例: ~/.stand/bin/stand-restart.sh --canary）。
#    禁止 source/eval 执行——source/eval 下 $0=shell 名，脚本内路径解析失效（v4.2 已加
#    规范位回退兜底，但直接调用始终是最可靠方式）。
# ⚠️ 运行安全铁律（2026-08-19 00:20 事故：验证 Ctrl+C 修复的 agent 对 ps 定位进程发信号，
#    误杀宿主 Nebflow，用户断连重启）:
#    - 本脚本是唯一允许对 Nebflow 主实例执行终止/重启的开发工具，且必须走护栏链
#      （v4.4: 编译预检 + 隔离 canary + 进程表验证 + TW 排空 是**必备链**；四信号空闲守候
#      仅在 --canary/--watch/--wait-idle 显式指定时启用——作者令 2026-11-03 17:59）
#    - 除本脚本外，任何场景（验证 shutdown/Ctrl+C、测试、排查）一律禁止对 sbt/java/nebflow
#      进程 kill/pkill/发信号——先走隔离 canary 实例（NEBFLOW_HOME 隔离 + 独立端口）
#    - 裸调用（无参数）= 只检测不动作（--check），任何重启动作都必须显式指定模式
# 安全设计（用户要求"绝不中断任何工作"→ v4.4 收敛为"绝不杀了起不来"）:
#   预检:   sbt compile 失败立即放弃，旧实例不动（绝不"杀了起不来"）
#   Canary: 隔离 NEBFLOW_HOME + 独立端口真实启动验证，通过才动主实例
#   —— 以下四信号守候自 v4.4 起**不再是主路径前置**（--hot 跳过全部四项与观察窗）：
#   空闲:   四信号合取（v3）——任一信号活跃即 BUSY:
#     S1 日志静默   $NF_HOME/logs/nebflow.log ≥180s 无写入（LLM 思考期可能无日志，故仅作首道防线）
#     S2 Mail 队列  $NF_HOME/sessions/*/mail-queue.json 全部为空/不存在（防 Mail 传递间隙误杀）
#     S3 子任务     $NF_HOME/subagent-tasks/*/*.json 无 status=running（≥30min 未更新的 running 视为陈旧忽略并记日志）
#     S4 任务流转   $NF_HOME/tasks/*/*.json 近 10min 无 mtime 变化（任务状态变化即写入）
#   观察期: 四信号首次全绿后进入 5 分钟观察窗，每 30s 复查，任一转红即重置重新等待（仅守候模式）
#   终检:   canary 预检耗时数分钟，重启前再查一次四信号，转红则放弃本次回到守望（仅守候模式）
# v4.0（2026-08-30，根因报告 docs/Nebflow/20260830_restart-script-stability.md）:
#   R2 杀后验证「进程死亡」而非「端口释放」: TERM 后按进程树快照轮询进程表直至全灭（≤45s），
#      超时对存活者 KILL 升级；进程全灭后再做 TIME_WAIT 排空轮询（与 SingleInstanceGuard 同语义的
#      严格 bind 探测，≤45s）才 spawn——杜绝半死实例（监听已关、进程活着）与 TW 撞 bind。
#   R3 启动等待自适应: 记录 sbt 子进程 pid，子进程死且端口未就绪 → 立即失败（不盲等）；
#      SBT_OUT 增长（编译活跃）→ 续期（硬上限 900s，活跃可延至 1200s）；放弃路径清扫进程树防孤儿。
#   R4 --force 保留编译预检: force 只跳过日志空闲等待，编译失败不杀旧实例；
#      --force --no-compile 为显式逃生舱（双重警告）。
#   R5 重启期间暂停 watchdog: 动作模式入口 touch ~/.nebflow/logs/watchdog-paused，
#      所有出口（成功/失败/中断）经 trap 自动删除。
#   R6 sbt 附带击杀收窄: 只杀 cwd 在本项目目录的 sbt/scala/java 进程，不再全机器扫杀。
#   R7 notify_nebula 的 sid 初始化（修 set -u 未绑定告警）。
# v4.1（2026-09-01，用户报告 + 日志实证 /tmp/nebflow-restart-force.log〔改名前旧名纪年〕）:
#   A 脱离实例进程树: 脚本经 Nebula Bash 工具启动时是 JVM 的 ppid 后代（JVM→Bash 工具→bash→脚本），
#     TERM 实例 → JVM 关闭钩子/会话清理走 ProcessTree.killProcessTree（ProcessTree.scala:
#     ps ppid-walk + ProcessHandle descendants 按 PID 连坐，维度是进程树而非组/会话）→ 脚本被
#     连带杀死 → 「能关掉 Nebflow 但无法重启」。修复: 脚本处于实例树内时 daemonize——fork 后原进程
#     退出（子进程被 launchd 收养，ppid=1，脱离 ppid 树）+ setsid（新会话/新进程组）再 exec。
#     killProcessTree 是树维度，仅 setsid 不够（setsid 不改 ppid 链），必须 reparent；setsid 是双保险。
#   B line 401 unbound variable: bash 3.2 set -u 下 `local timeout="$1" deadline=$((...timeout...))`
#     同句跨引用取「外层作用域」的值（非本句已赋值）——外层无 timeout → unbound 崩溃。修: 声明与
#     赋值拆开 + 给默认值；wait_pids_dead/就绪等待同型潜伏缺陷一并拆开。
#   C kill 后必启动: 旧树按进程表验证消亡后，TIME_WAIT 排空失败/端口仍占不再「放弃退出」——
#     一律进入启动分支，不留「旧实例已死、新实例永不起」的空窗；新实例由 setsid 独立进程承载，
#     脚本后续崩/被杀不影响启动。
# v4.2（2026-09-09，canary 300s 未就绪事故 /tmp/nebflow-canary.log）:
#   A helper 解析去 $0 单点依赖: source/eval 执行时 $0=shell 名（实测 bash source/eval → $0=bash，
#     zsh eval → $0=zsh；zsh source 因 FUNCTION_ARGZERO 默认 on 反而安全）→ dirname "." →
#     BIN_DIR=cwd → canary spawn 的 python3 找不到 stand-setsid-exec.py（报错路径=主仓根）
#     → canary 永不监听，300s 空等后放弃。修复: BIN_DIR 下 helper 不齐时回退规范位
#     $NF_HOME/bin，两处都没有 → fail-fast 输出可行动指引；daemonize re-exec 的脚本路径
#     同步走 SELF_PATH（$0 失效时同样回退规范位）。
#   B AGENTS.md 隔离配方硬化: canary/最终 spawn 补 NEBFLOW_GATEWAY_PORT env 保险（fork-proof，
#     即使 argv 解析链断裂也不回落 8080）。
# v4.4（2026-11-03 17:59 作者令，逐字：「我觉得需要修改一下重启脚本，直接热重启就行了，因为
#   我们是**可以支持断点续跑**的。不需要等待它们完成。」）——主路径 = 直接热重启:
#   判断依据（断点续跑已支持，等做完属过时设计）:
#     · 会话原位恢复 InPlace resume 已合 main（ef432e972）：重启后同 sessionId 复活、转录回放、
#       链 scope 重挂 ⇒ 在飞 delegate/节点会话被 TERM 打断是**可恢复**的，不是丢失。
#     · 优雅停机本身已是「draining → 在途节点 running→interrupted、result 空、零 failed」，
#       重启后通常同轮续跑（见下方 2026-09-17 文案补注）。
#     ⇒ 四信号守候 + 300s 观察窗所换取的「零打断」收益，已是拿小时级延迟买一份本来就能恢复的
#       保险；作者裁定不再等，改为重启后按通知清单逐个原位恢复。
#   改动:
#     A 新增 --hot（主路径，推荐）: 编译预检 → 隔离 canary 真启动验证 → **跳过**四信号 S1-S4
#       与 300s 观察窗、跳过终检 → TERM 优雅停机 → 进程表验证死亡 → TW 排空/严格 bind →
#       自适应启动等待 → 成功通知。护栏一条未删，只删「等待」。
#     B --force 语义收敛为「等同直接热重启」（保留编译预检；--no-compile 逃生舱语义不变）。
#       旧 force 只跳日志空闲，与 hot 差异已无意义，解析期映射到同一流程。
#     C --canary / --watch / --wait-idle / --restart-if-idle 原语义**逐字保留**（守四信号，
#       供「真的不能被打断」的场合）；watchdog Stage1 的 --restart-if-idle 腿不受影响。
#     D 成功通知增强: 重启动作前快照 ~/.stand/delegates/*.json 的在册（未归档/未取消）会话，
#       通知正文与 /tmp/stand-restart-last-run.txt 附带清单，作者拿到通知即可逐个原位恢复。
#     E --hot --dry-run 严格只读（不编译、不跑 canary、不杀、不启动），只打印将做什么。
#   已知取舍: --hot 仍含 canary 真启动验证（数十秒~数分钟）——它是「杀了起不来」的唯一实弹
#     证据，任务书明令不许删；省下的是原先以小时计的等待，不是这几十秒。
# v4.6（2026-11-05 故障恢复批「重启脚本把实例弄死后没起来」——真·停机事故）:
#   事故: 2026-11-04 23:29 作者令热重启，脚本走完 编译预检/canary/杀旧实例/端口排空，**在「起新腿」
#     那一行崩掉**，实例从 23:30 躺到次日 08:17 作者手动拉起（8h45m）。现场
#     ~/.stand/logs/restart-detach-20261104-232943-25813.log 末行:
#       stand-restart.sh: line 834: PORT<乱码>: unbound variable
#   根因（双重）:
#     ① 直接根因: 脚本顶部 set -u + macOS 自带 bash 3.2.57（/bin/bash，不是 brew 5.x）——
#       `$PORT` 后面紧贴全角「（」时，3.2 把「（」的 UTF-8 首字节并进变量名，去查 `PORT<byte>`，
#       未定义 ⇒ set -u 终止。最小复现:
#         bash -uc 'PORT=6138; echo "x $PORT（日志 y"'     ⇒ PORT<byte>: unbound variable
#         bash -uc 'PORT=6138; echo "x ${PORT}（日志 y"'   ⇒ 正常输出
#       这一类（$VAR 紧贴非 ASCII 字节）全脚本一律改 ${VAR}，改后同类命中数 0。
#     ② 结构根因（更要紧）: 「杀旧实例」与「起新腿」之间无兜底，且各终态行都写在杀之前的分支里
#       ⇒ 杀之后任何意外终止都只留一行 unbound，日志里没有「已停未起」的交代，只能靠作者发现。
#   修法（件二，最小改动）: 窗口 LEG_WINDOW（旧树进程表验证消亡 → 新腿 spawn 完成）内任何原因的
#     退出都走 EXIT trap → abort_guard: 复用 start_new_leg 尝试拉起（幂等: 已有 pid/监听者则不起
#     第二个）+ 写醒目 ~/.stand/logs/restart-abort-<ts>.marker（崩溃行号/$?/时间/实例实测在跑与否）
#     + 终态行明写「已停未起」。正常路径 spawn 完立即关窗，行为零变化。
#     已知边界: SIGKILL/OOM 绕过 EXIT trap ⇒ 兜底不发生（只能靠外部告警，见 ops/README.md v4.6 节）。
# v4.5（2026-11-04 内存即时缓解批 M2「修重启脚本的可观测性」——结构性缺陷，不是崩溃）:
#   根因（已定案）: 旧版 `exec python3 stand-daemonize.py "$SELF_PATH" "$@"` 继承调用方的
#     `| tail -30` 管道；daemonize 父进程 2ms `_exit(0)`，子进程继承**无读者管道**，
#     第 240 行 `trap '' PIPE` 把之后所有 echo 静默丢弃 ⇒ 健康跑完也只输出两行
#     （12:43 事故复盘时「重启脚本没有日志」= 本次排障最大的观测缺口之一）。
#   修法（三件）:
#     A daemonize 之后把本进程 stdout/stderr **dup2 到 ~/.stand/logs/restart-detach-<ts>.log**
#       （`exec >> log 2>&1`），此后所有输出（含未走 stage() 的第三方命令回显）都进日志；
#       **永不再拿调用方管道当输出**。指针文件 restart-detach-latest.path 指最近一次。
#     B `stage "<阶段>"` 逐阶段记账（入口/预检开始·成功·失败/canary 起·验·停/TERM 旧实例/
#       进程树消亡/新实例 pid/终态），每行带时间戳与 pid；未脱离时同时回显 stdout（交互面
#       不变），脱离后只写文件（不重复）。
#     C 失败原因**可见**: 预检失败把 sbt 日志尾 5 行写进 stage 行；终态行统一
#       `终态: 成功/失败/放弃/dry-run` 收尾 ⇒ 任何一次运行都能从日志读出结论与原因。
#   顺带: sbt 调用收口到 ${SBT_BIN}（**优雅降级**：~/.stand/bin/sbt 存在就用它——那可能是
#     本机设置层的包装垫片，也可能什么都没有；不存在就退回 PATH 里的系统 sbt。产品不假设
#     它被安装、不检测它的语义，本脚本只是只读消费方）；新增只读模式 --preflight-only
#     （只跑编译预检，不 canary/不杀/不起），供自检与「本机是否有可编译代码」体检；
#     NEBFLOW_RESTART_SBT_BIN 为自检注入点。

# v4.7（2026-11-28 跨平台复用批，作者裁定：「我们应该复用 mac 的 stand-restart.sh --hot
#   作为我们的重启方案」）——**同一个入口进 Windows，不另造一套热重启编排**:
#   A 平台原语抽成 OS adapter（`ops/stand-restart-os.sh` = macOS/POSIX 历史实现逐字搬移；
#     `ops/stand-restart-os.win.sh` = Windows 实现 + `ops/stand-restart-winproc.py`）。
#     本文件继续独占全部编排与护栏；adapter 只回答「怎么问端口/进程表、怎么发信号、
#     怎么起一个脱离的进程、怎么读 mtime」，不含任何判定分支。adapter 缺失或缺函数
#     ⇒ 启动期 fail-closed（不静默退回某平台原语）。
#   B 新增注入口（缺省不变，mac 行为等价）: NEBFLOW_RESTART_DIR（仓目录）、
#     NEBFLOW_RESTART_CANARY_PORT / NEBFLOW_RESTART_CANARY_HOME（隔离验证）、
#     NEBFLOW_RESTART_OS_ADAPTER（显式指定 adapter）。
#   C 起腿 pid 由 adapter 落盘（LEG_PID_FILE / CANARY_PID_FILE）——Windows 上 `$!` 是
#     启动器的 pid 而不是实例的 pid，不能再用 `$!` 当「新实例」。
#   D 未改动: 编译预检 / canary / 四信号 / 观察窗 / 杀手梯次 / 进程表验证 / TW 排空 /
#     自适应就绪 / abort_guard / 通知 / 记账——一条护栏都没删，一行判定都没复制。
#   已知边界（Windows，实测见报告）: 无 SIGTERM，优雅停机只能「尝试」（CTRL_BREAK 需目标
#     有控制台；无控制台的实例收不到），实际停机走脚本既有的 TERM→KILL 升级梯次；
#     无 fork/setsid，「已脱离」判据改为启动器注入的 NEBFLOW_RESTART_DETACHED=1。
#   E ops/swap-jar.ps1（冷换装）**不是**热重启，本批不改它、也不改它的调用点。
#
# v4.8（2026-11-29 jar 形态适配批，接 #3327 终报）——v4.7 的「夹具全绿」收口成
#   「已安装形态可切」，且**仍是这一个入口**（不并第二套热重启编排）:
#   A LAUNCH_FORM=sbt|jar（缺省 sbt = v4.7 逐字不变）。jar 形态的起腿 argv 与本机现网
#     实例的命令行**逐字同形**（2026-11-29 实测）:
#       java --add-opens=java.base/java.lang=ALL-UNNAMED -cp <assembly.jar>
#            nebflow.Main --home <home> --port <port> --daemon-child
#     不是 `-jar`：`-jar` 是 CLI 控制台面（ops/bin/stand.cmd 的入口），守护子进程一直是
#     `-cp <jar> nebflow.Main`。唯一 spawn 点与唯一 canary 点共用 app_launch_argv。
#   B 接管自证（吸收 #3310 b331a452b 的安全步骤，落到**本编排**而不是第二套实现）:
#     ① 交权前闸: 装机形态可起 / java≥21 / 候选 SHA-256 指纹 / canary 真启动——任一不过
#        exit 2，旧实例一个信号都不收（旧进程原样健康）。
#     ② 交权后独立恢复: 新腿身份不符或未就绪 ⇒ 坏候选原处隔离（不覆盖不删除）、按 SHA
#        复原**已知可用旧包**、受监督拉起、无版本断言的健康闸；成功=已回滚，失败=如实
#        写「已停未起」。恢复腿是独立分离进程（脚本死了它照样活）。
#     ③ 四段可核验状态（generation/phase/recoveryPoint/detail）落 state.json；同代已终态
#        不重放（EXIT 兜底先看窗口与恢复点，jar 形态直接走恢复腿，不再先试候选）。
#   C 身份 = SHA-256 + **新 boot**（pid@进程创建时刻），绝不用版本号——本机现网包与候选
#     同为 2026.11.28-beta.1 但 SHA 不同，正是「同版号不同产物」的活样本。
#   D 受支持的退出路径: 优先在带排水门（GET/POST /api/shutdown，产品侧同一个
#     gatewayShutdown Deferred）。无门时 Windows 分离 JVM 收不到控制台事件 ⇒ 只能硬杀；
#     REQUIRE_GRACEFUL=1 时「无门」= 交权前阻塞（exit 3，旧实例零信号）——**不拿硬杀
#     冒充热重启**，这是首跳升级阻塞的显式表达。
#   E 未改动: 四信号 / 观察窗 / 观察期终检 / 杀手梯次 / 进程表验证 / TW 排空 / 自适应就绪
#     / abort_guard / 通知 / 记账；--check 与守候路径逐字不变。

# 文案补注（2026-09-17，纯注释，零行为变更）: 两条易被误读的现状，提示口径在此对齐——
#   · 优雅停机: 本脚本对实例树发 TERM，实例走 graceful shutdown（GracefulInterruptHook: draining →
#     在途节点 running→interrupted、result 空、零 failed，重启后通常同轮续跑）——属正常停机形态，非故障。
#     这与「~91min 周期失联」（应用层连接数打满，非本脚本职责；取证见
#     .nebflow/tools/20260917_hang91-watch.sh）是两回事，勿混为脚本/重启故障。
#   · 宿主进程是一对: sbt-launch（父）→ java（子，:8080 监听者）。本脚本以 :8080 监听者为杀树 root，
#     父进程由 R6 窄域清扫（cwd 在本项目目录的 sbt/scala/java）兜住。
# 已知边界（v4.1）: daemonize 脱离后无控制终端——终端 Ctrl+C 不再送达（trap INT/TERM/HUP 仍响应
#   显式 kill）；Bash 工具管道可能在原进程退出后被关闭，建议启动时重定向输出到文件（如 nohup … > log 2>&1）。
# 测试开关: NEBFLOW_RESTART_PORT=<port> 改目标端口；NEBFLOW_RESTART_FORCE_DETACH=1 强制 daemonize；
#   NEBFLOW_RESTART_NO_NARROW_SBT=1 跳过「本项目残留 sbt/scala 窄域击杀」（隔离验证专用——
#   宿主实例 cwd 也在项目目录，隔离验证不允许触碰宿主；真实重启默认行为不变）。
#   环境变量名保留 NEBFLOW_RESTART_* 旧前缀不改（兼容既有注入面；引擎侧 DetachedApply.scala
#   注记也引用 NEBFLOW_RESTART_PORT——改名不改契约）。数据根可用 STAND_HOME 注入（与 CLI
#   stand 品牌解析链同源），缺省 ~/.stand——注意是 STAND_HOME，不是 NEBFLOW_HOME（传 NEBFLOW_HOME 会被静默忽略）。
# ⚠️ Windows 脱钩拉起规范（2026-12-07 实踩避坑铁律）:
#   - 从代理 Bash 经 PowerShell Start-Process 脱钩拉起本脚本时，严禁通过
#     `-ArgumentList @('-lc', 'sleep 4; ... NEBFLOW_RESTART_CANDIDATE_JAR="..." ...')`
#     传递含引号与环境变量赋值的长内联命令——PowerShell / Git Bash 参数转义极易吞掉引号或解析失败，
#     导致脚本静默未执行、旧进程纹丝不动。
#   - 正确做法（铁律）: 必须先将重启命令落盘为一个独立的临时 `.sh` 包装脚本
#     （如 `C:\Users\admin\.stand\logs\do-hot-restart-<ts>.sh`，头部 `exec >> "<log>" 2>&1`
#     落盘日志，内部 `export` 各变量后 `bash ops/stand-restart.sh --hot --no-compile`），再用
#     `Start-Process -FilePath 'C:\Program Files\Git\bin\bash.exe' -ArgumentList 'C:\Users\admin\.stand\logs\do-hot-restart-<ts>.sh' -WindowStyle Hidden -PassThru` 拉起。
# 用法（v4.4: 主路径 = --hot；四信号守候降为显式可选）:
#   stand-restart.sh [无参数]           等价 --check：仅检测四信号状态，不动作（安全默认）
#   stand-restart.sh --check            仅检测四信号状态，不动作
#   stand-restart.sh --hot              ★主路径（2026-11-03 作者令）: 直接热重启——
#                                       编译预检 → 隔离 canary 验证 → 立即重启
#                                       （跳过四信号 S1-S4、300s 观察窗与终检；断点续跑兜底）
#   stand-restart.sh --hot --dry-run    主路径演练：只读打印将做什么，不编译/不 canary/不杀/不启动
#   stand-restart.sh --force            现等同 --hot（语义收敛，编译预检保留；--no-compile 逃生舱不变）
#   stand-restart.sh --canary           守候路径（真的不能被打断时用）: 编译预检 → canary → 四信号+观察期 → 重启
#   stand-restart.sh --watch [-m M]     守望模式: 持续等待全 agent 完成后自动重启（默认最多 24h，可 -m 指定分钟）
#   stand-restart.sh --wait-idle [-m M] 等待四信号空闲+观察期后重启（默认最多 60 分钟）
#   stand-restart.sh --restart-if-idle 立即探测四信号：空闲则重启，忙则拒绝（exit 3，零动作）
#                                        （R2 回炉 2026-09-22 F1 接线：此前该旗标无解析臂 ⇒ 静默落入 --check）
#   stand-restart.sh [--idle-secs N]    空闲则重启（轻量场景，仍走四信号）
#   stand-restart.sh --force --no-compile  逃生舱: 连编译预检也跳过（双重警告，风险自负）
#   通用: --dry-run 全部预检验证后退出不重启
# 旧名入口: nebflow-restart.sh（弃用垫片，打印提示后转发本脚本，参数逐字透传）
# 报告: 每次重启动作写 /tmp/stand-restart-last-run.txt（新实例可读回溯；改名前为
#   /tmp/nebflow-restart-last-run.txt，旧文件仅作历史纪年）

set -u
set -o pipefail

SELF_PID=$$
BIN_DIR="$(cd "$(dirname "$0")" && pwd)"   # 辅助脚本（stand-daemonize.py / stand-setsid-exec.py）同目录
NEBFLOW_BIN_DIR="$BIN_DIR"                 # v4.7: adapter 也按此目录找自身（winproc helper）

# ---------- v4.7（2026-11-28 跨平台复用批，作者裁定「复用 mac 的 stand-restart.sh --hot
#   作为我们的重启方案」）: OS adapter 缝 ----------
# 定位: 本脚本是**唯一的**重启编排（编译预检 / canary / 杀手 / 进程表验证 / TW 排空 /
#   起新腿 / abort_guard / 通知 / 记账）。平台差异只允许出现在 adapter 层：
#     ops/stand-restart-os.sh       POSIX/macOS（历史实现逐字搬移，行为等价）
#     ops/stand-restart-os.win.sh   Windows（netstat/Toolhelp 进程原语/无 fork 的启动器）
#   adapter 的契约、各条差异与实测依据见两个 adapter 文件头；本脚本不写任何平台分支。
# 纪律: adapter 缺失或缺函数 ⇒ 启动期 fail-closed，绝不静默退回某个平台的原语
#   （静默退回会让「Windows 上跑的是 mac 的 lsof」这种错误只在杀树时才炸）。
OS_ADAPTER="${NEBFLOW_RESTART_OS_ADAPTER:-}"
if [[ -z "$OS_ADAPTER" ]]; then
  case "$(uname -s 2>/dev/null)" in
    MINGW*|MSYS*|CYGWIN*) OS_ADAPTER="$NEBFLOW_BIN_DIR/stand-restart-os.win.sh" ;;
    *)                    OS_ADAPTER="$NEBFLOW_BIN_DIR/stand-restart-os.sh" ;;
  esac
fi
if [[ ! -r "$OS_ADAPTER" ]]; then
  echo "✗ 找不到 OS adapter: ${OS_ADAPTER}" >&2
  echo "  已尝试目录: ${NEBFLOW_BIN_DIR}（NEBFLOW_RESTART_OS_ADAPTER 可显式指定）" >&2
  exit 1
fi
# shellcheck source=/dev/null
. "$OS_ADAPTER"
OS_ADAPTER_MISSING=""
for os_fn in os_name os_required_helpers os_python os_self_pid os_pid_on_port os_pids_on_port os_pid_cmdline \
             os_alive os_ppid os_etime os_children os_proc_table os_term os_kill \
             os_pids_with_cwd os_mtime os_size os_strict_bind_free os_launch_detached \
             os_daemonize_self os_self_is_detached os_in_instance_tree os_default_repo_dir \
             os_default_home os_default_canary_home os_default_tmpdir os_default_sbt \
             os_sha256 os_default_java os_jar_launchable os_proc_start_ms; do
  declare -f "$os_fn" >/dev/null 2>&1 || OS_ADAPTER_MISSING="${OS_ADAPTER_MISSING} ${os_fn}"
done
if [[ -n "$OS_ADAPTER_MISSING" ]]; then
  echo "✗ OS adapter 缺函数（${OS_ADAPTER}）:${OS_ADAPTER_MISSING}" >&2
  echo "  契约见 ops/stand-restart-os.sh 文件头；两侧必须实现同一组原语" >&2
  exit 1
fi
# 进程空间唯一化: 改动前 SELF_PID=$$ 在 mac 上就是进程表里的 pid；Windows 的进程表、
# 端口监听者与信号都在 winpid 空间（MSYS 的 $$ 是另一套编号），由 adapter 回答。
SELF_PID="$(os_self_pid)"

# 端口对调（作者令 2026-10-23 微信，9.19 重装自有根批收尾）: 默认改 6138——下次重启生效，
#   让出 8080 给 9.19（其自有根启动器 ~/.nebflow/bin/nebflow 缺省 8080）。旧行为可
#   NEBFLOW_RESTART_PORT=8080 注回（v4.1 注入口不变）；对调前 8080 活实例须由作者自行停机，
#   本脚本只处置 6138 目标端口，绝不触碰 8080 上的任何进程。
PORT="${NEBFLOW_RESTART_PORT:-6138}"       # v4.3: 默认 6138（端口对调落地）；v4.1: 端口可注入（隔离验证用）
CANARY_PORT="${NEBFLOW_RESTART_CANARY_PORT:-8081}"   # v4.7: 隔离验证可注入（缺省不变）
CANARY_HOME="${NEBFLOW_RESTART_CANARY_HOME:-$(os_default_canary_home)}"
NF_HOME="${STAND_HOME:-$HOME/.stand}"   # 2026-10-23 对齐现役数据根（原值 ~/.nebflow 系 rebrand 前旧账，S2/S3/S4/notify 全指错家）；
                                        # 2026-11-03 改名批: 补 STAND_HOME 注入口（与 ops/bin/stand-cli-lib.sh stand 品牌解析链同源，
                                        # 缺省不变——沙箱化测试由此把四信号读数指进隔离 home）
LOG="$NF_HOME/logs/nebflow.log"
# 2026-10-23 仓目录更名对齐（旧 Nebflow 目录仍在，不修会从旧树编译起实例）。
# v4.7: mac 缺省仍是 $HOME/Claude code/Stand（adapter 原值）；Windows 由自身部署位反推，
#   两侧都可 NEBFLOW_RESTART_DIR 显式注入（隔离验证/异常布局用）。
NEBFLOW_DIR="${NEBFLOW_RESTART_DIR:-$(os_default_repo_dir)}"
# Isolated fixtures override only the output root; production paths stay unchanged.
RESTART_TMPDIR="${NEBFLOW_RESTART_TMPDIR:-$(os_default_tmpdir)}"
SBT_OUT="$RESTART_TMPDIR/nebflow-sbt-restart.log"
CANARY_OUT="$RESTART_TMPDIR/nebflow-canary.log"
# v4.7: 启动器把被起进程的 pid 落这里（mac 侧 pid 与 $! 同值；Windows 侧 $! 是启动器的 pid，
# 不是实例的 pid —— 统一由 adapter 回答，避免两侧对「谁是新实例」各说一套）。
LEG_PID_FILE="$RESTART_TMPDIR/nebflow-restart-leg.pid"
CANARY_PID_FILE="$RESTART_TMPDIR/nebflow-canary.pid"
WATCH_LOG="$RESTART_TMPDIR/stand-restart-watch.log"
REPORT="$RESTART_TMPDIR/stand-restart-last-run.txt"
PREFLIGHT_OUT="$RESTART_TMPDIR/nebflow-preflight-compile.log"
PAUSE_FLAG="$NF_HOME/logs/watchdog-paused"   # R5: watchdog 维护暂停标志（机制已存在于 nebflow-watchdog.sh）

# v4.2 A: helper 解析去 $0 单点依赖。BIN_DIR 由 $0 派生——source/eval 下 $0=shell 名，
# BIN_DIR=cwd，helper 引用全断（2026-09-09 canary 事故根因）。helper 不齐时回退规范位
# $NF_HOME/bin；两处都没有 → fail-fast（在任何 spawn 之前断言，绝不带病跑 canary）。
NEBFLOW_BIN_DIR="$BIN_DIR"
SELF_PATH="$0"
# v4.7: 「哪个 helper 是必需的」由 adapter 回答——POSIX 侧是 stand-setsid-exec.py +
# stand-daemonize.py（启动器与自身脱离的实现件）；Windows 侧这两个不存在也不需要
# （CreateProcess 直接给独立进程组，无 fork/setsid 可做），因此清单为空。
REQUIRED_HELPERS="$(os_required_helpers 2>/dev/null)"
helper_missing=""
for helper in $REQUIRED_HELPERS; do
  [[ -x "$NEBFLOW_BIN_DIR/$helper" ]] || helper_missing="${helper_missing} $helper"
done
[[ -f "$SELF_PATH" ]] || helper_missing="${helper_missing} ${SELF_PATH}"
if [[ -n "$helper_missing" ]]; then
  helper_missing_home=""
  for helper in $REQUIRED_HELPERS; do
    [[ -x "$NF_HOME/bin/$helper" ]] || helper_missing_home="${helper_missing_home} $helper"
  done
  if [[ -z "$helper_missing_home" && -f "$NF_HOME/bin/stand-restart.sh" ]]; then
    NEBFLOW_BIN_DIR="$NF_HOME/bin"
    SELF_PATH="$NF_HOME/bin/stand-restart.sh"
    echo "[helper] \$0 未解析出 helper 目录（source/eval 调用？BIN_DIR=${BIN_DIR}）——回退规范位 ${NEBFLOW_BIN_DIR}"
  else
    echo "✗ 找不到辅助脚本/脚本本体:${helper_missing}" >&2
    echo "  已尝试: $BIN_DIR 与 $NF_HOME/bin" >&2
    echo "  请以路径直接调用本脚本（例: $NF_HOME/bin/stand-restart.sh --canary），不要 source" >&2
    exit 1
  fi
fi
# ---------- v4.5 M2: 自持日志（脱调用方管道）+ sbt 收口 ----------
DETACH_LOG=""              # 惰性创建: $NF_HOME/logs/restart-detach-<ts>-<pid>.log
DETACHED_TO_LOG=0          # 1 = 已 dup2 进日志（stage 只写文件，不重复回显）
SBT_BIN="${NEBFLOW_RESTART_SBT_BIN:-}"   # 自检注入点；空则自动解析（见下）

# ---------- v4.8（2026-11-29 jar 形态适配批）: 候选 / 启动形态 / 退出路径 / 回滚 ----------
# 为什么有这一批（v4.7 已知边界 ③ 的收口）: v4.7 把 Windows 并进了同一个 --hot 入口，但
#   起腿与 canary 仍固定走 `$SBT_BIN run --port`（**源码树**形态）。Windows 生产实例是
#   **已安装 assembly jar**（ops/bin/stand.cmd: java -jar <jar> ... --daemon-child），
#   因此「隔离夹具全绿」不等于生产形态可切。本批不新增第二个入口、不改 mac 缺省行为，
#   只把「起什么」变成一个参数，并把接管自证补齐：
#   A LAUNCH_FORM=sbt|jar：唯一 spawn 点（start_new_leg）与唯一 canary 点共用
#     app_launch_argv；jar 形态 = 与装机脚本逐字相同的 JVM 旗标 + DaemonSpawn 同一子进程
#     argv（java ... -jar <candidate> --home <home> --port <port> --daemon-child）。
#   B 接管必须自证（吸收 #3310 b331a452b 的安全步骤到**本编排**，不并第二套入口）:
#     ① 交权前硬闸: 候选指纹核对 / java>=21 / 装机形态可起 / canary 真启动——任一不过即
#        phase=preflight-failed，一个信号都不发给旧实例（旧进程原样健康）。
#     ② 交权后独立恢复: 新腿未就绪或身份不符 ⇒ 隔离坏候选、按 SHA 复原**已知可用旧包**并
#        受监督拉起（无版本断言的健康闸），SuccessfulRollback 才算完。
#     ③ 四段可核验状态落盘（stage/generation/recoveryPoint/error → state.json）；同代已终态
#        不重放（abort 兜底先读 state，已终态不再 spawn 第二次）。
#   C 身份判据 = **SHA-256 + 新 boot**（.pid.meta 的 pid+startedAt 与旧 boot 不同），
#     绝不用版本号（同版号同产物在两次构建里很常见）。
#   D 退出路径: 优先「在带排水门」（GET/POST /api/shutdown）。Windows 分离 JVM 收不到控制台
#     事件，无门时实际停机只能硬杀——所以 REQUIRE_GRACEFUL=1 时「无门」是**交权前阻塞**，
#     绝不拿硬杀冒充热重启（旧实例零信号、终态如实写阻塞原因）。
LAUNCH_FORM="${NEBFLOW_RESTART_LAUNCH:-sbt}"          # sbt=源码树（缺省，v4.7 逐字不变）| jar=装机形态
CANDIDATE_JAR="${NEBFLOW_RESTART_CANDIDATE_JAR:-}"    # jar 形态必填: 候选 assembly jar
CANDIDATE_SHA="${NEBFLOW_RESTART_CANDIDATE_SHA256:-}" # jar 形态必填: 期望 SHA-256（指纹即身份）
ROLLBACK_JAR="${NEBFLOW_RESTART_ROLLBACK_JAR:-}"      # 可选: 已知可用旧包（缺省=从旧实例命令行反推）
JAVA_BIN="${NEBFLOW_RESTART_JAVA:-}"                  # 空则按平台解析（os_default_java）
STOP_MODE="${NEBFLOW_RESTART_STOP_MODE:-auto}"        # auto|door|term|kill（door 缺失时 auto=term）
REQUIRE_GRACEFUL="${NEBFLOW_RESTART_REQUIRE_GRACEFUL:-0}"  # 1=无在带排水门即拒绝交权（首跳阻塞）
STATE_FILE="$RESTART_TMPDIR/stand-restart-state.json"     # 四段可核验状态（#3310 同形）
RECOVERY_INTENT="$RESTART_TMPDIR/stand-restart-recovery.json"  # 恢复意图（回滚前落盘，可核）
GEN_ID=""
APP_ARGV=()
CANDIDATE_SHA_ACTUAL=""
OLD_LEG_PID=""
OLD_LEG_BOOT=""
OLD_JAR=""
OLD_JAR_SHA=""
RECOVERY_POINT=""
STOP_ROUTE=""
ROLLED_BACK=0
RECOVERY_WAIT=180            # 恢复腿就绪监督上限（秒）——超时如实记「已停未起」，不假装成功
CLI_INSTALL_DIR="${NEBFLOW_RESTART_CLI_DIR:-}"        # CLI 安装目录（默认: PORT=6138 时自动解析 PATH 中 stand 所在目录；设为 none 跳过）
CLI_BIN="${NEBFLOW_RESTART_CLI_BIN:-}"                # CLI 可执行入口（默认: 自动解析 stand.cmd / stand）
TARGET_VERSION="${NEBFLOW_RESTART_TARGET_VERSION:-}"  # 目标版本号（缺省从 CANDIDATE_JAR 文件名提取）
SKIP_CLI_SYNC="${NEBFLOW_RESTART_SKIP_CLI_SYNC:-0}"   # 1=显式跳过 CLI 安装目录同步与 stand version 核验
VERIFY_DUAL="${NEBFLOW_RESTART_VERIFY_DUAL:-0}"       # 1=强制执行双核验门禁（PORT=6138 或显式注入 CLI_DIR 时自动开启）
CLI_SYNC_DONE=0
CLI_SYNCED_JAR=""
CLI_PREV_VERSION=""
CLI_PREV_VERSION_EXISTED=0

STAGE_TO_FILE=1            # 动作模式默认落盘；--check 这类纯检测不建文件（防刷目录；判定见参数解析后）
maybe_detach_log() {
  [[ -n "$DETACH_LOG" ]] && return 0
  # 纯检测模式（--check）且未脱离：只回显、不建日志文件（watchdog/手工轮询不制造垃圾）
  [[ "$DETACHED_TO_LOG" == "1" || "$STAGE_TO_FILE" == "1" ]] || return 0
  mkdir -p "$NF_HOME/logs" 2>/dev/null
  DETACH_LOG="$NF_HOME/logs/restart-detach-$(date +%Y%m%d-%H%M%S)-$$.log"
  if : > "$DETACH_LOG" 2>/dev/null; then
    printf '%s\n' "$DETACH_LOG" > "$NF_HOME/logs/restart-detach-latest.path" 2>/dev/null
  else
    DETACH_LOG=""    # 日志目录不可写: 退回原行为（不改其它语义）
  fi
  return 0
}
# 逐阶段记账：时间戳 + pid + 阶段文本；未脱离时同时回显 stdout（交互面零变化）
stage() {
  maybe_detach_log
  local line
  line="$(date '+%Y-%m-%d %H:%M:%S') [$$] $*"
  [[ -n "$DETACH_LOG" ]] && printf '%s\n' "$line" >> "$DETACH_LOG" 2>/dev/null
  [[ "$DETACHED_TO_LOG" == "1" ]] || printf '%s\n' "$line"
}

IDLE_SECS=180              # S1 日志静默阈值
TASK_MMIN=10               # S4 任务流转冷却（分钟）
STALE_RUN_MIN=30           # S3 running 陈旧豁免（分钟）
OBSERVE_SECS=300           # 观察窗时长
OBSERVE_STEP=30            # 观察窗复查步长
MODE="check"               # 默认只检测不动作（安全）; 重启必须显式: hot | canary | watch | wait-idle | restart-if-idle
                           # v4.4: hot 为主路径；force 解析期映射到 hot（同流程，FORCE_ALIAS 记原始旗标）
FORCE_ALIAS=0              # 请求字面为 --force（v4.4 语义已收敛到 --hot，仅用于提示文案）
MAX_WAIT_MIN=60
DRY_RUN=0
NO_COMPILE=0               # R4 逃生舱: --force --no-compile 显式跳过编译预检
# R2/R3 时间预算（依据报告: macOS 2×MSL=30s；JVM 优雅关机常 >10s；热启动 ~20s；冷编译可达数分钟）
PROC_WAIT_SECS=45          # TERM 后进程表等待上限（超时 KILL 升级）
TW_WAIT_SECS=45            # TIME_WAIT 排空等待上限（2×MSL=30s + 余量）
READY_HARD_CAP=900         # 就绪等待硬上限（报告 P1: 300s 对冷编译不足）
READY_IDLE_BONUS_CAP=1200  # 编译持续活跃时的总上限
READY_NO_PROGRESS=120      # 输出停滞超过该秒数且达硬上限 → 放弃
SPAWN_GRACE=30             # sbt 启动宽限（进程瞬死但可能正在 detach/交接）
SBT_PID=""                 # R3: spawn 的 sbt 子进程
PID_SET=""                 # R2: 杀前进程树快照（放弃路径清扫用）
LAST_SNAPSHOT=""
INTERRUPTED_LIST=""        # v4.4 D: 重启前快照的在册 delegate 会话清单（成功通知/报告附带）
# v4.6「已杀、未起」窗口标志——必须在 EXIT trap 挂载点(下方 trap 行)之前初始化：
# trap 早于 v4.6 函数段生效，任何早退（helper 缺失 exit 1 等）都会触发 trap 读这些变量，
# 未初始化 + set -u ⇒ 在 trap 里二次崩溃。三处都带 :- 兜底，双保险。
LEG_WINDOW=0        # 1 = 正处于「已杀、未起」窗口
IN_ABORT_GUARD=0    # 1 = 正在 EXIT 兜底内执行（防测试钩子重入 / 防递归）
ABORT_MARKER=""     # 本轮兜底 marker 路径（空 = 未触发）
ABORT_READY_WAIT=15 # 兜底 spawn 后等新腿绑定的上限（秒）；超时即如实记「未在跑」

args=("$@")
for (( i=0; i<${#args[@]}; i++ )); do
  case "${args[$i]}" in
    --check)      MODE="check" ;;
    --hot)        MODE="hot" ;;
    --canary)     MODE="canary" ;;
    --watch)      MODE="watch"; MAX_WAIT_MIN=1440 ;;
    --force)      MODE="hot"; FORCE_ALIAS=1 ;;   # v4.4 B: force 语义收敛 = 等同 --hot（编译预检+canary 全保留）
    --wait-idle)  MODE="wait-idle" ;;
    --restart-if-idle) MODE="restart-if-idle" ;;   # R2 回炉（2026-09-22 F1）：解析环补臂——此前旗标被静默吞掉、MODE 落回 check ⇒ watchdog Stage1 优雅入口不可达（case 臂 restart-if-idle 成死代码）
    --idle-secs)  IDLE_SECS="${args[$((i+1))]:-180}" ;;
    -m)           MAX_WAIT_MIN="${args[$((i+1))]:-60}" ;;
    --dry-run)    DRY_RUN=1 ;;
    --no-compile) NO_COMPILE=1 ;;
    --preflight-only) MODE="preflight-only" ;;   # v4.5 M2: 只读编译预检（自检/体检腿）
  esac
done
# 纯检测模式（--check）不建日志文件（watchdog/手工高频调用，防刷目录）；必须在 dup2 之前判定，
# 且必须在本行之后（此处 MODE 才解析完——放在变量声明区会撞 set -u unbound）。
[[ "$MODE" == "check" ]] && STAGE_TO_FILE=0

now_ts()  { date +%s; }
ts_str()  { date "+%Y-%m-%d %H:%M:%S"; }
# v4.7: 前端四个原语改为 adapter 委托——判定语义不变，实现按平台（mac: BSD stat/lsof/kill）。
log_age() { local t; t=$(os_mtime "$LOG" 2>/dev/null); [[ -n "$t" ]] || { echo 999999; return 0; }; echo $(( $(now_ts) - t )); }
pid_on_port() { os_pid_on_port "$1"; }
ps_alive() { os_alive "$1"; }

# ---------- 缺陷 A（v4.1 2026-09-01）：脱离 Nebflow 实例进程树/会话/进程组 ----------
# 仅当脚本处于实例进程树内时 daemonize（判定只查 ppid 树，不查会话/组相等——launchd 会话下
# 所有进程同会话，会误伤 watchdog 的同步调用：watchdog 依赖 bash 同步等待重启完成）。
# v4.7: 判定与「已脱离」判据都收进 adapter（mac = ppid==1；Windows 无收养语义，用标记）。
in_instance_tree() { os_in_instance_tree "$PORT"; }
if ! os_self_is_detached \
   && { [[ "${NEBFLOW_RESTART_FORCE_DETACH:-0}" == "1" ]] || in_instance_tree; }; then
  # ppid==1（已被 launchd 收养）即已脱离实例树，不得再 daemonize——否则 FORCE_DETACH 下
  # 每次 re-exec 都满足条件 → exec 死循环（2026-09-01 隔离验证实测）
  echo "[detach] 脚本处于实例进程树内（或 FORCE_DETACH）——daemonize 脱离（fork→reparent→setsid→exec）"
  os_daemonize_self "$SELF_PATH" "$@"
fi
trap '' PIPE   # daemonize 后 Bash 工具管道可能已关闭：忽略 SIGPIPE，防「首个 echo 即死」

# ---------- v4.5 M2: 脱离调用方管道，自持日志 ----------
# 判据: 已脱离 ⇒ stdout/stderr 仍是**调用方管道**（daemonize helper 只 fork/setsid/exec，
# 未改 fd），该管道在调用方退出后无读者 → 写入静默丢弃（旧版 `trap '' PIPE` 后
# 「健康跑完只两行」）。修法: dup2 到日志文件，与控制台/管道彻底解耦。
if os_self_is_detached; then
  maybe_detach_log
  if [[ -n "$DETACH_LOG" ]]; then
    exec >> "$DETACH_LOG" 2>&1
    DETACHED_TO_LOG=1
    stage "[detach] 已脱离调用方管道: pid=$$ ppid=$(os_ppid "$SELF_PID")，日志=${DETACH_LOG}"
  fi
else
  stage "[entry] 未脱离调用方（pid=${SELF_PID}）——仍回显 stdout，同时记账"
fi

# sbt 收口（v4.5 M2 顺带；2026-11-04 本机设置剥离批改为无假设的优雅降级）：
#   ~/.stand/bin/sbt 存在（本机设置层可能在那里放了包装垫片）⇒ 用它；
#   不存在 ⇒ 用 PATH 解析出的系统 sbt；两者都没有 ⇒ 明说缺失并让预检自然失败。
# 本脚本只**消费**那个位置，不检测它的实现、不依赖它存在。
if [[ -z "$SBT_BIN" ]]; then
  SBT_BIN="$(os_default_sbt)"   # v4.7: 候选位置按平台回答（mac: ~/.stand/bin/sbt → PATH；win: PATH）
fi
stage "[entry] sbt=${SBT_BIN}（本机垫片存在则用之，否则系统 sbt；产品不假设其存在）"

# R5: 动作模式入口——暂停 watchdog（watchdog.sh 每轮检查该标志，见其注释「维护开关」）。
# 所有出口经下方 EXIT trap 自动删除；绝不在杀树之后才 touch（防止竞态窗口）。
begin_action_mode() {
  mkdir -p "$NF_HOME/logs"
  touch "$PAUSE_FLAG"
  echo "[watchdog] 已暂停 watchdog（touch ${PAUSE_FLAG}；脚本退出时经 trap 自动恢复）"
}
cleanup_on_exit() {
  local rc="${1:-0}" line="${2:-?}"
  # v4.6: 先跑「已杀、未起」兜底（仅窗口内动作），再恢复 watchdog 暂停旗标。
  # 顺序刻意: 兜底 spawn 期间 watchdog 仍处暂停态，不让它插手重启的半成品状态。
  # 健壮性: 标志与函数都可能在早退场景下尚不存在（trap 挂载点早于 v4.6 函数段）⇒ 双守卫。
  if [[ "${LEG_WINDOW:-0}" == "1" ]] && declare -f abort_guard >/dev/null 2>&1; then
    abort_guard "$rc" "$line"
  fi
  if [[ -f "$PAUSE_FLAG" ]]; then
    rm -f "$PAUSE_FLAG"
    echo "[watchdog] 已恢复 watchdog（删除 ${PAUSE_FLAG}）"
  fi
}
# v4.6: 透传 $?(退出码) 与 $LINENO(bash 3.2 在 EXIT trap 里给出崩溃行近似值) 给兜底记录。
trap 'cleanup_on_exit "$?" "$LINENO"' EXIT
trap 'echo "[signal] 收到中断信号，清理退出"; exit 130' INT TERM HUP

# ---------- 四信号检测（返回 0=全空闲，1=忙；输出诊断到 stdout） ----------
sig_log()   { local a; a=$(log_age); if (( a >= IDLE_SECS )); then echo "S1:log GREEN(${a}s)"; return 0; else echo "S1:log RED(${a}s)"; return 1; fi; }
sig_mail()  {
  local f busy=0
  while IFS= read -r f; do
    [[ -z "$f" ]] && continue
    # 内容非 "[]" 视为有待投递
    if ! grep -q '^\[\]$' "$f" 2>/dev/null; then
      if [[ $(os_size "$f" 2>/dev/null || echo 0) -gt 4 ]]; then
        echo "S2:mail RED(${f#$NF_HOME/sessions/})"; busy=1; return 1
      fi
    fi
  done < <(find "$NF_HOME/sessions" -name "mail-queue.json" -type f 2>/dev/null)
  echo "S2:mail GREEN(队列全空)"; [[ $busy == 0 ]]
}
sig_sub()   {
  local f st m age stale=0 running=0
  while IFS= read -r f; do
    [[ -z "$f" ]] && continue
    st=$(grep -o '"status"[[:space:]]*:[[:space:]]*"[^"]*"' "$f" 2>/dev/null | head -1 | grep -o '"[^"]*"$' | tr -d '"')
    [[ "$st" == "running" ]] || continue
    m=$(os_mtime "$f" 2>/dev/null) || continue
    age=$(( $(now_ts) - m ))
    if (( age > STALE_RUN_MIN * 60 )); then
      stale=$((stale+1))   # 陈旧 running：subagent 状态 bug 或真死任务，忽略但记数
    else
      running=$((running+1))
      echo "S3:sub RED(${f#$NF_HOME/subagent-tasks/} ${age}s)"; return 1
    fi
  done < <(find "$NF_HOME/subagent-tasks" -mindepth 2 -name "*.json" -type f 2>/dev/null)
  echo "S3:sub GREEN(running=0 陈旧忽略=${stale})"; [[ $running == 0 ]]
}
sig_tasks() {
  local n
  n=$(find "$NF_HOME/tasks" -name "*.json" -type f -mmin -${TASK_MMIN} 2>/dev/null | grep -v highwatermark | wc -l | tr -d ' ')
  if [[ "$n" == "0" ]]; then echo "S4:tasks GREEN(${TASK_MMIN}min 无流转)"; return 0
  else echo "S4:tasks RED(近${TASK_MMIN}min 有 ${n} 个任务文件更新)"; return 1; fi
}

is_all_idle() {
  local d1 d2 d3 d4 ok=0
  d1=$(sig_log)  || ok=1
  d2=$(sig_mail) || ok=1
  d3=$(sig_sub)  || ok=1
  d4=$(sig_tasks)|| ok=1
  echo "$d1 | $d2 | $d3 | $d4"
  return $ok
}

status_line() {
  local age pid wd
  age=$(log_age); pid=$(pid_on_port $PORT)
  wd=$( [[ -f "$PAUSE_FLAG" ]] && echo "watchdog=暂停中" || echo "watchdog=守望中" )
  echo "$(ts_str) log_age=${age}s port_pid=${pid:-none} $( [[ -n "$pid" ]] && echo "uptime=$(os_etime "$pid")" ) $wd"
}

# ---------- 观察期：连续 OBSERVE_SECS 全绿才算真空闲 ----------
observe_idle() {
  echo "[observe] 四信号全绿，进入 ${OBSERVE_SECS}s 观察窗（每 ${OBSERVE_STEP}s 复查，转红即重置）"
  local green_since=-1
  while :; do
    if is_all_idle > /dev/null; then
      if (( green_since < 0 )); then green_since=$(now_ts); fi
      if (( $(now_ts) - green_since >= OBSERVE_SECS )); then
        echo "[observe] ✓ 观察窗期满仍全绿"; return 0
      fi
    else
      if (( green_since >= 0 )); then echo "[observe] ✗ 信号转红，重置观察窗"; fi
      green_since=-1
    fi
    sleep $OBSERVE_STEP
  done
}

# ---------- 预检 1: 编译 ----------
preflight_compile() {
  stage "[preflight] 开始: sbt compile（编译不过绝不重启）"
  cd "$NEBFLOW_DIR" || { stage "[preflight] ✗ 目录不存在: ${NEBFLOW_DIR}"; exit 1; }
  if "$SBT_BIN" -batch compile > "$PREFLIGHT_OUT" 2>&1; then
    stage "[preflight] ✓ 编译通过"
  else
    stage "[preflight] ✗ 编译失败 —— 保留旧实例，放弃重启"
    stage "[preflight] 日志: ${PREFLIGHT_OUT}，尾 5 行:"
    tail -5 "$PREFLIGHT_OUT" 2>/dev/null | while IFS= read -r l; do stage "[preflight]   | ${l}"; done
    stage "终态: 失败（编译预检未过——失败原因见上方日志尾行与 ${DETACH_LOG:-$PREFLIGHT_OUT}）"
    exit 1
  fi
}

# ---------- v4.8: 状态机 / 候选指纹 / 启动形态 / 退出路径 / 回滚 ----------
# 全部逻辑都在本文件（唯一编排）；adapter 只提供原语（os_sha256 / os_jar_launchable）。

# 四段可核验状态（吸收 #3310 b331a452b 的 stage+recoveryPoint+generation+error 落盘形状）:
# 只记**本代**（GEN_ID 唯一）。用途: (a) 事后判读「停到哪一步、为什么失败」；(b) 同代已
# 终态不重放（abort 兜底先读它，绝不再 spawn 第二次）。
state_write() {
  local phase="$1" recovery="$2" detail="${3:-}"
  "$(os_python)" - "$STATE_FILE" "${GEN_ID}" "${phase}" "${recovery}" "${detail}" "$(ts_str)" "${SELF_PID}" <<'PYEOF' 2>/dev/null
import json, sys
path, gen, phase, recovery, detail, at, pid = sys.argv[1:8]
json.dump({"schema": 1, "generation": gen, "phase": phase, "recoveryPoint": recovery,
           "detail": detail, "at": at, "pid": pid},
          open(path, "w", encoding="utf-8"), ensure_ascii=False)
PYEOF
  return 0
}

# 读本代已落盘的 phase（读不到 = 空串 = 无状态）。
state_phase() {
  "$(os_python)" - "$STATE_FILE" <<'PYEOF' 2>/dev/null
import json, sys
try:
    print(json.load(open(sys.argv[1], encoding="utf-8")).get("phase", ""))
except Exception:
    print("")
PYEOF
}

gen_init() { GEN_ID="$(date +%Y%m%d-%H%M%S)-$$"; }
sha256_of() { os_sha256 "$1" 2>/dev/null; }

# 绝对化一个文件路径（失败就原样返回）。为什么必须: 指纹/身份/回滚点都按路径比对，而
# 相对路径会被子进程按**它自己的 cwd** 解析——同一份产物两个拼法会让校验看似通过实则
# 比的是另一个文件（或干脆读不到）。
normalize_path() {
  local p="$1" d b
  [[ -n "$p" ]] || { echo ""; return 0; }
  d=$(cd "$(dirname "$p")" 2>/dev/null && pwd) || { echo "$p"; return 0; }
  b=$(basename "$p")
  echo "${d%/}/${b}"
}

# 某个活的 pid 正在服务的 jar（取自它自己的命令行——不看版本号、不看安装指针）。
# 两种装机 argv 都认: 守护子进程 `-cp <jar> nebflow.Main …`（现网实测形态）与
# 控制台面 `-jar <jar>`（stand.cmd 入口形态）。
jar_path_of_pid() {
  local pid="$1" cmd
  cmd=$(os_pid_cmdline "$pid" 2>/dev/null) || return 0
  [[ -n "$cmd" ]] || return 0
  printf '%s\n' "$cmd" | awk '{ for (i = 1; i < NF; i++) if ($i == "-jar" || $i == "-cp") { print $(i + 1); exit } }'
}

# 「起什么」的唯一回答（唯一 spawn 点与唯一 canary 点共用）。返回值放在 APP_ARGV。
#   sbt: v4.7 及以前逐字不变（源码树形态）
#   jar: 与 ops/bin/stand.cmd 同一 JVM 旗标集 + DaemonSpawn 同一子进程 argv（装机形态）
app_launch_argv() {
  local port="$1" home="$2" batch="${3:-0}"
  APP_ARGV=()
  case "${LAUNCH_FORM}" in
    sbt)
      # v4.7 逐字: canary 带 -batch（隔离验证不起交互 shell），新腿不带（历史形状）。
      if [[ "$batch" == "1" ]]; then
        APP_ARGV=("${SBT_BIN}" -batch "run --port ${port}")
      else
        APP_ARGV=("${SBT_BIN}" "run --port ${port}")
      fi
      ;;
    jar)
      # 与**实际装机形态**逐字同形（2026-11-29 实测的现网 argv，来源 = 运行中实例的
      # 命令行）:
      #   java --add-opens=java.base/java.lang=ALL-UNNAMED -cp <assembly.jar>
      #        nebflow.Main --home <home> --port <port> --daemon-child
      # 不改成 `-jar`：`-jar` 是 CLI 控制台面（stand.cmd 的入口），守护子进程一直是
      # `-cp <jar> nebflow.Main`；两者都能起，但「同实际装机形态」只认后者。
      APP_ARGV=("${JAVA_BIN}"
        --add-opens=java.base/java.lang=ALL-UNNAMED
        -cp "${CANDIDATE_JAR}"
        nebflow.Main
        --home "${home}" --port "${port}" --daemon-child)
      ;;
    *)
      return 1
      ;;
  esac
  return 0
}

java_major() {
  local out
  out=$("${JAVA_BIN}" -version 2>&1) || return 1
  printf '%s\n' "$out" | awk -F'"' '/version/ { split($2, v, "."); print v[1]; exit }'
}

# 交权前闸 ①②: 装机形态可起 + java>=21 + 候选指纹核对。任一不过 ⇒ exit 2，旧实例零信号。
preflight_candidate() {
  local why sha major
  stage "[candidate] 形态=${LAUNCH_FORM}（sbt=源码树 / jar=装机形态——同一编排，只换启动 argv）"
  if [[ "${LAUNCH_FORM}" == "sbt" ]]; then
    state_write preflight "${RECOVERY_POINT}" "form=sbt"
    return 0
  fi
  why=$(os_jar_launchable "${JAVA_BIN}" "${CANDIDATE_JAR}" 2>&1) || {
    stage "[candidate] ✗ 装机形态不可起: ${why}"
    state_write preflight-failed "${RECOVERY_POINT}" "launcher: ${why}"
    stage "终态: 失败（交权前闸：装机形态不可起——${why}；旧实例未动）"
    exit 2
  }
  major=$(java_major)
  if [[ -z "$major" || "$major" -lt 21 ]]; then
    stage "[candidate] ✗ JVM 版本不足: java=${JAVA_BIN} major=${major:-unknown}（产品面要求 21+）"
    state_write preflight-failed "${RECOVERY_POINT}" "java major ${major:-unknown} < 21"
    stage "终态: 失败（交权前闸：JVM < 21；旧实例未动）"
    exit 2
  fi
  if [[ -z "${CANDIDATE_SHA}" ]]; then
    stage "[candidate] ✗ 未给期望指纹（NEBFLOW_RESTART_CANDIDATE_SHA256）——没指纹就没有身份，不交权"
    state_write preflight-failed "${RECOVERY_POINT}" "missing candidate sha256"
    stage "终态: 失败（交权前闸：缺候选指纹；旧实例未动）"
    exit 2
  fi
  sha=$(sha256_of "${CANDIDATE_JAR}")
  if [[ -z "$sha" || "$sha" != "${CANDIDATE_SHA}" ]]; then
    stage "[candidate] ✗ 指纹不符: 实测=${sha:-unreadable} 期望=${CANDIDATE_SHA}（不相等的产物就不是同一个包）"
    state_write preflight-failed "${RECOVERY_POINT}" "fingerprint ${sha:-unreadable} != ${CANDIDATE_SHA}"
    stage "终态: 失败（交权前闸：候选指纹不符；旧实例未动）"
    exit 2
  fi
  CANDIDATE_SHA_ACTUAL="$sha"
  stage "[candidate] ✓ 装机形态可起 java=${JAVA_BIN} major=${major}；指纹核对通过 sha256=${sha}；jar=${CANDIDATE_JAR}"
  state_write preflight "${RECOVERY_POINT}" "form=jar sha=${sha}"
}

# 从 CANDIDATE_JAR 文件名提取目标版本号（stand-assembly-<V>.jar / nebflow-assembly-<V>.jar）。
extract_target_version() {
  if [[ -n "${TARGET_VERSION}" ]]; then
    printf '%s' "${TARGET_VERSION}"
    return 0
  fi
  if [[ -z "${CANDIDATE_JAR}" ]]; then
    return 0
  fi
  local base ver
  base="${CANDIDATE_JAR##*/}"
  ver="${base#*-assembly-}"
  if [[ "${ver}" != "${base}" && "${ver}" == *.jar ]]; then
    ver="${ver%.jar}"
    TARGET_VERSION="${ver}"
    printf '%s' "${TARGET_VERSION}"
  fi
}

# 解析当前 PATH 命中的 CLI 安装目录（Windows: %LOCALAPPDATA%\stand；Unix: which stand 所在目录）。
# 隔离端口（非 6138）且未显式注入 NEBFLOW_RESTART_CLI_DIR 时跳过，避免污染本机全局 CLI 目录。
resolve_cli_install_dir() {
  if [[ "${SKIP_CLI_SYNC}" == "1" || "${CLI_INSTALL_DIR}" == "none" ]]; then
    return 1
  fi
  if [[ -n "${CLI_INSTALL_DIR}" ]]; then
    CLI_INSTALL_DIR="$(normalize_path "${CLI_INSTALL_DIR}")"
    return 0
  fi
  if [[ "${PORT}" != "6138" && "${VERIFY_DUAL}" != "1" ]]; then
    return 1
  fi
  local hit=""
  if command -v stand.cmd >/dev/null 2>&1; then
    hit="$(command -v stand.cmd)"
  elif command -v stand >/dev/null 2>&1; then
    hit="$(command -v stand)"
  elif command -v cmd.exe >/dev/null 2>&1; then
    hit="$(MSYS_NO_PATHCONV=1 cmd.exe /c where stand 2>/dev/null | head -n 1 | tr -d '\r')"
  fi
  if [[ -n "${hit}" ]]; then
    hit="$(normalize_path "${hit}")"
    CLI_INSTALL_DIR="${hit%/*}"
    return 0
  fi
  if [[ -n "${LOCALAPPDATA:-}" ]]; then
    local win_dir
    win_dir="$(normalize_path "${LOCALAPPDATA}")/stand"
    if [[ -d "${win_dir}" ]]; then
      CLI_INSTALL_DIR="${win_dir}"
      return 0
    fi
  fi
  if [[ -d "${NF_HOME}/bin" ]]; then
    CLI_INSTALL_DIR="${NF_HOME}/bin"
    return 0
  fi
  return 1
}

# 防回滚双同步: 热切前将目标产包同步落盘到 CLI 安装目录，维护 current-version，并保留旧包备份。
sync_cli_install_dir() {
  [[ "${LAUNCH_FORM}" == "jar" ]] || return 0
  [[ -n "${CANDIDATE_JAR}" && -r "${CANDIDATE_JAR}" ]] || return 0
  extract_target_version >/dev/null
  if ! resolve_cli_install_dir; then
    stage "[cli-sync] 跳过 CLI 安装目录同步（port=${PORT}，skip=${SKIP_CLI_SYNC}，cli_dir=${CLI_INSTALL_DIR:-auto}）"
    return 0
  fi
  if [[ -z "${TARGET_VERSION}" ]]; then
    stage "[cli-sync] ✗ 无法从 ${CANDIDATE_JAR} 提取目标版本号（请设置 NEBFLOW_RESTART_TARGET_VERSION）"
    state_write preflight-failed "${RECOVERY_POINT}" "missing target version for cli sync"
    stage "终态: 失败（交权前闸：缺目标版本号，无法同步 CLI 安装目录；旧实例未动）"
    exit 2
  fi
  mkdir -p "${CLI_INSTALL_DIR}" 2>/dev/null || {
    stage "[cli-sync] ✗ 无法创建 CLI 安装目录: ${CLI_INSTALL_DIR}"
    state_write preflight-failed "${RECOVERY_POINT}" "cli dir mkdir failed"
    stage "终态: 失败（交权前闸：CLI 安装目录不可写；旧实例未动）"
    exit 2
  }
  if [[ -f "${CLI_INSTALL_DIR}/current-version" ]]; then
    CLI_PREV_VERSION="$(tr -d '\r\n' < "${CLI_INSTALL_DIR}/current-version" 2>/dev/null || true)"
    CLI_PREV_VERSION_EXISTED=1
    if [[ -n "${CLI_PREV_VERSION}" ]]; then
      printf '%s\n' "${CLI_PREV_VERSION}" > "${CLI_INSTALL_DIR}/previous-version.tmp.$$" 2>/dev/null && \
        mv -f "${CLI_INSTALL_DIR}/previous-version.tmp.$$" "${CLI_INSTALL_DIR}/previous-version" 2>/dev/null || true
    fi
  fi
  local cand_base dest_dir dest_jar existing_sha backup_dir copied_sha
  cand_base="${CANDIDATE_JAR##*/}"
  if [[ -d "${CLI_INSTALL_DIR}/versions" ]]; then
    dest_dir="${CLI_INSTALL_DIR}/versions/${TARGET_VERSION}"
    mkdir -p "${dest_dir}" 2>/dev/null || {
      stage "[cli-sync] ✗ 无法创建版本目录: ${dest_dir}"
      state_write preflight-failed "${RECOVERY_POINT}" "cli version dir mkdir failed"
      stage "终态: 失败（交权前闸：CLI 版本目录不可写；旧实例未动）"
      exit 2
    }
    dest_jar="${dest_dir}/${cand_base}"
  else
    dest_jar="${CLI_INSTALL_DIR}/${cand_base}"
  fi
  # 同名产包若已存在且 SHA 不同，先备份到 backups/jar-sync-<ts>/ 再覆盖（旧版本 jar 原样保留作备份）。
  if [[ -f "${dest_jar}" ]]; then
    existing_sha="$(sha256_of "${dest_jar}")"
    if [[ -n "${existing_sha}" && "${existing_sha}" != "${CANDIDATE_SHA_ACTUAL}" ]]; then
      backup_dir="${CLI_INSTALL_DIR}/backups/jar-sync-$(date +%Y%m%d-%H%M%S)"
      mkdir -p "${backup_dir}" 2>/dev/null && cp -p "${dest_jar}" "${backup_dir}/${cand_base}" 2>/dev/null || {
        stage "[cli-sync] ✗ 无法备份既有 CLI jar: ${dest_jar}"
        state_write preflight-failed "${RECOVERY_POINT}" "cli backup failed"
        stage "终态: 失败（交权前闸：CLI 旧包备份失败；旧实例未动）"
        exit 2
      }
      stage "[cli-sync] 已备份既有 CLI 包: ${backup_dir}/${cand_base} (sha256=${existing_sha})"
    fi
  fi
  if [[ -f "${dest_jar}" && "$(sha256_of "${dest_jar}")" == "${CANDIDATE_SHA_ACTUAL}" ]]; then
    stage "[cli-sync] CLI 目录已存在同指纹产包: ${dest_jar}"
  else
    cp "${CANDIDATE_JAR}" "${dest_jar}.tmp.$$" 2>/dev/null || {
      rm -f "${dest_jar}.tmp.$$" 2>/dev/null || true
      stage "[cli-sync] ✗ 复制产包到 CLI 目录失败: ${dest_jar}"
      state_write preflight-failed "${RECOVERY_POINT}" "cli jar copy failed"
      stage "终态: 失败（交权前闸：CLI 产包同步失败；旧实例未动）"
      exit 2
    }
    copied_sha="$(sha256_of "${dest_jar}.tmp.$$")"
    if [[ -z "${copied_sha}" || "${copied_sha}" != "${CANDIDATE_SHA_ACTUAL}" ]]; then
      rm -f "${dest_jar}.tmp.$$" 2>/dev/null || true
      stage "[cli-sync] ✗ CLI 同步产包指纹不符: ${copied_sha:-empty} != ${CANDIDATE_SHA_ACTUAL}"
      state_write preflight-failed "${RECOVERY_POINT}" "cli jar sha mismatch"
      stage "终态: 失败（交权前闸：CLI 同步产包校验失败；旧实例未动）"
      exit 2
    fi
    mv -f "${dest_jar}.tmp.$$" "${dest_jar}" 2>/dev/null || {
      rm -f "${dest_jar}.tmp.$$" 2>/dev/null || true
      stage "[cli-sync] ✗ 落盘 CLI 产包失败: ${dest_jar}"
      state_write preflight-failed "${RECOVERY_POINT}" "cli jar rename failed"
      stage "终态: 失败（交权前闸：CLI 产包落盘失败；旧实例未动）"
      exit 2
    }
  fi
  printf '%s\n' "${TARGET_VERSION}" > "${CLI_INSTALL_DIR}/current-version.tmp.$$" 2>/dev/null && \
    mv -f "${CLI_INSTALL_DIR}/current-version.tmp.$$" "${CLI_INSTALL_DIR}/current-version" 2>/dev/null || {
    rm -f "${CLI_INSTALL_DIR}/current-version.tmp.$$" 2>/dev/null || true
    stage "[cli-sync] ✗ 写入 CLI current-version 失败: ${CLI_INSTALL_DIR}/current-version"
    state_write preflight-failed "${RECOVERY_POINT}" "cli current-version write failed"
    stage "终态: 失败（交权前闸：CLI current-version 写入失败；旧实例未动）"
    exit 2
  }
  CLI_SYNC_DONE=1
  CLI_SYNCED_JAR="${dest_jar}"
  stage "[cli-sync] ✓ 已同步产包到 CLI 安装目录: ${dest_jar}（current-version=${TARGET_VERSION}, sha256=${CANDIDATE_SHA_ACTUAL}）"
}

restore_cli_install_dir() {
  [[ "${CLI_SYNC_DONE}" == "1" ]] || return 0
  if [[ "${CLI_PREV_VERSION_EXISTED}" == "1" && -n "${CLI_PREV_VERSION}" ]]; then
    printf '%s\n' "${CLI_PREV_VERSION}" > "${CLI_INSTALL_DIR}/current-version.tmp.$$" 2>/dev/null && \
      mv -f "${CLI_INSTALL_DIR}/current-version.tmp.$$" "${CLI_INSTALL_DIR}/current-version" 2>/dev/null || true
    stage "[rollback] ✓ 已恢复 CLI current-version=${CLI_PREV_VERSION}"
  fi
}

# 双核验门禁: 热切完成后同时校验 ① /api/health version 与目标一致 且 ② 终端 stand version 与目标一致。
verify_dual_version_gate() {
  local vport="$1"
  extract_target_version >/dev/null
  if [[ -z "${TARGET_VERSION}" ]]; then
    return 0
  fi
  if [[ "${PORT}" != "6138" && "${CLI_SYNC_DONE}" != "1" && "${VERIFY_DUAL}" != "1" ]]; then
    return 0
  fi
  local health_json health_ver cli_cmd cli_out cli_ver
  health_json="$(curl -fsS -m 5 "http://127.0.0.1:${vport}/api/health" 2>/dev/null || true)"
  health_ver="$("$(os_python)" -c 'import json, sys; print((json.loads(sys.argv[1]).get("version") or "").strip())' "${health_json}" 2>/dev/null || true)"
  if [[ -z "${health_ver}" || "${health_ver}" != "${TARGET_VERSION}" ]]; then
    stage "[verify] ✗ /api/health version 核验失败: 实测=${health_ver:-empty} 期望=${TARGET_VERSION}"
    if [[ "${LAUNCH_FORM}" == "jar" ]]; then
      rollback_to_known_good "health version mismatch: ${health_ver:-empty} != ${TARGET_VERSION}" "${vport}"
    else
      abandon_restart "health version mismatch: ${health_ver:-empty} != ${TARGET_VERSION}"
    fi
  fi
  if [[ "${SKIP_CLI_SYNC}" == "1" || "${CLI_INSTALL_DIR}" == "none" ]]; then
    stage "[verify] ✓ /api/health version=${health_ver}（CLI 核验已按配置跳过）"
    return 0
  fi
  cli_cmd="${CLI_BIN}"
  if [[ -z "${cli_cmd}" && -n "${CLI_INSTALL_DIR}" ]]; then
    if [[ -f "${CLI_INSTALL_DIR}/stand.cmd" ]]; then
      cli_cmd="${CLI_INSTALL_DIR}/stand.cmd"
    elif [[ -x "${CLI_INSTALL_DIR}/stand" ]]; then
      cli_cmd="${CLI_INSTALL_DIR}/stand"
    fi
  fi
  if [[ -z "${cli_cmd}" ]]; then
    cli_cmd="stand"
  fi
  if [[ "${cli_cmd}" == *.cmd || "${cli_cmd}" == *.bat || "${cli_cmd}" == *.CMD || "${cli_cmd}" == *.BAT ]]; then
    local win_cmd
    win_cmd="${cli_cmd}"
    if command -v cygpath >/dev/null 2>&1; then
      win_cmd="$(cygpath -w "${cli_cmd}" 2>/dev/null || printf '%s' "${cli_cmd}")"
    fi
    cli_out="$(MSYS_NO_PATHCONV=1 cmd.exe /c "\"${win_cmd}\" version" 2>&1 | tr -d '\r' || true)"
  elif command -v cmd.exe >/dev/null 2>&1 && [[ "$(command -v "${cli_cmd}" 2>/dev/null || true)" == *.cmd ]]; then
    cli_out="$(MSYS_NO_PATHCONV=1 cmd.exe /c "${cli_cmd} version" 2>&1 | tr -d '\r' || true)"
  else
    cli_out="$("${cli_cmd}" version 2>&1 | tr -d '\r' || true)"
  fi
  cli_ver="$("$(os_python)" -c '
import re, sys
lines = [ln.strip() for ln in (sys.argv[1] or "").splitlines() if ln.strip()]
val = ""
for ln in reversed(lines):
    m = re.match(r"^(?:stand|nebflow)\s+(\S+)$", ln)
    if m:
        val = m.group(1)
        break
    if re.match(r"^[0-9]{4}\.[0-9]{2}\.[0-9]{2}", ln):
        val = ln.split()[0]
        break
print(val)
' "${cli_out}" 2>/dev/null || true)"
  if [[ -z "${cli_ver}" || "${cli_ver}" != "${TARGET_VERSION}" ]]; then
    stage "[verify] ✗ 终端 stand version 核验失败: 实测=${cli_ver:-empty} 期望=${TARGET_VERSION} (cmd=${cli_cmd}, raw=${cli_out})"
    if [[ "${LAUNCH_FORM}" == "jar" ]]; then
      rollback_to_known_good "cli version mismatch: ${cli_ver:-empty} != ${TARGET_VERSION}" "${vport}"
    else
      abandon_restart "cli version mismatch: ${cli_ver:-empty} != ${TARGET_VERSION}"
    fi
  fi
  stage "[verify] ✓ 双核验门禁通过: /api/health version=${health_ver}, stand version=${cli_ver} (target=${TARGET_VERSION})"
}

# 旧腿身份与「可回滚到的可用旧包」——在任何 kill 之前采（kill 之后就不可证了）。

# boot 身份 = pid@进程创建时刻(epoch ms)。这是「这一刻这个 boot」的判据；**版本号不是身份**
# （同版号同产物在两次构建/两次安装里都会重复）。产品在部分启动形态下不写 .pid.meta，
# 因此进程创建时刻是唯一处处存在的判据。
boot_identity() {
  local pid="$1" start
  [[ -n "$pid" ]] || { echo "none"; return 0; }
  start=$(os_proc_start_ms "$pid" 2>/dev/null)
  echo "${pid}@${start:-unknown}"
}

# .pid.meta 登记的 boot（有则作为**附加**证据；没有就是空串——不是失败）。
meta_boot() {
  [[ -r "$NF_HOME/.pid.meta" ]] || { echo ""; return 0; }
  "$(os_python)" - "$NF_HOME/.pid.meta" <<'PYEOF' 2>/dev/null
import json, sys
try:
    d = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    d = {}
print("%s@%s" % (d.get("pid") or "", d.get("startedAt") or ""))
PYEOF
}
capture_old_leg() {
  local port="$1"
  OLD_LEG_PID=$(pid_on_port "$port")
  if [[ -z "${OLD_LEG_PID}" ]]; then
    stage "[identity] 端口 ${port} 无监听者（冷启动形态：无旧腿可回滚）"
    RECOVERY_POINT="none"
    return 0
  fi
  OLD_LEG_BOOT=$(boot_identity "${OLD_LEG_PID}")
  META_BOOT=$(meta_boot)
  OLD_JAR=$(jar_path_of_pid "${OLD_LEG_PID}")
  if [[ -n "${OLD_JAR}" && -r "${OLD_JAR}" ]]; then OLD_JAR_SHA=$(sha256_of "${OLD_JAR}"); fi
  if [[ -n "${ROLLBACK_JAR}" && -r "${ROLLBACK_JAR}" ]]; then
    RECOVERY_POINT="${ROLLBACK_JAR}"
    stage "[identity] 回滚点 = 显式指定的旧包 ${ROLLBACK_JAR}"
  elif [[ -n "${OLD_JAR}" && -r "${OLD_JAR}" ]]; then
    RECOVERY_POINT="${OLD_JAR}"
    stage "[identity] 回滚点 = 旧实例正在服务的包（命令行反推）"
  else
    RECOVERY_POINT="none"
    stage "[identity] ⚠ 无可用回滚点（旧实例命令行读不到 jar，且未给 ROLLBACK_JAR）——交权后失败只能如实记「已停未起」"
  fi
  stage "[identity] 旧腿 pid=${OLD_LEG_PID} boot=${OLD_LEG_BOOT} meta=${META_BOOT:-none} jar=${OLD_JAR:-unknown} sha=${OLD_JAR_SHA:-unknown}"
  state_write accept "${RECOVERY_POINT}" "old pid=${OLD_LEG_PID} boot=${OLD_LEG_BOOT} sha=${OLD_JAR_SHA:-unknown}"
}

# 读取本机 owner 凭据（$NF_HOME/auth.json）。凭据只走内存/stdin，严禁进入命令行参数、日志或证据。
read_owner_token() {
  local auth_file="${NF_HOME}/auth.json"
  [[ -r "$auth_file" ]] || return 1
  local token
  token=$(tr -d '"' < "$auth_file" 2>/dev/null | tr -d '[:space:]')
  [[ -n "$token" ]] || return 1
  printf '%s' "$token"
}

# 在带排水门能力探测（GET，零副作用）。curl 缺失/超时/无门 ⇒ 非 0。
stop_door_probe() {
  local port="$1" body
  command -v curl >/dev/null 2>&1 || return 1
  body=$(curl -s -m 3 "http://127.0.0.1:${port}/api/shutdown" 2>/dev/null) || return 1
  case "$body" in
    *'"door":"drain-exit"'*) return 0 ;;
    *) return 1 ;;
  esac
}

# 交权前闸 ③: 退出路径自证。无门 + REQUIRE_GRACEFUL=1 ⇒ 不交权（首跳升级阻塞），旧实例零信号；
# 有门但缺本机 owner 凭据 ⇒ 失败关闭（exit 4），绝不降级强停。
preflight_exit_path() {
  local port="$1"
  if stop_door_probe "$port"; then
    if [[ "${STOP_MODE:-auto}" != "term" && "${STOP_MODE:-auto}" != "kill" ]] && ! read_owner_token >/dev/null; then
      stage "[exit] ✗ 旧实例已启用在带排水门，但缺少本机 owner 凭据（${NF_HOME}/auth.json）——失败关闭，拒绝交权或降级强停"
      state_write preflight-failed "${RECOVERY_POINT}" "exit-door=present; owner-credential=missing"
      stage "终态: 放弃（缺少本机 owner 凭据，拒绝降级强停；旧实例未动）"
      exit 4
    fi
    stage "[exit] ✓ 旧实例支持在带排水门（GET /api/shutdown: drain-exit）——交权走受支持的保存/排水/退出路径"
    state_write preflight "${RECOVERY_POINT}" "exit-door=present"
    return 0
  fi
  stage "[exit] ⚠ 旧实例无在带排水门（GET /api/shutdown 不是 drain-exit）"
  if [[ "${REQUIRE_GRACEFUL}" == "1" ]]; then
    stage "[exit]   Windows 分离 JVM 收不到控制台事件 ⇒ 无门时实际停机只能是硬杀（不写 shutdown-marker、在途节点不翻 interrupted）"
    stage "[exit] ✗ REQUIRE_GRACEFUL=1 ⇒ 本次不交权"
    state_write preflight-failed "${RECOVERY_POINT}" "no in-band drain door; REQUIRE_GRACEFUL=1"
    stage "终态: 放弃（首跳升级阻塞：现网旧包不支持受支持的保存/排水/退出路径；旧实例未动）"
    exit 3
  fi
  stage "[exit]   继续（STOP_MODE=${STOP_MODE}）: 退出走既有 TERM→KILL 梯次；可恢复性由「后继先证能起 + 交权后回滚 + boot 恢复扫描」承担（报告不计作优雅停机）"
  state_write preflight "${RECOVERY_POINT}" "exit-door=absent; graceful=declared-unavailable"
  return 0
}

# 退出动作: 有门就走门（返回 0 ⇒ 已受理，不并发 TERM；返回 1 ⇒ 无门或显式 term/kill；
# 返回 2 ⇒ 有门但缺凭据/401/403/非 2xx，必须失败关闭，严禁降级强停）。
stop_door_request() {
  local port="$1" mode token code body payload
  mode="${STOP_MODE:-auto}"
  [[ "$mode" == "kill" || "$mode" == "term" ]] && { STOP_ROUTE="term"; return 1; }
  if ! stop_door_probe "$port"; then STOP_ROUTE="absent"; return 1; fi
  if ! token=$(read_owner_token); then
    STOP_ROUTE="auth-missing"
    return 2
  fi
  # 后台任务生存边界批（作者令 2026-11-29）：交权 POST 带 `?intent=restart`——引擎
  # 停机门对重启意图先过「热重启阻断集」（等待型 ∪ persistent 服务型后台任务，
  # 本地+远端；复验裁定 2026-11-29：远端 persistent 重启后本侧等待/取消/结果腿
  # 全失，对端存活≠可接管），在跑即 409 fail-closed（body.detail 列明任务），
  # 本脚本沿用既有非 2xx ⇒ 失败关闭语义（绝不降级强停）。纯停机调用方（无
  # intent）不受影响。
  body=$(printf 'header = "Authorization: Bearer %s"\n' "$token" | \
    curl -s -m 10 -X POST -K - -w '\n%{http_code}' "http://127.0.0.1:${port}/api/shutdown?intent=restart" 2>/dev/null)
  code=$(printf '%s' "$body" | tail -n 1)
  payload=$(printf '%s' "$body" | sed '${d}')
  case "$code" in
    200|202|204) STOP_ROUTE="door"; return 0 ;;
    409)
      STOP_ROUTE="door-busy:bg-tasks-running"
      stage "[exit] ✗ 停机门拒绝重启（409）：在跑后台任务不可安全接管，失败关闭，旧实例未动"
      [[ -n "$payload" ]] && stage "[exit]   引擎明细: $payload"
      return 2 ;;
    401|403) STOP_ROUTE="door-rejected:${code}"; return 2 ;;
    *) STOP_ROUTE="door-failed:${code:-none}"; return 2 ;;
  esac
}

# 新腿身份: 新 boot（.pid.meta 的 pid+startedAt 必须与旧腿不同）+ 所服务 jar 的 SHA 必须
# 等于候选指纹。IDENTITY_WHY 带原因。1=不符（调用方据此回滚，不认「端口通就算成功」）。
leg_identity_ok() {
  local pid="$1" boot jar sha
  IDENTITY_WHY=""
  boot=$(boot_identity "$pid")
  # ① 旧腿必须已经真的退场（绝不在双活下宣布成功）。
  if [[ -n "${OLD_LEG_PID}" ]]; then
    if ps_alive "${OLD_LEG_PID}"; then
      IDENTITY_WHY="旧腿 pid=${OLD_LEG_PID} 仍在跑（双活），新腿 pid=${pid}"
      return 1
    fi
    # ② 换过 boot：pid@创建时刻必须与旧腿不同（同 pid 复用窗口也分得开）。
    if [[ "$boot" == "${OLD_LEG_BOOT}" ]]; then
      IDENTITY_WHY="boot 未变（新腿身份 ${boot} == 旧腿）——端口通了不等于换过 boot"
      return 1
    fi
  fi
  # ③ 产品写了 .pid.meta 时，它必须指同一个 pid（附加证据，不替代 ②）。
  local meta meta_pid
  meta=$(meta_boot)
  meta_pid="${meta%%@*}"
  if [[ -n "$meta_pid" && "$meta_pid" != "$pid" ]]; then
    IDENTITY_WHY=".pid.meta 指向 pid=${meta_pid}，监听者却是 pid=${pid}"
    return 1
  fi
  if [[ "${LAUNCH_FORM:-sbt}" != "jar" ]]; then
    stage "[identity] ✓ 新腿 pid=${pid} boot=${boot} meta=${meta:-none}（sbt 形态核 boot 与旧腿退场）"
    return 0
  fi
  # ④ 起的是候选：监听者命令行里的 jar 指纹必须等于候选指纹。
  jar=$(jar_path_of_pid "$pid")
  if [[ -z "$jar" ]]; then
    IDENTITY_WHY="读不到新腿 pid=${pid} 的命令行（无法证明它服务的是哪个包）"
    return 1
  fi
  sha=$(sha256_of "$jar")
  if [[ -z "$sha" || "$sha" != "${CANDIDATE_SHA_ACTUAL}" ]]; then
    IDENTITY_WHY="新腿服务 jar=${jar} sha=${sha:-unreadable} ≠ 候选指纹 ${CANDIDATE_SHA_ACTUAL:-unset}"
    return 1
  fi
  stage "[identity] ✓ 新腿 pid=${pid} boot=${boot} 服务 jar=${jar} sha=${sha}（= 候选指纹；身份按 SHA+boot，不按版本号）"
  return 0
}

# 交权后独立恢复: 坏候选隔离 → 按 SHA 复原已知可用旧包 → 受监督拉起 → 无版本断言健康闸。
# 这是「已停未起」的唯一出路；成功 = 本次切换失败但服务可用，失败 = 如实报「已停未起」。
rollback_to_known_good() {
  local reason="$1" vport="$2" point pidfile log i=0 listener code sha
  point="${RECOVERY_POINT}"
  vport="${vport:-$PORT}"
  pidfile="$LEG_PID_FILE"
  log="$SBT_OUT"
  stage "[rollback] ⚠ 交接失败（${reason}）——进入独立恢复腿"
  state_write rollback "${point}" "${reason}"
  restore_cli_install_dir
  if [[ -z "$point" || "$point" == "none" || ! -r "$point" ]]; then
    stage "[rollback] ✗ 无可用旧包（recoveryPoint=${point:-none}）——如实记「已停未起」，请人工拉起"
    state_write failed "none" "no recovery point: ${reason}"
    stage "终态: 失败（已停未起：交接失败且无可复原的旧包——${reason}）"
    exit 1
  fi
  # 旧包的指纹必须自证（回滚也不是「随便起一个」）。
  sha=$(sha256_of "$point")
  if [[ -n "${OLD_JAR_SHA}" && "$sha" != "${OLD_JAR_SHA}" ]]; then
    stage "[rollback] ✗ 回滚点指纹与旧腿不一致: ${sha} ≠ ${OLD_JAR_SHA}——不拿不明产物顶替"
    stage "终态: 失败（已停未起：回滚点指纹不符——${point}）"
    state_write failed "${point}" "rollback fingerprint mismatch"
    exit 1
  fi
  # 恢复意图落盘（可核：谁、什么时候、用哪个包、为什么）。
  "$(os_python)" - "$RECOVERY_INTENT" "$GEN_ID" "$point" "${sha:-unknown}" "$vport" "$reason" "$(ts_str)" <<'PYEOF' 2>/dev/null
import json, sys
path, gen, jar, sha, port, reason, at = sys.argv[1:8]
json.dump({"schema": 1, "generation": gen, "recoveryJar": jar, "recoverySha256": sha,
           "port": port, "reason": reason, "at": at}, open(path, "w", encoding="utf-8"), ensure_ascii=False)
PYEOF
  # 坏候选不删不改：只记下它不是本次要起的东西（绝不覆盖候选文件本身）。
  stage "[rollback] 坏候选留在原处未动: ${CANDIDATE_JAR:-（sbt 形态无候选）}（隔离=不覆盖、不删除）"
  # 先确认失败腿已退（绝不双活）。
  if [[ -n "${SBT_PID}" ]] && ps_alive "${SBT_PID}"; then
    stage "[rollback] 清扫未就绪的失败腿 root=${SBT_PID}（TERM→KILL）"
    kill_tree_term "${SBT_PID}"; sleep 2
    ps_alive "${SBT_PID}" && kill_tree_kill "${SBT_PID}"; sleep 1
  fi
  wait_tw_drained "${TW_WAIT_SECS}" || stage "[rollback] ⚠ TIME_WAIT 未排空，仍尝试起旧包（会由它自己的 bind 报错兜底）"
  # 唯一 spawn 点复用: 把「要起什么」换成旧包，再走同一个 start_new_leg。
  CANDIDATE_JAR="$point"
  CANDIDATE_SHA="$sha"
  CANDIDATE_SHA_ACTUAL="$sha"
  LAUNCH_FORM="jar"
  LEG_WINDOW=1
  stage "[rollback] 受监督拉起已安装形态旧包: ${point} sha256=${sha} port=${vport}"
  if ! start_new_leg; then
    stage "终态: 失败（已停未起：旧包 spawn 都失败——${reason}）"
    state_write failed "${point}" "recovery spawn failed"
    exit 1
  fi
  while (( i < ${RECOVERY_WAIT:-180} )); do
    sleep 3; i=$((i + 3))
    listener=$(pid_on_port "$vport")
    [[ -n "$listener" ]] || continue
    code=$(curl -s -o /dev/null -w "%{http_code}" -m 3 "http://localhost:${vport}/api/sessions" 2>/dev/null)
    if [[ "$code" =~ ^(200|401|403)$ ]]; then
      LEG_WINDOW=0
      stage "[rollback] ✓ 旧包已恢复服务 pid=${listener} API=${code}（耗时 ${i}s）——本次切换失败但服务可用"
      state_write rolled-back "${point}" "serving pid=${listener} sha=${sha}"
      { echo "== stand-restart $(ts_str) =="; echo "结果: 已回滚（${reason}）"; echo "回滚点: ${point} sha256=${sha}"; echo "恢复后 pid=${listener} API=${code}"; echo "运行日志: ${DETACH_LOG:-（未创建）}"; } > "$REPORT"
      stage "终态: 成功（已回滚到已知可用旧包——${reason}；服务 pid=${listener}）"
      exit 0
    fi
  done
  stage "[rollback] ✗ 旧包 ${RECOVERY_WAIT:-180}s 未就绪——如实记「已停未起」"
  stage "终态: 失败（已停未起：回滚也未就绪——${reason}）"
  state_write failed "${point}" "recovery not ready in ${RECOVERY_WAIT:-180}s"
  exit 1
}

# ---------- 预检 2: canary 真实启动验证 ----------

# canary 回收时清理它 spawn 的 daemon（marker 文件驱动，只杀 canary 自己起的）。
# 背景（2026-08-24 ⑥ Dev Server 修复）：canary 用独立 NEBFLOW_HOME，daemon 状态
# 与主实例完全隔离（不共用 daemons.json/daemon-pids.json）；但若 canary home 残留
# 了 daemons.json（上次 canary 测试留下），canary 会以 autoStart 拉起与主实例同端口
# 的 dev server——canary JVM 被 KILL 后这些进程成为孤儿占着端口，主实例的 marker
# 看不到它们（不同 home），只能永远等待端口释放 = "Dev Server 无法打开"。这里按
# canary 自己的 marker 文件回收，TERM→KILL 两段式（与 ProcessTree.killProcessTree 同语义）。
kill_canary_daemons() {
  local mf="$CANARY_HOME/daemon-pids.json" pass pid
  [[ -f "$mf" ]] || return 0
  echo "[canary] 清理 canary spawn 的 daemon 残留（marker: ${mf}）"
  for pass in TERM KILL; do
    while read -r pid; do
      [[ -n "$pid" ]] || continue
      [[ "$pid" == "$SELF_PID" ]] && continue   # marker 脏行自保:绝不把信号发给脚本自身
      if [[ "$pass" == "TERM" ]]; then os_term "$pid"; else os_kill "$pid"; fi
    done < <($(os_python) - "$mf" <<'PYEOF'
import json, sys
try:
    d = json.load(open(sys.argv[1]))
except Exception:
    sys.exit(0)
for m in d.get("markers", []):
    if m.get("pid"):
        print(m["pid"])
PYEOF
)
    [[ "$pass" == "TERM" ]] && sleep 2
  done
  rm -f "$mf"
}

# canary 残留回收(2026-11-15 信号闭包批):不再按名字 pgrep/pkill 批量信号
# (「不仅凭进程名操作」纪律),只对本轮 canary 端口的监听者逐 PID 做 ps 命令行
# 身份核验(须含本轮 canary 端口或 canary home 字样),TERM→KILL 两段式;
# 身份对不上的一律不碰 = 无残留就不发任何信号。
canary_identity_kill() {
  local pass p cmd
  for pass in TERM KILL; do
    for p in $(os_pids_on_port "$CANARY_PORT"); do
      cmd=$(os_pid_cmdline "$p") || continue
      [[ "$cmd" == *"--port $CANARY_PORT"* || "$cmd" == *"$CANARY_HOME"* ]] || continue
      if [[ "$pass" == "TERM" ]]; then os_term "$p"; else os_kill "$p"; fi
    done
    [[ "$pass" == "TERM" ]] && sleep 2
  done
}

preflight_canary() {
  local cpid code started work
  # v4.8: jar 形态不要求有源码树——工作目录缺省退回当前目录（起的是 jar，不是 `sbt run`）。
  work="${NEBFLOW_DIR}"
  [[ -d "$work" ]] || work="$(pwd)"
  if [[ -n $(pid_on_port $CANARY_PORT) ]]; then
    stage "[canary] ✗ 端口 $CANARY_PORT 已被占用（$(pid_on_port $CANARY_PORT)），先清理再试"
    stage "终态: 失败（canary 端口 ${CANARY_PORT} 被占）"
    exit 1
  fi
  mkdir -p "$CANARY_HOME"
  stage "[canary] 起: 隔离实例 NEBFLOW_HOME=$CANARY_HOME port=${CANARY_PORT}（日志 ${CANARY_OUT}，形态=${LAUNCH_FORM}）"
  # v4.7: 启动器收进 adapter（mac: nohup+sid-exec；Windows: CreateProcess(DETACHED_PROCESS)）。
  # 子进程 pid 由 adapter 落到 CANARY_PID_FILE（Windows 上 $! 不是被起进程的 pid）。
  # v4.8: 「起什么」由 app_launch_argv 唯一回答（sbt=源码树 / jar=装机形态），两个 spawn
  # 点（canary 与新腿）共用，不各写一套 argv。
  app_launch_argv "$CANARY_PORT" "$CANARY_HOME" 1 || {
    stage "[canary] ✗ 未知启动形态: ${LAUNCH_FORM}"
    state_write preflight-failed "${RECOVERY_POINT}" "unknown launch form ${LAUNCH_FORM}"
    stage "终态: 失败（LAUNCH_FORM=${LAUNCH_FORM} 没有对应 argv；旧实例未动）"
    exit 2
  }
  ( cd "$work" && NEBFLOW_HOME="$CANARY_HOME" NEBFLOW_GATEWAY_PORT="$CANARY_PORT" \
      os_launch_detached "$CANARY_PID_FILE" "$CANARY_OUT" "${APP_ARGV[@]}" )
  started=$(now_ts)
  for i in $(seq 1 60); do
    sleep 5
    cpid=$(pid_on_port $CANARY_PORT)
    if [[ -n "$cpid" ]]; then
      code=$(curl -s -o /dev/null -w "%{http_code}" -m 3 "http://localhost:$CANARY_PORT/api/sessions" 2>/dev/null)
      if [[ "$code" =~ ^(200|401|403)$ ]]; then
          stage "[canary] 验: ✓ 新代码可正常启动（${cpid}，$(( $(now_ts) - started ))s，API=${code}）—— 允许重启主实例"
        os_term "$cpid"; sleep 3
        canary_identity_kill
        kill_canary_daemons
        stage "[canary] 停: canary 已回收"
        return 0
      fi
    fi
    (( i % 6 == 0 )) && stage "[canary] …等待启动 $(( $(now_ts) - started ))s"
  done
  stage "[canary] ✗ canary 300s 未就绪 —— 新代码启动有问题，保留旧实例，放弃重启（canary 日志 ${CANARY_OUT}）"
  tail -5 "$CANARY_OUT" 2>/dev/null | while IFS= read -r l; do stage "[canary]   | ${l}"; done
  canary_identity_kill
  kill_canary_daemons
  stage "终态: 失败（canary 300s 未就绪——失败原因见上方 canary 日志尾行与 ${CANARY_OUT}）"
  exit 1
}

# ---------- 重启 ----------
# 两段式进程树终止：phase1 TERM 全树 → 等待 → phase2 对存活后代 KILL。
# 2026-08-24 ⑥ 硬化：旧版只 TERM 树、KILL 仅根，TERM-ignoring 的 daemon 子进程
# （dev server 常见）会成为孤儿占住端口——新实例 autoStart 探到端口被占只能标记
# Stopped+portOpen 等端口释放（等不到）= "Dev Server 无法打开"。
kill_tree_term() {
  local pid="$1" kids
  kids=$(os_children "$pid" 2>/dev/null)
  for k in $kids; do
    [[ "$k" == "$SELF_PID" ]] && continue   # 跳过脚本自身（及其整个后代链），否则杀主实例树会连带杀掉脚本，nohup sbt run 永不执行
    kill_tree_term "$k"
  done
  [[ "$pid" == "$SELF_PID" ]] || os_term "$pid"
}
kill_tree_kill() {
  local pid="$1" kids
  kids=$(os_children "$pid" 2>/dev/null)
  for k in $kids; do
    [[ "$k" == "$SELF_PID" ]] && continue
    kill_tree_kill "$k"
  done
  [[ "$pid" == "$SELF_PID" ]] || os_kill "$pid"
}

# ---------- R6: 本项目范围内的 sbt 附带击杀（替代旧版 pgrep -f sbt-launch 全机器扫杀） ----------
# 只返回命令行是 sbt/scala/java 且 cwd 在 $NEBFLOW_DIR 的进程（含 fork 出的无父链 JVM）。
# 其他项目的 sbt 会话一律不碰（旧版误杀样本：15455/16666）。
narrow_sweep_disabled() { [[ "${NEBFLOW_RESTART_NO_NARROW_SBT:-0}" == "1" ]]; }

pids_of_cwd() {
  narrow_sweep_disabled && return 0
  # v4.7: 平台实现交给 adapter（mac: lsof 的 cwd 面 + ps comm 类型过滤；
  # Windows: 无 cwd 面，改用命令行含仓目录 + sbt/scala/java 身份式匹配，见 adapter 头注 4）。
  # 策略（开关、是否清扫）仍在本函数与调用点。
  os_pids_with_cwd "$NEBFLOW_DIR" "$SELF_PID"
}

kill_narrow_sbt() {
  narrow_sweep_disabled && return 0
  local sig="$1" p
  for p in $(pids_of_cwd); do
    ps_alive "$p" || continue
    if [[ "$sig" == "TERM" ]]; then
      os_term "$p" && echo "[restart] 终止本项目残留 sbt/scala 进程 pid=${p}（cwd=${NEBFLOW_DIR}）"
    else
      os_kill "$p" && echo "[restart] KILL 本项目残留 sbt/scala 进程 pid=$p"
    fi
  done
}

# ---------- R2: 进程表验证（杀后验证「进程死亡」而非「端口释放」） ----------
# 等待一组 pid 全部退出；超时则 stdout 输出存活者并返回 1。
wait_pids_dead() {
  # v4.1: 声明与赋值拆开——bash 3.2 set -u 下 local 同句跨引用取「外层作用域」值，
  # 无外层同名变量即 unbound 崩溃（2026-09-01 line 401 同根因，此处为潜伏同型）
  local pids timeout deadline p live
  pids="$1"; timeout="$2"
  deadline=$(( $(now_ts) + timeout ))
  while :; do
    live=""
    for p in $pids; do ps_alive "$p" && live="$live $p"; done
    [[ -z "$live" ]] && return 0
    (( $(now_ts) >= deadline )) && { echo "$live"; return 1; }
    sleep 1
  done
}

# 快照 root 的全部后代（杀前调用才完整），存入 PID_SET，然后等待全灭。
wait_tree_dead() {
  local root="$1" timeout="$2" snap
  snap=$( { echo "$root"; os_proc_table 2>/dev/null | awk -v r="$root" -v self="$SELF_PID" '
    { pp[$2]=$1; pids[++n]=$2 }
    END {
      for (i=1;i<=n;i++) {
        p=pids[i]; if (p==r || p==self) continue
        q=p; d=0
        while ((q in pp) && d<64) { if (pp[q]==r) { print p; break } q=pp[q]; d++ }
      }
    }'; } | sort -un )
  PID_SET="$snap"
  echo "[kill] 进程树快照（root=${root}，已排除脚本自身）: $(echo "$snap" | tr '\n' ' ')" >&2
  wait_pids_dead "$snap" "$timeout"
}

# R2: TIME_WAIT 排空探测——与 SingleInstanceGuard 同语义的严格 bind（SO_REUSEADDR off）。
# 严格 bind 对 TIME_WAIT 同样失败（macOS 2×MSL=30s）：杀后 30s 内 bind 失败 = TW 未排空，
# 必须等待而非直接 spawn（否则新实例自检撞 BindException 误报端口被占——本次事故直接根因）。
port_is_strict_free() { os_strict_bind_free "$1"; }

wait_tw_drained() {
  # v4.1 2026-09-01（缺陷 B 根因）: 原 `local timeout="$1" deadline=$(( $(now_ts) + timeout ))` 在
  # bash 3.2 + set -u 下崩溃——local 同句跨引用取外层作用域值，外层无 timeout → line 401
  # `timeout: unbound variable`（日志实证: kill 旧实例成功后死于此，没走到启动）。
  # 修: 声明与赋值拆开 + 默认值，任何调用路径（含漏传参）都不崩。
  local timeout deadline t0
  timeout="${1:-$TW_WAIT_SECS}"
  deadline=$(( $(now_ts) + timeout ))
  t0=$(now_ts)
  while :; do
    if port_is_strict_free $PORT; then
      echo "[restart] ✓ 端口 $PORT 可严格 bind（无活占用且 TIME_WAIT 已排空，耗时 $(( $(now_ts) - t0 ))s）"
      return 0
    fi
    (( $(now_ts) >= deadline )) && return 1
    sleep 2
  done
}

# ---------- v4.4 D: 重启前快照「在册」delegate 会话（成功通知/报告附带，据此逐个原位恢复） ----------
# 取 $NF_HOME/delegates/*.json（引擎每会话落一份）：未归档（archivedAt=null）且未被请求取消
# （cancelRequestedAt=null）且未申报完成（reportStatus!=finish）即「在册」。状态标注供作者判断
# 恢复次序：standby=已挂起待命 / frozen=冻结 / report:merge=待合入 / in-flight=在飞未报。
# 恢复语义见文件头 v4.4 注（InPlace resume：同 sessionId 复活、转录回放、链 scope 重挂）。
snapshot_interrupted() {
  INTERRUPTED_LIST=$($(os_python) - "$NF_HOME/delegates" <<'PYEOF'
import glob, json, os, sys
root = sys.argv[1]
rows = []
for f in sorted(glob.glob(os.path.join(root, "*.json"))):
    try:
        d = json.load(open(f))
    except Exception:
        continue
    if not isinstance(d, dict):
        continue
    if d.get("archivedAt") or d.get("cancelRequestedAt"):
        continue            # 已归档 / 已请求取消 —— 不会被「打断」
    if d.get("reportStatus") == "finish":
        continue            # 已申报完成
    if d.get("standbySince"):
        state = "standby"
    elif d.get("frozenSince"):
        state = "frozen"
    elif d.get("reportStatus"):
        state = "report:%s" % d.get("reportStatus")
    else:
        state = "in-flight"
    title = (d.get("title") or d.get("name") or "").strip().replace("\n", " ")
    if len(title) > 48:
        title = title[:47] + "\u2026"
    rows.append("- %s [%s] task=%s branch=%s %s" % (
        d.get("id"), state, d.get("taskId") or "-", d.get("branch") or "-", title))
if rows:
    print("共 %d 个在册会话:" % len(rows))
    print("\n".join(rows[:40]))
    if len(rows) > 40:
        print("\u2026\uff08\u5176\u4f59 %d \u4e2a\u7565\uff0c\u5168\u91cf\u89c1 %s\uff09" % (len(rows) - 40, root))
PYEOF
)
  if [[ -n "$INTERRUPTED_LIST" ]]; then
    local first="${INTERRUPTED_LIST%%$'\n'*}"
    echo "[snapshot] ${first}（重启后可按清单原位恢复）"
  else
    echo "[snapshot] 无在册 delegate 会话（或 ${NF_HOME}/delegates 不可读）"
  fi
}

# ---------- 重启完成通知 ----------
# 用户 2026-08-25 21:21 要求：重启完成后必须触发通知 Nebula（此前只写报告文件，
# 新实例里的 Nebula 不知道重启发生 → 16:27 Backend 失活 1h 无人发现）。
# 通道：POST /api/command + {type:"userMessage"}（WebSocketRoutes.handleUserText
#   → ImmediateInput 注入 Nebula），auth 用 ~/.nebflow/auth.json 的 Bearer token。
# 通知失败不阻塞重启（已成功，仅提示）。
notify_nebula() {
  local token content payload
  local sid=""   # R7: 显式初始化——旧版在 set -u 下有未绑定分支（watchdog.log 两次复现）
  token=$(cat "$NF_HOME/auth.json" 2>/dev/null | tr -d '"' | tr -d '[:space:]')
  if [[ -z "$token" ]]; then
    echo "[notify] ✗ auth.json 缺失，跳过通知"; return 1
  fi
  sid=$(curl -s -m 5 -H "Authorization: Bearer $token" "http://localhost:$PORT/api/sessions" 2>/dev/null \
        | $(os_python) -c "import sys,json
try:
    d=json.load(sys.stdin)
    s=[x for x in d.get('sessions',[]) if x.get('agentName')=='Nebula']
    print(s[0]['id'] if s else '')
except Exception:
    print('')" 2>/dev/null)
  if [[ -z "$sid" ]]; then
    echo "[notify] ✗ 找不到 Nebula 会话（agentName=Nebula），跳过通知"; return 1
  fi
  local extra=""   # v4.4 D: 附带在册会话清单——作者拿到通知即可逐个原位恢复（InPlace resume）
  if [[ -n "$INTERRUPTED_LIST" ]]; then
    extra="

【本次重启波及的在册 delegate 会话清单——请逐个原位恢复（InPlace resume，同 sessionId 复活）】
${INTERRUPTED_LIST}"
  else
    extra="

【本次重启波及的在册 delegate 会话清单】无（快照为空或不可读）。"
  fi
  content="【重启完成通知】新实例已就绪 pid=$(pid_on_port $PORT)（$(ts_str)）。本次运行日志: ${DETACH_LOG:-（未创建）}。请核查：① team 成员激活状态（重启以 TERM 触发优雅停机 draining：在途节点转 interrupted、零 failed，重启后多能同轮续跑，但不保证全部自动恢复——AgentControl list + 日志活动）② 本次合入的新代码验证 ③ 浏览器刷新重连。${extra}"
  payload=$($(os_python) -c "import json,sys; print(json.dumps({'type':'userMessage','sessionId':sys.argv[1],'content':sys.argv[2]}))" "$sid" "$content" 2>/dev/null)
  if curl -s -m 8 -X POST -H "Authorization: Bearer $token" -H "Content-Type: application/json" \
      -d "$payload" "http://localhost:$PORT/api/command" >/dev/null 2>&1; then
    echo "[notify] ✓ 已通知 Nebula（session ${sid}）"
  else
    echo "[notify] ✗ 通知投递失败（重启本身已成功）"
  fi
}

# ---------- v4.6「已杀、未起」窗口兜底（2026-11-05 故障恢复批） ----------
# 事故 2026-11-04 23:29（现场 ~/.stand/logs/restart-detach-20261104-232943-25813.log）:
#   脚本走完 编译预检 → canary → TERM 杀旧树 → 进程表验证全灭 → 严格 bind 探测全过，
#   随后在「起新腿」那一行崩于 `PORT<全角括号首字节>: unbound variable`
#   （macOS bash 3.2 + set -u：`$PORT` 紧贴全角「（」时 3.2 把「（」的首字节并进变量名），
#    ⇒ 实例从 23:30 躺到次日 08:17 作者手动拉起（8h45m）。
#   根子不在那一行，在**结构**: 「杀」与「起」之间没有任何兜底，且各终态行都写在杀之前的分支里，
#   杀之后任何意外终止都只留一行 unbound —— 日志里没有「已停未起」的交代。
# 修法（最小改动）: 窗口 = 旧树按进程表验证消亡之后、新腿 spawn 完成之前（LEG_WINDOW=1）。
#   窗口内任何原因的退出（unbound / 未捕获错误 / INT·TERM·HUP 转 exit 130）都会跑 EXIT trap →
#   abort_guard: ① 复用 start_new_leg 尝试真正拉起（不另写一套启动逻辑）；
#               ② 无论成败写醒目落盘记录 $NF_HOME/logs/restart-abort-<ts>.marker
#                  （崩溃行号 / $? / 时间 / 实例实测在跑与否），并在脚本自身终态行明写结论。
# 幂等判据（正常路径绝不重复起第二个实例）: spawn 前查 ①SBT_PID 仍活 ②端口已有监听者，
#   任一命中即视为「已在跑」⇒ 只记账不起。正常路径 spawn 完立即 LEG_WINDOW=0，trap 不再动作。
# 已知边界（本批不覆盖，见报告）: SIGKILL / OOM / 内核 kill 绕过 EXIT trap ⇒ 兜底与 marker 都不发生。
# 标志 LEG_WINDOW / IN_ABORT_GUARD / ABORT_MARKER 的初始化在文件上方（trap 挂载点之前）。

# 唯一 spawn 点: do_restart 正常路径与 abort_guard 兜底共用，绝不各写一套。
# 返回 0=已 spawn；非 0=起不来（调用方决定终态与退出码）。
start_new_leg() {
  stage "[restart] 起新腿: 形态=${LAUNCH_FORM} port=${PORT}（日志 ${SBT_OUT}）"
  # 测试钩子（仅演练用，默认关）: 在「新腿未起」的精确位置模拟异常终止（= 2026-11-04 崩溃点），
  # 供 ops/test/restart-abort-guard.test.sh 在假 pid / 假端口下验证 EXIT 兜底能拉起替身并记账。
  # 生产不设 = 零变化；兜底执行期间一律跳过（不重入）。
  if [[ "${IN_ABORT_GUARD}" != "1" && "${STAND_RESTART_TEST_ABORT_AT:-}" == "start-leg" ]]; then
    stage "[test] STAND_RESTART_TEST_ABORT_AT=start-leg: 模拟「起新腿」处异常终止（exit 66）"
    exit 66
  fi
  local work
  work="${NEBFLOW_DIR}"
  [[ -d "$work" ]] || work="$(pwd)"
  cd "$work" || { stage "[restart] ✗ 找不到 ${NEBFLOW_DIR}"; return 1; }
  # v4.1 A / v4.7: 新实例用独立进程承载（mac: setsid 新会话，脚本退出/被杀后实例继续跑；
  # Windows: CreateProcess(DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP)，同样与脚本不同生命周期）。
  # 唯一 spawn 点仍在此函数；adapter 只负责「怎么起」，并把被起进程的 pid 落盘。
  # v4.8: 「起什么」由 app_launch_argv 唯一回答——jar 形态 = 装机形态 argv（java -jar …
  # --daemon-child），与 canary 共用同一处，绝不出现第二个 argv 拼装点。
  app_launch_argv "$PORT" "$NF_HOME" || { stage "[restart] ✗ 未知启动形态: ${LAUNCH_FORM}"; return 1; }
  NEBFLOW_GATEWAY_PORT="$PORT" os_launch_detached "$LEG_PID_FILE" "$SBT_OUT" "${APP_ARGV[@]}"
  SBT_PID=$(cat "$LEG_PID_FILE" 2>/dev/null)
  [[ -n "$SBT_PID" ]] || { stage "[restart] ✗ 启动器未给出新实例 pid（${LEG_PID_FILE}）"; return 1; }
  LEG_WINDOW=0   # 新腿已 spawn ⇒ 关闭窗口（trap 此后不再兜底，绝不重复起）
  stage "[restart] 新实例 pid=${SBT_PID}（独立进程，pid 来自启动器），进入自适应就绪等待（硬上限 ${READY_HARD_CAP}s，编译活跃可续期至 ${READY_IDLE_BONUS_CAP}s）"
  return 0
}

# 实例实测状态（兜底记录用）: 端口监听者 + API 探针，只读，不杀不启。
# set -u 安全: 只用全局变量（trap 上下文里 do_restart 的 local 不保证在作用域）。
probe_instance_state() {
  local lpid code
  lpid=$(pid_on_port "$PORT")
  if [[ -z "$lpid" ]]; then
    echo "未在跑（端口 ${PORT} 无监听者）"
    return 0
  fi
  code=$(curl -s -o /dev/null -w "%{http_code}" -m 3 "http://localhost:${PORT}/api/sessions" 2>/dev/null)
  echo "在跑（pid=${lpid} API=${code:-timeout}）"
}

# 醒目落盘记录。参数: 结论 兜底前 兜底后 退出码 行号
abort_guard_write_marker() {
  local verdict="$1" before="$2" after="$3" rc="$4" line="$5"
  mkdir -p "$NF_HOME/logs" 2>/dev/null
  ABORT_MARKER="$NF_HOME/logs/restart-abort-$(date +%Y%m%d-%H%M%S)-$$.marker"
  {
    echo "##########################################################################"
    echo "# stand-restart 兜底记录 —— 脚本在「已杀、未起」窗口内异常退出"
    echo "##########################################################################"
    echo "结论      : ${verdict}"
    echo "时间      : $(ts_str)"
    echo "崩溃行号  : ${line}（EXIT trap 的 LINENO，bash 3.2 近似值）"
    echo "退出码 \$? : ${rc}"
    echo "脚本 pid  : ${SELF_PID}"
    echo "端口      : PORT=${PORT}  KILL_PORT=${KILL_PORT:-$PORT}  数据根=${NF_HOME}"
    echo "窗口      : 旧实例进程树已按进程表验证消亡 → 新腿 spawn 尚未完成"
    echo "实例-兜底前: ${before}"
    echo "实例-兜底后: ${after}"
    echo "运行日志  : ${DETACH_LOG:-（未创建）}"
    echo "末 5 行   :"
    [[ -n "$DETACH_LOG" && -r "$DETACH_LOG" ]] && tail -5 "$DETACH_LOG" 2>/dev/null | while IFS= read -r l; do echo "  ${l}"; done
    echo "##########################################################################"
  } > "$ABORT_MARKER" 2>/dev/null || ABORT_MARKER=""
  [[ -n "$ABORT_MARKER" ]] && printf '%s\n' "$ABORT_MARKER" > "$NF_HOME/logs/restart-abort-latest.path" 2>/dev/null
  return 0
}

# EXIT 兜底主体（由 cleanup_on_exit 串接调用，不单独 trap——一个 EXIT trap 只允许挂一个处理器）。
abort_guard() {
  local rc="$1" line="$2" before after ok=0 spawned=0 i=0
  IN_ABORT_GUARD=1
  before=$(probe_instance_state)

  # 幂等判据: 已在跑就不起第二个（正常路径走到这里时 LEG_WINDOW 早已为 0，本函数根本不会进）
  if [[ -n "$SBT_PID" ]] && ps_alive "$SBT_PID"; then
    ok=1
    stage "[abort-guard] 新腿已在（pid=${SBT_PID}）——不重复启动"
  elif [[ -n "$(pid_on_port "$PORT")" ]]; then
    ok=1
    stage "[abort-guard] 端口 ${PORT} 已有监听者——不重复启动"
  else
    # v4.8: jar 形态在窗口内退出时**直接走恢复腿**（旧包），不再先试候选。理由: 「已杀、
    # 未起」意味着候选从未被证明过（canary 只证明它能起一次），此刻唯一有把握的是手上
    # 那份已知可用旧包；先试候选再回滚会让同一代 spawn 两条腿（真 jar 上会撞端口）。
    if [[ "${LAUNCH_FORM:-sbt}" == "jar" && -n "${RECOVERY_POINT:-}" && "${RECOVERY_POINT}" != "none" ]]; then
      stage "[abort-guard] ⚠ 窗口内退出（行 ${line}，rc=${rc}）——jar 形态直接走独立恢复腿（旧包 ${RECOVERY_POINT}），不再先试候选"
      rollback_to_known_good "abort-guard: window exit at line ${line} (rc=${rc})" "$PORT"
    fi
    stage "[abort-guard] ⚠ 检测到「已杀、未起」：脚本在窗口内退出（行 ${line}，rc=${rc}）——尝试兜底拉起新腿"
    wait_tw_drained "$TW_WAIT_SECS" || stage "[abort-guard] ⚠ 兜底前 TIME_WAIT 未排空，仍尝试 spawn"
    if start_new_leg; then ok=1; spawned=1; fi
  fi

  # 兜底起的是 setsid 独立进程，绑定不是瞬时——给它有限时间再实测「是否在跑」，
  # 否则会把自己刚拉起的腿误判成「未在跑」（本批演练实测踩中）。超时即如实记未在跑。
  if [[ "$spawned" == "1" ]]; then
    while (( i < ABORT_READY_WAIT )) && [[ -z "$(pid_on_port "$PORT")" ]]; do
      sleep 1; i=$((i+1))
    done
  fi

  after=$(probe_instance_state)
  # 结论只认**实测**（after 里端口有没有监听者），不认 spawn 的返回码：spawn 成功但新腿
  # 立刻死掉时，返回码仍是 0，而实例其实没起来。演练实测踩中过——按返回码判会把
  # 「已停未起」误报成「已拉起」，正是这次事故最不该重犯的那种谎。
  case "$after" in
    在跑*)
      stage "终态: 成功（EXIT 兜底拉起——脚本在「已杀、未起」窗口内异常退出，新腿已由兜底启动；${after}）"
      abort_guard_write_marker "已停未起 → 兜底已拉起（新腿在跑）" "$before" "$after" "$rc" "$line" ;;
    *)
      # v4.8: 走到这里说明兜底起的是**候选**（sbt 形态，或 jar 形态无恢复点时）且未证。
      # jar 形态有恢复点的情况已在上面的分支里直接走恢复腿，不会到这儿。
      stage "终态: 失败（已停未起——脚本在「已杀、未起」窗口内异常退出且兜底未能拉起，实例当前未运行）"
      stage "[abort-guard] ✗ 兜底失败（spawn_rc_ok=${ok}），实例仍处于「已停未起」——请立即人工拉起（stand start）"
      abort_guard_write_marker "已停未起（兜底拉起失败，实例当前未运行）" "$before" "$after" "$rc" "$line" ;;
  esac
  return 0
}

# R3: 放弃路径——清扫未就绪的启动进程树（TERM→KILL 两段），绝不留孤儿。
# 背景：旧版放弃时不清理，慢编译场景 sbt 会继续编译并在数分钟后绑 8080，
# 与后续 watchdog Stage1 / 手动启动形成绑口竞态。
abandon_restart() {
  local reason="$1" p
  stage "[restart] ✗ ${reason}"
  if [[ -n "$SBT_PID" ]] && ps_alive "$SBT_PID"; then
    stage "[restart] 清扫未就绪的启动进程树 root=${SBT_PID}（TERM→KILL，防孤儿）"
    kill_tree_term "$SBT_PID"
    sleep 3
    ps_alive "$SBT_PID" && kill_tree_kill "$SBT_PID"
  fi
  for p in $PID_SET; do os_alive "$p" && os_kill "$p"; done
  local occ; occ=$(pid_on_port $PORT)
  [[ -n "$occ" ]] && stage "[restart] ⚠ 端口 $PORT 当前被 pid=$occ 占用（非本脚本所启，不处置）"
  { echo "== stand-restart $(ts_str) =="; echo "结果: 失败（${reason}）"; } > "$REPORT"
  stage "终态: 失败（${reason}）"
  exit 1
}

do_restart() {
  local pid tree_live
  # 2026-10-23 端口对调腿: 杀旧=KILL_PORT(NEBFLOW_RESTART_KILL_PORT 注入，缺省同 PORT)，起新=PORT——一次重启完成 8080→6138 切换
  local KILL_PORT="${NEBFLOW_RESTART_KILL_PORT:-$PORT}"
  pid=$(pid_on_port $KILL_PORT)

  if [[ $DRY_RUN == 1 ]]; then
    stage "[dry-run] do_restart 演练（不杀任何进程、不启动任何实例）:"
    if [[ -z "$pid" ]]; then
      stage "[dry-run]   端口 $PORT 无监听进程 → 将窄域清扫本项目残留后直接 spawn"
    else
      stage "[dry-run]   将杀进程树 root=${pid}：TERM → 进程表验证全灭（≤${PROC_WAIT_SECS}s）→ 必要时 KILL 升级"
    fi
    if ! narrow_sweep_disabled; then
      stage "[dry-run]   R6 窄域清扫候选（cwd=$NEBFLOW_DIR 的 sbt/scala/java）: $(pids_of_cwd | tr '\n' ' ')"
    fi
    stage "[dry-run]   spawn 前将做 TIME_WAIT 排空探测（严格 bind，≤${TW_WAIT_SECS}s）"
    stage "[dry-run]   spawn 后自适应就绪等待：sbt 死即失败 / 编译活跃续期（硬上限 ${READY_HARD_CAP}s）/ 放弃即清扫"
    stage "[dry-run]   杀前将快照在册 delegate 会话（成功通知与报告附带清单，可逐个原位恢复）"
    stage "[dry-run] ✓ 演练结束，未做任何动作"
    stage "终态: dry-run（零动作）"
    exit 0
  fi

  # v4.4 D: 杀前快照在册 delegate 会话——重启后作者按清单逐个原位恢复，不必另查。
  # 放在任何 kill 之前：TERM 之后的引擎状态不可再当「被打断者」的证据。
  snapshot_interrupted

  if [[ -z "$pid" ]]; then
    stage "[restart] 杀旧腿: 端口 $KILL_PORT 无监听进程"
    # R6: 无监听也可能有本项目残留（半死实例/上次重启的孤儿编译）——窄域清扫，范围限本项目目录
    local stray=""
    if ! narrow_sweep_disabled; then
      stray=$(pids_of_cwd)
    fi
    if [[ -n "$stray" ]]; then
      stage "[restart] 发现本项目目录残留进程: $(echo "$stray" | tr '\n' ' ')——TERM"
      local p; for p in $stray; do os_term "$p"; done
      if ! tree_live=$(wait_pids_dead "$stray" $PROC_WAIT_SECS); then
        stage "[restart] 残留进程 TERM 未退出，KILL:${tree_live}"
        for p in $tree_live; do os_kill "$p"; done
        if ! wait_pids_dead "$tree_live" 10 > /dev/null; then
          stage "[restart] ✗ 残留进程无法终止，放弃"
          stage "终态: 失败（残留进程无法终止:${tree_live}）"
          { echo "== stand-restart $(ts_str) =="; echo "结果: 失败（残留进程无法终止:${tree_live}）"; } > "$REPORT"
          exit 1
        fi
      fi
      PID_SET="$stray"
      stage "[restart] ✓ 残留进程已全部退出"
    fi
  else
    stage "[restart] 杀旧腿: TERM 进程树 root=$pid"
    # v4.8: 有在带排水门就先走门——那是**受支持的保存/排水/退出路径**（产品关机钩子会跑：
    # draining 置位、shutdown-marker 落盘、在途节点翻 interrupted）。门不存在时才回既有 TERM 梯次；
    # 门已启用但缺凭据或 401/403 拒绝（door_rc=2）必须失败关闭，严禁降级强停。
    local door_rc=0
    stop_door_request "$KILL_PORT" || door_rc=$?
    if [[ $door_rc -eq 0 ]]; then
      stage "[restart] 退出路径: 在带排水门已受理（route=${STOP_ROUTE}）——不并发 TERM，只做进程表验证与必要升级"
    elif [[ $door_rc -eq 2 ]]; then
      stage "[restart] ✗ 在带排水门拒绝/不可用（route=${STOP_ROUTE}）——失败关闭，拒绝降级强停（旧实例未动）"
      state_write stop-refused "${RECOVERY_POINT}" "route=${STOP_ROUTE}"
      stage "终态: 失败（在带排水门未授权/失败关闭: ${STOP_ROUTE}）"
      { echo "== stand-restart $(ts_str) =="; echo "结果: 失败（在带排水门未授权/失败关闭: ${STOP_ROUTE}）"; } > "$REPORT"
      exit 4
    else
      kill_tree_term "$pid"
    fi
    # v4.1: NEBFLOW_RESTART_NO_NARROW_SBT=1 为隔离验证测试开关（宿主 cwd 也在项目目录；默认行为不变）
    narrow_sweep_disabled || kill_narrow_sbt TERM
    # R2: 进程表验证——「端口释放 ≠ 实例死亡」（半死 JVM 监听已关、进程活着，旧版被骗 7 分钟）
    if ! tree_live=$(wait_tree_dead "$pid" $PROC_WAIT_SECS); then
      stage "[restart] TERM ${PROC_WAIT_SECS}s 后仍有存活:${tree_live} —— KILL 升级（含半死实例与 TERM-ignoring daemon）"
      kill_tree_kill "$pid"
      narrow_sweep_disabled || kill_narrow_sbt KILL
      local p; for p in $tree_live; do os_kill "$p"; done
      sleep 2
      if ! tree_live=$(wait_tree_dead "$pid" 10); then
        stage "[restart] ✗ KILL 后仍有进程存活:${tree_live}，放弃（绝不在旧实例存活时启动新实例）"
        stage "终态: 失败（旧进程树 KILL 后仍存活:${tree_live}）"
        { echo "== stand-restart $(ts_str) =="; echo "结果: 失败（旧进程树 KILL 后仍存活:${tree_live}）"; } > "$REPORT"
        exit 1
      fi
    fi
    stage "[restart] ✓ 旧实例进程树已全部消亡（进程表验证，非端口验证）"
  fi
  # v4.6: ★「已杀、未起」窗口在此打开——旧实例已按进程表验证消亡，新腿尚未 spawn。
  # 直到 start_new_leg 内 spawn 完成才关闭（LEG_WINDOW=0）。窗口内任何原因的退出都会走
  # EXIT trap 的 abort_guard 兜底（尝试拉起 + 写 restart-abort-*.marker + 明写终态）。
  LEG_WINDOW=1
  # v4.1 C（kill 后必启动）: 旧树已按进程表验证消亡，此处不再「放弃退出」——端口若仍被占
  # （外来进程 / TIME_WAIT 未排空）只会让新实例自检报端口被占，绝不留下「旧实例已死、新实例
  # 永不起」的空窗；新实例由 setsid 独立进程承载，脚本即使在此后崩溃/被杀，启动仍在进行。
  if [[ -n $(pid_on_port $KILL_PORT) ]]; then
    echo "[restart] ⚠ 端口 $KILL_PORT 仍被占用（$(pid_on_port $KILL_PORT)，旧树已消亡 → 外来进程）——仍进入启动分支"
  fi

  # R2: TIME_WAIT 排空——杀后 30s 内旧连接处于内核回收期，严格 bind 会失败；排空前绝不 spawn
  if ! wait_tw_drained $TW_WAIT_SECS; then
    echo "[restart] ⚠ 端口 $PORT 在 ${TW_WAIT_SECS}s 内未严格 bind（TIME_WAIT 未排空或外来占用）——仍进入启动分支"
  fi

  # 起新腿（v4.6: 收口进 start_new_leg 唯一 spawn 点——EXIT 兜底 trap 复用同一函数，
  # 不另写一套启动逻辑；`PORT` 后面紧跟全角「（」时必须用 ${PORT}，见文件头 v4.6 注）
  start_new_leg || { stage "终态: 失败（repo 目录缺失）"; exit 1; }

  # R3: 自适应等待循环——每轮三查：
  #   ① 端口+API 就绪 → 成功
  #   ② sbt 子进程已死且端口未就绪 → 立即失败（旧版对尸体盲等 4 分 40 秒）
  #   ③ SBT_OUT 增长（编译活跃）→ 到期续期；输出停滞 + 达硬上限 → 放弃并清扫
  # v4.1: 声明与赋值拆开（同 wait_tw_drained 的 bash 3.2 set -u 同句跨引用崩溃，潜伏同型）
  local started deadline last_size last_progress code listener now2 cur_size
  started=$(now_ts)
  deadline=$(( started + READY_HARD_CAP ))
  last_size=0
  last_progress=$started
  sleep 3
  last_size=$(os_size "$SBT_OUT" 2>/dev/null || echo 0)
  while :; do
    sleep 5
    now2=$(now_ts)
    listener=$(pid_on_port $PORT)
    if [[ -n "$listener" ]]; then
      code=$(curl -s -o /dev/null -w "%{http_code}" -m 3 "http://localhost:$PORT/api/sessions" 2>/dev/null)
      if [[ "$code" =~ ^(200|401|403)$ ]]; then
        # v4.8: 「端口通了」不等于「换过 boot、起的是候选」——身份按 SHA+boot 核，不符即回滚。
        if ! leg_identity_ok "$listener"; then
          stage "[restart] ✗ 新腿身份不符: ${IDENTITY_WHY}"
          rollback_to_known_good "identity: ${IDENTITY_WHY}" "$PORT"
        fi
        verify_dual_version_gate "$PORT"
        stage "[restart] ✓ 新实例就绪 pid=$listener 耗时 $(( now2 - started ))s（API=${code}）"
        stage "终态: 成功 pid=$listener API=${code} 耗时 $(( now2 - started ))s"
        state_write ready "${RECOVERY_POINT}" "pid=${listener} api=${code} exit=${STOP_ROUTE:-term}"
        # 2026-11-03 改名批顺手修正（10-23 家对齐漏网之鱼）: 原写 ${NEBFLOW_HOME:-$HOME/.nebflow}
        # 指错家（NEBFLOW_HOME 通常 unset ⇒ 落 ~/.nebflow，引擎读不到）——对齐 NF_HOME。
        printf '{"startedBy":"restart-script"}\n' > "$NF_HOME/.pid.meta" 2>/dev/null || true
        echo "[restart] 前端请刷新重连；会话持久化将自动恢复"
        { echo "== stand-restart $(ts_str) =="; echo "结果: 成功 pid=$listener API=${code}"; echo "退出路径: ${STOP_ROUTE:-term}"; echo "身份: 新 boot + 候选指纹 $( [[ "${LAUNCH_FORM}" == "jar" ]] && echo "${CANDIDATE_SHA_ACTUAL:-unset}" || echo "sbt" )"; echo "CLI同步: $( [[ "${CLI_SYNC_DONE}" == "1" ]] && echo "${CLI_SYNCED_JAR} (current-version=${TARGET_VERSION})" || echo "跳过/未触发" )"; echo "回滚点: ${RECOVERY_POINT:-none}"; echo "四信号快照: ${LAST_SNAPSHOT:-n/a}"; echo "在册 delegate 快照:"; echo "${INTERRUPTED_LIST:-（空）}"; echo "运行日志: ${DETACH_LOG:-（未创建）}"; } > "$REPORT"
        notify_nebula
        exit 0
      fi
    fi
    cur_size=$(os_size "$SBT_OUT" 2>/dev/null || echo 0)
    if (( cur_size > last_size )); then last_size=$cur_size; last_progress=$now2; fi
    if ! ps_alive "$SBT_PID"; then
      if (( now2 - started < SPAWN_GRACE )); then continue; fi   # 启动宽限：瞬死可能是交接中
      sleep 3
      listener=$(pid_on_port $PORT)
      if [[ -n "$listener" ]]; then
        code=$(curl -s -o /dev/null -w "%{http_code}" -m 3 "http://localhost:$PORT/api/sessions" 2>/dev/null)
        if [[ "$code" =~ ^(200|401|403)$ ]]; then
          stage "[restart] ✓ sbt 外壳已退出但服务健在（detached）pid=$listener 耗时 $(( $(now_ts) - started ))s（API=${code}）"
          stage "终态: 成功 pid=$listener API=${code}（sbt 外壳已退出）"
          { echo "== stand-restart $(ts_str) =="; echo "结果: 成功 pid=$listener API=${code}（sbt 外壳已退出）"; echo "四信号快照: ${LAST_SNAPSHOT:-n/a}"; echo "在册 delegate 快照:"; echo "${INTERRUPTED_LIST:-（空）}"; echo "运行日志: ${DETACH_LOG:-（未创建）}"; } > "$REPORT"
          notify_nebula
          exit 0
        fi
      fi
      tail -5 "$SBT_OUT" 2>/dev/null | while IFS= read -r l; do stage "[restart]   | ${l}"; done
      abandon_restart "sbt 启动进程提前退出（存活约 $(( now2 - started ))s）且端口未就绪——立即失败，不盲等"
    fi
    if (( now2 >= deadline )); then
      if (( cur_size > 0 && now2 - last_progress < READY_NO_PROGRESS && now2 < started + READY_IDLE_BONUS_CAP )); then
        stage "[restart] 编译输出仍活跃（${cur_size}B），续期 60s（已等 $(( now2 - started ))s）"
        deadline=$(( now2 + 60 ))
      else
        tail -5 "$SBT_OUT" 2>/dev/null | while IFS= read -r l; do stage "[restart]   | ${l}"; done
        abandon_restart "等待新实例就绪超时（已等 $(( now2 - started ))s，输出停滞 $(( now2 - last_progress ))s）"
      fi
    fi
    (( (now2 - started) % 30 >= 0 && (now2 - started) % 30 < 5 )) && stage "[restart] …等待启动 $(( now2 - started ))s（sbt 存活，日志 ${cur_size}B）"
  done
}

# 终检：预检耗时数分钟，重启前四信号必须仍全绿（转红回守望）
final_idle_check() {
  LAST_SNAPSHOT=$(is_all_idle) || {
    stage "[final] ✗ 预检期间系统转忙，放弃本次重启：${LAST_SNAPSHOT}"
    return 1
  }
  stage "[final] ✓ 终检全绿：${LAST_SNAPSHOT}"
  return 0
}

wait_until_idle() {
  local deadline=$(( $(now_ts) + MAX_WAIT_MIN * 60 ))
  while (( $(now_ts) < deadline )); do
    if is_all_idle > /dev/null; then
      if observe_idle; then stage "[wait] ✓ 四信号+观察期全过"; return 0; fi
    else
      sleep 20
    fi
  done
  stage "[wait] ✗ ${MAX_WAIT_MIN} 分钟内未达全空闲，安全退出（未做任何动作）"
  stage "终态: 放弃（等空闲超时，零动作）"; exit 2
}

stage "入口: mode=${MODE} dry_run=${DRY_RUN} port=${PORT} home=${NF_HOME} args=$(printf '%s ' "$@")"

case "$MODE" in
  check)
    status_line
    if is_all_idle; then echo "状态: IDLE（四信号全绿，可安全重启）"; else echo "状态: BUSY —— 见上方红色信号"; fi
    echo "提示: v4.4 起主路径为 --hot（直接热重启: 编译预检 + canary → 立即重启，不等四信号/观察窗）"
    stage "终态: 只检测（零动作）"
    exit 0 ;;
  preflight-only)
    # v4.5 只读体检腿: 只跑编译预检（不 canary / 不杀 / 不起），供「本机代码是否可编译」与
    # M2 自检使用。失败也走同一条失败记账（失败原因必须可见）。
    status_line
    preflight_compile
    stage "终态: 成功（仅编译预检，未做任何重启动作）"
    exit 0 ;;
  canary)
    begin_action_mode
    status_line
    preflight_compile
    preflight_canary
    if [[ $DRY_RUN == 1 ]]; then
      stage "[dry-run] 预检+canary 验证全过 —— 按约定不重启（去掉 --dry-run 执行完整流程）"
      stage "终态: dry-run（零动作）"
      exit 0
    fi
    wait_until_idle
    final_idle_check || { stage "终态: 放弃（终检转忙，零动作）"; exit 4; }
    do_restart ;;
  watch)
    begin_action_mode
    echo "[$(ts_str)] 守望模式启动（最多 ${MAX_WAIT_MIN} 分钟）—— 等待全部 agent 完成后自动重启" | tee -a "$WATCH_LOG"
    status_line | tee -a "$WATCH_LOG"
    preflight_compile 2>&1 | tee -a "$WATCH_LOG" || exit 1
    preflight_canary  2>&1 | tee -a "$WATCH_LOG" || exit 1
    if [[ $DRY_RUN == 1 ]]; then
      echo "[dry-run] 预检+canary 验证全过 —— 守望模式 dry-run 到此为止，不等待不重启" | tee -a "$WATCH_LOG"
      exit 0
    fi
    exec >> "$WATCH_LOG" 2>&1
    wait_until_idle
    final_idle_check || { echo "[$(ts_str)] 终检失败，10 分钟后重新守望"; sleep 600; exec "$0" --watch -m $MAX_WAIT_MIN; }
    echo "[$(ts_str)] 全部检查通过，执行重启"
    do_restart ;;
  hot)
    # v4.4 主路径（作者令 2026-11-03 17:59）: 直接热重启——--force 解析期映射到本臂（FORCE_ALIAS）。
    # 护栏链全保留: 编译预检 → 隔离 canary 真启动验证 → TERM 优雅停机 → 进程表验证死亡
    #   → TW 排空/严格 bind → 自适应启动等待 → 成功通知（附在册会话清单）。
    # 跳过的只有「等待」: 四信号 S1-S4、300s 观察窗、终检（断点续跑兜底，见文件头 v4.4 注）。
    # dry-run 必须先于 begin_action_mode：演练不 touch watchdog 暂停旗标（零副作用，中途被杀
    # 也不会留下悬空旗标把 watchdog 永久挂起）。
    if [[ $DRY_RUN == 1 ]]; then
      status_line
      stage "[dry-run] hot 主路径演练（只读：不编译、不跑 canary、不杀、不启动）:"
      stage "[dry-run]   形态 LAUNCH_FORM=${LAUNCH_FORM}（sbt=源码树 / jar=装机形态）"
      if [[ "${LAUNCH_FORM}" == "jar" ]]; then
        stage "[dry-run]   候选 jar=${CANDIDATE_JAR:-（未给 NEBFLOW_RESTART_CANDIDATE_JAR）} 期望指纹=${CANDIDATE_SHA:-（未给）}"
      fi
      stage "[dry-run]   阶段 1 预检: $( [[ "${LAUNCH_FORM}" == "jar" ]] && echo '候选指纹+装机形态+java 版本（编译预检由指纹闸替代——部署物是 jar，不是源码树）' || echo '编译预检（--no-compile 则跳过）' )"
      stage "[dry-run]   阶段 2 预检: 隔离 canary 真启动验证（port=${CANARY_PORT}）"
      stage "[dry-run]   阶段 3 预检: 退出路径自证（在带排水门 GET /api/shutdown；无门则按 REQUIRE_GRACEFUL 决策）"
      stage "[dry-run]   阶段 4 动作: 防回滚双同步（jar 模式同步产包到 PATH 命中的 CLI 安装目录 + 维护 current-version + 保留旧包备份）"
      stage "[dry-run]   阶段 5 动作: 旧实例退出（门 or TERM→KILL）→ 进程表验证死亡 → TIME_WAIT 排空"
      stage "[dry-run]   阶段 6 动作: 起新腿（形态见上）→ 就绪 + 身份(SHA+boot) + 双核验(/api/health version 与 stand version 一致) → 失败则回滚旧包"
      stage "[dry-run]   真实模式将跳过四信号 S1-S4 / 300s 观察窗 / 终检（断点续跑兜底）"
      do_restart   # do_restart 的 dry-run 分支打印杀/起计划后按约定退出（exit 0）
    fi
    begin_action_mode
    status_line
    [[ $FORCE_ALIAS == 1 ]] && echo "[force] v4.4 语义收敛: --force 现等同 --hot（编译预检 + canary 全保留；确需连编译也跳过: --force --no-compile）"
    # v4.8: 本代状态 + 旧腿身份/回滚点必须在**任何 kill 之前**采（kill 之后不可证）。
    gen_init
    CANDIDATE_JAR="$(normalize_path "${CANDIDATE_JAR}")"
    ROLLBACK_JAR="$(normalize_path "${ROLLBACK_JAR}")"
    capture_old_leg "$PORT"
    if [[ "${LAUNCH_FORM}" == "jar" ]]; then
      JAVA_BIN="${JAVA_BIN:-$(os_default_java)}"
      preflight_candidate
    elif [[ $NO_COMPILE == 1 ]]; then
      echo "[hot] ⚠⚠ --no-compile：显式跳过编译预检——若代码编译失败将「杀了起不来」，风险自负"
      echo "[hot] ⚠⚠ 此逃生舱仅用于「实例已死且确信代码可编译」的紧急场景"
    else
      echo "[hot] 主路径=直接热重启（作者令 2026-11-03 17:59：断点续跑兜底，不再等四信号空闲）"
      preflight_compile
    fi
    # v4.8 交权前闸 ③: 退出路径自证（无门 + REQUIRE_GRACEFUL=1 ⇒ 在动旧实例之前就放弃）
    preflight_exit_path "$PORT"
    preflight_canary
    sync_cli_install_dir
    LAST_SNAPSHOT="hot 主路径（按设计跳过四信号/观察窗/终检；编译预检+canary+进程表验证护栏全保留）"
    stage "[hot] 预检链全过（编译 + canary）——进入重启动作"
    do_restart ;;
  wait-idle)
    if [[ $DRY_RUN == 1 ]]; then
      status_line
      if is_all_idle; then echo "[dry-run] 四信号当前全绿（真实模式将进观察窗后重启）——按约定不动作"
      else echo "[dry-run] 四信号当前有红（真实模式将等待空闲）——按约定不动作"; fi
      exit 0
    fi
    begin_action_mode
    status_line; wait_until_idle
    final_idle_check || { stage "终态: 放弃（终检转忙，零动作）"; exit 4; }
    do_restart ;;
  restart-if-idle)
    if [[ $DRY_RUN == 1 ]]; then
      status_line
      if is_all_idle; then echo "[dry-run] 四信号当前全绿（真实模式将立即重启）——按约定不动作"
      else echo "[dry-run] 四信号当前有红（真实模式将拒绝重启）——按约定不动作"; fi
      exit 0
    fi
    begin_action_mode
    status_line
    if is_all_idle; then
      final_idle_check || { stage "终态: 放弃（终检转忙，零动作）"; exit 4; }
      do_restart
    else
      stage "终态: 跳过（BUSY — 不重启）"
      echo "BUSY — 不重启（守候路径: --watch / --canary / --wait-idle；主路径: --hot 直接热重启）"; exit 3
    fi ;;
esac
