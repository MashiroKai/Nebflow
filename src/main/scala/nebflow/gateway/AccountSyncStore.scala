package nebflow.gateway

import io.circe.{Json, JsonObject}
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.core.root.{RootLadder, RootLayer}
import nebflow.shared.{NebflowLogger, PathUtil}

import java.util.concurrent.locks.ReentrantLock

/**
 * 账号级同步面的存储与协议核（去主机化 · 期 3-A，设计稿
 * `去主机化与设备级控制台设计__20261205_123212.md` §6.5 / §6.6；作者 2026-12-05 14:51
 * 裁定「分钟级」）。
 *
 * == 条目键形态（设计稿留给本批自定的实现决策，此处定死）==
 * **复合键 `<族>:<归一化自然名>`**，不用代理 `id`：
 *   - 族（family）= `favorites` / `secrets` / `panel`，闭合枚举，不走后端注册；
 *   - 自然名对该族本就是唯一标识：收藏 = 归一化绝对路径（与
 *     [[CanvasFavoritesRoutes]] 的 `canonicalFavKey` 同一份实现，Windows 盘符/UNC
 *     大小写与分隔符归一）、密钥条目 = 密钥名（`aliyun-oss` 这类标识符，从不是值）、
 *     面板配置 = 页签 id；
 *   - 键由客户端与服务端**各自可算**（`keyOf`），所以墓碑能按同一键寻址、离线设备
 *     补发时不需要服务端先分配 id，也不存在「迁移旧数据要补 id」的一步。
 * 不选代理 `id` 的理由：`canvas-favorites.json` 现存条目没有 `id` 字段，代理 id 会
 * 逼出一轮 id 回填迁移，且同一份收藏在两台设备上会各自生成不同 id ⇒ 幂等与墓碑
 * 立刻失效。复合键的代价写在 [[parseKey]]：只在第一个 `:` 处切分，名字里允许 `:`
 * （Windows 盘符路径必然含 `:`）。
 *
 * == 冲突与墓碑（设计 §6.5）==
 *   - 同一键两端都改：按 `updatedAt` 末写胜；`updatedAt` 相同时按 `deviceId`
 *     字典序大者胜，再相同按 `idem` —— **全序确定，与到达顺序无关**（这是「双设备
 *     并发写有确定结果」的判据）；
 *   - 删除即墓碑（`deletedAt`），墓碑与条目同样参与增量下发；`deletedAt >= 本地
 *     updatedAt` ⇒ 删除优先（**离线超期重连也不复活**，见 [[purgeExpired]]）；
 *   - 落败的一版不静默丢弃：进 `history`（每键上限 [[MaxHistoryPerKey]] 条），
 *     `GET /api/account/sync/history` 可直接取出双版本供前端展示。
 *
 * == 保留期与清理 ==
 * 墓碑保留 [[TombstoneRetentionDays]] 天。超期**只退役载荷与历史**（`retired: true`，
 * payload 置空、history 清空），键与 `deletedAt` 留在档里继续压住复活——清理触发点是
 * 「每次读/写打开档案时」（[[open]] / [[append]]），读数见 [[statsOf]] 的
 * `retiredTombstones` / `retainedTombstones` / `historyRows` 与一条 WARN。
 *
 * == 存储面（复用现役账号层，不新造数据库引擎）==
 * `<dataRoot>/account-sync.json`，经 [[AtomicJson.writeSyncRestricted]] 落盘（临时文件
 * + ATOMIC_MOVE；tmp 从第一字节起就是 `rw-------`，同 `secrets/` 与 `nebflow.json`
 * 的凭据面）。`dataRoot` 就是 [[RootLayer]] 的**账号层根**（已登录时
 * `accounts/<dir>/`，见 `nebflow.core.root.RootLadder`）⇒ 同一台机器上的另一个账号读
 * 不到本账号的同步档，无需在文件里再做一次账号隔离；`account` 字段只为审计与
 * `/history` 的错键诊断留痕。选它而不是 SQLite/PG：现役账号数据面（`profile.json`、
 * `canvas-favorites.json`、`canvas_tabs.json`、`secrets-meta.json`）全是这一种
 * 「账号根下的原子 JSON」，体积 KB 级，引入第二个存储引擎只会多一份备份/迁移/权限面。
 *
 * 🔴 KEK 永不上行：`secrets` 族的 payload 走白名单归一（[[sanitizePayload]]），只留
 * 密文封套与 KDF 参数（`ciphertext` / `nonce` / `tag` / `alg` / `kdf` / `kekVersion`
 * / `aad`），口令派生出来的 KEK 只在设备引擎进程里，客户端即便把它塞上来也会被丢弃
 * 并在响应 `stripped` 里点名。
 */
private[gateway] object AccountSyncStore:

  private val logger = NebflowLogger.forName("nebflow.account-sync")

  /** 挡案 schema（写死；解码只认本值，异值按空档起步）。 */
  val SchemaVersion: Int = 1

  /** 挡案文件名（落在账号层根上）。 */
  val StoreFileName: String = "account-sync.json"

  /** 四族：收藏 / 密钥密文条目 / 面板配置 / LLM 配置（含 M1 账号 E2EE 同步）。 */
  val Families: Vector[String] = Vector("favorites", "secrets", "panel", "llm_config")

  def isFamily(s: String): Boolean = Families.contains(s)

  /** 墓碑保留期（天）——设计 §6.5「墓碑保留 90 天」。 */
  val TombstoneRetentionDays: Int = 90

  def TombstoneRetentionMs: Long = TombstoneRetentionDays.toLong * 24L * 60L * 60L * 1000L

  /** 每键保留的历史版本上限（双版本可查，不无限长）。 */
  val MaxHistoryPerKey: Int = 8

  /** 单条 payload 上限（字符数；密文封套是 KB 级，64KiB 已远超）。 */
  val MaxPayloadChars: Int = 64 * 1024

  /** 每族活跃（未删除）条目上限。收藏与现役单机档同额（[[CanvasFavoritesRoutes.MaxEntries]]）。 */
  def maxEntriesOf(family: String): Int = if family == "favorites" then CanvasFavoritesRoutes.MaxEntries else 512

  /** `secrets` payload 的白名单——KEK 不在这份名单里，所以它永远上不去。 */
  val SecretsPayloadFields: Set[String] =
    Set("ciphertext", "nonce", "tag", "alg", "kdf", "kekVersion", "aad")

  // ── 键 ─────────────────────────────────────────────────────────────────

  private def validName(name: String): Boolean =
    name.nonEmpty && name.length <= 512 && !name.exists(c => c.isControl)

  /**
   * 自然名归一（按族）。收藏走 [[CanvasFavoritesRoutes.canonicalFavKey]]（同一份实现，
   * 禁第二套归一）；其余族只 trim（标识符本身无归一空间）。
   */
  private def canonicalName(family: String, raw: String): String =
    val trimmed = raw.trim
    if trimmed.isEmpty then ""
    else if family == "favorites" then CanvasFavoritesRoutes.canonicalFavKey(trimmed)
    else trimmed

  /** `<族>:<归一化自然名>`；`None` = 族不认识或名字非法。 */
  def canonicalize(family: String, raw: String): Option[(String, String)] =
    if !isFamily(family) then None
    else
      val name = canonicalName(family, raw)
      if !validName(name) then None else Some(name -> keyOf(family, name))

  def keyOf(family: String, name: String): String = s"$family:$name"

  /** 反解条目键：只在**第一个** `:` 处切分（名字里允许 `:`，例如 `c:/docs/a.md`）。 */
  def parseKey(key: String): Option[(String, String)] =
    val i = key.indexOf(':')
    if i <= 0 || i == key.length - 1 then None
    else
      val family = key.take(i)
      val name = key.drop(i + 1)
      if isFamily(family) && validName(name) then Some(family -> name) else None

  // ── 文档模型 ───────────────────────────────────────────────────────────

  private[gateway] final case class Entry(
    key: String,
    family: String,
    name: String,
    updatedAt: Long,
    deviceId: String,
    idem: String,
    payload: Json,
    deletedAt: Option[Long],
    rev: Long,
    seq: Long,
    history: Vector[Json] = Vector.empty,
    retired: Boolean = false
  ):
    def op: String = if deletedAt.isDefined then "delete" else "upsert"

  private[gateway] final case class Doc(
    schema: Int,
    account: String,
    version: Long,
    seq: Long,
    entries: Map[String, Entry]
  )

  /** 一条待写条目（路由层归一后的形态；`key` 必须已过 [[canonicalize]]）。 */
  final case class Incoming(
    key: String,
    family: String,
    name: String,
    op: String,
    updatedAt: Long,
    deviceId: String,
    idem: String,
    payload: Json,
    deletedAt: Option[Long]
  )

  final case class WriteResult(key: String, outcome: String, rev: Long, seq: Long)

  def emptyDoc(account: String): Doc = Doc(SchemaVersion, account, 0L, 0L, Map.empty)

  // ── payload 归一（secrets 白名单） ──────────────────────────────────────

  /**
   * 按族归一 payload。`secrets` 只留 [[SecretsPayloadFields]]（KEK 与任何未知字段
   * 一律丢弃，丢弃的字段名回给调用方以示「没静默吞掉一个值」）；其余族原样透传。
   * 空 payload ⇒ `Json.Null`（墓碑形态）。
   */
  def sanitizePayload(family: String, payload: Json): (Json, List[String]) =
    if family != "secrets" then (payload, Nil)
    else
      payload.asObject match
        case None => (if payload.isNull then Json.Null else payload, Nil)
        case Some(obj) =>
          val kept = obj.toList.filter((k, _) => SecretsPayloadFields.contains(k))
          val stripped = obj.toList.map(_._1).filterNot(SecretsPayloadFields.contains).sorted
          (Json.fromFields(kept), stripped)

  // ── 合并（纯函数：确定性、与到达顺序无关） ───────────────────────────────

  private def rank(updatedAt: Long, deviceId: String, idem: String): (Long, String, String) =
    (updatedAt, deviceId, idem)

  /** 全序（`updatedAt` → `deviceId` → `idem`）：双设备并发写的确定结果就靠这一条。 */
  private val rankOrdering: Ordering[(Long, String, String)] =
    Ordering.Tuple3(Ordering.Long, Ordering.String, Ordering.String)

  private def histRow(e: Entry): Json =
    Json.obj(
      "rev" -> e.rev.asJson,
      "seq" -> e.seq.asJson,
      "updatedAt" -> e.updatedAt.asJson,
      "deviceId" -> e.deviceId.asJson,
      "idem" -> e.idem.asJson,
      "deletedAt" -> e.deletedAt.fold(Json.Null)(_.asJson),
      "payload" -> e.payload
    )

  private def incomingHistRow(in: Incoming, rev: Long): Json =
    Json.obj(
      "rev" -> rev.asJson,
      "updatedAt" -> in.updatedAt.asJson,
      "deviceId" -> in.deviceId.asJson,
      "idem" -> in.idem.asJson,
      "deletedAt" -> in.deletedAt.fold(Json.Null)(_.asJson),
      "payload" -> in.payload
    )

  /**
   * 应用一批上行条目，返回新档、每条结论与（secrets 面）被丢掉的字段名。
   *
   * `outcome` 取值域（给前端与测试的判据）：
   *   - `applied`：本条成为主线（含墓碑写入）；
   *   - `duplicate`：同键同幂等键重放，**零状态变化**（版本/etag 不动，轮询不抖）；
   *   - `conflict-lost`：本条被主线压住，但已进 `history`（双版本可查）；
   *   - `resurrect-rejected`：中心已是墓碑且 `deletedAt >= 本条 updatedAt`，删除优先；
   *   - `rejected-quota` / `rejected-too-large`：容量与体积闸，单条拒绝不连坐整批。
   */
  def mergeWrite(doc: Doc, incoming: List[Incoming], nowMs: Long): (Doc, List[WriteResult], List[String]) =
    var state = doc
    val results = scala.collection.mutable.ListBuffer.empty[WriteResult]
    val stripped = scala.collection.mutable.LinkedHashSet.empty[String]
    incoming.foreach { raw =>
      val (payload, dropped) = sanitizePayload(raw.family, raw.payload)
      dropped.foreach(stripped.add)
      val isDelete = raw.op == "delete"
      val deletedAt = if isDelete then raw.deletedAt.orElse(Some(raw.updatedAt)) else None
      val in = raw.copy(payload = payload, deletedAt = deletedAt, op = if isDelete then "delete" else "upsert")
      val cur = state.entries.get(in.key)
      val tooLarge = !in.payload.isNull && in.payload.noSpaces.length > MaxPayloadChars
      val quotaFull = cur.isEmpty && !isDelete && state.entries.values
        .count(e => e.family == in.family && e.deletedAt.isEmpty && !e.retired) >= maxEntriesOf(in.family)
      val sameIdem = cur.exists(c => c.idem.nonEmpty && c.idem == in.idem && c.deviceId == in.deviceId)
      val resurrect =
        cur.exists(c => !isDelete && c.deletedAt.exists(d => in.updatedAt <= d))
      val inRank = rank(in.updatedAt, in.deviceId, in.idem)
      val outcome: String =
        if sameIdem then "duplicate"
        else if tooLarge then "rejected-too-large"
        else if quotaFull then "rejected-quota"
        else if resurrect then "resurrect-rejected"
        else
          cur match
            case None => "applied"
            case Some(c) =>
              val cmp = rankOrdering.compare(inRank, rank(c.updatedAt, c.deviceId, c.idem))
              if cmp > 0 then "applied"
              else if cmp < 0 then "conflict-lost"
              else if c.deletedAt.isEmpty && isDelete then "applied" // 同刻双改：删除优先
              else if c.op == in.op then "duplicate" // 同刻同操作 ⇒ 重放
              else "conflict-lost"
      val curRev = cur.map(_.rev).getOrElse(0L)
      val curSeq = cur.map(_.seq).getOrElse(state.seq)
      outcome match
        case "conflict-lost" =>
          // 落败的一版不丢弃：进 history，主线不动，但 seq 前进让对端在增量里看到主线版本。
          val seq = state.seq + 1L
          val e = cur.get
          val merged = e.copy(
            seq = seq,
            history = (incomingHistRow(in, e.rev) +: e.history).take(MaxHistoryPerKey)
          )
          state = state.copy(version = state.version + 1L, seq = seq, entries = state.entries.updated(in.key, merged))
          results += WriteResult(in.key, "conflict-lost", e.rev, seq)
        case "applied" =>
          val seq = state.seq + 1L
          val rev = curRev + 1L
          val history = cur.map(c => (histRow(c) +: c.history).take(MaxHistoryPerKey)).getOrElse(Vector.empty)
          val entry = Entry(
            key = in.key,
            family = in.family,
            name = in.name,
            updatedAt = in.updatedAt,
            deviceId = in.deviceId,
            idem = in.idem,
            payload = in.payload,
            deletedAt = in.deletedAt,
            rev = rev,
            seq = seq,
            history = history,
            retired = false
          )
          state = state.copy(version = state.version + 1L, seq = seq, entries = state.entries.updated(in.key, entry))
          results += WriteResult(in.key, "applied", rev, seq)
        case other =>
          results += WriteResult(in.key, other, curRev, curSeq)
    }
    (state, results.toList, stripped.toList)

  // ── 保留期清理（触发点：打开档案 / 每次写入） ────────────────────────────

  /**
   * 退役超期墓碑：`deletedAt + 90 天 <= now` 的墓碑置 `retired`，**丢掉 payload 与
   * history**（体积面），保留键与 `deletedAt`（判据面：仍压住复活）。返回退役条数。
   *
   * 不推进 `seq` / `version`：退役不改变「下发什么」——墓碑仍是 delete 形态、仍带
   * `seq`，越过游标的设备不会再被它打扰；而落后 90 天以上的设备仍能收到它。
   */
  def purgeExpired(doc: Doc, nowMs: Long): (Doc, Int) =
    var purged = 0
    val next = doc.entries.map { case (k, e) =>
      val expire = e.deletedAt.exists(d => !e.retired && nowMs - d >= TombstoneRetentionMs)
      if expire then
        purged += 1
        k -> e.copy(payload = Json.Null, history = Vector.empty, retired = true)
      else k -> e
    }
    (doc.copy(entries = next), purged)

  // ── 下发面 ─────────────────────────────────────────────────────────────

  def entryJson(e: Entry, includeHistory: Boolean): Json =
    val base = Json.obj(
      "key" -> e.key.asJson,
      "family" -> e.family.asJson,
      "name" -> e.name.asJson,
      "op" -> e.op.asJson,
      "updatedAt" -> e.updatedAt.asJson,
      "deletedAt" -> e.deletedAt.fold(Json.Null)(_.asJson),
      "rev" -> e.rev.asJson,
      "seq" -> e.seq.asJson,
      "deviceId" -> e.deviceId.asJson,
      "idem" -> e.idem.asJson,
      "payload" -> e.payload,
      "retired" -> e.retired.asJson
    )
    if includeHistory then base.deepMerge(Json.obj("history" -> Json.arr(e.history*))) else base

  /** 增量下发：只给 `seq > since` 的条目（**禁整表重传**）；族过滤可选。 */
  def delta(doc: Doc, since: Long, families: Set[String], includeHistory: Boolean): List[Json] =
    doc.entries.values
      .filter(e => families.isEmpty || families.contains(e.family))
      .filter(_.seq > since)
      .toList
      .sortBy(_.seq)
      .map(e => entryJson(e, includeHistory))

  /**
   * etag 生成规则（写死）：`"v<账号档版本>"`。版本是账号档的单调计数器，只在
   * 「下发面会变」的写入上 +1（重复提交、复活拒绝不动它）⇒ `If-None-Match` 命中即
   * 真的无变更。账号隔离由鉴权作用域（账号层数据根）保证，etag 里不重复编码账号。
   */
  def etagOf(doc: Doc): String = "\"v" + doc.version + "\""

  /** 游标生成规则：`c<变更序号>`；`since` 只接受这个形态或裸数字，非法按 0（全量）。 */
  def cursorOf(doc: Doc): String = "c" + doc.seq

  def parseCursor(raw: String): Long =
    val t = raw.trim
    val body = if t.startsWith("c") || t.startsWith("C") then t.drop(1) else t
    if body.isEmpty then 0L else body.toLongOption.filter(_ >= 0L).getOrElse(0L)

  /** 清理与容量读数（可判据：触发点前后各取一次即见差值）。 */
  def statsOf(doc: Doc, nowMs: Long, purged: Int = 0): Json =
    val all = doc.entries.values
    val tombs = all.filter(_.deletedAt.isDefined)
    val retained = tombs.filterNot(_.retired)
    val nextExpiry = retained.flatMap(_.deletedAt.map(_ + TombstoneRetentionMs)).minOption
    Json.obj(
      "entries" -> all.count(e => e.deletedAt.isEmpty).asJson,
      "retainedTombstones" -> retained.size.asJson,
      "retiredTombstones" -> tombs.count(_.retired).asJson,
      "historyRows" -> all.map(_.history.size).sum.asJson,
      "purgedNow" -> purged.asJson,
      "nextExpiryAt" -> nextExpiry.fold(Json.Null)(_.asJson),
      "serverMs" -> nowMs.asJson
    )

  // ── 编码 / 解码（磁盘形态） ─────────────────────────────────────────────

  private def encodeEntry(e: Entry): Json =
    Json.obj(
      "key" -> e.key.asJson,
      "family" -> e.family.asJson,
      "name" -> e.name.asJson,
      "updatedAt" -> e.updatedAt.asJson,
      "deviceId" -> e.deviceId.asJson,
      "idem" -> e.idem.asJson,
      "payload" -> e.payload,
      "deletedAt" -> e.deletedAt.fold(Json.Null)(_.asJson),
      "rev" -> e.rev.asJson,
      "seq" -> e.seq.asJson,
      "retired" -> e.retired.asJson,
      "history" -> Json.arr(e.history*)
    )

  private def encodeDoc(doc: Doc): String =
    Json
      .obj(
        "schema" -> doc.schema.asJson,
        "account" -> doc.account.asJson,
        "version" -> doc.version.asJson,
        "seq" -> doc.seq.asJson,
        "entries" -> Json.fromFields(doc.entries.toList.sortBy(_._1).map((k, e) => k -> encodeEntry(e)))
      )
      .spaces2

  private def decodeEntry(j: Json): Option[Entry] =
    val c = j.hcursor
    for
      key <- c.downField("key").as[String].toOption
      family <- c.downField("family").as[String].toOption
      name <- c.downField("name").as[String].toOption
    yield Entry(
      key = key,
      family = family,
      name = name,
      updatedAt = c.downField("updatedAt").as[Long].toOption.getOrElse(0L),
      deviceId = c.downField("deviceId").as[String].toOption.getOrElse(""),
      idem = c.downField("idem").as[String].toOption.getOrElse(""),
      payload = c.downField("payload").focus.getOrElse(Json.Null),
      deletedAt = c.downField("deletedAt").as[Long].toOption,
      rev = c.downField("rev").as[Long].toOption.getOrElse(0L),
      seq = c.downField("seq").as[Long].toOption.getOrElse(0L),
      history = c.downField("history").as[Vector[Json]].getOrElse(Vector.empty),
      retired = c.downField("retired").as[Boolean].toOption.getOrElse(false)
    )

  def decodeDoc(text: String, account: String): Option[Doc] =
    io.circe.parser.parse(text).toOption.flatMap { j =>
      val c = j.hcursor
      c.downField("schema").as[Int].toOption.filter(_ == SchemaVersion).map { schema =>
        Doc(
          schema = schema,
          account = c.downField("account").as[String].toOption.getOrElse(account),
          version = c.downField("version").as[Long].toOption.getOrElse(0L),
          seq = c.downField("seq").as[Long].toOption.getOrElse(0L),
          entries = c
            .downField("entries")
            .as[Map[String, Json]]
            .getOrElse(Map.empty)
            .toList
            .flatMap((k, v) => decodeEntry(v).map(e => k -> e))
            .toMap
        )
      }
    }

  // ── 挡案 I/O（账号层根，原子 + 0600） ───────────────────────────────────

  def storeFile(root: os.Path): os.Path = root / StoreFileName

  /** 账号作用域（审计与错键诊断用）：已登录 = `accountSub`，其余 = 层名。 */
  def accountScope(): String =
    RootLadder.current match
      case a: RootLayer.Account => a.accountSub
      case other => other.name

  def readDoc(root: os.Path, account: String): Doc =
    val f = storeFile(root)
    if !os.isFile(f) then emptyDoc(account)
    else
      decodeDoc(os.read(f), account).getOrElse {
        logger.warnSync(
          s"[account-sync] $f is not a decodable store (schema ${SchemaVersion}) — serving an empty " +
            "account sync doc; the next accepted write rewrites it"
        )
        emptyDoc(account)
      }

  def writeDoc(root: os.Path, doc: Doc): Unit =
    AtomicJson.writeSyncRestricted(storeFile(root), encodeDoc(doc))

  // 单飞锁：读-改-写必须串行（同 [[CanvasFavoritesRoutes]] 的 storeIoLock 理由：
  // 并发写者的 atomic move 在 Windows 上会撞同一目标句柄；语义上也不许丢更新）。
  private val ioLock = new ReentrantLock()

  /**
   * 打开账号档并完成保留期清理。返回档与本次退役条数；退役有变化才落盘一次。
   * 触发点 = 每一次读（轮询每个周期都会过这里）与每一次写。
   */
  def open(root: os.Path, account: String, nowMs: Long): (Doc, Int) =
    ioLock.lock()
    try
      val doc = readDoc(root, account)
      val (next, purged) = purgeExpired(doc, nowMs)
      if purged > 0 then
        writeDoc(root, next)
        logger.warnSync(
          s"[account-sync] retired $purged tombstone(s) past ${TombstoneRetentionDays}d " +
            s"(payload + history dropped, the delete marker still blocks resurrection)"
        )
      (next, purged)
    finally ioLock.unlock()

  /**
   * 应用一批上行并落盘。`expectedVersion` 非空且与服务端当前版本不符 ⇒ `Left(当前档)`
   * （路由翻译成 409 `version_conflict`）；否则 `Right(新档, 逐条结论, 被丢弃字段名)`。
   */
  def append(
    root: os.Path,
    account: String,
    incoming: List[Incoming],
    expectedVersion: Option[Long],
    nowMs: Long
  ): Either[Doc, (Doc, List[WriteResult], List[String])] =
    ioLock.lock()
    try
      val (current, _) = purgeExpired(readDoc(root, account), nowMs)
      if expectedVersion.exists(_ != current.version) then Left(current)
      else
        val (next, results, stripped) = mergeWrite(current, incoming, nowMs)
        if next != current then writeDoc(root, next)
        Right((next, results, stripped))
    finally ioLock.unlock()

end AccountSyncStore

/**
 * 轮询节奏（设计 §6.6；作者给值）：`sync.pollSec` 缺省 60、**钳位下限 30**；连续
 * [[EmptyStreakForBackoff]] 次无变更 ⇒ [[BackoffPollSec]]（300s）；任一次检出变更
 * ⇒ 立刻回配置值（缺省 60）并清零退避计数。
 *
 * 节奏由服务端算并随响应下发（`pollSec` / `nextPollSec` / `X-Nf-Next-Poll-Sec`），
 * 前端不需要自己发明退避表——这是契约的一部分，也是本批能把「第 4 次退避到 300s」
 * 做成可测读数的原因。计数器按「账号|设备」分桶（[[Ledger]]），进程内单例。
 */
private[gateway] object AccountSyncPoll:

  val DefaultPollSec: Int = 60
  val MinPollSec: Int = 30
  val BackoffPollSec: Int = 300
  val EmptyStreakForBackoff: Int = 3

  /** 钳位：低于下限一律按下限（`sync.pollSec=5` ⇒ 30，实测见 spec）。 */
  def clamp(raw: Int): Int = math.max(MinPollSec, raw)

  /** `sync` 配置节 fail-safe 解析：缺失 / 非法 ⇒ [[DefaultPollSec]]，合法值过钳位。 */
  def configuredPollSec(cfg: Option[Json]): Int =
    cfg.flatMap(_.hcursor.downField("pollSec").as[Int].toOption).map(clamp).getOrElse(DefaultPollSec)

  final case class Decision(nextPollSec: Int, emptyStreak: Int)

  def decide(configuredSec: Int, emptyStreak: Int, changed: Boolean): Decision =
    val cfg = clamp(configuredSec)
    if changed then Decision(cfg, 0)
    else
      val streak = emptyStreak + 1
      if streak >= EmptyStreakForBackoff then Decision(math.max(BackoffPollSec, cfg), streak)
      else Decision(cfg, streak)

  /** 退避计数器（按「账号|设备」分桶；测试可直接注入计数起点，见 [[decide]]）。 */
  final class Ledger:
    private val streaks = new java.util.concurrent.ConcurrentHashMap[String, Int]()

    def record(scope: String, changed: Boolean, configuredSec: Int): Decision =
      val prev = Option(streaks.get(scope)).getOrElse(0)
      val d = decide(configuredSec, prev, changed)
      streaks.put(scope, d.emptyStreak)
      d

end AccountSyncPoll
