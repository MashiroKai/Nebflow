package nebflow.cli

import cats.effect.IO
import nebflow.shared.PathUtil

/**
 * `stand memory-db` —— 结构化记忆库（`<dataRoot>/structured-memory/structured-memory.db`）
 * 的**只读**体检面（账本双库片 1c）。
 *
 * 形态：标准 CliCommand 单点（注册于 CommandRegistry、离线归类于
 * CliRouter.OfflineCommands、帮助渲染走 CliParam 通用机制），与 `stand recall`
 * 同款「进程内 SQLite、零外部脚本」纪律。读数口径与
 * [[nebflow.core.memory.StructuredMemoryStore.volume]] 同源——这里只换呈现形态，
 * 不重算、不猜。
 *
 * **本命令没有任何写面**：`stats` 只调只读 API（库文件不存在时返回全零读数，
 * 连库都不建）；写仍只有 `StructuredMemoryStore.apply` 一个入口。
 */
object MemoryDbCommand extends CliCommand:

  def name = "memory-db"
  def description = "结构化记忆库（structured-memory.db）只读读数：字节数 / 条目数 / 每族条目 / 24h 增量"
  def subcommands = List(Stats)

  def examples = List(
    "stand memory-db stats",
    "stand memory-db --json stats"
  )

  private object Stats extends CliSubcommand:
    def name = "stats"
    def description = "体积与条目读数（只读；库不存在时为零，不建库）"

    def params = Nil

    def run(ctx: CliContext): IO[CliResult] = IO.blocking {
      val v = nebflow.core.memory.StructuredMemoryStore.volume(PathUtil.dataRoot)
      if ctx.json then CliResult.Json(nebflow.core.memory.StructuredMemoryStore.volumeJson(v))
      else CliResult.Text(nebflow.core.memory.StructuredMemoryStore.renderVolume(v).linesIterator.toList)
    }

end MemoryDbCommand
