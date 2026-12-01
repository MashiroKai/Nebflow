package nebflow.core.project

import cats.effect.IO
import nebflow.shared.PathUtil

import scala.util.Try

/**
 * FlowMapNodeProbe —— boot 期 node- 与 dispatcher- 前缀会话死活探针（fix3618）。
 *
 * WHY：pending-ask 启动对账要判「请求方会话已终态／查无此会话」，而 node 系会话的
 * 唯一持久台账是 flow-map 落盘文件族（SubAgentTaskStore 不记项目节点；ProjectStore/
 * FlowMapStore 实例在 boot 对账点尚未挂载——链序上 pendingAskBootSweep 先于
 * startupMount）。本对象**只读直读落盘事实**（BootWakeInventory.fromDisk「不经 store
 * 内存 Ref」同款纪律），不写任何文件、不挂载任何 store、无进程内状态 ⇒ boot 对账
 * 点安全。
 *
 * 盘布局（与 FlowMapStore.openAt 路径族逐一同源）：
 *   - per-project 根：`<ws>/.nebflow/` 下 flow-map.json（活动区）、flow-map-archive.json
 *     （存量单文件）、flow-map-archive/<batchId>.json（分批归档）；
 *   - 作用域族：`<ws>/.nebflow/flow-maps/<scope>/` 下同构三件（N1 刀1 作用域化）。
 *
 * 会话匹配判据 = `sessionRef` / `sessionRefVerify` 含该会话 id——与
 * `NodeEngineContract.findNodeForSession`（store 快照版）同键同义；节点终态判据 =
 * `NodeLifecycle.Terminal`（completed/failed/cancelled；interrupted = 非终态休眠，
 * 可被 crash-sweep 认领 ⇒ 保守判活）。查无 = 查遍候选根族仍无该会话 ⇒ 请求方会话
 * 查无此会话（fix3618 判死依据之一）。
 */
object FlowMapNodeProbe:

  /** 活动区落盘文件名（常量单点 = BootWakeInventory.FileName，读写方口径不漂移）。 */
  private val FileName = BootWakeInventory.FileName

  /** 归档分文件目录名（FlowMapStore.ArchiveDirName 同值单点）。 */
  private val ArchiveDir = FlowMapStore.ArchiveDirName

  /** 作用域目录族名（FlowMapStore.FlowMapsDirName 同值单点）。 */
  private val FlowMapsDir = FlowMapStore.FlowMapsDirName

  /**
   * 生产探针装配：候选根集一次盘读（boot 期项目清单不中途变化），返回逐 sid 查询
   * 函数。失败降级 = 仅 general 根（best-effort，绝不抛给 boot 链）。
   */
  def diskProbe(): IO[String => IO[Option[String]]] =
    candidateRoots().map(roots => (sid: String) => statusOfSession(sid, roots))

  /**
   * 候选 `.nebflow` 根集（只读枚举）：全部在册项目 workspace（**含归档**——
   * ProjectStore.listAll，归档项目盘面仍可作死活证据）+ 默认 general 目录
   * （DelegateFlowHosts.sweepRoots 的 general 腿同源）。
   */
  def candidateRoots(): IO[List[os.Path]] =
    val general = PathUtil.dataRoot / "general" / ".nebflow"
    ProjectStore
      .listAll()
      .map { pds =>
        (general :: pds.map(pd => os.Path(pd.workspace, PathUtil.dataRoot) / ".nebflow")).distinct
      }
      .handleErrorWith(_ => IO.pure(List(general)))

  /**
   * 只读盘扫：会话 id → 节点 status。None = 候选根族内查无此会话。单 sid 最多命中
   * 一处（NodeEngineContract「session id 在任一 store 内唯一」契约）；扫描序 = 活动
   * 区先于归档（同 id 双在时活动区优先，与 store 拉回对账同向）。
   */
  def statusOfSession(sessionId: String, roots: List[os.Path]): IO[Option[String]] =
    IO.blocking {
      val hits = roots.iterator.flatMap(scanRoot(_, sessionId))
      if hits.hasNext then Some(hits.next()) else None
    }

  /** 单根扫描：项目族三件 + 作用域族各三件，活动区先于归档。 */
  private def scanRoot(neb: os.Path, sessionId: String): Iterator[String] =
    val perRoot: Seq[os.Path] =
      Seq(neb / FileName, neb / "flow-map-archive.json") ++ listJson(neb / ArchiveDir)
    val scoped: Seq[os.Path] =
      listDirs(neb / FlowMapsDir).flatMap { sc =>
        Seq(sc / FileName, sc / "flow-map-archive.json") ++ listJson(sc / ArchiveDir)
      }
    (perRoot ++ scoped).iterator.flatMap(f => nodeStatusInFile(f, sessionId).iterator)

  /** 单节点匹配：sessionRef/sessionRefVerify 命中 ⇒ 该节点 status。 */
  private def nodeStatus(n: io.circe.Json, sessionId: String): Option[String] =
    val c = n.hcursor
    val ref = c.downField("sessionRef").as[String].toOption
    val verify = c.downField("sessionRefVerify").as[String].toOption
    if ref.contains(sessionId) || verify.contains(sessionId) then c.downField("status").as[String].toOption
    else None

  /** 单文件查找：nodes 表内 sessionRef/sessionRefVerify 命中 ⇒ 该节点 status。 */
  private def nodeStatusInFile(f: os.Path, sessionId: String): Option[String] =
    Try {
      io.circe.parser.parse(os.read(f)).toOption.flatMap { json =>
        json.hcursor.downField("nodes").focus.flatMap(_.asObject).flatMap { nodes =>
          nodes.values.view.map(nodeStatus(_, sessionId)).find(_.isDefined).flatten
        }
      }
    }.getOrElse(None)

  private def listJson(dir: os.Path): Seq[os.Path] =
    Try(if os.exists(dir) then os.list(dir).filter(_.last.endsWith(".json")).toSeq else Nil).getOrElse(Nil)

  private def listDirs(dir: os.Path): Seq[os.Path] =
    Try(if os.exists(dir) then os.list(dir).filter(os.isDir).toSeq else Nil).getOrElse(Nil)

end FlowMapNodeProbe
