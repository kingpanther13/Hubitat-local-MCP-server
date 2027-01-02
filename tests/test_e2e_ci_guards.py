"""Hub-free regressions for the e2e lanes' gates, live label reads and ephemeral hub relay."""

import importlib.util
import json
import os
import re
import shutil
import subprocess
import textwrap
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


def _lane_decision(files, labels=(), action="opened", label=None, author=("fixture", "User")):
    """lane_gate.js's verdict for a pull_request_target event; files are paths or file dicts."""
    payload = {"action": action, "label": {"name": label} if label else None,
               "pull_request": {"labels": [{"name": n} for n in labels],
                                "user": {"login": author[0], "type": author[1]}}}
    files = [f if isinstance(f, dict) else {"filename": f} for f in files]
    code = ("const { decide } = require(process.argv[1]); const [payload, files] = JSON.parse(process.argv[2]);"
            "console.log(decide('pull_request_target', payload, 1, files));")
    result = subprocess.run(["node", "-e", code, str(ROOT / ".github/scripts/lane_gate.js"),
                             json.dumps([payload, files])], capture_output=True, text=True, check=True)
    return result.stdout.strip()


@pytest.mark.parametrize("changed_files, relevant", [
    (["TOOL_GUIDE.md", "AGENTS.md", "CLAUDE.md", "SKILL.md", "tools/build-tool-guide.py",
      "tests/sandbox_lint.py", "tests/test_sandbox_lint.py", ".github/workflows/sandbox-lint.yml"], False),
    (["TOOL_GUIDE.md", "libraries/mcp-variables-lib.groovy"], True),
])
@pytest.mark.parametrize("pr_author", [("fixture", "User"), ("renovate[bot]", "Bot"), ("dependabot[bot]", "Bot")])
def test_guide_stack_gate_uses_actual_changed_files(changed_files, relevant, pr_author):
    # The physical lane books the shared hub only for PRs into main; PR Guard runs on every PR,
    # whatever its base, like the other fast lanes (a stacked PR's base is another PR's branch).
    for name, event, expected in [("hub-e2e.yml", "pull_request_target", {"main"}),
                                  ("pr-guard.yml", "pull_request", None)]:
        source = (ROOT / ".github/workflows" / name).read_text()
        event_body = re.search(rf"^  {event}:\n((?:    .*\n|\n)*)", source, re.M).group(1)
        branches = re.search(r"^    branches: \[(.*?)\]", event_body, re.M)
        actual = {b.strip() for b in branches.group(1).split(",")} if branches else None
        assert actual == expected, f"{name}: {event} branches filter is {actual}, expected {expected}"
    # A docs-only diff gets the gate without the hub, with or without the full-run label.
    unlabeled = _lane_decision(changed_files, author=pr_author)
    labeled = _lane_decision(changed_files, ["e2e:full"], "labeled", "e2e:full", pr_author)
    assert (unlabeled, labeled) == (("pending", "run") if relevant else ("not-required", "not-required"))


@pytest.mark.parametrize("labels, available, lane", [
    ("e2e:full", "true", "full"),
    ("bug release:minor", "true", "full"),
    ("bug", "false", "pending"),
    ("", "false", "pending"),
    ("e2e:skip e2e:full", "false", "skipped"),
])
def test_e2e_gate_books_the_hub_only_with_a_live_full_run_label(labels, available, lane, tmp_path):
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    assert "e2e_scope" not in workflow and "--groups" not in workflow and "focused" not in workflow.lower()
    step = workflow.split("id: gate\n", 1)[1].split("\n      - ", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1])
    command = command.replace("${{ github.event_name }}", "pull_request_target")
    command = re.sub(r"\$\{\{.*?\}\}", "fixture", command)
    script = "gh() { [ -z \"$LABELS\" ] || printf '%s\\n' $LABELS; }\n" + command
    output = tmp_path / "output"
    subprocess.run(["bash", "-eo", "pipefail", "-c", script], cwd=ROOT,
                   env={**os.environ, "LABELS": labels, "MCP_URL": "unused", "WATCHDOG_URL": "unused",
                        "TESTS_INPUT": "", "GITHUB_OUTPUT": str(output),
                        "GITHUB_STEP_SUMMARY": str(tmp_path / "summary")},
                   capture_output=True, text=True, check=True)
    assert output.read_text().splitlines() == [f"available={available}", f"lane={lane}"]
    if lane != "full":
        assert "E2E NOT RUN" in (tmp_path / "summary").read_text()


@pytest.mark.parametrize("case, expected", [
    ("dependencies", "dependency_skip=true"),
    # Without a full-run label a hub-relevant or unverified diff only holds the gate pending.
    ("runtime-second-page", "pending=true"),
    ("runtime-labeled", "run=true"),
    ("renamed-runtime", "pending=true"),
    ("api-failure", "pending=true"),
    ("malformed", "pending=true"),
    ("truncated", "pending=true"),
    ("head-changed", "pending=true"),
    ("docs-human", "not_required=true"),
])
def test_gate_cli_verifies_complete_current_diff(case, expected, tmp_path):
    """Exercise the real CLI; only GitHub's read API is replaced with fixtures."""
    pages = [[{"filename": "build.gradle"}], [{
        "filename": ".github/workflows/hub-e2e.yml",
        "changes": 2,
        "patch": "@@ -1 +1 @@\n-      - uses: actions/checkout@v6\n+      - uses: actions/checkout@v7",
    }]]
    if case.startswith("runtime-"):
        pages[1] = [{"filename": "libraries/mcp-variables-lib.groovy"}]
    if case == "renamed-runtime":
        pages[0][0]["previous_filename"] = "hubitat-mcp-server.groovy"
    if case == "docs-human":
        pages = [[{"filename": "README.md"}], [{"filename": "docs/testing.md"}]]
    event = {
        "action": "synchronize",
        "sender": {"login": "kingpanther13"},
        "pull_request": {
            "number": 42, "head": {"sha": "a" * 40},
            "labels": [{"name": "e2e:full"}] if case == "runtime-labeled" else [],
            "user": {"login": "kingpanther13", "type": "User"} if case == "docs-human"
            else {"login": "renovate[bot]", "type": "Bot"},
        },
    }
    current = {
        "head": {"sha": ("b" if case == "head-changed" else "a") * 40},
        "changed_files": 3 if case == "truncated" else 2,
    }
    (tmp_path / "event.json").write_text(json.dumps(event))
    (tmp_path / "pages.json").write_text("invalid" if case == "malformed" else json.dumps(pages))
    (tmp_path / "current.json").write_text(json.dumps(current))
    gh = tmp_path / "gh"
    gh.write_text('''#!/usr/bin/env python3
import os
import sys
from pathlib import Path

root = Path(os.environ["FIXTURES"])
if os.environ["CASE"] == "api-failure":
    sys.exit(1)
args = sys.argv[1:]
if args == ["api", "--paginate", "--slurp", "repos/owner/repo/pulls/42/files?per_page=100"]:
    print((root / "pages.json").read_text())
elif args == ["api", "repos/owner/repo/pulls/42"]:
    print((root / "current.json").read_text())
else:
    sys.exit("Unexpected API request: " + repr(args))
''')
    gh.chmod(0o755)
    output = tmp_path / "output"
    result = subprocess.run(
        ["node", str(ROOT / ".github/scripts/lane_gate.js")],
        env={**os.environ, "PATH": f"{tmp_path}:{os.environ['PATH']}",
             "FIXTURES": str(tmp_path), "CASE": case, "GITHUB_REPOSITORY": "owner/repo",
             "GITHUB_EVENT_PATH": str(tmp_path / "event.json"), "GITHUB_RUN_ATTEMPT": "2",
             "GITHUB_EVENT_NAME": "pull_request_target", "GITHUB_OUTPUT": str(output)},
        capture_output=True, text=True, check=True,
    )
    outputs = output.read_text().splitlines()
    assert expected in outputs, result.stdout + result.stderr
    # Exactly one verdict output is true; the ephemeral lane's relevance comes from the same file list.
    verdicts = [o for o in outputs if not o.startswith("ephemeral_relevant=")]
    assert sorted(o.split("=")[0] for o in verdicts) == ["dependency_skip", "not_required", "pending", "run", "skip"]
    assert [o for o in verdicts if o.endswith("=true")] == [expected]
    assert f"ephemeral_relevant={str(case not in ('docs-human', 'dependencies')).lower()}" in outputs


@pytest.mark.parametrize("verdict, expected_state, description", [
    ("DEPENDENCY_SKIP", "success", "dependency-only bot PR"),
    ("NOT_REQUIRED", "success", "no hub-relevant change"),
    ("PENDING", "pending", "add release:* or e2e:full"),
    ("SKIP", "pending", "e2e:skip label"),
])
def test_no_hub_gate_posts_explicit_status(verdict, expected_state, description, tmp_path):
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    step = workflow.split("name: Post e2e gate status (no hub run)\n", 1)[1].split("\n      - ", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1].split("\n  # Pre-approval", 1)[0])
    command = command.replace("${{ github.repository }}", "owner/repo")
    script = '''
gh() { printf '%s\\n' "$@" > "$POSTED_ARGS"; }
''' + command
    summary = tmp_path / "summary"
    posted = tmp_path / "posted"
    flags = {name: "true" if name == verdict else "false" for name in ("DEPENDENCY_SKIP", "NOT_REQUIRED", "PENDING")}
    subprocess.run(["bash", "-eo", "pipefail", "-c", script], check=True,
                   env={**os.environ, **flags,
                        "GATE_SHA": "a" * 40, "GITHUB_STEP_SUMMARY": str(summary),
                        "POSTED_ARGS": str(posted)})
    args = posted.read_text().splitlines()
    assert f"repos/owner/repo/statuses/{'a' * 40}" in args
    assert f"state={expected_state}" in args
    assert "context=Full e2e (runs with label)" in args
    assert any(a.startswith("description=") and description in a for a in args), args
    assert "E2E NOT RUN" in summary.read_text()
    # The step runs for every verdict that posts here, and only for those.
    condition = step.split("        if: >-\n", 1)[1].split("        env:", 1)[0]
    assert sorted(re.findall(r"steps\.decide\.outputs\.(\w+) == 'true'", condition)) == [
        "dependency_skip", "not_required", "pending", "skip"]


@pytest.mark.parametrize("available, lane, expected_state", [
    ("", "", "failure"),               # the job failed before the gate step decided anything
    ("false", "no-secret", "success"),  # a repo without the test-hub secrets
    ("false", "pending", "pending"),
    ("false", "skipped", "pending"),
])
def test_run_gate_status_reads_only_a_decided_gate(available, lane, expected_state, tmp_path):
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    step = workflow.split("      - name: Post e2e gate status\n", 1)[1].split("\n      - ", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1])
    values = {"steps.gate.outputs.available": available, "steps.gate.outputs.lane": lane,
              "github.event.pull_request.head.sha": "a" * 40, "github.repository": "owner/repo"}
    command = re.sub(r"\$\{\{\s*(.*?)\s*\}\}", lambda m: values.get(m.group(1), ""), command)
    posted = tmp_path / "posted"
    script = f"gh() {{ printf '%s\\n' \"$@\" > '{posted}'; }}\n" + command
    subprocess.run(["bash", "-eo", "pipefail", "-c", script], check=True, capture_output=True, text=True)
    assert f"state={expected_state}" in posted.read_text().splitlines()
    # Both no-secret exits name their lane, so only a gate that never ran leaves it empty.
    gate = workflow.split("        id: gate\n", 1)[1].split("\n      - ", 1)[0]
    assert gate.count('echo "available=false" >> "$GITHUB_OUTPUT"\n            echo "lane=no-secret"') == 2


@pytest.mark.parametrize("pr_input, resolved, labels, lane, skip_install, expected", [
    ("", "", "", "full", "", ("c" * 40, "success")),            # plain dispatch: the dispatched ref is what ran
    ("7", "b" * 40, "", "full", "", ("b" * 40, "success")),     # pr_number: the PR head the install resolved
    ("7", "b" * 40, "e2e:skip", "full", "", ("b" * 40, "pending")),
    # skip_install tested the code already on the hub, and a one-off ran a few tests: neither speaks for the PR.
    ("7", "", "", "full", "true", ("c" * 40, "success")),
    ("7", "b" * 40, "", "oneoff", "", ("c" * 40, "pending")),
    ("7", "", "", "full", "", None),                            # no resolved head: nothing posted, no live read
    ("7x", "", "", "full", "", None),                           # refused before any post
])
@pytest.mark.parametrize("head_repo", ["owner/repo", "someone/fork"])
@pytest.mark.parametrize("fast", ["ready", "deferred", "unread"])
@pytest.mark.parametrize("ref", ["feature/$USER", "main"])  # a branch name is compared literally
@pytest.mark.parametrize("head_now", ["d", "c", "unread"])
def test_dispatch_gate_status_lands_on_the_tested_pr_head(pr_input, resolved, labels, lane, skip_install, expected,
                                                          head_repo, fast, ref, head_now, tmp_path):
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    step = workflow.split("      - name: Post e2e gate status\n", 1)[1].split("\n      - ", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1])
    values = {"steps.gate.outputs.available": "true", "steps.gate.outputs.lane": lane, "github.ref_name": ref,
              "steps.run_e2e.outcome": "success", "github.sha": "c" * 40, "github.repository": "owner/repo"}
    command = re.sub(r"\$\{\{\s*(.*?)\s*\}\}", lambda m: values.get(m.group(1), ""), command)
    posted, event = tmp_path / "posted", tmp_path / "event"
    # The PR's branch is "feature/$USER", whose $ the shell must not expand. "unread" fails the whole-PR read (fast) or the head read (head_now);
    # the fast-CI check sees the PR with its head set to the resolved one.
    pr_json = json.dumps({"head": {"ref": "feature/$USER", "sha": "d" * 40}})
    head_sha = {"d": "d" * 40, "c": "c" * 40}.get(head_now)
    script = f'''gh() {{
  case "$*" in
    *statuses/*) printf '%s\\n' "$@" > '{posted}' ;;
    *.head.sha*) [ -n "{head_sha or ""}" ] && echo {head_sha} ;;
    *.labels*) echo "{labels}" ;;
    *pulls/7) [ "{fast}" != unread ] && echo '{pr_json}' ;;
  esac
}}
ruby() {{ cp "$GITHUB_EVENT_PATH" '{event}'; echo "result={fast}" >> "$GITHUB_OUTPUT"; }}
''' + command
    result = subprocess.run(["bash", "-eo", "pipefail", "-c", script], capture_output=True, text=True,
                            env={**os.environ, "PR_INPUT": pr_input, "PR_HEAD_SHA_RESOLVED": resolved,
                                 "PR_HEAD_REPO_RESOLVED": head_repo, "SKIP_INSTALL": skip_install,
                                 "DISPATCH_REF": ref})
    # Only a full, installed run of a same-repo head, dispatched from the PR's branch once its fast CI passed,
    # speaks for the PR. Any other dispatch with pr_number posts on its own commit, or nowhere when that commit
    # is (or may be) the PR's head.
    candidate = pr_input == "7" and lane == "full" and not skip_install and head_repo == "owner/repo"
    if candidate and resolved and fast != "unread" and ref == "feature/$USER":
        assert json.loads(event.read_text())["pull_request"]["head"]["sha"] == resolved
    if pr_input == "7" and not (candidate and (not resolved or (ref == "feature/$USER" and fast == "ready"))):
        if head_now != "d":
            assert result.returncode == 0, result.stderr
            assert not posted.exists()
            return
        expected = ("c" * 40, "success" if lane == "full" else "pending")
    if expected is None:
        assert result.returncode != 0 and not posted.exists()
        return
    assert result.returncode == 0, result.stderr
    args = posted.read_text().splitlines()
    assert f"repos/owner/repo/statuses/{expected[0]}" in args and f"state={expected[1]}" in args


@pytest.mark.parametrize("fail_first_hold", [False, True])
def test_late_skip_reposts_pending_and_retries_the_post(fail_first_hold, tmp_path):
    """e2e:skip added after the first label read puts the gate back to pending, through a failed POST too."""
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    step = workflow.split("      - name: Post e2e gate status\n", 1)[1].split("\n      - ", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1])
    values = {"steps.gate.outputs.available": "true", "steps.gate.outputs.lane": "full",
              "steps.run_e2e.outcome": "success", "github.event.pull_request.head.sha": "a" * 40,
              "github.event.pull_request.number": "42", "github.repository": "owner/repo"}
    command = re.sub(r"\$\{\{\s*(.*?)\s*\}\}", lambda m: values.get(m.group(1), ""), command)
    posted, reads, holds = tmp_path / "posted", tmp_path / "reads", tmp_path / "holds"
    script = f'''sleep() {{ :; }}
gh() {{
  case "$*" in
    *state=pending*)
      echo try >> '{holds}'
      if [ "{str(fail_first_hold).lower()}" = true ] && [ "$(wc -l < '{holds}')" -eq 1 ]; then return 1; fi
      printf '%s\\n' "$@" | grep '^state=' >> '{posted}' ;;
    *statuses/*) printf '%s\\n' "$@" | grep '^state=' >> '{posted}' ;;
    *.labels*)
      echo read >> '{reads}'
      if [ "$(wc -l < '{reads}')" -gt 1 ]; then echo e2e:skip; else echo e2e:full; fi ;;
  esac
}}
''' + command
    result = subprocess.run(["bash", "-eo", "pipefail", "-c", script], capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
    assert posted.read_text().splitlines() == ["state=success", "state=pending"]


@pytest.mark.parametrize("step_name, flag", [
    ("id: gate", "labels_ok"),
    ("name: Post e2e gate status", "LABELS_OK"),
])
@pytest.mark.parametrize("succeed_on", [0, 2])
def test_live_label_read_retries_failed_gh(step_name, flag, succeed_on, tmp_path):
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    step = workflow.split(step_name + "\n", 1)[1].split("\n      - ", 1)[0]
    # The two steps indent their loops differently; `done` sits at the loop's own indentation.
    loop = re.search(r"^( +)for attempt in 1 2 3; do\n.*?\n\1done", step, re.S | re.M)
    assert loop is not None
    command = re.sub(r"\$\{\{.*?\}\}", "fixture", textwrap.dedent(loop.group()))
    # Match Actions' implicit bash -e versus explicit bash --noprofile --norc -eo pipefail.
    shell = ["bash", "-e"]
    if "shell: bash" in step:
        shell += ["-o", "pipefail"]
    attempts = tmp_path / "attempts"
    script = f'''
gh() {{
  echo called >> '{attempts}'
  count=$(wc -l < '{attempts}')
  if [ "$count" -eq {succeed_on} ]; then
    echo e2e:skip
    return 0
  fi
  return 1
}}
sleep() {{ :; }}
PR=42
{flag}=false
{command}
echo "label_read_ok=${{{flag}}}"
'''
    result = subprocess.run([*shell, "-c", script], capture_output=True, text=True, check=True)
    assert attempts.read_text().splitlines() == ["called"] * (succeed_on or 3)
    assert f"label_read_ok={'true' if succeed_on else 'false'}" in result.stdout


EPHEMERAL = (ROOT / ".github/workflows/hub-e2e-ephemeral.yml").read_text()
REQUEST = (ROOT / ".github/workflows/hub-e2e-ephemeral-request.yml").read_text()
FORK_SHA = "b" * 40


@pytest.mark.parametrize("event, channel, dispatched", [
    ("workflow_dispatch", "beta", True),
    ("workflow_dispatch", "stable", True),
    ("push", "", True),
    ("pull_request_target", "", True),
    ("push", "beta", False),
    ("pull_request_target", "beta", False),
    ("workflow_dispatch", "betaa", False),
])
def test_beta_provider_request_requires_explicit_manual_selection(event, channel, dispatched, tmp_path):
    script = '''
gh() { printf '%s\\n' "$@" > "$STUB/dispatched"; return 44; }
export -f gh
printf 'public key' > "$STUB/key"
bash "$SCRIPT" hub "$STUB/key" "$STUB/results"
'''
    env = {**os.environ, "STUB": tmp_path.as_posix(),
           "SCRIPT": (ROOT / ".github/scripts/request_ephemeral_hub.sh").as_posix(),
           "GITHUB_REPOSITORY": "owner/repo", "GITHUB_EVENT_NAME": event,
           "HUB_KIND": "jvm", "HUB_CHANNEL": channel, "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "PUBLIC_REPO": "owner/repo", "CONSUMER_RUN_ID": "123",
           "GH_TOKEN": "test-token"}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert (tmp_path / "dispatched").exists() is dispatched, result.stdout + result.stderr
    if dispatched:
        arguments = (tmp_path / "dispatched").read_text().splitlines()
        assert ("firmware_channel=beta" in arguments) is (channel == "beta")
        assert result.returncode == 44
    else:
        assert result.returncode != 0


def _lane_relevance(file_lists):
    """For each file list (None = unread), lane_gate.js's physical verdict and ephemeral relevance."""
    code = ("const { decide, touchesLane } = require(process.argv[1]);"
            "const payload = { action: 'opened', pull_request: { labels: [] } };"
            "console.log(JSON.stringify(JSON.parse(process.argv[2]).map(files => ["
            "decide('pull_request_target', payload, 1, files ?? undefined), touchesLane(files ?? undefined, 'ephemeral')])));")
    lists = [None if f is None else [{"filename": p} for p in f] for f in file_lists]
    result = subprocess.run(["node", "-e", code, str(ROOT / ".github/scripts/lane_gate.js"), json.dumps(lists)],
                            capture_output=True, text=True, check=True)
    return json.loads(result.stdout)


def _ephemeral_gate(tmp_path, ephemeral_relevant, configured="true", dependency_skip="false"):
    step = REQUEST.split("      - id: decide\n", 1)[1].split("\n      - uses: actions/upload-artifact", 1)[0]
    command = textwrap.dedent(step.split("        run: |\n", 1)[1])
    output, summary = tmp_path / "output", tmp_path / "summary"
    env = {**os.environ, "CONFIGURED": configured, "DEPENDENCY_SKIP": dependency_skip,
           "EPHEMERAL_RELEVANT": ephemeral_relevant, "PR_HEAD_SHA": FORK_SHA, "PR_HEAD_REPO": "contributor/fork",
           "GITHUB_REPOSITORY": "owner/repo", "RUNNER_TEMP": str(tmp_path),
           "GITHUB_OUTPUT": str(output), "GITHUB_STEP_SUMMARY": str(summary)}
    result = subprocess.run([_bash(), "-eo", "pipefail", "-c", command], env=env, capture_output=True, text=True,
                            check=True)
    return result, output.read_text(), summary


@pytest.mark.parametrize("case, files, expected", [
    ("unconfigured", ["hubitat-mcp-server.groovy"], "Ephemeral hub lane not configured."),
    ("docs", ["docs/testing.md", "README.md"], "no hub-relevant files changed"),
    ("dependency", ["hubitat-mcp-server.groovy"], "not required"),
    ("code", ["docs/a.md", "libraries/mcp-rooms-lib.groovy"], f"sha={FORK_SHA}"),
    ("request-script", [".github/scripts/request_ephemeral_hub.sh"], f"sha={FORK_SHA}"),
    ("unlabeled", ["tests/e2e_test.py"], f"sha={FORK_SHA}"),  # the physical lane's labels do not apply
    ("unreadable", None, f"sha={FORK_SHA}"),
])
def test_ephemeral_gate_skips_cleanly_and_resolves_the_tested_head(case, files, expected, tmp_path):
    relevant = str(_lane_relevance([files])[0][1]).lower()
    result, outputs, summary = _ephemeral_gate(tmp_path, relevant, "false" if case == "unconfigured" else "true",
                                               "true" if case == "dependency" else "false")
    assert expected in result.stdout + outputs
    runs = case in ("code", "request-script", "unlabeled", "unreadable")
    assert ("run=true" in outputs) is runs and ("run=false" in outputs) is not runs
    if runs:
        assert "fork=true" in outputs and not (tmp_path / "unavailable").exists()
    else:
        # The test run skips on this reason instead of waiting for a hub.
        assert expected in summary.read_text()
        assert expected in (tmp_path / "unavailable" / "reason.txt").read_text()


def test_every_script_the_physical_e2e_job_runs_is_hub_relevant():
    """A script the e2e job runs from the PR checkout, or one it sources, is on the path list, or a change to it skips e2e."""
    rules = json.loads((ROOT / ".github/scripts/hub_relevant_paths.json").read_text())
    listed = set(rules["both"] + rules["physical"])
    workflow = (ROOT / ".github/workflows/hub-e2e.yml").read_text()
    job = workflow[workflow.index("\n  e2e:\n"):]
    todo = set(re.findall(r"\.github/scripts/[\w.-]+", job))
    seen = set()
    while todo:
        path = todo.pop()
        seen.add(path)
        if path.endswith(".sh"):
            text = (ROOT / path).read_text()
            for name in re.findall(r'^\s*(?:source|\.)\s+"\$\(dirname [^)]*\)/([\w.-]+)"', text, re.M):
                if ".github/scripts/" + name not in seen:
                    todo.add(".github/scripts/" + name)
    assert ".github/scripts/mcp_modern.sh" in seen and ".github/scripts/mcp_watchdog_lib.sh" in seen
    assert sorted(seen - listed) == []


def test_hub_lanes_share_one_path_list_and_agree_per_file(tmp_path):
    """hub_relevant_paths.json is the only path list; each consumer gives every file the same verdict."""
    rules = json.loads((ROOT / ".github/scripts/hub_relevant_paths.json").read_text())
    assert set(rules) == {"both", "physical", "ephemeral"}
    listed = [r for lane in rules.values() for r in lane]
    assert len(listed) == len(set(listed))
    # No workflow keeps its own copy.
    for workflow in (ROOT / ".github/workflows/hub-e2e.yml").read_text(), REQUEST:
        assert 'case "$f"' not in workflow and "/files" not in workflow
    assert "steps.lane.outputs.ephemeral_relevant" in REQUEST

    def expected(path, lane):
        return any(path.startswith(r) if r.endswith("/") else path == r for r in rules["both"] + rules[lane])

    paths = [r + "nested/x.groovy" if r.endswith("/") else r for r in listed]
    paths += ["README.md", "docs/testing.md", "libraries", "tests/lane_gate_test.js", ".github/workflows/ruff.yml"]
    verdicts = _lane_relevance([[p] for p in paths])
    for i, (path, (physical, ephemeral)) in enumerate(zip(paths, verdicts, strict=True)):
        assert physical == ("pending" if expected(path, "physical") else "not-required"), path
        assert ephemeral is expected(path, "ephemeral"), path
        (tmp_path / str(i)).mkdir()
        _, outputs, _ = _ephemeral_gate(tmp_path / str(i), str(ephemeral).lower())
        assert ("run=true" in outputs) is expected(path, "ephemeral"), path
        if path in rules["both"] or any(path.startswith(r) for r in rules["both"] if r.endswith("/")):
            assert physical == "pending" and ephemeral, path


def _jobs(workflow):
    head, body = workflow.split("\njobs:\n", 1)
    return head, dict(re.findall(r"^  ([\w-]+):\n((?:    .*\n|\n)*)", body + "\n", re.M))


def _run_block(workflow, marker):
    """The dedented `run: |` body of the first step at or after marker."""
    body = workflow.split(marker, 1)[1].split("        run: |\n", 1)[1]
    lines = []
    for line in body.splitlines():
        if line.strip() and not line.startswith("          "):
            break
        lines.append(line)
    return textwrap.dedent("\n".join(lines)) + "\n"


def _bash():
    return shutil.which("bash") or "bash"


def test_beta_lane_is_a_separate_manual_workflow():
    beta = (ROOT / ".github/workflows/hub-e2e-ephemeral-beta.yml").read_text()
    head, jobs = _jobs(beta)
    triggers = head.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
    assert triggers == INCLUDE_OS_INPUT
    assert "group: hub-e2e-ephemeral-beta-${{ github.ref }}" in head
    assert "HUB_CHANNEL: beta" in jobs["request-hub"]
    assert "if: github.event_name == 'workflow_dispatch'" in jobs["request-hub"]
    assert "HUB_CHANNEL" not in EPHEMERAL and "inputs.channel" not in EPHEMERAL
    assert KIND_MATRIX in jobs["request-hub"] and KIND_MATRIX in jobs["e2e"]
    assert "name: Request ephemeral hub (${{ matrix.kind }})" in jobs["request-hub"]
    assert 'export JOB="Request ephemeral hub ($KIND)"' in jobs["e2e"]
    assert "name: e2e (ephemeral beta hub, ${{ matrix.kind }})" in jobs["e2e"]
    assert "secrets." not in jobs["e2e"] and "contents: write" not in beta
    assert "Report provider-run results" in jobs["e2e"]


def test_ephemeral_pr_code_runs_only_under_pull_request():
    head, jobs = _jobs(EPHEMERAL)
    assert "\npermissions:\n  contents: read\n" in head
    triggers = head.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
    assert "  pull_request:\n    types: [opened, synchronize, reopened]" in triggers and "pull_request_target" not in triggers
    assert set(jobs) == {"fast-ci", "request-hub", "e2e"}
    request, e2e = jobs["request-hub"], jobs["e2e"]
    assert "github.event_name != 'pull_request'" in request
    # Only the request job writes: the ref through which the hub host finds the request.
    assert EPHEMERAL.count("contents: write") == 1 and "      contents: write   # the request and tunnel refs, refs/ci-runner*\n" in request
    assert "ephemeral_hub_mailbox.py" not in e2e
    assert "secrets." not in e2e and "environment:" not in EPHEMERAL and "allow-unsafe-pr-checkout" not in EPHEMERAL
    for gated in [request, e2e]:
        assert "    needs: fast-ci\n" in gated
        assert "needs.fast-ci.outputs.result == 'ready' || github.event_name == 'workflow_dispatch'" in gated
    assert "permissions:\n      contents: read\n      actions: read" in e2e
    assert e2e.index("ephemeral-hub-public-key-") < e2e.index("ephemeral-hub-session-") < e2e.index("actions/checkout")
    assert e2e.index("Mask hub identity") < e2e.index("actions/checkout")
    assert "--workflow hub-e2e-ephemeral-request.yml" in e2e and "ephemeral-hub-unavailable" in e2e
    assert "E2E_LANE: ephemeral" in e2e and "python tests/sdk_conformance_test.py" in e2e
    assert request.count("secrets.PRIVATE_CI_TOKEN") == 3  # the configured check, the provider step and its cancel
    assert "python tests/" not in request
    # Provider-run results skip the head checkout, the Python install and the hub_get_info read.
    report = e2e.split("name: Report provider-run results\n", 1)[1].split("\n      - ", 1)[0]
    assert "if: steps.session.outputs.suite == 'true'" in report
    assert not any(word in report for word in ("checkout", "pip install", "python", "curl"))
    assert e2e.index("Report provider-run results") < e2e.index("Mask hub identity")
    for step in ("name: Mask hub identity", "uses: actions/checkout", "uses: actions/setup-python",
                 "name: Install Python dependencies", "name: Run E2E tests"):
        assert "if: steps.session.outputs.ready == 'true'" in e2e.split(step, 1)[1].split("\n      - ", 1)[0], step
    assert "(steps.deps.outcome == 'success' || steps.session.outputs.suite == 'true')" in e2e


# Automatic runs test the jvm hub only; a manual dispatch with include_os adds the os hub.
KIND_MATRIX = ("    strategy:\n      fail-fast: false\n      matrix:\n"
               "        kind: ${{ fromJSON(inputs.include_os && '[\"os\", \"jvm\"]' || '[\"jvm\"]') }}\n")
PR_KIND_MATRIX = "    strategy:\n      fail-fast: false\n      matrix:\n        kind: [jvm]\n"
INCLUDE_OS_INPUT = ("  workflow_dispatch:\n    inputs:\n      include_os:\n"
                    "        description: Also test the os hub (paused in automatic runs; manual dispatch only)\n"
                    "        type: boolean\n        default: false\n")


def test_ephemeral_jvm_hub_comes_from_the_host_and_falls_back_to_the_provider():
    assert "\nenv:\n  EPHEMERAL_RUN_SUITE: 'true'\n\n" in _jobs(EPHEMERAL)[0]
    for workflow, matrix in ((EPHEMERAL, KIND_MATRIX), (REQUEST, PR_KIND_MATRIX)):
        request = _jobs(workflow)[1]["request-hub"]
        assert matrix in request and "    name: Request ephemeral hub (${{ matrix.kind }})\n" in request
        steps = dict(re.findall(r"      - name: (.*)\n((?:(?!      - ).*\n)*)", request))
        provider = next(name for name, body in steps.items() if "request_ephemeral_hub.sh hub " in body)
        order = ["Ask for a hub", "Wait for the results", "End the request", provider]
        assert [name for name in steps if name in order] == order
        assert request.index(f"name: {provider}") < request.index("name: ephemeral-hub-results-")
        # Neither host step can fail the job, and the provider runs whenever they brought no result.
        for name in order[:2]:
            assert "        continue-on-error: true\n" in steps[name], name
        assert "        if: steps.ask.outcome == 'success'\n" in steps["Wait for the results"]
        assert "steps.results.outputs.passed == ''\n" in steps[provider] and "always()" not in steps[provider] and "cancelled()" not in steps[provider]
        # The host's key reaches the two steps that ask; the request ends whatever happened, a cancel included, before the provider starts.
        assert request.count("EPHEMERAL_HUB_KEY: ${{ secrets.EPHEMERAL_HUB_KEY }}") == 2 and all("secrets.EPHEMERAL_HUB_KEY }}" in steps[name] for name in order[:2])
        assert request.count("secrets.EPHEMERAL_HUB_TUNNELS") == 1 and "EPHEMERAL_HUB_TUNNELS: ${{ secrets.EPHEMERAL_HUB_TUNNELS }}" in steps[order[0]]
        assert "        run: |\n          bash .github/scripts/request_ephemeral_hub.sh hide\n" in steps[order[0]]  # before anything that could print a part
        assert "always()" in steps["End the request"] and "steps.ask.outcome != 'skipped'" in steps["End the request"]
    assert "matrix.kind == 'jvm'" in dict(re.findall(r"      - name: (.*)\n((?:(?!      - ).*\n)*)", _jobs(EPHEMERAL)[1]["request-hub"]))["Ask for a hub"]
    e2e = _jobs(EPHEMERAL)[1]["e2e"]
    assert INCLUDE_OS_INPUT in _jobs(EPHEMERAL)[0]
    assert KIND_MATRIX in e2e and "    name: e2e (ephemeral hub, ${{ matrix.kind }})\n" in e2e
    assert "matrix" not in _jobs(REQUEST)[1]["gate"]
    # The test job finds its own run's request job by the name the matrix renders.
    assert 'export JOB="Request ephemeral hub ($KIND)"' in e2e and "select(.name == $ENV.JOB)" in e2e
    script = (ROOT / ".github/scripts/request_ephemeral_hub.sh").read_text()
    assert 'kind="${HUB_KIND:-jvm}"' in script and 'suite="${RUN_SUITE:-true}"' in script


def test_ephemeral_request_workflow_never_runs_pr_code():
    head, jobs = _jobs(REQUEST)
    assert "on:\n  pull_request_target:\n    types: [opened, synchronize, reopened]\n\npermissions:" in head
    assert "\npermissions:\n  contents: read\n" in head
    assert set(jobs) == {"gate", "fast-ci", "approve", "publish", "request-hub"}
    # Approval comes first, so re-running a deferred gate never asks for a second approval.
    assert "    needs: gate\n" in jobs["approve"] and "needs.gate.outputs.run == 'true'" in jobs["approve"]
    assert "    needs: [gate, approve]\n" in jobs["fast-ci"] and "needs.gate.outputs.run == 'true'" in jobs["fast-ci"]
    ready = "needs.fast-ci.outputs.result == 'ready'"
    assert ready in jobs["publish"] and ready in jobs["request-hub"]
    # A deferral keeps every kind's verdict pending; the loop's kinds match the request matrix.
    assert "statuses: write" in jobs["fast-ci"] and "for kind in jvm; do" in jobs["fast-ci"] and PR_KIND_MATRIX in jobs["request-hub"]
    assert "secrets." not in jobs["fast-ci"]
    # Only contributors with a merged change skip the reviewer-gated environment, and no hub is
    # requested before that job succeeds.
    trusted = """contains(fromJSON('["OWNER", "MEMBER", "COLLABORATOR", "CONTRIBUTOR"]'), github.event.pull_request.author_association)"""
    assert f"      name: ${{{{ {trusted} && 'e2e-auto' || 'e2e-approval' }}}}\n" in jobs["approve"]
    assert "    permissions: {}\n" in jobs["approve"] and "secrets." not in jobs["approve"]
    assert "    needs: [gate, approve, fast-ci]\n" in jobs["publish"]
    assert "    needs: [gate, approve, fast-ci, publish]\n" in jobs["request-hub"]
    condition = jobs["request-hub"].split("    steps:\n", 1)[0]
    assert "always()" not in condition and "needs.approve.result == 'success'" in condition
    # The fork head is published once, before either hub kind is requested.
    assert "publish_fork_bundle.sh" in jobs["publish"] and "publish_fork_bundle.sh" not in jobs["request-hub"]
    assert "matrix" not in jobs["publish"]
    # Base checkouts only, and nothing that installs or runs the head's Python.
    assert "ref:" not in REQUEST and "allow-unsafe-pr-checkout" not in REQUEST
    assert "python tests/" not in REQUEST and "pip install" not in REQUEST and "cache" not in REQUEST
    assert "contents: write" in jobs["publish"]
    assert "      contents: write   # the request and tunnel refs, refs/ci-runner*\n" in jobs["request-hub"] and "contents: write" not in jobs["gate"]
    assert jobs["request-hub"].count("secrets.PRIVATE_CI_TOKEN") == 3  # the provider dispatch, its verdict and its cancel
    # The trusted verdict is posted from base code out of the host's own answer or the provider run's conclusion.
    assert "request_ephemeral_hub.sh verdict" in jobs["request-hub"] and "statuses: write" in jobs["request-hub"]
    assert "PASSED: ${{ steps.results.outputs.passed }}\n" in jobs["request-hub"] and "steps.hub.outputs.provider_run" in jobs["request-hub"]
    assert "openssl" not in REQUEST and "session-priv" not in REQUEST
    assert "request_ephemeral_hub.sh consumer" in jobs["request-hub"]
    run = "${{ steps.consumer.outputs.run_id }}-${{ steps.consumer.outputs.attempt }}-${{ matrix.kind }}"
    assert f"ephemeral-hub-results-{run}\n" in REQUEST and "ephemeral-hub-session-" not in REQUEST


def test_physical_e2e_waits_for_fast_ci():
    head, jobs = _jobs((ROOT / ".github/workflows/hub-e2e.yml").read_text())
    gate = jobs["fast-ci"]
    # After approval, PR events only, base checkout, no hub secret.
    assert "    needs: [lane-gate, approve]\n" in gate and "needs.approve.result == 'success'" in gate
    assert "github.event_name == 'pull_request_target'" in gate and "secrets." not in gate and "ref:" not in gate
    # A deferral or a failed check leaves the required status pending.
    assert gate.count("run: bash .github/scripts/post_e2e_gate.sh\n") == 2 and "      STATE: pending\n" in gate
    ready = "(github.event_name == 'workflow_dispatch' || needs.fast-ci.outputs.result == 'ready')"
    for name in ["fork-bundle", "e2e"]:
        assert "fast-ci" in re.search(r"^    needs: \[(.*)\]$", jobs[name], re.M).group(1) and ready in jobs[name]
        assert "!cancelled() &&" in jobs[name] and "needs.approve.result == 'success'" in jobs[name]
    # The listener's re-run keeps the per-branch group, and no re-run cancels another run.
    assert "(github.run_attempt == 1 || github.triggering_actor == 'github-actions[bot]')" in head
    assert "  cancel-in-progress: ${{ github.run_attempt == 1 }}\n" in head


def test_workflows_use_only_events_the_actions_policy_allows():
    # The repository's Actions policy fails any other event at startup; workflow_run is allowed
    # for the fast-CI listener only.
    allowed = {"pull_request", "pull_request_target", "push", "schedule", "workflow_dispatch"}
    folder = ROOT / ".github/workflows"
    workflows = sorted([*folder.glob("*.yml"), *folder.glob("*.yaml")])
    assert workflows
    for path in workflows:
        block = re.search(r"^on:\n((?:[ #].*\n|\n)*)", path.read_text(), re.M)
        assert block, f"{path.name}: no block-style on:"
        events = set(re.findall(r"^  ([a-z_]+):", block.group(1), re.M))
        extra = {"workflow_run"} if path.name == "ephemeral-fast-ci-completed.yml" else set()
        assert events and events <= allowed | extra, f"{path.name}: {sorted(events - allowed)}"


def test_fast_ci_listener_runs_only_default_branch_code():
    # workflow_run fires on fork PR completions with an actions: write token.
    text = (ROOT / ".github/workflows/ephemeral-fast-ci-completed.yml").read_text()
    head, jobs = _jobs(text)
    assert "\npermissions: {}\n" in head and set(jobs) == {"resume"}
    resume = jobs["resume"]
    assert "ref:" not in text and "secrets." not in text and "persist-credentials: false" in resume
    assert "    permissions:\n      contents: read\n      pull-requests: read\n      actions: write\n    steps:" in resume
    assert "github.event.workflow_run.conclusion == 'success'" in resume
    assert "(github.event.workflow_run.event == 'push' && github.event.workflow_run.head_branch == 'main')" in resume
    assert "run: ruby .github/scripts/resume_ephemeral_ci.rb\n" in resume


def test_ephemeral_artifact_names_agree_across_workflows():
    script = (ROOT / ".github/scripts/request_ephemeral_hub.sh").read_text()
    # Both sides key the public key, the session and the results by the test run, its attempt and the kind.
    assert '"ephemeral-hub-public-key-$2-$kind"' in script
    assert "ephemeral-hub-public-key-${{ github.run_attempt }}-${{ matrix.kind }}\n" in EPHEMERAL
    assert 'SESSION="ephemeral-hub-session-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT-$KIND"' in EPHEMERAL
    assert "ephemeral-hub-session-${{ github.run_id }}-${{ github.run_attempt }}-${{ matrix.kind }}\n" in EPHEMERAL
    assert "--workflow hub-e2e-ephemeral.yml --event pull_request" in script
    assert "-f seconds=7200 -f watchdog=false" in script and 'consumer_run_id="$CONSUMER_RUN_ID"' in script
    assert 'RESULTS="ephemeral-hub-results-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT-$KIND"' in EPHEMERAL
    assert "ephemeral-hub-results-${{ github.run_id }}-${{ github.run_attempt }}-${{ matrix.kind }}\n" in EPHEMERAL
    assert "ephemeral-hub-unavailable-${{ matrix.kind }}\n" in EPHEMERAL
    assert "ephemeral-e2e-results-${{ github.run_attempt }}-${{ matrix.kind }}\n" in EPHEMERAL
    assert '"ephemeral-hub-results-$1"' in script and '-f kind="$kind" -f run_suite="$suite"' in script
    # Every artifact either job uploads carries the kind; only the PR gate's shared skip reason does not.
    for workflow in (EPHEMERAL, REQUEST):
        for job, body in _jobs(workflow)[1].items():
            for name in re.findall(r"^          name: (.*)$", body, re.M):
                assert name.endswith("-${{ matrix.kind }}") or (job, name) == ("gate", "ephemeral-hub-unavailable"), name


@pytest.mark.parametrize("kind", ["os", "jvm"])
def test_ephemeral_request_script_fetches_the_key_of_its_kind(kind, tmp_path):
    script = '''
gh() { printf '%s\\n' "$@" > "$STUB/download"; }
openssl() { :; }
export -f gh openssl
bash "$SCRIPT" key 100 2 "$STUB/pub"
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": kind}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    assert f"ephemeral-hub-public-key-2-{kind}" in (tmp_path / "download").read_text().splitlines()


def test_every_workflow_that_dispatches_a_provider_run_cancels_it_when_cancelled():
    """The provider run is a separate run in another repo: cancelling the requester does not reach it."""
    beta = (ROOT / ".github/workflows/hub-e2e-ephemeral-beta.yml").read_text()
    for workflow, consumer in ((EPHEMERAL, "github.run_id"), (beta, "github.run_id"), (REQUEST, "steps.consumer.outputs.run_id")):
        request = _jobs(workflow)[1]["request-hub"]
        assert request.count("request_ephemeral_hub.sh hub ") == 1 and "        id: hub\n" in request
        step = request.split("      - name: Cancel the provider run\n", 1)[1].split("\n      - ", 1)[0]
        assert "        if: ${{ cancelled() && steps.hub.outcome != 'skipped' }}\n" in step
        assert f"CONSUMER_RUN_ID: ${{{{ {consumer} }}}}\n" in step and "HUB_KIND: ${{ matrix.kind }}\n" in step
        assert step.rstrip().endswith("run: bash .github/scripts/request_ephemeral_hub.sh cancel")


def test_every_suite_step_on_the_shared_hub_gets_the_cancel_itself():
    """docs/agents/github-workflow.md: exec and no pipe, or a cancelled suite writes behind the purge (#648)."""
    spec = importlib.util.spec_from_file_location("watchdog_v3", ROOT / ".github/scripts/watchdog_v3.py")
    watchdog = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(watchdog)
    found = {}
    for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
        if path.name.startswith("hub-e2e-ephemeral"):
            continue
        for step in path.read_text().split("\n      - "):
            for line in step.splitlines():
                if line.lstrip().startswith("#") or not re.search(r"python3? .*tests/(e2e|sdk_conformance)_test\.py", line):
                    continue
                command = line.strip().removeprefix("run: ")
                assert re.match(r"exec python3? tests/", command), f"{path.name}: {command}"
                assert "|" not in command and not command.endswith("\\"), f"{path.name}: {command}"
                assert re.search(watchdog.TEST_PROCESS_RE, command), f"{path.name}: {command}"
                assert "          PYTHONUNBUFFERED: '1'\n" in step, f"{path.name}: {command}"
                found[path.name] = found.get(path.name, 0) + 1
    assert found == {"e2e-setup-fixtures.yml": 1, "hub-e2e.yml": 3}


@pytest.mark.parametrize("listed, consumer, cancelled", [
    ("77\n78", "100", ["77", "78"]),   # every unfinished provider run of this request
    ("", "100", []),                    # nothing dispatched yet, or already finished
    ("77", "", []),                     # cancelled before the test run was found: nothing was dispatched
])
def test_ephemeral_cancel_stops_the_provider_runs_of_this_request(listed, consumer, cancelled, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run list") echo "$MATCH" >> "$STUB/match"; printf '%s' "$LISTED" | grep . || true ;;
    "run cancel") printf '%s\\n' "$3 $4 $5" >> "$STUB/cancelled" ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
export -f gh sleep
bash "$SCRIPT" cancel
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "os", "PROVIDER": "owner/provider",
           "GH_TOKEN": "provider-token", "CONSUMER_RUN_ID": consumer, "LISTED": listed}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    done = (tmp_path / "cancelled").read_text().splitlines() if (tmp_path / "cancelled").exists() else []
    assert done == [f"{run} --repo owner/provider" for run in cancelled]
    if consumer:
        # Found by this request's own run id and kind, as the dispatch names the provider run.
        assert set((tmp_path / "match").read_text().splitlines()) == {" for owner/repo#100 (os,"}
    else:
        assert not (tmp_path / "match").exists()


@pytest.mark.parametrize("provider_state, expected", [
    ("completed success", "success"),
    ("completed failure", "failure"),
    ("completed cancelled", "failure"),
])
def test_ephemeral_verdict_posts_the_provider_runs_conclusion(provider_state, expected, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run view") echo "$PROVIDER_STATE" ;;
    "api -X") [ "$GH_TOKEN" = status-token ] || { echo "posted with the provider token" >&2; return 1; }
      printf '%s\\n' "$@" > "$STUB/posted" ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
export -f gh sleep
bash "$SCRIPT" verdict 77
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "os", "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "GH_TOKEN": "provider-token", "STATUS_TOKEN": "status-token",
           "PROVIDER_STATE": provider_state}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    posted = (tmp_path / "posted").read_text().splitlines()
    assert f"repos/owner/repo/statuses/{FORK_SHA}" in posted and f"state={expected}" in posted
    assert "context=Ephemeral e2e verdict (os)" in posted


@pytest.mark.parametrize("recorded, expected_rc", [("success", 0), ("failure", 1), ("", 1)])
def test_ephemeral_verdict_checks_the_recorded_status_when_the_post_reply_is_unreadable(recorded, expected_rc, tmp_path):
    # Live: the status was recorded but gh exited 1 on the reply ("unexpected end of JSON input").
    script = '''
gh() {
  case "$1 $2" in
    "run view") echo "completed success" ;;
    "api -X") echo "unexpected end of JSON input" >&2; return 1 ;;
    "api repos/owner/repo/commits/$PUBLIC_SHA/statuses") [ "$GH_TOKEN" = status-token ] || return 1
      [ -n "$RECORDED" ] && echo "$RECORDED" ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
export -f gh sleep
bash "$SCRIPT" verdict 77
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "os", "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "GH_TOKEN": "provider-token", "STATUS_TOKEN": "status-token", "RECORDED": recorded}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == expected_rc, result.stdout + result.stderr
    if expected_rc:
        assert "could not be posted" in result.stdout
    else:
        assert "Ephemeral e2e verdict (os): success" in result.stdout


@pytest.mark.parametrize("provider_state, lookup_ok, expected_desc", [
    ("77 in_progress ", True, "did not pass (unfinished)"),
    ("", False, "could not be read"),
])
def test_ephemeral_verdict_fails_closed_at_its_deadline(provider_state, lookup_ok, expected_desc, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run view") [ "$LOOKUP_OK" = 1 ] || return 1; echo "$PROVIDER_STATE" ;;
    "api -X") printf '%s\\n' "$@" > "$STUB/posted" ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
export -f gh sleep
bash "$SCRIPT" verdict 77
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "os", "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "GH_TOKEN": "provider-token", "STATUS_TOKEN": "status-token",
           "PROVIDER_STATE": provider_state.split(" ", 1)[1] if provider_state else "", "LOOKUP_OK": "1" if lookup_ok else "0",
           "VERDICT_DEADLINE": "0"}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    posted = (tmp_path / "posted").read_text().splitlines()
    assert "state=failure" in posted and any(expected_desc in line for line in posted), posted


def test_ephemeral_verdict_is_failure_when_no_provider_run_started(tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run view") echo "should not look up a run" >&2; return 1 ;;
    "api -X") printf '%s\\n' "$@" > "$STUB/posted" ;;
    *) return 1 ;;
  esac
}
export -f gh
bash "$SCRIPT" verdict ""
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "jvm", "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "GH_TOKEN": "provider-token", "STATUS_TOKEN": "status-token"}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    posted = (tmp_path / "posted").read_text().splitlines()
    assert "state=failure" in posted and "context=Ephemeral e2e verdict (jvm)" in posted
    assert "description=no jvm hub ran the suite to its end" in posted


@pytest.mark.parametrize("run_id, unset, expected_desc", [
    ("abc", (), "the os hub's provider run id was unusable"),
    ("77", ("PROVIDER",), "the os hub's provider run could not be read (provider secrets unavailable)"),
    ("77", ("GH_TOKEN",), "the os hub's provider run could not be read (provider secrets unavailable)"),
])
def test_ephemeral_verdict_without_a_readable_run_posts_one_failure(run_id, unset, expected_desc, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run view") echo "should not look up a run" >&2; return 1 ;;
    "api -X") printf '%s\\n' "$@" >> "$STUB/posted"; echo --- >> "$STUB/posted" ;;
    *) return 1 ;;
  esac
}
export -f gh
bash "$SCRIPT" verdict "$RUN_ID"
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "os", "PROVIDER": "owner/provider",
           "PUBLIC_SHA": FORK_SHA, "GH_TOKEN": "provider-token", "STATUS_TOKEN": "status-token", "RUN_ID": run_id}
    for name in unset:
        env.pop(name)
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "should not look up a run" not in result.stderr
    posted = (tmp_path / "posted").read_text().splitlines()
    assert posted.count("---") == 1, posted
    assert "state=failure" in posted and "context=Ephemeral e2e verdict (os)" in posted
    assert f"description={expected_desc}" in posted, posted


@pytest.mark.parametrize("passed, state, description", [
    ("true", "success", "the jvm hub's suite passed"),
    ("false", "failure", "the jvm hub's suite did not pass"),
])
def test_ephemeral_verdict_posts_the_hosts_own_answer_first(passed, state, description, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "run view") echo "should not look up a run" >&2; return 1 ;;
    "api -X") [ "$GH_TOKEN" = status-token ] || return 1; printf '%s\\n' "$@" > "$STUB/posted" ;;
    *) return 1 ;;
  esac
}
export -f gh
bash "$SCRIPT" verdict ""
'''
    env = {**os.environ, "STUB": str(tmp_path), "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"),
           "GITHUB_REPOSITORY": "owner/repo", "HUB_KIND": "jvm", "PROVIDER": "", "PUBLIC_SHA": FORK_SHA,
           "GH_TOKEN": "", "STATUS_TOKEN": "status-token", "PASSED": passed}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr
    posted = (tmp_path / "posted").read_text().splitlines()
    assert f"state={state}" in posted and f"description={description}" in posted


@pytest.mark.parametrize("event, base, request_state, artifacts, outcome", [
    ("pull_request", "present", "7 completed success", "ephemeral-hub-unavailable", "skip"),  # the gate's shared reason
    ("pull_request", "present", "7 in_progress ", "ephemeral-hub-session-100-1-jvm\nephemeral-hub-session-100-1-os", "session"),
    ("pull_request", "present", "7 completed success", "ephemeral-hub-session-100-2-os", "fail"),  # served another attempt
    ("pull_request", "present", "7 completed success", "ephemeral-hub-session-100-1-jvm", "fail"),  # served the other kind
    ("pull_request", "present", "7 completed failure", "", "fail"),
    ("pull_request", "present", "", "", "fail"),  # no request run ever appears
    ("pull_request", "absent", "", "", "base-skip"),  # the default branch predates the request workflow
    ("pull_request", "error", "7 in_progress ", "ephemeral-hub-session-100-1-os", "session"),  # lookup error waits as usual
    ("push", "success", "success", "ephemeral-hub-unavailable-jvm\nephemeral-hub-unavailable-os", "skip"),
    ("push", "success", "success", "ephemeral-hub-unavailable-jvm", "fail"),  # only the other kind's reason
    ("push", "absent", "", "ephemeral-hub-session-100-1-os", "session"),  # no base check outside PRs
    ("push", "present", "failure", "ephemeral-hub-unavailable-os", "fail"),  # stale reason from an earlier attempt
])
def test_ephemeral_test_job_waits_for_its_own_session_or_a_skip_reason(event, base, request_state, artifacts, outcome, tmp_path):
    result, output, summary = _wait_for_hub(tmp_path, event, base, request_state, artifacts, "false")
    downloads = (tmp_path / "downloads").read_text() if (tmp_path / "downloads").exists() else ""
    if outcome == "fail":
        assert result.returncode == 1 and "::error::" in result.stdout and "FOUND" not in result.stdout
    elif outcome == "skip":
        assert result.returncode == 0 and "ready=false" in output.read_text()
        assert "not configured" in summary.read_text() and "FOUND" not in result.stdout
        assert "-jvm" not in downloads
    elif outcome == "base-skip":
        message = "Ephemeral hub lane: request workflow not on the default branch; skipped."
        assert result.returncode == 0 and "ready=false" in output.read_text() and message in result.stdout
        assert message in summary.read_text() and "FOUND" not in result.stdout
    else:
        assert result.returncode == 0 and "FOUND" in result.stdout and not output.exists()
        assert downloads.split() == ["--name", "ephemeral-hub-session-100-1-os"]


@pytest.mark.parametrize("event, request_state, artifacts, run_suite, outcome", [
    ("pull_request", "7 in_progress ", "ephemeral-hub-results-100-1-os", "true", "results"),
    ("pull_request", "7 in_progress ", "ephemeral-hub-results-100-1-os", "false", "results"),  # base requests the other mode
    ("push", "", "ephemeral-hub-results-100-1-os", "true", "results"),
    ("pull_request", "7 completed success", "ephemeral-hub-results-100-2-os", "true", "ended"),  # another attempt's results
    ("pull_request", "7 completed success", "ephemeral-hub-results-100-1-jvm", "true", "ended"),  # the other kind's results
    ("push", "failure", "", "true", "ended"),
    ("pull_request", "7 in_progress ", "", "true", "120 minutes"),
    ("pull_request", "7 in_progress ", "", "false", "120 minutes"),
])
def test_ephemeral_test_job_takes_provider_run_results(event, request_state, artifacts, run_suite, outcome, tmp_path):
    result, output, _ = _wait_for_hub(tmp_path, event, "present", request_state, artifacts, run_suite)
    if outcome == "results":
        assert result.returncode == 0 and "suite=true" in output.read_text() and "FOUND" not in result.stdout
        assert (tmp_path / "results" / "reason.txt").exists() and not (tmp_path / "session").exists()
    elif outcome == "ended":
        assert result.returncode == 1 and "without results or a session for this attempt" in result.stdout
    else:
        assert result.returncode == 1 and f"No hub results or session within {outcome}." in result.stdout


@pytest.mark.parametrize("run_suite", ["true", "false"])
def test_ephemeral_test_job_skips_without_waiting(run_suite, tmp_path):
    # A request run that already skipped the lane ends the test job on its first read, in either mode.
    result, output, _ = _wait_for_hub(tmp_path, "pull_request", "present", "7 completed success",
                                      "ephemeral-hub-unavailable", run_suite)
    assert result.returncode == 0 and "ready=false" in output.read_text()
    assert not (tmp_path / "sleeps").exists()


def _wait_for_hub(tmp_path, event, base, request_state, artifacts, run_suite):
    loop = _run_block(EPHEMERAL, "        id: session\n").split("\nkey=", 1)[0]
    script = '''
sleep() { SECONDS=$((SECONDS + 600)); echo "$1" >> "$RUNNER_TEMP/sleeps"; }
gh() {
  case "$1 $2" in
    "api repos/owner/repo/contents/.github/workflows/hub-e2e-ephemeral-request.yml")
      [[ " $* " == *" ref=default-branch "* ]] || { echo "gh: missing ref" >&2; return 1; }
      case "$BASE" in
        absent) echo "gh: Not Found (HTTP 404)" >&2; return 1 ;;
        error) echo "gh: Server Error (HTTP 502)" >&2; return 1 ;;
      esac ;;
    "run list") printf '%s\\n' "$REQUEST_STATE" ;;
    "api repos/owner/repo/actions/runs/100/attempts/1/jobs") printf '%s\\n' "$REQUEST_STATE" ;;
    "api repos/owner/repo/actions/runs/"*/artifacts) printf '%s\\n' "$ARTIFACTS" ;;
    "run download")
      shift 2; while [ "$1" != --dir ]; do [ "$1" != --name ] || echo "$1 $2" >> "$RUNNER_TEMP/downloads"; shift; done
      mkdir -p "$2"; echo "Ephemeral hub lane not configured." > "$2/reason.txt" ;;
    *) return 1 ;;
  esac
}
''' + loop + "\necho FOUND\n"
    output, summary = tmp_path / "output", tmp_path / "summary"
    env = {**os.environ, "EVENT_NAME": event, "HEAD_SHA": FORK_SHA, "GITHUB_REPOSITORY": "owner/repo",
           "BASE": base, "DEFAULT_BRANCH": "default-branch", "KIND": "os",
           "GITHUB_RUN_ID": "100", "GITHUB_RUN_ATTEMPT": "1", "REQUEST_STATE": request_state, "ARTIFACTS": artifacts,
           "EPHEMERAL_RUN_SUITE": run_suite,
           "RUNNER_TEMP": str(tmp_path), "GITHUB_OUTPUT": str(output), "GITHUB_STEP_SUMMARY": str(summary)}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    return result, output, summary


PROVIDER_RESULTS = {
    "schema_version": 1, "kind": "jvm", "public_sha": FORK_SHA, "public_repo": "contributor/fork",
    "started_at": "2026-10-15T10:00:00Z", "finished_at": "2026-10-15T10:12:00Z",
    "e2e": {"status": "passed", "exit_code": 0, "passed": 300, "failed": 0, "skipped": 4, "total": 304,
            "failed_tests": []},
    "sdk": {"status": "passed", "exit_code": 0, "passed": 12, "failed": 0, "failed_tests": []},
}
FAILED_E2E = {"status": "failed", "exit_code": 1, "passed": 298, "failed": 2, "skipped": 4, "total": 304,
              "failed_tests": [{"name": "test_alpha", "message": "boom\ntrace"}, {"name": "test_beta", "message": "x"}]}


@pytest.mark.parametrize("case, changes, passes", [
    ("passed", {}, True),
    ("sdk-not-run", {"sdk": {"status": "not_run", "exit_code": None, "passed": 0, "failed": 0, "failed_tests": []}}, False),
    ("e2e-failed", {"e2e": FAILED_E2E}, False),
    ("e2e-error", {"e2e": {**PROVIDER_RESULTS["e2e"], "status": "error", "exit_code": 2}}, False),
    ("sdk-failed", {"sdk": {"status": "failed", "exit_code": 1, "passed": 11, "failed": 1,
                            "failed_tests": [{"name": "test_sdk_gamma", "message": "y"}]}}, False),
    ("other-revision", {"public_sha": "c" * 40}, False),
    ("other-kind", {"kind": "os"}, False),
    ("schema", {"schema_version": 2}, False),
    ("missing", None, False),
    ("unexpected-file", {}, False),
])
def test_ephemeral_provider_results_print_and_gate(case, changes, passes, tmp_path):
    results = tmp_path / "results"
    results.mkdir()
    if changes is not None:
        (results / "results.json").write_text(json.dumps({**PROVIDER_RESULTS, **changes}))
    if case == "unexpected-file":
        (results / "extra.sh").write_text("echo hi\n")
    (results / "e2e.log").write_text("PASS via abc-12.trycloudflare.com aa:bb:cc:dd:ee:ff\n::error::from a test\n")
    (results / "sdk.log").write_text("SDK OK\n")
    summary = tmp_path / "summary"
    env = {**os.environ, "RUNNER_TEMP": str(tmp_path), "EXPECTED_SHA": FORK_SHA, "KIND": "jvm",
           "GITHUB_STEP_SUMMARY": str(summary)}
    result = subprocess.run([_bash(), "-c", _run_block(EPHEMERAL, "name: Report provider-run results\n")],
                            env=env, capture_output=True, text=True)
    out = result.stdout
    assert (result.returncode == 0) is passes, out + result.stderr
    if case in ("missing", "unexpected-file"):
        message = "have no results.json" if case == "missing" else "hold an unexpected entry"
        assert f"::error::The provider-run results {message}." in out and "SDK OK" not in out
        return
    # All three logs print with workflow commands off, and the uploaded copies carry the same scrub.
    stop = re.search(r"^::stop-commands::(\w+)$", out, re.M).group(1)
    assert out.index("::stop-commands::") < out.index("::error::from a test") < out.index(f"::{stop}::")
    assert "SDK OK" in out and "PASS via *** ***" in out
    assert "PASS via *** ***" in (results / "e2e.log").read_text()
    if case in ("other-revision", "other-kind", "schema"):
        assert not summary.exists() and "::error::" in out.split(f"::{stop}::")[-1]
        return
    text = summary.read_text()
    e2e, sdk = {**PROVIDER_RESULTS, **changes}["e2e"], {**PROVIDER_RESULTS, **changes}["sdk"]
    assert f"E2E {e2e['status']}: passed {e2e['passed']}, failed {e2e['failed']}, skipped 4 of 304" in text
    assert f"SDK conformance {sdk['status']}: passed {sdk['passed']}" in text
    if case == "sdk-not-run":
        assert "exit none." in text and "::error::The SDK conformance leg did not run, and it may not skip." in out
    else:
        assert "did not run" not in out
    if case == "e2e-failed":
        assert "- test_alpha: boom\n" in text and "- test_beta: x" in text
    if case == "sdk-failed":
        assert "- test_sdk_gamma: y" in text
    if not passes:
        assert "::error::The provider-run suite failed; the step summary lists the failed tests." in out


@pytest.mark.parametrize("case", ["results", "no-results", "no-results-json", "unexpected-file",
                                  "unsafe-name", "nested-dir", "session", "bad-kind"])
def test_ephemeral_request_script_relays_provider_results_or_session(case, tmp_path):
    script = '''
gh() {
  case "$1 $2" in
    "workflow run") printf '%s\\n' "$@" > "$STUB/dispatch" ;;
    "run list") echo 555 ;;
    "run view") echo completed ;;
    "api repos/owner/provider/actions/runs/555/artifacts") [[ " $PROVIDER_ARTIFACTS " != *" $ARTIFACT "* ]] || echo 9 ;;
    "run download")
      shift 2; while [ "$1" != --dir ]; do shift; done; mkdir -p "$2"
      if [ "$ARTIFACT" = ephemeral-hub-555 ]; then printf x > "$2/session.key.enc"; printf x > "$2/session.json.enc"
      else
        for f in e2e.log sdk.log harness.log; do echo "$f from owner/provider with tok-secret" > "$2/$f"; done
        [ "$CASE" = no-results-json ] || echo '{"schema_version": 1}' > "$2/results.json"
        case "$CASE" in
          unexpected-file) echo hi > "$2/extra.sh" ;;
          unsafe-name) echo hi > "$2/evil name;x.log" ;;
          nested-dir) mkdir "$2/nested" ;;
        esac
      fi ;;
    *) return 1 ;;
  esac
}
sleep() { :; }
export -f gh sleep
bash "$SCRIPT" hub "$STUB/key.pem" "$STUB/out"
'''
    (tmp_path / "key.pem").write_text("public key")
    artifacts = "ephemeral-hub-555" if case == "session" else "" if case == "no-results" else "ephemeral-hub-results-555"
    env = {**os.environ, "STUB": str(tmp_path), "CASE": case, "PROVIDER_ARTIFACTS": artifacts,
           "SCRIPT": str(ROOT / ".github/scripts/request_ephemeral_hub.sh"), "GITHUB_REPOSITORY": "owner/repo",
           "GH_TOKEN": "tok-secret", "PROVIDER": "owner/provider", "PUBLIC_SHA": FORK_SHA,
           "PUBLIC_REPO": "contributor/fork", "CONSUMER_RUN_ID": "100",
           "HUB_KIND": "arm" if case == "bad-kind" else "os", "RUN_SUITE": "false" if case == "session" else "true"}
    result = subprocess.run([_bash(), "-c", script], env=env, capture_output=True, text=True)
    out, dispatch, relayed = result.stdout, tmp_path / "dispatch", tmp_path / "out"
    if case == "bad-kind":
        assert result.returncode == 1 and "HUB_KIND must be jvm or os" in out and not dispatch.exists()
        return
    args = dispatch.read_text().splitlines()
    assert "kind=os" in args and f"run_suite={env['RUN_SUITE']}" in args
    expected_error = {
        "no-results": "The hub provider run completed without suite results.",
        "no-results-json": "The provider's suite results have no results.json.",
        "unexpected-file": "The provider's suite results hold an unexpected file: extra.sh",
        # A name outside the safe set is never echoed.
        "unsafe-name": "The provider's suite results hold an entry that is not a plain, safely named file.",
        "nested-dir": "The provider's suite results hold an entry that is not a plain, safely named file.",
    }.get(case)
    if expected_error:
        assert result.returncode == 1 and f"::error::{expected_error}" in out and "evil" not in out
        # Rejected before the scrub ran.
        assert case == "no-results" or "tok-secret" in (relayed / "e2e.log").read_text()
    elif case == "results":
        assert result.returncode == 0, out + result.stderr
        for f in ("e2e.log", "sdk.log"):
            assert (relayed / f).read_text() == f"{f} from *** with ***\n"
        # The provider's stage log is accepted but never relayed.
        assert sorted(p.name for p in relayed.iterdir()) == ["e2e.log", "results.json", "sdk.log"]
    else:
        assert result.returncode == 0, out + result.stderr
        assert (relayed / "session.key.enc").exists() and not (relayed / "results.json").exists()


@pytest.mark.parametrize("kind, expected", [("os", "3"), ("jvm", "1")])
def test_ephemeral_request_script_matches_provider_run_by_consumer_token_and_kind(kind, expected):
    """The provider run is found by " for <repo>#<run id> (<kind>," since both kinds share the run id."""
    script = (ROOT / ".github/scripts/request_ephemeral_hub.sh").read_text()
    assert 'export MATCH=" for ${GITHUB_REPOSITORY}#${CONSUMER_RUN_ID} (${kind}," SINCE="$since"' in script
    program = re.search(r"--jq '(\[\.\[\] \| select\(\(\.displayTitle.*?)'", script).group(1)
    runs = json.dumps([
        {"databaseId": 1, "createdAt": "2026-10-15T10:00:00Z", "displayTitle": "Ephemeral hub a for o/r#42 (jvm, suite)"},
        {"databaseId": 2, "createdAt": "2026-10-15T10:00:00Z", "displayTitle": "Ephemeral hub a for o/r#420 (os, suite)"},
        {"databaseId": 3, "createdAt": "2026-10-15T10:00:00Z", "displayTitle": "Ephemeral hub a for o/r#42 (os, suite)"},
        {"databaseId": 4, "createdAt": "2026-10-15T09:00:00Z", "displayTitle": "Ephemeral hub a for o/r#42 (os, suite)"},
        {"databaseId": 5, "createdAt": "2026-10-15T10:00:00Z", "displayTitle": "Ephemeral hub a for o/r#42"},
    ])
    if not shutil.which("jq"):
        pytest.skip("jq is not installed")
    env = {**os.environ, "MATCH": f" for o/r#42 ({kind},", "SINCE": "2026-10-15T09:30:00Z"}
    picked = subprocess.run(["jq", "-r", program], input=runs, capture_output=True, text=True, env=env, check=True)
    assert picked.stdout.strip() == expected
