package nebflow.core

import cats.effect.unsafe.implicits.global
import munit.FunSuite
import nebflow.actor.RootAgentIdentity
import nebflow.shared.{MemoryStore, Message, MessageRole, PathUtil}

class BotMainUnifyMigrationSpec extends FunSuite:

  test("BotMainUnifyMigration losslessly claims legacy main session, Soul.md, avatar, and projects idempotently") {
    val prevRoot = PathUtil.dataRoot
    val tempDir = os.temp.dir(prefix = "bot-unify-mig-")
    PathUtil.setDataRoot(tempDir)
    try
      val sessionStore = new SessionStore(tempDir / "sessions", tempDir / "tasks")
      val botStore = new BotStore(tempDir / "bots" / "bots.json")

      // Seed legacy Nebula main session with real history
      val (legacyMeta, _) = sessionStore
        .getOrCreateSession("legacy-main-1", "Nebula", agentName = Some(RootAgentIdentity.Name), sessionKind = None)
        .unsafeRunSync()
      val msg = Message(role = MessageRole.User, content = Left("hello legacy stand"))
      sessionStore.saveMessagesForSession(legacyMeta.id, List(msg)).unsafeRunSync()

      // Seed legacy Soul.md, displayName, and avatar
      os.write.over(tempDir / "Soul.md", "# Legacy Soul\nAlways concise.", createFolders = true)
      os.write.over(
        tempDir / "agents" / RootAgentIdentity.Name / "agent.json",
        """{"displayName":"MyStand"}""",
        createFolders = true
      )
      val avatarBytes = Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 1, 2, 3)
      os.write.over(tempDir / "agents" / RootAgentIdentity.Name / "avatar", avatarBytes, createFolders = true)

      val mountedProjects = List("proj-one", "proj-two", "proj-one")

      // First run: Migrated
      val res1 = BotMainUnifyMigration
        .migrate(tempDir, botStore, sessionStore, mountedProjects, preferredSessionId = Some(legacyMeta.id))
        .unsafeRunSync()

      res1 match
        case BotMainUnifyMigration.Result.Migrated(bot, soulCopied, avatarCopied, projectCount) =>
          assertEquals(bot.isDefault, true)
          assertEquals(bot.name, "MyStand")
          assertEquals(bot.sessionId, legacyMeta.id)
          assertEquals(bot.projectIds, List("proj-one", "proj-two"))
          assertEquals(bot.avatarUrl, Some(s"/api/bots/${bot.id}/avatar"))
          assertEquals(soulCopied, true)
          assertEquals(avatarCopied, true)
          assertEquals(projectCount, 2)
        case other =>
          fail(s"Expected Migrated, got $other")

      // Verify legacy session promoted in-place and history preserved verbatim
      val promotedMeta = sessionStore.getSessionMeta(legacyMeta.id).unsafeRunSync().get
      assertEquals(promotedMeta.sessionKind, Some("bot"))
      assertEquals(promotedMeta.botId, Some(BotMainUnifyMigration.DefaultBotId))
      val loadedMsgs = sessionStore.loadMessagesForSession(legacyMeta.id).unsafeRunSync()
      assertEquals(loadedMsgs.size, 1)
      assertEquals(loadedMsgs.head.role, MessageRole.User)

      // Verify Soul copied to per-bot path and original kept intact
      assertEquals(
        MemoryStore.loadBotSoulMemory(BotMainUnifyMigration.DefaultBotId),
        Some("# Legacy Soul\nAlways concise.")
      )
      assert(os.isFile(tempDir / "Soul.md"))
      assertEquals(os.read.bytes(botStore.botAvatarFile(BotMainUnifyMigration.DefaultBotId)).toSeq, avatarBytes.toSeq)

      // Modify per-bot Soul to verify second run does NOT overwrite it
      os.write.over(botStore.botSoulPath(BotMainUnifyMigration.DefaultBotId), "# Edited Bot Soul")
      MemoryStore.invalidateBotSoulCache(BotMainUnifyMigration.DefaultBotId)

      // Second run: Idempotent (AlreadyMigrated, no duplicate bots, no overwrite)
      val res2 = BotMainUnifyMigration
        .migrate(tempDir, botStore, sessionStore, List("proj-three"), preferredSessionId = Some(legacyMeta.id))
        .unsafeRunSync()

      res2 match
        case BotMainUnifyMigration.Result.AlreadyMigrated(bot) =>
          assertEquals(bot.id, BotMainUnifyMigration.DefaultBotId)
          assertEquals(bot.projectIds, List("proj-one", "proj-two"))
        case other =>
          fail(s"Expected AlreadyMigrated, got $other")

      assertEquals(botStore.list.unsafeRunSync().size, 1)
      assertEquals(MemoryStore.loadBotSoulMemory(BotMainUnifyMigration.DefaultBotId), Some("# Edited Bot Soul"))
    finally
      PathUtil.setDataRoot(prevRoot)
      os.remove.all(tempDir)
  }
