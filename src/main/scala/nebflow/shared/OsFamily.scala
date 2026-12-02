package nebflow.shared

/**
 * OS 家族谓词单源（static-layers-fix 批 2026-12-02）：`stand autostart audit`
 * 的 CLI 面此前经 `gateway.WindowsProcs.isWindows` 判平台，造成 cli→gateway
 * 反向边（scala-layers 闸红，宿主保护第一批带进）。「os.name 是否 Windows」
 * 是零依赖支撑谓词，落 shared 底层——cli/gateway/core 向下引用全部合法；
 * gateway 的 [[nebflow.gateway.WindowsProcs]] 委托此处，缓存语义逐字承接
 * （os.name 在 JVM 内不变，lazy 一次求值）。
 */
object OsFamily:

  /** Cached once — os.name never changes inside a JVM. */
  lazy val isWindows: Boolean =
    sys.props.getOrElse("os.name", "").toLowerCase.contains("win")

end OsFamily
