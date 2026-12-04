package nebflow.cli

import cats.effect.IO
import io.circe.syntax.*
import nebflow.shared.PathUtil

/**
 * `stand jvm-args` —— 堆上限的只读对账口（宿主保护第一期 · 方案稿 4.1 消费方⑤
 * 的产品内形态）：打印「下一个守护子进程将携带的 JVM 堆参数」。
 *
 * 单点 = [[JvmHeapPlan]]：本命令与 `DaemonSpawn` 拼装吃同一份解析链（env >
 * 配置 jvm.heapMb > jvm.heapPercent > 自动 clamp(12.5%,1,4) GiB），因此这里看到
 * 的就是发行面实际会拼的。输出带取值来源与 OOM 转储水位闸说明（「当前生效值 vs
 * 推荐值」对账的一半 —— 另一半是本进程自身的继承参数，一并打印）。
 *
 * 离线命令（不依赖网关在跑）；不写任何配置 —— 写腿在设置面板 / `stand config set`。
 */
object JvmArgsCommand extends CliCommand:
  def name = "jvm-args"
  def description = "Show the JVM heap arguments the next daemon child will carry"
  def subcommands = List(JvmArgsShow)
  def examples = List("stand jvm-args", "stand jvm-args --json")

  private object JvmArgsShow extends CliSubcommand:
    def name = "show"
    def description = "Print the resolved heap plan (single source: JvmHeapPlan)"
    def params = Nil

    def run(ctx: CliContext): IO[CliResult] =
      IO.blocking {
        val home = PathUtil.dataRoot
        val inherited = DaemonSpawn.filterJvmArgs(DaemonSpawn.currentJvmArgs)
        val explicit = JvmHeapPlan.hasHeapArg(inherited)
        val dumpDir = home / "logs" / "jvm"
        val free = JvmHeapPlan.freeDiskBytes(dumpDir)
        val plan = JvmHeapPlan.resolvePlan(
          sys.env,
          nebflow.shared.Config.readConfigJson(),
          JvmHeapPlan.physicalMemoryMb,
          free
        )
        val dumpDirWithSep = dumpDir.toString + java.io.File.separator
        val pathArgs =
          if plan.heapDumpOnOom then JvmHeapPlan.dumpArgs(dumpDirWithSep)
          else Nil
        val errArgs =
          if JvmHeapPlan.hasErrorFileArg(inherited) then Nil
          else JvmHeapPlan.errorFileArgs(dumpDirWithSep)
        val args = plan.args ++ pathArgs ++ errArgs
        if ctx.json then
          CliResult.Json(
            io.circe.Json.obj(
              "heapMb" -> plan.heapMb.asJson,
              "source" -> plan.source.asJson,
              "exitOnOom" -> plan.exitOnOom.asJson,
              "heapDumpOnOom" -> plan.heapDumpOnOom.asJson,
              "heapDumpGate" -> plan.heapDumpGate.asJson,
              "explicitInherited" -> explicit.asJson,
              "physicalMemoryMb" -> JvmHeapPlan.physicalMemoryMb.asJson,
              "inheritedJvmArgs" -> inherited.asJson,
              "args" -> args.asJson
            )
          )
        else
          val lines = scala.collection.mutable.ListBuffer.empty[String]
          lines += s"heap: ${plan.heapMb} MiB (source: ${plan.source})"
          lines += s"exitOnOom: ${plan.exitOnOom} / heapDumpOnOom: ${plan.heapDumpOnOom} (${plan.heapDumpGate})"
          lines += s"physical memory: ${JvmHeapPlan.physicalMemoryMb.map(mb => s"$mb MiB").getOrElse("unknown")}"
          if explicit then
            lines += "inherited heap args present — automatic plan BYPASSED (explicit -Xmx/-Xms wins):"
            inherited.filter(a => JvmHeapPlan.hasHeapArg(List(a))).foreach(l => lines += s"  $l")
          else
            lines += "next daemon child JVM args:"
            args.foreach(a => lines += s"  $a")
          lines += s"dump/gc dir: $dumpDir"
          CliResult.text(lines.toList*)
      }
  end JvmArgsShow

end JvmArgsCommand
