"""Exercise the pinned SDK's retry/resume APIs without a hub or network socket.

The scripted HTTP peer establishes client behavior only. MrtrContinuationSpec
independently proves the real server retains ownership and rejects duplicate work.
"""

import json
from contextlib import asynccontextmanager
from importlib.metadata import version
from pathlib import Path

import anyio
import httpx2
import pytest
from mcp.client import Client
from mcp.client._input_required import InputRequiredRoundsExceededError
from mcp.client.streamable_http import streamable_http_client
from mcp_types import CallToolResult, InputRequiredResult

TOOL = "hub_set_rule"
ARGUMENTS = {"appId": 321, "confirm": True, "settings": {"description": "edit"}}
STATE = "opaque-state/+=="


class PendingPeer:
    """A fixed-binding, state-only peer; it performs no application mutations."""

    def __init__(self, pending_calls):
        self.pending_calls = pending_calls
        self.calls = []

    def handle(self, request):
        if request.method != "POST":
            return httpx2.Response(405)
        message = json.loads(request.content)
        if message["method"] == "tools/list":
            result = {
                "resultType": "complete", "ttlMs": 0, "cacheScope": "public",
                "tools": [{"name": TOOL, "inputSchema": {"type": "object"}}],
            }
        else:
            assert message["method"] == "tools/call"
            params = message["params"]
            assert params["name"] == TOOL
            assert params["arguments"] == ARGUMENTS
            assert request.headers["MCP-Protocol-Version"] == "2026-07-28"
            self.calls.append(params)
            if len(self.calls) > 1:
                assert params["requestState"] == STATE
            if len(self.calls) <= self.pending_calls:
                result = {"resultType": "input_required", "requestState": STATE}
            else:
                result = {
                    "resultType": "complete",
                    "content": [{"type": "text", "text": '{"success":true}'}],
                }
        return httpx2.Response(200, json={
            "jsonrpc": "2.0", "id": message["id"], "result": result,
        })


@asynccontextmanager
async def connected(peer, **options):
    # MockTransport handles every request; no resolver or socket can reach this URL.
    async with httpx2.AsyncClient(transport=httpx2.MockTransport(peer.handle)) as http:
        transport = streamable_http_client("https://mrtr.invalid/mcp", http_client=http)
        async with Client(transport, mode="2026-07-28", cache=None, **options) as client:
            yield client


def test_sdk_version_matches_the_conformance_pin():
    pin = next(line.removeprefix("mcp==") for line in
               Path(__file__).with_name("sdk-conformance-requirements.txt").read_text().splitlines()
               if line.startswith("mcp=="))
    assert version("mcp") == pin


def test_default_limit_exhausts_without_returning_the_request_state():
    async def scenario():
        peer = PendingPeer(pending_calls=100)
        async with connected(peer) as client:
            assert client.input_required_max_rounds == 10
            with pytest.raises(InputRequiredRoundsExceededError) as caught:
                await client.call_tool(TOOL, ARGUMENTS)
            assert caught.value.max_rounds == 10
            assert not hasattr(caught.value, "request_state")
            assert len(peer.calls) == 11  # initial call plus ten automatic retries
            assert "requestState" not in peer.calls[0]
            assert all(call["requestState"] == STATE for call in peer.calls[1:])

    anyio.run(scenario)


def test_configured_higher_limit_completes_the_same_long_exchange():
    async def scenario():
        peer = PendingPeer(pending_calls=12)
        async with connected(peer, input_required_max_rounds=20) as client:
            result = await client.call_tool(TOOL, ARGUMENTS)
            assert isinstance(result, CallToolResult)
            assert json.loads(result.content[0].text) == {"success": True}
            assert len(peer.calls) == 13

    anyio.run(scenario)


def test_captured_preflight_state_resumes_after_sdk_exhaustion():
    async def scenario():
        peer = PendingPeer(pending_calls=100)
        async with connected(peer) as client:
            first = await client.session.call_tool(TOOL, ARGUMENTS, allow_input_required=True)
            assert isinstance(first, InputRequiredResult)
            assert not first.input_requests
            saved_state = first.request_state
            assert saved_state == STATE
            with pytest.raises(InputRequiredRoundsExceededError):
                await client.call_tool(TOOL, ARGUMENTS, request_state=saved_state)
            assert len(peer.calls) == 12

            # The server can finish while the client is no longer polling.
            peer.pending_calls = len(peer.calls)
            resumed = await client.call_tool(TOOL, ARGUMENTS, request_state=saved_state)
            assert isinstance(resumed, CallToolResult)
            assert json.loads(resumed.content[0].text) == {"success": True}
            assert len(peer.calls) == 13
            assert all(call["requestState"] == saved_state for call in peer.calls[1:])

    anyio.run(scenario)


# The proof's fixture cleanup and the capacity retry's cleanup of a rule left behind, against a
# scripted hub: what is read and what is written, with no network and no waits.

class CleanupHub:
    """Answers the cleanup's reads and deletes; `apps` is the hub's installed-app ids."""

    def __init__(self, apps=(), running=(), rules=(), delete_fails=False):
        self.apps = {str(a) for a in apps}
        self.running = list(running)
        self.rules = list(rules)
        self.delete_fails = delete_fails
        self.deletes = []

    async def call_tool(self, name, arguments):
        from mcp_types import TextContent

        tool = arguments.get("tool", name)
        if tool == "hub_get_info":
            payload = {"recentWrites": [{"tool": t, "status": "running"} for t in self.running]}
        elif tool == "hub_list_apps":
            payload = {"apps": [{"id": a} for a in sorted(self.apps | {"1"})], "nextCursor": None}
        elif tool == "hub_list_rules":
            payload = {"rules": self.rules}
        elif tool == "hub_delete_native_app":
            self.deletes.append(arguments["args"]["appId"])
            if self.delete_fails:
                payload = {"success": False, "error": "busy"}
            else:
                self.apps.discard(str(arguments["args"]["appId"]))
                payload = {"success": True}
        else:
            raise AssertionError(f"unexpected call {name} {arguments}")
        return CallToolResult(content=[TextContent(type="text", text=json.dumps(payload))],
                              is_error=False, result_type="complete")


def _cleanup_scenario(monkeypatch):
    import sys
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import sdk_conformance_helpers
    import sdk_conformance_test

    async def no_wait(_seconds):
        return None
    monkeypatch.setattr(anyio, "sleep", no_wait)
    return sdk_conformance_test.ModernMrtrScenario({"safe_endpoint": "hub"},
                                                   sdk_conformance_helpers.RequestTrace())


def test_a_passing_proof_whose_cleanup_fails_records_the_rule_for_the_retry(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    hub = CleanupHub(apps=["42"], delete_fails=True)
    with pytest.raises(AssertionError, match="success=false"):
        anyio.run(scenario._finish_fixture, hub, "BAT_E2E_SDK_MRTR_x", "42", None, "key")
    assert scenario.leftover == ("BAT_E2E_SDK_MRTR_x", "42")


def test_a_lost_create_still_running_fails_its_cleanup_instead_of_passing(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    hub = CleanupHub(running=["hub_set_rule"])
    anyio.run(scenario._finish_fixture, hub, "BAT_E2E_SDK_MRTR_x", None, RuntimeError("lost"), "key")
    assert scenario.leftover == ("BAT_E2E_SDK_MRTR_x", None)
    assert hub.deletes == []


def test_a_lost_create_that_ended_without_a_rule_needs_no_cleanup(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    hub = CleanupHub()
    anyio.run(scenario._finish_fixture, hub, "BAT_E2E_SDK_MRTR_x", None, RuntimeError("lost"), "key")
    assert scenario.leftover is None
    assert hub.deletes == []


def test_the_retry_does_not_resend_a_delete_that_landed(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    scenario.leftover = ("BAT_E2E_SDK_MRTR_x", "42")
    hub = CleanupHub(apps=[])
    anyio.run(scenario._clean_leftover, hub, "key")
    assert hub.deletes == [] and scenario.leftover is None


def test_the_retry_deletes_a_rule_still_there_once(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    scenario.leftover = ("BAT_E2E_SDK_MRTR_x", "42")
    hub = CleanupHub(apps=["42"])
    anyio.run(scenario._clean_leftover, hub, "key")
    assert hub.deletes == ["42"] and scenario.leftover is None


def test_the_retry_waits_for_the_first_writes_before_reading(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    scenario.leftover = ("BAT_E2E_SDK_MRTR_x", "42")
    hub = CleanupHub(apps=["42"], running=["hub_delete_native_app"])
    with pytest.raises(AssertionError, match="still running"):
        anyio.run(scenario._clean_leftover, hub, "key")
    assert hub.deletes == []


def test_the_retry_finds_a_lost_create_by_name(monkeypatch):
    scenario = _cleanup_scenario(monkeypatch)
    scenario.leftover = ("BAT_E2E_SDK_MRTR_x", None)
    hub = CleanupHub(apps=["57"], rules=[{"id": 57, "name": "BAT_E2E_SDK_MRTR_x"}])
    anyio.run(scenario._clean_leftover, hub, "key")
    assert hub.deletes == ["57"] and scenario.leftover is None
