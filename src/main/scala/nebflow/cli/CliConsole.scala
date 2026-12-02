package nebflow.cli

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * 统一 CLI 控制台输出出口：
 *   1. 若在 Windows 交互控制台下且当前 stdout 编码非 UTF-8（如直接运行 `java -jar` 而未经
 *      `stand.cmd` 注入 `-Dstdout.encoding=UTF-8`），尝试切控制台输出代码页至 65001 并重绑
 *      `System.out`/`System.err` 到 UTF-8。
 *   2. 若输出已重定向或宿主/代码页无法切 UTF-8，则通过 `safePrintStream` 统一对不可映射字符
 *      做确定性 ASCII 退化（`✓`→`+`、`✗`→`x`、方块半块符→`#`、`●`→`*`、`—`→`-` 等），
 *      杜绝 Java `PrintStream` 默认替换为 `?`（0x3f）或产生乱码。
 */
object CliConsole:

  @volatile private var initialized = false
  @volatile private var activeOutCharset: Charset = resolveCharset("stdout.encoding")

  private val UnmappableFallbacks: Map[Char, String] = Map(
    '\u2713' -> "+",   // ✓
    '\u2714' -> "+",   // ✔
    '\u2717' -> "x",   // ✗
    '\u2718' -> "x",   // ✘
    '\u2715' -> "x",   // ✕
    '\u2580' -> "#",   // upper half block (U+2580)
    '\u2584' -> "#",   // lower half block (U+2584)
    '\u2588' -> "#",   // full block (U+2588)
    '\u25cf' -> "*",   // ●
    '\u2022' -> "*",   // •
    '\u00b7' -> "-",   // ·
    '\u2014' -> "-",   // —
    '\u2013' -> "-",   // –
    '\u2026' -> "...", // …
    '\u2192' -> "->",  // →
    '\u2190' -> "<-"   // ←
  )

  private def resolveCharset(prop: String): Charset =
    val name = sys.props.get(prop).orElse(sys.props.get("native.encoding"))
    name
      .flatMap(n => scala.util.Try(Charset.forName(n)).toOption)
      .getOrElse(Charset.defaultCharset())

  def isUtf8Output: Boolean =
    activeOutCharset == StandardCharsets.UTF_8

  def init(): Unit =
    if !initialized then
      synchronized {
        if !initialized then
          initImpl()
          initialized = true
      }

  private def initImpl(): Unit =
    val outCs = resolveCharset("stdout.encoding")
    val errCs = resolveCharset("stderr.encoding")
    if outCs == StandardCharsets.UTF_8 then
      activeOutCharset = StandardCharsets.UTF_8
    else if isWindows && tryEnableWindowsUtf8Console() then
      val utf8Out = new PrintStream(System.out, true, StandardCharsets.UTF_8)
      val utf8Err = new PrintStream(System.err, true, StandardCharsets.UTF_8)
      System.setOut(utf8Out)
      System.setErr(utf8Err)
      activeOutCharset = StandardCharsets.UTF_8
    else
      activeOutCharset = outCs
      System.setOut(safePrintStream(System.out, outCs))
      System.setErr(safePrintStream(System.err, errCs))

  private def isWindows: Boolean =
    sys.props.getOrElse("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("windows")

  private def tryEnableWindowsUtf8Console(): Boolean =
    try
      val handle = org.jline.nativ.Kernel32.GetStdHandle(org.jline.nativ.Kernel32.STD_OUTPUT_HANDLE)
      val mode = new Array[Int](1)
      val isConsole = org.jline.nativ.Kernel32.GetConsoleMode(handle, mode) != 0
      if !isConsole then false
      else
        if org.jline.nativ.Kernel32.GetConsoleOutputCP() != 65001 then
          org.jline.nativ.Kernel32.SetConsoleOutputCP(65001)
        org.jline.nativ.Kernel32.GetConsoleOutputCP() == 65001
    catch case _: LinkageError | _: SecurityException => false

  /** 将 `charset` 无法编码的字符替换为确定性 ASCII，永不退化为 `?`。 */
  def sanitizeForCharset(text: String, charset: Charset): String =
    if charset == StandardCharsets.UTF_8 || text.isEmpty then text
    else
      val enc = charset.newEncoder()
      if enc.canEncode(text) then text
      else
        val sb = new StringBuilder(text.length)
        var i = 0
        while i < text.length do
          val ch = text.charAt(i)
          if Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text.charAt(i + 1)) then
            val pair = text.substring(i, i + 2)
            if enc.canEncode(pair) then sb.append(pair)
            else sb.append('*')
            i += 2
          else
            if enc.canEncode(ch) then sb.append(ch)
            else
              UnmappableFallbacks.get(ch) match
                case Some(rep) => sb.append(rep)
                case None      => sb.append('*')
            i += 1
        sb.toString

  def safePrintStream(target: PrintStream, charset: Charset): PrintStream =
    if charset == StandardCharsets.UTF_8 then target
    else
      val filteringOut = new OutputStream:
        private val buf = new ByteArrayOutputStream(256)

        override def write(b: Int): Unit = synchronized {
          if b == '\n' then flushBuffer()
          else buf.write(b)
        }

        override def write(b: Array[Byte], off: Int, len: Int): Unit = synchronized {
          var start = off
          val end = off + len
          var i = off
          while i < end do
            if b(i) == '\n' then
              if i > start then buf.write(b, start, i - start)
              flushBuffer()
              start = i + 1
            i += 1
          if start < end then buf.write(b, start, end - start)
        }

        override def flush(): Unit = synchronized {
          if buf.size() > 0 then
            val raw = new String(buf.toByteArray, StandardCharsets.UTF_8)
            buf.reset()
            val clean = sanitizeForCharset(raw, charset)
            target.write(clean.getBytes(charset))
          target.flush()
        }

        override def close(): Unit =
          flush()
          target.close()

        private def flushBuffer(): Unit =
          val raw = new String(buf.toByteArray, StandardCharsets.UTF_8)
          buf.reset()
          val clean = sanitizeForCharset(raw, charset)
          target.write(clean.getBytes(charset))
          target.write('\n')

      new PrintStream(filteringOut, true, StandardCharsets.UTF_8)
end CliConsole
