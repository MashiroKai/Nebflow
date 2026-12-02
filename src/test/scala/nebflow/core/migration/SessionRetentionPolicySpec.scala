package nebflow.core.migration

import munit.FunSuite
import nebflow.core.migration.SessionRetentionPolicy.RetentionKind
import nebflow.shared.SessionMeta

class SessionRetentionPolicySpec extends FunSuite:

  private val nowMs = 1_788_000_000_000L
  private val sevenDaysMs = 7L * SessionRetentionPolicy.MillisPerDay

  private def mkMeta(id: String, updatedAt: Long, pinned: Option[Boolean] = None): SessionMeta =
    SessionMeta(
      id = id,
      name = id,
      createdAt = updatedAt,
      updatedAt = updatedAt,
      hasUnread = false,
      pinned = pinned
    )

  test("ask- sessions and _index.json main/bot sessions are always Resident"):
    val askDec = SessionRetentionPolicy.classifySessionRetention("ask-12ab34cd", None, inMainIndex = false, 0L, nowMs)
    assert(askDec.kind.isInstanceOf[RetentionKind.Resident])
    assert(askDec.shouldPackDefault)
    assert(!askDec.shouldAutoClean)

    val mainDec = SessionRetentionPolicy.classifySessionRetention(
      "main-session-1",
      Some(mkMeta("main-session-1", nowMs - 30L * SessionRetentionPolicy.MillisPerDay)),
      inMainIndex = true,
      0L,
      nowMs
    )
    assertEquals(mainDec.kind, RetentionKind.Resident("main-index"))
    assert(mainDec.shouldPackDefault)
    assert(!mainDec.shouldAutoClean)

  test("pinned=true protects ephemeral background session as Resident"):
    val dec = SessionRetentionPolicy.classifySessionRetention(
      "delegate-pinned-1",
      Some(mkMeta("delegate-pinned-1", nowMs - 20L * SessionRetentionPolicy.MillisPerDay, pinned = Some(true))),
      inMainIndex = false,
      0L,
      nowMs
    )
    assertEquals(dec.kind, RetentionKind.Resident("pinned"))
    assert(dec.shouldPackDefault)
    assert(!dec.shouldAutoClean)

  test("7-day retention boundary: exact 7d is within TTL, 7d+1ms is expired"):
    val exactBoundary = nowMs - sevenDaysMs
    val withinDec = SessionRetentionPolicy.classifySessionRetention(
      "node-exact-7d",
      None,
      inMainIndex = false,
      fileMtimeMs = exactBoundary,
      nowMs = nowMs
    )
    assert(withinDec.kind.isInstanceOf[RetentionKind.EphemeralWithinTtl])
    assert(withinDec.shouldPackDefault)
    assert(!withinDec.shouldAutoClean)

    val expiredDec = SessionRetentionPolicy.classifySessionRetention(
      "node-expired-7d",
      None,
      inMainIndex = false,
      fileMtimeMs = exactBoundary - 1L,
      nowMs = nowMs
    )
    assert(expiredDec.kind.isInstanceOf[RetentionKind.EphemeralExpired])
    assert(!expiredDec.shouldPackDefault)
    assert(expiredDec.shouldAutoClean)

  test("negative control: unindexed historical orphan UUID is never auto-cleaned"):
    val orphanDec = SessionRetentionPolicy.classifySessionRetention(
      "550e8400-e29b-41d4-a716-446655440000",
      None,
      inMainIndex = false,
      fileMtimeMs = nowMs - 90L * SessionRetentionPolicy.MillisPerDay,
      nowMs = nowMs
    )
    assertEquals(orphanDec.kind, RetentionKind.OrphanUnindexed)
    assert(!orphanDec.shouldAutoClean, "Orphan unindexed UUID must NOT be auto-cleaned per Ruling 2")
    assert(orphanDec.shouldPackDefault)

end SessionRetentionPolicySpec
