"""pytest unit tests for .github/scripts/pr_guard.py

Covers: extract_first, extract_version_history, and the pure logic of
check_bookkeeping via monkeypatching git and file reads.
"""

import os
import re
import sys

# Make pr_guard importable without installing it.
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", ".github", "scripts"))

import pr_guard

# ---------------------------------------------------------------------------
# extract_first
# ---------------------------------------------------------------------------

def test_extract_first_basic_match():
    """Returns the first capture group when the pattern matches."""
    result = pr_guard.extract_first("Version: 1.2.3", r"Version:\s*(\d+\.\d+\.\d+)")
    assert result == "1.2.3"


def test_extract_first_multiline_flag():
    """re.MULTILINE flag is forwarded correctly."""
    text = "preamble\n * Version: 4.5.6\nmore"
    result = pr_guard.extract_first(text, r"^\s*\*\s*Version:\s*(\d+\.\d+\.\d+)", re.MULTILINE)
    assert result == "4.5.6"


def test_extract_first_no_match_returns_none():
    """Returns None when the pattern does not match."""
    result = pr_guard.extract_first("nothing here", r"(\d+\.\d+\.\d+)")
    assert result is None


def test_extract_first_empty_string_returns_none():
    """Returns None for empty input string."""
    result = pr_guard.extract_first("", r"(\d+)")
    assert result is None


def test_extract_first_returns_first_capture_not_whole_match():
    """Returns only the capture group, not the whole match."""
    result = pr_guard.extract_first("prefix 99 suffix", r"prefix (\d+) suffix")
    assert result == "99"


# ---------------------------------------------------------------------------
# extract_version_history
# ---------------------------------------------------------------------------

def test_extract_version_history_basic():
    """Extracts content between '## Version History' and the next heading."""
    readme = "## Some Section\nfoo\n\n## Version History\n- v1.0 stuff\n\n## Next Section\nbar"
    result = pr_guard.extract_version_history(readme)
    assert "v1.0 stuff" in result
    assert "foo" not in result
    assert "bar" not in result


def test_extract_version_history_last_section():
    """Works when Version History is the last section (no trailing heading)."""
    readme = "## Intro\nsome text\n\n## Version History\n- v2.0 something\n- v1.0 old"
    result = pr_guard.extract_version_history(readme)
    assert "v2.0 something" in result
    assert "v1.0 old" in result


def test_extract_version_history_missing_returns_empty():
    """Returns empty string when there is no Version History section."""
    readme = "## Introduction\nnothing relevant\n\n## Usage\ncommands here"
    result = pr_guard.extract_version_history(readme)
    assert result == ""


def test_extract_version_history_empty_input():
    """Returns empty string for empty input."""
    result = pr_guard.extract_version_history("")
    assert result == ""


def test_extract_version_history_not_contaminated_by_other_sections():
    """Content from adjacent sections does not bleed into the extracted block."""
    readme = (
        "## Before\nshould not appear\n\n"
        "## Version History\nv3.0 release\n\n"
        "## After\nalso should not appear"
    )
    result = pr_guard.extract_version_history(readme)
    assert "should not appear" not in result
    assert "also should not appear" not in result
    assert "v3.0 release" in result


# ---------------------------------------------------------------------------
# check_bookkeeping — monkeypatched pure-logic tests
# ---------------------------------------------------------------------------

def _make_groovy(version: str) -> str:
    """Minimal groovy stub with the two version patterns pr_guard reads."""
    return (
        f" * Version: {version}\n"
        f"def currentVersion() {{\n"
        f'    return "{version}"\n'
        f"}}\n"
    )


def _make_manifest(version: str, date_released: str = "2026-01-01",
                   release_notes: str = "v{v} - 2026-01-01\n- initial") -> str:
    import json
    return json.dumps({
        "version": version,
        "dateReleased": date_released,
        "releaseNotes": release_notes.format(v=version),
    })


def test_check_bookkeeping_clean_pass(monkeypatch, tmp_path):
    """No errors when none of the bookkeeping fields changed."""
    version = "0.11.0"
    server_groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    manifest_text = _make_manifest(version)
    readme = "## Version History\n- v0.11.0 release\n"

    # Patch git (simulates base ref) and file reads (simulates working tree)
    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return server_groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return manifest_text
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return "## Changelog\n- 0.11.0 initial"
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    # Write matching files to tmp_path so ROOT reads return same content
    (tmp_path / "hubitat-mcp-server.groovy").write_text(server_groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(manifest_text)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("## Changelog\n- 0.11.0 initial")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert errors == []


def test_check_bookkeeping_version_changed(monkeypatch, tmp_path):
    """Error reported when groovy server version is bumped."""
    base_version = "0.11.0"
    new_version = "0.11.1"
    base_groovy = _make_groovy(base_version)
    new_groovy = _make_groovy(new_version)
    rule_groovy = f" * Version: {base_version}\n"
    manifest_text = _make_manifest(base_version)
    readme = "## Version History\n- unchanged\n"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return base_groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return manifest_text
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return ""
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(new_groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(manifest_text)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("hubitat-mcp-server.groovy" in e and "server header comment" in e
               for e in errors)


def test_check_bookkeeping_manifest_version_changed(monkeypatch, tmp_path):
    """Error reported when packageManifest.json 'version' field changed."""
    version = "0.11.0"
    groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    base_manifest = _make_manifest(version)

    import json
    new_manifest_data = json.loads(base_manifest)
    new_manifest_data["version"] = "0.11.1"
    new_manifest = json.dumps(new_manifest_data)

    readme = "## Version History\n- unchanged\n"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return base_manifest
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return ""
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(new_manifest)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("packageManifest.json" in e and "'version'" in e for e in errors)


def test_check_bookkeeping_readme_version_history_changed(monkeypatch, tmp_path):
    """Error reported when README.md Version History section changed."""
    version = "0.11.0"
    groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    manifest = _make_manifest(version)
    base_readme = "## Version History\n- v0.11.0 original\n\n## Other\ncontent"
    new_readme = "## Version History\n- v0.11.0 original\n- v0.11.1 new\n\n## Other\ncontent"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return manifest
        if path == "README.md":
            return base_readme
        if path == "CHANGELOG.md":
            return ""
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(manifest)
    (tmp_path / "README.md").write_text(new_readme)
    (tmp_path / "CHANGELOG.md").write_text("")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("README.md" in e and "Version History" in e for e in errors)


def test_check_bookkeeping_changelog_changed(monkeypatch, tmp_path):
    """Error reported when CHANGELOG.md is modified (and base was non-empty)."""
    version = "0.11.0"
    groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    manifest = _make_manifest(version)
    readme = "## Version History\n- unchanged\n"
    base_changelog = "## Changelog\n- 0.11.0 initial"
    new_changelog = "## Changelog\n- 0.11.0 initial\n- 0.11.1 added"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return manifest
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return base_changelog
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(manifest)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text(new_changelog)

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("CHANGELOG.md" in e for e in errors)


def test_check_bookkeeping_changelog_new_file_no_error(monkeypatch, tmp_path):
    """No CHANGELOG error when base CHANGELOG is empty (new repo / first time)."""
    version = "0.11.0"
    groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    manifest = _make_manifest(version)
    readme = "## Version History\n- unchanged\n"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return manifest
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return ""  # empty base = file is new
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text(manifest)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("## New content added\n")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    # CHANGELOG errors must not be present (only CHANGELOG check is gated on non-empty base)
    assert not any("CHANGELOG.md" in e for e in errors)


def test_check_bookkeeping_invalid_manifest_json(monkeypatch, tmp_path):
    """Reports a JSON error and stops further manifest checks when JSON is malformed."""
    version = "0.11.0"
    groovy = _make_groovy(version)
    rule_groovy = f" * Version: {version}\n"
    readme = "## Version History\n- unchanged\n"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy
        if path == "packageManifest.json":
            return _make_manifest(version)
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return ""
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy)
    (tmp_path / "packageManifest.json").write_text("{invalid json!!}")
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("packageManifest.json" in e and "invalid JSON" in e for e in errors)


def test_check_bookkeeping_multiple_errors_accumulated(monkeypatch, tmp_path):
    """Multiple independent violations all appear in the error list."""
    base_version = "0.11.0"
    new_version = "0.11.1"
    base_groovy = _make_groovy(base_version)
    new_groovy = _make_groovy(new_version)
    rule_groovy_base = f" * Version: {base_version}\n"
    rule_groovy_new = f" * Version: {new_version}\n"
    base_manifest = _make_manifest(base_version)

    import json
    new_manifest_data = json.loads(base_manifest)
    new_manifest_data["version"] = new_version
    new_manifest = json.dumps(new_manifest_data)

    readme = "## Version History\n- unchanged\n"

    def fake_file_at_ref(_ref, path):
        if path == "hubitat-mcp-server.groovy":
            return base_groovy
        if path == "hubitat-mcp-rule.groovy":
            return rule_groovy_base
        if path == "packageManifest.json":
            return base_manifest
        if path == "README.md":
            return readme
        if path == "CHANGELOG.md":
            return ""
        return ""

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)

    (tmp_path / "hubitat-mcp-server.groovy").write_text(new_groovy)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(rule_groovy_new)
    (tmp_path / "packageManifest.json").write_text(new_manifest)
    (tmp_path / "README.md").write_text(readme)
    (tmp_path / "CHANGELOG.md").write_text("")

    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)

    errors = pr_guard.check_bookkeeping("origin/main")
    # Lock the actual content: each independent violation must be present, not
    # just "at least 3 errors of any kind". A regression that silently drops
    # one of the extractors would otherwise pass with the loose count.
    assert any("server header comment" in e for e in errors), \
        "missing server-header version error"
    assert any("rule header comment" in e for e in errors), \
        "missing rule-header version error"
    assert any("'version'" in e for e in errors), \
        "missing manifest version error"


def _setup_check_bookkeeping(
    monkeypatch, tmp_path,
    *,
    base_groovy_server, after_groovy_server,
    base_rule, after_rule,
    base_manifest_text, after_manifest_text,
    base_readme="## Version History\n- unchanged\n",
    after_readme="## Version History\n- unchanged\n",
    base_changelog="",
    after_changelog="",
):
    """Set up monkeypatched file_at_ref + ROOT for a check_bookkeeping scenario.

    Reduces the boilerplate needed for the per-version-source and per-manifest-
    field tests below.
    """
    def fake_file_at_ref(_ref, path):
        return {
            "hubitat-mcp-server.groovy": base_groovy_server,
            "hubitat-mcp-rule.groovy": base_rule,
            "packageManifest.json": base_manifest_text,
            "README.md": base_readme,
            "CHANGELOG.md": base_changelog,
        }.get(path, "")

    monkeypatch.setattr(pr_guard, "file_at_ref", fake_file_at_ref)
    (tmp_path / "hubitat-mcp-server.groovy").write_text(after_groovy_server)
    (tmp_path / "hubitat-mcp-rule.groovy").write_text(after_rule)
    (tmp_path / "packageManifest.json").write_text(after_manifest_text)
    (tmp_path / "README.md").write_text(after_readme)
    (tmp_path / "CHANGELOG.md").write_text(after_changelog)
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)


def test_check_bookkeeping_rule_header_version_changed(monkeypatch, tmp_path):
    """Error reported when ONLY the rule.groovy header version changed.

    Anchors that the rule-header extractor is exercised independently — without
    this, a regression silencing the rule-header pattern would still pass
    `test_check_bookkeeping_version_changed` (which only asserts the server
    error appears).
    """
    base_v = "0.11.0"
    new_v = "0.11.1"
    server = _make_groovy(base_v)  # server stays at base
    manifest = _make_manifest(base_v)
    _setup_check_bookkeeping(
        monkeypatch, tmp_path,
        base_groovy_server=server, after_groovy_server=server,
        base_rule=f" * Version: {base_v}\n",
        after_rule=f" * Version: {new_v}\n",  # only this changed
        base_manifest_text=manifest, after_manifest_text=manifest,
    )
    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("hubitat-mcp-rule.groovy" in e and "rule header comment" in e
               for e in errors), f"rule-header error missing from: {errors}"
    # And no spurious server error
    assert not any("server header comment" in e for e in errors)


def test_check_bookkeeping_currentVersion_changed_only(monkeypatch, tmp_path):
    """Error reported when ONLY currentVersion()'s return changed (header stays).

    Anchors the currentVersion() extractor independently — a regression that
    drops this pattern would otherwise hide behind the lockstep `_make_groovy`
    helper that bumps both at once.
    """
    base_v = "0.11.0"
    new_v = "0.11.1"
    # Build a server groovy where the header says base_v but currentVersion
    # returns new_v — desync that only the second extractor will catch.
    base_server = _make_groovy(base_v)
    desynced_server = (
        f" * Version: {base_v}\n"
        f"def currentVersion() {{\n"
        f'    return "{new_v}"\n'
        f"}}\n"
    )
    rule = f" * Version: {base_v}\n"
    manifest = _make_manifest(base_v)
    _setup_check_bookkeeping(
        monkeypatch, tmp_path,
        base_groovy_server=base_server, after_groovy_server=desynced_server,
        base_rule=rule, after_rule=rule,
        base_manifest_text=manifest, after_manifest_text=manifest,
    )
    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("currentVersion() return value" in e for e in errors), \
        f"currentVersion() error missing from: {errors}"
    # Header didn't change, so no "server header comment" error.
    assert not any("server header comment" in e for e in errors)


def test_check_bookkeeping_manifest_dateReleased_changed(monkeypatch, tmp_path):
    """Error reported when packageManifest.json 'dateReleased' field changed.

    This whole PR exists to keep contributors out of release-bookkeeping
    fields — a regression dropping `dateReleased` from the iteration list at
    pr_guard.py:96 would silently let date drift through.
    """
    version = "0.11.0"
    server = _make_groovy(version)
    rule = f" * Version: {version}\n"
    base_manifest = _make_manifest(version, date_released="2026-05-04")
    after_manifest = _make_manifest(version, date_released="2026-05-05")
    _setup_check_bookkeeping(
        monkeypatch, tmp_path,
        base_groovy_server=server, after_groovy_server=server,
        base_rule=rule, after_rule=rule,
        base_manifest_text=base_manifest, after_manifest_text=after_manifest,
    )
    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("'dateReleased'" in e for e in errors), \
        f"dateReleased error missing from: {errors}"


def test_check_bookkeeping_manifest_releaseNotes_changed(monkeypatch, tmp_path):
    """Error reported when packageManifest.json 'releaseNotes' field changed.

    The headline reason this guard exists. A regression dropping `releaseNotes`
    from the iteration list would let contributors hand-edit HPM-facing
    release notes without any check.
    """
    version = "0.11.0"
    server = _make_groovy(version)
    rule = f" * Version: {version}\n"
    base_manifest = _make_manifest(version, release_notes="v0.11.0\n- original")
    # Hand-edit the field — exactly what the guard should flag.
    after_manifest = _make_manifest(version, release_notes="v0.11.0\n- contributor edit")
    _setup_check_bookkeeping(
        monkeypatch, tmp_path,
        base_groovy_server=server, after_groovy_server=server,
        base_rule=rule, after_rule=rule,
        base_manifest_text=base_manifest, after_manifest_text=after_manifest,
    )
    errors = pr_guard.check_bookkeeping("origin/main")
    assert any("'releaseNotes'" in e for e in errors), \
        f"releaseNotes error missing from: {errors}"


# ---------------------------------------------------------------------------
# check_agents_claude_sync
# ---------------------------------------------------------------------------

def test_check_agents_claude_sync_passes_on_the_import_line(monkeypatch, tmp_path):
    """CLAUDE.md holding only the import → no errors, whatever the line ending."""
    (tmp_path / "AGENTS.md").write_text("# AGENTS\n\ninstructions\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    for body in (b"@AGENTS.md\n", b"@AGENTS.md\r\n", b"@AGENTS.md"):
        (tmp_path / "CLAUDE.md").write_bytes(body)
        assert pr_guard.check_agents_claude_sync() == []


def test_check_agents_claude_sync_flags_a_copy(monkeypatch, tmp_path):
    """A byte copy of AGENTS.md (the old convention) is refused, and the message does not suggest copying."""
    (tmp_path / "AGENTS.md").write_text("# AGENTS\n\ninstructions\n")
    (tmp_path / "CLAUDE.md").write_text("# AGENTS\n\ninstructions\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_claude_sync()
    assert len(errors) == 1
    assert "@AGENTS.md" in errors[0]
    assert "cp AGENTS.md CLAUDE.md" not in errors[0]


def test_check_agents_claude_sync_flags_extra_text(monkeypatch, tmp_path):
    """Instructions added next to the import belong in AGENTS.md."""
    (tmp_path / "AGENTS.md").write_text("# AGENTS\n")
    (tmp_path / "CLAUDE.md").write_text("@AGENTS.md\n\nAlso do this.\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert len(pr_guard.check_agents_claude_sync()) == 1


def test_check_agents_claude_sync_skips_when_neither_present(monkeypatch, tmp_path):
    """Repos that haven't adopted the convention pass silently."""
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_agents_claude_sync() == []


def test_check_agents_claude_sync_flags_only_agents_present(monkeypatch, tmp_path):
    """AGENTS.md exists but CLAUDE.md is missing."""
    (tmp_path / "AGENTS.md").write_text("# AGENTS\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_claude_sync()
    assert len(errors) == 1
    assert "CLAUDE.md is missing" in errors[0]
    assert "@AGENTS.md" in errors[0]


def test_check_agents_claude_sync_flags_only_claude_present(monkeypatch, tmp_path):
    """CLAUDE.md exists but AGENTS.md is missing."""
    (tmp_path / "CLAUDE.md").write_text("@AGENTS.md\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_claude_sync()
    assert len(errors) == 1
    assert "AGENTS.md is missing" in errors[0]


# ---------------------------------------------------------------------------
# check_agents_size
# ---------------------------------------------------------------------------

def test_check_agents_size_passes_at_the_limits(monkeypatch, tmp_path):
    line = "x" * 79
    (tmp_path / "AGENTS.md").write_text("\n".join([line] * 200))
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_agents_size() == []


def test_check_agents_size_flags_too_many_characters(monkeypatch, tmp_path):
    (tmp_path / "AGENTS.md").write_text("x" * (pr_guard.AGENTS_MAX_CHARS + 1))
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_size()
    assert len(errors) == 1 and "characters" in errors[0]


def test_check_agents_size_flags_too_many_lines(monkeypatch, tmp_path):
    (tmp_path / "AGENTS.md").write_text("x\n" * (pr_guard.AGENTS_MAX_LINES + 1))
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_size()
    assert len(errors) == 1 and "lines" in errors[0]


def test_check_agents_size_flags_too_many_bytes(monkeypatch, tmp_path):
    """Codex reads 32 KiB of project instructions, counted in bytes: multi-byte text can pass the character limit and still be cut."""
    (tmp_path / "AGENTS.md").write_text("\u20ac" * 12_000, encoding="utf-8")   # 12,000 characters, 36,000 bytes
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agents_size()
    assert len(errors) == 1 and "bytes" in errors[0]


def test_check_agents_size_counts_crlf_as_one_character(monkeypatch, tmp_path):
    """A Windows checkout must not fail a file that passes on Linux."""
    body = ("x" * 79 + "\r\n") * 200
    (tmp_path / "AGENTS.md").write_bytes(body.encode())
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_agents_size() == []


# ---------------------------------------------------------------------------
# check_doc_links / check_agent_chapters_linked
# ---------------------------------------------------------------------------

def _docs_tree(tmp_path, agents: str, **files: str):
    (tmp_path / "AGENTS.md").write_text(agents)
    for rel, body in files.items():
        target = tmp_path / rel.replace("__", "/")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(body)


def test_check_doc_links_passes_on_resolving_links_and_anchors(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\nSee [testing](docs/testing.md#running-locally) and [self](#root) and [web](https://example.com/x).\n",
        **{"docs__testing.md": "# Testing\n\n## Running locally\n\nBack to [root](../AGENTS.md).\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_doc_links() == []


def test_check_doc_links_flags_a_missing_file_and_a_missing_heading(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\n[gone](docs/gone.md) [bad anchor](docs/testing.md#no-such-heading)\n",
        **{"docs__testing.md": "# Testing\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 2
    assert any("docs/gone.md" in e and "does not exist" in e for e in errors)
    assert any("no-such-heading" in e and "heading" in e for e in errors)


def test_check_doc_links_skips_code(monkeypatch, tmp_path):
    """A link inside inline code or a fenced block is an example, not a link."""
    _docs_tree(
        tmp_path,
        "# Root\n\nWrite `[x](docs/gone.md)`.\n\n```\n[y](docs/also-gone.md)\n```\n",
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_doc_links() == []


def test_check_doc_links_reads_pr_template_links_from_the_repo_root(monkeypatch, tmp_path):
    """The template's text becomes a PR body, so its links are written from the root."""
    _docs_tree(
        tmp_path, "# Root\n",
        **{"docs__testing.md": "# Testing\n", ".github__pull_request_template.md": "See [docs/testing.md](docs/testing.md).\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_doc_links() == []


def test_check_doc_links_numbers_repeated_headings(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\n## Notes\n\n## Notes\n\n[second](#notes-1) [`code` heading](#uses-code-here)\n\n## Uses `code` here\n",
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_doc_links() == []


def test_check_doc_links_checks_reference_style_links(monkeypatch, tmp_path):
    """`[text][label]` and `[label][]` are resolved through their definitions."""
    _docs_tree(
        tmp_path,
        "# Root\n\nSee [testing][t], [gone][] and [undefined][nowhere].\n\n[t]: docs/testing.md#testing\n[gone]: docs/gone.md\n",
        **{"docs__testing.md": "# Testing\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/gone.md" in errors[0]


def test_check_doc_links_closes_a_fence_only_on_a_matching_fence(monkeypatch, tmp_path):
    """A shorter or different fence inside a block does not end it, and a real link after the block is checked."""
    _docs_tree(
        tmp_path,
        "# Root\n\n````markdown\n```\n[inside](docs/gone.md)\n```\n~~~\n[still inside](docs/gone.md)\n````\n\n[after](docs/also-gone.md)\n",
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/also-gone.md" in errors[0]


def test_check_doc_links_skips_a_fence_indented_under_a_list_item(monkeypatch, tmp_path):
    """A fenced block inside a list item is indented by the item's content offset; it is still code."""
    _docs_tree(
        tmp_path,
        "# Root\n\n1.  Example\n    ```markdown\n    [x](missing.md)\n    ```\n\n- Another\n  ~~~\n  [y](missing-too.md)\n  ~~~\n\n[after](docs/gone.md)\n",
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/gone.md" in errors[0]


def test_check_doc_links_accepts_angle_bracket_destinations(monkeypatch, tmp_path):
    """`[x](<path>)` names the path without the brackets, and may hold spaces; a missing one is still reported."""
    _docs_tree(
        tmp_path,
        "# Root\n\n[testing](<docs/testing.md>) [spaced](<docs/my notes.md#my-heading>) [gone](<docs/gone.md>)\n",
        **{"docs__testing.md": "# Testing\n", "docs__my notes.md": "# My heading\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/gone.md" in errors[0]


def test_check_doc_links_skips_a_fence_inside_a_blockquote(monkeypatch, tmp_path):
    """A fenced example quoted with `>` is still code; a link in the quote's own prose is still checked."""
    _docs_tree(
        tmp_path,
        "# Root\n\n> ```text\n> [x](missing.md)\n> ```\n>\n> See [quoted](docs/gone.md).\n",
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/gone.md" in errors[0]


def test_check_doc_links_checks_shortcut_reference_links(monkeypatch, tmp_path):
    """`[Guide]` alone is a link when `[Guide]: target` is defined; a bracketed word with no definition is text."""
    _docs_tree(
        tmp_path,
        "# Root\n\nRead the [Guide] and the [Testing] notes, then tick [x] or [ ].\n\n[Guide]: docs/missing.md\n[testing]: docs/testing.md\n",
        **{"docs__testing.md": "# Testing\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/missing.md" in errors[0]


def test_check_doc_links_reads_balanced_parentheses_in_a_destination(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\n[guide](docs/guide(v2).md) and [gone](docs/gone(v2).md).\n",
        **{"docs__guide(v2).md": "# Guide\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_doc_links()
    assert len(errors) == 1 and "docs/gone(v2).md" in errors[0]


def test_check_doc_links_decodes_percent_escapes(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\n[spaced](docs/my%20notes.md#my-heading)\n",
        **{"docs__my notes.md": "# My heading\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_doc_links() == []


def test_check_agent_chapters_linked_accepts_a_dot_slash_link(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\nRead [tool design](./docs/agents/tool-design.md) and [perms][p].\n\n[p]: docs/agents/permissions.md\n",
        **{"docs__agents__tool-design.md": "# Tool design\n", "docs__agents__permissions.md": "# Permissions\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    assert pr_guard.check_agent_chapters_linked() == []


def test_check_agent_chapters_linked_flags_an_orphan(monkeypatch, tmp_path):
    _docs_tree(
        tmp_path,
        "# Root\n\nRead [tool design](docs/agents/tool-design.md#naming).\n",
        **{"docs__agents__tool-design.md": "# Tool design\n\n## Naming\n", "docs__agents__orphan.md": "# Orphan\n"},
    )
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    errors = pr_guard.check_agent_chapters_linked()
    assert len(errors) == 1 and "orphan.md" in errors[0]


def test_this_repo_passes_the_doc_checks():
    """The checks run against the real tree, so a broken link fails here as well as in PR Guard."""
    assert pr_guard.check_agents_size() == []
    assert pr_guard.check_doc_links() == []
    assert pr_guard.check_agent_chapters_linked() == []
    assert pr_guard.check_agents_claude_sync() == []


def test_main_returns_nonzero_when_only_sync_check_fails(monkeypatch, tmp_path, capsys):
    """Pin that main() actually invokes check_agents_claude_sync() and prints
    its errors. A regression dropping the `+ check_agents_claude_sync()` term
    in main() would silently disable the guard; this test catches that."""
    monkeypatch.setattr(pr_guard, "check_bookkeeping", lambda _ref: [])
    (tmp_path / "AGENTS.md").write_text("a\n")
    (tmp_path / "CLAUDE.md").write_text("b\n")
    monkeypatch.setattr(pr_guard, "ROOT", tmp_path)
    rc = pr_guard.main()
    out = capsys.readouterr().out
    assert rc == 1
    assert "@AGENTS.md" in out
    assert "::error::" in out
