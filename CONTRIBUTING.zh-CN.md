# 贡献指南

本指南面向为本仓库提交变更的开发者，覆盖环境准备、构建、测试与分支/提交/PR 规范。日常开发在内部 USTC Git 实例（`git.ustc.edu.cn:kaiyu/stand`）上进行；GitHub 仓（`github.com/MashiroKai/Nebflow`，远端 `origin`）作为现行的持续集成（CI）与发布仓使用。

## 环境准备

| 依赖 | 版本 | 说明 |
|---|---|---|
| JDK | 本地开发使用 23 | GitHub 构建/测试使用 Temurin 23；运行时最低 21，产物字节码目标 17 |
| sbt | 1.10.10 | 钉在 `project/build.properties` |
| Node.js | 20 | 仅 web bundle 构建、前端测试与前端检查需要 |

仓库不使用 `.jvmopts` / `.sdkmanrc`；工具链版本以 `project/build.properties` 与 CI workflow 为准。

## 构建与本地运行

```bash
sbt compile        # 编译
sbt assembly       # fat JAR -> target/scala-3.5.2/
sbt run            # 启动 web 服务 http://localhost:6138（引擎默认口，2026-10-25 端口对调，曾 8080）
```

如 6138 已被占用（生产实例或其他服务），用独立 home 与端口隔离开发实例（`--home` / `--port` 为全局旗标）：

```bash
sbt "run --home /tmp/nb-dev --port 8090"
```

web 前端是 `src/main/resources/web` 下的原生 JS——`sbt run` 直接服务实时源码，无需 npm 步骤。生产 bundle 单独构建：

```bash
npm ci
node scripts/build-web.mjs    # esbuild bundle -> build/web-dist
```

`Makefile` 封装了常用命令：`make compile`、`make run`、`make assembly`、`make install`（JAR 装到 `~/.local/bin`）、`make check`（编译 + 格式/lint 检查，见 [代码风格](#代码风格)）。

### 本机热重启防回滚规范

为杜绝「`:6138` 运行着 `target/scala-3.5.2/` 下的新产包，但 `PATH` 命中的 `stand` CLI 目录仍是旧包」导致的 `stand version` 版本回退假象与 `stand restart` 重启回滚风险，本机热切必须遵守**双同步 + 双核验**纪律：

1. **防回滚双同步（热切 `:6138` 前）**：每次本机热重启/热切 `:6138` 前，必须将目标产包同步落盘到当前 `PATH` 命中的 CLI 安装目录（Windows 为 `%LOCALAPPDATA%\stand\`；macOS/Linux 为对应 `stand` 安装目录如 `~/.stand/bin`），同步维护 `current-version` 指针并保留旧包备份。
2. **双核验门禁（热切完成后）**：热切完成后必须同时校验：
   - ① `GET http://127.0.0.1:6138/api/health` 返回的 `version` 与目标版本一致；
   - ② 终端执行 `stand version` 输出与目标版本一致。
   任一不符即回滚或失败关闭，严禁遗留分裂状态。`ops/stand-restart.sh` 已内置 `sync_cli_install_dir` 与 `verify_dual_version_gate` 自动执行上述门禁。

## 测试

### 后端（Scala，munit）

```bash
sbt test                                  # 全量：约 2000+ 用例，预计 35–40 分钟
sbt "testOnly nebflow.core.BrandingSpec"  # 定向运行——快速迭代
```

测试串行执行（`Test / parallelExecution := false`），因为各 suite 共享部分全局状态——不要随意重新开启并行。迭代时用 `testOnly <package>.<SpecName>` 定向跑；**全量 suite 已不再是逐支条件**（见下方分级门槛）。

### 分级测试门槛（作者裁定，本次修订 2026-11-22）

测试广度按合并状态分级，不按分支分级。分支绿只证明分支自己的树；真正在合并态才出现的是符号/路由/令牌撞车、单源重复、默认值冲突这类问题。「分支对不代表合并对」——所以合并树用一次便宜冒烟钉住，全量 suite 改到可审计的周期上跑。权威正文 = 已安装 stand-dev 插件 `skills/stand-dev/references/engine/merge-pipeline.md`「Test and verification gates」；本节是仓库侧摘要，更具体处以本节为准。

| 门槛 | 时点 | 跑什么 |
|---|---|---|
| 分支门 | 每个 `feat/*` / `bug/*` 分支在送并前 | `sbt compile`（或 `make compile`）+ 触达范围的定向 `testOnly` + `make fmt-check` + `sbt "scalafix --check"` + `npm run check:static`（设计/静态腿：focus-ring F7/F8、flat-buttons、glass、input-surface、panel-unify、ui-structure、copy-budget、button-source、mobile-dock-float、test-hermetic、SDD） |
| 合并门 | 每次 `--no-ff` 并入 `feat/base` 之后立即 | 在合并后的 `feat/base` 树上 `sbt compile` + 触达范围 `testOnly`，结果写进合并提交信息 `merge gate: compile PASS; testOnly <scope> PASS; tree <sha>` |
| 全量门 | 累计每 100 次合并；部署前必跑；发版/切换 beta·stable 线前必跑 | 全量 `sbt test`（串行，约 35–40 分钟）+ 发布流程要求的浏览器腿 |

禁止在功能分支上跑全量 suite。合并门不得拖到下一次合并之后：合并门红即封住后续合并——走正常分支修好再进来，或回退那次合并提交（合并提交是问责单位）。

计数器（git 自生成，不设手维护计数文件）：

```bash
# 距上次已见证全量门累计的合并数（把每一次合并都算进去，偏早触发）
git rev-list --count --merges "$(git tag --list 'fullgate-[0-9]*' --sort=-v:refname | head -1)^..feat/base"
# 审计已见证的全量门
git for-each-ref refs/tags/fullgate-* --format='%(refname:short) %(objectname:short) %(contents:subject)'
```

链条从 `fullgate-000` 锚点标签开始，锚在本规生效的那次提交（2026-11-22）。到 100 时在 `feat/base` 上跑全量门，绿则以 `git tag -a fullgate-<NNN>-<YYYYMMDD> -m "<日期、JDK、命令、退出码、计数、证据路径、所计合并区间>"` 见证。排期约束：原 02:00–10:00 主机压力窗（作者裁定 2026-11-22，团灭取证：压缩内存峰值约 7.8G、swap 约 25G）**已由作者令 2026-11-30 撤销，不再适用**——全量门与一切长 sbt / 重 suite 可在任意时段启动与运行，任何门槛触发不再按该时刻表顺延。顺延只看主机实际负载；全量门运行期间仍不得并行启动其他重 suite。引用该窗口的历史裁定与旧报告保留在档，仅此一点以本条为准。

全量门红即封住合并；破损按 25 次合并分块在独立工作树里探边界、再在块内二分定位，不要反复整轮猜。已存在的 `fullgate-*` 标签永不改写、永不删除。

分级只削减 suite 的广度与频次，不削减验收：送审过目、真实应用界面全壳证据（截图、几何/数值断言、动效录像）与改动面的隔离实例冒烟照旧必做，任何门槛绿都等于不了验收。

### 前端（Playwright）

浏览器 spec 位于 `tests/*.spec.mjs`，分两类：

- **自含 spec** 在临时端口上自建后端桩（如 `tests/orbit-anim.spec.mjs`）——无需运行中的实例。
- **实例 spec**（如 `tests/smoke.spec.mjs`）驱动真实服务：用 `BASE_URL` 指向实例、用 `NEBFLOW_TOKEN` 认证（未设时回退读实例的 `~/.nebflow/auth.json`）。

```bash
# 一次性安装（Playwright 不在 package.json 依赖里；CI 同款安装方式）
npm install --no-save --no-package-lock @playwright/test@1.62.0
npx playwright install chromium        # 仅在无浏览器缓存时需要

npx playwright test tests/orbit-anim.spec.mjs
BASE_URL=http://localhost:8090 NEBFLOW_TOKEN=... npx playwright test tests/smoke.spec.mjs
```

CI 以新构建的 JAR 跑 smoke 套件，因此前端改动的门槛 = 本地绿 + CI 绿。

## 分支与提交

- 分支模型、作者专属操作、守卫用法及 USTC 保护清单以 [Contributing](CONTRIBUTING.md#branches-and-commits) 为准。批次从 `main` 拉 `feat/*` 或 `bug/*`；既有 `fix/*` 不追溯改名。不得直接推 USTC。
- 按文件显式暂存（`git add <file>`）；避免 `git add -A`。
- 实际提交风格：主题行可选 `type(scope):` 前缀——类型如 `fix` / `feat` / `test` / `docs` / `refactor`，scope 如 `web` / `tools` / `engine` / `project` / `gateway`。主题行必须使用英文，应写清原因或意图，而非仅陈述表象。合入 `main` 由作者在上游核验后以**合并提交**（promotion merge commit）方式执行，`main` 历史里可见晋级记录（2026-11-19 裁）。

### 工作树生命周期（建树统一 / 清树统一 — 作者裁定 2026-11-19 20:31、20:33）

两条裁定收住一棵工作树的两端，是一对：**建树统一、清树统一**。

1. **建工作树只走统一入口（建树统一）。** 开发用工作树一律由主 checkout（主目录常驻 `dev/main`，`feat/base` 仅作为隔离整合线不被检出）里的
   `python3 scripts/stand-wt.py new <wtname> [--branch <branch>] [--base feat/base]` 创建。该入口把树放在
   `<project>/.stand/worktrees/<wtname>/`，校验分支名与对 `feat/base` 的 merge-base，并建出配套的
   `.stand/tmp/<wtname>/{delivery,evidence}/` 产物根。用途、task、owner、session 必须在建树时登记；配套清单由 `new` 写入
   `.stand/tmp/<wtname>/MANIFEST.md`，不放在链接工作树根。可用 `node scripts/check-evidence-manifests.mjs --tmp <project>/.stand/tmp/<wtname>` 校验。派发简报或批次**禁止**手写
   `git worktree add <自选路径>`：手写的树会散落到 `/private/tmp`、`~/stand-wt` 及各种临时路径，而
   `.stand/worktrees/` 之外的树对 `stand-wt.py list`、对产物清单、对下面的回收全部不可见。
2. **合入即清树删支，合并校验隔离执行。** 分支一旦并入整合线（`feat/base` 或 `main`——分支 tip 已是它的
   祖先），默认随这次落支动作立即回收工作树与分支（经 `stand-wt.py land` 或 `stand-wt.py gc --apply`）。`land` 必须在临时隔离 worktree 中执行 `merge --no-ff` 与校验，不 checkout 或 merge 主检出；检查通过且目标尖端未变化后才更新目标 ref：
   - 回收动作 = `git worktree remove <path>`（**不加 `--force`**）随后 `git branch -d <branch>`（**不加 `-D`**）；
   - 三个前置条件，缺一即**跳过并点名**（不许硬删）：该树 `git status --porcelain` 为空、无进程占用
     （`lsof +D <path>` 无结果）、无未完成操作（`MERGE_HEAD`、`rebase-*`、`CHERRY_PICK_HEAD`）；
   - **仅获批且未到期的保留申请例外**——创建者不能自批；`pin-request` 写明理由、用途与期限并保持 pending，只有作者确认后才享保留待遇；
   - 落支报告里记录：删了哪棵树与分支、回收多少、跳过了哪棵及原因（含保留审批状态）。
3. **超额与保留受申请约束。** 默认最多 10 个槽；超额宽限 24 小时，必须说明理由和到期时间并留台账；未写到期的申请拒绝，`--emergency` 也须传理由与未来 ISO 到期时间。建树用途必填，并登记 task、owner、session。pin 或超额保留须申请，写清用途和期限，由作者通过询问卡批准；Nebula 只作形式审查，不代批，获批前不具保留待遇。孤儿为会话中断且超过 2 小时无人认领；有未提交改动的孤儿只读打包保留 30 天。已合入分支删除后保留归档引用 14 天，不做离线备份。land 校验为两档检查、格式和受影响测试；手机端只查看及发起确认卡。
4. **会话中断与孤儿处理。** 用 `heartbeat` 更新归属会话活动时间；中断超过 2 小时由 `orphan` 标为候选，负责人通过 `claim` 认领。dirty 孤儿可用 `archive-dirty` 生成只读压缩包，登记 SHA-256 并保留 30 天；对账和孤儿扫描都不自动删除。此后 `gc` 规则仍为：
5. **未合入超 7 天 TTL 自动清 WT 留分支。** 未合入的工作树超过 TTL（默认 7 天未动，按 `.stand/registry/<wt>.json` 记录）且满足上述三个安全前置条件、非 `pin=true` 时，`stand-wt.py gc --apply` 自动执行 `git worktree remove <path>`（不加 `--force`）释放目录与 10 棵在用工作树名额，**保留对应 Git 分支不删**，并将台账状态更新为 `branch_only`（保留用途、任务号、基线 SHA 等元数据）；脏工作树依然跳过并提示，绝不丢失未提交改动。

第 2 条的闸是 `scripts/check-worktree-cleanup.mjs`，经 `node scripts/run-checks.mjs --profile worktree`
运行（单列的可选档：留着存量工作树的机器在这条上恒红，这种存量红不许混进 `static` 档）。它把
`git worktree list --porcelain` 里的每棵链接工作树对 `main` 与 `feat/base` 判定，逐条给出
`路径 / 分支 / 并入判据`；只有「本机存在可判对象且确有已并入却仍挂着」才 exit `1`；CI 或托管主检出没有
链接工作树 ⇒ PASS，并明写「无对象可判」。

### 发布流转

**硬规则（2026-12-09 作者裁定）——「发布」指完整走完 CI/CD 全链路直至官网（`mystand.space`）**：
作者说「发布」（含发布 Beta / 正式版）默认指**完整走完 CI/CD 发布全链路直至发布到官网（`mystand.space`）**，必须依次闭环以下全部环节：
1. **版本号更新与 tag**：更新 `VERSION` 并打/推送 `v<VERSION>` tag（Beta 按 `YYYY.MM.DD-beta.N` 规则）。
2. **CI/CD 构建与二进制资产上传**：通过对应发布分支触发完整 CI/CD（`release/beta` → `.github/workflows/release.yml`，`release/stable` → `.github/workflows/auto-release.yml`）或经授权的标准发版构建，将 fat JAR 上传至 **GitHub Release 资产** 与 **阿里云 OSS `nebflow-releases` 镜像及版本指针**（`latest-beta-version.txt` / `latest-version.txt`），并通过 `scripts/release-oss-verify.py` 公读回读校验闸。
3. **`stand-website` 清单更新与官网部署验证**：更新 `stand-website` 更新清单（`public/updates/manifest-beta.json` / `manifest.json`）并验证官网 `mystand.space` 部署生效、下载链接可用。
4. **严禁半途报完**：严禁只打 tag、只建空 Release（无二进制资产）、漏传 OSS 镜像/指针，或未上线官网就汇报「发布完成」。

作者批准并晋级经核验的变更至 `main` 后：检出 `main`，在 `main` 上跑完门禁与发布前全量 E2E，全绿后**以快进（fast-forward）方式推送**到 release 线（`release/beta`；`release/stable` 同法），由管线发布对应通道。**所有 release 支都只从 `main` 派生**（`release/beta`、`release/stable` 各自从 `main` 拉出）。发布线只向下游流转，永不合并或回写 `main`；发布问题从 `main` 修复，再按同一路径推进。发布流程的权威正文在 stand-dev 插件包规范面，措辞冲突以规范面为准。

**三平台 CI 矩阵与发版前真实启动冒烟门禁（2026-12-09）**：
- **PR / 主干 CI 矩阵（`.github/workflows/ci.yml`）**：`compile` 与 `smoke-test` 覆盖 `ubuntu-latest`、`windows-latest`、`macos-14`（Apple Silicon）三平台，运行 Scala 编译、平台敏感核心单测（`FileChangeTracker*`、`PathUtilSpec`、`MovePathSpec`、`Shell*`、`ProcessManagerSpec`、`WindowlessTaskActionSpec` 等）以及干净环境启动冒烟。
- **发版前真实启动冒烟门禁（`release.yml` 与 `auto-release.yml` → `startup-smoke` job）**：`release` job（打 tag、发 GitHub Release、上传阿里云 OSS 镜像与指针）必须 `needs` 三平台 `startup-smoke` 全绿。三平台均在全新隔离临时 `STAND_HOME` / `HOME` 环境下执行 `node scripts/smoke-startup.mjs`（校验 `stand version` 无 `v` 前缀 → `stand start` 真实拉起 daemon → 轮询 `/api/health` 返回 200 OK → `stand stop` 优雅回收进程，失败自动打印 `daemon.out` / `stand.log` 尾部），任一平台失败即阻断发版。

Beta `VERSION` 编号规则（`YYYY.MM.DD-beta.N`，如 `2026.12.07-beta.1`）：末尾数字 `N` 仅用于**同一自然日内**区分多次 beta 发版（同日递进 `.1 → .2 → .3`）；**跨自然日必须清零重计，从 `.1` 重新开始**（例如前一日最后为 `2026.12.06-beta.6`，次日首版为 `2026.12.07-beta.1`，绝不跨日累加为 `.7`）。

USTC 保护与旧分支清理由作者按[保护清单](CONTRIBUTING.md#ustc-server-protection-checklist-author-only)执行：先归档为 `achieve/beta-20261116`、`achieve/release-20261116`，核对归档指向原分支尖端后再删除旧分支。

## PR 要求

全平台 worktree 与临时产物规则以已安装的 stand-dev 插件 `skills/stand-dev/references/engine/workspace-artifacts.md` 为权威正文。

本仓使用 `python3 scripts/stand-wt.py [--root <项目checkout>] new <wtname> [--branch <branch>]`，`list`、`audit`、`clean` 同样支持 `--root`（别名 `--project`）选择项目；`python3 scripts/check-delivery.py --root <checkout> --manifest-only` 检查指定 checkout。

`npm run check:wt` 与默认 static 检查自动推断关联 worktree 的清单；用 `stand-wt.py audit <wtname>` 刷新。主 checkout 明确输出跳过本地清单的原因。

- USTC PR 只由作者创建，源分支仅限 `feat/*`、`bug/*`，目标 `main`；由作者核验后 ff-only 合入。diff 保持最小、聚焦单一改动。
- 开 PR 前：`sbt compile` 与受影响测试全绿。Scala 改动另跑 `make check`（scalafmt + scalafix）；前端改动跑类型/循环依赖门禁与受影响的 Playwright spec（见下）。全量 suite 不在逐支清单里——按上文「分级测试门槛」只在累计 100 次合并、部署前、发版前跑。
- `.github/workflows/ci.yml` 与 `.gitlab-ci.yml` 的静态质量任务均为阻断门禁，后者覆盖 MR 与所有分支。`.github/workflows/auto-release.yml` 在构建前要求同一入口通过。现有浏览器观察任务仍保留非阻断状态。配置仅说明预期执行方式，不表示远程 CI 已经运行或通过。

## 代码风格

- **Scala 3**（3.5.2，缩进语法）。格式由 scalafmt 与 scalafix 强制——`make check` 运行 `sbt scalafmtCheckAll "scalafix --check"`。编译器开 `-Xfatal-warnings`：修掉 warning，而不是压制它。
- **前端**是原生 JS，没有 TypeScript 构建步骤。`scripts/run-checks.mjs` 是 checkout 静态检查成员的单一注册表；先运行 `npm ci` 安装锁定工具，不会隐式下载编译器或 linter。

### Windows 无窗执行

- Windows 上所有计划任务注册（`\NebflowGuard`、`\NebflowAutoStart`、`StandApplyRestart`、doctor/drill 任务）与 fire-and-forget 控制台助手必须走 `nebflow.shared.WindowlessTaskAction`（`wrapTaskAction` / `wrapHeadlessProcess`）。禁止不经 `WindowlessTaskAction` 直接在 `<Exec>` 中调用 `powershell.exe` / `cmd.exe` / `java.exe` / `.cmd`。
- 必须保留 `<LogonType>InteractiveToken</LogonType>`（网关子进程与窗口聚焦需要交互式会话，严禁切到 `S4U` 或非交互式登录）。Win11（`build >= 22000`）走 `conhost.exe --headless`，更早版本回退 `-WindowStyle Hidden`。
- 禁止用 `scala.sys.process..!!` 解码 `schtasks` 输出（OEM 936/GBK 下会抛 `MalformedInputException`），须使用 `nebflow.shared.ChildProcOutput.runAndDecode` / `decodeChildOutput`。
- 由 `node scripts/check-windowless-win.mjs`（纳入 `npm run check:static`）强制校验，豁免名单在 `scripts/check-windowless-win.exemptions.json` 维护且只减不增。

### 多平台兼容

- **平台三档分级**：
  - **Tier 1（阻断级 / 主力交付）**：**Windows 11 (x64)** 与 **macOS (arm64)**——核心功能、无窗执行、安装脚本与冒烟必须在双端真跑通过。
  - **Tier 2（CI 门禁级）**：**Linux (Ubuntu x64)**——承担 PR 阶段跨平台静态闸、前端单测与 Scala 跨平台单测，不强制桌面 GUI、Windows 计划任务与 macOS Seatbelt 特性。
  - **Tier 3（尽力兼容）**：其他 POSIX 发行版（Linux arm64、Intel macOS）。
- **禁止写法清单**：
  - 禁硬编码路径分隔符（`/` vs `\`）拼接或未归一化直接字符串比对，禁在共享代码/测试中硬编码 `/Library/Java/...`、`/Users/...` 或 `/tmp/...`。
  - 禁假设文件系统大小写敏感（Windows/macOS 默认不敏感）。
  - 禁硬编码 shell 或解释器别名（`sh -c`、`bash`、`cmd /c`、裸 `python3`）而未做跨平台解析。
  - 禁行尾混用导致断言/hash 漂移（`.gitattributes` 统一源码 LF、`.ps1`/`.bat` CRLF，文本比较须归一化 `\r?\n`）。
  - 禁未判平台裸用平台专属 API（`process.getuid()`、`import pwd`/`fcntl`/`termios`、`chmod`、无能力探测的 `os.symlink`、`PosixFileAttributeView`、`sandbox-exec`）。
- **必须走的抽象**：统一使用 `java.nio.file.Path`、Node `path.join` / `path.posix` 归一化、Python `pathlib.Path.home()`（Windows 下不可只改 `HOME` 环境变量），以及集中 OS 判定/进程树清理封装（`CredentialFileAcl.isWindows`、`ExecutorRegistry.isWindows`、`process.platform`、`terminateTree`）。
- **测试与合并前 DoD**：禁止用静默 `if (!isWindows) { ... }` 吞掉断言；平台条件跳过必须使用显式可计数的 `assume(cond, "[PLATFORM:posix-only] ...")` / `[PLATFORM:win-only]` / `[CAPABILITY:...]` 前缀。纯平台特性必须在对应 Tier 1 宿主真跑。
- 由 `node scripts/check-cross-platform.mjs`（与 `check-windowless-win.mjs` 并列）强制校验；存量债务登记于 `scripts/check-cross-platform.exemptions.json`，新增违规零容忍。

### Checkout 静态质量门禁

```bash
npm ci
npm run check:static
npm run test:scripts
npm run lint:tools
npm run check:sdd
npm run check:sdd-changed -- --base main
npm run check:openspec -- --download        # 固定版本官方校验器，需要网络
node scripts/run-checks.mjs --profile static --list
make frontend-gates
make check-static
```

`test:scripts` 执行 `node --test scripts/tests/*.test.mjs`，`lint:tools` 仅检查本批新增/修改的工程工具。`make check-sdd`、`make test-scripts`、`make lint-tools` 对应上述 npm 命令。Node 专用目标不会探测 Maven 镜像或启动服务；`make check` 另含 Scala 编译、格式和 lint。已安装插件对账仍需单独运行 `make plugin-seed-parity`，不能当作仅有 checkout 就完成的验证。JVM、浏览器、运行实例和 live 插件检查均保持独立，需要各自环境与证据。

`static` 复用既有前端/CI 静态检查，加入工具 lint、脚本单测和 SDD 验证。每个具名命令记录耗时和退出状态，并有超时与心跳；启动失败、信号终止、超时都使门禁失败。`--list`/`--dry-run` 只列命令。默认无 base 验证全部 SDD 工件，不声称检查了变更路径覆盖；可选 `sdd-changed` 必须显式给出 `--base`，无效 Git 引用直接失败。结构/引用验证不会执行被引用的测试，也不证明语义正确。

类型门禁仅使用锁定的本地 TypeScript，将可识别的源码诊断与 `tests/type-baseline.json` 比较。配置错误、未知输出（含无法解释的缩进行）、失败却空输出、进程错误、信号或超时均拒绝通过。`--update` 仅在编译器输出合法后写入基线，必须用于经评审的债务减少，不能掩盖回归。静态 import 环仍会失败；确有需要时采用既有动态 `import()` 方式。

### 视觉回归基线

`tests/visual/` + `scripts/visual-baseline.mjs`（2026-11-01 采纳）以**零端口**装置渲染 6 个场景（`--list` 可列）的暗/亮两态——`page.route` 从磁盘供给 `src/main/resources/web` + MockWS 注入，结构上碰不到运行中的实例（更碰不到宿主 gateway 端口）——并把每张截图与入库基准图逐像素比对。

```bash
make check-visual              # = node scripts/visual-baseline.mjs --check --max-ratio 0.0005（门禁）
make check-visual VISUAL_MAX_RATIO=0   # 零差异严格把关
make visual-baseline           # = node scripts/visual-baseline.mjs --update  （重录基准）
node scripts/visual-baseline.mjs --check --filter canvas --determinism
```

基准图**按宿主平台键**分目录：`tests/visual/baseline/<process.platform>-<browserLabel>/`（如 `win32-msedge-156`、`darwin-chromium-151`）。像素跨 OS/浏览器构建不可比，因此没有本平台基准目录的宿主会逐张报 `MISS`——是红，绝不静默通过。`win32-msedge-156/` 是作者 Windows + Edge 宿主采集的那套，归属 **Windows runner 腿**；在别的宿主上先用 `make visual-baseline` 录一套自己的，人眼过一遍 `.nebflow/visual-baseline/<platform>/` 再提交 `tests/visual/baseline/<platform>/`。脚本默认严格零差异（`--tolerance` / `--max-ratio` 是显式放宽——真出现像素变化时放宽基线不是修法）；`make check-visual` 显式带 `--max-ratio 0.0005`，依据是两套已录宿主上两个 monaco 场景的 1px 页签边框存在 12–16 px 随机反走样漂移（0.002–0.003%，同轮双拍自身一致 ⇒ 宿主渲染噪声，非产品抖动）。要零差异把关跑 `make check-visual VISUAL_MAX_RATIO=0`（Windows runner 腿建议如此，那套基准是无噪声采集的）。前端改动可能动布局时在受影响 spec 之外加跑这一腿；GitHub CI 侧暂不跑（那边没有对应平台基准）。
