package nebflow.llm

import nebflow.shared.PathUtil

/**
 * 动态工具装载的**可配置开关**（browser-tools-wire-grant 批 2026-12-02）——修
 * 「ExecutionGate 档通告通道在发不出未声明工具名的腿上必然塌缩成占位循环」的断点
 * （2026-12-01 诊断报告 §5 最小修法的配置化）。
 *
 * 三个开关，键都读 `nebflow.json` 的 `dynload.*` 域；**默认全 true（新行为）**；
 * 全置 false = 逐字节回到旧 ExecutionGate 行为（不上 wire + 尾通告 + 旧通告文本）。
 * 热读、无缓存（`PingpongConfig` 同款先例：setConfig 后下个判定生效，无需重启）。
 *
 * == 键名与语义 ==
 *
 *   - `dynload.wireGrant.enabled`（Boolean，默认 true）——**① 静态授予**：
 *     true ⇒ 非 Anthropic-tool-search 白名单腿判 [[ToolLoadMode.StaticWire]]，动态
 *     工具从会话起始（spawn 即带插件的主场景）就以普通形态进请求 `tools` 数组，
 *     前缀从头稳定、模型可发真实 tool_use；false ⇒ 回 [[ToolLoadMode.ExecutionGate]]
 *     （不上 wire + 尾通告的旧行为）。Deferred 白名单腿不受本开关影响。
 *
 *   - `dynload.advertGuard.enabled`（Boolean，默认 true）——**② 通告护栏**：
 *     true ⇒ 尾部通告（仅 wireGrant=false 时还会产出）指令段改为护栏版——只许调用
 *     tools 数组里已声明的工具、不得用占位调用（空 Bash/echo）等待注入、不得宣告
 *     「已注入」；false ⇒ 旧通告文本逐字节不变。wireGrant=true 时通告不产出，
 *     本开关无可见面（护栏文本备而不用）。
 *
 *   - `dynload.legCapabilityGate.enabled`（Boolean，默认 true）——**③ 腿能力闸**：
 *     true ⇒ 不支持按名调用未声明工具的腿（即 ExecutionGate 档 = 非 claude-5 白名单）
 *     **不产通告**（[[DynamicToolLoad.Plan.advertisedTools]] = Nil），装配点日志如实
 *     登记「本腿不可按名调用、工具未装载」——fail-closed，不许静默降级（同
 *     「缺通告 = 装载不可用」既有先例）；false ⇒ 旧行为（照产通告）。
 *     wireGrant=true 时本开关自然满足（StaticWire 档通告恒空）。
 *
 * == 典型组合 ==
 *
 *   · 默认（全 true）：动态工具上 wire、无通告——模型真实可调，前缀会话内稳定。
 *   · 全 false：逐字节旧行为（通告 + 按名调用指令）——回退开关。
 *   · wireGrant=false + legGate=true：工具既不上 wire 也不通告 ⇒ 明确不可用（诚实
 *     状态），模型不会再被诱导进占位循环。
 */
object DynamicToolLoadConfig:

  /** 三个开关的命名快照（装配点一次读盘、单请求内共用；纯值，可测）。 */
  final case class Snapshot(
    wireGrant: Boolean,
    advertGuard: Boolean,
    legCapabilityGate: Boolean
  )

  /** 显式旧行为快照（测试与「回退组合」共用）：等价于全 false 的配置面。 */
  val LegacyOff: Snapshot = Snapshot(wireGrant = false, advertGuard = false, legCapabilityGate = false)

  /** 默认新行为快照（配置缺省/读盘失败时的回落面）。 */
  val DefaultOn: Snapshot = Snapshot(wireGrant = true, advertGuard = true, legCapabilityGate = true)

  /** 同步读盘一次，返回当前开关快照。读盘失败/键缺席 ⇒ 逐键落默认 true。 */
  def snapshot(): Snapshot =
    val raw = readDynloadSection()
    def flag(name: String): Boolean =
      raw.flatMap(_.hcursor.downField(name).downField("enabled").as[Boolean].toOption).getOrElse(true)
    Snapshot(
      wireGrant = flag("wireGrant"),
      advertGuard = flag("advertGuard"),
      legCapabilityGate = flag("legCapabilityGate")
    )

  private def readDynloadSection(): Option[io.circe.Json] =
    try
      val configPath = PathUtil.configJsonReadPath(PathUtil.dataRoot)
      if !os.exists(configPath) then None
      else
        io.circe.parser
          .parse(os.read(configPath))
          .toOption
          .flatMap(_.hcursor.downField("dynload").focus)
    catch case _: Throwable => None

end DynamicToolLoadConfig
