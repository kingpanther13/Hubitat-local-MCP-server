# Hubitat MCP Server

A native [Model Context Protocol (MCP)](https://modelcontextprotocol.io/) server that runs directly on your Hubitat Elevation hub. Instead of running a separate Node.js server on another machine, this runs natively on the hub itself — with 108 MCP tools (36 on `tools/list` via category gateways, one fewer by default).

> **BETA SOFTWARE**: This project is ~99% AI-generated ("vibe coded") using Claude. It's a work in progress — contributions and [bug reports](https://github.com/kingpanther13/Hubitat-local-MCP-server/issues) are welcome!

## What Is This?

This app lets AI assistants like Claude control your Hubitat smart home through natural language. Just talk to it:

> "Turn on the living room lights"

> "What's the temperature in the bedroom?"

> "Create a rule that turns off all lights at midnight"

> "When motion is detected in the hallway, turn on the hallway light for 5 minutes"

> "When the temperature stays above 78 for 5 minutes, turn on the AC"

> "Turn on outdoor lights at sunset"

> "When the bedroom button is double-tapped, toggle the bedroom lights"

> "What's the hub's health status?"

Behind the scenes, the AI uses MCP tools to control devices, create automation rules, manage rooms, query system state, and administer the hub. The server exposes 108 tools total — 13 core tools are always visible, while the rest are organized behind 23 domain-named gateways to keep the tool list manageable. If your client handles long tool lists well, you can disable the gateways via the **Consolidate tools behind category gateways** setting and every tool is exposed individually instead. (Counts here describe the shipped catalog; the runtime count on `tools/list` varies based on enabled settings.)

## Requirements

- Hubitat Elevation C-7, C-8, or C-8 Pro
- Hubitat firmware: the current stable release. On older firmware, update the hub or use an older release of this server.

## Installation

### Option A: Hubitat Package Manager (Recommended)

If you don't have Hubitat Package Manager (HPM) installed yet, follow the [HPM installation instructions](https://hubitatpackagemanager.hubitatcommunity.com/installing) to set it up first.

Once HPM is installed:

1. Open HPM > **Install**
2. Search for **"MCP"**
3. Select **MCP Rule Server** and install

That's it! HPM will install the parent app and the child app, and notify you when updates are available.

> **Upgrading from 4.6.0 or earlier**: older versions shipped their code as `mcp` libraries in an `mcp_libraries` bundle. The app no longer uses them, but HPM does not remove a bundle, so they stay under **Libraries Code** and **Bundles** as unused code. Delete them when convenient (Libraries Code > each `mcp` library, then Bundles > `mcp_libraries`): the hub's Libraries Code page and `hub_list_libraries` scan every app's source once per installed library, so with the larger inlined app each leftover library adds roughly half a second to that page on a C-8 (19 of them: about 10 s). The app works either way. On 4.6.0 or earlier the Developer-Mode `hub_update_package` tool cannot install 4.7 or later (it expects a bundle); update through HPM once, after which the tool deploys any ref again.

> **Alternate HPM method**: You can also use HPM > **Install** > **From a URL** and paste:
> ```
> https://raw.githubusercontent.com/kingpanther13/Hubitat-local-MCP-server/main/packageManifest.json
> ```

### Option B: Manual Installation

Install the parent app first, then the child app. Use the URLs below: they serve the release build (the parent with all of its library code included), not the source files in the repo tree.

**1. Install the Parent App (MCP Rule Server):**
1. Go to Hubitat web UI > **Apps Code** > **+ New App**
2. Click **Import** and paste this URL:
   ```
   https://raw.githubusercontent.com/kingpanther13/Hubitat-local-MCP-server/bundle-artifacts/branches/main/hubitat-mcp-server.groovy
   ```
3. Click **Import** > **OK** > **Save**
4. Click **OAuth** > **Enable OAuth in App** > **Save**

**2. Install the Child App (MCP Rule):**
1. Go to **Apps Code** > **+ New App**
2. Click **Import** and paste this URL:
   ```
   https://raw.githubusercontent.com/kingpanther13/Hubitat-local-MCP-server/bundle-artifacts/branches/main/hubitat-mcp-rule.groovy
   ```
3. Click **Import** > **OK** > **Save**
4. (No OAuth needed for the child app)

## Quick Start

### 1. Add the App

1. Go to **Apps** > **+ Add User App** > **MCP Rule Server**
2. Select devices you want accessible via MCP
3. Click **Done**
4. Open the app to see your endpoint URLs and manage rules

### 2. Get Your Endpoint URL

The app shows two endpoint URLs:

- **Local Endpoint** — for use on your local network:
  ```
  http://192.168.1.100/apps/api/123/mcp?access_token=YOUR_TOKEN
  ```

- **Cloud Endpoint** — for remote access (requires Hubitat Cloud subscription):
  ```
  https://cloud.hubitat.com/api/YOUR_HUB_ID/apps/123/mcp?access_token=YOUR_TOKEN
  ```

> **Access toggles**: both endpoints are on by default. **Enable local access** and **Enable cloud access** in the app let you turn either off on its own. A disabled endpoint returns HTTP 403 for every request, even with a valid token; turning it back on restores access with the same token and URL.

> **Header auth**: clients that expect bearer-token auth can send the token as an `Authorization: Bearer YOUR_TOKEN` header instead of the `?access_token=` query parameter — the Hubitat platform accepts either. Platform behaviour, verified manually on firmware 2.5.1.135 against both the local endpoint and the cloud relay; the e2e suite pins it on whichever endpoint it targets (the cloud relay in CI).

### 3. Connect Your AI Client

> **Transport**: This server uses **Streamable HTTP** (not SSE or stdio). Your MCP client must support HTTP transport — most do by default.

<details>
<summary><b>Claude Code (CLI)</b></summary>

Add to your MCP settings file (`~/.claude.json` or project `.mcp.json`):

```json
{
  "mcpServers": {
    "hubitat": {
      "type": "http",
      "url": "http://192.168.1.100/apps/api/123/mcp?access_token=YOUR_TOKEN"
    }
  }
}
```

For remote access, use the Hubitat Cloud URL instead.

Alternatively, some people have had luck just simply giving Claude access to its own directory, giving it the URL and asking it to set up its own connection.

</details>

<details>
<summary><b>Claude Desktop</b></summary>

Claude Desktop only launches **stdio** MCP servers from its config file — it does **not** accept a plain `"url"`/`"type": "url"` entry (those are silently ignored). Because this server speaks HTTP, you bridge it to stdio with [`mcp-remote`](https://github.com/punkpeye/mcp-remote), run through [Node.js](https://nodejs.org)'s `npx` on both Windows and macOS. Install Node.js first.

> **Easiest option:** skip the config file entirely and add the server in **Claude.ai** instead (see the *Claude.ai* section below). Connectors you add there automatically show up in Claude Desktop when signed in to the same account — no JSON editing, and it works from any chat.

To edit the config file manually, open Claude Desktop > **Settings** > **Developer** > **Edit Config** (this opens `claude_desktop_config.json`).

> **Windows — Microsoft Store / MSIX install:** the **Edit Config** button opens `%APPDATA%\Claude\claude_desktop_config.json`, but the Store build does **not** read that file (MSIX redirects it to a virtualized copy), so edits there are silently ignored and your server never loads. Edit this file instead:
> ```
> %LOCALAPPDATA%\Packages\Claude_pzs8sxrjxfjjc\LocalCache\Roaming\Claude\claude_desktop_config.json
> ```
> The regular installer (`.exe`) build does use `%APPDATA%\Claude\…`. ([tracking bug](https://github.com/anthropics/claude-code/issues/26073))

Add this block, using your **local** URL (`http://YOUR_HUB_IP/apps/api/123/mcp?access_token=YOUR_TOKEN`) or your **cloud** URL (`https://cloud.hubitat.com/api/YOUR_HUB_ID/apps/123/mcp?access_token=YOUR_TOKEN`). If you already have other MCP servers configured, merge the `hubitat` block into your existing `mcpServers` object instead of pasting over the whole file.

```json
{
  "mcpServers": {
    "hubitat": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote@latest",
        "http://YOUR_HUB_IP/apps/api/123/mcp?access_token=YOUR_TOKEN",
        "--transport",
        "http-only",
        "--protocol",
        "auto",
        "--allow-http"
      ]
    }
  }
}
```

- `--allow-http` is required for the **local** (plain-HTTP) URL. Remove it when using the **cloud** (HTTPS) URL. Plain HTTP sends your access token unencrypted, so use the local URL only on a trusted network.
- `--protocol auto` lets `mcp-remote` use MCP 2026-07-28 with the hub, so any call that needs more than one request (a slow rule, app, driver or device change, a long read) continues automatically instead of showing a generic error. The server supports MCP 2026-07-28 and 2025-11-25; continuation handling for 2025-11-25 clients is frozen, so prefer a 2026-07-28 client.
- To troubleshoot, add `"--debug"` to `args`; `mcp-remote` then writes a verbose log under `~/.mcp-auth/` (`%USERPROFILE%\.mcp-auth\` on Windows). That log includes your full connect URL and access token, so redact it before sharing.

> **Previously used `mcp-proxy` (`uvx`)?** Replace that block with the one above. `mcp-proxy` is no longer recommended. It has multiple compatibility issues, does not support many of the servers features, and does not support MCP 2.0. See [#373](https://github.com/kingpanther13/Hubitat-local-MCP-server/issues/373).

Save the file, then fully restart Claude Desktop (Quit from the system tray / menu bar — closing the window is not enough). The Hubitat tools appear under the tools (🔨) icon.

</details>

<details>
<summary><b>Claude.ai (Connectors)</b></summary>

Claude.ai supports MCP servers through **Connectors**:

1. Go to [claude.ai](https://claude.ai) > **Settings** > **Connectors**
2. Add a new connector with your Hubitat endpoint URL
3. Use the **Cloud Endpoint** URL for remote access, or use a Cloudflare Tunnel URL

With Hubitat Cloud, you can control your smart home from claude.ai anywhere — no local setup required!

> **Tip:** a connector added in Claude.ai also shows up automatically in **Claude Desktop** when you're signed in to the same account — so this is the easiest way to get Hubitat into Claude Desktop without editing any config file, and it works from any chat thread.

**NOTE**: when connecting on claude.ai, you will see a message stating "Couldn't reach the MCP server. You can check the server URL and verify the server is running. If this persists, share this reference with support: "ofid_1234"".

This is a known bug with Claude.ai's UI. Click on "configure" after you see this message and you will find that you are actually connected. Try asking claude to check the health of your Hubitat in a chat, and you will see it work its magic!

</details>

<details>
<summary><b>Other AI Services</b></summary>

Any AI service that supports MCP servers via HTTP URL can use this server. Use either:

- **Hubitat Cloud URL** — no additional setup needed with a Hubitat Cloud subscription
- **Cloudflare Tunnel** — for free self-hosted remote access (see [Remote Access](#remote-access-options))

</details>

## Agent Skill for Claude.ai (Optional)

An **Agent Skill** is a knowledge pack that teaches Claude best practices for using this MCP server — device safety protocols, rule creation patterns, tool usage tips, and more. It's not required (Claude works fine without it), but it helps Claude make better decisions, especially around safety-critical operations like device authorization and hub admin tools.

**To install:**
1. Download the `agent-skill/hubitat-mcp/` folder from this repository
2. Zip it so the folder is the root: `hubitat-mcp.zip` > `hubitat-mcp/` > `SKILL.md`, etc.
3. Go to [claude.ai](https://claude.ai) > **Settings** > **Features** > **Skills**
4. Upload the zip file

The skill works alongside the MCP connector — the connector gives Claude the tools, and the skill teaches Claude how to use them well.

> **For Claude Code users**: You can also copy the skill folder to `~/.claude/skills/hubitat-mcp/` for automatic loading.

## Remote Access Options

<details>
<summary><b>Option 1: Hubitat Cloud (Easiest)</b></summary>

If you have a [Hubitat Cloud](https://hubitat.com/pages/remote-admin) subscription:

1. The cloud endpoint URL is shown directly in the app
2. Use that URL in your MCP client configuration
3. No additional setup required!

</details>

<details>
<summary><b>Option 2: Cloudflare Tunnel (Free, Self-Hosted)</b></summary>

For free remote access without a Hubitat Cloud subscription:

1. Install [cloudflared](https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/)
2. Create a tunnel:
   ```yaml
   # cloudflared config.yml
   ingress:
     - hostname: hubitat-mcp.yourdomain.com
       service: http://YOUR_HUB_IP:80
     - service: http_status:404
   ```
3. Use your tunnel URL:
   ```
   https://hubitat-mcp.yourdomain.com/apps/api/123/mcp?access_token=YOUR_TOKEN
   ```

</details>

---

## Features

### MCP Tools (108 total — 36 on tools/list, one fewer by default)

The server has 108 tools total. To keep the MCP `tools/list` manageable, **13 core tools** are always visible and the remaining tools are organized behind **23 domain-named gateways** (8 read-only `hub_read_*` gateways + 15 write-bearing `hub_manage_*` gateways). With the legacy engine shown, the AI sees 36 items on `tools/list` (13 + 23 gateways). A tool may appear under more than one gateway — read tools inside a mixed `hub_manage_*` gateway are also surfaced in a pure-read `hub_read_*` gateway. Each gateway's description includes tool summaries (always visible to the AI), and calling a gateway with no arguments returns full parameter schemas on demand.

Ten of these tools (the eight `hub_*_custom_rule` tools, `hub_list_captured_states` and `hub_delete_captured_state`) and the `hub_manage_custom_rules` gateway belong to the [legacy custom rule engine](#legacy-custom-rule-engine) and are hidden by default, so a default install lists one gateway, and one item, fewer.

#### Core Tools (13) — Always visible on tools/list

<details>
<summary><b>System</b> (7) — Hub modes, HSM, settings, and info</summary>

| Tool | Description |
|------|-------------|
| `hub_get_info` | Comprehensive hub info: hardware, health, MCP stats. PII (name, IP, location) is always included; with the Read master OFF the call is refused |
| `hub_list_modes` | List location modes (with the active one) + Mode Manager state |
| `hub_manage_mode` | Create, rename, delete, or activate a location mode (`action` enum; delete needs `confirm`) |
| `hub_set_mode_manager` | Pick which Mode Manager runs (builtIn/legacy/app/none) + update its per-mode conditions |
| `hub_get_hsm_status` | Get Hubitat Safety Monitor (HSM) arm status, active alert and last alert |
| `hub_set_hsm` | Arm or disarm HSM, or send it another command |
| `hub_set_system_settings` | Set hub-global settings: name, time zone, latitude/longitude, zip, temperature scale, TTS voice, time and date format, mDNS name, admin-UI dark mode, scheduled Bonjour restart, network config (static IP / DHCP / DNS / Ethernet mode / WiFi), UI access limits and UI HTTPS; also dismisses a hub alert. A timeZone change needs no reboot, though the hub's settings page recommends one; a network change can disconnect the hub, and access limits or HTTPS can cut off browsers and LAN clients; all four need `confirm` |

</details>

<details>
<summary><b>Virtual Devices</b> (1) — MCP-managed virtual devices</summary>

| Tool | Description |
|------|-------------|
| `hub_manage_virtual_device` | Create or delete an MCP-managed virtual device (`action`: "create", "delete") -- supports built-in `deviceType` OR `customDriver={namespace, name}` (Write master). To list MCP-managed virtual devices with states, use `hub_list_devices` with `scope='owned'`. |

</details>

<details>
<summary><b>Hub Utilities</b> (3) — Backup, updates, and diagnostics</summary>

| Tool | Description |
|------|-------------|
| `hub_create_backup` | Create a hub database, full local or cloud backup (destructive tools require a local one within 24 hours) |
| `hub_update_firmware` | Install the hub's pending platform/firmware update (version/update reads fold into `hub_get_info`) |
| `hub_report_issue` | Generate comprehensive diagnostic report |

</details>

<details>
<summary><b>Reference</b> (2)</summary>

| Tool | Description |
|------|-------------|
| `hub_get_tool_guide` | Full tool reference from the MCP server itself |
| `hub_search_tools` | Search all tools by keywords (BM25 ranking); returns matches with their gateway location |

</details>

#### Gateway Tools (23) — Each gateway proxies multiple tools

Call a gateway with no arguments to see full parameter schemas. Call with `tool='<name>'` and `args={...}` to execute a specific tool. Gateways split into 8 read-only `hub_read_*` gateways (every sub-tool is read-only) and 15 write-bearing `hub_manage_*` gateways (mixed read+write or write-only). A tool may be listed in more than one gateway — reads inside a mixed `hub_manage_*` gateway are also surfaced in a `hub_read_*` gateway.

##### Read-only gateways (8)

<details>
<summary><b>hub_read_apps_code</b> (9) — App/driver/library listing, source, backups, and HPM (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_apps` | List apps on the hub. `scope='types'` lists installed app types (code); `scope='instances'` enumerates all app instances (built-in + user) with parent/child tree, filterable by builtin/user/disabled/parents/children. |
| `hub_list_drivers` | List all installed drivers on the hub |
| `hub_get_source` | Get Groovy source code for an app, driver, or library (`type`: "app", "driver", "library"; `id`). Supports chunked reading via `offset`/`length`. |
| `hub_list_libraries` | List all installed Groovy libraries (id, name, namespace, version, last save time, and the apps and drivers that use each) |
| `hub_list_bundles` | List installed code bundles — the Bundles page, distinct from Libraries Code (id, name, namespace, contents) |
| `hub_list_backups` | List auto-created code and rule backups, and the hub's own backups |
| `hub_get_backup` | Get source from a backup |
| `hub_get_app_config` | Read an installed app's configuration page (Rule Machine, Room Lighting, Basic Rules, HPM, etc.) — sections, inputs, values, and the pages it links to (`page.hrefs`); read a linked page with `pageName`; `includeStatus=true` adds the app's state, event subscriptions and scheduled jobs. Read-only. Read master. |
| `hub_list_hpm_packages` | List all packages tracked by HPM — name, version, beta flag, author, and full component inventory (apps and drivers with heIDs, bundles, files). Top-level `count` and echoed `hpmAppId`. Auto-discovers HPM's app ID. Pass `includeDrift=true` to also cross-reference HPM-tracked packages against installed apps and drivers (surfacing missing-required components, orphan apps, and orphan drivers under a `drift` key; optional `packageFilter` substring; when a code registry cannot be read the list still returns and `drift` holds `success: false` with the error). Read master. |

`hub_get_app_config` and `hub_list_hpm_packages` are gated by the Read master (ON by default). HPM itself must be installed on the hub.

</details>

<details>
<summary><b>hub_read_devices</b> (5) — Query devices (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_devices` | List devices from the hub's Devices page list: filters (label, capability, room, tag, state, disabled, stale, changedSince), formats (summary/detailed/ids/context), field projection, cursor pages; `scope='all'` every hub device, `scope='owned'` this app's virtual devices; `deviceIds` limits the listing to those devices (ids not found come back in `deviceIdsNotFound`), and adding `waitFor` (1-20 `deviceIds`, `mode` all/any) blocks until the devices reach a value, returning a `waitFor` block with `converged`, `convergedCount` and per-device `{deviceId, finalValue, matched}` |
| `hub_get_device` | Full device details: attributes, commands, capabilities; `mode='details'` with the relationships section lists every app that uses the device. Pass `waitFor` (`attribute` plus `expectedValue` or `expectedValues`, optional `comparator`, `stableForMs`, `timeoutMs`, `pollIntervalMs`; summary mode only) to block-poll one attribute until it matches or times out: `timeoutMs` in MILLISECONDS (default 5000ms = 5 seconds, max 60000ms); `comparator` (eq/ne/gt/gte/lt/lte/between) and `stableForMs` (debounce) refine the match. The result's `waitFor` block reports `converged`, `finalValue`, `elapsedMs`, `polledCount`, plus `timedOut` (or `nonNumericAttribute` for a numeric comparator on a non-numeric value) when it did not match; a wait that does not converge is not a tool error. Waiting BLOCKS the MCP request; prefer event-driven flows when available |
| `hub_list_device_events` | Recent events for a device. Add `hoursBack` for a relative window (up to 7 days) or `since` for an absolute bookmark (events after an exact timestamp; round-trip a returned `date`); the response echoes `sinceMode` (`explicit`/`relative`) and the bounding field (`since` or `hoursBack`). Pass `cursor: ''` to page, then each returned `nextCursor`. Omit `deviceId` for mode/HSM/hub-variable/sendLocationEvent location events. |
| `hub_get_compatible_devices` | Search Hubitat's official compatible-device catalog (brands/models + their Hubitat driver) by `query`/`brand`/`protocol`/`deviceType`; paginated (`cursor`). `includeInstructions=true` adds join/exclude/factory-reset steps. Reference catalog only — NOT your installed devices. |
| `hub_get_hub_mesh` | Read Hub Mesh — Hubitat's hub-to-hub device and variable sharing between hubs on the same LAN (NOT the Z-Wave/Zigbee radio mesh, which is `hub_get_radio_details`). Returns enabled state, the peer hubs, full-sync interval and always-fetch switch, the peer whose modes this hub follows, and the shared/linked device + hub-variable lists. Unshared devices and local hub variables come back as counts only; `includeToken=true` also returns this hub's own mesh auth token, and `cursor` pages the lists. |

</details>

<details>
<summary><b>hub_read_diagnostics</b> (6) — Logs page, diagnostics, metrics, memory, radio details (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_get_logs` | Read one tab, or a list of tabs, of the hub's Logs page with the hub's own field names (`mode`: `past` log history (default), `devices`/`apps` runtime stats, `cloudCalls`, `locationEvents`, `hubEvents` (reboots, backups, low memory), `scheduledJobs`, `runningJobs`, `hubActions`), or the MCP log (`mode='mcp'`) and its status (`mode='status'`). For `past` and `mcp`, `minLevel` keeps a level and above and `summary=true` counts entries instead of listing them. For `past` and the stats, job and hub-action tabs, `fresh=true` reuses a cached read only if it is under about 5 s old. Jobs, running jobs and hub actions name their owner app or device when the hub links one (system jobs have none). |
| `hub_get_metrics` | Retrieve hub metrics (memory, temperature, database size, CPU load, optional database table row counts) with CSV trend history (read-only by default; does not record a new snapshot) |
| `hub_get_memory_history` | Free OS memory and CPU load history with summary stats (Read master) |
| `hub_get_device_health` | The hub's Troubleshooting Center findings (silent devices, low battery) and network probes (ping, gateway ping, traceroute, speedtest) |
| `hub_get_radio_details` | Radio info — Z-Wave (firmware, devices), Zigbee (channel, PAN ID, devices), Matter (fabric, devices) or Thread (state, channel, border routers). `radio`: "zwave", "zigbee", "matter" or "thread"; omit for Z-Wave + Zigbee. |
| `hub_list_captured_states` | List saved device state snapshots (legacy engine, hidden by default) |

Monitoring tools are gated by the Read master (ON by default). The network config read is available through `hub_get_info` (`includeNetwork=true`); the automatic-backup schedule is included in `hub_list_backups` (hub scopes).

</details>

<details>
<summary><b>hub_read_files</b> (2) — Hub File Manager (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_files` | List files in File Manager (optional `filter` name substring) |
| `hub_read_file` | Read a file's contents |

</details>

<details>
<summary><b>hub_read_rooms</b> (2) — Room listing (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_rooms` | List all rooms with IDs, names, and device ids |
| `hub_get_room` | Read one room by `roomId` with its devices and their current states |

</details>

<details>
<summary><b>hub_read_rules</b> (5) — Rule introspection (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_get_custom_rule` | Full custom-engine rule details (triggers, conditions, actions). Omit `ruleId` to list all custom-engine rules with status; pass `detailed=true` for comprehensive diagnostics on a specific rule. Legacy engine, hidden by default. |
| `hub_test_custom_rule` | Dry-run a custom-engine rule without executing actions. Legacy engine, hidden by default. |
| `hub_list_rules` | List the Rule Machine 5.x rules (via the official `hubitat.helper.RMUtils` API) and the Visual Rules, with each rule's `kind` and live status (Button Rules: `hub_list_apps`) |
| `hub_get_rule` | Read one Rule Machine rule, Button Rule or Basic Rule without opening its page: its health (broken state and broken rows by native id, paused/stopped, private boolean, disabled actions, block structure and live subscription/job counts) and, for a Rule Machine 5.1 rule or Button Rule, its actions, conditions, triggers, expressions, settings and local variables; a Basic Rule's settings. Any other app returns its health alone. |
| `hub_get_visual_rule` | Read one Visual Rules Builder rule: name, paused, activation and its JSON document. |

</details>

<details>
<summary><b>hub_read_variables</b> (2) — Hub variable reads (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_variables` | List all hub variables (type, connector, Hub Mesh sharing), plus legacy rule-engine variables while that engine is shown |
| `hub_get_variable` | Get a variable value and metadata; `includeDependents=true` also lists the apps that reference a hub variable (in-use registry) |

</details>

<details>
<summary><b>hub_read_dashboards</b> (2) — Easy and legacy Hubitat® Dashboard reads (read-only)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_dashboards` | List Easy and legacy Hubitat® Dashboards (id, name, type) |
| `hub_get_dashboard` | Get one dashboard in full by `dashboardId` (Easy config, or a legacy dashboard's devices and tile layout) |

</details>

##### Write-bearing gateways (15)

<details>
<summary><b>hub_manage_custom_rules</b> (8) — Custom rule administration (legacy, hidden by default)</summary>

| Tool | Description |
|------|-------------|
| `hub_get_custom_rule` | Full custom-engine rule details (triggers, conditions, actions). Omit `ruleId` to list all custom-engine rules with status; pass `detailed=true` for comprehensive diagnostics on a specific rule. (Also in `hub_read_rules`.) |
| `hub_create_custom_rule` | Create a new custom-engine automation rule (separate from native Rule Machine) |
| `hub_update_custom_rule` | Update custom-engine rule triggers, conditions, actions, or enabled state (`enabled=true/false`) |
| `hub_delete_custom_rule` | Permanently delete a custom-engine rule (auto-backs up first) |
| `hub_test_custom_rule` | Dry-run a custom-engine rule without executing actions (also in `hub_read_rules`) |
| `hub_export_custom_rule` | Export custom-engine rule to JSON and persist it to File Manager via saveAs (write) |
| `hub_import_custom_rule` | Import custom-engine rule from exported JSON |
| `hub_clone_custom_rule` | Clone an existing custom-engine rule (starts disabled) |

</details>

<details>
<summary><b>hub_manage_devices</b> (10) — Control and query devices</summary>

| Tool | Description |
|------|-------------|
| `hub_call_device_command` | Send a command (on, off, setLevel, etc.) to one device — or to several at once with `commands` (max 20 `{deviceId, command, parameters?}` entries, mutually exclusive with `deviceId`/`command`, no `waitFor`): one round trip instead of N, which is most of the wall-clock time of a multi-device intent. Entries are independent; a bad one is reported in its own `results[]` slot without abandoning the rest, and malformed input is rejected before anything is sent. Batch entries carry no `state` snapshot — confirm the devices that share a target state in one further call to `hub_list_devices` with `deviceIds` + `waitFor`. For a set you command repeatedly a group or scene is better still; `commands` is for the ad-hoc set nobody defined in advance.<br>Single-device: returns an immediate post-dispatch `state` snapshot ({attr: {value, timestamp}}) that may show the prior or resulting value; pass `waitFor` to block-poll and check `waitFor.converged` to confirm the resulting state (`waitFor` supports `comparator` (eq/ne/gt/gte/lt/lte/between) + `stableForMs` debounce; a bad spec is rejected before the command fires) |
| `hub_call_device_swap` | Exchange two devices so the apps/rules on one run on the other's hardware (the hub's own Swap Device; the two must share a function) |
| `hub_call_device_replace` | Replace a dead/failing device's hardware while KEEPING its id + all app/rule references (re-points to `newDeviceId`; `listOptions=true` reads compatible candidates). Distinct from swap, which keeps both devices and exchanges their identities |
| `hub_update_device` | Change a device's settings: Device Info `fields` (label, room, tags, driver, ...), driver `preferences`, assistants, enabled |
| `hub_create_device` | Create a device from a driver-type id (`deviceTypeId` from `hub_list_drivers(include='all')`); for LAN/integration/software drivers, NOT radio hardware (pair those). Also links a device a Hub Mesh peer shares (`meshSourceHubId` + `meshSourceDeviceId`) and lists and imports MQTT devices (`mqttRead`, `mqttImport`). Requires `confirm=true`, except `mqttRead`. |
| `hub_list_devices` | List devices from the hub's Devices page list: filters (label, capability, room, tag, state, disabled, stale, changedSince), formats (summary/detailed/ids/context), field projection, cursor pages; `scope='all'` every hub device, `scope='owned'` this app's virtual devices; `deviceIds` limits the listing to those devices (ids not found come back in `deviceIdsNotFound`), and adding `waitFor` (1-20 `deviceIds`, `mode` all/any) blocks until the devices reach a value, returning a `waitFor` block with `converged`, `convergedCount` and per-device `{deviceId, finalValue, matched}` (also in `hub_read_devices`) |
| `hub_get_device` | Full device details: attributes, commands, capabilities, and the apps that use the device. Pass `waitFor` (`attribute` plus `expectedValue` or `expectedValues`, optional `comparator`, `stableForMs`, `timeoutMs`, `pollIntervalMs`; summary mode only) to block-poll one attribute until it matches or times out: `timeoutMs` in MILLISECONDS (default 5000ms = 5 seconds, max 60000ms); `comparator` (eq/ne/gt/gte/lt/lte/between) and `stableForMs` (debounce) refine the match. The result's `waitFor` block reports `converged`, `finalValue`, `elapsedMs`, `polledCount`, plus `timedOut` (or `nonNumericAttribute` for a numeric comparator on a non-numeric value) when it did not match; a wait that does not converge is not a tool error. Waiting BLOCKS the MCP request; prefer event-driven flows when available (also in `hub_read_devices`) |
| `hub_list_device_events` | Recent events for a device. Add `hoursBack` for a relative window (up to 7 days) or `since` for an absolute bookmark (events after an exact timestamp; round-trip a returned `date`); the response echoes `sinceMode` (`explicit`/`relative`) and the bounding field (`since` or `hoursBack`). Pass `cursor: ''` to page, then each returned `nextCursor`. Omit `deviceId` for mode/HSM/hub-variable/sendLocationEvent location events. (also in `hub_read_devices`) |
| `hub_get_hub_mesh` | Read Hub Mesh config: enabled state, peer hubs, shared/linked devices + hub variables, sync interval, mode-following hub; `cursor` pages the lists, `includeToken` adds this hub's token (also in `hub_read_devices`) |
| `hub_update_hub_mesh` | Change Hub Mesh settings: `enabled` (⚠️ needs a hub reboot to take effect), `fullRefreshInterval` (seconds, 0 = never), `modeHubId` (follow a peer hub's modes, or `'none'` for local modes), and `peerHubId`+`peerToken` (store a peer's mesh auth token, needed when that peer has UI login security). `alwaysFetchOnFullRefresh` switches the hub's always-fetch option. Also runs `refreshNow` (full sync), `reconnect`, `regenerateToken`, and `migrateLinkedDevices` (repoint linked devices after restoring one hub's backup onto another); the last two need `confirm` and a recent backup. Hubs on the same LAN find each other, and this tool does not add one by IP address; per-DEVICE sharing is `hub_update_device` (`fields.meshEnabled`/`fields.meshFullSync`) |

</details>

<details>
<summary><b>hub_manage_variables</b> (7) — Hub variables</summary>

| Tool | Description |
|------|-------------|
| `hub_list_variables` | List all hub variables (type, connector, Hub Mesh sharing), plus legacy rule-engine variables while that engine is shown (also in `hub_read_variables`) |
| `hub_get_variable` | Get a variable value and metadata; `includeDependents=true` lists the apps that reference it — a pre-delete/rename preview; `includeHistory=true` adds its changes from the last 24 hours (also in `hub_read_variables`) |
| `hub_set_variable` | Set a variable value (the hub checks it against the type), add to a Number/Decimal hub variable, rename a hub variable, share it over Hub Mesh, or link a linked one to another source |
| `hub_create_variable` | Create a new hub variable |
| `hub_delete_variable` | Permanently delete a hub variable (DESTRUCTIVE) |
| `hub_create_connector` | Create a virtual-device connector for a hub variable |
| `hub_delete_connector` | Remove the connector device for a hub variable |

</details>

<details>
<summary><b>hub_manage_rooms</b> (5) — Room management</summary>

| Tool | Description |
|------|-------------|
| `hub_list_rooms` | List all rooms with IDs, names, and device ids (also in `hub_read_rooms`) |
| `hub_get_room` | Read one room by `roomId` with its devices and their current states (also in `hub_read_rooms`) |
| `hub_create_room` | Create a new room, optionally with devices (Write master + confirm) |
| `hub_delete_room` | Permanently delete a room by `roomId` (Write master + confirm) |
| `hub_update_room` | Rename a room and/or replace its device list, by `roomId` (Write master + confirm) |

</details>

<details>
<summary><b>hub_manage_destructive_ops</b> (4) — Destructive hub operations</summary>

| Tool | Description |
|------|-------------|
| `hub_reboot` | Reboot the hub (1-3 min downtime) |
| `hub_shutdown` | Power OFF the hub (requires physical restart) |
| `hub_delete_device` | Permanently delete a device (**no undo**); `review` shows what the delete affects, a device apps use needs `acknowledgeAppsUsing`, and one a protected app uses or owns is refused. This server's own virtual devices are deleted with `hub_manage_virtual_device` |
| `hub_call_destructive_ops` | Destructive hub operations by `target`: radio reset/wipe (zwave/zigbee/matter/thread) + firmware (zwave/zigbee), network disconnect (WiFi/Ethernet), or cloud-controller disable/enable (**no undo / disconnects**) |

All operations are disruptive. These tools are gated by the Write master (ON by default) and enforce a **three-layer safety gate**: Write master enabled + hub backup within 24 hours + explicit `confirm=true`.

</details>

<details>
<summary><b>hub_manage_code</b> (10) — Install, update, delete apps/drivers/libraries/bundles</summary>

| Tool | Description |
|------|-------------|
| `hub_create_app` | Install new app from Groovy source or File Manager file (`source` or `sourceFile`). Verifies install succeeded. |
| `hub_create_driver` | Install new driver from Groovy source or File Manager file (`source` or `sourceFile`). Bulk mode: `installs=[{sourceFile},...]`. Verifies each install succeeded. |
| `hub_update_app` | Modify existing app code (source, sourceFile, or resave), and/or enable OAuth on it |
| `hub_update_driver` | Modify existing driver code (single-driver or bulk `updates` array) |
| `hub_delete_item` | Permanently delete an app, driver, or library (`type`: "app", "driver", "library"; auto-backs up first) |
| `hub_create_library` | Install new Groovy library (#include namespace.Name) |
| `hub_update_library` | Modify existing library code |
| `hub_install_bundle` | Install a code bundle (.zip) from a URL the HPM way — unpacks into Libraries/Apps/Drivers Code and returns the new bundle's id |
| `hub_delete_bundle` | Delete an installed code bundle by id; its code stays in Code unless `deleteCode=true`, which backs up and deletes the delivered apps/drivers/libraries (code still in use is kept and reported) |
| `hub_export_bundle` | Export an installed bundle's .zip to the hub File Manager (downloadable at `/local/<fileName>`) |

Source code is automatically backed up before any modify/delete operation.

</details>

<details>
<summary><b>hub_manage_backup</b> (4) — List, restore, and delete backups</summary>

| Tool | Description |
|------|-------------|
| `hub_list_backups` | List backups. Default `scope=source` lists auto-created code and rule backups; `scope=hub_local`/`hub_cloud`/`hub`/`all` lists whole-hub database backups and the automatic-backup schedule (cloud password never returned) (also in `hub_read_apps_code`) |
| `hub_get_backup` | Retrieve source from a code backup (also in `hub_read_apps_code`) |
| `hub_restore_backup` | Restore an app, driver or library to its backed-up version. Rule and app snapshots (incl. Visual Rules) restore in place or recreate a deleted rule or app, except an app type the hub can neither export nor add from a restore: add that one again and set its settings from the backup. The `hub_local`, `hub_cloud` and `hub_uploaded` scopes restore the whole hub database and reboot the hub. |
| `hub_delete_backup` | Delete a whole-hub database backup (`scope`: hub_local or hub_cloud) |

Whole-hub backup *creation* is the flat core tool `hub_create_backup`.

</details>

<details>
<summary><b>hub_manage_logs</b> (3) — The Logs page, the MCP log, and log configuration</summary>

| Tool | Description |
|------|-------------|
| `hub_get_logs` | Read one tab, or a list of tabs, of the hub's Logs page with the hub's own field names (`mode`: `past` log history (default), `devices`/`apps` runtime stats, `cloudCalls`, `locationEvents`, `hubEvents` (reboots, backups, low memory), `scheduledJobs`, `runningJobs`, `hubActions`), or the MCP log (`mode='mcp'`) and its status (`mode='status'`). For `past` and `mcp`, `minLevel` keeps a level and above and `summary=true` counts entries instead of listing them. For `past` and the stats, job and hub-action tabs, `fresh=true` reuses a cached read only if it is under about 5 s old. Jobs, running jobs and hub actions name their owner app or device when the hub links one (system jobs have none). (also in `hub_read_diagnostics`) |
| `hub_delete_logs` | Clear the MCP log (`mode='mcp'`); delete the hub's past logs (`mode='past'`, `confirm=true`; the hub writes no new past-log rows until it reboots, and the MCP log, rebuilt from the past log, loses every entry written before that reboot; `hub_reboot(confirm=true, purgeLogs=true)` clears them and keeps logging); delete one scheduled job like the Delete button on the Logs page (`mode='scheduledJobs'`, `jobId`, `confirm=true`) or every job of one app or device (`appId` or `deviceId` instead of `jobId`; reports the hub's answer for each job); or reset every app's runtime statistics, the busy time the per-app load limiter counts (`mode='appRuntimeStats'`, `confirm=true`; returns this app's App Stats row before and after), or every device's (`mode='deviceRuntimeStats'`, `confirm=true`) |
| `hub_set_log_level` | Set MCP log level (debug/info/warn/error) |

Read tools are gated by the Read master; the delete and set-level writes by the Write master (both ON by default).

</details>

<details>
<summary><b>hub_manage_diagnostics</b> (7) — Diagnostics, memory, radio details, and state capture</summary>

| Tool | Description |
|------|-------------|
| `hub_get_metrics` | Retrieve hub metrics (memory, temperature, database size, CPU load, optional database table row counts) with CSV trend history (read-only by default; pass `recordSnapshot=true` to also record a new snapshot). (also in `hub_read_diagnostics`) |
| `hub_get_memory_history` | Free OS memory and CPU load history with summary stats (Read master) (also in `hub_read_diagnostics`) |
| `hub_call_gc` | Force a Java garbage collection; `freeJavaKB` in `hub_get_memory_history` shows the effect (Write master) |
| `hub_get_device_health` | The hub's Troubleshooting Center findings (silent devices, low battery) and network probes (ping, gateway ping, traceroute, speedtest) (also in `hub_read_diagnostics`) |
| `hub_get_radio_details` | Radio info — Z-Wave (firmware, devices), Zigbee (channel, PAN ID, devices), Matter (fabric, devices) or Thread (state, channel, border routers). `radio`: "zwave", "zigbee", "matter" or "thread"; omit for Z-Wave + Zigbee. (also in `hub_read_diagnostics`, `hub_manage_radio`) |
| `hub_list_captured_states` | List saved device state snapshots (legacy engine, hidden by default; also in `hub_read_diagnostics`) |
| `hub_delete_captured_state` | Delete a captured device state snapshot. Omit `stateId` to delete all snapshots. Legacy engine, hidden by default. |

</details>

<details>
<summary><b>hub_manage_radio</b> (6) — Z-Wave, Zigbee, Matter, and Thread radio administration</summary>

| Tool | Description |
|------|-------------|
| `hub_get_radio_details` | Radio info — Z-Wave (firmware, devices), Zigbee (channel, PAN ID, devices), Matter (fabric, devices) or Thread (state, channel, border routers). `radio`: "zwave", "zigbee", "matter" or "thread"; omit for Z-Wave + Zigbee. (also in `hub_read_diagnostics`, `hub_manage_diagnostics`) |
| `hub_set_zwave` | Configure Z-Wave radio settings |
| `hub_call_zwave` | Z-Wave radio operations including network repair, SmartStart add/edit/delete and radio reboot via `action` |
| `hub_set_zigbee` | Configure Zigbee radio settings |
| `hub_call_zigbee` | Zigbee radio reboot, network rebuild, trust center key clear (needs `confirm`), or device pairing start/status/stop via `action` |
| `hub_call_matter` | Matter radio operations via `action`, including reinstall and unpair (both need `confirm`), and the Thread radio's `thread_` actions: enable/disable, channel, network create/join/leave, log snapshot, border router discovery |

Non-destructive radio operations. Destructive radio ops (reset/wipe, firmware update) — along with network disconnects and cloud-controller disable — live in `hub_manage_destructive_ops` as `hub_call_destructive_ops`. Read tools are gated by the Read master; writes by the Write master (both ON by default).

</details>

<details>
<summary><b>hub_manage_files</b> (4) — Hub File Manager</summary>

| Tool | Description |
|------|-------------|
| `hub_list_files` | List files in File Manager (optional `filter` name substring; also in `hub_read_files`) |
| `hub_read_file` | Read a file's contents (also in `hub_read_files`) |
| `hub_write_file` | Create or update a file (auto-backs up existing) |
| `hub_delete_file` | Delete a file (takes a backup copy first when possible) |

Write/delete require the Write master + confirm + a recent backup.

</details>

<details>
<summary><b>hub_manage_rule_machine</b> (8) — Rule authoring (Rule Machine + Visual Rules Builder) and RM runtime control</summary>

| Tool | Description |
|------|-------------|
| `hub_set_rule` | Read, create, update or use native RM editor forms. Omit operation for help; unconfirmed writes return argument schemas. |
| `hub_list_rules` | List the Rule Machine 5.x rules (via the official `hubitat.helper.RMUtils` API) and the Visual Rules, with each rule's `kind` and live status (Button Rules: `hub_list_apps`; also in `hub_read_rules`) |
| `hub_call_rule` | Run the actions of one or more rules, or stop, start, pause or resume them, through each rule's own page buttons (`ruleId` takes an id or an array; `action` (required): "actions"/"stop"/"start"/"pause"/"resume"; a Visual Rule takes actions, pause and resume) |
| `hub_set_rule_private_boolean` | Set the private boolean of one or more RM rules (`ruleId` takes an id or an array) |
| `hub_get_rule` | Read one Rule Machine rule, Button Rule or Basic Rule without opening its page: its health (broken state and broken rows by native id, paused/stopped, private boolean, disabled actions, block structure and live subscription/job counts) and, for a Rule Machine 5.1 rule or Button Rule, its actions, conditions, triggers, expressions, settings and local variables; a Basic Rule's settings. Any other app returns its health alone. (also in `hub_read_rules`) |
| `hub_delete_native_app` | Delete any classic native app incl. RM rules and Visual Rules (auto-snapshot first; refuses an app with child apps or devices unless `force=true`; `stateOnly=true` clears only its stored state; also in `hub_manage_native_rules_and_apps`) |
| `hub_get_visual_rule` | Read one Visual Rules Builder rule: name, paused, activation and its JSON document (also in `hub_read_rules`) |
| `hub_set_visual_rule` | Create, replace or rename a Visual Rules Builder rule from the hub's own rule document; the hub checks it before it is saved, so a refused edit leaves the rule as it was and a refused create leaves nothing behind. Delete with `hub_delete_native_app`. |

Reads (`hub_list_rules`, `hub_get_rule`, `hub_get_visual_rule`) are gated by the Read master; the writes by the Write master (both ON by default). Confirmed `hub_set_rule` writes, `hub_delete_native_app` and `hub_set_visual_rule` additionally require `confirm=true` + a backup within 24h.

</details>

<details>
<summary><b>hub_manage_native_rules_and_apps</b> (11) — Rule Machine interop (RMUtils) + native CRUD on any classic SmartApp (RM, Room Lighting, Button Controllers, Basic Rules, Notifier, etc.)</summary>

| Tool | Description |
|------|-------------|
| `hub_list_rules` | List the Rule Machine 5.x rules (via the official `hubitat.helper.RMUtils` API) and the Visual Rules, with each rule's `kind` and live status (Button Rules: `hub_list_apps`; also in `hub_read_rules`) |
| `hub_call_rule` | Run the actions of one or more rules, or stop, start, pause or resume them, through each rule's own page buttons (`ruleId` takes an id or an array; `action` (required): "actions"/"stop"/"start"/"pause"/"resume"; a Visual Rule takes actions, pause and resume) |
| `hub_set_rule_private_boolean` | Set the private boolean of one or more RM rules (`ruleId` takes an id or an array) |
| `hub_set_rule` | Read, create, update or use native RM editor forms. Omit operation for help; unconfirmed writes return argument schemas. |
| `hub_set_native_app` | Create, update or drive the native forms of every other classic app, user and community apps included, group child apps, change a user app's type, write Climate Scheduler settings, or turn a room's Room Occupancy Lighting on or off (`operation`: create/update/form/group/set_type/config). Omit operation for help; unconfirmed writes return argument schemas. |
| `hub_set_app_disabled` | Enable or disable an installed app without deleting it. |
| `hub_delete_native_app` | Delete a classic native app (auto-snapshot to File Manager before deleting; refuses one with child apps or devices unless `force=true`), or clear only its stored state with `stateOnly=true`. |
| `hub_clone_native_app` | Clone an existing classic SmartApp with the hub's own export and import (deep: child apps + pause state copy, and a stopped rule's copy runs; `stageDisabled` disables it right after it is created). Returns the new app's id as `newAppId`. |
| `hub_export_native_app` | Export a classic SmartApp to JSON, also to File Manager with `saveAs` (round-trippable with `hub_import_native_app`). |
| `hub_import_native_app` | Import previously-exported app JSON into a new instance (keeps the original's pause state, so a paused rule's copy is enabled and paused, and a stopped rule's copy runs; `stageDisabled` disables it right after it is created). Returns the new app's id as `newAppId`. |
| `hub_get_rule` | Read one Rule Machine rule, Button Rule or Basic Rule without opening its page: its health (broken state and broken rows by native id, paused/stopped, private boolean, disabled actions, block structure and live subscription/job counts) and, for a Rule Machine 5.1 rule or Button Rule, its actions, conditions, triggers, expressions, settings and local variables; a Basic Rule's settings. Any other app returns its health alone. (also in `hub_read_rules`) |

Reads are gated by the Read master; create/update/delete by the Write master (with `confirm=true` + a recent backup). Both masters are ON by default. Native editor operations use returned controls; unsupported app variants remain explicit capability gaps. `hub_set_native_app` covers every other classic app: create a built-in app type, update a page's fields, or run the same native form steps on any app. RM actions, triggers, expressions and local variables use `hub_set_rule` rather than generic shortcut fields.

</details>

<details>
<summary><b>hub_manage_mcp</b> (1) — Developer Mode self-administration</summary>

| Tool | Description |
|------|-------------|
| `hub_update_mcp_settings` | Update one or more of the MCP rule app's own settings (toggles, log level, tuning params, and the device-access scope `selectedDevices` — pass `{mode:"replace"/"add"/"remove", ids:[...], allowEmpty?}` or a bare array of device IDs as the replace shorthand; ids are validated against the hub; refuses to empty a scope that has devices unless `allowEmpty`, while an already empty scope is accepted; deleted devices the hub still keeps in the setting are cleared and listed in `removedMissing`). Also sets `bypassDeviceAllowlist` (bool, default OFF) — ⚠ DANGEROUS: when ON, all native device operations reach ANY device on the hub by id, including inventory, state, commands, updates, history, dependents, health, and both swap/replace endpoints; virtual inventory and virtual deletion remain MCP-child ownership scoped, while administrative force-delete uses its separate confirmation/backup gate. Hub logs remain readable regardless of device selection, including device-filtered logs (effect independent of Developer Mode). Any other setting on the app pages is writable too, except the UI-only `enableWrite`, `enableDeveloperMode`, `disabled_tools`, `disabled_gateways`, `protectedAppIds` and `additionalAllowedOrigins`. |

The **Developer Mode** pattern — for LLM-agent and CI/CD pipelines that need to manage the MCP rule app's own configuration and device-access scope without manual UI intervention. Requires opt-in **Enable Developer Mode Tools** setting (default OFF). Each successful change is logged at WARN level for audit, whatever the MCP log level.

</details>

<details>
<summary><b>hub_manage_dashboards</b> (5) — Easy and legacy Hubitat® Dashboard management</summary>

| Tool | Description |
|------|-------------|
| `hub_list_dashboards` | List Easy and legacy Hubitat® Dashboards (also in `hub_read_dashboards`) |
| `hub_get_dashboard` | Get one dashboard in full by `dashboardId` (also in `hub_read_dashboards`) |
| `hub_create_dashboard` | Create an Easy Dashboard from `name` + `deviceIds` (≥1) plus tile toggles, navigation, theme, and PINs, or an empty legacy one (`type='legacy'`); `sourceId` copies an existing dashboard by value |
| `hub_update_dashboard` | Update by `dashboardId`: an Easy Dashboard's config is replaced WHOLESALE (read it first with `hub_get_dashboard`); a legacy dashboard's name, authorized devices, or tile layout (wholesale or granular tile ops) |
| `hub_delete_dashboard` | Permanently delete an Easy or legacy dashboard by `dashboardId` (devices are not deleted; `confirm=true` + recent backup) |

Easy Dashboards are the hub's touch-friendly device dashboards (classic child apps of the Easy Dashboard Parent); legacy Hubitat® Dashboards are the classic tile-grid dashboards.

</details>

### Legacy Custom Rule Engine

The server's own rule engine is frozen and **off by default**. New automations go to Rule Machine and Visual Rules through `hub_manage_rule_machine`. Two toggles on the app's main page decide what the server does with the legacy engine:

| State | Toggles | What your AI sees |
|---|---|---|
| Off (default) | both off | Nothing: no legacy tools, rules, variables, captured states or guide text |
| Read-only | **Legacy rule engine: read-only access** on | List, inspect and dry-run existing rules, and switch them on or off. Also shows the engine's variables and captured states, which your AI can change or delete |
| Full | **Enable Custom Rule Engine (legacy)** on | Every `hub_*_custom_rule` tool |

Legacy rules already installed keep running in every state. If your AI sets variables that those rules read, use the read-only or full state: while the engine is off, your AI can only set hub variables. The tables below describe what those rules support.

<details>
<summary><b>Supported Triggers</b> (6 types)</summary>

| Type | Description |
|------|-------------|
| `device_event` | When a device attribute changes (with optional duration for debouncing) |
| `button_event` | Button pressed, held, double-tapped, or released |
| `time` | At a specific time, or relative to sunrise/sunset with offset |
| `periodic` | Repeat at intervals (minutes, hours, or days) |
| `mode_change` | When hub mode changes |
| `hsm_change` | When HSM status changes |

</details>

<details>
<summary><b>Supported Conditions</b> (14 types)</summary>

| Type | Description |
|------|-------------|
| `device_state` | Check current device attribute value |
| `device_was` | Device has been in state for X seconds (anti-cycling) |
| `time_range` | Within a time window (supports sunrise/sunset) |
| `mode` | Current hub mode |
| `variable` | Hub or rule-local variable value |
| `days_of_week` | Specific days |
| `sun_position` | Sun above or below horizon |
| `hsm_status` | Current HSM arm status |
| `presence` | Presence sensor status |
| `lock` | Lock status |
| `thermostat_mode` | Thermostat operating mode |
| `thermostat_state` | Thermostat operating state |
| `illuminance` | Light level (lux) with comparison |
| `power` | Power consumption (watts) with comparison |

</details>

<details>
<summary><b>Supported Actions</b> (29 types)</summary>

| Type | Description |
|------|-------------|
| `device_command` | Send command to device |
| `toggle_device` | Toggle device on/off |
| `activate_scene` | Activate a scene device |
| `set_level` | Set dimmer level with optional duration |
| `set_color` | Set color on RGB devices |
| `set_color_temperature` | Set color temperature |
| `lock` / `unlock` | Lock or unlock a device |
| `set_variable` | Set a global variable |
| `set_local_variable` | Set a rule-scoped variable |
| `set_mode` | Change hub mode |
| `set_hsm` | Change HSM arm mode |
| `delay` | Wait before next action (with optional ID for cancellation) |
| `if_then_else` | Conditional branching |
| `cancel_delayed` | Cancel pending delayed actions |
| `repeat` | Repeat actions N times |
| `stop` | Stop rule execution |
| `log` | Write to Hubitat logs |
| `capture_state` / `restore_state` | Save and restore device states |
| `send_notification` | Push notification |
| `set_thermostat` | Thermostat mode, setpoints, fan mode |
| `http_request` | HTTP GET/POST (webhooks, external APIs) |
| `speak` | Text-to-speech with optional volume |
| `comment` | Documentation-only (no-op) |
| `set_valve` | Open or close a valve |
| `set_fan_speed` | Set fan speed |
| `set_shade` | Open, close, or position window shades |
| `variable_math` | Arithmetic on variables |

</details>

<details>
<summary><b>Rule Examples</b></summary>

**Motion-activated light:**
```json
{
  "name": "Motion Light",
  "triggers": [
    { "type": "device_event", "deviceId": "123", "attribute": "motion", "value": "active" }
  ],
  "conditions": [
    { "type": "time_range", "startTime": "sunset", "endTime": "sunrise" }
  ],
  "actions": [
    { "type": "device_command", "deviceId": "456", "command": "on" },
    { "type": "delay", "seconds": 300, "delayId": "motion-off" },
    { "type": "device_command", "deviceId": "456", "command": "off" }
  ]
}
```

**Temperature with debouncing:**
```json
{
  "name": "AC On When Hot",
  "triggers": [
    { "type": "device_event", "deviceId": "1", "attribute": "temperature",
      "operator": ">", "value": "78", "duration": 300 }
  ],
  "actions": [
    { "type": "device_command", "deviceId": "8", "command": "on" }
  ]
}
```

**Button state machine with local variables:**
```json
{
  "name": "Smart Button Toggle",
  "localVariables": { "lastScene": "natural" },
  "triggers": [
    { "type": "button_event", "deviceId": "80", "action": "pushed" }
  ],
  "actions": [
    {
      "type": "if_then_else",
      "condition": { "type": "variable", "variableName": "lastScene",
                     "operator": "equals", "value": "natural" },
      "thenActions": [
        { "type": "activate_scene", "sceneDeviceId": "nightlight-scene" },
        { "type": "set_local_variable", "variableName": "lastScene", "value": "nightlight" }
      ],
      "elseActions": [
        { "type": "activate_scene", "sceneDeviceId": "natural-scene" },
        { "type": "set_local_variable", "variableName": "lastScene", "value": "natural" }
      ]
    }
  ]
}
```

</details>

---

## Permission Model

Every MCP tool is gated by two universal masters — **Read** and **Write** — both **ON by default**. Turn one OFF to remove that entire class of tools from the MCP client and reject any cached call.

<details>
<summary><b>The Read / Write masters</b></summary>

1. Open **Apps** > **MCP Rule Server** in the Hubitat web UI
2. Under **Tool Access (Read / Write masters)**, toggle:
   - **Enable Read Tools** — exposes every read-only / non-destructive tool (list/get/search/diagnostics, hub info, app/driver/source reads). With it OFF, those tools vanish from the client and a cached call is rejected with "Read tools are disabled…".
   - **Enable Write Tools** — exposes every state-changing tool (device control, modes, variables, rooms, files, native rules, hub admin). With it OFF, those tools vanish and a cached call is rejected with "Write tools are disabled…".
3. On firmware **older than 2.5.0**, if your hub has **Hub Security** enabled, also configure:
   - **Hub Security Username** and **Password** under the Hub Security section
   - On 2.5.0 and later this section is not shown, and no credentials are needed — see *Hub Security* below

Both masters default ON — only an explicit OFF hides or blocks a class. (This replaces the former separate "Enable Hub Admin Read/Write Tools" and "Enable Built-in App Tools" toggles.)

</details>

<details>
<summary><b>Destructive write safety gate</b></summary>

Beyond the Write master, the destructive/sensitive write tools (backup, reboot, shutdown, Z-Wave repair, delete-device, file write/delete, app/driver/native-rule CRUD, etc.) enforce a **three-layer safety gate**:
1. The **Write master** must be enabled
2. The AI must pass `confirm=true` explicitly
3. A full hub **backup must exist within the last 24 hours** (enforced automatically)

Additionally, tools that modify or delete existing apps/drivers automatically back up the item's source code before making changes.

</details>

<details>
<summary><b>Advanced: Per-tool Overrides (deny-only)</b></summary>

Under **Settings > Advanced: Per-tool Overrides**, you can disable individual tools or whole gateways **below** the masters — these only turn things OFF, never re-enable. A disabled tool (or every tool inside a disabled gateway, including tools shared across gateways) drops from `tools/list` and `hub_search_tools`, and a cached call returns a distinct error: "…is disabled in Advanced settings (Per-tool Overrides)…". A disabled tool stays documented in `hub_get_tool_guide`. Use **Reset all overrides** to clear them.

Each picker entry shows the bare tool name, its friendly name, a `[read]`/`[write]` marker, and a one-sentence description — so you can tell what you're disabling without decoding the bare names. The same friendly names are published on `tools/list` as MCP `annotations.title`, so clients that honor that field — claude.ai among them — display them in their tool lists too.

**Tool name number** (off by default) inserts a digit after `hub` in every tool name the client sees (`hub_get_info` → `hub3_get_info`, including gateway sub-tools), so more than one hub's MCP server can be connected to the same client without name collisions. Reconnect the client after changing it.

</details>

<details>
<summary><b>Advanced: Per-client access tokens (firmware 2.5.2+)</b></summary>

Under **Settings > Advanced > Per-client access tokens** you can give an MCP client its own token for the same endpoint, with narrower access than the main token. The main token and everything set on the main page keep working as before, with one change: once any client token exists, every client, the main token included, must send its token as `?access_token=` or an `Authorization: Bearer` header (the URLs this page shows already do). Each client token has its own page:

- **Tools** — the tools this client may call. Every tool that can be granted is on when the token is created; untick what the client should not have. A tool added by a later update stays off for the client until you turn it on. `hub_get_tool_guide` and `hub_search_tools` are always included, even with Read off. MCP self-administration, the Developer Mode deploy and code management stay with the main token and cannot be granted, and a client token can never read or change the MCP Rule Server app itself.
- **Read / Write** — can only narrow: the main-page Read and Write switches still apply.
- **Local / cloud** — which endpoints this token may use (the main-page endpoint switches still apply).
- **Tool names** — the client's own tool-name number, or the same as the main token, or none.

The client sees only its tools in `tools/list`, the gateway catalogs and `hub_search_tools`. A call it may not make is refused with a message naming the client and what blocks it, and `hub_get_info` returns its access under `clientAccess`. MCP log entries made during a client's request carry the client's name, and `recentWrites` shows a client only its own writes. **Rotate** issues a new token for that client (its URL changes); **Revoke** removes it. Either takes effect at once, even though the hub itself keeps accepting the old token for up to a minute. Access tokens in tool results are always masked for a client token. With Developer Mode on, the main token can do all of this through `hub_update_mcp_settings` (`clientToken`: list, create, update, rotate, revoke, revokeUntracked).

</details>

<details>
<summary><b>Protected apps</b></summary>

The **Protected apps** picker on the app's **Advanced** page blocks generic app, native-rule, and Dashboard mutations (Easy and legacy) for selected installed apps, and deleting a device one of them uses or owns (the MCP server's own use of a device does not count). It also blocks `hub_set_hsm` when HSM is selected (commands that act on HSM rules also when an HSM rule is), and switching Mode Managers when a Mode Manager app is. It defaults to the MCP server itself on new installs and upgrades, and preserves later choices, including an empty list. Protection applies even with Developer Mode on. Read-only inspection and authorized dedicated Developer Mode settings/package maintenance remain available. Change the selection there, then return to the main page and click **Done** to apply it.

</details>

<details>
<summary><b>Item Backup & Restore</b></summary>

When you use `hub_update_app`, `hub_update_driver`, `hub_update_library`, or `hub_delete_item` (type: app|driver|library), the server automatically saves the **original source code** before making changes.

- Backups stored as `.groovy` files in the hub's local **File Manager**
- Named `mcp-backup-app-<id>.groovy`, `mcp-backup-driver-<id>.groovy` or `mcp-backup-library-<id>.groovy`; a replacement taken while the previous one is still indexed carries a `-<uuid>` suffix before `.groovy`
- Persist even if the MCP app is uninstalled
- Downloadable at `http://<your-hub-ip>/local/<filename>`
- 1-hour protection window: multiple edits preserve the pre-edit original
- No count limit: backups are removed only when all MCP backups together exceed the **Backup storage budget (MB)** advanced setting (default 10, range 1 to 1000000), oldest first across every item and kind. Only the backup being taken and an active restore target are never removed; nothing else is protected, so an item's only backup goes when it is the oldest. When those alone exceed the budget nothing is removed, and the backups stay over it until a later backup's removal reaches them, oldest first. `hub_list_backups` shows the budget
- **Take a fresh snapshot for every update to other classic apps** (advanced setting, off by default): an update to a classic app other than a Rule Machine rule or Button Rule takes its own snapshot instead of reusing that app's snapshot from the last hour
- `hub_write_file` and `hub_delete_file` keep the newest 5 `<name>_backup_<timestamp>` copies of each file

**Restore via MCP:**
1. `hub_list_backups` to see available backups
2. `hub_restore_backup` with the backup key and `confirm=true`

**Restore manually (without MCP):**
1. Go to Hubitat web UI > **Settings** > **File Manager**
2. Download the exact file reported by `hub_list_backups` for `app_123`. Without MCP, identify `mcp-backup-app-123.groovy` or its `mcp-backup-app-123-<uuid>.groovy` replacement and inspect its source before restoring; an unindexed leftover file may be newer.
3. Go to **Apps Code** (or **Drivers Code**, or **Libraries Code**) > select the item > paste source > **Save**

</details>

<details>
<summary><b>Hub Security</b></summary>

**On firmware 2.5.0 and later, Hub Security has no effect on this server and no credentials are needed** — even with Hub Login Security enabled on your hub. Hubitat exempts an app's own loopback requests (`http://127.0.0.1:8080`) from the admin-UI login, and every hub tool here reaches the hub that way. The same admin routes that redirect a LAN browser to `/login` return data to this app.

Because those credentials did nothing, the Hub Security section is hidden on 2.5.0+. Any username and password previously stored are wiped and the toggle is forced off automatically -- on the first app save, or the first request from your MCP client, whichever comes first. You do not need to do anything; if you are looking for the section you configured before upgrading, this is where it went.

**On firmware older than 2.5.0** the section still appears and still works. The exemption's exact introduction point is unknown, so the cutoff sits at a version that has been tested rather than the earliest that might work. If your hub is below 2.5.0 and has Hub Login Security enabled, configure the username and password there; the server caches the session cookie for 30 minutes and re-authenticates when it goes stale.

Requests use the fixed loopback address inside the hub, never the LAN or cloud endpoint. That connection is plaintext, so it relies on a trusted hub operating system and installed code: install only trusted apps/drivers and restrict hub administration.

</details>

---

## Performance & Limits

<details>
<summary><b>Hub Hardware Recommendations</b></summary>

| Hub Model | Recommendation |
|-----------|----------------|
| **C-7** | Works for basic use, may be slow with large device lists or complex rules |
| **C-8** | Good for most users |
| **C-8 Pro** | Best for heavy use, large device counts (100+), or complex automations |

</details>

<details>
<summary><b>Known Limits</b></summary>

- **`hub_list_devices` with `format='detailed'`** — reads each listed device individually; page it with `limit`/`cursor` (20-30 per page). Summary, ids and context formats come from one Devices-page read and need no paging for speed; narrow with `labelFilter`/`capabilityFilter`/`roomFilter`/`tagFilter` and project with `fields=[...]` to keep responses small.
- **Duration triggers** — Maximum of 2 hours (7200 seconds)
- **Captured states** (legacy rule engine) — Default limit of 20 (configurable 1-100 in settings while that engine is shown)
- **Tool responses** — about 99KB maximum on the LAN and through Hubitat Cloud alike. Use pagination for large device lists.
- No real-time event streaming (MCP responses only)
- Sunrise/sunset times are recalculated daily
- **Per-app load limiter** — The hub refuses an app's calls ("generates excessive hub load") once this app's busy time since boot plus that of the app or device it calls (its own a second time when it calls itself) passes uptime × the hub's excessive-load threshold (stock 33 %), after 15 minutes of uptime. The server watches its own busy time, checks the hub's real count at half the limit, and resets the hub's app runtime statistics before it trips; when a call is refused anyway and the automatic reset is on, the statistics are reset and, once the reset answers, a refused read or retry-safe write is repeated once, unless half the request's time budget is spent. A device command the limiter drops can still report success, so the early reset is what protects device commands; read the device back to confirm. The reset clears the **Logs › App Stats** tab for every app, not only this one, and restarts every app's limiter count; Device Stats are not touched. The guard watches only this app's own total, so a busy app or device it calls can still trip the limiter first. The automatic reset can be turned off under Advanced settings ("Reset the hub's app runtime statistics automatically", default on) and only runs while the Write master is on. `hub_delete_logs(mode='appRuntimeStats', confirm=true)` resets them by hand.

</details>

---

## Troubleshooting

<details>
<summary><b>Device not found</b></summary>

Make sure the device is selected in the app's "Select Devices for MCP Access" setting.

Alternatively, the app's Device Access section has a **Bypass Device Allowlist** toggle (default OFF). When ON, all native device operations can reach **any** device on the hub by id, including inventory, state, commands, updates, history, dependents, health, and both swap/replace endpoints. Virtual inventory and virtual deletion remain scoped to MCP-owned children. Administrative force-delete uses its separate confirmation/backup gate and is not allowlist gated. It is settable from that checkbox or via `hub_update_mcp_settings`, and its effect is independent of Developer Mode. ⚠ This removes the device-selection security boundary — enable it only if you intend to expose the whole hub.

</details>

<details>
<summary><b>Claude Desktop won't connect, or slow writes show a generic error</b></summary>

- **An `mcp-proxy` (`uvx`) config stopped connecting** (often `ImportError: cannot import name 'request_ctx'`): mcp-proxy is no longer supported. It has multiple compatibility issues and doesn't support MCP 2.0. Switch to mcp-remote as per the setup instructions above.
- **A write returns "Error occurred during tool execution" with no result:** the client didn't continue a slow write. In Claude Desktop, use `mcp-remote` with `--protocol auto`. Claude.ai connectors don't continue these writes yet. The write may still finish on the hub, so its outcome is uncertain: check `hub_get_info` → `recentWrites` for a write from a 2026-07-28 client, or `hub_get_logs(mode='mcp', component='write')` for the started/finished records every write leaves, then read the target before repeating it. A missing record does not prove the write never ran.
- After editing the config, fully quit Claude Desktop (system tray / menu bar), not just the window.

</details>

<details>
<summary><b>OAuth token not working</b></summary>

1. Open Apps Code > MCP Rule Server
2. Click OAuth > Enable OAuth in App
3. Save
4. Re-open the app in Apps to get the new token

</details>

<details>
<summary><b>Rules not triggering</b></summary>

- For a legacy MCP rule, open it from the hub's Apps page and check that it is enabled. The rule engine toggles in the MCP Rule Server settings only change what your AI sees, not whether rules run
- Enable "Debug Logging" and check Hubitat Logs
- Verify the trigger device is selected for MCP access
- For duration-based triggers, ensure the condition stays true for the full duration

</details>

<details>
<summary><b>Button events not working</b></summary>

- Make sure you're using `button_event` trigger type (not `device_event`)
- Verify the button action type: `pushed`, `held`, `doubleTapped`, or `released`

</details>

<details>
<summary><b>hub_list_devices(format='detailed') fails over Hubitat Cloud</b></summary>

Tool results are capped at about **99KB** on every connection (Hubitat Cloud drops larger responses). Use pagination and server-side filtering to stay under the limit:

```
hub_list_devices(format='detailed', limit=25, cursor='')            // First 25 devices, then pass nextCursor
hub_list_devices(capabilityFilter='Switch', limit=25, cursor='')    // Only Switch devices
hub_list_devices(fields=['id','label','currentStates'], limit=50)   // Slim payload
```

The response includes `total`, `hasMore`, and `nextCursor` to help with pagination.

</details>

<details>
<summary><b>Rules from v0.0.x not showing</b></summary>

Version 0.1.0 uses a new parent/child architecture. Old rules stored in `state.rules` are not migrated automatically. You'll need to recreate rules either through the UI or via MCP.

</details>

<details>
<summary><b>Reporting bugs</b></summary>

For easier bug reporting:
1. Set debug log level: Settings > MCP Debug Log Level > "Debug", or ask your AI to `hub_set_log_level` to "debug"
2. Reproduce the issue
3. Ask your AI to use the `hub_report_issue` tool — it will gather diagnostics and format a ready-to-submit report
4. Submit at [GitHub Issues](https://github.com/kingpanther13/Hubitat-local-MCP-server/issues)

</details>

---

<!-- FUTURE_PLANS_START -->
<details>
<summary><h2>Future Plans</h2></summary>


Planned work and ideas are tracked in [GitHub issues](https://github.com/kingpanther13/Hubitat-local-MCP-server/issues).

Have an idea or a feature request? [Open an issue](https://github.com/kingpanther13/Hubitat-local-MCP-server/issues/new). New requests are welcome.

</details>
<!-- FUTURE_PLANS_END -->










---

## Version History

- **v6.2.11** - fix: modes and HSM tools report what the hub did. PRs: [#683](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/683)
- **v6.2.10** - fix: refuse bad arguments to hub_update_mcp_settings, hub_search_tools and hub_get_tool_guide. PRs: [#685](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/685)
- **v6.2.9** - feat: rebuild native app clone, import and export on the hub's own calls, and add stateOnly delete. PRs: [#671](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/671)
- **v6.2.8** - feat: remove deleted devices from an app's device picker. PRs: [#701](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/701)
- **v6.2.7** - chore(deps): update dependency renovate to v45.57.3 ([#695](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/695), @app/renovate); test: size the tool list with the legacy rule engine hidden; feat: rework the hub admin and update tools. PRs: [#695](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/695), [#699](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/699), [#676](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/676)
- **v6.2.6** - feat: Thread radio tool and the remaining radio actions; Zigbee channel scan completes over the cloud. PRs: [#629](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/629)
- **v6.2.5** - chore: approve a review whose only findings are nitpicks; ci: ask the hub host over a fixed route; ci: check for a hub write in flight with the fast app list; fix: read app page buttons and page rules from the hub instead of hand-written patterns. PRs: [#694](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/694), [#697](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/697), [#698](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/698), [#696](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/696)
- **v6.2.4** - fix: faster MCP settings updates and native app backups; e2e suite trimmed to one live case per mechanism. PRs: [#692](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/692)
- **v6.2.3** - feat: safer device delete, hub-sourced virtual types, MQTT device import and a device tag filter. PRs: [#681](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/681)
- **v6.2.2** - feat: logs and metrics tools: hub_get_logs minLevel/summary/fresh, hub_get_metrics CPU and table rows, hub_delete_logs past logs, owner jobs and device stats. PRs: [#651](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/651)
- **v6.2.1** - docs: bot findings are answered before a PR is marked ready; no waiting on CodeRabbit's review limit; fix: destructive radio operations report the hub's answer; hub UI reference scripts refreshed for firmware 2.5.3.161. PRs: [#687](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/687), [#686](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/686)
- **v6.2.0** - ci: run the jvm hub's tests on an external hub host, with the provider as fallback; feat: hide the legacy custom rule engine by default, with an opt-in read-only mode. PRs: [#684](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/684), [#682](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/682)
- **v6.1.5** - fix: one source reader for apps, drivers and libraries, and file and dashboard tools that no longer lose data or settings (#561). PRs: [#670](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/670)
- **v6.1.4** - docs: a secret an app prints itself is the app's to fix, not a masking finding; feat: Visual Rules tools use the hub's own rule document. PRs: [#680](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/680), [#673](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/673)
- **v6.1.3** - fix: hub_set_rule custom action parameters, unfinished expressions and kept trigger conditions; app backups name their app. PRs: [#646](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/646)
- **v6.1.2** - feat: the rest of the Hub Mesh page's actions, plus fixes for variable names over the mesh, stale forms and connector types. PRs: [#663](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/663)
- **v6.1.1** - fix: hub_report_issue refuses a misspelt privacyMode and other bad arguments; redaction and report formatting fixes. PRs: [#657](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/657)
- **v6.1.0** - fix: rule creation and Visual Rules on firmware 2.5.3.158, HH:mm time fields; reboot the e2e hub from CI. PRs: [#679](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/679)
- **v6.0.2** - chore(deps): update dependency renovate to v45.47.3 ([#674](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/674), @app/renovate); build(deps): bump gradle/actions from 6.4.1 to 6.5.0 in the github-actions group ([#672](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/672), @app/dependabot); fix: run every tool call in the background so a slow hub step can't outlive the cloud relay. PRs: [#674](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/674), [#672](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/672), [#675](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/675)
- **v6.0.1** - fix: report the real outcome of End Point rules, rule exports, empty source reads and unknown variables. PRs: [#647](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/647)
- **v6.0.0** - feat: universal MRTR for modern clients, protocol compliance and frozen legacy continuation. PRs: [#668](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/668)
- **v5.4.8** - ci: stop a cancelled run's tests before its cleanup purges; fix: credential masking no longer hides on/off values or Rule Machine token positions. PRs: [#662](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/662), [#644](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/644)
- **v5.4.7** - docs: shorten the parallel-calls rule in AGENTS.md and restore the wording cut to fit it; docs: REVIEW.MD flags new hand-written handling of what the hub returns; fix: rule reads show each line's current text after a device rename. PRs: [#664](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/664), [#666](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/666), [#640](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/640)
- **v5.4.6** - ci: fail the Groovy 2.4 lane when the server class's constant pool grows; fix: oversized write results keep their outcome; hub_update_device reports long values by length. PRs: [#641](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/641), [#626](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/626)
- **v5.4.5** - chore(deps): update dependency renovate to v45 ([#654](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/654), @app/renovate); chore(deps): update gradle to v9.9.4 ([#653](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/653), @app/renovate); feat: hub_update_mcp_settings writes every app setting except the UI-only ones. PRs: [#654](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/654), [#653](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/653), [#656](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/656)
- **v5.4.4** - fix: form calls no longer mark request headers unreadable, and each branch publishes its release files in its own group. PRs: [#655](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/655)
- **v5.4.3** - fix: mask URL secrets in device tools and printed passwords in pre-edit snapshots; fix: native forms run a page too large to keep within the call that opened it (Room Lighting per-mode settings). PRs: [#625](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/625), [#620](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/620)
- **v5.4.2** - fix: hub_get_logs pattern combines with patterns; relative ages take seconds and '-'; hub_get_info guide notes. PRs: [#639](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/639)
- **v5.4.1** - docs: one issue, one PR; Boy Scout fixes are bundled and only a human defers; fix: the flat tool list reaches cloud clients again. PRs: [#649](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/649), [#632](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/632)
- **v5.4.0** - docs: REVIEW.MD makes Request changes the default review state; feat: device dependents in hub_get_device, Troubleshooting Center in device health, fractional hoursBack. PRs: [#645](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/645), [#623](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/623)
- **v5.3.6** - docs: restructure AGENTS.md into a short root and chapters; tidy docs/; ci: cancel the ephemeral hub's provider run when the requesting run is cancelled; ci: install pending firmware on the e2e hub through the watchdog; fix: refuse a rule action edit that changes its type or subtype before any write. PRs: [#636](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/636), [#642](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/642), [#643](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/643), [#627](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/627)
- **v5.3.5** - refactor: run the five call-heaviest method bodies as local closures; docs: reviewer instructions in REVIEW.MD, with CodeRabbit pointed at it; fix: read a gone app's status page answer (HTTP 404 on firmware 2.5.3.149) as absent. PRs: [#630](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/630), [#631](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/631), [#638](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/638)
- **v5.3.4** - fix: close the bug-report secret scrubber's leaks and over-redaction left from #601. PRs: [#614](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/614)
- **v5.3.3** - test: re-run a 5xx-failed e2e test when the runtime-statistics reset cannot reach the hub; feat: hub variable tools on the Hub Variables page, with all three DateTime kinds. PRs: [#621](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/621), [#599](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/599)
- **v5.3.2** - fix: one 99,000-byte tool-result cap on every transport; os ephemeral hub paused in automatic runs. PRs: [#617](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/617)
- **v5.3.1** - ci: fork scan diffs a large file itself when GitHub omits its patch; fix(deps): update dependency net.bytebuddy:byte-buddy to v1.18.17-jdk5 ([#610](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/610), @app/renovate); refactor: every tool parameter is camelCase, with a guard against snake_case. PRs: [#611](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/611), [#610](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/610), [#601](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/601)
- **v5.3.0** - feat: Rule Machine tools read the rule's own state and refuse calls that do nothing. PRs: [#594](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/594)
- **v5.2.2** - ci: start ephemeral hub jobs after fast checks pass; ci: make the ephemeral fast-CI gate wait instead of deferring; ci: resume deferred hub runs from workflow_run and gate the physical e2e on fast CI; fix: hub_get_app_config hang on a raw '<'; hub_get_logs refusals name each mode's arguments. PRs: [#598](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/598), [#600](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/600), [#602](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/602), [#606](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/606)
- **v5.2.1** - docs: change the watchdog only when CI or repair needs it; feat: rebuild the File Manager tools on the hub's own listing. PRs: [#597](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/597), [#586](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/586)
- **v5.2.0** - feat: five dashboard tools instead of six (copy via hub_create_dashboard). PRs: [#581](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/581)
- **v5.1.13** - feat: fold hub_get_device_attribute into hub_get_device and hub_list_devices (waitFor, deviceIds). PRs: [#592](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/592)
- **v5.1.12** - fix: hub_list_drivers(include='all') pages by default so the catalog fits through the cloud. PRs: [#590](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/590)
- **v5.1.11** - docs: the PR author flips a draft to ready-for-review, not the maintainer; ci: document retrying one ephemeral e2e kind by re-running its two jobs; feat: room tools by id, and set a room's devices via hub_update_room. PRs: [#588](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/588), [#589](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/589), [#582](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/582)
- **v5.1.10** - feat: return the new bundle id on install, and delete a bundle's code with hub_delete_bundle. PRs: [#580](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/580)
- **v5.1.9** - fix: return success:false tool results with isError: true. PRs: [#585](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/585)
- **v5.1.8** - docs: support current stable firmware only; feat: one save path and one delete path for code create and delete. PRs: [#583](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/583), [#579](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/579)
- **v5.1.7** - feat: send expectedVersion with code saves and reject unknown tool arguments. PRs: [#574](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/574)
- **v5.1.6** - ci: add manual JVM and OS beta lanes; fix: read Rule Machine status from its state instead of its status-span markup. PRs: [#577](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/577), [#578](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/578)
- **v5.1.5** - fix: native tools take input types from the page; hub_get_app_config reads inputs as form fields. PRs: [#576](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/576)
- **v5.1.4** - fix: Rule Machine edits and restores keep a blank time setting; load-limiter and PR Guard follow-ups. PRs: [#573](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/573)
- **v5.1.3** - build(deps): bump gradle/actions from 6.4.0 to 6.4.1 in the github-actions group ([#571](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/571), @app/dependabot); fix: the server resets the hub's app runtime statistics itself before the per-app load limiter trips. PRs: [#571](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/571), [#570](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/570)
- **v5.1.2** - feat: rebuild hub_list_devices on the hub's Devices page list. PRs: [#568](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/568)
- **v5.1.1** - feat: rebuild hub_update_device on the device page's native saves. PRs: [#567](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/567)
- **v5.1.0** - feat: rebuild hub_set_native_app on the native form engine. PRs: [#563](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/563)
- **v5.0.3** - fix: rename top-level content key in ChatGPT tool results. PRs: [#566](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/566)
- **v5.0.2** - fix: hub_get_logs event cursors, cache after a job delete, relative-age overflow. PRs: [#564](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/564)
- **v5.0.1** - feat: read every Logs page tab through hub_get_logs, delete scheduled jobs, reboot with purge. PRs: [#562](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/562)
- **v5.0.0** - feat: rebuild hub_set_rule on Rule Machine's native model. PRs: [#559](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/559)
- **v4.8.4** - ci: run the fast lanes on stacked PRs and harden the e2e lane gates; fix: log every ordinary write to the MCP log and make the lost-response hint era-aware. PRs: [#560](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/560), [#532](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/532)
- **v4.8.3** - fix(deps): update dependency net.bytebuddy:byte-buddy to v1.18.15-jdk5 ([#557](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/557), @app/renovate); chore(deps): update dependency renovate to v44.168.1 ([#558](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/558), @app/renovate); fix: #511 findings reproduced live. PRs: [#557](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/557), [#558](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/558), [#556](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/556)
- **v4.8.2** - fix: read app and driver versions from the code list, not the single-item read. PRs: [#554](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/554)
- **v4.8.1** - fix: end a legacy hub_list_devices page at the request budget. PRs: [#553](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/553)
- **v4.8.0** - feat: per-client access tokens with their own tool, read/write and connection access. PRs: [#551](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/551)
- **v4.7.3** - build(deps): bump mcp from 2.0.0 to 2.2.0 in /tests in the pip group across 1 directory ([#548](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/548), @app/dependabot); fix: evict code and rule backups only past a configurable storage budget, with a File Manager backup index. PRs: [#548](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/548), [#550](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/550)
- **v4.7.2** - Chore: Update pull request template for testing section; chore: update test dependencies and track compatibility lanes and forks; ci: skip dependency-only bot E2E and prevent bot-triggered app releases; chore(deps): update gradle to v9.8.1 ([#537](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/537), @app/renovate); build(deps): bump actions/setup-node from 6 to 7 in the github-actions group across 1 directory ([#540](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/540), @app/dependabot); chore(deps): update dependency renovate to v44.154.0 ([#538](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/538), @app/renovate); test: compile watchdog v3.1 once per test process; feat: native Hub Variables endpoints and Software E2E result consumption. PRs: [#535](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/535), [#534](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/534), [#541](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/541), [#537](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/537), [#540](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/540), [#538](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/538), [#542](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/542), [#545](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/545)
- **v4.7.1** - feat: add appTypeId to hub_list_apps(scope='instances') rows. PRs: [#527](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/527)
- **v4.7.0** - docs: note mcp-proxy 0.13.0 fixes the startup crash, keep mcp-remote for Claude Desktop; feat: deliver one inlined parent app through HPM instead of a library bundle. PRs: [#528](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/528), [#525](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/525)
- **v4.6.0** - feat: adopt firmware 2.5.2 hub changes. PRs: [#520](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/520)
- **v4.5.7** - fix: accept bestPracticeKey inside args on direct write tools. PRs: [#519](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/519)
- **v4.5.6** - fix: Required Expression replace/restore, device swap verification, comparator rendering. PRs: [#515](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/515)
- **v4.5.5** - feat: guide-first on every write tool and per-section rotating acknowledgment keys. PRs: [#501](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/501)
- **v4.5.4** - feat: #431 read-gap tools — backup schedule, network settings, variable dependents, Z-Wave brand, app menu/mode metadata. PRs: [#487](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/487)
- **v4.5.3** - build(deps): bump gradle/actions from 6.3.0 to 6.4.0 in the github-actions group ([#507](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/507), @app/dependabot); feat: optional redaction of OAuth access tokens in MCP responses. PRs: [#507](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/507), [#512](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/512)
- **v4.5.2** - fix: native-app validation gaps and firmware 2.5.2 breaks. PRs: [#509](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/509)
- **v4.5.1** - chore: store .bat files as-is instead of normalizing line endings; feat: mark disabled Rule Machine actions in hub_get_app_config reads. PRs: [#500](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/500), [#492](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/492)
- **v4.5.0** - fix: watchdog purge confirms file deletes by re-listing File Manager; feat: per-endpoint access toggles, Protected apps on the Advanced page, debug logging via the MCP log level. PRs: [#496](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/496), [#497](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/497)
- **v4.4.8** - build(deps): bump the gradle-dependencies group with 2 updates ([#488](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/488), @app/dependabot); ci: replace E2E watchdog v2 with v3 (manual admin, package deployment, wedge reboot); ci: stop linting, parsing and testing the retired v1/v2 watchdogs; fix: keep durable state off the request path and cut device and e2e overhead. PRs: [#488](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/488), [#485](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/485), [#493](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/493), [#494](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/494)
- **v4.4.7** - fix: DateTime hub variables, live rule locals, numeric device ids, post-update setup refresh, RM edit guards; docs: generate TOOL_GUIDE.md from the served tool guide; fix: hub_get_info appUpdate derives updateAvailable from versions (#474). PRs: [#480](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/480), [#481](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/481), [#475](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/475)
- **v4.4.6** - fix: native-app device pickers, sub-pages and UI page checks; Room Lighting create. PRs: [#477](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/477)
- **v4.4.5** - feat: per-device and per-variable Hub Mesh link/share (#448). PRs: [#462](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/462)
- **v4.4.4** - fix: refused addAction editor cleanup, modern-era check, setVariable numOp, patches trigger/action ops. PRs: [#471](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/471)
- **v4.4.3** - fix: hub_report_issue reports the real hub model; make bug-report error retention opt-in. PRs: [#468](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/468)
- **v4.4.2** - fix: resolve verified issue 407 findings; fix: hub_get_info reports the real hardware model, not the internal hardwareID (#466); feat: add protected-app controls for generic app mutations. PRs: [#465](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/465), [#467](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/467), [#456](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/456)
- **v4.4.1** - fix: keep producedBy/triggered provenance in device event history. PRs: [#459](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/459)
- **v4.4.0** - feat: add hub-level Hub Mesh tools (hub_get_hub_mesh, hub_update_hub_mesh). PRs: [#438](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/438)
- **v4.3.11** - chore: retire the Hub Security credential settings on firmware 2.5.0+. PRs: [#450](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/450)
- **v4.3.10** - feat: rework hub_report_issue and record MCP client identity. PRs: [#442](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/442)
- **v4.3.9** - fix: copy a variable into a String target through valStringOp. PRs: [#445](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/445)
- **v4.3.8** - feat: optional digit suffix on hub tool names. PRs: [#444](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/444)
- **v4.3.7** - fix: Rule Machine variable, settle, this-rule and wording corrections. PRs: [#441](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/441)
- **v4.3.6** - ci: publish fork PR library bundles after e2e approval; ci: scan only the fork files the e2e job executes; fix: report unverified standalone rule edits and recovery outcomes. PRs: [#436](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/436), [#440](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/440), [#437](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/437)
- **v4.3.5** - fix: build Boolean variable conditions and keep walkStep drive state between steps. PRs: [#426](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/426)
- **v4.3.4** - fix: stop bulk rule edits at the first failed or partial item. PRs: [#425](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/425)
- **v4.3.3** - docs: recommend mcp-remote for Claude Desktop on all platforms; fix: coordinate retained backups and recovery state. PRs: [#430](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/430), [#419](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/419)
- **v4.3.2** - fix: complete sandbox Map validation and enforce blocking lint. PRs: [#418](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/418)
- **v4.3.1** - fix: run MRTR writes in the first request instead of a mutation-free preflight. PRs: [#422](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/422)
- **v4.3.0** - fix: expire retained request state reliably; fix: use native device operations while honoring the allowlist. PRs: [#417](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/417), [#420](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/420)
- **v4.2.7** - fix: preserve sandbox Map keys across tool boundaries; feat: expose device preferences and repair device diagnostics. PRs: [#416](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/416), [#411](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/411)
- **v4.2.6** - build(deps): bump httpx2 from 2.10.0 to 2.12.0 in /tests in the pip group across 1 directory ([#413](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/413), @app/dependabot); refactor: keep legacy device captures in memory; fix: reduce request metadata and terminal state overhead. PRs: [#413](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/413), [#414](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/414), [#412](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/412)
- **v4.2.5** - fix: checkpoint MRTR batches and preserve continuation results. PRs: [#410](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/410)
- **v4.2.4** - feat: make every hub_get_tool_guide call answerable. PRs: [#409](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/409)
- **v4.2.3** - fix: preserve rule names and unify clone/import staging safeguards. PRs: [#408](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/408)
- **v4.2.2** - feat: Visual Rule Builder 2.0 support — editor form, pre-flight validation, versioned create. PRs: [#398](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/398)
- **v4.2.1** - fix: move MCP log history to native Hubitat storage. PRs: [#406](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/406)
- **v4.2.0** - chore: remove deprecated output schemas. PRs: [#405](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/405)
- **v4.1.1** - test: clear TOOL_SEARCH_INDEX in the groovy2x-spock scaffold harness too; ci: add e2e:skip label (cancel in-flight e2e, keep the hub free, gate stays pending); fix: hub_get_jobs and hub_get_performance_stats continue over the relay instead of 502ing on large hubs. PRs: [#397](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/397), [#400](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/400), [#401](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/401)
- **v4.1.0** - build(deps): bump actions/setup-java from 5 to 6 in the github-actions group ([#394](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/394), @app/dependabot); build(deps): bump the gradle-dependencies group with 3 updates ([#396](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/396), @app/dependabot); fix: correct rule-health structural detection, restore three tools broken on platform 2.5.1.174 and in-place restore of rules with device pickers. PRs: [#394](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/394), [#396](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/396), [#395](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/395)
- **v4.0.2** - feat: batch device commands through hub_call_device_command. PRs: [#383](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/383)
- **v4.0.1** - fix: close MRTR write-cap leaks and make the search corpus self-heal. PRs: [#391](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/391)
- **v4.0.0** - build(deps): bump gradle/actions from 6 to 6.2.0 in the github-actions group ([#375](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/375), @app/dependabot); feat: batch rule pause/run, modifyAction retarget, stageDisabled on clone/import; chore: Create Code Review Style Guide for Hubitat MCP Server; build(deps): bump gradle/actions from 6.2.0 to 6.3.0 in the github-actions group ([#380](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/380), @app/dependabot); ci: dispatchable fast lanes, and promote Groovy 2.5 Spock to a required gate; chore: vendor final MCP 2026-07-28 schema; feat: replace slow-write tokens with MCP request state, change to MRTR from new mcp spec. PRs: [#375](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/375), [#377](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/377), [#379](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/379), [#380](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/380), [#382](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/382), [#384](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/384), [#388](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/388)
- **v3.7.0** - build(deps): bump net.bytebuddy:byte-buddy from 1.18.10 to 1.18.11 in the gradle-dependencies group across 1 directory ([#368](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/368), @app/dependabot); chore: renormalize gradlew.bat to match its eol=crlf attribute; ci: stop rebooting the test hub, move device fixtures off the app; docs: pin mcp SDK <2.0.0 in the Claude Desktop mcp-proxy config; feat: context snapshot, device-state filters, MCP resources, bearer-auth docs. PRs: [#368](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/368), [#370](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/370), [#371](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/371), [#372](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/372), [#374](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/374)
- **v3.6.0** - test: close review findings on the conformance harness. PRs: [#369](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/369)
- **v3.5.1** - test: add conformance harness — official MCP SDK client + wire-schema validation. PRs: [#367](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/367)
- **v3.5.0** - feat: add MCP 2026-07-28 support (server/discover, modern-transport validation, cache hints). PRs: [#365](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/365)
- **v3.4.4** - fix: heartbeat-based e2e dead-man + deferred opToken result uploads. PRs: [#363](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/363)
- **v3.4.3** - fix: backup gate and create-backup confirmation read the hub's real backup list. PRs: [#362](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/362)
- **v3.4.2** - chore: disable sunset Gemini Code Assist reviews; build(deps): bump actions/setup-python from 6 to 7 in the github-actions group ([#358](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/358), @app/dependabot); feat: expose live enabled/paused/disabled status in hub_list_rules (#359). PRs: [#357](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/357), [#358](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/358), [#360](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/360)
- **v3.4.1** - feat: fold hub_get_op_result into the opToken write-retry flow. PRs: [#356](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/356)
- **v3.4.0** - fix: one-time reset of publishOutputSchemas to OFF on update (issue #354). PRs: [#355](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/355)
- **v3.3.2** - fix: harden RM authoring against relay-budget drop, RE-rule export, and offset waitEvents slot. PRs: [#352](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/352)
- **v3.3.1** - fix: fail loud on a non-existent target rule id + RM authoring discoverability. PRs: [#349](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/349)
- **v3.3.0** - feat: opToken response replay + cloud-relay self-budget for slow writes. PRs: [#350](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/350)
- **v3.2.5** - ci: honor manual re-runs in lane-gate (attempt > 1 overrides the frozen no-op decision); feat: fail-loud non-condition/unconfigurable capabilities + RM authoring discoverability. PRs: [#347](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/347), [#346](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/346)
- **v3.2.4** - fix: fail-loud parity for silent-drop RM authoring shapes; docs: note the follow-up-label recovery for a release cut without its tag. PRs: [#344](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/344), [#345](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/345)
- **v3.2.3** - fix: return structuredContent when outputSchema is advertised so spec-validating clients stop failing successful calls. PRs: [#343](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/343)
- **v3.2.2** - feat: HSM action, switch onlyOn, waitEvents duration, *contains* comparator, and device-list partial fix. PRs: [#340](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/340)
- **v3.2.1** - fix: route waitEvents Mode events to the mode picker, not tstate. PRs: [#337](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/337)
- **v3.2.0** - feat: extend the dashboard tools to cover legacy Hubitat® Dashboards. PRs: [#339](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/339)
- **v3.1.3** - test: reframe BAT test_prompts goal-first — state goals, not tool names; fix: consolidate the consumer skill and TOOL_GUIDE into one reference; fix: gateway-path parity bugs surfaced by making gateway mode the primary e2e invocation path. PRs: [#335](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/335), [#336](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/336), [#338](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/338)
- **v3.1.2** - build(deps): bump the gradle-dependencies group with 2 updates ([#332](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/332), @app/dependabot); fix: fail loud on wrong-shaped addTrigger specs instead of silently committing a broken trigger. PRs: [#332](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/332), [#334](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/334)
- **v3.1.1** - feat: add bypassDeviceAllowlist toggle for full device-tool parity on unlisted devices. PRs: [#330](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/330)
- **v3.1.0** - refactor: shrink flat tools/list catalog + Anthropic best-practice tool audit (#296). PRs: [#331](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/331)
- **v3.0.2** - docs: correct device-edit endpoint notes — drop unsupported firmware-causation claim; feat: hub_set_system_settings dark mode + network config; rename hub_call_destructive_radio → hub_call_destructive_ops (adds network/cloud). PRs: [#328](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/328), [#329](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/329)
- **v3.0.1** - feat: device-edit properties, full driver catalog, create-from-driver, and compatible-devices lookup. PRs: [#327](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/327)
- **v3.0.0** - fix: report distinct tool count from hub_search_tools, not gateway-membership rows; ci: fail-fast bind-check in e2e deploy; feat: hub_manage_dashboards — Easy Dashboard CRUD (#259 item 9). PRs: [#323](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/323), [#321](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/321), [#324](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/324)
- **v2.9.1** - feat: let hub_update_mcp_settings manage the MCP device-access scope (selectedDevices). PRs: [#318](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/318)
- **v2.9.0** - feat: best-practice acknowledgment gate and reactive hints for write tools. PRs: [#317](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/317)
- **v2.8.3** - feat: hub-database backup management (list, restore, delete, schedule, upload). PRs: [#316](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/316)
- **v2.8.2** - feat: add absolute since bookmark filter to hub_list_device_events. PRs: [#314](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/314)
- **v2.8.1** - feat: hub_set_system_settings — set hub timezone, units, location, name. PRs: [#315](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/315)
- **v2.8.0** - feat: fold hub_set_rule to a flat self-gateway + trim RM tool/gateway prose. PRs: [#310](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/310)
- **v2.7.10** - feat: full mode-management surface (hub_manage_mode + hub_set_mode_manager). PRs: [#313](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/313)
- **v2.7.9** - feat: multi-device convergence on hub_get_device_attribute (deviceIds + mode any/all). PRs: [#306](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/306)
- **v2.7.8** - ci: fix lease double-booking + FIFO-order the e2e queue; ci: re-run e2e only when a full-run label flips the lane (not on every toggle); feat: add hub_call_device_replace (re-point a device onto replacement hardware). PRs: [#308](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/308), [#309](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/309), [#307](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/307)
- **v2.7.7** - feat: enable OAuth on apps via hub_update_app. PRs: [#305](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/305)
- **v2.7.6** - chore: clarify the hub-var refresh-failure log message; build(deps): bump actions/checkout from 6 to 7 in the github-actions group ([#304](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/304), @app/dependabot); feat: comparator + stableForMs read-side convergence (hub_get_device_attribute + waitFor). PRs: [#302](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/302), [#304](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/304), [#303](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/303)
- **v2.7.5** - perf: cut RM condition-build hub round-trips + two-lane e2e CI (closes #237). PRs: [#301](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/301)
- **v2.7.4** - feat: hub_call_device_command: confirm the resulting device state (state snapshot + waitFor). PRs: [#300](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/300)
- **v2.7.3** - fix: e2e-surfaced tool fixes (404 degrade, button-rule page, zigbee, watchdog jobs) + e2e runner/suite refactor. PRs: [#298](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/298)
- **v2.7.2** - feat: rule-local variable write, list, and remove. PRs: [#294](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/294)
- **v2.7.1** - feat: add hub_update_firmware to install pending hub firmware. PRs: [#297](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/297)
- **v2.7.0** - feat: hub_manage_radio gateway — full Z-Wave/Zigbee/Matter radio control. PRs: [#295](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/295)
- **v2.6.1** - fix: lean hub_update_mcp_settings description to restore flat tools/list budget; feat: bulk form for hub_create_variable + RM variable-source doc notes. PRs: [#293](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/293), [#287](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/287)
- **v2.6.0** - ci: stop the e2e required check from blocking docs-only PRs (also completes hub2-source inventory); docs: fix Claude Desktop MCP setup instructions (mcp-remote bridge); docs: choose the Claude Desktop bridge proxy by OS; fix: make outputSchema publishing opt-in (default off) so strict MCP clients work; feat: all-hub device scope, app enable/disable tool, and mesh topology (#257). PRs: [#286](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/286), [#288](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/288), [#292](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/292), [#291](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/291), [#289](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/289)
- **v2.5.0** - refactor: route the variable-name enum pickers through the canonical reader; feat: add walkStep drive mode and pare hub_set_rule prose into the tool guide. PRs: [#281](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/281), [#280](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/280)
- **v2.4.0** - refactor: extract native Rule Machine + classic-app tools into McpNativeRulesLib. PRs: [#279](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/279)
- **v2.3.7** - feat: prefer compiled rule state for hub_get_rule_health (RM + Visual Rules + classic apps). PRs: [#276](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/276)
- **v2.3.6** - feat: add device-attribute and variable-math source modes to setVariable. PRs: [#277](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/277)
- **v2.3.5** - fix: align replaceRequiredExpression result-contract docs with behavior + post-delete safety net. PRs: [#278](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/278)
- **v2.3.4** - feat: add replaceRequiredExpression shortcut to hub_set_rule. PRs: [#270](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/270)
- **v2.3.3** - fix: enum-shadowing Custom Attribute + no-value *changed* comparator (#195). PRs: [#271](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/271)
- **v2.3.2** - ci: make the e2e bundle skip honest — verify/heal the hub, and re-target the restore at current main. PRs: [#275](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/275)
- **v2.3.1** - ci: unify bundle delivery on the bundle-artifacts branch so e2e installs exactly what HPM serves. PRs: [#274](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/274)
- **v2.3.0** - refactor: split every remaining tool domain into #include libraries with co-located per-tool metadata (#209); fix: rebuild-bundle pushes with the release deploy key + carry the rebuilt 18-library zip. PRs: [#269](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/269), [#273](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/273)
- **v2.2.2** - fix: VRB-first rule guidance; rebuild e2e restore on the HPM importUrl path. PRs: [#268](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/268)
- **v2.2.1** - feat: per-app JSON reads, direct-alias app resolution, and hub_call_device_swap. PRs: [#267](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/267)
- **v2.2.0** - docs: list string/decimal for runCommand parameter types; feat: add Visual Rules Builder tools to the rule machine gateway. PRs: [#266](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/266), [#265](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/265)
- **v2.1.7** - feat: friendly tool titles, descriptive overrides menu, and the full four-hint annotation surface. PRs: [#264](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/264)
- **v2.1.6** - feat: update app/driver code via saveOrUpdateJson instead of legacy ajax/update. PRs: [#263](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/263)
- **v2.1.5** - Wire device-relative compareToDevice to the real RM 5.1.8 control (isDev_<N>). PRs: [#262](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/262)
- **v2.1.4** - feat: register basic_rule, add Button Rule creation + walkStep to the native-app tool. PRs: [#260](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/260)
- **v2.1.3** - feat: hub_update_package full HPM-repair deploy, top-level dev-mode tool. PRs: [#261](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/261)
- **v2.1.2** - fix: enum-recognized Custom Attribute false-partial across all RM 5.1 wizard surfaces. PRs: [#244](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/244)
- **v2.1.1** - chore: vendor classic-UI dynamicPage engine as RM wire-format reference; ci: speed up the watchdog e2e ~23% (bundle-only deploy, batched fixtures, deferred deletes); docs: point AGENTS.md at resources/hub2-source as the reverse-engineering reference; feat: surface pending hub firmware update + health alerts from /hub2/hubData. PRs: [#253](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/253), [#251](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/251), [#255](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/255), [#256](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/256)
- **v2.1.0** - ci: auto-run e2e on trusted fork PRs, gate other contributors; lease waits for a busy hub; ci: e2e dead-man watchdog v2 as a 2nd MCP server — drive deploy through it (kills self-update 504s); docs: standalone-watchdog e2e architecture + pull_request_target trigger gotcha; feat: modularize Rooms + bundle tools into #include libraries + bundle-management tools (#209). PRs: [#246](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/246), [#248](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/248), [#249](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/249), [#247](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/247)
- **v2.0.4** - feat: installAsUserApp install-commit fix + #include smoke test + e2e dead-man watchdog (#209). PRs: [#243](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/243)
- **v2.0.3** - feat: hub_update_package dev tool — one-call app+library deploy at a git ref (#209). PRs: [#242](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/242)
- **v2.0.2** - feat: add hub_list_libraries read tool. PRs: [#241](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/241)
- **v2.0.1** - docs: hub firmware-update research notes + resilience plan; chore: HPM bundle smoke-test library for issue #209 modularization. PRs: [#240](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/240), [#239](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/239)
- **v2.0.0** - build(deps): bump the gradle-dependencies group with 2 updates ([#223](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/223), @app/dependabot); refactor: hub_ rename + consolidation of MCP tool surface (issue #105 PR1A); docs: add issue #105 PR2 backend/server audit game plan; feat: split MCP tool gateways into read-only (hub_read_*) and write-bearing (hub_manage_*); feat: add outputSchema to every MCP tool (issue #105 PR1C); fix: PR2a — correctness & security fixes for the MCP server backend (issue #105); ci: add additive Groovy 2.5 Spock runtime lane (issues #227, #230); feat: PR2b/2c backend robustness, performance, and cleanup (issue #105); feat: universal Read/Write permission masters + per-tool/gateway overrides; fix: PR2-legacy — child-app bug fixes + state hygiene (issue #105); feat: split native-app CRUD into hub_set_rule (RM) + hub_set_native_app (generic) (#137). PRs: [#223](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/223), [#224](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/224), [#226](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/226), [#225](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/225), [#229](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/229), [#231](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/231), [#232](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/232), [#233](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/233), [#235](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/235), [#234](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/234), [#236](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/236)
- **v1.4.5** - fix: complete RM 5.1 Periodic Schedule trigger support. PRs: [#222](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/222)
- **v1.4.4** - chore: pin commons-collections to 3.2.2 (test-only deserialization fix); fix: compareToVariable on the RM condition walker + addTrigger partial-filter + compareToDevice guard. PRs: [#221](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/221), [#220](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/220)
- **v1.4.3** - docs: introducing security policy; Potential fix for code scanning alerts: Workflow does not contain permissions; fix: commit clearActions/replaceActions delete synchronously via full page-form submit (closes #172). PRs: [#218](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/218), [#219](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/219), [#217](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/217)
- **v1.4.2** - feat: importUrl + installAsUserApp + triggerUpdated for app/driver/library install + update tools. PRs: [#213](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/213)
- **v1.4.1** - Revert "refactor: flat-mode tool surface reduction (103 → 95 tools)". PRs: [#216](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/216)
- **v1.4.0** - refactor: flat-mode tool surface reduction (103 → 95 tools). PRs: [#208](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/208)
- **v1.3.15** - docs: codify MCP tool design rules in AGENTS.md + derivative docs (part of #105); docs: vendor hub2 Vue SPA source as reference resource; docs: add PR1 (issue #105 tool audit) game plan to docs/; feat: per-capability reveal walker fixes Required Expression & ifThen Broken Conditions (issue #195 Group A). PRs: [#210](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/210), [#211](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/211), [#214](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/214), [#203](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/203)
- **v1.3.14** - fix: prevent (and detect) IF/END-IF + Repeat structural imbalance (#178). PRs: [#206](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/206)
- **v1.3.13** - fix: drop top-level anyOf from import_native_app input_schema (Haiku 4.5 compat). PRs: [#205](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/205)
- **v1.3.12** - feat: addAction Set-Variable, runCommand variable parameters, Set-Mode modeName. PRs: [#196](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/196)
- **v1.3.11** - feat: MCP readOnlyHint + destructiveHint annotations on every tool. PRs: [#202](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/202)
- **v1.3.10** - fix(get_tool_guide): expose schema-referenced reference sections + add drift lint. PRs: [#201](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/201)
- **v1.3.9** - fix: release-notes generator was picking issue refs instead of PR numbers. PRs: [#200](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/200)
- **v1.3.8** - docs: add CONTRIBUTING.md and link it from styleguide; fix: end beta-status paragraph with bug-report guidance, not dev jargon; PR #181. PRs: [#197](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/197), [#199](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/199)
- **v1.3.7** - test: close issue #141 Section A Spock coverage gaps; ci(hub-e2e): deploy PR source to test hub before running tests; PR #169. PRs: [#193](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/193), [#192](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/192)
- **v1.3.6** - PR #187; PR #174
- **v1.3.5** - feat: optimistic-lock + self-update guard for update_app_code / update_driver_code. PRs: [#189](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/189)
- **v1.3.4** - feat: fold location event history into get_device_history. PRs: [#188](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/188)
- **v1.3.3** - feat(manage_virtual_device): allow custom-driver instantiation via {namespace, name}. PRs: [#168](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/168)
- **v1.3.2** - test: cut gradle test suite time ~87% via per-JVM compile cache + strict-mode CI matrix; feat: add identify-hub LED option to get_hub_info and device_health_check; feat(tools/list, manage_hpm): cursor pagination + R7 doc/spec follow-up. PRs: [#184](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/184), [#186](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/186), [#180](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/180)
- **v1.3.1** - feat: rework generate_bug_report for issue templates, scoped logs, public-safe mode. PRs: [#182](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/182)
- **v1.3.0** - chore(sandbox_lint): enforce tool-count consistency + sync doc drift; feat(manage_hpm): HPM read-only gateway — list_hpm_packages + get_hpm_drift. PRs: [#165](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/165), [#167](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/167)
- **v1.2.1** - feat(manage_app_driver_code): library management (install/update/delete/get_source). PRs: [#164](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/164)
- **v1.2.0** - feat: add clone/export/import_native_app via Hubitat appCloner. PRs: [#158](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/158)
- **v1.1.2** - docs(futureplans): align rule-tool names with PR #134 custom_ rename; feat(manage_app_driver_code): driver-code lifecycle improvements -- sourceFile + bulk + token-economy. PRs: [#162](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/162), [#163](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/163)
- **v1.1.1** - ci: consolidate post-merge automation into release workflow (closes race). PRs: [#160](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/160)
- **v1.1.0** - feat(devices): add poll_until_attribute -- block-poll until attribute matches; PR #92. PRs: [#157](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/157)
- **v1.0.5** - docs: correct AGENTS.md falsehoods and auto-sync CLAUDE.md; feat(get-hub-logs): server-side regex / multi-pattern / time-window filters. PRs: [#156](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/156), [#155](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/155)
- **v1.0.4** - feat(list-devices): server-side label/capability filters + format/fields projection. PRs: [#153](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/153)
- **v1.0.3** - feat(rule-tools): redirect hint when caller passes a built-in RM rule id (addresses #118 Option A). PRs: [#135](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/135)
- **v1.0.2** - docs: add AGENTS.md for AI contributors; PR #91. PRs: [#149](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/149)
- **v1.0.1** - feat: optional flat tool-list mode (toggle off category gateways). PRs: [#136](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/136)
- **v1.0.0** - ci(hub-e2e): self-configuring CI workflow against test hub (closes #77); feat(rm-native): native Rule Machine tools and classic-app CRUD + custom_ rename of MCP rule engine tools. PRs: [#148](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/148), [#134](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/134)
- **v0.11.1** - build(deps): bump gradle-wrapper from 9.4.1 to 9.5.0 in the gradle-dependencies group ([#143](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/143), @app/dependabot); feat(release): author-curated, minor-scoped HPM release notes + PR review tooling. PRs: [#143](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/143), [#146](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/146)
- **v0.11.0** - fix(release): positive-match the skip cascade so recursion guard short-circuits cleanly; PR #120; tests: RM 5.1 native BAT suite — acceptance gate for #120; docs: add Gemini testing results for PR #134; fix(manage_virtual_device): rename "Virtual Presence Sensor" enum entry to "Virtual Presence"; feat(developer-mode): add manage_mcp_self gateway + delete_variable. PRs: [#123](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/123), [#133](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/133), [#138](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/138), [#144](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/144), [#145](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/145)
- **v0.10.1** - test(server): unit-test manage_destructive_hub_ops / manage_apps_drivers / manage_app_driver_code gateways; test(server): unit-test manage_logs / manage_diagnostics / manage_files gateways; PR #75; test(rules): breadth coverage for conditions, actions, triggers, loop guard, error paths (closes #75); test: backfill regression specs from CHANGELOG / release-notes history (closes #76); PR #76; Add get_app_config + list_app_pages (manage_installed_apps gateway); test: backfill sunrise/sunset silent-failure fix + broader silent-device-not-found coverage (#76); PR #77; test(integration): in-harness dispatch drive-through for handleMcpRequest + subscribe/fire (#77); fix(release): push via deploy key to bypass main-branch ruleset. PRs: [#110](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/110), [#111](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/111), [#115](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/115), [#116](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/116), [#112](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/112), [#117](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/117), [#119](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/119), [#122](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/122)
- **v0.10.0** - docs: re-collapse Future Plans + refresh MCP tools list; build(deps): bump the gradle-dependencies group with 2 updates ([#101](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/101), @app/dependabot); fix(lint): scan GString interpolations for sandbox violations; perf(test): cache HubitatAppSandbox parse per spec class (5m → 1.5m); Built-in app visibility + Rule Machine interop (2 new gateways, 7 tools); test(server): unit-test manage_rules_admin / manage_hub_variables / manage_rooms gateways; test(rm-interop): pin registerRmRule warn-log emission and type classification; fix(release): trigger on push to main (fork-PR bot-permission workaround); fix(release): cascade skip flags + retry PR lookup for indexing lag. PRs: [#102](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/102), [#101](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/101), [#103](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/103), [#104](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/104), [#79](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/79), [#106](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/106), [#107](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/107), [#108](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/108), [#109](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/109)
- **v0.9.7** - build: add Groovy/Spock/HubitatCI test harness (#69); test: gateway proxy dispatch + JSON-RPC envelope + resolution paths; ci: silence Groovy 2.5 reflective warnings + run Gradle daemon on JDK 17; chore: migrate hubitat_ci to joelwetzel fork + Dependabot + version-check; docs: credit biocomp and joelwetzel for the test harness; build(deps): bump the github-actions group with 5 updates ([#87](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/87), @app/dependabot); build(deps): bump gradle-wrapper from 8.10 to 9.4.1 in the gradle-dependencies group ([#86](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/86), @app/dependabot); build: assignment syntax for url + exceptionFormat (Gradle 10 prep); docs(futureplans): correct two 'infeasible' claims contradicted by Hubitat docs; test: rule-engine primitive specs (closes #71); chore: migrate test harness from joelwetzel to eighty20results/hubitat_ci. PRs: [#81](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/81), [#82](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/82), [#83](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/83), [#85](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/85), [#88](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/88), [#87](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/87), [#86](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/86), [#89](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/89), [#90](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/90), [#98](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/98), [#100](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/100)
- **v0.9.6** - fix: drop PR reference from packageManifest.json releaseNotes. PRs: [#80](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/80)
- **v0.9.5** - feat: include PR main-commit extended description in release notes. PRs: [#78](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/78)
- **v0.9.4** - fix: release workflow pushes the version tag explicitly; chore: drop unused json import in sandbox_lint.py. PRs: [#67](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/67), [#68](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/68)
- **v0.9.3** - Release automation: bot-driven version bumps + CHANGELOG + release notes sync. PRs: [#66](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/66)
- **v0.9.2** - Enriched `list_devices` summary (new fields: `disabled`, `deviceNetworkId`, `lastActivity`, `parentDeviceId`) + server-side `filter` arg (`enabled` / `disabled` / `stale:<hours>`) applied before pagination — closes the N+1 roundtrip problem for common bulk questions. Fix `get_hub_logs` ordering (now returns most recent entries first; previously returned oldest from the ring buffer) + new `deviceId` / `appId` server-side scope args (~93% payload reduction when scoped).
- **v0.9.1** - New `search_tools`: BM25 natural language search across all 74 MCP tools (core + gateway sub-tools). Searches tool names, descriptions, and parameter names. Returns matching tools ranked by relevance with gateway attribution so the LLM knows how to call them. Inspired by FastMCP 3.1 Tool Search transform. 74 MCP tools total (31 on `tools/list`).
- **v0.9.0** - New tools: `get_performance_stats` (device/app performance stats — method call counts, % busy, cumulative total ms, state size, events, large state flag; sortable by `pct`/`count`/`stateSize`/`totalMs`/`name`) and `get_hub_jobs` (scheduled/running jobs, hub actions), both in `manage_logs` gateway. Enhanced `get_memory_history`: `limit` parameter (default 100) to prevent response-too-large errors, now includes Java heap (`totalJavaKB`, `freeJavaKB`) and direct/NIO buffer memory (`directJavaKB`) per entry with min/max tracking in summary for leak detection. 73 MCP tools total (30 on `tools/list`).
- **v0.8.7** - Add memory diagnostic tools: `get_memory_history` and `force_garbage_collection`, both in `manage_diagnostics` gateway. 71 MCP tools total.
- **v0.8.6** - Bug fix: `days_of_week` condition crash (`Date.format(String, Locale)` not available in Hubitat sandbox).

<details>
<summary><b>Older versions (v0.7.0 – v0.8.5)</b></summary>

- **v0.8.5** - Bug fixes: fix `send_command` Map-parameter handling (Hubitat's JSON parser chokes on nested JSON objects in parameter arrays, falling back to raw String — now extracts embedded JSON objects by brace-matching), fix `get_hub_logs` source filter (was checking timestamp field instead of message field — source searches never matched app/device names), add JSON string-to-Map parsing in rule action parameter converter
- **v0.8.2** - Critical bug fixes: fix rule action execution crash (`log.isDebugEnabled()` not available in Hubitat sandbox — all rule actions were silently failing), fix `send_command` setColor/map-parameter handling (JSON string parameters now auto-parsed into Maps for commands like `setColor` that expect Map arguments)
- **v0.8.1** - Bug fixes: remove dead code (toolEnableRule/toolDisableRule/toolToggleRule), fix stale tool references in messages and docs, update BAT-v2 for final 9-gateway architecture
- **v0.8.0** - Category gateway proxy: consolidate 48 tools behind 9 domain-named gateways, reducing `tools/list` from 69 to 30. 21 core tools stay ungrouped (devices, rules, modes, HSM, update_device, manage_virtual_device, list_virtual_devices, get_hub_info, create_hub_backup, check_for_update, generate_bug_report, get_tool_guide). Merged get_hub_health and get_hub_details into get_hub_info — comprehensive hub info (hardware, health, MCP stats) always available; PII/location data (name, IP, timezone, coordinates, zip code) gated behind Hub Admin Read. Merged enable_rule/disable_rule into update_rule (use `enabled=true/false`). Merged create_virtual_device/delete_virtual_device into manage_virtual_device (with `action` enum). Promoted create_hub_backup, check_for_update, and generate_bug_report to core tools. Dissolved manage_hub_info gateway (radio details moved to manage_diagnostics). Renamed manage_hub_maintenance to manage_destructive_hub_ops, manage_code_changes to manage_app_driver_code. Each gateway shows tool summaries with parameter hints in its description (always visible to LLMs) and returns full schemas on demand. Gateways: manage_rules_admin, manage_hub_variables, manage_rooms, manage_destructive_hub_ops, manage_apps_drivers (read-only), manage_app_driver_code, manage_logs, manage_diagnostics, manage_files. Modeled after ha-mcp PR #637. Breaking change: proxied tools removed from `tools/list` but accessible via gateways.
- **v0.7.7** - Code review round 2: MCP protocol fix (tool errors use isError flag per spec), fix formatAge() singular grammar, short-circuit condition evaluation, fix CI sed double-demotion, consolidate redundant API calls, guard eager debug logging, deduplicate sunrise/sunset reschedule, fix variable_math double atomicState read, efficiency improvements
- **v0.7.6** - Code review: fix hoursAgo calculation bug, fix variable shadowing, centralize version string, extract shared helpers (~90 lines reduced)
- **v0.7.5** - Token efficiency: lean tool descriptions with progressive disclosure via `get_tool_guide` (~27% token reduction)
- **v0.7.4** - Stability: configurable execution loop guard with push notifications, safe room move, resilient date parsing
- **v0.7.3** - Documentation sync (SKILL.md section names match source code structure)
- **v0.7.2** - Device authorization safety + optimized tool descriptions + get_tool_guide (74 tools)
- **v0.7.1** - Auto-backup for delete_rule, testRule flag, bug fixes
- **v0.7.0** - Room management: list_rooms, get_room, create_room, delete_room, rename_room (73 tools)

</details>

<details>
<summary><b>Older versions (v0.0.3 – v0.6.15)</b></summary>

- **v0.6.15** - Room assignment fix: use 'roomId' field (not 'id'), remove from old room before adding to new
- **v0.6.14** - Room assignment: POST /room/save with JSON content type, form-encoded, hub2/ prefix, Grails command object
- **v0.6.13** - Room assignment: try PUT /room (Grails RESTful update), POST /room/save, POST /room/update, probe /room/list for endpoint discovery
- **v0.6.12** - Fix room assignment: use GET /room/addDevice with query params + verification
- **v0.6.11** - Fix room assignment: use /room/ controller endpoints (add device to room)
- **v0.6.10** - Fix room assignment: use fullJson device data for /device/save (Vue.js SPA has no HTML forms)
- **v0.6.9** - Room assignment: scrape device edit page HTML for correct form fields
- **v0.6.8** - Room assignment: capture 500 error response body for diagnosis
- **v0.6.7** - Fix room assignment: add Grails `version` field for optimistic locking
- **v0.6.6** - Room assignment: diagnostic build with device JSON dump
- **v0.6.5** - Fix room assignment: use `deviceTypeId` field (not `typeId`)
- **v0.6.4** - Fix room assignment: extract device data from nested `fullJson.device`
- **v0.6.3** - Fix `update_device` room assignment (500) and enable/disable (404) bugs + debug logging
- **v0.6.2** - Add `update_device` tool (68 tools)
- **v0.6.1** - Fix BigDecimal.round() crash in version update checker (67 tools)
- **v0.6.0** - Virtual device creation and management (67 tools)
- **v0.5.4** - Fix BigDecimal arithmetic with pure integer math in `device_health_check` and `delete_device` (64 tools)
- **v0.5.3** - Fix `BigDecimal.round()` in `device_health_check` (64 tools)
- **v0.5.2** - Fix `device_health_check` error handling (64 tools)
- **v0.5.1** - Fix `get_hub_logs` JSON array parsing (64 tools)
- **v0.5.0** - Monitoring tools and device management (64 tools)
- **v0.4.8** - Fix Z-Wave and Zigbee endpoint compatibility (59 tools)
- **v0.4.7** - Comprehensive bug fixes from code review (59 tools)
- **v0.4.6** - Fix version mismatch bug in optimistic locking (59 tools)
- **v0.4.5** - Smart large-file handling (59 tools)
- **v0.4.4** - Fix bugs found during live Claude.ai testing (59 tools)
- **v0.4.3** - Comprehensive bug fixes + item backup & file manager tools (59 tools)
- **v0.4.2** - Response size safety limits (hub enforces 128KB cap)
- **v0.4.1** - Bug fixes for Hub Admin tools + two-tier backup system
- **v0.4.0** - Hub Admin Tools with Hub Security support (52 tools)
- **v0.3.3** - Multi-device trigger support and validation fixes
- **v0.3.2** - Comprehensive bug fixes (25 bugs verified and fixed)
- **v0.3.1** - Bug fixes from comprehensive v0.3.0 testing
- **v0.3.0** - Rule portability, new action types, conditional triggers (34 tools)
- **v0.2.12** - Fourth code review: Critical UI bug fixes + 16 additional bug fixes
- **v0.2.11** - Third code review (16 fixes)
- **v0.2.10** - Fixed operator handling
- **v0.2.9** - Critical bug fixes from second thorough review
- **v0.2.8** - Thorough code review fixes
- **v0.2.7** - Fixed StackOverflowError on app install/open
- **v0.2.6** - Added `generate_bug_report` tool
- **v0.2.5** - Added UI control for MCP debug log level
- **v0.2.4** - Added version field to `get_logging_status`
- **v0.2.3** - Version bump for HPM release
- **v0.2.2** - **CRITICAL FIX**: Rules with `enabled=true` now persist correctly
- **v0.2.1** - Fixed duplicate `formatTimestamp` method compilation error
- **v0.2.0** - MCP Debug Logging System (5 new diagnostic tools)
- **v0.1.23** - Critical fix for rule creation order
- **v0.1.22** - Major bug fixes: action returns, validation, type coercion
- **v0.1.21** - Fixed negative index vulnerabilities, null safety improvements
- **v0.1.20** - Added `handlePeriodicEvent()`, fixed `cancel_delayed`, 7 missing condition types
- **v0.1.19** - Fixed `time_range` field name compatibility
- **v0.1.18** - Removed `expression` condition type (not allowed in sandbox)
- **v0.1.17** - UI/MCP parity: 6 condition types + 12 action types added to UI
- **v0.1.16** - Fixed duration trigger re-arming
- **v0.1.15** - Fixed "required fields" validation error on rule creation
- **v0.1.14** - Fixed child app label not updating
- **v0.1.13** - Fixed Hubitat sandbox compatibility
- **v0.1.12** - Performance improvements, configurable captured states limit
- **v0.1.11** - Added verification reminders to tool descriptions
- **v0.1.10** - Fixed device label returning null
- **v0.1.9** - Fixed missing condition type validations
- **v0.1.8** - Fixed duration triggers firing repeatedly
- **v0.1.7** - Fixed duration-based `device_event` triggers
- **v0.1.6** - Fixed `repeat` action parameter name
- **v0.1.5** - Fixed `capture_state`/`restore_state` across rules
- **v0.1.4** - Added remaining documented actions
- **v0.1.3** - Major rule engine fixes
- **v0.1.2** - Fixed missing action types
- **v0.1.1** - Added pagination for `list_devices`
- **v0.1.0** - Parent/Child architecture
- **v0.0.6** - Fixed trigger/condition/action save flow
- **v0.0.5** - Bug fixes for device and variable tools
- **v0.0.4** - Added full Rule Engine UI
- **v0.0.3** - Initial release

</details>

---

<details>
<summary><b>Manual Testing Checklist</b></summary>

### UI Rule Management
- [ ] Create a new rule via Hubitat Apps > MCP Rule Server > Add Rule
- [ ] Edit existing rule triggers through the UI
- [ ] Edit existing rule conditions through the UI
- [ ] Edit existing rule actions through the UI
- [ ] Enable/disable rules via the UI toggle
- [ ] Delete a rule with confirmation dialog
- [ ] Use "Test Rule" button (dry run) to verify rule logic
- [ ] Verify rule list displays correctly with status and last triggered time

### Trigger Configuration UI
- [ ] Add device_event trigger and select device/attribute
- [ ] Add button_event trigger with button number selection
- [ ] Add time trigger with time picker
- [ ] Add sunrise/sunset trigger with offset input
- [ ] Add periodic trigger with interval configuration
- [ ] Add mode_change trigger with mode selection
- [ ] Add hsm_change trigger with status selection

### Condition Configuration UI
- [ ] Add device_state condition with operator selection
- [ ] Add time_range condition with start/end time pickers
- [ ] Add mode condition with multi-mode selection
- [ ] Add days_of_week condition with day checkboxes
- [ ] Add variable condition with variable name input
- [ ] Test conditionLogic toggle between "all" and "any"

### Action Configuration UI
- [ ] Add device_command action with command dropdown
- [ ] Add delay action with seconds input
- [ ] Add set_level action with level slider
- [ ] Add if_then_else action with nested action configuration
- [ ] Add set_variable action with scope selection
- [ ] Verify action reordering works correctly

</details>

## Testing

The `tests/` directory contains:

- **`tests/BAT-v2.md`** — Behavior Acceptance Tests (BAT): scripted scenarios for hand-run validation against a live hub.
- **`tests/sandbox_lint.py`** — fast structural lint of the Groovy sandbox patterns (forbidden calls, version-string consistency). Run via `uv run --python 3.12 tests/sandbox_lint.py`.
- **`tests/e2e_test.py`** — the end-to-end suite. **CI-only**: it runs inside the `Hub E2E (test hub)` workflow against the sacrificial test hub and refuses to start anywhere else (it checks for the Actions runner, the cloud-relay base URL, and the hub's `_TEST_HUB_LEASED_BY` lease variable; there is no override). Never point it at a personal hub: its cleanup sweep deletes every `mcp-rm-backup-*.json` rollback baseline in File Manager and forces MCP settings. To exercise a PR on a personal hub use the MCP tools directly (the scenarios in `tests/BAT-v2.md`). `tests/e2e_config.json` (gitignored) is shared with `tests/sdk_conformance_test.py`, which may be run locally.
- **Spock unit tests** under `src/test/groovy/` — run via the Gradle wrapper:

```bash
./gradlew test
```

See [docs/testing.md](docs/testing.md) for the full Spock harness overview, how to add new specs, and the RMUtils mocking recipe for `hub_manage_native_rules_and_apps` tools.

## Contributing

Contributions welcome! Fork the repo, create a feature branch, make your changes, and submit a pull request.

**New MCP tools must ship with unit tests** — both golden-path and error-path coverage. Tool handler tests go under `src/test/groovy/server/`; rule-engine tests under `src/test/groovy/rules/`. See [docs/testing.md](docs/testing.md) for the harness overview, the recipe for adding a new tool spec, and the RMUtils mocking pattern for `hub_manage_native_rules_and_apps`-style tools.

PRs that add tools without tests will be asked to add them before merge. CI (`./gradlew test`) runs on every PR via `.github/workflows/unit-tests.yml`.

## License

MIT License - see [LICENSE](LICENSE)

## Acknowledgments

- Built with assistance from [Claude](https://claude.ai) (Anthropic)
- Inspired by the [Model Context Protocol](https://modelcontextprotocol.io/)
- Inspired by the [Home Assistant MCP](https://github.com/homeassistant-ai/ha-mcp/)
- Thanks to the Hubitat community for documentation and examples
- [biocomp/hubitat_ci](https://github.com/biocomp/hubitat_ci) ([@biocomp](https://github.com/biocomp)) — original Hubitat Groovy unit-testing framework our harness is built on (Apache 2.0)
- [eighty20results/hubitat_ci](https://github.com/eighty20results/hubitat_ci) ([@eighty20results](https://github.com/eighty20results)) — actively-maintained Groovy 3.0 fork of the above, consumed as our test dependency via JitPack (Apache 2.0); previously we used [joelwetzel/hubitat_ci](https://github.com/joelwetzel/hubitat_ci) ([@joelwetzel](https://github.com/joelwetzel)) and migrated to eighty20results for Groovy 3 support and native sandbox mapping of `hubitat.helper.*` helpers
- [@ashwinma14](https://github.com/ashwinma14) - Fix for StackOverflowError on app install ([#15](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/15))
- [@level99](https://github.com/level99) - Enriched `hub_list_devices` summary + server-side `filter` arg ([#63](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/63)) and `hub_get_logs` ordering fix + `deviceId`/`appId` server-side scope ([#64](https://github.com/kingpanther13/Hubitat-local-MCP-server/pull/64))

## Disclaimer

This software is provided "as is", without warranty of any kind. This is an AI-assisted project and may contain bugs or unexpected behavior. Always test automations carefully, especially those controlling critical devices. The authors are not responsible for any damage or issues caused by using this software.
