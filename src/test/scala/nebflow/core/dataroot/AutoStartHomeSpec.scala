package nebflow.core.dataroot

import nebflow.core.AutoStartService

import java.nio.file.Files

/**
 * 三层数据根批 · B1 第二腿 —— **验收 V6（autostart `--home`）的红证据 spec**。
 *
 * == 编号口径（勿混）==
 * 本文件用**派单验收编号 V6** = 「launchd plist 与 schtasks 命令行、desktop entry 三者渲染文本
 * 都含 `--home <账号根>`；平台不可用侧用纯渲染函数断言并注明」。契约里的「V3 迁移与 autostart」
 * 是**实现腿分组**，不是验收编号。
 *
 * == 断言原文（派单）==
 * 「V6（launchd plist 与 schtasks 命令行、desktop entry 三者渲染文本都含 `--home <账号根>`；
 * 平台不可用侧用纯渲染函数断言并注明）」
 *
 * == 契约权威（design-api.md §8.2 + §10 A12）==
 * - `programArguments(javaBin, jarPath, accountHome: Option[os.Path])`：有账号根时**尾部追加**
 *   `"--home", home.toString`；`None` ⇒ **逐字节等于今日输出**（老 plist / 未登录 autostart 不变，A12 后半）；
 * - `renderPlist` / `renderDesktopEntry` / `enableWindows` 的 `schtasks /tr` cmd 同步追加；
 *   `renderDesktopEntry` 的 `Exec=` 行同样是含 `--home` 的形态；
 * - 「**不加新旗标**」：`--home` 同时接受机器根与账号根，由阶梯第 0 档（`profile.json` 存在）判别（§8.2）——
 *   所以这里断言的就是作者裁定的「autostart 追加 `--home <账号根>`」逐字成立。
 *
 * == 两处实现腿需要照此落名的点（契约未冻结签名，写在这里而不是含糊过去）==
 * 1. `renderDesktopEntry`：契约 §8.2 要求它的 `Exec=` 行含 `--home`，但没给参数表。本 spec 按
 *    `programArguments` 的同款加参模式调用 `renderDesktopEntry(javaBin, jarPath, accountHome)`；
 *    实现腿若选别的形态（例如接 args），**回改本 spec 并同步 §8.2**，不要留两套口径。
 * 2. Windows 面纯渲染函数：三层数据根批时是 `renderWindowsTaskCmd`（`schtasks /tr` 串）；自启
 *    rc=1 事故批（2026-12-02，`\NebflowAutoStart` 登录自启 exit 1 引擎没起 4h20m）把它换代为
 *    `renderWindowsTaskAction(javaBin, jarPath, accountHome, port): (Command, Arguments)` ——
 *    任务动作**直启 java**，不再经 powershell 包装（旧形 `-Command ""<带空格路径>" …"` 被
 *    powershell.exe 去引号规则按空格裂开 ⇒ CommandNotFoundException ⇒ exit 1，java 从未执行；
 *    真实计划任务复现 rc=1、修形 rc=0，证据 `.stand/tmp/apply-fixes/evidence/repro-*.txt`）。
 *
 * == 平台不可用侧的注明 ==
 * 本机 = macOS：Windows 的 `schtasks` 与 Linux 的 `.desktop` 都**不可执行**，因此两侧只用**纯渲染函数**
 * 断言文本（不起进程、不碰注册表 / XDG 目录）；launchd 侧同样**只渲染不落盘**（不写
 * `~/Library/LaunchAgents`，不跑 `launchctl`）—— 本 spec 全程零副作用，不碰 `~/.stand`。
 */
class AutoStartHomeSpec extends munit.FunSuite:

  private val JavaBin = "/usr/bin/java"
  private val Jar = "/opt/stand/stand-assembly-2026.10.jar"
  private val BundleJar = "/Applications/stand.app/Contents/app/stand.jar"

  /** 今日形态（改造前）的程序参数 —— A12「None 分支逐字节等于今日」的基准。 */
  private val TodayJarArgs = List(
    JavaBin,
    "--add-opens",
    "java.base/java.lang=ALL-UNNAMED",
    "-jar",
    Jar,
    "start",
    "--no-browser"
  )

  private val TodayBundleArgs = List(
    "/Applications/stand.app/Contents/MacOS/stand",
    "start",
    "--no-browser"
  )

  /** 今日形态（改造前）`.desktop` 的 Exec 行。 */
  private val TodayDesktopExec =
    s"Exec='$JavaBin' --add-opens java.base/java.lang=ALL-UNNAMED -jar '$Jar' start --no-browser"

  /** 样本账号根：派单指定的 /tmp/b1-red-*，用完即删（本 spec 只用其字符串形态，不往里写任何东西）。 */
  private def withAccountHome[T](f: os.Path => T): T =
    val root = os.Path(Files.createTempDirectory("b1-red-"))
    try f(root / "accounts" / "acct-a")
    finally os.remove.all(root)

  test("V6: programArguments 尾部追加 --home <账号根>（jar 形态与 bundle 形态），None 逐字节等于今日（A12）"):
    withAccountHome { accountHome =>
      // None ⇒ 逐字节今日形态：老 plist / 未登录 autostart 一个字节都不许变
      assertEquals(
        AutoStartService.programArguments(JavaBin, Jar, None),
        TodayJarArgs,
        "None 分支必须逐字节等于今日 jar 形态（A12 后半：AutoStartServiceSpec 的钉死断言不许改）"
      )
      assertEquals(
        AutoStartService.programArguments(JavaBin, BundleJar, None),
        TodayBundleArgs,
        "None 分支在 jpackage 捆绑形态下同样逐字节不变"
      )

      // Some ⇒ 尾部追加 ["--home", 账号根]
      val jarArgs = AutoStartService.programArguments(JavaBin, Jar, Some(accountHome))
      assertEquals(jarArgs.dropRight(2), TodayJarArgs, "有账号根时只在**尾部**追加，其它参数次序不动")
      assertEquals(jarArgs.takeRight(2), List("--home", accountHome.toString), "追加形态逐字：--home <账号根>")

      val bundleArgs = AutoStartService.programArguments(JavaBin, BundleJar, Some(accountHome))
      assertEquals(bundleArgs.dropRight(2), TodayBundleArgs, "bundle 分支同样只尾部追加")
      assertEquals(bundleArgs.takeRight(2), List("--home", accountHome.toString), "bundle 分支也带 --home（不得漏）")
    }

  test("V6: launchd plist 渲染文本含 --home <账号根>（只渲染不落盘、不跑 launchctl）"):
    withAccountHome { accountHome =>
      val args = AutoStartService.programArguments(JavaBin, Jar, Some(accountHome))
      val plist = AutoStartService.renderPlist(
        "com.stand.gateway",
        args,
        "/tmp/b1-red-autostart.log",
        "/tmp"
      )
      assert(plist.contains("<string>--home</string>"), s"plist 的 ProgramArguments 必须含 --home：$plist")
      assert(
        plist.contains(s"<string>$accountHome</string>"),
        s"plist 必须含账号根字面（可点路径）：$plist"
      )
      assert(plist.contains("<string>start</string>"), "程序参数其余部分仍完整")
      assert(plist.contains("<key>RunAtLoad</key>"), "plist 结构不得被这次改动破坏")

      // 负控：None 分支的 plist 不得出现 --home
      val nonePlist = AutoStartService.renderPlist(
        "com.stand.gateway",
        AutoStartService.programArguments(JavaBin, Jar, None),
        "/tmp/b1-red-autostart.log",
        "/tmp"
      )
      assert(!nonePlist.contains("--home"), s"None 分支的 plist 不得含 --home：$nonePlist")
    }

  test("V6: desktop entry 的 Exec= 行含 --home <账号根>（Linux 面纯渲染断言，本机不落盘）"):
    withAccountHome { accountHome =>
      val entry = AutoStartService.renderDesktopEntry(JavaBin, Jar, Some(accountHome))
      assert(entry.contains("--home"), s"Exec= 行必须含 --home（§8.2）：$entry")
      assert(entry.contains(accountHome.toString), s"Exec= 行必须含账号根字面：$entry")
      assert(entry.contains("X-GNOME-Autostart-enabled=true"), "desktop entry 结构不得被破坏")

      val noneEntry = AutoStartService.renderDesktopEntry(JavaBin, Jar, None)
      assert(
        noneEntry.contains(TodayDesktopExec),
        s"None 分支的 Exec 行必须逐字节等于今日：$noneEntry"
      )
      assert(!noneEntry.contains("--home"), s"None 分支不得含 --home：$noneEntry")
    }

  test("V6: schtasks 动作含 --home <账号根>（Windows 面纯渲染断言；本机 = macOS，不可执行侧）"):
    withAccountHome { accountHome =>
      // 本机 macOS：schtasks/注册表不可达 ⇒ 只对纯渲染函数断言（派单「平台不可用侧用纯渲染函数断言」）
      val (noneCmd, noneArgs) = AutoStartService.renderWindowsTaskAction(JavaBin, Jar, None)
      assertEquals(
        noneArgs,
        s"""--add-opens java.base/java.lang=ALL-UNNAMED -jar "$Jar" start --no-browser""",
        "None 分支的 Arguments 必须逐字节等于今日参数串（旗标次序不动）"
      )
      assertEquals(noneCmd, JavaBin, "Command 必须就是 javaBin 全路径（直启 java，不经任何包装）")
      val (_, args) = AutoStartService.renderWindowsTaskAction(JavaBin, Jar, Some(accountHome))
      assert(args.contains("--home"), s"任务 Arguments 必须含 --home：$args")
      assert(args.contains(accountHome.toString), s"任务 Arguments 必须含账号根字面：$args")
      assert(args.contains("start"), "参数串主体不得被这次追加破坏")
    }

  test("自启 rc=1 事故批: 任务动作直启 java——绝不再出现 powershell 包装与 -Command 双引号裂形"):
    // 2026-12-02 实证：`-Command ""<带空格 java 路径>" …"` 被 powershell.exe 去引号后按空格
    // 裂开 ⇒ CommandNotFoundException ⇒ exit 1，java 从未执行（登录自启空转 4h20m）。
    // 断言新发射面：Command = java 全路径（含空格也逐字面在 Command 节点里），Arguments =
    // 纯参数串；XML 里不得再出现 powershell.exe / -Command / `""` 开头形态。
    val spacey = "C:\\Program Files\\Eclipse Adoptium\\jdk-21.0.12.101-hotspot\\bin\\java.exe"
    val (cmd, args) = AutoStartService.renderWindowsTaskAction(spacey, "C:\\stand-e2e\\bin\\stand-assembly-x.jar", None)
    val xml = AutoStartService.renderWindowsTaskXml(cmd, args)

    assertEquals(cmd, spacey, "Command 必须是 javaBin 全路径本身（含空格不切分）")
    assert(!cmd.contains(" ") || cmd.startsWith("\"") == false, "Command 节点是路径字面，不自带引号（引号由 XML 节点边界承担）")
    assert(xml.contains("<DisallowStartIfOnBatteries>false"), "电池闸必须显式关断（否则 /run 假成功不执行）")
    assert(xml.contains("<LogonTrigger>"), "autostart 语义 = 登录触发")
    assert(!xml.contains("powershell.exe"), "不得再经 powershell 包装（12-02 事故根因面，整层删除）")
    assert(!xml.contains("-Command"), "不得再出现 -Command（同上）")
    // 逐字面保参：含空格的 java 路径只落在 Command 节点；Arguments 里 jar 带引号且逐字面
    assert(xml.contains("stand-assembly-x.jar"), "jar 路径必须在 Arguments 里")
    assert(args.contains("\"C:\\stand-e2e\\bin\\stand-assembly-x.jar\""), "Arguments 中带空格 jar 路径必须自带引号")
    assert(!xml.contains("&lt;"), "命令串里没有需要转义的尖括号（负控：转义过度即可疑）")

  test("缺陷④: XML 参数的 XML 元字符被转义（引号/尖括号不得破标签）"):
    val (cmd, args) = AutoStartService.renderWindowsTaskAction("/usr/bin/java", "/opt/a&b/<c>.jar", None)
    val xml = AutoStartService.renderWindowsTaskXml(cmd, args)
    assert(xml.contains("&amp;"), "& 必须转义")
    assert(!xml.contains("/<c>.jar"), "裸尖括号不得出现在文本节点里")
    assert(xml.contains("&quot;"), "命令行里的引号必须转成 &quot;")

  test("缺陷⑤: 自启命令必须钉死 --home 与 --port（隔离实例绝不能被默默指回默认根）"):
    // 2026-11-21 跨机 E2E 实测：隔离实例执行 `stand autostart enable` 时，
    // accountHomeIfAny 在平铺/未登录档返回 None ⇒ 计划任务命令行**不带 --home**，
    // 登录自启于是静默去起默认数据根（author 的机器上恰好没有在跑实例，否则就是
    // 互踢）。端口同理：不带 --port 就会被评成品牌缺省 6138 = 生产口。
    // 现约束：自启一律钉 machineRoot 与解析出的端口；本 spec 断言纯渲染面确实把
    // 这两个事实写进了命令行（三个平台腿同一条纪律）。
    val home = os.Path("/tmp/e2e-isolated-home")
    val (_, winArgs) = AutoStartService.renderWindowsTaskAction("/usr/bin/java", "/opt/a.jar", Some(home), Some(6139))
    // 宿主无关断言：os.Path("/tmp/…") 在 Windows 会带盘符解析（D:\tmp\…），
    // 断言必须用 home.toString 拼接，不得写死字面量（原字面量断言在 Windows 是基点既有红）。
    assert(winArgs.contains(s"""--home "${home.toString}""""), s"Windows 自启必须带 --home：$winArgs")
    assert(winArgs.contains("--port 6139"), s"Windows 自启必须带 --port：$winArgs")

    val args = AutoStartService.programArguments("/usr/bin/java", "/opt/a.jar", Some(home), Some(6139))
    assert(args.contains(home.toString), s"macOS plist 参数必须含 home：$args")
    assert(args.sliding(2).exists(w => w == List("--port", "6139")), s"macOS plist 参数必须含 --port 6139：$args")

    val desktop = AutoStartService.renderDesktopEntry("/usr/bin/java", "/opt/a.jar", Some(home), Some(6139))
    assert(desktop.contains(s"--home '${home.toString}'"), s"Linux Exec 行必须带 --home：$desktop")
    assert(desktop.contains("--port 6139"), s"Linux Exec 行必须带 --port：$desktop")

    // 负控：默认根（与今日字节相同）仍不带 --port 覆盖时不得凭空多出该旗标
    assert(!AutoStartService.renderDesktopEntry("/usr/bin/java", "/opt/a.jar", None).contains("--port"))
    val (_, noneWinArgs) = AutoStartService.renderWindowsTaskAction("/usr/bin/java", "/opt/a.jar", None)
    assert(!noneWinArgs.contains("--port"))

end AutoStartHomeSpec
