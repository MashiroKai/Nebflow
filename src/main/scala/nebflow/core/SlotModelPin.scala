package nebflow.core

import io.circe.{Decoder, Encoder}
import nebflow.shared.AgentModelConfig

/** Per-run category model snapshot. Separate from provider-concurrency PinnedChain. */
final case class SlotModelPin(
  slot: String,
  model: Option[AgentModelConfig],
  runId: String,
  pinnedAt: Long,
  running: Boolean = true
)

object SlotModelPin:
  given Encoder[SlotModelPin] = Encoder.forProduct5("slot", "model", "runId", "pinnedAt", "running")(p => (p.slot, p.model, p.runId, p.pinnedAt, p.running))
  given Decoder[SlotModelPin] = Decoder.forProduct5("slot", "model", "runId", "pinnedAt", "running")(SlotModelPin.apply)
