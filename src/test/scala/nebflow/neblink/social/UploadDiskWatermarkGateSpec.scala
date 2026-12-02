package nebflow.neblink.social

import cats.effect.IO
import munit.CatsEffectSuite
import nebflow.neblink.core.{AgentMessagingConfig, NeblinkClient}
import nebflow.shared.{DiskWatermark, PathUtil}

/**
 * 磁盘 A 档写闸 · 上传腿（hostprotect-p2 · 方案稿 4.4「暂停非必要写入」）。
 *
 * 钉死（判据与负控锚点见批证据 negative-control-disk-a.md）：
 *  - 数据根低于水位 ⇒ `uploadStream` **整单拒**：结构化拒因
 *    `("disk_watermark_low", 可读说明)`；**先于登录闸、先于任何落盘、先于任何体读取**
 *    （`body` 流未动 = 不攒内存——「不许把磁盘问题变成内存问题」红线）；
 *  - 磁盘健康 ⇒ 闸零侵入（未登录腿照旧 `not_logged_in`，逐字既有语义）；
 *  - 恢复（evaluate 回健康）/ 关闸（watermarkGb=0）⇒ 放行（不闩死）。
 *
 * 负控：摘除 `uploadStreamChecked` 头部闸臂 ⇒ 用例 1 红（落 `not_logged_in`）；
 * 突变「低态闩死不恢复」⇒ 用例 3 红。
 */
class UploadDiskWatermarkGateSpec extends CatsEffectSuite:

  private val GiB: Long = 1024L * 1024L * 1024L
  private val gw = DiskWatermark.current
  private def nowMs: Long = System.currentTimeMillis()

  /** 现场保护：进低态测完回健康态（单例状态只影响写闸读面，恢复 = 全放行）。 */
  private def withLow[A](use: => IO[A]): IO[A] =
    IO(gw.evaluate(None, None, Some(1L), nowMs = nowMs))
      .flatMap(_ => IO.defer(use).guarantee(IO(gw.evaluate(None, None, Some(Long.MaxValue), nowMs = nowMs))))

  private def newService: FriendService =
    new FriendService(IO.pure(Option.empty[NeblinkClient]), AgentMessagingConfig())

  private def codeOf(out: Either[(String, String), ?]): Option[String] = out.swap.toOption.map(_._1)

  test("低于水位 ⇒ 整单拒 disk_watermark_low（先于登录闸、零落盘、体零读取）"):
    withLow {
      val fs = newService
      val part = PathUtil.dataRoot / "attach-uploads" / "wm-gate-spec-1.part"
      val existedBefore = os.exists(part)
      fs.uploadStream("conv", "a.bin", "wm-gate-spec-1", fs2.Stream.empty[IO]).map { out =>
        assertEquals(codeOf(out), Some("disk_watermark_low"))
        assert(out.swap.toOption.exists(_._2.contains("watermark")), "拒因必须人类可读（点名水位闸）")
        // 零落盘：本次上传的 .part 不存在（测前不存在 ⇒ 测后也不存在）
        assertEquals(os.exists(part), existedBefore)
      }
    }

  test("磁盘健康 ⇒ 闸零侵入：未登录腿逐字既有语义（not_logged_in）"):
    gw.evaluate(None, None, Some(Long.MaxValue), nowMs = nowMs) // 显式健康态
    newService.uploadStream("conv", "a.bin", "wm-gate-spec-2", fs2.Stream.empty[IO]).map { out =>
      assertEquals(codeOf(out), Some("not_logged_in"))
    }

  test("恢复 ⇒ 放行（低态不闩死；关闸 0 亦恒放行）"):
    withLow {
      val fs = newService
      for
        _ <- IO(gw.evaluate(Some(0.0), None, Some(1L), nowMs = nowMs)) // 关闸：即便仍“低”也放行
        off <- fs.uploadStream("conv", "a.bin", "wm-gate-spec-3", fs2.Stream.empty[IO])
        _ <- IO(gw.evaluate(None, None, Some(3 * GiB), nowMs = nowMs)) // 回升健康
        up <- fs.uploadStream("conv", "a.bin", "wm-gate-spec-4", fs2.Stream.empty[IO])
      yield
        assertEquals(codeOf(off), Some("not_logged_in"))
        assertEquals(codeOf(up), Some("not_logged_in"))
    }
end UploadDiskWatermarkGateSpec
