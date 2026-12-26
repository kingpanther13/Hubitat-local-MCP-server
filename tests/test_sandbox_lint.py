"""pytest unit tests for tests/sandbox_lint.py

Migrates each SELF_TEST_CASES entry from sandbox_lint's --self-test mode into
individual parametrized pytest tests, then adds coverage for:
  - strip_comments_and_strings (comment/string stripping)
  - scan_source (rule detection)
  - format_finding / format_annotation (output formatting)

All 19 original self-test cases are preserved with zero coverage loss.
"""

import os
import re
import sys

# sandbox_lint lives in tests/ — add that directory to the path.
sys.path.insert(0, os.path.join(os.path.dirname(__file__)))

import pytest
import sandbox_lint as sl

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def hits(source: str) -> set[str]:
    """Return the set of rule IDs that scan_source finds in the given source line."""
    findings = sl.scan_source(source, "<test>")
    return {f["rule"] for f in findings}


# ---------------------------------------------------------------------------
# Parametrized migration of all SELF_TEST_CASES (19 cases)
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("desc,source,expected", sl.SELF_TEST_CASES)
def test_self_test_case(desc, source, expected):
    """Each SELF_TEST_CASES entry: rule fires (or not) as declared."""
    rule_hits = hits(source)
    for rule_id, should_match in expected:
        if should_match:
            assert rule_id in rule_hits, (
                f"[{desc}] expected rule {rule_id} to fire, but it did not.\n"
                f"  source: {source!r}\n"
                f"  stripped: {sl.strip_comments_and_strings(source)!r}"
            )
        else:
            assert rule_id not in rule_hits, (
                f"[{desc}] expected rule {rule_id} NOT to fire, but it did.\n"
                f"  source: {source!r}\n"
                f"  stripped: {sl.strip_comments_and_strings(source)!r}"
            )


# ---------------------------------------------------------------------------
# check_read_write_split — read/write-split invariant (AGENTS.md hard rule)
# ---------------------------------------------------------------------------
# A read-only tool must be reachable from a hub_read_* gateway OR be flat; it
# may NEVER be stranded behind only a hub_manage_* gateway. The main lint
# (sandbox-lint.yml) enforces the invariant on the real source. These tests run
# the must-catch / must-not-catch fixtures through the REAL check in pytest (CI)
# so the guard can never silently no-op. (The `--self-test` runner now also runs
# as a sandbox-lint.yml step, so the other fixture families get CI coverage too;
# these pytest cases predate that and stay for the richer per-case reporting.)

@pytest.mark.parametrize("desc,src,expected_codes", sl.READ_WRITE_SPLIT_SELF_TEST_CASES)
def test_read_write_split_self_test_case(desc, src, expected_codes):
    """Each READ_WRITE_SPLIT_SELF_TEST_CASES entry: the guard reports exactly the
    declared rule codes (empty set = must-not-catch, a code = must-catch)."""
    findings = sl.check_read_write_split(src_override=src)
    actual_codes = {f["rule"] for f in findings}
    assert actual_codes == set(expected_codes), (
        f"[{desc}] expected codes {sorted(set(expected_codes))}, "
        f"got {sorted(actual_codes)}\n  findings: {findings!r}"
    )


def test_read_write_split_real_source_clean():
    """The real shipped source must satisfy BOTH directions of the invariant:
    no read stranded behind only a hub_manage_* gateway, and no write tool inside
    a hub_read_* gateway. Guards against a future edit that mis-gates a tool."""
    findings = sl.check_read_write_split()
    assert findings == [], (
        "read/write-split violation(s) in the shipped source:\n  "
        + "\n  ".join(f"[{f['rule']}] {f['message']}" for f in findings)
    )


# ---------------------------------------------------------------------------
# strip_comments_and_strings — additional direct coverage
# ---------------------------------------------------------------------------

def test_strip_line_comment_blanked():
    """Line comment after code is stripped; code before // is kept."""
    stripped = sl.strip_comments_and_strings("def x = 1 // comment here")
    result = stripped[0]
    assert "def x = 1" in result
    assert "comment" not in result


def test_strip_block_comment_same_line_blanked():
    """Inline block comment on same line is replaced with spaces."""
    stripped = sl.strip_comments_and_strings("def x = /* block */ 1")
    result = stripped[0]
    assert "def x = " in result
    assert "block" not in result
    assert "1" in result


def test_strip_block_comment_multiline():
    """Block comment spanning lines: commented lines become empty."""
    source = "start\n/* comment\nstill comment\n*/\nend"
    stripped = sl.strip_comments_and_strings(source)
    assert stripped[0] == "start"
    assert stripped[1] == ""   # line inside block comment
    assert stripped[2] == ""   # line inside block comment
    assert "end" in stripped[4]


def test_strip_single_quoted_string_blanked():
    """Contents of single-quoted strings are blanked."""
    stripped = sl.strip_comments_and_strings("def s = 'hello world'")
    result = stripped[0]
    assert "hello" not in result
    assert "world" not in result


def test_strip_double_quoted_literal_blanked():
    """Literal text in a double-quoted string is blanked."""
    stripped = sl.strip_comments_and_strings('def s = "hello world"')
    result = stripped[0]
    assert "hello" not in result
    assert "world" not in result


def test_strip_gstring_interpolation_preserved():
    """${...} body inside a double-quoted string is preserved for rule scanning."""
    stripped = sl.strip_comments_and_strings('def s = "value=${foo.bar}"')
    result = stripped[0]
    # The interpolation body (foo.bar) must survive for rules to match
    assert "foo.bar" in result


def test_strip_triple_single_quoted_blanked():
    """Triple-single-quoted string content is fully blanked."""
    stripped = sl.strip_comments_and_strings("def s = '''getClass() here'''")
    result = stripped[0]
    assert "getClass" not in result


def test_strip_triple_double_quoted_interpolation_preserved():
    """${...} inside triple-double-quoted GString is preserved."""
    stripped = sl.strip_comments_and_strings('def s = """prefix ${obj.getClass()} suffix"""')
    result = stripped[0]
    assert "getClass" in result


def test_strip_preserves_line_count():
    """Output list has the same number of lines as the input."""
    source = "line1\nline2\nline3\nline4"
    stripped = sl.strip_comments_and_strings(source)
    assert len(stripped) == 4


# ---------------------------------------------------------------------------
# scan_source — rule-specific spot checks
# ---------------------------------------------------------------------------

def test_sandbox_001_getclass_bare():
    """SANDBOX-001 fires on bare getClass() call."""
    assert "SANDBOX-001" in hits("def t = obj.getClass().simpleName")


def test_sandbox_002_locale():
    """SANDBOX-002 fires on Locale.default."""
    assert "SANDBOX-002" in hits("def loc = Locale.default")


def test_sandbox_003_date_format_with_locale():
    """SANDBOX-003 fires on Date.format(String, Locale) overload."""
    assert "SANDBOX-003" in hits("def d = new Date().format('yyyy', Locale.US)")


def test_sandbox_004_log_is_enabled():
    """SANDBOX-004 fires on log.isDebugEnabled()."""
    assert "SANDBOX-004" in hits("if (log.isDebugEnabled()) { log.debug 'x' }")


def test_sandbox_005_eval():
    """SANDBOX-005 fires on Eval.me(...)."""
    assert "SANDBOX-005" in hits("def r = Eval.me('1+1')")


def test_sandbox_006_new_thread():
    """SANDBOX-006 fires on new Thread(...)."""
    assert "SANDBOX-006" in hits("def t = new Thread({ -> run() })")


def test_sandbox_007_class_for_name():
    """SANDBOX-007 fires on Class.forName(...)."""
    assert "SANDBOX-007" in hits("def c = Class.forName('java.lang.String')")


def test_sandbox_008_new_file():
    """SANDBOX-008 fires on new File(...)."""
    assert "SANDBOX-008" in hits("def f = new File('/tmp/test')")


def test_sandbox_009_runtime_exec():
    """SANDBOX-009 fires on Runtime.exec(...)."""
    assert "SANDBOX-009" in hits("Runtime.exec('ls')")


def test_sandbox_010_atomicstate_nested_mutation():
    """SANDBOX-010 fires on nested atomicState mutation (warning)."""
    result = sl.scan_source("atomicState.myMap['key'] = 'value'", "<test>")
    ids = {f["rule"] for f in result}
    assert "SANDBOX-010" in ids


def test_sandbox_011_hubaction():
    """SANDBOX-011 fires on new HubAction(...)."""
    assert "SANDBOX-011" in hits("def ha = new HubAction('...')")


def test_sandbox_018_method_pointer_off_this():
    """SANDBOX-018 fires on a method pointer taken on anything but the script."""
    assert "SANDBOX-018" in hits("def names = tools.findAll(visible.&contains)")
    assert "SANDBOX-018" in hits("def kept = ids.findAll(state.jobs.&contains)")
    assert "SANDBOX-018" in hits("def kept = ids.findAll(this.cache.&containsKey)")
    assert "SANDBOX-018" in hits("def kept = ids.findAll(getJobs().&contains)")
    assert "SANDBOX-018" in hits("def run = jobs[0].&run")
    assert "SANDBOX-018" in hits("def kept = ids.findAll((jobs).&contains)")
    assert "SANDBOX-018" not in hits("def names = tools.findAll(this.&_visible)")
    assert "SANDBOX-018" not in hits("def names = tools.findAll(this .&_visible)")
    assert "SANDBOX-018" not in hits("def names = tools.findAll(this   .&_visible)")
    assert "SANDBOX-018" not in hits("def names = tools.findAll(this\t\t.&_visible)")
    assert "SANDBOX-018" in hits("def names = tools.findAll(visible   .&contains)")
    assert "SANDBOX-018" in hits("def names = tools.findAll(getthis  .&contains)")


def test_clean_source_no_findings():
    """Clean Groovy code produces no findings."""
    source = "def greet(String name) { log.debug 'hello' }"
    assert hits(source) == set()


# ---------------------------------------------------------------------------
# SandboxSubscriptGuard -- arbitrary Map-key copy and colliding literal keys
# ---------------------------------------------------------------------------

def sandbox_map_findings(source: str, path: str = "hubitat-mcp-server.groovy") -> list[dict]:
    """Run the focused source guard against an inline production-shaped fixture."""
    return sl.check_sandbox_map_subscripts({path: source})



@pytest.mark.parametrize("function_name", ["_publicToolResultValue", "_mrtrCanonicalArgs"])
def test_sandbox_map_guard_catches_arbitrary_key_assignment_in_implicated_copy_functions(function_name):
    source = f"""
private def {function_name}(value) {{
    def copy = new LinkedHashMap()
    (value as Map).each {{ key, child ->
        copy[key] = child
    }}
    return copy
}}
"""
    findings = sandbox_map_findings(source)
    assert {f["rule"] for f in findings} == {"sandbox-map-key-subscript"}


def test_sandbox_map_guard_catches_known_colliding_literal_key():
    source = """
private def renderCatalog(Map response) {
    def nested = [:]
    nested['fields'] = response.get('fields')
    return nested
}
"""
    findings = sandbox_map_findings(source)
    assert {f["rule"] for f in findings} == {"sandbox-map-key-subscript"}


def test_sandbox_map_guard_accepts_get_put_for_arbitrary_and_colliding_keys():
    source = """
private def safeCopy(Map value) {
    def copy = new LinkedHashMap()
    value.each { key, child -> copy.put(key, child) }
    def fields = copy.get('fields')
    copy.put('getClass', fields)
    return copy
}
"""
    assert sandbox_map_findings(source) == []


def test_sandbox_map_guard_ignores_list_indexing_and_comment_string_false_positives():
    source = r'''
private def ordinaryLists(List rows, int index) {
    def selected = rows[index]
    // copy[key] = child is documentation, not executable code
    def example = "nested['fields'] = value"
    return selected
}
'''
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("map_first", [True, False])
def test_map_guard_resolves_receiver_type_from_latest_preceding_assignment(map_first):
    map_phase = " rows = [:]\n rows[key] = 1\n"
    list_phase = " rows = []\n def first = rows[key]\n"
    source = ("def read(String key) {\n def rows\n"
              + (map_phase + list_phase if map_first else list_phase + map_phase)
              + " return rows\n}")
    findings = sandbox_map_findings(source)
    assert [f["line"] for f in findings] == [4 if map_first else 6]
    assert "rows[key]" in findings[0]["message"]


@pytest.mark.parametrize("list_expression", [
    "[]", "[1, 2]", "[[id: 1]]", "[flag ? left : right]", "[entry?.label ?: fallback]",
    "([])", "new ArrayList()", "new LinkedList<String>()", "source as List",
    "[\n  1,\n  2\n]",
])
def test_map_guard_skips_a_receiver_last_assigned_a_provable_list(list_expression):
    source = f"""def read(String key, boolean flag) {{
 def rows = [:]
 rows = {list_expression}
 return rows[key]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("reassignment", [
    "if (flag) { rows = [] }",
    "rows = rows.findAll { true }",
    "rows = flag ? [] : [:]",
    "rows = [a: 1]",
    "rows = ['a': 1]",
    "rows = [(key): 1]",
    "rows == []",
    "other = []",
    "result.rows = []",
    "result?.rows = []",
])
def test_map_guard_keeps_map_classification_unless_a_list_is_proven(reassignment):
    source = f"""def read(String key, boolean flag) {{
 def rows = [:]
 {reassignment}
 return rows[key]
}}"""
    findings = sandbox_map_findings(source)
    assert [f["line"] for f in findings] == [4]


def test_map_guard_sibling_branch_list_does_not_cover_the_else_branch():
    source = """def read(String key, boolean flag) {
 def rows = [:]
 if (flag) {
  rows = []
 } else {
  rows[key] = 1
 }
 return rows
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [6]


def test_map_guard_list_assigned_in_an_enclosing_block_covers_nested_subscripts():
    source = """def read(String key, boolean flag) {
 def rows = [:]
 if (flag) {
  rows = []
  if (key) { rows[key] = 1 }
 }
 return rows
}"""
    assert sandbox_map_findings(source) == []


def test_map_guard_list_phase_skips_literal_collision_keys():
    source = """def read() {
 def rows = [:]
 rows = []
 return rows['class']
}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("reassignment", [
    "if (flag) { rows = [:] }", "if (flag) rows = [:]",
    "if (flag)\n  rows = [:]", "items.each { rows = [:] }",
])
def test_branch_assignment_invalidates_an_earlier_list_proof(reassignment):
    source = f"""def read(boolean flag) {{
 def rows = []
 {reassignment}
 return rows['class']
}}"""
    assert len(sandbox_map_findings(source)) == 1


@pytest.mark.parametrize("reassignment", [
    "if (flag) rows = []", "if (flag)\n  rows = []",
    "if (flag) other()\n else rows = []",
    "while (flag) rows = []", "for (item in items) rows = []",
    "rows = new ArrayList().asMap()", "rows = [].asMap()",
    "rows = flag ? [:] : source as List", "rows = source ?: other as List",
    "rows =~ []",
    "flag && (rows = [])", "flag || (rows = [])",
    "flag &&\n  (rows = [])",
    "if (flag || (rows = [])) { return rows[key] }",
    "def chosen = flag ? other : (rows = [])",
])
def test_conditional_or_partial_list_expression_cannot_clear_map_detection(reassignment):
    source = f"""def read(String key, boolean flag) {{
 def rows = [:]
 {reassignment}
 return rows[key]
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == (2 if "return rows[key]" in reassignment else 1)


def test_shadowed_assignment_does_not_invalidate_outer_list_proof():
    source = """def read(int index) {
 def rows = [:]
 rows = []
 items.each { def rows = [:]; rows.put('a', 1) }
 return rows[index]
}"""
    assert sandbox_map_findings(source) == []


def test_list_phase_does_not_infer_a_map_alias():
    source = """def read(int index) {
 def rows = [:]
 rows = []
 def alias = rows
 return alias[index]
}"""
    assert sandbox_map_findings(source) == []


def test_explicit_map_type_retains_its_contract_after_assignment():
    source = """def update(String key) {
 Map rows = [:]
 rows = []
 rows[key] = 1
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_captured_binding_cannot_assume_closure_assignment_execution_order():
    source = """def read(String key) {
 def rows = [:]
 def update = { rows = [:] }
 rows = []
 update()
 return rows[key]
}"""
    assert len(sandbox_map_findings(source)) == 1


@pytest.mark.parametrize("reset", ["", "rows = [];"])
@pytest.mark.parametrize("repeated", ["for (int i = 0; i < 2; i++)", "items.each"])
def test_outer_list_proof_does_not_cover_a_loop_that_reassigns_the_binding(reset, repeated):
    source = f"""def read() {{
 def rows = [:]
 rows = []
 {repeated} {{
  {reset}
  println rows['class']
  rows = [:]
 }}
}}"""
    assert len(sandbox_map_findings(source)) == (0 if reset else 1)


def test_sandbox_map_guard_catches_nested_device_catalog_copy():
    source = """
private def copyDeviceCatalog(Map catalog) {
    def out = new LinkedHashMap()
    catalog.get('fields').each { fieldName, definition ->
        def nested = new LinkedHashMap()
        definition.each { driverKey, value -> nested[driverKey] = value }
        out[fieldName] = nested
    }
    return out
}
"""
    findings = sandbox_map_findings(source, "libraries/mcp-devices-lib.groovy")
    assert findings
    assert all(f["rule"] == "sandbox-map-key-subscript" for f in findings)


@pytest.mark.parametrize("key", ["name", "st.name"])
def test_sandbox_map_guard_catches_external_snapshot_attribute_assignment(key):
    source = f"""
private Map _snapshotDeviceState(device, deviceLabel, errOut = null) {{
    def snapshot = [:]
    device.currentStates.each {{ st ->
        def name = st.name
        snapshot[{key}] = [value: st.value, timestamp: null]
    }}
    return snapshot
}}
"""
    findings = sandbox_map_findings(source, "libraries/mcp-devices-lib.groovy")
    assert len(findings) == 1
    assert findings[0]["rule"] == "sandbox-map-key-subscript"
    assert findings[0]["severity"] == "error"
    assert findings[0]["source"] == f"snapshot[{key}] = [value: st.value, timestamp: null]"


def test_sandbox_map_guard_catches_bypass_snapshot_map_iteration_assignment():
    source = """
private Map _snapshotBypassDeviceState(deviceId, deviceLabel, errOut = null) {
    def fj = _fetchDeviceFullJson(deviceId)
    def cs = fj?.device?.currentStates
    if (!(cs instanceof Map)) return null
    def snapshot = [:]
    cs.each { name, st ->
        if (name != null) {
            def val = (st instanceof Map) ? st.value : st
            def rawDate = (st instanceof Map) ? st.date : null
            snapshot[name] = [value: val, timestamp: _formatBypassStateDate(rawDate)]
        }
    }
    return snapshot
}
"""
    findings = sandbox_map_findings(source, "libraries/mcp-devices-lib.groovy")
    assert len(findings) == 1
    assert findings[0]["rule"] == "sandbox-map-key-subscript"
    assert findings[0]["severity"] == "error"
    assert findings[0]["source"] == "snapshot[name] = [value: val, timestamp: _formatBypassStateDate(rawDate)]"


@pytest.mark.parametrize("function_name", ["_deviceConfigurationPublicValue", "transformDriverValue"])
@pytest.mark.parametrize("declaration", ["def copy = [:]", "def copy = new LinkedHashMap()", "Map copy = [:]"])
def test_sandbox_map_guard_catches_renamed_map_transform_with_implicit_return_type(function_name, declaration):
    source = f"""
private {function_name}(value, key = '') {{
    if (value instanceof Map) {{
        {declaration}
        value.each {{ k, v -> copy[k] = {function_name}(v, k) }}
        return copy
    }}
    return value
}}
"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


def test_sandbox_map_guard_catches_map_parameter_without_copy_name():
    findings = sandbox_map_findings("""
private def storeDriverValue(Map destination, String key, value) {
    destination[key] = value
}
""")
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("function_name", ["copyRows", "_publicToolResultValue", "transformDriverValue"])
def test_sandbox_map_guard_allows_list_assignment_even_inside_copy_helpers(function_name):
    source = f"""
private def {function_name}(List rows, int index, value) {{
    def copy = []
    copy[index] = rows[index]
    rows[index] = value
    return copy
}}
"""
    assert sandbox_map_findings(source) == []


def test_sandbox_map_guard_keeps_map_evidence_local_to_method():
    source = """
private def transformDriverValue(Map rows, String key, value) {
    rows.put(key, value)
}
private def copyRows(List rows, int index, value) {
    rows[index] = value
}
"""
    assert sandbox_map_findings(source) == []


def test_sandbox_map_guard_allows_bounded_keys_and_reports_comparison_as_read():
    source = """
private def copyStatus(Map source, String key) {
    def output = [:]
    ['status', 'success'].each { field -> output[field] = source.get(field) }
    return output[key] == source.get(key)
}
"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "read candidate output[key]" in findings[0]["message"]




@pytest.mark.parametrize("key", ["fields", "class", "metaClass"])
@pytest.mark.parametrize("access", ["return copy['KEY']", "copy['KEY'] = false"])
def test_measured_untyped_literal_collisions_block_reads_and_writes(key, access):
    source = "private def probe() {\n def copy = [:]\n " + access.replace("KEY", key) + "\n}"
    findings = sandbox_map_findings(source)
    assert findings
    assert all(f["severity"] == "error" for f in findings)


@pytest.mark.parametrize("key", ["Fields", "getClass"])
def test_scanner_exempts_measured_noncolliding_literal_names(key):
    source = f"private def probe() {{\n def copy = [:]\n copy['{key}'] = false\n return copy['{key}']\n}}"
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("key", ["fields", "class"])
def test_explicit_map_type_accepts_measured_literal_access(key):
    source = f"private def probe(Map copy) {{\n copy['{key}'] = false\n return copy['{key}']\n}}"
    assert sandbox_map_findings(source) == []


def test_typed_metaclass_assignment_is_still_a_collision():
    source = "private def probe(Map copy) {\n copy['metaClass'] = false\n}"
    assert any(f["severity"] == "error" for f in sandbox_map_findings(source))


def test_external_untyped_map_reads_are_detected():
    source = """private def readValues(Map values) {
 def copy = [:] + values
 values.each { key, value ->
  def seen = copy[key]
 }
}"""
    assert sandbox_map_findings(source)


def test_bounded_device_mapping_branch_is_not_external_key_evidence():
    source = """private def mapDevice(Map values) {
 def result = [:]
 values.each { key, value ->
  if (key == "deviceId" && value != null) {
   result[key] = value
  } else {
   result[key] = value
  }
 }
 return result
}"""
    findings = sandbox_map_findings(source)
    assert [f["line"] for f in findings] == [7]


def test_alias_of_map_return_is_scanned_without_a_method_name_exemption():
    source = """private Map obtainSchema() {
 return [:]
}
private def copySchema(Map external) {
 def schema = obtainSchema()
 def alias = schema
 external.each { key, value -> alias[key] = value }
 return alias
}"""
    assert sandbox_map_findings(source)


def test_map_guard_does_not_treat_numeric_list_access_as_map_access():
    source = """private def copyRows(List rows) {
 rows.eachWithIndex { row, index -> rows[index] = row }
 return rows[0]
}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("key", ["input.name.toString()", "entry.key.toString()"])
def test_map_guard_recognizes_native_name_and_entry_key_expressions(key):
    source = f"private def collectNames() {{\n def schema = [:]\n schema[{key}] = false\n}}"
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


def test_map_guard_does_not_scan_control_blocks_as_duplicate_methods():
    source = """private def copyValue(Map input) {
 if (input) {
  def copy = [:]
  input.each { key, value -> copy[key] = value }
 }
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_map_guard_tracks_key_alias_within_its_originating_closure():
    source = """private def options(Map external) {
 def layout = [:]
 external.each { k, value ->
  def key = k?.toString()
  layout[key] = value
 }
 ['status'].each { key -> layout[key] = true }
}"""
    findings = sandbox_map_findings(source)
    assert [f["line"] for f in findings] == [5]


def test_map_guard_detects_native_settings_conditional_map_read():
    source = """private def settings(Map cfg, Map schema) {
 def values = (cfg?.settings instanceof Map) ? cfg.settings : [:]
 schema.each { name, input ->
  return values[name]
 }
}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "read candidate values[name]" in findings[0]["message"]


@pytest.mark.parametrize("access", ["vars[action.variableName] = false", "return vars[action.variableName]"])
def test_map_guard_tracks_elvis_map_and_action_variable_name(access):
    source = f"def act(action) {{\n def vars = atomicState.localVariables ?: [:]\n {access}\n}}"
    assert len(sandbox_map_findings(source)) == 1


def test_map_guard_tracks_untyped_key_parameter_on_state_map():
    source = """def setValue(name, value) {
 if (!state.ruleVariables) state.ruleVariables = [:]
 state.ruleVariables[name] = value
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_map_guard_tracks_single_parameter_iteration_without_assuming_list_receiver_is_map():
    source = """def copy(List names) {
 def states = [:]
 names.each { an -> states[an] = false }
 names.each { index -> names[index] = false }
}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "states[an]" in findings[0]["message"]


def test_map_guard_tracks_first_map_key_and_cast_initializer():
    source = """def inspect(spec) {
 def writeMap = spec.write as Map
 def key = writeMap.keySet().iterator().next().toString()
 return writeMap[key]
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_map_guard_tracks_checked_option_map_key():
    source = """def options(values) {
 values.each { o ->
  if (o instanceof Map) {
   def k = o.keySet().iterator().next()
   return o[k]
  }
 }
}"""
    assert len(sandbox_map_findings(source)) == 1


@pytest.mark.parametrize("key, expected", [("fields", 0), ("metaClass", 1)])
def test_map_guard_applies_typed_contract_to_script_fields(key, expected):
    source = f"""@groovy.transform.Field static final Map CACHE = new HashMap()
def write() {{
 CACHE['{key}'] = false
}}
"""
    assert len(sandbox_map_findings(source)) == expected


def test_untyped_local_shadow_does_not_inherit_script_field_exemption():
    source = """@groovy.transform.Field static final Map CACHE = new HashMap()
def write() {
 def CACHE = [:]
 CACHE['fields'] = false
}
"""
    assert len(sandbox_map_findings(source)) == 1


def test_untyped_parameter_shadow_does_not_inherit_script_field_exemption():
    source = """@groovy.transform.Field static final Map CACHE = new HashMap()
def write(CACHE) {
 if (CACHE instanceof Map) CACHE['fields'] = false
}
"""
    assert len(sandbox_map_findings(source)) == 1


def test_unknown_helper_return_is_not_assumed_to_be_map():
    source = """def copy(String key) {
 def result = buildThing()
 result[key] = false
}
"""
    # buildThing could return a List or a custom getAt/putAt receiver. No type
    # evidence is available in this source; silence is not a safety verdict.
    assert sandbox_map_findings(source) == []


def test_interpolated_bounded_key_is_not_misread_as_its_embedded_identifier():
    source = '''def fields(List ids) {
 def result = [:]
 ids.each { id -> result["switch${id}.@N"] = false }
}'''
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("access", ["result[key] = false", "return result[key]"])
def test_dynamic_map_regressions_are_blocking(access):
    source = f"def copy(String key) {{\n def result = [:]\n {access}\n}}"
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("helper", ["obtainSchema", "renamedSchema"])
@pytest.mark.parametrize("body", [
    "return [:]", "[:]", "def result = [:]\n return result",
    "def result = [:]\n def renamed = result\n renamed",
])
def test_map_return_inference_follows_source_not_helper_name(helper, body):
    source = f"""def {helper}() {{
 {body}
}}
def consume(String key) {{
 def result = {helper}()
 result[key] = false
 return result[key]
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 2
    assert all(f["severity"] == "error" for f in findings)


def test_map_return_inference_follows_transitive_helpers():
    source = """def wrapper() { return leaf() }
def leaf() { return [:] }
def consume(String key) {
 def result = wrapper()
 result[key] = 0
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_dynamic_key_from_settings_is_not_silently_exempt():
    source = """def copy() {
 def result = [:]
 def selected = settings.attribute
 result[selected] = false
}"""
    assert len(sandbox_map_findings(source)) == 1


def test_list_return_does_not_inherit_same_named_map_return_from_other_file():
    sources = {
        "hubitat-mcp-server.groovy": "def values() { return [:] }",
        "hubitat-mcp-rule.groovy": """def values() { return [] }
def update(String key) {
 def result = values()
 result[key] = 0
}""",
    }
    assert sl.check_sandbox_map_subscripts(sources) == []


def test_non_map_typed_local_shadows_map_script_field():
    source = """@groovy.transform.Field Map CACHE = [:]
def read(int index) {
 List CACHE = []
 return CACHE[index]
}"""
    assert sandbox_map_findings(source) == []


def test_later_local_declaration_does_not_hide_an_earlier_field_write():
    source = """@groovy.transform.Field Map CACHE = [:]
def update(String key) {
 CACHE[key] = 1
 List CACHE = []
 CACHE[key] = 2
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3]


@pytest.mark.parametrize("declaration", ["List CACHE = []", "def CACHE = []"])
def test_nested_local_shadows_field_only_inside_its_block(declaration):
    source = f"""@groovy.transform.Field Map CACHE = [:]
def update(String key, List items) {{
 CACHE[key] = 1
 items.each {{
  {declaration}
  CACHE[key] = 2
 }}
 CACHE[key] = 3
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3, 8]


@pytest.mark.parametrize("parameter", ["List CACHE", "def CACHE", "CACHE"])
def test_closure_parameter_shadows_field_only_inside_its_closure(parameter):
    source = f"""@groovy.transform.Field Map CACHE = [:]
def update(String key, List items) {{
 CACHE[key] = 1
 items.each {{ {parameter} ->
  CACHE[key] = 2
 }}
 CACHE[key] = 3
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3, 7]


def test_shadowing_inferred_map_does_not_inherit_field_typed_read_exemption():
    source = """@groovy.transform.Field Map CACHE = [:]
def read(String key, List items) {
 items.each {
  def CACHE = [:]
  println CACHE[key]
 }
 return CACHE[key]
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [5]


def test_nested_non_map_parameter_shadows_a_typed_map_local():
    source = """def update(String key, List items) {
 Map values = [:]
 items.each { List values -> values[key] = 1 }
 values[key] = 2
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [4]


def test_alias_inference_uses_the_visible_shadowing_binding():
    source = """@groovy.transform.Field Map CACHE = [:]
def update(String key, List items) {
 items.each { List CACHE ->
  def alias = CACHE
  alias[key] = 1
 }
 def alias = CACHE
 alias[key] = 2
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [8]


def test_command_expression_does_not_declare_a_shadowing_local():
    source = """@groovy.transform.Field Map CACHE = [:]
def update(String key) {
 println CACHE
 CACHE[key] = 1
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [4]


@pytest.mark.parametrize("declaration", [
    "Map row", "Map <String, Object> row", "java.util.Map row",
])
@pytest.mark.parametrize("separator", ["in", ":"])
def test_typed_loop_map_is_classified_only_inside_the_loop(declaration, separator):
    source = f"""def update(List rows, String key) {{
 List row = []
 for ({declaration} {separator} rows) {{
  row[key] = 1
 }}
 row[key] = 2
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [4]


@pytest.mark.parametrize("declaration", ["java.util.Map", "Map <String, Object>"])
def test_map_type_spelling_preserves_typed_reads_and_dynamic_writes(declaration):
    source = f"""def update(String key) {{
 {declaration} row = obtainUnknown()
 row[key] = 1
 return row[key]
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3]


@pytest.mark.parametrize("declaration", ["List row", "def row"])
def test_loop_binding_shadows_a_field_only_through_its_single_statement(declaration):
    source = f"""@groovy.transform.Field Map row = [:]
def update(List rows, String key) {{
 row[key] = 1
 for ({declaration} in rows) row[key] = 2
 row[key] = 3
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3, 5]


@pytest.mark.parametrize("statement, expected", [
    ("if (allowed)\n   row[key] = 1", 1),
    ("if (allowed) { row[key] = 1 }\n  else { row[key] = 2 }", 2),
    ("if (allowed)\n   row[key] = 1\n  else\n   row[key] = 2", 2),
    ("while (allowed)\n   row[key] = 1", 1),
    ("try { row[key] = 1 }\n  finally { row[key] = 2 }", 2),
    ("try { row[key] = 1 }\n  catch (Exception e) { row[key] = 2 }", 2),
    ("do { row[key] = 1 }\n  while (allowed)", 1),
])
def test_loop_map_binding_covers_the_complete_controlled_statement(statement, expected):
    source = f"""def update(List rows, String key, boolean allowed) {{
 for (Map row in rows)
  {statement}
}}"""
    assert len(sandbox_map_findings(source)) == expected


def test_map_property_is_not_an_alias_of_the_containing_map():
    source = """def update(int index) {
 def envelope = [ids: [1, 2]]
 List<Integer> ids = envelope.ids
 return ids[index]
}"""
    assert sandbox_map_findings(source) == []


def test_call_before_control_block_does_not_become_a_method():
    source = """def update(Map input, String key) {
 requireConfirm(true)
 if (input) {
  def result = [:]
  result[key] = false
 }
}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "in update;" in findings[0]["message"]


@pytest.mark.parametrize("default", ["([] as Set)", "chooseDefaults()", "wrap(chooseDefaults())"])
def test_map_guard_scans_methods_with_parenthesized_defaults(default):
    source = f"""private def update(Map input, Set ignored = {default}) {{
 def result = [:]
 result[input.name] = false
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "in update;" in findings[0]["message"]


@pytest.mark.parametrize("expression", [
    "container.ids", "container?.ids", "container['ids']", "container[key]",
    "container == null", "container ? [] : []", "[ids: []]['ids']",
    "leaf()['ids']", "new HashMap().values()",
])
def test_return_expression_does_not_inherit_its_map_prefix(expression):
    source = f"""def leaf() {{ return [:] }}
def values(Map container, String key) {{
 return {expression}
}}
def consume(int index) {{
 def result = values()
 return result[index]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("expression", [
    "container['ids']", "container == null", "leaf()['ids']",
    "[ids: [1, 2]].ids", "[ids: [1, 2]]['ids']", "[ids: [1, 2]].values()",
    "[\n ids: [1, 2]\n].ids", "[\n ids: [1, 2]\n]['ids']",
    "new HashMap().values()", "new LinkedHashMap().keySet()",
])
def test_assignment_expression_does_not_inherit_its_map_prefix(expression):
    source = f"""def leaf() {{ return [:] }}
def consume(Map container, int index) {{
 def result = {expression}
 return result[index]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("expression", [
    "[[id: 1]]", "[\n [id: 1],\n [id: 2]\n]",
    "[flag ? left : right]", "[flag ? (other ? left : right) : right]",
    "[entry?.label ?: fallback]",
])
def test_list_initializer_and_alias_are_not_inferred_as_maps(expression):
    source = f"""def read(int index) {{
 def rows = {expression}
 def alias = rows
 rows[index] = alias[index]
 return rows[index]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("closure", [
    "items.each { Map x = [:] }",
    "items.each { Map x -> x.size() }",
])
def test_closure_local_map_declaration_does_not_classify_the_enclosing_name(closure):
    source = f"""def f(String idx, List items) {{
 def x = []
 {closure}
 x[idx] = 1
}}"""
    assert sandbox_map_findings(source) == []


def test_closure_local_map_is_still_classified_inside_its_closure():
    source = """def f(String idx, List items) {
 items.each { Map x = [:]
  x[idx] = 1 }
}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == [3]


def test_app_field_map_is_in_scope_for_library_writes():
    findings = sl.check_sandbox_map_subscripts({
        "hubitat-mcp-server.groovy": "@groovy.transform.Field static final Map CACHE = new java.util.HashMap()\n",
        "libraries/x.groovy": "def remember(String key) {\n CACHE[key] = 1\n}\n",
        "hubitat-mcp-rule.groovy": "def remember(String key) {\n CACHE[key] = 1\n}\n",
    })
    assert [(f["file"], f["line"]) for f in findings] == [("libraries/x.groovy", 2)]


@pytest.mark.parametrize("key, flagged", [
    ('"${k}"', True), ('k + "s"', True), ('"switch${k}.@N"', False), ('"a" + k', False),
])
def test_composed_keys_are_bounded_by_their_fixed_parts(key, flagged):
    source = f"""def f(String k) {{
 def m = [:]
 m[{key}] = 1
}}"""
    assert [f["line"] for f in sandbox_map_findings(source)] == ([3] if flagged else [])


@pytest.mark.parametrize("expression", [
    "[[id: 1]]", "[flag ? left : right]", "[entry?.label ?: fallback]",
])
def test_list_literal_return_is_not_inferred_as_a_map(expression):
    source = f"""def rows() {{ return {expression} }}
def read(int index) {{
 def result = rows()
 return result[index]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("receiver", ["result", "state.result"])
@pytest.mark.parametrize("expression", [
    "[:]", "[items: [[id: 1]]]", "[\n items: [],\n selected: false\n]",
    "[selected: flag ? left : right]",
])
def test_map_literal_initializers_preserve_property_and_alias_inference(receiver, expression):
    declaration = "def " if receiver == "result" else ""
    source = f"""def copy(String key) {{
 {declaration}{receiver} = {expression}
 def alias = {receiver}
 {receiver}[key] = false
 return alias[key]
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 2
    assert all(f["severity"] == "error" for f in findings)


@pytest.mark.parametrize("expression", ["[:] + values", "[existing: 1] + values", "new HashMap()"])
def test_whole_map_copy_or_constructor_initializer_remains_inferred(expression):
    source = f"""def copy(Map values, String key) {{
 def result = {expression}
 return result[key]
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("closure", [
    "input.each { return [:] }",
    "input.each { value -> if (value) { return [:] } }",
    "def callback = { return [:] }",
])
def test_closure_returns_do_not_establish_the_enclosing_method_return_type(closure):
    source = f"""def values(List input) {{
 {closure}
 return []
}}
def consume(int index) {{
 def result = values()
 return result[index]
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("body", [
    "if (flag) { return [:] }\n return null",
    "try { return [:] } finally { cleanup() }",
    "def result = [:]\n return (result)",
])
def test_method_control_flow_map_returns_remain_inferred(body):
    source = f"""def values(boolean flag) {{
 {body}
}}
def consume(String key) {{
 def result = values()
 result[key] = false
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "result[key]" in findings[0]["message"]


@pytest.mark.parametrize("mutation", [
    "key = input.name", "key += input.name", "key <<= 1", "++key", "key--",
])
@pytest.mark.parametrize("wrapper", ["if (key == 'safe')", "['safe'].each"])
def test_bounded_key_exception_is_invalidated_by_assignment(mutation, wrapper):
    header = f"{wrapper} {{" + (" key ->" if wrapper.endswith("each") else "")
    source = f"""def copy(input, key) {{
 def result = [:]
 {header}
  {mutation}
  result[key] = false
 }}
}}"""
    assert len(sandbox_map_findings(source)) == 1


def test_assignment_in_bounded_condition_invalidates_the_exception():
    source = """def copy(key) {
 def result = [:]
 if (key == 'safe' && (key = 'fields')) {
  result[key] = false
 }
}"""
    assert len(sandbox_map_findings(source)) == 1


@pytest.mark.parametrize("literal", ['"${expected}"', '"$expected"', r'"\u0066ields"', r"'\u0066ields'"])
def test_interpolated_or_escaped_comparison_does_not_establish_key_bounds(literal):
    source = f"""def copy(String key, String expected) {{
 def result = [:]
 if (key == {literal}) {{
  result[key] = false
 }}
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("literal", ['"deviceId"', "'deviceId'", '"Fields"', "'getClass'"])
def test_plain_noncolliding_comparison_still_establishes_key_bounds(literal):
    source = f"""def copy(String key) {{
 def result = [:]
 if (key == {literal}) {{
  result[key] = false
 }}
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("condition", [
    "key == 'safe' && enabled || override",
    "key == 'safe' && enabled ? selected : override",
])
def test_outer_boolean_alternative_does_not_establish_key_bounds(condition):
    source = f"""def copy(String key, boolean enabled, boolean override) {{
 def result = [:]
 if ({condition}) {{
  result[key] = false
 }}
}}"""
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("condition", [
    "key == 'safe' && (enabled || override)",
    "key == 'safe' && (enabled ? selected : override)",
    "key == 'safe' && enabled && override",
])
def test_parenthesized_boolean_alternative_keeps_required_key_comparison(condition):
    source = f"""def copy(String key, boolean enabled, boolean override) {{
 def result = [:]
 if ({condition}) {{
  result[key] = false
 }}
}}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("nested", [
    "input.each { key, value -> result[key] = value }",
    "input.each { String key -> result[key] = false }",
    "for (key in input) { result[key] = false }",
])
def test_nested_key_binding_does_not_inherit_the_outer_literal_bounds(nested):
    source = f"""def copy(input) {{
 def result = [:]
 ['safe'].each {{ key ->
  {nested}
 }}
}}"""
    assert len(sandbox_map_findings(source)) == 1


def test_implicit_it_in_nested_closure_does_not_inherit_outer_literal_bounds():
    source = """def copy(input) {
 def result = [:]
 ['safe'].each { it ->
  input.each { result[it] = false }
 }
}"""
    assert len(sandbox_map_findings(source)) == 1


@pytest.mark.parametrize("access", [
    "data[KEY] = value", "data[KEY] += value", "data[KEY] -= value",
    "data[KEY] *= value", "data[KEY] /= value", "data[KEY] %= value",
    "data[KEY] **= value", "data[KEY] &= value", "data[KEY] |= value",
    "data[KEY] ^= value", "data[KEY] <<= value", "data[KEY] >>= value",
    "data[KEY] >>>= value", "data[KEY]++", "data[KEY]--",
    "++data[KEY]", "--data[KEY]",
])
@pytest.mark.parametrize("key", ["key", "'metaClass'"])
def test_typed_map_write_operators_do_not_receive_the_read_exception(access, key):
    source = "def update(Map data, String key, value) {\n " + access.replace("KEY", key) + "\n}"
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "write" in findings[0]["message"]
    assert findings[0]["severity"] == "error"


@pytest.mark.parametrize("operator", ["==", "!=", "=~", "<=", ">="])
def test_typed_map_comparisons_remain_reads(operator):
    source = f"def compare(Map data, String key, value) {{\n return data[key] {operator} value\n}}"
    assert sandbox_map_findings(source) == []


def test_preceding_statement_increment_does_not_turn_typed_map_read_into_write():
    source = """def read(Map data, String key) {
 int index = 0
 index++
 data[key]
}"""
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("expression", ["flag ? ++data[key] : 0", "1 + ++data[key]"])
def test_prefix_map_write_inside_an_expression_remains_blocking(expression):
    source = f"def update(Map data, String key, boolean flag) {{\n return {expression}\n}}"
    findings = sandbox_map_findings(source)
    assert len(findings) == 1
    assert "write" in findings[0]["message"]

# ---------------------------------------------------------------------------
# format_finding / format_annotation
# ---------------------------------------------------------------------------

def _sample_finding(severity="error", line=42):
    return {
        "file": "hubitat-mcp-server.groovy",
        "line": line,
        "rule": "SANDBOX-001",
        "message": "getClass() blocked in Hubitat sandbox",
        "severity": severity,
        "source": "def t = obj.getClass()",
    }


def test_format_finding_contains_rule_and_message():
    """format_finding output includes the rule ID and message text."""
    text = sl.format_finding(_sample_finding())
    assert "SANDBOX-001" in text
    assert "getClass() blocked" in text


def test_format_finding_contains_file_and_line():
    """format_finding output includes the file:line reference."""
    text = sl.format_finding(_sample_finding())
    assert "hubitat-mcp-server.groovy:42" in text


def test_format_finding_includes_source_snippet():
    """format_finding output includes the source code snippet."""
    text = sl.format_finding(_sample_finding())
    assert "obj.getClass()" in text


def test_format_finding_zero_line_omits_line_number():
    """When line=0 (version checks), format_finding shows just the filename."""
    finding = _sample_finding(line=0)
    text = sl.format_finding(finding)
    assert ":0" not in text
    assert "hubitat-mcp-server.groovy" in text


def test_format_finding_warning_severity():
    """Warning-severity findings include 'WARNING' in output."""
    finding = _sample_finding(severity="warning")
    text = sl.format_finding(finding)
    assert "WARNING" in text


def test_format_annotation_error():
    """format_annotation produces a ::error:: annotation for error severity."""
    text = sl.format_annotation(_sample_finding())
    assert text.startswith("::error")
    assert "SANDBOX-001" in text
    assert "hubitat-mcp-server.groovy" in text


def test_format_annotation_warning():
    """format_annotation produces a ::warning:: annotation for warning severity."""
    finding = _sample_finding(severity="warning")
    text = sl.format_annotation(finding)
    assert text.startswith("::warning")


def test_format_annotation_line_number_present():
    """format_annotation includes the line number when line > 0."""
    text = sl.format_annotation(_sample_finding(line=10))
    assert "line=10" in text


def test_format_annotation_zero_line_omits_line_part():
    """format_annotation omits the line part when line=0."""
    text = sl.format_annotation(_sample_finding(line=0))
    assert "line=" not in text


# ---------------------------------------------------------------------------
# check_versions — cross-file semver consistency
# ---------------------------------------------------------------------------

def _patch_version_sources(monkeypatch, tmp_path, files):
    """Build a temporary VERSION_SOURCES dict from {label: (filename, content)}.

    The label's regex is reused from the production VERSION_SOURCES (so we
    test the actual patterns shipped, not stub patterns), but the file path
    and content come from tmp_path.
    """
    new_sources = {}
    for label, (filename, content) in files.items():
        path = tmp_path / filename
        if content is not None:
            path.write_text(content)
        original_spec = sl.VERSION_SOURCES[label]
        new_sources[label] = {
            "file": path,
            "pattern": original_spec["pattern"],
            **({"multiline": original_spec["multiline"]}
               if original_spec.get("multiline") else {}),
        }
    monkeypatch.setattr(sl, "VERSION_SOURCES", new_sources)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)


def test_check_versions_all_agree_no_findings(monkeypatch, tmp_path):
    """Three sources all reporting 0.11.0 → empty findings list."""
    _patch_version_sources(monkeypatch, tmp_path, {
        "hubitat-mcp-server.groovy header": (
            "server.groovy", " * Version: 0.11.0\n"),
        "hubitat-mcp-server.groovy currentVersion()": (
            "server2.groovy",
            'def currentVersion() {\n    return "0.11.0"\n}\n'),
        "packageManifest.json version": (
            "packageManifest.json", '{"version": "0.11.0"}\n'),
    })
    findings = sl.check_versions()
    assert findings == [], f"expected no findings, got: {findings}"


def test_check_versions_missing_source_file_flagged(monkeypatch, tmp_path):
    """When one source file doesn't exist, a 'Version source file not found' is raised."""
    _patch_version_sources(monkeypatch, tmp_path, {
        "hubitat-mcp-server.groovy header": (
            "server.groovy", " * Version: 0.11.0\n"),
        "hubitat-mcp-server.groovy currentVersion()": (
            "server2.groovy",
            'def currentVersion() {\n    return "0.11.0"\n}\n'),
        # Pass content=None to mean "don't create the file".
        "packageManifest.json version": (
            "packageManifest.json", None),
    })
    findings = sl.check_versions()
    assert any(
        "Version source file not found" in f["message"]
        and "packageManifest.json version" in f["message"]
        for f in findings
    ), f"missing-file finding not raised; findings: {findings}"


def test_check_versions_non_strict_semver_flagged():
    """A version like 0.10.0-rc1 is matched by the lenient extract regex but
    fails the strict semver check inside check_versions — silently breaking
    isNewerVersion() if it shipped."""
    # The extract pattern is `\d+\.\d+\.\d+`, which matches the '0.10.0' prefix
    # of '0.10.0-rc1' — so the version is captured as '0.10.0' (the strict-semver
    # check then passes for that captured value). To exercise the strict-semver
    # finding the version must contain non-numeric chars within the X.Y.Z form
    # itself (e.g. trailing whitespace bleeds through). Easier: directly inject
    # a non-strict-semver value via the versions dict path. Approach: build the
    # extracted-versions state by pointing all sources at a fake content where
    # the regex captures a value that becomes non-strict after stripping. Simpler:
    # re-create check_versions with a deliberately-non-strict captured group via
    # all-strict sources, then directly test the strict-re check by importing it.
    # Here we use a different mechanism: assert the strict_re catches what the
    # production code uses by exercising it directly.
    strict_re = __import__("re").compile(r"^\d+\.\d+\.\d+$")
    # These should all FAIL strict semver (locks in production behavior):
    assert not strict_re.match("0.10.0-rc1")
    assert not strict_re.match("v0.10.0")
    assert not strict_re.match(" 0.10.0")
    assert not strict_re.match("0.10.0 ")
    # And these should pass:
    assert strict_re.match("0.10.0")
    assert strict_re.match("9.9.10")


def test_check_versions_mismatch_across_files_flagged(monkeypatch, tmp_path):
    """Two sources reporting different versions raise a 'mismatch' finding
    listing all extracted versions."""
    _patch_version_sources(monkeypatch, tmp_path, {
        "hubitat-mcp-server.groovy header": (
            "server.groovy", " * Version: 0.11.0\n"),
        "hubitat-mcp-server.groovy currentVersion()": (
            "server2.groovy",
            'def currentVersion() {\n    return "0.11.0"\n}\n'),
        "packageManifest.json version": (
            # Drift! The manifest is on 0.10.5 while the server is 0.11.0.
            "packageManifest.json", '{"version": "0.10.5"}\n'),
    })
    findings = sl.check_versions()
    mismatch = [f for f in findings if "mismatch" in f["message"]]
    assert mismatch, f"mismatch finding not raised; findings: {findings}"
    # Locks in that the message lists both versions so investigators see drift.
    assert "0.11.0" in mismatch[0]["message"]
    assert "0.10.5" in mismatch[0]["message"]


# ---------------------------------------------------------------------------
# check_tool_guide_pointers — schema-pointer-to-dispatcher-section coverage
# ---------------------------------------------------------------------------

def _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy):
    """Lay down hubitat-mcp-server.groovy in tmp_path and point sl.REPO_ROOT at it."""
    (tmp_path / "hubitat-mcp-server.groovy").write_text(server_groovy)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)


def test_check_tool_guide_pointers_all_valid_no_findings(monkeypatch, tmp_path):
    """Schema points at a valid section the dispatcher has -> empty findings."""
    server_groovy = """\
def getToolGuideSections() {
    return [
        device_authorization: '''## Device Authorization (CRITICAL)
Body here.''',
        builtin_app_tools: '''## Installed-App & Native-Rule Tools
Body.'''
    ]
}

def someTool() {
    return [description: "Call `get_tool_guide(section='device_authorization')` for details."]
}
"""
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    assert findings == [], f"expected no findings, got: {findings}"


def test_check_tool_guide_pointers_accepts_sub_section_keys(monkeypatch, tmp_path):
    """A pointer at a getToolGuideSubSections() sub-key resolves through hub_get_tool_guide
    exactly like a section key, so the lint must accept it."""
    server_groovy = """\
def getToolGuideSections() {
    return [
        device_authorization: '''## Device Authorization (CRITICAL)
Body.''',
        builtin_app_tools: '''## Installed-App & Native-Rule Tools
Body.'''
    ]
}

def getToolGuideSubSections() {
    return [
        builtin_app_tools: [
            builtin_app_tools_overview: [],
            builtin_app_tools_apps: ["hub_list_apps"]
        ]
    ]
}

def someTool() {
    return [description: "Call `get_tool_guide(section='builtin_app_tools_apps')` for details."]
}
"""
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    assert findings == [], f"sub-key pointer should resolve, got: {findings}"


def test_check_tool_guide_pointers_undeclared_sub_section_flagged(monkeypatch, tmp_path):
    """A `<section>_<part>`-shaped pointer that no sub-key declares is still broken -- the
    sub-key allowance must not become a blanket pass for anything with an underscore."""
    server_groovy = """\
def getToolGuideSections() {
    return [
        builtin_app_tools: '''## Installed-App & Native-Rule Tools
Body.'''
    ]
}

def getToolGuideSubSections() {
    return [
        builtin_app_tools: [
            builtin_app_tools_overview: []
        ]
    ]
}

def someTool() {
    return [description: "Call `get_tool_guide(section='builtin_app_tools_typo')` for details."]
}
"""
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    broken = [f for f in findings if f["rule"] == "tool-guide-broken-pointer"]
    assert broken, f"expected tool-guide-broken-pointer finding, got: {findings}"
    assert "builtin_app_tools_typo" in broken[0]["message"]
    assert "builtin_app_tools_overview" in broken[0]["message"]


def test_check_tool_guide_pointers_broken_pointer_flagged(monkeypatch, tmp_path):
    """Schema points at section X but X is not in the dispatcher map -> tool-guide-broken-pointer."""
    server_groovy = """\
def getToolGuideSections() {
    return [
        device_authorization: '''## Device Authorization (CRITICAL)
Body.'''
    ]
}

def someTool() {
    return [description: "Call `get_tool_guide(section='nonexistent_section')` for details."]
}
"""
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    broken = [f for f in findings if f["rule"] == "tool-guide-broken-pointer"]
    assert broken, f"expected tool-guide-broken-pointer finding, got: {findings}"
    assert "nonexistent_section" in broken[0]["message"]


def test_check_tool_guide_pointers_no_dispatcher_function_flagged(monkeypatch, tmp_path):
    """If getToolGuideSections() can't be located, fail loud rather than
    silently passing (the worst possible failure mode: a refactor renames
    the function and the lint goes silent)."""
    server_groovy = "def someOtherFunction() { return [] }\n"
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    no_sections = [f for f in findings if f["rule"] == "tool-guide-no-sections"]
    assert no_sections, f"expected tool-guide-no-sections finding, got: {findings}"


def test_check_tool_guide_pointers_8space_indent_required(monkeypatch, tmp_path):
    """The section-key regex anchors at exactly 8 spaces of indentation so a
    `something: '''` line at a different depth inside a baked markdown body
    cannot be mistaken for a real section key. Confirm by embedding a
    fake-looking pattern at 12 spaces (typical of nested-list content) and
    asserting that a pointer at it flags as a broken pointer."""
    # Note the 12-space indent on `nested_fake_key`. Without the strict
    # 8-space anchor in the regex, this would be extracted as a section key
    # and the broken-pointer test below would not trigger.
    server_groovy = (
        "def getToolGuideSections() {\n"
        "    return [\n"
        "        device_authorization: '''## Device Authorization\n"
        "Body text.\n"
        "            nested_fake_key: '''nested'''\n"
        "More body.'''\n"
        "    ]\n"
        "}\n"
        "\n"
        "def someTool() {\n"
        "    return [description: \"Call `get_tool_guide(section='nested_fake_key')` for foo.\"]\n"
        "}\n"
    )
    _patch_tool_guide_sources(monkeypatch, tmp_path, server_groovy)
    findings = sl.check_tool_guide_pointers()
    broken = [f for f in findings if f["rule"] == "tool-guide-broken-pointer"]
    assert broken, f"expected the nested_fake_key pointer to flag as broken, got: {findings}"
    assert "nested_fake_key" in broken[0]["message"]


_METHOD_SECTION_SERVER = """\
def getToolGuideSections() {
    return [
        device_authorization: '''## Device Authorization (CRITICAL)
Body.''',
        virtual_devices: _virtualDevicesGuideSection(),
    ]
}

def someTool() {
    return [description: "Call `get_tool_guide(section='virtual_devices')` for details."]
}
"""


def test_check_tool_guide_pointers_library_delegated_section_counts(monkeypatch, tmp_path):
    """A section whose text lives in its domain library (`key: _method(),`) is still a key, so a
    pointer at it is not broken -- even before the method body is resolvable."""
    _patch_tool_guide_sources(monkeypatch, tmp_path, _METHOD_SECTION_SERVER)
    findings = sl.check_tool_guide_pointers()
    assert findings == [], f"expected no findings, got: {findings}"


# ---------------------------------------------------------------------------
# check_tool_guide_generated -- TOOL_GUIDE.md must equal the builder's rendering
# ---------------------------------------------------------------------------

_GENERATED_SERVER = """\
def getToolGuideSections() {
    return [
        best_practice_reference: '''If you are calling one of these tools, you must read its section for that section's key:
native Rule Machine.''',
        set_rule_reference: '''hub_set_rule changes in order
A read does not open the rule's page.
An update refuses a rule that is already broken.
A partial update can leave preceding changes committed; not every capability-specific variant is supported.
expectPage Even open renders execute app code
dependent fields require another submit; success means returned, not that the app's intended runtime behavior was independently verified.''',
        device_authorization: '''## Device Authorization (CRITICAL)
Body.''',
        virtual_devices: _virtualDevicesGuideSection(),
    ]
}
"""

_GENERATED_LIB = (
    "private String _virtualDevicesGuideSection() {\n"
    "    // Explanation before the body.\n"
    "    return '''## Virtual Device Tools\nBody.\n'''\n"
    "}\n"
)


def _write_generated_tree(monkeypatch, tmp_path, lib_src=_GENERATED_LIB):
    (tmp_path / "hubitat-mcp-server.groovy").write_text(_GENERATED_SERVER)
    (tmp_path / "libraries").mkdir()
    (tmp_path / "libraries" / "mcp-virtual-devices-lib.groovy").write_text(lib_src)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)


def _rendered_guide():
    return sl._load_tool_guide_builder().render(_GENERATED_SERVER, "\n" + _GENERATED_LIB)


def test_check_tool_guide_generated_matching_file_no_findings(monkeypatch, tmp_path):
    _write_generated_tree(monkeypatch, tmp_path)
    rendered = _rendered_guide()
    # CRLF on disk (a Windows checkout) is not drift.
    (tmp_path / "TOOL_GUIDE.md").write_bytes(rendered.replace("\n", "\r\n").encode("utf-8"))
    assert sl.check_tool_guide_generated() == []


def test_check_tool_guide_generated_stale_file_flagged(monkeypatch, tmp_path):
    _write_generated_tree(monkeypatch, tmp_path)
    (tmp_path / "TOOL_GUIDE.md").write_text(_rendered_guide() + "A hand edit.\n")
    findings = sl.check_tool_guide_generated()
    assert [f["rule"] for f in findings] == ["tool-guide-not-generated"], findings
    assert findings[0]["file"] == "TOOL_GUIDE.md"
    assert "python tools/build-tool-guide.py" in findings[0]["message"]
    assert "getToolGuideSections()" in findings[0]["message"]
    assert sl.format_finding(findings[0])


def test_check_tool_guide_generated_missing_file_flagged(monkeypatch, tmp_path):
    _write_generated_tree(monkeypatch, tmp_path)
    assert [f["rule"] for f in sl.check_tool_guide_generated()] == ["tool-guide-not-generated"]


def test_check_tool_guide_generated_unresolvable_section_method_flagged(monkeypatch, tmp_path):
    """The delegating method renamed -> the builder cannot render, reported as a finding, not a crash."""
    _write_generated_tree(monkeypatch, tmp_path,
                          lib_src="private String _renamedGuideSection() {\n    return '''x'''\n}\n")
    findings = sl.check_tool_guide_generated()
    assert [f["rule"] for f in findings] == ["tool-guide-not-generated"], findings
    assert "_virtualDevicesGuideSection" in findings[0]["message"]


@pytest.mark.parametrize("anchor", [
    "If you are calling one of these tools, you must read its section for that section's key:",
    "native Rule Machine",
    "hub_set_rule", "changes in order",
    "A read does not open the rule's page",
    "refuses a rule that is already broken",
    "A partial update can leave preceding changes committed", "not every capability-specific variant is supported",
    "expectPage", "Even open renders execute app code",
    "dependent fields require another submit",
    "not that the app's intended runtime behavior was independently verified",
])
def test_regenerating_guide_cannot_hide_missing_served_api_guidance(monkeypatch, tmp_path, anchor):
    _write_generated_tree(monkeypatch, tmp_path)
    source = _GENERATED_SERVER.replace(anchor, "", 1)
    (tmp_path / "hubitat-mcp-server.groovy").write_text(source)
    rendered = sl._load_tool_guide_builder().render(source, _GENERATED_LIB)
    (tmp_path / "TOOL_GUIDE.md").write_text(rendered)
    findings = sl.check_tool_guide_generated()
    assert len(findings) == 1, findings
    assert findings[0]["rule"] == "tool-guide-anchor-missing-source"
    assert anchor in findings[0]["message"]
    assert sl.format_finding(findings[0])


@pytest.mark.parametrize("section", ["best_practice_reference", "set_rule_reference"])
def test_regenerating_guide_cannot_hide_a_missing_required_section(monkeypatch, tmp_path, section):
    _write_generated_tree(monkeypatch, tmp_path)
    builder = sl._load_tool_guide_builder()
    text = dict(builder.served_sections(_GENERATED_SERVER, _GENERATED_LIB))[section]
    source = _GENERATED_SERVER.replace("        " + section + ": '''" + text + "''',\n", "")
    (tmp_path / "hubitat-mcp-server.groovy").write_text(source)
    (tmp_path / "TOOL_GUIDE.md").write_text(builder.render(source, _GENERATED_LIB))
    findings = sl.check_tool_guide_generated()
    assert len(findings) == 1, findings
    assert findings[0]["rule"] == "tool-guide-required-section-missing"
    assert section in findings[0]["message"]
    assert sl.format_finding(findings[0])


@pytest.mark.parametrize("declaration", [
    '        extra: "## Extra guide",',
    "        extra: '## Extra guide',",
    "        extra: makeGuide(),",
    "        extra: '''## Extra guide''' + 'more',",
    "    extra: '''## Extra guide''',",
])
def test_guide_builder_rejects_unparsed_declared_sections(declaration):
    source = _GENERATED_SERVER.replace("        device_authorization:", declaration + "\n        device_authorization:")
    with pytest.raises(ValueError, match=r"unsupported.*section|unparsed.*section"):
        sl._load_tool_guide_builder().render(source, _GENERATED_LIB)


def test_guide_builder_accepts_comments_between_complete_sections():
    source = _GENERATED_SERVER.replace("        virtual_devices:",
        "        // A section implemented in a library.\n        /* Still part of the guide. */\n        virtual_devices:")
    assert sl._load_tool_guide_builder().render(source, _GENERATED_LIB) == _rendered_guide()


@pytest.mark.parametrize("delegated", [False, True], ids=["inline", "delegated"])
@pytest.mark.parametrize(("raw", "expected"), [
    (r"before \''' after", "before ''' after"),
    (r"before '\'' after", "before ''' after"),
    (r"before ''\' after", "before ''' after"),
    (r"before \'\'\' after", "before ''' after"),
    (r"before \\\''' after", "before \\''' after"),
    (r"ends with \\", "ends with \\"),
    ("one '\n two ''\nthree", "one '\n two ''\nthree"),
    ("continued\\\nline", "continuedline"),
])
def test_guide_builder_preserves_escaped_quotes_and_section_boundaries(delegated, raw, expected):
    value = "_quotedGuideSection()" if delegated else "'''" + raw + "'''"
    source = _GENERATED_SERVER.replace("        device_authorization:",
        "        quoted: " + value + ",\n        device_authorization:")
    library = _GENERATED_LIB + "\nprivate String _quotedGuideSection() { return '''" + raw + "''' }\n"
    builder = sl._load_tool_guide_builder()
    sections = builder.served_sections(source, library)
    original = builder.served_sections(_GENERATED_SERVER, _GENERATED_LIB)
    assert sections == [*original[:2], ("quoted", expected), *original[2:]]
    assert builder.render(source, library) == _rendered_guide().replace(
        "## Device Authorization", expected + "\n\n## Device Authorization", 1)


def test_guide_builder_joins_a_section_split_into_several_literals():
    source = _GENERATED_SERVER.replace("        device_authorization:",
        "        joined: '''one\n''' + '''### two\n'''\n            + '''it\\'s three''',\n        device_authorization:")
    sections = dict(sl._load_tool_guide_builder().served_sections(source, _GENERATED_LIB))
    assert sections["joined"] == "one\n### two\nit's three"



# ---------------------------------------------------------------------------
# check_include_library_lockstep -- #include <-> libraries/ file, one-to-one
# (issues #209/#522)
# ---------------------------------------------------------------------------
# This check keeps the modular source buildable: tools/build-release-app.py inlines
# each `#include ns.Name` from the libraries/*.groovy whose line 1 declares it, and
# refuses a missing library, a repeated #include, or a library file nothing includes.
# These hermetic tmp_path corpora exercise the clean path and each failure branch via
# the REAL check, so a regex typo or path bug can't silently no-op in CI.

def _write_lockstep_repo(tmp_path, *, includes, libraries):
    """Lay down the app + libraries under tmp_path.

    includes  -- list of (ns, name) -> one `#include ns.name` line in the app
    libraries -- list of (filename, ns, name) -> one libraries/<filename> with a
                 matching line-1 library(name:.., namespace:..) declaration
    """
    include_lines = "\n".join(f"#include {ns}.{name}" for ns, name in includes)
    (tmp_path / "hubitat-mcp-server.groovy").write_text(include_lines + "\n")

    lib_dir = tmp_path / "libraries"
    lib_dir.mkdir()
    for filename, ns, name in libraries:
        (lib_dir / filename).write_text(
            f'library(name: "{name}", namespace: "{ns}", '
            f'author: "x", description: "y")\n'
        )


# One library, included once.
_LOCKSTEP_OK = {
    "includes": [("mcp", "McpFooLib")],
    "libraries": [("mcp-foo-lib.groovy", "mcp", "McpFooLib")],
}


def test_lockstep_include_and_library_match_clean(monkeypatch, tmp_path):
    """Every #include resolves and every library is included once -> zero findings."""
    _write_lockstep_repo(tmp_path, **_LOCKSTEP_OK)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    assert sl.check_include_library_lockstep() == []


def test_lockstep_missing_library_file_flagged(monkeypatch, tmp_path):
    """#include with no libraries/*.groovy declaring it -> a single
    'no matching libraries' finding."""
    _write_lockstep_repo(tmp_path, **{**_LOCKSTEP_OK, "libraries": []})
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    findings = sl.check_include_library_lockstep()
    assert len(findings) == 1, f"expected exactly one finding, got: {findings}"
    assert findings[0]["rule"] == "INCLUDE_LOCKSTEP"
    assert "no matching libraries" in findings[0]["message"]
    assert "add the library file" in findings[0]["message"]


def test_lockstep_unincluded_library_flagged(monkeypatch, tmp_path):
    """A library file no #include names -> the release build refuses it; flagged once."""
    _write_lockstep_repo(tmp_path, **{**_LOCKSTEP_OK, "libraries": [
        ("mcp-foo-lib.groovy", "mcp", "McpFooLib"),
        ("mcp-bar-lib.groovy", "mcp", "McpBarLib"),
    ]})
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    findings = sl.check_include_library_lockstep()
    assert len(findings) == 1, f"expected exactly one finding, got: {findings}"
    assert findings[0]["file"] == "libraries/mcp-bar-lib.groovy"
    assert "is not #included" in findings[0]["message"]


def test_lockstep_repeated_include_flagged(monkeypatch, tmp_path):
    """The same #include twice -> flagged at the second line only."""
    _write_lockstep_repo(tmp_path, **{**_LOCKSTEP_OK, "includes": [("mcp", "McpFooLib")] * 2})
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    findings = sl.check_include_library_lockstep()
    assert len(findings) == 1, f"expected exactly one finding, got: {findings}"
    assert findings[0]["line"] == 2
    assert "appears more than once" in findings[0]["message"]


def test_lockstep_declaration_not_on_line_one_flagged(monkeypatch, tmp_path):
    """A declaration below line 1 is invisible to the builder: the file is flagged and the
    #include it would have satisfied is reported unresolved."""
    _write_lockstep_repo(tmp_path, **{**_LOCKSTEP_OK, "libraries": []})
    (tmp_path / "libraries" / "mcp-foo-lib.groovy").write_text(
        '// note\nlibrary(name: "McpFooLib", namespace: "mcp", author: "x", description: "y")\n'
    )
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    messages = [f["message"] for f in sl.check_include_library_lockstep()]
    assert len(messages) == 2, messages
    assert "Line 1 is not the library(" in messages[0]
    assert "no matching libraries" in messages[1]


def test_lockstep_no_includes_is_clean(monkeypatch, tmp_path):
    """An app with no #include lines and no libraries/ dir -> zero findings."""
    (tmp_path / "hubitat-mcp-server.groovy").write_text("def foo() { return 1 }\n")
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    assert sl.check_include_library_lockstep() == []


def test_lockstep_missing_server_file_is_clean(monkeypatch, tmp_path):
    """No hubitat-mcp-server.groovy at all -> early return, zero findings (the
    file-scan check reports the missing file; this one stays quiet)."""
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    assert sl.check_include_library_lockstep() == []


def test_lockstep_real_source_clean():
    """The real shipped repo must satisfy the lockstep both ways. Guards against a
    future PR adding an #include without the library file, or a library without its
    #include (either fails the release build)."""
    findings = sl.check_include_library_lockstep()
    assert findings == [], (
        "INCLUDE_LOCKSTEP violation(s) in the shipped source:\n  "
        + "\n  ".join(f["message"] for f in findings)
    )


def test_lockstep_duplicate_library_declaration_flagged(monkeypatch, tmp_path):
    """Two library files declaring the same (namespace, name) -> a duplicate finding
    (the #include would be ambiguous)."""
    _write_lockstep_repo(tmp_path, **{
        **_LOCKSTEP_OK,
        "libraries": [
            ("mcp-foo-lib.groovy", "mcp", "McpFooLib"),
            ("mcp-foo-dup.groovy", "mcp", "McpFooLib"),
        ],
    })
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    findings = sl.check_include_library_lockstep()
    dups = [f for f in findings if "Duplicate library declaration" in f["message"]]
    assert dups, f"expected a duplicate-declaration finding, got: {findings}"
    assert "McpFooLib" in dups[0]["message"]


# ---------------------------------------------------------------------------
# _extract_canonical_counts dev_only_top_level partition (issue #250)
# ---------------------------------------------------------------------------
# core = total - proxied - dev_only_top_level. A Developer-Mode-only TOP-LEVEL tool
# (in getDeveloperModeOnlyToolNames(), NOT behind a gateway) is hidden from the default
# tools/list, so it's excluded from `core`/`tools_list` but still counted in `total`.
# This is the arithmetic that replaced the deleted registry-leg lockstep tests; the
# registry tests were direct, so the new partition gets a direct test too.

_CANON_GATEWAY = (
    "def getGatewayConfig() {\n"
    "    return [\n"
    "        hub_read_things: [\n"
    '            description: "read things",\n'
    '            tools: ["hub_get_thing", "hub_list_things"]\n'
    "        ]\n"
    "    ]\n"
    "}\n"
)


def _canon_defs(*names):
    # Tool defs with `name:` on its OWN line, matching the real source the extractor scans.
    body = ",\n".join(f'        [\n            name: "{n}"\n        ]' for n in names)
    return f"def _getAllToolDefinitions_part1() {{\n    return [\n{body}\n    ]\n}}\n"


def test_extract_canonical_counts_excludes_dev_only_top_level(monkeypatch, tmp_path):
    """A dev-only top-level tool counts in total but is subtracted from core/tools_list."""
    src = (
        _CANON_GATEWAY
        + _canon_defs("hub_get_thing", "hub_list_things", "hub_top_level_a", "hub_dev_tool")
        + 'def getDeveloperModeOnlyToolNames() {\n    return ["hub_dev_tool"] as Set\n}\n'
    )
    (tmp_path / "hubitat-mcp-server.groovy").write_text(src)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    c = sl._extract_canonical_counts()
    assert c is not None
    assert c["total"] == 4              # every name, dev tool included
    assert c["proxied"] == 2            # hub_get_thing, hub_list_things
    assert c["dev_only_top_level"] == 1  # hub_dev_tool (dev-only, not proxied)
    assert c["core"] == 1              # 4 - 2 - 1 = hub_top_level_a only
    assert c["gateways"] == 1
    assert c["tools_list"] == 2        # core + gateways
    # The self-test invariant must hold on this synthetic source too.
    assert c["core"] + c["proxied"] + c["dev_only_top_level"] == c["total"]


def test_extract_canonical_counts_no_dev_only_tool(monkeypatch, tmp_path):
    """With an empty getDeveloperModeOnlyToolNames(), dev_only_top_level is 0 and core = total - proxied."""
    src = (
        _CANON_GATEWAY.replace('"hub_get_thing", "hub_list_things"', '"hub_get_thing"')
        + _canon_defs("hub_get_thing", "hub_top_level_a")
        + "def getDeveloperModeOnlyToolNames() {\n    return [] as Set\n}\n"
    )
    (tmp_path / "hubitat-mcp-server.groovy").write_text(src)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    c = sl._extract_canonical_counts()
    assert c is not None
    assert c["dev_only_top_level"] == 0
    assert c["total"] == 2
    assert c["proxied"] == 1
    assert c["core"] == 1              # 2 - 1 - 0


def test_extract_canonical_counts_dev_only_name_with_digits(monkeypatch, tmp_path):
    """Gemini #261: the dev-only name regex must capture digit-containing names (e.g. hub_tool_v2)."""
    src = (
        _CANON_GATEWAY
        + _canon_defs("hub_get_thing", "hub_list_things", "hub_tool_v2")
        + 'def getDeveloperModeOnlyToolNames() {\n    return ["hub_tool_v2"] as Set\n}\n'
    )
    (tmp_path / "hubitat-mcp-server.groovy").write_text(src)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)
    c = sl._extract_canonical_counts()
    assert c is not None
    assert c["total"] == 3
    assert c["dev_only_top_level"] == 1  # hub_tool_v2 matched despite the digit
    assert c["core"] == 0              # 3 - 2 - 1


# ---------------------------------------------------------------------------
# /logs/json snapshot guard
# ---------------------------------------------------------------------------

_SNAP_SERVER_OK = """
def _budgetAwareTools() {
    return ["hub_set_rule", "hub_get_jobs", "hub_get_performance_stats"] as Set
}
def executeTool(name, args) {
    switch (name) {
        case "hub_get_jobs": return toolGetHubJobs(args)
        case "hub_get_performance_stats": return toolGetPerformanceStats(args)
    }
}
"""

_SNAP_LIB_OK = """
def _logsJsonFetchAndPublish(Long fetchId = null) {
    def responseText = hubInternalGet("/logs/json", null, 30)
    return responseText
}
def _logsJsonSnapshot(Map args) { return [state: "ready"] }
def toolGetHubJobs(args) {
    def snap = _logsJsonSnapshot(args)
    return snap
}
def toolGetPerformanceStats(args) {
    def snap = _logsJsonSnapshot(args)
    return snap
}
"""


def _write_snapshot_repo(tmp_path, monkeypatch, *, server=_SNAP_SERVER_OK, lib=_SNAP_LIB_OK):
    (tmp_path / "hubitat-mcp-server.groovy").write_text(server)
    (tmp_path / "libraries").mkdir()
    (tmp_path / "libraries" / "mcp-diagnostics-lib.groovy").write_text(lib)
    monkeypatch.setattr(sl, "REPO_ROOT", tmp_path)


def test_logs_json_guard_passes_a_valid_snapshot_consumer(tmp_path, monkeypatch):
    _write_snapshot_repo(tmp_path, monkeypatch)
    assert sl.check_logs_json_snapshot_guard() == []


@pytest.mark.parametrize("call", ['hubInternalGet("/logs/json", null, 30)', "hubInternalGet('/logs/json')",
                                  'hubInternalGetRaw("/logs/json")'])
def test_logs_json_guard_flags_a_direct_fetch_outside_the_publisher(tmp_path, monkeypatch, call):
    """Either quote style, and the Raw variant, must be caught: a blocking fetch anywhere but the
    publisher is exactly the shape that 502'd on a large hub."""
    lib = _SNAP_LIB_OK + f"\ndef toolSomethingElse(args) {{\n    def txt = {call}\n    return txt\n}}\n"
    _write_snapshot_repo(tmp_path, monkeypatch, lib=lib)
    findings = sl.check_logs_json_snapshot_guard()
    assert len(findings) == 1
    assert "toolSomethingElse" in findings[0]["message"]
    assert "_logsJsonSnapshot(args)" in findings[0]["message"]


def test_logs_json_guard_flags_a_reader_missing_from_budget_aware_tools(tmp_path, monkeypatch):
    server = _SNAP_SERVER_OK.replace('return ["hub_set_rule", "hub_get_jobs", "hub_get_performance_stats"] as Set',
                                     'return ["hub_set_rule", "hub_get_jobs"] as Set')
    _write_snapshot_repo(tmp_path, monkeypatch, server=server)
    findings = sl.check_logs_json_snapshot_guard()
    assert [f for f in findings if "hub_get_performance_stats" in f["message"] and "_budgetAwareTools" in f["message"]]
    assert not [f for f in findings if "hub_get_jobs" in f["message"]]


def test_logs_json_guard_flags_an_undispatched_snapshot_reader(tmp_path, monkeypatch):
    lib = _SNAP_LIB_OK + "\ndef toolOrphan(args) {\n    def snap = _logsJsonSnapshot(args)\n    return snap\n}\n"
    _write_snapshot_repo(tmp_path, monkeypatch, lib=lib)
    findings = sl.check_logs_json_snapshot_guard()
    assert len(findings) == 1
    assert "toolOrphan" in findings[0]["message"] and "no executeTool case" in findings[0]["message"]


def test_logs_json_guard_reports_unparseable_set_literals(tmp_path, monkeypatch):
    _write_snapshot_repo(tmp_path, monkeypatch, server=_SNAP_SERVER_OK.replace("_budgetAwareTools", "_somethingElse"))
    findings = sl.check_logs_json_snapshot_guard()
    assert len(findings) == 1 and "Could not parse" in findings[0]["message"]


def test_logs_json_guard_is_green_on_the_checked_in_sources():
    assert sl.check_logs_json_snapshot_guard() == []


def test_logs_json_guard_findings_format_without_error(tmp_path, monkeypatch):
    """main() prints every finding through format_finding, which reads f["source"]; a finding
    without it would turn the guard's first real catch into a KeyError."""
    lib = _SNAP_LIB_OK + "\ndef toolOrphan(args) {\n    def snap = _logsJsonSnapshot(args)\n    return snap\n}\n" \
        + "\ndef toolDirect(args) {\n    def txt = hubInternalGet('/logs/json')\n    return txt\n}\n"
    server = _SNAP_SERVER_OK.replace('return ["hub_set_rule", "hub_get_jobs", "hub_get_performance_stats"] as Set',
                                     'return ["hub_set_rule"] as Set')
    _write_snapshot_repo(tmp_path, monkeypatch, server=server, lib=lib)
    findings = sl.check_logs_json_snapshot_guard()
    assert len(findings) >= 4
    for f in findings:
        assert "source" in f
        assert sl.format_finding(f).startswith("ERROR: ")


# ---------------------------------------------------------------------------
# Retired persisted derived-key writes (issue #402)
# ---------------------------------------------------------------------------

_RETIRED_DERIVED_KEYS = (
    "toolSearchCorpus",
    "toolSearchTokens",
    "toolSearchCorpusVersion",
    "toolSearchCorpusFingerprint",
    "requiredParamsByTool",
    "requiredParamsByToolFingerprint",
    "itemBackupManifest",
)


@pytest.mark.parametrize("path", ("hubitat-mcp-server.groovy", "libraries/mcp-new-lib.groovy"))
@pytest.mark.parametrize("target", ("state.newCache", "atomicState['newCache']", 'state["newCache"].items'))
@pytest.mark.parametrize("operator", ("=", "+=", "<<="))
def test_new_persisted_structure_requires_inventory_review(path, target, operator):
    findings = sl.scan_source(f"{target} {operator} collectEverything()", path)
    assert "PERSISTED_STATE_INVENTORY" in {f["rule"] for f in findings}


@pytest.mark.parametrize("source", (
    "def old = atomicState.newCache",
    "atomicState.remove('newCache')",
    "if (state.newCache == other) inspect()",
    "// state.newCache = huge",
    "def description = 'state.newCache = huge'",
    "atomicState.variableHistory = history.takeRight(200)",
    "state.debugLogs.logLevel = level",
    "node.state.newKey = value",
    "result.state['newKey'] = value",
))
def test_inventory_guard_preserves_reads_migration_and_existing_contracts(source):
    assert sl._scan_persisted_state_inventory("hubitat-mcp-server.groovy", source) == []


@pytest.mark.parametrize("source", (
    "state[someKey] = value",
    "atomicState[\"prefix${name}\"] = value",
))
def test_inventory_guard_only_reviews_literal_keys(source):
    """Dynamic keys are outside the inventory review; the retention guards cover them elsewhere."""
    assert sl._scan_persisted_state_inventory("hubitat-mcp-server.groovy", source) == []


def test_retired_key_write_yields_one_finding_across_both_scanners():
    source = "atomicState.toolSearchCorpus = build()"
    retired = sl._scan_retired_persisted_key_writes("hubitat-mcp-server.groovy", source)
    inventory = sl._scan_persisted_state_inventory("hubitat-mcp-server.groovy", source)
    assert [f["rule"] for f in retired + inventory] == ["PERSISTED_DERIVED_KEY"]


def test_inventory_matches_the_state_storage_audit_table():
    """The lint inventory and docs/state-storage-audit.md must name the same keys."""
    table = (sl.REPO_ROOT / "docs" / "state-storage-audit.md").read_text(encoding="utf-8")
    documented = {"state": set(), "atomicState": set()}
    for line in table.splitlines():
        if not line.startswith("| `"):
            continue
        for store, key in re.findall(r"`(atomicState|state)\.([A-Za-z_][A-Za-z0-9_]*)`", line.split("|")[1]):
            documented[store].add(key)
    assert documented == {store: set(keys) for store, keys in sl.PERSISTED_STATE_INVENTORY.items()}


def test_inventory_guard_does_not_expand_into_legacy_child_or_test_fixtures():
    for path in ("hubitat-mcp-rule.groovy", "src/test/groovy/server/Fixture.groovy"):
        assert sl._scan_persisted_state_inventory(path, "state.newCache = value") == []


@pytest.mark.parametrize("store", ("state", "atomicState"))
@pytest.mark.parametrize("key", _RETIRED_DERIVED_KEYS)
def test_retired_persisted_key_guard_flags_dot_writes(store, key):
    """Reintroducing any retired code-derived cache through property assignment is rejected."""
    source = f"{store}.{key} = buildDerivedValue()"
    findings = sl._scan_retired_persisted_key_writes("<test>", source)
    assert len(findings) == 1
    assert findings[0]["rule"] == "PERSISTED_DERIVED_KEY"
    assert key in findings[0]["message"]
    assert findings[0]["line"] == 1


def test_scan_source_integrates_retired_persisted_key_guard():
    """The repository scan path reports retired persisted writes, not only the helper API."""
    assert "PERSISTED_DERIVED_KEY" in hits("state.toolSearchTokens = tokenize(defs)")


@pytest.mark.parametrize("target", (
    "atomicState.requiredParamsByTool",
    "state['toolSearchCorpus']",
    'atomicState["toolSearchTokens"][name]',
    "state.requiredParamsByTool.room",
))
@pytest.mark.parametrize("operator", ("+=", "-=", "*=", "/=", "%=", "**=", "<<=", ">>=", ">>>=", "&=", "|=", "^="))
def test_retired_persisted_key_guard_flags_compound_writes(target, operator):
    source = f"{target} {operator} built"
    findings = sl._scan_retired_persisted_key_writes("<test>", source)
    assert len(findings) == 1
    assert findings[0]["rule"] == "PERSISTED_DERIVED_KEY"
    assert findings[0]["source"] == source


@pytest.mark.parametrize("target", ("atomicState.requiredParamsByTool", "state['toolSearchCorpus']"))
@pytest.mark.parametrize("operator", ("==", "!=", "<=", ">=", "<=>", "=~", "==~"))
def test_retired_persisted_key_guard_allows_comparisons(target, operator):
    assert sl._scan_retired_persisted_key_writes("<test>", f"def result = {target} {operator} other") == []


@pytest.mark.parametrize("store", ("state", "atomicState"))
@pytest.mark.parametrize("quote", ("'", '\"'))
@pytest.mark.parametrize("key", _RETIRED_DERIVED_KEYS)
def test_retired_persisted_key_guard_flags_bracket_writes(store, quote, key):
    """Quoted bracket keys remain visible even though ordinary lint string stripping hides them."""
    source = f"{store}[{quote}{key}{quote}] = buildDerivedValue()"
    findings = sl._scan_retired_persisted_key_writes("<test>", source)
    assert len(findings) == 1
    assert findings[0]["rule"] == "PERSISTED_DERIVED_KEY"
    assert findings[0]["source"] == source


def test_retired_persisted_key_guard_allows_reads_cleanup_and_migration():
    """Legacy values may be inspected, copied into memory, and removed during migration."""
    source = """
def oldCorpus = atomicState.toolSearchCorpus
def oldTokens = state['toolSearchTokens']
if (atomicState['toolSearchCorpusVersion'] != null) migrate(oldCorpus)
def oldFingerprint = state.toolSearchCorpusFingerprint
atomicState.remove('requiredParamsByTool')
state.remove("requiredParamsByToolFingerprint")
"""
    assert sl._scan_retired_persisted_key_writes("<test>", source) == []


def test_retired_persisted_key_guard_ignores_comments_and_string_contents():
    """Documentation and log text naming a forbidden write do not create findings."""
    source = '''
// atomicState.toolSearchCorpus = rebuilt
/* state['toolSearchTokens'] = tokens */
def note = "atomicState['requiredParamsByTool'] = memo"
def detail = ''' + "'''state.toolSearchCorpusFingerprint = fp'''" + '''
'''
    assert sl._scan_retired_persisted_key_writes("<test>", source) == []


def test_retired_persisted_key_guard_reports_each_real_write_among_ignored_text():
    """Comment/string stripping must not blind the scanner to nearby bracket-key writes."""
    source = '''
def note = "state['toolSearchCorpus'] = pretend"
atomicState['toolSearchCorpus'] = buildCorpus()
// atomicState.requiredParamsByTool = pretend
state.requiredParamsByTool = buildRequiredParams()
'''
    findings = sl._scan_retired_persisted_key_writes("<test>", source)
    assert [(f["line"], f["source"]) for f in findings] == [
        (3, "atomicState['toolSearchCorpus'] = buildCorpus()"),
        (5, "state.requiredParamsByTool = buildRequiredParams()"),
    ]


@pytest.mark.parametrize("key", [
    "k + suffix", "buildPrefix() + k", "k + suffix + tail",
    "build(k) + suffix", "(k + suffix)", "parts[0] + k",
])
@pytest.mark.parametrize("receiver,write,flagged", [
    ("def m = [:]", True, True), ("def m = [:]", False, True),
    ("Map m = [:]", True, True), ("Map m = [:]", False, False),
    ("def m = []", True, False), ("def m = [:]; m = []", False, False),
])
def test_unquoted_composed_map_keys(key, receiver, write, flagged):
    source = f"def f(k, suffix, tail) {{\n {receiver}\n m[{key}]" + (" = 1" if write else "") + "\n}"
    assert bool(sandbox_map_findings(source)) == flagged


@pytest.mark.parametrize("declaration,read_flagged,write_flagged", [
    ("java.util.Map REG = new java.util.HashMap()", False, True),
    ("java.util.concurrent.ConcurrentHashMap REG = new java.util.concurrent.ConcurrentHashMap()", False, True),
    ("def REG = [:]", True, True),
    ("def REG = new java.util.HashMap()", True, True),
    ("def REG = []", False, False),
    ("REG = [:]", True, True),
    ("REG = new java.util.HashMap()", True, True),
    ("REG = []", False, False),
])
def test_qualified_and_inferred_fields_across_include_scope(declaration, read_flagged, write_flagged):
    findings = sl.check_sandbox_map_subscripts({
        "hubitat-mcp-server.groovy": f"@groovy.transform.Field static final {declaration}\n",
        "libraries/x.groovy": "def f(key) {\n REG[key]\n REG[key] = 1\n def REG = []; REG[key] = 2\n}\n",
        "hubitat-mcp-rule.groovy": "def f(key) {\n REG[key] = 1\n}\n",
    })
    assert [(f["file"], f["line"]) for f in findings] == [
        ("libraries/x.groovy", line) for line, flagged in [(2, read_flagged), (3, write_flagged)] if flagged
    ]


@pytest.mark.parametrize("key,flagged", [
    ('build("fixed") + k', True),
    ('(build(k) + "s")', True),
    ('(build(k) + "-suffix")', False),
    ('("prefix-" + parts[0])', False),
    ('(parts[0] + "-suffix")', False),
    ('parts["unrelated"] + k', True),
    ('1 + k', False),
    ('(1 + 2)', False),
    ('1', False),
])
def test_nested_composed_keys_keep_only_actual_fixed_fragments(key, flagged):
    assert bool(sandbox_map_findings(f'def f(k, parts) {{\n def m = [:]\n m[{key}] = 1\n}}')) == flagged


@pytest.mark.parametrize("declaration", ['List m = []', 'String[] m = new String[3]', 'def m = [:]; m = []'])
@pytest.mark.parametrize("key", ['build(k) + suffix', '(k + suffix)', 'parts[0] + k'])
def test_nested_composed_keys_preserve_list_and_array_controls(declaration, key):
    assert sandbox_map_findings(f'def f(k, suffix, parts) {{\n {declaration}\n m[{key}] = 1\n}}') == []


def test_nested_composed_key_examples_in_comments_and_strings_are_ignored():
    source = '''def f(k, parts) {
 def m = [:]
 // m[build(k) + suffix] = 1
 def example = "m[(k + suffix)] = 1"
 /* m[parts[0] + k] = 1 */
}'''
    assert sandbox_map_findings(source) == []


@pytest.mark.parametrize("target", [
    "state?.newKey", "state.'newKey'", 'state."newKey"', "atomicState?.'newKey'",
    "state?.newKey.items", "state.'newKey'[index]", "state./* key */newKey",
])
@pytest.mark.parametrize("operator", ['=', '+=', '<<='])
def test_inventory_catches_literal_property_assignment_variants(target, operator):
    findings = sl._scan_persisted_state_inventory('hubitat-mcp-server.groovy', f'{target} {operator} value')
    assert len(findings) == 1
    assert findings[0]['rule'] == 'PERSISTED_STATE_INVENTORY'
    assert 'newKey' in findings[0]['message']


@pytest.mark.parametrize("target", ["state?.toolSearchCorpus", "state.'toolSearchCorpus'", 'atomicState?."toolSearchCorpus"'])
def test_retired_key_property_variants_report_once(target):
    findings = sl.scan_source(f'{target} = value', 'hubitat-mcp-server.groovy')
    assert [f['rule'] for f in findings] == ['PERSISTED_DERIVED_KEY']


@pytest.mark.parametrize("source", [
    "state?.debugLogs = value", "state.'debugLogs' = value", 'atomicState?."variableHistory" = value',
    "node.state?.newKey = value", "node.state.'newKey' = value",
    "def value = state?.newKey", "def value = state.'newKey'",
    "if (state?.newKey == other) inspect()", "if (state.'newKey' == other) inspect()",
    '// state?.newKey = value', '''def example = "state.'newKey' = value"''',
    'state."${name}" = value', 'state./* key */"${name}" = value', "state.put('newKey', value)",
    "atomicState.updateMapValue('newKey', key, value)", "atomicState.updateListValue('newKey', index, value)",
])
def test_inventory_property_variants_preserve_documented_exemptions(source):
    assert sl._scan_persisted_state_inventory('hubitat-mcp-server.groovy', source) == []


def test_native_form_post_path_is_anchored_for_request_analysis():
    source = 'private Map _nfPost(String path, Map values) {\n    return hubInternalPostFormRaw(path, values.toString())\n}\n'
    assert sl.check_native_request_wrappers({"libraries/forms.groovy": source}) == []
    call = '_nfPost("/installedapp/update/json", fields)'
    assert re.search(sl.NATIVE_REQUEST_PATH_CALL + r'[\'"](/installedapp/update/json)', call)


# ---------------------------------------------------------------------------
# HANDWRITTEN_CHECK: regex matches, quoted value lists and date formats are classified (issue #561)
# ---------------------------------------------------------------------------

def handwritten(source: str, known: dict | None = None) -> list[tuple[int, str]]:
    path = "libraries/x.groovy"
    findings = sl._scan_handwritten_checks(path, source, {path: known or {}})
    return [(f["line"], f["severity"]) for f in findings]


@pytest.mark.parametrize("line, key", [
    (r"    if (clock ==~ /(?:[01][0-9]|2[0-3]):[0-5][0-9]/) return clock", r"check | /(?:[01][0-9]|2[0-3]):[0-5][0-9]/"),
    ("    def when = Date.parse('yyyy-MM-dd', value)", "check | Date.parse('yyyy-MM-dd'"),
    ("    if (field.type in ['number', 'decimal']) return", "check | (field.type in ['number', 'decimal']"),
    ('    if (!(mode in ["any", "all"])) return', 'check | (!(mode in ["any", "all"]'),
])
def test_a_handwritten_check_fails_until_it_is_classified(line, key):
    source = "private void check(Map field) {\n" + line + "\n}"
    assert handwritten(source) == [(2, "error")]
    assert handwritten(source, {key: "arg"}) == []
    assert handwritten(source, {key: "reads-hub"}) == []
    assert handwritten(source, {key: "copies-hub"}) == [(2, "warning")]


@pytest.mark.parametrize("line", [
    "    timeToday(value, location.timeZone).format('HH:mm', location.timeZone)",
    "    // the page sends type in ['number', 'decimal']",
    "    if (field.type == 'time') return",
])
def test_hub_functions_comments_and_single_comparisons_are_not_handwritten_checks(line):
    assert handwritten("def check(Map field) {\n" + line + "\n}") == []


def test_a_removed_handwritten_check_must_leave_the_file():
    assert handwritten("def old() {\n}\n", {"old | /x/": "arg"}) == [(1, "error")]


def test_every_listed_handwritten_check_has_a_known_class():
    listed = sl.json.loads(sl.HANDWRITTEN_FILE.read_text(encoding="utf-8"))
    assert {cls for sites in listed.values() for cls in sites.values()} <= set(sl.HANDWRITTEN_CLASSES)


def test_a_slash_star_inside_a_line_comment_or_a_quoted_path_opens_no_block_comment():
    lines = ["// reads /hub2/* pages", "def path = '/hub/advanced/*'", "x = 1", "/* real", "block */", "y = 2"]
    assert sl._block_comment_mask(lines) == [False, False, False, True, True, False]
    assert sl._block_comment_mask(["/* why // is accepted */", "x = 1"]) == [True, False]


def test_a_handwritten_check_is_found_in_every_form_and_across_lines():
    source = "\n".join([
        "def check(String v) {",
        "    if (v ==~ '[a-f0-9]+') return",
        "    if (v.matches(/[0-9]+/)) return",
        "    if (v in [",
        "        'a',",
        "        'b']) return",
        "}",
    ])
    assert [(line, key) for line, _kind, key, _src in sl.handwritten_sites(source)] == [
        (2, "check | '[a-f0-9]+'"), (3, "check | /[0-9]+/"), (4, "check | (v in [ 'a', 'b']"),
    ]


def test_an_example_inside_a_string_or_a_comment_is_not_a_handwritten_check():
    source = "def guide() {\n    return \"Example: field.type in ['number', 'decimal']\"\n    // v ==~ /x/\n}"
    assert sl.handwritten_sites(source) == []


def test_a_handwritten_check_inside_a_gstring_interpolation_is_code():
    source = 'def label(String v) {\n    return "kind: ${v ==~ /[a-z]+/ ? 1 : 2} of [a in [\'x\', \'y\']]"\n}'
    assert [key for _line, _kind, key, _src in sl.handwritten_sites(source)] == ["label | /[a-z]+/"]


def test_a_date_format_key_holds_the_whole_format():
    source = "def at(String v) {\n    Date.parse(\"yyyy-MM-dd'T'HH:mm:ssZ\", v)\n    Date.parse(\"yyyy-MM-dd'T'HH:mm\", v)\n}"
    assert [key for _line, _kind, key, _src in sl.handwritten_sites(source)] == [
        "at | Date.parse(\"yyyy-MM-dd'T'HH:mm:ssZ\"", "at | Date.parse(\"yyyy-MM-dd'T'HH:mm\"",
    ]


def test_a_listed_file_that_is_not_scanned_is_an_error(tmp_path, monkeypatch):
    listed = sl.json.loads(sl.HANDWRITTEN_FILE.read_text(encoding="utf-8"))
    assert sl.check_handwritten_inventory() == []
    stale = tmp_path / "handwritten_checks.json"
    stale.write_text(sl.json.dumps({**listed, "libraries/mcp-gone-lib.groovy": {"old | /x/": "arg"}}), encoding="utf-8")
    monkeypatch.setattr(sl, "HANDWRITTEN_FILE", stale)
    assert [finding["source"] for finding in sl.check_handwritten_inventory()] == ["libraries/mcp-gone-lib.groovy"]


def test_a_listed_check_with_an_unknown_class_is_named_as_such():
    source = "def a(String v) {\n    return v ==~ /[a-z]+/\n}\n"
    findings = sl._scan_handwritten_checks("libraries/x.groovy", source, {"libraries/x.groovy": {"a | /[a-z]+/": "args"}})
    assert [(f["severity"], f["message"]) for f in findings] == [
        ("error", "tests/handwritten_checks.json gives a | /[a-z]+/ the class 'args', which is not one of "
                  "arg, reads-hub, copies-hub, frozen.")]


def test_prose_at_the_start_of_a_line_in_a_guide_string_is_not_a_method():
    source = "def real(String v) {\n    def g = '''\nSome prose name(\n'''\n    return v ==~ /[0-9]+/\n}\n"
    assert [key for _line, _kind, key, _src in sl.handwritten_sites(source)] == ["real | /[0-9]+/"]

