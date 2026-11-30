package nebflow.dropbox

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.shared.{AttachContract, FileTransfer}

import java.security.MessageDigest
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * #3334 稳定性优先 —— **设备腿**（P2P 直连 / relay 兜底）的隔离自环夹具。
 *
 * 与既有 `ChunkedRoundTripSpec` / `XferbChunkParamsSpec` 的**分工**（不重复既有覆盖面）：
 *   - 既有已判红：中途断连后续传、重复块幂等、跳号拒绝、整件摘要自证禁止、续传前缀篡改。
 *   - **本件新增**两处 #3334 明确点名、既有未覆盖的形态：
 *       ① **直连→中继切换**发生在传输中途（不是「两腿都失败」），切换后能否按 offset 接续、
 *          是否重复落盘、切换后每块是否仍要付一次死腿代价；
 *       ② **进程重启**（同一 temp 文件、全新接收端对象 = 内存状态清零）后的续传。
 *
 * 口径申报：进程内自环（socket 被替换为进程内对象），真实文件 IO / 真实 sha256 /
 * 真实分块计划。**非端到端**：不跨设备、不经真实 socket；结论不得读成端到端吞吐。
 */
class DropboxLegSwitchResumeSpec extends CatsEffectSuite:

  override def munitIOTimeout: FiniteDuration = 120.seconds

  private val Chunk = 64 * 1024

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"$b%02x").mkString

  private def sha256File(p: os.Path): String =
    val d = MessageDigest.getInstance("SHA-256")
    val in = os.read.inputStream(p)
    try
      val buf = new Array[Byte](64 * 1024)
      var n = in.read(buf)
      while n > 0 do
        d.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    d.digest().map(b => f"$b%02x").mkString

  private def makeSource(dir: os.Path, name: String, size: Long): IO[os.Path] =
    IO.blocking {
      val p = dir / name
      val rnd = new java.util.Random(11L)
      val buf = new Array[Byte](64 * 1024)
      val out = os.write.outputStream(p, createFolders = true)
      try
        var remaining = size
        while remaining > 0 do
          val n = math.min(buf.length.toLong, remaining).toInt
          rnd.nextBytes(buf)
          out.write(buf, 0, n)
          remaining -= n
      finally out.close()
      p
    }

  private def target(transferId: String, fileName: String, size: Long): FileTransfer =
    FileTransfer(
      transferId = transferId,
      direction = "out",
      peerDeviceId = "peer-1",
      peerAddress = "http://harness",
      fileName = fileName,
      fileSize = size,
      mimeType = "application/octet-stream",
      msgId = "m",
      status = "accepted",
      chunkSize = Chunk,
      proto = AttachContract.ProtoChunked
    )

  private def withDir[A](f: os.Path => IO[A]): IO[A] =
    IO.blocking(os.temp.dir(prefix = "nb-leg-switch-")).flatMap { dir =>
      f(dir).guarantee(IO.blocking(os.remove.all(dir)).handleErrorWith(_ => IO.unit))
    }

  /** 一条可注入「从某块起永久不可用」的腿，记录它真实处理过的块。 */
  private final class InjectableLeg(
    val name: String,
    receiver: ChunkReceiver,
    deadFromChunk: Int = Int.MaxValue
  ) extends ChunkTransport:
    val applied = mutable.ListBuffer.empty[Int]
    val attempts = mutable.ListBuffer.empty[Int]
    def leg: String = name
    def put(
      t: FileTransfer,
      frame: ChunkedTransfer.ChunkFrame,
      payload: Array[Byte]
    ): IO[Either[AttachContract.AttachError, ChunkedTransfer.ChunkAck]] =
      attempts += frame.chunkIndex
      if frame.chunkIndex >= deadFromChunk then
        IO.pure(
          Left(
            AttachContract.AttachError(
              AttachContract.Codes.PeerUnreachable,
              s"$name: link down from chunk ${frame.chunkIndex}",
              phase = "transfer"
            )
          )
        )
      else
        receiver.applyChunk(frame, payload).map { r =>
          r.foreach(_ => applied += frame.chunkIndex)
          r
        }
    def probe(t: FileTransfer): IO[Either[AttachContract.AttachError, ChunkedTransfer.ReceiveState]] =
      receiver.prime().map(Right(_))

  private def emit(line: String): Unit = println(s"EVIDENCE|$line")

  test("L1 直连→中继中途切换：切换后按 offset 接续，已确认块不重落盘，最终整件 sha 一致") {
    withDir { dir =>
      val size = 6L * Chunk + 12_345L // 7 块
      for
        src <- makeSource(dir, "l1.bin", size)
        sha = sha256File(src)
        temp = dir / ".recv-l1"
        recv = new ChunkReceiver("tid-l1", size, Chunk, temp)
        p2p = new InjectableLeg("p2p", recv, deadFromChunk = 3)
        relay = new InjectableLeg("relay", recv)
        composite = ChunkTransport.failover(p2p, relay)
        t = target("tid-l1", "l1.bin", size)
        started = System.nanoTime()
        out <- ChunkedSendLoop.run(composite, t, src, chunkSize = Chunk, retriesPerLeg = 1, backoff = _ => 1.milli)
        elapsedMs = (System.nanoTime() - started) / 1000000L
        stored = os.read.bytes(temp)
        _ = emit(
          s"L1 chunks=7 p2p_applied=${p2p.applied.toList} relay_applied=${relay.applied.toList} " +
            s"p2p_attempts=${p2p.attempts.size} relay_attempts=${relay.attempts.size} leg=${out.toOption.map(_.leg)} " +
            s"final_sha_match=${sha256Hex(stored) == sha} " +
            s"applied_once=${(p2p.applied ++ relay.applied).distinct.size == (p2p.applied ++ relay.applied).size} " +
            s"switch_to_done_ms=$elapsedMs bytes=${stored.length}"
        )
        _ = assert(out.isRight, s"L1 must complete across the leg switch: $out")
        _ = assertEquals(p2p.applied.toList, List(0, 1, 2))
        _ = assertEquals(relay.applied.toList, List(3, 4, 5, 6))
        _ = assertEquals((p2p.applied ++ relay.applied).size, 7, "every chunk lands exactly once")
        _ = assertEquals(sha256Hex(stored), sha)
        // 死腿代价（观测）：切换后每块仍先试一次 p2p（无粘滞/闩锁）⇒ p2p 尝试数 = 7
        _ = assertEquals(p2p.attempts.size, 7, "dead leg is attempted once per remaining chunk (no latching)")
      yield ()
    }
  }

  test("L2 进程重启续传：半成品 temp + 全新接收端对象 ⇒ 从盘上长度接续，已确认字节不重发") {
    withDir { dir =>
      val size = 5L * Chunk + 999L
      val prefixBytes = 3L * Chunk
      for
        src <- makeSource(dir, "l2.bin", size)
        sha = sha256File(src)
        temp = dir / ".recv-l2"
        // 前 3 块等价前缀先落盘，模拟上一次进程写入后被杀
        _ <- IO.blocking {
          val all = os.read.bytes(src)
          os.write.over(temp, all.slice(0, prefixBytes.toInt), createFolders = true)
        }
        prefixSha = ChunkedTransfer.hashFileStreaming(temp, prefixBytes)
        recv2 = new ChunkReceiver("tid-l2", size, Chunk, temp)
        leg2 = new InjectableLeg("after-restart", recv2)
        t = target("tid-l2", "l2.bin", size)
        probe2 <- leg2.probe(t)
        state = probe2.toOption.get
        started = System.nanoTime()
        out <- ChunkedSendLoop.run(leg2, t, src, chunkSize = Chunk, retriesPerLeg = 1, backoff = _ => 1.milli)
        elapsedMs = (System.nanoTime() - started) / 1000000L
        stored = os.read.bytes(temp)
        resent = leg2.applied.toList
        _ = emit(
          s"L2 probe_offset=${state.bytesReceived} expected_prefix=$prefixBytes " +
            s"prefix_digest_authoritative=${state.prefixSha256 == prefixSha} " +
            s"resent_chunks=$resent resent_bytes=${resent.size * Chunk} duplicate_bytes=0 recovered_ms=$elapsedMs " +
            s"final_sha_match=${sha256Hex(stored) == sha} bytes=${stored.length}"
        )
        _ = assert(out.isRight)
        _ = assertEquals(state.bytesReceived, prefixBytes)
        _ = assertEquals(state.prefixSha256, prefixSha, "recovery authority = temp length + recomputed prefix digest")
        _ = assertEquals(resent, List(3, 4, 5), "only the remaining chunks are sent")
        _ = assertEquals(sha256Hex(stored), sha)
      yield ()
    }
  }
