"""Secret-safe HTTP timing helpers for the live official-SDK conformance run."""

from __future__ import annotations

import json
import os
import re
import time
from collections.abc import Awaitable, Callable, Mapping
from typing import Any

try:
    from httpx2 import RequestNotRead
except ModuleNotFoundError as exc:
    if exc.name != "httpx2":
        raise
    # Keep the pure helper-test lane runnable without the live SDK closure installed.
    # The live conformance script imports httpx2 before importing this module, so its
    # real exception class is always used for request hooks.
    class RequestNotRead(Exception):
        pass

MODERN_PROTOCOL_VERSION = "2026-07-28"
DEFAULT_SDK_INPUT_REQUIRED_MAX_ROUNDS = 10
RELAY_LEG_CEILING_SECONDS = 9.5
MINIMUM_LOGICAL_SECONDS = 10.0
RELAY_DROP_STATUSES = frozenset({502, 503, 504})
# One name for the capacity-recovery callable in the shared hub config: the loader
# writes it and the MRTR proof reads it through this constant, so a key typo is a
# NameError in the fast lane instead of silently disabled recovery at hub time.
CAPACITY_RECOVERY_CONFIG_KEY = "reset_app_runtime_stats"


def mrtr_action_count(environ: Mapping[str, str] | None = None) -> int:
    """Select a bounded real mutation workload without changing the proof's assertions."""
    settings = os.environ if environ is None else environ
    configured = settings.get("E2E_MRTR_ACTION_COUNT", "6")
    if not isinstance(configured, str) or re.fullmatch(r"[0-9]+", configured) is None:
        raise ValueError("E2E_MRTR_ACTION_COUNT must be an integer from 6 through 120")
    count = int(configured)
    if not 6 <= count <= 120:
        raise ValueError("E2E_MRTR_ACTION_COUNT must be an integer from 6 through 120")
    return count


def lane_mrtr_changes(
    prefix: str, temperature_id: str, environ: Mapping[str, str] | None = None,
) -> tuple[list[dict[str, Any]], list[str]]:
    """The MRTR proof batch for this lane: the configured 100-change batch when
    E2E_MRTR_ACTION_COUNT is set (the ephemeral lanes size it for their hubs), otherwise
    20 logs and 10 conditions with no Wait rows, which a physical hub finishes within a
    client's default 10 continuation rounds while still running past 10 seconds."""
    settings = os.environ if environ is None else environ
    if settings.get("E2E_MRTR_ACTION_COUNT"):
        return native_mrtr_changes(prefix, temperature_id, environ)
    return native_mrtr_changes(prefix, temperature_id, {"E2E_MRTR_ACTION_COUNT": "20"}, total=30, max_waits=0)


def native_mrtr_changes(
    prefix: str, temperature_id: str, environ: Mapping[str, str] | None = None, total: int = 100,
    max_waits: int = 40,
) -> tuple[list[dict[str, Any]], list[str]]:
    """Build a native mutation batch of `total` changes; every condition and log persists real work."""
    if not isinstance(temperature_id, str) or re.fullmatch(r"[0-9]+", temperature_id) is None:
        raise ValueError("The temperature fixture ID must be decimal")
    if not isinstance(total, int) or not 10 <= total <= 100:
        raise ValueError("A native MRTR batch has 10 through 100 changes")
    count = mrtr_action_count(environ)
    if count > total - 1:
        raise ValueError(f"Native MRTR proof supports at most {total - 1} log actions in its {total}-change batch")
    wait_count = max(0, min(max_waits, total - 1 - count))
    # Keep the lighter default; fewer wait rows carry more real compilation work each.
    events_per_wait = 4 if wait_count == 40 else 8
    condition_count = total - count - wait_count
    messages = [f"{prefix} {index}" for index in range(1, count + 1)]
    conditions = [{"part": "condition", "value": {"capability": "Temperature", "fields": [
        {"name": "rDev_#", "type": "capability.temperatureMeasurement", "value": [temperature_id]},
        {"name": "RelrDev_#", "type": "enum", "value": ">"},
        {"name": "state_#", "type": "decimal", "value": 60 + index},
    ]}} for index in range(condition_count)]
    actions = [{"part": "action", "value": {"type": "messageActs", "subtype": "getLogMsg", "fields": [
        {"name": "logmsg.#", "type": "textarea", "value": message},
    ]}} for message in messages]
    waits = [{"part": "action", "value": {"type": "delayActs", "subtype": "getWaitEvents", "fields": [],
        "events": [{"capability": "Temperature", "fields": [
            {"name": "tDev#", "type": "capability.temperatureMeasurement", "value": [temperature_id]},
            {"name": "ReltDev#", "type": "enum", "value": ">"},
            {"name": "tstate#", "type": "decimal", "value": 1000 + index * events_per_wait + event},
        ]} for event in range(events_per_wait)]}} for index in range(wait_count)]
    return [*conditions, *waits, *actions], messages


def write_cap_variable_count(environ: Mapping[str, str] | None = None) -> int:
    """Select a bounded real bulk-create workload for the concurrent write proof."""
    settings = os.environ if environ is None else environ
    # 16 creates hold the slot for 3.5-5 s on a physical hub behind the cloud relay, long enough for
    # the interval probes to land inside it. 48 ran past the relay's ~10 s response window, so the
    # holder's own response was lost to a 504.
    configured = settings.get("E2E_WRITE_CAP_VARIABLE_COUNT", "16")
    if not isinstance(configured, str) or re.fullmatch(r"[0-9]+", configured) is None:
        raise ValueError("E2E_WRITE_CAP_VARIABLE_COUNT must be an integer from 4 through 120")
    count = int(configured)
    if not 4 <= count <= 120:
        raise ValueError("E2E_WRITE_CAP_VARIABLE_COUNT must be an integer from 4 through 120")
    return count


def write_cap_variable_items(prefix: str, environ: Mapping[str, str] | None = None) -> list[dict[str, str]]:
    return [{"name": f"{prefix}_{index}", "type": "String", "value": "held"}
            for index in range(write_cap_variable_count(environ))]


def write_cap_holder_retry_blocker(payload: Any, inventory: Any, names: list[str]) -> str | None:
    """Return why a refused holder may not be retried, or None when its fixture is verifiably absent."""
    if not isinstance(payload, dict) or payload.get("status") != "too_many_writes_in_flight":
        return "holder was not refused by the write cap"
    if not isinstance(inventory, dict):
        return "variable inventory is not an object"
    if inventory.get("success") is False:
        return "variable inventory reported success:false"
    rows = inventory.get("hubVariables")
    if not isinstance(rows, list):
        return "variable inventory has no hubVariables list"
    if inventory.get("nextCursor"):
        return "variable inventory is paginated (nextCursor present)"
    if not all(isinstance(row, dict) and isinstance(row.get("name"), str) for row in rows):
        return "variable inventory has rows without a name"
    if not names:
        return "no holder fixture names to check"
    if not set(names).isdisjoint(row["name"] for row in rows):
        return "holder fixtures are present on the hub"
    return None


def build_capacity_recovery(e2e_test_module: Any, client: Any) -> Callable[[str], bool]:
    """Build the platform-limiter recovery callable from the e2e suite's machinery.

    Lives here (importable without the SDK closure) so the fast-lane unit tests can
    exercise the real construction path: TestRunner construction is plain attribute
    assignment with no hub I/O, and _reset_app_runtime_stats declines deterministically
    when WATCHDOG_URL is unset.
    """
    return e2e_test_module.TestRunner(client)._reset_app_runtime_stats


def extract_bps_acknowledgment_key(guide: Any) -> str:
    """Extract only the key published on a guide section's canonical key line."""
    assert isinstance(guide, str), "guide section content is not text"
    match = re.search(
        r"^Acknowledgment key:\s*(I-HAVE-READ-THE-GUIDE-[A-Za-z0-9_-]+)\s*$",
        guide,
        flags=re.MULTILINE,
    )
    assert match, "guide section did not publish an acknowledgment key"
    return match.group(1)


def _indexed_settings(settings: dict[str, Any], prefix: str) -> dict[int, Any]:
    pattern = re.compile(rf"^{re.escape(prefix)}(\d+)$")
    indexed = {}
    for key, value in settings.items():
        match = pattern.fullmatch(str(key))
        if match:
            indexed[int(match.group(1))] = value
    return indexed


def _assert_typed_value(saved: dict[str, Any], field_type: str, value: Any, label: str) -> None:
    """Compare one typed native setting with the value a change requested."""
    if field_type.startswith("capability."):
        assert sorted(map(str, saved.get("deviceIds") or [])) == sorted(map(str, value)), f"{label} device differs"
    elif field_type == "decimal":
        assert float(saved["value"]) == float(value), f"{label} threshold differs"
    else:
        assert saved["value"] == value, f"{label} selector differs"


def assert_exact_native_conditions(config: Any, document: Any, changes: list[dict[str, Any]]) -> None:
    """Check independent persisted state for every condition, including replay duplicates."""
    settings = config.get("settings")
    assert isinstance(settings, dict), "Condition verification requires raw persisted settings"
    expected = [row["value"] for row in changes if row["part"] == "condition"]
    columns = {prefix: _indexed_settings(settings, prefix)
               for prefix in ("rCapab_", "rDev_", "RelrDev_", "state_")}
    indices = set(columns["rCapab_"])
    assert len(indices) == len(expected), "Persisted condition count differs from the requested batch"
    assert all(set(column) == indices for column in columns.values()), "Condition field indices differ"
    conditions = document.get("conditions")
    assert isinstance(conditions, dict), "Independent document read returned no conditions map"
    assert {str(index) for index in indices} == set(map(str, conditions)), "Condition document IDs differ"
    typed_rows = document.get("settings")
    assert isinstance(typed_rows, list), "Condition verification requires typed native settings"
    typed = {row["name"]: row for row in typed_rows}
    assert len(typed) == len(typed_rows), "Typed condition setting names repeat"
    for index, requested in zip(sorted(indices), expected, strict=True):
        fields = {row["name"]: row["value"] for row in requested["fields"]}
        assert columns["rCapab_"][index] == requested["capability"], "Condition capability differs"
        actual_devices = columns["rDev_"][index]
        assert isinstance(actual_devices, dict), "Persisted condition device selector is not a native map"
        assert sorted(map(str, actual_devices)) == sorted(fields["rDev_#"]), "Condition device selection differs"
        for field in [{"name": "rCapab_#", "type": "enum", "value": requested["capability"]}, *requested["fields"]]:
            saved = typed.get(field["name"].replace("#", str(index)))
            assert saved is not None and saved["type"] == field["type"], "Condition input type differs"
            _assert_typed_value(saved, field["type"], field["value"], "Typed condition")
        assert columns["RelrDev_"][index] == fields["RelrDev_#"], "Condition comparator differs"
        assert float(columns["state_"][index]) == float(fields["state_#"]), "Condition threshold/order differs"


def assert_exact_native_actions(config: Any, document: Any, changes: list[dict[str, Any]], messages: list[str]) -> None:
    """Verify compiled action order and each independently persisted typed wait input."""
    settings = config["settings"]
    rows = document.get("actions")
    expected = [row["value"] for row in changes if row["part"] == "action"]
    assert isinstance(rows, list) and len(rows) == len(expected), "Persisted action count differs"
    action_ids = [str(row["id"]) for row in rows]
    assert len(set(action_ids)) == len(action_ids), "Persisted action IDs repeat"
    types = _indexed_settings(settings, "actType.")
    subtypes = _indexed_settings(settings, "actSubType.")
    assert set(map(str, types)) == set(action_ids) == set(map(str, subtypes)), "Action setting IDs differ"
    typed_rows = document.get("settings")
    assert isinstance(typed_rows, list), "Typed native settings are required"
    typed = {row["name"]: row for row in typed_rows}
    assert len(typed) == len(typed_rows), "Typed setting names repeat"
    event_ids, log_ids = [], []
    for row, requested in zip(rows, expected, strict=True):
        action_id = str(row["id"])
        assert types[int(action_id)] == requested["type"], "Action category/order differs"
        assert subtypes[int(action_id)] == requested["subtype"], "Action subtype/order differs"
        assert row["value"]["method"] == requested["subtype"], "Compiled action method differs"
        if requested["subtype"] == "getLogMsg":
            log_ids.append(int(action_id))
            continue
        wait_ids = [str(value) for value in row["value"].get("wait", [])]
        assert len(wait_ids) == len(requested["events"]), "Wait event count differs"
        event_ids.extend(wait_ids)
        for event_id, event in zip(wait_ids, requested["events"], strict=True):
            fields = [{"name": "tCapab#", "type": "enum", "value": event["capability"]}, *event["fields"]]
            for field in fields:
                name = field["name"].replace("#", "-" + event_id)
                saved = typed.get(name)
                assert saved is not None and saved["type"] == field["type"], "Wait input type differs"
                value = field["value"]
                _assert_typed_value(saved, field["type"], value, "Wait")
                if field["type"].startswith("capability."):
                    assert isinstance(settings.get(name), dict) and sorted(map(str, settings[name])) == sorted(value), "Raw wait device differs"
                elif field["type"] == "decimal":
                    assert float(value) == float(settings[name]), "Raw wait threshold/order differs"
                else:
                    assert value == settings[name], "Raw wait selector/comparator differs"
    assert len(event_ids) == len(set(event_ids)), "Wait event IDs repeat across actions"
    for prefix in ("tCapab-", "tDev-", "ReltDev-", "tstate-"):
        assert set(map(str, _indexed_settings(settings, prefix))) == set(event_ids), "Orphan or missing wait settings"
    logs = _indexed_settings(settings, "logmsg.")
    assert set(logs) == set(log_ids), "Unexpected or missing log rows"
    actual = [logs[index] for index in log_ids]
    assert actual == messages and len(set(actual)) == len(messages), "Persisted log messages differ or repeat"


async def read_app_inventory(
    fetch: Callable[[str, str], Awaitable[dict[str, Any]]], scope: str,
) -> list[dict[str, Any]]:
    """Every row of one hub_list_apps scope, all pages."""
    cursor, seen, rows = "", set(), []
    while True:
        result = await fetch(scope, cursor)
        assert isinstance(result, dict) and result.get("success") is not False, result
        page = result.get("apps")
        assert isinstance(page, list), "App inventory returned no app list"
        rows.extend(page)
        following = result.get("nextCursor")
        if following is None:
            return rows
        assert isinstance(following, str) and following and following != cursor and following not in seen, "App inventory cursor repeated or invalid"
        seen.add(following)
        cursor = following


async def discover_rule_machine_parent(
    fetch: Callable[[str, str], Awaitable[dict[str, Any]]],
) -> int:
    """Identify the built-in parent by app type, independently of label or child count."""
    inventories = {scope: await read_app_inventory(fetch, scope) for scope in ("types", "instances")}
    types = [row for row in inventories["types"] if row.get("system") is True and row.get("name") == "Rule Machine"]
    assert len(types) == 1, f"Expected one built-in Rule Machine app type: {types}"
    type_id = str(types[0].get("id", ""))
    assert type_id.isdecimal(), "Rule Machine app type ID is not decimal"
    parents = [row for row in inventories["instances"] if str(row.get("appTypeId")) == type_id and row.get("parentId") is None]
    assert len(parents) == 1, f"Expected one Rule Machine parent: {parents}"
    parent_id = str(parents[0].get("id", ""))
    assert parent_id.isdecimal(), "Rule Machine parent ID is not decimal"
    return int(parent_id)


async def read_native_document_sections(
    fetch: Callable[[str, str, int], Awaitable[dict[str, Any]]],
) -> dict[str, Any]:
    """Assemble independent bounded reads without accepting a torn or incomplete section."""
    document = {}
    for section in ("conditions", "actions", "settings"):
        merged = {} if section == "conditions" else []
        seen, offset, total, revision = set(), 0, None, None
        last_identity = None
        cursor, seen_cursors = "", set()
        while True:
            result = await fetch(section, cursor, 100)
            assert isinstance(result, dict), "Native section page is not an object"
            page = result.get("page")
            assert isinstance(page, dict), "Native section page metadata is missing"
            assert type(page.get("offset")) is int and page["offset"] == offset, "Native page offset differs"
            assert type(page.get("limit")) is int and page["limit"] == 100, "Native page limit differs"
            page_total = page.get("total")
            assert type(page_total) is int and page_total >= 0, "Native page total is invalid"
            page_revision = page.get("revision")
            assert isinstance(page_revision, str) and page_revision, "Native page revision is missing"
            if total is None:
                total, revision = page_total, page_revision
            assert page_total == total and page_revision == revision, "Native section changed between pages"
            rows = result.get(section)
            if section == "conditions":
                assert isinstance(rows, dict), "Native conditions page is not a map"
                identities = list(map(str, rows))
            else:
                assert isinstance(rows, list) and all(isinstance(row, dict) for row in rows), "Native page rows are invalid"
                key = "id" if section == "actions" else "name"
                assert all(key in row and row[key] is not None for row in rows), "Native page row identity is missing"
                identities = [str(row[key]) for row in rows]
            assert all(identities) and len(set(identities)) == len(identities), "Native page contains duplicate row identities"
            assert not seen.intersection(identities), "Native row identity repeats across pages"
            seen.update(identities)
            if section != "actions" and identities:
                assert identities == sorted(identities), "Native section page order differs"
                assert last_identity is None or last_identity < identities[0], "Native section page order regressed"
                last_identity = identities[-1]
            assert len(rows) <= 100 and offset + len(rows) <= total, "Native page exceeds declared bounds"
            if section == "conditions":
                merged.update(rows)
            else:
                merged.extend(rows)
            assert "nextCursor" in result, "Native page continuation metadata is missing"
            following = result["nextCursor"]
            if following is None:
                assert offset + len(rows) == total, "Native section ended before its declared total"
                break
            assert isinstance(following, str) and following, "Native continuation cursor is invalid"
            assert following != cursor and following not in seen_cursors, "Native continuation cursor repeats"
            assert rows and offset + len(rows) < total, "Native page cursor advances without remaining rows"
            seen_cursors.add(following)
            cursor = following
            offset += len(rows)
        assert len(merged) == total, "Native section row count differs from its declared total"
        document[section] = merged
    return document


async def find_exact_fixture_id_with_settle(
    list_rules: Callable[[], Awaitable[list[dict[str, Any]]]],
    fixture_name: str,
    *,
    attempts: int = 6,
    delay_seconds: float = 2.0,
    sleep: Callable[[float], Awaitable[None]],
) -> str | None:
    """Boundedly settle a lost create and adopt at most one exact-name rule."""
    assert attempts >= 1, "cleanup lookup attempts must be positive"
    for attempt in range(attempts):
        try:
            rules = await list_rules()
        except Exception:
            if attempt == attempts - 1:
                raise
        else:
            assert isinstance(rules, list), "fixture cleanup rule listing is not a list"
            matches = [
                rule for rule in rules
                if isinstance(rule, dict)
                and (rule.get("name") == fixture_name or rule.get("label") == fixture_name)
            ]
            assert len(matches) <= 1, (
                f"refusing ambiguous cleanup: {len(matches)} rules exactly match "
                f"{fixture_name!r}"
            )
            if matches:
                target_id = str(matches[0].get("id") or matches[0].get("appId") or "")
                assert target_id, (
                    f"exact cleanup match for {fixture_name!r} has no id/appId"
                )
                return target_id
        if attempt < attempts - 1:
            await sleep(delay_seconds)
    return None


_LIMITER_EVIDENCE = re.compile(r"excessive hub load|load limiter|\b50[234]\b", re.IGNORECASE)


# What the pinned SDK raises for any non-2xx answer without a JSON-RPC body; it drops the status.
_SDK_HTTP_ERROR = "Server returned an error response"


def with_relay_drops(detail: str, legs: list[dict[str, Any]]) -> str:
    """Add the relay drops behind the SDK's status-free HTTP error to a failure's detail.

    Left alone when the failure is anything else, or when the server itself answered an error,
    so neither is mistaken for a relay drop."""
    errors = [leg for leg in legs if (leg.get("status") or 0) >= 400]
    if _SDK_HTTP_ERROR not in detail or not errors or any(leg["status"] not in RELAY_DROP_STATUSES for leg in errors):
        return detail
    return f"{detail} [{', '.join(describe_leg(leg) for leg in errors)}]"


def describe_leg(leg: Mapping[str, Any]) -> str:
    """One request as 'HTTP 504 on gateway/tool (10.1s)'."""
    name = "/".join(part for part in (leg.get("mcp_name") or leg.get("mcp_method"), leg.get("tool")) if part)
    return f"HTTP {leg.get('status')} on {name} ({leg.get('duration') or 0:.1f}s)"


def failure_shows_limiter(detail: str | None) -> bool:
    """Whether a failure carries evidence of the hub's per-app load limiter: its refusal text,
    or relay 502/503/504s. Any other failure (a round limit, a wrong result) is not one."""
    return bool(detail) and _LIMITER_EVIDENCE.search(detail) is not None


async def wait_for_running_writes(
    read_recent_writes: Callable[[], Awaitable[list[dict[str, Any]]]],
    tool: str,
    sleep: Callable[[float], Awaitable[None]],
    timeout_s: float = 180.0,
    interval_s: float = 3.0,
) -> bool:
    """Wait until no recentWrites row for `tool` is still running on the hub, so a cleanup does
    not delete a fixture under a write that is still applying. True once settled."""
    waited = 0.0
    while True:
        rows = await read_recent_writes()
        if not any(row.get("tool") == tool and row.get("status") in ("running", "paused_resuming") for row in rows):
            return True
        if waited >= timeout_s:
            return False
        await sleep(interval_s)
        waited += interval_s


async def delete_confirming_lost_reply(
    delete: Callable[[], Awaitable[None]],
    trace: RequestTrace,
    gateway: str,
    app_id: str,
    read_recent_writes: Callable[[], Awaitable[list[dict[str, Any]]]],
    read_instances: Callable[[], Awaitable[list[dict[str, Any]]]],
    sleep: Callable[[float], Awaitable[None]],
) -> bool:
    """Delete an app; when the relay dropped the reply, let the hub's app list decide.

    True when the reply was lost and the app is gone. Its relay errors are then marked, so the
    served contract reports them instead of failing. A delete the server answered with a failure
    raises its own error. One that is not confirmed raises an AssertionError, which the proof's
    capacity retry does not cover: a retry on a fresh fixture would hide the rule left behind.
    """
    since = trace.mark()
    try:
        await delete()
        return False
    except Exception as error:
        lost = [leg for leg in trace.legs[since:]
                if leg.get("mcp_name") == gateway and leg.get("status") in RELAY_DROP_STATUSES]
        if not lost:
            raise
        try:
            settled = await wait_for_running_writes(read_recent_writes, "hub_delete_native_app", sleep)
            rows = await read_instances()
        except Exception as read_error:
            raise AssertionError("the delete's reply was lost and the hub could not be read to confirm it") from read_error
        # The server itself is an installed app, so an empty list is a failed read.
        if not settled or not rows:
            raise AssertionError("the delete's reply was lost and the hub did not confirm it") from error
        if any(str(row.get("id")) == str(app_id) for row in rows):
            raise AssertionError("the delete's reply was lost and the app is still on the hub") from error
        for leg in lost:
            leg["confirmed_lost_reply"] = True
        return True


async def cleanup_preserving_primary(
    cleanup: Callable[[], Awaitable[None]],
    primary_error: BaseException | None,
) -> Exception | None:
    """Run strict cleanup without replacing an already-propagating failure."""
    try:
        await cleanup()
    except Exception as cleanup_error:
        if primary_error is None:
            raise
        return cleanup_error
    return None


class RequestTrace:
    """Observe request timing and MCP routing headers without retaining secrets."""

    TRACE_ID_EXTENSION = "hubitat_mrtr_trace_id"

    def __init__(self, clock: Callable[[], float] = time.monotonic) -> None:
        self._clock = clock
        self._next_trace_id = 1
        self._pending: dict[int, int] = {}
        self.legs: list[dict[str, Any]] = []
        self.capacity_recovery_boundary = 0

    @staticmethod
    def _fields(request: Any) -> dict[str, Any]:
        has_request_state: bool | None = False
        tool = None
        if request.headers.get("mcp-method") == "tools/call":
            has_request_state = None
            try:
                content = request.content
            except RequestNotRead:
                content = None
            if content is not None:
                try:
                    body = json.loads(content)
                except (AttributeError, TypeError, ValueError):
                    body = None
                if isinstance(body, dict):
                    params = body.get("params")
                    has_request_state = (
                        isinstance(params, dict)
                        and isinstance(params.get("requestState"), str)
                        and bool(params["requestState"])
                    )
                    arguments = params.get("arguments") if isinstance(params, dict) else None
                    called = arguments.get("tool") if isinstance(arguments, dict) else None
                    # Only a tool name is kept; no other argument is.
                    if isinstance(called, str) and re.fullmatch(r"hub_[a-z0-9_]+", called):
                        tool = called
        return {
            "method": request.method,
            "mcp_protocol_version": request.headers.get("mcp-protocol-version"),
            "mcp_method": request.headers.get("mcp-method"),
            "mcp_name": request.headers.get("mcp-name"),
            "tool": tool,
            "has_request_state": has_request_state,
        }

    async def record_request(self, request: Any) -> None:
        leg = {**self._fields(request), "status": None, "started": self._clock(),
               "ended": None, "duration": None}
        trace_id = self._next_trace_id
        self._next_trace_id += 1
        request.extensions[self.TRACE_ID_EXTENSION] = trace_id
        self._pending[trace_id] = len(self.legs)
        self.legs.append(leg)

    async def record_response(self, response: Any) -> None:
        trace_id = response.request.extensions.get(self.TRACE_ID_EXTENSION)
        index = self._pending.pop(trace_id, None)
        if index is None:
            raise AssertionError(
                "observer defect: a response arrived for an unrecorded request leg"
            )
        ended = self._clock()
        leg = self.legs[index]
        leg["status"] = int(response.status_code)
        leg["ended"] = ended
        leg["duration"] = ended - leg["started"]

    def mark(self) -> int:
        return len(self.legs)

    def mark_capacity_recovery(self) -> int:
        """Record that a platform-capacity recovery (runtime-statistics reset) happened here.

        Legs before this boundary may honestly carry relay 504s or unanswered
        requests caused by the hub's per-app load limiter; the served-status
        contract restarts at the boundary while the header contract stays global.
        Counted in POST-space because consumers index into posts(), which filters
        non-POST legs out.
        """
        self.capacity_recovery_boundary = sum(
            1 for leg in self.legs if leg["method"] == "POST"
        )
        return self.capacity_recovery_boundary

    def tool_call_legs(self, since: int, name: str) -> list[dict[str, Any]]:
        return [dict(leg) for leg in self.legs[since:]
                if leg["method"] == "POST"
                and leg["mcp_method"] == "tools/call"
                and leg["mcp_name"] == name]

    def posts(self) -> list[dict[str, Any]]:
        return [dict(leg) for leg in self.legs if leg["method"] == "POST"]


def summarize_modern_posts(
    posts: list[dict[str, Any]], *, served_since: int = 0,
) -> dict[str, Any]:
    """Validate that every observed SDK POST stayed on the modern HTTP path.

    The header contract (protocol version + mirrored Mcp-* headers) is a client-side
    fact and always holds for EVERY post. The served contract (answered with 2xx) is
    hub-capacity-sensitive: `served_since` (a RequestTrace capacity-recovery boundary)
    excuses legs before a successful platform-limiter reset, whose 504s/aborts are a
    capacity event, not a protocol verdict. A delete whose reply the relay dropped is
    excused once the hub confirmed it. Excused non-2xx legs are still counted
    and returned so the caller can report them loudly.
    """
    assert posts, "the observer recorded no SDK POST"
    wrong_versions = [post for post in posts
                      if post.get("mcp_protocol_version") != MODERN_PROTOCOL_VERSION]
    assert not wrong_versions, (
        f"every SDK POST must use {MODERN_PROTOCOL_VERSION}; saw "
        f"{sorted({post.get('mcp_protocol_version') for post in wrong_versions}, key=str)}"
    )
    missing_methods = [post for post in posts if not post.get("mcp_method")]
    assert not missing_methods, (
        f"every modern SDK POST must carry Mcp-Method; missing on {len(missing_methods)} leg(s)"
    )
    missing_names = [post for post in posts
                     if post.get("mcp_method") in {"tools/call", "resources/read"}
                     and not post.get("mcp_name")]
    assert not missing_names, (
        "modern tools/call and resources/read POSTs must carry Mcp-Name; "
        f"missing on {len(missing_names)} leg(s)"
    )
    assert 0 <= served_since <= len(posts), (
        f"served_since must index into the recorded posts; saw {served_since} of {len(posts)}"
    )
    served = [post for post in posts[served_since:] if not post.get("confirmed_lost_reply")]
    lost_replies = [post["status"] for post in posts[served_since:] if post.get("confirmed_lost_reply")]
    assert served, "no SDK POST was observed after the capacity-recovery boundary"
    answered = [post for post in served if post.get("status") is not None]
    assert len(answered) == len(served), (
        f"{len(served)} modern POST(s) went out but only {len(answered)} came back"
    )
    statuses = sorted({post["status"] for post in answered})
    rejected = [status for status in statuses
                if not isinstance(status, int) or status not in {200, 202}]
    calls = ", ".join(describe_leg(post) for post in answered if post["status"] in rejected)
    assert not rejected, f"the server did not serve every modern SDK POST: {calls}"
    excused = sorted({post.get("status") for post in posts[:served_since]
                      if not isinstance(post.get("status"), int)
                      or post.get("status") not in {200, 202}}, key=str)
    return {"posts": len(posts), "statuses": statuses, "capacity_excused": excused,
            "lost_replies": lost_replies}


def summarize_mrtr_proof(
    legs: list[dict[str, Any]], logical_elapsed: float,
) -> dict[str, int | float]:
    """Validate and summarize one automatic high-level SDK MRTR call."""
    assert len(legs) >= 3, (
        f"one logical call needs at least 3 HTTP legs to prove multiple continuations; saw {len(legs)}"
    )
    assert logical_elapsed > MINIMUM_LOGICAL_SECONDS, (
        f"logical call must exceed 10 seconds; saw {logical_elapsed:.3f}s"
    )
    # key=str on both: an absent header and an unanswered leg both land as None, so the
    # set mixes None with str/int and a bare sorted() would TypeError while building the
    # message instead of reporting the contract failure.
    wrong_versions = sorted({leg["mcp_protocol_version"] for leg in legs
                             if leg["mcp_protocol_version"] != MODERN_PROTOCOL_VERSION}, key=str)
    assert not wrong_versions, (
        f"every tools/call leg must use {MODERN_PROTOCOL_VERSION}; saw {wrong_versions}"
    )
    # A leg the cloud relay dropped (502/503/504) is not a conformance failure: the SDK
    # replays it and the logical call completes, which is what MRTR exists to absorb. Its
    # duration is the relay's timeout, not the server's, so it cannot be measured against a
    # ceiling that exists to prove the server answers BEFORE the relay gives up. Anything
    # else non-2xx still fails: the client cannot safely replay it.
    gateway_drop = {502, 503, 504}
    bad_statuses = sorted({leg["status"] for leg in legs
                           if not isinstance(leg["status"], int)
                           or not (200 <= leg["status"] < 300
                                   or leg["status"] in gateway_drop)}, key=str)
    assert not bad_statuses, (
        f"every tools/call leg must return 2xx, or a replayable gateway drop; saw {bad_statuses}"
    )
    durations = [leg["duration"] for leg in legs]
    assert all(isinstance(duration, int | float) for duration in durations), (
        "every tools/call leg must have a completed response timing"
    )
    answered = [leg for leg in legs if leg["status"] not in gateway_drop]
    dropped = [leg["status"] for leg in legs if leg["status"] in gateway_drop]
    assert answered, "every tools/call leg was dropped by the relay; none reached the server"
    max_duration = max(leg["duration"] for leg in answered)
    assert max_duration < RELAY_LEG_CEILING_SECONDS, (
        f"one tools/call leg reached the {RELAY_LEG_CEILING_SECONDS:.1f}s relay ceiling guard: "
        f"{max_duration:.3f}s"
    )
    # Absorbed, not ignored -- a server tripping the relay as a rule is a real regression the
    # narrowed ceiling above can no longer see.
    assert len(dropped) < len(answered), (
        "the SDK proof lost at least as many legs to the relay as the server answered: "
        f"dropped={dropped}, answered={len(answered)}"
    )
    state_flags = [leg.get("has_request_state") for leg in legs]
    assert state_flags[0] is False and all(flag is True for flag in state_flags[1:]), (
        "the measured call must begin without requestState and every automatic "
        f"continuation must carry it; saw {state_flags}"
    )
    return {
        "legs": len(legs),
        "continuation_rounds": len(legs) - 1,
        "logical_elapsed": logical_elapsed,
        "max_leg_elapsed": max_duration,
        "sdk_round_limit": DEFAULT_SDK_INPUT_REQUIRED_MAX_ROUNDS,
    }


def assert_mrtr_owner_rounds(server_rounds: Any, continuation_rounds: int) -> int:
    """Validate completed worker slices and return coordination-only rounds."""
    assert isinstance(server_rounds, int) and 1 <= server_rounds < continuation_rounds, (
        "MRTR owner slices must be positive and fewer than client "
        f"continuations: client={continuation_rounds}, server={server_rounds!r}"
    )
    return continuation_rounds - server_rounds
