package nebflow.core.memory

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.cli.{CliContext, CliResult, MemoryDbCommand}
import nebflow.core.memory.StructuredMemoryStore.*
import nebflow.core.tools.MemoryDirectWriteGuard

class MemoryIndexSeedAndGuardSpec extends FunSuite:

  test("Phase 4.1: all 15+4 StarterCases pass MemoryDirectWriteGuard.validateIndex"):
    assertEquals(MemoryIndexSeed.StarterCases.size, 19)
    val content = MemoryIndexSeed.StarterCases.mkString("\n")
    assertEquals(MemoryDirectWriteGuard.validateIndex(content), Right(()))

  test("Phase 4.3: MemoryDirectWriteGuard source lexical whitelist blocks disguised facts and non-whitelisted sources"):
    val badSources = List(
      "- 需要查记忆 → 去翻一下历史",
      "- 作者偏好 → 记住作者喜欢蓝色",
      "- 任务状态 → 任务 #3988 已经完成",
      "- 决策演化 → 昨天决定用双库分离"
    )
    badSources.foreach { line =>
      val res = MemoryDirectWriteGuard.validateIndex(line)
      assert(res.isLeft, s"Expected Left for disguised fact/non-whitelisted source: $line")
    }

    val goodSources = List(
      "- 需要确认画像 → profile-db kai.K1–K5",
      "- 需要追溯裁定 → stand-recall 检索词「裁定」",
      "- 需要查任务状态 → TaskSearch 进行中",
      "- 需要核对分支 → Task get 取 branch/worktree/commit",
      "- 需要查演化链 → StructuredMemorySearch 按 entityId 查",
      "- 需要查原话 → ConversationSearch 关键词",
      "- 需要查活跃任务 → 结构化任务账本（活跃列表）",
      "- 需要查长期结论 → 结构化记忆库（按实体查）",
      "- 需要查原话细节 → 对话历史库（stand recall）",
      "- 需要查文档约定 → 仓内路径 openspec/"
    )
    goodSources.foreach { line =>
      assertEquals(MemoryDirectWriteGuard.validateIndex(line), Right(()), s"Expected Right for: $line")
    }

  test("Phase 4.1: MemoryIndexSeed.initOrMerge is idempotent, preserves custom entries, and supports dryRun"):
    val tmpDir = os.Path(java.nio.file.Files.createTempDirectory("mem-seed-"))
    try
      val indexFile = tmpDir / "Memory.md"
      val customLine = "- 需要查自定义团队规范 → 仓内路径 docs/team-rules.md"
      os.write(indexFile, customLine + "\n")

      // Dry run does not modify file
      val dryRes = MemoryIndexSeed.initOrMerge(indexFile, dryRun = true).fold(fail(_), identity)
      assertEquals(dryRes.dryRun, true)
      assertEquals(dryRes.existingCount, 1)
      assertEquals(dryRes.addedCount, 19)
      assertEquals(os.read(indexFile).trim, customLine)

      // Apply adds 19 starter cases while keeping custom entry untouched
      val applyRes = MemoryIndexSeed.initOrMerge(indexFile, dryRun = false).fold(fail(_), identity)
      assertEquals(applyRes.dryRun, false)
      assertEquals(applyRes.addedCount, 19)
      assertEquals(applyRes.totalCount, 20)
      val lines = os.read(indexFile).linesIterator.filter(_.nonEmpty).toList
      assertEquals(lines.head, customLine)
      assertEquals(lines.size, 20)

      // Re-running is idempotent (0 added)
      val rerunRes = MemoryIndexSeed.initOrMerge(indexFile, dryRun = false).fold(fail(_), identity)
      assertEquals(rerunRes.addedCount, 0)
      assertEquals(rerunRes.skippedCount, 19)
      assertEquals(rerunRes.totalCount, 20)
    finally os.remove.all(tmpDir)

  test("Phase 4.2: proposedCases list / approve / reject lifecycle enforces guard and never silently mutates"):
    val tmpDir = os.Path(java.nio.file.Files.createTempDirectory("mem-proposed-"))
    try
      val indexFile = tmpDir / "Memory.md"
      val now = 1_800_000_000_000L
      val batch = CommitBatch(
        facts = Nil,
        evolutionEvents = Nil,
        unlinkedMentions = Nil,
        proposedCases = List(
          ProposedCaseEntry("需要追溯历史决策演化", "StructuredMemorySearch 按 entityId 查", "补充演化路由"),
          ProposedCaseEntry("需要记住作者偏好", "记住作者喜欢蓝色", "非法来源测试")
        ),
        lastExtractedTs = Some(now)
      )
      StructuredMemoryStore.commitBatch(tmpDir, "wk-prop-1", batch)

      val pending = MemoryIndexSeed.listPendingProposedCases(tmpDir)
      assertEquals(pending.size, 2)
      val validCase = pending.find(_.trigger.contains("决策演化")).get
      val invalidCase = pending.find(_.trigger.contains("作者偏好")).get

      // Invalid case cannot be approved (blocked by MemoryDirectWriteGuard whitelist)
      val badApprove = MemoryIndexSeed.approveProposedCase(tmpDir, indexFile, invalidCase.caseId, dryRun = false)
      assert(badApprove.isLeft)
      assert(!os.exists(indexFile))

      // Rejecting invalid case marks it rejected without touching Memory.md
      assertEquals(MemoryIndexSeed.rejectProposedCase(tmpDir, invalidCase.caseId), Right(()))
      assert(!os.exists(indexFile))

      // Approving valid case writes to Memory.md and marks it approved
      val okApprove =
        MemoryIndexSeed.approveProposedCase(tmpDir, indexFile, validCase.caseId, dryRun = false).fold(fail(_), identity)
      assertEquals(okApprove.addedToIndex, true)
      assert(os.read(indexFile).contains("StructuredMemorySearch 按 entityId 查"))
      assertEquals(MemoryIndexSeed.listPendingProposedCases(tmpDir), Nil)
    finally os.remove.all(tmpDir)

  test("Phase 4 CLI: MemoryDbCommand refuses live dataRoot without --force-live and works on isolated copy"):
    val tmpDir = os.Path(java.nio.file.Files.createTempDirectory("mem-cli-"))
    try
      val indexFile = tmpDir / "Memory.md"
      // Live refusal check (default dataRoot without --force-live and with --apply)
      val liveCtx = CliContext.offline(args = Map("apply" -> "true"))
      val liveRes = MemoryDbCommand.subcommands.find(_.name == "init-index").get.run(liveCtx).unsafeRunSync()
      assert(
        liveRes.isInstanceOf[CliResult.Error],
        s"Expected Error when targeting live Memory.md without --force-live, got $liveRes"
      )

      // Isolated file with --apply succeeds
      val isoCtx = CliContext.offline(args = Map("file" -> indexFile.toString, "apply" -> "true"))
      val isoRes = MemoryDbCommand.subcommands.find(_.name == "init-index").get.run(isoCtx).unsafeRunSync()
      assert(isoRes.isInstanceOf[CliResult.Text])
      assertEquals(os.read(indexFile).linesIterator.filter(_.nonEmpty).size, 19)
    finally os.remove.all(tmpDir)

end MemoryIndexSeedAndGuardSpec
