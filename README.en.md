<div align="center">

# Stand

**An organizational-intelligence workspace: humans lead, agents work**

Beyond the super agent comes organizational intelligence — a shared workspace across people and machines: a resident bot that keeps one project, friends and group chat for the human side, and devices that carry the working state with you.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/MashiroKai/stand?include_prereleases&label=release)](https://github.com/MashiroKai/stand/releases)
[![Stars](https://img.shields.io/github/stars/MashiroKai/stand)](https://github.com/MashiroKai/stand/stargazers)
![Platform](https://img.shields.io/badge/platform-macOS%20%7C%20Linux%20%7C%20Windows-lightgrey.svg)

[Website](https://mystand.space) · [Releases](https://github.com/MashiroKai/stand/releases) · [Docs](https://mystand.space/docs)

**[简体中文](README.md) | English**

</div>

![Stand — an organizational-intelligence workspace](docs/assets/readme/hero-en.png)

Stand runs on your own machine: a single self-contained JAR serves a browser-based workspace for chat, multi-agent project orchestration and scheduled work. Your data stays local; cross-device access uses your own Stand account. Startup and brand migration: [REBRAND.md](REBRAND.md).

## The 60-second version

Organizational intelligence has three legs, and all three live in this one workspace:

![Three legs](docs/assets/readme/org-intelligence-en.png)

- **Humans & bots.** One resident bot keeps one project. It has its own persona, avatar and model profile, plus one continuous single-project memory — project background, engineering habits and past decisions stay in it, so you pick up where you left off instead of re-explaining. New ideas and unsettled technical questions go to a **temp session**: read-only discussion that neither pollutes the resident context nor touches your files. When the plan holds up, one `@` hands it to the project's resident bot to execute (`HandoffToBot`) — thinking and doing stay separate and still connect.
- **Humans.** Add friends by account or email, start a group chat, and align on the work in the same workspace — everyone can bring their own bot along, and an agreed task goes straight to an agent. Friend messages travel over device interconnect and are **best-effort**, not guaranteed delivery.
- **Devices.** The device roster shows each machine's online state and transport (direct P2P or relay). Every device is an independent entry: open the console on another machine and take over the running work. Updates roll out to all devices at once.

### Humans & bots: talk in a temp session, hand off with one @

![Temp session and hand-off](docs/assets/readme/bot-handoff-en.png)

### Canvas: the bot reports back, output stays in the project

![Canvas and project output](docs/assets/readme/canvas-report-en.png)

Ask questions against a file; have the bot turn the result into notes and charts that open right inside the project (canvas tabs, markdown / table / image viewers).

### The human steers

The engine does not run off on its own:

- A bot that is unsure asks you through **AskHost**; you can also take over the live session (the browser and other hands-on steps) and hand it back when you are done.
- Before a bot speaks as you — to a friend or to another device — a **send allowed** confirmation card appears (`SendConfirm`). No approval, no outbound message.
- File writes and risky commands are approved per your permission level; delegated work inherits the effective level of the session or bot that dispatched it.

## Quick start

macOS / Linux:

```bash
curl -fsSL https://mystand.space/install.sh | sh
```

Windows (PowerShell):

```powershell
irm https://mystand.space/install.ps1 | iex
```

Then start the workspace:

```bash
stand start    # open http://localhost:6138
```

The install scripts add Java 21 and ripgrep when either is missing. The self-contained JAR on the Releases page runs as-is. Building from source (Java 21+, sbt):

```bash
sbt assembly
```

### Local dev: one-step logged-in panel

`scripts/coldstart-lt.sh` brings up a **separate cold-start instance** in one step — its own home (`/tmp/stand-lt`) and port (**8199**, clear of 6138 and 8097) — then opens the browser **already logged in** at `http://localhost:8199/?ticket=…`, with no mystand.space and no Logto:

```bash
./scripts/coldstart-lt.sh            # cold instance up → browser opens logged in
./scripts/coldstart-lt.sh --no-open  # print the logged-in URL only
DRY_RUN=1 ./scripts/coldstart-lt.sh  # preview everything, touch nothing
```

Knobs: `LT_PORT` (default 8199; **6138 is refused outright** — the script never signals the host instance), `LT_HOME`, `LT_NET` (default `off`, zero external contact), `LT_SECRETS_DIR`. It only talks to the cold instance's loopback port and adds no auth bypass of its own.

## Architecture

![Architecture](docs/assets/readme/architecture-en.png)

Stand is written in **Scala 3** on a self-developed actor runtime (message passing and state management), with **Apache Pekko Typed** providing managed one-shot timers and native Flow result-bridge lifecycles, and **http4s / cats-effect** (HTTP, WebSocket and side-effect orchestration) behind a deliberate layer boundary. Work is organized as **projects → nodes**: the root session dispatches a goal into a node graph (`Delegate`), each node executes in an isolated git worktree, and results are collected along the out-edges and merged. The historical task dispatcher is retired; the root session and `Delegate` (`mode=kernel`) carry that role now. Everything ships as a single self-contained JAR you host yourself — the web UI is served from embedded resources, with no separate frontend build step.

## Channels

- **Weixin (iLink)**: connected through the official ClawBot plugin attached to your OpenClaw host; Stand hosts only the seam and does not implement the iLink protocol. Scan to bind, and no credential is ever stored in the repo or printed in a log. Details: [Weixin (iLink) channel](WEIXIN-ILINK.md).
- **Feishu**: create an enterprise self-built app with the bot capability, paste its App ID / App Secret into the Feishu card in the social panel, verify and save, then bind the conversation — Feishu messages enter that session and replies go back the same way.

More integration detail and screenshots live in the website docs: [mystand.space/docs](https://mystand.space/docs).

## Plugins and skills

Give a project the capability it is missing: plugins stay resident per project once installed, and skills are YAML-frontmatter prompt templates compatible with the Claude Code and Codex ecosystems. Three memory tiers (user / agent / project), MCP external tools, hooks and scheduled tasks are managed from the same panel.

## Contributing & license

Day-to-day development happens on an internal Git instance; the GitHub repository (`github.com/MashiroKai/stand`, remote `origin`) is the active CI and release repository. **External pull requests are not accepted** — issues are welcome instead. Internal branch and commit conventions: [CONTRIBUTING.md](CONTRIBUTING.md).

Brand name, domains and repository URL have exactly one editing point: [`brand.conf`](brand.conf); the rename procedure is in [REBRAND.md](REBRAND.md).

[MIT License](LICENSE) · see [NOTICE.md](NOTICE.md)
