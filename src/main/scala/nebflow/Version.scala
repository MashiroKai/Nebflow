package nebflow

import nebflow.shared.Branding

object Version:

  val string: String =
    // Try classpath first (VERSION is bundled in JAR), then filesystem fallback
    try
      Option(getClass.getClassLoader.getResourceAsStream("VERSION")) match
        case Some(is) =>
          try
            val content = scala.io.Source.fromInputStream(is, "UTF-8").mkString.trim
            if content.nonEmpty then content else sys.props.getOrElse("nebflow.version", "dev")
          finally is.close()
        case None =>
          val v = java.nio.file.Files.readString(java.nio.file.Paths.get("VERSION")).trim
          if v.nonEmpty then v else "dev"
    catch
      case _: Exception =>
        sys.props.getOrElse("nebflow.version", "dev")

  /**
   * 构建身份（统一更新系统 M3，DESIGN §5 `build` 字段）：构建期的 git short sha，
   * 由 build.sbt 的 BUILD_SHA 资源生成器打进 JAR。读取链与 [[string]] 同构：
   * classpath BUILD_SHA → 系统属性 `nebflow.buildSha` → `"dev"`（tarball/无 git
   * 构建回退）。**展示与鉴别用，不参与 hasUpdate 判定**（开放问题 #2 采默认：
   * VERSION 逐发布 bump + build 仅展示）。
   */
  lazy val build: String =
    val fromProps = sys.props.getOrElse("nebflow.buildSha", "dev")
    try
      Option(getClass.getClassLoader.getResourceAsStream("BUILD_SHA")) match
        case Some(is) =>
          try
            val content = scala.io.Source.fromInputStream(is, "UTF-8").mkString.trim
            if content.nonEmpty then content else fromProps
          finally is.close()
        case None => fromProps
    catch case _: Exception => fromProps

  /**
   * 更新通道自报（统一更新系统 M3，心跳 `channel` 字段；link-server M2 收侧已就位，
   * 字段值域 = `stable` / `beta`）。判定链：
   *   1. 安装器落盘记录 `<home>/<homeDirName>/install-manifest.json` 的 `channel`
   *      字段（`release/install.sh` write_manifest 唯一写入点——装机时的权威通道）；
   *   2. 记录不可读 ⇒ 版本串启发（含 `-beta` ⇒ beta——beta 线版本号恒带该尾）；
   *   3. 兜底 `stable`。
   * 惰性求值一次（心跳每拍读盘不可取；文件在进程寿命内不变——换通道 = 重装 = 新进程）。
   */
  lazy val channel: String =
    channelFrom(readInstalledChannel(), string)

  /** 派生链本体（纯函数，可测；`channel` 是它对真实环境的单点应用）。 */
  private[nebflow] def channelFrom(installedChannel: Option[String], versionString: String): String =
    installedChannel
      .map(_.trim)
      .filter(c => c == "stable" || c == "beta")
      .getOrElse(if versionString.contains("-beta") then "beta" else "stable")

  /**
   * 版本序比较（纯函数；客户端版本握手的相容判定单点，见
   * `gateway/ClientVersionHandshake.scala`）。
   *
   * 返回 `Some(负/零/正)` = a 低于/等于/高于 b；**任一侧不可解析 ⇒ None**。
   * None 是刻意的：判定链「不猜」——比不了就不提示，绝不假阳（与 `channelFrom`
   * 的兜底相反：那边猜错只是标签错，这边猜错会给用户弹一条假升级提示）。
   *
   * 形态 `<数字段>(.<数字段>)*[-<预发布>]`（本仓 VERSION 恒此形态；`dev` 之类
   * 构建回退串不可解析 ⇒ None）。数字段按数值逐段比较（缺段 = 0，`1.2` 与
   * `1.2.0` 相等）；主版本相等时**无预发布 > 有预发布**，双方都有预发布则逐段
   * 比较（纯数字段按数值、且恒低于非数字段 = SemVer §11 同一序）。
   */
  def compareVersions(a: String, b: String): Option[Int] =
    for
      x <- parseVersion(a)
      y <- parseVersion(b)
    // 归一成 -1/0/1：契约是「序」，不是 String.compareTo 的原始差值
    // （判据面只读符号，但公开面给出精确值，免得调用方假设幅度）。
    yield compareParsed(x, y).compare(0)

  /** 可比较形态（解析中间量；只在本文件内构造，不外泄）。 */
  private case class ParsedVersion(core: List[Long], pre: List[String])

  private val VersionPattern = """^\s*v?(\d+(?:\.\d+)*)(?:-([0-9A-Za-z.\-]+))?\s*$""".r

  private def parseVersion(raw: String): Option[ParsedVersion] =
    raw match
      case VersionPattern(core, pre) =>
        val nums = core.split('.').toList.map(s => s.toLongOption.filter(n => n >= 0 && n < 100000000L))
        Option(nums).filter(_.forall(_.isDefined)).map { ok =>
          ParsedVersion(ok.flatten, Option(pre).map(_.split('.').toList).getOrElse(Nil))
        }
      case _ => None

  private def compareParsed(a: ParsedVersion, b: ParsedVersion): Int =
    val width = math.max(a.core.length, b.core.length)
    val coreCmp = (0 until width)
      .map(i => a.core.lift(i).getOrElse(0L).compare(b.core.lift(i).getOrElse(0L)))
      .find(_ != 0)
      .getOrElse(0)
    if coreCmp != 0 then coreCmp
    else
      (a.pre, b.pre) match
        case (Nil, Nil) => 0
        case (Nil, _) => 1 // 无预发布 = 正式版 > 同号预发布
        case (_, Nil) => -1
        case (xs, ys) =>
          val preWidth = math.max(xs.length, ys.length)
          (0 until preWidth)
            .map { i =>
              (xs.lift(i), ys.lift(i)) match
                case (None, None) => 0
                case (None, Some(_)) => -1 // 段少 = 更小（SemVer 同序）
                case (Some(_), None) => 1
                case (Some(x), Some(y)) => compareIdentifier(x, y)
            }
            .find(_ != 0)
            .getOrElse(0)

  /** 预发布标识符逐段序：数字段 < 非数字段；同类按数值/字典序。 */
  private def compareIdentifier(x: String, y: String): Int =
    (x.toLongOption, y.toLongOption) match
      case (Some(nx), Some(ny)) => nx.compare(ny)
      case (Some(_), None) => -1
      case (None, Some(_)) => 1
      case (None, None) => x.compareTo(y)

  /** 安装器落盘记录里的通道值（不可读 ⇒ None——启发式兜底在 [[channelFrom]]）。 */
  private def readInstalledChannel(): Option[String] =
    try
      val path = java.nio.file.Paths.get(
        sys.props.getOrElse("user.home", ""),
        Branding.homeDirName,
        "install-manifest.json"
      )
      if java.nio.file.Files.exists(path) then
        // 固定格式小 JSON（install.sh write_manifest 生成）——正则单字段提取，
        // 不为此引入 JSON 解析依赖。
        val text = new String(java.nio.file.Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8)
        "\"channel\"\\s*:\\s*\"([^\"]+)\"".r.findFirstMatchIn(text).map(_.group(1).trim).filter(_.nonEmpty)
      else None
    catch case _: Exception => None
end Version
