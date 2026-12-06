package nebflow.core.root

/**
 * 设备层台账的唯一口径（账号数据隔离批 P5，2026-12-06）。
 *
 * == 为什么这个口径住在 core/root，而不是 cli ==
 * 台账路径与读取是**数据面事实**（一个设备根一份 pid 台账），既被 cli（起停/探活/状态命令）
 * 使用，也被 core（`AccountStatus` 的只读自检）使用。住在 cli 会逼 core 反向依赖 cli
 * （2026-12-06 实测：`core/root/AccountStatus.scala -> cli` 是一条新增反向边，且造出 core→cli→core
 * 的环，scala-layers 闸红）。住在 core 后依赖方向单向：cli → core。
 *
 * == 语义（勿改回有效根）==
 * 落在有效根时，A/B 两账号各有各的 `.pid`，两个进程各写各的台账、互相看不见，单实例约束
 * 直接失效（这正是改前的形态）。落在设备根后：
 *  - 平铺档（今日生产）machineRoot == dataRoot ⇒ 磁盘路径逐字节不变；
 *  - 账号档 ⇒ 台账在设备层，切账号不丢、不双份，CLI 的探活口径与引擎的记账口径同源。
 */
object DeviceLedger:

  /** pid 台账（设备层）。 */
  def pidPath(machineRoot: os.Path): os.Path = machineRoot / ".pid"

  /** 归属元数据（与台账同根：分家会让「这 pid 是谁起的」与「这 pid 是谁」两处口径分叉）。 */
  def metaPath(machineRoot: os.Path): os.Path = machineRoot / ".pid.meta"

  /** 只读台账数字；缺件/坏件 ⇒ None（不抛）。 */
  def readPid(machineRoot: os.Path): Option[Long] =
    val p = pidPath(machineRoot)
    if os.exists(p) then
      try Some(os.read(p).trim.toLong)
      catch case _: Exception => None
    else None

end DeviceLedger
