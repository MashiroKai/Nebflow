# Memory Index Layer

## Intent
Add a case-only navigation file `~/.stand/Memory.md` for the root session. It points to authoritative memory sources without duplicating remembered facts.

## Scope
- Root system prompt explains when to read the index and how to write one scenario → source case per line.
- Memory.md direct writes through Write/Edit/MultiEdit validate every non-empty line and refuse content that is not a case, with actionable rewrite guidance.
- Memory.md is a protected authoritative file. Bash command text naming it is denied before execution; opaque/unrecognized post-write changes are checked and restored with an audit record.
- Preserve profile database and existing User.md/Soul.md content. Preserve the existing two-library lookup order.
- Update a tracked memory-consolidation seed if one exists; runtime private copy remains author-owned.

## Case syntax
A valid line is a markdown list item (`-` or `*`), a trigger phrase, an arrow or colon separator, and a memory-source locator. Blank lines are ignored. Example: `- When choosing visual style → profile-db K3`. Invalid: `- Kai prefers compact blue UI`.

## Known limitations
Bash detection remains command-text/target heuristic. Shell programs can construct paths dynamically, obscure paths through aliases/variables, or modify the file via opaque code. The guard cannot prove that every such write is intercepted. Post-write verification applies only when the Memory.md target was captured; do not describe this as complete isolation or as proof that all redirects/scripts/variable paths are rejected.

## Skill source boundary
No tracked `memory-consolidation` skill seed exists in this repository. Required runtime synchronization target: `C:\Users\admin\.stand\skills\memory-consolidation\SKILL.md` (data-root private copy; do not modify in this batch). Add a Memory.md-only consolidation subsection: one case per line; delete facts and summaries rather than consolidating them; keep the existing User.md/Soul.md persona-only rules and the profile-before-recall lookup order unchanged.
