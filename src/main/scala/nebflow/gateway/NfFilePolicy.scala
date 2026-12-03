package nebflow.gateway

import cats.effect.IO
import nebflow.core.FilePolicyPort
import nebflow.shared.PathUtil
import org.http4s.Status

import scala.jdk.CollectionConverters.*

/**
 * The `/api/nf-file` credential-namespace policy engine (C1/R1/R2 batch,
 * design plan §3.3) — extension whitelist, namespace tables, the path
 * verdict ladder and its layered projections.
 *
 * Extracted verbatim from the `WebSocketRoutes` companion (behavior-
 * preserving move): members keep their exact names and nesting shape,
 * one level deeper — `WebSocketRoutes.X` becomes `NfFilePolicy.X`. The
 * read endpoint, the ticket endpoint and the tool-side pre-flight gate
 * (`core.tools.FileRefs`) all ask their questions through THIS object, so
 * a path that cannot be read can never be ticketed (C1-5 single
 * authority).
 */
// Phase 5 解耦(行为保持重构,2026-09-25):本对象混入 core 窄端口
// `nebflow.core.FilePolicyPort`——判据阶梯/白名单表全部留在原地(实现不搬),
// core 的 FileRefs 只经端口问两个问题;接线 = GatewayMain 装配时
// FilePolicyPort.install(NfFilePolicy)。
object NfFilePolicy extends FilePolicyPort:

  /**
   * 🔴 2026-10-07 起本表**不再是判据**（askuser-attach-align 批，作者 09:35/09:41 两令）：
   * 扩展名门已从 [[nfVerdictForRealLayer]] 整体撤除——Canvas viewer 注册表现已覆盖
   * md/pdf/html/pptx/视频族，未注册类型在渲染面走下载兜底（与 Pop/Canvas 同判），
   * 白名单早已过时；「按扩展名拒绝字节服务」不再是端点语义。表本体**保留不删**：
   * `FileRefs.AllowedExtensions`（工具侧镜像）由 `FileRefsWhitelistSpec` 与本表逐项
   * 焊死（Pop 文案亦引用同族清单），双侧同退役、同留存，防单侧复活。
   *
   * 历史沿革（撤门前的准入史，保留可读）：
   *
   * 2026-09-03 Canvas interactive-HTML fix: beyond the media types it now
   * covers the text asset types a multi-file HTML deliverable references —
   * `js` (companion data/script modules), `mjs`, `css`, `json`. Without
   * them the Canvas HTML viewer renders the document shell, but the page's
   * own boot script dies on the first missing module, BEFORE binding any
   * event listeners — the reported "renders but nothing is clickable"
   * failure (prototype.html:455 `const SNAP = window.FM_SNAPSHOT` →
   * :487 seedFromSnapshot() throws on the 400'd script).
   *
   * Security posture (unchanged by the 2026-10-07 flip in its layering): the
   * route stays token/ticket-gated end to end. The whitelist was never a path
   * constraint — it was evaluated LAST, after expandTilde → lexical normalize →
   * exists/isRegularFile → toRealPath → the credential judge → the R2 hard-link
   * inode guard (see `nfFileVerdict`), and it only decided whether an
   * already-fully resolved real file's lowercased last-dot suffix is served.
   * Serving bytes executes nothing ON THIS ENDPOINT — the route transports bytes
   * and never parses them.
   *
   * Pure + testable on purpose (same pattern as uploadsRoutes).
   */
  val NfFileAllowedExt: Set[String] = Set(
    "png",
    "jpg",
    "jpeg",
    "gif",
    "svg",
    "webp",
    "ico",
    "bmp",
    "avif",
    "tiff",
    "tif",
    "mp4",
    "webm",
    "ogg",
    "ogv",
    "mov",
    "mp3",
    "wav",
    "oga",
    "flac",
    "aac",
    "m4a",
    "woff",
    "woff2",
    "ttf",
    "otf",
    "pdf",
    "doc",
    "docx",
    "xls",
    "xlsx",
    "xlsm",
    "ppt",
    "pptx",
    "epub",
    "js",
    "mjs",
    "css",
    "json"
  )

  // ────────────────────────────────────────────────────────────────────────
  // C1 — credential-namespace refusal (R1 = O-A: default-deny + allowlist)
  //
  // Before this batch the read endpoint confined NO root: credential check +
  // extension whitelist only. `?path=~/.nebflow/auth.json` (extension `json`,
  // on the whitelist) served the gateway token itself, and any extension-
  // whitelisted file under `~/.ssh` / `~/.aws` / `~/.docker` was fair game.
  //
  // Policy (R1 = O-A), applied to the *realpath* (C1-1), so symlinks and
  // `..` chains cannot dodge it:
  //   P1 = PathUtil.dataRoot (the data root; `overrideRoot` respected — never
  //        a hardcoded `~/.nebflow`)   → default deny, allowlist below
  //   P2 = home credential entries      → default deny (whole subtree)
  //   P3 = <workspace>/.nebflow         → default deny, allowlist below
  //   outside P1..P3                    → pattern reject only (mode B), so
  //        /tmp/... and project files stay readable (CardTool's documented
  //        "you MUST use absolute paths" contract)
  //   hits → 403 + actionable `reason` (never a 404 disguise)
  //
  // R2 (hard link aliasing) rides on top: (dev,ino) of the known credential
  // files is captured once at startup — realpath cannot see a hard link.
  // ────────────────────────────────────────────────────────────────────────

  /**
   * A1 — the ONLY `PathUtil.dataRoot` subtrees whose contents may be served.
   *
   * 🔴 2026-10-07 起**不再是判据**（askuser-attach-align 批，作者 09:35/09:41 两令·
   * 「跟 Pop 保持一致」/「Pop 能挂的 AskUser 就能挂」）：数据目录子树白名单连同
   * `NfWorkspaceAllowlistPrefix` 一起从 [[nfCredentialDenyLayer]] 整体撤除——目录域
   * 不再拒绝任何位置，`/tmp`、`~/.nebflow`（含 `logs/`、`sessions/` 等原白名单外
   * 子树）与数据目录内全部位置一视同仁，唯一保留的拒绝维 = **凭据身份两层**
   * （`NfExternalCredentialEntries` / `NfCredentialPathSegments` /
   * `NfCredentialNamePattern`）+ R2 凭据 inode（`scanCredentialInodes` 覆盖
   * `secrets` 子树、`auth.json`、`nebflow.json`、`~/.ssh`）。表本体**保留不删**：
   * `FileRefs.DataRootServedNamespaces` 由 `FileRefsWhitelistSpec` 与本表逐项焊死、
   * Pop 工具文案插值同一清单（`DataRootServedNamespacesText`），双侧同退役、同留存。
   *
   * 🔴 权限面改动出处 = 作者裁定（本仓铁律：改权限面只能出自作者裁定）。09:41 令
   * 原文口径：「AskUser 可用数据目录同步放开，与 Pop 文件面同域同判——/tmp、
   * ~/.nebflow/ 等本机可读路径全部可用……不再限于网关数据目录白名单」；服务面
   * 同令授权：「nf-file 对 Pop 同域文件的票腿/流式如需扩域支持……一并实现；与
   * Pop 同判同通路优先，禁平行机制」。pop.readFile 打开腿本就**零域门**（绝对路径
   * + 存在 + 普通文件 + 大小闸），本表撤除 = 票腿/流式腿与打开腿同判（禁第二把尺）。
   *
   * 历史沿革（撤门前的准入史，保留可读）：每一个其他数据根子树默认按凭据处理：
   * `auth.json`（网关令牌）、`nebflow.json`、`secrets/`、`logs/`、`sessions/`、
   * `usage-records/`……fail-closed：数据根下新增目录在此被判拒。2026-09-16
   * (img-ticket batch i, #687-A, author ruling) `docs` 加入；该裁定明示 supersede
   * 2026-09-11「不放开凭据命名空间」令——其「逐项明文」纪律由本批的 09:41 令延续。
   */
  val NfDataRootAllowlist: List[String] =
    List("projects", "uploads", "plots", "workspace-items", "voice-models", "docs")

  /**
   * A2 — the ONLY `<workspace>/.nebflow` subtrees whose contents may be served
   * (evidence capture directories: screenshots/logs a node produced).
   *
   * 🔴 2026-10-07 起**不再是判据**（同 [[NfDataRootAllowlist]] 的撤门裁定）：保留
   * 仅作历史文案/焊死镜面，`nfCredentialDenyLayer` 不再读它。
   */
  val NfWorkspaceAllowlistPrefix: String = "evidence"

  /** P2 — home credential entries (dirs and files) that are refused wholesale. */
  val NfExternalCredentialEntries: List[String] =
    List(".ssh", ".aws", ".gnupg", ".config/gh", ".docker", ".kube", ".netrc", ".git-credentials")

  /**
   * B — pattern reject for paths OUTSIDE the protected namespaces.
   *
   * Mode B is deliberately narrow (basename-shaped), because it must not
   * misfire on ordinary project material: a `/tmp/output.svg` or
   * `/Users/x/project/plot.png` stays readable. It catches the two shapes a
   * credential file reliably has — a private-key/env basename, or a
   * credential-holding directory anywhere in the path.
   */
  val NfCredentialNamePattern: scala.util.matching.Regex =
    """(?i)^(\.?(env|netrc|git-credentials|npmrc|pypirc|pgpass)|id_(rsa|dsa|ecdsa|ed25519)(\.pub)?|auth\.json|credentials(\.json|\.yaml|\.yml|\.txt)?|secrets?(\.json|\.yaml|\.yml|\.txt)?|token|token\.json|.*\.(pem|key|p12|pfx|keystore|jks))$""".r

  /** B — credential-holding directory segments (matched at any depth). */
  val NfCredentialPathSegments: Set[String] =
    Set(".ssh", ".aws", ".gnupg", ".kube", ".docker", ".git-credentials")

  /**
   * The filesystem coordinates the C1 verdict is computed against.
   *
   * `dataRoot` = P1 (`PathUtil.dataRoot`); `workspaceRoot` = P3 = the project's
   * OWN `<workspace>/.nebflow` directory (R1), whose only allowlisted subtree
   * is the `evidence*` subtree; `credentialInodes` = the R2 `(dev,ino)` snapshot.
   *
   * Injectable so the route stays instance-free and unit-testable with a
   * synthesized data root / workspace root / inode set
   * (`NfFileRoutesSpec` / `NfTicketRoutesSpec`), and so the (dev,ino) scan
   * happens exactly once per JVM in production.
   */
  final case class NfPathPolicy(
    dataRoot: java.nio.file.Path,
    workspaceRoot: java.nio.file.Path,
    credentialInodes: Set[String]
  )

  object NfPathPolicy:

    /**
     * Canonicalize if the directory exists (macOS `/var` → `/private/var`,
     * symlinked data roots), else keep the normalized absolute form.
     */
    private[gateway] def canonicalOrSelf(p: java.nio.file.Path): java.nio.file.Path =
      try p.toRealPath()
      catch case _: Throwable => p.toAbsolutePath.normalize()

    /**
     * `fileKey().toString()` is the JVM's portable identity for a file —
     * on POSIX it is `(dev=…,ino=…)`, exactly the R2 key.
     *
     * Windows 退化身份（debt-scala-final 批 2026-12-03）：`BasicFileAttributes.fileKey()`
     * 在 Windows 恒 `null`（NTFS 文件 ID 无公共 Java API）——修前种子快照恒空、
     * inode 层永不可能命中，凭据硬链接的拒收面在 Windows 全瘫。退化身份 =
     * **内容 SHA-256**（`sha256:<hex>`）：对凭据拒收（fail-closed）是**安全的超集**
     * ——同字节即同凭据（硬链接共享字节，副本也该拒）；误伤面 = 与凭据字节全等的
     * 无辜件（被拒的是端点嵌入，不拒读，方向安全）。种子量级 = 十位小文件，
     * 策略按根 memoize，成本一次性；每次判定多一次候选文件哈希（图像级大小 ≈ ms）。
     */
    private[gateway] def inodeKey(p: java.nio.file.Path): Option[String] =
      try
        val attrs =
          java.nio.file.Files.readAttributes(p, classOf[java.nio.file.attribute.BasicFileAttributes])
        Option(attrs.fileKey()).map(_.toString).orElse(contentKey(p))
      catch case _: Throwable => None

    /** Windows 身份退化面：内容 SHA-256（见 [[inodeKey]] 注）。不可读 ⇒ None。 */
    private def contentKey(p: java.nio.file.Path): Option[String] =
      try
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val in = java.nio.file.Files.newInputStream(p)
        val buf = new Array[Byte](64 * 1024)
        try
          var n = in.read(buf)
          while n >= 0 do
            if n > 0 then md.update(buf, 0, n)
            n = in.read(buf)
        finally in.close()
        Some(md.digest().map(b => f"${b & 0xff}02x").mkString).map("sha256:" + _)
      catch case _: Throwable => None

    /** Every file under `dir` (depth-capped), best effort. */
    private def filesUnder(dir: java.nio.file.Path, maxDepth: Int): List[java.nio.file.Path] =
      if !java.nio.file.Files.isDirectory(dir) then Nil
      else
        val out = scala.collection.mutable.ListBuffer.empty[java.nio.file.Path]
        try
          val stream = java.nio.file.Files.walk(dir, maxDepth)
          try
            stream.forEach { p =>
              if java.nio.file.Files.isRegularFile(p) then out += p
            }
          finally stream.close()
        catch case _: Throwable => ()
        out.toList

    /**
     * R2: (dev,ino) of the known credential files — data-root config/auth
     * files, everything under `secrets/`, and the whole `~/.ssh` tree. Small
     * by construction (single digits to tens of files).
     */
    private[gateway] def scanCredentialInodes(dataRoot: java.nio.file.Path): Set[String] =
      val home = java.nio.file.Paths.get(sys.props.getOrElse("user.home", "/"))
      // 配置文件名单一源（config-single-source 批 2026-11-05）：改名后凭据种子
      // 必须认**两个名字**——canonical（写面当前名）与 legacy（迁移前的存量名，
      // 迁移把旧文件改名 `.bak`，但迁移失败/只读旧名时仍是凭据落位）。
      val configNames: List[String] =
        List(nebflow.shared.Branding.configFileName, nebflow.shared.PathUtil.LegacyConfigFileName).distinct
      val seeds: List[java.nio.file.Path] =
        (dataRoot.resolve("auth.json") :: configNames.map(n => dataRoot.resolve(n))) ++
          filesUnder(dataRoot.resolve("secrets"), 8) ++
          filesUnder(home.resolve(".ssh"), 8)
      seeds.flatMap(inodeKey).toSet

    /**
     * Production policy: the real data root, the PROCESS WORKSPACE's own
     * `.nebflow` directory (= P3, R1: "项目内 `<workspace>/.nebflow`"), and the
     * startup inode snapshot.
     *
     * The workspace namespace is the project's `.nebflow` dir, NOT the
     * workspace/repo root — rooting it at the root classifies every file of
     * the checkout as "the project .nebflow directory" and then denies it
     * (only the `evidence*` subtree is allowlisted), which 403'd every repo file until
     * `tests/smoke.spec.mjs` caught it end to end (2026-09-11, real backend).
     * Rooted at `.nebflow`, repo files fall through to the pattern rules
     * (allowed unless credential-shaped) exactly as R1's P3 intends.
     */
    def standard(): NfPathPolicy =
      val root = canonicalOrSelf(java.nio.file.Paths.get(PathUtil.dataRoot.toString))
      val workspace = canonicalOrSelf(java.nio.file.Paths.get(os.pwd.toString).resolve(".nebflow"))
      NfPathPolicy(root, workspace, scanCredentialInodes(root))

    /** Memoized so the inode scan is a startup cost, not a per-request one. */
    private lazy val standardMemo: NfPathPolicy = standard()

    def memoized(): NfPathPolicy = standardMemo

    /**
     * The policy for the roots that are in force **now**, memoized per root pair
     * (imgref rework r2, 2026-09-18 — the verifier's F1 ②).
     *
     * [[memoized]] freezes the policy at the FIRST call in this JVM. That is the
     * right shape for a process that has exactly one data root for its whole
     * lifetime (production: the root is resolved from `--home` / the environment
     * before the routes are built), but it makes the answer to "would the
     * endpoint serve this path?" depend on **process history** rather than on the
     * file and the roots: a JVM that changes its data root (`PathUtil.setDataRoot`
     * — the test/`--home` redirection every other component follows by using a
     * `def` instead of a `val`, e.g. `paths.scala:223`) would keep judging new
     * files against the OLD root. That is exactly the drift that made
     * `CardModelFaceSpec` green in one run order and red in another.
     *
     * Semantics: re-derive when (and only when) `PathUtil.dataRoot` / the process
     * working directory differ from the pair the cached policy was derived from;
     * the `(dev,ino)` scan therefore stays a once-per-root cost, never a
     * per-call one. Two roots seen in one JVM yield two policies — never one
     * policy wearing the other's roots.
     */
    private val perRootMemo = new java.util.concurrent.ConcurrentHashMap[String, NfPathPolicy]()

    def current(): NfPathPolicy =
      val key = s"${PathUtil.dataRoot.toString}\u0000${os.pwd.toString}"
      perRootMemo.computeIfAbsent(key, _ => standard())

  end NfPathPolicy

  /**
   * Verdict of the shared path judge (C1-5) — the read endpoint and the
   * signing endpoint ask the SAME question through this one function, so a
   * path that cannot be read can never be ticketed.
   */
  enum NfVerdict:
    case Allowed(realPath: java.nio.file.Path, ext: String)
    case Denied(status: Status, reason: String, message: String)

  /**
   * Phase 5 解耦(行为保持重构,2026-09-25):enum 原样迁
   * `nebflow.core.FilePolicyPort.NfDenyLayer`(core 窄端口签名需要该词汇类型;
   * 文档随行)。此处双别名(type + companion term)保持既有引用路径
   * `NfFilePolicy.NfDenyLayer.*`(含通配 import 侧)与逐字行为不变——
   * 判据阶梯本体全部留在本对象,实现不搬。
   */
  type NfDenyLayer = FilePolicyPort.NfDenyLayer
  val NfDenyLayer = FilePolicyPort.NfDenyLayer

  /**
   * C1-4: pure credential judge. `Some(reason)` = refuse with 403.
   *
   * Projection of [[nfCredentialDenyLayer]] (same branches, same order, same
   * messages) — the two can never disagree.
   */
  def nfCredentialDeny(realPath: java.nio.file.Path, policy: NfPathPolicy): Option[String] =
    nfCredentialDenyLayer(realPath, policy).map(_._2)

  /**
   * [[nfCredentialDeny]] with the refusing layer named (see [[NfDenyLayer]]).
   *
   * 🔴 2026-10-07 askuser-attach-align 批（作者 09:35/09:41 两令）：**目录域两个
   * reach 分支整体撤除**——原第一/第二分支（`dataRoot` 白名单首段、项目
   * `.nebflow` 的 `evidence*` 前缀）不再产生拒绝；本函数退化为**纯身份判据**
   * （凭据表两层，即 `nfCredentialIdentityLayer`，零复制直委托）。判据顺序因此
   * 收敛为：凭据身份（403 credential-path）→ R2 inode（403 credential-hardlink）
   * ——见 [[nfVerdictForRealLayer]]。`Namespace` 层词表保留（enum 不动）但阶梯
   * 不再产出；`FileType` 层同批撤除（扩展名门退役，见 [[NfFileAllowedExt]]）。
   *
   * 凭据防线在翻转后**零松动**：`~/.ssh` 族、凭据目录段、凭据形态 basename
   * （`auth.json`/`id_rsa`/`*.pem`…）照拒；`dataRoot` 的 `secrets` 子树、
   * `auth.json`、`nebflow.json`、`~/.ssh` 由 R2 inode 快照照拒（身份层短的以
   * inode 层收口）。
   */
  def nfCredentialDenyLayer(
    realPath: java.nio.file.Path,
    policy: NfPathPolicy
  ): Option[(NfDenyLayer, String)] =
    nfCredentialIdentityLayer(realPath, policy)

  /** The identity part alone — see [[nfCredentialIdentityLayer]]. */
  private def nfCredentialIdentityLayerOnly(
    rp: java.nio.file.Path
  ): Option[(NfDenyLayer, String)] =
    val home = java.nio.file.Paths.get(sys.props.getOrElse("user.home", "/")).toAbsolutePath.normalize()
    val homeRel =
      if rp.startsWith(home) then Some(home.relativize(rp).toString.replace('\\', '/')) else None
    val externalHit = homeRel.exists { rel =>
      val norm = rel.stripPrefix("./")
      NfExternalCredentialEntries.exists(entry => norm == entry || norm.startsWith(entry + "/"))
    }
    if externalHit then Some((NfDenyLayer.Credential, "this path is a known credential location"))
    else
      val segments = (0 until rp.getNameCount).map(i => rp.getName(i).toString).toArray
      val basename = Option(rp.getFileName).map(_.toString).getOrElse("")
      if segments.exists(NfCredentialPathSegments.contains) then
        Some((NfDenyLayer.Credential, "this path traverses a credential directory"))
      else if NfCredentialNamePattern.matches(basename) then
        Some((NfDenyLayer.Credential, "this filename is a known credential shape"))
      else None

  end nfCredentialIdentityLayerOnly

  /**
   * The file's **own identity** — the credential tables (known credential
   * locations, credential directory segments, credential-shaped basenames)
   * asked about a real path WITHOUT any reach question in front of them.
   *
   * 2026-10-07 askuser-attach-align 批增补（作者 09:35/09:41 两令「凭据防线零松动」
   * 的落实腿）：在原根无关表之后，追加**根锚定的 Stand 凭据种子**一问——realpath
   * 落在 `dataRoot` 的 `auth.json` / `nebflow.json` / `secrets` 子树 ⇒ `Credential`。
   * 出因：目录域 reach 撤除后，数据根内这三个凭据落位原本由 reach 分支逐请求兜住，
   * R2 inode 快照只是**启动时**的别名闸；不补这条实时身份问，运行期新建进
   * `secrets` 子树的文件要等重启才进 inode 快照 = 防线松动。本问与
   * `scanCredentialInodes` 的种子集逐项同源（同一常量语义，零第二份表），R2 inode
   * 层继续专责**别名**（硬链接）的捕捉。端口文档「future identity rule that needs
   * a root」预告的正是这一形态：identity 从根无关升级为「根无关表 + 根锚种子」，
   * 调用方零改动。
   *
   * [[nfCredentialDenyLayer]] (= the identity layers since the flip) therefore
   * answers live for every request; no branch of the credential face depends
   * on the startup snapshot any more.
   */
  def nfCredentialIdentityLayer(
    realPath: java.nio.file.Path,
    policy: NfPathPolicy
  ): Option[(NfDenyLayer, String)] =
    nfCredentialIdentityLayerOnly(realPath.toAbsolutePath.normalize()) match
      case hit @ Some(_) => hit
      case None =>
        val rp = realPath.toAbsolutePath.normalize()
        val dr = policy.dataRoot
        if rp.startsWith(dr) then
          val rel = dr.relativize(rp).toString.replace('\\', '/')
          val head = rel.split('/').headOption.getOrElse("")
          // 配置文件名单一源（config-single-source 批 2026-11-05）：canonical 与
          // legacy 两个名字都按凭据身份拒绝——配置文件里就是 apiKey 本体。
          val configNames = Set(
            nebflow.shared.Branding.configFileName,
            nebflow.shared.PathUtil.LegacyConfigFileName
          )
          if head == "secrets" || rel == "auth.json" || configNames.contains(rel) then
            Some(
              (
                NfDenyLayer.Credential,
                "this path is a " + nebflow.shared.Branding.productName +
                  " credential file inside the data directory " +
                  "(auth.json / " + nebflow.shared.Branding.configFileName + " / the secrets subtree)"
              )
            )
          else None
        else None
        end if

  // ────────────────────────────────────────────────────────────────────────
  // 存量根双读（数据根切换批 · 媒体/附件服务面收口，2026-10-20 紧急修复批）
  //
  // 背景：当晚 19:08 数据根迁移把 ~/.nebflow 整树改名 ~/.nebflow-migrated-<ts>
  // （新根 ~/.stand 由迁移脚本克隆落位）。存量消息落库的媒体引用是**旧根字面绝对
  // 路径**（/Users/x/.nebflow/uploads/<sid>/<file>）；迁移后 ~/.nebflow 只剩重建
  // stub ⇒ 字面路径 exists=false ⇒ 本判据 ladder 第一问直接 not-found ⇒ 铸票被拒
  // ⇒ 前端「媒体加载失败」（作者实测 2026-10-20 19:35 截图；单会话 19 条存量附件
  // 同族）。85130dd3 批的 PathUtil.resolveRootRef 双读只覆盖 `~/`-TOKEN 形态的
  // _ref 面（FeishuCredentials / SocialChannels），媒体服务面（本判据）不在其中。
  //
  // 修法（单点）：第一问落空前，若字面路径落在旧根前缀 `<home>/.nebflow/` 之下，
  // 按同尾（relativize 后的 tail）问两个候选——
  //   1. `<dataRoot>/<tail>`   —— resolveRootRef 的字面形态同语义（ref 跟数据根
  //      走）：现役根即迁移克隆落位处，文件在 ⇒ 直接命中（迁移机的常态）；
  //   2. `<home>/.nebflow-migrated-*/<tail>` —— 改名原树兜底（克隆未覆盖或后续
  //      才落盘的残留）；目录名后缀是零填充时间戳 ⇒ 字典序降序 = 最新树优先。
  // 首个「存在且普通文件」的候选顶替字面路径，**继续走原 ladder 不变**（exists/
  // isRegularFile → toRealPath → R2 inode → 凭据身份）：改写后的候选若撞上
  // dataRoot 的 secrets/auth.json/nebflow.json，身份层照拒——防线零松动。
  //
  // 安全边界（🔴 零放宽，逐条）：
  //   · 只有旧根前缀命中的字面路径才改写；其余 not-found 一律照旧 404（禁借双读
  //     漂网——非旧根路径的 tail 永不参与解析）；
  //   · tail 取自已 normalize 的绝对路径（无 `..` 段），候选恒在 dataRoot / 迁移
  //     树**内部**，与旧根的包含关系同构；
  //   · 双读只在判据内部：铸票（POST /api/nf-ticket）与取回（GET /api/nf-file）
  //     同走本函数 ⇒ 同一原始字面解出同一 realpath，票↔realpath 绑定恒成立；
  //     字面路径仍在（老机器根未动）时第一问直接命中，行为逐字节不变。
  //
  // `home` 参数化（默认进程 user.home）纯为 spec 可隔离注入，零 sys.props 改写。
  // ────────────────────────────────────────────────────────────────────────

  /**
   * 存量旧根字面残留 → 现役根/迁移树双读（语义见上块注释）。`None` = 不在旧根
   * 前缀之下，或全部候选都不存在（调用方维持原 404，行为不变）。
   */
  def legacyRootResidual(
    lexical: java.nio.file.Path,
    dataRoot: java.nio.file.Path,
    home: java.nio.file.Path
  ): Option[java.nio.file.Path] =
    val legacyRoot = home.resolve(PathUtil.LegacyHomeDirName).normalize()
    if !lexical.startsWith(legacyRoot) then None
    else
      val tail = legacyRoot.relativize(lexical)
      if tail.toString.isEmpty then None
      else
        val primary = dataRoot.resolve(tail)
        if java.nio.file.Files.exists(primary) && java.nio.file.Files.isRegularFile(primary) then Some(primary)
        else
          migratedTrees(home).iterator
            .map(_.resolve(tail))
            .find(p => java.nio.file.Files.exists(p) && java.nio.file.Files.isRegularFile(p))

  end legacyRootResidual

  /**
   * `<home>/.nebflow-migrated-*` 迁移树清单：目录名后缀为零填充时间戳，字典序
   * 降序 = 最新树优先。best-effort：列目录失败 = 空表（双读退化为现役根一问）。
   */
  private def migratedTrees(home: java.nio.file.Path): List[java.nio.file.Path] =
    val prefix = PathUtil.LegacyHomeDirName + "-migrated-"
    val names =
      try
        val stream = java.nio.file.Files.list(home)
        try
          stream
            .iterator()
            .asScala
            .filter(p => java.nio.file.Files.isDirectory(p))
            .map(p => p.getFileName.toString)
            .filter(_.startsWith(prefix))
            .toList
        finally stream.close()
      catch case _: Throwable => Nil
    names.sorted(Ordering[String].reverse).map(home.resolve(_))

  end migratedTrees

  /** 进程 user.home（判据默认值；spec 注入合成 home 时不用）。 */
  private[gateway] def processHome: java.nio.file.Path =
    java.nio.file.Paths.get(sys.props.getOrElse("user.home", "/"))

  /**
   * C1-5: the single authority for "may this raw path be served?".
   *
   * Chain (plan §3.3; 2026-10-07 askuser-attach-align 撤门后): empty → `~`
   * expansion → lexical normalize → exists/isRegularFile (404) → toRealPath
   * (404) → R2 hard-link inode (403) → `nfCredentialDeny` (403). The former
   * last step "extension taken from the REAL path (400)" was retired with the
   * extension gate (see [[NfFileAllowedExt]]); the served extension is still
   * read from the REAL path for the Allowed verdict (C1-2: a client can no
   * longer pick the served extension by naming a symlink).
   *
   * 存量根双读（2026-10-20 紧急修复批）：第一问（字面 exists/isRegularFile）落空
   * 且字面在旧根前缀下 ⇒ [[legacyRootResidual]] 的同尾候选顶上再问；其余路径的
   * not-found 形态逐字节不变（404 消息里永远是原始字面路径）。
   */
  def nfFileVerdict(
    rawPath: String,
    policy: NfPathPolicy,
    home: java.nio.file.Path = processHome
  ): IO[NfVerdict] =
    if rawPath.trim.isEmpty then
      IO.pure(NfVerdict.Denied(Status.BadRequest, "missing-path", "Missing 'path' parameter"))
    else
      IO.blocking {
        val expanded = PathUtil.expandTilde(rawPath)
        val lexical = java.nio.file.Paths.get(expanded).normalize()
        val probed =
          if java.nio.file.Files.exists(lexical) && java.nio.file.Files.isRegularFile(lexical) then lexical
          else legacyRootResidual(lexical, policy.dataRoot, home).getOrElse(lexical)
        if !java.nio.file.Files.exists(probed) || !java.nio.file.Files.isRegularFile(probed) then
          NfVerdict.Denied(
            Status.NotFound,
            "not-found",
            s"no regular file at $lexical"
          )
        else
          val realTry =
            try Right(probed.toRealPath())
            catch case e: Throwable => Left(e)
          realTry match
            case Left(e) =>
              NfVerdict.Denied(Status.NotFound, "not-found", s"path could not be resolved: ${e.getMessage}")
            case Right(real) =>
              nfVerdictForReal(real, policy) match
                case Some(d) => d
                case None =>
                  val ext = nfRealExtension(real)
                  NfVerdict.Allowed(real, ext)
        end if
      }

  /**
   * The extension a real path is served under — taken from the REAL path, never
   * from the name the client wrote (C1-2: a client can no longer pick the
   * served extension by naming a symlink).
   */
  private def nfRealExtension(real: java.nio.file.Path): String =
    val name = real.toString
    name.lastIndexOf('.') match
      case -1 => ""
      case i => name.substring(i + 1).toLowerCase

  /**
   * R2 as a question a caller can ask on its own: `true` = this real path IS
   * one of the policy's credential inodes (a credential file, or a hard link
   * that shares its inode). Public (imgref rework r2) because the endpoint's
   * ladder SHORT-CIRCUITS at the credential step — a namespace refusal can hide
   * a credential inode — and a caller that honours only some layers must be able
   * to ask the inode layer directly instead of re-implementing it. Same snapshot,
   * same helper: one judgement, no copy.
   */
  def nfCredentialInode(real: java.nio.file.Path, policy: NfPathPolicy): Boolean =
    NfPathPolicy.inodeKey(real).exists(policy.credentialInodes.contains)

  /**
   * The post-`toRealPath` half of [[nfFileVerdict]] — every step that decides on
   * the REAL path, in the shipped order: `nfCredentialDeny` (403 credential-path)
   * → R2 hard-link inode (403 credential-hardlink). `None` = the endpoint would
   * SERVE this real path.
   *
   * 🔴 2026-10-07 askuser-attach-align 批（作者 09:35/09:41 两令）：原第三步
   * 「realpath 上的扩展名（400 file-type）」**整体撤除**——扩展名不再是服务维
   * （Canvas viewer 注册表为准，未注册类型渲染面下载兜底）；原第一步的目录域
   * reach 分支同批撤除（见 [[nfCredentialDenyLayer]]）。保持的判据 = 凭据身份
   * 两层 + R2 inode，fail-closed 语义不变。
   *
   * Extracted verbatim (imgref rework r1, 2026-09-18) so that the tool-side
   * pre-flight gate (`FileRefs.servableByEndpoint`) and the endpoint ask EXACTLY
   * the same question by calling the same function. One function, no copy, no
   * parallel judge.
   *
   * Order is part of the contract: a credential file named directly (or reached
   * through a symlink) must report `credential-path`, not the alias-specific
   * `credential-hardlink`.
   *
   * 🔴 Short-circuit (read this before relying on the layer): the credential
   * step runs FIRST, so a path that is a credential inode can be reported by
   * the identity layer without the inode step ever being asked — a caller that
   * honours only some layers must ask the inode layer itself (see
   * `FileRefs.credentialInodeClean`).
   */
  def nfVerdictForReal(real: java.nio.file.Path, policy: NfPathPolicy): Option[NfVerdict.Denied] =
    nfVerdictForRealLayer(real, policy).map(_._2)

  /**
   * [[nfVerdictForReal]] with the refusing layer named — same order, same
   * reasons, same messages (the entry point above is this function's
   * projection). Extracted in the imgref rework r2 so that a caller which must
   * honour only SOME layers (the inline `data:` leg honours the identity layers
   * and not the reach layer — see `FileRefs.inlineMayTakeOver`) reads the layer
   * from the single source instead of re-implementing the ladder.
   */
  def nfVerdictForRealLayer(
    real: java.nio.file.Path,
    policy: NfPathPolicy
  ): Option[(NfDenyLayer, NfVerdict.Denied)] =
    nfCredentialDenyLayer(real, policy) match
      case Some((layer, reason)) =>
        Some((layer, NfVerdict.Denied(Status.Forbidden, "credential-path", reason)))
      case None =>
        if nfCredentialInode(real, policy) then
          Some(
            (
              NfDenyLayer.CredentialInode,
              NfVerdict.Denied(
                Status.Forbidden,
                "credential-hardlink",
                s"this file is a hard link to a ${nebflow.shared.Branding.productName} credential file"
              )
            )
          )
        else None

  /**
   * The URL-form-tolerant facade over [[nfFileVerdict]] (imgref batch,
   * 2026-09-18 作者令).
   *
   * 作者实证：路径含空格时 ① `%20`/`+` 编码形态被按**字面**去找 ⇒ `not-found`；
   * ② 工具回包计数绿而前端取回腿红 —— 因为工具发的是 `URLEncoder` 的 form 形态
   * （空格 → `+`），而**取回腿**把 `+` 当成字面加号去找一个不存在的文件。
   *
   * 判据：候选形态按 [[nebflow.core.PathParamCodec.candidates]] 的次序（原样 →
   * `%`-解码 → `+`-折成空格）逐个过**同一个** [[nfFileVerdict]]；只有 `not-found`
   * 才落到下一个形态 —— 一个真的存在的文件（包括文件名里真带 `+` 的）永远在原样
   * 形态就命中，所以既有全绿面逐字不动。
   *
   * 🔴 **权限面零让步**：每个候选形态过的是同一份 `nfFileVerdict`（词法归一 →
   * exists/isRegularFile → toRealPath → R2 inode → credential namespace → realpath
   * 上的扩展名），判据全作用在 **realpath** 上 ⇒ 变形形态与直接写入的形态得到同一个
   * realpath、同一份判据，造不出「原串判不住、变形后判得住」的穿透。策略表
   * （`NfDataRootAllowlist` / `NfWorkspaceAllowlistPrefix` / `NfExternalCredentialEntries`
   * / `NfCredentialPathSegments` / `NfCredentialNamePattern`）**本批零改动**。
   *
   * 票据腿同用此函数（`POST /api/nf-ticket` 与 `GET /api/nf-file` 一条口径），所以
   * 铸票用的 realpath 与取回时解出的 realpath 必然一致。
   */
  def nfFileVerdictTolerant(
    rawPath: String,
    policy: NfPathPolicy,
    home: java.nio.file.Path = processHome
  ): IO[NfVerdict] =
    def go(rest: List[String], firstNotFound: Option[NfVerdict]): IO[NfVerdict] =
      rest match
        case Nil =>
          IO.pure(
            firstNotFound
              .getOrElse(NfVerdict.Denied(Status.BadRequest, "missing-path", "Missing 'path' parameter"))
          )
        case form :: tail =>
          nfFileVerdict(form, policy, home).flatMap {
            // Only "the path does not exist" falls through to the next form. A
            // refusal (credential-path / credential-hardlink / file-type) is
            // final — decoding must never shop for a form that gets past a
            // judgement the raw form already failed.
            case d @ NfVerdict.Denied(_, "not-found", _) if tail.nonEmpty => go(tail, firstNotFound.orElse(Some(d)))
            case v => IO.pure(v)
          }
    go(nebflow.core.PathParamCodec.candidates(rawPath), None)

  end nfFileVerdictTolerant

  /**
   * Phase 5 窄端口实现(core ← gateway 倒置):core 工具面(FileRefs)经
   * `nebflow.core.FilePolicyPort` 问的两个问题,判据 = 本对象的同一套函数
   * (零复制、零旁路);policy 自取 `NfPathPolicy.current()`(在役根,不冻结)。
   */
  override def endpointVerdictLayer(
    real: java.nio.file.Path
  ): Option[(NfDenyLayer, String, String)] =
    nfVerdictForRealLayer(real, NfPathPolicy.current())
      .map((layer, denied) => (layer, denied.reason, denied.message))

  override def credentialInodeHit(real: java.nio.file.Path): Boolean =
    nfCredentialInode(real, NfPathPolicy.current())

  /**
   * The identity layer alone (see the port's doc). Same tables, same branch
   * order, same messages as the ladder's credential step — since the
   * 2026-10-07 domain flip ([[nfCredentialDenyLayer]] = the identity layers
   * only) the two ARE one judgement; the port member predates the flip and is
   * kept for the callers that name the identity question explicitly.
   */
  override def credentialIdentityLayer(
    real: java.nio.file.Path
  ): Option[(NfDenyLayer, String)] =
    nfCredentialIdentityLayer(real, NfPathPolicy.current())

end NfFilePolicy
