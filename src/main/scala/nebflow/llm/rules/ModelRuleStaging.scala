package nebflow.llm.rules

import nebflow.core.ask.AskEditReviews

import java.util.UUID

import scala.collection.mutable

/** Isolated review drafts. The authoritative script is only written by an accept. */
object ModelRuleStaging:
  final case class Draft(id: String, base: String, candidate: String, revision: Long, path: os.Path)
  private val drafts = mutable.Map.empty[String, Draft]
  private val MaxChars = 512 * 1024

  private def refresh(d: Draft): Draft =
    val content = os.read(d.path)
    if content == d.candidate then d
    else
      val updated = d.copy(candidate = content, revision = d.revision + 1)
      drafts.update(d.id, updated)
      updated

  def create(root: os.Path, candidate: String): Either[String, Draft] = synchronized {
    if candidate.length > MaxChars then Left("candidate too large")
    else
      val file = ModelRuleStore.scriptOf(root)
      val base = if os.exists(file) then os.read(file) else ""
      val id = UUID.randomUUID().toString
      // File Ask only accepts its shared Markdown/HTML allowlist. The staging
      // file is still parsed and validated as rule DSL, irrespective of suffix.
      val path = root / s"model-rules.staged-$id.md"
      ModelRuleStore.atomicWrite(path, candidate)
      val draft = Draft(id, base, candidate, 0, path)
      drafts.update(draft.id, draft)
      Right(draft)
  }

  def get(id: String): Option[Draft] = synchronized { drafts.get(id).map(refresh) }

  def hunks(draft: Draft) = AskEditReviews.hunksOf(draft.base, draft.candidate)

  /** Reject a single diff hunk in staging only, or reject the complete draft. */
  def reject(id: String, revision: Long, hunkId: Option[String]): Either[String, Option[Draft]] = synchronized {
    drafts.get(id).map(refresh) match
      case None => Left("unknown draft")
      case Some(d) if d.revision != revision => Left("stale draft revision")
      case Some(d) =>
        hunkId match
          case None => os.remove(d.path); drafts.remove(id); Right(None)
          case Some(h) =>
            hunks(d).find(_.id == h) match
              case None => Left("unknown hunk")
              case Some(chunk) =>
                val oldLines = d.base.split("\\n", -1).toVector
                val newLines = d.candidate.split("\\n", -1).toVector
                val revised = (newLines.take(chunk.newStart) ++ oldLines.slice(
                  chunk.oldStart,
                  chunk.oldStart + chunk.oldCount
                ) ++ newLines.drop(chunk.newStart + chunk.newCount)).mkString("\n")
                ModelRuleStore.atomicWrite(d.path, revised)
                val next = d.copy(candidate = revised, revision = d.revision + 1)
                drafts.update(id, next)
                Right(Some(next))
  }

  /** Apply exactly one hunk or the whole candidate, only against its saved base. */
  def accept(
    root: os.Path,
    id: String,
    revision: Long,
    hunkId: Option[String],
    catalog: ModelRuleDsl.Catalog
  ): Either[String, Either[List[ModelRuleDsl.RuleError], Option[Draft]]] = synchronized {
    drafts.get(id).map(refresh) match
      case None => Left("unknown draft")
      case Some(d) if d.revision != revision => Left("stale draft revision")
      case Some(d) =>
        val target = hunkId match
          case None => Right(d.candidate)
          case Some(h) =>
            hunks(d).find(_.id == h) match
              case None => Left("unknown hunk")
              case Some(chunk) =>
                val oldLines = d.base.split("\\n", -1).toVector
                val newLines = d.candidate.split("\\n", -1).toVector
                Right(
                  (oldLines.take(chunk.oldStart) ++ newLines.slice(
                    chunk.newStart,
                    chunk.newStart + chunk.newCount
                  ) ++ oldLines.drop(chunk.oldStart + chunk.oldCount)).mkString("\n")
                )
        target.flatMap { content =>
          ModelRuleStore.saveIfUnchanged(root, d.base, content, catalog).map {
            case Left(errors) => Left(errors)
            case Right(_) =>
              if content == d.candidate then
                os.remove(d.path)
                drafts.remove(id)
                Right(None)
              else
                val next = d.copy(base = content, revision = d.revision + 1)
                drafts.update(id, next)
                Right(Some(next))
          }
        }
  }
