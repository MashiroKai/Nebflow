package nebflow.prompts

import munit.FunSuite
import nebflow.cli.CommandRegistry
import nebflow.core.memory.MemoryIndexSeed

import java.nio.charset.StandardCharsets
import scala.util.matching.Regex

/**
 * 自动化检查门禁（System Prefix `## System CLI` 校验）：
 * 1) `seed/prompt-prefix.md` 禁止出现任何 `tools/` 相对路径引用；
 * 2) `## System CLI` 列出的每条 `stand <cmd>` 必须真实注册在 `CommandRegistry`；
 * 3) 含反例/负控单测，确保违规文本确实被拦截。
 */
class SystemPrefixCliSpec extends FunSuite:

  private val ToolsPathRe: Regex = """(?i)\btools/[A-Za-z0-9_.-]+""".r
  private val StandCmdRe: Regex = """`stand\s+([a-z][a-z0-9-]*)\b""".r

  private val RequiredCliFamilies: Set[String] =
    Set("recall", "messages", "plugin", "terms", "profile", "secrets")

  def validatePrefix(text: String, registeredCommands: Set[String]): List[String] =
    val errors = scala.collection.mutable.ListBuffer.empty[String]

    val toolsHits = ToolsPathRe.findAllIn(text).toList.distinct
    if toolsHits.nonEmpty then
      errors += s"forbidden tools/ relative path(s) in prompt-prefix.md: ${toolsHits.mkString(", ")}"

    val lines = text.split("\r?\n", -1).toList
    val startIdx = lines.indexWhere(_.trim == "## System CLI")
    if startIdx < 0 then
      errors += "missing `## System CLI` section"
    else
      val rest = lines.drop(startIdx + 1)
      val endIdx = rest.indexWhere(_.trim.startsWith("## "))
      val sectionText = (if endIdx < 0 then rest else rest.take(endIdx)).mkString("\n")

      val mentionedCmds = StandCmdRe.findAllMatchIn(sectionText).map(_.group(1)).toSet
      val unknown = mentionedCmds -- registeredCommands
      if unknown.nonEmpty then
        errors += s"unregistered CLI command(s) in `## System CLI`: ${unknown.toList.sorted.mkString(", ")}"

      val missing = RequiredCliFamilies -- mentionedCmds
      if missing.nonEmpty then
        errors += s"missing required CLI family/families in `## System CLI`: ${missing.toList.sorted.mkString(", ")}"

    errors.toList
  end validatePrefix

  private def loadSeedPrefix(): String =
    val stream = getClass.getClassLoader.getResourceAsStream("seed/prompt-prefix.md")
    assert(stream != null, "classpath resource seed/prompt-prefix.md missing")
    try new String(stream.readAllBytes(), StandardCharsets.UTF_8)
    finally stream.close()

  test("seed/prompt-prefix.md passes System CLI parity and zero tools/ path check"):
    val text = loadSeedPrefix()
    val registered = CommandRegistry.all.map(_.name).toSet
    val errors = validatePrefix(text, registered)
    assertEquals(errors, Nil, s"prompt-prefix.md failed validation: ${errors.mkString("; ")}")

  test("negative control: tools/ relative path in prefix fails validation"):
    val valid = loadSeedPrefix()
    val tampered = valid + "\n- `tools/stand-foo` legacy helper\n"
    val registered = CommandRegistry.all.map(_.name).toSet
    val errors = validatePrefix(tampered, registered)
    assert(errors.exists(_.contains("tools/stand-foo")), s"expected tools/ failure, got: $errors")

  test("negative control: unregistered stand command in System CLI fails parity check"):
    val valid = loadSeedPrefix()
    val tampered = valid.replace("`stand recall`", "`stand nonexistent-cmd`")
    val registered = CommandRegistry.all.map(_.name).toSet
    val errors = validatePrefix(tampered, registered)
    assert(errors.exists(_.contains("nonexistent-cmd")), s"expected registry parity failure, got: $errors")

  test("negative control: missing System CLI heading fails validation"):
    val valid = loadSeedPrefix()
    val tampered = valid.replace("## System CLI", "## CLI")
    val registered = CommandRegistry.all.map(_.name).toSet
    val errors = validatePrefix(tampered, registered)
    assert(errors.exists(_.contains("missing `## System CLI`")), s"expected missing section failure, got: $errors")

  test("PromptCatalog and MemoryIndexSeed contain no tools/stand-* references"):
    val texts = List(
      "NebulaPromptTemplate" -> PromptCatalog.Roles.NebulaPromptTemplate,
      "DispatcherPromptTemplate" -> PromptCatalog.Roles.DispatcherPromptTemplate,
      "PluginDiscoveryLine" -> PromptCatalog.Shared.PluginDiscoveryLine,
      "MemoryIndexSeed.StarterCases" -> MemoryIndexSeed.StarterCases.mkString("\n")
    )
    texts.foreach { case (label, body) =>
      assert(!body.contains("tools/stand-"), s"$label still contains tools/stand- reference")
    }

end SystemPrefixCliSpec
