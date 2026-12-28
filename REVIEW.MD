# Code Review Guide — Hubitat MCP Server

Instructions for reviewing pull requests on this repo, written for AI review agents (CodeRabbit and others) and followed by human reviewers too. Author-facing rules for writing code live in [AGENTS.md](AGENTS.md); this file says what to check, what not to raise, which review state to post, and how a review is carried through to approval.

In this file "you" means whoever is reviewing, human or AI agent. A rule that applies only to AI agents says "an AI agent", and one that applies only to people says "a human".

## How to start every PR review

The very first review comment you post on any PR must begin with this exact sentence, verbatim:

> All reviews have been done with AI assistance and as such are likely to contain errors, please live verify everything before fixing. Pushback is OK and expected.

This is a hard requirement. Authors should know up front to check a finding on a live hub before changing code for it, and that pushback is welcome and respected.

## Verify before you raise

Live testing is mandatory on this project, and it applies to review findings as much as to code. Verify every finding before you raise it: reproduce it with a real tool call on a hub, and check a claim that a comment or docstring is inaccurate against what the code actually does. Say in the finding what you ran and what happened.

A finding that has not been verified live means nothing until someone verifies it. A finding that cannot be verified or reproduced is probably not a legitimate finding: do not raise it as fact. If you cannot run anything yourself, say plainly that the finding is unverified, so the author reproduces it before changing any code. An unverified finding still needs an answer: the author fixes it once it reproduces, or shows that it does not.

## Review state

Every real finding is expected to be fixed in the PR before it merges (`AGENTS.md` § No deferrals). No finding is advisory: a custom check below, a tool-design rule or a wording fix is asked for the same way a bug is. A nitpick (defined below) gets fixed too; it only does not hold up the PR. The one thing not to raise is a purely cosmetic point, style or formatting that changes neither behaviour nor meaning: an author may drop one.

- Post "Request changes" while any real finding other than a nitpick stands. This is the normal state for a review that has findings.
- Post "Approve" when none stands, when only nitpicks stand, or when a human has deferred what is left (see below). An approved PR is merged, not pushed to.
- An approval with nitpicks lists them and says they are deferred. They go into the PR's next push if something else needs one, and otherwise into an issue or another open PR, where the author records them before the merge. The owner defers them through this rule, so an AI agent does not have to ask.
- The state is the reviewer's call. The three lines above are the default, and a reviewer may post a different state where they judge it right, such as a "Comment" review that only asks questions. An AI agent drafting a review for a person's account asks that person which state to post.

Severity labels say how serious a finding is, not whether it gets fixed. A nitpick is a real finding that changes nothing a hub does or a caller gets back: documentation, a code comment, wording, or a small gap in a test. Label those as nitpicks, not Minor or Major, so they are batched into a push that is happening anyway rather than restart the full e2e run for one sentence. A wrong result, an error message that misleads, or changed behaviour without a test is not a nitpick.

When everything else is settled and only small findings beyond nitpicks remain, a human maintainer or the owner may defer them too rather than spend a CI cycle, and the owner has the final say. A deferred finding goes into an issue or another open PR, never only into a comment. A settled PR is not pushed for a nitpick. An AI agent never makes that choice on a person's behalf: it raises the finding, fixes it, or asks.

Ask for the missing work, not for a note of where it will go. A PR body, comment or reply that lists work as left, as later or as another PR's job is a finding, unless a human maintainer or the owner deferred that work as described above: ask for that work in this PR. Do not offer a stack for work a review adds. It goes into the PR, whatever its size (`AGENTS.md` § One issue, one PR).

### Problems that were there before the PR

A small problem you find while reviewing is still a finding when it predates the PR, sits outside its diff or has nothing to do with its change (`AGENTS.md` § Boy Scout rule and scope). Raise it and expect it fixed in the same PR. List these findings apart from the ones the PR introduced and cite the Boy Scout rule, so the author knows why they are asked to fix code they did not break.

An AI agent does not wave a real finding through as "non-blocking", "follow-up", "pre-existing", "unrelated" or "out of scope". A human maintainer or the owner may defer one, as described above. Listing a nitpick in an approval is not waving it through. When the fix is large (more than about 500 added lines), say so in the finding: a human maintainer or the owner decides whether it is fixed here or goes into an issue.

### Pushback and re-review

Pushback is expected. When the author pushes back, check their evidence. Withdraw the finding and say so when they are right; keep it, with what you ran, when they are not. Disagreeing does not close a finding, and a finding is not kept alive without evidence.

A review is not finished when it is posted. After the author pushes fixes or replies, review again: check each earlier finding against the new head, resolve the threads that are fixed, and review what the push changed. Repeat until nothing but nitpicks stands, or a human has deferred the rest, then approve. A reviewer who requested changes owes the re-review that clears it.

## Regressions to check for first

These are the most serious findings. Look for each of them in every diff:

- **Permissions** — a tool runs or shows up when the Read/Write masters, a per-tool override, a per-client token or Developer Mode should hide or refuse it, or a destructive write skips its `confirm` and backup check.
- **Data handling** — masking of a secret, token or password that used to apply stops applying, a secret reaches anyone beyond the calling client (logs, bug reports, another client's token), or a write can destroy data the caller did not ask to change.
- **Compatibility** — the MCP protocol or wire contract breaks for a supported client (see [docs/agents/mcp-protocol.md](docs/agents/mcp-protocol.md)), the HPM install or upgrade path breaks, or current stable firmware loses a working path. Renamed tools, parameters and result keys are not compatibility regressions (see below).
- **Correctness** — a real tool call against a real hub produces a wrong result or a wrong write.

## Repository conventions to refer to

When reviewing code, refer to (do not duplicate or quote) these existing repo docs for project conventions, tool design, testing patterns, and release automation:

- [AGENTS.md](AGENTS.md) — conventions for AI coding agents working on this repo (sandbox rules, design principles, PR workflow, boundaries). `CLAUDE.md` only imports it. The chapters under [docs/agents/](docs/agents/) carry the detail: tool design, permissions, the MCP protocol, library modules and the GitHub workflows.
- [CONTRIBUTING.md](CONTRIBUTING.md) — human-contributor guide (local dev setup, PR template walkthrough, prefix conventions, release-notes expectations)
- [SECURITY.md](SECURITY.md) — the permission model and what the redaction settings cover
- [README.md](README.md) — project overview and feature catalog
- [SKILL.md](SKILL.md) — tool reference and usage patterns
- [TOOL_GUIDE.md](TOOL_GUIDE.md) — detailed per-tool documentation
- [docs/testing.md](docs/testing.md) — Spock test harness conventions, including the rule that every new MCP tool must ship with unit tests
- [docs/release-automation-design.md](docs/release-automation-design.md) — how the release bot consumes PR metadata

Link to these docs from your review comments when relevant; do not paste their content.

## Dependency-bot exemption

PRs authored by `dependabot[bot]` or `renovate[bot]` are automatic dependency updates. They do not carry user-facing release notes by design and close no issue. **Skip custom checks 1–3 and 7** for those PRs and continue your normal code review.

## Custom review checks

A mismatch found by one of the checks below is a finding like any other (see [Review state](#review-state)). Checks 3, 4, 7 and 8 are judgement calls: say what in the diff led you to the finding, so the author can show where you misread it.

### 1. Release Notes section presence

Every PR description should keep the `## Release Notes` heading, and a PR with a user-facing change should have at least one bulleted item (`-` or `*`) under it. The matcher is lenient: the heading match is case-insensitive ("release notes", "Release Notes", "RELEASE NOTES" all valid), an optional trailing colon is fine, and any markdown heading level (h1–h6) counts.

If the heading is missing, or a user-facing PR leaves the section empty or fills it with prose and no bullets, ask the author to add bulleted release notes. In your comment, explain why this matters: **these bullets are what HPM users see in the update prompt when they upgrade the MCP server**. They should be written for end users, not developers — short, scannable, free of internal jargon. Sub-bullets are supported (nest with any leading whitespace) for grouping related details under one top-level point. A PR that removes or renames a tool should name the replacement in its release notes.

A PR with nothing user-facing (docs, tests, CI, an internal refactor) leaves the section blank, as the PR template says; the release entry then falls back to the PR title. Do not ask for bullets there. Do flag a placeholder such as "None": the release bot publishes the section as written.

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

The PR template has a "Type of change" checkbox section. The prefix the author chose for the PR title and the box they ticked must agree. If they disagree (for example, the title is `feat:` but the `fix` box is ticked), ask the author to correct one of them so the metadata is consistent.

### 3. Prefix and checkbox match what the PR actually does

Best-effort judgement: read the diff and decide whether the prefix and ticked checkbox accurately describe the change.

- If the title says `feat:` but the diff is purely an internal refactor with no new user-visible capability, ask for `refactor:`.
- If the title says `fix:` but the diff adds a new tool or a new capability, ask for `feat:`. A bug fix that changes behaviour, such as accepting a supported input it used to reject, stays `fix:`.
- If the title says `docs:` but the diff edits Groovy logic, ask for the matching code prefix.

You may misread the diff, so name what in it led you to the other label. If the author shows the label is right, withdraw the finding.

### 4. New and renamed MCP tools follow the tool design rules

When a PR adds or renames an MCP tool, best-effort judgement: does the tool follow the conventions in [docs/agents/tool-design.md](docs/agents/tool-design.md)? Eight broad areas to look at:

1. **Naming** — `hub_` prefix present; verb from the allowed vocabulary; `manage_` used only for gateways (or the documented flat-multi-action exception).
2. **Parameter names** — camelCase, matching the hub's own MCP tools, and unambiguous (e.g. `deviceId` not `id`). Tool result keys are camelCase too. Hub wire names passed through unchanged are exempt.
3. **Annotations** — all four hints (`readOnlyHint` / `destructiveHint` / `idempotentHint` / `openWorldHint`) set explicitly.
4. **Description quality** — concise first line; usage guidance; write-tool safety warnings present; semantic IDs over opaque UUIDs.
5. **Consolidation candidates** — verb-pair tools (enable/disable, pause/resume, etc.) suggested for merge into a single `set_<noun>_<attribute>` tool; always-called-in-sequence tools flagged. Do not suggest merging tools whose error modes, safety gates or payload shapes differ (`docs/agents/tool-design.md` § When to merge tools, item 5).
6. **Schema design** — `enum` for fixed-set free-text params; `required` only when applicable; no `outputSchema` declarations or `structuredContent` emission.
7. **Error contracts** — validation throws `IllegalArgumentException`; runtime returns `[success: false, error, note]`, which `_renderToolResult` sends with `isError: true` (a tool need not set it); error text is recovery-oriented.
8. **Pagination** — cursor support on any tool that can return a long list, unless its response always fits the result cap.

Name the rule and the fix in the finding (e.g. "`check_room_health` should be `hub_get_room_health`: `check` folds into `get` in the verb table").

### 5. No new fallbacks for firmware older than current stable

Flag any new version check, fallback or alternate code path whose only purpose is firmware older than current stable (`AGENTS.md` § Design principles). A beta-firmware feature is fine when it keeps a working current-stable path; check that the stable path exists.

### 6. Live test on a physical hub is recorded

A PR that changes code a hub runs (the server app, the rule app or a library) needs a live test on a physical Hubitat hub before it merges (`CONTRIBUTING.md` § Live testing on a physical hub). Check that the PR's Testing section says what was run on the hub and at which commit, or asks a maintainer to run it. If it says neither, ask the author which applies. A note asking a maintainer to run the test is a valid answer, not a finding against the author. The live test is then still owed before merge, so say in the review that it is outstanding.

### 7. The PR closes its issue

Generally a PR closes its issue (`AGENTS.md` § One issue, one PR). Read the linked issue's body and comments and compare its items with the diff and with what is already merged: an item an earlier PR finished is done. Raise a finding, and ask for the remaining items in this PR, when:

- the PR says `Part of #N`, `Refs #N` or similar, and is neither one of a named stack nor a part of an issue whose body says it takes several PRs;
- the PR says `Closes #N` and an item of the issue is neither in the diff nor already merged;
- a PR on an issue that takes several PRs leaves out something from the part it claims.

Judge a PR in a stack together with the rest of its stack, not against the whole issue on its own. Name the item you believe is missing.

### 8. No new hand-written handling of what the hub returns

Flag any new pattern, list or copied string that recognises or rewrites what the hub or an app returns (`AGENTS.md` § Design principles). Examples: a regex over page or label HTML, a list of tag, setting or attribute names, or a copy of an app's own text such as a status marker. Ask the PR to show that the hub offers nothing that does the job: a native method, a returned field, or the app's output used as it comes. A finding that says a native route exists names it and what it returns. When none exists, the PR body says why.

- This covers code a review asks for too: before you ask for a pattern, check for a native route yourself.
- An existing piece of this kind that the change touches is a finding under the Boy Scout rule.
- Not a finding: a pattern over text the server builds itself, or over input it validates.

## What not to raise

Each bullet below is a settled project decision. Do not raise a finding that only restates it. Each is scoped: outside that scope, review normally, and a real bug is still a real bug. If you believe a case below does happen, name the hub response or tool call that triggers it so the author can reproduce it live.

### Concurrency and timing

- Several clients may connect, each with its own token, but only one client making calls at a time is supported. Do not raise a finding whose trigger needs two clients calling at once.
- The served guide tells a client to make its tool calls one at a time. Parallel calls are not officially supported and not blocked, and a result that is wrong only because two calls overlapped is not a defect, except `hub_get_info` failing while a long write is running. Bulk arrays (`installs[]`, `updates[]` and the like) run their entries in order. The guards the code already has for one client's overlapping calls (the concurrent-write cap, a tool's own busy flag) are the intended protection. When a finding needs two tool calls to overlap, do not ask for more locks, busy flags, per-item reservations, serialization, retries, or "did it really save" read-backs. Still raise a wrong result that a single call, sent on its own, can produce, and a change that breaks one of the existing guards.
- A second writer (someone in the hub UI, or another client) changing an object between two reads inside one call, or between a read and its save, is not guarded in code. Where it matters, the served guide says so (a dashboard update overwrites a change made on the Dashboards page in between). Do not ask for a guard. A tool that has such a check today is an exception, not a precedent: do not cite it to ask for the same elsewhere.
- A non-static `@Field` holds one execution's value and is not shared between requests, so it is not a cross-request race. A `static` `@Field` is shared; races on those are in scope.
- The server's hub reads go to the hub's own `127.0.0.1:8080`. Do not ask for guards against a second local read in the same call failing after the first succeeded; if the hub's web stack fails mid-call, the call fails anyway.
- Do not ask for lost-reply recovery from a fast hub-local endpoint beyond the existing uncertain-outcome note, or for a read-back to catch "acknowledged but not applied" when the endpoint answers only after it has applied the write.

### Cases a real call cannot reach

- Do not ask for guards against response shapes the hub never returns, such as a list the hub always sends treated as possibly missing, or a throw branch for a lookup that never throws.
- Do not ask to validate input no real caller sends when the value normally comes from another tool's output (a fractional index, a zero-padded id), or when the refusal already names the limit.
- Before asking for a guard inside an internal helper, check the public entry path (for example, `hub_set_rule` validates its arguments with `_ndValidateSchema` before dispatch) and the helper's own `catch`. Raise it only with the path that gets past both.
- When a size budget already keeps a reserve under the response cap larger than a short note appended afterwards, do not ask to measure the response again after adding the note.
- Groovy 2.4 compares Integer and Long values as equal, map values included (`[a: 1] == [a: 1L]`), and dynamic `map[key]` reads and `map[key] = value` writes turn a GString key into a String, so they match String keys. Do not flag those. Still flag a GString passed to `Map.get`/`containsKey`/`put` or used as a key in a map literal (`[("${k}"): 'x']['a']` is null: the stored key stays a GString), and any of these in `@CompileStatic` code. An Integer key never matches a Long key (`[(1): 'x'][1L]` is null); that one is still a finding.

### Security and redaction

- The authenticated MCP client is the authorized principal. A client holding the main token can already reboot or shut down the hub; a client holding a per-client token is authorized for what that token's tool list and Read/Write switches allow. Do not raise findings whose attacker is a client acting within its own token's access, or the hub's own local process, and do not treat the redaction settings or the best-practice acknowledgment key as authorization boundaries. A per-client token getting past its own limits, and exposure to anyone beyond the calling client (other clients' tokens, logs, bug reports, public output), are still in scope.
- A token or password nested in another app's state or settings is a stored credential, and masking it under "Hide passwords and credentials" is intended, not over-redaction.
- A secret that an app's own code prints, such as a page error or a log line that quotes its password, is that app's defect, and the hub's own log already holds the same text. In its own results and in the MCP log the server masks such text where it can read the stored value; hub log history read with `hub_get_logs` comes back as the hub wrote it. Do not raise a finding whose leak needs the app to print its own secret. A secret the server itself prints or stores unmasked is still in scope.
- In `executeTool()`, the Read/Write master gate answers before argument validation, including the unknown-key check, on purpose: a tool hidden by the masters must not reveal its parameters through a validation error. Do not ask to reorder them.

### Compatibility and scope

- Renamed or merged tools, parameters and result keys ship with no aliases or migration shims, and a per-tool override saved under a retired tool name is not carried over. A rename is not a breaking change: clients refresh their tool list, and the AI reading the result adapts. Do check that the release notes name the replacement (check 1).
- Only current stable firmware is supported (check 5), and only Rule Machine 5.1. Older Rule Machine versions are deprecated and not supported. Do not cite an older Rule Machine or Visual Rules Builder version in a finding, and do not ask for handling, fallbacks, backups or BAT grading branches for one.
- `hubitat-mcp-rule.groovy` and the `custom_*` tools are a frozen legacy engine, hidden by default: changes only for a bug a user reports, no new features, no E2E or BAT coverage. Do not ask for new behaviour or tests there, or for new code that handles interplay with it; suggest the native Rule Machine side instead.
- Do not ask for `outputSchema` or `structuredContent`; the project does not use them.
- When the PR body says the PR supersedes or folds in other work, or a `Closes` link is intentional, treat that scope as approved. Do not ask to split it out, and do not ask for a large PR to be split into smaller ones: one larger diff is preferred to several PRs.

### Tests and CI

- E2E covers what a live hub can be made to do. For paths it cannot reach on demand (a platform fault such as `getGlobalVar` throwing, render timing, a lost reply), Spock fault injection is the accepted coverage; do not ask for an e2e leg there. Do not ask for timing or latency assertions in e2e; its retries on relay 504s are deliberate.
- In CI and e2e infrastructure, best-effort teardown and restore steps must not gate the PR's result, and wait or timeout bounds are deliberate fail-fast cutoffs; do not ask to stretch them to a worst case. Back any duration claim with evidence from a run.
- In `tests/BAT-v2.md`, read a scenario's setup, expectation and teardown together before flagging a gap.
