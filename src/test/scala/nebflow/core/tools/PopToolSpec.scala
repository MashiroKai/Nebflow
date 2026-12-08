package nebflow.core.tools

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import munit.FunSuite

/**
 * PopTool — pop-upgrade batch (2026-10-03 作者令「去掉card工具,然后对Pop工具
 * 进行升级」+「Pop要支持一次工具调用多个Pop文件」).
 *
 * The tool's faces, pinned end-to-end through call():
 *  - **payload face**: files/media produce a `___POP_JSON___{…}` result (NO WS
 *    message, NO Canvas tab) whose items render in the chat (media stack /
 *    file cards); the model face ([[modelFacingResult]]) is a small projection.
 *  - **URL face**: a single HTTP/HTTPS `filePath` still opens a Canvas tab via
 *    the `popFile` WS message and returns plain text.
 *  - **batch face**: `filePath` accepts a string or an array (≤ MaxPopFiles).
 *  - **identity gate** (2026-09-10 作者裁定, unchanged): call 最前的两道同真判据
 *    ——① ctx.agentDef 名为 Nebula；② ctx.depth == 0。agentDef=None fail-closed。
 *    拒答含逐字作者文案 + POP_NEBULA_ONLY，先于任何副作用。
 *
 * The per-item probing/inlining/budget/decoding details are pinned in
 * `PopToolFileRefSpec` + `FileRefsInlineBudgetSpec` + `FileRefsServabilityScopeSpec`.
 */
class PopToolSpec extends FunSuite:

  // Phase 5 解耦接线:FileRefs 的端点判据窄端口(生产在 GatewayMain 装配;spec 自接线)。
  nebflow.core.FilePolicyPort.install(nebflow.gateway.NfFilePolicy)

  /** Nebula 本体根会话身份（正常放行面）。 */
  private val nebulaDef = nebflow.actor.AgentDef(name = "Nebula", description = "", tools = Nil)

  private def defNamed(name: String): nebflow.actor.AgentDef =
    nebflow.actor.AgentDef(name = name, description = "", tools = Nil)

  private def tempDir(name: String): os.Path =
    val d = os.pwd / "target" / s"test-pop-$name-${java.util.UUID.randomUUID().toString.take(6)}"
    os.makeDir.all(d)
    d

  /**
   * Capture wsSend messages into a buffer. 身份闸批：harness 显式传 Nebula 本体
   * ctx（agentDef=Some(Nebula)、depth=0）。
   */
  private def captureCtx(buf: scala.collection.mutable.ListBuffer[Json]): ToolContext =
    ctxWith(buf, agentDef = Some(nebulaDef), depth = 0)

  /** 身份参数化 harness——闸测试用（同一 wsSend 缓冲，身份/depth 可变）。 */
  private def ctxWith(
    buf: scala.collection.mutable.ListBuffer[Json],
    agentDef: Option[nebflow.actor.AgentDef],
    depth: Int
  ): ToolContext =
    ToolContext(
      sessionId = Some("pop-test"),
      sessionStore = None,
      agentDef = agentDef,
      agentLibrary = None,
      agentActorRef = None,
      actorSystem = None,
      sharedResources = None,
      depth = depth,
      messages = Nil,
      wsSend = Some((j: Json) => IO { buf += j }),
      projectRoot = ""
    )

  /** Run Pop and return (raw result, ws messages). */
  private def pop(input: JsonObject, buf: scala.collection.mutable.ListBuffer[Json]): Either[ToolError, String] =
    PopTool.call(input, captureCtx(buf)).unsafeRunSync()

  private def payloadOf(result: String): Json =
    assert(result.startsWith(PopTool.Sentinel), s"result must start with the sentinel: ${result.take(80)}")
    io.circe.parser.parse(result.substring(PopTool.Sentinel.length)) match
      case Right(json) => json
      case Left(err) => fail(s"everything after the sentinel must be pure JSON: $err")

  private def itemsOf(p: Json): List[Json] =
    p.hcursor.downField("items").as[List[Json]].toOption.getOrElse(Nil)

  private def kindsOf(p: Json): List[String] =
    itemsOf(p).flatMap(_.hcursor.get[String]("kind").toOption)

  private def warningsOf(p: Json): List[Json] =
    p.hcursor.downField("warnings").as[List[Json]].toOption.getOrElse(Nil)

  // ====================================================================
  // payload face：文件/媒体 → ___POP_JSON___ 载荷，零 WS 副作用
  // ====================================================================

  test("a single image rides inline as a data: URI (kind=image, src present), zero WS messages"):
    val dir = tempDir("img")
    os.write.over(dir / "shot.png", Array.fill(8)(0x42.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> (dir / "shot.png").toString.asJson), buf) match
      case Right(raw) =>
        assertEquals(buf.size, 0, "files open NO Canvas tab — the payload alone carries the artifact")
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("image"))
        val src = itemsOf(p).head.hcursor.get[String]("src").toOption.getOrElse(fail("src expected"))
        assert(src.startsWith("data:image/png;base64,"), src.take(40))
      case Left(err) => fail(s"Pop failed: ${err.message}")

  test("a batch of media + files produces ONE payload with ordered items (multi-file Pop, author addition)"):
    val dir = tempDir("batch")
    os.write.over(dir / "a.png", Array.fill(8)(0x41.toByte))
    os.write.over(dir / "b.mp4", Array.fill(8)(0x42.toByte))
    os.write.over(dir / "report.pdf", Array.fill(8)(0x43.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(
      JsonObject(
        "filePath" -> Json.arr(
          (dir / "a.png").toString.asJson,
          (dir / "b.mp4").toString.asJson,
          (dir / "report.pdf").toString.asJson
        )
      ),
      buf
    ) match
      case Right(raw) =>
        assertEquals(buf.size, 0, "a batch never opens Canvas tabs")
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("image", "video", "file"), "input order is the payload order")
        val video = itemsOf(p)(1)
        assertEquals(video.hcursor.get[String]("kind").toOption, Some("video"))
        assert(video.hcursor.get[String]("src").toOption.isEmpty, "a video is never inlined — ticket leg")
        assertEquals(video.hcursor.get[String]("path").toOption, Some((dir / "b.mp4").toString.replace('\\', '/')))
        val pdf = itemsOf(p)(2)
        assertEquals(pdf.hcursor.get[String]("itemType").toOption, Some("pdf"), "file cards carry the viewer itemType")
      case Left(err) => fail(s"Pop failed: ${err.message}")

    end match

  test("audio joins the media face beside image/video (canvas-media Wave2, OD-1 = (b))"):
    // One call: image + audio + document — the audio item is PAYLOAD media
    // (kind "audio", ticket leg), not a file card, and the input order is the
    // payload order like every batch.
    val dir = tempDir("audio-batch")
    os.write.over(dir / "a.png", Array.fill(8)(0x41.toByte))
    os.write.over(dir / "tone.mp3", Array.fill(8)(0x49.toByte))
    os.write.over(dir / "report.pdf", Array.fill(8)(0x43.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(
      JsonObject(
        "filePath" -> Json.arr(
          (dir / "a.png").toString.asJson,
          (dir / "tone.mp3").toString.asJson,
          (dir / "report.pdf").toString.asJson
        )
      ),
      buf
    ) match
      case Right(raw) =>
        assertEquals(buf.size, 0, "a batch never opens Canvas tabs")
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("image", "audio", "file"), "input order is the payload order")
        val audio = itemsOf(p)(1)
        assertEquals(audio.hcursor.get[String]("kind").toOption, Some("audio"))
        assert(audio.hcursor.get[String]("src").toOption.isEmpty, "an audio is never inlined — ticket leg")
        assertEquals(audio.hcursor.get[String]("path").toOption, Some((dir / "tone.mp3").toString.replace('\\', '/')))
        val fileRefs = p.hcursor.downField("fileRefs")
        assertEquals(fileRefs.get[Int]("referenced").toOption, Some(1), "the audio is referenced media")
        assertEquals(fileRefs.get[Int]("failed").toOption, Some(0))
      case Left(err) => fail(s"Pop failed: ${err.message}")

    end match

  test("modelFacingResult counts an audio item as media, not files (canvas-media Wave2)"):
    val dir = tempDir("modelface-audio")
    os.write.over(dir / "tone.wav", Array.fill(8)(0x57.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val raw =
      pop(JsonObject("filePath" -> (dir / "tone.wav").toString.asJson), buf).toOption.getOrElse(fail("expected Right"))
    val model = PopTool.modelFacingResult(raw)
    val p = io.circe.parser.parse(model).toOption.getOrElse(fail(s"model face must be JSON: $model"))
    assertEquals(p.hcursor.get[Int]("media").toOption, Some(1), "audio rides the media counter")
    assertEquals(p.hcursor.get[Int]("files").toOption, Some(0), "an audio item is not a file card")
    val summary = PopTool.summarizeResult(JsonObject.empty, raw)
    assert(summary.startsWith("Pop: 1 media + 0 file card(s)"), summary)

  test("a missing file is a payload WARNING (failed=1), not a tool error — the rest of the batch still shows"):
    val dir = tempDir("missing")
    os.write.over(dir / "here.png", Array.fill(8)(0x42.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(
      JsonObject("filePath" -> Json.arr((dir / "here.png").toString.asJson, (dir / "ghost.png").toString.asJson)),
      buf
    ) match
      case Right(raw) =>
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("image"), "the existing file still shows")
        val w = warningsOf(p).headOption.getOrElse(fail("warnings expected"))
        assertEquals(w.hcursor.get[String]("ref").toOption, Some((dir / "ghost.png").toString))
        assertEquals(w.hcursor.get[String]("reason").toOption, Some("not-found"))
        val fileRefs = p.hcursor.downField("fileRefs")
        assertEquals(fileRefs.get[Int]("failed").toOption, Some(1))
      case Left(err) => fail(s"Pop must not hard-fail on a missing batch member: ${err.message}")

  test("input-shape errors are ToolErrors: empty input, a URL inside an array, and over-the-cap batches"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject.empty, buf) match
      case Left(err) => assert(err.message.contains("filePath"), err.message)
      case Right(_) => fail("empty input must be refused")

    pop(JsonObject("filePath" -> Json.arr("https://example.com".asJson)), buf) match
      case Right(text) =>
        // A LONE URL in an array behaves like the string form (the Canvas leg) —
        // only a URL MIXED with file paths is refused (the batch leg's error below).
        assertEquals(text, "Opened example.com in Canvas.")
      case Left(err) => fail(s"a lone URL in an array is the URL leg: ${err.message}")

    pop(
      JsonObject("filePath" -> Json.arr("https://example.com".asJson, "/tmp/x.png".asJson)),
      buf
    ) match
      case Left(err) => assert(err.message.contains("cannot be batched"), err.message)
      case Right(_) => fail("a URL mixed with file paths must be refused")

    val many = Json.arr(List.fill(PopTool.MaxPopFiles + 1)("x.png").map(_.asJson)*)
    pop(JsonObject("filePath" -> many), buf) match
      case Left(err) => assert(err.message.contains("at most"), err.message)
      case Right(_) => fail("an over-cap batch must be refused")
    assertEquals(buf.size, 1, "only the lone-URL leg sent a popFile frame; the refusals sent none")

  // ====================================================================
  // zcode-484 · S1–S10 — filePath 接受域：双形态继续支持 + 形态错误可读
  // ====================================================================
  //
  // Root cause this section pins (PLAN §3.0): no code path in this repo ever
  // serialized a `filePath` ARRAY into a single string, so the reported
  // silent failure is undetermined tool-side. What IS tool-side and wrong is the
  // ACCEPTANCE WALK: `asArray.map(_.flatMap(_.asString))` silently dropped every
  // non-string element and then reported the generic "non-empty filePath" error.
  // S3/S4/S5/S8/S10 are the readable-error cases; S1/S2/S6/S7 pin that the
  // two supported forms (and the two existing refusal faces) are unchanged.
  // §16 (2026-10-06 放行令「已覆盖，照落」): S9 flipped — a quoted array string
  // now parses into the array it holds with an upfront notes disclosure (S9);
  // its own bad forms still refuse with the guard text verbatim (S9b).

  /**
   * The `filePath` acceptance must be no wider than the declared schema and no
   *  narrower: every shape the schema admits is walked, every shape it does not
   *  is refused by name.
   */
  test("S1: an array of mixed-type paths is accepted in order (the batch form, unchanged)"):
    val dir = tempDir("s1")
    os.write.over(dir / "a.png", Array.fill(8)(0x41.toByte))
    os.write.over(dir / "b.mp4", Array.fill(8)(0x42.toByte))
    os.write.over(dir / "c.pdf", Array.fill(8)(0x43.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(
      JsonObject(
        "filePath" -> Json.arr(
          (dir / "a.png").toString.asJson,
          (dir / "b.mp4").toString.asJson,
          (dir / "c.pdf").toString.asJson
        )
      ),
      buf
    ) match
      case Right(raw) => assertEquals(kindsOf(payloadOf(raw)), List("image", "video", "file"))
      case Left(err) => fail(s"S1 must stay accepted: ${err.message}")

  test("S2: a lone string path is accepted (the single-value form, unchanged)"):
    val dir = tempDir("s2")
    os.write.over(dir / "only.png", Array.fill(8)(0x42.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> (dir / "only.png").toString.asJson), buf) match
      case Right(raw) => assertEquals(kindsOf(payloadOf(raw)), List("image"))
      case Left(err) => fail(s"S2 must stay accepted: ${err.message}")

  test("S3: an empty array names the empty-batch shape (never the generic missing-filePath text)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.arr()), buf) match
      case Left(err) =>
        assert(err.message.contains("carried no usable path strings"), err.message)
        assert(!err.message.contains("requires a non-empty"), s"generic fallback is unreadable: ${err.message}")
      case Right(_) => fail("S3 must be refused")

  test("S4: a number is refused BY TYPE (the old walk fell through to the generic error)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> 123.asJson), buf) match
      case Left(err) =>
        assert(err.message.contains("got number"), err.message)
        assert(err.message.contains("array of path strings"), err.message)
      case Right(_) => fail("S4 must be refused")

  test("S5: an object is refused BY TYPE"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.obj("path" -> "a.png".asJson)), buf) match
      case Left(err) => assert(err.message.contains("got object"), err.message)
      case Right(_) => fail("S5 must be refused")

  test("S6: a URL mixed with file paths keeps its shipped refusal (message unchanged)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.arr("https://example.com".asJson, "/tmp/x.png".asJson)), buf) match
      case Left(err) => assert(err.message.contains("cannot be batched"), err.message)
      case Right(_) => fail("S6 must be refused")

  test("S7: an over-cap batch keeps its shipped refusal (message unchanged)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val many = Json.arr(List.fill(PopTool.MaxPopFiles + 1)("/tmp/x.png").map(_.asJson)*)
    pop(JsonObject("filePath" -> many), buf) match
      case Left(err) => assert(err.message.contains("at most"), err.message)
      case Right(_) => fail("S7 must be refused")

  test("S8: a non-string ARRAY ELEMENT is refused by index + type (was: silently dropped, Right)"):
    val dir = tempDir("s8")
    os.write.over(dir / "a.png", Array.fill(8)(0x41.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(
      JsonObject("filePath" -> Json.arr((dir / "a.png").toString.asJson, 7.asJson)),
      buf
    ) match
      case Left(err) =>
        assert(err.message.contains("filePath[1]"), err.message)
        assert(err.message.contains("got number"), err.message)
      case Right(ok) =>
        fail(s"S8 must be refused with a readable error, not silently degraded to a 1-item batch: ${ok.take(80)}")

  test("S9: a quoted array string is ACCEPTED as the array it holds, carrying the §16 upfront disclosure"):
    val dir = tempDir("s9")
    os.write.over(dir / "a.png", Array.fill(8)(0x41.toByte))
    os.write.over(dir / "b.pdf", Array.fill(8)(0x43.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    // §16 案一披露串（作者放行令逐字；${n} = 解析所得路径条数，此处 2）。
    // 路径进 JSON 字符串先转义反斜杠（Windows 原生形态裸插 = 非法转义 ⇒ 解析拒收）。
    val jsonEsc = (p: os.Path) => p.toString.replace("\\", "\\\\")
    val quoted = s"""["${jsonEsc(dir / "a.png")}","${jsonEsc(dir / "b.pdf")}"]"""
    pop(JsonObject("filePath" -> quoted.asJson), buf) match
      case Right(raw) =>
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("image", "file"), "the quoted array string parsed into 2 shown items")
        val notes = p.hcursor.downField("notes").as[List[String]].toOption.getOrElse(Nil)
        val disclosure =
          "Pop: `filePath` arrived as a quoted array string (a single string holding a JSON array literal) — " +
            "it was parsed into 2 path(s) and shown this time. " +
            "Next time pass a real JSON array, not a quoted array string."
        assert(notes.contains(disclosure), s"§16 upfront disclosure missing: $notes")
        val model = io.circe.parser
          .parse(PopTool.modelFacingResult(raw))
          .toOption
          .getOrElse(fail(s"model face must be JSON: ${PopTool.modelFacingResult(raw).take(80)}"))
        val modelNotes = model.hcursor.downField("notes").as[List[String]].toOption.getOrElse(Nil)
        assertEquals(modelNotes, notes, "the model-facing projection carries the same notes verbatim")
      case Left(err) => fail(s"S9 must be accepted with the disclosure note: ${err.message}")

    end match

  test("S9b: a quoted array string that is not valid JSON refuses with a reason naming the failure"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    // fix3617 B：非字符串元素不再走笼统 guard——它与真数组同一逐元素判据（见下一条
    // 引用对象翻转）。这里钉的是**非法 JSON** 本身：数组样字符串解析不出 JSON 数组时
    // 仍拒，但拒绝原因必须点名「解析失败」+ 解析器报错，可行动。
    pop(JsonObject("filePath" -> """["a",""".asJson), buf) match
      case Left(err) =>
        assert(err.message.contains("JSON array literal"), err.message)
        assert(err.message.contains("not valid JSON"), s"the refusal must name the parse failure: ${err.message}")
      case Right(ok) => fail(s"an unparseable quoted array must be refused: ${ok.take(80)}")
    // 一个元素解析失败也要点名元素下标与类型（与真数组 S8 同一可读面）。
    pop(JsonObject("filePath" -> """[7,"/tmp/a.png"]""".asJson), buf) match
      case Left(err) =>
        assert(err.message.contains("filePath[0]"), s"the offending element must be named by index: ${err.message}")
        assert(err.message.contains("got number"), s"the offending element must be named by type: ${err.message}")
      case Right(ok) => fail(s"a bad-element quoted array must be refused: ${ok.take(80)}")

  test("S10: unparseable arguments report the parse failure, never a missing filePath"):
    // Built through the REAL adapter-side marker producer, so the key cannot
    // drift from `ToolInputJson.RawArgsKey`.
    val marked = nebflow.llm.providers.ToolInputJson.malformedInput("""{"filePath": 1""")
    assert(
      marked.contains(nebflow.llm.providers.ToolInputJson.RawArgsKey),
      "the spec must exercise the real marker key"
    )
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(marked, buf) match
      case Left(err) =>
        assert(err.message.contains("could not be parsed"), err.message)
        assert(err.message.contains("""{"filePath": 1"""), "the raw arguments must ride the message")
        assert(
          !err.message.contains("requires a `filePath`"),
          s"the misleading 'missing filePath' text must not survive: ${err.message}"
        )
      case Right(_) => fail("S10 must be refused")

  test("schema ↔ behaviour: the declared filePath domain and the acceptance walk are isomorphic"):
    val fp = PopTool
      .inputSchema("properties")
      .flatMap(_.asObject)
      .flatMap(_("filePath"))
      .flatMap(_.asObject)
      .getOrElse(fail("filePath must be declared"))

    // (a) the DECLARATION carries the array bounds the walk enforces
    val declaredTypes = fp("type").flatMap(_.asArray).getOrElse(Nil).flatMap(_.asString)
    assertEquals(declaredTypes, List("string", "array"), "both supported forms are declared")
    // 跨机 Pop 批（2026-11-29）：array 元素声明 = oneOf(string, {device,path} 引用
    // 对象)——与行为同构（两形都收；其他形状仍拒）。
    val itemsOneOf = fp("items").flatMap(_.asObject).flatMap(_("oneOf")).flatMap(_.asArray).toList.flatten
    val itemKinds = itemsOneOf.flatMap(o => o.asObject.flatMap(_("type")).flatMap(_.asString))
    assertEquals(
      itemKinds,
      List("string", "object"),
      "array elements accept string paths and {device,path} reference objects"
    )
    val refObj = itemsOneOf
      .flatMap(_.asObject)
      .find(o => o("type").flatMap(_.asString).contains("object"))
      .getOrElse(fail("reference-object branch must be declared"))
    assertEquals(
      refObj("required").flatMap(_.asArray).getOrElse(Nil).flatMap(_.asString),
      List("device", "path"),
      "the reference object declares its two required keys"
    )
    assertEquals(fp("minItems").flatMap(_.asNumber).flatMap(_.toInt), Option(1))
    assertEquals(fp("maxItems").flatMap(_.asNumber).flatMap(_.toInt), Option(PopTool.MaxPopFiles))

    // (b) the walk is no NARROWER than the declaration: every all-string array
    //     inside the declared bounds is accepted.
    val dir = tempDir("iso")
    val ok = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.arr((dir / "ghost.png").toString.asJson)), ok) match
      case Right(raw) =>
        // A missing path is a payload WARNING (not a shape error) — the walk
        // admitted it, which is what this half asserts.
        assert(raw.startsWith(PopTool.Sentinel), raw.take(60))
      case Left(err) => fail(s"the declared domain must be walked: ${err.message}")

    // (c) and no WIDER: a shape the declaration excludes is refused by name.
    val bad = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.arr("a.png".asJson, Json.obj())), bad) match
      case Left(err) => assert(err.message.contains("filePath[1]"), err.message)
      case Right(_) => fail("the declared element type must be enforced")

  test("PopTool's raw-args marker key stays byte-identical to the adapter's"):
    // `nebflow.core` cannot import `nebflow.llm` (dependency direction), so the
    // key literal is duplicated in PopTool — this pins the two together.
    val marker = nebflow.llm.providers.ToolInputJson.malformedInput("nonsense")
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    PopTool.call(marker, ctxWith(buf, Some(nebulaDef), 0)).unsafeRunSync() match
      case Left(err) => assert(err.message.contains("could not be parsed"), err.message)
      case Right(ok) => fail(s"the duplicated key drifted from ToolInputJson.RawArgsKey: ${ok.take(80)}")

  // ====================================================================
  // URL face：单条 HTTP(S) 仍开 Canvas 标签（行为不变）
  // ====================================================================

  test("a single URL still opens the Canvas tab (popFile WS + plain-text result)") {
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> "https://example.com".asJson), buf) match
      case Right(text) =>
        assertEquals(text, "Opened example.com in Canvas.")
        assertEquals(buf.size, 1, "exactly one popFile message for the admitted caller")
        assertEquals(buf.head.hcursor.downField("type").as[String].toOption, Some("popFile"))
        assertEquals(buf.head.hcursor.downField("item").get[String]("itemType").toOption, Some("url"))
      case Left(err) => fail(s"URL Pop failed: ${err.message}")
  }

  test("modelFacingResult: the model face is the URL text for the URL leg, and a projection for the payload") {
    val urlResult = "Opened example.com in Canvas."
    assertEquals(PopTool.modelFacingResult(urlResult), urlResult, "URL leg: identity")

    val dir = tempDir("modelface")
    os.write.over(dir / "shot.png", Array.fill(8)(0x42.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val raw =
      pop(JsonObject("filePath" -> (dir / "shot.png").toString.asJson), buf).toOption.getOrElse(fail("expected Right"))
    val model = PopTool.modelFacingResult(raw)
    assert(!model.contains(PopTool.Sentinel), "the model face never carries the sentinel")
    assert(!model.contains("base64"), "the model face never carries data URIs")
    val p = io.circe.parser.parse(model).toOption.getOrElse(fail(s"model face must be JSON: $model"))
    assertEquals(p.hcursor.get[Int]("media").toOption, Some(1))
    assertEquals(p.hcursor.get[Int]("files").toOption, Some(0))
    assert(
      p.hcursor.get[String]("note").toOption.exists(_.contains("act on")),
      "the projection tells the model what to act on"
    )
  }

  test("summarize: one file names it, a batch names the first file +N"):
    assertEquals(
      PopTool.summarize(JsonObject("filePath" -> "/tmp/shot.png".asJson)),
      "Pop\n  (shot.png)"
    )
    assertEquals(
      PopTool.summarize(
        JsonObject("filePath" -> Json.arr("/tmp/a.png".asJson, "/tmp/b.png".asJson, "/tmp/c.mp4".asJson))
      ),
      "Pop\n  (a.png +2)"
    )

  // ====================================================================
  // Nebula 专属身份闸（2026-09-10 作者裁定，逐字不变）
  // ====================================================================

  /** 逐字作者文案（裁定原文，不得改述）。 */
  private val VerbatimDeny =
    "Pop 已收归 Nebula 专属；交付物请沿 out 边交给链末端 / Nebula，由 Nebula 决定是否展示"

  private val gateInput = JsonObject("filePath" -> "/nonexistent/pop-gate-probe.html".asJson)

  /**
   * 拒答断言：右值缺席 + 文案命中 + 零副作用。
   *
   * 零副作用两点证明：
   *  - wsSend 缓冲空；
   *  - filePath 指向不存在的路径却报闸文案而非 "not found" ⇒ 闸先于
   *    resolvePath / Files.exists / 文件读（副作用全部未发生）。
   */
  private def assertDenied(
    label: String,
    agentDef: Option[nebflow.actor.AgentDef],
    depth: Int
  ): Unit =
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    PopTool.call(gateInput, ctxWith(buf, agentDef, depth)).unsafeRunSync() match
      case Left(err) =>
        assert(err.message.contains(VerbatimDeny), s"$label: verbatim author text missing in: ${err.message}")
        assert(err.message.contains("POP_NEBULA_ONLY"), s"$label: error code missing in: ${err.message}")
        assert(
          !err.message.toLowerCase.contains("not found"),
          s"$label: gate must run BEFORE path resolution/file read, got: ${err.message}"
        )
        assertEquals(buf.size, 0, s"$label: zero WS side effects expected, got $buf")
      case Right(ok) => fail(s"$label: must be denied, got Right($ok)")

  end assertDenied

  test("identity gate: Nebula root session (depth 0) is admitted — feature intact"):
    val dir = tempDir("gate-allow")
    os.write.over(dir / "shot.png", Array.fill(8)(0x42.toByte))
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> (dir / "shot.png").toString.asJson), buf) match
      case Right(raw) => assert(raw.startsWith(PopTool.Sentinel), raw.take(60))
      case Left(err) => fail(s"Nebula root session must be admitted: ${err.message}")
    assertEquals(buf.size, 0, "the admitted file face sends no WS message")

  test("identity gate: temp session (depth 0) and trusted bot session (depth 0) are admitted"):
    val dir = tempDir("gate-temp-bot")
    val htmlFile = dir / "widget.html"
    os.write.over(htmlFile, "<div>ok</div>")
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val tempCtx = ctxWith(buf, Some(defNamed("temp")), 0)
    PopTool.call(JsonObject("filePath" -> htmlFile.toString.asJson), tempCtx).unsafeRunSync() match
      case Right(raw) => assert(raw.startsWith(PopTool.Sentinel), raw.take(60))
      case Left(err) => fail(s"temp session must be admitted: ${err.message}")
    val botCtx = ctxWith(buf, Some(defNamed("custom-bot")), 0).copy(
      executionIdentity = Some(ToolExecutionIdentity.issue("custom-bot", "bot"))
    )
    PopTool.call(JsonObject("filePath" -> htmlFile.toString.asJson), botCtx).unsafeRunSync() match
      case Right(raw) => assert(raw.startsWith(PopTool.Sentinel), raw.take(60))
      case Left(err) => fail(s"bot session must be admitted: ${err.message}")

  test("identity gate: non-Nebula agent identities are denied (general / project-dispatcher / dream)"):
    assertDenied("general", Some(defNamed("general")), 0)
    assertDenied("project-dispatcher", Some(defNamed("project-dispatcher")), 0)
    assertDenied("dream", Some(defNamed("dream")), 0)

  test("identity gate: Nebula-derived sessions are denied — node session (depth 1) never counts as Nebula itself"):
    // NodeDef.agent="Nebula" 的节点会话 = depth 1（SandboxPolicy.isSandboxRootSession
    // 同款判据）；SubTask worker / 子 agent 同理 —— 「Nebula 自己」只在 depth==0。
    assertDenied("Nebula node session (depth 1)", Some(nebulaDef), 1)
    assertDenied("Nebula sub-agent (depth 2)", Some(nebulaDef), 2)

  test("identity gate: agentDef=None (REST direct / spec harness) fails closed"):
    // 决策：fail-closed。实测无合法非 agent 调用面被误伤——Pop 不在
    // RemoteExecutor.remoteableTools，remote-exec 接收侧不传 agentDef 也不传 wsSend。
    assertDenied("agentDef=None", None, 0)

  test("identity gate: denial precedes even input validation (no filePath still POP_NEBULA_ONLY)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    PopTool.call(JsonObject.empty, ctxWith(buf, Some(defNamed("general")), 0)).unsafeRunSync() match
      case Left(err) =>
        assert(err.message.contains("POP_NEBULA_ONLY"), err.message)
        assertEquals(buf.size, 0)
      case Right(ok) => fail(s"must be denied before input validation, got Right($ok)")

  test("description states the Nebula-only contract, the node delivery protocol and the pop-upgrade faces"):
    val d = PopTool.description
    assert(d.contains("Nebula-exclusive"), "exclusivity must be stated")
    assert(d.contains("POP_NEBULA_ONLY"), "error code surfaced in the description")
    assert(d.contains("out edge"), "node delivery protocol (hand over along the out edge)")
    assert(
      !d.contains("never hand-draw"),
      "node-facing 'Pop right after generating' guidance must be gone"
    )
    // pop-upgrade 批的面契约
    assert(d.contains("FILE CARD"), "the file-card face must be documented")
    assert(d.contains("stacked card"), "the media stack face must be documented")
    assert(d.contains("AFTER your final text"), "the call-last placement rule must be documented")
    assert(d.contains("array"), "the multi-file batch face must be documented")
    // canvas-media Wave2 (2026-10-05 OD-1 = (b))：音频面的 description 契约
    assert(d.contains("Image / video / audio"), "the in-chat media face must name all three kinds")
    assert(d.contains("mp3 wav oga flac aac m4a"), "the audio extension family must be declared")
    assert(d.contains("every audio file"), "the ticket-leg paragraph must cover audio")
    // 文件直出批（2026-10-29 作者令「要求文件你直接pop给用户，而不是告诉用户
    // 在哪让用户自己找。直接pop」）：交付纪律句钉进 description
    assert(d.contains("Pop the file itself"), "the deliver-the-file-itself rule must be stated")
    assert(
      d.contains("a path alone is not delivery"),
      "path-only reporting must be named as NOT delivery"
    )
    assert(
      d.contains("never instead of it"),
      "a path may only accompany the Pop call, never replace it"
    )

  // ====================================================================
  // 跨机 Pop 批（2026-11-29）：{device, path} 引用对象
  // ====================================================================

  test(
    "reference objects parse: mixed local+remote batch keeps document order, remote failure is an explicit warning with the verbatim ref"
  ):
    val dir = tempDir("xdev-mixed")
    os.write.over(dir / "local.md", "# local")
    val ref = Json.obj("device" -> "peer-box".asJson, "path" -> "/tmp/peer/report.pdf".asJson)
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    // 无 NebLink（executor 未初始化）⇒ 远端腿显式报 remote-unavailable；本地腿照常。
    pop(JsonObject("filePath" -> Json.arr((dir / "local.md").toString.asJson, ref)), buf) match
      case Right(raw) =>
        val p = payloadOf(raw)
        assertEquals(kindsOf(p), List("file"), "only the LOCAL item becomes a payload item")
        val warnings = warningsOf(p)
        assertEquals(warnings.size, 1, "exactly one warning for the un-servable remote ref")
        val w = warnings.head
        // ref = 引用对象的逐字压缩 JSON（模型拿它对位）；resolvedPath = 远端路径。
        assertEquals(
          w.hcursor.get[String]("ref").toOption.map(_.replaceAll("\\s", "")),
          Some(ref.noSpaces),
          "the warning quotes the exact reference object"
        )
        assertEquals(w.hcursor.get[String]("resolvedPath").toOption, Some("/tmp/peer/report.pdf"))
        assertEquals(w.hcursor.get[String]("reason").toOption, Some("remote-unavailable"))
        assert(
          w.hcursor.get[String]("detail").toOption.exists(_.nonEmpty),
          "the detail carries the readable transport/executor reason"
        )
        // 🔴 绝不静默回落本机：引用点名了来源设备，本机路径不存在也不造假 item。
        assertEquals(
          p.hcursor.downField("fileRefs").get[Int]("failed").toOption,
          Some(1),
          "the failed counter names the dropped remote ref"
        )
      case Left(err) => fail(s"mixed batch must be ACCEPTED (local leg unaffected): ${err.message}")

  test(
    "reference objects: executor present + unresolvable device → warning with the peer-resolution reason (never a local read)"
  ):
    val dir = tempDir("xdev-unresolvable")
    os.write.over(dir / "ghost-target.md", "should never be read")
    withExecutor(FakeNeblink(peerList = Nil)):
      val ref = Json.obj("device" -> "no-such-device".asJson, "path" -> (dir / "ghost-target.md").toString.asJson)
      val buf = scala.collection.mutable.ListBuffer.empty[Json]
      // 声明域：引用对象只能作数组元素（顶层裸对象是 S5 明钉的形状拒绝），故包一层数组。
      pop(JsonObject("filePath" -> Json.arr(ref)), buf) match
        case Right(raw) =>
          val p = payloadOf(raw)
          assertEquals(itemsOf(p), Nil, "a remote ref that names no peer NEVER degrades into a local item")
          val w = warningsOf(p).headOption.getOrElse(fail("warning expected"))
          assertEquals(w.hcursor.get[String]("reason").toOption, Some("remote-unavailable"))
          assert(
            w.hcursor.get[String]("detail").toOption.exists(_.contains("no-such-device")),
            "the detail names the unresolvable device"
          )
        case Left(err) => fail(s"unresolvable device must be a warning, not a refusal: ${err.message}")

  test("reference objects: a ref naming THIS device reads locally and discloses it in notes"):
    val dir = tempDir("xdev-self")
    os.write.over(dir / "self.md", "# self-hosted")
    withExecutor(FakeNeblink(selfName = "self-box")):
      val ref = Json.obj("device" -> "self-box".asJson, "path" -> (dir / "self.md").toString.asJson)
      val buf = scala.collection.mutable.ListBuffer.empty[Json]
      // 声明域：同上——引用对象必须住在数组里。
      pop(JsonObject("filePath" -> Json.arr(ref)), buf) match
        case Right(raw) =>
          val p = payloadOf(raw)
          assertEquals(kindsOf(p), List("file"), "the self-named ref is read through the local leg")
          val item = itemsOf(p).head
          assertEquals(item.hcursor.get[String]("path").toOption, Some((dir / "self.md").toString.replace('\\', '/')))
          assert(
            item.hcursor.get[String]("device").toOption.isEmpty,
            "a locally-read self ref carries NO provenance keys (it is not a remote artifact)"
          )
          val notes = p.hcursor.downField("notes").as[List[String]].toOption.getOrElse(Nil)
          assert(
            notes.exists(_.contains("names THIS device")),
            "the self-interpretation is disclosed in notes"
          )
        case Left(err) => fail(s"self-named ref must be served locally: ${err.message}")

  test("malformed reference objects are readable shape errors (missing device / missing path / blanks)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val cases = List(
      (Json.obj("path" -> "/x".asJson), "missing `device`"),
      (Json.obj("device" -> "d".asJson), "missing `path`"),
      (Json.obj("device" -> "".asJson, "path" -> "/x".asJson), "missing `device`"),
      (Json.obj("device" -> "d".asJson, "path" -> "  ".asJson), "missing `path`"),
      (Json.obj(), "non-empty `device` and `path`")
    )
    cases.foreach { case (obj, expect) =>
      pop(JsonObject("filePath" -> Json.arr(obj)), buf) match
        case Left(err) =>
          assert(err.message.contains("filePath[0]"), s"${err.message}")
          assert(err.message.contains(expect), s"expected '$expect' in: ${err.message}")
        case Right(_) => fail(s"malformed ref must be refused: $obj")
    }

  test("a non-string non-object array element is refused by name (number)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> Json.arr("a.png".asJson, 7.asJson)), buf) match
      case Left(err) =>
        assert(err.message.contains("filePath[1]"), err.message)
        assert(err.message.contains("reference object"), err.message)
        assert(err.message.contains("got number"), err.message)
      case Right(_) => fail("a number element must be refused")

  test("a URL batched with a reference object is refused (URL rule unchanged)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val ref = Json.obj("device" -> "peer".asJson, "path" -> "/x".asJson)
    pop(JsonObject("filePath" -> Json.arr("https://example.com".asJson, ref)), buf) match
      case Left(err) => assert(err.message.contains("URL cannot be batched"), err.message)
      case Right(_) => fail("URL + reference must be refused")

  // fix3617 B（2026-12-01 翻转）：引用对象在「引号数组字符串」里与真数组同一判据。
  // 现场（派发席 2026-12-01 04:55）：`Pop(filePath="[{"device":…,"path":…}]")` 到达
  // 为「装着 JSON 数组的字符串」时，对象元素被 §16 guard 整体拒——而同会的纯字符串
  // 数组却被宽容解析。修复 = 字符串形态的数组也走逐元素解析：对象 → 引用腿，其余
  // 仍拒（可读原因）。真数组行为逐字节不变。
  test(
    "a quoted array string carrying OBJECT elements parses like a real array — self-named device reads locally (fix3617 B)"
  ):
    val dir = tempDir("s17-quoted-ref")
    os.write.over(dir / "q.md", "# quoted ref")
    withExecutor(FakeNeblink(selfName = "self-box")):
      val buf = scala.collection.mutable.ListBuffer.empty[Json]
      val quoted = """[{"device":"self-box","path":"""" + (dir / "q.md").toString.replace("\\", "\\\\") + """"}]"""
      pop(JsonObject("filePath" -> quoted.asJson), buf) match
        case Right(raw) =>
          val p = payloadOf(raw)
          assertEquals(
            kindsOf(p),
            List("file"),
            "the quoted object element rode the REMOTE-REF leg (self-named → local read), not a string path"
          )
          val notes = p.hcursor.downField("notes").as[List[String]].toOption.getOrElse(Nil)
          assert(notes.exists(_.contains("names THIS device")), s"self-ref disclosure expected: $notes")
          assert(
            notes.exists(_.contains("quoted array string")),
            s"the §16 quoted-array disclosure must stay: $notes"
          )
        case Left(err) => fail(s"a quoted array with object elements must parse like a real array: ${err.message}")

  test("a quoted array string with MIXED string+object elements parses in order (fix3617 B)"):
    val dir = tempDir("s17-mixed")
    os.write.over(dir / "m.png", Array.fill(8)(0x41.toByte))
    os.write.over(dir / "n.md", "# second")
    withExecutor(FakeNeblink(selfName = "self-box")):
      val buf = scala.collection.mutable.ListBuffer.empty[Json]
      val local = (dir / "m.png").toString.replace("\\", "\\\\")
      val remote = (dir / "n.md").toString.replace("\\", "\\\\")
      val quoted = s"""["$local",{"device":"self-box","path":"$remote"}]"""
      pop(JsonObject("filePath" -> quoted.asJson), buf) match
        case Right(raw) =>
          val p = payloadOf(raw)
          assertEquals(kindsOf(p), List("image", "file"), "string→local, object→remote-ref, order preserved")
        case Left(err) => fail(s"mixed quoted array must parse element by element: ${err.message}")

  test("a quoted array string with a malformed reference object refuses with the element-level reason (fix3617 B)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    pop(JsonObject("filePath" -> """[{"device":"d"}]""".asJson), buf) match
      case Left(err) =>
        assert(err.message.contains("filePath[0]"), err.message)
        assert(err.message.contains("missing `path`"), s"same readable face as a real array: ${err.message}")
      case Right(_) => fail("a malformed ref inside a quoted array must be refused")

  test("over-cap quoted array keeps the shipped guard refusal (limit face unchanged)"):
    val buf = scala.collection.mutable.ListBuffer.empty[Json]
    val many = List.fill(PopTool.MaxPopFiles + 1)("\"/tmp/x.png\"").mkString("[", ",", "]")
    pop(JsonObject("filePath" -> many.asJson), buf) match
      case Left(err) => assert(err.message.contains("JSON array literal"), err.message)
      case Right(_) => fail("an over-cap quoted array must stay refused")

  override def afterEach(context: munit.AfterEach): Unit =
    // test artifacts under target/ are cleaned by sbt; nothing else to do
    ()

  // ── 跨机 Pop 批测试接缝 ────────────────────────────────────────────────

  /** 共享 Dispatcher（进程级一次；各测试完不关闭——套件生命周期内安全）。 */
  private lazy val dispatcherAlloc: cats.effect.std.Dispatcher[IO] =
    cats.effect.std.Dispatcher.parallel[IO].allocated.map(_._1).unsafeRunSync()

  /**
   * 全局 executor 接缝：initialize → 跑 → 复位（`resetForTests` 是既有测试缝，
   * 生产零调用）。保证套件内其他测试（及同 JVM 后续套件）看到的仍是未初始化态。
   */
  private def withExecutor[A](fake: FakeNeblink)(thunk: => A): A =
    try
      RemoteExecutor.initialize(fake, dispatcherAlloc)
      thunk
    finally RemoteExecutor.resetForTests()

  /** 窄假名册（只供 resolveBrowseDevice 消费：identity + peers 静态，零网络面）。 */
  private final class FakeNeblink(
    selfId: String = "self-device-id",
    selfName: String = "self-box",
    peerList: List[nebflow.shared.PeerInfo] = Nil
  ) extends nebflow.core.NeblinkServicePort:

    def identity: IO[nebflow.core.DeviceIdentityView] =
      IO.pure(new nebflow.core.DeviceIdentityView:
        def deviceId: String = selfId
        def deviceName: String = selfName
        def userDescription: String = ""
        def platform: String = "test"
        def capabilities: Map[String, String] = Map.empty)
    def peers: IO[List[nebflow.shared.PeerInfo]] = IO.pure(peerList)
    def scanNow: IO[List[nebflow.shared.PeerInfo]] = IO.pure(peerList)
    def addDataHandler(handler: Json => IO[Unit]): IO[Unit] = IO.unit
    def sendData(deviceId: String, channel: String, payload: Json): IO[Boolean] = IO.pure(false)
    def relayClientOpt: Option[nebflow.core.NeblinkClientPort] = None

    private[nebflow] def httpBackend: sttp.client4.SyncBackend =
      sttp.client4.httpclient.HttpClientSyncBackend()
    def relayTunnelOpt: Option[nebflow.core.RelayTunnelPort] = None
    def presenceServiceOpt: Option[nebflow.core.PresenceServicePort] = None
    def syncIntervalSec: IO[Int] = IO.pure(45) // rosterflag 批 A1 端口成员：stub 与谓词无关，给中性窗口

end PopToolSpec
