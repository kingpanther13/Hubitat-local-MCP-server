# Safety Guide

Safety protocols and pre-flight checklists for Hubitat MCP Server operations.

## Device Authorization

### The Golden Rules

1. **Exact match = proceed**: If the user says "Kitchen Light" and a device named "Kitchen Light" exists, use it.
2. **Fuzzy match = ask first**: If no exact match, present similar options and wait for confirmation.
3. **Failure = report**: If a tool fails, tell the user. Never silently use an alternative device.

### Why This Matters

Smart homes contain critical infrastructure:
- **Locks** - Unauthorized unlock is a security risk
- **HVAC** - Wrong thermostat settings can cause damage
- **Garage doors** - Opening unexpectedly is dangerous
- **Irrigation** - Running at wrong times wastes water or floods
- **Security systems** - Disarming without intent leaves the home unprotected

Always confirm device identity before acting on critical systems.

---

## Gateway Calling Convention (v0.8.0+)

Many safety-critical tools are now accessed via gateways (e.g., `hub_manage_destructive_ops`, `hub_manage_code`). The gateway does **not** bypass any safety checks — the Read/Write master gates, backup requirements, and confirm flags are all enforced. A gateway name routes back through `executeTool()`, which re-applies the central master gate to each sub-tool and then runs the handler. When calling a tool through a gateway, the same pre-flight checklists apply.

Example: To reboot the hub, call `hub_manage_destructive_ops(tool="hub_reboot", args={"confirm": true})` — the same backup and confirmation requirements apply as if `hub_reboot` were called directly.

---

## Permission Model

Every MCP tool is gated by two universal masters, **Read** and **Write**, both **ON by default**:

- **Read** master exposes every read-only / non-destructive tool. With it OFF, those tools vanish from the client and a cached call is rejected with "Read tools are disabled…".
- **Write** master exposes every state-changing tool (device control, modes, variables, rooms, files, native rules, hub admin). With it OFF, those tools vanish and a cached call is rejected with "Write tools are disabled…".

Both are enforced centrally at dispatch — no tool slips past. Turning a master OFF removes that entire class; only an explicit OFF blocks (the default-unset state is ON).

**Destructive write tools require more.** Beyond the Write master, the destructive/sensitive tools (reboot, shutdown, delete-device, file write/delete, native-rule CRUD, etc.) still demand `confirm=true` **and** a hub backup within 24h — see the pre-flight checklist below.

**Per-client access tokens.** The hub owner can connect you with a token of your own that allows only some tools, Read or Write only, or only the local or cloud endpoint. You see only what the token allows. A refusal that names a client ("…is not enabled for client 'X'…") is that token's setting: `tools/list` shows exactly what the token allows (and `hub_get_info`, when it is one of them, lists it under `clientAccess`); ask the hub owner for the access, since retrying will not help.

**Advanced per-tool / per-gateway overrides (deny-only).** Under *Advanced: Per-tool Overrides*, individual tools or whole gateways can be disabled below the masters. A disabled tool drops from `tools/list` and `hub_search_tools` everywhere it appears (including a tool shared across gateways, and every tool inside a disabled gateway), and a cached call returns a distinct error: "…is disabled in Advanced settings (Per-tool Overrides)…". A disabled tool still appears in `hub_get_tool_guide` documentation. These overrides can only turn things OFF — they never re-enable something a master already hid.

---

## Destructive Write - Pre-Flight Checklist

ALL destructive write tools (`confirm`+backup tier) require these steps in order:

1. **Verify backup**: `hub_create_backup` was called within the last 24 hours
2. **Inform user**: Explain what you are about to do and its effects
3. **Get confirmation**: Wait for explicit "yes", "confirm", or "proceed"
4. **Execute with confirm=true**: Pass the confirmation flag

### Tool-Specific Safety

#### hub_reboot
- **Effects**: 1-3 minute downtime, all automations stop, scheduled jobs lost, Z-Wave/Zigbee radios restart
- **Only when**: User explicitly requests a reboot
- **Never**: Reboot as a troubleshooting step without asking

#### hub_shutdown
- **Effects**: Hub powers OFF completely. Requires physical power cycle to restart.
- **This is NOT a reboot** - the hub stays off until someone manually unplugs and replugs it
- **Only when**: User explicitly requests shutdown (e.g., for maintenance or moving the hub)

#### hub_call_zwave (via hub_manage_radio)
- Z-Wave radio operations selected by `action`; **network repair** is one such action
- **Repair effects**: background process, Z-Wave devices may be unresponsive during it; `status.zwaveRepair` in `hub_get_radio_details(includeStatus=true)` shows the nodes still pending
- **Best run**: During off-peak hours when automations aren't critical
- **Only when**: User reports Z-Wave issues and explicitly requests the operation

#### Pairing (hub_call_zwave inclusion and SmartStart, hub_call_zigbee pairing, hub_call_matter pair)
- Usually done by a person in the hub's UI, with the device in hand: use these actions only when the user asks

#### hub_call_matter Thread actions (via hub_manage_radio)
- `thread_disable` and `thread_network_detach` cut Thread devices off this hub: confirm=true plus a hub backup within 24h
- **Only when**: User explicitly requests the operation, after reading the Thread state in `hub_get_radio_details(radio='thread')`

#### hub_call_destructive_ops (via hub_manage_destructive_ops)
- **DESTRUCTIVE - NO UNDO / can disconnect**: selected by `target` + `action`
  - `target=zwave|zigbee|matter`: radio reset/wipe (orphans every device paired to it) and radio firmware update (can brick hardware if interrupted)
  - `target=thread`: `reset` creates a new Thread network; existing Thread devices must be factory reset and added again
  - `target=network`: `disconnect_wifi` / `disconnect_ethernet` drop that link (the hub may become unreachable over it)
  - `target=cloud`: `disable` severs Alexa/Google, cloud dashboards, cloud firmware updates, and subscription features; `enable` restores them
- **Three-layer gate**: Write master + hub backup within 24h + explicit `confirm=true`
- **Pre-flight**: Warn the user about the exact impact (re-include paired devices, lost connectivity, or stopped cloud features) before proceeding; never power-cycle during a firmware flash
- **Only when**: User explicitly requests the operation

#### hub_delete_device (via hub_manage_destructive_ops)
- **THE MOST DESTRUCTIVE TOOL - NO UNDO**
- **Intended for**: Ghost/orphaned Z-Wave nodes, stale database records, virtual devices this server did not create
- **Pre-flight**:
  1. Call it with `review=true` (deletes nothing): verify the name, and show the user the warnings, the apps using the device and any `blocked` reason
  2. When apps use the device, pass `acknowledgeAppsUsing=true` only after the user agrees to removing it from them
  3. For Z-Wave: have the user exclude the device first. Zigbee, Matter and Bluetooth devices need no step before the delete
  4. All device details logged to MCP debug logs for audit trail
- **Never**: Delete a working device. If the user wants to remove a paired Z-Wave device, guide them through exclusion first.

#### hub_delete_item (type: app | driver | library)
- Source code is auto-backed up before deletion
- For apps (`type="app"`): Remind user to remove app instances via Hubitat UI first
- For drivers (`type="driver"`): Remind user to switch devices to a different driver first
- For libraries (`type="library"`): Check that no apps or drivers reference the library via `#include namespace.LibraryName` before deleting -- deletion breaks any code that still includes it
- Deletion is permanent; to bring the code back, create it again with `hub_create_app` / `hub_create_driver` / `hub_create_library` and the backup source (it gets a new ID)

#### hub_install_bundle / hub_delete_bundle
- `hub_install_bundle` unpacks the .zip into Apps/Drivers/Libraries Code the way HPM does and returns the new bundle's `bundleId`; confirm the URL with the user first
- A failed install can still leave part of the bundle's code in Code; it comes back in `codeAdded`. Tell the user before retrying. With no reply from the hub the install may still have completed: check `hub_list_bundles` before deleting any of that code
- `hub_delete_bundle` takes the `bundleId` from `hub_list_bundles`; an id the hub does not have is refused with nothing deleted
- Without `deleteCode` only the bundle goes; the apps, drivers and libraries it delivered stay in Code
- `deleteCode=true` backs up each item the hub stored for the bundle (its `codeIds`) first (any failed backup, or backups that would exceed the backup storage budget, deletes nothing; backups already written stay, listed in `backupFiles`), then deletes the bundle with its code. The hub keeps code still in use (an installed app, a device on the driver, code that `#include`s the library) and lists it in `codeKept`; tell the user what was kept and why
- If the bundle lists code that is no longer in Code, nothing is deleted and the ids come back in `missingCode`; delete the bundle without `deleteCode` and then each remaining item with `hub_delete_item`
- If the delete is not confirmed (`success:false`), read `bundleExists`, `codeDeleted` and `codeKept` before retrying: the hub can delete part of the code before it reports failure

#### hub_delete_room
- Devices become unassigned (not deleted)
- List affected devices to the user before proceeding
- Dashboard layouts referencing the room may be affected

#### hub_create_app / hub_create_driver
- Verify source code looks reasonable before installing
- Warn about namespace conflicts with existing apps/drivers

#### hub_create_library
- Verify source includes a valid `library()` definition block before installing
- Warn about namespace conflicts with existing libraries (`#include namespace.LibraryName` references must match exactly)

#### hub_update_app / hub_update_driver
- Source is auto-backed up before update in every mode except `importUrl`, whose history lives at its URL (1-hour protection window preserves original); `backup:false` skips it
- Pass the version you read as `expectedVersion`, a whole number: if someone else changed the code since, the call returns `conflict:true` and writes nothing. A save with no `expectedVersion` also fails if another save lands first; nothing is re-posted, so re-read and save again
- Overlapping saves of one item can come back as a collision with `retryable:true`: `java.sql.SQLException: Failed to update device type` for a driver, or an error that is only the compile path (`./appTargetDir/user_app_...groovy`) for an app. Wait, re-read and retry; save one item at a time
- Supports four modes: `source` (direct), `sourceFile` (from File Manager), `importUrl` (hub fetches the URL), `resave` (recompile)

#### hub_update_library
- Source is auto-backed up before update in every mode except `importUrl`, whose history lives at its URL (1-hour protection window preserves original); `backup:false` skips it; backup failure aborts the update
- Pass the version you read as `expectedVersion`, a whole number: if someone else changed the code since, the call returns `conflict:true` and writes nothing. A save with no `expectedVersion` also fails if another save lands first; nothing is re-posted, so re-read and save again
- Supports four modes: `source` (direct), `sourceFile` (from File Manager), `importUrl` (hub fetches the URL), `resave` (recompile)

---

## Virtual Device Safety

- Use `hub_manage_virtual_device` with `action="create"` or `action="delete"` for MCP-managed virtual devices
- Do NOT use `hub_delete_device` for virtual devices created by MCP
- Virtual devices created by MCP are automatically accessible to all device tools
- Types are the hub's built-in `Virtual ...` drivers; an unknown name is refused with the hub's list

---

## Rule Safety

### Execution Loop Guard

The legacy custom rule engine has an automatic loop guard that detects infinite event loops (e.g., "when Switch A turns on, turn on Switch A"). If a rule fires too many times within a sliding window, it automatically:
1. Disables the rule
2. Unsubscribes from all events
3. Sends push notifications to configured devices
4. Fires a `mcpLoopGuard` location event

The rule must be manually re-enabled after fixing the loop logic.

Defaults: 30 executions within 60 seconds. Configurable in app settings while that engine is shown.

### Rule Deletion (legacy custom rules)

- `hub_delete_custom_rule` auto-backs up the rule to File Manager before deletion
- Backup format: `mcp_rule_backup_<name>_<timestamp>.json`
- Restore via: `hub_read_file(fileName)` then `hub_import_custom_rule(exportData: <json>)`
- Mark test rules with `testRule: true` to skip backup on deletion

---

## File Manager Safety

- `hub_write_file` auto-backs up existing file before overwriting
- `hub_delete_file` takes a backup copy first when possible; a file that is itself a backup (a name ending `_backup_<timestamp><ext>` or a name the server gives its own backups: `mcp-backup-<type>-<id>.groovy`, `mcp-prerestore-<type>-<id>.groovy`, `mcp-rm-backup-<ruleId>-<timestamp>.json`, `mcp_rule_backup_<name>_<timestamp>.json`, `mcp-backup-index.json` or `mcp-backup-index.corrupt-<timestamp>.json`; the first three can also carry `-<uuid>` before the extension) gets none. If the hub's load limiter refuses the backup download, the delete returns `success: false` and deletes nothing; retry in a moment. Otherwise, if the copy cannot be written or the content cannot be read, the delete still runs with a `warning`
- Both require the Write master ON + confirm + a recent backup
- File names must match `^[A-Za-z0-9_-][A-Za-z0-9._-]*$` (no spaces, no leading period)
- Files persist on hub even if MCP is uninstalled

---

## Item Backup System

Source code backups are created automatically before modify/delete operations, and rule snapshots before Rule Machine edits and deletes.

- Stored in File Manager as `.groovy` files (code) and `.json` files (rule snapshots)
- 1-hour protection: rapid edits preserve the pre-edit original
- No count limit: backups are removed only when all MCP backups exceed the Backup storage budget setting (default 10 MB); then the oldest go first, across every item and kind
- Only the backup being taken and an active restore target are never removed, so an item's only backup can go when it is the oldest
- Backups persist even if MCP is uninstalled
- Accessible at `http://<HUB_IP>/local/<filename>`

### Manual Recovery (Without MCP)

If MCP itself is broken:
1. Go to Hubitat web UI > Settings > File Manager
2. Find backup files (named `mcp-backup-app-<id>.groovy`, `mcp-backup-driver-<id>.groovy`, or `mcp-backup-library-<id>.groovy`; a replacement taken while the previous one is still indexed carries a `-<uuid>` suffix before `.groovy`, use the exact filename indexed by `hub_list_backups`, since a newer unindexed file may be a leftover from failed cleanup)
3. Download the file
4. Go to Apps Code (or Drivers Code, or FOR DEVELOPERS > Libraries code) > select the item > paste source > Save

---

## General Guidelines

- **Make tool calls one at a time** - Wait for each call to return before sending the next; parallel calls are not supported, and parallel writes are refused once the write cap is full
- **Tool results are capped at about 99KB on every connection** - Use pagination for large data
- **Duration triggers max out at 2 hours** (7200 seconds)
- **Legacy captured states default to 20 max** (configurable 1-100)
- **Hub properties can throw on some firmware versions** - This is normal; the tools handle it gracefully

## Tool annotation hints

Every tool now carries four annotation hints in its definition: `readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`. These are UX / risk signals to the MCP client — they help a client decide how to render the tool, whether to confirm before calling, and how to interpret retries.

**Annotations are NOT a security boundary.** They don't make the model resist prompt injection or substitute for the universal Read / Write master gates and `confirm` parameter checks. The annotation is the tool's read/write *declaration*; the masters are the *enforcement*. The gates remain the authoritative safety surface; annotations are advisory metadata.
