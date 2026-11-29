package nebflow.llm.rules

class ModelRuleAcceptanceSpec extends munit.FunSuite:

  test("design examples parse to 32 nodes and 24 edges") {
    val source = scala.io.Source.fromFile("src/test/scala/nebflow/llm/rules/ModelRuleDslSpec.scala")
    val text =
      try source.mkString
      finally source.close()
    val pattern = "(?s)private val Ex[1-8] = \"\"\"(.*?)\"\"\"".r
    val examples = pattern.findAllMatchIn(text).map(_.group(1)).toList
    assertEquals(examples.size, 8)
    val script = ModelRuleDsl.parse(examples.mkString("\n")).fold(errors => fail(errors.toString), identity)
    val (nodes, edges) = ModelRuleDsl.graph(script)
    assertEquals(nodes.size, 32)
    assertEquals(edges.size, 24)
  }
