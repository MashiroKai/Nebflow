package nebflow.neblink.social

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.core.*
import nebflow.neblink.relay.NeblinkRelayTunnel
import nebflow.shared.{FriendSummary, GroupSummary}

import scala.concurrent.duration.*

class SocialLocalHistoryStoreSpec extends munit.FunSuite:

  private def withTempRoot(test: os.Path => Unit): Unit =
    val tmp = os.temp.dir(prefix = "slh-spec-")
    try test(tmp)
    finally os.remove.all(tmp)

  test(
    "SLH-SCN-001 & 002: message is durable in social.db before ackProcessed fires and redelivery merges idempotently"
  ):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val ackOrder = scala.collection.mutable.ListBuffer.empty[String]
      val clientRef = Ref.unsafe[IO, Option[NeblinkClient]](None)
      val cfg = NeblinkServerConfig(url = "http://127.0.0.1:1", networkId = "n", secret = "s")
      val msg = MessageSummary(
        id = 41L,
        senderId = "u-alice",
        kind = "text",
        body = "durable before ack",
        createdAt = 1700000041000L
      )
      val fakeClient = new NeblinkClient(cfg, serverPort = 1):
        override def listMessages(
          conversationId: String,
          after: Long,
          limit: Int
        ): IO[Either[String, List[MessageSummary]]] =
          IO.pure(Right(List(msg)))

      clientRef.set(Some(fakeClient)).unsafeRunSync()

      val fs = new FriendService(
        currentClient = clientRef.get,
        config = AgentMessagingConfig(),
        ackSender = Some { eventId =>
          IO {
            // Assert row is ALREADY in SQLite when ack fires!
            val rows = store.listMessages("conv-1", 0L, 50).unsafeRunSync().getOrElse(Nil)
            if rows.exists(_.id == 41L) then ackOrder += s"durable:$eventId"
            else ackOrder += s"missing:$eventId"
            NeblinkRelayTunnel.AckOutcome.Sent
          }
        },
        historyStore = store
      )

      val eventPayload = Json.obj(
        "eventId" -> "message-41".asJson,
        "event" -> Json.obj(
          "type" -> "message_new".asJson,
          "payload" -> Json.obj("conversationId" -> "conv-1".asJson, "messageId" -> 41L.asJson)
        )
      )
      fs.onFriendEvent(eventPayload).unsafeRunSync()
      assertEquals(ackOrder.toList, List("durable:message-41"))

      // SLH-SCN-002: redelivery upserts idempotently -> still 1 row
      store.upsertMessages("conv-1", "friend", "u-alice", "Alice", List(msg)).unsafeRunSync()
      val stored = store.listMessages("conv-1", 0L, 50).unsafeRunSync().getOrElse(fail("read failed"))
      assertEquals(stored.size, 1)
      assertEquals(stored.head.body, "durable before ack")
    }

  test("SLH-SCN-003: local delete removes conversation history with zero server round-trips"):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val msgs = List(
        MessageSummary(1L, "u-alice", "text", "first", 1000L),
        MessageSummary(2L, "u-alice", "text", "second", 2000L)
      )
      store.upsertMessages("conv-del", "friend", "u-alice", "Alice", msgs).unsafeRunSync()
      assertEquals(store.listMessages("conv-del", 0L, 50).unsafeRunSync().map(_.size), Right(2))

      val fs = new FriendService(
        currentClient = IO.pure(None), // offline / no client
        config = AgentMessagingConfig(),
        historyStore = store
      )
      val deleted = fs.deleteConversationHistory("conv-del").unsafeRunSync().getOrElse(fail("delete failed"))
      assertEquals(deleted, 2)
      assertEquals(fs.listMessages("conv-del", 0L, 50).unsafeRunSync(), Right(Nil))
    }

  test("SLH-SCN-006 & 007: offline read and search cover >24 conversations across friend and group with no truncation"):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      // Seed 30 friend conversations (> retired 24 limit) + 2 group conversations
      (1 to 30).foreach { i =>
        val cid = f"conv-$i%02d"
        store
          .upsertMessages(
            cid,
            "friend",
            s"u-$i",
            s"Friend $i",
            List(MessageSummary(i.toLong, s"u-$i", "text", s"quarterly planning item $i", 1000L * i))
          )
          .unsafeRunSync()
      }
      store
        .upsertMessages(
          "grp-eng",
          "group",
          "grp-eng",
          "Engineering Group",
          List(MessageSummary(100L, "u-bob", "text", "quarterly planning group sync", 90000L))
        )
        .unsafeRunSync()

      val remarks = Ref.unsafe[IO, Map[String, String]](Map("conv-30" -> "VIP Alice"))
      val fs = new FriendService(
        currentClient = IO.pure(None), // completely offline
        config = AgentMessagingConfig(),
        remarkRef = remarks,
        historyStore = store
      )

      // Offline conversation read
      val msgs = fs.listMessages("conv-30", 0L, 50).unsafeRunSync().getOrElse(fail("offline read failed"))
      assertEquals(msgs.map(_.body), List("quarterly planning item 30"))

      // Offline friend search (all 30 hits returned, no 24-conv truncation)
      val friendRes =
        fs.searchSocialByScope("quarterly planning", "friend").unsafeRunSync().getOrElse(fail("friend search failed"))
      assertEquals(friendRes.hits.size, 30)
      assert(!friendRes.truncated)
      assert(!friendRes.failed)

      // Offline group search
      val groupRes =
        fs.searchSocialByScope("quarterly planning", "group").unsafeRunSync().getOrElse(fail("group search failed"))
      assertEquals(groupRes.hits.size, 1)
      assertEquals(groupRes.hits.head.sourceName, "Engineering Group")
    }

  test("SLH-SCN-008: corrupt store surfaces explicit structured error on read and search instead of silent empty"):
    withTempRoot { root =>
      val dbFile = SocialHistoryStore.dbPathOf(root)
      os.write.over(dbFile, "not-a-valid-sqlite-header-at-all".getBytes("UTF-8"), createFolders = true)

      val store = new SocialHistoryStore(() => root)
      val fs = new FriendService(
        currentClient = IO.pure(None),
        config = AgentMessagingConfig(),
        historyStore = store
      )

      val readRes = fs.listMessages("conv-1", 0L, 50).unsafeRunSync()
      assert(readRes.isLeft, s"Expected Left structured error on corrupt db, got $readRes")
      assert(readRes.left.exists(_.contains("SOCIAL_STORE_CORRUPT")))

      val searchRes = fs.searchSocialByScope("hello", "friend").unsafeRunSync()
      assert(searchRes.isLeft, s"Expected Left structured error on corrupt search, got $searchRes")
      assert(searchRes.left.exists(_.contains("SOCIAL_STORE_CORRUPT")))
    }

  test(
    "SLH-SCN-009, 010, 011: harvest ingests retained history, resumes from harvested_upto, and no-ops against purged server"
  ):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val harvester = new SocialHistoryHarvester(store, pageSize = 2, maxPagesPerRun = 100, pageDelay = Duration.Zero)
      val fetchedAfters = scala.collection.mutable.ListBuffer.empty[Long]
      val cancelRef = Ref.unsafe[IO, Boolean](false)

      val target = HarvestTarget("conv-h", "friend", "u-h", "Harvester")
      // Interrupt after page 1 (messages 1, 2)
      val fetchInterrupted: (String, Long, Int) => IO[Either[String, List[MessageSummary]]] = (_, after, _) =>
        fetchedAfters += after
        if after == 0L then
          IO.pure(
            Right(
              List(MessageSummary(1L, "u-h", "text", "p1-a", 100L), MessageSummary(2L, "u-h", "text", "p1-b", 200L))
            )
          )
        else cancelRef.set(true) *> IO.pure(Left("interrupted"))

      val res1 = harvester
        .harvestAll(List(target), fetchInterrupted, cancelRef)
        .unsafeRunSync()
        .getOrElse(fail("harvest1 failed"))
      assert(res1.cancelled)
      val dsMid = store.getDeliveryState("conv-h").unsafeRunSync().toOption.flatten.get
      assertEquals(dsMid.harvestedUpto, 2L)
      assert(!dsMid.harvestDone)

      // Resume: must start at after=2L without re-fetching after=0L
      fetchedAfters.clear()
      cancelRef.set(false).unsafeRunSync()
      val fetchResume: (String, Long, Int) => IO[Either[String, List[MessageSummary]]] = (_, after, _) =>
        fetchedAfters += after
        if after == 2L then IO.pure(Right(List(MessageSummary(3L, "u-h", "text", "p2-a", 300L))))
        else IO.pure(Right(Nil))

      val res2 =
        harvester.harvestAll(List(target), fetchResume, cancelRef).unsafeRunSync().getOrElse(fail("harvest2 failed"))
      assert(res2.completed)
      assert(!res2.cancelled)
      assertEquals(fetchedAfters.toList, List(2L))
      assertEquals(store.listMessages("conv-h", 0L, 50).unsafeRunSync().map(_.size), Right(3))

      // Subsequent run is a no-op (zero fetches)
      fetchedAfters.clear()
      val res3 =
        harvester.harvestAll(List(target), fetchResume, cancelRef).unsafeRunSync().getOrElse(fail("harvest3 failed"))
      assert(res3.completed)
      assertEquals(fetchedAfters.toList, Nil)

      // SLH-SCN-011: Era-2 purged server (returns empty immediately) -> completes cleanly & sets marker
      val purgedRoot = root / "purged"
      os.makeDir.all(purgedRoot)
      val purgedStore = new SocialHistoryStore(() => purgedRoot)
      val purgedHarvester = new SocialHistoryHarvester(purgedStore, pageSize = 50, pageDelay = Duration.Zero)
      val cancel2 = Ref.unsafe[IO, Boolean](false)
      val resPurged = purgedHarvester
        .harvestAll(List(target), (_, _, _) => IO.pure(Right(Nil)), cancel2)
        .unsafeRunSync()
        .getOrElse(fail("purged harvest failed"))
      assert(resPurged.completed)
      assertEquals(purgedStore.isGlobalHarvestDone.unsafeRunSync(), Right(true))
    }

  test("SLH-SCN-012 & 013: attachment mirrors with sha256 verification and degrades visibly on 410 or mismatch"):
    withTempRoot { root =>
      val mediaDir = SocialHistoryStore.mediaDirOf(root)
      val payload = "hello-binary-attachment".getBytes("UTF-8")
      val sha = SocialMediaMirror.sha256Hex(payload)
      val attOk = AttachmentSummary(
        id = "att-ok",
        name = "notes.txt",
        size = payload.length.toLong,
        sha256 = sha,
        state = "ready"
      )

      val okOutcome = SocialMediaMirror
        .mirrorAttachment(
          mediaDir,
          "conv-1",
          attOk,
          _ => IO.pure(Right(AttachmentFetch(200, payload, None, Some(sha))))
        )
        .unsafeRunSync()
      okOutcome match
        case MirrorOutcome.Mirrored(path, actualSha) =>
          assertEquals(actualSha, sha)
          assert(os.isFile(os.Path(path)))
          assertEquals(
            SocialMediaMirror.inspectLocalAttachment(Some(path), attOk, mediaDir, "conv-1"),
            LocalMediaStatus.Available(os.Path(path))
          )
        case other => fail(s"Expected Mirrored, got $other")

      // Expired (410) -> visible placeholder
      val attExp = AttachmentSummary(id = "att-exp", name = "gone.bin", size = 10L, sha256 = sha, state = "ready")
      val expOutcome = SocialMediaMirror
        .mirrorAttachment(
          mediaDir,
          "conv-1",
          attExp,
          _ => IO.pure(Right(AttachmentFetch(410, Array.emptyByteArray, None, None)))
        )
        .unsafeRunSync()
      assertEquals(expOutcome, MirrorOutcome.Placeholder("attachment_expired"))

      // Corrupt sha256 -> visible placeholder, file not persisted
      val badOutcome = SocialMediaMirror
        .mirrorAttachment(
          mediaDir,
          "conv-1",
          attExp,
          _ => IO.pure(Right(AttachmentFetch(200, "wrong-bytes".getBytes("UTF-8"), None, None)))
        )
        .unsafeRunSync()
      badOutcome match
        case MirrorOutcome.Placeholder(reason) => assert(reason.startsWith("sha256_mismatch"))
        case other => fail(s"Expected Placeholder, got $other")
      assert(!os.exists(SocialMediaMirror.targetPath(mediaDir, "conv-1", "att-exp", "gone.bin")))
    }

  test(
    "SLH-SCN-017 & 018: budget eviction preserves un-acked floor, backup VACUUM INTO works, and corrupt DB quarantines at boot"
  ):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val bigBody = "x" * 2048
      val msgs = (1L to 40L).map(i => MessageSummary(i, "u-a", "text", s"$i-$bigBody", i * 1000L)).toList
      store.upsertMessages("conv-evict", "friend", "u-a", "Alice", msgs).unsafeRunSync()

      // Protect message_id >= 35 as un-acked floor
      val deleted = store
        .evictToBudget(budgetBytes = 4096L, unackedFloorByConv = Map("conv-evict" -> 35L), batchSizePerConv = 10)
        .unsafeRunSync()
        .getOrElse(fail("evict failed"))
      assert(deleted > 0)
      val remaining = store.listMessages("conv-evict", 0L, 100).unsafeRunSync().getOrElse(Nil)
      assert(remaining.exists(_.id >= 35L))
      assert(remaining.forall(_.id >= 35L) || remaining.size < 40)

      // Backup VACUUM INTO
      val backupFile = store.backupVacuumInto().unsafeRunSync().getOrElse(fail("backup failed"))
      assert(os.isFile(backupFile))

      // SLH-SCN-018: Corrupt DB at boot -> quarantined, fresh DB rebuilt for live delivery
      val dbFile = SocialHistoryStore.dbPathOf(root)
      os.write.over(dbFile, "corrupted-bytes-xyz".getBytes("UTF-8"))
      val bootRes = store.initOrRecover().unsafeRunSync()
      assert(bootRes.isLeft)
      assert(store.lastCorruptionNotice.exists(_.code == SocialHistoryStore.CodeCorrupt))
      val quarantined = os.list(SocialHistoryStore.dbDirOf(root)).filter(_.last.contains(".corrupt-"))
      assert(quarantined.nonEmpty)
      // Live write after recovery succeeds
      assert(
        store
          .upsertMessages(
            "conv-live",
            "friend",
            "u-a",
            "Alice",
            List(MessageSummary(1L, "u-a", "text", "after-recovery", 9999L))
          )
          .unsafeRunSync()
          .isRight
      )
    }

  test(
    "SLH-SCN-019 & 020: offline roster fallback renders with remarks and server refresh overwrites disbanded groups"
  ):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      store.saveRosterFriends(List(FriendSummary("u-1", "alice", "Alice"))).unsafeRunSync()
      store
        .saveRosterGroups(List(GroupSummary("g-1", "Alpha"), GroupSummary("g-disbanded", "Old Group")))
        .unsafeRunSync()
      store
        .upsertMessages("conv-1", "friend", "u-1", "Alice", List(MessageSummary(1L, "u-1", "text", "hi", 1000L)))
        .unsafeRunSync()

      val clientRef = Ref.unsafe[IO, Option[NeblinkClient]](None)
      val remarks = Ref.unsafe[IO, Map[String, String]](Map("u-1" -> "Bestie Alice"))
      val fs = new FriendService(
        currentClient = clientRef.get,
        config = AgentMessagingConfig(),
        remarkRef = remarks,
        historyStore = store
      )

      // Offline: conversations and groups fall back to snapshot with local remarks
      val offlineConvs = fs.listConversations.unsafeRunSync().getOrElse(fail("offline convs failed"))
      assertEquals(offlineConvs.head.friend.remark, Some("Bestie Alice"))
      val offlineGroups = fs.listGroups.unsafeRunSync().getOrElse(fail("offline groups failed"))
      assertEquals(offlineGroups.map(_.groupId).toSet, Set("g-1", "g-disbanded"))

      // Online refresh overwrites snapshot (disbanded group removed)
      val cfg = NeblinkServerConfig(url = "http://127.0.0.1:1", networkId = "n", secret = "s")
      val onlineClient = new NeblinkClient(cfg, serverPort = 1):
        override def listGroups: IO[Either[String, List[GroupSummary]]] =
          IO.pure(Right(List(GroupSummary("g-1", "Alpha"))))
      clientRef.set(Some(onlineClient)).unsafeRunSync()

      val refreshedGroups = fs.listGroups.unsafeRunSync().getOrElse(fail("online groups failed"))
      assertEquals(refreshedGroups.map(_.groupId), List("g-1"))
      assertEquals(store.listRosterGroups().unsafeRunSync().map(_.map(_.groupId)), Right(List("g-1")))
    }

  test("SLH-PAGINATION: listMessagesBeforeWithMedia paginates across sparse >4000 ID gaps without false hasMore=false"):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val msgs = List(
        MessageSummary(1L, "u-1", "text", "oldest-1", 1000L),
        MessageSummary(2L, "u-1", "text", "oldest-2", 2000L),
        MessageSummary(3L, "u-1", "text", "oldest-3", 3000L),
        MessageSummary(10001L, "u-1", "text", "recent-1", 10000L),
        MessageSummary(10002L, "u-1", "text", "recent-2", 11000L),
        MessageSummary(10003L, "u-1", "text", "recent-3", 12000L)
      )
      assert(store.upsertMessages("conv-sparse", "friend", "u-1", "Alice", msgs).unsafeRunSync().isRight)

      val (p1, hasMore1) = store
        .listMessagesBeforeWithMedia("conv-sparse", Long.MaxValue, limit = 3)
        .unsafeRunSync()
        .getOrElse(fail("p1 failed"))
      assertEquals(p1.map(_.message.id), List(10001L, 10002L, 10003L))
      assertEquals(hasMore1, true)

      val (p2, hasMore2) = store
        .listMessagesBeforeWithMedia("conv-sparse", p1.head.message.id, limit = 3)
        .unsafeRunSync()
        .getOrElse(fail("p2 failed"))
      assertEquals(p2.map(_.message.id), List(1L, 2L, 3L))
      assertEquals(hasMore2, false)

      // Also verify limit=2 crosses the 10001 -> 3 gap cleanly
      val (q1, qMore1) = store
        .listMessagesBeforeWithMedia("conv-sparse", Long.MaxValue, limit = 2)
        .unsafeRunSync()
        .getOrElse(fail("q1 failed"))
      assertEquals(q1.map(_.message.id), List(10002L, 10003L))
      assertEquals(qMore1, true)

      val (q2, qMore2) = store
        .listMessagesBeforeWithMedia("conv-sparse", q1.head.message.id, limit = 2)
        .unsafeRunSync()
        .getOrElse(fail("q2 failed"))
      assertEquals(q2.map(_.message.id), List(3L, 10001L))
      assertEquals(qMore2, true)

      val (q3, qMore3) = store
        .listMessagesBeforeWithMedia("conv-sparse", q2.head.message.id, limit = 2)
        .unsafeRunSync()
        .getOrElse(fail("q3 failed"))
      assertEquals(q3.map(_.message.id), List(1L, 2L))
      assertEquals(qMore3, false)
    }
end SocialLocalHistoryStoreSpec
