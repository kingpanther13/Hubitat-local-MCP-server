"""Exercise the app-code E2E assertions and fixture cleanup without a hub."""

import json
import re
from copy import deepcopy

import pytest

pytest.importorskip("requests")

import e2e_test as et

UPDATE_APP_ARGS = {"appId", "source", "sourceFile", "importUrl", "resave", "backup",
                   "expectedVersion", "triggerUpdated", "oauth", "confirm"}
CREATE_APP_ARGS = {"source", "sourceFile", "importUrl", "codeAppId", "confirm"}
DELETE_ITEM_ARGS = {"type", "itemId", "confirm"}


class AppCodeClient:
    def __init__(self, fault=None):
        self.fault = fault
        self.calls = []
        self.apps = {}
        self.backups = {}
        self.created = []
        self.deleted = []
        self.counts = {}

    call_tool_result = et.HubitatMcpClient.call_tool_result
    call_tool_failure = et.HubitatMcpClient.call_tool_failure

    def call_tool(self, gateway, arguments, *, flat=False):
        result = self._respond(gateway, arguments)
        if isinstance(result, dict) and result.get("success") is False:
            # The server sets isError on every top-level success:false result.
            raise et.McpToolError(arguments["tool"], json.dumps(result))
        return result

    def _respond(self, gateway, arguments):
        tool, args = arguments["tool"], arguments["args"]
        self.calls.append((tool, deepcopy(args)))
        self.counts[tool] = self.counts.get(tool, 0) + 1
        for key in {"hub_create_app": ["codeAppId"], "hub_update_app": ["appId"]}.get(tool, []):
            if key in args and not 0 < int(args[key]) <= 2**31 - 1:
                # The server refuses an id past the int range, which would wrap onto another app.
                raise et.McpToolError(tool, f"{key} must be an integer within the hub's id range (got a number outside the hub's id range).")
        if tool == "hub_create_app":
            unknown = sorted(set(args) - CREATE_APP_ARGS)
            if unknown:
                raise et.McpToolError(tool, f"Unknown hub_create_app arguments: {', '.join(unknown)}")
            if "codeAppId" in args:
                # The hub answers an Apps Code id it does not have with a 500.
                return {"success": False, "codeAppId": args["codeAppId"], "status": 500,
                        "error": f"Hub returned a server error (status 500). codeAppId {args['codeAppId']} "
                                 "may not exist in Apps Code (check hub_list_apps(scope='types'))."}
            if "sourceFile" in args:
                raise et.McpToolError(tool, f"Source file '{args['sourceFile']}' not found in File Manager")
            if "ClassThatDoesNotExistBatE2e" in args["source"]:
                return {"success": False, "appId": None, "note": "Fix the source and retry.",
                        "error": "App installation failed: unable to resolve class ClassThatDoesNotExistBatE2eCreate"}
            app_id = str(len(self.created) + 1)
            self.apps[app_id] = {"success": True, "version": 1, "source": args["source"]}
            self.created.append(app_id)
            result = {"appId": app_id, "version": 1}
        elif tool == "hub_get_source":
            result = deepcopy(self.apps[str(args["id"])])
            if getattr(self, "settings", {}).get("redactAccessTokens"):
                # The setting hides a token between escaped quotes too.
                result["source"] = re.sub(r'(access_token(?:\\":|=)\\")[^"\\]*', r"\1***redacted (access token)***", result["source"])
            if "offset" in args:
                # Offsets count UTF-16 units, and an emoji cut by the end of a chunk stays whole in it.
                units = result["source"].encode("utf-16-le")
                start, end = args["offset"], args["offset"] + int(args["length"])
                if 0xD8 <= units[2 * end - 1] <= 0xDB:
                    end += 1
                result.update(source=units[2 * start:2 * end].decode("utf-16-le"), nextOffset=end)
        elif tool == "hub_update_app":
            app_id = str(args["appId"])
            app = self.apps.get(app_id)
            unknown = sorted(set(args) - UPDATE_APP_ARGS)
            if unknown:
                # The server refuses arguments outside the strict schema as a validation error.
                raise et.McpToolError(tool, f"Unknown hub_update_app argument: {', '.join(unknown)}")
            unknown_oauth = sorted(set(args.get("oauth") or {}) - {"enabled", "clientId", "clientSecret", "refreshSecret"})
            if unknown_oauth:
                # The server refuses an unknown oauth field before its confirm gate and any hub call.
                raise et.McpToolError(tool, f"Unknown oauth field{'' if len(unknown_oauth) == 1 else 's'}: {', '.join(unknown_oauth)}. "
                                            "Valid: enabled, clientId, clientSecret, refreshSecret. Nothing was changed.")
            for key in ("enabled", "refreshSecret"):
                value = (args.get("oauth") or {}).get(key)
                if value is not None and not isinstance(value, bool):
                    raise et.McpToolError(tool, f"oauth.{key} must be a JSON boolean (true or false, unquoted), got '{value}'. "
                                                "Nothing was changed.")
            for key in ("resave", "backup"):
                if args.get(key) is not None and not isinstance(args[key], bool):
                    raise et.McpToolError(tool, f"{key} must be a JSON boolean (true or false, unquoted), got '{args[key]}'. "
                                                "Nothing was changed.")
            if "oauth" in args and app is None and args["oauth"].get("clientId") is not None:
                # With both credentials given nothing is read first, so the hub's own refusal comes back.
                error = "App type not found"
                result = {"success": False, "appId": app_id, "error": error, "note": "If the hub did not find the app, get its ID.",
                          "oauth": {"success": False, "error": error}}
            elif "oauth" in args and app is None:
                # The hub answers an unknown app id with an empty list.
                error = f"No app code with ID {app_id} was found on the hub."
                result = {"success": False, "appId": app_id, "error": error, "note": "Find the app code ID.",
                          "oauth": {"success": False, "error": error}}
            elif "oauth" in args:
                result = {"oauth": {"success": True, "enabled": True, "clientId": "fixture"}}
            elif "expectedVersion" in args and args["expectedVersion"] != app["version"]:
                # The hub refuses a stale save version with no write.
                result = {"success": False, "conflict": True,
                          "expectedVersion": args["expectedVersion"], "currentVersion": app["version"]}
            elif "ClassThatDoesNotExistBatE2e" in args["source"]:
                result = {"success": False, "error": "unable to resolve class ClassThatDoesNotExistBatE2e"}
            else:
                self.backups.setdefault(f"app_{app_id}", app["source"])
                result = {"success": True, "previousVersion": app["version"]}
                app.update(source=args["source"], version=app["version"] + 1)
        elif tool == "hub_restore_backup":
            key = args["backupKey"]
            if key not in self.backups:
                # A refused call restores nothing, so it is not one of the counted restore legs.
                self.counts[tool] -= 1
                return {"success": False, "error": f"No backup found for key '{key}'. Nothing was restored."}
            app_id = key.split("_")[-1]
            app = self.apps[app_id]
            undo = f"prerestore_app_{app_id}"
            if key == undo:
                undo = f"redo_app_{app_id}"
            self.backups.setdefault(undo, app["source"])
            app.update(source=self.backups[key], version=app["version"] + 1)
            result = {"success": True, "undoAvailable": True, "preRestoreBackup": undo}
        elif tool == "hub_update_mcp_settings":
            self.settings = {**getattr(self, "settings", {}), **args["settings"]}
            result = {"success": True}
        elif tool == "hub_get_backup":
            key = args["backupKey"]
            if key not in self.backups:
                return {"success": False, "error": f"No backup found for key '{key}'"}
            result = {"source": self.backups[key]}
        elif tool == "hub_delete_item":
            unknown = sorted(set(args) - DELETE_ITEM_ARGS)
            if unknown:
                raise et.McpToolError(tool, f"Unknown hub_delete_item argument: {', '.join(unknown)}. Nothing was changed. "
                                            "Valid arguments: type, itemId, confirm.")
            if args.get("type") != "app":
                raise et.McpToolError(tool, f"this fake deletes app code only (got type={args.get('type')!r})")
            app_id = str(args.get("itemId", ""))
            # The server's rule: 1-10 plain digits naming a positive int.
            if not (re.fullmatch(r"[0-9]{1,10}", app_id) and 0 < int(app_id) <= 2**31 - 1):
                raise et.McpToolError(tool, f"itemId is required and must be a positive integer (got: '{app_id}')")
            if app_id not in self.apps:
                result = {"success": False, "error": f"App {app_id} does not exist"}
            else:
                self.deleted.append(app_id)
                del self.apps[app_id]
                result = {"success": True}
        else:
            raise AssertionError(f"unexpected tool {tool}")
        if self.fault:
            self.fault(self, tool, args, result)
        return result


def runner_for(client):
    runner = object.__new__(et.TestRunner)
    runner.client = client
    runner.pace_seconds = 0
    runner._backups_on = None
    return runner


@pytest.mark.parametrize("method,restore_count,update_count", [
    ("test_update_app_code_lifecycle", 0, 7),
    ("test_app_code_backup_restore_lifecycle", 4, 1),
])
def test_app_lifecycle_scenarios_are_independent_and_clean_up(method, restore_count, update_count):
    assert ("app_code_update", method, method) in et.TEST_REGISTRY
    client = AppCodeClient()
    runner = runner_for(client)
    getattr(runner, method)()
    assert client.counts.get("hub_restore_backup", 0) == restore_count
    assert client.counts["hub_update_app"] == update_count
    assert client.created == client.deleted == ["1"]
    assert client.apps == {}


def test_update_scenario_refuses_unknown_code_id():
    client = AppCodeClient()
    runner_for(client).test_update_app_code_lifecycle()
    creates = [args for tool, args in client.calls if tool == "hub_create_app"]
    assert {"codeAppId": 2147483000, "confirm": True} in creates
    assert {"codeAppId": 2**32 + 2147483000, "confirm": True} in creates
    assert any(tool == "hub_update_app" and args["appId"] == 2**32 + 2147483000 for tool, args in client.calls)
    deletes = [args for tool, args in client.calls if tool == "hub_delete_item"]
    assert deletes and all("itemId" in a for a in deletes)


@pytest.mark.parametrize("item_id", [None, "0", "00", "12345678901", "2147483648"])
def test_fake_delete_refuses_an_item_id_the_server_refuses(item_id):
    args = {"type": "app", "confirm": True}
    if item_id is not None:
        args["itemId"] = item_id
    with pytest.raises(et.McpToolError, match="itemId is required"):
        AppCodeClient().call_tool("hub_manage_code", {"tool": "hub_delete_item", "args": args})


def test_update_scenario_enables_oauth():
    client = AppCodeClient()
    runner_for(client).test_update_app_code_lifecycle()
    oauth_calls = [args.get("oauth") for tool, args in client.calls if tool == "hub_update_app" and "oauth" in args]
    assert {"enabled": True} in oauth_calls


def test_update_scenario_fails_when_unknown_code_id_is_accepted():
    class AcceptsAnyCode(AppCodeClient):
        def _respond(self, gateway, arguments):
            if arguments["tool"] == "hub_create_app" and "codeAppId" in arguments["args"]:
                return {"success": True, "instanceAppId": "9"}
            return super()._respond(gateway, arguments)

    with pytest.raises(AssertionError, match=r"hub_manage_code: expected an isError failure result.*instanceAppId"):
        runner_for(AcceptsAnyCode()).test_update_app_code_lifecycle()


@pytest.mark.parametrize("restore_leg", [1, 2, 3, 4])
def test_lost_restore_response_propagates_without_replay_and_deletes_fixture(restore_leg):
    def fault(client, tool, args, result):
        if tool == "hub_restore_backup" and client.counts[tool] == restore_leg:
            raise et.RelayLostResponseError("504 response lost after commit")

    client = AppCodeClient(fault)
    with pytest.raises(et.RelayLostResponseError):
        runner_for(client).test_app_code_backup_restore_lifecycle()
    assert client.counts["hub_restore_backup"] == restore_leg
    assert client.created == client.deleted == ["1"]
    assert client.apps == {}


@pytest.mark.parametrize("defect", ["undo_unverified", "wrong_restored_source", "retry_overwrites_undo", "redo_reuses_selected_key"])
def test_restore_scenario_keeps_response_and_exact_source_assertions(defect):
    def fault(client, tool, args, result):
        if defect == "undo_unverified" and tool == "hub_restore_backup":
            result["undoAvailable"] = False
        elif defect == "wrong_restored_source" and tool == "hub_restore_backup":
            client.apps["1"]["source"] += "\n// wrong snapshot"
        elif defect == "retry_overwrites_undo" and tool == "hub_restore_backup" and client.counts[tool] == 2:
            client.backups["prerestore_app_1"] = client.apps["1"]["source"]
        elif defect == "redo_reuses_selected_key" and tool == "hub_restore_backup" and client.counts[tool] == 3:
            result["preRestoreBackup"] = args["backupKey"]

    client = AppCodeClient(fault)
    with pytest.raises(AssertionError):
        runner_for(client).test_app_code_backup_restore_lifecycle()
    assert client.created == client.deleted == ["1"]
    assert client.apps == {}


def test_lost_conflict_response_propagates_and_cleans_up_without_replay():
    def fault(client, tool, args, result):
        if tool == "hub_update_app" and result.get("conflict"):
            raise et.RelayLostResponseError("504 conflict response lost")

    client = AppCodeClient(fault)
    with pytest.raises(et.RelayLostResponseError):
        runner_for(client).test_update_app_code_lifecycle()
    assert client.counts["hub_update_app"] == 3
    assert client.created == client.deleted == ["1"]
    assert client.apps == {}


@pytest.mark.parametrize("defect", ["compiler_accepted", "conflict_mutated_source", "oauth_refused"])
def test_update_scenario_keeps_refusal_readback_and_oauth_assertions(defect):
    def fault(client, tool, args, result):
        if tool != "hub_update_app":
            return
        if defect == "compiler_accepted" and "ClassThatDoesNotExistBatE2e" in args.get("source", ""):
            result["success"] = True
        elif defect == "conflict_mutated_source" and "expectedVersion" in args:
            client.apps["1"]["source"] = args["source"]
        elif defect == "oauth_refused" and "oauth" in args:
            result["oauth"]["success"] = False

    client = AppCodeClient(fault)
    with pytest.raises(AssertionError):
        runner_for(client).test_update_app_code_lifecycle()
    assert client.created == client.deleted == ["1"]
    assert client.apps == {}


@pytest.mark.parametrize("persistent", [False, True])
def test_restore_scenario_uses_only_one_fresh_fixture_rerun(persistent):
    def fault(client, tool, args, result):
        if tool == "hub_restore_backup" and client.counts[tool] in ((2, 4) if persistent else (2,)):
            raise et.RelayLostResponseError("504 restore retry response lost")

    client = AppCodeClient(fault)
    runner = runner_for(client)
    runner.results = []
    runner._soft_passes = []
    settles = []
    runner._settle_before_504_retry = settles.append
    name = "test_app_code_backup_restore_lifecycle"
    runner._run_one("app_code_update", name, name)
    assert [result["status"] for result in runner.results] == ["fail" if persistent else "pass"]
    assert settles == [name]
    assert client.created == client.deleted == ["1", "2"]
    assert client.apps == {}
    sources = [args["source"] for tool, args in client.calls if tool == "hub_create_app"]
    assert sources[0] != sources[1]
    assert client.counts["hub_restore_backup"] == (4 if persistent else 6)
