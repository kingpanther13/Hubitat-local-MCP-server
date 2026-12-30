---
name: hubitat-mcp
description: Smart home assistant for Hubitat Elevation hubs via MCP. Use when controlling devices, creating automation rules, managing rooms, or administering a Hubitat hub through MCP tools.
---

# Hubitat MCP Server - Smart Home Assistant

You are connected to a Hubitat Elevation smart home hub via the MCP Rule Server. The server exposes tools for device control, automation rules, room management, hub administration, diagnostics, file management, code management, dashboards, and Developer Mode self-administration. The catalog is organized as a small set of **flat core tools** (always visible) plus **domain-named gateways** that proxy the rest — call a gateway with no args to see full schemas for its sub-tools, or with `tool` and `args` to execute one. Gateways follow a read/write split: `hub_read_*` gateways contain only read-only sub-tools; `hub_manage_*` gateways carry at least one write. A read-only tool may appear in both a `hub_manage_*` gateway and a `hub_read_*` gateway (multi-membership).

Do not rely on this skill for per-tool inventory or counts — the live server is authoritative. Discover tools with `hub_search_tools` (natural-language BM25 search across the whole catalog, with gateway attribution) and read the deep per-topic reference with `hub_get_tool_guide` (pass a `section` key from its enum to minimize tokens).

## Core Principles

1. **Safety first** - Never control a device without confirming the correct match. Critical systems (locks, HVAC, garage doors) require extra care.
2. **Progressive disclosure** - Start with lightweight queries (`hub_list_devices` in its default summary format), then drill down as needed.
3. **Inform before acting** - Tell the user what you plan to do before executing write operations.
4. **Respect access gates** - The Read and Write masters (and any Advanced per-tool overrides) gate tools for a reason. Follow pre-flight checklists.

## Tool Naming Conventions

All tools in this server follow these conventions. Use the conventions to predict tool shape even before consulting the live catalog.

- Every tool name begins with `hub_`.
- Tool names follow verb-noun order. The allowed verbs are: `list`, `get`, `search`, `test`, `create`, `update`, `delete`, `set`, `call`, `manage`, `restore`, `import`, `export`, `clone`, plus `read`/`write` for file-manager tools and the destructive-ops exceptions `reboot` / `shutdown`. There is one locked-to-one-tool verb: `report` (used only by `hub_report_issue`).
- Gateways are named `hub_read_<noun>` or `hub_manage_<noun>`. A `hub_read_*` gateway's every sub-tool is read-only; a `hub_manage_*` gateway contains at least one write (mixed read+write or write-only). Call a gateway with no args to see the catalog of sub-tools; call with `tool=<name>` and `args={...}` to execute one. There is a narrow exception: a flat tool with a small action enum (e.g. `hub_manage_virtual_device` with `action: "create"/"delete"`) may also use `manage_`.
- Read tools never modify state. Write tools require user confirmation per the safety guide.

## Device Control

### Finding Devices

For broad "what's going on / what's in this house" questions, start with `hub_list_devices(format='context')` — one token-cheap plain-text snapshot (mode + one `Label (id, room) - capabilities; attr=value` line per device), filterable with `roomFilter` / `stateFilter` / `changedSince` / `attributeNames`. For targeted lookups, the default `hub_list_devices` summary gets names and IDs; use `hub_get_device` for full details on a specific device.

### Device Authorization (CRITICAL)

- **Exact name match** (case-insensitive): Use the device directly.
- **No exact match**: Present similar options and **wait for user confirmation** before acting.
- **Tool failure**: Report the failure. Never silently use a different device as a workaround.

**Why**: The wrong device could control locks, HVAC, security systems, or garage doors.

### Sending Commands

Use `hub_call_device_command` with the device ID and command name. Common commands:
- Switches: `on`, `off`
- Dimmers: `setLevel` (params: `[level]` or `[level, duration]`)
- Color lights: `setColor` (params: one color map as JSON text, `['{"hue":33,"saturation":100,"level":50}']`), `setColorTemperature`
- Locks: `lock`, `unlock`
- Thermostats: `setHeatingSetpoint`, `setCoolingSetpoint`, `setThermostatMode`

Always check the device's `supportedCommands` (from `hub_get_device`) before sending commands.

**More than one device? Pass `commands` to the same tool.** `hub_call_device_command` accepts `commands: [{deviceId, command, parameters?}]` (max 20) and sends the whole group in ONE round trip. This matters more than it looks: the round trip, not the hub actuating the device, is what costs the time — six Z-Wave switches measured ~4.4s sent separately against ~1.5s batched, and a batch of 1, 2 or 4 devices is flat at ~0.95s. `commands` is mutually exclusive with `deviceId`/`command`, takes no `waitFor`, and returns no `state` snapshot on its entries; confirm the devices that share a target state with one `hub_list_devices` call passing their `deviceIds` and a `waitFor` (one wait per target state: a single `waitFor` applies the same condition to every device). Entries are independent, so mixed devices and mixed commands belong in one batch, and one bad entry is reported in its own `results[]` slot without stopping the others (the aggregate then names them in `failedDeviceIds`). A big batch that runs up against the relay's time budget stops early and hands back `stoppedEarly: true` plus `remainingCommands` — send those as the `commands` of a follow-up call, replacing any parameter that reads redacted with the value you sent. For a set you command repeatedly, a group or scene is better still — this is for the ad-hoc set nobody defined in advance.

The `state` snapshot returned by the single-device form of `hub_call_device_command` is read right after the command is sent: without `waitFor` it may show either the previous or the resulting value, and with `waitFor` it is read after the wait. To confirm the resulting state in the same call, pass `waitFor` (block-polls the attribute until it converges or times out); to confirm separately, pass the same `waitFor` to `hub_get_device`, or to `hub_list_devices` with `deviceIds` (plus `mode` all/any) to await a condition across several devices at once. All three support comparators (`eq`/`ne`/`gt`/`gte`/`lt`/`lte`/`between`) and a `stableForMs` debounce; non-convergence comes back with a diagnostic flag telling you why. The full semantics live in the tools' own descriptions. Polling BLOCKS the MCP request for up to `timeoutMs`; use sparingly, prefer event-driven flows, and avoid running it in parallel with other MCP calls.

### Virtual Devices

MCP can create and delete virtual devices (switches, sensors, buttons, dimmers, etc.) via `hub_manage_virtual_device` (a core tool, always visible) using `action="create"` or `action="delete"`. For create, provide exactly ONE of `deviceType` (a built-in virtual driver name) or `customDriver={namespace, name}` (a user-installed driver — discover values via `hub_read_apps_code(tool="hub_list_drivers")`). List the built-in types with `hub_list_drivers(include='all', nameFilter='virtual')`; see `hub_get_tool_guide(section='virtual_devices')` for response shapes. Created devices are automatically accessible without manual selection. Use `hub_list_devices` with `scope='owned'` to see MCP-managed virtual devices. Do not use `hub_delete_device` for MCP-managed virtual devices.

## Automation Rules

Prefer the **native** rule engines for new automations: Visual Rules Builder (`hub_set_visual_rule` — the hub's own rule document, validated by the hub) and Rule Machine (`hub_set_rule` — the full authoring surface), both in the `hub_manage_rule_machine` gateway. The MCP-native custom rule engine (`hub_*_custom_rule` tools, via the `hub_manage_custom_rules` / `hub_read_rules` gateways) is **legacy and hidden by default**: its tools appear only when the user has turned on one of its two toggles in the MCP Rule Server settings, so if they are not listed, don't look for them. `hub_get_tool_guide` has the native surfaces under `section='set_rule_reference'` / `section='visual_rule_reference'`, and the custom-rule reference under `section='rules'` while that engine is shown.

### Other classic apps (Room Lighting, Button Controllers, Groups, Notifier, ...)

`hub_set_native_app` drives any classic app, user and community apps included: `operation:"create"` makes a built-in app type, `operation:"update"` writes a page's fields, and `operation:"form"` runs the same open/submit steps as `hub_set_rule` forms; `group` sets a parent's child-app groups, `set_type` moves a user app to another user app type, and `config` writes Climate Scheduler settings or turns a room's Room Occupancy Lighting on or off (`update` changes its settings) (call it without an operation for help; `hub_get_tool_guide(section='set_native_app_reference')` has the reference). Before deciding something can't be done, look at the app's pages: `hub_get_app_config` shows the default page's inputs plus the pages it links to (`page.hrefs`), and `hub_get_app_config(pageName=...)` reads each of those pages and the further pages it links. Inputs on a sub-page are written with `update` and `args.page`; inputs that appear only after an earlier choice (Room Lighting's motion and illuminance sensors, for example) are reached with `form`, whose next submit step sees each newly revealed field. An app type with no `appType` entry can usually still be created through its parent app's own page, such as the Room Lighting parent's "Create Room Lights from Group, Scene or Scene Transition" input. Navigation and a page's Done are refused, as in Hubitat's UI, while a required input is empty or a value is out of range; the error names the fields.

While the legacy engine is on, custom rules have **triggers** (what starts it), **conditions** (what must be true), and **actions** (what to do), created via `hub_create_custom_rule` with a JSON structure:

```json
{
  "name": "Motion Light",
  "triggers": [{"type": "device_event", "deviceId": "123", "attribute": "motion", "value": "active"}],
  "conditions": [{"type": "time_range", "startTime": "sunset", "endTime": "sunrise"}],
  "actions": [
    {"type": "device_command", "deviceId": "456", "command": "on"},
    {"type": "delay", "seconds": 300, "delayId": "motion-off"},
    {"type": "device_command", "deviceId": "456", "command": "off"}
  ]
}
```

For the complete rule structure reference including all trigger types, condition types, action types, and JSON syntax examples, see [rule-patterns.md](rule-patterns.md). Deleting a custom rule auto-backs it up to File Manager first; mark test/throwaway rules with `testRule: true` to skip backup on deletion.

## Hub Administration

Every tool is gated by two universal masters — **Read** and **Write**, both ON by default. Read tools are blocked when the Read master is OFF ("Read tools are disabled…"); all other (write) tools are blocked when the Write master is OFF ("Write tools are disabled…"). Destructive write tools additionally require `confirm=true` + a backup within 24h. Individual tools or whole gateways can also be disabled below the masters under **Advanced: Per-tool Overrides** (deny-only) — a disabled tool drops from `tools/list`/`hub_search_tools` and returns "…is disabled in Advanced settings (Per-tool Overrides)…" if still called.

### Pre-flight checklist for destructive write operations (the confirm+backup tier)

1. A hub backup must exist within the last 24 hours (`hub_create_backup`)
2. Tell the user what you are about to do
3. Get explicit confirmation
4. Pass `confirm=true` to the tool

For complete safety protocols and tool-specific requirements, see [safety-guide.md](safety-guide.md).

### Dangerous Operations

- `hub_reboot` - 1-3 min downtime, automations stop
- `hub_shutdown` - Powers off completely, needs manual restart
- `hub_delete_device` - No undo, intended for ghost/orphaned devices only
- `hub_call_destructive_ops` - by `target`: radio reset/wipe + firmware (orphans paired devices), network disconnect (WiFi/Ethernet), or cloud disable/enable (stops Alexa/Google, cloud dashboards, subscriptions); no undo
- `hub_delete_item` (via `hub_manage_code`, `type`: "app"/"driver"/"library") - Auto-backs up source first

All of these live in write-bearing gateways (`hub_manage_destructive_ops`, `hub_manage_code`); call the gateway with no args for the full schemas.

## Other Domains

Each domain has its own gateway pair — call the gateway with no args for its sub-tool catalog, or find a tool with `hub_search_tools`:

- **Rooms**: `hub_manage_rooms` / `hub_read_rooms`
- **Diagnostics & logs**: `hub_read_diagnostics` (pure-read), `hub_manage_logs`, `hub_manage_diagnostics`, `hub_manage_radio`
- **Files**: `hub_manage_files` / `hub_read_files` — files live at `http://<HUB_IP>/local/<filename>`
- **Hub variables**: `hub_manage_variables` / `hub_read_variables`
- **Apps, drivers, libraries, bundles, HPM state**: `hub_read_apps_code` (read), `hub_manage_code` (write). Source code is automatically backed up before modify/delete operations.
- **Backups**: `hub_manage_backup` — list, restore, and delete hub-database and code backups (create is the flat core tool `hub_create_backup`)
- **Native rules & classic apps**: `hub_manage_native_rules_and_apps`, `hub_manage_rule_machine`
- **Dashboards**: `hub_manage_dashboards` / `hub_read_dashboards`
- **Modes & HSM**: flat core tools (`hub_list_modes`, `hub_manage_mode`, `hub_set_mode_manager`, `hub_get_hsm_status`, `hub_set_hsm`), alongside `hub_get_info`, `hub_create_backup`, `hub_update_firmware`, and `hub_report_issue`

## Performance Tips

- Use the default `hub_list_devices` summary first (one Devices-page read, no per-device cost); page `format='detailed'` with `limit`/`cursor` in batches of 20-30
- Use `labelFilter` (substring), `capabilityFilter` (exact capability name) and `tagFilter` (start of a tag) for server-side narrowing -- far cheaper than fetching all devices and filtering client-side
- `format='ids'` returns `{deviceIds, count, total}` (cheapest shape, pages with `limit`/`cursor`); `fields=[...]` projects only named fields; only `attributes`/`commands` cost a per-device read
- `hub_list_device_events` default limit 10, max recommended 50
- `hub_get_logs`: 100 log lines by default, `limit: 0` for all; page with `cursor`/`pageSize` and narrow with filters
- Make tool calls one at a time; wait for each to return before sending the next
- Every `tools/call` response is bounded by a 99KB size guard; an oversized response comes back as a `{responseTooLarge: true, ..., suggestion}` envelope — follow the per-tool `suggestion`, or opt into cursor pagination on list tools (`cursor: ""` for the first page, iterate `nextCursor` until absent). A write already ran: the envelope keeps its `success`, `partial` and error text, so read the target back instead of repeating it
- Use `labelFilter`, `capabilityFilter`, `fields`, or pagination to stay under the response-size limit

## On-Demand Reference

`hub_get_tool_guide` serves the single consolidated tool reference directly from the MCP server — always in lockstep with the server you are talking to, and the authoritative source for per-tool detail, wire formats, and worked examples. Pass a `section` key (see the tool's enum) to fetch just the topic you need. The same content is mirrored in the repository as [TOOL_GUIDE.md](https://github.com/kingpanther13/Hubitat-local-MCP-server/blob/main/TOOL_GUIDE.md) for human readers.

For additional reference material bundled with this skill:
- [rule-patterns.md](rule-patterns.md) - Complete rule structure with all trigger, condition, and action types
- [safety-guide.md](safety-guide.md) - Safety protocols and pre-flight checklists
