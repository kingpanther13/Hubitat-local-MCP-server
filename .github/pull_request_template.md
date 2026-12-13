<!-- Prefix your PR title with the type that matches what you tick below.
     Valid prefixes: feat: | fix: | chore: | refactor: | docs: | test: | ci:
     Example: "feat: add device health polling tool"
     Note: build: is reserved for Dependabot — contributors should not use it. -->

## Summary

<!-- 1-3 bullets describing what this PR does and why. -->

## Type of change

<!-- Tick exactly one. -->

- [ ] `feat` — new feature or capability
- [ ] `fix` — bug fix
- [ ] `chore` — maintenance, dependency bump, or housekeeping
- [ ] `refactor` — code restructure with no behaviour change
- [ ] `docs` — documentation only
- [ ] `test` — tests only
- [ ] `ci` — CI/CD pipeline change

## Changes

<!-- Key changes. Start with `Closes #N`: generally a PR closes its issue.
     `Part of #N` only for a PR in a named stack, or on an issue whose body says it takes several PRs; say which. -->

## Release Notes

<!-- These bullets are what HPM users will see when prompted to update — write for end users, not developers.
     Sub-bullets are supported (nest with 2-space indent).
     If you skip this section, the release entry will fall back to just the PR title.
     LEAVE COMPLETELY BLANK IF THERE ARE NO RELEASE NOTES — typing "None" in here will LITERALLY
     give a release note that says "None". -->

- 

## Testing

<!-- How you verified this works. This is NOT intended to be a running log of CI status, users can simply check the CI logs if they want to know if CI passed or failed. This section is intended to be for describing tests that were made in CI, and describing live testing that was done on a hub.
     A PR that changes code a hub runs needs a live test on a physical hub before it merges: say what you ran and the commit you tested, or say here that you need a maintainer to run it. -->

## Checklist

- [ ] **Unit tests added for any new MCP tools, regressions, or bug fixes** (required — see [docs/testing.md](docs/testing.md) for the harness + recipes)
- [ ] **e2e tests added for new tools and/or regression tests added for any bug fix** (see `tests/e2e_test.py`)
- [ ] Every item of the linked issue is done here or already merged, or this PR is one of a named stack that does it. For an issue that takes several PRs: every item of the part this PR claims (see [AGENTS.md](AGENTS.md#one-issue-one-pr))
- [ ] Sandbox lint passes: `python tests/sandbox_lint.py`
- [ ] `./gradlew test` passes locally (or CI confirms)
- [ ] Live-tested on a physical hub, with the tested commit and results under Testing, or a note there asking a maintainer to run it (required before merge for any change to code a hub runs — see [CONTRIBUTING.md](CONTRIBUTING.md#live-testing-on-a-physical-hub))
- [ ] Relevant existing live-hub BAT scenarios run, with the tested revision and results recorded (or an explicit pending-execution note); scenarios added/updated only for missing coverage (see `tests/BAT-v2.md`)
- [ ] Documentation updated if user-facing behaviour or tool surface changed
- [ ] New/renamed MCP tools follow the tool design rules in `docs/agents/tool-design.md` (naming, annotations, schema)
