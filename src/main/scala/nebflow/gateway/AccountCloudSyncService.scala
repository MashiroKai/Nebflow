package nebflow.gateway

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject, parser}
import nebflow.core.secrets.{AccountCloudSyncHooks, SecretsCatalog, SecretsStore}
import nebflow.core.{AtomicJson, CredentialFileAcl}
import nebflow.neblink.core.*
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, StandardCopyOption, StandardOpenOption}
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{ConcurrentHashMap, Executors, ScheduledFuture, TimeUnit}

/**
 * 账号级 LLM 配置与密钥全自动静默云端同步引擎（免独立主密码，服务端托管加密）。
 *
 * 核心行为：
 *   1. 账号登录态就绪（`NeblinkService.setRelayClient(Some(...))`）后自动静默拉取云端快照并与本地合并；
 *   2. 本地修改 `llm.providers` 或 `secrets/` 后自动静默防抖推送到 `neblink-server`
 *      （`GET / PUT /api/v1/account/sync`，`mode: "managed"`，沿用现有 Bearer token）；
 *   3. 设备标识与作用域严格隔离：`account:<name>` 跨设备通用；`device:<deviceId>:<name>` 仅属于指定设备，
 *      拉取同步时严格过滤，绝不把 A 设备的专属密钥落入 B 设备；
 *   4. 冲突策略：LWW（`updatedAt` → `deviceId` → `idem`）自动收敛，落败版本保留进 `history`（最多 8 版）；
 *   5. 严禁在任何日志/报错中打印密钥明文或 payload 明文。
 */
final class AccountCloudSyncService(
  val dataRoot: os.Path,
  transportProvider: () => Option[CloudSyncTransport],
  localDeviceIdProvider: () => String,
  localDeviceNameProvider: () => String,
  val debounceMs: Long = AccountCloudSyncService.DefaultDebounceMs
):

  import AccountCloudSyncService.*

  private val logger = NebflowLogger.forName("nebflow.account-sync")
  private val lock = new ReentrantLock()

  private val scheduler = Executors.newSingleThreadScheduledExecutor { r =>
    val t = new Thread(r, "stand-account-sync")
    t.setDaemon(true)
    t
  }
  private val pendingPushRef = new AtomicReference[Option[ScheduledFuture[?]]](None)

  def stateFile: os.Path = dataRoot / StateFileName

  def readState(): SyncState =
    val f = stateFile
    if !os.isFile(f) then SyncState()
    else decodeState(os.read(f)).getOrElse(SyncState())

  private def writeState(st: SyncState): Unit =
    AtomicJson.writeSyncRestricted(stateFile, encodeState(st))

  def status(): IO[SyncStatus] = IO.defer {
    val st = readState()
    val devId = localDeviceIdProvider()
    val devName = localDeviceNameProvider()
    val llmCount = st.entries.values.count(e => !e.deleted && e.family == FamilyLlmConfig)
    val secCount = st.entries.values.count(e => !e.deleted && e.family == FamilySecrets)
    IO.pure(
      SyncStatus(
        enabled = true,
        mode = CloudSyncCodec.SyncModeManaged,
        connected = transportProvider().isDefined,
        deviceId = devId,
        deviceName = devName,
        lastSyncAt = st.lastSyncAt,
        lastError = st.lastError,
        syncedLlmCount = llmCount,
        syncedSecretCount = secCount
      )
    )
  }

  /** 执行一次完整的双向静默同步（Pull + 设备作用域过滤 + LWW 合并 + Push 本地增量/墓碑）。 */
  def syncNow(): IO[Either[String, SyncStatus]] = IO.defer {
    transportProvider() match
      case None => IO.pure(Left("NebLink cloud transport is not available"))
      case Some(tr) =>
        val st0 = readState()
        for
          pullRes <- tr.syncPull(since = st0.lastCursor, ifNoneMatch = st0.lastEtag)
          res <- pullRes match
            case Left(err) =>
              IO.blocking {
                lock.lock()
                try writeState(readState().copy(lastError = Some(err)))
                finally lock.unlock()
              }.as(Left(err))
            case Right(pulled) =>
              IO.blocking {
                lock.lock()
                try
                  val currentSt = readState()
                  val afterPull = applyPulledItems(currentSt, pulled)
                  val (pushItems, afterCollect) = collectLocalDelta(afterPull)
                  (afterCollect, pushItems)
                finally lock.unlock()
              }.flatMap { case (stAfterPull, pushItems) =>
                if pushItems.isEmpty then
                  IO.blocking {
                    lock.lock()
                    try
                      val finalSt = stAfterPull.copy(
                        lastSyncAt = Some(pulled.serverTime),
                        lastEtag = pulled.etag.orElse(stAfterPull.lastEtag),
                        lastError = None
                      )
                      writeState(finalSt)
                    finally lock.unlock()
                  } *> status().map(Right(_))
                else
                  tr.syncPush(pushItems).flatMap {
                    case Left(pushErr) =>
                      IO.blocking {
                        lock.lock()
                        try writeState(stAfterPull.copy(lastError = Some(pushErr)))
                        finally lock.unlock()
                      }.as(Left(pushErr))
                    case Right(pushed) =>
                      IO.blocking {
                        lock.lock()
                        try
                          val finalSt = stAfterPull.copy(
                            lastSyncAt = Some(pushed.serverTime),
                            lastEtag = pushed.etag.orElse(pulled.etag).orElse(stAfterPull.lastEtag),
                            lastError = None
                          )
                          writeState(finalSt)
                        finally lock.unlock()
                      } *> status().map(Right(_))
                  }
              }
        yield res
  }

  /** 账号登录态就绪后非阻塞触发静默拉取+合并同步。 */
  def triggerLoginSync(): Unit =
    if transportProvider().isDefined then
      try scheduler.execute(() => runSyncSafe("login"))
      catch case _: Throwable => ()

  /** 本地写钩子触发的防抖静默推送（多次连续写入合并为单次远端同步）。 */
  def triggerBackgroundPush(): Unit =
    if transportProvider().isDefined then
      try
        val prev = pendingPushRef.getAndSet(None)
        prev.foreach(_.cancel(false))
        val delay = math.max(0L, debounceMs)
        val future = scheduler.schedule(
          new Runnable:
            override def run(): Unit =
              pendingPushRef.set(None)
              runSyncSafe("push")
          ,
          delay,
          TimeUnit.MILLISECONDS
        )
        pendingPushRef.set(Some(future))
      catch case _: Throwable => ()

  /** 登出时取消尚未执行的防抖推送任务。 */
  def cancelPendingPush(): Unit =
    pendingPushRef.getAndSet(None).foreach(_.cancel(false))

  private def runSyncSafe(reason: String): Unit =
    try
      import cats.effect.unsafe.implicits.global
      syncNow().unsafeRunSync() match
        case Left(err) => logger.warnSync(s"[account-sync:$reason] sync deferred: $err")
        case Right(_) => ()
    catch case e: Throwable => logger.warnSync(s"[account-sync:$reason] sync error: ${e.getClass.getSimpleName}")

  // ── Pull 解码 + 设备作用域隔离 + LWW 合并 ─────────────────────────────────

  private def applyPulledItems(state: SyncState, pulled: CloudSyncPullResult): SyncState =
    if pulled.notModified || pulled.items.isEmpty then state
    else
      val localDevId = localDeviceIdProvider()
      var st = state
      pulled.items.foreach { item =>
        if item.family == FamilySecrets then
          parseSecretItemKey(item.itemKey) match
            case Some((scope, targetDevIdOpt, secretName)) =>
              // 🔴 设备作用域强隔离：非本机 device 专属密钥绝不落地本机
              val allowedForThisDevice =
                scope == SecretsCatalog.ScopeAccount || targetDevIdOpt.contains(localDevId)
              if allowedForThisDevice then st = mergeRemoteSecret(st, item, secretName, scope, targetDevIdOpt)
            case None =>
              logger.warnSync(s"[account-sync] skipping unknown secret itemKey: ${item.itemKey}")
        else if item.family == FamilyLlmConfig then
          parseLlmItemKey(item.itemKey) match
            case Some(providerId) =>
              st = mergeRemoteLlmProvider(st, item, providerId)
            case None =>
              logger.warnSync(s"[account-sync] skipping unknown llm_config itemKey: ${item.itemKey}")
      }
      st

  private def mergeRemoteSecret(
    st: SyncState,
    item: CloudSyncItem,
    secretName: String,
    scope: String,
    targetDevIdOpt: Option[String]
  ): SyncState =
    val existingOpt = st.entries.get(item.itemKey)
    val cmp = existingOpt
      .map(e => compareRank(item.updatedAt, item.deviceId, item.idem, e.updatedAt, e.deviceId, e.idem))
      .getOrElse(1)
    if cmp < 0 then
      val updatedEntry = existingOpt.get.withHistory(
        SyncHistoryEntry(item.updatedAt, item.deviceId, item.idem, item.deleted, existingOpt.get.deviceId)
      )
      st.copy(entries = st.entries.updated(item.itemKey, updatedEntry))
    else if cmp == 0 then st
    else
      val history = existingOpt
        .map(e =>
          (SyncHistoryEntry(e.updatedAt, e.deviceId, e.idem, e.deleted, item.deviceId) +: e.history).take(MaxHistory)
        )
        .getOrElse(Vector.empty)
      if item.deleted then
        AccountCloudSyncHooks.withSuppressed {
          deleteLocalSecret(secretName)
        }
        val entry = LocalSyncEntry(
          family = FamilySecrets,
          itemKey = item.itemKey,
          updatedAt = item.updatedAt,
          deviceId = item.deviceId,
          idem = item.idem,
          deleted = true,
          contentHash = "",
          history = history
        )
        st.copy(entries = st.entries.updated(item.itemKey, entry))
      else
        item.payload.flatMap(decodeSecretPayload) match
          case None =>
            logger.warnSync(s"[account-sync] invalid remote secret payload for ${item.itemKey}")
            st
          case Some(sec) =>
            AccountCloudSyncHooks.withSuppressed {
              writeLocalSecret(sec.copy(scope = scope, deviceId = targetDevIdOpt.orElse(sec.deviceId)))
            }
            val entry = LocalSyncEntry(
              family = FamilySecrets,
              itemKey = item.itemKey,
              updatedAt = item.updatedAt,
              deviceId = item.deviceId,
              idem = item.idem,
              deleted = false,
              contentHash = sha256Hex(encodeSecretPayload(sec).noSpaces),
              history = history
            )
            st.copy(entries = st.entries.updated(item.itemKey, entry))

  private def mergeRemoteLlmProvider(
    st: SyncState,
    item: CloudSyncItem,
    providerId: String
  ): SyncState =
    val existingOpt = st.entries.get(item.itemKey)
    val cmp = existingOpt
      .map(e => compareRank(item.updatedAt, item.deviceId, item.idem, e.updatedAt, e.deviceId, e.idem))
      .getOrElse(1)
    if cmp < 0 then
      val updatedEntry = existingOpt.get.withHistory(
        SyncHistoryEntry(item.updatedAt, item.deviceId, item.idem, item.deleted, existingOpt.get.deviceId)
      )
      st.copy(entries = st.entries.updated(item.itemKey, updatedEntry))
    else if cmp == 0 then st
    else
      val history = existingOpt
        .map(e =>
          (SyncHistoryEntry(e.updatedAt, e.deviceId, e.idem, e.deleted, item.deviceId) +: e.history).take(MaxHistory)
        )
        .getOrElse(Vector.empty)
      if item.deleted then
        AccountCloudSyncHooks.withSuppressed {
          removeLocalLlmProvider(providerId)
        }
        val entry = LocalSyncEntry(
          family = FamilyLlmConfig,
          itemKey = item.itemKey,
          updatedAt = item.updatedAt,
          deviceId = item.deviceId,
          idem = item.idem,
          deleted = true,
          contentHash = "",
          history = history
        )
        st.copy(entries = st.entries.updated(item.itemKey, entry))
      else
        item.payload.flatMap(_.hcursor.downField("config").focus) match
          case None =>
            logger.warnSync(s"[account-sync] invalid remote llm_config payload for ${item.itemKey}")
            st
          case Some(providerJson) =>
            val canonical = Json.obj("providerId" -> providerId.asJson, "config" -> providerJson)
            AccountCloudSyncHooks.withSuppressed {
              upsertLocalLlmProvider(providerId, providerJson)
            }
            val entry = LocalSyncEntry(
              family = FamilyLlmConfig,
              itemKey = item.itemKey,
              updatedAt = item.updatedAt,
              deviceId = item.deviceId,
              idem = item.idem,
              deleted = false,
              contentHash = sha256Hex(canonical.noSpaces),
              history = history
            )
            st.copy(entries = st.entries.updated(item.itemKey, entry))

  // ── Push 本地增量收集 ─────────────────────────────────────────────────────

  private def collectLocalDelta(state: SyncState): (List[CloudSyncPushItem], SyncState) =
    val localDevId = localDeviceIdProvider()
    val localDevName = localDeviceNameProvider()
    val now = System.currentTimeMillis()
    val out = scala.collection.mutable.ListBuffer.empty[CloudSyncPushItem]
    var entries = state.entries

    // 1. 收集本地 LLM providers
    val localProviders = readLocalLlmProviders()
    val activeLlmKeys = scala.collection.mutable.Set.empty[String]
    localProviders.foreach { case (pid, pJson) =>
      val itemKey = llmItemKey(pid)
      activeLlmKeys += itemKey
      val payloadJson = Json.obj("providerId" -> pid.asJson, "config" -> pJson)
      val hash = sha256Hex(payloadJson.noSpaces)
      val prev = entries.get(itemKey)
      if prev.forall(e => e.deleted || e.contentHash != hash) then
        val ts = math.max(now, prev.map(_.updatedAt + 1L).getOrElse(now))
        val idem = java.util.UUID.randomUUID().toString.take(12)
        out += CloudSyncPushItem(FamilyLlmConfig, itemKey, Some(payloadJson), deleted = false, ts, localDevId, idem)
        entries = entries.updated(
          itemKey,
          LocalSyncEntry(
            FamilyLlmConfig,
            itemKey,
            ts,
            localDevId,
            idem,
            deleted = false,
            hash,
            prev.map(_.history).getOrElse(Vector.empty)
          )
        )
    }

    // 2. 收集本地 Secrets（含 config-<uuid> 与具名密钥）
    val localSecrets = readLocalSecrets(localDevId, localDevName)
    val activeSecretKeys = scala.collection.mutable.Set.empty[String]
    localSecrets.foreach { sec =>
      val itemKey = secretItemKey(sec.scope, sec.deviceId.getOrElse(localDevId), sec.name)
      activeSecretKeys += itemKey
      val payloadJson = encodeSecretPayload(sec)
      val hash = sha256Hex(payloadJson.noSpaces)
      val prev = entries.get(itemKey)
      if prev.forall(e => e.deleted || e.contentHash != hash) then
        val ts = math.max(now, prev.map(_.updatedAt + 1L).getOrElse(now))
        val idem = java.util.UUID.randomUUID().toString.take(12)
        out += CloudSyncPushItem(FamilySecrets, itemKey, Some(payloadJson), deleted = false, ts, localDevId, idem)
        entries = entries.updated(
          itemKey,
          LocalSyncEntry(
            FamilySecrets,
            itemKey,
            ts,
            localDevId,
            idem,
            deleted = false,
            hash,
            prev.map(_.history).getOrElse(Vector.empty)
          )
        )
    }

    // 3. 检测本地已删除项 → 发送墓碑（仅针对之前在本机活跃且属于本机作用域的条目）
    val activeAll = activeLlmKeys ++ activeSecretKeys
    entries.foreach { case (k, e) =>
      if !e.deleted && !activeAll.contains(k) then
        val ownedTombstone =
          if e.family == FamilyLlmConfig then true
          else
            parseSecretItemKey(k) match
              case Some((SecretsCatalog.ScopeAccount, _, _)) => true
              case Some((SecretsCatalog.ScopeDevice, Some(d), _)) => d == localDevId
              case _ => false
        if ownedTombstone then
          val ts = math.max(now, e.updatedAt + 1L)
          val idem = java.util.UUID.randomUUID().toString.take(12)
          out += CloudSyncPushItem(e.family, k, None, deleted = true, ts, localDevId, idem)
          entries = entries.updated(
            k,
            e.copy(updatedAt = ts, deviceId = localDevId, idem = idem, deleted = true, contentHash = "")
          )
    }

    (out.toList, state.copy(entries = entries))

  // ── 本地磁盘读写助手 ─────────────────────────────────────────────────────

  private def readLocalLlmProviders(): Map[String, Json] =
    val cfgFile = PathUtil.configJsonReadPath(dataRoot)
    if !os.isFile(cfgFile) then Map.empty
    else
      parser
        .parse(os.read(cfgFile))
        .toOption
        .flatMap(_.hcursor.downField("llm").downField("providers").as[Map[String, Json]].toOption)
        .getOrElse(Map.empty)

  private def upsertLocalLlmProvider(providerId: String, providerJson: Json): Unit =
    val writePath = PathUtil.configJsonWritePath(dataRoot)
    val readPath = PathUtil.configJsonReadPath(dataRoot)
    val rootObj =
      if os.isFile(readPath) then parser.parse(os.read(readPath)).getOrElse(Json.obj())
      else Json.obj()
    val llmObj = rootObj.hcursor.downField("llm").focus.flatMap(_.asObject).getOrElse(JsonObject.empty)
    val providersObj = llmObj("providers").flatMap(_.asObject).getOrElse(JsonObject.empty)
    val nextProviders = providersObj.add(providerId, providerJson)
    val nextLlm = llmObj.add("providers", Json.fromJsonObject(nextProviders))
    val nextRoot = rootObj.asObject.getOrElse(JsonObject.empty).add("llm", Json.fromJsonObject(nextLlm))
    AtomicJson.writeSyncRestricted(writePath, Json.fromJsonObject(nextRoot).spaces2)

  private def removeLocalLlmProvider(providerId: String): Unit =
    val writePath = PathUtil.configJsonWritePath(dataRoot)
    val readPath = PathUtil.configJsonReadPath(dataRoot)
    if os.isFile(readPath) then
      val rootObj = parser.parse(os.read(readPath)).getOrElse(Json.obj())
      val llmObj = rootObj.hcursor.downField("llm").focus.flatMap(_.asObject).getOrElse(JsonObject.empty)
      val providersObj = llmObj("providers").flatMap(_.asObject).getOrElse(JsonObject.empty)
      if providersObj.contains(providerId) then
        val nextProviders = providersObj.remove(providerId)
        val nextLlm = llmObj.add("providers", Json.fromJsonObject(nextProviders))
        val nextRoot = rootObj.asObject.getOrElse(JsonObject.empty).add("llm", Json.fromJsonObject(nextLlm))
        AtomicJson.writeSyncRestricted(writePath, Json.fromJsonObject(nextRoot).spaces2)

  private def readLocalSecrets(localDevId: String, localDevName: String): List[SecretSyncPayload] =
    val secretsDir = dataRoot / "secrets"
    if !Files.isDirectory(secretsDir.toNIO) then Nil
    else
      val metaMap = SecretsCatalog.load(dataRoot)
      os.list(secretsDir)
        .filter(p => Files.isRegularFile(p.toNIO))
        .map(_.last)
        .filterNot(n =>
          n.startsWith(".") || SecretsStore.isArchiveBackup(n) || n.startsWith("social-") || n.startsWith("daemon-")
        )
        .sorted
        .toList
        .flatMap { name =>
          val p = (secretsDir / name).toNIO
          try
            val bytes = Files.readAllBytes(p)
            if bytes.length > SecretsStore.MaxValueBytes then None
            else
              val value = new String(bytes, StandardCharsets.UTF_8)
              val m = metaMap.get(name)
              val scope = m.map(x => SecretsCatalog.normalizeScope(x.scope)).getOrElse(SecretsCatalog.ScopeAccount)
              val devId =
                if scope == SecretsCatalog.ScopeDevice then m.flatMap(_.deviceId).orElse(Some(localDevId)) else None
              val devName =
                if scope == SecretsCatalog.ScopeDevice then m.flatMap(_.deviceName).orElse(Some(localDevName)) else None
              if scope == SecretsCatalog.ScopeDevice && devId.exists(_ != localDevId) then None
              else
                Some(
                  SecretSyncPayload(
                    name = name,
                    value = value,
                    isConfigCred = name.startsWith("config-"),
                    variableName = m.flatMap(_.variableName),
                    description = m.map(_.description).getOrElse(""),
                    tags = m.map(_.tags).getOrElse(Nil),
                    scope = scope,
                    deviceId = devId,
                    deviceName = devName
                  )
                )
          catch case _: Throwable => None
        }

  private def writeLocalSecret(sec: SecretSyncPayload): Unit =
    val dir = (dataRoot / "secrets").toNIO
    Files.createDirectories(dir)
    CredentialFileAcl.restrictDirectory(dir)
    val tmp = dir.resolve("." + sec.name + ".sync.tmp")
    val target = dir.resolve(sec.name)
    try
      try Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      catch
        case _: UnsupportedOperationException =>
          Files.deleteIfExists(tmp)
          Files.createFile(tmp)
      Files.write(tmp, sec.value.getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE)
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      CredentialFileAcl.restrict(target)
    finally Files.deleteIfExists(tmp)

    val currentMeta = SecretsCatalog.load(dataRoot)
    val normalizedScope = SecretsCatalog.normalizeScope(sec.scope)
    val nextMetaEntry = SecretsCatalog.Meta(
      variableName = sec.variableName.filter(_.nonEmpty),
      description = sec.description,
      tags = SecretsCatalog.normalizeTags(sec.tags),
      scope = normalizedScope,
      deviceId = if normalizedScope == SecretsCatalog.ScopeDevice then sec.deviceId else None,
      deviceName = if normalizedScope == SecretsCatalog.ScopeDevice then sec.deviceName else None
    )
    if nextMetaEntry == SecretsCatalog.Meta(None, "") then
      if currentMeta.contains(sec.name) then SecretsCatalog.save(dataRoot, currentMeta - sec.name)
    else SecretsCatalog.save(dataRoot, currentMeta.updated(sec.name, nextMetaEntry))
    SecretsCatalog.refresh(dataRoot / "secrets", dataRoot)

  private def deleteLocalSecret(name: String): Unit =
    val target = (dataRoot / "secrets" / name).toNIO
    Files.deleteIfExists(target)
    val meta = SecretsCatalog.load(dataRoot)
    if meta.contains(name) then SecretsCatalog.save(dataRoot, meta - name)
    SecretsCatalog.refresh(dataRoot / "secrets", dataRoot)

end AccountCloudSyncService

object AccountCloudSyncService:

  val StateFileName: String = "account-cloud-sync.json"
  val FamilyLlmConfig: String = "llm_config"
  val FamilySecrets: String = "secrets"
  val DefaultDebounceMs: Long = 800L
  val MaxHistory: Int = 8

  final case class SyncHistoryEntry(
    updatedAt: Long,
    deviceId: String,
    idem: String,
    deleted: Boolean,
    winnerDeviceId: String
  )

  final case class LocalSyncEntry(
    family: String,
    itemKey: String,
    updatedAt: Long,
    deviceId: String,
    idem: String,
    deleted: Boolean,
    contentHash: String,
    history: Vector[SyncHistoryEntry] = Vector.empty
  ):

    def withHistory(row: SyncHistoryEntry): LocalSyncEntry =
      copy(history = (row +: history).take(MaxHistory))

  final case class SyncState(
    lastSyncAt: Option[Long] = None,
    lastEtag: Option[String] = None,
    lastCursor: Option[String] = None,
    lastError: Option[String] = None,
    entries: Map[String, LocalSyncEntry] = Map.empty
  )

  final case class SyncStatus(
    enabled: Boolean,
    mode: String,
    connected: Boolean,
    deviceId: String,
    deviceName: String,
    lastSyncAt: Option[Long],
    lastError: Option[String],
    syncedLlmCount: Int,
    syncedSecretCount: Int
  )

  final case class SecretSyncPayload(
    name: String,
    value: String,
    isConfigCred: Boolean,
    variableName: Option[String],
    description: String,
    tags: List[String],
    scope: String,
    deviceId: Option[String],
    deviceName: Option[String]
  )

  def secretItemKey(scope: String, deviceId: String, name: String): String =
    if SecretsCatalog.normalizeScope(scope) == SecretsCatalog.ScopeDevice then s"device:$deviceId:$name"
    else s"account:$name"

  def parseSecretItemKey(itemKey: String): Option[(String, Option[String], String)] =
    if itemKey.startsWith("account:") && itemKey.length > "account:".length then
      Some((SecretsCatalog.ScopeAccount, None, itemKey.drop("account:".length)))
    else if itemKey.startsWith("device:") then
      val rest = itemKey.drop("device:".length)
      val idx = rest.indexOf(':')
      if idx > 0 && idx < rest.length - 1 then
        Some((SecretsCatalog.ScopeDevice, Some(rest.take(idx)), rest.drop(idx + 1)))
      else None
    else None

  def llmItemKey(providerId: String): String = s"llm:provider:$providerId"

  def parseLlmItemKey(itemKey: String): Option[String] =
    if itemKey.startsWith("llm:provider:") && itemKey.length > "llm:provider:".length then
      Some(itemKey.drop("llm:provider:".length))
    else None

  def compareRank(
    aUpdatedAt: Long,
    aDeviceId: String,
    aIdem: String,
    bUpdatedAt: Long,
    bDeviceId: String,
    bIdem: String
  ): Int =
    val c1 = java.lang.Long.compare(aUpdatedAt, bUpdatedAt)
    if c1 != 0 then c1
    else
      val c2 = aDeviceId.compareTo(bDeviceId)
      if c2 != 0 then c2
      else aIdem.compareTo(bIdem)

  private def sha256Hex(s: String): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))
    digest.map("%02x".format(_)).mkString

  private def encodeSecretPayload(s: SecretSyncPayload): Json =
    Json.obj(
      "name" -> s.name.asJson,
      "value" -> s.value.asJson,
      "isConfigCred" -> s.isConfigCred.asJson,
      "variableName" -> s.variableName.asJson,
      "description" -> s.description.asJson,
      "tags" -> s.tags.asJson,
      "scope" -> s.scope.asJson,
      "deviceId" -> s.deviceId.asJson,
      "deviceName" -> s.deviceName.asJson
    )

  private def decodeSecretPayload(j: Json): Option[SecretSyncPayload] =
    val c = j.hcursor
    for
      name <- c.downField("name").as[String].toOption.filter(_.nonEmpty)
      value <- c.downField("value").as[String].toOption
    yield SecretSyncPayload(
      name = name,
      value = value,
      isConfigCred = c.downField("isConfigCred").as[Boolean].toOption.getOrElse(name.startsWith("config-")),
      variableName = c.downField("variableName").as[String].toOption.filter(_.nonEmpty),
      description = c.downField("description").as[String].toOption.getOrElse(""),
      tags = c.downField("tags").as[List[String]].toOption.getOrElse(Nil),
      scope =
        SecretsCatalog.normalizeScope(c.downField("scope").as[String].toOption.getOrElse(SecretsCatalog.ScopeAccount)),
      deviceId = c.downField("deviceId").as[String].toOption.map(_.trim).filter(_.nonEmpty),
      deviceName = c.downField("deviceName").as[String].toOption.map(_.trim).filter(_.nonEmpty)
    )

  private def encodeState(st: SyncState): String =
    val entriesJson = Json.fromFields(
      st.entries.toList.sortBy(_._1).map { case (k, e) =>
        k -> Json.obj(
          "family" -> e.family.asJson,
          "itemKey" -> e.itemKey.asJson,
          "updatedAt" -> e.updatedAt.asJson,
          "deviceId" -> e.deviceId.asJson,
          "idem" -> e.idem.asJson,
          "deleted" -> e.deleted.asJson,
          "contentHash" -> e.contentHash.asJson,
          "history" -> Json.arr(
            e.history.map { h =>
              Json.obj(
                "updatedAt" -> h.updatedAt.asJson,
                "deviceId" -> h.deviceId.asJson,
                "idem" -> h.idem.asJson,
                "deleted" -> h.deleted.asJson,
                "winnerDeviceId" -> h.winnerDeviceId.asJson
              )
            }*
          )
        )
      }
    )
    Json
      .obj(
        "lastSyncAt" -> st.lastSyncAt.asJson,
        "lastEtag" -> st.lastEtag.asJson,
        "lastCursor" -> st.lastCursor.asJson,
        "lastError" -> st.lastError.asJson,
        "entries" -> entriesJson
      )
      .spaces2

  private def decodeState(text: String): Option[SyncState] =
    parser.parse(text).toOption.map { j =>
      val c = j.hcursor
      val entries = c.downField("entries").as[Map[String, Json]].getOrElse(Map.empty).flatMap { case (k, v) =>
        val ec = v.hcursor
        for
          fam <- ec.downField("family").as[String].toOption
          ik <- ec.downField("itemKey").as[String].toOption
        yield
          val hist = ec.downField("history").as[Vector[Json]].getOrElse(Vector.empty).flatMap { hj =>
            val hc = hj.hcursor
            for
              u <- hc.downField("updatedAt").as[Long].toOption
              d <- hc.downField("deviceId").as[String].toOption
            yield SyncHistoryEntry(
              updatedAt = u,
              deviceId = d,
              idem = hc.downField("idem").as[String].toOption.getOrElse(""),
              deleted = hc.downField("deleted").as[Boolean].toOption.getOrElse(false),
              winnerDeviceId = hc.downField("winnerDeviceId").as[String].toOption.getOrElse("")
            )
          }
          k -> LocalSyncEntry(
            family = fam,
            itemKey = ik,
            updatedAt = ec.downField("updatedAt").as[Long].toOption.getOrElse(0L),
            deviceId = ec.downField("deviceId").as[String].toOption.getOrElse(""),
            idem = ec.downField("idem").as[String].toOption.getOrElse(""),
            deleted = ec.downField("deleted").as[Boolean].toOption.getOrElse(false),
            contentHash = ec.downField("contentHash").as[String].toOption.getOrElse(""),
            history = hist
          )
      }
      SyncState(
        lastSyncAt = c.downField("lastSyncAt").as[Long].toOption,
        lastEtag = c.downField("lastEtag").as[String].toOption.filter(_.nonEmpty),
        lastCursor = c.downField("lastCursor").as[String].toOption.filter(_.nonEmpty),
        lastError = c.downField("lastError").as[String].toOption.filter(_.nonEmpty),
        entries = entries
      )
    }

end AccountCloudSyncService

/**
 * 进程级服务注册表：按 `dataRoot` 持有唯一的 `AccountCloudSyncService` 实例，
 * 并连接登录态钩子与本地写钩子（免主密码全自动静默同步）。
 */
private[gateway] object AccountCloudSyncRegistry:

  private val instances = new ConcurrentHashMap[String, AccountCloudSyncService]()
  private val transportRef = new AtomicReference[() => Option[CloudSyncTransport]](() => None)
  @volatile private var hooksRegistered = false

  def configureTransport(provider: () => Option[CloudSyncTransport]): Unit =
    transportRef.set(provider)
    ensureHooksRegistered()

  def ensureHooksRegistered(): Unit =
    if !hooksRegistered then
      hooksRegistered = true
      AccountCloudSyncHooks.register(
        onSecretChange = (root, _) => Option(instances.get(root.toString)).foreach(_.triggerBackgroundPush()),
        onConfigChange = root => Option(instances.get(root.toString)).foreach(_.triggerBackgroundPush())
      )
      AccountCloudSyncHooks.registerSessionCallbacks(
        onReady = () => instances.values().forEach(_.triggerLoginSync()),
        onCleared = () => instances.values().forEach(_.cancelPendingPush())
      )

  def forRoot(
    root: os.Path,
    transportOverride: Option[() => Option[CloudSyncTransport]] = None
  ): AccountCloudSyncService =
    ensureHooksRegistered()
    transportOverride.foreach(transportRef.set)
    instances.computeIfAbsent(
      root.toString,
      _ =>
        new AccountCloudSyncService(
          dataRoot = root,
          transportProvider = () => transportRef.get()(),
          localDeviceIdProvider = () => DeviceIdentity.readDeviceIdOnly.getOrElse(DeviceIdentity.selfDeviceNameOrHost),
          localDeviceNameProvider = () => DeviceIdentity.selfDeviceNameOrHost
        )
    )

end AccountCloudSyncRegistry
