package nebflow.core.delegate

import nebflow.core.GitWorktrees

import scala.util.Try

/**
 * DelegateWorkReport —— delegate 完工卡的合并提交 diff 统计（完工卡 diff 统计
 * 恢复批 2026-11-01，作者令：完工卡恢复该批的代码量变化标识）.
 *
 * 本件只承载 **[[mergeDiffStat]]** 读数（+新增 −删除 行数统计）——delegate 终态
 * 交付本体走父回投链的 payload，不经本件。
 */
object DelegateWorkReport:

  /**
   * 合并提交第一亲 diff 的行数统计（`commit` = 7 位短哈希，与卡片摘要哈希段同源
   * 同值——作者看到的两个数字恒指同一提交）。
   */
  final case class FileDiffStat(path: String, added: Long, removed: Long)

  final case class DiffSummary(additions: Long, deletions: Long, files: Int, source: String)

  final case class MergeDiffStat(
    commit: String,
    added: Long,
    removed: Long,
    oid: String = "",
    files: List[FileDiffStat] = Nil
  )

  final case class ChildDiffStat(
    delegateId: String,
    parentSessionId: String,
    workspace: String,
    worktree: Option[String],
    merge: Option[MergeDiffStat],
    partial: Boolean
  )

  final case class AggregateDiffStat(
    added: Long,
    removed: Long,
    children: List[ChildDiffStat],
    partial: Boolean,
    /**
     * Mechanical partial annotations (annotation face, never a blocker): cross-repo
     * seats, non-git/unreadable seats, and writes beyond the current round's baseline
     * snapshot. Empty = no annotation.
     */
    partialReasons: List[String] = Nil,
    /**
     * Full OIDs counted into this aggregate (per unique commit) — settlement writes
     * them to the round ledger (`countedOids`) so later rounds deduplicate across
     * rounds.
     */
    countedOids: List[String] = Nil
  )

  /**
   * Trusted-descendant closure traversal — the single ownership truth source
   * (DelegateRegistry `parentSessionId` edges ∪ `FlowNodeOwnership` edges); the
   * completion-gate ②a/②b segments and this diff face share the same ownership
   * boundary, no second traversal is built.
   *
   * @param excludeOids commits already counted by SETTLED rounds of this identity
   *                    (round ledger `countedOids`) — excluded from the rollup so a
   *                    new round never double-counts prior rounds' merges. Detail
   *                    rows keep them visible for audit.
   */
  def aggregateDiffStat(root: DelegateRegistry.Record, excludeOids: Set[String] = Set.empty): AggregateDiffStat =
    val delegates = DelegateRegistry.list().map(r => r.id -> r).toMap
    val flowEdges = FlowNodeOwnership.list().map(e => e.sessionId -> e.parentSessionId).toMap
    val childrenByParent =
      delegates.valuesIterator.map(r => r.id -> r.parentSessionId).toList ++ flowEdges.toList
    val seen = scala.collection.mutable.Set(root.id)
    var frontier = List(root.id)
    while frontier.nonEmpty do
      val next = childrenByParent.collect {
        case (child, parent) if frontier.contains(parent) && !seen(child) => child
      }.distinct
      seen ++= next
      frontier = next
    val descendants = seen.iterator
      .filterNot(_ == root.id)
      .toList
      .sortBy(id => (delegates.get(id).map(_.createdAt).getOrElse(Long.MaxValue), id))
    val children = descendants.map { id =>
      delegates.get(id) match
        case Some(rec) =>
          val workspace = rec.projectWorkspace.getOrElse(rec.cwd)
          val uncommitted = Try(GitWorktrees.dirtyPaths(os.Path(workspace))).toOption.flatten
          val merge = mergeDiffStat(rec)
          ChildDiffStat(
            rec.id,
            rec.parentSessionId,
            workspace,
            rec.worktree,
            merge,
            partial = rec.reportStatus.isEmpty || merge.isEmpty || merge.exists(_.files.isEmpty) || uncommitted.forall(
              _.nonEmpty
            )
          )
        case None =>
          // DAG sessions have no persisted merge/report slot. Keep them visible and
          // explicitly partial rather than silently omitting their unavailable stats.
          ChildDiffStat(
            id,
            flowEdges.getOrElse(id, ""),
            root.projectWorkspace.getOrElse(root.cwd),
            None,
            None,
            partial = true
          )
    }
    aggregateChildren(children, excludeOids)
      .copy(partialReasons = partialReasonsOf(root, descendants.flatMap(delegates.get)))
      .copy(countedOids = uniqueCommitKeys(children, excludeOids))

  end aggregateDiffStat

  /** Keys (full OID, short-commit fallback) of the commits this aggregate counts. */
  private[delegate] def uniqueCommitKeys(children: List[ChildDiffStat], excludeOids: Set[String]): List[String] =
    children
      .flatMap(_.merge)
      .map(s => if s.oid.nonEmpty then s.oid else s.commit)
      .distinct
      .filterNot(excludeOids.contains)

  /**
   * Mechanical partial annotations for the closure (annotation face, not truth face):
   *   - cross-repo: closure seats span more than one git common-dir key;
   *   - non-git/unreadable seat: a seat that exists but cannot be judged as a repo;
   *   - beyond-baseline writes: the ROOT seat's dirty set exceeds the current round's
   *     baseline snapshot (round ledger `baseDirty`) — new paths are listed.
   * All fail-soft: an unreadable reading contributes no reason (never blocks).
   */
  private[delegate] def partialReasonsOf(
    root: DelegateRegistry.Record,
    descendants: List[DelegateRegistry.Record]
  ): List[String] =
    val seats = (root :: descendants).map(r => r.id -> r.projectWorkspace.getOrElse(r.cwd)).distinct
    val keys = seats.flatMap { case (id, seat) => repositoryKeyOf(seat).map(k => (id, seat, k)) }
    val crossRepo =
      if keys.map(_._3).distinct.lengthCompare(1) > 0 then
        Some(
          s"cross-repo closure: ${keys.length} seat(s) span ${keys.map(_._3).distinct.size} repository keys " +
            keys.map { case (id, _, k) => s"$id=$k" }.take(8).mkString("(", ", ", ")")
        )
      else None
    val nonGit = seats.collect {
      case (id, seat) if seatExists(seat) && !isGitRepo(seat) => s"non-git seat: $id at $seat"
    }
    val beyondBaseline =
      DelegateRoundLedger.currentRound(root.id).flatMap(_.baseDirty) match
        case Some(baseDirty) =>
          val base = baseDirty.map(_.trim).filter(_.nonEmpty).toSet
          Try(GitWorktrees.dirtyPaths(os.Path(root.projectWorkspace.getOrElse(root.cwd)))).toOption.flatten
            .map(_.map(_.trim).filter(_.nonEmpty).filterNot(base.contains).distinct)
            .filter(_.nonEmpty)
            .map(added =>
              s"writes beyond the round baseline: ${added.size} new path(s) on the root seat: ${added.take(20).mkString(", ")}" +
                (if added.size > 20 then " …" else "")
            )
        case None => None
    (crossRepo.toList ++ nonGit ++ beyondBaseline.toList).distinct

  end partialReasonsOf

  private def seatExists(seat: String): Boolean =
    Try(java.nio.file.Files.isDirectory(java.nio.file.Path.of(seat))).getOrElse(false)

  private def isGitRepo(seat: String): Boolean =
    Try(GitWorktrees.isGitRepo(os.Path(seat))).getOrElse(false)

  /** git common-dir key of a seat (None when not a repo / unreadable); key logic = [[WorkspaceLedger.repositoryKey]]. */
  def repositoryKeyOf(seat: String): Option[String] =
    try
      val p = os.Path(seat)
      if !GitWorktrees.isGitRepo(p) then None
      else Some(WorkspaceLedger.repositoryKey(p))
    catch case _: Throwable => None

  /**
   * Roll up child details without changing the detail rows. First collapse repeated
   * merge OIDs (legacy records fall back to short commit), then count each file path
   * once across distinct commits. For multiwriter overlap, keep the largest single
   * per-file numstat (ties: lexicographically smallest full OID/commit); this avoids
   * summing repeated edits while making the chosen contribution deterministic.
   * Files stay attributed to their original child rows for auditability.
   * Commits already counted by settled rounds (`excludeOids`) stay in the detail rows
   * but are excluded from the rollup sums (cross-round dedup).
   */
  private[delegate] def aggregateChildren(
    children: List[ChildDiffStat],
    excludeOids: Set[String] = Set.empty
  ): AggregateDiffStat =
    val uniqueCommits = children
      .flatMap(_.merge)
      .map(s => (s, if s.oid.nonEmpty then s.oid else s.commit))
      .groupBy(_._2)
      .valuesIterator
      .map(_.head._1)
      .toList
      .filterNot(s => excludeOids.contains(if s.oid.nonEmpty then s.oid else s.commit))
    val chosenPerFile = uniqueCommits
      .flatMap { stat =>
        stat.files.map(file => (file, if stat.oid.nonEmpty then stat.oid else stat.commit))
      }
      .groupBy(_._1.path)
      .valuesIterator
      .map(_.toList.sortBy { case (file, key) => (-(file.added + file.removed), key) }.head)
      .toList
    // Compatibility fallback for callers/legacy values with no file-level breakdown.
    val withoutFileBreakdown = uniqueCommits.filter(_.files.isEmpty)
    val (added, removed) =
      if uniqueCommits.forall(_.files.isEmpty) then (uniqueCommits.map(_.added).sum, uniqueCommits.map(_.removed).sum)
      else
        (
          chosenPerFile.map(_._1.added).sum + withoutFileBreakdown.map(_.added).sum,
          chosenPerFile.map(_._1.removed).sum + withoutFileBreakdown.map(_.removed).sum
        )
    AggregateDiffStat(
      added,
      removed,
      children,
      children.exists(c => c.partial || c.merge.isEmpty) || withoutFileBreakdown.nonEmpty
    )

  end aggregateChildren

  /**
   * 本 delegate 批次**合并**的代码量变化（+新增 −删除）。锚定序：
   *   ① finish 申报（`reportDetail`）尾哈希——7-40 位 hex（可选括号包裹，与前端
   *      摘要哈希段同一提取口径），rev-parse 可解析且为**双亲提交**才认；
   *   ② 无有效申报哈希时不回落到基分支 tip：那可能是别的 delegate 的 merge，
   *      误锚会让未合并批继承他批统计。无本批 merge 锚点时返回 None（卡面无 merge 块）。
   * 统计 = `git diff --numstat <第一亲>..<merge>`（基工作区视角）加删行总和；
   * binary 行（`- -`）与畸形行不计。
   *
   * fail-soft 全包：任一环不可读 = None（卡面无 diff 块，绝不拖垮终态投递）。
   */
  def mergeDiffStat(rec: DelegateRegistry.Record): Option[MergeDiffStat] =
    Try {
      val ws = Try(os.Path(rec.projectWorkspace.getOrElse(rec.cwd))).toOption
      (ws, rec.baseBranch) match
        case (Some(repo), Some(_)) if GitWorktrees.isGitRepo(repo) =>
          // Only a merge hash explicitly tied to this delegate can anchor this
          // batch. Falling back to the base branch tip attributes someone else's
          // latest merge to every delegate that has not merged yet.
          val anchor = declaredMergeSha(repo, rec)
          anchor.flatMap { case (merge, p1) =>
            numstat(repo, p1, merge).map { case (added, removed, files) =>
              MergeDiffStat(commit = merge.take(7), added = added, removed = removed, oid = merge, files = files)
            }
          }
        case _ => None
    }.getOrElse(None)

  /**
   * 申报尾哈希提取（纯读取）：`reportDetail` trim 后的 7-40 位 hex 尾段（可选
   * `(`/`[` 包裹），rev-parse 解析为双亲提交才返回 `(merge, 第一亲)`。
   */
  private def declaredMergeSha(repo: os.Path, rec: DelegateRegistry.Record): Option[(String, String)] =
    rec.reportDetail.flatMap { detail =>
      val m = """[\(\[]?([0-9a-f]{7,40})[\)\]]?\s*$""".r.findFirstMatchIn(detail.trim)
      m.flatMap(mm => resolveTwoParent(repo, mm.group(1)))
    }

  /** sha/ref ⇒ 双亲提交则 `(自身, 第一亲)`，否则 None。 */
  private def resolveTwoParent(repo: os.Path, ref: String): Option[(String, String)] =
    GitWorktrees.commitInfo(repo, ref).collect {
      case ci if ci.parents.lengthCompare(2) >= 0 => (ci.sha, ci.parents.head)
    }

  private val IgnoredLockfileNames: Set[String] = Set(
    "package-lock.json",
    "yarn.lock",
    "pnpm-lock.yaml",
    "cargo.lock",
    "poetry.lock",
    "composer.lock",
    "gemfile.lock"
  )

  private def isIgnoredDiffPath(path: String): Boolean =
    val lower = path.trim.replace('\\', '/').toLowerCase
    val base = lower.lastIndexOf('/') match
      case -1 => lower
      case i => lower.substring(i + 1)
    IgnoredLockfileNames.contains(base)

  /**
   * Resolve the effective base commit for a delegate worktree diff.
   * Picks the merge-base with HEAD that is closest to HEAD (fewest commits
   * in `mergeBase..HEAD`, preferring `rec.baseSha` on ties). This prevents
   * cross-branch inflation (e.g. +275k/-84k) when `rec.baseSha` points to an
   * older integration line (such as `main`) while the delegate branched off
   * `origin/feat/base`, or when `baseBranch` has moved ahead.
   */
  private[delegate] def resolveWorktreeBase(repo: os.Path, rec: DelegateRegistry.Record): Option[String] =
    val headSha = GitWorktrees.headSha(repo)
    val baseShaOpt = rec.baseSha.map(_.trim).filter(_.nonEmpty)
    val baseBranchOpt = rec.baseBranch.map(_.trim).filter(_.nonEmpty)
    val rawCandidates =
      baseShaOpt.toList ++
        baseBranchOpt.toList ++
        baseBranchOpt.map(b => s"origin/$b").toList ++
        List("origin/feat/base", "feat/base", "origin/main", "main")
    val candidates = rawCandidates.distinct

    headSha match
      case None => baseShaOpt.orElse(baseBranchOpt)
      case Some(_) =>
        val resolved = candidates.zipWithIndex.flatMap { case (ref, idx) =>
          val mb =
            os.proc("git", "-C", repo.toString, "merge-base", "HEAD", ref).call(check = false, mergeErrIntoOut = true)
          if mb.exitCode != 0 then None
          else
            val sha = mb.out.trim()
            if sha.isEmpty then None
            else
              val cntRes = os
                .proc("git", "-C", repo.toString, "rev-list", "--count", s"$sha..HEAD")
                .call(check = false, mergeErrIntoOut = true)
              val dist =
                if cntRes.exitCode == 0 then cntRes.out.trim().toLongOption.getOrElse(Long.MaxValue) else Long.MaxValue
              Some((sha, dist, idx))
        }
        resolved.sortBy { case (_, dist, idx) => (dist, idx) }.headOption.map(_._1).orElse(Some("HEAD"))

  /**
   * Read-only diff stats for a delegate receipt card (fail-soft).
   * Priority:
   *   1. Declared merge commit (`mergeDiffStat(rec)`), if already merged;
   *   2. Dedicated worktree / baseSha diff (`git diff --numstat <effectiveBase>`),
   *      covering committed + uncommitted changes while filtering binary & lockfiles.
   * Returns `None` when non-git, read-only (0/0), or no isolated worktree/base.
   */
  def worktreeDiffStat(rec: DelegateRegistry.Record): Option[DiffSummary] =
    Try {
      mergeDiffStat(rec)
        .filter(m => m.added > 0 || m.removed > 0 || m.files.nonEmpty)
        .map(m => DiffSummary(m.added, m.removed, m.files.size, "merge"))
        .orElse {
          val wtOpt = rec.worktree.map(_.trim).filter(_.nonEmpty)
          if wtOpt.isEmpty && rec.baseSha.forall(_.trim.isEmpty) then None
          else
            val repo = os.Path(wtOpt.getOrElse(rec.cwd))
            if !os.exists(repo) || !GitWorktrees.isGitRepo(repo) then None
            else
              resolveWorktreeBase(repo, rec).flatMap { ref =>
                val res = os
                  .proc("git", "-C", repo.toString, "diff", "--numstat", ref)
                  .call(check = false, mergeErrIntoOut = true)
                if res.exitCode != 0 then None
                else
                  val (_, _, allFiles) = parseNumstatOutput(res.out.trim())
                  val files = allFiles.filterNot(f => isIgnoredDiffPath(f.path))
                  val added = files.map(_.added).sum
                  val removed = files.map(_.removed).sum
                  Option.when(added > 0 || removed > 0 || files.nonEmpty)(
                    DiffSummary(added, removed, files.size, "worktree")
                  )
              }
        }
    }.getOrElse(None)

  private def parseNumstatOutput(raw: String): (Long, Long, List[FileDiffStat]) =
    val files = raw.linesIterator.flatMap { line =>
      line.split('\t').toList match
        case adds :: dels :: pathParts if pathParts.nonEmpty && adds.forall(_.isDigit) && dels.forall(_.isDigit) =>
          Some(FileDiffStat(pathParts.mkString("\t"), adds.toLong, dels.toLong))
        case _ => None // binary（`- -`）/ 畸形行不计
    }.toList
    (files.map(_.added).sum, files.map(_.removed).sum, files)

  /** `git diff --numstat from..to` 的逐文件统计与总计（基工作区视角）。fail-soft。 */
  private def numstat(repo: os.Path, from: String, to: String): Option[(Long, Long, List[FileDiffStat])] =
    Try {
      val res = os
        .proc("git", "-C", repo.toString, "diff", "--numstat", s"$from..$to")
        .call(check = false, mergeErrIntoOut = true)
      if res.exitCode != 0 then None
      else Some(parseNumstatOutput(res.out.trim()))
    }.getOrElse(None)

end DelegateWorkReport
