# Security Policy

## Supported Versions

Security fixes are provided for the current release of MCP Rule Server, installed and updated through Hubitat Package Manager. Older releases are not supported; update to the current release to receive fixes. The package requires Hubitat firmware `2.3.0+`.

Security policy last updated: 2026-10-05.

## Permission Model

Every MCP tool is gated by two universal master toggles, **Read** and **Write**, both **ON by default**:

- **Read** (`enableRead`) exposes every read-only / non-destructive tool. With it OFF, those tools are removed from the client and a cached call is rejected ("Read tools are disabled…").
- **Write** (`enableWrite`) exposes every state-changing tool (device control, modes, variables, rooms, files, native rules, hub admin). With it OFF, those tools are removed and a cached call is rejected ("Write tools are disabled…").

Both masters are enforced centrally at the dispatch chokepoint; only an explicit OFF blocks (unset = ON). The destructive/sensitive write tools additionally require `confirm=true` plus a hub backup within 24h, independent of the Write master. These two masters replace the former separate "Hub Admin Read", "Hub Admin Write", and "Built-in App Tools" toggles.

**Advanced per-tool / per-gateway overrides (deny-only).** Individual tools or whole gateways can be disabled below the masters (Settings > Advanced: Per-tool Overrides). These can only turn tools OFF; a disabled tool drops from `tools/list` and `hub_search_tools` and a cached call returns a distinct "…is disabled in Advanced settings (Per-tool Overrides)…" error.

**Access tokens in responses.** Hubitat shows each app's OAuth access token on its app page, and `hub_get_app_config` returns those pages as the hub renders them, including this server's own endpoint URLs and the URLs of apps such as Maker API. The **Hide access tokens in MCP responses** setting (Advanced page, off by default) replaces access tokens in tool results with `***redacted (access token)***`: `access_token=` URL parameters, string values under `accessToken` / `access_token` keys, and those keys inside JSON carried as a string. A token an app shows in any other form, such as bare text, is not recognized and passes through. Leave the setting off when the AI should read an endpoint URL for you.

**Passwords and credentials in responses.** The **Hide passwords and credentials in MCP responses** setting (Advanced page, on by default) returns password settings, and app and device values and a rule's local variables whose names look like credentials (`apiKey`, `brokerPassword`, `lockCode`, `alarmPin`), as `***redacted (password)***`; the field stays listed and writable. Per-client access tokens always see them hidden, and File Manager snapshots drop them whatever the setting. Masking is best effort: a secret stored under an ordinary name is not recognized, and harmless text that matches a hidden value is hidden with it. An app that prints its own password in an error or a log line has already put it in the hub's log, and hub log history read through `hub_get_logs` is returned as the hub wrote it, without password masking. Where the server repeats such an error in a tool result or in its own log, it masks the password when it can read the stored value. The fix belongs in the app. Turn it off only when the AI should read stored credentials.

**Protected apps.** The app's **Protected apps** picker reserves selected installed-app instances from generic app, native-rule, and Dashboard mutations, even with Developer Mode enabled. The MCP instance is selected automatically on installation and on the first request after upgrading. You can change that selection in the Hubitat app UI, including clearing it; click **Done** to apply the change. Later updates preserve your choice. Reads remain available. Keeping the MCP instance selected also prevents the generic editor from changing this protection setting. Dedicated Developer Mode settings and package-maintenance tools retain their existing permissions; the protected-app list is not editable through `hub_update_mcp_settings`. This is an installed-app mutation boundary, not a sandbox for arbitrary code deployed through authorized developer tools.

The protected-app boundary covers generic installed-app/native-rule tools and both Easy and legacy Dashboard app mutations. It also covers `hub_set_hsm` when HSM is selected (commands that act on HSM rules also when an HSM rule is) and switching Mode Managers when a Mode Manager app is. Dashboard IDs are installed-app instance IDs. Copying/exporting a protected app remains possible when the source is only read; creating a child under a protected parent is refused. The frozen legacy `custom_*` engine is unchanged.

Authorized code maintenance retains its existing gates. The optional `hub_update_app(triggerUpdated=...)` lifecycle refresh additionally requires Developer Mode when its target instance is protected, because it re-submits that instance's Done form and settings. If the refresh is refused, the preceding code save still stands and the result reports `partial:true`, `updatedFired:false`, and repair guidance. Unprotected instances retain their existing refresh behavior.

`hub_delete_device` and `hub_manage_virtual_device(action='delete')` refuse a device that a protected app uses, or when that cannot be checked while an app other than this server is protected; `hub_delete_device` also refuses one a protected app owns. Neither has an override. Other device maintenance retains its existing behavior: `hub_call_device_swap` and `hub_call_device_replace` can change the hardware behind a device that protected apps reference. Their existing master, confirmation, backup, device-access, and per-tool gates still apply; Protected apps does not add a gate to these device operations.

### Intentional change: `hub_get_info` PII default

`hub_get_info` returns personally identifiable / location data — hub name, local IP, time zone, latitude, longitude, zip code, and hub data. As of the universal-masters change, this PII is returned **by default whenever the Read master is ON** (the default state). Previously it required an explicit opt-in toggle. This is an intentional change: because the local network is the trusted zone and the Read master already governs all read access, PII rides with the Read master rather than a separate gate. To withhold this PII, turn the **Read master OFF** — `hub_get_info` then omits those fields and includes a `readDisabledNote` explaining the exclusion. (Non-PII hardware/health/MCP-stats fields remain available regardless.)

## Reporting a Vulnerability

Please report security issues privately through GitHub's **Report a vulnerability** flow for this repository if it is available.

Do not include access tokens, hub IDs, endpoint URLs, or other secrets in public issues or pull requests. If private reporting is not available, open a GitHub issue with a brief, non-sensitive summary and state that you have security details to share privately.

We will review reports as time allows and publish fixes in the latest release when appropriate.
