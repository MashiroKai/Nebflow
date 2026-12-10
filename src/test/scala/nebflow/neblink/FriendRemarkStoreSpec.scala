package nebflow.neblink

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import nebflow.neblink.core.*
import nebflow.neblink.social.*
import nebflow.shared.PathUtil

import java.nio.file.Files

/**
 * 好友备注存储 + 写入语义单测（2026-09-12 好友消息改造批 ⑦；方案
 * `20260912_011320` §4.3(a)1/5）。
 *
 * 钉死四件：
 *  1. **`def path` 而非 `val`**（f1cd3709 规则）：路径必须随 `PathUtil.setDataRoot`
 *     重定向 —— `val` 会在 object-init 冻结路径，per-test data root 会写进真实
 *     `~/.nebflow`（本 spec 的隔离断言 + 「重定向后旧根文件不变」就是这条的机制反证）。
 *  2. `load` / `save` 往返（`Map[String,String]`，键 = friend `userId`）。
 *  3. `setRemark`：**trim**；**trim 后空串 = 清除（删键）**；未知 `userId` 也照存
 *     （备注是纯本地态，**零上游校验/零上游往返** ⇒ 无 502 面，也不因上游好友列表
 *     此刻读不到而丢用户输入）。
 *  4. 持久化落点 = `<dataRoot>/friend-remarks.json`，改 Ref 与落盘同步完成。
 *
 * 隔离：每个用例独占临时 dataRoot（复用 `FriendApiRoutesSpec` 的 before/after 形态），
 * 绝不碰真实 `~/.nebflow`。
 */
class FriendRemarkStoreSpec extends CatsEffectSuite:

  private var tmpDir: java.nio.file.Path = null
  private var savedRoot: os.Path = scala.compiletime.uninitialized

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    savedRoot = PathUtil.dataRoot
    tmpDir = Files.createTempDirectory("friend-remark-spec")
    PathUtil.setDataRoot(os.Path(tmpDir, os.pwd))

  override def afterEach(context: AfterEach): Unit =
    PathUtil.setDataRoot(savedRoot)
    os.remove.all(os.Path(tmpDir, os.pwd))
    super.afterEach(context)

  private def remarksFile: os.Path = PathUtil.dataRoot / "friend-remarks.json"

  /** 备注写入不需要 client（零上游）——故意用 `IO.pure(None)`（未登录）证明这点。 */
  private def service(initial: Map[String, String] = Map.empty): FriendService =
    new FriendService(
      IO.pure(None),
      AgentMessagingConfig(),
      remarkRef = Ref.unsafe[IO, Map[String, String]](initial)
    )

  test("load on a fresh home → empty map（文件缺席不抛错）") {
    assert(!os.exists(remarksFile))
    FriendRemarkStore.load.map(m => assertEquals(m, Map.empty[String, String]))
  }

  test("save → load 往返：形态 Map[userId → remark]，落盘在 <dataRoot>/friend-remarks.json") {
    val data = Map("u1" -> "老林", "u2" -> "王选(a.k.a. 学长)")
    for
      _ <- FriendRemarkStore.save(data)
      onDisk <- IO.blocking(os.read(remarksFile))
      back <- FriendRemarkStore.load
    yield
      assertEquals(back, data)
      // 落点形态 = JSON 对象（键 = userId），非数组/非包裹层
      assert(onDisk.contains("\"u1\""), s"file must be a userId-keyed JSON object, got: $onDisk")
      assert(os.exists(remarksFile), "path must be <dataRoot>/friend-remarks.json")
  }

  test("def path：dataRoot 重定向后新旧根各持己值（val 会冻结路径 ⇒ 本用例必红）") {
    val rootA = PathUtil.dataRoot
    for
      _ <- FriendRemarkStore.save(Map("u1" -> "A 根备注"))
      aHasIt <- IO.blocking(os.exists(rootA / "friend-remarks.json"))
      // 切到第二个隔离根
      rootB = os.Path(Files.createTempDirectory("friend-remark-spec-b"), os.pwd)
      _ <- IO.blocking(PathUtil.setDataRoot(rootB))
      emptyOnB <- FriendRemarkStore.load
      _ <- FriendRemarkStore.save(Map("u2" -> "B 根备注"))
      bFile <- IO.blocking(os.exists(rootB / "friend-remarks.json"))
      aStill <- IO.blocking(os.read(rootA / "friend-remarks.json"))
      backToA <- IO.blocking(PathUtil.setDataRoot(rootA))
      aReloaded <- FriendRemarkStore.load
      _ <- IO.blocking(os.remove.all(rootB)) // 自建第二隔离根，用完即清（不依赖进程退出）
    yield
      assert(aHasIt, "首次 save 必须落在 root A")
      assertEquals(emptyOnB, Map.empty[String, String], "换根后不得读到 A 根的备注（路径随 dataRoot 走）")
      assert(bFile, "第二次 save 必须落在 root B（若 path 是 val，会写回 A）")
      assert(aStill.contains("A 根备注") && !aStill.contains("B 根备注"), s"B 根写入不得污染 A 根文件，got: $aStill")
      assertEquals(aReloaded, Map("u1" -> "A 根备注"), "回到 A 根仍读到 A 根值")
    end for
  }

  test("setRemark：trim 后入库，并同步落盘（改 Ref 与 save 同一动作）") {
    val fs = service()
    for
      _ <- fs.setRemark("u1", "  老林  ")
      snap <- fs.remarks
      onDisk <- FriendRemarkStore.load
    yield
      assertEquals(snap, Map("u1" -> "老林"), "前后空白必须被 trim（前端显示与 L0 匹配键都按 trim 后值）")
      assertEquals(onDisk, Map("u1" -> "老林"), "Ref 与磁盘必须一致（重启后备注不丢）")
  }

  test("setRemark：trim 后空串 = 清除（删键，而非存空串）；未知 userId 照存不报错") {
    val fs = service(Map("u1" -> "老林"))
    for
      _ <- fs.setRemark("u1", "   ")
      afterClear <- fs.remarks
      diskAfterClear <- FriendRemarkStore.load
      _ <- fs.setRemark("u-not-in-roster", "陌生键")
      afterUnknown <- fs.remarks
      diskAfterUnknown <- FriendRemarkStore.load
    yield
      assertEquals(afterClear, Map.empty[String, String], "空串即清除：键必须消失（不留 \"\" 值）")
      assertEquals(diskAfterClear, Map.empty[String, String], "清除必须落盘（否则重启后备注复活）")
      assertEquals(afterUnknown, Map("u-not-in-roster" -> "陌生键"), "未知 userId 照存：备注写入零上游校验（不因好友列表读不到而丢用户输入）")
      assertEquals(diskAfterUnknown, afterUnknown)
  }

  test("两实例共享同一持久层：A 写 → B（新装配，同 dataRoot）加载即见") {
    val a = service()
    for
      _ <- a.setRemark("u1", "老林")
      b = service(FriendRemarkStore.load.unsafeRunSync()) // 启动装配形态（load → Ref）
      seenByB <- b.remarks
    yield assertEquals(seenByB, Map("u1" -> "老林"), "重启等价路径：启动期 load → Ref 后，备注（含 L0 匹配键）立刻可用")
  }

  test("searchSocialByScope：经 conversation -> friendUserId 映射查备注表并支持按备注名过滤") {
    val fs = service()
    val msg = MessageSummary(
      id = 101L,
      senderId = "u-alice",
      kind = "text",
      body = "明天下午两点开会",
      createdAt = 1700000000000L
    )
    for
      _ <- fs.historyStore.initOrRecover()
      _ <- fs.historyStore.upsertMessages(
        conversationId = "conv-u1-001",
        kind = "friend",
        peerId = "u-alice",
        title = "Alice",
        messages = List(msg)
      )
      _ <- fs.setRemark("u-alice", "老爱")
      byBody <- fs.searchSocialByScope(query = "开会", scope = "friend", targetId = None, targetName = None)
      byRemarkName <- fs.searchSocialByScope(query = "开会", scope = "friend", targetId = None, targetName = Some("老爱"))
      byOldName <- fs.searchSocialByScope(query = "开会", scope = "friend", targetId = None, targetName = Some("Alice"))
    yield
      val hits = byBody.getOrElse(fail(s"expected Right, got $byBody")).hits
      assertEquals(hits.size, 1)
      assertEquals(hits.head.conversationId, "conv-u1-001")
      assertEquals(hits.head.sourceName, "老爱", "必须经 convId -> friendUserId 命中备注表")
      val remarkHits = byRemarkName.getOrElse(fail(s"expected Right, got $byRemarkName")).hits
      assertEquals(remarkHits.size, 1, "按备注名 targetName 搜索必须命中")
      assertEquals(remarkHits.head.sourceName, "老爱")
      val oldHits = byOldName.getOrElse(fail(s"expected Right, got $byOldName")).hits
      assertEquals(oldHits.size, 0, "已有备注覆盖 sourceName 后，旧原名不再误命中 sourceName")
  }

  test("searchSocialByScope：群会话不误用 friend remarkRef，且清除备注后回落原名") {
    val fs = service()
    val friendMsg =
      MessageSummary(id = 201L, senderId = "u-bob", kind = "text", body = "项目进度", createdAt = 1700000001000L)
    val groupMsg =
      MessageSummary(id = 202L, senderId = "u-bob", kind = "text", body = "项目进度", createdAt = 1700000002000L)
    for
      _ <- fs.historyStore.initOrRecover()
      _ <- fs.historyStore.upsertMessages("conv-bob-001", "friend", "u-bob", "Bob", List(friendMsg))
      _ <- fs.historyStore.upsertMessages("grp-001", "group", "", "研发群", List(groupMsg))
      // 故意写入一个与 groupId 同名的 key 到 friend remarkRef，验证 group 不会误命中
      _ <- fs.setRemark("grp-001", "不应生效的群key")
      _ <- fs.setRemark("u-bob", "鲍勃备注")
      res1 <- fs.searchSocialByScope(query = "项目进度", scope = "all", targetId = None, targetName = None)
      _ <- fs.setRemark("u-bob", "")
      res2 <- fs.searchSocialByScope(query = "项目进度", scope = "friend", targetId = None, targetName = None)
    yield
      val hits1 = res1.getOrElse(fail(s"expected Right, got $res1")).hits
      val friendHit1 = hits1.find(_.conversationId == "conv-bob-001").getOrElse(fail("missing friend hit"))
      val groupHit1 = hits1.find(_.conversationId == "grp-001").getOrElse(fail("missing group hit"))
      assertEquals(friendHit1.sourceName, "鲍勃备注")
      assertEquals(groupHit1.sourceName, "研发群", "群会话不得误读 friend remarkRef")
      val hits2 = res2.getOrElse(fail(s"expected Right, got $res2")).hits
      assertEquals(hits2.head.sourceName, "Bob", "清除备注后回落原名")
  }

end FriendRemarkStoreSpec
