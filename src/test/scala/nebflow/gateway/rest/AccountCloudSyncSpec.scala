package nebflow.gateway.rest

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.secrets.{AccountCloudSyncHooks, ConfigCredentialStore, SecretsCatalog, SecretsStore}
import nebflow.gateway.*
import nebflow.neblink.core.*

class AccountCloudSyncSpec extends CatsEffectSuite:

  private val tempDirs = scala.collection.mutable.ListBuffer.empty[os.Path]

  private def mkTempDir(prefix: String): os.Path =
    val p = os.temp.dir(prefix = prefix)
    tempDirs += p
    p

  override def afterAll(): Unit =
    tempDirs.foreach(p => scala.util.Try(os.remove.all(p)))
    super.afterAll()

  /** 内存模拟 `neblink-server` `/api/v1/account/sync`（`mode: "managed"`）。 */
  private final class InMemoryManagedSyncServer extends CloudSyncTransport:
    private val lock = new Object
    private var blobs: Map[String, CloudSyncItem] = Map.empty
    private var rev: Long = 0L
    @volatile var pushCount: Int = 0

    def currentBlobs: Map[String, CloudSyncItem] = lock.synchronized(blobs)

    override def syncPull(
      since: Option[String] = None,
      family: Option[String] = None,
      ifNoneMatch: Option[String] = None
    ): IO[Either[String, CloudSyncPullResult]] = IO {
      lock.synchronized {
        val etag = s"\"v$rev\""
        if ifNoneMatch.contains(etag) then
          Right(
            CloudSyncPullResult(
              notModified = true,
              etag = Some(etag),
              serverTime = System.currentTimeMillis(),
              items = Nil
            )
          )
        else
          val items = blobs.values.filter(i => family.forall(_ == i.family)).toList.sortBy(_.revision)
          Right(
            CloudSyncPullResult(
              notModified = false,
              etag = Some(etag),
              serverTime = System.currentTimeMillis(),
              items = items
            )
          )
      }
    }

    override def syncPush(items: List[CloudSyncPushItem]): IO[Either[String, CloudSyncPushResult]] = IO {
      lock.synchronized {
        pushCount += 1
        var applied = 0
        items.foreach { in =>
          val cur = blobs.get(in.itemKey)
          val wins = cur.forall(c =>
            AccountCloudSyncService.compareRank(in.updatedAt, in.deviceId, in.idem, c.updatedAt, c.deviceId, c.idem) > 0
          )
          if wins then
            rev += 1L
            blobs = blobs.updated(
              in.itemKey,
              CloudSyncItem(in.family, in.itemKey, in.payload, in.deleted, in.updatedAt, in.deviceId, in.idem, rev)
            )
            applied += 1
        }
        val etag = s"\"v$rev\""
        Right(CloudSyncPushResult(etag = Some(etag), serverTime = System.currentTimeMillis(), appliedCount = applied))
      }
    }

    def putRawForTest(item: CloudSyncItem): Unit = lock.synchronized {
      rev += 1L
      blobs = blobs.updated(item.itemKey, item.copy(revision = rev))
    }

  test("CloudSyncCodec: managed mode JSON request/response contract roundtrip") {
    val reqJson = CloudSyncCodec.encodePushRequest(
      List(
        CloudSyncPushItem(
          family = "llm_config",
          itemKey = "llm:provider:deepseek",
          payload = Some(Json.obj("providerId" -> "deepseek".asJson)),
          deleted = false,
          updatedAt = 1796875000000L,
          deviceId = "dev-A",
          idem = "idem-1"
        )
      )
    )
    val parsedReq = io.circe.parser.parse(reqJson).toOption.get
    assertEquals(parsedReq.hcursor.downField("mode").as[String].toOption, Some("managed"))
    val items = parsedReq.hcursor.downField("items").as[List[Json]].toOption.get
    assertEquals(items.size, 1)
    assertEquals(items.head.hcursor.downField("mode").as[String].toOption, Some("managed"))
    assertEquals(items.head.hcursor.downField("itemKey").as[String].toOption, Some("llm:provider:deepseek"))

    val pullBody =
      """{"mode":"managed","etag":"\"v1\"","serverTime":1796875000100,"items":[{"family":"secrets","itemKey":"account:oss","mode":"managed","payload":{"name":"oss","value":"s1"},"deleted":false,"updatedAt":1796875000050,"deviceId":"dev-A","idem":"idem-2","revision":1}]}"""
    val pulled = CloudSyncCodec.decodePullResult(pullBody, None).toOption.get
    assertEquals(pulled.items.size, 1)
    assertEquals(pulled.items.head.itemKey, "account:oss")
    assertEquals(pulled.items.head.payload.flatMap(_.hcursor.downField("name").as[String].toOption), Some("oss"))
  }

  test(
    "Two-device automatic silent sync (no master password): LLM config + account secrets sync, device-scoped secrets stay isolated"
  ) {
    val cloud = new InMemoryManagedSyncServer
    val rootA = mkTempDir("sync-dev-a-")
    val rootB = mkTempDir("sync-dev-b-")

    val credRef = ConfigCredentialStore.mint(rootA, "sk-llm-provider-key-A")
    val cfgJson = Json.obj(
      "llm" -> Json.obj(
        "providers" -> Json.obj(
          "openai-main" -> Json.obj(
            "protocol" -> "openai".asJson,
            "baseUrl" -> "https://api.openai.com/v1".asJson,
            "apiKey" -> credRef.asJson,
            "models" -> Json.arr(Json.obj("id" -> "gpt-4o".asJson, "contextWindow" -> 128000.asJson))
          )
        )
      )
    )
    os.write.over(rootA / "nebflow.json", cfgJson.spaces2)

    val storeA = new SecretsStore(rootA / "secrets", rootA)
    val storeB = new SecretsStore(rootB / "secrets", rootB)

    for
      _ <- storeA.create("shared-oss-key", "oss-secret-value")
      _ <- storeA.setMetadata("shared-oss-key", None, Some("Shared OSS"), List("cloud"), Some("account"), None, None)
      _ <- storeA.create("dev-a-local-ssh", "ssh-key-only-for-A")
      _ <- storeA.setMetadata(
        "dev-a-local-ssh",
        None,
        Some("Device A only"),
        List("local"),
        Some("device"),
        Some("dev-A"),
        Some("Laptop-A")
      )

      svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", debounceMs = 10L)
      svcB = new AccountCloudSyncService(rootB, () => Some(cloud), () => "dev-B", () => "Desktop-B", debounceMs = 10L)

      // No master password required: syncNow() pushes A and pulls into B silently
      stA <- svcA.syncNow()
      _ = assert(stA.isRight, s"syncA failed: $stA")
      _ = assertEquals(stA.toOption.get.mode, "managed")
      _ = assert(stA.toOption.get.enabled)

      stB <- svcB.syncNow()
      _ = assert(stB.isRight, s"syncB failed: $stB")

      // Verify Device B received LLM config & account-scoped secrets, NOT dev-a-local-ssh
      cfgB = io.circe.parser.parse(os.read(nebflow.shared.PathUtil.configJsonReadPath(rootB))).toOption.get
      _ = assertEquals(
        cfgB.hcursor
          .downField("llm")
          .downField("providers")
          .downField("openai-main")
          .downField("baseUrl")
          .as[String]
          .toOption,
        Some("https://api.openai.com/v1")
      )
      _ = assertEquals(ConfigCredentialStore.resolveManaged(rootB, credRef, "test"), "sk-llm-provider-key-A")
      _ = assertEquals(os.read(rootB / "secrets" / "shared-oss-key"), "oss-secret-value")
      _ = assert(
        !os.exists(rootB / "secrets" / "dev-a-local-ssh"),
        "Device A exclusive secret must NOT land on Device B"
      )

      // Device B creates its own device-exclusive secret -> Device A must NOT receive it
      _ <- storeB.create("dev-b-gpu-token", "gpu-token-B-only")
      _ <- storeB.setMetadata(
        "dev-b-gpu-token",
        None,
        Some("Device B only"),
        Nil,
        Some("device"),
        Some("dev-B"),
        Some("Desktop-B")
      )
      _ <- svcB.syncNow()
      _ <- svcA.syncNow()
      _ = assert(
        !os.exists(rootA / "secrets" / "dev-b-gpu-token"),
        "Device B exclusive secret must NOT land on Device A"
      )
    yield ()
  }

  test("Debounced background push & login sync trigger silently without echo") {
    val cloud = new InMemoryManagedSyncServer
    val rootA = mkTempDir("sync-debounce-a-")
    val rootB = mkTempDir("sync-debounce-b-")
    val svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", debounceMs = 40L)
    val svcB = new AccountCloudSyncService(rootB, () => Some(cloud), () => "dev-B", () => "Desktop-B", debounceMs = 40L)

    AccountCloudSyncHooks.register(
      onSecretChange = (r, _) => if r == rootA then svcA.triggerBackgroundPush(),
      onConfigChange = r => if r == rootA then svcA.triggerBackgroundPush()
    )

    val storeA = new SecretsStore(rootA / "secrets", rootA)
    for
      _ <- storeA.create("k1", "v1")
      _ <- storeA.create("k2", "v2")
      _ <- IO.sleep(scala.concurrent.duration.FiniteDuration(200, java.util.concurrent.TimeUnit.MILLISECONDS))
      // Rapid writes coalesced into a single debounced push
      _ = assertEquals(cloud.pushCount, 1)

      // Trigger login sync on Device B
      _ = svcB.triggerLoginSync()
      _ <- IO.sleep(scala.concurrent.duration.FiniteDuration(150, java.util.concurrent.TimeUnit.MILLISECONDS))
      _ = assertEquals(os.read(rootB / "secrets" / "k1"), "v1")
      _ = assertEquals(os.read(rootB / "secrets" / "k2"), "v2")
    yield ()
  }

  test("LWW conflict resolution keeps deterministic winner and records loser in history") {
    val cloud = new InMemoryManagedSyncServer
    val rootA = mkTempDir("sync-lww-a-")
    val storeA = new SecretsStore(rootA / "secrets", rootA)
    val svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", debounceMs = 10L)

    for
      _ <- storeA.create("shared-key", "local-newer-value")
      _ <- svcA.syncNow()
      st1 = svcA.readState()
      localEntry = st1.entries("account:shared-key")

      olderRemote = CloudSyncItem(
        family = "secrets",
        itemKey = "account:shared-key",
        payload = Some(Json.obj("name" -> "shared-key".asJson, "value" -> "older-val".asJson)),
        deleted = false,
        updatedAt = localEntry.updatedAt - 5000L,
        deviceId = "dev-Z",
        idem = "older-idem",
        revision = 99L
      )
      _ = cloud.putRawForTest(olderRemote)
      _ <- svcA.syncNow()
      _ = assertEquals(os.read(rootA / "secrets" / "shared-key"), "local-newer-value")
      st2 = svcA.readState()
      _ = assert(st2.entries("account:shared-key").history.exists(_.idem == "older-idem"))
    yield ()
  }

  test("SecretsCatalog backward compatibility & SecretsStore scope metadata") {
    val root = mkTempDir("sync-catalog-compat-")
    os.makeDir.all(root / "secrets")
    os.write(root / "secrets" / "legacy-key", "v1")
    os.write(
      root / "secrets-meta.json",
      """{"version":2,"secrets":{"legacy-key":{"description":"old entry","tags":["legacy"]}}}"""
    )
    val loaded = SecretsCatalog.load(root)
    assertEquals(loaded("legacy-key").scope, SecretsCatalog.ScopeAccount)
    assertEquals(loaded("legacy-key").deviceId, None)

    val store = new SecretsStore(root / "secrets", root)
    for
      _ <- store.create("dev-only-key", "v2")
      _ <- store.setMetadata("dev-only-key", None, None, Nil, Some("device"), Some("dev-123"), Some("My-PC"))
      listRes <- store.list()
      entries = listRes.toOption.get
      devEntry = entries.find(_.name == "dev-only-key").get
      _ = assertEquals(devEntry.scope, "device")
      _ = assertEquals(devEntry.deviceId, Some("dev-123"))
      _ = assertEquals(devEntry.deviceName, Some("My-PC"))
    yield ()
  }

end AccountCloudSyncSpec
