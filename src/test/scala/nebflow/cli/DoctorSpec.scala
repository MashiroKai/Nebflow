package nebflow.cli

import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.FunSuite
import nebflow.db.{Db, DbConfig}
import nebflow.shared.Branding

import java.nio.file.Files

class DoctorSpec extends FunSuite:

  private def withTempHome[A](fn: os.Path => A): A =
    val tmp = os.Path(Files.createTempDirectory("stand-doctor-spec-"), os.pwd)
    try fn(tmp)
    finally os.remove.all(tmp)

  private def offlineCtx(home: os.Path, fix: Boolean = false, fixSeqCounter: Boolean = false, json: Boolean = false) =
    val args = Map.newBuilder[String, String]
    if fix then args += ("fix" -> "true")
    if fixSeqCounter then args += ("fix-seq-counter" -> "true")
    CliContext(args = args.result(), positionalArgs = Nil, json = json, quiet = false, client = None, configDir = home)

  test("doctor detects deprecated neblink.nebflow.space domain in text and --json output"):
    withTempHome { home =>
      val neblinkDir = home / "neblink"
      os.makeDir.all(neblinkDir)
      os.write.over(
        neblinkDir / "config.json",
        Json
          .obj(
            "enabled" -> true.asJson,
            "neblinkServer" -> Json.obj("url" -> "https://neblink.nebflow.space".asJson)
          )
          .spaces2
      )

      val textRes = DoctorCommand.runDiagnostics(offlineCtx(home))
      textRes match
        case CliResult.Text(lines) =>
          val joined = lines.mkString("\n")
          assert(joined.contains("NebLinkDomain"), joined)
          assert(joined.contains("neblink.nebflow.space"), joined)
          assert(joined.contains("stand doctor --fix"), joined)
          assert(joined.contains(Branding.serverUrl), joined)
        case other => fail(s"expected Text, got $other")

      val jsonRes = DoctorCommand.runDiagnostics(offlineCtx(home, json = true))
      jsonRes match
        case CliResult.Json(j) =>
          val checks = j.hcursor.downField("checks").as[List[Json]].toTry.get
          val nebCheck = checks.find(_.hcursor.downField("name").as[String].contains("NebLinkDomain")).get
          assertEquals(nebCheck.hcursor.downField("ok").as[Boolean], Right(false))
          val detail = nebCheck.hcursor.downField("detail").as[String].getOrElse("")
          assert(detail.contains("deprecated"), detail)
          assert(detail.contains("neblink.nebflow.space"), detail)
        case other => fail(s"expected Json, got $other")
    }

  test("doctor warns on non-default NebLink domain drift"):
    withTempHome { home =>
      val neblinkDir = home / "neblink"
      os.makeDir.all(neblinkDir)
      os.write.over(
        neblinkDir / "config.json",
        Json
          .obj(
            "enabled" -> true.asJson,
            "neblinkServer" -> Json.obj("url" -> "https://staging-link.example.com".asJson)
          )
          .spaces2
      )

      DoctorCommand.runDiagnostics(offlineCtx(home, json = true)) match
        case CliResult.Json(j) =>
          val checks = j.hcursor.downField("checks").as[List[Json]].toTry.get
          val nebCheck = checks.find(_.hcursor.downField("name").as[String].contains("NebLinkDomain")).get
          assertEquals(nebCheck.hcursor.downField("ok").as[Boolean], Right(false))
          assert(nebCheck.hcursor.downField("detail").as[String].getOrElse("").contains("drift"))
        case other => fail(s"expected Json, got $other")
    }

  test("doctor --fix migrates deprecated neblink.nebflow.space and auth.nebflow.space to built-in default"):
    withTempHome { home =>
      val neblinkDir = home / "neblink"
      os.makeDir.all(neblinkDir)
      os.write.over(
        neblinkDir / "config.json",
        Json
          .obj(
            "enabled" -> true.asJson,
            "neblinkServer" -> Json.obj(
              "url" -> "https://neblink.nebflow.space".asJson,
              "networkId" -> "net-1".asJson
            ),
            "logto" -> Json.obj("endpoint" -> "https://auth.nebflow.space".asJson),
            "portalUrl" -> "https://nebflow.space/portal".asJson
          )
          .spaces2
      )

      DoctorCommand.runDiagnostics(offlineCtx(home, fix = true, json = true)) match
        case CliResult.Json(j) =>
          val checks = j.hcursor.downField("checks").as[List[Json]].toTry.get
          val nebCheck = checks.find(_.hcursor.downField("name").as[String].contains("NebLinkDomain")).get
          assertEquals(nebCheck.hcursor.downField("ok").as[Boolean], Right(true))
          val fixes = j.hcursor.downField("fixes").as[List[String]].toTry.get
          assert(fixes.exists(_.contains(Branding.serverUrl)), fixes)
        case other => fail(s"expected Json, got $other")

      val updated = parse(os.read(neblinkDir / "config.json")).toTry.get
      assertEquals(
        updated.hcursor.downField("neblinkServer").downField("url").as[String],
        Right(Branding.serverUrl)
      )
      assertEquals(
        updated.hcursor.downField("logto").downField("endpoint").as[String],
        Right("https://auth.mystand.space")
      )
      assertEquals(
        updated.hcursor.downField("portalUrl").as[String],
        Right(Branding.portalUrl)
      )
    }

  test("doctor detects missing db/seq/counter.json and --fix-seq-counter rebuilds from maxExistingSeq + 1"):
    withTempHome { home =>
      val handle = Db.open(DbConfig(home.toNIO, seqInterval = 8)).unsafeRunSync()
      val s1 = handle.appendEvent(Json.obj("text" -> "a".asJson), None).unsafeRunSync()
      val s2 = handle.appendEvent(Json.obj("text" -> "b".asJson), None).unsafeRunSync()
      handle.close()
      assert(s2 > s1)

      val counterFile = home / "db" / "seq" / "counter.json"
      os.remove(counterFile)

      DoctorCommand.runDiagnostics(offlineCtx(home, json = true)) match
        case CliResult.Json(j) =>
          val checks = j.hcursor.downField("checks").as[List[Json]].toTry.get
          val seqCheck = checks.find(_.hcursor.downField("name").as[String].contains("SeqCounter")).get
          assertEquals(seqCheck.hcursor.downField("ok").as[Boolean], Right(false))
          assert(seqCheck.hcursor.downField("detail").as[String].getOrElse("").contains("MISSING"))
          assert(seqCheck.hcursor.downField("hint").as[String].getOrElse("").contains("--fix-seq-counter"))
        case other => fail(s"expected Json, got $other")

      DoctorCommand.runDiagnostics(offlineCtx(home, fixSeqCounter = true, json = true)) match
        case CliResult.Json(j) =>
          val checks = j.hcursor.downField("checks").as[List[Json]].toTry.get
          val seqCheck = checks.find(_.hcursor.downField("name").as[String].contains("SeqCounter")).get
          assertEquals(seqCheck.hcursor.downField("ok").as[Boolean], Right(true))
          val fixes = j.hcursor.downField("fixes").as[List[String]].toTry.get
          assert(fixes.exists(_.contains(s"next=${s2 + 1}")), fixes)
        case other => fail(s"expected Json, got $other")

      val reopened = Db.open(DbConfig(home.toNIO, seqInterval = 8)).unsafeRunSync()
      try
        val s3 = reopened.appendEvent(Json.obj("text" -> "c".asJson), None).unsafeRunSync()
        assertEquals(s3, s2 + 1)
      finally reopened.close()
    }
end DoctorSpec
