package nebflow.core.project

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/**
 * Slice 1 Conflict Resolution -> OpenSpec Mapper:
 * - Maps text-conflict files to owning OpenSpec changes and attaches scenario excerpts + targetBaseSha
 * - Escalates two-way edits on the same OpenSpec spec to spec_change_workflow without auto-picking sides
 */
object SpecConflictMapper:

  final case class ConflictSpecLink(
    file: String,
    changeName: String,
    requirementId: String,
    scenarioId: String,
    openSpecSource: String,
    scenarioExcerpt: String
  )

  final case class ConflictResolutionPackage(
    targetBranch: String,
    targetBaseSha: String,
    sourceBranch: String,
    conflictFiles: List[String],
    mappings: List[ConflictSpecLink],
    specTwoWayConflict: Boolean,
    twoWaySpecFiles: List[String],
    escalationRequired: Boolean,
    escalationAction: Option[String]
  ):
    def toJson: Json =
      Json.obj(
        "targetBranch" -> targetBranch.asJson,
        "targetBaseSha" -> targetBaseSha.asJson,
        "sourceBranch" -> sourceBranch.asJson,
        "conflictFiles" -> conflictFiles.asJson,
        "mappings" -> mappings.map { m =>
          Json.obj(
            "file" -> m.file.asJson,
            "changeName" -> m.changeName.asJson,
            "requirementId" -> m.requirementId.asJson,
            "scenarioId" -> m.scenarioId.asJson,
            "openSpecSource" -> m.openSpecSource.asJson,
            "scenarioExcerpt" -> m.scenarioExcerpt.asJson
          )
        }.asJson,
        "specTwoWayConflict" -> specTwoWayConflict.asJson,
        "twoWaySpecFiles" -> twoWaySpecFiles.asJson,
        "escalationRequired" -> escalationRequired.asJson,
        "escalationAction" -> escalationAction.asJson
      )

  private def git(dir: Path, args: List[String]): Either[String, String] =
    try
      val process = new ProcessBuilder(("git" :: "-C" :: dir.toString :: args)*).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      if process.waitFor() == 0 then Right(output) else Left(output)
    catch case e: Exception => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def extractScenarioExcerpt(specPath: Path, scenarioId: String, requirementId: String): String =
    if !Files.isRegularFile(specPath) then ""
    else
      val lines = Files.readAllLines(specPath, StandardCharsets.UTF_8).asScala.toList
      val anchorIdx = lines.indexWhere(l =>
        (scenarioId.nonEmpty && l.contains(s"[$scenarioId]")) ||
        (requirementId.nonEmpty && l.contains(s"[$requirementId]"))
      )
      val slice =
        if anchorIdx >= 0 then lines.drop(anchorIdx).take(8)
        else lines.take(8)
      slice.mkString("\n").trim

  private def isSpecFile(path: String): Boolean =
    val norm = path.replace('\\', '/')
    norm.startsWith("openspec/") && (norm.endsWith("/spec.md") || norm.startsWith("openspec/specs/"))

  def mapConflicts(
    workspace: Path,
    conflictFiles: List[String],
    targetBranch: String,
    targetBaseSha: String,
    sourceBranch: String
  ): ConflictResolutionPackage =
    val normalizedConflicts = conflictFiles.map(_.replace('\\', '/').trim).filter(_.nonEmpty).distinct
    val changesDir = workspace.resolve("openspec/changes")

    val traceFiles: List[Path] =
      if !Files.isDirectory(changesDir) then Nil
      else
        val stream = Files.walk(changesDir)
        try
          stream.iterator().asScala
            .filter(p => Files.isRegularFile(p) && p.getFileName.toString == "trace.json" && !p.toString.replace('\\', '/').contains("/archive/"))
            .toList
            .sortBy(_.toString)
        finally stream.close()

    val links = scala.collection.mutable.ListBuffer.empty[ConflictSpecLink]

    for tracePath <- traceFiles do
      val changeDir = tracePath.getParent
      val changeName = changeDir.getFileName.toString
      val specFiles =
        val specsSub = changeDir.resolve("specs")
        if Files.isDirectory(specsSub) then
          val s = Files.walk(specsSub)
          try s.iterator().asScala.filter(p => Files.isRegularFile(p) && p.getFileName.toString == "spec.md").toList.sortBy(_.toString)
          finally s.close()
        else Nil
      val primarySpec = specFiles.headOption.getOrElse(changeDir.resolve("design.md"))
      val specRel = workspace.toAbsolutePath.normalize.relativize(primarySpec.toAbsolutePath.normalize).toString.replace('\\', '/')

      decode[Json](Files.readString(tracePath, StandardCharsets.UTF_8)).toOption
        .flatMap(_.hcursor.downField("mappings").as[List[Json]].toOption)
        .getOrElse(Nil)
        .foreach { item =>
          val c = item.hcursor
          val reqId = c.get[String]("requirement").toOption.getOrElse("")
          val scnId = c.get[String]("scenario").toOption.getOrElse("")
          val impls = c.get[List[String]]("implementation").toOption.getOrElse(Nil).map(_.replace('\\', '/'))
          val testPaths = c.downField("tests").as[List[Json]].toOption.getOrElse(Nil)
            .flatMap(_.hcursor.get[String]("path").toOption).map(_.replace('\\', '/'))
          val allPaths = (impls ++ testPaths).toSet

          for cf <- normalizedConflicts if allPaths.contains(cf) || cf.startsWith(s"openspec/changes/$changeName/") do
            val excerpt = extractScenarioExcerpt(primarySpec, scnId, reqId)
            links += ConflictSpecLink(
              file = cf,
              changeName = changeName,
              requirementId = reqId,
              scenarioId = scnId,
              openSpecSource = specRel,
              scenarioExcerpt = excerpt
            )
        }

    // Detect two-way edits to the same OpenSpec spec without auto-picking ours/theirs
    val twoWaySpecs = scala.collection.mutable.LinkedHashSet.empty[String]
    normalizedConflicts.filter(isSpecFile).foreach(twoWaySpecs += _)
    git(workspace, List("merge-base", targetBaseSha, s"refs/heads/$sourceBranch")).toOption.foreach { mb =>
      val targetChanged = git(workspace, List("diff", "--name-only", mb, targetBaseSha, "--", "openspec")).toOption
        .getOrElse("").linesIterator.map(_.replace('\\', '/').trim).filter(_.nonEmpty).toSet
      val sourceChanged = git(workspace, List("diff", "--name-only", mb, s"refs/heads/$sourceBranch", "--", "openspec")).toOption
        .getOrElse("").linesIterator.map(_.replace('\\', '/').trim).filter(_.nonEmpty).toSet
      (targetChanged intersect sourceChanged).filter(isSpecFile).foreach(twoWaySpecs += _)
    }

    val twoWayList = twoWaySpecs.toList.sorted
    val hasTwoWay = twoWayList.nonEmpty
    ConflictResolutionPackage(
      targetBranch = targetBranch,
      targetBaseSha = targetBaseSha,
      sourceBranch = sourceBranch,
      conflictFiles = normalizedConflicts,
      mappings = links.toList.distinct,
      specTwoWayConflict = hasTwoWay,
      twoWaySpecFiles = twoWayList,
      escalationRequired = hasTwoWay,
      escalationAction = if hasTwoWay then Some("spec_change_workflow") else None
    )
