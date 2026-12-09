package nebflow.shared

import io.circe.parser.*
import io.circe.syntax.*

final class SocialMessageLocatorSpec extends munit.FunSuite:

  test("build and parse round-trip across friend, group, and device kinds"):
    val cases = List(
      ("friend", "conv-123", "42"),
      ("group", "grp-abc-99", "10086"),
      ("device", "dev-win-01", "msg-uuid-1234"),
      ("friend", "conv with space/slash?x", "m#1&2=3%4")
    )
    cases.foreach { case (kind, convId, msgId) =>
      val built = SocialMessageLocator.build(
        kind = kind,
        conversationId = convId,
        messageId = msgId,
        createdAt = Some(1733750000000L),
        senderId = Some("alice"),
        displayName = Some("Alice Remark")
      )
      assert(built.isRight, clue(built))
      val loc = built.toOption.get
      val uri = loc.uri
      assert(uri.startsWith(s"nfmsg://$kind/"), clue(uri))
      val parsed = SocialMessageLocator.parse(uri)
      assert(parsed.isRight, clue(parsed))
      val p = parsed.toOption.get
      assertEquals(p.kind, kind)
      assertEquals(p.conversationId, convId)
      assertEquals(p.messageId, msgId)
      assertEquals(p.uri, uri)
    }

  test("reject invalid locator URIs and invalid build inputs"):
    val invalidUris = List(
      "",
      "   ",
      "http://friend/conv-1?m=1",
      "nfmsg://bot/conv-1?m=1",
      "nfmsg://Friend/conv-1?m=1",
      "nfmsg://friend/conv-1",
      "nfmsg://friend/conv-1?",
      "nfmsg://friend/conv-1?m=",
      "nfmsg://friend/conv-1?x=1",
      "nfmsg://friend/conv-1?m=1&m=2",
      "nfmsg://friend/?m=1",
      "nfmsg://friend/conv-1/extra?m=1",
      "nfmsg://friend/conv-1?m=1#frag",
      "nfmsg://friend/conv%ZZ?m=1",
      "nfmsg://friend/conv-1?m=1%2"
    )
    invalidUris.foreach { raw =>
      assert(SocialMessageLocator.parse(raw).isLeft, s"Expected Left for '$raw'")
    }

    assert(SocialMessageLocator.build("bot", "c1", "1").isLeft)
    assert(SocialMessageLocator.build("friend", "  ", "1").isLeft)
    assert(SocialMessageLocator.build("friend", "c1", " ").isLeft)

  test("fromReplyPair and toReplyPair superset conversion"):
    val locEither = SocialMessageLocator.fromReplyPair(
      kind = "friend",
      replyToConversationId = Some("conv-9"),
      replyToMessageId = Some(77L),
      displayName = Some("Bob")
    )
    assert(locEither.isRight)
    val loc = locEither.toOption.get
    assertEquals(loc.uri, "nfmsg://friend/conv-9?m=77")
    assertEquals(loc.toReplyPair, ("conv-9", Some(77L)))
    assertEquals(loc.messageIdLong, Some(77L))

    assert(SocialMessageLocator.fromReplyPair("friend", None, Some(1L)).isLeft)
    assert(SocialMessageLocator.fromReplyPair("friend", Some("c"), Some(0L)).isLeft)

  test("JSON encode and decode round-trip"):
    val loc = SocialMessageLocator
      .build("group", "grp-1", "55", Some(12345L), Some("u-1"), Some("Dev Team"))
      .toOption
      .get
    val jsonStr = loc.asJson.noSpaces
    val decoded = decode[SocialMessageLocator](jsonStr)
    assertEquals(decoded, Right(loc))
