# AGENTS.md

Instructions for AI coding agents working on this repo. `CLAUDE.md` only imports this file, so edit `AGENTS.md`. Reviewers follow [`REVIEW.MD`](REVIEW.MD); human contributors start at [`CONTRIBUTING.md`](CONTRIBUTING.md).

This file holds the rules that apply to every change. The chapters it links carry the detail: read the one a section names before starting that kind of work. What a tool does and how to call it belongs in the code and the served tool guide, not here.

## Commands

```bash
./gradlew test                                                      # Spock suite
./gradlew test --tests "<spec>"                                     # one spec
./gradlew -p ci/groovy2x-spock test -PharnessStrictMetaClass=true   # Groovy 2.5 lane
./gradlew -p ci/groovy24-parse parse24                              # hub Groovy 2.4 parse, sandbox-allowlist and size guard
python tests/sandbox_lint.py                                        # Groovy sandbox lint
pytest tests/ .github/scripts/release_bump.py --doctest-modules     # Python tests
ruff check .
python tools/build-release-app.py                                   # build the two shipped files into dist/
```

Run the ones your change touches before pushing, or rely on the matching CI lanes. Gradle needs JDK 17 or newer.

## Code style

- The hub's Groovy sandbox blocks `Eval`, `GroovyShell`, `Class.forName`, `Runtime.exec`, `new Thread`, `java.io.File`, `getClass()`, `log.isDebugEnabled()` and `Date.format(String, Locale)`. `tests/sandbox_lint.py` holds the full list and checks the two app files, every `libraries/*.groovy` file and the watchdog.
- Files are reached only through the hub's File Manager API.
- Use `atomicState` for state that concurrent executions share and `state` for UI values and counters. Compare device IDs as strings.
- Comment only where the reason is not obvious from the code, and keep a comment shorter than the code it explains.
- Issue and PR numbers may appear in code comments, tests and repo docs. They never appear in text the server sends to a client (descriptions, schemas, guide sections, errors, results), because the reader cannot follow them.
- The parse lane fails a compiled class over 64,000 constant-pool entries or a method over 60,000 bytes. The parent app is close to the class limit, so new code goes into a library method, not the main file.
- A tool that reads or changes a device calls `_requireDeviceToolAccess`; sandbox lint fails without it.

## Design principles

- Read from the hub instead of hand-writing. Accepted types, option lists, control and button catalogs and thresholds come from what the hub returns. Hand-written data that can go stale is allowed only when the hub returns nothing usable, and the PR says why. Instructions in the tool guide are fine; hand-written schemas and catalogs are not.
- A tool does its own job. A caller should not need a second tool to get a schema or to read what a result left out. Workflows that really need several tools are fine.
- Several clients may connect, each with its own token and permissions, but only one client making calls at a time is supported. Do not write code for two clients calling at once, and do not treat a problem that needs that as a defect.
- One client may send reads in parallel. Writes are sent one at a time: say so in the tool description and guide. Do not add locks, retries or read-backs to protect a write from another writer, in the hub UI or elsewhere.
- A result that claims success for a write that did not land is a bug. Refuse the call, or read from the hub what it accepts.
- A write that changes another app refuses when that app is on the Protected apps list, and no `force` argument overrides it.
- Measure a size budget the way the client receives the response: the whole envelope with escaping counted. An optional extra (history, details) never costs the main value.

## Tool design

Read [docs/agents/tool-design.md](docs/agents/tool-design.md) before adding, renaming or re-describing a tool. The rules that hold for every tool:

- Names are `hub_` plus verb-noun, with the verb taken from the chapter's table. `manage_` names a gateway that holds a write; `read_` names a gateway whose every tool is read-only. Ask the maintainer before adding a flat `manage_` tool.
- A read-only tool is reachable from a `hub_read_*` gateway or as a flat tool, never only from a `hub_manage_*` gateway.
- Renames are hard renames: no aliases, no migration shims. Name the replacement in the PR's release notes.
- Parameters and result keys are camelCase and unambiguous (`deviceId`, not `id`).
- Every tool declares all four annotation hints and a display-meta entry (title and one-line summary), in its domain library.
- A write tool's description carries its safety warning and what to check before calling.
- Detail wrapped in `[[FLAT_TRIM]]` must also appear in the served guide, because a flat-mode client cannot see the trimmed text.
- `TOOL_GUIDE.md` is generated from the served guide sections. Edit the served text and regenerate with `python tools/build-tool-guide.py`.
- Do not add `outputSchema` or `structuredContent`.
- A validation error throws `IllegalArgumentException` before any side effect, so the caller can correct and retry. A runtime failure returns `[success: false, error, note]` with text that says how to recover.
- A tool that can return a long list supports `cursor` / `nextCursor`.

Before changing who may call what, read [docs/agents/permissions.md](docs/agents/permissions.md). Every tool sits under the Read or the Write master, destructive writes also need `confirm` and a recent backup, and per-tool overrides and per-client tokens can only deny.

Before changing the transport, request validation or result envelopes, read [docs/agents/mcp-protocol.md](docs/agents/mcp-protocol.md). The endpoint serves two protocol eras, and a change that is right for one can break every client on the other.

## Libraries

Read [docs/agents/library-modules.md](docs/agents/library-modules.md) before adding a library or moving code into one.

- A tool's definition, implementation, private helpers, classification and display meta live in its domain library. The main app keeps gateway membership and the one-line dispatch case.
- `library(...)` is the first line of a library file.
- Handler names passed to `subscribe` and `schedule` are string literals.
- `preferences`, `mappings` and other file-scope closures stay in the app.
- A library never `#include`s another library. A helper several domains use stays in the main app.
- Nothing under `dist/` is committed.

## Testing

Read [docs/testing.md](docs/testing.md) before writing a spec or an e2e test, and before changing a workflow under `.github/workflows/` or a script under `.github/scripts/`.

- Every tool has a direct-call spec and a dispatch-envelope spec.
- A change a client could observe on a live hub adds or updates a `tests/e2e_test.py` scenario in the same PR. Keep that file and the e2e scripts in step with tool names.
- Add to an existing spec file or e2e test before creating a new one. Each new e2e test adds run time to every PR.
- A stub returns what the real hub returns, checked against a live response. A stub that returns what the test needs proves nothing.
- A change to code a hub runs is tested live on a physical hub before merge, with what was run, the result and the tested commit in the PR's Testing section. A contributor who cannot run it says so there and a maintainer runs it. Say plainly what was and was not tested live. See [CONTRIBUTING.md](CONTRIBUTING.md#live-testing-on-a-physical-hub).
- Run the BAT scenarios in `tests/BAT-v2.md` that cover changed behaviour and record the tested revision and results, or say that the run is pending.
- Never create or delete a library as an e2e or BAT fixture.
- A protocol-layer change passes the conformance harness. Neither leg may skip.

Rules for the e2e workflows, because a mistake here exposes the test hub's credentials:

- `hub-e2e.yml` runs on `pull_request_target` so fork PRs can use the test hub. The approval step is the security boundary. Do not restrict the trigger to same-repo branches.
- Never check out or run PR code in `hub-e2e-ephemeral-request.yml`. Never add a secret, a write permission or an Actions cache to the ephemeral `e2e` job.
- A change to a workflow file that runs on `pull_request_target` or `workflow_run` takes effect only after it merges. Validate it with `gh workflow run <workflow> --ref <branch>`.
- A workflow that pushes to `main` uses `RELEASE_DEPLOY_KEY`; PR Guard fails otherwise.
- A pending `Full e2e (runs with label)` status is the gate waiting for a full-run label, not a stuck run. Only the maintainer adds labels.

## Legacy rule engine

`hubitat-mcp-rule.groovy` and the `custom_*` tools are a legacy engine. Bug fixes are accepted; new features go to the native Rule Machine tools. Do not add e2e or BAT coverage for it; cover a fix with unit tests. Its version header is frozen: the release bot never bumps it and PR Guard blocks an edit to it.

## Hub internals

Before working out any hub endpoint, payload or app data model by hand, read `resources/hub2-source/README.md`. It catalogues the hub's own UI code and an endpoint inventory found nowhere else. Add what you learn to that README.

## Firmware support

- Only the current stable Hubitat firmware is supported. Do not add version checks, fallbacks or alternate paths for older firmware.
- A feature from beta firmware is welcome when current stable keeps a working path: an equivalent result, or a clear message that the feature needs newer firmware.
- An existing older-firmware fallback may stay while it costs nothing. One that makes a new test or tool fail is removed, not fixed.

## PR workflow

- Use `.github/pull_request_template.md` and keep every section.
- The title starts with `feat:`, `fix:`, `chore:`, `refactor:`, `docs:`, `test:` or `ci:`, matching the ticked Type of change box. `build:` is reserved for Dependabot.
- `## Release Notes` bullets are what users see in the update prompt, so write them for users. Leave the section blank when nothing is user-facing; never write "None".
- Open the PR as a draft. Only its author marks it ready.
- Aim for 1,000 to 2,000 added lines, tests included. This is a target, not a limit: do not hold back a needed change to meet it.
- Several issues on the same tool go in one PR. When the changes are too large for that, open them as stacked PRs with `gh stack`, which needs branches in this repo, not a fork.
- After a review, fix every finding that is real. A small finding left over at approval goes into the next push if another push is coming for any reason; it is never left behind because it was called a nit.

## Boy Scout rule and scope

- Fix the small things you notice in a file you are already editing, and anything one or two files away that your change makes wrong: stale comments, dead pointers, weak assertions. Name the extra fixes in the PR's Changes section.
- For a large fix (a broad surface, a separate subsystem, a much bigger review), state the finding and ask the user whether to fix it here or elsewhere. The user decides scope.
- When unsure, treat the problem as part of the current work and say so. Do not set a real problem aside on your own.

## Boundaries

Never edit, because the release bot owns them and PR Guard fails the PR:

- version strings (the server header comment, `currentVersion()`, the manifest `version`, the rule app header)
- `packageManifest.json` `releaseNotes` and `dateReleased`
- the `## Version History` section of `README.md`
- `CHANGELOG.md`

Ask first: force-pushes, branch deletion, bypassing hooks, editing another contributor's PR description, anything that touches Z-Wave or Zigbee radios on a live hub.

Fine without asking: local edits, running tests, opening draft PRs, updating your own PR's description, refactors and fixes covered by tests.

## Reference

- [`.github/pull_request_template.md`](.github/pull_request_template.md): PR body structure
- [`REVIEW.MD`](REVIEW.MD): reviewer instructions
- [`docs/agents/tool-design.md`](docs/agents/tool-design.md), [`docs/agents/permissions.md`](docs/agents/permissions.md), [`docs/agents/mcp-protocol.md`](docs/agents/mcp-protocol.md), [`docs/agents/library-modules.md`](docs/agents/library-modules.md): the chapters
- [`docs/testing.md`](docs/testing.md): test harness, e2e lanes and CI
- [`docs/release-automation-design.md`](docs/release-automation-design.md): the release pipeline
