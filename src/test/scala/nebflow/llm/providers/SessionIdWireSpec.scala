package nebflow.llm.providers

import munit.FunSuite

class SessionIdWireSpec extends FunSuite:

  private val UuidPattern =
    "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$".r

  test("standard UUID is preserved (lowercased) without prefix") {
    val uuid = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
    assertEquals(SessionIdWire.normalize(Some(uuid)), Some(uuid))
    assertEquals(SessionIdWire.normalize(Some(uuid.toUpperCase)), Some(uuid))
  }

  test("non-standard delegate/ask/dd IDs derive deterministic pure UUIDs") {
    val delegateId = "delegate-nebflow-88c4d96a"
    val askId = "ask-1a2b3c4d"
    val out1 = SessionIdWire.normalize(Some(delegateId))
    val out2 = SessionIdWire.normalize(Some(delegateId))
    val outAsk = SessionIdWire.normalize(Some(askId))

    assertEquals(out1, out2)
    assert(out1.isDefined)
    assert(outAsk.isDefined)
    assertNotEquals(out1, outAsk)

    val uuid1 = out1.get
    val uuidAsk = outAsk.get
    assert(UuidPattern.matches(uuid1), s"not a valid lowercase UUID: $uuid1")
    assert(UuidPattern.matches(uuidAsk), s"not a valid lowercase UUID: $uuidAsk")
    assert(!uuid1.startsWith("delegate-"))
    assert(!uuid1.startsWith("s2a-"))
    // RFC 4122 version 5 & variant 10xx
    assertEquals(uuid1.charAt(14), '5')
    assert(Set('8', '9', 'a', 'b').contains(uuid1.charAt(19)), s"unexpected variant char in $uuid1")
  }

  test("empty, blank, null, and auxiliary IDs return None") {
    assertEquals(SessionIdWire.normalize(None), None)
    assertEquals(SessionIdWire.normalize(Some("")), None)
    assertEquals(SessionIdWire.normalize(Some("   \t\n  ")), None)
    assertEquals(SessionIdWire.normalize(Some(null)), None)
    assertEquals(SessionIdWire.normalize(Some("health-check")), None)
    assertEquals(SessionIdWire.normalize(Some("llm-probe")), None)
    assertEquals(SessionIdWire.normalize(Some("selection-explain")), None)
  }

  test("anthropicUserIdJson produces ZCode-compatible JSON string") {
    val uuid = "d7c3cb54-dd90-4f3f-bbf6-e7898c425cff"
    val jsonStr = SessionIdWire.anthropicUserIdJson(uuid, deviceId = "dev-1")
    val parsed = io.circe.parser.parse(jsonStr).toOption.get.hcursor
    assertEquals(parsed.get[String]("device_id").toOption, Some("dev-1"))
    assertEquals(parsed.get[String]("account_uuid").toOption, Some(""))
    assertEquals(parsed.get[String]("session_id").toOption, Some(uuid))
  }

end SessionIdWireSpec
