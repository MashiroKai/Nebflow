package nebflow.core.plugin

import nebflow.shared.{NebflowLogger, PathUtil}

import java.util.concurrent.ConcurrentHashMap
import io.circe.syntax.*
import io.circe.Json

/**
 * 动态插件加载**观测面**（dynload-layer2 批阶段 1，作者 02:22「两层」令 + 08:27
 * 「插件为单位」裁定）——纯观测，零 wire 行为变化（独立分支可独立合入）。
 *
 * == 记什么（改令第 6 条，插件粒度） ==
 *   - `observed-mounts`：该会话装配面（buildToolPlan partition 判据）观测到的插件
 *     挂载 serverId 集（spawn 侧授予 + 未来第二层挂载账本同面记录）——**集合变化才落
 *     一条**（每腿重复装配零噪声）；
 *   - `dynamic-tool-call`：模型对动态面工具（plugin MCP 前缀 / 插件引擎动词）的
 *     真实 tool_use——每调用一条（动态工具调用本身低频）；
 *   - 阶段 2 增补的 `query` / `mount-request` / `mount-approved` / `mount-denied`
 *     事件走同一出口（本文件预先只定义出口与前三类；查询/装载事件由阶段 2 的
 *     REST 端点落）。
 *
 * == 落哪里 ==
 *   - append-only `<dataRoot>/logs/dynload-events.jsonl`（与 plugin-dispatch.jsonl
 *     审计同目录同形态——append-only、grep 友好、一行一事件）；
 *   - `nebflow.agent.toolload` 日志通道同步一行（与 legGate WARN / 装载点日志同
 *     通道——会话详情侧可按 logger 名过滤）。
 *
 * == 纪律 ==
 *   - **best-effort**：任何 IO 失败只告警，绝不打断装配腿 / 工具执行腿（与
 *     PluginDispatchPolicy.audit 同款兜底纪律）；
 *   - **零行为**：本文件不读开关、不判权限、不改变任何 wire / 授权判定——它只
 *     记录别处已经做出的决定。
 */
object DynLoadObservation:

  private val logger = NebflowLogger.forName("nebflow.agent.toolload")

  /** 每会话最近一次观测到的 serverId 集签名（变化才落 `observed-mounts` 事件）。 */
  private val lastMountsSignature = new ConcurrentHashMap[String, String]()

  /**
   * 每会话最近一次观测到的 serverId 集（**可查询面**——第二层 available 查询的
   * spawn 侧基线：`本会话已挂载 = 观测基线 ∪ 第二层账本`。会话首腿装配前为空——
   * 模型不可能在首腿前发起查询，空集只对无会话查询可见，无害）。
   */
  private val lastMountsById = new ConcurrentHashMap[String, Set[String]]()

  /** 读面：该会话最近装配观测到的 serverId 集（无记录 = 空集）。 */
  def lastObservedServerIds(sessionId: String): Set[String] =
    Option(lastMountsById.get(sessionId)).getOrElse(Set.empty)

  /** 事件种类（阶段 1 落前三类；阶段 2 的 query/mount-* 事件复用本出口）。 */
  val ObservedMounts = "observed-mounts"
  val DynamicToolCall = "dynamic-tool-call"
  val Query = "query"
  val MountRequest = "mount-request"
  val MountApproved = "mount-approved"
  val MountDenied = "mount-denied"

  /**
   * 动态面工具判据（纯函数）：plugin MCP 前缀（`mcp__plugin_<p>_<s>__*`）或插件
   * 引擎动词（browser-use 九动词 / computer-use 六动词——[[PluginRegistry.EngineToolWhitelist]]）。
   * builtin 白名单授予件（WebSearch 等）不算：它们同时是基础面工具，调用级不可区分。
   */
  def isDynamicFaceTool(name: String): Boolean =
    name.startsWith("mcp__plugin_") || PluginRegistry.EngineToolWhitelist.contains(name)

  /**
   * 落一条观测事件（append-only jsonl + toolload 日志行）。同步、best-effort：
   * 任何失败降级为 logger 告警，绝不抛出（装配腿 / 工具腿的调用点不做错误处理）。
   */
  def event(kind: String, sessionId: String, detail: Map[String, String]): Unit =
    val line = Json
      .obj(
        "ts" -> System.currentTimeMillis().asJson,
        "event" -> Json.fromString(kind),
        "sessionId" -> Json.fromString(sessionId)
      )
      .deepMerge(Json.fromJsonObject(io.circe.JsonObject.fromIterable(detail.toList.map { case (k, v) =>
        k -> Json.fromString(v)
      })))
      .noSpaces
    logger.infoSync(s"dynload-observe [$kind] session=$sessionId ${detail.map((k, v) => s"$k=$v").mkString(" ")}")
    try
      os.write.append(
        PathUtil.dataRoot / "logs" / "dynload-events.jsonl",
        line + "\n",
        createFolders = true
      )
    catch case e: Throwable => logger.warnSync(s"dynload observation append failed: ${e.getMessage}")

  /**
   * 会话插件挂载基线观测（buildToolPlan 每腿调用）：serverId 集变化才落
   * `observed-mounts` 事件（键序固定的签名判重——每腿重复装配零噪声）。
   */
  def observeSessionMounts(sessionId: String, serverIds: List[String]): Unit =
    val distinct = serverIds.distinct
    val signature = distinct.sorted.mkString(",")
    lastMountsById.put(sessionId, distinct.toSet)
    val prev = lastMountsSignature.putIfAbsent(sessionId, signature)
    if prev == null then
      if distinct.nonEmpty then
        event(ObservedMounts, sessionId, Map("serverIds" -> signature, "count" -> distinct.size.toString))
    else if prev != signature then
      lastMountsSignature.put(sessionId, signature)
      event(
        ObservedMounts,
        sessionId,
        Map(
          "serverIds" -> signature,
          "count" -> distinct.size.toString,
          "previous" -> prev
        )
      )

  /** 动态面工具真实调用观测（工具执行腿；每调用一条，`isDynamicFaceTool` 判据在调用点）。 */
  def observeDynamicToolCall(sessionId: String, toolName: String, ok: Boolean): Unit =
    event(DynamicToolCall, sessionId, Map("tool" -> toolName, "ok" -> ok.toString))

  /** 测试缝：清空进程内判重记忆（落盘文件不动）。 */
  private[plugin] def resetForSpec(): Unit =
    lastMountsSignature.clear()
    lastMountsById.clear()

end DynLoadObservation
