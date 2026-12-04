package nebflow.agent

import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.{ContentBlock, Message, MessageRole}

/**
 * 终态事实验证闸回归测试（#4008 D）：
 *   1. errors > 0 && bash_ok == 0 && write_ok == 0 ⇒ 必须附带
 *      `[Execution Receipt: ...]` 与 `ENGINE_VERIFICATION_WARNING`；
 *   2. 成功执行 Bash 或 Write/Edit ⇒ 出 `Execution Receipt`，不出警告；
 *   3. 纯只读问答（0 errors, 0 bash_ok, 0 write_ok）⇒ 出 `Execution Receipt`，不出警告（零误伤）。
 */
class DelegateExecutionReceiptGuardSpec extends FunSuite:

  private def toolUseMsg(id: String, name: String, input: JsonObject = JsonObject.empty): Message =
    Message(MessageRole.Assistant, Right(List(ContentBlock.ToolUse(id, name, input))))

  private def toolResultMsg(id: String, content: String, isError: Boolean): Message =
    Message(MessageRole.User, Right(List(ContentBlock.ToolResult(id, content, Some(isError)))))

  test("D: errors > 0 with 0 successful bash/write emits Execution Receipt and ENGINE_VERIFICATION_WARNING") {
    val msgs = List(
      toolUseMsg("u1", "Read", JsonObject("file_path" -> "D:\\test\\a.txt".asJson, "device" -> "KAI".asJson)),
      toolResultMsg(
        "u1",
        "File does not exist: D:\\test\\a.txt\n[executed on device=KAI, platform=macos]",
        isError = true
      )
    )
    val prefix = DelegateExecutionReceipt.formatPrefix(msgs, Some("KAI"), Some("macos"))
    assert(prefix.contains("[Execution Receipt: device=KAI, platform=macos, bash_ok=0, write_ok=0, errors=1]"), prefix)
    assert(prefix.contains("ENGINE_VERIFICATION_WARNING"), prefix)
  }

  test("D: successful Bash or Edit/Write execution does not emit ENGINE_VERIFICATION_WARNING") {
    val msgsBash = List(
      toolUseMsg("u1", "Bash", JsonObject("command" -> "rm D:\\test\\a.txt".asJson, "device" -> "local".asJson)),
      toolResultMsg("u1", "ok", isError = false)
    )
    val prefixBash = DelegateExecutionReceipt.formatPrefix(msgsBash, None, Some("windows"))
    assert(prefixBash.contains("bash_ok=1, write_ok=0, errors=0"), prefixBash)
    assert(!prefixBash.contains("ENGINE_VERIFICATION_WARNING"), prefixBash)

    val msgsEdit = List(
      toolUseMsg("u2", "Edit", JsonObject("file_path" -> "D:\\test\\a.txt".asJson, "device" -> "local".asJson)),
      toolResultMsg("u2", "edited", isError = false)
    )
    val prefixEdit = DelegateExecutionReceipt.formatPrefix(msgsEdit, None, Some("windows"))
    assert(prefixEdit.contains("bash_ok=0, write_ok=1, errors=0"), prefixEdit)
    assert(!prefixEdit.contains("ENGINE_VERIFICATION_WARNING"), prefixEdit)
  }

  test("D: read-only Q&A with 0 errors and 0 write/bash does not emit ENGINE_VERIFICATION_WARNING") {
    val msgsReadOnly = List(
      toolUseMsg("u1", "Read", JsonObject("file_path" -> "D:\\stand\\README.md".asJson, "device" -> "local".asJson)),
      toolResultMsg("u1", "# Stand", isError = false)
    )
    val prefix = DelegateExecutionReceipt.formatPrefix(msgsReadOnly, None, Some("windows"))
    assert(prefix.contains("bash_ok=0, write_ok=0, errors=0"), prefix)
    assert(!prefix.contains("ENGINE_VERIFICATION_WARNING"), prefix)
  }

end DelegateExecutionReceiptGuardSpec
