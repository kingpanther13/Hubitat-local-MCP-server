"""Exercise the watchdog v3 e2e client with a transport that never reaches a hub."""

import hashlib
import importlib.util
import io
import json
import re
import subprocess
import sys
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
PLAN = {"ref": "a" * 40, "libraries": []}
REAL_SLEEP = time.sleep


@pytest.fixture
def module(monkeypatch):
    spec = importlib.util.spec_from_file_location("watchdog_v3", ROOT / ".github/scripts/watchdog_v3.py")
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    monkeypatch.setattr(result.time, "sleep", lambda _seconds: None)
    return result


class Hub:
    """A scripted v3: `phases` is consumed one status read at a time; the last entry repeats."""

    def __init__(self, phases=("awaiting_verification",), *, lost_start=False, dead_main=False):
        self.calls = []
        self.phases = list(phases)
        self.lost_start = lost_start
        self.dead_main = dead_main
        self.started = []
        self.held = None
        self.info = {}
        self.start_replies = []
        self.release_replies = []
        self.instances = [{"id": 38, "parentId": None, "type": "MCP Rule Server", "disabled": False}]
        self.saved = [27]

    def probe(self, url):
        self.calls.append((url, "probe"))
        if self.started and url == "main" and self.dead_main:
            raise OSError("endpoint unavailable")

    def call(self, url, name, args):
        self.calls.append((url, name))
        if name == "hub_list_app_instances":
            return {"apps": [dict(item) for item in self.instances]}
        if name == "hub_update_package":
            self.started.append(args["requestId"])
            if self.lost_start:
                raise OSError("relay timeout")
            if self.start_replies:
                return self.start_replies.pop(0)
            return {"success": True, "requestId": args["requestId"], "phase": "queued"}
        if name == "hub_get_package_deployment":
            phase = self.phases.pop(0) if len(self.phases) > 1 else self.phases[0]
            return {"success": phase not in ("stopped", "interrupted"), "requestId": args["requestId"],
                    "phase": phase, "component": "MCP Rule Server", "hold": phase != "complete",
                    "error": "compile rejected" if phase == "stopped" else None}
        if name == "hub_set_package_deployment":
            if args.get("abandon"):
                assert args["writesSettled"] is True
                self.held = None
                return {"success": False, "requestId": args["requestId"], "phase": "abandoned", "hold": False}
            assert args["endpointVerified"] is True
            if self.release_replies:
                return self.release_replies.pop(0)
            return {"success": True, "requestId": args["requestId"], "phase": "complete", "hold": False}
        if name == "hub_get_info":
            return {"watchdogVersion": "3.2", "packageDeployment": self.held, **self.info}
        if name == "hub_list_apps":
            second = self.saved.pop(0) if len(self.saved) > 1 else self.saved[0]
            return {"apps": [{"id": 178, "namespace": "mcp", "name": "MCP Rule Server",
                              "lastModified": f"2026-12-29T01:51:{second:02}+0000"},
                             {"id": 179, "namespace": "mcp", "name": "MCP Rule",
                              "lastModified": "2026-12-29T01:48:40+0000"}]}
        raise AssertionError(name)

    def count(self, name):
        return sum(1 for _, called in self.calls if called == name)


def run(module, hub, **kwargs):
    return module.deploy(hub, "watchdog", "main", PLAN, "op", attempts=6, interval=0, **kwargs)


def test_lost_start_response_polls_the_same_operation_and_never_resubmits(module):
    hub = Hub(lost_start=True)
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op"]


def test_a_stopped_deployment_reports_the_hub_error_and_releases_nothing(module):
    hub = Hub(phases=["updating_app", "stopped"])
    with pytest.raises(module.HubError, match="compile rejected"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_a_dead_mcp_endpoint_after_install_keeps_the_hold_and_names_the_endpoint(module, monkeypatch):
    hub = Hub(dead_main=True)
    clock = iter(range(0, 100000, 400))
    monkeypatch.setattr(module.time, "monotonic", lambda: next(clock))
    with pytest.raises(module.HubError, match="the MCP server did not answer"):
        run(module, hub, wait_s=10**9)
    assert hub.count("hub_set_package_deployment") == 0


def test_a_slow_mcp_endpoint_is_waited_for_and_reported(module, capsys):
    hub = Hub()
    original = hub.probe
    failures = iter([True] * 4)

    def probe(url):
        if url == "main" and hub.started and next(failures, False):
            hub.calls.append((url, "probe"))
            raise OSError("no response from hub")
        original(url)

    hub.probe = probe
    assert run(module, hub)["phase"] == "complete"
    assert capsys.readouterr().out.count("waiting for the MCP server to answer") == 4


def test_a_changed_app_instance_refuses_the_release(module):
    hub = Hub()
    original = hub.call

    def call(url, name, args):
        if name == "hub_list_app_instances" and hub.started:
            hub.instances[0]["id"] = 99
        return original(url, name, args)

    hub.call = call
    with pytest.raises(module.HubError, match="instance"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_fixtures_deleted_during_a_deployment_do_not_block_the_release(module):
    """Test rules and child apps that disappear mid-deployment (a purge) do not block the release."""
    hub = Hub()
    hub.instances += [{"id": 501, "parentId": None, "type": "Rule-5.1", "disabled": False},
                      {"id": 502, "parentId": 38, "type": "MCP Rule", "disabled": False}]
    original = hub.call

    def call(url, name, args):
        if name == "hub_list_app_instances" and hub.started:
            hub.instances[:] = hub.instances[:1]
        return original(url, name, args)

    hub.call = call
    assert run(module, hub)["phase"] == "complete"


def test_a_disabled_mcp_server_refuses_the_release(module):
    hub = Hub()
    original = hub.call

    def call(url, name, args):
        if name == "hub_list_app_instances" and hub.started:
            hub.instances[0]["disabled"] = True
        return original(url, name, args)

    hub.call = call
    with pytest.raises(module.HubError, match="instance"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_status_for_another_operation_cannot_release_this_one(module):
    hub = Hub()
    original = hub.call

    def call(url, name, args):
        result = original(url, name, args)
        if name == "hub_get_package_deployment":
            result = {"success": False, "error": "No deployment with this requestId"}
        return result

    hub.call = call
    with pytest.raises(module.HubError, match="no record"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_an_awaiting_status_with_an_active_worker_is_not_acknowledged(module):
    hub = Hub()
    original = hub.call

    def call(url, name, args):
        result = original(url, name, args)
        if name == "hub_get_package_deployment":
            result["workerActive"] = True
        return result

    hub.call = call
    with pytest.raises(module.HubError, match=r"timed out at awaiting_verification \(MCP Rule Server\)"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_a_lost_release_response_keeps_polling_until_status_shows_complete(module):
    hub = Hub(phases=["awaiting_verification", "awaiting_verification", "complete"])
    original = hub.call

    def call(url, name, args):
        if name == "hub_set_package_deployment":
            hub.calls.append((url, name))
            raise OSError("relay timeout during the recheck")
        return original(url, name, args)

    hub.call = call
    assert run(module, hub)["phase"] == "complete"
    assert hub.count("hub_set_package_deployment") == 2
    assert hub.started == ["op"]


def test_a_refused_completion_is_retried_while_the_hold_stays(module):
    hub = Hub()
    hub.release_replies = [{"success": False, "phase": "awaiting_verification", "hold": True,
                            "error": "Could not read the installed library list; safety hold retained"}]
    assert run(module, hub)["phase"] == "complete"
    assert hub.count("hub_set_package_deployment") == 2


def test_a_hub_restart_mid_deployment_is_abandoned_and_redeployed_once(module):
    hub = Hub(phases=["updating_app", "interrupted", "awaiting_verification"])
    hub.held = {"requestId": "op", "phase": "interrupted", "hold": True, "workerActive": False}
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op", "op-retry"]


def test_a_second_interruption_is_not_retried_again(module):
    hub = Hub(phases=["interrupted"])
    hub.held = {"requestId": "op", "phase": "interrupted", "hold": True, "workerActive": False}
    with pytest.raises(module.HubError, match="restarted during the retried"):
        run(module, hub)
    assert hub.started == ["op", "op-retry"]


def test_a_busy_refusal_is_retried_because_nothing_was_scheduled(module):
    hub = Hub()
    hub.start_replies = [{"success": False, "busy": True, "activeTool": "hub_purge_e2e_artifacts"}] * 2
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op", "op", "op"]


def test_a_leftover_hold_is_released_once_before_resubmitting(module):
    hub = Hub()
    hub.held = {"requestId": "old", "phase": "stopped", "hold": True, "workerActive": False}
    hub.start_replies = [{"success": False, "heldRequestId": "old", "error": "held"}]
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op", "op"]
    assert hub.held is None


def test_any_other_refusal_fails_without_retrying(module):
    hub = Hub()
    hub.start_replies = [{"success": False, "error": "requestId is already bound to different inputs"}]
    with pytest.raises(module.HubError, match="already bound"):
        run(module, hub)
    assert hub.started == ["op"]


def test_clear_hold_does_nothing_without_a_hold(module):
    hub = Hub()
    hub.held = {"requestId": "done", "phase": "complete", "hold": False}
    assert module.clear_hold(hub, "watchdog", interval=0) is None
    assert hub.count("hub_set_package_deployment") == 0


@pytest.mark.parametrize("held", [
    {"requestId": "old", "phase": "stopped", "hold": True, "workerActive": False},
    {"requestId": "old", "phase": "interrupted", "hold": True, "workerActive": False},
    {"requestId": "old", "phase": "awaiting_verification", "hold": True, "workerActive": False},
    {"requestId": "old", "phase": "updating_app", "hold": True, "workerActive": True, "workerStale": True},
], ids=["stopped", "interrupted", "awaiting", "stale-worker"])
def test_clear_hold_abandons_a_resting_or_dead_operation_after_writes_settle(module, held):
    hub = Hub()
    hub.held = held
    assert module.clear_hold(hub, "watchdog", interval=0)["requestId"] == "old"
    assert hub.held is None
    assert hub.count("hub_list_apps") == 3
    # Too slow for the cloud relay on the test hub.
    assert hub.count("hub_get_source") == hub.count("hub_list_libraries") == 0


def test_clear_hold_waits_for_a_live_worker_and_never_abandons_it(module):
    hub = Hub()
    hub.held = {"requestId": "live", "phase": "updating_app", "hold": True, "workerActive": True}
    with pytest.raises(module.HubError, match="still running"):
        module.clear_hold(hub, "watchdog", interval=0, attempts=3)
    assert hub.count("hub_set_package_deployment") == 0


def test_settling_requires_a_quiet_stretch_after_the_last_save(module):
    hub = Hub()
    hub.saved = [7, 7, 8, 8, 8]
    module.wait_until_settled(hub, "watchdog", samples=3, interval=0)
    assert hub.count("hub_list_apps") == 5


def test_settling_gives_up_while_saves_keep_landing(module):
    hub = Hub()
    hub.saved = list(range(60))
    with pytest.raises(module.HubError, match="still in flight"):
        module.wait_until_settled(hub, "watchdog", samples=3, interval=0, attempts=5)


class Discovery:
    def __init__(self, version, instances, page, discovered="3.2"):
        self.version, self.instances, self.page, self.discovered = version, instances, page, discovered
        self.calls = []

    def call(self, url, name, args):
        self.calls.append((url, name))
        if name == "hub_get_info":
            return {"watchdogVersion": self.discovered if url == V3_URL else self.version}
        if name == "hub_list_app_instances":
            return {"apps": self.instances}
        if name == "hub_read_apps_code":
            assert args == {"tool": "hub_get_app_config", "args": {"appId": "48028"}}
            return self.page
        raise AssertionError(name)


V3_URL = "https://cloud.hubitat.com/api/0f0f0f0f-aaaa-bbbb-cccc-121212121212/apps/48028/mcp?access_token=abc-123"
V3_PAGE = {"page": {"sections": [{"paragraphs": [f"Cloud /mcp endpoint (token-in-query):{V3_URL}"]}]}}
# v3 may still run beside v3.2; only the v3.2 instance (named v3.1 before its update) may be picked.
V3_INSTANCE = [{"id": 48028, "type": "E2E Dead-Man Watchdog v3.2"}, {"id": 7, "type": "E2E Dead-Man Watchdog v3"},
               {"id": 38, "type": "MCP Rule Server"}]


@pytest.mark.parametrize("version", ["3.2", "3.1"])
def test_a_secret_already_pointing_at_the_watchdog_is_used_as_is(module, version):
    hub = Discovery(version, [], {})
    assert module.resolve_v3_url(hub, "main", "configured") == "configured"
    assert hub.calls == [("configured", "hub_get_info")]


@pytest.mark.parametrize("discovered", ["3.2", "3.1"])
def test_the_watchdog_is_discovered_from_its_app_page_while_the_secret_points_at_v3(module, tmp_path, discovered):
    hub = Discovery(3, V3_INSTANCE, V3_PAGE, discovered)
    cache = tmp_path / "endpoint"
    assert module.resolve_v3_url(hub, "main", "configured", cache) == V3_URL
    assert cache.read_text() == V3_URL
    hub.calls.clear()
    assert module.resolve_v3_url(hub, "main", "configured", cache) == V3_URL
    assert hub.calls == []


def test_a_watchdog_instance_still_named_v3_1_is_discovered(module, tmp_path):
    # Between the 3.2 source landing in the repo and the maintenance install, the hub still lists v3.1.
    instances = [{"id": 48028, "type": "E2E Dead-Man Watchdog v3.1"}, {"id": 7, "type": "E2E Dead-Man Watchdog v3"},
                 {"id": 38, "type": "MCP Rule Server"}]
    hub = Discovery(3, instances, V3_PAGE, "3.1")
    assert module.resolve_v3_url(hub, "main", "configured", tmp_path / "endpoint") == V3_URL


@pytest.mark.parametrize("instances,page,message", [
    ([], V3_PAGE, "found 0"),
    ([*V3_INSTANCE, {"id": 5, "type": "E2E Dead-Man Watchdog v3.1"}], V3_PAGE, "found 2"),
    (V3_INSTANCE, {"page": {}}, "exactly one endpoint"),
], ids=["not-installed", "duplicated", "no-endpoint-shown"])
def test_discovery_refuses_an_ambiguous_v3(module, instances, page, message):
    with pytest.raises(module.HubError, match=message):
        module.resolve_v3_url(Discovery(3, instances, page), "main", "configured")


def test_a_watchdog_answering_3_0_is_neither_used_nor_accepted_when_discovered(module):
    hub = Discovery("3.0", V3_INSTANCE, V3_PAGE, discovered="3.0")
    with pytest.raises(module.HubError, match=r"not watchdog v3\.2 or v3\.1"):
        module.resolve_v3_url(hub, "main", "configured")
    assert ("configured", "hub_list_app_instances") in hub.calls


BUILT = {"MCP Rule": b'definition(name: "MCP Rule")\n',
         "MCP Rule Server": 'definition(name: "MCP Rule Server")\n// café\n'.encode()}


def test_plan_hashes_the_exact_built_app_bytes(module):
    assert module.plan_from_apps("a" * 40, BUILT) == {
        "ref": "a" * 40,
        "libraries": [],
        "apps": [{"name": name, "sha256": hashlib.sha256(BUILT[name]).hexdigest()}
                 for name in ("MCP Rule", "MCP Rule Server")],
    }


@pytest.mark.parametrize("ref, sources", [
    ("main", BUILT),
    ("a" * 40, {"MCP Rule Server": BUILT["MCP Rule Server"]}),
], ids=["mutable-ref", "missing-app"])
def test_plan_rejects_mutable_refs_and_a_partial_build(module, ref, sources):
    with pytest.raises(ValueError):
        module.plan_from_apps(ref, sources)


def test_plan_rejects_a_parent_that_was_not_inlined(module):
    with pytest.raises(module.HubError, match="#include"):
        module.plan_from_apps("a" * 40, {**BUILT, "MCP Rule Server": b"definition()\n#include mcp.McpRoomsLib\n"})


def test_a_stopped_status_inside_an_error_envelope_keeps_its_details(module, monkeypatch):
    transport = module.Transport()
    monkeypatch.setattr(transport, "rpc", lambda *args: {
        "isError": True, "content": [{"type": "text", "text":
        '{"success":false,"phase":"stopped","requestId":"one","error":"compile rejected"}'}],
    })
    result = transport.call("v3", "hub_get_package_deployment", {"requestId": "one"})
    assert result["phase"] == "stopped" and result["error"] == "compile rejected"


@pytest.fixture
def cli(module, monkeypatch, tmp_path):
    """The CLI with its hub and GitHub edges replaced; records what it would have done."""
    hub = Hub()
    seen = {"deploys": [], "order": [], "follows": []}

    def endpoints(transport=None):
        seen["transport"] = transport
        return hub, "watchdog", "main"

    monkeypatch.setattr(module, "endpoints", endpoints)
    monkeypatch.setattr(module, "clear_hold", lambda *args, **kwargs: seen["order"].append("clear_hold"))
    monkeypatch.setattr(module, "_test_pids", list)

    def deploy(transport, v3, mcp, plan, request_id, **kwargs):
        seen["deploys"].append((plan, request_id))
        seen["order"].append("deploy")
        return {"requestId": request_id, "phase": "complete", "hold": False}

    def start(transport, v3, plan, request_id):
        seen["deploys"].append((plan, request_id))
        seen["order"].append("submit")
        return [("38", "MCP Rule Server", False)]

    def follow(transport, v3, mcp, plan, request_id, baseline, **kwargs):
        seen["follows"].append((request_id, baseline, kwargs))
        if seen.get("follow_error"):
            raise seen["follow_error"]
        return {"requestId": request_id, "phase": "complete", "hold": False}

    monkeypatch.setattr(module, "deploy", deploy)
    monkeypatch.setattr(module, "start", start)
    monkeypatch.setattr(module, "follow", follow)
    monkeypatch.setenv("RUNNER_TEMP", str(tmp_path))
    monkeypatch.setenv("GITHUB_REPOSITORY", "owner/repo")
    monkeypatch.setenv("GITHUB_RUN_ID", "77")
    monkeypatch.setenv("GITHUB_RUN_ATTEMPT", "2")
    monkeypatch.setenv("PR_RAW_BASE", "https://raw.githubusercontent.com/owner/repo")
    monkeypatch.setenv("PR_HEAD_SHA_RESOLVED", "c" * 40)
    dist = tmp_path / "dist"
    dist.mkdir()
    for name, data in BUILT.items():
        (dist / module.APP_FILES[name]).write_bytes(data)
    return module, hub, seen, dist


def purging(hub, seen, replies, kept=None):
    """Make the purge answer each of `replies` once (an exception is raised), recording the order.
    A force delete removes the app instance, except the ids in `kept`, which answer (or raise) as given there."""
    original = hub.call
    queue = list(replies)
    kept = kept or {}

    def call(url, name, args):
        if name == "hub_purge_e2e_artifacts":
            seen["order"].append("purge")
            reply = queue.pop(0)
            if isinstance(reply, Exception):
                raise reply
            return reply
        if name == "hub_force_delete_app":
            assert args["confirm"] is True
            seen["order"].append(f"delete {args['id']}")
            if args["id"] in kept:
                if isinstance(kept[args["id"]], Exception):
                    raise kept[args["id"]]
                return kept[args["id"]]
            hub.instances = [app for app in hub.instances if app["id"] != args["id"]]
            return {"success": True}
        return original(url, name, args)

    hub.call = call


def test_teardown_releases_the_hold_purges_and_installs_nothing(cli, monkeypatch):
    module, hub, seen, _dist = cli
    purging(hub, seen, [{"success": True, "deletedCount": 3}])
    module.main(["teardown"])
    assert seen["order"] == ["clear_hold", "purge"]
    assert seen["deploys"] == []


# Rows as hub_list_app_instances gives them: an unlabelled Basic Rule carries its type as its name, one
# never finished an empty name.
BASIC_RULES = [{"id": 4, "name": "Basic Rules", "type": "Basic Rules"},
               {"id": 51, "name": "Basic Rule-1.0", "type": "Basic Rule-1.0"},
               {"id": 52, "name": "Porch light at dusk", "type": "Basic Rule-1.0"},
               {"id": 53, "name": "", "type": "Basic Rule-1.0"},
               {"id": 54, "name": "Basic Rule-1.0", "type": "Rule-5.1"}]


@pytest.mark.parametrize("purged", [{"success": True}, {"success": False, "error": "2 app(s) left"}])
def test_teardown_deletes_only_unlabelled_basic_rules_also_after_a_purge_that_left_something(cli, purged):
    module, hub, seen, _dist = cli
    hub.instances = [dict(app) for app in BASIC_RULES]
    purging(hub, seen, [purged])
    if purged["success"]:
        module.main(["teardown"])
    else:
        with pytest.raises(SystemExit, match="2 app"):
            module.main(["teardown"])
    assert seen["order"] == ["clear_hold", "purge", "delete 51", "delete 53"]
    assert [app["id"] for app in hub.instances] == [4, 52, 54]


@pytest.mark.parametrize("answer, reason", [
    (lambda module: {"success": False, "error": "Force-delete did not confirm (status=500)"}, "Force-delete did not confirm (status=500)"),
    (lambda module: {"success": True}, "still listed after its delete"),
    (lambda module: module.ToolError("Tool error: refused"), "Tool error: refused"),
    (lambda module: OSError("https://cloud.hubitat.com/api/x/apps/1/mcp?access_token=secret"), "the delete got no answer"),
])
def test_teardown_names_the_unlabelled_basic_rule_that_stays_and_why(cli, answer, reason):
    module, hub, seen, _dist = cli
    hub.instances = [dict(app) for app in BASIC_RULES]
    purging(hub, seen, [{"success": True}], kept={53: answer(module)})
    with pytest.raises(SystemExit, match=re.escape(f"1 unlabelled Basic Rule(s) could not be deleted (53: {reason})")):
        module.main(["teardown"])


def test_teardown_fails_the_job_when_the_app_list_cannot_be_read(cli):
    module, hub, seen, _dist = cli
    purging(hub, seen, [{"success": True}])
    answering(hub, "hub_list_app_instances", [{"success": False, "error": "empty response from /hub2/appsList"}])
    with pytest.raises(SystemExit, match="empty response"):
        module.main(["teardown"])


def test_teardown_waits_out_a_lost_response_and_a_running_sweep(cli, monkeypatch):
    module, hub, seen, _dist = cli
    monkeypatch.setattr(module.time, "sleep", lambda s: None)
    purging(hub, seen, [OSError("relay timeout"), {"success": True, "inFlight": True},
                        {"success": True, "cached": True, "deletedCount": 4}])
    module.main(["teardown"])
    assert seen["order"] == ["clear_hold", "purge", "purge", "purge"]


def test_teardown_fails_the_job_when_the_purge_leaves_fixtures(cli, capsys):
    module, hub, seen, _dist = cli
    purging(hub, seen, [{"success": False, "error": "Purge of BAT_E2E_* completed with failures: 2 app(s)"}])
    with pytest.raises(SystemExit, match="2 app"):
        module.main(["teardown"])


def test_teardown_fails_when_the_sweep_never_reports_finished(cli, monkeypatch):
    module, hub, seen, _dist = cli
    monkeypatch.setattr(module.time, "sleep", lambda s: None)
    purging(hub, seen, [{"success": True, "inFlight": True}] * 60)
    with pytest.raises(SystemExit, match="did not report a finished sweep"):
        module.main(["teardown"])


def test_a_cancelled_teardown_releases_its_hold_and_purges(cli):
    module, hub, seen, _dist = cli
    purging(hub, seen, [{"success": True, "deletedCount": 1}])
    module.main(["teardown", "--cancelled"])
    assert seen["order"] == ["clear_hold", "purge"]
    assert seen["deploys"] == []


def test_a_cancelled_teardown_warns_when_the_purge_reports_failures(cli, capsys):
    module, hub, seen, _dist = cli
    purging(hub, seen, [{"success": False, "error": "1 app(s)"}])
    module.main(["teardown", "--cancelled"])
    assert "left for the next run" in capsys.readouterr().out


def test_a_run_cancelled_mid_install_leaves_the_hold_and_does_not_fail(cli, monkeypatch, capsys):
    module, hub, _seen, _dist = cli

    def still_running(*args, **kwargs):
        raise module.HubError("A package deployment is still running on the hub")

    monkeypatch.setattr(module, "clear_hold", still_running)
    hub.call = lambda url, name, args: pytest.fail("nothing may be written while the worker runs")
    module.main(["teardown", "--cancelled"])
    out = capsys.readouterr().out
    assert "left for the next run" in out
    assert "A package deployment is still running on the hub" in out


def test_a_cancelled_teardown_never_fails_when_the_watchdog_cannot_be_reached(cli, monkeypatch, capsys):
    module, _hub, _seen, _dist = cli

    def unreachable(*args, **kwargs):
        raise OSError("https://cloud.hubitat.com/api/x/apps/1/mcp?access_token=secret")

    monkeypatch.setattr(module, "clear_hold", unreachable)
    module.main(["teardown", "--cancelled"])
    out = capsys.readouterr().out
    assert "left for the next run" in out
    assert "secret" not in out


def test_a_response_cut_off_mid_body_is_a_lost_response(module, monkeypatch):
    def cut_off(request, timeout):
        raise module.http.client.IncompleteRead(b"{")

    monkeypatch.setattr(module.urllib.request, "urlopen", cut_off)
    with pytest.raises(OSError, match="usable response"):
        module.Transport().rpc("https://hub.invalid/mcp", "tools/list", {})


def test_a_spent_time_budget_fails_calls_as_lost_responses_without_sending(module, monkeypatch):
    sent = []
    monkeypatch.setattr(module.urllib.request, "urlopen", lambda request, timeout: sent.append(timeout))
    transport = module.Transport(timeout=20)
    transport.deadline = module.time.monotonic() - 1
    with pytest.raises(OSError, match="time budget"):
        transport.rpc("https://hub.invalid/mcp", "tools/list", {})
    assert sent == []


def test_a_cancelled_teardown_stops_a_leftover_test_process_before_it_purges(cli, monkeypatch):
    module, hub, seen, _dist = cli
    running = [4437]

    def kill(pid, sig):
        seen["order"].append(f"kill {pid} {sig.name}")
        running.clear()

    monkeypatch.setattr(module, "_test_pids", lambda: list(running))
    monkeypatch.setattr(module.os, "kill", kill)
    purging(hub, seen, [{"success": True}])
    module.main(["teardown", "--cancelled"])
    assert seen["order"] == ["kill 4437 SIGINT", "clear_hold", "purge"]


class Clock:
    """Time that moves only when the code sleeps."""

    def __init__(self, module, monkeypatch):
        self.now = 1000.0
        monkeypatch.setattr(module.time, "monotonic", lambda: self.now)
        monkeypatch.setattr(module.time, "sleep", self.advance)

    def advance(self, seconds):
        self.now += seconds


@pytest.mark.parametrize("dies_on, after_s, expected", [
    ("SIGINT", 10, [("SIGINT", 0)]),
    ("SIGTERM", 2, [("SIGINT", 0), ("SIGTERM", 15)]),
    ("SIGKILL", 0, [("SIGINT", 0), ("SIGTERM", 15), ("SIGKILL", 20)]),
    (None, 0, [("SIGINT", 0), ("SIGTERM", 15), ("SIGKILL", 20)]),
], ids=["cleans-up-on-sigint", "ends-on-sigterm", "needs-sigkill", "survives-sigkill"])
def test_each_signal_gets_its_grace_period_before_the_next(module, monkeypatch, capsys, dies_on, after_s, expected):
    clock = Clock(module, monkeypatch)
    sent = []

    def pids():
        gone = any(name == dies_on and clock.now >= 1000 + at + after_s for name, at in sent)
        return [] if gone else [4437]

    monkeypatch.setattr(module, "_test_pids", pids)
    monkeypatch.setattr(module.os, "kill", lambda pid, sig: sent.append((sig.name, clock.now - 1000)))
    module.stop_test_processes()
    assert sent == expected
    assert ("survived SIGKILL" in capsys.readouterr().out) == (dies_on is None)


def test_a_finished_suite_is_left_alone(module, monkeypatch, capsys):
    monkeypatch.setattr(module, "_test_pids", list)
    monkeypatch.setattr(module.os, "kill", lambda pid, sig: pytest.fail("nothing to stop"))
    module.stop_test_processes()
    assert "No test process was left running" in capsys.readouterr().out


@pytest.mark.parametrize("code, stdout, expected", [(0, "4437\n", [4437]), (1, "", []), (2, "", None), (3, "", None)])
def test_a_failed_pgrep_is_not_read_as_nothing_left(module, monkeypatch, code, stdout, expected):
    monkeypatch.setattr(module.subprocess, "run",
                        lambda argv, **kwargs: subprocess.CompletedProcess(argv, code, stdout, ""))
    if expected is None:
        with pytest.raises(OSError, match=f"pgrep exited {code}"):
            module._test_pids()
    else:
        assert module._test_pids() == expected


@pytest.mark.parametrize("fails", [False, True], ids=["stopped", "stop-failed"])
def test_a_cancelled_teardown_budgets_from_its_start_and_survives_a_failed_stop(cli, monkeypatch, capsys, fails):
    module, hub, seen, _dist = cli
    clock = Clock(module, monkeypatch)

    def stop():
        clock.advance(20)
        if fails:
            raise FileNotFoundError("pgrep")

    monkeypatch.setattr(module, "stop_test_processes", stop)
    purging(hub, seen, [{"success": True}])
    module.main(["teardown", "--cancelled"])
    assert seen["order"] == ["clear_hold", "purge"]
    assert seen["transport"].deadline == 1000 + 110
    assert ("Could not stop the test processes" in capsys.readouterr().out) == fails


def test_a_cancelled_teardown_survives_a_watchdog_that_never_answers(module, monkeypatch, capsys):
    timeouts = []

    def dead(request, timeout):
        timeouts.append(timeout)
        raise OSError("https://hub.invalid/mcp?access_token=secret")

    monkeypatch.setattr(module, "_test_pids", list)
    monkeypatch.setattr(module.urllib.request, "urlopen", dead)
    monkeypatch.delenv("RUNNER_TEMP", raising=False)
    monkeypatch.setenv("MCP_URL", "https://hub.invalid/mcp")
    monkeypatch.setenv("WATCHDOG_URL", "https://hub.invalid/watchdog")
    module.main(["teardown", "--cancelled"])
    out = capsys.readouterr().out
    assert "left for the next run: The configured watchdog endpoint does not answer" in out
    assert "secret" not in out
    assert timeouts == [20]


def test_a_cancelled_teardown_survives_an_endpoint_cache_cut_off_mid_write(module, monkeypatch, tmp_path, capsys):
    (tmp_path / "watchdog-v3-1-endpoint").touch()
    monkeypatch.setattr(module, "_test_pids", list)
    monkeypatch.setenv("RUNNER_TEMP", str(tmp_path))
    monkeypatch.setenv("MCP_URL", "https://hub.invalid/mcp")
    monkeypatch.setenv("WATCHDOG_URL", "https://hub.invalid/watchdog")
    module.main(["teardown", "--cancelled"])
    assert "were left for the next run" in capsys.readouterr().out


def test_an_uncancelled_teardown_never_stops_processes(cli, monkeypatch):
    module, hub, seen, _dist = cli
    monkeypatch.setattr(module, "stop_test_processes", lambda **_: pytest.fail("only a cancelled run stops processes"))
    purging(hub, seen, [{"success": True}])
    module.main(["teardown"])


def test_a_real_leftover_suite_gets_sigint_and_runs_its_own_cleanup(module, monkeypatch, tmp_path):
    script = tmp_path / "tests" / "e2e_test.py"
    script.parent.mkdir()
    ready, cleaned = tmp_path / "ready", tmp_path / "cleaned"
    script.write_text(
        # A shell's background job starts with SIGINT ignored, and the stand-in would inherit that.
        "import signal, sys, time\nsignal.signal(signal.SIGINT, signal.default_int_handler)\n"
        f"try:\n    open({str(ready)!r}, 'w').close()\n    time.sleep(60)\n"
        f"except KeyboardInterrupt:\n    open({str(cleaned)!r}, 'w').close(); sys.exit(130)\n")
    monkeypatch.setattr(module, "TEST_PROCESS_RE", re.escape(str(script)))
    monkeypatch.setattr(module.time, "sleep", REAL_SLEEP)
    child = subprocess.Popen([sys.executable, str(script)])
    try:
        for _ in range(100):
            if ready.exists():
                break
            REAL_SLEEP(0.1)
        assert ready.exists(), "the stand-in suite never started"
        assert module._test_pids() == [child.pid]
        module.stop_test_processes(interrupt_s=10, terminate_s=2)
        assert child.wait(5) == 130
        assert cleaned.exists()
        assert module._test_pids() == []
    finally:
        child.kill()


def serving(module, urls, overrides=None):
    """A fetch that serves the built apps from bundle-artifacts, recording each URL it was asked for."""
    by_file = {module.APP_FILES[name]: data for name, data in BUILT.items()}
    overrides = overrides or {}

    def fetch(url, **kwargs):
        urls.append(url)
        name = url.rsplit("/", 1)[-1]
        return overrides.get(name, by_file.get(name))
    return fetch


def test_install_main_deploys_main_as_it_is_now_after_releasing_the_hold(cli, monkeypatch):
    module, _hub, seen, _dist = cli
    urls = []
    monkeypatch.setattr(module, "current_main_sha", lambda repository: "d" * 40)
    monkeypatch.setattr(module, "fetch", serving(module, urls))
    module.main(["install-main"])
    assert seen["order"] == ["clear_hold", "deploy"]
    plan, request_id = seen["deploys"][0]
    assert plan["ref"] == "d" * 40 and request_id == "e2e-77-2-main"
    assert plan["baseUrl"] == plan["bundleBaseUrl"] == "https://raw.githubusercontent.com/owner/repo"
    assert plan["apps"] == module.plan_from_apps("d" * 40, BUILT)["apps"]
    assert all(url.startswith("https://raw.githubusercontent.com/owner/repo/bundle-artifacts/shas/" + "d" * 40 + "/")
               for url in urls)


@pytest.mark.parametrize("sha, missing, message", [
    (None, None, "Could not resolve main"),
    ("d" * 40, "hubitat-mcp-server.groovy", "No published build of main"),
], ids=["no-sha", "no-build"])
def test_install_main_refuses_without_a_published_main(cli, monkeypatch, sha, missing, message):
    module, _hub, seen, _dist = cli
    monkeypatch.setattr(module, "current_main_sha", lambda repository: sha)
    monkeypatch.setattr(module, "fetch", serving(module, [], {missing: None}))
    with pytest.raises(SystemExit, match=message):
        module.main(["install-main"])
    assert seen["deploys"] == []


def test_pr_install_requires_the_published_apps_to_equal_the_checkout_build(cli, monkeypatch):
    module, _hub, seen, dist = cli
    monkeypatch.setattr(module, "fetch", serving(module, [], {"hubitat-mcp-server.groovy": b"different bytes"}))
    with pytest.raises(SystemExit, match="differs from the one built"):
        module.main(["deploy-pr", "--dist", str(dist)])
    assert seen["deploys"] == []


def test_pr_install_deploys_the_head_sha_from_the_base_repository(cli, monkeypatch):
    module, _hub, seen, dist = cli
    urls = []
    monkeypatch.setattr(module, "fetch", serving(module, urls))
    module.main(["deploy-pr", "--dist", str(dist)])
    plan, request_id = seen["deploys"][0]
    base = "https://raw.githubusercontent.com/owner/repo/bundle-artifacts/shas/" + "c" * 40
    assert urls == [f"{base}/hubitat-mcp-rule.groovy", f"{base}/hubitat-mcp-server.groovy"]
    assert plan["ref"] == "c" * 40 and request_id == "e2e-77-2-pr"
    assert plan["libraries"] == [] and [app["name"] for app in plan["apps"]] == ["MCP Rule", "MCP Rule Server"]


def test_pr_install_waits_for_the_publish_then_refuses_without_it(cli, monkeypatch):
    module, _hub, seen, dist = cli
    urls = []
    monkeypatch.setattr(module, "fetch", serving(module, urls, {"hubitat-mcp-rule.groovy": None}))
    with pytest.raises(SystemExit, match="No bundle-artifacts entry for MCP Rule at"):
        module.main(["deploy-pr", "--dist", str(dist)])
    assert len(urls) == 30 and seen["deploys"] == []


def test_pr_install_picks_up_an_entry_published_while_it_waits(cli, monkeypatch):
    module, _hub, seen, dist = cli
    urls = []
    late = serving(module, urls)
    monkeypatch.setattr(module, "fetch", lambda url, **kwargs: late(url) if len(urls) >= 3 else urls.append(url))
    module.main(["deploy-pr", "--dist", str(dist)])
    assert len(seen["deploys"]) == 1


def test_prepare_releases_a_leftover_hold_and_takes_no_backup(cli):
    module, hub, seen, _dist = cli
    module.main(["prepare"])
    assert seen["order"] == ["clear_hold"]
    assert hub.count("hub_create_backup") == 0


def test_prepare_still_releases_a_hold_when_the_mcp_endpoint_check_gets_no_answer(cli, capsys):
    module, hub, seen, _dist = cli
    original = hub.call

    def call(url, name, args):
        if name == "hub_get_info" and args.get("peer"):
            raise OSError("relay timeout")
        return original(url, name, args)

    hub.call = call
    module.main(["prepare"])
    assert seen["order"] == ["clear_hold"]
    assert "::warning::The MCP endpoint check got no answer" in capsys.readouterr().out


MAIN_URL = "https://cloud.hubitat.com/api/0f0f0f0f-aaaa-bbbb-cccc-121212121212/apps/38/mcp?access_token=t-1"


class AccessHub:
    def __init__(self, reply):
        self.reply, self.calls = reply, []

    def call(self, url, name, args):
        self.calls.append((name, args))
        if isinstance(self.reply, Exception):
            raise self.reply
        return self.reply


def test_prepare_turns_both_mcp_endpoints_back_on_after_releasing_the_hold(cli, monkeypatch, capsys):
    module, hub, seen, _dist = cli
    original = hub.call

    def call(url, name, args):
        if name == "hub_update_mcp_settings":
            seen["order"].append(("access", args))
            return {"success": True, "changed": True}
        return original(url, name, args)

    hub.call = call
    monkeypatch.setattr(module, "endpoints", lambda: (hub, "watchdog", MAIN_URL))
    module.main(["prepare"])
    assert seen["order"] == ["clear_hold", ("access", {"appId": "38", "settings": {"enableLocalAccess": True, "enableCloudAccess": True}, "confirm": True})]
    assert "endpoints back on" in capsys.readouterr().out


@pytest.mark.parametrize("reply", [
    OSError("Endpoint did not return a usable response"),
    {"success": False, "error": "Could not verify the MCP server's installed-app identity and settings page."},
])
def test_restoring_mcp_access_only_warns_when_it_fails(module, capsys, reply):
    hub = AccessHub(reply)
    module.restore_mcp_access(hub, "watchdog", MAIN_URL)
    assert len(hub.calls) == 1
    out = capsys.readouterr().out
    assert "::warning::" in out and "access_token" not in out


def test_restoring_mcp_access_needs_an_app_id(module, capsys):
    hub = AccessHub({"success": True})
    module.restore_mcp_access(hub, "watchdog", "main")
    assert hub.calls == []
    assert "::warning::MCP_URL names no app ID" in capsys.readouterr().out


def test_an_endpoint_failure_never_prints_the_exception(cli, monkeypatch):
    module, _hub, _seen, _dist = cli

    def endpoints():
        raise OSError("https://cloud.hubitat.com/api/x/apps/1/mcp?access_token=secret")

    monkeypatch.setattr(module, "endpoints", endpoints)
    with pytest.raises(SystemExit) as failure:
        module.main(["prepare"])
    assert "secret" not in str(failure.value)


def answering(hub, tool, replies):
    """Make `tool` answer (or raise) each of `replies` once, then behave as the fake normally does."""
    original = hub.call
    queue = list(replies)

    def call(url, name, args):
        reply = queue.pop(0) if name == tool and queue else None
        if reply is None:
            return original(url, name, args)
        hub.calls.append((url, name))
        if isinstance(reply, Exception):
            raise reply
        return reply

    hub.call = call


def test_a_failed_instance_read_after_the_install_is_retried_not_fatal(module):
    """v3 answers a failed loopback read with success:false; that is a retry, not an identity change."""
    hub = Hub()
    original = hub.call
    failures = [{"success": False, "error": "empty response from /hub2/appsList"}]

    def call(url, name, args):
        if name == "hub_list_app_instances" and hub.started and failures:
            return failures.pop()
        return original(url, name, args)

    hub.call = call
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op"]


def test_an_unreadable_instance_list_names_the_hubs_reason(module):
    hub = Hub()
    answering(hub, "hub_list_app_instances", [{"success": False, "error": "empty response from /hub2/appsList"}])
    with pytest.raises(module.Unreadable, match="empty response from /hub2/appsList"):
        module.instance_snapshot(hub, "watchdog")


UNREADABLE_APP_LISTS = [
    ({"apps": [], "note": "Empty response from hub API"}, "Empty response from hub API"),
    ({"apps": [{"id": 178, "namespace": "mcp", "name": "MCP Rule Server"},
               {"id": 179, "namespace": "mcp", "name": "MCP Rule"}]}, "no save time for MCP Rule"),
    (OSError("Endpoint did not return a usable response"), "did not return a usable response"),
]


@pytest.mark.parametrize("reply,reason", UNREADABLE_APP_LISTS, ids=["empty", "no-save-time", "no-answer"])
def test_settling_resamples_after_a_read_the_hub_could_not_serve(module, reply, reason):
    hub = Hub()
    answering(hub, "hub_list_apps", [None, None, reply])
    module.wait_until_settled(hub, "watchdog", samples=3, interval=0)
    assert hub.count("hub_list_apps") == 6


@pytest.mark.parametrize("good_reads", [0, 2], ids=["every-read", "one-between-good-ones"])
@pytest.mark.parametrize("reply,reason", UNREADABLE_APP_LISTS, ids=["empty", "no-save-time", "no-answer"])
def test_settling_names_the_failed_read_instead_of_a_write_in_flight(module, reply, reason, good_reads):
    hub = Hub()
    answering(hub, "hub_list_apps", [None] * good_reads + [reply] * (1 if good_reads else 5))
    with pytest.raises(module.HubError, match=f"at rest: .*{reason}"):
        module.wait_until_settled(hub, "watchdog", samples=3, interval=0, attempts=5)


def test_dropped_status_reads_are_polled_through_without_resubmitting(module):
    hub = Hub(phases=["updating_app", "awaiting_verification"])
    answering(hub, "hub_get_package_deployment", [OSError("relay timeout"), None, OSError("relay timeout")])
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == ["op"]


def test_a_start_the_hub_rejects_reports_its_reason_at_once(module):
    hub = Hub()
    answering(hub, "hub_update_package", [module.ToolError(
        "Invalid params: libraries must contain the expected name and SHA-256", invalid=True)])
    with pytest.raises(module.HubError, match="Deployment refused: Invalid params: libraries"):
        run(module, hub)
    assert hub.count("hub_get_package_deployment") == 0


def test_a_start_that_threw_on_the_hub_is_followed_by_reading_status(module, capsys):
    hub = Hub()
    answering(hub, "hub_update_package", [module.ToolError("Tool error: scheduler unavailable")])
    assert run(module, hub)["phase"] == "complete"
    assert hub.started == []
    assert "the start request failed on the hub (Tool error: scheduler unavailable)" in capsys.readouterr().out


def test_a_release_that_fails_on_the_hub_says_so_and_is_retried(module, capsys):
    hub = Hub()
    answering(hub, "hub_set_package_deployment", [module.ToolError("Tool error: Could not persist deployment stage")])
    assert run(module, hub)["phase"] == "complete"
    assert "the release failed on the hub (Tool error: Could not persist deployment stage)" in capsys.readouterr().out


def test_a_worker_that_went_silent_stops_the_wait_and_names_where(module):
    hub = Hub(phases=["updating_app"])
    original = hub.call

    def call(url, name, args):
        result = original(url, name, args)
        if name == "hub_get_package_deployment":
            result.update(workerActive=True, workerStale=True)
        return result

    hub.call = call
    with pytest.raises(module.HubError, match=r"went silent in updating_app \(MCP Rule Server\)"):
        run(module, hub)
    assert hub.count("hub_set_package_deployment") == 0


def test_requests_carry_the_protocol_headers_and_meta_the_server_requires(module, monkeypatch):
    # The server refuses a request without its version header (except initialize) and a modern
    # request without params._meta, so the watchdog's probe would fail against current builds.
    sent = []

    def urlopen(request, timeout):
        sent.append((dict(request.header_items()), module.json.loads(request.data)))
        return io.BytesIO(b'{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"{}"}]}}')

    monkeypatch.setattr(module.urllib.request, "urlopen", urlopen)
    transport = module.Transport()
    transport.rpc("https://hub.invalid/mcp", "tools/call", {"name": "hub_get_info", "arguments": {}})
    transport.rpc("https://hub.invalid/mcp", "initialize", {"protocolVersion": "2025-11-25"})
    (call_headers, call_body), (init_headers, init_body) = sent
    assert call_headers["Mcp-protocol-version"] == "2026-07-28"
    assert call_headers["Mcp-method"] == "tools/call" and call_headers["Mcp-name"] == "hub_get_info"
    assert call_body["params"]["_meta"]["io.modelcontextprotocol/protocolVersion"] == "2026-07-28"
    assert call_body["params"]["_meta"]["io.modelcontextprotocol/clientCapabilities"] == {}
    assert "Mcp-protocol-version" not in init_headers and "_meta" not in init_body["params"]


def test_a_json_rpc_error_carries_the_hubs_message(module, monkeypatch):
    body = b'{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"Invalid params: ref"}}'
    monkeypatch.setattr(module.urllib.request, "urlopen", lambda request, timeout: io.BytesIO(body))
    with pytest.raises(module.ToolError, match="Invalid params: ref") as failure:
        module.Transport().rpc("https://hub.invalid/mcp", "tools/call", {})
    assert failure.value.invalid


def test_a_tool_that_threw_is_a_hub_failure_not_a_lost_response(module, monkeypatch):
    transport = module.Transport()
    monkeypatch.setattr(transport, "rpc", lambda *args: {
        "isError": True, "content": [{"type": "text", "text": "Tool error: boom"}]})
    with pytest.raises(module.ToolError, match="boom") as failure:
        transport.call("v3", "hub_update_package", {})
    assert not failure.value.invalid


def test_only_a_404_means_the_bundle_does_not_exist(module, monkeypatch):
    def failing(code):
        def urlopen(url, timeout):
            raise module.urllib.error.HTTPError(url, code, "nope", None, None)
        return urlopen

    monkeypatch.setattr(module.urllib.request, "urlopen", failing(404))
    assert module.fetch("https://example.invalid/bundle.zip", interval=0) is None
    monkeypatch.setattr(module.urllib.request, "urlopen", failing(503))
    with pytest.raises(module.HubError, match="HTTP 503"):
        module.fetch("https://example.invalid/bundle.zip", interval=0)


def test_an_unresolvable_main_is_none(module, monkeypatch):
    def no_network(*args, **kwargs):
        raise module.subprocess.SubprocessError("no network")

    monkeypatch.setattr(module.subprocess, "run", no_network)
    assert module.current_main_sha("owner/repo") is None


def test_a_discovered_endpoint_is_masked_before_it_is_first_used(module, monkeypatch, capsys):
    """Until the secret points at v3, the discovered URL is not a GitHub secret: the mask is its only cover."""
    monkeypatch.setenv("GITHUB_ACTIONS", "true")
    hub = Discovery(2, V3_INSTANCE, V3_PAGE)
    original = hub.call
    printed_before_use = []

    def call(url, name, args):
        if url == V3_URL:
            printed_before_use.append(capsys.readouterr().out)
        return original(url, name, args)

    hub.call = call
    module.resolve_v3_url(hub, "main", "configured")
    assert printed_before_use == [f"::add-mask::{V3_URL}\n::add-mask::abc-123\n"]


def test_the_endpoint_command_prints_the_url_as_its_last_line(cli, capsys):
    """mcp_watchdog_deploy.sh takes the last stdout line as WATCHDOG_URL."""
    module, _hub, _seen, _dist = cli
    module.main(["endpoint"])
    assert capsys.readouterr().out.splitlines()[-1] == "watchdog"


def test_status_reads_that_never_answer_are_bounded_by_time_not_only_by_attempts(module, monkeypatch):
    hub = Hub()
    answering(hub, "hub_get_package_deployment", [OSError("relay timeout")] * 50)
    clock = iter(range(0, 100000, 70))
    monkeypatch.setattr(module.time, "monotonic", lambda: next(clock))
    with pytest.raises(module.HubError, match="timed out at no status was ever read"):
        module.deploy(hub, "watchdog", "main", PLAN, "op", attempts=50, interval=0, wait_s=300)
    assert hub.count("hub_get_package_deployment") < 10


@pytest.mark.parametrize("elapsed, warned", [(398_000, False), (420_000, False), (421_000, True), (None, False)])
def test_a_slow_package_install_is_flagged_as_a_warning(module, capsys, elapsed, warned):
    module.warn_if_slow_install({"elapsedMs": elapsed})
    assert ("::warning::The package install took" in capsys.readouterr().out) == warned



def firmware(hub, seen, applies, versions=()):
    """Script the firmware calls: each list is consumed one call at a time; an Exception entry is raised."""
    original, queues = hub.call, {"apply": list(applies), "version": list(versions)}

    def answer(kind):
        reply = queues[kind].pop(0)
        if isinstance(reply, Exception):
            raise reply
        return reply

    def call(url, name, args):
        if name == "hub_update_platform":
            assert args == {"confirm": True}
            seen["order"].append("apply")
            return answer("apply")
        if name == "hub_get_info" and queues["version"]:
            return {"firmwareVersion": answer("version")}
        return original(url, name, args)

    hub.call = call


def check(status, **fields):
    # The watchdog returns the hub's raw reply text, account email included.
    return json.dumps({"status": status, "accountEmails": ["owner@example.com"], **fields})


PENDING = {"success": True, "checkForUpdate": check("UPDATE_AVAILABLE", version="2.5.3.149", upgrade=True),
           "updateResponse": '{"success":"true"}'}
CURRENT = {"success": True, "checkForUpdate": check("NO_UPDATE_AVAILABLE"), "updateResponse": '{"success":"true"}'}


def test_firmware_update_stops_when_the_hub_reports_no_update(cli, capsys):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    module.main(["firmware-update"])
    assert seen["order"] == ["clear_hold", "apply"]
    out = capsys.readouterr().out
    assert "2.5.3.149 is current" in out
    assert "owner@example.com" not in out


def test_firmware_update_waits_through_the_outage_for_the_new_version_then_settles(cli, monkeypatch, capsys):
    module, hub, seen, _dist = cli
    slept = []
    monkeypatch.setattr(module.time, "sleep", slept.append)
    firmware(hub, seen, [PENDING], ["2.5.3.123", OSError("hub rebooting"), OSError("hub rebooting"), "2.5.3.149"])
    module.main(["firmware-update"])
    assert seen["order"] == ["clear_hold", "apply"]
    assert hub.calls[-1] == ("main", "probe")
    assert slept[-1] == module.FIRMWARE_SETTLE_S
    out = capsys.readouterr().out
    assert "not answering (installing or rebooting)" in out
    assert "owner@example.com" not in out


def test_the_mcp_server_must_answer_before_the_update_counts_as_done(cli):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [PENDING], ["2.5.3.123", "2.5.3.149", "2.5.3.149"])
    probes = [OSError("not yet"), None]

    def probe(url):
        hub.calls.append((url, "probe"))
        reply = probes.pop(0)
        if reply:
            raise reply

    hub.probe = probe
    module.main(["firmware-update"])
    assert probes == []


def test_a_hub_that_never_comes_back_on_the_new_version_fails_after_45_minutes(cli, monkeypatch):
    module, hub, seen, _dist = cli
    clock = iter(range(0, 100_000, 600))
    monkeypatch.setattr(module.time, "monotonic", lambda: next(clock))
    firmware(hub, seen, [PENDING], ["2.5.3.123"] + [OSError("down")] * 10)
    with pytest.raises(SystemExit, match=r"did not come back on firmware 2\.5\.3\.149 within 45 min"):
        module.main(["firmware-update"])


def test_a_lost_update_reply_fails_hard_and_is_never_resent(cli):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [OSError("relay timeout")], ["2.5.3.123"])
    with pytest.raises(SystemExit, match="not resent"):
        module.main(["firmware-update"])
    assert seen["order"].count("apply") == 1


@pytest.mark.parametrize("reply", [
    {"success": True, "checkForUpdate": None},
    {"success": True, "checkForUpdate": "<html>login</html>"},
    {"success": False, "error": "checkForUpdate failed: boom"},
])
def test_a_reply_without_a_readable_update_check_fails_hard(cli, reply):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [reply], ["2.5.3.123"])
    with pytest.raises(SystemExit, match="no readable update check"):
        module.main(["firmware-update"])


def test_a_busy_watchdog_is_asked_again_because_nothing_was_scheduled(cli):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [{"success": False, "busy": True, "activeTool": "hub_reboot"}, CURRENT], ["2.5.3.149"])
    module.main(["firmware-update"])
    assert seen["order"] == ["clear_hold", "apply", "apply"]


def test_an_update_that_may_have_started_is_followed_not_failed(cli):
    module, hub, seen, _dist = cli
    maybe = {**PENDING, "success": False, "updateMayHaveStarted": True, "error": "No response from updatePlatform"}
    firmware(hub, seen, [maybe], ["2.5.3.123", "2.5.3.149"])
    module.main(["firmware-update"])


def test_an_unrecognised_update_status_fails_hard(cli):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [{"success": True, "checkForUpdate": check("UPDATE_DOWNLOADING")}], ["2.5.3.123"])
    with pytest.raises(SystemExit, match="Unrecognised update check status UPDATE_DOWNLOADING"):
        module.main(["firmware-update"])


def rebooting(hub, seen, reply, uptimes):
    """Script the reboot reply and the uptimes read after it; an Exception entry in either is raised."""
    original, uptimes = hub.call, list(uptimes)

    def call(url, name, args):
        if name == "hub_reboot":
            assert args == {"confirm": True, "force": True}
            seen["order"].append("reboot")
            if isinstance(reply, Exception):
                raise reply
            return reply
        if name == "hub_get_metrics":
            uptime = uptimes.pop(0)
            if isinstance(uptime, Exception):
                raise uptime
            return {"current": {"uptimeSeconds": uptime}}
        return original(url, name, args)

    hub.call = call
    return uptimes


@pytest.fixture
def ticking(module, monkeypatch):
    """A clock that only sleeping advances."""
    now = [1000.0]
    monkeypatch.setattr(module.time, "monotonic", lambda: now[0])
    monkeypatch.setattr(module.time, "sleep", lambda seconds: now.__setitem__(0, now[0] + seconds))


@pytest.mark.parametrize("reply", [
    {"success": True, "status": 200},
    {"success": False, "ambiguous": True, "status": None},
    OSError("relay timeout"),
])
def test_the_nightly_reboot_is_sent_once_and_followed_until_the_uptime_restarts(cli, ticking, reply):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    # Still up from before the reboot, then dark, then an unreadable uptime, then restarted.
    left = rebooting(hub, seen, reply, [86_430, OSError("rebooting"), "unavailable", 45])
    module.main(["firmware-update", "--reboot"])
    assert seen["order"] == ["clear_hold", "apply", "reboot"]
    assert left == []
    assert hub.calls[-1] == ("main", "probe")


def test_a_reboot_already_under_way_is_followed_until_the_hub_is_back_without_a_second_one(cli, ticking, capsys):
    module, hub, seen, _dist = cli
    started_ms = (module.time.time() - 30) * 1000
    under_way = {**CURRENT, "success": False, "refused": True, "error": "a hub reboot was initiated 30s ago",
                 "expectedDownUntil": started_ms + 600_000}
    firmware(hub, seen, [under_way], ["2.5.3.149"])
    left = rebooting(hub, seen, {"success": True}, [86_430, OSError("rebooting"), 20])
    module.main(["firmware-update", "--reboot"])
    assert seen["order"] == ["clear_hold", "apply"]
    assert left == []
    assert hub.calls[-1] == ("main", "probe")
    assert "A reboot is under way: a hub reboot was initiated 30s ago" in capsys.readouterr().out


def test_a_refused_reboot_the_hub_never_makes_fails_the_job(cli, ticking):
    module, hub, seen, _dist = cli
    under_way = {**CURRENT, "success": False, "refused": True, "error": "a hub reboot was initiated 30s ago"}
    firmware(hub, seen, [under_way], ["2.5.3.149"])
    rebooting(hub, seen, {"success": True}, range(86_430, 90_000, 30))
    with pytest.raises(SystemExit, match="did not come back from its reboot within 15 min"):
        module.main(["firmware-update", "--reboot"])
    assert seen["order"] == ["clear_hold", "apply"]


def test_an_e2e_run_also_waits_out_a_reboot_already_under_way_before_it_installs(cli, ticking):
    module, hub, seen, _dist = cli
    under_way = {**CURRENT, "success": False, "refused": True, "error": "a hub reboot was initiated 30s ago"}
    firmware(hub, seen, [under_way], ["2.5.3.149"])
    left = rebooting(hub, seen, {"success": True}, [86_430, OSError("rebooting"), 20])
    module.main(["firmware-update"])
    assert seen["order"] == ["clear_hold", "apply"]
    assert left == []
    assert hub.calls[-1] == ("main", "probe")


def test_a_pending_update_is_installed_after_a_reboot_already_under_way(cli, ticking):
    module, hub, seen, _dist = cli
    pending = {"checkForUpdate": check("UPDATE_AVAILABLE", version="2.5.3.150", upgrade=True)}
    under_way = {**pending, "success": False, "refused": True, "error": "a hub reboot was initiated 30s ago"}
    accepted = {**pending, "success": True, "updateResponse": '{"success":"true"}'}
    firmware(hub, seen, [under_way, under_way, accepted], ["2.5.3.149", "2.5.3.150"])
    left = rebooting(hub, seen, {"success": True}, [86_430, 20])
    module.main(["firmware-update"])
    assert seen["order"] == ["clear_hold", "apply", "apply", "apply"]
    assert left == []


def test_a_hub_error_during_the_reboot_wait_is_reported_as_the_hubs_own(cli, ticking, capsys):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    rebooting(hub, seen, {"success": True}, [module.ToolError("metrics exploded"), "unavailable", 20])
    module.main(["firmware-update", "--reboot"])
    out = capsys.readouterr().out
    assert "hub answering with an error (metrics exploded)" in out
    assert "hub reports no readable uptime (unavailable)" in out


def test_a_check_the_hub_rejects_ends_the_reboot_wait_at_once(cli, ticking):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    left = rebooting(hub, seen, {"success": True}, [module.ToolError("Unknown tool", invalid=True), 20])
    with pytest.raises(SystemExit, match="The hub rejected the check for coming back from its reboot: Unknown tool"):
        module.main(["firmware-update", "--reboot"])
    assert left == [20]


def test_an_update_request_that_did_not_finish_cleanly_is_never_followed_by_a_reboot(cli):
    module, hub, seen, _dist = cli
    unknown = {**CURRENT, "success": False, "updateMayHaveStarted": True, "error": "No response from updatePlatform"}
    firmware(hub, seen, [unknown], ["2.5.3.149"])
    rebooting(hub, seen, {"success": True}, [])
    with pytest.raises(SystemExit, match="Not rebooting: the update request did not finish cleanly"):
        module.main(["firmware-update", "--reboot"])
    assert seen["order"] == ["clear_hold", "apply"]


def test_a_night_that_installs_firmware_does_not_reboot_again(cli):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [PENDING], ["2.5.3.123", "2.5.3.149"])
    module.main(["firmware-update", "--reboot"])
    assert seen["order"] == ["clear_hold", "apply"]


@pytest.mark.parametrize("reply", [
    {"success": False, "status": 500, "error": "reboot POST returned status 500"},
    "tool error",
])
def test_a_refused_reboot_fails_without_waiting(cli, reply):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    rebooting(hub, seen, module.ToolError("reboot POST returned status 500") if reply == "tool error" else reply, [])
    with pytest.raises(SystemExit, match="refused the reboot: reboot POST returned status 500"):
        module.main(["firmware-update", "--reboot"])


def test_a_hub_that_never_restarts_fails_after_15_minutes(cli, ticking):
    module, hub, seen, _dist = cli
    firmware(hub, seen, [CURRENT], ["2.5.3.149"])
    rebooting(hub, seen, OSError("relay timeout"), range(86_430, 90_000, 30))
    with pytest.raises(SystemExit, match=r"did not come back from its reboot within 15 min .*uptime of 87300s"):
        module.main(["firmware-update", "--reboot"])
    assert seen["order"].count("reboot") == 1
