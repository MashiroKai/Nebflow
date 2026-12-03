package nebflow.core.tools

import nebflow.shared.ToolCall

/**
 * Untrusted agent-write boundary for the human-owned project instruction file.
 *
 * 判据 = **操作风险**（[[CommandRisk]]）∧ **实际写目标**。目标维度只回答「这条调用
 * **指向**受保护文件吗」，永远单独不触发。
 *
 * 2026-11-18 收窄（作者裁定「只有出现修改原语才拦」）：旧规则是
 * `命令文本含文件名 && 不匹配只读白名单` —— 白名单只认 `cat/grep/…` 那几种单命令，
 * `git log -- <file>`、`cat <file> | grep x`、`ls; git status -- <file>` 全被误伤，
 * 而真正要拦的只在「出现修改原语」时。`scripts/check-permission-gate.mjs` 静态钉住
 * 两条不变式：判据不得基于文件名字面量、只读白名单不得复活。
 *
 * 2026-12-01 再收窄（作者裁定「我们应该只是改动的时候才弹确认」，#3620 两起现场）：
 * 11-18 版的「风险 ∧ **全文**提及」仍把**命令正文里的文件名当目标**——heredoc 正文、
 * 引号文字、日志文字、提交信息里出现 `AGENTS.md` 一律误拦（现场：向 HANDOFF.md 追加
 * 巡检记录，正文引用了 `D:\dostel\AGENTS.md`，卡弹、等满 10min 超时）。现在的目标
 * 维度 = **提取实际写目标再比对**，不做全文子串匹配：
 *   - heredoc 正文整段剥离（正文 = 数据，永远不是目标）；
 *   - 重定向目标（`> / >> / 2> / &>` 后随的那个词，含引号路径）；
 *   - 写 / 删 / 就地改子命令的文件参数（tee/cp/mv/rm/sed -i/git add…/编辑器等）。
 * 只读引用（cat / ssh cat / curl --data @）与「写到别的文件、正文提及」全部放行；
 * 真实改写照拦。已知启发式边界（本模块不是 shell 解析器，承 11-18 注）：变量拼接、
 * 嵌套 `sh -c`、脚本内 `open('AGENTS.md','w')`、引号内转义引号等不透明形态不在本闸
 * 判定能力内——假阴（漏拦）与假阳（误拦）都可能，见 openspec/changes/
 * permission-timeout-narrow-gate/proposal.md。
 */
object AgentInstructionWriteGate:
  private val AgentWriteTools = Set("Write", "Edit", "MultiEdit", "Bash")

  /**
   * Detect writes to the workspace-root instruction file. The tool arguments are used
   * only to identify the target; `isAgent` must be supplied by the trusted
   * engine call context, not read from user/model input.
   */
  def requiresConfirmation(call: ToolCall, isAgent: Boolean): Boolean =
    val role =
      if isAgent then AuthoritativeWritePolicy.SessionRole.NonRootAgent
      else AuthoritativeWritePolicy.SessionRole.HumanConsole
    evaluate(call, role, AuthoritativeFilesConfig.default) match
      case AuthoritativeWritePolicy.WritePolicyDecision.RequireCard(_) => true
      case _ => false

  /**
   * 评估一次工具调用对受保护人类权威文件清单的影响（authoritative-diff 批的
   * 单一决策入口）：目标维度（结构化路径参数或命令的**实际写目标**）命中清单后，
   * 按 [[AuthoritativeWritePolicy.decide]] 结合会话角色给出
   * Allow / AllowWithAudit / RequireCard。
   */
  def evaluate(
    call: ToolCall,
    role: AuthoritativeWritePolicy.SessionRole,
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default,
    cwdOpt: Option[String] = None
  ): AuthoritativeWritePolicy.WritePolicyDecision =
    if !AgentWriteTools.contains(call.name) then AuthoritativeWritePolicy.WritePolicyDecision.Allow
    else
      val matchedOpt = matchedTarget(call, config, cwdOpt)
      AuthoritativeWritePolicy.decide(role, matchedOpt)

  /** 兼容旧签名：判断路径是否为 AGENTS.md（清单泛化后 = AGENTS.md 类命中）。 */
  def isAgentsFile(raw: String): Boolean =
    if raw == null || raw.trim.isEmpty then false
    else
      val normalized = raw.replace('\\', '/').split('/').filter(_.nonEmpty).mkString("/")
      normalized.equalsIgnoreCase("AGENTS.md") || normalized.toLowerCase.endsWith("/agents.md")

  /** 结构化参数腿的目标命中（清单匹配单点在 [[AuthoritativeFiles.matchProtected]]）。 */
  def matchedTarget(
    call: ToolCall,
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default,
    cwdOpt: Option[String] = None
  ): Option[AuthoritativeFiles.ProtectedMatch] =
    val pathKeys = List("file_path", "path", "target", "notebook_path")
    val directMatch = pathKeys
      .flatMap(k => call.input(k).flatMap(_.asString))
      .flatMap(p => AuthoritativeFiles.matchProtected(resolveWithCwd(p, cwdOpt), config))
      .headOption
    directMatch.orElse {
      call.input("command").flatMap(_.asString).flatMap(cmd => commandTargetsInstructionFile(cmd, config, cwdOpt))
    }

  private def resolveWithCwd(rawPath: String, cwdOpt: Option[String]): String =
    val t = Option(rawPath).map(_.trim).getOrElse("")
    if t.isEmpty then t
    else
      val slash = t.replace('\\', '/')
      val isAbs = slash.startsWith("/") || slash.startsWith("~") || (slash.length >= 2 && slash.charAt(1) == ':')
      if isAbs then t
      else
        cwdOpt match
          case Some(cwd) if cwd.trim.nonEmpty =>
            try java.nio.file.Paths.get(cwd).resolve(t).toString
            catch case _: Throwable => t
          case _ => t

  /**
   * 不透明命令维度：风险类（[[CommandRisk]]）∧ **实际写目标命中清单**。
   * 提取（[[commandWriteTargetsWithCwd]]）是纯语法面、零结论；审批结论只在这一处由
   * 「风险 ∧ 目标」合取给出（check-permission-gate.mjs 钉住本块必须消费
   * CommandRisk 判据）。`of=TARGET` 这类键值形取值半边一并比对（`dd of=`）。
   */
  private def commandTargetsInstructionFile(
    command: String,
    config: AuthoritativeFilesConfig,
    cwdOpt: Option[String] = None
  ): Option[AuthoritativeFiles.ProtectedMatch] =
    val namesMemoryIndex = Option(command).exists(_.toLowerCase(java.util.Locale.ROOT).contains("memory.md"))
    if namesMemoryIndex then
      Some(
        AuthoritativeFiles.ProtectedMatch(
          "Memory.md",
          AuthoritativeFiles.ProtectedKind.MemoryIndex,
          "Memory.md"
        )
      )
    else if CommandRisk.isRisky(command) then
      val candidates = commandWriteTargetsWithCwd(command, cwdOpt)
      candidates.iterator
        .flatMap { case (rawToken, stmtCwdOpt) =>
          val tok = valueHalf(rawToken).getOrElse(rawToken)
          matchCandidateToken(tok, stmtCwdOpt, config)
        }
        .nextOption()
    else None

  private def matchCandidateToken(
    token: String,
    stmtCwdOpt: Option[String],
    config: AuthoritativeFilesConfig
  ): Option[AuthoritativeFiles.ProtectedMatch] =
    val t = Option(token).getOrElse("").trim
    if t.isEmpty || t.contains("$") || t.contains("`") then None
    else
      val resolved = resolveWithCwd(t, stmtCwdOpt)
      AuthoritativeFiles.matchProtected(resolved, config)

  // ---------------------------------------------------------------
  // 实际写目标提取（纯语法启发式；是否「受保护目标」的结论只在上方合取里）
  // ---------------------------------------------------------------

  /** 写 / 删 / 就地改子命令（小写比对）。`sed` 的就地形态单独识别（带 -i 才算写）。 */
  private val WriteVerbTokens: Set[String] =
    Set(
      "tee",
      "truncate",
      "dd",
      "mv",
      "cp",
      "install",
      "patch",
      "chmod",
      "chown",
      "ln",
      "mkdir",
      "touch",
      "rmdir",
      "rm",
      "unlink",
      "shred",
      "vi",
      "vim",
      "nvim",
      "nano",
      "emacs",
      "ed",
      "ex"
    )

  /** git 的改写型子命令（参数可为 pathspec / 路径；`git log/diff/status` 不在集内）。 */
  private val GitWriteSubcommands: Set[String] =
    Set(
      "add",
      "rm",
      "mv",
      "commit",
      "checkout",
      "restore",
      "clean",
      "apply",
      "stash",
      "rebase",
      "merge",
      "reset",
      "switch",
      "revert",
      "push"
    )

  /** 仅目标（最后一非 flag 参数，或 -t 目录）被修改的写命令；源文件只读不改。 */
  private val DestOnlyWriteVerbs: Set[String] = Set("cp", "install", "ln")

  /** `sed` 就地改 flag：`-i` / `-i.bak` / `-ni` / `--in-place[=…]`；`-n` 不命中。 */
  private def isSedInPlaceFlag(token: String): Boolean =
    token.startsWith("--in-place") || token.matches("-[^-\\s]*i[^-\\s]*")

  /**
   * 重定向算子 + 目标词。`2>&1`（目标以 & 起）由捕获后过滤排除；`->`、`=>`、
   * `a&>b` 紧贴词的形态由 lookbehind 排除。
   */
  private val RedirTarget = """(?<![-=<>&|.])&?>{1,2}[ \t]*([^\s;|&]+)""".r

  /** 脚本语言内联写调用（字面量路径参数才捕获；变量拼接解析不出 ⇒ 不捕获，交事后兜底）。 */
  private val ScriptWriteTarget =
    """(?s)\b(?:open\s*\(\s*(['"])([^'"\n]+)\1\s*,\s*(?:mode\s*=\s*)?(['"])(?:[wax]|r\+)[^'"]*\3|writeFile(?:Sync)?\s*\(\s*(['"])([^'"\n]+)\4|Files\.write(?:String)?\s*\(\s*Paths\.get\s*\(\s*(['"])([^'"\n]+)\6|os\.write\s*\(\s*(['"])([^'"\n]+)\8)""".r

  /** 词元切分（空白与括号）。 */
  private val TokenSplit = "[\\s()]+"

  /**
   * 提取命令里全部**候选写目标**词元（含 `of=TARGET` 的值半边与所属语句的 `cwd`）。
   * ① 剥 heredoc 正文（正文 = 数据；支持 `<< 'EOF'` 空格及 CRLF）；
   * ② 剥引号外 `#` 注释；
   * ③ 按引号外语句边界切分并跟踪 `cd <dir>` 更新当前 `cwd`；
   * ④ 重定向目标 + 写动词目标（`cp`/`install`/`ln` 只取目标、`sed -i` 跳过脚本参数）+ 脚本字面量写目标。
   */
  private def commandWriteTargetsWithCwd(
    text: String,
    initialCwdOpt: Option[String]
  ): List[(String, Option[String])] =
    if text == null || text.trim.isEmpty then Nil
    else
      val noHeredoc = stripHeredocBodies(text.replace('\\', '/'))
      val noComments = stripShellComments(noHeredoc)
      val stmts = splitStatementsRespectingQuotes(noComments)
      var currentCwd = initialCwdOpt.map(_.trim).filter(_.nonEmpty)
      val out = List.newBuilder[(String, Option[String])]
      stmts.foreach { stmt =>
        val (unquotedStmt, quotedSpans) = cutQuotedSpans(stmt)
        val rawTokens = unquotedStmt.split(TokenSplit).filter(_.nonEmpty).toList
        val lowerTokens = rawTokens.map(_.toLowerCase)

        // 跟踪 `cd <dir>` 对后续语句 cwd 的影响
        extractCdTarget(stmt) match
          case Some(cdTarget) =>
            if cdTarget.contains("$") || cdTarget.contains("`") then currentCwd = None
            else
              val next = resolveWithCwd(cdTarget, currentCwd)
              currentCwd = Some(AuthoritativeFiles.normalizeRealPath(next))
          case None => ()

        val redir = RedirTarget
          .findAllMatchIn(stmt)
          .toList
          .filterNot(m => inSpans(quotedSpans, m.start))
          .map(m => unquote(m.group(1)))
          .filter(t => t.nonEmpty && !t.startsWith("&"))
        val scriptTargets = ScriptWriteTarget
          .findAllMatchIn(stmt)
          .toList
          .flatMap { m =>
            List(2, 5, 7, 9).flatMap(idx => Option(m.group(idx))).map(_.trim).filter(_.nonEmpty)
          }
        val verbs = captureVerbTargets(rawTokens, lowerTokens)
        (redir ::: scriptTargets ::: verbs).foreach(t => out += ((t, currentCwd)))
      }
      out.result()

  private def extractCdTarget(stmt: String): Option[String] =
    val trimmed = stmt.trim
    if trimmed == "cd" || trimmed.startsWith("cd ") || trimmed.startsWith("cd\t") then
      val rest = trimmed.drop(2).trim
      if rest.isEmpty then None
      else
        val arg =
          if rest.head == '\'' || rest.head == '"' then
            val q = rest.head
            val end = rest.indexOf(q, 1)
            if end > 1 then rest.substring(1, end) else ""
          else rest.takeWhile(c => !c.isWhitespace)
        if arg.nonEmpty && !arg.startsWith("-") then Some(arg) else None
    else None

  /** 剥离引号外的 `# ...` 行内注释。 */
  private def stripShellComments(text: String): String =
    val sb = new StringBuilder(text.length)
    var i = 0
    val n = text.length
    var quote = '\u0000'
    while i < n do
      val c = text.charAt(i)
      if quote != '\u0000' then
        sb.append(c)
        if c == '\\' && quote == '"' && i + 1 < n then
          sb.append(text.charAt(i + 1))
          i += 1
        else if c == quote then quote = '\u0000'
      else if c == '\'' || c == '"' then
        quote = c
        sb.append(c)
      else if c == '#' && (i == 0 || text.charAt(i - 1).isWhitespace || ";|&(".indexOf(text.charAt(i - 1)) >= 0) then
        while i < n && text.charAt(i) != '\n' do i += 1
        if i < n then sb.append('\n')
      else sb.append(c)
      i += 1
    sb.result()

  /** 按引号外的 `;`, `&&`, `||`, `|`, `&`, `\n` 切分语句。 */
  private def splitStatementsRespectingQuotes(text: String): List[String] =
    val out = List.newBuilder[String]
    val cur = new StringBuilder
    var i = 0
    val n = text.length
    var quote = '\u0000'
    while i < n do
      val c = text.charAt(i)
      if quote != '\u0000' then
        cur.append(c)
        if c == '\\' && quote == '"' && i + 1 < n then
          cur.append(text.charAt(i + 1))
          i += 1
        else if c == quote then quote = '\u0000'
      else if c == '\'' || c == '"' then
        quote = c
        cur.append(c)
      else if c == ';' || c == '|' || c == '&' || c == '\n' || c == '\r' then
        val s = cur.result().trim
        if s.nonEmpty then out += s
        cur.clear()
      else cur.append(c)
      i += 1
    val tail = cur.result().trim
    if tail.nonEmpty then out += tail
    out.result()

  /** 语句级候选：写动词后的非 flag 词元。`--` 之后的词元全部视为路径（git commit --）。 */
  private def captureVerbTargets(rawTokens: List[String], lowerTokens: List[String]): List[String] =
    val out = List.newBuilder[String]
    if lowerTokens.contains("-delete") then rawTokens.foreach(t => if !t.startsWith("-") then out += t)
    var capturing = false
    var mode = "" // "", "sed", "destOnly", "git"
    var afterDashDash = false
    var sedExpectScriptArg = false
    var sedHasExplicitScript = false
    val sedArgs = List.newBuilder[String]
    val destOnlyArgs = List.newBuilder[String]
    var destOnlyExplicitTarget: Option[String] = None
    var destOnlyExpectTargetDir = false

    lowerTokens.zip(rawTokens).zipWithIndex.foreach { case ((lt, rt), idx) =>
      if !capturing then
        if lt == "sed" && lowerTokens.drop(idx + 1).exists(isSedInPlaceFlag) then
          capturing = true
          mode = "sed"
        else if lt == "git" && lowerTokens.lift(idx + 1).exists(GitWriteSubcommands.contains) then
          capturing = true
          mode = "git"
        else if DestOnlyWriteVerbs.contains(lt) then
          capturing = true
          mode = "destOnly"
        else if WriteVerbTokens.contains(lt) then
          capturing = true
          mode = "all"
      else if mode == "destOnly" then
        if destOnlyExpectTargetDir then
          destOnlyExplicitTarget = Some(rt)
          destOnlyExpectTargetDir = false
        else if lt == "-t" || lt == "--target-directory" then destOnlyExpectTargetDir = true
        else if lt.startsWith("--target-directory=") then
          destOnlyExplicitTarget = Some(rt.substring("--target-directory=".length))
        else if lt == "--" then afterDashDash = true
        else if !afterDashDash && lt.startsWith("-") then ()
        else destOnlyArgs += rt
      else if mode == "sed" then
        if sedExpectScriptArg then sedExpectScriptArg = false
        else if lt == "-e" || lt == "-f" || lt == "--expression" || lt == "--file" then
          sedExpectScriptArg = true
          sedHasExplicitScript = true
        else if lt.startsWith("--expression=") || lt.startsWith("--file=") || lt.startsWith("-e") || lt.startsWith("-f")
        then sedHasExplicitScript = true
        else if lt == "--" then afterDashDash = true
        else if !afterDashDash && lt.startsWith("-") then ()
        else sedArgs += rt
      else if lt == "--" then afterDashDash = true
      else if !afterDashDash && lt.startsWith("-") then ()
      else if lt.startsWith("<") then ()
      else out += rt
    }
    if mode == "sed" then
      val args = sedArgs.result()
      if sedHasExplicitScript || args.size <= 1 then args.foreach(out += _)
      else args.drop(1).foreach(out += _)
    else if mode == "destOnly" then
      destOnlyExplicitTarget.foreach(out += _)
      if destOnlyExplicitTarget.isEmpty then
        val args = destOnlyArgs.result()
        if args.size >= 2 then out += args.last
        else args.foreach(out += _)
    out.result()

  /**
   * Heredoc 正文剥离：`<<[-]?[ \t]*['"]?WORD['"]?` 之后同行保留（同行重定向目标是真实目标），
   * 正文从下一行起到终结行（`WORD` 独占一行，支持 CRLF）整段删除；无终结行 ⇒ 删到串尾。
   */
  private def stripHeredocBodies(text: String): String =
    val sb = new StringBuilder(text.length)
    var i = 0
    val n = text.length
    while i < n do
      val lt2 = text.indexOf("<<", i)
      if lt2 < 0 then
        sb.append(text.substring(i))
        i = n
      else
        sb.append(text.substring(i, lt2))
        var j = lt2 + 2
        if j < n && text.charAt(j) == '-' then j += 1
        while j < n && (text.charAt(j) == ' ' || text.charAt(j) == '\t') do j += 1
        val q = if j < n then text.charAt(j) else '\u0000'
        val quoted = q == '\'' || q == '"'
        if quoted then j += 1
        val w0 = j
        while j < n && (text.charAt(j).isLetterOrDigit || text.charAt(j) == '_') do j += 1
        val word = text.substring(w0, j)
        if quoted && j < n && text.charAt(j) == q then j += 1
        if word.isEmpty then
          sb.append("<<") // 非算子形态（无界定词）——原样保留，继续扫描
          i = lt2 + 2
        else
          val lineEnd = text.indexOf('\n', j) match
            case k if k >= 0 => k
            case _ => n
          sb.append(text.substring(lt2, math.min(lineEnd, n)))
          val bodyFrom = if lineEnd < n then lineEnd + 1 else n
          val term = ("""(?m)^[ \t]*""" + java.util.regex.Pattern.quote(word) + """[ \t]*\r?$""").r
          term.findFirstMatchIn(text.substring(bodyFrom)) match
            case Some(m) => i = bodyFrom + m.end
            case None => i = n
    sb.result()

  /**
   * 引号段剔除：返回（引号内字符挖空后的文本，引号段坐标表）。
   * 挖空面供写动词分词（引号串 = 参数值 / 提交信息，不是目标词元）；
   * 坐标表供重定向算子的「是否落在引号内」过滤。双引号内识别 `\"` / `\\` 转义。
   */
  private def cutQuotedSpans(text: String): (String, List[(Int, Int)]) =
    val sb = new StringBuilder(text.length)
    val spans = List.newBuilder[(Int, Int)]
    var i = 0
    var quote = '\u0000'
    var spanStart = -1
    while i < text.length do
      val c = text.charAt(i)
      if quote != '\u0000' then
        if c == '\\' && quote == '"' && i + 1 < text.length then i += 1
        else if c == quote then
          spans += ((spanStart, i + 1))
          sb.append(' ')
          quote = '\u0000'
      else if c == '\'' || c == '"' then
        quote = c
        spanStart = i
        sb.append(' ')
      else sb.append(c)
      i += 1
    (sb.result(), spans.result())

  private def inSpans(spans: List[(Int, Int)], idx: Int): Boolean =
    spans.exists { case (s, e) => idx >= s && idx < e }

  /** 剥对称的成对引号（`'…'` / `"…"`）；用于重定向目标词。 */
  private def unquote(token: String): String =
    var t = if token == null then "" else token.trim
    while t.length >= 2 && (t.head == '\'' || t.head == '"') && t.last == t.head do t = t.substring(1, t.length - 1)
    t

  /** `KEY=VALUE` 的值半边（`dd of=AGENTS.md` 一类）。 */
  private def valueHalf(token: String): Option[String] =
    val i = token.indexOf('=')
    if i >= 0 && i + 1 < token.length then Some(token.substring(i + 1)) else None

end AgentInstructionWriteGate
