# Agent instructions

## Worktrees 与临时产物

项目 worktree 一律放 `<project>/.stand/worktrees/<wtname>/`；交付物不可放 worktree 内，放 `<project>/.stand/tmp/<wtname>/delivery/<batch>/`，过程证据放同级 `evidence/`。tmp TTL 为 7 天，证据永不提交；需要入库的交付物随合并进仓 `delivery/<batch>/`。`MANIFEST.md` 逐文件记录路径、字节数、mtime、工具对账生成的未入库或入库时间与 commit SHA；不要手填。用 `python3 scripts/stand-wt.py new|list|audit|clean` 管理，clean 默认 dry-run，未入库默认保留。忽略 `.stand/worktrees/` 和 `.stand/tmp/`。

## Branch and release discipline

- Use `feat/*` or `bug/*` for every batch branch. Existing `fix/*` branches are grandfathered; do not rename them retroactively.
- 批完成后默认合并 feat/base，不等作者令（闸绿为前提；conflict 或闸红才停报）。（作者令 2026-11-23：「做完就默认合并到feat base，不再等待」）**本条优先于 stand-dev merge-pipeline.md 的"显式授权"要求**：feat/*、fix/* 等开发支 → feat/base 的合并授权由本条**常设授予**（source=本批支，target=feat/base），无需逐批询问作者；merge-pipeline 的 stop-and-ask 条款仅适用于 main/release 发布线。唯一例外=作者明确要求的 demo 支：放着不合并。（作者令 2026-11-24：「现在是做完就落 除非是我明确要求的demo支 就放着不合并」「禁止自行合并的要求 检查一下 看看是哪的问题」）
- 已合并进 feat/base 的 feat/* / fix/* / bug/* 分支合并后默认清理工作树（`git worktree remove`，禁 `--force`）与分支（`git branch -d`，禁 `-D`），仅 `pin=true`（作者明确指定的 demo/保留支）例外；`archive/` 前缀仅用于未合并而废弃的支。（作者令 2026-11-23：「合完的分支就应该删掉啊，这是规则」；2026-11-30 统一口径）
- Do not push directly to USTC. Only the author opens USTC PRs and pushes release branches.
- After upstream verification, only the author lands changes on `main`; a promotion is recorded as a **merge commit** (`merge: promote <line> to main`) (author ruling 2026-11-19). For release defects, create `bug/*` from `main`; after the fix reaches `main`, the author chooses which release line to update.
- Follow the complete branch model, guard instructions, and server-protection checklist in `CONTRIBUTING.md`. An override flag does not grant permission.

## 信号纪律

- 禁线的唯一目的是保护正在运行的实例不被误杀：按 PID、端口和数据根识别，不要 kill 或重启我们正在跑的实例（例如 PID 50915、端口 6138）。
- 为测试或验证自己启动的隔离实例（JVM）由创建者负责回收：记录启动返回的精确 PID，先执行 `kill -TERM <pid>`，核验 PID 不存在且端口无监听；必要时再执行 `kill -KILL <pid>`，并再次核验退出。
- 禁止按模式大范围杀进程，例如 `pkill -f java`、`killall java`、`pkill sbt`，以免误伤正在运行的实例和他人的构建。
- 隔离实例必须核验退出，并保留核验输出作为证据；放宽信号限制不取消此要求。

## 出站网络层纪律

- 改或新增任何出站网络请求前，先完整读本文件，再读它指向的 `src/main/scala/nebflow/net/network-layer.md`；凡出站连接构造必须取道 `nebflow.net`（`HttpFaces` / `SocketFaces` / `NetLayer`），不得在业务层裸建 `HttpClient` / `Socket` / `SocketChannel` / `HttpsURLConnection` 或绕过别名。

## 内置插件（seed）纪律

- **仓内单一事实源（发布就是最新）**：内置插件的任何改动一律直接修改仓内 `src/main/resources/seed/plugins/<name>/`；本地数据根（`<dataRoot>/plugins/<name>/`）只是运行面镜像，禁止只在本地数据根迭代而不回流进仓。发布打包（`sbt assembly`）保证 jar 内 `seed/plugins/` 与仓内完全一致；`SeedService` 在启动期对全部在位内置 seed 包执行 digest 仲裁刷新，同时严格保留「用户编辑 > 种子」保护语义（仅当 runtime digest == trust 记录基准时覆盖并预备份）。
- **自研插件不进 seed**：本地自研包（`via=local` / 独立仓库维护的包）严禁收编进 `src/main/resources/seed/plugins/` 或 `seed/manifest.json`（由 `SeedManifestCoverageSpec` K9-d 机械守卫）。
