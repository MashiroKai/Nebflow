package nebflow.llm.decision

import cats.effect.{Deferred, IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import munit.FunSuite
import nebflow.core.SessionStore
import nebflow.llm.kernel.KernelCallSites
import nebflow.shared.{ContentBlock, Message, MessageRole}

import java.nio.file.Files
import scala.concurrent.duration.*

class SessionAutoTitleSpec extends FunSuite:

  private def withSessionStore[A](f: SessionStore => IO[A]): A =
    val dir = os.Path(Files.createTempDirectory("auto-title-spec-"))
    try
      val store = new SessionStore(dir / "sessions", dir / "tasks")
      f(store).unsafeRunSync()
    finally
      os.remove.all(dir)

  test("fallbackTitle truncates long message to 16 chars with ellipsis") {
    assertEquals(SessionAutoTitleLeg.fallbackTitle("   "), "新对话")
    assertEquals(SessionAutoTitleLeg.fallbackTitle("帮我查一下明天的天气"), "帮我查一下明天的天气")
    val longMsg = "这是一条非常长的用户第一条消息用来测试截断兜底逻辑是否正常工作"
    val out = SessionAutoTitleLeg.fallbackTitle(longMsg)
    assertEquals(out, longMsg.take(16) + "…")
  }

  test("stripSystemReminders removes injected reminder tags before fallback or title gen") {
    val raw =
      "<system-reminder>Now: 2026-12-07 22:32:39 +08:00</system-reminder>\n" +
        "<system-reminder>以下消息来自网页控制台</system-reminder>\n" +
        "帮我设计一组7*7像素的bot头像 用于替换我们目前的bot预设头像"
    assertEquals(
      SessionAutoTitleLeg.stripSystemReminders(raw),
      "帮我设计一组7*7像素的bot头像 用于替换我们目前的bot预设头像"
    )
    assertEquals(
      SessionAutoTitleLeg.fallbackTitle(raw),
      "帮我设计一组7*7像素的bot头…"
    )
  }

  test("sanitizeTitle strips quotes and falls back on blank") {
    assertEquals(SessionAutoTitleLeg.sanitizeTitle("  「天气查询」  \n忽略第二行", "兜底"), "天气查询")
    assertEquals(SessionAutoTitleLeg.sanitizeTitle("   \n  ", "兜底"), "兜底")
  }

  test("firstUserMessageText ignores non-user, injected, and reminder-only messages") {
    val msgs = List(
      Message(MessageRole.User, Left("injected"), source = Some("mail")),
      Message(MessageRole.Assistant, Left("hello")),
      Message(
        MessageRole.User,
        Right(
          List(
            ContentBlock.Text("<system-reminder>Now: 2026-12-07 22:32:39</system-reminder>"),
            ContentBlock.Text("  真实的第一个问题  ")
          )
        )
      )
    )
    assertEquals(SessionAutoTitleLeg.firstUserMessageText(msgs), Some("真实的第一个问题"))
  }

  test("generateTitle silently falls back when registry is unconfigured/null") {
    val title = SessionAutoTitleLeg.generateTitle(null, "帮我写一封请假邮件给王经理并抄送人事部门").unsafeRunSync()
    assertEquals(title, "帮我写一封请假邮件给王经理并抄送…")
  }

  test("autoTitleFromUserText renames temp session immediately and emits sessionRenamed") {
    withSessionStore { store =>
      for
        meta <- store.createSession("新对话", sessionKind = Some("temp"))
        sentRef <- Ref.of[IO, List[Json]](Nil)
        res <- SessionAutoTitleLeg.autoTitleFromUserText(
          store,
          null,
          json => sentRef.update(_ :+ json),
          meta.id,
          "帮我设计一组7*7像素的bot头像 用于替换我们目前的bot预设头像"
        )
        updated <- store.getSessionMeta(meta.id)
        frames <- sentRef.get
      yield
        assertEquals(res, Some("帮我设计一组7*7像素的bot头…"))
        assertEquals(updated.map(_.name), Some("帮我设计一组7*7像素的bot头…"))
        assertEquals(frames.size, 1)
        assertEquals(frames.head.hcursor.downField("type").as[String].toOption, Some("sessionRenamed"))
        assertEquals(frames.head.hcursor.downField("sessionId").as[String].toOption, Some(meta.id))
        assertEquals(frames.head.hcursor.downField("name").as[String].toOption, Some("帮我设计一组7*7像素的bot头…"))
    }
  }

  test("autoTitleFromUserText and autoTitleIfNeeded do not overwrite custom name or non-temp session") {
    withSessionStore { store =>
      for
        customTemp <- store.createSession("我的自定义标题", sessionKind = Some("temp"))
        botSess <- store.createSession("新对话", sessionKind = Some("bot"))
        sentRef <- Ref.of[IO, List[Json]](Nil)
        r1 <- SessionAutoTitleLeg.autoTitleFromUserText(store, null, j => sentRef.update(_ :+ j), customTemp.id, "新问题")
        r2 <- SessionAutoTitleLeg.autoTitleIfNeeded(
          store,
          null,
          j => sentRef.update(_ :+ j),
          customTemp.id,
          List(Message(MessageRole.User, Left("新问题")))
        )
        r3 <- SessionAutoTitleLeg.autoTitleFromUserText(store, null, j => sentRef.update(_ :+ j), botSess.id, "新问题")
        m1 <- store.getSessionMeta(customTemp.id)
        m2 <- store.getSessionMeta(botSess.id)
        frames <- sentRef.get
      yield
        assertEquals(r1, None)
        assertEquals(r2, None)
        assertEquals(r3, None)
        assertEquals(m1.map(_.name), Some("我的自定义标题"))
        assertEquals(m2.map(_.name), Some("新对话"))
        assertEquals(frames, Nil)
    }
  }

  test("KernelCallSites.all includes SessionAutoTitle") {
    assert(KernelCallSites.all.exists(_.id == KernelCallSites.SessionAutoTitle.id))
  }

  test("autoTitleWithGenerator immediately persists fallback title while async LLM call runs in parallel") {
    withSessionStore { store =>
      for
        meta <- store.createSession("新对话", sessionKind = Some("temp"))
        sentRef <- Ref.of[IO, List[Json]](Nil)
        gate <- Deferred[IO, Unit]
        started <- Deferred[IO, Unit]
        fiber <- SessionAutoTitleLeg
          .autoTitleWithGenerator(
            store,
            null,
            json => sentRef.update(_ :+ json),
            meta.id,
            "帮我设计一组7*7像素的bot头像 用于替换我们目前的bot预设头像",
            4.seconds
          ) { (_, _, _) =>
            started.complete(()) *> gate.get.as("7x7像素Bot头像设计")
          }
          .start
        _ <- started.get
        // Before LLM finishes (user may have exited/switched), fallback title is already persisted & emitted
        midMeta <- store.getSessionMeta(meta.id)
        midFrames <- sentRef.get
        _ <- gate.complete(())
        outcome <- fiber.joinWithNever
        finalMeta <- store.getSessionMeta(meta.id)
        finalFrames <- sentRef.get
      yield
        assertEquals(midMeta.map(_.name), Some("帮我设计一组7*7像素的bot头…"))
        assertEquals(midFrames.size, 1)
        assertEquals(
          midFrames.head.hcursor.downField("name").as[String].toOption,
          Some("帮我设计一组7*7像素的bot头…")
        )
        assertEquals(outcome, Some("7x7像素Bot头像设计"))
        assertEquals(finalMeta.map(_.name), Some("7x7像素Bot头像设计"))
        assertEquals(finalFrames.size, 2)
        assertEquals(
          finalFrames.last.hcursor.downField("name").as[String].toOption,
          Some("7x7像素Bot头像设计")
        )
    }
  }

  test("autoTitleWithGenerator preserves manual rename made while async LLM call is in flight") {
    withSessionStore { store =>
      for
        meta <- store.createSession("新对话", sessionKind = Some("temp"))
        sentRef <- Ref.of[IO, List[Json]](Nil)
        gate <- Deferred[IO, Unit]
        started <- Deferred[IO, Unit]
        fiber <- SessionAutoTitleLeg
          .autoTitleWithGenerator(
            store,
            null,
            json => sentRef.update(_ :+ json),
            meta.id,
            "帮我查一下明天的天气预报",
            4.seconds
          ) { (_, _, _) =>
            started.complete(()) *> gate.get.as("明日天气查询")
          }
          .start
        _ <- started.get
        _ <- store.renameSession(meta.id, "用户手动标题")
        _ <- gate.complete(())
        outcome <- fiber.joinWithNever
        finalMeta <- store.getSessionMeta(meta.id)
      yield
        assertEquals(outcome, None)
        assertEquals(finalMeta.map(_.name), Some("用户手动标题"))
    }
  }
