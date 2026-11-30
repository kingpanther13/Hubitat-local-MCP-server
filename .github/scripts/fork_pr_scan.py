#!/usr/bin/env python3
"""Pre-approval scan of a FORK PR's CI-executed files (issue: e2e secret exposure).

The e2e job runs the PR head's `.github/scripts/*`, `tests/*.py` and the pip
requirements it installs, with the test hub's MCP_URL / WATCHDOG_URL at job scope.
The approval click is the security boundary, so this turns "read the diff first"
into a short list: every ADDED line under the executed paths that makes a network
call, reads the environment, or changes an installed dependency.

Advisory by design -- e2e tests legitimately call the network, so findings cannot
block. Two things DO exit nonzero, because in both cases the reviewer would
otherwise approve on a report that isn't one: a change to the pinned conformance
requirements (a poisoned dependency needs no knowledge of this project and looks
like housekeeping in a diff), and a watched file whose added code it cannot read
(binary, or neither the PR diff nor the file at both commits could be fetched). The
API omits the diff of a large file, so the scan then diffs the file itself, from its
copy at the merge base and at the PR head. A maintainer who wants either blocking
case tested can dispatch hub-e2e.yml manually.

Runs from the BASE checkout with no secrets and never executes PR code -- it only
reads the PR's patch and file contents through the API.

Env: GH_TOKEN, BASE_REPO (owner/name), PR_NUMBER. SCAN_DRY_RUN=1 prints the comment
body and the exit verdict without posting, for validating the scanner itself.
"""

from __future__ import annotations

import difflib
import json
import os
import re
import subprocess
import sys

MARKER = "<!-- fork-pr-scan -->"
HARD_FAIL_PATH = "tests/sdk-conformance-requirements.txt"

# Only what the e2e job EXECUTES from the PR head: every .github/scripts entry it invokes
# (mcp_watchdog_deploy.sh, the lease/lane scripts) plus the Python it runs from tests/
# (e2e_test.py, sdk_conformance_test.py and their helpers) and the pip install of the pinned
# requirements. NOT all of tests/: BAT-v2.md and friends are manual-testing docs that nothing
# executes, and padding the list with them is how a reviewer stops reading it.
WATCHED_DIRS = (".github/scripts/",)
WATCHED_SUFFIXED = {"tests/": ".py"}

PATTERNS: list[tuple[str, str]] = [
    ("network", r"\b(curl|wget|nc|ncat|socat|ssh|scp)\b"),
    ("network", r"https?://"),
    # Call-ish use only: naming a library in an `except requests.HTTPError` is not a network call,
    # and that noise is what makes a reviewer stop reading the list.
    ("network", r"\b(requests|httpx|session)\.(get|post|put|patch|delete|head|request|Session)\b"),
    ("network", r"\b(urllib|urllib2|urllib3|http\.client|socket|aiohttp|ftplib|smtplib|telnetlib)\."),
    ("network", r"^\s*(import|from)\s+(requests|httpx|urllib|socket|aiohttp|ftplib|smtplib)\b"),
    ("network", r"\bwebhook\b"),
    ("env read", r"\$\{?(MCP_URL|WATCHDOG_URL|GH_TOKEN|GITHUB_TOKEN|HUBITAT_[A-Z_]+)\b"),
    ("env read", r"\bos\.(environ|getenv)\b"),
    ("env read", r"\b(printenv|env\s*\||set\s*\||export\s+-p)\b"),
    ("env read", r"\bsecrets\."),
    ("env read", r"::add-mask::"),
    ("obfuscation", r"\b(base64|b64encode|b64decode|hexlify|rot13|codecs\.encode)\b"),
    ("obfuscation", r"\bxxd\b|\bod\s+-"),
    ("dependency", r"\bpip\s+install\b|\buv\s+pip\b|\bnpm\s+i(nstall)?\b"),
]
COMPILED = [(label, re.compile(rx)) for label, rx in PATTERNS]
COMMENT = re.compile(r"[ \t]*#")


def gh(*args: str) -> str:
    return subprocess.run(
        ["gh", *args], check=True, capture_output=True, text=True
    ).stdout


def watched(path: str) -> bool:
    if path == HARD_FAIL_PATH or path.startswith(WATCHED_DIRS):
        return True
    return any(
        path.startswith(prefix) and path.endswith(suffix)
        for prefix, suffix in WATCHED_SUFFIXED.items()
    )


def added_lines(patch: str) -> list[tuple[int, str]]:
    """Added lines as (new-file line number, text), from the hunk headers."""
    out: list[tuple[int, str]] = []
    lineno = 0
    # Split on "\n" only, as the diff does: splitlines() also breaks at "\r" and other separators,
    # which would cut an added line in two and leave its second half uncounted.
    for raw in patch.split("\n"):
        hunk = re.match(r"^@@ -\d+(?:,\d+)? \+(\d+)", raw)
        if hunk:
            lineno = int(hunk.group(1))
            continue
        if raw.startswith("\\"):
            continue  # "\ No newline at end of file" is not a line of either copy
        if raw.startswith("+"):
            out.append((lineno, raw[1:].rstrip("\r")))
            lineno += 1
        elif not raw.startswith("-"):
            lineno += 1
    return out


def continued_lines(patch: str) -> set[int]:
    """Added lines that may continue the line before them: one ending in an odd run of backslashes,
    or one the patch doesn't show (an added line opening a hunk past line 1). bash joins a
    continued line onto that one, so a "#" there need not start a comment."""
    out: set[int] = set()
    lineno = 0
    prev: str | None = None
    for raw in patch.split("\n"):
        hunk = re.match(r"^@@ -\d+(?:,\d+)? \+(\d+)", raw)
        if hunk:
            lineno, prev = int(hunk.group(1)), None
            continue
        if raw.startswith(("\\", "-")):
            continue
        if raw.startswith("+"):
            if (prev is None and lineno > 1) or (prev is not None and (len(prev) - len(prev.rstrip("\\"))) % 2):
                out.add(lineno)
        prev = raw[1:].rstrip("\r")
        lineno += 1
    return out


def fill_missing_patches(files: list[dict], fetch) -> None:
    """Give each watched file the API served without a diff one built from its two copies.

    fetch(side, path) returns the file's text at the merge base ("base") or the PR head ("head"),
    or None when it can't be read; a file it can't read keeps no patch, so build_report blocks on it.
    """
    for f in files:
        path = f["filename"]
        if f.get("patch") or f.get("status") == "removed" or not watched(path):
            continue
        old = "" if f.get("status") == "added" else fetch("base", f.get("previous_filename") or path)
        new = fetch("head", path)
        if old is None or new is None:
            f["patch"] = None
            continue
        # Split on "\n" only: splitlines() also breaks at characters Python and bash don't
        # (\u2028, \x0c, ...), so moving code across one of those would vanish from the diff.
        # One line of context, so the line an added line may continue is in the patch.
        diff = difflib.unified_diff(old.split("\n"), new.split("\n"), lineterm="", n=1)
        # Drop the two file headers by position: an added line "++ x" is "+++ x" in the diff.
        f["patch"] = "\n".join(list(diff)[2:])


def fetch_file(repo: str, sha: str, path: str) -> str | None:
    try:
        raw = subprocess.run(
            ["gh", "api", "-H", "Accept: application/vnd.github.raw+json", f"repos/{repo}/contents/{path}?ref={sha}"],
            check=True, capture_output=True,
        ).stdout
        # A NUL byte decodes as UTF-8 but means a binary file, which must stay unreadable.
        return None if b"\x00" in raw else raw.decode("utf-8")
    except (subprocess.CalledProcessError, UnicodeDecodeError):
        return None


def _event_head_sha() -> str | None:
    try:
        with open(os.environ["GITHUB_EVENT_PATH"], encoding="utf-8") as fh:
            return json.load(fh)["pull_request"]["head"]["sha"]
    except (KeyError, OSError, ValueError, TypeError):
        return None


def build_report(files: list[dict]) -> tuple[str, bool]:
    """Return the comment body and whether the scan blocks approval."""
    findings: list[tuple[str, int, str, str]] = []
    dep_changed = []
    scanned = []
    unscannable = []
    for f in files:
        path = f["filename"]
        if not watched(path):
            continue
        if path == HARD_FAIL_PATH:
            dep_changed.append(path)
        patch = f.get("patch")
        # No patch left after fill_missing_patches means the added code could not be read. Reporting
        # such a file as scanned would hand the reviewer a clean list over code nobody read. An
        # empty built diff (a rename with no edits) was read and adds nothing.
        if patch is None and f.get("status") != "removed":
            unscannable.append(path)
            continue
        scanned.append(path)
        continued = continued_lines(patch or "")
        for lineno, text in added_lines(patch or ""):
            stripped = text.strip()
            # A comment is "#" after only the blanks bash and Python both skip; str.strip() also eats
            # characters bash reads as part of a word. A "\r" ends a Python comment, and in bash a
            # "#" right after it starts none, so a line holding one is never skipped; nor is one
            # that may continue the line before it.
            if not stripped or (COMMENT.match(text) and "\r" not in text and lineno not in continued):
                continue
            # ALL matching kinds, not the first: an exfiltration line reads the environment AND
            # calls the network, and a reviewer needs to see both against that one line. Each part
            # after a "\r" is matched too, since Python starts a new line there.
            parts = [text, *text.split("\r")[1:]]
            kinds = sorted({label for label, rx in COMPILED for part in parts if rx.search(part)})
            if kinds:
                findings.append((path, lineno, " + ".join(kinds), stripped[:200]))

    lines = [MARKER, "## Fork PR pre-approval scan", ""]
    if not scanned and not unscannable:
        lines += [
            "No changes under `.github/scripts/`, no `tests/*.py`, and no change to the pinned "
            "requirements file, so nothing the e2e job executes from this PR changed.",
        ]
    elif scanned:
        lines += [
            "The e2e job runs these files from the PR head with the test hub's MCP credentials "
            "in scope, so read the lines below before approving the run.",
            "",
            "Files scanned: " + ", ".join(f"`{p}`" for p in sorted(scanned)),
            "",
        ]
        if findings:
            lines += ["| File | Line | Kind | Added code |", "| --- | --- | --- | --- |"]
            for path, lineno, label, text in findings:
                cell = text.replace("|", "\\|").replace("`", "'").replace("\r", "\\r")
                lines.append(f"| `{path}` | {lineno} | {label} | `{cell}` |")
        else:
            # Only ever said about files actually read -- next to an unreadable diff it would be
            # the false assurance this scan exists to prevent.
            lines.append("No network calls, environment reads, or dependency changes in the added lines.")
        lines += [
            "",
            "Advisory: e2e tests make network calls as a matter of course, so these are for reading, "
            "not a verdict.",
        ]
    if dep_changed:
        lines += [
            "",
            f"**Blocking: `{HARD_FAIL_PATH}` changed.** A dependency bump reaches the runner as "
            "installed code and needs no knowledge of this project, so e2e will not be offered for "
            "approval on this PR. Vet the pins, then run the workflow manually if the change is wanted.",
        ]
    if unscannable:
        lines += [
            "",
            "**Blocking: no diff available for "
            + ", ".join(f"`{p}`" for p in sorted(unscannable))
            + ".** The file is binary, or neither its diff nor its copies at the merge base and the "
            "PR head could be read, so this scan cannot report what it adds. Read it at the PR head; "
            "e2e is not offered for approval until it is scannable, and a manual workflow run is "
            "the way through.",
        ]

    return "\n".join(lines), bool(dep_changed or unscannable)


def main() -> int:
    repo = os.environ["BASE_REPO"]
    pr = os.environ["PR_NUMBER"]

    pages = json.loads(gh("api", f"repos/{repo}/pulls/{pr}/files?per_page=100", "--paginate", "--slurp"))
    files = [f for page in pages for f in page]
    pull = json.loads(gh("api", f"repos/{repo}/pulls/{pr}"))
    head_repo = (pull["head"].get("repo") or {}).get("full_name") or repo
    head_sha = pull["head"]["sha"]
    # The e2e job checks out the event's head; a push since then makes the file list above describe
    # other code, and that push starts its own run, which scans it.
    event_sha = _event_head_sha()
    if event_sha and event_sha != head_sha:
        print(f"::error::the PR head moved from {event_sha} to {head_sha} after this run started; "
              "the run for the new head scans it.")
        return 1
    # The PR's file diffs are taken against the merge base, so the self-built ones are too.
    merge_base = json.loads(gh("api", f"repos/{repo}/compare/{pull['base']['sha']}...{head_sha}"))["merge_base_commit"]["sha"]
    fill_missing_patches(files, lambda side, path: fetch_file(
        repo if side == "base" else head_repo, merge_base if side == "base" else head_sha, path))
    body, blocking = build_report(files)
    print(body)

    if os.environ.get("SCAN_DRY_RUN") == "1":
        print(f"::notice::dry run -- not posting; would exit {1 if blocking else 0}")
        return 0

    existing = json.loads(gh("api", f"repos/{repo}/issues/{pr}/comments?per_page=100", "--paginate", "--slurp"))
    existing = [c for page in existing for c in page]
    mine = next((c for c in existing if MARKER in (c.get("body") or "")), None)
    try:
        if mine:
            gh("api", "-X", "PATCH", f"repos/{repo}/issues/comments/{mine['id']}", "-f", f"body={body}")
        else:
            gh("api", "-X", "POST", f"repos/{repo}/issues/{pr}/comments", "-f", f"body={body}")
    except subprocess.CalledProcessError as exc:
        print(f"::error::could not post the scan comment: {exc.stderr}", file=sys.stderr)
        return 1

    if blocking:
        print("::error::fork scan blocks approval (pinned-dependency change, or a file it could "
              "not read) -- see the scan comment.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
