package nebflow.core

import munit.FunSuite

import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document

/**
 * ③ 日志保留加长（neblink-client-tuning，2026-12-01）：主日志 FILE appender 的
 * 滚动参数钉。NebLink／链路日志（logger `nebflow.neblink.relay` / `nebflow.conn`）
 * 全部落进 stand.log 滚动族 —— 保留由**打包内资源默认** `src/main/resources/
 * logback.xml` 决定，不是数据根配置项。
 *
 * 修前现象（RCA §3）：maxHistory=7 但 totalSizeCap=200MB ≈ 一个风暴日的体量
 * （2026-12-01 实测 stand.*.log 全天 227MB）⇒ 时间维度的 7 天从未兑现，实际只留
 * ~1 天。修后：maxHistory=14（14 天）＋ totalSizeCap=2GB（磁盘上限显式，风暴日
 * ~230MB/天 ≈ 8 天、常态日 ~120MB/天 ≥ 14 天）。滚动机制与单文件粒度不动
 * （SizeAndTimeBasedRollingPolicy / 50MB / 文件名模式原样）。
 */
class LogbackRetentionSpec extends FunSuite:

  private def doc: Document =
    val stream = getClass.getResourceAsStream("/logback.xml")
    assert(stream != null, "src/main/resources/logback.xml 必须在测试 classpath 上（主资源直读，非 logback-test.xml）")
    try DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
    finally stream.close()

  private def textOf(tag: String): String =
    val nodes = doc.getElementsByTagName(tag)
    assert(nodes.getLength >= 1, s"logback.xml 缺 <$tag> 元素")
    nodes.item(0).getTextContent.trim

  test("主日志保留 14 天：maxHistory=14（修前 7；NebLink／链路日志随主日志滚动族）") {
    assertEquals(textOf("maxHistory"), "14", "maxHistory 必须=14（14 天）")
  }

  test("磁盘上限显式且兑现 14 天：totalSizeCap=2GB（修前 200MB ≈ 1 个风暴日即触顶——1 天现象的成因）") {
    assertEquals(textOf("totalSizeCap"), "2GB", "totalSizeCap 必须=2GB（实测风暴日 ~230MB/天，常态日 ~120MB/天）")
  }

  test("滚动机制与单文件粒度不变：SizeAndTimeBasedRollingPolicy / maxFileSize=50MB / 文件名模式原样") {
    val d = doc
    val policies = d.getElementsByTagName("rollingPolicy")
    assert(policies.getLength >= 1, "缺 rollingPolicy")
    val cls = policies.item(0).getAttributes.getNamedItem("class").getTextContent
    assertEquals(
      cls,
      "ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy",
      "滚动策略必须保持 SizeAndTimeBased（照现有机制，本批只动保留数值）"
    )
    assertEquals(textOf("maxFileSize"), "50MB", "单文件粒度不变")
    val patterns = d.getElementsByTagName("fileNamePattern")
    assert(patterns.getLength >= 1, "缺 fileNamePattern")
    val pat = patterns.item(0).getTextContent
    assert(
      pat.endsWith("stand.%d{yyyy-MM-dd}.%i.log"),
      s"滚动文件名模式必须原样（stand.<date>.<i>.log），实测 $pat"
    )
  }

end LogbackRetentionSpec
