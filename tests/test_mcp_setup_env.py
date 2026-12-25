"""Exercise the real setup shell script with an offline MCP transport."""

import json
import os
import re
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
BACKUP_KEY = "I-HAVE-READ-THE-GUIDE-backup-0badf00d"

# Every curl invocation is replaced; these tests cannot contact a hub.
TRANSPORT = r'''
import json
import os
import sys
from pathlib import Path

args = sys.argv[1:]
payload = json.loads(args[args.index("--data-binary") + 1] if "--data-binary" in args
                     else args[args.index("-d") + 1])
params = payload["params"]
name = params["name"]
root = Path(os.environ["RUNNER_TEMP"])
scenario = os.environ["SCENARIO"]
with (root / "calls").open("a") as log:
    log.write(json.dumps(params) + "\n")

def emit(value):
    print(json.dumps({"jsonrpc": "2.0", "id": 1, "result": {
        "content": [{"type": "text", "text": json.dumps(value)}]}}))

if name == "hub_get_info":
    if scenario == "rpc_error":
        print(json.dumps({"error": {"code": -32603, "message": "read failed"}}))
    elif scenario == "invalid_info":
        emit({"success": False})
    elif scenario == "string_boolean":
        emit({"developerModeEnabled": "false"})
    else:
        emit({"developerModeEnabled": scenario == "already_on" or (root / "enabled").exists(),
              "readEnabled": True})
elif name == "hub_set_mcp_developer_mode":
    assert "https://watchdog.invalid/mcp" in args
    assert params["arguments"] == {"appId": "194", "enabled": True, "confirm": True}
    if scenario != "refused":
        (root / "enabled").touch()
    if scenario == "lost_response":
        sys.exit(22)
    emit({"success": scenario != "refused"})
elif name == "hub_get_tool_guide":
    assert params["arguments"] == {"section": "backup"}
    if scenario == "guide_fails":
        sys.stderr.write("curl: (22) The requested URL returned error: 502\n")
        sys.exit(22)
    key_line = "" if scenario == "guide_no_key" else "Acknowledgment key: I-HAVE-READ-THE-GUIDE-backup-0badf00d\n"
    emit({"success": True, "section": "backup",
          "content": key_line + "Pass this value.\n\n## Backup System"})
elif name == "hub_create_backup":
    # The tests assert the key from the call log; this only plays the mock refusal.
    emit({"success": not (scenario == "mock_backup_refused" and params["arguments"].get("mock"))})
elif name == "hub_manage_mcp":
    assert params["arguments"]["tool"] == "hub_update_mcp_settings"
    assert params["arguments"]["args"]["settings"] == {
        "enableCustomRuleEngine": False, "enableCustomRuleReadOnly": False, "useGateways": True}
    emit({"success": True})
else:
    raise AssertionError(name)
'''


@pytest.mark.parametrize("scenario, succeeds, bootstrap", [
    ("already_on", True, False),
    ("enable", True, True),
    ("lost_response", True, True),
    ("refused", False, True),
    ("rpc_error", False, False),
    ("invalid_info", False, False),
    ("string_boolean", False, False),
])
def test_setup_bootstraps_only_verified_off_state(tmp_path, scenario, succeeds, bootstrap):
    result, calls = run_setup(tmp_path, scenario)
    assert (result.returncode == 0) == succeeds, result.stdout + result.stderr
    names = [call["name"] for call in calls]
    assert names.count("hub_set_mcp_developer_mode") == int(bootstrap)
    if succeeds:
        assert names[-3:] == ["hub_get_tool_guide", "hub_create_backup", "hub_manage_mcp"]
        assert backup_args(calls)[0]["bestPracticeKey"] == BACKUP_KEY
        if bootstrap:
            assert names[:3] == ["hub_get_info", "hub_set_mcp_developer_mode", "hub_get_info"]
    else:
        assert "hub_create_backup" not in names
        assert "hub_manage_mcp" not in names


@pytest.mark.parametrize("scenario, guide_calls, keyed, mocks, warning", [
    ("guide_fails", 2, False, [True], "curl: (22)"),
    ("guide_no_key", 1, False, [True], "no key line"),
    ("mock_backup_refused", 1, True, [True, False], None),
])
def test_setup_backup_survives_guide_and_mock_failures(tmp_path, scenario, guide_calls, keyed, mocks, warning):
    result, calls = run_setup(tmp_path, scenario)
    assert result.returncode == 0, result.stdout + result.stderr
    names = [call["name"] for call in calls]
    assert names.count("hub_get_tool_guide") == guide_calls
    assert names[-1] == "hub_manage_mcp"
    backups = backup_args(calls)
    assert [b.get("mock", False) for b in backups] == mocks
    assert len(backups) == 1 or "mock" not in backups[-1]
    for backup in backups:
        assert backup.get("bestPracticeKey") == (BACKUP_KEY if keyed else None)
        assert ("bestPracticeKey" in backup) == keyed
    if warning:
        assert "::warning::" in result.stdout and warning in result.stdout
    else:
        assert "::warning::" not in result.stdout


def backup_args(calls):
    return [call["arguments"] for call in calls if call["name"] == "hub_create_backup"]


def run_setup(tmp_path, scenario):
    bindir = tmp_path / "bin"
    bindir.mkdir()
    curl = bindir / "curl"
    curl.write_text(f"#!{sys.executable}\n" + TRANSPORT)
    curl.chmod(0o755)
    sleep = bindir / "sleep"
    sleep.write_text("#!/bin/sh\nexit 0\n")
    sleep.chmod(0o755)
    result = subprocess.run(
        ["bash", str(ROOT / ".github/scripts/mcp_setup_env.sh")],
        env={**os.environ, "PATH": f"{bindir}:{os.environ['PATH']}",
             "RUNNER_TEMP": str(tmp_path), "SCENARIO": scenario,
             "MCP_URL": "https://main.invalid/mcp", "WATCHDOG_URL": "https://watchdog.invalid/mcp",
             "HUBITAT_APP_ID": "194"},
        capture_output=True, text=True, check=False,
    )
    calls = [json.loads(line) for line in (tmp_path / "calls").read_text().splitlines()]
    return result, calls


WORKFLOWS = [
    "unit-tests.yml", "groovy24-parse.yml", "groovy2x-spock.yml", "python-tests.yml",
    "ruff.yml", "sandbox-lint.yml", "pr-guard.yml", "self-deploy-recovery.yml",
    "lease-scripts-test.yml", "lane-gate-test.yml",
]


@pytest.mark.parametrize("scenario, succeeds", [
    ("green", True),
    ("missing", False),
    ("wrong_sha", False),
    ("failed", False),
    ("newer_pending", False),
    ("later_page", True),
    ("later_attempt_failed", False),
])
def test_watchdog_maintenance_requires_complete_current_ci(tmp_path, scenario, succeeds):
    runs = [
        {"path": f".github/workflows/{name}", "head_sha": "expected",
         "status": "completed", "conclusion": "success", "run_number": 1, "run_attempt": 1}
        for name in WORKFLOWS
    ]
    if scenario == "missing":
        runs.pop()
    elif scenario == "wrong_sha":
        runs[-1]["head_sha"] = "old"
    elif scenario == "failed":
        runs[-1]["conclusion"] = "failure"
    elif scenario == "newer_pending":
        runs.append({**runs[-1], "run_number": 2, "status": "in_progress", "conclusion": None})
    pages = [{"workflow_runs": runs}]
    if scenario in {"later_page", "later_attempt_failed"}:
        later = runs.pop() if scenario == "later_page" else {
            **runs[-1], "run_attempt": 2, "conclusion": "failure",
        }
        runs.extend({**runs[0], "path": ".github/workflows/unrelated.yml"}
                    for _ in range(100 - len(runs)))
        pages.append({"workflow_runs": [later]})
    payload = tmp_path / "runs.json"
    payload.write_text(json.dumps(pages))
    gh = tmp_path / "gh"
    gh.write_text(f"#!{sys.executable}\n" + r'''
import json
import sys
from pathlib import Path

args = sys.argv[1:]
assert args[0] == "api"
assert "repos/fixture/repo/actions/runs?head_sha=expected&per_page=100" in args
pages = json.loads(Path(__file__).with_name("runs.json").read_text())
selected = pages if "--paginate" in args else pages[:1]
if "--slurp" in args:
    print(json.dumps(selected))
else:
    for page in selected:
        print(json.dumps(page))
''')
    gh.chmod(0o755)
    result = subprocess.run(
        ["bash", str(ROOT / ".github/scripts/watchdog_maintenance_ci_gate.sh")],
        env={**os.environ, "PATH": f"{tmp_path}:{os.environ['PATH']}",
             "GITHUB_SHA": "expected", "GITHUB_REPOSITORY": "fixture/repo"},
        capture_output=True, text=True, check=False, timeout=30,
    )
    assert (result.returncode == 0) == succeeds, result.stdout + result.stderr


def test_watchdog_maintenance_is_exclusive_and_never_called_by_e2e():
    source = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    for job in ["e2e", "probe", "fork-bundle"]:
        # Split at the next two-space job key, not the indented body.
        body = re.split(r"\n  [a-z][\w-]*:\n", source.split(f"\n  {job}:\n", 1)[1])[0]
        assert "inputs.watchdog_update != 'true'" in body
        assert "inputs.install_main != 'true'" in body
        assert "watchdog_maintenance.sh" not in body
    maintenance = source.split("\n  watchdog-maintenance:\n", 1)[1].split("\n  install-main:\n", 1)[0]
    assert "github.event_name == 'workflow_dispatch' && inputs.watchdog_update == 'true'" in maintenance
    assert "!cancelled() && needs.approve.result == 'success'" in maintenance
    assert "group: hub-e2e-serialized" in maintenance
    assert "watchdog_maintenance_ci_gate.sh" in maintenance
    assert 'lease_acquire.sh' in maintenance and 'lease_release.sh' in maintenance
    assert maintenance.index("watchdog_maintenance_ci_gate.sh") < maintenance.index("lease_acquire.sh")
    assert "tests/e2e_test.py" not in maintenance


def test_watchdog_backup_is_durable_before_deploy():
    source = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    maintenance = source.split("\n  watchdog-maintenance:\n", 1)[1].split("\n  install-main:\n", 1)[0]
    prepare = maintenance.index("watchdog_maintenance.sh prepare")
    upload = maintenance.index("uses: actions/upload-artifact@")
    download = maintenance.index('gh run download "$GITHUB_RUN_ID"')
    deploy = maintenance.index("watchdog_maintenance.sh deploy")
    assert prepare < upload < download < deploy
    assert "if-no-files-found: error" in maintenance
    assert "if: always()" not in maintenance[prepare:deploy]


def test_install_main_is_exclusive_leased_and_runs_no_tests():
    source = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    job = source.split("\n  install-main:\n", 1)[1].split("\n  probe:\n", 1)[0]
    assert "github.event_name == 'workflow_dispatch' && inputs.install_main == 'true'" in job
    assert "group: hub-e2e-serialized" in job
    assert job.index("lease_acquire.sh") < job.index("watchdog_v3.py install-main") < job.index("lease_release.sh")
    assert "tests/e2e_test.py" not in job
