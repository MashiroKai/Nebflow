# Design

Keep all 6 gate checks strict without weakening assertions:
- Restore `DATA_ROOT` portable path initialization in the 14 `visual-report` demo Python scripts.
- Drop the redundant outer `IO(...)` around `logger.warn(...)` in `GatewayMain.scala`.
- Update `tools/plugin-seed-parity` to recognize `visual-report` 2.0.3's Chinese `## 强制条款` heading and `core/SKILL.md` semantic color/indent sentinels.
- Update `tests/project-open-contract.test.mjs` expected computed styles to match `base.css` and `design-system.css` tokens.
- Replace early `return`s in `CanvasTabProjectResolver.scala` with `Option.orElse` and apply `scalafix` + `scalafmtAll`.
- Complete archived OpenSpec tasks/promotions for `standref-seal`, teach `check-sdd.mjs` sequential archive superseding, legacy ID normalization, active-delta coverage, and parked-draft detection, and trace all modified `scripts/tests/` files.
