package nebflow.core.tools

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import nebflow.core.*
import nebflow.shared.*
import nebflow.neblink.core.SenderBotIdentity

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * SendMessage tool — A2A 一期 agent 发消息能力（friends-messaging-arch §7.1
 * 冻结设计 + 方向补充 spec §2），附件腿批扩为**统一目标模型**
 * （方案候选 (a) + 新数裁定）：
 *
 *   - `to = <好友解析串>` 或 `friend:<…>`：以用户身份发给 NebLink 好友（收方看到的
 *     是好友本人，冻结语义）。**文本 + 附件**（4b 腿 A）：附件走服务端
 *     存储转发（E1 建会话 → E2 分块上传 → 随消息发 id 列表），下载由对端经**应用内
 *     鉴权路由**取字节。服务端能力**无自报字段** ⇒ 上传前做一次
 *     路由存在性探测（A-5 三态）：不支持 / 不可判 ⇒ **明确拒绝**并回执原因，
 *     附件既不上传也不静默丢弃（§5.1-C 静默不达是本条唯一禁形）。
 *   - `to = device:<deviceName|deviceId>`：发给**同账号**的另一台设备（G5：设备面
 *     「文本+附件」消息面既有，此处工具化）。字节走 Dropbox 分块通道（P2P 主腿 +
 *     relay 兜底、每块校验、整件双侧 sha256、断点续传；单件 ≤1,073,741,824 B（1024 MB
 *     = 1 GiB）、单条 ≤9 件，超限 fail-fast 回显实际值）；接收端 auto-accept，落对端 Downloads、
 *     面板可见。**不套**好友限速/权限档（U-2），带附件时落一条审计行
 *     （`RelayExecAudit` 同族）。
 *   - `to = local`：本机搬运显式分支（R3=3b）——把 `attachments` 复制进 `targetDir`
 *     （零网络、零传输闸；件数上限与设备腿同源）。
 *   - `to = group:<群名|群 id>`（补充卡 §6.1–§6.4）：
 *     **以用户身份**发给「用户是成员」的群会话（群成员看到的是用户本人；消息带
 *     agent 标识，由服务端 `origin` 列承载，**非**新列/新字段）。一期**纯文本**。
 *     群存在且未解散 + 成员闸**全在服务端**（本工具零复制）；三档权限 / 双层限速 /
 *     确认卡与好友支**共用同一配置面**（无新配置）。`origin="agent"` 的群写点在
 *     `FriendService.sendGroupAsAgent` **单点**（#290 v1.1 同款纪律）。
 *
 * 职责边界（零重复实现）：好友支只做「to 解析 + 参数校验 + 错误转写」，发送一律走
 * FriendService.sendAsAgent（auto/ask/off 三档权限、双层限速与超限自动降级 ask
 * 全部既有，choke point 唯一，spec §2.2）；设备支只做「设备解析 + 闸位转写」，
 * 字节一律走 DropboxService.sendLocalFiles（闸位/分块/校验/续传单点，本工具零
 * 传输实现）；群支只做「参数校验 + 群目标解析 + 错误转写」——群表取数走
 * FriendService.listGroups、发送走 FriendService.sendGroupAsAgent（档位/限速/确认链
 * 与 origin 写点全在那边，本工具零发送实现）。
 *
 * to 解析（好友支完整链）：**L0 备注** → L1 username 精确
 * （大小写不敏感，服务端唯一性口径一致）→ L2 昵称精确 → L3 昵称唯一前缀 →
 * **L4 邮箱 α**（前四级全未命中时走一次上游搜索回落，按命中卡 `userId` 精确回映射
 * 好友表）。多命中/零命中一律返回候选列表让模型自行纠错。解析 L0–L3 与候选文案的
 * **唯一实现点** = `nebflow.neblink.social.FriendRoster`——本工具
 * 只委托；L4 是数据面回落（见 `lookupFriendBySearch`）。
 *
 * 设备解析（自已退役的**跨设备文件搬运工具**原样迁入，能力并入本工具设备腿）：deviceId 精确 →
 * deviceName 精确 → deviceId 前缀 → deviceName 前缀 → deviceName 包含，唯一候选
 * 才成功；零命中/多命中一律列可用设备与逐条命中依据（**禁静默首命中**）。
 *
 * 接线：GatewayMain 启动时 FriendMessageTool.initialize(friendService)
 * （RemoteExecutor.initialize 同款单例模式）+ 本工具按次把**会话靶**挂进
 * fiber-local（`SendConfirm.locally`），装配缝实现 `SendConfirm.production`
 * 在本次调用内读它并发确认卡（接线段）。**确认链只覆盖好友支**
 * ——设备支/本机支零治理（不套好友档位，闸位=大小/件数 + 审计行）。
 * 授权（阶段 2d，设计 D.1-11）：机制固定唯一——仅 Root 的静态集
 * RootOrchestrationTools 携带（2c 起从声明制迁机制固定）；agent.json tools
 * 声明不再授能（buildAllowedToolSet 对 base 一律剥离本工具名，"*" 亦然——the
 * tool name IS the permission boundary）。
 * （本工具扩面后，**跨设备文件搬运工具**随后退役——其**已退役工具名**与
 * 迁移指引见 `AgentCore.RetiredToolGuides`（名单面照旧保留该名，本文件描述面不再点名）。）
 */
object FriendMessageTool extends Tool:

  private val TimeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
  private val MaxMessageLength = 4000

  // ============================================================
  // the friends-feature seal (single source of
  // the error word; specs cite this same value). The seal = the ONE
  // `features.friends` config key (`FriendsSeal`, startup latch): the device
  // leg stays; friend/group/local calls are refused BEFORE any resolution or
  // send work (fail-closed: nothing sent, nothing queued, zero silent
  // downgrade). The error deliberately does NOT echo the raw `to` value
  // (friend remarks/emails are private data — the same no-echo rule as the
  // resolution path's R3); it names the target KIND only.
  // ============================================================
  val ErrFriendsSealed: String = "FRIENDS_SEALED"

  private def sealedTargetMessage(targetKind: String): String =
    s"[$ErrFriendsSealed] The '$targetKind' target is sealed: the friends feature of this tool " +
      "(friend targets, group targets, and the local this-machine copy) is currently sealed by " +
      "configuration, so nothing was sent and nothing was queued. The device leg is unaffected — " +
      "use `device:<deviceName|deviceId>` to move text or files to another of the user's machines. " +
      "The friends feature is open by default — this instance was explicitly re-sealed via " +
      "\"features\": { \"friends\": false } in the config file; remove that key (or set it to true), " +
      "restart the instance, and the friend/group/local targets work again. Until then every " +
      "friend/group/local call returns this error."

  private def sealedKindLabel(kind: ToKind): String = kind match
    case ToKind.Bot(_) => "bot"
    case ToKind.Local => "local"
    case ToKind.Friend(_) => "friend"
    case ToKind.Group(_) => "group"
    case ToKind.Device(_) => "device"

  @volatile private var service: Option[FriendServicePort] = None

  /** Startup wiring (GatewayMain). No-op safe to call once. */
  def initialize(fs: FriendServicePort): Unit = service = Some(fs)

  val name = "SendMessage"

  // Two-state word table: both constants are built once; `description` /
  // `inputSchema` pick between them per latch read (the latch is a boot-time
  // constant, so the pick is stable within a process lifetime).
  def description: String =
    if FriendsSeal.isSealed then SealedDescription else FullDescription

  private val FullDescription =
    """Send a message or hand off a task on the user's behalf, or move files. Five target kinds are selected by the prefix of `to`:

## Scope (author ruling 2026-10-31)
SendMessage reaches resident Bots, NebLink friends, NebLink groups, and the user's own devices — NOTHING else. Messages and files FOR THE USER over a social channel (WeChat / Feishu and the other channel legs) NEVER go through SendMessage: send text as a normal reply, and deliver files by Popping them (the channel legs carry Popped files/images out to the user's WeChat/Feishu automatically). A user-facing channel message or file routed through SendMessage is a boundary violation — do not use this tool to reach the user.

1. A resident Bot (`bot:<name|botId>`) — hands off a task or sends a message to a configured Bot session (supports Bot ID, Bot sessionId, or Bot display name). Emits a unified Handoff receipt card; if multiple Bots match, returns a candidate list for user selection.
2. A NebLink friend (bare name, or `friend:<remark|username|email|displayName>`) — delivered as the user over established friend relationships; text and/or files. Files ride the server's attachment channel (create session → chunked upload with per-chunk checksum + whole-file SHA-256 → sent as attachment ids), and the receiver downloads them over an authenticated in-app route. Subject to permission tiers and rate limits, and (depending on configuration) a confirmation card. Before uploading, the client probes whether the server even has the attachment route (no capability self-report exists): unsupported or unverifiable ⇒ the send is refused outright with a readable reason — attachments are never dropped silently.
3. Another of the user's own devices (`device:<deviceName|deviceId>`) — **PURE TRANSPORT: files and text reach the peer MACHINE, and the peer's AGENT is NOT aware of either** (nothing is injected into the peer's agent session or its LLM context — the peer's agent cannot read it and will not act on it; only the machine and its user-facing device panel show it). Files are chunked+streamed over the Dropbox device channel (per-chunk checksum, whole-file SHA-256 both sides, resume), never enter the LLM context, and land in the peer's Downloads (auto-accept, visible in their device panel); the message text appears in the peer's device panel. This target kind is the face that carries file transfer (`attachments`) — including files moved to another machine. Not subject to the friend permission tiers/rate limits; size/count gated and audited. Requires an active peer roster — an unknown device fails with the available list (no silent fallback).
4. `local` — copy `attachments` into `targetDir` on this machine (no network, no message delivered).
5. A NebLink group (`group:<groupName|groupId>`) — delivered as the user into a group conversation the user is a member of; every member of that group sees it (the sender is never counted as a new message for themselves). Text only in phase 1. The group is resolved against the groups the user is a member of: the exact group id (`grp-…`), then the exact group name, then a unique group-name prefix; a name that matches several groups, or none, comes back as a candidate list rather than a silent guess. A group that does not exist, has been disbanded, or that the user is not a member of fails with a readable reason (the decision is the server's; the tool never reports a send that did not happen). Subject to the same permission tiers, rate limits, and (depending on configuration) the confirmation card as friend sends.

Target-kind prefixes are case-insensitive and MUST be one of `bot:`, `friend:`, `device:`, `group:`, or the literal word `local`; anything else — including an unknown word followed by a colon — is treated as a bare friend name (a friend's remark or username may legitimately contain a colon). Consequence of the `bot:` / `group:` prefixes: a friend whose bare remark/username literally begins with `bot:` or `group:` must be addressed with the explicit `friend:` prefix. (`local` has shadowed a friend of that name the same way since the beginning.)

## Parameters
- to (string, required): `bot:<name|botId>`, `friend:<remark|username|email|displayName>` (or a bare friend remark/username/email/displayName), `device:<deviceName|deviceId>`, `group:<groupName|groupId>`, or `local`.
- message (string, required): text/task detail sent to bot/friend/device/group targets, max 4000 characters, plain text. Ignored for `local`. May be EMPTY for a friend target **only when** `attachments` is non-empty (the server then generates the placeholder line the receiving client shows); bot and group targets always require non-empty text.
- taskTitle (string, optional): `bot:` only — short summary/title for the handoff card (defaults to the first line of `message`).
- contextRefs (array of string|object, optional): `bot:` only — supporting file paths or reference objects.
- attachments (array of string, optional): ABSOLUTE paths of files on this machine. Friend targets: max 9 files per message, each up to 1024 MB = 1 GiB (1,073,741,824 bytes) — the same authored limits as the device leg; the file is uploaded in 4 MiB chunks (per-chunk checksum, whole-file SHA-256) before the message is sent. If the server does not support attachments (or support cannot be verified) the whole send is refused with a readable reason and NOTHING is uploaded. Device targets: same limits, transfer over the device channel. `local`: required — these files are copied into `targetDir`.
- targetDir (string, optional): destination directory for `local` (created if missing). Device targets: optional — a request only, the receiver decides (it accepts only directories on its own allow-list; anything else is rejected with a structured code and nothing is written). Sent only after the peer confirms support; if the peer does not, the request stays off the wire and the files land in the peer's Downloads (the result says so).
- overwrite (boolean, optional, default false): `local` only — replace existing files in `targetDir`.

## Confirmation (ask tier, friend and group targets)
When the user's agent-messaging mode is `ask` (or the auto rate limit was hit), the friend or group send first raises a confirmation card in the chat, naming the recipient (a friend's label, or the group name). The message is sent ONLY after the user approves it on that card; a decline, a cancel, or a timeout (60s) sends nothing and comes back as an error saying so. Bot handoffs, device sends, and local copies are not gated by this tier. Wait for the tool result — do not assume anything went out."""

  /**
   * Sealed-state face: device leg only. The
   * friend/group/local kinds are named once, as SEALED, so a model that
   * remembers the wider face understands the refusal instead of retrying.
   * Written in full sentences with the same transport facts as the full face
   * (single behavior, two wordings).
   */
  private val SealedDescription =
    """Send a message (or move files) to another of the user's own devices. One target kind is available, selected by the prefix of `to`:

## Scope (author ruling 2026-10-31)
SendMessage is the NebLink messaging tool — even unsealed it reaches NebLink friends, groups, and devices ONLY. Messages and files FOR THE USER over a social channel (WeChat / Feishu) never go through SendMessage: reply normally for text and Pop the files (the channel legs carry them out automatically). Never use this tool to reach the user.

1. Another of the user's own devices (`device:<deviceName|deviceId>`) — **PURE TRANSPORT: files and text reach the peer MACHINE, and the peer's AGENT is NOT aware of either** (nothing is injected into the peer's agent session or its LLM context). Files are chunked+streamed over the Dropbox device channel (per-chunk checksum, whole-file SHA-256 both sides, resume), never enter the LLM context, and land in the peer's Downloads (auto-accept, visible in their device panel); the message text appears in the peer's device panel. Not subject to permission tiers/rate limits; size/count gated and audited. Requires an active peer roster — an unknown device fails with the available list (no silent fallback).

The friend, group, and local targets this tool formerly offered are currently SEALED by configuration: calling any of them is an explicit `FRIENDS_SEALED` error (nothing is sent, nothing is queued) — do not retry them; the device target above is the only available kind. `to` must carry the `device:` prefix; anything else (a bare name, the literal `local`, or a `friend:`/`group:` prefix) is refused with `FRIENDS_SEALED`.

## Parameters
- to (string, required): `device:<deviceName|deviceId>`.
- message (string, required): text shown in the peer's device panel, max 4000 characters, plain text; must be non-empty.
- attachments (array of string, optional): ABSOLUTE paths of files on this machine, transferred over the device channel — max 9 files, each up to 1024 MB = 1 GiB (1,073,741,824 bytes), chunked with per-chunk checksum + whole-file SHA-256 on both sides.
- targetDir (string, optional): a request only — the receiver decides (it accepts only directories on its own allow-list; anything else is rejected with a structured code and nothing is written). Sent only after the peer confirms support; if the peer does not, the request stays off the wire and the files land in the peer's Downloads (the result says so).

## Confirmation
Device sends are not gated by any confirmation tier. Wait for the tool result — do not assume anything went out."""

  def inputSchema: JsonObject =
    if FriendsSeal.isSealed then SealedSchema else FullSchema

  private val FullSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "to" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> """The target, selected by an explicit prefix (case-insensitive; anything else is a bare friend name). SendMessage = Bot / NebLink targets ONLY — user-facing channel messages/files (WeChat / Feishu) go through a normal reply / Pop, never this tool (author ruling 2026-10-31):
- `bot:<name|botId>` — a resident Bot session (hand off a task or send a message; emits a unified Handoff receipt card).
- `friend:<remark|username|email|displayName>` — one friend (a bare remark/username/email/displayName works too).
- `device:<deviceName|deviceId>` — another of the user's own devices (pure transport: files land in the peer's Downloads, the text shows in the peer's device panel — the peer's agent is NOT aware of either).
- `group:<groupName|groupId>` — a group conversation the user is a member of. Resolved by exact group id (`grp-…`), then exact group name, then unique group-name prefix. A group that does not exist, was disbanded, or that the user is not a member of fails with a readable reason; several/none matching come back as a candidate list. Text only (no `attachments`) in this phase.
- `local` — copy `attachments` into `targetDir` on this machine.""".asJson
      ),
      "message" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> s"Message text or task detail (max $MaxMessageLength characters) for bot/friend/device/group targets; ignored for `local`. Empty is allowed for a friend target only when `attachments` is non-empty; bot and group targets always require non-empty text.".asJson
      ),
      "taskTitle" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Optional short title/summary for `bot:` handoffs (defaults to the first line of `message`).".asJson
      ),
      "contextRefs" -> Json.obj(
        "type" -> "array".asJson,
        "items" -> Json.obj("type" -> Json.arr("string".asJson, "object".asJson)),
        "description" -> "Optional supporting file paths or reference objects for `bot:` handoffs.".asJson
      ),
      "attachments" -> Json.obj(
        "type" -> "array".asJson,
        "items" -> Json.obj("type" -> "string".asJson),
        "description" -> "Absolute local file paths — this parameter is how a file is moved (including to another machine, with a `device:` target). Friend and device: ≤9 files, each ≤1024 MB = 1 GiB (1,073,741,824 bytes); friend uploads go in 4 MiB chunks with per-chunk checksum + whole-file SHA-256. Friend sends are refused (nothing uploaded) when the server lacks the attachment route. Device transfers are pure transport — the peer's Downloads receives the files and the peer's agent is NOT told. Local: required (copied into targetDir).".asJson
      ),
      "targetDir" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Destination directory for `local` (created if missing). Device targets: a request the receiver decides on (only its own allow-listed directories; otherwise rejected with a structured code, nothing written); if the peer does not confirm support, the files land in its Downloads.".asJson
      ),
      "overwrite" -> Json.obj(
        "type" -> "boolean".asJson,
        "description" -> "`local` only — replace existing files in targetDir. Default: false.".asJson
      )
    ),
    "required" -> List("to", "message").asJson
  )

  /**
   * Sealed-state schema: `to` names the device
   * kind only; `overwrite` (local-copy-only parameter) is dropped from the
   * face. The engine performs zero JSON-Schema validation, so narrowing the
   * schema never blocks a stale caller from reaching `call` — where the
   * `FRIENDS_SEALED` gate is the fail-closed half of this narrowing.
   */
  private val SealedSchema: JsonObject = JsonObject(
    "type" -> "object".asJson,
    "properties" -> Json.obj(
      "to" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "The target: `device:<deviceName|deviceId>` — another of the user's own devices (pure transport: files land in the peer's Downloads, the text shows in the peer's device panel — the peer's agent is NOT aware of either). The friend/group/local target kinds are sealed (FRIENDS_SEALED) and unavailable.".asJson
      ),
      "message" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> s"Message text (max $MaxMessageLength characters) shown in the peer's device panel; must be non-empty.".asJson
      ),
      "attachments" -> Json.obj(
        "type" -> "array".asJson,
        "items" -> Json.obj("type" -> "string".asJson),
        "description" -> "Absolute local file paths — this parameter is how a file is moved to another machine. Max 9 files, each up to 1024 MB = 1 GiB (1,073,741,824 bytes); chunked with per-chunk checksum + whole-file SHA-256 on both sides. Pure transport — the peer's Downloads receives the files and the peer's agent is NOT told.".asJson
      ),
      "targetDir" -> Json.obj(
        "type" -> "string".asJson,
        "description" -> "Device targets: a request the receiver decides on (only its own allow-listed directories; otherwise rejected with a structured code, nothing written); if the peer does not confirm support, the files land in its Downloads.".asJson
      )
    ),
    "required" -> List("to", "message").asJson
  )

  /**
   * Three-level resolution (spec §2 task item 2). Pure — public for tests.
   *
   * 实现已收归唯一
   * 单点 `FriendRoster.resolve`（与 `ListFriends` 共用同一份候选文案 —— 成功路径
   * 与失败路径同一套词表）。本方法**只做委托**：对外文案、L1–L3 解析顺序与逐字
   * 输出零变更，参数名校验与 IO 组合全在 `call` 侧不变。
   *
   * `FriendRoster.resolve` 内部前置了 L0 备注层。
   */
  def resolveFriend(query: String, friends: List[FriendSummary]): Either[ToolError, FriendSummary] =
    FriendRosterPort.resolve(query, friends)

  /**
   * L4 邮箱层（α 方案，唯一邮箱路径）。
   *
   * `FriendRoster.resolve` 的 L0–L3 全未命中时，把 query 交给**既有**搜索端点
   * （`FriendService.searchUser` → `NeblinkClient.searchUser` → neblink-server
   * `GET /api/users/search`，username OR email 双键 NOCASE 精确）；命中卡自带
   * `userId`（服务端 `SearchUserCard.user_id`）
   * ⇒ 按 `userId` **精确回映射好友表**，映射成功才发送（搜索能命中非好友，而只有
   * 好友可被发消息）。
   *
   * 边界（全部硬口径）：
   *  - **仅失败路径** +1 次上游往返；命中卡不带 email 字段也无需它（只用 userId）。
   *  - **计入同一限流桶**：本调用是 `/api/users/search` 的唯一客户端通路 ⇒ 服务端
   *    `{uid}:search` 20/min 桶（`src/friends.rs:279`）自然会计入（⑦-D11：不新开
   *    桶语义、失败路径不得成为绕过限流的探测面）。
   *  - **上游失败（429/5xx/网络）⇒ `None`**：调用方回落「原样 not-found + 候选」，
   *    **不得**把上游故障升格成「好友不存在」。
   *  - **禁回显**（R3）：本函数不把 query 写进任何错误文案 / 日志（备注与邮箱都是
   *    用户私人数据，且错误文案会进模型上下文并随会话落盘）。空 query 直接短路
   *    （上游对空白输入会消耗一个配额单位，`src/friends.rs:279-283`）。
   */
  private def lookupFriendBySearch(
    fs: FriendServicePort,
    query: String,
    friends: List[FriendSummary]
  ): IO[Option[FriendSummary]] =
    val q = query.trim
    if q.isEmpty then IO.pure(None)
    else
      fs.searchUser(q).map {
        case Left(_) => None
        case Right(json) =>
          val found = json.hcursor.get[Boolean]("found").getOrElse(false)
          if !found then None
          else
            json.hcursor
              .downField("user")
              .get[String]("userId")
              .toOption
              .flatMap(uid => friends.find(_.userId == uid))
      }

  end lookupFriendBySearch

  /**
   * 发送后回执/确认文案里对「打到的是谁」的称呼（⑦-D6 口径，**唯一实现点**：
   * 回执与确认卡都读它，防两处各写一套）。
   *
   * 形态：`备注（username）`——备注缺席退回 displayName；username 缺席（存量
   * 账号未设 NL 号，Decoder 折叠空串）省略括号，不渲染空壳。
   */
  private def recipientLabel(friend: FriendSummary): String =
    val label = friend.remark.filter(_.nonEmpty).getOrElse(friend.displayName)
    val idPart = if friend.username.nonEmpty then s"（${friend.username}）" else ""
    s"$label$idPart"

  /**
   * Send after resolution — extracted so the IO composition stays flat
   * (Scala 3: multi-line matches inside nested flatMap braces are fragile).
   *
   * 确认链（接线段）：本工具是唯一持有 `ToolContext` 的调用侧
   * ⇒ 由它把**会话靶**按次挂进 fiber-local（`SendConfirm.locally`），
   * `sendAsAgent` 侧的装配缝实现（`SendConfirm.production`）在本次调用内读它并
   * 发确认卡。`ask` 档与 auto 超限降级档都经此路；ctx 无交互面（REST 直调 /
   * spec harness）⇒ `production` 读到「无靶」显式 fail-closed（绝不静默直发）。
   */
  private def formatUnifiedReceipt(
    targetKind: String,
    targetId: String,
    targetName: String,
    targetSubtitle: String,
    summary: String,
    message: String,
    avatarUrl: Option[String] = None,
    attachments: List[os.Path] = Nil
  ): String =
    val now = System.currentTimeMillis()
    val receiptObj = Json.obj(
      "targetKind" -> targetKind.asJson,
      "targetId" -> targetId.asJson,
      "targetName" -> targetName.asJson,
      "targetSubtitle" -> targetSubtitle.asJson,
      "avatarUrl" -> avatarUrl.asJson,
      "taskTitle" -> summary.asJson,
      "taskDetail" -> message.asJson,
      "message" -> message.asJson,
      "summary" -> summary.asJson,
      "attachmentsCount" -> attachments.size.asJson,
      "attachmentNames" -> attachments.map(_.last).asJson,
      "deliveredAt" -> now.asJson
    )
    val outPayload = Json.obj(
      "status" -> "delivered".asJson,
      "handoffReceipt" -> receiptObj
    )
    HandoffToBotTool.ReceiptSentinel + outPayload.noSpaces

  /**
   * 本次代发的 bot 身份（批5 2026-12-12）：会话 → bot 的**权威**解析复用既有注入式
   *  钩子（`LlmKernel.UsageBotResolver`，生产装配见 GatewayMain；未装/失败 ⇒ None）。
   *  `name` 不带 —— 名字的真源是接收方 bot store 的实时解析，本字段只作 fallback。
   *  `None` ⇒ 请求体省 `senderBot` 键，接收端退化为通用「Agent 代发」徽章（旧形态不变）。
   */
  private def senderBotOf(ctx: ToolContext): IO[Option[SenderBotIdentity]] =
    nebflow.llm.kernel.LlmKernel.UsageBotResolver
      .resolve(ctx.sessionId)
      .map(_.map(id => SenderBotIdentity(id, None)))

  private def sendTo(
    fs: FriendServicePort,
    friend: FriendSummary,
    message: String,
    ctx: ToolContext,
    attachments: List[os.Path] = Nil
  ): IO[Either[ToolError, String]] =
    // 挂靶经注册器(agent 实现原地;
    // locally+targetFor 合并镜像,组合语义逐字等值)。
    SendConfirmPort
      .locally(ctx, recipientLabel(friend))(
        senderBotOf(ctx).flatMap(bot => fs.sendAsAgent(friend.userId, message, attachments, bot))
      )
      .map {
        // 回执形态：`备注（username）`——让用户/模型能确认「打到的是谁」。
        // 附件腿（4b A-4）：回执里显式带件数，与 `summarize` 的入参摘要同形
        // （「成功但附件消失」是禁绝的缺陷形态）。
        case Right(_) =>
          val summary =
            if attachments.isEmpty then s"已发送给 ${recipientLabel(friend)}（${LocalTime.now().format(TimeFormat)}）"
            else
              s"已发送给 ${recipientLabel(friend)}（${LocalTime.now().format(TimeFormat)}）— ${attachments.size} 件附件已上传并随消息送达（分块 + 整件 sha256 由服务端校验）。"
          val displayName =
            friend.remark
              .map(_.trim)
              .filter(_.nonEmpty)
              .orElse(Option(friend.displayName).map(_.trim).filter(_.nonEmpty))
              .getOrElse(friend.username)
          Right(
            formatUnifiedReceipt(
              targetKind = "friend",
              targetId = friend.userId,
              targetName = displayName,
              targetSubtitle = friend.username,
              summary = summary,
              message = message,
              avatarUrl = friend.avatar,
              attachments = attachments
            )
          )
        case Left(err) => Left(ToolError(err))
      }

  /**
   * 群目标解析的委托（与 `resolveFriend` **完全同形**）：本工具零实现——唯一实现点
   * `FriendRoster.resolveGroup`，成功路径与失败路径**同一套候选词表**（工具面差异
   * 纪律：能力落在 schema/描述层与单点解析层，本工具不另写一套群匹配）。
   *
   * 群表由调用方注入（`call` 侧从 `FriendService.listGroups` 取）⇒ 本方法是**纯函数**，
   * 可直接单测（对齐 `resolveFriend` 的既有测法）。
   */
  def resolveGroupTarget(query: String, groups: List[GroupSummary]): Either[ToolError, GroupSummary] =
    FriendRosterPort.resolveGroup(query, groups)

  /**
   * 确认卡/回执里对「打到哪个群」的称呼（**唯一实现点**，对齐 `recipientLabel` 的
   * 「回执与确认卡都读它，防两处各写一套」纪律）。
   *
   * 形态 = **群名**（不含群 id）：群名是用户在会话列表里认得出的那个串，而
   * `grp-<uuid>` 人不可读（确认卡是给用户看的）；且寻址歧义在**解析层**就已消解
   * （重名/前缀多命中一律先报候选、不发送）⇒ 回执无需再拿 id 兜歧义。
   */
  private def groupLabel(group: GroupSummary): String = group.title

  /**
   * 群支发送（自 `call` 抽出，理由同 `sendTo`：IO 组合保持扁平）。
   *
   * 确认链与好友支**共用同一接线段**：会话靶（本次提问的会话 + 目标名）由本工具按次
   * 挂进 fiber-local（`SendConfirm.locally`），`SendConfirm.production` 在本次调用内
   * 读它并发确认卡；`ask` 档与 auto 超限降级档都经此路，`off` 档在服务层直拒。
   * ctx 无交互面 ⇒ 显式 fail-closed（绝不静默直发）——与好友支逐字同款。
   */
  private def sendToGroup(
    fs: FriendServicePort,
    group: GroupSummary,
    message: String,
    ctx: ToolContext
  ): IO[Either[ToolError, String]] =
    // 挂靶经注册器(同好友支合并镜像)。
    SendConfirmPort
      .locally(ctx, groupLabel(group))(
        senderBotOf(ctx).flatMap(bot => fs.sendGroupAsAgent(group.groupId, message, bot))
      )
      .map {
        // 回执形态（与好友支同族）：显式带群名，让用户/模型能确认「打到的是哪个群」。
        case Right(_) =>
          val summary = s"已发送到群「${groupLabel(group)}」（${LocalTime.now().format(TimeFormat)}）"
          Right(
            formatUnifiedReceipt(
              targetKind = "group",
              targetId = group.groupId,
              targetName = groupLabel(group),
              targetSubtitle = group.groupId,
              summary = summary,
              message = message
            )
          )
        case Left(err) => Left(ToolError(err))
      }

  /**
   * `to` 的五分类（纯函数，public for tests）：显式前缀分派，不猜、不回落。
   * 裸串 = 好友（既有行为逐字节不变）；`bot:`/`friend:`/`device:`/`group:` 显式前缀；
   * `local` = 本机搬运分支（R3=3b）。
   */
  private[tools] sealed trait ToKind

  private[tools] object ToKind:
    case class Bot(q: String) extends ToKind
    case class Friend(q: String) extends ToKind
    case class Device(q: String) extends ToKind
    case object Local extends ToKind

    /**
     * 群支（gmsgsend 批）：`group:<群名|群 id>`——与 `friend:`/`device:` 同构的
     * 显式前缀分支。`q` = 前缀后的**原始串**（trim 后），解析（L1 id → L2 名精确 →
     * L3 名前缀）在 `FriendRoster.resolveGroup` 单点。
     */
    case class Group(q: String) extends ToKind

  private[tools] def parseToKind(raw: String): Either[String, ToKind] =
    val s = raw.trim
    if s.isEmpty then Left("'to' is empty.")
    else if s.equalsIgnoreCase("local") then Right(ToKind.Local)
    else
      val colon = s.indexOf(':')
      if colon > 0 then
        val scheme = s.take(colon).trim.toLowerCase
        val rest = s.drop(colon + 1).trim
        scheme match
          case "bot" =>
            if rest.isEmpty then Left(s"'$s' is missing the bot name/id after `bot:`.")
            else Right(ToKind.Bot(rest))
          case "friend" =>
            if rest.isEmpty then Left(s"'$s' is missing the friend after `friend:`.")
            else Right(ToKind.Friend(rest))
          case "device" =>
            if rest.isEmpty then Left(s"'$s' is missing the device name/id after `device:`.")
            else Right(ToKind.Device(rest))
          case "group" =>
            // rest 空 ⇒ 与 `friend:`/`device:` **逐字同构**的残缺前缀错误（同族文案，
            // 不同目标域名词）——不得回落成「按好友解析」：那会把一次参数残缺静默
            // 变成一次对好友的寻址（正是本仓「静默不达」缺陷族）。
            if rest.isEmpty then Left(s"'$s' is missing the group name/id after `group:`.")
            else Right(ToKind.Group(rest))
          case _ => Right(ToKind.Friend(s)) // 好友备注/邮箱里可能合法出现冒号 ⇒ 原样按好友解析
      else Right(ToKind.Friend(s))
      end if
    end if
  end parseToKind

  // ===== 设备面（自已退役的跨设备文件搬运工具原样迁入，语义零变更）=====

  /** 设备候选 + 命中依据（纯函数）：歧义报错逐条列出「区分依据」，**禁静默首命中**。 */
  private[tools] def deviceMatches(query: String, peers: List[PeerInfo]): List[(PeerInfo, String)] =
    val q = query.trim
    val ql = q.toLowerCase
    peers.flatMap { p =>
      if p.deviceId.equalsIgnoreCase(q) then Some(p -> "exact deviceId")
      else if p.deviceName.equalsIgnoreCase(q) then Some(p -> "exact deviceName")
      else if p.deviceId.toLowerCase.startsWith(ql) then Some(p -> s"deviceId prefix '$q'")
      else if p.deviceName.toLowerCase.startsWith(ql) then Some(p -> s"deviceName prefix '$q'")
      else if p.deviceName.toLowerCase.contains(ql) then Some(p -> s"deviceName contains '$q'")
      else None
    }

  private[tools] def deviceCandidates(peers: List[PeerInfo]): String =
    if peers.isEmpty then "Available devices: none (no NebLink peer discovered)."
    else s"Available devices: ${peers.map(p => s"${p.deviceName} [deviceId ${p.deviceId}]").mkString(", ")}."

  private[tools] def resolveDevice(deviceName: String, peers: List[PeerInfo]): Either[ToolError, PeerInfo] =
    val q = deviceName.trim
    if q.isEmpty then Left(ToolError("device target is empty (prefix present but no name/id)."))
    else
      deviceMatches(q, peers) match
        case Nil =>
          val available = peers.map(_.deviceName)
          Left(
            ToolError(
              if peers.isEmpty then
                s"No peer devices discovered. Ensure NebLink Server is configured on both machines and both ${Branding.productName} instances are connected."
              else s"Device '$q' not found among ${peers.size} peer(s). Available: ${available.mkString(", ")}"
            )
          )
        case (single, _) :: Nil => Right(single)
        case many =>
          Left(
            ToolError(
              s"Device '$q' is ambiguous (${many.size} matches): " +
                many
                  .map { case (p, why) => s"${p.deviceName} [deviceId ${p.deviceId}] — matched by $why" }
                  .mkString("; ") +
                ". Use the exact deviceId to disambiguate."
            )
          )

    end if

  end resolveDevice

  /**
   * 设备支（文本 + 可选附件）。文本先行；文本不可达 ⇒ fail-fast（附件两腿同源，
   * 不烧超时、不产生半投递）。附件经 [[DropboxService.sendLocalFiles]]（闸位 +
   * 分块 + 校验 + 续传单点）。带附件时落一条审计行（U-2）。
   */
  private def sendDevice(
    dbx: DropboxServicePort[?],
    ns: NeblinkServicePort,
    peer: PeerInfo,
    message: String,
    attachments: List[os.Path],
    targetDir: Option[String],
    ctx: ToolContext
  ): IO[Either[ToolError, String]] =
    dbx.sendText(peer.deviceId, message, nebflow.shared.DropboxMessage.OriginAgent).flatMap { textDelivered =>
      if !textDelivered then
        IO.pure(
          Left(
            ToolError(
              s"Device '${peer.deviceName}' could not be reached on any channel (P2P WS and relay Notify both refused the frame) — nothing was sent."
            )
          )
        )
      else if attachments.isEmpty then
        val summary = s"已发送到设备 ${peer.deviceName}（${LocalTime.now().format(TimeFormat)}）"
        IO.pure(
          Right(
            formatUnifiedReceipt(
              targetKind = "device",
              targetId = peer.deviceId,
              targetName = peer.deviceName,
              targetSubtitle = peer.platform,
              summary = summary,
              message = message
            )
          )
        )
      else
        // U-2：一条审计行（每次逻辑下发一次，首次网络尝试前；失败绝不影响发送）。
        auditAttachSend(ns, peer, attachments, ctx) *>
          dbx
            .sendLocalFiles(peer.deviceId, attachments, targetDir, origin = nebflow.shared.DropboxMessage.OriginAgent)
            .map {
              case Left(err) =>
                Left(ToolError(s"Text was delivered, but the attachments were rejected: ${err.render}"))
              case Right(outcomes) =>
                val total = outcomes.map(_.fileSize).sum
                val failed = outcomes.filterNot(_.delivered)
                val note = targetDirEcho(outcomes)
                if failed.isEmpty then
                  val summary =
                    s"已发送到设备 ${peer.deviceName}（${LocalTime.now().format(TimeFormat)}）— 文本已送达，${outcomes.size} 件附件共 $total B 全部完成（分块传输，双侧 sha256 一致）。$note"
                  Right(
                    formatUnifiedReceipt(
                      targetKind = "device",
                      targetId = peer.deviceId,
                      targetName = peer.deviceName,
                      targetSubtitle = peer.platform,
                      summary = summary,
                      message = message,
                      attachments = attachments
                    )
                  )
                else
                  val detail = failed.map(o => s"${o.fileName}: ${o.error.getOrElse("unknown error")}").mkString("; ")
                  Left(
                    ToolError(
                      s"Text was delivered, but ${failed.size}/${outcomes.size} attachment(s) failed — $detail.$note " +
                        "Retrying reuses the chunked channel's resume (completed chunks are not re-sent)."
                    )
                  )
            }
    }

  /**
   * 🔴 §4.1 禁静默：发送端请求了 `targetDir`、但对端**未确认支持**（`file-response`
   * 未回带 `proto >= 2`）⇒ 该请求**未上 wire**，落点 = 对端缺省目录。此结果必须显式
   * 回显给调用方 —— 禁「发了但对方忽略」式的静默不达（`AttachContract` 的四条禁吞口径）。
   */
  private def targetDirEcho(outcomes: List[LocalFileOutcome]): String =
    if outcomes.exists(_.targetDirDeferred) then " targetDir 请求未上 wire（对端未回带 proto >= 2）—— 对端不支持指定目录，已落对端 Downloads。"
    else ""

  /** U-2 审计行（`RelayExecAudit` 同族字段；零阻塞、失败只 WARN）。 */
  private def auditAttachSend(
    ns: NeblinkServicePort,
    peer: PeerInfo,
    attachments: List[os.Path],
    ctx: ToolContext
  ): IO[Unit] =
    ns.identity
      .flatMap(src =>
        RelayExecAudit.record(
          sourceDeviceId = src.deviceId,
          targetDeviceId = peer.deviceId,
          via = "dropbox-chunk",
          action = "SendMessage.attachments",
          command =
            s"→ device:${peer.deviceName}; files: ${attachments.map(p => s"${p.last}(${os.stat(p).size} B)").mkString(", ")}",
          projectRoot = ctx.projectRoot,
          cwd = Option(System.getProperty("user.dir")).getOrElse("")
        )
      )
      .handleErrorWith(e => IO.unit) // 审计失败不影响发送（吞异常属 RelayExecAudit 既有语义）

  /**
   * 本机搬运分支（R3=3b）：`attachments` → `targetDir`。零网络、零传输闸；
   * 件数上限与设备腿同源（一条消息 = 一次调用）。
   */
  private def copyLocal(
    attachments: List[String],
    targetDir: Option[String],
    overwrite: Boolean
  ): IO[Either[ToolError, String]] =
    if attachments.isEmpty then
      IO.pure(Left(ToolError("target `local` requires `attachments` (the files to copy into `targetDir`).")))
    else
      AttachContract.checkAttachmentCount(attachments.size) match
        case Left(err) => IO.pure(Left(ToolError(err.render)))
        case Right(_) =>
          targetDir match
            case None =>
              IO.pure(
                Left(ToolError("target `local` requires `targetDir` (the directory to copy the attachments into)."))
              )
            case Some(rawDir) =>
              val dir = os.Path(PathUtil.expandTilde(rawDir.trim), os.pwd)
              IO.blocking(os.makeDir.all(dir)).attempt.flatMap {
                case Left(e) =>
                  IO.pure(Left(ToolError(s"Cannot create targetDir '$rawDir': ${e.getMessage}")))
                case Right(_) =>
                  // 逐件复制：显式递归（foldLeftM 在此形状下类型推断会塌成
                  // Either[Any,Any]，编译教训在案——弃用）。
                  def loop(rest: List[String], copied: List[String]): IO[Either[String, List[String]]] =
                    rest match
                      case Nil => IO.pure(Right(copied))
                      case raw :: tail =>
                        val p = os.Path(PathUtil.expandTilde(raw.trim), os.pwd)
                        val target = dir / p.last
                        val check: Either[String, Unit] =
                          // 原始串判（os.Path 构造即绝对化，构造后再判恒真）
                          if !java.nio.file.Paths.get(raw.trim).isAbsolute then
                            Left(s"Attachment path must be absolute, got: '$raw'.")
                          else if !os.exists(p) then Left(s"Attachment does not exist: $raw.")
                          else if os.isDir(p) then Left(s"Attachment is a directory, not a file: $raw.")
                          else if os.exists(target) && !overwrite then
                            Left(s"Target already exists (pass overwrite=true to replace): $target")
                          else Right(())
                        check match
                          case Left(err) => IO.pure(Left(err))
                          case Right(_) =>
                            IO.blocking(os.copy(p, target, replaceExisting = overwrite))
                              .attempt
                              .flatMap {
                                case Left(e) => IO.pure(Left(s"copy failed: ${e.getMessage}"))
                                case Right(_) => loop(tail, copied :+ target.toString)
                              }
                  loop(attachments, Nil).flatMap {
                    case Left(err) => IO.pure(Left(ToolError(s"Local copy failed: $err")))
                    case Right(copied) =>
                      IO.pure(
                        Right(
                          s"已复制 ${copied.size} 件到 $dir（${LocalTime.now().format(TimeFormat)}）— ${copied.mkString(", ")}"
                        )
                      )
                  }
              }
  end copyLocal

  def call(input: JsonObject, ctx: ToolContext): IO[Either[ToolError, String]] =
    val to = input("to").flatMap(_.asString)
    val message = input("message").flatMap(_.asString)
    val attachments = input("attachments").flatMap(_.asArray).getOrElse(Vector.empty).flatMap(_.asString).toList
    val targetDir = input("targetDir").flatMap(_.asString)
    val overwrite = input("overwrite").flatMap(_.asBoolean).getOrElse(false)

    def bad(msg: String): IO[Either[ToolError, String]] = IO.pure(Left(ToolError(msg)))

    to match
      case None => bad("Missing required parameter 'to' (friend, `device:<name|id>`, or `local`).")
      case Some(t) =>
        parseToKind(t) match
          case Left(reason) => bad(reason)
          // friends seal: ONE fail-closed point ahead of every
          // sealed arm (local / friend / group) — before any resolution, roster
          // read, or send work. The DEVICE arm never matches this guard (the
          // leg that stays). Parsing still runs first, so malformed input keeps
          // its existing parse error even in the sealed posture.
          case Right(kind @ (ToKind.Local | ToKind.Friend(_) | ToKind.Group(_))) if FriendsSeal.isSealed =>
            bad(sealedTargetMessage(sealedKindLabel(kind)))
          case Right(ToKind.Local) => copyLocal(attachments, targetDir, overwrite)
          case Right(ToKind.Bot(q)) =>
            if !HandoffToBotTool.isAuthorizedSession(ctx) then
              bad(
                "SendMessage(to=bot:...) is only available in Root, Bot, Temp, and Canvas Ask sessions. (HANDOFF_TO_BOT_FORBIDDEN)"
              )
            else if attachments.nonEmpty then
              bad(
                "A `bot:` target does not support `attachments` directly — reference file paths in `message` or `contextRefs`."
              )
            else
              message match
                case None => bad("Missing required parameter 'message'.")
                case Some(m) if m.trim.isEmpty => bad("'message' is empty — nothing to send to Bot.")
                case Some(m) if m.length > MaxMessageLength =>
                  bad(s"Message too long (${m.length} chars, max $MaxMessageLength).")
                case Some(m) =>
                  val explicitTitle = input("taskTitle").flatMap(_.asString).map(_.trim).filter(_.nonEmpty)
                  val derivedTitle = explicitTitle.getOrElse {
                    val firstLine = m.trim.linesIterator.nextOption().getOrElse("").trim
                    if firstLine.length > 80 then firstLine.take(77) + "..." else firstLine
                  }
                  val contextRefs = input("contextRefs").flatMap(_.asArray).getOrElse(Vector.empty).toList
                  HandoffToBotTool.executeHandoffByQuery(q, derivedTitle, m.trim, contextRefs, ctx)
          case Right(ToKind.Device(q)) =>
            message match
              case None => bad("Missing required parameter 'message'.")
              case Some(m) if m.isEmpty => bad("'message' is empty — nothing to send.")
              case Some(m) if m.length > MaxMessageLength =>
                bad(s"Message too long (${m.length} chars, max $MaxMessageLength).")
              case Some(m) =>
                // 设备腿 `targetDir`（契约升版）：**受控支持**。
                // 原先的显式拒绝（「…pending the author's call」）已被升版决定取代，
                // 该句自 spec 起标注 provisional/存档，不得再作为待决项。本工具只把请求透传到
                // 设备腿（`DropboxService.sendLocalFiles`）；**落点由接收端判定**
                // （`TargetDirGuard`，spec §③）—— 发送端无法指定任意目录。
                if attachments.exists(a => !java.nio.file.Paths.get(a.trim).isAbsolute) then
                  // 原始串闸（os.Path 构造会把相对段绝对化，构造后再判恒真）——
                  // description 契约「ABSOLUTE paths」在工具边界 enforcement。
                  val rel = attachments.filter(a => !java.nio.file.Paths.get(a.trim).isAbsolute)
                  bad(
                    "Attachment paths must be absolute, got: " + rel.map(a => s"'$a'").mkString(", ") +
                      ". Pass ABSOLUTE paths of files on this machine."
                  )
                else
                  val resources = for
                    ns <- ctx.sharedResources.flatMap(_.neblinkService)
                    dbx <- ctx.sharedResources.flatMap(_.dropboxService)
                  yield (ns, dbx)
                  resources match
                    case None =>
                      bad(
                        "Device messaging is unavailable: NebLink/Dropbox services are not initialized (is NebLink enabled?)."
                      )
                    case Some((ns, dbx)) =>
                      ns.peers.flatMap(peers =>
                        resolveDevice(q, peers) match
                          case Left(err) => IO.pure(Left(ToolError(s"${err.message}\n${deviceCandidates(peers)}")))
                          case Right(peer) =>
                            sendDevice(
                              dbx,
                              ns,
                              peer,
                              m,
                              attachments.map(p => os.Path(PathUtil.expandTilde(p.trim), os.pwd)),
                              targetDir,
                              ctx
                            )
                      )
                  end match
          case Right(ToKind.Friend(q)) =>
            // 4b 腿 A-4：附件**不再一律拒绝** —— 口径「能发就能带附件」（下载权限跟
            // send 闸）。逐件校验路径形态（与设备支同文案），件数/大小/能力/上传全在
            // FriendService.sendAsAgent 单点（`AttachContract` 闸 + A-5 能力探测 +
            // E1/E2 上传链）。🔴 能力探测不可判 ⇒ **明确拒绝**（§G.3 禁未探测即携带
            // `attachments` 发送），禁静默降级为纯文本。
            val relPaths = attachments.filter(a => !java.nio.file.Paths.get(a.trim).isAbsolute)
            if relPaths.nonEmpty then
              bad(
                "Attachment paths must be absolute, got: " + relPaths.map(a => s"'$a'").mkString(", ") +
                  ". Pass ABSOLUTE paths of files on this machine."
              )
            else
              service match
                case None =>
                  bad("Friend messaging is unavailable: NebLink friends service is not initialized.")
                case Some(fs) =>
                  // §B.4：正文可为空 —— **仅当**有附件时（服务端生成占位正文）。
                  // 无附件时空正文仍按旧语义拒绝（逐字节不变）。
                  message match
                    case None => bad(s"Missing required parameter 'message'.")
                    case Some(m) if m.isEmpty && attachments.isEmpty =>
                      bad("'message' is empty — nothing to send.")
                    case Some(m) if m.length > MaxMessageLength =>
                      bad(s"Message too long (${m.length} chars, max $MaxMessageLength).")
                    case Some(m) =>
                      // refreshFriends() resolves to a snapshot directly (swallows
                      // upstream errors into an empty list — acceptable: resolution
                      // then reports "friend list is empty" with no candidates).
                      // 该出口已由 FriendService.applyRemarks 注入本地备注 ⇒ L0 层与候选
                      // 文案都读得到备注（⑦：工具侧零取数改动）。
                      val paths = attachments.map(a => os.Path(PathUtil.expandTilde(a.trim), os.pwd))
                      val prepared: IO[(Either[ToolError, FriendSummary], List[FriendSummary])] =
                        fs.refreshFriends().map(resp => resolveFriend(q, resp.friends) -> resp.friends)
                      prepared.flatMap {
                        case (Right(friend), _) => sendTo(fs, friend, m, ctx, paths)
                        case (Left(err), friends) =>
                          // L0–L3 全未命中 ⇒ 走 L4 邮箱 α（仅失败路径，+1 次上游往返）。
                          // 命中且能回映射成好友 ⇒ 发送；否则（miss / 上游故障 / 非好友）
                          // 回落**原样**的 not-found + 候选错误（不升格、不回显 query）。
                          lookupFriendBySearch(fs, t, friends).flatMap {
                            case Some(friend) => sendTo(fs, friend, m, ctx, paths)
                            case None => IO.pure(Left(err))
                          }
                      }
            end if
          // 群支（gmsgsend 批）。🔴 本臂**置于末位**是刻意的：本文件的设备发送路径区间
          // 正被在飞批（`devsess-impl`，device 腿 `origin` 标注）修改 ⇒ 新臂插在好友臂
          // 之后可把两侧 hunk 逐对距离 `d` 抬到 ≥ 50（判据 d ≥ 1；读数见实施报告）。
          // 语义上与三臂**并列**（`ToKind` 是密封枚举，臂序不影响分派结果）。
          case Right(ToKind.Group(q)) =>
            // 与好友支**同层**：只做「参数校验 + 目标解析 + 错误转写」；发送一律走
            // `FriendService.sendGroupAsAgent`（三档权限 / 双层限速 / 确认链，以及
            // `origin="agent"` 的**唯一**群写点全在那边）。一期**纯文本**（补充卡
            // §6.1 一期口径）：带 `attachments` 的群发**显式拒绝**，禁静默丢弃。
            if attachments.nonEmpty then
              bad(
                "A `group:` target is TEXT ONLY in this phase — pass no `attachments` " +
                  "(nothing was sent; re-send the text without attachments, or use a friend/device target for files)."
              )
            else
              message match
                case None => bad("Missing required parameter 'message'.")
                case Some(m) if m.isEmpty =>
                  bad("'message' is empty — nothing to send (a group message always carries text).")
                case Some(m) if m.length > MaxMessageLength =>
                  bad(s"Message too long (${m.length} chars, max $MaxMessageLength).")
                case Some(m) =>
                  service match
                    case None =>
                      bad("Group messaging is unavailable: NebLink friends service is not initialized.")
                    case Some(fs) =>
                      // 群表取数：`Left` **不折叠成空表**（「读不到群」≠「你没有群」）。
                      fs.listGroups.flatMap {
                        case Left(err) =>
                          bad(s"Cannot resolve the group target — the group list could not be loaded: $err")
                        case Right(gs) =>
                          resolveGroupTarget(q, gs) match
                            case Left(err) => IO.pure(Left(err))
                            case Right(g) => sendToGroup(fs, g, m, ctx)
                      }
    end match
  end call

  def summarize(input: JsonObject): String =
    val to = input("to").flatMap(_.asString).getOrElse("?")
    val n = input("attachments").flatMap(_.asArray).map(_.size).getOrElse(0)
    if n > 0 then s"SendMessage(to=$to, attachments=$n)" else s"SendMessage(to=$to)"

  def summarizeResult(input: JsonObject, result: String): String = result
end FriendMessageTool
