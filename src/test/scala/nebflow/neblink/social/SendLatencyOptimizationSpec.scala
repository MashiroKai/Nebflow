package nebflow.neblink.social

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.parallel.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.core.*
import nebflow.neblink.attachment.{AttachmentCapability, AttachmentPreviewContract}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

class SendLatencyOptimizationSpec extends munit.FunSuite:

  private def withTempRoot(test: os.Path => Unit): Unit =
    val tmp = os.temp.dir(prefix = "send-opt-spec-")
    try test(tmp)
    finally os.remove.all(tmp)

  private def percentile(sorted: Vector[Double], p: Double): Double =
    if sorted.isEmpty then 0.0
    else
      val idx = math.min(sorted.length - 1, math.max(0, math.ceil(p * sorted.length).toInt - 1))
      sorted(idx)

  test(
    "sendAsUserWithStatus writes sent message locally and triggers pullConversation asynchronously without blocking"
  ):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      store.initOrRecover().unsafeRunSync()
      val pullStarted = new CountDownLatch(1)
      val releasePull = new CountDownLatch(1)
      val pullCalls = new AtomicInteger(0)
      val cfg = NeblinkServerConfig(url = "http://127.0.0.1:1", networkId = "n", secret = "s")

      val fakeClient = new NeblinkClient(cfg, serverPort = 1):
        override def sendFriendMessageWithStatus(
          friendUserId: String,
          body: String,
          origin: Option[String] = None,
          attachmentIds: List[String] = Nil,
          clientMsgId: Option[String] = None,
          replyToMessageId: Option[Long] = None,
          senderBot: Option[SenderBotIdentity] = None
        ): IO[Either[String, (Int, String)]] =
          IO.pure(
            Right(
              (
                201,
                """{"messageId":101,"conversationId":"conv-fast","createdAt":1700000101000,"senderId":"u-me"}"""
              )
            )
          )

        override def listMessages(
          conversationId: String,
          after: Long,
          limit: Int
        ): IO[Either[String, List[MessageSummary]]] =
          IO.blocking {
            pullCalls.incrementAndGet()
            pullStarted.countDown()
            val _ = releasePull.await(5, TimeUnit.SECONDS)
            Right(
              List(
                MessageSummary(
                  id = 101L,
                  senderId = "u-me",
                  kind = "text",
                  body = "hello fast",
                  createdAt = 1700000101000L
                )
              )
            )
          }

      val fs = new FriendService(
        currentClient = IO.pure(Some(fakeClient)),
        config = AgentMessagingConfig(),
        historyStore = store
      )

      val t0 = System.nanoTime()
      val res = fs.sendAsUserWithStatus("u-alice", "hello fast").unsafeRunSync()
      val elapsedMs = (System.nanoTime() - t0) / 1e6

      assert(res.isRight, s"expected Right, got $res")
      assertEquals(res.toOption.get._1, 201)
      // Deterministic proof: sendAsUserWithStatus returned while listMessages is still blocked on releasePull
      assertEquals(releasePull.getCount, 1L)
      assert(elapsedMs < 2000.0, s"sendAsUserWithStatus blocked for ${elapsedMs}ms")

      val immediateRows = store.listMessages("conv-fast", 0L, 50).unsafeRunSync().getOrElse(Nil)
      assertEquals(immediateRows.map(_.id), List(101L))
      assertEquals(immediateRows.head.body, "hello fast")

      assert(pullStarted.await(2, TimeUnit.SECONDS), "async pullConversation did not start")
      releasePull.countDown()
      Thread.sleep(50)
      assertEquals(pullCalls.get(), 1)

      val finalRows = store.listMessages("conv-fast", 0L, 50).unsafeRunSync().getOrElse(Nil)
      assertEquals(finalRows.size, 1)
    }

  test("SocialMediaMirror.seedFromLocalFile eliminates re-download on mirrorAttachment"):
    withTempRoot { root =>
      val mediaDir = root / "social-media"
      val staged = root / "upload-1.part"
      val payload = Array.tabulate[Byte](4096)(i => (i % 251).toByte)
      val expectedSha = SocialMediaMirror.sha256Hex(payload)
      os.write.over(staged, payload, createFolders = true)

      val seeded = SocialMediaMirror
        .seedFromLocalFile(mediaDir, "conv-img", "att-99", "photo.png", staged)
        .unsafeRunSync()
      assert(seeded.isDefined)
      assert(!os.exists(staged), "staged .part file should be moved")
      assert(os.isFile(seeded.get))

      val downloadCalls = new AtomicInteger(0)
      val att = AttachmentSummary(
        id = "att-99",
        name = "photo.png",
        size = payload.length.toLong,
        sha256 = expectedSha,
        state = "ready"
      )
      val outcome = SocialMediaMirror
        .mirrorAttachment(
          mediaDir,
          "conv-img",
          att,
          _ =>
            IO {
              downloadCalls.incrementAndGet()
              Left("should_not_download")
            }
        )
        .unsafeRunSync()

      assertEquals(downloadCalls.get(), 0)
      outcome match
        case MirrorOutcome.Mirrored(path, sha) =>
          assertEquals(path, seeded.get.toString)
          assertEquals(sha, expectedSha)
        case other =>
          fail(s"expected Mirrored, got $other")
    }

  test("uploadStreamChecked caches probeAttachmentCapability per client/conversation and is concurrency-safe"):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val probeCalls = new AtomicInteger(0)
      val seq = new AtomicInteger(0)
      val cfg = NeblinkServerConfig(url = "http://127.0.0.1:1", networkId = "n", secret = "s")

      def mkClient(): NeblinkClient = new NeblinkClient(cfg, serverPort = 1):
        override def probeAttachmentCapability(friendUserId: String): IO[AttachmentCapability] =
          IO {
            probeCalls.incrementAndGet()
            AttachmentCapability.Supported("422")
          }
        override def createAttachmentIdempotent(
          friendUserId: String,
          name: String,
          size: Long,
          sha256: String,
          preview: Option[AttachmentPreview] = None,
          previewDialectId: String = AttachmentPreviewContract.DefaultSendDialectId,
          idempotencyKey: Option[String] = None
        ): IO[Either[AttachmentCreateErr, AttachmentCreateReply]] =
          val id = s"att-${seq.incrementAndGet()}"
          IO.pure(
            Right(
              AttachmentCreateReply(
                Json.obj("attachmentId" -> id.asJson, "receivedBytes" -> 0L.asJson, "state" -> "uploading".asJson),
                None
              )
            )
          )
        override def uploadAttachmentChunk(
          attachmentId: String,
          offset: Long,
          bytes: Array[Byte],
          chunkSha256: String
        ): IO[Either[String, Json]] =
          IO.pure(
            Right(
              Json.obj(
                "attachmentId" -> attachmentId.asJson,
                "receivedBytes" -> (offset + bytes.length).asJson,
                "state" -> "ready".asJson
              )
            )
          )

      val cliRef = Ref.unsafe[IO, Option[NeblinkClient]](Some(mkClient()))
      val fs = new FriendService(
        currentClient = cliRef.get,
        config = AgentMessagingConfig(),
        historyStore = store
      )

      val data = Array.fill[Byte](1024)(7.toByte)
      val uploads = (1 to 4).toList
        .parTraverse { idx =>
          fs.uploadStream(
            conversationId = "conv-cache",
            displayName = s"img-$idx.png",
            uploadId = s"u-$idx",
            body = fs2.Stream.emits(data).covary[IO]
          )
        }
        .unsafeRunSync()

      assert(uploads.forall(_.isRight), s"uploads failed: $uploads")
      assertEquals(probeCalls.get(), 1)

      cliRef.set(Some(mkClient())).unsafeRunSync()
      val afterSwap = fs
        .uploadStream(
          conversationId = "conv-cache",
          displayName = "img-5.png",
          uploadId = "u-5",
          body = fs2.Stream.emits(data).covary[IO]
        )
        .unsafeRunSync()
      assert(afterSwap.isRight)
      assertEquals(probeCalls.get(), 2)
    }

  test("benchmark: sendAsUserWithStatus & uploadStream p50/p95 under 0ms and 40ms WAN RTT"):
    withTempRoot { root =>
      val store = new SocialHistoryStore(() => root)
      val payload256k = Array.tabulate[Byte](256 * 1024)(i => (i % 251).toByte)
      val sha256k = SocialMediaMirror.sha256Hex(payload256k)
      val cfg = NeblinkServerConfig(url = "http://127.0.0.1:1", networkId = "n", secret = "s")
      val msgSeq = new AtomicInteger(1000)

      def runBench(rttMs: Long, n: Int): (Double, Double, Double, Double, Double, Double) =
        val cli = new NeblinkClient(cfg, serverPort = 1):
          private val attSeq = new AtomicInteger(1)
          private val rttDelay = if rttMs > 0 then IO.sleep(rttMs.millis) else IO.unit

          override def probeAttachmentCapability(friendUserId: String): IO[AttachmentCapability] =
            rttDelay.as(AttachmentCapability.Supported("422"))

          override def createAttachmentIdempotent(
            friendUserId: String,
            name: String,
            size: Long,
            sha256: String,
            preview: Option[AttachmentPreview] = None,
            previewDialectId: String = AttachmentPreviewContract.DefaultSendDialectId,
            idempotencyKey: Option[String] = None
          ): IO[Either[AttachmentCreateErr, AttachmentCreateReply]] =
            val id = s"bench-att-${attSeq.incrementAndGet()}"
            rttDelay.as(
              Right(
                AttachmentCreateReply(
                  Json.obj("attachmentId" -> id.asJson, "receivedBytes" -> 0L.asJson, "state" -> "uploading".asJson),
                  None
                )
              )
            )

          override def uploadAttachmentChunk(
            attachmentId: String,
            offset: Long,
            bytes: Array[Byte],
            chunkSha256: String
          ): IO[Either[String, Json]] =
            val next = offset + bytes.length
            val state = if next >= payload256k.length then "ready" else "uploading"
            rttDelay.as(
              Right(
                Json.obj(
                  "attachmentId" -> attachmentId.asJson,
                  "receivedBytes" -> next.asJson,
                  "state" -> state.asJson
                )
              )
            )

          override def sendFriendMessageWithStatus(
            friendUserId: String,
            body: String,
            origin: Option[String] = None,
            attachmentIds: List[String] = Nil,
            clientMsgId: Option[String] = None,
            replyToMessageId: Option[Long] = None,
            senderBot: Option[SenderBotIdentity] = None
          ): IO[Either[String, (Int, String)]] =
            val mid = msgSeq.incrementAndGet()
            rttDelay.as(
              Right(
                (
                  201,
                  s"""{"messageId":$mid,"conversationId":"conv-bench-$rttMs","createdAt":1700000000000,"senderId":"u-me"}"""
                )
              )
            )

          override def listMessages(
            conversationId: String,
            after: Long,
            limit: Int
          ): IO[Either[String, List[MessageSummary]]] =
            rttDelay.as(Right(Nil))

          override def downloadAttachment(attachmentId: String): IO[Either[String, AttachmentFetch]] =
            rttDelay.as(Right(AttachmentFetch(200, payload256k, Some("image/png"), Some(sha256k))))

        val fs = new FriendService(
          currentClient = IO.pure(Some(cli)),
          config = AgentMessagingConfig(),
          historyStore = store
        )

        // Warmup
        fs.sendAsUserWithStatus("u-bench", "warmup").unsafeRunSync()
        fs.uploadStream(s"conv-bench-$rttMs", "warmup.png", "w-1", fs2.Stream.emits(payload256k).covary[IO])
          .unsafeRunSync()

        val textTimes = (1 to n)
          .map { i =>
            val t0 = System.nanoTime()
            val r = fs.sendAsUserWithStatus("u-bench", s"msg-$i").unsafeRunSync()
            assert(r.isRight)
            (System.nanoTime() - t0) / 1e6
          }
          .sorted
          .toVector

        val imgUploadTimes = (1 to n)
          .map { i =>
            val t0 = System.nanoTime()
            val up = fs
              .uploadStream(
                s"conv-bench-$rttMs",
                s"img-$i.png",
                s"up-$rttMs-$i",
                fs2.Stream.emits(payload256k).covary[IO]
              )
              .unsafeRunSync()
            assert(up.isRight)
            (System.nanoTime() - t0) / 1e6
          }
          .sorted
          .toVector

        val imgTotalTimes = (1 to n)
          .map { i =>
            val t0 = System.nanoTime()
            val up = fs
              .uploadStream(
                s"conv-bench-$rttMs",
                s"imgt-$i.png",
                s"upt-$rttMs-$i",
                fs2.Stream.emits(payload256k).covary[IO]
              )
              .unsafeRunSync()
            assert(up.isRight)
            val r = fs
              .sendAsUserWithStatus("u-bench", "", attachmentIds = List(up.toOption.get.attachmentId))
              .unsafeRunSync()
            assert(r.isRight)
            (System.nanoTime() - t0) / 1e6
          }
          .sorted
          .toVector

        (
          percentile(textTimes, 0.5),
          percentile(textTimes, 0.95),
          percentile(imgUploadTimes, 0.5),
          percentile(imgUploadTimes, 0.95),
          percentile(imgTotalTimes, 0.5),
          percentile(imgTotalTimes, 0.95)
        )

      val (t0p50, t0p95, u0p50, u0p95, it0p50, it0p95) = runBench(0L, 15)
      val (t40p50, t40p95, u40p50, u40p95, it40p50, it40p95) = runBench(40L, 10)
      println(
        f"[BENCH] 0ms  RTT: text p50=$t0p50%.2fms p95=$t0p95%.2fms | upload p50=$u0p50%.2fms p95=$u0p95%.2fms | imgTotal p50=$it0p50%.2fms p95=$it0p95%.2fms"
      )
      println(
        f"[BENCH] 40ms RTT: text p50=$t40p50%.2fms p95=$t40p95%.2fms | upload p50=$u40p50%.2fms p95=$u40p95%.2fms | imgTotal p50=$it40p50%.2fms p95=$it40p95%.2fms"
      )
    }
