package nebflow.core.browser

import java.util.concurrent.ConcurrentHashMap

import scala.jdk.CollectionConverters.*

/** Process-local session ownership and leases. Lock order: journal, then one session. */
final class BrowserTakeoverRegistry:

  private final class State:
    var owner: Option[String] = None
    var lease: Option[String] = None
    var inputEnabled = false
  private val states = new ConcurrentHashMap[String, State]()
  private val directLeases = new ConcurrentHashMap[String, String]()
  private def state(session: String): State = states.computeIfAbsent(session, _ => new State)

  def withVerb[A](session: String)(body: => A): A =
    val s = state(session)
    s.synchronized {
      if s.lease.nonEmpty then throw new IllegalStateException("作者正在接管")
      body
    }

  def created(session: String, owner: String): Unit =
    val s = state(session)
    s.synchronized { if s.owner.isEmpty then s.owner = Some(owner) }

  def begin(session: String, owner: String, request: String): Either[String, Unit] =
    val s = state(session)
    s.synchronized {
      s.owner match
        case None => Left("该浏览器会话没有归属记录")
        case Some(existing) if existing != owner => Left("浏览器会话归属不匹配")
        case _ if s.lease.nonEmpty => Left("浏览器会话已有接管")
        case _ => s.lease = Some(request); s.inputEnabled = true; Right(())
    }

  /** Direct Canvas browser-stream lease: allows multiple concurrent tabs on the same session. */
  def beginDirect(session: String, owner: String, request: String): Either[String, Unit] =
    val s = state(session)
    s.synchronized {
      s.owner match
        case None => Left("该浏览器会话没有归属记录")
        case Some(existing) if existing != owner => Left("浏览器会话归属不匹配")
        case _ =>
          directLeases.put(request, session)
          Right(())
    }

  def withInput[A](session: String, request: String)(body: => A): Either[String, A] =
    if Option(directLeases.get(request)).contains(session) then Right(body)
    else
      val s = state(session)
      s.synchronized {
        if !s.lease.contains(request) || !s.inputEnabled then Left("接管输入未授权")
        else Right(body)
      }

  def holds(session: String, request: String): Boolean =
    if Option(directLeases.get(request)).contains(session) then true
    else
      val s = state(session)
      s.synchronized { s.lease.contains(request) }

  def ownedBy(session: String, owner: String): Boolean =
    val s = state(session)
    s.synchronized { s.owner.contains(owner) }

  def isTakingOver(session: String): Boolean =
    if directLeases.containsValue(session) then true
    else
      val s = state(session)
      s.synchronized { s.lease.nonEmpty }

  /**
   * BU 按需围观入口批 · 支1（2026-12-02）：该浏览器会话是否存在**可信归属登记**
   * （owner 非空）——围观闸与接管闸同源（设计稿 §六「无可信归属登记的会话不能围观，
   * 同『不能接管』口径，防止围观变成旁路」）。只读登记位，不读租约：围观不持租约、
   * 不挡动词（§九动词互斥口径不动）。
   */
  def isOwned(session: String): Boolean =
    val s = state(session)
    s.synchronized { s.owner.nonEmpty }

  /**
   * BU 按需围观入口批 · 支1（2026-12-02）：归属反查——某 agent 会话名下的浏览器
   * 会话名集（快照行 `browserWatch` 块「活跃会话/接管中」两态的枚举数据源；登记
   * 在 `ensure()` 开浏览器时写入、`close()` 时移除，故在册 ≈ 开着）。逐会话在
   * 各自锁内读，过程锁顺序不变（journal（无）→ 单会话）。
   */
  def sessionsOwnedBy(owner: String): List[String] =
    states.asScala.iterator
      .map { case (name, s) => s.synchronized { if s.owner.contains(owner) then Some(name) else None } }
      .flatten
      .toList

  def activeOwners(): List[String] =
    states
      .values()
      .asScala
      .iterator
      .flatMap(s => s.synchronized { s.owner })
      .toList
      .distinct

  def remove(session: String): Unit =
    directLeases.entrySet().removeIf(_.getValue == session)
    val s = state(session)
    s.synchronized { s.owner = None; s.lease = None }

  def disableInput(request: String): Unit =
    directLeases.remove(request)
    states.values().asScala.foreach { s =>
      s.synchronized { if s.lease.contains(request) then s.inputEnabled = false }
    }

  def finish(request: String): Unit =
    directLeases.remove(request)
    states.values().asScala.foreach { s =>
      s.synchronized {
        if s.lease.contains(request) then
          s.inputEnabled = false; s.lease = None
      }
    }
