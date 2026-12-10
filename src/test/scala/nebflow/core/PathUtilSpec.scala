package nebflow.core

import io.circe.JsonObject
import io.circe.syntax.*
import munit.FunSuite
import nebflow.shared.PathUtil

class PathUtilSpec extends FunSuite:

  private val home = sys.props.getOrElse("user.home", "~")

  // 期望值派生单点：expandTilde/expandPathParams 的**合同**含按当前 OS 归一分隔符
  // （paths.scala normalizeSeparators 文档：Windows ⇒ 反斜杠，防 os-lib 混合分隔符拒析）。
  // 期望串统一过同一归一 ⇒ 断言仍是逐字相等（强度不变），POSIX 宿主逐字不变。
  private def norm(s: String): String = PathUtil.normalizeSeparators(s)

  // ===== expandTilde =====

  test("expandTilde: ~/x expands to home + /x") {
    assertEquals(PathUtil.expandTilde("~/Desktop/test.txt"), norm(s"$home/Desktop/test.txt"))
  }

  test("expandTilde: bare ~ expands to home") {
    assertEquals(PathUtil.expandTilde("~"), home)
  }

  test("expandTilde: absolute unix path unchanged") {
    // 非 ~ 入参不展开；分隔符按当前 OS 归一是路径合同的组成部分（Windows ⇒ `\usr\…`）。
    assertEquals(PathUtil.expandTilde("/usr/local/bin"), norm("/usr/local/bin"))
  }

  test("expandTilde: windows drive path unchanged") {
    assertEquals(PathUtil.expandTilde("C:\\Users\\kai\\Desktop"), "C:\\Users\\kai\\Desktop")
  }

  test("expandTilde: ~ inside path (not prefix) unchanged") {
    // only a leading ~ should expand（分隔符归一同上）
    assertEquals(PathUtil.expandTilde("/tmp/~backup"), norm("/tmp/~backup"))
  }

  // ===== expandPathParams =====

  test("expandPathParams: expands file_path with ~") {
    val params = JsonObject("file_path" -> "~/Desktop/test.txt".asJson, "content" -> "hello".asJson)
    val out = PathUtil.expandPathParams(params)
    assertEquals(out("file_path").flatMap(_.asString).getOrElse(""), norm(s"$home/Desktop/test.txt"))
    assertEquals(out("content").flatMap(_.asString).getOrElse(""), "hello") // untouched
  }

  test("expandPathParams: expands path key with ~") {
    val params = JsonObject("path" -> "~/projects".asJson, "pattern" -> "**/*.scala".asJson)
    val out = PathUtil.expandPathParams(params)
    assertEquals(out("path").flatMap(_.asString).getOrElse(""), norm(s"$home/projects"))
    assertEquals(out("pattern").flatMap(_.asString).getOrElse(""), "**/*.scala") // untouched
  }

  test("expandPathParams: absolute file_path unchanged") {
    val params = JsonObject("file_path" -> "/etc/hosts".asJson)
    val out = PathUtil.expandPathParams(params)
    assertEquals(out("file_path").flatMap(_.asString).getOrElse(""), norm("/etc/hosts"))
  }

  test("expandPathParams: windows path with ~ expands to local home") {
    // On a Windows receiver, user.home is C:\Users\...; the expansion uses the
    // receiving JVM's home regardless of the path style.
    val params = JsonObject("file_path" -> "~/Desktop/win.txt".asJson)
    val out = PathUtil.expandPathParams(params)
    assertEquals(out("file_path").flatMap(_.asString).getOrElse(""), norm(s"$home/Desktop/win.txt"))
  }

  test("expandPathParams: does not touch command (Bash owns ~ expansion)") {
    val params = JsonObject("command" -> "echo ~/foo".asJson)
    val out = PathUtil.expandPathParams(params)
    assertEquals(out("command").flatMap(_.asString).getOrElse(""), "echo ~/foo")
  }

  test("expandPathParams: empty params returns empty") {
    assertEquals(PathUtil.expandPathParams(JsonObject.empty), JsonObject.empty)
  }

  // ===== isAbsolute (regression: unchanged by this fix) =====

  test("isAbsolute still rejects ~ (receiver must expand first)") {
    assertEquals(PathUtil.isAbsolute("~/Desktop/x"), false)
    assertEquals(PathUtil.isAbsolute("/abs/path"), true)
    assertEquals(PathUtil.isAbsolute("C:\\Users\\x"), true)
  }

  // ===== isAbsolute: dual-platform semantics matrix =====
  // Regression gate for the file-browser Windows-path fix (diag-win-paths): pop.readFile
  // used naive `startsWith("/")`, rejecting every Windows path form. These are
  // pure string checks — identical results on any host OS.

  test("isAbsolute: POSIX absolute paths accepted") {
    assertEquals(PathUtil.isAbsolute("/Users/kai/file.txt"), true)
    assertEquals(PathUtil.isAbsolute("/tmp/output.svg"), true)
    assertEquals(PathUtil.isAbsolute("/"), true)
  }

  test("isAbsolute: Windows drive-letter paths accepted (both separators)") {
    assertEquals(PathUtil.isAbsolute("C:\\Users\\Kai\\doc.txt"), true)
    assertEquals(PathUtil.isAbsolute("C:/Users/Kai/doc.txt"), true)
    assertEquals(PathUtil.isAbsolute("D:\\data"), true)
    assertEquals(PathUtil.isAbsolute("Z:"), true) // bare drive root
  }

  test("isAbsolute: UNC paths accepted") {
    assertEquals(PathUtil.isAbsolute("\\\\server\\share\\file.txt"), true)
    assertEquals(PathUtil.isAbsolute("\\\\192.168.1.10\\public"), true)
  }

  test("isAbsolute: mixed-separator drive paths accepted") {
    assertEquals(PathUtil.isAbsolute("C:\\Users\\Kai/Desktop/x"), true)
  }

  test("isAbsolute: relative paths rejected") {
    assertEquals(PathUtil.isAbsolute("foo/bar.txt"), false)
    assertEquals(PathUtil.isAbsolute("./x"), false)
    assertEquals(PathUtil.isAbsolute("..\\x"), false)
    assertEquals(PathUtil.isAbsolute(""), false)
  }

  test("isAbsolute: drive-like edge cases") {
    assertEquals(PathUtil.isAbsolute("C"), false) // single char, no colon
    assertEquals(PathUtil.isAbsolute("CX"), false) // colon check is position 1 only
    assertEquals(PathUtil.isAbsolute(":C"), false)
  }

  test("isAbsolute: tilde forms are not absolute (must expand first)") {
    assertEquals(PathUtil.isAbsolute("~"), false)
    assertEquals(PathUtil.isAbsolute("~/x"), false)
    assertEquals(PathUtil.isAbsolute("~\\x"), false)
  }

  // ===== expandTilde: Windows backslash form (~\) =====

  test("expandTilde: ~\\x expands to home + suffix (kept verbatim)") {
    // On a Windows JVM home is C:\Users\name so this yields the native path;
    // on POSIX the backslash stays in the segment and the path simply won't
    // exist — same failure class as before, never a wrong-file read.
    assertEquals(PathUtil.expandTilde("~\\Desktop\\x.txt"), s"$home\\Desktop\\x.txt")
  }

  test("expandTilde: ~\\ not at position 0 unchanged") {
    assertEquals(PathUtil.expandTilde("C:\\Users\\~\\x"), "C:\\Users\\~\\x")
  }

  // ===== resolvePath: POSIX anchor (host-OS independent branch) =====

  test("resolvePath: POSIX absolute string resolves to itself, pwd-independent") {
    // Windows 上 `/tmp/x` 是当前盘符根相对形（Paths.get ⇒ `\tmp\x`），语义仍是
    // 「自解析、与 pwd 无关」——期望值按平台词表表达，断言强度不变。
    val expected = os.pwd.wrapped.getRoot.resolve("tmp/nebflow-pathtest-anchor").toString
    assertEquals(PathUtil.resolvePath("/tmp/nebflow-pathtest-anchor").toString, expected)
  }

  // ===== normalizeMsysDrivePath (#4020 Windows 路径写法防呆) =====

  test("normalizeMsysDrivePath: Windows 端盘符存在时将 /d/a/b 规范化为 D:\\a\\b") {
    val existsD: Char => Boolean = _ == 'D'
    assertEquals(PathUtil.normalizeMsysDrivePath("/d/a/b", isWindows = true, existsD), Right("D:\\a\\b"))
    assertEquals(PathUtil.normalizeMsysDrivePath("/D/a/b", isWindows = true, existsD), Right("D:\\a\\b"))
    assertEquals(PathUtil.normalizeMsysDrivePath("/d/", isWindows = true, existsD), Right("D:\\"))
    assertEquals(PathUtil.normalizeMsysDrivePath("/d", isWindows = true, existsD), Right("D:\\"))
    // 非单字母首段（如 /abs/x.txt）与原生 Windows 路径不受影响
    assertEquals(PathUtil.normalizeMsysDrivePath("/abs/x.txt", isWindows = true, existsD), Right("/abs/x.txt"))
    assertEquals(PathUtil.normalizeMsysDrivePath("D:\\a\\b", isWindows = true, existsD), Right("D:\\a\\b"))
    assertEquals(PathUtil.normalizeMsysDrivePath("D:/a/b", isWindows = true, existsD), Right("D:/a/b"))
  }

  test("normalizeMsysDrivePath: Windows 端盘符不存在时明确报错并给出正确写法示例") {
    val existsD: Char => Boolean = _ == 'D'
    val res = PathUtil.normalizeMsysDrivePath("/q/a", isWindows = true, existsD)
    assert(res.isLeft, s"expected Left for missing drive Q, got $res")
    val msg = res.swap.getOrElse("")
    assert(msg.contains("D:\\a\\b") && msg.contains("D:/a/b"), s"missing native examples in: $msg")
  }

  test("normalizeMsysDrivePath: POSIX 端对 /d/a/b 一律原样保留不转换") {
    assertEquals(PathUtil.normalizeMsysDrivePath("/d/a/b", isWindows = false, _ => true), Right("/d/a/b"))
    assertEquals(PathUtil.normalizeMsysDrivePath("/q/a", isWindows = false, _ => false), Right("/q/a"))
  }

end PathUtilSpec
