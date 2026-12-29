library(name: "McpNativeRulesLib", namespace: "mcp", author: "kingpanther13", description: "Native Rule Machine runtime, generic native app authoring, app deletion and backup compatibility for the MCP Rule Server.")

def _getAllToolDefinitions_partNativeRM() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        // Native Rule Machine runtime and administrative tools.
        [
            name: "hub_list_rules",
            description: "List the Rule Machine 5.x rules and the Visual Rules, with each rule's id, label, `kind` (`ruleMachine` or `visualRule`) and live `status` (`active`/`paused`/`stopped`/`disabled`).[[FLAT_TRIM]] Requires the Read master.[[/FLAT_TRIM]][[FLAT_TRIM]] A Visual Rule row also carries `version` ('2.0' or '1.0'); its status comes from the hub's app list (the red-X flag and the builder's (Paused) name marker) and it is never stopped. `active` there does not mean the hub runs it: a rule whose stored document the hub did not activate also lists as active, and hub_get_visual_rule's `activated` tells. `status` is `unknown` when the hub's app list is momentarily unreadable. Status reflects Rule Machine's name decoration (refreshed after an MCP stop, start, pause or resume); a decorated rule's paused/stopped come from its own state, and a row marked statusSource:'name' fell back to the decoration for one flag or both because that state could not be fully read. A stop made outside MCP may show only after the rule's page is next opened, which hub_get_app_config(appId) does. For ONE rule's state, call hub_get_rule(ruleId) instead of listing every rule — its health returns that rule's paused/disabled/stopped/broken directly. Button Rules, Basic Rules and other classic apps (Room Lighting, Notifier, Button Controllers) are not listed here: `hub_list_apps` (scope='instances') lists them with their enabled/disabled state (nameFilter:'Button Rule' finds Button Rules). Call `hub_get_tool_guide(section='builtin_app_tools_rules')` for the status-detection semantics and platform limitations on RM rule internals.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    labelFilter: [type: "string", description: "Case-insensitive label substring; applied before pagination."],
                    cursor: [type: "string", description: "Opt-in pagination cursor. Omit for unbounded; pass \"\" for the first page, iterate nextCursor (page size 50)."]
                ]
            ]
        ],
        [
            name: "hub_call_rule",
            description: "Run the actions of one or more rules, or stop, start, pause or resume them: Rule Machine rules and Button Rules, and Visual Rules (actions, pause and resume).[[FLAT_TRIM]] Requires the Write master. Each rule is acted on through its own page button (a Visual Rule through its builder's endpoint), one at a time, with per-rule results on a batch. stop/start/pause/resume leave a rule already in that state alone; a repeated actions runs the actions again.[[/FLAT_TRIM]] Call `hub_get_tool_guide(section='builtin_app_tools_rules')` for action semantics.",
            inputSchema: [
                type: "object",
                properties: [
                    ruleId: [type: ["integer", "array"], items: [type: "integer"], description: "Rule ID from hub_list_rules (Rule Machine rules and Visual Rules; a Button Rule's from hub_list_apps(nameFilter:'Button Rule')), or an array of rule IDs to act on in one call"],
                    action: [type: "string", enum: ["actions", "stop", "start", "pause", "resume"], description: "Required. actions runs the rule's actions at once, without its triggers or Required Expression (conditions inside the actions, such as IF blocks, are still evaluated; a Visual Rule's conditions still pick the branch); stop/start stop or restart a Rule Machine rule; pause/resume pause or resume the rule."],
                ],
                required: ["ruleId", "action"]
            ]
        ],
        [
            name: "hub_set_rule_private_boolean",
            description: "Set the private boolean of one or more Rule Machine rules to true or false (strict: accepts Boolean or lowercase string 'true'/'false' only).[[FLAT_TRIM]] Requires the Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    ruleId: [type: ["integer", "array"], items: [type: "integer"], description: "Rule ID from hub_list_rules (a Button Rule's from hub_list_apps(nameFilter:'Button Rule')), or an array of rule IDs to set together. Rule Machine rules and Button Rules only"],
                    value: [type: "boolean", description: "Target value for the rule's Private Boolean."]
                ],
                required: ["ruleId", "value"]
            ]
        ],
        [
            name: "hub_set_native_app",
            description: "Create, update or drive the native forms of classic Hubitat apps: Room Lighting, Button Controllers and Button Rules, Basic Rules, Notifier, Groups and Scenes, Thermostat Scheduler and Controller, and user or community apps. group replaces a parent's whole list of child-app groups, set_type moves a user app to another user app type, and config writes Climate Scheduler or Room Occupancy Lighting settings (enabled:false deletes the room's app). Omit operation for help; select a write operation without confirm for its schema. create and update run the app's own pages and Done as the browser does. Writes require confirm=true and a recent backup; partial changes can remain. A reply too long for the response limit gives its defaults reports as counts. create's appType is a built-in parent app's name on the hub; without confirm it lists them. Rule Machine rules use hub_set_rule (create makes only an empty one); guide: set_native_app_reference.",
            inputSchema: [type: "object", additionalProperties: false, properties: [operation: [type: "string", enum: ["create", "update", "form", "group", "set_type", "config"]], appId: [type: "integer", minimum: 1], args: [type: "object"], confirm: [type: "boolean"], bestPracticeKey: [type: "string"]]]
        ],
        [
            name: "hub_get_rule",
            description: """Read one Rule Machine rule, Button Rule or Basic Rule: its health and, for a Rule Machine 5.1 rule or Button Rule, its actions, conditions, triggers, expressions, settings and local variables; for a Basic Rule, its settings. Any other installed app returns its health alone.[[FLAT_TRIM]] The rule's page is not opened and its configuration is not changed: broken comes from the rule's own check, which can refresh the rule's stored broken flag. health carries broken, brokenRows (the rows Rule Machine's page marks broken, by kind and native id; a marked row alone does not make the rule broken), paused, stopped, privateBoolean, disabledActions, disabledTriggers, structuralIssues, the red-X disabled flag and the live eventSubscriptionCount and scheduledJobCount; the raw subscription and job lists come from hub_get_app_config(includeStatus: true).[[/FLAT_TRIM]] health.ok=false with unreadable=false means issues names a problem or checkErrors names a failed read; unreadable=true means nothing could be read, which is not evidence of breakage. Call `hub_get_tool_guide(section='builtin_app_tools_rules')` for the full health reference.""",
            inputSchema: [
                type: "object",
                properties: [
                    ruleId: [type: "integer", minimum: 1, description: "The rule's installed-app id, from hub_list_rules (a Button Rule's or Basic Rule's from hub_list_apps(scope:'instances'))."],
                    sections: [type: "array", items: [type: "string", enum: ["actions", "conditions", "triggers", "expressions", "settings", "localVariables"]], description: "Document sections to return; default all. health always returns first and localVariables with every read but a page of another section, so [] returns them alone. A read too large for one response pages the first part that does not fit (pagedSection, nextCursor) and lists the other parts that do not fit in omittedSections."],
                    cursor: [type: "string", description: "Page one section, localVariables included: pass \"\" for the first page, then each nextCursor. Requires exactly one section."],
                    limit: [type: "integer", minimum: 1, maximum: 100, description: "Rows per page when paging (default 50)."]
                ],
                required: ["ruleId"]
            ]
        ],
        [
            name: "hub_delete_native_app",
            description: """Delete any native automation app (RM rule, Visual Rule, Room Lighting instance, Button Controller / Button Rule, Basic Rule, Notifier, Group, Scene, etc.). Same endpoint family across all of them.[[FLAT_TRIM]] force=false (default) refuses an app that has child apps or child devices, because the hub deletes them with it and the backup does not hold them; force=true deletes them all.[[/FLAT_TRIM]]

BEFORE DELETE: full snapshot saved to File Manager (backup.backupKey).[[FLAT_TRIM]] hub_restore_backup (in hub_manage_backup) with that key recreates a rule (a Visual Rule with its saved document) or an app a built-in parent app creates. Any other app, built-in or user, must be added again by hand first; the backup then gives back its settings only.[[/FLAT_TRIM]]

Requires Write master + confirm=true + recent hub backup.""",
            inputSchema: [
                type: "object",
                properties: [
                    appId: [type: "integer", description: "Installed-app ID."],
                    force: [type: "boolean", description: "true = also delete the app's child apps and child devices, and force the delete. Default false."],
                    stateOnly: [type: "boolean", description: "true = keep the app and its settings and clear only its stored state, which empties a rule. Only a Rule Machine 5.1 rule, Button Rule or Visual Rule 2.0 can get it back from its backup; for any other app it is lost."],
                    confirm: [type: "boolean", description: "Must be true."]
                ],
                required: ["appId", "confirm"]
            ]
        ],
        [
            name: "hub_set_app_disabled",
            description: "Enable or disable any installed app (the admin UI red-X) without deleting it — reversible and preserves the app's config. For Rule Machine rules use hub_call_rule(action:'pause'/'resume') instead. Write master only — no confirm/backup needed[[FLAT_TRIM]]; the disabled flag is read-back verified[[/FLAT_TRIM]].",
            inputSchema: [
                type: "object",
                properties: [
                    appId: [type: "integer", description: "Installed-app ID to enable/disable (from hub_list_apps)."],
                    disabled: [type: "boolean", description: "true = disable the app (stop it running), false = enable it."]
                ],
                required: ["appId", "disabled"]
            ]
        ],
    ] }
    return defs()
}

// Enable/disable any installed app via POST /installedapp/disable {id, disable} -- the documented
// Vue admin wire format (red-X). Reversible (re-enable with disabled=false). A POST that doesn't
// throw is NOT proof; the disabled flag is read back from /installedapp/json/<id>.
def toolSetAppDisabled(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
    def id = args?.appId
    if (id == null || !id.toString().isInteger() || id.toString().toInteger() <= 0) {
        throw new IllegalArgumentException("appId must be a positive integer (got: '${id}')")
    }
    int appId = id.toString().toInteger()
    if (args?.disabled == null) {
        throw new IllegalArgumentException("disabled is required (true to disable the app, false to enable it)")
    }
    if (!(args.disabled.toString() in ["true", "false"])) {
        throw new IllegalArgumentException("disabled must be true or false (got '${args.disabled}'). Nothing was changed.")
    }
    boolean disable = args.disabled.toString() == "true"
    // The call runs inside this app, so disabling it would cut off every client, from any token.
    if (disable && _targetsThisApp([appId: appId])) {
        throw new IllegalArgumentException("hub_set_app_disabled cannot disable the MCP Rule Server app itself: every client would lose its connection. Disable it on the Apps page of the hub's web UI.")
    }
    _requireUnprotectedAppMutation(appId, "enable or disable")
    // The hub answers {"result":true} for an app that does not exist.
    if (getAppByAppId(appId as Long)?.id?.toString() != appId.toString()) {
        throw new IllegalArgumentException("No installed app has id ${appId}. Nothing was changed. hub_list_apps(scope='instances') lists the installed apps.")
    }
    try {
        hubInternalPostJson("/installedapp/disable", groovy.json.JsonOutput.toJson([id: appId, disable: disable]))
    } catch (Exception e) {
        return [success: false, appId: appId, error: "POST /installedapp/disable failed: ${e.message}", note: "Verify the app id with hub_list_apps and retry."]
    }
    // Read the flag back. Distinguish empty body / GET exception / missing-key so a read-back
    // miss can't masquerade as a clean false-RED, and a missing 'disabled' key can't be read as
    // false (a silent false-GREEN). A bare GET exception means the WRITE may have committed.
    def observed = null
    def readErr = null
    try {
        def txt = hubInternalGet("/installedapp/json/${appId}")
        if (txt) {
            def parsed = new groovy.json.JsonSlurper().parseText(txt)
            if (parsed instanceof Map && parsed.containsKey("disabled")) {
                observed = (parsed.disabled == true)
            } else {
                readErr = "read-back response carried no 'disabled' field"
            }
        } else {
            readErr = "read-back returned an empty body"
        }
    } catch (Exception e) {
        readErr = e.message
        mcpLog("warn", "hub-admin", "hub_set_app_disabled ${appId}: read-back of /installedapp/json/${appId} failed: ${e.message}")
    }
    if (observed == disable) {
        mcpLog("info", "hub-admin", "Set installed app ${appId} disabled=${disable}")
        Map open = atomicState.unfinishedRoomRestores as Map
        if (open?.any { it.value.appId?.toString() == appId.toString() }) atomicState.unfinishedRoomRestores = open.findAll { it.value.appId?.toString() != appId.toString() }
        return [success: true, appId: appId, disabled: disable, message: "App ${appId} disabled flag is now ${disable}."]
    }
    if (observed == null) {
        return [success: false, appId: appId, error: "POST /installedapp/disable was accepted but the disabled state could not be confirmed (${readErr ?: 'unparseable read-back'}).", note: "The change may already be applied -- re-check with hub_list_apps before retrying; do NOT blindly re-POST."]
    }
    return [success: false, appId: appId, disabled: observed, error: "POST accepted but read-back shows disabled=${observed} (wanted ${disable}).", note: "The hub may not have committed the flag; retry, or check the app in the hub UI."]
    }.call(null)
}

// Enumerate Rule Machine rules via the official hubitat.helper.RMUtils API and ghost-filter them
// against the live /hub2/appsList tree, whose nodes also carry each rule's status.
//
// RMUtils is an optional platform class -- absent on hubs that have never
// installed Rule Machine. Absence manifests as NoClassDefFoundError or
// ClassNotFoundException (both Error subclasses, uncaught by catch Exception),
// hence the catch Throwable + null-guarded .message; the caller classifies which
// Throwables are a quiet "RM not installed" vs a real failure to surface.
//
// Returns [combined, ghostIds, rmError, treeReadable, liveApps]:
//   combined     -- id(String) -> entry map, ghost-filtered when the tree read
//   ghostIds     -- ids RMUtils reported that are absent from /hub2/appsList
//   rmError      -- the RMUtils lookup error string (null on success)
//   treeReadable -- false when /hub2/appsList could not be read; combined is
//                   then UNfiltered (may still carry ids of deleted rules)
//   liveApps     -- the /hub2/appsList map (id -> [name, disabled, type]) used for the
//                   ghost filter AND hub_list_rules status enrichment; null when
//                   the tree was unreadable (treeReadable=false)
private Map _rmCollectFilteredRmRules() {
    def combined = [:]
    def rmError = null
    try {
        def rules = hubitat.helper.RMUtils.getRuleList("5.0") ?: []
        rules.each { r -> registerRmRule(combined, r) }
    } catch (Throwable e) {
        rmError = e.toString()
    }

    // Filter RMUtils ghosts. RMUtils.getRuleList() reads Rule Machine's own rule-list location
    // variables, which its parent app rewrites only when it runs, so a deleted rule's id lingers
    // there until then. /hub2/appsList is authoritative: drop any rule whose id isn't in it.
    // If /hub2/appsList itself fails, fall through with unfiltered
    // output (treeReadable=false) so hub_list_rules keeps visibility on a
    // transient hub error.
    def ghostIds = []
    def treeReadable = false
    def liveApps = null
    try {
        liveApps = _collectLiveApps()
        if (liveApps != null) {
            treeReadable = true
            def filtered = [:]
            combined.each { id, entry ->
                def idInt
                try { idInt = (id instanceof Number) ? id.intValue() : id.toString().toInteger() }
                catch (Exception ignored) { idInt = null }
                if (idInt != null && liveApps.containsKey(idInt)) {
                    filtered.put(id, entry)
                } else {
                    if (idInt != null) ghostIds << idInt
                }
            }
            combined = filtered
        }
    } catch (Throwable e) {
        mcpLog("warn", "rm-interop", "_rmCollectFilteredRmRules: could not cross-check RMUtils output against /hub2/appsList (${e.message}); returning unfiltered")
    }
    return [combined: combined, ghostIds: ghostIds, rmError: rmError, treeReadable: treeReadable, liveApps: liveApps]
}

// List the Rule Machine 5.x rules via RMUtils, with deleted rules whose ids RM's rule-list variables still
// carry dropped by a /hub2/appsList cross-check (_rmCollectFilteredRmRules), and the Visual Rules from
// that same app list; this tool formats, paginates, and classifies the result.
def toolListRmRules(args) {
    def collected = _rmCollectFilteredRmRules()
    def combined = collected.combined
    def rmError = collected.rmError
    def ghostIds = collected.ghostIds
    def treeReadable = collected.treeReadable
    def liveApps = collected.liveApps

    // Status comes from each rule's /hub2/appsList node: its red-X flag and its name decoration, which
    // the returned page's decorated rows then settle from their own state. When the tree was unreadable
    // the rules are returned unfiltered and carry no node data, so status is "unknown".
    def unsettled = [:]
    combined.values().each { entry ->
        entry.kind = "ruleMachine"
        def flags = _rmAnnotateRuleStatus(entry, treeReadable, liveApps)
        if (flags != null) unsettled.put(entry.id?.toString(), flags)
    }
    // Visual Rules come from the same app list; their status needs no state read.
    (liveApps ?: [:]).each { id, node ->
        def row = _rmVisualRuleRow(id as Integer, node)
        if (row != null) combined.put(id.toString(), row)
    }

    // combined.values() returns a Collection view in some Groovy versions; materialize
    // as a concrete List via toList() so subList in _paginateList is safe.
    def rules = combined.values().sort { it.label ?: "" }.toList()
    def labelFilter = args?.labelFilter?.toString()?.toLowerCase()
    if (labelFilter) rules = rules.findAll { (it.label ?: "").toString().toLowerCase().contains(labelFilter) }

    def cursor = args?.cursor
    def paged = _paginateList(rules, cursor, 50, "hub_list_rules")
    // State reads run only for the returned page: a hub can carry hundreds of decorated rules.
    List nameOnly = []
    paged.page.each { entry ->
        def flags = unsettled.get(entry.id?.toString())
        if (flags != null && !_rmSettleRuleStatusFromState(entry, flags)) nameOnly << entry.id
    }
    def result = [
        // RM labels and names leave as the user typed them: the hub stores "Heat On <67" as "Heat On &lt;67".
        rules: paged.page.collect { r ->
            def clean = [:] + r
            if (r.kind != "visualRule") ["label", "name"].each { k -> if (clean[k] instanceof CharSequence) clean[k] = stripAppConfigHtml(clean[k]) }
            clean
        },
        count: paged.page.size()
    ]
    if (cursor != null) {
        result.total = rules.size()
        if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    }
    if (ghostIds) {
        result.ghostsFiltered = ghostIds.sort()
        result.ghostNote = "RMUtils reported ${ghostIds.size()} rule id(s) that no longer exist in /hub2/appsList — these rules were deleted, and Rule Machine's own rule list keeps their ids until its parent app next runs. Filtered out of the rules list."
    }
    if (!treeReadable) {
        result.visualRulesNote = "/hub2/appsList was unreadable, so Visual Rules are not listed. Retry."
    }
    if (!treeReadable && !rules.isEmpty()) {
        result.statusNote = "/hub2/appsList was unreadable, so each rule's status is \"unknown\" (enabled/paused/stopped/disabled could not be determined). Retry."
    }
    if (nameOnly) {
        result.statusSourceNote = "The state of rule(s) ${nameOnly.join(', ')} could not be fully read, so their paused flag, stopped flag or both come from the name decoration (statusSource:'name'), which shows one of them at a time and can lag a stop made elsewhere. hub_get_rule reads one rule's state.".toString()
    }
    // Classify a lookup failure. A class-resolution error (RM not installed) is quiet; anything else
    // (a timeout, an internal platform issue) is surfaced so operators can investigate rather than get
    // a silent empty result. Each substring is scoped tightly, since a broad one would also swallow
    // unrelated Groovy runtime errors (a shape change in RMUtils' return value surfaces as a
    // MissingMethodException against registerRmRule):
    //   - NoClassDefFoundError / ClassNotFoundException / "unable to resolve class":
    //     JVM-level class-resolution errors; unambiguous "RM not installed" signal.
    //   - "Cannot get property 'helper'": the Hubitat sandbox returns null for
    //     unresolved `hubitat.helper.X` namespace lookups; scoping to 'helper'
    //     limits the match to the hubitat.helper.RMUtils path specifically.
    def classMissing = { String msg ->
        if (!msg) return false
        if (msg.contains("NoClassDefFoundError") ||
            msg.contains("ClassNotFoundException") ||
            msg.contains("unable to resolve class")) return true
        return msg.contains("Cannot get property") && msg.contains("'helper'")
    }
    if (rmError && classMissing(rmError)) {
        result.note = "Rule Machine not detected on this hub."
    } else if (rmError) {
        result.success = false
        result.error = "RMUtils.getRuleList failed: ${rmError}".toString()
        result.note = "Retry; if it persists, check that Rule Machine is installed with hub_list_apps."
        if (treeReadable) result.note += " The Visual Rules listed are complete; only the Rule Machine rules are missing."
    }
    return result
}

// A Visual Rules Builder rule's hub_list_rules row, or null for any other app. The red-X flag is
// disabled; the builder's (Paused) name marker is paused. A Visual Rule has no stop.
private Map _rmVisualRuleRow(Integer id, Map node) {
    def m = (node?.type?.toString() ?: "") =~ /^Visual Rule Builder (1\.0|2\.0)$/
    if (!m.matches()) return null
    // The name is the raw string the user typed: only the exact suffix is removed, no markup stripped.
    String raw = node.name?.toString()
    boolean paused = raw != null && raw.endsWith(_vrbPausedSuffix())
    String label = paused ? _vrbBareName(raw, true) : raw
    def row = [id: id, label: label, name: label, type: node.type, kind: "visualRule", version: m.group(1)]
    if (node.disabled != null) row.disabled = node.disabled == true
    if (raw != null) row.paused = paused
    row.status = row.disabled == true ? "disabled" : (raw == null || node.disabled == null ? "unknown" : (paused ? "paused" : "active"))
    return row
}

// Normalize a single RMUtils rule entry into a consistent map and register under combined[id].
// RMUtils.getRuleList("5.0") returns single-entry Maps `[<id>: "<label>"]`, the key arriving as String or
// Integer depending on how the hub built the Map; a raw id is kept as a defensive fallback.
private void registerRmRule(Map combined, def r) {
    def id
    def label
    def name
    if (r instanceof Map && r.size() == 1) {
        def entry = r.entrySet().iterator().next()
        // Coerce to Integer (via string) so downstream consumers get the Integer id advertised in
        // hub_list_rules' response schema.
        def rawKey = entry.key
        try {
            id = (rawKey instanceof Number) ? rawKey.toInteger() : rawKey.toString().toInteger()
        } catch (NumberFormatException coerceErr) {
            // Returning the raw key would silently violate the tool's
            // ruleId: integer schema (callers would see a String id in the
            // response and fail to dispatch hub_call_rule against it). Skip
            // the entry and surface the anomaly via logs instead.
            def keyType = rawKey instanceof Number ? 'Number' : rawKey instanceof String ? 'String' : 'other'
            mcpLog("warn", "rm-interop", "registerRmRule: non-integer ruleId '${rawKey}' (type=${keyType}) in the RM rule list -- skipping entry")
            return
        }
        label = entry.value?.toString()
        name = label
    } else if (!(r instanceof Map)) {
        id = r
    }
    if (id == null) return
    def key = id.toString()
    if (!combined.containsKey(key)) {
        combined.put(key, [id: id, label: label, name: name, type: null])
    }
}

// Annotate an RM rule entry (in place) with disabled/paused booleans, a status summary,
// and requiredExpressionFalse. WHY decoration-detection (full algorithm in the
// builtin_app_tools guide): RMUtils exposes no paused or stopped boolean, so both are found
// by diffing the app's /hub2/appsList name against its RMUtils label (a decorated row on the
// returned page then reads its exact flags from app state). A stopped rule
// reaches this function through EITHER of two channels and both are read here: the
// "(Stopped)" suffix can sit on the RMUtils LABEL while the appsList name stays clean, or it
// can sit in the appsList-name REMAINDER the "(Paused)" diff already computes. The diff is
// what proves a suffix is a runtime decoration rather than the rule's real name — a rule
// literally NAMED "... (Paused)"/"... (Stopped)" carries the suffix in BOTH strings, so
// neither channel fires. The suffix is stripped from the returned label/name in the SAME
// encoding the undecorated path returns (RMUtils entity-escaping preserved), never swapped
// for the HTML-stripped/decoded form the comparison uses. status is a precedence SUMMARY
// (disabled > stopped > paused > active); the booleans stay
// independent — a rule paused first then disabled keeps its decoration, so
// {disabled:true, paused:true, status:"disabled"} is truthful. "unknown" (booleans then
// omitted, never asserted false) covers both a null liveApps (whole tree unreadable) and
// this one rule's node lacking data.disabled / name / RMUtils label.
// Returns the name-derived flags of a decorated row, which _rmSettleRuleStatusFromState
// later settles from app state, or null for an undecorated row, which is never re-read: its
// state is taken as not paused and not stopped.
private Map _rmAnnotateRuleStatus(Map entry, boolean treeReadable, Map liveApps) {
    def idInt
    try { idInt = (entry.id instanceof Number) ? entry.id.intValue() : entry.id?.toString()?.toInteger() }
    catch (Exception ignored) { idInt = null }
    def node = (treeReadable && idInt != null && liveApps != null) ? liveApps[idInt] : null
    if (node == null) {
        entry.status = "unknown"
        return null
    }
    if (node.type instanceof String && node.type) entry.type = node.type
    def disabledRaw = node.disabled
    def cleanApps = stripAppConfigHtml(node.name)
    def cleanRm = stripAppConfigHtml(entry.label)
    if (disabledRaw == null || cleanApps == null || cleanRm == null) {
        def missing = []
        if (disabledRaw == null) missing << "data.disabled"
        if (cleanApps == null) missing << "appsList name"
        if (cleanRm == null) missing << "RMUtils label"
        mcpLog("warn", "rm-interop", "_rmAnnotateRuleStatus: rule ${entry.id} has incomplete node data (missing ${missing.join(', ')}); status unknown")
        entry.status = "unknown"
        return null
    }
    def disabled = disabledRaw == true
    def paused = false
    // The literal-name test is "appsList still starts with the WHOLE RMUtils label" -- the
    // same evidence channel B uses to tell decoration from name. Testing only that appsList
    // does not END with " (Stopped)" got case three wrong: a rule literally named
    // "X (Stopped)" that is ALSO paused has appsList "X (Stopped) (Paused)", which ends
    // with "(Paused)", so the suffix in its real name read as a runtime decoration. It was
    // then reported status:"stopped" AND had "(Stopped)" stripped from both label and name,
    // so a name-to-id lookup could no longer find the rule.
    boolean stopped = (cleanRm.endsWith(" (Stopped)") && !cleanApps.startsWith(cleanRm))
    if (cleanApps != cleanRm && cleanApps.startsWith(cleanRm)) {
        def remainder = cleanApps.substring(cleanRm.length())
        if (remainder.contains("(Paused)")) paused = true
        if (remainder.contains("(Stopped)")) stopped = true
        if (remainder.contains("(Required Expression false)")) entry.requiredExpressionFalse = true
    }
    if (stopped) {
        entry.label = _rmStripTrailingDecoration(entry.label, "(Stopped)")
        entry.name = _rmStripTrailingDecoration(entry.name, "(Stopped)")
    }
    _rmApplyRuleStatus(entry, disabled, paused, stopped)
    // Undecorated rows need no state read: a hub can carry hundreds of rules.
    return (paused || stopped) ? [appId: idInt, disabled: disabled, paused: paused, stopped: stopped] : null
}

// The name carries one decoration at a time ("(Stopped)" hides "(Paused)") and can lag a stop made
// without rendering the rule's page, so a decorated row reads its real flags from app state. A state
// read that fails, or a flag entry that is not true/false, leaves the name-derived flag in place and
// marks the row statusSource:'name'; returns false then.
private boolean _rmSettleRuleStatusFromState(Map entry, Map flags) {
    boolean paused = flags.paused
    boolean stopped = flags.stopped
    boolean fromState = true
    try {
        Map status = _appStatusFlagsRead(flags.appId as Integer)
        // A rule that was never paused or stopped has no entry for it.
        Map statePaused = _appStatusFlag(status, "paused")
        Map stateStopped = _appStatusFlag(status, "stopped")
        if (statePaused.missing) throw new IllegalStateException("its status page carried no appState")
        [statePaused, stateStopped].each { if (it.present && it.value == null) fromState = false }
        if (statePaused.value != null || !statePaused.present) paused = statePaused.value == true
        if (stateStopped.value != null || !stateStopped.present) stopped = stateStopped.value == true
        if (!fromState) mcpLog("warn", "rm-interop", "_rmSettleRuleStatusFromState: rule ${entry.id} has a paused/stopped entry that is not true or false; that flag comes from its appsList name")
    } catch (Exception e) {
        fromState = false
        mcpLog("warn", "rm-interop", "_rmSettleRuleStatusFromState: rule ${entry.id} state read failed (${e.message}); status from its appsList name")
    }
    _rmApplyRuleStatus(entry, flags.disabled as boolean, paused, stopped)
    if (!fromState) entry.statusSource = "name"
    return fromState
}

private void _rmApplyRuleStatus(Map entry, boolean disabled, boolean paused, boolean stopped) {
    entry.disabled = disabled
    entry.paused = paused
    entry.stopped = stopped
    entry.status = disabled ? "disabled" : (stopped ? "stopped" : (paused ? "paused" : "active"))
}

// Drop a trailing runtime decoration from a label WITHOUT re-encoding it: the caller's
// string keeps whatever escaping its source used, so a decorated and an undecorated rule
// come back in the same encoding. Returns the input unchanged when the suffix is absent.
private String _rmStripTrailingDecoration(Object raw, String suffix) {
    def s = raw?.toString()
    if (s == null) return null
    // RMUtils labels can carry trailing spaces, so match past them.
    def trimmed = s.replaceAll(/\s+$/, "")
    if (!trimmed.endsWith(suffix)) return s
    return trimmed.substring(0, trimmed.length() - suffix.length()).replaceAll(/\s+$/, "")
}

// Normalize a ruleId argument that may be a single id or a list of ids into a deduped List<Integer>.
// Whether each id is a rule is _rmRequireRuleTargets' job.
private List<Integer> _rmRuleIdListArg(Object raw, boolean visualRules = false) {
    if (raw == null) throw new IllegalArgumentException("ruleId is required")
    def rawList = (raw instanceof List) ? raw : [raw]
    String find = "Find rule ids with ${_rmRuleIdSources(visualRules)}."
    if (rawList.isEmpty()) throw new IllegalArgumentException("ruleId array must not be empty: name one rule id or more. ${find}")
    List<Integer> ids = []
    rawList.each { id ->
        def n = _exactIntId(id)
        if (n == null) {
            throw new IllegalArgumentException("${_idShown(id)} is not a valid rule id for ruleId (a positive whole number within the hub's id range). ${find}")
        }
        if (!ids.contains(n)) ids << n
    }
    return ids
}

// Run a rule's actions, or stop, start, pause or resume it, through the rule's own page buttons, the
// route the hub UI takes: runAction runs the action list; stopRule and pausRule are toggles, so their
// state is read first and a rule already in the target state is left alone. stopRule on a running
// rule sets state.stopped (unsubscribe + cancel delays/repeats/waits); on a stopped rule it clears it
// and re-runs initialize(). The private boolean is reset only by Update Rule on a stopped rule, not
// by this click. A Visual Rule runs and pauses through its builder's own endpoints and has no stop.
// A button click is an HTTP request, which the platform's per-app load limiter does not check.
//
// Not destructive -- invokes existing user-configured automation.
def toolRunRmRule(args) {
    if (args?.ruleId == null) throw new IllegalArgumentException("ruleId is required")
    List<Integer> ruleIds = _rmRuleIdListArg(args.ruleId, true)
    // No default: a call that leaves action out must not run every action, skipping the rule's conditions.
    def action = args?.action
    if (!(action in ["actions", "stop", "start", "pause", "resume"])) {
        throw new IllegalArgumentException("${action == null ? 'action is required' : "Invalid action '${action}'"}: 'actions' (runs the rule's actions without its triggers or Required Expression), 'stop', 'start', 'pause' or 'resume'. Nothing was dispatched.")
    }
    ruleIds.each { _requireUnprotectedAppMutation(it, "change rule runtime") }
    Map guard = _rmRequireRuleTargets(ruleIds, "hub_call_rule", true)
    if (guard.failure) return _rmRunGuardFailure(ruleIds, guard)
    // The hub accepts a click on a disabled app but runs none of its handlers: actions would report a run that never
    // happened, and a toggle would click and then fail its read-back. The whole call is refused, as for an invalid id.
    _rmRefuseDisabled(guard.disabled, 'hub_call_rule action')
    // The guard admits only built-in types, so every type it returns is in the hubitat namespace.
    List<Integer> visual = ruleIds.findAll { _rmIsVisualRuleType('hubitat', guard.types.get(it)) }
    if (visual && action in ["stop", "start"]) {
        throw new IllegalArgumentException("Visual Rules have no stop or start; rule(s) ${visual.join(', ')} are Visual Rules. Use action:'pause' or 'resume' for them. Nothing was dispatched.")
    }
    List<Integer> classic = visual.findAll { Integer id -> guard.types.get(id) == "Visual Rule Builder 1.0" }
    if (classic) throw new IllegalArgumentException("Rule(s) ${classic.join(', ')} are Visual Rule Builder 1.0 rules. Nothing was dispatched. ${_vrbClassicText()}")
    boolean runActions = (action == "actions")
    def perRule = { Integer id ->
        boolean isVisual = visual.contains(id)
        if (runActions) return isVisual ? _vrbRunNow(id) : _rmRunActionsButton(id)
        if (action in ["pause", "resume"]) return isVisual ? _vrbTogglePaused(id, action) : _rmTogglePaused(id, action)
        return _rmToggleStopped(id, action)
    }
    if (ruleIds.size() == 1) {
        def single = perRule(ruleIds[0])
        // Every call echoes ruleIds, scalar and array alike, so callers can read one key on every shape.
        single.ruleIds = ruleIds
        return single
    }
    // Per-rule loop with a relay-budget checkpoint: each rule is a state read, a button click and a page
    // render, so a long list can outlive the response budget. The toggles no-op rules already in the
    // target state, so re-issuing with the remainder is safe.
    def results = []
    List remaining = []
    boolean budgetPaused = false
    for (int i in 0..<ruleIds.size()) {
        if (i > 0 && _timeBudgetExceeded(args?.__reqT0 as Long)) {
            budgetPaused = true
            remaining = ruleIds.subList(i, ruleIds.size()).collect { it }
            break
        }
        results << perRule(ruleIds[i])
    }
    List failed = []
    // A paused rule's refusal sent nothing, so it is not warned about as a lost run.
    List paused = []
    List inactive = []
    List unread = []
    results.eachWithIndex { r, i ->
        if (r?.success != true) failed << ruleIds[i]
        if (r?.paused == true) paused << ruleIds[i]
        if (r?.activated == false) inactive << ruleIds[i]
        if (r?.pausedUnread == true) unread << ruleIds[i]
    }
    def out = [
        success: failed.isEmpty() && !budgetPaused,
        // Partial means some rules were actioned and some were not; a pause after only failures actioned none.
        partial: failed.size() < results.size() && (budgetPaused || !failed.isEmpty()),
        ruleIds: ruleIds,
        rmAction: "${action} x${results.size()}".toString(),
        results: results
    ]
    if (failed) {
        out.failedRuleIds = failed
        def actionedCount = results.size() - failed.size()
        out.error = (actionedCount == 0)
            ? "${action} failed for EVERY rule ${budgetPaused ? 'reached' : 'in the batch'} (${failed.join(', ')}); per-rule detail in results[].".toString()
            : "${action} failed for rule(s) ${failed.join(', ')} -- the other ${actionedCount} rule(s) in the batch WERE actioned; per-rule detail in results[].".toString()
        out.note = runActions
            ? _rmRunFailedNote(failed, paused, inactive)
            : "Re-issue for the failed ids only. A repeat of a succeeded id is safe: the toggle no-ops rules already in the target state."
    }
    if (budgetPaused) {
        out.remainingRuleIds = remaining
        if (!out.error) out.error = "Response-budget checkpoint: rule(s) ${remaining.join(', ')} were not yet actioned."
        if (runActions) {
            // A failed run may have reached the hub, so only the un-reached rules are safe to send again.
            out.note = ("Budget checkpoint -- re-issue with ruleId=[${remaining.join(', ')}] to run the rules not yet reached; leave out the rules already run, or their actions run again." +
                (failed ? " ${_rmRunFailedNote(failed, paused, inactive)}" : "")).toString()
        } else {
            // Failed ids and un-reached ids are DIFFERENT sets -- the re-issue
            // guidance must carry both or a caller following it strands the failures.
            def reissueIds = (remaining + failed).unique()
            out.note = "Budget checkpoint -- re-issue with ruleId=[${reissueIds.join(', ')}] to finish${failed ? " (includes the ${failed.size()} failed id(s), not just the un-reached ones)" : ""}; already-actioned rules no-op safely.".toString()
        }
    }
    // A click sent without the paused check succeeded, so no other note would mention it.
    if (unread) out.note = ((out.note ? "${out.note} " : "") + "Rule(s) ${unread.join(', ')}: paused state could not be read; the click was sent; if paused, nothing ran -- check with hub_get_rule, or hub_get_visual_rule for a Visual Rule.").toString()
    return out
}

// A run whose answer was lost may still have run the rule, so a failed id is not simply re-sent; the refusal of a
// paused rule or an inactive Visual Rule sent nothing.
private String _rmRunFailedNote(List failed, List paused, List inactive) {
    List lost = failed - paused - inactive
    String note = paused ? "Rule(s) ${paused.join(', ')} were not run because they are paused; resume them with action:'resume' first. " : ""
    if (inactive) note += "Visual Rule(s) ${inactive.join(', ')} were not run because they are not active; save a valid document with hub_set_visual_rule first. "
    if (lost) note += "Rule(s) ${lost.join(', ')} failed: read each one's results[] note before running it again, because a run whose answer was lost may already have run the actions. "
    (note + "A repeat of a succeeded id runs that rule's actions again.").toString()
}

// A batch the target guard refused carries one row per rule, so a refusal in a later continuation slice
// still names each rule in the combined result instead of leaving only the earlier slices' rows.
private Map _rmRunGuardFailure(List<Integer> ruleIds, Map guard) {
    Map failure = guard.failure as Map
    // dispatched:false lets a continuation keep an earlier slice's row for a rule, whose click may have landed.
    if (ruleIds.size() == 1) return [ruleId: ruleIds[0], dispatched: false] + failure + [ruleIds: ruleIds]
    Map unreadable = guard.unreadable as Map
    def rows = ruleIds.collect { id ->
        unreadable.containsKey(id)
            ? [success: false, ruleId: id, dispatched: false, error: "The rule could not be looked up (${unreadable.get(id)}), so it was not run.".toString()]
            : [success: false, ruleId: id, dispatched: false, error: "Not run: another rule in the same call could not be looked up, so none of them was dispatched."]
    }
    [success: false, partial: false, ruleIds: ruleIds, results: rows, failedRuleIds: ruleIds, error: failure.error,
     note: "No rule in this lookup was run; each one's results[] row says why. Retry them once; if the lookup fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
}

// The runtime tools act only on rules: RMUtils and the page buttons both report success on an id that is
// no rule, or has no app at all. Every id is looked up before anything is dispatched. A missing or
// non-rule id throws; a lookup that fails (or an app whose type cannot be read) is logged and refused
// as a runtime failure, since its target was never confirmed. Visual Rules pass only with visualRules.
// Returns [types: id -> app type name, disabled: the ids of disabled apps] or [failure: result map].
private Map _rmRequireRuleTargets(List<Integer> ruleIds, String toolName, boolean visualRules = false) {
    Map<Integer, String> types = [:]
    List<Integer> missing = []
    Map<Integer, String> unreadable = [:]
    Map<Integer, String> notRules = [:]
    List<Integer> disabled = []
    ruleIds.each { id ->
        try {
            def app = getAppByAppId(id as Long)
            if (app == null) missing << id
            else {
                if (app.disabled == true) disabled << id
                def typeName = app.appType?.name?.toString()
                def namespace = app.appType?.namespace
                if (!typeName) unreadable.put(id, "its app type could not be read")
                else if (_rmIsRuleAppType(namespace, typeName) || (visualRules && _rmIsVisualRuleType(namespace, typeName))) types.put(id, typeName)
                else notRules.put(id, typeName)
            }
        } catch (Exception e) {
            unreadable.put(id, (e.message ?: e.toString()).toString())
        }
    }
    String accepts = visualRules ? "Rule Machine rules, Button Rules and Visual Rules" : "Rule Machine rules and Button Rules"
    String find = "; ${toolName} acts only on ${accepts}. Find rule ids with ${_rmRuleIdSources(visualRules)}. Nothing was dispatched."
    if (missing) throw new IllegalArgumentException("${_rmNoAppText(missing)}${find}")
    if (notRules) throw new IllegalArgumentException("${_rmNotRuleText(notRules)}${find}")
    if (unreadable) {
        unreadable.each { id, why -> mcpLog("warn", "rm-interop", "${toolName}: app ${id} could not be identified (${why}); nothing dispatched") }
        return [failure: _rmLookupFailure(unreadable), unreadable: unreadable]
    }
    return [types: types, disabled: disabled]
}

// Where the runtime tools' rule ids come from; Basic Rules are left out, since these tools refuse them.
private String _rmRuleIdSources(boolean visualRules) {
    "hub_list_rules (Rule Machine${visualRules ? ' and Visual Rules' : ''}) or hub_list_apps(nameFilter:'Button Rule') (Button Rules)"
}

// A rule-tool target whose lookup failed: nothing was run, since the target was never confirmed.
private Map _rmLookupFailure(Map reasonsById) {
    def detail = reasonsById.collect { id, why -> "app ${id}: ${why}" }.join('; ')
    return [success: false, error: "The target app could not be looked up (${detail}), so nothing was run.".toString(),
            note: "Nothing was changed. Retry once; if it fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
}

// Click the rule's Run Actions button (runAction on the main page), as the hub UI does: it runs the action list
// without the triggers or Required Expression, while IF blocks and conditional actions are still evaluated. The hub
// accepts the click on a paused rule but Rule Machine runs nothing, so a paused rule is reported, not clicked.
private Map _rmRunActionsButton(Integer ruleId) {
    // A paused flag that cannot be read does not block the run: a missed run is worse than a click a paused rule ignores.
    boolean paused = false
    String unread = null
    try { paused = _rmRuntimeFlag(ruleId, "paused") }
    catch (Exception e) {
        unread = e.message ?: e.toString()
        mcpLog("warn", "rm-interop", "hub_call_rule action=actions: rule ${ruleId}'s paused state could not be read (${unread}); clicking runAction anyway", ruleId.toString())
    }
    if (paused) {
        return [success: false, ruleId: ruleId, dispatched: false, paused: true, error: "hub_call_rule action=actions: rule ${ruleId} is paused, and Rule Machine does not run a paused rule's actions, so nothing was run.".toString(),
                note: "Resume it first with action:'resume', then run its actions. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
    }
    try {
        _rmClickAppButton(ruleId, "runAction")
    } catch (Exception e) {
        return [success: false, ruleId: ruleId, error: "hub_call_rule action=actions: runAction button click failed (${e.message})".toString(),
                note: "The click may have reached the hub and run the rule's actions before failing. Check the rule's effects and hub_get_logs before retrying, because a retry runs the actions again. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
    }
    Map done = [success: true, ruleId: ruleId, rmAction: "runAction button"]
    if (unread) { done.pausedUnread = true; done.note = "The rule's paused state could not be read (${unread}), so the click was sent; if the rule is paused, Rule Machine ran nothing. Check with hub_get_rule.".toString() }
    return done
}

private Map _rmToggleButton(Integer ruleId, String action, String flag, String button, boolean target, String clicked) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        boolean current
        try {
            current = _rmRuntimeFlag(ruleId, flag)
        } catch (Exception e) {
            // dispatched:false lets a continuation keep an earlier slice's row for this rule, whose click may have landed.
            return [success: false, ruleId: ruleId, dispatched: false, error: "hub_call_rule action=${action}: cannot read the rule's ${flag} state before the toggle (${e.message})".toString(),
                    note: "Nothing was clicked. Retry; hub_get_rule reads the rule's state."]
        }
        if (current == target) {
            return [success: true, ruleId: ruleId, rmAction: "noop",
                    note: "Rule was already ${target ? flag : 'not ' + flag} -- ${button} button not clicked.".toString()]
        }
        try {
            _rmClickAppButton(ruleId, button)
        } catch (Exception e) {
            return [success: false, ruleId: ruleId, error: "hub_call_rule action=${action}: ${button} button click failed (${e.message})".toString(),
                    note: "Re-issuing is safe: the rule's state is read first and a rule already ${target ? flag : 'not ' + flag} is left alone. Confirm with hub_get_rule or hub_list_rules. See hub_get_tool_guide(section='builtin_app_tools_rules').".toString()]
        }
        def out = [success: true, ruleId: ruleId, rmAction: clicked]
        // The click alone leaves the rule's "(Stopped)"/"(Paused)" name decoration stale until its page is next
        // rendered; render it once, as the hub UI does after the click, so hub_list_rules is current.
        String renderError = null
        // A hub_set_rule form session left open on the rule keeps its in-progress state in the rule, which a render
        // rewrites, so the page is left for that session to render.
        boolean formOpen = NATIVE_FORM_CONTEXTS.values().any { it?.appId?.toString() == ruleId.toString() && it.expires >= now() }
        if (!formOpen) try {
            // A page that renders with an error may not have refreshed the decoration either.
            def pageError = _rmFetchConfigJson(ruleId)?.configPage?.error
            if (pageError) renderError = "the page reported: ${pageError}".toString()
        } catch (Exception e) {
            renderError = e.message ?: e.toString()
        }
        // The hub accepts a click that changes nothing, and two toggles sent at once cancel out, so the flag is read again.
        def seen
        try { seen = _rmRuntimeFlag(ruleId, flag) }
        catch (Exception e) { seen = e.message ?: e.toString() }
        if (seen != target) {
            return [success: false, ruleId: ruleId, error: "hub_call_rule action=${action}: the ${button} click was accepted, but the rule's ${flag} state then read ${seen}, not ${target}".toString(),
                    note: "Another change to the rule may have run at the same time. Read it with hub_get_rule, then send the action again if it is still needed: a rule already in the target state is left alone. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
        }
        if (formOpen) out.note = "The rule's ${flag} state changed. Its page was not rendered because a hub_set_rule form session is open on it, so hub_list_rules may show the old status until that session finishes or the page next renders.".toString()
        if (renderError != null) out.note = "The rule's ${flag} state changed, but re-rendering its page failed (${renderError}), so hub_list_rules may show the old status until the rule's page next renders without an error; hub_get_app_config(appId: ${ruleId}) opens it. hub_get_rule reads the rule's own state.".toString()
        return out
    }.call(null)
}

// A Visual Rule's pause runs through its builder's endpoint, which sets the state it is given; the state is
// still read first so a rule already there is reported as such, like the Rule Machine toggles.
private Map _vrbTogglePaused(Integer ruleId, String action) {
    boolean target = (action == "pause")
    def compiled = _ruleCompiledState(ruleId)
    if (compiled?.ruleFormat != "vrb-graph" || compiled.paused == null) {
        def why = compiled?.readError ?: "its builder state did not name a paused flag"
        return [success: false, ruleId: ruleId, dispatched: false, error: "hub_call_rule action=${action}: cannot read the Visual Rule's paused state (${why})".toString(),
                note: "Nothing was changed. Retry; hub_get_visual_rule reads the rule."]
    }
    if (compiled.paused == target) {
        return [success: true, ruleId: ruleId, rmAction: "noop", note: "Visual Rule was already ${target ? 'paused' : 'not paused'} -- not changed."]
    }
    Map sent
    try {
        sent = _vrbSetPaused(ruleId, target)
    } catch (Exception e) {
        sent = [success: false, error: "pause endpoint failed: ${e.message}"]
    }
    if (sent.success == true) {
        // The rule's own state decides whether the pause landed, as for the Rule Machine toggles: the endpoint's
        // verdict alone does not show the state changed.
        def after = _ruleCompiledState(ruleId)
        String answered = sent.confirmed == true ? "reported success" : "gave no success verdict"
        if (after?.paused != target) {
            sent = [success: false, error: (after?.paused == null ? "the pause endpoint ${answered} and the rule's paused state could not be read, so the change could not be confirmed" : "the pause endpoint ${answered} and the rule then read paused=${after.paused}").toString()]
        }
    }
    if (sent.success != true) return [success: false, ruleId: ruleId, error: "hub_call_rule action=${action}: ${sent.error}".toString(),
        note: "Re-issuing is safe: the Visual Rule's state is read first and a rule already ${target ? 'paused' : 'not paused'} is left alone. Confirm with hub_get_rule or hub_list_rules. See hub_get_tool_guide(section='builtin_app_tools_rules').".toString()]
    return [success: true, ruleId: ruleId, rmAction: "ruleBuilderPause -> ${target}".toString()]
}

// Fetch statusJson for {@code appId} and return the raw value of
// {@code state.editAct}, or {@code null} if the entry is absent.
//
// <p>RM 5.1 sets {@code state.editAct} to the action index whenever an
// action edit is in flight. While set, {@code delAct} and move-arrow
// clicks are silently no-oped by RM's {@code appButtonHandler}. This
// helper is used as a pre-flight guard in {@code _rmDeleteAction} and
// {@code _rmMoveAction} so callers get a descriptive error immediately
// rather than retrying for 10s before hitting the generic timeout.
//
// <p>RM is BELIEVED to clear a genuinely in-flight {@code state.editAct}
// after ~60s, but this is UNVERIFIED for a stale marker: one artificially set
// via a raw stateAttribute click was observed live (fw 2.5.1.135) NOT to clear
// after 5+ minutes. Treat the timeout as best-effort, not guaranteed. The value
// is typically an Integer (the action index) but may be serialized as a
// String by some firmware versions -- returned as-is without coercion.
private Object _rmGetStateEditAct(Integer appId) {
    def status = _rmFetchStatusJson(appId)
    def entry = (status?.appState ?: []).find { it?.name?.toString() == "editAct" }
    return entry?.value
}

// Set a Rule Machine rule's private boolean (used by its conditions) via
// RMUtils.sendAction(setRuleBooleanTrue|setRuleBooleanFalse).
//
// Strict-coercion policy: accepts ONLY Boolean true/false or the canonical
// lowercase strings "true"/"false". Other truthy-looking values — 1, 0,
// "True", "TRUE", "yes", "no", "on", "off" — are rejected with
// IllegalArgumentException. Reason: silently coercing "yes" to true (or 1
// to true) risks the AI sending the wrong boolean when a rule's behaviour
// depends on the boolean (e.g. arming a security path). The ambiguity is
// worse than the friction of requiring explicit true/false.
def toolSetRmRuleBoolean(args) {
    if (args?.ruleId == null) throw new IllegalArgumentException("ruleId is required")
    if (args?.value == null) throw new IllegalArgumentException("value (boolean) is required")
    Boolean resolved = null
    if (args.value instanceof Boolean) {
        resolved = args.value
    } else if (args.value == "true") {
        resolved = true
    } else if (args.value == "false") {
        resolved = false
    } else {
        throw new IllegalArgumentException("value must be boolean true/false (or the string 'true'/'false'), got: ${args.value}")
    }
    def rmAction = resolved ? "setRuleBooleanTrue" : "setRuleBooleanFalse"
    List<Integer> ruleIds = _rmRuleIdListArg(args.ruleId)
    ruleIds.each { _requireUnprotectedAppMutation(it, "set rule private boolean") }
    Map guard = _rmRequireRuleTargets(ruleIds, "hub_set_rule_private_boolean")
    if (guard.failure) return guard.failure + [ruleIds: ruleIds]
    _rmRefuseDisabled(guard.disabled, 'private boolean change')
    Map sent = sendRmAction(ruleIds, rmAction, "hub_set_rule_private_boolean value=${resolved}")
    if (sent.success != true) return sent
    // RMUtils hands the action to Rule Machine, which can set the flag after the dispatch returns, so each rule's flag
    // is read until it shows the value, for up to two seconds. Checked in a closure, whose class carries its call sites:
    // the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map seen = [:]
        for (attempt in 0..<5) {
            if (attempt > 0) pauseExecution(500)
            ruleIds.findAll { seen.get(it) != resolved }.each { id ->
                try { seen.put(id, _appStatusFlag(_appStatusFlagsRead(id), 'private').value) }
                catch (Exception unread) { seen.put(id, "unreadable (${unread.message ?: unread.toString()})".toString()) }
            }
            if (ruleIds.every { seen.get(it) == resolved }) return sent
        }
        List off = ruleIds.findAll { seen.get(it) != resolved }
        sent + [success: false, unconfirmedRuleIds: off,
            error: "The ${rmAction} dispatch was accepted, but the private boolean of rule(s) ${off.join(', ')} then read ${off.collect { seen.get(it) }.join(', ')}, not ${resolved}.".toString(),
            note: "Read each rule with hub_get_rule (health.privateBoolean) before sending the value again; setting a value a rule already has changes nothing. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
    }.call(null)
}

private void _rmRefuseDisabled(List<Integer> disabled, String what) {
    if (!disabled) return
    boolean many = disabled.size() > 1
    throw new IllegalArgumentException("${many ? 'Rules' : 'Rule'} ${disabled.join(', ')} ${many ? 'are' : 'is'} disabled, and a disabled rule ignores every ${what}. Enable ${many ? 'them' : 'it'} first with hub_set_app_disabled(appId: <ruleId>, disabled: false). Nothing was dispatched.".toString())
}

// Shared sendAction wrapper. Returns a consistent success/error result map.
// The 4-arg form `sendAction([ids], action, appLabel, "5.0")` dispatches to Rule Machine's current
// handler. Background on the RM API shape: https://community.hubitat.com/t/rule-machine-api/7104
private Map sendRmAction(List<Integer> ruleIds, String rmAction, String logContext) {
    def appLabel = app?.label ?: "MCP Rule Server"
    try {
        hubitat.helper.RMUtils.sendAction(ruleIds, rmAction, appLabel, "5.0")
        mcpLog("info", "rm-interop", "${logContext}: sent ${rmAction} to rule(s) ${ruleIds.join(', ')}")
        def result = [success: true, ruleIds: ruleIds, rmAction: rmAction]
        if (ruleIds.size() == 1) result.ruleId = ruleIds[0]
        return result
    } catch (Throwable e) {
        // Throwable: an absent Rule Machine surfaces as NoClassDefFoundError. Never retried here --
        // a retry would double-fire an action the first call may already have dispatched.
        def m = e.message ?: e.toString()
        mcpLog("error", "rm-interop", "${logContext} failed for rule(s) ${ruleIds.join(', ')}: ${m}")
        return [success: false, ruleIds: ruleIds, error: "RMUtils.sendAction failed: ${m}", note: _rmSendActionErrorNote(ruleIds, m)]
    }
}

// Recovery note for a failed RMUtils.sendAction. The load limiter refuses an RMUtils dispatch before it
// runs, so a refusal changed nothing and is cleared by a reset of the app runtime statistics.
private String _rmSendActionErrorNote(List<Integer> ruleIds, String message) {
    if (_loadLimiterRefusedMessage(message)) {
        return "The hub's per-app load limiter refused the dispatch, so nothing was changed. Reset the hub's app runtime statistics (hub_delete_logs(mode='appRuntimeStats', confirm=true), or the server's automatic reset) and retry."
    }
    def base = "Verify the ruleId is valid (use hub_list_rules) and Rule Machine is installed."
    if (ruleIds.size() > 1) {
        // A LIST dispatch that threw may have actioned part of the set before failing.
        base = "${base} NOTE: this was a LIST dispatch (${ruleIds.join(', ')}) -- part of the set may already have been set; check each rule's privateBoolean with hub_get_rule before retrying."
    }
    return base
}

private Map _collectLiveApps() {
    def responseText
    try {
        responseText = hubInternalGet("/hub2/appsList")
    } catch (Exception e) {
        mcpLog("warn", "rm-interop", "_collectLiveApps: /hub2/appsList fetch failed (${e.message})")
        return null
    }
    if (!responseText) return null
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception e) {
        mcpLog("warn", "rm-interop", "_collectLiveApps: /hub2/appsList parse failed (${e.message})")
        return null
    }
    if (!(parsed instanceof Map) || !(parsed.apps instanceof List)) {
        mcpLog("warn", "rm-interop", "_collectLiveApps: /hub2/appsList is missing its apps list")
        return null
    }
    def apps = [:]
    boolean complete = true
    def walk
    walk = { node, Integer parentId ->
        // A leaf may carry "children": null; only a present non-List value is malformed.
        if (!(node instanceof Map) || (node.data != null && !(node.data instanceof Map))
                || (node.children != null && !(node.children instanceof List))) {
            complete = false
            return
        }
        def idVal = node.data?.id != null ? node.data.id : node.id
        if (idVal != null) {
            try {
                // Store the RAW disabled value (may be null when the key is absent) —
                // coercing to == true here would erase the "field missing" signal that
                // _rmAnnotateRuleStatus needs to classify the rule as per-entry unknown.
                if (!(idVal.toString() ==~ /[1-9][0-9]*/)) throw new IllegalArgumentException("Invalid app ID")
                apps.put(idVal as Integer, [name: node.data?.name, disabled: node.data?.disabled, type: node.data?.type, user: node.data?.user, parentId: parentId])
                parentId = idVal as Integer
            } catch (Exception ignored) { complete = false }
        } else if (node.data) {
            // An idless structural container is safe only when all its children can be read;
            // absent children are an empty container, not a malformed one.
            complete = false
        }
        (node?.children ?: []).each { walk(it, parentId) }
    }
    parsed.apps.each { walk(it, null) }
    if (!complete) mcpLog("warn", "rm-interop", "_collectLiveApps: /hub2/appsList contains malformed app nodes; absence cannot be established")
    return complete ? apps : null
}


private List _rmCollectTriggerIndices(Integer appId) {
    def status = _rmFetchStatusJson(appId)
    def out = []
    (status?.appSettings ?: []).each { s ->
        def n = s?.name?.toString()
        if (n) {
            def m = (n =~ /^tCapab(\d+)$/)
            if (m.matches()) out << (m[0][1] as Integer)
        }
    }
    return out
}

// Scan an RM rule's appSettings for tCapab<N> entries and return a Map of
// trigger index -> committed capability string, read from the SAME statusJson
// the index scan uses. tCapab is an enum picker, so its appSettings value is the
// plain capability string (unlike device pickers, whose value is null with the
// ids in deviceIdsForDeviceList). Lets a caller resolve both the live trigger set
// and a trigger's capability from ONE hub fetch; a tCapab entry with an absent
// value maps to null, which the family guard treats as unresolved -- fail safe.
private List _rmActionIndicesFromSettings(Map status) {
    def out = []
    def seen = [] as Set
    (status?.appSettings ?: []).each { s ->
        def n = s?.name?.toString()
        if (n) {
            def m = (n =~ /^act(?:Type|SubType)\.(\d+)$/)
            if (m.matches()) {
                def idx = (m[0][1] as Integer)
                if (seen.add(idx)) out << idx
            }
        }
    }
    return out
}

// Rows that hold an action or a structural keyword -- actType.<N> or actSubType.<N> with a value.
// Excludes rows whose actType/actSubType are both blank, which RM leaves behind after a delete or
// a cancel. This answers "what is on this rule at the settings level": a row the compiled
// actionList never listed still occupies its index, and ignoring it leaves a permanent orphan.
private List _rmLiveActionIndicesFromSettings(Map status) {
    def live = [:]
    (status?.appSettings ?: []).each { s ->
        def n = s?.name?.toString()
        if (!n) return
        def m = (n =~ /^act(?:Type|SubType)\.(\d+)$/)
        if (!m.matches()) return
        def idx = (m[0][1] as Integer)
        if (s?.value?.toString()?.trim()) live.put(idx, true)
    }
    return live.keySet().sort()
}

void _rmRejectDisabledAppEdit(Integer appId, String opName) {
    if (_rmIsAppDisabled(appId) != true) return
    throw new IllegalArgumentException("${opName} blocked: app ${appId} is DISABLED. Hubitat does not allow editing a disabled app -- its configuration page renders only \"App is disabled\", so there is no page to drive. To edit it: hub_set_app_disabled(appId=${appId}, disabled=false), make the change, then disable it again if you want it left parked. Nothing was changed.")
}

// Deletes one action row with RM's delAct button (stateAttribute delAct, name = the action index,
// verified against the live selectActions HTML). RM keeps the remaining indices, gaps included.
// Refuses before clicking when the index is not in the rule's settings, when a stuck state.editAct
// would make RM ignore the click, or when removing a structural row would add a block-balance issue
// (compared as a set diff, so a deletion that only repairs a broken rule is allowed). The click
// returns before the deletion propagates, and RM sometimes drops the first click, so the result is
// polled up to 5 times (1s, 1.5s, 2s, 3s apart) with one verified re-click after the third check.
// skipStructuralCheck: the caller has checked the balance of its whole set of removals (each half
// of an IF/END-IF pair alone would be refused).
Map _rmDeleteAction(Integer appId, Integer actionIdx, boolean skipStructuralCheck = false) {
    // One statusJson read serves all three pre-flight checks below.
    def status = _rmFetchStatusJson(appId)
    def settingsByName = (status?.appSettings ?: []).collectEntries { [(it?.name?.toString()): it] }
    // Existence check reads SETTINGS, not the compiled action list: a row that
    // was written but never baked exists only here, and refusing to delete it
    // would strand it. The status fetch above is reused.
    def beforeIndices = _rmActionIndicesFromSettings(status)
    if (!beforeIndices.contains(actionIdx)) {
        throw new IllegalArgumentException("removeAction.index ${actionIdx} not found in rule ${appId}. Existing indices: ${beforeIndices.sort().join(', ')}")
    }
    // Pre-flight: if state.editAct is set, RM will silently no-op the delAct
    // click. Detect and fail immediately with a descriptive error rather than
    // burning 10s of retries and surfacing a confusing timeout message.
    def editActEntry = (status?.appState ?: []).find { it?.name?.toString() == "editAct" }
    def stuckEditAct = editActEntry?.value
    if (stuckEditAct != null) {
        throw new IllegalStateException("removeAction(${actionIdx}) blocked: rule ${appId} has state.editAct=${stuckEditAct} set from a prior interrupted action edit. RM 5.1 silently no-ops delAct clicks until this clears. Recovery options: (a) wait ~60s and retry (RM's stale-state timeout -- UNVERIFIED for this marker: an artificially-set editAct observed live did NOT clear after 5+ minutes); (b) open the rule in the Hubitat UI and finish or cancel the open action editor. Verified live on fw 2.5.1.135: cancelBtn/cancelAct clicks, updateRule, and an in-place hub_restore_backup do NOT clear a stuck editAct (restore-in-place rewrites settings, not app state) -- if (a) and (b) fail, delete the rule, then hub_restore_backup(scope='source', backupKey='<a recent rm-rule snapshot for this rule>', confirm=true), which RECREATES it with fresh state.")
    }
    // Structural pre-flight: refuse if the deleted index is a block
    // opener/closer AND removing it would introduce a new imbalance not
    // present in the current rule. Set-diff (projected MINUS current)
    // rather than size-only — size comparison allows damage-shuffling on
    // already-broken rules (e.g. swapping "Repeat never closed" for
    // "END-IF closes a Repeat — mismatched" keeps the count flat). The
    // set diff still allows deletions that strictly improve a broken
    // rule, because every projected issue is also in current.
    // Keyed off actSubType ALONE: RM 5.1's UI persists no actType.<N> on
    // ELSE / ELSE-IF / END-IF / END-REP rows, so also requiring actType would let a
    // UI-built closer skip the refusal and silently unbalance the rule.
    def sType = settingsByName["actSubType.${actionIdx}".toString()]?.value?.toString()
    if (_rmActTypeForStructuralSubType(sType) != null && !skipStructuralCheck) {
        // Both sides walk the rule's OWN actions. A leftover settings row is not
        // part of the rule's structure, and the set-diff does not reliably cancel
        // it out: a stale closer can absorb the imbalance a real deletion creates,
        // so current and projected both come back clean and the refusal never fires.
        // One spelling for both structural refusals below.
        def humanKind = [
            "getIfThen": "IF",
            "getElseIf": "ELSE-IF",
            "getElse": "ELSE",
            "getEndIf": "END-IF",
            "getRepeat": "Repeat",
            "getWhile": "Repeat-While",
            "getUntil": "UNTIL",
            "getRepeatWhile": "Repeat-While",
            "getEndRepeat": "END-REP"
        ][sType] ?: sType
        def orderedIndices = _rmOrderedActionIndices(appId)
        if (orderedIndices == null) {
            // Without the compiled order the only guard left is the whole-settings scan, where a
            // leftover closer can mask the imbalance this deletion creates -- a structural row
            // could be deleted past a check that never saw the real block structure. Refuse, as
            // moveAction and modifyAction do; a non-structural row (above) is unaffected.
            throw new IllegalStateException("removeAction(${actionIdx}) blocked: action ${actionIdx} is a structural ${humanKind} row and the rule's compiled action order (ruleBuilderJson actionList) is unavailable, so the deletion's effect on block balance cannot be verified -- the settings scan can be masked by leftover rows. Retry once ruleBuilderJson answers (hub_get_rule lists the read failure under health.checkErrors). RM is not touched.")
        }
        def currentIssues = _rmStructuralIssuesFromSequence(
            _rmStructuralSequenceFromSettings(settingsByName, ([] as Set), orderedIndices))
        def projectedIssues = _rmStructuralIssuesFromSequence(
            _rmStructuralSequenceFromSettings(settingsByName, ([actionIdx] as Set), orderedIndices))
        def newIssues = projectedIssues - currentIssues
        if (newIssues) {
            throw new IllegalArgumentException("removeAction(${actionIdx}) blocked: action ${actionIdx} is a structural ${humanKind}; removing it would introduce a new structural-balance issue (${newIssues.first()}). Removing either half of a balanced pair alone is refused, so remove both together: one hub_set_rule(operation:'update') batch that deletes both rows (its balance is checked once, after the batch), or the Hubitat UI. RM is not touched.")
        }
    }
    _rmClickAppButton(appId, actionIdx.toString(), "delAct", "selectActions")
    // Verify the action actually disappeared. RM 5.1 silently no-ops the
    // delAct click if the button-handler dispatch races with another edit.
    // state.editAct was clear at pre-flight, so the loop below absorbs the
    // two failure modes a clean 200 on the click can hide:
    //   (a) propagation lag -- the click committed but appSettings updates
    //       asynchronously (observed at several seconds in live repros);
    //   (b) a silently DROPPED first click -- RM 5.1 occasionally no-ops the
    //       first delAct entirely (live-measured 2/2 on a quiet hub,
    //       2026-06-12), so nothing ever propagates.
    // The old loop (1s/3s/6s backoff) treated both the same: it burned the
    // whole ~10s budget, pushed the op past the ~10s cloud-relay ceiling
    // (10.4s direct-timed on a QUIET hub, so every cloud caller got a 504),
    // and then threw -- while its own error text prescribed the verified
    // re-click performed below. Now: short early polls absorb (a); if the
    // index is STILL present at ~2.5s, that is the dropped-click signature
    // (b) -- re-click ONCE (the immediately-preceding presence check is the
    // verified-non-commit evidence that makes the second click duplicate-
    // safe) and keep polling. Success lands ~4-7s even on a dropped first
    // click, back under the relay ceiling.
    def afterIndices = null
    def reclicked = false
    def retryDelaysMs = [1000, 1500, 2000, 3000]
    for (int attempt = 0; attempt < 5; attempt++) {
        if (attempt > 0) pauseExecution(retryDelaysMs[attempt - 1] as Integer)
        // Settings, like beforeIndices above: polling the compiled list instead would report
        // success the instant a row that was never in it is asked about -- a leftover row would
        // read as "already deleted" before the click landed. But the LIVE view (a row whose
        // actType/actSubType still carries a VALUE), because RM's UI leaves the emptied keys
        // behind on some firmware: keyed on presence alone a landed delete reads as still-present,
        // and this loop re-clicks a deleted row and then reports a failure that did not happen.
        afterIndices = _rmLiveActionIndicesFromSettings(_rmFetchStatusJson(appId))
        if (!afterIndices.contains(actionIdx)) {
            def out = [success: true, removedIndex: actionIdx, beforeIndices: beforeIndices.sort(), afterIndices: afterIndices.sort()]
            if (reclicked) out.reclicked = true
            return out
        }
        if (!reclicked && attempt == 2) {
            reclicked = true
            _rmClickAppButton(appId, actionIdx.toString(), "delAct", "selectActions")
        }
    }
    throw new IllegalStateException("removeAction(${actionIdx}): after the delAct click, one verified re-click, and ~8s of polling, action ${actionIdx} is still present in rule ${appId} (before: ${beforeIndices.sort().join(', ')}; after: ${afterIndices.sort().join(', ')}). state.editAct was clear at pre-flight and the re-click also failed to land. Recovery (verify-first, do NOT blind-retry): call hub_get_app_config(appId=${appId}) and check action ${actionIdx}. If still present -> safe to call removeAction(index:${actionIdx}) again. If gone -> a click committed late (rare extreme lag); the removal already succeeded, do not retry. Indices shift on deletion, so retrying without this check can delete the wrong action.")
}

// Deletes one trigger row with RM's deleteCon button (stateAttribute deleteCon -- truncated, not
// deleteCond -- name = the trigger index, verified live). RM keeps the remaining indices, gaps
// included. Like _rmDeleteAction, the result is polled up to 5 times (1s, 1.5s, 2s, 3s apart) with
// one verified re-fire of the click sequence after the third check.
Map _rmRemoveTrigger(Integer appId, Integer triggerIdx) {
    def beforeIndices = _rmCollectTriggerIndices(appId)
    if (!beforeIndices.contains(triggerIdx)) {
        throw new IllegalArgumentException("removeTrigger.index ${triggerIdx} not found in rule ${appId}. Existing indices: ${beforeIndices.sort().join(', ')}. RM is not touched.")
    }
    // The trigger-row Delete button on selectTriggers requires a TWO-POST
    // sequence to actually delete (verified live via Chrome XHR
    // capture against rule 290 + direct curl reproduction):
    //
    //   POST 1 — /installedapp/btn — minimal body: id, name=<idx>,
    //            stateAttribute=deleteCon, settings[<idx>]=clicked,
    //            <idx>.type=button. NO formAction/version/currentPage.
    //            This registers the deletion intent. Returns 200
    //            {"status":"success"} on its own but does NOT commit.
    //
    //   POST 2 — /installedapp/update/json — page-save with form context:
    //            formAction=update, id, version, currentPage=selectTriggers,
    //            pageBreadcrumbs=["mainPage"]. Triggers the button-handler
    //            chain that processes the registered deletion intent.
    //
    // Including the form-context fields in POST 1 (the path
    // _rmClickAppButton takes when pageName is provided) makes RM treat
    // the click as a settings-save; the deletion intent gets dropped.
    def fireDeleteSequence = {
        _rmClickAppButton(appId, triggerIdx.toString(), "deleteCon")
        // POST 2: page-save commit. Pull version from the just-fetched config
        // (cheap; we already have it locally if we want to reuse, but a fresh
        // fetch keeps the helper self-contained).
        def cfgForVersion = null
        try { cfgForVersion = _rmFetchConfigJson(appId, "selectTriggers") } catch (Exception verExc) {
            mcpLog("warn", "rm-native", "_rmRemoveTrigger: version fetch for app ${appId} failed (${verExc.message}) -- POSTing commit without version field; hub may reject with a version-conflict error on concurrent edits")
        }
        def commitBody = [
            id: appId.toString(),
            formAction: "update",
            currentPage: "selectTriggers",
            pageBreadcrumbs: _rmPageBreadcrumbs(appId, "selectTriggers", '["mainPage"]')
        ]
        if (cfgForVersion?.app?.version != null) commitBody.version = cfgForVersion.app.version.toString()
        try { hubInternalPostForm("/installedapp/update/json", commitBody) } catch (Exception postExc) {
            mcpLog("warn", "rm-native", "_rmRemoveTrigger: page-save commit failed for app ${appId} trigger ${triggerIdx} (${postExc.message}) -- the deletion may not have committed; the verify retry loop below will catch it.")
        }
    }
    fireDeleteSequence()
    // Verify the trigger actually disappeared -- same two failure modes and same
    // verified re-click recovery as _rmDeleteAction's delAct (see the comment
    // there): short early polls absorb async propagation lag; an index still
    // present at ~2.5s is the silently-DROPPED-first-click signature, so the
    // full click+commit sequence re-fires ONCE (the immediately-preceding
    // presence check is the verified-non-commit evidence that makes it
    // duplicate-safe), keeping the op under the ~10s cloud-relay ceiling.
    def afterIndices = null
    def reclicked = false
    def retryDelaysMs = [1000, 1500, 2000, 3000]
    for (int attempt = 0; attempt < 5; attempt++) {
        if (attempt > 0) pauseExecution(retryDelaysMs[attempt - 1] as Integer)
        afterIndices = _rmCollectTriggerIndices(appId)
        if (!afterIndices.contains(triggerIdx)) {
            def out = [success: true, removedIndex: triggerIdx, beforeIndices: beforeIndices.sort(), afterIndices: afterIndices.sort()]
            if (reclicked) out.reclicked = true
            return out
        }
        if (!reclicked && attempt == 2) {
            reclicked = true
            fireDeleteSequence()
        }
    }
    throw new IllegalStateException("removeTrigger(${triggerIdx}): after the delete click, one verified re-click, and ~8s of polling, trigger ${triggerIdx} is still present in rule ${appId} (before: ${beforeIndices.sort().join(', ')}; after: ${afterIndices.sort().join(', ')}). Recovery (verify-first, do NOT blind-retry): call hub_get_app_config(appId=${appId}) and check trigger ${triggerIdx}. If still present -> safe to call removeTrigger(index:${triggerIdx}) again. If gone -> a click committed late (rare); the removal already succeeded, do not retry. If a retry also fails, hub_restore_backup to the pre-operation snapshot. Indices shift on deletion, so retrying without this check can delete the wrong trigger.")
}

Map _rmMoveAction(Integer appId, Integer actionIdx, String direction) {
    def stateAttr = direction == "up" ? "arrowUp" : (direction == "down" ? "arrowDn" : null)
    if (!stateAttr) throw new IllegalArgumentException("moveAction direction must be 'up' or 'down'")
    // Capture pre-move ORDERING from ruleBuilderJson's actionList (RM's own
    // display-ordered array). appSettings key order is arbitrary -- neither
    // display nor lexical -- so it can never serve this check. The ordered list lets us verify the action's
    // POSITION moved, not just that the index set is unchanged -- a mid-list
    // silent no-op leaves both before- and after-sets identical AND positions
    // identical, but a real move shifts position by exactly one slot.
    def beforeOrderRaw = _rmOrderedActionIndices(appId)
    if (beforeOrderRaw == null) {
        // The settings scan is not display order; a position computed from it can misclassify a
        // boundary move or verify the wrong shift, and the rule reorders silently. Refuse pre-write.
        throw new IllegalStateException("moveAction(${actionIdx}) refused: the compiled action order (ruleBuilderJson actionList) is unavailable for rule ${appId}, and positions computed from the settings scan are not display order -- a move verified against them could silently reorder the rule. Retry once ruleBuilderJson reads, or rebuild with removeAction + addAction. RM is not touched.")
    }
    if (!beforeOrderRaw.contains(actionIdx)) {
        throw new IllegalArgumentException("moveAction.index ${actionIdx} not found in rule ${appId}. Existing indices: ${beforeOrderRaw.sort().join(', ')}")
    }
    // Pre-flight: if state.editAct is set, RM will silently no-op the move-arrow
    // click. Detect and fail immediately with a descriptive error rather than
    // burning a slow position-shift check and surfacing a confusing failure.
    // Placed after the index-existence check (mirrors _rmDeleteAction ordering):
    // an invalid index gets the more actionable IllegalArgumentException first.
    def stuckEditAct = _rmGetStateEditAct(appId)
    if (stuckEditAct != null) {
        throw new IllegalStateException("moveAction(${actionIdx}, ${direction}) blocked: rule ${appId} has state.editAct=${stuckEditAct} set from a prior interrupted action edit. RM 5.1 silently no-ops move-arrow clicks until this clears. Recovery options: (a) wait ~60s and retry (RM's stale-state timeout -- UNVERIFIED for this marker: an artificially-set editAct observed live did NOT clear after 5+ minutes); (b) open the rule in the Hubitat UI and finish or cancel the open action editor. Verified live on fw 2.5.1.135: cancelBtn/cancelAct clicks, updateRule, and an in-place hub_restore_backup do NOT clear a stuck editAct (restore-in-place rewrites settings, not app state) -- if (a) and (b) fail, delete the rule, then hub_restore_backup(scope='source', backupKey='<a recent rm-rule snapshot for this rule>', confirm=true), which RECREATES it with fresh state.")
    }
    def beforePosition = beforeOrderRaw.indexOf(actionIdx)
    def isBoundary = (direction == "up" && beforePosition == 0) ||
                     (direction == "down" && beforePosition == beforeOrderRaw.size() - 1)
    _rmClickAppButton(appId, actionIdx.toString(), stateAttr, "selectActions")
    // The compiled order ONLY: the settings fallback is arbitrary key order, and a position taken
    // from it compared against a compiled-order position can coincidentally show the expected
    // one-slot shift and report a move that never happened. Unreadable is UNCONFIRMED, and is kept
    // distinct from a genuinely empty list -- collapsing the two reported a boundary no-op as a
    // confirmed success carrying indicesAfter:[] and afterPosition:-1, i.e. "the rule has no
    // actions", for a click nobody could verify.
    def afterOrderFetched = _rmOrderedActionIndices(appId)
    def afterOrderRaw = afterOrderFetched ?: []
    def afterPosition = afterOrderRaw.indexOf(actionIdx)
    if (afterOrderFetched == null) {
        return [
            success: false,
            asyncCommitLikely: true,
            partial: true,
            index: actionIdx,
            direction: direction,
            beforePosition: beforePosition,
            indicesAfter: null,
            verifyHint: "moveAction(${actionIdx}, ${direction}) could not confirm the position shifted: the click was sent but the compiled action order (ruleBuilderJson actionList) could not be re-read afterwards. VERIFY before retrying -- read the order with hub_get_app_config(appId=${appId}); a blind retry double-shifts the action."
        ]
    }
    def cfg = null
    try { cfg = _rmFetchConfigJson(appId, "selectActions") }
    catch (Exception verifyExc) {
        mcpLog("warn", "rm-native", "moveAction: post-click selectActions fetch failed for app ${appId} (${verifyExc.message}) -- render-error check skipped, action ordering may have left the page in an inconsistent state")
    }
    def renderError = cfg?.configPage?.error
    if (renderError) {
        throw new IllegalStateException("moveAction(${actionIdx}, ${direction}): click returned 200 but selectActions render now errors: ${renderError}")
    }
    // Verify position actually shifted, except at boundaries (RM correctly
    // no-ops a move-up at position 0 or move-down at the last slot).
    if (!isBoundary) {
        def expectedShift = direction == "up" ? -1 : 1
        def actualShift = afterPosition - beforePosition
        // The move-arrow click can commit slightly AFTER the immediate re-read
        // (observed live on a slow hub: the position flips a couple seconds
        // post-click, so the first check still sees the pre-move order). Re-read it
        // for a short while to catch a fast-late commit, kept well under the cloud
        // relay's ~10s window so the call itself does not 504. If it STILL has not
        // shifted, return a SOFT
        // asyncCommitLikely result rather than a hard throw: a late commit reported as a hard failure is
        // a false-negative that tempts a caller into a second move that
        // double-shifts the action.
        if (actualShift != expectedShift) {
            // If a re-check read throws (transient relay flake), treat the move as
            // unconfirmed -- fall through to the soft asyncCommitLikely return
            // rather than hard-throwing out of the function.
            try {
                _awaitHubState(8) {
                    afterOrderRaw = _rmOrderedActionIndices(appId) ?: []
                    afterPosition = afterOrderRaw.indexOf(actionIdx)
                    actualShift = afterPosition - beforePosition
                    actualShift == expectedShift
                }
            } catch (Exception recheckExc) {
                mcpLog("warn", "rm-native", "moveAction: position re-check fetch failed for app ${appId} (${recheckExc.message}) -- treating as unconfirmed (soft asyncCommitLikely return)")
            }
        }
        if (actualShift != expectedShift) {
            return [
                success: false,
                asyncCommitLikely: true,
                partial: true,
                index: actionIdx,
                direction: direction,
                beforePosition: beforePosition,
                afterPosition: afterPosition,
                indicesAfter: afterOrderRaw.sort(),
                verifyHint: "moveAction(${actionIdx}, ${direction}) could not confirm the position shifted within the verify window -- the move-arrow click may have committed late, or it may have dropped. VERIFY before retrying: call hub_get_app_config(appId=${appId}) and inspect the action order. If it already changed, the move committed (do NOT retry). If unchanged, the click dropped (safe to retry). Do not blind-retry: a second move on an already-moved action shifts it the other way."
            ]
        }
    }
    return [success: true, index: actionIdx, direction: direction, beforePosition: beforePosition, afterPosition: afterPosition, indicesAfter: afterOrderRaw.sort()]
}

// Navigate to a page by firing the form-submit equivalent of the live
// UI's page transition. Hubitat's UI links (e.g. "Select Actions to Run"
// on mainPage, or the implicit return-to-parent after a sub-page wizard
// commits) submit the current page form WITH a special
// `_action_href_name|<targetPage>|<idx>` marker that tells the server
// to navigate. Verified live in Chrome network capture (2026-04-25).
// Leaving doActPage for selectActions after actionDone is what bakes the
// in-flight action into actions[] and advances state.actNdx.
//
// The body is intentionally minimal — the server only needs the
// navigation marker to perform the transition. We don't need to mirror
// every hidden button input on the source page.
private Map _rmNavigateToPage(Integer appId, String fromPage, String targetPage, Integer hrefIndex = 0, String hrefName = "name", Map hrefParams = null, Map cache = null) {
    // For plain page navigation use hrefName="name" + hrefIndex=0. The
    // server treats the marker `_action_href_name|<page>|0` as a generic
    // navigation request.
    //
    // For sub-page hrefs that carry params (e.g. periodic schedule has
    // params={n: 1}), the LIVE UI sends a TWO-PART marker:
    //
    //   _action_href_<linkName>|<page>|<formIndex>=clicked
    //   params_for_action_href_<linkName>|<page>|<formIndex>=<json-of-params>
    //
    // The hub reads `params_for_action_href_*` to set state.<paramKey>
    // before rendering the target page. Without it, the target page
    // renders with `Cannot get property '<paramKey>' on null object`.
    // Verified live by capturing the periodic1 button's
    // XHR body via Chrome devtools (body field count = 20, including
    // params_for_action_href_periodic1|periodic|4 = {"n":1}).
    //
    // Returns the parsed nav response. The response body is the schema
    // of the target page rendered with the param state in scope — the
    // ONLY place that schema lives, since a follow-up GET on the target
    // page won't carry the state. Callers that need the target schema
    // should consume the returned configPage rather than re-fetch.
    // hrefName "__next__" submits the page's own Next button (dynamicPage nextPage), the way the
    // classic UI does: _action_next plus the nextPage hidden field instead of an href marker.
    boolean asNext = (hrefName == "__next__")
    def actionMarker = asNext ? "_action_next" : "_action_href_${hrefName}|${targetPage}|${hrefIndex}".toString()
    def body = [
        id: appId.toString(),
        formAction: "update",
        currentPage: fromPage,
        pageBreadcrumbs: _rmPageBreadcrumbs(appId, fromPage, '["mainPage"]'),
        (actionMarker): asNext ? "Next" : ""
    ]
    if (asNext) body.nextPage = targetPage
    if (hrefParams != null && !hrefParams.isEmpty()) {
        def paramsMarker = "params_for_action_href_${hrefName}|${targetPage}|${hrefIndex}".toString()
        body.put(paramsMarker, groovy.json.JsonOutput.toJson(hrefParams))
    }
    def fromCfg = null
    try {
        fromCfg = _rmFetchConfigJson(appId, fromPage, cache)
        def v = fromCfg?.app?.version
        if (v != null) body.version = v.toString()
    } catch (Exception versionExc) {
        mcpLog("debug", "rm-native", "_rmNavigateToPage: version fetch on ${fromPage} failed for app ${appId} (${versionExc.message}) -- sending POST without version")
    }
    try {
        def resp = hubInternalPostForm("/installedapp/update/json", body)
        // This nav POST re-renders the target page + bumps app.version -> drop cached pages for
        // this app. We do NOT store the returned render: the caller consumes navResp.configPage
        // directly, and it carries state.<paramKey> context a later plain GET would not.
        _rmCacheInvalidate(cache, appId)
        if (resp?.data) {
            try {
                return new groovy.json.JsonSlurper().parseText(resp.data) as Map
            } catch (Exception parseExc) {
                mcpLog("debug", "rm-native", "_rmNavigateToPage: ${fromPage}→${targetPage} response wasn't JSON (${parseExc.message}) -- caller will plain-fetch the schema")
            }
        }
    } catch (Exception postExc) {
        mcpLog("warn", "rm-native", "_rmNavigateToPage: ${fromPage}→${targetPage} POST failed for app ${appId}: ${postExc.message} -- downstream 'X not in schema' errors likely point at this")
    }
    return null
}


// Submit a sub-page back to its parent via _action_previous=Done, carrying
// ALL the page's current setting values + sidecar fields. The form-encoded
// Done is what bakes the trigger/action description into the parent's row;
// forward-nav markers (_action_href_*) reach the parent visually but leave
// the row unrendered ("?").
//
// Live-captured 2026-04-25 from Hubitat's Periodic Schedule "Done" XHR
// (firmware 2.5.0.123): the body carries settings[X] values for every
// input on the page + per-type sidecars (X.type, X.multiple,
// checkbox[X]=on for bools, hours/minutes/amPm[X] for times) +
// paramsForPage:{n:1} + pageBreadcrumbs:[mainPage,parent].
// The caller passes the current page, its parent page and the href params
// (so paramsForPage routes correctly).
private void _rmSubmitSubPageDone(Integer appId, String page, String parentPage, String hrefName, Map hrefParams, Map cache = null, Map renderedCfg = null) {
    // Sub-pages with route params (periodic.n, etc.) lose state.<paramKey>
    // on a plain GET — `_rmFetchConfigJson(appId, page)` returns the page
    // rendered with state=null, which means the schema is empty/wrong and
    // the version field is unreadable. Round-trip via _rmNavigateToPage to
    // get a fresh response that has the param state in scope, unless the
    // caller already holds that render (renderedCfg, with its app version).
    def cfg = renderedCfg
    if (!(cfg?.configPage instanceof Map) || cfg?.app?.version == null) {
        def hrefIndex = hrefParams?.n != null ? (hrefParams.n as Integer) : 0
        def navResp = _rmNavigateToPage(appId, parentPage ?: page, page, hrefIndex, hrefName ?: "name", hrefParams, cache)
        cfg = navResp ? [configPage: navResp.configPage, app: navResp.app] : _rmFetchConfigJson(appId, page, cache)
    }
    def schema = _rmCollectInputSchema(cfg?.configPage)
    def status = _rmFetchStatusJson(appId)
    def liveSettings = _rmLiveSettingsFromStatus(status)
    def settingsMap = [:]
    schema.each { name, meta ->
        def v = _uiValueOrDefault(liveSettings.get(name), meta)
        if (v == null) v = ""
        settingsMap.put(name, v)
    }
    // The UI refuses this Done until the page passes its own checks; so does the tool.
    _requireUiNavigationValid(appId, "Done on page '${page}'".toString(), schema, settingsMap)
    def body = _rmBuildSettingsBody(appId, settingsMap, schema)
    body.formAction = "update"
    body.currentPage = page
    body._action_previous = "Done"
    if (hrefParams != null && !hrefParams.isEmpty()) {
        body.paramsForPage = groovy.json.JsonOutput.toJson(hrefParams)
    }
    body.pageBreadcrumbs = _rmPageBreadcrumbs(appId, page, parentPage ?
        groovy.json.JsonOutput.toJson(["mainPage", parentPage]) :
        '["mainPage"]')
    // Per-type sidecars the form-encoded UI emits. _rmBuildSettingsBody
    // already handles settings[X], X.type, and X.multiple (only when
    // multi=true). For Done we also need:
    //   - X.multiple=false for non-multi fields
    //   - bool: checkbox[X] = "on" (HTML checkbox marker, always sent)
    //   - time: hours[X], minutes[X], amPm[X] (empty defaults; the time
    //     value rides in settings[X] as "HH:mm")
    schema.each { name, meta ->
        def t = meta?.type?.toString()
        if (meta?.multiple != true) {
            body["${name}.multiple".toString()] = "false"
        }
        if (t == "bool") {
            body["checkbox[${name}]".toString()] = "on"
        } else if (t == "time") {
            body["hours[${name}]".toString()] = ""
            body["minutes[${name}]".toString()] = ""
            body["amPm[${name}]".toString()] = "AM"
        }
    }
    if (cfg?.app?.version != null) body.version = cfg.app.version.toString()
    // A Done-POST failure propagates (hubInternalPostForm throws on a real failure): whether a failed
    // Done fails the operation depends on that operation.
    hubInternalPostForm("/installedapp/update/json", body)
    // The Done POST commits the sub-page + bumps app.version -> drop cached pages for this app.
    _rmCacheInvalidate(cache, appId)
}

// Renders the app's root page and posts that page's Done, as the browser's Done at its bottom does:
// the final commit-and-exit step the UI fires after every edit session. Without it in-flight state
// markers stay and subscriptions/scheduledJobs may not re-init. The body carries _action_update=Done,
// every input of the page with its type and multiple sidecars (plus checkbox/hours/minutes/amPm
// markers), and the appTypeId/appTypeName/_cancellable trio the classic Done form always submits: the
// hub's update handler 500s without it on standalone classic apps (Button Controller-5.1, fw 2.5.0.143).
// Best-effort, since earlier writes usually committed the data already. Returns [done: true], or
// [done: false, reason: <why>] so callers can surface the miss, with uiBlocked: true when the page
// would refuse that Done in the UI.
Map _rmSubmitMainPageDone(Integer appId) {
    // The commit page is the app's own root page (mainPage for most built-in apps, selectActions for
    // Button Rule-5.1, whatever a user app declares first), so the root render names it; one render.
    def cfg
    try { cfg = _rmFetchConfigJson(appId) }
    catch (Exception rootExc) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: root page fetch failed for app ${appId} (${rootExc.message}) -- skipping Done click; lingering state markers (state.editAct/state.editCond) may corrupt subsequent edits")
        return [done: false, reason: "root page fetch failed: ${rootExc.message}".toString()]
    }
    String commitPage = cfg?.configPage?.name?.toString()
    if (!commitPage) return [done: false, reason: "the app's root page carries no name"]
    def schema = _rmCollectInputSchema(cfg?.configPage)
    def status
    try { status = _rmFetchStatusJson(appId) }
    catch (Exception statusExc) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: statusJson fetch failed for app ${appId} (${statusExc.message}) -- skipping Done click rather than re-submitting the page blind")
        return [done: false, reason: "statusJson fetch failed: ${statusExc.message}".toString()]
    }
    // Anomalous-shape guard: if statusJson parses but carries no appSettings
    // LIST, rebuilding the form would submit EVERY input as "" -- the
    // all-fields variant of the capability wipe _rmLiveSettingsFromStatus
    // exists to prevent. Skip the Done instead. (A legitimately EMPTY list
    // on a fresh shell still proceeds -- there is nothing to wipe.)
    if (!(status?.appSettings instanceof List)) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: statusJson for app ${appId} has no appSettings list -- skipping Done click rather than blanking ${schema.size()} inputs")
        return [done: false, reason: "statusJson carried no appSettings list"]
    }
    def liveSettings = _rmLiveSettingsFromStatus(status)
    def settingsMap = [:]
    schema.each { name, meta ->
        def v = _uiValueOrDefault(liveSettings.get(name), meta)
        if (v == null) v = ""
        settingsMap.put(name, v)
    }
    try {
        _requireUiNavigationValid(appId, "Done on page '${commitPage}'".toString(), schema, settingsMap)
    } catch (IllegalStateException uiBlocked) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: ${uiBlocked.message}")
        return [done: false, reason: uiBlocked.message, uiBlocked: true]
    }
    def body = _rmBuildSettingsBody(appId, settingsMap, schema)
    body.formAction = "update"
    body.currentPage = commitPage
    body._action_update = "Done"
    body.pageBreadcrumbs = _rmPageBreadcrumbs(appId, commitPage, "[]")
    schema.each { name, meta ->
        def t = meta?.type?.toString()
        if (meta?.multiple != true) {
            body["${name}.multiple".toString()] = "false"
        }
        if (t == "bool") {
            body["checkbox[${name}]".toString()] = "on"
        } else if (t == "time") {
            body["hours[${name}]".toString()] = ""
            body["minutes[${name}]".toString()] = ""
            body["amPm[${name}]".toString()] = "AM"
        }
    }
    if (cfg?.app?.version != null) body.version = cfg.app.version.toString()
    // The classic Done form always submits these; without them the hub's
    // update handler 500s on standalone classic apps (verified live on
    // Button Controller-5.1 -- the 500 was previously swallowed here).
    body.appTypeId = ""
    body.appTypeName = ""
    body._cancellable = "false"
    def resp
    try { resp = hubInternalPostForm("/installedapp/update/json", body) } catch (Exception e) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: final Done POST for app ${appId} failed (${e.message}) -- state.editAct / state.editCond markers from in-flight edits may not have been cleared; next edit session should verify via hub_get_app_config")
        return [done: false, reason: "Done POST failed: ${e.message}".toString()]
    }
    if (resp?.status != null && resp.status >= 400) {
        mcpLog("warn", "rm-native", "_rmSubmitMainPageDone: Done POST for app ${appId} returned status ${resp.status}")
        return [done: false, reason: "Done POST returned status ${resp.status}".toString()]
    }
    // The hub answers an accepted Done with a top-level location; a page in the reply means it rendered the page again.
    def reply = resp?.data
    if (!(reply instanceof Map)) {
        try { reply = reply ? new groovy.json.JsonSlurper().parseText(reply.toString()) : null } catch (Exception ignored) { reply = null }
    }
    if (reply instanceof Map && reply.location != null) return [done: true]
    return [done: false, reason: (reply instanceof Map && reply.containsKey('configPage') ? "the hub rendered page '${commitPage}' again instead of accepting its Done" :
        "the hub's reply to the Done named no location").toString()]
}

private Map _rmWriteSubPageField(Integer appId, String page, String parentPage, String hrefName, Integer hrefIndex, Map hrefParams, String key, Object value, Map cache = null) {
    // For pages with meaningful state.<paramKey> (e.g. periodic schedule's
    // state.n), schema requires the navigate response to set state in scope.
    // For pages with placeholder hrefParams (STPage uses [unUsed: null]),
    // re-firing the action_href on each write RESETS RM's in-flight wizard
    // accumulator (cond-builder, etc.) and breaks multi-step flows that
    // use sub-expressions. Detect "no real params" via all-null values
    // and use a plain GET in that case.
    def hasRealParams = (hrefParams != null) && hrefParams.values().any { it != null }
    def cfg
    if (hasRealParams) {
        def navResp = _rmNavigateToPage(appId, parentPage ?: page, page, hrefIndex, hrefName, hrefParams, cache)
        cfg = navResp ? [configPage: navResp.configPage, app: navResp.app] : _rmFetchConfigJson(appId, page, cache)
    } else {
        cfg = _rmFetchConfigJson(appId, page, cache)
    }
    def schema = _rmCollectInputSchema(cfg?.configPage)
    def beforeKeys = (schema?.keySet() ?: []) as Set
    def beforeValueStr = schema?."${key}"?.value?.toString()
    def beforeRenderHash = _rmSanitizeRenderForHash(cfg?.configPage?.sections).hashCode()
    def body = _rmBuildSettingsBody(appId, [(key): value], schema)
    // `cond` and `oper` are the condition-builder's enum pickers, and their type is known a priori.
    // The request-scoped page cache consumes each write's inline echo, but a submitOnChange echo for
    // these pickers lags one render behind -- a gap-operator (and the close-sub-expression operator)
    // echoes a page that omits the very field the NEXT write needs. If the next write reads that
    // cached schema, _rmBuildSettingsBody finds no `cond`/`oper` entry and DROPS the `<key>.type`
    // sidecar, which RM silently no-ops -- the multi-condition / sub-expression RE failure
    // ("rCapab_<N> not in STPage schema after cond=a"). Emit the picker's enum type explicitly so the
    // write lands against the hub's real (settled) page regardless of the cached schema -- no
    // invalidation, no extra re-fetch (keeps the round-trip win). Live-root-caused 2026-06-21 via the
    // native RM wizard + claude-in-chrome.
    if (key == "cond" || key == "oper") {
        body["${key}.type".toString()] = "enum"
        body["${key}.multiple".toString()] = "false"
    }
    body.formAction = "update"
    body.currentPage = page
    // Live-UI capture (Chrome 2026-04-26, rule 1380 STPage cond=b probe):
    // when writing a setting on a sub-page that's already navigated to,
    // pageBreadcrumbs is `[]` (empty) and the body carries NO action_href
    // markers — those are exclusively for the navigation POST. Including
    // `_action_href_*` in the write re-fires the navigation handler, which
    // resets in-flight wizard state (state.<paramKey>, condition-builder
    // accumulators) and corrupts subsequent renders. Periodic schedule writes keep state.n
    // alive via paramsForPage on the Done back-nav (see _rmSubmitSubPageDone),
    // not via re-firing the action_href on every write.
    body.pageBreadcrumbs = _rmPageBreadcrumbs(appId, page, '[]')
    if (cfg?.app?.version != null) body.version = cfg.app.version.toString()
    def postResp = hubInternalPostForm("/installedapp/update/json", body)
    // Post-write verification. The classic dynamicPage submit RETURNS the re-rendered page model
    // inline (appUI.js jsonSubmit consumes data.configPage with NO follow-up GET), so on the
    // plain-params path (STPage/doActPage condition writes — the hot path) we consume that
    // response as afterCfg, eliminating the separate verify-GET. The hasRealParams path keeps its
    // re-navigate so the state.<paramKey> render context (periodic schedule's state.n) is
    // preserved exactly. Either way afterCfg drives the same schema/value/render diff below
    // (applied vs silently-rejected). RM 5.1 returns 200 for many writes that never land, so the
    // diff — not the POST status — is what routes applied vs skipped.
    def afterCfg = null
    def verifyFetchErr = null
    def parsedPost = hasRealParams ? null : _rmPagePostResponse(postResp)
    if (parsedPost != null) {
        // Consume the inline echo as both the post-write state (routing below) AND the cached page
        // for the next write -- no verify-GET, no invalidation. The condition-builder's `cond`/`oper`
        // picker echoes can lag a render behind (omitting the next field), but the explicit
        // `<key>.type` sidecar above makes the next picker write land against the hub's real page
        // regardless, so caching the lagged echo is safe and keeps the round-trip count minimal.
        _rmCacheStore(cache, appId, page, parsedPost)
        afterCfg = parsedPost
    } else {
        _rmCacheInvalidate(cache, appId)
        try {
            afterCfg = hasRealParams ? _rmNavigateToPage(appId, parentPage ?: page, page, hrefIndex, hrefName, hrefParams, cache) : _rmFetchConfigJson(appId, page, cache)
        } catch (Exception fetchExc) {
            verifyFetchErr = fetchExc.message
            mcpLog("warn", "rm-native", "_rmWriteSubPageField: post-write fetch on ${page} failed for app ${appId} key=${key} (${fetchExc.message}) -- write status is unverified")
        }
    }
    if (afterCfg == null) {
        // Verification fetch failed OR returned null. We CANNOT confirm
        // persistence — return persisted=false with verifyFetchFailed=true
        // so the caller can route this into a distinct skipped bucket
        // ("we don't know if the write landed") rather than falsely
        // declaring it applied (the comparison-against-empty-schema
        // would otherwise produce schemaShifted=true and route to
        // applied without verification).
        return [persisted: false, schemaShifted: false, valueLanded: false, renderShifted: false, verifyFetchFailed: true, verifyError: verifyFetchErr, afterKeys: []]
    }
    def afterSchema = _rmCollectInputSchema(afterCfg?.configPage)
    def afterKeys = (afterSchema?.keySet() ?: []) as Set
    def afterValueStr = afterSchema?."${key}"?.value?.toString()
    def afterRenderHash = _rmSanitizeRenderForHash(afterCfg?.configPage?.sections).hashCode()
    // Stringify list values deterministically so idempotent List writes
    // (already-set multi-enum re-applied) match cleanly via valueLanded.
    // Without this, value instanceof List ⇒ newValueStr=null ⇒ valueLanded=false,
    // and a no-op re-write of a stable list would wrongly route to skipped.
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
    // Wizard-consumed: many sub-page enum pickers (STPage cond, doActPage cond,
    // STPage oper) have the field reset to empty after the wizard advances —
    // before/after schema and field value look identical (both empty), but
    // RM's rendered paragraph text DID shift to reflect the new wizard state.
    // renderShifted catches that case.
    //
    // MASKING CAVEAT: renderShifted is a coarse signal -- it credits `persisted`
    // on ANY post-sanitization paragraph delta, not just one caused by THIS field.
    // For a genuinely-rejected write into a hidden field (e.g. Site B's
    // neither-rendered comparator), an UNRELATED paragraph shift from a sibling
    // field can flip renderShifted true and mask the rejection as `applied` instead
    // of `silent_rejection`. renderShifted stays in `persisted` because it is the
    // only signal for wizard-consumed enum pickers (cond/oper) where valueLanded
    // and settingsLanded cannot fire; the trade-off is a known false-positive on
    // the hidden-field edge. Callers that need a true value-landed guarantee should
    // inspect the discrete valueLanded / settingsLanded flags in the return Map.
    def renderShifted = (beforeRenderHash != afterRenderHash)
    // settingsLanded: catches wizard-consumed fields (RelrDev_N, useLastDev.N,
    // time1, etc.) that disappear from configPage schema after the wizard
    // advances but persist in settings. Applies only on STPage path where
    // afterCfg is a full /installedapp/configure/json response (has settings).
    // On the periodic schedule path, afterCfg is the navigate response shape
    // [configPage:, app:] with no settings key, so settingsValue is null and
    // settingsLanded stays false -- no over-promotion risk.
    //
    // Same normalization strategy as valueLanded: List values are sorted and
    // comma-joined; scalar strings are compared directly. Mirrors the identical
    // fix applied to _rmWriteSettingOnPage for the same field class.
    def settingsValue = afterCfg?.settings?."${key}"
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
    def persisted = schemaShifted || valueLanded || renderShifted || settingsLanded
    return [persisted: persisted, schemaShifted: schemaShifted, valueLanded: valueLanded, renderShifted: renderShifted, settingsLanded: settingsLanded, verifyFetchFailed: false, afterKeys: afterKeys.toList().sort()]
}

private String _rmRetentionSuffix(Map backup) {
    return backup?.retentionNote ? " ${backup.retentionNote}".toString() : ""
}

private boolean _rmIsCommittedRETell(Set names, boolean requireStopOnST = false) {
    if (names == null) return false
    def hasNewCondSelector = names.contains("cond") || names.any { it.startsWith("rCapab_") }
    def base = names.contains("cancelST") && names.contains("editST")
    if (requireStopOnST) base = base && names.contains("stopOnST")
    return base && !hasNewCondSelector
}


private def _rmRecentRuleBackup(Map mfst, Integer ruleId, long nowMs) {
    return mfst.findAll { key, value ->
        if (!(value instanceof Map) || value.deletePending || value.type?.toString() != "rm-rule") return false
        def savedRuleId = value.ruleId != null ? value.ruleId : value.id
        if (savedRuleId?.toString() != ruleId?.toString()) return false
        Long savedAt = null
        try { savedAt = value.timestamp as Long } catch (Exception ignored) { }
        if (savedAt == null) return false
        long age = nowMs - savedAt
        return age >= 0L && age < 60L * 60L * 1000L
    }.max { a, b -> (a.value.timestamp as Long) <=> (b.value.timestamp as Long) }
}

private String _rmCaptureRuleExport(Integer ruleId) {
    def raw = _nrHandle(ruleId.toLong()).exportAppData([ruleId.toLong()])
    _rmDecodeRuleExport(ruleId, raw)
    raw
}

private Map _rmDecodeRuleExport(Integer ruleId, Object raw) {
    if (!(raw instanceof String) || !raw) throw new IllegalStateException('Native recovery export is unavailable')
    def payload = new groovy.json.JsonSlurper().parseText(raw)
    def identity = payload instanceof Map && payload.appReplacements instanceof Map ? payload.appReplacements.find { key, value -> key.toString() == ruleId.toString() }?.value : null
    def data = payload instanceof Map && payload.appData instanceof Map ? payload.appData.find { key, value -> key.toString() == ruleId.toString() }?.value : null
    if (!(identity instanceof Map) || !_rmIsEditableRuleType(identity.appTypeNamespace, identity.appTypeName) ||
        !identity.parentAppInstalledAppId?.toString()?.isLong() || identity.parentAppInstalledAppId.toString().toLong() <= 0L ||
        !(payload.deviceReplacements instanceof Map) || !(data instanceof Map) || !(data.state instanceof Map) ||
        ['actions', 'capabstrue', 'capabsfalse', 'eval'].any { data.state.get(it) != null && !(data.state.get(it) instanceof Map) } ||
        (data.state.actionList != null && !(data.state.actionList instanceof List)) ||
        data.state.keySet().any { !(it instanceof String) || !it } ||
        ['stopped', 'paused'].any { data.state.containsKey(it) && !(data.state.get(it) instanceof Boolean) } ||
        !(data.appSettings instanceof List) || !(data.subscriptions instanceof List) ||
        data.appSettings.any { !(it instanceof Map) || !(it.name instanceof String) || !it.name || !(it.type instanceof String) || !it.type } ||
        data.appSettings.collect { it.name }.unique().size() != data.appSettings.size()) {
        throw new IllegalStateException('Native recovery export does not identify a complete supported native rule configuration')
    }
    _rmNativeSettingPlan(data.appSettings)
    payload
}

Map _rmBackupRuleSnapshot(Integer ruleId, String reason, boolean requireNativeExport = false, String protectedKey = null, pageOrName = null) {
    // Strict edit capture never renders the editor before its recovery point is saved.
    def built = requireNativeExport ? _rmBuildNativeEditSnapshot(ruleId, reason, _rmCaptureRuleExport(ruleId)) : _rmBuildRuleSnapshot(ruleId, reason, pageOrName)
    return _withBackupLock("rule ${ruleId} snapshot (${reason})") { _rmWriteRuleSnapshotLocked(ruleId, reason, built.snapshot as Map, protectedKey) }
}

// Secret settings (_appConfigIsSecretSetting) never reach a File Manager snapshot: their values are dropped and their
// names returned, so a restore can leave the live value alone or ask for it to be re-entered. A credential-named toggle
// and a rule's setting the hub does not type as a password are not secret and are stored.
// hidden collects each dropped value -> the marker, for the text that can print it.
private Set _rmRedactSnapshotPasswords(Map config, Map status, Map hidden = [:]) {
    Set names = [] as Set
    def type = config?.app?.appType instanceof Map ? config.app.appType : status?.installedApp?.appType
    boolean rm = _rmIsRuleAppType(type?.namespace, type?.name)
    String marker = _appConfigRedactedMarker()
    if (status?.appSettings instanceof List) status.appSettings.each { row ->
        if (row instanceof Map && row.name && (row.type?.toString() == 'password' || _appConfigIsSecretSetting(row.name, row.type, row.value, rm))) {
            names << row.name.toString()
            _appConfigMaskedLeaves(row.value, marker, hidden, 1)
            row.value = null
        }
    }
    (config?.configPage?.sections ?: []).each { section ->
        (section instanceof Map && section.input instanceof List ? section.input : []).each { input ->
            if (input instanceof Map && input.name && (input.type?.toString() == 'password' || input.name.toString() in names ||
                    _appConfigIsSecretSetting(input.name, input.type, input.value != null ? input.value : input.defaultValue, rm))) {
                names << input.name.toString()
                ['value', 'defaultValue'].each { key -> if (input.containsKey(key)) { _appConfigMaskedLeaves(input.get(key), marker, hidden, 1); input.put(key, null) } }
            }
        }
    }
    if (config?.settings instanceof Map) names.each { _appConfigMaskedLeaves(config.settings.remove(it), marker, hidden, 1) }
    names
}

// A page can print a dropped value in its own text (a paragraph quoting a password input), whatever the Hide
// setting says, so the value is masked in the page's titles, descriptions, paragraphs, text and link URLs. Restore
// reads the inputs' schema (name, type, range, pattern, default) and choices, which stay as stored, except that a
// secret input's value and default were nulled above. This is best effort: a copy elsewhere (a default under the
// section body, a link's params map, an encoded copy, a number in state) stays. An app can also
// keep the value in its state, event subscriptions or scheduled jobs. Those of a Rule Machine rule or Button Rule
// stay as stored, because restore replays that state; another app's are masked at every key, since its state keys
// (a stored [name: password] map) are the app's own and carry none of a page's meanings.
private void _rmMaskSnapshotText(Map config, Map status, Map hidden, boolean ruleState) {
    if (!hidden) return
    Map mask = [names: [], codes: [], texts: hidden, textsOnly: true]
    Closure walk
    walk = { node ->
        if (node instanceof List) return node.collect { walk.call(it) }
        if (!(node instanceof Map)) return node
        node.collectEntries { k, v ->
            [(k): v instanceof CharSequence ? (k in ['title', 'description', 'paragraph', 'text', 'url'] ? _ruleSecretsMasked(v, mask) : v) : (k == 'options' ? v : walk.call(v))]
        }
    }
    if (config?.configPage != null) config.configPage = walk.call(config.configPage)
    if (!ruleState && status != null) ['appState', 'eventSubscriptions', 'scheduledJobs'].each { key ->
        if (status.get(key) != null) status.put(key, _ruleSecretsMasked(status.get(key), mask))
    }
}

// The hub's export of a Rule Machine rule with every password-typed setting value nulled; names collects them.
private String _rmRedactExportSecrets(String nativeExport, Set names) {
    def payload = new groovy.json.JsonSlurper().parseText(nativeExport)
    boolean changed = false
    ((payload instanceof Map && payload.appData instanceof Map) ? payload.appData.values() : []).each { data ->
        (data instanceof Map && data.appSettings instanceof List ? data.appSettings : []).each { row ->
            if (row instanceof Map && row.name && row.type?.toString() == 'password') {
                names << row.name.toString()
                if (row.value != null) { row.value = null; changed = true }
            }
        }
    }
    changed ? groovy.json.JsonOutput.toJson(payload) : nativeExport
}

private Map _rmBuildNativeEditSnapshot(Integer ruleId, String reason, String capturedExport) {
    Set redacted = [] as Set
    String nativeExport = _rmRedactExportSecrets(capturedExport, redacted)
    Map payload = new groovy.json.JsonSlurper().parseText(nativeExport) as Map
    Map identity = payload.appReplacements.find { key, value -> key.toString() == ruleId.toString() }.value as Map
    Map data = payload.appData.find { key, value -> key.toString() == ruleId.toString() }.value as Map
    Map savedSettings = [:]
    List settingRows = data.appSettings.collect { row ->
        if (!(row.name in redacted)) savedSettings.put(row.name, row.deviceList instanceof Map && row.deviceList ? row.deviceList : row.value)
        [:] + row + [deviceIdsForDeviceList: row.deviceList instanceof Map ? row.deviceList.keySet().collect { it.toString() } : []]
    }
    Map config = [app: [id: ruleId, label: identity.appLabel, trueLabel: identity.appLabel,
        appType: [name: identity.appTypeName, namespace: identity.appTypeNamespace]], settings: savedSettings,
        configPage: [name: identity.appTypeName == 'Button Rule-5.1' ? 'selectActions' : 'mainPage', sections: [[input: settingRows.collect { row -> [element: 'input', name: row.name, type: row.type, multiple: row.multiple == true] }]]]]
    long capturedAt = now()
    Map snapshot = [schemaVersion: 1, captureFormat: 'native-rule-edit-v1', ruleId: ruleId, appId: ruleId, appType: 'rule_machine', reason: reason,
        timestamp: capturedAt, timestampIso: formatTimestamp(capturedAt), appLabel: stripAppConfigHtml(identity.appLabel),
        nativeExport: nativeExport, configJson: config,
        statusJson: [appSettings: settingRows, appState: data.state.collect { key, value -> [name: key, value: value] }]]
    if (redacted) snapshot.redactedSettings = redacted.toList().sort()
    [snapshot: snapshot]
}

// How a restore treats an app of this type: a Rule Machine rule, a Button Rule, a Visual Rule or any other app. An old
// backup may name neither (a Rule Machine rule) or the type without its namespace.
private String _rmSavedKind(namespace, String typeName) {
    if (!typeName) return 'rule_machine'
    def owner = namespace ?: 'hubitat'
    if (_rmIsRuleAppType(owner, typeName)) return typeName.startsWith('Button') ? 'button_rule' : 'rule_machine'
    _rmIsVisualRuleType(owner, typeName) ? 'visual_rule' : 'app'
}

// pageOrName, a String: the page a form workflow is on. Its render is read instead of the app's default
// page, which resets a stateful wizard (HPM clears its pending install settings there). A Map: the app's
// default page, already read by the caller; its app type credentials are removed in place.
private Map _rmBuildRuleSnapshot(Integer ruleId, String reason, pageOrName = null) {
    def config
    def status
    try {
        config = pageOrName instanceof Map ? pageOrName : _rmFetchConfigJson(ruleId, pageOrName as String)
    } catch (Exception e) {
        // Vue-JSON children (Visual Rules) may not serve configure/json. If the id speaks a
        // VRB serialization, the VRB-flavored snapshot below is still a full backup --
        // restore replays the captured definition, not classic settings.
        def vrbFallback = null
        try { vrbFallback = _vrbFetchGraph(ruleId) } catch (Exception ignored) { }
        if (vrbFallback == null) {
            if (e.message?.contains("404")) {
                throw new IllegalArgumentException("No rule/app with id ${ruleId} exists on this hub (configure/json returned 404). Nothing was changed. Use hub_list_rules for valid ids. See hub_get_tool_guide(section='set_rule_reference').")
            }
            throw new IllegalArgumentException("Cannot back up rule/app ${ruleId}: configure/json failed -- ${e.message}")
        }
        config = null
    }
    try {
        status = _rmFetchStatusJson(ruleId)
    } catch (Exception e) {
        // Tolerated only for an app with no settings or no page data (Visual Rules; the guard below):
        // statusJson is the one read that types every setting, so without it a password could not be told apart.
        // Record the failure in the snapshot so post-mortem sees why status was absent.
        mcpLog("warn", "rm-native", "Backup for rule/app ${ruleId}: statusJson failed -- ${e.message}")
        status = [error: e.message ?: e.toString()]
    }
    // Only statusJson types every setting, so without it a password on another page could not be
    // told apart and would reach File Manager.
    if (!(status?.appSettings instanceof List) && config?.settings instanceof Map && !config.settings.isEmpty()) {
        String cause = status?.error ? status.error.toString() : 'its status read returned no settings list'
        throw new IllegalStateException("App ${ruleId}: its settings could not be read (${cause}), so no snapshot was taken; nothing was changed. Retry; or delete it from the hub's Apps page; or turn off pre-edit backups for edits.".toString())
    }

    // appType is the kind of restore the app takes; appTypeName and parentTypeName are the hub's own names.
    def configAppName = config?.app?.appType?.name
    String detectedAppType = config == null ? "visual_rule" : _rmSavedKind(config.app?.appType?.namespace, configAppName?.toString())
    // The hub's appType record carries the app type's OAuth client credentials and passwords
    // (populated for Rule-5.1); restore never reads them, so they stay out of File Manager.
    if (config?.app?.appType instanceof Map) {
        ["oauthClientId", "oauthClientSecret", "encryptedPassword", "sourcePassword"].each { config.app.appType.remove(it) }
    }
    Map hidden = [:]
    Set redacted = _rmRedactSnapshotPasswords(config, status instanceof Map ? status : null, hidden)
    _rmMaskSnapshotText(config, status instanceof Map ? status : null, hidden,
        detectedAppType == "rule_machine" || _rmIsEditableRuleType(config?.app?.appType?.namespace, config?.app?.appType?.name))

    def snapshot = [
        schemaVersion: 1,
        ruleId: ruleId,           // legacy field; new snapshots also carry appId
        appId: ruleId,
        appType: detectedAppType,
        reason: reason ?: "pre-write",
        timestamp: now(),
        timestampIso: formatTimestamp(now()),
        appLabel: stripAppConfigHtml(config?.app?.trueLabel ?: config?.app?.label),
        configJson: config,
        statusJson: status
    ]
    if (detectedAppType == "app") snapshot.appTypeName = configAppName.toString()
    // Only the hub's room endpoint makes this app with its room, so a restore sends these settings there. An app
    // without a room has none, and stays deletable.
    boolean roomApp = configAppName == 'Room Occupancy Lighting' && config.app.appType.namespace == 'hubitat'
    if (roomApp) {
        try { snapshot.roomConfig = _naRoomConfigOfApp(ruleId.toString(), status) }
        catch (Exception unread) {
            mcpLog("warn", "rm-native", "Backup for app ${ruleId}: its room settings could not be read (${unread.message})")
            snapshot.roomConfigSkipped = (unread.message ?: unread.toString()).toString()
        }
    }
    if (config?.app?.appType != null) {
        // What a restore of the deleted app needs to create it again.
        def parent = config.app.parentAppId == null ? null : getAppByAppId(config.app.parentAppId as Long)
        if (!roomApp && parent?.appType?.namespace == 'hubitat' && config.app.appType.namespace == 'hubitat') snapshot.parentTypeName = parent.appType.name.toString()
    }

    // Visual Rules keep their definition in app state behind the ruleBuilder endpoints, not
    // in classic settings -- capture it so _vrbRestoreFromSnapshot can replay it. The caller deletes
    // the rule on the strength of this snapshot, so an unreadable rule refuses it.
    if (detectedAppType == "visual_rule") {
        Map read
        try { read = _vrbRead(ruleId) }
        catch (IllegalArgumentException refusal) { throw refusal }
        catch (Exception e) { read = [result: [error: "Visual Rule ${ruleId} could not be read (${e.message})."]] }
        if (read.result != null) throw new IllegalStateException("${read.result.error} No snapshot was taken.".toString())
        Map vrb = read.data
        // The rule's own name: the app label carries the hub's (Paused) marker, which a restore would bake in.
        if (vrb.name?.toString()?.trim()) snapshot.appLabel = vrb.name
        snapshot.vrbRulePaused = vrb.rulePaused == true
        // Refused, because the caller deletes the rule on the strength of this backup.
        if (vrb.definition == null && vrb.definitionParseError) {
            throw new IllegalArgumentException(
                    "Cannot back up Visual Rule ${ruleId}: its stored graph document is unreadable " +
                    "(${vrb.definitionParseError}), so no restorable snapshot can be taken and " +
                    "nothing was written. Inspect it with hub_get_visual_rule(ruleId=${ruleId}); save " +
                    "a valid definition with hub_set_visual_rule first, or delete the rule on the hub's Apps page.")
        }
        // The document the read resolved, not the raw ruleJson, which can be blank beside a
        // populated graphDocument. The key keeps its name so existing backups still restore.
        def doc = vrb.definition
        snapshot.vrbRuleJson = (doc instanceof Map && doc.nodes instanceof List && !doc.nodes.isEmpty()) ?
                _vrbText(doc) : vrb.ruleJson?.toString()
        // A rule that was never saved is a legitimate thing to delete, so this is a marker rather than a
        // refusal: it lets restore say the rule had no document instead of blaming the snapshot's age.
        if (!snapshot.vrbRuleJson) {
            snapshot.vrbGraphEmpty = true
            mcpLog("warn", "vrb", "Backup for Visual Rule ${ruleId}: the rule has no stored graph document, so the snapshot carries no definition to restore")
        } else {
            // A restore runs this same check, so the backup's reply says now what the restore would answer.
            Map refusal = _vrbRefusal(ruleId, snapshot.vrbRuleJson as String)
            if (refusal) snapshot.vrbRefusal = refusal.validationErrors ?: "unchecked"
        }
    }

    // A snapshot whose config carries no type name also lands on rule_machine above, so the export, which
    // a restore imports as a rule, is gated on the hub's own Rule Machine type name.
    boolean ruleMachineExport = detectedAppType == "rule_machine" && configAppName
    if (ruleMachineExport) {
        def nat = _rmNativeExportForBackup(ruleId)
        if (nat?.json) {
            // An export that cannot be parsed cannot be checked for passwords, so it is not stored.
            try { snapshot.nativeExport = _rmRedactExportSecrets(nat.json.toString(), redacted) }
            catch (Exception unreadable) { snapshot.nativeExportSkipped = "the hub's export could not be parsed (${unreadable.message})".toString() }
        } else if (nat?.error) snapshot.nativeExportSkipped = nat.error.toString()
        if (nat?.note) snapshot.exportNote = nat.note
    }
    if (redacted) snapshot.redactedSettings = redacted.toList().sort()

    return [snapshot: snapshot]
}

private Map _rmWriteRuleSnapshotLocked(Integer ruleId, String reason, Map snapshot, String protectedKey = null) {
    def ts = new Date(now()).format("yyyyMMdd-HHmmss-SSS")
    String namePrefix = "mcp-rm-backup-${ruleId}-"
    String nameExt = ".json"
    def fileName = _itemBackupFileName(namePrefix + ts + nameExt)

    // About this hub now, not the rule: it goes in the reply only.
    def exportNote = snapshot.remove('exportNote')
    def jsonBytes
    try {
        jsonBytes = groovy.json.JsonOutput.toJson(snapshot).getBytes("UTF-8")
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot serialize backup for rule/app ${ruleId}: ${e.message}")
    }
    try {
        uploadHubFile(fileName, jsonBytes)
        if (snapshot.captureFormat == 'native-rule-edit-v1') {
            byte[] savedBytes = downloadHubFile(fileName) as byte[]
            boolean matching = savedBytes != null && savedBytes.length == jsonBytes.length
            if (matching) {
                for (int index = 0; index < jsonBytes.length; index++) {
                    if (savedBytes[index] != jsonBytes[index]) { matching = false; break }
                }
            }
            if (!matching) throw new IllegalStateException('Uploaded recovery snapshot did not match its readback')
        }
    } catch (Exception e) {
        if (snapshot.captureFormat == 'native-rule-edit-v1') {
            try { deleteHubFile(fileName) } catch (Exception ignored) { }
        }
        throw new IllegalArgumentException("Cannot save backup file '${fileName}' for rule/app ${ruleId}: ${e.message}")
    }

    def suffix = fileName.substring(namePrefix.length(), fileName.length() - nameExt.length())
    String backupKey = "rm-rule_${ruleId}_${suffix}"
    def entry = [
        type: "rm-rule",
        id: ruleId,
        ruleId: ruleId,
        fileName: fileName,
        reason: snapshot.reason,
        appLabel: snapshot.appLabel,
        timestamp: snapshot.timestamp,
        sourceLength: jsonBytes.length,  // reusing the existing field name for byte size
        sizeBytes: jsonBytes.length
    ]
    _publishUploadedItemBackup(backupKey, entry, protectedKey)

    boolean rule = snapshot.appType in ['rule_machine', 'button_rule', 'visual_rule']
    mcpLog("info", "rm-native", "Backed up ${rule ? 'rule' : 'app'} ${ruleId} (${reason}) to ${fileName} (${jsonBytes.length} bytes)")
    String scope = "Restoring this baseline returns rule ${ruleId} to its state at ${formatTimestamp(snapshot.timestamp as Long)}."
    if (snapshot.vrbGraphEmpty == true) scope = "This backup cannot restore rule ${ruleId}: the rule had no document."
    else if (snapshot.vrbRefusal instanceof List) {
        scope = "This backup cannot restore rule ${ruleId} as it is: the hub already refuses its document (${snapshot.vrbRefusal.join('; ')}). " +
                "Correct the document first: read vrbRuleJson in ${fileName} with hub_read_file and send the corrected document with hub_set_visual_rule."
    } else if (snapshot.vrbRefusal) scope += " The hub could not check its document${snapshot.configJson?.app?.disabled == true ? ' (it checks none on a disabled rule)' : ''}, so the restore may still be refused."
    Map reply = (snapshot.appType == 'app' && !snapshot.parentTypeName && !snapshot.roomConfig ? [settingsOnly: true] : [:]) +
        (!snapshot.nativeExport && _rmIsEditableRuleType(snapshot.configJson?.app?.appType?.namespace, snapshot.configJson?.app?.appType?.name) ? [inPlaceOnly: true] : [:]) +
        (snapshot.nativeExportSkipped ? [nativeExportSkipped: snapshot.nativeExportSkipped] : [:]) +
        (snapshot.roomConfigSkipped ? [roomConfigSkipped: snapshot.roomConfigSkipped] : [:]) +
        (exportNote ? [note: exportNote] : [:]) +
        [backupKey: backupKey,
            baselineReused: false,
            rollbackScope: scope] +
        entry + [retentionNote: _itemBackupRetentionNote()]
    return rule ? reply : _rmAppBackup(reply, ruleId)
}

// A backup reply for an app that is not a rule: appId and app wording. The stored entry and the type the reply echoes
// keep the rm-rule key and type that listing, restore, retention and reuse go by.
private Map _rmAppBackup(Map backup, Integer appId) {
    String at = formatTimestamp(backup.timestamp as Long)
    Map named = backup + [appId: appId, rollbackScope: (backup.baselineReused ? "Restoring this baseline reverts every edit to app ${appId} since ${at}." :
        "Restoring this baseline returns app ${appId} to its state at ${at}.").toString()]
    named.remove('ruleId')
    named
}

// Soft delete via /installedapp/delete/<id>. The hub deletes the app's child apps and child devices with it, so
// the caller checks for them first. Returns the hub's JSON response verbatim so callers can surface a refusal.
private Map _rmSoftDeleteApp(Integer appId) {
    def responseText = hubInternalGet("/installedapp/delete/${appId}")
    if (!responseText) {
        throw new IllegalArgumentException("Empty response from soft-delete on app ${appId}")
    }
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception e) {
        // The hub sometimes answers a landed soft delete with redirect HTML, so the caller checks that the app is gone.
        return [success: true, raw: responseText.take(200)]
    }
    return parsed
}

// -------------------- Native RM tools (MCP-exposed) --------------------

Set _rmCollectPageInputNames(Integer appId, String pageName, Map cache = null) {
    def cfg = _rmFetchConfigJson(appId, pageName, cache)
    return (cfg?.configPage?.sections ?: []).collectMany { sec ->
        (sec?.input ?: []).collect { it?.name?.toString() }
    }.findAll { it } as Set
}


// A token as the newToken picker spells it: condition ids as their number, operators verbatim.
private String _rmTokenValue(Object tok) {
    return tok?.toString()?.trim()
}

private boolean _rmTokensEqual(List a, List b) {
    if (a == null || b == null || a.size() != b.size()) return false
    for (int i = 0; i < a.size(); i++) {
        if (_rmTokenValue(a[i]) != _rmTokenValue(b[i])) return false
    }
    return true
}

// Condition ids in a token list (numeric tokens).
private List _rmTokenConditionIds(List toks) {
    return (toks ?: []).findAll { _rmTokenValue(it)?.isInteger() }.collect { _rmTokenValue(it) as Integer }
}

// Click a token-editor / STPage button and render STPage so the click takes effect. Returns the
// rendered page.
private Map _rmTokClick(Integer appId, String name, String stateAttr, Map cache = null) {
    _rmClickAppButton(appId, name, stateAttr, "STPage", cache)
    return _rmFetchConfigJson(appId, "STPage", cache)
}

private Set _rmPageInputNames(Map cfg) {
    return ((cfg?.configPage?.sections ?: []).collectMany { it?.input ?: [] }
        .collect { it?.name?.toString() }.findAll { it }) as Set
}

// Open the token editor on a rule with a committed Required Expression. Throws when it does not
// open (nothing in the expression has changed at that point).
private void _rmTokEnterEditor(Integer appId, Map cache = null) {
    _rmTokClick(appId, "editST", "editST", cache)
    def names = _rmPageInputNames(_rmTokClick(appId, "editToken", "editToken", cache))
    // An expression just built through the new-expression selector reopens with an empty insert pending.
    if (names.contains("cancelInsert")) names = _rmPageInputNames(_rmTokClick(appId, "cancelInsert", "cancelInsert", cache))
    if (!names.contains("doneToken")) {
        throw new IllegalStateException("the Required Expression token editor did not open (STPage shows ${names.sort().join(', ')})")
    }
}

// Close the token editor and the Required Expression page: doneToken returns to the expression
// view, doneST commits it. The caller fires updateRule.
private void _rmTokLeaveEditor(Integer appId, Map cache = null) {
    def names = _rmPageInputNames(_rmFetchConfigJson(appId, "STPage", cache))
    if (names.contains("doneToken")) _rmTokClick(appId, "doneToken", "doneToken", cache)
    _rmTokClick(appId, "doneST", "doneST", cache)
}

// Insert one token at `position` (an insertTok index; the token count appends). For `*` the
// condition form is left open for the caller to walk.
private void _rmTokInsert(Integer appId, int position, String value, Closure writeST, Map hrefParams, Map cache = null) {
    def cfg = _rmTokClick(appId, position.toString(), "insertTok", cache)
    def field = (cfg?.configPage?.sections ?: []).collectMany { it?.input ?: [] }
        .find { it?.name?.toString()?.startsWith("newToken") }
    if (!field) {
        throw new IllegalStateException("the token editor did not offer a new token at position ${position} (STPage shows ${_rmPageInputNames(cfg).sort().join(', ')})")
    }
    // The picker's option VALUES (an operator / paren, a condition id, or `*`), whatever container
    // the page uses for them.
    def opts = field.options
    def offered = (opts instanceof Map) ? opts.keySet().collect { it?.toString() } :
        ((opts instanceof List) ? opts.collectMany { o ->
            (o instanceof Map) ? (o.containsKey("value") ? [o.value?.toString()] : o.keySet().collect { it?.toString() }) : [o?.toString()]
        } : [])
    offered = offered.findAll { it }
    if (offered && !offered.contains(value)) {
        throw new IllegalStateException("token '${value}' is not offered by the expression editor (offered: ${offered.join(', ')})")
    }
    def wr = writeST(hrefParams, field.name.toString(), value, "token(${value})")
    if (!(wr instanceof Map) || wr.persisted != true) {
        throw new IllegalStateException("the expression editor did not accept token '${value}' at position ${position}")
    }
}

// Inside the token editor: drop every token past target.size() (tokens this edit appended,
// including the blank token a cancelled condition leaves), then report whether the live tokens
// equal `target`.
List _rmDeleteExpressionConditions(Integer appId, Collection ids) {
    if (!ids) return []
    def st = _rmReadRuleState(appId)
    if (st == null) {
        mcpLog("warn", "rm-native", "not removing conditions ${ids} from app ${appId}: its expressions could not be read")
        return []
    }
    def inUse = ((st.eval instanceof Map) ? (st.eval as Map).values() : []).collectMany { v ->
        (v instanceof List) ? _rmTokenConditionIds(v as List).collect { it.toString() } : []
    } as Set
    ids = ids.findAll { !inUse.contains(it.toString()) }
    if (!ids) return []
    // RM ignores deleteCon until Manage Conditions is opened from STPage the way the UI does (pred:true).
    try {
        _rmNavigateToPage(appId, "STPage", "selectConditions", 0, "name", [pred: true])
    } catch (Exception navExc) {
        mcpLog("warn", "rm-native", "Required Expression edit: opening Manage Conditions on app ${appId} failed (${navExc.message})")
    }
    ids.each { id ->
        try {
            _rmClickAppButton(appId, id.toString(), "deleteCon", "selectConditions", null)
            _rmFetchConfigJson(appId, "selectConditions")
        } catch (Exception e) {
            mcpLog("warn", "rm-native", "Required Expression edit: removing condition ${id} from app ${appId} failed (${e.message})")
        }
    }
    def remaining
    try { remaining = _rmFetchSettingsByName(appId)?.keySet() as Set } catch (Exception e) { remaining = null }
    if (remaining == null) return []
    return ids.findAll { !remaining.contains("rCapab_${it}".toString()) }.collect { it as Integer }
}

// Set the committed Required Expression to exactly `target` (condition ids already in the rule's
// pool plus operator / paren tokens), then commit and confirm. Rolls a replace back in place.
// Returns [restored: Boolean, error: String?].
private Map _rmTokSetExpression(Integer appId, List target) {
    // An empty target would delete every token and leave the rule ungated.
    if (!target) return [restored: false, error: "no original tokens were recorded, so nothing was changed"]
    def cache = [:]
    def hrefParams = [unUsed: null]
    def writeST = { Map params, String key, Object value, String label = null ->
        _rmWriteSubPageField(appId, "STPage", "mainPage", "name", 0, params, key, value, cache)
    }
    try {
        def names = _rmPageInputNames(_rmFetchConfigJson(appId, "STPage", cache))
        if (names.contains("cancelCapab")) names = _rmPageInputNames(_rmTokClick(appId, "cancelCapab", "cancelCapab", cache))
        if (names.contains("cancelInsert")) names = _rmPageInputNames(_rmTokClick(appId, "cancelInsert", "cancelInsert", cache))
        if (!names.contains("doneToken")) {
            if (names.contains("editToken")) _rmTokClick(appId, "editToken", "editToken", cache)
            else _rmTokEnterEditor(appId, cache)
        }
        // The target goes in front first and only the tokens after it are deleted, so the expression
        // is never empty if a click fails part way.
        target.eachWithIndex { tok, i -> _rmTokInsert(appId, i, _rmTokenValue(tok), writeST, hrefParams, cache) }
        for (int guard = 0; guard < 60; guard++) {
            def live = _rmRequiredTokens(appId)
            if (live == null) throw new IllegalStateException("the rule's expression state could not be read")
            if (live.size() <= target.size()) break
            _rmTokClick(appId, target.size().toString(), "deleteToken", cache)
        }
        _rmTokLeaveEditor(appId, cache)
        _rmClickAppButton(appId, "updateRule")
        def live = _rmRequiredTokens(appId)
        def committed = _rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage"))
        if (_rmTokensEqual(live, target) && committed) return [restored: true]
        return [restored: false, error: "the rule's expression reads ${live} after the rollback (expected ${target})"]
    } catch (Exception e) {
        mcpLog("error", "rm-native", "Required Expression rollback on app ${appId} failed: ${e.message}")
        return [restored: false, error: e.message ?: e.toString()]
    }
}

// The rule's condition texts by id, without markup or the live value shown in parentheses.
private Map _rmConditionTexts(Map state) {
    def out = [:]
    if (state?.get("capabsfalse") instanceof Map) (state.get("capabsfalse") as Map).each { id, txt ->
        out.put(id?.toString(), stripHtmlTags(txt?.toString()?.replaceAll(/\(\s*<[A-Za-z][^>]*>[^()]*<\/[A-Za-z]+>\s*\)/, ""))
            ?.replaceAll(/\s+/, " ")?.trim())
    }
    return out
}

// Triggers (capabstrue), actions (actionList) and the condition pool (capabsfalse) live in RM app
// state, which a settings replay cannot write. Remove what the live rule has beyond the snapshot
// through RM's own delete paths, and name what the snapshot has that the live rule still lacks.
Map _rmReconcileRuleStructure(Integer appId, Map snapshot) {
    def appState = snapshot?.statusJson?.appState
    if (!(appState instanceof List)) return [:]
    def snap = [:]
    appState.each { if (it instanceof Map && it.name != null) snap.put(it.name.toString(), it.value) }
    if (!["capabstrue", "capabsfalse", "actionList"].any { snap.containsKey(it) }) return [:]
    def trigs = { Map st -> (st?.capabstrue instanceof Map) ? (st.capabstrue as Map).keySet().collect { it.toString() } : [] }
    def conds = { Map st -> (st?.capabsfalse instanceof Map) ? (st.capabsfalse as Map).keySet().collect { it.toString() } : [] }
    def acts = { Map st -> (st?.actionList instanceof List) ? (st.actionList as List).collect { it.toString() } : [] }
    def live = _rmReadRuleState(appId)
    if (live == null) return [structureRestored: false, structureError: "the rule's triggers and actions could not be read after the restore"]

    def removed = [triggers: [], actions: [], conditions: []]
    def failures = []
    List unbound = []
    (trigs(live) - trigs(snap)).each { idx ->
        try { _rmRemoveTrigger(appId, idx as Integer); removed.triggers << idx }
        catch (Exception e) { failures << "trigger ${idx} (${e.message})".toString() }
    }
    // Rows go one at a time, last first, so a removal never shifts a row still to go. The per-row
    // balance refusal would block each half of an extra IF/END-IF pair, so balance is
    // checked once for the whole set and the per-row check skipped only when the set leaves the
    // rule no less balanced than it is now.
    def extraActs = acts(live) - acts(snap)
    boolean setBalanced = false
    if (extraActs) {
        try {
            def ordered = _rmOrderedActionIndices(appId)
            if (ordered != null) {
                def byName = (_rmFetchStatusJson(appId)?.appSettings ?: []).collectEntries { [(it?.name?.toString()): it] }
                def removing = extraActs.collect { it as Integer } as Set
                def issuesNow = _rmStructuralIssuesFromSequence(_rmStructuralSequenceFromSettings(byName, ([] as Set), ordered))
                def after = _rmStructuralIssuesFromSequence(_rmStructuralSequenceFromSettings(byName, removing, ordered))
                setBalanced = (after - issuesNow).isEmpty()
            }
        } catch (Exception e) {
            mcpLog("warn", "rm-native", "restore: block balance check for app ${appId} failed (${e.message}); extra rows are removed one by one under the per-row check")
        }
    }
    boolean actionDeleteFailed = false
    extraActs.reverse().each { idx ->
        Map held = [:]
        List binding = []
        try {
            if (idx in trigs(live) && !(idx in removed.triggers)) {
                held = _nmSettingsInventory(appId as Long)
                binding = _nmTriggerBinding(live.capabstrue, held, idx)
            }
            _rmDeleteAction(appId, idx as Integer, setBalanced)
            removed.actions << idx
        } catch (Exception e) { failures << "action ${idx} (${e.message})".toString(); actionDeleteFailed = true }
        // Also after a delete that did not verify: Rule Machine may have dropped the settings all the same.
        String lost
        try {
            // The click leaves delAct set, and the next render of the Actions page removes the row's settings again (live),
            // so that render runs before anything is written back.
            _rmFetchConfigJson(appId, "selectActions")
            lost = _nmKeepBinding(appId as Long, binding, held)
        } catch (Exception e) {
            lost = e.message ?: e.toString()
            if (!binding) mcpLog("warn", "rm-native", "restore: the Actions page of app ${appId} did not open after removing action ${idx} (${lost})")
        }
        if (binding && lost) unbound << "removing action ${idx} also removed the condition of trigger ${idx}, which has the same number, and it could not be put back: ${lost}".toString()
    }
    // Rows removed as a balanced set without the per-row check: a set left half done can leave an open block.
    def blockIssues = []
    if (setBalanced && actionDeleteFailed) {
        try {
            def ordered = _rmOrderedActionIndices(appId)
            if (ordered != null) {
                def byName = (_rmFetchStatusJson(appId)?.appSettings ?: []).collectEntries { [(it?.name?.toString()): it] }
                blockIssues = _rmStructuralIssuesFromSequence(_rmStructuralSequenceFromSettings(byName, ([] as Set), ordered))
            }
        } catch (Exception e) {
            mcpLog("warn", "rm-native", "restore: re-checking block balance on app ${appId} failed (${e.message})")
        }
    }
    // Conditions any expression uses (the Required Expression or an action's IF) stay.
    def inExpr = ((live.eval instanceof Map) ? (live.eval as Map).values() : []).collectMany { v ->
        (v instanceof List) ? _rmTokenConditionIds(v as List).collect { it.toString() } : []
    }
    def extraConds = conds(live) - conds(snap) - inExpr
    if (extraConds) removed.conditions = _rmDeleteExpressionConditions(appId, extraConds.collect { it as Integer }).collect { it as Integer }
    // Actions the backup also has go back to its order, one move up at a time.
    boolean moved = false
    String orderError = null
    def wantOrder = acts(snap)
    for (int p = 0; wantOrder.size() > 1 && p < wantOrder.size() && !orderError; p++) {
        def current = null
        try { current = _rmOrderedActionIndices(appId)?.collect { it.toString() }?.findAll { wantOrder.contains(it) } } catch (Exception e) {
            mcpLog("warn", "rm-native", "restore: reading the action order of app ${appId} failed (${e.message})")
        }
        if (current == null) { orderError = "the action order could not be read"; break }
        int pos = current.indexOf(wantOrder[p])
        while (pos > p && !orderError) {
            def mv
            try { mv = _rmMoveAction(appId, wantOrder[p] as Integer, "up") } catch (Exception e) { mv = [success: false, error: e.message] }
            if (mv?.success != true) orderError = "moving action ${wantOrder[p]} up failed (${mv?.error ?: mv?.verifyHint ?: 'not confirmed'})".toString()
            else { moved = true; pos-- }
        }
    }
    String updateRuleError = null
    if (removed.triggers || removed.actions || removed.conditions || moved) {
        try { _rmClickAppButton(appId, "updateRule") } catch (Exception e) { updateRuleError = e.message ?: e.toString() }
    }

    def after = _rmReadRuleState(appId)
    if (after == null) return [structureRestored: false, structureError: "the rule's triggers and actions could not be read after the restore"]
    def snapTrigText = (snap.capabstrue instanceof Map) ? snap.capabstrue as Map : [:]
    def out = [structureRestored: true]
    if (removed.triggers) out.removedTriggers = removed.triggers
    if (removed.actions) out.removedActions = removed.actions
    if (removed.conditions) out.removedConditionIds = removed.conditions
    def problems = []
    def missingTrigs = trigs(snap) - trigs(after)
    def missingActs = acts(snap) - acts(after)
    def extraTrigs = trigs(after) - trigs(snap)
    def extraActsLeft = acts(after) - acts(snap)
    def extraLeft = conds(after) - conds(snap) - inExpr
    if (missingTrigs) {
        out.missingTriggers = missingTrigs.collect { [index: it, text: snapTrigText.get(it)?.toString()] }
        problems << "the backup's trigger(s) ${missingTrigs.collect { snapTrigText.get(it) ?: it }.join('; ')} are not on the rule".toString()
    }
    if (missingActs) {
        out.missingActions = missingActs
        problems << "the backup's action row(s) ${missingActs.join(', ')} are not on the rule".toString()
    }
    if (extraTrigs || extraActsLeft || extraLeft) {
        out.extraRemaining = [triggers: extraTrigs, actions: extraActsLeft, conditions: extraLeft].findAll { k, v -> v }
        problems << "items the backup did not have could not be removed (${failures ? failures.join('; ') : out.extraRemaining})".toString()
    }
    def liveOrder = acts(after).findAll { wantOrder.contains(it) }
    if (liveOrder != wantOrder.findAll { liveOrder.contains(it) }) {
        out.actionOrder = [live: acts(after), backup: wantOrder]
        problems << "the actions run in the order ${acts(after)}, not the backup's ${wantOrder}${orderError ? ' (' + orderError + ')' : ''}".toString()
    }
    problems.addAll(unbound)
    if (blockIssues) {
        out.structuralIssues = blockIssues
        problems << "removing the extra rows stopped part way, leaving the rule's blocks unbalanced: ${blockIssues.join('; ')} -- inspect and repair them in the native editor or with supported native document changes".toString()
    }
    if (updateRuleError) {
        out.updateRuleFailed = true
        problems << "the closing updateRule failed (${updateRuleError}), so the rule's subscriptions may not match -- click Update Rule".toString()
    }
    if (problems) {
        out.structureRestored = false
        out.structureError = problems.join("; ")
    }
    return out
}

private List _rmRenderExpression(List toks, Map texts) {
    return (toks ?: []).collect { t ->
        def v = _rmTokenValue(t)
        (v?.isInteger()) ? (texts?.get(v) ?: "#${v}".toString()) : v
    }
}

// The committed Required Expression tokens; null when the rule state cannot be read.
private List _rmRequiredTokens(Integer appId) {
    def state = _rmReadRuleState(appId)
    if (state == null) return null
    def toks = state.eval instanceof Map ? state.eval["0"] : null
    return toks instanceof List ? new ArrayList(toks as List) : []
}

// Re-walk one saved condition slot into the slot the wizard just opened: write each revealed field
// of the new slot from the snapshot's value for the same field of slot `srcIdx` (one field per
// render, in page order), then click hasAll. Returns the new slot index.
private Integer _rmReplayConditionSlot(Integer appId, Map srcSettings, int srcIdx, Closure writeST, Map cache) {
    Integer newIdx = null
    def written = [] as Set
    for (int iter in 0..<30) {
        def inputs = (_rmFetchConfigJson(appId, "STPage", cache)?.configPage?.sections ?: []).collectMany { it?.input ?: [] }
        if (newIdx == null) {
            def rc = inputs.find { it?.name?.toString()?.startsWith("rCapab_") }
            def m = rc ? (rc.name.toString() =~ /^rCapab_(\d+)$/) : null
            if (!m || !m.matches()) throw new IllegalStateException("no new condition slot opened (STPage shows ${inputs.collect { it?.name }.findAll { it }.join(', ')})")
            newIdx = (m[0] as List)[1] as Integer
        }
        def next = null
        def nextValue = null
        for (inp in inputs) {
            def name = inp?.name?.toString()
            if (!name || written.contains(name) || inp?.type?.toString() == "button") continue
            def nm = name =~ /^(.*?[A-Za-z])(_?)(\d+)$/
            if (!nm.matches() || ((nm[0] as List)[3] as Integer) != newIdx) continue
            def srcKey = "${(nm[0] as List)[1]}${(nm[0] as List)[2]}${srcIdx}".toString()
            def v = srcSettings.get(srcKey)
            if (v == null || v == "" || (v instanceof Collection && v.isEmpty()) || (v instanceof Map && v.isEmpty())) continue
            def want = (v instanceof Map) ? (v as Map).keySet().collect { it?.toString() } : v
            // A field that already holds the saved value (a reused slot) needs no write.
            if (inp.value != null && _rmReplayValueMatches(inp.value, want)) { written << name; continue }
            next = name
            nextValue = want
            break
        }
        if (next != null) {
            def wr = writeST([unUsed: null], next, nextValue, next)
            if (!(wr instanceof Map) || wr.persisted != true) throw new IllegalStateException("the wizard did not accept ${next}=${nextValue} for the restored condition")
            written << next
            continue
        }
        if (inputs.any { it?.name?.toString() == "hasAll" }) {
            _rmClickAppButton(appId, "hasAll", null, "STPage", cache)
            _rmFetchConfigJson(appId, "STPage", cache)
            return newIdx
        }
        throw new IllegalStateException("the restored condition (from slot ${srcIdx}) could not be completed; STPage shows ${inputs.collect { it?.name }.findAll { it }.join(', ')}")
    }
    throw new IllegalStateException("the restored condition (from slot ${srcIdx}) did not complete within the wizard step limit")
}

private boolean _rmReplayValueMatches(Object current, Object want) {
    def norm = { o ->
        if (o instanceof Map) return (o as Map).keySet().collect { it?.toString() }.sort()
        if (o instanceof Collection) return (o as Collection).collect { it?.toString() }.sort()
        return [o?.toString()]
    }
    return norm(current) == norm(want)
}

// Device ids the snapshot's condition settings (for condIds) name that no longer exist on the hub.
List _rmExpressionDeadDevices(Map snapshot, List condIds) {
    def ids = (condIds ?: []).collect { it.toString() } as Set
    if (!ids) return []
    def settings = (snapshot?.configJson?.settings ?: [:]) as Map
    def recs = (snapshot?.statusJson?.appSettings ?: []).findAll { it instanceof Map }.collectEntries { [(it.name?.toString()): it] }
    def devices = [] as LinkedHashSet
    ((settings.keySet().collect { it.toString() }) + recs.keySet()).unique().each { String name ->
        // Condition settings end in _<id> (rDev_3); trigger settings (tDev3) share the digits but not the underscore.
        def m = name =~ /^[A-Za-z]+_(\d+)$/
        if (!m.matches() || !ids.contains((m[0] as List)[1].toString())) return
        def rec = recs.get(name)
        def v = settings.get(name)
        // A picker the status read does not list is known by its {id: label} value.
        if (!(rec ? _isDevicePickerType(rec.type?.toString()) : v instanceof Map)) return
        def list = (rec?.deviceIdsForDeviceList instanceof List && rec.deviceIdsForDeviceList) ? rec.deviceIdsForDeviceList : _devicePickerIds(v)
        (list instanceof List ? list : []).each { devices << it.toString() }
    }
    def cache = [:]
    return devices.findAll { _rmDeviceGone(it, cache) }.toList()
}

// Make the rule's Required Expression match a backup snapshot. Returns [:] when the snapshot carries
// no expression state (an older snapshot, a non-RM app) or neither side has an expression; else
// requiredExpressionRestored true|false, plus requiredExpressionRemoved (the snapshot had none),
// requiredExpressionError, preRestoreExpressionKept (a failed rebuild left the earlier expression),
// requiredExpressionPartial (a failed rebuild left part of the snapshot's expression live) and
// leftoverConditionIds.
Map _rmRestoreRequiredExpression(Integer appId, Map snapshot) {
    def appState = snapshot?.statusJson?.appState
    if (!(appState instanceof List)) return [:]
    def snapState = [:]
    appState.each { if (it instanceof Map && it.name != null) snapState.put(it.name.toString(), it.value) }
    def snapSettings = (snapshot?.configJson?.settings ?: [:]) as Map
    if (!snapState.containsKey("eval") && !snapSettings.containsKey("useST")) return [:]
    def snapTokens = (snapState.eval instanceof Map && (snapState.eval as Map)["0"] instanceof List) ? new ArrayList((snapState.eval as Map)["0"] as List) : []
    boolean snapHasRE = snapSettings.useST?.toString() == "true" && !snapTokens.isEmpty()
    def snapRendered = _rmRenderExpression(snapTokens, _rmConditionTexts(snapState))

    if (!snapHasRE) {
        // Nothing to rebuild; only a live expression the snapshot did not have needs removing.
        boolean liveHasRE
        try { liveHasRE = _rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage")) } catch (Exception e) {
            return [requiredExpressionRestored: false, requiredExpressionError: "the rule's Required Expression page could not be read after the restore (${e.message})"]
        }
        if (!liveHasRE) return [:]
        try {
            _rmTokClick(appId, "cancelST", "cancelST")
            _rmClickAppButton(appId, "updateRule")
            boolean gone = !_rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage"))
            return gone ? [requiredExpressionRestored: true, requiredExpressionRemoved: true] :
                [requiredExpressionRestored: false, requiredExpressionError: "the snapshot has no Required Expression but removing the live one did not take"]
        } catch (Exception e) {
            return [requiredExpressionRestored: false, requiredExpressionError: "removing the live Required Expression failed (${e.message})"]
        }
    }
    def liveState = _rmReadRuleState(appId)
    if (liveState == null) return [requiredExpressionRestored: false, requiredExpressionError: "the rule's expression state could not be read after the restore"]
    def liveTokens = (liveState.eval instanceof Map && (liveState.eval as Map)["0"] instanceof List) ? (liveState.eval as Map)["0"] as List : []
    // A condition naming a deleted device cannot be rebuilt (the wizard takes the dead id and the
    // condition never renders), so nothing is touched.
    def deadDevices = _rmExpressionDeadDevices(snapshot, _rmTokenConditionIds(snapTokens))
    if (deadDevices) {
        def out = [requiredExpressionRestored: false,
                   requiredExpressionError: "the backup's expression names device(s) ${deadDevices.join(', ')} that no longer exist, so it was not rebuilt; the rule's expression was left as it is".toString()]
        if (!liveTokens.isEmpty()) out.preRestoreExpressionKept = true
        return out
    }
    boolean liveCommitted
    try { liveCommitted = _rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage")) } catch (Exception e) {
        return [requiredExpressionRestored: false, requiredExpressionError: "the rule's Required Expression page could not be read after the restore (${e.message})"]
    }
    if (liveCommitted && _rmRenderExpression(liveTokens, _rmConditionTexts(liveState)) == snapRendered) {
        return [requiredExpressionRestored: true]
    }

    def cache = [:]
    def writeST = { Map params, String key, Object value, String label = null ->
        _rmWriteSubPageField(appId, "STPage", "mainPage", "name", 0, params, key, value, cache)
    }
    def hrefParams = [unUsed: null]
    // What the rule is committed to before the next step, so a failure trims back to it; the
    // conditions this rebuild added to the pool come out once that is confirmed.
    List baseTokens = liveCommitted ? new ArrayList(liveTokens) : []
    def poolBefore = _rmConditionTexts(liveState).keySet()
    try {
        int builtCount = 0
        int firstCond = snapTokens.findIndexOf { _rmTokenValue(it)?.isInteger() }
        int oldCount
        if (liveCommitted) {
            oldCount = liveTokens.size()
            _rmTokEnterEditor(appId, cache)
        } else {
            // No committed expression to edit: build the first condition with the new-expression
            // selector, commit it, then edit the rest in.
            oldCount = 0
            def w = writeST(hrefParams, "cond", "a", "cond")
            if (!(w instanceof Map) || w.persisted != true) throw new IllegalStateException("the new-expression selector did not open")
            def first = _rmReplayConditionSlot(appId, snapSettings, _rmTokenValue(snapTokens.get(firstCond)) as Integer, writeST, cache)
            writeST(hrefParams, "hasRule", "button", "hasRule")
            _rmTokClick(appId, "doneST", "doneST", cache)
            baseTokens = [first]
            _rmSubmitSubPageDone(appId, "STPage", "mainPage", "name", hrefParams, cache)
            _rmClickAppButton(appId, "updateRule")
            builtCount = 1
            if (snapTokens.size() > 1) _rmTokEnterEditor(appId, cache)
        }
        boolean appendTokens = liveCommitted || snapTokens.size() > 1
        if (appendTokens) {
            // Tokens before the first condition (a leading paren or NOT) go in front of it; the rest
            // append. With an old expression present, everything appends after it.
            def prefix = liveCommitted ? [] : (firstCond > 0 ? snapTokens[0..<firstCond] : [])
            def rest = liveCommitted ? snapTokens : snapTokens.subList(firstCond + 1, snapTokens.size())
            prefix.eachWithIndex { tok, i -> _rmTokInsert(appId, i, _rmTokenValue(tok), writeST, hrefParams, cache) }
            int position = oldCount + builtCount + prefix.size()
            rest.each { tok ->
                def v = _rmTokenValue(tok)
                if (v?.isInteger()) {
                    _rmTokInsert(appId, position, "*", writeST, hrefParams, cache)
                    _rmCacheInvalidate(cache, appId)
                    _rmReplayConditionSlot(appId, snapSettings, v as Integer, writeST, cache)
                } else {
                    _rmTokInsert(appId, position, v, writeST, hrefParams, cache)
                }
                position++
            }
            // The appended expression must read as the snapshot's before the old tokens go.
            def appendedState = _rmReadRuleState(appId)
            def appended = (appendedState?.eval instanceof Map && (appendedState.eval as Map)["0"] instanceof List) ? (appendedState.eval as Map)["0"] as List : null
            if (appended == null || appended.size() < oldCount) throw new IllegalStateException("the expression could not be read back after the rebuild")
            def appendedRendered = _rmRenderExpression(appended.drop(oldCount), _rmConditionTexts(appendedState))
            if (appendedRendered != snapRendered) {
                throw new IllegalStateException("the rebuilt expression reads '${appendedRendered.join(' ')}', not the snapshot's '${snapRendered.join(' ')}'")
            }
            oldCount.times { _rmTokClick(appId, "0", "deleteToken", cache) }
            _rmTokLeaveEditor(appId, cache)
            _rmClickAppButton(appId, "updateRule")
        }
        def after = _rmReadRuleState(appId)
        if (after == null) {
            return [requiredExpressionRestored: false, requiredExpressionError: "the rebuilt expression could not be read back to confirm it"]
        }
        def afterTokens = (after.eval instanceof Map && (after.eval as Map)["0"] instanceof List) ? (after.eval as Map)["0"] as List : []
        boolean committed = _rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage"))
        if (committed && _rmRenderExpression(afterTokens, _rmConditionTexts(after ?: [:])) == snapRendered) {
            return [requiredExpressionRestored: true]
        }
        throw new IllegalStateException("the rebuilt expression reads '${_rmRenderExpression(afterTokens, _rmConditionTexts(after ?: [:])).join(' ')}', not the snapshot's '${snapRendered.join(' ')}'")
    } catch (Exception e) {
        mcpLog("error", "rm-native", "restore: rebuilding the Required Expression of app ${appId} failed: ${e.message}")
        // A failure after the rebuild finished (a later click or a verify read) leaves the snapshot's
        // expression in place: finish it rather than undo it.
        try {
            def nowState = _rmReadRuleState(appId)
            def nowTokens = (nowState?.eval instanceof Map && (nowState.eval as Map)["0"] instanceof List) ? (nowState.eval as Map)["0"] as List : null
            if (nowTokens && _rmRenderExpression(nowTokens, _rmConditionTexts(nowState)) == snapRendered) {
                _rmTokLeaveEditor(appId)
                _rmClickAppButton(appId, "updateRule")
                if (_rmIsCommittedRETell(_rmCollectPageInputNames(appId, "STPage"))) return [requiredExpressionRestored: true]
            }
        } catch (Exception finishExc) {
            mcpLog("warn", "rm-native", "restore: finishing the rebuilt expression on app ${appId} failed (${finishExc.message})")
        }
        // Otherwise put back what was committed before the failure: the pre-restore expression, or
        // (no expression before) the first condition. The token editor sets any token order back,
        // including prefix tokens inserted in front of the base and old tokens already deleted.
        boolean trimmed = baseTokens.isEmpty()
        def keep = _rmTokenConditionIds(baseTokens)*.toString()
        def created = null
        def removed = []
        try {
            if (baseTokens.isEmpty()) {
                def names = _rmPageInputNames(_rmFetchConfigJson(appId, "STPage"))
                if (names.contains("cancelCapab")) _rmTokClick(appId, "cancelCapab", "cancelCapab")
                def nowTokens = _rmRequiredTokens(appId)
                trimmed = nowTokens != null && nowTokens.isEmpty()
            } else {
                trimmed = _rmTokSetExpression(appId, baseTokens).restored == true
            }
            def after = _rmReadRuleState(appId)
            if (after != null) created = (_rmConditionTexts(after).keySet() - poolBefore).findAll { !keep.contains(it) }.collect { it.isInteger() ? (it as Integer) : it }
            if (trimmed && created) removed = _rmDeleteExpressionConditions(appId, created)
        } catch (Exception cleanupExc) {
            mcpLog("error", "rm-native", "restore: backing out of the failed rebuild on app ${appId} failed (${cleanupExc.message})")
            trimmed = false
        }
        def out = [requiredExpressionRestored: false]
        String state
        if (liveCommitted) {
            out.preRestoreExpressionKept = trimmed
            state = trimmed ? "the pre-restore expression was left in place" : "the live expression may be partly rebuilt -- inspect it with hub_get_app_config"
        } else if (!baseTokens.isEmpty()) {
            out.requiredExpressionPartial = true
            state = trimmed ? "only the snapshot's first condition is committed -- finish the expression with a hub_set_rule 'required' change" :
                "part of the snapshot's expression is committed and the editor may be open -- inspect it with hub_get_app_config"
        } else {
            state = "no expression was committed, so the rule runs without its Required Expression (ungated) -- rebuild it with a hub_set_rule 'required' change"
        }
        def leftover = (created ?: []).findAll { !(removed*.toString()).contains(it.toString()) }
        if (leftover) out.leftoverConditionIds = leftover
        out.requiredExpressionError = "rebuilding the Required Expression failed (${e.message}); ${state}".toString()
        return out
    }
}

// The child apps and child devices of an app's page read, for a message; null when it has none.
private String _naChildren(Map read) {
    // A closure, so its literals count against its own class and not the app's.
    return { wrapped ->
        [childApps: 'child app(s)', childDevices: 'child device(s)'].collect { key, kind ->
            List rows = read.get(key) instanceof List ? read.get(key) : []
            rows ? "${rows.size()} ${kind}: ".toString() + _naRowNames(rows) : null
        }.findAll { it }.join('; ') ?: null
    }.call(null)
}

private String _naRowNames(List rows) {
    rows.take(20).collect { "${it.id} '${stripAppConfigHtml(it.label ?: it.name)}'" }.join(', ') + (rows.size() > 20 ? ' and more' : '')
}

def toolDeleteNativeApp(args) {
    return { wrapped ->
        if (args?.appId == null) throw new IllegalArgumentException("appId is required")
        def appId = normalizeRuleId(args.appId)
        // The call runs inside this app, so it cannot remove or clear it, from any token.
        if (_targetsThisApp([appId: appId])) {
            throw new IllegalArgumentException("hub_delete_native_app cannot target the MCP Rule Server app itself. Remove it or clear its state from its page under Apps in the hub's web UI.")
        }
        requireDestructiveConfirm(args?.confirm)
        boolean force = _booleanArg("force", args?.force)
        // An explicit null would otherwise read as omitted and delete the app the caller meant to keep.
        boolean stateOnly = _booleanArg("stateOnly", args.containsKey("stateOnly") && args.stateOnly == null ? "null" : args.stateOnly)
        if (stateOnly && force) throw new IllegalArgumentException("stateOnly keeps the app, so it cannot be combined with force")
        if (stateOnly) _requireUnprotectedAppMutation(appId, "clear the state of")
        else _requireUnprotectedAppDeletion(appId)

        // The hub deletes an app's child apps and devices with it, on either endpoint and without a word.
        String children = null
        String unread = null
        Map page = null
        if (!stateOnly) try {
            page = _rmFetchConfigJson(appId)
            children = _naChildren(page)
        } catch (Exception failed) { unread = failed.message ?: failed.toString() }
        if (children && !force) return [success: false, appId: appId, mode: "delete",
            error: "App ${appId} has ${children}. The hub would delete them with it, and the backup would not hold them.".toString(),
            note: "Nothing was deleted. Delete the child apps you may want back first, each with its own backup, or pass force=true to delete everything."]

        def backup
        try { backup = _rmBackupRuleSnapshot(appId, stateOnly ? "pre-clear-state" : (force ? "pre-forcedelete" : "pre-delete"), false, args.protectedBackupKey?.toString(), page) }
        catch (Exception backupErr) {
            Map unavailable = _itemBackupIndexUnavailableResult(backupErr)
            if (unavailable != null) return unavailable + [appId: appId]
            // A snapshot that could not be taken or verified (its settings unreadable, so a password could
            // not be told apart) is a runtime refusal: nothing was changed, and the caller gets the reason.
            if (backupErr instanceof IllegalStateException) return [success: false, appId: appId, error: backupErr.message?.toString(),
                note: "Nothing was ${stateOnly ? 'cleared' : 'deleted'}: the backup snapshot could not be taken. Check that hub_get_app_config(appId=${appId}), hub_list_backups and, for a Visual Rule, hub_get_visual_rule(ruleId=${appId}) answer, then retry.".toString()]
            throw backupErr
        }
        String noRestore = backup.rollbackScope?.toString()?.startsWith('This backup cannot restore') ? backup.rollbackScope : null
        // After the backup, whose own refusal names an app that is missing or broken.
        if (unread && !force) return [success: false, appId: appId, mode: "delete", backup: backup,
            error: "Whether app ${appId} has child apps or child devices could not be read: ${unread}".toString(),
            note: "Nothing was deleted, because the hub would delete them with it. Retry, or pass force=true to delete the app with anything under it."]

        try {
            if (stateOnly) {
                def app = getAppByAppId(appId as Long)
                def appType = app?.appType
                // The hub checks no document of a disabled rule, so a clear could lose one that it would then refuse.
                boolean unchecked = backup.rollbackScope?.toString()?.contains('could not check its document')
                if (noRestore || unchecked) return [success: false, appId: appId, mode: "clearState", backup: backup,
                    error: "Visual Rule ${appId} was not cleared, because its state might not come back. ${backup.rollbackScope}".toString(),
                    note: ("Nothing was cleared. " + (unchecked ? "Enable a disabled rule first with hub_set_app_disabled(disabled=false), or retry" : "Read the rule with hub_get_visual_rule(ruleId=${appId})") + "; to remove it, delete it.").toString()]
                // Without an export only an in-place restore brings the state back, and that refuses an unfinished rule.
                if (backup.inPlaceOnly) {
                    Map live = _nrState(appId as Long)
                    List open = _ndStructuralIssues(live, _nrHandle(appId as Long).getSetting('useST') == true) + _nmValidateStructure(appId as Long, live).structuralIssues
                    if (open) return [success: false, appId: appId, mode: "clearState", backup: backup,
                        error: "Rule ${appId} is unfinished (${open.join('; ')}), so its backup could not bring the state back".toString(),
                        note: "Nothing was cleared. Finish the rule in the hub UI or with hub_set_rule first, or delete it.".toString()]
                }
                // The hub answers HTTP 200 with plain text either way.
                String answer = null
                Exception lost = null
                // A form page opened before the clear shows the old state.
                _nfForgetApp(appId, true)
                try { answer = hubInternalGet("/installedapp/deleteState/${appId}")?.toString()?.trim() } catch (Exception failed) { lost = failed }
                if (answer != 'state deleted') {
                    mcpLogError("rm-native", "hub_delete_native_app: clearing the state of app ${appId} was not confirmed (answer: ${answer?.take(200)})", lost)
                    return [success: false, appId: appId, mode: "clearState", hubMessage: answer, backup: backup,
                        error: "The hub did not confirm that it cleared the state of app ${appId}${lost ? ": ${lost.message ?: lost}" : ''}".toString(),
                        note: "The state may or may not be cleared. Read appState with hub_get_app_config(appId=${appId}, includeStatus=true) before you retry.".toString()]
                }
                String enableFirst = app?.disabled == true ? " The rule is disabled: enable it with hub_set_app_disabled(disabled=false) before the restore, then disable it again." : ""
                return [success: true, appId: appId, mode: "clearState", backup: backup,
                    note: "The app's stored state was cleared; the app and its settings were kept. " + (_rmIsEditableRuleType(appType?.namespace, appType?.name) ?
                        "hub_restore_backup with backup.backupKey brings the state back." + enableFirst + (backup.inPlaceOnly ? "" : " If it refuses because the rule was left unfinished, delete the rule and restore again: it comes back under a new id.") :
                        _rmIsVisualRuleType(appType?.namespace, appType?.name) ? "hub_restore_backup with backup.backupKey brings the rule's definition back." :
                        "A restore of this app puts back its settings only, not the cleared state; the backup file keeps a copy of that state to read.")]
            }
            if (force) {
                _rmForceDeleteApp(appId)
            } else {
                def resp = _rmSoftDeleteApp(appId)
                // Soft delete returns {success: bool, message: ...} when it parses.
                if (resp?.success == false) {
                    return [
                        success: false,
                        appId: appId,
                        mode: "delete",
                        error: "The hub refused to delete app ${appId}: ${resp.message ?: 'it gave no reason'}".toString(),
                        hubMessage: resp?.message,
                        backup: backup,
                        note: "Nothing was deleted. Check the hub's reason first; force=true deletes the app regardless."
                    ]
                }
            }
            // Either endpoint can answer without having deleted anything.
            if (getAppByAppId(appId as Long) != null) return [success: false, appId: appId, mode: force ? "forcedelete" : "delete", backup: backup,
                error: "The hub accepted the delete of app ${appId}, but the app still exists".toString(),
                note: "${children || unread ? 'Its child apps or devices may be gone. ' : ''}Check it with hub_get_app_config(appId=${appId}) before retrying${force ? '' : '; force=true deletes the app regardless'}. The backup is kept.".toString()]
            return [
                success: true,
                appId: appId,
                mode: force ? "forcedelete" : "delete",
                backup: backup,
                note: ((force ? "App force-deleted. " : "App deleted. ") + (children ? "Deleted with it, and not in this backup: ${children}. " : unread ? "Its child apps and devices could not be listed first (${unread}); any it had are deleted too. " : "") + (backup.roomConfigSkipped ? "hub_restore_backup cannot turn its room on again, because its room settings could not be read (${backup.roomConfigSkipped}): use hub_set_native_app(operation:'config', args:{roomId, config:{enabled:true}}), with the settings hub_get_backup shows." :
                    backup.settingsOnly ? "hub_restore_backup cannot create this app type again: add it again (a built-in app with hub_set_native_app(operation:'create', args:{appType}), a user app with hub_create_app), then set its settings from the backup (hub_get_backup shows them)." :
                    noRestore ?:
                    "To restore, call hub_restore_backup with backupKey='${backup.backupKey}' (the app comes back under a new id)." +
                        (backup.nativeExportSkipped ? " The backup holds the rule's settings but no full copy (${backup.nativeExportSkipped}), so check the triggers and actions of what comes back." : "")) + (noRestore ? "" : _rmRetentionSuffix(backup))).toString()
            ]
        } catch (Exception e) {
            mcpLogError("rm-native", "hub_delete_native_app failed for app ${appId}", e)
            // Every failure of the clear itself is answered above, so this one came before it.
            if (stateOnly) return [success: false, appId: appId, mode: "clearState", error: e.message ?: e.toString(), backup: backup,
                note: "Nothing was cleared. Check the hub with hub_get_info, then retry."]
            return [
                success: false,
                appId: appId,
                error: e.message ?: e.toString(),
                backup: backup,
                note: "The delete may have landed. Check hub_list_apps(scope:'instances') before retrying; the backup is kept either way."
            ]
        }
    }.call(null)
}

// hub_get_rule. A Rule Machine 5.1 rule or Button Rule returns the document hub_set_rule reads, with its
// local variables, and a Basic Rule its settings; any other app returns its health alone.
def toolGetNativeRule(args) {
    def raw = args?.ruleId
    if (raw == null) throw new IllegalArgumentException("ruleId is required")
    Long id = normalizeRuleId(raw) as Long
    Map docArgs = [ruleId: id, localVariables: true]
    ['sections', 'cursor', 'limit'].each { key -> if (args.containsKey(key)) docArgs.put(key, args.get(key)) }
    Map read = _ndDocumentArgs(docArgs, ['actions', 'conditions', 'triggers', 'expressions', 'settings', 'localVariables'], 'hub_get_rule')
    def target
    try { target = getAppByAppId(id) }
    catch (Exception lookup) {
        mcpLogError("rm-native", "hub_get_rule lookup failed for app ${id}", lookup)
        String why = lookup.message ?: lookup.toString()
        String retry = "The read does not open the rule's page or change its configuration, so retrying once is safe. If it fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules')."
        // The health check takes the app's type from its App Status page when the lookup fails, so it can still answer.
        Map health = _rmCheckRuleHealth(id as Integer)
        if (health.unreadable == true) return [success: false, ruleId: id, error: "Rule ${id} could not be read: ${why}".toString(), note: retry]
        String unread = "Rule ${id} could not be identified (${why}), so its document and local variables were not read; its health was read without it.".toString()
        // A requested section that did not come back is a failed read; a health-only read (sections:[]) still succeeded.
        if (read.sections) return [success: false, health: health, ruleId: id, error: unread, localVariables: null, note: retry]
        return [health: health, ruleId: id, localVariables: null, documentError: unread, note: retry]
    }
    if (target == null) throw new IllegalArgumentException(_rmMissingAppText(id))
    String typeName = target.appType?.name?.toString()
    def namespace = target.appType?.namespace
    if (_rmIsEditableRuleType(namespace, typeName)) return toolGetRuleDocument(docArgs)
    boolean basicRule = _classicAppFormat(namespace, typeName) == 'basic-rule'
    // A Basic Rule's settings are short and come back whole, so there is nothing to page.
    if (basicRule && read.paged) throw new IllegalArgumentException("A Basic Rule's settings are returned whole; omit cursor and limit.")
    Map result = [health: _rmCheckRuleHealth(id as Integer), ruleId: id, localVariables: null]
    if (basicRule) {
        if ('settings' in read.sections) {
            try { result.settings = _ndSettings(id) }
            catch (Exception settingsFailure) {
                // A requested section that did not come back is a failed read, as on the Rule Machine path; the health stays.
                String why = (settingsFailure.message ?: settingsFailure.toString()).toString()
                return [success: false, health: result.health, ruleId: id, settings: null, settingsError: why, localVariables: null,
                        error: "Rule ${id} could not be read: ${why}".toString(),
                        note: "The read does not open the rule's page or change its configuration, so retrying once is safe. If it fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
            }
        }
        return result
    }
    result.note = _rmIsVisualRuleType(namespace, typeName) ? (typeName == "Visual Rule Builder 1.0" ? "This rule returns its health alone." : "A Visual Rule's definition is read with hub_get_visual_rule.") :
        (_rmIsRuleAppType(namespace, typeName) ? "Only a Rule Machine 5.1 rule or Button Rule has a document; this rule returns its health alone. Read its configuration with hub_get_app_config(includeStatus: true)." :
            "hub_get_rule reads Rule Machine rules, Button Rules and Basic Rules; for this app it returns its health alone. Read its configuration and App Status with hub_get_app_config(includeStatus: true).")
    result
}

// A local variable named like a credential (doorCode, alarmPin) reads with its value hidden, as settings do.
Map _rmPublicLocalVariable(String name, Map row) {
    Map result = [name: name, type: row?.type, value: row?.value]
    if (_appConfigMasksSetting(name, row?.type == 'boolean' ? 'bool' : 'text', row?.value)) { result.value = null; result.redacted = true }
    // A {name, value} row: the token pass keys on map keys, so it never sees a local named accessToken.
    else if (_redactsAccessTokens() && name ==~ /(?i)access_?token/ && row?.value instanceof CharSequence) { result.value = _accessTokenRedactedMarker(); result.redacted = true }
    // A string local can hold a URL, whose secret query value or password is masked as in the rule's settings; the
    // rest of the value stays, so redacted marks it as unfit to write back.
    else if (row?.value instanceof CharSequence) {
        result.value = _ruleSecretsMasked(row.value, [names: [], codes: []])
        // The result-wide token pass would mask an access_token= in the URL only after this comparison, so it is masked here first.
        if (_redactsAccessTokens()) result.value = _redactAccessTokens(result.value)
        if (result.value?.toString() != row.value.toString()) result.redacted = true
    }
    result
}

// ==================== PER-TOOL METADATA (issue #209) ====================


private boolean _rmReusableBackupFileMatches(Map entry, Integer ruleId) {
    def fileName = entry?.fileName?.toString()
    if (!fileName) return false
    try {
        def bytes = null
        // One retry: a transient File Manager read hiccup must not be mistaken for a
        // deleted backup -- the discard path unlinks the manifest handle for good.
        for (int attempt = 0; attempt < 2; attempt++) {
            try { bytes = downloadHubFile(fileName) } catch (Exception readErr) {
                bytes = null
                if (attempt == 1) mcpLog("debug", "rm-native", "Backup file '${fileName}' could not be read on retry: ${readErr.message}")
            }
            if (bytes != null && bytes.length > 0) break
            if (attempt == 0) pauseExecution(300L)
        }
        if (bytes == null || bytes.length == 0) return false
        if (entry.sourceLength != null && (entry.sourceLength as Long) != bytes.length) return false
        def snapshot = new groovy.json.JsonSlurper().parseText(new String(bytes, "UTF-8"))
        if (!(snapshot instanceof Map)) return false
        def snapshotId = snapshot.appId != null ? snapshot.appId : snapshot.ruleId
        if (snapshotId?.toString() != ruleId?.toString()) return false
        if (snapshot.schemaVersion != 1) return false
        def appType = snapshot.appType?.toString() ?: "rule_machine"
        if (appType == "visual_rule") {
            if (snapshot.vrbGraphEmpty == true) return true
            if (snapshot.vrbRuleJson) {
                try {
                    return new groovy.json.JsonSlurper().parseText(snapshot.vrbRuleJson.toString()) instanceof Map
                } catch (Exception ignored) {
                    return false
                }
            }
            return false
        }
        // Classic restore replays configJson.settings. Requiring the explicit
        // Map distinguishes a legitimately empty rule from a truncated JSON
        // object that restore would otherwise treat as an empty successful replay.
        return snapshot.configJson instanceof Map && snapshot.configJson.settings instanceof Map
    } catch (Exception ignored) {
        return false
    }
}


// An app's File Manager baseline. A reused one keeps the reason it was first taken under.
Map _rmBackupBeforeEdit(Integer appId, String reason, String activePage = null, String protectedKey = null) {
    Map reused = _withBackupLock("app ${appId} baseline (${reason})") { _rmBackupBeforeEditLocked(appId, reason, protectedKey) }
    _rmAppBackup(reused ?: _rmBackupRuleSnapshot(appId, reason, false, protectedKey, activePage), appId)
}


private Map _rmBackupBeforeEditLocked(Integer appId, String reason, String protectedKey) {
    if (_effectiveBackupSetting('backupEveryRuleWrite') == 'true') return null

    def mfst = _itemBackupManifest()
    def recent = _rmRecentRuleBackup(mfst, appId, now())
    // Checked before any manifest repair or unlink, so the refusal's "Nothing was changed" holds.
    if (recent != null && getAppByAppId(appId as Long) == null) {
        throw new IllegalArgumentException("No rule/app with id ${appId} exists on this hub. Nothing was changed. Use hub_list_rules for valid ids. See hub_get_tool_guide(section='builtin_app_tools_crud').")
    }

    boolean staleRecent = recent != null && !_rmReusableBackupFileMatches(recent.value as Map, appId)
    if (staleRecent) {
        def staleFile = recent.value?.fileName?.toString()
        mcpLog("warn", "rm-native", "Recent backup ${recent.key} for app ${appId} is missing or does not match its manifest; discarding the stale handle and taking a fresh baseline")
        try { unlinkItemBackupManifestFile(staleFile, recent.key?.toString()) }
        catch (Exception unlinkErr) { mcpLog("warn", "rm-native", "Could not unlink the stale backup handle ${recent.key} for app ${appId}: ${unlinkErr.message}; a fresh baseline is taken but the stale entry remains in the manifest") }
        recent = null
    }

    if (recent != null) {
        // Repair only a validated handle: trimming to protect a handle that is then
        // discarded would evict one live rollback point for nothing.
        _repairItemBackupRetention(mfst, recent.key.toString(), recent.value as Map, [protectedKey])
        mcpLog("info", "rm-native", "Reusing recent backup ${recent.key} for app ${appId} (${reason}); restoring it reverts every edit since ${formatTimestamp(recent.value.timestamp as Long)}")
        return [backupKey: recent.key, baselineReused: true] + new LinkedHashMap(recent.value as Map)
    }

    return null
}


private List _naOperations() { ['create', 'update', 'form', 'group', 'set_type', 'config'] }

private Map _naOperationSchema(String operation) {
    if (operation == 'create') return [type: 'object', additionalProperties: false, properties: [
        appType: [type: 'string', minLength: 1], childType: [type: 'string', minLength: 1], parentId: [type: 'integer', minimum: 1], name: [type: 'string', minLength: 1, maxLength: 200], fields: [type: 'object'],
        controllerId: [type: 'integer', minimum: 1], buttonNumber: [type: 'integer', minimum: 1],
        event: [type: 'string', enum: ['pushed', 'held', 'doubleTapped', 'released']]]]
    if (operation == 'update') return [type: 'object', additionalProperties: false, properties: [fields: [type: 'object'], page: [type: 'string']], required: ['fields']]
    if (operation == 'form') return _ndOperationSchema('form')
    if (operation == 'group') return [type: 'object', additionalProperties: false, properties: [groups: [type: 'array', items: [type: 'object', additionalProperties: false,
        properties: [id: [type: 'integer'], name: [type: 'string'], appIds: [type: 'array', items: [type: 'integer']]], required: ['name', 'appIds']]]], required: ['groups']]
    if (operation == 'set_type') return [type: 'object', additionalProperties: false, properties: [appTypeId: [type: 'integer', minimum: 1]], required: ['appTypeId']]
    if (operation == 'config') return [type: 'object', additionalProperties: false, properties: [config: [type: 'object'], roomId: [type: 'integer', minimum: 1]], required: ['config']]
    throw new IllegalArgumentException("Unknown native app operation; use ${_naOperations().join(', ')}".toString())
}

Map toolSetNativeApp(Map request) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
    if (request.containsKey('confirm') && !(request.confirm instanceof Boolean)) throw new IllegalArgumentException('confirm must be boolean')
    if (request.containsKey('appId')) _ndValidateSchema(request.appId, [type: 'integer', minimum: 1], 'appId', true)
    if (request.containsKey('args') && !(request.args instanceof Map)) throw new IllegalArgumentException('args must be an object')
    if (!request.containsKey('operation')) {
        if (request.args) throw new IllegalArgumentException('Choose an operation before supplying args')
        return [operations: _naOperations(), usage: 'Choose operation for its schema. Writes return schema until confirm=true. See set_native_app_reference.']
    }
    if (!(request.operation instanceof String)) throw new IllegalArgumentException('operation must be a string')
    String operation = request.operation
    Map schema = _naOperationSchema(operation)
    Map arguments = request.args ?: [:]
    if (operation == 'create' && arguments.appType == 'Visual Rules Builder') throw new IllegalArgumentException('Visual Rules Builder rules are not classic apps; create them with hub_set_visual_rule')
    boolean execute = request.confirm == true
    _ndValidateSchema(arguments, schema, 'args', execute)
    if (operation == 'create' && request.containsKey('appId')) throw new IllegalArgumentException('create takes no appId; the new app id is returned')
    // It swaps the code an app runs, so it stays with the main token as the code tools do (_ungrantableToolNames).
    if (operation == 'set_type' && callerClient != null) throw new IllegalArgumentException('set_type needs the main access token: a per-client token cannot change the code an app runs. Nothing was changed.')
    if (operation == 'set_type' && _targetsThisApp(request)) throw new IllegalArgumentException('set_type cannot target the MCP Rule Server app itself')
    if (!execute) {
        Map properties = [operation: [type: 'string', enum: [operation]], args: schema, confirm: [type: 'boolean'], bestPracticeKey: [type: 'string']]
        List required = ['operation', 'args', 'confirm']
        if (operation != 'create') properties.appId = [type: 'integer', minimum: 1]
        // config names its target by appId or by args.roomId.
        if (!(operation in ['create', 'config'])) required << 'appId'
        return (operation == 'create' ? [appTypes: _addableParentTypes(_parentAppCatalog())] : [:]) + [operation: operation, confirmRequired: true, inputSchema: [type: 'object', additionalProperties: false, properties: properties, required: required],
            usage: 'Supply these arguments with confirm=true and a recent backup to execute. See set_native_app_reference.']
    }
    if (operation == 'config') {
        if (request.containsKey('appId') == arguments.containsKey('roomId')) throw new IllegalArgumentException("config takes either appId (a Climate Scheduler) or args.roomId (a room's Room Occupancy Lighting), and not both")
        if (!arguments.config) throw new IllegalArgumentException('config must name at least one setting')
        requireDestructiveConfirm(true)
        return _naFit(arguments.containsKey('roomId') ? _naRoomConfig(arguments.roomId, arguments.config) : _naClimateConfig(request.appId.toString().toLong(), arguments.config))
    }
    if (operation != 'create' && !request.containsKey('appId')) throw new IllegalArgumentException('appId is required')
    if (operation == 'form') return toolCallAppForm(arguments + [appId: request.appId, confirm: true], 'hub_set_native_app')
    if (operation == 'create') {
        _naValidateCreate(arguments)
        requireDestructiveConfirm(true)
        return _naFit(arguments.containsKey('controllerId') ? _naCreateButtonRule(arguments) : _naCreate(arguments))
    }
    if (operation == 'update') _naValidateUpdate(arguments)
    requireDestructiveConfirm(true)
    Long id = request.appId.toString().toLong()
    if (operation == 'group') return _naFit(_naGroup(id, arguments.groups))
    if (operation == 'set_type') return _naFit(_naSetType(id, arguments.appTypeId.toString().toLong()))
    return _naFit(_naUpdate(id, arguments))
    }.call(null)
}

// Past the response limit, a create or update reply gives its page's defaults reports as counts and a config reply
// drops previousConfig, rather than losing the whole reply. Measured after access-token redaction, as sent.
private Map _naFit(Map result) {
    Map sent = _redactsAccessTokens() ? _redactAccessTokens(result) : result
    if (_toolResultEnvelopeBytes(sent) <= _responseSizeLimitBytes() - 2048) return sent
    // A room turned off answers an empty config, and previousConfig then shows its settings in the reply itself: keep it.
    if (sent.previousConfig && sent.config != [:]) return sent.findAll { key, value -> key != 'previousConfig' } + [note: "${sent.note ? sent.note + ' ' : ''}previousConfig was left out to fit the response limit.".toString()]
    _nfCountDefaults(sent)
}

private void _naValidateCreate(Map args) {
    List buttonKeys = ['controllerId', 'buttonNumber', 'event']
    if (buttonKeys.any { args.containsKey(it) }) {
        List missing = buttonKeys.findAll { !args.containsKey(it) }
        if (missing) throw new IllegalArgumentException("A Button Rule requires ${missing.join(', ')}".toString())
        List extra = args*.key - buttonKeys
        if (extra) throw new IllegalArgumentException("A Button Rule takes no ${extra.join(' or ')}: it is created through its Button Controller, then edited with hub_set_rule".toString())
        return
    }
    if (!args.containsKey('appType')) throw new IllegalArgumentException("create requires appType, a parent app's name from appTypes in this operation's schema; or controllerId, buttonNumber and event for a Button Rule")
    if (args.containsKey('fields') && !args.get('fields')) throw new IllegalArgumentException('fields must name at least one input; omit it to create the app with its page defaults')
}

private void _naValidateUpdate(Map args) {
    if (!args.get('fields')) throw new IllegalArgumentException('update requires at least one field')
    if (args.page != null && !(args.page ==~ /[A-Za-z_][A-Za-z0-9_.-]*/)) throw new IllegalArgumentException('page must be a native page name (letters, digits, underscore, dot or hyphen) from page.hrefs in hub_get_app_config.')
}

// The page's own Done as the browser posts it: _action_update on a page that installs the app,
// _action_previous on a sub-page, _action_done on a page naming both a next and a done page.
// Null when the page renders no Done.
private String _naDone(Map context) { ['_action_update|Done|', '_action_previous|Done|', '_action_done|Done|'].find { context.controls.containsKey(it) } }

// Sets the fields and presses the page's Done as the browser does. A submitOnChange input posts the
// page as soon as it changes, and the Done is pressed on the page that post renders, so the inputs it
// reveals save their defaults too. The fields were already checked against the first page.
// committed: the hub accepted the page's install Done, which it answers with a location; a page it
// renders again instead means the app's update did not run. posted and rejected collect the defaults reports of each
// post as it returns, so a caller still has them when a later step throws. labelSeen gets the label check of a mode
// write before the Done is sent, and a page error the save went past, for the caller's reply.
Map _naSave(Long id, Map context, Map supplied, String from, boolean existing, List posted, List rejected, Map labelSeen) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map label = [:]
        Map page = context
        Map pending = supplied
        boolean changed = false
        List revealing = supplied.keySet().findAll { context.get('fields').get(it)?.submitOnChange }.collect { it.toString() }
        if (_naDone(context) && revealing) {
            Map change = _nfPrepare(id, page, pending, null, 'hub_set_native_app') + [labelSeen: labelSeen]
            Map answer
            try { answer = _nfRun(id, change, posted, rejected) }
            catch (Exception broken) {
                // The hub saved the fields and an update's Done still runs, as in the browser. The page that failed shows no
                // Done, so the first page's is sent, without its fields: they hold the values from before the save.
                // Nothing is checked again: the save can have removed a device the fields name.
                if (!existing || !change.posted) throw broken
                _nfPageError(id, broken, change)
                Map finish = change + [control: context.controls.get(_naDone(context)), body: [:] + change.envelope, relabel: null, defaults: [], rejected: [], posted: false]
                answer = _nfRun(id, finish, posted, rejected)
                return [answer: answer, done: _naDone(context), page: context.page.name?.toString(), committed: _naDone(context) == '_action_update|Done|' && answer.model?.location != null,
                        wrote: true] + labelSeen.findAll { k, v -> k in ['labelRestored', 'labelLost'] }
            }
            label = answer.findAll { k, v -> k in ['labelRestored', 'labelLost'] }
            changed = true
            page = _nfContext(id, answer.model, from, context.lock)
            pending = [:]
        }
        String done = _naDone(page)
        Map plan
        try { plan = _nfPrepare(id, page, pending, done, 'hub_set_native_app') }
        catch (IllegalArgumentException refused) {
            if (!changed) throw refused
            if (!existing) throw new IllegalArgumentException("The first page accepted ${revealing.join(', ')}, but the page that save rendered needs more before its Done (${refused.message})".toString())
            throw new IllegalArgumentException("${supplied.keySet().join(', ')} saved, but the page that save rendered refused its Done (${refused.message}); its Done was not pressed. Set what it now asks for in another call.".toString())
        }
        Map answer = (pending || done) ? _nfRun(id, plan + [labelSeen: labelSeen], posted, rejected) : null
        if (answer?.labelRestored || answer?.labelLost) label = answer.findAll { k, v -> k in ['labelRestored', 'labelLost'] }
        [answer: answer, done: done, page: page.page.name?.toString(), committed: done == '_action_update|Done|' && answer?.model?.location != null,
         wrote: changed || answer?.posted == true] + label
    }.call(null)
}

// Folds the label repair of a mode write into a create or update result.
private void _naLabelResult(Map result, Map saved, List notes, Map seen) {
    if (seen.pageError) notes << seen.pageError
    if (saved.labelRestored) {
        result.labelRestored = true
        notes << _nfLabelRestoredNote()
    }
    if (!saved.labelLost) return
    result.success = false
    result.fieldsNotLanded = ((result.fieldsNotLanded ?: []) + ['label']).unique()
    result.fieldsApplied = result.fieldsApplied - ['label']
    result.error = ([result.error, _nfLabelLostError(saved.labelLost)] - null).join(' ')
}

// A create or update that failed after its mode write keeps that write's label check, as a form failure does.
private Map _naFailureLabel(Map failed, Map seen) {
    Map labelled = _nfLabelReport(seen)
    if (labelled.error) failed.error = ([failed.error, labelled.error] - null).join(' ')
    String note = ([labelled.note, seen.pageError] - null).join(' ')
    if (note) failed.note = "${note} ${failed.note}".toString()
    failed + labelled.findAll { k, v -> k in ['fieldsNotLanded', 'labelRestored'] }
}

// A written value as the hub stores it: device ids, sorted lists, and the browser's text cleanup.
private Object _naComparable(Map field, Object value, boolean written) {
    if (value == null || value == '' || (value instanceof Collection && value.isEmpty())) return null
    if (field.device) return (value instanceof Map ? value.keySet().toList() : (value instanceof List ? value : [value])).collect { it.toString() }.sort()
    // A single value is compared as the page post sends it: text loses its markup there.
    try { return _nrComparableSetting(field.type, written && !field.multiple ? _nfValue(field, value) : value) }
    catch (Exception unreadable) {
        mcpLog('debug', 'rm-native', "hub_set_native_app read-back: ${field.name} compared as text (${unreadable.message})")
        return value instanceof List ? value.collect { it.toString() }.sort() : value.toString()
    }
}

// Reads the app back once after its Done and names every written field whose stored value differs.
// A password is compared with the written value in process and never returned. A field that the same page no
// longer renders and the app did not store was consumed by the page's own code (a table editor's row
// picker adds the row and drops the input), so it is reported as consumed, not as lost.
private Map _naReadBack(Long id, Map page, Map written, String pageName = null) {
    Map model = pageName ? _nfPage(id, pageName) : _nfPage(id)
    Map stored = model.settings instanceof Map ? model.settings : [:]
    List notLanded = written.keySet().findAll { name ->
        Map field = page.get('fields').get(name)
        def value = field.appField ? _nfAppValue(model, field.name == 'mode[mode]') : stored.get(name)
        _naComparable(field, value, false) != _naComparable(field, written.get(name), true)
    }.collect { it.toString() }
    Map rendered = null
    if (notLanded) {
        try { rendered = _nfContext(id, model) }
        catch (IllegalStateException unreadable) { mcpLog('debug', 'rm-native', "hub_set_native_app read-back: page of app ${id} not parsed (${unreadable.message})") }
    }
    List consumed = rendered?.page?.name?.toString() == page.page.name?.toString() ? notLanded.findAll { name ->
        Map field = page.get('fields').get(name)
        !field.appField && !rendered.get('fields').containsKey(name) && _naComparable(field, stored.get(name), false) == null
    } : []
    [model: model, notLanded: notLanded - consumed, consumed: consumed]
}

private String _naConsumedNote(List consumed) {
    "The app handled the value written for ${consumed.join(', ')} in its own code instead of storing it; read the page with hub_get_app_config or operation:'form' to see the effect."
}

// Whether a page render failed because the hub has no such app or page: the HTTP status the exception
// carries, else the status code in its message.
private boolean _naNotFound(Exception failure) {
    Integer status = null
    try { status = failure.response?.status as Integer } catch (Exception ignored) { status = null }
    status != null ? status in [404, 410] : failure.message?.contains('404') == true
}

// Removes an app this call added but did not finish; returns null once the hub no longer has it.
private String _naRemoveUnfinished(Long id) {
    String failure = null
    try {
        // The app is new, so the policy list is the whole check.
        _requireUnprotectedAppMutation(id, 'delete')
        _rmForceDeleteApp(id.toInteger())
        // The force delete counts any answer below 400 as success, a missing one included.
        if (getAppByAppId(id) != null) failure = 'the app still exists after its force delete'
    } catch (Exception error) { failure = (error.message ?: error.toString()).toString() }
    if (failure) mcpLog('warn', 'rm-native', "Removing unfinished app ${id} failed: ${failure}")
    failure
}

// A create refused once its child exists: the hub was already written, so the refusal is a result
// and the child is removed.
// report: the defaults reports of the app's posts, returned only when the app could not be removed.
private Map _naRefusedCreate(String type, Long childId, String message, String guide, String advice = null, String note = null, Map report = [:], String pageError = null) {
    if (pageError) guide = " ${pageError}${guide}".toString()
    String reason = message?.toString()?.replaceFirst(/\.?$/, '.')
    String cleanup = _naRemoveUnfinished(childId)
    if (cleanup == null) return [success: false, appType: type, error: "${reason} The new app was removed, so no ${type} was created${advice ? '; ' + advice : ''}.".toString(),
        note: "${note ?: 'Correct the arguments and create again.'}${guide}".toString()]
    [success: false, appType: type, appId: childId, error: "${reason} Removing the unfinished app then failed: ${cleanup}".toString(),
     note: "Delete app ${childId} with hub_delete_native_app before creating again.${guide}".toString()] + report
}

// Another form operation holds the app or this caller: nothing was read or written.
private Map _naBusy(IllegalStateException busy, Map target, String guide) {
    [success: false] + target + [error: busy.message, note: "Wait for the running form operation to finish, then retry.${guide}".toString()]
}

// A create that failed takes the parent it added off the hub again, unless an app is left under it.
private Map _naCreate(Map args) {
    Map found = [:]
    Map result = _naCreateChild(args, found)
    if (!found.added || result.success != false || getChildAppsByParentId(found.id as Long)) return result
    String left = _naRemoveUnfinished(found.id as Long)
    result.error = "${result.error.replaceFirst(/\.?$/, '.')} ${args.appType} was added to the hub for this${left ? " as app ${found.id} and could not be removed: ${left}" : ', and removed again'}.".toString()
    result
}

// What the browser does from Apps: the parent's create control, the new app's first page, then its Done. found gets
// the parent's id, and added while _naCreate must take that parent off again after a failure.
private Map _naCreateChild(Map args, Map found) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        String parentType = args.appType, type = args.childType ?: parentType
        if (parentType == 'Room Occupancy Lighting Parent') throw new IllegalArgumentException("Room Occupancy Lighting is turned on per room: use operation:'config' with args:{roomId, config:{enabled:true}}. Nothing was created.")
        String name = args.name?.toString()?.trim() ?: null
        String twice = name && args.get('fields') instanceof Map ? ['origLabel', 'name', 'label'].find { args.get('fields').containsKey(it) } : null
        if (twice) throw new IllegalArgumentException("Pass the label once, as name or as fields.${twice}".toString())
        Long wantedParent = args.parentId == null ? null : args.parentId.toString().toLong()
        found.putAll(_discoverParentAppId(parentType, wantedParent, wantedParent != null))
        Long parentId = found.id as Long
        _requireUnprotectedAppMutation(parentId, 'create a child app under')
        String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
        try { _nfAcquire(parentId) }
        catch (IllegalStateException busy) { return _naBusy(busy, [appType: type], guide) }
        Long childId = null
        boolean createSent = false
        try {
            Map child = null
            Map supplied = new LinkedHashMap(args.get('fields') ?: [:])
            try {
                Map parent = _nfContext(parentId, _nfPage(parentId))
                List offers = parent.controls.values().findAll { it.kind == 'create_child' }
                // An app that makes no child apps is itself the app asked for, and this call has just added it.
                boolean single = !offers && !args.childType && found.added
                if (found.refused && !single) return [success: false, appType: parentType, error: "The hub did not install ${parentType}: ${found.refused}".toString(), note: "Nothing was created.${guide}".toString()]
                Map create = args.childType || offers.size() != 1 ? offers.find { it.value == args.childType } : offers[0]
                if (!create && !single) {
                    if (!offers && !args.childType) return [success: false, appType: parentType, error: "${parentType} is installed already, as app ${parentId}, and creates no child apps. Nothing was created.".toString(),
                            note: "Change it with hub_set_native_app(operation:'${parentType == 'Climate scheduler' ? 'config' : 'update'}', appId:${parentId}).${guide}".toString()]
                    // The parent may have been installed for this call, so the refusal is a result.
                    return [success: false, appType: parentType, error: "The ${parentType} page creates ${offers ? offers*.value.join(', ') + '; pass one as childType' : 'no child apps'}. Nothing was created.".toString(),
                            note: "Without confirm, create lists the app types the hub can add in appTypes.${guide}".toString()] + (offers ? [childTypes: offers*.value] : [:])
                }
                Map made = [:]
                if (single) {
                    found.added = false
                    childId = parentId
                    child = parent
                } else {
                    type = create.value
                    Map plan = _nfPrepare(parentId, parent, [:], create.controlId, 'hub_set_native_app')
                    createSent = true
                    made = _nfExecute(parentId, plan)
                }
                if (made.createdMismatch) {
                    // The id is the hub's redirect target, not necessarily an app this call made, so it is reported, never deleted.
                    mcpLog('warn', 'rm-native', "hub_set_native_app create of ${type}: ${made.createdMismatch}; left in place")
                    return [success: false, appType: type, appId: made.createdId, error: "${made.createdMismatch}; it was left in place.".toString(),
                            note: "Inspect app ${made.createdId} with hub_get_app_config(appId=${made.createdId}) before deleting it with hub_delete_native_app.${guide}".toString()]
                }
                if (!single) {
                    childId = made.createdId
                    child = _nfContext(childId, _nfPage(childId))
                }
                if (name) {
                    String labelInput = ['origLabel', 'name', 'label'].find { child.get('fields').containsKey(it) }
                    if (!labelInput) throw new IllegalArgumentException("The first page of a new ${type} renders no label input (origLabel, name or the app's own label), so name cannot be set there; omit name and set the label later with update or form.".toString())
                    supplied.put(labelInput, name)
                }
                _nfPrepare(childId, child, supplied, _naDone(child), 'hub_set_native_app')
            } catch (IllegalArgumentException refused) {
                if (childId == null) throw refused
                return _naRefusedCreate(type, childId, refused.message, guide)
            } catch (Exception failure) {
                // A page's error text can quote a stored value; with no child yet, only URL secrets are masked.
                Map masked = _nfFailureLogged(childId, "hub_set_native_app create of ${type} failed before its page was saved".toString(), failure)
                String unchecked = masked.unchecked ? ' ' + masked.unchecked : ''
                if (childId == null) return [success: false, appType: type, error: masked.error,
                        note: "Check the ${parentType} app with hub_list_apps before retrying: the hub may have created a child anyway.${guide}${unchecked}".toString()]
                String cleanup = _naRemoveUnfinished(childId)
                return [success: false, appType: type, appId: childId, error: masked.error, orphanCleanup: cleanup == null ? 'removed' : "failed: ${cleanup}".toString(),
                        note: (cleanup == null ? 'The unfinished app was removed; nothing was created.' : "Delete app ${childId} with hub_delete_native_app before creating again.").toString() + guide + unchecked]
            }
            Map saved
            List posted = [], rejected = []
            Map seen = [:]
            try { saved = _naSave(childId, child, supplied, null, false, posted, rejected, seen) }
            catch (IllegalArgumentException refused) {
                // Only an input the first post revealed can be refused here: that post saved the page, but
                // the Done never ran, so the app is removed like any other refused create.
                List revealing = supplied.keySet().findAll { child.get('fields').get(it)?.submitOnChange }.collect { it.toString() }
                return _naRefusedCreate(type, childId, refused.message, guide,
                    "create without ${revealing.join(', ')} and finish it with update or form".toString(), null, _nfDefaultsReport(posted, rejected), seen.pageError)
            } catch (Exception failure) {
                Map masked = _nfFailureLogged(childId, "hub_set_native_app create: saving the first page of new app ${childId} failed".toString(), failure)
                return _naFailureLabel([success: false, partial: true, appType: type, appId: childId, error: masked.error,
                        note: "App ${childId} exists and its page may already be saved. Open it with hub_set_native_app(operation:'form', appId:${childId}, args:{steps:[{kind:'open'}]}, confirm:true) to see its state, then finish or delete it; do not create it again.${guide}${masked.unchecked ? ' ' + masked.unchecked : ''}".toString()], seen) + _nfDefaultsReport(posted, rejected)
            }
            boolean refusedDone = saved.done && !saved.committed && saved.done != '_action_done|Done|'
            if (refusedDone) {
                // The hub answered the Done with a page instead of a location, so the app did not install.
                List asks = []
                try {
                    Map model = saved.answer?.model?.configPage instanceof Map ? saved.answer.model : _nfPage(childId)
                    asks = _nfContext(childId, model).get('fields').values().findAll { it.required && !it.present && !it.disabled }*.name
                } catch (Exception unreadable) {
                    _nfFailureLogged(childId, "hub_set_native_app create: reading what the refused page of app ${childId} asks for failed".toString(), unreadable)
                }
                return _naRefusedCreate(type, childId, "The hub rendered the first page again instead of accepting its Done, so the app was not installed" +
                    (asks ? "; the page asks for ${asks.join(', ')}" : ''), guide, null,
                    childId == parentId ? 'Create it again with a value for each in fields.' : "Create it through the parent's form, which shows what its first page asks for: hub_set_native_app(operation:'form', appId:${parentId}, args:{steps:[{kind:'open'}]}, confirm:true), then activate its create control.".toString(), _nfDefaultsReport(posted, rejected), seen.pageError)
            }
            Map written = saved.wrote ? supplied : [:]
            Map report = _nfDefaultsReport(posted, rejected)
            Map back
            try { back = _naReadBack(childId, child, written) }
            catch (Exception failure) {
                Map masked = _nfFailureLogged(childId, "hub_set_native_app create: reading back new app ${childId} failed".toString(), failure)
                return _naFailureLabel([success: false, appType: type, appId: childId, fieldsUnverified: written.keySet().collect { it.toString() }] +
                       (saved.done && !saved.committed ? [committed: false] : [:]) +
                       [error: "App ${childId} was saved, but reading it back failed: ${masked.error}".toString(),
                        note: "Check it with hub_get_app_config(appId=${childId}, includeSettings=true) before changing it; do not create it again.${guide}${masked.unchecked ? ' ' + masked.unchecked : ''}".toString()], seen) + report
            }
            Map result = [success: back.notLanded.isEmpty(), appId: childId, appType: type, label: back.model.app?.label?.toString(),
                          fieldsApplied: written.keySet().collect { it.toString() } - back.notLanded - back.consumed] + report
            if (back.consumed) result.fieldsConsumed = back.consumed
            List notes = [_rmIsRuleAppType('hubitat', type) ?
                "Created Rule Machine rule ${childId}. Author its triggers and actions with hub_set_rule(operation:'update', ruleId:${childId}, args:{changes:[...]}, confirm:true)." :
                type == 'Climate scheduler' ? "Created ${type} app ${childId}. Change its settings with hub_set_native_app(operation:'config', appId:${childId}, args:{config:{...}}, confirm:true)." :
                "Created ${type} app ${childId}. Set more inputs with hub_set_native_app(operation:'update', appId:${childId}, args:{fields:{...}}, confirm:true) or drive its pages with operation:'form'."]
            if (back.notLanded) {
                result.fieldsNotLanded = back.notLanded
                notes << "The hub did not store the value written for ${back.notLanded.join(', ')}; inspect the page with operation:'form' before retrying."
            }
            if (back.consumed) notes << _naConsumedNote(back.consumed)
            _naLabelResult(result, saved, notes, seen)
            boolean doneSaves = saved.done == '_action_done|Done|' && !saved.committed
            if (doneSaves) {
                result.committed = false
                notes << "Its first page names both a next and a done page, so the hub answered its Done by saving and rendering the page again" +
                    (back.model.app?.installed == true ? '.' : "; the app did not install. Finish it with operation:'form'.")
            }
            if (back.model.app?.installed != true) {
                result.installed = false
                if (!doneSaves) notes << (!saved.done ? 'Its page renders no Done yet, so the app stays uninstalled until operation:\'form\' completes it.' :
                    'The hub reports the app not installed after its Done; open it with operation:\'form\'.')
            }
            result.note = notes.join(' ') + guide
            return result
        } finally { _nfForgetApp(parentId, createSent); _nfRelease(parentId) }
    }.call(null)
}

private Map _naSetBut(Map context, String name) { context.controls.values().find { it.kind == 'button' && it.stateAttribute == 'setBut' && it.name == name } }

// A Button Rule deleted while disabled never tells its controller, which then lists it forever and offers that button and
// event no new rule. The controller's handle and its state without what it kept, as the rule's own delete would leave it,
// when that rule is gone from the hub; else null.
private Map _naDeadButtonRule(Object controller, String event) {
    if (controller.parentAppId == null) return null
    def handle = getChildAppsByParentId(controller.parentAppId.toString().toLong())?.find { it.id?.toString() == controller.id.toString() }
    def saved = handle?.getState()
    def ruleId = saved?.childApps instanceof Map ? saved.childApps.get(event) : null
    if (!ruleId?.toString()?.isLong() || getAppByAppId(ruleId.toString().toLong()) != null) return null
    Map kept = [childApps: saved.childApps.findAll { key, value -> key != event }]
    if (saved.buttons instanceof Map) kept.buttons = saved.buttons.findAll { key, value -> value?.toString() != event.replace('.', ' ') }
    mcpLog('info', 'rm-native', "Button Controller ${controller.id} still lists deleted rule ${ruleId} for ${event}; removing that entry")
    [handle: handle, state: [:] + saved + kept]
}

// The Button Controller's own flow: Add Button, choose the number, then its "Create Button Rule"
// control for that event, which opens the new rule. Non-private so specs can stand it in.
Map _naCreateButtonRule(Map args) {
    Long controllerId = args.controllerId.toString().toLong()
    Integer number = args.buttonNumber as Integer
    String event = args.event
    String wanted = "${number} ${event}".toString()
    String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
    _requireUnprotectedAppMutation(controllerId, 'create a button rule under')
    def controller = getAppByAppId(controllerId)
    if (controller?.id?.toString() != controllerId.toString() || _classicAppFormat(controller.appType?.namespace, controller.appType?.name?.toString()) != 'button-controller') {
        throw new IllegalArgumentException("controllerId ${controllerId} is not an installed Button Controller".toString())
    }
    if (controller.disabled == true) throw new IllegalArgumentException('Enable the Button Controller before creating a rule under it')
    try { _nfAcquire(controllerId) }
    catch (IllegalStateException busy) { return _naBusy(busy, [appType: 'Button Rule', controllerId: controllerId], guide) }
    Map backup = null
    boolean attempted = false
    Long openedId = null
    List posted = [], rejected = []
    try {
        // Before any render, since rendering runs app code; a refused call leaves this baseline, which the next write reuses for an hour.
        backup = _nfBackup(controllerId, controller, null, 'pre-native-create', args.protectedBackupKey?.toString())
        Map context = _nfContext(controllerId, _nfPage(controllerId))
        Map setBut = _naSetBut(context, wanted)
        Map dead = setBut ? null : _naDeadButtonRule(controller, "${number}.${event}".toString())
        if (dead) {
            attempted = true
            dead.handle.setState(dead.state)
            dead.handle.saveState()
            context = _nfContext(controllerId, _nfPage(controllerId))
            setBut = _naSetBut(context, wanted)
        }
        if (!setBut) {
            List defined = context.controls.values().findAll { it.kind == 'button' && it.stateAttribute == 'setBut' && it.name.toString().startsWith("${number} ") }*.name
            if (defined) throw new IllegalArgumentException("Button ${number} on controller ${controllerId} offers no rule to create for ${event}; it offers ${defined}. That event may already have a rule.".toString())
            Map add = context.controls.values().find { it.kind == 'button' && it.stateAttribute == 'addBut' }
            if (!add) throw new IllegalArgumentException("Button Controller ${controllerId} renders no Add Button control. Assign its button device first: hub_set_native_app(operation:'update', appId:${controllerId}, args:{fields:{buttonDev:['<device id>']}}, confirm:true).".toString())
            Map addPlan = _nfPrepare(controllerId, context, [:], add.controlId, 'hub_set_native_app')
            attempted = true
            context = _nfContext(controllerId, _nfRun(controllerId, addPlan, posted, rejected).model)
            List offered = context.get('fields').newBut?.options*.value
            if (!(number.toString() in offered)) {
                // The page's own Cancel leaves add-button mode; a fresh render confirms the controller is as before.
                Map cancel = context.controls.values().find { it.kind == 'button' && it.name == 'cancelBtn' }
                if (!cancel) throw new IllegalStateException("The Add Button picker does not offer button ${number} and the page renders no Cancel".toString())
                _nfRun(controllerId, _nfPrepare(controllerId, context, [:], cancel.controlId, 'hub_set_native_app'), posted, rejected)
                Map after = _nfContext(controllerId, _nfPage(controllerId))
                String refusal = "The controller's Add Button picker offers buttons ${offered ?: 'none'}, not ${number}; a button already defined is not offered again."
                if (after.get('fields').containsKey('newBut')) throw new IllegalStateException("${refusal} Its Cancel was pressed, but the controller still renders the Add Button picker".toString())
                if (!after.controls.values().any { it.kind == 'button' && it.stateAttribute == 'addBut' }) {
                    throw new IllegalStateException("${refusal} Its Cancel was pressed, but the controller no longer renders its Add Button".toString())
                }
                return [success: false, appType: 'Button Rule', controllerId: controllerId, buttonNumber: number, event: event, backup: backup,
                        error: "${refusal} The controller was left unchanged${posted ? ', apart from the page defaults in defaultsPosted' : ''}.".toString(),
                        note: "Cancel was pressed; the controller renders as before. Choose a button number the picker offers.${guide}".toString()] + _nfDefaultsReport(posted, rejected)
            }
            _nfRun(controllerId, _nfPrepare(controllerId, context, [newBut: [number.toString()]], null, 'hub_set_native_app'), posted, rejected)
            // The browser reloads the page after the button is chosen; that render carries its rule controls.
            context = _nfContext(controllerId, _nfPage(controllerId))
            setBut = _naSetBut(context, wanted)
            if (!setBut) throw new IllegalStateException("Button ${number} was added, but the controller offers no rule to create for ${event}".toString())
        }
        Map rulePlan = _nfPrepare(controllerId, context, [:], setBut.controlId, 'hub_set_native_app')
        attempted = true
        Map answer = _nfRun(controllerId, rulePlan, posted, rejected)
        Map opened = answer.navigation ?: _nfNavigation(controllerId, answer.model)
        Long ruleId = opened?.appId == controllerId ? null : opened?.appId
        openedId = ruleId
        def rule = ruleId == null ? null : getAppByAppId(ruleId)
        if (rule?.parentAppId?.toString() != controllerId.toString() || _rmSavedKind(rule?.appType?.namespace, rule?.appType?.name?.toString()) != 'button_rule') {
            throw new IllegalStateException('The controller did not open a new Button Rule')
        }
        return [success: true, appId: ruleId, appType: rule.appType.name.toString(), label: rule.label?.toString(), controllerId: controllerId, buttonNumber: number, event: event, backup: backup,
         note: "Created button rule ${ruleId}; the controller seeded its trigger (button ${number} ${event}). Author its actions with hub_set_rule(operation:'update', ruleId:${ruleId}, args:{changes:[...]}, confirm:true); it shows as not installed until it has one.${guide}".toString()] + _nfDefaultsReport(posted, rejected)
    } catch (Exception failure) {
        if (failure instanceof IllegalArgumentException && !attempted) throw failure
        Map masked = _nfFailureLogged(controllerId, "hub_set_native_app create: button rule under controller ${controllerId} failed".toString(), failure)
        String unchecked = masked.unchecked ? ' ' + masked.unchecked : ''
        if (!attempted) return [success: false, appType: 'Button Rule', controllerId: controllerId, error: masked.error, backup: backup, note: "Nothing was changed.${guide}${unchecked}".toString()]
        Map partial = [success: false, partial: true, appType: 'Button Rule', controllerId: controllerId, buttonNumber: number, event: event, error: masked.error, backup: backup]
        if (openedId != null) partial.openedAppId = openedId
        partial.note = ("The controller may now hold button ${number} or a new rule" + (openedId != null ? " (it opened app ${openedId})" : '') +
            ". Open it with hub_set_native_app(operation:'form', appId:${controllerId}, args:{steps:[{kind:'open'}]}, confirm:true) before retrying" +
            (backup?.backupKey ? "; hub_restore_backup(backupKey:'${backup.backupKey}') returns it to its state before this call." : '.') + guide + unchecked).toString()
        return partial + _nfDefaultsReport(posted, rejected)
    } finally { _nfForgetApp(controllerId, attempted); _nfRelease(controllerId) }
}

// What the browser does on an app's page: set the fields, press the page's Done, and on a sub-page
// also the Done of the page it returns to, which commits the app.
private Map _naUpdate(Long id, Map args) {
    Map fields = args.get('fields')
    String page = args.page
    String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
    def marked = fields instanceof Map ? fields.find { k, v -> _isRedactionMarker(v) } : null
    if (marked) throw new IllegalArgumentException("${marked.key} contains a redaction marker, not its real value; send the real value, or omit the field to keep the stored one")
    _requireUnprotectedAppMutation(id, 'edit')
    def nativeApp = getAppByAppId(id)
    if (nativeApp?.id?.toString() != id.toString()) throw new IllegalArgumentException('appId must identify an installed app')
    if (nativeApp.disabled == true) throw new IllegalArgumentException('Enable the app before updating it')
    boolean subPage = false
    try { _nfAcquire(id) }
    catch (IllegalStateException busy) { return _naBusy(busy, [appId: id], guide) }
    Map backup = null
    boolean attempted = false
    List posted = []
    List notPosted = []
    Map seen = [:]
    Map context
    try {
        // Before any render, since rendering runs app code; a refused call leaves this baseline, which the next write reuses for an hour.
        backup = _nfBackup(id, nativeApp, page, 'pre-native-update')
        String root = null
        String rendering = 'its default page'
        try {
            context = _nfContext(id, _nfPage(id))
            if (page) {
                // The root page's name comes from the hub (a user app's first page need not be mainPage):
                // a sub-page's Done returns to it, so its breadcrumb must name the real root.
                root = context.page.name?.toString()
                subPage = page != root
                rendering = page
                if (subPage) context = _nfContext(id, _nfPage(id, page), root)
            }
        } catch (Exception unreadable) {
            if (_naNotFound(unreadable)) throw new IllegalArgumentException("App ${id} renders no page '${rendering}'; hub_get_app_config lists the pages a page links to under page.hrefs. Nothing was written.".toString())
            throw unreadable
        }
        if (page && context.page.name != page) throw new IllegalArgumentException("App ${id} renders no page '${page}' (the hub rendered '${context.page.name}'); hub_get_app_config lists the pages a page links to under page.hrefs. Nothing was written.".toString())
        _nfPrepare(id, context, fields, _naDone(context), 'hub_set_native_app')
        attempted = true
        Map saved = _naSave(id, context, fields, subPage ? root : null, true, posted, notPosted, seen)
        boolean committed = saved.committed
        String uncommitted = null
        // A Done the hub answered by rendering a page again is a refusal; a page with no Done refused nothing.
        boolean refused = false
        if (saved.done == '_action_previous|Done|') {
            // The sub-page's Done returns to its root page, whose own Done commits the app.
            Map parent = _nfContext(id, saved.answer.model, null, context.lock)
            if (parent.controls.containsKey('_action_update|Done|')) {
                Map commit = _nfPrepare(id, parent, [:], '_action_update|Done|', 'hub_set_native_app')
                Map reply = _nfRun(id, commit, posted, notPosted)
                committed = reply.model?.location != null
                refused = !committed
                if (refused) uncommitted = "The hub rendered page '${parent.page.name}' again instead of accepting its Done, so the app's update did not run; open it with operation:'form' to see what it asks for."
            } else uncommitted = "Page '${parent.page.name}', which the sub-page returned to, renders no Done, so the app's update did not run."
        } else if (!saved.done) uncommitted = "Page '${saved.page}' renders no Done, so the fields were saved as the page posts them and the app's update did not run."
        else if (saved.done == '_action_done|Done|') uncommitted = "Page '${saved.page}' names both a next and a done page, so the hub answers its Done by saving and rendering the page again; the app's update did not run."
        else if (!committed) {
            refused = true
            uncommitted = "The hub rendered page '${saved.page}' again instead of accepting its Done, so the app's update did not run; open it with operation:'form' to see what it asks for."
        }
        Map report = (page ? [page: page] : [:]) + _nfDefaultsReport(posted, notPosted) + (committed ? [:] : [committed: false])
        Map back
        try { back = _naReadBack(id, context, fields, subPage ? page : null) }
        catch (Exception failure) {
            Map masked = _nfFailureLogged(id, "hub_set_native_app update: reading back app ${id} failed".toString(), failure, context.lock)
            return _naFailureLabel([success: false, appId: id, fieldsUnverified: fields.keySet().collect { it.toString() }, backup: backup,
                    error: "App ${id} was updated, but reading it back failed: ${masked.error}".toString(),
                    note: ((uncommitted ? uncommitted + ' ' : '') + "Check it with hub_get_app_config(appId=${id}, includeSettings=true) before changing it again.${guide}${masked.unchecked ? ' ' + masked.unchecked : ''}").toString()], seen) + report
        }
        Map result = [success: back.notLanded.isEmpty() && !refused, appId: id] + (refused ? [error: uncommitted] : [:]) +
            [fieldsApplied: fields.keySet().collect { it.toString() } - back.notLanded - back.consumed, backup: backup] + report
        List notes = []
        if (back.notLanded) {
            result.fieldsNotLanded = back.notLanded
            notes << "The hub did not store the value written for ${back.notLanded.join(', ')}; inspect the page with operation:'form' before retrying."
        }
        if (back.consumed) {
            result.fieldsConsumed = back.consumed
            notes << _naConsumedNote(back.consumed)
        }
        _naLabelResult(result, saved, notes, seen)
        if (refused) notes << 'fieldsApplied lists the fields the hub stored although it refused the Done.'
        else if (uncommitted) notes << uncommitted
        if (notes) result.note = notes.join(' ') + guide
        return result
    } catch (IllegalArgumentException refused) {
        if (!attempted) throw refused
        return _naFailureLabel(_naUpdateFailure(id, refused, backup, true, guide, context?.lock), seen) + _nfDefaultsReport(posted, notPosted)
    } catch (Exception failure) {
        return _naFailureLabel(_naUpdateFailure(id, failure, backup, attempted, guide, context?.lock), seen) + _nfDefaultsReport(posted, notPosted)
    } finally { _nfForgetApp(id, attempted); _nfRelease(id) }
}

// lock: the first page's lock codes and passwords, as the failure can still quote one this update replaced.
private Map _naUpdateFailure(Long id, Exception failure, Map backup, boolean attempted, String guide, Map lock) {
    Map masked = _nfFailureLogged(id, "hub_set_native_app update failed for app ${id}".toString(), failure, lock)
    String recovery = attempted ? "Some fields may already be saved. Open the app with hub_set_native_app(operation:'form', appId:${id}, args:{steps:[{kind:'open'}]}, confirm:true) to see what it holds before retrying" +
        (backup?.backupKey ? "; hub_restore_backup(backupKey:'${backup.backupKey}') returns it to its state before this update." : '.') : 'Nothing was written.'
    [success: false, appId: id, partial: attempted, error: masked.error, backup: backup, note: (recovery + guide + (masked.unchecked ? ' ' + masked.unchecked : '')).toString()]
}

// A setting as comparable text: map keys sorted, nulls left out, a number or its text alike, and a list of plain values
// (ids) in any order.
private String _naPlainValue(Object value) {
    if (value instanceof Map) return groovy.json.JsonOutput.toJson(value.findAll { k, v -> v != null }.collect { k, v -> [k.toString(), _naPlainValue(v)] }.sort { it[0] })
    if (value instanceof Collection) {
        List items = value.collect { _naPlainValue(it) }
        return groovy.json.JsonOutput.toJson([list: value.any { it instanceof Map || it instanceof Collection } ? items : items.sort()])
    }
    value instanceof Number ? new BigDecimal(value.toString()).stripTrailingZeros().toPlainString() : value.toString()
}

// Replaces a parent app's whole list of child-app groups, as the group editor on the hub's Apps page does. The hub
// checks the groups itself; its refusal is relayed.
private Map _naGroup(Long id, List groups) {
    return { wrapped ->
        _requireUnprotectedAppMutation(id, 'group the child apps of')
        String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
        String path = "/installedapp/grouping/${id}"
        Map base = [success: false, appId: id]
        List previous
        try { previous = _naChildGroups(_naJson(path)) }
        catch (Exception unread) {
            return base + [error: "The child-app groups of app ${id} could not be read: ${unread.message}".toString(),
                note: "Nothing was changed. Check the id with hub_list_apps(scope='instances', filter='parents').${guide}".toString()]
        }
        base.previousGroups = previous
        Map answer
        List saved
        try {
            answer = _naJson(path, [groups: groups.collect { [id: it.id, name: it.name, appIds: it.appIds] }])
            if (answer.success == true) saved = _naChildGroups(answer)
        } catch (Exception lost) {
            mcpLogError('rm-native', "hub_set_native_app group: saving the groups of app ${id} failed", lost)
            return base + [partial: true, error: "Saving the groups of app ${id} got no usable answer: ${lost.message}".toString(),
                note: "The hub may have saved them. Read childAppGroups with hub_get_app_config(appId=${id}) before sending them again.${guide}".toString()]
        }
        if (answer.success != true) return base + [error: "The hub refused the groups: ${answer.message ?: 'it gave no reason'}".toString(),
            note: "Nothing was changed. Send the whole list: childAppGroups from hub_get_app_config(appId=${id}) has the current one.${guide}".toString()]
        // A new group has no id to compare, and the hub can return groups and apps in another order.
        Set known = groups.findAll { it.id != null }.collect { it.id.toString() } as Set
        Closure plain = { List list -> list.collect { [known.contains(it.id?.toString()) ? it.id.toString() : 'new', it.name?.toString()?.trim(), it.appIds.collect { child -> child.toString() }.sort()].toString() }.sort() }
        if (plain(groups) != plain(saved)) return base + [partial: true, groups: saved, error: "The hub saved other groups for app ${id} than the ones sent.".toString(),
            note: "groups is what the hub holds now; previousGroups is what it held before.${guide}".toString()]
        [success: true, appId: id, groups: saved, previousGroups: previous]
    }.call(null)
}

// Moves a user app to another user app type. The hub answers 'done' for a built-in app too, and 'done' only means
// the new type is stored: the app runs its old code until some app code is saved.
private Map _naSetType(Long id, Long typeId) {
    return { wrapped ->
        _requireUnprotectedAppMutation(id, 'change the type of')
        // It saves app code, so turning hub_update_app off turns it off too.
        if (getEffectiveDisabledTools().contains('hub_update_app')) throw new IllegalArgumentException('set_type saves app code, which needs hub_update_app, and that tool is disabled in Advanced settings (Per-tool Overrides). Nothing was changed.')
        def own = _resolveSelfAppClassId()
        if (own == null) throw new IllegalArgumentException("set_type cannot check appTypeId: this server's own app type could not be read from the hub's Apps Code list. Nothing was changed; retry.")
        if (own.toString() == typeId.toString()) throw new IllegalArgumentException("appTypeId ${typeId} is the MCP Rule Server's own app type, which no other app can be moved to".toString())
        String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
        Map base = [success: false, appId: id, appTypeId: typeId]
        Closure types = { ignored ->
            String text = hubInternalGet('/hub2/userAppTypes')
            def rows = text ? new groovy.json.JsonSlurper().parseText(text) : null
            if (!(rows instanceof List)) throw new IllegalStateException("the hub's Apps Code list was not readable")
            rows.findAll { it instanceof Map }
        }
        Closure target = { List rows -> rows.find { it.id?.toString() == typeId.toString() } }
        Closure stored = { List rows -> target(rows)?.usedBy?.any { it.id?.toString() == id.toString() } == true }
        // The app record names its type without an id, so types that share a name are told apart by the page's type id.
        Closure inEffect = { List rows, Map record ->
            String name = target(rows)?.name?.toString()
            if (name == null || record.type?.toString() != name) return false
            rows.count { it.name?.toString() == name } == 1 || _naJson("/installedapp/configure/json/${id}").app?.appTypeId?.toString() == typeId.toString()
        }
        Map record
        List rows
        boolean already
        boolean pending
        try {
            try { record = _naJson("/installedapp/json/${id}") }
            catch (Exception missing) {
                // _naJson's own error quotes the path, whose id can hold 404.
                if (!missing.message?.startsWith("the hub's answer from") && _naNotFound(missing)) throw new IllegalArgumentException('appId must identify an installed app')
                throw missing
            }
            rows = types(null)
            pending = record.user == true && stored(rows)
            already = pending && inEffect(rows, record)
        } catch (IllegalArgumentException refused) { throw refused }
        catch (Exception unread) {
            return base + [error: "App ${id} and its type could not be read: ${unread.message}".toString(), note: "Nothing was changed. Retry.${guide}".toString()]
        }
        if (record.id?.toString() != id.toString()) throw new IllegalArgumentException('appId must identify an installed app')
        if (record.user != true) throw new IllegalArgumentException("App ${id} is a built-in app (${record.type}); only a user app can change its type. Nothing was changed.".toString())
        base.previousType = record.type
        // The app names the type it runs. The hub's list names the stored one, which differs while a change is not in effect,
        // so the app's page tells types that share the name apart.
        List oldTypes = already ? [] : rows.findAll { it.name?.toString() == record.type?.toString() && it.id?.toString() != typeId.toString() }
        if (oldTypes.size() > 1) {
            String running = null
            try { running = _naJson("/installedapp/configure/json/${id}").app?.appTypeId?.toString() }
            catch (Exception unread) { mcpLog('warn', 'rm-native', "hub_set_native_app set_type: the page of app ${id} could not be read to tell its old type's id: ${unread.message}") }
            oldTypes = oldTypes.findAll { it.id?.toString() == running }
        }
        if (oldTypes.size() == 1) base.previousTypeId = oldTypes[0].id
        // A finished change leaves no trace of the old type on the hub, so a repeat after a lost answer reads it here.
        Map last = atomicState.lastAppTypeChange as Map
        boolean moved = pending && last?.appId?.toString() == id.toString() && last.typeId?.toString() == typeId.toString()
        if (moved) {
            base.previousType = last.previousType
            if (last.previousTypeId != null) base.previousTypeId = last.previousTypeId
            // The first call could not read the old id and this one found it: kept for the next repeat.
            else if (base.previousTypeId != null) atomicState.lastAppTypeChange = last + [previousTypeId: base.previousTypeId]
        }
        if (already) return base + [success: true, type: record.type, changed: false, note: "App ${id} already has this type; nothing was changed.${moved ? ' An earlier set_type call moved it from previousType.' : ''}".toString()]
        if (!pending) {
            String answer = null
            String failed = null
            try { answer = hubInternalGet("/hub/advanced/setAppType/${id}/${typeId}")?.toString()?.trim() }
            catch (Exception lost) {
                mcpLogError('rm-native', "hub_set_native_app set_type: app ${id} to type ${typeId} got no answer", lost)
                failed = lost.message ?: lost.toString()
            }
            boolean mayBeStored = failed != null
            if (!mayBeStored && answer != 'done') {
                try { mayBeStored = stored(types(null)) }
                catch (Exception unread) {
                    mcpLogError('rm-native', "hub_set_native_app set_type: app ${id} to type ${typeId} was answered '${answer?.take(200)}', and the stored type could not be checked", unread)
                    mayBeStored = true
                }
            }
            if (mayBeStored || answer == 'done') atomicState.lastAppTypeChange = [appId: id, typeId: typeId, previousType: base.previousType, previousTypeId: base.previousTypeId]
            if (mayBeStored) return base + [partial: true, error: "The hub gave no usable answer to the type change${failed || answer ? ": ${failed ?: answer.take(200)}" : ''}".toString(),
                note: "The new type may be stored without being in effect. Call set_type again with the same arguments: it finishes a stored change.${guide}".toString()]
            if (answer != 'done') return base + [error: "The hub refused the type change: ${answer ? answer.take(200) : 'it gave no reason'}".toString(),
                note: "Nothing was changed. hub_list_apps(scope='types') lists the user app types (isBuiltIn:false).${guide}".toString()]
        }
        try {
            rows = types(null)
            if (!stored(rows)) throw new IllegalStateException("the hub's Apps Code list does not show the app under type ${typeId}".toString())
            Map save = toolUpdateItemCodeInner('app', 'appId', [appId: typeId, resave: true, backup: false])
            if (save.success != true) throw new IllegalStateException("saving the type's code again failed: ${save.error}".toString())
            record = _naJson("/installedapp/json/${id}")
            if (!inEffect(rows, record)) throw new IllegalStateException("the hub still runs the app as ${record.type}".toString())
        } catch (Exception failure) {
            mcpLogError('rm-native', "hub_set_native_app set_type: app ${id} to type ${typeId} is not confirmed in effect", failure)
            return base + [partial: true, error: "The hub stored the new type of app ${id}, but it is not confirmed in effect: ${failure.message}".toString(),
                note: "The app can keep running its old code until the new type's code is saved. Call set_type again with the same arguments, or save that code unchanged with hub_update_app(appId=${typeId}, resave=true, confirm=true).${guide}".toString()]
        } finally { _nfForgetApp(id, true) }
        base + [success: true, type: record.type,
            note: "The app kept its settings and state. The new code's updated() has not run yet: set any field of the app's page with operation:'update', which presses its Done.${guide}".toString()]
    }.call(null)
}

// Climate Scheduler's page is only a redirect to its own editor, so its settings are written as the document that editor saves.
private Map _naClimateConfig(Long id, Map config) {
    return { wrapped ->
        _requireUnprotectedAppMutation(id, 'edit')
        String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
        String path = "/app/climateSchedulerJson/${id}"
        Map base = [success: false, appId: id]
        Map current
        try { current = _naJson(path) }
        catch (Exception unread) {
            return base + [error: "The settings of app ${id} could not be read: ${unread.message}".toString(), note: "Nothing was changed. Retry.${guide}".toString()]
        }
        if (!(current.document instanceof Map)) throw new IllegalArgumentException("App ${id} has no config to write: the hub answered '${current.message}'. config takes the appId of a Climate Scheduler, or args.roomId for a room's Room Occupancy Lighting; other apps use update or form.".toString())
        // The hub keeps a key it does not know without a word; ceilingFans can be absent from an older document.
        List valid = (current.document.keySet().collect { it.toString() } + ['ceilingFans']).unique()
        List unknown = config.keySet().collect { it.toString() } - valid
        if (unknown) throw new IllegalArgumentException("Unknown config key: ${unknown.join(', ')}. Valid: ${valid.join(', ')}. Nothing was changed.".toString())
        Map answer
        Map previous = [previousConfig: current.document.findAll { key, value -> config.containsKey(key) }]
        try { answer = _naJson(path, [document: [:] + current.document + config, revision: current.revision]) }
        catch (Exception lost) {
            mcpLogError('rm-native', "hub_set_native_app config: saving Climate Scheduler ${id} failed", lost)
            return base + previous + [partial: true, error: "Saving the settings of app ${id} got no usable answer: ${lost.message}".toString(),
                note: "The hub may have saved them. Read config with hub_get_app_config(appId=${id}) before sending them again.${guide}".toString()]
        }
        if (answer.success != true) return base + [error: "The hub refused the settings: ${(answer.errors instanceof List ? answer.errors.join(' ') : null) ?: answer.message ?: 'it gave no reason'}".toString(),
            note: "Nothing was changed. Read config with hub_get_app_config(appId=${id}), correct the settings and send them again.${guide}".toString()]
        List lost = config.keySet().findAll { key -> !(answer.document instanceof Map) || _naPlainValue(answer.document.get(key)) != _naPlainValue(config.get(key)) }.collect { it.toString() }
        List landed = config.keySet().collect { it.toString() } - lost
        if (lost) return base + previous + [partial: true, configApplied: landed, configNotLanded: lost, revision: answer.revision,
            error: "The hub saved the settings, but not as sent: ${lost.join(', ')}".toString(), note: "Read what it holds with hub_get_app_config(appId=${id}).${guide}".toString()]
        previous + [success: true, appId: id, configApplied: landed, revision: answer.revision]
    }.call(null)
}

// The settings of a Room Occupancy Lighting app. The hub keys them by room, and only the app's own state names its room.
Map _naRoomConfigOfApp(String id, Object status) {
    return { wrapped ->
        def state = status?.appState
        def room = state instanceof Map ? state.roomId : state?.find { it?.name == 'roomId' }?.value
        if (room == null) throw new IllegalStateException("the app's state does not name its room")
        Map answer = _naJson("/app/roomOccupancyLighting/${room}/config")
        if (answer.success != true || !(answer.config instanceof Map)) throw new IllegalStateException((answer.message ?: 'the hub returned no config').toString())
        if (answer.config.appId?.toString() != id) throw new IllegalStateException("room ${room} is held by app ${answer.config.appId}, not this one".toString())
        answer.config
    }.call(null)
}

// What a room's save may send. The hub drops these three without a word and marks them nowhere, so they are named here.
Map _naRoomSettings(Map config) { config.findAll { key, value -> !(key.toString() in ['appId', 'roomId', 'state']) } }

// Room Occupancy Lighting is kept per room: turning it on makes the room's child app, turning it off deletes that app.
// The hub can answer an error to a write that landed and drop part of one, so only the config read back counts.
// whole: config is all the room should hold, so an entry of a map setting it does not name is turned off.
Map _naRoomConfig(Object roomId, Map asked, boolean whole = false) {
    return { wrapped ->
        String room = _requireRoom(roomId).room.id.toString()
        Map config = [:] + asked
        List sent = config.keySet().collect { it.toString() }
        if (config.containsKey('enabled') && !(config.enabled instanceof Boolean)) throw new IllegalArgumentException('config.enabled must be true or false. Nothing was changed.')
        List fixed = sent - _naRoomSettings(config).keySet()
        if (fixed) throw new IllegalArgumentException("Read-only config key: ${fixed.join(', ')}. Nothing was changed.".toString())
        boolean off = config.enabled == false
        if (off && sent.size() > 1) throw new IllegalArgumentException("config.enabled:false deletes the room's Room Occupancy Lighting with its settings, so send it alone. Nothing was changed.")
        String guide = " See hub_get_tool_guide(section='set_native_app_reference')."
        String path = "/app/roomOccupancyLighting/${room}/config"
        Map base = [success: false, roomId: room]
        Closure read = { ignored ->
            Map answer = _naJson(path)
            if (answer.success != true || !(answer.config instanceof Map)) throw new IllegalStateException((answer.message ?: 'the hub returned no config').toString())
            answer.config
        }
        Closure unknownKeys = { Map held ->
            List unknown = sent.findAll { !held.containsKey(it) }
            unknown ? "Unknown config key: ${unknown.join(', ')}. Valid: ${_naRoomSettings(held).keySet().join(', ')}.".toString() : null
        }
        Map before
        List parents = []
        try {
            before = read(null)
            if (before.enabled != true && config.enabled == true) {
                Map installed = _collectLiveApps()
                if (installed == null) throw new IllegalStateException("the hub's app list was not readable, so Protected apps could not be checked")
                parents = installed.findAll { key, entry -> entry.type == 'Room Occupancy Lighting Parent' }.keySet().toList()
            }
        } catch (Exception unread) {
            return base + [error: "Room Occupancy Lighting of room ${room} could not be read: ${unread.message}".toString(), note: "Nothing was changed. Retry.${guide}".toString()]
        }
        boolean on = before.enabled == true
        // A disabled app reads as off but still holds its settings, and the hub resets them when it is sent enabled:true.
        if (!on && before.appId != null) throw new IllegalArgumentException("Room Occupancy Lighting app ${before.appId} of room ${room} is disabled. Nothing was changed. Enable it with hub_set_app_disabled(appId=${before.appId}, disabled=false) first, or delete it with hub_delete_native_app.".toString())
        if (on) {
            _requireUnprotectedAppMutation(before.appId, off ? 'delete' : 'edit')
            // Turning it off deletes the app, so a caller who may not delete apps may not do it here either.
            String denied = !off ? null : getEffectiveDisabledTools().contains('hub_delete_native_app') ? 'hub_delete_native_app is disabled in Advanced settings (Per-tool Overrides).' : _clientToolDenial('hub_delete_native_app')
            if (denied) throw new IllegalArgumentException("Turning Room Occupancy Lighting off deletes its app, which needs hub_delete_native_app. ${denied} Nothing was changed.".toString())
            String unknown = unknownKeys(before)
            if (unknown) throw new IllegalArgumentException("${unknown} Nothing was changed.".toString())
        } else if (!off && config.enabled != true) {
            throw new IllegalArgumentException("Room Occupancy Lighting is off in room ${room}, and its settings exist only while it is on: add enabled:true. Nothing was changed.".toString())
        }
        // The room is as someone asked for it, so a restore that did not finish no longer owns its app.
        Closure settled = { ignored ->
            Map open = atomicState.unfinishedRoomRestores as Map
            if (open?.containsKey(room)) atomicState.unfinishedRoomRestores = open.findAll { it.key != room }
        }
        if (sent == ['enabled'] && config.enabled == on) {
            settled(null)
            return base + [success: true, changed: false, config: before,
                note: "Room Occupancy Lighting is already ${on ? 'on' : 'off'} in room ${room}; nothing was changed.".toString()]
        }
        parents.each { _requireUnprotectedAppMutation(it, 'create a child app under') }
        // The hub merges a map setting (triggerDevice) into the one it holds, so an entry goes only when it is sent as false.
        Closure turnedOff = { Map held, Map kept -> held.findAll { key, value -> !kept.containsKey(key) }.collectEntries { key, value -> [key, false] } }
        if (whole) before.each { key, value -> if (value instanceof Map && config.get(key) instanceof Map) config.put(key, turnedOff(value, config.get(key)) + config.get(key)) }
        // The hub stores the id of a device that does not exist. A trigger device the room already holds may be gone since, and is not checked.
        List picked = (['selectedLightIds', 'manualPresenceButtons'].collect { config.get(it) } +
            [config.triggerDevice instanceof Map ? config.triggerDevice.findAll { it.value }.keySet() - (before.triggerDevice?.keySet() ?: []) : []])
            .findAll { it instanceof Collection }.flatten().collect { it.toString() }.unique()
        if (picked) {
            Set present = _deviceIdsOnHub(picked)
            if (present == null) return base + [error: "The hub's device list could not be read to check the devices.", note: "Nothing was changed. Retry.${guide}".toString()]
            List missing = picked - present
            if (missing) throw new IllegalArgumentException("No device has id ${missing.join(', ')}. Nothing was changed. Call hub_list_devices for device ids.".toString())
        }
        if (off) {
            // The reply can be lost, so the settings are kept in a file too, as before any other app delete.
            try {
                Map saved = _rmBackupRuleSnapshot(before.appId.toString().toInteger(), 'pre-delete')
                if (saved.settingsOnly) throw new IllegalStateException("its room settings could not be read (${saved.roomConfigSkipped})")
                base.backup = saved
            } catch (Exception unsaved) {
                return base + (_itemBackupIndexUnavailableResult(unsaved) ?: [error: "Room Occupancy Lighting of room ${room} was not turned off, because its settings could not be backed up: ${unsaved.message}".toString(),
                    note: "Nothing was changed. Retry. If it keeps failing, hub_delete_native_app(appId=${before.appId}) deletes the app; its backup then holds only what the app's page shows.${guide}".toString()])
            }
        }
        // The values this call replaces; turning the room off deletes them all.
        if (on) base.previousConfig = off ? before : before.findAll { key, value -> config.containsKey(key) }
            .collectEntries { key, value -> [key, value instanceof Map && config.get(key) instanceof Map ? value + turnedOff(config.get(key), value) : value] }
        List replies = []
        boolean unanswered = false
        Closure send = { Map body ->
            String why = null
            try {
                Map answer = _naJson(path, body)
                if (answer.success != true) why = (answer.message ?: 'success:false without a reason').toString()
            } catch (Exception failure) {
                why = failure.message ?: failure.toString()
                if (_httpStatusOf(failure) == null) unanswered = true
            }
            if (why) {
                replies << why.take(300)
                mcpLog('warn', 'rm-native', "hub_set_native_app config: a save for room ${room} was answered: ${why.take(300)}")
            }
        }
        boolean settingsSent = false
        Map after
        String unknown = null
        try {
            if (off || !on) {
                send([enabled: !off])
                after = read(null)
            } else after = before
            if (!off && after.enabled == true && sent.size() > (on ? 0 : 1)) {
                unknown = unknownKeys(after)
                if (unknown) {
                    // Only turning it on showed the valid keys, so a refused call takes back the app it made.
                    send([enabled: false])
                    after = read(null)
                } else {
                    // Until the app's own page has rendered once, the hub answers HTTP 500 to a save and drops it.
                    try { _rmFetchConfigJson(after.appId.toString().toInteger()) }
                    catch (Exception unrendered) {
                        mcpLog('warn', 'rm-native', "hub_set_native_app config: the page of app ${after.appId} did not render before its save: ${unrendered.message}")
                        replies << "the app's page did not render first (${unrendered.message}), and the hub drops saves until it has".toString()
                    }
                    // The room page sends its whole current config back.
                    after = read(null)
                    settingsSent = true
                    send([:] + after + config + [enabled: true])
                    after = read(null)
                }
            }
        } catch (Exception unread) {
            mcpLogError('rm-native', "hub_set_native_app config: reading back Room Occupancy Lighting of room ${room} failed", unread)
            String did = unknown ? "${unknown} Room Occupancy Lighting was turned on to read the valid keys and a request to turn it off again was sent".toString() : settingsSent ? 'The settings were sent' : off ? 'The request to turn it off was sent' : on ? 'Nothing was sent' : 'The request to turn it on was sent and no other setting'
            return base + (on && !off && !settingsSent ? [:] : [partial: true]) + [error: "${did}, but reading the room back failed: ${unread.message}${replies ? ". The save returned: ${replies.join('; ')}" : ''}".toString(),
                note: "${on && !off && !settingsSent ? 'Nothing was changed.' : 'The change may be saved.'} Call config again with ${unknown ? 'only valid keys' : 'the same arguments'}: it reads what the room holds first.${guide}".toString()]
        } finally { if (on) _nfForgetApp(before.appId, true) }
        if (unknown && after.enabled != true) return base + [error: "${unknown} Room Occupancy Lighting was turned off again in room ${room}.".toString(), note: "Send config again with only valid keys.${guide}".toString()]
        Closure held = { now, want -> now instanceof Map && want instanceof Map ? (want ? want.every { id, value -> _naPlainValue(now.get(id)) == _naPlainValue(value) } : !now.any { it.value }) : _naPlainValue(now) == _naPlainValue(want) }
        List lost = sent.findAll { key -> key == 'enabled' ? (after.enabled == true) != config.enabled : !after.containsKey(key) || !held(after.get(key), config.get(key)) }
        String said = replies ? "The save returned: ${replies.join('; ')}.".toString() : null
        Map result = base + [configApplied: sent - lost, config: after]
        if (!lost) settled(null)
        if (!lost) return result + [success: true] + (said ? [note: "${said} The config read back holds everything sent, so the change landed.".toString()] : [:])
        String missed = unknown ? "${unknown} Turning Room Occupancy Lighting off again failed, so it is on in room ${room} with its default settings." :
            unanswered ? "The room does not show ${lost.join(', ')} yet, and the hub may still be storing it." : "The hub did not store ${lost.join(', ')}."
        result + (on || unanswered || after.enabled == true ? [partial: true] : [:]) + [configNotLanded: lost, error: "${missed}${said ? ' ' + said : ''}".toString(),
            note: "${unanswered ? 'Wait a minute, then call config again with the same arguments: it reads what the room holds first. ' : ''}config is what the room holds now. Correct the settings and send them again, or finish them on the room's page in the hub's web UI; config {enabled:false} turns it off.${guide}".toString()]
    }.call(null)
}

def _readOnlyToolNames_partNativeRM() {
    // Read-only classification for this library's tools (issue #209: per-tool metadata lives
    // with the tool), contributed to the app's getReadOnlyToolNames() aggregator.
    return [
        // Native rules (read) -- hub_get_rule reads the rule's state without rendering its page.
        // (hub_export_native_app -- in McpAppClonerLib -- writes a File Manager file with saveAs, and may need a temporary app, so it stays write.)
        "hub_list_rules", "hub_get_rule"
    ]
}

def _idempotentWriteToolNames_partNativeRM() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Native rules / classic apps
        "hub_set_rule_private_boolean", "hub_set_app_disabled"
    ]
}

def _toolDisplayMeta_partNativeRM() {
    // Human-facing title/summary per tool -- merged into the app's getToolDisplayMeta() aggregator.
    return [
        // Native Rule Machine + classic apps
        hub_list_rules: [title: "List Rules", summary: "List the Rule Machine 5.x rules and Visual Rules with their status."],
        hub_call_rule: [title: "Run or Control Rule", summary: "Run the actions of one or more rules, or stop, start, pause or resume them."],
        hub_set_rule_private_boolean: [title: "Set Rule Private Boolean", summary: "Set the private boolean of one or more Rule Machine rules."],
        hub_get_rule: [title: "Get Rule", summary: "Read a rule's health, actions, conditions, triggers, settings and local variables."],
        hub_set_native_app: [title: "Set Native App", summary: "Create, update or drive the forms of classic apps, group child apps, change a user app's type, or write an app's config."],
        hub_delete_native_app: [title: "Delete Native App", summary: "Delete a classic native app, or clear only its stored state (auto-snapshot first)."],
        hub_set_app_disabled: [title: "Enable or Disable App", summary: "Enable or disable any installed app without deleting it (reversible)."]
    ]
}

String _naGuide() {
    return '''## Set Native App Reference

hub_set_native_app works on classic Hubitat apps (dynamicPage apps), user and community apps included; Rule Machine rules use hub_set_rule and Visual Rules hub_set_visual_rule. With write access, call it without operation for help; a write operation without confirm returns its schema. Without write access the tool is hidden and this reference is its full description. Top-level appId names the app, except for create and for config with args.roomId. Writes need confirm=true and a recent hub backup. When mandatory guide acknowledgment is enabled, pass this section's key as top-level bestPracticeKey.

update and form save a recovery point first while pre-edit backups are on; group, set_type and config never do, except that turning a room's Room Occupancy Lighting off always saves one. Their results return what they replaced, to send back: previousGroups (see group below), previousTypeId and previousConfig.

### create

operation:"create" with args:{appType,childType?,parentId?,name?,fields?} does what Apps does. appType is a built-in parent app by the hub's own name ("Rule Machine", "Notifications", "Room Lighting"); create without confirm lists the names in appTypes. It opens that app (installing it first when the hub lacks it), presses its page's Create control, fills the new app's first page with fields and presses its Done, which installs the app. name goes to the label input the first page renders (origLabel, name, or the hub's own label field); a type whose first page renders none of them (Button Controller, Basic Rule, Thermostat Scheduler and Controller) refuses name. A page that creates several kinds of app (Groups and Scenes) needs childType; without it the reply lists them in childTypes. When the hub has several apps of one parent type, parentId chooses one. fields are checked against that page before anything is saved: an input it does not render, a button, a disabled input, a bad value or device ID, or a required input left empty for the Done is refused with success:false, and the new app is removed; if removing it fails, the reply names it in appId with the defaults reports of its posts. Inputs that a choice reveals belong to update or form. The result reports appId, label, fieldsApplied, and fieldsNotLanded (with success:false) for any field the hub did not store as written, and, as update does, defaultsPosted and defaultsNotPosted (as counts when the reply is too long). installed:false means the first page has no Done (Basic Rule: finish it with form). A Done the hub answers by rendering the first page again returns success:false with what that page asks for, and the new app is removed. appType "Rule Machine" makes only an empty rule. childType is refused for an app whose page creates no child apps. The result names the created type in appType, as the hub does (Rule-5.1).

An app that makes no child apps (Preference Manager) is itself what create adds, with name and fields going to its own page; one the hub already holds is refused, and update changes it. Climate scheduler is added the same way, without name or fields, and config changes it. Room Occupancy Lighting is turned on per room with operation:"config".

A Button Rule takes args:{controllerId,buttonNumber,event} and nothing else. It runs the Button Controller's own Add Button, the button number, then that event's Create Button Rule control. The controller needs its button device assigned first. A button number the controller does not offer returns success:false after its page's Cancel, with the controller as before and the recovery point taken before the call rendered anything. The controller seeds the trigger; add the actions with hub_set_rule(operation:"update",ruleId:<returned appId>). defaultsPosted and defaultsNotPosted report the defaults the controller's own page posts sent, on success and failure alike.

### update

operation:"update" with args:{fields:{input name:value},page?} opens the page (the default page, or page), sets the fields and presses that page's Done. hub_get_app_config shows a page's inputs, their values and, under page.hrefs, the pages it links to. A sub-page's Done returns to the root page, whose Done then commits the app and re-initializes it, as the browser's Done does; learning the root page's name renders the app's default page first, so a stateful wizard whose default page resets its progress is driven with operation:'form' and open.from instead. The read-back renders the page that was written. A page that names both a next and a done page has that Done pressed, which the hub answers by saving and rendering the page again (committed:false). A submitOnChange input posts the page first, as the browser does, and the Done is pressed on the page that post renders; if that page asks for a required input it revealed, the call stops before the Done, reports partial and says what was saved. Inputs not given keep their stored values; unset inputs with a page default save that default (defaultsPosted; a default the page refuses is listed in defaultsNotPosted with its reason, once per distinct field and reason). A failure reply lists the defaults of each post that returned before it failed, and a reply too long for the response limit gives the defaults reports as counts (defaultsPostedCount, defaultsNotPostedCount). Device inputs take device IDs (a list for a multiple input) or the {id:label} map hub_get_app_config returns; a multi-select enum takes a list; a mode input takes mode IDs as the page's options list them; a time input takes HH:mm in hub time. A field the page does not render, a button, a disabled input, a bad value or device ID, or a required input left empty is refused before anything is written. An input that appears only after another choice needs that choice saved by an earlier update, or a form workflow. The result reports fieldsApplied and fieldsNotLanded (with success:false) from one read-back after the Done, and committed:false when the app's own Done did not run: with a note when the page renders none, and with success:false and the reason as error when the hub rendered the page again instead of accepting the Done (fieldsApplied still lists what it stored). A written input that the page no longer renders after the save, and that the app did not store, is listed under fieldsConsumed without failing the call: the app's own code used the value (a table editor adding a row, for one), so read the page to see the effect.

Each update first takes a recovery point, before it renders any page: an exact export for a Rule Machine rule, otherwise a File Manager baseline of the app, reused for one hour unless every-write backups are on, and none while pre-edit backups are off. backup.backupKey restores it with hub_restore_backup.

### form

operation:"form" with args:{steps:[...],optionsFor?,controlsFor?} runs the native form engine on any enabled classic app. Steps, control IDs, validation, limits and result keys are those of Native Rule Forms in set_rule_reference, with appId in place of ruleId. While pre-edit backups are on (the default), a workflow takes the same recovery point as update before its first render. Protected and disabled apps are refused. A create_child control works only for built-in child app types.

### group

operation:"group" with appId (the parent) and args:{groups:[{id?,name,appIds}]} saves the parent's child-app groups, as the group editor on the hub's Apps page does. It replaces the whole list: a group left out is removed and its apps become ungrouped, and groups:[] removes every group. Take childAppGroups from hub_get_app_config(appId), which has exactly this shape, change it and send all of it back; leave id out for a new group. The hub checks the groups and its refusal is relayed: a child of another app, an app in two groups, a blank name, or a group id of another parent. The result gives groups as the hub now holds them and previousGroups. To undo, send previousGroups back without the id of any group the change removed: the hub refuses a removed id and gives that group a new one.

### set_type

operation:"set_type" with appId and args:{appTypeId} makes an installed user or community app run another user app type's code, such as a fork of it. hub_list_apps(scope='types') lists the type ids. Only a user app can move, and only to a user type; a built-in app, this server's own app and its type are refused, and so are a per-client token and any call while hub_update_app is disabled. Settings and state are kept, and they may not suit the other code. The hub stores the new type but keeps running the old code until app code is saved, so the tool also saves the new type's code again, unchanged, and reports success only once the app reads back as the new type. success:false with partial:true means the type may be stored but is not confirmed in effect: repeat the call to finish it. The new code's updated() has not run: set any field of the page with update, which presses its Done. An app that already has the type is left alone (changed:false).

### config

operation:"config" writes the settings of two built-in apps whose settings are not on a classic page. args.config holds only the settings to change, each replaced whole (except a room's triggerDevice, below); the rest are kept.

Climate Scheduler: pass appId. hub_get_app_config(appId) returns config, the whole document, and configStatus, what it is doing now. To change one area, send the full areas list with that change. A key the document does not have is refused (ceilingFans is accepted even when absent), and the hub's own check of the values is relayed. configApplied lists what was saved, and previousConfig holds the values it replaced. Add the scheduler itself with operation:"create", appType "Climate scheduler".

Room Occupancy Lighting: pass args.roomId (from hub_list_rooms) and no appId. config:{enabled:true} turns it on in that room, which creates its app; config:{enabled:false}, sent alone, turns it off and deletes that app with its settings, so it also needs hub_delete_native_app to be allowed; previousConfig in the result is what it held, or, after a change, the values it replaced. Turning it off saves a backup first: hub_restore_backup with backup.backupKey turns it on again in that room with those settings. The other settings (selectedLightIds or offDelayMinutes, for example) exist only while it is on: send them with enabled:true, or once it is on. The hub adds triggerDevice, a map of device id to true, to the devices the room already has: send a device as false to stop using it. previousConfig gives false for each device the change added, so sending it back undoes the change. While the room's app is disabled its config reads enabled:false with an appId, and config refuses it: enable it with hub_set_app_disabled first. The result's config is what the room holds after the write and names them all; its appId, roomId and state are read-only, so leave them out of what you send. A device id the hub does not have is refused; targetLevel is a percent from 1 to 100, which the hub does not check. The hub can store only part of a change, so configNotLanded with success:false names what it did not keep; hub_get_app_config on the room's app shows config too. For both apps, a reply too long to send leaves previousConfig out and its note says so, so read a long config first if you may want it back.

### Room Lighting

The devices are the mainPage input roomDevsL: a list of device IDs, or the {id:label} map hub_get_app_config returns for it. Lighting periods are set on onDevicesPage: schedTypeL picks No Periods, Hub Modes or Time Periods, and Hub Modes reveals modes (required, mode IDs). What each device does in each period is not a setting but buttons on onDevicesPage, kept in the app's state, so update cannot set them. A form open of onDevicesPage returns each of them as a control: its controlId, and a title naming the device and what the button sets, with the current state where the app shows it ("... Will Be Activated" or "... Will Not Be Activated"); the controlId names the device ID and the period, which under Hub Modes is the mode ID (sw%7E<device>%7E<mode>|| is the button that switches whether a device is activated in a mode). Each press flips the setting. When the reply shortens the titles or lists only controlIds, open the page again with the buttons you need, and its Done, named in controlsFor. Run them with form: open onDevicesPage with from:"mainPage", activate the controls, then _action_previous|Done| (expectPage onDevicesPage) and _action_update|Done| (expectPage mainPage), activating those exact controlIds. When that open's step has retained:false (and the reply notRetained), the page is not kept between calls (see Native Rule Forms), so send all of those steps in one call; a call holds at most 16 steps, so more than 13 presses go in several calls, each with its own open and both Dones. After an interrupted call, read the page again before pressing: a press that already landed would be undone by pressing it again.'''
}
