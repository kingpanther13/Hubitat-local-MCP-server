"""The mailbox a hub request is answered in (.github/scripts/ephemeral_hub_mailbox.py), on loopback."""
import base64
import gzip
import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[1] / ".github/scripts/ephemeral_hub_mailbox.py"
spec = importlib.util.spec_from_file_location("ephemeral_hub_mailbox", SCRIPT)
mailbox = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mailbox)
KEY = "k" * 40
pytestmark = pytest.mark.skipif(shutil.which("openssl") is None, reason="needs openssl")


def test_only_the_same_key_and_purpose_open_a_sealed_message():
    sealed = mailbox.seal(KEY, "pointer", {"i": "1", "t": "name"})
    assert mailbox.unseal(KEY, "pointer", sealed) == {"i": "1", "t": "name"} and b"name" not in sealed
    changed = sealed[:-1] + bytes([sealed[-1] ^ 1])
    for key, purpose, data in ((KEY[:-1] + "x", "pointer", sealed), (KEY, "state:1", sealed), (KEY, "pointer", changed), (KEY, "pointer", b"HCR1")):
        with pytest.raises(mailbox.EnvelopeError):
            mailbox.unseal(key, purpose, data)
    with pytest.raises(mailbox.EnvelopeError):
        mailbox.seal("short", "pointer", {})


def test_the_tunnel_credentials_never_travel_unencrypted():
    with pytest.raises(OSError, match="not a tunnel address"):
        mailbox.call("http://box-1.example.com/")


@pytest.mark.skipif(shutil.which("jq") is None, reason="needs jq")
def test_every_part_of_the_tunnel_secret_is_hidden_from_the_log():
    pool = {"port": 1, "client_id": "id-x", "client_secret": "secret-x", "slots": [{"host": "box-1.example.com", "token": "token-1"}, {"host": "box-2.example.com", "token": "token-2"}]}

    def hide(value):
        return subprocess.run(["bash", str(SCRIPT.with_name("request_ephemeral_hub.sh")), "hide"], env=os.environ | {"EPHEMERAL_HUB_TUNNELS": value},
                              capture_output=True, text=True, check=False)

    result = hide(json.dumps(pool))
    assert result.returncode == 0 and all(line.startswith("::add-mask::") for line in result.stdout.splitlines())
    hidden = {line.removeprefix("::add-mask::") for line in result.stdout.splitlines()}
    assert hidden == {"id-x", "secret-x", "token-1", "token-2", "box-1.example.com", "box-2.example.com", "box-1", "box-2", "example.com"}
    broken = hide("token-1 is not JSON")
    assert broken.returncode == 1 and "token-1" not in broken.stdout + broken.stderr


class GitHub:
    """The refs, commits and runs of a repository, as much of them as taking a tunnel needs."""
    def __init__(self, runs):
        self.refs, self.commits, self.runs = {}, {}, runs

    def __call__(self, method, path, body=None):
        def refuse(code):
            raise mailbox.urllib.error.HTTPError(path, code, "", {}, None)
        if path == "":
            return {"node_id": "repo"}
        if path == "graphql":
            [update] = body["variables"]["input"]["refUpdates"]
            if self.refs.get(update["name"]) != update["beforeOid"]:
                return {"errors": [{"message": "Something went wrong"}]}
            self.refs[update["name"]] = update["afterOid"]
            return {"data": {}}
        if path == "git/commits":
            self.commits[str(len(self.commits))] = body["message"]
            return {"sha": str(len(self.commits) - 1)}
        if path == "git/refs":
            return refuse(422) if body["ref"] in self.refs else self.refs.update({body["ref"]: body["sha"]})
        if path.startswith("git/commits/"):
            return {"message": self.commits[path.rpartition("/")[2]]}
        if path.startswith("actions/"):
            return {"status": self.runs[path]} if path in self.runs else refuse(404)
        name = path.replace("git/ref/", "refs/").replace("git/refs/", "refs/")
        if name not in self.refs:
            return refuse(404)
        return self.refs.pop(name) and None if method == "DELETE" else {"object": {"sha": self.refs[name]}}


def test_a_tunnel_has_one_job_at_a_time(monkeypatch, tmp_path):
    github = GitHub({"actions/runs/1/attempts/1": "in_progress"})
    monkeypatch.setattr(mailbox, "github", github)

    def claim(run):
        for name, value in (("GITHUB_RUN_ID", run), ("GITHUB_RUN_ATTEMPT", "1"), ("GITHUB_SHA", "a" * 40)):
            monkeypatch.setenv(name, value)
        return mailbox.claim(3)

    assert claim("1") and not claim("2")
    (tmp_path / "taken").write_text("3")
    mailbox.release(tmp_path)
    assert claim("2")                      # given back; run 2 is one GitHub no longer knows
    assert claim("1") and not claim("3")   # so what it left behind is free
    github.runs["actions/runs/1/attempts/1"] = "completed"
    assert claim("3")                      # a killed job's tunnel is free once its run is over

    # Two jobs find the same tunnel left behind: job 5 takes it after job 4 has read who left it.
    github.runs |= {"actions/runs/3/attempts/1": "completed", "actions/runs/5/attempts/1": "in_progress"}
    found, won = mailbox.found, []

    def meanwhile(path):
        answer = found(path)
        if path == "actions/runs/3/attempts/1" and not won:
            won.append(None)
            won[0] = claim("5")
        return answer

    monkeypatch.setattr(mailbox, "found", meanwhile)
    assert not claim("4") and won == [True]
    assert github.commits[github.refs[mailbox.TAKEN + "3"]] == "5/1"


def test_a_request_is_withdrawn_while_tunnels_are_taken(monkeypatch, tmp_path):
    mine, old = f"{int(time.time())}-mine", "1000000000-old"
    refs = {mailbox.REFS + mine, mailbox.REFS + old, mailbox.TAKEN + "3"}

    def urlopen(request, timeout):
        path = request.full_url.removeprefix("https://api.github.com/repos/o/r/git/")
        if request.method == "DELETE":
            refs.remove(path)
            return io.BytesIO(b"")
        return io.BytesIO(json.dumps([{"ref": ref} for ref in sorted(refs) if ref.startswith(path.replace("matching-refs/", "refs/"))]).encode())

    monkeypatch.setattr(mailbox.urllib.request, "urlopen", urlopen)
    monkeypatch.setenv("GH_TOKEN", "t")
    monkeypatch.setenv("GITHUB_REPOSITORY", "o/r")
    (tmp_path / "ref").write_text(mine)
    mailbox.withdraw(tmp_path)
    assert refs == {mailbox.TAKEN + "3"}


def _run(*arguments, box, check=True):
    env = {name: value for name, value in os.environ.items() if name not in ("GH_TOKEN", "GITHUB_REPOSITORY")} | {"EPHEMERAL_HUB_KEY": KEY}
    return subprocess.run([sys.executable, str(SCRIPT), *arguments, "--mailbox", str(box)], env=env, capture_output=True, text=True, timeout=90, check=check)


@pytest.fixture
def opened(tmp_path):
    box = tmp_path / "box"
    _run("open", "--local", "--revision", "a" * 40, "--source-repository", "o/r", "--consumer", "1/2", box=box)
    pointer = (box / "ref").read_text().partition("-")[2]
    pointer = mailbox.unseal(KEY, "pointer", base64.urlsafe_b64decode(pointer + "=" * (-len(pointer) % 4)))
    yield box, pointer["t"], pointer["i"]
    _run("finish", box=box)


def _reply(address, request, key=KEY, **message):
    return mailbox.call(address + "/reply", data=mailbox.seal(key, "reply:" + request, {"id": request, **message}))[0]


def test_the_results_arrive_and_the_host_learns_when_the_request_ends(opened, tmp_path, monkeypatch):
    box, address, request = opened
    assert len((box / "ref").read_text()) < 250  # one path component of a git ref
    status, _headers, body = mailbox.call(address + "/request")
    asked = mailbox.unseal(KEY, "request:" + request, body)
    assert status == 200 and asked["revision"] == "a" * 40 and asked["consumer"] == "1/2"
    assert mailbox.call(address + "/anything")[0] == 404
    assert _reply(address, request, key="x" * 40, state="failed") == 403
    files = {"results.json": base64.b64encode(gzip.compress(b"{}")).decode()}
    for first, lines in ((0, ["[PASS] one"]), (0, ["[PASS] one", "[PASS] ::error::two"]), (5, ["[PASS] lost"]), (2, ["##[error]three\x1b"])):
        assert _reply(address, request, state="testing", first=first, lines=lines) == 204   # the second repeats what the first already brought
    assert _reply(address, request, state="done", passed=False, files=files) == 204
    assert _reply(address, request, state="failed", reason="too late") == 204  # accepted, and ignored
    monkeypatch.setenv("GITHUB_OUTPUT", str(tmp_path / "output"))
    result = _run("wait", "--results", str(tmp_path / "results"), box=box)
    # The live lines come from the pull request's code: none of them may read as a command to GitHub.
    assert [line for line in result.stdout.splitlines() if "|" in line] == ["  | [PASS] one", "  | [PASS] : :error: :two", "  | # #[error]three?"]
    assert "The tests did not pass." in result.stdout and (tmp_path / "results/results.json").read_bytes() == b"{}"
    assert (tmp_path / "output").read_text() == "passed=false\n"

    def state():
        return mailbox.unseal(KEY, "state:" + request, mailbox.call(address + "/state")[2])

    assert state() == {"finished": False}
    (box / "finished").touch()
    assert state() == {"finished": True} and (box / "told").exists()


@pytest.mark.parametrize("name", ["../x", "/etc/x", ".hidden", "a b", ""])
def test_a_result_cannot_choose_its_path(name, opened, tmp_path):
    box, address, request = opened
    _reply(address, request, state="done", passed=True, files={name: base64.b64encode(gzip.compress(b"x")).decode()})
    result = _run("wait", "--results", str(tmp_path / "results"), box=box, check=False)
    assert result.returncode == 1 and "unexpected name" in result.stderr and list((tmp_path / "results").iterdir()) == []


def test_a_refusal_is_reported_without_markup(opened, tmp_path):
    box, address, request = opened
    _reply(address, request, state="failed", reason="no\n::add-mask::x")
    result = _run("wait", "--results", str(tmp_path / "results"), "--restarts", "0", box=box, check=False)
    assert result.returncode == 1 and "::warning::The hub run failed: noadd-maskx." in result.stderr
    assert json.loads((box / "reply.json").read_text())["state"] == "failed"


def test_a_host_that_never_answers_or_brings_nothing_ends_the_wait(opened, tmp_path):
    box, address, request = opened
    result = _run("wait", "--results", str(tmp_path / "results"), "--answer-minutes", "0.05", box=box, check=False)
    assert result.returncode == 1 and "did not answer" in result.stderr
    _reply(address, request, state="testing")
    result = _run("wait", "--results", str(tmp_path / "results"), "--minutes", "0.05", box=box, check=False)
    assert result.returncode == 1 and "No results within" in result.stderr and not (tmp_path / "results").exists()


def test_a_lost_run_is_asked_for_once_more(opened, tmp_path):
    box, address, request = opened
    first = (box / "ref").read_text()
    _reply(address, request, state="failed", reason="the add-on was restarted")
    waiting = subprocess.Popen([sys.executable, str(SCRIPT), "wait", "--results", str(tmp_path / "results"), "--mailbox", str(box)],
                               env=os.environ | {"EPHEMERAL_HUB_KEY": KEY, "GH_TOKEN": ""}, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    for _ in range(100):
        if (box / "ref").read_text() not in ("", first):
            break
        time.sleep(0.2)
    pointer = (box / "ref").read_text().partition("-")[2]
    again = mailbox.unseal(KEY, "pointer", base64.urlsafe_b64decode(pointer + "=" * (-len(pointer) % 4)))["i"]
    asked = mailbox.unseal(KEY, "request:" + again, mailbox.call(address + "/request")[2])
    assert again != request and asked["revision"] == "a" * 40 and asked["consumer"] == "1/2"
    assert _reply(address, request, state="done", passed=True, files={}) == 403   # the lost run has no say any more
    files = {"results.json": base64.b64encode(gzip.compress(b"{}")).decode()}
    assert _reply(address, again, state="done", passed=True, files=files) == 204
    output = waiting.communicate(timeout=30)[0]
    assert waiting.returncode == 0 and "Asking for it once more" in output and "The tests passed." in output, output
