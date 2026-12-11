# Fix 6 Failing CI Gates (Run 48683805856)

Restore green status across the 6 failing CI gates on `feat/base` (`edbb7fa82`):
1. Cross-platform blocking gates (`test-visual-report-paths.py` portable `DATA_ROOT` path initializers)
2. Dead Logging Gate (`GatewayMain.scala` `IO(logger.warn(...))` double-wrap)
3. Plugin seed parity (`tools/plugin-seed-parity` alignment with `visual-report` 2.0.3 Chinese `SKILL.md`)
4. Dropdown contract (`tests/project-open-contract.test.mjs` light/dark token expectations)
5. Lint (`CanvasTabProjectResolver.scala` early `return` removal + `scalafix` `OrganizeImports`)
6. Static quality gates (`check-sdd.mjs` archive transition/parked-draft handling, promoted specs, and `scripts/tests/` trace coverage)
