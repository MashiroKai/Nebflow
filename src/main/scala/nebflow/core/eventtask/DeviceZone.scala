package nebflow.core.eventtask

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Codec, Json}

import java.time.ZoneId
import java.util.UUID

final case class DeviceZoneReport(deviceId: String, zoneId: String, reportedAt: Long, frameSource: String)

class DeviceZoneReports(root: os.Path):
  private val path = root / "device-zone-reports.json"
  private val lock = new Object
  private given Codec[DeviceZoneReport] = io.circe.generic.semiauto.deriveCodec

  private def readReports(): List[DeviceZoneReport] =
    if !os.exists(path) then Nil
    else io.circe.parser.decode[List[DeviceZoneReport]](os.read(path)).fold(throw _, identity)

  def recordIdentify(frame: Json, authenticated: Boolean, now: Long): IO[Unit] =
    val id = frame.hcursor.get[String]("clientId").toOption.map(_.trim).filter(s => s.nonEmpty && s.length <= 128)
    val zone = DeviceZone.deviceZoneFromFrame(frame)
    if !authenticated || !frame.hcursor
        .get[String]("type")
        .toOption
        .contains("takeoverIdentify") || id.isEmpty || zone.isEmpty
    then IO.unit
    else
      IO.blocking {
        lock.synchronized {
          os.makeDir.all(root)
          val deviceId = s"browser:${id.get}"
          val previous = readReports()
          val report = DeviceZoneReport(deviceId, zone.get, now, "takeoverIdentify")
          val updated = previous.find(_.deviceId == deviceId) match
            case Some(old) if old.reportedAt > now => previous
            case _ => previous.filterNot(_.deviceId == deviceId) :+ report
          val temp = root / s".device-zone-${UUID.randomUUID()}"
          os.write(temp, updated.asJson.noSpaces)
          os.move.over(temp, path, replaceExisting = true, atomicMove = true)
        }
      }

  def latest: IO[Option[DeviceZoneReport]] =
    IO.blocking {
      lock.synchronized {
        readReports().sortBy(r => (-r.reportedAt, r.deviceId)).headOption
      }
    }

object DeviceZone:

  def deviceZone(value: Option[String]): Option[String] =
    value.filter(ZoneId.getAvailableZoneIds.contains)

  def mergedDeviceZone(zones: List[Option[String]]): Option[String] =
    zones match
      case Some(first) :: rest if deviceZone(Some(first)).isDefined && rest.forall(_.contains(first)) => Some(first)
      case _ => None

  def deviceZoneFromFrame(frame: Json): Option[String] =
    val cursor = frame.hcursor
    val raw = cursor
      .downField("timeZone")
      .as[String]
      .toOption
      .orElse(
        cursor.downField("device").downField("timeZone").as[String].toOption
      )
    deviceZone(raw)

  def requireCreationZone(explicit: Option[String], device: Option[String]): Either[String, String] =
    explicit match
      case Some(zone) => deviceZone(Some(zone)).toRight("Please clarify a valid IANA time zone")
      case None => deviceZone(device).toRight("Please clarify the creation time zone")
