# Contributing

This guide is for developers preparing changes to this repository. It covers environment setup, building, testing, and the branch/commit/PR conventions. Daily development happens on the internal USTC Git instance (`git.ustc.edu.cn:kaiyu/stand`), while the GitHub repository (`github.com/MashiroKai/Nebflow`, remote `origin`) serves as the active CI and release repository.

## Prerequisites

| Requirement | Version | Notes |
|---|---|---|
| JDK | 23 for local development | GitHub build/test jobs use Temurin 23; the runtime floor remains 21 and artifact bytecode targets 17 |
| sbt | 1.10.10 | Pinned in `project/build.properties` |
| Node.js | 20 | Web bundle, locked tooling, script tests, and checkout-only static checks |

No `.jvmopts` or `.sdkmanrc` is used; toolchain versions live in `project/build.properties` and the CI workflow.

**Two constants, not one number — the build JDK and the artifact's bytecode target are deliberately different.** `-release:17` in `build.sbt` sets the *artifact* target (class-file major 61), while the *runtime floor* stays 21. Do not "fix" `-release:17` back to `-release:21`:

- A major-65 artifact cannot even be loaded by a 17 JVM, so the human-readable `requires Java 21` refusal (`src/main/scala/nebflow/core/JvmRequirement.scala`) becomes unreachable — the start gate never runs — and `stand update | doctor | version`, the self-repair path a user needs *on the machine being upgraded*, are welded shut.
- It does not loosen the API surface: `-release` pins both the API surface and the bytecode target, and release 17's API surface is a subset of 21's. The 21 floor is enforced at runtime by the `GatewayMain` start gate, `doctor`, the installers, the Dockerfile, and `scripts/check-jdk-baseline.sh`.
- Scala 3.5.2 cannot split "API surface 21 / bytecode 17" (`-release` and `-java-output-version` are the same setting; supplying both yields `Flag -java-output-version set repeatedly`, and `-java-output-version:17` alone lowers the API surface too).

Consequently `scripts/check-jdk-baseline.sh` asserts `-release == JDK_BYTECODE_TARGET` (A-5), that the target is strictly below the floor (A-7a), and that the built jar's `nebflow/Main.class` is major 61 (A-7b) with the 17-side behaviour checked at runtime (A-6) — see the script header.

## Build and run locally

```bash
sbt compile        # compile
sbt assembly       # fat JAR -> target/scala-3.5.2/
sbt run            # start the web server at http://localhost:6138
```

To isolate a dev server from the running gateway (default port 6138), give it its own home and port (`--home` / `--port` are global flags):

```bash
sbt "run --home /tmp/nb-dev --port 8090"
```

The web frontend is vanilla JS served from `src/main/resources/web` — a plain `sbt run` serves live sources with no npm step. The production bundle is built separately:

```bash
npm ci
node scripts/build-web.mjs    # esbuild bundle -> build/web-dist
```

The `Makefile` wraps the common invocations: `make compile`, `make run`, `make assembly`, `make install` (JAR to `~/.local/bin`), and `make check` (compile + format/lint checks, see [Code style](#code-style)).

### Local hot-restart anti-rollback discipline

To prevent split-brain version drift between a running `:6138` instance (e.g., launched from `target/scala-3.5.2/`) and the `stand` CLI on `PATH` (which can cause `stand version` or `stand restart` to resolve an older jar):

1. **Dual-Sync (before cutting `:6138`)**: Whenever hot-restarting or swapping the local `:6138` instance, sync the target assembly jar into the CLI install directory matched by `PATH` (`%LOCALAPPDATA%\stand\` on Windows; the `stand` install dir such as `~/.stand/bin` on macOS/Linux), update `current-version` (when pointer layout is used or maintained), and back up any existing same-name jar before replacing it (keeping older version jars intact as rollback points).
2. **Dual-Verify Gate (after cutting `:6138`)**: After the new instance is up, verify BOTH:
   - `GET http://127.0.0.1:6138/api/health` returns `"version"` matching the target version, AND
   - terminal `stand version` outputs the same target version.
   If either check fails, roll back or fail closed rather than leaving a split state. `ops/stand-restart.sh` automates both steps (`sync_cli_install_dir` and `verify_dual_version_gate`).

## Bot feature hidden by default

Resident Bot and temp-session entries ship sealed in every build (including release installers); enable them locally with `"features": { "bot": true }` in `<home>/nebflow.json` and reload — the switch is `src/main/resources/web/js/featureFlags.js` → `botEnabled()`.

## Delegate progress notifications
The top-level `stand.json` setting `"delegateProgressNotifications": true` opts into
held delegate progress messages. It defaults to false when absent. Terminal delegate
notifications are unaffected. Set the key to false or remove it to suppress progress.

## Testing

### Backend (Scala, munit)

```bash
sbt test                                  # full suite: ~2000+ cases, expect roughly 35–40 minutes
sbt "testOnly nebflow.core.BrandingSpec"  # directed run — fast inner loop
```

Tests execute sequentially (`Test / parallelExecution := false`) because suites share some global state — don't re-enable parallelism casually. Scope with `testOnly <package>.<SpecName>`; the full suite is **not** a per-branch condition any more (see the staged gates below).

### Test gates by state (author ruling, revised 2026-11-22)

Suite breadth is staged by state, never by branch. A green branch proves only the branch's own tree; the defects that matter at merge time — symbol/route/token collisions, duplicated single sources, conflicting defaults — exist only in the merged tree. So the merged tree is pinned by a cheap smoke, while the full suite runs on an auditable cadence instead. The authoritative text is the installed `stand-dev` plugin's `skills/stand-dev/references/engine/merge-pipeline.md` ("Test and verification gates"); this section is the repository-side summary and wins where it is more concrete.

| Gate | When | What runs |
|---|---|---|
| Branch gate | Every `feat/*` / `bug/*` branch before it is offered for merge | `sbt compile` (or `make compile`) + directed `testOnly` covering the touched scope + `make fmt-check` + `sbt "scalafix --check"` + `npm run check:static` (design/static legs: focus-ring F7/F8, flat-buttons, glass, input-surface, panel-unify, ui-structure, copy-budget, button-source, mobile-dock-float, test-hermetic, SDD) |
| Merge gate | Immediately after each `--no-ff` merge into `feat/base` | `sbt compile` on the merged `feat/base` tree + `testOnly` for the touched scope, recorded in the merge commit message as `merge gate: compile PASS; testOnly <scope> PASS; tree <sha>` |
| Full gate | Every 100 accumulated merges; always before a deployment; always before a release/beta line update | Full `sbt test` (serial, ~35–40 min) plus the browser legs the release procedure requires |

Do not run the full suite on a feature branch. Do not defer a merge gate past the next merge: a red merge gate blocks further merges — fix forward through a normal branch or revert that merge commit.

Counter (git-authored — no hand-kept counter file):

```bash
# merges since the last witnessed full gate (counts every merge, so it errs toward triggering early)
git rev-list --count --merges "$(git tag --list 'fullgate-[0-9]*' --sort=-v:refname | head -1)^..feat/base"
# audit the witnessed gates
git for-each-ref refs/tags/fullgate-* --format='%(refname:short) %(objectname:short) %(contents:subject)'
```

The chain starts at the `fullgate-000` anchor tag on the commit that introduced this rule (2026-11-22). At 100, run the full gate on `feat/base` and witness a green run with `git tag -a fullgate-<NNN>-<YYYYMMDD> -m "<date, JDK, command, exit, counts, evidence path, merge range>"`. Scheduling: the former 02:00–10:00 host-pressure window (author ruling 2026-11-22, evidence: compressed memory peaks ~7.8 GB, swap ~25 GB) was **revoked by author instruction on 2026-11-30** and no longer applies — the full gate and any other long sbt run or heavy suite may start and run at any hour, and no gate trigger is deferred by that clock window any more. Deferral now follows real host load only, and a running full gate still excludes starting other heavy suites in parallel. Historical rulings and reports citing the window stay on record but are superseded on this point.

A red full gate blocks merges; localize the break by block search (test the 25-merge block boundaries in a separate worktree, then bisect inside the identified block), never by repeated whole-suite guesses. Never rewrite or delete an existing `fullgate-*` tag.

Staging changes suite width and frequency only, not acceptance: author word-for-word review, real-application full-shell evidence (screenshots, geometry/numeric assertions, motion recordings) and isolated-instance smoke for a changed surface stay mandatory, and no green gate of any kind is acceptance.

### Frontend (Playwright)

Browser specs live in `tests/*.spec.mjs` and come in two kinds:

- **Self-contained specs** stub their own backend on an ephemeral port (e.g. `tests/orbit-anim.spec.mjs`) — no running instance needed.
- **Instance-backed specs** (e.g. `tests/smoke.spec.mjs`) drive a real server: point them at it with `BASE_URL` and authenticate with `NEBFLOW_TOKEN` (falls back to the instance's `~/.nebflow/auth.json`).

```bash
# one-time setup (Playwright is not a package.json dependency; CI installs it the same way)
npm install --no-save --no-package-lock @playwright/test@1.62.0
npx playwright install chromium        # only if no browser is cached yet

npx playwright test tests/orbit-anim.spec.mjs
BASE_URL=http://localhost:8090 NEBFLOW_TOKEN=... npx playwright test tests/smoke.spec.mjs
```

CI runs the smoke suite against a freshly built JAR, so a green local run plus green CI is the bar for frontend changes.

### Mobile composer scale lint

For the main composer at the mobile viewport, the send button's circular border box must be 0.625 times the voice button's circular border-box height, in both dimensions (tolerance 0.5 CSS px). The author confirmed the 40px size and 0.625 coefficient on 2026-11-17. The reference is the voice button's stable 64px interaction box, not the animated canvas sphere diameter. Send and stop remain the same size. The hit boundary must extend at least N=2 CSS px beyond the visual border on all four sides, giving a minimum 44px edge-to-edge reach for the 40px button. The browser gate actually clicks the four axis points 2px outside and checks delivery; the 4px-outside points are recorded but need not hit. This axis-point contract does not claim that the corners of a 44px square are clickable. Desktop and other composers are outside this rule. The self-contained browser gate `node tests/mobile-send-scale.mjs` runs after the Playwright setup above; CI's `mobile-send-scale-lint` is blocking. It samples light and dark at 390×844; it is not a replacement for broader visual and interaction testing.

### Rendered row-center check

Run locally after the Playwright setup above; CI runs the same command in the
`row-center-lint` job without `continue-on-error` (the wider `frontend-specs`
job is currently non-blocking; branch protection is configured separately):

```sh
npx playwright test tests/ask-mail-channel.spec.mjs -g 'row-center' --reporter=line
```

The check audits visible DOM in its mocked main-chat and open Canvas/Ask dock
states; it does not claim to cover unvisited screens or states. A content row is
an in-flow horizontal flex row or single-row grid with at least two visible
items sharing a vertical interval. Legacy inline text plus inline elements is
also measured so unwrapped text cannot evade the check. Text fragments use a
Range; elements use their bounding boxes. The maximum pairwise vertical-center
spread above 1 CSS px fails, with selectors and measurements. One pixel allows
layout rounding (the corrected ASK row measured 0.016px), while a 4px defect
still fails. Absolutely/fixed positioned elements are not row layout items.

Explicit exemption: `body`, the page-level shell whose children are full panels
rather than adjacent content items. Its differing panel heights are reported as
an exemption, not silently dropped or hidden by a larger tolerance. A single
row is a collection of adjacent content items, not a whole page or panel layout.
Add any further exemption with a specific selector and rationale, not a blanket
threshold change. Dynamic, hidden, unrendered and unvisited states require their
own harnesses; an empty report is not a product-wide geometry guarantee.


## Branches and commits

The author designated `feat/base` on 2026-11-17 as this repository's **only long-lived feat base branch** and feature integration baseline, created from local `main` at `0f9f5aab762f601d382e8121fc7c994f366d4c06`. It is reserved: only the author may create or delete it. New development branch names must use scoped `feat/*` or `bug/*`; `fix/*` remains rejected for new branches. Existing `fix/*` development branches are grandfathered for integration into `feat/base`.

Ordinary development, including fixes and batches, starts from and returns to `feat/base` after verification, not directly to `main`. The author-approved release hotfix exception below starts from and returns to `main`. Promote the integrated `feat/base` to `main` in a single feat:base-to-main merge, subject to author approval. Only the author personally pushes release lines; no one may do so on the author's behalf.

The branch classes are:

| Branch | Purpose |
|---|---|
| `main` | Promotion baseline; author controls integration. |
| `feat/base` | Reserved feature integration baseline. |
| `feat/*` | Ordinary development, branched from and merged into `feat/base`. |
| `bug/*` | Normally from and back to `feat/base`; release hotfixes from and back to `main`. |
| `achieve/*` | Archives, for example a JeV preservation branch; not an MR source. |
| `release/beta` | Author-controlled beta release line. |
| `release/stable` | Author-controlled stable release line. |

The author's `release:beta` / `release:stable` terminology maps to `release/beta` / `release/stable`: Git branch names cannot contain a colon. Ordinary development returns to `feat/base`; approved `feat/base` is promoted to `main`, and `main` may be synced back into `feat/base`.

```mermaid
flowchart LR
  BASE[feat/base] --> F[ordinary development]
  F --> BASE
  BASE -->|author promotion| M[main]
  M -->|sync| BASE
  M --> B[bug/* release hotfix]
  B -->|author approval| M
  M -->|author chooses| RB[release/beta]
  M -->|author chooses| RS[release/stable]
  M -. archival .-> A[achieve/*]
```

For a release problem, branch `bug/*` from `main`, fix and verify it, then the author approves and lands it on `main` and chooses whether and where to propagate it. Use `stand-wt.py new NAME --branch bug/NAME --base main --target main`; copy its `Hotfix-Main-Baseline: <sha>` line into the MR description. CI checks that SHA is an ancestor of both `origin/main` and the source checkout; it is an audit record, not proof of a genuine hotfix or authorization. Only the author pushes release lines. Local checks and repository CI only prevent mistakes, cannot prove hotfix authenticity or enforce authority; USTC server permissions and author MR approval are required.

- Stage files explicitly (`git add <file>`); avoid `git add -A`.
- Commit subjects use an optional `type(scope):` prefix; write an English subject describing the intent.

### Landing rules (落支规则 — author ruling 2026-11-19)

The author fixed four landing rules on 2026-11-19, after a red release-line gate had been allowed
to hold up integration work:

1. **Everything in flight lands on the integration line `feat/base`.** Ordinary and in-flight
   batches go to `feat/base` only. A gate that is red on the release line — today the blocking
   `check:static` profile, whose single remaining failure is `sdd` — is **not** a precondition for
   admitting work to the integration line: **release must never block integration**.
2. **Promotion (晋级) precedes a release and is author-triggered.** `main` is advanced by
   *merging* the integration line — or a dedicated landing line `integrate/land-<YYYYMMDD>` — into
   it, as a **merge commit** in the established style (`merge: promote <line> to main`), **not** as
   a fast-forward-only update. *(Existing `AGENTS.md` wording is aligned — 既有 `AGENTS.md` 口径已
   同步，2026-11-19 裁.)*
3. **All release branches derive from `main` only** — `release/beta`, `release/stable`, and any
   future `release/*`, on both the GitHub leg and the USTC leg. Every release branch is cut from
   the promoted `main`; none is cut from another release branch. A release line is **not** a merge
   surface — it receives no merges and is never merged back.
4. **Pushing `main` or `release/*`, and creating release tags, happen only inside the release
   action**, and only on the author's explicit word.

#### Worktree lifecycle (工作树生命周期 — author rulings 2026-11-19 20:31 / 20:33)

Two rulings close the two ends of a worktree's life, and they are one pair: **create in one place,
reclaim in one step**.

1. **Create only through the unified entry (建树统一).** A development worktree is created by
   `python3 scripts/stand-wt.py new <wtname> [--branch <branch>] [--base feat/base]` run in the
   primary checkout (which stays on `dev/main` so `feat/base` remains an isolated, un-checked-out integration line). That entry is what puts the tree at `<project>/.stand/worktrees/<wtname>/`,
   validates the branch name and the merge-base against `feat/base`, and creates the matching
   `.stand/tmp/<wtname>/{delivery,evidence}/` artifact roots. A dispatch brief or a batch must
   **never** hand-write `git worktree add <self-chosen path>`: hand-rolled trees scatter over
   `/private/tmp`, `~/stand-wt` and ad-hoc paths, and a tree outside `.stand/worktrees/` is invisible
   to `stand-wt.py list`, to the artifact manifest and to the reclamation below.
2. **Reclaim the tree and branch as soon as the branch lands (合入即清树删支).** When a branch has landed on the
   integration line (`feat/base` or `main` — the branch tip is now an ancestor of it), both its worktree
   and its branch are reclaimed immediately by default as part of that landing action (via `stand-wt.py land`
   or `stand-wt.py gc --apply`):
   - the actions are `git worktree remove <path>` (**never with `--force`**) followed by `git branch -d <branch>` (**never with `-D`**);
   - three preconditions, any one of which **skips and names** the tree instead of deleting it:
     `git status --porcelain` in that tree is empty, no process holds it (`lsof +D <path>` returns
     nothing), and the tree carries no in-flight operation (`MERGE_HEAD`, `rebase-*`,
     `CHERRY_PICK_HEAD`);
   - **only `pin=true` is exempt** — an author-designated demo/pinned branch (`stand-wt.py new ... --pin`, recorded in `.stand/registry/<wt>.json`) keeps its worktree and branch after landing;
   - the landing report records which trees/branches were removed, how much was reclaimed, and which trees were
     skipped with the reason (including `pin=true`).
3. **Demote unmerged worktrees past the 7-day TTL to branch-only (超 7 天 TTL 自动清 WT 留分支).**
   When an unmerged worktree has no activity past its TTL (default 7 days, configured per-tree in
   `.stand/registry/<wt>.json`), `stand-wt.py gc --apply` reclaims only the worktree directory
   (`git worktree remove <path>`, never `--force`) to free disk and the 10-worktree cap slot, while
   **keeping the Git branch** and updating `.stand/registry/<wt>.json` to `state: "branch_only"`
   (retaining `purpose`, `task_id`, `base_sha`, etc.). The same three safety preconditions apply
   (clean status, no open process, no in-flight git op) and `pin=true` is exempt; dirty worktrees
   are skipped with a warning so uncommitted WIP is never lost.

The guard behind rule 2 is `scripts/check-worktree-cleanup.mjs`, run through
`node scripts/run-checks.mjs --profile worktree` (an opt-in profile: a machine carrying the leftover
backlog is red here until it is reclaimed, and that backlog red must not be mixed into the `static`
profile). It judges every linked worktree of `git worktree list --porcelain` against `main` and
`feat/base` and reports each merged-but-hanging tree as `path / branch / merge criterion`; it exits
`1` only when that state exists in a checkout that has judgeable worktrees, and a CI or hosted
primary checkout with no linked worktree passes while explicitly reporting that there was nothing to
judge.

#### Worktree branch cap (工作树分支上限 — author ruling, 18:28)

Author ruling, verbatim: 「除了我们这些固定的分支之外，就是在用的这个 work tree 分支不可以超过 10 个，不然就得合并」.

1. **Fixed branches are not counted.** The long-lived branches — `main`, `feat/base`, `dev/main`, `develop`,
   `release/*` — sit outside the cap. Every other local branch that has a linked worktree is an
   「在用」 worktree branch.
2. **Cap: at most 10 in-use worktree branches.** When the count exceeds 10, each excess branch must
   either be **merged** into `feat/base` (landing, then reclaim the tree under rule 2 above) or
   **cleaned up** (tree removed and branch retired). Neither may wait indefinitely.
   A patch-equivalent branch (`git cherry feat/base <branch>` shows 0 unlanded patches) that has been
   explicitly authorized may be deleted with `git branch -D`. Re-run the `git cherry` check immediately
   before each deletion; skip and record any branch that is no longer at 0.
3. **Retirement of merged branches.** Merged branches (tip is an ancestor of `feat/base`) are retired
   by default together with their worktree under rule 2 above (`git worktree remove`, never `--force`,
   followed by `git branch -d`, never `-D`), unless `pin=true` in `.stand/registry/<wt>.json`. Branches
   not merged into `feat/base` are not retired by this rule and are listed for an author decision instead.
4. **Protected / pinned branches** (`pin=true` or protected in-flight branches) are never removed by a
   cleanup pass until the author releases them.

#### Current-state anchors (现状锚点 — 2026-11-19)

| Item | Ref | Note |
| --- | --- | --- |
| `main` | `68856bff4` | promotion baseline; tip created by `merge: promote integrate/land-20261118 to main` |
| integration line | `feat/base` @ `41420bed8` | the repository's only long-lived feature integration baseline |
| landing line | `integrate/land-20261119` @ `68d2013ee` | `main` + two red-fix cherry-picks + a version-only commit |

Two release legs hang off `release/beta`; both are currently dormant — neither has published since
2026-10-21 — and neither is a precondition for the integration line:

| Leg | Trigger | Gate |
| --- | --- | --- |
| USTC (GitLab) | branch pipeline on `release/beta` / `release/stable` — `.gitlab-ci.yml:650-651` | `static` job `.gitlab-ci.yml:177` (`allow_failure: false` at `.gitlab-ci.yml:182`, runs on every branch, MR and tag at `.gitlab-ci.yml:185-188`, invoking `npm run check:static` at `.gitlab-ci.yml:226`); the `release` job needs `assembly` (`.gitlab-ci.yml:648`) |
| GitHub | push to `release/beta` — `.github/workflows/release.yml:22`; push to `release/stable` — `.github/workflows/auto-release.yml:17` | stable leg only: `static` job `.github/workflows/auto-release.yml:37`, invoking `npm run check:static` at `.github/workflows/auto-release.yml:52` |

The USTC `static` gate is the red one (its single failure is `sdd`); under rule 1 that is a
release-line concern, never an integration-line admission requirement.

### Release flow

The authoritative text of the release procedure lives on the **spec surface of the Stand Dev package**. A dedicated release spec is being added there and wired to a gate. The frontend design gates of `check:static` resolve their own text from the in-repo `design-language/` set through `scripts/lib/design-spec-source.mjs` (in-repo since 2026-11-21; they are never `SKIP`ped). **Where wording conflicts, that spec surface wins**: this section is only an operation summary and holds no definition authority.

Operation summary (author, 2026-11-19; end-to-end scope ruling 2026-12-09) — after the integration line is approved and promoted to `main` (rule 2 above), the author alone controls the release:

**Hard rule — "Release" means end-to-end CI/CD to `mystand.space`**:
Whenever the author says **"release"** (including Beta or stable releases), it defaults to **completing the full CI/CD release pipeline all the way to the official website (`mystand.space`)**:
1. **Version bump & tag**: Update `VERSION` and create/push tag `v<VERSION>` (for Beta, `YYYY.MM.DD-beta.N`).
2. **CI/CD build & binary asset upload**: Run the release pipeline (`release/beta` → `.github/workflows/release.yml`, `release/stable` → `.github/workflows/auto-release.yml`) or authorized release build, upload the fat JAR to **both** GitHub Release assets and the Aliyun OSS `nebflow-releases` mirror along with the channel pointer (`latest-beta-version.txt` / `latest-version.txt`), and pass the public-GET read-back gate (`scripts/release-oss-verify.py`).
3. **`stand-website` manifest & deployment verification**: Update the `stand-website` update manifest (`public/updates/manifest-beta.json` / `manifest.json`) and verify the official website (`mystand.space`) deployment serves the new version and valid download URLs.
4. **Prohibition**: Never report a release as complete after only pushing a tag, creating an empty GitHub Release (without binary assets), skipping OSS mirror/pointer upload, or before `mystand.space` is updated and verified.

Standard branch-promotion steps:
1. Check out `main`, so the release candidate is the promoted `main` content.
2. Run the full release gate set **on `main`** — the blocking static profile plus the pre-release full E2E gate.
3. Only when everything is green, **push (fast-forward)** to the derived release line (`release/beta`; `release/stable` the same way) to trigger its release legs.

**3-platform CI matrix & pre-release startup smoke gate (2026-12-09)**:
- **PR / main CI matrix (`.github/workflows/ci.yml`)**: `compile` and `smoke-test` run across `ubuntu-latest`, `windows-latest`, and `macos-14` (Apple Silicon), executing Scala compilation, platform-sensitive core unit tests (`FileChangeTracker*`, `PathUtilSpec`, `MovePathSpec`, `Shell*`, `ProcessManagerSpec`, `WindowlessTaskActionSpec`, etc.), and fresh-environment startup smoke.
- **Pre-release real startup smoke gate (`release.yml` & `auto-release.yml` → `startup-smoke` job)**: before `release` can create a tag, publish a GitHub Release, or upload to Aliyun OSS, all three platforms (`ubuntu-latest`, `windows-latest`, `macos-14`) must pass `node scripts/smoke-startup.mjs` in a fresh isolated temp `STAND_HOME`/`HOME` (`stand version` without `v` prefix → `stand start` real daemon spawn → `/api/health` 200 OK → `stand stop` process cleanup, dumping `daemon.out`/`stand.log` tails on failure). Any single platform failure blocks the release.

Beta `VERSION` numbering (`YYYY.MM.DD-beta.N`, e.g. `2026.12.07-beta.1`): the trailing `N` is used **only to distinguish multiple beta releases on the same calendar day** (`.1 → .2 → .3`); **across calendar days it resets to `.1`** (e.g. `2026.12.06-beta.6` is followed the next day by `2026.12.07-beta.1`, never `.7`).

Release lines are downstream only: never merge or write them back to `main`. `release/stable` is cut from the same promoted `main` and released the same way once the beta is verified. Ordinary fixes start from and return to the integration line before promotion; approved release hotfixes follow the `main` procedure above.

### Local guard

`tools/stand-branch-guard --help` documents exit codes and invocation. Check names with `--check-branch NAME` and MR sources with `--check-pr-source NAME`. To opt into pre-push checks, install a hook in the active worktree's hooks path (do not overwrite an existing hook); its body can call `exec /absolute/path/to/tools/stand-branch-guard --check-push "$@"`. Git supplies destination records on stdin. `--allow` is a deliberate local override, not permission to push or bypass server rules; the author alone may authorize protected pushes. Tags are not branch destinations. The guard does not enforce the separate prohibition on direct USTC pushes; server permissions and operator discipline must do so.

### USTC server protection checklist (author only)

1. In the project, inspect **Settings → Repository → Protected branches** (or the equivalent for the installed GitLab version); record existing rules and overlapping wildcard effects before changing them.
2. Protect `main`, `feat/base`, `release/beta`, and `release/stable`. Set push/merge permissions to the named author only where the installed edition supports per-user rules; otherwise use the narrowest role available and restrict membership accordingly. Disable force pushes and deletion for these branches. Configure required review and successful pipelines where supported. Verify the effective permissions, including broader wildcard rules and administrative bypasses.
3. Restrict USTC write access so non-authors cannot push directly. Ordinary development MRs target `feat/base`; promotion to `main` is the single feat:base merge. The author must approve every `bug/*` hotfix MR targeting `main` and alone push the chosen release line. GitLab branch protection by itself may not enforce source-name restrictions or distinguish one user from others with the same role; use an instance-supported server-side push/MR rule or author-controlled permissions, and document any edition limitation rather than claiming enforcement.
4. Permit **merge commits** on promotion: do not force a fast-forward-only merge method — a promotion merge commit must stay visible in `main`'s history. Test with a non-author account and disposable branches: forbidden direct pushes and unauthorized merges must fail; allowed author workflow and source-name checks must behave as intended. Do not force-update protected refs during testing.
5. On USTC, archive the legacy branches as `achieve/beta-20261116` and `achieve/release-20261116`, verify the archive refs point to the original tips, then delete the legacy branches. Adjust protection only as necessary under author control; do not delete before verification. Confirm the new release-line protections and pipelines before publication.

## Delivery artifacts and pull requests

The platform-wide worktree and temporary artifact rules are authoritative in the installed stand-dev plugin's `skills/stand-dev/references/engine/workspace-artifacts.md`.

For this repository, use `python3 scripts/stand-wt.py [--root <project-checkout>] new <wtname> [--branch <branch>]`; the same optional `--root` (alias `--project`) selects the project for `list`, `audit`, and `clean`. `python3 scripts/check-delivery.py --root <checkout> --manifest-only` checks a selected checkout.

Each development branch delivers one tracked `delivery/<batch-name>/` directory per reviewed range. Use a short, unique batch name. Commit reviewable artifacts, not credentials, private data, bulky logs or transient execution evidence; process evidence remains untracked in the platform-prescribed temporary location. Sanitize screenshots and keep them reasonably sized. Committed artifacts travel with the reviewed commit and survive across machines; reviewers must assess their content, not merely their existence.

For changes to `src/main/resources/web/`, provide `before.png` and `after.png` of the same scenario and viewport, plus `screenshots.md` with **Viewport**, **Scenario**, and **Fixture or command** headings and reproducible values. For changes to `src/main/scala/`, `src/main/java/`, `openspec/specs/`, or `openspec/changes/`, provide `changes.md` with **What**, **Why**, and **Impact**; `state-machine.md` with before and after Mermaid `stateDiagram` diagrams; and `behavior.md` with a before/after Mermaid comparison diagram. Explicitly show unchanged states or behavior when applicable. If both classes apply, deliver both sets. Reviewers must also classify other paths manually (including design or frontend changes outside these prefixes) and require the corresponding artifacts; the path classifier is not a semantic proof.

`npm run check:wt` and the default static profile check the inferred linked-worktree manifest; use `stand-wt.py audit <wtname>` to refresh it. The primary checkout explicitly reports the local-only check as skipped.

Check the exact commits with `python3 scripts/check-delivery.py --base <base-commit> --head <head-commit>` (head defaults to `HEAD`). It inspects committed Git trees and the diff, not uncommitted files; it requires a single changed delivery directory and each required file to change within the range. The check validates PNG signatures and document markers only, not image decoding, visual equivalence, diagram correctness, or completeness. It fails closed for bad revisions and missing artifacts. Both CI surfaces run it for pull/merge requests against the declared diff base. Check each branch's complete review range locally as well; a later change must update its own delivery. The template records the paths and the human completeness attestation.

When stopping a branch and reporting its SHA, also report its `delivery/<batch-name>/` path and attest which required artifacts are complete, or explicitly say none is applicable with the reviewed classification and explain any missing artifacts. Once a branch passes full green verification, merge it promptly into the local `feat/base` baseline by default so subsequent work builds on the latest baseline; `git push`, `publish`, `tag`, promoting `feat/base` to `main`/release lines, and restarting production services still require explicit author approval.

## Pull requests

- Ordinary USTC MRs target `feat/base` and use `feat/*` or `bug/*` sources, with existing `fix/*` branches grandfathered. Only the separate `feat/base` promotion and author-approved `bug/*` release hotfixes target `main`. The author opens MRs and merges after verification; keep each diff minimal and scoped to one change. Contributors and agents do not push directly to USTC.
- Before opening: run the gates appropriate to the change and affected tests. For Scala changes run `sbt compile` and `make check` (scalafmt + scalafix); for frontend changes run the type/cycle gates and the affected Playwright specs (see below).
- The static quality job is blocking in both `.github/workflows/ci.yml` and `.gitlab-ci.yml`; the latter includes merge requests and every branch. `.github/workflows/auto-release.yml` also requires this same entrypoint before building. Existing advisory browser jobs remain advisory. Configuration describes intended execution, not evidence that a remote CI run has passed.

## Code style

- **Scala 3** (3.5.2, significant indentation). Formatting is enforced by scalafmt and scalafix — `make check` runs `sbt scalafmtCheckAll "scalafix --check"`. The compiler runs with `-Xfatal-warnings`: fix the warning, don't suppress it.
- **Frontend** is vanilla JS with no TypeScript build step. The shared registry in `scripts/run-checks.mjs` owns checkout-only check membership. Install pinned tools with `npm ci`; no check downloads a compiler or linter implicitly.

Canvas control changes: add `canvas-button` to each new canvas button and register dynamic emitters in `scripts/check-canvas-buttons.mjs`; reader templates are scanned automatically. Run `npm run check:frontend` and the affected visual fixture. The current registry is not a complete DOM-wide proof, especially for embedded content.

### Windows windowless execution

- On Windows, every scheduled task registration (`\NebflowGuard`, `\NebflowAutoStart`, `StandApplyRestart`, doctor/drill tasks) and fire-and-forget console helper MUST route through `nebflow.shared.WindowlessTaskAction` (`wrapTaskAction` / `wrapHeadlessProcess`). Direct `<Exec>` task actions invoking `powershell.exe` / `cmd.exe` / `java.exe` / `.cmd` without `WindowlessTaskAction` are forbidden.
- Keep `<LogonType>InteractiveToken</LogonType>` (gateway child processes and door focus require the user's interactive session; never switch to `S4U` or non-interactive logon). On Win11 (`build >= 22000`), `WindowlessTaskAction` wraps via `conhost.exe --headless`; on pre-Win11 it falls back to `-WindowStyle Hidden`.
- Never decode `schtasks` output via `scala.sys.process..!!` (throws `MalformedInputException` under OEM 936/GBK); use `nebflow.shared.ChildProcOutput.runAndDecode` / `decodeChildOutput`.
- Enforced by `node scripts/check-windowless-win.mjs` inside `npm run check:static` (exemptions in `scripts/check-windowless-win.exemptions.json` must carry a retirement condition and ratchet down only).

### Cross-platform compatibility

- **Platform tiers**:
  - **Tier 1 (blocking delivery)**: **Windows 11 (x64)** and **macOS (arm64)** — core features, windowless execution, installer scripts, and smoke tests must pass on both.
  - **Tier 2 (CI gate)**: **Linux (Ubuntu x64)** — runs cross-platform static gates, frontend unit tests, and cross-platform Scala unit tests on every PR; desktop GUI, Windows Task Scheduler, and macOS Seatbelt features are not required here.
  - **Tier 3 (best effort)**: other POSIX distributions (Linux arm64, Intel macOS).
- **Forbidden patterns**:
  - Hardcoded path separators (`/` vs `\`), raw `/` vs `\` string comparisons without normalization, or hardcoded `/Library/Java/...`, `/Users/...`, or `/tmp/...` paths in shared code/tests.
  - Case-sensitivity assumptions (Windows and macOS default filesystems are case-insensitive; never distinguish files by case alone).
  - Hardcoded shells or interpreter aliases (`sh -c`, `bash`, `cmd /c`, bare `python3`) without cross-platform resolution.
  - Uncontrolled line endings (`.gitattributes` enforces LF for source and CRLF for `.ps1`/`.bat`; scripts comparing text/hashes must normalize `\r?\n`).
  - Bare platform-specific APIs without OS guards (`process.getuid()`, `import pwd`/`fcntl`/`termios`, `chmod`, `os.symlink` without capability check, `PosixFileAttributeView`, `sandbox-exec`).
- **Required abstractions**: use `java.nio.file.Path`, Node `path.join` / `path.posix` normalization, Python `pathlib.Path.home()` (never rely solely on `HOME` on Windows), and centralized OS helpers (`CredentialFileAcl.isWindows`, `ExecutorRegistry.isWindows`, `process.platform`, `terminateTree`).
- **Tests & DoD**: never silently swallow assertions via `if (!isWindows) { ... }`. Platform-specific skips MUST use explicit, countable `assume(cond, "[PLATFORM:posix-only] ...")` / `[PLATFORM:win-only]` / `[CAPABILITY:...]` markers. Pure OS features (NTFS ACL / Task Scheduler / Seatbelt / `launchd`) must actually run on their corresponding Tier 1 host before release.
- Enforced by `node scripts/check-cross-platform.mjs` (parallel to `check-windowless-win.mjs`; existing debt is tracked in `scripts/check-cross-platform.exemptions.json`, new violations fail closed).

### Checkout-only quality gates

```bash
npm ci
npm run check:static                       # shared blocking static profile
npm run test:scripts                       # node --test scripts/tests/*.test.mjs
npm run lint:tools                         # new/modified engineering tools only
npm run check:sdd                          # all current/change/archive artifacts, no diff coverage claim
npm run check:sdd-changed -- --base main    # explicit base, additional changed-path coverage
npm run check:openspec -- --download        # pinned upstream validator; requires network
node scripts/run-checks.mjs --profile static --list
make frontend-gates                       # dependency-free Node source sentinels only
make check-static                         # same as npm run check:static
```

`make check-sdd`, `make test-scripts`, and `make lint-tools` wrap the corresponding npm scripts. These Node-only targets do not probe Maven mirrors or start services. `make check` additionally runs Scala compilation/format/lint. Installed-plugin parity remains an explicit `make plugin-seed-parity` check; it is not a checkout-only success signal. JVM, browser, runtime, and live-plugin checks remain separate and need their own prerequisites and evidence.

The static profile reuses the existing frontend/CI source checks plus tooling lint, script tests, and SDD validation. It reports each named command's elapsed time and exit status, with bounded execution and heartbeat output; spawn failures, signals, and timeouts fail the profile. `--list`/`--dry-run` prints commands without running them. The optional `sdd-changed` profile requires `--base` and rejects invalid Git refs; the default static profile always validates full SDD artifacts without a base. Structural trace validation does not execute referenced tests or establish semantic correctness.

`check-js-types.mjs` uses locked local TypeScript and compares recognized source diagnostics against `tests/type-baseline.json`. Configuration errors, unknown output (including unexplained indented output), empty failed output, process errors, signals, and timeouts fail closed. `--update` writes a baseline only after valid compiler output; use it only to reduce reviewed type debt, never to hide a regression. Static import cycles fail the cycle gate; dynamic `import()` is the existing escape hatch where appropriate.

**System prefix `## System CLI` parity**: Any change to the agent-facing `stand` CLI surface MUST synchronously update `## System CLI` in `src/main/resources/seed/prompt-prefix.md`. `prompt-prefix.md` MUST NOT contain `tools/` relative paths (such as `tools/stand-*`); only real global `stand <command>` entries registered in `CommandRegistry` are allowed (enforced by `SystemPrefixCliSpec`).

### Visual regression baseline

`tests/visual/` + `scripts/visual-baseline.mjs` (adopted 2026-11-01) render six scenarios (`--list`) in dark and light through a **zero-port** harness — `page.route` serves `src/main/resources/web` from disk with a MockWS injection, so it structurally cannot reach a running instance (or the host gateway port) — and pixel-compare each shot against a committed baseline PNG.

```bash
make check-visual              # = node scripts/visual-baseline.mjs --check --max-ratio 0.0005 (gate)
make check-visual VISUAL_MAX_RATIO=0   # strict zero-diff run
make visual-baseline          # = --update → writes a DRAFT into the review area only (never the committed baseline)
make visual-baseline-promote  # = --promote --i-reviewed → pushes that reviewed draft into tests/visual/baseline/
node scripts/visual-baseline.mjs --check --filter canvas --determinism
```

Baselines are stored **per host platform key**: `tests/visual/baseline/<process.platform>-<browserLabel>/` (e.g. `win32-msedge-156`, `darwin-chromium-151`). Pixels are not comparable across OS/browser builds, so a host without its own baseline directory reports `MISS` on every shot — a red, never a silent pass. `win32-msedge-156/` was recorded on the author's Windows + Edge host and belongs to the **Windows runner leg**; on another host record your own set with `make visual-baseline` (draft → `.nebflow/visual-baseline/<platform>/baseline-draft/`), eyeball it, then land it with `make visual-baseline-promote` and commit `tests/visual/baseline/<platform>/`. **Recording is two-stage on purpose**: `--update` used to write straight into the committed baseline directory while the docs claimed a review area existed, so a routine re-record silently replaced the reference frames the gate compares against — the review step was unimplementable. Now `--update` cannot touch `tests/visual/baseline/` at all; only `--promote --i-reviewed` can, and a bare CLI `--promote` without the acknowledgement flag is refused with the draft inventory printed. Tolerances are strict zero by default in the script (`--tolerance` / `--max-ratio` widen them explicitly — loosening a baseline is not a fix for a real pixel change); `make check-visual` passes `--max-ratio 0.0005` because both recorded hosts showed 12–16 px of random antialiasing drift on the 1 px pane border of the two monaco scenarios (0.002–0.003%, deterministic within a run, so it is host rendering noise rather than product jitter). Use `make check-visual VISUAL_MAX_RATIO=0` for a strict zero-diff run — recommended on the Windows runner leg, whose baselines were captured noise-free. Run it after frontend changes that can move layout; the GitHub CI legs do not carry it yet (no matching platform baselines there).
