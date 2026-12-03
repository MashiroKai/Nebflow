package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import nebflow.llm.decision.RuleJudgeLeg

import scala.util.control.NonFatal

/**
 * loop-guard v2 三期 · 规则守卫灰区小模型裁决的**装配面**（作者裁定 ⑤：只覆盖
 * 误判最多的三处——`AgentInstructionWriteGate` / `AskBashGuard` / `BashTool`
 * 警告级灰区）。
 *
 * == 分层纪律 ==
 * core 不 import agent（DelegateJudgePort 同款 M2 形态）：本对象就是那张端口——
 * 生产在 SharedResources 构造行安装 face（small-llm 候选链 + 5s fail-closed）；
 * 测试装 face 注 canned 判词。未安装（降级装配 / 极早期 boot）⇒ 全部灰区
 * 谓词恒 false——**守卫维持确定性原判**（fail-closed 的结构面）。
 *
 * == 装配开关 ==
 * `supervision.ruleGuard.llmAssistEnabled`（缺省 true）：false ⇒ face 拒装
 * （`install` 直接退回 None，等于开关关）。热读经 GatewayMain 装配时判定一次；
 * 存量安装优先（Ref 竞态不做双写——装配面一次性）。
 *
 * == 红线不进判定面（验收 7 / LGV-SCN-027）==
 * 本对象**不提供**任何红线谓词：凭据 / 数据根抹除 / `git reset --hard` 等红线
 * 在各自的确定性层（DangerVerdict critical / dataRootWipe / secrets 形）先拦，
 * 灰区裁决只接「ambiguous 但非红线」的形态。调用方纪律由各守卫的接线点保证。
 */
object RuleGuardJudge:

  // ── 端口（core 侧唯一入口；agent 侧安装） ────────────────────────

  final case class Face(judge: RuleJudgeLeg):

    /** 便捷裁决（判词折叠：allow ⇒ true，deny/unavailable ⇒ false = 维持原判）。 */
    def allows(gate: String, userIntent: String, toolName: String, toolInput: String, concern: String): IO[Boolean] =
      judge
        .judge(RuleJudgeLeg.Review(gate, userIntent, toolName, toolInput, concern))
        .map {
          case RuleJudgeLeg.Allow(_) => true
          case _ => false // deny 与 unavailable 都维持确定性原判（fail-closed）
        }
        .handleErrorWith(_ => IO.pure(false))

  private val ref = new java.util.concurrent.atomic.AtomicReference[Option[Face]](None)

  /** 安装（SharedResources 构造行；幂等——后装覆盖前装）。 */
  def install(face: Option[Face]): Unit = ref.set(face)

  /** 当前 face（None = 未装配 ⇒ 灰区谓词恒 false = 纯确定性守卫）。 */
  def current: Option[Face] = ref.get()

  // ── 三处灰区的确定性判据（可单测的纯函数；是否问模型由这些谓词决定） ──

  /**
   * ① `AgentInstructionWriteGate` 灰区：结构化决策是 RequireCard **且** 命令是
   * 「不透明形态」（变量拼接 / 嵌套引号 / 嵌套 sh -c / 不完整引号）——
   * 方案 §2.4 明记的假阳高发面。透明形态（直写 `AGENTS.md`）**不进灰区**，
   * 照常出卡（红线纪律）。
   */
  def writeGateAmbiguous(command: String): Boolean =
    val t = Option(command).getOrElse("")
    val opaque =
      t.contains("$(") || t.contains("${") || t.contains("`") ||
        """sh\s+-c""".r.findFirstIn(t).isDefined ||
        """bash\s+-c""".r.findFirstIn(t).isDefined ||
        // 嵌套引号：同一引号字符在引号内再次出现（'..'..'..'）——启发式面
        t.count(_ == '"') >= 4 || t.count(_ == '\'') >= 4
    opaque && t.trim.nonEmpty

  /**
   * ② `AskBashGuard` 灰区：拒绝**只**来自 RawForbiddenChars 扫描（含 `>`/`<`/
   * `$` 的只读形态，如 `grep "a>b"`）且首词在只读白名单内——方案 §2.4 明记的
   * 过度收紧面。白名单外首词 / find -exec 等真写通道**不进灰区**。
   */
  def askBashAmbiguous(command: String, refusalReason: String): Boolean =
    val firstWord = Option(command).flatMap(_.trim.split("\\s+").headOption).getOrElse("").toLowerCase
    val inWhitelist =
      nebflow.core.ask.AskBashGuard.ReadCommands.contains(firstWord) ||
        nebflow.core.ask.AskBashGuard.UtilityCommands.contains(firstWord) ||
        firstWord == "git"
    val rawCharOnly = refusalReason.contains("write/expansion metacharacter refused")
    inWhitelist && rawCharOnly

  /**
   * ③ `BashTool` 警告级灰区：`dangerVerdict` 落在 **warning 档（level 1）**且
   * 规则属于**误报噪声源**（git 切换分支 / rebase / merge / stash-drop——这些
   * 规则正则易被参数注释与字符串字面量触发；方案 §2.4）。档位事实：这五条
   * git 规则在 `BashTool.WarningRules`（level 1，id 形 `bash.level1.*`）；
   * `bash.gate.*` 是 gate 面（出卡）名单，不在 `dangerVerdict` 三档里。
   * dangerous（level 2：删除/杀进程）与 critical（level 3 红线：数据根抹除 /
   * 凭据 / fork 炸弹 / 混淆载荷）**永不进灰区**——谓词只认 level==1。
   */
  private val GreyZoneRuleIds: Set[String] =
    Set(
      "bash.level1.git-checkout",
      "bash.level1.git-switch",
      "bash.level1.git-rebase",
      "bash.level1.git-merge",
      "bash.level1.git-stash-drop"
    )

  def bashWarningGreyZone(verdict: nebflow.core.tools.BashTool.DangerVerdict): Boolean =
    verdict.level == 1 && GreyZoneRuleIds.contains(verdict.ruleId)

end RuleGuardJudge
