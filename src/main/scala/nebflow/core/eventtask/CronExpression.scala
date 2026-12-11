package nebflow.core.eventtask

import java.time.temporal.ChronoUnit
import java.time.{Instant, ZoneId, ZonedDateTime}

final case class CronField(allowed: Set[Int], isWildcard: Boolean):
  def matches(v: Int): Boolean = allowed.contains(v)

final case class CronExpression(
  raw: String,
  minute: CronField,
  hour: CronField,
  dayOfMonth: CronField,
  month: CronField,
  dayOfWeek: CronField
):

  private def matchesDay(dt: ZonedDateTime): Boolean =
    val domMatch = dayOfMonth.matches(dt.getDayOfMonth)
    val dowVal = dt.getDayOfWeek.getValue % 7 // 0=Sunday, 1=Monday .. 6=Saturday
    val dowMatch = dayOfWeek.matches(dowVal)
    if !dayOfMonth.isWildcard && !dayOfWeek.isWildcard then domMatch || dowMatch
    else domMatch && dowMatch

  def nextFireAfter(afterMs: Long, zone: ZoneId = ZoneId.systemDefault()): Option[Long] =
    val start = Instant.ofEpochMilli(afterMs).atZone(zone).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
    val limit = start.plusYears(4)
    @scala.annotation.tailrec
    def loop(dt: ZonedDateTime): Option[Long] =
      if !dt.isBefore(limit) then None
      else if !month.matches(dt.getMonthValue) then loop(dt.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0))
      else if !matchesDay(dt) then loop(dt.plusDays(1).withHour(0).withMinute(0))
      else if !hour.matches(dt.getHour) then loop(dt.plusHours(1).withMinute(0))
      else if !minute.matches(dt.getMinute) then loop(dt.plusMinutes(1))
      else Some(dt.toInstant.toEpochMilli)
    loop(start)

  def nextNFires(afterMs: Long, n: Int, zone: ZoneId = ZoneId.systemDefault()): List[Long] =
    if n <= 0 then Nil
    else
      val buf = scala.collection.mutable.ListBuffer.empty[Long]
      var cursor = afterMs
      var remaining = n
      var continue = true
      while remaining > 0 && continue do
        nextFireAfter(cursor, zone) match
          case Some(next) =>
            buf += next
            cursor = next
            remaining -= 1
          case None =>
            continue = false
      buf.toList
end CronExpression

object CronExpression:

  def parse(expr: String): Either[String, CronExpression] =
    val trimmed = expr.trim
    if trimmed.isEmpty then Left("Cron expression must not be empty")
    else
      val parts = trimmed.split("\\s+")
      if parts.length != 5 then
        Left(s"Cron expression must have exactly 5 fields (minute hour dom month dow), got ${parts.length}")
      else
        for
          min <- parseField(parts(0), 0, 59, "minute", normalizeDow = false)
          hr <- parseField(parts(1), 0, 23, "hour", normalizeDow = false)
          dom <- parseField(parts(2), 1, 31, "dayOfMonth", normalizeDow = false)
          mon <- parseField(parts(3), 1, 12, "month", normalizeDow = false)
          dow <- parseField(parts(4), 0, 7, "dayOfWeek", normalizeDow = true)
        yield CronExpression(trimmed, min, hr, dom, mon, dow)

  private def parseField(
    token: String,
    min: Int,
    max: Int,
    name: String,
    normalizeDow: Boolean
  ): Either[String, CronField] =
    if token.isEmpty then Left(s"Empty $name field")
    else if token == "*" then
      Right(CronField((min to max).map(v => if normalizeDow && v == 7 then 0 else v).toSet, true))
    else
      val segments = token.split(",", -1).toList
      if segments.exists(_.isEmpty) then Left(s"Invalid list syntax in $name: '$token'")
      else
        segments
          .foldLeft[Either[String, Set[Int]]](Right(Set.empty)) { (accOrErr, seg) =>
            accOrErr.flatMap { acc =>
              parseSegment(seg, min, max, name, normalizeDow).map(acc ++ _)
            }
          }
          .map(vals => CronField(vals, isWildcard = false))

  private def parseSegment(
    seg: String,
    min: Int,
    max: Int,
    name: String,
    normalizeDow: Boolean
  ): Either[String, Set[Int]] =
    val slashParts = seg.split("/", -1)
    if slashParts.length > 2 then Left(s"Invalid step syntax in $name: '$seg'")
    else
      val stepOrErr =
        if slashParts.length == 2 then
          slashParts(1).toIntOption match
            case Some(s) if s >= 1 => Right(s)
            case _ => Left(s"Invalid step in $name: '${slashParts(1)}'")
        else Right(1)

      stepOrErr.flatMap { step =>
        val rangePart = slashParts(0)
        val rangeOrErr =
          if rangePart == "*" then Right((min, max))
          else if rangePart.contains("-") then
            val bounds = rangePart.split("-", -1)
            if bounds.length != 2 then Left(s"Invalid range in $name: '$rangePart'")
            else
              (bounds(0).toIntOption, bounds(1).toIntOption) match
                case (Some(a), Some(b)) if a >= min && b <= max && a <= b => Right((a, b))
                case _ => Left(s"Out-of-bounds range in $name: '$rangePart' (allowed $min..$max)")
          else
            rangePart.toIntOption match
              case Some(v) if v >= min && v <= max =>
                if slashParts.length == 2 then Right((v, max)) else Right((v, v))
              case _ => Left(s"Invalid value in $name: '$rangePart' (allowed $min..$max)")

        rangeOrErr.map { case (start, end) =>
          (start to end by step).map(v => if normalizeDow && v == 7 then 0 else v).toSet
        }
      }
end CronExpression
