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
kept.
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
