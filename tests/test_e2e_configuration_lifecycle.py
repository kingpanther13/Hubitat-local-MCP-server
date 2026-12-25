"""Exercise the matrix's real setup/finally path without a hub."""

import json
from copy import deepcopy
from types import SimpleNamespace

import e2e_test as et
import pytest


@pytest.mark.parametrize("show,status,failure", [
    (False, "", "body"), (True, None, "body"), (False, "switch", "body"),
    (True, "switch", "body"), (False, "", "setup-error"), (False, "", "setup-noop"),
    (False, "", "after-edit"), (False, "", "restore-confirmation"),
])
@pytest.mark.parametrize("path,authorized", [("standalone-sdk", True), ("standalone-bypass", False)])
def test_matrix_establishes_pane_values_and_restores_actual_baseline(show, status, failure, path, authorized):
    expected = {
        "probeBool": ("bool", False), "probeNumber": ("number", 3),
        "probeText": ("text", "original saved text"), "probeEnum": ("enum", "eco"),
        "probeMultiple": ("enum", ["red"]),
    }
    info = {
        "deviceId": "10", "fixtureVersion": 2, "deviceTypeId": 100, "parentAppId": None,
        "showOnHome": show, "defaultCurrentState": status, "enabled": True,
        "largeReadProbePresent": False, "roomName": None, "dataValues": {"configurationProbe": "original"},
        "maxEvents": 40, "maxStates": 30, "spammyThreshold": 300, "notes": "", "tags": [],
        "defaultIcon": "", "name": "Fixture", "label": "Fixture", "deviceNetworkId": "fixture-10",
        "retryEnabled": False, "controllerType": "", "groupId": None, "roomId": None, "zigbeeId": None,
    }
    original = deepcopy(info)
    stored = deepcopy(expected)
    writes, body_starts, files = [], [], []
    snapshot = {}

    def configuration():
        return {
            "preferenceRead": {"status": "complete"},
            "preferences": [{"name": name, "type": kind, "value": value, "valuePresent": True,
                             "valueStatus": "stored", "defaultValue": True, "range": "0..20",
                             "multiple": isinstance(value, list), "options": ["eco"]}
                            for name, (kind, value) in stored.items()],
            "editableFields": [{"name": key, "value": value, "writable": True} for key, value in info.items()]
                              + [{"name": "room", "value": info["roomName"], "writable": True}],
        }

    def call_tool(name, args=None):
        args = args or {}
        if "tool" in args:
            name, args = args["tool"], args.get("args", {})
        if name in ("hub_write_file", "hub_delete_file"):
            # The restore recipe the cleanup layer replays when the in-test finally never runs.
            assert args.get("confirm") is True and args.get("fileName") == f"e2e-configuration-baseline-{path}.json"
            if name == "hub_write_file":
                record = json.loads(args["content"])
                assert record["deviceId"] == "10" and record["label"] == "Fixture" and record["deviceTypeId"] == 100
                assert record["restore"]["label"] == "Fixture" and record["restore"]["room"] in (None, "")
                assert set(record["preferences"]) == set(expected)
            files.append((name, len(writes)))
            return {"success": True}
        assert name == "hub_get_device", name
        if args.get("mode") == "configuration":
            return configuration()
        if args.get("mode") == "details":
            if args["sections"] == ["attributes", "configuration"]:
                return {
                    "sectionRead": {section: {"status": "complete"} for section in args["sections"]},
                    "sections": {
                        "attributes": {"declaredAttributes": [
                            {"name": key, "value": json.dumps(value)} for key, value in snapshot.items()]},
                        "configuration": configuration(),
                    },
                }
            if args["sections"] == ["identity", "metadata"]:
                assert args["fields"] == ["roomId", "zigbeeId", "notes", "tags", "defaultIcon"]
                return {
                    "sectionRead": {section: {"status": "complete"} for section in args["sections"]},
                    "sections": {
                        "identity": {key: info[key] for key in ("roomId", "zigbeeId")},
                        "metadata": {key: info[key] for key in ("notes", "tags", "defaultIcon")},
                    },
                }
            assert args["sections"] == ["identity"] and args["fields"] == ["groupId", "controllerType"]
            return {
                "sectionRead": {"identity": {"status": "complete"}},
                "sections": {"identity": {key: info[key] for key in args["fields"]}},
            }
        return {"id": "10", "name": "Fixture", "label": "Fixture", "room": None,
                "capabilities": [], "commands": [], "attributes": [
                    {"name": key, "value": json.dumps(value)} for key, value in snapshot.items()]}

    def write_once(gateway, name, args, purpose):
        if name == "hub_call_device_command":
            assert args["command"] == "captureConfiguration"
            if failure in ("after-edit", "restore-confirmation") and info["dataValues"]["configurationProbe"] == "changed":
                # restore-confirmation deliberately shares this in-flight failure: the mode proves
                # that a restoration-confirmation failure is RECORDED while the initiating
                # exception keeps propagating (it is never replaced by the finally).
                raise RuntimeError("injected observation failure after grouped edit")
            nonce = args["parameters"][0]
            snapshot.update(nativeDeviceInfo={**deepcopy(info), "nonce": nonce}, nativeConfiguration={
                "deviceId": "10", "fixtureVersion": 2, "nonce": nonce,
                "settings": [{"name": k, "type": kind, "value": value} for k, (kind, value) in stored.items()],
                "inputValues": [{"name": k, "inputValue": value} for k, (_, value) in stored.items()],
                "runtimeMultiple": ["red"], "runtimeMultipleIsList": True,
            })
            return {"success": True}
        assert name == "hub_update_device", name
        patch = dict(args.get("fields", {}))
        preferences = args.get("preferences", {})
        writes.append({**deepcopy(patch), **({"preferences": deepcopy(preferences)} if preferences else {})})
        setup = set(patch) == {"showOnHome", "defaultCurrentState"}
        body = str(patch.get("notes", "")).startswith("Native persistence:")
        if body:
            body_starts.append((info["showOnHome"], info["defaultCurrentState"]))
        changed_data = {key for key, value in patch.get("dataValues", {}).items()
                        if info["dataValues"].get(key) != value}
        if not (setup and failure == "setup-noop"):
            for key, value in patch.items():
                info["roomName" if key == "room" else key] = deepcopy(value)
            for key, spec in preferences.items():
                stored[key] = (spec.get("type", stored[key][0]), None if spec.get("clear") else deepcopy(spec.get("value")))
        if setup and failure == "setup-error":
            raise RuntimeError("injected setup failure after mutation")
        if body and failure == "body":
            raise RuntimeError("injected matrix failure after mutation")
        changes = [{"property": k} for k in patch if k != "dataValues"] + [{"property": f"preference.{k}"} for k in preferences]
        if failure != "restore-confirmation" or body:
            changes.extend({"property": f"dataValue.{key}"} for key in changed_data)
        return {"success": True, "mrtr": {"continued": True}, "changes": changes}

    runner = et.TestRunner(SimpleNamespace(call_tool=call_tool, app_id="38"))
    runner._write_once = write_once
    message = {"body": "injected matrix failure", "setup-error": "injected setup failure",
               "setup-noop": "Native showOnHome", "after-edit": "injected observation failure",
               "restore-confirmation": "injected observation failure"}[failure]
    with pytest.raises((RuntimeError, AssertionError), match=message):
        runner._device_configuration_profile(
            {"path": path, "label": "Fixture", "authorized": authorized}, "10", "11",
            {"version": 2, "driver": "Primary", "replacementDriver": "Alternate", "nativeFields": {}},
            {"Primary": 100, "Alternate": 101}, expected, "Fixture room",
        )
    assert bool(runner._fixture_reset_failures) is (failure == "restore-confirmation")
    if failure == "restore-confirmation":
        # The initiating failure propagated (matched above); the confirmation failure was recorded
        # so the run fails on it, instead of replacing the exception that explains the run.
        assert any("Native data write was not confirmed" in entry for entry in runner._fixture_reset_failures), \
            runner._fixture_reset_failures
    # The recipe is written BEFORE the first mutating write and discarded only after a verified
    # in-test restoration; a failed restoration leaves it for the cleanup layer.
    assert files and files[0] == ("hub_write_file", 0), files
    assert (("hub_delete_file" in [f[0] for f in files]) is (not runner._fixture_reset_failures)), files
    reached_edit = failure in ("body", "after-edit", "restore-confirmation")
    assert body_starts == ([(True, "switch")] if reached_edit else [])
    assert len(writes) == (2 if (show, status) == (True, "switch") else 3 if reached_edit else 2)
    if reached_edit:
        assert writes[-2]["dataValues"] == {"configurationProbe": "changed"}
    assert writes[-1]["dataValues"] == {"configurationProbe": "original"}
    # Hubitat represents the None selection as either null or empty text.
    for key in ("defaultCurrentState", "roomName"):
        original[key] = original[key] or ""
        info[key] = info[key] or ""
    assert info == original
    assert stored == expected


@pytest.mark.parametrize("drift", ["none", "preferences", "fields", "both", "room", "data"])
def test_canonical_reconcile_patches_only_what_drifted(drift):
    """The pre-run/cleanup sweep brings a permanent fixture back to the manifest's canonical
    baseline without a recipe: one configuration read, a write only for what drifted, identity
    fields the manifest leaves null reported rather than guessed."""
    canonical = {
        "preferences": {"probeBool": {"type": "bool", "value": False}, "probeText": {"type": "text", "value": "original saved text"}},
        "fields": {"maxEvents": 40, "notes": "", "tags": [], "room": None, "enabled": True, "dashboardIds": []},
        "identity": ["name", "deviceNetworkId", "zigbeeId"],
        "dataValues": {"configurationProbe": "original"},
    }
    profile = {"path": "standalone-bypass", "label": "Fixture", "authorized": False,
               "canonical": {"name": None, "deviceNetworkId": "fixture-dni", "zigbeeId": None}}
    prefs = {"probeBool": True if drift in ("preferences", "both") else False, "probeText": "original saved text"}
    fields = {"maxEvents": 47 if drift in ("fields", "both") else 40, "notes": "", "tags": "",
              "room": "BAT_E2E_KEEP_Room" if drift == "room" else None,
              "enabled": True, "dashboardIds": [], "name": "Fixture_name", "deviceNetworkId": "fixture-dni", "zigbeeId": "0200",
              "dataValues": {"configurationProbe": "changed" if drift == "data" else "original", "other": "kept"}}
    writes, bypass = [], []

    def call_tool(name, args=None):
        args = args or {}
        if "tool" in args:
            name, args = args["tool"], args.get("args", {})
        if name == "hub_update_mcp_settings":
            bypass.append(args["settings"])
            return {"success": True, "updated": args["settings"]}
        if name == "hub_get_device":
            assert args == {"deviceId": "10", "mode": "configuration"}
            return {"preferences": [{"name": k, "value": v, "valuePresent": True} for k, v in prefs.items()],
                    "editableFields": [{"name": k, "value": v, "writable": True} for k, v in fields.items()]}
        assert name == "hub_update_device", name
        writes.append({**args.get("fields", {}), **{k: v for k, v in args.items() if k not in ("deviceId", "fields")}})
        return {"success": True}

    runner = et.TestRunner(SimpleNamespace(call_tool=call_tool, app_id="38"))
    runner._reconcile_canonical_configuration("pre-run", profile, "10", canonical)

    assert not runner._fixture_reset_failures
    if drift == "none":
        assert writes == [] and bypass == []
        return
    assert bypass == [{"bypassDeviceAllowlist": True}]
    if drift == "room":
        # A room clear is sent as the empty string (the tool rejects null); no empty preferences map.
        assert writes == [{"confirm": True, "room": ""}]
        return
    if drift == "data":
        # The owned data key is restored in the metadata step, preserving the other saved keys.
        assert writes == [{"dataValues": {"configurationProbe": "original", "other": "kept"}, "confirm": True}]
        return
    patched_prefs = [w["preferences"] for w in writes if "preferences" in w]
    patched_fields = {k for w in writes for k in w if k not in ("preferences", "confirm")}
    if drift in ("preferences", "both"):
        assert patched_prefs == [{"probeBool": {"type": "bool", "value": False}}]
    else:
        assert patched_prefs == []
    assert patched_fields == ({"maxEvents"} if drift in ("fields", "both") else set())
    # Identity: the supplied DNI already matches (no write); name/zigbeeId are null in the manifest
    # and must never be written.
    assert not any(k in w for w in writes for k in ("name", "zigbeeId", "deviceNetworkId"))


@pytest.mark.parametrize("suffix,stranded", [("_Changed", True), (" _BWTEST", True), (" Spare", False), ("_Other", False)])
def test_the_pre_run_pass_renames_only_a_stranded_fixture_back(suffix, stranded, monkeypatch):
    """The next run's pre-run pass undoes the two temporary names a test gives a permanent fixture,
    and leaves any other device whose label starts the same way alone."""
    label = "BAT_E2E_KEEP_Configuration_StandaloneBypass"
    renames = []

    def call_tool(name, args=None):
        args = args or {}
        if name == "hub_list_devices":
            return {"devices": [{"id": "10", "label": label + suffix},
                                {"id": "11", "label": "BAT_E2E_KEEP_Configuration_StandaloneSDK"}]}
        assert (name, args.get("tool")) == ("hub_manage_devices", "hub_update_device"), (name, args)
        renames.append(args["args"])
        return {"success": True}

    runner = et.TestRunner(SimpleNamespace(call_tool=call_tool, app_id="38"))
    monkeypatch.setattr(runner, "_list_all_file_names", lambda prefix: ([], True))
    monkeypatch.setattr(runner, "_set_device_bypass", lambda value: {"success": True})
    reconciled = []
    monkeypatch.setattr(runner, "_reconcile_canonical_configuration",
                        lambda stage, profile, device_id, canonical: reconciled.append(device_id))
    runner._restore_permanent_configuration_fixtures("pre-run")

    assert renames == ([{"deviceId": "10", "fields": {"label": label}}] if stranded else [])
    assert ("10" in reconciled) is stranded and not runner._fixture_reset_failures


@pytest.mark.parametrize("rows,expected", [
    ([{"id": "512", "name": et.CONFIGURATION_DASHBOARD, "type": "legacy"}], [512]),
    ([{"id": "7", "name": et.CONFIGURATION_DASHBOARD, "type": "easy"}], [36461]),
    ([{"id": "8", "name": "Other", "type": "legacy"}], [36461]),
    ([], [36461]),
])
def test_configuration_dashboard_resolves_by_name_before_manifest_fallback(rows, expected):
    calls = []

    def call_tool(name, args=None):
        calls.append((name, args))
        return {"dashboards": rows, "count": len(rows)}

    runner = et.TestRunner(SimpleNamespace(call_tool_result=call_tool, app_id="38"))
    assert runner._configuration_dashboard_ids([36461]) == expected
    assert calls == [("hub_read_dashboards", {"tool": "hub_list_dashboards", "args": {}})]


@pytest.mark.parametrize("listed,message", [
    ({"success": False, "error": "Could not list dashboards"}, "Dashboard list is unreadable"),
    ({"dashboards": [{"id": "1", "name": et.CONFIGURATION_DASHBOARD, "type": "legacy"},
                     {"id": "2", "name": et.CONFIGURATION_DASHBOARD, "type": "legacy"}]}, "Provision exactly one"),
])
def test_configuration_dashboard_refuses_unreadable_or_ambiguous_list(listed, message):
    class Client:
        app_id = "38"
        call_tool_result = et.HubitatMcpClient.call_tool_result

        def call_tool(self, name, args=None, *, flat=False):
            if listed.get("success") is False:   # a failure result carries isError, so call_tool raises
                raise et.McpToolError(name, json.dumps(listed))
            return listed

    runner = et.TestRunner(Client())
    with pytest.raises(AssertionError, match=message):
        runner._configuration_dashboard_ids([36461])


class _ChildFixtureHub:
    """A fake hub for _ensure_configuration_child_fixture: the label lookup, the user-driver
    catalog, the child create, the device configuration and the writes, each recorded."""

    LABEL = "BAT_E2E_KEEP_Configuration_Child"

    def __init__(self, rows=None, drivers=None, homekit=False, lookup_fails=False):
        self.rows = list(rows or [])
        self.drivers = [{"id": 500, "name": "E2E_PERM_Configuration", "namespace": "mcptest"}] if drivers is None else drivers
        self.lookup_fails = lookup_fails
        self.calls = []
        self.prefs = {}
        self.fields = {"name": "E2E_PERM_Configuration", "deviceNetworkId": "mcp-virtual-E2E-PERM-Configuration-Child",
                       "deviceTypeId": 500, "maxEvents": 10, "maxStates": 10, "spammyThreshold": 0, "notes": None,
                       "tags": "", "defaultIcon": None, "room": None, "enabled": True, "meshEnabled": False,
                       "homeKitEnabled": homekit, "dashboardIds": [], "dataValues": {"mcpDriverNamespace": "mcptest"}}

    def call_tool(self, name, args=None):
        args = args or {}
        if "tool" in args:
            name, args = args["tool"], args.get("args", {})
        self.calls.append((name, args))
        if name == "hub_list_devices":
            if self.lookup_fails:
                raise et.McpToolError(name, '{"success": false, "error": "page unreadable"}')
            return {"devices": self.rows}
        if name == "hub_list_drivers":
            return {"drivers": self.drivers, "count": len(self.drivers)}
        if name == "hub_manage_virtual_device":
            self.rows.append({"id": "77", "label": args["deviceLabel"]})
            return {"success": True, "device": {"id": "77"}}
        if name == "hub_get_device":
            return {"preferences": [{"name": k, "value": v, "valuePresent": True} for k, v in self.prefs.items()],
                    "editableFields": [{"name": k, "value": v, "writable": True} for k, v in self.fields.items()]}
        if name == "hub_update_device":
            self.prefs.update({k: s["value"] for k, s in (args.get("preferences") or {}).items()})
            for key, value in (args.get("fields") or {}).items():
                self.fields[key] = {**self.fields["dataValues"], **value} if key == "dataValues" else value
            return {"success": True}
        assert name == "hub_call_device_command", name
        return {"success": True}


def test_configuration_child_fixture_is_created_and_provisioned_when_missing():
    hub = _ChildFixtureHub(homekit=True)
    runner = et.TestRunner(SimpleNamespace(call_tool=hub.call_tool, app_id="38"))

    assert runner._ensure_configuration_child_fixture() == "77"

    names = [name for name, _ in hub.calls]
    assert names == ["hub_list_devices", "hub_list_drivers", "hub_manage_virtual_device", "hub_get_device",
                     "hub_update_device", "hub_update_device", "hub_call_device_command",
                     "hub_call_device_command", "hub_get_device"]
    assert hub.calls[0][1] == {"scope": "all", "labelFilter": hub.LABEL}
    assert hub.calls[2][1] == {"action": "create", "customDriver": {"namespace": "mcptest", "name": "E2E_PERM_Configuration"},
                               "deviceLabel": hub.LABEL, "deviceNetworkId": "mcp-virtual-E2E-PERM-Configuration-Child",
                               "confirm": True}
    assert hub.calls[4][1] == {"deviceId": "77", "confirm": True, "fields": {
        "maxEvents": 40, "maxStates": 30, "spammyThreshold": 300,
        "dataValues": {"configurationProbe": "original"}, "homeKitEnabled": False}}
    assert hub.calls[5][1]["preferences"] == {
        "probeBool": {"type": "bool", "value": False}, "probeNumber": {"type": "number", "value": 3},
        "probeText": {"type": "text", "value": "original saved text"}, "probeEnum": {"type": "enum", "value": "eco"},
        "probeMultiple": {"type": "enum", "value": ["red"], "multiple": True}}
    assert [args["command"] for name, args in hub.calls if name == "hub_call_device_command"] == ["clearLargeReadProbe", "clearLanProbe"]


@pytest.mark.parametrize("label", [_ChildFixtureHub.LABEL, _ChildFixtureHub.LABEL + "_Changed"])
def test_an_existing_configuration_child_is_returned_unchanged(label):
    hub = _ChildFixtureHub(rows=[{"id": "12", "label": label}, {"id": "13", "label": "BAT_E2E_KEEP_Configuration_ChildOther"}])
    runner = et.TestRunner(SimpleNamespace(call_tool=hub.call_tool, app_id="38"))

    assert runner._ensure_configuration_child_fixture() == "12"
    assert [name for name, _ in hub.calls] == ["hub_list_devices"]


@pytest.mark.parametrize("hub,message", [
    (_ChildFixtureHub(drivers=[]), "Install exactly one 'E2E_PERM_Configuration' driver"),
    (_ChildFixtureHub(lookup_fails=True), "page unreadable"),
    (_ChildFixtureHub(rows=[{"id": "1", "label": _ChildFixtureHub.LABEL}, {"id": "2", "label": _ChildFixtureHub.LABEL}]),
     "more than one"),
])
def test_configuration_child_fixture_never_creates_on_a_missing_driver_failed_lookup_or_duplicate(hub, message):
    runner = et.TestRunner(SimpleNamespace(call_tool=hub.call_tool, app_id="38"))

    with pytest.raises((AssertionError, et.McpToolError), match=message):
        runner._ensure_configuration_child_fixture()
    assert "hub_manage_virtual_device" not in [name for name, _ in hub.calls]


def test_configuration_child_fixture_reports_a_baseline_that_did_not_land():
    hub = _ChildFixtureHub()
    original = hub.call_tool

    def call_tool(name, args=None):
        result = original(name, args)
        if (args or {}).get("tool") == "hub_update_device" and "preferences" in args["args"]:
            hub.prefs["probeNumber"] = 7
        return result

    runner = et.TestRunner(SimpleNamespace(call_tool=call_tool, app_id="38"))
    with pytest.raises(AssertionError, match="probeNumber"):
        runner._ensure_configuration_child_fixture()
