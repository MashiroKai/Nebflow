package nebflow.core.xfer

import io.circe.JsonObject

/**
 * xfer 传输契约核心侧单源（#3491 M2 层修复）。
 *
 * 原成员居于 `nebflow.neblink.misc.FileTransferAction`（经 export 别名保持）（neblink 层高于 core ⇒ core.tools
 * 反向引用违规）。本批把 core 侧实际使用的三个成员（ScopeXfer / xferPartName /
 * XferConflictPolicy）**逐字上提**至 core 单源；neblink 侧对象经 Scala 3 `export`
 * 保持 API 逐字节不变（neblink 内部与测试零涟漪）。分层判据：core→core ✓、
 * neblink→core 向下合法 ✓。零功能变更。
 */
object FileTransferAction:

  /** xfer 作用域键（scope=xfer 分支标识）。 */
  val ScopeXfer = "xfer"

  /**
   * xfer 作用域 put 的 temp part 命名（唯一算名点）：`<名>.__xfer-<tid8>.part`。
   * 名内嵌 transferId 前 8 位 = **归属自证**（`pathOwnedBy` 判据），接收端重启后
   * 仍可续传；末块整件摘要通过后 commit 到目标名（同目录 move）。
   */
  def xferPartName(fileName: String, transferId: String): String =
    val tid = Option(transferId).map(_.trim).filter(_.nonEmpty).map(_.take(8)).getOrElse("unknown")
    s"$fileName.__xfer-$tid.part"

  /** xfer 冲突三策略（工具/服务与接收端共用的解析单点；缺省 fail）。 */
  sealed trait XferConflictPolicy

  object XferConflictPolicy:
    case object Fail extends XferConflictPolicy
    case object Overwrite extends XferConflictPolicy
    case object AutoRename extends XferConflictPolicy

    /**
     * 解析（单点）：`onConflict` 键优先（fail / overwrite / autoRename，大小写不敏感）；
     * 键缺席时 `overwrite=true` 视为显式覆盖的简写（legacy 键兼容），否则缺省 Fail。
     * 非法值 ⇒ 结构化拒绝（禁静默改缺省）。
     */
    def parse(params: JsonObject, overwrite: Boolean): Either[String, XferConflictPolicy] =
      params("onConflict").flatMap(_.asString).map(_.trim.toLowerCase) match
        case Some("fail") => Right(Fail)
        case Some("overwrite") => Right(Overwrite)
        case Some("autorename") => Right(AutoRename)
        case Some(other) => Left(s"invalid onConflict '$other' (one of: fail, overwrite, autoRename)")
        case None => if overwrite then Right(Overwrite) else Right(Fail)
    end parse
  end XferConflictPolicy
end FileTransferAction
