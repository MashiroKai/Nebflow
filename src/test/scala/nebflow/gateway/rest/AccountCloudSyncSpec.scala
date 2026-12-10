package nebflow.gateway.rest

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.SessionStore
import nebflow.core.secrets.{ConfigCredentialStore, E2eeEnvelopeCrypto, SecretsCatalog, SecretsStore}
import nebflow.gateway.*
import nebflow.neblink.core.*
import nebflow.shared.{NebflowLogger, NebflowServiceConfig}
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials}

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class AccountCloudSyncSpec extends CatsEffectSuite:

  private val tempDirs = scala.collection.mutable.ListBuffer.empty[os.Path]

  private def mkTempDir(prefix: String): os.Path =
    val p = os.temp.dir(prefix = prefix)
    tempDirs += p
    p

  override def afterAll(): Unit =
    tempDirs.foreach(p => scala.util.Try(os.remove.all(p)))
    super.afterAll()

  /** 内存模拟云端 `neblink-server` 盲密文存储（仅存 DEK 元数据与密文条目，无任何明文或 KEK）。 */
  private final class InMemoryCloudSyncServer extends CloudSyncTransport:
    private val lock = new Object
    private var dekMeta: Option[CloudDekMeta] = None
    private var blobs: Map[String, CloudSyncItem] = Map.empty
    private var rev: Long = 0L

    def currentDekMeta: Option[CloudDekMeta] = lock.synchronized(dekMeta)
    def currentBlobs: Map[String, CloudSyncItem] = lock.synchronized(blobs)

    override def syncDekGet(): IO[Either[String, CloudDekResponse]] = IO {
      lock.synchronized {
        Right(CloudDekResponse(initialized = dekMeta.isDefined, meta = dekMeta))
      }
    }

    override def syncDekPut(req: CloudDekPutRequest): IO[Either[String, CloudDekMeta]] = IO {
      lock.synchronized {
        val m = CloudDekMeta(req.kdfSalt, req.kdfIterations, req.kekVersion, req.wrappedDekB64, req.dekNonceB64, System.currentTimeMillis())
        dekMeta = Some(m)
        Right(m)
      }
    }

    override def syncDekDelete(): IO[Either[String, Unit]] = IO {
      lock.synchronized {
        dekMeta = None
        blobs = Map.empty
        rev += 1L
        Right(())
      }
    }

    override def syncPull(
      since: Option[String] = None,
      family: Option[String] = None,
      ifNoneMatch: Option[String] = None
    ): IO[Either[String, CloudSyncPullResult]] = IO {
      lock.synchronized {
        val etag = s"\"v$rev\""
        if ifNoneMatch.contains(etag) then
          Right(CloudSyncPullResult(notModified = true, etag = Some(etag), serverTime = System.currentTimeMillis(), items = Nil))
        else
          val items = blobs.values.filter(i => family.forall(_ == i.family)).toList.sortBy(_.revision)
          Right(CloudSyncPullResult(notModified = false, etag = Some(etag), serverTime = System.currentTimeMillis(), items = items))
      }
    }

    override def syncPush(items: List[CloudSyncPushItem]): IO[Either[String, CloudSyncPushResult]] = IO {
      lock.synchronized {
        var applied = 0
        items.foreach { in =>
          val cur = blobs.get(in.itemKey)
          val wins = cur.forall(c => AccountCloudSyncService.compareRank(in.updatedAt, in.deviceId, in.idem, c.updatedAt, c.deviceId, c.idem) > 0)
          if wins then
            rev += 1L
            blobs = blobs.updated(
              in.itemKey,
              CloudSyncItem(in.family, in.itemKey, in.ciphertextB64, in.nonceB64, in.deleted, in.updatedAt, in.deviceId, in.idem, rev)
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

  test("E2eeEnvelopeCrypto: 600k PBKDF2 + AES-256-GCM wrap/unwrap and item roundtrip") {
    val salt = E2eeEnvelopeCrypto.generateSalt()
    val dek = E2eeEnvelopeCrypto.generateDek()
    val pw = "Correct-Horse-Battery-Staple!".toCharArray
    val kek = E2eeEnvelopeCrypto.deriveKek(pw, salt, E2eeEnvelopeCrypto.DefaultIterations).toOption.get
    val wrapped = E2eeEnvelopeCrypto.wrapDek(dek, kek, kekVersion = 1).toOption.get

    val unwrapped = E2eeEnvelopeCrypto.unwrapDek(wrapped.wrappedDekB64, wrapped.dekNonceB64, kek, kekVersion = 1).toOption.get
    assertEquals(unwrapped.toSeq, dek.toSeq)

    // Wrong password fails unwrap
    val wrongKek = E2eeEnvelopeCrypto.deriveKek("Wrong-Password-123".toCharArray, salt, E2eeEnvelopeCrypto.DefaultIterations).toOption.get
    assert(E2eeEnvelopeCrypto.unwrapDek(wrapped.wrappedDekB64, wrapped.dekNonceB64, wrongKek, kekVersion = 1).isLeft)

    // Iterations < 600k rejected
    assert(E2eeEnvelopeCrypto.deriveKek("Correct-Horse-Battery-Staple!".toCharArray, salt, 100_000).isLeft)

    // Item encrypt/decrypt with AAD binding
    val aad = "acct-1|secrets|account:openai"
    val blob = E2eeEnvelopeCrypto.encryptItem("sk-secret-123".getBytes(StandardCharsets.UTF_8), dek, aad).toOption.get
    val plain = E2eeEnvelopeCrypto.decryptItem(blob.ciphertextB64, blob.nonceB64, unwrapped, aad).toOption.get
    assertEquals(new String(plain, StandardCharsets.UTF_8), "sk-secret-123")
    assert(E2eeEnvelopeCrypto.decryptItem(blob.ciphertextB64, blob.nonceB64, unwrapped, "acct-1|secrets|account:other").isLeft)
  }

  test("Two-device E2EE sync: LLM config + account secrets sync, device-scoped secrets stay isolated") {
    val cloud = new InMemoryCloudSyncServer
    val rootA = mkTempDir("e2ee-dev-a-")
    val rootB = mkTempDir("e2ee-dev-b-")

    // Seed Device A with LLM provider + config credential + account secret + device-A-only secret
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
      _ <- storeA.setMetadata("dev-a-local-ssh", None, Some("Device A only"), List("local"), Some("device"), Some("dev-A"), Some("Laptop-A"))

      svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", () => "acct-1")
      svcB = new AccountCloudSyncService(rootB, () => Some(cloud), () => "dev-B", () => "Desktop-B", () => "acct-1")

      // Device A enables & initializes E2EE sync
      stA <- svcA.enableAndInit("MasterPass#2026!".toCharArray)
      _ = assert(stA.isRight, s"enableAndInit failed: $stA")
      _ = assert(stA.toOption.get.unlocked)
      _ = assert(cloud.currentDekMeta.isDefined)
      _ = assert(cloud.currentDekMeta.get.kdfIterations >= 600_000)

      // Cloud blobs must never contain plaintext values
      _ = cloud.currentBlobs.values.foreach { b =>
        assert(!b.ciphertextB64.contains("sk-llm-provider-key-A"))
        assert(!b.ciphertextB64.contains("oss-secret-value"))
        assert(!b.ciphertextB64.contains("ssh-key-only-for-A"))
      }

      // Wrong password on Device B fails unlock
      badUnlock <- svcB.unlock("WrongPass#999".toCharArray)
      _ = assert(badUnlock.isLeft)
      _ = assert(!svcB.isUnlocked)

      // Correct password on Device B unlocks & pulls
      stB <- svcB.unlock("MasterPass#2026!".toCharArray)
      _ = assert(stB.isRight, s"unlock failed: $stB")
      _ = assert(stB.toOption.get.unlocked)

      // Verify Device B received LLM config & account-scoped secrets, NOT dev-a-local-ssh
      cfgB = io.circe.parser.parse(os.read(nebflow.shared.PathUtil.configJsonReadPath(rootB))).toOption.get
      _ = assertEquals(
        cfgB.hcursor.downField("llm").downField("providers").downField("openai-main").downField("baseUrl").as[String].toOption,
        Some("https://api.openai.com/v1")
      )
      _ = assertEquals(ConfigCredentialStore.resolveManaged(rootB, credRef, "test"), "sk-llm-provider-key-A")
      _ = assertEquals(os.read(rootB / "secrets" / "shared-oss-key"), "oss-secret-value")
      _ = assert(!os.exists(rootB / "secrets" / "dev-a-local-ssh"), "Device A exclusive secret must NOT land on Device B")

      // Device B creates its own device-exclusive secret -> Device A must NOT receive it
      _ <- storeB.create("dev-b-gpu-token", "gpu-token-B-only")
      _ <- storeB.setMetadata("dev-b-gpu-token", None, Some("Device B only"), Nil, Some("device"), Some("dev-B"), Some("Desktop-B"))
      _ <- svcB.syncNow()
      _ <- svcA.syncNow()
      _ = assert(!os.exists(rootA / "secrets" / "dev-b-gpu-token"), "Device B exclusive secret must NOT land on Device A")
    yield ()
  }

  test("Forgot-password reset atomically clears cloud DEK & blobs and allows re-init with new password") {
    val cloud = new InMemoryCloudSyncServer
    val rootA = mkTempDir("e2ee-reset-")
    val storeA = new SecretsStore(rootA / "secrets", rootA)
    val svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", () => "acct-1")

    for
      _ <- storeA.create("api-token", "val-1")
      st1 <- svcA.enableAndInit("OldPassword#123".toCharArray)
      _ = assert(st1.isRight)
      _ = assert(cloud.currentBlobs.nonEmpty)

      // Lock clears in-memory DEK
      stLocked <- svcA.lockSync()
      _ = assert(!stLocked.unlocked)

      // Reset clears cloud & re-inits with new password
      stReset <- svcA.resetAndClearCloud(Some("NewPassword#456".toCharArray))
      _ = assert(stReset.isRight)
      _ = assert(stReset.toOption.get.unlocked)

      // Old password can no longer unlock a fresh device
      rootB = mkTempDir("e2ee-reset-b-")
      svcB = new AccountCloudSyncService(rootB, () => Some(cloud), () => "dev-B", () => "Desktop-B", () => "acct-1")
      oldTry <- svcB.unlock("OldPassword#123".toCharArray)
      _ = assert(oldTry.isLeft)
      newTry <- svcB.unlock("NewPassword#456".toCharArray)
      _ = assert(newTry.isRight)
      _ = assertEquals(os.read(rootB / "secrets" / "api-token"), "val-1")
    yield ()
  }

  test("LWW conflict resolution keeps deterministic winner and records loser in history") {
    val cloud = new InMemoryCloudSyncServer
    val rootA = mkTempDir("e2ee-lww-a-")
    val storeA = new SecretsStore(rootA / "secrets", rootA)
    val svcA = new AccountCloudSyncService(rootA, () => Some(cloud), () => "dev-A", () => "Laptop-A", () => "acct-1")

    for
      _ <- storeA.create("shared-key", "local-newer-value")
      _ <- svcA.enableAndInit("MasterPass#2026!".toCharArray)
      st1 = svcA.readState()
      localEntry = st1.entries("account:shared-key")

      // Inject an older remote version into cloud; local must win and record loser in history
      olderRemote = CloudSyncItem(
        family = "secrets",
        itemKey = "account:shared-key",
        ciphertextB64 = "ignored",
        nonceB64 = "ignored",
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

  test("SecretsCatalog backward compatibility & SecretsRoutes scope metadata") {
    val root = mkTempDir("e2ee-catalog-compat-")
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
