/**
 * MCP Rule Server for Hubitat
 *
 * A native MCP (Model Context Protocol) server that runs directly on Hubitat
 * and lets AI assistants control devices and create automations.
 *
 * Version: 6.2.3 - Enriched list_devices summary + server-side filter (disabled, enabled, stale:N)
 *
 * Installation:
 * 1. Go to Hubitat > Apps Code > New App
 * 2. Paste this code and click Save
 * 3. Click "OAuth" button, then "Enable OAuth in App"
 * 4. Save again
 * 5. Add MCP Rule (child app) code as well
 * 6. Go to Apps > Add User App > MCP Rule Server
 * 7. Select devices to expose, click Done
 * 8. Open app to get endpoint URL with access token
 */

// Hubitat creates a fresh script instance for each concurrent app execution, so
// locking on `this` does not serialize them. A static @Field is shared by every
// execution of this single-instance app and gives the compound reservations below
// one short JVM critical section without serializing tool work.
@groovy.transform.Field static final Object WRITE_RESERVATION_LOCK = new Object()
// Saving new code recompiles the class and resets this, so only the first request after a
// load reads the setup marker; initialize() records it, and a mismatch re-runs initialize().
@groovy.transform.Field static volatile boolean SETUP_CURRENT = false
@groovy.transform.Field static volatile long SETUP_RETRY_AT = 0L
@groovy.transform.Field static final Object SETUP_REFRESH_LOCK = new Object()
@groovy.transform.Field static final Set LIVE_WRITE_EXECUTIONS = new java.util.HashSet()
// A detached slice's view of the settings its request read (see _requestSettingsSnapshot); set for
// the slice and cleared after it, so it outlives the per-tool cache clear but never a worker run.
@groovy.transform.Field Map REQUEST_SETTINGS = null
// The backup toggles as the request's own execution read them. A detached write runs in a
// scheduled job, and on some hub builds that job reads a setting changed since the app loaded
// as its old value; the request's view travels with the work item instead.
private Map _requestSettingsSnapshot() {
    [backupBeforeRuleEdits: settings?.backupBeforeRuleEdits?.toString(), backupEveryRuleWrite: settings?.backupEveryRuleWrite?.toString(),
     cloud: _isCloudRequest()]
}
private void _keepRequestSettings(Map snap) { REQUEST_SETTINGS = snap ?: null }
private String _requestSetting(String key) { (REQUEST_SETTINGS ?: [:]).get(key)?.toString() }
// A backup toggle as this execution should see it: the request's own view inside a detached slice.
private String _effectiveBackupSetting(String key) {
    (REQUEST_SETTINGS instanceof Map && (REQUEST_SETTINGS as Map).containsKey(key)) ? _requestSetting(key) : settings?.get(key)?.toString()
}
// Ordinary-write leases, keyed by leaseId. The global write cap is overload
// protection, not crash safety: nothing here has to survive a recompile, and a
// durable lease would cost two hub DB round trips on EVERY write call. A killed
// execution that skipped its finally is aged out by the TTL sweep instead.
// Touched only while holding WRITE_RESERVATION_LOCK.
@groovy.transform.Field static final Map WRITE_REQUEST_LEASES = new java.util.HashMap()
@groovy.transform.Field static final Map MRTR_WORK_ITEMS = new java.util.HashMap()
@groovy.transform.Field static final Map MRTR_TERMINAL_EVIDENCE = new java.util.HashMap()
// Per-app scheduler hints for the in-memory MRTR records. Touched only under
// WRITE_RESERVATION_LOCK.
@groovy.transform.Field static final Map MRTR_CLEANUP_SCHEDULES = new java.util.HashMap()
// Copy-on-write deadline snapshots let warm reads bypass the write mutex. Publish
// only under WRITE_RESERVATION_LOCK; never mutate a published map in production.
@groovy.transform.Field static volatile Map MRTR_CLEANUP_CHECK_AT = [:]
// Per execution: never pass this clock into a destructive inner wizard operation.
@groovy.transform.Field Long mrtrWorkerSliceStartedAt = null
@groovy.transform.Field Map deviceReadContext = null
// Set while executeTool runs a leaf inside the load-limiter retry, so nested calls are not retried again.
@groovy.transform.Field boolean loadLimiterRetryActive = false
// Per execution: the per-client token this /mcp request came in on ([id, label]), set by
// _resolveCaller. Null is the main token and non-request contexts (UI, schedules), except an
// MRTR worker or server-side resume, which restores the client that started the write.
@groovy.transform.Field Map callerClient = null
// When this execution's MCP request started; the load-limiter retry weighs its repeat against the time budget.
@groovy.transform.Field Long requestStartedAt = null
// JVM-live /logs/json snapshot behind hub_get_logs' stats and job modes (see _logsJsonSnapshot in
// McpDiagnosticsLib). Keys: snapshot (the page's tables and summary + at), fetchId
// (monotonic; fences a stale worker's publish), fetchStartedAt (in-flight marker owned by
// fetchId), fetchError (last worker failure, at + message).
@groovy.transform.Field static final Map LOGS_JSON_SNAPSHOT = new java.util.HashMap()
@groovy.transform.Field static final Map NATIVE_LOG_SNAPSHOTS = new java.util.HashMap()
// Redacted immutable device pages; bounded in memory so changing telemetry cannot split a read.
@groovy.transform.Field static final Map DEVICE_READ_SNAPSHOTS = new java.util.LinkedHashMap()
// Native hub logs retain the history; each app keeps a bounded, lazy JVM view.
@groovy.transform.Field static final Map DEBUG_LOG_BUFFERS = new java.util.HashMap()
@groovy.transform.Field static final Map CAPTURE_STORES = new java.util.HashMap()
// Latest committed backup view bridges stale worker snapshots; every source, library,
// native-rule and pre-restore backup file/manifest writer shares this monitor. Per-app
// entries mirror the index file; publication enforces retention.
@groovy.transform.Field static final Map ITEM_BACKUP_MANIFESTS = new java.util.HashMap()
// The backup index lives in File Manager, not app state: every atomicState access
// parses and serialises the app's whole state blob.
@groovy.transform.Field static final String ITEM_BACKUP_INDEX_FILE = "mcp-backup-index.json"
// Default and ceiling for the backupBudgetMb setting: indexed backup bytes kept across every
// item before the oldest backups are evicted, whatever item they belong to. The ceiling
// (1 TB) keeps the byte count far from long overflow.
@groovy.transform.Field static final long ITEM_BACKUP_DEFAULT_BUDGET_MB = 10L
@groovy.transform.Field static final long ITEM_BACKUP_MAX_BUDGET_MB = 1000000L
// Unparseable backupBudgetMb values already warned about, so the warning is logged once.
@groovy.transform.Field static final Set ITEM_BACKUP_BUDGET_WARNED = java.util.Collections.synchronizedSet(new java.util.HashSet())
// Message prefix of the error _itemBackupManifest() throws when the index cannot be loaded.
@groovy.transform.Field static final String ITEM_BACKUP_INDEX_UNAVAILABLE = "Backup index unavailable"
// <name>_backup_<ts> copies hub_write_file / hub_delete_file keep per file name.
@groovy.transform.Field static final int FILE_BACKUP_COPIES = 5
// Apps whose legacy atomicState index was copied to the file but not yet removed from
// app state; the next successful index write retries the removal. Guarded by
// ITEM_BACKUP_MANIFESTS.
@groovy.transform.Field static final Set ITEM_BACKUP_LEGACY_PENDING = new java.util.HashSet()
// Diagnostics for _withBackupLock operations: current and last holder, so a worker
// waiting on a slow hub call can say so. Direct synchronized helpers do not record holders.
@groovy.transform.Field static final Map ITEM_BACKUP_LOCK_STATE = new java.util.HashMap()
// The MRTR records (mrtrRequests), held here only, and a write-through snapshot of
// atomicState.packageDeployInFlight: every atomicState access is a hub DB round trip, and one
// tool call reads these keys many times over (the scheduled-worker observation re-reads the
// records every WORKER_POLL_MS). Touched only while holding WRITE_RESERVATION_LOCK.
@groovy.transform.Field static final Map WRITE_STATE_CACHE = new java.util.HashMap()

// Memo of the tool-search corpus fingerprint, kept OUTSIDE the lock-guarded block above:
// unlike those, it is deliberately unsynchronized. Computing it walks the whole catalog,
// which would otherwise happen on EVERY hub_search_tools call just to decide the cache is
// warm. A code deploy recompiles the class and clears it; updated() clears it too. A client that
// flips a legacy toggle changes the catalog without updated(), so the reader first checks that the
// memo's prefix names the current visibility. Concurrent computers race to the same answer. It is
// assigned, not mutated in place; volatile so one handler's result is visible to the next.
@groovy.transform.Field static volatile String TOOL_SEARCH_CORPUS_FP = null
// The BM25 search index (corpus + per-doc tokens, keyed by the corpus fingerprint). A class static,
// NOT atomicState: persisted, the two lists were ~244 KB of app state that Hubitat re-serialised
// on every execution, so every tool call paid for the search index. Cleared, never reassigned,
// so the harness can reset it the way it resets the other statics.
@groovy.transform.Field static final Map TOOL_SEARCH_INDEX = new java.util.HashMap()
// Code-derived metadata is valid for one compiled class, including same-version deploys, and is
// kept apart for the legacy engine shown and hidden (_toolMetadataKey):
// recompilation resets statics without needing updated() or a contributor version bump.
@groovy.transform.Field static final Map TOOL_METADATA_CACHE = new java.util.HashMap()
// Background-worker handoff: every call pays the start delay plus about half a poll. Measured on a
// C-7, 10 ms each saved 20 to 60 ms a call over 50 ms; 0 ms and a 5 ms poll saved nothing more.
// Wait loops poll in-memory records only, so a short step adds no hub or state reads; keep any new
// poll in-memory too.
@groovy.transform.Field static final long WORKER_START_DELAY_MS = 10L
@groovy.transform.Field static final long WORKER_POLL_MS = 10L
// Serialize the one-time protected-app default across concurrent endpoint handlers.
@groovy.transform.Field static final Map PROTECTED_APPS_LOCK = new java.util.HashMap()
// Apps whose Hub Security shed is settled (done, or not due on this firmware). A firmware update or
// redeploy restarts the class, so the check reruns exactly when its answer can change.
@groovy.transform.Field static final Set HUB_SECURITY_CHECKED = new java.util.HashSet()
@groovy.transform.Field static final Map HUB_SECURITY_RETRY_AT = new java.util.HashMap()
// Per-app latest released version, mirrored from state.updateCheck so every result's serverInfo
// skips the state read; filled on first read, then replaced only by handleUpdateCheckResponse.
@groovy.transform.Field static final Map LATEST_VERSION_SEEN = new java.util.HashMap()
// Per-app last recorded header readability; header lookups touch state only on a transition.
@groovy.transform.Field static final Map HEADERS_READABLE_SEEN = new java.util.HashMap()
// Per-app migration completion/backoff; lifecycle resets permit another cleanup attempt.
// Keep this coordination out of durable state so warm requests do no migration I/O.
@groovy.transform.Field static final Set RETIRED_TOOL_STATE_CLEANED = new java.util.HashSet()
@groovy.transform.Field static final Map RETIRED_TOOL_STATE_RETRY_AT = new java.util.HashMap()

definition(
    name: "MCP Rule Server",
    namespace: "mcp",
    author: "kingpanther13",
    description: "MCP Server for Hubitat",
    category: "Automation",
    iconUrl: "",
    iconX2Url: "",
    oauth: [displayName: "MCP Rule Server", displayLink: ""],
    singleInstance: true
)

// Dashboard tools (hub_list_dashboards / get / create (incl. copy) / update / delete), covering both
// Easy Dashboards and legacy Hubitat® Dashboards, are implemented in the McpDashboardsLib library
// (libraries/mcp-dashboards-lib.groovy, inlined into the shipped app by tools/build-release-app.py).
// Gateway entries + dispatch cases stay in this file; defs + impls + per-tool metadata live in the library.
#include mcp.McpDashboardsLib

// issue #209 modularization: room tool implementations live in the McpRoomsLib library
// (libraries/mcp-rooms-lib.groovy). The gateway entries and dispatch cases stay in this file; the
// tool definitions (_getAllToolDefinitions_partRooms) and impl methods live in the library.
#include mcp.McpRoomsLib

// issue #209 modularization: bundle tool implementations (hub_install_bundle / hub_list_bundles /
// hub_delete_bundle / hub_export_bundle) live in the McpBundlesLib library
// (libraries/mcp-bundles-lib.groovy). New tools authored library-first -- their gateway entries
// and dispatch cases stay in this file; the tool definitions (_getAllToolDefinitions_partBundles)
// and impl methods live in the library.
#include mcp.McpBundlesLib

// issue #209 modularization: Visual Rules Builder tool implementations (hub_get_visual_rule /
// hub_set_visual_rule) live in the McpVisualRulesLib library
// (libraries/mcp-visual-rules-lib.groovy), authored library-first. The gateway entries
// and dispatch cases stay in this file; the tool definitions
// (_getAllToolDefinitions_partVisualRules) and impl methods live in the library.
#include mcp.McpVisualRulesLib

// File Manager tools (issue #209 modularization). Gateway entries and dispatch
// cases stay in this file; definitions + impls + per-tool metadata live in the library.
#include mcp.McpFilesLib

// Item-backup tools (issue #209 modularization). The shared backupItemSource
// primitive stays in this file (used by code management + native RM too).
#include mcp.McpItemBackupsLib

// Debug-log + bug-report tools (issue #209 modularization). The logging ENGINE
// (mcpLog/mcpLogError/initDebugLogs/shouldLog) is generic spine and stays in this file.
#include mcp.McpDebugLoggingLib

// Diagnostics + maintenance tools (issue #209 modularization). Captured-state
// accessors move too -- the rule child app reaches them via parent.* dispatch,
// which resolves on the compiled class regardless of source file.
#include mcp.McpDiagnosticsLib

// Hub system tools (issue #209 modularization): info, modes, HSM, backup, power,
// update check. currentVersion() stays in this file (release-bot bump anchor).
#include mcp.McpSystemLib

// Device tools (issue #209 modularization): reads, commands, history, update,
// delete. findDevice/getSelectedDevices stay in this file (generic spine).
#include mcp.McpDevicesLib

// Virtual-device tools (issue #209 modularization).
#include mcp.McpVirtualDevicesLib

// Hub variable + connector tools (issue #209 modularization).
#include mcp.McpVariablesLib

// Legacy custom-rule engine tools (issue #209 modularization). The child app
// (hubitat-mcp-rule.groovy) and the shared validation functions stay in place.
#include mcp.McpCustomRulesLib

// Code-management tools (issue #209 modularization): apps, drivers, libraries
// CRUD + source reads + app-config introspection. backupItemSource and the
// URL-fetch helpers stay in this file (shared across domains).
#include mcp.McpCodeManagementLib

// HPM package tools (issue #209 modularization).
#include mcp.McpHpmLib

// MCP self-admin tools (issue #209 modularization): settings updates + the
// Developer Mode package deploy.
#include mcp.McpSelfAdminLib

// App cloner / export / import tools (issue #209 modularization). Closure-free
// and separable from the native-RM wizard cluster (now in McpNativeRulesLib).
#include mcp.McpAppClonerLib

// Discovery tools (issue #209 modularization): BM25 tool search + the tool-guide
// dispatcher. getToolGuideSections() keeps the section MAP here (sandbox-lint's
// guide-pointer/TOOL_GUIDE.md parity checks anchor on it); a section's text may
// delegate to its domain library's method, which the lint follows to that file.
#include mcp.McpDiscoveryLib
// Native Rule Machine + classic-app tools (issue #209): the RM 5.1 wizard authoring
// retained runtime/control tools and native-app CRUD. The shared classic-dynamicPage wizard
// primitives stay in this file (used by other libraries).
#include mcp.McpNativeRulesLib
#include mcp.McpNativeRuntimeLib
#include mcp.McpNativeModelLib
#include mcp.McpNativeDocumentsLib
#include mcp.McpNativeFormsLib

preferences {
    page(name: "mainPage")
    page(name: "confirmDeletePage")
    page(name: "confirmRegenerateTokenPage")
    page(name: "clientTokensPage")
    page(name: "clientAccessPage")
    page(name: "advancedOverridesPage")
}

def mainPage() {
    _protectedAppIds()
    dynamicPage(name: "mainPage", title: "MCP Rule Server", install: true, uninstall: true) {
        section("MCP Endpoint") {
            input "enableLocalAccess", "bool", title: "Enable local access (LAN endpoint)",
                  defaultValue: true, submitOnChange: true
            input "enableCloudAccess", "bool", title: "Enable cloud access (Hubitat cloud endpoint)",
                  defaultValue: true, submitOnChange: true
            paragraph "A disabled endpoint rejects every request, even one with a valid token. Turning it back on restores access with the same token and URL. With both off, nothing outside the hub can reach this server; this page stays available in the hub UI."
            if (!state.accessToken) {
                paragraph "Click 'Done' to generate access token, then reopen app to see endpoint URLs."
            } else {
                paragraph "<b>Local Endpoint:</b> ${_transportStatusLabel(settings.enableLocalAccess)}"
                paragraph "<code>${getFullLocalApiServerUrl()}/mcp?access_token=${_primaryAccessToken()}</code>"
                paragraph "<b>Cloud Endpoint:</b> ${_transportStatusLabel(settings.enableCloudAccess)}"
                paragraph "<code>${getFullApiServerUrl()}/mcp?access_token=${_primaryAccessToken()}</code>"
                paragraph "Clients that expect header auth can instead send the token as <code>Authorization: Bearer &lt;token&gt;</code> (no <code>?access_token=</code> needed) -- the Hubitat platform accepts it on both endpoints."
                paragraph "<b>App ID:</b> ${app.id}"
                paragraph "<b>Version:</b> ${currentVersion()}"
                if (appUpdateAvailable()) {
                    paragraph "<b style='color: orange;'>&#9888; Update available: v${_latestKnownVersion()}</b> (you have v${currentVersion()}). Update via <a href='https://github.com/kingpanther13/Hubitat-local-MCP-server' target='_blank'>GitHub</a> or Hubitat Package Manager."
                }
                href name: "regenerateToken", page: "confirmRegenerateTokenPage",
                     title: "Regenerate access token",
                     description: "Issue a new token if the current one may be compromised. WARNING: the token is part of the endpoint URL above, so regenerating CHANGES both endpoint URLs -- you must re-copy the new URL into every MCP client afterward."
            }
        }

        section("Device Access") {
            input "selectedDevices", "capability.*", title: "Select Devices for MCP Access",
                  multiple: true, required: false, submitOnChange: true
            if (selectedDevices) {
                paragraph "Selected ${selectedDevices.size()} devices"
            }
            input "bypassDeviceAllowlist", "bool", title: "Bypass Device Allowlist (reach EVERY device)",
                  description: "DANGER: when ON, the MCP server IGNORES the device list above and can read, command, and reconfigure ANY device on the hub by id. The list above no longer limits access. Leave OFF unless you intend to expose the entire hub.",
                  defaultValue: false, submitOnChange: true
            if (settings.bypassDeviceAllowlist) {
                paragraph "<b style='color: red;'>⚠ WARNING: Device allowlist bypass is ON. The MCP server can reach EVERY device on this hub by id, ignoring the device selection above entirely (read, command, and config writes all apply to unlisted devices). Turn this OFF to restore the allowlist.</b>"
            }
        }

        section("Tool Access (Read / Write masters)") {
            paragraph "<b>Read</b> exposes every read-only / non-destructive MCP tool. <b>Write</b> exposes every tool that changes hub or user state. Both default ON; turn one OFF to remove that entire class of tools from the MCP client and reject any cached call. Fine-grained per-tool control lives under <i>Advanced: Per-tool Overrides</i> below."
            input "enableRead", "bool", title: "Enable Read Tools",
                  description: "Expose all read-only tools (list/get/search/diagnostics). Turn OFF for a write-only or fully-locked client.",
                  defaultValue: true, submitOnChange: true
            input "enableWrite", "bool", title: "Enable Write Tools",
                  description: "Expose all state-changing tools (device control, modes, variables, rooms, files, native rules, hub admin). Destructive tools additionally require confirm=true + a recent backup.",
                  defaultValue: true, submitOnChange: true
            if (settings.enableWrite == false) {
                paragraph "<i>Write tools are OFF — the MCP client sees only read tools.</i>"
            }
            href name: "advancedOverrides", page: "advancedOverridesPage",
                 title: "Advanced: Per-tool Overrides, Protected apps & expert settings",
                 description: "Disable individual tools or whole gateways below the Read/Write masters (deny-only), give MCP clients their own tokens with narrower access, choose the apps protected from generic mutations, and configure Origin validation."
        }

        section("Best-Practice Guidance") {
            paragraph "Surfaces this project's best practices to the AI. Reactive hints are always on: a failed write tool's error gains a pointer to that tool's own guide section. The acknowledgment gate below is ON by default."
            input "enableMandatoryBPS", "bool", title: "Require Best-Practice Guide Acknowledgment (write tools)",
                  description: "ON by default. When ON, each write tool is blocked until the AI reads that tool's hub_get_tool_guide section (best_practice_reference lists which section covers which tool) and passes the acknowledgment key published at its top as the bestPracticeKey argument. Each section has its own key, rotating hourly. Reads, the guide, and this settings tool stay reachable, so the AI can never lock itself out. Turn OFF for clients that can't carry the extra context.",
                  defaultValue: true, submitOnChange: true
        }

        section("Developer Mode") {
            paragraph "<b>Developer Mode</b> exposes self-administration capabilities — tools that let an LLM agent or CI/CD pipeline manage the MCP's own configuration, scope, and operational state without requiring manual UI intervention."
            paragraph "<i>Capability categories under this mode (current + planned):</i>"
            paragraph "<ul>" +
                      "<li>Configuration management — toggle states, log levels, tuning parameters</li>" +
                      "<li>Device-access scope — add/remove devices from MCP visibility</li>" +
                      "<li>Hub-variable management — true Hub Variables namespace (Settings → Hub Variables)</li>" +
                      "<li>Artifact cleanup — sweep ephemeral CI/test devices, variables, rules</li>" +
                      "<li>Operational diagnostics + self-healing routines</li>" +
                      "</ul>"
            paragraph "<i>Useful for end-to-end CI/CD automation, agent-driven configuration, and workflows where manual UI ops would be impractical.</i>"
            input "enableDeveloperMode", "bool", title: "Enable Developer Mode Tools",
                  description: "Exposes self-administration tools for MCP-managed configuration and lifecycle changes.",
                  defaultValue: false, submitOnChange: true
            if (settings.enableDeveloperMode) {
                paragraph "<b style='color: red;'>⚠ WARNING: Developer Mode allows the AI assistant to modify which tools it can access (via toggle changes), what device scope it has, how verbose its logging is, and other operational settings. Only enable if you understand and trust the agent's authorization model. Every write is logged at WARN level for audit.</b>"
            }
        }

        // Hidden on firmware >= hubSecurityRetiredFw() -- see that helper for why. Anything still
        // stored is shed by the next save or MCP request; hiding it here only stops new entries.
        // Older hubs still see and use the section.
        if (!_hubSecurityObsolete()) {
            section("Hub Security") {
                paragraph "If <b>Hub Security</b> is enabled on your hub, provide credentials here so Hub Admin tools can authenticate. " +
                          "If Hub Security is NOT enabled, leave this off — Hub Admin tools will work without credentials."
                input "hubSecurityEnabled", "bool", title: "Hub Security Enabled",
                      description: "Turn on if your hub has Hub Security (login) enabled",
                      defaultValue: false, submitOnChange: true
                if (settings.hubSecurityEnabled) {
                    input "hubSecurityUser", "text", title: "Hub Security Username", required: false
                    input "hubSecurityPassword", "password", title: "Hub Security Password", required: false
                }
            }
        }

        // The legacy engine's rule list, shown only while it is on or read-only.
        if (_legacyEngineShown()) {
            section("Automation Rules") {
                def childApps = getChildApps()
                def ruleCount = childApps?.size() ?: 0
                def enabledCount = childApps?.count { it.getSetting("ruleEnabled") } ?: 0
                paragraph "<b>${ruleCount}</b> rules total, <b>${enabledCount}</b> enabled"

                if (childApps && childApps.size() > 0) {
                    childApps.each { childApp ->
                        def ruleName = childApp.getSetting("ruleName") ?: "Unnamed Rule"
                        def isEnabled = childApp.getSetting("ruleEnabled") ?: false
                        def statusIcon = isEnabled ? "✓" : "○"
                        def statusText = isEnabled ? "Enabled" : "Disabled"
                        def ruleData = childApp.getRuleData()
                        def triggerCount = ruleData?.triggers?.size() ?: 0
                        def actionCount = ruleData?.actions?.size() ?: 0
                        def lastRun = ruleData?.lastTriggered ? formatTimestamp(ruleData.lastTriggered) : "Never"

                        href name: "viewRule_${childApp.id}",
                             title: "${statusIcon} ${ruleName}",
                             description: "${statusText} | ${triggerCount} triggers, ${actionCount} actions | Last: ${lastRun}",
                             url: "/installedapp/configure/${childApp.id}"
                    }
                } else {
                    paragraph "<i>No rules created yet. Add a rule to get started.</i>"
                }

                // Child app to add new rules
                app(name: "rules", appName: "MCP Rule", namespace: "mcp", title: "+ Add New Rule", multiple: true)
            }
        }

        section("Settings") {
            // Shown with read-only access on, the engine toggle off and rules installed: it says what the AI can
            // still do with them. With both toggles off the page does not mention the engine's rules (#669).
            def existingRuleCount = _legacyEngineShown() ? (getChildApps()?.size() ?: 0) : 0
            def customEngineExplicitlyOn = settings.enableCustomRuleEngine == true
            def readEnabled = settings.enableRead != false
            if (existingRuleCount > 0 && !customEngineExplicitlyOn) {
                def readonlyNote = readEnabled ? " your AI can still SEE these rules (<code>hub_get_custom_rule</code>) and toggle them enabled/disabled, but cannot create, modify structure, or delete." : " With the Read master also OFF, all custom_* tools are hidden from your AI."
                paragraph "<b>NOTICE: ${existingRuleCount} existing custom MCP rule(s)</b><br>" +
                          "Your ${existingRuleCount} custom MCP rule(s) still fire and work normally. The Custom Rule Engine setting used to be ON by default; it now defaults OFF because the custom MCP rule engine is legacy -- it will continue to receive bug fixes but new feature work goes to native Rule Machine.<br>" +
                          "<b>Current state (toggle OFF):</b>${readonlyNote} Recommended: leave OFF if you have migrated to native Rule Machine. Turn ON only if you actively use your AI to fully manage these rules.<br>" +
                          "For new rule creation, prefer <code>hub_manage_rule_machine</code> hub_set_rule(operation='create') -- those rules are visible in Hubitat's Rule Machine app list and web UI."
            }
            input "enableCustomRuleEngine", "bool", title: "Enable Custom Rule Engine (legacy)",
                  description: "ON = full access to the legacy MCP-managed rule engine: every custom_* tool is shown. OFF (default), with the read-only toggle below also OFF = the server neither shows nor touches the legacy engine; legacy rules already installed keep running. The native Hubitat Rule Machine (governed by the Read/Write masters) is independent of this. Note: Hubitat firmware upgrades may briefly reset Boolean toggles -- verify this stays OFF after each firmware upgrade if you've migrated to native Rule Machine.",
                  defaultValue: false, submitOnChange: true
            input "enableCustomRuleReadOnly", "bool", title: "Legacy rule engine: read-only access",
                  description: "OFF (default) = the legacy engine stays hidden while the toggle above is OFF. ON = your AI can list, inspect and dry-run existing legacy rules (hub_get_custom_rule, hub_test_custom_rule) and switch them on or off (hub_update_custom_rule, enabled only); create/delete/export/import/clone stay hidden. It also shows the engine's variables and captured states, which your AI can change or delete. With the Read master OFF, all custom_* tools stay hidden. No effect while the toggle above is ON.",
                  defaultValue: false, submitOnChange: true
            input "useGateways", "bool", title: "Consolidate tools behind category gateways",
                  description: "When ON (default): tools are organized behind domain-named category gateways so tools/list stays compact for clients that struggle with long tool lists. When OFF: every tool is exposed individually as a top-level MCP tool and hub_search_tools is hidden because its only purpose is finding tools hidden behind gateways. Most LLM clients perform better with the gateway list; turn this off only if your client has its own progressive-disclosure / tool-search layer. Note: other settings (the Read/Write masters, the Custom Rule Engine, and Advanced per-tool/per-gateway overrides) also add or remove entries from tools/list independently of this setting.",
                  defaultValue: true
            input "mcpLogLevel", "enum", title: "MCP Debug Log Level",
                  description: "Controls MCP-accessible debug logs (default: errors only)",
                  options: ["debug": "Debug (verbose)", "info": "Info (normal)", "warn": "Warnings only", "error": "Errors only (recommended)"],
                  defaultValue: "error", required: false
            input "debugLogging", "bool", title: "Log MCP request/response traffic", defaultValue: false,
                  description: "Writes every MCP request, response and notification to Hubitat's log viewer. Other debug output follows the MCP Debug Log Level above."
            if (_legacyEngineShown()) {
                input "maxCapturedStates", "number", title: "Max Captured States",
                      description: "Maximum temporary legacy-rule captures (default: 20); lost on hub restart or app code reload",
                      defaultValue: 20, range: "1..100", required: false
                input "loopGuardMax", "number", title: "Loop Guard: Max Executions",
                      description: "Auto-disable a rule after this many executions within the time window (default: 30)",
                      defaultValue: 30, range: "5..200", required: false
                input "loopGuardWindowSec", "number", title: "Loop Guard: Window (seconds)",
                      description: "Sliding time window for the execution count (default: 60)",
                      defaultValue: 60, range: "10..300", required: false
            }
        }
    }
}

// Method references (this.&name) save the class an inline closure compiles to, but each call through
// one costs far more on the hub than a closure call, so they are used only over small, fixed-size
// lists, never per row (measured: per-row use made log-history reads 16-30x slower).
private Long _snapshotFetchedAt(part) {
    return part instanceof Map && part.snapshot instanceof Map && part.snapshot.fetchedAt instanceof Number ? part.snapshot.fetchedAt as Long : null
}

// A whole number (Integer or Long) between min and max inclusive.
private boolean _isWholeNumberIn(value, long min, long max) {
    return (value instanceof Integer || value instanceof Long) && (value as Long) >= min && (value as Long) <= max
}

// Drops <style>/<script> elements with their bodies, then tags (a brace-matching strip was quadratic, #603).
// A tag is a name, then nothing or attributes that start with name= (or a bare boolean one), with no `<`
// or `>` inside. RM prints comparators and user text as a raw `<` (#508), which must neither open a tag nor
// be swallowed by one (`a<b'...</div>`, `x<y and z' ... c>d`); its own attributes are not always well formed.
String stripHtmlTags(String s) {
    if (s == null || !s.contains("<")) return s
    return s.replaceAll(/(?is)<(style|script)\b[^>]*>.*?<\/\1\s*>/, "")
        .replaceAll(/<(?:\/?[A-Za-z][A-Za-z0-9:_-]*(?:\s+(?:[A-Za-z_:@][\w:.-]*\s*=|(?i:checked|selected|disabled|readonly|multiple|required|hidden|open|nowrap)(?![\w:.=-]))[^<>]*)?\s*\/?|![^<>]*)>/, "")
}

def formatTimestamp(timestamp) {
    if (!timestamp) return "Never"
    try {
        if (timestamp instanceof Number) {
            def date = new Date(timestamp)
            return date.format("yyyy-MM-dd HH:mm:ss")
        } else if (timestamp instanceof String) {
            // Try multiple ISO 8601 formats to handle variations from
            // different firmware versions or upstream APIs
            def formats = [
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",   // Full with millis and offset: 2025-01-15T10:30:00.000+0000
                "yyyy-MM-dd'T'HH:mm:ssZ",         // No millis with offset:      2025-01-15T10:30:00+0000
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",   // Full with millis and Z:     2025-01-15T10:30:00.000Z
                "yyyy-MM-dd'T'HH:mm:ss'Z'",       // No millis with Z:           2025-01-15T10:30:00Z
                "yyyy-MM-dd'T'HH:mm:ss",          // No millis, no timezone:     2025-01-15T10:30:00
                "yyyy-MM-dd HH:mm:ss",            // Space-separated:            2025-01-15 10:30:00
            ]
            for (fmt in formats) {
                try {
                    def date = Date.parse(fmt, timestamp)
                    return date.format("yyyy-MM-dd HH:mm:ss")
                } catch (Exception ignored) {
                    // Try next format
                }
            }
            // No format matched — fall through to raw string truncation below
        }
        return timestamp?.toString()?.take(20) ?: "Unknown"
    } catch (Exception e) {
        return timestamp?.toString()?.take(20) ?: "Unknown"
    }
}

def confirmDeletePage(params) {
    def ruleId = params?.ruleId
    def childApp = getChildAppById(ruleId)

    if (!childApp) {
        return dynamicPage(name: "confirmDeletePage", title: "Rule Not Found") {
            section {
                paragraph "The requested rule could not be found."
                href name: "backToMain", page: "mainPage", title: "Back to Rules"
            }
        }
    }

    def ruleName = childApp.getSetting("ruleName") ?: "Unnamed Rule"
    state.ruleToDelete = ruleId

    dynamicPage(name: "confirmDeletePage", title: "Delete Rule?") {
        section {
            paragraph "<b>Are you sure you want to delete this rule?</b>"
            paragraph "Rule: <b>${ruleName}</b>"
            paragraph "This action cannot be undone."
        }

        section {
            input "confirmDeleteBtn", "button", title: "Yes, Delete Rule"
            href name: "cancelDelete", page: "mainPage", title: "Cancel"
        }
    }
}

// state.accessToken holds every token comma-joined once a client token exists; the first is
// the main one shown in the endpoint URLs.
private String _primaryAccessToken() {
    def raw = state.accessToken?.toString()
    return raw ? raw.split(",")[0].trim() : null
}

// Per-client tokens (firmware 2.5.2 createAnotherAccessToken): id -> [label, token]. Ids are
// never reused, so a later client can never inherit a revoked client's clientTools_<id> etc.
private Map _clientTokens() {
    return (state.clientTokens instanceof Map) ? state.clientTokens : [:]
}

// entry null removes the client.
private void _saveClientToken(String id, Map entry) {
    def tokens = [:] + _clientTokens()
    if (entry == null) tokens.remove(id) else tokens.put(id, entry)
    state.clientTokens = tokens
}

// What the hub currently accepts (getAccessTokens() reads this same list).
private List<String> _liveAccessTokens() {
    def raw = state.accessToken?.toString()
    return raw ? raw.split(",").collect { it.trim() }.findAll { it } : []
}

// The hub's revoke cuts the token out of the comma-joined list and leaves an empty entry behind
// ("main," or ",client"). The hub itself skips empties, but a reader that takes the whole value as
// the main token (the e2e watchdog's peer check) does not, so the list is rewritten without them.
private void _compactAccessTokenList() {
    String compact = _liveAccessTokens().join(",")
    if (state.accessToken?.toString() != compact) state.accessToken = compact
}

// The hub caches each token check for 60 s and revoke/rotate do not clear that cache, so a
// revoked or rotated token still authenticates for up to a minute. Its hash stays here for
// 10 minutes so _resolveCaller refuses it at once. A revoked client token would otherwise
// fall through to main-token access, since it is no longer in clientTokens.
private long _retiredTokenTtlMs() { 10L * 60L * 1000L }

private boolean _retiredWithinTtl(retiredAt, long nowMs) {
    return retiredAt instanceof Number && nowMs - (retiredAt as Long) < _retiredTokenTtlMs()
}

private void _retireAccessToken(String token) {
    if (!token) return
    long at = now()
    def kept = (state.retiredTokenHashes instanceof Map ? state.retiredTokenHashes : [:])
        .findAll { h, t -> _retiredWithinTtl(t, at) }
    kept.put(_mrtrSha256(token), at)
    state.retiredTokenHashes = kept
}

private boolean _isRetiredAccessToken(String token) {
    def retired = state.retiredTokenHashes
    if (!(retired instanceof Map) || !token) return false
    return _retiredWithinTtl(retired.get(_mrtrSha256(token)), now())
}

// A button outcome shown once at the top of the token page; the page is the only place a
// token-management result is visible (warn lines are below the default log level).
private void _clientTokenNotice(String message) { state.clientTokenNotice = message }

def clientTokensPage() {
    String notice = state.clientTokenNotice?.toString()
    if (notice) state.remove("clientTokenNotice")
    dynamicPage(name: "clientTokensPage", title: "Per-client access tokens") {
        if (notice) section { paragraph "<b style='color: red;'>${notice}</b>" }
        section {
            paragraph "Each client token can use both endpoints (subject to its own local/cloud switches), in the URL or as an <code>Authorization: Bearer</code> header. Its access is set on its own page: which tools it can call (every tool that can be granted starts on), Read/Write, local/cloud and the tool-name number. The settings on the main page still apply to every client. Once any client token exists, every client, the main token's included, must send its token as <code>?access_token=</code> or an <code>Authorization: Bearer</code> header. Revoking or rotating one token leaves the main token and every other client untouched, and regenerating the main token keeps these. Needs firmware 2.5.2 or later."
        }
        def tokens = _clientTokens()
        def live = _liveAccessTokens()
        tokens.keySet().sort { it.toString().isInteger() ? (it as Integer) : 0 }.each { id ->
            def client = tokens.get(id)
            section(client.label.toString()) {
                if (!live.contains(client.token)) paragraph "<b style='color: red;'>This token is no longer accepted by the hub.</b> Revoke it and create a new one."
                paragraph "<code>${getFullLocalApiServerUrl()}/mcp?access_token=${client.token}</code>"
                paragraph "<code>${getFullApiServerUrl()}/mcp?access_token=${client.token}</code>"
                href name: "clientAccess_${id}", page: "clientAccessPage", params: [clientId: id.toString()],
                     title: "Access for ${client.label}", description: _clientAccessSummary(id.toString())
                input "rotateClientToken_${id}", "button", title: "Rotate token (changes this client's URL)"
                input "revokeClientToken_${id}", "button", title: "Revoke ${client.label}"
            }
        }
        def untracked = _untrackedAccessTokens()
        if (untracked) {
            section("Untracked tokens") {
                paragraph "<b style='color: red;'>The hub accepts ${untracked.size()} token(s) that belong to no client.</b> They are refused, but revoke them to clean up."
                input "revokeUntrackedTokensBtn", "button", title: "Revoke untracked tokens"
            }
        }
        section("Add a client") {
            input "newClientTokenLabel", "text", title: "Client name, 1-40 characters without commas, not already used (e.g. Claude Desktop)", required: false, submitOnChange: true
            input "createClientTokenBtn", "button", title: "Create token for this client"
        }
    }
}

def clientAccessPage(params) {
    // The page re-renders without params on every submitOnChange, so the client id is kept here.
    if (params?.clientId) state.clientAccessEditing = params.clientId.toString()
    String id = state.clientAccessEditing?.toString()
    def client = id ? _clientTokens().get(id) : null
    dynamicPage(name: "clientAccessPage", title: client ? "Access for ${client.label}" : "Client not found") {
        if (!client) {
            section { paragraph "This client token no longer exists." }
            return
        }
        section("Tools") {
            paragraph _wrappedEnumOptionsStyle() + "Pick every tool this client may call."
            input "clientTools_${id}", "enum", title: "Tools this client can call", multiple: true, required: false,
                  options: _clientToolOptions(id), submitOnChange: true
            input "clientToolsAll_${id}", "button", title: "Select all tools"
            input "clientToolsNone_${id}", "button", title: "Deselect all tools"
            paragraph "Every tool that could be granted was on when this token was created; untick what this client should not have. A tool added by a later update stays off for this client until you turn it on here. ${_alwaysGrantedToolNames().sort().join(' and ')} are always included, even with Read off: they only serve documentation and search the tools this client can already see. These tools work only with the main token and cannot be granted: ${_ungrantableToolNames().sort().join(', ')}. A client token also cannot read or change this MCP Rule Server app itself."
        }
        section("Read / Write") {
            input "clientRead_${id}", "bool", title: "Allow read tools", defaultValue: true, submitOnChange: true
            input "clientWrite_${id}", "bool", title: "Allow write tools", defaultValue: true, submitOnChange: true
            paragraph "These can only narrow access: the Read and Write switches on the main page still apply."
        }
        section("Connection") {
            input "clientLocal_${id}", "bool", title: "Allow local access (LAN endpoint)", defaultValue: true, submitOnChange: true
            input "clientCloud_${id}", "bool", title: "Allow cloud access (Hubitat cloud endpoint)", defaultValue: true, submitOnChange: true
        }
        section("Tool names") {
            input "clientToolNumber_${id}", "enum", title: "Number in this client's tool names (hub3_get_info)",
                  options: [main: "Same as the main token", none: "No number"] + (0..9).collectEntries { [(it.toString()): "hub${it}_".toString()] },
                  defaultValue: "main", required: false, submitOnChange: true
        }
    }
}

// Tools that stay with the main token: MCP self-administration, the Developer Mode deploy and
// code management.
Set _ungrantableToolNames() {
    def names = ["hub_update_mcp_settings"] as Set
    names.addAll(getDeveloperModeOnlyToolNames())
    names.addAll(getGatewayConfig().hub_manage_code?.tools ?: [])
    return names
}

// Documentation and search over what the client already sees, kept even with the client's Read
// off: without the guide a client could never pass the best-practice gate on a granted write.
Set _alwaysGrantedToolNames() { ["hub_get_tool_guide", "hub_search_tools"] as Set }

// Tools whose appId names an installed app. A client token may not point them at this app: its
// pages and state carry every access token, and its settings are every client's access.
private Set _installedAppTargetTools() {
    return ["hub_get_app_config", "hub_export_native_app", "hub_clone_native_app",
            "hub_set_native_app", "hub_delete_native_app", "hub_set_app_disabled",
            "hub_get_rule", "hub_get_visual_rule",
            "hub_set_visual_rule", "hub_call_rule",
            "hub_set_rule_private_boolean", "hub_set_rule"] as Set
}

// Every argument these tools accept as the target app: appId, the cloner's sourceAppId alias,
// the rule tools' ruleId and hub_set_rule's parentId, each a single id or a list.
private boolean _targetsThisApp(Map args) {
    String self = app?.id?.toString()
    if (!self || args == null) return false
    return ["appId", "sourceAppId", "ruleId", "parentId"].any { key ->
        def target = args.get(key)
        def ids = (target instanceof Collection) ? target : [target]
        // Compare canonical ids: " 7" or "7.0" names the same app as 7 once a tool parses it.
        ids.any { it != null && (it.toString() == self || _exactIntId(it)?.toString() == self) }
    }
}

// Client-token lifecycle shared by the token page buttons and hub_update_mcp_settings(clientToken).
// Each returns [success: true, ...] or [success: false, error: <text for the page or the caller>].
Map _createClientToken(String rawLabel) {
    String label = rawLabel?.trim()
    if (!label || label.length() > 40 || label.contains(",") || _clientTokens().values().any { it?.label == label }) {
        String named = label ? " ('${label}' is not)" : ""
        return [success: false, error: "No token created: the client name must be 1-40 characters, contain no comma, and not already be used${named}."]
    }
    String token = null
    try {
        token = createAnotherAccessToken()?.toString()
    } catch (Exception e) {
        mcpLogError("server", "createAnotherAccessToken failed for client '${label}'", e)
    }
    if (!token || !_liveAccessTokens().contains(token)) {
        return [success: false, error: "No token created for '${label}': the hub did not issue one (per-client tokens need firmware 2.5.2 or later)."]
    }
    int next = (state.nextClientTokenId instanceof Number) ? (state.nextClientTokenId as int) : 1
    String id = next.toString()
    _saveClientToken(id, [label: label, token: token])
    state.nextClientTokenId = next + 1
    // Starts with every grantable tool on; a tool added by a later update is not in this list, so it
    // stays off for the client until the owner turns it on.
    _selectAllClientTools(id)
    mcpLog("warn", "server", "MCP client token created for '${label}'")
    return [success: true, clientId: id, label: label, token: token]
}

Map _revokeClientToken(String id) {
    def client = _clientTokens().get(id)
    if (!(client instanceof Map)) return [success: false, error: "No client token with id ${id}."]
    // Fail closed: the client stays listed (and revocable) unless the token is gone from the hub's
    // token list, so a failed revoke never hides a token that still works.
    boolean revoked = false
    try {
        revokeSpecificAccessToken(client.token)
        _compactAccessTokenList()
        revoked = !_liveAccessTokens().contains(client.token)
    } catch (Exception e) {
        mcpLogError("server", "revokeSpecificAccessToken failed for client '${client.label}'", e)
    }
    if (!revoked) return [success: false, error: "'${client.label}' was not revoked: its token is still in the hub's token list. Try Revoke again."]
    _retireAccessToken(client.token)
    _saveClientToken(id, null)
    _nfForgetCaller(id)
    ["clientTools", "clientRead", "clientWrite", "clientLocal", "clientCloud", "clientToolNumber"].each {
        app.removeSetting("${it}_${id}".toString())
    }
    mcpLog("warn", "server", "MCP client token revoked for '${client.label}'")
    return [success: true, clientId: id, label: client.label]
}

Map _rotateClientToken(String id) {
    def client = _clientTokens().get(id)
    if (!(client instanceof Map)) return [success: false, error: "No client token with id ${id}."]
    // resetSpecificAccessToken returns nothing; the new token is the one the list gained.
    def before = _liveAccessTokens() as Set
    String fresh = null
    try {
        resetSpecificAccessToken(client.token)
        fresh = _liveAccessTokens().find { !before.contains(it) }
    } catch (Exception e) {
        mcpLogError("server", "resetSpecificAccessToken failed for client '${client.label}'", e)
    }
    if (!fresh) return [success: false, error: "'${client.label}' was not rotated: the hub did not issue a new token. Its current URL still works."]
    _retireAccessToken(client.token)
    _saveClientToken(id, [label: client.label, token: fresh])
    mcpLog("warn", "server", "MCP client token rotated for '${client.label}'; that client must re-copy its URL")
    return [success: true, clientId: id, label: client.label, token: fresh]
}

// Tokens the hub accepts that are neither the main token nor any client's (see _resolveCaller).
List<String> _untrackedAccessTokens() {
    def known = ([_primaryAccessToken()] + _clientTokens().values().collect { it?.token }) as Set
    return _liveAccessTokens().findAll { !known.contains(it) }
}

Map _revokeUntrackedAccessTokens() {
    def untracked = _untrackedAccessTokens()
    untracked.each { token ->
        try {
            revokeSpecificAccessToken(token)
            _compactAccessTokenList()
            _retireAccessToken(token)
        } catch (Exception e) {
            mcpLogError("server", "revokeSpecificAccessToken failed for an untracked token", e)
        }
    }
    def left = _untrackedAccessTokens()
    if (untracked) mcpLog("warn", "server", "Revoked ${untracked.size() - left.size()} untracked access token(s)")
    return left ? [success: false, error: "${left.size()} untracked token(s) are still in the hub's token list. Try again."] : [success: true, revoked: untracked.size()]
}

// One client's access as stored, for hub_update_mcp_settings(clientToken).
Map _clientAccessView(String id) {
    Map view = [tools: (_clientAllowedTools(id) - _alwaysGrantedToolNames()).sort(),
            read: _clientAllows(id, "clientRead"), write: _clientAllows(id, "clientWrite"),
            local: _clientAllows(id, "clientLocal"), cloud: _clientAllows(id, "clientCloud"),
            toolNumber: (_clientSetting(id, "clientToolNumber") ?: "main").toString()]
    int kept = _hiddenLegacyGrants(id).size()
    if (kept) view.note = "${kept} more saved grant(s) are for tools this server does not offer now. A new tools list keeps them; an empty list removes every grant.".toString()
    return view
}

// A client's saved grants on legacy tools while that engine is hidden: unusable, and in no list the caller sees.
private List _hiddenLegacyGrants(String id) {
    _legacyEngineShown() ? [] : (_withSavedLegacy(_clientSetting(id, "clientTools"), [:]).keySet() as List)
}

// Validates a client access change ({tools, read, write, local, cloud, toolNumber}, every key
// optional; tools is a list of tool names or "all") and returns the setting writes it implies.
// Throws IllegalArgumentException before anything is written.
Map _clientAccessWrites(String id, Map access) {
    def writes = [:]
    def unknown = access.keySet().findAll { !(it in ["tools", "read", "write", "local", "cloud", "toolNumber"]) }
    if (unknown) throw new IllegalArgumentException("Unknown clientToken.access keys: ${unknown.sort()}. Allowed: tools, read, write, local, cloud, toolNumber.")
    if (access.containsKey("tools")) {
        def grantable = _grantableToolOptions().keySet()
        // The caller cannot name what it cannot see, so a new list keeps those. An empty list revokes everything.
        def hiddenGrants = _hiddenLegacyGrants(id)
        def tools = access.tools
        if (tools == "all") {
            writes["clientTools_${id}".toString()] = [type: "enum", value: (grantable as List) + hiddenGrants]
        } else if (tools instanceof Collection) {
            def names = tools.collect { it.toString() }.findAll { !_alwaysGrantedToolNames().contains(it) }
            def mainOnly = names.findAll { _ungrantableToolNames().contains(it) }
            if (mainOnly) throw new IllegalArgumentException("These tools work only with the main token and cannot be granted: ${mainOnly.sort()}.")
            def bad = names.findAll { !grantable.contains(it) && !hiddenGrants.contains(it) }
            if (bad) throw new IllegalArgumentException("Unknown tool names in clientToken.access.tools: ${bad.sort()}.")
            writes["clientTools_${id}".toString()] = [type: "enum", value: names ? (names + hiddenGrants).unique() : []]
        } else {
            throw new IllegalArgumentException("clientToken.access.tools must be a list of tool names or \"all\".")
        }
    }
    ["read": "clientRead", "write": "clientWrite", "local": "clientLocal", "cloud": "clientCloud"].each { key, setting ->
        if (!access.containsKey(key)) return
        def value = access.get(key)
        if (value instanceof String && value in ["true", "false"]) value = (value == "true")
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("clientToken.access.${key} must be true or false.")
        writes["${setting}_${id}".toString()] = [type: "bool", value: value]
    }
    if (access.containsKey("toolNumber")) {
        String number = access.toolNumber?.toString()
        if (!(number in ["main", "none"] || number ==~ /^[0-9]$/)) throw new IllegalArgumentException("clientToken.access.toolNumber must be \"main\", \"none\" or a digit 0-9.")
        writes["clientToolNumber_${id}".toString()] = [type: "enum", value: number]
    }
    return writes
}

private void _selectAllClientTools(String id) {
    app.updateSetting("clientTools_${id}".toString(), [type: "enum", value: _clientToolOptions(id).keySet() as List])
}

private Map _clientToolOptions(String id) { _withSavedLegacy(_clientSetting(id, "clientTools"), _grantableToolOptions()) }

// A page saves only the values it offers, so a saved name of the hidden legacy engine stays an option.
private Map _withSavedLegacy(saved, Map options) {
    [saved].flatten().each { if (it && _isLegacyEngineTool(it as String) && !options.containsKey(it)) options.put(it as String, it as String) }
    return options
}

private Map _grantableToolOptions() {
    def meta = getToolDisplayMeta()
    def skip = _ungrantableToolNames() + _alwaysGrantedToolNames()
    def names = getAllToolDefinitions().collect { it.name as String }.findAll { !skip.contains(it) }
    def labelled = names.collectEntries { [(it): "${meta[it]?.title ?: it} (${it})".toString()] }
    return labelled.sort { a, b -> a.value <=> b.value }
}

// settings keys must be real Strings: a GString key misses the map lookup.
def _clientSetting(String id, String name) { settings.get("${name}_${id}".toString()) }

// Client switches default ON: only an explicit false turns one off.
private boolean _clientAllows(String id, String name) { _clientSetting(id, name) != false }

// Leaf tools a client may call; read/write switches and the main-page gates apply on top.
Set _clientAllowedTools(String id) {
    def picked = _clientSetting(id, "clientTools")
    Collection pickedList
    if (picked instanceof Collection) pickedList = picked
    else if (picked) pickedList = [picked]
    else pickedList = []
    Set allowed = pickedList.collect { it.toString() } as Set
    allowed.addAll(_alwaysGrantedToolNames())
    allowed.removeAll(_ungrantableToolNames())
    return _legacyEngineShown() ? allowed : allowed.findAll { !_isLegacyEngineTool(it as String) } as Set
}

private String _clientAccessSummary(String id) {
    def parts = ["${_clientAllowedTools(id).size() - _alwaysGrantedToolNames().size()} tools"]
    if (!_clientAllows(id, "clientRead")) parts << "no read"
    if (!_clientAllows(id, "clientWrite")) parts << "no write"
    if (!_clientAllows(id, "clientLocal")) parts << "no local"
    if (!_clientAllows(id, "clientCloud")) parts << "no cloud"
    return parts.join(", ")
}

// Why the calling client may not use toolName, or null. Gateway names pass when the client can
// see any of their tools; each sub-tool is checked again when the gateway dispatches it.
String _clientToolDenial(String toolName, args = null) {
    if (callerClient == null) return null
    String id = callerClient.id.toString()
    String who = "client '${callerClient.label}'"
    String ext = _externalToolName(toolName)
    def gateway = getGatewayConfig()[toolName]
    if (gateway != null) {
        // Only the client's own settings: a gateway the main-page gates hide keeps their message.
        def clientHidden = _clientHiddenTools()
        if ((gateway.tools ?: []).any { !clientHidden.contains(it) }) return null
        return "${ext} has no tools enabled for ${who}. Ask the hub owner to enable them under Per-client access tokens in the MCP Rule Server app."
    }
    if (_ungrantableToolNames().contains(toolName)) {
        return "${ext} works only with the main access token and cannot be granted to ${who}."
    }
    if (!_clientAllowedTools(id).contains(toolName)) {
        return "${ext} is not enabled for ${who}. Ask the hub owner to enable it under Per-client access tokens in the MCP Rule Server app."
    }
    Map a = (args instanceof Map) ? args as Map : [:]
    if (_installedAppTargetTools().contains(toolName) && (_targetsThisApp(a) ||
            (toolName == "hub_set_rule" && a.args instanceof Map && _targetsThisApp(a.args as Map)))) {
        return "${ext} cannot target the MCP Rule Server app itself from ${who}."
    }
    if (_alwaysGrantedToolNames().contains(toolName)) return null
    boolean isRead = getReadOnlyToolNames().contains(toolName) || _isDeviceReplaceOptionsOnlyCall(toolName, a) || _isDeviceSwapReviewCall(toolName, a) || _isDeviceReadShapedCall(toolName, a) || _isRuleReadCall(toolName, a)
    if (isRead && !_clientAllows(id, "clientRead")) return "Read tools are disabled for ${who}, so ${ext} cannot run."
    if (!isRead && !_clientAllows(id, "clientWrite")) return "Write tools are disabled for ${who}, so ${ext} cannot run."
    return null
}

// Every leaf tool the calling client cannot use, folded into getHiddenToolNames().
private Set _clientHiddenTools() {
    if (callerClient == null) return [] as Set
    String id = callerClient.id.toString()
    def allowed = _clientAllowedTools(id)
    def always = _alwaysGrantedToolNames()
    def readOnly = getReadOnlyToolNames()
    boolean noRead = !_clientAllows(id, "clientRead")
    boolean noWrite = !_clientAllows(id, "clientWrite")
    return _toolCatalogIndexes().names.findAll { name ->
        !allowed.contains(name) || (!always.contains(name) &&
            (name == "hub_set_rule" ? (noRead && noWrite) : (readOnly.contains(name) ? noRead : noWrite)))
    } as Set
}

Map _clientAccessInfo() {
    if (callerClient == null) return null
    String id = callerClient.id.toString()
    def hidden = getHiddenToolNames()
    return [client: callerClient.label,
            readEnabled: _clientAllows(id, "clientRead"), writeEnabled: _clientAllows(id, "clientWrite"),
            localAccessEnabled: _clientAllows(id, "clientLocal"), cloudAccessEnabled: _clientAllows(id, "clientCloud"),
            tools: _clientAllowedTools(id).findAll { !hidden.contains(it) }.collect { _externalToolName(it as String) }.sort()]
}

// The token the hub authenticated this request with, in the hub's own order: a String
// access_token parameter, else the Authorization Bearer value. Null when neither is visible:
// the cloud relay can also carry the token in the URL path, which never reaches the app.
String _requestAccessToken() {
    def queryToken = params?.access_token
    if (queryToken instanceof String && queryToken) return queryToken
    String auth = _requestHeader("Authorization")
    if (auth != null && auth.length() > 7 && auth.substring(0, 7).equalsIgnoreCase("Bearer ")) return auth.substring(7)
    return null
}

// Sets callerClient for a per-client token, or returns the refusal to render. A token that is
// neither a client token nor retired is the main token or the app type's OAuth bearer (the hub
// checked it already, and an OAuth bearer is not in the app's own token list), which keep full
// access as before. A token in that list that is neither the main token nor a client's -- a
// client entry lost to two token-page writes racing -- is refused, never treated as the main one.
def _resolveCaller() {
    callerClient = null
    String token = _requestAccessToken()
    Map clients = _clientTokens()
    if (token == null) {
        if (!clients) return null
        return _callerRefusal(403, "Forbidden: this server has per-client tokens, so the token must arrive as ?access_token= or an Authorization: Bearer header.")
    }
    if (_isRetiredAccessToken(token)) {
        return _callerRefusal(401, "Unauthorized: this access token was revoked or rotated. Copy the current URL from the MCP Rule Server app on the hub.")
    }
    def match = clients.find { cid, c -> c instanceof Map && c.token == token }
    if (match == null) {
        if (token != _primaryAccessToken() && _liveAccessTokens().contains(token)) {
            return _callerRefusal(401, "Unauthorized: this access token belongs to no client. Revoke untracked tokens under Per-client access tokens in the MCP Rule Server app on the hub.")
        }
        return null
    }
    if (!_liveAccessTokens().contains(token)) {
        return _callerRefusal(401, "Unauthorized: this access token was revoked. Copy the current URL from the MCP Rule Server app on the hub.")
    }
    String id = match.key.toString()
    callerClient = [id: id, label: match.value.label?.toString()]
    boolean cloud = _isCloudRequest()
    if (!_clientAllows(id, cloud ? "clientCloud" : "clientLocal")) {
        return _callerRefusal(403, "Forbidden: ${cloud ? 'cloud' : 'local'} access is disabled for client '${callerClient.label}'. Turn it on under Per-client access tokens in the MCP Rule Server app on the hub.")
    }
    return null
}

private def _callerRefusal(int status, String message) {
    return render(status: status, contentType: "application/json",
                  data: groovy.json.JsonOutput.toJson(jsonRpcError(null, -32600, message)))
}

def confirmRegenerateTokenPage() {
    dynamicPage(name: "confirmRegenerateTokenPage", title: "Regenerate access token?") {
        section {
            paragraph "<b>Are you sure you want to regenerate the MCP access token?</b>"
            paragraph "The access token is part of the MCP endpoint URL. Regenerating it <b>immediately changes both the Local and Cloud endpoint URLs</b>."
            paragraph "<b style='color: red;'>&#9888; Every MCP client using the old URL will stop working until you re-copy the new URL.</b> After regenerating, reopen this app and copy the new endpoint URL into each client."
            paragraph "Use this only if the current token may be compromised. This action cannot be undone."
        }

        section {
            input "regenerateTokenBtn", "button", title: "Yes, Regenerate Token"
            href name: "cancelRegenerate", page: "mainPage", title: "Cancel"
        }
    }
}

// Enum multi-select inputs render through the SumoSelect picker, whose stylesheet clamps
// every dropdown option to one ellipsized line (.options li label { text-overflow:ellipsis;
// white-space:nowrap; overflow:hidden }) -- unusable for the rich tool labels on the Advanced
// and per-client access pages, especially on narrow mobile viewports. Page-scoped override:
// open dropdown options wrap and grow (SumoSelect's own multiple-mode padding-left keeps
// wrapped lines clear of the checkbox); the CLOSED field's caption keeps its one-line
// ellipsis on purpose (it is just a summary).
private String _wrappedEnumOptionsStyle() {
    return "<style>" +
        ".SumoSelect > .optWrapper > .options li label { white-space: normal !important; overflow: visible !important; text-overflow: clip !important; word-break: break-word; overflow-wrap: anywhere; line-height: 1.35; padding-top: 2px; padding-bottom: 2px; } " +
        ".SumoSelect > .optWrapper > .options li.opt { height: auto !important; }" +
        "</style>"
}

// #114 Advanced sub-page: deny-only per-tool / per-gateway overrides applied BELOW
// the Read/Write masters. Option lists are generated from the live tool surface so
// they never drift. The two list settings (disabled_tools / disabled_gateways) feed
// getHiddenToolNames() (catalog + search) and the executeTool dispatch guard.
def advancedOverridesPage() {
    _advancedPage(_protectedAppChoices(), buildOverrideOptions())
}

// hub_update_mcp_settings reads the inputs from here too, without the pickers' option lists.
def _advancedPage(Map choices, Map overrideOptions) {
    dynamicPage(name: "advancedOverridesPage", title: "Advanced: Per-tool Overrides & Expert Settings") {
        section {
            paragraph _wrappedEnumOptionsStyle() +
                "Deny-only fine-grained control. These selections are applied <b>below</b> the Read/Write masters: they can only turn things OFF, never re-enable something a master already hid. A disabled tool disappears from tools/list and hub_search_tools everywhere it appears (including shared tools in multiple gateways) and returns a clear error if a cached client still calls it; it remains documented in hub_get_tool_guide."
        }
        section("Per-client access tokens") {
            href name: "clientTokens", page: "clientTokensPage",
                 title: "Per-client access tokens (${_clientTokens().size()})",
                 description: "Give an MCP client its own token with narrower access: which tools it can call, Read/Write, local/cloud and the tool-name number. The main token above is unaffected."
        }
        section("Protected apps") {
            input "protectedAppIds", "enum", title: "Protect installed apps from generic mutations",
                  options: choices.options, multiple: true, required: false,
                  description: "Selected apps cannot be edited, controlled, disabled, deleted, or have children created beneath them through generic app/native-rule/dashboard tools, even with Developer Mode on, and a device they use or own cannot be deleted (this server's own use of a device does not count). Reads and dedicated Developer Mode maintenance remain available."
            if (choices.inventoryUnavailable) {
                paragraph "The installed-app list could not be loaded completely. Only the MCP server and previously protected apps are shown. Existing protection remains active; reopen this page to retry loading the full list."
            }
            paragraph "The MCP server is selected by default. You can remove it or clear the list; later updates preserve your choice. Return to the main page and click Done to apply protection changes."
        }
        section("Disable whole gateways") {
            input "disabled_gateways", "enum", title: "Gateways to disable",
                  description: "Every tool inside a disabled gateway is hidden (including tools shared with other gateways).",
                  options: overrideOptions.gateways, multiple: true, required: false, submitOnChange: true
        }
        section("Disable individual tools") {
            input "disabled_tools", "enum", title: "Tools to disable",
                  description: "Each tool is listed once; disabling it removes it from every gateway it belongs to.",
                  options: overrideOptions.tools, multiple: true, required: false, submitOnChange: true
        }
        // Deny-by-default stays: this only ADDS names. It exists for reverse-proxy / remote-access
        // setups where a browser client's Origin reaches the hub and is neither the hub's own LAN
        // address nor cloud.hubitat.com.
        section("Origin validation") {
            paragraph "A request whose <b>Origin</b> header names a host this server does not recognize is rejected with HTTP 403, as the MCP transport spec requires, to block DNS-rebinding attacks. Recognized: this hub's LAN address, <code>cloud.hubitat.com</code>, loopback, and the hostnames below. A server-to-server MCP client sends no Origin and is unaffected. If a browser client behind a reverse proxy or remote-access service gets a 403, add that hostname here."
            input "additionalAllowedOrigins", "text", title: "Extra Origin hostnames (comma-separated)",
                  description: "e.g. mcp.example.com, hubitat.tailnet-1234.ts.net. Hostnames only; a pasted URL is reduced to its hostname.",
                  required: false
        }
        section("Slow-operation time budgets") {
            paragraph "The cloud relay can end a slow /mcp call while hub-side work continues. Modern MCP clients can continue slow operations with requestState, subject to their retry limits; reaching a client limit does not cancel an active write. Clients on the 2025-11-25 revision have no continuation: a few long calls return their unfinished part for a follow-up call. The concurrency cap limits overlapping writes without a client token. The relay budget defaults ON; the LAN budget defaults OFF."
            input "maxConcurrentWrites", "number", title: "Maximum concurrent writes (0 = unlimited)",
                  description: "Refuse a new write while this many live write requests are active (default: 2; 1 = fully serial; 0 disables the cap). Reads and read-shaped tool modes do not count; abandoned leases expire automatically.",
                  defaultValue: 2, range: "0..100", required: false
            input "relayBudgetMs", "number", title: "Cloud-relay time budget (ms, minimum 6000, 0 = off)",
                  description: "Pause a slow multi-step write over the cloud relay once this many ms have elapsed (default: 6000; positive values below 6000 use 6000). A leg runs to this budget PLUS the step already in flight when it trips (1-2s for a wizard POST on a loaded hub), plus relay overhead, so 6000 lands legs near 8s -- headroom under the ~10s relay ceiling even on a hub whose per-app load limiter is already tripping.",
                  defaultValue: 6000, range: "0..30000", required: false
            input "lanBudgetMs", "number", title: "LAN time budget (ms, minimum 6000, 0 = off)",
                  description: "Pause a slow multi-step write on a LAN request once this many ms have elapsed (default: 0 = off; positive values below 6000 use 6000; set below your MCP client's request timeout).",
                  defaultValue: 0, range: "0..300000", required: false
        }
        section("Per-app load limiter") {
            paragraph "The hub refuses an app's calls (\"generates excessive hub load\") once its busy time on Logs > App Stats passes a share of the hub's uptime. With this on, the server resets the hub's app runtime statistics before that happens, and once more if a call is refused anyway. The reset clears the App Stats tab for every app, not only this one, and restarts every app's limiter count. It runs only while the Write master is on."
            input "autoResetAppRuntimeStats", "bool", title: "Reset the hub's app runtime statistics automatically",
                  description: "ON (default): the server keeps itself clear of the per-app load limiter. OFF: nothing is reset automatically; a refused call names hub_delete_logs(mode='appRuntimeStats') for a manual reset.",
                  defaultValue: true
        }
        section("Access tokens in responses") {
            paragraph "App pages show their OAuth access tokens in plain text, including this server's own endpoint URLs and the URLs of apps such as Maker API. MCP clients read those pages, so the tokens reach the AI client and its transcripts. Turn this on to hide them in what this server returns. Leave it off if you want the AI to read an endpoint URL for you, for example to set up another app."
            input "redactAccessTokens", "bool", title: "Hide access tokens in MCP responses",
                  description: "Leave OFF (default): tokens are returned as the hub shows them. ON: access_token= URL values and accessToken / access_token fields in tool results are replaced with ***redacted (access token)***.",
                  defaultValue: false
        }
        section("Passwords and credentials in responses") {
            input "redactCredentials", "bool", title: "Hide passwords and credentials in MCP responses",
                  description: "ON (default): password settings, and app and device values and a rule's local variables whose names look like credentials (apiKey, brokerPassword, lockCode, alarmPin), read back hidden. This is best effort: a secret under an ordinary name is not recognised, and a harmless value that matches a hidden one can be hidden too. A hidden setting is still listed and can still be written. OFF: they are returned as stored. Per-client tokens always see them hidden. File Manager backups leave out passwords and, except in a Rule Machine rule or Button Rule, credential-named text or number settings either way.",
                  defaultValue: true
        }
        section("Native app edit backups") {
            paragraph "Rule edits take one fresh File Manager snapshot before each changes batch or native editor workflow. A new rule has no earlier version to back up. Delete backups remain enabled independently."
            input "backupBeforeRuleEdits", "bool", title: "Back up before editing a native rule",
                  description: "ON by default. If the snapshot cannot be saved, the edit is refused. One snapshot covers the whole batch or editor workflow, rather than every individual step.",
                  defaultValue: true
            input "backupEveryRuleWrite", "bool", title: "Take a fresh snapshot for every update to other classic apps",
                  description: "OFF (default): an update or form workflow on a classic app other than a Rule Machine rule or Button Rule reuses that app's snapshot from the last hour. ON: each one takes its own fresh snapshot first; with the budget full, oldest-first eviction then removes an app's earlier snapshot while its later ones stay.",
                  defaultValue: false
        }
        section("Backup storage") {
            paragraph "Automatic code and rule backups live in File Manager. File Manager files use hub storage and count toward a full local backup's 100 MiB file limit; database backups leave them out. Backups are removed only when they exceed this budget together, oldest first across every item. Only the backup just taken and a restore in progress are never removed; an item's only backup goes when it is the oldest. When those alone exceed the budget nothing is removed, and the backups stay over it until a later backup's removal reaches them, oldest first."
            input "backupBudgetMb", "number", title: "Backup storage budget (MB)",
                  description: "Total size of the automatic code and rule backups (default: 10; 1 to 1000000).",
                  defaultValue: 10, range: "1..${ITEM_BACKUP_MAX_BUDGET_MB}", required: false
        }
        section("Bug report error retention") {
            paragraph "Every MCP server error is already written to the hub's own Past Logs, which hub_report_issue reads. This option additionally keeps the ten newest errors in app state, so a bug report still includes them after they have rolled out of Past Logs. It costs an app-state write on every error, so it is off by default."
            input "retainReportErrors", "bool", title: "Keep recent errors for bug reports",
                  description: "Leave OFF (default): bug reports read errors from Past Logs only. Turn ON to keep the ten newest errors in app state; turning it back OFF discards them on save.",
                  defaultValue: false
        }
        section("Tool name number") {
            paragraph "Inserts a single digit after the \"hub\" prefix of every MCP tool name on the wire (e.g. hub_get_info becomes hub3_get_info). Lets multiple Hubitat MCP servers coexist in one client without tool-name collisions -- internal behavior is unchanged, only the names the client sees. MCP clients cache the tool list, so refresh or reconnect your client after changing this."
            input "enableHubToolNumber", "bool", title: "Add a digit to every tool name",
                  description: "OFF by default. Turn ON to pick a digit below.",
                  defaultValue: false, submitOnChange: true
            if (settings.enableHubToolNumber) {
                input "hubToolNumber", "enum", title: "Digit to insert",
                      description: "e.g. 3 turns hub_get_info into hub3_get_info.",
                      options: ("0".."9").collect { it }, required: false
            }
        }
        section {
            def dt = (settings.disabled_tools ?: []).size()
            def dg = (settings.disabled_gateways ?: []).size()
            paragraph "Currently disabling <b>${dt}</b> tool(s) and <b>${dg}</b> gateway(s)."
            input "resetOverridesBtn", "button", title: "Reset all overrides"
            href name: "backToMainFromAdvanced", page: "mainPage", title: "Back"
        }
    }
}

// Builds the value->label option maps for the Advanced per-tool overrides
// pickers. The KEYS must stay the bare gateway/tool names -- the stored
// disabled_gateways/disabled_tools settings are matched by name in
// getEffectiveDisabledTools(); only the labels are display sugar. A gateway
// is tagged [read] only when EVERY member tool is read-only.
def buildOverrideOptions() {
    def displayMeta = getToolDisplayMeta()
    def readOnlyNames = getReadOnlyToolNames()
    def gwConfig = getGatewayConfig()
    def gateways = gwConfig.keySet().sort().collectEntries { gwName ->
        def pureRead = gwConfig[gwName].tools.every { readOnlyNames.contains(it) }
        [(gwName): overrideOptionLabel(gwName, displayMeta[gwName], pureRead)]
    }
    def tools = getAllToolDefinitions()*.name.findAll { !gwConfig.containsKey(it) }.sort().collectEntries { toolName ->
        [(toolName): overrideOptionLabel(toolName, displayMeta[toolName], readOnlyNames.contains(toolName))]
    }
    return [gateways: _withSavedLegacy(settings.disabled_gateways, gateways), tools: _withSavedLegacy(settings.disabled_tools, tools)]
}

// One option label for the Advanced per-tool overrides pickers: bare name,
// friendly name, read/write marker, then a one-sentence summary -- scannable
// without having to decode the bare tool names. Falls back to the bare name
// when a display-meta entry is missing so the picker never renders blank.
def overrideOptionLabel(String name, Map meta, boolean isReadOnly) {
    def title = meta?.title ?: name
    def tag = isReadOnly ? "read" : "write"
    def summary = meta?.summary ? " — ${meta.summary}" : ""
    return "${name} — ${title} [${tag}]${summary}"
}

def appButtonHandler(btn) {
    if (btn == "confirmDeleteBtn" && state.ruleToDelete) {
        def childApp = getChildAppById(state.ruleToDelete)
        if (childApp) {
            def ruleName = childApp.getSetting("ruleName") ?: "Unnamed Rule"
            deleteChildApp(state.ruleToDelete)
            log.info "Deleted rule: ${ruleName}"
        }
        state.remove("ruleToDelete")
    } else if (btn == "regenerateTokenBtn") {
        // User-initiated token rotation, which changes both endpoint URLs (the token is in the
        // URL). createAccessToken() replaces EVERY token, client tokens included, so with client
        // tokens present only the main one is swapped in place. initialize()'s !state.accessToken
        // guard is the only other caller, so the token is otherwise stable (never auto-rotated).
        String oldMain = _primaryAccessToken()
        if (_clientTokens()) {
            resetSpecificAccessToken(oldMain)
        } else {
            state.remove("accessToken")
            createAccessToken()
        }
        _retireAccessToken(oldMain)
        mcpLog("warn", "server", "MCP access token regenerated via UI; endpoint URLs changed, clients must re-copy the new URL")
    } else if (btn == "createClientTokenBtn") {
        def created = _createClientToken(settings.newClientTokenLabel?.toString())
        if (created.success) app.removeSetting("newClientTokenLabel")
        else _clientTokenNotice(created.error.toString())
    } else if (btn?.startsWith("revokeClientToken_")) {
        def revoked = _revokeClientToken(btn.substring("revokeClientToken_".length()))
        if (!revoked.success) _clientTokenNotice(revoked.error.toString())
    } else if (btn == "revokeUntrackedTokensBtn") {
        def cleaned = _revokeUntrackedAccessTokens()
        if (!cleaned.success) _clientTokenNotice(cleaned.error.toString())
    } else if (btn?.startsWith("clientToolsAll_")) {
        String id = btn.substring("clientToolsAll_".length())
        if (_clientTokens().containsKey(id)) _selectAllClientTools(id)
    } else if (btn?.startsWith("clientToolsNone_")) {
        String id = btn.substring("clientToolsNone_".length())
        if (_clientTokens().containsKey(id)) app.removeSetting("clientTools_${id}".toString())
    } else if (btn?.startsWith("rotateClientToken_")) {
        def rotated = _rotateClientToken(btn.substring("rotateClientToken_".length()))
        if (!rotated.success) _clientTokenNotice(rotated.error.toString())
    } else if (btn == "resetOverridesBtn") {
        app.removeSetting("disabled_tools")
        app.removeSetting("disabled_gateways")
        mcpLog("info", "server", "Advanced per-tool overrides reset (disabled_tools + disabled_gateways cleared)")
    }
}

def getChildAppById(appId) {
    return getChildApps()?.find { it.id.toString() == appId?.toString() }
}

// ==================== APP LIFECYCLE ====================

def installed() {
    log.info "MCP Rule Server installed"
    _protectedAppIds(true)
    _invalidateToolMetadata()
    synchronized (RETIRED_TOOL_STATE_CLEANED) {
        RETIRED_TOOL_STATE_CLEANED.clear()
        RETIRED_TOOL_STATE_RETRY_AT.clear()
    }
    // A reinstall on an already-loaded class starts from an empty atomicState, so
    // drop the write-reservation leases and snapshot the removed instance left in
    // the statics.
    synchronized (WRITE_RESERVATION_LOCK) {
        WRITE_REQUEST_LEASES.clear()
        _writeStateCacheInvalidate()
    }
    _resetCaptureStore()
    initialize()
}

def updated() {
    log.info "MCP Rule Server updated"
    _protectedAppIds(true)
    _invalidateToolMetadata()
    synchronized (RETIRED_TOOL_STATE_CLEANED) {
        RETIRED_TOOL_STATE_CLEANED.clear()
        RETIRED_TOOL_STATE_RETRY_AT.clear()
    }
    // Shed the retired publication toggle and its migration marker on upgraded hubs. Origin
    // validation is no longer optional, so its old opt-in toggle goes too.
    app.removeSetting("publishOutputSchemas")
    app.removeSetting("enforceOriginValidation")
    atomicState.remove("publishOutputSchemasForcedOff")
    // Error retention is opt-in; switching it off discards what it kept.
    if (settings.retainReportErrors != true) atomicState.remove("reportErrors")
    _retireHubSecuritySettings()
    _cleanupRetiredToolState()
    TOOL_SEARCH_CORPUS_FP = null                  // ...and its in-JVM memo, or the next search reuses a stale key
    synchronized (TOOL_SEARCH_INDEX) { TOOL_SEARCH_INDEX.clear() }   // ...and the in-JVM index itself
    initialize()

    // ===== One-time custom-engine rename migration =====
    // Legacy users had `enableRuleEngine: true` (default ON). When that setting
    // was renamed to `enableCustomRuleEngine` (default OFF), firmware upgrades
    // on 2.5.0.x re-evaluate the renamed Boolean against defaultValue and may
    // flip a user-set `false` back to `true`. Force OFF once: when the legacy
    // setting is still present (proves this is a pre-rename install) AND we've
    // never run this migration AND the new setting is not already false.
    //
    // After this fires once, `state.customEngineMigrated` locks it to a single
    // firing. If a user explicitly toggles ON after migration, their choice
    // persists -- we only correct the firmware-induced flip, not a deliberate
    // user toggle. Subsequent firmware-upgrade re-flips (after the initial
    // migration) are a known quirk the user must spot-check; we don't
    // auto-correct those because updated() fires before mainPage() re-renders
    // the new settings value, and we'd race with user-driven toggle events.
    if (state.customEngineMigrated != true
            && settings.enableRuleEngine != null
            && settings.enableCustomRuleEngine == null) {
        app.updateSetting("enableCustomRuleEngine", [type: "bool", value: false])
        mcpLog("info", "engine-migration", "Forced enableCustomRuleEngine=false (one-time rename migration; legacy enableRuleEngine present)")
    }
    state.customEngineMigrated = true

}

def uninstalled() {
    log.info "MCP Rule Server uninstalled"
    _resetCaptureStore()
    String appKey = _stateOwnerKey()
    synchronized (ITEM_BACKUP_MANIFESTS) {
        ITEM_BACKUP_MANIFESTS.remove(appKey)
        ITEM_BACKUP_LEGACY_PENDING.remove(appKey)
    }
    synchronized (WRITE_RESERVATION_LOCK) {
        MRTR_CLEANUP_SCHEDULES.remove(appKey)
        Map checks = [:] + MRTR_CLEANUP_CHECK_AT
        checks.remove(appKey)
        MRTR_CLEANUP_CHECK_AT = checks
    }
    synchronized (RETIRED_TOOL_STATE_CLEANED) {
        RETIRED_TOOL_STATE_CLEANED.remove(appKey)
        RETIRED_TOOL_STATE_RETRY_AT.remove(appKey)
    }

    // Clean up this app's hub-variable in-use registrations so deleting the
    // app doesn't leave Hubitat warning users about vars no rule references
    // anymore. Diff against our tracked set (NOT removeAllInUseGlobalVar) so we
    // only clear registrations this app made. Idempotent, mirrors the
    // _refreshHubVarInUseRegistrations try/catch pattern.
    ((atomicState.inUseHubVars ?: []) as List).each { name ->
        try { removeInUseGlobalVar(name) } catch (Exception e) { /* idempotent */ }
    }
    atomicState.remove('inUseHubVars')

    // Drop the variable subscriptions and the daily checkForUpdate schedule.
    try { unsubscribe() } catch (Exception e) { /* best-effort teardown */ }
    try { unschedule() } catch (Exception e) { /* best-effort teardown */ }
}

private String _protectedAppId(value) {
    String id = value?.toString()?.trim()
    return id?.isLong() && id.toLong() > 0L ? id.toLong().toString() : null
}

private Set<String> _protectedAppSelection(value) {
    def values = value instanceof Collection ? value : (value == null ? [] : [value])
    return values.collect { _protectedAppId(it) }.findAll { it != null } as Set
}

private Set<String> _protectedAppIds(boolean applyUiSelection = false) {
    def policy = atomicState.protectedAppsPolicy
    if (!applyUiSelection && policy instanceof Map && policy.ids instanceof List) {
        return _protectedAppSelection(policy.ids)
    }
    synchronized (PROTECTED_APPS_LOCK) {
        policy = atomicState.protectedAppsPolicy
        if (policy instanceof Map && policy.ids instanceof List) {
            if (applyUiSelection) {
                policy = [ids: _protectedAppSelection(settings.protectedAppIds) as List]
                atomicState.protectedAppsPolicy = policy
            }
            return _protectedAppSelection(policy.ids)
        }
        def selected = _protectedAppSelection(settings.protectedAppIds)
        String selfId = _protectedAppId(app?.id)
        if (!selfId) return selected
        boolean hasSelection = settings.protectedAppIds != null
        if (!hasSelection) selected.add(selfId)
        try {
            if (!hasSelection) {
                app.updateSetting('protectedAppIds', [type: 'enum', value: selected as List])
            }
            // Publish initialization and its effective selection together: concurrent handlers
            // may retain older settings snapshots. Only installed()/updated() publish UI saves.
            atomicState.protectedAppsPolicy = [ids: selected as List]
        } catch (Exception e) {
            // Keep enforcing the default even if persistence fails; the next caller retries.
            mcpLog('warn', 'server', "Could not save protected-app defaults; protection remains active and initialization will retry: ${e.message}")
        }
        return selected
    }
}

private Map _protectedAppChoices() {
    def selected = _protectedAppIds()
    def options = [:]
    def apps = _collectLiveApps()
    (apps ?: [:]).each { id, details ->
        String key = _protectedAppId(id)
        if (key) {
            String label = stripAppConfigHtml(details.name) ?: 'Installed app'
            options.put(key, "${label} (ID ${key})".toString())
        }
    }
    String selfId = _protectedAppId(app?.id)
    if (selfId && !options.containsKey(selfId)) options.put(selfId, "${app?.label ?: 'MCP Rule Server'} (ID ${selfId})".toString())
    selected.each { id ->
        if (!options.containsKey(id)) options.put(id, "Unavailable app (ID ${id})".toString())
    }
    return [options: options.sort { a, b -> a.value.toString().compareToIgnoreCase(b.value.toString()) },
            inventoryUnavailable: apps == null]
}

private void _requireUnprotectedAppMutation(Object targetId, String operation, Set<String> protectedIds = null) {
    String id = _protectedAppId(targetId)
    if (id && callerClient != null && id == app.id?.toString()) {
        throw new IllegalArgumentException("A per-client access token cannot ${operation} the MCP Rule Server app itself.")
    }
    if (id && (protectedIds != null ? protectedIds : _protectedAppIds()).contains(id)) {
        throw new IllegalArgumentException("App ${id} is protected: cannot ${operation}. Manage Protected apps on the Advanced page of the MCP server's Hubitat app. Developer Mode does not bypass this protection for generic tools.")
    }
}

private boolean _requireUnprotectedAppDeletion(Integer appId, boolean allowMissing = false) {
    // Use one policy snapshot for the entire cascading delete, not a DB read per node.
    def protectedIds = _protectedAppIds()
    _requireUnprotectedAppMutation(appId, "delete", protectedIds)
    if (protectedIds.isEmpty()) return true
    def parsed
    try {
        def text = hubInternalGet("/hub2/appsList")
        parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot verify protected-app protection before deleting app ${appId}: ${e.message}. No app was deleted.")
    }
    if (!(parsed instanceof Map) || !(parsed.apps instanceof List)) {
        throw new IllegalArgumentException("Cannot verify protected-app protection before deleting app ${appId}: the app tree is unavailable. No app was deleted.")
    }
    boolean found = false
    boolean complete = true
    def walk
    walk = { node, boolean belowTarget ->
        if (!(node instanceof Map) || (node.data != null && !(node.data instanceof Map)) ||
                (node.children != null && !(node.children instanceof List))) {
            complete = false
            return
        }
        def rawId = node.data?.id != null ? node.data.id : node.id
        Integer id = null
        if (rawId != null) {
            try {
                if (!(rawId.toString() ==~ /[1-9][0-9]*/)) throw new IllegalArgumentException("Invalid app ID")
                id = rawId.toString().toInteger()
            } catch (Exception ignored) { complete = false; return }
        } else if (node.data != null) {
            complete = false
            return
        }
        boolean affected = belowTarget || id == appId
        if (id == appId) found = true
        if (affected && id != null) _requireUnprotectedAppMutation(id, "delete through parent app ${appId}", protectedIds)
        (node.children ?: []).each { walk(it, affected) }
    }
    parsed.apps.each { walk(it, false) }
    if (!complete) {
        throw new IllegalArgumentException("Cannot verify protected-app protection before deleting app ${appId}: the app tree is incomplete. Retry after the full app inventory is available. No app was deleted.")
    }
    if (!found) {
        // Dashboard deletion is retry-safe; absence is conclusive only after the full walk.
        if (allowMissing) return false
        throw new IllegalArgumentException("App ${appId} is absent from the installed-app tree. Refresh hub_list_apps to confirm the target ID; no app was deleted.")
    }
    return true
}


def initialize() {
    // Invalidate completion before any lifecycle work, including a settings-triggered refresh.
    SETUP_CURRENT = false
    state.remove("setupVersion")
    SETUP_RETRY_AT = now() + 60000L
    boolean setupComplete = true
    _protectedAppIds()
    if (!state.accessToken) {
        createAccessToken()
        log.info "Created access token"
    }
    if (_legacyEngineShown() && !state.ruleVariables) state.ruleVariables = [:]
    // Schedule daily version update check at 3am and run immediately.
    // unschedule() first so each updated()->initialize() cycle declaratively
    // rebuilds the schedule set instead of stacking duplicate cron jobs
    // (mirrors the unsubscribe() symmetry below). Must precede schedule() and
    // checkForUpdate() so the immediate run still fires.
    try {
        unschedule()
        // The load guard's pending jobs went with it; free their latches so they can be scheduled again.
        LOAD_GUARD.remove("seedScheduled")
        LOAD_GUARD.remove("checkPending")
    }
    catch (Exception e) { setupComplete = false; mcpLog("warn", "server", "unschedule() before re-schedule failed: ${e.message} -- duplicate schedules may persist") }
    _mrtrEnsureCleanupScheduled(true)
    _mrtrRearmAutoContinue()
    schedule("0 0 3 ? * *", "checkForUpdate")
    // Only egress to GitHub immediately on first install. state.updateCheck is
    // null until the first check completes; once set, routine settings saves
    // skip the immediate call and rely on the daily schedule + the in-function
    // 24h guard for steady-state freshness.
    if (state.updateCheck == null) checkForUpdate()

    // This app subscribes to nothing; unsubscribe() drops the per-variable "variable:NAME"
    // subscriptions older versions made for their retired change history.
    try { unsubscribe() }
    catch (Exception e) { setupComplete = false; mcpLog("warn", "hub-vars", "unsubscribe() of retired variable subscriptions failed: ${e.message} -- retried on the next setup") }

    // Issue #96 gap 1: register addInUseGlobalVar for every hub variable
    // referenced by any child rule. Hubitat then warns users before they
    // delete/rename a variable that would break a rule. Diff against the
    // previously-tracked set so we removeInUseGlobalVar for vars no
    // longer referenced (rule edited away from the var, rule deleted).
    if (!_refreshHubVarInUseRegistrations()) setupComplete = false
    // While the legacy engine is shown, shed persisted payloads even when no rule accesses captures again.
    if (_legacyEngineShown() && (state.containsKey("capturedDeviceStates") || atomicState.containsKey("capturedDeviceStates"))) {
        countCapturedStates()
    }
    if (setupComplete) {
        state.setupVersion = currentVersion()
        SETUP_RETRY_AT = 0L
        SETUP_CURRENT = true
    } else {
        SETUP_RETRY_AT = now() + 60000L
        _cleanupError("server", "Setup is incomplete; a request after 60 seconds will retry it.")
    }
}

private String _transportStatusLabel(value) {
    return (value != false) ? "<span style='color: green;'>enabled</span>" : "<span style='color: red;'>disabled</span>"
}

// Saving new code does not call updated(), so the subscriptions, schedules and in-use
// registrations initialize() owns would otherwise wait for the next Done click.
private void _refreshSetupAfterUpdate() {
    if (SETUP_CURRENT || now() < SETUP_RETRY_AT) return
    synchronized (SETUP_REFRESH_LOCK) {
        if (SETUP_CURRENT || now() < SETUP_RETRY_AT) return
        try {
            if (state.setupVersion == currentVersion()) {
                SETUP_CURRENT = true
                return
            }
            mcpLog("info", "server", "Refreshing setup for ${currentVersion()} (was ${state.setupVersion ?: 'unrecorded'})")
            initialize()
        } catch (Exception e) {
            SETUP_RETRY_AT = now() + 60000L
            _cleanupError("server", "Setup refresh after an update failed; a request after 60 seconds will retry it: ${_cleanupFailureDetail(e)}")
        }
    }
}


// ==================== MCP REQUEST HANDLERS ====================

mappings {
    // Server-to-server only; no CORS/OPTIONS by design (token-in-query local
    // endpoint). Browser/cross-origin clients are out of scope, and Hubitat
    // render() cannot emit Access-Control-* headers from a mapped endpoint, so
    // no OPTIONS handler is registered (a stub would only pretend to do CORS).
    path("/mcp") {
        action: [
            GET: "handleMcpGet",
            POST: "handleMcpRequest"
        ]
    }
    path("/health") {
        action: [GET: "handleHealth"]
    }
}

// The hub's hard JSON-RPC response cap (131072 = 128 KiB). Method-constant, not `private static final`
// (script-scope rejects the field in the Hubitat sandbox). Only the outer render guard derives from it (on the LAN,
// and for tools/list over the cloud); tool results are held to the separate cap in _responseSizeLimitBytes().
def hubResponseCapBytes() { 131072 }

// One tool-result cap on every transport. The cloud relay dropped a tool result of 104,261 bytes as a 504 even
// though the hub answered (99,689 bytes delivered), yet a 110,839-byte tools/list (120,447 escaped) has passed;
// the escaped size below may be the real limit, and this cap keeps tool results under the measured drop. The LAN
// could take more, but a background worker has no request to name the transport, so a per-transport cap could
// size a cloud result against the LAN's cap.
def _responseSizeLimitBytes() { 99000 }

// The cloud relay sends the response body as a JSON string inside its own message, so the body is escaped once
// more there: every backslash and quote counts twice. The hub refuses a cloud message over 128,000 bytes and
// the reply is lost in transit; its own wrapper counts too, so on a C-7 a body escaping to 127,827 bytes arrived and
// one of 127,835 did not. The limit here leaves room for a longer wrapper. A result escape-heavy enough to pass _responseSizeLimitBytes()
// can still fail this; like that cap, it holds on every transport.
def _relayMessageLimitBytes() { 127500 }

// A serialized tools/call response's size against _responseSizeLimitBytes(), counting both limits: the bytes as sent,
// and the bytes escaped once more as the relay carries them, scaled onto the same cap. Page sizers measure with this,
// so a page that fits never trips the relay check and loses its cursor.
int _resultFitBytes(String responseJson) {
    int wire = responseJson.getBytes("UTF-8").length
    if (wire * 2 <= _relayMessageLimitBytes()) return wire
    long relay = groovy.json.JsonOutput.toJson(responseJson).getBytes("UTF-8").length
    return Math.max(wire, (int) ((relay * _responseSizeLimitBytes() + _relayMessageLimitBytes() - 1) / _relayMessageLimitBytes()))
}

// The size, as _resultFitBytes counts it, of the tools/call response a tool result becomes: the result's JSON as
// the text content, so its quotes are escaped again.
int _toolResultEnvelopeBytes(Map result) {
    // Measured as given, without access-token redaction: the form fitters redact a reply once before measuring it;
    // the other callers measure it unredacted.
    _resultFitBytes(groovy.json.JsonOutput.toJson(jsonRpcResult(0, [content: [[type: 'text', text: groovy.json.JsonOutput.toJson(result)]]])))
}

// Cuts the middle out of text too long for a reply, keeping its first and last characters, as many as given: the
// head says what went wrong and the tail carries any advice appended to it. Text within first + last + room, or whose
// cut would save no more than the marker adds, is left whole, and a cut never splits a surrogate pair. Access tokens
// are hidden first, when that setting is on: the response's own redaction finds a token by its access_token= label,
// which a cut can remove while keeping the token. The numbers are untyped: a typed number beside an own-method call
// makes Groovy 2.4 compile the statement twice, and the server class is near its constant-pool limit.
String _cutTextMiddle(Object text, first, last, room, String marker) {
    def s = text?.toString()
    def keep = first + last + room
    if (s == null || s.length() <= keep) return s
    if (_redactsAccessTokens()) s = _redactAccessTokens(s)?.toString()
    if (s.length() <= keep) return s
    def end = first, start = s.length() - last
    def before = end > 0 ? (int) s.charAt(end - 1) : 0, after = last > 0 ? (int) s.charAt(start) : 0
    if (before >= 0xD800 && before <= 0xDBFF) end--
    if (after >= 0xDC00 && after <= 0xDFFF) start++
    String cut = marker ?: " [... ${start - end} characters cut to fit the response limit ...] ".toString()
    start - end <= cut.length() ? s : s.substring(0, end) + cut + s.substring(start)
}

def handleHealth() {
    if (!_transportEnabled()) {
        return render(status: 403, contentType: "application/json",
                      data: groovy.json.JsonOutput.toJson([status: "forbidden", error: _transportDisabledMessage()]))
    }
    def ident = serverIdentity()
    return render(contentType: "application/json", data: groovy.json.JsonOutput.toJson([
        status: "ok",
        server: ident.name,
        version: ident.version
    ]))
}

// POST-only: this MCP endpoint is request-response over POST. No SSE/GET
// streaming is supported (intentional -- SSE is impractical on the Hubitat
// HEM endpoint). GET returns a JSON-RPC-shaped 405 so a JSON-RPC client sees
// a coherent error rather than an ad-hoc body.
def handleMcpGet() {
    if (!_transportEnabled()) return _transportDisabledResponse()
    return render(status: 405, contentType: "application/json",
                  data: groovy.json.JsonOutput.toJson(jsonRpcError(null, -32600,
                      "This MCP endpoint is request-response only (POST). SSE/GET streaming is not supported.")))
}

// ==================== PER-APP LOAD LIMITER GUARD ====================
// The hub refuses an app's calls ("generates excessive hub load") once this app's busy time since
// boot plus that of the app or device it calls (its own a second time when it calls itself) passes
// uptime x the excessive-load threshold (stock 33 %), enforced once uptime passes 15 minutes.
// resetAppRuntimeStats zeroes every app's busy counter and leaves uptime alone. The server keeps a
// cheap estimate of its own busy time (request and scheduled-handler wall time, which over-counts:
// the hub does not charge pauseExecution and some HTTP waits); at 50 % of the limit a check job reads
// the hub's own total and resets only when that real total is at 50 %. Off while the Advanced
// toggle autoResetAppRuntimeStats or the Write master is off. Class memory only.
@groovy.transform.Field static final java.util.concurrent.ConcurrentHashMap LOAD_GUARD = new java.util.concurrent.ConcurrentHashMap()
@groovy.transform.Field static final long LOAD_GUARD_MIN_UPTIME_S = 900L
@groovy.transform.Field static final int LOAD_GUARD_DEFAULT_THRESHOLD_PCT = 33
// 50 %, not near 100: the limiter adds the called app's busy time (or this app's a second time).
@groovy.transform.Field static final long LOAD_GUARD_CHECK_PCT = 50L
// A check or reset that did not answer ok is tried again this long after it, not on every request.
@groovy.transform.Field static final long LOAD_GUARD_RESET_RETRY_MS = 5L * 60L * 1000L
// After a check found the hub's total under the line, the next one waits this long: the estimate it
// set sits just under the line, and real busy time gains at most this much meanwhile.
@groovy.transform.Field static final long LOAD_GUARD_CHECK_SPACING_MS = 60000L
// A job latch older than this is free again: its job never ran or died without clearing it.
@groovy.transform.Field static final long LOAD_GUARD_LATCH_STALE_MS = 60000L
@groovy.transform.Field static final String LOAD_LIMITER_TWICE_HINT = "The hub's per-app load limiter refused this call twice; reset the hub's app runtime statistics with hub_manage_logs(tool='hub_delete_logs', args={mode:'appRuntimeStats', confirm:true}) and retry."

// The automatic reset follows its Advanced toggle (default on) and the Write master.
boolean _loadGuardAutoResetEnabled() {
    return settings?.autoResetAppRuntimeStats != false && settings?.enableWrite != false
}

def handleMcpRequest() {
    long t0 = now()
    requestStartedAt = t0
    _loadGuardBeforeRequest()
    try {
        return _handleMcpRequestBody()
    } finally {
        _loadGuardAdd(now() - t0)
    }
}

// Runs a scheduled handler's body and adds its wall time to the estimate.
def _loadGuardTimed(Closure body) {
    long t0 = now()
    try {
        return body.call()
    } finally {
        _loadGuardAdd(now() - t0)
    }
}

long _loadGuardBusyMs() { (LOAD_GUARD.busyMs ?: 0L) as long }

private void _loadGuardAdd(long ms) {
    if (ms <= 0L) return
    synchronized (LOAD_GUARD) { LOAD_GUARD.busyMs = _loadGuardBusyMs() + ms }
}

void _loadGuardZero() {
    synchronized (LOAD_GUARD) { LOAD_GUARD.busyMs = 0L }
}

// uptime s x threshold % / 100 x 1000 ms
long _loadGuardLimitMs(long uptimeS) {
    return uptimeS * ((LOAD_GUARD.thresholdPct ?: LOAD_GUARD_DEFAULT_THRESHOLD_PCT) as long) * 10L
}

// A latch holds the time it was taken; one older than LOAD_GUARD_LATCH_STALE_MS is taken over.
// Returns the stamp taken, or null when the latch is held.
private Long _loadGuardClaim(String key) {
    long t = now()
    def prev = LOAD_GUARD.putIfAbsent(key, t)
    if (prev == null) return t
    if (!(prev instanceof Number) || t - (prev as long) < LOAD_GUARD_LATCH_STALE_MS) return null
    return LOAD_GUARD.replace(key, prev, t) ? t : null
}

// The job receives its latch stamp and frees only that latch, never one a later job took over.
private void _loadGuardSchedule(String key, String handler) {
    Long stamp = _loadGuardClaim(key)
    if (stamp == null) return
    try {
        runIn(0, handler, [data: [stamp: stamp]])
    } catch (Exception e) {
        LOAD_GUARD.remove(key, stamp)
        mcpLog("warn", "server", "Could not schedule ${handler}: ${e.message}")
    }
}

private void _loadGuardRelease(String key, Map data) {
    if (data?.stamp instanceof Number) LOAD_GUARD.remove(key, data.stamp as long)
    else LOAD_GUARD.remove(key)
}

// Per request: a few class-memory reads and one compare; it only schedules, never calls the hub.
private void _loadGuardBeforeRequest() {
    long upS
    try {
        def raw = location?.hub?.uptime
        if (raw == null) return
        upS = raw as long
    } catch (Exception ignored) { return }
    def last = LOAD_GUARD.lastUptimeS
    // Defensive: a reboot restarts the JVM, so class memory is already empty after one.
    if (last != null && upS < (last as long)) _loadGuardZero()
    LOAD_GUARD.lastUptimeS = upS
    if (!_loadGuardAutoResetEnabled()) return
    def seedFailedAt = LOAD_GUARD.seedFailedAt
    if (LOAD_GUARD.seeded != true && (seedFailedAt == null || now() - (seedFailedAt as long) >= LOAD_GUARD_RESET_RETRY_MS)) {
        _loadGuardSchedule("seedScheduled", "_seedLoadGuardJob")
    }
    if (upS < LOAD_GUARD_MIN_UPTIME_S || _loadGuardBusyMs() * 100L < _loadGuardLimitMs(upS) * LOAD_GUARD_CHECK_PCT) return
    def failedAt = LOAD_GUARD.resetFailedAt
    if (failedAt != null && now() - (failedAt as long) < LOAD_GUARD_RESET_RETRY_MS) return
    def checkedAt = LOAD_GUARD.checkedAt
    if (checkedAt != null && now() - (checkedAt as long) < LOAD_GUARD_CHECK_SPACING_MS) return
    _loadGuardSchedule("checkPending", "_loadGuardCheckJob")
}

// The hub's excessive-load threshold %. fresh reads the hub even when a value is cached (each check
// does, so a changed setting is picked up). Only a valid read is cached; a failed one uses the
// cached value, or 33, this time.
int _loadGuardThresholdPct(boolean fresh = false) {
    def cached = LOAD_GUARD.thresholdPct
    if (cached != null && !fresh) return cached as int
    Integer pct = null
    String why = null
    try {
        def m = (hubInternalGet("/hub/advanced/getExcessiveLoadThreshold", null, 10)?.toString() ?: "") =~ /(\d+)/
        if (m.find()) pct = m.group(1) as Integer
        if (pct == null || pct <= 0 || pct > 100) why = "the hub answered ${pct == null ? 'no number' : pct + ' %'}".toString()
    } catch (Exception e) {
        why = "${e.class.simpleName}: ${e.message}".toString()
    }
    if (why != null) {
        int fallback = cached != null ? (cached as int) : LOAD_GUARD_DEFAULT_THRESHOLD_PCT
        mcpLog("warn", "server", "The hub's excessive-load threshold is unreadable (${why}); using ${fallback} % until a later read works")
        return fallback
    }
    LOAD_GUARD.thresholdPct = pct
    return pct
}

// Once per code load: the hub's threshold, and this app's busy time the hub already counted. A
// failure frees the latch and backs off LOAD_GUARD_RESET_RETRY_MS, so an unreadable Logs page never
// costs a fetch per request.
def _seedLoadGuardJob(Map data = null) {
    _loadGuardThresholdPct()
    Map own = _logsJsonOwnAppStat(true)
    if (own.missing == true) own = [totalMs: 0L]   // the hub lists only apps with activity since the last reset
    if (own.totalMs != null) {
        synchronized (LOAD_GUARD) { LOAD_GUARD.busyMs = Math.max(_loadGuardBusyMs(), own.totalMs as long) }
        LOAD_GUARD.seeded = true
        LOAD_GUARD.remove("seedFailedAt")
    } else {
        LOAD_GUARD.seedFailedAt = now()
        mcpLog("warn", "server", "The load-limiter estimate could not be seeded from the Logs page (${own.error}); it is tried again in ${LOAD_GUARD_RESET_RETRY_MS / 60000L} minutes")
    }
    _loadGuardRelease("seedScheduled", data)
}

// Scheduled at 50 % of the estimate: replaces the estimate with the hub's own total for this app
// (which may lower it) and resets only when that real total is at 50 % of the limit.
def _loadGuardCheckJob(Map data = null) {
    try {
        if (!_loadGuardAutoResetEnabled()) return
        _loadGuardThresholdPct(true)
        Map own = _logsJsonOwnAppStat(true)
        if (own.missing == true) own = [totalMs: 0L]   // the hub lists only apps with activity since the last reset
        if (own.totalMs == null) {
            LOAD_GUARD.resetFailedAt = now()
            mcpLog("warn", "server", "The load-limiter check could not read this app's App Stats row (${own.error}); it is tried again in ${LOAD_GUARD_RESET_RETRY_MS / 60000L} minutes")
            return
        }
        long total = own.totalMs as long
        long estimate
        synchronized (LOAD_GUARD) {
            estimate = _loadGuardBusyMs()
            LOAD_GUARD.busyMs = total
        }
        def up = LOAD_GUARD.lastUptimeS
        long limit = up != null ? _loadGuardLimitMs(up as long) : 0L
        boolean due = limit > 0L && total * 100L >= limit * LOAD_GUARD_CHECK_PCT
        mcpLog("debug", "server", "load guard check: hub total ${total} ms of ${limit} ms limit (estimate was ${estimate} ms); reset: ${due ? 'yes' : 'no'}")
        if (!due) {
            LOAD_GUARD.checkedAt = now()
            return
        }
        String reply = _resetAppRuntimeStatsNow()
        if (reply == "ok") {
            LOAD_GUARD.remove("resetFailedAt")
            LOAD_GUARD.remove("resetFailNoted")
            mcpLog("warn", "server", "The hub's app runtime statistics were reset before the per-app load limiter tripped: busy ${total} ms of ${limit} ms")
        } else {
            LOAD_GUARD.resetFailedAt = now()
            if (LOAD_GUARD.putIfAbsent("resetFailNoted", true) == null) {
                mcpLog("warn", "server", "The hub did not reset its app runtime statistics (${reply ?: 'empty reply'}); the server tries again in ${LOAD_GUARD_RESET_RETRY_MS / 60000L} minutes")
            }
        }
    } finally {
        _loadGuardRelease("checkPending", data)
    }
}

// GETs the reset over loopback; "ok" zeroes the guard's estimate. Returns the reply, or the failure.
String _resetAppRuntimeStatsNow(int timeoutS = 10) {
    String reply
    try {
        reply = hubInternalGet("/hub/advanced/resetAppRuntimeStats", null, timeoutS)?.toString()?.trim()
    } catch (Exception e) {
        return "${e.class.simpleName}: ${e.message}".toString()
    } finally {
        _logsJsonInvalidate()   // the cached App Stats are stale either way
    }
    if (reply == "ok") _loadGuardZero()
    return reply
}

// A tool the limiter refused is reset and repeated once when it is a read or a retry-safe write.
// Any other write may have run earlier steps before the refusal, so it is not repeated blindly.
// Nothing is reset while the automatic reset or the Write master is off; nothing is repeated when
// the reset did not answer ok or half the request's time budget is spent.
private _executeToolWithLoadLimiterRetry(toolName, args, boolean bpsChecked) {
    def failure
    try {
        def result = executeTool(toolName, args, bpsChecked)
        if (!_loadLimiterRefusedResult(result)) return result
        failure = result
    } catch (IllegalArgumentException e) {
        throw e
    } catch (Exception e) {
        if (!_loadLimiterRefusedMessage(e.message)) throw e
        failure = e
    }
    if (!_loadGuardAutoResetEnabled()) {
        String manual = "hub_manage_logs(tool='hub_delete_logs', args={mode:'appRuntimeStats', confirm:true})"
        String turnOn = "turn on 'Reset the hub's app runtime statistics automatically' under Advanced in the MCP Rule Server app settings"
        String msg
        // hub_delete_logs is itself a write, so each caller is told the remedy it can actually use.
        if (settings?.enableWrite == false) {
            msg = "the Write master is off, so the hub's app runtime statistics were not reset. The hub owner can turn on 'Write Tools' in the MCP Rule Server app settings (the server then resets them itself while the automatic reset is on) and retry."
        } else if (callerClient != null && !_clientAllows(callerClient.id.toString(), "clientWrite")) {
            msg = "the automatic reset is off in Advanced settings, so the hub's app runtime statistics were not reset, and this client may not write, so it cannot reset them itself. The hub owner can ${turnOn}, allow writes for this client, or reset them from a client that may write with ${manual}; then retry."
        } else {
            msg = "the automatic reset is off in Advanced settings, so the hub's app runtime statistics were not reset. Reset them with ${manual} and retry, or have the hub owner ${turnOn}."
        }
        if (!getIdempotentToolNames().contains(toolName?.toString())) {
            msg += " This write may have run some steps before the refusal; check its target before calling it again."
        }
        return _loadLimiterFailure(failure, "The hub's per-app load limiter refused this call and ${msg}")
    }
    String reply = _resetAppRuntimeStatsNow()
    boolean resetOk = reply == "ok"
    String resetNote = resetOk ? "The hub's app runtime statistics were reset." : "Resetting the hub's app runtime statistics failed (${reply ?: 'empty reply'})."
    mcpLog("warn", "server", "The per-app load limiter refused ${toolName}. ${resetNote}")
    if (!resetOk) return _loadLimiterFailure(failure, "${resetNote} The call is not repeated; retry it once the hub answers.")
    if (!getIdempotentToolNames().contains(toolName?.toString())) {
        return _loadLimiterFailure(failure, "${resetNote} This write is not repeated automatically because it may have run some steps before the refusal; check its target, then call it again.")
    }
    // Past half the request's time budget the repeat could outrun it, so it is left to the client.
    long budget = _isCloudRequest() ? _relayBudgetMs() : _lanBudgetMs()
    if (budget > 0L && requestStartedAt != null && now() - requestStartedAt > budget.intdiv(2)) {
        return _loadLimiterFailure(failure, "${resetNote} The call is not repeated within this request's time budget; call it again.")
    }
    try {
        def result = executeTool(toolName, args, bpsChecked)
        if (!_loadLimiterRefusedResult(result)) return result
        failure = result
    } catch (IllegalArgumentException e) {
        throw e
    } catch (Exception e) {
        if (!_loadLimiterRefusedMessage(e.message)) throw e
        failure = e
    }
    return _loadLimiterFailure(failure, LOAD_LIMITER_TWICE_HINT)
}

private boolean _loadLimiterRefusedMessage(msg) {
    return msg != null && msg.toString().toLowerCase().contains("excessive hub load")
}

private boolean _loadLimiterRefusedResult(result) {
    return result instanceof Map && result.success == false && _loadLimiterRefusedMessage(result.error)
}

private _loadLimiterFailure(failure, String hint) {
    if (failure instanceof Exception) throw new RuntimeException("${failure.message} ${hint}".toString(), failure)
    Map out = [:] + (failure as Map)
    out.error = "${out.error} ${hint}".toString()
    return out
}

// Transport contract: application-level JSON-RPC errors ride HTTP 200 -- do NOT convert them
// to 4xx, legacy clients expect the error inside the body. Every non-200 is spec-mandated
// except the per-client token refusals, which are the app's own authorization:
//
//   403 -- the transport this request arrived on (local or cloud) is switched off in the app
//          settings (issue #453); checked before anything else, GET included.
//   405 -- GET (handleMcpGet); POST-only by design.
//   403 -- present Origin naming no known identity; ANY POST, either era. Null-id error body.
//          GET never reaches it -- handleMcpGet answers 405 first.
//   401/403 -- per-client tokens (_resolveCaller), after the Origin check: 401 for a revoked or
//          rotated token, 403 for a client whose local/cloud switch is off or, once any client
//          token exists, a request whose token the app cannot see. Null-id -32600 body.
//   202 -- POST with no request objects. Unconditional: notification-POST header
//          requirements are undefined by the spec, so no validation applies.
//   400 -- -32022 unsupported MCP-Protocol-Version (BOTH eras); -32020 a request with no
//          readable version header other than the initial initialize, or a legacy header on a
//          body declaring a modern version; MODERN only: -32020 header/body mismatch, -32602
//          missing params._meta protocolVersion/clientCapabilities, -32600 batch body.
//   404 -- unknown method, MODERN only; body keeps -32601 so a dual-era client can tell it
//          from a legacy HTTP+SSE server's 404.
//
// "MODERN" = the header's VALUE is a modern-era version (2026-07-28 or later), not its
// presence (see the era split below). The legacy revision (2025-11-25) keeps its
// pre-2026 behaviour, batch included.
// The load guard (handleMcpRequest above) runs before the transport check below.
def _handleMcpRequestBody() {
    if (!_transportEnabled()) return _transportDisabledResponse()
    // Streamable HTTP security MUST: validate Origin on every inbound POST to
    // block DNS rebinding. Right after the transport check, so a rejected request costs
    // nothing and touches no state -- not even the migration below. Runs in both
    // eras: this is a transport security control, not a protocol-revision feature.
    if (!_originAllowed()) {
        // Error level with both sides named: a mismatch is either an attack or a misconfiguration,
        // and neither is diagnosable from a bare 403.
        def extras = _configuredExtraOriginHosts()
        String origin = _requestHeader("Origin")
        // An opaque Origin (null, file://) has no host, so no allowlist entry can admit it.
        boolean opaque = !_originHost(origin)
        mcpLog("error", "server", "Origin REJECTED (403): '${origin}' " + (opaque ? "names no host, so no Extra Origin hostname can admit it" :
            "names none of this endpoint's known identities ${_allowedOriginHosts()}${extras ? " (of which ${extras} came from additionalAllowedOrigins)" : " (additionalAllowedOrigins is unset -- add the host there if a browser client legitimately fronts this endpoint)"}"))
        return render(status: 403, contentType: "application/json", data: groovy.json.JsonOutput.toJson(
            jsonRpcError(null, -32600, opaque
                ? "Forbidden: the Origin header names no host, so this endpoint cannot admit it. Send no Origin header, or connect from a page served by a real host."
                : "Forbidden: the Origin header does not name a known identity for this MCP endpoint. If this is a legitimate browser client, add its hostname to Extra Origin hostnames in the MCP Rule Server app.")))
    }

    // Per-client token: who is calling, and whether that client may use this connection.
    def callerRefusal = _resolveCaller()
    if (callerRefusal != null) return callerRefusal

    _cleanupRetiredToolState()
    _retireHubSecuritySettingsOnce()   // updated() alone would never fire for a user who does not open the app page
    _refreshSetupAfterUpdate()
    _mrtrEnsureCleanupScheduled()
    def requestBody
    try {
        // Content-Type is intentionally left unvalidated: a wrong content-type
        // already degrades to the -32700 parse-error path below (request.JSON
        // throws or returns null), which is a sufficient answer. Inbound headers
        // ARE readable here (see _requestHeader) -- that is what the modern
        // MCP-Protocol-Version / Mcp-Method / Mcp-Name validation below reads.
        requestBody = request.JSON
    } catch (Exception e) {
        // Bug fix: return proper JSON-RPC parse error (-32700)
        def errResp = jsonRpcError(null, -32700, "Parse error: invalid JSON")
        return render(contentType: "application/json", data: groovy.json.JsonOutput.toJson(errResp))
    }

    if (requestBody == null) {
        def errResp = jsonRpcError(null, -32700, "Parse error: empty or invalid JSON body")
        return render(contentType: "application/json", data: groovy.json.JsonOutput.toJson(errResp))
    }

    logMcpTraffic("MCP Request: ${requestBody.toString().take(500)}${requestBody.toString().length() > 500 ? '...[truncated]' : ''}")

    // ---- Era split: the header's VALUE, never its presence ----
    // MCP-Protocol-Version is REQUIRED on every request after initialize in both revisions, so a legacy
    // client sends it too -- with NO Mcp-Method/Mcp-Name, which only 2026-07-28 defines. Reading
    // presence as "modern" would reject every legacy client as a header mismatch. Every check
    // below needs a request object: notification-POST header rules are undefined by the spec,
    // so an all-notifications POST falls through to the 202.
    String headerVersion = _requestHeader("MCP-Protocol-Version")
    boolean bodyCarriesRequest = false
    if (requestBody instanceof List) {
        bodyCarriesRequest = requestBody.any { it instanceof Map && it?.id != null }
    } else if (requestBody instanceof Map) {
        bodyCarriesRequest = requestBody.id != null
    }
    // Echo the id when the POST carried one message; a batch has no single id.
    def singleId = (requestBody instanceof Map) ? requestBody.id : null

    // Unsupported header version -> 400 + -32022, in BOTH eras. -32022 carries the `supported`
    // list a client retries from, which a bare 400 would not.
    if (headerVersion != null && bodyCarriesRequest && !supportedProtocolVersions().contains(headerVersion)) {
        return render(status: 400, contentType: "application/json", data: groovy.json.JsonOutput.toJson(
            jsonRpcError(singleId, -32022, "Unsupported protocol version: ${headerVersion}",
                         [requested: headerVersion, supported: supportedProtocolVersions()])))
    }
    def eraRejection = bodyCarriesRequest ? _protocolEraRejection(headerVersion, requestBody) : null
    if (eraRejection != null) {
        return render(status: 400, contentType: "application/json", data: groovy.json.JsonOutput.toJson(eraRejection))
    }

    // Compare the header value already in hand rather than re-scanning via _modernEraRequest():
    // same verdict, one header lookup instead of two. jsonRpcResult keeps its own read because it
    // runs outside this scope.
    boolean modernRequest = _modernEraVersion(headerVersion) && bodyCarriesRequest
    if (modernRequest) {
        def rejection = _modernRequestRejection(headerVersion, requestBody)
        if (rejection != null) {
            return render(status: 400, contentType: "application/json",
                          data: groovy.json.JsonOutput.toJson(rejection))
        }
    }

    def response
    if (requestBody instanceof List) {
        // Bug fix: empty batch array must return error per JSON-RPC 2.0 spec
        if (requestBody.isEmpty()) {
            response = jsonRpcError(null, -32600, "Invalid Request: empty batch array")
        } else if (requestBody.size() > 50) {
            // Inbound batch cap: reject oversized batches before per-element
            // dispatch so a single request can't fan out unbounded hub work.
            return render(contentType: "application/json", data: groovy.json.JsonOutput.toJson(
                jsonRpcError(null, -32600, "Invalid Request: batch too large (${requestBody.size()} elements, max 50)")))
        } else {
            // Batch members must serialize normally. handleToolsCall hands back a
            // {__preserialized: <json string>} sentinel on the single-message fast path;
            // unwrap any such element back to a parsed object here so a sentinel can never
            // leak into the batch JSON array (the rare batch tools/call accepts a re-parse).
            response = requestBody.collect { msg -> processJsonRpcMessage(msg) }.findAll { it != null }.collect { _unwrapPreserialized(it) }
        }
    } else {
        response = processJsonRpcMessage(requestBody)
    }

    // Per JSON-RPC 2.0 spec: if no response objects (all notifications), return
    // nothing. MCP Streamable HTTP prescribes 202 Accepted for this case.
    if (response == null || (response instanceof List && response.isEmpty())) {
        return render(status: 202, contentType: "application/json", data: "")
    }

    // 2026-07-28 pins an unknown method on the modern transport to 404, with the
    // -32601 still in the body -- that body is exactly what lets a dual-era client
    // tell this 404 apart from the 404 a legacy HTTP+SSE server returns for a path
    // it does not host. Legacy-era requests keep the JSON-RPC-native 200.
    Integer httpStatus = null
    if (modernRequest && response instanceof Map && response.error?.code == -32601) {
        httpStatus = 404
    }

    // Single-message verbatim-passthrough: when handleToolsCall already produced the wire
    // JSON (the common under-cap tools/call path), it returns a {__preserialized: <string>}
    // sentinel. Render that string as-is rather than re-encoding the object a second time.
    // Only the exact sentinel shape takes this branch -- every normal response is
    // {jsonrpc, id, result|error} and falls through to the standard encode.
    def jsonResponse
    if (response instanceof Map && response.containsKey("__preserialized")) {
        jsonResponse = response.__preserialized
    } else {
        jsonResponse = groovy.json.JsonOutput.toJson(response)
    }

    // Safety guard: hub enforces 128KB response limit — use byte length for accurate sizing
    // =124000 on the LAN, ~7 KB under the 131072-byte (128 KiB) hub cap; 99,500 over the cloud relay.
    // tools/list keeps 124,000 over the cloud too: the flat catalog (about 115 KB, nearly 128,000 bytes escaped) is larger than 99,500 and
    // measured to pass the real relay, and without it a flat-mode cloud client gets no tools at all. The relay's
    // escaped-size check below still applies to it.
    boolean cloudResponse = _isCloudRequest()
    boolean toolsListResponse = requestBody instanceof Map && requestBody.method == "tools/list"
    int hubGuardBytes = hubResponseCapBytes() - 7072
    def maxResponseSize = (cloudResponse && !toolsListResponse) ? 99500 : hubGuardBytes
    // Only compute byte length for large responses (avoid byte array allocation for small ones)
    def responseBytes = jsonResponse.length() > (maxResponseSize - 8000) ? jsonResponse.getBytes("UTF-8").length : jsonResponse.length()
    // Over the cloud the relay escapes the body once more (see _relayMessageLimitBytes()).
    if (cloudResponse && responseBytes <= maxResponseSize && responseBytes * 2 > _relayMessageLimitBytes()) {
        int relayBytes = groovy.json.JsonOutput.toJson(jsonResponse).getBytes("UTF-8").length
        if (relayBytes > _relayMessageLimitBytes()) {
            responseBytes = relayBytes
            maxResponseSize = _relayMessageLimitBytes()
        }
    }
    if (responseBytes > maxResponseSize) {
        mcpLog("error", "server", "MCP response too large: ${responseBytes} bytes (limit ${maxResponseSize}). Returning error instead.")
        // On the preserialized fast path `response` is the sentinel, not a JSON-RPC object,
        // so there is no id to echo -- fall back to null (matches the prior non-Map behaviour).
        def echoId = (response instanceof Map && !response.containsKey("__preserialized")) ? response.id : null
        def errResp = jsonRpcError(
            echoId,
            -32603,
            "Response too large (${responseBytes} bytes exceeds the ${maxResponseSize}-byte limit ${maxResponseSize != hubGuardBytes ? 'of the cloud relay' : 'under the hub\'s 128 KiB cap'}). Try requesting less data or use a more specific query."
        )
        jsonResponse = groovy.json.JsonOutput.toJson(errResp)
        // Body and status must stay in lockstep. The guard REPLACED the body, so any
        // status derived from the original response no longer describes what ships --
        // a 404 carrying a -32603 would read as a transport-level miss.
        httpStatus = null
    }

    logMcpTraffic("MCP Response: ${jsonResponse.take(500)}${jsonResponse.length() > 500 ? '...[' + jsonResponse.length() + ' bytes total]' : ''}")
    def renderArgs = [contentType: "application/json", data: jsonResponse]
    if (httpStatus != null) renderArgs.status = httpStatus
    return render(renderArgs)
}

// Inbound HTTP headers ARE exposed on the hub's mapped-endpoint request object --
// probed live on real firmware over BOTH the LAN endpoint and the cloud.hubitat.com
// relay, which forwards the Mcp-* and Origin headers intact. Two quirks the callers
// depend on: header NAMES arrive case-normalized (first character upper, rest lower
// -- "Mcp-protocol-version", "User-agent"), so lookups must be case-insensitive; and
// VALUES arrive List-wrapped, so the first element is the value. Every failure mode returns
// null rather than throwing; the era gate then serves nothing but initialize.
def _requestHeader(String name) {
    // Only a request records readability: a background job or scheduled handler has no request to read.
    boolean inRequest = requestStartedAt != null
    try {
        def headers = request?.headers
        if (!(headers instanceof Map)) {
            if (inRequest) _noteHeadersReadable(false)
            return null
        }
        if (inRequest) _noteHeadersReadable(true)
        String wanted = name?.toLowerCase()
        def hit = headers.find { k, v -> k?.toString()?.toLowerCase() == wanted }
        if (hit == null) return null
        def value = hit.value
        if (value instanceof List) value = value.isEmpty() ? null : value[0]
        // Trim: RFC 9110 excludes leading/trailing optional whitespace from a field VALUE, so
        // "2026-07-28 " is the same version as "2026-07-28". Without this a padded header falls
        // outside supportedProtocolVersions() and 400s as an unsupported version.
        return value == null ? null : value.toString().trim()
    } catch (Exception ignored) {
        if (inRequest) _noteHeadersReadable(false)
        return null
    }
}

// Record whether the hub exposes request.headers, ONCE, and shout the first time it does not.
//
// An unreadable header map disables Origin validation (a spec-MUST security control) and leaves
// every request but initialize refused for want of a version header, and nothing else says why. hub_get_info surfaces the flag
// (headerValidation) so a support read shows it without needing the log, and the transition logs at
// error level once per state change rather than per request.
def _noteHeadersReadable(boolean readable) {
    String appKey = _stateOwnerKey()
    synchronized (HEADERS_READABLE_SEEN) {
        if (HEADERS_READABLE_SEEN.get(appKey) == readable) return
    }
    try {
        def prev = state.headersReadable
        if (prev != readable) state.headersReadable = readable
        synchronized (HEADERS_READABLE_SEEN) { HEADERS_READABLE_SEEN.put(appKey, readable) }
        if (prev == readable) return
        if (readable) {
            // ONLY on recovery. The first-ever null->true transition is the normal healthy case, and
            // logging it wrote a line into every install's debug buffer on the first request -- which
            // also broke every spec that counts buffer entries. hub_get_info.headerValidation is
            // where the healthy state is READ; this log is for the abnormal one.
            if (prev == false) {
                mcpLog("info", "server", "request.headers is readable again -- Origin validation and protocol-version detection are active")
            }
        } else {
            mcpLog("error", "server", "request.headers is NOT readable on this firmware -- Origin validation is INACTIVE (the DNS-rebinding check cannot run) and every request except initialize is refused because its MCP-Protocol-Version header cannot be read")
        }
    } catch (Exception ignored) {
        // Never let bookkeeping break request handling.
    }
}

// Origin check (Streamable HTTP: servers MUST validate Origin to prevent DNS rebinding). An
// ABSENT Origin passes -- server-to-server clients send none, and the spec only mandates
// rejecting a present-and-invalid one; malformed counts as invalid. Compared against
// _allowedOriginHosts (server-known identities), deliberately NOT the request's Host: in a
// rebinding attack Origin and Host BOTH name the attacker's domain, so they agree and a
// self-referential check passes the attacker through.
// A mismatch is refused with 403 in both eras (docs/agents/mcp-protocol.md says why).
// additionalAllowedOrigins extends the allowlist for a browser client behind a reverse proxy.
def _originAllowed() {
    try {
        String origin = _requestHeader("Origin")
        if (!origin) return true
        String originHost = _originHost(origin)
        if (!originHost) return false
        return _allowedOriginHosts().contains(originHost)
    } catch (Exception ignored) {
        return false
    }
}

// Hosts an inbound Origin may legitimately name: the Hubitat cloud relay that fronts
// this endpoint, loopback, and the hub's own LAN address. The LAN address is read
// defensively from location.hub.localIP (the same source hub_get_info uses; it can be
// null on some firmware), so an unreadable IP narrows the allowed set to the static
// entries rather than failing open or throwing.
def _allowedOriginHosts() {
    def allowed = [] + _originStaticHosts()
    try {
        def localIp = location?.hub?.localIP?.toString()
        if (localIp) {
            allowed << localIp.trim().toLowerCase()
        } else {
            _noteLocalIpForOrigin(false)
        }
    } catch (Exception ignored) {
        _noteLocalIpForOrigin(false)
    }
    return allowed + _configuredExtraOriginHosts()
}

// The additionalAllowedOrigins setting, normalized: split on commas, run each entry through
// _authorityHost so a pasted "https://host:8443/path" still reduces to its hostname, and drop
// blanks. Additive only -- deny-by-default is unchanged.
def _configuredExtraOriginHosts() {
    try {
        def raw = settings.additionalAllowedOrigins?.toString()
        if (!raw?.trim()) return []
        return raw.split(",").collect { entry ->
            def e = entry?.trim()
            if (!e) return null
            e.contains("://") ? _originHost(e) : _authorityHost(e)
        }.findAll { it }
    } catch (Exception ignored) {
        return []
    }
}

// An unreadable hub LAN IP NARROWS the Origin allowlist -- a LAN browser origin naming the hub by
// address stops being accepted. That is the safe direction, but silent narrowing is a support
// mystery ("it worked yesterday"), so say it once.
def _noteLocalIpForOrigin(boolean readable) {
    try {
        if (state.originLocalIpReadable == readable) return
        state.originLocalIpReadable = readable
        if (!readable) {
            mcpLog("error", "server", "location.hub.localIP is unreadable -- the Origin allowlist is NARROWED to ${_originStaticHosts()}; a browser origin naming this hub by its LAN address will now get a 403")
        }
    } catch (Exception ignored) { }
}

// The static half of the allowlist, named separately so the narrowing log can show exactly what
// remains without recursing back into _allowedOriginHosts.
def _originStaticHosts() { ["cloud.hubitat.com", "localhost", "127.0.0.1", "::1"] }

// "http://192.168.1.133:8080" -> "192.168.1.133". Hand-parsed rather than handed to
// a URI class: the sandbox rejects several java.* class expressions outright, and a
// malformed Origin must read as invalid instead of throwing. A value with no scheme
// separator (a browser's opaque "null" origin included) is not a valid origin.
def _originHost(String origin) {
    String s = origin?.trim()
    if (!s) return null
    int scheme = s.indexOf("://")
    if (scheme < 0) return null
    return _authorityHost(s.substring(scheme + 3))
}

// Reduce an HTTP authority ("user@host:port/path") to its bare lowercase host.
// Bracketed IPv6 literals keep their inner address so the colons are not read as a
// port separator.
def _authorityHost(String authority) {
    String s = authority?.trim()
    if (!s) return null
    int slash = s.indexOf("/")
    if (slash >= 0) s = s.substring(0, slash)
    int at = s.indexOf("@")
    if (at >= 0) s = s.substring(at + 1)
    if (s.startsWith("[")) {
        int close = s.indexOf("]")
        if (close < 0) return null
        s = s.substring(1, close)
    } else {
        int colon = s.indexOf(":")
        if (colon >= 0) s = s.substring(0, colon)
    }
    s = s.trim().toLowerCase()
    return s.isEmpty() ? null : s
}

// The first revision that defines the mirrored request-metadata headers, the
// `resultType` result field, and the 400/404 status mappings -- the start of the modern era.
def modernProtocolVersion() { "2026-07-28" }

// Spec terminology: Modern = 2026-07-28 and later, Legacy = 2025-11-25 and earlier.
// Versions are YYYY-MM-DD, so string order is date order; a non-date value is never modern.
boolean _modernEraVersion(String v) { v != null && v ==~ /\d{4}-\d{2}-\d{2}/ && v >= modernProtocolVersion() }

// Era test for the current request, used by the request validation in
// handleMcpRequest and by jsonRpcResult's resultType stamp. The header VALUE is the
// switch, not its presence: both supported revisions send it.
// Reads through _requestHeader, so a call from outside a request context (a scheduled
// handler, a direct unit call) answers false instead of throwing.
def _modernEraRequest() {
    return _modernEraVersion(_requestHeader("MCP-Protocol-Version"))
}

// Modern-era (2026-07-28 or later) body + mirrored-header validation. Returns a
// ready-to-render JSON-RPC error for the caller to ship at HTTP 400, or null when the
// request passes. The unsupported-version rejection is NOT here -- it lives in
// handleMcpRequest because it applies to both eras.
//
// A batch is refused as -32600 Invalid Request, not -32020: this revision requires the
// POST body to be a single JSON-RPC request or notification, so an array is a
// malformed BODY. -32020 is defined for header/body disagreement and for missing or
// malformed headers, which is a different fault. HTTP 400 either way.
def _modernRequestRejection(String headerVersion, requestBody) {
    if (requestBody instanceof List) {
        return jsonRpcError(null, -32600,
            "Invalid Request: a ${headerVersion} POST body must be a single JSON-RPC message, not a batch array -- the Mcp-Method / Mcp-Name headers describe exactly one message.")
    }
    return _mirroredHeaderRejection(headerVersion, requestBody)
}

// Compare each mirrored header against the single message it describes. Header
// NAMES are case-insensitive (handled in _requestHeader) but header VALUES are
// case-sensitive, so every comparison here is exact.
def _mirroredHeaderRejection(String headerVersion, msg) {
    def id = msg?.id
    String bodyMethod = msg?.method == null ? null : msg.method.toString()
    String methodHeader = _requestHeader("Mcp-Method")
    if (methodHeader == null) {
        return jsonRpcError(id, -32020,
            "Header mismatch: the Mcp-Method header is required on ${headerVersion} requests.")
    }
    if (methodHeader != bodyMethod) {
        return jsonRpcError(id, -32020,
            "Header mismatch: Mcp-Method header value '${methodHeader}' does not match the body method '${bodyMethod}'.")
    }
    // Mcp-Name mirrors params.name / params.uri and is required only for the methods
    // that HAVE one -- tools/call (params.name), resources/read (params.uri), and
    // prompts/get (params.name; not implemented here). Other methods carry no name to
    // mirror, so an extraneous Mcp-Name on one is ignored rather than rejected: the
    // spec defines no body value for it to disagree with.
    String nameField = bodyMethod == "tools/call" ? "name" : (bodyMethod == "resources/read" ? "uri" : null)
    if (nameField != null) {
        String nameHeader = _requestHeader("Mcp-Name")
        if (nameHeader == null) {
            return jsonRpcError(id, -32020,
                "Header mismatch: the Mcp-Name header is required on a ${headerVersion} ${bodyMethod} request.")
        }
        String decodedName = _decodeHeaderValue(nameHeader)
        if (decodedName == null) {
            return jsonRpcError(id, -32020,
                "Header mismatch: the Mcp-Name header value is a malformed =?base64?...?= sentinel.")
        }
        def bodyName = msg?.params instanceof Map ? msg.params[nameField] : null
        if (decodedName != (bodyName == null ? null : bodyName.toString())) {
            return jsonRpcError(id, -32020,
                "Header mismatch: Mcp-Name header value '${decodedName}' does not match the body params.${nameField} '${bodyName}'.")
        }
    }
    // Every modern request carries its protocol version and client capabilities in params._meta;
    // a request missing either is malformed: -32602 at HTTP 400. An empty capabilities object is
    // a valid declaration of none. clientInfo is only a SHOULD.
    def meta = msg?.params instanceof Map ? msg.params["_meta"] : null
    def metaVersionRaw = meta instanceof Map ? meta["io.modelcontextprotocol/protocolVersion"] : null
    def capabilities = meta instanceof Map ? meta["io.modelcontextprotocol/clientCapabilities"] : null
    List missing = []
    if (!(metaVersionRaw instanceof CharSequence)) missing << "io.modelcontextprotocol/protocolVersion (string)"
    if (!(capabilities instanceof Map)) missing << "io.modelcontextprotocol/clientCapabilities (object)"
    if (missing) {
        return jsonRpcError(id, -32602,
            "Invalid params: a ${headerVersion} request must carry params._meta with ${missing.join(' and ')}.")
    }
    // The header value MUST equal the body's protocol version.
    String metaVersion = metaVersionRaw.toString()
    if (metaVersion != headerVersion) {
        return jsonRpcError(id, -32020,
            "Header mismatch: MCP-Protocol-Version header '${headerVersion}' does not match the body params._meta io.modelcontextprotocol/protocolVersion '${metaVersion}'.")
    }
    return null
}

// Requests that would otherwise land on the wrong era. Without a version header only the legacy
// `initialize` handshake is served: 2025-11-25 requires the negotiated header on every later
// request, and a missing header must never select legacy execution. A legacy header on a body
// that declares a modern version is contradictory, so it is refused rather than run as legacy.
def _protocolEraRejection(String headerVersion, requestBody) {
    def id = (requestBody instanceof Map) ? requestBody.id : null
    if (headerVersion == null) {
        if (requestBody instanceof Map && requestBody.method == "initialize") return null
        String why = _requestHeadersReadable()
            ? "the MCP-Protocol-Version header is required on every request except the initial initialize"
            : "this hub did not expose the request headers, so the required MCP-Protocol-Version header cannot be read"
        return jsonRpcError(id, -32020, "Header mismatch: ${why}. Supported versions: ${supportedProtocolVersions().join(', ')}.",
            [supported: supportedProtocolVersions()])
    }
    if (_modernEraVersion(headerVersion)) return null
    def messages = (requestBody instanceof List) ? requestBody : [requestBody]
    for (def m : messages) {
        String declared = _requestMetaProtocolVersion(m)
        if (declared != null && _modernEraVersion(declared)) {
            return jsonRpcError(id, -32020,
                "Header mismatch: MCP-Protocol-Version header '${headerVersion}' does not match the body params._meta io.modelcontextprotocol/protocolVersion '${declared}'.")
        }
    }
    return null
}

def _requestHeadersReadable() {
    try { return request?.headers instanceof Map } catch (Exception ignored) { return false }
}

def _requestMetaProtocolVersion(msg) {
    def meta = msg?.params instanceof Map ? msg.params["_meta"] : null
    if (!(meta instanceof Map)) return null
    def version = meta["io.modelcontextprotocol/protocolVersion"]
    return version == null ? null : version.toString()
}

// A header value that cannot ride as plain visible-ASCII arrives wrapped in the
// spec's Base64 sentinel -- "=?base64?<data>?=", markers lowercase and
// case-sensitive -- and MUST be decoded before it is compared to the body value.
// A plain value passes through untouched. Returns null when the wrapper is present
// but its payload will not decode, so the caller can answer -32020.
def _decodeHeaderValue(String value) {
    if (value == null) return null
    if (value.length() < 11 || !value.startsWith("=?base64?") || !value.endsWith("?=")) return value
    String payload = value.substring(9, value.length() - 2)
    // Screen the payload against the base64 alphabet first. The spec makes an invalid
    // header value a rejection outright, and screening keeps that verdict independent
    // of how leniently the decoder treats stray characters. The try/catch still covers
    // a well-charactered but wrongly-padded payload.
    if (!(payload ==~ '[A-Za-z0-9+/]*={0,2}')) return null
    try {
        return new String(payload.decodeBase64(), "UTF-8")
    } catch (Exception ignored) {
        return null
    }
}

// ==================== MCP CLIENT IDENTITY ====================

// Identity is read from the request in hand; nothing is stored. One install serves several
// clients at once, so a persisted record would cost an atomicState write per request only to
// describe the latest of them. `client` is null when the POST carried no valid message; its
// name/version/title are null when that message declared no clientInfo. On a read failure the
// result carries an `error` key instead, so a caller can say so rather than reporting "no
// client" as if nobody had connected.
// forReport renders the client's strings through _bugReportField. It is opt-in because the
// identity is read for every tool result, and the scrub is too costly to run there.
def mcpClientIdentity(boolean forReport = false) {
    def clean = { v -> forReport && v != null ? _bugReportField(v) : _mcpClientString(v) }
    try {
        def body = request.JSON
        def messages = (body instanceof List) ? body : [body]
        // A batch is one client on one connection, so the first valid message that names itself
        // speaks for the whole POST; a malformed envelope or a notification names nobody.
        def valid = messages.findAll { _mcpClientValidMessage(it) }
        if (!valid) return [client: null]
        def chosen = valid.find { _mcpClientInfoFrom(it) != null } ?: valid[0]
        def params = (chosen.params instanceof Map) ? chosen.params : [:]
        def info = _mcpClientInfoFrom(chosen)
        String name = info == null ? null : clean(info["name"])
        String version = info == null ? null : clean(info["version"])
        Map client = [
            name: name,
            version: version,
            title: info == null ? null : clean(info["title"]),
            // wrapper is derived, never carried: the verdict follows the current bridge list.
            wrapper: _mcpClientIsWrapper(name, version),
            protocolVersion: null,
            requestedProtocolVersion: null,
            era: _modernEraRequest() ? "modern" : "legacy",
            source: _isCloudRequest() ? "cloud" : "local"
        ]
        if (chosen.method == "initialize") {
            // initialize no longer exists in the modern revision, so reaching it proves a
            // legacy-era client whatever header a dual-era probe put on it.
            client.era = "legacy"
            def requested = params["protocolVersion"]
            client.requestedProtocolVersion = clean(requested)
            client.protocolVersion = _mcpClientString(_negotiatedProtocolVersion(requested))
        } else {
            // Outside the handshake the header is the version the request states.
            client.protocolVersion = _requestHeader("MCP-Protocol-Version")
        }
        return [client: client]
    } catch (Throwable e) {
        // The message can quote the request body (a parse error does), so it is flattened,
        // capped and credential-scrubbed before it reaches the log or a report.
        String detail = "${e.class.simpleName}: ${forReport ? _bugReportField(e.message) : _bugReportScrubSecrets(_mcpClientString(e.message))}".toString()
        try {
            mcpLog("warn", "server", "MCP client identity read failed: ${detail}")
        } catch (Throwable ignored) {
        }
        return [client: null, error: detail]
    }
}

// Only a well-formed request can name a client: a malformed envelope or a notification is
// dispatch-rejected, so letting one speak would let noise stand in for a real identity.
private boolean _mcpClientValidMessage(msg) {
    if (!(msg instanceof Map)) return false
    if (msg.jsonrpc != "2.0" || msg.id == null) return false
    return (msg.method instanceof String) && !((String) msg.method).isEmpty()
}

// Modern clients declare themselves in params._meta; initialize carries the legacy params.clientInfo.
private Map _mcpClientInfoFrom(msg) {
    def params = (msg?.params instanceof Map) ? msg.params : [:]
    def meta = (params["_meta"] instanceof Map) ? params["_meta"] : [:]
    def info = meta["io.modelcontextprotocol/clientInfo"]
    if (!(info instanceof Map)) info = params["clientInfo"]
    return (info instanceof Map) ? info : null
}

// A transport wrapper self-reports ITS OWN name, never the host app behind it, so a match here
// means this request's identity cannot name the real client. "mcp" with no version or 0.1.0 is
// the Python MCP SDK default identity stdio-to-HTTP bridges send; an unanchored contains-match
// would flag unrelated names like mcp-remote-control.
private boolean _mcpClientIsWrapper(String name, String version) {
    String lower = name?.toLowerCase()
    if (!lower) return false
    if (lower == "mcp") return version == null || version == "0.1.0"
    return ["mcp-remote", "mcp-proxy", "fastmcp-remote", "supergateway"].contains(lower)
}

private boolean _openAiClientRequest() {
    return mcpClientIdentity()?.client?.name == "openai-mcp"
}

// Client-supplied text is echoed into logs and into markdown headed for a public issue tracker,
// so a defective client could otherwise bloat it or inject structure into the report it lands in.
private String _mcpClientString(value, Integer maxChars = 120) {
    if (value == null) return null
    String s = value.toString().replaceAll(/[\r\n\t`]/, " ").replaceAll(/ {2,}/, " ").trim()
    if (maxChars != null && s.length() > maxChars) s = s.substring(0, maxChars)
    return s.isEmpty() ? null : s
}

def processJsonRpcMessage(msg) {
    if (!msg) {
        return jsonRpcError(null, -32600, "Invalid Request: empty message")
    }

    if (msg.jsonrpc != "2.0") {
        return jsonRpcError(msg?.id, -32600, "Invalid Request: must use JSON-RPC 2.0")
    }

    // Bug fix: missing method is Invalid Request (-32600), not Method not found (-32601)
    if (!msg.method) {
        if (msg.id == null) return null  // Notification without method — ignore
        return jsonRpcError(msg.id, -32600, "Invalid Request: missing method field")
    }

    if (msg.id == null) {
        handleNotification(msg)
        return null
    }

    // Dispatch is era-agnostic: a MODERN request (MCP-Protocol-Version is a
    // modern-era version) was already validated in handleMcpRequest -- Mcp-Method /
    // Mcp-Name and the header-vs-_meta version agreement -- so anything arriving here
    // has either passed that or is on a LEGACY revision.
    //
    // On a legacy revision the per-request protocol version (SEP-2575, params._meta
    // "io.modelcontextprotocol/protocolVersion") stays DELIBERATELY tolerated, never
    // rejected — including unknown values. That key does not exist before 2026-07-28, so
    // a legacy request carrying one is either a dual-era client probing or noise;
    // rejecting it with -32022 would tell such a client "modern server, do NOT fall back
    // to initialize" about an exchange that never claimed the modern transport, wedging
    // it out of the handshake it still needs. The header-vs-_meta cross-check is
    // modern-only. (An unsupported HEADER version is a different matter and is rejected
    // in both eras -- see handleMcpRequest.)
    try {
        switch (msg.method) {
            case "initialize":
                return handleInitialize(msg)
            case "server/discover":
                return handleServerDiscover(msg)
            case "tools/list":
                return handleToolsList(msg)
            case "tools/call":
                // Mcp-Name validation already ran against the client's external name.
                return handleToolsCall(_normalizeInboundToolName(msg))
            case "resources/list":
                return handleResourcesList(msg)
            case "resources/read":
                return handleResourcesRead(msg)
            case "resources/templates/list":
                return handleResourcesTemplatesList(msg)
            case "ping":
                return jsonRpcResult(msg.id, [:])
            default:
                return jsonRpcError(msg.id, -32601, "Method not found: ${msg.method}")
        }
    } catch (Exception e) {
        // Hubitat's LogWrapper.error() does NOT accept (String, Throwable). Use string-only.
        // Stack trace would only be visible in mcpLog details (which this top-level catch lacks).
        log.error "MCP Error: ${e.message} (${e.class.simpleName})"
        return jsonRpcError(msg.id, -32603, "Internal error: ${e.message}")
    }
}

// Unwrap the {__preserialized: <json string>} sentinel handleToolsCall emits on the
// single-message fast path back into a parsed object, so batch members serialize normally
// and no sentinel key leaks into the batch JSON array. Non-sentinel values pass through.
def _unwrapPreserialized(item) {
    if (item instanceof Map && item.containsKey("__preserialized")) {
        return new groovy.json.JsonSlurper().parseText(item.__preserialized)
    }
    return item
}

def handleNotification(msg) {
    logMcpTraffic("MCP Notification: ${msg.method}")
}


// Guidance a model needs when a write's response never reaches it: a client that cannot
// render a continuation result shows a generic error while the hub keeps working, and any
// lost HTTP response leaves the outcome unknown. Every write leaves started/finished records in
// the MCP log (component write); a 2026-07-28 write is also listed in hub_get_info.recentWrites
// for about ten minutes after it finishes. Shipped in server instructions and, in gateway mode, on the
// surfaces tools/list picks.
def _writeRecoveryHint(boolean modern) {
    String lead = "If a write returns a client-side error with no result body, its outcome is uncertain: the hub may still be running it or may already have finished it. Wait about 15 seconds. "
    String logs = "hub_get_logs(mode='mcp', component='write') and find the started/finished records for that tool and target (outcome completed, failed, partial, accepted or unknown; each record carries the JSON-RPC id you sent and a write correlation id)"
    String find = modern
        ? "Then call hub_get_info and check recentWrites for that tool (running, paused_resuming, accepted, finished, finished_with_error). It lists up to 10 of the last 16 writes from all clients together (a client token sees only its own), each for at most about ten minutes after it finishes, and empties when this server restarts; when it no longer lists the write, or to tell two calls of one tool apart, use " + logs
        : "Then call " + logs
    return (lead + find + ", then read the target itself. A missing record does not prove the write never ran. Repeat the call only when the write shows as failed or absent and the target shows the change did not land, because repeating a finished write performs it again. See hub_get_tool_guide(section='slow_ops').").toString()
}

private String _guideFirstInstruction() {
    return "${guideFirstSentence()} Before calling a write tool, read that tool's guide section. ".toString()
}

// initialize is legacy-era by construction (2026-07-28 removed it); server/discover is the
// modern-era entry point, so each caller states which era's recovery hint applies.
def serverInstructions(boolean modern) {
    // Flat mode advertises every tool individually and BLOCKS gateway-name calls
    // ("useGateways is OFF"), so the gateway guidance would send a flat client
    // straight into an error (worse: hub_manage_virtual_device / hub_manage_mode
    // match the hub_manage_* pattern but are direct tools, not gateways).
    if (settings.useGateways == false) {
        return _guideFirstInstruction() + "Every tool is advertised individually on tools/list (flat catalog; there are no gateway tools). Tool responses are capped near 99KB; on large lists use cursor pagination (pass the returned nextCursor to fetch the next page). MCP resources are also served (resources/list): the tool-guide sections and a live house-state context summary (hubitat://context-summary), each gated like its tool counterpart. " + _writeRecoveryHint(modern)
    }
    _guideFirstInstruction() + "Gateway tools (hub_manage_* / hub_read_*) expose sub-tools -- call a gateway with no arguments to list its sub-tools and their schemas. hub_manage_virtual_device and hub_manage_mode are direct tools (not gateways) -- call them with their own arguments. Tool responses are capped near 99KB; on large lists use cursor pagination (pass the returned nextCursor to fetch the next page). MCP resources are also served (resources/list): the tool-guide sections and a live house-state context summary (hubitat://context-summary), each gated like its tool counterpart. " + _writeRecoveryHint(modern)
}

// Protocol versions this server can speak, newest first: the modern revision and the one
// legacy revision. Single source for the `supportedVersions` server/discover advertises, the
// MCP-Protocol-Version header allowlist (anything else is a -32022), and the `supported` list
// a -32022 rejection hands back. Legacy (2025-11-25) continuation handling is feature-frozen:
// see docs/agents/mcp-protocol.md#legacy-compatibility-is-frozen.
def supportedProtocolVersions() {
    [modernProtocolVersion(), legacyProtocolVersion()]
}

def legacyProtocolVersion() { "2025-11-25" }

// The subset `initialize` may negotiate: the supported legacy revision. `initialize` is a
// legacy-era method -- 2026-07-28 deleted the handshake in favour of per-request metadata --
// so a client that reaches it must never be handed a modern version to cache.
def initializeProtocolVersions() {
    supportedProtocolVersions().findAll { !_modernEraVersion(it) }
}
// Newest revision `initialize` will negotiate -- what a client that omits (or
// requests an unknown, or requests a modern-era) protocolVersion negotiates down to.
def defaultProtocolVersion() { initializeProtocolVersions()[0] }

// The version initialize answers with for a requested one -- the NEGOTIATED version, never the
// asked-for one.
def _negotiatedProtocolVersion(requested) {
    return initializeProtocolVersions().contains(requested) ? requested : defaultProtocolVersion()
}

// Freshness hint for the cacheable list results (SEP-2549 CacheableResult:
// tools/list and server/discover). Both payloads only shift when this app's
// settings change (Read/Write masters, gateway mode, per-tool overrides) or the
// code is redeployed, so 5 minutes buys real caching while still letting a
// settings edit propagate without a client restart.
def cacheHintTtlMs() { 300000 }

// Server identity advertised by initialize, server/discover, and /health. updateAvailable
// is a non-spec extra this app's own daily update check surfaces to clients; the
// spec-required name/version pair also rides every result's `_meta` (jsonRpcResult).
def serverIdentity() {
    def info = [
        name: "hubitat-mcp-rule-server",
        version: currentVersion()
    ]
    if (appUpdateAvailable()) {
        info.updateAvailable = _latestKnownVersion()
    }
    return info
}

def handleInitialize(msg) {
    // Echo the client's requested protocolVersion when it is one initialize may
    // negotiate; otherwise the default. Omitted, unknown, AND modern-era versions all land
    // on the default -- see initializeProtocolVersions() for why modern revisions
    // are not negotiable through this legacy-era handshake.
    def requested = msg.params?.protocolVersion
    def negotiated = _negotiatedProtocolVersion(requested)
    def info = msg.params?.clientInfo
    // Client-supplied text goes straight into the log line, so it is sanitized the same way the
    // reported identity is -- the requested version included, it comes from the same payload.
    String who = "unknown client"
    if (info instanceof Map) {
        String clientName = _mcpClientString(info["name"])
        String clientVersion = _mcpClientString(info["version"])
        if (clientName) who = clientVersion ? "${clientName} ${clientVersion}" : clientName
    }
    mcpLog("info", "server", "initialize from ${who}: requested protocolVersion ${_mcpClientString(requested)}, negotiated ${negotiated} (${_isCloudRequest() ? 'cloud' : 'local'})")
    return jsonRpcResult(msg.id, [
        protocolVersion: negotiated,
        capabilities: serverCapabilities(),
        serverInfo: serverIdentity(),
        instructions: serverInstructions(false)
    ])
}

// Capabilities advertised by initialize and server/discover. resources (issue #366) is
// stateless read-only: this endpoint is request-response only (no SSE), so subscribe
// change-notifications are impossible by design and both flags are explicitly false.
def serverCapabilities() {
    [
        tools: [:],
        resources: [subscribe: false, listChanged: false]
    ]
}

// server/discover (SEP-2575): the stateless successor to initialize -- servers MUST implement it.
// DiscoverResult is a CacheableResult, so ttlMs + cacheScope are REQUIRED, and `instructions`
// rides along because a stateless client never calls initialize. supportedVersions advertises
// the legacy revision too: a client sending it as its header is served without the handshake.
// resultType is explicit (DiscoverResult requires it, and jsonRpcResult stamps only modern
// requests) and jsonRpcResult preserves a caller-set value.
def handleServerDiscover(msg) {
    // The recovery hint follows the header: a legacy client's writes never reach recentWrites.
    boolean modern = _modernEraRequest()
    return jsonRpcResult(msg.id, [
        supportedVersions: supportedProtocolVersions(),
        capabilities: serverCapabilities(),
        serverInfo: serverIdentity(),
        instructions: serverInstructions(modern),
        ttlMs: cacheHintTtlMs(),
        cacheScope: "private",
        resultType: "complete"
    ])
}

// Issue #443: optional digit after "hub" in wire-facing tool names (hub_x -> hub3_x) so
// several hubs can coexist in one client. Internal names never change.
String _hubToolNumber() {
    // A client token's own choice wins; "main" or unset falls through to the main setting.
    if (callerClient != null) {
        String choice = _clientSetting(callerClient.id.toString(), "clientToolNumber")?.toString()
        if (choice == "none") return null
        if (choice ==~ /^[0-9]$/) return choice
    }
    if (settings.enableHubToolNumber != true) return null
    String digit = settings.hubToolNumber?.toString()
    return (digit != null && digit ==~ /^[0-9]$/) ? digit : null
}

String _externalToolName(String name) {
    String digit = _hubToolNumber()
    return (digit != null && name?.startsWith("hub_")) ? "hub" + digit + name.substring(3) : name
}

// Plain hub_ names still pass, so a client with a stale cached catalog keeps working.
String _internalToolName(String name) {
    String digit = _hubToolNumber()
    return (digit != null && name?.startsWith("hub${digit}_")) ? "hub" + name.substring(4) : name
}

// Renames the entry and, for a gateway, its tool= enum and "Available tools:" catalog lines.
private Map _externalizeToolEntry(Map tool) {
    Map result = tool + [name: _externalToolName(tool.name as String)]
    def subEnum = tool.inputSchema?.properties?.tool?.enum
    if (subEnum instanceof List) {
        Map renamed = (subEnum as List).collectEntries { [(it): _externalToolName(it as String)] }
        String description = tool.description as String
        renamed.each { internalName, externalName ->
            description = description.replace("- ${internalName}:".toString(), "- ${externalName}:".toString())
        }
        result.description = description
        result.inputSchema = (tool.inputSchema as Map) + [
            properties: (tool.inputSchema.properties as Map) + [
                tool: (tool.inputSchema.properties.tool as Map) + [enum: renamed.values() as List]
            ]
        ]
    }
    return result
}

private def _normalizeInboundToolName(msg) {
    if (_hubToolNumber() == null || !(msg.params instanceof Map)) return msg
    Map params = msg.params as Map
    Map newParams = params
    if (params.name instanceof String) {
        newParams = newParams + [name: _internalToolName(params.name as String)]
    }
    if (params.arguments instanceof Map && params.arguments.tool instanceof String) {
        newParams = newParams + [arguments: (params.arguments as Map) + [tool: _internalToolName(params.arguments.tool as String)]]
    }
    return msg + [params: newParams]
}

def handleToolsList(msg) {
    // tools/list returns the full catalog in a single response. Pagination was
    // attempted in #180 (page size 50, cursor-based; ported via #190), but in
    // practice many MCP clients -- including Claude.ai's connector -- do NOT
    // iterate `nextCursor` automatically, so any client that ignored pagination
    // only ever saw the first 50 tools (silent catalog truncation, ~50% of the
    // flat-mode catalog invisible to those clients). The MCP protocol allows
    // but does not require server-side pagination of tools/list; the safer
    // default is "send the whole catalog and let the universal response-size
    // guard at handleMcpRequest() backstop oversized responses with a loud
    // -32603 envelope" rather than "split silently and hope the client iterates."
    //
    // Stale clients that pass a `cursor` param get the full catalog regardless;
    // there is no longer a nextCursor in the response, so any iteration loop
    // terminates after one call. Cursor pagination on tools/call (hub_list_devices,
    // hub_list_apps, hub_list_rules, etc. via _paginateList) is unchanged
    // -- that is opt-in and the size guard's "suggestion" hints already point
    // callers at it when needed.
    def all = getToolDefinitions()
    if (_hubToolNumber() != null) all = all.collect { _externalizeToolEntry(it as Map) }
    // CacheableResult (SEP-2549): tools/list results carry the ttlMs freshness
    // hint plus cacheScope. Scope is "private" -- the endpoint is authenticated by
    // a per-install OAuth token and the catalog it returns is shaped by that
    // install's settings, so a shared intermediary must never serve one install's
    // catalog to another authorization context.
    return jsonRpcResult(msg.id, [tools: all, ttlMs: cacheHintTtlMs(), cacheScope: "private"])
}

// ==================== MCP RESOURCES (issue #366) ====================
// A stateless read-only resources surface: resources/list + resources/read, no
// subscriptions (see serverCapabilities). Exposed resources are the tool-guide sections
// (the same content hub_get_tool_guide serves -- clients that prefer resources over an
// extra tool call read them here) plus the live context snapshot in both plain-text
// (hubitat://context-summary) and JSON (hubitat://context) forms. Like tools/list, the
// SEP-2549 cache hints ride unconditionally: the draft-era result schemas REQUIRE
// ttlMs/cacheScope and the legacy list/read result schemas are passthrough.

def _guideResourceUriPrefix() { "hubitat://guide/" }

// Each resource group mirrors the VISIBILITY of the tool whose content it serves, via
// getHiddenToolNames() -- the same source of truth the catalog and search consume ("a
// disabled tool disappears from every surface"). That covers the Read master AND the
// #114 Advanced per-tool overrides, so the resources surface can never serve content
// its tool counterpart is gated from serving. Mirroring is at TOOL granularity: the
// mode/HSM header data in the context snapshot is part of hub_list_devices' own
// format='context' output (the tool serves it under the same gate), not a reach into
// hub_list_modes / hub_get_hsm_status. (The best-practice acknowledgment gate is a
// different, write-only gate and does not apply to resources; a guide resource publishes
// the same acknowledgment keys as its hub_get_tool_guide section.)
def _contextResourcesEnabled() { !getHiddenToolNames().contains("hub_list_devices") }
def _guideResourcesEnabled() { !getHiddenToolNames().contains("hub_get_tool_guide") }

// Names the gate that hid a mirrored tool, for the -32002 refusal text.
def _resourceGateCause(String mirroredTool) {
    if (settings.enableRead == false) return "Read tools are disabled in MCP Rule Server settings (Enable Read Tools)"
    if (callerClient != null && !getEffectiveDisabledTools().contains(mirroredTool)) {
        return "the mirrored tool is not enabled for client '${callerClient.label}'"
    }
    return "the mirrored tool is disabled in Advanced settings (Per-tool Overrides)"
}

def _resourceCatalog() {
    def entries = []
    // One getHiddenToolNames() computation for both group checks (it rebuilds the
    // gateway config each call; the per-read helpers stay separate for the read paths).
    def hidden = getHiddenToolNames()
    if (!hidden.contains("hub_list_devices")) {
        entries << [
            uri: "hubitat://context-summary",
            name: "context-summary",
            title: "Live Context Summary",
            description: "Plain-text house snapshot: current mode (+ HSM when available) and one line per MCP-visible device -- 'Label (id, room) - capabilities; attr=value, ...', with values as the hub's Devices page shows them (no units). Truncates on very large inventories (with an explicit marker); hub_list_devices format='context' is the same snapshot with filters and cursor paging.",
            mimeType: "text/plain"
        ]
        entries << [
            uri: "hubitat://context",
            name: "context",
            title: "Live Context (JSON)",
            description: "JSON twin of the context summary: currentMode, hsmStatus (when available), modes, rooms[] with deviceIds, and one compact record per MCP-visible device (id, label, room, capabilities, attribute values projected through the default context attribute set, as strings). Device records truncate on very large inventories (truncated: true + note); hub_list_devices is the filtered, paged form.",
            mimeType: "application/json"
        ]
    }
    if (!hidden.contains("hub_get_tool_guide")) {
        _servedGuideSections().each { section, text ->
            entries << [
                uri: "${_guideResourceUriPrefix()}${section}".toString(),
                name: "guide-${section}".toString(),
                title: "Tool Guide: ${section}".toString(),
                description: "The '${section}' section of the MCP tool guide (same content as hub_get_tool_guide(section='${section}')).".toString(),
                mimeType: "text/markdown"
            ]
        }
    }
    return entries
}

def handleResourcesList(msg) {
    return jsonRpcResult(msg.id, [resources: _resourceCatalog(), ttlMs: cacheHintTtlMs(), cacheScope: "private"])
}

// No URI templates are served; an empty list (not -32601) tells spec-following clients
// the surface exists and is simply empty.
def handleResourcesTemplatesList(msg) {
    return jsonRpcResult(msg.id, [resourceTemplates: [], ttlMs: cacheHintTtlMs(), cacheScope: "private"])
}

def handleResourcesRead(msg) {
    def uri = msg.params?.uri
    if (!(uri instanceof String) || uri.isEmpty()) {
        return jsonRpcError(msg.id, -32602, "Invalid params: 'uri' is required (call resources/list for available URIs)")
    }
    if (uri == "hubitat://context-summary" || uri == "hubitat://context") {
        if (!_contextResourcesEnabled()) {
            // Spec resource-error code -32002; the message names the gate that actually applied.
            return jsonRpcError(msg.id, -32002, "Resource not available: ${uri} reads live device state and ${_resourceGateCause('hub_list_devices')}.", [uri: uri])
        }
        // Live state: ttlMs 0 tells caching intermediaries the content is immediately stale.
        // Unlike tools/call, resources/read has no per-call error logging of its own, so a
        // builder throw would otherwise reach the client as a bare -32603 with nothing in
        // the hub log -- log it richly here, then map like handleToolsCall would: an
        // IllegalArgumentException is caller-recoverable (-32602; resources/read is not a tool call), anything else rethrows
        // into the top-level -32603.
        try {
            if (uri == "hubitat://context-summary") {
                return jsonRpcResult(msg.id, [
                    contents: [[uri: uri, mimeType: "text/plain", text: _buildContextSummaryText()]],
                    ttlMs: 0, cacheScope: "private"
                ])
            }
            return jsonRpcResult(msg.id, [
                contents: [[uri: uri, mimeType: "application/json", text: groovy.json.JsonOutput.toJson(_buildContextJson())]],
                ttlMs: 0, cacheScope: "private"
            ])
        } catch (IllegalArgumentException iae) {
            return jsonRpcError(msg.id, -32602, "Invalid params: ${iae.message}")
        } catch (Exception e) {
            mcpLogError("resources", "resources/read ${uri} failed", e)
            throw e
        }
    }
    if (uri.startsWith(_guideResourceUriPrefix())) {
        def section = uri.substring(_guideResourceUriPrefix().length())
        def sections = _servedGuideSections()
        if (sections.containsKey(section)) {
            if (!_guideResourcesEnabled()) {
                return jsonRpcError(msg.id, -32002, "Resource not available: ${uri} mirrors hub_get_tool_guide and ${_resourceGateCause('hub_get_tool_guide')}.", [uri: uri])
            }
            return jsonRpcResult(msg.id, [
                contents: [[uri: uri, mimeType: "text/markdown", text: _guideSectionServed(section, sections.get(section))]],
                ttlMs: cacheHintTtlMs(), cacheScope: "private"
            ])
        }
    }
    return jsonRpcError(msg.id, -32002, "Resource not found: ${uri}. Call resources/list for available URIs.", [uri: uri])
}

// MCP 2026-07-28 request-to-request continuation, for every tool on a modern request. A call
// runs in this request and answers in one round trip; requestState comes back only for work
// that is still running when the request's budget ends, or that paused with work left. A write
// holds an in-memory record from its first slice, so an identical replay while it runs rejoins
// it instead of starting a second write; a read reserves one only when it continues. Records
// live in this class's memory only. Every state-bearing
// continuation enters at the claim below. Legacy (2025-11-25) requests take
// handleToolsCallLegacy, which is feature-frozen.
def handleToolsCall(msg) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def toolName = msg.params?.name
        def args = msg.params?.arguments ?: [:]
        def gatewayConfig = getGatewayConfig()
        def reactiveToolName = (gatewayConfig.containsKey(toolName) && args instanceof Map
                && args.tool instanceof String && args.tool) ? args.tool : toolName
        def requestState = msg.params?.requestState

        if (!toolName) return jsonRpcError(msg.id, -32602, "Invalid params: tool name required")
        if (!_modernEraRequest()) {
            if (requestState != null) {
                return jsonRpcError(msg.id, -32602,
                    "Invalid params: requestState requires MCP-Protocol-Version ${modernProtocolVersion()} or later.")
            }
            return handleToolsCallLegacy(msg)
        }
        if (!(args instanceof Map)) {
            return jsonRpcError(msg.id, -32602, "Invalid params: tool arguments must be an object")
        }
        String leafName = reactiveToolName?.toString()
        // A mis-routed gateway call, or one whose leaf arguments are not an object, runs no leaf: the
        // plain dispatcher answers it with its usual refusal.
        boolean validRoute = toolName == leafName || (settings.useGateways != false &&
            gatewayConfig[toolName]?.tools?.contains(leafName))
        if (requestState == null && (!validRoute || !(_mrtrLeafArguments(toolName?.toString(), leafName, args as Map) instanceof Map))) {
            return handleToolsCallLegacy(msg)
        }

        Map rec = null
        Map claim = null
        String readSnapshotId = null
        String stateId = requestState?.toString()
        boolean rejoined = false
        def sliceResult = null
        Map executionArgs = null
        long reqT0 = now()
        try {
            def binding = _mrtrBinding(toolName, reactiveToolName, args)
            boolean write = _isActualWriteCall(toolName, leafName, args)
            if (stateId == null) {
                def leafArgs = _mrtrLeafArguments(toolName?.toString(), leafName, args as Map)
                if (!write) {
                    // A read runs before reserving: only a fetch still pending at the budget
                    // reserves a requestState for the client to continue.
                    Map readArgs = _mrtrCopyMap(args as Map)
                    if (toolName != leafName || _budgetAwareTools().contains(leafName)) readArgs.__reqT0 = reqT0
                    if (_deviceSnapshotRead(leafName, leafArgs) && _mrtrReadContinuationActive()) {
                        readSnapshotId = java.util.UUID.randomUUID().toString()
                    }
                    def readResult = _executeWithDeviceReadContext(toolName, readArgs,
                        readSnapshotId ? [id: readSnapshotId, fresh: true] : null)
                    if (readResult == null) readResult = [isError: true, error: "Tool ${leafName} returned no result".toString(), tool: leafName]
                    if (!(readResult instanceof Map && readResult.status == "in_progress")) {
                        return _renderToolResult(msg.id, toolName, reactiveToolName, args, readResult, false)
                    }
                } else {
                    _mrtrValidateAccess(toolName, reactiveToolName, args, true)
                    if (leafName == "hub_create_backup") _requireCreateBackupConfirm(leafArgs)
                }
                Map audit = write ? _writeAuditContext(msg, toolName, reactiveToolName, args, "modern") : null
                def reservation = _mrtrReserve(toolName, reactiveToolName, binding, !write,
                    readSnapshotId, write && _mrtrBackgroundWrite(leafName, leafArgs), audit)
                if (reservation.accepted != true) {
                    _writeAuditLog(audit, "refused", [reason: reservation.refusal?.status ?: "refused"])
                    return _renderToolResult(msg.id, toolName, reactiveToolName, args,
                        reservation.refusal, true)
                }
                stateId = reservation.stateId?.toString()
                if (audit != null && reservation.rejoined != true) _writeAuditLog(audit + [writeId: stateId], "started", [:])
                // rejoined marks a byte-identical call that coalesced onto an already-reserved
                // record. Every response to that call carries the marker: a state-only reply,
                // or the retained result when the original has already finished. A duplicate
                // that finds the record active but unclaimed becomes the owner of its next
                // slice, which is still the one logical operation, never a second write.
                rejoined = reservation.rejoined == true
                if (!write) {
                    // The read is already running in the background; hand back its state.
                    return jsonRpcResult(msg.id, _mrtrPendingResult(stateId, rejoined, reactiveToolName,
                        "the read is still fetching in the background"))
                }
            }
            // A write claims its record in the same request that reserved it and runs the
            // first slice now. The spec forbids a server from assuming the client will retry
            // at all, so a write that finishes within this request's budget must not depend
            // on one. A rejoined replay observes the running owner here instead of executing twice.
            claim = _mrtrClaimWithWait(stateId, toolName, reactiveToolName,
                binding, reqT0, !_mrtrRunsInRequest(leafName, _mrtrLeafArguments(toolName?.toString(), leafName, args as Map)))
            rec = claim.record as Map
            if (claim.outcome == "terminal") {
                if (rec.terminalResult instanceof Map && rec.terminalResult.__slowReadReplay == true && rec.read == true) {
                    Map replayArgs = _mrtrCopyMap(args as Map)
                    if (toolName != leafName || _budgetAwareTools().contains(leafName)) replayArgs.__reqT0 = reqT0
                    // fresh limits a read to ~5 s old; a replay takes whatever read is kept, for the record's whole window.
                    def replayLeafArgs = _mrtrLeafArguments(toolName, rec.leafTool?.toString(), replayArgs)
                    if (replayLeafArgs instanceof Map) {
                        replayLeafArgs.remove("fresh")
                        if (!replayLeafArgs.is(replayArgs)) replayArgs.args = replayLeafArgs
                    }
                    def replayed = _executeWithDeviceReadContext(toolName, replayArgs,
                        rec.readSnapshotId ? [id: rec.readSnapshotId, fresh: false] : null)
                    if (replayed instanceof Map && replayed.status == "in_progress") {
                        // The snapshot is gone and a fresh fetch did not land in time; a
                        // terminal record cannot continue, so the client starts a fresh call.
                        throw new IllegalArgumentException("Invalid or expired requestState")
                    }
                    return _renderToolResult(msg.id, toolName, reactiveToolName, args, replayed, false)
                }
                return _renderToolResult(msg.id, toolName, reactiveToolName, args,
                    _mrtrMarkRejoined(rec.terminalResult, rejoined), rec.terminalIsError == true)
            }
            if (claim.outcome == "in_progress") {
                // Runtime contention is still the same logical request, not a
                // malformed JSON-RPC call. Keep an automatic modern client in
                // its continuation loop without advancing or restarting work.
                return jsonRpcResult(msg.id, _mrtrPendingResult(stateId, rejoined, reactiveToolName,
                    "another request currently owns the running slice"))
            }

            executionArgs = (rec.nextArguments instanceof Map)
                ? _mrtrCopyMap(rec.nextArguments as Map)
                : _mrtrCopyMap(args as Map)
            boolean detached = rec.background == true
            if (detached) {
                executionArgs.remove("__reqT0")
                def leafExecutionArgs = _mrtrLeafArguments(toolName?.toString(),
                    reactiveToolName?.toString(), executionArgs)
                if (leafExecutionArgs instanceof Map) leafExecutionArgs.remove("__reqT0")
            } else if (_budgetAwareTools().contains(reactiveToolName?.toString())) {
                executionArgs.__reqT0 = reqT0
            }

            _mrtrValidateAccess(toolName, reactiveToolName, executionArgs, false)
            if (detached) {
                Map scheduled = _mrtrScheduleSlice(stateId, rec, claim, executionArgs)
                if (scheduled.accepted == true) {
                    Map observed = _mrtrObserveScheduled(stateId, claim, reqT0)
                    if (observed.outcome == "terminal") {
                        Map terminalRec = observed.record as Map
                        return _renderToolResult(msg.id, toolName, reactiveToolName, executionArgs,
                            _mrtrMarkRejoined(terminalRec.terminalResult, rejoined), terminalRec.terminalIsError == true)
                    }
                    return jsonRpcResult(msg.id, _mrtrPendingResult(stateId, rejoined, reactiveToolName,
                        "the background worker was still running when this request's wait budget ran out"))
                }
                // The hub refused the worker, so this slice runs in the request.
                if (_budgetAwareTools().contains(reactiveToolName?.toString())) executionArgs.__reqT0 = reqT0
            }
            sliceResult = _mrtrExecuteSlice(stateId, rec, executionArgs)
            Map completion = _mrtrCommitSlice(stateId, rec, claim, executionArgs, sliceResult)
            if (completion.outcome == "continued") {
                return jsonRpcResult(msg.id, _mrtrPendingResult(stateId, rejoined, reactiveToolName,
                    "this slice finished with work remaining"))
            }
            return _renderToolResult(msg.id, toolName, reactiveToolName, executionArgs,
                _mrtrMarkRejoined(completion.result, rejoined), completion.isError == true)
        } catch (IllegalArgumentException e) {
            if (rec instanceof Map && claim?.outcome == "claimed") {
                _mrtrAbandon(stateId, rec, claim, "validation_error")
            }
            mcpLog("error", "server", "Validation error in ${reactiveToolName}: ${e.message}", null,
                [details: _toolLogDetails(reactiveToolName, toolName, args, [error: e.message])])
            return _renderValidationError(msg.id, toolName, reactiveToolName, args, e.message, rejoined, rec)
        } catch (Exception e) {
            mcpLog("error", "server", "MRTR tool execution error in ${reactiveToolName}: ${e.message}", null,
                [details: _toolLogDetails(reactiveToolName, toolName, args, [error: e.message]),
                 stackTrace: _exceptionStack(e)])
            if (e instanceof IllegalStateException && sliceResult instanceof Map &&
                    e.message?.startsWith("requestState ownership was lost")) {
                // The slice ran; only its record bookkeeping was lost. Report the batch-wide
                // ledger, not the tail slice's share, and keep any caveat the slice carried.
                def orphaned = [:] + (_mrtrAggregateTerminal(rec, sliceResult) as Map)
                String lostNote = "The operation ran, but its continuation record was lost before the result " +
                    "could be stored, so this requestState cannot replay it. Inspect the target before any follow-up."
                // A slice that paused with work left behind is now an unfinished operation: the
                // aggregate drops the remainder it expected the next slice to consume, so put it
                // back and say plainly that nothing will run it.
                Map remainder = (executionArgs instanceof Map)
                    ? _mrtrContinuation(reactiveToolName?.toString(), executionArgs, sliceResult, rec) : null
                if (remainder != null) {
                    orphaned.success = false
                    orphaned.isError = true
                    if (sliceResult.remainingRuleIds instanceof List) orphaned.remainingRuleIds = sliceResult.remainingRuleIds
                    // A clone/import slice hands back only its control sentinel, whose checkpoint
                    // is internal (temporary cloner app id, phase). Never serialize that; the temp
                    // app it names has no record left to finish it, so remove the app as well.
                    if (sliceResult.__mrtrContinue instanceof Map) {
                        Map lostCheckpoint = (sliceResult.__mrtrContinue.checkpoint instanceof Map)
                            ? sliceResult.__mrtrContinue.checkpoint as Map : null
                        orphaned.remove("__mrtrContinue")
                        orphaned.tool = reactiveToolName
                        orphaned.error = "Tool error: ${reactiveToolName} paused at its ${sliceResult.__mrtrContinue.kind} " +
                            "checkpoint and the continuation record was lost, so the operation cannot finish.".toString()
                        if (lostCheckpoint != null) _mrtrCleanupRecord([checkpoint: lostCheckpoint])
                    }
                    lostNote += " The work after this slice did not run and will not run from this requestState; " +
                        "results record what did. Start a fresh call for only the unfinished items. " +
                        "Do not repeat the whole operation."
                }
                orphaned.note = ((orphaned.note ? orphaned.note + " " : "") + lostNote).toString()
                return _renderToolResult(msg.id, toolName, reactiveToolName, args,
                    _mrtrMarkRejoined(orphaned, rejoined), _isFailureResult(orphaned))
            }
            def failure = _mrtrFailureWithLedger(rec, reactiveToolName, "Tool error: ${e.message}".toString())
            if (rec instanceof Map && claim?.outcome == "claimed") {
                _mrtrCleanupRecord(rec)
                _mrtrStoreTerminal(stateId, rec, claim, failure, true, _threwOutcome(e))
            }
            return _renderToolResult(msg.id, toolName, reactiveToolName, args,
                _mrtrMarkRejoined(failure, rejoined), true)
        } catch (Error fatal) {
            _mrtrSettleFatal(stateId, rec, claim, fatal)
            throw fatal
        }
    }.call(null)
}

// An Error skips catch(Exception). Left alone the claim stays live: the write holds its slot and every
// identical retry rejoins it until the code reloads. A scheduled worker settles its own claim.
private void _mrtrSettleFatal(String stateId, Map rec, Map claim, Throwable fatal) {
    try {
        if (!(rec instanceof Map) || claim?.outcome != "claimed") return
        synchronized (WRITE_RESERVATION_LOCK) { if (MRTR_WORK_ITEMS.get(claim.claimId?.toString()) != null) return }
        def failure = _mrtrFailureWithLedger(rec, rec.leafTool,
            "Tool error: the call ended on ${fatal.class.simpleName} before it produced a result. Read the target before repeating it.".toString())
        failure.outcomeUnknown = true
        _mrtrCleanupRecord(rec)
        _mrtrStoreTerminalOrLog(stateId, rec, claim, failure, rec.leafTool)
    } catch (Throwable ignored) { }
}

// A state-only continuation is invisible to anyone reading the hub log unless it is said
// out loud: a client that cannot render input_required shows a generic error, and the
// operator's only evidence is here. Info, not debug, so it is on by default.
private Map _mrtrPendingResult(String stateId, boolean rejoined = false, leafTool = null, String reason = null) {
    Map pending = [resultType: "input_required", requestState: stateId]
    if (rejoined) pending.rejoined = true
    boolean write = _mrtrPromote(stateId)
    if (leafTool != null) {
        String leaf = leafTool.toString()
        mcpLog("info", "mrtr", "${leaf}: returned requestState ${stateId}${rejoined ? ' to a rejoined duplicate call' : ''}" +
            " (${reason ?: 'work still running'}). The hub keeps working; a continuing client repeats the identical call " +
            "with that state" + (write ? ", and the server resumes a paused write itself after ~${_mrtrAutoContinueDelaySeconds()}s if none does" : "") +
            ". A client that shows an error instead should read the target before repeating the call.")
    }
    return pending
}

// Once a client holds its requestState, a write record gets the expiry cleanup job; a read record
// only gets handedOut. Returns whether the record is a write (false when gone).
private boolean _mrtrPromote(String stateId) {
    synchronized (WRITE_RESERVATION_LOCK) {
        def rec = _writeStateMapLocked("mrtrRequests").get(stateId)
        if (!(rec instanceof Map)) return false
        if (rec.read == true) {
            rec.handedOut = true
            return false
        }
        if (rec.transient == true) {
            Map held = [:] + (rec as Map)
            held.remove("transient")
            _mrtrPutLocked(stateId, held)
        }
        return true
    }
}

private def _mrtrMarkRejoined(result, boolean rejoined) {
    if (!rejoined || !(result instanceof Map)) return result
    return ([:] + (result as Map)) + [rejoined: true]
}

// A failed slice may sit on top of committed earlier slices: hand back that ledger and
// say the failing slice may also have changed the hub, so the caller inspects instead
// of repeating the whole operation.
private Map _mrtrFailureWithLedger(Map rec, leafTool, String error, boolean refused = false) {
    def failure = [success: false, isError: true, tool: _externalToolName(leafTool as String), error: error]
    _mrtrAttachLedger(failure, rec, refused)
    return failure
}

// refused: the slice was turned away before it ran, so its stored tail is exactly what never ran.
private void _mrtrAttachLedger(Map failure, Map rec, boolean refused = false) {
    if (!(rec instanceof Map && rec.aggregate instanceof Map && !rec.aggregate.isEmpty())) return
    failure.aggregate = _mrtrCopyMap(rec.aggregate as Map)
    List tailKey = [hub_call_device_command: ["commands", "remainingCommands"], hub_call_rule: ["ruleId", "remainingRuleIds"],
                    hub_create_driver: ["installs", "installsRemaining"], hub_update_driver: ["updates", "updatesRemaining"]][rec.leafTool]
    def leaf = (refused && tailKey && rec.nextArguments instanceof Map)
        ? _mrtrLeafArguments(rec.outerTool?.toString(), rec.leafTool?.toString(), rec.nextArguments as Map) : null
    if (leaf instanceof Map && leaf[tailKey[0]] instanceof List) {
        failure[tailKey[1]] = leaf[tailKey[0]]
        failure.note = "aggregate records earlier checkpointed slices; this refusal ran nothing, and ${tailKey[1]} " +
            "is what did not run. Once the refusal is resolved, send only that in a new call.".toString()
        return
    }
    failure.note = "aggregate records earlier checkpointed slices. The failing slice may " +
        "also have changed the hub before the error; inspect the target and deferred " +
        "finalization before deciding on a follow-up. Do not repeat the whole operation."
}

def handleToolsCallLegacy(msg) {
    def toolName = msg.params?.name
    def args = msg.params?.arguments ?: [:]
    def gatewayConfig = getGatewayConfig()
    def reactiveToolName = (gatewayConfig.containsKey(toolName) && args instanceof Map
            && args.tool instanceof String && args.tool) ? args.tool : toolName

    if (!toolName) {
        return jsonRpcError(msg.id, -32602, "Invalid params: tool name required")
    }

    long reqT0 = now()
    String writeLeaseId = null
    Map audit = null
    Map outcome = null
    try {
        if (_isActualWriteCall(toolName, reactiveToolName, args)) {
            String transport = _modernEraRequest() ? "modern" : "legacy"
            def reservation = _writeReserveRequest(reactiveToolName, transport)
            audit = _writeAuditContext(msg, toolName, reactiveToolName, args, transport)
            if (reservation.accepted != true) {
                _writeAuditLog(audit, "refused", [reason: reservation.refusal?.status ?: "refused"])
                audit = null
                return _renderToolResult(msg.id, toolName, reactiveToolName, args,
                    reservation.refusal, true)
            }
            writeLeaseId = reservation.leaseId?.toString()
            if (audit != null) audit.writeId = writeLeaseId
            _writeAuditLog(audit, "started", [:])
        }
        // Legacy clients keep the existing remainder-bearing result. The budget
        // clock is internal and only reaches the explicitly budget-aware leaves.
        if (args instanceof Map && _budgetAwareTools().contains(reactiveToolName?.toString())) {
            args.__reqT0 = reqT0
        }
        def result = executeTool(toolName, args)
        if (result == null) {
            mcpLog("error", "server", "Tool ${reactiveToolName} returned null -- internal tool bug", null, [
                details: _toolLogDetails(reactiveToolName, toolName, args)
            ])
            result = [isError: true, error: "Tool ${reactiveToolName} returned no result",
                      tool: reactiveToolName]
            // The tool may have changed the hub before failing to report it.
            if (audit != null) outcome = [outcome: "unknown", error: "tool returned no result"]
        }
        if (audit != null && outcome == null) outcome = _writeOutcome(result)
        return _renderToolResult(msg.id, toolName, reactiveToolName, args, result,
            _isFailureResult(result))
    } catch (IllegalArgumentException e) {
        if (audit != null && outcome == null) outcome = [outcome: "failed", error: "validation refused the call"]
        mcpLog("error", "server", "Validation error in ${reactiveToolName}: ${e.message}", null, [
            details: _toolLogDetails(reactiveToolName, toolName, args, [error: e.message])
        ])
        return _renderValidationError(msg.id, toolName, reactiveToolName, args, e.message)
    } catch (Exception e) {
        if (audit != null && outcome == null) outcome = _threwOutcome(e)
        mcpLog("error", "server", "Tool execution error in ${reactiveToolName}: ${e.message}", null, [
            details: _toolLogDetails(reactiveToolName, toolName, args, [error: e.message]),
            stackTrace: _exceptionStack(e)
        ])
        log.error "Tool execution error: ${e.message} (${e.class.simpleName})"
        return jsonRpcResult(msg.id, [
            content: [[type: "text", text: "Tool error: ${e.message}"]],
            isError: true
        ])
    } finally {
        if (writeLeaseId != null) _writeReleaseRequest(writeLeaseId)
        if (audit != null && writeLeaseId != null) {
            // No captured outcome means an Error escaped before a result existed.
            Map fin = outcome ?: [outcome: "unknown", error: "request ended before a result was produced"]
            _writeAuditLog(audit, "finished", fin + [durationMs: now() - reqT0])
        }
    }
}

// ==================== Write audit records ====================
// Every write, in both eras (a modern one logs when its record is reserved and when its terminal
// result is stored), leaves a started and a finished line in the MCP log
// under component "write", at info level and regardless of the configured MCP log level,
// so a client that lost a response can learn the outcome without having raised the level
// first. Only identifiers are recorded, never argument values or results (issue #530).

private Map _writeAuditContext(msg, toolName, reactiveToolName, args, String transport) {
    try {
        String leaf = reactiveToolName?.toString()
        Map ctx = [tool: leaf, transport: transport, target: _writeTargetSummary(leaf, toolName?.toString(), args)]
        if (toolName?.toString() != leaf) ctx.gateway = toolName?.toString()
        if (msg?.id != null) ctx.rpcId = msg.id.toString()
        return ctx
    } catch (Exception ignored) {
        return null
    }
}

private void _writeAuditLog(Map audit, String phase, Map extra) {
    if (audit == null) return
    try {
        Map details = [phase: phase, tool: audit.tool]
        if (audit.gateway) details.gateway = audit.gateway
        if (audit.writeId) details.writeId = audit.writeId
        if (audit.rpcId != null) details.rpcId = audit.rpcId
        details.transport = audit.transport
        details.target = audit.target ?: [:]
        details.putAll(extra ?: [:])
        if (details.error != null) details.error = details.error.toString().take(200)
        String target = (audit.target ?: [:]).collect { k, v -> "${k}=${v}" }.join(",")
        String rpc = audit.rpcId != null ? audit.rpcId : "none"
        String message
        if (phase == "refused") {
            message = "write refused: ${audit.tool} reason=${details.reason} target=${target} rpc=${rpc}"
        } else if (phase == "started") {
            message = "write started: ${audit.tool} target=${target} write=${audit.writeId} rpc=${rpc} via=${audit.transport}"
        } else {
            message = "write finished: ${audit.tool} outcome=${details.outcome} target=${target} write=${audit.writeId} rpc=${rpc} ms=${details.durationMs}" +
                (details.error ? " error=${details.error}" : "")
        }
        _mcpLogRecord(initDebugLogs(), "info", "write", message.toString(), null, [details: details])
    } catch (Exception ignored) { }
}

private List _writeTargetKeys() {
    return ["appId", "nativeAppId", "ruleId", "deviceId", "itemId", "fromDeviceId", "toDeviceId", "oldDeviceId",
        "newDeviceId", "nodeId", "driverId", "roomId", "name", "id", "jobId", "type", "action", "scope",
        "backupKey", "ref", "mode", "fileName", "path"]
}

// Identifier-shaped arguments only, from a fixed allowlist; anything that could carry a
// value, code or a secret is never read.
private Map _writeTargetSummary(String leaf, String outer, args) {
    try {
        if (!(args instanceof Map)) return [:]
        def leafArgs = _mrtrLeafArguments(outer, leaf, args as Map)
        if (!(leafArgs instanceof Map)) return [:]
        Map target = [:]
        for (String key : _writeTargetKeys()) {
            if (target.size() >= 8) break
            def v = leafArgs.get(key)
            if (v instanceof CharSequence || v instanceof Number || v instanceof Boolean) {
                target.put(key, v.toString().take(80))
            } else if (v instanceof List && !v.isEmpty() &&
                    v.every { it instanceof CharSequence || it instanceof Number || it instanceof Boolean }) {
                String joined = v.take(5).collect { it.toString().take(80) }.join(",")
                target.put(key, (v.size() > 5 ? "${joined},+${v.size() - 5} more" : joined).toString())
            }
        }
        return target
    } catch (Exception ignored) {
        return [:]
    }
}

// A tool that threw may have changed the hub first, so its write is unknown, not failed.
private Map _threwOutcome(Exception e) { [outcome: "unknown", error: "tool threw ${e.class.simpleName}".toString()] }

// Outcome of a write that produced a result. A paused remainder envelope (status
// in_progress with no background requestId) committed some steps and returned the rest to
// the caller, so it is partial; only a scheduled background worker is "accepted". Result
// error text can echo arguments, so only a short status code is recorded for it.
private Map _writeOutcome(result) {
    try {
        if (!(result instanceof Map)) return [outcome: "completed"]
        Map r = result as Map
        if (r.__workerValidation != null) return [outcome: "failed", error: "validation refused the call"]
        if (r.status?.toString() == "in_progress") {
            return r.requestId != null ? [outcome: "accepted"]
                : [outcome: "partial", error: "paused with remaining work in the result"]
        }
        if (r.partial == true) return [outcome: "partial", error: _writeOutcomeCode(r, "some items did not apply")]
        if (r.outcomeUnknown == true) return [outcome: "unknown", error: _writeOutcomeCode(r, "the hub did not confirm the write")]
        if (_isFailureResult(r)) {
            // A failure that lists applied work changed the hub before it failed.
            boolean appliedSome = r.applied instanceof List && !r.applied.isEmpty()
            return [outcome: appliedSome ? "partial" : "failed", error: _writeOutcomeCode(r, "tool returned a failure result")]
        }
        if (r.stateError instanceof CharSequence && r.stateError.toString().trim()) {
            return [outcome: "unknown", error: "the write ran but reading the resulting state failed"]
        }
        return [outcome: "completed"]
    } catch (Exception ignored) {
        return [outcome: "unknown", error: "outcome could not be classified"]
    }
}

private String _writeOutcomeCode(Map r, String fallback) {
    def status = r.status
    if (status instanceof CharSequence && status.toString() ==~ /[A-Za-z0-9_.-]{1,64}/) return status.toString()
    return fallback
}

// ==================== Slow-op time budgets ====================
// Eligible modern calls use MCP request-to-request continuation. Legacy calls
// retain the established in_progress remainder envelope, so both paths share the
// same bounded leaf loops and transport-specific time budgets.

// True only when THIS request arrived over the cloud relay. requestSource is a
// mapped-endpoint property ("local"|"cloud"); any access failure (older firmware,
// non-request context) reads as local, which selects the LAN budget (inert at its
// default 0).
def _isCloudRequest() {
    // A background worker has no request; it keeps the transport of the request that started it.
    if (REQUEST_SETTINGS instanceof Map && REQUEST_SETTINGS.containsKey("cloud")) return REQUEST_SETTINGS.cloud == true
    try { return request?.requestSource?.toString() == "cloud" }
    catch (Exception e) { return false }
}

// Issue #453: per-transport access toggles. Opt-out, not opt-in: the user already opted in by
// enabling OAuth in Apps Code, which opens both endpoints. Only an explicit false blocks.
def _transportEnabled() {
    return settings[_isCloudRequest() ? "enableCloudAccess" : "enableLocalAccess"] != false
}

def _transportDisabledMessage() {
    return "Forbidden: ${_isCloudRequest() ? 'cloud' : 'local'} access to this MCP server is disabled. Turn it on in the MCP Rule Server app on the hub."
}

def _transportDisabledResponse() {
    return render(status: 403, contentType: "application/json",
                  data: groovy.json.JsonOutput.toJson(jsonRpcError(null, -32600, _transportDisabledMessage())))
}

// Relay time budget in ms. 0 disables self-budgeting; unset defaults to 6000. The check fires
// BETWEEN steps, so an answered leg = budget + the last step it started (1-2s for a wizard POST on
// a loaded hub, ~0.9s more when the hub's per-app load limiter is tripping) + ~0.35s relay
// overhead. Measured on the e2e MRTR proof: 8000 -> 9.855s max leg (over the 9.5s bound), 7000 ->
// 8.844s; 6000 lands legs near 8s healthy and ~8.75s throttled.
// The budget is a setting, never a literal elsewhere -- read it here.
def _relayBudgetMs() {
    return _flooredBudgetMs(settings.relayBudgetMs != null ? (settings.relayBudgetMs as Long) : 6000L)
}

// LAN time budget in ms. Default 0 = off: LAN has no fixed transport ceiling, so
// the pause is opt-in for clients whose own request timeout kills slow multi-step
// writes (set it below that client timeout, leaving room for the floor below).
def _lanBudgetMs() {
    return _flooredBudgetMs(settings.lanBudgetMs != null ? (settings.lanBudgetMs as Long) : 0L)
}

// Positive budgets have a 6000 ms floor on both transports so eight Logs-page observation
// slices cover the native fetch timeout. Zero (off) passes through unchanged.
private long _flooredBudgetMs(long configuredMs) {
    return configuredMs > 0L ? Math.max(6000L, configuredMs) : configuredMs
}

def _maxConcurrentWrites() {
    def value = settings.maxConcurrentWrites
    if (value == null) return 2
    try {
        BigDecimal limit = new BigDecimal(value.toString())
        if (limit >= 0 && limit <= 100 && limit.stripTrailingZeros().scale() <= 0) {
            return limit.intValue()
        }
    } catch (Exception ignored) { }
    // Invalid stored preferences must not overflow the cap or break admission.
    // Valid zero still explicitly disables the cap; invalid values use two.
    return 2
}

// The leaves that consume the __reqT0 request-start clock: partial-commit and serial-dispatch
// loops that pause under the budget, the Logs-page reads that observe their background
// fetch under it, and the legacy hub_list_devices page that ends early under it. Only these
// ever see the key; strict-arg leaves must not.
def _budgetAwareTools() {
    return ["hub_call_rule", "hub_clone_native_app",
            "hub_import_native_app", "hub_call_device_command",
            "hub_get_logs", "hub_get_info",
            "hub_report_issue", "hub_get_custom_rule",
            "hub_get_device", "hub_list_devices", "hub_get_device_health",
            "hub_list_rules", "hub_get_rule"] as Set
}

// ==================== MCP 2026-07-28 request-to-request continuation ====================

// Every other call runs in the background -- a read through the snapshot store, a write in a
// detached worker -- while the request waits up to its budget, so no single hub step can outlive
// the relay. These stay in their request: hub_get_info, hub_get_logs and hub_report_issue already
// fetch their hub data in a worker of their own (and the first and last report the request's own
// client and headers), and the others reboot the hub, restart a radio stack, or can recompile this server.
// The bodies below run in closures, whose classes carry their constants: the server class sits at the JVM's constant-pool limit.
def _mrtrInRequestTools() {
    return { wrapped ->
        ["hub_get_info", "hub_get_logs", "hub_report_issue", "hub_reboot", "hub_shutdown", "hub_update_firmware", "hub_update_package",
         "hub_update_app", "hub_set_zwave", "hub_set_zigbee", "hub_call_zwave", "hub_call_zigbee", "hub_call_matter"] as Set
    }.call(null)
}

// Also in its request: an app delete, which can target this server, and every restore but a rule
// snapshot's (an app code restore can target this server, a hub database restore reboots the hub).
private boolean _mrtrRunsInRequest(leaf, leafArgs) {
    return { wrapped ->
        String name = leaf?.toString()
        Map a = leafArgs instanceof Map ? leafArgs as Map : [:]
        if (_mrtrInRequestTools().contains(name)) return true
        if (name == "hub_delete_item") return a.type?.toString() == "app"
        if (name == "hub_restore_backup") {
            return !((a.scope == null || a.scope.toString() == "source") &&
                (a.backupKey?.toString()?.startsWith("rm-rule_") || a.containsKey('sourceFile')))
        }
        return false
    }.call(null) as boolean
}

// A background read. A waitFor runs inline on the request clock, so a budgeted transport ends it
// by the deadline.
private boolean _deviceSnapshotRead(leaf, leafArgs) {
    return getReadOnlyToolNames().contains(leaf?.toString()) && !_mrtrRunsInRequest(leaf, leafArgs) &&
        !(leafArgs instanceof Map && leafArgs.waitFor != null)
}

private boolean _mrtrBackgroundWrite(String leaf, leafArgs) {
    return leafArgs instanceof Map && !_mrtrRunsInRequest(leaf, leafArgs)
}

private def _executeWithDeviceReadContext(tool, Map args, Map context, boolean bpsChecked = false) {
    Map previous = deviceReadContext
    if (context != null) context.outerTool = tool?.toString()
    deviceReadContext = context
    try { return executeTool(tool, args, bpsChecked) }
    finally { deviceReadContext = previous }
}

// A read only continues when the request's transport carries a time budget; without one the
// fetch runs inline and a modern client gets the ordinary single-response shape. A background
// worker has no request to hand a pending fetch back to, so it fetches inline.
def _mrtrReadContinuationActive() {
    return mrtrWorkerSliceStartedAt == null && (_isCloudRequest() ? _relayBudgetMs() : _lanBudgetMs()) > 0L
}

private boolean _isActualWriteCall(outerToolName, leafToolName, args) {
    String outer = outerToolName?.toString()
    String leaf = leafToolName?.toString()
    if (!leaf) return false
    // A gateway call with no selected leaf returns its catalog and mutates nothing.
    if (getGatewayConfig().containsKey(outer) && leaf == outer) return false
    // A leaf the gateway does not hold is refused by the dispatcher and runs nothing.
    if (getGatewayConfig().containsKey(outer) && !getGatewayConfig()[outer].tools?.contains(leaf)) return false

    def leafArgs = (args instanceof Map) ? _mrtrLeafArguments(outer, leaf, args as Map) : null
    def safeArgs = (leafArgs instanceof Map) ? leafArgs : [:]
    // These tools are argument-shaped: annotations classify their normal/default
    // form, while the write cap must classify what this invocation will do.
    if (leaf == "hub_get_metrics") return safeArgs.recordSnapshot == true
    if (leaf == "hub_update_firmware" && safeArgs.statusOnly == true) return false
    if (getReadOnlyToolNames().contains(leaf)) return false
    if (_isDeviceReplaceOptionsOnlyCall(leaf, safeArgs) || _isDeviceSwapReviewCall(leaf, safeArgs) || _isDeviceReadShapedCall(leaf, safeArgs) || _isRuleReadCall(leaf, safeArgs)) return false
    if (leaf == 'hub_set_native_app' && _isNativeAppSchemaOnlyCall(safeArgs)) return false
    if (leaf == "hub_update_package" && safeArgs.dryRun == true) return false
    return true
}

private long _writeLeaseMs() { 3L * 60L * 1000L }
private long _packageDeployRecoveryMs() { 10L * 60L * 1000L }

// Caller holds WRITE_RESERVATION_LOCK for every helper down to
// _writeStateCacheInvalidate. MRTR records (mrtrRequests) live in this class's memory only: no
// tool call needs to survive a code reload or hub restart, and atomicState costs a hub database
// round trip per access. A copy an earlier version persisted is dropped on first load.
// packageDeployInFlight stays durable: it must outlive the self-update it tracks.
private def _writeStateDurableRead(String stateKey) {
    if (stateKey == "mrtrRequests") {
        if (atomicState.mrtrRequests != null) atomicState.remove("mrtrRequests")
        return null
    }
    return atomicState.packageDeployInFlight
}

private void _writeStateDurableWrite(String stateKey, value) {
    if (stateKey != "mrtrRequests") atomicState.packageDeployInFlight = value
}

// Map-shaped keys, snapshotted detached from the durable value the way a fresh
// atomicState read returns one. The returned map is the live snapshot: read it
// freely, but route every mutation through the set helper below.
private Map _writeStateMapLocked(String stateKey) {
    def cached = WRITE_STATE_CACHE[stateKey]
    if (cached instanceof Map) return cached
    def stored = _writeStateDurableRead(stateKey)
    Map loaded = [:]
    if (stored instanceof Map) loaded = _mrtrCopyMap(stored as Map)
    WRITE_STATE_CACHE.put(stateKey, loaded)
    return loaded
}

// Whole-value keys, where a null stored value is meaningful and distinct from
// "not yet snapshotted".
private def _writeStateValueLocked(String stateKey) {
    if (WRITE_STATE_CACHE.containsKey(stateKey)) return WRITE_STATE_CACHE[stateKey]
    def stored = _writeStateDurableRead(stateKey)
    def snapshot = (stored instanceof Map) ? _mrtrCopyMap(stored as Map) : stored
    WRITE_STATE_CACHE.put(stateKey, snapshot)
    return snapshot
}

private void _writeStateSetLocked(String stateKey, value) {
    WRITE_STATE_CACHE.put(stateKey, value)
    _writeStateDurableWrite(stateKey, value)
}

// Drops the cache: packageDeployInFlight reloads from atomicState on next access, and the MRTR
// records, which live only here, are gone. Other coordination statics survive this reset.
private void _writeStateCacheInvalidate() {
    WRITE_STATE_CACHE.clear()
}

// Caller holds WRITE_RESERVATION_LOCK. A package marker is terminal only when
// the durable outcome names that exact request; timestamps and age cannot prove
// that a scheduled worker stopped.
private boolean _packageMarkerHasTerminalEvidenceLocked(marker) {
    if (!(marker instanceof Map) || marker.requestId == null) return false
    def last = atomicState.lastSelfDeploy
    return last instanceof Map && last.requestId != null &&
        last.requestId.toString() == marker.requestId.toString() &&
        last.status != "saving"   // the self save is accepted but still compiling
}

// Caller holds WRITE_RESERVATION_LOCK. A queued or running marker may be
// recovered only after its durable lease expires AND no execution in this
// loaded app class owns it. Removing it here is atomic with admission/capacity:
// a delayed old runIn callback then fails its requestId check before any write.
private boolean _packageSweepMarkerLocked() {
    def marker = _writeStateValueLocked("packageDeployInFlight")
    if (!(marker instanceof Map)) return false
    String requestId = marker.requestId?.toString()
    boolean terminal = _packageMarkerHasTerminalEvidenceLocked(marker)
    boolean structurallyInvalid = !requestId || marker.ref == null || marker.startedAt == null
    long expiresAt = 0L
    if (!structurallyInvalid) {
        expiresAt = marker.expiresAt != null
            ? (marker.expiresAt as Long)
            : ((marker.startedAt as Long) + _packageDeployRecoveryMs())
    }
    boolean expiredAndInactive = !structurallyInvalid && expiresAt <= now() &&
        !_writeExecutionLiveLocked(requestId)
    if (!(terminal || structurallyInvalid || expiredAndInactive)) return false
    _writeStateSetLocked("packageDeployInFlight", null)
    try { atomicState.remove("packageDeployInFlight") } catch (Exception ignored) { }
    return true
}

// TTL sweeps recover what an abandoned execution never released — for the MRTR records
// and write leases in memory (a class reload drops those outright), durably for the package
// record. Until one fires, only the owning execution's terminal/finally path
// clears this ID; elapsed wall time alone can never prove a handler stopped running.
private boolean _writeExecutionLiveLocked(executionId) {
    return executionId != null && LIVE_WRITE_EXECUTIONS.contains(executionId.toString())
}

// Two horizons. Inside the lease TTL every lease counts. Between TTL and a hard
// ceiling of one further TTL, only a JVM-live execution keeps its slot -- a
// genuinely long-running write stays counted. At the hard ceiling eviction is
// unconditional: a hard kill strands its id in LIVE_WRITE_EXECUTIONS looking
// forever "live", and a liveness disjunct with no ceiling would exempt exactly
// the leases this sweep exists to reap -- two strandings at the default cap
// would then refuse every write until recompile. The stranded live-set id is
// dropped with its lease.
private void _writeSweepRequestsLocked() {
    long at = now()
    long graceMs = _writeLeaseMs()
    def expired = WRITE_REQUEST_LEASES.findAll { k, v ->
        if (!(v instanceof Map) || v.expiresAt == null) return true
        long exp = v.expiresAt as Long
        if (exp > at) return false
        return !(_writeExecutionLiveLocked(k) && at < exp + graceMs)
    }.collect { it.key }
    expired.each { k ->
        WRITE_REQUEST_LEASES.remove(k)
        LIVE_WRITE_EXECUTIONS.remove(k?.toString())
    }
}

private List _activeWritesLocked() {
    _packageSweepMarkerLocked()
    long at = now()
    def active = []
    _writeStateMapLocked("mrtrRequests").values().each { rec ->
        if (rec instanceof Map && rec.status == "active" && rec.read != true &&
                (_writeExecutionLiveLocked(rec.claimId) ||
                 (rec.expiresAt != null && (rec.expiresAt as Long) > at))) {
            active << [tool: rec.leafTool, startedAt: rec.startedAt, transport: "mrtr"]
        }
    }
    WRITE_REQUEST_LEASES.each { leaseId, rec ->
        if (rec instanceof Map && (_writeExecutionLiveLocked(leaseId) ||
                (rec.expiresAt != null && (rec.expiresAt as Long) > at))) {
            active << [tool: rec.tool, startedAt: rec.startedAt, transport: rec.transport]
        }
    }
    // hub_update_package deliberately returns before its scheduled worker finishes.
    // Keep that background write in the same global cap until its worker clears
    // the marker, exact terminal evidence exists, or the locked sweep proves its
    // recovery lease expired with no live owner. Age never evicts a live worker.
    def packageMarker = _writeStateValueLocked("packageDeployInFlight")
    if (packageMarker instanceof Map && packageMarker.startedAt != null &&
            !_packageMarkerHasTerminalEvidenceLocked(packageMarker)) {
        long startedAt = packageMarker.startedAt as Long
        active << [tool: "hub_update_package", startedAt: startedAt, transport: "background"]
    }
    return active.sort { a, b -> (a.startedAt ?: 0L) <=> (b.startedAt ?: 0L) }
}

private Map _writeCapacityRefusalLocked() {
    int limit = _maxConcurrentWrites()
    if (limit <= 0) return null
    def active = _activeWritesLocked()
    if (active.size() < limit) return null
    return [
        success: false,
        isError: true,
        status: "too_many_writes_in_flight",
        limit: limit,
        active: active,
        note: "${active.size()} write operation(s) are already active (cap ${limit}, the maxConcurrentWrites setting). Nothing was run; wait for one to finish, then retry."
    ]
}

def _activeWrites() {
    List cleanup = []
    List active
    synchronized (WRITE_RESERVATION_LOCK) {
        cleanup = _mrtrSweepLocked()
        _writeSweepRequestsLocked()
        active = _activeWritesLocked()
    }
    cleanup.each { _mrtrCleanupRecord(it as Map) }
    return active
}

// One compound reservation boundary: sweep expired state, evaluate the global
// cap, and insert the lease while every competing app execution holds the same
// static mutex. Tool execution happens after this method releases the lock.
def _writeReserveRequest(toolName, String transport) {
    List cleanup = []
    Map outcome
    synchronized (WRITE_RESERVATION_LOCK) {
        cleanup = _mrtrSweepLocked()
        _writeSweepRequestsLocked()
        def refusal = _writeCapacityRefusalLocked()
        if (refusal != null) {
            outcome = [accepted: false, refusal: refusal]
        } else {
            String leaseId = "write-${java.util.UUID.randomUUID()}".toString()
            long at = now()
            def rec = [tool: toolName?.toString(), startedAt: at,
                       transport: transport ?: "legacy", expiresAt: at + _writeLeaseMs()]
            WRITE_REQUEST_LEASES.put(leaseId, rec)
            LIVE_WRITE_EXECUTIONS.add(leaseId)
            outcome = [accepted: true, leaseId: leaseId]
        }
    }
    cleanup.each { _mrtrCleanupRecord(it as Map) }
    return outcome
}

private void _writeReleaseRequest(String leaseId) {
    if (leaseId == null) return
    synchronized (WRITE_RESERVATION_LOCK) {
        try {
            WRITE_REQUEST_LEASES.remove(leaseId)
        } finally {
            LIVE_WRITE_EXECUTIONS.remove(leaseId)
        }
    }
}

private Map _mrtrCopyMap(Map value) {
    if (value == null) return [:]
    return new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(value)) as Map
}

private def _mrtrLeafArguments(String outerTool, String leafTool, Map outerArgs) {
    if (outerTool == leafTool) return outerArgs
    def inner = outerArgs.args
    // Match gateway dispatch: omitted/null args are a valid empty argument object.
    if (inner == null) return [:]
    if (inner instanceof Map) return inner
    if (inner instanceof String) {
        try {
            def parsed = new groovy.json.JsonSlurper().parseText(inner.toString())
            if (parsed instanceof Map) return parsed
        } catch (Exception ignored) { }
    }
    return null
}

// The arguments a clone/import continuation keeps: the original call minus this round's
// budget clock and minus the import payload, at both the gateway and the leaf level.
private Map _mrtrCheckpointArguments(Map executionArgs) {
    Map next = _mrtrCopyMap(executionArgs ?: [:])
    ["__reqT0", "jsonContent"].each { next.remove(it) }
    if (next.args instanceof Map) {
        Map leaf = _mrtrCopyMap(next.args as Map)
        ["__reqT0", "jsonContent"].each { leaf.remove(it) }
        next.args = leaf
    }
    return next
}

private Map _mrtrWithLeafArguments(Map rec, Map outerArgs, Map nextLeafArgs) {
    if (rec.outerTool?.toString() == rec.leafTool?.toString()) return nextLeafArgs
    def next = _mrtrCopyMap(outerArgs)
    // This round's budget clock: the gateway would hand a stored one to every later slice.
    next.remove("__reqT0")
    next.args = nextLeafArgs
    return next
}

// Which master gates a call and whether it needs the best-practice key; executeTool and the
// modern write path share it, so a call is gated the same in both protocol eras. The key never
// gates what changes nothing or must not lock the caller out (hub_update_mcp_settings turns the
// gate off).
private Map _callGate(String toolName, args) {
    Map a = (args instanceof Map) ? args as Map : [:]
    boolean readShaped = _isDeviceReplaceOptionsOnlyCall(toolName, a) || _isDeviceSwapReviewCall(toolName, a) || _isDeviceReadShapedCall(toolName, a) || _isRuleReadCall(toolName, a)
    boolean read = readShaped || getReadOnlyToolNames().contains(toolName)
    boolean keyed = !read && !(toolName in ['hub_get_tool_guide', 'hub_update_mcp_settings']) &&
        !(toolName == 'hub_set_native_app' && _isNativeAppSchemaOnlyCall(args)) && !(toolName == 'hub_update_package' && a.dryRun == true)
    return [read: read, readShaped: readShaped, keyed: keyed]
}

private void _requireMaster(String toolName, Map gate) {
    if (gate.read && settings.enableRead == false) {
        throw new IllegalArgumentException("Read tools are disabled. Enable 'Read Tools' in MCP Rule Server app settings to use ${toolName}${gate.readShaped ? ' for this read operation' : ''}.")
    }
    if (!gate.read && settings.enableWrite == false) {
        throw new IllegalArgumentException("Write tools are disabled. Enable 'Write Tools' in MCP Rule Server app settings to use ${toolName}.")
    }
}

// checkKey=false on continuations: their stored args carry the initial call's key, which may
// have rotated since; the initial call already passed the gate.
private void _mrtrValidateAccess(outerToolName, leafToolName, Map outerArgs, boolean checkKey = true) {
    String outer = outerToolName?.toString()
    String leaf = leafToolName?.toString()
    // Before the gates, whose refusals would send the caller after a tool that is not there.
    _requireKnownTool(leaf)
    def leafArgs = _mrtrLeafArguments(outer, leaf, outerArgs)
    Map gate = _callGate(leaf, leafArgs)
    _requireMaster(leaf, gate)
    if ((settings.disabled_gateways ?: []).contains(outer)) {
        throw new IllegalArgumentException("${outer} is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.")
    }
    if (getEffectiveDisabledTools().contains(leaf)) {
        throw new IllegalArgumentException("${leaf} is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.")
    }
    // Before anything is reserved: a detached write runs in a worker execution, where the
    // executeTool gate alone would see no caller until runMrtrSlice restores it.
    String clientDenial = _clientToolDenial(leaf, leafArgs)
    if (clientDenial != null) throw new IllegalArgumentException(clientDenial)
    // The clone and import slices never reach executeTool, so its argument check runs here too.
    if (outer != leaf) _rejectUnknownArgs(outer, outerArgs)
    _rejectUnknownArgs(leaf, leafArgs)
    if (checkKey && gate.keyed && settings.enableMandatoryBPS != false) {
        String bpsSection = _bpsSectionForTool(leaf)
        def bpsKey = hubBpsKeyFromArgs(leafArgs)
        if (!hubBpsKeyAccepted(bpsSection, bpsKey)) {
            throw new IllegalArgumentException(_bpsBlockMessage(bpsSection, bpsKey))
        }
    }
    if (checkKey && leaf in ["hub_set_rule"]) {
        requireDestructiveConfirm(leafArgs?.confirm)
    }
}

// Hubitat allowlists java.security.MessageDigest. Hash the complete canonical
// client argument object before storing it: this binds large import JSON exactly
// without duplicating that payload in the record.
private Map _mrtrBinding(outerToolName, leafToolName, Map args) {
    String canonical = groovy.json.JsonOutput.toJson(_mrtrCanonicalArgs(args))
    // client keeps one client's requestState from continuing or rejoining another's operation.
    return [
        outerTool: outerToolName?.toString(),
        leafTool: leafToolName?.toString(),
        argDigest: _mrtrSha256(canonical),
        client: callerClient?.id?.toString()
    ]
}

private String _mrtrSha256(String value) {
    def digester = java.security.MessageDigest.getInstance("SHA-256")
    def digest = digester.digest(value.getBytes("UTF-8"))
    String digits = "0123456789abcdef"
    StringBuilder hex = new StringBuilder(digest.length * 2)
    for (def one : digest) {
        int v = (one as Integer) & 0xff
        hex.append(digits.charAt(v >>> 4))
        hex.append(digits.charAt(v & 0x0f))
    }
    return hex.toString()
}

private def _mrtrCanonicalArgs(value) {
    if (value instanceof Map) {
        def canonical = [:]
        value.entrySet().toList().sort { a, b -> a.key.toString() <=> b.key.toString() }.each { entry ->
            String key = entry.key.toString()
            canonical.put(key, _mrtrCanonicalArgs(entry.value))
        }
        return canonical
    }
    if (value instanceof List) return value.collect { _mrtrCanonicalArgs(it) }
    return value
}

private boolean _mrtrBindingMatches(Map rec, Map binding) {
    return rec.outerTool?.toString() == binding.outerTool?.toString() &&
        rec.leafTool?.toString() == binding.leafTool?.toString() &&
        rec.argDigest?.toString() == binding.argDigest?.toString() &&
        rec.client?.toString() == binding.client?.toString()
}

def _mrtrActiveTtlMs() { _writeLeaseMs() }
def _mrtrTerminalTtlMs() { 10L * 60L * 1000L }
// A read terminal only needs to survive a lost final HTTP response, not the ten-minute write
// TTL: its record holds a replay marker rather than a payload, and the replay re-reads the
// cached snapshot, so the record is kept exactly as long as that snapshot can be (30 s). A
// later replay gets "expired requestState" and starts a fresh call instead of a refetch.
def _mrtrReadTerminalTtlMs() { _logsJsonSnapshotTtlMs() }
def _mrtrMaxRecords() { 16 }
def _mrtrMaxContinuationSlices() { 8 }

// The official SDK's state-only retry delay caps at 250 ms, so a response-only
// contention loop could spend all ten rounds before an ordinary slow slice
// finishes. Wait within this HTTP leg instead. Synchronous slices preserve at
// least half of a configured transport budget for reclaimed leaf work; detached
// native writes need only enough headroom to render the observed worker state.
// Live cloud proof put a 6s worker wait at 9.057s end-to-end and a second
// standards-identical client crossed the relay ceiling. Keep 2s of the known
// relay budget plus a lower absolute cap for dispatch/rendering jitter. At the 6000 ms default
// that is 3000 ms synchronous and 4000 ms detached. Cloud caps are reached at
// budgets of 8000 ms synchronous and 6500 ms detached; LAN thresholds differ.
def _mrtrContentionWaitMs(boolean detached = false) {
    boolean cloud = _isCloudRequest()
    long cap = cloud ? (detached ? 4500L : 4000L) : 6000L
    long budget = cloud ? _relayBudgetMs() : _lanBudgetMs()
    if (budget <= 0L) return cap
    if (detached) {
        long headroom = cloud ? 2000L : 1500L
        return Math.max(1L, Math.min(cap, budget - headroom))
    }
    return Math.max(1L, Math.min(cap, (budget / 2L) as Long))
}

// A scheduling request also pays claim, scheduler, cloud transit, and render
// costs. Use a lower cloud cap than the ordinary contention observer to leave
// room for that overhead while still observing fast-worker completion.
def _mrtrScheduleObserveWaitMs() {
    if (!_isCloudRequest()) return _mrtrContentionWaitMs(true)
    long cap = 3500L
    long budget = _relayBudgetMs()
    if (budget <= 0L) return cap
    long headroom = 2000L
    return Math.max(1L, Math.min(cap, budget - headroom))
}

// A record whose requestState was never handed out (transient) is removed by the sweeps every
// reservation and claim runs; one a client holds also gets the expiry cleanup job.
private void _mrtrPutLocked(String stateId, Map rec) {
    _writeStateMapLocked("mrtrRequests").put(stateId, rec)
    if (rec.transient != true) _mrtrScheduleCleanupLocked((rec.expiresAt ?: now()) as Long)
}

private Map _mrtrCleanupScheduleLocked() {
    String appKey = _stateOwnerKey()
    Map hint = MRTR_CLEANUP_SCHEDULES.get(appKey) as Map
    if (hint == null) {
        hint = [:]
        MRTR_CLEANUP_SCHEDULES.put(appKey, hint)
    }
    return hint
}

private void _mrtrPublishCleanupCheckLocked(Map hint) {
    long nextCheck = 0L
    if (hint.retryAt != null) nextCheck = hint.retryAt as Long
    else if (hint.dueAt != null) nextCheck = (hint.dueAt as Long) + 60000L
    else if (hint.checked == true) nextCheck = Long.MAX_VALUE
    String appKey = _stateOwnerKey()
    if (MRTR_CLEANUP_CHECK_AT.get(appKey) != nextCheck) {
        MRTR_CLEANUP_CHECK_AT = MRTR_CLEANUP_CHECK_AT + [(appKey): nextCheck]
    }
}

// Expired live owners need no polling: their release path rearms cleanup. A
// platform-killed owner that skips finally stays protected until class reload.
private void _mrtrReleaseExecutionLocked(executionId) {
    if (executionId == null || !LIVE_WRITE_EXECUTIONS.remove(executionId.toString())) return
    if (_mrtrCleanupScheduleLocked().waitingOnLive == true) {
        _mrtrScheduleCleanupLocked(now() + 1000L)
    }
}

// Scheduling errors must not turn an already-stored result into a failed write.
// A request can retry after backoff; successful scheduling needs no further traffic.
private void _mrtrScheduleCleanupLocked(long expiry) {
    Map hint = _mrtrCleanupScheduleLocked()
    long at = now()
    if (((hint.retryAt ?: 0L) as Long) > at) return
    long target = Math.max(at + 1000L, expiry)
    int seconds = Math.max(1L, (target - at + 999L).intdiv(1000L)) as Integer
    long dueAt = at + seconds * 1000L
    // Compare actual callback deadlines, including the scheduler's whole-second rounding.
    if (hint.dueAt != null && (hint.dueAt as Long) <= dueAt) return
    try {
        runIn(seconds, "runMrtrCleanup", [overwrite: true])
        hint.dueAt = dueAt
        hint.remove("retryAt")
    } catch (Exception scheduleErr) {
        hint.retryAt = at + 60000L
        _cleanupError("mrtr", "Expiry cleanup scheduling deferred for 60 seconds: ${_cleanupFailureDetail(scheduleErr)}")
    } finally {
        _mrtrPublishCleanupCheckLocked(hint)
    }
}

// Scan only on cold bootstrap, scheduled cleanup, or a bounded recovery attempt.
private void _mrtrScheduleNextCleanupLocked() {
    Map hint = _mrtrCleanupScheduleLocked()
    // Records no client holds are removed by the sweeps reservations and claims run; only held ones need the job.
    Map records = _writeStateMapLocked("mrtrRequests").findAll { k, v -> v?.transient != true }
    hint.checked = true
    hint.remove("waitingOnLive")
    if (records.isEmpty()) {
        hint.remove("retryAt")
        _mrtrPublishCleanupCheckLocked(hint)
        return
    }
    long at = now()
    long earliest = Long.MAX_VALUE
    records.each { id, rec ->
        long expiry = rec instanceof Map ? ((rec.expiresAt ?: at) as Long) : at
        if (expiry <= at && rec instanceof Map && rec.status == "active" && _writeExecutionLiveLocked(rec.claimId)) {
            hint.waitingOnLive = true
            return
        }
        earliest = Math.min(earliest, expiry)
    }
    if (earliest != Long.MAX_VALUE) _mrtrScheduleCleanupLocked(earliest)
    _mrtrPublishCleanupCheckLocked(hint)
}

def _mrtrEnsureCleanupScheduled(boolean reset = false) {
    String appKey = _stateOwnerKey()
    def nextCheck = MRTR_CLEANUP_CHECK_AT.get(appKey)
    if (!reset && nextCheck != null && (nextCheck as Long) > now()) return
    synchronized (WRITE_RESERVATION_LOCK) {
        Map hint = _mrtrCleanupScheduleLocked()
        if (reset) hint.clear() // initialize() has just unscheduled this app's jobs.
        long at = now()
        if (((hint.retryAt ?: 0L) as Long) > at) return
        if (hint.retryAt == null && hint.dueAt != null && (hint.dueAt as Long) + 60000L > at) return
        if (hint.checked == true && hint.dueAt == null && hint.retryAt == null) return
        hint.remove("dueAt")
        try {
            _mrtrScheduleNextCleanupLocked()
        } catch (Exception loadErr) {
            hint.retryAt = at + 60000L
            _cleanupError("mrtr", "Expiry cleanup bootstrap deferred for 60 seconds: ${_cleanupFailureDetail(loadErr)}")
        } finally {
            _mrtrPublishCleanupCheckLocked(hint)
        }
    }
}

def runMrtrCleanup() { _loadGuardTimed { _runMrtrCleanupBody() } }

def _runMrtrCleanupBody() {
    List cleanup = []
    synchronized (WRITE_RESERVATION_LOCK) {
        Map hint = _mrtrCleanupScheduleLocked()
        hint.remove("dueAt")
        // An older accepted job can fire after its replacement was rejected. It must
        // rearm survivors even while ordinary requests are backing off that rejection.
        hint.remove("retryAt")
        boolean swept = false
        try {
            cleanup = _mrtrSweepLocked()
            swept = true
        } catch (Exception sweepErr) {
            // Required eviction failures remain errors on reservation/replay paths.
            // Background work has no caller to fail, so preserve records and retry.
            _mrtrScheduleCleanupLocked(now() + 60000L)
            _cleanupError("mrtr", "Expiry sweep failed; retrying in 60 seconds: ${_cleanupFailureDetail(sweepErr)}")
        }
        if (swept) {
            try {
                _mrtrScheduleNextCleanupLocked()
            } catch (Exception rescheduleErr) {
                _mrtrScheduleCleanupLocked(now() + 60000L)
                _cleanupError("mrtr", "Expiry cleanup rescheduling deferred for 60 seconds: ${_cleanupFailureDetail(rescheduleErr)}")
            }
        }
        _mrtrPublishCleanupCheckLocked(hint)
    }
    cleanup.each { Map expired ->
        // Only an active record reaches here, and only when nothing was executing it: the
        // client never continued and the server's own continuation did not run it either.
        if (expired.nextArguments instanceof Map || expired.checkpoint instanceof Map) {
            int committed = ((expired.rounds ?: 0) as Integer)
            mcpLog("warn", "mrtr", "${expired.leafTool}: requestState ${expired.stateId ?: '?'} expired without being resumed; " +
                "${committed} slice(s) had committed and the remaining work did not run. Inspect the target before repeating.")
        }
        _mrtrCleanupRecord(expired)
    }
}

private void _mrtrSetLocked(Map records) {
    WRITE_STATE_CACHE.put("mrtrRequests", records)
}

// Bound the class-live evidence to the same cardinality as the records. Prefer evidence whose
// record still exists; evicted terminal records have already lost their replay window.
// Caller holds WRITE_RESERVATION_LOCK.
private void _mrtrSweepTerminalEvidenceLocked() {
    long at = now()
    MRTR_TERMINAL_EVIDENCE.entrySet().findAll { entry ->
        !(entry.value instanceof Map) || entry.value.expiresAt == null ||
            (entry.value.expiresAt as Long) <= at
    }.collect { it.key }.each { MRTR_TERMINAL_EVIDENCE.remove(it) }
    if (MRTR_TERMINAL_EVIDENCE.size() <= _mrtrMaxRecords()) return
    def recordIds = _writeStateMapLocked("mrtrRequests").keySet() as Set
    def removable = MRTR_TERMINAL_EVIDENCE.entrySet().findAll {
        !recordIds.contains(it.key)
    }.sort { a, b ->
        long av = (a.value?.expiresAt ?: 0L) as Long
        long bv = (b.value?.expiresAt ?: 0L) as Long
        av <=> bv
    }
    int removeCount = MRTR_TERMINAL_EVIDENCE.size() - _mrtrMaxRecords()
    removable.take(Math.min(removeCount, removable.size())).each {
        MRTR_TERMINAL_EVIDENCE.remove(it.key)
    }
}

// MRTR_WORK_ITEMS hands a claimed slice's arguments to its scheduled worker, and was
// the one MRTR structure with no sweep: an item whose runMrtrSlice never fired -- the
// scheduler dropped the job -- retains a full copy of the call arguments (driver source,
// a whole patch list) for the life of the class. Sweep by the OWNING CLAIM's fate rather
// than a private TTL: the item feeds exactly one claim, so it is garbage the moment its
// record is gone, no longer active, or has moved on to a later claim. An age ceiling could
// not see that last case. Runs AFTER the record loop so it reads the post-sweep record map.
// No size cap is needed -- items are 1:1 with claims, which _mrtrMaxRecords already bounds.
private void _mrtrSweepWorkItemsLocked() {
    if (MRTR_WORK_ITEMS.isEmpty()) return
    def stored = _writeStateMapLocked("mrtrRequests")
    def dead = MRTR_WORK_ITEMS.findAll { k, v ->
        if (!(v instanceof Map)) return true
        // An executing worker owns its item; never reap under it, or the slice loses the
        // arguments it is mid-way through applying.
        if (v.started == true && _writeExecutionLiveLocked(k)) return false
        def rec = stored.get(v.stateId?.toString())
        if (!(rec instanceof Map) || rec.status != "active") return true
        // Match on claim IDENTITY, not just the record: the item exists to feed ONE claim, so
        // once the record has moved on to a later claim this item is garbage no matter how
        // young it looks. An age ceiling can't see that -- it would hold a full copy of the
        // call arguments for the whole window on every superseded claim.
        return rec.claimId?.toString() != k?.toString()
    }.collect { it.key }
    dead.each { MRTR_WORK_ITEMS.remove(it) }
}

// Returns expired active records whose external helper resources must be
// cleaned after the mutex is released. Only terminal/abandoned records may be
// trimmed for storage pressure; live requestState records are never evicted.
private List _mrtrSweepLocked() {
    _mrtrSweepTerminalEvidenceLocked()
    def stored = _writeStateMapLocked("mrtrRequests")
    long at = now()
    // Cooperative checkpoints renew expiry, but an individual wizard/driver operation can
    // overrun the worker target. Age alone cannot distinguish that live write from a killed
    // worker. Expiring it would lose its terminal result and admit an overlapping write.
    def kept = [:]
    def cleanup = []
    stored.each { k, v ->
        boolean executing = v instanceof Map && v.status == "active" &&
            _writeExecutionLiveLocked(v.claimId)
        if (v instanceof Map && (executing ||
                (v.expiresAt != null && (v.expiresAt as Long) > at))) {
            kept.put(k, v)
        } else if (v instanceof Map && v.status == "active") {
            cleanup << (([:] + (v as Map)) + [stateId: k?.toString()])
        }
    }
    // Reads and writes are capped as separate pools here too, so read traffic can never
    // push a write's replayable terminal out and a write backlog never evicts a read.
    [true, false].each { boolean readClass ->
        int cap = readClass ? _mrtrMaxReadRecords() : _mrtrMaxRecords()
        def sameClass = kept.entrySet().findAll { (it.value?.read == true) == readClass }
        if (sameClass.size() <= cap) return
        def removable = sameClass.findAll { it.value?.status != "active" }.sort { a, b ->
            long av = (a.value?.updatedAt ?: a.value?.startedAt ?: 0L) as Long
            long bv = (b.value?.updatedAt ?: b.value?.startedAt ?: 0L) as Long
            av <=> bv
        }
        removable.take(Math.min(removable.size(), sameClass.size() - cap)).each { kept.remove(it.key) }
    }
    if (kept.size() != stored.size()) {
        _mrtrSetLocked(kept)
    }
    _mrtrSweepWorkItemsLocked()
    return cleanup
}

private Map _mrtrFindActiveLocked(leafTool, Map binding) {
    def stored = _writeStateMapLocked("mrtrRequests")
    long at = now()
    for (def entry : stored.entrySet()) {
        def rec = entry.value
        if (rec instanceof Map && rec.status == "active" &&
                (_writeExecutionLiveLocked(rec.claimId) ||
                 (rec.expiresAt != null && (rec.expiresAt as Long) > at)) &&
                rec.leafTool?.toString() == leafTool?.toString()
                && _mrtrBindingMatches(rec as Map, binding)) {
            return [stateId: entry.key?.toString(), startedAt: rec.startedAt]
        }
    }
    return null
}

// Reads and writes each have their own share of the retained-record pool, so a burst of read
// continuations (several agents polling jobs) can never refuse a write with
// request_state_capacity, and a backlog of write terminals never blocks a read.
def _mrtrMaxReadRecords() { 8 }

private boolean _mrtrMakeRoomLocked(boolean readLeaf = false) {
    def stored = _writeStateMapLocked("mrtrRequests")
    int cap = readLeaf ? _mrtrMaxReadRecords() : _mrtrMaxRecords()
    def sameClass = stored.entrySet().findAll { (it.value?.read == true) == readLeaf }
    if (sameClass.size() < cap) return true
    def removable = sameClass.findAll { it.value?.status != "active" }.sort { a, b ->
        long av = (a.value?.updatedAt ?: a.value?.startedAt ?: 0L) as Long
        long bv = (b.value?.updatedAt ?: b.value?.startedAt ?: 0L) as Long
        av <=> bv
    }
    if (removable.isEmpty()) return false
    def kept = [:]
    kept.putAll(stored)
    int removeCount = Math.max(1, sameClass.size() - cap + 1)
    removable.take(Math.min(removeCount, removable.size())).each { kept.remove(it.key) }
    _mrtrSetLocked(kept)
    return kept.count { k, v -> (v?.read == true) == readLeaf } < cap
}

// Duplicate detection, global write capacity, storage capacity, and record
// creation are one transaction under the static app-wide mutex.
// read: the call reads (it holds no write slot); background: a write runs in a detached worker.
def _mrtrReserve(outerTool, leafTool, Map binding, boolean readLeaf, String readSnapshotId = null, boolean background = false, Map audit = null) {
    List cleanup = []
    Map outcome
    synchronized (WRITE_RESERVATION_LOCK) {
        cleanup = _mrtrSweepLocked()
        _writeSweepRequestsLocked()
        // Device state can change outside MCP; independent reads must never join an older snapshot.
        def duplicate = readSnapshotId ? null : _mrtrFindActiveLocked(leafTool, binding)
        if (duplicate != null) {
            // A relay can drop the first request's response after this state was
            // reserved and the write started. Coalesce an exact binding replay onto that
            // record; capacity and worker ownership remain unchanged, so this cannot
            // schedule or execute the write twice.
            outcome = [accepted: true, stateId: duplicate.stateId, rejoined: true]
        } else {
            def capacityRefusal = readLeaf ? null : _writeCapacityRefusalLocked()
            if (capacityRefusal != null) {
                outcome = [accepted: false, refusal: capacityRefusal]
            } else if (!_mrtrMakeRoomLocked(readLeaf)) {
                int limit = readLeaf ? _mrtrMaxReadRecords() : _mrtrMaxRecords()
                outcome = [accepted: false, refusal: [
                    success: false, isError: true, status: "request_state_capacity",
                    limit: limit,
                    note: "All ${limit} retained ${readLeaf ? 'read' : 'write'} requestState records are active. Nothing was run; finish or let an existing operation expire before starting another."
                ]]
            } else {
                String stateId = "mrtr-${java.util.UUID.randomUUID()}".toString()
                long at = now()
                def rec = [
                    schemaVersion: 1, status: "active",
                    outerTool: outerTool?.toString(), leafTool: leafTool?.toString(),
                    argDigest: binding.argDigest,
                    startedAt: at, updatedAt: at, expiresAt: at + _mrtrActiveTtlMs(),
                    client: binding.client, clientLabel: callerClient?.label,
                    rounds: 0, generation: 0, transient: true
                ]
                if (readLeaf) rec.read = true
                if (background) rec.background = true
                if (readSnapshotId) rec.readSnapshotId = readSnapshotId
                if (audit != null) rec.audit = audit
                _mrtrPutLocked(stateId, rec)
                outcome = [accepted: true, stateId: stateId]
            }
        }
    }
    cleanup.each { _mrtrCleanupRecord(it as Map) }
    return outcome
}

// Atomically claims the exact stored generation before any leaf is invoked.
// A lost execution is never stolen: its record expires instead of risking a
// repeat of a slice that may already have committed on the hub.
def _mrtrClaim(String stateId, outerTool, leafTool, Map binding) {
    if (!(stateId ==~ /^mrtr-[A-Za-z0-9-]{20,80}$/)) {
        throw new IllegalArgumentException("Invalid or expired requestState")
    }
    List cleanup = []
    Map outcome
    String validationError = null
    synchronized (WRITE_RESERVATION_LOCK) {
        cleanup = _mrtrSweepLocked()
        def stored = _writeStateMapLocked("mrtrRequests")
        def rec = (stored.get(stateId) instanceof Map) ? ([:] + (stored.get(stateId) as Map)) : null
        boolean executing = rec != null && _writeExecutionLiveLocked(rec.claimId)
        if (rec == null || (!executing &&
                (rec.expiresAt == null || (rec.expiresAt as Long) <= now()))) {
            outcome = null
        } else if (!_mrtrBindingMatches(rec, binding)
                || rec.outerTool?.toString() != outerTool?.toString()
                || rec.leafTool?.toString() != leafTool?.toString()) {
            validationError = "requestState does not match this tool and its original arguments"
        } else if (rec.status == "terminal") {
            outcome = [outcome: "terminal", record: rec]
        } else if (rec.status != "active") {
            outcome = null
        } else {
            int generation = (rec.generation ?: 0) as Integer
            if (rec.claimId != null && rec.claimedGeneration == generation) {
                outcome = [outcome: "in_progress", record: rec, generation: generation]
            } else {
                String claimId = "claim-${java.util.UUID.randomUUID()}".toString()
                rec.claimId = claimId
                rec.claimedGeneration = generation
                rec.claimedAt = now()
                rec.updatedAt = rec.claimedAt
                rec.expiresAt = rec.claimedAt + _mrtrActiveTtlMs()
                _mrtrPutLocked(stateId, rec)
                LIVE_WRITE_EXECUTIONS.add(claimId)
                outcome = [outcome: "claimed", record: rec,
                           claimId: claimId, generation: generation]
            }
        }
    }
    cleanup.each { _mrtrCleanupRecord(it as Map) }
    if (validationError != null) throw new IllegalArgumentException(validationError)
    if (outcome == null) throw new IllegalArgumentException("Invalid or expired requestState")
    return outcome
}

private Map _mrtrClaimWithWait(String stateId, outerTool, leafTool, Map binding,
                               long requestStartedAt, boolean detached = false) {
    Map claim = _mrtrClaim(stateId, outerTool, leafTool, binding)
    if (claim.outcome != "in_progress") return claim

    long deadline = requestStartedAt + _mrtrContentionWaitMs(detached)
    long remainingBudget = Math.max(0L, deadline - now())
    while (claim.outcome == "in_progress") {
        long remaining = Math.min(remainingBudget, Math.max(0L, deadline - now()))
        if (remaining <= 0L) break
        long sleepMs = Math.min(WORKER_POLL_MS, remaining)
        try {
            pauseExecution(sleepMs as Long)
        } catch (Exception waitErr) {
            mcpLog("debug", "mrtr", "Contention wait interrupted: ${waitErr.message}")
            break
        }
        remainingBudget -= sleepMs
        claim = _mrtrClaim(stateId, outerTool, leafTool, binding)
    }
    return claim
}

// Observe only the generation this request scheduled. Advancement is left for
// the next requestState leg so this wait can never claim or start another slice.
private Map _mrtrObserveScheduled(String stateId, Map claim, long requestStartedAt) {
    String claimId = claim?.claimId?.toString()
    Integer generation = claim?.generation as Integer
    long deadline = requestStartedAt + _mrtrScheduleObserveWaitMs()
    Map observed = [outcome: "in_progress"]
    long remainingBudget = Math.max(0L, deadline - now())
    while (true) {
        synchronized (WRITE_RESERVATION_LOCK) {
            def stored = _writeStateMapLocked("mrtrRequests")
            def rec = (stored.get(stateId) instanceof Map) ? ([:] + (stored.get(stateId) as Map)) : null
            def evidence = MRTR_TERMINAL_EVIDENCE[stateId]
            boolean exactTerminal = evidence instanceof Map &&
                evidence.claimId?.toString() == claimId &&
                evidence.generation == generation &&
                evidence.record instanceof Map && evidence.record.status == "terminal"
            boolean exactInProgress = rec?.status == "active" &&
                rec.claimId?.toString() == claimId &&
                rec.claimedGeneration == generation &&
                (rec.generation ?: 0) == generation
            if (exactTerminal) {
                observed = [outcome: "terminal", record: [:] + (evidence.record as Map)]
            } else if (exactInProgress) {
                observed = [outcome: "in_progress", record: rec]
            } else {
                observed = [outcome: "advanced", record: rec]
            }
        }
        if (observed.outcome != "in_progress") return observed
        long remaining = Math.min(remainingBudget, Math.max(0L, deadline - now()))
        if (remaining <= 0L) return observed
        long sleepMs = Math.min(WORKER_POLL_MS, remaining)
        try {
            pauseExecution(sleepMs as Long)
            remainingBudget -= sleepMs
        } catch (Exception waitErr) {
            mcpLog("debug", "mrtr", "Scheduled worker observation interrupted: ${waitErr.message}")
            return observed
        }
    }
}

private Map _mrtrContinuation(String leafTool, Map executionArgs, result, Map rec) {
    if (!(result instanceof Map)) return null
    if (result.__mrtrContinue instanceof Map) {
        return [kind: result.__mrtrContinue.kind,
                checkpoint: result.__mrtrContinue.checkpoint,
                // Every phase after the first reads only the checkpoint, so the stored
                // arguments exist to let the server run the next phase itself when no
                // client request does. The (potentially very large) import JSON is
                // dropped: it is consumed by the first phase and never read again.
                nextArguments: _mrtrCheckpointArguments(executionArgs)]
    }
    def leafArgs = _mrtrLeafArguments(rec.outerTool?.toString(), rec.leafTool?.toString(), executionArgs)
    if (!(leafArgs instanceof Map)) return null
    def nextLeaf = _mrtrCopyMap(leafArgs as Map)
    // Never persist this round's budget clock: the gateway's __reqT0 injection is
    // present-value-preserving, so a stale stamp here would make every later round
    // evaluate round 1's exhausted budget and pause after minimal progress.
    nextLeaf.remove("__reqT0")
    String kind = null

    if (leafTool == "hub_call_rule" && result.remainingRuleIds instanceof List
            && !result.remainingRuleIds.isEmpty()) {
        // Un-reached rules go first, so a failed rule that eats a slice's budget again cannot starve them; when every
        // rule keeps failing, the continuation's slice cap ends the batch. A failed toggle is retried because a
        // repeat no-ops a rule already in the target state; a failed run is not, because it may have run.
        def retryIds = []
        retryIds.addAll(result.remainingRuleIds)
        if (result.failedRuleIds instanceof List && leafArgs.action != "actions") retryIds.addAll(result.failedRuleIds)
        nextLeaf.ruleId = retryIds.unique()
        kind = "call_rule"
    } else if (leafTool == "hub_call_device_command" && result.remainingCommands instanceof List
            && !result.remainingCommands.isEmpty()) {
        // The entries already attempted were sent; only the untried tail runs again.
        nextLeaf.commands = result.remainingCommands
        kind = "device_commands"
    } else if (leafTool == "hub_create_driver" && result.status == "in_progress" &&
            result.installsRemaining instanceof List && !result.installsRemaining.isEmpty()) {
        nextLeaf.installs = result.installsRemaining
        kind = "driver_installs"
    } else if (leafTool == "hub_update_driver" && result.status == "in_progress" &&
            result.updatesRemaining instanceof List && !result.updatesRemaining.isEmpty()) {
        nextLeaf.updates = result.updatesRemaining
        kind = "driver_updates"
    } else if (rec.read == true && result.status == "in_progress") {
        // The background fetch is still running; the next leg re-runs the identical read.
        kind = "slow_read"
    }
    if (kind == null) return null
    return [kind: kind, nextArguments: _mrtrWithLeafArguments(rec, executionArgs, nextLeaf)]
}

private Map _mrtrOwnedRecordLocked(String stateId, Map claim) {
    def stored = _writeStateMapLocked("mrtrRequests")
    def rec = (stored.get(stateId) instanceof Map) ? ([:] + (stored.get(stateId) as Map)) : null
    if (rec == null || rec.status != "active") return null
    if (rec.claimId?.toString() != claim?.claimId?.toString()) return null
    if (rec.claimedGeneration != claim?.generation) return null
    if ((rec.generation ?: 0) != claim?.generation) return null
    return rec
}

private Map _mrtrRecordSlice(String stateId, Map originalRec, Map claim, Map result, Map continuation) {
    Map rec
    synchronized (WRITE_RESERVATION_LOCK) {
        rec = _mrtrOwnedRecordLocked(stateId, claim)
        if (rec == null) {
            _mrtrReleaseExecutionLocked(claim?.claimId)
            return null
        }
        try {
            def aggregate = (rec.aggregate instanceof Map) ? ([:] + rec.aggregate) : [:]
            String kind = continuation.kind?.toString()
            _mrtrMergeAggregate(aggregate, kind, result)
            rec.aggregate = aggregate
            if (continuation.nextArguments instanceof Map) rec.nextArguments = continuation.nextArguments
            else rec.remove("nextArguments")
            if (continuation.checkpoint instanceof Map) rec.checkpoint = continuation.checkpoint
            rec.rounds = ((rec.rounds ?: 0) as Integer) + 1
            rec.generation = ((rec.generation ?: 0) as Integer) + 1
            rec.remove("claimId")
            rec.remove("claimedGeneration")
            rec.remove("claimedAt")
            rec.updatedAt = now()
            rec.expiresAt = rec.updatedAt + _mrtrActiveTtlMs()
            _mrtrPutLocked(stateId, rec)
        } finally {
            _mrtrReleaseExecutionLocked(claim?.claimId)
        }
    }
    return rec
}

private Map _mrtrCommitSlice(String stateId, Map rec, Map claim, Map executionArgs, result) {
    String leaf = rec.leafTool?.toString()
    if (result == null) {
        result = [isError: true, error: "Tool ${leaf} returned no result", tool: leaf]
    }
    def continuation = _mrtrContinuation(leaf, executionArgs, result, rec)
    if (continuation instanceof Map) {
        // Bound committed owner slices, not client retries: contention and worker
        // coordination also return input_required without incrementing rec.rounds.
        // This cap cannot guarantee completion within a client's retry limit.
        if (((rec.rounds ?: 0) as Integer) >= (_mrtrMaxContinuationSlices() - 1)) {
            if (continuation.kind?.toString() == "slow_read") {
                // The observer cannot cancel its background work, including an optional
                // health-check LED blink. A terminal timeout must not encourage duplicate probes.
                def readCapped = [
                    success: false, isError: true, status: "slow_read_timeout", tool: leaf,
                    error: "The ${leaf} read did not finish within ${_mrtrMaxContinuationSlices()} continuation slices.",
                    note: leaf == "hub_get_device_health" ?
                        "The health check may still be running, including any requested identify LED blink. Do not automatically retry: that starts another health check. This requestState only replays this timeout. Wait for the hub's probes to settle before deciding whether to run fewer probes." :
                        rec.readSnapshotId ?
                        "No hub state was changed. The background read may still be running. Start a fresh call with a smaller selection; if this repeats, inspect hub performance." :
                        "No hub state was changed. The log fetch is still running and its result is cached once it lands; repeat the identical call. If this repeats, inspect the hub's Logs page for a slow or failing fetch.",
                    mrtr: [continued: true, rounds: ((rec.rounds ?: 0) as Integer) + 1, startedAt: rec.startedAt]
                ]
                boolean readCappedStored = _mrtrStoreTerminal(stateId, rec, claim, readCapped, true)
                _mrtrNoteIfUnstorable(readCapped, readCappedStored)
                return [outcome: "terminal", result: readCapped, isError: true]
            }
            def capped = [
                success: false, isError: true, status: "continuation_limit",
                tool: leaf,
                error: "The operation did not finish within ${_mrtrMaxContinuationSlices()} owner continuation slices.",
                note: "The completed slices remain committed. Inspect the current hub state before deciding whether to submit a smaller follow-up operation."
            ]
            // Hand back the per-item ledger the record is already holding. Telling a caller to
            // inspect hub state by hand while discarding the outcomes we know is the worst
            // answer on the one path where the batch was large enough to hit the cap.
            def cappedAgg = (rec.aggregate instanceof Map) ? rec.aggregate as Map : [:]
            if (cappedAgg.kind?.toString() == "call_rule") {
                def cappedBank = _mrtrBankRuleResults(cappedAgg, result)
                def banked = cappedBank.results
                capped.results = banked
                capped.ruleIds = cappedBank.ruleIds
                def cappedFailed = banked.findAll { it instanceof Map && it.success != true }
                if (!cappedFailed.isEmpty()) {
                    capped.failedRuleIds = (cappedFailed*.ruleId - [null]).unique()
                }
                // Reaching this branch REQUIRES a non-empty remainingRuleIds, and failed is a
                // different set from not-yet-reached -- so name the un-actioned ids rather than
                // making the caller diff them out of hub state.
                // A failed rule re-queued behind the un-reached ones can be left over again: it was reached in an
                // earlier slice, so it stays in failedRuleIds and out of the never-reached list.
                if (result instanceof Map && result.remainingRuleIds instanceof List
                        && !(result.remainingRuleIds as List).isEmpty()) {
                    Set reached = banked.collect { it instanceof Map ? it.ruleId?.toString() : null } as Set
                    def unreached = (result.remainingRuleIds as List).findAll { !(it?.toString() in reached) }
                    if (unreached) capped.remainingRuleIds = unreached
                }
                // partial means some rules were actioned and some were not. Keying it on
                // "anything banked" would be structurally always true here -- reaching the cap
                // requires a pause, which requires a banked row -- and would report an
                // all-failed capped batch as partial while the identical outcome through the
                // ordinary terminal reports a plain failure.
                //
                // The formula is deliberately NOT the terminal's `failed.size() < results.size()`:
                // reaching this branch REQUIRES a non-empty remainingRuleIds, so rules not yet actioned
                // (never reached, or failed and re-queued) always exist here and the terminal's version never sees them. One
                // success is therefore enough to make this batch some-actioned-some-not, whereas
                // at the ordinary terminal nothing is left unreached and a mixed row set is the
                // only way to be partial.
                capped.partial = banked.any { it instanceof Map && it.success == true }
                // Name the re-issue set explicitly in note, the field an agent reads for its next
                // move: the rules never reached, plus failed toggles (a repeat no-ops a rule already
                // in its target state). A failed run may still have run its actions, so it is not
                // re-issued; its results[] row says what happened.
                boolean runs = _mrtrLeafArguments(rec.outerTool?.toString(), leaf, executionArgs)?.action == "actions"
                def reissue = ((((runs ? [] : capped.failedRuleIds) ?: []) as List) +
                               ((capped.remainingRuleIds ?: []) as List)).unique { it?.toString() }
                if (!reissue.isEmpty()) {
                    capped.note = "The completed slices remain committed. Re-issue ${reissue} " +
                        (runs ? "to run the rules never reached; read each failed rule's results[] note before running it again. "
                              : "to finish: that is the failed rules plus the ones never reached. ") +
                        "results[] shows what each rule actually did."
                }
            } else if (!cappedAgg.isEmpty()) {
                // Every other kind banks an aggregate too (steps, triggers/actions,
                // patchResults). Discarding it would lose the record of what landed on the one
                // path where the operation was big enough to need it. Merge the round that
                // triggered the cap first -- it has already run against the hub, and the banked
                // aggregate is otherwise a round stale, which would have an agent re-apply work
                // that is already committed.
                def merged = [:] + cappedAgg
                _mrtrMergeAggregate(merged, merged.kind?.toString(), result)
                capped.aggregate = merged
                // The write log calls a failure without partial "failed", which reads as safe to repeat.
                def rows = [merged.results, merged.installs, merged.updates].find { it instanceof List }
                if (!(rows instanceof List) || rows.any { it instanceof Map && it.success == true }) capped.partial = true
                capped.note = "The completed slices remain committed. aggregate carries what " +
                    "each slice did" +
                    (merged.backup != null ? " and a rollback handle in aggregate.backup" : "") +
                    ", so a follow-up can resume from there rather than re-running the whole " +
                    "operation."
            }
            if (continuation.kind in ["driver_installs", "driver_updates", "device_commands"]) {
                capped.putAll(result.subMap(["installsRemaining", "updatesRemaining", "remainingCommands", "resume"]))
                capped.note = "aggregate records completed work. Inspect the remaining-work fields " +
                    "and resume guidance before submitting a new call with only that remainder. " +
                    "This requestState now replays the terminal continuation_limit result."
            }
            if (continuation.kind in ["clone_native_app", "import_native_app"] &&
                    continuation.checkpoint instanceof Map &&
                    continuation.checkpoint.phase == "stage_disable") {
                capped.remove("aggregate")
                capped.putAll(_appClonerCappedStaging(continuation.checkpoint as Map))
            }
            // A capped result is by definition stitched from slices; carry the same provenance
            // block the ordinary terminal emits, since consumers read mrtr.rounds.
            capped.mrtr = [continued: true, rounds: ((rec.rounds ?: 0) as Integer) + 1,
                           startedAt: rec.startedAt]
            _mrtrCleanupRecord(rec)
            boolean cappedStored = _mrtrStoreTerminal(stateId, rec, claim, capped, true)
            _mrtrNoteIfUnstorable(capped, cappedStored)
            return [outcome: "terminal", result: capped, isError: true]
        }
        Map stored = _mrtrRecordSlice(stateId, rec, claim, result as Map, continuation)
        if (stored == null) {
            throw new IllegalStateException("requestState ownership was lost before its continuation checkpoint could be stored")
        }
        // Writes only: a slow read's background fetch already runs on its own schedule, and
        // resuming it here would re-enter the read for no gain.
        if (stored.read != true) {
            _mrtrScheduleAutoContinue(stateId, stored)
        }
        return [outcome: "continued"]
    }

    def terminal = _mrtrAggregateTerminal(rec, result, stateId)
    boolean isError = _isFailureResult(terminal)
    if (!_mrtrStoreTerminal(stateId, rec, claim, terminal, isError)) {
        throw new IllegalStateException("requestState ownership was lost before its terminal result could be stored")
    }
    return [outcome: "terminal", result: terminal, isError: isError]
}

// A call that finished in its first request, with no requestState handed out, keeps the leaf's
// own result: there is nothing to aggregate and no continuation to report.
private def _mrtrAggregateTerminal(Map rec, result, String stateId = null) {
    if (!(result instanceof Map)) return result
    if (((rec.rounds ?: 0) as Integer) == 0 && stateId != null) {
        def live = null
        synchronized (WRITE_RESERVATION_LOCK) { live = _writeStateMapLocked("mrtrRequests").get(stateId) }
        if (live instanceof Map && live.transient == true && live.handedOut != true) return result
    }
    def out = [:] + (result as Map)
    def aggregate = (rec.aggregate instanceof Map) ? rec.aggregate as Map : [:]
    switch (aggregate.kind?.toString()) {
        case "call_rule":
            def terminalBank = _mrtrBankRuleResults(aggregate, out)
            out.results = terminalBank.results
            out.ruleIds = terminalBank.ruleIds
            // out started as a copy of the LAST slice's envelope, so every field the leaf
            // scopes to that slice describes only its share of the batch: ruleId names the
            // tail rule, rmAction counts that slice's rules ("stop x2" for a batch
            // of four), and the leaf's error sentence counts them too ("the other 1 rule(s)
            // WERE actioned" when three were). Drop all three BEFORE the verdict below, so the
            // rebuilt error and the per-rule rows are what carry the batch-wide truth.
            if ((terminalBank.ruleIds as List).size() > 1) {
                out.remove("ruleId")
                out.remove("rmAction")
                out.remove("error")
                // A one-rule last slice's note is about that rule alone, and its results[] row keeps it.
                if (!(result.results instanceof List)) out.remove("note")
            }
            def failed = out.results.findAll { it instanceof Map && it.success != true }
            out.success = out.success == true && failed.isEmpty()
            // Deliberately NOT OR-ing aggregate.anyPartial: a call_rule slice sets partial on a
            // bare budget pause, and remainingRuleIds -- the only thing that makes this kind
            // continue -- is written only when paused, so anyPartial is true for EVERY continued
            // call_rule and OR-ing it would report partial on an all-success batch. The formula
            // below is the leaf's own definition (some actioned, some not), so an identical hub
            // outcome reports identically whether or not MRTR happened to continue -- an
            // all-FAILED batch is a failure, not a partial one.
            out.partial = !failed.isEmpty() && failed.size() < out.results.size()
            if (!failed.isEmpty()) {
                out.failedRuleIds = failed.collect { it.ruleId }.findAll { it != null }.unique()
                if (!out.error) out.error = "One or more rule operations failed; inspect results[]."
            }
            out.remove("remainingRuleIds")
            break
        case "driver_installs":
        case "driver_updates":
            String driverField = aggregate.kind == "driver_installs" ? "installs" : "updates"
            out.put(driverField, ((aggregate.get(driverField) instanceof List) ? aggregate.get(driverField) : []) +
                ((out.get(driverField) instanceof List) ? out.get(driverField) : []))
            int driverCount = out.get(driverField).size()
            int driverSucceeded = out.get(driverField).count { it?.success == true }
            out.success = out.success == true && driverSucceeded == driverCount
            if (driverSucceeded > 0 && driverSucceeded < driverCount) out.partial = true else out.remove("partial")
            String driverVerb = driverField == "installs" ? "installed" : "updated"
            out.message = out.success ? "All ${driverCount} driver(s) ${driverVerb} successfully." :
                "${driverSucceeded} of ${driverCount} driver(s) ${driverVerb} successfully."
            break
        case "device_commands":
            out.results = ((aggregate.results instanceof List) ? aggregate.results : []) +
                ((out.results instanceof List) ? out.results : [])
            def cmdFailed = out.results.findAll { it instanceof Map && it.success == false }
            ["failedDeviceIds", "partial", "error", "note", "stoppedEarly", "remainingCommands"].each { out.remove(it) }
            out.count = out.results.size()
            out.failedCount = cmdFailed.size()
            out.sentCount = out.count - out.failedCount
            out.success = cmdFailed.isEmpty()
            if (cmdFailed) {
                out.failedDeviceIds = cmdFailed.collect { it.deviceId }
                if (cmdFailed.size() < out.count) out.partial = true
                out.error = "${out.failedCount} of ${out.count} device command(s) failed; ${out.sentCount} were sent. See results[] for the per-device cause.".toString()
                out.note = _deviceBatchFailureNote()
            }
            break
    }
    // Only the pause marker: a tool's own status field (hub_get_radio_details' pollers) is a result.
    if (out.status == "in_progress") out.remove("status")
    out.remove("resume")
    out.mrtr = [continued: true, rounds: ((rec.rounds ?: 0) as Integer) + 1,
                startedAt: rec.startedAt]
    return out
}

// Adds offset to every index written as token + digits + "]" in text.
private boolean _mrtrStoreTerminal(String stateId, Map originalRec, Map claim, result, boolean isError, Map auditOutcome = null) {
    synchronized (WRITE_RESERVATION_LOCK) {
        def rec = _mrtrOwnedRecordLocked(stateId, claim)
        if (rec == null) {
            _mrtrReleaseExecutionLocked(claim?.claimId)
            return false
        }
        try {
            rec.status = "terminal"
            rec.remove("nextArguments")
            rec.remove("checkpoint")
            rec.remove("claimId")
            rec.remove("claimedGeneration")
            rec.remove("claimedAt")
            // A read's successful payload can be as large as the hub is; keep only a marker
            // and re-run the idempotent read from its cached snapshot on replay.
            boolean readLeaf = rec.read == true
            rec.terminalResult = (readLeaf && !isError)
                ? [__slowReadReplay: true, tool: rec.leafTool] : result
            rec.remove("aggregate")
            rec.terminalIsError = isError
            rec.finishedAt = now()
            rec.updatedAt = rec.finishedAt
            rec.expiresAt = rec.finishedAt + (readLeaf ? _mrtrReadTerminalTtlMs() : _mrtrTerminalTtlMs())
            // The replay re-reads the cached snapshot, so the record must not outlive it:
            // clock the read TTL from when that snapshot was fetched, not from finishedAt.
            def fetchedAt = readLeaf ? originalRec.readSnapshotFetchedAt : null
            if (!(fetchedAt instanceof Number) && readLeaf && result instanceof Map) {
                // hub_get_logs with a list of modes carries one snapshot per tab; the oldest bounds the replay.
                List parts = [result] + (result.modes instanceof Map ? (result.modes as Map).values().toList() : [])
                fetchedAt = (parts.collect(this.&_snapshotFetchedAt) - [null]).min()
            }
            if (fetchedAt instanceof Number) {
                rec.expiresAt = Math.min(rec.expiresAt as Long, (fetchedAt as Long) + _logsJsonSnapshotTtlMs())
            }
            _mrtrPutLocked(stateId, rec)
            // Publish exact claim/generation proof after storing the terminal.
            // The scheduling observer uses it immediately; defensive cache-reload
            // repair can also use it while this compiled class remains loaded.
            MRTR_TERMINAL_EVIDENCE.put(stateId, [
                claimId: claim?.claimId?.toString(), generation: claim?.generation,
                expiresAt: rec.expiresAt, record: [:] + rec
            ])
            _mrtrSweepTerminalEvidenceLocked()
            if (rec.audit instanceof Map) {
                _writeAuditLog((rec.audit as Map) + [writeId: stateId], "finished",
                    (auditOutcome ?: _writeOutcome(result)) + [durationMs: (rec.finishedAt as Long) - ((rec.startedAt ?: rec.finishedAt) as Long)])
            }
            return true
        } finally {
            _mrtrReleaseExecutionLocked(claim?.claimId)
        }
    }
}

private Map _mrtrScheduleSlice(String stateId, Map rec, Map claim, Map executionArgs) {
    String claimId = claim?.claimId?.toString()
    Integer generation = claim?.generation as Integer
    synchronized (WRITE_RESERVATION_LOCK) {
        if (_mrtrOwnedRecordLocked(stateId, claim) == null) {
            throw new IllegalStateException("requestState ownership was lost before its worker could be scheduled")
        }
        MRTR_WORK_ITEMS.put(claimId, [
            stateId: stateId, claimId: claimId, generation: generation,
            arguments: _mrtrCopyMap(executionArgs), started: false,
            requestSettings: _requestSettingsSnapshot()
        ])
    }
    try {
        runInMillis(WORKER_START_DELAY_MS, "runMrtrSlice", [overwrite: false,
            data: [stateId: stateId, claimId: claimId, generation: generation]])
        // Queued work is protected by its claim + TTL. Mark it JVM-live
        // only while the worker is actually executing, so a scheduler/JVM loss can
        // expire safely instead of pinning the global write slot forever.
        synchronized (WRITE_RESERVATION_LOCK) {
            def queued = MRTR_WORK_ITEMS.get(claimId)
            if (queued instanceof Map && queued.started != true) {
                _mrtrReleaseExecutionLocked(claimId)
            }
        }
        return [accepted: true]
    } catch (Exception scheduleErr) {
        synchronized (WRITE_RESERVATION_LOCK) {
            def current = MRTR_WORK_ITEMS.get(claimId)
            if (current instanceof Map && current.stateId?.toString() == stateId) {
                MRTR_WORK_ITEMS.remove(claimId)
            }
        }
        // Nothing of this slice has run, so the caller runs it itself, as it would without a worker. The hub
        // refuses a schedule, for one, once the app has more than 75 jobs.
        mcpLog("warn", "mrtr", "Could not schedule the worker for ${rec.leafTool} (${scheduleErr.message}); running this step without one")
        return [accepted: false]
    }
}

// The mapped HTTP request only schedules this ephemeral worker. The worker owns
// the already-claimed generation and stores the ordinary MRTR continuation or
// terminal result for the next requestState round; it exposes no second protocol.
def runMrtrSlice(Map job = [:]) { _loadGuardTimed { _runMrtrSliceBody(job) } }

def _runMrtrSliceBody(Map job = [:]) {
    String stateId = job?.stateId?.toString()
    String claimId = job?.claimId?.toString()
    def generationRaw = job?.generation
    Integer generation = (generationRaw instanceof Number) ? generationRaw.intValue() : null
    Map claim = [outcome: "claimed", claimId: claimId, generation: generation]
    // The claim and the slice run in closures, whose classes carry their call sites. The @Field writes stay
    // in this body: a closure's write to an @Field lands in the script binding, not the field.
    Map work = { wrapped ->
        synchronized (WRITE_RESERVATION_LOCK) {
            def current = MRTR_WORK_ITEMS.get(claimId)
            if (!(current instanceof Map && current.started != true
                    && current.stateId?.toString() == stateId
                    && current.generation == generation)) return null
            Map owned = _mrtrOwnedRecordLocked(stateId, claim)
            if (owned != null && owned.expiresAt != null && (owned.expiresAt as Long) > now()) {
                LIVE_WRITE_EXECUTIONS.add(claimId)
                current = [:] + (current as Map)
                current.started = true
                MRTR_WORK_ITEMS.put(claimId, current)
                claim.record = owned
                return current
            }
            MRTR_WORK_ITEMS.remove(claimId)
            _mrtrReleaseExecutionLocked(claimId)
            return null
        }
    }.call(null) as Map
    Map rec = claim.record as Map
    if (work == null || rec == null) return
    // Run as the client that started the write, so its access and log label still apply.
    if (rec.client != null) callerClient = [id: rec.client.toString(), label: rec.clientLabel?.toString()]

    Long previousWorkerStart = mrtrWorkerSliceStartedAt
    mrtrWorkerSliceStartedAt = now()
    try {
        return { wrapped ->
            try {
                Map executionArgs = _mrtrCopyMap(work.arguments as Map)
                _keepRequestSettings(work.requestSettings as Map)
                // Access is checked again as the worker starts: clone and import run outside executeTool's gate.
                _mrtrValidateAccess(rec.outerTool, rec.leafTool, executionArgs, false)
                def result = _mrtrExecuteSlice(stateId, rec, executionArgs)
                _mrtrLogBackgroundCommit(stateId, rec, _mrtrCommitSlice(stateId, rec, claim, executionArgs, result))
            } catch (Exception workerErr) {
                if (workerErr instanceof IllegalArgumentException) {
                    // A refusal keeps the request path's validation contract on every replay: the reactive guide
                    // hint, a failed outcome, and the earlier slices' ledger with what did not run.
                    Map refusal = [__workerValidation: workerErr.message]
                    _mrtrAttachLedger(refusal, rec, true)
                    _mrtrCleanupRecord(rec)
                    _mrtrStoreTerminalOrLog(stateId, rec, claim, refusal, rec.leafTool)
                    return
                }
                mcpLog("error", "mrtr", "Detached write worker failed for ${rec.leafTool}: ${workerErr.message}")
                def failure = _mrtrFailureWithLedger(rec, rec.leafTool, "Tool error: ${workerErr.message}".toString())
                _mrtrCleanupRecord(rec)
                _mrtrStoreTerminalOrLog(stateId, rec, claim, failure, rec.leafTool, _threwOutcome(workerErr))
            }
        }.call(null)
    } catch (Error fatal) {
        // No request is left to settle it: close the record as unknown so it frees its slot.
        synchronized (WRITE_RESERVATION_LOCK) { MRTR_WORK_ITEMS.remove(claimId) }
        _mrtrSettleFatal(stateId, rec, claim, fatal)
        throw fatal
    } finally {
        mrtrWorkerSliceStartedAt = previousWorkerStart
        _keepRequestSettings(null)
        synchronized (WRITE_RESERVATION_LOCK) {
            def current = MRTR_WORK_ITEMS.get(claimId)
            if (current instanceof Map && current.stateId?.toString() == stateId
                    && current.generation == generation) {
                MRTR_WORK_ITEMS.remove(claimId)
            }
            // A worker dying outside catch(Exception) -- an Error, or a platform
            // kill during unwind -- must not stay "live": that pins its cap slot
            // and keeps its requestState record unsweepable until recompile. Only
            // when no successor work item exists; a rescheduled slice manages its
            // own liveness marker.
            if (MRTR_WORK_ITEMS.get(claimId) == null) _mrtrReleaseExecutionLocked(claimId)
        }
    }
}

// A capped terminal carries the per-item ledger the caller needs, so a storage failure
// must not throw it away the way the ordinary terminal path does. Hand the ledger back
// and say plainly that this requestState cannot replay it.
private void _mrtrNoteIfUnstorable(Map result, boolean stored) {
    if (stored) return
    result.note = ((result.note ? result.note + " " : "") +
        "This result could not be retained for replay -- its continuation record was lost, " +
        "so repeating the requestState returns an expired-state error rather than this outcome.").toString()
}

def _mrtrAutoContinueDelaySeconds() { 5 }

// What a client that could not render a continuation most needs to know: whether its
// write is still running, waiting for the server's own continuation, finished, or failed.
// Records outlive completion by ten minutes, so this covers the recent past, newest first.
def _mrtrRecentOperations(int limit = 10) {
    Map stored
    long at = now()
    synchronized (WRITE_RESERVATION_LOCK) {
        // An expired record stays in memory until the next write sweeps it; it is no longer a recent write.
        stored = _writeStateMapLocked("mrtrRequests").findAll { k, v -> v instanceof Map &&
            (v.expiresAt == null || (v.expiresAt as Long) > at || (v.status == "active" && _writeExecutionLiveLocked(v.claimId))) }
    }
    List rows = []
    stored.each { k, v ->
        if (!(v instanceof Map)) return
        Map rec = v as Map
        String leaf = rec.leafTool?.toString()
        if (rec.read == true) return
        // A client sees only its own writes; the main token sees every write and who made it.
        if (callerClient != null && rec.client?.toString() != callerClient.id.toString()) return
        String status = rec.status?.toString()
        String phase
        if (status == "terminal") {
            // A write that only accepted background work (hub_update_package) has not finished.
            phase = rec.terminalIsError == true ? "finished_with_error" :
                (rec.terminalResult instanceof Map && rec.terminalResult.status == "in_progress" ? "accepted" : "finished")
        } else if (status == "active") {
            phase = (rec.claimId != null) ? "running" : "paused_resuming"
        } else {
            phase = status ?: "unknown"
        }
        Map row = [tool: leaf, status: phase, startedAt: rec.startedAt,
                   updatedAt: rec.updatedAt ?: rec.startedAt, slices: (rec.rounds ?: 0)]
        if (callerClient == null && rec.clientLabel) row.client = rec.clientLabel
        if (status == "terminal" && rec.terminalResult instanceof Map) {
            Map result = rec.terminalResult as Map
            ["success", "appId", "ruleId", "newAppId", "deviceId", "driverId", "error"].each {
                if (result.containsKey(it)) row.put(it, result.get(it))
            }
            if (result.device instanceof Map && result.device.id != null) row.deviceId = result.device.id
        }
        rows << row
    }
    rows.sort { a, b -> ((b.updatedAt ?: 0L) as Long) <=> ((a.updatedAt ?: 0L) as Long) }
    List shown = rows.take(limit)
    // A single long error can push hub_get_info past the response limit.
    for (Map row in shown) if (row.error instanceof CharSequence) row.error = _cutTextMiddle(row.error, 400, 100, 0, null)
    return shown
}

// A checkpointed slice waits for the client's next state-bearing request. The spec lets a
// client never send one, which would leave the remainder unrun until the record expires,
// so the server resumes the work itself once a continuing client has had time to. A
// client request that arrives first claims the generation and this job finds nothing.
private void _mrtrScheduleAutoContinue(String stateId, Map rec) {
    // Every checkpoint stores its next arguments; a record without them is malformed and
    // a job for it would only log that it found nothing to run.
    if (!(rec?.nextArguments instanceof Map)) return
    // runMrtrAutoContinue is a no-op unless the record is still unclaimed at this exact
    // generation, so a duplicate schedule is harmless -- which makes one bounded retry the
    // cheapest way to keep the promise that the server resumes an unresumed checkpoint.
    Map job = [stateId: stateId, generation: rec.generation]
    for (int attempt = 0; attempt < 2; attempt++) {
        try {
            runIn(_mrtrAutoContinueDelaySeconds() * (attempt + 1), "runMrtrAutoContinue",
                [overwrite: false, data: job])
            return
        } catch (Exception scheduleErr) {
            mcpLog("warn", "mrtr",
                "Could not schedule server-side continuation for ${rec.leafTool} (attempt ${attempt + 1}): ${scheduleErr.message}")
        }
    }
    // Both attempts failed: the record stays active and a client continuation can still
    // resume it, but nothing on the hub will now do it unprompted.
    mcpLog("error", "mrtr",
        "Server-side continuation of ${rec.leafTool} is not scheduled; the checkpoint waits for a client requestState until it expires")
}

// unschedule() in initialize() also cancels the jobs that resume paused writes; schedule them again.
private void _mrtrRearmAutoContinue() {
    Map paused = [:]
    synchronized (WRITE_RESERVATION_LOCK) {
        _writeStateMapLocked("mrtrRequests").each { k, v ->
            if (v instanceof Map && v.status == "active" && v.claimId == null && v.read != true) paused.put(k.toString(), [:] + (v as Map))
        }
    }
    paused.each { String stateId, Map rec -> _mrtrScheduleAutoContinue(stateId, rec) }
}

def runMrtrAutoContinue(Map job = [:]) { _loadGuardTimed { _runMrtrAutoContinueBody(job) } }

def _runMrtrAutoContinueBody(Map job = [:]) {
    String stateId = job?.stateId?.toString()
    def generationRaw = job?.generation
    Integer generation = (generationRaw instanceof Number) ? generationRaw.intValue() : null
    if (!stateId || generation == null) {
        mcpLog("warn", "mrtr", "Server-side continuation job carried no usable stateId/generation: ${job}")
        return
    }
    Map rec
    synchronized (WRITE_RESERVATION_LOCK) {
        def stored = _writeStateMapLocked("mrtrRequests")
        rec = (stored.get(stateId) instanceof Map) ? ([:] + (stored.get(stateId) as Map)) : null
    }
    // Only an unclaimed record still sitting at the checkpointed generation needs help. A
    // client that claimed or advanced it is the documented no-op; a record that is gone,
    // expired or has nothing left to run means the remainder will never run, so say so.
    if (rec == null) {
        mcpLog("warn", "mrtr", "Server-side continuation found no record for ${stateId}; the checkpoint was swept")
        return
    }
    String leaf = rec.leafTool?.toString()
    if (rec.status != "active") {
        mcpLog("debug", "mrtr", "Server-side continuation of ${leaf} skipped: record is ${rec.status}")
        return
    }
    if (rec.claimId != null || ((rec.generation ?: 0) as Integer) != generation) {
        mcpLog("debug", "mrtr", "Server-side continuation of ${leaf} skipped: a client request resumed generation ${generation}")
        return
    }
    if (!(rec.nextArguments instanceof Map)) {
        mcpLog("warn", "mrtr", "Server-side continuation of ${leaf} skipped: the checkpoint holds no next arguments")
        return
    }
    if (rec.expiresAt != null && (rec.expiresAt as Long) <= now()) {
        mcpLog("warn", "mrtr", "Server-side continuation of ${leaf} skipped: the record expired unresumed at generation ${generation}")
        return
    }
    Map binding = [outerTool: rec.outerTool?.toString(), leafTool: leaf, argDigest: rec.argDigest?.toString(),
                   client: rec.client?.toString()]
    // Resume as the client that started the write, so its access and log label still apply.
    if (rec.client != null) callerClient = [id: rec.client.toString(), label: rec.clientLabel?.toString()]
    Map claim
    try {
        claim = _mrtrClaim(stateId, rec.outerTool, leaf, binding) as Map
    } catch (IllegalArgumentException gone) {
        mcpLog("warn", "mrtr", "Server-side continuation of ${leaf} could not claim its record: ${gone.message}")
        return
    }
    if (claim.outcome != "claimed") {
        mcpLog("debug", "mrtr", "Server-side continuation of ${leaf} skipped: claim outcome ${claim.outcome}")
        return
    }
    rec = claim.record as Map
    Map executionArgs = _mrtrCopyMap(rec.nextArguments as Map)
    mcpLog("info", "mrtr", "Server-side continuation of ${leaf} at generation ${generation}: no client request resumed it")
    try {
        _mrtrValidateAccess(rec.outerTool, leaf, executionArgs, false)
        if (rec.background == true && _mrtrScheduleSlice(stateId, rec, claim, executionArgs).accepted == true) return
        def result = _mrtrExecuteSlice(stateId, rec, executionArgs)
        _mrtrLogBackgroundCommit(stateId, rec, _mrtrCommitSlice(stateId, rec, claim, executionArgs, result))
    } catch (IllegalArgumentException e) {
        // No caller receives this refusal, so the stored terminal is its only channel: an
        // abandoned record would tell the next client request "expired" and lose the ledger.
        mcpLog("warn", "mrtr", "Server-side continuation of ${leaf} refused: ${e.message}")
        String reason = e.message?.trim() ? e.message : "${leaf} refused the continuation without a reason".toString()
        def refusal = _mrtrFailureWithLedger(rec, leaf, reason, true)
        _mrtrCleanupRecord(rec)
        _mrtrStoreTerminalOrLog(stateId, rec, claim, refusal, leaf)
    } catch (Exception e) {
        mcpLog("error", "mrtr", "Server-side continuation of ${leaf} failed: ${e.message}")
        def failure = _mrtrFailureWithLedger(rec, leaf, "Tool error: ${e.message}".toString())
        _mrtrCleanupRecord(rec)
        _mrtrStoreTerminalOrLog(stateId, rec, claim, failure, leaf, _threwOutcome(e))
    } catch (Error fatal) {
        _mrtrSettleFatal(stateId, rec, claim, fatal)
        throw fatal
    }
}

// A slice that ran with no request waiting on it finished or paused unseen. One info line
// says which, so an operator whose client showed an error can see the write did land.
private void _mrtrLogBackgroundCommit(String stateId, Map rec, Map completion) {
    String leaf = rec?.leafTool?.toString()
    if (completion?.outcome == "continued") {
        mcpLog("info", "mrtr", "${leaf}: background slice paused with work remaining (requestState ${stateId}); " +
            "a continuing client or the server's own continuation runs the next slice")
    } else if (completion?.outcome == "terminal") {
        mcpLog(completion.isError == true ? "warn" : "info", "mrtr",
            "${leaf}: finished in the background (${completion.isError == true ? 'with an error' : 'ok'}); " +
            "the result is retained for requestState ${stateId} and any waiting or later identical call receives it")
    }
}

// The detached and server-side paths have no caller to hand a failure to; if the record
// was lost as well, the hub log is the only place the failure can still be found.
private void _mrtrStoreTerminalOrLog(String stateId, Map rec, Map claim, Map failure, leafTool, Map auditOutcome = null) {
    if (!_mrtrStoreTerminal(stateId, rec, claim, failure, true, auditOutcome)) {
        mcpLog("error", "mrtr", "${leafTool} failure could not be stored for its requestState; a continuation " +
            "will report expiry instead: ${failure.error ?: failure.__workerValidation}")
    }
}

private void _mrtrAbandon(String stateId, Map originalRec, Map claim, String reason) {
    Map cleanup = null
    Map finished = null
    synchronized (WRITE_RESERVATION_LOCK) {
        def rec = _mrtrOwnedRecordLocked(stateId, claim)
        if (rec == null) {
            _mrtrReleaseExecutionLocked(claim?.claimId)
            return
        }
        try {
            rec.status = "abandoned"
            rec.reason = reason
            rec.updatedAt = now()
            rec.expiresAt = rec.updatedAt + 60000L
            rec.remove("nextArguments")
            rec.remove("claimId")
            rec.remove("claimedGeneration")
            rec.remove("claimedAt")
            // Snapshot BEFORE the checkpoint is dropped -- _mrtrCleanupRecord needs
            // checkpoint.clonerAppId to delete an in-progress clone's temporary app.
            cleanup = [:] + rec
            rec.remove("checkpoint")
            _mrtrPutLocked(stateId, rec)
            // The write log's started record needs its finish; a refusal after committed slices is partial.
            if (rec.audit instanceof Map) {
                finished = (rec.audit as Map) + [writeId: stateId, outcome: ((rec.rounds ?: 0) as Integer) > 0 ? "partial" : "failed",
                    durationMs: (rec.updatedAt as Long) - ((rec.startedAt ?: rec.updatedAt) as Long)]
            }
        } finally {
            _mrtrReleaseExecutionLocked(claim?.claimId)
        }
    }
    if (finished != null) {
        _writeAuditLog(finished, "finished", [outcome: finished.outcome, error: "validation refused the call", durationMs: finished.durationMs])
    }
    if (cleanup != null) _mrtrCleanupRecord(cleanup)
}

private def _mrtrExecuteSlice(String stateId, Map rec, Map executionArgs) {
    String leaf = rec.leafTool?.toString()
    if (leaf == "hub_clone_native_app") return _mrtrCloneNativeAppSlice(rec, executionArgs)
    if (leaf == "hub_import_native_app") return _mrtrImportNativeAppSlice(rec, executionArgs)
    Map context = rec.readSnapshotId ? [id: rec.readSnapshotId, fresh: false] : null
    // Every caller validated access first; a continuation's stored key may have rotated since.
    def result = _executeWithDeviceReadContext(rec.outerTool, executionArgs, context, true)
    // Execution-local provenance bounds terminal retention without adding response fields
    // or copying the snapshot payload into persisted continuation records.
    if (context?.fetchedAt instanceof Number) rec.readSnapshotFetchedAt = context.fetchedAt
    return result
}

private Map _mrtrControl(String kind, Map checkpoint) {
    return [__mrtrContinue: [kind: kind, checkpoint: checkpoint]]
}

// A call_rule slice whose id list narrowed to ONE takes the leaf's scalar path, which
// reports the outcome as top-level ruleId/success and emits no results[] at all. That is
// the natural tail of any paginated batch, so without this the last rule is missing from
// the ledger -- and if it FAILED, success:false would be returned with every visible row
// succeeding and nothing in failedRuleIds.
//
// The row is built by EXCLUDING the envelope-level keys rather than listing the row's own
// fields. An allowlist silently drops whatever the leaf adds next -- it already dropped
// `note`, which is where a no-op stop explains itself -- and nothing would go red.
private List _mrtrRuleResultRows(result) {
    if (!(result instanceof Map)) return []
    if (result.results instanceof List) return result.results as List
    if (result.ruleId == null) return []
    def envelopeOnly = ["ruleIds", "remainingRuleIds", "failedRuleIds", "results",
                        "partial", "mrtr", "status", "tool", "isError"] as Set
    def row = (result as Map).findAll { k, v -> !envelopeOnly.contains(k?.toString()) }
    row.success = result.success == true
    return [row]
}

// Merge one round's result into the running aggregate, in place. Used by the bank AND by the
// continuation cap: the cap's whole purpose is to hand back what the record is holding, and
// the round that triggered it has already run against the hub -- merging it there by a
// separate path is how the two drift, which is exactly how the cap came to return an
// aggregate one round stale.
private void _mrtrMergeAggregate(Map aggregate, String kind, result) {
    if (!(result instanceof Map)) return
    aggregate.kind = kind
    switch (kind) {
        case "call_rule":
            // Collapse at merge time so the record holds one entry per rule instead
            // of one per attempt.
            def banked = _mrtrBankRuleResults(aggregate, result)
            aggregate.results = banked.results
            aggregate.ruleIds = banked.ruleIds
            break
        case "device_commands":
            aggregate.results = ((aggregate.results instanceof List) ? aggregate.results : []) +
                ((result.results instanceof List) ? result.results : [])
            break
        case "driver_installs":
        case "driver_updates":
            String driverField = kind == "driver_installs" ? "installs" : "updates"
            aggregate.put(driverField, ((aggregate.get(driverField) instanceof List) ? aggregate.get(driverField) : []) +
                ((result.get(driverField) instanceof List) ? result.get(driverField) : []))
            break
    }
    aggregate.anyPartial = aggregate.anyPartial == true || result.partial == true
}

// Single formula for merging a call_rule round into its running ledger, used at bank time,
// at the continuation cap, and at the terminal. Keeping the three in lockstep matters:
// they must agree on collapsing per rule AND on how a scalar-path round contributes, or the
// record and the envelope the client reads drift apart.
private Map _mrtrBankRuleResults(Map aggregate, resultLike) {
    def prior = (aggregate?.results instanceof List) ? aggregate.results as List : []
    def priorIds = (aggregate?.ruleIds instanceof List) ? aggregate.ruleIds as List : []
    def roundIds = (resultLike instanceof Map && resultLike.ruleIds instanceof List)
        ? resultLike.ruleIds as List : []
    // Dedupe by string, matching the collapse below. priorIds comes from the stored record
    // while roundIds arrives live, so a "12" beside a 12 would leave
    // results with N rows and ruleIds with N+1 -- and ruleIds.size() now decides whether the
    // terminal keeps its top-level ruleId, so the drift would strip a legitimately single-rule
    // envelope's field. Both test layers already normalize with toString/str before comparing.
    return [results: _mrtrCollapseRuleResults(prior + _mrtrRuleResultRows(resultLike)),
            ruleIds: (priorIds + roundIds).unique { it?.toString() }]
}

// A toggle that failed in an earlier slice is RE-QUEUED for retry alongside the remaining
// ids (a failed run is not), so it lands in results[] twice: the banked failure and the retry's outcome. Keep
// the LAST entry per ruleId -- a rule's final attempt is its actual state -- otherwise a
// rule that succeeded on retry still poisons success/partial/failedRuleIds. A retry refused
// before dispatch (dispatched:false) changed nothing, so the earlier row, which may record a
// click that landed, is kept instead. First-appearance order is preserved; entries carrying
// no ruleId are never collapsed and keep their order after the keyed ones.
private List _mrtrCollapseRuleResults(List entries) {
    def lastByRule = [:]
    def unkeyed = []
    (entries ?: []).each { entry ->
        def rid = (entry instanceof Map) ? entry.ruleId : null
        if (rid == null) {
            unkeyed << entry
        } else if (entry.dispatched != false || !lastByRule.containsKey(rid.toString())) {
            lastByRule.put(rid.toString(), entry)
        }
    }
    return lastByRule.values().toList() + unkeyed
}

// Work items are deliberately NOT removed here: this takes a record SNAPSHOT, and a
// between-slices snapshot carries no claimId to key one on. Reclamation belongs to
// _mrtrSweepWorkItemsLocked, which matches claim identity against the live record map.
private void _mrtrCleanupRecord(Map rec) {
    def clonerId = rec?.checkpoint?.clonerAppId
    if (clonerId == null) return
    try { _appClonerCleanup(clonerId as Integer) }
    catch (Exception e) {
        _cleanupError("mrtr", "Could not clean temporary appCloner ${clonerId}: ${_cleanupFailureDetail(e)}")
    }
}

// Copy tool results without JSON round-tripping so serializer failures remain
// observable at the guarded boundary below.
private def _publicToolResultValue(value) {
    if (value instanceof Map) {
        def copy = new LinkedHashMap()
        (value as Map).each { key, child -> copy.put(key, _publicToolResultValue(child)) }
        return copy
    }
    if (value instanceof List) {
        return (value as List).collect { child -> _publicToolResultValue(child) }
    }
    return value
}

// MCP 2026-07-28 tools/call splits errors in two. Protocol errors are faults in the
// request structure itself and stay JSON-RPC -32602; clients only MAY show those to the
// model. Tool execution errors, which the spec defines to include input validation, ride
// in the result as isError: true, because clients SHOULD show those so the model can
// self-correct. This is the list of thrown IllegalArgumentException messages that are
// the first kind:
//   - an unknown tool or gateway, a gateway called from inside a gateway, a gateway
//     `args` value that is not a JSON object: the CallToolRequest itself is malformed;
//   - a missing tool name / non-object arguments: same, when the leaf catch sees them;
//   - the two requestState faults: MRTR server requirement 4 says a server MUST reject
//     state that fails verification, and a bad or expired state is a malformed
//     continuation of an earlier request, not input to the tool.
// Matching is on how each fault message BEGINS, so a leaf refusal that merely mentions
// a tool name or requestState in its recovery text (the removed-opToken message does)
// stays a tool result. "Missing required parameter" is deliberately NOT here: a missing
// tool argument is input validation the model can fix. Envelope faults that never throw
// (a missing tool name, non-object arguments, resources/read uri) call jsonRpcError
// directly and never reach this function.
private boolean _isProtocolValidation(String message) {
    String txt = (message ?: '').toString()
    return ["Unknown tool", "Unknown gateway", "Cannot call a gateway", "Gateway arg",
            "Invalid or expired requestState", "requestState does not match"].any { txt.startsWith(it) }
}

// Structured context for a dispatch-level log line. The failing call's appId rides along so a
// report scoped by nativeAppId can find the retained error; the arguments themselves never do.
private Map _toolLogDetails(reactiveToolName, toolName, args, Map extra = [:]) {
    def details = [tool: reactiveToolName, gateway: (reactiveToolName != toolName) ? toolName : null]
    // A gateway call arrives as the envelope {tool, args}; the leaf's own arguments sit inside it.
    def leafArgs = (reactiveToolName != toolName && args instanceof Map && args.args instanceof Map) ? args.args : args
    def appId = leafArgs instanceof Map ? (leafArgs.appId ?: leafArgs.nativeAppId ?: (reactiveToolName in ['hub_set_rule', 'hub_set_visual_rule', 'hub_get_visual_rule'] ? leafArgs.ruleId : null)) : null
    if (appId != null && appId.toString()) details.appId = appId.toString()
    return details + extra
}

private def _renderValidationError(id, toolName, reactiveToolName, args, String detail,
                                   boolean rejoined = false, Map rec = null, Map ledger = null) {
    if (_isProtocolValidation(detail)) {
        return jsonRpcError(id, -32602, "Invalid params: ${detail}")
    }
    // The guide pointer rides inside the error text. The legacy dispatcher appended it to
    // its -32602 message; the MRTR catch never did, so continuation writes gain it here.
    // A throw with no message gets neither a hint nor a literal "null": there is nothing
    // for the model to act on. A hint failure must never mask the genuine refusal.
    boolean hasDetail = detail?.trim() as boolean
    String text = hasDetail ? detail : "${_externalToolName(reactiveToolName as String)} rejected the call without a reason"
    def hint = null
    if (hasDetail) {
        try { hint = _reactiveBpsWarning(reactiveToolName, args, detail) }
        catch (Exception bpErr) {
            mcpLog("warn", "server", "Reactive BPS hint failed for ${reactiveToolName}: ${bpErr.message}", null,
                [details: _toolLogDetails(reactiveToolName, toolName, args)])
        }
    }
    // A message without end punctuation would run straight into the pointer's sentence.
    String joint = text =~ /[.!?]\s*$/ ? ' ' : '. '
    def failure = [success: false, isError: true, tool: _externalToolName(reactiveToolName as String),
                   error: hint ? "${text}${joint}${hint}".toString() : text, __validation: true]
    // A refusal on a later slice sits on top of committed work; hand that ledger back
    // with what never ran, so the caller does not repeat the whole batch.
    if (ledger) failure.putAll(ledger)
    else _mrtrAttachLedger(failure, rec, true)
    return _renderToolResult(id, toolName, reactiveToolName, args,
        _mrtrMarkRejoined(failure, rejoined), true)
}

// MCP 2026-07-28 classes API, validation and business-logic failures as tool execution
// errors, so any top-level success == false (partial, paused or timed out included) is one.
private boolean _isFailureResult(result) {
    return result instanceof Map && (result.isError == true || result.success == false)
}

private def _renderToolResult(id, toolName, reactiveToolName, args, result, boolean isErrorOverride = false) {
    if (result instanceof Map && result.__workerValidation != null) {
        String detail = result.__workerValidation.toString()
        mcpLog("error", "server", "Validation error in ${reactiveToolName}: ${detail}", null,
            [details: _toolLogDetails(reactiveToolName, toolName, args, [error: detail])])
        return _renderValidationError(id, toolName, reactiveToolName, args, detail,
            result.rejoined == true, null, (result as Map).findAll { k, v -> !(k in ["__workerValidation", "rejoined"]) })
    }
    // Reactive hints mutate their result map. Terminal MRTR responses are retained
    // for replay, so render from a non-mutating structural copy and keep the cached canonical
    // result immutable across clients and retries. Do not use _mrtrCopyMap here:
    // its JSON round-trip would throw on a non-serializable tool result before the
    // guarded serialization below can turn that tool bug into a valid MCP error.
    def rendered = _publicToolResultValue(result)
    // A validation refusal was already logged as "Validation error in <tool>" by its
    // catch; it is one refusal, so it gets one log line.
    boolean validation = rendered instanceof Map && rendered.remove("__validation") == true
    boolean failureFlag = _isFailureResult(rendered)
    boolean stateReadbackFailed = rendered instanceof Map && rendered.stateError instanceof CharSequence &&
        rendered.stateError.toString().trim()
    if (!validation && (isErrorOverride || failureFlag || stateReadbackFailed)) {
        // Returned error text and arguments may contain secrets; log only safe failure context.
        mcpLog("error", "server", "Tool ${reactiveToolName} returned a failure result", null, [
            details: _toolLogDetails(reactiveToolName, toolName, args, [failureKind: stateReadbackFailed ? "state_readback_failed" : "tool_failed"])
        ])
    }
    if (failureFlag) {
        try { _applyReactiveBpsWarning(reactiveToolName, args, rendered) }
        catch (Exception bpErr) {
            mcpLog("warn", "server", "Reactive BPS hint failed for ${reactiveToolName}: ${bpErr.message}")
        }
    }
    // A client token never sees another token, whatever the redaction setting says.
    if (_redactsAccessTokens()) rendered = _redactAccessTokens(rendered)
    // ChatGPT shows `{}` for any result whose JSON text has a top-level `content` key, while every
    // other client reads it (issue #565). Only its requests get the renamed key.
    if (rendered instanceof Map && rendered.containsKey("content") && _openAiClientRequest()) {
        rendered = rendered.collectEntries { k, v -> [(k == "content" ? "contentText" : k): v] }
    }
    String jsonText
    try {
        jsonText = groovy.json.JsonOutput.toJson(rendered)
    } catch (Exception serErr) {
        mcpLog("error", "server", "Tool ${reactiveToolName} returned a non-serializable result: ${serErr.message}", null, [
            details: _toolLogDetails(reactiveToolName, toolName, args, [resultType: result?.class?.name, error: serErr.message])
        ])
        def errorResult = [
            isError: true,
            error: "Tool ${reactiveToolName} returned a result the JSON serializer cannot encode",
            cause: serErr.message,
            resultType: result?.class?.name,
            note: "Internal tool bug -- report with the tool name and arguments used."
        ]
        return jsonRpcResult(id, [
            content: [[type: "text", text: groovy.json.JsonOutput.toJson(errorResult)]],
            isError: true
        ])
    }
    def envelopeBody = [content: [[type: "text", text: jsonText]]]
    if (isErrorOverride || failureFlag) {
        envelopeBody.isError = true
    }
    def candidateResponse = jsonRpcResult(id, envelopeBody)
    String candidateJson = groovy.json.JsonOutput.toJson(candidateResponse)
    int wireBytes = candidateJson.getBytes("UTF-8").length
    int responseSizeLimit = _responseSizeLimitBytes()
    // Escaping at most doubles the body, so only a body over half the relay limit can escape past it.
    if (wireBytes <= responseSizeLimit && wireBytes * 2 > _relayMessageLimitBytes()) {
        int relayBytes = groovy.json.JsonOutput.toJson(candidateJson).getBytes("UTF-8").length
        if (relayBytes > _relayMessageLimitBytes()) {
            wireBytes = relayBytes
            responseSizeLimit = _relayMessageLimitBytes()
        }
    }
    if (wireBytes > responseSizeLimit) {
        mcpLog("warn", "server", "Tool ${reactiveToolName} response too large (${wireBytes} > ${responseSizeLimit} bytes) -- returning responseTooLarge envelope", null, [
            details: _toolLogDetails(reactiveToolName, toolName, args, [bytes: wireBytes, limit: responseSizeLimit])
        ])
        String tooLarge = groovy.json.JsonOutput.toJson(
            _responseTooLargeEnvelope(reactiveToolName as String, wireBytes, responseSizeLimit, rendered, id))
        def body = [content: [[type: "text", text: tooLarge]]]
        if (envelopeBody.isError == true) body.isError = true
        return jsonRpcResult(id, body)
    }
    return [__preserialized: candidateJson]
}

private String _accessTokenRedactedMarker() { return "***redacted (access token)***" }

// A client token never sees another token, whatever the redaction setting says.
private boolean _redactsAccessTokens() { settings.redactAccessTokens == true || callerClient != null }

// Hide passwords and credentials (default ON) governs what reads return; a client token always has
// them hidden, and File Manager snapshots drop secret settings whatever it says.
private boolean _redactsCredentials() { settings.redactCredentials != false || callerClient != null }

private String _appConfigRedactedMarker() { return "***redacted (password)***" }

// A masked read passed back as a value would store the marker as the credential. True when either marker (password or
// access token) appears anywhere in a value or in an item of a list: reads also mask a secret inside a value (an HTTP
// action URL's apikey=).
private boolean _isRedactionMarker(value) {
    if (value instanceof Collection) return value.any { _isRedactionMarker(it) }
    value instanceof CharSequence && (value.toString().contains(_appConfigRedactedMarker()) || value.toString().contains(_accessTokenRedactedMarker()))
}

private boolean _appConfigMasksSetting(name, type, value, boolean ruleMachine = false) { _redactsCredentials() && _appConfigIsSecretSetting(name, type, value, ruleMachine) }

// Whether a setting/input value must be redacted. A null or empty value hides nothing. The hub's
// own password type always redacts. Otherwise a credential-shaped name redacts, unless the value
// is a Boolean or the input type cannot hold free text (a "usePassword" toggle, a "tokenDevice"
// picker). The configure page returns a toggle as the string "true" or "false", with no type when
// another page declares it, so a caller reads the type from App Status; without one the name decides.
// Number types stay in scope on purpose: a numeric PIN/passcode is still a secret.
// ruleMachine: a setting of a Rule Machine rule or Button Rule (see _rmIsRuleAppType). The app names those, so the name
// says nothing; a local variable's name is the user's, so it is never passed for one.
private boolean _appConfigIsSecretSetting(name, type, value, boolean ruleMachine = false) {
    if (_appConfigEmptyValue(value)) return false
    String t = type?.toString()
    if (t == "password") return true
    if (value instanceof Boolean) return false
    if (t && (t in ["bool", "boolean", "enum", "mode", "time", "date", "button", "href", "hub", "icon", "color"] ||
              t.startsWith("capability") || t.startsWith("device"))) return false
    return !ruleMachine && _appConfigSecretName(name)
}

private boolean _appConfigEmptyValue(value) {
    if (value == null) return true
    if (value instanceof CharSequence && value.toString().isEmpty()) return true
    (value instanceof Collection || value instanceof Map) && value.isEmpty()
}

// Credential-shaped setting names. The name is split into lowercase words at camelCase, acronym,
// digit, and punctuation boundaries ("HPMPassword" -> hpm|password, "api_key2" -> api|key), and
// each word is tested on its own, so substrings inside unrelated words do not match: "bypass",
// "passThrough", "compass", "tokenizer", "secretary" are not secrets. A hit is ignored when the
// next word marks metadata ABOUT the secret ("passwordSet", "tokenCount", "tokenExpiry").
private boolean _appConfigSecretName(name) {
    String raw = name?.toString()
    if (!raw) return false
    // OAuth access tokens are governed by the redactAccessTokens setting, which deliberately leaves
    // them readable by default so the AI can read endpoint URLs.
    if (raw ==~ /(?i)access_?token/) return false
    // Cheap prefilter: a large app has 500-1000 keys and almost none can match.
    String lower = raw.toLowerCase()
    if (!(lower.contains("pass") || lower.contains("pwd") || lower.contains("secret") || lower.contains("token") ||
          lower.contains("key") || lower.contains("credential") || lower.contains("psk") || lower.contains("pin") || lower.contains("code") ||
          lower.contains("psw") || lower.contains("cookie") || lower.contains("session") || lower.contains("bearer"))) return false
    // The word split below misreads mixed capitals ("APIkey" as "AP Ikey").
    if (lower ==~ /.*(?:(?:api|access|secret|private)key|passw(?:or)?d)/) return true
    String spaced = raw.replaceAll(/([a-z0-9])([A-Z])/, '$1 $2').replaceAll(/([A-Z]+)([A-Z][a-z])/, '$1 $2')
    List words = spaced.toLowerCase().split(/[^a-z]+/).findAll { part -> part }
    Set metadata = ["count", "counter", "cnt", "expiry", "expires", "expire", "expired", "expiration", "time",
                    "timestamp", "date", "length", "len", "type", "enabled", "enable", "set", "required", "url",
                    "uri", "endpoint", "timeout", "interval", "mode", "policy", "hint", "label", "name"] as Set
    Set keyQualifiers = ["api", "access", "private", "auth", "client", "secret", "encryption", "signing", "shared"] as Set
    Set pinQualifiers = ["lock", "user", "access", "pass", "disarm", "arm", "alarm", "security", "unlock", "auth", "entry", "keypad", "door",
                         "master", "admin", "guest", "installer", "duress", "gate", "garage", "hsm", "panel", "safe", "vault"] as Set
    Set hardwarePins = ["led", "gpio", "relay", "io", "digital", "analog", "data", "output", "input", "sensor", "pwm", "signal", "button",
                        "power", "reset", "enable", "interrupt", "irq", "clock", "clk", "sda", "scl", "tx", "rx", "servo", "motor", "trigger", "echo"] as Set
    // A credential word anywhere in the name ("keypadInputPin", "alarmResetCode") outranks a hardware word,
    // except a board word right before the pin ("doorLedPin") or a status or location word before the code
    // ("lockErrorCode", "lockZipCode").
    boolean qualified = words.any { it in pinQualifiers }
    Set boardPins = ["led", "gpio", "relay", "pwm", "servo", "motor", "sda", "scl", "clk", "clock", "irq", "analog", "digital", "tx", "rx", "io"] as Set
    Set statusCodes = ["status", "error", "result", "response", "reason", "fault", "event", "state", "zip", "postal", "country", "area"] as Set
    for (int idx = 0; idx < words.size(); idx++) {
        String w = words[idx]
        String prev = idx > 0 ? words[idx - 1] : null
        String next = idx + 1 < words.size() ? words[idx + 1] : null
        boolean hit = w.contains("password") || w.contains("passwd") || w.contains("passphrase") ||
            w.contains("passcode") || w.contains("pwd") || w.contains("apikey") || w.contains("privatekey") ||
            w.contains("accesskey") || (w.contains("secret") && !w.startsWith("secretar")) ||
            w.endsWith("token") || w.endsWith("tokens") || w.startsWith("credential") || w == "psk" || w == "psw" ||
            // A session cookie or bearer string is a live login ("hubSecurityCookie", "sessionId", "bearerAuth").
            w.endsWith("cookie") || w.endsWith("cookies") || w == "session" || w == "sessions" || w.startsWith("bearer") ||
            // "pass" alone is a password only as the final word ("mqttPass") or split from its
            // own suffix ("passWord"); "passThrough", "passMode", and "byPass" are not.
            (w == "pass" && prev != "by" && (next == null || next in ["word", "phrase", "code", "key"])) ||
            (keyQualifiers.contains(w) && (next == "key" || next == "keys")) ||
            // A PIN, and a code with a credential word or right after "pin" ("userCodes"), within the
            // exceptions above; with no credential word any hardware word frees a pin ("ledPin").
            (w in ["pin", "pins", "pincode", "pincodes"] && (qualified ? !(prev in boardPins) : !(prev in hardwarePins))) ||
            (w in ["code", "codes"] && !(prev in statusCodes) && (qualified || prev in ["pin", "pins"])) ||
            // One-word forms: "userpin", "alarmcode", "HSMPIN".
            _appConfigQualifiedSuffix(w, pinQualifiers)
        if (!hit) continue
        // A metadata word right after the hit ("passwordSet", "tokenCount"); for the two-word
        // "api key" form the metadata word follows "key".
        boolean twoWords = ((next == "key" || next == "keys") && keyQualifiers.contains(w)) || (w in ["pin", "pins"] && next in ["code", "codes"])
        String after = twoWords ? (idx + 2 < words.size() ? words[idx + 2] : null) : next
        if (after != null && metadata.contains(after)) continue
        return true
    }
    return false
}

private boolean _appConfigQualifiedSuffix(String word, Set qualifiers) {
    for (suffix in ["pincodes", "pincode", "pins", "pin", "codes", "code"]) {
        if (word.length() > suffix.length() && word.endsWith(suffix) && word.substring(0, word.length() - suffix.length()) in qualifiers) return true
    }
    return false
}

// redactAccessTokens (Advanced page). Covers the four shapes a token reaches a tool result in:
// an access_token= URL parameter (app page paragraphs), an accessToken/access_token map key
// (app settings and state) or the clientTokens map of per-client tokens, a {name, value} row
// named accessToken (app state, a status list), and that same key inside JSON carried as a
// string (a file read or an exported setting).
private def _redactAccessTokens(value) {
    String marker = _accessTokenRedactedMarker()
    if (value instanceof Map) {
        // A {name, value} row (app state, a status list) carries its key as the row's name.
        boolean tokenRow = value.name?.toString() ==~ /(?i)access_?token/ && value.containsKey('value')
        return value.collectEntries { k, v ->
            // clientTokens (per-client tokens: id -> [label, token]): mask each token, keep the name.
            if (k?.toString() == "clientTokens" && v instanceof Map) {
                return [(k): v.collectEntries { id, c -> [(id): (c instanceof Map) ? c + [token: marker] : marker] }]
            }
            boolean tokenKey = k?.toString() ==~ /(?i)access_?token/ || (tokenRow && k == 'value')
            // A rule's local named accessToken sits in allLocalVars as {type, value}, under the name as its key.
            if (tokenKey && v instanceof Map && v.value instanceof CharSequence) return [(k): v + [value: marker]]
            [(k): (tokenKey && v instanceof CharSequence) ? marker : _redactAccessTokens(v)]
        }
    }
    if (value instanceof List) return value.collect { _redactAccessTokens(it) }
    if (value instanceof CharSequence) {
        String text = value.toString()
        boolean clientTokens = text.contains("clientTokens")
        if (!clientTokens && !text.toLowerCase().contains("access")) return value
        // A value that is exactly the access-token marker (a page scrub runs first) is left whole; any other value is
        // masked whole to the access-token marker, a password marker in it or as all of it included, so a value that only
        // starts with marker text shows nothing after it. A value
        // starting with $ is a Groovy expression in source code (${state.accessToken}), never a token, and masking it
        // would break the source if it were written back. The quotes may be escaped, as in JSON inside a log line.
        String masked = text.replaceAll(/(?i)(access_?token=(?:\\++["'])?+)(?!\*\*\*redacted \(access token\)\*\*\*(?:[&\s"'<>#]|$)|\$)(?:\*\*\*redacted \((?:access token|password)\)\*\*\*|[^&\s"'<>#\\]|\\(?!\\*+["']))++/, '$1' + marker)
                            .replaceAll(/(?i)("access_?token\\*+"\s*:\s*\\*+")[^"\\]*+(?:\\++[^"\\]++)*+(\\*+")/, '$1' + marker + '$2')
        // Once clientTokens appears, every "token" string value in the text is masked: a
        // serialized clientTokens map carries each token under that key, and over-masking is safe.
        return clientTokens ? masked.replaceAll(/("token"\s*:\s*")[^"]*(")/, '$1' + marker + '$2') : masked
    }
    return value
}

// True when a partial-commit loop should pause and hand back a resumable
// in_progress envelope: the elapsed time since request entry (t0) has reached the
// budget for this request's source -- relayBudgetMs over the cloud relay,
// lanBudgetMs (default 0 = off) on LAN. With the LAN knob unset, LAN behaviour is
// byte-identical to the pre-budget shape.
def _timeBudgetExceeded(Long t0) {
    if (t0 == null) return false
    Long budget = _isCloudRequest() ? _relayBudgetMs() : _lanBudgetMs()
    if (budget <= 0) return false
    return (now() - t0) >= budget
}

def _mrtrWorkerSliceBudgetMs() { 120000L }

// Only restart-safe batch boundaries use the worker clock. Inner wizard calls keep
// the request clock absent so a pause cannot split a destructive operation in half.
def _resumableBudgetExceeded(Long requestT0) {
    if (mrtrWorkerSliceStartedAt != null) {
        return now() - mrtrWorkerSliceStartedAt >= _mrtrWorkerSliceBudgetMs()
    }
    return _timeBudgetExceeded(requestT0)
}

// Recovery hints for the responseTooLarge envelope. The default branch gives the narrowing hint to read-only tools and
// gateways and the read-back hint to every other tool; only add a case when those mislead.
def _responseTooLargeSuggestion(String toolName) {
    switch (toolName) {
        case "hub_list_devices":
            return "Narrow with a filter (labelFilter, capabilityFilter, roomFilter, tagFilter, stateFilter), project fields=['id','label',...], or page with cursor and a smaller limit. format='ids' is the cheapest shape."
        case "hub_list_apps":
            return "For scope='instances': set includeHidden=false (the default), narrow via filter (builtin / user / disabled / parents / children), or pass cursor to page through the apps list."
        case "hub_get_app_config":
            return "Omit includeSettings -- Room Lighting / RM 5.1 apps can have 500-1000 settings keys. For multi-page apps, read one page at a time with pageName, chosen from the page.hrefs a page returns. If you only need identity, pass summary=true."
        case "hub_read_file":
            return "This chunk is too large once JSON-escaped: quotes, backslashes, newlines and non-ASCII characters take several bytes each. Call again at the same offset with a smaller length, e.g. 10000."
        case "hub_list_files":
            return "Pagination here is OPT-IN: with no cursor the tool returns the WHOLE listing, so a large File Manager has no natural page break. Re-issue with cursor='' to page through it, or narrow with filter='<substring of the name>'."
        case "hub_get_device_health":
            return "Pass troubleshootingCursor='' to page through the Troubleshooting Center findings, or run fewer probes per call."
        case "hub_get_memory_history":
            return "Pass a smaller limit (e.g. 100). limit=0 returns the entire hub ring buffer which can be thousands of entries."
        case "hub_get_logs":
            return "Narrow with deviceId/appId/level/pattern, set a smaller limit, filter by time window (since/until), or page with a smaller pageSize. With a list of modes, lower pageSize or ask for fewer tabs per call."
        case "hub_export_native_app":
            return "Large app payloads can exceed the inline cap. Pass saveAs=<filename.json> to write the export to the hub File Manager instead of returning it inline."
        case "hub_get_info":
        case "hub_get_metrics":
            return "Hub status payload is unusually large -- consider polling at a lower frequency or fetching a single subsection via the matching sub-tool if available."
        case "hub_report_issue":
            return "Shorten verbatimToolCalls and clientLogs to the failure window or pass includeRawLogs=false, then call again -- the report is rebuilt on every call, nothing is lost."
        case "hub_get_source":
            return "Source file exceeds the inline cap. Use offset/length to read it in chunks, use hub_list_files / hub_read_file via the File Manager bridge, or fetch the source from version control instead."
        case "hub_set_rule":
            return "operation:'read': page one section, args:{sections:['actions'], cursor:'', limit:50}, and follow nextCursor. A create/update/form write was applied before its response was measured: do NOT resend it. Find a created rule with hub_list_rules(labelFilter:<name>); confirm what landed with hub_set_rule(operation:'read', ruleId, args:{sections:[...]}). An update's pre-edit backup, when pre-edit backups are on, is listed by hub_list_backups(scope:'source'). Smaller batches keep write responses under the cap."
        case "hub_get_rule":
            return "For a Rule Machine rule or Button Rule, page one section at a time, localVariables included: sections:['localVariables'], cursor:'', limit:20, then follow nextCursor; a smaller limit returns fewer rows per page, and health returns with every page. A Basic Rule's settings come back whole: read them with hub_get_app_config(appId, includeSettings: true)."
        case "hub_get_visual_rule":
            return "This rule's document is too large to return and has no pages. Open the rule on the hub to read or edit it, or replace it with hub_set_visual_rule. hub_delete_native_app still backs it up."
        case "hub_get_hub_mesh":
            return "Page the shared/linked lists with cursor='' then nextCursor (50 rows of each list per page)."
        default:
            // Write advice for every tool not classified read-only and not a gateway (a gateway name here is a
            // catalog call, which reads), so an unclassified tool errs toward it: telling a read not to repeat is
            // harmless, telling a write to re-issue runs it twice.
            if (!getReadOnlyToolNames().contains(toolName) && !getGatewayConfig().containsKey(toolName)) {
                return "If this call changed the hub, it already ran before its result was measured: success, partial and status, when present, are its outcome (status in_progress: it is still running). Read the target back with the matching hub_get_* or hub_list_* tool to see what landed, instead of repeating the write."
            }
            // A read-only tool here is worth a specific case (a gateway catalog call is not). info level so it only
            // surfaces when log level is elevated for debugging.
            mcpLog("info", "server", "responseTooLarge for tool ${toolName} hit the generic suggestion branch -- consider adding a specific case", null, [details: [tool: toolName]])
            return "Narrow your query (filters, smaller limit, or projection of fields) or pass cursor if this tool supports pagination."
    }
}

// Shared cursor decoder for opt-in tool-level pagination. Cursor is the opaque numeric
// offset returned in a prior call's nextCursor; null/"" means "start at 0". Anything else
// throws IllegalArgumentException so the dispatch layer surfaces an isError validation result. Raw cursor is
// sanitized before being echoed back so a defective client can't pollute the hub log.
def _parseListCursor(cursor, int totalSize, String toolName) {
    if (cursor == null || cursor == "") return 0
    def safeCursor = (cursor?.toString() ?: "").replaceAll(/[\r\n]/, " ").take(80)
    int offset
    try {
        offset = (cursor as String).toInteger()
    } catch (NumberFormatException ignored) {
        throw new IllegalArgumentException("cursor must be the opaque string returned by a prior ${toolName} nextCursor (got: ${safeCursor})")
    }
    if (offset < 0) {
        throw new IllegalArgumentException("cursor ${safeCursor} is out of range (must be >= 0)")
    }
    // offset==0 on an empty list is the well-defined "first page of nothing" case and is
    // allowed; any positive cursor on an empty or fully-paged list is out-of-range. Without
    // the `offset > 0` clause, cursor='999' against an empty list would slip through here
    // and surface as a cryptic IllegalArgumentException from subList(999, 0) downstream.
    if (offset > 0 && offset >= totalSize) {
        throw new IllegalArgumentException("cursor ${safeCursor} is out of range (size=${totalSize}): the list may have changed since the last page. Start again with cursor=''.")
    }
    return offset
}

// Compose cursor decoding + subList + nextCursor into one place so each paginated tool
// is a single call. cursor=null returns the whole list with no nextCursor (the opt-in
// contract: callers who didn't ask for pagination get the legacy shape).
def _paginateList(List fullList, cursor, int pageSize, String toolName) {
    if (cursor == null) return [page: fullList, nextCursor: null]
    int start = _parseListCursor(cursor, fullList.size(), toolName)
    int end = Math.min(start + pageSize, fullList.size())
    return [page: fullList.subList(start, end), nextCursor: end < fullList.size() ? end.toString() : null]
}

// ==================== CATEGORY GATEWAY PROXY ====================
// Domain-named gateways that consolidate lesser-used tools behind a single MCP tool per domain.
// Each gateway: call with no args → catalog of tool schemas; call with tool + args → execute.
// Modeled after ha-mcp PR #637 (category gateway proxy pattern).

// One entry per legacy-engine visibility, so flipping its toggles never serves the other catalog.
private String _toolMetadataKey(String key) { _legacyEngineShown() ? key : key + ":legacyHidden" }

private def _toolMetadataGet(String key) {
    synchronized (TOOL_METADATA_CACHE) { return TOOL_METADATA_CACHE.get(_toolMetadataKey(key)) }
}

// Copies the metadata, leaving out the legacy engine's tools and text while it is hidden. shown is
// passed down because this walks thousands of nodes and a settings read each is slow.
private def _immutableToolMetadata(value, boolean shown) {
    def kept = { shown || !_isLegacyEngineTool(it.toString()) }
    if (value instanceof Map) return value.findAll { k, v -> kept(k) }.collectEntries { k, v -> [(k): _immutableToolMetadata(v, shown)] }.asImmutable()
    if (value instanceof Set) return (value.findAll(kept).collect { _immutableToolMetadata(it, shown) } as Set).asImmutable()
    if (value instanceof List) return value.findAll(kept).collect { _immutableToolMetadata(it, shown) }.asImmutable()
    return value instanceof CharSequence ? _legacyText(value.toString()) : value
}

private def _toolMetadataPut(String cacheKey, value) {
    String key = _toolMetadataKey(cacheKey)
    def immutable = _immutableToolMetadata(value, _legacyEngineShown())
    synchronized (TOOL_METADATA_CACHE) {
        if (!TOOL_METADATA_CACHE.containsKey(key)) TOOL_METADATA_CACHE.put(key, immutable)
        return TOOL_METADATA_CACHE.get(key)
    }
}

def _invalidateToolMetadata() {
    synchronized (TOOL_METADATA_CACHE) { TOOL_METADATA_CACHE.clear() }
}

private String _cleanupFailureDetail(Exception error) {
    // Delegated API calls can wrap the actual storage/scheduler failure without a message.
    return error.message ?: error.cause?.message ?: error.toString()
}

private void _cleanupError(String component, String message) {
    try {
        // Failed cleanup must be visible even at the default error-only threshold.
        mcpLog("error", component, message)
    } catch (Exception loggingErr) {
        // Cold MCP logging accesses durable configuration, which may be the failed store.
        // Native logging is the fallback; diagnostics must not change a committed outcome.
        try { log.error "[${component}] ${message} (MCP logging unavailable: ${_cleanupFailureDetail(loggingErr)})" }
        catch (Exception ignored) { /* Both logging sinks are unavailable; preserve recovery. */ }
    }
}

def _cleanupRetiredToolState() {
    String appKey = _stateOwnerKey()
    synchronized (RETIRED_TOOL_STATE_CLEANED) {
        if (RETIRED_TOOL_STATE_CLEANED.contains(appKey)) return
        def retryAt = RETIRED_TOOL_STATE_RETRY_AT.get(appKey)
        if (retryAt != null && (retryAt as Long) > now()) return
        try {
            ['toolSearchCorpus', 'toolSearchTokens', 'toolSearchCorpusVersion',
             'toolSearchCorpusFingerprint', 'requiredParamsByTool',
             'requiredParamsByToolFingerprint', 'predClearPending', 'hubVarsAppId', 'variableHistory'].each { key ->
                if (atomicState.containsKey(key)) atomicState.remove(key)
                if (state.containsKey(key)) state.remove(key)
            }
            RETIRED_TOOL_STATE_CLEANED.add(appKey)
            RETIRED_TOOL_STATE_RETRY_AT.remove(appKey)
        } catch (Exception e) {
            RETIRED_TOOL_STATE_RETRY_AT.put(appKey, now() + 60000L)
            _cleanupError("server", "Retired tool metadata cleanup deferred for 60 seconds: ${_cleanupFailureDetail(e)}")
        }
    }
}

def getGatewayConfig() {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def cached = _toolMetadataGet("getGatewayConfig")
        if (cached != null) return cached
        // hub_get_rule sits in three gateways; one copy keeps their summary and search keywords in step.
        String getRuleSummary = "Read one Rule Machine rule, Button Rule or Basic Rule without opening its page: its health (broken, broken rows by native id, paused, stopped, private boolean, disabled rows, block structure, live subscription and job counts) and, for a Rule Machine 5.1 rule or Button Rule, its actions, conditions, triggers, expressions, settings and local variables; a Basic Rule's settings. Any other app returns its health alone. Args: ruleId, sections?, cursor?, limit?"
        String getRuleKeywords = "read get show inspect rule machine rule document actions conditions triggers expressions settings local variables allLocalVars broken validate health diagnostic broken trigger broken action stopped paused private boolean disabled actions visual rules builder button controller basic rule classic app validationErrors"
        def built = [
            hub_manage_custom_rules: [
                description: "Legacy MCP custom-rule engine (sandbox rules that fire as installed apps but are NOT visible in Hubitat's RM UI): create, read, update, delete, test, export, import, and clone. Write ops (create/delete/export/import/clone) require the Custom Rule Engine toggle ON in MCP settings; with only read-only access ON, only get/test (and the enabled toggle via update) work. For native Rule Machine rules visible in the hub UI use hub_manage_rule_machine / hub_manage_native_rules_and_apps instead. Read-only views are also in hub_read_rules.",
                tools: ["hub_get_custom_rule", "hub_create_custom_rule", "hub_update_custom_rule", "hub_delete_custom_rule", "hub_test_custom_rule", "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"],
                summaries: [
                    hub_get_custom_rule: "List custom rules (omit ruleId) or get one rule's detail; detailed=true (with ruleId) adds diagnostics. Args: ruleId?, detailed?, cursor?",
                    hub_create_custom_rule: "Create a new MCP custom (sandbox) rule. Args: name, triggers, actions, conditions?, enabled?",
                    hub_update_custom_rule: "Update a custom rule (enabled toggle, or structural changes when the engine toggle is ON). Args: ruleId, enabled?|name?|triggers?|conditions?|actions?",
                    hub_delete_custom_rule: "Permanently delete a custom rule (auto-backs up first). Args: ruleId, confirm=true",
                    hub_test_custom_rule: "Dry-run a custom rule without executing actions. Args: ruleId",
                    hub_export_custom_rule: "Export a custom rule to JSON and save it to the hub File Manager. Args: ruleId, saveAs? (filename)",
                    hub_import_custom_rule: "Import a custom rule from exported JSON (creates a NEW rule, fresh ruleId). Args: exportData (the export OBJECT from hub_export_custom_rule), name? (override), deviceMapping? (remap old->new device IDs for cross-hub import)",
                    hub_clone_custom_rule: "Clone an existing custom rule (starts disabled). Args: ruleId, name? (name for the clone; defaults to 'Copy of <original>')"
                ],
                // BM25 search hints — extra keywords that don't appear in summaries but help discovery
                searchHints: [
                    hub_get_custom_rule: "read fetch inspect list show custom mcp sandbox rule automation diagnostics",
                    hub_create_custom_rule: "add new custom mcp sandbox rule automation",
                    hub_update_custom_rule: "modify edit change enable disable custom mcp sandbox rule automation",
                    hub_delete_custom_rule: "remove automation custom mcp sandbox",
                    hub_test_custom_rule: "simulate preview validate check automation custom",
                    hub_export_custom_rule: "save download share automation custom file manager persist",
                    hub_import_custom_rule: "load upload restore automation custom",
                    hub_clone_custom_rule: "copy duplicate automation custom"
                ]
            ],
            hub_manage_variables: [
                description: "Manage hub variables (every type: Number, Decimal, String, Boolean, DateTime), their connector devices[[LEGACY]], and rule-engine variables[[/LEGACY]]. Full read/write CRUD via the Hub Variable API and the hub's Hub Variables page.",
                tools: ["hub_list_variables", "hub_get_variable", "hub_set_variable", "hub_create_variable", "hub_delete_variable", "hub_create_connector", "hub_delete_connector"],
                summaries: [
                    hub_list_variables: "List all hub variables (with type, connector and Hub Mesh sharing)[[LEGACY]] and rule-engine variables[[/LEGACY]]. Args: type, cursor",
                    hub_get_variable: "Get a variable's value + metadata (type, deviceId, attribute). includeDependents=true also lists the apps that reference a hub variable plus its connector and Hub Mesh details; includeHistory=true adds its changes from the last 24 hours. Other windows: hub_list_device_events(attribute='variable:<name>'), no deviceId/appId. Args: name, includeDependents?, includeHistory?",
                    hub_set_variable: "Set an existing variable's value (the hub checks it against the type), add to a Number/Decimal hub variable, or rename a hub variable.[[LEGACY]] Falls back to rule_engine namespace when no hub var matches.[[/LEGACY]] meshShared shares a hub variable over Hub Mesh. meshSourceHubId + meshSourceName link a linked variable to another source. Args: name, value | increment | newName (+force?) | meshSourceHubId + meshSourceName (+force?), meshShared?",
                    hub_create_variable: "Create a new hub variable, or several at once. Single: name, type (Number|Decimal|String|Boolean|DateTime), value, confirm=true. Bulk: variables=[{name,type,value},...], confirm=true (mutually exclusive with the single form)",
                    hub_delete_variable: "Permanently delete a variable (DESTRUCTIVE — also removes its connector if any). Args: name, confirm=true, [force=true if apps or rules use it]",
                    hub_create_connector: "Create a virtual-device connector for an existing hub variable. connectorType picks a device type the hub offers for it (Number/Decimal: Dimmer|Variable|Volume|ColorTemp|Humidity|Illuminance; default Variable). Args: name, connectorType?, confirm=true",
                    hub_delete_connector: "Remove the connector device for a hub variable (variable itself unchanged). Args: name, confirm=true, [force=true if apps use it]"
                ],
                searchHints: [
                    hub_list_variables: "show all global state connector",
                    hub_get_variable: "read fetch lookup global state which apps use reference depend on dependents consumers in use before rename delete history changes",
                    hub_set_variable: "write update change store global state increment add subtract counter rename",
                    hub_create_variable: "add new hub variable global",
                    hub_delete_variable: "remove drop destroy purge cleanup orphan stranded BAT_ stale variable",
                    hub_create_connector: "expose hub variable as virtual device switch dimmer",
                    hub_delete_connector: "unlink delete connector device variable"
                ]
            ],
            hub_manage_rooms: [
                description: "Manage hub rooms by id: list, read one, create, rename or set a room's devices, and delete. Reads are also in hub_read_rooms.",
                tools: ["hub_list_rooms", "hub_get_room", "hub_create_room", "hub_delete_room", "hub_update_room"],
                summaries: [
                    hub_list_rooms: "List rooms (id, name, device ids). Args: cursor?",
                    hub_get_room: "Read one room's devices and their current states. Args: roomId",
                    hub_create_room: "Create a room, optionally with devices. Args: name, deviceIds?, confirm=true",
                    hub_delete_room: "Permanently delete a room; its devices become unassigned. Args: roomId, confirm=true",
                    hub_update_room: "Rename a room and/or replace its full device list. Args: roomId, name?, deviceIds?, confirm=true"
                ],
                searchHints: [
                    hub_list_rooms: "show all locations areas groups",
                    hub_get_room: "view read one location area group room devices states",
                    hub_create_room: "add new location area group",
                    hub_delete_room: "remove location area group",
                    hub_update_room: "change rename name move assign unassign devices location area group"
                ]
            ],
            // Option A: Virtual device tools moved to core tools/list (full inputSchema visible)
            // manage_hub_info dissolved — zwave/zigbee moved to hub_manage_diagnostics; the update-status read folded into hub_get_info (includeAppUpdate) and the firmware INSTALL is the core hub_update_firmware
            // hub_create_backup promoted to core; the old hub_call_zwave_repair was absorbed into hub_call_zwave (hub_manage_radio)
            hub_manage_destructive_ops: [
                description: "DESTRUCTIVE hub operations: reboot, shutdown, permanent device deletion, radio network/fabric resets + firmware flashes, network disconnects, and cloud-controller disable. All operations are irreversible or cause significant downtime — confirm with user first.",
                tools: ["hub_reboot", "hub_shutdown", "hub_delete_device", "hub_call_destructive_ops"],
                summaries: [
                    hub_reboot: "Reboot the hub (DISRUPTIVE, 1-3 min downtime), optionally rebuilding the database or purging past logs. To install a pending hub firmware update instead, use hub_update_firmware. Args: confirm=true, rebuildDatabase, purgeLogs",
                    hub_shutdown: "Power OFF the hub (EXTREME, requires physical restart). Args: confirm=true",
                    hub_delete_device: "Permanently delete any device (MOST DESTRUCTIVE, no undo). Args: deviceId, review? (warnings only), acknowledgeAppsUsing?, confirm=true",
                    hub_call_destructive_ops: "Destructive ops by target: radio reset/firmware (target=zwave|zigbee|matter), network disconnect (target=network, disconnect_wifi|disconnect_ethernet), or cloud controller disable/enable (target=cloud). Args: target, action, confirm=true"
                ],
                searchHints: [
                    hub_reboot: "restart reset power cycle boot rebuild database purge delete past logs",
                    hub_shutdown: "power off turn off stop halt",
                    hub_delete_device: "remove ghost orphan zwave zigbee stuck failed pairing",
                    hub_call_destructive_ops: "reset wipe zwave zigbee matter network fabric exclude all firmware flash chip radio ota brick factory disconnect wifi ethernet cloud disable alexa google dashboard subscription"
                ]
            ],
            hub_read_apps_code: [
                description: "Read-only inspection of installed apps, drivers, libraries, code bundles, code backups, and HPM packages: list apps (by code type or running instance), list drivers, view Groovy source, list installed bundles, browse code backups, inspect an installed app's config/pages, and list HPM-tracked packages. All operations are read-only; writes live in hub_manage_code.",
                tools: ["hub_list_apps", "hub_list_drivers", "hub_get_source", "hub_list_libraries", "hub_list_bundles", "hub_list_backups", "hub_get_backup", "hub_get_app_config", "hub_list_hpm_packages"],
                summaries: [
                    hub_list_apps: "List installed apps. scope='types' (all app TYPES: community + built-in, each with its menu tab) or 'instances' (running apps with parent/child tree). filter and includeHidden are for 'instances' only. Args: scope, filter?, nameFilter?, includeHidden?, cursor?",
                    hub_list_drivers: "List device driver types. include='user' (default) = user-installed; include='all' = full catalog (system+virtual+user), paged 50 at a time, each id usable with hub_create_device. Args: include?, nameFilter?, cursor?",
                    hub_get_source: "Get app/driver/library Groovy source with its version, read in chunks. Built-in apps and drivers have none. Args: type (app|driver|library), id, offset?, length?",
                    hub_list_libraries: "List installed Groovy libraries (id, name, namespace, version, usedByAppTypes, usedByDeviceTypes). Pair with hub_get_source(type='library', id) to read source. Args: cursor?",
                    hub_list_bundles: "List installed code bundles (the Bundle-Manager containers HPM delivers code in; distinct from Libraries Code). Returns id, name, namespace, sourceUrl, the code ids it stored (codeIds) and a contains summary of their names. Find a bundle id for hub_delete_bundle/hub_export_bundle. Args: cursor?",
                    hub_list_backups: "List backups. scope=source (code) | hub_local | hub_cloud | hub | all (hub scopes also return the automatic-backup schedule and network-share settings). Args: scope?, cursor?",
                    hub_get_backup: "Get source from a backup. Args: backupKey",
                    hub_get_app_config: "Read an installed app's configuration page (sections, inputs, current values), its form controls and the pages it links to (page.hrefs). Works for Rule Machine, Room Lighting, Basic Rules, HPM, etc. includeStatus adds the app's state, subscriptions and scheduled jobs. Args: appId, pageName?, includeSettings?, includeStatus?, summary?",
                    hub_list_hpm_packages: "List all HPM-tracked packages (name, version, beta flag, apps, drivers, files). includeDrift=true surfaces missing-required/orphan components. Args: hpmAppId?, includeDrift?, packageFilter?"
                ],
                searchHints: [
                    hub_list_apps: "show installed applications integrations apps list code types running instances builtin user parent child tree",
                    hub_list_drivers: "show installed device handlers types driver catalog built-in system virtual user deviceTypeId include all create device",
                    hub_get_source: "view read application driver library groovy code namespace include",
                    hub_list_libraries: "list show installed groovy libraries code namespace include shared modules discover library id",
                    hub_list_bundles: "list show installed bundles bundle manager hpm package zip containers code delivery discover bundle id apps drivers libraries",
                    hub_list_backups: "list show backups code source whole hub database local cloud full backup restore points schedule frequency automatic daily time when backups run network share smb nas",
                    hub_get_backup: "view read saved previous version revision",
                    hub_get_app_config: "read inspect app configuration page settings inputs values rule machine room lighting hpm mode manager page names sub-pages pageName multi-page navigation discover hrefs buttons controls disabled actions",
                    hub_list_hpm_packages: "package manager HPM tracked installed manifest version inventory community apps drivers drift orphan missing required"
                ]
            ],
            hub_manage_backup: [
                description: "Hub-database backup management plus source-code backup restore: list/restore/delete local + cloud whole-hub backups, restore an uploaded external backup, and restore source-code backups. Creating a backup and setting the automatic-backup schedule is the core hub_create_backup tool (kept top-level as the pre-flight for destructive ops); hub_list_backups (hub scopes) reports the current schedule. Hub-DB restore/delete are destructive — a hub-DB restore REBOOTS the hub — and need confirm + a recent backup. The read tools (hub_list_backups/hub_get_backup) are also in hub_read_apps_code.",
                tools: ["hub_list_backups", "hub_get_backup", "hub_restore_backup", "hub_delete_backup"],
                summaries: [
                    hub_list_backups: "List backups. scope=source (code) | hub_local | hub_cloud | hub | all (hub scopes also return the automatic-backup schedule and network-share settings). Args: scope?, cursor?",
                    hub_get_backup: "Get source from a code backup. Args: backupKey",
                    hub_restore_backup: "Restore a code/rule backup (scope=source + backupKey), an edited rule snapshot (scope=source + sourceFile), or the whole hub DB (hub_local + fileName | hub_cloud + cloudBackupPassword | hub_uploaded + backupUrl -- REBOOTS). Args: scope?, backupKey?/sourceFile?/fileName?/cloudBackupPassword?/backupUrl?, fullRestore?, confirm",
                    hub_delete_backup: "Delete a whole-hub DB backup. Args: location (local|cloud), fileName?/path?, confirm"
                ],
                searchHints: [
                    hub_list_backups: "list show backups code source whole hub database local cloud full backup restore points schedule frequency automatic daily time when backups run network share smb nas",
                    hub_get_backup: "view read saved previous version revision source",
                    hub_restore_backup: "restore revert roll back code rule whole hub database full backup radios files disaster recovery migration upload reboot",
                    hub_delete_backup: "delete remove prune hub database backup local cloud free space recovery point"
                ]
            ],
            hub_manage_code: [
                description: "Install, update, and delete hub apps, drivers, libraries, and code bundles (install/delete/export). All operations modify hub code and require Write master. Read-only counterparts (hub_get_source, list_*) live in the hub_read_apps_code gateway.",
                tools: ["hub_create_app", "hub_create_driver", "hub_update_app", "hub_update_driver", "hub_delete_item", "hub_create_library", "hub_update_library", "hub_install_bundle", "hub_delete_bundle", "hub_export_bundle"],
                summaries: [
                    hub_create_app: "Install new app code (source|sourceFile|importUrl), OR with codeAppId=<id> create a running instance from already-installed code (mutually exclusive). To save context prefer importUrl (hub fetches the source itself) or hub_write_file + sourceFile; inline source for stubs only. confirm=true",
                    hub_create_driver: "Install new driver. To save context prefer importUrl (hub fetches the source) or hub_write_file + sourceFile; inline source for stubs only. For 1: source|sourceFile|importUrl. For >1: USE BULK (single round-trip: installs=[{source|sourceFile|importUrl},...]). confirm=true",
                    hub_update_app: "Modify existing app code (CRITICAL), and/or enable OAuth on it. To save context prefer importUrl (hub fetches the source itself) or hub_write_file + sourceFile over inline source. Args: appId, source|sourceFile|importUrl|resave, oauth ({enabled,clientId?,clientSecret?,refreshSecret?} -- enable/configure OAuth, returns the clientId/secret), confirm=true",
                    hub_update_driver: "Modify existing driver code (CRITICAL). For 1 driver: driverId+source|sourceFile|importUrl|resave. For >1 drivers: USE BULK (single round-trip: updates=[{driverId,sourceFile|importUrl},...]). To save context prefer importUrl (hub fetches) or hub_write_file + sourceFile over inline. confirm=true",
                    hub_delete_item: "Permanently delete an app/driver/library (DESTRUCTIVE, auto-backs up). Args: type (app|driver|library), itemId, confirm=true",
                    hub_create_library: "Install new Groovy library (#include namespace.Name). To save context prefer importUrl (hub fetches the source) or hub_write_file + sourceFile; inline source for stubs only. Args: source|sourceFile|importUrl, confirm=true",
                    hub_update_library: "Modify existing library code. To save context prefer importUrl (hub fetches) or hub_write_file + sourceFile over inline. Args: libraryId, source|sourceFile|importUrl|resave, confirm=true",
                    hub_install_bundle: "Install a code bundle (.zip) from a URL the way HPM does (hub fetches+unpacks into Libraries/Apps/Drivers Code); returns the new bundleId. Args: importUrl (zip), installer?, confirm=true",
                    hub_delete_bundle: "Delete an installed code bundle by id (DESTRUCTIVE). Its code stays in Code unless deleteCode=true (each item backed up first; in-use code is kept, listed in codeKept). Args: bundleId (from hub_list_bundles), deleteCode?, confirm=true",
                    hub_export_bundle: "Export an installed bundle's .zip to the File Manager (downloadable at /local/<file>). Args: bundleId (from hub_list_bundles), saveAs?"
                ],
                searchHints: [
                    hub_create_app: "add new application integration groovy",
                    hub_create_driver: "add new device handler type groovy",
                    hub_update_app: "modify change edit application groovy push deploy oauth enable client id secret access token endpoint",
                    hub_update_driver: "modify change edit device handler type groovy push deploy",
                    hub_delete_item: "remove uninstall application integration device handler driver type groovy library shared",
                    hub_create_library: "add new shared groovy library include namespace",
                    hub_update_library: "modify change edit groovy library shared code push deploy",
                    hub_install_bundle: "install bundle zip package hpm hubitat package manager uploadZipFromUrl library delivery deploy code",
                    hub_delete_bundle: "delete remove uninstall bundle container bundle manager code zip package by id delivered apps drivers libraries deleteCode",
                    hub_export_bundle: "export download save bundle zip to file manager backup copy archive container"
                ]
            ],
            // Option B: manage_logs_diagnostics split into logs + diagnostics
            hub_manage_logs: [
                description: "The hub's Logs page and MCP log settings: log history, device/app runtime stats, cloud calls, location and hub events, scheduled and running jobs, hub actions, the MCP log, deleting past logs, scheduled jobs and runtime stats, and the MCP log level. (Device and app event history: use hub_list_device_events.)",
                tools: ["hub_get_logs", "hub_delete_logs", "hub_set_log_level"],
                summaries: [
                    hub_get_logs: "Read Logs page tabs or the MCP log. Args: mode (one tab or a list: past default, devices, apps, cloudCalls, locationEvents, hubEvents, scheduledJobs, runningJobs, hubActions, mcp, status), level or minLevel, summary, fresh, deviceId|appId, pattern/patterns, since/until, sortBy (devices/apps only), limit, cursor, pageSize (50 per tab when several are listed); each mode takes its own subset",
                    hub_delete_logs: "Clear the MCP log, delete the hub's past logs (no new rows until a reboot, and the MCP log, rebuilt from the past log, loses every entry written before that reboot: those from before the last app update or reboot at its next read, if not read since, and the rest at the next one; hub_reboot(confirm=true, purgeLogs=true) clears them and keeps logging), delete one scheduled job or every job of one app or device, or reset the hub's app runtime statistics (the per-app load limiter's busy counter) or device runtime statistics. Args: mode (mcp|past|scheduledJobs|appRuntimeStats|deviceRuntimeStats), jobId|appId|deviceId, confirm",
                    hub_set_log_level: "Set minimum log level threshold. Args: level (debug/info/warn/error)"
                ],
                searchHints: [
                    hub_get_logs: "errors warnings severity count summary fresh trace syslog recent device app regex time window since until performance stats slow cpu busy hog state size cloud calls location events mode hsm hub events reboot low memory scheduled jobs cron timer recurring running hub actions mcp internal status",
                    hub_delete_logs: "wipe reset clear mcp log past logs erase history remove cancel unschedule scheduled job timer all jobs of an app device runtime stats busy excessive hub load limiter",
                    hub_set_log_level: "verbosity debug trace quiet"
                ]
            ],
            hub_manage_diagnostics: [
                description: "Health monitoring, diagnostics, and radio details: hub metrics, memory history, garbage collection, device health, radio info[[LEGACY]], and state snapshots[[/LEGACY]]. (Z-Wave/Zigbee/Matter radio writes — repair, inclusion, config, reset — live in hub_manage_radio.[[LEGACY]] Custom-rule diagnostics: use hub_get_custom_rule with detailed=true.[[/LEGACY]])",
                tools: ["hub_get_metrics", "hub_get_memory_history", "hub_call_gc", "hub_get_device_health", "hub_get_radio_details", "hub_list_captured_states", "hub_delete_captured_state"],
                summaries: [
                    hub_get_metrics: "Get hub metrics (memory, CPU load, temp, DB) with CSV trend history + the hub's own health alerts (radio offline, backup failures, low memory, DB bloat, safeMode). Read-only by default; recordSnapshot=true also persists a snapshot. Args: recordSnapshot, trendPoints, includeTableRowCounts",
                    hub_get_memory_history: "Get free OS memory and CPU load history. Returns most recent entries with summary stats. Args: limit (default 100, 0 for all). Requires Read master",
                    hub_call_gc: "Force a Java garbage collection. Returns the hub's answer; freeJavaKB in hub_get_memory_history shows the effect. Requires the Write master",
                    hub_get_device_health: "Read the hub Troubleshooting Center findings (silent devices, low battery, weak signal); run network diagnostics: ICMP-ping arbitrary IPs (router, NAS, server), ping the default gateway, traceroute to one IPv4, WAN download speedtest; and/or blink the hub identify-LED. Stale devices: hub_list_devices(staleHours). Args: pingHosts (max 5 IPv4), pingCount (1-5), pingGateway (bool), tracerouteHost (IPv4), speedtest (bool), identifyHub, includeTroubleshooting, resolvedSinceHours, troubleshootingCursor",
                    hub_get_radio_details: "Z-Wave/Zigbee/Matter radio info + the read-only radio surface (topology, per-node state, status pollers, channel scan, SmartStart, firmware lists, Zigbee last-message times, Z-Wave backup jobs, Matter Wi-Fi). Args: radio (zwave|zigbee|matter, omit for Z-Wave+Zigbee), nodeId?, includeTopology/includeStatus/includeLogs/includeChannelScan/includeSmartStart/includeFirmware/includeDevices?, backupJobId?. Requires Read master",
                    hub_list_captured_states: "List saved device state snapshots",
                    hub_delete_captured_state: "Delete a captured state by stateId, or ALL captured states when stateId is omitted. Args: stateId (optional)"
                ],
                searchHints: [
                    hub_get_metrics: "temperature database size trending monitoring over time health alerts safe mode radio offline backup failed low memory",
                    hub_get_memory_history: "ram free used leak trending over time java heap nio",
                    hub_call_gc: "gc garbage collection free reclaim ram cleanup java heap memory",
                    hub_get_device_health: "silent offline dead unresponsive battery not reporting ping icmp reachable network ip lan host router default gateway traceroute route hops speedtest bandwidth wan download internet speed identify led blink locate physical hub troubleshooting center reliability check-in findings low battery radio unhealthy",
                    hub_get_radio_details: "zwave zigbee matter thread fabric mesh network frequency firmware 908mhz 700 800 series channel pan coordinator 2400mhz radio commissioned node topology smartstart status zwave js interview last message wifi backup job",
                    hub_list_captured_states: "saved snapshot bookmark remember device values",
                    hub_delete_captured_state: "remove delete clear saved snapshot bookmark all"
                ]
            ],
            hub_manage_radio: [
                description: "Manage the Z-Wave, Zigbee, and Matter radios: configure (enable/disable, region, channel, power, Z-Wave JS stack) and run lifecycle operations (repair, inclusion/exclusion, node maintenance, replace/remove, Z-Wave JS re-interview/link test/CC commands, Z-Wave network backup and import, Zigbee reboot/rebuild/scan, Matter pair/cancel/window). Reads live in hub_get_radio_details (also in hub_read_diagnostics). DESTRUCTIVE resets + firmware flashes live in hub_manage_destructive_ops (hub_call_destructive_ops).",
                tools: ["hub_get_radio_details", "hub_set_zwave", "hub_set_zigbee", "hub_call_zwave", "hub_call_zigbee", "hub_call_matter"],
                summaries: [
                    hub_get_radio_details: "Z-Wave/Zigbee/Matter radio info + read-only radio surface (topology, per-node state, status pollers, channel scan, SmartStart, firmware lists, Zigbee last-message times, Z-Wave backup jobs, Matter Wi-Fi). Args: radio?, nodeId?, includeTopology/includeStatus/includeLogs/includeChannelScan/includeSmartStart/includeFirmware/includeDevices?, backupJobId?",
                    hub_set_zwave: "Configure the Z-Wave radio: enable/disable, region, long-range channel, or switch the stack to/from Z-Wave JS (reboots). Args: enabled?, region?, longRangeChannel?, zwaveJs?, confirm (to disable or switch stacks)",
                    hub_set_zigbee: "Configure the Zigbee radio (idempotent): enable/disable, channel + power, radio settings (rebuild-on-reboot, ping-inactive), per-device keep-alive ping. Args: enabled?, channel?, powerLevel?, rebuildOnReboot?, pingInactive?, pingDevice?, confirm (to disable)",
                    hub_call_zwave: "Z-Wave lifecycle ops. Args: action (repair_start/cancel, repair_node, inclusion_start/stop, grant_keys/grant_code, exclusion_start/stop ⚠️, node_refresh/rediscover/reinitialize, refresh_stats, node_replace, node_replace_stop, node_remove ⚠️, antenna_test_start/continue, smartstart_delete; Z-Wave JS: reinterview, link_test_start/stop, cc_command ⚠️, local_backup_create/download/import/keys), nodeId? (per-node), confirm (exclusion_start/node_remove/link_test_start/cc_command/local_backup_download/local_backup_import)",
                    hub_call_zigbee: "Zigbee ops. Args: action (radio_reboot, rebuild_network, channel_scan)",
                    hub_call_matter: "Matter ops. Args: action (enable/disable — needs hub reboot, pair, cancel_pair, open_pairing_window), setupCode? + wifiSsid?/wifiPassword? (pair), nodeId? (cancel_pair/open_pairing_window), confirm (disable)"
                ],
                searchHints: [
                    hub_get_radio_details: "zwave zigbee matter thread fabric mesh network firmware channel pan coordinator radio commissioned node topology smartstart status read zwave js interview last message stale wifi backup job",
                    hub_set_zwave: "zwave radio enable disable turn on off region rf frequency long range channel configure settings zwave js stack switch legacy",
                    hub_set_zigbee: "zigbee radio enable disable turn on off channel power level transmit configure settings idempotent rebuild reboot ping inactive keep-alive device",
                    hub_call_zwave: "zwave repair heal rebuild mesh include pair join exclude unpair remove failed node refresh rediscover reinitialize reinit replace stop abort antenna test smartstart s2 dsk security grant secure reinterview link reliability command class backup restore import nvm keys",
                    hub_call_zigbee: "zigbee reboot restart radio rebuild network mesh channel scan energy",
                    hub_call_matter: "matter enable disable thread pair commission setup code wifi network credentials cancel pairing open pairing window share fabric node"
                ]
            ],
            hub_manage_files: [
                description: "Manage hub File Manager: list, read, write, and delete files stored on the hub.",
                tools: ["hub_list_files", "hub_read_file", "hub_write_file", "hub_delete_file"],
                summaries: [
                    hub_list_files: "List files and subfolders in File Manager (names, sizes, download base, free space). Args: filter, folder, cursor",
                    hub_read_file: "Read file content. Args: fileName, offset, length",
                    hub_write_file: "Write file to File Manager. Args: fileName, content, confirm=true",
                    hub_delete_file: "Delete file from File Manager (takes a backup copy to <name>_backup_<ts> first when possible; none for a file that is itself a backup). Args: fileName, confirm=true"
                ],
                searchHints: [
                    hub_list_files: "show uploaded stored csv json text data filter search name substring backup",
                    hub_read_file: "view open contents download stored data",
                    hub_write_file: "upload save store create csv json text data",
                    hub_delete_file: "remove clean up stored data"
                ]
            ],
            hub_read_diagnostics: [
                description: "Read-only hub health, logs, and diagnostics: the Logs page (log history, runtime stats, cloud calls, location and hub events, jobs, hub actions), the MCP log, hub metrics, free-memory/CPU history, device health (Troubleshooting Center findings, network probes), Z-Wave/Zigbee radio details[[LEGACY]], and saved state snapshots[[/LEGACY]]. All operations are read-only; the matching writes live in hub_manage_logs (clear the MCP log, delete the past logs, delete one scheduled job or every job of one app or device, reset the app or device runtime statistics, set the log level) and hub_manage_diagnostics (gc[[LEGACY]], delete state snapshots[[/LEGACY]]); radio writes such as Z-Wave repair live in hub_manage_radio.",
                tools: ["hub_get_logs", "hub_get_metrics", "hub_get_memory_history", "hub_get_device_health", "hub_get_radio_details", "hub_list_captured_states"],
                summaries: [
                    hub_get_logs: "Read Logs page tabs or the MCP log. Args: mode (one tab or a list: past default, devices, apps, cloudCalls, locationEvents, hubEvents, scheduledJobs, runningJobs, hubActions, mcp, status), level or minLevel, summary, fresh, deviceId|appId, pattern/patterns, since/until, sortBy (devices/apps only), limit, cursor, pageSize (50 per tab when several are listed); each mode takes its own subset",
                    hub_get_metrics: "Get hub metrics (memory, CPU load, temp, DB) with CSV trend history + the hub's own health alerts (radio offline, backup failures, low memory, DB bloat, safeMode). Read-only by default; pass recordSnapshot=true to also append a snapshot to the File Manager. Args: recordSnapshot?, trendPoints?, includeTableRowCounts?",
                    hub_get_memory_history: "Get free OS memory and CPU load history with summary stats. Args: limit",
                    hub_get_device_health: "Read the hub Troubleshooting Center findings (silent devices, low battery, weak signal); run network diagnostics (ICMP-ping arbitrary IPs or the default gateway, traceroute to one IPv4, WAN download speedtest); and/or blink the hub identify-LED. Stale devices: hub_list_devices(staleHours). Args: pingHosts, pingCount, pingGateway, tracerouteHost, speedtest, identifyHub, includeTroubleshooting, resolvedSinceHours, troubleshootingCursor",
                    hub_get_radio_details: "Z-Wave and/or Zigbee radio info (firmware, channel, PAN/home ID, device count), or Matter fabric/device details. Args: radio (zwave|zigbee|matter, omit for Z-Wave+Zigbee)",
                    hub_list_captured_states: "List saved device state snapshots"
                ],
                searchHints: [
                    hub_get_logs: "errors warnings messages trace syslog output recent latest device app scope regex pattern filter time window since until performance stats slow cpu busy hog state size cloud calls location events mode hsm hub events reboot low memory scheduled jobs cron timer recurring running next hub actions",
                    hub_get_metrics: "temperature database size trending monitoring memory over time snapshot history health alerts safe mode radio offline backup failed weak mesh",
                    hub_get_memory_history: "ram free used leak trending over time java heap nio",
                    hub_get_device_health: "silent offline dead unresponsive battery not reporting ping icmp reachable network ip lan host router default gateway traceroute route hops speedtest bandwidth wan download internet speed identify led blink locate troubleshooting center reliability check-in findings low battery radio unhealthy",
                    hub_get_radio_details: "zwave zigbee matter thread fabric mesh network frequency firmware channel pan coordinator radio commissioned node",
                    hub_list_captured_states: "saved snapshot bookmark remember device values"
                ]
            ],
            hub_read_rules: [
                description: "Read-only inspection of automation rules: [[LEGACY]]list/inspect MCP custom rules (legacy engine), [[/LEGACY]]list native Rule Machine rules and Visual Rules + check rule health, and read Visual Rules Builder rules. All operations are read-only; rule writes live in [[LEGACY]]hub_manage_custom_rules, [[/LEGACY]]hub_manage_rule_machine, and hub_manage_native_rules_and_apps.",
                tools: ["hub_get_custom_rule", "hub_test_custom_rule", "hub_list_rules", "hub_get_rule", "hub_get_visual_rule"],
                summaries: [

                    hub_get_custom_rule: "List MCP custom rules (omit ruleId) or get one rule's detail; detailed=true (with ruleId) adds diagnostics. Args: ruleId?, detailed?, cursor?",
                    hub_test_custom_rule: "Dry-run an MCP custom rule without executing actions. Args: ruleId",
                    hub_list_rules: "List the Rule Machine 5.x rules and Visual Rules with IDs, labels, kind and status. Button Rules are listed by hub_list_apps",
                    hub_get_rule: getRuleSummary,
                    hub_get_visual_rule: "Read one Visual Rules Builder rule: name, paused, activation and its JSON document. Args: ruleId, includeRuleApps?"
                ],
                searchHints: [

                    hub_get_custom_rule: "read fetch inspect list show custom mcp sandbox rule automation diagnostics",
                    hub_test_custom_rule: "simulate preview validate check automation custom dry run",
                    hub_list_rules: "rule machine rules visual rule native builtin automation list enumerate",
                    hub_get_rule: getRuleKeywords,
                    hub_get_visual_rule: "visual rules builder VRB read show inspect automation json definition when then else nodes graph activated validation"
                ]
            ],
            hub_manage_native_rules_and_apps: [
                description: "Native app lifecycle and Rule Machine control. Use hub_set_rule for native RM read/create/update/form operations, and the dedicated tools to delete/clone/export/import apps or run/pause rules. Confirmed writes require a recent hub backup; inspect partial outcomes and native health before retrying. hub_set_native_app creates, updates and drives the forms of every other classic app.",
                tools: ["hub_set_native_app", "hub_set_rule", "hub_list_rules", "hub_call_rule", "hub_set_rule_private_boolean", "hub_set_app_disabled", "hub_delete_native_app", "hub_clone_native_app", "hub_export_native_app", "hub_import_native_app", "hub_get_rule"],
                summaries: [
                    hub_set_rule: "Read, create, update or use native Rule Machine forms. Args: operation?, ruleId?, args?, confirm?. Omit operation for help; unconfirmed writes return schemas.",

                    hub_list_rules: "List the Rule Machine 5.x rules and Visual Rules with IDs, labels, kind and status. Button Rules are listed by hub_list_apps",
                    hub_call_rule: "Run the actions of one or more rules, or stop, start, pause or resume them, through each rule's own page buttons (a Visual Rule: actions, pause and resume). Args: ruleId (id or array of ids), action (actions/stop/start/pause/resume, required)",
                    hub_set_rule_private_boolean: "Set the private boolean of one or more Rule Machine rules or Button Rules. Args: ruleId (id or array of ids), value (bool)",
                    hub_set_native_app: "Create, update or drive the native forms of classic apps (Room Lighting, Button Controller and Button Rule, Basic Rule, Notifier, Groups and Scenes, Thermostat Scheduler and Controller, user and community apps). Args: operation?, appId?, args?, confirm?. Omit operation for help; unconfirmed writes return schemas. Rule Machine rules use hub_set_rule.",
                    hub_delete_native_app: "Delete any classic native app and Visual Rules (refuses one with child apps or devices unless force=true). Auto-backs-up first. Args: appId, force (opt), confirm",
                    hub_set_app_disabled: "Enable or disable any installed app without deleting it (reversible red-X). Args: appId, disabled (bool). Read-back verified. For RM rules prefer hub_call_rule pause/resume.",
                    hub_clone_native_app: "Clone an existing rule/app via Hubitat's first-party appCloner (deep: child apps and pause state copy too, so a clone of an ACTIVE or stopped rule lands running). Cheaper than rebuilding from scratch via the wizard. Args: appId (alias sourceAppId), newName (opt), stageDisabled (opt: disable clone + every descendant immediately), confirm. Returns newAppId.",
                    hub_export_native_app: "Export a rule/app to its canonical JSON shape via Hubitat's first-party appCloner. Args: appId (alias sourceAppId), saveAs (opt File Manager filename). Returns the JSON content (and writes to File Manager if saveAs given).",
                    hub_import_native_app: "Create a new rule/app from a previously-exported JSON via Hubitat's first-party appCloner (pause state is kept, so an import of an ACTIVE or stopped rule lands running). Args: jsonContent | fromFile, parentHintAppId (existing rule under the parent you expect; the hub places the copy by its app type), newName (opt), stageDisabled (opt: disable import + every descendant immediately), confirm. Returns newAppId.",
                    hub_get_rule: getRuleSummary
                ],
                searchHints: [
                    hub_set_rule: "Read, create, update or use native Rule Machine forms. Args: operation?, ruleId?, args?, confirm?. Omit operation for help; unconfirmed writes return schemas.",

                    hub_list_rules: "rule machine rules visual rule native builtin automation list enumerate",
                    hub_call_rule: "trigger fire execute run actions stop start pause resume unpause native rule machine rule visual rule",
                    hub_set_rule_private_boolean: "private boolean flag rule machine rule condition",
                    hub_set_native_app: "create edit update modify change configure native classic app room lighting button controller button rule notifier groups scenes basic rule thermostat user community smartapp settings fields form page button",
                    hub_delete_native_app: "remove delete destroy native rule machine room lighting button controller basic rule notifier app",
                    hub_set_app_disabled: "disable enable pause stop park red-x toggle installed app room lighting notifier groups scenes without deleting reversible",
                    hub_clone_native_app: "copy duplicate clone existing rule app appCloner template surgical edit",
                    hub_export_native_app: "export serialize download rule app json appCloner backup transfer canonical shape",
                    hub_import_native_app: "import restore upload create rule app from json appCloner backup transfer round trip",
                    hub_get_rule: getRuleKeywords
                ]
            ],
            hub_manage_mcp: [
                description: "Developer Mode self-administration: tools that let an LLM agent or CI/CD pipeline manage the MCP rule app's own configuration, scope, and operational state without manual UI intervention. Requires `enableDeveloperMode` toggle in the MCP rule app settings (default OFF). Each write is logged at WARN level for audit. Covers self-settings including the device-access scope (selectedDevices); additional self-admin tools (true Hub Variables namespace support, artifact cleanup) are planned as follow-ups under the same toggle.",
                tools: ["hub_update_mcp_settings"],
                summaries: [
                    hub_update_mcp_settings: "Update one or more of the MCP rule app's own settings (toggles, log level, tuning params, and the device-access scope selectedDevices), or manage per-client access tokens. Args: settings (map of key→value) | clientToken {action, clientId?, label?, access?}, confirm=true. Allowlist-gated; selectedDevices ids validated atomically."
                ],
                searchHints: [
                    hub_update_mcp_settings: "self-admin developer mode per-client access token client token create revoke rotate grant narrow tools toggle setting log level tuning [[LEGACY]]loopGuard maxCapturedStates [[/LEGACY]]enableRead [[LEGACY]]enableCustomRuleEngine [[/LEGACY]]useGateways gateway mode consolidate flat tools ci automation enableMandatoryBPS best practice acknowledgment gate device access scope authorize selectedDevices grant revoke replace which devices mcp server can see control authorization lockout bypassDeviceAllowlist bypass device allowlist reach every any device on hub ignore selection unlisted device full hub access enableLocalAccess enableCloudAccess local cloud remote LAN endpoint access disable block connection"
                ]
            ],
            hub_read_devices: [
                description: "Read-only device inspection: list devices with current states; inspect one device in summary, configuration, or sectioned details mode; wait for an attribute to reach a value on one device or several; read device/location event history; search Hubitat's compatible-device catalog; and read Hub Mesh (hub-to-hub device/variable sharing between Hubitat hubs on the LAN). All operations are read-only; device commands, updates, and Hub Mesh writes live in hub_manage_devices.",
                tools: ["hub_list_devices", "hub_get_device", "hub_list_device_events", "hub_get_compatible_devices", "hub_get_hub_mesh"],
                summaries: [
                    hub_list_devices: "List devices with current states from the hub's Devices page; format='context' = plain-text house snapshot (mode + one line per device). Args: scope? (authorized/all/owned), format? (summary/detailed/ids/context), labelFilter?, capabilityFilter?, roomFilter?, tagFilter?, disabled?, staleHours?, changedSince?, stateFilter?, attributeNames?, fields?, limit?, cursor?, deviceIds?, waitFor? (needs deviceIds, max 20: block until an attribute matches, mode any/all)",
                    hub_get_device: "Inspect one device. Args: deviceId, mode? (summary/configuration/details), sections? (details mode), fields? (configuration/details field selector), cursor? (continue one oversized scalar), dependentsCursor? (page relationships.appsUsing), waitFor? (summary mode: block until an attribute matches). Configuration mode discovers editable fields, saved preferences, driver identity, and read status before an update.",
                    hub_list_device_events: "Recent device events, a time-windowed history (hoursBack, max 168), an absolute bookmark (since -- events after an exact timestamp; round-trip a returned date) with an optional end (until), per-app events (appId), or location and hub events (mode/HSM/hub-variable, reboots/low memory; omit deviceId/appId). Args: deviceId?, appId?, hoursBack?, since?, until?, attribute?, limit?",
                    hub_get_compatible_devices: "Search Hubitat's compatible-device catalog (brands/models + pairing/exclude/factory-reset instructions). Args: query?, brand?, protocol?, deviceType?, includeInstructions?, cursor?",
                    hub_get_hub_mesh: "Read Hub Mesh (hub-to-hub device/variable sharing on the LAN) as the hub reports it: enabled state, peer hubs (hubList), shared/linked devices + hub variables, sync interval, mode-following hub. Args: includeToken?, cursor?"
                ],
                searchHints: [
                    hub_list_devices: "show all devices switches lights sensors locks state inventory enumerate context summary snapshot overview house whats on right now changed since room stale disabled virtual owned deviceIds wait until poll verify confirm batch multiple devices any all converge across",
                    hub_get_device: "device detail capabilities attributes commands info inspect one configuration editable fields preferences driver identity saved settings read attribute value wait until poll threshold sensor verify state changed inclusion compare numeric range debounce stable which apps use device dependents in use by appsUsing references before delete",
                    hub_list_device_events: "device history events timeline recent location mode hsm variable activity hub reboot restart low memory lowMemory startup app rule automation emitted since bookmark timestamp after new events change watch why caused produced by triggered button command source provenance",
                    hub_get_compatible_devices: "compatible devices catalog supported hardware brands models pairing join exclude factory reset instructions how to pair driver protocol zigbee zwave matter lan",
                    hub_get_hub_mesh: "hub mesh share devices between hubs link remote second hub peer hubs multi hub connect two hubs mesh token follow modes another hub sync interval linked device shared variable hub to hub"
                ]
            ],
            hub_read_rooms: [
                description: "Read-only room inspection: list rooms, and read one room's devices and their current states by id. Room create/update/delete live in hub_manage_rooms.",
                tools: ["hub_list_rooms", "hub_get_room"],
                summaries: [
                    hub_list_rooms: "List rooms (id, name, device ids). Args: cursor?",
                    hub_get_room: "Read one room's devices and their current states. Args: roomId"
                ],
                searchHints: [
                    hub_list_rooms: "show all locations areas groups rooms",
                    hub_get_room: "view read one location area group room devices states"
                ]
            ],
            hub_read_files: [
                description: "Read-only hub File Manager access: list files and read file content. All operations are read-only; write/delete live in hub_manage_files.",
                tools: ["hub_list_files", "hub_read_file"],
                summaries: [
                    hub_list_files: "List files and subfolders in File Manager (names, sizes, download base, free space). Args: filter, folder, cursor",
                    hub_read_file: "Read file content. Args: fileName, offset, length"
                ],
                searchHints: [
                    hub_list_files: "show uploaded stored csv json text data files filter search name substring backup",
                    hub_read_file: "view open contents download stored data file"
                ]
            ],
            hub_read_variables: [
                description: "Read-only hub-variable inspection: list all variables (with type/connector linkage), get one variable's value + metadata (optionally the apps that reference it and its recent changes). All operations are read-only; variable create/set/delete and connectors live in hub_manage_variables.",
                tools: ["hub_list_variables", "hub_get_variable"],
                summaries: [
                    hub_list_variables: "List all hub variables (with type, connector and Hub Mesh sharing)[[LEGACY]] and rule-engine variables[[/LEGACY]]. Args: type, cursor",
                    hub_get_variable: "Get a variable's value + metadata (type, deviceId, attribute). includeDependents=true also lists the apps that reference a hub variable plus its connector and Hub Mesh details; includeHistory=true adds its changes from the last 24 hours. Other windows: hub_list_device_events(attribute='variable:<name>'), no deviceId/appId. Args: name, includeDependents?, includeHistory?"
                ],
                searchHints: [
                    hub_list_variables: "show all global state connector variables",
                    hub_get_variable: "read fetch lookup global state variable which apps use reference depend on dependents consumers in use before rename delete history changes"
                ]
            ],
            hub_manage_devices: [
                description: "Control and inspect devices: send commands; inspect configuration before changing identity, preferences, native properties, integration assignments, or driver; create a device from a driver type; and swap/replace a device across all referencing apps; plus Hub Mesh read+write (hub-to-hub device/variable sharing between Hubitat hubs on the LAN — enable/disable, sync interval, follow a peer's modes, peer mesh token). Device and Hub Mesh reads are also in hub_read_devices.",
                tools: ["hub_call_device_command", "hub_call_device_swap", "hub_call_device_replace", "hub_update_device", "hub_create_device", "hub_list_devices", "hub_get_device", "hub_list_device_events", "hub_get_hub_mesh", "hub_update_hub_mesh"],
                summaries: [
                    hub_call_device_command: "Send one device command, or batch up to 20 mixed commands in one call (commands cannot be combined with waitFor). Args: deviceId, command, parameters?, waitFor? | commands: [{deviceId, command, parameters?}]",
                    hub_call_device_swap: "Swap a device: apps/rules using fromDeviceId run on toDeviceId's hardware afterwards (the hub exchanges the two identities); review=true previews it. Args: fromDeviceId, toDeviceId, review?, confirm",
                    hub_call_device_replace: "Replace a dead device's hardware while KEEPING its id + all app/rule references (re-points to newDeviceId; listOptions=true reads compatible candidates). Args: oldDeviceId, newDeviceId?, listOptions?, confirm",
                    hub_update_device: "Change a device's Device Info fields, driver preferences, assistants or enabled state after hub_get_device(mode='configuration'). Args: deviceId, fields?, preferences?, confirm (for requiresConfirmation fields)",
                    hub_create_device: "Create a device from a driver-type id (hub_list_drivers include='all'); for LAN/integration/software drivers, NOT radio hardware (pair those); or import MQTT devices. Args: deviceTypeId, label?, room?, confirm, or mqttRead / mqttImport",
                    hub_list_devices: "List devices with current states from the hub's Devices page; format='context' = plain-text house snapshot. Args: scope?, format?, labelFilter?, capabilityFilter?, roomFilter?, tagFilter?, disabled?, staleHours?, changedSince?, stateFilter?, attributeNames?, fields?, limit?, cursor?, deviceIds?, waitFor? (needs deviceIds, max 20: block until an attribute matches, mode any/all)",
                    hub_get_device: "Inspect one device. Args: deviceId, mode? (summary/configuration/details), sections? (details mode), fields? (configuration/details field selector), cursor? (continue one oversized scalar), dependentsCursor? (page relationships.appsUsing), waitFor? (summary mode: block until an attribute matches). Configuration mode discovers editable fields and preference definitions/current values before an update.",
                    hub_list_device_events: "Recent device events, a time-windowed history, an absolute bookmark (since) with an optional end (until), per-app events (appId), or location and hub events (reboots, low memory). Args: deviceId?, appId?, hoursBack?, since?, until?, attribute?, limit?",
                    hub_get_hub_mesh: "Read Hub Mesh (hub-to-hub device/variable sharing on the LAN) as the hub reports it: enabled state, peer hubs (hubList), shared/linked devices + hub variables, sync interval, mode-following hub. Args: includeToken?, cursor?",
                    hub_update_hub_mesh: "Change Hub Mesh settings or run its maintenance actions (enable/disable needs a hub reboot; per-device sharing is hub_update_device fields.meshEnabled). Args: enabled?, fullRefreshInterval? (seconds, 0=never), alwaysFetchOnFullRefresh?, modeHubId? ('none'=local modes), peerHubId?+peerToken?, refreshNow?, reconnect?, regenerateToken? + confirm, migrateLinkedDevices? {sourceHubId, targetHubId} + confirm"
                ],
                searchHints: [
                    hub_call_device_command: "send command control turn on off set level dim lock unlock device run batch multiple several devices mixed commands ad hoc one call",
                    hub_call_device_swap: "swap replace device exchange identities move automations new hardware retire failing hardware review preview",
                    hub_call_device_replace: "replace device hardware failed dead broken re-point preserve keep id references rules dashboard compatible replacement candidates getReplacementOptions",
                    hub_update_device: "rename relabel move room device edit configuration preferences driver type zigbee history limits dashboard mesh retry homekit alexa google assistant tags",
                    hub_create_device: "create add device from driver type instantiate lan integration cloud software component install new deviceTypeId driverId mqtt import home assistant zigbee2mqtt tasmota broker",
                    hub_list_devices: "show all devices switches lights sensors locks state inventory context summary snapshot overview house whats on right now changed since room stale disabled virtual owned deviceIds wait until poll verify confirm batch multiple devices any all converge across",
                    hub_get_device: "device detail capabilities attributes commands info inspect one configuration editable fields preferences driver identity saved settings read attribute value wait until poll threshold sensor verify state changed inclusion compare numeric range debounce stable which apps use device dependents in use by appsUsing references before delete",
                    hub_list_device_events: "device history events timeline recent location mode hsm variable activity hub reboot restart low memory lowMemory startup app rule automation emitted since bookmark timestamp after new events change watch why caused produced by triggered button command source provenance",
                    hub_get_hub_mesh: "hub mesh share devices between hubs link remote second hub peer hubs multi hub connect two hubs mesh token follow modes another hub sync interval linked device shared variable hub to hub",
                    hub_update_hub_mesh: "enable disable hub mesh share devices between hubs link remote second hub peer hubs multi hub connect two hubs mesh token regenerate token reconnect sync now follow modes another hub sync interval full refresh migrate linked devices replace hub hub to hub"
                ]
            ],
            hub_manage_rule_machine: [
                description: "Native Rule Machine authoring and runtime control. hub_set_rule provides read/create/update/form operations; call without operation for help or without confirm for a write-operation schema. Confirmed writes require a recent hub backup. Use hub_delete_native_app to delete a rule or a Visual Rule. Visual Rules Builder rules are read and written with hub_get_visual_rule and hub_set_visual_rule; read-only rule diagnostics are in hub_read_rules.",
                tools: ["hub_set_rule", "hub_list_rules", "hub_call_rule", "hub_set_rule_private_boolean", "hub_get_rule", "hub_delete_native_app", "hub_get_visual_rule", "hub_set_visual_rule"],
                summaries: [
                    hub_set_rule: "Read, create, update or use native Rule Machine forms. Args: operation?, ruleId?, args?, confirm?. Omit operation for help; unconfirmed writes return schemas.",
                    hub_list_rules: "List the Rule Machine 5.x rules and Visual Rules with IDs, labels, kind and status. Button Rules are listed by hub_list_apps",
                    hub_call_rule: "Run the actions of one or more rules, or stop, start, pause or resume them, through each rule's own page buttons (a Visual Rule: actions, pause and resume). Args: ruleId (id or array of ids), action (actions/stop/start/pause/resume, required)",
                    hub_set_rule_private_boolean: "Set the private boolean of one or more Rule Machine rules or Button Rules. Args: ruleId (id or array of ids), value (bool)",
                    hub_get_rule: getRuleSummary,
                    hub_delete_native_app: "Delete any classic native app incl. RM rules and Visual Rules (refuses one with child apps or devices unless force=true). Auto-backs-up first. Args: appId, force (opt), confirm.",
                    hub_get_visual_rule: "Read one Visual Rules Builder rule: name, paused, activation and its JSON document. Args: ruleId, includeRuleApps?",
                    hub_set_visual_rule: "Create, replace or rename a Visual Rules Builder 2.0 rule from the hub's own rule document (nodes/edges). 1.0 rules are refused. Args: ruleId (omit=create), name, definition, paused (create only), confirm."
                ],
                searchHints: [
                    hub_set_rule: "Read, create, update or use native Rule Machine forms. Args: operation?, ruleId?, args?, confirm?. Omit operation for help; unconfirmed writes return schemas.",
                    hub_list_rules: "rule machine rules visual rule native builtin automation list enumerate RM",
                    hub_call_rule: "trigger fire execute run actions native rule machine rule visual rule stop start pause resume unpause",
                    hub_set_rule_private_boolean: "private boolean flag rule machine rule condition",
                    hub_get_rule: getRuleKeywords,
                    hub_delete_native_app: "remove delete destroy rule machine rule visual rule VRB native app classic smartapp",
                    hub_get_visual_rule: "visual rules builder VRB read show inspect automation json definition when then else nodes graph activated validation",
                    hub_set_visual_rule: "visual rules builder VRB create edit update rename make automation rule motion light contact alert schedule json if then else"
                ]
            ],
            hub_manage_dashboards: [
                description: "Manage Hubitat dashboards -- both Easy Dashboards and legacy Hubitat® Dashboards: list, view, create or copy, update, and delete. Easy update REPLACES the config wholesale (read it first with hub_get_dashboard); legacy update edits name, authorized devices, or the tile layout (grid, background, colors) either wholesale or via granular tile ops. Delete is destructive (confirm + recent backup). Reads are also in hub_read_dashboards.",
                tools: ["hub_list_dashboards", "hub_get_dashboard", "hub_create_dashboard", "hub_update_dashboard", "hub_delete_dashboard"],
                summaries: [
                    hub_list_dashboards: "List Easy + legacy Hubitat® Dashboards (id, name, type). Args: cursor?",
                    hub_get_dashboard: "Get one dashboard's full config by id: Easy tiles/theme or legacy layout. Args: dashboardId",
                    hub_create_dashboard: "Create an Easy or empty legacy dashboard, or copy one. Args: name, type?, deviceIds, options? | sourceId, name?",
                    hub_update_dashboard: "Update by id: Easy wholesale, or legacy name/deviceIds/layout (or tile ops). Args: dashboardId, name?, deviceIds?, options?/layout?/addTiles?/updateTiles?/removeTileIds?/setOptions?",
                    hub_delete_dashboard: "Permanently delete an Easy or legacy dashboard (DESTRUCTIVE). Args: dashboardId, confirm=true"
                ],
                searchHints: [
                    hub_list_dashboards: "list show easy legacy hubitat dashboards dashboard tiles panels touch UI screen wall tablet",
                    hub_get_dashboard: "view read inspect easy legacy hubitat dashboard tiles layout grid template config one",
                    hub_create_dashboard: "add new copy duplicate clone easy legacy hubitat dashboard tiles devices layout template panel touch screen wall tablet build",
                    hub_update_dashboard: "edit modify change replace easy legacy hubitat dashboard tile layout grid background color move resize template devices theme navigation config",
                    hub_delete_dashboard: "remove delete destroy easy legacy hubitat dashboard panel tiles"
                ]
            ],
            hub_read_dashboards: [
                description: "Read-only dashboard inspection: list dashboards (Easy and legacy Hubitat®) and view one dashboard's full config -- Easy tiles/navigation/theme/devices, or a legacy dashboard's authorized devices and tile layout (grid, colors). Create/copy/update/delete live in hub_manage_dashboards.",
                tools: ["hub_list_dashboards", "hub_get_dashboard"],
                summaries: [
                    hub_list_dashboards: "List Easy + legacy Hubitat® Dashboards (id, name, type). Args: cursor?",
                    hub_get_dashboard: "Get one dashboard's full config by id: Easy tiles/theme or legacy layout. Args: dashboardId"
                ],
                searchHints: [
                    hub_list_dashboards: "list show easy legacy hubitat dashboards dashboard tiles panels touch UI screen wall tablet read",
                    hub_get_dashboard: "view read inspect easy legacy hubitat dashboard tiles layout grid template config one read"
                ]
            ]
        ]
        return _toolMetadataPut("getGatewayConfig", built)
    }.call(null)
}

// ==================== MCP TOOL ANNOTATIONS ====================
// MCP spec `annotations.readOnlyHint` / `destructiveHint` drive client-side
// grouping. Claude.ai's connector UI splits a server's catalog into Read /
// Write blocks from readOnlyHint; entries missing it land in a generic
// "Other tools" bucket.
//
// Classification model (kept simple and conservative):
//   * read-only = does not modify hub or device state. Anything else is
//     write+destructive. There is no non-destructive-write subset --
//     this matches the MCP spec default (destructiveHint defaults to true
//     when readOnlyHint=false) and gets every write the more cautious
//     permission prompt in clients that surface destructiveHint.
//   * All four hint keys ship explicitly (AGENTS.md: all four hints, every
//     tool) -- readOnlyHint + idempotentHint + openWorldHint always,
//     destructiveHint on every write -- so clients do not need to rely on
//     spec defaults. idempotentHint = read-only OR classified retry-safe in
//     getIdempotentWriteToolNames(); openWorldHint = reaches the open
//     internet per getOpenWorldToolNames() (the hub itself is closed-world).
//   * Every classification set is POSITIVE. For read/write and idempotency an
//     unlisted tool falls to the cautious side (write+destructive,
//     non-idempotent). For openWorldHint the unlisted default is closed-world
//     -- an ACCURACY statement (the hub and its devices ARE the system), not
//     caution: the MCP spec default for an OMITTED openWorldHint is true,
//     which is why the key is always emitted explicitly. The snapshot specs
//     force every classification through code review.

// The legacy custom-rule engine's mode.
// "full"     -- engine ON; all custom_* tools shown.
// "hidden"   -- both toggles OFF, the default; the catalog has no custom_* tool.
// "readonly" -- read-only access ON + Read master ON; read custom_* shown, write custom_* hidden.
// "off"      -- read-only access ON + Read master OFF; all custom_* hidden.
// Consumed by getHiddenToolNames() and executeTool.
def getCustomEngineMode() {
    if (settings.enableCustomRuleEngine == true) return "full"
    if (!_legacyEngineShown()) return "hidden"
    return (settings.enableRead != false) ? "readonly" : "off"
}

// Both toggles off, the default, hides the legacy engine; its installed rules still run and call this app.
boolean _legacyEngineShown() { settings.enableCustomRuleEngine == true || settings.enableCustomRuleReadOnly == true }

// A name in neither the catalog nor the gateways, which is every legacy name while that engine is hidden.
private void _requireKnownTool(String name) {
    if (_toolCatalogIndexes().names.contains(name) || getGatewayConfig().containsKey(name)) return
    throw new IllegalArgumentException("Unknown tool: ${_externalToolName(name)}")
}

// Text inside [[LEGACY]]...[[/LEGACY]] is served only while the legacy engine is shown.
String _legacyText(String text) {
    if (text == null || !text.contains('[[LEGACY]]')) return text
    return text.replaceAll(_legacyEngineShown() ? /\[\[\/?LEGACY\]\]/ : /(?s)\[\[LEGACY\]\].*?\[\[\/LEGACY\]\]/, '')
}

// The guide as served: the raw sections with the legacy engine's section and lines resolved.
Map _servedGuideSections() {
    Map sections = getToolGuideSections()
    if (!_legacyEngineShown()) sections.remove("rules")
    return sections.collectEntries { key, text -> [(key): _legacyText(text)] }
}

// What the catalog drops while the legacy engine is hidden: its tools, the ruleId log filters and the rules guide key.
private List _withoutLegacyTools(List defs) {
    List kept = defs.findAll { !_isLegacyEngineTool(it.name as String) }
    kept.each {
        if (it.name == "hub_get_logs" || it.name == "hub_report_issue") it.inputSchema.properties.remove("ruleId")
        if (it.name == "hub_get_tool_guide") it.inputSchema.properties.section.enum -= "rules"
    }
    return kept
}

// #114 effective deny set: explicitly-disabled tools UNION every tool of each
// disabled gateway (so shared tools disabled via a gateway are gone everywhere).
def getEffectiveDisabledTools() {
    def out = [] as Set
    (settings.disabled_tools ?: []).each { out << (it as String) }
    def gwConfig = getGatewayConfig()
    (settings.disabled_gateways ?: []).each { gw ->
        gwConfig[gw]?.tools?.each { out << (it as String) }
    }
    return out
}

// Single source of truth for which tool NAMES are hidden from the catalog
// (getToolDefinitions) AND the search corpus (toolSearchTools). Combines the two
// universal masters, the legacy custom-engine mode, and the #114 advanced overrides.
// A name in this set disappears from every surface, so the two consumers cannot drift.
// The hidden legacy engine's names are in neither: the catalog leaves them out before this filter.
def getHiddenToolNames() {
    def hide = [] as Set
    def readOnly = getReadOnlyToolNames()
    // Masters default ON: only an explicit `== false` hides a class.
    if (settings.enableRead == false) hide.addAll(readOnly)
    if (settings.enableWrite == false) {
        _toolCatalogIndexes().names.each {
            if (!readOnly.contains(it) && !(it == "hub_set_rule" && settings.enableRead != false)) hide << it
        }
    }
    // Legacy custom-rule engine visibility. While hidden its tools are not in the catalog at all.
    def mode = getCustomEngineMode()
    if (mode == "off") {
        ["hub_get_custom_rule", "hub_create_custom_rule", "hub_update_custom_rule", "hub_delete_custom_rule", "hub_test_custom_rule", "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"].each { hide << it }
    } else if (mode == "readonly") {
        ["hub_create_custom_rule", "hub_delete_custom_rule", "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"].each { hide << it }
    }
    // Developer-Mode-only tools: catalog-hidden ENTIRELY when Developer Mode is off
    // (stricter than the runtime-refusal the older dev tools use), so a low-context
    // agent can't even see them unless the toggle is explicitly on. getAllToolDefinitions()
    // still lists them, so dispatch + classification + the canonical tool count are
    // unaffected -- only the live tools/list + search corpus drop them.
    if (!settings.enableDeveloperMode) {
        hide.addAll(getDeveloperModeOnlyToolNames())
    }
    // #114 advanced per-tool / per-gateway overrides (deny-only).
    hide.addAll(getEffectiveDisabledTools())
    // Per-client token access (deny-only, on top of everything above).
    hide.addAll(_clientHiddenTools())
    return hide
}

// Tools that vanish from the catalog (tools/list + search corpus) whenever Developer
// Mode is off -- not merely runtime-refused. hub_update_package is the first: a self-
// deploy tool that full-repairs the package (apps + library bundle) at a git ref, only
// meaningful (and only safe to expose) during dev work with the toggle on. Returned as
// String names; getHiddenToolNames folds them into `hide` when settings.enableDeveloperMode
// is falsy.
def getDeveloperModeOnlyToolNames() {
    def cached = _toolMetadataGet("getDeveloperModeOnlyToolNames")
    if (cached != null) return cached
    def built = ([
    ]
        + _developerModeOnlyToolNames_partSelfAdmin()
    ) as Set
    return _toolMetadataPut("getDeveloperModeOnlyToolNames", built)
}

def getReadOnlyToolNames() {
    def cached = _toolMetadataGet("getReadOnlyToolNames")
    if (cached != null) return cached
    def built = ([
    ]
        + _readOnlyToolNames_partNativeDocuments()
        + _readOnlyToolNames_partNativeRM()
        + _readOnlyToolNames_partRooms()
        + _readOnlyToolNames_partBundles()
        + _readOnlyToolNames_partVisualRules()
        + _readOnlyToolNames_partFiles()
        + _readOnlyToolNames_partItemBackups()
        + _readOnlyToolNames_partDebugLogging()
        + _readOnlyToolNames_partDiagnostics()
        + _readOnlyToolNames_partSystem()
        + _readOnlyToolNames_partDevices()
        + _readOnlyToolNames_partVariables()
        + _readOnlyToolNames_partCustomRules()
        + _readOnlyToolNames_partCodeManagement()
        + _readOnlyToolNames_partHpm()
        + _readOnlyToolNames_partDiscovery()
        + _readOnlyToolNames_partDashboards()
    ) as Set
    return _toolMetadataPut("getReadOnlyToolNames", built)
}

// Write tools that are SAFE TO RETRY with identical args (MCP `idempotentHint`):
// a repeat call converges to the same hub state with no additional side effects.
// Read-only tools are implicitly idempotent and are NOT listed here. POSITIVE
// set: an unlisted write defaults to non-idempotent (the cautious default).
// Classification rules applied:
//   * set/update-style writes (assign a value, PATCH fields, replace source)
//     are idempotent -- same args, same end state. Code saves bump the hub's
//     internal version counter, but the retry-safety signal is what matters:
//     a client that lost the response (the #237 recompile drop) SHOULD retry
//     these, and the code/content lands identical.
//   * delete-style writes are idempotent (second call finds nothing to do).
//     EXCEPTION: hub_delete_native_app -- a retry after success throws a
//     misleading pre-delete-snapshot error instead of already-deleted, and a
//     delete the hub refuses mints a fresh snapshot per repeat call.
//   * create/clone/import-style writes are NOT (each call makes another one).
//     EXCEPTION: hub_create_connector IS -- a connector is keyed 1:1 to its
//     variable and the repeat call short-circuits to alreadyExists success.
//   * exports are idempotent only when the artifact is a pure function of the
//     source: hub_export_custom_rule stamps a fresh exportedAt per call, so it
//     is NOT; hub_export_native_app / hub_export_bundle are timestamp-free.
//   * invoke-style writes (device commands, rule runs, GC, repair, reboot)
//     are NOT -- a retry re-fires the action.
//   * hub_set_native_app's and hub_set_rule's create allocate a new app, and
//     their update and form re-run each change -- both classified non-idempotent.
def getIdempotentWriteToolNames() {
    def cached = _toolMetadataGet("getIdempotentWriteToolNames")
    if (cached != null) return cached
    def built = ([
    ]
        + _idempotentWriteToolNames_partNativeRM()
        + _idempotentWriteToolNames_partRooms()
        + _idempotentWriteToolNames_partBundles()
        + _idempotentWriteToolNames_partVisualRules()
        + _idempotentWriteToolNames_partFiles()
        + _idempotentWriteToolNames_partItemBackups()
        + _idempotentWriteToolNames_partDebugLogging()
        + _idempotentWriteToolNames_partDiagnostics()
        + _idempotentWriteToolNames_partSystem()
        + _idempotentWriteToolNames_partDevices()
        + _idempotentWriteToolNames_partVariables()
        + _idempotentWriteToolNames_partCustomRules()
        + _idempotentWriteToolNames_partCodeManagement()
        + _idempotentWriteToolNames_partSelfAdmin()
        + _idempotentWriteToolNames_partAppCloner()
        + _idempotentWriteToolNames_partDashboards()
    ) as Set
    return _toolMetadataPut("getIdempotentWriteToolNames", built)
}

// The COMPLETE idempotent surface consumed by the annotation helpers: every
// read-only tool plus the retry-safe writes, hoisted once per catalog build
// alongside the other classification sets. Optional telemetry side effects of
// read tools (e.g. hub_get_metrics' recordSnapshot CSV trend row) are by
// maintainer decision NOT writes and do not break the read classification.
def getIdempotentToolNames() {
    def cached = _toolMetadataGet("getIdempotentToolNames")
    if (cached != null) return cached
    return _toolMetadataPut("getIdempotentToolNames", getReadOnlyToolNames() + getIdempotentWriteToolNames())
}

// Tools that reach BEYOND the hub to the open internet (MCP `openWorldHint`):
// GitHub raw fetches, HPM-style bundle downloads, and the importUrl source
// modes where the HUB fetches an arbitrary URL. Everything else is
// closed-world -- the hub, its devices, and its radios ARE the system, and
// hub-local HTTP endpoints (/hub2/*, File Manager) do not leave it.
def getOpenWorldToolNames() {
    def cached = _toolMetadataGet("getOpenWorldToolNames")
    if (cached != null) return cached
    def built = ([
    ]
        + _openWorldToolNames_partBundles()
        + _openWorldToolNames_partDiagnostics()
        + _openWorldToolNames_partSystem()
        + _openWorldToolNames_partCodeManagement()
        + _openWorldToolNames_partSelfAdmin()
        + _openWorldToolNames_partItemBackups()
    ) as Set
    return _toolMetadataPut("getOpenWorldToolNames", built)
}

// Human-facing display metadata for every leaf tool AND every gateway:
// `title` is the friendly name (MCP `annotations.title` -- what claude.ai's
// tool list renders instead of the bare name; also surfaced in the gateway
// catalog disclosure and tokenized into the hub_search_tools BM25 corpus, so
// editing a title changes search ranking), `summary` is a one-sentence
// plain-English description for the Advanced per-tool overrides menu.
// Summaries are deliberately NOT the LLM-facing tool descriptions -- those
// stay in the tool definitions; these are for humans scanning a settings UI.
// Completeness (every tool + gateway covered, no stale entries) is spec-guarded.
def getToolDisplayMeta() {
    def cached = _toolMetadataGet("getToolDisplayMeta")
    if (cached != null) return cached
    // Every extracted library contributes its own tools' entries via
    // _toolDisplayMeta_part<Name>() (issue #209: per-tool metadata lives with the tool);
    // this file keeps only the gateway entries (gateway membership is cross-domain
    // and lives in getGatewayConfig).
    def meta = [:]
    [_toolDisplayMeta_partNativeDocuments(), _toolDisplayMeta_partNativeRM(),
     _toolDisplayMeta_partRooms(),
     _toolDisplayMeta_partBundles(),
     _toolDisplayMeta_partVisualRules(),
     _toolDisplayMeta_partFiles(),
     _toolDisplayMeta_partItemBackups(),
     _toolDisplayMeta_partDebugLogging(),
     _toolDisplayMeta_partDiagnostics(),
     _toolDisplayMeta_partSystem(),
     _toolDisplayMeta_partDevices(),
     _toolDisplayMeta_partVirtualDevices(),
     _toolDisplayMeta_partVariables(),
     _toolDisplayMeta_partCustomRules(),
     _toolDisplayMeta_partCodeManagement(),
     _toolDisplayMeta_partHpm(),
     _toolDisplayMeta_partSelfAdmin(),
     _toolDisplayMeta_partAppCloner(),
     _toolDisplayMeta_partDiscovery(),
     _toolDisplayMeta_partDashboards()].each { meta.putAll(it) }
    meta.putAll([
        // Gateways
        hub_read_apps_code: [title: "Read Apps and Code", summary: "Read-only: apps, drivers, libraries, source code, backups, and HPM packages."],
        hub_read_devices: [title: "Read Devices", summary: "Read-only device queries: list, details, attributes, events."],
        hub_read_diagnostics: [title: "Read Diagnostics", summary: "Read-only diagnostics: logs, performance, memory, radios, device health."],
        hub_read_files: [title: "Read Files", summary: "Read-only File Manager access: list and read files."],
        hub_read_rooms: [title: "Read Rooms", summary: "Read-only room queries: list rooms and room details."],
        hub_read_rules: [title: "Read Rules", summary: "Read-only rule introspection: [[LEGACY]]custom rules, [[/LEGACY]]Rule Machine rules, Visual Rules, rule health."],
        hub_read_variables: [title: "Read Variables", summary: "Read-only hub-variable queries: list variables and get one."],
        hub_read_dashboards: [title: "Read Dashboards", summary: "Read-only queries for Easy and legacy Hubitat® Dashboards: list and view config."],
        hub_manage_custom_rules: [title: "Manage Custom Rules", summary: "Create, update, delete, test, export, import, and clone custom-engine rules."],
        hub_manage_devices: [title: "Manage Devices", summary: "Control devices and update device properties, plus device queries."],
        hub_manage_variables: [title: "Manage Variables", summary: "Create, set, and delete hub variables and their connectors."],
        hub_manage_rooms: [title: "Manage Rooms", summary: "Create, rename, delete, and set the devices of rooms."],
        hub_manage_destructive_ops: [title: "Manage Destructive Ops", summary: "Reboot or shut down the hub, or permanently delete devices."],
        hub_manage_backup: [title: "Manage Backups", summary: "List, restore, and delete hub-database backups, and restore code backups (create + schedule is the core hub_create_backup)."],
        hub_manage_code: [title: "Manage Code", summary: "Install, update, and delete apps, drivers, libraries, and code bundles."],
        hub_manage_logs: [title: "Manage Logs", summary: "Read hub logs and performance stats; clear MCP debug logs and set log level."],
        hub_manage_diagnostics: [title: "Manage Diagnostics", summary: "Diagnostics plus maintenance actions: GC[[LEGACY]] and state snapshots[[/LEGACY]]."],
        hub_manage_radio: [title: "Manage Radio", summary: "Configure and operate the Z-Wave, Zigbee, and Matter radios: repair, inclusion, exclusion, channels."],
        hub_manage_files: [title: "Manage Files", summary: "List, read, write, and delete File Manager files."],
        hub_manage_rule_machine: [title: "Manage Rule Machine", summary: "Author, trigger, pause, inspect, and delete Visual Rules Builder and Rule Machine rules."],
        hub_manage_native_rules_and_apps: [title: "Manage Native Rules and Apps", summary: "Runtime control of Rule Machine rules plus create, edit, clone, export, import, and delete classic native apps."],
        hub_manage_mcp: [title: "Manage MCP Server", summary: "Self-administer the MCP app's own settings (Developer Mode)."],
        hub_manage_dashboards: [title: "Manage Dashboards", summary: "List, view, create, copy, update, and delete Easy and legacy Hubitat® Dashboards."]
    ])
    return _toolMetadataPut("getToolDisplayMeta", meta)
}

// Returns the MCP `annotations` map for a leaf tool name. readOnlyHint,
// idempotentHint, and openWorldHint are always emitted explicitly,
// destructiveHint on every write, so the wire payload is unambiguous
// regardless of which spec-default a given client honours (AGENTS.md: all
// four hints, every tool). The classification params are REQUIRED (pass null
// displayMeta only to deliberately skip the title, e.g. in unit tests) so a
// new wire surface cannot silently ship incomplete annotations by forgetting
// an argument; the friendly name rides along as `annotations.title` (the
// field claude.ai and other MCP clients render in place of the bare name).
def annotationsForLeaf(String toolName, Set readOnlyNames, Map displayMeta, Set idempotentNames, Set openWorldNames) {
    def isReadOnly = readOnlyNames.contains(toolName)
    def ann = [:]
    def title = displayMeta?.get(toolName)?.title
    if (title) {
        ann.title = title as String
    }
    ann.readOnlyHint = isReadOnly
    if (!isReadOnly) {
        // destructiveHint is meaningful only when readOnlyHint=false (per spec).
        // Every write is treated as destructive -- matches the spec default and
        // gets clients the cautious permission prompt.
        ann.destructiveHint = true
    }
    // idempotentNames is the COMPLETE idempotent surface (getIdempotentToolNames):
    // reads minus the documented carve-outs, plus the retry-safe writes.
    ann.idempotentHint = idempotentNames.contains(toolName)
    ann.openWorldHint = openWorldNames.contains(toolName)
    return ann
}

// Aggregates annotations for a gateway entry from its currently-visible
// sub-tools. Read-only iff every visible sub-tool is read-only; otherwise
// write+destructive. Idempotent iff EVERY visible sub-tool is idempotent;
// open-world if ANY visible sub-tool reaches the open internet (the cautious
// roll-up direction for each hint). Callers pass `visibleSubTools` so
// feature-toggle hiding (a Read/Write master OFF, custom engine readonly, or
// an Advanced override) propagates into the gateway label.
def annotationsForGateway(List visibleSubTools, Set readOnlyNames, Set idempotentNames, Set openWorldNames) {
    if (!visibleSubTools) {
        throw new IllegalArgumentException(
            "annotationsForGateway requires at least one visible sub-tool"
        )
    }
    def anyWrite = visibleSubTools.any { !readOnlyNames.contains(it) }
    def ann = [readOnlyHint: !anyWrite]
    if (anyWrite) {
        ann.destructiveHint = true
    }
    ann.idempotentHint = visibleSubTools.every { idempotentNames.contains(it) }
    ann.openWorldHint = visibleSubTools.any { openWorldNames.contains(it) }
    return ann
}

def handleGateway(gatewayName, toolName, toolArgs, reqT0 = null, boolean bpsChecked = false) {
    def gwConfig = getGatewayConfig()
    def config = gwConfig[gatewayName]
    if (!config) {
        throw new IllegalArgumentException("Unknown gateway: ${_externalToolName(gatewayName as String)}")
    }

    if (!toolName) {
        // Catalog mode: return full schemas for the VISIBLE tools in this gateway.
        // Filter config.tools through getHiddenToolNames() -- the same single source
        // getToolDefinitions() and toolSearchTools() use -- so a sub-tool hidden by a
        // Read/Write master or by an Advanced #114 override never leaks (with its full
        // schema) on this surface either. The dispatch path (toolName set) is already
        // gated centrally in executeTool on re-entry; this closes the catalog surface.
        // Strip [[FLAT_TRIM]] marker tokens but KEEP the content -- gateway catalog
        // mode is the disclosure surface where full descriptions belong (size cap
        // does not apply per-tool here, only the per-response cap). The transform also
        // prefixes write leaves with the guide-first sentence.
        def hidden = getHiddenToolNames()
        def visibleSubTools = config.tools.findAll { !hidden.contains(it) }
        def defMap = applyDescriptionTransform(getAllToolDefinitions(), false)
            .collectEntries { [(it.name): it] }
        def displayMeta = getToolDisplayMeta()

        return [
            gateway: _externalToolName(gatewayName as String),
            mode: "catalog",
            message: "Call again with tool='<name>' and args={...} to execute a tool.",
            tools: visibleSubTools.collect { name ->
                def d = defMap[name]
                def entry = [name: _externalToolName(name as String), description: d?.description, inputSchema: d?.inputSchema]
                def title = displayMeta[name]?.title
                if (title) entry.title = title as String
                entry
            }
        ]
    }

    if (!config.tools.contains(toolName)) {
        throw new IllegalArgumentException("Unknown tool '${_externalToolName(toolName as String)}' in ${_externalToolName(gatewayName as String)}. Available: ${config.tools.collect { _externalToolName(it as String) }.join(', ')}")
    }

    // Defensive: unreachable with current configs — gateway names and tool
    // names are disjoint namespaces, so the unknown-tool check above always
    // fires first if toolName matches a registered gateway. Kept as a guard
    // in case a future gateway config ever lists another gateway's name in
    // its tools array.
    if (gwConfig.containsKey(toolName)) {
        throw new IllegalArgumentException("Cannot call a gateway from within a gateway")
    }

    // Defensive: some MCP clients (e.g. Sonnet subagents) serialize inner `args`
    // as a JSON-encoded string instead of a Map. Parse it transparently so the
    // gateway dispatch is not brittle to that serialization quirk.
    // Non-string args (Map, null) fall through the `instanceof String` check unchanged.
    if (toolArgs instanceof String) {
        def parsed
        try {
            parsed = new groovy.json.JsonSlurper().parseText(toolArgs as String)
        } catch (Exception e) {
            throw new IllegalArgumentException(
                "Gateway arg 'args' was a String but not valid JSON. " +
                "Expected either a JSON object or a JSON-encoded string of an object. " +
                "Parse error: ${e.message ?: e.toString()}"
            )
        }
        if (!(parsed instanceof Map)) {
            def parsedType = (parsed instanceof List) ? "Array" : (parsed == null ? "null" : "non-object")
            throw new IllegalArgumentException(
                "Gateway arg 'args' was a String that parsed to a JSON ${parsedType}, not a JSON object. " +
                "Expected either a JSON object or a JSON-encoded string of an object."
            )
        }
        toolArgs = parsed as Map
    }

    // Option D: Pre-validate required parameters and throw a helpful error listing ALL
    // of them at once (types/enums/descriptions) so a gateway-mode caller -- which sees
    // only the {tool,args} envelope on tools/list, not each sub-tool's inputSchema --
    // fixes everything in one retry instead of discovering params one-at-a-time. This is
    // ADDITIVE: it surfaces schema the gateway defers to the catalog, never filters a
    // response. It THROWS IllegalArgumentException rather than hand-building a result, so
    // the refusal renders through _renderValidationError like every other leaf validation:
    // same success/tool/error shape, same reactive guide pointer, and the SAME shape for a
    // gateway call and a flat call of the same tool (issue #319). The pre-check
    // fires only on an ABSENT key, so a present-but-invalid value (e.g. confirm:false)
    // still reaches the handler's own richer runtime message in both modes.
    def safeArgs = toolArgs ?: [:]
    // Thread the time-budget clock from the outer request into the sub-tool's args
    // (handleToolsCall injected it on the gateway envelope; the gateway strips a
    // layer, so re-inject on the leaf args here). Guarded by the same budget-aware
    // allowlist as the outer injection -- strict-arg leaves must never see the key.
    // Only a Map can carry it; a present value is never overwritten.
    if (reqT0 != null && safeArgs instanceof Map && safeArgs.__reqT0 == null
            && _budgetAwareTools().contains(toolName)) safeArgs.__reqT0 = reqT0
    // Warm lookups use immutable class metadata without rebuilding the catalog.
    // An absent entry means no required params. Missing-param hints below still
    // build fresh definitions for their descriptions.
    def required = requiredParamsByTool()[toolName]
    if (required) {
        def missing = required.findAll { !safeArgs.containsKey(it) }
        // A sub-tool hidden by the masters / custom-engine mode / dev-mode / #114
        // overrides must fall through to executeTool's canonical refusal -- returning
        // the missing-param hint here would leak the full parameter schema of a tool
        // the caller isn't allowed to use (the catalog surface above already filters
        // through getHiddenToolNames(); this closes the dispatch surface too) and
        // wrongly imply the tool is callable once the params are supplied.
        if (missing && !getHiddenToolNames().contains(toolName)) {
            // An unknown key is often a renamed parameter (rule_id for ruleId), so it is named before what is missing.
            _rejectUnknownArgs(toolName, safeArgs)
            // Missing-param hint only (rare path): rebuild the full catalog here so
            // param descriptions are available. Strip [[FLAT_TRIM]] marker tokens --
            // this error is a client-visible surface where markers would leak.
            def defMap = applyDescriptionTransform(getAllToolDefinitions(), false)
                .collectEntries { [(it.name): it] }
            def toolDef = defMap[toolName]
            def props = toolDef?.inputSchema?.properties ?: [:]
            def paramList = props.collect { pName, pDef ->
                def req = required.contains(pName) ? "REQUIRED" : "optional"
                def hint = "  ${pName} (${pDef.type ?: 'any'}, ${req})"
                if (pDef.enum) hint += " — one of: ${pDef.enum.join(', ')}"
                else if (pDef.description) hint += " — ${pDef.description}"
                hint
            }.join("\n")
            def paramWord = (missing.size() == 1) ? "parameter" : "parameters"
            // Throw rather than hand-build a result: _renderValidationError gives the gateway
            // and flat calls the SAME error shape for the same mistake (issue #319). The full
            // all-params list rides in the message -- no content is lost vs the old
            // structured `parameters` field.
            throw new IllegalArgumentException(
                "Missing required ${paramWord} for ${_externalToolName(toolName as String)}: ${missing.join(', ')}. All parameters:\n${paramList}")
        }
    }

    return executeTool(toolName, safeArgs, bpsChecked)
}

// Flat-mode schema trim (issue #181). Heavy tool descriptions can wrap prose
// in `[[FLAT_TRIM]] ... [[/FLAT_TRIM]]` markers to signal "drop this in flat
// mode, keep it everywhere else". Flat `tools/list` (useGateways=false) emits
// every tool individually and pushes against the hub's 124,000-byte cap; we
// recover headroom by stripping the marker BLOCKS in that one path. All other
// emission surfaces (gateway-catalog mode via `handleGateway`, the hub_search_tools
// corpus, missing-param error hints) strip just the marker TOKENS so the
// content stays available where size isn't the constraint.
//
// The transform operates in place on the fresh Map literals returned by
// `getAllToolDefinitions()`; no caching means each call gets a clean copy.
// Remove HPM #include line markers that a multi-line string literal in a library captures.
// The hub appends " // library marker <namespace>.<Class>, line <N>" to every physical line
// of an #include'd library at compile time, so any multi-line """ string in a library file
// carries them into its runtime value (issue #342 found them polluting three tool
// descriptions and the hub_report_issue report body). Generic helper (main file per the
// AGENTS.md placement rule): consumed by stripFlatTrim below and _bugReportBuildMarkdown.
def _stripLibraryMarkers(String s) {
    if (s == null || !s.contains('// library marker')) return s
    return s.replaceAll(/ *\/\/ library marker [\w.]+, line \d+/, '')
}

def stripFlatTrim(String text, boolean dropContent) {
    if (text == null) return null
    // #include line markers captured by multi-line library string literals are wire noise
    // on every description surface (flat + gateway tools/list, gateway catalog disclosure,
    // missing-param hints, search corpus) -- strip them before the FLAT_TRIM handling.
    text = _legacyText(_stripLibraryMarkers(text))
    // Fast path: most descriptions carry no marker at all, and this runs for EVERY description
    // in EVERY tool's schema on every catalog build (the transform recurses nested schemas), so
    // the two regex passes below are the dominant cost of a flat tools/list. A containment check
    // is orders of magnitude cheaper than a regex that matches nothing.
    if (!text.contains('[[')) return text
    // Markers must be balanced and non-nested. The two branches handle the
    // unbalanced case asymmetrically by design:
    //
    //   dropContent=true (flat-mode tools/list): both regexes require BOTH markers
    //   to match. An unmatched open or close survives unchanged so the CI
    //   marker-leakage test on the rendered JSON trips loud -- silently dropping
    //   content for an unmatched marker would be dangerous (data loss).
    //
    //   dropContent=false (gateway catalog, search corpus, missing-param hint):
    //   each regex strips any lone marker token (the `\/?` makes the slash
    //   optional). A stray marker token in these surfaces would itself be the bug
    //   to prevent, so silent removal is the right behaviour -- the wrapped
    //   content survives, only the noise tokens disappear.
    //
    // Own-line markers also require at least one preceding character in the
    // description; today every wrapped block has paragraph prose before it. A
    // first-char marker placement would fall to the inline pass and leak a
    // leading newline -- not enforced in code, would surface as a JSON-leak test
    // failure for the (today unused) first-char placement.
    if (dropContent) {
        return text
            // Own-line block first: eats the leading newline + marker line + content
            // + closing marker line + its trailing newline. (?s) = dotall so .*? spans
            // newlines. Greedy newline consumption keeps paragraph spacing tidy.
            .replaceAll(/(?s)\n\[\[FLAT_TRIM\]\]\n.*?\n\[\[\/FLAT_TRIM\]\]\n/, "")
            // Then catches any remaining (mid-line/inline) marker pair. Drops content
            // and both markers, leaving surrounding text characters intact.
            .replaceAll(/(?s)\[\[FLAT_TRIM\]\].*?\[\[\/FLAT_TRIM\]\]/, "")
    }
    return text
        // Own-line marker first: strip the marker line entirely (token + its trailing
        // newline). (?m) makes ^ match at every line start.
        .replaceAll(/(?m)^\[\[\/?FLAT_TRIM\]\]\n/, "")
        // Then any remaining inline marker token: strip the token only, preserving
        // any surrounding whitespace.
        .replaceAll(/\[\[\/?FLAT_TRIM\]\]/, "")
}

// guideFirst=false only for the search corpus, so the shared sentence does not skew BM25 ranking.
def applyDescriptionTransform(List tools, boolean dropContent, boolean guideFirst = true) {
    tools.each { tool ->
        // CharSequence, not String: gateway entries build their description as a GString.
        if (tool?.description instanceof CharSequence) {
            String description = stripFlatTrim(tool.description.toString(), dropContent)
            tool.description = guideFirst ?
                _withGuideFirst(tool.name as String, description, tool.inputSchema?.properties?.tool?.enum) : description
        }
        _stripFlatTrimDeep(tool?.inputSchema, dropContent)
    }
    return tools
}

def guideFirstSentence() {
    return "MUST call hub_get_tool_guide first."
}

// A gateway counts as a write surface when any listed sub-tool writes; visibleSubTools narrows it.
boolean _isWriteSurface(String name, visibleSubTools = null) {
    if (!name) return false
    Set readOnly = getReadOnlyToolNames()
    def gateway = getGatewayConfig().get(name)
    if (gateway != null) {
        List subTools = (visibleSubTools instanceof List) ? visibleSubTools : gateway.tools
        return subTools.any { !readOnly.contains(it) }
    }
    return !readOnly.contains(name)
}

// Idempotent: lists that pass through the transform twice keep a single sentence.
String _withGuideFirst(String name, String description, visibleSubTools = null) {
    String sentence = guideFirstSentence()
    if (description == null || description.startsWith(sentence) || !_isWriteSurface(name, visibleSubTools)) return description
    return "${sentence} ${description}".toString()
}

// Walk EVERY description in a schema, not just the top-level properties. A marker inside a
// nested object's properties, or inside an array's items, used to survive the transform and
// ship raw in the catalog -- the flat wire an LLM reads. Depth is small and bounded by the
// schema shape, so the recursion is cheap and runs once per catalog build.
private void _stripFlatTrimDeep(Object node, boolean dropContent) {
    if (node instanceof List) {
        node.each { _stripFlatTrimDeep(it, dropContent) }
        return
    }
    if (!(node instanceof Map)) return
    def m = node as Map
    if (m.description instanceof String) {
        m.description = stripFlatTrim(m.description as String, dropContent)
    }
    m.each { k, v ->
        if (k != 'description' && (v instanceof Map || v instanceof List)) {
            _stripFlatTrimDeep(v, dropContent)
        }
    }
}

private String _visibleGatewayIntro(String gatewayName, Map gatewayConfig, Set hidden, Map displayMeta) {
    def config = gatewayConfig.get(gatewayName)
    String description = config.description?.toString() ?: ''
    boolean narrowed = config.tools.any { hidden.contains(it) }
    if (!narrowed) {
        // An unchanged read gateway can still promise writes through another gateway.
        narrowed = description.findAll(/hub_[a-z0-9_]+/).any { reference ->
            def referencedGateway = gatewayConfig.get(reference)
            referencedGateway ? referencedGateway.tools.any { hidden.contains(it) } : hidden.contains(reference)
        }
    }
    if (narrowed) {
        return "${displayMeta.get(gatewayName)?.title ?: gatewayName} gateway.".toString()
    }
    return description
}

// When a feature toggle is off, its tools are REMOVED from tools/list — not just gated
// at call time. The hide rules live in getHiddenToolNames();
// useGateways=false additionally flattens the catalog (every tool individually) and
// hides hub_search_tools, whose only purpose is finding gateway-hidden tools. Null/unset
// useGateways preserves gateway behavior so existing installs are unaffected on update.
def getToolDefinitions() {
    // getHiddenToolNames() covers the two universal masters, the
    // legacy custom-engine mode, and the #114 advanced overrides. Drives BOTH
    // flat-mode base-tool filtering AND gateway-mode sub-tool catalog filtering
    // (see visibleSubTools below); toolSearchTools consumes the same set so the
    // catalog and the search corpus cannot drift.
    def hideByName = getHiddenToolNames()

    // Hoist annotation source-of-truth once per call.
    def readOnlyNames = getReadOnlyToolNames()
    def displayMeta = getToolDisplayMeta()
    def idempotentNames = getIdempotentToolNames()
    def openWorldNames = getOpenWorldToolNames()

    // Flat mode: every tool advertised individually under its real name; hub_search_tools
    // is dropped because it only helps navigate gateway-hidden tools.
    if (settings.useGateways == false) {
        def all = getAllToolDefinitions()
        def filtered = all.findAll { it.name != 'hub_search_tools' && !hideByName.contains(it.name) }
        // Loud guard: if hub_search_tools is ever renamed/removed, the prose ("hub_search_tools is
        // hidden in flat mode") becomes a lie and the filter silently no-ops. Fail visibly.
        if (!all.any { it.name == 'hub_search_tools' }) {
            throw new IllegalStateException(
                "Flat-mode filter expected to drop 'hub_search_tools' but it was not found in " +
                "getAllToolDefinitions(). Update getToolDefinitions() if the tool was renamed."
            )
        }
        // Flat-mode tools/list is the size-constrained path -- drop content inside
        // [[FLAT_TRIM]] markers to recover headroom under the hub's 124,000-byte cap. The
        // same cap is why the client-error hint is not appended to flat leaf descriptions:
        // it rides in the server instructions here, while gateway mode carries it inline.
        def transformed = applyDescriptionTransform(filtered, true)
        return transformed.collect { tool ->
            def base = tool
            base + [annotations: annotationsForLeaf(tool.name as String, readOnlyNames, displayMeta, idempotentNames, openWorldNames)]
        }
    }

    def gatewayConfig = getGatewayConfig()
    def proxiedNames = gatewayConfig.values().collectMany { it.tools } as Set

    // Base tools: all tools NOT behind a gateway, minus any hidden by toggles.
    def baseTools = getAllToolDefinitions().findAll {
        !proxiedNames.contains(it.name) && !hideByName.contains(it.name)
    }

    // Gateway tools: one tool per gateway, with sub-tool list filtered through
    // the same hideByName the base-tool path uses. Sharing the filter means a
    // toggle that hides a tool hides it on every surface (base + gateway sub-tool
    // + flat-mode entry) with no chance of the two lists drifting. If a gateway
    // ends up with zero remaining sub-tools, drop the gateway entry entirely.
    def gatewayTools = gatewayConfig.collectMany { gwName, config ->
        def visibleSubTools = config.tools.findAll { !hideByName.contains(it) }
        if (!visibleSubTools) return []
        def catalog = visibleSubTools.collect { toolName ->
            "- ${toolName}: ${config.summaries[toolName]}"
        }.join("\n")
        def intro = _visibleGatewayIntro(gwName, gatewayConfig, hideByName, displayMeta)
        [[
            name: gwName,
            description: "${intro}\n\nCall with no args to see full parameter schemas. Call with tool='<name>' and args={...} to execute.\n\nAvailable tools:\n${catalog}",
            inputSchema: [
                type: "object",
                properties: [
                    tool: [type: "string", description: "Tool to execute. Omit to see full schemas for all tools in this group.", enum: visibleSubTools],
                    args: [type: "object", description: "Arguments for the tool. Call with just tool name first to see required parameters."]
                ]
            ],
            // Gateway entries get their friendly name from the same display-meta
            // map as the leaves; map-add keeps title first in the wire payload.
            annotations: (displayMeta[gwName]?.title ? [title: displayMeta[gwName].title as String] : [:]) +
                annotationsForGateway(visibleSubTools, readOnlyNames, idempotentNames, openWorldNames)
        ]]
    }

    // Gateway-mode tools/list returns the gateway entries (short prose + sub-tool
    // summaries) plus any base tools. The transform strips [[FLAT_TRIM]] marker
    // tokens (base-tool descriptions carry them) and prefixes write surfaces with
    // the guide-first sentence.
    def transformed = applyDescriptionTransform(baseTools + gatewayTools, false)
    // Surfaces holding a background write. The server instructions carry the hint for every write.
    Set writeLeaves = (getAllToolDefinitions()*.name as Set) - readOnlyNames - _mrtrInRequestTools()
    // Built per request, never cached: the hint names recentWrites only for a modern-era caller.
    boolean modern = _modernEraRequest() as boolean
    return transformed.collect { tool ->
        String name = tool.name as String
        // The enum is visibleSubTools (hideByName already applied), not config.tools:
        // a gateway whose write leaves are all toggled off advertises no write surface.
        boolean hinted = writeLeaves.contains(name) ||
            (gatewayConfig.containsKey(name) &&
                (tool.inputSchema?.properties?.tool?.enum ?: []).any { writeLeaves.contains(it) })
        def withHint = hinted ? _withWriteRecoveryHint(tool, modern) : tool
        // Gateways already carry complete annotations from above. Check readOnlyHint,
        // not just the map: a leaf with only a title still needs its canonical hints.
        if (withHint.annotations?.containsKey('readOnlyHint')) return withHint
        withHint + [annotations: (withHint.annotations ?: [:]) + annotationsForLeaf(name, readOnlyNames, displayMeta, idempotentNames, openWorldNames)]
    }
}

private Map _withWriteRecoveryHint(Map tool, boolean modern) {
    return tool + [description: "${tool.description ?: ''}\n\n${_writeRecoveryHint(modern)}".toString()]
}

// Returns ALL tool definitions (used internally by gateway catalog and executeTool dispatch)
def getAllToolDefinitions() {
    // _partRooms / _partBundles / _partVisualRules are contributed by the McpRoomsLib /
    // McpBundlesLib / McpVisualRulesLib #include libraries (issue #209 modularization -- a
    // domain's tool DEFINITIONS live with its impl in the library; only the gateway membership
    // + dispatch case stay in this file).
    List defs = _getAllToolDefinitions_partNativeDocuments() + _getAllToolDefinitions_partNativeRM() + _getAllToolDefinitions_partRooms() + _getAllToolDefinitions_partBundles() + _getAllToolDefinitions_partVisualRules() + _getAllToolDefinitions_partDiscovery() + _getAllToolDefinitions_partAppCloner() + _getAllToolDefinitions_partSelfAdmin() + _getAllToolDefinitions_partHpm() + _getAllToolDefinitions_partCodeManagement() + _getAllToolDefinitions_partCustomRules() + _getAllToolDefinitions_partVariables() + _getAllToolDefinitions_partVirtualDevices() + _getAllToolDefinitions_partDevices() + _getAllToolDefinitions_partSystem() + _getAllToolDefinitions_partDiagnostics() + _getAllToolDefinitions_partDebugLogging() + _getAllToolDefinitions_partItemBackups() + _getAllToolDefinitions_partFiles() + _getAllToolDefinitions_partDashboards()
    return _legacyEngineShown() ? defs : _withoutLegacyTools(defs)
}

// Only names, argument names and required lists are shared; raw definitions stay mutable per call.
private Map _toolCatalogIndexes() {
    def cached = _toolMetadataGet("catalogIndexes")
    if (cached != null) return cached as Map
    def required = [:]
    def argNames = [:]
    def updateEntryArgs = [:]
    def installEntryArgs = [:]
    def names = [] as Set
    def keyArgs = [] as Set
    getAllToolDefinitions().each { tool ->
        String name = tool.name as String
        names << name
        def req = tool?.inputSchema?.required
        if (req instanceof List && !req.isEmpty()) required.put(name, req.collect { it as String })
        if (!_isLegacyEngineTool(name)) argNames.put(name, ((tool?.inputSchema?.properties ?: [:]) as Map).keySet().collect { it as String })
        // Only these two read their own `args`; every other direct tool declares it for the guide key.
        if (tool?.inputSchema?.properties?.args == [type: 'object'] && !(name in ['hub_set_rule', 'hub_set_native_app'])) keyArgs << name
        def entryProps = tool?.inputSchema?.properties?.updates?.items?.properties
        if (entryProps instanceof Map) updateEntryArgs.put(name, entryProps.keySet().collect { it as String })
        def installProps = tool?.inputSchema?.properties?.installs?.items?.properties
        if (installProps instanceof Map) installEntryArgs.put(name, installProps.keySet().collect { it as String })
    }
    return _toolMetadataPut("catalogIndexes", [required: required, argNames: argNames, updateEntryArgs: updateEntryArgs,
                                               installEntryArgs: installEntryArgs, names: names, keyArgs: keyArgs]) as Map
}

def requiredParamsByTool() {
    return _toolCatalogIndexes().required
}

// The legacy engine's tools and gateway. Frozen, so they keep their undeclared arguments (hub_create_custom_rule's localVariables).
private boolean _isLegacyEngineTool(String name) {
    return name.endsWith("_custom_rule") || name in ["hub_manage_custom_rules", "hub_list_captured_states", "hub_delete_captured_state"]
}

// A tool refuses arguments outside its schema's properties, before any side effect, in gateway and
// flat mode alike (both reach executeTool), so a misspelled guard such as expectedVersion fails
// instead of being silently dropped. A gateway takes only tool and args: it re-enters here per
// sub-tool with the leaf's arguments, so a lock beside them would otherwise never reach the leaf.
// A direct write tool's opaque args object is a declared property that carries bestPracticeKey only
// (hub_set_rule and hub_set_native_app read their own).
// Exempt: bestPracticeKey (every write tool takes it for the mandatory guide gate) and the server's
// own double-underscore keys (the __reqT0 budget clock).
def _rejectUnknownArgs(toolName, args) {
    def allowed = _toolCatalogIndexes().argNames[toolName as String]
    if (allowed == null && getGatewayConfig().containsKey(toolName as String) && !_isLegacyEngineTool(toolName as String)) allowed = ["tool", "args"]
    if (allowed == null || !(args instanceof Map)) return
    def unknown = (args as Map).keySet().collect { it as String }.findAll {
        !allowed.contains(it) && it != "bestPracticeKey" && !it.startsWith("__")
    }
    if (!unknown && args.args != null && toolName in _toolCatalogIndexes().keyArgs) {
        if (!(args.args instanceof Map)) throw new IllegalArgumentException("args must be an object holding only bestPracticeKey. Pass the tool's own arguments at the top level. Nothing was changed.")
        def nested = args.args.keySet().collect { it as String } - 'bestPracticeKey'
        if (nested) throw new IllegalArgumentException("args takes only bestPracticeKey (got: ${nested.sort().join(', ')}). Pass the tool's own arguments at the top level. Nothing was changed.")
    }
    if (!unknown) return
    String hint = ''
    if (toolName == 'hub_update_device') hint = ' Note: device fields go in fields and driver preferences in preferences.'
    if (toolName == 'hub_get_device_health') {
        if (unknown.intersect(['staleHours', 'includeHealthy'])) hint += " Note: for devices with no recent activity use hub_list_devices(staleHours=N); for the hub's own device findings pass includeTroubleshooting: true."
        if (unknown.contains('cursor')) hint += " Note: to page the Troubleshooting Center findings pass troubleshootingCursor (with includeTroubleshooting: true)."
    }
    throw new IllegalArgumentException("Unknown ${_externalToolName(toolName as String)} argument${unknown.size() == 1 ? '' : 's'}: ${unknown.sort().join(', ')}. Nothing was changed. ${allowed ? "Valid arguments: ${allowed.join(', ')}." : 'This tool takes no arguments.'}${hint}")
}

// hub_call_device_replace(listOptions: true) short-circuits to a candidate READ before any
// write (see toolCallDeviceReplace). It is a read-only MODE of a write tool, so it
// answers to the Read master rather than the Write master.
// The tool itself stays a write -- only this argument shape is a read.
def _isDeviceReplaceOptionsOnlyCall(toolName, args) {
    return toolName == 'hub_call_device_replace' && (args instanceof Map) && args.listOptions == true
}

// hub_call_device_swap(review: true) only reads the hub's swap review, so it is a read the same way.
def _isDeviceSwapReviewCall(toolName, args) {
    return toolName == 'hub_call_device_swap' && (args instanceof Map) && args.review == true
}

// bpsChecked: the key was already validated for this slice's initial call (continuations).
def executeTool(toolName, args, boolean bpsChecked = false) {
    // Leaf tools run inside the load-limiter retry once; gateways re-enter here per sub-tool.
    // Kept outside the closure below: a closure's write to an @Field lands in the script binding, not the field.
    if (!loadLimiterRetryActive && !getGatewayConfig().containsKey(toolName)) {
        loadLimiterRetryActive = true
        try { return _executeToolWithLoadLimiterRetry(toolName, args, bpsChecked) }
        finally { loadLimiterRetryActive = false }
    }
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        _requireKnownTool(toolName as String)
        // opToken is GONE (replaced by standard MCP requestState continuation). A client
        // still sending one is running the removed idempotent-replay protocol and would
        // otherwise lose its duplicate-commit protection silently -- fail loud instead.
        if (args instanceof Map && args.containsKey("opToken")) {
            throw new IllegalArgumentException("opToken was removed: slow writes now continue automatically via standard MCP requestState, which also provides the idempotent replay opToken used to. Remove the opToken argument and update your client's tool catalog. See hub_get_tool_guide(section='slow_ops').")
        }
        // ---- Universal Read/Write master gate (issue #113) ----
        // Gateway NAMES are not leaf tools: they route to handleGateway (see switch
        // below) which re-enters executeTool per sub-tool, so the sub-tool is gated on
        // re-entry. Classifying a gateway name here would misfire (a hub_read_* gateway
        // is not in getReadOnlyToolNames()). Masters default ON -- only an explicit
        // `== false` blocks (null/unset => allowed).
        def isGatewayName = getGatewayConfig().containsKey(toolName)
        Map gate = isGatewayName ? null : _callGate(toolName as String, args)
        if (gate != null) _requireMaster(toolName as String, gate)

        // ---- Per-client token access (issue #457) ----
        // Below the masters and deny-only: a call on the main token (callerClient null) is untouched.
        String clientDenial = _clientToolDenial(toolName as String, args)
        if (clientDenial != null) throw new IllegalArgumentException(clientDenial)

        // ---- Mandatory best-practice acknowledgment gate (issue #299) ----
        // A keyed write needs its own guide section's key (_bpsSectionForTool); the block message
        // names the section, never the key. On unless explicitly false; the Spock harness and the
        // e2e env pin it off. _callGate lists the exemptions.
        if (gate?.keyed && settings.enableMandatoryBPS != false && !bpsChecked) {
            String bpsSection = _bpsSectionForTool(toolName)
            def bpsKey = hubBpsKeyFromArgs(args)
            if (!hubBpsKeyAccepted(bpsSection, bpsKey)) {
                throw new IllegalArgumentException(_bpsBlockMessage(bpsSection, bpsKey))
            }
        }

        // ---- Advanced per-tool/per-gateway overrides (issue #114) ----
        if (isGatewayName) {
            if ((settings.disabled_gateways ?: []).contains(toolName)) {
                throw new IllegalArgumentException("${toolName} is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.")
            }
        } else if (getEffectiveDisabledTools().contains(toolName)) {
            throw new IllegalArgumentException("${toolName} is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.")
        }

        // Custom Rule Engine gate. The tools also disappear from tools/list
        // (see getToolDefinitions), but a stale client cache could still call
        // them -- fail clearly here. See getCustomEngineMode() for the modes.
        def customEngineMode = getCustomEngineMode()
        def customReadonlyTools = ["hub_get_custom_rule", "hub_test_custom_rule",
                                   "hub_update_custom_rule"] as Set
        // Legacy custom-rule tools are named hub_<verb>_custom_rule (the `custom`
        // qualifier moved into the noun during the issue #105 hub_ rename), so detect
        // them by the _custom_rule suffix rather than a custom_ prefix. Use endsWith,
        // NOT contains: the gateway name `hub_manage_custom_rules` (plural) contains the
        // substring `_custom_rule`, so `contains` mis-fired this read-only gate on the
        // gateway itself -- bricking the entire hub_manage_custom_rules gateway in
        // readonly mode (engine OFF) before handleGateway could dispatch its allowed
        // read sub-tools (get/test/update). All 8 leaf tools end with `_custom_rule`;
        // the gateway ends with `_custom_rules`, so endsWith cleanly excludes it.
        if (toolName?.endsWith("_custom_rule")) {
            if (customEngineMode == "off") {
                throw new IllegalArgumentException("${toolName} is not available. 'Enable Custom Rule Engine' is OFF and the Read master is OFF. Turn on Custom Rule Engine to use the legacy custom-rule tools (hub_*_custom_rule), or use native Hubitat Rule Machine via hub_manage_native_rules_and_apps.")
            }
            if (customEngineMode == "readonly" && !customReadonlyTools.contains(toolName)) {
                throw new IllegalArgumentException("${toolName} is not available in read-only mode. The Custom Rule Engine toggle is OFF. Turn it ON in MCP Rule Server settings to use create/delete/export/import/clone operations. NOTE: the custom MCP rule engine is legacy -- for new rule work prefer hub_manage_native_rules_and_apps.")
            }
        }
        _rejectUnknownArgs(toolName, args)
        if (deviceReadContext != null && _deviceSnapshotRead(toolName, args)) {
            return _deviceReadSnapshot(toolName.toString(), args as Map, deviceReadContext)
        }
        switch (toolName) {
            // Device Tools
            case "hub_list_devices": return toolListDevices(args)
            case "hub_get_device": return toolGetDevice(args.deviceId, args.mode ?: "summary", args.sections, args.get("fields"), args.cursor, args.waitFor, args.__reqT0, args.dependentsCursor)
            case "hub_call_device_command": return toolSendCommand(args.deviceId, args.command, args.parameters, args.waitFor, args.commands, args.__reqT0, args.includeState != false)
            case "hub_call_device_swap": return toolCallDeviceSwap(args)
            case "hub_call_device_replace": return toolCallDeviceReplace(args)
            case "hub_list_device_events":
                // Recent-N for one device when no window/filter given; otherwise windowed
                // device history, per-app events (appId), or location-level events when
                // both deviceId and appId are omitted. Reject deviceId+appId loudly --
                // the recent-N route below would otherwise silently drop appId.
                if (args.deviceId != null && args.appId != null)
                    throw new IllegalArgumentException("deviceId and appId are mutually exclusive. Pass deviceId for device events, appId for events emitted by an installed app/rule, or neither for location events.")
                if (args.limit != null && (!(args.limit instanceof Number) || args.limit < 1 || args.limit != Math.floor(args.limit as double)))
                    throw new IllegalArgumentException("limit must be a whole number of at least 1; values over 500 read 500 (got: ${_describeValueForError(args.limit)})")
                // since/until bound a window -- like hoursBack/attribute they route to windowed
                // history mode, not the recent-N path.
                if (args.deviceId != null && args.hoursBack == null && args.attribute == null && args.since == null && args.until == null)
                    return toolGetDeviceEvents(args.deviceId, args.limit != null ? args.limit : 10)
                return toolGetDeviceHistory(args)
            // Rule Management - now using child apps
            case "hub_get_custom_rule":
                // ruleId omitted = list mode; detailed=true (requires ruleId) = diagnostics; else single rule.
                // Reject detailed-without-ruleId loudly rather than silently dropping detailed and listing.
                if (args.detailed == true && args.ruleId == null)
                    throw new IllegalArgumentException("detailed=true requires a ruleId (it returns per-rule diagnostics). Omit detailed to list all rules.")
                if (args.ruleId == null) return toolListRules(args)
                if (args.detailed == true) return toolGetRuleDiagnostics(args)
                return toolGetRule(args.ruleId)
            case "hub_create_custom_rule": return toolCreateRule(args)
            case "hub_update_custom_rule": return toolUpdateRule(args.ruleId, args, customEngineMode)
            case "hub_delete_custom_rule": return toolDeleteRule(args)
            // enable_rule/disable_rule merged into hub_update_custom_rule
            case "hub_test_custom_rule": return toolTestRule(args.ruleId)

            // System Tools
            case "hub_get_info": return toolGetHubInfo(args)
            case "hub_list_modes": return toolGetModes()
            case "hub_manage_mode": return toolManageMode(args)
            case "hub_set_mode_manager": return toolSetModeManager(args)
            case "hub_list_variables": return toolListVariables(args)
            case "hub_get_variable": return toolGetVariable(args)
            case "hub_set_variable": return toolSetVariable(args)
            case "hub_create_variable": return toolCreateVariable(args)
            case "hub_delete_variable": return toolDeleteHubVariable(args)
            case "hub_create_connector": return toolCreateConnector(args)
            case "hub_delete_connector": return toolRemoveConnector(args)
            case "hub_update_mcp_settings": return toolUpdateMcpSettings(args)
            case "hub_update_package": return toolUpdatePackage(args)
            case "hub_get_hsm_status": return toolGetHsmStatus()
            case "hub_set_hsm": return toolSetHsm(args.armCommand)
            case "hub_set_system_settings": return toolSetSystemSettings(args)
            case "hub_get_hub_mesh": return toolGetHubMesh(args)
            case "hub_update_hub_mesh": return toolUpdateHubMesh(args)

            // Captured State Management
            case "hub_list_captured_states": return toolListCapturedStates(args)
            case "hub_delete_captured_state": return toolDeleteCapturedState(args)

            // Debug Logging Tools
            case "hub_set_log_level": return toolSetLogLevel(args)
            case "hub_report_issue": return toolGenerateBugReport(args)

            // Rule Export/Import/Clone
            case "hub_export_custom_rule": return toolExportRule(args)
            case "hub_import_custom_rule": return toolImportRule(args)
            case "hub_clone_custom_rule": return toolCloneRule(args)

            // Hub platform/firmware install (the app-version + pending-firmware READS fold into hub_get_info)
            case "hub_update_firmware": return toolUpdateFirmware(args)

            // Read master Tools (hub_get_details + hub_get_health merged into hub_get_info)
            case "hub_list_apps": return toolListApps(args)
            case "hub_list_drivers": return toolListHubDrivers(args)
            case "hub_list_libraries": return toolListLibraries(args)
            case "hub_get_radio_details": return toolGetRadioDetails(args)

            // Monitoring Tools
            case "hub_get_logs": return toolGetHubLogs(args)
            case "hub_delete_logs": return toolDeleteLogs(args)
            case "hub_get_metrics": return toolGetHubPerformance(args)
            case "hub_get_device_health": return toolDeviceHealthCheck(args)
            case "hub_get_memory_history": return toolGetMemoryHistory(args)
            case "hub_call_gc": return toolForceGarbageCollection(args)

            // Write master Tools
            case "hub_create_backup": return toolCreateHubBackup(args)
            case "hub_delete_backup": return toolDeleteHubBackup(args)
            case "hub_reboot": return toolRebootHub(args)
            case "hub_shutdown": return toolShutdownHub(args)

            // Radio management (hub_manage_radio + destructive radio in hub_manage_destructive_ops)
            case "hub_set_zwave": return toolSetZwave(args)
            case "hub_set_zigbee": return toolSetZigbee(args)
            case "hub_call_zwave": return toolCallZwave(args)
            case "hub_call_zigbee": return toolCallZigbee(args)
            case "hub_call_matter": return toolCallMatter(args)
            case "hub_call_destructive_ops": return toolCallDestructiveOps(args)

            // Device Admin
            case "hub_delete_device": return toolDeleteDevice(args)

            // Virtual Device Management
            case "hub_manage_virtual_device": return toolManageVirtualDevice(args)
            case "hub_update_device": return toolUpdateDevice(args)
            case "hub_create_device": return toolCreateDevice(args)
            case "hub_get_compatible_devices": return toolGetCompatibleDevices(args)

            // Room Management
            case "hub_list_rooms": return toolListRooms(args)
            case "hub_get_room": return toolGetRoom(args)
            case "hub_create_room": return toolCreateRoom(args)
            case "hub_delete_room": return toolDeleteRoom(args)
            case "hub_update_room": return toolUpdateRoom(args)

            // Hub Admin App Configuration Read
            case "hub_set_rule": return toolSetRule(args)
            case "hub_get_app_config": return toolGetAppConfig(args)

            // Hub Admin App/Driver Management
            case "hub_get_source": return toolGetSource(args)
            case "hub_create_app": return toolCreateApp(args)
            case "hub_create_driver": return toolCreateDriver(args)
            case "hub_update_app": return toolUpdateAppCode(args)
            case "hub_update_driver": return toolUpdateDriverCode(args)
            case "hub_delete_item": return toolDeleteItem(args)

            // Hub Admin Library Management
            case "hub_create_library": return toolCreateLibrary(args)
            case "hub_update_library": return toolUpdateLibraryCode(args)
            case "hub_install_bundle": return toolInstallBundle(args)
            case "hub_list_bundles": return toolListBundles(args)
            case "hub_delete_bundle": return toolDeleteBundle(args)
            case "hub_export_bundle": return toolExportBundle(args)

            // Item Backup Tools
            case "hub_list_backups": return toolListItemBackups(args)
            case "hub_get_backup": return toolGetItemBackup(args)
            case "hub_restore_backup": return toolRestoreItemBackup(args)

            // File Manager Tools
            case "hub_list_files": return toolListFiles(args)
            case "hub_read_file": return toolReadFile(args)
            case "hub_write_file": return toolWriteFile(args)
            case "hub_delete_file": return toolDeleteFile(args)

            // HPM Package State
            case "hub_list_hpm_packages": return toolListHpmPackagesWithDrift(args)

            // Rule Machine runtime
            case "hub_list_rules": return toolListRmRules(args)
            case "hub_call_rule": return toolRunRmRule(args)
            case "hub_set_rule_private_boolean": return toolSetRmRuleBoolean(args)

            // Native Rule Machine CRUD (hub admin-layer; backups flow through
            // hub_list_backups (hub_read_apps_code) + hub_restore_backup (hub_manage_backup))
            case "hub_set_native_app": return toolSetNativeApp(args)
            case "hub_set_app_disabled": return toolSetAppDisabled(args)
            case "hub_delete_native_app": return toolDeleteNativeApp(args)
            case "hub_clone_native_app": return toolCloneNativeApp(args)
            case "hub_export_native_app": return toolExportNativeApp(args)
            case "hub_import_native_app": return toolImportNativeApp(args)
            case "hub_get_rule": return toolGetNativeRule(args)

            // Visual Rules Builder (Vue-JSON apps; impl in McpVisualRulesLib)
            case "hub_get_visual_rule": return toolGetVisualRule(args)
            case "hub_set_visual_rule": return toolSetVisualRule(args)

            // Dashboard CRUD -- Easy (classic /dashboard/* endpoints) + legacy Hubitat® Dashboards; impl in McpDashboardsLib
            case "hub_list_dashboards": return _dashboardPublic(toolListDashboards(args))
            case "hub_get_dashboard": return _dashboardPublic(toolGetDashboard(args))
            case "hub_create_dashboard": return _dashboardPublic(toolCreateDashboard(args))
            case "hub_update_dashboard": return _dashboardPublic(toolUpdateDashboard(args))
            case "hub_delete_dashboard": return toolDeleteDashboard(args)

            // Tool Guide
            case "hub_get_tool_guide": return toolGetToolGuide(args.section, args.cursor, [platformApiSearch: args.platformApiSearch, platformApiPage: args.platformApiPage])

            // Tool Search (BM25)
            case "hub_search_tools": return toolSearchTools(args)

            // Category Gateway Proxy Tools
            case "hub_read_apps_code":
            case "hub_read_devices":
            case "hub_read_diagnostics":
            case "hub_read_files":
            case "hub_read_rooms":
            case "hub_read_rules":
            case "hub_read_variables":
            case "hub_read_dashboards":
            case "hub_manage_backup":
            case "hub_manage_code":
            case "hub_manage_custom_rules":
            case "hub_manage_destructive_ops":
            case "hub_manage_devices":
            case "hub_manage_diagnostics":
            case "hub_manage_files":
            case "hub_manage_logs":
            case "hub_manage_mcp":
            case "hub_manage_native_rules_and_apps":
            case "hub_manage_radio":
            case "hub_manage_rooms":
            case "hub_manage_rule_machine":
            case "hub_manage_variables":
            case "hub_manage_dashboards":
                // Flat-mode guard: gateways are not advertised on tools/list when useGateways=false,
                // so a gateway-name call here is almost certainly a stale/cached client. Returning
                // the gateway catalog would silently contradict the user's intent — fail loud with
                // a hint pointing at the real sub-tools instead.
                if (settings.useGateways == false) {
                    // Filter the hint against the live flat catalog so we don't recommend tools
                    // that other settings (such as the Read/Write masters) have also hidden.
                    def visibleNames = getToolDefinitions()*.name as Set
                    def subTools = (getGatewayConfig()[toolName]?.tools ?: []).findAll { visibleNames.contains(it) }
                    def hint = subTools
                        ? "Call the underlying tool directly: ${subTools.collect(this.&_externalToolName).join(', ')}. Refresh tools/list to see the flat catalog."
                        : "All sub-tools of this gateway are also disabled by other server toggles (such as the Read/Write masters). Enable those toggles or refresh tools/list."
                    return [
                        isError: true,
                        error: "Gateway tool '${_externalToolName(toolName as String)}' is disabled — useGateways is OFF in this server's preferences.",
                        hint: hint
                    ]
                }
                return handleGateway(toolName, args.tool, args.args, (args instanceof Map) ? args.__reqT0 : null, bpsChecked)

            default:
                throw new IllegalArgumentException("Unknown tool: ${_externalToolName(toolName as String)}")
        }
    }.call(null)
}


// ==================== RULE TOOLS (Child App Based) ====================


// toolEnableRule/toolDisableRule/toolToggleRule removed in v0.8.1 (dead code since v0.8.0 merged into hub_update_custom_rule)


// ===== Variable access for the legacy custom-rule child app =====


// Helper method for child apps to get variable values. Issue #92: switched
// to the modern getGlobalVar API so this sees every hub variable, not just
// connector-exposed ones.
def getVariableValue(name) {
    try {
        def hubVar = getGlobalVar(name)
        if (hubVar != null) return hubVar.value
    } catch (Exception e) {
        // Hub variable lookup failed — fall through to rule_engine namespace.
        // Logged at DEBUG so investigators can tell whether the lookup
        // genuinely missed (no such variable) or errored for some other reason.
        mcpLog("debug", "hub-vars", "getVariableValue: hub lookup for '${name}' threw ${e.class.simpleName}: ${e.message}")
    }
    return state.ruleVariables?.get(name)
}

// Helper method for child apps to set rule-scoped variables
def setRuleVariable(name, value) {
    if (!state.ruleVariables) state.ruleVariables = [:]
    state.ruleVariables.put(name, value)
    return value
}


// ==================== VALIDATION FUNCTIONS ====================

// Valid comparison operators for triggers and conditions
// Accepts both symbolic ("==","!=") and word ("equals","not_equals") forms
def getValidOperators() {
    return ["==", "!=", ">", "<", ">=", "<=", "equals", "not_equals"]
}

// Normalize operator to the word form used by the runtime evaluator
// Accepts both "==" and "equals" (and "!=" / "not_equals")
def normalizeOperator(operator) {
    if (operator == null) return null
    switch (operator) {
        case "==": return "equals"
        case "!=": return "not_equals"
        default: return operator
    }
}

// Normalize all operators in a rule's triggers, conditions, and actions
// Converts symbolic operators ("==", "!=") to word form ("equals", "not_equals")
// so they match the evaluateComparison() switch cases in the child app
// Normalize trigger format - converts common sunrise/sunset trigger variations to canonical form
// Canonical form: {"type": "time", "sunrise": true, "offset": N} or {"type": "time", "sunset": true, "offset": N}
// Accepted variations:
//   {"type": "time", "time": "sunrise", "offset": 30}  -> {"type": "time", "sunrise": true, "offset": 30}
//   {"type": "time", "time": "sunset"}                  -> {"type": "time", "sunset": true}
//   {"type": "sunrise", "offset": 30}                   -> {"type": "time", "sunrise": true, "offset": 30}
//   {"type": "sunset"}                                  -> {"type": "time", "sunset": true}
//   {"type": "sun", "event": "sunrise", "offset": 30}   -> {"type": "time", "sunrise": true, "offset": 30}
//   {"type": "time", "sunEvent": "sunrise", "offsetMinutes": 30} -> {"type": "time", "sunrise": true, "offset": 30}
def normalizeTrigger(trigger) {
    def normalized = new LinkedHashMap(trigger)

    // Handle {"type": "sunrise"} or {"type": "sunset"} - convert type to "time" and set flag
    if (normalized.type in ["sunrise", "sunset"]) {
        def sunType = normalized.type
        normalized.type = "time"
        normalized.put(sunType, true)
        return normalized
    }

    // Handle {"type": "sun", "event": "sunrise/sunset"}
    if (normalized.type == "sun" && normalized.event in ["sunrise", "sunset"]) {
        normalized.type = "time"
        normalized.put(normalized.event, true)
        normalized.remove("event")
        return normalized
    }

    // Handle {"type": "time", "time": "sunrise/sunset"} - time field has sun event name instead of HH:mm
    if (normalized.type == "time" && normalized.time in ["sunrise", "sunset"]) {
        def sunType = normalized.time
        normalized.remove("time")
        normalized.put(sunType, true)
        return normalized
    }

    // Handle {"type": "time", "sunEvent": "sunrise/sunset", "offsetMinutes": N}
    if (normalized.type == "time" && normalized.sunEvent in ["sunrise", "sunset"]) {
        normalized.put(normalized.sunEvent, true)
        if (normalized.offsetMinutes != null && normalized.offset == null) {
            normalized.offset = normalized.offsetMinutes
        }
        normalized.remove("sunEvent")
        normalized.remove("offsetMinutes")
        return normalized
    }

    return normalized
}

def normalizeRuleOperators(args) {
    args.triggers?.each { trigger ->
        if (trigger.operator) trigger.operator = normalizeOperator(trigger.operator)
    }
    args.conditions?.each { condition ->
        if (condition.operator) condition.operator = normalizeOperator(condition.operator)
    }
    args.actions?.each { action ->
        normalizeActionOperators(action)
    }
}

// Recursively normalize operators in actions (handles nested if_then_else and repeat)
def normalizeActionOperators(action) {
    if (action.type == "if_then_else") {
        if (action.condition?.operator) action.condition.operator = normalizeOperator(action.condition.operator)
        action.thenActions?.each { normalizeActionOperators(it) }
        action.elseActions?.each { normalizeActionOperators(it) }
    } else if (action.type == "repeat") {
        action.actions?.each { normalizeActionOperators(it) }
    }
}

// Valid button actions
def getValidButtonActions() {
    return ["pushed", "held", "doubleTapped", "released"]
}

// Maximum duration in seconds (2 hours)
def getMaxDurationSeconds() {
    return 7200
}

// Validate time format HH:mm
def isValidTimeFormat(timeStr) {
    if (!timeStr) return false
    def pattern = /^([01]?[0-9]|2[0-3]):[0-5][0-9]$/
    return timeStr ==~ pattern
}

// Validate and normalize operator field
def validateOperator(operator, context) {
    if (operator != null && !getValidOperators().contains(operator)) {
        throw new IllegalArgumentException("${context}: Invalid operator '${operator}'. Valid operators: ${getValidOperators().join(', ')}")
    }
}

// Validate duration field
def validateDuration(duration, context) {
    if (duration != null) {
        def durationValue
        try {
            durationValue = duration as Integer
        } catch (Exception e) {
            throw new IllegalArgumentException("${context}: Duration must be a valid number")
        }
        if (durationValue < 0) {
            throw new IllegalArgumentException("${context}: Duration cannot be negative")
        }
        if (durationValue > getMaxDurationSeconds()) {
            throw new IllegalArgumentException("${context}: Duration cannot exceed ${getMaxDurationSeconds()} seconds (2 hours). Provided: ${durationValue} seconds")
        }
    }
}

// Validate button action field
def validateButtonAction(action, context) {
    if (action != null && !getValidButtonActions().contains(action)) {
        throw new IllegalArgumentException("${context}: Invalid button action '${action}'. Valid actions: ${getValidButtonActions().join(', ')}")
    }
}

// Validate time string format (HH:mm)
def validateTimeFormat(timeStr, context) {
    if (timeStr != null && !isValidTimeFormat(timeStr)) {
        throw new IllegalArgumentException("${context}: Invalid time format '${timeStr}'. Expected format: HH:mm (e.g., 08:30, 23:45)")
    }
}

def validateTrigger(trigger) {
    if (!trigger.type) {
        throw new IllegalArgumentException("Trigger type is required")
    }

    switch (trigger.type) {
        case "device_event":
            // Support single device (deviceId) or multi-device (deviceIds array)
            if (!trigger.deviceId && !trigger.deviceIds) throw new IllegalArgumentException("device_event trigger requires deviceId or deviceIds")
            if (!trigger.attribute) throw new IllegalArgumentException("device_event trigger requires attribute")
            if (trigger.deviceId) {
                if (!findDevice(trigger.deviceId)) throw new IllegalArgumentException("Device not found: ${trigger.deviceId}")
            }
            if (trigger.deviceIds) {
                if (!(trigger.deviceIds instanceof List) || trigger.deviceIds.size() == 0) {
                    throw new IllegalArgumentException("device_event trigger deviceIds must be a non-empty list")
                }
                trigger.deviceIds.each { devId ->
                    if (!findDevice(devId)) throw new IllegalArgumentException("Device not found: ${devId}")
                }
                // Validate matchMode if present
                if (trigger.matchMode && !["any", "all"].contains(trigger.matchMode)) {
                    throw new IllegalArgumentException("device_event trigger matchMode must be 'any' or 'all' (got '${trigger.matchMode}')")
                }
            }
            // Validate operator if present
            validateOperator(trigger.operator, "device_event trigger")
            // Validate duration if present (for debouncing)
            validateDuration(trigger.duration, "device_event trigger")
            break
        case "button_event":
            if (!trigger.deviceId) throw new IllegalArgumentException("button_event trigger requires deviceId")
            if (!findDevice(trigger.deviceId)) throw new IllegalArgumentException("Device not found: ${trigger.deviceId}")
            // Validate button action if present
            validateButtonAction(trigger.action, "button_event trigger")
            break
        case "time":
            if (!trigger.time && !trigger.sunrise && !trigger.sunset) {
                throw new IllegalArgumentException("time trigger requires time (HH:mm), sunrise, or sunset. Examples: {\"type\":\"time\",\"time\":\"08:30\"}, {\"type\":\"time\",\"sunrise\":true,\"offset\":30}")
            }
            // Validate time format if time is specified (not sunrise/sunset)
            if (trigger.time) {
                validateTimeFormat(trigger.time, "time trigger")
            }
            // Validate offset for sunrise/sunset triggers
            if ((trigger.sunrise || trigger.sunset) && trigger.offset != null) {
                def offsetValue
                try {
                    offsetValue = trigger.offset as Integer
                } catch (Exception e) {
                    throw new IllegalArgumentException("time trigger: offset must be a number (minutes), got '${trigger.offset}'")
                }
                if (offsetValue < -180 || offsetValue > 180) {
                    throw new IllegalArgumentException("time trigger: offset must be between -180 and 180 minutes, got ${offsetValue}")
                }
            }
            break
        case "periodic":
            if (trigger.interval == null) {
                throw new IllegalArgumentException("periodic trigger requires interval")
            }
            def periodicInterval = trigger.interval as Integer
            def periodicUnit = trigger.unit ?: "minutes"
            if (periodicInterval < 1) {
                throw new IllegalArgumentException("periodic trigger interval must be at least 1")
            }
            switch (periodicUnit) {
                case "minutes":
                    if (periodicInterval > 59) throw new IllegalArgumentException("periodic trigger interval for minutes must be 1-59 (got ${periodicInterval}). Use hours for larger intervals.")
                    break
                case "hours":
                    if (periodicInterval > 23) throw new IllegalArgumentException("periodic trigger interval for hours must be 1-23 (got ${periodicInterval}). Use days for larger intervals.")
                    break
                case "days":
                    if (periodicInterval > 31) throw new IllegalArgumentException("periodic trigger interval for days must be 1-31 (got ${periodicInterval})")
                    break
                default:
                    throw new IllegalArgumentException("periodic trigger unit must be minutes, hours, or days (got ${periodicUnit})")
            }
            break
        case "mode_change":
            break
        case "hsm_change":
            break
        default:
            throw new IllegalArgumentException("Unknown trigger type: ${trigger.type}")
    }
}

def validateCondition(condition) {
    if (!condition.type) {
        throw new IllegalArgumentException("Condition type is required")
    }

    switch (condition.type) {
        case "device_state":
            if (!condition.deviceId) throw new IllegalArgumentException("device_state condition requires deviceId")
            if (!condition.attribute) throw new IllegalArgumentException("device_state condition requires attribute")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            // Validate operator if present
            validateOperator(condition.operator, "device_state condition")
            // Bug fix: require value when an operator is specified
            if (condition.operator && condition.value == null) {
                throw new IllegalArgumentException("device_state condition requires value when operator is specified")
            }
            break
        case "device_was":
            if (!condition.deviceId) throw new IllegalArgumentException("device_was condition requires deviceId")
            if (!condition.attribute) throw new IllegalArgumentException("device_was condition requires attribute")
            if (condition.forSeconds == null) throw new IllegalArgumentException("device_was condition requires forSeconds")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            // Validate operator if present
            validateOperator(condition.operator, "device_was condition")
            // Require value when operator is specified (same as device_state)
            if (condition.operator && condition.value == null) {
                throw new IllegalArgumentException("device_was condition requires value when operator is specified")
            }
            // Validate forSeconds duration (for "state for X seconds" checks)
            validateDuration(condition.forSeconds, "device_was condition")
            break
        case "time_range":
            // Accept both new (start/end) and old (startTime/endTime) field names for compatibility
            def startVal = condition.start ?: condition.startTime
            def endVal = condition.end ?: condition.endTime
            // Sunrise/sunset boundaries are not implemented in the rule engine — reject them
            if (condition.startSunrise || condition.startSunset || condition.endSunrise || condition.endSunset) {
                throw new IllegalArgumentException("time_range condition does not support sunrise/sunset boundaries. Use fixed HH:mm times for start and end.")
            }
            if (!startVal) {
                throw new IllegalArgumentException("time_range condition requires start time")
            }
            if (!endVal) {
                throw new IllegalArgumentException("time_range condition requires end time")
            }
            // Validate time format for start/end if specified (not sunrise/sunset)
            if (startVal) {
                validateTimeFormat(startVal, "time_range condition start")
            }
            if (endVal) {
                validateTimeFormat(endVal, "time_range condition end")
            }
            break
        case "mode":
            if (!condition.mode && !condition.modes) {
                throw new IllegalArgumentException("mode condition requires mode or modes")
            }
            // Validate operator if present (mode supports 'in' and 'not_in')
            if (condition.operator && !["in", "not_in"].contains(condition.operator)) {
                throw new IllegalArgumentException("mode condition: Invalid operator '${condition.operator}'. Valid operators: in, not_in")
            }
            break
        case "variable":
            if (!condition.variableName) throw new IllegalArgumentException("variable condition requires variableName")
            // Validate operator if present
            validateOperator(condition.operator, "variable condition")
            // Bug fix: require value when an operator is specified
            if (condition.operator && condition.value == null) {
                throw new IllegalArgumentException("variable condition requires value when operator is specified")
            }
            break
        case "days_of_week":
            if (!condition.days) throw new IllegalArgumentException("days_of_week condition requires days array")
            // Validate day names
            def validDays = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"]
            condition.days.each { day ->
                if (!validDays.contains(day)) {
                    throw new IllegalArgumentException("days_of_week condition: Invalid day '${day}'. Valid days: ${validDays.join(', ')}")
                }
            }
            break
        case "sun_position":
            if (!condition.position) throw new IllegalArgumentException("sun_position condition requires position (up/down)")
            def validPositions = ["up", "down"]
            if (!validPositions.contains(condition.position)) {
                throw new IllegalArgumentException("sun_position condition: Invalid position '${condition.position}'. Valid positions: ${validPositions.join(', ')}")
            }
            break
        case "hsm_status":
            if (!condition.status) throw new IllegalArgumentException("hsm_status condition requires status")
            def validHsmStatuses = ["disarmed", "armedAway", "armedHome", "armedNight", "armingAway", "armingHome", "armingNight"]
            if (!validHsmStatuses.contains(condition.status)) {
                throw new IllegalArgumentException("hsm_status condition: Invalid status '${condition.status}'. Valid statuses: ${validHsmStatuses.join(', ')}")
            }
            break
        case "presence":
            if (!condition.deviceId) throw new IllegalArgumentException("presence condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            break
        case "lock":
            if (!condition.deviceId) throw new IllegalArgumentException("lock condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            break
        case "thermostat_mode":
            if (!condition.deviceId) throw new IllegalArgumentException("thermostat_mode condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            break
        case "thermostat_state":
            if (!condition.deviceId) throw new IllegalArgumentException("thermostat_state condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            break
        case "illuminance":
            if (!condition.deviceId) throw new IllegalArgumentException("illuminance condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            // Validate operator if present (for threshold comparisons)
            validateOperator(condition.operator, "illuminance condition")
            break
        case "power":
            if (!condition.deviceId) throw new IllegalArgumentException("power condition requires deviceId")
            if (!findDevice(condition.deviceId)) throw new IllegalArgumentException("Device not found: ${condition.deviceId}")
            // Validate operator if present (for threshold comparisons)
            validateOperator(condition.operator, "power condition")
            break
        case "expression":
            throw new IllegalArgumentException("expression condition type is not supported (Eval.me() is not allowed in Hubitat sandbox)")

        default:
            throw new IllegalArgumentException("Unknown condition type: ${condition.type}")
    }
}

def validateAction(action) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (!action.type) {
            throw new IllegalArgumentException("Action type is required")
        }

        switch (action.type) {
            case "device_command":
                if (!action.deviceId) throw new IllegalArgumentException("device_command action requires deviceId")
                if (!action.command) throw new IllegalArgumentException("device_command action requires command")
                def device = findDevice(action.deviceId)
                if (!device) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                def supportedCommands = device.supportedCommands?.collect { it.name }
                if (!supportedCommands?.contains(action.command)) {
                    throw new IllegalArgumentException("Device ${device.label} does not support command: ${action.command}")
                }
                break
            case "toggle_device":
                if (!action.deviceId) throw new IllegalArgumentException("toggle_device action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                break
            case "activate_scene":
                if (!action.sceneDeviceId) throw new IllegalArgumentException("activate_scene action requires sceneDeviceId")
                if (!findDevice(action.sceneDeviceId)) throw new IllegalArgumentException("Device not found: ${action.sceneDeviceId}")
                break
            case "set_variable":
                if (!action.variableName) throw new IllegalArgumentException("set_variable action requires variableName")
                break
            case "set_local_variable":
                if (!action.variableName) throw new IllegalArgumentException("set_local_variable action requires variableName")
                break
            case "set_mode":
                if (!action.mode) throw new IllegalArgumentException("set_mode action requires mode")
                def validModes = location.modes?.collect { it.name }
                if (validModes && !validModes.contains(action.mode)) {
                    throw new IllegalArgumentException("set_mode: invalid mode '${action.mode}'. Valid modes: ${validModes.join(', ')}")
                }
                break
            case "set_hsm":
                if (!action.status) throw new IllegalArgumentException("set_hsm action requires status")
                def validHsmActions = ["armAway", "armHome", "armNight", "disarm"]
                if (!validHsmActions.contains(action.status)) {
                    throw new IllegalArgumentException("set_hsm: invalid status '${action.status}'. Valid values: ${validHsmActions.join(', ')}")
                }
                break
            case "delay":
                if (action.seconds == null) throw new IllegalArgumentException("delay action requires seconds")
                if (action.seconds < 0) throw new IllegalArgumentException("delay action: seconds cannot be negative")
                break
            case "if_then_else":
                if (!action.condition) throw new IllegalArgumentException("if_then_else action requires condition")
                if (!action.thenActions) throw new IllegalArgumentException("if_then_else action requires thenActions")
                validateCondition(action.condition)
                action.thenActions.each { validateAction(it) }
                action.elseActions?.each { validateAction(it) }
                break
            case "cancel_delayed":
                break
            case "repeat":
                def repeatTimes = action.times != null ? action.times : action.count
                if (repeatTimes == null) throw new IllegalArgumentException("repeat action requires times (or count)")
                if (repeatTimes < 1) throw new IllegalArgumentException("repeat action: times must be at least 1")
                if (!action.actions) throw new IllegalArgumentException("repeat action requires actions")
                action.actions.each { validateAction(it) }
                break
            case "stop":
                break
            case "log":
                if (!action.message) throw new IllegalArgumentException("log action requires message")
                break
            case "set_level":
                if (!action.deviceId) throw new IllegalArgumentException("set_level action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (action.level == null) throw new IllegalArgumentException("set_level action requires level")
                break
            case "set_color":
                if (!action.deviceId) throw new IllegalArgumentException("set_color action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                break
            case "set_color_temperature":
                if (!action.deviceId) throw new IllegalArgumentException("set_color_temperature action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (action.temperature == null) throw new IllegalArgumentException("set_color_temperature action requires temperature")
                break
            case "lock":
            case "unlock":
                if (!action.deviceId) throw new IllegalArgumentException("${action.type} action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                break
            case "capture_state":
                if (!action.deviceIds) throw new IllegalArgumentException("capture_state action requires deviceIds")
                break
            case "restore_state":
                break
            case "send_notification":
                if (!action.deviceId) throw new IllegalArgumentException("send_notification action requires deviceId")
                if (!action.message) throw new IllegalArgumentException("send_notification action requires message")
                break
            case "set_thermostat":
                if (!action.deviceId) throw new IllegalArgumentException("set_thermostat action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (!action.thermostatMode && action.heatingSetpoint == null && action.coolingSetpoint == null && !action.fanMode) {
                    throw new IllegalArgumentException("set_thermostat requires at least one of: thermostatMode, heatingSetpoint, coolingSetpoint, fanMode")
                }
                if (action.thermostatMode && !["heat", "cool", "auto", "off", "emergency heat"].contains(action.thermostatMode)) {
                    throw new IllegalArgumentException("set_thermostat: invalid thermostatMode '${action.thermostatMode}'")
                }
                def isCelsius = location.temperatureScale == "C"
                def minSetpoint = isCelsius ? 4 : 40
                def maxSetpoint = isCelsius ? 38 : 100
                if (action.heatingSetpoint != null && (action.heatingSetpoint < minSetpoint || action.heatingSetpoint > maxSetpoint)) {
                    throw new IllegalArgumentException("set_thermostat: heatingSetpoint must be ${minSetpoint}-${maxSetpoint}")
                }
                if (action.coolingSetpoint != null && (action.coolingSetpoint < minSetpoint || action.coolingSetpoint > maxSetpoint)) {
                    throw new IllegalArgumentException("set_thermostat: coolingSetpoint must be ${minSetpoint}-${maxSetpoint}")
                }
                if (action.fanMode && !["auto", "on", "circulate"].contains(action.fanMode)) {
                    throw new IllegalArgumentException("set_thermostat: invalid fanMode '${action.fanMode}'")
                }
                break
            case "http_request":
                if (!action.url) throw new IllegalArgumentException("http_request action requires url")
                if (!(action.url.startsWith("http://") || action.url.startsWith("https://"))) {
                    throw new IllegalArgumentException("http_request: url must start with http:// or https://")
                }
                if (action.method && !["GET", "POST"].contains(action.method)) {
                    throw new IllegalArgumentException("http_request: method must be GET or POST")
                }
                if (action.method == "POST" && !action.body) {
                    throw new IllegalArgumentException("http_request: body is required for POST requests")
                }
                break
            case "speak":
                if (!action.deviceId) throw new IllegalArgumentException("speak action requires deviceId")
                if (!action.message) throw new IllegalArgumentException("speak action requires message")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                break
            case "comment":
                if (!action.text) throw new IllegalArgumentException("comment action requires text")
                break
            case "set_valve":
                if (!action.deviceId) throw new IllegalArgumentException("set_valve action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (!action.command) throw new IllegalArgumentException("set_valve action requires command")
                if (!["open", "close"].contains(action.command)) {
                    throw new IllegalArgumentException("set_valve: command must be 'open' or 'close'")
                }
                break
            case "set_fan_speed":
                if (!action.deviceId) throw new IllegalArgumentException("set_fan_speed action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (!action.speed) throw new IllegalArgumentException("set_fan_speed action requires speed")
                if (!["low", "medium-low", "medium", "medium-high", "high", "on", "off", "auto"].contains(action.speed)) {
                    throw new IllegalArgumentException("set_fan_speed: invalid speed '${action.speed}'")
                }
                break
            case "set_shade":
                if (!action.deviceId) throw new IllegalArgumentException("set_shade action requires deviceId")
                if (!findDevice(action.deviceId)) throw new IllegalArgumentException("Device not found: ${action.deviceId}")
                if (action.command == null && action.position == null) {
                    throw new IllegalArgumentException("set_shade action requires command or position")
                }
                if (action.command && !["open", "close"].contains(action.command)) {
                    throw new IllegalArgumentException("set_shade: command must be 'open' or 'close'")
                }
                if (action.position != null && (action.position < 0 || action.position > 100)) {
                    throw new IllegalArgumentException("set_shade: position must be 0-100")
                }
                break
            case "variable_math":
                if (!action.variableName) throw new IllegalArgumentException("variable_math action requires variableName")
                if (!action.operation) throw new IllegalArgumentException("variable_math action requires operation")
                if (!["add", "subtract", "multiply", "divide", "modulo", "set"].contains(action.operation)) {
                    throw new IllegalArgumentException("variable_math: operation must be one of: add, subtract, multiply, divide, modulo, set")
                }
                if (action.operand == null) throw new IllegalArgumentException("variable_math action requires operand")
                if (action.scope && !["local", "global"].contains(action.scope)) {
                    throw new IllegalArgumentException("variable_math: scope must be 'local' or 'global'")
                }
                break
            default:
                throw new IllegalArgumentException("Unknown action type: ${action.type}")
        }
    }.call(null)
}

// ==================== HELPER FUNCTIONS ====================

def findDevice(deviceId) {
    if (!deviceId) return null
    // Search selected devices first, then MCP-managed child devices (virtual devices)
    def device = settings.selectedDevices?.find { it.id.toString() == deviceId.toString() }
    if (!device) {
        device = getChildDevices()?.find { it.id.toString() == deviceId.toString() }
    }
    return device
}

// Expose devices to child apps
def getSelectedDevices() {
    return settings.selectedDevices
}


// ==================== HUB SECURITY & INTERNAL API HELPERS ====================

// Single source for the hub's internal API base URI (was an 11x-repeated literal).
def hubBaseUri() { "http://127.0.0.1:8080" }

def _firmwareAtLeast(fw, String target) {
    // Compare dotted firmware versions segment-by-segment, numerically. Returns true when fw >=
    // target. Missing/BLANK fw returns true (assume modern) -- safe where a newer endpoint is the
    // right fallback. A non-numeric segment scores 0, so a wholly unparseable string compares BELOW
    // any real target. A caller that must not assume modern gates the blank case itself
    // (see _hubSecurityObsolete).
    if (fw == null || !fw.toString().trim()) return true
    def fwParts = fw.toString().trim().split("\\.")
    def tgtParts = target.split("\\.")
    int n = Math.max(fwParts.size(), tgtParts.size())
    for (int i = 0; i < n; i++) {
        String fwSeg = (i < fwParts.size()) ? fwParts[i] : "0"
        String tgtSeg = (i < tgtParts.size()) ? tgtParts[i] : "0"
        int a = fwSeg.isInteger() ? fwSeg.toInteger() : 0
        int b = tgtSeg.isInteger() ? tgtSeg.toInteger() : 0
        if (a != b) return a > b
    }
    return true  // all segments equal -> >= holds
}

// Timeout rationale: reads are fast localhost fetches; writes (native-RM wizard steps,
// large app/driver/library save+compile) can legitimately take minutes.
def hubReadTimeoutSec() { 30 }
def hubWriteTimeoutSec() { 420 }

def _parseSinceArg(since) {
    if (since instanceof Number) {
        return new Date(since.toLong())
    }
    def s = since.toString().trim()
    if (s.isEmpty()) return null
    if (s.isLong()) return new Date(s.toLong())
    // Z means UTC -- swap it for the equivalent numeric offset so the offset-bearing
    // formats below interpret the wall-clock as UTC rather than hub-local.
    if (s.endsWith("Z")) s = s.substring(0, s.length() - 1) + "+0000"
    def formats = [
        "yyyy-MM-dd'T'HH:mm:ss.SSSZ",   // canonical round-trip: 2026-06-23T10:00:00.000-0600
        "yyyy-MM-dd'T'HH:mm:ssZ",       // no millis, offset:    2026-06-23T10:00:00-0600 (the Devices page's lastActivity)
        // Colon-bearing offsets (2026-06-23T10:00:00-06:00).
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
    ]
    // NOTE: Date.parse() is backed by a lenient SimpleDateFormat, so a structurally-valid
    // but out-of-range field (e.g. month 13) parses to a rolled-over date rather than
    // failing here -- a malformed bookmark shifts the window instead of erroring. Callers
    // should round-trip the emitted 'date'/'sinceTimestamp' strings, which are always valid.
    for (fmt in formats) {
        // probe-parse: any exception means this format didn't match -- try the next
        try { return Date.parse(fmt, s) } catch (Exception ignored) {}
    }
    return null
}

// Firmware at which the Hub Security credential settings are retired. Hubitat exempts an
// app's own loopback requests to 127.0.0.1:8080 from the admin-UI login (Hubitat staff,
// community topic 143694, 2024-10-14), so these credentials do nothing: verified live on
// 2.5.1.181 with Hub Login Security enforcing -- /hub/advanced/*, /hub2/hubData and
// /hub/details/json all 302 a LAN browser to /login while returning real data through
// hubInternal*. The exact firmware that introduced the exemption is unknown, so the gate sits
// at a version we have actually tested rather than the earliest that might work.
def hubSecurityRetiredFw() { "2.5.0" }

// Blank/unreadable firmware must NOT count as modern here: _firmwareAtLeast assumes modern for a
// blank string, which would wipe a working install's credentials on a hub we could not identify.
private boolean _hubSecurityObsolete() {
    String fw = null
    def readErr = null
    try { fw = location?.hub?.firmwareVersionString?.toString()?.trim() } catch (Exception e) { readErr = e }
    if (!fw) {
        // Announce a THROWN read once -- an absent/blank version is a normal unknown, but an
        // exception is the case the catch would otherwise swallow. Once, because this runs on
        // every hubInternal* call.
        if (readErr != null && state.hubSecurityFwUnreadable != true) {
            state.hubSecurityFwUnreadable = true
            mcpLog("warn", "hub-admin", "Could not read the firmware version (${readErr.class.simpleName}: ${readErr.message}); keeping the Hub Security credential path (it retires on ${hubSecurityRetiredFw()}+)")
        }
        return false
    }
    return _firmwareAtLeast(fw, hubSecurityRetiredFw())
}

private boolean _hubFirmwareReadable() {
    try {
        return location?.hub?.firmwareVersionString?.toString()?.trim() as boolean
    } catch (Exception e) {
        mcpLog("debug", "hub-admin", "Hub Security: firmware version unreadable (${e.class.simpleName}): ${e.message}")
        return false
    }
}

// Request-path entry: settles once per class load, so warm requests read neither state nor firmware.
// An unreadable firmware or a failed shed stays unsettled and is retried at most once a minute.
private void _retireHubSecuritySettingsOnce() {
    String appKey = _stateOwnerKey()
    synchronized (HUB_SECURITY_CHECKED) {
        if (HUB_SECURITY_CHECKED.contains(appKey)) return
        def retryAt = HUB_SECURITY_RETRY_AT.get(appKey)
        if (retryAt != null && (retryAt as Long) > now()) return
    }
    boolean settled = _retireHubSecuritySettings()
    synchronized (HUB_SECURITY_CHECKED) {
        if (settled) {
            HUB_SECURITY_CHECKED.add(appKey)
            HUB_SECURITY_RETRY_AT.remove(appKey)
        } else {
            HUB_SECURITY_RETRY_AT.put(appKey, now() + 60000L)
        }
    }
}

// Also reached from MCP requests, not only updated(): updated() fires on a manual save, so a hub
// whose package or firmware crossed the cutoff and whose page is never opened would keep the dead
// credentials on disk. Returns true once settled: shed, or below the cutoff on a readable firmware.
private boolean _retireHubSecuritySettings() {
    if (state.hubSecurityRetired == true) return true
    // Below the cutoff the answer is final only when the firmware was readable (_hubSecurityObsolete
    // already announced an unreadable one).
    if (!_hubSecurityObsolete()) return _hubFirmwareReadable()
    boolean had = (settings.hubSecurityEnabled == true) || settings.hubSecurityUser || settings.hubSecurityPassword
    try {
        // Credentials first: a partial failure then errs toward "secrets gone, toggle still on"
        // rather than "toggle off, password still on disk".
        app.removeSetting("hubSecurityUser")
        app.removeSetting("hubSecurityPassword")
        app.updateSetting("hubSecurityEnabled", [type: "bool", value: false])
        atomicState.remove("hubSecurityCookie")
        atomicState.remove("hubSecurityCookieExpiry")
        state.hubSecurityRetired = true
    } catch (Exception e) {
        // This rides the request path; a cosmetic shed must never fail the request it arrived on.
        _cleanupError("hub-admin", "Hub Security credential shed failed; stored credentials may remain on disk (they are inert on firmware ${hubSecurityRetiredFw()}+): ${_cleanupFailureDetail(e)}")
        return false
    }
    if (had) {
        // warn, not info: an irreversible deletion the user did not ask for. The default log level
        // is "error", so even this can be filtered out -- hub_get_info.hubSecurityRetired and the
        // bug report carry the durable, level-independent record.
        mcpLog("warn", "hub-admin", "Hub Security credentials retired on firmware ${hubSecurityRetiredFw()}+ (an app's loopback requests are exempt from hub login; the stored credentials were unused)")
    }
    return true
}

// Returns null on retired firmware, when Hub Security is off, or when credentials are not
// configured; otherwise a session cookie cached for 30 minutes.
def getHubSecurityCookie() {
    if (_hubSecurityObsolete()) return null
    if (!settings.hubSecurityEnabled) return null
    if (!settings.hubSecurityUser || !settings.hubSecurityPassword) {
        mcpLog("warn", "hub-admin", "Hub Security is enabled but credentials are not configured")
        return null
    }

    // Cached cookie lives in atomicState (thread-safe): it authorizes every hubInternal* call
    // and is touched concurrently by overlapping requests and the cookie-refresh retry path.
    if (atomicState.hubSecurityCookie && atomicState.hubSecurityCookieExpiry && atomicState.hubSecurityCookieExpiry > now()) {
        return atomicState.hubSecurityCookie
    }

    // Authenticate
    def cookie = null
    try {
        httpPost([
            uri: hubBaseUri(),
            path: "/login",
            body: [username: settings.hubSecurityUser, password: settings.hubSecurityPassword],
            textParser: true,
            ignoreSSLIssues: true
        ]) { resp ->
            cookie = resp?.headers?.'Set-Cookie'?.split(';')?.getAt(0)
        }
    } catch (Exception e) {
        mcpLogError("hub-admin", "Hub Security authentication failed", e)
        throw new RuntimeException("Hub Security authentication failed. Check your username and password in MCP Rule Server settings.")
    }

    if (cookie) {
        atomicState.hubSecurityCookie = cookie
        atomicState.hubSecurityCookieExpiry = now() + (30 * 60 * 1000) // 30 minutes
        mcpLog("debug", "hub-admin", "Hub Security authentication successful")
    } else {
        mcpLog("warn", "hub-admin", "Hub Security authentication returned no cookie")
    }

    return cookie
}

/**
 * HTTP status carried by an HTTPBuilder error, or null when it carries none. Duck-typed
 * (e.response.status) rather than naming HttpResponseException, which NCDFEs at parse
 * time on the test classpath. Kept separate because reading a status off an exception is the
 * fiddly part and any exception-path status check belongs here rather than re-deriving it.
 * NOT private: hub_get_source calls it from inside a closure.
 */
Integer _httpStatusOf(Exception e) {
    def resp = null
    try { resp = e.response } catch (Exception ignore) { resp = null }
    try { return resp?.status as Integer } catch (Exception ignore) { return null }
}

// A 4xx answer means the hub refused the request, so nothing changed.
private boolean _hubRefused(Exception e) {
    Integer status = _httpStatusOf(e)
    return status != null && status >= 400 && status < 500
}

// A refused hub request answers with {"message": ...} or {"userMessage": ...}; that reason is what the caller can act on.
private String _hubErrorMessage(Exception e) {
    def message = null
    try {
        def resp = e.response
        def data = resp?.data
        if (data instanceof Map) message = data.message ?: data.userMessage
        else if (data != null) {
            String text = _readRespText(resp)
            def parsed = null
            try { parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null } catch (Exception ignored) { }
            message = (parsed instanceof Map) ? (parsed.message ?: parsed.userMessage) : text
        }
    } catch (Exception ignored) { }
    return (message ?: e.message ?: e.class.simpleName).toString().take(200)
}

/**
 * Check if an exception indicates an auth failure that should be retried with a fresh cookie.
 * If so, clears the cached cookie and returns true.
 */
private boolean shouldRetryWithFreshCookie(Exception e, boolean isRetry) {
    if (isRetry || !settings.hubSecurityEnabled) return false
    // Prefer the HTTP status the exception carries; fall back to a message substring only
    // when no status is available.
    Integer status = _httpStatusOf(e)
    boolean authFail = (status == 401 || status == 403) ||
        (status == null && (e.message?.contains("401") || e.message?.contains("403") || e.message?.contains("Unauthorized")))
    if (authFail) {
        atomicState.hubSecurityCookie = null
        atomicState.hubSecurityCookieExpiry = null
        return true
    }
    return false
}

/**
 * Read an HTTPBuilder response body as text. With textParser:true the hub hands back a Reader,
 * but some paths (and test stubs) hand back a plain String. A CharSequence is already its own
 * text, so we take it as-is -- we never call toString() on a half-consumed Reader/InputStream,
 * which would yield junk like "java.io.BufferedReader@1a2b3c" that downstream code would treat
 * as a real body. A genuine Reader/stream read failure (socket reset mid-stream, gzip CRC,
 * decode error) propagates so the caller can re-throw rather than swallow junk.
 */
private String _readRespText(resp) {
    def d = resp?.data
    if (d == null) return null
    if (d instanceof CharSequence) return d.toString()
    return d.text  // Reader/InputStream -- may throw on a mid-stream read failure
}

// Redact secret query values from a path before it is written to a log line. Kept as a BACKSTOP:
// querystrings now ride the query map (enforced by the _hubRequest guard) and the query map is never
// logged, so the WiFi-join leg's psk no longer reaches this at all. It stays because the [hubrt] log
// line below takes whatever path it is handed, and a future path-segment value carrying a secret
// would otherwise land in the hub system log unmasked. Masks psk/password/psw values only.
private String _redactSecretsInPath(String path) {
    if (path == null) return path
    return path.replaceAll(/(?i)(psk|password|psw)=[^&]*/, '$1=***')
}

/**
 * Shared core for the hubInternal* variants: cookie attach, request, duck-typed body read
 * (read failures re-thrown, never swallowed into a Reader.toString() junk string), and the single
 * cookie-refresh retry. The thin wrappers below project their return shape.
 *
 * QUERYSTRINGS RIDE `query:`, NEVER THE PATH -- enforced by the guard below, because the platform
 * client escapes a '?' in `path` into literal path content. Probed live on fw 2.5.0.159: EXACT
 * routes 404 (/app/updateOAuth, /device/updateLabel, /device/setShowOnHome) while WILDCARD routes
 * MASK it by absorbing the junk into their path-parameter. The query map also URL-encodes, so
 * pre-encoding a value double-encodes it. The client re-encodes `path` too ('%' included) but sends `uri`
 * as given: opts.encodedPath sends an already-encoded path on `uri` (hubInternalGetEncoded in the variables
 * library, for free-text names with '/' or '?').
 * RETHROW CONTRACT: a degrading catch must rethrow
 * IllegalStateException before falling back (see _radioGetSafe) or the guard becomes the silent
 * 404 it exists to end.
 */
private _hubRequest(String method, String path, Map opts = [:]) {
    if (path?.contains("?")) {
        // Keep this an internal-state error rather than blaming the caller for a
        // malformed public tool argument: it can fire on a later leg after earlier
        // writes committed. Path is redacted so a psk-bearing value never reaches a log.
        throw new IllegalStateException(
            "hubInternal* path must not contain a querystring: '${_redactSecretsInPath(path)}'. The platform client escapes an embedded '?' into the literal path (exact routes then 404, wildcard routes silently swallow it) -- pass the parameters as the query map instead, e.g. hubInternalGet('/device/updateLabel', [deviceId: id, label: name]). Do NOT pre-encode the values; the query map does that.")
    }
    def cookie = getHubSecurityCookie()
    def params = [
        uri: hubBaseUri(),
        path: path,
        textParser: true,
        ignoreSSLIssues: true,
        timeout: (opts.timeout != null ? opts.timeout : hubReadTimeoutSec())
    ]
    if (opts.encodedPath) { params.uri += path; params.remove('path') }
    if (opts.query) params.query = opts.query
    if (opts.requestContentType) params.requestContentType = opts.requestContentType
    if (opts.followRedirects != null) params.followRedirects = opts.followRedirects
    def headers = [:] + (opts.headers ?: [:])
    if (opts.keepAlive) headers["Connection"] = "keep-alive"
    if (cookie || opts.cookie) headers["Cookie"] = [cookie, opts.cookie].findAll { it }.join("; ")
    if (headers) params.headers = headers
    if (opts.body != null) params.body = opts.body

    def result = null
    def readError = null
    def reader = { resp ->
        def bodyText = null
        try { bodyText = _readRespText(resp) }
        catch (Exception re) { readError = re }
        if (opts.returnShape == 'struct') {
            // Struct callers (form/raw/getRaw) key on .status; the HTTPBuilder closure
            // only runs for a non-error (2xx) response (4xx/5xx throw into the catch
            // below), so a body-read failure here is a write that COMMITTED with an
            // unreadable body -- surface status + null data rather than failing the
            // operation for a status-only caller (e.g. _rmClickAppButton). The read
            // error is consumed here; text callers, whose body IS the result, still
            // re-throw it after the closure.
            result = [status: resp.status, location: resp.headers?."Location"?.toString(), data: (readError != null ? null : bodyText)]
            // The session the hub opened for this request (name=value), for a follow-up in that session.
            def sc = null
            try { sc = resp.headers?."Set-Cookie" } catch (Exception ignored) { sc = null }
            def cookies = (sc instanceof List ? sc : (sc != null ? [sc] : [])).collect { it.toString().replaceFirst(/^(?i)set-cookie:\s*/, "").split(';')[0] }
            // The hub's own session cookie is HUBSESSION; another cookie may come first.
            if (cookies) result.setCookie = cookies.find { it.startsWith("HUBSESSION=") } ?: cookies[0]
            readError = null
        } else if (readError == null) {
            result = bodyText
        }
    }
    long _hubRtT0 = now()
    String _hubRtOutcome = "ok"
    boolean _hubRtLogged = false
    try {
        if (method == 'GET') httpGet(params, reader)
        else httpPost(params, reader)
    } catch (Exception e) {
        // hubInternalGetRaw path: a 3xx with followRedirects=false is the success case (read the
        // Location header), not an error -- so it returns before the outcome is marked failed.
        if (opts.handle3xx) {
            def resp = null
            try { resp = e.response } catch (Exception ignore) { resp = null }
            Integer st = null
            try { st = resp?.status as Integer } catch (Exception ignore) { st = null }
            if (resp != null && st != null && st >= 300 && st < 400) {
                def b = null
                try { b = _readRespText(resp) } catch (Exception ignore) { b = null }
                return [status: st, location: resp.headers?."Location"?.toString(), data: b]
            }
        }
        _hubRtOutcome = e.class.simpleName
        if (shouldRetryWithFreshCookie(e, opts.isRetry == true)) {
            // Log this attempt on its own before recursing, so the outer finally does not
            // fold the retry's duration into the failed attempt's line.
            _hubRtLogged = true
            try { _hubRtLog(method, path, now() - _hubRtT0, "${_hubRtOutcome}, retrying".toString()) }
            catch (Exception logErr) { log.warn "[hubrt] diagnostic logging failed: ${logErr.message}" }
            mcpLog("debug", "hub-admin", "Retrying with fresh cookie after auth failure on ${method} ${_redactSecretsInPath(path)}")
            return _hubRequest(method, path, opts + [isRetry: true])
        }
        throw e
    } finally {
        // Diagnostic only: a failure inside the logger must never replace the real outcome
        // (or the real exception) of the round-trip it describes.
        if (!_hubRtLogged) {
            try { _hubRtLog(method, path, now() - _hubRtT0, _hubRtOutcome) }
            catch (Exception logErr) { log.warn "[hubrt] diagnostic logging failed: ${logErr.message}" }
        }
    }
    // Re-throw a mid-stream read failure rather than returning a Reader/stream toString() junk
    // string that downstream code would treat as a real body (matches the hardened deploy path).
    if (readError != null) throw readError
    return result
}

// [hubrt] per-call diagnostic: every internal hub round-trip funnels through here, on success
// and on failure alike, so one debug line profiles a heavy RM wizard build (count + latency of
// each GET/POST). Path is secret-redacted so the WiFi-join leg's psk is never written to the
// hub log. A completed request whose duration meets the relay budget is also logged at warn
// regardless of caller: no relay-bound caller can answer synchronously on top of it, so the
// endpoint is named here before some client sees the 502.
private void _hubRtLog(String method, String path, long elapsedMs, String outcome) {
    String redacted = _redactSecretsInPath(path)
    mcpLog("debug", "hub-admin", "[hubrt] ${method} ${redacted} (${elapsedMs}ms${outcome == 'ok' ? '' : ', ' + outcome})")
    long budget = _relayBudgetMs()
    if (budget > 0L && elapsedMs >= budget) {
        mcpLog("warn", "hub-admin", "[hubrt] slow internal ${method} ${redacted} took ${elapsedMs}ms (${outcome}), at or over the ${budget}ms cloud-relay budget -- a request that waits on it synchronously cannot be answered over the relay (see hub_get_tool_guide(section='slow_ops'))")
    }
}

/**
 * Make an authenticated GET request to the hub's internal API.
 * Automatically includes Hub Security cookie if configured.
 * Returns the response body as text.
 */
def hubInternalGet(String path, Map query = null, int timeout = 30, boolean isRetry = false) {
    _hubRequest('GET', path, [query: query, timeout: timeout, returnShape: 'text', isRetry: isRetry])
}

// One reader for /hub2/hubMeshJson: parses it ONCE and returns the whole Map (or null when the
// endpoint is unreachable, the body is empty/unparseable, or it is not a JSON object). Callers pull
// the localLinked*/availableLinked*/sharedHubVariables sections off a single snapshot, so a link
// read-back attempt fetches once instead of once per section. `why` receives the reason for a null.
// Shared by several libraries, so it lives in main.
private Map _meshJson(List why = null) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def read = {
        String problem
        boolean parsing = false
        try {
            def raw = hubInternalGet("/hub2/hubMeshJson")
            parsing = true
            def parsed = raw?.trim() ? new groovy.json.JsonSlurper().parseText(raw) : null
            if (parsed instanceof Map) return parsed
            problem = raw?.trim() ? "the answer is not a JSON object" : "empty answer"
        } catch (Exception e) {
            // A parse error quotes the answer, which holds the mesh token.
            problem = parsing ? "the answer is not valid JSON" : (e.message ?: e.toString()).take(300)
        }
        mcpLog("warn", "server", "Could not read Hub Mesh JSON (/hub2/hubMeshJson): ${problem}")
        why?.add(problem)
        return null
    }
    return read()
}

// Failure result for a Hub Mesh device or variable link: linked=false is still unlinked on read-back, null is unreadable.
// After a call that threw, the link may still land.
// The caller has already logged a hub call that threw.
private Map _meshLinkFailure(String component, String what, String listKey, Boolean linked, String threw) {
    String error = threw ?
        "Hub call errored linking ${what}: ${threw}${linked == false ? "; ${listKey} still shows linkedLocally=false" : ''}" :
        "Linking ${what} did not take: the hub accepted the request but ${listKey} still shows linkedLocally=false."
    if (!threw) mcpLogError(component, error)
    Map failure = [success: false, error: error,
            note: (threw ? "The link MAY have applied (a read timeout can fire after the hub commits); verify with hub_get_hub_mesh before retrying. " : "") +
                  "This is usually transient: Hub Mesh takes time to re-establish a peer connection after that peer reboots or updates. " +
                  "Wait a bit and retry. If it persists, check the peer in hub_get_hub_mesh hubList[] (offline=false, warning=null) and that " +
                  "this hub holds its mesh token: read it from the peer's OWN hub_get_hub_mesh(includeToken=true) and store it here with " +
                  "hub_update_hub_mesh(peerHubId, peerToken)."]
    if (threw) failure.outcomeUnknown = true
    return failure
}

// A GET sent in an existing hub session (a name=value session cookie): some page tokens are only
// honoured in the session that issued them.
def hubInternalGetInSession(String path, Map query, String sessionCookie, int timeout = 30) {
    _hubRequest('GET', path, [query: query, timeout: timeout, returnShape: 'text', cookie: sessionCookie])
}

/**
 * Authenticated GET that captures status + Location header + body without
 * following redirects. Needed for /installedapp/createchild/<ns>/<app>/parent/<pid>
 * which responds with a 302 pointing at /installedapp/configure/<newId>; the
 * new child id lives in that Location header and is lost if the client auto-
 * follows. Shape matches hubInternalPostForm's return for consistency.
 * Caveat: ABSOLUTE Location values may still be auto-followed by the platform
 * client (observed live on /installedapp/sysApp), returning 200 with no
 * Location -- callers must not depend on the 302 shape.
 *
 * Exception handling is duck-typed rather than referencing
 * groovyx.net.http.HttpResponseException by name — that class isn't on the
 * Spock test classpath, and naming it would NCDFE at parse time.
 */
def hubInternalGetRaw(String path, Map query = null, int timeout = 30, boolean isRetry = false) {
    // followRedirects:false + handle3xx so the 302 Location header (new-child id) is readable.
    _hubRequest('GET', path, [query: query, timeout: timeout, returnShape: 'struct',
                              followRedirects: false, handle3xx: true, isRetry: isRetry])
}

/**
 * Fetch Groovy source from an external URL. Mirrors the editor's "Import
 * Code from Website" + Save flow, relocated server-side so MCP callers
 * can deploy from a URL in one tool call.
 *
 * Throws IllegalArgumentException with a structured message + class name on
 * bad scheme, non-200 status, fetch exception, or empty body. mcpLogs each
 * failure at error level so the MCP log buffer carries the URL + cause.
 *
 * (Live-deployed via importUrl: marker comment to verify end-to-end smoke.)
 */
private String _fetchSourceFromUrl(urlArg) {
    // Accept Object so we can validate at the boundary; a typed `String url`
    // signature would let Groovy reject non-Strings with MissingMethodException
    // before our structured IAE could fire.
    if (urlArg == null) {
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl called with null url")
        throw new IllegalArgumentException("importUrl is required")
    }
    if (!(urlArg instanceof String)) {
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl: importUrl is not a String (got ${urlArg})")
        throw new IllegalArgumentException("importUrl must be a String")
    }
    String url = (String) urlArg
    def lower = url.toLowerCase()
    if (!(lower.startsWith("http://") || lower.startsWith("https://"))) {
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl: bad scheme in ${url.take(40)}")
        throw new IllegalArgumentException("importUrl scheme must be http or https (got '${url.take(40)}')")
    }
    def resp
    try {
        resp = _httpFetchUrl(url)
    } catch (Exception e) {
        // Include class via toString() since sandbox forbids getClass().
        // e.message can be null on SSL/socket exceptions; toString() always returns something.
        def cause = e.toString()
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl ${url}: ${cause}")
        throw new IllegalArgumentException("importUrl fetch failed: ${cause}")
    }
    def status = resp?.status
    def body = resp?.body
    if (status == null) {
        // httpGet returned without invoking the closure -- shouldn't happen on the
        // synchronous path, but if it does the misleading "HTTP null" error helps
        // distinguish "no response" from "non-200 response".
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl ${url}: httpGet returned without status (closure never invoked)")
        throw new IllegalArgumentException("importUrl fetch returned no response (status null) -- httpGet closure never invoked for ${url}")
    }
    if (status != 200) {
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl ${url}: HTTP ${status}")
        throw new IllegalArgumentException("importUrl returned HTTP ${status} for ${url}")
    }
    if (!body) {
        mcpLog("error", "hub-admin", "_fetchSourceFromUrl ${url}: empty body")
        throw new IllegalArgumentException("importUrl returned empty body from ${url}")
    }
    // Surface content-type at info level so a user debugging "import succeeds but
    // hub returns syntax error pointing at line 1" can see if the URL returned HTML
    // or JSON instead of Groovy. Not load-bearing -- we still let the hub be the
    // arbiter of valid source -- but it's the difference between "unexpected token: <"
    // being mysterious vs the log line saying contentType=text/html;charset=utf-8.
    def ct = resp.contentType
    if (ct) {
        mcpLog("info", "hub-admin", "_fetchSourceFromUrl ${url}: ${body.length()} bytes, contentType=${ct}")
    } else {
        mcpLog("info", "hub-admin", "_fetchSourceFromUrl ${url}: ${body.length()} bytes")
    }
    return body
}

/**
 * Synchronous httpGet wrapped as a plain Map-returning method.
 * Returns [status: int, body: String, contentType: String].
 *
 * Body read failures (network reset mid-stream, gzip CRC, encoding decode)
 * are re-thrown rather than swallowed. The previous "fall back to toString()
 * on a Reader" pattern produces strings like "java.io.BufferedReader@..." that
 * would silently pass downstream as source code -- not safe for a deploy path.
 *
 * Cert validation is NOT disabled for external URLs (unlike hubInternalGet
 * which targets localhost). A hub-side fetch of executable code over a
 * trusted-CA-signed connection is the floor; self-signed or MITM-d URLs
 * fail the handshake.
 */
private Map _httpFetchUrl(String url) {
    def status = null
    def body = null
    def contentType = null
    def readError = null
    httpGet([
        uri: url,
        textParser: true,
        timeout: 60
    ]) { resp ->
        status = resp.status
        contentType = resp.headers?.'Content-Type'?.toString()
        try { body = resp.data.text }
        catch (Exception readErr) { readError = readErr }
    }
    if (readError != null) {
        // Surface the read error to _fetchSourceFromUrl's outer catch, which wraps
        // with class name + mcpLogs. Don't swallow with toString() junk.
        throw readError
    }
    return [status: status, body: body, contentType: contentType]
}


/**
 * Make an authenticated POST request to the hub's internal API.
 * Automatically includes Hub Security cookie if configured.
 * Returns the response body as text.
 */
def hubInternalPost(String path, Map body = null, int timeout = 30, boolean isRetry = false) {
    _hubRequest('POST', path, [body: body, timeout: timeout, returnShape: 'text', isRetry: isRetry])
}

// A body-less POST that carries extra request headers.
def hubInternalPostWithHeaders(String path, Map headers, int timeout = 120) {
    _hubRequest('POST', path, [headers: headers, timeout: timeout, returnShape: 'text'])
}

/**
 * POST a pre-encoded form-urlencoded body to the hub's internal API. Use
 * this instead of `hubInternalPostForm` when the body contains values
 * HTTPBuilder's auto-encoder mangles (notably backslash + quote sequences
 * inside JSON values). Caller is responsible for URL-encoding keys/values
 * themselves; this method passes the body string straight through.
 */
def hubInternalPostFormRaw(String path, String encodedBody, int timeout = 420, boolean isRetry = false) {
    _hubRequest('POST', path, [body: encodedBody, timeout: timeout,
                              requestContentType: "application/x-www-form-urlencoded", keepAlive: true,
                              returnShape: 'struct', isRetry: isRetry])
}

/**
 * Form-encoded POST to the hub's internal API. Used by the classic dynamicPage surfaces
 * (/installedapp/* settings submits, button clicks, lifecycle fires) and other endpoints
 * that require application/x-www-form-urlencoded.
 */
def hubInternalPostForm(String path, Map body, int timeout = 420, boolean isRetry = false) {
    def resp = _hubRequest('POST', path, [body: body, timeout: timeout,
                              requestContentType: "application/x-www-form-urlencoded", keepAlive: true,
                              returnShape: 'struct', isRetry: isRetry])
    if (path == "/installedapp/update/json" || path == "/installedapp/btn") _rmNoteHubBreadcrumbs(body?.id, resp)
    return resp
}

// Hubitat's classic app UI does not compute pageBreadcrumbs: every page render it receives carries
// the trail to send on the next submit from that page, and appUI.js posts it back unchanged. The
// tool does the same -- the last trail the hub returned for an app is kept here, keyed by app id,
// and reused while the tool is still submitting from that same page. A trail older than
// HUB_BREADCRUMB_TTL_MS, or for a different page, is ignored in favour of the caller's default.
@groovy.transform.Field static final java.util.concurrent.ConcurrentHashMap HUB_PAGE_BREADCRUMBS = new java.util.concurrent.ConcurrentHashMap()
@groovy.transform.Field static final long HUB_BREADCRUMB_TTL_MS = 30L * 60L * 1000L

// Regex, not a JSON parse: update/json answers with the whole rendered page (RM pages run to
// hundreds of KB) and only two top-level fields are needed. configPage's first keys precede its
// inputs, so the first "name" inside it is the page name.
private void _rmNoteHubBreadcrumbs(appId, resp) {
    if (appId == null) return
    try {
        def data = (resp instanceof Map) ? resp.data : null
        if (!(data instanceof String) || !data.contains('"pageBreadcrumbs"')) return
        // The trail comes URL-encoded on some answers and as a JSON-escaped string (["mainPage"] with
        // escaped quotes) on others, e.g. RM's back-navigation to mainPage; unescape it to the value the UI echoes.
        def crumbs = (data =~ /"pageBreadcrumbs"\s*:\s*"((?:[^"\\]|\\.)*)"/)
        def page = (data =~ /"configPage"\s*:\s*\{[^{}\[]*?"name"\s*:\s*"([^"]+)"/)
        if (crumbs.find() && page.find()) {
            def trail = new groovy.json.JsonSlurper().parseText('["' + crumbs.group(1) + '"]')[0]
            HUB_PAGE_BREADCRUMBS.put(appId.toString(), [page: page.group(1), crumbs: trail?.toString(), at: now()])
        }
    } catch (Exception noteExc) {
        mcpLog("debug", "rm-native", "_rmNoteHubBreadcrumbs: could not read the returned trail for app ${appId}: ${noteExc.message}")
    }
}

// Render a value plus a coarse runtime-type label for a validation error message. Uses
// instanceof rather than getClass() (reflection is blocked in the Hubitat sandbox), so the
// label is a small fixed vocabulary -- enough to tell a caller "you passed a number/boolean
// where a string was required" without naming the exact JVM class.
private String _describeValueForError(v) {
    def typeLabel = (v == null) ? "null"
        : (v instanceof String)  ? "string"
        : (v instanceof Boolean) ? "boolean"
        : (v instanceof Number)  ? "number"
        : (v instanceof List)    ? "list"
        : (v instanceof Map)     ? "object"
        : "value"
    if (v == null) return "null"
    // Quote strings so an empty or whitespace-only value renders as "" / "   " rather than a
    // bare gap in the message; non-string values render unquoted (e.g. 42 (number)).
    def rendered = (v instanceof String) ? "\"${v}\"" : "${v}"
    return "${rendered} (${typeLabel})"
}

// The pageBreadcrumbs value to submit from `page`: the hub's own trail when it last rendered that
// page for this app, otherwise `fallback` (the tool's long-standing fixed value for that page).
private String _rmPageBreadcrumbs(appId, String page, String fallback) {
    def rec = (appId == null) ? null : HUB_PAGE_BREADCRUMBS.get(appId.toString())
    if (rec instanceof Map && rec.page == page && (now() - (rec.at as Long)) < HUB_BREADCRUMB_TTL_MS) {
        return rec.crumbs as String
    }
    return fallback
}

/**
 * POST to the hub's internal API with a JSON body. Used by the saveOrUpdateJson family
 * (app/driver/library create and update) and other Content-Type: application/json endpoints.
 * `query` (optional) adds URL query params -- some JSON-body endpoints (e.g. the legacy
 * dashboard layout POST) authenticate via access_token/requestToken on the query string.
 * Returns a parsed Map/List from the JSON response body, null on an EMPTY body, or an
 * [_unparseable: true, message: ...] sentinel Map when the body wasn't JSON (e.g. an HTML
 * login page) -- callers must not conflate the last two: an empty body can be a legitimate
 * dropped-response signature, a non-JSON body never is.
 */
def hubInternalPostJson(String path, String jsonBody, int timeout = 420, boolean isRetry = false, Map query = null) {
    def bodyText = _hubRequest('POST', path, [body: jsonBody, timeout: timeout,
                              requestContentType: "application/json", keepAlive: true,
                              returnShape: 'text', isRetry: isRetry, query: query])
    if (bodyText) {
        try {
            return new groovy.json.JsonSlurper().parseText(bodyText)
        } catch (Exception parseErr) {
            def detail = path == '/device/preference/save' ? '[preference response redacted]' : bodyText.take(200)
            mcpLog("error", "hub-admin", "hubInternalPostJson ${path}: response not JSON: ${detail}")
            return [_unparseable: true, message: "hub returned a non-JSON body from ${path}: ${detail}"]
        }
    }
    return null
}

// Binary read of a hub admin endpoint (backup archives): the body stays raw bytes. With method POST,
// formBody is sent form-encoded. Anything but a non-empty byte body (a JSON, text or HTML answer)
// comes back as `error` with no bytes. A non-2xx throws with the status and the hub's own message.
def hubInternalBytes(String method, String path, Map query = null, Map formBody = null, int timeout = 300, boolean isRetry = false) {
    def params = [uri: hubBaseUri(), path: path, timeout: timeout, textParser: false, ignoreSSLIssues: true]
    if (query) params.query = query
    if (formBody != null) {
        params.body = formBody
        params.requestContentType = "application/x-www-form-urlencoded"
    }
    def cookie = getHubSecurityCookie()
    if (cookie) params.headers = [Cookie: cookie]
    def out = [status: null, bytes: null]
    def sink = { resp ->
        out.status = resp?.status
        def d = resp?.data
        if (d instanceof Map) { out.error = (d.message ?: d.error ?: groovy.json.JsonOutput.toJson(d)).toString().take(300); return }
        if (d instanceof CharSequence) { out.error = d.toString().take(300); return }
        byte[] raw = _bodyBytes(d)
        if (raw != null && raw.length > 0) out.bytes = raw
        else out.error = "the hub sent no archive (${_typeName(d)} body)".toString()
    }
    try {
        if (method?.toUpperCase() == "POST") httpPost(params, sink) else httpGet(params, sink)
    } catch (Exception e) {
        if (shouldRetryWithFreshCookie(e, isRetry)) return hubInternalBytes(method, path, query, formBody, timeout, true)
        def msg = null
        def d = null
        try { d = e.response?.data } catch (Exception ignored) { }
        if (d instanceof Map) msg = d.message
        else if (d != null) {
            def txt = (d instanceof byte[]) ? new String(d, "UTF-8") : d.toString()
            try {
                def parsed = new groovy.json.JsonSlurper().parseText(txt)
                msg = (parsed instanceof Map) ? parsed.message : null
            } catch (Exception notJson) { msg = txt.take(200) }
        }
        Integer st = _httpStatusOf(e)
        throw new RuntimeException("${st != null ? "HTTP ${st}: " : ''}${msg ?: e.message}".toString())
    }
    return out
}

// Archive checks before a download is kept or uploaded: a gzip stream (.tar.gz) or an H2
// database file (.lzf, which starts "-- H2"). An HTML or JSON reply fails both.
def _isGzip(byte[] b) {
    return b != null && b.length > 2 && (b[0] & 0xff) == 0x1f && (b[1] & 0xff) == 0x8b
}

def _isH2Database(byte[] b) {
    return b != null && b.length > 5 && b[0] == (byte) 45 && b[1] == (byte) 45 && b[2] == (byte) 32 && b[3] == (byte) 72 && b[4] == (byte) 50
}

def _bytesPreview(byte[] b) {
    if (b == null) return "nothing"
    return new String(b, 0, Math.min(b.length, 120), "UTF-8").replaceAll(/\s+/, " ").trim()
}

// An HTTP response body (byte[] or stream) as a byte[], or null when it yields none.
def _bodyBytes(d) {
    def raw = null
    try { raw = (d instanceof byte[]) ? d : d?.bytes } catch (Exception notBytes) { }
    return (raw instanceof byte[]) ? raw : null
}

// Size an http(s) URL before fetching it: a one-byte Range request answers 206 with the total in
// Content-Range on most hosts ([size]). A host that ignores ranges answers 200 with the whole body,
// which comes back as [size, bytes] so it is not fetched twice -- or as [size] alone when it is over
// maxBytes. [:] when the size is unknown. Non-private so the Spock harness can stub it.
def _probeUrl(String url, long maxBytes) {
    def out = [:]
    try {
        httpGet([uri: url, timeout: 120, textParser: false, headers: [Range: "bytes=0-0"]]) { resp ->
            if (resp?.status == 206) {
                def range = resp?.headers?.'Content-Range'?.toString() =~ /\/\s*(\d+)\s*$/
                if (range.find()) out.size = range.group(1) as Long
            } else if (resp?.status == 200) {
                // Without a declared length the body is not read: its size is unknown.
                def declared = resp?.headers?.'Content-Length'?.toString()
                if (!declared?.isLong()) return
                if (declared.toLong() > maxBytes) {
                    out.size = declared.toLong()
                    return
                }
                byte[] raw = _bodyBytes(resp?.data)
                if (raw != null) {
                    out.size = (long) raw.length
                    if (raw.length <= maxBytes) out.bytes = raw
                }
            } else {
                out.error = "the host answered HTTP ${resp?.status}".toString()
            }
        }
    } catch (Exception e) {
        out.error = (e.message ?: e.toString()).take(200)
        mcpLog("warn", "hub-admin", "size check of a backup URL failed (${out.error}); it is not fetched")
    }
    return out
}

// A hub status reading as a number (the /hub/advanced endpoints answer plain text), else the text.
def _hubNumber(raw) {
    String s = raw?.toString()?.trim()
    if (s == null || s.isEmpty()) return s
    if (s.isLong()) return s.toLong()
    if (s.isBigDecimal()) return s.toBigDecimal()
    return s
}

// A download of a name File Manager does not hold throws NoSuchFileException, which settles it without a listing.
boolean _hubFileMissing(Exception e) { e.class.simpleName == "NoSuchFileException" }

// The hub reports its database size in MB (its own alerts render it as "<n>m"). An empty size reply
// reads "unavailable" (any other non-numeric reply stays as its text); a threshold that is not a positive
// number reads "unavailable", and without a readable threshold there is no local warning; the hub's own alerts
// (HUB_LARGE_DATABASE and its siblings) still flag a large database, in hub_get_metrics healthAlerts and
// hub_get_info activeAlerts.
def _putDatabaseSize(out) {
    def sizeMB = "unavailable"
    try {
        def raw = hubInternalGet("/hub/advanced/databaseSize")?.trim()
        if (raw) sizeMB = _hubNumber(raw)
    } catch (Exception e) { mcpLog("debug", "monitoring", "databaseSize unreadable: ${e.message}") }
    def limit = "unavailable"
    try {
        def raw = hubInternalGet("/hub/advanced/databaseAlertThreshold")
        def n = _hubNumber(raw)
        if (n instanceof Number && n > 0) limit = n
        else mcpLog("debug", "monitoring", "databaseAlertThreshold answered with no positive number: ${raw?.toString()?.take(80)}")
    } catch (Exception e) { mcpLog("debug", "monitoring", "databaseAlertThreshold unreadable: ${e.message}") }
    out.databaseSizeMB = sizeMB
    out.databaseAlertThresholdMB = limit
    if (sizeMB instanceof Number && limit instanceof Number && sizeMB > limit) out.databaseWarning = "LARGE DATABASE: ${sizeMB} MB, over the hub's ${limit} MB alert threshold. Consider cleaning up old data."
}

// Bytes as MB with one decimal, rounded up, so a size just over a limit never prints as the limit.
String _mbText(long bytes) {
    long tenths = (bytes * 10L + 1048575L).intdiv(1048576L)
    return tenths % 10L == 0L ? "${tenths.intdiv(10L)} MB".toString() : "${tenths.intdiv(10L)}.${tenths % 10L} MB".toString()
}

// Null when the URL is not a plain http(s) URL with a host name or IPv4 address; [self: false, ...]
// for another host. For this hub (loopback, localhost or its own address), fileName is the
// percent-decoded <name> of a /local/<name> path on its web ports (default, 80, 443, 8080), else
// null, with badEncoding when that name is not valid percent-encoding.
Map _backupUrlTarget(String url) {
    def m = url =~ /(?i)^https?:\/\/([a-z0-9.-]+)(?::(\d{1,5}))?(\/[^?#]*)?(?:[?#].*)?$/
    if (url.contains("\\") || !m.matches()) return null
    String host = m.group(1).toLowerCase().replaceAll(/\.$/, "")
    boolean numeric = host.tokenize(".").every { it ==~ /0x[0-9a-f]*|\d+/ }
    boolean self = host == "localhost" || host.endsWith(".localhost") ||
        (numeric && (host.startsWith("127.") || host.startsWith("0."))) || host == location?.hub?.localIP?.toString()
    if (!self) return [self: false, host: host, numeric: numeric]
    String path = m.group(3) ?: ""
    String name = null
    boolean badEncoding = false
    if (path.startsWith("/local/") && !path.substring(7).contains("/") && (m.group(2) == null || m.group(2) in ["80", "443", "8080"])) {
        try { name = java.net.URLDecoder.decode(path.substring(7).replace("+", "%2B"), "UTF-8") } catch (Exception ignored) { badEncoding = true }
    }
    if (name == null || name.isEmpty() || name ==~ /\.+/ || name.contains("/") || name.contains("\\")) name = null
    return [self: true, host: host, numeric: numeric, fileName: name, badEncoding: badEncoding]
}

// A backup URL may not aim the app at the hub's own admin endpoints, which its loopback requests
// reach without the hub login. File Manager files (/local/...) are plain downloads and stay allowed.
// Only a plain host name or a dotted-quad IPv4 address is read, so no other address spelling can
// disagree with the HTTP client; redirects and DNS are not followed here, the confirm gates cover them.
void _requireBackupUrl(String url, String param) {
    Map target = _backupUrlTarget(url)
    if (target == null) {
        throw new IllegalArgumentException("${param} must be an http(s) URL with a host name or IPv4 address (no user info or IPv6 literal), got: ${url}")
    }
    String host = target.host
    if (target.numeric && !(host ==~ /(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}/)) {
        throw new IllegalArgumentException("${param} must spell an IPv4 address as four decimal parts, got: ${host}")
    }
    if (target.self && target.badEncoding) {
        throw new IllegalArgumentException("${param} names a File Manager file whose name is not valid percent-encoding (a % must start a two-digit hex escape), got: ${url}")
    }
    if (target.self && target.fileName == null) {
        throw new IllegalArgumentException("${param} points at this hub (${host}); only its File Manager files (/local/<file name>, on the hub's own web port) can be fetched from it.")
    }
}

// Fetch a backup of at most cap bytes from an http(s) URL: sized first, and refused when the host
// does not say how big it is, since the whole body is held in memory. A File Manager file on this
// hub is read through the File Manager instead, since the hub serves /local/ without a length.
// [bytes] or [error].
Map _fetchCappedBackup(String url, long cap) {
    String fileName = _backupUrlTarget(url)?.fileName
    if (fileName != null) return _fetchCappedLocalFile(fileName, cap)
    String limit = _mbText(cap)
    def probe = _probeUrl(url, cap)
    if (probe.size == null) {
        if (probe.error) return [error: "the size check of the URL failed (${probe.error}), so nothing was fetched."]
        return [error: "the host did not report the backup's size, so it was not fetched (the in-app limit is ${limit}); serve it from a host that answers range requests or sends Content-Length."]
    }
    if (probe.size > cap) return [error: "the backup is ${_mbText(probe.size as long)} (${probe.size} bytes), over the ${limit} in-app limit."]
    byte[] bytes = probe.bytes
    if (bytes == null) {
        try { bytes = _fetchBytesFromUrl(url, cap) }
        catch (Exception e) { return [error: "could not fetch the backup: ${e.message}"] }
    }
    if (!bytes) return [error: "the host returned no data."]
    if (bytes.length > cap) return [error: "the backup is over the ${limit} in-app limit."]
    return [bytes: bytes]
}

private Map _fetchCappedLocalFile(String fileName, long cap) {
    def listed
    try { listed = _fileManagerRootFiles().find { it.name == fileName } }
    catch (Exception e) { return [error: "could not read the File Manager listing: ${e.message}"] }
    if (listed == null) return [error: "this hub's File Manager has no file named '${fileName}'."]
    if (listed.size == null) return [error: "the File Manager listing gives no size for '${fileName}', so it was not read."]
    if ((listed.size as long) > cap) return [error: "the backup is ${_mbText(listed.size as long)} (${listed.size} bytes), over the ${_mbText(cap)} in-app limit."]
    byte[] bytes
    try { bytes = downloadHubFile(fileName) }
    catch (Exception e) { return [error: "could not read '${fileName}' from the File Manager: ${e.message}"] }
    if (!bytes) return [error: "the File Manager file '${fileName}' is empty."]
    if (bytes.length != (listed.size as long)) return [error: "read ${bytes.length} bytes of the ${listed.size}-byte File Manager file '${fileName}', so the incomplete file was not used."]
    return [bytes: bytes]
}

// Fetch raw bytes from an http(s) URL (a backup to upload), at most maxBytes + 1 of them: only a host
// that answered the size probe's range request gets here. Non-private so the Spock harness can stub it.
def _fetchBytesFromUrl(String url, long maxBytes) {
    byte[] out = null
    httpGet([uri: url, timeout: 120, textParser: false, headers: [Range: "bytes=0-${maxBytes}"]]) { resp ->
        // Only a body that declares a length within the cap is read, whatever the host did with the range.
        def declared = resp?.headers?.'Content-Length'?.toString()
        if (resp?.status in [200, 206] && declared?.isLong() && declared.toLong() <= maxBytes + 1) out = _bodyBytes(resp?.data)
    }
    return out
}

// POST one binary file as multipart/form-data to a hub endpoint and return its parsed JSON answer;
// a non-JSON 2xx is a failure, since the backup uploads that use it lead to a reboot.
// Non-private so the Spock harness can stub it.
def _postMultipartBackup(String path, String field, String fileName, byte[] fileBytes) {
    def boundary = "----mcpBackupBoundary${now()}"
    byte[] pre = ("--${boundary}\r\nContent-Disposition: form-data; name=\"${field}\"; filename=\"${fileName}\"\r\nContent-Type: application/octet-stream\r\n\r\n").toString().getBytes("UTF-8")
    byte[] post = ("\r\n--${boundary}--\r\n").toString().getBytes("UTF-8")
    // Concatenate the multipart parts WITHOUT naming a java.io stream class (sandbox-blocked,
    // SANDBOX-015): copy into one primitive byte[] (a Byte list boxes every byte).
    byte[] body = new byte[pre.length + fileBytes.length + post.length]
    int at = 0
    for (byte[] chunk : [pre, fileBytes, post]) {
        for (int i = 0; i < chunk.length; i++) body[at++] = chunk[i]
    }
    def params = [uri: hubBaseUri(), path: path, timeout: 300,
                  requestContentType: "multipart/form-data; boundary=${boundary}".toString(),
                  body: body]
    def cookie = getHubSecurityCookie()
    if (cookie) params.headers = [Cookie: cookie]
    def result = [success: false]
    httpPost(params) { resp ->
        def d = resp?.data
        if (d instanceof Map) { result = d }
        else {
            try { result = new groovy.json.JsonSlurper().parseText(d?.toString() ?: "{}") }
            catch (Exception ig) {
                mcpLogError("hub-admin", "${path} returned a non-JSON body (status=${resp?.status})", ig)
                result = [success: false, message: "Upload returned an unexpected (non-JSON) response; not treated as success."]
            }
        }
    }
    return result
}

/**
 * Destructive-tier confirmation gate: confirm=true + a hub backup within 24h.
 * Orthogonal to the Read/Write masters (the Write master is enforced centrally in
 * executeTool). Applied only to the destructive/sensitive write tools that required
 * it before the #113 master collapse -- ordinary writes need only the Write master.
 */
// Untyped: only the JSON boolean true confirms. A text "false" is truthy, so a cast to Boolean would accept it.
def requireDestructiveConfirm(confirmParam) {
    if (confirmParam != true) {
        throw new IllegalArgumentException("SAFETY CHECK FAILED: You must set confirm=true to use this tool. Did you create a backup with hub_create_backup first? Review the tool description for the mandatory pre-flight checklist, or call hub_get_tool_guide for the tool's full reference.")
    }
    // Recent-backup check (within 24 hours): this app's own stamp first (cheap), then the
    // hub's own local backup list -- a scheduled or UI-created backup is exactly as real a
    // recovery point as an MCP-triggered one, and the stamp alone goes stale whenever a
    // backup exists that this app never confirmed (issue #361: hub_update_firmware refused
    // while hub_list_backups showed fresh backups).
    if (state.lastBackupTimestamp && (now() - state.lastBackupTimestamp) <= 86400000) return
    Long listEpoch = _latestLocalHubBackupEpoch()
    if (listEpoch != null && (now() - listEpoch) <= 86400000) {
        state.lastBackupTimestamp = listEpoch   // cache so later gated calls skip the list read
        return
    }
    def lastKnown = [state.lastBackupTimestamp, listEpoch].findAll { it != null }.max()
    throw new IllegalArgumentException("BACKUP REQUIRED: No hub backup found within the last 24 hours (checked this app's record and the hub's local backup list). You MUST call hub_create_backup FIRST and verify it succeeds before using this tool. Last backup: ${lastKnown ? formatTimestamp(lastKnown) : 'Never'}")
}

// Newest local backup's epoch millis from the hub's own list (GET /hub2/localBackups), or null
// when the list is unreachable, empty, or unparseable: the hub's list proves a backup exists
// whatever this app's own stamp says. kind "database" skips full backups (fullBackup:true), "full"
// keeps only them, and "any" counts both, so a backup of the other kind finishing meanwhile is
// never taken for the one being confirmed.
def _latestLocalHubBackupEpoch(String kind = "any") {
    if (!(kind in ["any", "database", "full"])) throw new IllegalStateException("_latestLocalHubBackupEpoch kind must be any, database or full, got '${kind}'")
    try {
        def raw = hubInternalGet("/hub2/localBackups", null, 10)
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (!(parsed instanceof List)) {
            // e.g. an auth-failure JSON object under Hub Security -- the fallback is out of
            // service, which quietly regresses to the pre-#361 refusals; leave a trace.
            mcpLog("debug", "hub-admin", "local backup list returned a ${parsed == null ? 'null/empty' : (parsed instanceof Map ? 'JSON-object' : 'non-list')} body -- backup-gate fallback skipped")
            return null
        }
        Long newest = null
        parsed.each { entry ->
            if (kind != "any" && entry instanceof Map && ((entry.fullBackup == true) != (kind == "full"))) return
            def ts = (entry instanceof Map) ? entry.createTimeOrig?.toString() : null
            if (!ts) return
            Long epoch = null
            // createTimeOrig carries an explicit numeric offset ("2026-04-23T07:01:24+0000");
            // the offset-less shape is tolerated as UTC in case a firmware drops the suffix.
            // (If such a firmware emitted LOCAL time instead, a non-UTC hub would mis-age the
            // backup by its offset -- accepted for a defensive path no real hub exercises.)
            try { epoch = Date.parse("yyyy-MM-dd'T'HH:mm:ssZ", ts).time }
            catch (Exception ignored) {
                try {
                    def sdf = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss")
                    sdf.setTimeZone(TimeZone.getTimeZone("UTC"))
                    sdf.setLenient(false)
                    epoch = sdf.parse(ts).time
                } catch (Exception ignored2) { }
            }
            if (epoch != null && (newest == null || epoch > newest)) newest = epoch
        }
        if (newest == null && !parsed.isEmpty()) {
            // Backups exist but no createTimeOrig parsed -- a firmware format drift would
            // silently re-break issue #361 (fallback dead, gate refusing beside real backups),
            // so this one is loud.
            mcpLog("warn", "hub-admin", "local backup list has ${parsed.size()} entries but no parseable createTimeOrig -- backup-gate fallback is blind (timestamp format drift?)")
        }
        return newest
    } catch (Exception e) {
        mcpLog("debug", "hub-admin", "local backup list unreadable (backup-gate fallback skipped): ${e.message}")
        return null
    }
}

/**
 * Automatically back up an individual item's source code before modifying or deleting it.
 * Saves the source code as a .groovy file in the hub's local File Manager using uploadHubFile().
 * Metadata (timestamp, version, etc.) is indexed in the File Manager file ITEM_BACKUP_INDEX_FILE.
 * Files are accessible at http://<HUB_IP>/local/<filename> even if MCP fails.
 * If a non-pending backup of this item exists within the last hour, reuses it (preserving the
 * pre-edit original) and repairs an over-budget index. A backup taken by this call carries fresh: true.
 * Returns the manifest entry on success, or throws if the source cannot be retrieved
 * or the manifest cannot be published.
 */
def backupItemSource(String type, String id) {
    return _backupCodeItem(type, id, null, null)
}

Map backupLibrarySource(String libraryId) {
    return _backupCodeItem("library", libraryId, null, null)
}

// protectedKeys are backup keys retention must not evict while this one is published (backups an
// operation still depends on); fetched is the [source, version] _readItemBackupSource already read.
Map _backupCodeItem(String type, String id, Collection protectedKeys, Map fetched) {
    return _withBackupLock("backup ${type} ${id}") { _backupItemSourceLocked(type, id, protectedKeys, fetched) }
}

private Map _backupItemSourceLocked(String type, String id, Collection protectedKeys, Map fetched) {
    def manifest = _itemBackupManifest()

    String key = "${type}_${id}"
    def existing = _reusableItemBackup(manifest, key, type == "library" ? "Library" : "Item", protectedKeys)
    if (existing != null) return existing

    Map src = fetched ?: _readItemBackupSource(type, id)
    String source = src.source

    // Save full source code to hub's local File Manager (no cloud, no size limit)
    String fileName = _itemBackupFileName("mcp-backup-${type}-${id}.groovy")
    byte[] sourceBytes = source.getBytes("UTF-8")
    try {
        uploadHubFile(fileName, sourceBytes)
    } catch (Exception e) {
        mcpLogError("hub-admin", "Failed to save backup file '${fileName}'", e)
        throw new IllegalArgumentException("Cannot back up ${type} ID ${id}: file upload failed -- ${e.message}")
    }

    def entry = [
        type: type,
        id: id,
        fileName: fileName,
        version: src.version,
        timestamp: now(),
        sourceLength: source.length(),
        sizeBytes: sourceBytes.length
    ]
    _publishUploadedItemBackup(key, entry, protectedKeys)
    mcpLog("info", "hub-admin", "Backed up ${type} ID ${id} source code to File Manager: ${fileName} (version ${src.version}, ${source.length()} chars)")
    // fresh marks a backup read by this call, so its version is current; a reused one is not.
    return entry + [fresh: true]
}

// The [source, version] a backup of an app, driver or library stores, read from the hub. Throws
// IllegalArgumentException when the hub returns no source.
Map _readItemBackupSource(String type, String id) {
    boolean library = type == "library"
    String responseText = library ? hubInternalGet("/library/list/single/data/${id}") : hubInternalGet("/${type}/ajax/code", [id: id])
    if (!responseText) {
        throw new IllegalArgumentException("Cannot back up ${type} ID ${id}: empty response from hub")
    }
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception parseEx) {
        if (!library) throw parseEx
        throw new IllegalArgumentException("Cannot back up library ID ${id}: failed to parse hub response: ${parseEx.message}")
    }
    if (library) {
        if (!(parsed instanceof List) || parsed.isEmpty()) {
            throw new IllegalArgumentException("Cannot back up library ID ${id}: library not found")
        }
        parsed = parsed[0]
        return [source: (parsed.source ?: "").toString(), version: parsed.version]
    }
    if (parsed.status == "error" || !parsed.source) {
        throw new IllegalArgumentException("Cannot back up ${type} ID ${id}: ${parsed.errorMessage ?: 'no source code returned'}")
    }
    return [source: parsed.source.toString(), version: parsed.version]
}

String _stateOwnerKey() { app?.id?.toString() ?: "unidentified" }

// Serialize a backup writer on the shared monitor and say so when the wait was
// long: synchronized has no timeout, and a slow hub call inside another writer
// would otherwise surface only as this caller's own client timeout.
def _withBackupLock(String what, Closure work) {
    long waitedFrom = now()
    synchronized (ITEM_BACKUP_MANIFESTS) {
        long waited = now() - waitedFrom
        if (waited > 1000L) mcpLog("warn", "hub-admin", "'${what}' waited ${waited} ms for the backup lock; the previous holder was '${ITEM_BACKUP_LOCK_STATE.lastHolder ?: 'unknown'}'")
        boolean outermost = ITEM_BACKUP_LOCK_STATE.holder == null
        if (outermost) ITEM_BACKUP_LOCK_STATE.holder = what
        try {
            return work()
        } finally {
            if (outermost) {
                ITEM_BACKUP_LOCK_STATE.lastHolder = what
                ITEM_BACKUP_LOCK_STATE.remove("holder")
            }
        }
    }
}

// Return detached entries: consumers cannot mutate the shared committed view. A failed
// load caches nothing and throws, so the next call retries instead of serving a partial view.
Map _itemBackupManifest() {
    synchronized (ITEM_BACKUP_MANIFESTS) {
        String owner = _stateOwnerKey()
        if (!ITEM_BACKUP_MANIFESTS.containsKey(owner)) {
            Map loaded
            try { loaded = _loadItemBackupIndex(owner) }
            catch (Exception e) {
                mcpLog("error", "hub-admin", "${ITEM_BACKUP_INDEX_UNAVAILABLE}: ${e.message}")
                throw new IllegalStateException("${ITEM_BACKUP_INDEX_UNAVAILABLE}: ${e.message}", e)
            }
            ITEM_BACKUP_MANIFESTS.put(owner, new LinkedHashMap(loaded))
        }
        return (ITEM_BACKUP_MANIFESTS[owner] as Map).collectEntries { key, entry ->
            [(key): entry instanceof Map ? new LinkedHashMap(entry) : entry]
        }
    }
}

// The refusal a backup-taking or backup-reading tool returns when the index could not be
// loaded, or null for any other error.
Map _itemBackupIndexUnavailableResult(Throwable error) {
    Throwable t = error
    while (t != null && !(t.message?.startsWith(ITEM_BACKUP_INDEX_UNAVAILABLE))) t = t.cause
    if (t == null) return null
    return [success: false, error: t.message,
            note: "Nothing was changed: the backup index file '${ITEM_BACKUP_INDEX_FILE}' could not be loaded, so no backup could be read or recorded. Check that Settings > File Manager answers, then retry; hub_list_backups reports whether the index loads."]
}

// The index file's text, or null when File Manager does not list it. Throws when the
// listing fails or a listed file cannot be read: rebuilding then would replace an index
// that exists. Specs replace this method and _writeItemBackupIndexStore with an in-memory store.
String _readItemBackupIndexStore() {
    if (!_fileManagerRootFiles().any { it.name == ITEM_BACKUP_INDEX_FILE }) return null
    String failure = null
    for (int attempt = 1; attempt <= 3; attempt++) {
        if (attempt > 1) pauseExecution(500)
        try {
            byte[] bytes = downloadHubFile(ITEM_BACKUP_INDEX_FILE)
            if (bytes != null) return new String(bytes, "UTF-8")
            failure = "the read returned no data"
        } catch (Exception e) {
            failure = e.message
        }
    }
    throw new IllegalStateException("'${ITEM_BACKUP_INDEX_FILE}' is listed in File Manager but could not be read after 3 attempts (${failure})")
}

void _writeItemBackupIndexStore(String json) {
    uploadHubFile(ITEM_BACKUP_INDEX_FILE, json.getBytes("UTF-8"))
}

private String _itemBackupIndexJson(Map manifest) {
    return groovy.json.JsonOutput.toJson([version: 1, entries: manifest])
}

// The index file's entries, or null when the file is absent. Unparseable bytes are copied
// aside before anything replaces them, then the index is rebuilt from the listing. A
// legacy atomicState index is merged in under its absent keys (the file wins), saved, and
// removed from app state.
private Map _loadItemBackupIndex(String owner) {
    String json = _readItemBackupIndexStore()
    Map index = null
    boolean rebuild = json == null
    if (json != null) {
        def parsed = null
        try { parsed = new groovy.json.JsonSlurper().parseText(json) } catch (Exception ignored) { }
        if (parsed instanceof Map && parsed.entries instanceof Map) {
            index = new LinkedHashMap(parsed.entries as Map)
        } else {
            // The aside copy is best-effort: a full File Manager must not leave every backup
            // operation refusing until someone repairs the index by hand.
            String aside = "mcp-backup-index.corrupt-${new Date(now()).format("yyyyMMdd-HHmmss")}.json"
            try {
                uploadHubFile(aside, json.getBytes("UTF-8"))
                mcpLog("error", "hub-admin", "Backup index file '${ITEM_BACKUP_INDEX_FILE}' is not a valid index; its content was copied to '${aside}' and the index is rebuilt from the File Manager listing")
            } catch (Exception e) {
                mcpLog("error", "hub-admin", "Backup index file '${ITEM_BACKUP_INDEX_FILE}' is not a valid index and its content could not be preserved as '${aside}' (${e.message}); the index is rebuilt from the File Manager listing")
            }
            rebuild = true
        }
    }
    if (atomicState.containsKey("itemBackupManifest")) {
        Map merged = new LinkedHashMap(index ?: [:])
        ((atomicState.itemBackupManifest ?: [:]) as Map).each { k, v -> if (!merged.containsKey(k)) merged.put(k, v) }
        ITEM_BACKUP_LEGACY_PENDING.add(owner)
        try {
            _writeItemBackupIndexStore(_itemBackupIndexJson(merged))
            _finishLegacyItemBackupMigration(owner)
        } catch (Exception e) {
            mcpLog("error", "hub-admin", "Could not write the backup index file '${ITEM_BACKUP_INDEX_FILE}' (${e.message}); the old index stays in app state until a backup write succeeds")
        }
        return merged
    }
    if (!rebuild) return index
    Map rebuilt = _rebuildItemBackupIndex()
    try { _writeItemBackupIndexStore(_itemBackupIndexJson(rebuilt)) }
    catch (Exception e) { mcpLog("warn", "hub-admin", "Rebuilt backup index (${rebuilt.size()} entries) could not be saved (${e.message}); the next backup write saves it") }
    return rebuilt
}

private void _finishLegacyItemBackupMigration(String owner) {
    if (!ITEM_BACKUP_LEGACY_PENDING.contains(owner)) return
    try {
        atomicState.remove("itemBackupManifest")
        ITEM_BACKUP_LEGACY_PENDING.remove(owner)
        mcpLog("info", "hub-admin", "Moved the backup index from app state to File Manager file '${ITEM_BACKUP_INDEX_FILE}'")
    } catch (Exception e) {
        mcpLog("error", "hub-admin", "Backup index is saved to File Manager but the old app-state copy could not be removed (${e.message}); the next backup write retries")
    }
}

// Index every managed backup file in File Manager by its name. Metadata the name does
// not carry (version, rule label, undo hashes) is lost.
// Throws when the listing fails, so nothing is adopted or deleted.
private Map _rebuildItemBackupIndex() {
    List files = _fileManagerRootFiles()
    String uuid = "(?:-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})?"
    List found = []
    int unsized = 0
    files.each { f ->
        String name = f.name
        Long listedAt = f.date as Long
        def code = name =~ /^mcp-(backup|prerestore)-(app|driver|library)-(\d+)${uuid}\.groovy$/
        def rule = name =~ /^mcp-rm-backup-(\d+)-((\d{8}-\d{6}-\d{3})${uuid})\.json$/
        if (code.matches()) {
            List g = code[0] as List
            // Library restores go through hub_update_library and take no pre-restore copy.
            if (g[1] == "prerestore" && g[2] == "library") return
            String base = (g[1] == "prerestore" ? "prerestore_" : "") + "${g[2]}_${g[3]}"
            if (f.size == null) unsized++
            found << [base: base, entry: [type: g[2], id: g[3].toString(), fileName: name, timestamp: listedAt ?: 0L,
                                          sourceLength: f.size, sizeBytes: f.size]]
        } else if (rule.matches()) {
            List g = rule[0] as List
            if (!g[1].toString().isInteger()) {
                mcpLog("warn", "hub-admin", "Backup index rebuild skipped '${name}': rule id ${g[1]} is out of range")
                return
            }
            Integer ruleId = g[1].toString() as Integer
            Long namedAt = null
            try { namedAt = Date.parse("yyyyMMdd-HHmmss-SSS", g[3].toString()).time }
            catch (Exception parseErr) { mcpLog("debug", "hub-admin", "Backup index rebuild: '${name}' has no parseable time in its name (${parseErr.message}); using the listed date") }
            if (f.size == null) unsized++
            found << [base: "rm-rule_${ruleId}_${g[2]}".toString(), entry: [type: "rm-rule", id: ruleId, ruleId: ruleId, fileName: name,
                     timestamp: namedAt ?: listedAt ?: 0L, sourceLength: f.size, sizeBytes: f.size]]
        }
    }
    // Newest file of an item keeps the key restore and reuse look up; older copies get a
    // suffixed key so they stay listed, restorable and under retention.
    Map rebuilt = new LinkedHashMap()
    found.sort { a, b -> (b.entry.timestamp as Long) <=> (a.entry.timestamp as Long) }.each { item ->
        String key = item.base
        int n = 1
        while (rebuilt.containsKey(key)) key = "${item.base}_${n++}".toString()
        rebuilt.put(key, item.entry)
    }
    if (unsized) mcpLog("warn", "hub-admin", "Backup index rebuild: ${unsized} adopted backup file(s) have no size in the File Manager listing and count 0 bytes against the backup storage budget")
    mcpLog("info", "hub-admin", "Rebuilt the backup index from File Manager: ${rebuilt.size()} backup file(s) indexed")
    return rebuilt
}

// size and date stay null, not 0, when the hub omits them or sends a non-number, so an unknown
// value never reads as an empty file or the epoch.
Map _fileManagerListing(String folder = null) {
    String text = hubInternalGet("/hub/fileManager/json", folder ? [folder: folder] : null)?.toString()
    if (!text) throw new IllegalStateException("/hub/fileManager/json returned no data")
    def parsed = new groovy.json.JsonSlurper().parseText(text)
    def files = null
    if (parsed instanceof List) {
        files = parsed
    } else if (parsed instanceof Map) {
        // An empty folder answers files:[]; only a shape without the key falls back to its values.
        files = parsed.containsKey("files") ? parsed.files : parsed.values()?.flatten()
    }
    if (!(files instanceof List)) throw new IllegalStateException("/hub/fileManager/json returned an unrecognised shape")
    List entries = (files as List).collect { f ->
        f instanceof Map
            ? [name: f.name?.toString(), type: f.type?.toString(), size: _fileManagerLong(f.size), date: _fileManagerLong(f.date),
               backupIncluded: f.backupIncluded instanceof Boolean ? f.backupIncluded : null]
            : [name: f?.toString(), type: null, size: null, date: null, backupIncluded: null]
    }.findAll { it.name }
    // A non-empty answer without a files list that yields nothing is almost always a firmware
    // shape change, which would otherwise read as an empty File Manager.
    if (entries.isEmpty() && parsed && !(parsed instanceof Map && parsed.containsKey("files"))) {
        String shapeHint = (parsed instanceof Map) ? "Map with keys=${parsed.keySet()?.take(10)?.toList()}" :
                           (parsed instanceof List) ? "List of ${parsed.size()} unnamed entries" : _typeName(parsed)
        mcpLog("warn", "file-manager", "File Manager listing yielded zero files (${shapeHint}) -- shape may not be recognized", null, [details: [shape: shapeHint]])
    }
    Map selection = (parsed instanceof Map && parsed.backupSelection instanceof Map) ? parsed.backupSelection : null
    return [files: entries,
            freeSpace: parsed instanceof Map ? _fileManagerLong(parsed.freeSpace) : null,
            excludedFiles: selection?.excludedFiles]
}

private Long _fileManagerLong(v) {
    return v != null && v.toString().isLong() ? v.toString().toLong() : null
}

// In-process, so it skips the /hub/fileManager/json round trip; it has no backup or free-space
// fields.
List _fileManagerRootEntries() {
    def files = getHubFiles()
    if (!(files instanceof Collection)) throw new IllegalStateException("getHubFiles() returned no file list")
    return files.collect { f -> [name: f?.name?.toString(), type: f?.type?.toString(), size: _fileManagerLong(f?.size), date: _fileManagerLong(f?.date)] }
        .findAll { it.name }
}

List _fileManagerRootFiles() {
    return _fileManagerRootEntries().findAll { it.type != "dir" }.collect { [name: it.name, size: it.size, date: it.date] }
}

private void _commitItemBackupManifest(Map manifest) {
    String owner = _stateOwnerKey()
    // Keep the last successful view if persistence throws; reloading an execution's
    // stale snapshot would lose another worker's already committed entries.
    _writeItemBackupIndexStore(_itemBackupIndexJson(manifest))
    _finishLegacyItemBackupMigration(owner)
    // Detach entries on the way in as well, so no caller keeps a handle into the shared view.
    ITEM_BACKUP_MANIFESTS.put(owner, manifest.collectEntries { key, entry ->
        [(key): entry instanceof Map ? new LinkedHashMap(entry) : entry]
    })
}

// The reusable within-the-hour baseline for key, or null when a fresh backup is
// needed. The caller holds the monitor; manifest is its committed view.
Map _reusableItemBackup(Map manifest, String key, String label, Collection protectedKeys) {
    def existing = manifest[key]
    if (!_isReusableItemBackup(existing)) return null
    mcpLog("debug", "hub-admin", "${label} backup for ${key} already exists (${formatTimestamp(existing.timestamp)}), skipping")
    _repairItemBackupRetention(manifest, key, existing as Map, protectedKeys)
    return existing
}

// A backup taken within the last hour stands in for a new one, keeping the pre-edit original.
boolean _isReusableItemBackup(entry) {
    return entry instanceof Map && !entry.deletePending && entry.timestamp instanceof Number &&
        (now() - (entry.timestamp as Long)) < 3600000
}

private String _itemBackupFileName(String preferred) {
    // Replacing a published file before committing its new entry destroys rollback
    // material if publication fails. First-time backups keep the familiar filename.
    if (!_itemBackupManifest().values().any { it?.fileName?.toString() == preferred }) return preferred
    int dot = preferred.lastIndexOf('.')
    return preferred.substring(0, dot) + "-${java.util.UUID.randomUUID()}" + preferred.substring(dot)
}

// Reuse is the backup-taking path that never publishes, so an index left over its
// limits (an older version's entries, adopted files) is repaired by republishing the
// unchanged entry. The repair is best-effort: the reused baseline is valid whether or
// not the trim persists.
void _repairItemBackupRetention(Map manifest, String key, Map entry, Collection protectedKeys) {
    if (!_itemBackupRetentionVictims(manifest, [key] + (protectedKeys ?: []))) return
    try {
        _publishItemBackup(key, entry, protectedKeys)
        mcpLog("info", "hub-admin", "Trimmed the backup index to its retention limits while reusing the baseline for ${key}; the evicted files were deleted best-effort")
    } catch (Exception e) {
        mcpLog("error", "hub-admin", "Backup retention repair failed for ${key} (${e.message}); reusing the existing baseline and leaving the index over its limits until a later publication succeeds")
    }
}

// The file was uploaded under a name no committed entry references, so a failed
// publication would leave it unreferenced in File Manager. Reclaim it, then rethrow.
void _publishUploadedItemBackup(String key, Map entry, protectedKey = null) {
    try {
        _publishItemBackup(key, entry, protectedKey)
    } catch (Exception publishError) {
        String fileName = entry.fileName?.toString()
        mcpLog("error", "hub-admin", "Backup file '${fileName}' was uploaded but its manifest entry could not be published (${publishError.message}); removing the unreferenced file")
        try { deleteHubFile(fileName) }
        catch (Exception reclaimError) { mcpLog("error", "hub-admin", "Unreferenced backup file '${fileName}' could not be removed: ${reclaimError.message}; delete it manually from Settings > File Manager") }
        throw publishError
    }
}

// Backups are evicted only when the byte budget is exceeded; an app, driver or library key
// is otherwise replaced in place by that item's next baseline. Only the published key and
// protectedKey are never evicted: an active restore target, or (a collection) every backup an
// operation has taken and still depends on.
void _publishItemBackup(String key, Map entry, protectedKey = null) {
    Collection keep = (protectedKey instanceof Collection) ? (protectedKey as Collection) : [protectedKey]
    synchronized (ITEM_BACKUP_MANIFESTS) {
        // previous must survive the removals below: it is what finds the files no entry references any more.
        Map previous = _itemBackupManifest()
        Map manifest = new LinkedHashMap(previous)
        manifest.put(key, entry)
        // An unrecovered pending-deletion marker cannot authorize reuse; publication
        // purges the leftovers; their files are removed best-effort below.
        manifest.keySet().findAll { it != key && !keep.contains(it) && manifest[it]?.deletePending }.each { manifest.remove(it) }
        List victims = _itemBackupRetentionVictims(manifest, [key] + keep)
        victims.each { manifest.remove(it) }
        if (victims) mcpLog("info", "hub-admin", "Backup retention evicted ${victims.size()} backup(s) while publishing ${key}: ${victims.join(', ')}")
        _commitItemBackupManifest(manifest)
        Set retainedFiles = manifest.values().collect { it?.fileName?.toString() } as Set
        // Unlink durably first; an optional file-delete failure leaves an orphan,
        // never a retained entry whose rollback file was deleted before publication.
        previous.values().collect { it?.fileName?.toString() }.findAll { it && !retainedFiles.contains(it) }.unique().each { file ->
            try { deleteHubFile(file) }
            catch (Exception e) { mcpLog("error", "hub-admin", "Backup manifest committed but old file '${file}' could not be deleted: ${e.message}; no backup references it, remove it from Settings > File Manager if it is still present") }
        }
    }
}

// Keys to evict while indexed bytes exceed the backup budget, oldest first across all items
// and kinds. Only keepKeys are never chosen, so an item's only
// backup goes when it is the oldest. When the kept entries alone exceed the budget no eviction
// can reach it, so nothing else goes for them. Pending entries are left to the pending purge.
List _itemBackupRetentionVictims(Map manifest, Collection keepKeys) {
    long budget = _itemBackupByteBudget()
    long used = 0L
    manifest.each { k, v -> if (!v?.deletePending) used += _itemBackupEntryBytes(v) }
    List victims = []
    if (used <= budget) return victims
    Set kept = new HashSet(keepKeys)
    long keptBytes = 0L
    kept.each { k -> if (manifest[k] && !manifest[k].deletePending) keptBytes += _itemBackupEntryBytes(manifest[k]) }
    if (keptBytes > budget) return victims
    Closure stamp = { k -> def t = manifest[k]?.timestamp; t instanceof Number ? (t as Long) : 0L }
    List candidates = manifest.keySet().findAll { !kept.contains(it) && !manifest[it]?.deletePending }
        .sort { a, b -> stamp(a) <=> stamp(b) }
    for (k in candidates) {
        if (used <= budget) break
        victims << k
        used -= _itemBackupEntryBytes(manifest[k])
    }
    return victims
}

// The "Backup storage budget (MB)" setting: default 10, clamped to 1..ITEM_BACKUP_MAX_BUDGET_MB,
// fractions truncated. The Advanced page input is a plain number field; only
// hub_update_mcp_settings refuses out-of-range values.
long _itemBackupBudgetMb() {
    def value = settings?.backupBudgetMb
    if (value == null) return ITEM_BACKUP_DEFAULT_BUDGET_MB
    BigDecimal mb = null
    try { mb = new BigDecimal(value.toString()) } catch (Exception ignored) { }
    if (mb == null) {
        if (ITEM_BACKUP_BUDGET_WARNED.add(value.toString())) {
            mcpLog("warn", "hub-admin", "Backup storage budget setting '${value}' is not a number; using the ${ITEM_BACKUP_DEFAULT_BUDGET_MB} MB default")
        }
        return ITEM_BACKUP_DEFAULT_BUDGET_MB
    }
    if (mb < 1) return 1L
    if (mb > ITEM_BACKUP_MAX_BUDGET_MB) return ITEM_BACKUP_MAX_BUDGET_MB
    return mb.longValue()
}

long _itemBackupByteBudget() {
    return _itemBackupBudgetMb() * 1024L * 1024L
}

// Bytes a backup counts against the budget. Older entries carry only sourceLength
// (characters for code, bytes for rule snapshots).
long _itemBackupEntryBytes(entry) {
    if (!(entry instanceof Map)) return 0L
    def n = entry.sizeBytes != null ? entry.sizeBytes : entry.sourceLength
    if (n instanceof Number) return n as Long
    if (n?.toString()?.isLong()) return n.toString().toLong()
    return 0L
}

// Pending-deletion entries are excluded, as they are from eviction.
Map _itemBackupBudgetUsage(Map manifest) {
    long used = 0L
    manifest.values().each { if (!it?.deletePending) used += _itemBackupEntryBytes(it) }
    return [usedBytes: used, limitBytes: _itemBackupByteBudget()]
}

// The eviction rule every backup answers with: the retentionNote / backupRetentionNote and
// retentionPolicy fields, and the tail of restore and undo hints.
String _itemBackupRetentionNote() {
    return "Backups are removed only when all MCP backups together exceed the ${_itemBackupBudgetMb()} MB storage budget, oldest first across every item and kind; only the backup being taken and an active restore target are never removed. When those alone exceed the budget nothing is removed, and the backups stay over it until a later backup's removal reaches them, oldest first."
}

/** Remove manifest records that point at a File Manager file after that file is deleted. */
List unlinkItemBackupManifestFile(String fileName, String exactKey = null) {
    if (!fileName) return []
    synchronized (ITEM_BACKUP_MANIFESTS) {
        Map manifest = _itemBackupManifest()
        List removed = manifest.findAll { key, entry ->
            (exactKey == null || key?.toString() == exactKey) && entry?.fileName?.toString() == fileName
        }.keySet().toList()
        removed.each { manifest.remove(it) }
        if (removed) _commitItemBackupManifest(manifest)
        return removed.collect { it.toString() }
    }
}

// Delete any File Manager file; backup-manifest entries that point at it are marked
// pending first and unlinked after, so a half-done deletion can never authorize reuse.
private Map _deleteHubFileAndUnlinkBackups(String fileName) {
    return _withBackupLock("delete file ${fileName}") {
        Map previous = _itemBackupManifest()
        List keys = previous.findAll { key, entry -> entry?.fileName?.toString() == fileName }.keySet().toList()
        if (keys) {
            Map pending = new LinkedHashMap(previous)
            keys.each { key -> pending.put(key, previous.get(key) + [deletePending: true]) }
            _commitItemBackupManifest(pending)
        }
        try { deleteHubFile(fileName) }
        catch (Exception deleteError) {
            if (keys) {
                // A lost delete response does not prove the file survived.
                byte[] remaining = null
                try { remaining = downloadHubFile(fileName) }
                catch (Exception probeError) { mcpLog("warn", "hub-admin", "Could not verify '${fileName}' after a failed delete: ${probeError.message}") }
                if (remaining == null || remaining.length == 0) {
                    throw new IllegalStateException("File '${fileName}' deletion outcome is unconfirmed: ${deleteError.message}. Backup metadata under ${keys} stays pending deletion because the file could not be verified. Check File Manager; hub_get_backup or hub_restore_backup can recover a readable file.", deleteError)
                }
                try { _commitItemBackupManifest(previous) }
                catch (Exception resetError) {
                    throw new IllegalStateException("File '${fileName}' deletion failed: ${deleteError.message}; resetting pending deletion also failed: ${resetError.message}. Backup metadata under ${keys} stays marked pending deletion, so it cannot be reused as a baseline until cleared. Check File Manager; hub_get_backup or hub_restore_backup can recover the marker if the file is still readable.", deleteError)
                }
            }
            throw deleteError
        }
        // If unlinking fails, the durable pending marker prevents baseline reuse
        // until the next backup publication purges it.
        try { unlinkItemBackupManifestFile(fileName) }
        catch (Exception cleanupError) {
            mcpLog("error", "hub-admin", "File '${fileName}' deleted but backup metadata cleanup failed: ${cleanupError.message}")
            return [partial: true, fileDeleted: true, manifestCleanupPending: true,
                    pendingBackupKeys: keys.collect { it.toString() },
                    manifestCleanupError: cleanupError.message,
                    note: keys
                        ? "The file is already deleted; do not repeat the deletion. Its durable deletePending entries cannot be reused as baselines and are purged by the next backup publication."
                        : "The file is already deleted; do not repeat the deletion. It had no backup-manifest entry, so no metadata needs repair."]
        }
        return [:]
    }
}

/**
 * Formats an epoch timestamp into a human-readable age string (e.g., "5 minutes ago").
 */
def formatAge(Long timestamp) {
    if (!timestamp) return "unknown"
    def elapsed = now() - timestamp
    if (elapsed < 60000) return "just now"
    def minutes = (elapsed / 60000) as Integer
    if (elapsed < 3600000) return "${minutes} ${minutes == 1 ? 'minute' : 'minutes'} ago"
    def hours = (elapsed / 3600000) as Integer
    if (elapsed < 86400000) return "${hours} ${hours == 1 ? 'hour' : 'hours'} ago"
    def days = (elapsed / 86400000) as Integer
    return "${days} ${days == 1 ? 'day' : 'days'} ago"
}

// Central result decoration (SEP-2575), stamped here so the preserialized tools/call fast path
// gets it too. The two keys have DIFFERENT era rules and the difference is load-bearing:
// `resultType` is 2026-07-28-only, because legacy clients parse an empty result with a STRICT
// schema (the TS SDK's EmptyResultSchema rejects unknown keys) and would fail every `ping`
// keepalive; `_meta` is unconditional, being a modeled key in every revision. A handler needing
// resultType regardless of era sets it itself (handleServerDiscover does). A caller-set value
// always wins -- MRTR returns "input_required" -- and the map is copied before decoration.
def jsonRpcResult(id, result) {
    def body = result
    if (body instanceof Map) {
        body = [:] + body
        if (!body.containsKey("resultType") && _modernEraRequest()) body.resultType = "complete"
        def meta = (body["_meta"] instanceof Map) ? ([:] + body["_meta"]) : [:]
        if (!meta.containsKey("io.modelcontextprotocol/serverInfo")) {
            // serverIdentity() is the single identity source; its optional
            // updateAvailable extra is permitted -- Implementation requires only
            // name + version, other fields are open.
            meta["io.modelcontextprotocol/serverInfo"] = serverIdentity()
        }
        body["_meta"] = meta
    }
    return [jsonrpc: "2.0", id: id, result: body]
}

def jsonRpcError(id, code, message, data = null) {
    def error = [jsonrpc: "2.0", id: id, error: [code: code, message: message]]
    if (data) error.error.data = data
    return error
}

// Per-call MCP traffic stays out of mcpLog on purpose: at debug level it would flush the
// 100-entry MCP history within about 50 calls. Read it through hub_get_logs mode=past.
def logMcpTraffic(msg) {
    if (settings.debugLogging) {
        log.debug msg
    }
}

// ==================== MCP DEBUG LOGGING SYSTEM ====================

/**
 * Initialize the debug logging state structure
 */
def initDebugLogs() {
    String appId = app?.id?.toString() ?: "0"
    synchronized (DEBUG_LOG_BUFFERS) {
        if (DEBUG_LOG_BUFFERS.containsKey(appId)) return DEBUG_LOG_BUFFERS[appId]
        def legacy = state.debugLogs instanceof Map ? state.debugLogs : [:]
        def config = [logLevel: legacy.config?.logLevel ?: "error", maxEntries: 100]
        String generation = atomicState.debugLogGeneration
        boolean fresh = !generation
        if (fresh) {
            generation = java.util.UUID.randomUUID().toString()
            atomicState.debugLogGeneration = generation
        }
        def buffer = [appId: appId, generation: generation, config: config,
                      entries: [], hydrated: fresh]
        // The old state-backed history is discarded once; subsequent reloads use native logs.
        state.debugLogs = [config: config]
        DEBUG_LOG_BUFFERS.put(appId, buffer)
        return buffer
    }
}

private Map _debugLogRecord(Map raw, String id) {
    def entry = [timestamp: raw.timestamp instanceof Number ? raw.timestamp.longValue() : now(),
                 level: raw.level, component: raw.component, message: raw.message?.toString()?.take(500)]
    if (raw.ruleId) entry.ruleId = raw.ruleId
    if (raw.ruleName) entry.ruleName = raw.ruleName
    if (raw.duration) entry.duration = raw.duration
    if (raw.stackTrace) entry.stackTrace = raw.stackTrace.toString().take(1000)
    if (raw.details) entry.details = raw.details
    if (raw.client) entry.client = raw.client.toString()
    // Detach nested caller data once per line; never serialize the whole ring on append.
    def detached = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(entry))
    return [id: id, entry: detached]
}

private void _appendDebugLogRecord(Map buffer, Map record) {
    buffer.entries << record
    while (buffer.entries.size() > 100) {
        buffer.entries.remove((int)0)
    }
}

private void _emitNativeDebugLog(Map buffer, Map record, String fullMessage = null) {
    def nativeEntry = fullMessage == null ? record.entry : record.entry + [message: fullMessage]
    String line = "[MCP1] " + groovy.json.JsonOutput.toJson(
        [appId: buffer.appId, generation: buffer.generation, id: record.id, entry: nativeEntry])
    switch (record.entry.level) {
        case "debug": log.debug line; break
        case "info": log.info line; break
        case "warn": log.warn line; break
        case "error": log.error line; break
        default: log.warn "(unknown level '${record.entry.level}') ${line}"; break
    }
}

private Map _getDebugLogHistoryResult(Map args = [:]) {
    def buffer = initDebugLogs()
    String generation
    synchronized (buffer) {
        if (buffer.hydrated) return [entries: _debugLogSnapshot(buffer)]
        generation = buffer.generation
    }
    if (!_logsJsonUsesBackgroundFetch()) return [entries: _fetchDebugLogHistory(buffer, generation)]
    long t0 = args?.__reqT0 instanceof Number ? args.__reqT0 as Long : now()
    _scheduleDebugLogHistory(buffer)
    long deadline = t0 + _logsJsonObserveWaitMs()
    long remainingBudget = Math.max(0L, deadline - now())
    while (true) {
        synchronized (buffer) {
            if (buffer.hydrated) return [entries: _debugLogSnapshot(buffer)]
            if (buffer.fetchError) throw new IllegalStateException("Native log recovery failed; retry this request: ${buffer.fetchError}")
        }
        long remaining = Math.min(remainingBudget, Math.max(0L, deadline - now()))
        if (remaining <= 0L) return [status: "in_progress", retryable: true,
            note: "Native log history is loading. Continue with requestState when supplied, otherwise repeat the same call."]
        long waitMs = Math.min(WORKER_POLL_MS, remaining)
        pauseExecution(waitMs)
        remainingBudget -= waitMs
    }
}

def getDebugLogEntries(Map args = [:]) {
    def history = getDebugLogReadResult(args)
    if (history.entries != null) return history.entries
    throw new IllegalStateException(history.error ?: history.note)
}

private void _scheduleDebugLogHistory(Map buffer) {
    String fetchId
    String generation
    synchronized (buffer) {
        if (buffer.hydrated) return
        // Allow a full HTTP timeout plus authentication retry before replacing a worker.
        if (buffer.fetchStartedAt instanceof Number && now() - (buffer.fetchStartedAt as Long) < 90000L) return
        fetchId = java.util.UUID.randomUUID().toString()
        generation = buffer.generation
        buffer.fetchId = fetchId
        buffer.fetchStartedAt = now()
    }
    try {
        runInMillis(WORKER_START_DELAY_MS, "runDebugLogHistoryFetch", [overwrite: false,
            data: [appId: buffer.appId, generation: generation, fetchId: fetchId]])
    } catch (Exception e) {
        synchronized (buffer) {
            if (buffer.fetchId == fetchId) buffer.remove("fetchStartedAt")
        }
        throw e
    }
}

def runDebugLogHistoryFetch(Map job = [:]) { _loadGuardTimed { _runDebugLogHistoryFetchBody(job) } }

def _runDebugLogHistoryFetchBody(Map job = [:]) {
    def buffer = initDebugLogs()
    synchronized (buffer) {
        if (job.appId != buffer.appId || job.generation != buffer.generation ||
            !job.fetchId || job.fetchId != buffer.fetchId || buffer.hydrated ||
            buffer.fetchClaimId == job.fetchId) return
        // A scheduled callback can be redelivered while its original fetch is running.
        buffer.fetchClaimId = job.fetchId
    }
    try {
        _fetchDebugLogHistory(buffer, job.generation.toString(), job.fetchId.toString())
    } catch (Exception e) {
        synchronized (buffer) {
            if (buffer.generation == job.generation && buffer.fetchId == job.fetchId) {
                buffer.fetchError = e.message ?: e.class.simpleName
            }
        }
    } finally {
        synchronized (buffer) {
            if (buffer.generation == job.generation && buffer.fetchId == job.fetchId) buffer.remove("fetchStartedAt")
        }
    }
}

private List _fetchDebugLogHistory(Map buffer, String generation, String fetchId = null) {
    // Recovery is a reader cost. Logging continues while the scoped hub read runs.
    def text = hubInternalGet("/logs/past/json", [type: "app", id: buffer.appId], 30)
    def rows = text ? new groovy.json.JsonSlurper().parseText(text) : null
    if (!(rows instanceof List)) throw new IllegalStateException("Unexpected native log history response")
    def recovered = [:]
    rows.each { row ->
        def parsed = _parseHubLogLine(row?.toString())
        if (parsed?.sourceId != null && (parsed.type != "app" || parsed.sourceId != buffer.appId)) return
        String message = parsed?.message ?: ""
        int marker = message.indexOf("[MCP1] ")
        if (marker >= 0) {
            def envelope
            try {
                envelope = new groovy.json.JsonSlurper().parseText(message.substring(marker + 7))
            } catch (Exception ignored) {
                // A native line may have been truncated by the hub's own log retention.
                envelope = null
            }
            if (envelope instanceof Map && envelope.appId == buffer.appId &&
                envelope.generation == generation && envelope.id && envelope.entry instanceof Map) {
                recovered.put(envelope.id, _debugLogRecord(envelope.entry, envelope.id.toString()))
            }
        }
    }
    synchronized (buffer) {
        // A clear during the HTTP read establishes a new generation; old rows stay excluded.
        if (buffer.generation == generation && (fetchId == null || buffer.fetchId == fetchId)) {
            buffer.entries.each { recovered.put(it.id, it) }
            buffer.entries = []
            recovered.values().each { _appendDebugLogRecord(buffer, it) }
            buffer.hydrated = true
            buffer.remove("fetchError")
        }
        return _debugLogSnapshot(buffer)
    }
}

private List _debugLogSnapshot(Map buffer) {
    return new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(buffer.entries.collect { it.entry }))
}

def getDebugLogReadResult(Map args = [:]) {
    try {
        def result = _getDebugLogHistoryResult(args)
        return result.entries ? result + [entries: _withoutHiddenRuleRows(result.entries)] : result
    } catch (Exception e) {
        // Diagnostic consumers can still report independent hub and rule information.
        return [entries: null, retryable: true, error: "MCP log history unavailable: ${e.message ?: e.class.simpleName}".toString()]
    }
}

// A running legacy rule logs as component "rule". Off shows nothing of the engine, so those rows are left out.
List _withoutHiddenRuleRows(List rows) { _legacyEngineShown() ? rows : rows.findAll { it.component != "rule" } }

// A clear starts a new generation: native lines from older generations are never recovered, so
// nothing needs reading first. The count is known only once history has been loaded.
def clearDebugLogEntries() {
    def buffer = initDebugLogs()
    synchronized (buffer) {
        Integer count = buffer.hydrated ? buffer.entries.size() : null
        String generation = java.util.UUID.randomUUID().toString()
        atomicState.debugLogGeneration = generation
        if (atomicState.reportErrors != null) atomicState.reportErrors = []
        buffer.generation = generation
        buffer.entries = []
        buffer.hydrated = true
        buffer.remove("fetchId")
        buffer.remove("fetchClaimId")
        buffer.remove("fetchStartedAt")
        buffer.remove("fetchError")
        return [clearedCount: count]
    }
}

def setDebugLogLevel(String level) {
    def buffer = initDebugLogs()
    synchronized (buffer) {
        def config = [logLevel: level, maxEntries: 100]
        state.debugLogs = [config: config]
        buffer.config = config
    }
}

/**
 * Get available log levels in priority order
 */
def getLogLevels() {
    return ["debug", "info", "warn", "error"]
}

/**
 * Get configured log level threshold
 * Checks settings first (UI), then state (MCP hub_set_log_level), then defaults to "error"
 */
def getConfiguredLogLevel() {
    // Settings take priority (can be set via UI)
    if (settings.mcpLogLevel) return settings.mcpLogLevel
    // Fall back to state (can be set via MCP hub_set_log_level tool)
    def buffer = initDebugLogs()
    synchronized (buffer) { return buffer.config.logLevel }
}

/**
 * Check if a log level should be recorded based on threshold
 */
def shouldLog(level) {
    def levels = getLogLevels()
    def currentIndex = levels.indexOf(getConfiguredLogLevel())
    def logIndex = levels.indexOf(level)
    // Fail open on an unrecognized level so a typo'd level is never silently
    // swallowed -- the mcpLog switch default below emits a self-diagnosing warn.
    if (logIndex == -1) return true
    return logIndex >= currentIndex
}

/**
 * Add a log entry to the MCP-accessible debug buffer
 */
def mcpLog(String level, String component, String message, String ruleId = null, Map extraData = null) {
    def buffer = initDebugLogs()
    if (!shouldLog(level)) return
    _mcpLogRecord(buffer, level, component, message, ruleId, extraData)
}

// The recording half of mcpLog, past the level threshold. Besides mcpLog, only the write audit
// records and the drop of every kept form page call it, to skip the threshold so they exist at the default level.
private void _mcpLogRecord(Map buffer, String level, String component, String message, String ruleId, Map extraData) {
    def raw = [timestamp: now(), level: level, component: component, message: message, ruleId: ruleId]
    ["duration", "ruleName", "details", "stackTrace"].each { key -> if (extraData?.get(key)) raw[key] = extraData[key] }
    if (callerClient != null) raw.client = callerClient.label
    def record = _debugLogRecord(raw, java.util.UUID.randomUUID().toString())
    synchronized (buffer) {
        if (level == "error" && settings?.retainReportErrors == true) _retainReportError(raw)
        _emitNativeDebugLog(buffer, record, message)
        _appendDebugLogRecord(buffer, record)
    }
}

/**
 * Log an error with optional exception details
 */
def mcpLogError(String component, String message, Exception e = null, String ruleId = null) {
    def extraData = [:]
    if (e) {
        // The failing line first, then the frames (the fallback stack already starts with it).
        def line = _exceptionWithLine(e)
        def stack = _exceptionStack(e)
        extraData.stackTrace = stack.startsWith(line) ? stack : "${line}\n${stack}".toString()
    }
    mcpLog("error", component, message, ruleId, extraData)
}

// Class name for diagnostics. getClass() is sandbox-blocked; firmware 2.5.2's getObjectClassName
// is the sanctioned stand-in. Older firmware gets an instanceof label.
def _typeName(v) {
    if (v == null) return "null"
    try {
        def n = getObjectClassName(v)
        if (n) return n.toString().tokenize('.').last()
    } catch (Exception ignored) { }
    if (v instanceof Map) return "Map"
    if (v instanceof List) return "List"
    if (v instanceof CharSequence) return "String"
    if (v instanceof Number) return "Number"
    if (v instanceof Boolean) return "Boolean"
    return "unknown"
}

// Dotted numeric version compare (2.5.2.134 vs 2.5.2.129): 1, 0 or -1; null when either is not
// purely numeric, so a caller can report "unknown" instead of guessing.
Integer _compareVersions(String a, String b) {
    def pat = ~/^\d+(\.\d+)*$/
    if (!(a?.trim() ==~ pat) || !(b?.trim() ==~ pat)) return null
    def x = a.trim().tokenize('.').collect { it as long }
    def y = b.trim().tokenize('.').collect { it as long }
    for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
        long l = i < x.size() ? x[i] : 0L
        long r = i < y.size() ? y[i] : 0L
        if (l != r) return l > r ? 1 : -1
    }
    return 0
}

// True only when the hub's firmware is known and older than `version`.
boolean _hubFirmwareBefore(String version) {
    def fw = null
    try { fw = location?.hub?.firmwareVersionString?.toString() } catch (Exception ignored) { }
    Integer c = _compareVersions(fw, version)
    return c != null && c < 0
}

// "<class>: <message> on line N" -- the platform's getExceptionMessageWithLine (firmware 2.5.2)
// names the failing line of this app's own source; older firmware gets class and message.
def _exceptionWithLine(Throwable e) {
    try {
        def withLine = getExceptionMessageWithLine(e)
        if (withLine) return withLine.toString()
    } catch (Exception ignored) { }
    return "${e.class.name}: ${e.message}".toString()
}

// The platform's getStackTrace(Throwable) keeps only this app's frames (cut here at 2000 chars);
// older firmware gets "class: message" and the first five raw JVM frames.
def _exceptionStack(Throwable e) {
    try {
        def trace = getStackTrace(e)
        if (trace) return trace.toString().take(2000)
    } catch (Exception ignored) { }
    return ("${e.class.name}: ${e.message}\n" + (e.getStackTrace()?.take(5)?.collect { it.toString() }?.join("\n") ?: "")).toString()
}

// ==================== HPM PACKAGE STATE TOOL IMPLEMENTATIONS ====================


// Coerce an app id argument (Number or numeric String) to Integer through _exactIntId, refusing anything else.
private Integer normalizeRuleId(def ruleId) {
    Integer exact = _exactIntId(ruleId)
    if (exact == null) throw new IllegalArgumentException("The app id must be a positive whole number within the hub's id range, got: ${_idShown(ruleId)}. Find app ids with hub_list_apps or hub_list_rules.")
    return exact
}

// An id as an error names it. A JSON number past the long range can arrive already overflowed (modulo 2^64) by the
// request parser, so a number outside the hub's id range is described rather than echoed.
String _idShown(Object id) {
    try { if (new BigDecimal(id.toString().trim()).abs() > Integer.MAX_VALUE) return "a number outside the hub's id range" } catch (Exception ignored) { }
    id instanceof CharSequence ? "'${id}'".toString() : id?.toString()
}

// An id that is a positive whole number within int range, else null. toInteger() would wrap 4294967696 to 400 and
// truncate 400.7 to 400, so a destructive tool would act on app 400.
Integer _exactIntId(Object id) {
    try {
        def s = id?.toString()?.trim()
        if (!s) return null
        def bd = new BigDecimal(s)
        if (bd.stripTrailingZeros().scale() > 0) return null
        int value = bd.intValueExact()
        // Hub ids start at 1, so 0 and negatives name nothing.
        return value > 0 ? value : null
    } catch (Exception ignored) { return null }
}

// ============ SHARED CLASSIC-DYNAMICPAGE WIZARD PRIMITIVES ============
//
// These helpers drive Hubitat's classic dynamicPage / submitOnChange admin-UI
// protocol and are SHARED across domains -- the native-RM tools (now in
// McpNativeRulesLib) plus the devices, variables, app-cloner, code-management,
// and visual-rules libraries all call them. They stay in the host app because a
// library-private home would force a forbidden cross-#include (AGENTS.md).
//
// The wire-format contract works around Hubitat's SmartApp parent-type check
// (addChildApp('hubitat', 'Rule-5.1', ...) is blocked) by hitting the hub's
// admin-layer endpoints directly via session cookie:
//
//   Create:   GET  /installedapp/createchild/<ns>/<appName>/parent/<pid>  → 302
//   Read:     GET  /installedapp/configure/json/<id>[/<subpage>]
//   Status:   GET  /installedapp/statusJson/<id>
//   Update:   POST /installedapp/update/json  (x-www-form-urlencoded)
//   Button:   POST /installedapp/btn
//   Delete:   GET  /installedapp/forcedelete/<id>/quiet
//
// The capability-multiple contract: multi-device capability inputs need
// THREE paired fields in the same POST (settings[name]=csv, name.type=
// capability.X, name.multiple=true). Omitting `.multiple=true` silently
// rewrites the AppSetting DB flag to false and every subsequent page
// render throws `Command 'size' is not supported by device` against RM's
// list-of-devices code paths. _rmBuildSettingsBody emits the full group
// from the input schema automatically, so callers never have to remember.

// Built-in app types hub_set_native_app can create, by the child appName the parent's create control
// carries and the parent type name. Edit, delete and backup work on any app id. visual_rule stays so a
// snapshot can name the type; VRB children are Vue-JSON apps with no classic page, served by
// hub_get_visual_rule and hub_set_visual_rule.
private Map _appTypeRegistry() {
    return [
        rule_machine: [appName: "Rule-5.1", parentTypeName: "Rule Machine"],
        button_controller: [appName: "Button Controller-5.1", parentTypeName: "Button Controllers"],
        groups_scenes: [appName: "Group-2.1", parentTypeName: "Groups and Scenes"],
        notifier: [appName: "Notifier", parentTypeName: "Notifications"],
        visual_rule: [appName: "Visual Rule Builder", parentTypeName: "Visual Rules Builder"],
        basic_rule: [appName: "Basic Rule-1.0", parentTypeName: "Basic Rules"],
        button_rule: [appName: "Button Rule-5.1", parentTypeName: "Button Controllers"],
        room_lighting: [appName: "Room Lights", parentTypeName: "Room Lighting"],
        scene: [appName: "Scene-1.2", parentTypeName: "Groups and Scenes"],
        thermostat_scheduler: [appName: "Thermostat Scheduler 2.0", parentTypeName: "Thermostat Schedulers"],
        thermostat_controller: [appName: "Thermostat Controller 2.0", parentTypeName: "Thermostat Controllers"]
    ]
}

/**
 * Discover and cache the parent app id for the given native-app type.
 * Native app creation and a recreating restore need it: createchild is addressed
 * `/installedapp/createchild/<ns>/<appName>/parent/<parentId>`, and the
 * parent id is per-hub.
 *
 * Cache in atomicState.parentAppIds[<appType>] -- one network call per type per
 * fresh install. If the app type's built-in parent is not installed yet (e.g. RM
 * or Button Controllers was never enabled on this hub), bootstrap it using the built-in catalog class ID and the Apps UI installation
 * endpoint; throws a user-actionable error if bootstrap or install confirmation fails.
 */
private Integer _discoverParentAppId(String appType) {
    // atomicState read-modify-write: direct nested-map writes to state silently
    // fail on Hubitat because state serializes/deserializes the whole map on each
    // access. Always read the full map, mutate the local copy, then write back.
    def ids = atomicState.parentAppIds ?: [:]
    // Backward-compat shim: pre-rename code wrote parentAppIds.rm.
    // Migrate to the new key name on first read so cached values survive.
    // If both keys exist, prefer the newer one and drop the legacy entry.
    if (appType == "rule_machine" && ids.rm != null && ids.rule_machine == null) {
        ids.rule_machine = ids.rm
    }
    if (ids.rm != null && ids.rule_machine != null) {
        ids.remove("rm")
        atomicState.parentAppIds = ids
    }
    def cached = ids.get(appType)
    if (cached != null) {
        try { return cached.toString().toInteger() } catch (NumberFormatException e) {
            mcpLog("warn", "rm-native", "Invalid cached parentAppId for '${appType}' ('${cached}') -- rediscovering")
            ids.remove(appType)
            atomicState.parentAppIds = ids
        }
    }

    def reg = _appTypeRegistry()[appType]
    if (!reg) {
        throw new IllegalArgumentException("Unknown appType '${appType}'. Supported: ${_appTypeRegistry().keySet().join(', ')}")
    }
    def parentTypeName = reg.parentTypeName

    // Search /hub2/appsList for the (non-hidden) built-in parent node by type name.
    def findParentNode = {
        def responseText = hubInternalGet("/hub2/appsList")
        if (!responseText) {
            throw new IllegalArgumentException("Cannot discover '${parentTypeName}' parent: empty response from /hub2/appsList")
        }
        def parsed = new groovy.json.JsonSlurper().parseText(responseText)
        def found = null
        def recurse
        recurse = { node ->
            if (found != null) return
            def d = node?.data
            if (d?.type == parentTypeName && d?.hidden != true) { found = d; return }
            node?.children?.each { c -> recurse(c) }
        }
        (parsed?.apps ?: []).each { a -> recurse(a) }
        return found
    }

    def parentNode = findParentNode()
    def commitUnverified = false
    if (parentNode?.id == null) {
        // systemAppTypes identifies built-ins; its entries do not carry a namespace.
        def matches = _appTypeEnrichment().builtIn.findAll {
            it.name == parentTypeName
        }
        if (matches.size() != 1 || !(matches[0].id?.toString() ==~ /[1-9][0-9]*/)) {
            throw new IllegalArgumentException("Cannot bootstrap '${parentTypeName}': built-in catalog must contain one matching app type with a positive id (found ${matches.size()}).")
        }
        def body = hubInternalGet("/installedapp/sysAppByIdJson/${matches[0].id}")
        def installed = body ? new groovy.json.JsonSlurper().parseText(body) : null
        if (!(installed instanceof Map) || installed.success != true ||
                !(installed.appId?.toString() ==~ /[1-9][0-9]*/)) {
            throw new IllegalArgumentException("Cannot bootstrap '${parentTypeName}': built-in app installation did not return a successful app id.")
        }
        def newId = installed.appId.toString().toInteger()
        try {
            def commit = _commitUserAppInstall(newId, null)
            if (commit?.success == false) {
                throw new IllegalArgumentException("'${parentTypeName}' parent was created (id=${newId}) but its install commit did not take (app.installed reads false). Open it in Apps, press Done, and retry.")
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception ce) {
            commitUnverified = true
            mcpLog("warn", "rm-native", "Parent ${parentTypeName} install commit threw: ${ce.message}")
        }
        parentNode = [id: newId]
    }

    def id = parentNode.id.toString().toInteger()
    if (commitUnverified) {
        // Don't poison the permanent cache with an id whose install commit is
        // unconfirmed -- the next call re-discovers (cheap) and re-verifies.
        mcpLog("warn", "rm-native", "Parent ${parentTypeName} id ${id}: install commit unverified (commit call threw) -- id NOT cached; the next create re-discovers")
    } else {
        ids.put(appType, id)
        atomicState.parentAppIds = ids
    }
    mcpLog("info", "rm-native", "Discovered ${parentTypeName} parent app id: ${id} (appType=${appType})")
    return id
}

/**
 * Hit /installedapp/createchild/<ns>/<app>/parent/<pid> via a raw GET that
 * preserves the 302 Location header. Returns the new child app id as Integer.
 *
 * The UI's "Create New Rule" is a plain anchor — no CSRF, no prior page
 * fetch needed. Tested live on firmware 2.4.4.135 and 2.5.0.123.
 */
private Integer _rmCreateChildApp(Integer parentAppId, String namespace = "hubitat", String appName = "Rule-5.1") {
    def path = "/installedapp/createchild/${namespace}/${appName}/parent/${parentAppId}"
    def resp = hubInternalGetRaw(path)
    if (resp == null) {
        throw new IllegalArgumentException("createchild returned null response for ${path}")
    }
    def loc = resp.location
    if (!loc) {
        throw new IllegalArgumentException(
            "createchild response had no Location header (status=${resp.status}). Body: ${resp.data?.take(200)}")
    }
    // Expected shape: /installedapp/configure/<newId>  (may be absolute URL)
    def m = loc =~ /\/installedapp\/configure\/(\d+)/
    if (!m.find()) {
        throw new IllegalArgumentException("Could not extract new app id from Location: ${loc}")
    }
    def newId = m.group(1).toInteger()
    mcpLog("info", "rm-native", "Created ${namespace}:${appName} under parent ${parentAppId} → new app id ${newId}")
    return newId
}

/**
 * Click a button on an app's config page via /installedapp/btn. Used for
 * RM's page-transition buttons: updateRule, pausRule, runAction, editCond,
 * editAct, hasAll, etc.
 *
 * Body format captured live from the Hubitat web UI's hasAll click on
 * firmware 2.5.0.123 (network panel):
 *   id=<appId>
 *   name=<buttonName>
 *   settings[<buttonName>]=clicked       <-- key bracket-form (NOT bare `<buttonName>=clicked`)
 *   <buttonName>.type=button
 *   formAction=update                    <-- form-context: load-bearing for wizard-Done buttons
 *   version=<app version>                <-- ditto
 *   currentPage=<pageName>               <-- ditto
 *   pageBreadcrumbs=["mainPage", ...]    <-- navigation history
 *   stateAttribute=<value>               <-- only when caller passes one (e.g. moreCond, editCond)
 *
 * Earlier versions of this helper sent bare `<buttonName>=clicked`
 * without the `settings[]` wrapper AND omitted formAction/version/
 * currentPage/pageBreadcrumbs, which the hub's button handler accepted
 * with HTTP 200 but did NOT fully process for wizard-Done buttons —
 * manifested as the "first hasAll click leaves editor scaffold open"
 * bug that required a second click to commit. With the full form-
 * context body, a single hasAll click commits the trigger cleanly:
 * editor closes, no residual isCondTrig prompt, no phantom trigger.
 *
 * `pageName` is optional. When omitted, formAction/version/currentPage
 * are also omitted (the minimal POST works fine for top-level buttons
 * like updateRule, pausRule, stopRule that operate on the main page).
 * Pass pageName for sub-page wizard buttons (hasAll on selectTriggers,
 * actionDone on selectActions, etc.) so the form-context fields fire.
 */
// Non-private so test specs can override via script.metaClass — internal
// Groovy-script dispatch to private methods bypasses the per-instance
// metaClass override.
def _rmClickAppButton(Integer appId, String buttonName, String stateAttribute = null, String pageName = null, Map cache = null) {
    def body = [
        id: appId.toString(),
        name: buttonName,
        ("settings[${buttonName}]".toString()): "clicked",
        ("${buttonName}.type".toString()): "button"
    ]
    if (stateAttribute) body.stateAttribute = stateAttribute
    if (pageName) {
        body.formAction = "update"
        body.currentPage = pageName
        // The hub's own trail for this page when it rendered it recently; otherwise a single mainPage
        // ancestor, right for the pages this clicks on (hasAll on selectTriggers, actionDone on
        // selectActions are direct children of mainPage; deeper pages commit through
        // _rmSubmitSubPageDone).
        body.pageBreadcrumbs = _rmPageBreadcrumbs(appId, pageName, '["mainPage"]')
        // The hub uses `version` to detect concurrent edits. Fetch the
        // current value so we replay the exact one the UI would send.
        try {
            def cfg = _rmFetchConfigJson(appId, pageName, cache)
            def v = cfg?.app?.version
            if (v != null) body.version = v.toString()
        } catch (Exception verExc) {
            mcpLog("debug", "rm-native", "_rmClickAppButton: version fetch on ${pageName} failed for app ${appId} (${verExc.message}) -- sending POST without version field")
            // version fetch failure is recoverable — the button click
            // works without it for top-level buttons; for wizard-Done
            // buttons the hub may need a second click. Don't fail the
            // whole call here.
        }
    }
    def resp = hubInternalPostForm("/installedapp/btn", body)
    // A button click (hasAll / updateRule / doneST / cancelCapab / editCond ...) re-renders the
    // page and bumps app.version, so every cached page for this app is now stale.
    _rmCacheInvalidate(cache, appId)
    if (resp?.status != null && resp.status >= 400) {
        throw new IllegalArgumentException("Button click '${buttonName}' on app ${appId} failed: status=${resp.status}")
    }
    return resp
}


/**
 * Strip dynamic substrings from a configPage's serialized sections so the
 * render-shift hash compares only the structural content. RM 5.1 renders
 * "Last activity: <timestamp>", "fired N times", and ISO timestamps in
 * mainPage / selectTriggers paragraphs that change on every fetch
 * regardless of whether a write landed — without sanitization, those
 * dynamic values would cause renderShifted=true on EVERY write and the
 * silent-rejection detector would never fire (false negatives).
 *
 * Patterns stripped:
 *   - ISO 8601 / "yyyy-MM-dd HH:mm:ss[.SSS]" timestamps
 *   - "fired <N> time(s)" counters
 *   - "last activity:", "last run:", "last fired:" prefixes + their value
 *   - Bare epoch-ms numbers (13+ digits)
 */
private String _rmSanitizeRenderForHash(Object sections) {
    def raw = sections?.toString() ?: ""
    if (!raw) return ""
    return raw
        .replaceAll(/\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(\.\d{1,3})?/, "<TS>")
        .replaceAll(/fired\s+\d+\s+time/, "fired <N> time")
        .replaceAll(/(?i)last\s+(activity|run|fired)\s*:?\s*[^,\]]+/, "last \$1: <TS>")
        .replaceAll(/\b\d{13,}\b/, "<EPOCH>")
}

/**
 * Single-setting write to a sub-page that no-ops if the key isn't in the
 * current schema, so a wizard walk does not surface settingsSkipped warnings
 * for fields that have not appeared yet.
 *
 * Post-write verification: after the POST, the page is re-fetched and
 * the new schema is compared to the pre-write schema. The write counts as
 * "persisted" if EITHER (a) the schema's keys changed (wizard advanced —
 * e.g. cond=a unlocks rCapab_<N>, or `key` was consumed and removed), OR
 * (b) the field's serialized value reflects the new value (mainPage-style
 * persistent setting). Otherwise the write is treated as silently rejected
 * and routed to `skipped` instead of `applied` — RM 5.1 returns 200 for
 * many wizard-context writes that never land (e.g. cond=a on doActPage
 * without `currentPage`/`pageBreadcrumbs` in the body) and the optimistic
 * append-on-applied bookkeeping was hiding these failures.
 *
 * The `applied` accumulator collects every key that actually landed on
 * the page so the caller can include it in the response.
 */
// Non-private so test specs can override via script.metaClass — see
// _rmClickAppButton for the same rationale.
def _rmWriteSettingOnPage(Integer appId, String pageName, String key, Object value, List applied, String typeHintOverride = null, List skipped = null, Map cache = null) {
    def config = _rmFetchConfigJson(appId, pageName, cache)
    def schema = _rmCollectInputSchema(config?.configPage)
    if (!schema?.containsKey(key)) {
        // Field not in current schema. This is normal for incremental
        // wizards (writing tCapab1 unlocks tDev1 next), so it's not
        // necessarily a bug — but caller wants visibility. Surface the
        // skip via the `skipped` list when caller provided one.
        if (skipped != null) {
            skipped << [key: key, reason: "not_in_schema", value: value, available: schema?.keySet()?.toList()?.sort()]
        }
        return
    }
    def settingsMap = [(key): value]
    def schemaForBuild = schema
    if (typeHintOverride && schema?."${key}" != null) {
        // Allow caller to override the inferred type (rare; mostly for
        // raw-settings escape hatch where the schema's declared type is
        // wrong). Clone so we don't mutate the cached schema map.
        schemaForBuild = [:] + schema
        schemaForBuild.put(key, ([:] + schema.get(key)) << [type: typeHintOverride])
    }
    def beforeKeys = (schema.keySet() ?: []) as Set
    def beforeValueStr = schema?."${key}"?.value?.toString()
    // Full sections render-hash captures any rendered shift (paragraphs, input titles, descriptions, options sets). Wizard-consumed pickers reset their own field on advance, so before/after schema keys + field value can look identical even on success; the rendered configPage is always different.
    def beforeRenderHash = (config?.configPage?.sections?.toString() ?: "").hashCode()
    // For sub-page wizard writes (doActPage's `cond`, STPage's `cond`,
    // periodic sub-page writes) RM needs `formAction=update`,
    // `currentPage=<page>`, and `pageBreadcrumbs=["mainPage"]` in the
    // body — without those, transient wizard fields like `cond` are
    // silently rejected (verified live: writing cond=a on
    // doActPage without page context returned silentRejection=true,
    // schema unchanged; same write WITH page context committed).
    // Include the context whenever pageName is non-null and isn't the
    // default mainPage.
    def writeResp = null
    if (pageName && pageName != "mainPage") {
        def body = _rmBuildSettingsBody(appId, settingsMap, schemaForBuild)
        body.formAction = "update"
        body.currentPage = pageName
        body.pageBreadcrumbs = _rmPageBreadcrumbs(appId, pageName, '["mainPage"]')
        if (config?.app?.version != null) body.version = config.app.version.toString()
        writeResp = _rmPostSettings(appId, body, cache)
    } else {
        _rmUpdateAppSettings(appId, settingsMap, schemaForBuild, cache)
    }
    // Verify the write took. On the sub-page path the POST response IS the re-rendered page model
    // (consume it -- no verify-GET; appUI.js consumes the same body), and it has the same {app,
    // configPage, settings} shape a verify-GET would. The mainPage path goes through
    // _rmUpdateAppSettings (which may re-POST for sticky multiple-flags), so its post-state is read
    // fresh. The write above already invalidated the cache; consuming re-stores the post-write page.
    def afterCfg = _rmPagePostResponse(writeResp)
    def verifyFetchErr = null
    if (afterCfg != null) {
        _rmCacheStore(cache, appId, pageName, afterCfg)
    } else {
        try { afterCfg = _rmFetchConfigJson(appId, pageName, cache) }
        catch (Exception fetchExc) {
            verifyFetchErr = fetchExc.message
            mcpLog("warn", "rm-native", "_rmWriteSettingOnPage: post-write fetch on ${pageName} failed for app ${appId} key=${key} (${fetchExc.message}) -- write status is unverified")
        }
    }
    if (afterCfg == null) {
        // Verification fetch failed — we cannot confirm persistence. Surface
        // as a distinct skipped reason rather than falsely declaring applied
        // (the comparison-against-empty-schema would otherwise produce
        // schemaShifted=true, route to applied, hiding the unverified state).
        if (skipped != null) {
            skipped << [key: key, reason: "verification_fetch_failed", value: value, verifyError: verifyFetchErr]
        } else {
            applied << key  // legacy callers — preserve old optimistic behaviour
        }
        return
    }
    def afterSchema = _rmCollectInputSchema(afterCfg?.configPage)
    def afterKeys = (afterSchema?.keySet() ?: []) as Set
    def afterValueStr = afterSchema?."${key}"?.value?.toString()
    def afterRenderHash = _rmSanitizeRenderForHash(afterCfg?.configPage?.sections).hashCode()
    // Stringify list values deterministically so idempotent List writes
    // (already-set multi-enum re-applied) match cleanly via valueLanded.
    def newValueStr
    if (value instanceof List) {
        newValueStr = ((value as List).collect { it?.toString() }.findAll { it != null } as List).sort().join(",")
    } else {
        newValueStr = value?.toString()
    }
    def afterValueNorm = afterValueStr
    if (afterValueStr && value instanceof List && afterValueStr.contains(",")) {
        afterValueNorm = afterValueStr.split(",").collect { it.trim() }.findAll { it }.sort().join(",")
    }
    def schemaShifted = (beforeKeys != afterKeys) || (beforeValueStr != afterValueStr)
    def valueLanded = (newValueStr != null) && (afterValueNorm == newValueStr)
    // Wizard-consumed: many sub-page enum pickers reset their field on advance
    // (e.g. doActPage cond, STPage cond/oper). Before/after schema look
    // identical but RM's rendered paragraph text shifts to reflect the new
    // wizard state. The render hash catches that case.
    def renderShifted = (beforeRenderHash != afterRenderHash)
    // Wizard-consumed / submitOnChange field families (4th detection mechanism).
    //
    // WHY this case exists: certain RM 5.1 fields are consumed by the wizard
    // immediately on submitOnChange -- the wizard advances its internal state
    // and the field disappears from the configPage schema (it is no longer
    // rendered as a UI input), EVEN THOUGH the value persists correctly in
    // the app's settings map. The three schema-based mechanisms above all
    // check configPage (input descriptors), so they miss this pattern:
    //   schemaShifted: keys may be unchanged (wizard is at same step)
    //   valueLanded:   key absent from afterSchema -> afterValueStr is null
    //   renderShifted: paragraphs may not shift for this specific write
    //
    // WHICH field families this catches (verified live, zero-context
    // validation 2026-05-02):
    //   RelrDev_N  -- Custom Attribute condition's comparator (=, !=, etc.) on
    //                 the STPage wizard. Field disappears from schema after write
    //                 but persists in settings as a plain enum string.
    //   useLastDev.N -- runCommand's "use last device" checkbox on doActPage.
    //                   Disappears from the schema after write but persists in
    //                   settings as "true"/"false".
    //   time1      -- Certain Time trigger's time/mode label on selectTriggers.
    //                 Disappears from the schema after the wizard advances past
    //                 it, but persists in settings.
    //   Any other submitOnChange-but-not-re-rendered field in RM 5.1.
    //
    // HOW it works: the /installedapp/configure/json response includes BOTH
    // configPage (current rendered inputs) AND settings (all persisted app
    // settings). When a field disappears from configPage but the value is in
    // settings, the write succeeded -- route to applied, not skipped.
    //
    // The comparison uses the same string-normalization as valueLanded (above)
    // so List values compare correctly against comma-joined settings strings.
    def settingsValue = afterCfg?.settings?."${key}"
    // Normalize the settings value to a comparable string using the same
    // strategy as valueLanded above. Settings entries can be:
    //   - a String (simple scalar, e.g. "=" for RelrDev_N)
    //   - a comma-joined String (e.g. "3,5" for multi-select written as CSV)
    //   - a List (e.g. ["3","5"] when Hubitat stores multi-select as a JSON array)
    // Flatten List entries to a sorted comma-joined string so they compare
    // cleanly against newValueStr (which is also sorted-comma-joined for Lists).
    def settingsValueNorm
    if (settingsValue instanceof List) {
        settingsValueNorm = ((settingsValue as List).collect { it?.toString() }.findAll { it != null } as List).sort().join(",")
    } else if (settingsValue != null) {
        def settingsValueStr = settingsValue.toString()
        if (value instanceof List && settingsValueStr.contains(",")) {
            settingsValueNorm = settingsValueStr.split(",").collect { it.trim() }.findAll { it }.sort().join(",")
        } else {
            settingsValueNorm = settingsValueStr
        }
    }
    def settingsLanded = (newValueStr != null) && (settingsValueNorm != null) && (settingsValueNorm == newValueStr)
    if (schemaShifted || valueLanded || renderShifted || settingsLanded) {
        applied << key
    } else if (skipped != null) {
        skipped << [key: key, reason: "silent_rejection", value: value, schemaUnchanged: true, available: afterKeys.toList().sort()]
    } else {
        applied << key  // legacy callers without a skipped list -- preserve old optimistic behavior
    }
}

/**
 * Fetch /installedapp/configure/json/<appId>[/<pageName>] and parse.
 * Returns the raw map (app, configPage, settings, childApps, ...).
 * Callers (hub_get_app_config, hub_set_rule) use this to discover the input
 * schema (names + types + multiple flags) before issuing a write.
 */
private Map _rmFetchConfigJson(Integer appId, String pageName = null, Map cache = null) {
    // Request-scoped page-schema cache (threaded by the RM condition builders; null for every
    // other caller -> unchanged behaviour). Keyed strictly on (appId, pageName); only a real
    // page is cached -- a root read (pageName == null) carries the volatile app.version token
    // and MUST stay live. A HIT returns exactly what a live fetch would, because every
    // wizard-page WRITE clears the app's pages (see _rmCacheInvalidate / _rmCacheStore), so a
    // cached page is provably current.
    if (cache != null && pageName != null && cache.get(appId) instanceof Map && cache.get(appId).containsKey(pageName)) {
        return cache.get(appId).get(pageName)
    }
    def path = "/installedapp/configure/json/${appId}"
    if (pageName) path += "/${pageName}"
    def responseText = hubInternalGet(path)
    if (!responseText) {
        throw new IllegalArgumentException("Empty response from ${path} -- app ${appId} may not exist")
    }
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception pe) {
        throw new IllegalArgumentException("Failed to parse ${path} response: ${pe.message}", pe)
    }
    if (!(parsed instanceof Map) || !parsed.app) {
        throw new IllegalArgumentException("Unexpected response shape from ${path}: missing app object")
    }
    if (cache != null && pageName != null) {
        if (!(cache.get(appId) instanceof Map)) cache.put(appId, [:])
        cache.get(appId).put(pageName, parsed)
    }
    return parsed
}

// Drop ALL cached pages for an app. Every wizard-page WRITE (any POST to
// /installedapp/update/json or /installedapp/btn) calls this: cross-page render coupling
// means one page's write can change how sibling pages render, AND the app.version token
// shifts, so per-page invalidation would be unsafe. No-op when cache is null.
private void _rmCacheInvalidate(Map cache, Integer appId) {
    if (cache != null) cache.put(appId, [:])
}

// Invalidate the app, then store a freshly-rendered page model -- used after a write whose
// POST response IS the re-rendered page (the hub returns the configPage inline, exactly as
// the browser consumes it; see _rmPagePostResponse), so the next read is a HIT with no
// verify-GET. pageModel must be a parsed {app, configPage, ...} Map; if null/invalid the
// app is just invalidated (next read re-fetches live).
private void _rmCacheStore(Map cache, Integer appId, String pageName, Map pageModel) {
    if (cache == null) return
    cache.put(appId, [:])
    if (pageName != null && pageModel != null && pageModel.configPage != null) cache.get(appId).put(pageName, pageModel)
}

// Parse the page model the hub returns INLINE from an /installedapp/update/json POST. The
// classic dynamicPage submit returns the re-rendered {app, configPage, settings, ...} in the
// POST response body (appUI.js jsonSubmit consumes data.configPage directly, with NO
// follow-up GET). hubInternalPostForm returns a struct {status, data:<body text>}. Returns
// the parsed Map, or null when the body is empty / non-JSON / lacks app+configPage -- callers
// fall back to a verify-fetch then (defensive: worst case == today's separate-GET behaviour).
private Map _rmPagePostResponse(postResp) {
    try {
        def data = (postResp instanceof Map) ? postResp.data : postResp
        if (!data) return null
        def parsed = (data instanceof String) ? new groovy.json.JsonSlurper().parseText(data) : data
        if (parsed instanceof Map && parsed.app && parsed.configPage) return parsed
    } catch (Exception ignore) { }
    return null
}

/**
 * Fetch /installedapp/statusJson/<appId> — returns runtime state including
 * appSettings[] with marshal flags, eventSubscriptions[], scheduledJobs[],
 * appState[]. This is the ground-truth post-write verification surface.
 * A gone app reads as [:]: the hub answers it with a 404 ("This app could not be found").
 */
private Map _rmFetchStatusJson(Integer appId) {
    def responseText
    try { responseText = hubInternalGet("/installedapp/statusJson/${appId}") }
    catch (Exception e) {
        if (_httpStatusOf(e) == 404) return [:]
        throw e
    }
    if (!responseText) {
        throw new IllegalArgumentException("Empty response from /installedapp/statusJson/${appId}")
    }
    def parsed = new groovy.json.JsonSlurper().parseText(responseText)
    if (!(parsed instanceof Map)) {
        throw new IllegalArgumentException("Unexpected statusJson shape for app ${appId}")
    }
    return parsed
}

// Reads the hub until read answers true, at most `reads` times, 250 ms apart. Returns the last answer.
private _awaitHubState(int reads, Closure read) {
    def seen = read.call()
    for (int i = 1; i < reads && !seen; i++) {
        pauseExecution(250)
        seen = read.call()
    }
    return seen
}

// An app's stored flag: Hubitat keeps a Boolean, but a new Rule Machine rule stores 'true'/'false' text.
// Anything else is not a flag and reads null.
Boolean _appStateFlag(Object value) {
    if (value instanceof Boolean) return value
    if (value == "true") return true
    if (value == "false") return false
    return null
}

/**
 * One read of an app's App Status page (/installedapp/statusJson/<id>): appState as [{name, value}],
 * eventSubscriptions and scheduledJobs, an absent section reading as an empty list (appStateMissing marks an
 * absent appState: a gone app reads as {}, which must not read as a rule with no flags). appSettings carries each
 * setting as {name, type, value}, reading empty with appSettingsMalformed set when the page's list is absent or not a list, and
 * installedApp the app's label, red-X flag and type; the page's own installedApp also holds the app type's OAuth
 * secret, so nothing else of it is kept. With Hide
 * passwords and credentials on, an appState value whose name looks like a credential reads as the
 * same marker includeSettings uses; state nests (a rule's allLocalVars map), so map keys are tested
 * the same way at every level. A credential-named URL query value or a URL's user:password@ password inside any
 * appState string reads the marker too (_ruleSecretsMasked). Access tokens (an accessToken row, the clientTokens
 * map) are masked whenever tool results mask them. Every row whose value any of these changed carries redacted: true.
 * Throws when the page cannot be read.
 */
// fetched: a status page this request already read (_rmFetchStatusJson), so it is not read twice.
Map _appStatusRead(Integer appId, Object fetched = null) {
    def status = fetched ?: _rmFetchStatusJson(appId)
    def rawState = status.appState
    List appState
    if (rawState == null) appState = []
    else if (rawState instanceof List) appState = rawState
    else if (rawState instanceof Map) appState = rawState.collect { k, v -> [name: k?.toString(), value: v] }
    else throw new IllegalStateException("App ${appId}'s status page returned appState in an unexpected shape")
    def sections = [eventSubscriptions: status.eventSubscriptions, scheduledJobs: status.scheduledJobs]
    sections.each { key, value ->
        if (value != null && !(value instanceof List)) throw new IllegalStateException("App ${appId}'s status page returned ${key} in an unexpected shape")
    }
    // Only rule health reads the settings (the conditions in use, lock codes and useST), so a malformed list reads empty and is flagged
    // rather than failing the read.
    // An absent list is flagged too: it is settings that went unread, not an app with none ([]).
    boolean settingsMalformed = !(status.appSettings instanceof List)
    sections.appSettings = settingsMalformed ? null : status.appSettings
    boolean maskTokens = _redactsAccessTokens()
    Map lock = _ruleLockParams((sections.appSettings ?: []).findAll { it instanceof Map }.collectEntries { [(it.name?.toString()): it.value] })
    boolean rm = _rmIsRuleAppType(status.installedApp?.appType?.namespace, status.installedApp?.appType?.name)
    [appStateMissing: rawState == null, appSettingsMalformed: settingsMalformed, appState: appState.findAll { it instanceof Map }.collect { row ->
        String key = row.name?.toString()
        def value = _appStateMasked(key, row.value)
        // A state row is {name, value}, so the central token pass, which keys on the map key, never sees the
        // row's name; run it on the row as the {name: value} entry it stands for.
        if (maskTokens) value = _redactAccessTokens([(key): value]).get(key)
        // A URL in any string keeps its secret query value or password hidden, and an action's text its lock code, as in
        // rule settings. redacted marks any row that now carries a marker, whichever pass put it there, so it is not
        // written back.
        def masked = _ruleSecretsMasked(value, lock)
        masked == row.value ? [name: row.name, value: masked] : [name: row.name, value: masked, redacted: true]
     }] + _appStatusLists(sections.eventSubscriptions, sections.scheduledJobs) + [
     appSettings: (sections.appSettings ?: []).findAll { it instanceof Map }.collect { row ->
        // Masked by its type too, so a password-typed setting is masked whatever its name.
        [name: row.name?.toString(), type: row.type?.toString(), value: _appStateMasked(row.name?.toString(), row.value, row.type?.toString(), null, rm)]
     },
     installedApp: [label: status.installedApp?.label?.toString(), disabled: status.installedApp?.disabled,
                    typeName: status.installedApp?.appType?.name?.toString(), namespace: status.installedApp?.appType?.namespace?.toString()]]
}

// A value under a credential-shaped name is masked whole, a map or list too. A nested key is judged on its own and
// after its parent's name, so a bare code under lockCodes is masked; a {name, value} row is judged by its name.
// ruleMachine: value is a rule's setting; never passed for state, which holds the rule's local variables.
private Object _appStateMasked(String name, Object value, String type = null, String parent = null, boolean ruleMachine = false) {
    boolean secret = _appConfigMasksSetting(name, type, value, ruleMachine) || (parent != null && _appConfigMasksSetting("${parent} ${name}".toString(), type, value))
    if (secret) return _appConfigRedactedMarker()
    String row = value instanceof Map && value.name instanceof CharSequence && value.containsKey('value') ? value.name.toString() : null
    if (value instanceof Map) return value.collectEntries { k, v -> [(k): k == 'value' && row != null ? _appStateMasked(row, v) : _appStateMasked(k?.toString(), v, null, name)] }
    if (value instanceof List) return value.collect { item -> _appStateMasked(name, item, null, parent, ruleMachine) }
    value
}

// The App Status lists as a read returns them: map data is masked by key name like appState, and a credential-named URL query
// value or a URL's user:password@ password in string data (a hub stores subscriptionData as a string, such as "3")
// is masked as in rule settings.
private Map _appStatusLists(Object subscriptions, Object jobs) {
    Map lists = _ruleSecretsMasked([eventSubscriptions: _appStateMasked('eventSubscriptions', subscriptions ?: []), scheduledJobs: _appStateMasked('scheduledJobs', jobs ?: [])], [names: [], codes: []])
    _redactsAccessTokens() ? _redactAccessTokens(lists) : lists
}

// Rule Machine keeps an HTTP action's URL, query string included, and a Run Custom Action's parameters as plain
// settings, and repeats them in its page text. A lock-code command (setCode) carries the PIN among its parameters
// (cpVal<n>.<action>, found by the action's cCmd.<action>), so all of them are masked by name, and one of four digits
// or more, a PIN, is masked in page text and labels too. A lock or keypad action keeps its PIN when its command is
// changed, so a parameter of four digits or more is masked on any of them. commands: the command of each such action,
// whose printed parameters can hold a PIN the settings no longer do. actions: their ids. settings: the app's setting name -> value.
private Map _ruleLockParams(Map settings) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Closure actions = { String field, String value -> settings.findAll { k, v -> k.toString() ==~ "${field}\\.\\d+" && v?.toString() == value }.collect { k, v -> k.toString().substring(field.size() + 1) } }
        List codeActions = actions.call('cCmd', 'setCode')
        List lockActions = actions.call('myCapab', 'Lock') + actions.call('myCapab', 'SecurityKeypad')
        List names = settings.findAll { k, v ->
            String action = k.toString() ==~ /cpVal\d+\.\d+/ ? k.toString().replaceFirst(/.*\./, '') : null
            action && (action in codeActions || (action in lockActions && v?.toString() ==~ /\d{4,}/))
        }.collect { k, v -> k.toString() }
        [names: names, actions: codeActions + lockActions, codes: names.collect { settings.get(it)?.toString() }.findAll { it ==~ /\d{4,}/ },
         commands: (codeActions + lockActions).collect { (settings.get('cCmd.' + it) ?: 'setCode').toString() }.unique()]
    }.call(null)
}

// lock, plus plainParameters when the action open in page's editor is not a lock action, so its Parameters line holds no
// PIN. Its id comes from its command field, and its Editing line must not still print a command that can hold one.
private Map _ruleLockOnPage(Map lock, Object page) {
    if (!lock.commands) return lock
    return { wrapped ->
        String text = page.toString()
        def field = text =~ /\bcCmd\.(\d+)/
        def editing = text =~ /Editing: (\w+)\(/
        boolean plain = field.find() && editing.find() && !(field.group(1) in lock.actions) && !editing.group(1).contains('Code') && !(editing.group(1) in lock.commands)
        plain ? lock + [plainParameters: true] : lock
    }.call(null)
}

// With Hide passwords and credentials on, masks a URL query, matrix (;) or fragment (#) parameter whose name looks like
// a credential by the test settings use (_appConfigSecretName; an access token, spelled access_token or accessToken,
// follows Hide access tokens instead), the password in a URL's user:password@ part, the lock-code parameters lock
// (_ruleLockParams) names and a PIN in a setCode(...) text, at any depth; other free-text parameters are not
// recognised. A {name, value} row is judged by its name. lock.texts, when given, maps values the response masked
// elsewhere (under either setting) to their marker, replaced in text wherever they appear (a short one as a whole
// word only). lock.plainParameters (_ruleLockOnPage) leaves the Parameters line as it reads. lock.textsOnly applies
// lock.texts alone, under either setting, and skips the URL and lock-code passes: its caller masks only the values it
// dropped elsewhere, which the Hide setting does not govern.
private Object _ruleSecretsMasked(Object value, Map lock) {
    boolean credentials = _redactsCredentials() && lock.textsOnly != true
    if (!credentials && !lock.texts) return value
    String marker = _appConfigRedactedMarker()
    String tokenMarker = _accessTokenRedactedMarker()
    // Longest first, so a short secret inside a longer one (1234 in hunter1234) cannot leave the rest in clear.
    List texts = (lock.texts ?: [:]).entrySet().sort { -it.key.toString().length() }
    Closure walk
    walk = { node, String key ->
        if (credentials && node != null && key in lock.names) return marker
        String row = node instanceof Map && node.name instanceof CharSequence && node.containsKey('value') ? node.name.toString() : null
        if (node instanceof Map) return node.collectEntries { k, v -> [(k): walk.call(v, k == 'value' && row != null ? row : k?.toString())] }
        if (node instanceof List) return node.collect { walk.call(it, key) }
        if (!(node instanceof CharSequence)) return node
        // A parameter is secret only by the credential-name test settings use, so key=, sig= or auth= read as stored.
        // A query (?, &), matrix (;) or fragment (#) parameter is judged; ';' also ends an HTML-escaped &amp;, so the name
        // after it is read whole. A secret value is masked up to the next '&', '#', whitespace, quote, '<' or '>', so '?'
        // and ';' inside it stay masked (psw=ab?cd, psw=ab;cd); any other value ends at the next '?' or ';', so a nested
        // URL's own query (?next=http://h/?apikey=X) is judged parameter by parameter in the same single pass, at any
        // depth and in linear time.
        String text = node.toString()
        // A URL's own password (scheme://user:password@host), run to the authority's last '@' so p@ss is masked whole; a
        // raw '/' in it cannot be told from the path, so that one stays. It runs before the parameter scan, which would otherwise end a
        // password holding ';token=' at its '@' and leave its start visible. The user name stays, and an email address has
        // no '://'. The scheme is capped at 32 characters, so each letter of a long word is tried over at most 32 characters.
        // It writes a placeholder with no space or stop character, swapped for the marker after the parameter scan, so a
        // secret parameter whose value holds such a URL (token=x://u:pw@h/rest) is still masked whole.
        String held = '\u0001'
        if (credentials) text = text.replaceAll(/([A-Za-z][\w+.\-]{0,31}:\/\/[^\s:\/@?#"'<>]*:)[^\s\/?#"'<>]+(?=@)/) { all, pre -> "${pre}${held}".toString() }
        if (credentials) {
            def pair = text =~ /([?&;#])([^=&;\s"'<>#?]+)=([^&;\s"'<>#?]*)/
            def stop = text =~ /[&\s"'<>#]/
            StringBuilder out = new StringBuilder()
            int pos = 0
            while (pos < text.length() && pair.find(pos)) {
                String name = pair.group(2)
                // An access token is left to the result's token pass, which follows Hide access tokens (_appConfigSecretName
                // returns false for it).
                boolean secret = _appConfigSecretName(name)
                int from = pair.start(3)
                // A value that is a whole marker is already masked and skipped before the stop scan, so a long run of them
                // stays linear; a value that only starts with one (***redactedSECRET) is masked like any other.
                // Both markers have their space after the 11-character '***redacted'.
                String already = secret ? [marker, tokenMarker].find { m -> text.startsWith(m, from) && (from + m.length() == text.length() || "&\t\n\r \"'<>#".indexOf((int) text.charAt(from + m.length())) >= 0) } : null
                int end = !secret ? pair.end() : already ? from + already.length() : text.length()
                // The marker's own space does not end a value: a run past a marker inside it (***redacted (password)***SECRET)
                // is masked to the next real stop.
                int at = from
                while (secret && !already && stop.find(at)) {
                    int st = stop.start()
                    String inner = st - 11 >= from ? [marker, tokenMarker].find { m -> text.startsWith(m, st - 11) } : null
                    if (inner == null) { end = st; break }
                    at = st - 11 + inner.length()
                }
                if (secret && !already && end > from) out.append(text.substring(pos, from)).append(marker)
                else { if (!secret) end = pair.end(); out.append(text.substring(pos, end)) }
                pos = end
            }
            text = out.append(text.substring(pos)).toString().replace(held, marker)
        }
        // A setCode(...) text can print a PIN the settings no longer hold, so any number of four or more digits in it is
        // masked. In a rule with a lock action so is one in that action's command, in any command named for a code (the
        // text keeps the old command until the action is saved) and in the editor's Parameters line, unless
        // _ruleLockOnPage found another action open. Before the codes below, whose marker holds a ')'. A command name is
        // tried once, from its first letter, so a long word stays linear.
        String printed = lock.commands ? '(?:(?<!\\w)(?=\\w*Code)\\w++\\(' + (lock.plainParameters ? '' : '|Parameters:') + lock.commands.collect { '|\\b' + java.util.regex.Pattern.quote(it) + '\\(' }.join('') + ')[^)]*' : 'setCode\\([^)]*'
        if (credentials) text = text.replaceAll(printed) { it.replaceAll(/(?<![\w.])\d{4,}(?![\w.])/, marker) }
        // In page text, where a PIN sits among other words, and as a whole label (Rule Machine's Edit parameter list).
        if (credentials && (key == 'label' || text =~ /\s/)) lock.codes.each { code -> text = text.replaceAll('(?<![\\w.])' + java.util.regex.Pattern.quote(code) + '(?![\\w.])', marker) }
        // Values masked elsewhere in the same response, which a page can print run together with other text. One under
        // four characters is matched only as a whole word, so ordinary words around it are not rewritten.
        texts.each { entry -> String k = entry.key.toString(); text = k.size() < 4 ? text.replaceAll('(?<!\\w)' + java.util.regex.Pattern.quote(k) + '(?!\\w)', java.util.regex.Matcher.quoteReplacement(entry.value.toString())) : text.replace(k, entry.value.toString()) }
        text
    }
    walk.call(value, null)
}

// An app's lifecycle flags (paused, stopped, private) from its App Status page in _appStatusRead's shape, for a read
// that needs nothing else: the rest of its state is neither copied nor masked.
Map _appStatusFlagsRead(Integer appId) {
    def raw = _rmFetchStatusJson(appId).appState
    if (raw != null && !(raw instanceof Map) && !(raw instanceof List)) throw new IllegalStateException("App ${appId}'s status page returned appState in an unexpected shape")
    List rows = raw instanceof Map ? raw.collect { k, v -> [name: k?.toString(), value: v] } : (raw ?: []).findAll { it instanceof Map }
    [appStateMissing: raw == null, appState: rows.findAll { it.name?.toString() in ['paused', 'stopped', 'private'] }]
}

// A flag from _appStatusRead's appState: [present, value], value null when the entry is not a flag;
// missing when the page carried no appState at all, so absence proves nothing.
private Map _appStatusFlag(Map status, String name) {
    if (status?.appStateMissing == true) return [present: false, value: null, missing: true]
    def entry = (status?.appState ?: []).find { it?.name?.toString() == name }
    [present: entry != null, value: entry == null ? null : _appStateFlag(entry.value)]
}

// A rule's paused or stopped flag from its App Status page. A rule that was never paused or stopped has
// no entry and reads false; an entry that is not a flag throws, so no toggle is clicked on a state that
// cannot be read.
private boolean _rmRuntimeFlag(Integer ruleId, String name) {
    Map flag = _appStatusFlag(_appStatusFlagsRead(ruleId), name)
    if (flag.missing) throw new IllegalStateException("its status page carried no appState")
    if (flag.present && flag.value == null) throw new IllegalStateException("its ${name} state is neither true nor false")
    return flag.value == true
}

// Drive the stopRule button, the hub UI's Stop/Start toggle. It is read first and left alone when
// the rule is already in the target state, since a click would toggle it the wrong way.
Map _rmToggleStopped(Integer ruleId, String action) {
    return _rmToggleButton(ruleId, action, "stopped", "stopRule", action == "stop",
        action == "stop" ? "stopRule button -> state.stopped=true" : "stopRule button -> state.stopped=false (initialize)")
}

// Pause and resume share one toggle, the rule's pausRule button.
Map _rmTogglePaused(Integer ruleId, String action) {
    return _rmToggleButton(ruleId, action, "paused", "pausRule", action == "pause",
        action == "pause" ? "pausRule button -> state.paused=true" : "pausRule button -> state.paused=false")
}

// Tri-state disabled status for restore and the disabled-app guard: null means unverified.
Boolean _rmIsAppDisabled(Integer appId) {
    String why
    // Two attempts, since each caller decides what null means: the edit guard proceeds (a blip must
    // not block edits on a healthy hub, though RM then no-ops a write to a disabled rule), and a
    // restore retry refuses. One cheap retry closes the transient-blip window.
    for (int attempt = 0; attempt < 2; attempt++) {
        if (attempt > 0) { try { pauseExecution(250) } catch (Exception ignore) { } }
        why = null
        try {
            def txt = hubInternalGet("/installedapp/json/${appId}")
            if (!txt) {
                why = "empty /installedapp/json body"
            } else {
                def parsed = new groovy.json.JsonSlurper().parseText(txt)
                if (parsed instanceof Map && parsed.containsKey("disabled")) return parsed.disabled == true
                why = "/installedapp/json carried no 'disabled' key"
            }
        } catch (Exception e) {
            why = "read failed (${e.message})"
        }
    }
    mcpLog("warn", "rm-native", "_rmIsAppDisabled(${appId}): ${why} on two attempts -- disabled state UNKNOWN")
    return null
}

Map _rmReadRuleState(Integer appId) {
    try {
        def text = hubInternalGet("/app/ruleBuilderJson/${appId}")
        def parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null
        if (!(parsed instanceof Map)) mcpLog("warn", "rm-native", "the state of app ${appId} read as ${text ? 'non-JSON' : 'empty'}")
        return (parsed instanceof Map) ? (parsed as Map) : null
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "reading the state of app ${appId} failed: ${e.message}")
        return null
    }
}

/**
 * Read a rule's compiled state from its builder-JSON endpoint — the
 * health source across every rule engine (issue #254 + the VRB follow-up).
 * Returns a normalized map or null when appId is not a recognized rule shape:
 *
 *   - classic Rule Machine -> [ruleFormat:"rm", broken:<the stored flag, null when absent or not a flag>, paused, actionList, state]
 *     from GET /app/ruleBuilderJson (the real `broken` boolean and the whole app state).
 *   - graph Visual Rule (VRB 2.0) -> [ruleFormat:"vrb-graph", broken:<validationErrors
 *     non-empty>, validationErrors, paused, label] from GET /app/ruleBuilder20Json. VRB rules ARE
 *     rules — their validationErrors are the engine-native equivalent of RM's broken.
 *
 * paused is the compiled Boolean or null; a Visual Rule's label is its own name.
 *
 * SHAPE-CHECK, never status-check: /app/ruleBuilderJson serializes the raw state of
 * ANY installed app and answers HTTP 200 regardless (a nonexistent id returns {}, a
 * non-rule app returns its own state map), and /app/ruleBuilder20Json answers
 * {success:false} for any id that is not an enabled 2.0 rule. Read ruleBuilderJson first so the common RM
 * case is a single GET; only fall through to the graph endpoint when the shape is
 * unrecognized. (Endpoint inventory: resources/hub2-source/README.md.)
 */
private Map _ruleCompiledState(Integer appId) {
    // readError captures a THROWN read (auth 401/403, hub-down 5xx, timeout) so the caller can
    // distinguish "this read failed" from "this is a clean non-rule shape", so a 403 or a hub-down
    // read is not reported as a nonexistent or non-rule app.
    def text
    def readError = null
    try { text = hubInternalGet("/app/ruleBuilderJson/${appId}") } catch (Exception e) { text = null; readError = e.message }
    if (text) {
        def parsed = null
        // A non-JSON 200 (a login/redirect page, a proxy error body) is itself a read failure, not
        // a clean "not a rule".
        try { parsed = new groovy.json.JsonSlurper().parseText(text) }
        catch (Exception e) { parsed = null; if (readError == null) readError = "ruleBuilderJson response was not JSON: ${e.message}" }
        if (parsed instanceof Map && !parsed.isEmpty()) {
            // Rule Machine state is known by its broken flag or by its trigger and condition maps, so a
            // state with the maps and no broken flag is still a rule whose broken reads null.
            boolean rmMaps = parsed.capabstrue instanceof Map && parsed.capabsfalse instanceof Map
            if (parsed.containsKey("broken") || rmMaps) {
                // Native RM treats a never-written pause flag as false. Keep malformed
                // flags and unrelated broken-only maps unknown rather than guessing.
                Boolean nativePaused = _appStateFlag(parsed.paused)
                if (nativePaused == null && !parsed.containsKey("paused") && rmMaps) nativePaused = false
                // actionList is RM's own display order (appSettings key order is arbitrary); state is the
                // whole app state, so health reads its runtime flags and structure from this one fetch.
                return [ruleFormat: "rm", broken: _appStateFlag(parsed.broken), validationErrors: [],
                        paused: nativePaused,
                        actionList: (parsed.actionList instanceof List ? parsed.actionList : null),
                        state: parsed, endpoint: "ruleBuilderJson"]
            }
        }
    }
    // Not a classic RM shape — try the graph Visual Rule endpoint, whose
    // validationErrors are that engine's health signal. Read it directly (rather than via
    // _vrbFetchGraph, which maps a non-JSON 200 to null without distinguishing it) so a bad-200
    // login/proxy body on THIS GET is also captured as readError, not swallowed as a clean
    // negative. {success:false} is the genuine "not a graph rule" answer and stays a clean null.
    def graphText
    try { graphText = hubInternalGet("/app/ruleBuilder20Json/${appId}") } catch (Exception e) { graphText = null; if (readError == null) readError = e.message }
    if (graphText) {
        def gp = null
        try { gp = new groovy.json.JsonSlurper().parseText(graphText) }
        catch (Exception e) { gp = null; if (readError == null) readError = "ruleBuilder20Json response was not JSON: ${e.message}" }
        if (gp instanceof Map && gp.success != false) {
            def ve = (gp.validationErrors ?: []).collect { it?.toString() }
            return [ruleFormat: "vrb-graph", broken: !ve.isEmpty(), validationErrors: ve, endpoint: "ruleBuilder20Json",
                    paused: gp.rulePaused instanceof Boolean ? gp.rulePaused : null,
                    label: gp.name?.toString()]
        }
    }
    // No recognized rule shape. Distinguish a clean negative (null) from a read failure so the
    // caller doesn't assert non-existence over a transient/auth error.
    return readError != null ? [ruleFormat: null, readError: readError] : null
}

/**
 * Walk a sequence of [idx, actType, actSubType] entries (in numerical
 * order) tracking IF / Repeat block depth via a stack. Returns the list
 * of structural issue strings (empty list = balanced).
 *
 * A deletion pre-flight builds a projected sequence
 * (current minus the removal) and compares projected against current with
 * a `projected - current` set diff. Any
 * NEW issue not present in current means the mutation introduces damage
 * and is refused. (Size-only comparison would allow damage-shuffling on
 * already-broken rules — e.g. adding an END-IF to a rule with an open
 * Repeat keeps the issue count flat but swaps "Repeat never closed" for
 * "END-IF closes a Repeat block — mismatched closer".)
 *
 * getEndRepeat (END-REP) closes a Repeat / Repeat-While block. getStopRepeat
 * ("Stop Repeating Actions") is a leaf that may sit anywhere, so the walk
 * must not treat it as a closer.
 *
 * Partial-commit handling: an entry with `actType` set but `actSubType`
 * null -- or one carrying an explicit `partial: true` -- is REPORTED as a
 * partial-commit issue and then skipped as an opaque block boundary. It is
 * not walked into and not silently treated as a leaf: the actType-only
 * halfway state the add-action false-fail race leaves behind is exactly
 * what a caller needs told, since walking past it would mask a real
 * imbalance and treating it as a leaf would invent one.
 *
 * Groovy's List.pop() removes from the FRONT of a List; the walker uses
 * `<<` for append and `removeAt(size-1)` for tail-pop to preserve the
 * conventional stack semantics.
 */
private List _rmStructuralIssuesFromSequence(List<Map> sequence) {
    def issues = []
    def stack = []
    sequence.each { entry ->
        def idx = entry?.idx
        def aType = entry?.actType?.toString()
        def sType = entry?.actSubType?.toString()
        if (entry?.partial == true || (aType in ["condActs", "repeatActs"] && (sType == null || sType == ""))) {
            issues << ("action ${idx} is in a partial-commit state (actType set, actSubType missing) — likely from an interrupted wizard write where the actType landed but the actSubType did not. The walker treats this as an opaque block boundary; restore from a recent backup or inspect and finish the native editor via hub_set_rule(operation='form').".toString())
            return
        }
        if (aType == "condActs") {
            if (sType == "getIfThen") {
                stack << [kind: "if", openIdx: idx]
            } else if (sType == "getElseIf" || sType == "getElse") {
                if (stack.isEmpty() || stack[-1].kind != "if") {
                    issues << ("action ${idx} (${sType == 'getElse' ? 'ELSE' : 'ELSE-IF'}) is outside any IF block — orphaned branch keyword".toString())
                }
            } else if (sType == "getEndIf") {
                if (stack.isEmpty()) {
                    issues << ("action ${idx} (END-IF) has no matching IF — orphaned closer (too many END-IFs)".toString())
                } else if (stack[-1].kind != "if") {
                    def open = stack[-1]
                    issues << ("action ${idx} (END-IF) closes a Repeat block opened at action ${open.openIdx} — mismatched block closer".toString())
                    stack.removeAt(stack.size() - 1)
                } else {
                    stack.removeAt(stack.size() - 1)
                }
            }
        } else if (aType == "repeatActs") {
            if (sType in ["getRepeat", "getWhile", "getUntil", "getRepeatWhile"]) {
                stack << [kind: "repeat", openIdx: idx]
            } else if (sType == "getEndRepeat") {
                if (stack.isEmpty()) {
                    issues << ("action ${idx} (END-REP) has no matching Repeat — orphaned closer".toString())
                } else if (stack[-1].kind != "repeat") {
                    def open = stack[-1]
                    issues << ("action ${idx} (END-REP) closes an IF block opened at action ${open.openIdx} — mismatched block closer".toString())
                    stack.removeAt(stack.size() - 1)
                } else {
                    stack.removeAt(stack.size() - 1)
                }
            }
        }
    }
    stack.each { open ->
        def label = open.kind == "if" ? "IF" : "Repeat"
        def closer = open.kind == "if" ? "END-IF" : "END-REP"
        issues << ("action ${open.openIdx} (${label}) opened a block that was never closed — rule is missing an ${closer}".toString())
    }
    issues
}

/**
 * Map a structural actSubType to the actType RM stores alongside it, or null for a leaf subtype.
 * RM 5.1's UI persists actType.<N> only on rows whose editor asked for a capability, so a
 * UI-built ELSE / ELSE-IF / END-IF / END-REP row carries actSubType.<N> ALONE (our own wizard
 * writer always writes both).
 */
private String _rmActTypeForStructuralSubType(String subType) {
    switch (subType) {
        case "getIfThen":
        case "getElseIf":
        case "getElse":
        case "getEndIf":
            return "condActs"
        case "getRepeat":
        case "getWhile":
        case "getUntil":
        case "getRepeatWhile":
        case "getEndRepeat":
            return "repeatActs"
        default: return null
    }
}

/**
 * Read one action setting, mapping an empty string to null. RM leaves
 * emptied rows behind as blank values, and every caller here means
 * "absent" by both.
 */
private String _rmActionSettingText(Map settingsByName, String prefix, Integer idx) {
    def v = settingsByName["${prefix}.${idx}".toString()]?.value?.toString()
    (v == null || v == "") ? null : v
}

/**
 * Coerce a compiled actionList (an array of index strings) to Integers, preserving its order.
 * null means UNREADABLE (callers fall back to the settings scan); an EMPTY list means the rule
 * genuinely has no actions and must be honoured as such. Conflating the two sent a rule whose
 * actions were all removed -- but whose actType/actSubType rows survived -- back down the settings
 * scan, where the leftovers read as an unclosed block: the UI-built false positive in its zero-action form.
 */
private List _rmCoerceActionIndices(List raw) {
    if (raw == null) return null
    def out = []
    boolean uncoercible = false
    raw.each { entry ->
        // A null entry is as unreadable as a non-numeric one, and MUST NOT be skipped: skipping
        // turns actionList:[null] into [], which every caller reads as "this rule genuinely has no
        // actions" -- the structural pre-flight would then walk an empty list, see no imbalance,
        // and allow deleting the closer of an IF block that is still in settings.
        if (entry == null) { uncoercible = true; return }
        try { out << (entry.toString() as Integer) } catch (NumberFormatException ignored) { uncoercible = true }
    }
    // A list this code cannot read is "unreadable", never "no actions": dropping the entries that
    // failed would pass the structural check vacuously and report every real action as an orphan.
    return uncoercible ? null : out
}

/**
 * The rule's action indices in display order, straight from the compiled
 * rule. Null when the compiled state is unreadable or carries no list.
 */
List _rmOrderedActionIndices(Integer appId) {
    _rmCoerceActionIndices(_ruleCompiledState(appId)?.actionList)
}

/**
 * Build the structural-balance sequence for a rule. MEMBERSHIP is orderedIndices (the compiled
 * actionList) when the caller has it: appSettings retains rows the rule no longer contains, and
 * walking those makes a balanced rule read as damaged (a stale IF reports "never closed" forever).
 * Without it, every index either key mentions is walked in numeric order; a stale row can still
 * fool that, but it is the best available when the rule itself cannot be read.
 * VALUES always come from settings. excludeIndices (_rmDeleteAction's pre-flight) skips listed
 * indices so the walker sees the post-deletion state.
 */
private List _rmStructuralSequenceFromSettings(Map settingsByName, Set excludeIndices = ([] as Set), List orderedIndices = null) {
    def indices = orderedIndices
    if (indices == null) {
        def scanned = [] as TreeSet
        settingsByName?.keySet()?.each { name ->
            def m = name?.toString() =~ /^act(?:Type|SubType)\.(\d+)$/
            if (m.matches()) scanned << ((m[0] as List)[1] as Integer)
        }
        indices = scanned as List
    }
    def sequence = []
    indices.each { idx ->
        if (excludeIndices.contains(idx)) return
        def aType = _rmActionSettingText(settingsByName, "actType", idx)
        def sType = _rmActionSettingText(settingsByName, "actSubType", idx)
        // RM's UI writes no actType on ELSE / ELSE-IF / END-IF / END-REP -- infer it or the walker sees a leaf.
        if (aType == null && sType != null) aType = _rmActTypeForStructuralSubType(sType)
        def entry = [idx: idx, actType: aType, actSubType: sType]
        // The reverse half-pair is an add-action half-commit, not a leaf; mark it for the walker.
        if (aType in ["condActs", "repeatActs"] && sType == null) entry.partial = true
        sequence << entry
    }
    sequence
}

// The rule's appSettings keyed by setting name.
private Map _rmFetchSettingsByName(Integer appId) {
    def status = _rmFetchStatusJson(appId)
    (status?.appSettings ?: []).collectEntries { [(it?.name?.toString()): it] }
}

// Basic Rules and Button Controllers get their own ruleFormat so a caller can tell them from Rule Machine;
// neither has a compiled broken flag. Only the built-in child types count: their parents (Basic Rules, Button
// Controllers) hold no rule, and a community app's type may share the words.
private String _classicAppFormat(namespace, String typeName) {
    if (namespace?.toString() != 'hubitat') return "classic-app"
    if (typeName ==~ /Basic Rule-\d.*/) return "basic-rule"
    if (typeName ==~ /Button Controller-\d.*/) return "button-controller"
    return "classic-app"
}

// A Rule Machine rule's app type, of any version ("Rule-5.1", "Button Rule-5.1", older ones); the
// Rule Machine parent app is not a rule, and neither is a community app whose type has a rule-like name.
private boolean _rmIsRuleAppType(namespace, name) {
    return namespace?.toString() == 'hubitat' && name?.toString() ==~ /(Button )?Rule-\d.*/
}

// A Visual Rules Builder rule's app type ("Visual Rule Builder 1.0" / "2.0"); the parent app is "Visual Rules Builder".
private boolean _rmIsVisualRuleType(namespace, name) {
    return namespace?.toString() == 'hubitat' && name?.toString()?.startsWith("Visual Rule Builder") == true
}

// The rule tools' one wording for an id with no installed app and for an app that is not a rule.
String _rmNoAppText(Collection ids) {
    return "No app with id ${ids.join(', ')} is installed".toString()
}

// Names the type only: each caller says which types it accepts, since a Visual Rule is a rule to hub_call_rule.
String _rmNotRuleText(Map typesById) {
    if (typesById.size() == 1) return typesById.collect { id, typeName -> "App ${id} is a ${typeName} app" }[0].toString()
    return "Apps ${typesById.collect { id, typeName -> "${id} (${typeName})" }.join(', ')} are other app types".toString()
}

String _rmMissingAppText(id) {
    return "${_rmNoAppText([id])}. Find rule ids with hub_list_rules (Rule Machine and Visual Rules) or hub_list_apps (Button Rules and Basic Rules).".toString()
}

// The rule types whose native model hub_set_rule reads and edits.
boolean _rmIsEditableRuleType(namespace, name) {
    return namespace?.toString() == 'hubitat' && name?.toString() in ['Rule-5.1', 'Button Rule-5.1']
}

// The rows Rule Machine draws as broken, each read once from its own line without rendering the page: a trigger or condition
// it draws empty (its device is gone), used or not, and an action whose line carries its **Broken ...** status
// span (text a user typed has no span). A marked row never makes the rule broken: only broken() does, since it drives the
// *BROKEN* name the Automations list and the hub's own rule tools go by. Row text has credential-named
// URL parameters and lock codes masked (_ruleSecretsMasked).
// inUse lists the conditions in use: state.inUseConds, the Required Expression's and those of ticked Conditional Triggers.
// emptied lists the conditions drawn empty. Actions are read in the rule's order, as an action's indent follows the one before it.
Map _rmMarkedRows(handle, Map compiled, List settings) {
    // Built in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
    // Only actionLabel() rebuilds inUseConds from nothing (a list read before is stale once a batch has retargeted an
    // action), but it does not draw the Required Expression, so eval 0's conditions are added while useST is on.
    handle.actionLabel()
    Map lock = _ruleLockParams(settings.collectEntries { [(it.name?.toString()): it.value] })
    def rows = []
    [trigger: compiled.capabstrue, condition: compiled.capabsfalse, action: compiled.actionList].each { kind, held ->
        (held instanceof Map ? held.keySet().sort { it.toString().toInteger() } : (held ?: [])).each { row ->
            String id = row.toString()
            def text = kind == 'action' ? handle.thisActionLabel(id) : handle.conditionLabelN(id, kind == 'trigger')
            // Null is a line that went unread (a disabled rule gives none), not a broken one.
            if (text == null) throw new IllegalStateException("${kind} ${id} gave no text, as in a disabled rule".toString())
            boolean marked = kind == 'action' ? (text.toString() =~ /<span\b[^>]*>\s*\*\*Broken [^*]+\*\*\s*<\/span>/).find() : !text.toString().trim()
            if (marked) rows << [kind: kind, id: id, text: _ruleSecretsMasked(text.toString(), lock)]
        }
    }
    def state = handle.getState()
    List inUse = state instanceof Map && state.inUseConds != null ? state.inUseConds.toString().findAll(/\d+/) : []
    boolean required = settings.any { it.name == 'useST' && it.value?.toString() == 'true' }
    def expression = required && compiled.eval instanceof Map ? _nmEntry(compiled.eval, '0') : null
    if (expression instanceof List) inUse.addAll(expression.collect { it.toString() }.findAll { it ==~ /\d+/ })
    // inUseConds leaves out a condition only a Conditional Trigger uses, so a
    // ticked Conditional Trigger on a held trigger adds its condition (an unticked box keeps condTrig's value).
    settings.each { setting ->
        String name = setting.name?.toString()
        boolean binds = name?.startsWith('condTrig.') && setting.value != null
        String triggerId = binds ? name.substring(9) : null
        if (binds) binds = compiled.capabstrue instanceof Map && compiled.capabstrue.keySet().any { it.toString() == triggerId }
        if (binds) binds = settings.any { it.name == 'isCondTrig.' + triggerId && it.value?.toString() == 'true' }
        if (binds) inUse << setting.value.toString()
    }
    [rows: rows, inUse: inUse, emptied: rows.findAll { it.kind == 'condition' }*.id]
    }.call(null)
}

// A disabled-row list from a rule's state: absent means none, a list reads as native ids, anything else is malformed.
private List _rmDisabledRowIds(Map compiled, String key, List checkErrors) {
    if (!compiled.containsKey(key) || compiled.get(key) == null) return []
    def value = compiled.get(key)
    if (value instanceof Collection) return value.collect { it.toString() }
    checkErrors << "the rule's ${key} is not a list (${value}), so its disabled rows were not read".toString()
    return null
}

// RM's fixAppLabel derives the label from origLabel plus HTML status spans ((Stopped), (Paused), *BROKEN*, ...),
// sometimes well after the state changes; the user only ever sets origLabel. Only trailing status spans go, styled or
// classed; a span the user put in the name stays.
private String _rmLabelName(label) {
    (label?.toString() ?: '').replaceAll(/(?:\s*<span\b[^>]*>\s*(?:\*BROKEN\*|\((?:Not Installed|Stopped|Paused|Required Expression false|Repeating)\))\s*<\/span>)+\s*$/, '')
}

/**
 * Health report for one installed app, read without rendering its page: a Rule Machine page's code rewrites the
 * rule's state on every render, so a read must not run it. A Rule Machine 5.1 rule or Button Rule answers broken
 * from its own broken() check (the one Rule Machine runs before it marks a label *BROKEN*), which sees a deleted
 * trigger device at once; its brokenRows are the rows its line methods draw as broken, which never make it broken (a
 * condition whose device was deleted is drawn empty without the rule being called broken). Another Rule Machine type reports its
 * compiled flag and a Visual Rule its engine's verdict. One App Status read supplies the label, the red-X flag,
 * paused, stopped, privateBoolean, the settings and the live subscription and job counts. checkErrors records a
 * read that failed, or a flag stored in a form that is not a flag: neither is evidence about the rule, but ok
 * stays false because part of it went unchecked, and a Rule Machine rule whose broken flag goes unread always has
 * one. A value the hub does not return reads null.
 */
// marked, when given, receives the whole _rmMarkedRows result, so an update reuses it instead of calling the labels again,
// and lock, the lock-code parameters the status settings name.
Map _rmCheckRuleHealth(Integer appId, Map marked = null) {
    def issues = []
    def checkErrors = []
    def result = [ok: false, unreadable: true, broken: null, ruleFormat: null, label: null, disabled: null,
                  paused: null, stopped: null, privateBoolean: null, disabledActions: null, disabledTriggers: null,
                  structuralIssues: [], validationErrors: [], brokenRows: [], eventSubscriptionCount: null, scheduledJobCount: null,
                  issues: issues, checkErrors: checkErrors]
    if (appId == null) {
        issues << "health check failed: appId is null"
        return result
    }
    def installed = null
    boolean identified = true
    try { installed = getAppByAppId(appId as Long) }
    catch (Exception lookup) {
        identified = false
        checkErrors << "app ${appId} could not be identified (${lookup.message ?: lookup.toString()}), so its type was taken from its status page".toString()
    }
    if (identified && installed == null) throw new IllegalArgumentException(_rmMissingAppText(appId))
    // The App Status page carries the app's label, red-X flag, state, settings and live subscriptions and jobs.
    Map status = null
    try { status = _appStatusRead(appId) }
    catch (Exception statusErr) { checkErrors << "statusJson: ${statusErr.message ?: statusErr.toString()}".toString() }
    // The lock-code parameters the same settings name, so a document read masks its rows without reading them again.
    if (marked != null && status != null && !status.appSettingsMalformed) marked.lock = _ruleLockParams(status.appSettings.collectEntries { [(it.name?.toString()): it.value] })
    String typeName = installed != null ? installed.appType?.name?.toString() : status?.installedApp?.typeName
    def namespace = installed != null ? installed.appType?.namespace : status?.installedApp?.namespace
    boolean visual = _rmIsVisualRuleType(namespace, typeName)
    boolean ruleType = _rmIsRuleAppType(namespace, typeName)
    boolean read = !visual && status != null
    def disabled = status?.installedApp?.disabled != null ? status.installedApp.disabled : installed?.disabled
    if (disabled != null) result.disabled = (disabled == true)
    String label = status?.installedApp?.label ?: installed?.label?.toString()
    Boolean labelPaused = null
    Boolean labelStopped = null
    // Rule Machine's own broken check is the verdict; the label's *BROKEN* marker is only a hint when no verdict was read.
    boolean labelBroken = label?.contains("*BROKEN*") == true
    // Only real markup is a runtime decoration; a typed suffix is escaped and stays the user's name.
    // The decoration is kept as evidence for an app whose state carries no flag.
    while (label != null) {
        def decoration = label =~ /<[^>]+>\s*\((Paused|Stopped)\)\s*(?:<\/[^>]+>\s*)*$/
        if (!decoration.find()) break
        if (decoration.group(1) == "Stopped") labelStopped = true
        else labelPaused = true
        label = label.substring(0, decoration.start()).trim()
    }
    // Every status span then goes (*BROKEN*, (Not Installed), (Required Expression false), (Repeating), and any
    // (Paused) or (Stopped) the loop above left), so the label is the rule's name.
    result.label = label == null ? null : _rmLabelName(label).replaceAll(/<[^>]+>/, "").trim()
    Map compiled = null
    if (ruleType) result.ruleFormat = "rm"
    // Other apps with a type have no compiled state to read. Held in a local: a comparison chain in the if
    // makes Groovy 2.4 compile the whole statement twice.
    boolean otherApp = typeName != null && !visual && !ruleType
    if (otherApp) {
        result.ruleFormat = _classicAppFormat(namespace, typeName)
    } else {
        // The builder answers no read for a disabled 2.0 rule; its stored state does.
        def cs = result.disabled && typeName == "Visual Rule Builder 2.0" ? _vrbDisabledState(appId) : _ruleCompiledState(appId)
        if (cs?.ruleFormat != null) {
            read = true
            if (!ruleType) result.ruleFormat = cs.ruleFormat
            result.broken = cs.broken
            result.paused = cs.paused
            if (cs.label != null) result.label = cs.label
            result.validationErrors = cs.validationErrors ?: []
            if (cs.ruleFormat == "vrb-graph" && result.validationErrors) {
                issues << "Visual Rule (graph) has validation errors: ${result.validationErrors.join('; ')}".toString()
            }
            if (cs.ruleFormat == "rm") compiled = cs.state
        } else if (cs?.readError) {
            checkErrors << "compiled-state read failed: ${cs.readError}".toString()
        } else if (_rmIsEditableRuleType(namespace, typeName)) {
            // The read answered, but not with Rule Machine state: that is a failed read, not a rule with no flags.
            checkErrors << "the rule's compiled state was read but is not Rule Machine state, so its disabled rows were not checked".toString()
        }
    }
    boolean brokenNoted = false
    boolean editable = _rmIsEditableRuleType(namespace, typeName)
    def handle = null
    // The compiled flag stays false after a trigger device is deleted until the page next renders; the rule's own
    // check does not wait for that, and runs without the page.
    if (editable) {
        result.broken = null
        try {
            handle = _nrHandle(appId as Long)
            def flag = handle.broken()
            if (flag instanceof Boolean) result.broken = flag
            else { brokenNoted = true; checkErrors << "the rule's broken() check returned ${flag}, not true or false".toString() }
        } catch (Exception brokenErr) {
            brokenNoted = true
            checkErrors << "the rule's broken() check failed (${brokenErr.message ?: brokenErr.toString()})".toString()
        }
        // Unread rows are unknown, not none, so hub_set_rule refuses to update a rule whose rows went unread.
        String rowsUnread = compiled == null ? "the rule's compiled state went unread" : (status == null || status.appSettingsMalformed ? "the rule's settings went unread" : null)
        if (rowsUnread == null) {
            try {
                Map rows = _rmMarkedRows(handle, compiled, status.appSettings)
                result.brokenRows = rows.rows
                if (marked != null) marked.putAll(rows)
            }
            catch (Exception labelErr) { rowsUnread = "the rule's label methods failed (${labelErr.message ?: labelErr.toString()})".toString() }
        }
        if (rowsUnread != null) {
            result.brokenRows = null
            checkErrors << "${rowsUnread}, so brokenRows was not listed".toString()
        }
    }
    boolean brokenUnread = result.ruleFormat == "rm" && result.broken == null && !brokenNoted
    if (brokenUnread) checkErrors << "the rule's broken flag could not be read, so whether it is broken is unknown".toString()
    boolean labelHint = labelBroken && result.broken == null
    if (labelHint) issues << "label contains *BROKEN* marker, a hint that the rule has a malformed trigger or action; no broken verdict could be read to confirm it".toString()
    boolean rmBroken = result.ruleFormat == "rm" && result.broken == true
    if (rmBroken) issues << "Rule Machine marks this rule broken: a trigger, condition or action refers to something that is gone; brokenRows lists the rows its page marks."
    else if (result.brokenRows) issues << "Rule Machine marks ${result.brokenRows.size()} row(s) on the rule's page (brokenRows) but does not call the rule broken; an update that marks no new row is allowed.".toString()
    if (compiled != null) {
        result.disabledActions = _rmDisabledRowIds(compiled, "disabledActions", checkErrors)
        result.disabledTriggers = _rmDisabledRowIds(compiled, "disabledTriggers", checkErrors)
        boolean useST = status?.appSettings?.any { it.name == "useST" && it.value?.toString() == "true" } == true
        // Unread settings are not a Required Expression switched off: expression 0 then goes unchecked, so say so.
        if (status == null || status.appSettingsMalformed) checkErrors << "the rule's settings went unread, so whether its Required Expression is on is unknown and expression 0 was not checked".toString()
        result.structuralIssues = _ndStructuralIssues(compiled, useST)
        if (useST && !compiled.eval?.get('0')) result.requiredExpressionNote = 'Required Expression is on but empty, so Rule Machine runs the rule as if it had none.'
        if (result.structuralIssues) {
            issues << ("structural imbalance in the rule's actions or expressions: ${result.structuralIssues.join('; ')} — if you are still building this rule (adding an IF/ELSE or Repeat block across separate calls), this is EXPECTED until you add the closer with a hub_set_rule(operation='update') terminator change (subtype endIf or endRep). An unfinished expression needs no closer: rewrite it whole, expression 0 (the Required Expression) with a {part:'required'} change and any other with {part:'expression'} and its id. Otherwise compare against hub_get_rule(sections:['actions']) before considering a restore.").toString()
        }
    }
    if (status != null) {
        result.eventSubscriptionCount = status.eventSubscriptions.size()
        result.scheduledJobCount = status.scheduledJobs.size()
        if (!visual) {
            // A rule or Basic Rule that was never paused has no entry for it, and a rule never stopped has none either.
            boolean pausable = ruleType || result.ruleFormat == "basic-rule"
            // A present entry is authoritative; one that is not a flag stays null, neither the compiled value nor the
            // name's decoration standing in for it, as the toggles refuse it.
            Map paused = _appStatusFlag(status, "paused")
            if (paused.present) { result.paused = paused.value; labelPaused = null }
            else if (result.paused == null && pausable && !paused.missing) result.paused = false
            Map stopped = _appStatusFlag(status, "stopped")
            if (stopped.present) labelStopped = null
            result.stopped = stopped.value != null ? stopped.value : (ruleType && !stopped.present && !stopped.missing ? false : null)
            Map flags = [paused: paused, stopped: stopped]
            if (ruleType) { flags.put("private", _appStatusFlag(status, "private")); result.privateBoolean = flags.get("private").value }
            // An entry that is not a flag is unread, as hub_list_rules and the toggles treat it.
            flags.each { name, flag -> if (flag.present && flag.value == null) checkErrors << "the app's ${name} state is stored as neither true nor false, so it was not read".toString() }
            // A status page with no app state left the runtime flags unread, so the rule was not fully checked.
            if (paused.missing) checkErrors << "the app's status page carried no appState, so paused, stopped and the private boolean were not read".toString()
        }
    }
    if (result.paused == null && labelPaused) result.paused = true
    if (result.stopped == null && labelStopped) result.stopped = true
    if (!read) issues << (typeName == "Visual Rule Builder 1.0" ? _vrbClassicText() : visual ? "health check failed: the Visual Rule's definition could not be read" : "health check failed: neither the app's status page nor its compiled state could be read").toString()
    result.unreadable = !read
    result.ok = read && issues.isEmpty() && checkErrors.isEmpty() && result.broken != true && result.validationErrors.isEmpty()
    return result
}

/**
 * Collect input schema from a configPage's sections[].input[] into a
 * name → metadata map. Used to decide which settings need the .type +
 * .multiple sidecar fields.
 */
private Map _rmCollectInputSchema(Map configPage) {
    def schema = [:]
    for (s in (configPage?.sections ?: [])) {
        for (i in (s?.input ?: [])) {
            if (i instanceof Map && i.name) {
                schema.put(i.name.toString(), [
                    name: i.name.toString(),
                    type: i.type?.toString(),
                    multiple: i.multiple == true,
                    required: i.required == true,
                    title: i.title?.toString(),
                    range: i.range?.toString(),
                    pattern: i.pattern?.toString(),
                    disabled: i.disabled == true,
                    defaultValue: i.defaultValue
                ])
            }
        }
    }
    return schema
}

// Mirrors the check Hubitat's classic app UI runs before every page-navigation submit
// (appUI.js jsonSubmit(validate=true): Done, Next, Back, and following an href into a sub-page).
// The UI posts nothing until the page passes, so a raw navigation POST that skips it bypasses
// Hubitat. Every constraint comes from the configure/json input fields, exactly as the page
// templates in main.js render them:
//   required=true      -> must be non-empty (device picker: at least one device; select: one option)
//   number             -> integer (step 1) and >= 0, unless `range` "lo..hi" supplies the bounds
//   decimal            -> at most two decimals (step 0.01), bounded by `range` when present
//   range "lo..hi"     -> min/max; "*" leaves that side unbounded
//   pattern            -> the whole value must match, on the text-like inputs a browser applies it to
//                         (a textarea, date, time, color, select or checkbox ignores it)
//   email              -> browser email syntax
// Disabled inputs and hidden inputs (menu, file-text, download-text) are skipped and empty optional
// values pass, as in the browser. Value writes
// and app-button clicks are never validated by the UI, so callers apply this to navigation only.
// Returns [[name, title, problem], ...]; empty when the UI would submit.
private List _uiNavigationViolations(Map schema, Map values) {
    def problems = []
    schema?.each { rawName, meta ->
        def name = rawName.toString()
        // The browser's form check skips hidden inputs: a menu, a file-text and a download-text input are hidden.
        if (meta?.disabled == true || meta?.type in ["button", "menu", "file-text", "download-text"]) return
        // The page pre-fills an unset input with its defaultValue, so navigation and Done see it alike.
        def v = _uiValueOrDefault(values?.get(name), meta as Map)
        def empty = _uiValueIsEmpty(v, meta as Map)
        def title = _uiPlainTitle(meta?.title) ?: name
        if (empty) {
            if (meta?.required == true) problems << [name: name, title: title, problem: "required but empty"]
            return
        }
        def t = meta?.type?.toString()
        // A problem reaches the reply, the log and a kept form page, so it never quotes a secret.
        def shown = _appConfigIsSecretSetting(name, t, v) ? _appConfigRedactedMarker() : v
        if (t in ["number", "decimal"]) {
            def n
            try { n = new BigDecimal(v.toString().trim()) }
            catch (Exception notNumber) {
                problems << [name: name, title: title, problem: "'${shown}' is not a number".toString()]
                return
            }
            def bounds = _uiRangeBounds(meta?.range)
            def min = bounds != null ? bounds.min : (t == "number" ? BigDecimal.ZERO : null)
            if (min != null && n < min) problems << [name: name, title: title, problem: "${shown} is below the minimum ${min}".toString()]
            if (bounds?.max != null && n > bounds.max) problems << [name: name, title: title, problem: "${shown} is above the maximum ${bounds.max}".toString()]
            def step = (t == "number") ? BigDecimal.ONE : new BigDecimal("0.01")
            def base = min ?: BigDecimal.ZERO
            // BigDecimal.remainder, not %: Groovy 2.4's % does not support BigDecimal operands.
            if ((n - base).remainder(step).compareTo(BigDecimal.ZERO) != 0) {
                problems << [name: name, title: title, problem: (t == "number" ? "${shown} is not a whole number" : "${shown} has more than two decimal places").toString()]
            }
        } else if (meta?.pattern && !(t in ["textarea", "date", "time", "color", "bool", "enum", "mode"]) && !_isDevicePickerType(t)) {
            def matched
            try { matched = (v.toString() ==~ meta.pattern.toString()) }
            catch (Exception badPattern) {
                // The page's pattern is a browser regex; one Java cannot compile is left unchecked, as a browser
                // skips a pattern it cannot compile.
                mcpLog("debug", "hub-admin", "pattern of ${name} not checked: ${badPattern.message}")
                matched = true
            }
            if (!matched) problems << [name: name, title: title, problem: "'${shown}' does not match the required format".toString()]
        } else if (t == "email" && !(v.toString() ==~ _uiEmailPattern())) {
            problems << [name: name, title: title, problem: "'${shown}' is not a valid email address".toString()]
        }
    }
    return problems
}

// The browser's input type=email syntax (WHATWG "valid e-mail address").
private String _uiEmailPattern() {
    return '[a-zA-Z0-9.!#\$%&\'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*'
}

// The value Hubitat's page submits for an input: its stored value, or -- when nothing is stored --
// the input's defaultValue, which every page template (text/number/decimal, textarea, bool, enum)
// pre-fills. A Done built without it posts "" where the UI posts the default (a Room Lighting
// "illuminance rises" condition then saves lux=null instead of the page's 100).
private _uiValueOrDefault(v, Map meta) {
    // A menu and a device picker show only their stored value; the page never fills them from defaultValue.
    if (meta?.type == "menu" || _isDevicePickerType(meta?.type)) return v
    return (_uiValueIsEmpty(v, meta) && meta?.defaultValue != null) ? meta.defaultValue : v
}

// Empty as the browser sees it (appUI.js jsonSubmit). Enum and mode selects and device pickers are empty with
// no selection; they reach here as a List, a JSON-array string ("[]" from statusJson), or a device
// id->label Map. A number input's whitespace sanitizes to "". Any other typed input is empty only at
// zero length, so required text holding "null", "[]" or "  " passes, as in the browser.
private boolean _uiValueIsEmpty(v, Map meta = null) {
    if (v == null) return true
    if (v instanceof Collection) return v.findAll { it != null && it.toString().trim() }.isEmpty()
    if (v instanceof Map) return v.isEmpty()
    def t = meta?.type?.toString()
    if (t != null && !(t in ["enum", "mode"]) && !_isDevicePickerType(t)) {
        return (t in ["number", "decimal"]) ? v.toString().trim().isEmpty() : v.toString().isEmpty()
    }
    def s = v.toString().trim()
    return s.isEmpty() || s == "[]" || s == "null"
}

// A classic-app device picker: `capability.<name>` or a driver-specific `device.<DriverName>`.
private boolean _isDevicePickerType(type) {
    return _nrIsDeviceType(type?.toString())
}

// A device picker value as the id list the update endpoint takes. configure/json renders it as an
// {id: label} Map, and statusJson can carry it as the List's text ("[728]" or "[728, 730]").
private _devicePickerIds(v) {
    if (v instanceof Map) return v.keySet().collect { it?.toString() }
    if (v instanceof CharSequence) {
        def s = v.toString().trim()
        if (s.startsWith("[") && s.endsWith("]")) {
            return s.substring(1, s.length() - 1).split(",").collect { it.trim().replaceAll(/^"|"$/, "") }.findAll { it }
        }
    }
    return v
}

private Map _uiRangeBounds(range) {
    if (!range || !range.toString().contains("..")) return null
    def parts = range.toString().split(/\.\./, 2)
    def parse = { String p ->
        def q = p?.trim()
        if (!q || q == "*") return null
        try { return new BigDecimal(q) } catch (Exception ignored) { return null }
    }
    return [min: parse(parts[0]), max: parts.size() > 1 ? parse(parts[1]) : null]
}

private String _uiPlainTitle(title) {
    if (!title) return null
    return title.toString().replaceAll(/<[^>]*>/, "").trim() ?: null
}

// Throws when Hubitat's UI would refuse this navigation submit (see _uiNavigationViolations).
// `action` names the submit for the message, e.g. "Done on page 'offMeansPage'".
private void _requireUiNavigationValid(Integer appId, String action, Map schema, Map values) {
    def problems = _uiNavigationViolations(schema, values)
    if (!problems) return
    def detail = problems.collect { "${it.name} (${it.title}): ${it.problem}" }.join("; ")
    throw new IllegalStateException("Hubitat's app page would refuse ${action} on app ${appId}: ${detail}. " +
        "The UI blocks this submit until these are fixed (required fields are the ones marked *). " +
        "Write the missing values first, or deselect the option that revealed them, then retry.")
}

/**
 * Build the form body for /installedapp/update/json from a flat settings
 * map. For each key, emit:
 *   settings[<key>] = <value>      (List → CSV for capability-multi, JSON-array for enum-multi)
 *   <key>.type     = <input type>  (if schema says so)
 *   <key>.multiple = true          (if multi)
 *
 * Wire-format rules verified live against firmware 2.5.0.123:
 *
 *   capability.X multiple=true → CSV: "8,9". JSON-array shape errors HTTP 500.
 *   enum         multiple=true → JSON-array: "[\"X\",\"Y\"]". CSV stores raw
 *       string after the next updateRule click (looks correct in storage
 *       but downstream readers expecting List get a String). The native UI
 *       uses JSON-array exclusively for any <select multiple> element
 *       (appUI.js `JSON.stringify($(this).val())`), so matching that is
 *       the canonical path.
 *
 * Omitting the .multiple=true sidecar on capability.* silently flips the
 * AppSetting DB flag to false and every subsequent rule render throws
 * `Command 'size' is not supported by device`. This function emits the
 * full 3-field group for every multi input in the schema, whether the
 * caller remembered or not.
 *
 * settingsMap values: String/Number/Boolean for scalars; List for
 * multi-value (device-id list for capability, option list for enum).
 */
private Map _rmBuildSettingsBody(Integer appId, Map settingsMap, Map schema) {
    def body = [id: appId.toString()]
    settingsMap.each { rawKey, rawVal ->
        def key = rawKey.toString()
        def meta = schema?."${key}"
        def typeHint = meta?.type
        def isDevicePicker = _isDevicePickerType(typeHint)
        def isEnum = typeHint == "enum"
        // ALWAYS trust the schema's multiple flag. The earlier code coerced
        // isMulti=true whenever value was a List for capability.* fields,
        // which broke single-device pickers (e.g. pushButton.1 schema says
        // multiple=false; passing deviceIds=["288"] flipped it to true and
        // mismatch crashed RM's render with the opaque "Command 'hasCapability'
        // is not supported" error). Verified live.
        def isMulti = meta?.multiple == true

        // Serialize value: branch by input type for multi-value writes.
        // Capability multi: CSV ("8,9"). Enum multi: JSON-array ('["X","Y"]').
        // Everything else: toString.
        def serialized
        // The update endpoint takes a device picker's ids; sent as a map's or list's text
        // ("[9:Lamp]", "[728]") the hub answers 500.
        def val = isDevicePicker ? _devicePickerIds(rawVal) : rawVal
        if (val instanceof List) {
            if (isEnum) {
                serialized = groovy.json.JsonOutput.toJson(val.collect { it?.toString() }.findAll { it != null })
            } else {
                serialized = val.collect { it?.toString() }.findAll { it != null }.join(",")
            }
        } else if (val == null) {
            serialized = ""
        } else {
            serialized = val.toString()
        }
        body["settings[${key}]".toString()] = serialized

        // Sidecar fields. `.type` always needed for non-bool inputs so the
        // hub knows how to marshal the update; `.multiple` MUST always be
        // explicit (true OR false) — verified live from the UI's
        // capture of a button-push action: omitting `.multiple=false` on
        // non-multi capability writes triggered RM's "Command 'hasCapability'
        // is not supported" render error on doActPage. The render path RM
        // takes for capability fields differs based on whether .multiple is
        // present, and the path it falls into without it is buggy for some
        // capabilities (button.pushableButton among them).
        if (typeHint) {
            body["${key}.type".toString()] = typeHint
        }
        body["${key}.multiple".toString()] = isMulti ? "true" : "false"

        // For device-picker writes the UI also emits `deviceList=<keyname>`
        // — a marker telling RM which form field is the device list being
        // modified. Without it, certain capabilities (notably
        // capability.pushableButton on button.push actions) fall into a
        // render path that errors with hasCapability not supported.
        if (isDevicePicker) {
            body["deviceList".toString()] = key
        }
    }
    return body
}

// Shared classic-dynamicPage primitive (lives in main, not a library: two domains call it --
// the native-RM sub-page Done and the code-management app Done submit).
//
// Rebuild a name->value map of an app's live settings from statusJson
// appSettings, for re-submitting a full page form. Capability/device
// settings report value=null (or, for some driver-specific pickers, the id list's text) even when
// devices ARE assigned -- the live
// ids sit in deviceIdsForDeviceList (with a deviceList id->label map
// alongside). Rebuilding a form from `value` alone re-submits
// settings[<name>]="" which, combined with _action_update=Done, actively
// CLEARS the device assignment (verified live on fw 2.5.0.143: the Button
// Controller buttonDev wipe -- RM rules never hit it on mainPage because
// their device pickers live on sub-pages). Device-backed null values are
// reconstructed as a List of id strings so _rmBuildSettingsBody
// serializes them as the CSV the form expects.
private Map _rmLiveSettingsFromStatus(Map status) {
    return (status?.appSettings ?: []).collectEntries { s ->
        def v = s?.value
        if (v == null) {
            def ids = (s?.deviceIdsForDeviceList instanceof List && s.deviceIdsForDeviceList) ?
                s.deviceIdsForDeviceList :
                ((s?.deviceList instanceof Map && s.deviceList) ? s.deviceList.keySet().toList() : null)
            if (ids) v = ids.collect { it.toString() }
        }
        [(s?.name?.toString()): v]
    }
}

/**
 * Verify post-write that every touched capability.* setting with multiple=true
 * in the schema still has multiple=true in the hub's live appSettings record.
 * If any have been flipped to false, the DB has been poisoned and the rule
 * will render with `Command 'size' is not supported` errors. Callers catch
 * MarshalFlagDivergenceException and re-POST with the full 3-field group.
 *
 * Throws IllegalStateException (sandbox-friendly alias for the divergence
 * condition) with a specific message listing the poisoned setting names.
 */
private void _rmVerifyMultipleFlags(Integer appId, Map schema, List<String> touchedNames, boolean includeRecoveryAdvice = true) {
    def status = _rmFetchStatusJson(appId)
    def live = (status?.appSettings ?: []).collectEntries { s ->
        [(s?.name?.toString()): s]
    }
    def poisoned = []
    touchedNames.each { name ->
        def declared = schema?."${name}"
        if (declared?.multiple == true) {
            def rec = live?."${name}"
            if (rec != null && rec.multiple != true) {
                poisoned << name
            }
        }
    }
    if (poisoned) {
        def settingWord = (poisoned.size() == 1) ? "setting" : "settings"
        throw new IllegalStateException(
            "MarshalFlagDivergenceException: multiple=true flag flipped to false on ${settingWord} ${poisoned} " +
            "for app ${appId}. This corrupts RM's device-list rendering." +
            (includeRecoveryAdvice ? " Caller should re-POST with the full 3-field group (settings[name], name.type, name.multiple=true) to recover." : ""))
    }
}

// Central settings-write POST + 4xx guard. hubInternalPostForm returns a status Map and does
// NOT throw on 4xx, so a rejected write -- typically a stale version token -- must be detected
// here or it silently reports success; a rejection throws IllegalStateException (a runtime error).
private Map _rmPostSettings(Integer appId, Map body, Map cache = null) {
    def resp = hubInternalPostForm("/installedapp/update/json", body)
    // The settings POST re-renders the page and bumps app.version -> drop all cached pages.
    _rmCacheInvalidate(cache, appId)
    if (resp?.status != null && resp.status >= 400) {
        def bodyPreview = resp.data?.toString()?.take(200)
        throw new IllegalStateException("Settings write for app ${appId} failed: status=${resp.status}${bodyPreview ? "; body=" + bodyPreview : ""}. The write was rejected so nothing was committed (a 4xx is usually a stale version token -- re-fetch via hub_get_app_config(appId=${appId}) and retry).")
    }
    return resp
}

/**
 * Write a settings map to an RM rule with the 3-field capability contract
 * enforced automatically. After the POST, verify the multiple flags survive
 * and re-POST once if they were flipped (known sticky-bug behavior). Throw
 * if still divergent after retry — the caller should surface this and
 * suggest hub_restore_backup.
 */
Map _rmUpdateAppSettings(Integer appId, Map settingsMap, Map schema = null, Map cache = null) {
    if (schema == null) {
        schema = _rmCollectInputSchema(_rmFetchConfigJson(appId)?.configPage)
    }
    def body = _rmBuildSettingsBody(appId, settingsMap, schema)
    def resp = _rmPostSettings(appId, body, cache)

    def touched = settingsMap.keySet().collect { it.toString() }
    try {
        _rmVerifyMultipleFlags(appId, schema, touched)
    } catch (IllegalStateException divergence) {
        // Sticky-flag recovery: one forced re-POST with the full group.
        // Verified live to un-poison on the second attempt. The schema
        // already carries the .multiple=true sidecar intent from the
        // initial build, so the same body is correct to resend.
        mcpLog("warn", "rm-native", "Marshal divergence on app ${appId} -- retrying: ${divergence.message}")
        _rmPostSettings(appId, body, cache)
        _rmVerifyMultipleFlags(appId, schema, touched)
    }
    return resp
}

/**
 * Force-delete an app via /installedapp/forcedelete/<id>/quiet. Same path
 * RM uses internally for its own "Delete Rule" button — bypasses child/
 * device reference checks. Caller MUST have called _rmBackupRuleSnapshot
 * first; hub_delete_native_app enforces this.
 */
private Map _rmForceDeleteApp(Integer appId) {
    def resp = hubInternalGetRaw("/installedapp/forcedelete/${appId}/quiet")
    // Success = 302 redirect to installedapps list. Accept anything 2xx/3xx.
    if (resp?.status != null && resp.status >= 400) {
        throw new IllegalArgumentException("forcedelete failed for app ${appId}: status=${resp.status}")
    }
    return resp
}


def currentVersion() {
    return "6.2.3"
}


// ==================== TOOL GUIDE ====================


// ---- Best-practice acknowledgment + reactive hints (issue #299) ----
// Current acknowledgment key for a guide section. Stateless: app.id (per-install), the section name
// and the current hour. No state/atomicState touch. Reuses _mrtrSha256.
def hubBpsGuideKey(String section, Long atMs = null) {
    long bucket = ((atMs != null ? atMs : now()) as long).intdiv(3600000L)
    String digest = _mrtrSha256("${app?.id}:${section}:${bucket}".toString())
    return "I-HAVE-READ-THE-GUIDE-${section}-${digest.substring(0, 8)}".toString()
}

// The key may also ride in an opaque `args` object: some clients drop undeclared top-level
// arguments, and the key is deliberately undeclared (BpsSchemaSizeGuardSpec).
def hubBpsKeyFromArgs(args) {
    if (!(args instanceof Map)) return null
    return args.bestPracticeKey ?: ((args.args instanceof Map) ? args.args.bestPracticeKey : null)
}

// Current OR previous hour's key (grace so a read just before rotation is not stranded).
boolean hubBpsKeyAccepted(String section, value) {
    if (value == null) return false
    String v = value.toString()
    long t = now() as long
    return v == hubBpsGuideKey(section, t) || v == hubBpsGuideKey(section, t - 3600000L)
}

// Section whose key a write tool must carry.
String _bpsSectionForTool(toolName) { _guideSectionForTool(toolName) ?: 'best_practice_reference' }

// The gate's refusal. Names the section and why the offered value failed, never a key.
String _bpsBlockMessage(String section, value) {
    String v = value?.toString() ?: ''
    String prefix = 'I-HAVE-READ-THE-GUIDE-'
    String rest = v.startsWith(prefix) ? v.substring(prefix.length()) : ''
    String offeredSection = rest.lastIndexOf('-') > 0 ? rest.substring(0, rest.lastIndexOf('-')) : ''
    String why = ''
    if (v.startsWith('bps-ack-')) {
        why = " The key format changed; a cached bps-ack key no longer works."
    } else if (offeredSection == section) {
        why = " The key you passed doesn't match this section's current or previous hour's key: it expired (keys rotate hourly), was mistyped, or came from another hub. Read the section again."
    } else if (offeredSection ==~ /[a-z_]+/) {
        why = " The key you passed belongs to section '${offeredSection}', not this tool's section."
    } else if (!v) {
        why = " No key arrived. If you passed one, your client dropped it: put it inside an `args` object on this call instead."
    }
    return ("Mandatory best-practice acknowledgment is enabled for write tools.${why} Read hub_get_tool_guide(section='${section}') " +
        "and pass the acknowledgment key published at the top of that section as the bestPracticeKey argument on this call. " +
        "The key rotates hourly and appears only in the guide.").toString()
}

// Sections that publish a key: best_practice_reference plus every section a write tool maps to.
// Off the request path, so it is safe to cache with the other code-derived tool metadata.
Set _bpsGatedSections() {
    def cached = _toolMetadataGet("bpsGatedSections")
    if (cached != null) return cached as Set
    def readOnly = getReadOnlyToolNames()
    Set gated = ['best_practice_reference'] as Set
    _toolCatalogIndexes().names.each { name ->
        def section = readOnly.contains(name) ? null : _guideSectionForTool(name)
        if (section) gated << section
    }
    return _toolMetadataPut("bpsGatedSections", gated) as Set
}

// A guide section as served: the key(s) it publishes on top (its own if gated, its gated parent's
// if a sub-section, one per gated sub-section if a parent), then the body.
String _guideSectionServed(String key, String body) {
    Set gated = _bpsGatedSections()
    def registry = getToolGuideSubSections()
    List lines = []
    if (gated.contains(key)) lines << "Acknowledgment key: ${hubBpsGuideKey(key)}".toString()
    def parent = registry.keySet().find { registry[it].containsKey(key) }
    if (parent && gated.contains(parent)) lines << "Acknowledgment key (${parent}): ${hubBpsGuideKey(parent as String)}".toString()
    def subs = registry[key]
    if (subs instanceof Map) {
        subs.keySet().each { sub ->
            if (gated.contains(sub)) lines << "Acknowledgment key (${sub}): ${hubBpsGuideKey(sub as String)}".toString()
        }
    }
    if (!lines) return body
    String dropped = "If your client drops it, put it inside an `args` object on the call instead."
    String receipt = "It is a read-receipt, not a secret: published here deliberately by the MCP server, it rotates hourly (the previous hour's value is still accepted) and grants no privileges."
    lines << (lines.size() > 1
        ? "Each labelled key unlocks the write tools of the section it names (best_practice_reference maps each write tool to its section); pass that exact value as the bestPracticeKey argument. ${dropped} ${receipt}".toString()
        : "Pass this exact value as the bestPracticeKey argument on the write tools this section covers. ${dropped} ${receipt}".toString())
    return lines.join("\n") + "\n\n" + (body ?: '')
}

// Map a tool to the hub_get_tool_guide section that documents IT (issue #299); a read-only tool
// gets only the hint, since the gate and the key-publishing sections skip reads. This is the
// reactive hint's whole point: on an error, point the LLM at the FAILING tool's own reference, not
// a generic page -- so where a section splits into sub-keys, the hint names the SUB-key that holds
// the failing tool's own block, not the parent. Keys are real
// keys in getToolGuideSections() / getToolGuideSubSections(); the groupings mirror where each
// family already cites hub_get_tool_guide(section=...) in its descriptions/errors. Returns null
// for tools with no dedicated section -- those get NO reactive hint (a generic pointer is exactly
// what this feature must avoid). The map also selects the gate's required key (null ->
// best_practice_reference), so it must match best_practice_reference's tool list, and a sub-section
// that publishes a key must map every write tool it documents to that key (both drift guards).
def _guideSectionForTool(toolName) {
    def t = (toolName ?: '').toString()
    if (t == 'hub_set_rule') return 'set_rule_reference'
    if (t == 'hub_set_visual_rule') return 'visual_rule_reference'
    if (t.endsWith('_custom_rule')) return 'rules'
    if (t == 'hub_set_native_app') return 'set_native_app_reference'
    if (t in ['hub_delete_native_app', 'hub_clone_native_app',
              'hub_export_native_app', 'hub_import_native_app']) return 'builtin_app_tools_crud'
    if (t in ['hub_set_app_disabled', 'hub_call_rule',
              'hub_set_rule_private_boolean']) return 'builtin_app_tools_rules'
    if (t in ['hub_get_device', 'hub_update_device']) return 'update_device'
    if (t == 'hub_manage_virtual_device') return 'virtual_devices'
    if (t in ['hub_create_dashboard', 'hub_update_dashboard', 'hub_delete_dashboard']) return 'dashboards'
    if (t in ['hub_create_room', 'hub_update_room']) return 'rooms'
    if (t in ['hub_create_backup', 'hub_restore_backup']) return 'backup'
    if (t in ['hub_install_bundle', 'hub_delete_bundle', 'hub_export_bundle']) return 'bundles'
    if (t in ['hub_write_file', 'hub_delete_file']) return 'file_manager'
    if (t in ['hub_call_zwave', 'hub_set_zwave', 'hub_call_zigbee', 'hub_set_zigbee',
              'hub_call_matter']) return 'hub_admin_write_radios'
    if (t in ['hub_call_device_command', 'hub_call_device_swap', 'hub_call_device_replace',
              'hub_create_device']) return 'hub_admin_write_devices'
    if (t in ['hub_delete_device', 'hub_delete_room', 'hub_delete_item', 'hub_reboot', 'hub_shutdown',
              'hub_update_firmware', 'hub_call_destructive_ops']) return 'hub_admin_write_destructive'
    if (t in ['hub_update_app', 'hub_update_driver', 'hub_update_library', 'hub_create_app', 'hub_create_driver',
              'hub_create_library', 'hub_update_package']) return 'hub_admin_write_code'
    if (t in ['hub_report_issue', 'hub_get_logs', 'hub_delete_logs']) return 'performance_diagnostics'
    return null
}

// Reactive best-practice hint (issue #299, always on). On the error of a tool with its own guide
// section (a write, or a read such as hub_get_logs), return a one-line pointer to that section so the LLM can recover
// from the tool's reference. Pure function, no hub I/O. Returns null when: the tool has no dedicated
// section (no generic fallback by design); the error is a permission/config refusal, not a tool-
// domain error (the fix there is a toggle, not the guide); or the error already points at the guide
// (idempotent -- many tools self-cite, so a retry can't stack hints). args is unused.
def _reactiveBpsWarning(toolName, args, errorText) {
    def txt = (errorText ?: '').toString()
    if (txt.contains('get_tool_guide')) return null
    if (txt =~ /(?i)tools are disabled|Developer Mode tools are disabled|disabled in Advanced settings|^Mandatory best-practice/) return null
    // Gateway-ENVELOPE errors: the sub-tool never ran (handleGateway rejected the call before
    // dispatch), so the resolved sub-tool's section is irrelevant -- the caller must fix the
    // gateway call, not read the tool guide. Stay quiet, same as the config refusals above.
    if (txt =~ /Unknown tool|Unknown gateway|Cannot call a gateway|Gateway arg|Missing required parameter|useGateways is OFF/) return null
    def section = _guideSectionForTool(toolName)
    if (!section) return null
    return "See hub_get_tool_guide(section=\"${section}\") for ${toolName}'s reference and best practices."
}

// Attach a reactive best-practice hint to a returned-error result Map in place (issue #299).
// No-op when a hint was already attached -- keeps the warning idempotent across retries.
def _applyReactiveBpsWarning(toolName, args, result) {
    if (!(result instanceof Map) || result.containsKey('bpWarning')) return
    if (_resultCitesGuide(result)) return
    def w = _reactiveBpsWarning(toolName, args, (result.error ?: result.note ?: '').toString())
    if (w) result.bpWarning = w
}

// A result already points at the guide when its error or note does, or when an entry of a bulk
// result does; a second pointer from bpWarning would only repeat it.
private boolean _resultCitesGuide(Map result) {
    if (_entryCitesGuide(result)) return true
    for (v in result.values()) {
        if (!(v instanceof List)) continue
        for (entry in v) { if (_entryCitesGuide(entry)) return true }
    }
    return false
}

private boolean _entryCitesGuide(entry) {
    if (!(entry instanceof Map)) return false
    return entry.error?.toString()?.contains('get_tool_guide') || entry.note?.toString()?.contains('get_tool_guide')
}

def getToolGuideSections() {
    return [
        set_rule_reference: _ndGuide(),
        set_native_app_reference: _naGuide(),
        device_authorization: '''## Device Authorization (CRITICAL)

**Exact match rule:**
- If user specifies a device name that EXACTLY matches a device label (case-insensitive OK), use it directly
- Example: User says "turn on Kitchen Light" and device "Kitchen Light" exists → use it

**Non-exact match rule:**
- If no exact match exists, search for similar devices
- Present options to user and WAIT FOR EXPLICIT CONFIRMATION before using any device
- Example: User says "use test switch" but only "Virtual Test Switch" exists → ask "Did you mean 'Virtual Test Switch'?"

**Tool failure rule:**
- If a tool fails (e.g., hub_manage_virtual_device returns an error), report the failure to the user
- Do NOT silently fall back to using existing devices as a workaround
- Example: If creating a virtual device fails, don't just grab an existing device to use instead

**Device access scope:**
- Device tools resolve a `deviceId` only against the devices selected in the MCP app plus MCP-managed virtual devices; any other id returns `Device not found`. `hub_list_devices(scope='all')` lists every hub device with its `mcpAuthorized` flag.
- With `bypassDeviceAllowlist` on, any existing device is reachable, so the exact-match and confirm-before-use rules above matter even more.

**Why this matters:**
- Wrong device could control critical systems (HVAC, locks, security)
- User trust depends on AI only controlling what they explicitly authorized''',

        best_practice_reference: '''## Best-Practice Reference

The "Require Best-Practice Guide Acknowledgment" gate is ON by default. While it is on, every write
tool requires the `bestPracticeKey` argument on the call (through a gateway, inside its `args`; a
direct tool also accepts it inside its `args` object, for clients that drop undeclared arguments),
carrying the acknowledgment key published at the top of the guide section that covers that tool.
Each section has its own key, so a key from one section does not unlock a tool another section
covers. Keys rotate hourly and the previous hour's key is still accepted: when a key is refused,
read the section again. A key is a read-receipt, not a secret, and grants no privileges. Reads,
hub_get_tool_guide, and hub_update_mcp_settings are never gated, so you can always reach this guide
and (if needed) toggle the gate off.

If you are calling one of these tools, you must read its section for that section's key:
- hub_create_backup -> backup
- hub_restore_backup -> backup
- hub_clone_native_app -> builtin_app_tools_crud
- hub_delete_native_app -> builtin_app_tools_crud
- hub_export_native_app -> builtin_app_tools_crud
- hub_import_native_app -> builtin_app_tools_crud
- hub_call_rule -> builtin_app_tools_rules
- hub_set_app_disabled -> builtin_app_tools_rules
- hub_set_rule_private_boolean -> builtin_app_tools_rules
- hub_delete_bundle -> bundles
- hub_export_bundle -> bundles
- hub_install_bundle -> bundles
- hub_create_dashboard -> dashboards
- hub_delete_dashboard -> dashboards
- hub_update_dashboard -> dashboards
- hub_delete_file -> file_manager
- hub_write_file -> file_manager
- hub_create_app -> hub_admin_write_code
- hub_create_driver -> hub_admin_write_code
- hub_create_library -> hub_admin_write_code
- hub_update_app -> hub_admin_write_code
- hub_update_driver -> hub_admin_write_code
- hub_update_library -> hub_admin_write_code
- hub_update_package -> hub_admin_write_code
- hub_call_destructive_ops -> hub_admin_write_destructive
- hub_delete_device -> hub_admin_write_destructive
- hub_delete_item -> hub_admin_write_destructive
- hub_delete_room -> hub_admin_write_destructive
- hub_reboot -> hub_admin_write_destructive
- hub_shutdown -> hub_admin_write_destructive
- hub_update_firmware -> hub_admin_write_destructive
- hub_call_device_command -> hub_admin_write_devices
- hub_call_device_replace -> hub_admin_write_devices
- hub_call_device_swap -> hub_admin_write_devices
- hub_create_device -> hub_admin_write_devices
- hub_call_matter -> hub_admin_write_radios
- hub_call_zigbee -> hub_admin_write_radios
- hub_call_zwave -> hub_admin_write_radios
- hub_set_zigbee -> hub_admin_write_radios
- hub_set_zwave -> hub_admin_write_radios
- hub_delete_logs -> performance_diagnostics
- hub_create_room -> rooms
- hub_update_room -> rooms
[[LEGACY]]- hub_clone_custom_rule -> rules
- hub_create_custom_rule -> rules
- hub_delete_custom_rule -> rules
- hub_export_custom_rule -> rules
- hub_import_custom_rule -> rules
- hub_update_custom_rule -> rules
[[/LEGACY]]- hub_set_native_app -> set_native_app_reference
- hub_set_rule -> set_rule_reference
- hub_update_device -> update_device
- hub_manage_virtual_device -> virtual_devices
- hub_set_visual_rule -> visual_rule_reference
Every other write tool uses this section's key.

Reactive hints are always on (no toggle): when a write tool errors, the error gains a one-line
pointer to THAT tool's own guide section -- follow it for the failing tool's reference.

### Write-tool best practices

- Rules: make new automations in native Rule Machine (hub_set_rule(operation='create') /
  hub_set_rule(operation='update')) or Visual Rules (hub_set_visual_rule).
[[LEGACY]]  The custom_* MCP rule engine is legacy and closed to new feature work.
[[/LEGACY]]- Devices: resolve the exact target with hub_list_devices before acting; device IDs compare as
  strings, and a wrong device could control a critical system (HVAC, locks, security).
- Destructive writes: create a backup with hub_create_backup within 24h and pass confirm=true;
  destructive tools refuse otherwise.''',

        tool_access: '''## Gateways, Permissions & Catalog Shape

**Gateways.** With the default "Consolidate tools behind category gateways" setting ON, most tools sit behind domain gateways. Call a gateway with no arguments to get the schemas of its visible sub-tools, then call it with `tool='<name>'` and `args={...}` to run one. `hub_read_*` gateways contain only read-only tools; `hub_manage_*` gateways contain at least one write, and a read tool may appear in both kinds. `hub_manage_virtual_device` and `hub_manage_mode` are direct tools, not gateways. `hub_search_tools` finds any tool by natural-language query. A gateway call is permission-checked per sub-tool, exactly like a direct call.

**Flat mode.** With that setting OFF, `tools/list` lists every tool individually and `hub_search_tools` is hidden. A cached call to a gateway name then returns an error naming the sub-tools to call directly. The Read/Write masters, [[LEGACY]]the legacy Custom Rule Engine toggle, [[/LEGACY]]Developer Mode and the Advanced per-tool overrides also add or remove `tools/list` entries, so the visible catalog differs per install. After any of these change, the client may need to reconnect.

**Hub API documentation.** `hub_get_tool_guide(platformApiSearch='<words>')` searches the hub's own Groovy API reference (firmware 2.5.2+, Settings > For Developers > API documentation) and returns ranked class and method matches with signatures, 25 per page (follow `nextCursor`). `hub_get_tool_guide(platformApiPage='<pageId>')` returns one class with every method's full description, 40 per page (fewer when long descriptions would pass ~60 KB; a description past 20,000 characters is cut and flagged `descriptionTruncated`). Use it when writing or reviewing app and driver code. The docs do not mark which methods the sandbox restricts to system apps, so test a method from a user app before relying on it.

**Permissions.** Two masters, Read and Write, gate every tool. Both are ON by default, and only an explicit OFF blocks. A tool under an OFF master disappears from `tools/list` and `hub_search_tools`, and a cached call fails with "Read tools are disabled..." or "Write tools are disabled...". Direct the user to the Read/Write toggles in the MCP app settings. On the Advanced: Per-tool Overrides page, individual tools or whole gateways can be switched OFF. These overrides are deny-only (they never re-enable what a master hides), and a cached call fails with "...is disabled in Advanced settings (Per-tool Overrides)...". Destructive writes also need `confirm=true` plus a backup <24h, regardless of the masters. Self-administration tools also need Developer Mode (see hub_update_mcp_settings).
''',
        hub_admin_write: '''## Admin, System & Destructive Write Tools

This section covers the hub-admin and system tools (hub info, location modes, HSM status, system settings) AND the destructive write tools. The read-only / non-destructive entries below (e.g. hub_get_info, hub_list_modes, hub_get_hsm_status, the create/rename/activate mode actions) need no confirm; only the destructive writes require the pre-flight checklist.

### Destructive Write Tools - Pre-Flight Checklist

The destructive/confirm-tier write tools require these steps (ordinary writes need only the Write master):
1. Backup check: Ensure a hub backup exists within the last 24 hours (hub_create_backup, or any backup in hub_list_backups scope=hub_local -- scheduled backups count; the gate checks the hub's own list when this app's record is stale)
2. Inform user: Tell them what you're about to do
3. Get confirmation: Wait for explicit "yes", "confirm", or "proceed"
4. Set confirm=true: Pass the confirm parameter

### Tool-Specific Requirements

**hub_reboot** - 1-3 min downtime, all automations stop, scheduled jobs lost, radios restart. Only when user explicitly requests.

**hub_update_firmware** - Installs the hub's pending platform/firmware update, then the hub self-reboots (5-10 min full downtime). Confirm a pending update via hub_get_info (platformUpdate.available / availableVersion; null when the hub data is unreadable or neither the hub's alerts nor its latest-version check answered, then use Settings > Check for Updates in the web UI) first; backup <24h + confirm=true required to apply; poll progress with statusOnly=true. Only when user explicitly requests.

**hub_shutdown** - Powers OFF completely, requires physical restart. NOT a reboot. Only when user explicitly requests.

**hub_call_zwave (action=repair_start)** - 5-30 min duration, Z-Wave devices may be unresponsive. Best during off-peak hours. exclusion_start and node_remove unpair/disrupt devices (confirm=true).
Only run Z-Wave radio operations when the user explicitly asks for them.

**hub_call_destructive_ops** - IRREVERSIBLE / DISRUPTIVE, by `target`. target=zwave|zigbee|matter: reset unpairs EVERY device on that radio; a firmware flash can brick hardware if interrupted. target=network: disconnect_wifi/disconnect_ethernet drop that link (the hub may go unreachable). target=cloud: disable severs Alexa/Google, cloud dashboards, cloud firmware updates, and subscription features until enable restores them. Backup <24h, explicit target+action+confirm=true, never power-cycle during a flash. A reset, a device firmware abort or a Zigbee firmware update that the hub does not carry out returns success:false, with the hub's answer in `response` when the hub gave one (a request the hub answers with an HTTP error has none); hub_get_radio_details shows the radio's state.

**hub_delete_device** - MOST DESTRUCTIVE, NO UNDO. For ghost/orphaned devices and stale DB records. This server's own virtual devices are refused: use `hub_manage_virtual_device(action='delete')`.
- Call with `review: true` first (no confirm; deletes nothing): it returns `warnings` (recent activity, apps using it, the radio), `appsUsing` ([{id, label}]), `appsUsingCount`, `radio` (zwave, zigbee, matter, bluetooth or null), `parentApp` ({id, label} when an app owns the device) and `blocked` (why the delete is refused whatever you pass, else null). Review needs the Write master. Show the warnings to the user.
- Exclude a Z-Wave device first; deleting a paired node leaves a ghost. A Zigbee, Matter or Bluetooth device needs no step before: the hub's Remove dialog sends the same single request.
- When apps use the device (this MCP server's own device selection does not count), the delete is refused, naming them, unless `acknowledgeAppsUsing: true` is also passed, once the user has approved removing it from them. The list includes apps the hub's Remove dialog leaves out, such as Easy Mobile Dashboards; a dashboard the hub made itself carries `notAddedByUser: true` and needs no acknowledgement. When not every app could be checked the tool says COULD NOT CHECK and asks for `acknowledgeAppsUsing` too. There is no override when a listed app is on Protected apps, or when the check was incomplete and any other app is on it.
- A device that belongs to an app is deleted through that app (`deletedVia: parentApp`), unless the app no longer exists. It is refused when that app is on Protected apps (no override). Other devices go through the hub's force delete (`deletedVia: forceDelete`); `deleteStatus` is the hub's answer.
- A missing device id returns `success: false` before anything is sent. Success means the device no longer reads back and the hub reported no problem; otherwise it is `success: false` with `error` and `note`. `partial: true` means the hub removed the device from its Devices list only (a Z-Wave node stays in Z-Wave details until the radio marks it failed; another radio may still list the device, see hub_get_radio_details): do not retry. `outcomeUnknown: true` means the device could not be read back. A lost hub reply with the device gone is a success with a warning.
- The hub deletes a device's child devices with it. `review` lists them in `childDevices`, and an app that uses one counts like an app using the device itself (its `appsUsing` row carries `childDeviceId`), for the acknowledgement and for Protected apps.
- A Hub Mesh LINKED device (a local proxy for a peer's shared device) is UNLINKED local-only: only this hub's proxy is removed, the peer's source device is untouched. Local apps that use it need `acknowledgeAppsUsing` like any other device.
- All details logged to MCP debug logs for audit

**hub_delete_room** - Devices become unassigned (not deleted). List affected devices first with hub_get_room(roomId).
Dashboards or automations that reference the room may need updating.

**hub_delete_item (type=app|driver|library)** - Remove app instances via Hubitat UI first (apps). Change devices to different driver first (drivers). For libraries, check that no apps/drivers reference the library via #include namespace.Name before deleting -- deletion breaks any code that still includes it. Backs up the source to File Manager before deleting, and sends no delete when that backup fails: a missing app or library returns `<Type> N does not exist`, a source the hub cannot read (a missing driver reads this way) says the item may not exist, and a backup file that cannot be written says to retry once File Manager accepts writes. `itemId` is the code id (digits only). A backup of that id under an hour old is reused without a read, so a missing app then reaches the hub, which accepts the delete of a missing app, and the call reports success. A refusal whose message says the item is in use carries a note on what to remove first; a refusal with no message means the item may not exist, so check the list tool. A reply the hub does not clearly confirm returns `success:false` with `response`; check the list tool.

### hub_call_zwave (Z-Wave lifecycle action grouping + routing)

- Action groups: repair_start/repair_cancel + repair_node (network rebuild); inclusion_start/inclusion_stop + grant_keys/grant_code (S2 pairing); exclusion_start/exclusion_stop; node_refresh/node_rediscover/node_reinitialize + refresh_stats (per-node maintenance); node_replace + node_replace_stop; node_remove (failed-node removal); antenna_test_start/antenna_test_continue; smartstart_delete.
- S2 pairing payloads: grant_keys takes the granted security classes, e.g. {S2AccessControl:true, S2Authenticated:true, S2Unauthenticated:false, S0Unauthenticated:false}; grant_code (DSK confirmation) takes e.g. {accept:true, securityCode:'12345'}.
- Poll repair/operation progress with hub_get_radio_details(includeStatus=true). (repair_start duration/disruption and off-peak guidance: see the repair_start note above.)
- Related radio tools: enable/disable, region, long-range channel and the Z-Wave JS stack switch via hub_set_zwave; radio reset (unpairs every device), Z-Wave firmware flashes and the Z-Wave network restore via hub_call_destructive_ops.
- **Z-Wave JS actions** (the hub must run the Z-Wave JS stack; `zwaveJS` in hub_get_radio_details(radio='zwave')):
  - `reinterview` (nodeId): re-runs the node interview; watch `interviewComplete` / `interviewStage` on the node.
  - `link_test_start` (nodeId, linkTest={rounds default 10, intervalMs default 1000}) / `link_test_stop` (nodeId): the link reliability test. It switches the device on and off and may leave it in a different state. Read results with hub_get_radio_details(radio='zwave', nodeId=N) under `linkReliability`.
  - `cc_command` (nodeId, cc={commandClass, methodName, endpoint default 0, args}, confirm=true): sends one command-class method, as the node page's command list does. The node's command classes and methods come from hub_get_radio_details(radio='zwave', nodeId=N) `nodeDetails`. It talks to the device directly, outside the device allowlist, so it needs confirm and a recent backup.
- **Z-Wave network backup** (Z-Wave JS plus the Full Local Backup subscription; `status.zwaveLocalBackup` in hub_get_radio_details(includeStatus=true) shows `available` and `entitled`):
  1. `local_backup_create` returns a `jobId`; poll hub_get_radio_details(backupJobId=<jobId>) until `stage` is DONE.
  2. `local_backup_download` (jobId = the jobId) saves the archive to File Manager as `zwave-backup-<jobId>.tar.gz`.
  3. To bring a network in: `local_backup_import` (backupUrl, confirm=true, 8 MB max; a Hubitat backup, Z-Wave JS UI backup, archive or raw NVM file) returns an `importId`; poll its job until READY and read its `report`. Supply missing keys with `local_backup_keys` (importId = the importId, securityKeys {S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl, longRange: {S2_Authenticated, S2_AccessControl}}, each a 32-hex-digit network key, a 0x prefix stripped; other names or values are refused). Then, with the user's approval, restore with hub_call_destructive_ops(target='zwave', action='local_backup_restore', importId=..., confirm=true).

### hub_set_zigbee (configure the Zigbee radio: enable/disable, channel/power, radio settings, per-device ping)

- Idempotent config, one operation per call; read current values first with hub_get_radio_details(radio='zigbee'). Disabling the radio strands every Zigbee device and is confirm-gated (confirm=true + backup <24h).
- **Channel changes** can drop devices that do not follow the new channel (they may need re-pairing); a channel/power update returns a `warning` describing the disruption.
- **Radio settings** (rebuildOnReboot / pingInactive) MERGE over current values -- an unspecified flag is preserved, so pass only the flag you intend to change.
- **Sibling tools:** for reboot / rebuild-network / channel-scan use hub_call_zigbee; for radio reset or firmware flash use hub_call_destructive_ops.

### hub_call_destructive_ops — firmware-flash action reference

The radio firmware-flash `action` values (the bullet above summarizes these as "a firmware flash"; an interrupted flash can brick hardware — never power-cycle during one):
- `device_firmware_start` — Z-Wave device firmware OTA. Requires `nodeId` + `fileName` (`fileName` comes from hub_get_radio_details(includeFirmware=true)); optional `targetIndex` (the firmware target from `firmware.node.details`) defaults to 0, the device's main firmware.
- `device_firmware_start_available` — flash the update the hub's firmware service offers for a node. Requires `nodeId` + `updateId` (from hub_get_radio_details(includeFirmware=true, nodeId=N) `firmware.node.available`).
- `device_firmware_batch_start` / `device_firmware_batch_start_available` (Z-Wave JS) — flash several matching devices in one run: `nodeId` is the source node, `batch.nodeIds` the nodes to update (from `firmware.node.batchCandidates`), plus `fileName` (and optional `targetIndex`, default 0) or `updateId`. `batch.inactivityTimeoutSeconds` (default 600) gives up on a silent device. Follow the run in `status.zwaveFirmwareBatch` (includeStatus=true); stop it with `device_firmware_batch_abort`.
- `device_firmware_abort` — abort an in-progress Z-Wave device flash. Requires `nodeId`.
- Firmware 2.5.2 refuses device firmware updates over Remote Admin; the hub's refusal message is returned.
- `local_backup_restore` (target=zwave) — replaces the hub's Z-Wave network with an imported backup (`importId` from hub_call_zwave local_backup_import, READY with every key supplied). Z-Wave devices are unavailable while Z-Wave JS restarts; poll the returned `jobId` with hub_get_radio_details(backupJobId=...).
- `zwave_chip_firmware` — flash the hub's own Z-Wave radio chip (no extra args).
- `zigbee_firmware` — update the Zigbee radio to the latest firmware (no extra args). A hub that does not support the update refuses it, and the refusal is returned. A refused update leaves the radio on or off as it was: read it with hub_get_radio_details(radio='zigbee').

(Matter supports only `reset`, no firmware flash.)

### hub_call_matter (Matter radio: enable/disable, pair, cancel_pair, open pairing window)

- `action=pair` (the 11- or 21-digit Matter setup code, or the MT: QR payload) uses the pairing request firmware 2.5.2 introduced, which carries Wi-Fi credentials for Wi-Fi Matter devices. Without `wifiSsid` the hub's selected network is sent, as the web UI does; when that is the network the hub stores a password for, the hub's own password placeholder keeps the stored password. A network without a stored password needs `wifiPassword` (`""` for an open network), and the call is refused when the hub's network cannot be read. Firmware before 2.5.2 pairs with the setup code alone. Thread devices ignore the credentials. Read the stored network with hub_get_radio_details(radio='matter') `wifiCredentials` (the password is never returned).
- A started pairing returns its `nodeId`; poll it with hub_get_radio_details(radio='matter', nodeId=<nodeId>) and stop it with `action=cancel_pair` (nodeId). A nodeId of 0 or an `error` means the pairing did not start. Firmware before 2.5.2 pairs with the setup code alone (any Wi-Fi arguments are ignored).
- Matter requires a C-8 / C-8 Pro hub on supported firmware; the failure note repeats this.
- `action=open_pairing_window` opens a share window for a commissioned nodeId; the response carries the setup code to add that device to another fabric.
- To RESET the Matter fabric (wipes commissioning, unpairs every Matter device) use hub_call_destructive_ops(target='matter', action='reset').

### hub_set_zwave (configure the Z-Wave radio: enable/disable, region, long-range channel, Z-Wave JS stack)

- Config updates preserve the radio's other current settings: a region or long-range-channel change keeps the current `enabled` and `secureJoin` values. The hub's zwaveDetails update is a full-replacement endpoint (it takes the complete param set, not a partial patch), so the tool reads current state first and overrides only what you changed.
- Disabling the radio strands every Z-Wave device, so it is confirm-gated (confirm=true plus a hub backup <24h).
- `zwaveJs=true` switches the hub to the Z-Wave JS stack (C-5, C-7, C-8 on firmware 2.5.2+; `zwaveJSAvailable` in hub_get_radio_details(radio='zwave') says whether it is offered) and `zwaveJs=false` back to the legacy stack. The hub REBOOTS immediately, so it is confirm-gated and must be sent alone. It reads the running stack first: a hub already on the requested stack is left alone (`changed: false`), and an unreadable stack is refused, so a repeated call never reboots twice. After the reboot, `status.zwaveJs` (includeStatus=true) shows when the stack is ready and how many nodes still await their interview.
- Scope routing: for repair / inclusion (join + S2 grants) / exclusion / per-node maintenance use hub_call_zwave; for radio reset or firmware flash use hub_call_destructive_ops.

### hub_call_zigbee (non-idempotent Zigbee radio ops)
- Actions: radio_reboot (restart the Zigbee chip), rebuild_network (rebuild the mesh), channel_scan (trigger an energy scan). No confirm gate, but the Write master applies.
- rebuild_network takes time; Zigbee devices may be briefly unresponsive during the rebuild.
- Read channel_scan results with hub_get_radio_details(includeChannelScan=true).
- For enable/disable, channel, or power use hub_set_zigbee (idempotent config); for radio reset or firmware flash use hub_call_destructive_ops.


### hub_update_app (modify existing app code, and/or enable/configure OAuth)

- **Self-update guard rationale:** the tool refuses to overwrite the MCP server's own app source or OAuth unless Developer Mode is on because a bad self-update bricks the MCP loop — the server app's own OAuth backs the live `/mcp` token.
- **A self-update does not wait for the compile.** The save POST is given 20 s; the hub finishes the compile on its own (a 2.6 MB parent takes minutes, past the platform's 300 s request cap). The result then carries `status: "saving"` with `assumed: true`, and `hub_get_info.lastSelfDeploy` settles it: `status` disappears and `confirmedVersion` appears once the App Code version passes `startedVersion`; a record still saving after 20 minutes becomes `success: false`. Do not resend the update while it is saving.
- **`backup`** (default true): the current source is backed up to File Manager before the save (`hub_list_backups` scope=source). Pass `backup: false` to skip it. `importUrl` mode never takes one: the item's history lives where that URL is published. Same on hub_update_driver and hub_update_library.
- **`triggerUpdated`:** OPTIONAL post-save lifecycle refresh. Set it to the running instance appId to fire `updated()` so subscriptions, schedules and atomicState re-initialize. UI Save does NOT fire `updated()`, so this is opt-in only. It submits the instance's mainPage Done form, re-sending every input from its live settings; if those cannot be read the submit is refused so device selections are not cleared. A protected instance requires Developer Mode. On a refusal or failure the new code stays deployed: `success:true, partial:true, updatedFired:false` plus `repairHints`.
- **`oauth` param shape:** `{enabled (bool, default true), clientId?, clientSecret?, refreshSecret? (bool, regenerate the secret)}`; any other key, a quoted flag such as `"true"` or a non-string credential is refused. Omit `clientId`/`clientSecret` to preserve current values; if they are unreadable the tool refuses (`success:false`) rather than blanking them. Resulting credentials return under `result.oauth`.
- **OAuth leg:** works alone (no source mode needed) or together with a source update. If the source saved but the OAuth leg failed, the result is `success:false, partial:true`. The app's source must declare OAuth (an `oauth` block in `definition` plus `mappings`) before OAuth can be enabled.

### hub_create_app / hub_create_driver / hub_create_library (install new code; instantiate installed app code)

**hub_create_app codeAppId second-step mode** (pass the `appId` from a prior code-install `hub_create_app` call as `codeAppId` to instantiate already-installed code AND commit the install; mutually exclusive with the code-install args):
- Submits the config page's Done, firing `installed()`/`initialize()` so the instance's schedules and event subscriptions register.
- Works for apps whose first page installs with defaults.
- A required first-page input with no default blocks the auto-Done (same behavior as the Hubitat UI) -- in that case the install cannot be auto-committed.

**Code-install mode (all three tools):**
- Supply exactly one of `source`, `sourceFile` or `importUrl`. For large source, write it once with hub_write_file and pass the filename as `sourceFile`, so a retry does not re-send the whole source.
- Library source needs a `library()` block with name, namespace, author and description. The hub compiles apps and drivers on save; it does not compile-check a library until an app or driver #includes it.
- `success:true` carries the new `appId`, `driverId` or `libraryId` and `version`.
- `success:false` with the hub's error (for example a compile error) means nothing was saved. Fix the source and retry.
- hub_create_driver: send driver creates one at a time, waiting for one to finish before sending the next. To create several, use `installs[]`, which runs its entries in order.
- `success:false` saying the install is unverified, or that the request failed: the outcome is unknown. Check hub_list_apps(scope='types'), hub_list_drivers or hub_list_libraries before retrying, because saving the same definition again creates a duplicate at a new id.
- hub_create_driver bulk mode: `installs=[{source|sourceFile|importUrl}, ...]`, which cannot be combined with the single-item fields. Items run in order and continue past failures. Each item reports its own `driverId`, `success`, `version` and `error`, and the top-level `success` is true only when every item succeeded, with `partial: true` when some did and some did not. An entry with an unknown key is refused alone, before anything is saved for it. A 2026-07-28 client continues a long batch automatically, up to 8 continuation slices; one still unfinished then ends in `continuation_limit`, which names what did not run. On a 2025-11-25 client a call that stops at the time budget returns `status:"in_progress"` with `installsRemaining`; send only those again.
- Slow writes: a 2026-07-28 client continues every call automatically and can replay its retained terminal response. A 2025-11-25 client can lose the response on a transport drop while the hub still commits the write, so check the list tool before retrying. See the slow_ops section.


### hub_update_app / hub_update_driver / hub_update_library — expectedVersion (optimistic lock)

`expectedVersion` is checked before saving: the call reads the code's current version and, if it differs, posts nothing and returns `conflict:true` with `expectedVersion`, `currentVersion` and a `note`. Re-read the source, then retry with the new version. It must be a whole number: 2.9, strings and an explicit null are refused. If the current version cannot be read, a locked call or a self-update is refused before saving; a plain save with no lock can still use a recent backup's version, which the hub refuses if it is stale.

Every save carries the version, and the hub refuses one that is no longer current. So a save beaten by another save after the check also comes back `conflict:true`, and without `expectedVersion` the save uses the version this call read and fails the same way. Nothing is re-posted: re-read, reapply your change, and save again.

Overlapping saves of one item can instead fail with a collision answer: `java.sql.SQLException: Failed to update device type` for a driver, or an error that is only the compile path (`./appTargetDir/user_app_<namespace>_<name>_<id>.groovy`) for an app. These carry `retryable:true` (bulk entries too) and the source was not rejected. Wait a moment, re-read, then retry, and send saves of one item one at a time. Every other failure keeps the syntax-error note.

Every tool [[LEGACY]]except the frozen custom-rule tools [[/LEGACY]]rejects arguments outside its schema, and a gateway rejects anything beside `tool` and `args`, so a misspelled or misplaced lock fails instead of being dropped.

Use it when a read-modify-write spans turns, or when another agent may edit the same code. The source backup is still taken on a conflict. It is not taken in importUrl mode (the item's history lives where that URL is published); inline source and sourceFile updates keep it.

hub_update_driver bulk mode: `updates=[{driverId, sourceFile|source|importUrl|resave, expectedVersion?}, ...]`. It cannot be combined with the single-driver fields, including a top-level `expectedVersion`. Items run in order and continue past failures. A lock mismatch on one item gives that item `conflict:true`, and a thrown error gives `error` plus `errorClass`. The top-level `success` is true only when every item succeeded, with `partial: true` when some did and some did not. A 2026-07-28 client continues a long batch automatically, up to 8 continuation slices; one still unfinished then ends in `continuation_limit`, which names what did not run. On a 2025-11-25 client a call that stops at the time budget returns `status:"in_progress"` with `updatesRemaining`; send only those again, in the same order.

### hub_update_app / hub_update_driver / hub_update_library — source modes and large sources

- Exactly one source mode per call: `importUrl` (the hub fetches the file itself; cheapest on context), `sourceFile` (a File Manager file), inline `source` (stubs only), or `resave` (recompile the current source unchanged, entirely on-hub). `resave` and `backup` must be JSON booleans; a quoted `"false"` is refused.
- `hub_get_source(type, id)` returns the code's `version` with the source, plus `name` for an app and `name` and `namespace` for a library. The hub does not share the source of its built-in apps and drivers, so those return success:false. An ID the hub does not have returns success:false naming the list tool to find it.
- `hub_get_source` returns 30000 characters per call by default (`length` up to 64000; a larger one is cut to that); follow `nextOffset` while `hasMore`. Offsets count UTF-16 units, so most emoji take two; a pair that a chunk boundary falls in goes whole to the chunk it starts in, so `offset` and `chunkLength` can differ by one from what you asked. A source over 64000 characters is also saved whole to File Manager as `mcp-source-<app|driver|library>-<id>.groovy` and returned as `sourceFile`, ready for the update tools' `sourceFile` mode; when that save fails, `sourceFileError` says why and the source is still returned in chunks. Only the read at offset 0 writes that file, so an edit made to it survives later chunk reads. `offset` must be an integer of 0 or more and `length` one of 1 or more (whole numbers sent as decimals, like 3.0, are accepted); anything else is refused before the hub is read. An offset past the end returns an empty chunk.


### hub_get_info

Read-only diagnostics tool. Beyond the default payload (model, firmware, uptime, memory, temperature, DB size, MCP stats, security/toggle settings), it always returns three extra fields and supports two optional deep-dive flags. Use it for health checks, version lookups, or when triaging hub performance.

**Hardware identity (part of the default payload):**
- `model` — the hub HARDWARE model string (e.g. "C-7", "C-8 Pro"), read from /hub/details/json (hardwareVersion). Null if that read fails or hardwareVersion is missing or blank — never a placeholder.
- `platformHardwareId` — the raw internal platform id (e.g. "000D"). It is the same on different hub models, so it is NOT the model.

**After a reboot, and the self-deploy record:**
- Right after a reboot the hub can take a few minutes to answer its internal reads: `model` may be null, readings such as `freeMemoryKB` missing or "unavailable", and the first call may fail. When `uptimeSeconds` is under about 300, wait and read again.
- `lastSelfDeploy` (once one has run) — the last attempt to update this server's own code through its own tools (hub_update_package, hub_update_app on this app, hub_restore_backup), with `at` and `ageMs`. Check `success`/`error`; `status: "saving"` means the compile is still running, and `assumed: true` that the hub's answer was lost, so `success` is inferred until `confirmedVersion` appears or the source is read back. The previous record stays until the new attempt is recorded, so note `at` before an update and wait for a later one (hub_update_package: match its `requestId`). An update through Hubitat Package Manager or the hub UI is not recorded, so the record can be older than the running code; `mcpServerVersion` is the running version.

**Always returned (regardless of the flags below):**
- `platformUpdate` — the pending hub FIRMWARE/platform update (see the hub_update_firmware entry above, which installs it). On firmware 2.5.2.129 and later, which dropped the pending-update flag, `available` comes from the hub's PLATFORM_UPDATE_AVAILABLE alert, or from the platform's latest-version check when that alert is absent or dismissed (true only when that version is newer than the running one); it is null when the hub data is unreadable or neither answers.
- `safeMode` — whether the hub is running in Safe Mode (from /hub2/hubData; absent if /hub2/hubData was unreadable).
- `activeAlerts` — the hub's own firing alerts, each with the hub's `key` and `message` (low memory, load, database size and others); [] when none fires, "unavailable" if the hub data was unreadable. `includeHealthAlerts=true` adds the details.
- `mcpClient` — the client that sent THIS request, derived from the request itself and never stored: under `client`, the name/version/title as this request declared them (all null when it declared none), `wrapper` (computed from that name and version) true when the name is a stdio-to-HTTP bridge rather than the host app, the protocol version and, on an `initialize` call, the version the client asked for, plus the era (modern/legacy) and the source (cloud/local). `client` is null when the request carried no message that could name one, and an `error` key is present instead when the read failed.

**On a per-client access token only:** `clientAccess` -- what this token may use: `client` (the name the hub owner gave it), `readEnabled`, `writeEnabled`, `localAccessEnabled`, `cloudAccessEnabled`, and `tools` (the tools it can call right now). `recentWrites` then lists only this token's writes. A call the token may not make is refused with a message that names the client and what blocks it, so an agent can ask the hub owner for that access instead of retrying. A client token cannot read or change the MCP Rule Server app itself, and access tokens are always masked in its results.

**`includeHealthAlerts=true`** (default false): returns the hub's full health-alerts block under `healthAlerts`: `active` lists the firing alerts (the alert item keys on firmware 2.5.2.129 and later, the alert flags before that), `items` (2.5.2.129+) gives each alert's `key`, `message`, `version` and `dismissible` flag, and `details` carries the hub's full alert data and messages, including `spammyDeviceDetails` (the devices behind a too-many-events alert) when the hub's alert feed is available. Covers radio offline, backup failures, low memory, DB bloat, weak mesh, and power-loss recovery. Dismiss a dismissible alert with hub_set_system_settings(dismissAlert={key, version}). `platformUpdate` and `safeMode` are returned regardless of this flag.

**`includeSubscriptions=true`** (default false): returns the hub's Hubitat subscriptions under `subscriptions`: `hubProtect`, `remoteAdmin`, `cloudBackup`, `fullLocalBackup`, each `{active, pendingCancellation, endsAt, trialAvailable}`, plus `fullLocalBackupSupported`, `hasAvailableTrial`, `loaded` and `updatedAt`.

**`includeAppUpdate=true`** (default false): also checks GitHub for a newer MCP (Rule) Server APP version, returned under `appUpdate`. The check is ASYNCHRONOUS — the first call may return `latestVersion: 'unknown (check in progress)'`; call again in a few seconds. This is DISTINCT from `platformUpdate` (the hub's own firmware). To INSTALL a pending hub firmware update, use hub_update_firmware.

**`includeNetwork=true`** (default false): attaches the hub's network config under `network` — the READ counterpart of `hub_set_system_settings(network:...)`, reading `/hub2/networkConfiguration`. Opt-in because it adds a round-trip. Fields:
- `ipMode` — `dhcp` or `static`, or `unknown` when the hub did not report `usingStaticIP` (missing/null/non-Boolean).
- `currentWifiAddress` — the hub's current Wi-Fi IP. (The current LAN address is NOT in this block — it is the top-level `localIP` field, PII-gated — so `network` does not duplicate it.)
- `activeDnsServers` — the DNS servers in effect now (list).
- `staticIp`, `staticGateway`, `staticSubnetMask`, `staticNameServers` — the SAVED static-IP config; reported whether or not static is the active mode.
- `dhcpNameServers`, `useDNSFallover` — the saved DHCP DNS overrides.
- `ethernetAutoneg`, plus the `hasEthernet` / `hasWiFi` / `wifiDriversInstalled` capability flags.
- `wifiSsid` — the joined Wi-Fi SSID.
- `restartBonjourOnSchedule`, `hubVersion`.

**SECURITY:** the Wi-Fi password is NEVER returned — only the SSID (`wifiSsid`). The `network` block is an explicit field allowlist, so a `psk`-like key is dropped even if a future firmware returns one. On firmware without the endpoint (or an unreadable/empty/non-JSON body) `network` is a structured `{success:false, error, note}` block, not a throw.

**PII / Read master gating:** Location/PII fields (name, local IP, timezone, coordinates, zip code) are returned ONLY when the Read master is enabled; otherwise they are omitted. `includeNetwork` is reached through the same Read master.

### hub_list_modes

- Use it to get valid mode names + ids (hub-specific, e.g. Day/Night/Away) before activating/renaming/deleting a mode.

### hub_manage_mode

Create, rename, delete, or activate a hub location mode — the full mode-management surface in one tool. Modes (Day/Night/Away/…) are hub-wide states that apps and rules trigger on. Read the current modes + ids with `hub_list_modes` first.

**Actions:** `create` | `rename` | `delete` | `activate` a location mode.

- **delete** is irreversible and breaks any app/rule referencing that mode, so it requires `confirm=true` + a recent backup. The `confirm` flag (must be `true` for `action=delete`) confirms a backup <24h AND that breaking those mode references is intended. The hub also deletes the mode it is currently in. It then reports its first mode as the current one, without a mode change event, so rules that trigger on modes do not run: activate the mode you want first.
- **create / rename / activate** do NOT require confirm.
- **mode** takes an id or a name. When a mode is named like another mode's id, the id wins. The hub activates by name, so activating by id is refused while another mode has the same name: rename one first.
- **icon** (OPTIONAL, for create/rename) — a Font Awesome name, e.g. `fa-moon`, `fa-sun`.
- A create, rename or delete the hub does not refuse drops every caller's kept `hub_set_rule` or `hub_set_native_app` form page of every app (a mode selector on any page lists the modes): reopen a form in progress once the call returns.

### hub_set_mode_manager

Configure the hub's Mode Manager — select which manager runs and/or set its per-mode conditions. Mode Manager is the automation that changes the location mode automatically.

**`manager`** — which Mode Manager to activate:
- `builtIn` — the Integrated Mode Manager
- `legacy` — the legacy Mode Manager app
- `app` — a 3rd-party mode-manager app, valid only when one is installed

**`conditions`** (OPTIONAL) — per-mode automation conditions to set. Replaces the Integrated Mode Manager's per-mode condition set (`POST /modes/easyModeManager/json`). Same shape as `hub_list_modes.modeManager.easyConditions` (keyed by mode id). Read the current shape from `hub_list_modes.modeManager.easyConditions` first, then modify-then-write (read-modify-write that block).

Read state back with `hub_list_modes`.

### hub_get_hsm_status

Use this to check the security-system state or to confirm a change made via hub_set_hsm.

### hub_set_system_settings

Set hub-GLOBAL settings: hub name, time zone, location (latitude/longitude), zip code, temperature scale, admin-UI dark mode, and network config. All fields optional — pass only what changes.

**Write model:**
- `latitude`, `longitude`, `timeZone`, `zipCode`, `temperatureScale` (plus `hubName`) are written together via ONE granular endpoint that read-merges the current values, so omitted fields keep their current value.
- `darkMode` and the network legs are each applied via SEPARATE setters, with NO read-back of the current value. `darkMode` is applied via `/hub/applyDarkMode`.
- `dismissAlert={key, version?}` dismisses one hub alert (firmware 2.5.2.129+, via `/hub/dismissAlert`). Take `key` and `version` (only when the item has one) from `hub_get_info(includeHealthAlerts=true)` `healthAlerts.items`; only items with `dismissible: true` can be dismissed. No confirm needed.
- Read back applied values with `hub_get_info`.

**Safety gating:**
- Changing `timeZone` REBOOTS the hub (1-3 min downtime).
- Any `network` change can DISCONNECT the hub.
- `timeZone` and `network` changes therefore require `confirm=true` plus a backup <24h. All other fields need only the Write master (no confirm). The `confirm` parameter (must be `true`) confirms a backup <24h exists and that the disruption is intended.

**Network config (`network` object):**
- All sub-fields optional; only the legs you provide are applied, in order — IP mode → Ethernet autoneg → WiFi — and the sequence is NOT atomic, so a mid-sequence failure leaves the earlier legs applied (see the `applied` array in the response).
- `ipMode='static'` requires `address` + `netmask` + `gateway` (`nameserver` optional).
- `ipMode='dhcp'` uses `nameserver` + `useDNSFallover`.
- `ethernetAutoneg` toggles Ethernet autonegotiation.
- `wifiSsid` (+ `wifiPassword`) joins a WiFi network.

**Parameter examples / formats:**
- `timeZone` — IANA time zone ID, e.g. `America/New_York`. Changing it reboots the hub — requires `confirm=true` + a recent backup.
- `latitude` — decimal degrees, e.g. `40.7128`.
- `longitude` — decimal degrees, e.g. `-74.006`.
- `zipCode` — postal/zip code, e.g. `10001`.
- `temperatureScale` — `F` or `C`.

### hub_update_firmware

Uses the hub's own cloud-update path (`/hub/cloud/checkForUpdate` + `/hub/cloud/updatePlatform`).

On apply, the `available` field returns the checkForUpdate payload: `version`, `upgrade`, `status`, `releaseNotesUrl`, `beta`, `hubCount`. The hub owner's account email that the check also returns is dropped.

Poll install progress with `statusOnly=true` (`status` is IDLE when none is running); the endpoint goes dark during the reboot, then confirm the new `firmwareVersion` via `hub_get_info`.


### hub_update_mcp_settings

**`selectedDevices` — the MCP device-access scope.** Pass `{"mode":"replace"|"add"|"remove", "ids":[<device id strings>], "allowEmpty":<bool>}` -- or a bare array as shorthand for replace (`{"selectedDevices":["42","108"]}` == `{mode:"replace", ids:["42","108"]}`).

- `replace` sets the authorized set to exactly `ids`.
- `add` unions `ids` with the current set (safest for "grant one device" -- no need to re-enumerate the whole list).
- `remove` subtracts `ids`.

For replace/add every id is validated against the full hub device list (discover ids via `hub_list_devices(scope='all')`, each carries an `mcpAuthorized` flag) -- one unknown id rejects the whole batch and nothing is written; `remove` does not validate (removing an absent/since-deleted id is a no-op). Refuses to empty the scope unless `allowEmpty:true`.

If the hub's Devices page cannot be read while validating a `replace` or `add`, the call returns an error and nothing is written; retry later. An empty scope still leaves MCP-managed virtual devices reachable. On success the response carries `selectedDevices: {mode, authorizedDeviceIds, authorizedCount, added, removed}`.

**`enableLocalAccess` / `enableCloudAccess`** -- allow requests over the LAN endpoint / the Hubitat cloud endpoint (both ON by default). A disabled endpoint answers HTTP 403 to every request, even with a valid token; turning it back on restores access with the same token and URL. A call cannot turn off the connection it arrived on (that would lock the caller out) -- switch it off from the other connection or the app page on the hub. `hub_get_info` reports both as `localAccessEnabled` / `cloudAccessEnabled`.

**`backupBeforeRuleEdits` / `backupEveryRuleWrite`** -- when an edit to a native rule or other classic app takes a snapshot first. `backupBeforeRuleEdits` (default ON) takes one fresh snapshot per edit batch or form workflow of a Rule Machine rule or Button Rule; any other classic app reuses its snapshot from the last hour, and restoring that one also undoes the edits made since. `backupEveryRuleWrite` (default OFF) gives those apps a fresh snapshot for every update or form workflow too; the steps within one still share its first snapshot.

**`clientToken`** (instead of `settings`) -- manage per-client access tokens, the same operations as Advanced > Per-client access tokens on the app page. `{action: "list"}` returns every client with its `clientId`, `label`, `token` and `access`. `{action: "create", label, access?}` issues a token (firmware 2.5.2+; the label is 1-40 characters, no comma, unused) that starts with every grantable tool on, applies `access` if given, and returns the token plus its `localUrl` / `cloudUrl` (those carry the token in the query string, which proxies and client logs can record; where the client supports it, send the token as an `Authorization: Bearer` header instead, which both endpoints accept). `{action: "update", clientId, access}` changes a client's access, `{action: "rotate", clientId}` issues it a new token (the old one is refused at once) and `{action: "revoke", clientId}` removes it. `list` also reports `untrackedTokens`, tokens the hub accepts that belong to no client (left by two token changes racing); they are refused, and `{action: "revokeUntracked"}` revokes them. With `redactAccessTokens` on, every token this returns is masked. `access` takes any of `tools` (a list of tool names, or `"all"`; the main-token-only tools cannot be granted, and `hub_get_tool_guide` / `hub_search_tools` are always included), `read`, `write`, `local`, `cloud` (booleans; they can only narrow the main-page settings) and `toolNumber` (`main`, `none` or a digit). A bad `access` map is refused before anything changes. Only the main token reaches this tool, so the tokens it returns give nothing the caller lacks; treat them as secrets all the same.

**Which settings.** Every setting on the app's main and Advanced pages can be written, with the type, range and options the page gives it, except these, which stay UI-only:
- `enableWrite` -- would disable this tool's own write path mid-session.
- `enableDeveloperMode` -- lockout protection; must stay UI-only to disable.
- `disabled_tools` / `disabled_gateways` -- could self-disable this tool.
- `protectedAppIds`, `additionalAllowedOrigins` -- protections an agent must not weaken.

A setting the page shows only while another is on (`hubToolNumber` under `enableHubToolNumber`) is accepted once that one is on.

**Schema refresh / reconnect.** Changing `enableRead`, [[LEGACY]]`enableCustomRuleEngine`, `enableCustomRuleReadOnly`, [[/LEGACY]]`useGateways` or the tool-name digit reshapes `tools/list`; changing `selectedDevices` changes which devices are visible. So MCP clients may need to reconnect to refresh cached schemas / device visibility.

**Gating.** Requires Developer Mode, which is the "Enable Developer Mode Tools" toggle (default OFF, can only be turned off in the Hubitat UI). It also requires the Write master, `confirm=true` and a backup <24h. Each successful write is logged at WARN for audit. On "Developer Mode tools are disabled", direct the user to that toggle in the MCP app settings. A key that is not a setting on those pages is refused with the list of settings.

### hub_get_hub_mesh

Reads `/hub2/hubMeshJson` — Hub Mesh is Hubitat's hub-to-hub DEVICE/VARIABLE sharing between hubs on the same LAN, NOT the Z-Wave/Zigbee radio mesh (that is `hub_get_radio_details`). Every key comes back as the hub names it, except the token and the two counts below. Main keys:

- `hubMeshEnabled`, `fullRefreshInterval` (seconds; 0 = never), `alwaysFetchOnFullRefresh` (null when the hub did not answer that read).
- `hubList` — the peer hubs: `hubId` (a UUID), `name`, `ipAddress`, `active`, `offline`, `lastActive`, `deviceIds`, `hubVarNames`, and `warning` when the hub flags one (e.g. a missing mesh token).
- `modeHubId` — the peer whose location modes this hub follows; `'none'` = this hub's own local modes. Round-trips into `hub_update_hub_mesh(modeHubId)`. `modeHubName` is that peer's name as the hub reports it.
- `sharedDevices` (this hub's devices shared INTO the mesh), `localLinkedDevices` (peer devices linked ONTO this hub), `availableLinkedDevices` (peer shared devices: `hubId`, `hubName`, `deviceId`, `deviceDisplayName`, `linkedLocally`), and the hub-variable analogues `sharedHubVariables` / `localLinkedHubVariables` / `availableLinkedHubVariables`.
- `migrationSourceHubs` / `migrationDestinationHubs` — the `{id, name}` choices for `hub_update_hub_mesh(migrateLinkedDevices)`.
- `privateDeviceCount` / `localHubVariableCount` replace the hub's `privateDevices` / `localHubVariables` lists, which can run to hundreds of rows; read the full lists with `hub_list_devices` / `hub_list_variables`.
- `hubMeshToken` — this hub's own mesh auth token, returned ONLY with `includeToken: true` (a credential; a peer needs it when this hub has UI login security).

`cursor` pages the six shared/linked lists together, 50 rows of each per page: pass `""` first, then each `nextCursor`. The settings and hub lists come back on every page. Omit it to get everything.

When the hub cannot be read the call returns `success:false`; retry shortly.

### hub_update_hub_mesh

PATCH-like write over Hub Mesh's hub-level settings and maintenance actions. Every parameter is optional; validation fires before any change, and each applied field is echoed in `applied` (a mid-way failure returns `success:false` with `applied` carrying what already committed). Legs, in apply order:

- `enabled` → `/hub/advanced/enableHubMesh|disableHubMesh`. ⚠️ Takes effect only after a hub REBOOT (`hub_reboot`); the tool never reboots on its own.
- `fullRefreshInterval` → `/device/setHubMeshFullRefreshInterval/<s>`; a whole number of seconds, 0 = never. The hub's own page offers 0, 120, 300 and 3600. The hub moves a value outside its own range to the nearest one it accepts; the tool reads the interval back, and the `note` says so when the hub stored another number.
- `alwaysFetchOnFullRefresh` → `/hub/advanced/enableHubMeshAlwaysFetchOnFullRefresh|disableHubMeshAlwaysFetchOnFullRefresh`: the hub's "always fetch on full refresh" switch. It is on no hub page and Hubitat does not document it; by its name, each full sync fetches every linked item again instead of only what changed. Read back to confirm the change, and shown by `hub_get_hub_mesh`.
- `modeHubId` → `/device/followModes/<hubId|none>`; a peer `hubId` from `hub_get_hub_mesh` `hubList[]` (any other id is refused), or `'none'` for local modes.
- `peerHubId` + `peerToken` (TOGETHER) → `POST /device/setHubMeshToken`; stores that peer's mesh token here (`peerHubId` must be in `hubList[]`), needed when the peer has UI login security. Read the token on the PEER via its own `hub_get_hub_mesh(includeToken=true)`. A peer that has none yet answers `No token defined yet`, which is refused here: run `regenerateToken` on that peer first. Any answer other than the hub's plain confirmation is a failure with the store unconfirmed: check the `warning` in that peer's `hubList[]` row on THIS hub before retrying.
- `refreshNow: true` → `/device/hubMeshFullRefreshNow`: start a full sync now.
- `reconnect: true` → `/device/hubMeshReconnect`: reconnect the mesh links; current connections drop briefly.
- `migrateLinkedDevices: {sourceHubId, targetHubId}` (needs `confirm: true` and a hub backup under 24 hours old) → `/device/migrateAllLinkedDevices`: repoints every device linked from the source hub to the target hub, including devices not selected in the MCP app. ⚠️ Use it only after restoring the source hub's backup onto the target hub, which is what the hub's own page says; a target without those devices would leave the links pointing at nothing it has. Ids come from `hub_get_hub_mesh` `migrationSourceHubs[].id` / `migrationDestinationHubs[].id`; an id missing from those lists is refused before any change, because the hub itself answers success for a hub it does not know. The hub's own error text comes back as `success:false`.
- `regenerateToken: true` (needs `confirm: true` and a hub backup under 24 hours old) → `/device/generateHubMeshToken`: a new token for THIS hub, read back to confirm that it changed. Every peer that stored the old token loses access until it is given the new one: read it with `hub_get_hub_mesh(includeToken=true)` and store it on each peer with that peer's `hub_update_hub_mesh(peerHubId, peerToken)`.

`refreshNow`, `reconnect` and `regenerateToken` take only `true`; omit them otherwise. `refreshNow` and `reconnect` are refused while Hub Mesh is off, because the hub answers ok to both even then. Writes are sent one at a time. Hubs on the same LAN find each other once Hub Mesh is on in both. A peer that is not found (another subnet) can only be added by IP address outside this tool, with the hub's `/hub/advanced/setInitialHubMeshPeers?<ip>`. Per-DEVICE sharing is `hub_update_device` (`fields.meshEnabled`), not this tool; `fields.meshFullSync` there applies to a LINKED device (with Hub Mesh refresh enabled), keeping the local proxy synced on the periodic refresh.

### Per-device and per-variable Hub Mesh linking & sharing

The hub-LEVEL settings above are `hub_update_hub_mesh`; the per-entity share/link operations are folded into the device and variable tools (no dedicated tools):

- **Share a device** into the mesh: `hub_update_device(deviceId, fields={meshEnabled: true|false}, confirm=true)`. Its full reference is `hub_get_tool_guide(section='update_device')`.
- **Link a device** a peer shares: `hub_create_device(meshSourceHubId, meshSourceDeviceId, confirm=true)` — pair from `hub_get_hub_mesh` `availableLinkedDevices[]`. On the resulting LINKED device, `hub_update_device(fields={meshFullSync: true}, confirm=true)` (requires Hub Mesh refresh enabled) keeps the local proxy synced on the periodic refresh.
- **Unlink a device**: `hub_delete_device(deviceId, confirm=true)` removes only the local proxy. When local apps use it, the call is refused until `acknowledgeAppsUsing=true` is also passed.
- **Share a variable**: `hub_set_variable(name, meshShared=true|false)` (hub variables only).
- **Link a variable** a peer shares: `hub_create_variable(meshSourceHubId, meshSourceName, confirm=true)` — pair from `hub_get_hub_mesh` `availableLinkedHubVariables[]`. The variable references are in `hub_get_tool_guide(section='variables')`.
- **Unlink a variable**: `hub_delete_variable(name, confirm=true)` on the linked variable (its DECORATED `"<var> on <peer>"` name) — removes only the local copy, peer untouched; needs `force=true` when a real local app uses it OR when that use can't be confirmed (`inUseByApps` true or unreadable), not when `inUseByApps` is confirmed false, unless an app uses its connector device or that use cannot be read. Teardown order: unlink on the linking hub(s) first, THEN unshare on the owner (unsharing first strands the linked copies). Full reference in `hub_get_tool_guide(section='variables')`.

The `createLinked` GET returns 200 with an empty body even when nothing links, so the link tools read mesh state back: a confirmed non-link (the source still shows `linkedLocally:false` in `hub_get_hub_mesh`) returns a FAILURE, not a soft warning; only an unreadable mesh list warns. A no-op is usually transient — the mesh takes time to re-establish a peer connection after that peer reboots/updates and briefly no-ops during that window, then clears — so wait and retry. If it persists, confirm the peer is online in `hub_get_hub_mesh` `hubList[]` (`offline:false`, `warning:null`) and that this hub holds its mesh token (store it with `hub_update_hub_mesh(peerHubId, peerToken)`, read from the peer's OWN `hub_get_hub_mesh(includeToken=true)`).

### hub_update_package

Deploys every declared library bundle + app from the manifest at `ref`, saving the running self app LAST (its recompile can drop the response). Does NOT touch app instances, undeclared drivers, or anything outside this package's manifest.

**Built-app manifests:** when the manifest at `ref` declares no bundle and its apps live on the `bundle-artifacts` branch, each app is installed from that ref's build (`shas/<sha>/` for a full commit SHA, `branches/<ref>/` otherwise) after its byte count is checked against the `.size` marker, before any write. Only `ref=main` may fall back to the manifest's own location; any other ref without a build is refused.

**Brick-safe:** if ANYTHING before the self app save fails (app/manifest fetch, an unresolved app class, a bundle install, a non-self app), it aborts BEFORE touching the self app -- the running server is left exactly as-is and still updatable via hub_update_app, the always-available escape hatch. Self-modification is gated by this tool's own enableDeveloperMode check (it saves the Apps Code class itself rather than calling hub_update_app, so that tool's self-update guard does not apply here).

**Why an unmerged PR installs:** plain Hubitat Package Manager Repair reads only the PUBLISHED manifest, so it can't reach an unmerged PR's artifacts. This tool instead anchors to `packageManifest.json` AT `ref`.

**Upgrading from 4.6.0 or earlier:** that version's tool refuses any ref whose manifest declares no bundle (`bundle_required_but_undeclared`), which is every ref from 4.7 on. Update through HPM once; this tool deploys any ref from then on.

**Developer Mode visibility:** when Developer Mode is off the tool is hidden from `tools/list` entirely (catalog-hidden, not merely runtime-refused).

**`baseUrl`:** per-call source URLs are built as `<baseUrl>/<ref>/<path>` (`baseUrl` carries no trailing slash, no ref/path). It exists to point at forks / CI branches on a different remote.

**Gating and dry run.** A top-level tool, not inside any gateway. It requires Developer Mode, the Write master, `confirm=true` and a backup <24h. `dryRun=true` fetches and parses the manifest and returns the plan (`plannedBundles`, then `plannedApps` with the self app last) with zero writes, and it needs no `confirm` or backup.

### hub_update_mcp_settings — bypassDeviceAllowlist (DANGEROUS escape hatch)

`bypassDeviceAllowlist` (bool, default OFF) removes the device-selection boundary when enabled. Device reads, commands, configuration writes, inventory, health checks, dependent lookups, swaps and replacements use native hub endpoints. With bypass OFF, access is limited to selected devices plus MCP-owned children. With bypass ON, these operations can reach any existing device; the Read/Write masters, confirmations and operation-specific eligibility checks still apply. MCP-owned virtual inventory remains ownership-scoped. Hub logs, including device-filtered logs, remain readable regardless of device selection or bypass; the Read master still applies. Explicit scope=all inventory and existing administrative force-delete operations retain their documented broader scope. Its effect is independent of Developer Mode. On firmware older than 2.5.0, native device operations use the MCP app's Hub Security credentials when Hub Security is enabled. On 2.5.0 and later no credentials are involved -- an app's loopback requests are exempt from the hub login. Native attribute discovery contains reported current states, including their available types and values; unset or cleared attributes can be absent. An explicit missing-attribute read returns null with neverReported, and polling may time out instead of rejecting an unknown name. A command with waitFor can therefore execute before a mistyped attribute times out. Supported-command and argument validation still run before command execution. Attribute discovery is reported-state only on EVERY path (selected devices included): `attributes` in list/detail reads and `declaredAttributes` in details mode carry current states, and an attribute the driver declares but has never set is absent, not unsupported (`attributeCoverage.declarationsComplete: false` says so in-band). Attribute values keep the driver-declared type: an attribute whose native record carries `dataType: NUMBER` is a JSON number, every other value is a string, and the type is stable per attribute; the `hubitat://context` and `hubitat://context-summary` resources are served from one bulk hub read and carry string values without unit suffixes. Whole-population reads -- the two context resources and every `hub_list_devices` filter -- come from that single bulk read, never one native read per device; there is no per-device fallback, so a device the Devices page does not list is absent from those results. A Devices-page read that fails returns a structured retry error from `hub_list_devices` (no per-device fallback). In `format='detailed'`, a listed device whose own detail read fails stays in the list with `metadataUnavailable: true` and the response carries `partial: true`. Swap and replace both verify a bypass-only id against native metadata before any native request.[[LEGACY]] The legacy custom-rule engine keeps its own selection-only device references; bypass does not extend to it.[[/LEGACY]]

**selectedDevices** is the MCP device-access scope. Pass {"mode":"replace"|"add"|"remove", "ids":[<device id strings>], "allowEmpty":<bool>} -- or a bare array as shorthand for replace ({"selectedDevices":["42","108"]} == {mode:"replace", ids:["42","108"]}). 'replace' sets the authorized set to exactly ids; 'add' unions ids with the current set (safest for "grant one device" -- no need to re-enumerate the whole list); 'remove' subtracts ids. For replace/add every id is validated against the full hub device list (discover ids via hub_list_devices(scope='all'), each carries an mcpAuthorized flag) -- one unknown id rejects the whole batch and nothing is written; 'remove' does not validate (removing an absent/since-deleted id is a no-op). Refuses to empty the scope unless allowEmpty:true.

**UI-only settings** (hub_update_mcp_settings refuses them): enableWrite (would disable this tool's own write path mid-session), enableDeveloperMode (lockout protection -- must stay UI-only to disable), disabled_tools/disabled_gateways (could self-disable this tool), protectedAppIds and additionalAllowedOrigins (protections an agent must not weaken).
''',

        hub_admin_write_devices: _deviceWriteGuideSection(),

        virtual_devices: '''## Virtual Device Types

`deviceType` is the exact name of one of the hub's built-in virtual drivers: the system drivers whose name starts with `Virtual ` (Virtual Switch, Virtual Button, Virtual Contact Sensor, Virtual Motion Sensor, Virtual Dimmer, Virtual Omni Sensor and more; the set depends on the firmware). The tool reads that list when it creates a device, and an unknown name is refused with the hub's full list. hub_list_drivers(include='all', nameFilter='virtual') also lists them; a user-installed driver in that list goes through `customDriver`.

### Custom drivers

Use `customDriver={namespace, name}` instead of `deviceType` to instantiate any user-installed driver:
- `namespace` and `name` must match exactly as the driver is registered on the hub
- Use `hub_read_apps_code(tool="hub_list_drivers")` to discover installed driver namespace + name values
- Mutually exclusive with `deviceType` -- supply exactly one
- On failure, the tool surfaces an `IllegalArgumentException` with a `hub_list_drivers` hint

MCP-managed virtual devices:
- Auto-accessible to all MCP tools without manual selection
- Appear in Hubitat UI for Maker API, Dashboard, Rule Machine
- Use hub_manage_virtual_device(action="delete") to remove (not hub_delete_device)

### hub_manage_virtual_device

**Partial virtual results:** `success: true, partialSuccess: true` means a created device or some inventory entries are usable, but native metadata or namespace verification is incomplete. Inspect the warnings and unreadable device IDs. A created ID/DNI already exists: repair or re-read it rather than creating another device. An entirely unreadable inventory returns `success: false, isError: true`; a partial inventory must not be treated as complete.

**action="create" — `deviceType` vs `customDriver`:** Supplying both is an error, including a blank/whitespace `deviceType` supplied alongside `customDriver`.

**action="create" response shape:**
`{success, message, tips, device: {id, name, label, deviceNetworkId, driverNamespace, driverType, typeName (deprecated alias for driverType -- prefer driverType), capabilities, commands, attributes}}`

**action="create" error surfaces:**
- A `deviceType` the hub does not list as a built-in virtual driver is refused before anything is created, with the hub's names.
- A listed built-in driver the hub then fails to create, or a driver list it cannot read, returns `success: false` with `error` and `note`; `outcomeUnknown: true` means check `hub_list_devices(scope='owned')` before retrying.
- `customDriver` not-found surfaces as an `isError` validation result with a `hub_list_drivers` hint.

**`customDriver` object:** Both fields (`namespace`, `name`) are required, e.g. `{namespace: 'level99-vesync', name: 'Levoit Classic 200S Humidifier'}`.

**action="delete":** `deviceNetworkId` is required; find it with `hub_list_devices(scope='owned')`. The hub removes the device from every app that uses it and deletes any child devices it has, so the delete is refused when an app using it or a child, other than this server, is on Protected apps. When the apps cannot be checked, it is refused if an app other than this server is protected; otherwise it goes ahead with a warning.

**action="delete" response shape:**
`{success, deviceId, deviceNetworkId, deviceLabel, message}`, plus `appsUsing` (the apps that used the device) and `warnings` when they apply; on failure `error` and `note` replace `message`.

**Virtual inventory (`hub_list_devices(scope='owned')`):** the devices this app created, in the ordinary `hub_list_devices` record shape (`mcpManaged: true`). `format='detailed'` adds `driverNamespace`: the namespace saved at create time, or the native driver namespace when none was saved. Create returns `attributes` as a list of `{name, value}`.

''',

        update_device: '''## Device inspection and updates

Call `hub_get_device(deviceId=..., mode="configuration")` before an update. `editableFields` has one entry per `fields` name: its `name`, `type`, `minimum`/`maximum` for integers, `options` (or an `optionsReference` lookup, which may be paged: follow its `nextCursor`, or narrow it with `nameFilter` where the tool takes one) where the page offers choices, the current `value`, `writable` with a `reason` when this device does not offer it, and `requiresConfirmation` when it needs confirm=true. An unset field and one saved as null both read `value: null`. `preferences` lists the driver's declared preferences with type, options, range, default and saved value; `valueStatus` tells `stored` from `unset`, and a driver default does not prove the setting was saved. `deviceInfo` carries the driver identity; `preferenceRead` and `deviceInfoRead` give each read's status. Use `mode="details"` with optional `sections` for wider inspection.

Details mode does not inline event or log history; it points to the read tools for them. With Hide passwords and credentials on (the default), password preferences and credential-named values read `***redacted (password)***` (a toggle preference reads as stored). So do a URL query, matrix (`;`) or fragment (`#`) parameter whose name looks like a credential as a setting name would (a bare `key` or a hardware pin such as `led_pin` does not) and the password in a URL's `user:password@` part (one holding a raw `/` cannot be told from the path and is not masked), inside any value; a URL's `access_token=` or `accessToken=` follows Hide access tokens instead. This holds in every mode, in device, app and location event rows, in hub_list_devices states, notes and the context summary, in `waitFor.finalValue`, and in hub_update_device's results. A device's name and label are not values: they are shown as stored everywhere, hub_update_device's `device` field included. A hub_update_device change or read-back error that shows a masked value, a whole credential-named one included, says `secret parts masked`. hub_update_device refuses a field, data value or preference that contains a redaction marker (either marker). Missing or unrecognized native data is reported as partial or unavailable. It never proves the device has no settings. `driverSource` gives a ready hub_get_source call when a user driver resolves to exactly one driver. Otherwise it gives the hub_list_drivers lookup and the reason. Built-in driver source is not available. Driver source can show more declarations, but it never shows the device's saved preference values. Every mode is read-only (it is also in hub_read_devices), and device authorization still applies.

For smaller expanded reads, pass `fields=[]` to discover `availableFields`, then select exact names. Configuration selection applies to preference names, editable property names and device-info keys. Details selection applies to section keys; attributes also accepts an individual attribute name. Commands and jobs use the row indices returned by `availableFields`, so duplicate or unnamed rows remain selectable. Omitting `fields` retains the full selected sections.
Examples: `fields=["txtEnable"]` in configuration mode, or `sections=["state"], fields=["lastRefresh"]` in details mode.

If even one selected value exceeds the response budget, the tool returns `contentFormat="json-fragment"`, a `content` string (`contentText` for ChatGPT) and `nextCursor`. Repeat the same read with that cursor, concatenate the fragments in order, then parse the joined JSON. Pages retain the original redacted snapshot despite later telemetry changes. Continue within five minutes with the same device, mode, sections and fields. Expiry, eviction or a server reload requires restarting without cursor. At most eight snapshots and 2,097,152 characters of serialized JSON are retained in memory; select fewer fields if the budget is exceeded. Device authorization is checked on every page.

`hub_update_device(deviceId, fields={...}, preferences={...}, confirm?)` saves the way the device page does, one save per page section, then reads the device back once and reports each field in `changes`, `unchanged` (it already had the requested value) or `errors`. A value whose JSON passes 1,000 characters is reported by length instead of echoed: `newValueLength` / `oldValueLength`, or `valueLength` inside a preference's `newValue`. With `note: secret parts masked`, that is the masked text's length, not the length sent. A request with many values can still be too large to answer (see Response-size guard in `performance`): `changes` is then left out, so read the device back. Put `bestPracticeKey` beside them when mandatory best-practice acknowledgment is enabled. The whole request is checked before anything is written; a field the device does not offer (configuration reports `writable:false` with a `reason`) is refused.

- **Device Info save** (one request for all of these): `label`, `name`, `deviceNetworkId`, `room` (text matches a name, else an id; a number is an id; `""` clears), `tags` (replaces the set; `[]` clears), `notes`, `defaultIcon` (`""` clears), `maxEvents`/`maxStates` (1-2000), `spammyThreshold` (100-2000), `deviceTypeId`, `zigbeeId`, `dashboardIds` (the legacy Hubitat Dashboards that list this device; replaces the set; an Easy Dashboard picks its devices with `hub_update_dashboard` `deviceIds`), `meshEnabled`, `meshFullSync`. The hub rebuilds the device from this save, so every current value is sent with the change.
- **Preferences save** (one request): `preferences`, `showOnHome`, `defaultCurrentState` (`""` selects None), `retryEnabled`. It runs the driver's `updated()`, as the page's Save Preferences does; settings that are not named keep their values.
- `homeKitEnabled`, `amazonAlexaEnabled`, `googleHomeEnabled` go to the assistant integrations; a refusal names the integration's reason. `enabled` enables or disables the device. `dataValues` sets Data entries through the driver's `updateDataValue`.

`requiresConfirmation` fields (driver, network and Zigbee IDs, dashboards, Hub Mesh, assistants) need `confirm=true` and a backup under 24 hours old.

**Preferences format:** a value of the declared type, e.g. `{"pollInterval": 30, "debugLogging": true}`; `{"type": ..., "value": ...}` is also accepted when the type matches. Unknown names are refused. A multi-select enum takes a list. Clearing an optional preference needs `{"clear": true}`; null, blank strings and empty lists are refused, and required preferences cannot be cleared. If an unset enum reports `multiple: null`, check `driverSource` or metadata read before clearing and send `{"value": [...], "multiple": true}` (or `false`); its selection cardinality is never guessed.

### Hub Mesh: sharing, linking, and unlinking devices

Hub Mesh shares devices between Hubitat hubs on the same LAN (not the Z-Wave/Zigbee radio mesh). Three device operations, split across tools:

- **Share / unshare** one of THIS hub's devices into the mesh: `hub_update_device(deviceId, fields={meshEnabled: true|false}, confirm=true)`. No dedicated tool — it is a device property. (`meshFullSync` is NOT a share flag: it applies to a LINKED device, below.)
- **Link** a device a PEER hub shares onto this hub: `hub_create_device(meshSourceHubId, meshSourceDeviceId, confirm=true)` — the pair comes from `hub_get_hub_mesh` `availableLinkedDevices[]` (`hubId` + `deviceId`). The result carries the new local `deviceId` (resolved by a `localLinkedDevices` diff). On that resulting linked device, `hub_update_device(fields={meshFullSync: true}, confirm=true)` (requires Hub Mesh refresh enabled) keeps the local proxy synced on the periodic refresh. Linking a device already linked here returns `success` with `alreadyLinked:true` (no fresh link is issued). The `createLinked` GET returns 200 with an empty body even when nothing actually links, so the tool reads mesh state back and keys on the source: if the device links (it drops out of `availableLinkedDevices[]` or its row flips `linkedLocally:true`) you get `success` with the new id; if it stays present with `linkedLocally:false` (a confirmed silent no-op) you get a `success:false` FAILURE, NOT a soft warning; only an unreadable mesh list is a warn-not-fail. A no-op is usually transient — Hub Mesh takes time to re-establish a peer connection after that peer reboots or updates and a link briefly no-ops during that window before clearing itself — so wait and retry. If it persists, confirm the peer is online in `hub_get_hub_mesh` `hubList[]` (`offline:false`, `warning:null`) and that this hub holds its mesh token (store it with `hub_update_hub_mesh(peerHubId, peerToken)`, read from the peer's OWN `hub_get_hub_mesh(includeToken=true)`).
- **Unlink** a linked device: `hub_delete_device(deviceId, confirm=true)`. This removes ONLY the local proxy; the source device on the peer hub is untouched. When local apps use the linked device (`appsUsing`), they will break, so the call is refused until `acknowledgeAppsUsing=true` is also passed.

Read the current mesh state (shared/linked/available lists, per-device `appsUsing`) with `hub_get_hub_mesh`; the hub-level mesh settings are in `hub_update_hub_mesh`.
''',

        rules: '''## Rule Structure Reference

NOTE: this section describes the LEGACY custom MCP rule engine (custom_* tools). Native Rule Machine rules use set_rule_reference; their native field contracts differ.

### Rule JSON Structure
{"name": "Rule name", "description": "Optional", "enabled": true, "triggers": [...], "conditions": [...], "conditionLogic": "all|any", "actions": [...]}

### Triggers
- device_event: {"type":"device_event","deviceId":"id","attribute":"switch","value":"on","operator":"equals"} — supports duration (seconds) for debouncing, multi-device via deviceIds array with matchMode any/all
- Multi-device: {"type":"device_event","deviceIds":["id1","id2"],"attribute":"switch","value":"on","matchMode":"all"}
- button_event: {"type":"button_event","deviceId":"id","action":"pushed|held|doubleTapped","buttonNumber":1}
- time: {"type":"time","time":"08:30"} or {"type":"time","sunrise":true,"offset":30} or {"type":"time","sunset":true,"offset":-15} — offset in minutes (positive=after, negative=before)
- sunrise / sunset / sun: standalone trigger-`type` shortcuts that normalize to a time trigger (normalizeTrigger maps "sun" to a time trigger); equivalent to the canonical {"type":"time","sunrise":true} form above
- periodic: {"type":"periodic","interval":5,"unit":"minutes|hours|days"}
- mode_change: {"type":"mode_change","fromMode":"Away","toMode":"Home"} — both optional
- hsm_change: {"type":"hsm_change","status":"armedAway|armedHome|armedNight|disarmed|intrusion"} — optional

### Conditions
- device_state: Current device attribute value
- device_was: Device was in state for X seconds
- time_range: Time window (supports sunrise/sunset)
- mode: Current location mode
- variable: Hub variable value
- days_of_week: Specific days
- sun_position: Sun above/below horizon
- hsm_status: Current HSM state
- presence: Presence sensor state (deviceId + status: present|not present)
- lock: Lock state (deviceId + status: locked|unlocked)
- thermostat_mode: Thermostat mode (deviceId + mode: auto|cool|heat|off|emergency heat)
- thermostat_state: Thermostat operating state (deviceId + state: idle|heating|cooling|fan only|pending heat|pending cool)
- illuminance: Illuminance threshold (deviceId + operator + value)
- power: Power-meter threshold (deviceId + operator + value)

### Actions
- device_command: Send command to device
- toggle_device: Toggle device state
- activate_scene: Activate a scene
- set_variable/set_local_variable: Set variable value
- set_mode: Change location mode
- set_hsm: Change HSM state
- delay: Wait with optional ID for targeted cancel via cancel_delayed
- if_then_else: Conditional logic within actions
- cancel_delayed: Cancel pending delayed actions by ID
- repeat: Loop actions N times or until condition
- stop: Stop rule execution
- log: Log message to MCP debug logs
- set_thermostat: Set mode/setpoints/fan
- http_request: GET/POST to URL
- speak: TTS with optional volume
- comment: Documentation only, not executed
- set_valve: Open/close valve
- set_fan_speed: Set fan to low/medium/high/auto
- set_shade: Open/close/position shade
- set_level: Set dimmer level — {deviceId, level (0-100)}
- set_color: Set color via hue/saturation/level — {deviceId, hue (0-100), saturation (0-100), level (0-100, optional)}
- set_color_temperature: Set color temperature — {deviceId, temperature (Kelvin)}
- lock / unlock: Lock or unlock a lock — {deviceId}
- capture_state: Capture device states in memory for later restore (lost on hub restart or app code reload) — {deviceIds, stateId? (optional, default "default")}
- restore_state: Restore previously captured states — {stateId? (optional, default "default")}
- send_notification: Send a notification to a device — {deviceId, message}
- variable_math: Arithmetic on variables — {variableName, operation: add|subtract|multiply|divide|modulo|set, operand, scope: local|global}

### hub_get_custom_rule

Read-only inspect of an existing custom rule. It stays usable in read-only mode (the Custom Rule Engine toggle OFF and "Legacy rule engine: read-only access" ON; with both OFF every legacy tool is hidden): you can still list and inspect existing custom rules, while create/modify/delete are hidden.

If a custom-rule tool that takes a rule id (get, export, clone, update, delete, test) is given the id of a Hubitat built-in rule app (Rule Machine, Room Lighting, Basic Rules, Visual Rules Builder), its "Rule not found" error names the app type and points at the native tool: hub_get_app_config to read it, hub_set_rule to modify a Rule Machine rule, hub_set_visual_rule a Visual Rule and hub_set_native_app the others, hub_delete_native_app to delete it, and, for Rule Machine only, hub_call_rule to run it. The hint is best-effort: if the hub's app list can't be read, you get a plain "Rule not found".

### hub_create_custom_rule

Creates a new automation rule in the LEGACY custom MCP rule engine (the `custom_*` tools described by the Rule Structure Reference above). The custom MCP rule engine is now considered legacy: existing custom rules continue to fire and this engine will receive bug fixes if reported, but new feature work goes to native Rule Machine. THIS tool creates MCP-managed sandbox rules that fire as installed apps but are NOT visible in Hubitat's RM UI; only use when explicitly asked for that or for backward compatibility with existing `custom_*` rules.

At least one trigger and at least one action are required. The per-type fields for every trigger, condition, and action are in the Triggers / Conditions / Actions reference above. Concrete shape examples for the array members:
- `triggers` member: `{"type":"time","time":"sunset"}`
- `conditions` member: `{"type":"mode","mode":"Night"}`
- `actions` member: `{"type":"device_command","deviceId":"42","command":"on"}`

### hub_update_custom_rule

Updates an existing MCP custom-engine rule in place; only the fields you supply change (use `enabled=true/false` to enable/disable).

- Replacing `triggers`/`conditions`/`actions` overwrites that whole array -- it is **not** a merge. If you only want to tweak part of a rule, get the current rule via `hub_get_custom_rule` first, then send back the full modified array.
- For the trigger/condition/action structure, see the Triggers / Conditions / Actions reference above in this same section (Rule Structure Reference).
- Verify changes after updating.
- **Read-only mode (Custom Rule Engine toggle OFF, "Legacy rule engine: read-only access" ON):** only the `enabled` field is accepted. Structural changes (`triggers`, `conditions`, `actions`, `name`) require the toggle to be ON.

### hub_test_custom_rule

Use this to validate a rule's logic after creating or updating it. Returns per-condition results, `wouldExecute`, and the list of actions that would have run. Applies only to MCP custom rules; for native Rule Machine use `hub_manage_native_rules_and_apps`.

### hub_export_custom_rule

Returns the full rule data plus a device manifest listing all referenced devices, and writes a `.json` file to the File Manager (pass `saveAs` for the filename; defaults to a generated name).

### hub_import_custom_rule

Use this to restore a backup or copy a rule between hubs. Import creates a NEW rule with a fresh ruleId; it does not overwrite an existing rule.

- **deviceMapping (optional)** remaps the exported device IDs onto this hub's devices, e.g. `{"old_id": "new_id"}`. Unmapped IDs are kept as-is, so verify device references after import.
- Verify the rule after creation.

### hub_clone_custom_rule

Duplicates an existing MCP custom-engine rule into a new, independent rule with its own ruleId (same triggers/conditions/actions and device references as the source).

- The clone starts **DISABLED** so you can review and adjust it before activating via `hub_update_custom_rule(enabled=true)`.
- Use this to base a new rule on an existing one.
''',

        backup: '''## Backup System

### Hub Backups
- hub_create_backup creates a hub database backup, or a full local backup with full=true
- A hub backup within 24 hours is required by the destructive/confirm-tier write tools (ordinary writes need only the Write master); the gate accepts this app's own record OR any backup in the hub's local backup list (scheduled/UI backups count)
- hub_create_backup itself is exempt from the prior-backup requirement (it IS the backup)

### Source Code Backups (Automatic)
- Created when using hub_update_app, hub_update_driver, hub_update_library, hub_delete_item, and before Rule Machine edits and deletes
- Stored in File Manager (.groovy for code, .json for rule snapshots) and indexed in `mcp-backup-index.json`
- Persist even if MCP uninstalled
- Rapid source-code edits preserve the original for one hour. Rule edits take a fresh pre-edit snapshot as described below.

### Backup retention
- There is no count limit: backups are removed only when all MCP backups together exceed the storage budget, oldest first across every item and kind of backup. Only the backup being taken and an active restore target are never removed; nothing else is protected, so an item's only backup goes when it is the oldest. When the backup being taken and an active restore target alone exceed the budget, nothing else is removed and the backups stay over the budget; a later backup's removal then goes oldest first and can take the oversized backup with the rest.
- The budget is the Advanced setting "Backup storage budget (MB)" (`backupBudgetMb`): default 10, at least 1, at most 1000000 (1 TB). The Advanced page takes any number and the server clamps it to that range. With Developer Mode on, hub_update_mcp_settings also sets it and refuses a value that is not a whole number in that range.
- Where each response says it:
  - Rule Machine writes and deletes: the `backup` object carries `retentionNote`, and the restoreHint ends with that note.
  - hub_delete_item / library deletes: `backupRetentionNote`; the restoreHint ends with the note.
  - hub_restore_backup (app/driver source): `backupRetentionNote` accompanies the `preRestoreBackup` undo entry; the `undoHint` ends with the note.
  - hub_write_file / hub_delete_file: `backupRetention: "copies"` and `backupRetentionNote` for the `<name>_backup_<ts>` copy.
  - hub_list_backups: `storageBudget` (`usedBytes` / `limitBytes`, pending deletions excluded), `retentionPolicy`, and each entry's `sizeBytes`.
- If the index file is missing, it is rebuilt from the File Manager listing, which also brings backup files left by older versions under retention. An index file that is listed but cannot be read is never rebuilt over: backup reads and backup-taking writes return `success: false` until it reads again. An index file that is not valid JSON is copied to `mcp-backup-index.corrupt-<time>.json` before the rebuild.

### Rule Backups (Automatic)
- With `backupBeforeRuleEdits` enabled (default), hub_set_rule takes one fresh snapshot before an update batch and one before a native rule form workflow. Subsequent submissions in that workflow reuse its snapshot. Snapshot failure prevents the edit. Creating a new rule or navigating its parent does not have a previous child rule to restore.
- hub_set_native_app updates and form workflows on other classic apps take one baseline snapshot first while `backupBeforeRuleEdits` is on, reused for the same app for one hour unless `backupEveryRuleWrite` is on, which takes a fresh snapshot for every update or workflow (its later steps share that one). Its creates take none; a button_rule create takes one of its Button Controller.
- A deleted Button Rule is restored through its Button Controller, as a new rule for the same button and event. The restore is refused while that controller is gone or already has a rule for them.
- Password-typed settings and credential-named text or number settings are not stored in pre-write snapshots, whatever Hide passwords and credentials says: the snapshot lists them in `redactedSettings`, and their values read `***redacted (password)***` where the stored configure page's titles, descriptions, paragraphs, text and links print them, and in another app's stored state, event subscriptions and scheduled jobs (a value under four characters only where it stands as a whole word). A Rule Machine rule's or Button Rule's setting names come from the app, so only a password type leaves one out; an older snapshot that lists `valToken.<n>` (a Token action's position) in `redactedSettings` does not hold it, so restoring a deleted rule with that action returns `success: false` and keeps the copy (`importedAppId`), disabled, for the position to be set again with hub_set_rule(operation:'form'). Restore replays settings, so a non-secret setting whose value repeats a password keeps it; a Rule Machine or Button Rule's state and its App Cloner export (whose secret settings are still nulled) are not text-masked. This masking is best effort: it does not cover an app that prints, stores or defaults its own password in other places. A restore leaves a live password unchanged (`passwordsKept`); an app recreated by restore needs them re-entered in the native UI (`passwordsToReenter`); when the restored app's settings cannot be read to confirm them, they are listed in `passwordsUnverified`.
[[LEGACY]]- hub_delete_custom_rule auto-backs up to File Manager as mcp_rule_backup_<name>_<timestamp>.json
- Restore via: hub_read_file → hub_import_custom_rule
- Skip backup: set testRule=true when creating/updating
[[/LEGACY]]
### hub_create_backup

Also sets the hub's automatic-backup schedule. Pass a `schedule` object {hour 0-23, minute 0-59, localBackupFrequency, cloudBackupFrequency (days; enum 0,1,2,3,5,7,14,21,28; 0=off)}. `scheduleOnly=true` (with a schedule) sets the schedule only and creates no backup. Omitted schedule fields are read-merged (keep their current value). If cloud backup is or stays enabled you MUST pass `cloudBackupPassword` (the hub does not expose it for read-back), or pass `cloudBackupFrequency=0` to disable cloud backup -- otherwise the call is refused (a wholesale write would blank the password).

- **`full=true`** creates a full local backup (firmware 2.5.2+, Full Local Backup subscription): a `.tar.gz` with the database, File Manager files up to 100 MiB, and the Zigbee and Z-Wave radio data. It is confirmed by a new `fullBackup:true` entry in the local list and stamps the 24h gate like a database backup. A hub without the feature (`hasFullLocalBackup:false` in the schedule block) is refused before anything is sent. A large file set can take longer than the ~60s confirmation window; the result then says so and the backup may still appear (a hub refusal is logged in the MCP log). `mock=true` with `full=true` stamps the gate without any backup, like a database mock.
- **`networkBackup={enabled, networkPath, username, password}`** sets the network-share (SMB) copy the hub makes of each full backup. Omitted fields keep their value, the password included; the password is never returned. `enabled=true` with no share path (given or stored) is refused before anything, the schedule included, is changed. **`testNetworkBackup=true`** tests the share connection (after applying `networkBackup` when both are given). With `scheduleOnly=true` the call changes these settings without creating a backup.
- **`cloudDownload={path, cloudBackupPassword, part?}`** copies a cloud backup into File Manager without creating a backup: `part='database'` (default) is the `.lzf` database, `part='files'` the File Manager archive. Send it alone, with confirm=true (it writes a file). The copy lands at `http://<HUB_IP>/local/cloud-backup-<part>-<time>.lzf` (`.tar.gz` for files); a reply that is not a backup (an error page or message) is refused, not saved. The copy is held in memory, so a cloud backup over 16 MB, or one the cloud list gives no size for, is refused before the download.

### hub_list_backups

`scope=source` (default) lists auto-created code backups, each with a `backupKey`. `scope=hub_local` / `hub_cloud` / `hub` / `all` return whole-hub DB backups under `hubLocalBackups` / `hubCloudBackups`. A local backup's `name` and a cloud backup's `path` feed hub_restore_backup and hub_delete_backup. Local entries carry `size`, `platformVersion` and `fullBackup`; a full backup (`fullBackup:true`, a .tar.gz that also holds File Manager files and the radio data flagged by `hasZigbee` / `hasZWave`) restores through hub_restore_backup's full-restore flow (`fullRestore`).

The hub scopes (`hub_local` / `hub_cloud` / `hub` / `all`) also return the current automatic-backup `schedule` block: `localBackupFrequency` and `cloudBackupFrequency` (both in DAYS, 0=off), the daily `hour`/`minute`, the `localBackupEnabled`/`cloudBackupEnabled` convenience flags, the `hasCloudBackupEntitlements`/`hasCloudRestoreEntitlements` cloud flags, and on firmware 2.5.2 `hasFullLocalBackup`, `fullLocalBackupSupported`, `fileManagerBackupExcludedCount` (files left out of full backups by the 100 MiB limit), `lastCloudBackupMessage`, `lastNetworkBackupMessage`, `zwaveJsEnabled`, `zigbeeDisabled` and `zwaveDisabled`. They also return `networkBackup` `{enabled, networkPath, username, passwordSet}` (`{available: false}` on a hub without the Full Local Backup subscription, which the share settings come with). No password is **ever** returned. A failed schedule read is reported under `hubBackupErrors` with `partial:true` rather than failing the listing; a failed share read is an `error` inside `networkBackup` only. To CHANGE them, call hub_create_backup with a `schedule` or `networkBackup` object.

### hub_get_backup

Reads the saved source from one backup -- use it to inspect or diff a prior version before restoring (to re-apply, use hub_restore_backup, not this tool). Large sources are omitted from the response (`sourceTooLargeForResponse=true`) with a File Manager download link instead.

### hub_restore_backup

- `scope=source` (default) -- restore an app/driver/rule by `backupKey` (for deleted code use hub_create_*; deleted rules DO recreate).
- App/driver source restores report `undoAvailable=true` only after verifying the pre-restore file. Use the returned `preRestoreBackup` handle to undo. A failed required pre-restore capture aborts before saving the source. Only a retry whose live source already matches the target backup may succeed without verified undo, with `undoAvailable=false` and a warning; do not rely on an older undo record for that restore.
- Native rule restore requires confirmed absence from the app inventory before recreating an unreadable rule. If the config read fails and absence cannot be confirmed, inspect the rule/inventory and retry when readable.
- Native rule snapshots made before hub_set_rule edits contain the complete native state and typed settings. Restoring one to its existing rule keeps the rule ID and rebuilds deleted rows, expressions and variables, then runs the native lifecycle and verifies the recovered configuration. The restore first saves an undo snapshot; capture or validation failure stops before changing the rule.
- To restore an edited copy, read the backup with hub_get_backup (or hub_read_file for its full JSON), save a separate unindexed File Manager JSON file with hub_write_file, then pass `sourceFile` instead of `backupKey`. This accepts complete `native-rule-edit-v1` snapshots for their existing original rule; `preserveRuleId` must be true or omitted. Already indexed files require their `backupKey`. The copy is read without changing or indexing it. No device substitution is performed: the caller edits the nativeExport payload and keeps its device references, typed settings and compiled configuration consistent. Target identity, referenced devices, structure and recovered state still undergo native verification. A missing device refuses restoration before mutation; inspect the saved configuration and fix the copy or edit the existing rule.
- Older snapshots use their original restore path. A settings-only replay cannot reconstruct missing actions or triggers; inspect partial results and missing rows. Do not treat a successful settings write as proof of full recovery.
- A deleted rule cannot retain its old ID. Native import creates a new rule from an available export; `preserveRuleId:false` also explicitly selects replacement. A Button Rule cannot be imported: one that still exists is restored in place whatever `preserveRuleId` says, and a deleted one is made again by its Button Controller. Check the returned `ruleId` and update references when it changes. Missing devices or an unusable export can prevent complete restoration.
- A backup of a rule left unfinished (an expression ending in AND, an IF without END-IF) is refused while its rule exists, in place or as a replacement. A deleted rule is still recreated as it was from the backup's App Cloner export: `structuralIssues` lists what to repair with hub_set_rule(operation='update').

- `scope=hub_local` (`fileName`) and `scope=hub_cloud` (`path` + `cloudBackupPassword`) -- restore the WHOLE hub DB and REBOOT the hub. A full local backup (`fullBackup:true`) never goes to the database restore: it runs the full-restore flow the web UI uses (the archive is read off the hub, uploaded to the full-restore endpoint, then restored).
- `scope=hub_uploaded` -- fetch a backup from `backupUrl` and restore it (open-world). The fetched file decides the route: a `.tar.gz` full backup runs the full-restore flow, a `.lzf` database backup the database restore, and anything else is refused. `fullRestore` needs a full backup and is refused with a `.lzf` URL. The URL's size is read first with a one-byte range request (or the declared length of a host that ignores it): a backup over 16 MB (8 MB for a `.lzf` URL), or one whose size the host does not report, is refused before it is fetched. The URL may not point at this hub (loopback or its own address) except a File Manager file under `/local/<file name>` on the hub's web port (a percent-encoded name works), which is read through the File Manager with its listed size; it must use a host name or a dotted-quad IPv4 address. A size check that fails names its reason (an HTTP status, a DNS failure). A full local backup whose size the hub's list does not give is refused rather than downloaded.
- `fullRestore={restoreZigbee, restoreZwave, restoreFiles, deleteExistingFiles, allowZwaveFirmwareMismatch}` (booleans, all default false) picks what a full restore brings back besides the database, for a full `hub_local` backup or a `hub_uploaded` archive; `scope=hub_cloud` restores the database only and refuses it. `deleteExistingFiles` needs `restoreFiles`. A restore request the hub never answers returns `outcome: "unknown"`: the hub may be rebooting into the restore, so check it before retrying. A Z-Wave firmware or Z-Wave stack mismatch between hub and backup is refused with the reason; `allowZwaveFirmwareMismatch=true` restores over a hub whose Z-Wave firmware is newer. Full archives over 16 MB are refused in-app before they are downloaded (the web UI takes up to 150 MB).''',

        file_manager: '''## File Manager

Files download from http://<hub IP>/local/<filename> (`downloadUrlBase` in hub_list_files, `directDownload` in hub_read_file and hub_write_file results, `backupDownload` for the backup copy hub_write_file or hub_delete_file takes).

**File name rules:**
- Must match ^[A-Za-z0-9_-][A-Za-z0-9._-]*$ (the characters the hub's own upload accepts)
- Letters, numbers, hyphens, underscores and periods only; no spaces or other characters, no leading period
- Valid: my-config.json, backup_2024.txt, _notes.txt, -draft.txt
- Invalid: .hidden, my file.txt, notes(1).txt, webcore/x.js
- hub_read_file, hub_write_file and hub_delete_file act on root files only: a name with `/` is refused, and a folder name is refused as a folder ("is a folder, not a file").

**Chunked reading:**
- `offset` (character offset, 0 or more) and `length` (1-60000, default 30000); follow `nextOffset` while `hasMore` is true. Offsets count UTF-16 units, so most emoji take two; a pair that a chunk boundary falls in goes whole to the chunk it starts in, so `offset` and `chunkLength` can differ by one from what you asked. Whole numbers sent as decimals (3.0) are accepted. Each chunk downloads the whole file on the hub, so a larger `length` means fewer downloads, but quotes, backslashes, newlines and non-ASCII characters cost several bytes each on the wire once JSON-escaped. On `responseTooLarge`, call again at the same `offset` with a smaller `length`.

**Errors and retries:** every failure is an error result (`isError: true`, `success: false`). A successful result that is too large to send is not a failure: it comes back as a `responseTooLarge` envelope with a `suggestion` and no `isError` (an oversized error result keeps `isError: true`); for hub_read_file, follow Chunked reading above (same `offset`, smaller `length`). Reading or deleting a root file that does not exist says "does not exist in File Manager" and changes nothing. Writing a file's current content again writes nothing (`unchanged: true`), so a retried write is safe. A delete retried after a dropped response reports "does not exist" when the first call already deleted it, so check its backup copy with hub_list_files(filter: '<base>_backup_'). A write whose current content cannot be read is refused rather than overwritten, since its backup copy could not be taken. Retry once the read recovers, write under a new name, or save the current content from `directDownload`, then upload the new content over the file in Settings > File Manager (downloading the file does not make a retried write succeed). A delete of a listed file whose content cannot be read (unless the load limiter refused the download, which refuses the delete) still goes ahead with no backup copy and a `warning`: refusing would leave no way to remove a corrupt file, while a write has a new name as its workaround. If the listing also fails while a delete checks a file it could not download, the delete goes ahead with a `warning` that existence could not be checked and the file may not have existed (the hub's delete does not fail on a missing name). If the listing fails and the backup index is not loaded yet, the delete is refused before anything changes; retry once File Manager answers. Send writes and deletes of the same file one at a time.

**Backup copies:** hub_write_file (when it overwrites different content) and hub_delete_file first copy the file to `<name>_backup_<yyyyMMdd-HHmmss-SSS><ext>` (older copies use `<yyyyMMdd-HHmmss>`). hub_delete_file takes none for a file that is itself a backup (a name ending `_backup_<timestamp><ext>` as above, or a name the server gives its own backups: `mcp-backup-<type>-<id>.groovy`, `mcp-prerestore-<type>-<id>.groovy`, `mcp-rm-backup-<ruleId>-<timestamp>.json`, `mcp_rule_backup_<name>_<timestamp>.json`, `mcp-backup-index.json` or `mcp-backup-index.corrupt-<timestamp>.json`; the first three can also carry `-<uuid>` before the extension). If that copy cannot be written, hub_write_file writes nothing and returns `success: false`; hub_delete_file deletes anyway with a `warning`. After the write or delete succeeds, the newest 5 copies of each file name are kept; older copies of that same name are deleted and listed in `removedOldBackups`. A failed listing or delete leaves them and adds `pruneWarning`. To recover a text file, read its copy with hub_read_file (every chunk, following `nextOffset`) and write it back with hub_write_file; for a binary file, download `backupDownload` and upload it in Settings > File Manager.

### hub_list_files

Use to discover available files before reading one with hub_read_file, or to confirm a write/backup landed. Each file carries `size` (bytes) and `lastModified` (epoch ms) when the hub reports them. **`filter`:** case-insensitive substring match on the file name -- pass `filter: "backup"` to find backups instead of paging the whole listing and matching client-side. **Cursor pagination:** page size 100 -- omit the cursor for an unbounded list; pass "" for the first page and iterate `nextCursor`.

**Folders:** the root listing includes subfolders as entries with `type: "dir"` (no size); list one with `folder: "<name>"` (nested as `a/b`; letters, digits, underscore and hyphen; no spaces or dots -- the hub can neither create nor list a folder with either). Files carry `type: "file"`, and `backupIncluded: false` marks a file a full local backup leaves out (past its 100 MiB File Manager limit). The response adds `freeSpaceBytes` and `filesExcludedFromFullBackup` (a count) when the hub reports them. A folder that is empty or does not exist lists no files. A file in a subfolder downloads from that listing's `downloadUrlBase` + its name.

### hub_read_file

Use after hub_list_files to fetch a named file (config, backup, exported rule/app, CSV). For a file longer than one chunk (default 30000 characters) use the chunked-reading loop above.''',

        performance: '''## Performance Tips

**hub_call_device_command with `commands` -- the biggest single win on a multi-device intent:**
- The per-call ROUND TRIP dominates, not the hub actuating the device. Measured on a live hub over LAN: one command ~1.0s end to end, six separate commands ~4.4s (~0.73s each).
- So collapse them: the same six Z-Wave switches as one `commands` batch measured ~1.5s -- and a batch of 1, 2 or 4 devices is FLAT at ~0.95s, which is the signature of the round trip being the entire cost. Reach for it whenever an intent touches more than one device ("turn off the kitchen lights", "close all the shades").
- Firing the separate calls in parallel does NOT help -- the hub serialises them anyway, and tool calls go one at a time (see `slow_ops`).
- It does not make the devices move simultaneously; the hub still actuates one at a time. For a directly-attached device that costs almost nothing, but a device behind a bridge carries real per-device time that batching cannot remove: six Bond-bridged shades batched came back at ~2.75s, against ~5.0s sent separately (six Z-Wave switches batch at ~1.5s).
- Entries are independent, so mixed devices and mixed commands go in one batch. Max 20. A partly-failed batch reports failedDeviceIds plus partial:true -- re-send only those ids; the rest already actuated.
- The batch result always carries `count` (entries attempted), `sentCount`, `failedCount` and a per-entry `results[]`. Any failure adds `failedDeviceIds`, `error` and `note`. A result with `success: false` (a failed entry or an early stop) is sent with `isError: true`. An entry's `deviceId` may be a string or an integer.

- Batch entries return NO state snapshot, and waitFor is not accepted with `commands`. To confirm, follow with hub_list_devices using deviceIds + waitFor (multi-device convergence): one batch to fire, one poll to confirm -- two round trips for a group that shares a target state (one poll per target state otherwise).
- A very large batch of slow bridged devices can outlast the relay time budget: a 2026-07-28 client continues it automatically (up to 8 continuation slices; one still unfinished then ends in `continuation_limit`, which names what did not run); on a 2025-11-25 client the result carries stoppedEarly:true with remainingCommands, the untried tail, to re-send in a new call with the value you sent in place of any that reads redacted; it is `success: false` and flagged `isError: true` even when no entry failed.
- For a set commanded repeatedly, a group or scene beats both: one device to command and the hub fans out. `commands` is for the ad-hoc set that was never defined in advance.

**hub_list_devices:**
- One read of the hub's Devices page serves every filter, summary, ids and context call; only `format='detailed'` (or `fields` naming `attributes`/`commands`) reads each listed device, so page those with `limit` 20-30.
- count is the number returned on this page; total is the matching count before paging; unfilteredTotal, when present, is the scope's count before filters.
- Filter on the hub (labelFilter, capabilityFilter, roomFilter, tagFilter, stateFilter, disabled, staleHours, changedSince) instead of fetching everything. Make tool calls one at a time (see `slow_ops`).

**hub_list_device_events:**
- Default: most-recent events for a device (deviceId + limit)
- Add hoursBack (hours, over 0 and up to 168 = 7 days; fractions such as 0.5 work) for relative history; omit deviceId for location-level events (mode/HSM/hub variable)
- Add since for an absolute bookmark -- return only events AFTER an exact timestamp (ISO-8601 in the same format the tool emits in date/sinceTimestamp -- a numeric offset in either spelling (-0600 or -06:00), e.g. 2026-06-23T10:00:00.000-0600; a trailing Z for UTC and a millis-less variant are also accepted -- or epoch milliseconds). since takes precedence over hoursBack; a future since yields an empty list. Both since and hoursBack route to history mode
- Change-watching loop: record a returned event date, run your action, then pass that date back as since to get exactly the new events. The response echoes sinceMode ("explicit" when since drove it, "relative" for hoursBack) and the bounding field (since or hoursBack)
- appId (mutually exclusive with deviceId) returns the events an installed app/rule emitted itself; rows are {name, value, description, date}. A command an app sent to a device is not one of them: it shows on that device's events, as a `command-*` row (e.g. `command-on`) that shows who sent it
- With neither deviceId nor appId, the tool reads the hub's location event log: mode, hsmStatus/hsmAlert, hub-variable changes, sunrise/sunset and system events. The result carries `source: 'location'` and no device fields.

- Use the attribute filter to reduce data volume

**Response-size guard.** Every tool result is measured before sending. A result over 99,000 bytes, on the LAN and through the cloud relay alike (the relay drops larger responses), or one whose JSON, escaped once more as the relay carries it, would pass 127,500 bytes (every backslash and quote counts twice), has its content replaced with `{responseTooLarge: true, truncated: true, estimatedBytes, sizeLimitBytes, tool, suggestion}`, plus the cut result's outcome, when it had one: `success`, `partial`, `rejoined`, `status`, `error`, `message`, `note`, `stateError`, `errors`, the batch fields `createdCount`, `sentCount`, `failedCount`, `failedDeviceIds`, `stoppedEarly` and `remainingCommands`, and a command's `waitFor` and `outcomeUnknown`. When those would themselves pass the limit, `errors` becomes an `errorCount` first, then the longest remaining one is dropped until the envelope fits. The envelope carries `isError: true` only when the cut result was a failure. On gateway calls, `tool` names the actual sub-tool. For a read, `suggestion` names the knob to narrow with (filters, limit, fields, `saveAs`, or `cursor`): re-issue a narrower call; do not repeat the same one. A write has already run when its result is measured: `success`, `partial` and `status`, when present, are its outcome (`in_progress` means it is still running), so read the target back with the matching read tool instead of repeating the write.

**Cursor pagination.** List tools that take `cursor` return the whole list when it is omitted, subject to the guard. These always return one page: `hub_create_device(mqttRead={type, sourceKey})` (50 rows; its `cursor` goes inside `mqttRead`); `hub_list_backups` (scope=source), with `hasMore: true` and `nextCursor` when more backups follow; `hub_list_drivers(include='all')`, whose full catalog is too large for one response; and `hub_list_devices` in `format='context'` when `limit` is unset. Pass `cursor: ""` for the first page, then pass each returned `nextCursor` until it is absent. A malformed or out-of-range cursor is rejected as a validation error. Page sizes:
- 25: `hub_list_hpm_packages`.
- 50: `hub_list_apps` (pages the filtered set), `hub_list_drivers`, `hub_list_libraries`, `hub_list_bundles`, `hub_list_dashboards`, `hub_list_rules`, [[LEGACY]]`hub_get_custom_rule` (list mode), `hub_list_captured_states`, [[/LEGACY]]`hub_list_backups` (scope=source, newest first), `hub_list_devices` in `format='context'` when `limit` is unset (the other formats are unpaged until a `cursor` or a positive `limit` is given), and `hub_get_device_health` (Troubleshooting Center findings, via `troubleshootingCursor`).
- 100: `hub_list_variables` (hubVariables[[LEGACY]]; ruleVariables stay whole[[/LEGACY]]), `hub_list_files`, `hub_list_rooms`, `hub_get_device` (relationships.appsUsing, via `dependentsCursor`), `hub_get_logs` (50 per tab when several are listed), and `hub_get_memory_history`.
- `hub_get_device` and `hub_get_tool_guide` page oversized responses automatically.

### hub_get_radio_details (read-only Z-Wave/Zigbee/Matter radio surface)

- Covers radio details (firmware, home/PAN ID, channel, device nodes), mesh topology, per-node state, lifecycle status pollers, channel scan, SmartStart entries, and firmware-eligible devices.
- Pairs with the write tools in hub_manage_radio (hub_set_zwave / hub_set_zigbee / hub_call_zwave / hub_call_zigbee / hub_call_matter) and the destructive resets/firmware in hub_call_destructive_ops.
- includeTopology shape (Z-Wave/Zigbee only): Z-Wave returns nodes+connectors plus the raw route table; Zigbee returns children+neighbors+routes.
- nodeId result location: Z-Wave node state lands under result.nodeState (plain text; 'Done' when idle); Matter commissioning status (radio='matter') lands under result.matterPairStatus.
- includeStatus (result.status) contents: Z-Wave repair stage, heal-running flag, exclusion status, join discovery, antenna-test progress, node-replace status/info, and Zigbee network status (panId/extendedPanId/networkState). Matter commissioning status is per-node instead: radio='matter' + nodeId.
- includeChannelScan: run a fresh scan with hub_call_zigbee action='channel_scan' first, then read result.channelScan.
- includeSmartStart: each entry's nodeDSK feeds hub_call_zwave action='smartstart_delete'.
- includeFirmware: shape {devices:[{nodeId,label}], files}; feeds hub_call_destructive_ops firmware actions. With nodeId it adds `firmware.node`: `details` (the device's firmware targets), `available` (updates the hub's firmware service offers, each with an updateId), `progress`, and `batchCandidates` (other nodes a batch run can include, Z-Wave JS).
- includeStatus also carries `zwaveJs` (Z-Wave JS readiness, version and interview progress), `zwaveLocalBackup` ({available, entitled, firmwareVersion, zwaveJSVersion}) and `zwaveFirmwareBatch` (a batch firmware run; "requires Z-Wave JS" on the legacy stack).
- nodeId on a Z-Wave JS hub also returns `nodeDetails` (interview state and the node's command classes with their methods, which feed hub_call_zwave cc_command) and `linkReliability` (the link test status).
- includeDevices (Zigbee): every Zigbee device with `lastMessage` (the last radio message the hub received) and `minutesSinceLastMessage`; silent devices sort first. Use it to find Zigbee devices that have dropped off the mesh.
- backupJobId: the stage, percent and report of a Z-Wave backup, import or restore job (`zwaveBackupJob`).
- radio='matter' also returns `wifiCredentials`: the networks the hub sees, the selected and stored SSID, and whether a password is stored (never the password).

### hub_get_device_health (Troubleshooting Center findings + LAN/WAN network probes)
- Stale devices: this tool does not list devices by last activity. Use hub_list_devices(staleHours=N) for devices with no activity in N hours, or includeTroubleshooting: true for the hub's own silent-device verdicts. A call with no option is refused with an error naming these; staleHours and includeHealthy are refused the same way, and cursor with a pointer to troubleshootingCursor.
- pingHosts/pingGateway/tracerouteHost/speedtest are independent read-only network probes, runnable in any combination; each param documents its own mechanics and result location.
- pingHosts: each entry is sent through hubitat.helper.NetworkUtils.ping() and reported under pingResults with reachable/rttAvg/packetLoss. Hostnames are not resolved -- pass IPs only.
- pingGateway: the hub pings its own default gateway, as its Network Test page does; the plain-text ping log (capped at 8,000 characters) is under pingGateway.output, or pingGateway.error if the hub's request failed (30s timeout) or returned an empty log. The other sections are unaffected by a failure.
- When every requested check fails (each probe has an `error`, the Troubleshooting Center read failed, identifyHubTriggered is false), the result is `success: false` with `error` naming the failed checks; the sections are still returned. A partial failure is still a success, with the error inside the failed section. A ping host that does not answer is a result, not a failure.
- tracerouteHost: hostnames are rejected -- pass an IP (dotted-quad). The plain-text route table is under traceroute.output.
- speedtest: fixed 10 MB Hubitat S3 blob, no caller input; a few seconds on a fast link, up to ~90s on slow ones. The plain-text wget log with the measured speed is under speedtest.output.
- Budgeted modern calls run the complete health check in a background read; continuations and terminal replay reuse its result without repeating probes or the LED blink. Traceroute and the gateway ping keep their 30s timeouts and speedtest its 90s timeout. Long probes or combinations may exceed the eight-slice continuation window or the client's retry limit; `slow_read_timeout` is an explicit failure and does not cancel the worker. Do not automatically start another health check after a timeout.
- **includeTroubleshooting=true** adds `troubleshootingCenter`: the hub's own Troubleshooting Center scan (hub firmware 2.5.3 or later) -- generatedAt, thresholdHours, monitoredDeviceCount, findings (device check-in findings), appFindings (rules with no trigger evidence or overdue schedules), generalFindings (the hub's own radio, cloud, load and device-signal verdicts), settings (thresholds, ignored and on-demand devices, snoozes), backgroundScanIntervalHours and lastBackgroundScanAt. Every finding has findingType, severity and recommendations. Device findings (findingType silentDevice) carry deviceId, deviceName, deviceType, protocol, hoursSilent, lastCommunicationAt and affectedApps, and no id or title; app findings carry appId, appName, appType, title, explanation and metrics; general findings carry id, title, subtitle, explanation, metrics, observedAt, affectedApps and, for a device verdict, deviceId. Snoozed findings are still listed; one snoozed now carries snoozedUntil (epoch ms), the same value as settings.snoozedUntil, which is keyed by a general finding's id, or device:<kind>:<deviceId> / app:<kind>:<appId>. A finding the hub's history lists also carries firstSeenAt (when this occurrence began, epoch ms); a reopened finding is dated by its open entry. The hub runs a fresh scan on each read, which takes a few seconds on a large hub. The raw first/last-seen history is omitted.
- **resolvedSinceHours** (needs includeTroubleshooting=true; above 0, at most 168) adds `troubleshootingCenter.recentlyResolved`: history entries resolved in the last N hours, newest first, each with findingId, findingType, title, firstSeenAt and resolvedAt (epoch ms). The hub keeps at most 100 history entries, so a long window may be incomplete.
- **Paging the findings:** without a cursor every list comes back whole, which can be large on a hub with many rules. `troubleshootingCursor: ""` pages findings, appFindings, generalFindings and recentlyResolved as one sequence in that order, 50 entries in all per page, and adds `troubleshootingCenter.total` and `troubleshootingCenter.nextCursor`; pass nextCursor back, with the same resolvedSinceHours, until it is absent. A list whose turn has not come, or is done, is an empty array on that page. Each page is a fresh hub scan, so findings that change between pages can shift.
- With allowlist bypass OFF, findings for devices outside the selected devices and MCP-owned children are removed, with the device ids and snoozes in settings; recentlyResolved entries keyed to such a device (`device:` keys) or to a removed finding are removed too. `findingsWithheld` (on every successful read; 0 when nothing was removed) counts every removed finding and entry. App and hub-wide findings are kept. With allowlist bypass ON every monitored device's findings are returned.
- On older firmware, or if the hub's reply is unreadable, `troubleshootingCenter` holds `error` and `note` and the rest of the result is unchanged.
- Radio health: hub_get_radio_details returns the hub's own radio details, including its `healthy` flag (zwaveData/zigbeeData), so this tool does not repeat it.
- MCP does not offer the Troubleshooting Center's writes (snooze, ignore, settings, device tests): make those changes in the hub's Troubleshooting Center page. Each read also updates the last-seen time of the open entries in that page's history, as opening the page does.

### hub_get_metrics (hub metrics + the hub's own health alerts)
- `current` snapshot fields: timestamp, timestampEpoch, freeMemoryKB, internalTempC, databaseSizeMB (the hub reports its database size in MB), databaseAlertThresholdMB (the hub's own large-database alert threshold), cpuLoad1min / cpuLoad5min / cpuLoad15min (load averages), cpuCount (processors), uptimeSeconds, uptimeFormatted; the readings are numbers (a reading the hub did not answer with a number stays as its text, except databaseAlertThresholdMB, cpuCount and cpuLoad1min, which then read "unavailable"; one it could not read is "unavailable"). `databaseWarning` appears when the database is over the hub's own alert threshold (absent when that threshold is unreadable). Low memory and high load are in `healthAlerts`, as the hub judges them; the hub has no temperature alert.
- `includeTableRowCounts=true` adds `tableRowCounts`: [{name, sizeBytes, rows}] per database table in the hub's order (largest first), leaving out empty tables, which `tablesEmpty` counts; `tableRowsSkipped` counts lines of the hub's table list that could not be read; "unavailable" when the hub's table list cannot be read or lists no tables, with `tableRowCountsNote` saying why: the read failed, the first line (quoted) was not the Name, Size, Rows header, no table line could be read, or the list names no tables.
- `trends`: recent history points {timestamp, timestampEpoch, freeMemoryKB, internalTempC, databaseSizeMB, uptimeSeconds}. `trendPoints` chooses how many (default 10, max 50). `trendPointsAvailable` = total rows on file; `historyFile` = the CSV name in File Manager (mcp-performance-history.csv); `trendNote` says when there are no points, the newest is over a day old or the file could not be read (`trendPointsAvailable` is then null), and `trendRowsSkipped` counts history rows that could not be read, which do not use up `trendPoints`; a point with `incomplete: true` has a reading the hub did not answer when it was recorded.
- Trend history is sparse/stale: the hub never auto-samples, so points exist only from earlier recordSnapshot=true calls and reset if that CSV is cleared. Call recordSnapshot=true periodically to build a trend — it appends one row to the performance-history CSV (rolling 500-row window) and is the tool's ONLY write side-effect (default false = read-only). When the point could not be saved, or the existing file could not be read or does not start with the trend history header (it is then left as it is), the result carries `success: false` and `error` beside the current readings.
- `healthAlerts`: the hub's own active health alerts (the hub's alert feed on firmware 2.5.2.129 and later, /hub2/hubData before that) — {safeMode, active (currently-firing alerts: the alert item keys on 2.5.2.129 and later, flags such as hubLowMemory / zwaveOffline / localBackupFailed / weakZigbee before that), items (2.5.2.129+: key, message, version, dismissible), details (the hub's full alert data + message strings, with spammyDeviceDetails when present)}. Covers radio offline, backup failures, low memory, DB bloat, weak mesh, and safeMode. null if /hub2/hubData was unreadable.

**hub_get_memory_history:**
- Free OS memory and CPU-load history (the platform's own timestamped ring buffer; each entry has freeMemoryKB and cpuLoad5min, and the Java columns totalJavaKB, freeJavaKB and directJavaKB when the hub sends them; all are numbers)
- `activeAlerts`: the hub's own firing alerts right now, each with `key` and `message` (low memory among them); "unavailable" when the hub's alert feed cannot be read
- limit caps the most-recent entries returned (default 100); limit=0 returns all (the hub may hold thousands of rows)
- Cursor mode pages within the limit-filtered entries; with limit=0 + cursor it pages the FULL ring buffer (every history row, not just a limit-filtered window). Pass "" for the first page and iterate nextCursor (page size 100)

[[LEGACY]]**hub_list_captured_states (list saved device-state snapshots):**
- Storage limit is configurable (default 20; `maxCapturedStates` setting). When the store is full, the oldest snapshot is auto-deleted to make room for a new capture.
- The response reports `maxLimit` (the retention cap) and, when near/at the cap, a `warning` field: "Approaching limit" within 4 slots of the cap, "At maximum capacity" once full (the next capture will evict the oldest).
- **Cursor pagination:** page size 50. Omit the cursor for an unbounded list; for paging pass an empty string for the first page and iterate `nextCursor`.

[[/LEGACY]]**hub_call_gc (force JVM garbage collection):**
- Returns the hub's answer in `reply` (`DONE`) and the time in `timestamp`. Any other answer is `success: false`.
- It does not report the memory freed. Compare `freeJavaKB` in hub_get_memory_history before and after; the hub samples it every 5 minutes. Free operating-system memory (`freeMemoryKB`) does not show a collection, because the Java heap keeps the memory it has reserved.

### hub_get_logs

- `mode` is one Logs page tab or a list of them: locationEvents holds mode, HSM and variable changes, hubEvents reboots, backups and low memory. A list takes only arguments every listed tab accepts, and pageSize, which there also sets the MCP log's limit (50 rows per tab without it).
- `limit` defaults to 100 rows for past, locationEvents and hubEvents, 20 for devices and apps, 50 for mcp and every row elsewhere. A call with `cursor` or `pageSize` has no default limit, so its pages reach every matching row; a `limit` passed with them caps the whole list.
- An unpaged past read over the response size limit cuts its messages to 200 characters (`truncated: true`), then leaves out its oldest rows if it must, counted in `rowsOmitted`. A paged one ends the page early instead, with whole messages, and nextCursor continues with the next row; only a row too large to fit on its own is cut. An empty past log (`total: 0`) read without deviceId or appId carries a `note`: after a past-log delete the hub logs nothing until it reboots. The hub itself keeps about the first 4,100 characters of a log message, and pattern searches only those. A message of several lines comes back whole, except under `deviceId` or `appId`, where the hub returns its first line only.
- devices and apps rows: `pct` is the row's share of all device (or app) run time, `pctTotal` its share of the time the statistics cover (`devicesUptime` or `appsUptime` in `summary`).
- `pattern` is a case-insensitive regex without backreferences. past searches name and message; scheduledJobs and runningJobs name and methodName; locationEvents and hubEvents name, descriptionText and value; mcp component and message; the other tabs name. `patterns` adds more regexes and `pattern` counts as one more entry: a row is returned when any of them matches, or every one with `patternMode: 'all'`.
- `since` returns rows after the given time, so passing a returned row's time never repeats that row; `until` returns rows at or before it. A time with no zone is hub time.
- `minLevel` (past and mcp) keeps rows at that level or more severe, in the order trace, debug, info, warn, error; a row whose level is none of these is left out. It replaces `level`: passing both (other than `level: 'all'`) is refused.
- `summary: true` (past and mcp) returns counts instead of rows, over every row that passes the other filters: level or minLevel and pattern/patterns in both modes, since/until and deviceId/appId in past only, component[[LEGACY]] and ruleId[[/LEGACY]] in mcp only. limit and cursor (and pageSize, which only past takes) do not apply, and a non-empty cursor is refused. past returns `total` and `matched`, mcp `totalStored`, `matched` and `currentLogLevel`; both add `byLevel` (lowercase level to count) and `bySource` (past: the row's `name`, mcp: its `component`), busiest first and at most 50, with `sourcesOmitted` counting the rest; a row with no level or source counts under `""`.
- A past row whose time cannot be read passes `since`/`until`, in rows and in summary counts; `timeFilterUnparseable` says how many did.
- The stats and job tabs (devices, apps, scheduledJobs, runningJobs, hubActions) share one read of the Logs page, kept for 30 s, and past over a budgeted transport keeps its background read for 30 s too; the `snapshot` block shows when a read was taken. With `fresh: true` those modes use a kept read only if it is about 5 seconds old at most, and otherwise read again, which over a budgeted transport can answer `in_progress` like any other read; repeat promptly after an `in_progress` answer, because a repeat more than about 5 s after the read lands reads again. cloudCalls, locationEvents and hubEvents are read on every call, and mcp is served live from the app's own log, not cached; none of them takes `fresh`. `fresh` and `summary` take no cursor page: pass `fresh` with cursor `''`, then follow nextCursor without it, since later pages reuse the first page's read while it is kept (30 s). A later page of those tabs that comes from another read carries `snapshotChanged: true`: its rows may repeat or miss some, so start again with cursor `''` for one consistent list. A past, locationEvents or hubEvents nextCursor also carries the first page's newest row time and its `since` and `until` as times, so a page read again later skips rows that arrived since, keeps the first page's window (a different `since` or `until` passed with it is ignored; start again with cursor '' to change it), and continues where the last page ended. A mode list already returns first pages, so it takes no cursor.

### hub_delete_logs

- Every mode but `mcp` needs `confirm: true`; none can be undone. `jobId`, `appId` and `deviceId` apply to `scheduledJobs` only.
- `past` empties the hub's past log, and the hub then writes no new past-log rows until it reboots (hub_reboot(confirm=true)). The MCP log, rebuilt from the past log, loses every entry written before that reboot, those logged after the delete included: entries from before the last app update or hub restart at its next read, if it has not been read since, and the rest at the next app update or hub restart. To clear the past log and keep logging, use hub_reboot(confirm=true, purgeLogs=true) instead.
- `scheduledJobs` takes exactly one of `jobId` (one job, like the Logs page's Delete button; system jobs cannot be deleted), `appId` or `deviceId` (every job of that app or device, a positive whole number as a string or an integer). The owner is guarded like the owner itself: a device outside this server's device access, a protected app, and for a per-client token the MCP app itself are refused. An owner with no listed jobs returns `success: false` and nothing is deleted. Otherwise the owner's jobs are read once from the Logs page (a read at most about 5 s old) and each is deleted like a `jobId` one, so the result reports the hub's answer for each: `deletedJobIds`; `alreadyGoneJobIds`, jobs the hub no longer had, such as a one-time job that had just run; `failedJobs`, each with `jobId` and `error`; and `notSentJobIds`, when the call's time ran out first. The last three appear only when they hold something, and `success` is `false` when a delete failed or was not sent: repeat the same call for the jobs still listed. The app or device schedules jobs again only if its own code does, for example when its settings are saved. When the read of the jobs list is still in progress nothing is deleted: repeat the identical call promptly (within a few seconds).
- `appRuntimeStats` zeroes every app's App Stats busy time and returns this app's row before and after; section slow_ops explains the per-app load limiter it clears. `deviceRuntimeStats` zeroes every Device Stats row's total and count; the rows stay listed.

### hub_report_issue

With the opt-in advanced setting "Keep recent errors for bug reports" (off by default), reports include up to ten recent server errors kept in app state (they survive native log rollover), in a section ahead of the native log history. With it off, reports read errors from the native log history only. On a bug report with no `failingTool`, the newest retained error inside the report's log window that names a tool supplies it for the title and the prefilled form field only; the result marks it `failingToolSource: "retained_error"`, and the log scope stays whatever the caller passed. Privacy controls also apply to retained errors; hub_delete_logs(mode='mcp') clears them.

Rule routing: [[LEGACY]]a legacy custom MCP rule-engine rule id goes in the `ruleId` param; [[/LEGACY]]a native Rule Machine rule/app goes in the `nativeAppId` param.[[LEGACY]] They are different engines -- do not cross them (each scopes the report's logs to its own engine).[[/LEGACY]]

Issue-type routing: `issueType` picks the GitHub issue template behind `submitUrl` -- `bug` opens the bug-report template, `enhancement` the feature template, `agent_behavior` the agent-behavior template -- and sets the report heading and the title prefix (`[bug]` / `[feature]` / `[agent-behavior]`) with it. Filing a feature request as a bug lands the user on the wrong form, so pick the type before you call.

**Before filing a bug.** The result carries `preflight` (bug and agent_behavior reports) and `missingContext`; resolve both before handing the user the link. On a bug, preflight asks you to raise the MCP log level to debug (`hub_set_log_level`), reproduce the failure, and then attach the debug lines from `hub_get_logs(mode='mcp')` via `clientLogs` -- the report itself only embeds error/warn entries, so debug output reaches the maintainer only if you paste it. That step is present only when the level is not already debug. Then attach logs from EVERY source -- `hub_get_logs(mode='past')` for the native hub log around the failure and the client host's own MCP log via `clientLogs`. In `privacyMode='public'` the verbatim and client-log sections and the raw log text are withheld unconditionally -- a placeholder names how many lines were held back, and there is no override; `includeRawLogs` only matters in private mode, where `false` withholds the same content. A misspelt `privacyMode` is refused, so `public` never falls back to private mode, and so is a bad `issueType`, include flag or `logWindowSeconds`. The link also prefills the MCP server version, hub firmware, client and failing tool, and labels the issue `diag-prefilled` so a tool-generated report is recognisable. In both modes the value after a name the server treats as a secret (password, token, API key, PIN, lock code, cookie and the like) is hidden, in the title and prose fields too. A short letters-only value after a colon or a spaced = (`clientSecret: swordfish`) and a credential in a sentence or under an unusual name stay, so read the report and remove them before filing. The settings snapshot prints posture only (no hostname, no token), which is why it is kept in public mode.

**What to pass.** `llmClient` is the host app plus version (`Claude Code 2.1`, `Claude Desktop`, `Claude.ai web`, `ChatGPT desktop`, `Cursor`); `Claude` alone is not enough -- ask the user. When the server has no client self-report, or it names a transport wrapper (mcp-remote, mcp-proxy, fastmcp-remote, supergateway, or the Python SDK default identity those bridges send -- `mcp 0.1.0`, or `mcp` with no version), the result says so in missingContext: ask the user and never infer the host app or model from context. Wrapper detection reads only what THIS request self-reported; nothing is carried over from an earlier one. A legacy client names itself on `initialize` alone, so an ordinary tool call from one reports `not reported on this request` and the tool asks the user instead. `llmModel` is the model behind it (`Claude Opus 5`, `Sonnet 5`, `Haiku 4.5`, `GPT-5`); ask if unknown. `verbatimToolCalls` takes the exact failing call (tool name and args JSON) and the exact raw response or error text copied from the transcript -- never a paraphrase, the real wording is usually the diagnosis. `clientLogs` takes raw log lines from the client host for the failure window (Claude Desktop writes `mcp-server-*.log`; Claude Code has its own debug log), and also takes pasted `hub_get_logs` output. An `agent_behavior` report asks for `stepsToReproduce`, `verbatimToolCalls` and `clientLogs` exactly as a bug does, and renders the same sections.

**Formatting the prose fields.** Put stack traces, JSON or tables in `expected`, `actual` or `stepsToReproduce` inside ``` fences, or indent every line -- an unfenced, unindented line over 100 characters is re-wrapped at word boundaries and a pasted payload loses its shape. Line breaks in `title` become spaces, as an issue title is one line.

**Log scoping.** `includeUnrelatedRecentLogs` defaults to false and only ever matters once the report is scoped: with no `failingTool`[[LEGACY]], `ruleId`[[/LEGACY]] or `nativeAppId` set, nothing is scoped out and the flag is a no-op.

**What the report already carries.** The server reads the client name/version this very request declared and the protocol version it states (both visible in `hub_get_info.mcpClient`), whether the request came over the cloud relay or the LAN, and a snapshot of the app's toggles (read/write masters, developer mode, per-tool overrides, local and cloud access, Origin enforcement, time budgets), the number of protected apps, the limits of a per-client token (its name in private mode only) and the hub's uptime, free memory, database size and safe mode. Hub Security is reported as a boolean only.


### hub_list_devices

**Source.** A call whose scope is not empty reads the hub's Devices page once (an empty `authorized`/`owned` scope answers without a read): labels, room, driver, protocol, disabled flag, lastActivity and current states (string values, no units) for every device, plus the capability feed when capabilities are needed. `format='detailed'`, or `fields` naming `attributes`/`commands`, adds one read per listed device (typed values with units, commands with arguments, `driverNamespace`); such a page can end early with `budgetLimited: true` and a `nextCursor`, and a device whose read fails is listed with `metadataUnavailable: true` and `partial: true`.

**scope.** `authorized` (default): selected devices plus this app's children, or every device with the allowlist bypass on. `all`: every hub device as `{id, label, name, driver, room, protocol, disabled, mcpAuthorized}` with `mcpAuthorizedCount`/`unauthorizedCount`; formats summary and ids only, and no state filters. `owned`: the virtual devices this app created.

**Summary record.** `{id, label, name, driver, room, disabled, deviceNetworkId, lastActivity, currentStates}` plus `protocol` (zigbee/zwave/matter/network/bluetooth/virtual), `parentDeviceId` on child devices, `mcpManaged`, `linked` (Hub Mesh) and `tags` when they apply. `label` is the display name; group by `parentDeviceId` to count a parent's children.

**Filters** apply before paging, and a device must pass every one given: scope, `disabled` (true = only disabled, false = only enabled), `labelFilter` (label substring), `capabilityFilter` (exact capability name), `roomFilter` (exact room name), `tagFilter` (one tag or a list, without the `#`: each matches the start of a tag, ignoring case, as the Devices page's # search does, and a list needs every entry to match, so `["power:", "batterySize:AA:"]` finds devices with both; not with `scope='all'`), `stateFilter` (`{"switch":"on"}`: every named attribute must read that value, compared as stored; a credential-named attribute is refused while Hide passwords and credentials is on, and an `accessToken` one while Hide access tokens is on), `staleHours` (no activity for that long; never-active devices count as stale), `changedSince` (active at or after epoch ms or ISO-8601 with an offset; a returned `lastActivity` round-trips). A device the capability feed does not list (for `capabilityFilter`) or whose `lastActivity` does not parse (for `staleHours`/`changedSince`) is excluded and named in `metadataUnavailableIds` with `partial: true`; a record showing `capabilities` or `buttonCount` for a device the feed does not list carries `metadataUnavailable: true`. A zero match carries `capabilityFilterMatchedKnownCapability` or `roomFilterMatchedKnownRoom` to tell a typo from an empty result. If the capability feed cannot be read or lists no device the response carries `capabilitiesUnavailable: true` and capabilityFilter matches nothing.

**Projection.** `fields` (format summary or detailed only) picks record fields (`id` always kept): id, label, name, driver, room, roomId, disabled, deviceNetworkId, lastActivity, protocol, parentDeviceId, mcpManaged, linked, tags, notes, source, currentStates, capabilities, attributes, commands, orphan (its parent device is gone), user (user-installed driver), defaultCurrentState, meshEnabled (shared over Hub Mesh), homekit (exposed to HomeKit; false while the HomeKit integration is off), showOnHome, dashboardTypes, defaultIcon, remoteDeviceUrl (a linked device's page on its source hub), buttonCount (button devices only; 1 when the driver reports no numberOfButtons). With `scope='all'`, `fields` takes identity fields only (the refusal lists them). `attributeNames` (format summary or context only) picks the attributes in `currentStates` and context lines; the default set is switch, level, motion, contact, presence, lock, temperature, humidity, illuminance, battery, power, energy, thermostatMode, thermostatOperatingState, heatingSetpoint, coolingSetpoint, speed, position, valve, water and smoke. An explicit set that matches nothing in context returns `attributeNamesMatchedNoAttributes: true`.

**format='ids'** returns `{deviceIds, count, total}`. **format='context'** returns `summary`: `Mode:`, `HSM:` when available, `Devices: N of M` (with the next cursor when more remain), then `- Label (id, room) - Cap1, Cap2; attr=value` lines; it pages at 50 unless `limit` is set. A cursor past the end (the result shrank between pages) returns an empty last page.

**deviceIds** keeps only those devices (string or integer ids), applied with the other filters before paging. Ids outside the scope come back in `deviceIdsNotFound`; duplicates are refused.

**waitFor** (needs `deviceIds`, 1 to 20; not with a cursor or `scope='all'`) takes hub_get_device's waitFor keys plus `mode`: `all` (default) converges when every listed device matches, `any` on the first. An id outside the scope is refused before waiting. Each check reads the Devices page once for all of them (string values, no units). The listing comes from the last check, plus a `waitFor` block `{attribute, expected, mode, converged, convergedCount, elapsedMs, polledCount, devices: [{deviceId, finalValue, matched}]}`; `readError`, `neverReported` and `nonNumericAttribute` are per device. Use it to confirm a hub_call_device_command `commands` batch: one call to fire, one to confirm.

### hub_get_device

Use when you need a single device's complete profile — e.g. to discover which commands it supports and which attributes it has reported before calling hub_call_device_command. Attributes are reported current states only (details mode says so via `attributeCoverage`): an attribute the driver declares but has never set is absent, not unsupported. For a multi-device listing use hub_list_devices instead.

**Dependents.** `mode='details'` with `sections=['relationships']` lists every app that uses the device in `appsUsing` -- check it before deleting, disabling or replacing a device. The list joins the device page's own list with the apps only the platform's app-usage lookup reports (the page leaves some out, such as Easy Mobile Dashboards that show every device). Rows carry id, name (the app type), label, trueLabel, disabled and `source`: `devicePage`, or `platform` for a row only the lookup reports. A `devicePage` row for a legacy Hubitat Dashboard that has the device selected carries `legacyDashboard: true`. A `platform` row carries `parentAppId` when the hub's Apps list places it under a parent, and `notAddedByUser: true` when the app is missing from the Apps list or hidden there (itself or its parent): an app the hub created on its own, such as the Easy Mobile Dashboard it keeps for every room and for All Devices, not something the user set up. The Apps list is read only when the lookup reports such rows. `appsUsingCount` is the larger of the device page's own count and the rows listed. `platformLookup: "unavailable"` means the lookup failed, so such apps may be missing; `appListLookup: "unavailable"` means the Apps list could not be read, so `platform` rows lack those markers. `countMismatch` flags a device page whose count disagrees with its list, and `appsUsingError` a device page list in an unexpected shape. `parentApp` is the device's parent app, by id, name, label and parentAppId. The list is whole by default; `dependentsCursor: ""` pages it 100 at a time, adding `dependentsTotal` (the row count of the whole list) and `dependentsNextCursor`.

Only query devices the user has mentioned or that are relevant to their request. Do not probe random devices.

To read one attribute, take it from `attributes[]` by name; an absent entry means the driver never reported it.

**waitFor** (summary mode only) blocks until an attribute matches, then returns the summary from the last check plus a `waitFor` block `{attribute, expected, converged, finalValue, elapsedMs, polledCount}`. One call replaces client-side read-and-sleep loops: confirm a command took effect, wait for a sensor threshold, detect that Z-Wave inclusion finished. Each check reads the device once; the first check is the summary read itself. Values are compared as stored; `finalValue` is masked as hub_get_device masks it.
- Keys: `attribute` plus exactly one of `expectedValue` / `expectedValues`. `comparator`: eq (default, value in the set), ne (a non-null value not in the set), gt/gte/lt/lte (numeric threshold in `expectedValue`), between (inclusive `[low, high]` in `expectedValues`); a numeric comparator never matches a null or non-numeric value. `stableForMs` (default 0, below timeoutMs): the match must hold that long, and a value that leaves the condition restarts the window. `timeoutMs` 100-60000 (default 5000). `pollIntervalMs` 50-5000 (default 200, clamped to timeoutMs) is the target cadence: each check's read time comes off the sleep, down to half the interval. Unknown keys are refused.
- A wait that does not converge is not an error: `converged: false`, `timedOut: true`, the last `finalValue` and `transitioning` (the value was still changing). `neverReported: true` means no value all window (often a misspelled attribute); `nonNumericAttribute: true` with a `note` means a numeric comparator met a non-numeric value. `readError: true` means a read failed on some check, which counted as no value; `interrupted: true` means the hub reloaded mid-wait.
- On the cloud relay, or with a LAN time budget set, the wait ends by the request deadline: `budgetLimited: true` with `budgetNote`, `requestedTimeoutMs` and `timeoutMs`; wait again in a new call. A `stableForMs` that cannot settle in the time left is refused.
- The wait BLOCKS the request and queues concurrent MCP calls; keep timeoutMs tight. A credential-named attribute (lockCodes, a PIN or code) reads as the redaction marker while Hide passwords and credentials is on, and a wait on one is refused, since a match would confirm a guess; so is a wait on an `accessToken` attribute while Hide access tokens is on.

### hub_list_device_events
- Higher limits (50+) may slow the hub; default limit applies otherwise.
- When `limit` leaves out matching events, the result has `truncated: true` and `matchedCount` (all that matched). Raise `limit` (max 500), or read a shorter window with `since` and `until`.
- With neither deviceId nor appId the call returns the location events and the hub's own events (the Logs page's Hub events: reboots, `lowMemory`, startup), newest first, each row tagged `kind: 'location'` or `kind: 'hub'`; `attribute: 'lowMemory'` finds low-memory restarts. A failed hub-events read keeps the location events and adds `hubEventsError`.

- `attribute` filters by event name. For a device it is an attribute (e.g. `switch`); for location-level events it accepts one of `mode`, `hsmStatus`, `hsmAlert`, or `variable:<name>` for a hub variable.
- `until` (same formats as `since`) ends the window inclusively, so `since` + `until` returns one bounded slice, e.g. what happened between 02:00 and 02:15. The response echoes it as `untilTimestamp`. `hoursBack` (default 24) always counts back from now, not from `until`: `until` without `since` cuts the window that starts `hoursBack` hours ago, and an `until` before that start is refused. For a slice further back, pass `since` + `until`.
- Device event rows add `type` (e.g. `command`, `physical`, `digital`), `producedBy` (what caused the event: `{name, appId}` for an app or rule, `{name, deviceId}` for a device, or `{name}` alone such as `Unknown app`), and `triggered` (the app subscriptions the event fired: `[{name, appId, handler}]`) whenever the hub records them. Commands appear as `command-<name>` events (e.g. `attribute: 'command-on'`); their `producedBy` answers "why did this device turn on". A button's own `pushed` row lists the rule it fired in `triggered`, and the device that rule commanded carries that same `appId` in its `producedBy`. Button Controller rules are auto-named like `<button>: button 1 pushed`, so `name` is the app's label, not a description of the event.

### hub_get_compatible_devices

- Requires the Read master.
- Filter by brand, protocol (Zigbee|Z-Wave|Matter|LAN|...), deviceType, or a free-text query; paginated (cursor).
- Summaries by default; set `includeInstructions=true` (with a narrow filter) for the HTML-stripped step-by-step instructions.
- `brand` filter is a brand substring, e.g. 'Aeotec'.
- `protocol` filter is a protocol substring, e.g. 'Zigbee', 'Z-Wave', 'Matter', 'LAN'.
- `deviceType` filter is a device-type substring, e.g. 'Dimmer', 'Water Sensor'.
- `includeInstructions`: use with a narrow filter; pages are smaller in this mode.
- `query` matches brand, name, product number, device type and driver name.
- `cursor`: pass "" (or omit) for the first page, then iterate `nextCursor`. Page size: 40 (summary) / 12 (with instructions).
- Rows carry brand, name, deviceType, productNumber, protocol, driverName, deviceTypeId, id, supportedHubs, integrationAppName, appTypeId and zwaveAllianceId.
- The hub fetches this catalog from the cloud. When it returns an empty list the tool says so with `success: false`: an empty catalog usually means the hub could not reach the cloud, so check its internet access; changing the filter will not help.
''',

        builtin_app_tools: '''## Installed-App & Native-Rule Tools

Protected apps selected in the MCP server Hubitat app UI refuse generic app/native-rule and Easy/legacy Dashboard mutations even with Developer Mode enabled. Creating children under protected parents is also refused, and so is deleting a device a protected app uses or owns (this server's own use of a device does not count). The MCP instance is selected once on new installs and upgrades; later choices, including an empty list, persist. Reads and dedicated Developer Mode settings/package maintenance remain available. Change this list on the app's Advanced page in the Hubitat UI, then click Done on the main page to apply it.

Tools use the universal Read/Write masters and per-client grants. Native document reads use read access; document writes and all native form operations require write access, confirm=true and a recent hub backup.

A single tool can also be switched off under **Advanced: Per-tool Overrides**. A call to it then fails with "…is disabled in Advanced settings (Per-tool Overrides)…". Re-enable it on the same MCP Rule Server settings page.

### hub_read_apps_code — installed-app reads

- **hub_list_apps(scope='instances')** lists every installed app, disabled ones included, as a flat tree with `parentId` pointers. Built-in apps have `user=false`, user-installed apps `user=true`. A hidden parent is left out and its children move up to the nearest visible ancestor. `filter`: `builtin`, `user`, `disabled`, `parents` (apps with children, such as Rule Machine), `children` (individual rules and scenes). `appTypeId` is the type's code-class id, the same id as its scope='types' row, `hub_get_source(type='app', id)` and the hub's /app/editor/<id> page, or null when the hub omits it. Some built-in child types (Rule-5.1) are missing from scope='types'; for those, the parent's appTypeId names the parent app. A retired app type carries `deprecated: true`.
- **hub_list_apps(scope='types')** lists community types (Apps Code, first) and built-in types. Each row adds `system`/`isBuiltIn` (true for built-in) and `menu`, the Apps/Automations/Integrations tab the type declares, null when it declares none or for a community type outside the hub's apps catalog (a child-app template). If the catalog read fails, community types still list, with `menu` null, no built-ins and a note. `filter` and `includeHidden` apply to scope='instances' only: scope='types' refuses any `filter` and `includeHidden=true`. When the Apps Code list itself cannot be read the call returns success:false; nothing is listed from elsewhere.
- **hub_list_libraries** rows carry `usedByAppTypes` and `usedByDeviceTypes` as the hub's Libraries Code page shows them: text naming the app and driver types that include the library, empty when none do. `lastModified` is when its code was last saved. Read its source with hub_get_source(type='library', id).
- **hub_get_app_config** renders one page as opening it in the UI does, which runs the app's page code.
  - The page's links are in `page.hrefs`: `{page, title}` for a sub-page, `{url, title}` for an external link, with the summary the page prints under a link as `description`. A sub-page's own links are in its `page.hrefs` (Room Lighting's optionsOnPage is linked from onMeansPage). A linked page's inputs are not in `sections`: read them with `pageName`.
  - `controls` are the page's buttons and links as hub_set_rule(operation='form') (Rule Machine) or hub_set_native_app(operation='form') returns them; activate one there by passing its controlId as a step's activate value after opening the same page.
  - On a Rule Machine rule a paragraph holding a disabled action or trigger reads `{text, disabled: [...]}`, listing the text of each disabled row it holds; a `page.hrefs` entry whose summary holds one (the main page's action link) carries the same `disabled` list. On selectActions (Button Rule: selectActionsX) a disabled action's `disable<N>` control reads 'Enable Action', and the control named `<N>.0.<bool>` carries that action's text; N is the action index, not the row position. The button toggles: never replay a click whose response was lost. hub_set_app_disabled disables the whole app.
  - `pageNote` appears when the hub rendered another page than `pageName`: the app reaches that page only through its link, so open it in a form workflow.
  - Each input carries the fields hub_set_native_app(operation='form') returns; a device picker adds `selected`, its devices with labels. `unsupported` lists page parts a form cannot drive, such as a community app's create button. When the page cannot be modelled, `formError` says why: inputs carry no values and there are no controls.
  - `appType.namespace` and `appType.name` name the type; `appType.system` and `appType.menu` are the fields hub_list_apps(scope='types') gives for every type at once.
  - `includeSettings=true` adds the raw settings map: 500-1000 app-encoded keys on large apps (Room Lighting stores per-device scene levels as `dm~<deviceId>~<scene>`). Secrets read `***redacted (password)***`: every setting the hub types as a password, on any page, and free-text settings with credential-shaped names (password, pass, psw, secret, token, API key, credential, cookie, session, bearer, PIN, lock or alarm code, ...). A URL query parameter whose name looks like a credential by the same test (an HTTP action's `apikey=` or `token=`; `key=` or `sig=` reads as stored), the password in a URL's `user:password@` (one holding a raw `/` cannot be told from the path and is not masked) and every parameter of a lock-code custom action (setCode, whose parameters carry the PIN) and any of four or more digits on another lock or keypad action read the marker too, in the settings and in the page's inputs, links and text (matrix `;` and fragment `#` parameters too); other free-text values are not recognised. OAuth accessToken settings follow the Hide access tokens setting. Page inputs read as in the form tools: a password input carries no value and `redacted: true`; a credential-named text or number input reads the marker, while a toggle or picker reads as stored. A value masked in `settings`, `appState` or a rule's local variables, and, even without `includeSettings`, the stored value of every secret setting, on any of the app's pages (when App Status cannot be read, `pageTextNote`, here and in a form result, says a password another page declares can show, and `configPageErrorNote` that only URL secrets and lock codes are masked in `configPageError`), is masked wherever the page's display text (link URLs included) prints it too, never in an id or control id, a name, a type, a page name, or the value of an input with options, a device picker or a mode input, which are sent back as they are. A secret setting's value of 1-3 characters masks every standalone occurrence of it in display text (a PIN "13" masks "13" in titles), but not inside a longer word; a shorter `appState` or local-variable value is not searched for. Masking is best effort: a secret under an ordinary name can be missed, and harmless text equal to a masked value is masked with it. A credential-named toggle is not a secret and reads as stored, and neither is a Rule Machine rule's or Button Rule's setting by its name, which comes from the app (its password-typed settings, lock-code parameters, URL secrets and credential-named local variables stay masked); another app's credential-named text setting holding `true` or `false` stays masked. With Hide passwords and credentials turned off in the MCP app's settings, secrets read as stored too. When the setting types cannot be read the map is withheld and `settingsNote` says why.
  - `includeStatus=true` adds the app's App Status lists, for any app and also with `summary=true`: `appState` (the app's stored state as `[{name, value}]`; a community app's working data, a webCoRE piston's definition, logs and trace), `eventSubscriptions` and `scheduledJobs`. With Hide passwords and credentials on, a value whose name looks like a credential (a session cookie included) reads `***redacted (password)***`, also inside nested maps and lists, where a key is judged on its own and after its parent's name (a bare `code` under `lockCodes`) and a `{name, value}` row by its name; in `eventSubscriptions` and `scheduledJobs` map data is masked by key name the same way, while string data (a hub stores `subscriptionData` as a string such as `"3"`) is shown as the hub stores it, except that a credential-named URL query value or a URL's `user:password@` password in it is masked, as in any `appState` string; in a rule with a lock or keypad action, that action's code (four or more digits) is masked in the `appState` texts too; every `appState` row that carries a marker (by its name, an access token, a URL secret or a lock code, nested values included) has `redacted: true`, and its value must not be written back; `statusRedactionNote` says so. Access tokens (an `accessToken` entry, each per-client token in `clientTokens`) read `***redacted (access token)***` whenever Hide access tokens is on, and always for a per-client token; `statusRedactionNote` also says whether an app's stored token is shown; for a per-client token it says both are always hidden. A status page that carried no app state reads `appState: []` with `appStateMissing: true`, unlike an app whose state is empty. When the lists would push the response past the size cap (a webCoRE piston's state can), `appState` lists names only with its values omitted, `statusTruncated` is true and `statusTruncatedNote` says what was cut; if that is still too large, `eventSubscriptions` and `scheduledJobs` are cut too, with `eventSubscriptionsTotal` / `scheduledJobsTotal` giving their full counts, and as a last resort `appState` is left out with `appStateTotal` giving its count. When the status page cannot be read the three lists are omitted and `statusNote` says why. hub_get_rule counts a rule's subscriptions and jobs from the same read.
  - A type='mode' input's `value` is its stored setting. Day Lights uses ten of them for per-mode levels, gated by `useModeOverrides`; most apps use one as an "only during these modes" restriction.
  - **Mode gating in the built-in apps.** The hub has no "modes in use by" list, so read each app; resolve mode IDs with hub_list_modes.
    - **Notifier** — `modes` (mode ids) on `moreOptions`; restricts.
    - **Motion Lighting** — `onModes` / `offModes` (names) on `onOptions` / `offOptions`, gated by `useModes`: the modes in which turning on or off is disabled.
    - **Room Lights** — `modes` holds mode IDs (e.g. ["1","2","3","5"]) with `schedTypeL:"Hub Modes"`: per-mode settings, not a type='mode' input.
    - **Thermostat Scheduler** — `modesR` (names, `moreOptions`) restricts; `schedTypeL:"Hub Modes"` on the main page selects per-mode settings. Only `modesR` is a type='mode' input.
    - **Simple Automation Rules** — `modes` (names); restricts.
    - **Button Controller** — no app-level mode key; each child Button Rule uses Rule Machine Mode conditions.
    - **Basic Rules** — `trigCapab:"System Mode"` with `mode` (names, titled "Becomes") is a trigger, not a restriction, although it is a type='mode' input. "Set mode" is one of its actions.
    - **Rule Machine** — mode restrictions and Mode conditions, read with the rule tools.
    For a community app, read its type='mode' inputs or its source.

### hub_list_hpm_packages — HPM package state introspection (in hub_read_apps_code; Read master required)

- **hub_list_hpm_packages** — return all packages tracked by Hubitat Package Manager with full component inventory
  - If hpmAppId is omitted, HPM is auto-discovered by scanning installed apps for type="Hubitat Package Manager"
  - Each package: manifestUrl, packageName, version, beta, author, apps[], drivers[], files[]
  - Each app/driver component: id (UUID), name, heID (Hubitat code ID or null), required, version
  - files[] entries have no heID (File Manager assets tracked by name only)

- **hub_list_hpm_packages with includeDrift=true** — also cross-reference HPM tracked state against what is installed on the hub (attached under a `drift` key)
  - Surfaces missing-required (required=true but heID null), orphan-app (heID recorded but code no longer in Apps Code registry), and orphan-driver (heID recorded but code no longer in Drivers Code registry) signals
  - Optional packageFilter (case-insensitive substring) narrows to specific packages
  - Response: packagesChecked, packagesWithActionableDrift (packages with at least one actionable signal), totalDriftSignals (actionable drift only -- not data-quality warnings), drift[] array (one entry per package with signals or dataQualityWarnings; drift[].length may exceed packagesWithActionableDrift when data-quality-only packages exist), summary sentence, orphanDetection ({enabled, reason?}), orphanDriverDetection ({enabled, reason?}), limitations note
  - Data-quality warning types in dataQualityWarnings[]: heid-whitespace-normalized (padded heID normalized; component KEPT), heid-non-scalar-dropped (non-scalar heID; component DROPPED), empty-heid, skipped-malformed-component
  - Limitation: heID-presence-only; HPM stores no source hashes so post-install edits via hub_update_app are not detectable

### hub_manage_native_rules_and_apps (11 tools) — read, trigger, AND full CRUD on native RM rules

Rule runtime control surface (hub_list_rules = Read master; hub_call_rule and the private boolean = Write master):
(hub_list_rules, hub_call_rule, hub_set_rule_private_boolean and hub_get_rule are also in hub_manage_rule_machine, with hub_set_rule. The reads hub_list_rules and hub_get_rule are also in hub_read_rules.)

- **hub_list_rules** — lists Rule Machine 5.x rules and Visual Rules, each with its **kind** ("ruleMachine" | "visualRule", which adds **version**), a live **status** ("active" | "paused" | "stopped" | "disabled" | "unknown"), the **disabled** and **paused** booleans (omitted when unknown) and, only when detected, **requiredExpressionFalse: true**.
  - **disabled** is the app's red-X flag from /hub2/appsList.
  - **paused** and **stopped** come from Rule Machine's name decoration: the text the appsList name adds to the RMUtils label ("(Paused)", "(Stopped)", "(Required Expression false)"), compared with markup stripped, sets the flag; a rule literally named "... (Paused)" is not flagged. Labels and names come back without the decoration.
  - The name shows one decoration at a time, so a decorated row also reads that rule's own paused/stopped state. If that read fails, or a flag is stored as neither true nor false, the name decides and the row carries **statusSource: "name"** (ids in **statusSourceNote**). The decoration refreshes when the rule's page renders, which hub_call_rule's stop, start, pause and resume do (its note says when they did not); a stop made elsewhere shows once the page is next opened (hub_get_app_config(appId: <ruleId>) opens it).
  - **status** precedence is disabled > stopped > paused > active; the booleans stay independent (a paused rule disabled later reads disabled:true, paused:true, status:"disabled").
  - **unknown**: when /hub2/appsList cannot be read, every rule is unknown, the list is unfiltered (deleted rules may linger) and the result carries **statusNote**; when one rule's entry lacks data, only that rule is unknown.
  - For one rule's state call hub_get_rule. Button Rules, Basic Rules and other classic apps (Room Lighting, Notifier, Button Controllers) are listed, with their disabled flag, by hub_list_apps (scope='instances'; nameFilter matches the app type too, so 'Button Rule' finds Button Rules). A Visual Rule is never stopped, and a rule whose document the hub stored but did not activate still lists as active: the app list does not say, so read **activated** with hub_get_visual_rule. When /hub2/appsList cannot be read, Visual Rules are not listed and the result carries **visualRulesNote**.
- **hub_call_rule** — run, stop, start, pause or resume one or more rules (ruleId takes an id or an array): Rule Machine rules and Button Rules, and Visual Rules for pause, resume and actions (Visual Rule Builder 1.0 rules are refused). Each rule is acted on in turn, with per-rule results and failedRuleIds on a partial batch (and remainingRuleIds for a 2025-11-25 client the time budget stopped); see hub_call_rule below.
- **hub_set_rule_private_boolean** — set the private boolean of one or more Rule Machine rules in one RMUtils dispatch (ruleId takes an id or an array; Boolean or lowercase "true"/"false" only); hub_get_rule reads it as health.privateBoolean. Each rule's flag is read back for up to two seconds after the dispatch; a rule whose flag does not show the value returns success:false with `unconfirmedRuleIds`. A call naming a disabled rule is refused whole before the dispatch, since a disabled rule ignores it. It is the only rule tool that dispatches through RMUtils, so the per-app load limiter can refuse it; a refusal changes nothing, and resetting the app runtime statistics (hub_delete_logs(mode='appRuntimeStats', confirm=true)) then retrying clears it.
- Every id is checked before anything is dispatched: an id with no app, or an app that is not a rule (the Rule Machine parent app, a Basic Rule, any other app), refuses the whole call, a batch included; a lookup that fails refuses it too, with success:false. The refusal names the tools that list each kind of rule id.

Native CRUD (also requires the Write master):
- **hub_set_native_app** — create, update or drive the forms of every classic app other than Rule Machine rules (see set_native_app_reference). Rule Machine rules use hub_set_rule.
- **hub_set_app_disabled** — the red-X enable or disable of any app; reversible, and read back after the write.
- **hub_delete_native_app** — soft delete by default (refused while children exist), or force=true. It saves a snapshot first; hub_restore_backup re-creates the app from backup.backupKey.
- **hub_clone_native_app** — Hubitat's appCloner copies the app with its child apps and pause state, so a clone of an active app is active. A copy of a stopped rule starts running: stop it with hub_call_rule(action='stop'). `stageDisabled` disables the clone and its descendants at once. A staging failure returns success:false with `stageFailures`: the clone exists, so do not clone again. Typical clones take tens of seconds.
- **hub_export_native_app** — the appCloner's export JSON (appReplacements, deviceReplacements and the full app state), which hub_import_native_app re-creates.
- **hub_import_native_app** — creates the app from that JSON; the hub places it by its app type, and `parentHintAppId` names an app under the parent you expect. The import keeps the original's pause state, so a copy of an active or stopped rule runs (stop a stopped rule's copy with hub_call_rule(action='stop')); `stageDisabled` disables it and its descendants right after creation. Same failure contract as clone.

- **hub_get_rule** — read-only: one rule's health, document and local variables; see hub_get_rule below.

hub_get_app_config remains available for native configuration diagnostics; with includeStatus=true it also returns any app's appState, eventSubscriptions and scheduledJobs.

For BACKUP enumeration and restore, use the unified **hub_list_backups** (in hub_read_apps_code) + **hub_restore_backup** (in hub_manage_backup) — RM rule snapshots have type="rm-rule" in those tools' output and hub_restore_backup auto-dispatches the rule-restore path.

### Safety model for native CRUD
1. With backupBeforeRuleEdits on (default), each hub_set_rule update batch, and a native form workflow before its first step, saves a native snapshot to File Manager; backup.backupKey restores the configuration from before it. A failed snapshot stops the edit.
2. Native form writes check field types and cardinality before submitting. An omitted input keeps its stored value; an unset input with a page default is saved with that default, as the browser does.
3. A stored setting does not prove runtime behavior: check partial outcomes and hub_get_rule after a write.
4. Deletes are soft by default; force=true also removes children.

### CRUD workflow example
  hub_create_backup(confirm=true, bestPracticeKey=<backup key>) → a hub backup, which the writes below require within 24 hours
  hub_set_rule(operation="create", args={parentId:<Rule Machine parent>, name:"BAT-RM-demo", changes:[<native changes>]}, confirm=true, bestPracticeKey=<set_rule_reference key>) → ruleId
  hub_get_rule(ruleId=<ruleId>) → health.ok=true, health.issues:[]
  hub_delete_native_app(appId=<ruleId>, force=true, confirm=true, bestPracticeKey=<builtin_app_tools_crud key>) → {backup: {backupKey: "rm-rule_<ruleId>_..."}}
  (bestPracticeKey is needed while mandatory guide acknowledgment is on, the default; reads take none.)

### hub_list_drivers (list device driver TYPES on the hub)

`include='user'` (default) lists user-installed drivers only; `include='all'` returns the full catalog (system + virtual + user), 50 entries per page, where each entry is `{id, name, namespace, bucket}` per driver type.

- For `include='all'`, each entry is tagged `bucket=system|virtual|user`.
- `include='all'` always pages, 50 per page: a call without a cursor returns the first page with `total`, and `nextCursor` while more follow; pass each `nextCursor` back until it is absent. Use `nameFilter` to find one driver without walking the pages; it filters the whole catalog before paging. `include='user'` returns the whole list unless a cursor is given.
- A driver list the hub does not return, or returns in an unexpected shape, gives success:false with a note; retry rather than reading an empty list as "no drivers".
- For an `include='all'` entry, its **id** is the driver-type id to pass to `hub_create_device`, while `hub_manage_virtual_device(customDriver={namespace, name})` takes that same entry's **namespace + name** (not the id).


### hub_call_rule

`action` (required; a call without it is refused) selects what to do:

- **`actions`**: run the rule's actions directly. A Rule Machine rule's (or Button Rule's) Run Actions button (`runAction`) is clicked, which runs its actions without its triggers or Required Expression; conditions inside the actions (IF blocks, conditional actions) are still evaluated. Rule Machine runs nothing for a paused rule, so a paused Rule Machine rule or Button Rule is not clicked and returns success:false (`dispatched:false`, `paused:true`; in a batch the note says it was not run); resume it first with `resume`. When the paused state cannot be read the click is sent anyway, and the row carries `pausedUnread:true` and a `note` saying so (in a batch, the top-level note names those rules; a batch continued across responses can name only the last part's, so read the per-rule `paused`/`pausedUnread` flags in `results`); check with hub_get_rule. A Visual Rule runs through its builder's run endpoint, whose conditions still pick the branch, and a run the hub declines comes back as success:false with the hub's own message.
- **`stop`**: halt the rule's in-progress actions (Rule Machine only).
- **`start`**: restart a stopped rule (clears stopped and re-initializes it; the private boolean is unchanged; Rule Machine only).
- **`pause`** / **`resume`**: pause or resume the rule; a paused rule does not fire on its triggers. A Rule Machine rule's Pause button (`pausRule`) is clicked; a Visual Rule is paused through its builder's pause endpoint, and its paused state is read again afterwards, so an endpoint success that left it unchanged returns success:false.

On a rule with an open hub_set_rule form session, `stop`, `start`, `pause` and `resume` skip the page render after the click, which would clear the session's in-progress state, and their note says hub_list_rules may show the old status until then.

Every action on a Rule Machine rule clicks the rule's own page button (`runAction`, `stopRule`, `pausRule`), one rule at a time, as the hub UI does, so the per-app load limiter, which refuses RMUtils dispatches on a busy hub, does not apply. `stop`, `start`, `pause` and `resume` read the rule's state first and leave a rule already in the target state alone (rmAction:"noop"), so they are safe to repeat; a repeated `actions` runs the actions again. After the click the rule's page is rendered once, so hub_list_rules shows the new status at once (if that render fails the note says so; a repeat will not refresh it, but hub_get_app_config(appId: <ruleId>) does), and the flag is read again: the hub accepts a click that changes nothing, so a flag not in the target state returns success:false. `stop` or `start` naming a Visual Rule, which has no stop, refuses the whole call before anything runs. A call naming a disabled rule, which runs nothing, is refused whole; enable it first with hub_set_app_disabled. Send hub_call_rule calls one at a time: two overlapping toggles on one rule can both click and undo each other (reported as success:false); to act on several rules, name them all in one call's `ruleId` array.

### hub_get_rule

`hub_get_rule(ruleId, sections?, cursor?, limit?)` reads one Rule Machine rule, Button Rule or Basic Rule. It returns `health` (first), `ruleId`, `localVariables` and, for a Rule Machine 5.1 rule or Button Rule, the document hub_set_rule(operation='read') returns: `actions`, `conditions`, `triggers`, `expressions` and `settings`, all by default, or the ones named in `sections`; `sections: []` returns the health and local variables alone. An `actions` row's `label`, and the text `conditions` and `triggers` map each ID to, is Rule Machine's current text for the line, as its editor shows it; a condition or trigger whose device is gone reads `""`, such an action's line carries Rule Machine's marker (`**Broken Action**` or `**Broken Condition**`), and a disabled rule's lines have no text (see set_rule_reference). Page one section, `localVariables` included, with `cursor` ("" first, then each `nextCursor`) and `limit` (1-100, default 50), exactly as the hub_set_rule read does (see set_rule_reference); a page of another section leaves `localVariables` out. A read over the response size cap returns `health`, then the parts that fit whole; the first that does not fit is paged (`pagedSection`, `page`, `nextCursor`: continue with `sections: [<pagedSection>]` and that cursor), the rest are listed in `omittedSections` (read each with `sections: [<name>]`, `cursor: ""`); a single row too large to send beside the health returns `success:false` with the health. A Basic Rule returns `health`, `localVariables: null` and its `settings` (the same `[{name, type, multiple, value, deviceIds}]` rows; whole, so `cursor` and `limit` are refused). Requested settings that cannot be read return `success:false` with `error`, `settingsError` and the health, for every rule type. With Hide passwords and credentials on, `settings` masks password-typed values and, in a Basic Rule, credential-named ones other than a toggle (`value: null`, `redacted: true`; one holding `true` or `false` stays masked), every parameter of a lock-code custom action (setCode, whose parameters carry the PIN) and any of four or more digits on another lock or keypad action the same way, and a URL query, matrix (`;`) or fragment (`#`) parameter whose name looks like a credential (the same name test; `key=` or `sig=` reads as stored) or a URL's `user:password@` password inside a value (a password holding a raw `/` is not masked); other free-text values are not recognised, so masking is best effort. Every `settings` or `localVariables` row carrying a marker has `redacted: true`; hub_set_rule, hub_set_native_app and the form tools refuse a value that contains one. The `actions`, `conditions`, `triggers` and `expressions` sections, and a write's per-change results, are masked the same way but carry no `redacted` flag, except a variable change's `variable`, which reads like a `localVariables` row. If the rule's settings went unread, every standalone number of 4+ digits in `actions` is masked (`lockCodesNote`). A section whose masking fails reads null with `<section>Error`; read it again. A paged `localVariables` read that fails returns `success:false` with the `cursor` to retry. Any other app returns `health`, `localVariables: null` and a `note`: a Visual Rule's definition is read with hub_get_visual_rule, any other app's configuration and App Status with hub_get_app_config(includeStatus: true).

- `localVariables`: `[{name, type, value}]`, the rule's own list, including a value the running rule just set. `type` is Rule Machine's token (integer, bigdecimal, string, boolean, datetime), the value a hub_set_rule variable change takes. Values are masked as in `settings` (a credential-named variable reads `value: null`); an `accessToken` variable and a URL's `access_token=` or `accessToken=` follow Hide access tokens. Each such row has `redacted: true`. Hub globals are read with hub_list_variables.
- If the local variables alone cannot be read, `localVariables` is null and `localVariablesError` says why; the health and the requested sections still return.
- If the rule cannot be identified but its health can still be read, that health returns with `localVariables: null` and no document sections: as `success:false` with the reason in `error` when sections were requested, and with the reason in `documentError` for `sections: []`.
- The read does not open the app's page or change its configuration, so it never runs the app's page code; a Rule Machine 5.1 rule's or Button Rule's own broken() check can refresh its stored broken flag. A read that fails returns `success:false` with `error` and `note`; retrying it once is safe.

`health` has the same shape here, in hub_set_rule's read and in the update pre-check:

- `ruleFormat` says what was inspected: `rm` (any Rule Machine rule or Button Rule) / `vrb-graph` (Visual Rule 2.0) / `basic-rule` / `button-controller` / `classic-app`.
- **Rule Machine**: `broken` comes from the rule's own broken() check alone (a Rule Machine 5.1 rule or Button Rule; an older rule type reports its stored flag): the check behind the `*BROKEN*` name the Automations list shows once the rule's page is opened, so a rule whose trigger device was deleted reads broken before then. `brokenRows` (`[{kind: trigger|condition|action, id, text}]`, Rule Machine 5.1 rules and Button Rules; `[]` for other types) lists the rows Rule Machine draws as broken: a trigger or condition it draws empty (its device is gone), whether or not anything uses it, and an action whose line carries a `**Broken Action**` or `**Broken Condition**` marker, one gated on such a condition included. Rule Machine marks a condition whose device was deleted without calling the rule broken, so such a rule reads `broken:false`, `ok:false` and an issue naming the marked rows. `id` is the row's native id, the one hub_set_rule changes and operation:'form' use (trigger 2 is `tDev2`); `text` is its current text as Rule Machine draws it, markup included (`""` for a trigger or condition); a credential-named URL query parameter and a lock or keypad action's parameter of four or more digits in it read as the redaction marker while Hide passwords and credentials is on. `brokenRows` is null when it was not listed because the rule's compiled state, settings or label methods went unread (as on a disabled rule); checkErrors says which. `disabledActions` and `disabledTriggers` (native ids of rows switched off; `[]` when none), `structuralIssues` (the IF/Repeat block and expression check hub_set_rule runs) and `privateBoolean`.
- **Visual Rules Builder**: the engine's own verdict, a 2.0 rule's `validationErrors` (broken when non-empty), and its pause state from its builder, with the rule's own name as `label`. A 1.0 rule reads `unreadable` with `ruleFormat` null and an issue saying how to migrate it.
- **Other apps** (Basic Rule, Button Controller, Room Lighting, user and community apps): label, red-X flag and the state flags below; `broken` is null.
- `paused`, `stopped` and `privateBoolean` come from the app's state on its App Status page. A Rule Machine rule with no `paused` or `stopped` entry reads `false`, and so does a Basic Rule with no `paused` entry; for an app whose state has no flag, or when the status page cannot be read, the name's "(Paused)" or "(Stopped)" decoration is used. `privateBoolean` has no such fallback. An entry stored as neither true nor false reads null with a `checkErrors` entry. `label` has the decoration removed. `disabled` is the red-X flag.
- `eventSubscriptionCount` and `scheduledJobCount` count the app's live subscriptions and scheduled jobs from the same read; the lists themselves come from hub_get_app_config(includeStatus=true).
- A value the hub does not return reads null.

`ok:true` means everything was read and nothing is wrong. `ok:false` with `unreadable:false` means `issues` names a problem or `checkErrors` names a read that failed, leaving part of the rule unchecked; `unreadable:true` means nothing could be read, which is not evidence of breakage. A `checkErrors` entry is not evidence about the rule either. A Rule Machine rule whose `broken` could not be read always has a `checkErrors` entry, so `broken:null` never reads `ok:true`. `requiredExpressionNote` appears when Required Expression is on but empty: Rule Machine then runs the rule ungated, which is no issue. A structural issue is expected while a block is built across several calls; finish it with a hub_set_rule(operation='update') terminator change, and compare with hub_get_rule(sections=['actions']) before considering a restore. hub_set_rule(operation='update') refuses, before any backup or write, a rule that is already broken or whose `broken`, compiled state (`disabledActions:null`) or marked rows (`brokenRows:null`) went unread, and one with an unfinished expression unless the same update repairs it (a Required Expression ahead of any action change, an action's anywhere); one with marked rows that is not broken can be updated (see set_rule_reference).

### hub_delete_native_app

The `force` flag selects which hub admin-layer endpoint performs the delete:

- **force=false (default)** — soft delete via `/installedapp/delete`. Refused before any backup or delete when the app has child apps or child devices: the hub deletes them with it, and the backup does not hold them. If the hub itself refuses, `hubMessage` says why.
- **force=true** — hard delete via `/installedapp/forcedelete/quiet` — the same path the hub UI uses internally for its own "Delete" buttons. Child apps and child devices are deleted too; the note names them.


### hub_list_hpm_packages

**Component inventory detail (per app/driver component):**
- `heID` (Hubitat's internal code ID) is null when the component was never installed OR was removed outside HPM.
- Per-component `version` is present only if the manifest author included one -- many manifests do not.
- **heID normalization, recorded via a per-entry `_warning` field on the component:**
  - An empty/whitespace-only heID string -> heID is cleared to null and a `_warning` field is added to that entry (e.g. `"empty heID string '' normalized to null"`).
  - A whitespace-padded heID (e.g. `' 142 '`) -> trimmed, heID stays non-null, and `_warning` records the normalization.
  - A non-scalar heID (not a Number or String) -> cleared to null with a `_warning`.

**Response fields (beyond `packages[]`):**
- `count` -- packages returned.
- `hpmAppId` -- HPM's installed-app ID, echoed so callers can cache it and skip discovery.
- `skippedMalformed` -- manifest URLs whose top-level value was not a Map (the package is skipped).
- per-package `skippedAppCount` / `skippedDriverCount` / `skippedFileCount` -- non-Map component entries skipped; each field is omitted when 0.

**Errors (all surface as `isError: true` validation results):**
- Multiple HPM instances -> `IllegalArgumentException` listing up to 10 instance IDs with `"and N more (total M)"`.
- `hpmAppId` pointing at a non-HPM app -> `IllegalArgumentException` disclosing the actual app type.

**Drift mode (`includeDrift=true`):** off by default; enabling it adds 1-2 hub calls.
- Each `signals[]` entry has `type`, `componentType`, `componentName`, `componentId` and `note`. `orphan-app`/`orphan-driver` entries also carry the orphaned `heID`. Files are never drift-checked because HPM tracks them by name only.
- `orphanDetection.enabled=false` (or `orphanDriverDetection.enabled=false`) means that registry read failed, so no orphan signals of that kind could fire. `reason` says why, and `summary` gets a "(partial: … disabled this call …)" suffix. A required component whose heID was dropped as non-scalar (`heid-non-scalar-dropped`) is also left out of the count. Check both before you read `packagesWithActionableDrift == 0` as clean.
- If `packageFilter` matches nothing, the result has `filterMatchedZero:true` plus `availablePackages[]` (the tracked package names), so you can tell a misspelled filter from a clean hub.

**Cursor pagination:** page size 25. Each package entry carries its full app/driver/file inventory, so individual entries can be large.

### hub_clone_native_app

- A Button Rule on its own and a parent app such as Rule Machine are refused, as hub_export_native_app below says.
- Preserves the full rule shape (conditions, expressions, IF/THEN/ELSE structure).
- A copy of a stopped rule starts running. Stop it with hub_call_rule(action='stop').
- A lower-overhead alternative to rebuilding via the wizard: clone an existing rule that already has the shape you want, then adjust the copy.
- Without `newName` the clone keeps the source's name, and Rule Machine shows its status tag, such as (Paused), once.
- `outcomeUnknown: true` means a new app may exist: look for it before calling again.
- When staging reaches its continuation limit, the error keeps newAppId, stagedDisabled, stageFailures and stageRemaining: disable those apps directly instead of creating again.

### hub_export_native_app

Exports to the same JSON format Hubitat's UI Export button produces. Three use cases:
- Backup before risky edits.
- Edit-as-text: materialize a rule to JSON, mutate it, then re-import as a new rule via hub_import_native_app.
- Hub-to-hub transfer.

Hubitat exports and clones no Button Rule on its own: use its Button Controller, which takes its rules along. Nor a parent app such as Rule Machine: use one of its child apps. Both are refused with what the hub's page says.

`saveAs` writes the JSON to File Manager (e.g. for HPM-style distribution). Export instantiates a cloner app and persists it, so it counts as a write.

### hub_import_native_app

- Pair with hub_export_native_app for backup/restore workflows.
- A copy of a stopped rule starts running. Stop it with hub_call_rule(action='stop').
- `parentHintAppId` is an existing app under the parent you expect (e.g. another RM rule for an RM import). The hub places the copy by its app type, not by this hint: one that lands under another parent returns `success: false` with `importedAppIds`, and `stageDisabled` still disables those apps. The import is refused when the parent it would land under is on the Protected apps list.
- `outcomeUnknown` and a staging limit read as for hub_clone_native_app above.
- Without `newName` the import keeps the original's name, and Rule Machine shows its status tag, such as (Paused), once.
''',


        visual_rule_reference: _vrbGuideSection(),
        variables: '''## Hub Variables

Reference for the hub-variable tools (hub_list_variables, hub_get_variable, hub_set_variable, hub_create_variable, hub_delete_variable, hub_create_connector, hub_delete_connector). Per-tool details below. Creates, value changes, increments, renames, deletes and connector changes go through the hub's own Hub Variables page; creates, deletes and connector changes are also read back.

When the hub cannot complete a write, the result is `success:false` with `error` and `note`. The note says whether nothing changed or the hub may or may not have applied it (for example when the hub answered with a page that is not the Hub Variables response, such as a login page); in the second case, read the variable with hub_get_variable before retrying.

### hub_get_variable

The returned `source` field says which one matched[[LEGACY]] (the hub-variable namespace is searched first, then rule-engine variables)[[/LEGACY]]. For hub variables it also returns metadata: `type`, plus `deviceId`/`attribute` when a connector is linked. A plain get makes no hub request.

**`includeDependents=true` — which apps reference a HUB variable, plus its details.** Opt-in (off by default) because it reads the hub's Hub Variables page; that one read also adds the same connector and Hub Mesh fields as `hub_list_variables` (`connectorType`/`connectorLabel`, `meshShared`, `linked`/`sourceHubName`), or `detailsError` when the page cannot be read. Run it before renaming or deleting a hub variable to see what would break — the same registry that gates `hub_delete_variable`'s reference-safety refusal (deleting anyway needs `force=true`).

- **Source:** the hub's own in-use registry, read from the Hub Variables page's data: each variable lists the apps that use it directly and the apps that use its connector device. The read changes nothing.
- **Result:** `appsUsing` is an array of `{id, label}` (the installed-app id and its user-visible label, e.g. `{"id":"21","label":"MyRule"}`), plus `count` and `coverageNote`. `appsUsing` also includes apps that use the variable's connector device (each app once), and `connectorAppsUsing` lists those connector users on their own. The full list is returned (no separate cursor on this tool); consumer lists for one variable are small.
- **Empty vs unknown:** `appsUsing:[]`, `count:0` means no app currently references the hub variable. [[LEGACY]]`includeDependents` applies only to hub variables; it is ignored for a rule-engine variable (no hub in-use registry), so no `appsUsing` field appears. [[/LEGACY]]If the registry cannot be read, the response carries `dependentsError`/`dependentsNote` rather than a misleading empty list — the whole call still succeeds.
- **Coverage caveat:** only apps that register Hub Variable use with the hub appear (Rule Machine, Room Lighting, Thermostat Scheduler, and other registering apps — what the page shows in orange). Apps that never register their use, such as webCoRE pistons, are not covered; `coverageNote` says so.

**`includeHistory=true` — the hub variable's recent changes.** Opt-in. Returns `history`: `{events, count, hoursBack}`, the same `variable:<name>` rows `hub_list_device_events(attribute='variable:<name>')` returns for its default window (the last 24 hours, up to 100 rows, newest first; `truncated:true` when more matched). When long values would not fit the response, the oldest rows are left out: `truncated:true`, `count` is the rows kept, and `historyNote` says how to read the rest. For another window or more rows, use `hub_list_device_events` as below. A failed read returns `historyError`/`historyNote` and the call still succeeds.[[LEGACY]] Ignored for a rule-engine variable.[[/LEGACY]]

### When a hub variable changed

The hub records each hub-variable change as a location event named `variable:<name>`. `hub_get_variable(includeHistory=true)` returns the last 24 hours. Read any window with `hub_list_device_events(attribute='variable:<name>')` (in `hub_read_devices`), with no `deviceId` or `appId`. The name must match exactly, `variable:` prefix included; `attribute='<name>'` alone returns nothing. The default window is the last 24 hours; pass `hoursBack` (max 168) or `since`/`until` for another window, and `limit` (max 500) for more rows. Rows come newest first and carry the hub's event time. A renamed variable's earlier rows keep its old name, and retention is the hub's own location-event history.

### hub_set_variable: value

For an existing hub variable the tool sends the value to the hub's Hub Variables page, which checks it against the variable's type and refuses it when it does not fit: the result is `success:false` with the hub's reason in `error` (for example "The value does not match the variable type.", followed by what a Number, Decimal or Boolean takes) and nothing is changed. The value is text, a number, or `true`/`false`; the tool itself refuses null, a JSON object or a JSON array before anything is sent (a DateTime also takes a `{date, time}` map). The hub stores the text as sent, so the tool sends one canonical form: Number a whole number in the 64-bit (Java Long) range (`"+7"` is sent as `7`, and `5.0` or `"5.0"` as `5`, as `hub_create_variable` does; a fraction is refused by the hub), Decimal plain digits (`1e3` as `1000`, `0.0000001` as is; the exponent form only when the plain digits would exceed the hub's 1024-character limit), Boolean `true`/`false` in any case, String any text. A DateTime keeps its kind (see "DateTime kinds"), hub-local with offsets ignored and seconds dropped: a date-and-time variable takes `2026-03-05T08:15` or `{date, time}`, a date-only one `2026-03-05` or `{date}` (stored as `2026-03-05T99:99:99.999-9999`), a time-only one `08:15` or `{time}` (stored as `9999-99-99T08:15:00.000` plus the hub zone's current offset). Each also takes its own stored form, so a value read with `hub_get_variable` can be written back unchanged. A value of another kind is refused rather than changing the kind.

The write carries the stored text the tool read just before it; if another write changed the variable in between, the hub changes nothing and the result says so: read the variable again, then retry. The result's `value` is what the tool sent, in the variable's type as `hub_get_variable` returns it: a Number or Decimal is a JSON number and a Boolean a JSON boolean (`"+7"` comes back as `7`), a String or DateTime the stored text. If the variable was deleted or renamed after the tool's first read, the result says it no longer exists and nothing is changed. Setting a linked variable (one a peer hub shares over Hub Mesh) also changes it on its source hub: the hub passes the value on. While this hub cannot reach the source hub the write is refused, because the source's value would replace it later. This hub takes about half a minute to notice a lost hub, and the tool does not read the source hub, so check there if it may have just gone offline.[[LEGACY]] A name that is not a hub variable is stored as a rule-engine variable.[[/LEGACY]]

### hub_set_variable: increment

`increment` (a number, negative to subtract) adds to a Number or Decimal hub variable. Send it alone (not with `value`, `newName`, `meshShared` or a new mesh source). A Number takes a whole amount only; a fraction is refused before anything is sent. The tool reads the stored value and writes the sum on condition that the value is still the one read; when another write lands in between, it reads again and retries, up to five attempts. An amount longer than 1024 characters written out in digits (such as `1e999999999`) is refused before anything is sent, and a stored value that is not a number, empty, or that long is reported without a write; set a number with `value` first. The result carries `previousValue` and `value` from the write that applied. Because a retried call adds again, check `value` before repeating a call whose response was lost.

### hub_set_variable: newName

`newName` renames a hub variable. Send it alone (not with `value`, `increment`, `meshShared` or a new mesh source; `force` may go with it)[[LEGACY]]; a rule-engine variable cannot be renamed[[/LEGACY]]. The hub keeps the value and the connector (its label follows the new name), and repoints each Rule Machine rule's triggers, conditions, set-variable actions and `%name%` text to the new name. It does not move a running rule's subscription, which stays on `variable:<old name>` until the rule's Done runs again, so the tool first reads which apps use the variable directly (what `hub_get_variable(includeDependents=true)` lists; apps that use only its connector device are unaffected, since the device keeps its id) and, after the rename, presses Done once on each running or paused Rule Machine rule among them, then checks that it no longer subscribes to `variable:<old name>`, subscribes to `variable:<new name>` if the old name was one of its triggers, and is still running or paused as before. A paused rule stays paused. A stopped rule is left alone: Done would start it, and Start subscribes to the new name. When an app that is not a Rule Machine rule uses the variable (a Button Rule, the Hub Mesh app of a shared variable, any other app), or an app's status page or the list of apps cannot be read, the rename is refused and nothing is changed, naming those apps; pass `force=true` to rename anyway (their handling of a rename is not verified). A rename is always refused when `newName` is the current name (a case-only change is allowed) or when an app that uses the variable is in Protected apps; `force` does not override protection. The hub checks the new name and refuses a bad one or one already in use, with its reason in `error`. When the outcome is unknown, check both names with hub_get_variable: if only the new name exists, the rename landed, so do not rename again; open each rule in `rulesPendingDone` and press Done so it listens on the new name. If the old name still exists, retry the rename. The tool does not refuse a rename of a linked variable; the hub's own rename decides. The result carries `name` (the new name), `previousName`, and, when not empty, `rulesUpdated` (rules whose Done ran and moved the subscription), `rulesStopped` (stopped rules left alone) and `appsNotUpdated` (other apps, only with `force`), each as `[{id, label}]`. When a rule's Done is rejected or fails, or afterwards its subscriptions cannot be read, it still subscribes to the old name, or a rule triggered by the variable does not subscribe to the new name, the result is `success:false` with `renamed:true` and `rulesNotUpdated` (`[{id, label, reason}]`): the variable WAS renamed, so do not rename it again; open each listed rule and press Done (or Stop, then Start). Done is never sent twice. Change events from before the rename stay under `variable:<old name>`; later ones are under the new name. A rename that may have landed drops every caller's kept `hub_set_rule` or `hub_set_native_app` form page of every app (a variable selector on any page lists the old name): reopen a form in progress once the rename's call returns. A rename made any other way (the hub's own UI, another app) drops nothing.

### hub_list_variables

`type` (Number, Decimal, String, Boolean, DateTime) lists only hub variables of that type[[LEGACY]]; rule-engine variables are left out of a filtered listing[[/LEGACY]].

Each hub variable row carries `name`, `value`, `type`, `deviceId`/`attribute` (its connector device, null without one) and `source:"hub"`, plus from the Hub Variables page:
- `connectorType` and `connectorLabel` when a connector exists;
- `meshShared` — this hub shares the variable over Hub Mesh;
- `linked` — the variable is linked to another hub's variable over Hub Mesh, with `sourceHubName` naming that hub.

A DateTime row also carries `dateTimeKind` (`datetime`, `date` or `time`), read from its stored value; see "DateTime kinds".

If that page cannot be read, the rows keep their other fields and the response carries `detailsError` (`hub_get_variable(includeDependents=true)` does the same). Which apps use a variable is read one variable at a time with `hub_get_variable(includeDependents=true)`.

### DateTime kinds

The hub stores every DateTime value as `yyyy-MM-ddTHH:mm:ss.SSSZ` in hub time, and only the value tells the kinds apart:
- date and time: `2026-03-05T08:15:00.000-0500`;
- date only: the time part is the marker `99:99:99.999-9999`, e.g. `2026-03-05T99:99:99.999-9999`;
- time only: the date part is the marker `9999-99-99`, e.g. `9999-99-99T08:15:00.000-0500` (the offset is the hub zone's offset when it was written).

`hub_get_variable` and `hub_list_variables` return `value` exactly as stored, plus `dateTimeKind`. Read the 99/9999 parts as "not set", not as a date or time.

### hub_create_variable

Create a new hub variable (global variable visible to apps and Rule Machine), one at a time or several in one call. Single form: name + type + value.

A DateTime variable is one of three kinds, set by the initial value (hub-local; supplied offsets are ignored, seconds and fractions dropped):
- date and time: `yyyy-MM-ddTHH:mm` (or a space for the T, or `{date, time}`);
- date only: `yyyy-MM-dd` (or `{date}`);
- time only: `HH:mm` (or `{time}`).

A map takes only the keys `date` and `time`; any other key is refused before anything is written (`hub_set_variable` does the same).

The read-back must show the requested kind. "DateTime kinds" above shows how the hub stores each one.

**Bulk form:**
- `variables=[{name,type,value}, ...]` — mutually exclusive with the single form (i.e. mutually exclusive with `name`/`type`/`value`).
- Bulk items are created in order; each succeeds or fails independently and the result reports per-item status. An item may carry only `name`, `type` and `value`; any other key fails that item and is named in its `error`.

**Why create first (vs hub_set_variable):**
- Use this before `hub_set_variable` for a name that doesn't exist yet — `hub_set_variable` does not create hub variables.
- Creation isn't exposed via the public app API, so the tool sends one create request to the hub's own Hub Variables page, reads the variable back, and fails if it did not appear or its stored type, value or DateTime kind differs from the request. When the hub refuses the request, the error carries the hub's reason and nothing is created.

**Constraints:**
- The hub checks names itself and refuses a bad or duplicate name before writing; its message, which states the naming rules, comes back in `error` (for a bulk item, in that item's `error`).
- The value is sent as `hub_set_variable` sends it (see "hub_set_variable: value"): canonical text (`TRUE` becomes `true`, `+7` becomes `7`, `1e3` becomes `1000`), checked by the hub against the type. A value that does not fit is refused with the hub's reason and nothing is created; a JSON object or array is refused before anything is sent. An empty String is a valid value.
- A create or Hub Mesh link that may have landed drops every caller's kept `hub_set_rule` or `hub_set_native_app` form page of every app (a variable selector on any page lists the variables): reopen a form in progress once the call returns. A create made any other way (the hub's own UI, another app) drops nothing.

**Expose to device-only apps:**
- To also expose the variable to device-only apps, follow up with `hub_create_connector`.

### hub_delete_variable

Useful for sweeping orphaned `BAT_E2E_*` artifacts after CI runs, removing stale lease variables, or general cleanup.

DESTRUCTIVE, no undo; requires `confirm=true` plus a backup <24h.[[LEGACY]] Detects whether the name is a hub variable or a rule_engine variable.[[/LEGACY]] Deleting a hub variable also deletes its connector device when one exists (`connectorDeleted` in the response)[[LEGACY]], and a rule-engine variable of the same name if there is one (`ruleEngineCopyDeleted:true`; otherwise `false`), so the name is gone from both stores[[/LEGACY]]. A hub variable delete that may have landed drops every caller's kept `hub_set_rule` or `hub_set_native_app` form page of every app (a variable selector on any page lists it): reopen a form in progress once the delete's call returns. A delete made any other way (the hub's own UI, another app) drops nothing.

**Why the reference-safety refusal matters:** deleting a variable something still uses silently breaks it — null lookups → false conditions, and a literal `%varname%` left in substitutions. Without `force=true` the tool refuses when:
- the hub's own in-use registry marks a hub variable as used (what Settings → Hub Variables shows in orange; Rule Machine and other registering apps appear there). This includes apps that use the variable's connector device, and the refusal names each app as `label (id=N)`;
- that registry cannot be read, since unknown is not the same as unused. The refusal includes the reason, and a forced delete returns it in `platformInUseError`;
[[LEGACY]]- one of this server's child rules names the variable, quoted or as a `%name%` substitution.
[[/LEGACY]]
Apps that never register their use, such as webCoRE pistons, cannot be seen by any of these checks; the response's `coverageNote` says so and `platformInUse` reports what the registry said. Pass `force=true` to proceed anyway after acknowledging the breakage.

Deleting a Hub Mesh **linked variable** (a local copy of a peer's shared variable) is an UNLINK — see the "Hub Mesh: sharing and linking hub variables" subsection below. There the generic in-use refusal is relaxed (a clean one unlinks without `force`); `force=true` is needed when a real local app uses it OR when that use can't be confirmed (`inUseByApps` true or unreadable), not when `inUseByApps` is confirmed false, unless an app uses its connector device or that use cannot be read.

### hub_create_connector

`connectorType` picks the connector device type; the default is `Variable`. The hub lists the types it offers for each variable, and a `connectorType` it does not offer is refused before anything is created (the error lists the offered types). When `connectorType` is omitted and `Variable` is not offered, the first offered type is used. The full Number/Decimal set is: Dimmer, Variable, Volume, ColorTemp, Humidity, Illuminance.

When the variable already has a connector, the call changes nothing: with no `connectorType`, or the connector's own type, it returns `success:true, alreadyExists:true`; with a different `connectorType` it returns `success:false` naming the existing type. To change the type, delete the connector with `hub_delete_connector`, then create it again; the new connector is a new device, so apps that used the old one must be pointed at it.

### hub_delete_connector

Deletes the connector DEVICE backing a hub variable. DESTRUCTIVE and not undoable — the connector device is removed, but the hub variable itself and its value are unchanged. `confirm=true` required. No-op if the variable has no connector.

The hub reports which apps use the connector device. Without `force=true` the tool refuses when any app does, naming each as `label (id=N)`, and also when that use cannot be read (the refusal says why). Pass `force=true` to delete anyway; the result's `brokenConsumers` lists the apps that used it. When that use could not be read, the result has `consumersUnknown: true` instead. On a hub with the auto-generated Easy Mobile Dashboards, every connector is used by dashboards such as "All Devices" and "Devices without room", so its delete needs `force=true`.

### Hub Mesh: sharing and linking hub variables

Hub Mesh shares hub variables between Hubitat hubs on the same LAN (not the Z-Wave/Zigbee radio mesh). The variable operations, folded into the existing tools:

- **Share / unshare** one of THIS hub's variables into the mesh: `hub_set_variable(name, meshShared=true|false)`. `meshShared` may stand alone or accompany a `value` write. [[LEGACY]]It applies only to HUB variables — a rule_engine-only name is rejected.[[/LEGACY]] The result reports `meshShared` and `meshShareConfirmed` (null when the `sharedHubVariables` read-back is unavailable).
- **Link** a variable a PEER hub shares onto this hub: `hub_create_variable(meshSourceHubId, meshSourceName, confirm=true)` — the pair comes from `hub_get_hub_mesh` `availableLinkedHubVariables[]` (`hubId` + `name`), and is mutually exclusive with the create forms (`name`/`type`/`value` or `variables`). The `createLinkedHubVar` GET returns 200 with an empty body even when nothing links, so the tool reads mesh state back and keys on the source: if the variable links (its name appears in `localLinkedHubVariables[]`, or its `availableLinkedHubVariables[]` row flips `linkedLocally:true`) you get `success`; if it stays present with `linkedLocally:false` (a confirmed silent no-op) you get a `success:false` FAILURE, NOT a soft warning; only an unreadable mesh list is a warn-not-fail. A no-op is usually transient — Hub Mesh takes time to re-establish a peer connection after that peer reboots or updates and a link briefly no-ops during that window before clearing itself — so wait and retry. If it persists, confirm the peer is online in `hub_get_hub_mesh` `hubList[]` (`offline:false`, `warning:null`) and that this hub holds its mesh token (store it with `hub_update_hub_mesh(peerHubId, peerToken)`, read from the peer's OWN `hub_get_hub_mesh(includeToken=true)`).
- **Link to another source**: `hub_set_variable(name, meshSourceHubId, meshSourceName)` on a variable that is already linked, with the new source's pair from `availableLinkedHubVariables[]`. Send it alone. The tool reads the link back; the result's `name` is the linked variable's local name afterwards, and `previousSourceName` / `previousSourceHubId` the old source. The hub also renames the variable to `"<source> on <peerName>"` (`previousName` is the old name), so the call works like `newName` for the apps that use it: the same `rulesUpdated` / `rulesStopped` / `rulesNotUpdated` / `appsNotUpdated` lists, the same refusals for other kinds of apps (`force=true` overrides) and for Protected apps (nothing overrides), and the same dropped form pages. It is refused, with nothing sent, when a variable already has the new name, because the hub would delete that variable. This includes the variable itself, as when a replacement hub has the old hub's name and the same source: rename it with `newName` first, then link it under that name.
- **Write to a linked variable**: `value` and `increment` go to the source on the peer, and the result carries `linked:true`. A `note` says when the peer no longer lists the source: if it was deleted, only this hub's copy changed; if it was only unshared, the value still reaches it. A source deleted in the last few seconds may still be listed, so the note can be missing then. While the source hub is unreachable the write is refused.
- **Unlink** a variable a peer shares: `hub_delete_variable(name, confirm=true)` on the LINKED variable. It shows up as an ordinary local hub variable whose display name is DECORATED (`"<sourceVar> on <peerName>"`) — pass that decorated name. Unlinking removes only THIS hub's local copy; the peer's source variable is untouched. It needs `force=true` when a real local app uses it (the mesh row's `inUseByApps` is `true`) OR when that use can't be confirmed (the row is missing / `inUseByApps` unreadable). It also needs `force=true` when the variable has a connector device that an app uses, because the unlink deletes the connector and `inUseByApps` does not count those apps; the refusal names them. A hub's auto-generated Easy Mobile Dashboards count. The same goes when the apps that use the connector cannot be read: retry, or pass `force=true` if losing the connector is acceptable. Otherwise a clean unlink (`inUseByApps:false`) does NOT require force. A successful unlink returns `unlinked:true`.
- **Teardown ORDER matters.** To fully undo a shared→linked variable, unlink on the linking hub(s) FIRST (`hub_delete_variable` there), THEN unshare on the owner (`hub_set_variable(name, meshShared=false)`). Unsharing first silently STRANDS the linked copies: the owner hub cannot see or notify who linked its variable, so each linking hub keeps a stale local copy (last value, no orphan flag) that consuming apps keep reading. The unshare result carries a caution to this effect.

Read the current mesh variable state (shared/linked/available lists) with `hub_get_hub_mesh`.
'''
    ,
        dashboards: '''## Dashboards

Reference for the dashboard tools (hub_list_dashboards, hub_get_dashboard, hub_create_dashboard, hub_update_dashboard, hub_delete_dashboard). The single-dashboard tools take `dashboardId`: an entry's `id` from `hub_list_dashboards`. They cover TWO kinds of dashboard, distinguished by the `type` field every tool reports:

- **Easy Dashboard** (`type: "easy"`) — the modern touch-friendly device dashboard: a device list plus tile toggles, navigation, theme, and optional PINs. Config is replaced wholesale.
- **Legacy Hubitat® Dashboard** (`type: "legacy"`) — the classic, richly-customizable dashboard app: an explicit tile grid you lay out yourself (each tile's position, size, template, plus grid colors and fonts). Edited via a full layout replace or granular tile ops.

### hub_list_dashboards

Read-only; each entry carries `id`, `name`, and `type`. Easy entries also carry their tile/theme config and `localOnly`; legacy entries add only `deviceIds`. A list built from the dashboard parents' child apps (when the hub's own list is unreadable) carries id + name + type only; `partial: true` marks a list that may be missing dashboards. With `cursor` (page size 50) the result also carries `total`, the whole list's size; `count` is the page's.

### hub_get_dashboard

Read-only. For an Easy Dashboard: tiles, navigation, theme, devices, PINs, and `localOnly`. For a legacy dashboard: its authorized `deviceIds` plus a nested `layout` object (see "Legacy layout shape" below). This is the read `hub_update_dashboard` takes back: `name` and `deviceIds` go top level, and an Easy dashboard's config fields (tile toggles, `navigationSelection`, `theme`, PINs, `localOnly`) go inside `options`; sent top level they are refused as unknown arguments.

- PINs read `***redacted (password)***` while Hide passwords and credentials is on; passing that back to `hub_update_dashboard` keeps the stored PIN.\n- When the dashboard list is unreadable, an Easy Dashboard is read from its app config, which carries no `theme`; the result says so in its `note`. Pass the known theme in `options` before updating, or it reverts to `legacy`. A legacy read whose device list can't be read returns `partial: true` with the layout and no `deviceIds`.
- A read that partly fails returns `partial: true` with a note — the missing fields are unavailable, not defaulted.

### hub_create_dashboard

Write op. `type` selects the kind: `easy` (default) or `legacy`.

**Pre-flight:** 1) verify the `deviceIds` exist with `hub_list_devices` (for a copy, verify `sourceId` with `hub_list_dashboards`); 2) tell the user what will be created.

- **Easy** — needs >=1 device. The tile toggles (`showModeTile`, `showClockTile`, `showCalendarTile`, `showHSMTile`, `showTutorial`) default off; `showEdit` and `showNavigation` default on, the hub's own default; theme defaults to `legacy` (the theme name, unrelated to the dashboard kind). The hub's create turns `showEdit` and `showNavigation` on whatever it is sent, so when either is set to `false` the create is followed by an update that turns it off; the result lists them in `offAfterCreate`. If that update fails, the result is still `success: true` with the new `id` and a warning naming the settings; set them with `hub_update_dashboard`.

  **`options` (optional config object; a null value counts as omitted, and an unknown key or a toggle that is not true or false is refused before anything is written):**
  - `showModeTile`, `showClockTile`, `showCalendarTile`, `showHSMTile` (bool)
  - `showEdit`, `showNavigation`, `showTutorial` (bool)
  - `navigationSelection` — dashboard ids, as an array or comma-separated; anything else is refused. `0` shows the Home button. An id that is not a dashboard is not shown, and a warning names it when the hub's dashboard list can be read. The hub's create ignores this one, so the create is followed by an update that sets it
  - `theme` — one of `legacy` | `light` | `dark` | `auto`
  - `dashboardPin`, `hsmPin` — exactly 4 digits, or `""` for no PIN; anything else is refused, because the PIN prompt takes no other length. On an update, leave out a stored PIN of another length to keep it
  - `localOnly` (bool) — the "Local access only" setting; left as the hub's default when omitted on create
- **Legacy** (`type: "legacy"`) — creates the dashboard with an EMPTY layout (no tiles). `name` is required; `deviceIds` is OPTIONAL and sets the dashboard's authorized-device list (NOT tiles). The `options` arg is REJECTED (Easy-only) — a legacy dashboard's look lives in its layout, set via `hub_update_dashboard` after creation. Requires the built-in "Hubitat® Dashboard" app (installed automatically through Add Built-In App when missing).
- **MCP device selection:** while Bypass Device Allowlist is off, every id in `deviceIds` must be a device selected in the MCP app's device list (or a device this app created); otherwise the call is refused before anything is written, naming the ids. A copy is checked the same way against the source's devices. Select the devices, or turn on Bypass Device Allowlist.
- **Copy** (`sourceId`) — copies an existing dashboard by value; the source is never touched. An Easy copy takes the source's devices and config (PINs and `localOnly` included; `navigationSelection`, and `showEdit` / `showNavigation` that are off, are set by the follow-up update described above; the two switches take the default when the source's value can't be read); when the hub's dashboard list is unreadable the source's theme can't be read, so the copy gets the default theme and the result carries a warning. A legacy copy is a new legacy dashboard with the same authorized devices, then the source's layout saved into it; a warning names any layout field except the tiles that the copy did not take, such as its HSM and mode PINs. Only `name` may accompany `sourceId` (default `"<source name> (copy)"`); `type`, `deviceIds` and `options` are rejected — change the copy afterwards with `hub_update_dashboard`. The result carries the new `id` and the `sourceId`; a legacy copy whose layout could not be written returns `success: false` with the new `id`, so the layout can be re-applied.

### hub_update_dashboard

Update by id; the behavior depends on the dashboard's kind.

**Pre-flight:** 1) read the dashboard with `hub_get_dashboard` to confirm the target id and its current config (an Easy update is wholesale); 2) tell the user what will change.

**Easy Dashboard** — wholesale config replace:
- **Read `hub_get_dashboard` first** and pass the FULL config back; this is a wholesale replace, not a partial patch. `name` and `deviceIds` (>=1) are required; any omitted field reverts to its default (see `hub_create_dashboard`), except an omitted PIN or `localOnly`, which is read and re-sent (the result flags `pinPreserveFailed` / `localOnlyPreserveFailed` when it could not be read). A null counts as omitted. Pass `dashboardPin: ""` or `hsmPin: ""` to clear a PIN.
- `options`: same keys as `hub_create_dashboard.options` except `showTutorial`, which only a create uses and an update refuses. Every config field goes inside `options`; only `name` and `deviceIds` are top level.
- Passing any legacy-only arg (`layout`, `setOptions`, `addTiles`, `updateTiles`, `removeTileIds`) at an Easy Dashboard is rejected.

**Legacy Hubitat® Dashboard** — edit the label, devices, and/or layout:
- `name` — renames the dashboard's app label.
- `deviceIds` — wholesale-replaces the authorized-device list.
- Layout edits are EITHER `layout` OR the granular ops, never both:
  - `layout` — the whole layout object `hub_get_dashboard` returns, edited, and replaced wholesale. Send every top-level field: the hub refuses a partial object such as `{cols, rows, tiles}` (HTTP 500).
  - Granular ops — `removeTileIds`, `updateTiles`, `addTiles`, `setOptions`. They apply in that fixed order in ONE save: removals → updates → adds → options. All validation runs before the save, so a bad op leaves the layout untouched.
- Retry-safe semantics: `removeTileIds` skips an id that is already gone (with a warning), and `addTiles` skips a tile identical to an existing one (with a warning), so a retried call cannot stack duplicates. An `updateTiles` entry for an unknown tile id throws.
- The `options` arg does NOT apply to legacy — pass grid/color/font fields via `setOptions` instead.
- Result: `applied` (the ops that ran), `tileCount`, the saved `layout` echo, and any `warnings`.

**Both kinds:**
- An id that is not a dashboard (another app's id) is refused before any write with the same "No dashboard found" result `hub_get_dashboard` gives; `hub_delete_dashboard` refuses it the same way.
- **MCP device selection:** while Bypass Device Allowlist is off, only the devices whose membership changes (added to or dropped from `deviceIds`) are checked: each must be selected in the MCP app's device list (or created by this app), or the call is refused before anything is written. An id `hub_get_dashboard` returns stays in the list you send, so a rename, or a re-send that keeps an unselected device, still works. When the current device list cannot be read, the update is refused with `success: false` and nothing is changed.
- **One at a time:** send dashboard updates one at a time. An update reads the dashboard and then saves it, so a change made on the hub's Dashboards page between the read and the save is overwritten.

**Legacy layout shape:**
- Top-level fields: every field in the `layout` `hub_get_dashboard` returns (`cols`, `rows`, `colWidth`, `rowHeight`, `gridGap`, `bgColor`, `fontSize`, `customColors`, `roundedCorners` and others), and these, which a new dashboard does not hold until they are set: `iconSize`, `hideLabels`, `hideIconText`, `hideTextShadow`, `hideEvents`, `hide3dot`, `goBack`, `dateFormat`, `background`, `customCSS`. `setOptions` merges any of them and refuses any other key before the save; `tiles` and `name` are refused there too. `layout` refuses an unknown top-level key the same way, or warns that the keys were not checked when the current layout can't be read.
- A layout save does not store `hsmPin`, `modesPin`, `lanRefresh`, `readOnly` or `tempScale`: changing one returns `success: false` naming it, with the other layout fields sent stored; the returned `layout` shows the tiles as saved. `tempScale` follows the hub's temperature scale; set the others with `hub_set_native_app(operation='update', appId=<dashboardId, as a number>, args={fields: {...}}, confirm=true)`, whose fields are `hsmPin` and `modesPin` (the PIN itself, not the hash a layout holds), `lanRefresh`, and `dbReadOnly` for `readOnly`. The PINs read masked while Hide passwords and credentials is on: send them back as they are in a layout, but never to `hub_set_native_app`, which refuses a masked value; send it the real PIN or omit the field.
- Each tile: `id` (integer, auto-assigned on add: one above the highest existing id, 0 on an empty layout), `template`, `device` (a device id), `col`, `row` (1-indexed, top-left cell is col 1 / row 1), `colSpan`, `rowSpan` (default 1), and the optional keys the hub's tile editor saves: `templateExtra`, `globalVar` (the hub variable a `global-variable` tile shows), `linkName` (a `links` tile's caption), `bgImage`, `hideUnit`, `refreshInterval`. `addTiles` requires `template`, `col`, and `row`; an `addTiles`/`updateTiles` key outside this list is rejected.
- **Device authorization:** a tile's `device` must be in the dashboard's authorized `deviceIds` or the tile renders empty. Adds/updates referencing an unauthorized device still apply but surface a warning; authorize it via `deviceIds`.
- Tile `template` names: acceleration, attribute, battery, bulb, bulb-color, buttons, carbon-dioxide, carbon-monoxide, clock, clock-analog, clock-date, contact, dashboard, date, dimmer, door, door-control, energy, fan, garage, garage-control, generic, global-variable, hsm, humidity, illuminance, images, level-step, level-vertical, links, lock, mode, momentary, motion, multi, music-player, outlet, power, presence, relay, scene, shades, shock, smoke, switches, temperature, texttile, thermostat, valve, variable-bool, variable-date, variable-decimal, variable-number, variable-string, variable-time, video-player, volume, water, weather, window.
- **localAccess caveat:** a legacy dashboard with 'Allow LAN access' disabled can block its layout endpoint; reads, granular edits and wholesale saves then report the layout as unavailable or not saved and mention the LAN-access setting.

### hub_delete_dashboard

Devices are NOT deleted. Write op; needs `confirm=true` + a backup within 24h.

**Pre-flight:** 1) verify the id with `hub_list_dashboards` / `hub_get_dashboard`; 2) a hub backup within 24h; 3) explicit user approval naming the dashboard; 4) `confirm=true`.

- `confirm` (param) — Confirms a recent backup + user approval.
- A legacy dashboard is removed through the classic force-delete (the Easy `/dashboard/delete` endpoint is a no-op for it); the result carries its `type`.
- Removal is confirmed by effect; when it cannot be confirmed the result says so instead of claiming success.
- When the target is already absent (from the protected-app inventory check or the dashboard's own status), returns `success: true, alreadyAbsent: true` without a delete. This also covers an ID that never existed; it does not prove a previous call deleted it.
'''
    ,
        bundles: '''## Bundles

Reference for the bundle tools (hub_install_bundle, hub_list_bundles, hub_delete_bundle, hub_export_bundle). A bundle is a packaged .zip of apps, drivers, and/or libraries.

### hub_install_bundle

- `importUrl` is the bundle .zip the hub fetches and unpacks into Apps/Drivers/Libraries Code, the way Hubitat Package Manager installs a bundle. `installer:true` sets HPM's installer (private) flag; default false. The hub does not deep-validate the zip.
- **Endpoint routing:** uses /bundle2/uploadZipFromUrl on firmware >= 2.3.8.108, else the legacy /bundle/uploadZipFromUrl (the chosen path is also surfaced in the result's `endpoint` field).
- **Returned id:** the hub's reply carries no id, so the call reads the bundle list before and after and returns the new bundle as `bundle` (the hub_list_bundles entry) and its id as `bundleId`. When several new bundles appear, the one whose `sourceUrl` is `importUrl` is it; a reinstall keeps its id and is found the same way, with a `note`. When no single bundle matches or a list cannot be read, the install still reports success with a `note`; find the bundle with hub_list_bundles. Send bundle installs one at a time.
- **Failed install:** the result is `success:false` with the hub's own reason in `error` (and its reply in `rawResponse`). The hub can add part of a bundle's code to Code before it refuses the rest; the call compares the code lists read before and after, and lists that code in `codeAdded` (type, id, name). Check it, and delete what you do not want with hub_delete_item, before retrying. With no reply at all the hub may still have finished, so the bundle list is read again: a new bundle from this install comes back as `bundle` and `bundleId` (the install appears to have completed, though the result stays `success:false`). Otherwise whether it was installed is unknown: check hub_list_bundles before retrying or deleting any `codeAdded` item.

### hub_delete_bundle

- `bundleId` is the bundle id from hub_list_bundles. The hub's record of the bundle is read before the delete is sent, because the hub reports success for any id: an unknown id returns `success:false` ("No bundle with id N") and an unreadable record returns `success:false`, both with nothing deleted.
- Without `deleteCode` only the bundle is removed; the apps, drivers and libraries it delivered stay in Code. Delete those with hub_delete_item(type, itemId) per item.
- `deleteCode:true` also deletes the code ids the hub stored for the bundle (the bundle's `codeIds`). Each id is first looked up in its code list: an id with no code behind it (deleted since the install) is refused up front, naming it in `missingCode`, because the hub's delete fails part-way on it; delete the bundle without `deleteCode`, then each remaining item with hub_delete_item. Every item is backed up first (`backupFiles`), and the backups are kept until the delete has run. The sources are read and checked against the backup storage budget (`backupBudgetMb`) before any backup is written, so a source that cannot be read, or backups that would exceed the budget, leave nothing written. If a backup then cannot be written, nothing is deleted, and `backupFiles` lists the backups already written.
- The hub keeps delivered code that is still in use (an installed app, a device, or code that #includes a library) and still reports success. The result lists `codeDeleted` and `codeKept` (type, id, name), and `codeUnverified` when a code list could not be read afterwards. For `codeKept`, remove the app instances or switch the devices to another driver, then delete each item with hub_delete_item. Deleting a library may break apps and drivers that #include it.
- **Unconfirmed delete:** when the hub refuses the delete, answers something unrecognized, or the request fails, the result is `success:false` and the bundle is read again: `bundleExists` says whether it is still there (null when unknown) and, with `deleteCode`, `codeDeleted` / `codeKept` / `codeUnverified` say where each item stands, since the hub can delete part of the code before it reports failure. Check hub_list_bundles before retrying.

### hub_list_bundles

Each entry: id, name, namespace, `sourceUrl` (where it was installed from), `codeIds` (the app, driver and library ids the hub stored for the bundle; what `deleteCode` acts on), and a `contains` summary of the names it delivered. When the hub's summary text cannot be split into names that match `codeIds` (a name containing `]`, or code deleted since the install), the text is given as `content` instead. The bundles' zip passwords are never returned.

### hub_export_bundle

`saveAs` filename sanitization: `.zip` is appended if missing, and non-filename characters are replaced with `_`. The result returns the final `fileName`. Without `saveAs` the bundle's record supplies the name, and an unknown id is refused. With `saveAs` an unknown id surfaces as the hub's failed export (often HTTP 500): check the id with hub_list_bundles.
'''
    ,
        rooms: '''## Rooms

Room tools address a room by its id (a string from hub_list_rooms, passed as `roomId`), never by name. A device is in at most one room. hub_create_room and hub_update_room take this section's acknowledgment key; hub_delete_room takes the one from hub_get_tool_guide(section='hub_admin_write_destructive').

### hub_list_rooms

Every room as `{id, name, deviceCount, deviceIds}`, sorted by name ignoring case; `cursor` pages it (100 per page).

### hub_get_room

Takes the room's `roomId` (from hub_list_rooms). Returns `{id, name, deviceCount, devices}`, the devices read once from the hub's Devices page (as hub_list_devices) with `label`, `name` and `currentStates` (masked as hub_list_devices masks them while Hide passwords and credentials is on: a credential-named state whole, and inside any other a URL's `user:password@` password and a parameter named like a credential). A device not selected for MCP access has `accessible=false` and no states. An id the page does not list has `onHub=false` and `metadataUnavailable=true`: it belongs to a deleted device, whose id the hub's room list keeps. If the page cannot be read the call returns an error. To filter or page a room's devices use hub_list_devices(roomFilter=<room name>).

### hub_create_room

Names must be unique (case-insensitive; the hub itself allows duplicates). A listed device moves out of its previous room; the result carries the new `id`, and `movedDevices` (`[{deviceId, fromRoomId, fromRoom}]`) for each device taken from another room. While Bypass Device Allowlist is off, every listed device must be in the MCP device selection; any other id is refused before anything is saved, and an id that is no device on the hub is refused as unknown. With the bypass on, the hub refuses an unknown id and nothing is saved. To move devices into an existing room use hub_update_room, or set one device's room with hub_update_device -- do NOT create a room for that.

### hub_update_room

`deviceIds` replaces the room's device list, as the hub's Rooms page does: a device left out becomes unassigned, an added one leaves its previous room, `[]` empties the room. Start from hub_get_room(roomId), keep the ids it shows with `accessible=false` in the list you send, and leave out the ones it shows with `onHub=false` (deleted devices; the hub refuses to save a list holding one). While Bypass Device Allowlist is off, adding or removing a device outside the MCP device selection is refused before anything is saved (one already in the room may stay, and a deleted device may be dropped); an added id that is no device on the hub is refused as unknown. A name-only update to a name of 3 or more characters renames the room without touching its devices. An update that sets `deviceIds`, or a rename to a name under 3 characters, re-sends the name and the full device list, so any other change to that room landing in between (a hub_create_room or hub_update_device room move, an edit on the hub's Rooms page) can be undone: send room updates one at a time, waiting for each to finish. While the room lists a deleted device, a rename to a name under 3 characters fails for that reason: rename to 3 or more characters, or first send `deviceIds` without it. The result reports `previousName` after a rename, and `deviceIds`, `deviceCount`, `unassignedDeviceIds` and `movedDevices` (`[{deviceId, fromRoomId, fromRoom}]`, devices taken from another room) when the list was passed. A device id the hub does not know fails the save with nothing written, and the error names it. After a rename, automations or dashboards that name the room may need updating.

### hub_delete_room

Devices become unassigned (not deleted); the result reports `devicesUnassigned`. While Bypass Device Allowlist is off, a room holding a device outside the MCP device selection is refused before anything is deleted (a deleted device the room still lists does not count). Pre-flight: backup <24h, verify the room with hub_get_room(roomId), list the affected devices to the user, get explicit confirmation, set confirm=true.
''',

        slow_ops: '''## Slow operations

The cloud relay can end a request while the hub keeps working. A 2026-07-28 client continues every tool call by itself until it finishes or reaches the 8-slice cap, where a write returns `continuation_limit` naming what did not run and a read returns `slow_read_timeout`. A client may also stop after its own retry limit. A 2025-11-25 client gets no continuation: a few long calls hand back their unfinished part (`in_progress`, `installsRemaining`, `remainingCommands`, `remainingRuleIds`) for a follow-up call, and any other call that runs past the relay loses its response. Each slow-operation response (`in_progress`, `continuation_limit`, `too_many_writes_in_flight`, `slow_read_timeout`) says what to do next.

- Make tool calls one at a time: wait for each call to return or fail before sending the next. Parallel calls are not supported: a read that overlaps a write may fail or describe the hub from before the change, and parallel writes are refused once the hub's write cap is full. A call that returned `in_progress` has returned: continuing it, or reading `hub_get_info` to check on it, is the next call. Split a large Rule Machine change batch.
- The hub's per-app load limiter refuses an app's calls ("generates excessive hub load") once this app's busy time plus that of the app or device it calls (its own a second time when it calls itself) passes uptime x the hub's threshold. The server watches its own busy time and resets the hub's app runtime statistics before that point. When a call is refused anyway and the automatic reset is on, the statistics are reset and, once the reset answers, a refused read or retry-safe write is repeated once unless half the request's time budget is spent; any other write is not repeated, because it may have run some steps first -- check its target before calling it again. A device command the limiter drops can still report success, so the early reset is what protects device commands; read the device back to confirm. The reset clears the Logs > App Stats tab for every app, not only this one, and restarts every app's limiter count; Device Stats are not touched. The guard watches only this app's own total, so a busy app or device it calls can still trip the limiter first. The automatic reset can be turned off under Advanced settings ("Reset the hub's app runtime statistics automatically", default on) and only runs while the Write master is on. To reset the statistics by hand, use hub_delete_logs(mode='appRuntimeStats', confirm=true); it returns this app's App Stats row before and after.
- A write that fails with no result body, or whose response is lost, may still be running on the hub or may already have finished. Wait about 15 seconds. Every write from a 2026-07-28 client shows in `recentWrites` in `hub_get_info` while it runs and for about ten minutes after it finishes (up to 10 of the last 16 writes from all clients together, so newer writes by others can push it out sooner; a restart empties it; `accepted` means background work such as a package deploy was started, not finished), and an identical repeat while it is still active joins it instead of running it twice. Every write, from either protocol revision, leaves started and finished records in `hub_get_logs(mode="mcp", component="write")`, each carrying the tool's target, the JSON-RPC id you sent and the outcome (completed, failed, partial, accepted or unknown). A missing record does not prove the write never ran: read the target before repeating it, because repeating a finished write performs it again.
'''
    ]
}

// Sub-section registry (issue #392). A few sections carry most of the guide, so a caller after one
// fact would otherwise pull a whole large section. This maps each oversized parent
// (hub_admin_write, performance, builtin_app_tools) to narrower keys that hub_get_tool_guide
// accepts directly; parent keys are untouched and still return the whole section.
//
// A sub-key's value is the list of "### " heading PREFIXES it owns inside the parent's markdown.
// A prefix claims EVERY heading it matches (so 'hub_update_app' takes both hub_update_app blocks),
// and the EMPTY list means "owns the preamble" -- the text before the parent's first "### ".
// The invariant ToolGuideSubSectionsSpec enforces: inside one parent, every block is claimed by
// exactly one sub-key, so a new heading owned by nobody -- or by two sub-keys -- fails CI. What it
// canNOT catch is ANNEXATION: a prefix silently swallows any longer heading starting with it, which
// is how 'hub_get_device' already claims hub_get_device_health. That is
// deliberate here, but it means the prefix lists below are not an inventory of what each key serves
// -- when you add a "### " heading, check which prefix already matches it.
def getToolGuideSubSections() {
    return [
        hub_admin_write: [
            hub_admin_write_overview: [],
            hub_admin_write_destructive: ["Destructive Write Tools", "Tool-Specific Requirements",
                                          "hub_call_destructive_ops", "hub_update_firmware"],
            hub_admin_write_radios: ["hub_call_zwave", "hub_set_zwave", "hub_call_zigbee",
                                     "hub_set_zigbee", "hub_call_matter"],
            hub_admin_write_code: ["hub_update_app", "hub_create_app", "hub_update_package"],
            hub_admin_write_system: ["hub_get_info", "hub_list_modes", "hub_manage_mode",
                                     "hub_set_mode_manager", "hub_get_hsm_status",
                                     "hub_set_system_settings", "hub_update_mcp_settings",
                                     "hub_get_hub_mesh", "hub_update_hub_mesh",
                                     "Per-device and per-variable Hub Mesh"]
        ],
        performance: [
            performance_overview: [],
            performance_devices: ["hub_list_devices", "hub_list_device_events", "hub_get_device",
                                  "hub_get_device_health", "hub_get_compatible_devices"],
            performance_diagnostics: ["hub_get_radio_details", "hub_get_metrics", "hub_report_issue", "hub_get_logs", "hub_delete_logs"]
        ],
        builtin_app_tools: [
            builtin_app_tools_overview: [],
            builtin_app_tools_apps: ["hub_read_apps_code", "hub_list_drivers", "hub_list_hpm_packages"],
            builtin_app_tools_rules: ["hub_manage_native_rules_and_apps", "hub_call_rule",
                                      "hub_get_rule"],
            builtin_app_tools_crud: ["Safety model for native CRUD", "CRUD workflow example",
                                     "hub_delete_native_app",
                                     "hub_clone_native_app", "hub_export_native_app",
                                     "hub_import_native_app"]
        ],
    ]
}

// Split a guide section into its "### " blocks. Index 0 is the preamble (everything before the
// first "### "); every later entry starts with its own heading line. Each split CONSUMES the
// newline before the heading, so the blocks reconstruct the section only when rejoined with a
// single "\n" -- every caller depends on that. Used by the sub-section resolver and by the spec
// that proves the split is lossless.
def guideSectionBlocks(text) {
    def blocks = []
    def cur = []
    (text ?: '').toString().split("\n", -1).each { line ->
        if (line.startsWith("### ")) {
            blocks << cur.join("\n")
            cur = []
        }
        cur << line
    }
    blocks << cur.join("\n")
    return blocks
}

// Guide characters per hub_get_tool_guide response. A tool result is JSON-encoded TWICE on the
// wire -- serialized, embedded as a text content block, then serialized again -- which together
// with the response's own fields costs ~5% over the raw markdown, so a 90,000-char page measures
// ~95 KB against the 99,000-byte guard. Every section fits one page today; the full guide (~188 KB)
// does not, and never did.
def guidePageChars() { 90000 }
// Default size of a chunked source, file or full-guide read, kept well under common client tool-result limits.
def defaultReadChunkChars() { 30000 }

// One chunk of a source or file read, its text under `key`. Offsets count UTF-16 units and most emoji take two; half of
// one is not valid text, so a cut inside it moves one unit on. In a closure, whose own class carries the call sites:
// the server class may not grow.
Map _textChunk(String text, String key, int offset, int length) {
    Closure chunk = {
        int total = text.length()
        def (start, end) = [offset, (offset as long) + length].collect { at ->
            int index = (int) Math.min(at as long, total as long)
            if (index <= 0 || index >= total) return index
            int before = (int) text.charAt(index - 1), after = (int) text.charAt(index)
            before >= 0xD800 && before <= 0xDBFF && after >= 0xDC00 && after <= 0xDFFF ? index + 1 : index
        }
        Map result = [totalLength: total, offset: Math.max(start, offset), chunkLength: end - start, hasMore: end < total]
        result.put(key, text.substring(start, end))
        if (end < total) result += [nextOffset: end, remainingChars: total - end, hint: "Call again with offset: ${end} to get the next chunk.".toString()]
        result
    }
    return chunk()
}
// An integer argument of a chunked read. Not private: hub_get_source calls it from inside a closure.
int _intArg(v, String key, int defaultValue, int min, int max) {
    if (v == null) return defaultValue
    String t = (v instanceof Number || v instanceof CharSequence) ? v.toString().trim() : ""
    String outOfRange = "${key} must be an integer from ${min} to ${max}; got ${v}."
    // JSON clients may send 3 as 3.0; a number with no fractional part is still that integer.
    if (v instanceof Number && !t.isLong() && t.isBigDecimal()) {
        BigDecimal d = new BigDecimal(t)
        // Range first: toBigInteger() on an exponent such as 1E+1000000000 builds the whole number.
        if (d.compareTo(new BigDecimal(min)) < 0 || d.compareTo(new BigDecimal(max)) > 0) {
            throw new IllegalArgumentException(outOfRange)
        }
        if (d.signum() == 0 || d.stripTrailingZeros().scale() <= 0) t = d.toBigInteger().toString()
    }
    if (!t.isLong() || t.toLong() < min || t.toLong() > max) {
        throw new IllegalArgumentException(outOfRange)
    }
    return t.toInteger()
}
def fullGuidePageChars() { defaultReadChunkChars() }

// Page a guide payload so NO hub_get_tool_guide call can dead-end on the response-size guard: the
// documented no-section call used to exceed the cap outright, and a size-guard envelope hands the
// caller nothing at all. Content that fits one page comes back whole with no nextCursor, which is
// every section and sub-section call today. Anything larger pages AUTOMATICALLY, whether or not a
// cursor was passed -- an unanswerable call is worse than a first page. Pages break on a line
// boundary so no markdown line is ever split, and a cursor aimed at a payload that was never paged
// is rejected rather than silently lopping the head off the caller's section.
def paginateGuideContent(content, cursor, int pageChars = guidePageChars()) {
    String text = (content ?: '').toString()
    int total = text.length()
    int start = _parseListCursor(cursor, total, "hub_get_tool_guide")
    if (start > 0 && total <= pageChars) {
        throw new IllegalArgumentException(
            "cursor ${start} does not belong to this payload: it fits one response (${total} chars) and was never paged, " +
            "so paging from ${start} would silently drop the first ${start} characters. Omit cursor. " +
            "A cursor is only valid for the call that returned it -- the no-section full-guide call.")
    }
    int end = Math.min(start + pageChars, total)
    if (end < total) {
        // A newline at end itself would make the page one character too long.
        int nl = text.lastIndexOf("\n", end - 1)
        if (nl > start) end = nl + 1
    }
    return [
        content: text.substring(start, end),
        nextCursor: end < total ? end.toString() : null,
        totalChars: total,
        offset: start
    ]
}

// Resolve a sub-section key to [parent: <section key>, content: <markdown>], or null when the key
// is not one. Block 0 goes to the sub-key declared with an empty prefix list; every other block
// goes to the sub-key one of whose prefixes starts its heading text. Blocks are rejoined with a
// single "\n" per guideSectionBlocks' contract. Returns null rather than empty content when nothing
// matched (a renamed heading, a misspelled parent key), so the caller answers with the loud
// unknown-section error instead of a plausible empty success.
def guideSubSectionLookup(subKey) {
    def registry = getToolGuideSubSections()
    def parentKey = registry.keySet().find { registry[it].containsKey(subKey) }
    if (!parentKey) return null
    def prefixes = registry[parentKey][subKey]
    def blocks = guideSectionBlocks(_servedGuideSections()[parentKey])
    def mine = []
    blocks.eachWithIndex { block, idx ->
        if (idx == 0) {
            if (!prefixes) mine << block
            return
        }
        def heading = block.split("\n", -1)[0].substring(4)
        if (prefixes.any { heading.startsWith(it) }) mine << block
    }
    if (!mine) return null
    return [parent: parentKey, content: mine.join("\n")]
}
