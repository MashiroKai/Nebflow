package nebflow.core.browser

import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

/*
 * BU P1 · evidence 接线契约（权威依据：vault 审计文档主线二 P1「取证链：截图与下载产物
 * 统一写 stand-evidence 命名空间，manifest.json 由 scripts/check-evidence-manifests.mjs
 * 契约守卫对账（fail-closed 已实现）；浏览器任务零改造接入既有门禁」）。
 *
 * 钉死：
 *  1. 截图取证：evidencePng 落进 EvidenceTemp 命名空间（进程根/browser-use/screenshot-…/
 *     <日期>/<会话>-<时刻>.png），manifest.json 在、完成后无 .active（TTL 可清扫）、字节一致。
 *  2. 下载取证副本：evidenceCopy 副本字节一致＋manifest 在＋无 .active；源文件不动。
 *  3. 证据文件名清洗：非法字符→_、≤80、非字母数字首字符加 e_ 前缀（段白名单）。
 *  4. 批对账记录带 evidence 字段并随状态文件往返。
 *
 * 口径：不读 java.io.tmpdir（同 JVM 里别的套件会换置该属性，并行跑会竞态）——断言只看
 * 返回路径自身的段形状；清理按路径祖先回溯进程根。
 */
class BrowserEvidenceSpec extends FunSuite:

  private val produced = scala.collection.mutable.ListBuffer.empty[Path]

  private def removeTree(root: Path): Unit =
    if Files.exists(root) then
      Files.walk(root).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(Files.deleteIfExists(_))

  /** 进程根 = <root>/<project>/<batch>/<date>/<file> 的 file 上四级。 */
  private def processRootOf(p: Path): Path =
    p.getParent.getParent.getParent.getParent

  override def afterEach(context: AfterEach): Unit =
    produced.foreach(p => removeTree(processRootOf(p)))
    produced.clear()

  test("evidencePng：manifest.json 在、无 .active、字节一致、段形状 browser-use/screenshot-…/名带会话") {
    val p = BrowserEvidence.evidencePng("sep-1", Array[Byte](1, 2, 3, 4))
    produced += p
    assertEquals(p.getParent.getParent.getParent.getFileName.toString, "browser-use")
    assert(p.getParent.getParent.getFileName.toString.startsWith("screenshot-"), p.getParent.toString)
    assert(p.getFileName.toString.startsWith("sep-1-") && p.getFileName.toString.endsWith(".png"))
    assert(Files.isRegularFile(p.resolveSibling("manifest.json")), "manifest 契约：批次必须有 manifest.json")
    assert(!Files.exists(p.resolveSibling(".active")), "完成后不得留 .active（TTL 清扫前提）")
    assertEquals(Files.readAllBytes(p).toList, List[Byte](1, 2, 3, 4))
  }

  test("evidenceCopy：副本字节一致＋manifest 在＋无 .active；源文件原样") {
    val dir = Files.createTempDirectory("bu-ev-src")
    try
      val src = dir.resolve("paper final.pdf")
      Files.write(src, "PDFBYTES".getBytes(StandardCharsets.UTF_8))
      val dest = BrowserEvidence.evidenceCopy("download", src, "p1-paper.pdf").get
      produced += dest
      assertEquals(dest.getParent.getParent.getParent.getFileName.toString, "browser-use")
      assert(dest.getParent.getParent.getFileName.toString.startsWith("download-"), dest.getParent.toString)
      assertEquals(Files.readAllBytes(dest).toList, "PDFBYTES".getBytes(StandardCharsets.UTF_8).toList)
      assert(Files.isRegularFile(dest.resolveSibling("manifest.json")))
      assert(!Files.exists(dest.resolveSibling(".active")))
      assert(Files.isRegularFile(src), "取证副本不得移动源文件")
    finally removeTree(dir)
  }

  test("evidenceName：空格/波浪线→_，截断 ≤80，非字母数字首字符加 e_ 前缀，产物全过段白名单") {
    assertEquals(BrowserEvidence.evidenceName("paper final~draft.pdf"), "paper_final_draft.pdf")
    assert(BrowserEvidence.evidenceName("论文 标题.pdf").matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"))
    assert(BrowserEvidence.evidenceName("x" * 200).length <= 80)
    assertEquals(BrowserEvidence.evidenceName("ok.pdf"), "ok.pdf")
  }

  test("批对账记录 evidence 字段：toJson/decode 随状态文件往返") {
    val dir = Files.createTempDirectory("bu-ev-state")
    try
      val f = dir.resolve("batch-b.state.json")
      val recs = List(
        BrowserDownloadBatch.ItemRecord(0, "a", "-", "SUCCESS", "", Some("/f/a"), 8L, 1, Some("/ev/a"))
      )
      BrowserDownloadBatch.saveState(f, "b", "s", recs)
      assertEquals(BrowserDownloadBatch.loadState(f).get("a").flatMap(_.evidence), Some("/ev/a"))
    finally removeTree(dir)
  }

end BrowserEvidenceSpec
