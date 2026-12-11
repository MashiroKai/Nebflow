package nebflow.cli

/**
 * Auto-discovery registry for all CLI commands.
 * Add new CliCommand implementations here.
 */
object CommandRegistry:

  private lazy val commands: Map[String, CliCommand] =
    List[CliCommand](
      // System commands (offline)
      VersionCommand,
      StartCommand,
      StopCommand,
      StatusCommand,
      DoctorCommand,
      HelpCommand,
      UpdateCommand,
      UninstallCommand,
      AutoStartCommand,
      // Gateway commands
      ChatCommand,
      RunCommand,
      AskCommand,
      InterruptCommand,
      SessionCommand,
      FolderCommand,
      ModelCommand,
      ThinkingCommand,
      ConfigCommand,
      ProviderCommand,
      McpCommand,
      AgentCommand,
      SkillCommand,
      PluginCommand,
      MemoryCommand,
      // CLI 命令补全批（chain-clicomplete，2026-09-20）：**append-only 新增两行**。
      // 既有条目一字未动、未重排、未整表重格式化 —— login 段同写本件，只增不改
      // 是避免同件冲突的唯一形态。
      HealthCommand,
      LogsCommand,
      // headless 批 login 段（chain-headless-lifecycle，2026-09-20）：**append-only 新增三行**
      // （D-H7 案 ⒝：login + logout + whoami 三件齐）。既有条目一字未动、未重排、
      // 未整表重格式化 —— 本件为多段共写面，只增不改是避免同件冲突的唯一形态。
      LoginCommand,
      LogoutCommand,
      WhoamiCommand,
      // phase 2 daemon 批（2026-10-10）：append-only 新增 restart（stop→start
      // 编排命令；stop 本体迁回 StopCommand 走既有注册）。
      RestartCommand,
      // Phase 3b session-rail batch: append-only two lines — `token`
      // (print/rotate: break-glass ticket + token rotation) and `sessions`
      // (revoke: console sessions, deliberately distinct from the singular
      // chat-domain `session` command). Existing entries untouched, unsorted,
      // un-reformatted — add-only is the only accepted shape in this file.
      TokenCommand,
      SessionsCommand,
      // Phase 3c D6-guard batch: append-only one line — `bind` (confirm: the
      // binding-transfer confirmation code minted on the OLD host; gateway
      // and relay required, never offline-classified). Same add-only shape.
      BindCommand,
      // 密钥 CLI 批（密钥能力三件套 A 件，作者令 2026-11-01）：append-only 一行
      // —— `secrets`（`stand secrets list` = 元数据清单零值；bare = 用法提示）。
      // 同 phase 3b token/sessions 族：密钥域 CLI 读面，离线归类见 CliRouter。
      SecretsCommand,
      // 测试输入面 M2（workspace-compute R1a，作者令 2026-11-19）：append-only 一行
      // —— `test`（snapshot / verify / diff / slot：快照冻结、清单校验、独占执行槽）。
      // 纯本机命令，离线归类同 secrets 族（见 CliRouter 的 OfflineSubcommands）。
      TestCommand,
      // 工具 CLI 原生化批（作者令 2026-12-01「tools 下的工具我都是要做成 cli 的」）：
      // append-only 一行 —— `recall`（stand-recall 原生引擎：检索/--update/--rebuild）。
      // 离线归类见 CliRouter.OfflineCommands；迁移模式见 cli/module-doc.md。
      RecallCommand,
      // 宿主保护第一期（heap-cap 支，2026-12-02）：append-only 一行 —— `jvm-args`
      // （堆上限只读对账口；单点 JvmHeapPlan，与 DaemonSpawn 拼装同源）。离线归类。
      JvmArgsCommand,
      // 主机平滑迁移 S2/S3（host-migration-engine，2026-12-02）：append-only 两行 ——
      // `pack`（只读打包 + 会话保留单点过滤）与 `apply`（校验清单 + 原子落位/回滚）。
      PackCommand,
      ApplyCommand,
      // 多租户隔离步骤 2（2026-12-02）：append-only 一行 —— `switch`（显式切号：
      // 登出A → 停引擎 → 未登录层网页登录B → 指针就位 → 重启引擎）。离线归类。
      SwitchCommand,
      // 多租户隔离步骤 3（2026-12-02）：append-only 一行 —— `migrate`（平铺老用户
      // 显式迁移到账号根，保留原件可回滚）。离线归类。
      MigrateCommand,
      // 命名收拢（cli-account-rename，2026-12-02）：append-only 一行 —— `account`
      // （本机账号组：switch / migrate 子命令；旧 switch / migrate 保留为弃用别名）。
      AccountCommand,
      // 账本双库片 1c（structured-memory，2026-12-05）：append-only 一行 ——
      // `memory-db`（结构化记忆库只读读数：stats；零写面、离线归类）。
      // 本件 append-only：既有条目一字未动、未重排、未整表重格式化。
      MemoryDbCommand,
      // stand-<tool> 全局 CLI 化批（2026-12-09）：append-only 四行 ——
      // `terms` / `messages` / `plugins` / `profile`（薄封装透传至对应脚本，
      // 任何 cwd 可用；离线归类见 CliRouter.OfflineCommands）。
      TermsCommand,
      MessagesCommand,
      PluginsCommand,
      ProfileCommand,
      ChangeCommand,
      BotsCommand,
      ProjectsCommand,
      // 账本清淤专项（作者令 2026-12-10）：append-only 一行 —— `task-ledger`
      // （统一账本 open 淤积扫描与批量闭环 dredge；默认 dry-run，actor=dredge 留痕）。
      // 与 TaskLedgerDueReminder 的 stale-evidence 兜底互补：提醒管增量，清淤管存量。
      TaskLedgerCommand
    ).map(c => c.name -> c).toMap

  def get(name: String): Option[CliCommand] = commands.get(name)
  def all: List[CliCommand] = commands.values.toList.sortBy(_.name)
end CommandRegistry
