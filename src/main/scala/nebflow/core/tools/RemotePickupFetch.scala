package nebflow.core.tools

import cats.effect.IO

import scala.util.Try

/**
 * RemotePickupFetch —— 跨机 Pop 引用的**工具侧**按需取件编排（2026-11-29 跨机
 * Pop 交付批）。把 gateway `readRemoteFile`（WS 帧腿）已经验证的取件序列收拢成
 * 一个可同步调用的单点，供 PopTool 在一次工具调用内取回对端单件：
 *
 *   ① 探测：`transferListScoped`（scope=browse 父目录**元数据**列举，零字节流动）
 *      → `FileOpenCache.fingerprintFromListing` 拿 {size, mtime} 指纹；
 *   ② 近端优先：指纹齐备且 `FileOpenCache.lookupRemote` 命中 ⇒ 字节从本机持久层
 *      落位 pickup（`ensurePickup`），**零拉取**（探测失败/指纹变/无缓存绝不走此路
 *      ——「绝不显示陈旧内容」红线与 gateway 腿同判）；
 *   ③ 全量拉取：`transferGetScopedChunked`（分块 + 逐块校验 + 断点续传 + 整件
 *      sha 收口）→ 对端出口闸 = 对端 `EgressWhitelist`（scope=browse 专用，本侧
 *      零扩权）→ `PointerPickup` 幂等落盘 → `FileOpenCache.putRemote` 入账。
 *
 * **零新传输协议**：全部步骤都是既有单点（FileTransfer scope=browse 通道 /
 * FileOpenCache / PointerPickup），本对象只做编排；帧面/进度面不在此（gateway
 * WS 腿保持自己的帧编排不动）。任何失败 = `Left(可读原因)`（离线 / 未配对 /
 * 白名单外 / 超 50MiB 闸 / 传输失败都带对端原话），调用方显式上报，绝不静默
 * 回落本机路径。
 */
object RemotePickupFetch:

  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.core.tools.remote-pickup-fetch")

  /** 一次成功取件的读数：pickup 落点 + 字节 + 指纹面读数（`cached` = 近端命中免拉取）。 */
  final case class Fetched(
    pickup: os.Path,
    bytes: Array[Byte],
    size: Long,
    mtimeMs: Long,
    sha16: String,
    cached: Boolean
  )

  /**
   * 取件主入口。`onProgress` 透传给分块腿（Pop 是同步工具调用，无进度帧面，
   * 生产调用传 no-op；保留参数 = 与 gateway 腿同一形状，禁两套签名）。
   */
  def fetch(
    re: RemoteExecutor,
    peer: nebflow.shared.PeerInfo,
    remotePath: String,
    onProgress: (Long, Long, Long) => IO[Unit] = (_, _, _) => IO.unit
  ): IO[Either[String, Fetched]] =
    val normalized = remotePath.replaceAll("""[/\\]+""", "/")
    val slash = normalized.lastIndexOf('/')
    val probeFp: IO[Option[FileOpenCache.Fingerprint]] =
      if slash <= 0 then IO.pure(None)
      else
        re.transferListScoped(peer, normalized.substring(0, slash)).flatMap {
          case Left(err) =>
            // 探测失败 = 旁路（None ⇒ 走全量拉取）。绝不以探测失败放行缓存命中。
            IO(logger.info(s"[pop-fetch] probe ${peer.deviceName}:$remotePath bypass: $err")).as(None)
          case Right(js) =>
            IO.pure(FileOpenCache.fingerprintFromListing(js, normalized.substring(slash + 1)))
        }
    probeFp
      .flatMap {
        case None => pull(re, peer, remotePath, None, onProgress)
        case Some(fp) =>
          IO.blocking(FileOpenCache.lookupRemote(peer.deviceId, remotePath, fp)).flatMap {
            case None => pull(re, peer, remotePath, Some(fp), onProgress)
            case Some(hit) =>
              IO.blocking {
                val pickup = FileOpenCache.ensurePickup(peer.deviceId, remotePath, hit.bytes)
                Fetched(
                  pickup,
                  hit.bytes,
                  hit.bytes.length.toLong,
                  Try(os.mtime(pickup)).getOrElse(0L),
                  hit.sha16,
                  cached = true
                )
              }.map(Right(_))
          }
      }
      .handleErrorWith { e =>
        IO.pure(Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
      }

  /** 全量分块拉取腿（探测旁路 / 指纹不符 / 无缓存）。落盘幂等 = PointerPickup 单点。 */
  private def pull(
    re: RemoteExecutor,
    peer: nebflow.shared.PeerInfo,
    remotePath: String,
    fpOpt: Option[FileOpenCache.Fingerprint],
    onProgress: (Long, Long, Long) => IO[Unit]
  ): IO[Either[String, Fetched]] =
    re
      .transferGetScopedChunked(peer, remotePath, onProgress, totalBytesHint = fpOpt.map(_.size).getOrElse(0L))
      .flatMap {
        case Left(err) => IO.pure(Left(err))
        case Right(res) =>
          IO.blocking {
            val bytes = os.read.bytes(res.path)
            fpOpt.foreach(fp => FileOpenCache.putRemote(peer.deviceId, remotePath, fp, bytes, res.wholeSha256))
            Fetched(
              res.path,
              bytes,
              res.size,
              Try(os.mtime(res.path)).getOrElse(0L),
              res.wholeSha256,
              cached = false
            )
          }.map(Right(_))
      }

end RemotePickupFetch
