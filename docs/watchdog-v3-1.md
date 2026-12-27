# E2E watchdog v3.2 (file `e2e-deadman-watchdog-v3-1.groovy`)

Watchdog v3.2 is v3.1 updated in place (same file and Apps Code class), so reinstalling the 3.1 source
reverts it.
`e2e-deadman-watchdog-v3-1.groovy` is a clone of v3 (`e2e-deadman-watchdog-v3.groovy`) that can
install the built package of issue #522. The sections from [Inherited from v3](#inherited-from-v3) on
were written for v3 and apply to it unchanged except what is listed under Differences from v3.

## Differences from v3

- Identity: app name `E2E Dead-Man Watchdog v3.2` (`v3.1` before 3.2), `serverInfo`
  `e2e-deadman-watchdog-v3-1` / `3.2`, and `hub_get_info.watchdogVersion` is the string `"3.2"`
  (v3 answers the number `3`). It is a separate Apps Code class and instance, so it can run beside
  v3 on the same hub.
- `hub_update_package` accepts a built package: when the manifest at `ref` declares no bundle and
  its apps live on the `bundle-artifacts` branch, pass `apps` (the `sha256` of `MCP Rule` and
  `MCP Rule Server` as built by `tools/build-release-app.py`) instead of `libraries`. V3.1 fetches
  both from `bundle-artifacts/shas/<ref>/`, refuses a hash mismatch or a parent that still has
  `#include` lines, and skips the library step. The request ID binds the app hashes. A
  `libraries` request against a bundle manifest behaves exactly as in v3.
- Its code-protection check (the refusal to delete, or to replace without a live MCP peer, a
  watchdog's own code) covers v3 code and this app's code under either name (v3.1 or v3.2).
- `hub_delete_app_runtime_stats` resets the hub's per-app runtime statistics (Logs > App Stats),
  the busy-time counters the per-app load limiter compares against hub uptime. CI calls it at the
  start of every run and when the limiter trips mid-run, because disabling and re-enabling the app
  does not clear them. `verified` is true only when the named app's total was read before and
  after the reset and dropped (or was already 0), and `limitMs` is the busy budget
  (hub uptime x the excessive-load threshold %). The limiter compares an app's busy time plus that of the app or device it calls (its own a second time when it calls itself)
  against it. This tool, the version bump and the code-protection check covering both names are
  what 3.2 changed from 3.1.

## Wiring

- E2E, `install_main`, the probe, the fixture setup workflow, and `watchdog_update` maintenance use
  the `WATCHDOG31_MCP_URL` secret. `watchdog_v3.py` keeps its file name and accepts only an
  endpoint that answers `watchdogVersion` `"3.2"` or `"3.1"`; if the secret points elsewhere it reads the
  endpoint from the app page of the instance named v3.2 or v3.1, as v3 once did for v2.
- Maintenance self-updates the `E2E Dead-Man Watchdog v3.2` class (named v3.1 until its first 3.2
  install) from
  `e2e-deadman-watchdog-v3-1.groovy` at the dispatched ref.
- Specs: `WatchdogV31ParitySpec`, `WatchdogV31PackageDeploySpec`, `WatchdogV31ManualSpec`, and
  `WatchdogV31PurgeFixturesSpec` cover v3.2, including the behavior inherited from v3. They share
  one compilation per test JVM through `WatchdogSpec`, with fresh state between tests.

## v3 retirement

V3 is retired from E2E; the workflows use `WATCHDOG31_MCP_URL`. Its source file remains for
reference, but its unit-test coverage has been consolidated into the v3.2 suites.

## How an e2e run uses the watchdog

The `e2e` job (`hub-e2e.yml`) proves a PR against a live Hubitat test hub: deploy the PR's code, run `tests/e2e_test.py` against it, then purge its fixtures. The PR's package stays installed; the next run installs over it. The MCP server cannot reliably update its OWN app class (the recompile kills the in-flight request → the issue #237 self-update 504), so installs are driven through a separate app: watchdog v3 (`e2e-deadman-watchdog-v3-1.groovy`) — a second, smaller MCP server installed once on the test hub with its own OAuth `/mcp` endpoint (the `WATCHDOG31_MCP_URL` secret). It is test-hub tooling only: never in the HPM manifest (`packageManifest.json`), never on a user hub. Two endpoints are in play — `MCP_URL` = the main server under test (the tests + all normal hub calls go here); `WATCHDOG_URL` = the watchdog (all install and purge plumbing goes here, so the app being recompiled is never the one answering the request).

V3 never installs anything on its own. There is no flag, no deadline, and no heartbeat: CI asks for every install explicitly. The one automatic action is the wedge reboot (a hub whose web stack is dead cannot serve the watchdog endpoint, so only an on-hub tick can recover it). The MCP server on the test hub is expendable; the watchdog is the thing that must stay reachable, so v3 refuses to disable or delete itself and replaces its own code only while the MCP endpoint answers.

Per-run flow, driven by `.github/scripts/watchdog_v3.py` behind three shell scripts (two keep historical file names, because `hub-e2e.yml` on main calls them by name and drives every open PR's scripts):
1. **Health check** — the watchdog answers `tools/list` + `hub_get_info`, else HALT before any mutation.
2. **Lease** — the hub-side lock (`_TEST_HUB_LEASED_BY` hub variable with a 120-minute TTL that covers a whole run and is cleared when the run ends; read and written through the WATCHDOG so a broken MCP server never blocks the install that repairs it): it blocks a CI run only while a human holds the hub by hand. Cross-PR serialization of CI runs is GitHub-native concurrency (the e2e job's `hub-e2e-serialized` `queue: max` FIFO group, one-at-a-time), not the lease (PR #308).
3. **Prepare** (`mcp_arm_watchdog.sh` → `watchdog_v3.py prepare`) — confirm v3 answers and release any deployment hold an earlier run left behind (a cancelled or crashed run, or a hub restart mid-install), then turn the MCP server's local and cloud endpoints back on through v3's `hub_update_mcp_settings` (a run that died mid-test may have left one off; a failure here only warns). A hold is abandoned only once the package code versions (both apps and every library) have been quiet, and never while its worker is still active, unless v3 reports that worker stale (silent for 15 minutes).
4. **Firmware** (`watchdog_v3.py firmware-update`) — call v3's `hub_update_platform` with `confirm:true` once. It asks the hub's own update check first, and the hub installs nothing when none is pending. The reply's `checkForUpdate` (the hub's reply text; read only its `status` and `version`, since it also carries the owner's account email) says which: `NO_UPDATE_AVAILABLE` ends the step; `UPDATE_AVAILABLE` is followed through the outage, polling v3's `hub_get_info` until it reports the new `firmwareVersion` and the MCP endpoint answers, then waiting a minute for the hub to settle. Not back within 45 minutes, a lost reply, or a reply without a readable check fails the run. If v3 refuses the call because a reboot is already under way, the step first waits until the hub's uptime shows it restarted and both endpoints answer, then asks again when an update is pending. `hub-firmware-update.yml` runs the same command daily in the same concurrency group and under the lease, so the hub stays current between runs. It adds `--reboot`: with no update pending it calls v3's `hub_reboot` once (with `force:true`, because v3 refuses a reboot for 25 minutes after any update check) and waits until the hub's uptime shows it restarted and both endpoints answer, failing after 15 minutes.
5. **Install PR** (`mcp_watchdog_deploy.sh` → `watchdog_v3.py deploy-pr`) — build the two app files from the checkout with `tools/build-release-app.py`, require the published `shas/<sha>/` entries (when there are any) to equal them, then submit ONE `hub_update_package` at the PR SHA with each app's SHA-256. V3.2 installs the child and parent apps from `shas/<sha>/`, verifying each by source hash and an advanced code version; the script follows the stages, verifies both endpoints and the app instances, and releases the hold. A slow compile or a lost response is not a failure. A hub restart mid-install reports `interrupted`; the script releases that hold and redeploys once. The script then resets the hub's per-app runtime statistics through the watchdog's `hub_delete_app_runtime_stats` (the hub's per-app load limiter compares an app's busy time since boot plus that of the app or device it calls, its own a second time when it calls itself, with uptime × threshold; disabling and re-enabling the app does not clear it) and bind-checks `tools/list`.
6. **Setup + tests** — only now does anything talk to the MCP app, because the app a previous run left behind may be broken: the pre-run probe, `mcp_setup_env.sh` (Developer Mode, legacy engine off, gateway mode; nothing restores them, the hub is dedicated to e2e), then `tests/e2e_test.py` against `MCP_URL`. Its pre-run pass repairs the permanent configuration fixtures that a killed run left.
7. **Purge** (`mcp_disarm_watchdog.sh` → `watchdog_v3.py teardown`) — release any hold the PR install left, then run the `BAT_E2E_` fixture purge as one hub-local v3 sweep (installed apps incl. stranded Button Controllers, hub variables, devices, rooms, files, the `mcptest` throwaway code and bundle; `BAT_E2E_KEEP_` scaffolds are skipped) and wait for its result. A second sweep then removes unlabelled Basic Rules, which the hub lists under their type name (`Basic Rule-…`): a test that recreates one can leave it behind. The gate status is posted before this step; a purge that reports leftovers fails the job. Nothing reinstalls main: the next run installs over the PR's package, and the `install_main=true` dispatch installs main on demand (before a watchdog update, or after a PR left a broken server). A cancelled run (`--cancelled`) first stops any test process the cancel left running (GitHub signals only the step's own process), then releases the hold and runs only the `BAT_E2E_` sweep, best effort inside GitHub's five-minute cancel window, and never fails (the next completed run sweeps any Basic Rule it left); a run killed outright may leave a hold, which the next run's prepare step releases.

`watchdog_v3.py` uses `WATCHDOG_URL` when that endpoint answers as v3; otherwise it reads v3's endpoint from the v3 app page through `MCP_URL`. A hub write is submitted once: a lost response is followed by reading status, never by a resubmission. The only refusals it retries are the ones v3 marks as having scheduled nothing (`busy:true` while a manual write runs, or a leftover hold it can release).

The watchdog itself is not deployed by e2e. e2e never writes to the watchdog app — it only drives the standing watchdog's endpoint. Watchdog source changes go through a PR and the non-E2E CI lanes, even though the app is not released to users. The maintainer updates it out-of-band: either explicitly dispatch `hub-e2e.yml` on the validated ref with `watchdog_update=true` (a separate maintenance job; E2E/probe/deploy jobs do not run), or use a direct connection to the test hub. Maintenance shares the E2E concurrency queue and hub lease, requires all ten non-E2E workflows green on the dispatched SHA, preserves the previous source, and verifies Developer Mode enablement. The two update paths are: (1) the watchdog self-updates over its own `/mcp` endpoint (`hub_update_app` with `selfUpdate`/`selfClassId`; v3 refuses unless the MCP server's endpoint answers), or (2) the main MCP server updates the watchdog's Apps Code class (`hub_manage_code` → `hub_update_app` with `importUrl`). Never update the watchdog while the MCP server is broken: each app is the other's only repair path. A PR that changes `e2e-deadman-watchdog-v3-1.groovy` is validated by the Spock suite (`WatchdogV31ManualSpec`, `WatchdogV31PackageDeploySpec`, `WatchdogV31ParitySpec`, `WatchdogV31PurgeFixturesSpec`) plus that out-of-band deploy, not by an in-run self-update.

The watchdog's manual tools are not kept in step with the server's. They exist so an operator can repair the hub through the watchdog when the server is down (`hub_update_app` with the #237 verbatim-error capture, `hub_get_source`, library/bundle install, file manager, `hub_get_info`, etc.), and they already do that. A change to a server tool needs no matching watchdog change. Change `e2e-deadman-watchdog-v3-1.groovy` (the active watchdog; v3 is retired, see [v3 retirement](#v3-retirement)) only when a CI flow (health check, lease, install, purge) or the operator repair path needs something it lacks, and re-run sandbox lint on the watchdog when you do.

## Inherited from v3

`e2e-deadman-watchdog-v3.groovy` is E2E test-hub tooling: a small MCP server with
its own OAuth `/mcp` endpoint, separate from the MCP app under test. It exposes
v2's 26 manual tools plus package start, live status, and hold release. It
is never in the HPM manifest and never on a user hub.

### What v3 does on its own

V3 never restores a package, arms a deadline, or reads a flag file. Writing a
file never starts recovery. A package is deployed only when a caller asks.

The one automatic action is the wedge reboot. A hub whose web stack is wedged
cannot serve the watchdog's endpoint, so no remote caller can request the
reboot. A once-a-minute tick probes loopback HTTP; after 8 consecutive failures
with no success for 4 minutes, and a live probe that also fails, v3 reboots the
hub. It does so at most once per 30 minutes and never into a reboot or platform
update it was asked to start. The `autoRebootOnWedge` setting turns it off.

V3 refuses to disable or force-delete its own instance, or to delete its own
code class. It also refuses to replace its own code unless the MCP server's
endpoint answers (checked over loopback: one installed, enabled instance whose
`tools/list` offers a code-update tool). `hub_get_info` with `peer:true` reports the same check.

### Manual capabilities

V3 retains app/source and library management, bundle management, file access,
hub backups, hub variables, Developer Mode setup, fixture cleanup, diagnostics,
and explicitly requested reboot/platform updates, under v2's tool names.
`hub_purge_e2e_artifacts` is the whole e2e teardown: it removes every `BAT_E2E_`
app, hub variable, device, room and file plus the `mcptest` throwaway code, so
teardown never depends on the MCP app under test. `BAT_E2E_KEEP_` scaffolds are
kept. It takes another name prefix as `prefix`; the teardown calls it a second
time with `Basic Rule-` for unlabelled Basic Rules.
`hub_get_source` saves a large source to File Manager unless `noSave:true`.
`hub_update_mcp_settings` mirrors the server tool of the same name (minus `mcpLogLevel`) through
the hub's settings page, so it works while the MCP server's own endpoint refuses requests, e.g.
with `enableCloudAccess` off. Every run's prepare step uses it to turn both endpoints back on.

### Package deployment

A background worker installs the pinned libraries bundle, then saves the existing
MCP child and parent code classes. It preserves their code IDs, running instances,
and OAuth settings. Status contains the component, elapsed time, the latest
verification finding (`detail`), the error, and stage history; Hubitat does not
expose compiler percentages through this operation.

Like HPM, v3 keeps that progress in memory and persists only the hold: the
operation record is written at admission, when it comes to rest (`stopped` or
`awaiting_verification`), and at release.

- `hub_update_package`: caller-chosen `requestId`, immutable 40-character `ref`,
  expected library `name`/`sha256` pairs, and `confirm:true`. Optional `baseUrl`
  selects a raw GitHub source repository; `bundleBaseUrl` selects the repository
  hosting the SHA-specific bundle. This permits fork source with a bundle
  published by the upstream workflow. Both default to the upstream repository.
  Independently build and compare the published bundle before submitting once.
- `hub_get_package_deployment`: reads status for `requestId` without hub HTTP.
  Reconnect using the same ID after a lost response.
- `hub_set_package_deployment`: releases the hold, with `confirm:true`.
  - Complete: `endpointVerified:true`, once the operation is
    `awaiting_verification` and the caller has checked that the original MCP and
    v3 endpoint URLs and tokens still answer and the app instances are unchanged.
    V3 rechecks installed hashes first. A failed recheck keeps the hold and the
    phase, so completion can be retried.
  - Abandon: `abandon:true` plus `writesSettled:true` gives up a held operation
    in any phase, once the operator has confirmed every submitted hub write has
    finished. This is the exit when the installed MCP is broken and a known-good
    ref must be deployed over it. Abandonment never marks the deployment
    successful or asserts that MCP is healthy.

The request ID binds the source repositories, commit, and expected libraries.
Matching libraries stay in place; otherwise the bundle is submitted once and
all library sources are verified. A library the commit adds is created by the
bundle; a library installed more than once stops the operation. Lost app-save
responses lead to read-only verification of the full source hash and an advanced
code version, without replaying the save.

### Concurrency and recovery

Reserve the hub through the existing exclusive lease and record app/code
identities before deployment. The write guards below do not
coordinate independent controllers: the lease remains necessary.

An active or held package operation blocks other manual writes through v3,
including source reads that would autosave. Read-only diagnostics and source
reads with `noSave:true` remain available. A manual write also prevents package
admission until that request returns; the refusal carries `busy:true` and the
running tool. Two exceptions: a repeated `hub_purge_e2e_artifacts` reaches the
purge's own single-flight latch, and `hub_reboot` with `force:true` is never
blocked.

A stopped operation retains its hold until it is abandoned. A hub restart or a
v3 code load during a deployment empties the in-memory progress, so the status
reports `interrupted` at once: nothing is running, and v3 never resumes
uncertain writes. Abandon it once the submitted writes have settled. A worker
that hangs without a restart reports `workerStale:true` after 15 minutes without
progress and can then be abandoned. Saving the app's settings page does not
cancel a pending verification poll.

If MCP fails, deploy a known-good ref through v3. Do not update, disable, restart,
or reboot the working controller while investigating the other app. Each app is
the other's repair path. V3 enforces only part of that rule: it will not disable
or delete itself, and it replaces its own code only when the MCP check passes.
It does not block a reboot (`hub_reboot` with `force:true` always runs), and the
MCP server can still update or remove v3.
