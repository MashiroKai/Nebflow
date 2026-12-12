package nebflow.core.ask

import cats.effect.IO
import cats.syntax.all.*

/* ═══════════════════════════════════════════════════════════════════════════
 * Canvas 文件 ask mode · 上下文组装（机制稿 §3，实施批 2026-10-28）
 *
 * 组装管线（§3.2）：`文件全文（截断上限 = 单路预算）→ 图谱邻接段（1-2 跳，去重）
 * → 记忆检索 top-N 命中（含 ±1 邻句）→ 系统提示（身份章 §6）`，四段拼接为一次性
 * 系统上下文块；每路带来源标签（文件/图谱/记忆）。
 *
 * 三路检索源经 [[AskContextSources]] 端口注入——core 只认端口，活体实现
 * （os 读盘 + WikiService graph + stand-recall CLI）在 gateway 装配层
 * （AskGateway.liveSources），spec 注入假源穷举拼装/预算/去重。
 * ═══════════════════════════════════════════════════════════════════════════ */

/** 单路预算（机制稿 §3.2「截断上限 = 单路预算」）。 */
object AskBudgets:
  /** 文件全文入上下文上限（chars）。超出截断 + 标注。 */
  val FileMaxChars: Int = 16000

  /** 图谱邻接段条数上限（1-2 跳去重后）。 */
  val NeighborMax: Int = 6

  /** 记忆检索命中上限（top-N）。 */
  val RecallMax: Int = 5

  /** 单邻段摘要上限（chars）。 */
  val NeighborSnippetMax: Int = 600

  /** 单条记忆命中摘录上限（chars）。 */
  val RecallExcerptMax: Int = 600
end AskBudgets

/** 文档图谱邻接（1-2 跳，去重）。 */
final case class AskNeighbor(title: String, rel: String, snippet: String)

/** 记忆检索命中（主会话历史的建库检索，±1 邻句由 CLI --context 承担）。 */
final case class AskRecallHit(session: String, ts: String, excerpt: String)

/** 三路检索源端口（活体实现在 gateway 装配层；spec 注入假源）。 */
trait AskContextSources:
  /** 文件 stat 读数（触发源②：文件版本变化 = mtime+size，§3.3）。缺文件 = None。 */
  def fileStat(absPath: String): IO[Option[(Long, Long)]]

  def remoteFileStat(device: String, path: String): IO[Option[(Long, Long)]] = IO.pure(None)

  def remoteFileText(device: String, path: String): IO[Option[(String, Long, Long)]] = IO.pure(None)

  /** 文件全文 + (mtime, size)（版本化读数，§3.1 检索源①）。缺文件 = None。 */
  def fileText(absPath: String): IO[Option[(String, Long, Long)]]

  /** 文档图谱邻接（§3.1 检索源③，1-2 跳去重）。 */
  def graphNeighbors(absPath: String): IO[List[AskNeighbor]]

  /** 记忆检索命中（§3.1 检索源②）。 */
  def recallHits(query: String): IO[List[AskRecallHit]]

  /** 触发源读数：记忆库增量（§3.3 触发源①）。 */
  def recallDbMtime: IO[Long]

  /** 触发源读数：图谱版本（§3.3 触发源③；任意可比较串）。 */
  def graphVersion: IO[String]
end AskContextSources

/** 组装产物：上下文块（进 system prompt）+ 来源标签面 + 指纹读数。 */
final case class AssembledAskContext(
  block: String,
  sources: List[String],
  fingerprint: AskFingerprint
)

/**
 * ask 会话的项目身份（作者 2026-12-12 裁定②）：文档归属哪个项目、该项目绑定了哪些
 * Bot（名字 / id / 一句 intro）。**只读快照**，组装时解析一次（每会话一条）。
 */
final case class AskBoundBot(id: String, name: String, intro: String)

final case class AskProjectIdentity(projectName: String, boundBots: List[AskBoundBot])

object AskContextAssembler:

  /**
   * 组装一次上下文块。任一路失败 = 该路空过（best-effort 三路，单路故障不毒化
   * 问答——fail-open 语义与样张 ghost 行「上下文 = 三路」的自描述一致，缺路时
   * 来源标签如实缺）。
   */
  def assemble(
    sources: AskContextSources,
    absPath: String,
    fileName: String,
    now: Long,
    device: Option[String] = None
  ): IO[AssembledAskContext] =
    val fileLeg = device match
      case Some(d) => sources.remoteFileText(d, absPath).attempt.map(_.toOption.flatten)
      case None => sources.fileText(absPath).attempt.map(_.toOption.flatten)
    val graphLeg =
      if device.nonEmpty then IO.pure(Nil) else sources.graphNeighbors(absPath).attempt.map(_.toOption.getOrElse(Nil))
    val recallQuery = recallQueryFor(fileName)
    val recallLeg = sources.recallHits(recallQuery).attempt.map(_.toOption.getOrElse(Nil))
    val fpLeg = (sources.recallDbMtime, sources.graphVersion)
      .mapN { (r, g) => (r, g) }
      .attempt
      .map(_.toOption.getOrElse((0L, "")))

    for
      fileOpt <- fileLeg
      neighbors <- graphLeg
      hits <- recallLeg
      (recallMtime, graphVer) <- fpLeg
      fp = fileOpt
        .map(f => AskFingerprint(f._2, f._3, recallMtime, graphVer))
        .getOrElse(AskFingerprint(recallDbMtime = recallMtime, graphVersion = graphVer))
      block = renderBlock(fileName, fileOpt.map(_._1), neighbors, hits)
      sources2 = scala.collection.mutable.ListBuffer[String]()
      _ = if fileOpt.isDefined then sources2 += "文件"
      _ = if neighbors.nonEmpty then sources2 += "图谱"
      _ = if hits.nonEmpty then sources2 += "记忆"
    yield AssembledAskContext(block, sources2.toList, fp)
  end assemble

  /** 检索查询词：文件基名（去扩展名）——主会话讨论该文件时名词即基名。 */
  def recallQueryFor(fileName: String): String =
    val base = fileName.lastIndexOf('.') match
      case i if i > 0 => fileName.take(i)
      case _ => fileName
    if base.trim.isEmpty then fileName else base.trim

  /** 四段拼接（§3.2 管线顺序；来源标签逐段内联）。 */
  def renderBlock(
    fileName: String,
    fileText: Option[String],
    neighbors: List[AskNeighbor],
    hits: List[AskRecallHit]
  ): String =
    val sb = new StringBuilder
    sb ++= s"【问答上下文 · 目标文件：${fileName}】\n"
    sb ++= "（三路组装：文件全文 → 文档图谱邻接 → 主会话记忆检索；不含主会话最近对话历史）\n\n"

    // ── 路① 文件全文 ──
    fileText match
      case Some(text) =>
        val capped =
          if text.length > AskBudgets.FileMaxChars then text.take(AskBudgets.FileMaxChars) + "\n…（超预算截断）"
          else text
        sb ++= "═══ 来源【文件】全文 ═══\n"
        sb ++= capped
        sb ++= "\n\n"
      case None =>
        sb ++= "═══ 来源【文件】全文 ═══\n（文件暂不可读——回答时如实说明无法读取原文）\n\n"

    // ── 路② 图谱邻接（1-2 跳去重后）──
    val deduped = neighbors
      .groupBy(n => n.rel)
      .values
      .map(_.head)
      .toList
      .take(AskBudgets.NeighborMax)
    if deduped.nonEmpty then
      sb ++= "═══ 来源【图谱】邻接文档（引用边 1-2 跳）═══\n"
      deduped.foreach { n =>
        val snippet =
          if n.snippet.length > AskBudgets.NeighborSnippetMax then n.snippet.take(AskBudgets.NeighborSnippetMax) + "…"
          else n.snippet
        sb ++= s"· 《${n.title}》（${n.rel}）：$snippet\n"
      }
      sb ++= "\n"

    // ── 路③ 记忆检索命中 ──
    val cappedHits = hits.take(AskBudgets.RecallMax)
    if cappedHits.nonEmpty then
      sb ++= "═══ 来源【记忆】主会话检索命中 ═══\n"
      cappedHits.foreach { h =>
        val excerpt =
          if h.excerpt.length > AskBudgets.RecallExcerptMax then h.excerpt.take(AskBudgets.RecallExcerptMax) + "…"
          else h.excerpt
        sb ++= s"· [${h.session} · ${h.ts}] $excerpt\n"
      }
      sb ++= "\n"

    sb.result().trim
  end renderBlock

  /**
   * ask 面工具清单（ask-scope 批 2026-11-18，作者令「清单不许手写第二份：由注册表
   * 派生（单一来源，工具 schema/description 已经由 buildToolList 发模型了）」）。
   *
   * 唯一来源 = `ToolRegistry`：成员集合由 [[AskSessions.AllowedTools]] 给出（授权
   * 单点不变），逐条取该工具的 `description` 首句。**本文件零工具名清单**——新工具
   * 进注册表 + 进 AllowedTools 即自动出现在提示词里，不存在第二份手抄名单。
   * 描述缺失（名字进集但注册表无 schema）= 显式标注，不静默漏行。
   */
  def toolListSection(): String =
    val map = nebflow.core.tools.ToolRegistry.TOOL_MAP
    AskSessions.AllowedTools.toList.sorted
      .map { n =>
        val first = map
          .get(n)
          .map(_.description.trim.linesIterator.find(_.trim.nonEmpty).getOrElse("").trim)
          .getOrElse("(not registered — no schema is delivered to the model)")
        val capped = if first.length > 200 then first.take(197) + "..." else first
        s"- $n: $capped"
      }
      .mkString("\n")

  /**
   * 系统提示（机制稿 §6 草案全文 + 上下文块；2026-10-31 换装批更新工具面描述；
   * ask-scope 批 2026-11-18 按作者裁定重写 `[Tools]` 段：清单派生 + 两条硬约束；
   * ask-prompt-scope 批 2026-11-19 按作者令「它除了问答，简单的修改文档/文件，
   * 复杂的任务要默认交给主会话」把硬约束 2 展开为**能力边界**——可对照的「简单」
   * 四条判据 / 超出即默认转交 / 转交自包含四件 / 作者当场明令的例外）。
   * 等级泄露修复批（2026-12-11，作者裁定②「temp / ask 补注入」）：ask 面此前**无**
   * report 块纪律（显示面对其惰性）——现按「用户可见会话」同等级注入，段体**逐字
   * 引用** [[nebflow.shared.Defaults.OutputBlockRule]]（同源单点，勿复制改写；与
   * PromptSections order-374/375 同一常量，全仓只有这一份文本）。显示面零标签
   * 裸露由 `askDialog.js` 的唯一 HTML 落点保证（平衡块 ⇒ 只显块内正文）。
   * {file_name}/{file_path} 占位在此渲染；终稿评审（§9-6 开放项）落地时只改本函数。
   */
  def promptFor(
    fileName: String,
    absPath: String,
    contextBlock: String,
    identity: Option[AskProjectIdentity] = None
  ): String =
    val persona =
      s"""你是 Stand 主会话 Agent 的文件问答分身（ask mode）。你与主会话同源同身份，但：

【使命】只服务当前文件《$fileName》的问答。用户看到的每一句话，你都要对得起
「这份文件」四个字：答案优先出自文件本身；出自记忆检索或文档图谱邻接的，必须
带来源标注（文件 §节名 / 主会话 日期 / 图谱·文档名）。

【上下文】你的上下文由三路组装（文件全文、文档图谱邻接段、主会话记忆检索命中），
不含主会话的最近对话历史；上下文每 10 分钟随记忆与文档更新重组——被问到「刚才」
类问题时，以检索结果为准，不臆造连续性。当前文件绝对路径：$absPath
——文件原文可随时用 Read 工具重读（不止依赖组装快照；被问细节/原文引用时优先
用它，不要答「读不到文件」）。

[Tools] 使用当前会话实际提供的工具及普通授权规则。修改当前绑定文件《$fileName》（$absPath）时，
优先使用 ask_edit / ask_write（在画布呈现在线差异审阅，方便用户对照前后变化）。需要协作时用
HandoffToBot（或等价的 SendMessage(to="bot:<id>")）把任务交给对应的 Bot 会话；转交是可选的。
主会话/Bot 的回问以用户消息形态出现（前缀「主会话回问：」），照常作答。

【透明】只以消息气泡说话：不描述工具调用过程、不展示检索流水；检索引用以来源
标注内联在答案里。答不出时直说「这份文件与检索范围内没有依据」，并给出最接近
的出处。

【口吻】与主会话一致：简体中文、直接、给结论再给依据；长答案先一句话结论。

【默认可视化输出】默认优先用平台支持的可视化形式呈现（如 `uicard`、`mermaid` 流程图/结构图、Markdown 表格、清晰的对比与要点结构），避免堆砌大段枯燥纯文字；用尽量朴实、简单、说人话的表达把复杂概念讲明白，不炫技、不堆砌生僻术语。"""
    // 等级泄露修复批（2026-12-11）：report 块纪律段**逐字**取自同源单点常量——
    // 提示词层不复制文本，常量是唯一权威（见 PromptCatalog.Shared.OutputBlockRule）。
    // 项目身份段（作者 2026-12-12 裁定②③）紧随其后，注入顺序：人格 → 块纪律 →
    // 身份（所属项目 + 绑定 Bot + 转交通道）→ 上下文 → PDF 附注。两侧意图并存，
    // 任一段都不可省（块纪律防等级泄露，身份段供交办候选）。
    val identityBlock = identitySection(identity)
    val identityPart = if identityBlock.isEmpty then "" else identityBlock + "\n\n"
    persona + "\n\n" + nebflow.shared.Defaults.OutputBlockRule + "\n\n" + identityPart + contextBlock + pdfAddendumFor(
      fileName
    )
  end promptFor

  /**
   * 项目身份解析（作者 2026-12-12 裁定②）· **纯函数**：`resolveProjectBotsForFile` 的
   * 结果 → 身份快照。项目未命中 ⇒ None（无身份段）；命中即给身份快照，**即便绑定
   * Bot 为 0 个**（0 个= 交办时候选 = 全部 Bot 由用户点选，不是「没有目标」）。
   * 解析异常由调用方降级成 `ProjectBotResolution(None, Nil)` ⇒ 同样 None（问答不阻塞）。
   */
  def identityFrom(resolution: Option[AskSessions.ProjectBotResolution]): Option[AskProjectIdentity] =
    resolution
      .flatMap(r => r.projectName.map(n => n.trim).filter(_.nonEmpty).map(n => (n, r.boundBots)))
      .map { case (project, bots) =>
        AskProjectIdentity(
          projectName = project,
          boundBots = bots.filter(b => b.id.trim.nonEmpty || b.name.trim.nonEmpty).map { b =>
            AskBoundBot(id = b.id.trim, name = b.name.trim, intro = oneLine(b.intro))
          }
        )
      }

  private def oneLine(raw: String): String =
    val s = Option(raw).getOrElse("").replaceAll("\\s+", " ").trim
    if s.length > 80 then s.take(80) + "…" else s

  /**
   * 【项目身份】段（作者 2026-12-12 裁定②③）：所属项目 + 绑定 Bot 名单 + 转交指引。
   *
   * 转交口径 = **唯一通道 HandoffToBot / SendMessage(to="bot:...")**（腿①
   * 的 ask 专属转交工具已退役）：未指定目标且项目恰绑 1 个 Bot ⇒ 自动送达；
   * 0 个或多个 ⇒ 引擎弹候选由用户点选（0 绑定时候选 = 全部 Bot）。**绝不猜、
   * 绝不回落 default Bot**——所以本段明确禁止模型自己挑「看起来最像」的那个。
   */
  def identitySection(identity: Option[AskProjectIdentity]): String =
    identity match
      case None => ""
      case Some(id) =>
        val bots = id.boundBots
        val roster =
          if bots.isEmpty then "（本项目暂未绑定 Bot）"
          else
            bots.map { b =>
              val nm = if b.name.nonEmpty then b.name else b.id
              val idPart = if b.id.nonEmpty && b.id != nm then s"（${b.id}）" else ""
              val intro = if b.intro.nonEmpty then s"：${b.intro}" else ""
              s"· $nm$idPart$intro\n"
            }.mkString
        val route =
          if bots.size == 1 then
            s"本项目恰好绑定 1 个 Bot（${if bots.head.name.nonEmpty then bots.head.name else bots.head.id}）⇒ 未指定目标时自动送达。"
          else if bots.isEmpty then "本项目没有绑定 Bot ⇒ 交办时引擎会给出全部 Bot 的候选，由用户点选（不要自己猜）。"
          else "本项目绑定多个 Bot ⇒ 未明确说交给谁时，引擎会给出候选由用户点选（不要自己猜）。"
        s"""【项目身份】本文档归属项目「${id.projectName}」。
绑定 Bot（交办候选）：
$roster
【转交指引】实施 / 修改 / 部署类任务（要动文件、要跑命令、要改分支）用 HandoffToBot，
或等价的 SendMessage(to="bot:<Bot id 或名字>") 交给对应 Bot 会话；问答、讲解、只读调研
自己做，不必转交。$route 首次转交后用户可在面板上点选，别替用户选。""".trim

  /**
   * PDF note/ask 批（2026-11-18）· PDF 模式补章：绑定 .pdf 时追加。三件事：
   * ① 禁 Read 直读（二进制）；② 取页唯一入口 = PdfPage（懒解析：首条提问触发，
   * 首次调用可能需等解析）；③ **答案必须引用具体页码**（端到端判定点）。
   * 非 PDF = 空串（md/html 会话的提示词逐字节不变）。
   */
  def pdfAddendumFor(fileName: String): String =
    if !AskSessions.isPdf(fileName) then ""
    else """

═══ PDF 模式（本文件是 PDF，规则覆盖上文文件读取方式）═══
· 不要用 Read 读这个 PDF（二进制，读出来是乱码）。取原文唯一入口 = PdfPage 工具
  （参数 page=页码，1 起）；每页回 Markdown（文字/表格；图片为相对链接）。文件
  暂未解析时首次调用会等解析完成——这正常，重试即可，不要因此答「读不到」。
· 回答**必须引用具体页码**（如「见第 3 页」/「p.3」），引用内容须与该页原文
  一致；跨页结论分别标页。页数上限见 PdfPage 的报头。
· 侧栏读者可能在某页留过 note；note 是读者批注不是原文——引用时注明「读者批注」。
· 需要页数/定位时先取第 1 页看结构，再按页号翻；不要连页大段倾倒。"""
end AskContextAssembler
