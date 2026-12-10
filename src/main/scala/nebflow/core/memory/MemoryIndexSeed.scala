package nebflow.core.memory

import io.circe.Json
import io.circe.syntax.*
import nebflow.core.tools.MemoryDirectWriteGuard

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardCopyOption}
import java.util.UUID

/**
 * 阶段四：`Memory.md` 15+4 起始 case 模板、幂等初始化/合入工具、以及 `proposedCases` 待审队列审批面。
 *
 * 纪律：
 * - 只包含 `- 触发场景 → 记忆来源` 单行路由规则，零事实/数值/结论；
 * - 初始化/合入绝不覆盖用户既有自定义条目；
 * - 所有写入前必经 `MemoryDirectWriteGuard.validateIndex` 校验；
 * - 不直接写本机真实 `~/.stand/Memory.md`，仅操作调用方显式传入的 `memoryMdPath`（支持 `--dry-run`）。
 */
object MemoryIndexSeed:

  /** 既有 15 条起始草稿（去除文件标题行）+ 双库与账本合流设计 §3 增补 4 条 = 19 条标准起始 case。 */
  val StarterCases: List[String] = List(
    // 15 条起始草稿（对齐 Memory.md.seed.zh-CN.md）
    "- 日常闲聊且需核对画像 → profile-db kai.K1–K5",
    "- 需要知道作者是谁或要我怎样 → profile-db kai.K1–K5",
    "- 需要核对agent协作要求 → agent-requirements.A1–A5",
    "- 需要确认画像证据或置信度 → stand profile evidence 对应维度码",
    "- 需要找回当时的裁定原文 → stand recall 检索词「裁定 决定 原话」",
    "- 两库查阅顺序不确定 → agent-requirements.A1-11",
    "- 派发前确认任务状态 → TaskSearch 任务关键词",
    "- 派发前确认在飞批与依赖 → TaskSearch 进行中 依赖 批次关键词",
    "- 出错后查类似事故与处置 → stand recall 检索词「错误现象 异常标识 处置」",
    "- 需要查仓内实现或设计约定 → 仓内路径 openspec/ 与源码路径",
    "- 需要查已归档的批次证据 → 归档路径 delivery/ 或 evidence/",
    "- 跨设备确认原始文件位置 → stand recall 检索词「设备 文件名 路径」",
    "- 项目路径或工作区归属不确定 → 仓内路径项目注册信息与工作区文档",
    "- 画像与历史对话结果不一致 → agent-requirements.A1-11",
    "- 自助检索与归档均穷尽仍无答案 → stand recall 检索词「作者补充」",
    // 合流设计 §3 增补 4 条双库与账本路由
    "- 需要确认当前活跃、临期或等待中的任务推进状态 → 结构化任务账本（活跃列表或 TaskSearch 按 phase/due/project 过滤）",
    "- 需要追溯跨天决策演化或已向用户汇报的阶段结论 → 结构化记忆库（按实体与新鲜窗检索，超期标 stale 须二次核验）",
    "- 需要核对任务关联的代码分支、工作树或提交是否落地 → Task get 取 branch/worktree/commit 后只读核验 Git",
    "- 结构化记忆与账本仍缺少上下文原话细节 → 对话历史库（ConversationSearch 或 stand recall）"
  )

  final case class MergeResult(
    targetPath: String,
    dryRun: Boolean,
    existingCount: Int,
    addedCount: Int,
    skippedCount: Int,
    totalCount: Int,
    addedLines: List[String],
    content: String
  ):
    def toJson: Json = Json.obj(
      "targetPath" -> targetPath.asJson,
      "dryRun" -> dryRun.asJson,
      "existingCount" -> existingCount.asJson,
      "addedCount" -> addedCount.asJson,
      "skippedCount" -> skippedCount.asJson,
      "totalCount" -> totalCount.asJson,
      "addedLines" -> addedLines.asJson
    )

  final case class ApproveResult(
    caseId: Long,
    targetPath: String,
    dryRun: Boolean,
    caseLine: String,
    addedToIndex: Boolean
  ):
    def toJson: Json = Json.obj(
      "caseId" -> caseId.asJson,
      "targetPath" -> targetPath.asJson,
      "dryRun" -> dryRun.asJson,
      "caseLine" -> caseLine.asJson,
      "addedToIndex" -> addedToIndex.asJson
    )

  private def extractTrigger(line: String): Option[String] =
    val trimmed = line.trim
    if !trimmed.startsWith("-") && !trimmed.startsWith("*") then None
    else
      val body = trimmed.drop(1).trim
      val sepIdx = List("→", "：", ":").flatMap { sep =>
        val i = body.indexOf(sep)
        if i >= 0 then Some(i) else None
      }.minOption
      sepIdx.map(i => body.substring(0, i).trim.toLowerCase(java.util.Locale.ROOT))

  private def normalizeLine(line: String): String =
    line.trim.replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT)

  /**
   * 幂等初始化或补齐 `Memory.md`（保留所有既有自定义条目）。
   */
  def initOrMerge(memoryMdPath: os.Path, dryRun: Boolean = false): Either[String, MergeResult] =
    mergeLines(memoryMdPath, StarterCases, dryRun)

  /**
   * 将指定 case 行列表幂等合入 `memoryMdPath`，合入前全量经 `MemoryDirectWriteGuard.validateIndex` 校验。
   */
  def mergeLines(memoryMdPath: os.Path, candidates: List[String], dryRun: Boolean = false): Either[String, MergeResult] =
    val existingLines =
      if os.isFile(memoryMdPath) then
        os.read(memoryMdPath).linesIterator.map(_.trim).filter(_.nonEmpty).toList
      else Nil

    val existingNorm = existingLines.map(normalizeLine).toSet
    val existingTriggers = existingLines.flatMap(extractTrigger).toSet

    val toAdd = candidates.map(_.trim).filter(_.nonEmpty).filterNot { line =>
      existingNorm.contains(normalizeLine(line)) ||
      extractTrigger(line).exists(existingTriggers.contains)
    }

    val merged = existingLines ++ toAdd
    val content = if merged.isEmpty then "" else merged.mkString("\n") + "\n"

    MemoryDirectWriteGuard.validateIndex(content).map { _ =>
      if !dryRun && (toAdd.nonEmpty || !os.exists(memoryMdPath)) then
        atomicWrite(memoryMdPath, content)
      MergeResult(
        targetPath = memoryMdPath.toString,
        dryRun = dryRun,
        existingCount = existingLines.size,
        addedCount = toAdd.size,
        skippedCount = candidates.size - toAdd.size,
        totalCount = merged.size,
        addedLines = toAdd,
        content = content
      )
    }

  private def atomicWrite(target: os.Path, content: String): Unit =
    val parent = target / os.up
    Files.createDirectories(parent.toNIO)
    val tmp = parent / s".${target.last}.tmp-${UUID.randomUUID()}.tmp"
    try
      Files.writeString(tmp.toNIO, content, StandardCharsets.UTF_8)
      Files.move(tmp.toNIO, target.toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp.toNIO)

  /** 列出待审 `proposed_cases`。 */
  def listPendingProposedCases(
    dataRoot: os.Path,
    limit: Int = 50
  ): List[StructuredMemoryStore.ProposedCase] =
    StructuredMemoryStore.pendingProposedCases(dataRoot, limit)

  /** 审批通过指定 `proposed_cases` 条目：先过守卫白名单，再幂等写入 `memoryMdPath`，最后标记 `approved`。 */
  def approveProposedCase(
    dataRoot: os.Path,
    memoryMdPath: os.Path,
    caseId: Long,
    dryRun: Boolean = false
  ): Either[String, ApproveResult] =
    val pending = StructuredMemoryStore.pendingProposedCases(dataRoot, limit = 500)
    pending.find(_.caseId == caseId) match
      case None =>
        Left(s"未找到待审 proposed_case #$caseId（可能不存在或已处理）")
      case Some(pc) =>
        val line = s"- ${pc.trigger.trim} → ${pc.source.trim}"
        MemoryDirectWriteGuard.validateIndex(line) match
          case Left(err) => Left(s"proposed_case #$caseId 未通过索引守卫：$err")
          case Right(_) =>
            mergeLines(memoryMdPath, List(line), dryRun = dryRun).flatMap { mr =>
              if !dryRun then
                val ok = StructuredMemoryStore.updateProposedCaseStatus(dataRoot, caseId, "approved")
                if !ok then Left(s"更新 proposed_case #$caseId 状态为 approved 失败")
                else
                  Right(ApproveResult(caseId, memoryMdPath.toString, dryRun = false, line, mr.addedCount > 0))
              else
                Right(ApproveResult(caseId, memoryMdPath.toString, dryRun = true, line, mr.addedCount > 0))
            }

  /** 拒绝指定 `proposed_cases` 条目：标记为 `rejected`，绝不写入 `Memory.md`。 */
  def rejectProposedCase(dataRoot: os.Path, caseId: Long): Either[String, Unit] =
    val ok = StructuredMemoryStore.updateProposedCaseStatus(dataRoot, caseId, "rejected")
    if ok then Right(())
    else Left(s"未找到待审 proposed_case #$caseId（可能不存在或已处理）")

end MemoryIndexSeed
