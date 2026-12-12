# Worktree Manifest — github-rebrand-readme-20261212

- Branch: `feat/github-rebrand-readme-20261212`
- Base: `315a7bb88` (local `feat/base`), worktree `.stand/worktrees/github-rebrand-readme-20261212`
- Task: `.stand/tmp/github-glow/delivery/20261212/github官网重塑任务书__20261212_174204.md`（批 0 + 批 1）
- Scope: README 中英双语重写 + GitHub 配图真实入库 + 全仓仓库地址同步到 `https://github.com/MashiroKai/stand`。**不含**代码行为改动（唯一代码侧改动是品牌断言/脚本里的仓库名取值）。

## 顺序前置（未完成前不得对外）

GitHub 改名 `MashiroKai/Nebflow → MashiroKai/stand` **作者尚未执行**（2026-12-12 19:0x 复核：`api.github.com/repos/MashiroKai/stand` = 404）。本批全部内容只落在分支与本工作树，**未 push、未动 `main`**。

## Modified / Added Files

### 双语 README（重写）
- `README.md`：中文主。按「组织智能三条腿」重组 —— 品牌头（字标 + 主张 + 徽章 + 语言切换）→ 头图 → 60 秒看懂（人与 BOT / 人与人 / 多设备）→ 两条实机叙事 → 方向盘在人手里（AskHost / SendConfirm / 权限分级）→ 快速开始（含 `stand start` 6138、`coldstart-lt.sh`）→ 架构 → 渠道 → 插件与技能 → 贡献与许可。
- `README.en.md`（新增）：英文副本，逐节对应，图用 `-en` 变体。

### 配图入库（修复线上 7 张 404 的根因）
- `docs/assets/readme/`（新增 10 个 PNG）：`hero.png` / `org-intelligence.png` / `bot-handoff.png` / `canvas-report.png` / `architecture.png` 及各自 `-en` 变体。单张 179–793 KB，全部 ≤ 2 MB。
- 真实截图件来自 demo 项目已红线化的 v4 实拍（`临时会话 → @接手交接`、`新建常驻 Bot → 产出汇报`）；其余为品牌语言代码出图（字标取自官网 `public/brand/stand/`）。

### 根因修复：仓库根本无 `docs/` 跟踪面
- `.gitignore`：`/docs/` 整目录忽略 ⇒ `/docs/*` + `!/docs/assets/`（发布面二进制是唯一例外；其余 `docs/` 内容仍不入库）。
- `scripts/check-no-tracked-artifacts.sh`：`docs` 条 pathspec 追加 `:(top,exclude)docs/assets`，与 .gitignore 同步；注释记录例外理由。

### 仓库地址同步
- `brand.conf`：`githubRepo = Nebflow` → `stand`（唯一品牌事实源）。
- `src/test/scala/nebflow/shared/BrandingSpec.scala`：断言同步为 `"stand"`。
- `scripts/rebrand.sh`：sed 模式 `Branding\.githubRepo, "Nebflow"` → `"stand"`（否则再次品牌化时替换落空）。
- `CONTRIBUTING.md` / `CONTRIBUTING.zh-CN.md`：GitHub 仓地址改主地址。
- `ops/ci-runner/README.md` / `ops/ci-runner/docker-compose.yml`：CI 侧 insteadOf 与示例仓地址同步。
- **刻意不动**：`src/main/resources/seed/plugins/website/skills/deploy-website/SKILL.md` 的 `MashiroKai/nebflow-website`（另一个私有仓）；`PluginSourceCatalog.GitBase = git@github.com:MashiroKai`（命名空间基址）。

### README 减负
- 新增 `WEIXIN-ILINK.md`（根层）：旧 README「Weixin (iLink) channel」整段协议级内容原样迁入（前置条件 / 运行方式 / 扫码绑定 / sidecar 控制端点 / 发送方准入 / 入站腿）。README 只留一句口径 + 链接。

## Verification

- `sbt -batch "scalafmtCheckAll" "testOnly *BrandingSpec*"`：**scalafmt success（49 s，1039+1429 源文件）**；**BrandingSpec 6/6 passed**（含 `githubRepo == "stand"` 与 brand.conf 过 classpath 的实断言）。
- `node <evidence>/check-readme-links.mjs <worktree>`：README.md + README.en.md 共 **27 条相对链接全部命中实文件**，10 张 PNG 逐张验头（`3200x1040` … `2800x1236`）且均 ≤ 2 MB，零 orphan。
- `bash scripts/check-no-tracked-artifacts.sh`：**绿**（索引零过程产物；B 面探针 `src=3882` 证明检测器未瞎）。
- `node scripts/check-local-coupling.mjs --root .`：`ship_hits=52`，与**未改动基线逐字相同**（基线以 `git stash push -u` 实测：`ship_hits=52 suppressed=0`）——本批净增 0 命中。中途曾因 README 写入 `USTC` 触发 STRICT 词 `\bustc\b`（53 命中），已改口径消除。
- `node scripts/check-scala-layers.mjs`：RED 门，**基线同样 RED**（stash 态复测 exit=1，包图强连通分量 social/bridge/agent/… 为既有现状），非本批引入。

## Evidence

- `D:\stand\stand\.stand\tmp\github-glow\evidence\` — `shots-review.png`（实拍件合规自检拼版）、`figs/`（出图中间态与 `_review`/`_hero_final` 视觉自检版）。
- 出图脚本：`.stand/tmp/github-glow/scripts/gen-figures.mjs`（zh/en 双版，chromium 精确裁切 + overflow/overlap 断言）；链接校验：`scripts/check-readme-links.mjs`。两者均为过程脚本，不入库。
