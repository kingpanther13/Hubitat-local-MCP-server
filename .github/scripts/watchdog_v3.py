#!/usr/bin/env python3
"""Drive the E2E hub through watchdog v3.2: prepare a run, install a commit, purge its fixtures, update its firmware.

V3.1 replaces v3 (issue #522: it installs the built, libraries-inlined apps). Like v3 it never
restores anything by itself, so every step here is explicit. A hub write is submitted once; a
lost response is followed by reading status, never by a resubmission.
"""

import argparse
import hashlib
import http.client
import json
import os
import re
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

# The app is named v3.2 once that source is installed, v3.1 if the older source is reinstalled.
V3_APP_NAMES = ("E2E Dead-Man Watchdog v3.2", "E2E Dead-Man Watchdog v3.1")
V3_VERSIONS = ("3.2", "3.1")  # hub_get_info.watchdogVersion; v3 answers 3
ENDPOINT_RE = re.compile(r"https://cloud\.hubitat\.com/api/[0-9a-f-]+/apps/[0-9]+/mcp\?access_token=[A-Za-z0-9-]+")
PACKAGE_APPS = ("MCP Rule", "MCP Rule Server")
# The built (libraries inlined) apps published under bundle-artifacts/shas/<sha>/.
APP_FILES = {"MCP Rule": "hubitat-mcp-rule.groovy", "MCP Rule Server": "hubitat-mcp-server.groovy"}
MCP_APP_ID_RE = re.compile(r"/apps/([0-9]+)/mcp\?")


class HubError(RuntimeError):
    """A refusal or failure whose message is safe to print (never an endpoint URL or its token)."""


class ToolError(OSError):
    """The hub answered with an error of its own. Its message is the hub's and safe to print."""

    def __init__(self, message, *, invalid=False):
        super().__init__(message)
        self.invalid = invalid  # the hub rejected the arguments: nothing was done


class Unreadable(OSError):
    """The hub answered but could not read what was asked. Retryable; the message is safe to print."""


MODERN_META = {
    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
    "io.modelcontextprotocol/clientCapabilities": {},
    "io.modelcontextprotocol/clientInfo": {"name": "e2e-watchdog-v3", "version": "1"},
}


class Transport:
    def __init__(self, timeout=60):
        self.timeout = timeout
        self.deadline = None  # time.monotonic() after which every call fails as a lost response

    def rpc(self, url, method, params):
        timeout = self.timeout
        if self.deadline is not None:
            timeout = min(timeout, self.deadline - time.monotonic())
            if timeout <= 0:
                raise OSError("The time budget for this step is spent")
        headers = {"Content-Type": "application/json"}
        if method != "initialize":
            # The MCP server refuses any request but the legacy initialize without a version header;
            # a 2026-07-28 request also carries its version and capabilities in params._meta. The
            # watchdog ignores both.
            params = {**params, "_meta": MODERN_META}
            headers.update({"MCP-Protocol-Version": "2026-07-28", "Mcp-Method": method})
            if method == "tools/call" and params.get("name"):
                headers["Mcp-Name"] = params["name"]
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}).encode()
        request = urllib.request.Request(url, data=body, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                result = json.load(response)
        except (OSError, ValueError, http.client.HTTPException):
            # A body cut off mid-read is an HTTPException, not an OSError; it is a lost response too.
            # urllib exceptions can contain the URL and its OAuth token.
            raise OSError("Endpoint did not return a usable response") from None
        error = result.get("error") if isinstance(result, dict) else None
        if isinstance(error, dict) and error.get("message"):
            raise ToolError(str(error["message"])[:300], invalid=error.get("code") == -32602)
        if not isinstance(result, dict) or error or not isinstance(result.get("result"), dict):
            raise OSError("Endpoint rejected the MCP request")
        return result["result"]

    def call(self, url, name, args):
        result = self.rpc(url, "tools/call", {"name": name, "arguments": args})
        try:
            text = result["content"][0]["text"]
            value = json.loads(text)
        except ValueError:
            # A tool that threw answers in plain text; that is a failure on the hub, not a lost response.
            if text.startswith("Tool error:"):
                raise ToolError(text[:300]) from None
            raise OSError("Tool returned an invalid result") from None
        except (KeyError, IndexError, TypeError, AttributeError):
            raise OSError("Tool returned an invalid result") from None
        if not isinstance(value, dict):
            raise OSError("Tool returned an invalid result")
        return value

    def probe(self, url):
        result = self.rpc(url, "initialize", {
            "protocolVersion": "2025-11-25", "capabilities": {},
            "clientInfo": {"name": "e2e-watchdog-v3", "version": "1"},
        })
        if not result.get("serverInfo"):
            raise OSError("Endpoint initialization failed")
        if not self.rpc(url, "tools/list", {}).get("tools"):
            raise OSError("Endpoint tool catalog is unavailable")


def log(message):
    print(message, flush=True)


def mask(url):
    if os.environ.get("GITHUB_ACTIONS") == "true":
        print(f"::add-mask::{url}", flush=True)
        print(f"::add-mask::{url.split('access_token=')[-1]}", flush=True)


def resolve_v3_url(transport, mcp_url, watchdog_url, cache=None):
    """Return the watchdog's endpoint. Until WATCHDOG31_MCP_URL points at it, read it from its app page."""
    if cache is not None and cache.exists():
        return cache.read_text().strip()
    try:
        configured = transport.call(watchdog_url, "hub_get_info", {})
    except OSError:
        raise HubError("The configured watchdog endpoint does not answer") from None
    if configured.get("watchdogVersion") in V3_VERSIONS:
        url = watchdog_url
    else:
        instances = transport.call(watchdog_url, "hub_list_app_instances", {}).get("apps") or []
        matches = [item for item in instances if item.get("type") in V3_APP_NAMES]
        if len(matches) != 1:
            raise HubError(f"Expected one installed {' or '.join(V3_APP_NAMES)} instance, found {len(matches)}")
        config = transport.call(mcp_url, "hub_read_apps_code", {
            "tool": "hub_get_app_config", "args": {"appId": str(matches[0]["id"])},
        })
        urls = set(ENDPOINT_RE.findall(json.dumps(config)))
        if len(urls) != 1:
            raise HubError("The v3 app page does not show exactly one endpoint")
        url = urls.pop()
        mask(url)
        if transport.call(url, "hub_get_info", {}).get("watchdogVersion") not in V3_VERSIONS:
            raise HubError("The discovered endpoint is not watchdog v3.2 or v3.1")
    if cache is not None:
        cache.write_text(url)
        cache.chmod(0o600)
    return url


def instance_snapshot(transport, v3):
    """The instances whose identity a deployment must preserve: the MCP server and the watchdog.

    Everything else is left out on purpose: test fixtures (rules, child apps) come and go while a
    deployment runs, and the restore runs alongside the fixture purge.
    """
    answer = transport.call(v3, "hub_list_app_instances", {})
    apps = answer.get("apps")
    if not isinstance(apps, list) or not apps:
        raise Unreadable(f"Cannot read the installed app instances: {answer.get('error')}")
    kept = sorted((str(a.get("id")), a.get("type"), a.get("disabled")) for a in apps
                  if isinstance(a, dict) and a.get("type") in ("MCP Rule Server", *V3_APP_NAMES))
    if not any(kind == "MCP Rule Server" for _id, kind, _disabled in kept):
        raise HubError("The MCP Rule Server instance is not installed")
    return kept


def code_versions(transport, v3):
    """The code versions of everything a deployment writes: both apps and every mcp library."""
    answer = transport.call(v3, "hub_list_apps", {"scope": "types"})
    types = answer.get("apps")
    if not isinstance(types, list) or not types:
        raise Unreadable(f"Cannot read the app code list: {answer.get('error') or answer.get('note')}")
    versions = {}
    for name in PACKAGE_APPS:
        ids = [item.get("id") for item in types
               if isinstance(item, dict) and item.get("namespace") == "mcp" and item.get("name") == name]
        if len(ids) != 1:
            raise HubError(f"Expected one {name} code class, found {len(ids)}")
        head = transport.call(v3, "hub_get_source", {
            "type": "app", "id": str(ids[0]), "offset": 0, "length": 1, "noSave": True,
        })
        if head.get("success") is not True:
            raise Unreadable(f"Cannot read the {name} code version: {head.get('error')}")
        versions[name] = (head.get("version"), head.get("totalLength"))
    listing = transport.call(v3, "hub_list_libraries", {})
    libraries = listing.get("libraries")
    if not isinstance(libraries, list) or listing.get("source") != "hub_api":
        raise Unreadable(f"Cannot read the library list: {listing.get('error') or listing.get('note')}")
    versions["libraries"] = sorted((str(item.get("name")), str(item.get("version"))) for item in libraries
                                   if isinstance(item, dict) and item.get("namespace") == "mcp")
    return versions


def wait_until_settled(transport, v3, *, samples=3, interval=15, attempts=40):
    """A save or bundle import still running bumps a code version when it lands; require a quiet stretch."""
    quiet, last = 0, None
    for _ in range(attempts):
        try:
            current = code_versions(transport, v3)
        except OSError:
            quiet, last = 0, None
        else:
            quiet = quiet + 1 if current == last else 1
            last = current
            if quiet >= samples:
                return
        time.sleep(interval)
    raise HubError("The package code versions kept changing; a hub write is still in flight")


def clear_hold(transport, v3, *, interval=15, attempts=80, settle=wait_until_settled):
    """Release whatever deployment hold is in place. Returns the status it cleared, or None.

    A hold is abandoned only once its worker has stopped (or v3 reports it stale) and the package
    code versions have been quiet.
    """
    held = None
    for _ in range(attempts):
        try:
            held = transport.call(v3, "hub_get_info", {}).get("packageDeployment")
        except OSError:
            time.sleep(interval)
            continue
        if not held or held.get("hold") is not True:
            return None
        if held.get("workerActive") is not True or held.get("workerStale") is True:
            break
        log(f"Deployment {held.get('requestId')} is still running ({held.get('phase')}); waiting for it to rest")
        time.sleep(interval)
    else:
        raise HubError("A package deployment is still running on the hub, or the watchdog does not answer")
    settle(transport, v3)
    released = transport.call(v3, "hub_set_package_deployment", {
        "requestId": held["requestId"], "abandon": True, "writesSettled": True, "confirm": True,
    })
    if released.get("hold") is not False:
        raise HubError(f"Could not release the hold of {held.get('requestId')}: {released.get('error')}")
    log(f"Released the hold of {held.get('requestId')} (was {held.get('phase')}: {held.get('error')})")
    return held


def submit(transport, v3, arguments, *, interval=20, attempts=75):
    """Submit once. Only refusals that state nothing was scheduled are retried."""
    request_id = arguments["requestId"]
    cleared = False
    for _ in range(attempts):
        try:
            accepted = transport.call(v3, "hub_update_package", arguments)
        except ToolError as error:
            if error.invalid:
                raise HubError(f"Deployment refused: {error}") from None
            log(f"::warning::{request_id}: the start request failed on the hub ({error}); reading its status")
            return
        except OSError:
            return  # The request may have reached the hub; the caller reads status by its ID.
        if accepted.get("success") is True and accepted.get("requestId") == request_id:
            return
        if accepted.get("busy") is True:
            log(f"A manual write ({accepted.get('activeTool')}) is still running; nothing was scheduled, retrying")
            time.sleep(interval)
            continue
        if accepted.get("heldRequestId") and not cleared:
            clear_hold(transport, v3)
            cleared = True
            continue
        raise HubError(f"Deployment refused: {accepted.get('error')}")
    raise HubError("The watchdog stayed busy with a manual write; nothing was scheduled")


def verify_endpoints(transport, v3, mcp, baseline, *, interval=15, wait_s=1500):
    """The original endpoint URLs and tokens still answer, and the MCP server and watchdog instances are unchanged.

    The MCP server can stay dark for many minutes after its code is saved (14 observed), so this
    waits generously and says which endpoint it is waiting on.
    """
    started = time.monotonic()
    while True:
        waiting_on = "watchdog v3"
        try:
            transport.probe(v3)
            waiting_on = "the MCP server"
            transport.probe(mcp)
            waiting_on = "watchdog v3"
            after = instance_snapshot(transport, v3)
        except OSError:
            elapsed = int(time.monotonic() - started)
            if elapsed >= wait_s:
                raise HubError(f"{waiting_on} did not answer for {elapsed}s after the deployment; "
                               "safety hold retained") from None
            log(f"Installed; waiting for {waiting_on} to answer ({elapsed}s)")
            time.sleep(interval)
            continue
        if after != baseline:
            raise HubError("Installed app instance identity changed; safety hold retained")
        return


def start(transport, v3, plan, request_id):
    """Submit one deployment. Returns the instance baseline its release is checked against."""
    transport.probe(v3)
    baseline = instance_snapshot(transport, v3)
    log(f"Starting package operation {request_id} at {plan['ref']}")
    submit(transport, v3, {**plan, "requestId": request_id, "confirm": True})
    return baseline


def deploy(transport, v3, mcp, plan, request_id, **options):
    """Deploy one commit and release its hold. Returns the completed status."""
    return follow(transport, v3, mcp, plan, request_id, start(transport, v3, plan, request_id), **options)


def follow(transport, v3, mcp, plan, request_id, baseline, *, interval=10, attempts=270,
           retry_interrupted=True, endpoint_wait_s=1500, wait_s=None):
    """Follow a submitted deployment to its end and release its hold."""
    last, unseen, release_failures, silent = None, 0, 0, 0
    # Status reads that time out take far longer than `interval`, so the attempts are also capped by time.
    deadline = time.monotonic() + (attempts * max(interval, 1) * 2 if wait_s is None else wait_s)
    for _ in range(attempts):
        if time.monotonic() > deadline:
            break
        try:
            status = transport.call(v3, "hub_get_package_deployment", {"requestId": request_id})
        except OSError:
            silent += 1  # relay drop, or the hub is restarting
            if silent % 6 == 0:
                log(f"{request_id}: the watchdog has not answered {silent} status reads in a row")
            time.sleep(interval)
            continue
        silent = 0
        if status.get("requestId") != request_id:
            unseen += 1
            if unseen >= 6:
                raise HubError(f"The watchdog has no record of {request_id}: {status.get('error')}")
            time.sleep(interval)
            continue
        phase = status.get("phase")
        seen = (phase, status.get("component"), status.get("detail"))
        if seen != last:
            detail = f" ({status['detail']})" if status.get("detail") else ""
            log(f"{request_id}: {phase}; {status.get('component') or ''}{detail}")
            last = seen
        if phase == "complete" and status.get("hold") is False:
            return status
        if phase == "interrupted":
            if not retry_interrupted:
                raise HubError("The hub restarted during the retried deployment; safety hold retained")
            log("::warning::The hub restarted during the deployment. Releasing its hold and deploying once more.")
            clear_hold(transport, v3)
            return deploy(transport, v3, mcp, plan, f"{request_id}-retry", interval=interval,
                          attempts=attempts, retry_interrupted=False, endpoint_wait_s=endpoint_wait_s,
                          wait_s=wait_s)
        if phase in ("stopped", "abandoned"):
            raise HubError(f"Deployment {phase}: {status.get('error')}")
        if status.get("workerStale") is True:
            raise HubError(f"The deployment worker went silent in {phase} ({status.get('component') or 'no component'}); "
                           "safety hold retained")
        if phase == "awaiting_verification" and status.get("workerActive") is not True:
            verify_endpoints(transport, v3, mcp, baseline, wait_s=endpoint_wait_s)
            try:
                released = transport.call(v3, "hub_set_package_deployment", {
                    "requestId": request_id, "endpointVerified": True, "confirm": True,
                })
            except ToolError as error:
                release_failures += 1
                if release_failures >= 5:
                    raise HubError(f"Completion failed on the hub: {error}") from None
                log(f"{request_id}: the release failed on the hub ({error}); the hold is retained, retrying")
                time.sleep(interval)
                continue
            except OSError:
                log(f"{request_id}: the release got no answer; it may have landed, reading status")
                time.sleep(interval)
                continue
            if released.get("phase") == "complete" and released.get("hold") is False:
                return released
            release_failures += 1
            if release_failures >= 5:
                raise HubError(f"Completion was refused: {released.get('error')}")
            log(f"Completion not accepted yet ({released.get('error')}); the hold is retained, retrying")
        time.sleep(interval)
    where = f"{last[0]} ({last[1] or 'no component'})" if last else "no status was ever read"
    raise HubError(f"Deployment observation timed out at {where}; safety hold retained")


def plan_from_apps(ref, sources):
    """The expected hashes of the two built apps. Libraries are inlined, so there is no bundle."""
    if not re.fullmatch(r"[0-9a-f]{40}", ref):
        raise ValueError("ref must be an immutable 40-character commit SHA")
    if set(sources) != set(APP_FILES):
        raise ValueError("Both built apps are required")
    for name, source in sources.items():
        if re.search(rb"(?m)^[ \t]*#include[ \t]", source):
            raise HubError(f"The built {name} still has #include directives; nothing would deliver them")
    return {"ref": ref, "libraries": [],
            "apps": [{"name": name, "sha256": hashlib.sha256(sources[name]).hexdigest()} for name in PACKAGE_APPS]}


def fetch(url, *, attempts=3, interval=5):
    """Return the bytes at a public URL, or None when it does not exist (404 only)."""
    status = "no response"
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return None
            status = f"HTTP {error.code}"
        except (OSError, http.client.HTTPException):
            status = "no response"
        if attempt < attempts - 1:
            time.sleep(interval)
    raise HubError(f"Could not download {url} ({status})")


def artifact_url(base, sha, name):
    return f"{base}/bundle-artifacts/shas/{sha}/{APP_FILES[name]}"


def fetch_published(url, *, attempts=30, interval=10):
    """A push publishes its build in a workflow that runs alongside this one, so wait for it a while."""
    for attempt in range(attempts):
        published = fetch(url)
        if published is not None or attempt == attempts - 1:
            return published
        if attempt == 0:
            log(f"Waiting for {url} to be published")
        time.sleep(interval)


def endpoints(transport=None):
    cache = Path(os.environ["RUNNER_TEMP"], "watchdog-v3-1-endpoint") if os.environ.get("RUNNER_TEMP") else None
    transport = transport or Transport()
    mcp = os.environ["MCP_URL"]
    return transport, resolve_v3_url(transport, mcp, os.environ["WATCHDOG_URL"], cache), mcp


def operation_id(suffix):
    return f"e2e-{os.environ.get('GITHUB_RUN_ID', 'manual')}-{os.environ.get('GITHUB_RUN_ATTEMPT', '1')}-{suffix}"


def restore_mcp_access(transport, v3, mcp):
    """Turn both MCP endpoints back on: a run that died mid-test may have left one off.

    Never fatal: the install step replaces the package whatever state it is in.
    """
    match = MCP_APP_ID_RE.search(mcp)
    if not match:
        log("::warning::MCP_URL names no app ID; MCP endpoint access was not checked.")
        return
    try:
        result = transport.call(v3, "hub_update_mcp_settings", {
            "appId": match.group(1), "settings": {"enableLocalAccess": True, "enableCloudAccess": True},
            "confirm": True,
        })
    except OSError as error:  # ToolError included; neither message carries a URL
        log(f"::warning::Could not restore MCP endpoint access: {error}")
        return
    if result.get("success") is not True:
        log(f"::warning::MCP endpoint access was not restored: {result.get('error')}")
    elif result.get("changed"):
        log("Turned the MCP server's local and cloud endpoints back on.")


def command_prepare(_args):
    transport, v3, mcp = endpoints()
    info = transport.call(v3, "hub_get_info", {})
    log(f"Watchdog v3 answers: firmware {info.get('firmwareVersion')}, free memory {info.get('freeMemoryKB')} KB")
    try:
        peer = transport.call(v3, "hub_get_info", {"peer": True}).get("peerEndpoint") or {}
        log(f"MCP endpoint available: {peer.get('available')} {peer.get('reason') or ''}".rstrip())
    except OSError:
        # Not fatal: the install step replaces the MCP package whatever state it is in.
        log("::warning::The MCP endpoint check got no answer; continuing.")
    clear_hold(transport, v3)
    # After the hold is released: v3 refuses manual writes while a deployment holds the hub.
    restore_mcp_access(transport, v3, mcp)


# Recent e2e package installs took 254-398 s; one well past that means the compile got slower.
INSTALL_WARN_MS = 420_000


def warn_if_slow_install(result):
    elapsed = result.get("elapsedMs")
    if isinstance(elapsed, int) and elapsed > INSTALL_WARN_MS:
        log(f"::warning::The package install took {elapsed // 1000}s, past the {INSTALL_WARN_MS // 1000}s "
            "recent installs stayed under; check what made it slower.")


def command_deploy_pr(args):
    transport, v3, mcp = endpoints()
    base, sha = os.environ["PR_RAW_BASE"], os.environ["PR_HEAD_SHA_RESOLVED"]
    built = {name: Path(args.dist, file).read_bytes() for name, file in APP_FILES.items()}
    plan = plan_from_apps(sha, built)
    # V3 installs only the published entry, so unlike the old bundle (skipped when the hub's
    # libraries already matched) a missing one cannot work.
    for name in PACKAGE_APPS:
        published = fetch_published(artifact_url(base, sha, name))
        if published is None:
            raise HubError(f"No bundle-artifacts entry for {name} at {sha}; v3 installs the built apps only from there")
        if published != built[name]:
            raise HubError(f"The published {name} differs from the one built from this checkout")
    result = deploy(transport, v3, mcp, {**plan, "baseUrl": base, "bundleBaseUrl": base}, operation_id("pr"))
    log(f"Installed {sha}: {json.dumps({k: result.get(k) for k in ('requestId', 'phase', 'hold', 'elapsedMs')})}")
    warn_if_slow_install(result)


def stray_basic_rules(transport, v3, *, attempts=3):
    """Ids of the Basic Rules a test created and lost: they have no label, so the hub lists them
    under their type name, or under no name when the app was never finished."""
    for attempt in range(attempts):
        try:
            listed = transport.call(v3, "hub_list_app_instances", {})
            break
        except OSError:
            if attempt + 1 == attempts:
                raise HubError("The app list could not be read, so unlabelled Basic Rules were not checked") from None
    if not isinstance(listed.get("apps"), list):
        raise HubError(listed.get("error") or "The watchdog returned no app list")
    return [app["id"] for app in listed["apps"]
            if str(app.get("type")).startswith("Basic Rule-") and (app.get("name") or app["type"]) == app["type"]]


def delete_stray_basic_rules(transport, v3):
    """By id: the purge applies a name prefix to devices, rooms, files and variables too."""
    answers = {}
    for app_id in stray_basic_rules(transport, v3):
        try:
            answers[app_id] = transport.call(v3, "hub_force_delete_app", {"id": app_id, "confirm": True}).get("error")
        except ToolError as error:
            answers[app_id] = str(error)
        except OSError:
            answers[app_id] = "the delete got no answer"  # the list read below decides
    left = stray_basic_rules(transport, v3) if answers else []
    log(f"Unlabelled Basic Rules: {len(answers)} found, {len(answers) - len(left)} deleted")
    if left:
        reasons = "; ".join(f"{app_id}: {answers.get(app_id) or 'still listed after its delete'}" for app_id in left)
        raise HubError(f"{len(left)} unlabelled Basic Rule(s) could not be deleted ({reasons})")


def purge_fixtures(transport, v3, *, interval=15, attempts=60):
    """Run the hub-local BAT_E2E_ sweep and return its finished result. A lost response or an
    in-flight marker is followed by asking again: v3 never starts a second sweep for the same
    prefix and serves a finished one from its cache."""
    for attempt in range(attempts):
        try:
            purged = transport.call(v3, "hub_purge_e2e_artifacts", {"confirm": True})
        except OSError:
            # The sweep outlives the relay timeout and keeps running on the hub.
            purged = None
        if purged is not None and not purged.get("inFlight") and not purged.get("busy"):
            log("Fixture purge: " + json.dumps({k: purged.get(k) for k in (
                "success", "cached", "deletedCount", "failedCount", "variablesDeletedCount",
                "variablesFailedCount", "otherDeleted", "otherFailed", "error")}))
            return purged
        if attempt + 1 < attempts:
            time.sleep(interval)
    raise HubError("The fixture purge did not report a finished sweep in time")


TEST_PROCESS_RE = r"tests/(e2e|sdk_conformance)_test\.py"


def _test_pids():
    found = subprocess.run(["pgrep", "-f", TEST_PROCESS_RE], capture_output=True, text=True, check=False)
    if found.returncode not in (0, 1):  # 1: no match
        raise OSError(f"pgrep exited {found.returncode}")
    return [int(pid) for pid in found.stdout.split() if int(pid) != os.getpid()]


def stop_test_processes(*, interrupt_s=15, terminate_s=5):
    """Stop a test run the cancel left running before the purge starts, so it creates nothing the
    purge has already passed over. A step that does not exec its suite leaves one: the runner signals
    only the step's own process. SIGINT first, so the suite's own cleanup runs; then SIGTERM, then
    SIGKILL."""
    if not _test_pids():
        log("No test process was left running after the cancel.")
        return
    for sig, wait_s in ((signal.SIGINT, interrupt_s), (signal.SIGTERM, terminate_s), (signal.SIGKILL, 0)):
        pids = _test_pids()
        if not pids:
            return
        log(f"Stopping {len(pids)} test process(es) still running after the cancel ({sig.name}).")
        for pid in pids:
            try:
                os.kill(pid, sig)
            except ProcessLookupError:
                pass
        until = time.monotonic() + wait_s
        while _test_pids() and time.monotonic() < until:
            time.sleep(0.5)
    if _test_pids():
        log("::warning::A test process survived SIGKILL; it may still write while the purge runs.")


def cancelled_teardown():
    """Best effort, never fails: the next run's prepare step releases anything left, and its teardown
    sweeps the unlabelled Basic Rules this one skips. Calls stop 110 s
    after this starts. With the sleeps that still fits the step's 3-minute timeout, and leaves the
    lease release its share of the five minutes GitHub gives a cancelled job."""
    transport = Transport(timeout=20)
    transport.deadline = time.monotonic() + 110
    try:
        stop_test_processes()
    except OSError as error:
        log(f"::warning::Could not stop the test processes the cancel left running: {error}")
    try:
        transport, v3, _mcp = endpoints(transport)
        clear_hold(transport, v3, interval=5, attempts=3,
                   settle=lambda t, url: wait_until_settled(t, url, interval=5, attempts=4))
        if purge_fixtures(transport, v3, interval=5, attempts=4).get("success") is not True:
            log("::warning::The purge reported failures; the fixtures were left for the next run.")
    except (HubError, ToolError, Unreadable) as error:
        log(f"::warning::The hold or the fixtures were left for the next run: {error}")
    except (OSError, ValueError, KeyError):
        log("::warning::The watchdog did not answer; the hold and the fixtures were left for the next run.")


def command_teardown(args):
    """Release the run's hold, purge its fixtures, then delete unlabelled Basic Rules, also after a
    purge that left something. The PR's package stays installed: the next run installs over it, and
    install-main restores main on demand."""
    if args.cancelled:
        cancelled_teardown()
        return
    transport, v3, _mcp = endpoints()
    clear_hold(transport, v3)
    purged = purge_fixtures(transport, v3)
    problems = [] if purged.get("success") is True else [purged.get("error") or "The fixture purge reported failures"]
    try:
        delete_stray_basic_rules(transport, v3)
    except HubError as error:
        problems.append(str(error))
    if problems:
        raise HubError(" ".join(problems))


def current_main_sha(repository):
    try:
        listing = subprocess.run(["git", "ls-remote", f"https://github.com/{repository}.git", "refs/heads/main"],
                                 capture_output=True, text=True, timeout=60, check=True).stdout
    except (OSError, subprocess.SubprocessError):
        listing = ""
    sha = listing.split()[0] if listing.split() else ""
    return sha if re.fullmatch(r"[0-9a-f]{40}", sha) else None


def command_install_main(_args):
    """Install main as it is now, for maintenance or to recover from a broken PR install."""
    transport, v3, mcp = endpoints()
    repository = os.environ["GITHUB_REPOSITORY"]
    base = f"https://raw.githubusercontent.com/{repository}"
    sha = current_main_sha(repository)
    if sha is None:
        raise HubError("Could not resolve main's current SHA")
    sources = {name: fetch(artifact_url(base, sha, name)) for name in PACKAGE_APPS}
    if None in sources.values():
        raise HubError(f"No published build of main at {sha}")
    plan = plan_from_apps(sha, sources)
    clear_hold(transport, v3)
    result = deploy(transport, v3, mcp, {**plan, "baseUrl": base, "bundleBaseUrl": base}, operation_id("main"))
    log(f"Installed main {sha}: {json.dumps({k: result.get(k) for k in ('requestId', 'phase', 'hold', 'elapsedMs')})}")


# The hub and both endpoints go dark while it installs and reboots; past this the job fails.
FIRMWARE_WAIT_S = 45 * 60
# After the new firmware answers, give the hub a minute to finish starting its apps.
FIRMWARE_SETTLE_S = 60
# A plain reboot had both endpoints answering again after 191 s in a live run; past this the job fails.
REBOOT_WAIT_S = 15 * 60
# How long the watchdog holds its window after a reboot request (its markExpectedDowntime for hub_reboot).
REBOOT_WINDOW_S = 600


def update_check(reply):
    """The hub's own update check from a hub_update_platform reply ({status, version, ...}).

    The watchdog returns it as the hub's raw reply text, which also carries the owner's account
    email: read only status and version from it, never print it.
    """
    raw = reply.get("checkForUpdate")
    try:
        check = json.loads(raw) if isinstance(raw, str) else raw
    except ValueError:
        check = None
    if not isinstance(check, dict) or not isinstance(check.get("status"), str):
        raise HubError("The firmware update reply carries no readable update check, so whether an install "
                       "started is unknown; check the hub before the next run")
    return check["status"], check.get("version")


def wait_for_hub(transport, mcp, goal, check, *, interval=30, wait_s=FIRMWARE_WAIT_S, settle_s=FIRMWARE_SETTLE_S):
    """Poll until `check` reports the goal reached and the MCP endpoint answers, then let the hub settle.

    `check` returns (reached, what the hub reports). An OSError from it is a hub that does not answer;
    an error the hub sends back is reported as such, and one that rejects the call ends the wait.
    """
    began = time.monotonic()
    while True:
        time.sleep(interval)
        elapsed = int(time.monotonic() - began)
        try:
            reached, state = check()
        except ToolError as error:
            if error.invalid:
                raise HubError(f"The hub rejected the check for coming back {goal}: {error}") from None
            reached, state = False, f"answering with an error ({error})"
        except OSError:
            reached, state = False, "not answering (installing or rebooting)"
        if reached:
            try:
                transport.probe(mcp)
            except OSError:
                state = f"{state}, the MCP server not answering yet"
            else:
                log(f"The hub is back {goal} and both endpoints answer ({elapsed}s); settling {settle_s}s")
                time.sleep(settle_s)
                return
        if elapsed >= wait_s:
            raise HubError(f"The hub did not come back {goal} within {wait_s // 60} min (hub {state})")
        log(f"Waiting for the hub to come back {goal} ({elapsed}s, hub {state})")


def wait_for_firmware(transport, v3, mcp, target):
    def check():
        version = transport.call(v3, "hub_get_info", {}).get("firmwareVersion")
        return version == target, f"reports {version}"

    wait_for_hub(transport, mcp, f"on firmware {target}", check)


def wait_for_reboot(transport, v3, mcp, requested):
    """Wait until the hub has restarted: its uptime is shorter than the time since `requested`."""
    def check():
        uptime = (transport.call(v3, "hub_get_metrics", {}).get("current") or {}).get("uptimeSeconds")
        if not isinstance(uptime, (int, float)):
            return False, f"reports no readable uptime ({uptime})"
        return uptime < time.monotonic() - requested, f"reports an uptime of {uptime}s"

    wait_for_hub(transport, mcp, "from its reboot", check, wait_s=REBOOT_WAIT_S)


def reboot(transport, v3, mcp):
    """Reboot the hub once and wait until it has restarted. Only for a hub with no update pending.

    The watchdog refuses a reboot for 25 minutes after any update check, in case an install started;
    force overrides that. A hub that accepts the reboot can go down before it answers, so an
    unanswered request is followed, never resent.
    """
    requested = time.monotonic()
    try:
        reply = transport.call(v3, "hub_reboot", {"confirm": True, "force": True})
    except ToolError as error:
        raise HubError(f"The hub refused the reboot: {error}") from None
    except OSError:
        reply = {"ambiguous": True}
    if reply.get("success") is not True and reply.get("ambiguous") is not True:
        raise HubError(f"The hub refused the reboot: {reply.get('error')}")
    log("Reboot requested; the hub goes dark until it restarts")
    wait_for_reboot(transport, v3, mcp, requested)


def command_firmware_update(args):
    """Ask the watchdog once to install a pending firmware update, and wait for it.

    The watchdog checks for an update first; with none pending the hub does nothing. The caller
    holds the lease, so nothing else runs on the hub meanwhile. A reboot that is already under way
    is waited out first, for every caller. With --reboot a hub that has no update pending is
    rebooted instead: an install already reboots it.
    """
    transport, v3, mcp = endpoints()
    clear_hold(transport, v3)  # v3 refuses the call while a deployment holds the hub
    before = transport.call(v3, "hub_get_info", {}).get("firmwareVersion")
    followed = False
    for _ in range(10 + 2 * REBOOT_WINDOW_S // 30):
        try:
            reply = transport.call(v3, "hub_update_platform", {"confirm": True})
        except ToolError as error:
            raise HubError(f"The hub refused the firmware update: {error}") from None
        except OSError:
            raise HubError("The firmware update request got no answer, so whether an install started is "
                           "unknown; it was not resent. Check the hub before the next run") from None
        if reply.get("refused") is True:
            # A reboot is already under way: follow it, so nothing starts or ends over a hub going down.
            status, _target = update_check(reply)
            if not followed:
                log(f"A reboot is under way: {reply.get('error')}")
                down_until = reply.get("expectedDownUntil")
                under_way_s = time.time() - (down_until / 1000 - REBOOT_WINDOW_S) if isinstance(down_until, (int, float)) else 0
                wait_for_reboot(transport, v3, mcp, time.monotonic() - max(0, under_way_s))
                followed = True
            if status == "NO_UPDATE_AVAILABLE":
                break
            # An update is pending: ask again once the watchdog's reboot window has closed.
            log("The watchdog still holds its reboot window; asking again for the pending update")
            time.sleep(30)
            continue
        if reply.get("busy") is not True:
            break
        log(f"A manual write ({reply.get('activeTool')}) is still running; nothing was scheduled, retrying")
        time.sleep(30)
    else:
        raise HubError("The watchdog stayed busy or kept its reboot window; the firmware update was not requested")
    status, target = update_check(reply)
    if status == "NO_UPDATE_AVAILABLE":
        log(f"Hub firmware {before} is current.")
        if followed:
            pass  # the hub has just restarted
        elif args.reboot and reply.get("success") is True:
            reboot(transport, v3, mcp)
        elif args.reboot:
            # The check said no update, but the request did not finish cleanly: an install may be running.
            raise HubError(f"Not rebooting: the update request did not finish cleanly ({reply.get('error')})")
        return
    if reply.get("success") is not True and reply.get("updateMayHaveStarted") is not True:
        raise HubError(f"The hub refused the firmware update: {reply.get('error')}")
    if status != "UPDATE_AVAILABLE" or not target:
        raise HubError(f"Unrecognised update check status {status}; check the hub before the next run")
    log(f"Installing firmware {target} (running {before}); the hub goes dark until it reboots")
    wait_for_firmware(transport, v3, mcp, str(target))


def command_endpoint(_args):
    _transport, v3, _mcp = endpoints()
    print(v3)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("prepare").set_defaults(run=command_prepare)
    deploy_pr = commands.add_parser("deploy-pr")
    deploy_pr.add_argument("--dist", required=True, help="directory holding the apps tools/build-release-app.py built")
    deploy_pr.set_defaults(run=command_deploy_pr)
    teardown = commands.add_parser("teardown")
    teardown.add_argument("--cancelled", action="store_true", help="the run was cancelled: best effort, never fails")
    teardown.set_defaults(run=command_teardown)
    commands.add_parser("install-main").set_defaults(run=command_install_main)
    firmware_update = commands.add_parser("firmware-update")
    firmware_update.add_argument("--reboot", action="store_true", help="reboot the hub when no update is pending")
    firmware_update.set_defaults(run=command_firmware_update)
    commands.add_parser("endpoint").set_defaults(run=command_endpoint)
    args = parser.parse_args(argv)
    try:
        args.run(args)
    except (HubError, ToolError, Unreadable) as error:
        raise SystemExit(f"::error::{error}") from None
    except (OSError, ValueError, KeyError) as error:
        # Never print the exception's text: it can carry an endpoint URL and its token. Its class
        # name carries neither and tells a connection failure from a missing input.
        raise SystemExit(f"::error::An endpoint or input was unavailable ({type(error).__name__}); no write was retried") from None


if __name__ == "__main__":
    main(sys.argv[1:])
