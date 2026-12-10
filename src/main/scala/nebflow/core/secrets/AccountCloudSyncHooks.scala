package nebflow.core.secrets

import java.util.concurrent.atomic.AtomicReference

/**
 * 轻量变更通知钩子：让 `SecretsStore` / `ConfigCredentialStore` / `ConfigService`
 * 在本地写入/删除/改元数据后通知 `AccountCloudSyncService`（若已开启且已解锁）触发增量推送，
 * 避免 `core` / `service` 包反向依赖 `gateway` 包；同时通过线程本地抑制标记防止云端拉取落地时产生回声推送。
 */
object AccountCloudSyncHooks:

  private val onSecretChangeRef = new AtomicReference[(os.Path, String) => Unit]((_, _) => ())
  private val onConfigChangeRef = new AtomicReference[os.Path => Unit](_ => ())
  private val onSessionReadyRef = new AtomicReference[() => Unit](() => ())
  private val onSessionClearedRef = new AtomicReference[() => Unit](() => ())

  private val suppressTls = new ThreadLocal[java.lang.Boolean]:
    override def initialValue(): java.lang.Boolean = java.lang.Boolean.FALSE

  def register(onSecretChange: (os.Path, String) => Unit, onConfigChange: os.Path => Unit): Unit =
    onSecretChangeRef.set(onSecretChange)
    onConfigChangeRef.set(onConfigChange)

  def registerSessionCallbacks(onReady: () => Unit, onCleared: () => Unit): Unit =
    onSessionReadyRef.set(onReady)
    onSessionClearedRef.set(onCleared)

  def notifyAccountSessionReady(): Unit =
    try onSessionReadyRef.get()()
    catch case _: Throwable => ()

  def notifyAccountSessionCleared(): Unit =
    try onSessionClearedRef.get()()
    catch case _: Throwable => ()

  def withSuppressed[A](f: => A): A =
    val prev = suppressTls.get()
    suppressTls.set(java.lang.Boolean.TRUE)
    try f
    finally suppressTls.set(prev)

  def isSuppressed: Boolean = suppressTls.get().booleanValue()

  def notifySecretChanged(dataRoot: os.Path, name: String): Unit =
    if !isSuppressed then
      try onSecretChangeRef.get()(dataRoot, name)
      catch case _: Throwable => ()

  def notifyConfigChanged(dataRoot: os.Path): Unit =
    if !isSuppressed then
      try onConfigChangeRef.get()(dataRoot)
      catch case _: Throwable => ()

end AccountCloudSyncHooks
