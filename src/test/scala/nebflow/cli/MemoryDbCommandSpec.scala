package nebflow.cli

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.core.memory.StructuredMemoryStore

/**
 * `stand memory-db stats`（账本双库片 1c 的只读体检面）回归钉：
 *   - 注册与离线归类（`stand --help` 里列得出来、网关不在也能用）；
 *   - 空库形态：零读数且**不建库**；
 *   - 有库形态：文本/JSON 两种呈现与 `StructuredMemoryStore.volume` 同源；
 *   - 只读：跑完 stats 库文件字节不变。
 */
class MemoryDbCommandSpec extends FunSuite:

  private def withDataRoot[A](root: os.Path)(test: => A): A =
    val original = nebflow.shared.PathUtil.dataRoot
    nebflow.shared.PathUtil.setDataRoot(root)
    try test
    finally nebflow.shared.PathUtil.setDataRoot(original)

  private def sub = MemoryDbCommand.subcommands.head
  private def runSync(ctx: CliContext): CliResult = sub.run(ctx).unsafeRunSync()

  test("registry and offline classification: `memory-db` is discoverable and needs no gateway") {
    assertEquals(CommandRegistry.get("memory-db").map(_.name), Some("memory-db"))
    assertEquals(sub.name, "stats")
    assert(CliRouter.isOfflineCommand("memory-db"), "stats is a local read-only surface")
    assert(CliRouter.isOfflineCmd(MemoryDbCommand))
  }

  test("empty store: zero readings and the database file is not created") {
    val tmp = os.temp.dir(prefix = "nb-memorydb-empty-")
    try
      withDataRoot(tmp) {
        runSync(CliContext.offline()) match
          case CliResult.Text(lines) =>
            val text = lines.mkString("\n")
            assert(text.contains("bytes: main=0 wal=0 shm=0"), text)
            assert(text.contains("entries: current=0 superseded=0 versions=0"), text)
            assert(text.contains("windows: 0"), text)
          case other => fail(s"expected text result, got $other")
        assert(!os.exists(StructuredMemoryStore.dbPathOf(tmp)), "stats must not create the database")
      }
    finally os.remove.all(tmp)
  }

  test("populated store: text and JSON readings come from the same source, and stats writes nothing") {
    val tmp = os.temp.dir(prefix = "nb-memorydb-populated-")
    try
      StructuredMemoryStore(
        tmp,
        "w-1",
        List(
          StructuredMemoryStore.Entry(
            family = StructuredMemoryStore.Family.Task,
            entityId = "3988",
            aspect = "phase",
            claim = "任务 #3988 进入设计定稿",
            observedAt = 1764568800000L,
            sourceMsgId = "msg-1",
            confidence = 0.9,
            staleAfterDays = 7
          )
        )
      )
      val db = StructuredMemoryStore.dbPathOf(tmp)
      val before = os.read.bytes(db).map(b => f"$b%02x").mkString

      withDataRoot(tmp) {
        runSync(CliContext.offline()) match
          case CliResult.Text(lines) =>
            val text = lines.mkString("\n")
            assert(text.contains("entries: current=1 superseded=0 versions=1"), text)
            assert(
              text.contains(
                "families(current/superseded/versions): decision=0/0/0, preference=0/0/0, project=0/0/0, task=1/0/1"
              ),
              text
            )
          case other => fail(s"expected text result, got $other")
        runSync(CliContext(Map.empty, Nil, json = true, quiet = false, client = None, tmp)) match
          case CliResult.Json(json) =>
            val c = json.hcursor
            assertEquals(c.downField("entries").downField("current").as[Int].toOption, Some(1))
            assertEquals(c.get[String]("dbPath").toOption, Some(db.toString))
            assertEquals(c.downField("families").as[List[io.circe.Json]].map(_.size).toOption, Some(4))
            assertEquals(c.downField("growth24h").downField("versions").as[Int].toOption, Some(1))
          case other => fail(s"expected json result, got $other")
      }
      val after = os.read.bytes(db).map(b => f"$b%02x").mkString
      assertEquals(after, before, "stats must not modify the database bytes")
    finally os.remove.all(tmp)
  }

end MemoryDbCommandSpec
