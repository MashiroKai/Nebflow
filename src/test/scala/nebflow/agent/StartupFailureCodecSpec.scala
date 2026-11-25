package nebflow.agent

import io.circe.parser.decode
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.SubAgentTask

class StartupFailureCodecSpec extends FunSuite:
  test("startup failure metadata round trips independently of protected execution status") {
    val row = SubAgentTask("id", "parent", "agent", "prompt", "description", "pending-recovery", 0, 1L,
      None, None, "delegate", executionStatus = Some("suspended"),
      startupFailureReason = Some("adapter"), startupFailureGeneration = Some("run"))
    val decoded = decode[SubAgentTask](row.asJson.noSpaces).toOption.get
    assertEquals(decoded.startupFailureReason, Some("adapter"))
    assertEquals(decoded.startupFailureGeneration, Some("run"))
    assertEquals(decoded.status, "pending-recovery")
    assertEquals(decoded.executionStatus, Some("suspended"))
  }
