package nebflow.social.outbound

import munit.CatsEffectSuite

import java.nio.file.Files

/**
 * Offline spec for [[WebPageShot]] script discovery & root-boundary safety.
 *
 * No Node/Playwright process is started here; tests exercise pure filesystem
 * upward traversal including filesystem root and shallow directories.
 */
class WebPageShotSpec extends CatsEffectSuite:

  private def fsRoot: os.Path = os.Path(os.pwd.toNIO.getRoot)

  test("WS-1 findScriptUpward stops at filesystem root without throwing AbsolutePathOutsideRoot") {
    val root = fsRoot
    assertEquals(root.segmentCount, 0)
    val missingRel = os.rel / "scripts" / "nonexistent-root-escape-test.mjs"
    assertEquals(WebPageShot.NodePlaywright.findScriptUpward(root, missingRel), None)
  }

  test("WS-2 findScriptUpward handles shallow paths (< 6 segments from root) without escaping root") {
    val root = fsRoot
    val shallow1 = root / "nonexistent-shallow-1"
    val shallow4 = root / "Program Files" / "Eclipse Adoptium" / "jdk-21.0.13.10002-hotspot" / "bin"
    val missingRel = os.rel / "scripts" / "nonexistent-shallow-test.mjs"

    assertEquals(WebPageShot.NodePlaywright.findScriptUpward(shallow1, missingRel, maxLevels = 6), None)
    assertEquals(WebPageShot.NodePlaywright.findScriptUpward(shallow4, missingRel, maxLevels = 6), None)
  }

  test("WS-3 findScriptUpward finds script within maxLevels and respects maxLevels bound") {
    val base = os.temp.dir(prefix = "nb-webshot-")
    try
      val script = base / "scripts" / "social-html-shot.mjs"
      os.makeDir.all(script / os.up)
      Files.write(script.toNIO, "// test stub\n".getBytes("UTF-8"))

      val nested2 = base / "a" / "b"
      os.makeDir.all(nested2)
      val rel = os.rel / "scripts" / "social-html-shot.mjs"

      assertEquals(WebPageShot.NodePlaywright.findScriptUpward(nested2, rel, maxLevels = 6), Some(script))
      assertEquals(WebPageShot.NodePlaywright.findScriptUpward(nested2, rel, maxLevels = 2), None)
    finally os.remove.all(base)
  }

  test("WS-4 detectScriptNamed returns None gracefully for missing script") {
    assertEquals(WebPageShot.NodePlaywright.detectScriptNamed("nonexistent-webshot-guard.mjs"), None)
  }

  test("WS-5 Unavailable reports available=false and returns EngineUnavailable") {
    assertEquals(WebPageShot.Unavailable.available, false)
    WebPageShot.Unavailable
      .shot(os.pwd / "dummy.html", os.pwd / "dummy.png")
      .map(res => assertEquals(res, Left(RichDegrade.Reason.EngineUnavailable)))
  }

end WebPageShotSpec
