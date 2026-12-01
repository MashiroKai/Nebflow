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
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default
  ): AuthoritativeWritePolicy.WritePolicyDecision =
    if !AgentWriteTools.contains(call.name) then AuthoritativeWritePolicy.WritePolicyDecision.Allow
    else
      val matchedOpt = matchedTarget(call, config)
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
    config: AuthoritativeFilesConfig = AuthoritativeFilesConfig.default
  ): Option[AuthoritativeFiles.ProtectedMatch] =
    val pathKeys = List("file_path", "path", "target", "notebook_path")
    val directMatch = pathKeys
      .flatMap(k => call.input(k).flatMap(_.asString))
      .flatMap(p => AuthoritativeFiles.matchProtected(p, config))
      .headOption
    directMatch.orElse {
      call.input("command").flatMap(_.asString).flatMap(cmd => commandTargetsInstructionFile(cmd, config))
    }

  /**
   * 不透明命令维度：风险类（[[CommandRisk]]）∧ **实际写目标命中清单**。
   * 提取（[[commandWriteTargets]]）是纯语法面、零结论；审批结论只在这一处由
   * 「风险 ∧ 目标」合取给出（check-permission-gate.mjs 钉住本块必须消费
   * CommandRisk 判据）。`of=TARGET` 这类键值形取值半边一并比对（`dd of=`）。
   */
  private def commandTargetsInstructionFile(
    command: String,
    config: AuthoritativeFilesConfig
  ): Option[AuthoritativeFiles.ProtectedMatch] =
    if CommandRisk.isRisky(command) then
      AuthoritativeFiles.commandMentionsProtected(command, config).flatMap { mention =>
        // 提及面先给出「可能是哪个受保护文件」，再用实际写目标确认：
        // 提取器拿到的是候选词元，只要任一候选（或其值半边）归一化后落在
        // 该受保护文件名上即为真目标。纯正文提及（写别的文件 / 引号文字 /
        // heredoc 正文）不会出现在 commandWriteTargets 的候选里 ⇒ 不拦。
        val candidates = commandWriteTargets(command)
        val hit = candidates.exists { t =>
          matchesProtectedToken(t, mention, config) || valueHalf(t).exists(matchesProtectedToken(_, mention, config))
        }
        if hit then Some(mention) else None
      }
    else None

  /** 候选词元是否就是该受保护文件（按文件名末端比对，跨平台分隔符归一）。 */
  private def matchesProtectedToken(
    token: String,
    mention: AuthoritativeFiles.ProtectedMatch,
    config: AuthoritativeFilesConfig
  ): Boolean =
    val normalized = Option(token).getOrElse("").replace('\\', '/').trim.stripSuffix("/")
    val last = normalized.split('/').filter(_.nonEmpty).lastOption.getOrElse(normalized)
    last.equalsIgnoreCase(mention.label) ||
    AuthoritativeFiles.matchProtected(normalized, config).exists(m => m.label == mention.label)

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

  /** `sed` 就地改 flag：`-i` / `-i.bak` / `-ni` / `--in-place[=…]`；`-n` 不命中。 */
  private def isSedInPlaceFlag(token: String): Boolean =
    token.startsWith("--in-place") || token.matches("-[^-\\s]*i[^-\\s]*")

  /**
   * 重定向算子 + 目标词。`2>&1`（目标以 & 起）由捕获后过滤排除；`->`、`=>`、
   * `a&>b` 紧贴词的形态由 lookbehind 排除。
   */
  private val RedirTarget = """(?<![-=<>&|.])&?>{1,2}[ \t]*([^\s;|&]+)""".r

  /** 语句切分（; | & 边界）与词元切分（空白与括号）。 */
  private val StatementSplit = "[;|&]+"
  private val TokenSplit = "[\\s()]+"

  /**
   * 提取命令里全部**候选写目标**词元（含 `of=TARGET` 的值半边）。
   * ① 剥 heredoc 正文（正文 = 数据）；
   * ② 重定向目标（算子落在引号内的命中丢弃；目标词剥引号）；
   * ③ 语句内写/删/就地改子命令的非 flag 词元（引号串 = 参数值/提交信息，剔除后分词；
   *    `find … -delete` 语句整句非 flag 词元入候选）。
   * 返回**候选**，不产生任何结论。
   */
  private def commandWriteTargets(text: String): List[String] =
    if text == null || text.trim.isEmpty then Nil
    else
      val noHeredoc = stripHeredocBodies(text.replace('\\', '/'))
      val (unquoted, quotedSpans) = cutQuotedSpans(noHeredoc)
      val redir = RedirTarget
        .findAllMatchIn(noHeredoc)
        .toList
        .filterNot(m => inSpans(quotedSpans, m.start))
        .map(m => unquote(m.group(1)))
        .filter(t => t.nonEmpty && !t.startsWith("&"))
      val verbs = unquoted.split(StatementSplit).toList.flatMap { stmt =>
        val tokens = stmt.split(TokenSplit).map(_.toLowerCase).filter(_.nonEmpty).toList
        captureVerbTargets(tokens)
      }
      redir ::: verbs

  /** 语句级候选：写动词后的非 flag 词元。`--` 之后的词元全部视为路径（git commit --）。 */
  private def captureVerbTargets(tokens: List[String]): List[String] =
    val out = List.newBuilder[String]
    if tokens.contains("-delete") then tokens.foreach(t => if !t.startsWith("-") then out += t)
    var capturing = false
    var afterDashDash = false
    tokens.zipWithIndex.foreach { case (t, idx) =>
      if !capturing then
        capturing = t == "sed" && tokens.drop(idx + 1).exists(isSedInPlaceFlag) ||
          t == "git" && tokens.lift(idx + 1).exists(GitWriteSubcommands.contains) ||
          WriteVerbTokens.contains(t)
      else if t == "--" then afterDashDash = true
      else if !afterDashDash && t.startsWith("-") then () // flag / flag 值噪音
      else if t.startsWith("<") then () // heredoc 算子残片
      else out += t
    }
    out.result()

  /**
   * Heredoc 正文剥离：`<<[-]?['"]WORD['"]` 之后同行保留（同行重定向目标是真实目标），
   * 正文从下一行起到终结行（`WORD` 独占一行）整段删除；无终结行 ⇒ 删到串尾
   * （该形态下 shell 本就等不到输入，其后不存在可执行目标）。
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
          val term = ("""(?m)^[ \t]*""" + java.util.regex.Pattern.quote(word) + """[ \t]*$""").r
          term.findFirstMatchIn(text.substring(bodyFrom)) match
            case Some(m) => i = bodyFrom + m.end
            case None => i = n
    sb.result()

  /**
   * 引号段剔除：返回（引号内字符挖空后的文本，引号段坐标表）。
   * 挖空面供写动词分词（引号串 = 参数值 / 提交信息，不是目标词元）；
   * 坐标表供重定向算子的「是否落在引号内」过滤。转义引号（`\"`）不识别——启发式。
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
        if c == quote then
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
