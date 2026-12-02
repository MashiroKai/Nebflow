package nebflow.core.browser

import munit.FunSuite

/**
 * BU 按需围观入口批 · 支1（2026-12-02）：[[BrowserTakeoverRegistry]] 的围观投影
 * 新面（`isOwned` / `sessionsOwnedBy`）——快照行 `browserWatch` 块与围观闸的登记
 * 位读数。钉住三条语义：
 *   ① isOwned 只读登记位、不读租约（围观不持租约、不挡动词——设计稿 §六/§九）；
 *   ② sessionsOwnedBy 反查只按 owner 归属过滤，租约状态不进结果集；
 *   ③ remove 后两读数同步归零（引擎重启/会话关闭窗口的「无登记」口径）。
 */
class BrowserTakeoverRegistryWatchSpec extends FunSuite:

  test("isOwned: 登记在场为真；只读登记位、不读接管租约") {
    val r = new BrowserTakeoverRegistry
    assertEquals(r.isOwned("s1"), false) // 无登记（state 惰性建也 = 无 owner）
    r.created("s1", "agent-a")
    assertEquals(r.isOwned("s1"), true)
    // 接管在场不动 isOwned；围观在册 ≠ 有租约。
    assertEquals(r.begin("s1", "agent-a", "req-1"), Right(()))
    assertEquals(r.isOwned("s1"), true)
    assertEquals(r.isTakingOver("s1"), true)
    // 归属只写首个（first-write-wins），isOwned 与 owner 读数一致。
    r.created("s1", "agent-b")
    assertEquals(r.isOwned("s1"), true)
    assertEquals(r.ownedBy("s1", "agent-a"), true)
    assertEquals(r.ownedBy("s1", "agent-b"), false)
  }

  test("sessionsOwnedBy: 反查只按归属过滤；remove 后同步归零") {
    val r = new BrowserTakeoverRegistry
    r.created("bu-1", "agent-a")
    r.created("bu-2", "agent-a")
    r.created("bu-3", "agent-b")
    assertEquals(r.sessionsOwnedBy("agent-a").sorted, List("bu-1", "bu-2"))
    assertEquals(r.sessionsOwnedBy("agent-b"), List("bu-3"))
    assertEquals(r.sessionsOwnedBy("agent-c"), Nil)
    // 租约不改变反查结果（投影「接管中」位由 isTakingOver 单独给）。
    assertEquals(r.begin("bu-1", "agent-a", "req-1"), Right(()))
    assertEquals(r.sessionsOwnedBy("agent-a").sorted, List("bu-1", "bu-2"))
    r.remove("bu-1")
    assertEquals(r.sessionsOwnedBy("agent-a"), List("bu-2"))
    assertEquals(r.isOwned("bu-1"), false)
  }

end BrowserTakeoverRegistryWatchSpec
