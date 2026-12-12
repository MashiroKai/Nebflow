package nebflow.core.tools

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.BotStore
import nebflow.core.ask.{AskGatewayServices, AskSessions}

/* ═══════════════════════════════════════════════════════════════════════════
 * 分支管理问答（gitviz）· 交办工具 `gitviz_handoff`
 *
 * 作者令（2026-11-19 18:41）：「它也是像 canvas ask 一样只问答，做事就转发给主会话，
 * 比如不仅可以上面多选进行合并，也可以跟这个agent说，它转交」+「两个入口收敛到同一个
 * 出口（不许两条各写一套）」。
 *
 * 转交通道统一批（作者 2026-12-12 裁定④）：本工具从旧的 ask 专属转交端口（已退役）
 * 迁到 **`HandoffToBotPort.deliver`** ——与 `HandoffToBotTool` 同一条唯一通道：
 *   · 目标判定 = `HandoffToBotTool.executeHandoff`（显式 id/名字 → 项目绑定 1:1 →
 *     0 个或多个绑定走 `selection_required` 候选点选，**无绑定时候选 = 全部 Bot**，
 *     绝不回落 default Bot、绝不猜）；
 *   · 回执帧 = 同一条 `handoffReceipt`（工具侧单点发出，前端一处消费）。
 * git 四件（分支清单 / 目标线 / 意图 / 理由）+ 逐项备注 + 入口来源序列化进
 * `taskDetail`（人读面即机器可读面的同一份展开，接收方 Bot 按落支规则派发）。
 *
 * 🔴 它是**请求生成器**，不是执行器：不跑任何 git 命令、不碰 ref；投进目标 Bot 会话后
 *   由它按落支规则派发执行（写操作唯一执行者 = 主会话/目标 Bot 会话）。
 * ═══════════════════════════════════════════════════════════════════════════ */
object GitVizHandoffTool extends Tool:

  val Name: String = "gitviz_handoff"

  override def name: String = Name

  override def description: String =
    """Hand a BRANCH-MANAGEMENT task to a Bot session — the branch-management ask session's only outbound channel, and the ONLY way to make something happen (this session has no git write ability). Use it whenever the user asks to merge / branch / delete / push / rebase / tag: fill the structured request — `branches` (exact branch names), `target` (which branch the operation lands on), `intent` (merge|branch|delete|push|rebase|tag), `reason` (why the target session must do it). Leave `targetBotId` empty in nearly all cases: the project's single bound Bot is auto-selected, and with 0 or several bound Bots the user picks from candidates (never guess). After sending, tell the user it was handed over and that the receiving session will dispatch it by the landing rules — then keep answering questions in this window. Never claim you performed the operation yourself."""

  override def inputSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "branches" -> Json.obj(
        "type" -> "array".asJson,
        "description" -> "Exact branch names involved (e.g. [\"feat/a\",\"feat/b\"]). Required, at least one.".asJson,
        "items" -> Json.obj("type" -> "string".asJson)
      ),
      "target" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "The target line the operation lands on (e.g. \"feat/base\"). Required.".asJson
      ),
      "intent" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "One of: merge | branch | delete | push | rebase | tag. Default merge.".asJson
      ),
      "reason" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Why the receiving session must do it (one sentence).".asJson
      ),
      "notes" -> Json.obj(
        "type" -> "array".asJson,
        "description" -> "Optional per-branch notes carried with the request.".asJson,
        "items" -> Json.obj("type" -> "string".asJson)
      ),
      "targetBotId" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional explicit target Bot id (or Bot sessionId). Omit to use the project's bound Bot.".asJson
      )
    ),
    "required" -> Json.arr("branches".asJson, "target".asJson)
  )

  override def summarize(input: JsonObject): String =
    val branches = input("branches").flatMap(_.asArray).getOrElse(Vector.empty).flatMap(_.asString)
    val target = input("target").flatMap(_.asString).getOrElse("?")
    s"gitviz_handoff(${branches.mkString("、")} → $target)"

  override def summarizeResult(input: JsonObject, result: String): String =
    if result.length > 160 then result.take(157) + "..." else result

  private def strs(input: JsonObject, key: String): List[String] =
    input(key)
      .flatMap(_.asArray)
      .getOrElse(Vector.empty)
      .toList
      .flatMap(_.asString)
      .map(_.trim)
      .filter(_.nonEmpty)

  private[tools] val NoWriteDisclaimer: String = "只读面板产出，写操作唯一执行者 = 目标会话（按落支规则派发）"

  /** git 交办件的 taskDetail 展开（人读 + 机器可读同一份）：四件 + 备注 + 入口来源。 */
  private[tools] def buildTaskTitle(intent: String, branches: List[String], target: String): String =
    if intent == "merge" then "把 " + branches.mkString("、") + " 合进 " + target
    else intent + "：" + branches.mkString("、") + " → " + target

  private[tools] def buildTaskDetail(
    project: String,
    branches: List[String],
    target: String,
    intent: String,
    notes: List[String],
    reason: String,
    expected: String,
    source: String,
    origin: String
  ): String =
    val sb = new StringBuilder
    sb ++= s"【git 交办件】（分支管理问答 · $NoWriteDisclaimer）\n"
    sb ++= s"· 项目：${if project.trim.nonEmpty then project.trim else "（未知）"}\n"
    sb ++= s"· 分支清单：${if branches.isEmpty then "（未指定）" else branches.mkString("、")}\n"
    sb ++= s"· 目标线：${if target.trim.nonEmpty then target.trim else "（未指定）"}\n"
    sb ++= s"· 意图：$intent\n"
    if notes.nonEmpty then sb ++= s"· 逐项备注：${notes.mkString(" / ")}\n"
    sb ++= s"· 入口来源：$source\n"
    sb ++= s"· 为什么需要目标会话：${if reason.trim.nonEmpty then reason.trim else NoWriteDisclaimer}\n"
    if expected.trim.nonEmpty then sb ++= s"· 期望产出：${expected.trim}\n"
    sb ++= s"· 发起会话：$origin\n"
    sb.result().trim

  override def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    callWith(input, ctx)

  /**
   * 工具实体（spec 注入面）：`botStoreOverride` / `projectBotsOverride` 只供测试替换
   * Bot 名册与项目绑定解析（生产恒为 None ⇒ BotStore.default + 现算归属）。
   */
  private[nebflow] def callWith(
    input: JsonObject,
    ctx: ToolContext,
    botStoreOverride: Option[BotStore] = None,
    projectBotsOverride: Option[IO[AskSessions.ProjectBotResolution]] = None
  ): IO[Either[ToolError, String]] =
    val sid = ctx.sessionId.getOrElse("")
    val branches = strs(input, "branches")
    val target = input("target").flatMap(_.asString).map(_.trim).getOrElse("")
    val intentRaw = input("intent").flatMap(_.asString).map(_.trim.toLowerCase).getOrElse("")
    val intent =
      if Set("merge", "branch", "delete", "push", "rebase", "tag").contains(intentRaw) then intentRaw
      else "merge"
    val reason = input("reason").flatMap(_.asString).map(_.trim).getOrElse("")
    val notes = strs(input, "notes")
    val targetBotId = input("targetBotId").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)

    // 身份双保险之工具内侧：非 gitviz ask 会话（含 REST 直调 / 其余一切身份）拒绝。
    if !AskSessions.isGitVizSession(sid) then
      IO.pure(
        Left(
          ToolError(
            "gitviz_handoff: permission denied — this tool is exclusive to branch-management ask sessions (ask-gv-*). (GITVIZ_HANDOFF_FORBIDDEN)"
          )
        )
      )
    else if branches.isEmpty then
      IO.pure(Left(ToolError("gitviz_handoff: `branches` must list at least one branch name.")))
    else if target.isEmpty then IO.pure(Left(ToolError("gitviz_handoff: `target` (the target line) is required.")))
    else if ctx.agentDef.isEmpty then
      IO.pure(Left(ToolError("gitviz_handoff: no agent context — handoff unavailable. (GITVIZ_HANDOFF_FORBIDDEN)")))
    else
      val bindingIO: IO[Option[nebflow.core.ask.AskBinding]] =
        AskGatewayServices.instance.map(_.registry) match
          case Some(r) => r.byId(sid)
          case None => IO.pure(None)

      bindingIO.flatMap {
        case None =>
          IO.pure(
            Left(
              ToolError(
                "gitviz_handoff: this ask session has no project binding — open the Git 可视化 panel first. (GITVIZ_HANDOFF_NO_BINDING)"
              )
            )
          )
        case Some(binding) if !binding.isGitViz =>
          IO.pure(
            Left(ToolError("gitviz_handoff: binding is not a branch-management scope. (GITVIZ_HANDOFF_NO_BINDING)"))
          )
        case Some(binding) =>
          val project = binding.fileName
          val taskTitle = buildTaskTitle(intent, branches, target)
          val taskDetail = buildTaskDetail(
            project = project,
            branches = branches,
            target = target,
            intent = intent,
            notes = notes,
            reason = reason,
            expected = target + " 上出现这些分支的操作结果（按落支规则）",
            source = "ask",
            origin = s"分支管理问答会话 $sid（仓库根 ${binding.file}）"
          )
          // 统一通道：目标判定 + 候选点选 + 回执帧全部由 HandoffToBotTool 单点承担
          // （显式 id → 项目绑定 1:1 → 0/多绑定走 selection_required，无绑定时候选 = 全部 Bot）。
          val contextRefs: List[Json] =
            (Json.fromString(binding.file) :: branches.map(Json.fromString)) :+ Json.fromString(target)
          HandoffToBotTool
            .executeHandoff(
              targetBotId = targetBotId,
              targetBotName = None,
              taskTitle = taskTitle,
              taskDetail = taskDetail,
              contextRefs = contextRefs,
              ctx = ctx,
              botStoreOverride = botStoreOverride,
              projectBotsOverride = projectBotsOverride
            )
            .handleErrorWith(e => IO.pure(Left(ToolError(s"gitviz_handoff failed: ${e.getMessage}"))))
      }
    end if
  end callWith
end GitVizHandoffTool
