package nebflow.cli

import cats.effect.unsafe.implicits.global
import munit.FunSuite

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Unit tests for globalized `stand <subcmd>` CLI routing and argument
 * forwarding (`terms`, `messages`, `plugins`, `profile`).
 */
class ToolForwarderSpec extends FunSuite:

  private def capture(f: => Unit): String =
    val buf = new ByteArrayOutputStream()
    val ps = new java.io.PrintStream(buf, true, "UTF-8")
    scala.Console.withOut(ps) {
      scala.Console.withErr(ps) {
        val (oldOut, oldErr) = (System.out, System.err)
        try
          System.setOut(ps)
          System.setErr(ps)
          f
        finally
          ps.flush()
          System.setOut(oldOut)
          System.setErr(oldErr)
      }
    }
    buf.toString("UTF-8")

  private def runCaptured(args: String*): (String, Int) =
    var code = 0
    val out = capture {
      code = CliRouter.run(args.toList).unsafeRunSync().code
    }
    (out, code)

  private def withSysProp[A](key: String, value: String)(f: => A): A =
    val prev = sys.props.get(key)
    sys.props(key) = value
    try f
    finally
      prev match
        case Some(v) => sys.props(key) = v
        case None => sys.props.remove(key)

  test(
    "CommandRegistry registers plugins as offline RawCliCommand and terms, messages, profile as offline native commands"
  ):
    for name <- List("plugins") do
      val cmdOpt = CommandRegistry.get(name)
      assert(cmdOpt.isDefined, s"$name should be registered in CommandRegistry")
      assert(cmdOpt.get.isInstanceOf[RawCliCommand], s"$name should be a RawCliCommand")
      assert(CliRouter.isOfflineCommand(name), s"$name should be offline")
      assert(CliRouter.isOfflineCmd(cmdOpt.get), s"$name should be offline in help grouping")
    for name <- List("terms", "messages", "profile") do
      val cmdOpt = CommandRegistry.get(name)
      assert(cmdOpt.isDefined, s"$name should be registered in CommandRegistry")
      assert(CliRouter.isOfflineCommand(name), s"$name should be offline")
      assert(CliRouter.isOfflineCmd(cmdOpt.get), s"$name should be offline in help grouping")

  test("stand --help lists terms, messages, plugins, profile under System commands (offline)"):
    val (out, code) = runCaptured("--help")
    assertEquals(code, 0)
    for name <- List("terms", "messages", "plugins", "profile") do
      assert(out.contains(name), s"--help output should list $name")

  test("stand help <cmd> renders command help for all four globalized commands"):
    for name <- List("terms", "messages", "plugins", "profile") do
      val (out, code) = runCaptured("help", name)
      assertEquals(code, 0, s"stand help $name failed: $out")
      assert(out.contains(name), s"help output should mention $name")

  test("CliRouter forwards all args verbatim (including --json, --quiet, --help) and preserves exit code"):
    val tmpDir = os.temp.dir(prefix = "stand-tool-forwarder-")
    try
      val pyScript = tmpDir / "echo_tool.py"
      os.write(
        pyScript,
        """import json, sys
          |if "--fail-code-7" in sys.argv:
          |    sys.stderr.write("err-line\n")
          |    sys.exit(7)
          |print(json.dumps({"argv": sys.argv[1:]}))
          |""".stripMargin
      )

      withSysProp("nebflow.cli.plugins.toolPath", pyScript.toString) {
        val (out1, code1) = runCaptured("plugins", "list", "--json", "--quiet", "--limit", "5")
        assertEquals(code1, 0, out1)
        assert(out1.contains("\"list\""), out1)
        assert(out1.contains("\"--json\""), out1)
        assert(out1.contains("\"--quiet\""), out1)
        assert(out1.contains("\"--limit\""), out1)
        assert(out1.contains("\"5\""), out1)

        val (out2, code2) = runCaptured("--json", "plugins", "search", "foo")
        assertEquals(code2, 0, out2)
        assert(out2.contains("\"--json\""), out2)
        assert(out2.contains("\"search\""), out2)

        val (out3, code3) = runCaptured("plugins", "--help")
        assertEquals(code3, 0, out3)
        assert(out3.contains("\"--help\""), out3)

        val (out4, code4) = runCaptured("plugins", "--fail-code-7")
        assertEquals(code4, 7, out4)
        assert(out4.contains("err-line"), out4)
      }
    finally os.remove.all(tmpDir)

  test("ToolForwarder forwards node script arguments and exit code"):
    val tmpDir = os.temp.dir(prefix = "stand-msg-forwarder-")
    try
      val jsScript = tmpDir / "echo_msg.js"
      os.write(
        jsScript,
        """console.log(JSON.stringify({ argv: process.argv.slice(2) }));
          |if (process.argv.includes('--bad')) process.exit(2);
          |""".stripMargin
      )

      withSysProp("nebflow.cli.messages.toolPath", jsScript.toString) {
        val out1 = capture {
          val ec1 = ToolForwarder
            .forward(
              "messages",
              "stand-messages",
              ToolRuntime.Node,
              List("--window", "Nebula", "--keyword", "planning", "--json")
            )
            .unsafeRunSync()
          assertEquals(ec1.code, 0)
        }
        assert(out1.contains("\"--window\""), out1)
        assert(out1.contains("\"Nebula\""), out1)
        assert(out1.contains("\"--json\""), out1)

        val code2 = ToolForwarder
          .forward("messages", "stand-messages", ToolRuntime.Node, List("--bad"))
          .unsafeRunSync()
          .code
        assertEquals(code2, 2)
      }
    finally os.remove.all(tmpDir)

  test("ToolForwarder resolves scripts independently of cwd"):
    val tmpDir = os.temp.dir(prefix = "stand-cwd-unrelated-")
    try
      val resolved = withSysProp("user.dir", tmpDir.toString) {
        List(
          ToolForwarder.resolveScript("terms", "stand-terms"),
          ToolForwarder.resolveScript("messages", "stand-messages"),
          ToolForwarder.resolveScript("plugins", "stand-plugins"),
          ToolForwarder.resolveScript("profile", "stand-profile")
        )
      }
      assert(resolved.forall(_.isDefined), s"All 4 scripts should resolve even from unrelated cwd: $resolved")
    finally os.remove.all(tmpDir)

  test("ToolForwarder returns Error when script cannot be found"):
    val missingPath = os.temp.dir(prefix = "stand-missing-")
    try
      val nonExistent = (missingPath / "no-such-script").toString
      withSysProp("nebflow.cli.profile.toolPath", nonExistent) {
        val output = capture {
          val ec = ToolForwarder
            .forward("profile", "nonexistent-stand-profile", ToolRuntime.Python3, List("list"))
            .unsafeRunSync()
          assertEquals(ec.code, 1)
        }
        assert(output.contains("not found"), output)
      }
    finally os.remove.all(missingPath)

  test("seed/prompt-prefix.md uses global stand <subcmd> instead of tools/stand-*"):
    val stream = getClass.getClassLoader.getResourceAsStream("seed/prompt-prefix.md")
    assert(stream != null, "seed/prompt-prefix.md resource should exist")
    val content = new String(stream.readAllBytes(), StandardCharsets.UTF_8)
    stream.close()
    assert(!content.contains("tools/stand-"), "prompt-prefix.md must not contain tools/stand-")
    for cmd <- List("stand messages", "stand plugin", "stand terms", "stand profile") do
      assert(content.contains(cmd), s"prompt-prefix.md should contain '$cmd'")

end ToolForwarderSpec
