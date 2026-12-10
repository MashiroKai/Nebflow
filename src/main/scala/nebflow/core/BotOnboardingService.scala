package nebflow.core

import cats.effect.IO
import cats.syntax.all.*
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.syntax.*
import io.circe.{Decoder, Encoder, Json}
import nebflow.shared.{NebflowLogger, PathUtil, UiMessage}

import java.nio.file.{Files, StandardCopyOption}
import java.util.concurrent.locks.ReentrantLock

/**
 * Bot unify Phase 4: first-run discrete pop-in onboarding for the default Bot.
 *
 * State is persisted in `<dataRoot>/bots/.onboarding-v2.json` so:
 *   - Fresh installs get 3 discrete non-streaming messages injected once into the
 *     default Bot session (intro bubble, profile/name/avatar card, model jump card).
 *   - Returning users (with any existing conversation history or non-empty User.md)
 *     are marked `done` without disturbing their chat stream.
 *   - Page refreshes and restarts are strictly idempotent (`injectedSessionId` guard).
 */
object BotOnboardingService:

  private val log = NebflowLogger.forName("nebflow.core.BotOnboardingService")
  val StateFileName = ".onboarding-v2.json"
  val ProfileCardPrefix = "___BOT_ONBOARDING_PROFILE___"
  val ModelCardPrefix = "___BOT_ONBOARDING_MODEL___"

  private val ioLock = new ReentrantLock()

  case class OnboardingV2State(
    state: String = "pending",
    profileSaved: Boolean = false,
    injectedSessionId: Option[String] = None,
    updatedAt: Long = 0L
  )

  object OnboardingV2State:
    given Decoder[OnboardingV2State] = deriveDecoder[OnboardingV2State]
    given Encoder[OnboardingV2State] = deriveEncoder[OnboardingV2State]

  enum Result:
    case AlreadyDone
    case AlreadyInjected(sessionId: String)
    case SkippedReturningUser
    case NoDefaultBot
    case Injected(sessionId: String)

  private def statePath(dataRoot: os.Path): os.Path =
    dataRoot / "bots" / StateFileName

  private def withLock[A](thunk: => A): IO[A] =
    IO.blocking {
      ioLock.lock()
      try thunk
      finally ioLock.unlock()
    }

  private def readStateSync(dataRoot: os.Path): Option[OnboardingV2State] =
    val p = statePath(dataRoot)
    if !os.isFile(p) then None
    else io.circe.parser.decode[OnboardingV2State](os.read(p)).toOption

  private def writeStateSync(dataRoot: os.Path, st: OnboardingV2State): OnboardingV2State =
    val p = statePath(dataRoot)
    os.makeDir.all(p / os.up)
    val tmp = p / os.up / s"$StateFileName.tmp-${java.util.UUID.randomUUID().toString}"
    os.write.over(tmp, st.asJson.spaces2, createFolders = true)
    Files.move(tmp.toNIO, p.toNIO, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    st

  def getState(dataRoot: os.Path): IO[OnboardingV2State] =
    withLock(readStateSync(dataRoot).getOrElse(OnboardingV2State()))

  def markProfileSaved(dataRoot: os.Path): IO[OnboardingV2State] =
    withLock {
      val cur = readStateSync(dataRoot).getOrElse(OnboardingV2State())
      val next = cur.copy(
        state = "done",
        profileSaved = true,
        updatedAt = System.currentTimeMillis()
      )
      writeStateSync(dataRoot, next)
    }

  def markDone(dataRoot: os.Path): IO[OnboardingV2State] =
    withLock {
      val cur = readStateSync(dataRoot).getOrElse(OnboardingV2State())
      val next = cur.copy(
        state = "done",
        updatedAt = System.currentTimeMillis()
      )
      writeStateSync(dataRoot, next)
    }

  def buildIntroText: String =
    """你好！我是你的默认智能体助手。我可以帮你：
      |
      |• **管理项目**：绑定工作区后，我可以理解代码库、执行命令与协助开发
      |• **调度任务**：拆解复杂需求、协调后台智能体并行推进
      |• **联网搜索**：实时检索资料、阅读网页与整理调研结论
      |• **记住偏好**：逐步了解你的工作习惯与称呼方式
      |
      |在开始之前，先花几秒钟完成基础设置吧。""".stripMargin

  def buildInitialMessages(bot: BotRecord, baseTs: Long = System.currentTimeMillis()): List[UiMessage] =
    val introMsg = UiMessage.Ai(
      text = buildIntroText,
      timestamp = baseTs,
      isRoot = Some(true)
    )
    val profilePayload = Json
      .obj(
        "botId" -> bot.id.asJson,
        "botName" -> bot.name.asJson
      )
      .noSpaces
    val profileMsg = UiMessage.Ai(
      text = s"$ProfileCardPrefix$profilePayload",
      timestamp = baseTs + 1L
    )
    val modelPayload = Json
      .obj(
        "botId" -> bot.id.asJson
      )
      .noSpaces
    val modelMsg = UiMessage.Ai(
      text = s"$ModelCardPrefix$modelPayload",
      timestamp = baseTs + 2L
    )
    List(introMsg, profileMsg, modelMsg)

  def extractUserNameFromMarkdown(raw: String): String =
    val lines = raw.linesIterator.map(_.trim).toList
    val pattern = """^(?:[-*]\s*)?(?:称呼|名字|Name|Call\s*me)\s*[:：]\s*(.+)$""".r
    lines.collectFirst { case pattern(v) if v.trim.nonEmpty => v.trim }.getOrElse("")

  def upsertUserNameInMarkdown(existing: Option[String], userName: String): String =
    val cleanName = userName.trim
    existing.map(_.trim).filter(_.nonEmpty) match
      case None =>
        s"# User\n\n- 称呼：$cleanName\n"
      case Some(content) =>
        val linePattern = """^(\s*(?:[-*]\s*)?(?:称呼|名字|Name|Call\s*me)\s*[:：]\s*)(.*)$""".r
        val lines = content.linesIterator.toList
        var replaced = false
        val updated = lines.map { line =>
          if !replaced then
            line match
              case linePattern(prefix, _) =>
                replaced = true
                s"$prefix$cleanName"
              case _ => line
          else line
        }
        if replaced then updated.mkString("\n") + "\n"
        else s"$content\n- 称呼：$cleanName\n"

  def ensureFirstRunOnboarding(
    dataRoot: os.Path,
    botStore: BotStore,
    sessionStore: SessionStore
  ): IO[Result] =
    withLock(readStateSync(dataRoot)).flatMap {
      case Some(st) if st.state == "done" =>
        IO.pure(Result.AlreadyDone)
      case Some(st) if st.injectedSessionId.exists(_.nonEmpty) =>
        IO.pure(Result.AlreadyInjected(st.injectedSessionId.get))
      case _ =>
        botStore.defaultBot.flatMap {
          case None =>
            IO.pure(Result.NoDefaultBot)
          case Some(bot) =>
            for
              sessions <- sessionStore.listSessions
              hasExistingHistory <- sessions.foldLeftM(false) { (acc, meta) =>
                if acc then IO.pure(true)
                else
                  for
                    hasMain <- sessionStore.hasMessages(meta.id)
                    loadedMain <-
                      if hasMain then IO.pure(true)
                      else sessionStore.loadMessagesForSession(meta.id).map(_.nonEmpty)
                    uiTotal <-
                      if loadedMain then IO.pure(1)
                      else sessionStore.getUiMessages(meta.id, 0, 1).map(_._2)
                  yield loadedMain || uiTotal > 0
              }
              hasUserFile <- IO.blocking {
                val uf = dataRoot / "User.md"
                os.isFile(uf) && os.read(uf).trim.nonEmpty
              }
              res <-
                if hasExistingHistory || hasUserFile then
                  withLock {
                    writeStateSync(
                      dataRoot,
                      OnboardingV2State(
                        state = "done",
                        profileSaved = false,
                        injectedSessionId = None,
                        updatedAt = System.currentTimeMillis()
                      )
                    )
                  }.as(Result.SkippedReturningUser)
                else
                  val msgs = buildInitialMessages(bot)
                  (sessionStore.appendUiMessages(bot.sessionId, msgs) *>
                    sessionStore.flushPendingUiWrites *>
                    withLock {
                      writeStateSync(
                        dataRoot,
                        OnboardingV2State(
                          state = "pending",
                          profileSaved = false,
                          injectedSessionId = Some(bot.sessionId),
                          updatedAt = System.currentTimeMillis()
                        )
                      )
                    }).as(Result.Injected(bot.sessionId))
            yield res
        }
    }

  def runAtBoot(sessionStore: SessionStore): IO[Unit] =
    IO.delay(PathUtil.dataRoot)
      .flatMap(root => ensureFirstRunOnboarding(root, BotStore.default, sessionStore))
      .flatMap {
        case Result.Injected(sid) =>
          log.info(s"BotOnboardingService: injected initial discrete onboarding into session=$sid")
        case Result.SkippedReturningUser =>
          log.info("BotOnboardingService: returning user detected, skipping onboarding")
        case _ =>
          IO.unit
      }
      .handleErrorWith { err =>
        log.warn(s"BotOnboardingService.runAtBoot failed (non-fatal): ${err.getMessage}")
      }

end BotOnboardingService
