package nebflow.core

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import nebflow.shared.NebflowLogger

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Engine-layer worker-executor role gate (worker-executor-only batch, author
 * directive 2026-11-29 20:38:31「从机就是一个我们的执行器，不能有任何的编排能力，
 * 不能调用llm，有自主能力」= 从机无自主能力).
 *
 * A follower/migrating instance is a PURE EXECUTOR: it must run host-issued
 * execution tasks, file transfer, cancel/status/output and connection
 * maintenance — and nothing else. This gate is the engine-level authority the
 * autonomous entry points consult BEFORE doing anything:
 *
 *   - the LLM funnel (`nebflow.llm` createLlm send/sendStream + `LlmKernel`
 *     run/stream) — covers agent sessions, subagent legs, kernels, cache
 *     warming and health probes in one place;
 *   - the autonomous scheduler (`core.scheduler` fireDueTasks);
 *   - startup revival of old orchestration (gateway arms);
 *   - the model probe/UI faces (gateway provider test / model list).
 *
 * It is deliberately NOT prompt text, NOT a UI toggle and NOT "the API key is
 * absent": a follower with configured providers is still refused. It sits on
 * the same resolution authority as the social-channel guard
 * (`nebflow.social.InstanceRoleStore`, owner-managed, device-fingerprint
 * bound, fail-closed) — but lives in `core` because the layer rules forbid
 * core/llm from reaching `social`; the gateway resolves the role at boot and
 * INSTALLS the verdict here (same registry pattern as `LlmRuntimePort`).
 *
 * State semantics:
 *   - `Uninstalled` (nothing installed, e.g. unit-spec trees) ⇒ ALLOW. This is
 *     the zero-regression default for the offline spec suite; the production
 *     boot path ALWAYS installs an explicit state before any background task
 *     starts (GatewayMain, before createLlm / KeepWarmRuntime / bridge
 *     startAll / scheduler / crash sweep).
 *   - `Open(role)` ⇒ allow (unregistered legacy standalone compatibility or
 *     registered standalone/primary).
 *   - `Closed(status, reason)` ⇒ refuse. Fail-closed shapes: registered
 *     follower/migrating, device mismatch, invalid record, or a resolution
 *     FAILURE (`status = "resolve_failed"`).
 *
 * Auditability: every install/refresh and every refusal is appended to
 * `<dataRoot>/role-gate-audit.jsonl` (throttled per key so retry loops cannot
 * flood it). Together with the peer-face provenance (X-Neblink-Device header +
 * LAN/freshness verification on master-issued requests, gateway access logs)
 * this distinguishes host-dispatched executor traffic from local spontaneous
 * activity (sbt etc.), which leaves no dispatch record.
 */
object ExecutorRoleGate:

  final class ExecutorRoleDenied(val site: String, val statusWire: String, val reason: String)
      extends RuntimeException(
        s"executor role gate: '$site' refused (status=$statusWire" +
          (if reason.isEmpty then "" else s", reason=$reason") +
          "): this instance runs as a pure executor — no LLM calls, no local orchestration"
      )

  sealed trait State:
    def allowed: Boolean
    def roleWire: Option[String]
    def statusWire: String
    def reason: String
    def sinceMs: Long

  /** Nothing installed yet: spec trees / non-boot consumers. Allow (zero-regression). */
  case object Uninstalled extends State:
    val allowed: Boolean          = true
    val roleWire: Option[String]  = None
    val statusWire: String        = "uninstalled"
    val reason: String            = ""
    val sinceMs: Long             = 0L

  /** Autonomy allowed: unregistered legacy standalone, or registered standalone/primary. */
  final case class Open(role: String, sinceMs: Long) extends State:
    val allowed: Boolean          = true
    val roleWire: Option[String]  = Some(role)
    val statusWire: String        = role
    val reason: String            = ""
    def withSince(ms: Long): Open = copy(sinceMs = ms)

  /** Autonomy refused: follower/migrating, device_mismatch, invalid, resolve_failed. */
  final case class Closed(status: String, reason: String, sinceMs: Long) extends State:
    val allowed: Boolean                    = false
    val roleWire: Option[String]            = None
    val statusWire: String                  = status
    def withSince(ms: Long): Closed         = copy(sinceMs = ms)

  /** Pure mapping from a role resolution to gate state (primitives only — core must not import nebflow.social). */
  def forResolution(
    allowed: Boolean,
    roleWire: Option[String],
    statusWire: String,
    reasonOpt: Option[String],
    nowMs: Long = System.currentTimeMillis()
  ): State =
    if allowed then
      Open(roleWire.filter(_.nonEmpty).getOrElse("standalone"), nowMs)
    else
      Closed(statusWire, reasonOpt.getOrElse("instance role closes autonomous capability on this executor"), nowMs)

  /** Fail-closed state used when the role record itself cannot be resolved. */
  def failClosed(nowMs: Long = System.currentTimeMillis()): State =
    Closed("resolve_failed", "instance role resolution failed — refusing autonomous capability (fail-closed)", nowMs)

  private val state = new AtomicReference[State](Uninstalled)

  private val logger = NebflowLogger.forName("nebflow.core.role-gate")

  // ── audit ────────────────────────────────────────────────────────────────
  private var auditRootOpt: Option[os.Path] = None
  private val auditLock                     = new Object
  private val lastAuditMs                   = new ConcurrentHashMap[String, java.lang.Long]()
  private val DenialThrottleMs              = 1000L   // per (event, site): retry loops must not flood the journal
  private val SkipThrottleMs                = 30000L  // per-cycle skips (scheduler poll) stay quiet

  private def auditFile: Option[os.Path] = auditRootOpt.map(_ / "role-gate-audit.jsonl")

  private def writeAudit(event: String, st: State, site: String, detail: Json): Unit =
    auditLock.synchronized {
      auditFile match
        case None => ()
        case Some(f) =>
          val row = Json.obj(
            "ts"        -> System.currentTimeMillis().asJson,
            "event"     -> event.asJson,
            "allowed"   -> st.allowed.asJson,
            "status"    -> st.statusWire.asJson,
            "role"      -> st.roleWire.asJson,
            "sinceMs"   -> st.sinceMs.asJson,
            "site"      -> site.asJson,
            "reason"    -> st.reason.asJson,
            "detail"    -> detail
          )
          try os.write.append(f, row.noSpaces + "\n", createFolders = true)
          catch case _: Exception => () // audit must never break the gate decision path
    }

  /** Throttled denial/skip record: first hit always writes; repeats inside the window are dropped. */
  private def auditThrottled(event: String, st: State, site: String, throttleMs: Long, detail: Json = Json.Null): Unit =
    val key     = s"$event|$site|$st"
    val now     = System.currentTimeMillis()
    val prev    = lastAuditMs.get(key)
    if prev == null || now - prev.longValue() >= throttleMs then
      lastAuditMs.put(key, java.lang.Long.valueOf(now))
      writeAudit(event, st, site, detail)

  // ── install / refresh ───────────────────────────────────────────────────

  /** Production install (boot) and role-switch refresh. Always audited. */
  def install(next: State, dataRoot: os.Path): Unit =
    val prev = state.getAndSet(next)
    auditRootOpt = Some(dataRoot)
    val event = if prev == Uninstalled then "install" else "refresh"
    writeAudit(event, next, site = "gate", detail = Json.obj("previous" -> prev.statusWire.asJson))
    logger.info(s"executor role gate: $event -> ${next.statusWire} (allowed=${next.allowed}, previous=${prev.statusWire})")

  /** Promote arm shorthand: open for the given role wire name. */
  def openAs(role: String, dataRoot: os.Path): Unit = install(Open(role, System.currentTimeMillis()), dataRoot)

  /** Demote arm shorthand: close with the resolution's status wire + reason. */
  def closeAs(statusWire: String, reason: String, dataRoot: os.Path): Unit =
    install(Closed(statusWire, reason, System.currentTimeMillis()), dataRoot)

  // ── consultation ────────────────────────────────────────────────────────

  def current: State    = state.get
  def allowed: Boolean  = current.allowed

  /** IO-context check: raises [[ExecutorRoleDenied]] when closed; unit otherwise. Audits denials. */
  def check(site: String): IO[Unit] =
    IO(state.get).flatMap {
      case closed @ Closed(_, _, _) =>
        IO(auditThrottled("deny", closed, site, DenialThrottleMs)) *>
          IO.raiseError(new ExecutorRoleDenied(site, closed.statusWire, closed.reason))
      case _ => IO.unit
    }

  /** Sync-context check (non-IO frames). Left = denied (audited). */
  def checkSync(site: String): Either[ExecutorRoleDenied, Unit] =
    current match
      case closed @ Closed(_, _, _) =>
        auditThrottled("deny", closed, site, DenialThrottleMs)
        Left(new ExecutorRoleDenied(site, closed.statusWire, closed.reason))
      case _ => Right(())

  /** One-line record that a whole entry point was SKIPPED while closed (e.g. boot sweep, scheduler cycle). */
  def noteSkipped(site: String): Unit =
    current match
      case closed @ Closed(_, _, _) => auditThrottled("skip", closed, site, SkipThrottleMs)
      case _ => ()

  /** Status face for GET /instance/role augmentation and admin introspection. */
  def statusJson: Json =
    val st = state.get
    Json.obj(
      "gate"       -> "executor-role".asJson,
      "allowed"    -> st.allowed.asJson,
      "status"     -> st.statusWire.asJson,
      "role"       -> st.roleWire.asJson,
      "reason"     -> (if st.reason.isEmpty then Json.Null else st.reason.asJson),
      "installed"  -> (st != Uninstalled).asJson,
      "sinceMs"    -> (if st == Uninstalled then Json.Null else st.sinceMs.asJson)
    )

  /** Test hook: reset to Uninstalled. Specs MUST call this in their finally. Not used by production code. */
  def resetForSpec(): Unit =
    state.set(Uninstalled)
    auditRootOpt = None
    lastAuditMs.clear()

end ExecutorRoleGate
