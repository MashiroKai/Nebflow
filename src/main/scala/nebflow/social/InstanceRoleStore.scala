package nebflow.social

import io.circe.*
import io.circe.parser.parse
import io.circe.syntax.*
import nebflow.core.AtomicJson
import nebflow.neblink.core.DeviceIdentity
import nebflow.shared.{NebflowLogger, PathUtil}

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Explicit, owner-managed, device-bound instance role authority.
 *
 *   - Unregistered (no `instance-role.json` on disk) ⇒ legacy `Standalone`
 *     compatibility (social channels allowed when `enabled && verified`).
 *   - Registered `standalone` | `primary` (with matching local device identity)
 *     ⇒ social channels allowed.
 *   - Registered `follower` | `migrating` ⇒ social channels closed (no
 *     registration, no inbound, no outbound; user config/secrets/history stay
 *     intact).
 *   - Fail-closed on any ambiguity: unreadable/corrupt file, invalid role
 *     string, missing/unmatched `deviceId`, missing binding evidence (a
 *     registered record without `machineFingerprintHash`, or a local machine
 *     whose fingerprint is unreadable), or mismatched machine fingerprint all
 *     refuse social channels and NEVER fall back to `standalone`.
 *
 *   (#3408 role-by-owner ruling) A role record that only binds `deviceId`
 *   without machine-fingerprint evidence is NOT a verified binding: a copied
 *   `device.json` + `instance-role.json` pair used to pass on the deviceId
 *   alone. Resolution now treats missing fingerprint evidence on either side
 *   (record or local machine) as `device_mismatch`. The only writer
 *   (`setRole`) refuses to mint a hash-less record, so hash-less records can
 *   only come from hand edits — and they fail closed. Truly unregistered
 *   instances (no `instance-role.json` at all) keep the legacy standalone
 *   compatibility unchanged.
 */
object InstanceRoleStore:

  private val logger = NebflowLogger.forName("nebflow.social.role")

  val FileName = "instance-role.json"
  val CurrentVersion = 1

  enum InstanceRole(val wireName: String, val allowsSocialChannels: Boolean):
    case Standalone extends InstanceRole("standalone", true)
    case Primary extends InstanceRole("primary", true)
    case Follower extends InstanceRole("follower", false)
    case Migrating extends InstanceRole("migrating", false)

  object InstanceRole:
    def fromWire(raw: String): Option[InstanceRole] =
      raw.trim.toLowerCase match
        case "standalone" => Some(Standalone)
        case "primary"    => Some(Primary)
        case "follower"   => Some(Follower)
        case "migrating"  => Some(Migrating)
        case _            => None

  case class DeviceBinding(
    deviceId: String,
    machineFingerprintHash: Option[String]
  )

  case class RoleRecord(
    version: Int,
    role: InstanceRole,
    deviceId: String,
    machineFingerprintHash: Option[String],
    updatedAt: Long,
    updatedBy: String
  )

  enum RoleResolution:
    case Unregistered
    case Registered(record: RoleRecord)
    case DeviceMismatch(reason: String, recordedRole: Option[InstanceRole])
    case Invalid(reason: String)

    def socialChannelsAllowed: Boolean = this match
      case Unregistered       => true
      case Registered(record) => record.role.allowsSocialChannels
      case DeviceMismatch(_, _) => false
      case Invalid(_)         => false

    def effectiveRole: Option[InstanceRole] = this match
      case Unregistered       => Some(InstanceRole.Standalone)
      case Registered(record) => Some(record.role)
      case DeviceMismatch(_, _) => None
      case Invalid(_)         => None

    def statusWire: String = this match
      case Unregistered         => "unregistered"
      case Registered(_)        => "registered"
      case DeviceMismatch(_, _) => "device_mismatch"
      case Invalid(_)           => "invalid"

    def reasonOpt: Option[String] = this match
      case Unregistered              => None
      case Registered(r) if r.role.allowsSocialChannels => None
      case Registered(r)             => Some(s"instance role '${r.role.wireName}' closes social channels")
      case DeviceMismatch(reason, _) => Some(reason)
      case Invalid(reason)           => Some(reason)

  def rolePath(root: os.Path): os.Path = root / FileName

  private[social] def sha256Hex(raw: String): String =
    val md = MessageDigest.getInstance("SHA-256")
    val bytes = md.digest(raw.getBytes(StandardCharsets.UTF_8))
    bytes.map(b => f"${b & 0xff}%02x").mkString

  /**
   * Read-only local device binding from `root / "device.json"` plus the live
   * machine fingerprint. Never mints a new identity on read.
   */
  def defaultReadBinding(root: os.Path): Either[String, DeviceBinding] =
    val devPath = root / "device.json"
    if !os.exists(devPath) then
      Left(s"missing device.json at $devPath")
    else
      try
        io.circe.parser.decode[DeviceIdentity](os.read(devPath)) match
          case Left(err) =>
            Left(s"corrupt device.json: ${err.getMessage}")
          case Right(id) if id.deviceId.trim.isEmpty =>
            Left("device.json has empty deviceId")
          case Right(id) =>
            val fpHash = DeviceIdentity.machineFingerprint().map(_.trim).filter(_.nonEmpty).map(sha256Hex)
            Right(DeviceBinding(id.deviceId.trim, fpHash))
      catch
        case e: Exception =>
          Left(s"unreadable device.json: ${e.getMessage}")

  /**
   * Write-time local device binding: reads `root / "device.json"`, or when
   * `root == PathUtil.dataRoot` and `device.json` does not exist yet, delegates
   * to `DeviceIdentity.loadOrCreate` so the first explicit role registration on a
   * fresh identifiable root binds to the minted persistent device identity.
   */
  def defaultEnsureBinding(root: os.Path): Either[String, DeviceBinding] =
    defaultReadBinding(root) match
      case right @ Right(_) => right
      case Left(_) if root == PathUtil.dataRoot =>
        try
          import cats.effect.unsafe.implicits.global
          val id = DeviceIdentity.loadOrCreate.unsafeRunSync()
          val fpHash = DeviceIdentity.machineFingerprint().map(_.trim).filter(_.nonEmpty).map(sha256Hex)
          Right(DeviceBinding(id.deviceId.trim, fpHash))
        catch
          case e: Exception =>
            Left(s"cannot resolve local device identity: ${e.getMessage}")
      case left => left

  def resolve(
    root: os.Path,
    readBinding: os.Path => Either[String, DeviceBinding] = defaultReadBinding
  ): RoleResolution =
    val p = rolePath(root)
    if !Files.exists(p.toNIO) then RoleResolution.Unregistered
    else
      val rawEither =
        try Right(os.read(p))
        catch case e: Exception => Left(s"unreadable $FileName: ${e.getMessage}")
      rawEither.flatMap(s => parse(s).left.map(err => s"corrupt $FileName: ${err.message}")) match
        case Left(err) =>
          RoleResolution.Invalid(err)
        case Right(json) =>
          val c = json.hcursor
          val versionOpt = c.downField("version").as[Int].toOption
          val roleStrOpt = c.downField("role").as[String].toOption.map(_.trim).filter(_.nonEmpty)
          val roleOpt = roleStrOpt.flatMap(InstanceRole.fromWire)
          val deviceIdOpt = c.downField("deviceId").as[String].toOption.map(_.trim).filter(_.nonEmpty)
          val fpHashOpt = c.downField("machineFingerprintHash").as[String].toOption.map(_.trim).filter(_.nonEmpty)
          val updatedAt = c.downField("updatedAt").as[Long].getOrElse(0L)
          val updatedBy = c.downField("updatedBy").as[String].getOrElse("")
          (versionOpt, roleOpt, deviceIdOpt) match
            case (Some(v), Some(role), Some(recordedDevId)) if v == CurrentVersion =>
              readBinding(root) match
                case Left(err) =>
                  RoleResolution.DeviceMismatch(s"local device identity unavailable: $err", Some(role))
                case Right(local) if local.deviceId != recordedDevId =>
                  RoleResolution.DeviceMismatch(
                    s"deviceId mismatch (role bound to ${recordedDevId.take(8)}..., local is ${local.deviceId.take(8)}...)",
                    Some(role)
                  )
                case Right(local) =>
                  // (#3408 fail-closed binding evidence) Both sides must carry
                  // the fingerprint for the binding to be verified: a record
                  // without the hash, or a machine whose fingerprint is
                  // unreadable, can no longer pass on the deviceId alone.
                  val fpVerdict: Option[String] = (fpHashOpt, local.machineFingerprintHash) match
                    case (None, _) =>
                      Some(
                        s"$FileName carries no machineFingerprintHash binding evidence (fail-closed; re-register the role on this machine)"
                      )
                    case (Some(_), None) =>
                      Some("local machine fingerprint unavailable: role binding cannot be verified")
                    case (Some(expected), Some(actual)) if expected != actual =>
                      Some("machine fingerprint mismatch (copied role record)")
                    case _ => None
                  fpVerdict match
                    case Some(reason) => RoleResolution.DeviceMismatch(reason, Some(role))
                    case None =>
                      RoleResolution.Registered(
                        RoleRecord(
                          version = v,
                          role = role,
                          deviceId = recordedDevId,
                          machineFingerprintHash = fpHashOpt,
                          updatedAt = updatedAt,
                          updatedBy = updatedBy
                        )
                      )
            case (Some(v), _, _) if v != CurrentVersion =>
              RoleResolution.Invalid(s"unsupported $FileName version: $v")
            case (_, None, _) =>
              RoleResolution.Invalid(s"invalid or missing role in $FileName: ${roleStrOpt.getOrElse("<missing>")}")
            case (_, _, None) =>
              RoleResolution.Invalid(s"missing deviceId in $FileName")
            case _ =>
              RoleResolution.Invalid(s"malformed $FileName")

  def allowsSocialChannels(
    root: os.Path,
    readBinding: os.Path => Either[String, DeviceBinding] = defaultReadBinding
  ): Boolean =
    resolve(root, readBinding).socialChannelsAllowed

  def setRole(
    root: os.Path,
    role: InstanceRole,
    updatedBy: String = "owner-api",
    ensureBinding: os.Path => Either[String, DeviceBinding] = defaultEnsureBinding
  ): Either[String, RoleRecord] =
    ensureBinding(root).flatMap { binding =>
      if binding.deviceId.trim.isEmpty then Left("empty local deviceId")
      else
        binding.machineFingerprintHash match
          // (#3408 fail-closed binding evidence) Resolve refuses hash-less
          // records, so the single writer must never mint one: writing a
          // record without machine-binding evidence would silently turn a
          // working instance into a permanently device_mismatch one on the
          // next resolve. Machines where the fingerprint is unreadable keep
          // the legacy path (no role file ⇒ unregistered standalone).
          case None =>
            Left(
              "cannot read the local machine fingerprint: role registration requires machine-binding evidence (fail-closed)"
            )
          case Some(fpHash) =>
            val now = System.currentTimeMillis() / 1000L
            val record = RoleRecord(
              version = CurrentVersion,
              role = role,
              deviceId = binding.deviceId.trim,
              machineFingerprintHash = Some(fpHash),
              updatedAt = now,
              updatedBy = updatedBy
            )
            val obj = JsonObject.fromIterable(
              List(
                "version" -> record.version.asJson,
                "role" -> record.role.wireName.asJson,
                "deviceId" -> record.deviceId.asJson,
                "machineFingerprintHash" -> fpHash.asJson,
                "updatedAt" -> record.updatedAt.asJson,
                "updatedBy" -> record.updatedBy.asJson
              )
            )
            val p = rolePath(root)
            try
              Files.createDirectories(p.toNIO.getParent)
              AtomicJson.writeSyncRestricted(p, Json.fromJsonObject(obj).noSpaces)
              logger.infoSync(
                s"instance-role: set role=${role.wireName} device=${record.deviceId.take(8)}... by=$updatedBy"
              )
              Right(record)
            catch
              case e: Exception =>
                Left(s"failed to write $FileName: ${e.getMessage}")
    }

  def statusJson(
    root: os.Path,
    readBinding: os.Path => Either[String, DeviceBinding] = defaultReadBinding
  ): Json =
    val res = resolve(root, readBinding)
    val base = List(
      "status" -> res.statusWire.asJson,
      "role" -> res.effectiveRole.map(_.wireName).asJson,
      "socialChannelsAllowed" -> res.socialChannelsAllowed.asJson,
      "reason" -> res.reasonOpt.asJson
    )
    val extra = res match
      case RoleResolution.Registered(r) =>
        List(
          "deviceId" -> r.deviceId.asJson,
          "updatedAt" -> r.updatedAt.asJson,
          "updatedBy" -> r.updatedBy.asJson
        )
      case RoleResolution.DeviceMismatch(_, recordedRole) =>
        List("recordedRole" -> recordedRole.map(_.wireName).asJson)
      case _ => Nil
    Json.fromFields(base ++ extra)

end InstanceRoleStore
