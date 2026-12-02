package nebflow.neblink.logto

import cats.effect.IO
import cats.effect.kernel.Ref
import io.circe.Json
import io.circe.syntax.*
import nebflow.neblink.identity.{CredentialDiagnostics, CredentialFailure, *}

import java.security.SecureRandom

/**
 * Authorization Code + PKCE login slots (gateway memory only — restart during
 * a login simply means the user starts over).
 *
 * 登录架构落地批（2026-12-02）：单飞单槽 → **有界多槽**。修前三个登录入口
 * （`stand start` / `stand login` 网页腿 / 官网自动登录）共用一个槽，后来者的
 * `start` 顶掉先行者的待决 flight，先行者的回调命中不中还会把全局状态打成
 * error（「登录成功但别处显示未登录」互踩族，审计问题 #5）。现在**每次 start
 * 自成新槽**（id 由发起方持有，经 auth/start 应答带回、auth/state 的 `slot`
 * 参数读回），回调按 state 精确归位到自己的槽：
 *   · `take` 命中 → 只消费那一个槽的 flight，其它槽零感知；
 *   · 过期 / 无主 state → 只影响（能归属的）那一个槽，sticky success/error
 *     不再被外来的杂散回调清场。
 * 槽上界 [[MaxSlots]]：超限逐最旧淘汰（8 个并发登录已是病态，淘汰即可）。
 *
 * Lifecycle: `start` (pending) → callback `takeFlight(state)` → slot-scoped
 * `succeed` / `fail*`. `GET /api/neblink/auth/state` reads the status —
 * without `slot` = latest slot (legacy shape, 加法 `slotId` 字段), with
 * `slot` = that exact slot; an unknown/pruned id answers `superseded`（终态：
 * 轮询方停止等待）。`success` / `error` stay sticky per slot until pruned, so
 * the CLI poller can still read the outcome after the callback page closes.
 */
final class PkceLoginSession private (
  slots: Ref[IO, Vector[PkceLoginSession.Slot]],
  consumed: Ref[IO, Map[String, String]] // consumed state → slotId (replay attribution)
):

  import PkceLoginSession.*

  /**
   * Begin a login attempt: fresh verifier/state in a NEW slot (status
   * pending). Existing slots are untouched; the map is capped at
   * [[MaxSlots]] (oldest evicted first). Returns the slot id — the caller
   * (initiator) holds it and reads the outcome back through
   * `/api/neblink/auth/state?slot=<id>`.
   */
  def start(verifier: String, state: String, returnTo: Option[String] = None, takeover: Boolean = false): IO[String] =
    for
      id <- IO.delay(newSlotId())
      now = System.currentTimeMillis()
      _ <- slots.update { v =>
        val next = v :+ Slot(id, Some(InFlight(verifier, state, now, returnTo, takeover)), Status.Pending, now)
        if next.length > MaxSlots then next.drop(next.length - MaxSlots) else next
      }
    yield id

  /** Test seam: start with an explicit creation timestamp (expiry tests). */
  private[neblink] def startAt(
    verifier: String,
    state: String,
    createdAt: Long,
    returnTo: Option[String] = None,
    takeover: Boolean = false
  ): IO[String] =
    for
      id <- IO.delay(newSlotId())
      _ <- slots.update { v =>
        val next =
          v :+ Slot(id, Some(InFlight(verifier, state, createdAt, returnTo, takeover)), Status.Pending, createdAt)
        if next.length > MaxSlots then next.drop(next.length - MaxSlots) else next
      }
    yield id

  /**
   * Validate the callback's state and consume the owning slot's in-flight
   * entry. Returns `(slotId, flight)` only on an exact match of a
   * non-expired attempt. Everything else lands WITHOUT disturbing other
   * slots:
   *   · exact match but expired → that slot flips to error
   *   · replay of an already-consumed state → its slot flips to error while
   *     still Pending (a post-outcome replay never clobbers the sticky
   *     success/error the CLI poller is about to read);
   *   · fully unknown state (stray hit / foreign gateway replay) → nothing.
   */
  def takeFlight(state: String): IO[Option[(String, InFlight)]] =
    slots
      .modify { v =>
        val idx = v.indexWhere(_.flight.exists(_.state == state))
        // Ref.modify 的函数形是 `A => (A, B)`：**新状态在前、读数在后**。
        val hit =
          if idx >= 0 then
            val s = v(idx)
            val f = s.flight.getOrElse(sys.error("unreachable: indexWhere predicate guarantees the flight"))
            Option.unless(expired(f))((s.id, f))
          else None
        val next =
          if idx < 0 then v
          else
            val s = v(idx)
            val f = s.flight.getOrElse(sys.error("unreachable: indexWhere predicate guarantees the flight"))
            if expired(f) then
              v.updated(idx, s.copy(flight = None, status = Status.of(CredentialFailure.CallbackStateInvalid)))
            else v.updated(idx, s.copy(flight = None))
        (next, hit)
      }
      .flatMap {
        case some @ Some((slotId, f)) =>
          consumed
            .update(m => m.filter { case (_, sid) => sid != slotId }.updated(f.state, slotId))
            .as(some)
        case None =>
          // No live flight matched: a replay of an already-consumed state (its
          // slot is still resolvable through the consumed map) or a stray hit.
          consumed.get.map(_.get(state)).flatMap {
            case Some(slotId) =>
              // Replay of a consumed state while its slot is still Pending → that
              // slot flips to error; a post-outcome replay never clobbers the
              // sticky success/error the CLI poller is about to read.
              slots
                .update { v =>
                  val idx = v.indexWhere(s => s.id == slotId && s.status == Status.Pending)
                  if idx >= 0 then
                    v.updated(idx, v(idx).copy(status = Status.of(CredentialFailure.CallbackStateInvalid)))
                  else v
                }
                .as(None)
            case None => IO.pure(None)
          }
      }

  /**
   * Store the token-exchange / registration failure (callback renders it).
   *
   * 🔴 缺陷 A（上游 §8.2 第 5 项）：失败**必须**走分类 —— `fail` 是兼容面
   * （自由串经兜底分类进城，原文进**日志**留档、不进用户可见面）；新调用点用
   * [[failClassified]] / [[failDiagnosed]]。
   */
  def fail(slotId: String, message: String): IO[Unit] =
    val diagnostic = CredentialDiagnostics.diagnosticOf(CredentialFailure.Unclassified, message)
    logger.warn(diagnostic.logLine("pkce login failure (unclassified caller)"), "code" -> diagnostic.code) *>
      failDiagnosed(slotId, diagnostic)

  /**
   * Classified failure (缺陷 A): the sticky error now carries a stable code +
   * human reason + next action, so `/auth/state` is machine-readable and the
   * UI never has to print a raw backend string.
   */
  def failClassified(slotId: String, failure: CredentialFailure, detail: String = ""): IO[Unit] =
    failDiagnosed(slotId, CredentialDiagnostics.diagnosticOf(failure, detail))

  /**
   * Sticky, structured failure (fulfilled form — the diagnostic is built by the
   * caller, e.g. from a `Left` channel that already classified it). Unknown
   * slot (pruned concurrently) ⇒ no-op.
   */
  def failDiagnosed(slotId: String, diagnostic: CredentialDiagnostics.Diagnostic): IO[Unit] =
    updateSlot(slotId)(_.copy(status = Status.Error(diagnostic))).void

  /** Enrollment complete — sticky until the slot is pruned. */
  def succeed(slotId: String): IO[Unit] =
    updateSlot(slotId)(_.copy(status = Status.Success)).void

  /** Latest slot's status (legacy single-flight view for `/auth/state`). */
  def current: IO[Status] = slots.get.map(_.lastOption.fold(Status.Idle: Status)(_.status))

  /** Latest slot's id (additive `slotId` field on the wire). */
  def currentSlotId: IO[Option[String]] = slots.get.map(_.lastOption.map(_.id))

  /** A specific slot's live status — `None` = unknown/pruned (superseded). */
  def statusOf(slotId: String): IO[Option[Status]] =
    slots.get.map(_.find(_.id == slotId).map(_.status))

  /**
   * Status as the wire JSON: `{status: idle|pending|success|error|superseded,
   * slotId, error?, code?, reason?, action?}` — `slotId` and the three error
   * keys are **additive** (缺陷 A): old consumers ignore unknown fields and
   * keep reading `error`, which now carries the three-part sentence instead
   * of a raw backend string. `slot = None` reads the latest slot (legacy
   * shape); an unknown requested id answers the **terminal** `superseded`
   * (restart / pruned / foreign id) so a poller stops instead of hanging.
   */
  def statusJson: IO[Json] = statusJsonFor(None)

  def statusJsonFor(slot: Option[String]): IO[Json] =
    slots.get.map { v =>
      slot match
        case Some(id) =>
          v.find(_.id == id) match
            case Some(s) => toJson(s.status, Some(s.id))
            case None => Json.obj("status" -> "superseded".asJson, "slotId" -> id.asJson)
        case None =>
          v.lastOption match
            case Some(s) => toJson(s.status, Some(s.id))
            case None => Json.obj("status" -> "idle".asJson)
    }

  /**
   * Drop a stale pending attempt. Logto authorization codes live ~10 min and
   * our window (15 min) intentionally outlives them: a late callback fails
   * in Logto's token exchange (code expired) rather than the local verifier
   * check — either way the user gets a clean error, never a hung pending
   * state.
   */
  private def expired(f: InFlight): Boolean =
    System.currentTimeMillis() - f.createdAt > ExpiryMs

  private def updateSlot(slotId: String)(f: Slot => Slot): IO[Unit] =
    slots.update { v =>
      val idx = v.indexWhere(_.id == slotId)
      if idx >= 0 then v.updated(idx, f(v(idx))) else v
    }

end PkceLoginSession

object PkceLoginSession:

  private val logger = nebflow.shared.NebflowLogger.forName("nebflow.neblink.pkce")

  final case class InFlight(
    verifier: String,
    state: String,
    createdAt: Long,
    returnTo: Option[String] = None,
    takeover: Boolean = false
  )

  /** One login attempt: the pending flight (until consumed) + its sticky outcome. */
  final case class Slot(id: String, flight: Option[InFlight], status: Status, createdAt: Long)

  sealed trait Status:
    def name: String

  object Status:

    case object Idle extends Status:
      val name = "idle"

    case object Pending extends Status:
      val name = "pending"

    case object Success extends Status:
      val name = "success"

    /**
     * Structured error carrier (缺陷 A / 上游 §8.2 第 5 项)：**不再**是裸串 ——
     * 分类码 + 人话原因 + 下一步动作由 `CredentialDiagnostics` 单点给出。
     */
    final case class Error(diagnostic: CredentialDiagnostics.Diagnostic) extends Status:
      val name = "error"

    /** 分类形态的构造（唯一推荐入口）。 */
    def of(failure: CredentialFailure, detail: String = ""): Status =
      Error(CredentialDiagnostics.diagnosticOf(failure, detail))

    /** 兼容面（老调用点/测试用自由串）：经兜底分类进城，串本身逐字保留为诊断细节。 */
    def error(message: String): Status =
      Error(CredentialDiagnostics.diagnosticOf(CredentialFailure.Unclassified, message))
  end Status

  /**
   * Single-flight expiry: Logto's authorization code is valid for ~10 min;
   * our attempt window closes at 15 min.
   */
  val ExpiryMs: Long = 15 * 60 * 1000L

  /** Slot cap: beyond this, the oldest slot is evicted by the next `start`. */
  val MaxSlots: Int = 8

  private val random = new SecureRandom()

  /** 12-hex slot id (96 bit) — opaque, held by the initiator. */
  private def newSlotId(): String =
    val buf = new Array[Byte](6)
    random.nextBytes(buf)
    buf.map("%02x".format(_)).mkString

  private def toJson(s: Status, slotId: Option[String]): Json =
    val base = s match
      case Status.Idle => Json.obj("status" -> "idle".asJson)
      case Status.Pending => Json.obj("status" -> "pending".asJson)
      case Status.Success => Json.obj("status" -> "success".asJson)
      case Status.Error(d) => Json.obj("status" -> "error".asJson).deepMerge(d.toJson)
    slotId.fold(base)(id => base.deepMerge(Json.obj("slotId" -> id.asJson)))

  def make: IO[PkceLoginSession] =
    for
      slots <- Ref.of[IO, Vector[Slot]](Vector.empty)
      consumed <- Ref.of[IO, Map[String, String]](Map.empty)
    yield new PkceLoginSession(slots, consumed)

  /**
   * Pure-context construction — the gateway allocates route state in class
   * bodies (no IO context there). Single-threaded construction only.
   */
  def unsafe: PkceLoginSession =
    new PkceLoginSession(
      Ref.unsafe[IO, Vector[Slot]](Vector.empty),
      Ref.unsafe[IO, Map[String, String]](Map.empty)
    )

end PkceLoginSession
