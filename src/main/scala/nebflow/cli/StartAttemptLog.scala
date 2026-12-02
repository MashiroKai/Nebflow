package nebflow.cli

/**
 * 启动腿尝试留痕（自启 rc=1 事故批 2026-12-02）。
 *
 * WHY：Task Scheduler / 桌面双击等无控制台宿主里，启动面的 stdout/stderr 全被
 * 丢弃。12-02 02:53 的自启 rc=1 只剩 LastTaskResult=1 一个数字，stand.log 与
 * daemon.out 双零（启动器在写日志之前就死了），盲查 4h20m。本面把启动臂的
 * 每个出口（就绪 / 子进程先死 / 就绪超时 / 端口裁决拒启）各写一行到
 * `<machineRoot>/logs/start-attempt.log` —— 机器层根：与 autostart.log 同款
 * 纪律（契约 §8.2/§9.1，账号根不可解析时也必须可写）；平铺档下 machineRoot
 * == dataRoot，字节不变。
 *
 * best-effort 铁律：留痕绝不拦启动主链 —— append 内部吞掉一切异常，永不抛出。
 */
object StartAttemptLog:

  /** spec 注入缝：毒路径直测 never-throw 契约；生产恒走机器层根。 */
  private[cli] var pathOverride: Option[os.Path] = None

  def path: os.Path =
    pathOverride.getOrElse(nebflow.shared.PathUtil.machineRoot / "logs" / "start-attempt.log")

  /** 永不抛出（spec 可断言：对不可写路径静默成功）。 */
  def append(line: String): Unit =
    try
      os.makeDir.all(path / os.up)
      os.write.append(path, s"${renderLine(ts(), line)}\n")
    catch case _: Throwable => () // best-effort 恒吞

  /** IO 装配腿（append 恒不抛，包 blocking 即可）。 */
  def io(line: String): cats.effect.IO[Unit] = cats.effect.IO.blocking(append(line))

  /** 纯渲染（spec 断言面）：一行 = 时间戳 + 消息；换行折空格防多行注入。 */
  def renderLine(tsStr: String, msg: String): String =
    s"$tsStr ${msg.replace("\r\n", " ").replace("\n", " ").replace("\r", " ")}"

  private def ts(): String =
    java.time.LocalDateTime
      .now()
      .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))

end StartAttemptLog
