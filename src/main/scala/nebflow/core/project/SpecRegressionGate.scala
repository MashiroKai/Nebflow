// scalafix:off DisableSyntax.return
package nebflow.core.project

import io.circe.Json
import io.circe.parser.decode

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/**
 * Slice 1 Spec Regression Gate:
 * - Strict all-green evaluator (no silent baseline-red exemption)
 * - Spec-weakening guard (deleted, skipped, or weakened-assertion tests)
 */
object SpecRegressionGate:

  final case class ConstraintAssertion(
    id: String,
    openSpecSource: String,
    testSelector: String,
    required: Boolean = true,
    verificationMode: String = "automated",
    retiredBySpec: Option[String] = None,
    minAssertions: Int = 0
  )

  final case class GateEvidence(
    assertionId: String,
    status: String, // passed | failed | skipped | missing | timeout | parse_error
    failureSignature: Option[String] = None,
    assertionCount: Option[Int] = None,
    detail: String = ""
  )

  final case class StrictGateOutcome(
    passed: Boolean,
    reasonCode: String,
    detail: String,
    unexecutedConstraints: List[String] = Nil,
    unknownFailures: List[String] = Nil,
    baselineRedFailures: List[String] = Nil,
    candidateFailures: List[String] = Nil,
    weakenedAssertions: List[String] = Nil
  )

  def evaluateStrict(
    requiredConstraints: List[ConstraintAssertion],
    baselineEvidences: List[GateEvidence],
    candidateEvidences: List[GateEvidence]
  ): StrictGateOutcome =
    val activeRequired = requiredConstraints.filter(c =>
      c.required && c.verificationMode == "automated" && c.retiredBySpec.isEmpty
    )
    if activeRequired.isEmpty then
      return StrictGateOutcome(
        passed = false,
        reasonCode = "EVIDENCE_INCOMPLETE",
        detail = "No active automated constraints declared; cannot grant blind green"
      )

    val candById = candidateEvidences.map(e => e.assertionId -> e).toMap
    val baseById = baselineEvidences.map(e => e.assertionId -> e).toMap

    val missingOrSkipped = activeRequired.filter { req =>
      candById.get(req.id) match
        case None => true
        case Some(ev) => ev.status == "skipped" || ev.status == "missing"
    }
    if missingOrSkipped.nonEmpty then
      return StrictGateOutcome(
        passed = false,
        reasonCode = "SPEC_WEAKENED",
        detail = s"Required constraint(s) missing or skipped: ${missingOrSkipped.map(_.id).mkString(", ")}",
        unexecutedConstraints = missingOrSkipped.map(_.id)
      )

    val weakenedCounts = activeRequired.filter { req =>
      val candOpt = candById.get(req.id)
      val baseOpt = baseById.get(req.id)
      val belowMin = req.minAssertions > 0 && candOpt.flatMap(_.assertionCount).exists(_ < req.minAssertions)
      val belowBase = (for
        b <- baseOpt.flatMap(_.assertionCount)
        c <- candOpt.flatMap(_.assertionCount)
      yield c < b).getOrElse(false)
      belowMin || belowBase
    }
    if weakenedCounts.nonEmpty then
      return StrictGateOutcome(
        passed = false,
        reasonCode = "SPEC_WEAKENED",
        detail = s"Assertion count weakened under same constraint ID without OpenSpec retirement: ${weakenedCounts.map(_.id).mkString(", ")}",
        weakenedAssertions = weakenedCounts.map(_.id)
      )

    val unknownOrIncomplete = activeRequired.filter { req =>
      candById.get(req.id).exists(ev => ev.status == "timeout" || ev.status == "parse_error")
    }
    if unknownOrIncomplete.nonEmpty then
      return StrictGateOutcome(
        passed = false,
        reasonCode = "EVIDENCE_INCOMPLETE",
        detail = s"Constraint execution timed out or failed to parse: ${unknownOrIncomplete.map(_.id).mkString(", ")}",
        unknownFailures = unknownOrIncomplete.map(_.id)
      )

    // Baseline-red incident halt: never silently waive pre-existing failures.
    val baselineRed = activeRequired.filter { req =>
      baseById.get(req.id).exists(ev => ev.status != "passed")
    }
    if baselineRed.nonEmpty then
      return StrictGateOutcome(
        passed = false,
        reasonCode = "BASELINE_RED_INCIDENT",
        detail = s"INCIDENT: baseline B is red on required constraint(s): ${baselineRed.map(_.id).mkString(", ")}; halting without silent exemption",
        baselineRedFailures = baselineRed.map(_.id)
      )

    val candFailed = activeRequired.filter { req =>
      candById.get(req.id).exists(_.status == "failed")
    }
    if candFailed.nonEmpty then
      StrictGateOutcome(
        passed = false,
        reasonCode = "STRICT_GATE_FAILED",
        detail = s"Strict mode failed on candidate M: ${candFailed.map(_.id).mkString(", ")}",
        candidateFailures = candFailed.map(_.id)
      )
    else
      StrictGateOutcome(
        passed = true,
        reasonCode = "STRICT_GATE_PASSED",
        detail = s"Strict gate passed (${activeRequired.size} active automated constraints)"
      )

  private def git(dir: Path, args: List[String]): Either[String, String] =
    try
      val process = new ProcessBuilder(("git" :: "-C" :: dir.toString :: args)*).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      if process.waitFor() == 0 then Right(output) else Left(output)
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def parseAutomatedConstraintIds(jsonText: String): Set[String] =
    decode[Json](jsonText).toOption
      .flatMap(_.hcursor.downField("constraints").as[List[Json]].toOption)
      .getOrElse(Nil)
      .flatMap { item =>
        val c = item.hcursor
        val id = c.get[String]("id").toOption.getOrElse("")
        val verifiable = c.get[Boolean]("verifiable").toOption.getOrElse(false)
        val retired = c.get[Option[String]]("retiredBySpec").toOption.flatten
        if id.nonEmpty && verifiable && retired.isEmpty then Some(id) else None
      }
      .toSet

  private val skipPatterns = List(
    ".ignore(",
    "assume(false",
    "test.skip(",
    "it.skip(",
    "@unittest.skip"
  )

  /**
   * Inspects candidate worktree against baseSha for deleted test files, added skip markers,
   * or silently dropped automated constraints in openspec/constraint-registry.json.
   */
  def detectGitSpecWeakening(candidateRoot: Path, baseSha: String): Option[StrictGateOutcome] =
    detectGitSpecWeakeningRange(candidateRoot, baseSha, "HEAD")

  def detectGitSpecWeakeningRange(repoRoot: Path, baseSha: String, targetRef: String): Option[StrictGateOutcome] =
    val baseReg = git(repoRoot, List("show", s"$baseSha:openspec/constraint-registry.json")).toOption
    val candRegText =
      if targetRef == "HEAD" then
        val candRegFile = repoRoot.resolve("openspec/constraint-registry.json")
        if Files.isRegularFile(candRegFile) then Some(Files.readString(candRegFile, StandardCharsets.UTF_8)) else None
      else
        git(repoRoot, List("show", s"$targetRef:openspec/constraint-registry.json")).toOption
    val droppedConstraints =
      (baseReg, candRegText) match
        case (Some(b), Some(c)) =>
          val baseIds = parseAutomatedConstraintIds(b)
          val candIds = parseAutomatedConstraintIds(c)
          (baseIds -- candIds).toList.sorted
        case _ => Nil

    if droppedConstraints.nonEmpty then
      return Some(
        StrictGateOutcome(
          passed = false,
          reasonCode = "SPEC_WEAKENED",
          detail = s"Automated constraint(s) removed without OpenSpec retirement: ${droppedConstraints.mkString(", ")}",
          weakenedAssertions = droppedConstraints
        )
      )

    val diffLines = git(repoRoot, List("diff", "--name-status", baseSha, targetRef)).toOption
      .getOrElse("")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .toList

    val deletedTests = diffLines.collect {
      case line if line.startsWith("D\t") => line.stripPrefix("D\t").trim
    }.filter(p => p.startsWith("src/test/") || p.startsWith("scripts/tests/") || p.startsWith("tests/"))

    if deletedTests.nonEmpty then
      return Some(
        StrictGateOutcome(
          passed = false,
          reasonCode = "SPEC_WEAKENED",
          detail = s"Test file(s) deleted without OpenSpec retirement: ${deletedTests.mkString(", ")}",
          unexecutedConstraints = deletedTests
        )
      )

    val patchText = git(repoRoot, List("diff", "-U0", baseSha, targetRef, "--", "src/test", "scripts/tests", "tests")).toOption.getOrElse("")
    val addedSkipLines = patchText.linesIterator
      .filter(line => line.startsWith("+") && !line.startsWith("+++"))
      .filter(line => skipPatterns.exists(pat => line.contains(pat)))
      .toList

    if addedSkipLines.nonEmpty then
      return Some(
        StrictGateOutcome(
          passed = false,
          reasonCode = "SPEC_WEAKENED",
          detail = s"Skip/ignore marker introduced in test diff: ${addedSkipLines.head.take(120)}",
          unexecutedConstraints = List("test-skip-introduced")
        )
      )

    None

  /**
   * Parse openspec/constraint-registry.json and map each normalized test selector path
   * to the set of constraint IDs bound to that test file.
   */
  private def parseConstraintTestPaths(jsonText: String): Map[String, Set[String]] =
    val items = decode[Json](jsonText).toOption
      .flatMap(_.hcursor.downField("constraints").as[List[Json]].toOption)
      .getOrElse(Nil)
    val pairs = items.flatMap { item =>
      val c = item.hcursor
      val id = c.get[String]("id").toOption.getOrElse("")
      val retired = c.get[Option[String]]("retiredBySpec").toOption.flatten
      if id.isEmpty || retired.nonEmpty then Nil
      else
        val selectors = c.downField("testSelectors").as[List[Json]].getOrElse(Nil)
        selectors.flatMap(_.hcursor.get[String]("path").toOption).map { p =>
          p.replace('\\', '/').trim -> id
        }
    }
    pairs.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  /**
   * Gate check for ChangeRevision.specRefs:
   * 1) Every Retire op must carry a non-empty OpenSpec change reference.
   * 2) Any test file touched in diff(baseSha, targetRef) that is bound to a spec ID in
   *    openspec/constraint-registry.json must be declared in specRefs.
   */
  def validateSpecRefs(
    repoRoot: Path,
    baseSha: String,
    targetRef: String,
    specRefs: List[ChangeQueueModels.SpecRef]
  ): Option[StrictGateOutcome] =
    val missingRetireRef = specRefs.filter(r =>
      r.op == ChangeQueueModels.SpecRefOp.Retire && r.retiredByOpenSpec.forall(_.trim.isEmpty)
    )
    if missingRetireRef.nonEmpty then
      return Some(
        StrictGateOutcome(
          passed = false,
          reasonCode = "RETIRE_MISSING_OPENSPEC_REF",
          detail = s"Retiring spec(s) requires OpenSpec change reference: ${missingRetireRef.map(_.specId).mkString(", ")}",
          weakenedAssertions = missingRetireRef.map(_.specId)
        )
      )

    val regText =
      git(repoRoot, List("show", s"$baseSha:openspec/constraint-registry.json")).toOption.orElse {
        val localReg = repoRoot.resolve("openspec/constraint-registry.json")
        if Files.isRegularFile(localReg) then Some(Files.readString(localReg, StandardCharsets.UTF_8)) else None
      }

    regText match
      case None => None
      case Some(jsonText) =>
        val pathToSpecIds = parseConstraintTestPaths(jsonText)
        val changedTestFiles = git(repoRoot, List("diff", "--name-only", baseSha, targetRef, "--", "src/test", "tests", "scripts/tests"))
          .toOption
          .getOrElse("")
          .linesIterator
          .map(_.replace('\\', '/').trim)
          .filter(_.nonEmpty)
          .toList

        val touchedByTests = changedTestFiles.flatMap(f => pathToSpecIds.getOrElse(f, Set.empty)).toSet
        val declaredIds = specRefs.map(_.specId.trim).filter(_.nonEmpty).toSet
        val undeclared = (touchedByTests -- declaredIds).toList.sorted
        if undeclared.nonEmpty then
          Some(
            StrictGateOutcome(
              passed = false,
              reasonCode = "UNDECLARED_SPEC_TOUCH",
              detail = s"Touched spec-bound test(s) without declaring in ChangeRevision.specRefs: ${undeclared.mkString(", ")}",
              weakenedAssertions = undeclared
            )
          )
        else None
