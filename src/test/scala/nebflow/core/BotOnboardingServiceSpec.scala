package nebflow.core

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.shared.{MemoryStore, Message, MessageRole, PathUtil, UiMessage}

class BotOnboardingServiceSpec extends FunSuite:

  private def withTempDataRoot(testName: String)(body: os.Path => Unit): Unit =
    val prevRoot = PathUtil.dataRoot
    val tempDir = os.temp.dir(prefix = s"bot-ob-$testName-")
    PathUtil.setDataRoot(tempDir)
    try body(tempDir)
    finally
      PathUtil.setDataRoot(prevRoot)
      os.remove.all(tempDir)

  test("fresh install injects 3 discrete onboarding messages once and is idempotent on re-run") {
    withTempDataRoot("fresh") { tempDir =>
      val sessionStore = new SessionStore(tempDir / "sessions", tempDir / "tasks")
      val botStore = new BotStore(tempDir / "bots" / "bots.json")

      val (meta, _) = sessionStore
        .getOrCreateSession("bot-sess-bot-default", "Stand", sessionKind = Some("bot"))
        .unsafeRunSync()
      val bot = botStore
        .upsertDefaultBot(
          BotRecord(
            id = BotMainUnifyMigration.DefaultBotId,
            name = "Stand",
            isDefault = true,
            createdAt = 1L,
            updatedAt = 1L,
            sessionId = meta.id
          )
        )
        .unsafeRunSync()
      sessionStore.promoteToBotSession(meta.id, bot.id).unsafeRunSync()

      val res1 = BotOnboardingService.ensureFirstRunOnboarding(tempDir, botStore, sessionStore).unsafeRunSync()
      assertEquals(res1, BotOnboardingService.Result.Injected(meta.id))

      val (msgs1, total1) = sessionStore.getUiMessages(meta.id, 0, 20).unsafeRunSync()
      assertEquals(total1, 3)
      assertEquals(msgs1.length, 3)
      val texts = msgs1.collect { case ai: UiMessage.Ai => ai.text }
      assertEquals(texts.length, 3)
      assert(texts(0).contains("管理项目"))
      assert(texts(1).startsWith(BotOnboardingService.ProfileCardPrefix))
      assert(texts(2).startsWith(BotOnboardingService.ModelCardPrefix))

      // Re-run (simulating restart / refresh): strictly idempotent
      val res2 = BotOnboardingService.ensureFirstRunOnboarding(tempDir, botStore, sessionStore).unsafeRunSync()
      assertEquals(res2, BotOnboardingService.Result.AlreadyInjected(meta.id))

      val (_, total2) = sessionStore.getUiMessages(meta.id, 0, 20).unsafeRunSync()
      assertEquals(total2, 3)
    }
  }

  test("returning user with existing conversation history is skipped and marked done") {
    withTempDataRoot("returning") { tempDir =>
      val sessionStore = new SessionStore(tempDir / "sessions", tempDir / "tasks")
      val botStore = new BotStore(tempDir / "bots" / "bots.json")

      val (meta, _) = sessionStore
        .getOrCreateSession("legacy-main", "Stand", sessionKind = Some("bot"))
        .unsafeRunSync()
      sessionStore
        .saveMessagesForSession(meta.id, List(Message(role = MessageRole.User, content = Left("hi"))))
        .unsafeRunSync()
      botStore
        .upsertDefaultBot(
          BotRecord(
            id = BotMainUnifyMigration.DefaultBotId,
            name = "Stand",
            isDefault = true,
            createdAt = 1L,
            updatedAt = 1L,
            sessionId = meta.id
          )
        )
        .unsafeRunSync()

      val res1 = BotOnboardingService.ensureFirstRunOnboarding(tempDir, botStore, sessionStore).unsafeRunSync()
      assertEquals(res1, BotOnboardingService.Result.SkippedReturningUser)

      val (_, total) = sessionStore.getUiMessages(meta.id, 0, 20).unsafeRunSync()
      assertEquals(total, 0)

      val st = BotOnboardingService.getState(tempDir).unsafeRunSync()
      assertEquals(st.state, "done")

      val res2 = BotOnboardingService.ensureFirstRunOnboarding(tempDir, botStore, sessionStore).unsafeRunSync()
      assertEquals(res2, BotOnboardingService.Result.AlreadyDone)
    }
  }

  test("profile persistence updates bot name, avatar, User.md, and marks profileSaved") {
    withTempDataRoot("profile") { tempDir =>
      val botStore = new BotStore(tempDir / "bots" / "bots.json")
      val bot = botStore
        .upsertDefaultBot(
          BotRecord(
            id = BotMainUnifyMigration.DefaultBotId,
            name = "Stand",
            isDefault = true,
            createdAt = 1L,
            updatedAt = 1L,
            sessionId = "bot-sess-bot-default"
          )
        )
        .unsafeRunSync()

      // Update name + avatar
      val renamed = botStore.update(bot.id, name = Some("Jarvis")).unsafeRunSync().toOption.get
      assertEquals(renamed.name, "Jarvis")

      val avatarBytes = Array[Byte](0xff.toByte, 0xd8.toByte, 0xff.toByte, 1, 2, 3)
      val withAvatar = botStore.writeBotAvatar(bot.id, avatarBytes).unsafeRunSync().toOption.get
      assertEquals(withAvatar.avatarUrl, Some(s"/api/bots/${bot.id}/avatar"))

      // Upsert User.md
      val nextMd = BotOnboardingService.upsertUserNameInMarkdown(None, "Kai")
      MemoryStore.saveUserMemory(nextMd).unsafeRunSync()
      val loaded = MemoryStore.loadUserMemory.getOrElse("")
      assertEquals(BotOnboardingService.extractUserNameFromMarkdown(loaded), "Kai")

      val updatedMd = BotOnboardingService.upsertUserNameInMarkdown(Some(loaded), "Alex")
      assertEquals(BotOnboardingService.extractUserNameFromMarkdown(updatedMd), "Alex")

      val st = BotOnboardingService.markProfileSaved(tempDir).unsafeRunSync()
      assertEquals(st.profileSaved, true)
      assertEquals(st.state, "done")
    }
  }
