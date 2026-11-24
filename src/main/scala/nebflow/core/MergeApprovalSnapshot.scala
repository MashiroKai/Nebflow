package nebflow.core

/** A read-only approval snapshot. Approval is never a Git write or execution grant. */
object MergeApprovalSnapshot:
  final case class RefTip(ref: String, oid: String)
  final case class Snapshot(target: RefTip, sources: List[RefTip])

  private def validRef(ref: String): Boolean =
    ref.startsWith("refs/heads/") && ref.length <= 512 &&
      !ref.exists(c => c <= ' ' || c == '\u007f') &&
      !ref.contains("..") && !ref.contains("@{") && !ref.contains("\\") &&
      !ref.exists(c => "~^:?*[".contains(c)) &&
      !ref.endsWith("/") && !ref.endsWith(".") &&
      !ref.split('/').exists(p => p.isEmpty || p.startsWith(".") || p.endsWith(".lock"))

  /** Resolve only explicitly named local branch refs in the trusted server-selected repository. */
  def prepare(root: os.Path, target: String, sources: List[String]): Either[String, Snapshot] =
    val refs = target :: sources
    if sources.isEmpty || refs.size > 65 || refs.distinct.size != refs.size || !refs.forall(validRef) then
      Left("MERGE_REFS_INVALID")
    else
      val tips = refs.map(ref => GitWorktrees.resolveRef(root, ref).map(oid => RefTip(ref, oid)))
      if tips.exists(_.isEmpty) then Left("MERGE_REF_UNAVAILABLE")
      else
        val resolved = tips.flatten
        Right(Snapshot(resolved.head, resolved.tail))

  /** Recheck selected sources and target against the original server-side snapshot. */
  def validate(root: os.Path, snapshot: Snapshot, selected: List[String]): Either[String, Unit] =
    val allowed = snapshot.sources.map(t => t.ref -> t.oid).toMap
    if selected.isEmpty || selected.distinct.size != selected.size || !selected.forall(allowed.contains) then
      Left("MERGE_SELECTION_INVALID")
    else
      val expected = snapshot.target :: selected.map(ref => RefTip(ref, allowed(ref)))
      if expected.forall(t => GitWorktrees.resolveRef(root, t.ref).contains(t.oid)) then Right(())
      else Left("MERGE_SNAPSHOT_STALE")
end MergeApprovalSnapshot
