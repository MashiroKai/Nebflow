package nebflow.core.tools

import cats.effect.IO
import cats.syntax.foldable.toFoldableOps
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.AgentRuntimePort
import nebflow.shared.TimeAnchor

import java.time.*

object ScheduleTool extends Tool:
  val name = "Schedule"

  val description =
    """Schedule a timed task (kind="task", default), keep a persistent todo (待办, kind="todo") on the user's inbox, or manage entries (list / get / cancel / done / edit). At trigger time the content is injected into your conversation as an ExternalEvent instruction.

## Semantic split (one store, two agent-facing faces)
- **提醒 Reminder**: created by the author himself (source="user"), never by you.
- **待办 Todo** (kind="todo"): non-blocking item for the user's inbox + daily 09:00 digest until done/cancelled. **MUST carry `decision.options`** (rejected with `TODO_OPTIONS_REQUIRED` otherwise). Use AskUserQuestion only when truly blocked.
- **定时任务 ScheduledTask** (kind="task", default): fires at `triggerAt`; no options.

## Actions (`action`, default "create")
- **create**: schedule a task (requires `triggerAt`) or register a todo (`triggerAt` ignored). Setting `name` upserts (same name + kind replaces existing entry across sessions) — always name recurring routines.
- **list**: show all pending tasks & todos across sessions. Check before re-arming a routine.
- **get**: read complete untruncated entry by `id`.
- **cancel**: remove any entry by `id` (both kinds).
- **done**: write off a completed TODO by `id` (todos only; use `cancel` for timed tasks).
- **edit**: patch `content` and/or `project` by `id` (`project=""` clears grouping).

## Key fields
- **content** (create): self-contained instruction to execute or todo description.
- **triggerAt** (create, kind="task"): JSON integer (epoch ms) or quoted string in the future — ISO 8601 with zone (`"2026-10-10T14:00:00+08:00"`), local ISO (`"2026-10-10 14:00"`), or relative/natural (`"in 30 minutes"`, `"21:30"`, `"tomorrow at 09:00"`, `"friday 21:00"`, `"明天下午3点"`). Never invent today's date — use relative forms or check the newest clock line / `date '+%s %z'`. Only bare `"HH:mm"`/`"H点"`/am-pm auto-roll to tomorrow; past absolute timestamps are rejected.
- **condition** (create, kind="task"): conditional trigger — fires only when true:
  1. `sh -c` probe (exits 0 = true, 60s timeout = unmet);
  2. `"git-tip:<abs-repo-path>[#<branch>]"` (fires when branch tip changes after baseline);
  3. `"task-terminal:<project>:<nodeId>"` (fires when node reaches terminal state).
  Unmet repeating tasks skip to next cycle; one-shots re-check every 30m up to 24h then auto-PAUSE.
- **repeat** (create, kind="task"): `"hourly"` | `"daily"` | `"weekly"` (omit for one-shot). Adds +1h/+24h/+7d from previous `triggerAt` (not cron). Downtime skips missed periods and marks first recovery fire 补跑.
- **name** (create): stable upsert key (required practice for routines).
- **project** (create/edit): project tag for inbox grouping (`""` clears on edit).
- **decision** (create, required for kind="todo"): `{"question":"...", "options":[{"id":"o1","title":"<REQUIRED>","detail":"...","media":[{"kind":"image"|"video","refType":"attachment"|"path"|"url","ref":"...","role":"cover"}]}]}`. Media is a reference (never base64).

## Examples
`{"action":"create","content":"汇总今日 commit 进度","triggerAt":"in 30 minutes","name":"evening-commit-digest"}`
`{"action":"create","content":"检查 CI 状态","triggerAt":"21:30","repeat":"hourly","condition":"test -f /tmp/ci-red","name":"ci-red-watch"}`
`{"action":"create","kind":"todo","content":"确认周报模板位置","name":"weekly-report-template","project":"stand","decision":{"question":"放哪？","options":[{"id":"o1","title":"memory"},{"id":"o2","title":"design/"}]}}`
`{"action":"list"}` / `{"action":"done","id":"af17698a"}` / `{"action":"cancel","id":"af17698a"}`

## Notes
- Idle-routine self-check: 3 consecutive fires with no tool activity auto-downfreq one step (hourly→daily→weekly) and flag 「待审查」; re-arm with same `name` to reset."""

  /**
   * 重复档白名单（单源）。schedule-created-card 批（2026-11-05）起对 gateway 的
   *  `updateScheduledTask` 帧公开 —— 卡片内联编辑的 repeat 校验必须命中**同一份**
   *  白名单，复制一份字符串集合 = 两条校验路必然漂移。
   */
  val validRepeat = Set("hourly", "daily", "weekly")
  private val validActions = Set("create", "list", "get", "cancel", "done", "edit")

  val inputSchema = JsonObject.fromIterable(
    List(
      "type" -> "object".asJson,
      "properties" -> Json.obj(
        "action" -> Json.obj(
          "type" -> "string".asJson,
          "enum" -> Json
            .arr("create".asJson, "list".asJson, "get".asJson, "cancel".asJson, "done".asJson, "edit".asJson),
          "description" -> "create (default) = schedule a task or register a todo; list = show all pending entries; get = read full entry by id across sessions; cancel = remove an entry by id; done = write off a completed todo by id; edit = modify an existing entry by id (content/project)".asJson
        ),
        "kind" -> Json.obj(
          "type" -> "string".asJson,
          "enum" -> Json.arr("task".asJson, "todo".asJson),
          "description" -> "(create) \"task\" (default) = timed task, requires triggerAt. \"todo\" = persistent todo with NO fixed time — triggerAt is ignored; the engine re-injects it in a daily 09:00 digest until done/cancelled. Survives compaction and restarts like scheduled tasks.".asJson
        ),
        "content" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(create) The instruction to execute when the task fires / the todo's content — a direct, self-contained command (\"汇报今日 commit 进度\"); include whatever context it needs.".asJson
        ),
        "triggerAt" -> Json.obj(
          "type" -> "string".asJson,
          "description" ->
            """(create, required for kind="task") When the task fires. Schema type is string, but a bare JSON integer (epoch ms) is also accepted — never a bare unquoted ISO literal (invalid JSON). String forms: "2026-10-10T14:00:00+08:00" (ISO with zone; dashes not slashes), "tomorrow at 09:00", "in 30 minutes", "21:30" (auto-rolls to tomorrow when already past). Must be in the future — if unsure of today's date, use a relative form or get the time via Bash first. Ignored for kind="todo".""".asJson
        ),
        "repeat" -> Json.obj(
          "type" -> "string".asJson,
          "enum" -> Json.arr("hourly".asJson, "daily".asJson, "weekly".asJson),
          "description" -> "(create, kind=\"task\" only) \"hourly\" | \"daily\" | \"weekly\". Omit for one-shot (\"once\" is tolerated = omitted). Not cron: next fire = previous triggerAt + 1h/24h/7d — the first triggerAt's clock time is the anchor, so set it to the next occurrence of the wanted time.".asJson
        ),
        "name" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(create/edit) Short TITLE — one short readable line. kind=\"todo\": this is the todo's displayed name, the `#<name>` reference token users type, and the upsert key (same name + kind replaces the existing entry instead of stacking). kind=\"task\": a stable identifier for routine re-arm. Omit for an anonymous entry.".asJson
        ),
        "detail" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(create/edit, kind=\"todo\") The todo's long body — whatever context the user will want when they open it (the daily digest still injects `content`). The todo list shows `name` as the row and folds `detail` behind a disclosure. On edit, pass \"\" to clear it. Ignored for kind=\"task\".".asJson
        ),
        "project" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(create/edit) Project label the entry belongs to (e.g. \"DOSTEL\", \"stand\") — the todo inbox groups and filters by it. Omit = ungrouped; on edit, pass \"\" to clear the label.".asJson
        ),
        "condition" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(create, kind=\"task\" only) conditional trigger — fires only when TRUE at trigger time. Forms: bare `sh -c` probe (exit 0 = true; fast, absolute paths, 60s timeout = unmet); \"git-tip:<repoPath>[#<branch>]\" (stateful sentinel — fires when branch tip changed since last check); \"task-terminal:<project>:<nodeId>\" (fires when that flow-map node reaches a terminal state). Unmet: repeating tasks skip silently to the next cycle; one-shots re-check every 30 min for up to 24h then auto-PAUSE. Nothing is injected while unmet.".asJson
        ),
        "creationZone" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(edit) Explicit IANA creation-zone correction; submit separately from other edits.".asJson
        ),
        "id" -> Json.obj(
          "type" -> "string".asJson,
          "description" -> "(cancel/done/edit) Entry id — from action=list.".asJson
        ),
        "decision" -> Json.obj(
          "type" -> "object".asJson,
          "description" ->
            """(create, REQUIRED for kind="todo") The todo's DECISION — every agent-dispatched todo must carry options (the user decides, not just reads). Shape:
              |{"question":"<one line>", "multiSelect":false, "allowOther":false, "secret":false, "expiresAt":<epoch ms|null>,
              | "options":[{"id":"o1","title":"<REQUIRED short label>","detail":"<optional long text>",
              |             "media":[{"kind":"image|video","refType":"attachment|path|url","ref":"<id|abs path|url>",
              |                       "mime":null,"caption":null,"role":"cover"}]}]}
              |Rules: >=1 option; each option needs a non-blank `title` (media is OPTIONAL — an option with no media is legal);
              |one option may carry MULTIPLE media (they render as stacked cards, `role:"cover"` = the top one).
              |Media is a REFERENCE, never inline bytes, and is NOT checked for reachability — a dead reference degrades to "no media"; it never invalidates the todo.
              |Omit `decision` on kind="task" (定时任务) — it is not consumed there.""".stripMargin.asJson
        )
      )
      // required 刻意留空（2026-09-06）：action=list/cancel 不携带 content/triggerAt，
      // 分 action 的必填校验在 call 内做并给可自愈错误。
    )
  )

  def summarize(input: JsonObject): String =
    val action = input("action").flatMap(_.asString).getOrElse("create")
    action match
      case "list" => "Schedule(list)"
      case "cancel" =>
        s"Schedule(cancel ${input("id").flatMap(_.asString).getOrElse("?")})"
      case "done" =>
        s"Schedule(done ${input("id").flatMap(_.asString).getOrElse("?")})"
      case "edit" =>
        s"Schedule(edit ${input("id").flatMap(_.asString).getOrElse("?")})"
      case _ =>
        val content = input("content").flatMap(_.asString).getOrElse("")
        val kind = input("kind").flatMap(_.asString).getOrElse("task")
        val repeat = input("repeat").flatMap(_.asString).getOrElse("once")
        val triggerAt = input("triggerAt").flatMap(_.asNumber.flatMap(_.toLong)).getOrElse(0L)
        val nameTag = input("name").flatMap(_.asString).filter(_.nonEmpty).map(n => s" name=$n").getOrElse("")
        val condTag = if input("condition").flatMap(_.asString).exists(_.trim.nonEmpty) then " cond" else ""
        if kind == "todo" then s"Schedule(todo$nameTag: $content)"
        else s"Schedule(create$nameTag$condTag $repeat @ $triggerAt: $content)"

    end match

  end summarize

  def summarizeResult(input: JsonObject, result: String): String =
    val action = input("action").flatMap(_.asString).getOrElse("create")
    action match
      case "list" =>
        if result.startsWith("Pending") || result.toLowerCase.contains("no pending") then "listed" else "failed"
      case "cancel" => if result.startsWith("Cancelled") then "cancelled" else "failed"
      case "done" => if result.startsWith("Done") then "done" else "failed"
      case "edit" => if result.startsWith("Updated") then "edited" else "failed"
      case _ =>
        if result.startsWith("Scheduled task") then if result.contains("replaced") then "replaced" else "scheduled"
        else if result.startsWith("Todo") then
          if result.contains("replaced") then "todo-replaced" else "todo-registered"
        else "failed"

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val action = input("action").flatMap(_.asString).getOrElse("create")
    if !validActions.contains(action) then
      IO.pure(
        Left(
          ToolError(
            s"Unknown action \"$action\" — expected one of ${validActions.toList.sorted.mkString(", ")} " +
              "(omit action for create; use list to inspect, cancel/done by id)."
          )
        )
      )
    else
      ctx.sharedResources match
        case None => IO.pure(Left(ToolError("SharedResources not available")))
        case Some(sr) =>
          // 定时/条件任务统一转发至 EventTask 新载体；待办写入口已关闭
          action match
            case "list" =>
              EventTaskTool.call(JsonObject("action" -> Json.fromString("list")), ctx)
            case "get" =>
              input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
                case None => IO.pure(Left(ToolError("get requires id")))
                case Some(id) =>
                  sr.eventTaskStore.findById(id).map {
                    case Some(t) =>
                      Right(
                        s"EventTask ${t.id} · ${t.title} (${t.kind.wire}/${t.status.wire})\n${t.detail.getOrElse(t.content)}"
                      )
                    case None => Left(ToolError(s"Entry not found: $id"))
                  }
            case "cancel" =>
              input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
                case None => IO.pure(Left(ToolError("cancel requires id")))
                case Some(_) => EventTaskTool.call(input.add("action", Json.fromString("cancel")), ctx)
            case "done" =>
              IO.pure(Left(ToolError("待办已转为纯面向人管理，仅界面可增改；事件任务请使用 EventTask(action=\"cancel\")。")))
            case "edit" =>
              input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty) match
                case None => IO.pure(Left(ToolError("edit requires id")))
                case Some(_) => editEventTaskAction(sr, input, ctx)
            case "create" =>
              val isTodo = input("kind").flatMap(_.asString).map(_.trim.toLowerCase).contains("todo")
              if isTodo then IO.pure(Left(ToolError("待办已转为纯面向人管理，仅界面可增改；agent 工具面不提供待办写入口。")))
              else
                val hasCond = input("condition").flatMap(_.asString).exists(_.trim.nonEmpty)
                val mappedKind = if hasCond then "conditional" else "scheduled"
                val forwarded = input
                  .add("action", Json.fromString("create"))
                  .add("kind", Json.fromString(mappedKind))
                EventTaskTool.call(forwarded, ctx)
            case other => IO.pure(Left(ToolError(s"Unhandled action $other"))) // unreachable (guarded above)
          end match
    end if
  end call

  // ---------------------------------------------------------------------------
  // action = edit（EventTask 载体）— 字段级 patch：content / name(title) / detail。
  // 迁移批（Slice 3' 2026-12-04）：EventTaskTool 只提供 list/pause/resume/cancel/create，
  // 没有 edit ⇒ 旧 Schedule {action:"edit"} 对 EventTask 行必须由本处直改 store，
  // 不能转发（转发会得到 "Unknown EventTask action: edit"）。
  // ---------------------------------------------------------------------------

  private def editEventTaskAction(
    sr: AgentRuntimePort,
    input: JsonObject,
    ctx: ToolContext
  ): IO[Either[ToolError, String]] =
    val idOpt = input("id").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val contentOpt = input("content").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val titleOpt = input("name").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
    val detailOpt: Option[Option[String]] =
      input("detail").flatMap(_.asString).map(raw => Some(raw.trim).filter(_.nonEmpty))
    idOpt match
      case None => IO.pure(Left(ToolError("edit requires id")))
      case Some(id) if contentOpt.isEmpty && titleOpt.isEmpty && detailOpt.isEmpty =>
        IO.pure(
          Left(
            ToolError("edit requires at least one field to change: content (new text), name (short title) or detail.")
          )
        )
      case Some(id) =>
        val now = System.currentTimeMillis()
        sr.eventTaskStore
          .updateById(id) { cur =>
            val nextTitle =
              titleOpt.orElse(contentOpt.map(_.linesIterator.nextOption().getOrElse("").take(48))).getOrElse(cur.title)
            cur.copy(
              title = if nextTitle.trim.nonEmpty then nextTitle else cur.title,
              content = contentOpt.getOrElse(cur.content),
              detail = detailOpt.getOrElse(cur.detail),
              updatedAt = now,
              revision = cur.revision + 1
            )
          }
          .flatMap {
            case None =>
              IO.pure(Left(ToolError(s"Event task $id vanished mid-flight; retry after action=list.")))
            case Some(updated) =>
              sr.eventTaskService.traverse_(_.notifyTaskChange()) *>
                ctx.wsSend
                  .traverse_(send => send(Json.obj("type" -> "eventTaskUpdated".asJson, "task" -> updated.asJson))) *>
                IO.pure(Right(s"Updated event task ${updated.id} — ${updated.title}"))
          }

  // ---------------------------------------------------------------------------
  // triggerAt parsing: epoch-ms integer, ISO 8601, or natural language
  // ---------------------------------------------------------------------------

  /** Parse the triggerAt JSON value into epoch milliseconds. Pure & testable. */
  def parseTriggerAt(input: Option[Json], now: Long, zone: ZoneId): Either[String, Long] =
    input match
      case None =>
        Left("triggerAt is required: epoch-ms integer, ISO 8601 string, or natural-language time string.")
      case Some(json) =>
        json.asNumber.flatMap(_.toLong) match
          case Some(ms) => Right(ms)
          case None =>
            json.asString match
              case None =>
                Left(
                  s"triggerAt must be an epoch-ms integer or a time string, got JSON ${json.getClass.getSimpleName}."
                )
              case Some(raw) => parseTimeString(raw, now, zone)

  private def parseTimeString(raw: String, now: Long, zone: ZoneId): Either[String, Long] =
    val s = raw.trim.replaceAll("\\s+", " ")
    if s.isEmpty then Left("triggerAt string is empty.")
    // epoch-ms passed as a string ("1755298800000")
    else if s.matches("\\d{13}") then Right(s.toLong)
    else
      val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
      tryIso(s, zone)
        .orElse(tryWeekday(s, nowZdt))
        .orElse(tryTimeOfDay(s, nowZdt))
        .orElse(tryAmpm(s, nowZdt))
        .orElse(tryTomorrow(s, nowZdt))
        .orElse(tryChinese(s, nowZdt))
        .orElse(tryRelative(s, now)) match
        case Some(ms) => Right(ms)
        case None =>
          Left(
            s"Cannot parse triggerAt: \"$raw\". Use epoch ms, ISO 8601 (e.g. 2026-08-16T21:00:00+08:00), " +
              s"or natural language (\"tomorrow at 21:00\", \"in 2 hours\", \"21:30\", \"7pm\", " +
              s"\"friday 21:00\", \"周一\", \"明天下午3点\"). " +
              // 时间串单源（时间感知修复批 2026-11-05）：与每回合时间锚同源同格式。
              s"${TimeAnchor.line(TimeAnchor.at(now, zone))}"
          )
      end match

    end if

  end parseTimeString

  /** ISO 8601 with offset/Z, ISO local (T or space separated), or bare date. */
  private def tryIso(s: String, zone: ZoneId): Option[Long] =
    scala.util
      .Try(OffsetDateTime.parse(s))
      .toOption
      .map(_.toInstant.toEpochMilli)
      .orElse(scala.util.Try(LocalDateTime.parse(s)).toOption.map(_.atZone(zone).toInstant.toEpochMilli))
      .orElse(
        scala.util
          .Try(LocalDateTime.parse(s, SpaceDateTimeFormatter))
          .toOption
          .map(_.atZone(zone).toInstant.toEpochMilli)
      )
      .orElse(scala.util.Try(LocalDate.parse(s)).toOption.map(_.atStartOfDay(zone).toInstant.toEpochMilli))

  private val SpaceDateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm[:ss]")

  /** "21:30" / "at 21:30" / "9:05:30" — today, or tomorrow when already past. */
  private val TimeOfDayRegex = """(?:at )?(\d{1,2}):(\d{2})(?::(\d{2}))?""".r

  private def tryTimeOfDay(s: String, nowZdt: ZonedDateTime): Option[Long] =
    s match
      case TimeOfDayRegex(h, m, sec) =>
        val (hh, mm, ss) = (h.toInt, m.toInt, Option(sec).map(_.toInt).getOrElse(0))
        if hh <= 23 && mm <= 59 && ss <= 59 then
          var t = nowZdt.toLocalDate.atTime(hh, mm, ss).atZone(nowZdt.getZone)
          if !t.toInstant.isAfter(nowZdt.toInstant) then t = t.plusDays(1)
          Some(t.toInstant.toEpochMilli)
        else None
      case _ => None

  // ------------------------------------------------------------------
  // ④自然语言解析增强（2026-10-24 主动性批）：am/pm、星期（中英）、
  // 中文日期时段（「明天下午3点」）。作者日常口语形态，解析面加宽。
  // ------------------------------------------------------------------

  private val AmpmRegex = """(?i)^(?:at )?(\d{1,2})(?::(\d{2}))?\s*(am|pm)$""".r

  /** am/pm 换算 24h（12am=0, 12pm=12）；None = 值非法。 */
  private def ampmTo24(hh: Int, ap: String): Option[Int] =
    ap.toLowerCase match
      case "am" => Some(if hh == 12 then 0 else hh)
      case "pm" => Some(if hh == 12 then 12 else hh + 12)
      case _ => None

  private def atDate(hh: Int, mm: Int, date: java.time.LocalDate, zone: ZoneId): Option[Long] =
    if hh <= 23 && mm <= 59 then Some(date.atTime(hh, mm).atZone(zone).toInstant.toEpochMilli)
    else None

  /** "7pm" / "7:30 pm" / "noon" / "midnight" — today, or tomorrow when already past. */
  private def tryAmpm(s: String, nowZdt: ZonedDateTime): Option[Long] =
    val lower = s.trim.toLowerCase
    val parsed: Option[(Int, Int)] = lower match
      case "noon" => Some((12, 0))
      case "midnight" => Some((0, 0))
      case _ =>
        lower match
          case AmpmRegex(h, m, ap) =>
            ampmTo24(h.toInt, ap).map(h24 => (h24, Option(m).map(_.toInt).getOrElse(0)))
          case _ => None
    parsed.flatMap { case (hh, mm) =>
      var t = nowZdt.toLocalDate.atTime(hh, mm).atZone(nowZdt.getZone)
      if !t.toInstant.isAfter(nowZdt.toInstant) then t = t.plusDays(1)
      Some(t.toInstant.toEpochMilli)
    }

  end tryAmpm

  /** 星期 token → ISO day-of-week（周一=1 … 周日=7）。 */
  private val WeekdayNames: Map[String, Int] =
    val en = Map(
      "monday" -> 1,
      "mon" -> 1,
      "tuesday" -> 2,
      "tues" -> 2,
      "tue" -> 2,
      "wednesday" -> 3,
      "wed" -> 3,
      "thursday" -> 4,
      "thurs" -> 4,
      "thur" -> 4,
      "thu" -> 4,
      "friday" -> 5,
      "fri" -> 5,
      "saturday" -> 6,
      "sat" -> 6,
      "sunday" -> 7,
      "sun" -> 7
    )
    val zhPrefixes = List("周", "星期", "週")
    val zhNums = Map("一" -> 1, "二" -> 2, "三" -> 3, "四" -> 4, "五" -> 5, "六" -> 6, "日" -> 7, "天" -> 7)
    en ++ zhPrefixes.flatMap(p => zhNums.map { case (n, v) => s"$p$n" -> v })

  end WeekdayNames

  /** "monday" / "friday 21:00" / "next monday 7pm" / "周一 21:30" / "周日下午3点". */
  private val WeekdayRegex =
    """(?i)^(?:next\s+)?([a-z]{3,9}|周[一二三四五六日天]|星期[一二三四五六日天]|週[一二三四五六日天])(?:[\s　]+(?:at\s+)?(.+))?$""".r

  /** 下一个严格未来的该星期几（今天=该日 ⇒ +7 天，不回今天）。 */
  private def tryWeekday(raw: String, nowZdt: ZonedDateTime): Option[Long] =
    raw.trim match
      case WeekdayRegex(tok, tail) =>
        WeekdayNames.get(tok.toLowerCase).flatMap { wd =>
          val daysAhead =
            val d = (wd - nowZdt.getDayOfWeek.getValue + 7) % 7
            if d == 0 then 7 else d
          val date = nowZdt.toLocalDate.plusDays(daysAhead)
          Option(tail).map(_.trim).filter(_.nonEmpty) match
            case None => atDate(9, 0, date, nowZdt.getZone) // 裸星期 = 默认 09:00
            case Some(timeStr) => parseLooseTime(timeStr, date, nowZdt.getZone)
        }
      case _ => None

  /**
   * 时间尾巴："21:00" / "at 9:30" / "7pm" / "noon" / "下午3点" / "晚上11点半"
   * （日期已由星期/中文日期词定死）。
   */
  private def parseLooseTime(timeStr: String, date: java.time.LocalDate, zone: ZoneId): Option[Long] =
    chineseTail(timeStr) match
      case Some((hh, mm, extraDays)) => atDate(hh, mm, date.plusDays(extraDays), zone)
      case None =>
        val lower = timeStr.trim.toLowerCase
        lower match
          case TimeOfDayRegex(h, m, sec) =>
            val ss = Option(sec).map(_.toInt).getOrElse(0)
            if ss <= 59 then atDate(h.toInt, m.toInt, date, zone) else None
          case AmpmRegex(h, m, ap) =>
            ampmTo24(h.toInt, ap).flatMap(hh => atDate(hh, Option(m).map(_.toInt).getOrElse(0), date, zone))
          case "noon" => atDate(12, 0, date, zone)
          case "midnight" => atDate(0, 0, date, zone)
          case _ => None

  /**
   * 中文时段尾巴 → (24h 时, 分, 顺延天数)：「下午3点」→(15,0,0)、「晚上11点半」→(23,30,0)、
   * 「晚上12点」→(0,0,1)（次日零点）。None = 形态不匹配。
   */
  private def chineseTail(s: String): Option[(Int, Int, Int)] =
    s.trim match
      case ChineseTailRegex(period, hStr, mStr, half) =>
        val (h24, extraDays) = mapChineseHour(Option(period), hStr.toInt)
        Some((h24, if half != null then 30 else Option(mStr).map(_.toInt).getOrElse(0), extraDays))
      case _ => None

  /** 时段词交替（整句/尾巴两个 regex 共用；「晚」兜底单字）。 */
  private val PeriodAlt = "凌晨|清晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|晚"

  /**
   * 「(今天|明天|后天|後天|大后天)?(时段词)?H[点时:：](M分?|半)?」（组间容忍半/全角空格，
   * 连写「明天下午3点」与带空格「明天 下午3点」两形态共用此式）。五个捕获组：
   * day, period, hour, minute, half —— 组数必须与 tryChinese 的 unapplySeq 绑定严格一致：
   * 少一组 ⇒ 整个 case 永不匹配、全部中文形态 Left（2026-10-25 判红回喂：
   * 4 组对 5 绑定 ⇒「明天下午3点」Cannot parse）。
   */
  private val ChineseDtRegex =
    ("""^(今天|明天|后天|後天|大后天)?[\s　]*(""" + PeriodAlt + """)?[\s　]*(\d{1,2})[点时:：][\s　]*(?:(\d{1,2})分?|(半))?$""").r

  /**
   * 中文时段+时刻尾巴：「(时段词)?H[点时:：](M分?|半)?」（四组：period, hour, minute, half）——
   * 星期尾巴（「周日下午3点」）与整句中文形态共用。
   */
  private val ChineseTailRegex =
    ("""^(""" + PeriodAlt + """)?[\s　]*(\d{1,2})[点时:：][\s　]*(?:(\d{1,2})分?|(半))?$""").r

  /** 时段词 → (24h 时, 额外天数)（「晚上12点」= 次日零点）。 */
  private def mapChineseHour(period: Option[String], h: Int): (Int, Int) =
    period match
      case Some(p) =>
        p match
          case "凌晨" | "清晨" | "早上" | "早晨" | "上午" => (if h == 12 then 0 else h, 0)
          case "中午" => (if h >= 1 && h <= 5 then h + 12 else h, 0)
          case "下午" => (if h < 12 then h + 12 else h, 0)
          case "傍晚" | "晚上" | "夜里" | "晚" =>
            if h == 12 then (0, 1) else if h < 12 then (h + 12, 0) else (h, 0)
          case _ => (h, 0)
      case None => (h, 0)

  private def tryChinese(s: String, nowZdt: ZonedDateTime): Option[Long] =
    s.trim match
      case ChineseDtRegex(day, period, hStr, mStr, half) =>
        val h = hStr.toInt
        val mm = half match
          case "半" => 30
          case _ => Option(mStr).map(_.toInt).getOrElse(0)
        val dayOffset = Option(day)
          .map {
            case "明天" => 1
            case "后天" | "後天" => 2
            case "大后天" => 3
            case _ => 0
          }
          .getOrElse(0)
        val (h24, extraDays) = mapChineseHour(Option(period), h)
        val date = nowZdt.toLocalDate.plusDays(dayOffset + extraDays)
        atDate(h24, mm, date, nowZdt.getZone).map { ms =>
          // 今天/无日子词且已过 ⇒ 顺延一天（与裸 "HH:mm"/"H点" 同规，spec 钉死：
          // 「今天 9点」在 10:00 ⇒ 明晨 9:00）；明天/后天/大后天是绝对日，不滚；
          // 「晚上12点」自带 extraDays（次零点）恒在未来。
          val absolute = (day != null && day != "今天") || extraDays > 0
          if !absolute && ms <= nowZdt.toInstant.toEpochMilli then ms + 86_400_000L else ms
        }
      case _ => None

  /** "tomorrow" (defaults 09:00), "tomorrow 21:00", "tomorrow at 21:00". */
  private val TomorrowRegex = """tomorrow(?: (?:at )?(\d{1,2}):(\d{2})(?::(\d{2}))?)?""".r

  private def tryTomorrow(s: String, nowZdt: ZonedDateTime): Option[Long] =
    s.toLowerCase match
      case TomorrowRegex(h, m, sec) =>
        val (hh, mm, ss) = (
          Option(h).map(_.toInt).getOrElse(9),
          Option(m).map(_.toInt).getOrElse(0),
          Option(sec).map(_.toInt).getOrElse(0)
        )
        if hh <= 23 && mm <= 59 && ss <= 59 then
          val t = nowZdt.toLocalDate.plusDays(1).atTime(hh, mm, ss).atZone(nowZdt.getZone)
          Some(t.toInstant.toEpochMilli)
        else None
      case _ => None

  /** "in 30 minutes" / "in 2 hours" / "in 1 day" / "in 90m" (optionally "from now"). */
  private val InRegex = """(?i)in (\d+)\s*(minutes?|mins?|m|hours?|hrs?|h|days?|d)(?: from now)?""".r

  private def tryRelative(s: String, now: Long): Option[Long] =
    s match
      case InRegex(n, unit) =>
        val count = n.toLong
        val millis = unit.toLowerCase.take(1) match
          case "m" => count * 60_000L
          case "h" => count * 3_600_000L
          case "d" => count * 86_400_000L
        Some(now + millis)
      case _ => None

  private def formatTime(epochMs: Long): String =
    // 格式单源（时间感知修复批 2026-11-05）：本工具不再自带 `ofPattern`，
    // 行内时刻一律走 [[nebflow.shared.TimeAnchor.compact]]（与每回合时间锚同源）。
    TimeAnchor.compact(epochMs)

end ScheduleTool
