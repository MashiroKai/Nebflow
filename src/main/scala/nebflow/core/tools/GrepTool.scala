package nebflow.core.tools

import cats.effect.IO
import io.circe.JsonObject
import io.circe.syntax.*
import nebflow.core.sandbox.FileSandbox

object GrepTool extends Tool:
  val DEFAULT_HEAD_LIMIT = 250

  val name = "Grep"

  /** Grep results are typically large — lower threshold to persist early. */
  override val maxResultSizeChars: Int = 20_000

  val description = """A powerful search tool built on ripgrep.

Usage:
- ALWAYS use Grep for search tasks. Do not use Bash with grep/rg.
- Supports full regex syntax (e.g. "log.*Error", "function\\s+\\w+")
- Filter files with glob parameter (e.g. "*.js", "*.{ts,tsx}") or type parameter (e.g. "js", "py", "rust")
- Output modes: "content" shows matching lines (supports -A/-B/-C context), "files_with_matches" shows only file paths, "count" shows match counts
- Set "ranked": true (files_with_matches mode) to order files by match count, best-first — surfaced the way a corpus search engine (BM25-style) ranks hits instead of raw walk order
- Use -i for case insensitive search"""

  private val VCS_DIRS = List(".git", ".svn", ".hg", ".bzr", ".jj")

  val inputSchema = JsonObject.fromIterable(
    List(
      "type" -> "object".asJson,
      "properties" -> io.circe.Json.obj(
        "pattern" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "The regular expression pattern to search for in file contents".asJson
        ),
        "path" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "File or directory to search in. Defaults to current working directory.".asJson
        ),
        "glob" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "Glob pattern to filter files (e.g. \"*.js\", \"*.{ts,tsx}\")".asJson
        ),
        "type" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "description" -> "File type to search (rg --type). Common types: js, py, rust, go, java, etc.".asJson
        ),
        "output_mode" -> io.circe.Json.obj(
          "type" -> "string".asJson,
          "enum" -> io.circe.Json.arr("content".asJson, "files_with_matches".asJson, "count".asJson),
          "description" -> "Output mode. Defaults to \"files_with_matches\". \"content\" supports -A/-B/-C context lines.".asJson
        ),
        "ranked" -> io.circe.Json.obj(
          "type" -> "boolean".asJson,
          "description" -> "files_with_matches only: order matched files by match count (descending), most-relevant first. Default: false (rg walk order).".asJson
        ),
        "-i" -> io.circe.Json.obj("type" -> "boolean".asJson, "description" -> "Case insensitive search".asJson),
        "-A" -> io.circe.Json.obj(
          "type" -> "number".asJson,
          "description" -> "Number of lines to show after each match. Requires output_mode: \"content\".".asJson
        ),
        "-B" -> io.circe.Json.obj(
          "type" -> "number".asJson,
          "description" -> "Number of lines to show before each match. Requires output_mode: \"content\".".asJson
        ),
        "-C" -> io.circe.Json.obj(
          "type" -> "number".asJson,
          "description" -> "Number of lines to show before and after each match. Requires output_mode: \"content\".".asJson
        ),
        "head_limit" -> io.circe.Json.obj(
          "type" -> "number".asJson,
          "description" -> "Limit output to first N results. Defaults to 250. Pass 0 for unlimited.".asJson
        ),
        "offset" -> io.circe.Json.obj(
          "type" -> "number".asJson,
          "description" -> "Skip first N results before applying head_limit. Defaults to 0.".asJson
        ),
        "multiline" -> io.circe.Json.obj(
          "type" -> "boolean".asJson,
          "description" -> "Enable multiline mode where . matches newlines. Default: false.".asJson
        )
      ),
      "required" -> io.circe.Json.arr("pattern".asJson)
    )
  )

  def summarize(input: JsonObject): String =
    val pattern = input("pattern").flatMap(_.asString).getOrElse("")
    val path = input("path").flatMap(_.asString)
    path match
      case Some(p) => s"""Grep("$pattern")\n  (path="$p")"""
      case None => s"""Grep("$pattern")"""

  def summarizeResult(input: JsonObject, result: String): String =
    if result == "No matches found." then "No matches"
    else
      val lines = result.split("\\n").filter(_.nonEmpty)
      val mode = input("output_mode").flatMap(_.asString).getOrElse("files_with_matches")
      if mode == "count" then s"${lines.length} files with matches"
      else if mode == "files_with_matches" then s"${lines.length} files matched"
      else s"${lines.length} matches"

  private def toRelativePath(absPath: String, root: os.Path): String =
    try
      val p = os.Path(absPath)
      if p.startsWith(root) then p.relativeTo(root).toString
      else absPath
    catch case _: Exception => absPath

  private def relativizeLine(line: String, root: os.Path, hasColon: Boolean): String =
    if hasColon then
      val colonIdx = line.indexOf(':')
      if colonIdx > 0 then toRelativePath(line.substring(0, colonIdx), root) + line.substring(colonIdx)
      else line
    else toRelativePath(line, root)

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] = IO.blocking {
    val pattern = input("pattern").flatMap(_.asString).getOrElse("")
    val pathOpt = input("path").flatMap(_.asString)
    // 阶段 2a 沙箱（§A.2/§A.8-8）：相对路径与缺省根按**会话根**解析——修掉默认根
    // =JVM user.dir 的现状。[沙箱拆围栏批 S1/S2] 判据改取 SandboxPolicy.pathRoot
    // （会话根信号），不再取 sandbox.enabled（围栏总闸）：闸门退役或回退开关拨动
    // 都不得把缺省根打回 user.dir（design §4.4 S2 验收）。无会话根（非项目会话 /
    // enabled=false 回退态）时保持旧行为 = user.dir。
    val workDir = System.getProperty("user.dir")
    val baseDir: os.Path = ToolPathUtil.searchBaseDir(ctx.sandbox, workDir)
    val searchRootEither: Either[ToolError, os.Path] = pathOpt match
      case None => Right(baseDir)
      case Some(p) =>
        nebflow.shared.PathUtil.normalizeMsysDrivePath(p) match
          case Left(err) => Left(ToolError(err))
          case Right(np) =>
            if nebflow.shared.PathUtil.isAbsolute(np) then Right(nebflow.shared.PathUtil.resolvePath(np))
            else Right(nebflow.shared.PathUtil.resolvePath(np, baseDir))

    val mode = input("output_mode").flatMap(_.asString).getOrElse("files_with_matches")
    val limit = input("head_limit").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(DEFAULT_HEAD_LIMIT)
    val offset = input("offset").flatMap(_.asNumber).flatMap(_.toInt).getOrElse(0)
    val effectiveLimit = if limit == 0 then Int.MaxValue else limit
    val workDirPath = baseDir

    // §A.3 读闸门：搜索根 canonicalize + readableRoots contain（2026-09-06 读宽
    // 批后 contain 恒真，检查链保留）；rg 从 canonical 根起跑（检查对象=执行
    // 对象）。rg 默认不跟随 symlink 下钻（无 --follow）→
    // 遍历不逃逸（§A.8-4）。
    searchRootEither.flatMap(rawRoot => FileSandbox.checkReadRoot(ctx, rawRoot)) match
      case Left(err) => Left(err)
      case Right(canonicalRoot) =>
        // [沙箱拆围栏批 S1，R3=c1 读侧放开] agents/<agent>/memory.md 的**遍历排除
        // 已退役**（原为 rg `--glob !memory.md`；其定义壳已由定义清理批 v81 删除）：
        // 读侧不留假闸——排除只挡 rg 遍历、挡不住 Bash cat，保留只制造「有保护」
        // 的错觉（design §1 F3/F9 与 R3 推荐理由）。写侧例外仍由
        // FileSandbox.checkWrite 独立承载（数据完整性规则，与围栏无关）。
        runGrep(pattern, canonicalRoot.toString, mode, offset, effectiveLimit, workDir, workDirPath, input)
  }

  private def runGrep(
    pattern: String,
    searchRoot: String,
    mode: String,
    offset: Int,
    effectiveLimit: Int,
    workDir: String,
    workDirPath: os.Path,
    input: JsonObject,
    memoryExcludes: List[String] = Nil
  ): Either[ToolError, String] =
    val args = scala.collection.mutable.ListBuffer[String](
      "--color=never",
      "--hidden",
      "--max-columns",
      "500",
      // xerj 借鉴（2026-10-21 记忆检索批提案②）：命中行超 --max-columns 时给出
      // 截断预览而非整行隐藏——「命中不隐身」原则；对 CJK 长行（会话日志/JSONL）
      // 尤其重要，默认替换形态会把命中完全抹掉。
      "--max-columns-preview"
    )

    for dir <- VCS_DIRS do args ++= List("--glob", s"!$dir")

    if input("-i").flatMap(_.asBoolean).contains(true) then args += "--ignore-case"

    if input("multiline").flatMap(_.asBoolean).contains(true) then args ++= List("-U", "--multiline-dotall")

    mode match
      case "files_with_matches" =>
        // xerj 借鉴（2026-10-21 记忆检索批提案①）：opt-in 相关性排序——
        // rg 走 --count-matches 一次遍历，按命中计数降序稳定排序（同计数保持
        // rg 原序），输出仍为纯路径（wire 契约零变化）。默认 false = 行为零回归。
        if input("ranked").flatMap(_.asBoolean).contains(true) then args += "--count-matches"
        else args += "--files-with-matches"
      case "count" => args += "--count"
      case "content" => args += "--line-number"
      case _ => args += "--files-with-matches"

    if mode == "content" then
      input("-C").flatMap(_.asNumber).flatMap(_.toInt) match
        case Some(c) => args ++= List("-C", c.toString)
        case None =>
          input("-B").flatMap(_.asNumber).flatMap(_.toInt).foreach(b => args ++= List("-B", b.toString))
          input("-A").flatMap(_.asNumber).flatMap(_.toInt).foreach(a => args ++= List("-A", a.toString))

    input("glob").flatMap(_.asString).foreach(g => args ++= List("--glob", g))
    input("type").flatMap(_.asString).foreach(t => args ++= List("--type", t))

    // agent 私有记忆排除必须落在所有用户 glob 之后——rg glob 规则 last-match-wins，
    // 排除若先于用户 include glob 会被其覆盖（如 glob="*.md" 重新放行 memory.md）
    args ++= memoryExcludes

    if pattern.startsWith("-") then args ++= List("-e", pattern)
    else args += pattern

    args += searchRoot

    // 缺陷⑥（2026-11-02）：子进程 cwd 钉到**已 canonicalize 的搜索根**（GlobTool
    // :217-221 早就是这条口径），不再把未校验的 JVM `user.dir` 交给 CreateProcess
    // ——后者在 Windows 上直接 error=267（分离启动/启动目录被改名删除的实例必踩）。
    val cwdDir =
      val f = new java.io.File(searchRoot)
      if f.isFile then Option(f.getParent).filter(_.nonEmpty).getOrElse(workDir)
      else searchRoot
    RgHelper.runRg(args.toList, workDir, processCwd = Some(cwdDir)) match
      case Left(err) => Left(err)
      case Right((stdoutStr, stderrStr, exitCode, _)) =>
        if exitCode == 2 then
          Left(
            ToolError(s"Error: ${if stderrStr.trim.nonEmpty then stderrStr.trim else s"rg exited with code $exitCode"}")
          )
        else if stdoutStr.trim.isEmpty then Right("No matches found.")
        else
          val allLines = stdoutStr.trim.split("\n")

          mode match
            case "content" =>
              val sliced = allLines.slice(offset, offset + effectiveLimit)
              val result = sliced.map(relativizeLine(_, workDirPath, hasColon = true)).mkString("\n")
              val pagination = formatPagination(allLines.length, offset, effectiveLimit)
              Right(result + pagination)

            case "files_with_matches" =>
              val ordered =
                if input("ranked").flatMap(_.asBoolean).contains(true) then rankCountLines(allLines.toList)
                else allLines.toList
              val sliced = ordered.slice(offset, offset + effectiveLimit)
              val result = sliced.map(relativizeLine(_, workDirPath, hasColon = false)).mkString("\n")
              val pagination = formatPagination(ordered.length, offset, effectiveLimit)
              Right(result + pagination)

            case "count" =>
              val sliced = allLines.slice(offset, offset + effectiveLimit)
              val result = sliced.map(relativizeLine(_, workDirPath, hasColon = true)).mkString("\n")
              val pagination = formatPagination(allLines.length, offset, effectiveLimit)
              var totalMatches = 0
              var fileCount = 0
              for line <- sliced do
                val colonIdx = line.lastIndexOf(':')
                if colonIdx > 0 then
                  line.substring(colonIdx + 1).trim.toIntOption.foreach { c =>
                    totalMatches += c
                    fileCount += 1
                  }
              val summary = s"\n\nFound $totalMatches total ${
                  if totalMatches == 1 then "occurrence" else "occurrences"
                } across $fileCount ${if fileCount == 1 then "file" else "files"}."
              Right(result + summary + pagination)

            case _ =>
              Right(stdoutStr.trim)
          end match
    end match
  end runGrep

  private def formatPagination(totalLines: Int, offset: Int, limit: Int): String =
    val truncated = totalLines > offset + limit
    if !truncated && offset == 0 then ""
    else
      val parts = scala.collection.mutable.ListBuffer[String]()
      if truncated then parts += s"limit: $limit"
      if offset > 0 then parts += s"offset: $offset"
      s"\n\n[Showing results with pagination = ${parts.mkString(", ")}]"

  /** `rg --count-matches` 行 `path:count` → (path, count)；无冒号/非数字尾段 ⇒ None。 */
  private[tools] def parseCountLine(line: String): Option[(String, Int)] =
    val idx = line.lastIndexOf(':')
    if idx <= 0 then None
    else line.substring(idx + 1).trim.toIntOption.map(c => (line.substring(0, idx), c))

  /**
   * 命中计数降序稳定排序（同计数保持 rg 原序 = walk order tiebreak），
   * 输出剥回纯路径。非 `path:count` 形态的行置尾保留原相对序（防御 rg 版本差异，
   * 不参与排序也不丢弃）。
   */
  private[tools] def rankCountLines(lines: List[String]): List[String] =
    val decorated = lines.zipWithIndex.map { case (l, i) =>
      parseCountLine(l).fold((Int.MaxValue, i, l)) { case (p, c) => (-c, i, p) }
    }
    decorated.sortBy(d => (d._1, d._2)).map(_._3)

end GrepTool
