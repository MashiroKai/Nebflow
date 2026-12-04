package nebflow.core.tools

import munit.FunSuite
import nebflow.core.device.DeviceEntry
import nebflow.neblink.core.NeblinkService
import nebflow.shared.PeerInfo

/**
 * FleetRoster 单测（台账 #913 ①，2026-10-26）——`# Devices` 花名册渲染纯函数面：
 *   - 本机行：名称/id短码/platform/版本/能力面（键名级）+ 描述，且**与对端行同形态**
 *     （同一 `[online … · platform]` 语法，不带任何身份徽标——2026-11-02「local 展示面
 *     退场」批：本机事实由**行序**承载，本机行恒首位）；
 *   - 在线对端行：online 标 + 画像摘要（DeviceProfile 既有渲染面）+ caps 键名；
 *     rosterflag 批（2026-12-01 A1）改口径：在线 = UI badge 同源新鲜度谓词
 *     （[[NeblinkService.isPeerOnline]]），新鲜度在线但直连 WS 不在 ⇒ `[online · relay …]`，
 *     新鲜度窗外 ⇒ `[offline]`；
 *   - 离线已知行：登记表/画像在册但 presence 不在 ⇒ offline 标（诚实显示未知）；
 *   - 去重：presence 在场设备绝不重复出现在离线段；
 *   - 截断：行数超上限截断 + 权威面指针（上下文预算纪律）；
 *   - 提示行二态：enforce=false 既有文案逐字 / enforce=true 强制措辞。
 */
class FleetRosterSpec extends FunSuite:

  private val now = 1_700_000_000_000L

  private val local = FleetRoster.LocalDevice(
    deviceId = "40742cd4-851a-4ec4-a49d-6db2509bf03d",
    deviceName = "KAI",
    userDescription = "主力机",
    platform = "windows",
    capabilities = Map("node" -> "C:\\x\\node.exe", "git" -> "C:\\x\\git.exe"),
    version = "2026.10.26-beta.1"
  )

  private val mac = PeerInfo(
    deviceId = "dd8cfd22-c180-43a5-817c-a2ceae4da09f",
    deviceName = "Mac",
    platform = "macos",
    address = "http://127.0.0.1:7",
    capabilities = Map("java" -> "/usr/bin/java")
  )

  private def profileFor(id: String, cwd: String) = DeviceProfileEntry(
    deviceId = id,
    deviceName = "X",
    platform = "",
    addressKey = "",
    probedAt = now,
    probeVersion = DeviceProfile.SchemaVersion,
    available = true,
    fields = Map("cwd" -> ProfileField(cwd, now))
  )

  test("self identity matches roster name and full or displayed id, never unknown names"):
    val name = "Mashiros-MacBook-Pro-iso-a659864a"
    val id = "6a64d249-1111-2222-3333-444444444444"
    List(name, s"  ${name.toUpperCase}  ", id.toUpperCase, " 6A64D249 ").foreach { target =>
      assert(FleetRoster.isSelf(target, id, name), target)
    }
    List("", "Mashiros", "6a64", "no-such-device").foreach { target =>
      assert(!FleetRoster.isSelf(target, id, name), target)
    }

  test("render: local row carries name/id-short/platform/version/caps keys/description"):
    val out = FleetRoster.render(
      Some(local),
      Nil,
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(out.contains("KAI (40742cd4) [online · v2026.10.26-beta.1 · windows]"), out)
    assert(out.contains("- 主力机"), out)
    assert(out.contains("caps: git,node"), "caps listed as sorted KEYS (never values)")
    assert(
      !out.contains("node.exe") && !out.contains("git.exe"),
      "capability VALUES (absolute paths) must not leak into the roster"
    )

  // 意图变更（2026-11-02「local 展示面退场」批）：原意图 = 「本机行必须带 local 徽标」；
  // 新意图 = 「本机行与对端行同形态——同一 [状态 · …平台] 括号语法、无任何 local 字样，
  // 本机事实只由行序（恒首行）承载」。
  test("render: local row shares the peer-row shape — no local badge, identity carried by row order"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    val rows = out.linesIterator.toList
    val localLine = rows.head
    assert(
      localLine.startsWith("KAI (40742cd4) "),
      s"local row must be the FIRST row (order carries 'this machine'): $out"
    )
    assert(!localLine.contains("local"), s"local row must carry no 'local' wording: $localLine")
    assert(localLine.contains("[online · v2026.10.26-beta.1 · windows]"), localLine)
    // 同形态判据：两行的括号段都由「状态 · 平台」构成，只是本机多一段版本（对端 wire 不带版本）
    def bracket(line: String): String =
      val fromOpen = line.dropWhile(_ != '[')
      fromOpen.take(fromOpen.indexOf(']') + 1)
    assert(bracket(localLine).contains("online") && bracket(rows(1)).contains("online"), out)
    assert(bracket(rows(1)) == "[online · macos]", out)

  test("render: online peer row carries online tag, platform and caps keys"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(out.contains("Mac (dd8cfd22) [online · macos]"), out)
    assert(out.contains("caps: java"), out)

  // A1（2026-12-01 设备在线态口径批）：peerRow 改用与 UI badge 同一新鲜度谓词
  // （NeblinkService.isPeerOnline，NeblinkRoutes.scala:249 同源）。改前 = 在册即 [online]；
  // 改后 = lastSeen 在新鲜度窗（max(90s, 2×syncIntervalSec)）外 ⇒ [offline]。
  test("render: a peer past the online freshness window renders [offline] (same predicate as the UI badge)"):
    val stale = mac.copy(lastSeen = now - 10 * 60 * 1000L) // 窗外 10 分钟（server 报 offline / 心跳链路断形态）
    val out = FleetRoster.render(
      Some(local),
      List(stale),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(out.contains("Mac (dd8cfd22) [offline · macos]"), s"改前在册即 [online] ⇒ 红：$out")
    // 断言只圈对端行（本机行恒 [online] 是诚实取值，不在判据内）
    assert(!out.contains("Mac (dd8cfd22) [online"), s"freshness 窗外的 peer 不得渲染成 online：$out")

  // A1（2026-12-01 设备在线态口径批）：中继可达即在线——新鲜度在线（server 心跳活）但直连
  // presence WS 不在 ⇒ 行内 relay 标记（直连状态单独显示，不冒充直连也不谎报离线）。
  test("render: a fresh peer without a live direct WS carries the relay marker (servable via relay, direct down)"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => false
    )
    assert(out.contains("Mac (dd8cfd22) [online · relay · macos]"), s"新鲜度在线 + 直连不在 ⇒ relay 标记：$out")
    val directUp =
      FleetRoster.render(
        Some(local),
        List(mac),
        Nil,
        Map.empty,
        now,
        enforce = false,
        peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
        directConnected = _ => true
      )
    assert(directUp.contains("Mac (dd8cfd22) [online · macos]"), "直连在 ⇒ 形状与改前逐字一致（无 relay 标记）")
    val staleDirectUp = mac.copy(lastSeen = now - 10 * 60 * 1000L)
    val staleOut =
      FleetRoster.render(
        Some(local),
        List(staleDirectUp),
        Nil,
        Map.empty,
        now,
        enforce = false,
        peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
        directConnected = _ => false
      )
    assert(!staleOut.contains("relay"), "freshness 窗外 ⇒ [offline]，relay 标记只属于在线行")

  test("render: offline-known rows appear with offline tag; presence-present ids never duplicated"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      List(
        FleetRoster.KnownOffline("dd8cfd22-c180-43a5-817c-a2ceae4da09f", "Mac", "macos"), // 在线，须去重
        FleetRoster.KnownOffline("aaaabbbb-0000-0000-0000-000000000000", "OldBox", "linux")
      ),
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assertEquals(
      out.linesIterator.count(_.contains("Mac (")),
      1,
      "presence-present device must not repeat as offline row"
    )
    assert(out.contains("OldBox (aaaabbbb) [offline · linux]"), out)

  test("render: profile summary still rides the peer row (existing DeviceProfile face unchanged)"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map(mac.deviceId -> profileFor(mac.deviceId, "/Users/kaiyu/proj")),
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(out.contains("cwd=/Users/kaiyu/proj"), out)

  test("render: truncation caps rows and points at the authoritative full-roster face"):
    val peers = (1 to 30).map { n =>
      PeerInfo(deviceId = f"dev-$n%04d", deviceName = f"DEV$n%02d", platform = "linux", address = "x")
    }.toList
    val out = FleetRoster.render(
      Some(local),
      peers,
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    val deviceRows = out.linesIterator.count(l => l.contains(" [online · "))
    assert(deviceRows <= FleetRoster.MaxRows, s"rows capped at ${FleetRoster.MaxRows}, got $deviceRows")
    assert(out.contains("more device(s) not shown"), out)
    assert(out.contains("GET /api/neblink/status"), out)

  test("render: hint line OFF-state is the existing verbatim copy"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(
      out.contains(
        "\nRead/Write/Edit/Glob/Grep/Bash accept a `device` parameter to run on another machine; every other tool always runs locally."
      ),
      out
    )

  test("render: hint line ON-state carries the REQUIRED wording (engine-refusal same source)"):
    val out = FleetRoster.render(
      Some(local),
      List(mac),
      Nil,
      Map.empty,
      now,
      enforce = true,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    assert(out.contains("fleet.enforceExplicitDevice is ON"), out)
    assert(out.contains("REQUIRE an explicit `device` parameter"), out)
    assert(!out.contains("Defaults to local device if omitted"), "default-local wording must not survive enforcement")

  test("render: empty roster (no local, no peers, no known) renders empty — section not injected"):
    assertEquals(
      FleetRoster.render(
        None,
        Nil,
        Nil,
        Map.empty,
        now,
        enforce = false,
        peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
        directConnected = _ => true
      ),
      ""
    )

  test("knownOfflineFromRegistry: registry entries map to offline rows; empty name falls back to id"):
    val rows = FleetRoster.knownOfflineFromRegistry(
      List(DeviceEntry("id-1", "PairOne", "secret", createdAt = 1L), DeviceEntry("id-2", "", "secret", createdAt = 2L))
    )
    assertEquals(rows.map(_.deviceName), List("PairOne", "id-2"))

  // ── #4017 Slice 2 (4c)：未探测在线设备显式标 unprobed ──────────────

  test("render: unprobed online peer carries [profile: unprobed]; offline unprobed peer does not"):
    val offlineMac = mac.copy(
      deviceId = "dd8cfd22-0000-0000-0000-000000000099",
      deviceName = "OfflineMac",
      lastSeen = now - 10 * 60 * 1000L
    )
    val out = FleetRoster.render(
      Some(local),
      List(mac, offlineMac),
      Nil,
      Map.empty,
      now,
      enforce = false,
      peerFresh = (peer, ts) => NeblinkService.isPeerOnline(peer, ts, 45),
      directConnected = _ => true
    )
    val lines = out.linesIterator.toList
    val onlineRow = lines.find(_.contains("Mac (dd8cfd22)")).get
    val offlineRow = lines.find(_.contains("OfflineMac")).get
    assert(onlineRow.contains("[profile: unprobed]"), onlineRow)
    assert(!offlineRow.contains("unprobed"), offlineRow)

end FleetRosterSpec
