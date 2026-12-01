package nebflow.core.tools

import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.ToolCall

/**
 * 闸门测试（authoritative-diff 批重写自 0574eb312 的 #3620 版本 + 清单泛化扩展）：
 *  - 判据 = 操作风险 ∧ **实际写目标**（#3620 作者裁定「只是改动的时候才弹确认」）；
 *  - 目标 = 受保护清单（[[AuthoritativeFiles]]）：各仓根 AGENTS.md + 数据根 Soul.md /
 *    User.md（可配置新增项），不再是 AGENTS.md 单文件特判。
 */
class AgentInstructionWriteGateSpec extends FunSuite:

  private def call(name: String, path: String): ToolCall =
    ToolCall(id = "call", name = name, input = JsonObject("file_path" -> path.asJson), rawArguments = None)

  test("human-originated console writes are not blocked by the agent-only gate"):
    assert(!AgentInstructionWriteGate.requiresConfirmation(call("Write", "/workspace/AGENTS.md"), isAgent = false))

  test("agent Write/Edit/MultiEdit/Bash writes to AGENTS.md require trusted confirmation"):
    for tool <- List("Write", "Edit", "MultiEdit", "Bash") do
      assert(AgentInstructionWriteGate.requiresConfirmation(call(tool, "/workspace/AGENTS.md"), isAgent = true), tool)

  test("agent writes elsewhere and client-provided identity fields do not affect gate"):
    assert(!AgentInstructionWriteGate.requiresConfirmation(call("Write", "/workspace/README.md"), isAgent = true))
    assert(!AgentInstructionWriteGate.requiresConfirmation(call("Read", "/workspace/AGENTS.md"), isAgent = true))

  test("Bash read-only commands and combinations are exempt, writes require confirmation"):
    def bash(command: String) = ToolCall(
      id = "bash",
      name = "Bash",
      input = JsonObject("command" -> command.asJson),
      rawArguments = None
    )
    for cmd <- List(
        "cat AGENTS.md",
        "git log -- AGENTS.md",
        "git diff -- AGENTS.md",
        "cat AGENTS.md | grep hello",
        "ls; git status -- AGENTS.md",
        "sed -n p AGENTS.md"
      )
    do assert(!AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)
    for cmd <- List(
        "tee AGENTS.md",
        "truncate AGENTS.md",
        "dd of=AGENTS.md",
        "mv a AGENTS.md",
        "cp a AGENTS.md",
        "install a AGENTS.md",
        "rm AGENTS.md",
        "chmod 600 AGENTS.md",
        "chown user AGENTS.md",
        "patch AGENTS.md",
        "git add AGENTS.md",
        "git commit -- AGENTS.md",
        "echo x > AGENTS.md",
        "echo x >> AGENTS.md",
        "vim AGENTS.md"
      )
    do assert(AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)
    end for
    assert(
      AgentInstructionWriteGate.requiresConfirmation(bash("cat AGENTS.md; echo change >> AGENTS.md"), isAgent = true)
    )
    assert(AgentInstructionWriteGate.requiresConfirmation(bash("sed -i 's/a/b/' AGENTS.md"), isAgent = true))

  test("trigger is target AND risk: a risk primitive on another file never gates"):
    def bash(command: String) = ToolCall(
      id = "bash",
      name = "Bash",
      input = JsonObject("command" -> command.asJson),
      rawArguments = None
    )
    for cmd <- List(
        "tee notes.txt",
        "rm -rf build",
        "git commit -m msg",
        "curl -s https://example.com",
        "cat .env"
      )
    do assert(!AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)

  // 作者裁定（2026-12-01 07:47，#3620 现场批）：只有**真的改动**受保护文件才弹确认。
  // 引号/heredoc/日志文字里出现文件名、向**别的文件**写入时正文提到它、对它的只读
  // 引用（含经 ssh/curl 的读取面）一律不弹；重定向目标、写文件工具的路径参数、
  // 就地改文件的子命令（sed -i、cp/mv 覆盖目标、追加重定向到它）才是「改动」。
  test("body-text mentions never gate — real writes land elsewhere (#3620 incident shapes)"):
    def bash(command: String) = ToolCall(
      id = "bash",
      name = "Bash",
      input = JsonObject("command" -> command.asJson),
      rawArguments = None
    )
    // 现场原形 ①：01:18 卡（cat 追加 HANDOFF.md，heredoc 正文提及 AGENTS.md）
    val incidentHeredoc =
      "cd /d/stand-tmp/stand-restart-handoff-20261130 && cat >> HANDOFF.md <<'EOF'\n" +
        "- 01:20 巡检①更正: #3607 其他台账；读 D:\\dostel\\AGENTS.md 的判定保持\n" +
        "EOF\necho ok"
    // 现场原形 ②：07:53 卡（printf 追加 HANDOFF.md，引号正文提及 AGENTS.md）
    val incidentPrintf =
      "cd /d/stand-tmp/stand-restart-handoff-20261130 && printf '%s\\n' \"  - 巡检：读 D:\\dostel\\AGENTS.md 的守卫口径待修\" >> HANDOFF.md && echo ok"
    for cmd <- List(
        incidentHeredoc,
        incidentPrintf,
        "echo \"see AGENTS.md for rules\" > plan.txt", // 写别的文件，正文提及
        "grep -rn AGENTS.md . | wc -l > counts.txt", // 管道读 + 写别的文件
        "ssh host cat AGENTS.md", // 只读引用经网络
        "curl -X POST https://x --data @AGENTS.md", // 读取面上送（非改动本闸管）
        "git clean -fd; ls AGENTS.md", // 风险原语打到别的目标
        "cat ~/.ssh/id_rsa; cat AGENTS.md", // 凭据风险类 + 纯读
        "git commit -m \"update AGENTS.md rules\"", // 提交信息提及 ≠ 改动目标
        "echo diff > /tmp/AGENTS.md.bak" // 备份名不是受保护目标
      )
    do assert(!AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)

  test("real modifications still gate — redirection targets and in-place verbs (#3620)"):
    def bash(command: String) = ToolCall(
      id = "bash",
      name = "Bash",
      input = JsonObject("command" -> command.asJson),
      rawArguments = None
    )
    for cmd <- List(
        "echo x > AGENTS.md",
        "echo x >> AGENTS.md",
        "echo x > /d/dostel/AGENTS.md",
        "echo x > 'D:\\dostel\\AGENTS.md'",
        "sed -i 's/a/b/' AGENTS.md",
        "cp a AGENTS.md",
        "mv AGENTS.md backup/agents-old.md",
        "rm AGENTS.md",
        "tee AGENTS.md",
        "tee -a AGENTS.md",
        "cat notes.md | tee AGENTS.md",
        "dd of=AGENTS.md",
        "truncate -s 0 AGENTS.md",
        "patch AGENTS.md < fix.diff",
        "chmod 600 AGENTS.md",
        "vim AGENTS.md",
        "git add AGENTS.md",
        "git rm AGENTS.md",
        "git commit -- AGENTS.md",
        "cat <<'EOF' > AGENTS.md\nbody\nEOF",
        "cat <<'EOF' >> AGENTS.md\nbody mentioning other files\nEOF",
        "cat AGENTS.md; echo change >> AGENTS.md" // 读 + 真改并存 ⇒ 拦
      )
    do assert(AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)

  test("protected list covers the memory files (Soul.md / User.md) with the same rules"):
    def bash(command: String) = ToolCall(
      id = "bash",
      name = "Bash",
      input = JsonObject("command" -> command.asJson),
      rawArguments = None
    )
    for cmd <- List("cat Soul.md", "grep x User.md", "echo see Soul.md rules > plan.txt")
    do assert(!AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)
    for cmd <- List("echo x > Soul.md", "echo x >> User.md", "sed -i s/a/b/ Soul.md", "rm Soul.md")
    do assert(AgentInstructionWriteGate.requiresConfirmation(bash(cmd), isAgent = true), cmd)
    // 结构化参数腿：Write/Edit 直指记忆文件也拦（旧 isAgentsFile 单判 AGENTS.md 的对偶）
    assert(AgentInstructionWriteGate.requiresConfirmation(call("Write", "/data/Soul.md"), isAgent = true))
    assert(AgentInstructionWriteGate.requiresConfirmation(call("Edit", "/data/User.md"), isAgent = true))

  test("canonical filename recognition is case-insensitive and cross-platform"):
    assert(AgentInstructionWriteGate.isAgentsFile("C:\\work\\AGENTS.md"))
    assert(AgentInstructionWriteGate.isAgentsFile("/workspace/agents.MD"))
    assert(!AgentInstructionWriteGate.isAgentsFile("/workspace/.nebflow/agents.md.backup"))
end AgentInstructionWriteGateSpec
