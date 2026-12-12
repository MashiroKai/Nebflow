<div align="center">

# Stand

**人带领智能体的组织智能工作台**

Super Agent 之后，是组织智能：多人多机的虚拟工作空间——一个常驻 Bot 专职守一个项目，好友与群聊打通人与人，多设备接续把工作现场带走。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/MashiroKai/stand?include_prereleases&label=release)](https://github.com/MashiroKai/stand/releases)
[![Stars](https://img.shields.io/github/stars/MashiroKai/stand)](https://github.com/MashiroKai/stand/stargazers)
![Platform](https://img.shields.io/badge/platform-macOS%20%7C%20Linux%20%7C%20Windows-lightgrey.svg)

[官网](https://mystand.space) · [Releases](https://github.com/MashiroKai/stand/releases) · [文档](https://mystand.space/docs)

**简体中文 | [English](README.en.md)**

</div>

![Stand · 人带领智能体的组织智能工作台](docs/assets/readme/hero.png)

Stand 跑在你自己的机器上：一个自包含 JAR 起一套浏览器工作台，聊天、多智能体项目编排、定时任务都在里面。数据留在本机；跨设备走你自己的 Stand 账号。启动与品牌迁移见 [REBRAND.md](REBRAND.md)。

## 60 秒看懂

组织智能有三条腿，三条都在这一套工作台里：

![三条腿](docs/assets/readme/org-intelligence.png)

- **人与 BOT**：一个常驻 Bot 专职守一个项目。它有自己独立的人设、头像与模型配置，以及一条连续的单项目记忆——项目背景、工程习惯、历史决策都留在里面，打开就能接着上次往下做。冒出来的新想法、拿不准的技术方案，开一个**临时会话**聊：它只做只读讨论，不污染常驻上下文，也不动你的文件。方案聊顺了，一句 `@` 就能把它交接给负责这个项目的常驻 Bot 去执行（`HandoffToBot`），思考和落地分开又接得上。
- **人与人**：按账号或邮箱加好友、发起群聊。大家在同一个工作台里对齐分工，还能各自带上自己的 Bot 一起干活，讨论出来的任务直接转给智能体去跑。好友消息经设备互联送达，属于尽力而为（best-effort），不保证必达。
- **多设备**：设备花名册列出每台设备的在线状态与连接方式（P2P 直连或中继），每台设备都是独立入口；换台机器打开控制台，一键跨端接管，工作现场接着走。需要升级时全设备统一更新。

### 人与 BOT：临时会话聊方案，一句 @ 交接执行

![临时会话与交接](docs/assets/readme/bot-handoff.png)

### 看板与文档：BOT 干完就汇报，产出归项目

![看板与产出](docs/assets/readme/canvas-report.png)

对着文件提问、让 Bot 把结果整理成笔记与图表，产出在项目里直接打开（Canvas 标签页、markdown / 表格 / 图片查看器）。

### 方向盘在人手里

引擎不是撒手不管的自走炮：

- Bot 拿不准的分支会通过 **AskHost** 主动请示你；你也能随时接管浏览器等现场操作，做完再交还给它。
- Bot 要以你的身份向好友或其它设备外发消息时，发出前弹**允许发送**确认卡片（`SendConfirm`）。没有你的点头，它不擅自越界。
- 写文件、跑危险命令按权限级别逐次审批；Bot 派发的任务继承来源会话或 Bot 的生效级别。

## 快速开始

macOS / Linux：

```bash
curl -fsSL https://mystand.space/install.sh | sh
```

Windows（PowerShell）：

```powershell
irm https://mystand.space/install.ps1 | iex
```

然后启动工作台：

```bash
stand start    # 浏览器打开 http://localhost:6138
```

安装脚本在缺 Java 21 与 ripgrep 时会自动补上。Releases 里的自包含 JAR 也可直接下载运行。源码构建（Java 21+、sbt）：

```bash
sbt assembly
```

### 本地开发：一步进登录态面板

`scripts/coldstart-lt.sh` 一条命令起一个**独立冷启实例**（自己的 home `/tmp/stand-lt`、自己的端口 **8199**，与 6138 / 8097 都不撞），启动后直接把浏览器打开在**已登录**的 `http://localhost:8199/?ticket=…`，不经过 mystand.space，也不走 Logto：

```bash
./scripts/coldstart-lt.sh            # 起实例 → 浏览器打开已登录面板
./scripts/coldstart-lt.sh --no-open  # 只打印登录后的 URL
DRY_RUN=1 ./scripts/coldstart-lt.sh  # 只预览，不动任何东西
```

可调项：`LT_PORT`（默认 8199，**6138 直接拒绝**——脚本从不碰在跑的主实例）、`LT_HOME`、`LT_NET`（默认 `off`，测试实例零外联）、`LT_SECRETS_DIR`。它只跟冷实例的 loopback 口说话，不给自己加任何认证旁路。

## 架构

![架构](docs/assets/readme/architecture.png)

Stand 用 **Scala 3** 写，跑在自有 actor 运行时上（消息传递与状态管理），**Apache Pekko Typed** 提供受管的一次性定时器与原生 Flow 结果桥生命周期，**http4s / cats-effect** 承载 HTTP、WebSocket 与副作用编排，两层之间是显式的边界。工作组织成 **项目 → 节点**：根会话把目标派发成节点图（`Delegate`），每个节点在隔离的 git worktree 里执行，结果沿出边收集后合并。历史上的任务分发器（dispatcher）已退役，现由根会话与 `Delegate`（`mode=kernel`）承担。整套东西打成单个自包含 JAR 由你自己托管——前端从内嵌资源提供，没有独立的前端构建步骤。

## 渠道

- **微信（iLink）**：通过官方 ClawBot 插件接入，插件挂在你的 OpenClaw host 上；Stand 只提供接缝，不实现 iLink 协议。扫码即可完成绑定，凭据不进仓、不进日志。细节见 [微信（iLink）渠道](WEIXIN-ILINK.md)。
- **飞书**：在飞书开放平台建企业自建应用并加机器人能力，把 App ID / App Secret 填进社交面板的飞书卡片，验证保存后绑定会话；飞书消息进该会话，回复原路发回。

更多接入细节与截图在官网文档：[mystand.space/docs](https://mystand.space/docs)。

## 插件与技能

缺什么能力就给项目配什么：插件按项目常驻，装上即可用；技能是带 YAML frontmatter 的提示模板，兼容 Claude Code、Codex 生态。三档记忆（用户 / 智能体 / 项目）、MCP 外部工具、hooks 与定时任务都在同一套面板里管理。

## 贡献与许可

日常开发在内部 Git 实例上进行，GitHub 仓（`github.com/MashiroKai/stand`，远端 `origin`）是现行的 CI 与发布仓。**不接收外部 pull request**；发现问题是欢迎的，走 issue 即可。内部分支与提交约定见 [CONTRIBUTING.md](CONTRIBUTING.md) / [CONTRIBUTING.zh-CN.md](CONTRIBUTING.zh-CN.md)。

品牌名、域名、仓库地址的唯一编辑点是 [`brand.conf`](brand.conf)，改名流程见 [REBRAND.md](REBRAND.md)。

[MIT License](LICENSE) · 见 [NOTICE.md](NOTICE.md)
