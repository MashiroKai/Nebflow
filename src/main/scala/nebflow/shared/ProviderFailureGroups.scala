package nebflow.shared

/** A snapshot of active failures; retries never increase the task count. */
object ProviderFailureGroups:
  final case class Task(id: String, detail: String)

  /**
   * 失败族（FallbackExhaustedError 每行前置的 `[family]` 标签，2026-11-21 作者裁定）：
   * 面板文案必须按族呈现——`format` 是「请求/响应形状不合规」（我们的请求与上游契约
   * 不符），不是「服务商不可用」；后者只留给可用性一族（server/network/conn-reset/
   * timeout/overload/provider）。未知标签一律归 `unknown`，沿用可用性文案，不臆测。
   */
  final case class Group(provider: String, family: String, reason: String, taskIds: List[String]):
    def count: Int = taskIds.size

    /**
     * 呈现分组：availability（服务商不可用）/ shape（请求/响应格式不合规）/ config（鉴权·配额·模型）/
     * unattributed（无归因——不臆测「已证服务商宕机」）。
     */
    def presentation: String = family match
      case "format" | "image-capability" => "shape"
      case "auth" | "model" | "quota" => "config"
      // 可证传输中断（provider-unknown-live-regression 批 2026-11-29 作者令「内部工具循环
      // 与传输中断按可证类别区分」）：正文携带**引擎自己写出的**传输层证据（流无输出看门狗
      // 「stream inactive」、JDK chunked 流读错误「READING_LENGTH / transfer encoding」、
      // 连接重置族词面）且无 provider 归因 ⇒ 呈现「传输中断（等待恢复）」——比未归因更
      // 精确，更不宣称「服务商不可用」。词面来源 = fallback.classifyBase 连接重置族 +
      // StreamInactivityTimeout 文案；弱词（timeout / dns / network 单词）不认，防误升。
      case "unknown" if provider == "unknown" && isTransportDetail(reason) => "transport"
      // 无归因（既无已知族标签、正文也无 `provider/model` 形状）⇒ 不宣称「服务商不可用」，
      // 改呈现「未归因 / 等待恢复」（#3343，2026-11-29：120s 无输出且无归因时不得当作
      // 已证服务商宕机；正文带可证传输词面时上一支已优先收走）。
      case "unknown" if provider == "unknown" => "unattributed"
      case _ => "availability"

  private val KnownFamilies: Set[String] =
    Set(
      "quota",
      "overload",
      "auth",
      "model",
      "format",
      "timeout",
      "conn-reset",
      "network",
      "server",
      "empty",
      "provider",
      "image-capability"
    )

  private val attempt = "(?m)^\\s*\\[([^]\\r\\n]+)\\]\\s+([^/\\s]+)/[^: \\r\\n]+:\\s*([^\\r\\n]+)".r

  // ── 可证类别词面（provider-unknown-live-regression 批 2026-11-29）────────────
  // 作者令：「内部工具循环与传输中断按可证类别区分」。两个判据都只认**我们自己的写者**
  // 写得出的正文（机器可证，不猜语义）；shared 层单点，写面（DelegateFreeze.classify）
  // 与读面（本件 snapshot / presentation）消费同一判据。

  /** 可证传输层中断词面（StreamInactivityTimeout 文案 + fallback 连接重置族的可证子集）。 */
  private val TransportMarkers: List[String] =
    List(
      "stream inactive",
      "reading_length",
      "transfer encoding",
      "chunked",
      "invalid chunk",
      "connection reset",
      "econnreset",
      "econnrefused",
      "broken pipe",
      "epipe",
      "socket hang up",
      "connection refused",
      "no route to host",
      "network is unreachable",
      "network is down",
      "unknownhost"
    )

  /** 正文是否携带可证传输层中断证据（纯函数；大小写不敏感）。 */
  def isTransportDetail(detail: String): Boolean =
    val d = Option(detail).getOrElse("").toLowerCase
    TransportMarkers.exists(d.contains)

  /**
   * 内部工具循环词面：LoopGuard 三轴 Freeze/Terminate 判词都以 `loop-detected:` 开头
   * （`core.processor.LoopGuard`），`LoopDetectedError.message` 原样携带它。
   * 「Bash 重复调用 loop-detected」是确定性内部循环，**不是 provider 故障**——
   * 不得进 provider 失败卡（snapshot 剔除），机器判读归 `engine-fault`
   * （DelegateFreeze.classify 同源消费；与 AgentFrozen.delegateFreezeReasonOf
   * 既有不变式「循环检测归 EngineFault」对齐）。
   */
  private val LoopMarkers: List[String] = List("loop-detected:", "loop detected")

  /** 正文是否为可证内部工具循环（纯函数；大小写不敏感）。 */
  def isInternalToolLoop(detail: String): Boolean =
    val d = Option(detail).getOrElse("").toLowerCase
    LoopMarkers.exists(d.contains)
  private val SummaryFamilies = "(?i)families:\\s*([a-z0-9,\\- ]+)".r
  private val requestId = "(?i)(request[_ -]?id\\s*[:=]\\s*)[A-Za-z0-9_-]+".r

  /**
   * 无逐行明细时的 **provider 兜底解析**（provider-notice-card-unify 批 2026-11-23，
   * 作者报障「通知里服务商显示 unknown」）：两条正文形状携带真实 provider id——
   *   - 处置表腿：`[skipped] zhipu/glm-5.3-flash — schedule-window (…)`（CandidateDisposition.render）；
   *   - 时段窗腿：`当前时段（06:00-01:00）全部候选模型受限：UTSC/glm-5.3-flash — …`
   *     （ModelScheduleRestrictedError.getMessage）。
   * 判据 = `providerId/model` 形状（含 `/`，段内无空白），非已知族词表命中即可信；
   * 全未命中 ⇒ 维持 `unknown`（不臆测，既有语义不变）。输入是 sanitize 过的正文
   * （换行已折叠成空格）⇒ 判据不依赖行首锚，`[tried|skipped]` 徽标按标记直接认。
   * 提取面 = **provider 段**（`/` 之前），与逐行明细腿的 `m.group(2)` 同口径。
   */
  private val ProviderRef =
    "(?:\\[(?:tried|skipped)\\]\\s*|受限：|failed:\\s*)([A-Za-z0-9_.-]+)/[A-Za-z0-9_.-]+".r.unanchored

  private def providerFallback(detail: String): String =
    ProviderRef.findFirstMatchIn(detail).map(_.group(1)).getOrElse("unknown")

  def snapshot(tasks: List[Task]): List[Group] =
    val rows = tasks
      // 内部工具循环不是 provider 故障（2026-11-29 作者令）：剔除出失败分组——
      // 面板 items 列表仍完整呈现（可见性不丢，只是不再冒充服务商不可用）。
      .filterNot(t => isInternalToolLoop(t.detail))
      .flatMap { task =>
        val parsed = attempt
          .findAllMatchIn(task.detail)
          .map { m =>
            val family = if KnownFamilies.contains(m.group(1)) then m.group(1) else "unknown"
            val detail = requestId.replaceAllIn(ProviderFailureDetail.sanitize(m.group(3)), "$1[request]")
            (m.group(2), family, s"${m.group(1)}: $detail", task.id)
          }
          .toList
        if parsed.nonEmpty then parsed
        else
          // 无逐行 `[family] provider/model:` 明细时（error-freeze 的 compact 详情只带
          // 「All providers failed (N attempt(s); families: X)」摘要），族仍可从摘要读出——
          // 否则面板一律显示 unknown，族区分文案失效（2026-11-21 复核发现）。
          val detail = ProviderFailureDetail.sanitize(task.detail)
          val family = SummaryFamilies
            .findFirstMatchIn(detail)
            .flatMap(m => m.group(1).split("[,\\s]+").find(KnownFamilies.contains))
            .getOrElse("unknown")
          // provider 兜底（2026-11-23 作者报障）：正文携带 provider/model 形状时用它，
          // 不再恒给 unknown（时段窗受限的「UTSC/glm-5.3-flash」此前就是这样丢的）。
          List((providerFallback(detail), family, detail, task.id))
      }
    rows
      .groupBy { case (provider, family, reason, _) => (provider, family, reason) }
      .toList
      .map { case ((provider, family, reason), items) =>
        Group(provider, family, reason, items.map(_._4).distinct.sorted)
      }
      .sortBy(g => (g.provider, g.family, g.reason))
  end snapshot
end ProviderFailureGroups
