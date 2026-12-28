# Contributing

Thanks for contributing. This is the human-contributor guide. If you're an AI coding agent (Claude Code, Codex, Cursor, etc.), see [AGENTS.md](AGENTS.md) instead — the rules there are stricter and apply on top of what's below.

## Quick checklist

Before you push a PR:

1. `./gradlew test` passes locally (or CI confirms).
2. `python tests/sandbox_lint.py` passes — catches sandbox-blocked JVM features before the hub does.
3. New MCP tools ship with unit tests (golden path + error path) under `src/test/groovy/server/` (or `src/test/groovy/rules/` for rule-engine work). See [docs/testing.md](docs/testing.md).
4. PR title starts with one of the prefixes below and matches the ticked **Type of change** box in the PR template.
5. If tool behaviour changed, relevant existing live-hub BAT scenarios in [`tests/BAT-v2.md`](tests/BAT-v2.md) run with the tested revision and results recorded, or an explicit pending-execution note; scenarios edited only for missing coverage.
6. If the PR changes code a hub runs, it is live-tested on a physical hub with the results in the PR's **Testing** section, or that section asks a maintainer to run the test. See [Live testing on a physical hub](#live-testing-on-a-physical-hub).

## Local dev setup

- **JDK**: 17+ locally (Gradle 9 daemon requirement). The Gradle toolchain compiles to JDK 11; CI runs JDK 17 Temurin.
- **Build**: Gradle 9.8 via the wrapper (`./gradlew test`); no global install needed.
- **Test framework**: Spock 2.5 on Groovy 3.0, riding [eighty20results/hubitat_ci](https://github.com/eighty20results/hubitat_ci) for the sandbox harness. The pinned tag lives in `build.gradle`; Renovate proposes release updates, and `.github/workflows/hubitat-ci-version-check.yml` provides an independent notification.
- **Sandbox lint**: `python tests/sandbox_lint.py` (Python 3); structural checks on Groovy sandbox patterns, CI runs the same lint on every PR.
- **Release build — hands off**: HPM installs the parent app with every `libraries/` file inlined (plus the child app), built by `tools/build-release-app.py` and published from the bot-only `bundle-artifacts` branch — `publish-bundle-artifact.yml` builds and publishes it on every push (`branches/<branch>/` + `shas/<sha>/`). Nothing under `dist/` is committed (the build output dir is gitignored). Run `python tools/build-release-app.py` locally only to check the build (CI runs the same build smoke).

Useful commands:

```bash
./gradlew test                                # full Spock suite (~1 min)
./gradlew test --tests "*ToolGetHubLogsSpec"  # a single spec
./gradlew test --info                         # verbose
python tests/sandbox_lint.py                  # Groovy sandbox lint
```

HTML report at `build/reports/tests/test/index.html`; CI uploads it as `test-report-*` on failure.

Fixtures, mocks, dispatch cheat sheet, and the recipe for a new tool spec live in [docs/testing.md](docs/testing.md) — read it before your first spec.

## PR workflow

Use [`.github/pull_request_template.md`](.github/pull_request_template.md) and keep every section:

- **Summary** — 1–3 bullets, what and why.
- **Type of change** — tick exactly one box. The ticked box must match your title prefix.
- **Changes** — key changes, starting with `Closes #N`. Use `Part of #N` only for a PR in a named stack, or on an issue whose body says it takes several PRs (see [One issue, one PR](#one-issue-one-pr)).
- **Release Notes** — bulleted, end-user-facing (see next section).
- **Testing** — how you verified the change, including the live test on a physical hub (or a note asking a maintainer to run it).
- **Checklist** — every item of the linked issue (or of the part this PR claims, for an issue that takes several PRs), unit tests, sandbox lint, `./gradlew test`, the live test on a physical hub, tested BAT revision and results or an explicit pending-execution note, doc updates.

Open the PR as a draft (`gh pr create --draft`). It is flipped to ready-for-review at the explicit direction of its author, who does not have to click the button themselves: an AI agent flips it when the author says so, and never without that. Before marking a PR ready or requesting a review, verify and answer every bot finding already posted and resolve its thread: nothing is left open or unaddressed.

### One issue, one PR

Generally a PR closes its issue: every item in the issue is done in it. Every PR costs a review and a full CI and e2e run, so one larger diff is better than several small PRs. When in doubt, take the larger diff.

- A change that would be very large from the start can be opened as stacked PRs, which are opened together and merged together. Some issues need that. Stacks are rare.
- A few issues take several separate PRs. Such an issue says so in its body, with a checklist of its parts, and a PR on it finishes the whole part it claims.
- Collaborators open PRs from a branch in this repo, not a fork, so that they can be stacked; throwaway test runs before the PR is opened stay on your fork (see [Fast lanes on a fork before a PR](docs/testing.md#fast-lanes-on-a-fork-before-a-pr)). If you work from a fork, keep to one PR.

The full rules are in [AGENTS.md](AGENTS.md#one-issue-one-pr).

### Title prefixes

The PR title must start with one of these, lowercase and colon-terminated:

| Prefix | When to use |
|---|---|
| `feat:` | New feature or capability |
| `fix:` | Bug fix |
| `chore:` | Maintenance, dependency bump, housekeeping |
| `refactor:` | Code restructure with no behaviour change |
| `docs:` | Documentation only |
| `test:` | Tests only |
| `ci:` | CI / workflow change |

`build:` is reserved for Dependabot — contributors should not use it.

Pick the prefix matching the diff and tick the matching `Type of change` box; reviewers flag mismatches.

### Release Notes section

The `## Release Notes` bullets are what HPM users see when upgrading the MCP server. Write for end users, not developers:

- Short, scannable lines.
- No internal jargon, file paths, or PR numbers.
- Sub-bullets are supported (nest with 2-space indent) to group related details under one top-level point.

The post-merge release bot (`.github/scripts/release_bump.py`) writes this into `packageManifest.json`'s `releaseNotes`. Skip it and the entry falls back to the PR title; present-but-unbulleted triggers a warning.

You can verify your PR body has the required headings with:

```bash
gh pr view <N> --json body --jq '.body' | grep -iE "^#+\s*(Type of change|Release Notes)\s*:?\s*$"
```

The full design is in [docs/release-automation-design.md](docs/release-automation-design.md).

### Tests must ship with new tools

Every new MCP tool needs both a direct-call (unit) test and a dispatch-envelope (integration) test — see the "Test pyramid" section in [docs/testing.md](docs/testing.md). PRs that add tools without tests will be asked to add them before merge.

### Live testing on a physical hub

A PR that changes code a hub runs (the server app, the rule app or a library) must be tested live on a physical Hubitat hub before it merges. Install the PR's build on the hub, exercise the changed behaviour through an MCP client, and record in the PR's **Testing** section what you ran, what happened and the commit you tested. This is a hands-on test of the change itself, in addition to the automated CI runs, and is essentially the same exercise as BAT testing (next section): an MCP client driving the tools on a real hub.

If you cannot or would rather not do this (no spare hub, or a change you do not want to try on the hub that runs your home), say so in the Testing section and a maintainer will run the live test before merge.

A PR that changes nothing a hub runs (docs, CI, tests) has nothing to live-test.

### Live-hub BAT tests

[`tests/BAT-v2.md`](tests/BAT-v2.md) is the behaviour-acceptance suite — scripted JSON scenarios (`setup_prompt` → `test_prompt` → `teardown_prompt`) run against the MCP server via an AI client on a real hub. Every artifact is prefixed `BAT` and every rule is marked `testRule: true` so cleanup is unambiguous.

If your PR changes tool behaviour, run the relevant existing BAT scenarios and record the tested revision and results. Add or update scenarios only when existing coverage does not exercise the changed behaviour. If execution is pending, say so explicitly; adding scenario documentation or unit tests does not establish live-hub acceptance.

### PR review flow

- CodeRabbit reviews a PR following [`REVIEW.MD`](REVIEW.MD) (wired up in [`.coderabbit.yaml`](.coderabbit.yaml)). It is limited in how often it reviews, so a push may get no review. Hitting that limit is no reason to wait for it: getting the PR ready for human review matters more. Ask for another pass with `@coderabbitai review` only when one is really wanted.
- All reviews have been done with AI assistance and as such are likely to contain errors, please live verify everything before fixing. Pushback is OK and expected. This covers the maintainers' reviews as well as CodeRabbit's.
- A review finding counts only once it has been verified live, and that includes a claim that a comment or docstring is wrong. Reproduce a finding on a hub before changing code for it. If it cannot be verified or reproduced, it is probably not a real finding: say so in the thread.
- Every real finding is expected to be fixed in the PR, including the custom checks in `REVIEW.MD` (Release Notes presence, title prefix, tool-design conventions and the like) and small problems you come across along the way, inside your diff or outside it (the [Boy Scout rule](AGENTS.md#boy-scout-rule-and-scope)). A purely cosmetic finding may be dropped. Expect a "Request changes" review while findings other than nitpicks stand; which state to post is the reviewer's call.
- Fix each finding or push back with evidence, and the reviewer reviews again. This repeats until the review is an approval.
- Nitpicks do not hold up a PR. A nitpick changes nothing a hub does or a caller gets back: documentation, a code comment, wording or a small gap in a test. An error message that misleads is not one ([`REVIEW.MD`](REVIEW.MD#review-state)). When only nitpicks are left, the review approves and lists them. Put them into your next push if something else needs one, or else into an issue or another open PR before the merge.
- When everything else is settled and only other small findings remain, a human maintainer or the owner may defer them to an issue or another open PR rather than spend a CI cycle. An AI agent never makes that choice. An approved PR is merged, not pushed to.
- A PR that changes code a hub runs merges only after a live test on a physical hub, run by you or by a maintainer (see [Live testing on a physical hub](#live-testing-on-a-physical-hub)).
- The owner makes the final call on merge.

## Things to avoid

- **Don't edit version strings, `packageManifest.json` `releaseNotes` / `dateReleased`, `README.md`'s `## Version History`, or `CHANGELOG.md`.** All four are bot-managed; the `pr_guard.py` CI check flags any of them. Communicate user-facing changes through your PR's `## Release Notes` section instead — see [docs/release-automation-design.md](docs/release-automation-design.md).
- **Don't add new feature work to `hubitat-mcp-rule.groovy` (the child app).** The custom rule engine surfaced through `custom_*` tools is legacy, frozen and hidden by default, and everything is developed and tested with it off — only a bug a user reports is fixed there, and new work should go on the native Rule Machine surface (`hub_set_rule` in the `hub_manage_rule_machine` gateway for RM rule authoring, plus `hub_set_native_app` / `hub_delete_native_app` in the `hub_manage_native_rules_and_apps` group).
- **Don't extend legacy MCP continuation.** The server supports MCP 2026-07-28 and 2025-11-25. Every 2026-07-28 tool call continues through standard MCP `requestState`; continuation handling for 2025-11-25 clients is feature-frozen and gets fixes only for reported bugs affecting users who cannot move to a modern client. See [Legacy compatibility is frozen](docs/agents/mcp-protocol.md#legacy-compatibility-is-frozen).
- **Don't add fallbacks for firmware older than current stable.** The server supports the current stable Hubitat firmware only; a hub on older firmware updates or keeps an older server release. Beta-firmware features are welcome when current stable keeps a working path. See `AGENTS.md` § Design principles.
- **Don't force-push, delete branches, bypass hooks (`--no-verify` / `--no-gpg-sign`), or edit other contributors' PR descriptions** without asking the maintainer first.

## License

By contributing, you agree your contributions are licensed under the [MIT License](LICENSE).
