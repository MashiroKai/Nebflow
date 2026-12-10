package nebflow.agent

import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.actor.{ActorRef, InteractionHubCommand, InteractionKind, InteractionReply, InteractionRequest}
import nebflow.db.format.PendingRecord
import nebflow.db.{DbHandle, DbHost, PendingStream}
import nebflow.shared.{NebflowLogger, UiMessage}

import java.nio.file.{Files, StandardCopyOption}

import scala.util.Try

/**
 * PendingAskLedger — 重启孤儿对账批（2026-10-22，作者「Header 待答徽标僵尸态 ·
 * 诊断修复批」修复①）。
 *
 * WHY（缺陷链，实证见 reports/20261022_*_ask-restart-orphan-reconcile）：
 * InteractionHub 的 pending map 是**进程内存**（两条 Ref）。引擎重启杀死全部
 * 槽位时**不经过任何收口路径**（CleanupForSession / askUserClosed 广播都不会
 * 跑）——10-20 answer-landing 批（2382b64e）的三个机制（答案重入三臂、
 * askerAlive 只读标注、AskAnswerReceipt 反向回执通道）全部以「hub 槽位还活着」
 * 为前提，重启后无槽可标注、无槽可回执 ⇒ 缺口原样保留：
 *   - 前端镜像（待办条 / Header 徽标）继续计数一个槽位已死的提问（「有数无卡」，
 *     实测 asknb-6554022b93bb4aa7 的计数在作者标签页里存活 46h+ 跨三次重启）；
 *   - 会话历史里未作答的持久化卡可在历史重载时复活成可作答卡，作答必撞
 *     "unknown requestId"。
 *
 * 本面把 pending 状态变成**跨重启可对账**的：
 *   - 槽位创建时记一行（hub `Request`）；四条收口路径（answered / cleanup /
 *     close / cancel）各删一行 —— 台账在稳态下恒等于 hub 内存面；
 *   - 引擎启动时 [[bootReconcile]] 清点台账：重启后每条残留的提问其等待方
 *     （deferred / 发起会话 actor）都已随旧进程消亡 ⇒ **全部过期关闭**：
 *       ① 广播 `askUserClosed{requestId, sessionId=root, reason:"expired-orphan"}`
 *         （热重启窗内已连接的客户端即时收口；冷启动无连接者由②的持久腿兜住）；
 *       ② 往 root 会话历史追加一条 System 回执行 —— 历史重载的 pending 判据
 *         （`findLastRealMessage`：askUser 行之后出现任何非注入行 = 已推进）从
 *         结构上失效，僵尸卡不再以「可作答」形态复活；
 *       ③ 审计 `event=ask-expired`（含年龄）+ 汇总 INFO，清空台账。
 *
 * 与既有裁定的边界：**只对重启孤儿生效**（boot 单次）。运行中槽位仍遵守
 * answer-landing 批的「askerAlive 只读不杀、零超时纪律不破」——本面不引入任何
 * 运行时超时。前端镜像另有 24h 寿限兜底（askPending.js，同一批）。
 *
 * 并发口径：hub 侧调用已被 hub actor 的 turn 串行化；bootReconcile 在 listen
 * 之前的 boot 链上跑。文件读写统一走 `synchronized` 读-改-写 + 原子 tmp+rename
 * （AskUserSecretSink.atomicWriteJson 先例），频率 = 提问量级（低），不做缓存。
 */
class PendingAskLedger(
  path: os.Path = nebflow.shared.PathUtil.dataRoot / "pending-asks.json",
  /**
   * db 接线第一阶（D-8 待审单落库）：显式注入缝（测试/隔离实例传临时根句柄）。
   * 缺省 + 默认路径构造（= 生产装配，GatewayMain 无参 new）⇒ 自开共享句柄
   * （DbHost，best-effort——失败回落纯旧档行为）；测试传临时路径 ⇒ 不自开。
   */
  db: Option[DbHandle] = None
):

  import PendingAskLedger.*

  private val logger = NebflowLogger.forName("nebflow.agent.interaction")
  private val audit = NebflowLogger.forName("nebflow.audit")

  /** db 待审单面句柄（构造期定值；None = 未接线/自开失败 ⇒ 全部腿 no-op）。 */
  private val dbHandle: Option[DbHandle] = db.orElse(
    Option
      .when(path == nebflow.shared.PathUtil.dataRoot / "pending-asks.json")(
        DbHost.openBestEffort(nebflow.shared.PathUtil.dataRoot.toNIO)
      )
      .flatten
  )

  /**
   * hub 重装槽（D-8 permission 重装腿）：InteractionHub 装配时（Behaviors.setup）
   * 注册 ctx.self——GatewayMain 装配序上 hub spawn（:737）先于 bootReconcile
   * （:838）⇒ boot 对账时槽必已就位。volatile：装配线程写、boot 线程读。
   */
  @volatile private var reinstallSink: Option[ActorRef[InteractionHubCommand]] = None

  def attachReinstallSink(ref: ActorRef[InteractionHubCommand]): Unit = reinstallSink = Some(ref)

  // ── 槽位记账（hub 写面；best-effort，绝不影响交互链）────────────────────

  /** hub `Request`（槽位注册）随行记账：旧档面 + db 开单（两腿各自 best-effort）。 */
  def record(entry: Entry): IO[Unit] =
    IO.blocking {
      synchronized {
        val current = readEntries()
        val merged = current.find(_.requestId == entry.requestId) match
          case Some(prev) => entry.copy(createdAt = prev.createdAt)
          case None => entry
        writeEntries(current.filterNot(_.requestId == entry.requestId) :+ merged)
      }
    }.handleErrorWith(e => logger.warn(s"PendingAskLedger.record failed requestId=${entry.requestId}: ${e.getMessage}"))
      .*>(openInDb(entry))

  /** 任一收口路径（answered / cleanup / close / cancel）随行销账。幂等。 */
  def remove(requestId: String): IO[Unit] =
    IO.blocking {
      synchronized {
        val current = readEntries()
        if current.exists(_.requestId == requestId) then writeEntries(current.filterNot(_.requestId == requestId))
        else ()
      }
    }.handleErrorWith(e => logger.warn(s"PendingAskLedger.remove failed requestId=$requestId: ${e.getMessage}"))
      .*>(closeInDb(requestId))

  // ── db 待审面（第一阶：写穿 + D-8 重水合）───────────────────────────────

  /** db 开单（PendingCard：payload 入摘要——db 记录不落全文，digest 对拍可证）。 */
  private def openInDb(entry: Entry): IO[Unit] =
    dbHandle match
      case Some(h) =>
        h.openPending(
          PendingRecord.PendingCard(
            requestId = entry.requestId,
            kind = entry.kind,
            rootSessionId = entry.rootSessionId,
            sourceSession = entry.sourceSession,
            sourceAgent = entry.sourceAgent,
            firstQuestion = entry.firstQuestion,
            payload = entry.payload
          )
        ).void
          .handleErrorWith(e =>
            logger.warn(s"PendingAskLedger db openPending failed requestId=${entry.requestId}: ${e.getMessage}")
          )
      case None => IO.unit

  /**
   * db 闭单（追加决议事件行；两流都试——remove 不携带 kind，幂等命中即闭）。
   * fix3618：closedBy/closeReason 参数化（缺省 = 原值「hub/slot-closed」逐字节不变；
   * 清除面按语义带原因——requester-session-gone / root-withdrew / caller-withdrew）。
   */
  private def closeInDb(
    requestId: String,
    closedBy: String = "hub",
    closeReason: String = "slot-closed"
  ): IO[Unit] =
    dbHandle match
      case Some(h) =>
        val now = System.currentTimeMillis()
        (h.closePending(
          PendingStream.Permission,
          requestId,
          closedBy = closedBy,
          closeReason = closeReason,
          now = now
        ) *>
          h.closePending(PendingStream.Ask, requestId, closedBy = closedBy, closeReason = closeReason, now = now)).void
          .handleErrorWith(e =>
            logger.warn(s"PendingAskLedger db closePending failed requestId=$requestId: ${e.getMessage}")
          )
      case None => IO.unit

  /** 只读清点（boot 对账 / 诊断）。 */
  def load(): IO[List[Entry]] = IO.blocking(synchronized(readEntries()))

  /** 只读：未闭条目查询（fix3618 清除面/撤回面的前置判定——文件面是权威镜像）。 */
  def findOpen(requestId: String): IO[Option[Entry]] =
    IO.blocking(synchronized(readEntries().find(_.requestId == requestId)))
      .handleErrorWith(e =>
        logger.warn(s"PendingAskLedger.findOpen failed requestId=$requestId: ${e.getMessage}").as(None)
      )

  /**
   * fix3618 清除面：删一条持久条目（文件删行 + db 闭单，语义带原因）+ 一行审计
   * （event=ask-cleared，带 id/原 root/请求方/原因）。幂等；返回**清除前**条目
   * （None = 本无未闭条目，调用方回落原语义）。db 闭单失败不吞审计——审计先行
   * 于闭单（顺序：文件 → 审计 → db），任一腿失败只 WARN，绝不影响调用链。
   */
  def withdraw(requestId: String, closedBy: String, closeReason: String): IO[Option[Entry]] =
    IO.blocking {
      synchronized {
        val current = readEntries()
        current.find(_.requestId == requestId) match
          case Some(entry) =>
            writeEntries(current.filterNot(_.requestId == requestId))
            Some(entry)
          case None => None
      }
    }.handleErrorWith(e =>
      logger.warn(s"PendingAskLedger.withdraw failed requestId=$requestId: ${e.getMessage}").as(None)
    ).flatMap {
      case Some(entry) =>
        audit
          .info(
            s"event=ask-cleared requestId=$requestId kind=${entry.kind} rootSessionId=${entry.rootSessionId} " +
              s"sourceSession=${entry.sourceSession} sourceAgent=${entry.sourceAgent} " +
              s"reason=$closeReason closedBy=$closedBy"
          )
          .handleErrorWith(_ => IO.unit) *>
          closeInDb(requestId, closedBy = closedBy, closeReason = closeReason).as(Some(entry))
      case None => IO.pure(None)
    }

  // ── 文件面（原子 tmp+rename，AskUserSecretSink.atomicWriteJson 先例）────────
  // 类内私有：path 是实例字段，读写必须随实例走（单例账本、测试临时根各一实例）。

  private def readEntries(): List[Entry] =
    Try(os.read(path))
      .map(raw => io.circe.parser.parse(raw).map(PendingAskLedger.fromJsonList).getOrElse(Nil))
      .getOrElse(Nil)

  private def writeEntries(entries: List[Entry]): Unit =
    val payload = Json.obj(
      "version" -> Json.fromInt(1),
      "updatedAt" -> Json.fromLong(System.currentTimeMillis()),
      "asks" -> entries.map { e =>
        Json.obj(
          "requestId" -> e.requestId.asJson,
          "kind" -> e.kind.asJson,
          "rootSessionId" -> e.rootSessionId.asJson,
          "sourceSession" -> e.sourceSession.asJson,
          "sourceAgent" -> e.sourceAgent.asJson,
          "firstQuestion" -> e.firstQuestion.asJson,
          "createdAt" -> e.createdAt.asJson,
          "payload" -> e.payload
        )
      }.asJson
    )
    val tmp = path / os.up / s".${path.last}.tmp-${java.util.UUID.randomUUID().toString.take(8)}"
    try
      os.write.over(tmp, payload.spaces2 + "\n", createFolders = true)
      Files.move(tmp.toNIO, path.toNIO, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    finally
      try Files.deleteIfExists(tmp.toNIO)
      catch case _: Throwable => ()
  end writeEntries

  // ── boot 对账（GatewayMain boot 链，listen 前恰一次）────────────────────

  /**
   * @param broadcast     全量 WS 广播（生产 = wsHub.broadcast）
   * @param appendReceipt (rootSessionId, System 行) —— 往会话历史追加过期回执行
   * @param requesterGone fix3618 死会话判定面：`sourceSession → IO[Option[String]]`。
   *   Some(detail) = 请求方会话**已终态／查无此会话**（detail 供审计）；None = 存活
   *   或判据外（**保守保留**——判定依据绝不是「重启过」或「年龄大」，迟到答复/复活
   *   会话语义不破）。缺省恒 None = 现行行为（重装），既有调用点/测试零改动。
   */
  def bootReconcile(
    broadcast: Json => IO[Unit],
    appendReceipt: (String, UiMessage) => IO[Unit],
    retireAskTodo: String => IO[Unit] = _ => IO.unit,
    requesterGone: String => IO[Option[String]] = _ => IO.pure(None)
  ): IO[Report] =
    for
      entries <- load().handleErrorWith(_ => IO.pure(Nil))
      entriesById = entries.map(e => e.requestId -> e).toMap
      // db 面先行（D-8 重水合）：permission 重装 + ask 按请求方死活分流（存活重挂 +
      // 保留完整载荷于台账以支撑跨多次重启；终态/查无过期关闭）。
      dbPlan <- recoverDbPendingD8(broadcast, appendReceipt, retireAskTodo, requesterGone, entriesById)
      now = System.currentTimeMillis()
      // D-11 双读去重：已被 db 面处置的单（ask 已闭 / ask 已重挂 / permission 已重装）
      // 不再走 legacy 腿；未入 db 的条目（如第二次重启时 db 行已在首次重启闭单）走
      // legacy 腿：请求方死则过期关闭，请求方活则重装回 hub 并保留完整载荷。
      legacy = entries.filterNot(e => dbPlan.handledIds.contains(e.requestId))
      verdicts <- legacy.traverse { e =>
        requesterGone(e.sourceSession).attempt.map {
          case Right(v) => e -> v
          case Left(err) =>
            logger.warn(s"requesterGone probe failed for ${e.requestId}: ${err.getMessage} — retained")
            e -> None
        }
      }
      (legacyClose, legacyKeep) = verdicts.partition(_._2.isDefined)
      _ <- legacyClose.traverse_ { case (e, goneDetail) =>
        val ageH = "%.1f".format((now - e.createdAt) / 3600000.0)
        // ① 广播关卡帧（reason="expired-orphan" —— 前端 main.js 映射专用过期文案；
        //    旧前端忽略未知 reason 键，回落来源关闭文案，兼容矩阵不破）。
        broadcast(
          Json.obj(
            "type" -> "askUserClosed".asJson,
            "sessionId" -> e.rootSessionId.asJson,
            "requestId" -> e.requestId.asJson,
            "sourceSession" -> e.sourceSession.asJson,
            "reason" -> "expired-orphan".asJson
          )
        ) *>
          // ② 持久回执行：历史重载的 pending 判据结构性失效（askUser 行不再是
          // 「最后一条真实消息」）。best-effort——落盘失败不拦广播与清账。
          appendReceipt(
            e.rootSessionId,
            UiMessage.System(
              s"问题已过期关闭（引擎重启孤儿对账）：提问方已随上次引擎重启结束，回答通道失效 — " +
                s"requestId=${e.requestId}，来源 ${e.sourceAgent}/${e.sourceSession}，挂起 ${ageH}h",
              None,
              Some(Json.obj("requestId" -> e.requestId.asJson, "expiredKind" -> "restart-orphan".asJson))
            )
          ).handleErrorWith(err =>
            logger.warn(s"ask-expired receipt append failed requestId=${e.requestId}: ${err.getMessage}")
          ) *>
          // ②b 待办分家批：AskUser 镜像条目随行销账（幂等；AskUser kind 以外
          // 未入过待办面 ⇒ retire 天然 no-op，无需 kind 闸）。
          retireAskTodo(e.requestId).handleErrorWith(err =>
            logger.warn(s"ask-expired todo retire failed requestId=${e.requestId}: ${err.getMessage}")
          ) *>
          // ③ 审计（清点面：谁、多久、怎么处置）。
          audit
            .info(
              s"event=ask-expired requestId=${e.requestId} kind=${e.kind} rootSessionId=${e.rootSessionId} " +
                s"sourceSession=${e.sourceSession} sourceAgent=${e.sourceAgent} ageHours=$ageH " +
                s"reason=expired-orphan detail=${goneDetail.getOrElse("-")}"
            )
            .handleErrorWith(_ => IO.unit)
      }
      legacyRehung <- legacyKeep
        .traverse { case (e, _) =>
          if e.kind == PendingRecord.KindPluginMount then IO.pure(0)
          else
            reinstallSink match
              case Some(sink) =>
                val ageH = "%.1f".format((now - e.createdAt) / 3600000.0)
                audit
                  .info(
                    s"event=ask-rehung requestId=${e.requestId} kind=${e.kind} " +
                      s"rootSessionId=${e.rootSessionId} sourceSession=${e.sourceSession} " +
                      s"sourceAgent=${e.sourceAgent} ageHours=$ageH reason=requester-alive source=ledger"
                  )
                  .handleErrorWith(_ => IO.unit) *>
                  (sink ! InteractionHubCommand.Request(rebuiltRequestFromEntry(e))).void
                    .as(1)
                    .handleErrorWith(err =>
                      logger
                        .warn(s"ledger pending ask rehang tell failed requestId=${e.requestId}: ${err.getMessage}")
                        .as(0)
                    )
              case None => IO.pure(0)
        }
        .map(_.sum)
      // 清账只清已处置的；存活请求方条目（含 db 面首次重挂与 legacyKeep）留档以支撑多次重启。
      retained = (dbPlan.rehungEntries ++ legacyKeep.map(_._1)).foldLeft(List.empty[Entry]) { (acc, e) =>
        if acc.exists(_.requestId == e.requestId) then acc else acc :+ e
      }
      _ <- IO.blocking(synchronized(writeEntries(retained)))
      totalRehung = dbPlan.rehung + legacyRehung
      _ <-
        if entries.nonEmpty || dbPlan.reinstalled > 0 || dbPlan.askExpired > 0 || dbPlan.cleared > 0 ||
          totalRehung > 0 || legacyKeep.nonEmpty
        then
          logger.info(
            s"Pending-ask boot reconcile: expired-closed ${legacyClose.size} legacy ask(s) " +
              s"(ages ${legacyClose.map { case (e, _) => "%.1f".format((now - e.createdAt) / 3600000.0) }.mkString(", ")}h), " +
              s"retained-alive-requester=${retained.size} (rehung=$legacyRehung); " +
              s"db face (D-8): reinstalled=${dbPlan.reinstalled} permission card(s), " +
              s"cleared=${dbPlan.cleared} dead-requester card(s), ask-expired=${dbPlan.askExpired}, " +
              s"ask-rehung=${dbPlan.rehung}"
          )
        else logger.info("Pending-ask boot reconcile: 0 leftover(s)")
    yield Report(
      inspected = entries.size,
      closed = legacyClose.size,
      dbReinstalled = dbPlan.reinstalled,
      dbAskExpired = dbPlan.askExpired,
      dbCleared = dbPlan.cleared,
      dbAskRehung = totalRehung
    )

  // ── D-8 db 重水合执行腿 ─────────────────────────────────────────────────

  /**
   * db 面一次对账的动作单（handledIds = 已处置的 requestId 集——legacy 腿去重用；
   * fix3618：cleared = 死请求方条目清除数——不再重装、db 已闭单；
   * llm-silent-recovery 批：rehung = 存活请求方的 ask 重挂数——不关单、卡重建回 hub）。
   */
  private final case class DbBootPlan(
    handledIds: Set[String],
    reinstalled: Int,
    askExpired: Int,
    cleared: Int,
    rehung: Int = 0,
    rehungEntries: List[Entry] = Nil
  )

  /**
   * D-8 工作默认执行腿：permission（Permission/McpPermission）未闭单**重装回 hub**
   * （数据面恢复：卡可答、答则闭单——不复活会话身份，等待方随旧进程亡故）；
   * ask（AskUser）未闭单**过期关闭**（db 终态行由 [[nebflow.db.DbHandle.recoverPendingD8]]
   * 追加，V6 孤儿 ask == 0）+ 广播/回执/待办销账/审计（与 legacy 对账同族语义）。
   * fix3618：请求方会话已终态／查无此会话的未闭 permission 单**不再重装**——清除
   * （db 闭单 reason=requester-session-gone + 广播 + 回执行 + 待办销账 + 审计）；
   * 请求方仍非终态的条目原样重装（存活 ⇒ 迟到答复/复活会话仍可被唤醒）。PluginMount
   * 维持「留库不装卡」既有语义（本批不触碰）。
   * best-effort：db 面失败 ⇒ WARN + 空 plan（legacy 腿全量兜底，行为回落接线前）。
   */
  private def recoverDbPendingD8(
    broadcast: Json => IO[Unit],
    appendReceipt: (String, UiMessage) => IO[Unit],
    retireAskTodo: String => IO[Unit],
    requesterGone: String => IO[Option[String]],
    entriesById: Map[String, Entry]
  ): IO[DbBootPlan] =
    dbHandle match
      case None => IO.pure(DbBootPlan(Set.empty, 0, 0, 0))
      case Some(h) =>
        h.recoverPendingD8().attempt.flatMap {
          case Left(e) =>
            logger
              .warn(
                s"db pending recovery (D-8) failed — pending 面不可再生，单留库待核" +
                  s"（若已隔离见 .corrupt-* 旁档）: ${e.getMessage}"
              )
              .as(DbBootPlan(Set.empty, 0, 0, 0))
          case Right(plan) =>
            // llm-silent-recovery 批（2026-12-02 · 作者设计令 + 00:27 报障）：ask 未闭单
            // **不再无条件过期关**——与 fix3618 的 permission 腿同一判据分流：
            // requesterGone=Some（提问方终态/查无）⇒ 过期关（原语义逐字节保留）；
            // None（存活/判据外——根会话/自定义 Bot/temp 跨重启会被恢复）⇒ **重新挂起**
            // （优先使用 pending-asks.json 的完整 payload 重建，不往历史追加系统消息以免
            // 污染对话流或破坏 findLastRealMessage，并保留台账条目以支撑多次重启）。
            val askExpired = plan.expiredAsks.traverse { row =>
              val ageH = "%.1f".format((System.currentTimeMillis() - row.createdAt) / 3600000.0)
              requesterGone(row.sourceSession).flatMap {
                case Some(detail) =>
                  broadcast(
                    Json.obj(
                      "type" -> "askUserClosed".asJson,
                      "sessionId" -> row.rootSessionId.asJson,
                      "requestId" -> row.requestId.asJson,
                      "sourceSession" -> row.sourceSession.asJson,
                      "reason" -> "expired-orphan".asJson
                    )
                  ) *>
                    appendReceipt(
                      row.rootSessionId,
                      UiMessage.System(
                        s"问题已过期关闭（引擎重启孤儿对账）：提问方已随上次引擎重启结束，回答通道失效 — " +
                          s"requestId=${row.requestId}，来源 ${row.sourceAgent}/${row.sourceSession}，挂起 ${ageH}h",
                        None,
                        Some(Json.obj("requestId" -> row.requestId.asJson, "expiredKind" -> "restart-orphan".asJson))
                      )
                    ).handleErrorWith(err =>
                      logger.warn(s"ask-expired receipt append failed requestId=${row.requestId}: ${err.getMessage}")
                    ) *>
                    retireAskTodo(row.requestId).handleErrorWith(err =>
                      logger.warn(s"ask-expired todo retire failed requestId=${row.requestId}: ${err.getMessage}")
                    ) *>
                    audit
                      .info(
                        s"event=ask-expired requestId=${row.requestId} kind=${row.kind} rootSessionId=${row.rootSessionId} " +
                          s"sourceSession=${row.sourceSession} sourceAgent=${row.sourceAgent} ageHours=$ageH " +
                          s"reason=expired-orphan detail=$detail source=db-pending"
                      )
                      .handleErrorWith(_ => IO.unit)
                      .as((row.requestId, true, Option.empty[Entry]))
                case None =>
                  // 请求方存活/判据外 ⇒ 重新挂起（mayReinstallAsOrdinaryCard 同闸；
                  // hub sink 缺席 = 单留库不丢，同 permission 腿语义）。
                  if !PendingAskLedger.mayReinstallAsOrdinaryCard(row) then
                    logger
                      .warn(s"mount approval recovery unavailable; retained without card requestId=${row.requestId}")
                      .as((row.requestId, false, Option.empty[Entry]))
                  else
                    val entryOpt = entriesById.get(row.requestId)
                    val req = rebuiltRequest(row, entryOpt)
                    val retainedEntry = entryOpt.getOrElse(
                      Entry(
                        requestId = row.requestId,
                        kind = row.kind,
                        rootSessionId = row.rootSessionId,
                        sourceSession = row.sourceSession,
                        sourceAgent = row.sourceAgent,
                        firstQuestion = row.firstQuestion,
                        createdAt = row.createdAt,
                        payload = req.payload
                      )
                    )
                    reinstallSink match
                      case Some(sink) =>
                        audit
                          .info(
                            s"event=ask-rehung requestId=${row.requestId} kind=${row.kind} " +
                              s"rootSessionId=${row.rootSessionId} sourceSession=${row.sourceSession} " +
                              s"sourceAgent=${row.sourceAgent} ageHours=$ageH reason=requester-alive source=db-pending"
                          )
                          .handleErrorWith(_ => IO.unit) *>
                          (sink ! InteractionHubCommand.Request(req)).void
                            .as((row.requestId, false, Some(retainedEntry)))
                            .handleErrorWith(err =>
                              logger
                                .warn(
                                  s"db pending ask rehang tell failed requestId=${row.requestId}: ${err.getMessage}"
                                )
                                .as((row.requestId, false, Some(retainedEntry)))
                            )
                      case None =>
                        logger
                          .warn(
                            s"db pending ask rehang skipped (hub sink 未注册——InteractionHub 未装配): 单留库不丢 " +
                              s"requestId=${row.requestId}"
                          )
                          .as((row.requestId, false, Some(retainedEntry)))
              }
            }
            // fix3618：重装腿按请求方死活分流——死（终态/查无）⇒ 清除；活 ⇒ 重装。
            // 逐行返回 (重装数, 清除数)，末尾合计进 DbBootPlan。
            val reinstall = plan.reinstall.traverse { row =>
              if !PendingAskLedger.mayReinstallAsOrdinaryCard(row) then
                logger
                  .warn(s"mount approval recovery unavailable; retained without card requestId=${row.requestId}")
                  .as((0, 0))
              else
                requesterGone(row.sourceSession).flatMap {
                  case Some(detail) =>
                    val now = System.currentTimeMillis()
                    val ageH = "%.1f".format((now - row.createdAt) / 3600000.0)
                    // ① db 闭单（清除持久面；两流都试，幂等同 closeInDb 语义）。
                    closeInDb(row.requestId, closedBy = "boot-reconcile", closeReason = "requester-session-gone") *>
                      // ② 关卡帧广播（前端既有 askUserClosed 消费点；reason 新值未知
                      //    键回落来源关闭文案，兼容矩阵不破）。
                      broadcast(
                        Json.obj(
                          "type" -> "askUserClosed".asJson,
                          "sessionId" -> row.rootSessionId.asJson,
                          "requestId" -> row.requestId.asJson,
                          "sourceSession" -> row.sourceSession.asJson,
                          "reason" -> "requester-session-gone".asJson
                        )
                      ) *>
                      // ③ 原 root 会话历史回执行（历史重载不再以可作答形态复活）。
                      appendReceipt(
                        row.rootSessionId,
                        UiMessage.System(
                          s"审批请求已清除（引擎启动对账）：提问方会话已终态／不存在（$detail），" +
                            s"持久条目已删除，重启不再重装 — requestId=${row.requestId}，" +
                            s"来源 ${row.sourceAgent}/${row.sourceSession}，原 root ${row.rootSessionId}，挂起 ${ageH}h",
                          None,
                          Some(
                            Json
                              .obj(
                                "requestId" -> row.requestId.asJson,
                                "expiredKind" -> "requester-session-gone".asJson
                              )
                          )
                        )
                      ).handleErrorWith(err =>
                        logger.warn(s"ask-cleared receipt append failed requestId=${row.requestId}: ${err.getMessage}")
                      ) *>
                      // ④ 待办镜像销账（幂等）。
                      retireAskTodo(row.requestId).handleErrorWith(err =>
                        logger.warn(s"ask-cleared todo retire failed requestId=${row.requestId}: ${err.getMessage}")
                      ) *>
                      // ⑤ 审计一行（id / 原 root / 原因 / 判定 detail）。
                      audit
                        .info(
                          s"event=ask-cleared requestId=${row.requestId} kind=${row.kind} " +
                            s"rootSessionId=${row.rootSessionId} sourceSession=${row.sourceSession} " +
                            s"sourceAgent=${row.sourceAgent} ageHours=$ageH reason=requester-session-gone " +
                            s"detail=$detail source=db-pending"
                        )
                        .handleErrorWith(_ => IO.unit)
                        .as((0, 1))
                  case None =>
                    // 请求方存活/判据外 ⇒ 现行重装语义逐字节保留（优先使用完整 payload）。
                    reinstallSink match
                      case Some(sink) =>
                        (sink ! InteractionHubCommand.Request(rebuiltRequest(row, entriesById.get(row.requestId)))).void
                          .as((1, 0))
                          .handleErrorWith(err =>
                            logger
                              .warn(s"db pending reinstall tell failed requestId=${row.requestId}: ${err.getMessage}")
                              .as((0, 0))
                          )
                      case None =>
                        logger
                          .warn(
                            s"db pending reinstall skipped (hub sink 未注册——InteractionHub 未装配): 单留库不丢 requestId=${row.requestId}"
                          )
                          .as((0, 0))
                }
            }
            (askExpired
              .flatMap { askRows =>
                val closedIds = askRows.map(_._1)
                val outcomes = askRows.map(_._2)
                val retainedAsks = askRows.flatMap(_._3)
                val closedN = outcomes.count(identity)
                val rehungN = outcomes.size - closedN
                reinstall.map { rows =>
                  val (ri, cl) = rows.unzip
                  (ri.sum, cl.sum, closedIds.toSet, closedN, rehungN, retainedAsks)
                }
              })
              .flatMap { case (reinstalledN, clearedN, handledAskIds, closedN, rehungN, retainedAsks) =>
                logger
                  .info(
                    s"db pending recovery (D-8): reinstalled=$reinstalledN permission card(s), " +
                      s"cleared=$clearedN dead-requester card(s), ask-expired-closed=$closedN, ask-rehung=$rehungN"
                  )
                  .as(
                    DbBootPlan(
                      // 重挂的 ask 同入 handledIds——legacy 腿按 requestId 去重，不得双处置。
                      plan.reinstall.map(_.requestId).toSet ++ handledAskIds,
                      reinstalledN,
                      closedN,
                      clearedN,
                      rehungN,
                      retainedAsks
                    )
                  )
              }
        }

  /**
   * 重装卡请求（降级数据面）：payload 不可再生（db 只存摘要）⇒ 以 firstQuestion
   * 重建最小可答卡——Permission/McpPermission 的答复判据只看 answer 形状
   * （`answerCompletes`：`approved: Boolean`），不依赖原 payload ⇒ 用户可答、
   * 答则闭单（hub 槽位 + db 决议行 + 待办销账全链收口）。
   *
   * llm-silent-recovery 批（2026-12-02）：kind 感知扩到 AskUser——重挂腿的 ask
   * 走同款降级重建（答复判据 `answers` 非空即完成；最小载荷无秘密题 ⇒ 秘密槽
   * fail-closed 守卫天然不触发）。replyTo=None：提问方 actor 随旧进程亡故，
   * 答复经 hub 闭单 + db 决议行落档（permission 腿同款语义）。
   */
  private def hasFullPayload(payload: Json): Boolean =
    payload != Json.obj() && payload.asObject.exists(_.nonEmpty)

  private def fallbackPayload(firstQuestion: String): Json =
    Json.obj(
      "reinstalledFromRestart" -> Json.fromBoolean(true),
      "items" -> Json.arr(Json.obj("question" -> Json.fromString(firstQuestion)))
    )

  private def rebuiltRequest(row: PendingRecord, fullEntry: Option[Entry] = None): InteractionRequest =
    val kind = row.kind match
      case PendingRecord.KindAskUser => InteractionKind.AskUser
      case PendingRecord.KindMcpPermission => InteractionKind.McpPermission
      case _ => InteractionKind.Permission
    val payload = fullEntry.map(_.payload).filter(hasFullPayload).getOrElse(fallbackPayload(row.firstQuestion))
    InteractionRequest(
      requestId = row.requestId,
      kind = kind,
      payload = payload,
      reply = kind match
        case InteractionKind.AskUser => InteractionReply.AskUserReply(None)
        case InteractionKind.McpPermission =>
          InteractionReply.McpPermissionReply(Deferred.unsafe[IO, nebflow.shared.McpPermissionAnswer])
        case _ => InteractionReply.PermissionReply(Deferred.unsafe[IO, Boolean]),
      rootSessionId = row.rootSessionId,
      sourceAgent = row.sourceAgent,
      sourceSession = row.sourceSession
    )
  end rebuiltRequest

  private def rebuiltRequestFromEntry(e: Entry): InteractionRequest =
    val kind = e.kind match
      case PendingRecord.KindAskUser => InteractionKind.AskUser
      case PendingRecord.KindMcpPermission => InteractionKind.McpPermission
      case _ => InteractionKind.Permission
    val payload = if hasFullPayload(e.payload) then e.payload else fallbackPayload(e.firstQuestion)
    InteractionRequest(
      requestId = e.requestId,
      kind = kind,
      payload = payload,
      reply = kind match
        case InteractionKind.AskUser => InteractionReply.AskUserReply(None)
        case InteractionKind.McpPermission =>
          InteractionReply.McpPermissionReply(Deferred.unsafe[IO, nebflow.shared.McpPermissionAnswer])
        case _ => InteractionReply.PermissionReply(Deferred.unsafe[IO, Boolean]),
      rootSessionId = e.rootSessionId,
      sourceAgent = e.sourceAgent,
      sourceSession = e.sourceSession
    )
  end rebuiltRequestFromEntry

end PendingAskLedger

object PendingAskLedger:

  private[agent] def mayReinstallAsOrdinaryCard(row: PendingRecord): Boolean =
    row.kind != PendingRecord.KindPluginMount

  /**
   * 台账条目（hub 槽位的持久投影；payload 不落旧档——卡片渲染面由会话历史承担）。
   * `payload` 属 db 接线第一阶新增：**只进内存与 db 开单摘要**（旧档 7 字段面
   * 零变化——writeEntries 显式字段，fromJson 只解 7 字段）。
   */
  final case class Entry(
    requestId: String,
    kind: String,
    rootSessionId: String,
    sourceSession: String,
    sourceAgent: String,
    firstQuestion: String,
    createdAt: Long,
    payload: Json = Json.obj()
  )

  object Entry:

    /**
     * hub `Request` 处的单一构造点（excerpt 由调用方给——InteractionHub 已有
     *  `firstQuestionExcerpt` 单点）。
     */
    def of(req: InteractionRequest, firstQuestion: String): Entry =
      Entry(
        requestId = req.requestId,
        kind = req.kind.toString,
        rootSessionId = req.rootSessionId,
        sourceSession = req.sourceSession,
        sourceAgent = req.sourceAgent,
        firstQuestion = firstQuestion,
        createdAt = System.currentTimeMillis(),
        payload = req.payload
      )

    def fromJson(j: Json): Option[Entry] =
      val c = j.hcursor
      for
        rid <- c.downField("requestId").as[String].toOption
        kind = c.downField("kind").as[String].toOption.getOrElse("")
        root = c.downField("rootSessionId").as[String].toOption.getOrElse("")
        src = c.downField("sourceSession").as[String].toOption.getOrElse("")
        agent = c.downField("sourceAgent").as[String].toOption.getOrElse("")
        question = c.downField("firstQuestion").as[String].toOption.getOrElse("")
        createdAt = c.downField("createdAt").as[Long].toOption.getOrElse(0L)
        payload = c.downField("payload").focus.getOrElse(Json.obj())
      yield Entry(rid, kind, root, src, agent, question, createdAt, payload)

  end Entry

  final case class Report(
    inspected: Int,
    closed: Int,
    /** db 面 D-8：重装回 hub 的 permission 卡数（0 = db 未接线/无残留）。 */
    dbReinstalled: Int = 0,
    /** db 面 D-8：过期关闭的 ask 数（终态行已入库，V6 孤儿 ask==0）。 */
    dbAskExpired: Int = 0,
    /** db 面 D-8（fix3618）：死请求方条目清除数（不重装，db 闭单 reason=requester-session-gone）。 */
    dbCleared: Int = 0,
    /** db 面（llm-silent-recovery 批 2026-12-02）：存活请求方的 ask 重挂数（不关单、卡重建回 hub）。 */
    dbAskRehung: Int = 0
  ):

    def summary: String =
      s"inspected=$inspected expiredClosed=$closed dbReinstalled=$dbReinstalled dbCleared=$dbCleared " +
        s"dbAskExpired=$dbAskExpired dbAskRehung=$dbAskRehung"

    /**
     * 相等语义按**旧两字段面**比较（db 面读数经 `summary` 暴露）：既有机械
     * `assertEquals(report, Report(inspected=2, closed=2))` 在 db 腿产出增量时
     * 不得变红（零回归纪律——形状兼容性优先于全字段 case-class 相等）。
     */
    override def equals(other: Any): Boolean = other match
      case r: Report => inspected == r.inspected && closed == r.closed
      case _ => false
    override def hashCode(): Int = (inspected, closed).hashCode()

  end Report

  /** 文件形状解析（纯函数，spec 可直接消费）。 */
  def fromJsonList(j: Json): List[Entry] =
    j.hcursor.downField("asks").as[List[Json]].toOption.getOrElse(Nil).flatMap(Entry.fromJson)

end PendingAskLedger
