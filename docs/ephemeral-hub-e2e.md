# Ephemeral hub E2E

The ephemeral lane runs the full `tests/e2e_test.py` registry and then
`tests/sdk_conformance_test.py` against a disposable test hub. An external workflow boots that hub
for one run and ends it when the run completes. The lane runs on every pull request, forks
included, on pushes to `main`, and on manual dispatch of a branch. It has no label gate of its
own; a first-time contributor's hub waits for an [approval](#first-time-contributors). `e2e:skip` holds only the physical-hub lane. Docs-only PRs and
verified dependency-only bot PRs skip it.

## Fast CI prerequisites

On a PR, the JVM hub and the physical hub's labelled run (`hub-e2e.yml`) wait for Unit
Tests, PR Guard, Groovy 2.5 Spock, and the other fast workflows selected by the PR's changed paths.
On a push to `main`, Unit Tests is the prerequisite. Manual stable and beta
dispatches can run immediately, and so does a dispatch of `hub-e2e.yml`.

Each gated workflow has a `Fast CI prerequisites` job that checks the fast workflow results
once (`.github/scripts/ephemeral_fast_ci.rb`): the test workflow's own, the request run's and
the physical run's, the last two after their `approve` job. When every applicable check is
green on the current revision the hub jobs start. Otherwise the job defers them: Actions shows
the hub jobs as skipped, the gate job names the waiting or failed workflows, and the
`Ephemeral e2e verdict` statuses and the physical lane's `Full e2e (runs with label)` status
stay pending. A fast workflow still waiting for **Approve workflows to run** counts as
unfinished, not failed.

`ephemeral-fast-ci-completed.yml` resumes deferred runs. It is a `workflow_run` workflow, so
GitHub starts it from the default branch each time a fast workflow finishes. When every
applicable check is green on the current revision, `.github/scripts/resume_ephemeral_ci.rb`
re-runs each deferred gate job, and GitHub re-runs the jobs that depend on it; this shows as a
second run attempt. Re-running a failed fast check until it passes uses the same path, and a
gate job that failed (for example on a GitHub API outage) is re-evaluated the same way. On a PR
it resumes the request run before the test run, then the physical run. It never approves a
deployment and never re-runs a hub that already started: the `approve` jobs are not re-run, so
an approval given before the deferral still stands. The physical lane's label gate still
decides whether that lane runs at all.

Label events add physical runs on the same head that make no gate decision, so for that lane
the script resumes the newest run whose gate did decide. A resumed physical run keeps its
per-branch concurrency group, so a later commit cancels it, and it never cancels another run.

`workflow_run` must be in this repository's Actions policy "Allowed workflow events"
(**Settings → Actions → Policies**, or `gh api repos/<owner>/<repo>/actions/policies`), next to
`pull_request`, `pull_request_target`, `push`, `schedule` and `workflow_dispatch`. Without it
the resume workflow fails at startup and deferred runs stay deferred until their gate job is
re-run by hand.

## Hub kinds

The provider offers two kinds of hub, one matrix job per kind:

- `jvm` is a lighter hub that finishes in about ten minutes. Every automatic run (PRs, pushes to
  `main`) tests it.
- `os` boots the hub's own OS image on an ARM runner. It is paused in automatic runs: GitHub's
  ARM runner pool now includes Neoverse-V3 machines, which cannot run 32-bit ARM programs, so
  its hub fails to boot on a share of runs. A manual dispatch of `hub-e2e-ephemeral.yml` or
  `hub-e2e-ephemeral-beta.yml` with `include_os` tests it alongside `jvm`.

Each kind has its own request job, `Request ephemeral hub (<kind>)`, and its own test job,
`e2e (ephemeral hub, <kind>)`. Every per-run artifact name ends in `-<kind>`, so each test job
waits only for its own kind's hub. A failure in one kind does not cancel the other. The PR
request workflow lists `kind: [jvm]`; the dispatchable workflows read the kinds from
`include_os`. The request workflow's kinds, its fast-CI pending loop included, must equal what
the test workflow renders for PRs and pushes, or a test job waits for a hub that is never
requested, or a hub boots that no test job uses.

## Two workflows

- `.github/workflows/hub-e2e-ephemeral.yml` ("Hub E2E (ephemeral test hub)") is the test
  workflow. It runs on `pull_request`, push and dispatch, holds no secrets in the job that runs
  the head's code, and is the only place in this repository's Actions where PR code runs.
- `.github/workflows/hub-e2e-ephemeral-request.yml` ("Hub E2E (ephemeral test hub) request") is
  the trusted side for pull requests. It runs on `pull_request_target`, checks out the base branch
  only, and never decrypts anything.

The split exists because a `pull_request_target` job runs in the base branch's Actions cache
scope. A job there that checked out and ran PR code could write a cache entry that `main`'s
workflows later restore, which CodeQL reports as cache poisoning. Under `pull_request`, PR code
gets a read-only token, no secrets and its own cache scope.

`.github/scripts/request_ephemeral_hub.sh` holds the steps both sides share: waiting for the
revision's published release files, finding the test run, fetching its public key, dispatching
the external workflow and downloading the encrypted session.

## How a hub is requested

These steps describe hold mode, where the test run drives the hub. The default
[provider-run suite](#provider-run-suite) shares steps 1 to 3.

1. The test workflow's `e2e` job generates a throwaway RSA-4096 keypair and uploads only the
   public key as artifact `ephemeral-hub-public-key-<attempt>-<kind>`.
2. For a pull request, the request workflow's `gate` job applies the dependency-only bot
   exemption from `.github/scripts/lane_gate.js`, checks that both secrets are set and skips PRs
   that change no file `.github/scripts/hub_relevant_paths.json` lists for this lane. When the lane should not run, it uploads artifact
   `ephemeral-hub-unavailable` with the reason, once for every kind. Its `approve` job then
   holds a first-time contributor's PR for [approval](#first-time-contributors), and its
   `Fast CI prerequisites` job checks [fast CI](#fast-ci-prerequisites). For a push or dispatch, the test workflow's own `request-hub` job does the secrets check
   and uploads `ephemeral-hub-unavailable-<kind>`.
3. For a fork head, the `publish` job publishes its release files once, for every kind, with
   `.github/scripts/publish_fork_bundle.sh`. `request-hub` waits until the revision's files are served. For a pull request it then finds the running
   `pull_request` test run for the same head SHA, waiting up to 10 minutes.
4. It dispatches the external workflow with the public key, head SHA, head repository, the
   test run's ID and its kind, and finds that provider run by the run ID and kind in its name. It
   waits up to 25 minutes for the hub's session and relays it, still encrypted, as artifact
   `ephemeral-hub-session-<test run id>-<attempt>-<kind>`.
5. `e2e` waits up to 35 minutes for its own kind's artifact, in its own run or in the request run
   for its head SHA. A request run that reports the lane unavailable makes `e2e` skip with that reason.
   A request run that ends without either artifact fails `e2e`. While the default branch has no
   request workflow the lane skips on PRs, because `pull_request_target` always runs the default
   branch's workflows and nothing would request the hub, whatever the PR's base branch.
6. `e2e` decrypts the session, masks it, reads `hub_get_info` once to mask the hub's identity,
   checks out the head, runs both scripts and uploads their redacted logs.

There is no teardown call: the hub ends with the test run. To retry one kind on a pull request,
re-run that kind's `e2e (ephemeral hub, <kind>)` job in the test run, then right away re-run
`Request ephemeral hub (<kind>)` in the request run, or its `Fast CI prerequisites` job if that
run deferred the hubs. The request job pairs with the test run still
in progress and the public key of its new attempt, so a hub boots for that attempt. Re-running only
the test run gets no hub: it fails once it sees the request run stay finished. Pushing a commit or
closing and reopening the PR also restarts both workflows. To retry a push or dispatch, use
**Re-run all jobs**.

## Provider-run suite

The workflow-level value `EPHEMERAL_RUN_SUITE` selects the mode for every kind. Both workflows
carry it and must keep it equal. It is `'true'` by default, and `'false'` restores hold mode.

The shared script receives it as `RUN_SUITE` and the job's matrix kind as `HUB_KIND`, and
dispatches them as the provider's `run_suite` and `kind` inputs.

With `EPHEMERAL_RUN_SUITE: 'true'`, the provider runs `tests/e2e_test.py` and
`tests/sdk_conformance_test.py` at the head revision next to the hub, so the suite no longer
crosses a tunnel. The provider run ends with the suite, and its results artifact
`ephemeral-hub-results-<provider run id>` appears when it completes. `request-hub` waits up to 40
minutes for that artifact (five minutes before the first read, then once a minute; a provider run
that ends without it fails the wait), downloads it and relays it as
`ephemeral-hub-results-<test run id>-<attempt>-<kind>`. The artifact holds:

- `results.json`, with `schema_version`, `kind`, `public_sha`, `public_repo`, `started_at`,
  `finished_at`, and an `e2e` and an `sdk` object. Each carries `status`, `exit_code`, the
  counts and `failed_tests`.
- `e2e.log` and `sdk.log`, the scrubbed output of the two scripts.

`request-hub` rejects the artifact when it holds any other entry or a name outside
`[A-Za-z0-9._-]`. It then replaces its own secret values in each expected file, because an
artifact bypasses log masking.

With `EPHEMERAL_RUN_SUITE: 'true'`, `request-hub` also posts the provider run's conclusion as the
head's `Ephemeral e2e verdict (<kind>)` commit status, from base code, after the artifact relay:
that step waits up to 15 more minutes for the provider run to complete. The verdict is success
only when the provider run succeeded, failure when it did not complete within that wait, could
not be read, or was never started while that job ran. The PR's own `e2e` job cannot change that
status.

The provider run is a separate run in another repository, so cancelling the requesting run, by
hand or by a later commit, does not stop it. Each `request-hub` job therefore ends with a step that
runs only on cancellation and cancels the unfinished provider runs it dispatched, found by the
test run's ID and kind in their names (`request_ephemeral_hub.sh cancel`).

The `e2e` job waits up to 35 minutes for that artifact and applies the same entry check. It prints
the three logs with workflow commands disabled, writes the counts and failed tests to the step
summary, and uploads the files as its results. It passes only when `e2e.status` and `sdk.status`
are both `passed`. An SDK leg that did not run fails the job, because conformance may not skip.
The job also fails when `results.json` is missing, has another schema version or names another
revision or another kind. In this mode it does not check out the head, install Python or
read `hub_get_info`. It still scrubs tunnel hostnames and MAC-shaped values from the files, as the
session path masks them.

Under the provider-run suite, PR test code runs inside the provider's isolated environment, which
holds no credentials, and only scrubbed logs come back. The request side still runs base code
only, and the `e2e` job still holds no secrets. The `e2e` job takes whichever artifact arrives, so
a PR keeps working while the default branch still requests the other mode.

## First-time contributors

The repository's setting for approving first-time contributors holds the `pull_request` test
run, but `pull_request_target` runs regardless of it, so the request workflow gates itself. Its
`approve` job uses the `e2e-auto` environment when the PR's author association is `OWNER`,
`MEMBER`, `COLLABORATOR` or `CONTRIBUTOR` (a change already merged here), and the
reviewer-protected `e2e-approval` environment otherwise. No hub boots and none of the PR's code
runs until a maintainer approves both: **Approve workflows to run** on the PR, then **Review
deployments** on the request run. A request run approved before fast CI is green is deferred and
resumes by itself, with no second approval. The test run waits 35 minutes for results once its
own gate has passed, so approve the two together; after a timeout, re-run both jobs as described above. A rejected deployment fails `e2e`.

The hub is disposable and serves only the test run that requested it. The job that runs PR code
holds no secrets. Its token can only read this repository's contents and Actions artifacts and
run status. The two secrets reach only `request-hub`, which never executes PR code. Never add a
secret, a write permission or a cache to the `e2e` job, and never check out or run PR code in the
request workflow.

## Validating changes

Under `pull_request` the test workflow comes from the PR's merge commit with the base branch,
so its changes run in-PR. The
request workflow and the copy of the shared script it runs come from `main`. A dispatch,
`gh workflow run hub-e2e-ephemeral.yml --ref <branch>`, exercises the branch's test workflow,
its copy of the shared script and the provider contract through the push/dispatch request job;
it never runs `hub-e2e-ephemeral-request.yml`, whose only trigger is `pull_request_target`,
which always runs `main`'s copy. A change to that file is therefore proven only after it is on `main`, by the
next PR's run. The same holds for `ephemeral-fast-ci-completed.yml`, `resume_ephemeral_ci.rb` and the
copy of `ephemeral_fast_ci.rb` that the request run and the physical run use: `workflow_run`
and `pull_request_target` take them from `main`. A dispatch has no gate, so a change to the
gate is exercised by its tests and by the first PR and push after it merges.

## Repository secrets

- `PRIVATE_CI_TOKEN` can dispatch the external workflow, list its runs and download its artifacts.
- `SOFTWARE_HUB_PROVIDER` names the repository (`owner/name`) that hosts that workflow.

When either is empty, the lane prints `Ephemeral hub lane not configured.` and skips without
failing.

## Masking

The `e2e` job masks the hub URL, its hostname, the access token and the gate password from the
session. It then reads `hub_get_info` with health alerts once and masks the hub's `hubUID`,
`zigbeeId`, `localIP`, every MAC-shaped value and every health-alert message text. No hub
value is written into the workflow source, because the runner prints step scripts to the public
log. Uploaded logs bypass log masking, so the job replaces the same values in them before upload.

`E2E_LANE=ephemeral` changes what the scripts print and registers the tests marked `ephemeral_only`,
which hold a live token that only this lane scrubs from its logs. The suite labels the hub "ephemeral test
hub", prints health alerts as counts, and drops `localIP`, `hubData`, `hubUID`, `zigbeeId` and the
network block from failure messages. A stream filter also removes MAC addresses, tunnel hostnames
and the identity values read at startup from every line. Apart from the `ephemeral_only` tests,
test selection and assertions are the same as in the physical lane.

## Coverage

The lane proves the head revision's MCP app over HTTP with the full E2E registry and the official
SDK. It does not cover radios, physical devices, the cloud relay, or the watchdog install and
purge path, whose tests skip without `WATCHDOG_URL`. The physical-hub lane in `hub-e2e.yml` keeps
that evidence and its required `Full e2e (runs with label)` gate.

The lane sets `E2E_MRTR_ACTION_COUNT=36` and `E2E_WRITE_CAP_VARIABLE_COUNT=120` so the MRTR
continuation and write-cap proofs outlast one HTTP leg on a fast hub, and the watchdog-dependent
tests, `test_endpoint_access_toggles_block_their_own_transport` and
`test_bps_refusal_is_error_logged_at_error_and_debug_thresholds`, skip.

## Manual beta lane

In Actions, select **Hub E2E (ephemeral beta test hub)** and choose **Run workflow**.
This separate workflow requests the beta test channel for the `jvm` hub, and for the `os` hub too
when `include_os` is checked.
The provider must support the requested channel before it can be used.
To test a PR branch, choose that branch in **Run workflow** (or use its name
with `--ref` below). The branch must contain this workflow; update older PR
branches from main first. One dispatch runs the JVM beta job, plus the OS one with `include_os`.

```sh
gh workflow run hub-e2e-ephemeral-beta.yml --ref main
```

The beta workflow has only a `workflow_dispatch` trigger and uses its own
concurrency group. Pushes and pull requests continue to run the existing stable
lane. The request script rejects beta outside manual dispatch. The normal PR
verdicts and required gates are unchanged.
