package nebflow.shared

import io.circe.Json
import io.circe.syntax.*

/**
 * WebSocket projection for `fileChanges` payloads.
 *
 * Disk `.ui.json` preserves full `fileChanges` (including `diffText` per file),
 * while WebSocket frames (`historyPage`, live `injected` user frames) strip
 * heavy diff bodies by default and only push lightweight file summaries
 * (`path`, `changeType`, `added`, `removed`, `source`, `degradedReason`,
 * `diffOmitted`). Full diff bodies are fetched on demand via HTTP GET
 * `/api/sessions/:sessionId/file-changes` when the user clicks to inspect a file.
 */
object FileChangesProjection:

  val HeavyDiffFields: Set[String] =
    Set("diffText", "diff", "patch", "content", "before", "after", "hunks")

  def toLightweightSummary(fc: Json): Json =
    fc.asObject match
      case None => fc
      case Some(obj) =>
        var anyOmitted = false
        val strippedFiles = obj("files").flatMap(_.asArray).map { arr =>
          Json.fromValues(arr.map { item =>
            item.asObject match
              case Some(fObj) =>
                val hasHeavy = HeavyDiffFields.exists(fObj.contains)
                if hasHeavy then
                  anyOmitted = true
                  val cleaned = HeavyDiffFields.foldLeft(fObj)(_ remove _)
                  Json.fromJsonObject(cleaned.add("diffOmitted", Json.True))
                else item
              case None => item
          })
        }
        val base = strippedFiles.map(fs => obj.add("files", fs)).getOrElse(obj)
        val withFlag = if anyOmitted then base.add("diffOmitted", Json.True) else base
        Json.fromJsonObject(withFlag)

end FileChangesProjection
