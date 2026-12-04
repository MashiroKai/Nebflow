import Dependencies._

ThisBuild / scalaVersion := "3.5.2"
ThisBuild / semanticdbEnabled := true
ThisBuild / semanticdbVersion := scalafixSemanticdb.revision

lazy val root = (project in file("."))
  .settings(
    // L2 rebrand: name/organization (hence the assembly jar name) derive
    // from repo-root brand.conf via project/Branding.scala — the only edit
    // point for a rename. With brand.conf lowerName = stand the artifact is
    // stand-assembly-<VERSION>.jar (legacy nebflow-assembly-*.jar files from
    // older checkouts are NOT cleaned by the build — installers dual-glob).
    name := BrandingBuild.lowerName,
    version := IO.read(file("VERSION")).trim,
    organization := BrandingBuild.lowerName,
    // Include VERSION file in JAR so runtime version detection works from any directory
    Compile / unmanagedResources += baseDirectory.value / "VERSION",
    // L1 rebrand: repo-root brand.conf is the ONLY edit point for brand values;
    // package it into the JAR so runtime Branding reads it from the classpath.
    // No second copy under src/main/resources — single source, no drift.
    Compile / unmanagedResources += baseDirectory.value / "brand.conf",
    // 统一更新系统 M3（2026-10-20）：构建身份 BUILD_SHA —— 构建期 git short sha
    // 生成进 managed resources，`nebflow.Version.build` 从 classpath 读取（心跳
    // `build` 字段自报；DESIGN §5 `build` 字段 / 现状缺口 #4 的机器可读化）。
    // git 不可用（tarball 构建）⇒ 写 "dev"，Version 侧回退链兜底。内容不变不重写，
    // 避免无谓的 rejar。
    Compile / resourceGenerators += Def.task {
      val out = (Compile / resourceManaged).value / "BUILD_SHA"
      val sha =
        try {
          import scala.sys.process.*
          Seq("git", "rev-parse", "--short", "HEAD").!!.trim
        } catch { case _: Exception => "dev" }
      if (!out.exists() || IO.read(out).trim != sha) IO.write(out, sha)
      Seq(out)
    }.taskValue,
    // imagegen 双层批（2026-10-24）+ 功能开放批（作者令 2026-10-30 18:22 逐字：
    // 「生图功能以及 消息 联系功能怎么还没开放出来？直接开放出来。」——正式开放，
    // 本令取代 2026-10-24「标记调试状态、发版自动剔除」的缺省姿态）：编译期 seal
    // 缺省翻转为**编入**——`STAND_IMAGEGEN=0|false`（env 或 -Dstand.imagegen=0）
    // 的构建把生图能力从产物剔除（应急封存开关，机制保留）；不带该变量的构建
    // ⇒ ImageGenSeal.CompiledIn = true ⇒ 全部交付点（工具注册表、Nebula 固定面、
    // REST 路由）在场。DebugLabel 随正式开放退役为空串（状态投影线框保留该字段，
    // 任何面不得再渲染「调试中」文案；三处渲染点已在同一批撤除）。验证锚 =
    // ImageGenSpec 的 seal 断言组（CompiledIn 镜像断言两形态自洽）。
    Compile / sourceGenerators += Def.task {
      val raw = sys.env.get("STAND_IMAGEGEN").orElse(sys.props.get("stand.imagegen"))
      val enabled = raw.forall(v => v != "0" && !v.equalsIgnoreCase("false"))
      val out = (Compile / sourceManaged).value / "nebflow" / "core" / "ImageGenSeal.scala"
      val content =
        s"""package nebflow.core
           |
           |/** 编译期生成——本文件由 build.sbt sourceGenerators 产出，禁手改。 */
           |object ImageGenSeal {
           |  final val CompiledIn: Boolean = $enabled
           |  final val DebugLabel: String = ""
           |}
           |""".stripMargin
      IO.write(out, content)
      Seq(out)
    }.taskValue,
    // P1 web bundle: mount build/ (containing web-dist/) as a resource dir ONLY
    // when explicitly requested via -D<lowerName>.webdist=1 (CI: sbt
    // -D${LOWER_NAME}.webdist=1 assembly). The legacy hardcoded -Dnebflow.webdist
    // stays accepted (dual read, L3 parity). A dev machine that once ran
    // scripts/build-web.mjs must not have `sbt run` silently serve the stale
    // dist tree instead of the live sources.
    Compile / unmanagedResourceDirectories ++= {
      val d = baseDirectory.value / "build"
      val prop = s"${BrandingBuild.lowerName}.webdist"
      if (sys.props.contains(prop) && (d / "web-dist" / "index.html").exists()) Seq(d)
      else Seq.empty
    },
    // 发布态必须 dist 且 fresh（2026-11-21）：装配带 webdist 属性时，资源收集前先经
    // `build-web.mjs --ensure` 判内容新鲜度——源已变即就地重打包；打包失败 ⇒ 装配失败，
    // 绝不把过期 dist 静默打进 jar。CI 的显式 build-web 步骤仍在前，本闸是同款兜底。
    Compile / unmanagedResources := (Compile / unmanagedResources)
      .dependsOn(Def.task {
        val base = baseDirectory.value
        if (sys.props.contains(s"${BrandingBuild.lowerName}.webdist")) {
          val rc = scala.sys.process.Process(Seq("node", "scripts/build-web.mjs", "--ensure"), base).!
          if (rc != 0) sys.error(s"web-dist freshness ensure failed (node scripts/build-web.mjs --ensure, rc=$rc)")
        }
      })
      .value,
    scalaVersion := "3.5.2",
    libraryDependencies ++= Seq(
      // CLI
      scopt,
      // Terminal
      jline3Terminal,
      jline3Reader,
      // HTTP client
      sttpCore,
      sttpFs2Backend,
      // HTTP server (gateway)
      http4sEmberServer,
      http4sDsl,
      http4sCirce,
      // Streaming
      fs2Core,
      // Effect
      catsEffect,
      catsCore,
      pekkoActorTyped,
      // JSON
      circeCore,
      circeParser,
      circeGeneric,
      circeYaml,
      // Process / File
      osLib,
      // Logging
      logbackClassic,
      logbackCore,
      // Feishu (Lark) official SDK + slf4j arbitration (see Dependencies.scala)
      feishuOapiSdk,
      slf4jApi,
      // Browser automation (optional — not bundled in distribution, detected at runtime)
      playwright % "provided",
      // Diff
      diffUtils,
      // Search data layer (datalayer-spec 批)：SQLite FTS5 分片索引（设计稿 §4.1）
      sqliteJdbc,
      // Testing
      munit,
      munitCatsEffect,
      catsEffectTestkit
    ),

    // Compiler options
    scalacOptions ++= Seq(
      // ── 两个常量，不是一个数（2026-09-10 收尾补正）─────────────────────
      // 运行时门槛 = 21（README / CONTRIBUTING / Dockerfile / 两份安装器 /
      // doctor / GatewayMain 启动闸 —— 全部由 scripts/check-jdk-baseline.sh 钉）。
      // 编译期字节码目标 = 17（就是下面这一行）。两者刻意**不相等**，且目标
      // 必须严格低于门槛（门禁 A-7a 钉死这个不等式）。
      //
      // 为什么目标要低一档：
      //   · 产物必须在门槛以下那一档 JVM 上**能加载**。否则
      //     src/main/scala/nebflow/core/JvmRequirement.scala 的人话报错
      //     （"requires Java 21 or newer" + 平台升级指引 + Jar:/Java: 诊断）
      //     根本跑不到：17 容器里连 nebflow.Main 都加载不了，JVM 直接抛
      //     UnsupportedClassVersionError（实测 class file version 65 > 61）。
      //   · `nebflow update | doctor | version` 是自修入口，必须在"待升级的
      //     那台机器"上可运行（立项约束：闸放 GatewayMain.run 首行，不放
      //     Main.run）。字节码 65 会把它们一起焊死 —— 用户只剩卸载重装。
      //
      // 为什么这不是"把 API 面放开"：
      //   · `-release` 同时钉 API 面与字节码目标；17 的 API 面是 21 的**子集**，
      //     API 漂移从机制上更不可能，不是更可能。
      //   · Scala 3.5.2 无法把"API 面 21"与"输出字节码 17"拆开：-release 与
      //     -java-output-version 是同一个设置，同时给会直接
      //     "Flag -java-output-version set repeatedly"；单独给
      //     -java-output-version:17 同样把 API 面降到 17（两者均实测）。
      //   · 运行时门槛 21 由启动闸 + doctor + 安装器 + Dockerfile + 本门禁
      //     共同承担，**不靠字节码目标承担**。
      //
      // 因此 A-5 断言的是字节码目标 == 17（不是 21），A-7a 断言 17 < 21，
      // A-7b 断言 jar 内 Main.class major == 61。把这里改回 "-release:21"
      // 会让 17 侧的人话报错重新不可达 —— 那是回退，不是修复。
      // 详见 CONTRIBUTING.md「Prerequisites」与 scripts/check-jdk-baseline.sh 文件头。
      "-release:17",
      "-encoding",
      "utf8",
      "-deprecation",
      "-feature",
      "-unchecked",
      "-language:implicitConversions",
      "-language:higherKinds",
      "-Xfatal-warnings"
    ),
    Compile / run / mainClass := Some("nebflow.Main"),
    run / fork := true,
    run / connectInput := true,

    // Tests share PathUtil global state — sequential execution prevents interference
    Test / parallelExecution := false,

    // 阶段 2c（MemoryNoteToolSpec 引入）的 `Test / testGrouping` 特例已随该 spec
    // 退役一并删除（memory-family-retirement 批 2026-09-29）：当时引入独占 forked
    // JVM 的唯一理由 = 「MemoryNoteToolSpec 全程依赖 dataRoot 重定向，需把
    // MemoryStore MtimeCache 的首触钉定与其余 suite 隔开」。该 spec 本体已删净 ⇒
    // 分组无成员 ⇒ 整块移除。**其余 suite 的执行形态零变化**：原 `rest` 组本就是
    // 「除该 spec 外的全部 suite + InProcess」，使 in-process 组的成员集合与顺序
    // 在删除前后逐一相同。
    // db 接线二阶 B4（OS 级 kill -9 chaos 批）恢复同一先例形态：DbKill9ChaosSpec
    // 需要真实子 JVM（`java -cp <java.class.path>` 直启 DbChaosChild），而 in-process
    // sbt 分层 classloader 的 java.class.path 不含测试依赖 jar——forked 测试 JVM 才
    // 携带完整 classpath ⇒ 该 spec 独占 SubProcess 组；其余 suite 维持 InProcess 单
    // 组，成员集合与顺序零变化（空组无成员时 sbt 自然跳过）。
    Test / testGrouping := {
      val tests = (Test / definedTests).value
      val chaos = tests.filter(_.name == "nebflow.db.chaos.DbKill9ChaosSpec")
      val reminderProcesses = tests.filter(_.name == "nebflow.agent.TaskLedgerPassiveReminderSpec")
      // Picker temporarily changes JVM user.home; isolate it from in-process background fibers.
      val picker = tests.filter(_.name == "nebflow.gateway.ws.PickerBrowseFrameSpec")
      val nfPathProbe = tests.filter(_.name == "nebflow.gateway.nf.NfPathEncodingProbeSpec")
      val rest = tests.filterNot(t =>
        t.name == "nebflow.db.chaos.DbKill9ChaosSpec" || t.name == "nebflow.agent.TaskLedgerPassiveReminderSpec" || t.name == "nebflow.gateway.ws.PickerBrowseFrameSpec" || t.name == "nebflow.gateway.nf.NfPathEncodingProbeSpec"
      )
      Seq(
        Tests.Group("in-process-suites", rest, Tests.InProcess),
        Tests.Group("picker-home-isolated", picker, Tests.SubProcess(ForkOptions())),
        Tests.Group("nf-path-home-isolated", nfPathProbe, Tests.SubProcess(ForkOptions())),
        Tests.Group("db-kill9-chaos-isolated", chaos, Tests.SubProcess(ForkOptions())),
        Tests.Group("task-ledger-process-isolated", reminderProcesses, Tests.SubProcess(ForkOptions()))
      )
    },

    // Java options —— 本工程 JVM 选项的唯一来源（🔴 禁在第二处散落同名选项）。
    // JVM 不会自建 -Xlog:gc:file / -XX:HeapDumpPath 的父目录，而 fork 的 JVM 是在
    // javaOptions 求值之后才 spawn ⇒ 目录前置创建只能放在本单点、且先于 JVM 启动。
    // 两条路径均为仓内相对形态（.nebflow/ 由根 .gitignore 整体覆盖；禁用户绝对路径）。
    javaOptions ++= {
      IO.createDirectory(baseDirectory.value / ".nebflow" / "logs" / "jvm")
      Seq(
        "--add-opens",
        "java.base/java.lang=ALL-UNNAMED",
        "-XX:+UseZGC",
        "-XX:+ZGenerational",
        "-Xms512m",
        // 堆上限按机器比例（12.5%：本机 16GB ⇒ 2GB，与旧 -Xmx2g 等价、零行为变化，
        // 换机自适应）。作者已显式拒绝「升 3GB」⇒ 🔴 不得取 25%（本机即 4GB）；
        // 日后加大配额 = 只改这一个数（须新裁）。🔴 不得与任何 -Xmx 并存（会被覆盖成死码）。
        // 宿主保护第一期（2026-12-02）：本块只剩 dev/sbt fork 面的 JVM 选项；**发行面
        // 的堆上限单点 = `nebflow.cli.JvmHeapPlan`**（比例+夹取+配置键 + OOM 开关/转储
        // 水位闸，`stand jvm-args` 可对账）——改堆默认去那里，不要在本块加发行面参数。
        "-XX:MaxRAMPercentage=12.5",
        "-XX:+UseStringDeduplication",
        "-XX:+AlwaysPreTouch",
        // OOM 即硬退出（失败语义 = 硬退出 → 看门狗拉起 → 约几分钟不可用；作者已知并接受）。
        "-XX:+ExitOnOutOfMemoryError",
        // OOM 时转储；单发磁盘代价 ≈ 堆大小（本机 ≈ 2GB）。路径为相对形态。
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=.nebflow/logs/jvm/",
        "-XX:ErrorFile=.nebflow/logs/jvm/hs_err_pid%p.log",
        // GC 日志自带上限轮转（5 个文件 × 10M），同样落相对运行时路径。
        "-Xlog:gc*:file=.nebflow/logs/jvm/gc.log:time,uptime:filecount=5,filesize=10M",
        // phase 2 daemon 批（§1.5 前台豁免）：sbt fork 出的 nebflow.Main 标记为
        // 前台形态 —— dev/sbt 链保持今日逐字节的前台行为（quit stdin 链 / Ctrl+C /
        // 进程树形态零变化），产品面（assembly jar）不设此属性 ⇒ 走 daemon 分支。
        // 刻意加在本裸块 Seq 末尾（同一机制同一路径，零新 scope —— 新开
        // `(Compile, run) / javaOptions` scope 有委托链断链风险）。
        "-Dnebflow.start.foreground=true",
        // 邮件后台面开关（送达链路修复批 2026-11-23 P1④，作者 09:45 令「都做」）：
        // 2026-11-03 seal 批（邮件后台投递进程封存）把 HeldDeliveryWatchdog 一并
        // 关停——裁断：held 回执催注腿 ≠ 邮件投递进程，是**投递可靠性自检**，
        // 11-03 封存令对本腿属误伤（见 GatewayMain boot 链注释与 Defaults
        // MailProcessEnabled 注）。本机 dev/sbt 链显式开启：HeldDeliveryWatchdog
        // 重新进 boot 链（gateway 重启后生效）。发布面如需封存，打包脚本显式
        // `-Dnebflow.mail.process.enabled=false`（同一 mainClass，装配级默认）。
        "-Dnebflow.mail.process.enabled=true"
      )
    },

    // Assembly settings (fat JAR fallback)
    assembly / assemblyMergeStrategy := {
      case x if x.endsWith("module-info.class") => MergeStrategy.discard
      // Seed resources pass through untouched: sbt-assembly's default strategy
      // renames license/readme files at ANY depth (even the project's own
      // resources), which corrupted the cold-start seed mirror — e.g. seed
      // plugins/slideblocks/skills/slideblocks/LICENSE shipped as
      // "LICENSE_<assemblyJarName>", breaking seed→plugin byte fidelity and
      // diverging the jar-seeded digest from the repo seed. seed/ has exactly
      // one source jar, so `first` is the faithful pass-through.
      case x if x.startsWith("seed/") => MergeStrategy.first
      // web/ is likewise single-source (the project's own resources); the
      // default rename-on-collision suffixed vendor doc files (LICENSE /
      // README.md) with the assembly jar name, making them unreachable at
      // their served paths and tripping verify-web-assets.
      case x if x.startsWith("web/") => MergeStrategy.first
      case x =>
        val oldStrategy = (assembly / assemblyMergeStrategy).value
        oldStrategy(x)
    },
    assembly / mainClass := Some("nebflow.Main")
  )
  .enablePlugins(AssemblyPlugin)
