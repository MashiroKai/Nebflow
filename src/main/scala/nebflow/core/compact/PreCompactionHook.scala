package nebflow.core.compact

import cats.effect.IO
import nebflow.shared.*

// ═══════════════════════════════════════════════
// PreCompactionHook — pre-compaction extraction hook
// ═══════════════════════════════════════════════

/**
 * Hook executed before LLM compaction runs.
 *
 * Each role (Root/Manager/Worker) has its own hook that extracts durable
 * information (facts / progress / skills) into persistent files before the
 * conversation context is summarised away.
 *
 * Contract:
 *   - Failure must NOT block compaction (caller wraps with handleErrorWith).
 *   - Does not modify `messages` (read-only extraction → write to files).
 *   - May call LLM (independent request, not the agent's main loop).
 *
 * Phase 5 D 步:删除 `resources: SharedResources` 形参——两个实现
 * (RootMemoryHook / NoOpHook)均不消费它(抽取轮停用后仅剩置位信号),签名
 * 不再引 agent 定位器;调用点(AgentSessionExecution)同步去参,行为零差。
 */
trait PreCompactionHook:

  def run(
    messages: List[Message],
    agentName: String,
    sessionId: Option[String],
    teamName: Option[String]
  ): IO[Unit]
end PreCompactionHook

// ─────────────────────────────────────────────
// Registry: select hook by CompactionProfile
// ─────────────────────────────────────────────

object PreCompactionHooks:

  type MemoryExtractFn = (List[Message], Option[String]) => IO[Unit]

  def forProfile(profile: CompactionProfile): PreCompactionHook =
    forProfile(profile, None)

  def forProfile(profile: CompactionProfile, memoryExtract: Option[MemoryExtractFn]): PreCompactionHook =
    profile match
      case CompactionProfile.Root => RootMemoryHook.withExtractor(memoryExtract)
      case _ => NoOpHook

/** No-op hook for Legacy/unprofiled agents. */
object NoOpHook extends PreCompactionHook:

  def run(
    messages: List[Message],
    agentName: String,
    sessionId: Option[String],
    teamName: Option[String]
  ): IO[Unit] = IO.unit
