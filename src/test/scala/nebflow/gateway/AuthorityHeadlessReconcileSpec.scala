package nebflow.gateway

import munit.FunSuite

import scala.collection.mutable.ListBuffer

final class AuthorityHeadlessReconcileSpec extends FunSuite:

  test("refuses startup without signaling when same-home process listens on another port") {
    val destroyed = ListBuffer.empty[Long]
    val forced = ListBuffer.empty[Long]
    val errors = ListBuffer.empty[String]
    val ex = intercept[IllegalStateException] {
      GatewayMain.reconcileSameHomeHeadless(
        pids = List(1001L),
        dataRoot = "/Users/test/.stand",
        listeningPortsOf = _ => List(6139),
        isAlive = _ => true,
        destroy = pid => destroyed += pid,
        destroyForcibly = pid => forced += pid,
        graceMs = 50L,
        sleepMs = _ => (),
        onError = msg => errors += msg
      )
    }
    assert(ex.getMessage.contains("1001"))
    assert(ex.getMessage.contains("6139"))
    assert(ex.getMessage.contains("stand stop"))
    assertEquals(destroyed.toList, Nil)
    assertEquals(forced.toList, Nil)
    assertEquals(errors.size, 1)
  }

  test("waits out grace window without signaling when headless process exits on its own") {
    var checks = 0
    val destroyed = ListBuffer.empty[Long]
    val forced = ListBuffer.empty[Long]
    GatewayMain.reconcileSameHomeHeadless(
      pids = List(2002L),
      dataRoot = "/Users/test/.stand",
      listeningPortsOf = _ => Nil,
      isAlive = _ =>
        checks += 1
        checks < 3
      ,
      destroy = pid => destroyed += pid,
      destroyForcibly = pid => forced += pid,
      graceMs = 500L,
      pollMs = 1L,
      sleepMs = _ => ()
    )
    assertEquals(destroyed.toList, Nil)
    assertEquals(forced.toList, Nil)
  }

  test("terminates lingering headless process gracefully when it stays alive past grace window") {
    var alive = true
    val destroyed = ListBuffer.empty[Long]
    val forced = ListBuffer.empty[Long]
    val warns = ListBuffer.empty[String]
    GatewayMain.reconcileSameHomeHeadless(
      pids = List(3003L),
      dataRoot = "/Users/test/.stand",
      listeningPortsOf = _ => Nil,
      isAlive = _ => alive,
      destroy = pid =>
        destroyed += pid
        alive = false
      ,
      destroyForcibly = pid => forced += pid,
      graceMs = 0L,
      termWaitMs = 50L,
      pollMs = 1L,
      sleepMs = _ => (),
      onWarn = msg => warns += msg
    )
    assertEquals(destroyed.toList, List(3003L))
    assertEquals(forced.toList, Nil)
    assert(warns.exists(_.contains("3003")))
  }

  test("escalates to destroyForcibly when lingering headless process ignores destroy") {
    var alive = true
    val destroyed = ListBuffer.empty[Long]
    val forced = ListBuffer.empty[Long]
    GatewayMain.reconcileSameHomeHeadless(
      pids = List(4004L),
      dataRoot = "/Users/test/.stand",
      listeningPortsOf = _ => Nil,
      isAlive = _ => alive,
      destroy = pid => destroyed += pid,
      destroyForcibly = pid =>
        forced += pid
        alive = false
      ,
      graceMs = 0L,
      termWaitMs = 0L,
      pollMs = 1L,
      sleepMs = _ => ()
    )
    assertEquals(destroyed.toList, List(4004L))
    assertEquals(forced.toList, List(4004L))
  }

  test("refuses startup if headless process finishes binding a port during grace window") {
    var portChecks = 0
    val destroyed = ListBuffer.empty[Long]
    val forced = ListBuffer.empty[Long]
    val ex = intercept[IllegalStateException] {
      GatewayMain.reconcileSameHomeHeadless(
        pids = List(5005L),
        dataRoot = "/Users/test/.stand",
        listeningPortsOf = _ =>
          portChecks += 1
          if portChecks == 1 then Nil else List(6138)
        ,
        isAlive = _ => true,
        destroy = pid => destroyed += pid,
        destroyForcibly = pid => forced += pid,
        graceMs = 0L,
        sleepMs = _ => ()
      )
    }
    assert(ex.getMessage.contains("5005"))
    assert(ex.getMessage.contains("6138"))
    assertEquals(destroyed.toList, Nil)
    assertEquals(forced.toList, Nil)
  }

end AuthorityHeadlessReconcileSpec
