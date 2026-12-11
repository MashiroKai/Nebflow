package nebflow.llm.memory

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.RecallEngine
import nebflow.core.memory.VisibleMessageFilter.MessageEnvelope
import nebflow.core.memory.{MemoryOutputValidator, StructuredMemoryStore, VisibleMessageFilter}
import nebflow.core.tools.{MemoryCommitTool, MemoryLookupTool}
import nebflow.llm.kernel.{KernelCallSites, LlmKernel}
import nebflow.llm.{CacheBreakpoints, ProviderRegistry}
import nebflow.shared.*
import org.sqlite.SQLiteConfig

import java.sql.DriverManager

import scala.concurrent.duration.*

/**
 * 阶段二压缩边界小 LLM 提炼管线（设计件 §2.5「先翻记忆，再改写与补充」+ 审核意见 7/8/9）。
 *
 * 特性：
 *   1. 输入经 `VisibleMessageFilter` 硬过滤（仅 `user` + `<report>` 块 + 凭据脱敏 + 只读信封）。
 *   2. 窗口级幂等键 `windowKey`，已提交窗口直接跳过。
 *   3. 工具循环：最多 3 轮 `MemoryLookup` 回灌旧条目 + 1 次 `MemoryCommit`（Gate ① 失败最多重试 1 次）。
 *   4. Fail-closed：校验不通过写 `extraction-failures.jsonl` 留痕；小 LLM 异常或超时静默降级，绝不阻断主会话压缩。
 */
object SmallLlmMemoryExtractor:

  private val logger = NebflowLogger.forName("nebflow.llm.memory.extractor")
  val MaxLookupRounds: Int = 3
  val MaxCommitRetries: Int = 1
  val DefaultTimeout: FiniteDuration = 30.seconds

  final case class SmallLlmTurnResult(text: String, toolCalls: List[ToolCall])
  type SmallLlmTurn = (List[Message], List[ToolDefinition]) => IO[SmallLlmTurnResult]

  val LookupToolDef: ToolDefinition = ToolDefinition(
    name = MemoryLookupTool.ToolName,
    description =
      "Read-only lookup of existing structured memory facts, evolution events, and task ledger snapshots. Call up to 3 rounds before MemoryCommit.",
    inputSchema = MemoryLookupTool.InputSchema
  )

  val CommitToolDef: ToolDefinition = ToolDefinition(
    name = MemoryCommitTool.ToolName,
    description = "Submit validated structured memory facts, evolutionEvents, unlinkedMentions, and proposedCases.",
    inputSchema = MemoryCommitTool.InputSchema
  )

  def fromRegistry(
    registry: ProviderRegistry,
    sessionId: Option[String],
    agentId: Option[String]
  ): SmallLlmTurn = (msgs, tools) =>
    val call = LlmKernel.KernelCall(
      site = KernelCallSites.ColdPreCompact,
      systemPrefix = LlmKernel.SystemPrefix.Absent(KernelCallSites.ColdPreCompactAbsence),
      messages = msgs,
      source = LlmKernel.CandidateSource.SmallLlmModel,
      tools = Some(tools),
      sessionId = sessionId,
      agentId = agentId,
      maxTokensOverride = Some(2048),
      meterKind = LlmKernel.MeterKind.Probe,
      cacheBreakpoints = CacheBreakpoints.StablePrefix
    )
    LlmKernel.stream(registry, call).flatMap { stream =>
      stream.compile.toList.map { chunks =>
        val textBuf = new StringBuilder
        val callsBuf = scala.collection.mutable.ListBuffer.empty[ToolCall]
        chunks.foreach {
          case StreamChunk.TextDelta(d) => textBuf.append(d)
          case StreamChunk.ToolCallChunk(tc) => callsBuf += tc
          case _ => ()
        }
        SmallLlmTurnResult(textBuf.toString, callsBuf.toList)
      }
    }

  def extract(
    dataRoot: os.Path,
    messages: List[Message],
    sessionId: Option[String],
    llmTurn: SmallLlmTurn,
    taskExists: String => Boolean = MemoryCommitTool.defaultTaskExists,
    ledgerLookup: String => Option[MemoryLookupTool.TaskSnapshot] = MemoryLookupTool.defaultLedgerLookup,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Unit] =
    val envelopes = VisibleMessageFilter.filter(messages, sessionId)
    extractEnvelopes(dataRoot, envelopes, sessionId, llmTurn, taskExists, ledgerLookup, timeout)

  def extractEnvelopes(
    dataRoot: os.Path,
    envelopes: List[MessageEnvelope],
    sessionId: Option[String],
    llmTurn: SmallLlmTurn,
    taskExists: String => Boolean = MemoryCommitTool.defaultTaskExists,
    ledgerLookup: String => Option[MemoryLookupTool.TaskSnapshot] = MemoryLookupTool.defaultLedgerLookup,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Unit] =
    if envelopes.isEmpty then IO.unit
    else
      val windowKey = VisibleMessageFilter.computeWindowKey(sessionId, envelopes)
      val alreadyDone = scala.util.Try(StructuredMemoryStore.windowExists(dataRoot, windowKey)).getOrElse(false)
      if alreadyDone then IO.unit
      else
        val runIO = runLoop(
          dataRoot = dataRoot,
          windowKey = windowKey,
          sessionId = sessionId,
          envelopes = envelopes,
          llmTurn = llmTurn,
          taskExists = taskExists,
          ledgerLookup = ledgerLookup
        )
        // 四缺口·③（2026-12-10 作者令）：每次真实提炼尝试都落心跳（attempt/success/
        // failure 各一行）——「上线≠在跑」的可观测面；零心跳 = 管线从未触发。
        IO { StructuredMemoryStore.recordHeartbeat(dataRoot, "attempt") } *> runIO
          .flatMap(_ => IO(StructuredMemoryStore.recordHeartbeat(dataRoot, "success")))
          .timeoutTo(
            timeout,
            IO {
              logger.warnSync(s"[memory-extract] timed out after $timeout for window=$windowKey; degrading silently")
              StructuredMemoryStore.recordHeartbeat(dataRoot, "failure", Some("timeout"))
              scala.util.Try(
                MemoryOutputValidator.recordFailure(
                  dataRoot,
                  windowKey,
                  sessionId,
                  "timeout",
                  List(s"small-LLM extraction timed out after $timeout")
                )
              )
              ()
            }
          )
          .handleErrorWith { e =>
            IO {
              logger.warnSync(s"[memory-extract] failed for window=$windowKey: ${e.getMessage}; degrading silently")
              StructuredMemoryStore.recordHeartbeat(dataRoot, "failure", Some("llm_error"))
              scala.util.Try(
                MemoryOutputValidator.recordFailure(
                  dataRoot,
                  windowKey,
                  sessionId,
                  "llm_error",
                  List(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
                )
              )
              ()
            }
          }

  /** 重启自愈 / 片 1d 增量回填：扫描 `memory.db` 中水位线之后尚未提炼的消息窗口并补跑。 */
  def recoverUnextractedFromRecall(
    dataRoot: os.Path,
    llmTurn: SmallLlmTurn,
    sessionFilter: Option[String] = None,
    batchSize: Int = 40,
    taskExists: String => Boolean = MemoryCommitTool.defaultTaskExists,
    ledgerLookup: String => Option[MemoryLookupTool.TaskSnapshot] = MemoryLookupTool.defaultLedgerLookup,
    timeout: FiniteDuration = DefaultTimeout
  ): IO[Int] =
    val recallDb = RecallEngine.dbPathOf(dataRoot)
    if !os.isFile(recallDb) then IO.pure(0)
    else
      IO.defer {
        val lastTs =
          scala.util.Try(StructuredMemoryStore.lastWatermark(dataRoot).map(_._1)).toOption.flatten.getOrElse(0L)
        val rows = readRecallRowsAfter(recallDb, lastTs, sessionFilter)
        val bySession = rows.groupBy(_._2).toList
        var windowsProcessed = 0
        val tasks = bySession.flatMap { (sid, sRows) =>
          sRows.grouped(batchSize.max(1)).toList.map { chunk =>
            val envelopes = VisibleMessageFilter.filterFromRecallRows(chunk)
            if envelopes.isEmpty then IO.unit
            else
              val wk = VisibleMessageFilter.computeWindowKey(Some(sid), envelopes)
              val exists = scala.util.Try(StructuredMemoryStore.windowExists(dataRoot, wk)).getOrElse(false)
              if exists then IO.unit
              else
                windowsProcessed += 1
                extractEnvelopes(dataRoot, envelopes, Some(sid), llmTurn, taskExists, ledgerLookup, timeout)
          }
        }
        import cats.syntax.traverse.*
        tasks.sequence_.as(windowsProcessed)
      }

  private def readRecallRowsAfter(
    recallDb: os.Path,
    afterTs: Long,
    sessionFilter: Option[String]
  ): List[(Long, String, Long, String, String)] =
    val cfg = new SQLiteConfig()
    cfg.setReadOnly(true)
    val conn = DriverManager.getConnection("jdbc:sqlite:" + recallDb.toString, cfg.toProperties)
    try
      val sql = sessionFilter match
        case Some(_) =>
          "SELECT id, session_id, ts, role, text FROM messages WHERE ts > ? AND session_id = ? ORDER BY ts ASC, id ASC LIMIT 500"
        case None =>
          "SELECT id, session_id, ts, role, text FROM messages WHERE ts > ? ORDER BY ts ASC, id ASC LIMIT 500"
      val ps = conn.prepareStatement(sql)
      try
        ps.setLong(1, afterTs)
        sessionFilter.foreach(sid => ps.setString(2, sid))
        val rs = ps.executeQuery()
        val buf = List.newBuilder[(Long, String, Long, String, String)]
        try
          while rs.next() do buf += ((rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5)))
        finally rs.close()
        buf.result()
      finally ps.close()
    finally conn.close()

  private def runLoop(
    dataRoot: os.Path,
    windowKey: String,
    sessionId: Option[String],
    envelopes: List[MessageEnvelope],
    llmTurn: SmallLlmTurn,
    taskExists: String => Boolean,
    ledgerLookup: String => Option[MemoryLookupTool.TaskSnapshot]
  ): IO[Unit] =
    val tools = List(LookupToolDef, CommitToolDef)
    val initialPrompt = buildPrompt(envelopes)
    val initialMsgs = List(Message(MessageRole.User, Left(initialPrompt)))

    def step(
      conv: List[Message],
      lookupRounds: Int,
      commitRetries: Int,
      reinjectedIds: Set[Long],
      reinjectedClaims: Map[Long, String]
    ): IO[Unit] =
      llmTurn(conv, tools).flatMap { turn =>
        if turn.toolCalls.isEmpty then
          IO {
            MemoryOutputValidator.recordFailure(
              dataRoot,
              windowKey,
              sessionId,
              "no_commit_tool_call",
              List("small LLM finished without calling MemoryCommit"),
              Some(turn.text)
            )
          }
        else
          val assistantBlocks =
            (if turn.text.nonEmpty then List(ContentBlock.Text(turn.text)) else Nil) ++
              turn.toolCalls.map(tc => ContentBlock.ToolUse(tc.id, tc.name, tc.input))
          val assistantMsg = Message(MessageRole.Assistant, Right(assistantBlocks))

          val commitCallOpt = turn.toolCalls.find(_.name == MemoryCommitTool.ToolName)
          commitCallOpt match
            case Some(commitCall) =>
              MemoryCommitTool.execute(
                dataRoot = dataRoot,
                windowKey = windowKey,
                sessionId = sessionId,
                input = commitCall.input,
                envelopes = envelopes,
                reinjectedFactIds = reinjectedIds,
                reinjectedFactClaims = reinjectedClaims,
                taskExists = taskExists
              ) match
                case Right(_) => IO.unit
                case Left(sf) if commitRetries < MaxCommitRetries =>
                  val errText =
                    s"Schema validation failed (Gate 1): ${sf.errors.mkString("; ")}. Fix and call MemoryCommit again."
                  val resultBlocks = turn.toolCalls.map { tc =>
                    ContentBlock.ToolResult(tc.id, errText, isError = Some(true))
                  }
                  step(
                    conv :+ assistantMsg :+ Message(MessageRole.User, Right(resultBlocks)),
                    lookupRounds,
                    commitRetries + 1,
                    reinjectedIds,
                    reinjectedClaims
                  )
                case Left(sf) =>
                  IO {
                    MemoryOutputValidator.recordFailure(
                      dataRoot,
                      windowKey,
                      sessionId,
                      "schema_retry_exhausted",
                      sf.errors,
                      Some(commitCall.input.asJson.noSpaces)
                    )
                  }

            case None =>
              var nextIds = reinjectedIds
              var nextClaims = reinjectedClaims
              var usedLookup = false
              val resultBlocks = turn.toolCalls.map { tc =>
                if tc.name == MemoryLookupTool.ToolName then
                  if lookupRounds >= MaxLookupRounds then
                    ContentBlock.ToolResult(
                      tc.id,
                      s"MemoryLookup round limit ($MaxLookupRounds) reached. Please call MemoryCommit now.",
                      isError = Some(true)
                    )
                  else
                    usedLookup = true
                    MemoryLookupTool.execute(dataRoot, tc.input, ledgerLookup) match
                      case Right(out) =>
                        nextIds = nextIds ++ out.reinjectedFactIds
                        nextClaims = nextClaims ++ out.reinjectedFactClaims
                        ContentBlock.ToolResult(tc.id, out.jsonText, isError = Some(false))
                      case Left(err) =>
                        ContentBlock.ToolResult(tc.id, err, isError = Some(true))
                else ContentBlock.ToolResult(tc.id, s"Unknown tool: ${tc.name}", isError = Some(true))
              }
              val nextLookupRounds = if usedLookup then lookupRounds + 1 else lookupRounds
              step(
                conv :+ assistantMsg :+ Message(MessageRole.User, Right(resultBlocks)),
                nextLookupRounds,
                commitRetries,
                nextIds,
                nextClaims
              )
      }

    step(initialMsgs, lookupRounds = 0, commitRetries = 0, reinjectedIds = Set.empty, reinjectedClaims = Map.empty)

  private def buildPrompt(envelopes: List[MessageEnvelope]): String =
    val items = envelopes.map { e =>
      JsonObject(
        "sourceMsgId" -> e.sourceMsgId.asJson,
        "sessionId" -> e.sessionId.asJson,
        "role" -> e.role.asJson,
        "ts" -> e.ts.asJson,
        "text" -> e.text.asJson
      ).asJson
    }
    s"""You are a structured memory extractor running at a compaction boundary.
       |Read ONLY the filtered user messages and assistant <report> blocks below.
       |Workflow:
       |1. First extract clues (taskIds, project names, decision keywords) and call `MemoryLookup` (up to $MaxLookupRounds rounds) to inspect existing facts and avoid duplicates.
       |2. Then call `MemoryCommit` ONCE with:
       |   - `facts`: self-contained claims with `sourceMsgId` from the input envelopes, `relation` (`new` | `confirms` | `supersedes` | `refines`), and `targetFactId` (must come from `MemoryLookup` when relation != `new`).
       |   - `evolutionEvents`: only when state changed (`phase_change` | `decision_made` | `blocker_cleared`).
       |   - `unlinkedMentions`: work-related mentions without a clear task/entity ID.
       |   - `proposedCases`: optional `Memory.md` routing suggestions (never write facts or Soul.md/User.md).
       |   Empty arrays are valid and expected when nothing durable is present.
       |
       |Input envelopes:
       |${Json.fromValues(items).spaces2}""".stripMargin

end SmallLlmMemoryExtractor
