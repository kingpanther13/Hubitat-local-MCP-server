# AGENTS.md

Instructions for AI coding agents working on this repo.

## How these instructions are organized

- `AGENTS.md` is the one file to edit. `CLAUDE.md` only imports it.
- This file holds the rules that apply to every change. Each section names a chapter under `docs/agents/` and says when to read it. Read that chapter before starting that kind of work.
- If a chapter and this file disagree, this file wins. Fix the chapter.
- Before reviewing a pull request, read [`REVIEW.MD`](REVIEW.MD): what to check, what not to raise, which review state to post and how to re-review. Human contributors start at [`CONTRIBUTING.md`](CONTRIBUTING.md).

## When in doubt, read, then ask

When you are unsure about anything (what a request or a rule means, whether a large fix belongs in this PR, whether an action is safe), first read every doc that covers it: this file, the chapter for the area, and the docs they link. If the request and these instructions still leave it unclear, ask the user: the person running you, not the repo owner. Do not assume, and do not answer the question for them. Do not ask a question the docs already answer, one asked only for the sake of asking, or a choice between options you made up yourself: when the docs point one way, take it.

## Commands

```bash
./gradlew test  # Spock suite
./gradlew test --tests "<spec>"  # one spec
./gradlew -p ci/groovy2x-spock test -PharnessStrictMetaClass=true  # Groovy 2.5 lane
./gradlew -p ci/groovy24-parse parse24  # hub Groovy 2.4 parse, sandbox-allowlist and size guard
python tests/sandbox_lint.py  # Groovy sandbox lint; its warnings list hand-written checks to replace with the hub's own
pytest tests/ .github/scripts/release_bump.py --doctest-modules  # Python tests
ruff check .
python tools/build-tool-guide.py  # regenerate TOOL_GUIDE.md
python tools/build-release-app.py  # build the two shipped files into dist/
```

Run the ones your change touches before pushing, or rely on the matching CI lanes. Gradle needs JDK 17 or newer.

## Code

- The hub runs Groovy 2.4 in a sandbox that blocks reflection, threads, `java.io.File`, `Eval` and more. Run sandbox lint rather than guessing: it checks the two app files, every library and the watchdog.
- Use `atomicState` for state that concurrent executions share and `state` for UI values and counters. Compare device IDs as strings.
- Comment only where the reason is not obvious from the code, and keep the comment shorter than the code it explains.
- Issue and PR numbers may appear in code comments, tests and repo docs. They never appear in text the server sends to a client, because the reader cannot follow them.
- Libraries compile into the parent app's class, which the parse lane holds at its baseline size: a change that adds code to either frees as many entries as it adds ([docs/testing.md](docs/testing.md#additive-hub-closer-lanes)).
- A tool that reads or changes a device calls `_requireDeviceToolAccess`. Sandbox lint fails without it.
- Before working out a hub endpoint, payload or app data model by hand, read `resources/hub2-source/README.md`: it catalogues the hub's own UI code and an endpoint inventory found nowhere else. Add what you learn to it.

## Design principles

- Read from the hub instead of hand-writing. Accepted types, option lists, control and button catalogs and thresholds come from what the hub returns. Hand-written data that can go stale is allowed only when the hub returns nothing usable, and the PR says why. Instructions in the tool guide are fine; hand-written schemas and catalogs are not.
- A tool does its own job. A caller should not need a second tool to get a schema or to read what a result left out. Workflows that really need several tools are fine.
- Several clients may connect, each with its own token and permissions, but only one client making calls at a time is supported. Do not write code for two clients calling at once, and do not treat a problem that needs that as a defect.
- A client makes its tool calls one at a time: say so in the guide. Parallel calls are not officially supported and not blocked, and a result that is wrong only because two calls overlapped is not a defect (`hub_get_info` failing during a long write is one). A tool may read and write in one call. Do not add locks, retries or read-backs for overlapping calls or for another writer, in the hub UI or elsewhere.
- A result that claims success for a write that did not land is a bug. Refuse the call, or read from the hub what it accepts.
- A write that changes another app refuses when that app is on the Protected apps list, and no `force` argument overrides it.
- Measure a size budget the way the client receives the response: the whole envelope with escaping counted. An optional extra (history, details) never costs the main value.
- Only the current stable Hubitat firmware is supported. Do not add version checks, fallbacks or alternate paths for older firmware. A beta-firmware feature is welcome when current stable keeps a working path. An existing older-firmware fallback that makes a new test or tool fail is removed, not fixed.
- `hubitat-mcp-rule.groovy` and the `custom_*` tools are a frozen legacy engine: treat it as off. Change it only for a bug a user reports; new work goes to the native Rule Machine tools. No new e2e or BAT coverage. Its version header is frozen.
- Only MCP 2026-07-28 and 2025-11-25 are supported. Every modern tool call continues through `requestState` with no registration; legacy continuation is frozen ([rules](docs/agents/mcp-protocol.md#legacy-compatibility-is-frozen)).

## Tools

Read [docs/agents/tool-design.md](docs/agents/tool-design.md) before adding, renaming, merging or re-describing a tool: it has the verb table and the naming, description, schema and error rules.

- Names are `hub_` plus verb-noun. Renames are hard renames with no aliases; name the replacement in the release notes.
- `manage_` names a gateway that holds a write and `read_` one whose every tool is read-only. A read-only tool is reachable from a `hub_read_*` gateway or as a flat tool, never only through a `hub_manage_*` gateway. Ask the maintainer before adding a flat `manage_` tool.
- Parameters and result keys are camelCase.
- Every tool declares all four annotation hints and a display entry (title and one-line summary).
- A write tool's description carries its safety warning and what to check before calling.
- Do not add `outputSchema` or `structuredContent`. A tool that can return a long list supports `cursor`.
- A tool's definition, implementation, helpers, classification and display entry live in its domain library. The main app keeps gateway membership and the one-line dispatch case, and any helper several domains use.
- `TOOL_GUIDE.md` is generated from the served guide. Edit the served text and regenerate.
- Detail wrapped in `[[FLAT_TRIM]]` must also be in the served guide.
- A bad argument throws before any side effect. A run-time failure returns `success: false` with text that says how to recover.

Read [docs/agents/permissions.md](docs/agents/permissions.md) before changing who may call what. Every tool sits under the Read or the Write master, and overrides and per-client tokens can only deny.

Read [docs/agents/mcp-protocol.md](docs/agents/mcp-protocol.md) before changing the transport, request validation or the result envelope. The endpoint serves two protocol eras, and a change that is right for one can break every client on the other.

Read [docs/agents/library-modules.md](docs/agents/library-modules.md) before adding a library or moving code into one. A library never includes another library, and nothing under `dist/` is committed.

## Testing

Read [docs/testing.md](docs/testing.md) before writing a spec or an e2e test. Its "Testing rules for changes" section is the full list.

- Every tool has a direct-call spec and a dispatch-envelope spec.
- A change a client could observe on a live hub adds or updates a `tests/e2e_test.py` scenario in the same PR.
- Add to an existing spec file or e2e test before creating a new one.
- A stub returns what the real hub returns, checked against a live response.
- Live testing is mandatory. A change to code a hub runs is tested live on a physical hub before merge, with what was run, the result and the tested commit in the PR's Testing section. A contributor who cannot run it says so there and a maintainer runs it. Say plainly what was and was not tested live.
- Live-verify every review finding before acting on it, including a claim that a comment or docstring is inaccurate. A finding that has not been verified live means nothing yet, and one that cannot be verified or reproduced is probably not a real finding: say so and push back instead of changing code for it.
- Never claim tests, lint or CI are green without a fresh run on the current head.

Read [docs/agents/github-workflow.md](docs/agents/github-workflow.md) before editing a workflow, an e2e script or the watchdog. A mistake there can expose the test hub's credentials or leave the required gate unreported. A pending `Full e2e (runs with label)` status is the gate waiting for a label. Only the owner or collaborators can add labels. A collaborator may add `e2e:full`; the owner decides whether a release is `release:patch`, `release:minor` or `release:major`. Full physical e2e labels should only be applied after all other CI is green and bot reviews have been settled.

## PR workflow

- Use `.github/pull_request_template.md` and keep every section.
- The title starts with `feat:`, `fix:`, `chore:`, `refactor:`, `docs:`, `test:` or `ci:`, matching the ticked Type of change box. `build:` is reserved for Dependabot.
- `## Release Notes` bullets are what users see in the update prompt, so write them for users. Leave the section blank when nothing is user-facing; never write "None".
- Open the PR as a draft. Only its author marks it ready.
- A collaborator opens PRs from a branch in this repo, not a fork, so that they can be stacked. Throwaway test runs before the PR is opened stay on the fork ([how](docs/testing.md#fast-lanes-on-a-fork-before-a-pr)). An outside contributor working from a fork keeps to one PR.

## One issue, one PR

- Before starting on an issue, and before saying a PR closes it, read its body and every comment, and check each item against the diff and what is already merged.
- Generally a PR closes its issue: every item in the issue is done in it, and the body says `Closes #N`, not `Refs #N` or `Related to #N`. One issue that spans several tools is still one PR, and several issues on the same tool go in one PR.
- Prefer one larger PR to several small ones. Every PR costs a review and a full CI and e2e run, so a chain of small PRs is slower than one large diff. When in doubt, take the larger diff.
- 1,000 to 2,000 added lines, tests included, is a rough guide, not a limit. Do not leave an item out or plan work to fit it, and do not explain a PR's size in its body.
- A change that will be far larger than that from the start may be opened as stacked PRs with `gh stack`: opened together, merged together. Only the last one says `Closes #N`; the others say `Part of #N` and name the stack. Stacks are rare, and a very large refactor is the usual case.
- Splitting a PR that is already open is a human maintainer's or the owner's decision. Work a review adds on tools the PR already changes goes into that PR, whatever its size.
- When PRs that are accepted as separate would conflict with each other, open them as one stack. This is not a reason to stack PRs that have nothing to do with each other.
- An issue that takes several separate PRs says so in its body, with a checklist of its parts. Only the owner or the issue's author marks it that way, usually because the diff would be very large (#561 is one). A PR on such an issue says `Part of #N` and finishes the whole part it claims, decisions and research included, with the results in the PR body.
- Do not hold an item back to wait for an answer on GitHub from the owner or a maintainer. Read the docs, take the direction they support, do the item, and say in the PR what you chose. A real design choice is settled in review and live testing.

## Boy Scout rule and scope

- Leave the code better than you found it. A small problem you find during the work is fixed in the current PR without asking, wherever it is: inside your diff or outside it, related to your change or not, there before your change or not. Stale comments, dead pointers, weak assertions, and a failing test or red CI lane you did not cause all count. Bundling these fixes saves a CI run each. Name them in the PR's Changes section.
- A large fix is more than about 500 added lines. State it and ask the human whether it goes into this PR or into an issue: they decide, not the agent. A fix that CI needs to go green usually has to go into this PR.

## No deferrals

- After a review, fix every finding that is real. "Unrelated", "pre-existing", "out of scope", "follow-up", "non-blocking", "same on main", "next PR" and "can be added later" are not reasons, whether they come from you, a reviewer or a bot: verify the problem, then fix it.
- Work that is left is never recorded only in a PR body, a comment or a chat message, where it gets missed. It is fixed in the PR, or a human has deferred it and it is in an issue or another open PR.
- Only a human maintainer or the owner may defer, never an AI agent, and the owner has the final say. The usual case is a PR where everything else is settled and a small finding is not worth another CI run: it goes into an issue or another open PR. A docs-only finding left at that point always goes to another PR; never push a settled PR for one. An approved PR is merged, not pushed to.
- Two kinds of finding may be dropped, with a line saying why: a purely cosmetic one, and one that cannot be reproduced live, which is probably not real. An item of the issue that your hub cannot exercise is different: say what blocked it and ask a maintainer to run it.

## Boundaries

Never edit, because the release bot owns them and PR Guard fails the PR:

- version strings (the server header comment, `currentVersion()`, the manifest `version`, the rule app header)
- `packageManifest.json` `releaseNotes` and `dateReleased`
- the `## Version History` section of `README.md`
- `CHANGELOG.md`

Ask first: force-pushes, branch deletion, bypassing hooks, editing another contributor's PR description, removing a tool, mode or capability the issue does not ask to remove, anything that touches Z-Wave or Zigbee radios on a live hub.

Fine without asking: local edits, running tests, opening draft PRs, updating your own PR's description, refactors and fixes covered by tests.

## Keeping this file short

This file loads on every task, so every line costs attention on work it does not apply to.

- PR Guard fails the file over 16,000 characters or 200 lines. Codex stops reading project instructions at 32 KiB.
- Keep only what an agent cannot work out from the code: the commands that confirm work, decisions that are not in the repo, places where the code misleads, and corrections that had to be given twice.
- What a tool does and how to call it belongs in the code and the served tool guide. Inventories, counts, incident history and walkthroughs belong beside the code or process they describe.
- Give each rule one home and link to it. Use Markdown links, not `@` imports, so a chapter is read only when needed.
- A new chapter is linked from this file and mapped in `.coderabbit.yaml` with `applyTo`. Without that mapping CodeRabbit applies a file under `docs/` only to `docs/`, and code reviews never see it.
- Write short, concrete directives in plain words. Give the reason where someone might otherwise "simplify" a rule that matters. No capitals or bold for emphasis.
- A rule that can have no exceptions belongs in a CI check, not in prose.
- When guidance changes, check this file, the chapters, `REVIEW.MD`, `CONTRIBUTING.md` and inline references for drift.
