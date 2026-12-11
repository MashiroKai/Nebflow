package nebflow.agent

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import munit.FunSuite
import nebflow.core.delegate.{DelegateCard, DelegateRegistry}
import nebflow.shared.{ChainLossMember, ChainLossSummary, SubAgentTask}

class ChainLossLedgerSpec extends FunSuite:

  private def withTempStore(f: (os.Path, SubAgentTaskStore) => IO[Unit]): Unit =
    val dir = os.temp.dir(prefix = "chain-loss-ledger-spec-")
    try
      val store = new SubAgentTaskStore(dir)
      f(dir, store).unsafeRunSync()
    finally os.remove.all(dir)

  private def watchdogFailedRow(
    taskId: String,
    parentSessionId: String,
    description: String,
    spawnedAt: Long = 1796561028106L,
    completedAt: Long = 1796561706105L
  ): SubAgentTask =
    SubAgentTask(
      taskId = taskId,
      parentSessionId = parentSessionId,
      agentName = "subagent",
      prompt = "Inspect frontend files",
      description = description,
      status = "failed",
      retryCount = 0,
      spawnedAt = spawnedAt,
      completedAt = Some(completedAt),
      lastError = Some(
        "restarting-barrier stall: no live actor for the in-flight task — watchdog force-terminalized, " +
          "result lost; parent NOT notified (zero-notify by author order 2026-11-06 — sub-agent panel " +
          "shows the state; restore via ManualRevival)"
      ),
      source = "subagent",
      statusAt = Some(completedAt),
      committedRevision = Some(2L),
      toolCallId = Some("call_e811763f87864352"),
      suspectedLostTerminal = Some(true)
    )

  test("pending loss ledger: watchdog-killed subagent is injected once on caller next turn and idempotent afterwards") {
    withTempStore { (dir, store) =>
      val parentId = "delegate-nebflow-fa90c768"
      val failedChild = watchdogFailedRow(
        taskId = "subagent-53a284f2",
        parentSessionId = parentId,
        description = "Locate agent chat panel source and test setup"
      )
      os.write.over(dir / s"$parentId.json", List(failedChild).asJson.noSpaces)

      for
        pendingBefore <- store.findPendingLossTasks(parentId)
        _ = assertEquals(pendingBefore.map(_.taskId), List("subagent-53a284f2"))

        // Compact / ask / tool-result turns must NOT consume the loss ledger
        compactSkip <- ChainLossReminder.consumeForTurn(
          isUserTurn = true,
          isCompactTurn = true,
          isAskTurn = false,
          sessionId = Some(parentId),
          store = store,
          nowMs = 1796561800000L
        )
        _ = assertEquals(compactSkip, None)

        toolRoundSkip <- ChainLossReminder.consumeForTurn(
          isUserTurn = false,
          isCompactTurn = false,
          isAskTurn = false,
          sessionId = Some(parentId),
          store = store,
          nowMs = 1796561801000L
        )
        _ = assertEquals(toolRoundSkip, None)

        // Next real message turn (user input / mail / cron) consumes once
        injected <- ChainLossReminder.consumeForTurn(
          isUserTurn = true,
          isCompactTurn = false,
          isAskTurn = false,
          sessionId = Some(parentId),
          store = store,
          nowMs = 1796561802000L
        )
        _ = assert(injected.isDefined, "Expected chain-loss SystemReminder on caller next turn")
        rem = injected.get
        _ = assertEquals(rem.category, ChainLossReminder.Category)
        _ = assert(rem.render.contains("<system-reminder>"))
        _ = assert(rem.content.contains("subagent-53a284f2"))
        _ = assert(rem.content.contains("Locate agent chat panel source and test setup"))
        _ = assert(rem.content.contains("restarting-barrier stall"))
        _ = assert(rem.content.contains("ManualRevival"))
        _ = assert(rem.content.contains("AgentControl"))

        // Idempotent replay: second turn sees zero pending losses
        secondTurn <- ChainLossReminder.consumeForTurn(
          isUserTurn = true,
          isCompactTurn = false,
          isAskTurn = false,
          sessionId = Some(parentId),
          store = store,
          nowMs = 1796561805000L
        )
        _ = assertEquals(secondTurn, None)
        pendingAfter <- store.findPendingLossTasks(parentId)
        _ = assertEquals(pendingAfter, Nil)
      yield ()
    }
  }

  test("tainted done: delegate completing with failed child records chainLoss while keeping status=completed") {
    withTempStore { (dir, store) =>
      val rootId = "nebflow"
      val delegateId = "delegate-nebflow-c38bccf9"
      val lostChild = watchdogFailedRow(
        taskId = "subagent-2f1759a4",
        parentSessionId = delegateId,
        description = "Audit all corner FABs across CSS files"
      )
      val okChild = SubAgentTask(
        taskId = "subagent-886bd123",
        parentSessionId = delegateId,
        agentName = "subagent",
        prompt = "Recon Canvas FAB CSS",
        description = "Recon Canvas FAB CSS and all FABs across web frontend",
        status = "completed",
        retryCount = 0,
        spawnedAt = 1796635337791L,
        completedAt = Some(1796635704133L),
        lastError = None,
        source = "subagent",
        statusAt = Some(1796635704169L)
      )
      os.write.over(dir / s"$delegateId.json", List(okChild, lostChild).asJson.noSpaces)

      val delegateTask = SubAgentTask(
        taskId = delegateId,
        parentSessionId = rootId,
        agentName = "delegate",
        prompt = "Unify FAB glass",
        description = "Unify FAB glass",
        status = "running",
        retryCount = 0,
        spawnedAt = 1796635300000L,
        completedAt = None,
        lastError = None,
        source = "delegate"
      )
      val rec = DelegateRegistry.Record(
        id = delegateId,
        executor = "nebflow",
        cwd = "D:/stand/stand",
        project = Some("stand"),
        projectBinding = None,
        taskId = Some("4500"),
        parentSessionId = rootId,
        title = "Unify FAB glass",
        createdAt = 1796635300000L
      )

      for
        _ <- store.beginRun(delegateTask, "run-1", rootId, "nebflow")
        completedEither <- store.completeRun(rootId, delegateId, "run-1", "finished")
        completed = completedEither.fold(err => fail(s"completeRun failed: $err"), identity)
        _ = assertEquals(completed.status, "completed")
        _ = assert(completed.chainLoss.isDefined, "Expected chainLoss on tainted completed delegate")
        loss = completed.chainLoss.get
        _ = assertEquals(loss.count, 1)
        _ = assertEquals(loss.members.map(_.taskId), List("subagent-2f1759a4"))
        _ = assert(loss.members.head.lastErrorFirstLine.contains("restarting-barrier stall"))

        receipt = SubAgentTaskStore.formatChainLossReceipt(loss)
        _ = assert(receipt.contains("已完成 · 有损耗"))
        _ = assert(receipt.contains("subagent-2f1759a4"))

        card = DelegateCard.cardJson(rec, Some(completed), liveRunning = false, verdict = None, archived = false)
        _ = assertEquals(card.hcursor.downField("chainLoss").downField("count").as[Int], Right(1))
      yield ()
    }
  }

  test("clean delegate or missing/unreadable child ledger produces None chainLoss and zero diff") {
    withTempStore { (dir, store) =>
      val rootId = "nebflow"
      val cleanDelegateId = "delegate-nebflow-clean01"
      val missingLedgerDelegateId = "delegate-nebflow-missing01"

      val okChild = SubAgentTask(
        taskId = "subagent-89071be3",
        parentSessionId = cleanDelegateId,
        agentName = "subagent",
        prompt = "Recon",
        description = "Recon git-graph",
        status = "completed",
        retryCount = 0,
        spawnedAt = 1796561056592L,
        completedAt = Some(1796561706094L),
        lastError = None,
        source = "subagent"
      )
      os.write.over(dir / s"$cleanDelegateId.json", List(okChild).asJson.noSpaces)
      // Write corrupt JSON for missingLedgerDelegateId to verify fail-soft
      os.write.over(dir / s"$missingLedgerDelegateId.json", "{not-valid-json")

      val cleanTask = SubAgentTask(
        taskId = cleanDelegateId,
        parentSessionId = rootId,
        agentName = "delegate",
        prompt = "Clean",
        description = "Clean",
        status = "running",
        retryCount = 0,
        spawnedAt = 1796561000000L,
        completedAt = None,
        lastError = None,
        source = "delegate"
      )
      val corruptChildTask = cleanTask.copy(taskId = missingLedgerDelegateId, description = "Corrupt child")

      for
        _ <- store.beginRun(cleanTask, "run-c1", rootId, "nebflow")
        c1 <- store.completeRun(rootId, cleanDelegateId, "run-c1", "finished")
        _ = assertEquals(c1.map(_.chainLoss), Right(None))
        _ <- store.beginRun(corruptChildTask, "run-m1", rootId, "nebflow")
        m1 <- store.completeRun(rootId, missingLedgerDelegateId, "run-m1", "finished")
        _ = assertEquals(m1.map(_.chainLoss), Right(None))
      yield ()
    }
  }
end ChainLossLedgerSpec
