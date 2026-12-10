package nebflow.core.project

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.parser.parse as jsonParse
import io.circe.syntax.*
import nebflow.actor.{ActorRef, AgentCommand}
import nebflow.core.AtomicJson
import nebflow.shared.{NebflowLogger, PathUtil}

/**
 * Project 实体存储（#28 阶段 0）：
 * - 磁盘 `~/.nebflow/projects/<name>/project.json`（定义）
 * - 工作区根 `AGENTS.md`（agent 指令模板）+ `.nebflow/`（flow-map.json + .gitignore）
 * - ProjectRegistry：name → ProjectActor ref（挂载映射，Mail 路由/前端面板用）
 */
object ProjectStore:
  private val logger = NebflowLogger.forName("nebflow.project.store")

  /**
   * 脚手架**逐件**读数（作者 2026-09-17 12:09 裁定单 ③-8/③-9）。
   *
   * `created` = 本次调用**写盘**了该件（缺失即补）；`skipped` = 既有件原样未动。
   * `detail` 承载第三种实况的可读注记（`.gitignore` 追加到既有文件 / 既有文件已含条目），
   * 不改变 created/skipped 两值语义。
   */
  final case class ScaffoldItem(item: String, created: Boolean, detail: String = "")

  /** 一次补缺的逐件报告 + 一行摘要（③-9「有 created 时一行摘要」）。 */
  final case class ScaffoldReport(items: List[ScaffoldItem]):
    def createdCount: Int = items.count(_.created)
    def skippedCount: Int = items.size - createdCount

    /** 逐件列 created/skipped；有 created 时追加一行摘要，无 created 时明说无需补缺。 */
    def render: String =
      val perItem = items
        .map(i =>
          s"${i.item} ${if i.created then "created" else "skipped"}" +
            (if i.detail.nonEmpty then s" (${i.detail})" else "")
        )
        .mkString(", ")
      if createdCount > 0 then s"$perItem — $createdCount created, $skippedCount skipped"
      else s"$perItem — nothing to do"

  def projectsDir: os.Path = PathUtil.dataRoot / "projects"

  def projectDir(name: String): os.Path = projectsDir / name

  def projectJsonPath(name: String): os.Path = projectDir(name) / "project.json"

  // ── 文档库落位单源（作者令 2026-11-03 20:02）─────────────────────────
  //
  // 「docs 放各 projects 下的 .stand（放 project.json 的地方）目录下的 docs，不放
  // 各项目目录下」——项目知识文档（设计/审计/裁定/调研/Obsidian 文档）的 vault 根
  // = **项目注册目录** `projects/<name>/`（project.json 所在）下的 `.stand/docs/`，
  // 不在项目 workspace 仓库的 `docs/` 里（后者退化为纯过程产物位，且被仓 .gitignore
  // 根锚定忽略——历史上靠 `git add -f` 强推的重文档不再有家）。
  //
  // 本三件是「项目名 → 文档根」的 **Scala 侧单源**；Python 镜像 =
  // `visual-report/skills/wiki-docs/scripts/check_wiki_docs.py`
  // `resolve_project_docs_root`（同公式，改则同改，禁两套口径）。
  // 消费点：脚手架（[[ensureLedgerDocs]]）、图谱面 vault 解析（[[localVault]]）、
  // 周报附件落位（WeeklyReport）。

  /** 项目知识文档库根：`projects/<name>/.stand/docs`。 */
  def ledgerDocsDir(name: String): os.Path = projectDir(name) / ".stand" / "docs"

  /** 文档库附件目录（vault 约定：`attachments/` 挂在 vault 根下）。 */
  def ledgerDocsAttachments(name: String): os.Path = ledgerDocsDir(name) / "attachments"

  /**
   * 目录下是否有 ≥1 篇文档（`.md/.markdown/.html`，递归；不存在 = false）。
   * 早退语义：命中第一篇即真 ⇒ 大 vault 上也可当廉价探针用。
   */
  def hasDocs(dir: os.Path): Boolean =
    os.isDir(dir) && os.walk.stream(dir).exists { p =>
      if !os.isFile(p) then false
      else
        val n = p.last.toLowerCase(java.util.Locale.ROOT)
        n.endsWith(".md") || n.endsWith(".markdown") || n.endsWith(".html")
    }

  /**
   * 本地项目 vault 解析（**读面**单点，迁移分级期的兼容解析）：
   *   ① 注册目录 vault 有文档 ⇒ 用它（已迁移项目 / 本批之后的新项目）；
   *   ② 否则 workspace 内 `docs/` 有文档 ⇒ 用它（**未迁移项目零影响**——迁移逐
   *      项目推进，DOSTEL/CZT 等迁移前图谱照旧可读）；
   *   ③ 两者皆空 ⇒ 注册目录（canonical 写面：新建项目首写即落这里）。
   *
   * 设备项目的 vault 在对端盘上（设备通道面），不经本函数。
   */
  def localVault(pd: ProjectDef): os.Path =
    val ledger = ledgerDocsDir(pd.name)
    if hasDocs(ledger) then ledger
    else
      val wsVault = os.Path(pd.workspace, PathUtil.dataRoot) / "docs"
      if hasDocs(wsVault) then wsVault else ledger

  /**
   * 文档库脚手架（缺件即补、幂等）：建注册目录 `<ledger>/` ——作者令 2026-11-03
   * 「新建项目时自动建 .stand/docs/」。新建（本地/设备项目同路：大脑与文档库恒在
   * 引擎侧，见 [[brainWorkspace]]）与幂等重挂补缺两处消费。
   */
  def ensureLedgerDocs(name: String): IO[ScaffoldItem] = IO.blocking(ensureLedgerDocsSync(name))

  private def ensureLedgerDocsSync(name: String): ScaffoldItem =
    val dir = ledgerDocsDir(name)
    val existed = os.exists(dir)
    os.makeDir.all(dir)
    ScaffoldItem(
      ".stand/docs/",
      created = !existed,
      detail =
        if existed then "already present (project ledger docs vault)"
        else "project ledger docs vault (in the project's registration dir, NOT the workspace)"
    )

  /**
   * AGENTS.md 模板的「文档落位」节（作者令 2026-11-03 20:02）。与
   * [[FleetConfig.agentsMdSection]] 同为**装配形节**：基模板（
   * `ProjectCreateService.AgentMdTemplate`）保持空串（作者 2026-09-18 §2.3「项目
   * 自持指令」），本节点进装配形 ⇒ 新项目 AGENTS.md 自带落位说明、存量工作区
   * 零回写（缺件即补纪律只补缺件，不覆盖已有 AGENTS.md）。
   *
   * 文本里的 `<data_root>` 是渲染层占位符（PathUtil.substituteDataRoot 在提示词
   * 面消费）；磁盘字节保持占位形态 ⇒ 隔离实例（--home）与默认 home 同一份模板。
   */
  def docsLandingSection: String =
    """## Document landing (docs discipline)

Knowledge documents (designs, audits, rulings, research, Obsidian notes) land in the
project's OWN registration dir, not in this workspace:

- vault root = `<data_root>/projects/<this project>/.stand/docs/` — created for you at
  project creation; attachments go to `<vault>/attachments/`.
- The workspace `docs/` dir is NOT the knowledge vault (it stays for transient process
  output and is gitignored in this repo). Deliverables written there are not indexed.
- Format: Obsidian (YAML frontmatter `type:` / `status:` + at least one `[[wikilink]]`).
- Validate before closing: `python3 <data_root>/plugins/visual-report/skills/wiki-docs/scripts/check_wiki_docs.py --project <this project>` (exit 0 = compliant).
"""

  // ============================================================
  // 设备项目（跨设备挂载批 2026-10-25）
  // ============================================================

  /**
   * 本机设备身份只读缝（S1 host-migration：core 层不可直引 neblink.DeviceIdentity，
   * 由组合根 GatewayMain.runGateway boot 一次性接线）。未接线时返回 None（离线单测
   * 兼容，不阻塞加载）。
   */
  private[nebflow] var selfDeviceIdProvider: () => Option[String] = () => None
  private[nebflow] var selfDeviceNameProvider: () => Option[String] = () => None

  def currentSelfDeviceId: Option[String] =
    try selfDeviceIdProvider().map(_.trim).filter(_.nonEmpty)
    catch case _: Throwable => None

  def currentSelfDeviceName: Option[String] =
    try selfDeviceNameProvider().map(_.trim).filter(_.nonEmpty)
    catch case _: Throwable => None

  /**
   * 判断存储值或设备标识是否指向本机（S1 host-migration）：
   * 显式等于 `selfDeviceId` / `selfDeviceName` 或兼容旧字面 `"self"` / `"local"` / 空串。
   */
  def isSelfDevice(
    device: String,
    selfDeviceId: Option[String] = currentSelfDeviceId,
    selfDeviceName: Option[String] = currentSelfDeviceName
  ): Boolean =
    val trimmed = Option(device).getOrElse("").trim
    ProjectOrigin.isSelfLiteral(trimmed) ||
    selfDeviceId.exists(_.equalsIgnoreCase(trimmed)) ||
    selfDeviceName.exists(_.equalsIgnoreCase(trimmed))

  /** 判断项目是否归属当前运行主机（消费方唯一判据，替代 `!= "self"` / `isSelfLiteral`）。 */
  def isLocalDevice(pd: ProjectDef, selfDeviceId: Option[String] = currentSelfDeviceId): Boolean =
    isSelfDevice(effectiveDevice(pd, selfDeviceId), selfDeviceId)

  /**
   * 设备归属解析单点：若项目归属非本机设备，返回 `Some(ProjectOrigin(deviceId, workspacePath))`；
   * 若项目归属本机，返回 `None`。
   *
   * 兼容两类远端项目：
   *   1. 显式跨设备挂载（`pd.origin` 在场且非本机）；
   *   2. 从旧主机迁移过来的原本地项目（`pd.origin` 为 None，但 `pd.device` 固化了旧主机的 `deviceId`）。
   */
  def deviceOrigin(pd: ProjectDef, selfDeviceId: Option[String] = currentSelfDeviceId): Option[ProjectOrigin] =
    pd.origin match
      case Some(o) if !isSelfDevice(o.device, selfDeviceId) => Some(o)
      case _ =>
        val eff = effectiveDevice(pd, selfDeviceId)
        if !isSelfDevice(eff, selfDeviceId) then Some(ProjectOrigin(eff, pd.workspace))
        else None

  // ============================================================
  // 设备归属显式标注（台账 #913 ② + S1 host-migration）
  // ============================================================

  /**
   * 归属判定单点（工具/上下文/REST 各显示面的唯一取值口，禁各自判）：
   * 显式非 self/local `device` 字段优先 → 非 self/local `origin` 回导 → `selfDeviceId` →
   * 仅当无 `selfDeviceId` 时内存兜底 `ProjectOrigin.Self`。
   */
  def effectiveDevice(pd: ProjectDef, selfDeviceId: Option[String] = currentSelfDeviceId): String =
    pd.device
      .map(_.trim)
      .filter(d => d.nonEmpty && !ProjectOrigin.isSelfLiteral(d))
      .orElse(pd.origin.filter(o => !ProjectOrigin.isSelfLiteral(o.device)).map(_.device))
      .orElse(selfDeviceId)
      .getOrElse(ProjectOrigin.Self)

  /**
   * 存储值 → 显示名（S1 host-migration：彻底退役 "local" 字样）：
   *   - 本机（`selfDeviceId` 或兼容旧字面 `self`/`local`/空）：优先查名册 → `selfDeviceNameProvider` → 主机名兜底；
   *   - 对端 `deviceId`：名册现查（`nameOf` 未命中 = 原样 id，诚实降级）。
   */
  def displayDevice(device: String, nameOf: String => Option[String]): String =
    val trimmed = Option(device).getOrElse("").trim
    if isSelfDevice(trimmed) then
      currentSelfDeviceId
        .flatMap(nameOf)
        .orElse(if trimmed.nonEmpty && !ProjectOrigin.isSelfLiteral(trimmed) then nameOf(trimmed) else None)
        .orElse(currentSelfDeviceName)
        .orElse(currentSelfDeviceId)
        .getOrElse(fallbackHostName)
    else nameOf(trimmed).getOrElse(trimmed)

  private def fallbackHostName: String =
    try java.net.InetAddress.getLocalHost.getHostName
    catch case _: Throwable => sys.env.getOrElse("COMPUTERNAME", sys.env.getOrElse("HOSTNAME", "this-host"))

  /**
   * #913 ② + S1 缺字段/旧 `"self"`/`"local"` 回填：
   * project.json 无 `device` 键或仍为 `"self"`/`"local"` 时，若解析出了具体的非字面 `eff`（如 `selfDeviceId`），
   * 加载时手术式原位插/改键（读原始 Json → deepMerge device → AtomicJson 原子写）。
   * 幂等：磁盘已是具体 deviceId 时零写入。失败只 WARN，绝不阻断加载。
   */
  private final case class ListCache(
    dirPath: String,
    sig: Vector[(String, Long, Long)],
    projects: List[ProjectDef]
  )
  private val listCache = new java.util.concurrent.atomic.AtomicReference[Option[ListCache]](None)

  def invalidateListCache(): Unit = listCache.set(None)

  def generateProjectId(): String =
    s"proj-${java.util.UUID.randomUUID().toString.take(8)}"

  /**
   * 存量无 `id` 项目的稳定 ID 派生（SHA-256 前 8 位 hex）：
   * 同一项目名在首次回填前或只读场景下恒得到同一稳定 ID；一旦回填落盘后，后续 rename 保留该 ID 不变。
   */
  def stableLegacyId(name: String): String =
    val md = java.security.MessageDigest.getInstance("SHA-256")
    val bytes = md.digest(Option(name).map(_.trim).getOrElse("").getBytes(java.nio.charset.StandardCharsets.UTF_8))
    val hex = bytes.take(4).map(b => f"${b & 0xff}%02x").mkString
    s"proj-$hex"

  def effectiveId(pd: ProjectDef): String =
    pd.id.map(_.trim).filter(_.nonEmpty).getOrElse(stableLegacyId(pd.name))

  def matchesProjectRef(pd: ProjectDef, ref: String): Boolean =
    val clean = Option(ref).map(_.trim).getOrElse("")
    clean.nonEmpty && (pd.name.trim == clean || effectiveId(pd) == clean || pd.id.exists(_.trim == clean))

  private def backfillDevice(name: String, p: os.Path, json: io.circe.Json, eff: String): io.circe.Json =
    if ProjectOrigin.isSelfLiteral(eff) then json
    else
      val diskDev = json.hcursor.downField("device").as[String].toOption.map(_.trim).filter(_.nonEmpty)
      val needsBackfill = diskDev.forall(d => ProjectOrigin.isSelfLiteral(d))
      if !needsBackfill then json
      else
        try
          val updated = json.deepMerge(io.circe.Json.obj("device" -> io.circe.Json.fromString(eff)))
          AtomicJson.writeSync(p, updated.noSpaces)
          invalidateListCache()
          logger.infoSync(s"Project '$name': device annotation backfilled (device=$eff)")
          updated
        catch
          case e: Exception =>
            logger.warnSync(s"Project '$name': device annotation backfill failed (load continues): ${e.getMessage}")
            json

  private def backfillId(name: String, p: os.Path, json: io.circe.Json, effId: String): Unit =
    val diskId = json.hcursor.downField("id").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    if diskId.isDefined then ()
    else
      try
        val updated = json.deepMerge(io.circe.Json.obj("id" -> io.circe.Json.fromString(effId)))
        AtomicJson.writeSync(p, updated.noSpaces)
        invalidateListCache()
        logger.infoSync(s"Project '$name': immutable project id backfilled (id=$effId)")
      catch
        case e: Exception =>
          logger.warnSync(s"Project '$name': immutable project id backfill failed (load continues): ${e.getMessage}")

  /** Backfill 的纯判定面（spec 直测）：定义缺显式 device 或仍为 self/local 且有具体目标值 ⇒ Some(目标值)；否则 None（零写入）。 */
  def deviceBackfillValue(pd: ProjectDef, selfDeviceId: Option[String] = currentSelfDeviceId): Option[String] =
    val current = pd.device.map(_.trim).filter(_.nonEmpty)
    if current.exists(d => !ProjectOrigin.isSelfLiteral(d)) then None
    else if pd.origin.exists(o => !isSelfDevice(o.device, selfDeviceId)) then None
    else
      val eff = effectiveDevice(pd, selfDeviceId)
      if ProjectOrigin.isSelfLiteral(eff) then None else Some(eff)

  /**
   * 引擎侧大脑根（跨设备挂载批 2026-10-25 ·「大脑在引擎，账本一本」）：
   *   - 本机项目 = `pd.workspace` 本身（现状逐字节，存量零迁移）；
   *   - 设备项目 = `<dataRoot>/projects/<name>/brain`——FlowMap/TaskBoard/链台账/
   *     节点结果/事件日志等**全部引擎本机存储**锚在这里，绝不写设备路径（G.12
   *     路径错觉防护的挂载面落点：挂载存储根若锚在 `C:\...` 这类设备本盘路径，
   *     本机落笔即在 Mac 数据根下造出第二份假骨架——现场事故 2026-10-24）。
   *
   * 单点纪律：任何引擎本机读写面（REST agent.md / file-changes、事件日志、
   * 分发器会话座位…）一律经本函数取座位；展示面（面板 workspace 字段、文件
   * 浏览器根）仍用 `pd.workspace` 原值（= 设备本盘真实路径，配 device 通道）。
   */
  def brainWorkspace(pd: ProjectDef): String =
    deviceOrigin(pd).fold(pd.workspace)(_ => (projectDir(pd.name) / "brain").toString)

  /**
   * Load a project definition by name. 名称非法（路径穿越）→ None。
   *
   * E.3 双轨移除（裁定 13）：加载即执行旧位迁移（幂等，见 migrateAgentMd）——
   * 启动挂载/REST 首触后 canonical = 工作区根 AGENTS.md，注入面
   * （ContextRefresher.resolveAgentsMd）读到稳定根文件。
   */
  def load(name: String): IO[Option[ProjectDef]] =
    IO.blocking {
      if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then None
      else
        val p = projectJsonPath(name)
        if os.exists(p) then
          jsonParse(os.read(p)) match
            case Right(json) =>
              json.as[ProjectDef] match
                case Right(pd) =>
                  // 迁移失败不阻断项目加载（失败态由 WARN 留痕，下次 load 重试）
                  try migrateAgentMd(os.Path(pd.workspace, PathUtil.dataRoot), name)
                  catch
                    case e: Exception =>
                      logger.warnSync(s"Project '$name': Agent.md migration failed: ${e.getMessage}")
                  // #913 ② 设备归属标注回填（缺键才写，幂等；失败只 WARN 不阻断——
                  // 手术式原位插键用同一份已解析 Json，零二次读盘）
                  val jsonAfterDev = deviceBackfillValue(pd).fold(json)(eff => backfillDevice(name, p, json, eff))
                  val effId = effectiveId(pd)
                  backfillId(name, p, jsonAfterDev, effId)
                  Some(pd.copy(id = Some(effId), device = Some(effectiveDevice(pd))))
                case Left(e) =>
                  logger.warnSync(s"Failed to parse project '$name': $e")
                  None
            case Left(e) =>
              logger.warnSync(s"Failed to parse project '$name': $e")
              None
        else None
        end if
    }

  /**
   * E.3：`.nebflow/Agent.md` 旧位迁移到工作区根 AGENTS.md（三分支，幂等）：
   * ① 仅旧位（真文件或 symlink）→ 内容落根 + 删旧位——symlink 只删链接本体、
   *   目标文件不动（已迁移项目先例）；内容经链接读目标。
   * ② 两者并存 → 根 AGENTS.md 胜出（canonical，裁定 13）+ WARN，旧位不动。
   *   特例：旧位是 symlink 且解析到根文件本身（os.isSameFile）＝已迁移稳态，
   *   no-op 不告警（否则主仓等 symlink 兼容项目每次 load 刷 WARN）。
   * ③ 旧位不存在（含悬空 symlink——os.exists 跟随链接判存在）→ no-op。
   */
  private def migrateAgentMd(ws: os.Path, projectName: String): Unit =
    val legacy = ws / ".nebflow" / "Agent.md"
    val root = ws / "AGENTS.md"
    if os.exists(legacy) then
      val sameAsRoot =
        try java.nio.file.Files.isSameFile(legacy.toNIO, root.toNIO)
        catch case _: Exception => false
      if sameAsRoot then () // 已迁移稳态（symlink → 根文件）
      else if os.exists(root) then
        logger.warnSync(
          s"Project '$projectName': both AGENTS.md and legacy .nebflow/Agent.md exist — AGENTS.md (workspace root) wins (裁定 13), legacy left untouched"
        )
      else
        os.write.over(root, os.read(legacy)) // symlink 场景经链接读目标内容
        os.remove(legacy) // symlink 只删链接本体，目标不动
        logger.infoSync(
          s"Project '$projectName': migrated legacy .nebflow/Agent.md -> workspace-root AGENTS.md (E.3 dual-track removal)"
        )

    end if

  end migrateAgentMd

  /**
   * List all projects. 归档与已卸载项目不在列（迁移方案 v2 §6.1 归档 + N2 project-tool
   * 批 unmount，2026-10-06）：本函数是全仓唯一列表源——面板 API（GET /projects）与
   * 启动挂载（GatewayMain startupMount）同源消费，源头过滤 ⇒ 归档即从面板消失 +
   * 重启不自动挂载；unmount 同面（先停后卸，硬卸载档）⇒ 卸载即从面板消失 + 重启
   * 不自动挂载（「项目列表过滤＋startupMount 跳过」单点）。
   * 恢复显示 = 手工删除 project.json 中 archived/archivedAt（或 unmounted/unmountedAt）
   * 两键（单程语义，无自动路径）。
   */
  def list(): IO[List[ProjectDef]] =
    listAll().map(_.filterNot(pd => pd.archived.contains(true) || pd.unmounted.contains(true)))

  /**
   * 全量定义（**含归档**）——同一读盘实现，list() 只在其上做归档过滤（语义零变化）。
   *
   * 唯一消费者 = Project（原 ProjectCreate）创建面的 workspace 占用扫描：占用者**含归档定义**
   * （保守默认「宁误拒不误建」；该保守面由实施批分发器定，非作者逐字裁定，
   * 见报告「判据声明」节）。归档项若不参与占用扫描，就会出现「已占用 workspace
   * 被第二个 name 静默复用」——正是本批要堵的缺口。
   */
  def listAll(): IO[List[ProjectDef]] =
    IO.blocking {
      val dir = projectsDir
      if !os.isDir(dir) then Nil
      else
        val dirKey = dir.toString
        val subDirs = os.list(dir).filter(os.isDir).sortBy(_.last)
        val sigBuilder = Vector.newBuilder[(String, Long, Long)]
        val candidates = List.newBuilder[(String, os.Path)]
        subDirs.foreach { sub =>
          val nio = (sub / "project.json").toNIO
          try
            val attrs = java.nio.file.Files.readAttributes(
              nio,
              classOf[java.nio.file.attribute.BasicFileAttributes]
            )
            if attrs.isRegularFile then
              sigBuilder += ((sub.last, attrs.lastModifiedTime().toMillis, attrs.size()))
              candidates += ((sub.last, os.Path(nio)))
          catch case _: java.io.IOException => ()
        }
        val sig = sigBuilder.result()
        listCache.get match
          case Some(c) if c.dirPath == dirKey && c.sig == sig => c.projects
          case _ =>
            val loaded = candidates.result().flatMap { case (_, p) =>
              try jsonParse(os.read(p)).flatMap(_.as[ProjectDef]).toOption
              catch case _: Exception => None
            }
            listCache.set(Some(ListCache(dirKey, sig, loaded)))
            loaded
    }

  /**
   * 归档（迁移方案 v2 §6.1）：project.json 原位手术式插键——读原始 Json →
   * deepMerge 写入 archived=true + archivedAt → AtomicJson 原子写回。
   * 不走 ProjectDef 全量 re-encode：derived codec 会把 None 字段编码为 null、
   * 重排既有字段布局；手术式插键保证存量字段逐字节稳定，且条件序列化天然成立
   * （键只在归档后出现）。零删除零移动：只重写这一个文件，workspace 与目录不动。
   * 幂等：已归档 → 不重写文件，返回既有 archivedAt。
   * 返回 Right(归档时间戳)；项目不存在/名字非法/JSON 损坏 → Left。
   */
  def archive(name: String): IO[Either[String, Long]] =
    if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then
      IO.pure(Left(s"Invalid project name: '$name'"))
    else
      IO.blocking {
        val p = projectJsonPath(name)
        if !os.exists(p) then Left(s"Project '$name' not found")
        else
          jsonParse(os.read(p)) match
            case Left(e) => Left(s"Corrupt project.json for '$name': $e")
            case Right(json) =>
              val alreadyArchived = json.hcursor.downField("archived").as[Boolean].toOption.contains(true)
              if alreadyArchived then
                val at = json.hcursor.downField("archivedAt").as[Long].toOption.getOrElse(System.currentTimeMillis())
                Right(at)
              else
                val ts = System.currentTimeMillis()
                val updated = json.deepMerge(
                  Json.obj("archived" -> Json.fromBoolean(true), "archivedAt" -> Json.fromLong(ts))
                )
                AtomicJson.writeSync(p, updated.noSpaces)
                invalidateListCache()
                logger.infoSync(s"Project '$name' archived (marker written to project.json; files untouched)")
                Right(ts)
        end if
      }

  /**
   * unmount 打标（N2 project-tool 批 2026-10-06，S17/⑩A 硬卸载档 · ②挂载面移除步）：
   * 与 [[archive]] 同一手术式原位插键形状——读原始 Json → deepMerge 写入
   * unmounted=true + unmountedAt → AtomicJson 原子写回。不走 ProjectDef 全量
   * re-encode（derived codec 会把 None 字段编码为 null、重排既有字段布局）；手术式
   * 插键保证存量字段逐字节稳定。零删除零移动：只重写这一个文件，workspace 与目录
   * 不动。幂等：已卸载 → 不重写文件，返回既有 unmountedAt。调用方纪律：本方法只打标
   * 不停任务——「先停后卸」的 ①停步由 ProjectUnmount.stopInFlight 在**前置**完成，
   * 调用序错置即违反三步序（禁）。
   * 返回 Right(卸载时间戳)；项目不存在/名字非法/JSON 损坏 → Left。
   */
  def markUnmounted(name: String): IO[Either[String, Long]] =
    if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then
      IO.pure(Left(s"Invalid project name: '$name'"))
    else
      IO.blocking {
        val p = projectJsonPath(name)
        if !os.exists(p) then Left(s"Project '$name' not found")
        else
          jsonParse(os.read(p)) match
            case Left(e) => Left(s"Corrupt project.json for '$name': $e")
            case Right(json) =>
              val alreadyUnmounted = json.hcursor.downField("unmounted").as[Boolean].toOption.contains(true)
              if alreadyUnmounted then
                val at = json.hcursor.downField("unmountedAt").as[Long].toOption.getOrElse(System.currentTimeMillis())
                Right(at)
              else
                val ts = System.currentTimeMillis()
                val updated = json.deepMerge(
                  Json.obj("unmounted" -> Json.fromBoolean(true), "unmountedAt" -> Json.fromLong(ts))
                )
                AtomicJson.writeSync(p, updated.noSpaces)
                invalidateListCache()
                logger.infoSync(s"Project '$name' unmounted (marker written to project.json; files untouched)")
                Right(ts)
        end if
      }

  /**
   * 卸载标记摘除（unmount-console 面板批 2026-11-02，remount 通路 · 打标面的对称
   * 摘键腿）：与 [[markUnmounted]] 同一手术式原位写形状——读原始 Json → **删**
   * unmounted + unmountedAt 两键（[[updateDescription]] 清空腿的 JsonObject.remove
   * 同法；deepMerge 无法删键）→ AtomicJson 原子写回。零删除零移动：只重写这一个
   * 文件，workspace 与目录不动；其余字段逐字节稳定（不走 ProjectDef re-encode）。
   * 幂等：本就未卸载（无 unmounted=true）⇒ Right(None) 零写入。
   * 返回 Right(Some(摘除时刻))＝写盘成功；Right(None)＝本来就没卸载（零写）；
   * 项目不存在/名字非法/JSON 损坏 → Left。调用方纪律：摘键必须由**重挂面**
   * （ProjectRemount）在前置校验（定义在盘、未归档）后调用——直接摘键等于绕过
   * 挂载预检（禁）。
   */
  def clearUnmounted(name: String): IO[Either[String, Option[Long]]] =
    if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then
      IO.pure(Left(s"Invalid project name: '$name'"))
    else
      IO.blocking {
        val p = projectJsonPath(name)
        if !os.exists(p) then Left(s"Project '$name' not found")
        else
          jsonParse(os.read(p)) match
            case Left(e) => Left(s"Corrupt project.json for '$name': $e")
            case Right(json) =>
              val marked = json.hcursor.downField("unmounted").as[Boolean].toOption.contains(true)
              if !marked then Right(None)
              else
                val ts = System.currentTimeMillis()
                val obj = json.asObject.getOrElse(io.circe.JsonObject.empty)
                val updated = io.circe.Json.fromJsonObject(obj.remove("unmounted").remove("unmountedAt"))
                AtomicJson.writeSync(p, updated.noSpaces)
                invalidateListCache()
                logger.infoSync(s"Project '$name' unmount marker cleared (remount face; files untouched)")
                Right(Some(ts))
        end if
      }

  /**
   * description 更新（台账 #913 ④，2026-10-26）：**只改 description 一个字段**
   * 的手术式原位写（读原始 Json → deepMerge/删键 → AtomicJson 原子写回——与
   * [[archive]] 同形状，不走 ProjectDef 全量 re-encode：其余字段逐字节稳定）。
   *
   * 幂等：现值与目标一致（含「目标空 + 键已缺席」）→ 零写入，`Right(unchanged)`。
   * 空目标（trim 后空串）= **清空**：删 description 键（解码回 None，与 create 面
   * 「空 description 视作缺席」同语义）。非空目标 = set 键。
   * 返回：Right("updated") 写入成功 / Right("unchanged") 幂等零写入；
   * 名字非法 / 项目不存在 / JSON 损坏 → Left（错误文案与 archive/markUnmounted 同族）。
   */
  def updateDescription(name: String, description: String): IO[Either[String, String]] =
    if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then
      IO.pure(Left(s"Invalid project name: '$name'"))
    else
      IO.blocking {
        val p = projectJsonPath(name)
        if !os.exists(p) then Left(s"Project '$name' not found")
        else
          jsonParse(os.read(p)) match
            case Left(e) => Left(s"Corrupt project.json for '$name': $e")
            case Right(json) =>
              val current = json.hcursor.downField("description").as[Option[String]].toOption.flatten
              val target = Option(description).map(_.trim).filter(_.nonEmpty)
              if current.map(_.trim).filter(_.nonEmpty) == target then Right("unchanged")
              else
                val updated = target match
                  case Some(d) => json.deepMerge(io.circe.Json.obj("description" -> io.circe.Json.fromString(d)))
                  case None =>
                    // 清空 = 删键（吸收既有 null/空串形态；json deepMerge 无法删键，手工重建对象）
                    io.circe.Json.fromJsonObject(
                      json.asObject.getOrElse(io.circe.JsonObject.empty).remove("description")
                    )
                AtomicJson.writeSync(p, updated.noSpaces)
                invalidateListCache()
                logger.infoSync(s"Project '$name': description updated (${target.fold("<cleared>")(_.take(60))})")
                Right("updated")
        end if
      }

  /**
   * Create a project definition + workspace `.nebflow/` scaffolding.
   *
   * 产出（验收①「只有 flow-map.json 被 store 写，无手写文件」相关）：
   * - `projects/<name>/project.json`（定义）
   * - `<workspace>/AGENTS.md`（agent 指令模板，工作区根——与市面标准统一）
   * - `<workspace>/.nebflow/flow-map.json`（由 FlowMapStore 首写）
   * - `<workspace>/.gitignore`（内容含 `.nebflow/`，防项目 repo 污染，R6——写 workspace 根，
   *   git 语义：`.nebflow/` 不带前导斜杠匹配任意层级；根已有 .gitignore → 追加不覆盖）
   * 已存在 → 拒绝（防覆盖）。
   *
   * 脚手架写入单点 = [[ensureScaffold]]（作者 2026-09-17 12:09 裁定单 ③-8：「缺件即补、
   * 既有永不覆盖」）。本函数对外语义**不变**：定义已存在仍返 Left（防覆盖 +
   * `ProjectStoreSpec` 「duplicate create rejected」钉住），补缺只发生在缺件面，
   * 既有件逐字节不变。需要逐件 created/skipped 报告的调用方用 [[createWithScaffold]]。
   */
  def create(
    name: String,
    workspace: String,
    description: Option[String],
    agentMdTemplate: String
  ): IO[Either[String, ProjectDef]] =
    createWithScaffold(name, workspace, description, agentMdTemplate).map(_.map(_._1))

  /**
   * [[create]] + 本次补缺的逐件报告（③-9 结果文案的数据源）。
   *
   * `origin`（v2.1 §A.5，2026-10-09 实施批）：缺省 None = 现状零变化；`Some(o)`
   * 且 `o.device` 非 self ⇒ **remote-origin 创建**——本地零脚手架（**绝不**在
   * workspace 路径上 makeDir/写文件——该路径是远端设备的本盘路径，本机落笔即
   * G.12 路径错觉），ProjectDef.origin 落字段 + agentFile 指向 origin 盘的
   * AGENTS.md（远端脚手架腿由调用方（ProjectCreateService）在**本函数之前**经
   * remote-exec 完成——G.13 半态回滚序：先校验 + 远端脚手架，再原子写本定义）。
   */
  def createWithScaffold(
    name: String,
    workspace: String,
    description: Option[String],
    agentMdTemplate: String,
    origin: Option[ProjectOrigin] = None
  ): IO[Either[String, (ProjectDef, ScaffoldReport)]] =
    if name.isEmpty || name.contains("/") || name.contains("\\") || name == "." || name == ".." then
      IO.pure(Left(s"Invalid project name: '$name'"))
    else
      IO.blocking {
        if os.exists(projectJsonPath(name)) then Left(s"Project '$name' already exists")
        else
          val ws = os.Path(workspace, PathUtil.dataRoot)
          val now = System.currentTimeMillis()
          val projId = generateProjectId()
          val remote = origin.exists(o => !isSelfDevice(o.device))
          val pd =
            if remote then
              // 跨设备批（2026-10-25）：设备项目的 `workspace` 字段存**设备本盘原样
              // 路径**（= origin.path），绝不经本机 os.Path 解析——`C:\Users\name\stand`
              // 在 Mac 上经 `os.Path(_, dataRoot)` 会得到数据根下的假名路径（现场
              // 事故原形）。引擎本机读写面走 [[brainWorkspace]]；展示面与文件浏览器
              // 设备腿用本值 + origin.device 经设备通道。
              // #913 ②：设备归属显式标注 = origin.device（与 origin 同源，读面
              // effectiveDevice 单点归一）。
              ProjectDef(
                name = name,
                id = Some(projId),
                description = description,
                workspace = origin.get.path,
                agentFile = s"${origin.get.path}/AGENTS.md",
                createdAt = now,
                origin = origin,
                device = Some(origin.get.device)
              )
            else
              // S1 host-migration：本机项目不再写 "self"/"local"，显式写入本机 selfDeviceId；
              // 若尚未建立 device.json（离线测试/未登录），写 None，后续 load 时自动回填。
              val selfIdOpt = currentSelfDeviceId
              ProjectDef(
                name = name,
                id = Some(projId),
                description = description,
                workspace = ws.toString,
                agentFile = (ws / "AGENTS.md").toString,
                createdAt = now,
                origin = origin.map(o => if isSelfDevice(o.device) then o.copy(device = selfIdOpt.getOrElse(o.device)) else o),
                device = selfIdOpt
              )
          os.makeDir.all(projectDir(name))
          AtomicJson.writeSync(projectJsonPath(name), pd.asJson.noSpaces)
          invalidateListCache()
          // remote-origin：本地零脚手架（空报告——脚手架已由远端腿完成并验收）。
          // 唯一例外 = 项目文档库（.stand/docs/）：它恒在**引擎侧注册目录**（大脑面，
          // 与 [[brainWorkspace]] 同侧，设备项目也不例外），故设备腿同样落。
          val workspaceReport = if remote then ScaffoldReport(Nil) else ensureScaffoldSync(ws, agentMdTemplate)
          Right((pd, ScaffoldReport(workspaceReport.items :+ ensureLedgerDocsSync(name))))
      }

  /**
   * ③-8 补缺脚手架单点（作者 2026-09-17 12:09 裁定单）：逐件「缺失即补、既有永不覆盖」，
   * 返回逐件 created/skipped。
   *
   * **两条路径共用**（同批裁定）：① 新建（[[createWithScaffold]] 内部）；② 幂等挂载
   * （`NodeTools.createChain` 的 sameWorkspace 分支——定义已存在但工作区后来丢了件，
   * 现状无自愈路径，本函数补上）。归档分支与异 workspace 分支**不得调用**（保持零写入）。
   *
   * 🔴 不写 `.nebflow/flow-map.json`（由挂载首写，`FlowMapStore.scala:1243/1274`）；
   * `.nebflow/` 只建空目录。
   */
  def ensureScaffold(ws: os.Path, agentMdTemplate: String): IO[ScaffoldReport] =
    IO.blocking(ensureScaffoldSync(ws, agentMdTemplate))

  private def ensureScaffoldSync(ws: os.Path, agentMdTemplate: String): ScaffoldReport =
    os.makeDir.all(ws)
    val nebflowDir = ws / ".nebflow"
    val dirExisted = os.exists(nebflowDir)
    os.makeDir.all(nebflowDir)
    val standDirs = List(ws / ".stand" / "worktrees", ws / ".stand" / "tmp")
    standDirs.foreach(os.makeDir.all(_))
    val agentsMd = ws / "AGENTS.md"
    val agentsExisted = os.exists(agentsMd)
    // agent 指令模板写工作区根 AGENTS.md（仅缺省时写，不覆盖已有；旧位置 .nebflow/Agent.md 由读路径回落兼容）
    if !agentsExisted then os.write.over(agentsMd, agentMdTemplate)
    ScaffoldReport(
      List(
        ScaffoldItem(
          ".nebflow/",
          created = !dirExisted,
          detail =
            if dirExisted then "already present"
            else "empty dir only (flow-map.json is written on mount)"
        ),
        ScaffoldItem(
          "AGENTS.md",
          created = !agentsExisted,
          detail = if agentsExisted then "existing content kept" else ""
        ),
        writeNebflowGitignore(ws)
      )
    )

  end ensureScaffoldSync

  /**
   * R6：workspace 根 .gitignore 防项目 repo 污染（`.nebflow/` 不落 repo）。
   * 根已有 .gitignore → 若未含 `.nebflow/` 行则追加（不覆盖用户已有内容）。
   * 匹配 `.nebflow/` 与 `.nebflow` 两种写法（均忽略目录本身）。
   */
  private def writeNebflowGitignore(ws: os.Path): ScaffoldItem =
    val gi = ws / ".gitignore"
    if os.exists(gi) then
      val content = os.read(gi)
      val lines = content.linesIterator.map(_.trim).toSet
      val missing = List(".nebflow/", ".stand/worktrees/", ".stand/tmp/").filterNot { entry =>
        lines.contains(entry) || lines.contains(entry.stripSuffix("/")) ||
        (entry.startsWith(".stand/") && (lines.contains(".stand/") || lines.contains(".stand")))
      }
      if missing.nonEmpty then
        val sep = if content.endsWith("\n") then "" else "\n"
        os.write.append(gi, sep + missing.mkString("", "\n", "\n"))
        ScaffoldItem(".gitignore", created = true, detail = "appended to the existing file")
      else ScaffoldItem(".gitignore", created = false, detail = "already lists workspace directories")
    else
      os.write.over(gi, ".nebflow/\n.stand/worktrees/\n.stand/tmp/\n")
      ScaffoldItem(".gitignore", created = true, detail = "")

  end writeNebflowGitignore

  private def isValidProjectName(n: String): Boolean =
    n.nonEmpty && !n.contains("/") && !n.contains("\\") && n != "." && n != ".."

  /**
   * 重命名项目（显示名/注册目录）：
   *   1. 保留或稳定生成不可变项目 ID（`effectiveId(pd)`），原位更新 `project.json` 的 `name` + `id`；
   *   2. 移动注册目录 `projects/<oldName>` → `projects/<newName>`（workspace 本身不动）；
   *   3. 同步更新运行期注册表（`ProjectRuntimeRegistry` / `ProjectRegistry`）；
   *   4. 级联迁移所有 `BotRecord.projectIds` 中仍按旧 `name` 绑定的条目至不可变 `id`，确保 rename 后引用永不悬空。
   */
  def rename(
    oldName: String,
    newName: String,
    botStore: nebflow.core.BotStore = nebflow.core.BotStore.default
  ): IO[Either[String, ProjectDef]] =
    val cleanOld = Option(oldName).map(_.trim).getOrElse("")
    val cleanNew = Option(newName).map(_.trim).getOrElse("")
    if !isValidProjectName(cleanOld) then IO.pure(Left(s"Invalid project name: '$oldName'"))
    else if !isValidProjectName(cleanNew) then IO.pure(Left(s"Invalid new project name: '$newName'"))
    else
      IO.blocking {
        val oldDir = projectDir(cleanOld)
        val oldJsonPath = projectJsonPath(cleanOld)
        val newDir = projectDir(cleanNew)
        if !os.exists(oldJsonPath) then Left(s"Project '$cleanOld' not found")
        else if cleanOld == cleanNew then
          jsonParse(os.read(oldJsonPath)).flatMap(_.as[ProjectDef]).left.map(e => s"Corrupt project.json for '$cleanOld': $e")
        else if !cleanOld.equalsIgnoreCase(cleanNew) && os.exists(newDir) then
          Left(s"Project '$cleanNew' already exists")
        else
          jsonParse(os.read(oldJsonPath)) match
            case Left(e) => Left(s"Corrupt project.json for '$cleanOld': $e")
            case Right(json) =>
              json.as[ProjectDef] match
                case Left(e) => Left(s"Corrupt project.json for '$cleanOld': $e")
                case Right(pd) =>
                  val projId = effectiveId(pd)
                  val updatedJson = json.deepMerge(
                    Json.obj(
                      "name" -> Json.fromString(cleanNew),
                      "id" -> Json.fromString(projId)
                    )
                  )
                  AtomicJson.writeSync(oldJsonPath, updatedJson.noSpaces)
                  if cleanOld.equalsIgnoreCase(cleanNew) then
                    val tmpDir = projectsDir / s".rename-tmp-${java.util.UUID.randomUUID().toString.take(8)}"
                    os.move(oldDir, tmpDir)
                    os.move(tmpDir, newDir)
                  else
                    os.move(oldDir, newDir)
                  invalidateListCache()
                  val updatedPd = pd.copy(name = cleanNew, id = Some(projId))
                  Right((updatedPd, projId))
      }.flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right(pd: ProjectDef) => IO.pure(Right(pd))
        case Right((updatedPd: ProjectDef, projId: String)) =>
          for
            _ <- ProjectRuntimeRegistry.rename(cleanOld, updatedPd)
            _ <- ProjectRegistry.rename(cleanOld, cleanNew)
            migratedBots <- botStore.migrateProjectRef(cleanOld, projId)
            _ <- IO.blocking {
              logger.infoSync(
                s"Project renamed '$cleanOld' -> '$cleanNew' (id=$projId, migratedBots=${migratedBots.mkString(",")})"
              )
            }
          yield Right(updatedPd)
      }

  def delete(name: String): IO[Unit] =
    IO.blocking {
      if os.exists(projectDir(name)) then os.remove.all(projectDir(name))
    }

end ProjectStore

/** 运行期注册表：project name → ProjectActor ref（挂载映射）。 */
object ProjectRegistry:
  private val actors = Ref.unsafe[IO, Map[String, ActorRef[ProjectActor.ProjectCommand]]](Map.empty)

  def register(name: String, ref: ActorRef[ProjectActor.ProjectCommand]): IO[Unit] =
    actors.update(_ + (name -> ref))

  def unregister(name: String): IO[Unit] =
    actors.update(_ - name)

  def rename(oldName: String, newName: String): IO[Unit] =
    actors.update { m =>
      m.get(oldName) match
        case Some(ref) => (m - oldName) + (newName -> ref)
        case None => m
    }

  def get(name: String): IO[Option[ActorRef[ProjectActor.ProjectCommand]]] =
    actors.get.map(_.get(name))

  def all: IO[Map[String, ActorRef[ProjectActor.ProjectCommand]]] = actors.get

  def clear: IO[Unit] = actors.set(Map.empty)
end ProjectRegistry
