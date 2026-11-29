package nebflow.shared.project

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder}

/**
 * **项目绑定（delegate 项目绑定 + S1 Shell cwd 批，2026-11-29）** —— 一个**可信、
 * 已校验**的「项目 × 设备 × 该设备上的项目根」三元组。
 *
 * 为什么需要它（调研稿 §四/§五）：`fleet.enforceExplicitDevice` 现在把「模型没写
 * `device`」与「没人授权过设备」混为一件事——设备项目的 delegate 少了参数就被整条
 * 拒掉，而它其实**已经被派发方显式绑定**到该项目的设备上了。本类型是那条绑定的
 * 权威载体：
 *
 *   - 生产面只在引擎侧构造（[[nebflow.core.tools.DelegateTool]] 的派发腿 /
 *     [[nebflow.core.delegate.DeviceDelegate]] 的设备侧腿），**绝不来自模型参数**；
 *   - 有了有效绑定，适用的文件/shell 工具**未显式带 `device`** 时按绑定设备路由
 *     （不放松全局 fleet 开关——开关对「无绑定」的会话行为逐字不变）；
 *   - 默认 cwd = 本绑定上的项目根（`projectRoot`）；
 *   - 子 Agent 的环境提示由 [[environment]] 的真实测量值渲染
 *     （[[renderEnvironmentLine]]），**不拿宿主 OS/shell 冒充目标设备**。
 *
 * 零回退纪律（调研稿 §五 + 本批判据）：项目不存在 / 设备不可达 / 路径不可用 /
 * 失去授权 —— 四条一律**显式失败**，绝不落回宿主执行，也不悄悄当成「未绑定」继续。
 * 绑定里**没有**任何密钥（密钥照旧按会话解析后注入进程环境，不经由目录或设备状态
 * 传递），因此绑定可安全落盘到 delegate 记录里供续聊/复活腿复原。
 */
final case class ProjectBinding(
  /** 已登记项目名（注册表里的 canonical 名）。 */
  project: String,
  /**
   * 设备身份**登记形态**：`self` 字面量 = 编排权威本机（[[ProjectOrigin.Self]]），
   * 其余 = 项目身份证上的对端 deviceId（与 `project.json` 的 `origin.device` 同形）。
   */
  deviceId: String,
  /** 路由用的设备名（名册现查；本机绑定 = 本机设备名）。 */
  deviceName: String,
  /**
   * **该设备盘上**的项目根绝对路径（绝不与宿主路径混用）。
   */
  projectRoot: String,
  /** 目标设备的真实环境事实（测量值；未知字段留空 = 诚实降级，不猜）。 */
  environment: TargetEnvironment = TargetEnvironment()
):

  def isLocal: Boolean = ProjectOrigin.isSelfLiteral(deviceId)

  /**
   * 「本次调用目标是不是本绑定设备」——单次 cwd 注入与「显式异设备不串」的判据。
   * 与 [[nebflow.core.tools.FleetRoster.isSelf]] 同款匹配面（名/全 id/id 前 8），
   * 但不依赖运行期名册：绑定里已有登记形态的 id 与展示名两份事实。
   */
  def matchesDevice(target: String): Boolean =
    val t = Option(target).map(_.trim).filter(_.nonEmpty).getOrElse("")
    def same(s: String): Boolean = s.trim.nonEmpty && t.equalsIgnoreCase(s.trim)
    t.nonEmpty && (same(deviceName) || same(deviceId) || (deviceId.trim.length >= 8 && same(deviceId.trim.take(8))))

end ProjectBinding

/** 目标设备的真实环境事实（**测量值/名册值，绝不取宿主 JVM 的**）。 */
final case class TargetEnvironment(
  deviceName: String = "",
  /** 名册 platform（windows / macos / linux …）。 */
  platform: String = "",
  /** 实测 kernel/os 串（画像 `kernel` 字段）。 */
  os: String = "",
  /** 实测 shell 串（画像 `bash` 字段，形如 `bash 5.2.37`）。 */
  shell: String = ""
)

object ProjectBinding:

  /**
   * 绑定失败的**结构化**分类（码 + 人话）。调用方必须把它渲染成显式失败，
   * **禁**折叠成「没有绑定」（那会把授权面偷偷放大成「随便跑」）。
   */
  final case class BindingError(code: String, message: String):
    def render: String = s"$message ($code)"

  /** 项目在注册表/挂载面都不存在。 */
  val ProjectNotFound: String = "PROJECT_BINDING_NOT_FOUND"

  /** 项目存在但未挂载（本机项目：挂载边界 = 授权面）。 */
  val ProjectNotMounted: String = "PROJECT_BINDING_NOT_MOUNTED"

  /** 绑定里的设备不在名册（离线 / 解绑 / 未配对）——不回退宿主。 */
  val DeviceUnreachable: String = "PROJECT_BINDING_DEVICE_UNREACHABLE"

  /** 项目根不可用（本机设备：不存在/非目录；设备盘侧由对端 shell 的 cwd 判定兜底）。 */
  val ProjectRootUnavailable: String = "PROJECT_BINDING_ROOT_UNAVAILABLE"

  /** 授权失去（项目已卸载 / origin 设备变了 / 项目根换了）——不回退，也不续跑。 */
  val AuthorizationLost: String = "PROJECT_BINDING_AUTHORIZATION_LOST"

  /** 构造期判据：项目根必须是**绝对**路径且非空（设备形态不 stat，跨设备 stat 无意义）。 */
  def pathProblem(projectRoot: String): Option[String] =
    val p = Option(projectRoot).map(_.trim).getOrElse("")
    if p.isEmpty then Some("项目根为空（empty project root）")
    else if !(new java.io.File(p).isAbsolute) then Some(s"项目根不是绝对路径（not absolute）: $p")
    else None

  /** 本机设备上的项目根判据：存在且是目录（设备盘路径不适用，见 [[pathProblem]]）。 */
  def localRootProblem(projectRoot: String): Option[String] =
    pathProblem(projectRoot).orElse {
      val f = new java.io.File(projectRoot.trim)
      if !f.exists() then Some(s"项目根不存在（does not exist）: ${projectRoot.trim}")
      else if !f.isDirectory then Some(s"项目根不是目录（not a directory）: ${projectRoot.trim}")
      else None
    }

  /**
   * 构造本机绑定（deviceId = `self`）。判据 = [[localRootProblem]]：不可用即显式失败，
   * 绝不「先跑起来再说」。
   */
  def local(
    project: String,
    deviceName: String,
    projectRoot: String,
    environment: TargetEnvironment = TargetEnvironment()
  ): Either[BindingError, ProjectBinding] =
    localRootProblem(projectRoot) match
      case Some(reason) =>
        Left(BindingError(ProjectRootUnavailable, s"项目 '$project' 的本机项目根不可用：$reason"))
      case None =>
        Right(
          ProjectBinding(
            project = project,
            deviceId = ProjectOrigin.Self,
            deviceName = Option(deviceName).map(_.trim).getOrElse(""),
            projectRoot = projectRoot.trim,
            environment = environment
          )
        )

  /**
   * 构造设备绑定（deviceId = 项目身份证上的 origin.device，deviceName = 名册解析后的
   * 展示名，projectRoot = 该设备盘上的 origin.path）。路径只做形态判据（绝对/非空）；
   * **不**在宿主 stat 设备盘路径——那正是「路径错觉」的来源，存在性由对端 shell 的
   * `resolveCwdOrFail` 在真正执行处判定（fail-closed）。
   */
  def forDevice(
    project: String,
    deviceId: String,
    deviceName: String,
    projectRoot: String,
    environment: TargetEnvironment = TargetEnvironment()
  ): Either[BindingError, ProjectBinding] =
    if ProjectOrigin.isSelfLiteral(deviceId) then local(project, deviceName, projectRoot, environment)
    else
      pathProblem(projectRoot) match
        case Some(reason) =>
          Left(BindingError(ProjectRootUnavailable, s"项目 '$project' 在设备上的项目根不可用：$reason"))
        case None =>
          Right(
            ProjectBinding(
              project = project,
              deviceId = deviceId.trim,
              deviceName = Option(deviceName).map(_.trim).getOrElse(""),
              projectRoot = projectRoot.trim,
              environment = environment
            )
          )

  /**
   * **每次调用前的再校验**（权限面，`executeToolInner` 消费）：绑定不是一次性许可——
   * 挂载被卸、origin 设备被改、项目根被改，都意味着**授权变了**，必须显式失败，
   * 既不落回宿主、也不当成「未绑定」继续跑。
   *
   * 判据源 = 挂载运行时（内存态，零磁盘 IO，可承受每次六件调用一次）：
   *   - 项目不在挂载表 ⇒ [[ProjectNotMounted]]（卸载即撤权）；
   *   - origin 设备与本绑定不一致 ⇒ [[AuthorizationLost]]（换设备 = 换了执行地）；
   *   - 项目根本绑定不一致（本机项比 workspace，设备项目比 origin.path）⇒
   *     [[AuthorizationLost]]。
   * 设备**在线性**不在这里判（那是路由面的即时事实，见 `executeToolInner`）。
   */
  def revalidate(binding: ProjectBinding): IO[Either[BindingError, Unit]] =
    ProjectRuntimeRegistry
      .get(binding.project)
      .map {
        case None =>
          Left(
            BindingError(
              ProjectNotMounted,
              s"项目 '${binding.project}' 已不在挂载表（未挂载/已卸载）——绑定失效，本会话不回退宿主"
            )
          )
        case Some(rt) =>
          val defn = rt.project
          val originDevice = defn.origin.map(_.device).getOrElse(ProjectOrigin.Self)
          val expectedRoot =
            if ProjectOrigin.isSelfLiteral(originDevice) then defn.workspace else defn.origin.map(_.path).getOrElse("")
          if ProjectOrigin.isSelfLiteral(originDevice) != binding.isLocal then
            Left(
              BindingError(
                AuthorizationLost,
                s"项目 '${binding.project}' 的设备归属已变（身份证 origin=$originDevice，本会话绑定='${binding.deviceId}'）"
              )
            )
          else if !binding.isLocal && !originDevice.equalsIgnoreCase(binding.deviceId) then
            Left(
              BindingError(
                AuthorizationLost,
                s"项目 '${binding.project}' 的 origin 设备已变（现值 $originDevice，本会话绑定='${binding.deviceId}'）"
              )
            )
          else if expectedRoot.trim.nonEmpty && expectedRoot.trim != binding.projectRoot then
            Left(
              BindingError(
                AuthorizationLost,
                s"项目 '${binding.project}' 的项目根已变（现值 $expectedRoot，本会话绑定='${binding.projectRoot}'）"
              )
            )
          else Right(())
      }
      .handleErrorWith(e =>
        // 读面故障不得静默放行（那会把授权面变成「读不到就随便跑」）：如实失败。
        IO.pure(Left(BindingError(AuthorizationLost, s"项目 '${binding.project}' 绑定校验读取失败：${e.getMessage}")))
      )

  /**
   * 子 Agent 的**目标环境提示**行（brief 面）：把「工具默认跑在哪台机器、那台机器
   * 真实的 OS/shell 是什么、路径是哪一侧的」写清楚，防止模型把宿主环境套到设备上。
   * 字段缺就省略（诚实降级 = 不装已知）。
   */
  def renderEnvironmentLine(binding: ProjectBinding): String =
    val env = binding.environment
    val name = Option(env.deviceName).map(_.trim).filter(_.nonEmpty).getOrElse(binding.deviceName)
    val facts = List(
      Option(env.platform).map(_.trim).filter(_.nonEmpty).map(p => s"platform=$p"),
      Option(env.os).map(_.trim).filter(_.nonEmpty).map(o => s"os=$o"),
      Option(env.shell).map(_.trim).filter(_.nonEmpty).map(s => s"shell=$s")
    ).flatten
    val factsPart = if facts.isEmpty then "OS/shell not measured yet" else facts.mkString(" ")
    val where =
      if binding.isLocal then
        s"runs ON THIS MACHINE ($name) at ${binding.projectRoot} — paths are this machine's absolute paths"
      else
        s"runs on device '$name' at ${binding.projectRoot} — paths are THAT device's absolute paths " +
          "(never this engine's); a command's output may use that device's own path style"
    s"[environment] project '${binding.project}': Bash/Read/Write/Edit/Glob/Grep default to it without an explicit " +
      s"device=$name. The target $where. Measured environment: $factsPart. OS/shell of this engine do NOT apply to those calls."

  // ── 落盘编解码（delegate 记录持久化：续聊/复活腿要复原同一绑定） ──────────

  given Encoder[TargetEnvironment] = io.circe.generic.semiauto.deriveEncoder
  given Decoder[TargetEnvironment] = io.circe.generic.semiauto.deriveDecoder

  given Encoder[ProjectBinding] = Encoder.instance { b =>
    io.circe.Json.obj(
      "project" -> b.project.asJson,
      "deviceId" -> b.deviceId.asJson,
      "deviceName" -> b.deviceName.asJson,
      "projectRoot" -> b.projectRoot.asJson,
      "environment" -> b.environment.asJson
    )
  }

  given Decoder[ProjectBinding] = Decoder.instance { c =>
    for
      project <- c.downField("project").as[String]
      deviceId <- c.downField("deviceId").as[Option[String]].map(_.getOrElse(ProjectOrigin.Self))
      deviceName <- c.downField("deviceName").as[Option[String]].map(_.getOrElse(""))
      projectRoot <- c.downField("projectRoot").as[String]
      environment <- c.downField("environment").as[Option[TargetEnvironment]].map(_.getOrElse(TargetEnvironment()))
    yield ProjectBinding(project, deviceId, deviceName, projectRoot, environment)
  }

end ProjectBinding
