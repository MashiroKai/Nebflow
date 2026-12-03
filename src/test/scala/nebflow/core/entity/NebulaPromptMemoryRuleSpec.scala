package nebflow.core.entity

import munit.FunSuite

/**
 * 根会话提示词记忆口径防回退（root-prompt-memory-rule 批 2026-12-02）：
 *  - `<dataRoot>/Soul.md` 只放 Spider 形象，`<dataRoot>/User.md` 只放用户形象；
 *  - 禁止向两份文件写入工作笔记、调度教训、事故记录或任务状态；
 *  - 过去工作的记忆只通过检索对话历史获取；
 *  - 两份文件极少变动，只因形象且按作者指令修改，写前先快照；
 *  - 不再含旧的「write the two memory layers directly with Edit/Write」指令。
 */
class NebulaPromptMemoryRuleSpec extends FunSuite:

  private def nebulaPrompt: String =
    BuiltinAgents
      .entry("Nebula")
      .map(_.systemPrompt)
      .getOrElse(fail("BuiltinAgents must carry a code-defined 'Nebula' entry"))

  test("Nebula 提示词含形象专用与对话检索记忆四句要义，且不再含旧双层直写指令"):
    val text = nebulaPrompt
    val dataDir = s"~/.${nebflow.shared.Branding.lowerName}"
    assert(
      text.contains(
        s"`$dataDir/Soul.md` holds ONLY Spider's persona (identity, voice, conduct navigation); `$dataDir/User.md` holds ONLY the user's persona."
      ),
      "要义①：Soul.md 与 User.md 只放形象"
    )
    assert(
      text.contains("Never write working notes, dispatch lessons, incident records or task state into either file."),
      "要义②：禁止写入工作笔记/调度教训/事故记录/任务状态"
    )
    assert(
      text.contains(
        "Memory of past work comes ONLY from retrieving conversation history (ConversationSearch, stand recall, TaskSearch) — search first, then act."
      ),
      "要义③：过去工作的记忆只靠检索对话历史"
    )
    assert(
      text.contains(
        s"These two files change rarely, only for persona, only on the author's instruction; snapshot to `$dataDir/memory-backups/<ts>/` before writing."
      ),
      "要义④：极少变动、只因形象、按作者指令、写前快照"
    )
    assert(
      !text.contains("write the two memory layers directly with Edit/Write"),
      "禁止回退到旧的「write the two memory layers」直写记忆口径"
    )

end NebulaPromptMemoryRuleSpec
