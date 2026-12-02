package nebflow.core.desktop

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import io.circe.syntax.*
import munit.CatsEffectSuite
import nebflow.core.tools.{DesktopRecordStartTool, DesktopRecordStopTool, ToolContext}

import scala.collection.mutable

/*
 * cu-stage2 P2（2026-12-02）· 桌面录制测试（**零真实录制运行**——帧循环控制器全走
 * 注入缝；产物根经 rootOverride 指到临时目录，绝不触真实数据根 captures/）。
 *
 * 钉死：
 *  1. 参数钳制（纯函数）：frameMs 200-5000 缺省 1000；时长 10-300 缺省 120；帧数上限
 *     = 时长×频率向下取整、下限 1 张（自终止安全网）。
 *  2. 两腿循环脚本静态红线：零输入动词（无 SendInput/SendKeys/SetCursorPos/
 *     osascript keystroke/cliclick——录制是纯观测面）；Windows dir psQuote（单引号
 *     翻倍）；mac 腿 $$ 转义保持 bash 运行期展开；loopCommand 平台分派＋
 *     EncodedCommand UTF-16LE 可解码回原脚本。
 *  3. 引擎级单路全流程（假控制器）：start→第二路 RECORD-BUSY→stop 杀树＋
 *     manifest.json 落盘＋清态→再 stop RECORD-INACTIVE；同秒重开目录加序号防覆盖。
 *  4. manifest/statusJson 字段契约。
 *  5. 工具面门控：desktop_record **写类同门**（开关关拒／急停拒＝WRITE-KILL-ALL／
 *     放行占熔断 1 格，3 次后第 4 次拒）；desktop_record_stop 安全动词（匿名身份拒、
 *     无在录如实回错 RECORD-INACTIVE 不计熔断、放行审计 ok）。
 */
class DesktopRecordSpec extends CatsEffectSuite:

  override def munitIOTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(1, "min")

  private val ctx = ToolContext(projectRoot = "/tmp", sessionId = Some("cu-record-probe"))
  private val sid = "cu-record-probe"
  private val auditRows = mutable.ArrayBuffer[JsonObject]()

  // 每测前全缝复位（零跨测残留；开关钉开=放行路径，开关关的专测再改钉）。
  override def beforeEach(context: munit.BeforeEach): Unit =
    DesktopRecord.reset()
    DesktopRecord.rootOverride = None
    DesktopRecord.controller = DesktopRecord.LiveController
    DesktopWriteGate.DesktopWriteBreaker.reset()
    DesktopWriteGate.DesktopWriteBreaker.clockMillis = () => System.currentTimeMillis()
    DesktopWriteGate.KillSwitch.reset()
    DesktopWriteGate.switchOverride = Some(true)
    DesktopWrite.reset()
    DesktopWrite.Audit.reset()
    auditRows.clear()

  private def tmpRoot(): os.Path = os.temp.dir(prefix = "cu-record-test")

  private def inputOf(fields: (String, io.circe.Json)*): JsonObject = JsonObject(fields*)

  /** 假控制器：记录 launch/killTree 调用；绝不启动真实进程。 */
  private class FakeController(ok: Boolean = true) extends DesktopRecord.Controller:
    val launched = mutable.ArrayBuffer[(List[String], os.Path)]()
    val killed = mutable.ArrayBuffer[Long]()

    def launch(cmd: List[String], dir: os.Path): IO[Either[String, Long]] = IO {
      launched += ((cmd, dir))
      if ok then Right(424242L) else Left("record launch failed: boom")
    }
    def killTree(pid: Long): IO[Unit] = IO { killed += pid }

  private def installAuditSink(): Unit =
    DesktopWrite.Audit.install(row => IO { auditRows += row })
    auditRows.clear()

  private val expectedPlatform =
    if DesktopObserve.isWindows then "windows" else if DesktopObserve.isMac then "macos" else "other"

  // ══════════ 1. 参数钳制与帧数上限（纯函数）══════════

  test("参数钳制：frameMs/时长缺省与越界钳制") {
    assertEquals(DesktopRecord.clampFrameMs(None), 1000)
    assertEquals(DesktopRecord.clampFrameMs(Some(50)), 200, "below min clamps up")
    assertEquals(DesktopRecord.clampFrameMs(Some(999_999)), 5000, "above max clamps down")
    assertEquals(DesktopRecord.clampFrameMs(Some(800)), 800)
    assertEquals(DesktopRecord.clampDurationSec(None), 120)
    assertEquals(DesktopRecord.clampDurationSec(Some(1)), 10)
    assertEquals(DesktopRecord.clampDurationSec(Some(99_999)), 300)
    assertEquals(DesktopRecord.clampDurationSec(Some(45)), 45)
  }

  test("帧数上限 = 时长×频率向下取整；下限 1 张（自终止安全网）") {
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(1000, 120)), 120)
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(500, 10)), 20)
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(300, 10)), 33)
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(5000, 300)), 60)
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(5000, 10)), 2)
    assertEquals(DesktopRecord.maxFrames(DesktopRecord.RecordRequest(10_000_000, 1)), 1)
  }

  // ══════════ 2. 两腿循环脚本静态红线（零输入动词）══════════

  test("Windows 腿脚本红线：零输入动词；dir psQuote 单引号翻倍；上限自终止") {
    val script = DesktopRecord.windowsLoopScript("C:\\tmp\\it's dir", 1000, 42)
    List("SendInput", "SendKeys", "mouse_event", "keybd_event", "SetCursorPos").foreach { banned =>
      assert(!script.contains(banned), s"loop script must never contain input verb: $banned")
    }
    assert(script.startsWith(DesktopRecord.WindowsLoopPreamble))
    assert(script.contains("CopyFromScreen"), "frame leg must capture the screen only")
    assert(script.contains("'C:\\tmp\\it''s dir'"), s"dir must be psQuoted: $script")
    assert(script.contains("$i -lt 42"), s"loop must self-terminate at the cap: $script")
    assert(script.contains("-Milliseconds 1000"))
  }

  test("macOS 腿脚本红线：screencapture -x 零输入；$$ 转义保持 bash 运行期展开；dir 双引号包裹") {
    val script = DesktopRecord.macLoopScript("/tmp/rec dir", 1000, 42)
    List("keystroke", "cliclick", "osascript", "open -a").foreach { banned =>
      assert(!script.contains(banned), s"mac loop must never contain input verb: $banned")
    }
    assert(script.contains("screencapture -x"))
    // 字面 $ 必须活到运行期（Scala 插值若吃掉 $$ 会变成空展开＝路径损坏）
    assert(script.contains("$i -lt 42"), s"loop var must survive to bash: $script")
    assert(script.contains("$(printf '%05d' $i)"), s"printf frame name must survive: $script")
    assert(script.contains("i=$((i+1))"))
    assert(script.contains("\"/tmp/rec dir/frame_"), s"dir must stay double-quoted: $script")
    assert(script.contains("sleep 1.00"), s"frameMs 1000 => 1.00s sleep: $script")
  }

  test("loopCommand 平台分派：windows=EncodedCommand(UTF-16LE) 可解码回原脚本；否则 bash -c") {
    val cmd = DesktopRecord.loopCommand("C:\\tmp\\rec", DesktopRecord.RecordRequest(1000, 42))
    if DesktopObserve.isWindows then
      assertEquals(cmd.take(4), List("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand"))
      val decoded = new String(java.util.Base64.getDecoder.decode(cmd(4)), java.nio.charset.StandardCharsets.UTF_16LE)
      assert(decoded.contains("CopyFromScreen"))
      assert(decoded.contains("$i -lt 42"), s"decoded loop must self-terminate: $decoded")
    else
      assertEquals(cmd.take(2), List("bash", "-c"))
      assert(cmd(2).contains("screencapture -x"))
  }

  // ══════════ 3. 单路互斥与会话目录 ══════════

  test("同秒重开防覆盖：目录已存在 ⇒ 序号后缀（-2、-3），产物互不覆盖") {
    val root = tmpRoot()
    DesktopRecord.rootOverride = Some(root)
    val stamp = "20990101_000000"
    val first = DesktopRecord.newSessionDir(stamp)
    os.makeDir.all(first)
    val second = DesktopRecord.newSessionDir(stamp)
    os.makeDir.all(second)
    val third = DesktopRecord.newSessionDir(stamp)
    assertEquals(first, root / stamp)
    assertEquals(second, root / s"$stamp-2")
    assertEquals(third, root / s"$stamp-3")
  }

  test("start 失败路径：launch Left ⇒ 会话态不置位；换好控制器后可再开") {
    val root = tmpRoot()
    DesktopRecord.rootOverride = Some(root)
    val bad = new FakeController(ok = false)
    DesktopRecord.controller = bad
    DesktopRecord
      .start(DesktopRecord.RecordRequest(1000, 120))
      .flatMap {
        case Left(e) =>
          IO {
            assert(e.contains("boom"), e)
            assertEquals(DesktopRecord.activeSession, None, "failed launch must not occupy the slot")
            assertEquals(bad.launched.size, 1)
          }
        case Right(_) => IO(fail("failed launch must not start"))
      }
      .flatMap { _ =>
        DesktopRecord.controller = new FakeController()
        DesktopRecord.start(DesktopRecord.RecordRequest(1000, 120)).map {
          case Left(e) => fail(s"retry with good controller must succeed: $e")
          case Right(_) => ()
        }
      }
  }

  // ══════════ 4. 全流程（假控制器）：start→busy→stop→inactive ══════════

  test("全流程：start→第二路 RECORD-BUSY→stop 杀树＋manifest 落盘＋清态→再 stop RECORD-INACTIVE") {
    DesktopRecord.rootOverride = Some(tmpRoot())
    val fake = new FakeController()
    DesktopRecord.controller = fake
    DesktopRecord
      .start(DesktopRecord.RecordRequest(1000, 120))
      .flatMap {
        case Left(e) => IO(fail(s"start must succeed: $e"))
        case Right(session) =>
          IO {
            assert(
              session.dir.toString.startsWith(DesktopRecord.rootOverride.get.toString),
              s"session dir must live under the injected tmp root: $session"
            )
            assertEquals(session.pid, 424242L)
            assertEquals(fake.launched.size, 1)
            assertEquals(fake.launched.head._2, session.dir, "loop must be launched into the session dir")
            assertEquals(DesktopRecord.activeSession.map(_.pid), Some(424242L))
          }.flatMap { _ =>
            IO {
              os.write.over(session.dir / "frame_00000.png", Array[Byte](1))
              os.write.over(session.dir / "frame_00001.png", Array[Byte](2))
              os.write.over(session.dir / "loop.log", "log line")
            }.flatMap { _ =>
              DesktopRecord.start(DesktopRecord.RecordRequest(500, 10)).flatMap {
                case Left(e) =>
                  IO {
                    assert(e.startsWith("RECORD-BUSY"), e)
                    assertEquals(fake.launched.size, 1, "busy refusal must not launch a second loop")
                  }
                case Right(_) => IO(fail("second start must be refused (single route)"))
              }
            }
          }.flatMap { _ =>
            DesktopRecord.stop().flatMap {
              case Left(e) => IO(fail(s"stop must succeed: $e"))
              case Right(manifest) =>
                IO {
                  assertEquals(fake.killed, mutable.ArrayBuffer(424242L), "stop must kill the loop process tree")
                  assertEquals(
                    manifest("frames").flatMap(_.asNumber).flatMap(_.toInt),
                    Some(2),
                    "decoy files must not count"
                  )
                  assertEquals(manifest("frameMs").flatMap(_.asNumber).flatMap(_.toInt), Some(1000))
                  assertEquals(manifest("maxDurationSec").flatMap(_.asNumber).flatMap(_.toInt), Some(120))
                  assertEquals(manifest("platform").flatMap(_.asString), Some(expectedPlatform))
                  assertEquals(DesktopRecord.activeSession, None, "stop must clear the session state")
                  val mf = session.dir / "manifest.json"
                  assert(os.exists(mf), "manifest.json must be written into the session dir")
                  val parsed = io.circe.parser.parse(os.read(mf))
                  assertEquals(parsed.flatMap(_.hcursor.downField("frames").as[Int]), Right(2))
                  assertEquals(parsed.flatMap(_.hcursor.downField("dir").as[String]), Right(session.dir.toString))
                }
            }
          }
      }
      .flatMap { _ =>
        DesktopRecord.stop().map {
          case Left(e) => assertEquals(e.takeWhile(_ != ':'), "RECORD-INACTIVE")
          case Right(_) => fail("stop with nothing recording must fail")
        }
      }
  }

  test("statusJson：无录制 = 单键 active:false；录制中 = dir/pid/frameMs/cap/frames 齐") {
    DesktopRecord.statusJson
      .flatMap { idle =>
        IO {
          assertEquals(idle("active").flatMap(_.asBoolean), Some(false))
          assertEquals(idle.size, 1, "idle status must expose only the active flag")
        }
      }
      .flatMap { _ =>
        DesktopRecord.rootOverride = Some(tmpRoot())
        DesktopRecord.controller = new FakeController()
        DesktopRecord.start(DesktopRecord.RecordRequest(800, 60)).flatMap {
          case Left(e) => IO(fail(e))
          case Right(_) =>
            DesktopRecord.statusJson.flatMap { st =>
              IO {
                assertEquals(st("active").flatMap(_.asBoolean), Some(true))
                assertEquals(st("pid").flatMap(_.asNumber).flatMap(_.toInt), Some(424242))
                assertEquals(st("frameMs").flatMap(_.asNumber).flatMap(_.toInt), Some(800))
                assertEquals(st("maxDurationSec").flatMap(_.asNumber).flatMap(_.toInt), Some(60))
                assertEquals(st("frames").flatMap(_.asNumber).flatMap(_.toInt), Some(0))
                assert(st("dir").flatMap(_.asString).exists(_.startsWith(DesktopRecord.rootOverride.get.toString)))
                assert(st.contains("elapsedSec"))
              }
            }
        }
      }
  }

  // ══════════ 5. 工具面门控（desktop_record 写类同门）══════════

  test("静态面：desktop_record 免目标形状（TargetFreeVerbs 单点）；写类名单收录") {
    assertEquals(DesktopWriteGate.TargetFreeVerbs, Vector("desktop_key", "desktop_record"))
    val d = DesktopWriteGate.staticCheck(callerOk = true, switchOn = true, verb = "desktop_record", input = inputOf())
    assertEquals(d, DesktopWriteGate.StaticDecision.NeedRuntimeProbe, "record needs no target window")
    assert(DesktopWriteGate.isWriteVerb("desktop_record"), "record start rides the write-verb gate")
  }

  test("工具面：开关关 → desktop_record 拒绝（审计 denied 行；零 launch）") {
    DesktopRecord.rootOverride = Some(tmpRoot())
    val fake = new FakeController()
    DesktopRecord.controller = fake
    installAuditSink()
    DesktopWriteGate.switchOverride = Some(false)
    DesktopRecordStartTool.call(inputOf("frameMs" -> 1000.asJson), ctx).map { r =>
      assert(r.isLeft, "record start must be refused while the switch is off")
      assertEquals(fake.launched.size, 0, "no loop may launch when denied")
      val row = auditRows.lastOption.getOrElse(fail("no audit row"))
      assertEquals(row("verb").flatMap(_.asString), Some("desktop_record"))
      assertEquals(row("result").flatMap(_.asString), Some("denied"))
      assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.CodeSwitchOff))
    }
  }

  test("工具面：急停全局 → desktop_record 拒绝（WRITE-KILL-ALL 卡前零 launch）") {
    DesktopRecord.rootOverride = Some(tmpRoot())
    val fake = new FakeController()
    DesktopRecord.controller = fake
    installAuditSink()
    DesktopWriteGate.KillSwitch.stopAll()
    DesktopRecordStartTool.call(inputOf(), ctx).map { r =>
      assert(r.isLeft)
      assert(r.left.toOption.exists(_.message.contains("WRITE-KILL-ALL")), r.toString)
      assertEquals(fake.launched.size, 0)
      val row = auditRows.lastOption.getOrElse(fail("no audit row"))
      assertEquals(row("code").flatMap(_.asString), Some(DesktopWriteGate.KillSwitch.CodeKillAll))
    }
  }

  test("工具面：放行 → 假控制器 launch＋ok 审计＋熔断占 1 格（3 轮后第 4 次 start 拒）") {
    DesktopRecord.rootOverride = Some(tmpRoot())
    val fake = new FakeController()
    DesktopRecord.controller = fake
    installAuditSink()
    val start = DesktopRecordStartTool.call(inputOf("frameMs" -> 800.asJson, "maxDurationSec" -> 60.asJson), ctx)
    val stop = DesktopRecordStopTool.call(inputOf(), ctx)
    List.fill(3)(start.flatMap(sr => stop.map(sr2 => (sr, sr2)))).sequence.flatMap { rs =>
      assert(rs.forall(_._1.isRight), s"three record starts must pass: $rs")
      assert(rs.forall(_._2.isRight), s"three record stops must pass: $rs")
      assert(rs.head._1.toOption.get.contains("record-start"), rs.head._1.toString)
      assert(rs.head._2.toOption.get.contains("desktop_record stopped"), rs.head._2.toString)
      assertEquals(DesktopWriteGate.DesktopWriteBreaker.snapshot(sid).approved, 3, "each start occupies one slot")
      val stopOk = auditRows.count { row =>
        row("verb").flatMap(_.asString) == Some("desktop_record_stop") &&
        row("result").flatMap(_.asString) == Some("ok")
      }
      assertEquals(stopOk, 3, "each stop audits one ok row")
      start.flatMap { r4 =>
        assert(r4.isLeft, "4th record start must hit the session limit")
        assert(r4.left.toOption.exists(_.message.contains("写类熔断")), r4.toString)
        IO {
          assertEquals(fake.launched.size, 3, "denied start must not launch")
          assertEquals(fake.killed.size, 3, "each stop kills the loop tree")
        }
      }
    }
  }

  test("工具面：stop 安全动词——无在录如实回错（RECORD-INACTIVE）不计熔断；匿名身份拒") {
    DesktopRecord.rootOverride = Some(tmpRoot())
    DesktopRecord.controller = new FakeController()
    installAuditSink()
    DesktopRecordStopTool.call(inputOf(), ctx).flatMap { r =>
      IO {
        assert(r.isLeft)
        assert(r.left.toOption.exists(_.message.contains("RECORD-INACTIVE")), r.toString)
        assertEquals(
          DesktopWriteGate.DesktopWriteBreaker.snapshot(sid),
          DesktopWriteGate.DesktopWriteBreaker.Snapshot(0, 0, 0L),
          "stop must never touch the breaker (stopping removes the sensitive surface)"
        )
        val row = auditRows.lastOption.getOrElse(fail("no audit row"))
        assertEquals(row("verb").flatMap(_.asString), Some("desktop_record_stop"))
        assertEquals(row("code").flatMap(_.asString), Some("RECORD-INACTIVE"))
      }
    }
  }

  test("工具面：stop 匿名身份 → 拒绝（安全动词仍要身份；无审计行）") {
    installAuditSink()
    val anon = ToolContext(projectRoot = "/tmp", sessionId = None)
    DesktopRecordStopTool.call(inputOf(), anon).map { r =>
      assert(r.isLeft)
      assert(r.left.toOption.exists(_.message.contains("permission denied")), r.toString)
      assertEquals(auditRows.size, 0, "anonymous refusal happens before audit")
    }
  }

end DesktopRecordSpec
