#!/usr/bin/env python3
"""PR guard: block PRs that modify bookkeeping files.

Release bookkeeping (version strings, packageManifest.json releaseNotes and
dateReleased, README Version History, CHANGELOG.md) is maintained exclusively
by the release bot. Don't hand-write CHANGELOG entries in PRs either — the
bot generates CHANGELOG entries from merged PR titles (and optional
'## Release notes' sections in PR bodies) at release time.

Reads env:
  BASE_REF - git ref of the PR base the checkout was merged onto (the merge
             commit's first parent; 'origin/main' on a dispatch)

Exits 0 on pass, 1 on fail. Emits ::error:: annotations for CI.
"""

import json
import os
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parents[2]


def git(*args: str) -> str:
    return subprocess.run(
        ["git", *args], capture_output=True, text=True, check=True, cwd=ROOT
    ).stdout


def file_at_ref(ref: str, path: str) -> str:
    try:
        return git("show", f"{ref}:{path}")
    except subprocess.CalledProcessError:
        return ""


def extract_first(text: str, pattern: str, flags: int = 0) -> str | None:
    m = re.search(pattern, text, flags)
    return m.group(1) if m else None


def extract_version_history(readme: str) -> str:
    # `|\Z` handles the case where Version History is the last section in the
    # file — otherwise the lookahead fails and we silently return empty.
    m = re.search(
        r"^## Version History\s*\n(.*?)(?=^## |\Z)",
        readme,
        re.MULTILINE | re.DOTALL,
    )
    return m.group(1) if m else ""


def check_bookkeeping(base_ref: str) -> list[str]:
    errors: list[str] = []

    version_sources = [
        (
            "hubitat-mcp-server.groovy",
            r"^\s*\*\s*Version:\s*(\d+\.\d+\.\d+)",
            re.MULTILINE,
            "server header comment",
        ),
        (
            "hubitat-mcp-server.groovy",
            r'def\s+currentVersion\s*\(\)\s*\{\s*\n\s*return\s+"(\d+\.\d+\.\d+)"',
            0,
            "currentVersion() return value",
        ),
        (
            "hubitat-mcp-rule.groovy",
            r"^\s*\*\s*Version:\s*(\d+\.\d+\.\d+)",
            re.MULTILINE,
            "rule header comment",
        ),
    ]
    for path, pattern, flags, label in version_sources:
        before = extract_first(file_at_ref(base_ref, path), pattern, flags)
        after = extract_first((ROOT / path).read_text(), pattern, flags)
        if before != after:
            errors.append(
                f"{path}: {label} changed ({before} -> {after}). "
                "Version bumps in PRs are blocked — the release bot handles this."
            )

    before_manifest_text = file_at_ref(base_ref, "packageManifest.json")
    after_manifest_text = (ROOT / "packageManifest.json").read_text()
    try:
        before_manifest = json.loads(before_manifest_text) if before_manifest_text else {}
        after_manifest = json.loads(after_manifest_text)
    except json.JSONDecodeError as e:
        errors.append(f"packageManifest.json: invalid JSON ({e}).")
        return errors

    for field in ("version", "dateReleased", "releaseNotes"):
        if before_manifest.get(field) != after_manifest.get(field):
            errors.append(
                f"packageManifest.json: '{field}' changed. "
                "This field cannot be modified in PRs — the release bot handles this."
            )

    before_readme = file_at_ref(base_ref, "README.md")
    after_readme = (ROOT / "README.md").read_text()
    if extract_version_history(before_readme) != extract_version_history(after_readme):
        errors.append(
            "README.md: '## Version History' section changed. "
            "This section cannot be modified in PRs — the release bot handles this."
        )

    before_changelog = file_at_ref(base_ref, "CHANGELOG.md")
    after_changelog = (ROOT / "CHANGELOG.md").read_text()
    if before_changelog and before_changelog != after_changelog:
        errors.append(
            "CHANGELOG.md: changed. This file cannot be modified in PRs — "
            "the release bot generates entries from merged PR titles at release time. "
            "To customize your entry, add a '## Release notes' section to your PR body."
        )

    return errors


AGENTS_MAX_CHARS = 16_000
AGENTS_MAX_LINES = 200
AGENTS_MAX_BYTES = 32_768  # Codex stops reading project instructions here, and it counts bytes
CLAUDE_IMPORT = "@AGENTS.md"


def check_agents_claude_sync() -> list[str]:
    """CLAUDE.md must be exactly the one-line import of AGENTS.md.

    Most agent harnesses read AGENTS.md; Claude Code reads CLAUDE.md and follows
    an `@AGENTS.md` import, so there is one file to edit. A symlink is not used
    because a Windows checkout with core.symlinks=false turns it into a text
    file holding the target path.

    Skip rule: if NEITHER file exists (a fork that has not adopted the
    convention), pass silently.
    """
    errors: list[str] = []
    agents = ROOT / "AGENTS.md"
    claude = ROOT / "CLAUDE.md"
    if not agents.exists() and not claude.exists():
        return errors
    if not agents.exists():
        errors.append(
            "CLAUDE.md exists but AGENTS.md is missing. AGENTS.md holds the instructions; "
            f"restore it. CLAUDE.md holds only the line `{CLAUDE_IMPORT}`."
        )
        return errors
    if not claude.exists():
        errors.append(
            f"AGENTS.md exists but CLAUDE.md is missing. Create CLAUDE.md with the single line `{CLAUDE_IMPORT}`: "
            "Claude Code reads CLAUDE.md and follows the import."
        )
        return errors
    if claude.read_text(encoding="utf-8").strip() != CLAUDE_IMPORT:
        errors.append(
            f"CLAUDE.md must contain only the line `{CLAUDE_IMPORT}`. Put instructions in AGENTS.md "
            "(do not copy AGENTS.md over CLAUDE.md)."
        )
    return errors


def check_agents_size() -> list[str]:
    """The root AGENTS.md stays small enough for every agent to read whole.

    Codex stops reading project instructions at 32 KiB, and a long always-loaded
    file is followed less well. Detail belongs in a chapter under docs/agents/.
    """
    agents = ROOT / "AGENTS.md"
    if not agents.exists():
        return []
    text = agents.read_text(encoding="utf-8").replace("\r\n", "\n")
    errors: list[str] = []
    chars, lines = len(text), len(text.splitlines())
    if chars > AGENTS_MAX_CHARS:
        errors.append(
            f"AGENTS.md is {chars} characters; the limit is {AGENTS_MAX_CHARS}. "
            "Move detail into a chapter under docs/agents/ and link it."
        )
    if lines > AGENTS_MAX_LINES:
        errors.append(
            f"AGENTS.md is {lines} lines; the limit is {AGENTS_MAX_LINES}. "
            "Move detail into a chapter under docs/agents/ and link it."
        )
    size = len(text.encode("utf-8"))
    if size > AGENTS_MAX_BYTES:
        errors.append(
            f"AGENTS.md is {size} bytes; the limit is {AGENTS_MAX_BYTES}. "
            "Move detail into a chapter under docs/agents/ and link it."
        )
    return errors


# Any indentation: a fence inside a list item is indented by the item's content offset.
_FENCE = re.compile(r"^\s*(`{3,}|~{3,})(.*)$")
_INLINE_CODE = re.compile(r"`[^`\n]*`")
# The destination is either <in angle brackets> (spaces allowed) or a run with no spaces, in
# which parentheses must balance: docs/guide(v2).md.
_LINK = re.compile(r"(?<!\!)\[[^\]\n]*\]\((?:<([^>\n]*)>|((?:[^()\s]|\([^()\s]*\))+))(?:\s+\"[^\"]*\")?\)")
_REF_USE = re.compile(r"(?<!\!)\[([^\]\n]+)\]\[([^\]\n]*)\]")
# A shortcut reference: `[label]` on its own, not part of another link form or a definition.
_REF_SHORTCUT = re.compile(r"(?<![\]\\!])\[([^\]\n]+)\](?![\[(:])")
_REF_DEF = re.compile(r"^ {0,3}\[([^\]\n]+)\]:\s*(?:<([^>\n]*)>|(\S+))")
_QUOTE = re.compile(r"^\s*(?:>\s?)+")
_HEADING = re.compile(r"^#{1,6}\s+(.*?)\s*#*\s*$")


def _prose_lines(text: str) -> list[str]:
    """The lines of a Markdown document outside fenced code blocks.

    A fence closes only on a line of the same character, at least as long as the
    opening one and with nothing after it, so a shorter or different fence shown
    inside a block does not end it.
    """
    out: list[str] = []
    fence: tuple[str, int] | None = None
    for line in text.replace("\r\n", "\n").split("\n"):
        # A fence may sit inside a blockquote: drop the `>` markers before looking for it.
        m = _FENCE.match(_QUOTE.sub("", line))
        if fence is None:
            # An opening backtick fence cannot have a backtick in its info string.
            if m and not (m.group(1)[0] == "`" and "`" in m.group(2)):
                fence = (m.group(1)[0], len(m.group(1)))
                continue
            out.append(line)
        elif m and m.group(1)[0] == fence[0] and len(m.group(1)) >= fence[1] and not m.group(2).strip():
            fence = None
    return out


def _link_targets(text: str) -> list[str]:
    """Every link destination used in a document: inline links, and reference-style
    links (full, collapsed and shortcut) resolved through their `[label]: destination` definitions."""
    lines = _prose_lines(text)
    definitions = {m.group(1).strip().lower(): m.group(2) or m.group(3) for line in lines if (m := _REF_DEF.match(line))}
    targets: list[str] = []
    for line in lines:
        prose = _INLINE_CODE.sub("", line)
        targets += [bracketed or plain for bracketed, plain in _LINK.findall(prose)]
        for label_text, label in _REF_USE.findall(prose):
            target = definitions.get((label or label_text).strip().lower())
            if target:
                targets.append(target)
        # A bracketed word is a link only when a definition names it; otherwise it is text.
        for label in _REF_SHORTCUT.findall(_LINK.sub("", _REF_USE.sub("", prose))):
            target = definitions.get(label.strip().lower())
            if target:
                targets.append(target)
    return targets


def _split_target(target: str) -> tuple[str, str]:
    """A local link's file path and anchor, each percent-decoded once."""
    path, _, anchor = target.partition("#")
    return unquote(path), unquote(anchor)


def _heading_anchors(text: str) -> set[str]:
    """GitHub's anchor for each heading: lower-case, punctuation dropped, spaces to hyphens."""
    anchors: set[str] = set()
    seen: dict[str, int] = {}
    for line in _prose_lines(text):
        m = _HEADING.match(line)
        if not m:
            continue
        title = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", m.group(1))
        slug = re.sub(r"[^\w\- ]", "", title.replace("`", "").lower()).replace(" ", "-")
        n = seen.get(slug, 0)
        seen[slug] = n + 1
        anchors.add(slug if n == 0 else f"{slug}-{n}")
    return anchors


def _checked_docs() -> list[Path]:
    docs = [ROOT / "AGENTS.md", ROOT / ".github" / "pull_request_template.md"]
    docs += sorted((ROOT / "docs").rglob("*.md")) if (ROOT / "docs").exists() else []
    return [d for d in docs if d.exists()]


def check_doc_links() -> list[str]:
    """Every local link and heading anchor in AGENTS.md, docs/ and the PR template resolves.

    Inline and reference-style links are both checked. Links inside inline code
    and fenced blocks are skipped. The PR template's links are read from the repo
    root: its text is used as a PR body, not viewed from .github/.
    """
    errors: list[str] = []
    template = ROOT / ".github" / "pull_request_template.md"
    for doc in _checked_docs():
        base = ROOT if doc == template else doc.parent
        rel = doc.relative_to(ROOT).as_posix()
        for target in _link_targets(doc.read_text(encoding="utf-8")):
            if re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", target):
                continue  # http:, https:, mailto:
            path, anchor = _split_target(target)
            dest = doc if not path else (base / path)
            if not dest.exists():
                errors.append(f"{rel}: link to '{target}' points at a file that does not exist.")
                continue
            if anchor and dest.is_file() and dest.suffix.lower() == ".md":
                if anchor.lower() not in _heading_anchors(dest.read_text(encoding="utf-8")):
                    errors.append(f"{rel}: link to '{target}' names a heading that does not exist.")
    return errors


def check_agent_chapters_linked() -> list[str]:
    """Every chapter under docs/agents/ is linked from the root AGENTS.md, so none is orphaned.

    Links are compared by the file they resolve to, so `docs/agents/x.md` and
    `./docs/agents/x.md` both count.
    """
    agents = ROOT / "AGENTS.md"
    chapters = ROOT / "docs" / "agents"
    if not agents.exists() or not chapters.exists():
        return []
    linked = set()
    for target in _link_targets(agents.read_text(encoding="utf-8")):
        if re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", target):
            continue
        path, _ = _split_target(target)
        if path:
            linked.add((ROOT / path).resolve())
    return [
        f"docs/agents/{c.name} is not linked from AGENTS.md. Add a line saying when to read it."
        for c in sorted(chapters.glob("*.md")) if c.resolve() not in linked
    ]


def check_workflow_main_push_credentials() -> list[str]:
    """Any workflow that pushes to MAIN must check out with the release deploy key.

    Run 27445202166 (post-#269): rebuild-bundle.yml pushed to main with the default
    GITHUB_TOKEN and was rejected by main's ruleset (GH013, required status checks),
    leaving main's committed bundle zip stale against the app's #includes until a
    hotfix. The incompatibility is knowable statically -- release.yml documents that
    a GITHUB_TOKEN push to main is rejected and pushes via secrets.RELEASE_DEPLOY_KEY
    -- so this REQUIRED check fails the PR that wires such a workflow, instead of
    letting it fail on its first post-merge run. (Static limit: this proves the
    credential is WIRED, not that the key works -- release.yml proves the key on
    every release.)
    """
    errors: list[str] = []
    push_to_main = re.compile(r"git push\b[^\n|&;]*\borigin\b[^\n|&;]*\b(?:HEAD:)?main\b")
    deploy_key = "ssh-key: ${{ secrets.RELEASE_DEPLOY_KEY }}"
    workflows = sorted((ROOT / ".github" / "workflows").glob("*.yml"))
    matched: list[str] = []
    for wf in workflows:
        text = wf.read_text(encoding="utf-8")
        if not push_to_main.search(text):
            continue
        matched.append(wf.name)
        if deploy_key not in text:
            errors.append(
                f".github/workflows/{wf.name} pushes to main without checking out via "
                f"'{deploy_key}'. main's ruleset rejects a GITHUB_TOKEN push (GH013, run "
                "27445202166) -- the push will fail on its first post-merge run. Add the "
                "deploy-key checkout the way release.yml and rebuild-bundle.yml do."
            )
    # Self-check against a vacuous pattern: the known main-pushers must match, or the
    # regex has drifted and this guard is silently checking nothing.
    for known in ("release.yml", "rebuild-bundle.yml"):
        if (ROOT / ".github" / "workflows" / known).exists() and known not in matched:
            errors.append(
                f"pr_guard self-check: {known} no longer matches the push-to-main pattern -- "
                "either its push changed shape (update the pattern in "
                "check_workflow_main_push_credentials) or it stopped pushing to main "
                "(update the known-pushers list)."
            )
    return errors


def main() -> int:
    base_ref = os.environ.get("BASE_REF", "origin/main")
    errors = (check_bookkeeping(base_ref) + check_agents_claude_sync() + check_agents_size()
              + check_doc_links() + check_agent_chapters_linked() + check_workflow_main_push_credentials())
    for e in errors:
        print(f"::error::{e}")
    if errors:
        print(f"\n{len(errors)} PR guard check(s) failed.", file=sys.stderr)
        return 1
    print("PR guard: all checks passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
