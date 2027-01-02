# GitHub workflows and the e2e lanes

Read this before editing anything under `.github/workflows/` or `.github/scripts/`, the watchdog app, or `tests/e2e_test.py`'s lane handling. How each lane runs is described in [docs/testing.md](../testing.md), [docs/ephemeral-hub-e2e.md](../ephemeral-hub-e2e.md) and [docs/watchdog-v3-1.md](../watchdog-v3-1.md). This page holds the rules a change must not break.

## Which code a run uses

- `hub-e2e.yml` runs on `pull_request_target`, so the workflow file and `lane_gate.js` always come from `main`, while the job checks out the PR head: its scripts, tests and app code are the PR's.
- Changing the content of an existing script, test or app file is exercised by the PR's own run. Iterate normally; this works for fork PRs too.
- Changing the workflow file itself (adding, removing, renaming or re-conditioning a step, or renaming a script the workflow calls) is not exercised by the PR's run. Validate it with `gh workflow run hub-e2e.yml --ref <branch>` and treat that run as the proof. The PR's own e2e status may stay red until merge.
- The same holds for `hub-e2e-ephemeral-request.yml`, `ephemeral-fast-ci-completed.yml` and the scripts they call from `main`: a change takes effect only after it merges. `gh workflow run hub-e2e-ephemeral.yml --ref <branch>` exercises the branch's test workflow and shared script.

## Security boundaries

- `hub-e2e.yml` uses `pull_request_target` on purpose, so a fork PR can use the shared test hub. The `approve` job puts authors who are not trusted behind the `e2e-approval` environment, and that approval click is the security boundary for the hub credentials: an approved run executes the PR's scripts, tests and pip requirements with the hub URLs in scope. Do not "fix" a red status by restricting the trigger to same-repo branches.
- `fork-scan` posts, before approval is asked for, the added lines in executed files that make network calls, read the environment or change a dependency. It fails, and so never offers approval, for a change to `tests/sdk-conformance-requirements.txt` and for a watched file it cannot read.
- `post_e2e_gate.sh` is not used by the `e2e` job itself. That job checks out the PR head, so a fork would supply its own copy.
- The ephemeral lane is split in two so PR code never runs under `pull_request_target`. Never check out or run PR code in `hub-e2e-ephemeral-request.yml`. Never add a secret, a write permission or an Actions cache to the `e2e` job of `hub-e2e-ephemeral.yml`.
- A workflow that pushes to `main` checks out with `RELEASE_DEPLOY_KEY`. PR Guard fails otherwise.

## The required gate

- Branch protection requires the posted status `Full e2e (runs with label)`, not the job's own check, because a skipped required check counts as a pass.
- Without a full-run label (`release:patch`, `release:minor`, `release:major`, `e2e:full`) the status is posted pending. Pending is the gate waiting for a label, not a stuck run.
- The first full-run label starts the run. A second full-run label, any other label, and removing the last full-run label do nothing: the posted status stands. A push to a PR that carries a full-run label runs the suite again.
- `e2e:skip` leaves the hub alone. Adding it cancels the run in flight and posts the status pending. While it is on, no push, reopen, label change or manual re-run books the hub, so the PR cannot merge. Removing it runs the suite if a full-run label is still on the PR. A `workflow_dispatch` ignores labels and always runs. It posts the status on its own commit; with `pr_number` it posts on the PR head it checked out instead, honouring `e2e:skip`, but only for a full run that installed the head (no `tests`, no `skip_install`) of a PR from this repo, dispatched from the PR's own branch (where adding `e2e:skip` cancels it), whose fast CI has passed on that head. A fork PR keeps the `fork-scan` verdict, and a head still waiting on fast CI keeps its pending status, since a dispatch skips both checks. A dispatch with `pr_number` that does not qualify posts nothing when its own commit is, or may be, that PR's head.
- Only the owner or collaborators can add labels. A collaborator may add `e2e:full`, which only runs the suite. The owner decides whether a PR is released as `release:patch`, `release:minor` or `release:major`: those labels run the suite too, and make the merge a release. Full physical e2e labels should only be applied after all other CI is green and bot findings are answered.
- A PR that changes no hub-relevant file gets the status as success without a run. The list is `.github/scripts/hub_relevant_paths.json`; an unreadable list counts as relevant.
- The gate status has five writers: `lane-gate` and the `e2e` job post it inline, and `fork-scan`, `fast-ci` and `fork-bundle`, which run before `e2e`, post it through `post_e2e_gate.sh` when they fail. A new job that can skip `e2e` must post the status itself, or the gate is never reported.
- The SDK conformance step's outcome is read by name in the gate condition. Keep the step name and that condition in step, or the job fails while the gate still posts success.
- A dependency-only PR from Renovate or Dependabot skips e2e before approval, decided by the PR author and the complete changed-file list against the allowlist in `lane_gate.js`. Bot authorship alone never exempts a code change.
- Hub jobs wait for the fast CI lanes on the same commit and are resumed when those are green. A manual dispatch skips that wait.
- Renovate proposes Gradle library and wrapper updates, and Dependabot updates GitHub Actions. Every update is reviewed: nothing automerges. Merging either bot's PR never bumps the version or cuts a release, even with a `release:*` label. The version pins and the reason for each are in `.github/renovate.json`, which `dependency-updates-check.yml` validates.

## The test hub and the watchdog

- The watchdog is a second, small MCP server on the test hub. Installs go through it because the main server cannot reliably replace its own code: the recompile kills the request that asked for it.
- The watchdog is test-hub tooling. It is never in `packageManifest.json` and never on a user's hub.
- The e2e run never writes to the watchdog app. A watchdog source change goes through a PR and the non-e2e lanes, and the maintainer deploys it with the `watchdog_update` dispatch or by hand.
- Never update the watchdog while the MCP server is broken, or the server while the watchdog is broken. Each is the other's only repair path.
- Change the watchdog only when a CI flow (health check, lease, install, purge) or the operator repair path needs something it lacks. Its manual tools are not kept in step with the server's, so a server tool change needs no matching watchdog change.
- A hub write is submitted once. A lost response is followed by reading status, never by sending the write again.
- The lease blocks a CI run only while a person holds the hub by hand. Runs are serialized by the workflow's concurrency group, not by the lease. Its 120-minute TTL covers a whole run, and the run clears it when it ends.
- Firmware is installed only by a CI job holding the lease in the `hub-e2e-serialized` group: `hub-firmware-update.yml` daily, and the e2e job before its install. The watchdog never installs it on its own.
- The hub's nightly reboot is that same daily `hub-firmware-update.yml` job: when no firmware is pending, it reboots the hub instead. The hub's own scheduled reboot is only a failsafe: its Hub Health Monitor app reboots it at 10:00 hub time after two nights without a reboot. Keep that app's "Skip scheduled reboot if hub rebooted recently" on, or it reboots daily in the middle of e2e runs.
- Nothing reinstalls `main` after a run. The next run installs over the PR's package; the `install_main` dispatch installs `main` on demand.
- A purge that reports leftovers fails the job. A cancelled run does a best-effort purge and never fails.
- On cancel the runner signals only a step's own process, so a step that runs a test suite against the shared test hub starts it with `exec` and sets `PYTHONUNBUFFERED: '1'`. The suite gets SIGINT and then 7.5 s to clean up before SIGTERM ends it, which loses any output still buffered. The ephemeral lanes pipe through `tee` and need no `exec`: their hub is thrown away. The cancelled-run purge also stops any test process still running before it purges.

## The ephemeral lane

- Automatic runs test the `jvm` hub kind only. The `os` kind runs on a manual dispatch with `include_os`.
- The kinds the request workflow asks for must equal what the test workflow renders for PRs and pushes.
- The `jvm` hub is asked for through `ephemeral_hub_mailbox.py`. It holds `EPHEMERAL_HUB_KEY` and `EPHEMERAL_HUB_TUNNELS`, so it runs only in `request-hub`, which must stay alive until the results arrive: a mailbox that is gone ends the run. Its steps must not fail the job; without a result the provider runs the suite.
- `EPHEMERAL_RUN_SUITE` applies to the `os` hub and the beta lane.
- `E2E_LANE=ephemeral` redacts hub identity from output and registers the tests marked `ephemeral_only`.
- The repository's Actions policy must allow the `workflow_run` event, or deferred hub runs are never resumed.
- A provider run is not stopped by cancelling the run that dispatched it. Every job that calls `request_ephemeral_hub.sh hub` keeps the `Cancel the provider run` step.
