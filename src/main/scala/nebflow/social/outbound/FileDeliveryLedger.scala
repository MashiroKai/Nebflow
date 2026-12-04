package nebflow.social.outbound

import cats.effect.IO

import java.nio.file.Files

/**
 * 文件原件出站成功后的进程内去重台账。
 * 键为绝对路径、文件大小与修改时间组成的指纹；发送成功后落账，同一文件重复
 * Pop 时抑制，文件重生成后继续投递。两渠道共用有界 LRU 台账。
 */
object FileDeliveryLedger:

  // ───────────────────────── 去重台账（防轰炸） ─────────────────────────

  /**
   * 进程级去重台账：键 = `绝对路径|size|mtime`。`seen` 纯读（是否已推过），
   * `record` 在**渠道发送成功后**落账——转换失败/发送失败不落账，下一次 Pop
   * 同一文件仍可重试（防轰炸不吞投递）。两渠道共用一个进程级台账，但跨渠道
   * 不互斥：同一文件在微信、飞书各推一次是正确形态（每渠道各有首推）。
   *
   * 线程模型：`synchronized` 的有界 LinkedHashMap（进程内共享小状态，条目
   * 上限 512 LRU 淘汰）；pacer 已把单渠道投递串行化，`seen`→`record` 的窗口
   * 内不存在同渠道并发项。
   */
  object Dedup:

    /** 台账容量上限（LRU）。512 个文件指纹，防轰炸语义下绰绰有余。 */
    val MaxEntries: Int = 512

    private var ledger: java.util.LinkedHashMap[String, java.lang.Long] =
      new java.util.LinkedHashMap[String, java.lang.Long]()

    /** 文件的去重指纹；读不到 size/mtime（文件消失）⇒ None（不可去重，照常投递）。 */
    def keyOf(p: os.Path): Option[String] =
      try
        val nio = p.toNIO
        val size = Files.size(nio)
        val mtime = Files.getLastModifiedTime(nio).toMillis
        Some(s"$p|$size|$mtime")
      catch case _: Throwable => None

    /** 是否已经推送过该指纹（纯读，不落账）。 */
    def seen(key: String): Boolean = synchronized(ledger.containsKey(key))

    /** 落账（发送成功后调用）；超限淘汰最旧条目。 */
    def record(key: String): Unit = synchronized {
      ledger.remove(key)
      ledger.put(key, java.lang.Long.valueOf(System.currentTimeMillis()))
      while ledger.size() > MaxEntries do
        val eldest = ledger.keySet().iterator().next()
        ledger.remove(eldest)
    }

    /** spec 面：清空台账（进程级状态在套件间必须可重置）。 */
    def reset(): Unit = synchronized(ledger.clear())

    /** spec/诊断面：当前条目数。 */
    def size: Int = synchronized(ledger.size())

  end Dedup

end FileDeliveryLedger
