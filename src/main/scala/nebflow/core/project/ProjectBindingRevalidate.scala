package nebflow.core.project

import cats.effect.IO
import nebflow.shared.project.ProjectBinding

/**
 * 绑定再校验单源（#3491 M2：自 shared/project.ProjectBinding 拆回 core）——
 * revalidate 判据需 [[ProjectRuntimeRegistry]] 挂载运行时（内存态，core 承载），
 * shared 层不可引用 core ⇒ 本对象持判据，shared 保持纯值。agent/core 两侧调用方
 * 引用本对象（agent→core 向下合法）。判据逐字未变（仅换家）。
 */
object ProjectBindingRevalidate:

  def revalidate(binding: ProjectBinding): IO[Either[ProjectBinding.BindingError, Unit]] =
    ProjectRuntimeRegistry
      .get(binding.project)
      .map {
        case None =>
          Left(
            ProjectBinding.BindingError(
              ProjectBinding.ProjectNotMounted,
              s"项目 '${binding.project}' 已不在挂载表（未挂载/已卸载）——绑定失效，本会话不回退宿主"
            )
          )
        case Some(rt) =>
          val defn = rt.project
          val remoteOrigin = ProjectStore.deviceOrigin(defn)
          val originDevice = remoteOrigin.map(_.device).getOrElse(ProjectOrigin.Self)
          val isLocalOrigin = remoteOrigin.isEmpty
          val expectedRoot =
            remoteOrigin.map(_.path).getOrElse(defn.workspace)
          if isLocalOrigin != binding.isLocal then
            Left(
              ProjectBinding.BindingError(
                ProjectBinding.AuthorizationLost,
                s"项目 '${binding.project}' 的设备归属已变（身份证 origin=$originDevice，本会话绑定='${binding.deviceId}'）"
              )
            )
          else if !binding.isLocal && !originDevice.equalsIgnoreCase(binding.deviceId) then
            Left(
              ProjectBinding.BindingError(
                ProjectBinding.AuthorizationLost,
                s"项目 '${binding.project}' 的 origin 设备已变（现值 $originDevice，本会话绑定='${binding.deviceId}'）"
              )
            )
          else if expectedRoot.trim.nonEmpty && expectedRoot.trim != binding.projectRoot then
            Left(
              ProjectBinding.BindingError(
                ProjectBinding.AuthorizationLost,
                s"项目 '${binding.project}' 的项目根已变（现值 $expectedRoot，本会话绑定='${binding.projectRoot}'）"
              )
            )
          else Right(())
      }
      .handleErrorWith(e =>
        // 读面故障不得静默放行（那会把授权面变成「读不到就随便跑」）：如实失败。
        IO.pure(
          Left(
            ProjectBinding.BindingError(
              ProjectBinding.AuthorizationLost,
              s"项目 '${binding.project}' 绑定校验读取失败：${e.getMessage}"
            )
          )
        )
      )
end ProjectBindingRevalidate
