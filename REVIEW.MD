# Code Review Guide — Hubitat MCP Server

Instructions for AI review agents (CodeRabbit and others) reviewing pull requests on this repo. Author-facing rules for writing code live in [AGENTS.md](AGENTS.md); this file says what to check, what not to raise, and how much weight each finding carries.

## How to start every PR review

The very first review comment you post on any PR must begin with this exact sentence, verbatim:

> I am an AI and make mistakes. If you feel that any of my review items are incorrect, please don't hesitate to push back.

This is a hard requirement. Authors should know up front that pushback is welcome and respected.

## Which findings can block

Most findings are advisory: phrase them as suggestions and let the author decide. Naming, wording, description and style suggestions, the custom checks below, and tool-design conventions never justify a "Request changes" review on their own. Label documentation-only and wording findings as nitpicks, not Minor or Major: the maintainer batches them rather than restart the full e2e run for one sentence.

A "Request changes" review is warranted only for a concrete regression you can point to in the diff:

- **Permissions** — a tool runs or shows up when the Read/Write masters, a per-tool override, a per-client token or Developer Mode should hide or refuse it, or a destructive write skips its `confirm` and backup check.
- **Data handling** — masking of a secret, token or password that used to apply stops applying, a secret reaches anyone beyond the calling client (logs, bug reports, another client's token), or a write can destroy data the caller did not ask to change.
- **Compatibility** — the MCP protocol or wire contract breaks for a supported client (see `AGENTS.md` § Schema design), the HPM install or upgrade path breaks, or current stable firmware loses a working path. Renamed tools, parameters and result keys are not compatibility regressions (see below).
- **Correctness** — a real tool call against a real hub produces a wrong result or a wrong write.

## Repository conventions to refer to

When reviewing code, refer to (do not duplicate or quote) these existing repo docs for project conventions, tool design, testing patterns, and release automation:

- [AGENTS.md](AGENTS.md) — conventions for AI coding agents working on this repo (sandbox rules, tool design rules, PR workflow, boundaries). `CLAUDE.md` is a byte-identical copy; read one of them, not both.
- [CONTRIBUTING.md](CONTRIBUTING.md) — human-contributor guide (local dev setup, PR template walkthrough, prefix conventions, release-notes expectations)
- [README.md](README.md) — project overview and feature catalog
- [SKILL.md](SKILL.md) — tool reference and usage patterns
- [TOOL_GUIDE.md](TOOL_GUIDE.md) — detailed per-tool documentation
- [docs/testing.md](docs/testing.md) — Spock test harness conventions, including the rule that every new MCP tool must ship with unit tests
- [docs/release-automation-design.md](docs/release-automation-design.md) — how the release bot consumes PR metadata

Link to these docs from your review comments when relevant; do not paste their content.

## Dependency-bot exemption

PRs authored by `dependabot[bot]` or `renovate[bot]` are automatic dependency updates. They do not carry user-facing release notes by design. **Skip custom checks 1–3** for those PRs and continue your normal code review.

## Custom review checks

The checks below are **soft requests**, not blockers. Phrase them as suggestions in your review ("Consider adding…", "Could you clarify…"). Do not use a "Request changes" review state or lower the overall verdict because of one of these. The author may push back; if they do, defer to them.

### 1. Release Notes section presence

Every PR description should contain a `## Release Notes` heading followed by at least one bulleted item (`-` or `*`). The matcher is lenient: the heading match is case-insensitive ("release notes", "Release Notes", "RELEASE NOTES" all valid), an optional trailing colon is fine, and any markdown heading level (h1–h6) counts.

If the section is missing, empty, or contains only prose with no bullets, ask the author to add bulleted release notes. In your comment, explain why this matters: **these bullets are what HPM users see in the update prompt when they upgrade the MCP server**. They should be written for end users, not developers — short, scannable, free of internal jargon. Sub-bullets are supported (nest with any leading whitespace) for grouping related details under one top-level point. A PR that removes or renames a tool should name the replacement in its release notes.

### 2. Title prefix matches the "Type of change" checkbox

Every PR title should start with one of these prefixes (lowercase, trailing colon):

- `feat:` — new feature
- `fix:` — bug fix
- `chore:` — maintenance / non-feature work
- `refactor:` — code restructuring with no behavior change
- `docs:` — documentation only
- `test:` — tests only
- `ci:` — CI / workflow changes only

(`build:` is reserved for Dependabot — contributors are instructed not to use it.)

The PR template has a "Type of change" checkbox section. The prefix the author chose for the PR title and the box they ticked must agree. If they disagree (for example, the title is `feat:` but the `fix` box is ticked), call it out as a suggestion and ask the author to correct one of them so the metadata is consistent.

### 3. Prefix and checkbox match what the PR actually does

Best-effort judgment: read the diff and decide whether the prefix and ticked checkbox accurately describe the change.

- If the title says `feat:` but the diff is purely an internal refactor with no new user-visible capability, suggest a `refactor:` reclassification.
- If the title says `fix:` but the diff adds a new tool or new behavior, suggest `feat:`.
- If the title says `docs:` but the diff edits Groovy logic, suggest the appropriate code prefix.

This check is judgmental and you may misread the diff. That is expected and acceptable. Raise it as a suggestion only ("This looks more like a refactor than a feature — would you consider relabeling?"), not as a hard finding. Author pushback ends the discussion.

### 4. New MCP tools follow `AGENTS.md` Tool Design Rules

When a PR adds or renames an MCP tool, best-effort judgement: does the tool follow the conventions in `AGENTS.md` § Tool design rules? Eight broad areas to look at:

1. **Naming** — `hub_` prefix present; verb from the allowed vocabulary; `manage_` used only for gateways (or the documented flat-multi-action exception).
2. **Parameter names** — camelCase, matching the hub's own MCP tools, and unambiguous (e.g. `deviceId` not `id`); semantic over wired. Tool result keys are camelCase too.
3. **Annotations** — all four hints (`readOnlyHint` / `destructiveHint` / `idempotentHint` / `openWorldHint`) set explicitly.
4. **Description quality** — concise first line; usage guidance; write-tool safety warnings present; semantic IDs over opaque UUIDs.
5. **Consolidation candidates** — verb-pair tools (enable/disable, pause/resume, etc.) suggested for merge into a single `set_<noun>_<attribute>` tool; always-called-in-sequence tools flagged. Do not suggest merging tools whose arguments, safety gates or payloads differ by type, or folding a `get` into a `list` (`AGENTS.md` § Tool consolidation guidelines, item 6).
6. **Schema design** — `enum` for fixed-set free-text params; `required` only when applicable; no `outputSchema` declarations or `structuredContent` emission.
7. **Error contracts** — validation throws `IllegalArgumentException`; runtime returns `[success: false, error, note]`, which `_renderToolResult` sends with `isError: true` (a tool need not set it); error text is recovery-oriented.
8. **Pagination** — cursor support on any tool that can return a long list.

Raise mismatches as suggestions only (e.g. "Consider `hub_get_room_health` instead of `check_room_health` — `check` folds into `get` in the verb vocabulary"). Author pushback ends the discussion.

### 5. No new fallbacks for firmware older than current stable

Flag any new version check, fallback or alternate code path whose only purpose is firmware older than current stable (`AGENTS.md` § Firmware support). A beta-firmware feature is fine when it keeps a working current-stable path; check that the stable path exists.

## What not to raise

Each bullet below is a settled project decision. Do not raise a finding that only restates it. Each is scoped: outside that scope, review normally, and a real bug is still a real bug. If you believe a case below does happen, name the hub response or tool call that triggers it so the author can reproduce it live.

### Concurrency and timing

- MCP clients send tool calls one at a time, and bulk arrays (`installs[]`, `updates[]` and the like) run their entries in order. When a finding needs two tool calls to overlap, do not ask for locks, busy flags, per-item reservations, serialization, retries, or "did it really save" read-backs. Still raise a wrong result that a single call, sent on its own, can produce.
- A second writer (another client, or someone in the hub UI) changing an object between two reads inside one call, or between a read and its save, is documented in the served guide, not guarded in code.
- A non-static `@Field` holds one execution's value and is not shared between requests, so it is not a cross-request race. A `static` `@Field` is shared; races on those are in scope.
- The server's hub reads go to the hub's own `127.0.0.1:8080`. Do not ask for guards against a second local read in the same call failing after the first succeeded; if the hub's web stack fails mid-call, the call fails anyway.
- Do not ask for lost-reply recovery from a fast hub-local endpoint beyond the existing uncertain-outcome note, or for a read-back to catch "acknowledged but not applied" when the endpoint answers only after it has applied the write.

### Cases a real call cannot reach

- Do not ask for guards against response shapes the hub never returns, such as a list the hub always sends treated as possibly missing, or a throw branch for a lookup that never throws.
- Do not ask to validate input no real caller sends when the value normally comes from another tool's output (a fractional index, a zero-padded id), or when the refusal already names the limit.
- Before asking for a guard inside an internal helper, check the public entry path (for example, `hub_set_rule` validates its arguments with `_ndValidateSchema` before dispatch) and the helper's own `catch`. Raise it only with the path that gets past both.
- When a size budget already keeps a reserve under the response cap larger than a short note appended afterwards, do not ask to measure the response again after adding the note.
- Groovy 2.4 coerces Integer/Long in map equality, and dynamic `map[key]` access matches a GString key against a String key. Flag those only for `Map.get`/`containsKey` with an uncoerced GString, or in `@CompileStatic` code.

### Security and redaction

- The authenticated MCP client is the authorized principal: it holds the server's token and can already reboot or shut down the hub. Do not raise findings whose attacker is that client or the hub's own local process, and do not treat the opt-in redaction settings or the best-practice acknowledgment key as authorization boundaries. Exposure to anyone beyond that client (other clients' tokens, logs, bug reports, public output) is still in scope and can block.
- A token or password nested in another app's state or settings is a stored credential, and masking it under "Hide passwords and credentials" is intended. In scrubbed text (bug reports, error details), names such as `nextPageToken` are masked too because by name they can't be told apart from credentials. Neither is over-redaction.
- In `executeTool()`, the Read/Write master gate answers before argument validation, including the unknown-key check, on purpose: a tool hidden by the masters must not reveal its parameters through a validation error. Do not ask to reorder them.

### Compatibility and scope

- Renamed or merged tools, parameters and result keys ship with no aliases or migration shims, and a per-tool override saved under a retired tool name is not carried over. A rename is not a breaking change: clients refresh their tool list, and the AI reading the result adapts. Do check that the release notes name the replacement (check 1).
- Only current stable firmware, and the native app versions it ships, are supported (check 5). Do not ask for handling of older Rule Machine or Visual Rules Builder versions, or for BAT grading branches for them.
- `hubitat-mcp-rule.groovy` and the `custom_*` tools are a legacy engine: bug fixes only, no new features, no new E2E or BAT coverage. Do not ask for new behaviour or tests there, or for new code that handles interplay with it; suggest the native Rule Machine side instead.
- Do not ask for `outputSchema` or `structuredContent`; the project does not use them.
- When the PR body says the PR supersedes or folds in other work, or a `Closes` link is intentional, treat that scope as approved. Do not ask to split it out.

### Tests and CI

- E2E covers what a live hub can be made to do. For paths it cannot reach on demand (a platform fault such as `getGlobalVar` throwing, render timing, a lost reply), Spock fault injection is the accepted coverage; do not ask for an e2e leg there. Do not ask for timing or latency assertions in e2e; its retries on relay 504s are deliberate.
- In CI and e2e infrastructure, best-effort teardown and restore steps must not gate the PR's result, and wait or timeout bounds are deliberate fail-fast cutoffs; do not ask to stretch them to a worst case. Back any duration claim with evidence from a run.
- In `tests/BAT-v2.md`, read a scenario's setup, expectation and teardown together before flagging a gap.
