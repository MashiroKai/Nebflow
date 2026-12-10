# Design: Memory Index Layer

## Overview
- `~/.stand/Memory.md` is a case-only navigation index for the root session (`- <trigger> -> <memory-source>`).
- `MemoryIndexSeed` seeds the default index file when missing without overwriting user edits.
- Direct writes to `Memory.md` via Write/Edit/MultiEdit validate every non-empty line and reject non-case facts/summaries.
- Protected authoritative file guards intercept Shell/Bash writes and restore unauthorized opaque mutations with audit logs.
