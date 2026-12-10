package nebflow.core.wiki

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import nebflow.core.NeblinkServicePort
import nebflow.core.project.{ProjectDef, ProjectOrigin, ProjectStore}
import nebflow.core.tools.RemoteExecutor
import nebflow.shared.{NebflowLogger, PathUtil}

import scala.collection.mutable.ListBuffer

/**
 * Wiki graph service — turns every registered project's document vault
 * (Obsidian-compatible) into per-project document graphs (#744-B multi-vault).
 *
 * Vault registration is DISCOVERY-BASED, zero-config (#744-B 设计 §1): a
 * project's vault root is resolved by [[ProjectStore.localVault]] — the
 * project's REGISTRATION dir vault `projects/<name>/.stand/docs` (author ruling
 * 2026-11-03: docs live next to project.json, not in the project workspace
 * repo), falling back to the workspace `docs/` dir for not-yet-migrated
 * projects. Mounting the project registers its vault; unmount/archive hides it
 * (`ProjectStore.list` is the single source). Sub-project hierarchy is
 * convention-based too: any direct child `SUB/docs` directory inside a vault is
 * a sub
 * vault (recursive, depth-capped), discovered at scan time — no new fields on
 * project.json.
 *
 * Home-awareness: the vault lives under the DATA ROOT (registration dir), while
 * a project's `workspace` is an absolute path anywhere on disk — the two are
 * distinct precisely because knowledge documents are ledger-side (brain side),
 * not repo-side. Remote (device-origin) projects keep the workspace-relative
 * `docs/` probe on the peer: their registration dir vault is still the host's
 * ledger one, but the peer vault is what the user sees on that device.
 *
 * Cross-device: a project whose `origin.device` points at a peer is scanned
 * ON the peer over the existing `FileTransfer scope=browse` channel
 * (`RemoteExecutor.transferListScoped` / `transferGetScoped` — P2P first,
 * relay fallback; the peer's own egress whitelist already admits its
 * registered project workspaces). A peer that is offline or refuses degrades
 * that project to a single stub node — visible in the graph, never silent.
 * Remote sub-vault detection is best-effort one level (list the vault root's
 * dirs, probe `<sub>/docs`); a failed probe means "no sub vault", never an error.
 *
 * Data isolation (#744-B 设计 §2): every vault scans into its own
 * `VaultScan`, cached under its own key (`merged` | `p:<project>` |
 * `p:<project>|v:<vault-rel>`) for [[CacheTtlMs]] so rapid tab/switcher
 * changes do not re-walk vaults. `graph(None)` keeps the pre-#744-B merged
 * response byte-for-byte. Cross-vault links resolve to `external=true`
 * placeholders — counted in stats, never drawn, never broken-link entries.
 * `project="__user__"` is the C-batch user-history-graph reserved value and
 * returns an empty view placeholder until that batch lands.
 */
class WikiService(neblinkService: Option[NeblinkServicePort] = None):

  private val logger = NebflowLogger.forName("nebflow.wiki")

  private val CacheTtlMs = 30_000L

  /** Remote per-vault fetch caps — bounded work per graph build. */
  val MaxRemoteFiles = 300
  val MaxRemoteAttachments = 200
  val MaxRemoteDocBytes = WikiIndex.MaxDocBytes

  /**
   * Sub-vault discovery budgets (#744-B) — a runaway nesting must not stall
   * a graph request. Depth counts nested `SUB/docs` levels BELOW the root.
   */
  val MaxSubVaultDepth = 3
  val MaxSubVaultsPerVault = 32
  val MaxRemoteSubVaultProbe = 16

  /**
   * Binary viewer extensions — remote-doc returns base64 for these so the
   * frontend can open them from a blob URL (literature PDFs, figures).
   */
  private val BinaryDocExtensions: Set[String] = Set(
    ".pdf",
    ".docx",
    ".pptx",
    ".xlsx",
    ".epub",
    ".png",
    ".jpg",
    ".jpeg",
    ".gif",
    ".webp",
    ".svg",
    ".mp4",
    ".webm",
    ".mov",
    ".mp3",
    ".wav"
  )

  private val cacheState =
    new java.util.concurrent.atomic.AtomicReference[Map[String, (Long, Json)]](Map.empty)
  private val building = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** 远程扫描退避账本（条目 4）：key = `设备|工作区路径`，账目语义见 [[WikiService.ScanGateEntry]]。 */
  private val scanGates =
    new java.util.concurrent.ConcurrentHashMap[String, WikiService.ScanGateEntry]()

  // ── Public surface ───────────────────────────────────────────────

  /**
   * Graph for one view, TTL-cached per view key:
   *   `project = None`                      → merged graph over every project's ROOT vault
   *                                             (pre-#744-B response shape, byte-compatible);
   *   `project = Some(name), vault = None`  → that project's root vault + childVaults;
   *   `project = Some(name), vault = Some(rel)` → drill-in to a sub vault (breadcrumb back);
   *   `project = Some("__user__")`          → C-batch reserved placeholder (empty view).
   * Concurrent cache misses are serialized with an atomic builder flag — a loser
   * keeps its previous snapshot for that view (or an empty shell on the first
   * race); the UI refresh re-issues.
   */
  def graph(project: Option[String] = None, vault: Option[String] = None, force: Boolean = false): IO[Json] =
    val key = cacheKey(project, vault)
    IO(System.currentTimeMillis()).flatMap { now =>
      val cache = cacheState.get()
      cache.get(key) match
        case Some((at, json)) if !force && now - at < CacheTtlMs => IO.pure(json)
        case _ if !building.compareAndSet(false, true) =>
          // Another build is in flight — serve the previous snapshot of THIS
          // view (or an empty shell on the very first race); the UI re-issues.
          IO.pure(cache.get(key).map(_._2).getOrElse(emptyView(project, vault)))
        case _ =>
          build(project, vault)
            .map { json =>
              cacheState.set(cacheState.get() + (key -> (System.currentTimeMillis(), json)))
              json
            }
            .handleErrorWith(e =>
              IO(logger.errorSync(s"wiki: graph build failed (${key}): ${msgOf(e)}")) *>
                IO.pure(emptyView(project, vault))
            )
            .guarantee(IO(building.set(false)))
      end match
    }

  end graph

  /**
   * Create the project's vault (`<ledger>/attachments`, idempotent). Canonical
   * write face = the project's registration dir vault
   * ([[ProjectStore.ledgerDocsDir]]: `projects/<name>/.stand/docs`, author
   * ruling 2026-11-03) — never the workspace `docs/` dir.
   */
  private val termWriteLock = new Object()

  /**
   * Create (or idempotently return) a glossary term in `<dataRoot>/projects/<project>/.stand/docs/GLOSSARY.md`.
   * - Term length must be 1..100 trimmed characters (>100 returns `TooLong` without writing).
   * - Case-insensitive and same-slug duplicates are skipped idempotently (`existed: true, created: false`).
   * - Auto-initializes the project's `.stand/docs/` vault when absent.
   * - Invalidates in-memory graph cache and triggers an asynchronous `terms.db` rebuild.
   */
  def createTerm(
    project: String,
    term: String,
    definition: String,
    sourcePath: Option[String] = None
  ): IO[Either[WikiService.CreateTermError, Json]] =
    val cleanProj = project.trim
    val cleanTerm = WikiService.sanitizeSingleLine(term)
    val cleanDef = WikiService.sanitizeDefinition(definition)
    if cleanProj.isEmpty then IO.pure(Left(WikiService.CreateTermError.BadRequest("project is required")))
    else if cleanTerm.isEmpty then IO.pure(Left(WikiService.CreateTermError.BadRequest("term is required")))
    else if cleanTerm.length > WikiService.MaxAutoTermLength then
      IO.pure(
        Left(
          WikiService.CreateTermError.TooLong(
            cleanTerm.length,
            WikiService.MaxAutoTermLength
          )
        )
      )
    else if cleanDef.isEmpty then IO.pure(Left(WikiService.CreateTermError.BadRequest("definition is required")))
    else
      ProjectStore.load(cleanProj).flatMap {
        case None =>
          IO.pure(Left(WikiService.CreateTermError.BadRequest(s"project '$cleanProj' not found")))
        case Some(pd) if !ProjectStore.isLocalDevice(pd) =>
          IO.pure(
            Left(
              WikiService.CreateTermError.BadRequest(
                s"project '$cleanProj' lives on device '${deviceOf(pd)}' — create terms on that device"
              )
            )
          )
        case Some(pd) =>
          val vault = ProjectStore.ledgerDocsDir(pd.name)
          val slug = WikiService.termSlug(cleanTerm)
          val anchor = s"#^term-$slug"
          val rel = "GLOSSARY.md"
          val _ = sourcePath // reserved for future provenance; all project docs land in GLOSSARY.md
          IO.blocking {
            termWriteLock.synchronized {
              os.makeDir.all(vault / WikiIndex.AttachmentsDirName)
              val glossaryFile = vault / rel
              val existingContent =
                if os.exists(glossaryFile) then os.read(glossaryFile)
                else ""
              val existingTerms =
                if existingContent.nonEmpty then
                  WikiIndex.termsOf(rel, WikiIndex.parseDoc(rel, existingContent))
                else Nil
              val key = cleanTerm.toLowerCase
              val duplicate = existingTerms.find { t =>
                WikiIndex.termKeys(t).contains(key) || t.anchor.equalsIgnoreCase(anchor)
              }
              duplicate match
                case Some(hit) =>
                  val hitSlug = hit.anchor.stripPrefix("#^term-").stripPrefix("#^")
                  Right(
                    Json.obj(
                      "created" -> false.asJson,
                      "existed" -> true.asJson,
                      "term" -> Json.obj(
                        "name" -> hit.name.asJson,
                        "definition" -> hit.definition.asJson,
                        "slug" -> hitSlug.asJson,
                        "rel" -> hit.rel.asJson,
                        "anchor" -> hit.anchor.asJson,
                        "project" -> pd.name.asJson
                      )
                    )
                  )
                case None =>
                  val line = s"- $cleanTerm — $cleanDef #proj/${pd.name} ^term-$slug\n"
                  val header =
                    if os.exists(glossaryFile) && existingContent.nonEmpty then
                      if existingContent.endsWith("\n") then existingContent else existingContent + "\n"
                    else
                      s"""---
                         |type: glossary
                         |status: active
                         |---
                         |
                         |# Glossary
                         |
                         |""".stripMargin
                  val nextContent = header + line
                  val tmpFile = vault / s".GLOSSARY.md.tmp-${java.util.UUID.randomUUID().toString.take(8)}"
                  try
                    os.write.over(tmpFile, nextContent)
                    os.move(tmpFile, glossaryFile, replaceExisting = true, atomicMove = true)
                  catch
                    case _: Throwable =>
                      os.write.over(glossaryFile, nextContent)
                      if os.exists(tmpFile) then os.remove(tmpFile)
                  Right(
                    Json.obj(
                      "created" -> true.asJson,
                      "existed" -> false.asJson,
                      "term" -> Json.obj(
                        "name" -> cleanTerm.asJson,
                        "definition" -> cleanDef.asJson,
                        "slug" -> slug.asJson,
                        "rel" -> rel.asJson,
                        "anchor" -> anchor.asJson,
                        "project" -> pd.name.asJson
                      )
                    )
                  )
              end match
            }
          }.flatMap { res =>
            res match
              case Right(json) if json.hcursor.downField("created").as[Boolean].getOrElse(false) =>
                invalidateProjectCache(pd.name)
                triggerAsyncTermsRebuild() *> IO.pure(res)
              case _ => IO.pure(res)
          }.handleErrorWith(e => IO.pure(Left(WikiService.CreateTermError.BadRequest(msgOf(e)))))
      }

  private def invalidateProjectCache(projectName: String): Unit =
    cacheState.updateAndGet { m =>
      m.filterNot { case (k, _) =>
        k == "merged" || k == s"p:$projectName" || k.startsWith(s"p:$projectName|")
      }
    }
    ()

  private def triggerAsyncTermsRebuild(): IO[Unit] =
    IO.blocking {
      val dr = PathUtil.dataRoot
      val dbPath = TermsEngine.resolveDbPath(dr, None)
      TermsEngine.rebuild(dr, dbPath, None, None, None)
      ()
    }.handleErrorWith(e => IO(logger.warnSync(s"wiki: async terms.db rebuild skipped: ${msgOf(e)}")))
      .start
      .void

  def ensureVault(project: String): IO[Either[String, Json]] =
    ProjectStore.load(project).flatMap {
      case None => IO.pure(Left(s"project '$project' not found"))
      case Some(pd) if !ProjectStore.isLocalDevice(pd) =>
        IO.pure(Left(s"project '$project' lives on device '${deviceOf(pd)}' — create the vault on that device"))
      case Some(pd) =>
        val vault = ProjectStore.ledgerDocsDir(pd.name)
        IO.blocking {
          val existed = os.exists(vault)
          os.makeDir.all(vault / WikiIndex.AttachmentsDirName)
          Right(
            Json.obj(
              "project" -> project.asJson,
              "vault" -> vault.toString.asJson,
              "existed" -> existed.asJson
            )
          )
        }.handleErrorWith(e => IO.pure(Left(msgOf(e))))
    }

  // ── View dispatch ────────────────────────────────────────────────

  private def cacheKey(project: Option[String], vault: Option[String]): String =
    project match
      case None => "merged"
      case Some(p) if p == UserHistoryProject => "user-history"
      case Some(p) => vault.fold(s"p:$p")(v => s"p:$p|v:$v")

  /** C-batch reserved project value — user-history graph lands there later. */
  val UserHistoryProject = "__user__"

  private def build(project: Option[String], vault: Option[String]): IO[Json] =
    project match
      case Some(p) if p == UserHistoryProject => IO.pure(userHistoryPlaceholder)
      case Some(p) =>
        ProjectStore.load(p).flatMap {
          case None => IO.pure(notFoundView(p, vault))
          case Some(pd) =>
            vault match
              case None => buildProjectRootView(pd)
              case Some(rel) if !isSafeVaultRel(rel) => IO.pure(badVaultView(p, rel))
              case Some(rel) => buildVaultView(pd, rel)
        }
      case None => buildMerged

  /** Vault-rel whitelist: forward-slash segments, no "..", no empties, no abs. */
  private def isSafeVaultRel(rel: String): Boolean =
    rel.nonEmpty && !rel.startsWith("/") && !rel.startsWith("\\") &&
      rel.split('/').forall(s => s.nonEmpty && s != "." && s != "..")

  /**
   * Segments of a root-vault-relative vault rel BELOW the root vault:
   * "docs" → Nil, "sub/docs" → Vector("sub", "docs"), "a/docs/b/docs" →
   * Vector("a", "docs", "b", "docs"). Single join point for the "docs" root
   * segment (folder for vault paths, string namespace for rels elsewhere).
   */
  private def vaultRelSegments(rel: String): Vector[String] =
    val r = if rel == WikiIndex.VaultDirName then "" else rel.stripPrefix(WikiIndex.VaultDirName + "/")
    r.split('/').filter(_.nonEmpty).toVector

  // ── Merged view (pre-#744-B shape, byte-compatible) ──────────────

  private def buildMerged: IO[Json] =
    ProjectStore.list().flatMap { defs =>
      // Local projects scan first (fast, direct disk); remote projects after —
      // remote legs are network calls and each is individually fault-isolated.
      val local = defs.filter(pd => ProjectStore.isLocalDevice(pd))
      val remote = defs.filterNot(pd => ProjectStore.isLocalDevice(pd))
      local.traverse(scanLocalRootProject).flatMap { localScans =>
        remote.traverse(scanRemoteRootProject).map { remoteScans =>
          assembleMerged(localScans ++ remoteScans)
        }
      }
    }

  private def assembleMerged(scans: List[ProjectScan]): Json =
    val nodes = scans.flatMap(s => s.scan.nodes.map(WikiIndex.nodeJson))
    val edges = scans.flatMap(s => s.scan.edges.map(WikiIndex.edgeJson))
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "projects" -> scans.map { s =>
        Json.obj(
          "name" -> s.name.asJson,
          "device" -> s.device.asJson,
          "workspace" -> s.workspace.asJson,
          "vault" -> s.vault.asJson,
          "docCount" -> s.scan.nodes.count(n => !n.stub).asJson,
          "error" -> s.error.map(_.asJson).getOrElse(Json.Null),
          "stub" -> s.stubProject.asJson
        )
      }.asJson,
      "nodes" -> nodes.asJson,
      "edges" -> edges.asJson
    )
  end assembleMerged

  // ── Per-project views (#744-B) ───────────────────────────────────

  /** Root-vault view of one project: its own scan + childVaults aggregates. */
  private def buildProjectRootView(pd: ProjectDef): IO[Json] =
    buildVaultView(pd, WikiIndex.VaultDirName)

  /**
   * One vault's isolated graph. Scans THIS vault plus (for external
   * classification) the rel sets of the project's OTHER vaults — the other
   * vaults are LISTED, not parsed (only this vault's documents are read).
   */
  private def buildVaultView(pd: ProjectDef, vaultRel: String): IO[Json] =
    if ProjectStore.isLocalDevice(pd) then buildLocalVaultView(pd, vaultRel)
    else buildRemoteVaultView(pd, vaultRel)

  private def buildLocalVaultView(pd: ProjectDef, vaultRel: String): IO[Json] =
    val device = deviceOf(pd)
    IO.blocking {
      // vaultRel namespace = ROOT-VAULT-relative ("docs" = the root vault,
      // "sub/docs" = <rootVault>/sub/docs — a sub vault lives INSIDE the root
      // vault, #744-B 设计 §1). Segments below the root vault (the root
      // segment itself is already folded in), each validated no-'/' by /.
      //
      // 落位（作者令 2026-11-03）：root vault = 项目注册目录下的 `.stand/docs`
      // （[[ProjectStore.localVault]] 读面兼容解析；namespace 仍以 "docs" 为根段，
      // 前端口径与 rel 通道零变化）。
      val rootVault = ProjectStore.localVault(pd)
      val vault = vaultRelSegments(vaultRel).foldLeft(rootVault)(_ / _)
      // Sub-vault aggregates: rels are ROOT-vault-relative; the direct children
      // of THIS vault are the ones exactly one `<sub>/docs` pair deeper
      // (root "docs" is itself the pair's tail segment, so its children sit at
      // below-depth 2; deeper levels add 2 per hop).
      val allChildren =
        if os.isDir(rootVault) then discoverLocalSubVaults(rootVault)
        else Nil
      val below = vaultRelSegments(vaultRel)
      val children = allChildren.filter { c =>
        val cBelow = vaultRelSegments(c.rel)
        cBelow.length == below.length + 2 && cBelow.startsWith(below)
      }
      // Sibling/ancestor rel sets for external classification (listing only —
      // only THIS vault's documents are parsed). srel is root-vault-relative.
      val siblingRels = allLocalVaultRels(rootVault)
        .filterNot(_ == vaultRel)
        .flatMap { srel =>
          val sv = vaultRelSegments(srel).foldLeft(rootVault)(_ / _)
          val rels = listVaultFiles(sv, WikiIndex.DocExtensions)
            .take(WikiIndex.MaxFilesPerVault)
            .map(_.relativeTo(sv).toString.replace('\\', '/'))
          rels ++ rels.map(r => s"$srel/$r")
        }
        .toSet
      if !os.isDir(vault) then
        Json.obj(
          "generatedAt" -> System.currentTimeMillis().asJson,
          "view" -> viewJson(pd, vaultRel),
          "projects" -> Json.arr(),
          "childVaults" -> Json.arr(),
          "nodes" -> Json.arr(),
          "edges" -> Json.arr(),
          "stats" -> zeroStats.asJson,
          "error" -> s"vault '$vaultRel' not found".asJson,
          "stub" -> true.asJson
        )
      else
        // Prune THIS view's child vault roots from the walk (relativized to
        // the vault being scanned; root children carry no "docs/" prefix, so
        // stripPrefix is a no-op there and the root-relative rel is right).
        val skipRels = children.map(_.rel.stripPrefix(vaultRel + "/")).toSet
        val scan = scanLocalVaultDir(pd.name, device, vault, vaultRel, skipRels)
        val classified = WikiIndex.classifyExternals(scan, siblingRels)
        assembleVaultView(pd, vaultRel, classified, children, None)
      end if
    }.handleErrorWith(e =>
      // Swallowed errors must stay visible: the degraded view carries the
      // message in its `error` field, the log keeps the stack face.
      IO(logger.errorSync(s"wiki: local vault view '${pd.name}/$vaultRel' degraded: ${msgOf(e)}")) *>
        IO.pure(vaultErrorView(pd, vaultRel, msgOf(e)))
    )

  end buildLocalVaultView

  private def buildRemoteVaultView(pd: ProjectDef, vaultRel: String): IO[Json] =
    val wsPath = pd.origin.map(_.path).getOrElse(pd.workspace)
    // vaultRel is root-vault-relative (same namespace as the local face):
    // "docs" = <origin>/docs, "sub/docs" = <origin>/docs/sub/docs.
    val vaultPath =
      if vaultRel == WikiIndex.VaultDirName then joinRemote(wsPath, WikiIndex.VaultDirName)
      else joinRemote(joinRemote(wsPath, WikiIndex.VaultDirName), vaultRel)
    // Best-effort one-level child-vault probe (design §1); a failed probe means
    // "no sub vaults" — never an error.
    val childrenIO: IO[List[WikiIndex.ChildVault]] =
      if vaultRel != WikiIndex.VaultDirName then IO.pure(Nil)
      else probeRemoteSubVaults(deviceOf(pd), vaultPath)
    scanRemoteVault(pd, vaultRel, vaultPath).flatMap { case (scan, scanErr) =>
      childrenIO.map { children =>
        assembleVaultView(pd, vaultRel, scan, children, scanErr)
      }
    }

  end buildRemoteVaultView

  private def assembleVaultView(
    pd: ProjectDef,
    vaultRel: String,
    scan: WikiIndex.VaultScan,
    children: List[WikiIndex.ChildVault],
    error: Option[String]
  ): Json =
    val isRoot = vaultRel == WikiIndex.VaultDirName
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "view" -> viewJson(pd, vaultRel),
      "projects" -> Json.arr(
        Json.obj(
          "name" -> pd.name.asJson,
          "device" -> deviceOf(pd).asJson,
          "workspace" -> pd.workspace.asJson,
          "vault" -> vaultRel.asJson,
          "docCount" -> scan.nodes.count(n => !n.stub).asJson,
          "error" -> error.map(_.asJson).getOrElse(Json.Null),
          "stub" -> false.asJson
        )
      ),
      "childVaults" -> children
        .map(c =>
          Json.obj(
            "name" -> c.name.asJson,
            "rel" -> c.rel.asJson,
            "docCount" -> c.docCount.asJson
          )
        )
        .asJson,
      "nodes" -> scan.nodes.map(WikiIndex.nodeJson).asJson,
      "edges" -> scan.edges.map(WikiIndex.edgeJson).asJson,
      "stats" -> statsJson(scan).asJson,
      "error" -> error.map(_.asJson).getOrElse(Json.Null),
      "stub" -> false.asJson,
      // Merged-view consumers ignore these; the single-view panel reads them.
      "workspace" -> pd.workspace.asJson,
      "vault" -> vaultRel.asJson,
      "rootVault" -> isRoot.asJson
    )

  end assembleVaultView

  private def statsJson(scan: WikiIndex.VaultScan): Json =
    val externalNodes = scan.nodes.filter(_.external).map(_.id).toSet
    val externalEdges = scan.edges.count(e => externalNodes.contains(e.to))
    val totalEdges = scan.edges.length
    Json.obj(
      "docs" -> scan.nodes.count(n => !n.stub).asJson,
      "attachments" -> scan.nodes.count(n => !n.stub && n.kind == "attachment").asJson,
      "edges" -> (totalEdges - externalEdges).asJson,
      "unresolved" -> scan.edges
        .count(e => !externalNodes.contains(e.to) && scan.nodes.exists(n => n.id == e.to && n.stub))
        .asJson,
      "crossVault" -> externalEdges.asJson
    )

  private val zeroStats: Json = Json.obj(
    "docs" -> 0.asJson,
    "attachments" -> 0.asJson,
    "edges" -> 0.asJson,
    "unresolved" -> 0.asJson,
    "crossVault" -> 0.asJson
  )

  private def viewJson(pd: ProjectDef, vaultRel: String): Json =
    Json.obj(
      "project" -> pd.name.asJson,
      "vault" -> vaultRel.asJson,
      "breadcrumb" -> breadcrumbOf(pd.name, vaultRel).asJson
    )

  /** Root "docs" + one entry per nested sub vault, outermost first. */
  private def breadcrumbOf(project: String, vaultRel: String): List[Json] =
    val segs = vaultRel.split('/').toList
    // segs = "docs" or "sub1" "docs" "sub2" "docs" ... — pairs of (subName, docs).
    val crumbs = ListBuffer(Json.obj("name" -> project.asJson, "vault" -> WikiIndex.VaultDirName.asJson))
    var i = 0
    var acc = ListBuffer.empty[String]
    while i + 1 < segs.length do
      acc += segs(i)
      crumbs += Json.obj(
        "name" -> segs(i).asJson,
        "vault" -> (acc.toList :+ WikiIndex.VaultDirName).mkString("/").asJson
      )
      i += 2
    crumbs.toList

  private def vaultErrorView(pd: ProjectDef, vaultRel: String, err: String): Json =
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "view" -> viewJson(pd, vaultRel),
      "projects" -> Json.arr(),
      "childVaults" -> Json.arr(),
      "nodes" -> Json.arr(),
      "edges" -> Json.arr(),
      "stats" -> zeroStats.asJson,
      "error" -> err.asJson,
      "stub" -> true.asJson
    )

  private def notFoundView(project: String, vault: Option[String]): Json =
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "view" -> Json.obj(
        "project" -> project.asJson,
        "vault" -> vault.getOrElse(WikiIndex.VaultDirName).asJson,
        "breadcrumb" -> Json.arr()
      ),
      "projects" -> Json.arr(),
      "childVaults" -> Json.arr(),
      "nodes" -> Json.arr(),
      "edges" -> Json.arr(),
      "stats" -> zeroStats.asJson,
      "error" -> s"project '$project' not found".asJson,
      "stub" -> true.asJson
    )

  private def badVaultView(project: String, rel: String): Json =
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "view" -> Json.obj(
        "project" -> project.asJson,
        "vault" -> rel.asJson,
        "breadcrumb" -> Json.arr()
      ),
      "projects" -> Json.arr(),
      "childVaults" -> Json.arr(),
      "nodes" -> Json.arr(),
      "edges" -> Json.arr(),
      "stats" -> zeroStats.asJson,
      "error" -> s"invalid vault path '$rel'".asJson,
      "stub" -> true.asJson
    )

  private val userHistoryPlaceholder: Json = Json.obj(
    "generatedAt" -> System.currentTimeMillis().asJson,
    "view" -> Json.obj(
      "project" -> UserHistoryProject.asJson,
      "vault" -> Json.Null,
      "breadcrumb" -> Json.arr()
    ),
    "projects" -> Json.arr(),
    "childVaults" -> Json.arr(),
    "nodes" -> Json.arr(),
    "edges" -> Json.arr(),
    "stats" -> zeroStats.asJson,
    "error" -> Json.Null,
    "stub" -> false.asJson,
    "reserved" -> true.asJson // C-batch hook: user-history graph plugs in here
  )

  private def emptyView(project: Option[String], vault: Option[String]): Json =
    Json.obj(
      "generatedAt" -> System.currentTimeMillis().asJson,
      "view" -> Json.obj(
        "project" -> project.map(_.asJson).getOrElse(Json.Null),
        "vault" -> vault.map(_.asJson).getOrElse(Json.Null),
        "breadcrumb" -> Json.arr()
      ),
      "projects" -> Json.arr(),
      "childVaults" -> Json.arr(),
      "nodes" -> Json.arr(),
      "edges" -> Json.arr()
    )

  // ── Local vault scanning ─────────────────────────────────────────

  private def deviceOf(pd: ProjectDef): String =
    ProjectStore.effectiveDevice(pd)

  private def workspacePath(pd: ProjectDef): os.Path =
    os.Path(pd.workspace, PathUtil.dataRoot)

  final case class ProjectScan(
    name: String,
    device: String,
    workspace: String,
    vault: String,
    scan: WikiIndex.VaultScan,
    error: Option[String],
    stubProject: Boolean
  )

  private def scanLocalRootProject(pd: ProjectDef): IO[ProjectScan] =
    val device = deviceOf(pd)
    val ws = workspacePath(pd)
    // 落位（作者令 2026-11-03）：vault 根 = 注册目录 `.stand/docs`；未迁移项目
    // 经 [[ProjectStore.localVault]] 回落到 workspace `docs/`（读面兼容）。
    val vault = ProjectStore.localVault(pd)
    IO.blocking {
      if !os.isDir(vault) then
        ProjectScan(
          pd.name,
          device,
          ws.toString(),
          vault.toString(),
          emptyStubScan(pd.name, device),
          None,
          stubProject = true
        )
      else
        // Root vault scan prunes discovered sub-vault dirs (they are separate graphs).
        val subRels = discoverLocalSubVaults(vault).map(_.rel).toSet
        val scan = scanLocalVaultDir(pd.name, device, vault, WikiIndex.VaultDirName, subRels)
        ProjectScan(pd.name, device, ws.toString(), vault.toString(), scan, None, stubProject = false)
    }.handleErrorWith(e =>
      IO.pure(
        ProjectScan(
          pd.name,
          device,
          ws.toString(),
          vault.toString(),
          emptyStubScan(pd.name, device),
          Some(msgOf(e)),
          stubProject = true
        )
      )
    )

  end scanLocalRootProject

  /**
   * Scan ONE local vault directory into a VaultScan. `skipRels` = vault-relative
   * dir paths that are sub-vault roots — pruned from the walk so a parent
   * graph never absorbs its children's documents (per-vault isolation).
   */
  private def scanLocalVaultDir(
    project: String,
    device: String,
    vault: os.Path,
    vaultRel: String,
    skipRels: Set[String]
  ): WikiIndex.VaultScan =
    val docs = ListBuffer.empty[(String, String)]
    val warnings = ListBuffer.empty[String]
    listVaultFiles(vault, WikiIndex.DocExtensions, skipRels).foreach { f =>
      val rel = f.relativeTo(vault).toString.replace('\\', '/')
      if os.size(f) > WikiIndex.MaxDocBytes then warnings += s"$rel exceeds ${WikiIndex.MaxDocBytes} bytes — skipped"
      else
        try docs += ((rel, os.read(f)))
        catch case e: Exception => warnings += s"$rel unreadable: ${msgOf(e)}"
    }
    // Attachments: rel paths only — literature PDFs, figures, datasets.
    // Content is never read here; the canvas opens them on click.
    val attachments = listVaultFiles(vault, WikiIndex.AttachmentExtensions, skipRels)
      .map(_.relativeTo(vault).toString.replace('\\', '/'))
      .take(WikiIndex.MaxFilesPerVault)
    WikiIndex.buildVaultScan(project, device, docs.toList, attachments.toList)

  end scanLocalVaultDir

  /**
   * Discover sub-vaults (`<name>/docs/` direct children, recursively) of a
   * LOCAL vault. Bounded by [[MaxSubVaultDepth]] / [[MaxSubVaultsPerVault]];
   * `rel`s are relative to the ROOT vault ("sub/docs", "a/docs/b/docs", …).
   */
  private def discoverLocalSubVaults(rootVault: os.Path): List[WikiIndex.ChildVault] =
    val out = ListBuffer.empty[WikiIndex.ChildVault]
    def walk(vault: os.Path, prefix: List[String], depth: Int): Unit =
      if depth < MaxSubVaultDepth && out.sizeIs < MaxSubVaultsPerVault && os.isDir(vault) then
        os.list(vault)
          .filter(p => os.isDir(p) && !os.isLink(p))
          .foreach { sub =>
            val subDocs = sub / WikiIndex.VaultDirName
            if os.isDir(subDocs) && out.sizeIs < MaxSubVaultsPerVault then
              val rel = (prefix :+ sub.last :+ WikiIndex.VaultDirName).mkString("/")
              val docCount = listVaultFiles(subDocs, WikiIndex.DocExtensions, Set.empty).length
              out += WikiIndex.ChildVault(name = sub.last, rel = rel, docCount = docCount)
              walk(subDocs, prefix :+ sub.last :+ WikiIndex.VaultDirName, depth + 1)
          }
    walk(rootVault, Nil, 0)
    out.toList

  end discoverLocalSubVaults

  /** Every vault rel of a local root vault (root + sub vaults) — listing only. */
  private def allLocalVaultRels(rootVault: os.Path): List[String] =
    if !os.isDir(rootVault) then Nil
    else WikiIndex.VaultDirName +: discoverLocalSubVaults(rootVault).map(_.rel)

  // ── Remote vault scanning ────────────────────────────────────────

  /**
   * Remote ROOT vault scan: list the peer's `<workspace>/docs` (plus its
   * `attachments/` folder, best-effort), then pull each document through the
   * scoped browse channel and parse it locally. Any failure (peer offline,
   * refused, egress-denied) degrades to a stub project node.
   */
  private def scanRemoteRootProject(pd: ProjectDef): IO[ProjectScan] =
    val device = deviceOf(pd)
    val wsPath = pd.origin.map(_.path).getOrElse(pd.workspace)
    val vaultPath = joinRemote(wsPath, WikiIndex.VaultDirName)
    RemoteExecutor.current match
      case None =>
        IO.pure(
          ProjectScan(
            pd.name,
            device,
            wsPath,
            vaultPath,
            emptyStubScan(pd.name, device),
            Some("peer channel not initialized"),
            stubProject = true
          )
        )
      case Some(executor) =>
        val gateKey = s"$device|$wsPath"
        // ── 在线门控＋退避（条目 4）：判定在本扫描层入口；transfer 层语义零触碰。
        // 新鲜度判据与 /neblink/status badge 同源（PeerInfo.lastSeen + syncIntervalSec）。
        val freshWindowSec: IO[Long] = neblinkService.fold(IO.pure(45L))(_.syncIntervalSec.map(_.toLong))
        val gate: IO[(WikiService.GateDecision, Boolean)] =
          for
            roster <- peers
            now <- IO(System.currentTimeMillis())
            winSec <- freshWindowSec
            fresh = RemoteExecutor
              .resolvePeer(device, roster)
              .toOption
              .exists(p => p.lastSeen > 0 && now - p.lastSeen < winSec * 1000L)
            decision = WikiService.gateDecide(Option(scanGates.get(gateKey)), fresh, now)
          yield (decision, fresh)
        gate.flatMap { (decision, fresh) =>
          decision match
            case WikiService.QuietSkip(reason) =>
              // 静音开关：不拨号、日志只 DEBUG；stub 照出（error 字段保留原因，图面可见）。
              IO(logger.debugSync(s"wiki: remote scan for '${pd.name}' on '$device' skipped: $reason")) *>
                IO.pure(
                  ProjectScan(
                    pd.name,
                    device,
                    wsPath,
                    vaultPath,
                    emptyStubScan(pd.name, device),
                    Some(s"skipped: $reason"),
                    stubProject = true
                  )
                )
            case WikiService.Attempt(reset) =>
              if reset then scanGates.remove(gateKey) // 重新上线即恢复：计数清零
              val scan = for
                peers <- peers
                peer <- IO.fromOption(RemoteExecutor.resolvePeer(device, peers).toOption)(
                  new Exception(s"peer '$device' not found — device offline or unpaired")
                )
                listed <- executor.transferListScoped(peer, vaultPath)
                entries <- listed match
                  case Right(json) => IO.pure(json.hcursor.downField("entries").as[List[Json]].getOrElse(Nil))
                  case Left(err) => IO.raiseError[List[Json]](new Exception(err))
                // Attachments folder listing is best-effort (a vault may not have one).
                attachmentEntries <- executor
                  .transferListScoped(peer, joinRemote(vaultPath, WikiIndex.AttachmentsDirName))
                  .map(_.map(_.hcursor.downField("entries").as[List[Json]].getOrElse(Nil)).getOrElse(Nil))
                  .handleErrorWith(_ => IO.pure(Nil))
                docNames = fileNames(entries, WikiIndex.DocExtensions).take(MaxRemoteFiles)
                // Attachment rel paths ride the namespace without fetching content.
                attachments = fileNames(attachmentEntries, WikiIndex.AttachmentExtensions)
                  .take(MaxRemoteAttachments)
                  .map(name => s"${WikiIndex.AttachmentsDirName}/$name")
                docs <- docNames.traverse { name =>
                  executor.transferGetScoped(peer, joinRemote(vaultPath, name)).flatMap {
                    case Right(bytes) => IO.pure(name -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                    case Left(err) => IO.raiseError[(String, String)](new Exception(s"$name: $err"))
                  }
                }
              yield WikiIndex.buildVaultScan(pd.name, device, docs.toList, attachments.toList)
              scan
                .map { s =>
                  scanGates.remove(gateKey) // 成功 ⇒ 清退避（下次照常拨）
                  ProjectScan(pd.name, device, wsPath, vaultPath, s, None, stubProject = false)
                }
                .handleErrorWith(e =>
                  IO {
                    val now = System.currentTimeMillis()
                    val n = Option(scanGates.get(gateKey)).map(_.consecutive).getOrElse(0) + 1
                    scanGates.put(gateKey, WikiService.ScanGateEntry(now + WikiService.backoffWindowMs(n), n, fresh))
                  } *>
                    IO(logger.warnSync(s"wiki: remote vault scan for '${pd.name}' on '$device' failed: ${msgOf(e)}")) *>
                    IO.pure(
                      ProjectScan(
                        pd.name,
                        device,
                        wsPath,
                        vaultPath,
                        emptyStubScan(pd.name, device),
                        Some(msgOf(e)),
                        stubProject = true
                      )
                    )
                )
        }

    end match

  end scanRemoteRootProject

  /**
   * Remote SUB-vault scan (drill-in, #744-B): same channel, paths joined under
   * the requested vault rel. Cross-vault external classification is skipped on
   * remote views (each sibling listing is a peer round-trip; v1 keeps remote
   * phantoms as broken, documented in the design §6). Returns the scan plus an
   * optional error (peer offline / refused) so the view can surface it.
   */
  private def scanRemoteVault(
    pd: ProjectDef,
    vaultRel: String,
    vaultPath: String
  ): IO[(WikiIndex.VaultScan, Option[String])] =
    val device = deviceOf(pd)
    RemoteExecutor.current match
      case None =>
        IO.pure((emptyStubScan(pd.name, device), Some("peer channel not initialized")))
      case Some(executor) =>
        val scan = for
          peers <- peers
          peer <- IO.fromOption(RemoteExecutor.resolvePeer(device, peers).toOption)(
            new Exception(s"peer '$device' not found — device offline or unpaired")
          )
          listed <- executor.transferListScoped(peer, vaultPath)
          entries <- listed match
            case Right(json) => IO.pure(json.hcursor.downField("entries").as[List[Json]].getOrElse(Nil))
            case Left(err) => IO.raiseError[List[Json]](new Exception(err))
          attachmentEntries <- executor
            .transferListScoped(peer, joinRemote(vaultPath, WikiIndex.AttachmentsDirName))
            .map(_.map(_.hcursor.downField("entries").as[List[Json]].getOrElse(Nil)).getOrElse(Nil))
            .handleErrorWith(_ => IO.pure(Nil))
          docNames = fileNames(entries, WikiIndex.DocExtensions).take(MaxRemoteFiles)
          attachments = fileNames(attachmentEntries, WikiIndex.AttachmentExtensions)
            .take(MaxRemoteAttachments)
            .map(name => s"${WikiIndex.AttachmentsDirName}/$name")
          docs <- docNames.traverse { name =>
            executor.transferGetScoped(peer, joinRemote(vaultPath, name)).flatMap {
              case Right(bytes) => IO.pure(name -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
              case Left(err) => IO.raiseError[(String, String)](new Exception(s"$name: $err"))
            }
          }
        yield WikiIndex.buildVaultScan(pd.name, device, docs.toList, attachments.toList)
        scan
          .map(s => (s, None))
          .handleErrorWith(e =>
            IO(
              logger
                .warnSync(s"wiki: remote sub-vault scan for '${pd.name}/$vaultRel' on '$device' failed: ${msgOf(e)}")
            ) *>
              IO.pure((emptyStubScan(pd.name, device), Some(msgOf(e))))
          )

    end match

  end scanRemoteVault

  /**
   * Best-effort one-level child-vault probe over the peer channel (design §1):
   * list the vault root, probe `<sub>/docs` for each dir entry (bounded by
   * [[MaxRemoteSubVaultProbe]]). A failed/empty probe means "no sub vaults" —
   * never an error, never fails the view.
   */
  private def probeRemoteSubVaults(device: String, vaultPath: String): IO[List[WikiIndex.ChildVault]] =
    RemoteExecutor.current match
      case None => IO.pure(Nil)
      case Some(executor) =>
        (for
          ps <- peers
          peer <- IO.fromOption(RemoteExecutor.resolvePeer(device, ps).toOption)(
            new Exception(s"peer '$device' not found — device offline or unpaired")
          )
          listed <- executor.transferListScoped(peer, vaultPath)
          entries <- listed match
            case Right(json) => IO.pure(json.hcursor.downField("entries").as[List[Json]].getOrElse(Nil))
            case Left(err) => IO.raiseError[List[Json]](new Exception(err))
          dirNames = entries
            .flatMap { e =>
              val c = e.hcursor
              for
                name <- c.downField("name").as[String].toOption
                typ <- c.downField("type").as[String].toOption
                if typ == "dir"
              yield name
            }
            .take(MaxRemoteSubVaultProbe)
          children <- dirNames.traverse { sub =>
            val subDocs = joinRemote(vaultPath, s"$sub/${WikiIndex.VaultDirName}")
            executor
              .transferListScoped(peer, subDocs)
              .map {
                case Right(json) =>
                  val count = json.hcursor.downField("entries").as[List[Json]].getOrElse(Nil).count { e =>
                    val c = e.hcursor
                    c.downField("type").as[String].contains("file") &&
                    WikiIndex.DocExtensions.contains(WikiIndex.extOf(c.downField("name").as[String].getOrElse("")))
                  }
                  if count > 0 then
                    Some(WikiIndex.ChildVault(name = sub, rel = s"$sub/${WikiIndex.VaultDirName}", docCount = count))
                  else None
                case Left(_) => None
              }
              .handleErrorWith(_ => IO.pure(None))
          }
        yield children.flatten).handleErrorWith(_ => IO.pure(Nil))

  /** File names of one remote listing filtered to `exts` (metadata only). */
  private def fileNames(entries: List[Json], exts: Set[String]): List[String] =
    entries.flatMap { e =>
      val c = e.hcursor
      for
        name <- c.downField("name").as[String].toOption
        typ <- c.downField("type").as[String].toOption
        size <- c.downField("size").as[Long].toOption
        if typ == "file" && exts.contains(WikiIndex.extOf(name)) && size <= MaxRemoteDocBytes
      yield name
    }

  /** Shared on-demand byte leg for all remote pointer consumers; no local pickup. */
  def remoteBytes(device: String, remotePath: String): IO[Either[String, (Array[Byte], String, String)]] =
    val input = Option(remotePath).getOrElse("")
    val normalized = input
    val segments = normalized.split("/", -1)
    if device.isBlank then IO.pure(Left("device is required"))
    else if normalized.isBlank then IO.pure(Left("path is required"))
    else if normalized.length > 1024 then IO.pure(Left("path too long"))
    else if input.indexOf(0.toChar) >= 0 || input.contains("%00") then IO.pure(Left("NUL path is not allowed"))
    else if input
        .contains('\\') || normalized.split("/", -1).contains("..") || normalized.split("/", -1).contains(".") ||
      scala.util
        .Try(
          java.net.URLDecoder
            .decode(input, "UTF-8")
            .replace('\\', '/')
            .split("/", -1)
            .exists(s => s == ".." || s == ".")
        )
        .getOrElse(true)
    then IO.pure(Left("backslash or traversal path segments are not allowed"))
    else
      RemoteExecutor.current match
        case None => IO.pure(Left("peer channel not initialized"))
        case Some(executor) =>
          peers.flatMap(p => IO(RemoteExecutor.resolvePeer(device, p))).flatMap {
            case Left(err) => IO.pure(Left(err.message))
            case Right(peer) =>
              executor.transferGetScopedBytes(peer, normalized).map {
                case Left(err) => Left(err)
                case Right(bytes) if bytes.length > MaxRemoteDocBytes =>
                  Left(s"file exceeds ${MaxRemoteDocBytes} bytes")
                case Right(bytes) =>
                  val ext = WikiIndex.extOf(normalized)
                  val guessedMime = java.net.URLConnection.guessContentTypeFromName(normalized)
                  val mime = guessedMime match
                    case null if ext == ".md" || ext == ".markdown" => "text/markdown; charset=utf-8"
                    case null => "application/octet-stream"
                    case value => value
                  val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                  val sha = digest.map(b => f"${b & 0xff}%02x").mkString
                  Right((bytes, mime, sha))
              }
          }

  /** Backward-compatible JSON facade over the same pointer byte service. */
  def remoteDoc(device: String, remotePath: String): IO[Either[String, Json]] =
    remoteBytes(device, remotePath).map(_.map { case (bytes, _, sha256) =>
      val binary = BinaryDocExtensions.contains(WikiIndex.extOf(remotePath))
      val fields: List[(String, Json)] = List(
        "device" -> device.asJson,
        "path" -> remotePath.asJson,
        "binary" -> binary.asJson,
        "sha256" -> sha256.asJson
      ) ++ (if binary then List("contentBase64" -> java.util.Base64.getEncoder.encodeToString(bytes).asJson)
            else List("content" -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8).asJson))
      Json.obj(fields*)
    })

  /** Peer roster via the wired Neblink service (absent ⇒ no remote legs). */
  private def peers: IO[List[nebflow.shared.PeerInfo]] =
    neblinkService.fold(IO.pure(Nil))(_.peers)

  // ── Paragraph snapshot (wiki-graph 段落级引用批 — xerj 集成边界) ──
  // Design doc §5 contract, pinned:
  //   1) paragraph index  — read the doc (local disk / peer channel), parse
  //      locally with the SAME WikiIndex the graph payload embeds;
  //   2) best-effort stand recall — the xerj 按段检索 leg (memory-db).
  //      Process absent, timeout, zero hits: all silently skipped;
  //   3) doc-level fallback — {fallback:"doc", summary} — the contract
  //      floor. The graph NEVER depends on the runtime memory-db.
  // Malformed params are the only Left (route answers 400/404); content legs
  // always answer Right (a snapshot or a declared fallback).

  val ParagraphRecallTimeoutMs = 2000L
  val ParagraphRecallMaxHits = 3
  val ParagraphRecallTextCap = 200

  def paragraph(project: String, rel: String, anchor: String): IO[Either[String, Json]] =
    if project.isBlank then IO.pure(Left("project is required"))
    else if rel.isBlank || rel.contains("..") || rel.contains('\\') then
      IO.pure(Left("rel must be a vault-relative path"))
    else if anchor.isBlank then IO.pure(Left("anchor is required"))
    else
      ProjectStore.load(project).flatMap {
        case None => IO.pure(Left(s"project '$project' not found"))
        case Some(pd) =>
          readVaultDoc(pd, rel).flatMap {
            case None => IO.pure(Right(docFallback(rel, anchor, None)))
            case Some(text) =>
              IO.blocking {
                val parsed = WikiIndex.parseDoc(rel, text)
                val wanted = WikiIndex.edgeAnchorForm(anchor)
                (
                  parsed.paragraphs.find(_.anchor == wanted).map { p =>
                    Right(
                      Json.obj(
                        "fallback" -> "index".asJson,
                        "project" -> project.asJson,
                        "rel" -> rel.asJson,
                        "anchor" -> wanted.asJson,
                        "paragraph" -> WikiIndex.paragraphJson(p)
                      )
                    )
                  },
                  parsed.summary
                )
              }.handleErrorWith(e =>
                IO(logger.warnSync(s"wiki: paragraph parse failed for $project/$rel: ${msgOf(e)}")) *> IO
                  .pure((None, None))
              ).flatMap {
                case (Some(r), _) => IO.pure(r)
                case (None, summary) =>
                  standRecallParagraph(anchor).map {
                    case Some(hits) =>
                      Right(
                        Json.obj(
                          "fallback" -> "recall".asJson,
                          "project" -> project.asJson,
                          "rel" -> rel.asJson,
                          "anchor" -> WikiIndex.edgeAnchorForm(anchor).asJson,
                          "source" -> "stand-recall".asJson,
                          "hits" -> hits.asJson
                        )
                      )
                    case None => Right(docFallback(rel, anchor, summary))
                  }
              }
          }
      }

  /**
   * Doc-level contract floor: summary when we have the text, plain fallback
   * shape when we do not (unreachable peer, unreadable file).
   */
  private def docFallback(rel: String, anchor: String, summary: Option[String]): Json =
    Json.obj(
      "fallback" -> "doc".asJson,
      "rel" -> rel.asJson,
      "anchor" -> WikiIndex.edgeAnchorForm(anchor).asJson,
      "summary" -> summary.map(_.asJson).getOrElse(Json.Null)
    )

  /**
   * 文档元数据（canvas-popup-unify 批 ④ · 2026-11-22 作者令：
   * 「现在产出的文档 点击还是没有说明 也就是我之前说过的文档元数据……现在点击
   *  还是空的 把这个交给点canvas文件 同一批做」）。
   *
   * 点击说明弹窗的**唯一数据腿**：一次读一篇文档（不是整 vault 图谱），字段 =
   * 读者提要（读序见 [[WikiIndex.readerSummary]]：frontmatter `summary:` 优先 →
   * 旧文档 `<!-- reader-summary -->` 完整段落 → 无）+ frontmatter 的
   * type/status/tags + 标题 + 更新时间 + vault 落位。
   *
   * 三条硬约束：
   *   1. **不猜路径**：`path` 只认 `<project>/.stand/docs/<rel>` 一种形态
   *      （[[WikiIndex.splitVaultPath]]，与 ProjectStore.ledgerDocsDir 同口径）；
   *      `project` + `rel` 显式给出时优先。
   *   2. **降级可读**：文档读不到（远端离线 / 超限 / 不存在）⇒ Right 带
   *      `available:false` + 原因，显示层照常画路径与动作钮，不画空白。
   *   3. **提要为 null 就是 null**：没有提要 ⇒ `summary:null` + `summarySource:"none"`，
   *      由显示层给可读空态（具名缺元数据），绝不用空串冒充。
   */
  def docMeta(
    projectParam: Option[String],
    relParam: Option[String],
    pathParam: Option[String]
  ): IO[Either[String, Json]] =
    val explicit = for
      p <- projectParam.map(_.trim).filter(_.nonEmpty)
      r <- relParam.map(_.trim).filter(_.nonEmpty)
    yield (p, r)
    val fromPath = pathParam.flatMap(WikiIndex.splitVaultPath)
    explicit.orElse(fromPath) match
      case None =>
        IO.pure(
          Left(
            "project+rel or a <project>/.stand/docs/<rel> path is required " +
              "(a path outside the registration vault has no metadata)"
          )
        )
      case Some((project, rel)) =>
        ProjectStore.load(project).flatMap {
          case None => IO.pure(Left(s"project '$project' not found"))
          case Some(pd) =>
            val localFile =
              if ProjectStore.isLocalDevice(pd) then
                val segs = rel.split('/').toVector.filter(s => s.nonEmpty && s != "." && s != "..")
                if segs.isEmpty then None
                else Some(segs.foldLeft(ProjectStore.localVault(pd))(_ / os.RelPath(_)))
              else None
            val updated = localFile.filter(os.exists).flatMap(f => scala.util.Try(os.mtime(f)).toOption).map { ms =>
              java.time.Instant
                .ofEpochMilli(ms)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            }
            readVaultDoc(pd, rel).map {
              case None =>
                Right(
                  Json.obj(
                    "available" -> false.asJson,
                    "reason" -> "doc unreadable (missing / oversized / peer offline)".asJson,
                    "project" -> project.asJson,
                    "rel" -> rel.asJson,
                    "path" -> localFile.map(_.toString.asJson).getOrElse(Json.Null),
                    "title" -> rel.split('/').lastOption.getOrElse(rel).asJson,
                    "type" -> Json.Null,
                    "status" -> Json.Null,
                    "tags" -> Json.arr(),
                    "updated" -> updated.map(_.asJson).getOrElse(Json.Null),
                    "summary" -> Json.Null,
                    "summarySource" -> "none".asJson
                  )
                )
              case Some(text) =>
                val (fm, _body, _off) = WikiIndex.frontmatterOf(text)
                val parsed = WikiIndex.parseDoc(rel, text)
                val (summary, source) = WikiIndex.readerSummary(text)
                val tags = fm
                  .flatMap(_.get("tags"))
                  .map { raw =>
                    raw
                      .stripPrefix("[")
                      .stripSuffix("]")
                      .split(',')
                      .toVector
                      .map(_.trim.stripPrefix("\"").stripSuffix("\""))
                      .filter(_.nonEmpty)
                  }
                  .getOrElse(Vector.empty)
                Right(
                  Json.obj(
                    "available" -> true.asJson,
                    "project" -> project.asJson,
                    "rel" -> rel.asJson,
                    "path" -> localFile.map(_.toString.asJson).getOrElse(Json.Null),
                    "title" -> parsed.title.asJson,
                    "type" -> fm.flatMap(_.get("type")).filter(_.nonEmpty).map(_.asJson).getOrElse(Json.Null),
                    "status" -> fm.flatMap(_.get("status")).filter(_.nonEmpty).map(_.asJson).getOrElse(Json.Null),
                    "tags" -> tags.map(_.asJson).asJson,
                    "updated" -> updated.map(_.asJson).getOrElse(Json.Null),
                    "summary" -> summary.map(_.asJson).getOrElse(Json.Null),
                    "summarySource" -> source.asJson,
                    "headings" -> parsed.headings.size.asJson,
                    "links" -> parsed.links.size.asJson
                  )
                )
            }
        }

  /**
   * Read one vault doc's text — local projects straight from disk, remote
   * projects through the peer browse channel. None = unreadable (degrade,
   * never fail).
   */
  private def readVaultDoc(pd: ProjectDef, rel: String): IO[Option[String]] =
    val device = deviceOf(pd)
    if ProjectStore.isSelfDevice(device) then
      IO.blocking {
        val segs = rel.split('/').toVector.filter(s => s.nonEmpty && s != "." && s != "..")
        if segs.isEmpty then None
        else
          val f = segs.foldLeft(ProjectStore.localVault(pd))(_ / os.RelPath(_))
          if os.isFile(f) && os.size(f) <= WikiIndex.MaxDocBytes then Some(os.read(f)) else None
      }.handleErrorWith(_ => IO.pure(None))
    else
      RemoteExecutor.current match
        case None => IO.pure(None)
        case Some(executor) =>
          peers.flatMap(p => IO(RemoteExecutor.resolvePeer(device, p))).flatMap {
            case Left(_) => IO.pure(None)
            case Right(peer) =>
              val remotePath =
                joinRemote(joinRemote(pd.origin.map(_.path).getOrElse(pd.workspace), WikiIndex.VaultDirName), rel)
              executor
                .transferGetScoped(peer, remotePath)
                .map {
                  case Right(bytes) if bytes.length <= WikiIndex.MaxDocBytes =>
                    Some(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                  case _ => None
                }
                .handleErrorWith(_ => IO.pure(None))
          }

    end if

  end readVaultDoc

  /**
   * The xerj 按段检索 leg — best-effort `stand recall` (memory-db).
   * Locates the CLI via STAND_RECALL_CLI (absolute) or `<cwd>/tools` (`stand-recall`);
   * anything absent/late/malformed ⇒ None (the graph must not depend on the
   * runtime memory-db — design §5 boundary clause 1).
   */
  private def standRecallParagraph(anchor: String): IO[Option[List[Json]]] =
    IO.blocking {
      val cli = sys.env.get("STAND_RECALL_CLI") match
        case Some(p) => os.Path(p, PathUtil.dataRoot)
        case None => os.pwd / "tools" / "stand-recall"
      if !os.isFile(cli) then None
      else
        val query = anchor.stripPrefix("#").stripPrefix("^").take(120)
        val proc = new java.lang.ProcessBuilder(
          "python3",
          cli.toString,
          "--json",
          "-n",
          String.valueOf(ParagraphRecallMaxHits),
          query
        )
          .redirectErrorStream(false)
          .start()
        try
          if !proc.waitFor(ParagraphRecallTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) then
            proc.destroyForcibly()
            None
          else
            val out = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            io.circe.parser.decode[List[Json]](out).toOption.map { hits =>
              hits.map { h =>
                val c = h.hcursor
                Json.obj(
                  "score" -> c.downField("score").as[Double].map(_.asJson).getOrElse(Json.Null),
                  "ts" -> c.downField("ts").as[String].map(_.asJson).getOrElse(Json.Null),
                  "role" -> c.downField("role").as[String].map(_.asJson).getOrElse(Json.Null),
                  "session" -> c.downField("session_name").as[String].map(_.asJson).getOrElse(Json.Null),
                  "text" -> c
                    .downField("text")
                    .as[String]
                    .map(t => t.take(ParagraphRecallTextCap).asJson)
                    .getOrElse(Json.Null)
                )
              }
            }
        finally proc.destroyForcibly()
        end try
      end if
    }.handleErrorWith { e =>
      IO(logger.warnSync(s"wiki: stand-recall leg skipped: ${msgOf(e)}")) *> IO.pure(None)
    }

  // ── Term lookup (词条引用批 — GET /api/wiki/term?name=&project=) ────
  // Single-query face over the SAME TTL-cached graph payload the graph view
  // serves (no second scan path; freshness follows the 30s graph cache).
  // Ruling (design §4.1-A/§4.2-A): unique glossary hit wins over doc-intro
  // hits; otherwise a unique hit resolves; multiple same-tier hits answer
  // `resolved:false, ambiguous:true` with the candidate list — the engine
  // never guesses. `project` scopes to one project's root vault view; absent
  // = the merged view (every project's root vault).
  //
  // md/html 类型硬约束闸（第三批，设计稿 §8 词条同闸回写；作者 2026-10-29
  // 11:46 自裁「作用面收缩 = 仅 md/html 文件启用词条引用与 ask mode」）：
  // `doc` = 发起消解的宿主文档路径（可选参数——不带时是纯注册表查询，无
  // 作用面可言，照常放行；带上后即按 `MdHtmlGate` 判据单点闸，非四扩展名
  // 直接拒且**不建图谱视图**（`graph()` 零调用，零 30s 缓存扰动）。
  // 拒绝走既有 `Left(err)` 通道（WikiRoutes → 400 + `error` 字段，不静默），
  // 措辞与 ask 侧同源（`MdHtmlGate.rejectReason`）。存量口径 §9-8：只闸请求，
  // 不清理任何既有数据。

  def term(name: String, project: Option[String], doc: Option[String] = None): IO[Either[String, Json]] =
    if name.isBlank then IO.pure(Left("name is required"))
    else if doc.exists(!MdHtmlGate.isMdHtml(_)) then
      val bad = doc.getOrElse("")
      IO(logger.warnSync(s"wiki.term: rejected ${MdHtmlGate.rejectReason(bad)} doc=$bad")) *>
        IO.pure(Left(MdHtmlGate.rejectReason(bad)))
    else
      // B5-2（文档增强腿）：本地工程的词条单查先走**增量索引**（TermIndex），
      // 索引不可用（无 vault / 远端工程 / 工程未注册）才回落到图谱腿。两条腿
      // 共用同一套消解裁定与响应形状（termSelectionJson），行为面零差异，
      // 差别只在代价：改造前任何一次单查都可能触发整库重扫（30s TTL 到期后）。
      termIndexLeg(name, project).flatMap {
        case Some(res) => IO.pure(res)
        case None => termGraphLeg(name, project)
      }

  /** 图谱腿（改造前的唯一腿，保留为回落路径）。 */
  private def termGraphLeg(name: String, project: Option[String]): IO[Either[String, Json]] =
    graph(project, vault = None).map { view =>
      val viewError = view.hcursor.downField("error").as[String].toOption.filter(_.nonEmpty)
      viewError match
        case Some(err) => Left(err)
        case None =>
          val terms = view.hcursor
            .downField("nodes")
            .as[List[Json]]
            .getOrElse(Nil)
            .flatMap(n => n.hcursor.downField("terms").as[List[Json]].toOption.getOrElse(Nil))
            .flatMap(WikiIndex.decodeTerm)
          termSelectionJson(name, WikiIndex.selectTerm(name, terms))
    }

  /**
   * 索引腿（B5-2）：只对**本地工程根 vault** 生效。
   *
   * 为什么限定这么窄：合并视图（project=None）与远端工程的词条表分散在多台
   * 机器/多个 vault 上，索引它们要跨机取数（把「快」换成「慢且新」）；而单查
   * 最热的正是「某个工程里某个词条是什么」。其余情形原样走图谱腿，语义不动。
   *
   * 缓存键 = 工程名 + vault rel（同一工程换 vault 不复用条目）。返回 None 表示
   * 该请求不适合索引腿，调用方回落图谱腿。
   */
  private def termIndexLeg(name: String, project: Option[String]): IO[Option[Either[String, Json]]] =
    val wanted = project.map(_.trim).filter(_.nonEmpty)
    wanted match
      case None => IO.pure(None)
      case Some(p) =>
        ProjectStore
          .load(p)
          .flatMap {
            case Some(pd) if ProjectStore.isLocalDevice(pd) =>
              val vault = ProjectStore.localVault(pd)
              if !os.isDir(vault) then IO.pure(None) // 无 vault ⇒ 图谱腿给既有 error 面
              else
                val key = s"$p|${WikiIndex.VaultDirName}"
                TermIndex.current.lookup(key, vault, Set.empty, name).map { case (selection, reparsed) =>
                  if reparsed > 0 then
                    val (files, terms, total) = TermIndex.current.stats(key)
                    logger.debugSync(
                      s"wiki.term: index refreshed $reparsed file(s) for '$p' (files=$files terms=$terms reparsedTotal=$total)"
                    )
                  Some(termSelectionJson(name, selection))
                }
            case _ => IO.pure(None) // 远端工程 / 未注册 ⇒ 图谱腿
          }
          .handleErrorWith(e =>
            // 索引腿任何异常都退回图谱腿：词条查询是背景面，绝不因索引问题变红。
            IO(logger.warnSync(s"wiki.term: index leg skipped ($p): ${msgOf(e)}")) *> IO.pure(None)
          )

    end match

  end termIndexLeg

  /** 消解结果 → 响应 JSON（两条腿共用，形状与改造前逐字节相同）。 */
  private def termSelectionJson(name: String, selection: WikiIndex.TermSelection): Either[String, Json] =
    selection match
      case WikiIndex.TermSelection.Resolved(t) =>
        Right(
          Json.obj(
            "found" -> true.asJson,
            "resolved" -> true.asJson,
            "term" -> WikiIndex.termJson(t)
          )
        )
      case WikiIndex.TermSelection.Ambiguous(candidates) =>
        Right(
          Json.obj(
            "found" -> true.asJson,
            "resolved" -> false.asJson,
            "ambiguous" -> true.asJson,
            "name" -> name.asJson,
            "candidates" -> candidates.map(WikiIndex.termJson).asJson
          )
        )
      case WikiIndex.TermSelection.NotFound =>
        Left(s"term '$name' is not registered")

  private def emptyStubScan(project: String, device: String): WikiIndex.VaultScan =
    WikiIndex.VaultScan(
      List(
        WikiIndex.WikiDocNode(
          WikiIndex.nodeId(project, WikiIndex.VaultDirName + "/"),
          project,
          device,
          WikiIndex.VaultDirName + "/",
          project,
          Nil,
          Nil,
          stub = true
        )
      ),
      Nil,
      Nil
    )

  /**
   * `<base>/<child>` for remote (possibly Windows-style) paths — string-level
   * join: the path never resolves on THIS filesystem.
   */
  private def joinRemote(base: String, child: String): String =
    if base.endsWith("/") || base.endsWith("\\") then base + child
    else base + "/" + child

  private def listVaultFiles(vault: os.Path, exts: Set[String], skipRels: Set[String] = Set.empty): List[os.Path] =
    val out = ListBuffer.empty[os.Path]
    def walk(dir: os.Path, depth: Int): Unit =
      if depth <= WikiIndex.MaxScanDepth && out.sizeIs < WikiIndex.MaxFilesPerVault then
        os.list(dir).foreach { p =>
          if os.isDir(p) then
            val rel = p.relativeTo(vault).toString.replace('\\', '/')
            // Sub-vault roots are separate graphs — never descend into them
            // while scanning the parent (#744-B per-vault isolation).
            if !skipRels.contains(rel) then walk(p, depth + 1)
          else if exts.contains(WikiIndex.extOf(p.last)) then out += p
        }
    walk(vault, 0)
    out.toList

  private def msgOf(e: Throwable): String =
    Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
end WikiService

object WikiService:

  val MaxAutoTermLength = 100

  sealed trait CreateTermError:
    def message: String
  object CreateTermError:
    final case class BadRequest(message: String) extends CreateTermError
    final case class TooLong(length: Int, maxLength: Int) extends CreateTermError:
      def message: String = s"term length ($length) exceeds $maxLength characters"

  def sanitizeSingleLine(s: String): String =
    Option(s).getOrElse("").replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s+", " ").trim

  def sanitizeDefinition(s: String): String =
    sanitizeSingleLine(s)
      .replaceAll("\\s+\\^[A-Za-z0-9][A-Za-z0-9-]*\\s*$", "")
      .replaceAll("\\s+#[A-Za-z0-9_/-]+\\s*$", "")
      .trim

  /**
   * Generate an Obsidian-compatible block-id slug (`[a-z0-9-]+`) for `^term-<slug>`.
   * Pure ASCII terms use kebab-case (e.g. "Context Fence" -> "context-fence");
   * terms containing non-ASCII characters append a short deterministic SHA-256 hex
   * suffix so distinct CJK terms never collide on `^term-` block IDs.
   */
  def termSlug(term: String): String =
    val norm = sanitizeSingleLine(term).toLowerCase
    val asciiPart = norm
      .replaceAll("[^a-z0-9]+", "-")
      .replaceAll("^-+|-+$", "")
    val hasNonAscii = norm.exists(c => c > 127)
    if asciiPart.nonEmpty && !hasNonAscii then asciiPart.take(48).replaceAll("-+$", "")
    else
      val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(norm.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      val hex = digest.take(4).map("%02x".format(_)).mkString
      if asciiPart.nonEmpty then s"${asciiPart.take(32).replaceAll("-+$", "")}-$hex"
      else hex

  // ── 远程扫描门控（第 2 阶段条目 4，作者裁定 2026-12-01）──
  // 病灶：wiki 面板 ~40s 一拍拉图，每拍都对离线设备付一次拨号并落一条
  // `wiki: remote vault scan … failed`（11-30 晚→12-01 早共 123 条）。
  // 修复判定在哪一层：**WikiService 的远程扫描层入口**（scanRemoteRootProject），
  // 判据 = 名册在线新鲜度（PeerInfo.lastSeen + syncIntervalSec，与 /neblink/status
  // badge 同源）＋ 每（设备,工作区）的指数退避窗；transfer/RemoteExecutor 层语义零触碰。

  /** 退避基窗（第 1 次失败后）——与 P2pProbePolicy 同曲线同封顶。 */
  val RemoteScanBackoffBaseMs: Long = 60_000L

  /** 退避封顶（15min ⇒ 离线设备每小时最多 4 次有界试探）。 */
  val RemoteScanBackoffMaxMs: Long = 15L * 60 * 1000

  /** 连续失败 n 次后的退避窗（纯函数，spec 直测）。 */
  def backoffWindowMs(consecutive: Int): Long =
    if consecutive <= 0 then 0L
    else
      val shift = math.min(consecutive - 1, 16)
      math.min(RemoteScanBackoffBaseMs * (1L << shift), RemoteScanBackoffMaxMs)

  /** 每（设备,工作区）一条退避账目：`wasFresh`=失败那一刻设备的在线新鲜度（恢复判定用）。 */
  final case class ScanGateEntry(untilMs: Long, consecutive: Int, wasFresh: Boolean)

  sealed trait GateDecision extends Product with Serializable

  /** 静默跳过：不拨号、日志只落 DEBUG；stub 照出（图面可见，永不静默）。 */
  final case class QuietSkip(reason: String) extends GateDecision

  /** 放行拨号；`resetCounter=true` = 设备败于离线后转在线 ⇒ 计数清零（重新上线即恢复）。 */
  final case class Attempt(resetCounter: Boolean) extends GateDecision

  /** 门控决策（纯函数，spec 直测）。 */
  def gateDecide(entry: Option[ScanGateEntry], peerFresh: Boolean, nowMs: Long): GateDecision = entry match
    case None => Attempt(resetCounter = false)
    case Some(e) =>
      val recovered = peerFresh && !e.wasFresh
      if recovered then Attempt(resetCounter = true)
      else if nowMs < e.untilMs then
        QuietSkip(
          s"${if peerFresh then "" else "device offline, "}backoff ${math.max(0L, e.untilMs - nowMs) / 1000}s left"
        )
      else Attempt(resetCounter = false)

  /**
   * Process-wide instance (the TTL cache and the builder flag must be shared
   * by every request). First caller wins — the Neblink service port is stable
   * for the life of the gateway, so a late caller passing None cannot downgrade
   * an already-wired instance.
   */
  @volatile private var instance: Option[WikiService] = None

  def current(neblinkService: Option[NeblinkServicePort]): WikiService =
    instance.getOrElse {
      synchronized {
        instance.getOrElse {
          val s = new WikiService(neblinkService)
          instance = Some(s)
          s
        }
      }
    }
end WikiService
