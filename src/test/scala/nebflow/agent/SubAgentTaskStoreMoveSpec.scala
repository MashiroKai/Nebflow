package nebflow.agent

import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.FunSuite
import nebflow.shared.*

/**
 * bg-lifecycle 批 F1（spawn failed 根因 · 台账原子写竞态）：**改名／写盘验证**。
 *
 *  只读核实（icacls，2026-12-02，evidence/command.json probe-1143/1146）：
 *  `D:\stand-data\subagent-tasks` 与台账文件均为继承 admin `(F)` 全控、无 owner-only
 *  受限 ACE 形，且 [[SubAgentTaskStore]] 写盘不走 CredentialFileAcl 受限写
 *  （createTempFile → writeString → force → moveAtomicWithRetry）⇒ cfgwrite 批
 *  （582998fab「owner-only ACE 加 DELETE 位」）在本路径**无移植对象**。审计锚
 *  （report.md:191）里三次 spawn failed 的错误根是 `C:\Users\admin\.stand\subagent-tasks`
 *  （双根写入者，F2 已划掉）——本 spec 钉住仓库侧可证的两面：
 *
 *   - R1 写盘/改名面：真实 FS 上 beginRun/completeRun 两轮全链写（temp+force+原子
 *     move），目标文件原子翻新、零 `.task-*.tmp` 残留；
 *   - R2 重试面（Windows 真实 FS；POSIX 上打开中的读者不挡 rename，显式跳过）：
 *     目标被一个无 share-delete 的读者把住时 rename 被拒（AccessDeniedException，
 *     50/150/450ms 预算耗尽后按设计原样重抛、**绝不退化为非原子覆盖**），读者释放
 *     后**同一枚** tmp 改名成功、零残留——审计 §6 那族失败的可复现最小形。
 */
class SubAgentTaskStoreMoveSpec extends FunSuite:

  private val Tid = "delegate-move0001"
  private val Parent = "move-parent"

  private def newStore(): SubAgentTaskStore =
    new SubAgentTaskStore(os.temp.dir() / "subagent-tasks")

  private def runningRow(at: Long): SubAgentTask =
    SubAgentTask(
      taskId = Tid,
      parentSessionId = Parent,
      agentName = "Executor",
      prompt = "seed brief",
      description = "seed task",
      status = "running",
      retryCount = 0,
      spawnedAt = at,
      completedAt = None,
      lastError = None,
      source = "delegate"
    )

  private def tmpResidue(dir: os.Path): Vector[os.Path] =
    os.list(dir).filter(_.last.startsWith(".task-")).toVector

  private val IsWindows: Boolean = sys.props("os.name").toLowerCase.contains("windows")

  test("R1 two full write cycles land atomically with zero tmp residue"):
    val store = newStore()
    val dir = store.baseDir
    val now = System.currentTimeMillis()

    val started = store
      .beginRun(runningRow(now), "run-1", "move-root", nebflow.core.executor.ExecutorRegistry.DefaultId)
      .unsafeRunSync()
    assert(started.isRight, s"beginRun rejected: ${started.swap.getOrElse("")}")
    val target = dir / s"$Parent.json"
    assert(os.exists(target), "ledger file must exist after first write")
    assert(tmpResidue(dir).isEmpty, s"tmp residue after cycle 1: ${tmpResidue(dir).map(_.last)}")
    assert(store.findByTaskId(Tid).unsafeRunSync().isDefined, "row must be readable back from the moved file")

    val done = store
      .completeRun(Parent, Tid, "run-1", "interrupted", reason = Some("spec-rename-face"), notifyParent = false)
      .unsafeRunSync()
    assert(done.isRight, s"completeRun rejected: ${done.swap.getOrElse("")}")
    assert(tmpResidue(dir).isEmpty, s"tmp residue after cycle 2: ${tmpResidue(dir).map(_.last)}")
    // interrupted ⇒ pending-recovery（store 单点投影），读回验证 rename 后内容可用。
    assert(
      store.findByTaskId(Tid).unsafeRunSync().exists(_.status == "pending-recovery"),
      "row must read back with the projected status after the second rename"
    )

  test("R2 rename is denied while a no-share-delete reader holds the target, and the same tmp lands after release"):
    assume(
      IsWindows,
      "Windows-only: an open reader (no FILE_SHARE_DELETE) denies Files.move(REPLACE_EXISTING); POSIX rename succeeds with open readers"
    )
    val store = newStore()
    val dir = store.baseDir
    val target = dir / s"$Parent.json"
    os.makeDir.all(dir)
    os.write.over(target, "[]")
    val tmp = java.nio.file.Files.createTempFile(dir.toNIO, ".task-", ".tmp")
    java.nio.file.Files.writeString(tmp, """[{"moved":true}]""")

    val channel = java.nio.channels.FileChannel.open(target.toNIO, java.nio.file.StandardOpenOption.READ)
    val denied =
      try
        // 读者把住目标（Windows FileChannel 读开不带 share-delete）⇒ 三连退避
        // （50/150/450ms）耗尽后按设计原样重抛——绝不退化成非原子覆盖。
        intercept[java.nio.file.AccessDeniedException] {
          SubAgentTaskStore.moveAtomicWithRetry(tmp, target.toNIO)
        }
        true
      catch case _: munit.FailException => false // POSIX 语义（读者不挡）⇒ 本钉前提不成立
      finally channel.close()
    assert(denied, "expected AccessDeniedException while the reader holds the target")

    // 读者释放后：**同一枚** tmp 改名成功、零残留、目标内容即 tmp 内容。
    SubAgentTaskStore.moveAtomicWithRetry(tmp, target.toNIO)
    assert(!java.nio.file.Files.exists(tmp), "tmp must be gone after the rename lands")
    assert(os.read(target).contains("\"moved\""), "target must carry the moved content")

end SubAgentTaskStoreMoveSpec
