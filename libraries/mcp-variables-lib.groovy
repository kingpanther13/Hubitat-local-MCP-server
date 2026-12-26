library(name: "McpVariablesLib", namespace: "mcp", author: "kingpanther13", description: "Hub variable + connector tool implementations (list/get/set/create/delete variables, connectors) plus the hub-variable in-use registration for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// How a legacy rule's JSON names a variable: a whole value or a %name% substitution, so temp cannot match temperature.
private List _hubVarNeedles(name) { ["\"${name}\"".toString(), "%${name}%".toString()] }

private boolean _refreshHubVarInUseRegistrations() {
    // Hidden legacy rules are not read, so they keep their registrations; with none left, all are released.
    if (!_legacyEngineShown() && getChildApps()) return true
    Set<String> currentVars = [] as Set
    Set<String> hubVarNames
    try {
        hubVarNames = (getAllGlobalVars()?.keySet() ?: []) as Set<String>
    } catch (Exception e) {
        mcpLogError("hub-vars", "Hub variable inventory failed -- in-use safety registrations remain stale until setup retries", e)
        return false
    }
    if (hubVarNames) {
        try {
            getChildApps()?.each { child ->
                def ruleData = null
                try { ruleData = child.getRuleData() } catch (Exception e) { /* not an MCP rule child */ }
                if (ruleData) {
                    def serialized = groovy.json.JsonOutput.toJson(ruleData)
                    hubVarNames.each { varName ->
                        if (_hubVarNeedles(varName).any { serialized?.contains(it) }) currentVars << varName
                    }
                }
            }
        } catch (Exception e) {
            mcpLogError("hub-vars", "Child rule scan failed -- in-use safety registrations remain stale until setup retries", e)
            return false
        }
    }

    def previous = ((atomicState.inUseHubVars ?: []) as List<String>) as Set<String>
    def registered = previous + ([] as Set)
    def toAdd = currentVars - previous
    def toRemove = previous - currentVars
    boolean complete = true
    toAdd.each { name ->
        try {
            addInUseGlobalVar(name)
            registered << name
        } catch (Exception e) {
            complete = false
            mcpLogError("hub-vars", "addInUseGlobalVar('${name}') failed -- in-use safety warning will not surface for this var", e)
        }
    }
    toRemove.each { name ->
        try {
            removeInUseGlobalVar(name)
            registered.remove(name)
        } catch (Exception e) {
            complete = false
            mcpLogError("hub-vars", "removeInUseGlobalVar('${name}') failed -- stale in-use registration will linger", e)
        }
    }
    // Remember completed operations; failed additions/removals must remain eligible on retry.
    atomicState.inUseHubVars = (registered as List).sort()
    if (toAdd || toRemove) {
        mcpLog("info", "hub-vars", "in-use registrations refreshed: complete=${complete}, total=${registered.size()}")
    }
    return complete
}

// The hub calls this on every app that registered use of a hub variable (this app does, through
// addInUseGlobalVar for the legacy custom rules), so it must exist even with nothing to update.
def renameVariable(String oldName, String newName) {
    mcpLog("info", "hub-vars", "renameVariable callback: '${oldName}' -> '${newName}'")
}

// Retired change-history handler: variable subscriptions an older version made still call it until the
// next setup refresh unsubscribes them.
def handleHubVariableEvent(evt) { }

def toolListVariables(args = null) {
    // getAllGlobalVars() sees every hub variable and carries the typed values; the Hub Variables page
    // model adds the connector and Hub Mesh fields for the rows returned.
    def hubVariables = []
    String hubVarsError = null
    try {
        def allVars = getAllGlobalVars()
        if (allVars) {
            hubVariables = allVars.collect { name, var -> _hubVarRow(name, var) }
        }
    } catch (Exception e) {
        // Surface to mcpLog (not just logDebug) so a "no hub variables" response can be
        // distinguished from "hub variable API broke" via hub_get_logs(mode='mcp').
        hubVarsError = e.message ?: e.toString()
        mcpLog("warn", "hub-vars", "hub_list_variables: getAllGlobalVars() failed: ${hubVarsError} -- returning empty hubVariables", null, [details: [error: hubVarsError]])
    }

    boolean legacyShown = _legacyEngineShown()
    def ruleVariables = (legacyShown ? state.ruleVariables : null)?.collect { name, value ->
        [name: name, value: value, source: "rule_engine"]
    } ?: []

    // type filter: the hub_create_variable names or the stored names the listing shows
    // (integer, bigdecimal, string, boolean, datetime).
    if (args?.type != null) {
        def hubType = [number: "integer", integer: "integer", decimal: "bigdecimal", bigdecimal: "bigdecimal", string: "string",
                       boolean: "boolean", datetime: "datetime"].get(args.type.toString().toLowerCase())
        if (hubType == null) throw new IllegalArgumentException("type must be one of Number, Decimal, String, Boolean, DateTime (or the stored integer, bigdecimal, string, boolean, datetime).")
        hubVariables = hubVariables.findAll { it.type?.toString()?.toLowerCase() == hubType }
        ruleVariables = []
    }

    def cursor = args?.cursor
    def paged = _paginateList(hubVariables, cursor, 100, "hub_list_variables")
    String detailsError = paged.page ? _mergeHubVarDetails(paged.page) : null
    // While the legacy engine is shown both per-list totals are emitted so a caller can distinguish "1000 hub
    // vars + 0 rule vars" from "0 hub vars + 1000 rule vars" without needing cursor
    // context. `total` is the legacy summed field; the per-list fields are the
    // primary contract going forward.
    def result = [
        hubVariables: paged.page,
        ruleVariables: ruleVariables,
        totalHubVariables: hubVariables.size(),
        totalRuleVariables: ruleVariables.size(),
        total: hubVariables.size() + ruleVariables.size()
    ]
    if (!legacyShown) result.keySet().removeAll(["ruleVariables", "totalRuleVariables"])
    if (hubVarsError) result.hubVariablesError = hubVarsError
    if (detailsError) result.detailsError = detailsError
    // Long text values can take a page of 100 past the response limit, which no smaller request could avoid.
    while (cursor != null && paged.page.size() > 1 && _toolResultEnvelopeBytes(result) > _responseSizeLimitBytes() - 1024) {
        paged = _paginateList(hubVariables, cursor, paged.page.size().intdiv(2), "hub_list_variables")
        result.hubVariables = paged.page
    }
    if (cursor != null && paged.nextCursor != null) result.nextCursor = paged.nextCursor
    return result
}

def toolGetVariable(args) {
    String name = args?.name?.toString()?.trim()
    if (!name) throw new IllegalArgumentException("name is required")
    boolean includeDependents = args?.includeDependents == true
    boolean includeHistory = args?.includeHistory == true

    def found = null
    String hubReadError = null
    try {
        def hubVar = getGlobalVar(name)
        if (hubVar != null) found = _hubVarRow(name, hubVar)
    } catch (Exception e) {
        hubReadError = e.message ?: e.class.simpleName
        mcpLog("debug", "hub-vars", "Hub variable '${name}' lookup threw ${e.class.simpleName}: ${e.message}")
    }

    if (found == null && _legacyEngineShown()) {
        String key = _ruleVarKey(args.name, name)
        def ruleVar = state.ruleVariables?.get(key)
        if (ruleVar != null) found = [name: key, value: ruleVar, source: "rule_engine"]
    }

    // A failed hub read is not an absent variable: "not found" would send the caller to create one that exists.
    if (found == null && hubReadError != null) {
        return [success: false, isError: true, name: name,
                error: "hub_get_variable: could not read hub variable '${name}': ${hubReadError}",
                note: "The read failed, so whether the variable exists is unknown; retry. See hub_get_tool_guide(section='variables')."]
    }
    if (found == null) throw new IllegalArgumentException("Variable not found: ${name}")

    // A plain get answers from getGlobalVar alone, so it costs no hub request; only the opt-in includes
    // read the hub's pages. The page, its registry and the change events exist for hub variables only.
    if (includeDependents && found.source == "hub") _attachHubVarDependents(found, name)
    if (includeHistory && found.source == "hub") _attachHubVarHistory(found, name)
    return found
}

// A rule_engine variable stored before names were trimmed keeps its spaces, and only its exact name reaches it.
private String _ruleVarKey(given, String name) {
    _legacyEngineShown() && state.ruleVariables?.containsKey(given?.toString()) ? given.toString() : name
}

// The variable:<name> location events, read by the same code as hub_list_device_events over its default
// window. A failed read is reported in the response and never fails the hub_get_variable call.
private void _attachHubVarHistory(Map found, String name) {
    String readError = null
    try {
        def read = toolGetDeviceHistory([attribute: "variable:${name}".toString()])
        if (read?.success == false) readError = (read.error ?: "the event read failed").toString()
        else {
            Map history = [events: read.events, count: read.count, hoursBack: read.hoursBack]
            if (read.truncated) history.truncated = true
            if (read.matchedCount != null) history.matchedCount = read.matchedCount
            if (read.timeFilterUnparseable != null) history.timeFilterUnparseable = read.timeFilterUnparseable
            String note = "Older changes were left out to fit the response; read them with hub_list_device_events(attribute='variable:${name}') with a smaller limit or a since/until window.".toString()
            if (_hubVarHistoryFit(found, history, note)) found.historyNote = note
            found.history = history
        }
    } catch (Exception e) {
        readError = e.message ?: e.class.simpleName
    }
    if (readError != null) {
        mcpLog("warn", "hub-vars", "hub_get_variable includeHistory: change-event read failed for '${name}': ${readError}")
        found.historyError = "Could not read the change history: ${readError}".toString()
        found.historyNote = "Retry, or read it with hub_list_device_events(attribute='variable:${name}'). See hub_get_tool_guide(section='variables').".toString()
    }
}

// The whole result, as tools/call sends it, under the response-size guard with headroom for the request's own envelope
// fields: long String values would otherwise replace the whole result, current value included, with a size error.
private int _hubVarHistoryBudgetBytes() { _responseSizeLimitBytes() - 4000 }

// Drops the oldest events (the list is newest first) until the result fits its budget, each candidate measured as
// the guard measures it (_toolResultEnvelopeBytes). Returns true when it dropped any.
private boolean _hubVarHistoryFit(Map found, Map history, String note) {
    List events = (history.events instanceof List) ? history.events : []
    if (_toolResultEnvelopeBytes(found + [history: history]) <= _hubVarHistoryBudgetBytes()) return false
    Closure fits = { n -> _toolResultEnvelopeBytes(found + [history: history + [events: events.take(n), count: n, truncated: true], historyNote: note]) <= _hubVarHistoryBudgetBytes() }
    int lo = 0, hi = events.size() - 1
    while (lo < hi) {
        int mid = (int) ((lo + hi + 1) / 2)
        if (fits(mid)) lo = mid else hi = mid - 1
    }
    history.events = events.take(lo)
    history.count = lo
    history.truncated = true
    return true
}

// A hub variable as both reads return it. dateTimeKind names the DateTime kind the stored value encodes.
private Map _hubVarRow(name, var) {
    Map row = [name: name, value: var?.value, type: var?.type, deviceId: var?.deviceId, attribute: var?.attribute, source: "hub"]
    if (var?.type?.toString()?.toLowerCase() == "datetime") row.dateTimeKind = _dateTimeKind(var.value)
    return row
}

// The model's connector and Hub Mesh fields, as the tools name them. Absent model fields stay absent
// rather than reading as false.
private Map _hubVarDetails(Map row) {
    Map details = [:]
    if (row.connectorId != null) {
        details.connectorType = row.connectorType
        details.connectorLabel = row.connectorLabel
    }
    if (row.meshEnabled instanceof Boolean) details.meshShared = row.meshEnabled
    if (row.linked instanceof Boolean) details.linked = row.linked
    if (row.linked == true && row.sourceName) details.sourceHubName = row.sourceName.toString()
    return details
}

// Adds the model's fields to the listed rows in one read. Returns the read error, or null; the listing
// itself never fails on it.
private String _mergeHubVarDetails(List rows) {
    Map byName
    try {
        byName = _hubVarsNativeModel().variables.findAll { it instanceof Map }.collectEntries { [(it.name?.toString()): it] }
    } catch (Exception e) {
        mcpLog("warn", "hub-vars", "hub_list_variables: Hub Variables model read failed: ${e.message}")
        return _hubVarsModelError(e)
    }
    rows.each { row ->
        Map modelRow = byName[row.name?.toString()]
        if (modelRow != null) row.putAll(_hubVarDetails(modelRow))
    }
    return null
}

// One page read serves the in-use registry and the connector/Hub Mesh details. Every failure is
// reported in the response; none fails the hub_get_variable call.
private void _attachHubVarDependents(Map found, String name) {
    Map row = null
    String readError = null
    try { row = _hubVarsNativeRow(_hubVarsNativeModel(), name) }
    catch (Exception e) {
        readError = e.message ?: e.class.simpleName
        mcpLog("warn", "hub-vars", "hub_get_variable: Hub Variables model read failed for '${name}': ${readError}")
    }
    if (row != null) found.putAll(_hubVarDetails(row))
    else found.detailsError = "Could not read the connector and Hub Mesh details: ${readError}".toString()
    found.coverageNote = _hubVarDependentsCoverageNote()
    try {
        if (row == null) throw new IllegalStateException(readError)
        Map apps = _hubVarsNativeAppsUsing(row)
        found.appsUsing = apps.all
        found.connectorAppsUsing = apps.connector
        found.count = apps.all.size()
    } catch (Exception e) {
        mcpLog("warn", "hub-vars", "hub_get_variable includeDependents: in-use registry read failed for '${name}': ${e.message}")
        found.dependentsError = "Could not read the hub's in-use registry: ${e.message}"
        found.dependentsNote = "Retry; if it persists, read the consumers in Settings > Hub Variables. See hub_get_tool_guide(section='variables')."
    }
}

private List getHubVarTypes() {
    return ["Number", "Decimal", "String", "Boolean", "DateTime"]
}

// The hub checks names itself and its refusal states the rules; a blank name is caught here because it
// cannot even be looked up.
private void _validateHubVarName(String name) {
    if (!name?.trim()) {
        throw new IllegalArgumentException("Variable name is required")
    }
}

private String _validateHubVarType(String type) {
    def types = getHubVarTypes()
    def match = types.find { it.equalsIgnoreCase(type) }
    if (!match) {
        throw new IllegalArgumentException(
            "Variable type '${type}' is invalid. Must be one of: ${types.join(', ')}")
    }
    return match  // canonical casing
}

// One path segment encoded as the hub's page does; send it with hubInternalGetEncoded.
private String _hubVarPathSegment(String value) { java.net.URLEncoder.encode(value, 'UTF-8').replace('+', '%20') }

def hubInternalGetEncoded(String path, int timeout = 30) {
    _hubRequest('GET', path, [timeout: timeout, returnShape: 'text', encodedPath: true])
}

private Map _hubVarsNativeModel() {
    def raw = hubInternalGet("/hub2/variables")
    if (!raw?.toString()?.trim()) throw new IllegalStateException("Hub Variables returned an empty response")
    def model
    try { model = new groovy.json.JsonSlurper().parseText(raw.toString()) }
    catch (Exception e) { throw new IllegalStateException("Could not read the Hub Variables JSON model", e) }
    if (!(model instanceof Map) || !(model.variables instanceof List)) {
        throw new IllegalStateException("Hub Variables returned an unexpected JSON model")
    }
    return model
}

private Map _hubVarsNativeRow(Map model, String name) {
    def row = model.variables.find { it instanceof Map && it.name?.toString() == name }
    if (row == null) throw new IllegalStateException("Hub Variables JSON model does not list '${name}'")
    return row
}

private List _hubVarsNativeConsumers(Map row, String key) {
    // Missing consumer fields are unknown, never evidence that deletion is safe.
    def consumers = row[key]
    if (!(consumers instanceof List) || consumers.any { !(it instanceof Map) || it.id == null || it.label == null }) {
        throw new IllegalStateException("Hub Variables could not confirm '${row.name}' consumers")
    }
    return consumers.collect { [id: it.id.toString(), label: it.label.toString()] }
}

// Apps using the variable directly (usedBy) or through its connector device (connectorUsedBy).
private Map _hubVarsNativeAppsUsing(Map row) {
    def connector = _hubVarsNativeConsumers(row, "connectorUsedBy")
    return [all: (_hubVarsNativeConsumers(row, "usedBy") + connector).unique { it.id }, connector: connector]
}

private String _hubVarsConsumerText(List apps) {
    return apps.collect { "${it.label} (id=${it.id})" }.join(", ")
}

// A runtime failure in the structured error contract; validation still throws.
// A refusal (the hub answered 4xx) repeats on an unchanged retry, so its note asks for a correction first.
private Map _hubVarsNativeFailure(String tool, String error, boolean nothingChanged = false, boolean refused = false) {
    String note = refused ? _hubVarsRefusedNote() : nothingChanged ? "Nothing was changed; retry." : _hubVarsUnknownOutcomeNote()
    return _hubVarsFailureWithNote(tool, error, note)
}

private Map _hubVarsFailureWithNote(String tool, String error, String note) {
    String text = error.startsWith(tool) ? error : "${tool}: ${error}"
    mcpLog("warn", "hub-vars", text)
    return [success: false, isError: true, error: text, note: note + " See hub_get_tool_guide(section='variables')."]
}

private String _hubVarsUnknownOutcomeNote() {
    return "The hub may or may not have applied the change; check the variable with hub_get_variable before retrying."
}

private String _hubVarsRefusedNote() {
    return "Nothing was changed: the hub refused the request. Correct what the error names, then retry."
}

// A failed write POST: a refusal changed nothing, any other failure may or may not have applied.
private Map _hubVarsPostFailure(String tool, Exception e) {
    return _hubVarsNativeFailure(tool, e.message ?: e.class.simpleName, false, _hubVarsRefused(e))
}

private Map _hubVarsLookupFailure(String tool, String name, Exception e) {
    return _hubVarsNativeFailure(tool, "could not read whether '${name}' is a hub variable: ${e.message ?: e.class.simpleName}", true)
}

private String _hubVarsModelError(Exception e) {
    return "Could not read the Hub Variables model: ${e.message ?: e.class.simpleName}"
}

// The hub applies these POSTs before it answers: HTTP 204 with an empty body, which hubInternalPostJson
// returns as null. A refusal is a 4xx carrying the hub's reason.
private void _hubVarsNativePost(String action, Map body) {
    def response
    try { response = hubInternalPostJson("/hub2/variables/${action}", groovy.json.JsonOutput.toJson(body)) }
    catch (Exception e) { throw new IllegalStateException("Hub Variables ${action} failed: ${_hubErrorMessage(e)}", e) }
    // A 2xx body that is not JSON (a login page, a proxy's page) does not come from the Hub Variables
    // handler, so it says nothing about whether the write ran.
    if (response instanceof Map && response._unparseable == true) {
        throw new IllegalStateException("Hub Variables ${action}: the hub answered with a page that is not the Hub Variables response, so whether it applied the change is unknown (${response.message?.toString()?.take(200)})")
    }
    if (response instanceof Map && (response.error || response.success == false)) {
        throw new IllegalStateException("Hub Variables ${action} failed: ${response.message ?: response.error ?: 'invalid response'}")
    }
}

// The hub's refusal of a value that does not fit the type names no type; this says what the type takes.
private Exception _hubVarsWithTypeHint(Exception e, String name, String type) {
    if (!(e.message?.contains("The value does not match the variable type."))) return e
    String hint
    switch (type) {
        case "integer": hint = "'${name}' is a Number: send a whole number from -9223372036854775808 to 9223372036854775807."; break
        case "bigdecimal": hint = "'${name}' is a Decimal: send a number."; break
        case "boolean": hint = "'${name}' is a Boolean: send true or false."; break
        default: return e
    }
    return new IllegalStateException("${e.message} ${hint}".toString(), e.cause)
}

// Whether the hub refused a _hubVarsNativePost, so nothing changed.
private boolean _hubVarsRefused(Exception e) {
    return e.cause instanceof Exception && _hubRefused((Exception) e.cause)
}

// The HTTP status of a failed _hubVarsNativePost, or null when the hub gave none.
private Integer _hubVarsStatus(Exception e) {
    return (e.cause instanceof Exception) ? _httpStatusOf((Exception) e.cause) : null
}

// update answers 409 when the stored text is no longer the expectedValue sent: another write landed between
// this call's read and its write, and this one changed nothing.
private Map _hubVarsChangedFailure(String name) {
    String text = "hub_set_variable: the value of '${name}' changed between this call's read and its write, so nothing was written."
    mcpLog("warn", "hub-vars", text)
    return [success: false, isError: true, name: name, error: text,
            note: "Nothing was changed. Read the variable with hub_get_variable, then retry. See hub_get_tool_guide(section='variables')."]
}

// The variable's model row, or null when the hub no longer lists it. A model that cannot be read throws.
private Map _hubVarsCurrentRow(String name) {
    return _hubVarsNativeModel().variables.find { it instanceof Map && it.name?.toString() == name }
}

// The variable was deleted or renamed after this call's first read.
private Map _hubVarsGoneFailure(String name) {
    Map failure = _hubVarsFailureWithNote("hub_set_variable", "'${name}' no longer exists on the hub, so nothing was written.",
        "Nothing was changed. List the variables with hub_list_variables to find its current name.")
    failure.name = name
    return failure
}

// A linked variable's row has no sourceIp while its source hub is unreachable. The hub still takes a write then,
// and puts the source's value back when that hub returns.
private boolean _hubVarSourceGone(Map row) { return row.linked == true && !row.sourceIp }

// What a result adds after a write to a linked variable. The hub takes the write even when the source was deleted. A
// source that is only unshared leaves the peer's list too, but still receives the write, so an unlisted one gets a note.
private Map _hubVarLinkedResult(String name, Map row) {
    return { wrapped ->
        if (row.linked != true) return [:]
        Map mesh = _meshJson()
        def link = mesh?.localLinkedHubVariables?.find { it.name?.toString() == name }
        def listed = mesh?.hubList?.find { link != null && it.hubId?.toString() == link.sourceHubId?.toString() }?.hubVarNames
        if (listed instanceof List && listed.any { it?.toString() == link.sourceVarName?.toString() }) return [linked: true]
        String source = link == null ? "its source" : "its source '${link.sourceVarName}' on ${link.sourceHubName}"
        return [linked: true, note: (listed instanceof List ?
            "This is a linked variable, and the peer hub no longer lists ${source}. If the source was deleted, the value went nowhere: only this hub's copy changed. If it was only unshared, the value still reaches it." :
            "This is a linked variable, and whether the peer hub still has ${source} could not be checked with hub_get_hub_mesh.").toString()]
    }.call(null)
}

private Map _hubVarsSourceGoneFailure(String name) {
    Map failure = _hubVarsFailureWithNote("hub_set_variable", "'${name}' is a linked variable and this hub cannot reach its source hub, so nothing was written: the source's value would replace it.",
        "Nothing was changed. Retry when hub_get_hub_mesh localLinkedHubVariables[] shows hubAvailable true for it.")
    failure.name = name
    return failure
}

def toolCreateVariable(args) {
    args = args ?: [:]
    requireDestructiveConfirm(args.confirm)

    // Hub Mesh LINK form: create a local variable linked to one a peer hub shares. Mutually exclusive
    // with every create form (single and bulk). Validation before any hub call. "Wants to link" is a
    // NON-BLANK source value, not key presence -- a meshSource*:null on a normal create must not be
    // pushed onto the link path.
    String meshHubId = args.meshSourceHubId?.toString()?.trim()
    String meshName = args.meshSourceName?.toString()?.trim()
    boolean wantsMeshLink = meshHubId || meshName
    if (wantsMeshLink) {
        if (args.name != null || args.type != null || args.value != null || args.variables != null) {
            throw new IllegalArgumentException(
                "Provide EITHER a new-variable create (name/type/value or the variables array) OR a Hub Mesh link " +
                "(meshSourceHubId + meshSourceName) -- not both.")
        }
        if (!meshHubId || !meshName) {
            throw new IllegalArgumentException(
                "Linking a Hub Mesh variable needs BOTH meshSourceHubId and meshSourceName " +
                "(the hubId + name of one hub_get_hub_mesh availableLinkedHubVariables[] row).")
        }
        return _createLinkedMeshVariable(meshHubId, meshName)
    }

    if (args.variables != null) {
        if (args.name != null || args.type != null || args.value != null) {
            throw new IllegalArgumentException(
                "Provide EITHER the single name/type/value form OR the bulk variables array -- not both.")
        }
        return _createVariablesBulk(args.variables)
    }

    def name = args.name?.toString()?.trim()
    _validateHubVarName(name)
    def type = _validateHubVarType(args.type?.toString())
    def value = args.value
    _validateInitialValue(name, type, value)

    // Refuse to silently overwrite an existing variable; hub_set_variable changes values.
    try {
        def existing = getGlobalVar(name)
        if (existing != null) {
            throw new IllegalArgumentException(
                "Hub variable '${name}' already exists (type=${existing.type}, value=${existing.value}). " +
                "Use hub_set_variable to change the value, or pick a different name.")
        }
    } catch (IllegalArgumentException reraise) { throw reraise }
    catch (Exception e) {
        mcpLog("debug", "hub-vars", "hub_create_variable: getGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
    }

    try { return _createOneVariable(name, type, value) }
    catch (IllegalArgumentException e) { throw e }
    catch (Exception e) { return _hubVarsPostFailure("hub_create_variable", e) }
}

// Hub Mesh: create a LOCAL linked variable from one a peer hub shares (GET
// /hub2/createLinkedHubVar/<hubId>/<name>). A 200 is NOT proof of success -- the endpoint returns an
// empty body even when the link silently no-ops (seen live while the mesh was still re-establishing a
// recently-rebooted peer). The read-back keys on the SOURCE pair and classifies three outcomes: linked
// (success), a confirmed no-op (FAILURE), and an unreadable mesh list (the only warn-not-fail). A local
// linked row's display `name` is DECORATED ("<name> on <peer>"); the bare source name is in
// `sourceVarName`, so the confirmation signal is a localLinkedHubVariables row whose sourceVarName +
// sourceHubId match this pair (NOT a name match).
private Map _createLinkedMeshVariable(String meshHubId, String meshName) {
    Map beforeJson = _meshJson()
    def availBefore = (beforeJson?.availableLinkedHubVariables instanceof List) ? beforeJson.availableLinkedHubVariables : null
    def localBefore = (beforeJson?.localLinkedHubVariables instanceof List) ? beforeJson.localLinkedHubVariables : null

    def resolveLocal = { List rows ->
        (rows instanceof List) ? rows.find {
            it?.sourceVarName?.toString() == meshName && it?.sourceHubId?.toString() == meshHubId } : null
    }

    // Pre-validate BEFORE the GET (validation-before-side-effect). Two short-circuits, in order:
    //  (a) already linked -- a linked source LEAVES availableLinkedHubVariables (it moves to
    //      localLinkedHubVariables), so check the local linked row by source FIRST; also honor a
    //      still-offered row flagged linkedLocally. No fresh GET, no fresh-success claim.
    //  (b) not offered -- pool readable but no matching row AND not already linked -> reject (an
    //      unoffered pair would otherwise read as "linked" in the read-back and false-succeed).
    def srcBeforeRow = (availBefore != null)
        ? availBefore.find { it.hubId?.toString() == meshHubId && it.name?.toString() == meshName }
        : null
    boolean sourceWasOffered = (srcBeforeRow != null)
    def existingLocal = resolveLocal(localBefore)
    if (existingLocal != null || srcBeforeRow?.linkedLocally == true) {
        def existing = existingLocal
        mcpLog("info", "variables", "hub_create_variable: Hub Mesh variable '${meshName}' from hub ${meshHubId} is already linked${existing ? " as '${existing.name}'" : ''}")
        def already = [
            success: true,
            alreadyLinked: true,
            name: existing?.name?.toString() ?: meshName,
            sourceName: meshName,
            sourceHubId: meshHubId,
            linked: true,
            message: "Hub Mesh variable '${meshName}' shared by hub ${meshHubId} was already linked here${existing ? " as '${existing.name}'" : ''}.",
            note: "This is a linked variable: its source is on the peer hub. Read all linked variables via hub_get_hub_mesh."
        ]
        if (existing == null) already.warnings = ["Already linked, but the linked variable's local name did not resolve from hub_get_hub_mesh localLinkedHubVariables; the returned name is the bare source name and may not identify the linked variable. Verify it with hub_get_hub_mesh."]
        return already
    }
    if (availBefore != null && !sourceWasOffered) {
        throw new IllegalArgumentException(
            "No shared variable with hubId ${meshHubId} + name '${meshName}' is offered in " +
            "hub_get_hub_mesh availableLinkedHubVariables[], and it is not already linked here. Copy the " +
            "hubId + name from an availableLinkedHubVariables[] row and retry.")
    }

    // A 30s read timeout can fire AFTER the hub applied the link, so a throw is an UNKNOWN outcome, not
    // a definite failure: capture it and let the read-back decide (like the no-op path).
    String linkThrew = null
    try {
        hubInternalGetEncoded("/hub2/createLinkedHubVar/${_hubVarPathSegment(meshHubId)}/${_hubVarPathSegment(meshName)}")
    } catch (Exception e) {
        mcpLogError("variables", "hub_create_variable Hub Mesh link GET errored (hub ${meshHubId}, variable ${meshName})", e)
        linkThrew = e.message ?: e.toString()
    }

    // Read-back with a short backoff. Tri-state `linked`: true (proven linked), false (proven still
    // unlinked), null (could not decide -- mesh list unreadable). The link took if a
    // localLinkedHubVariables row now links this source OR the source's availableLinkedHubVariables
    // row is gone / flagged linkedLocally; it did NOT take if that row is still present-and-unlinked.
    Boolean linked = null
    def matchedLocalRow = null
    for (int attempt = 0; attempt < 3; attempt++) {
        Map j = _meshJson()
        def afterRows = (j?.localLinkedHubVariables instanceof List) ? j.localLinkedHubVariables : null
        def avail = (j?.availableLinkedHubVariables instanceof List) ? j.availableLinkedHubVariables : null
        def localRow = resolveLocal(afterRows)
        boolean localHasLink = (localRow != null)
        if (localRow != null) matchedLocalRow = localRow
        Boolean availLinked = null
        if (avail != null) {
            def srcRow = avail.find { it.hubId?.toString() == meshHubId && it.name?.toString() == meshName }
            if (srcRow == null) {
                // Source row absent: "took" only when the pair was offered before this call
                // (sourceWasOffered). A pair that was never offered is absent for a different reason,
                // so its absence is inconclusive here -- fall back to the local-link signal.
                availLinked = sourceWasOffered ? true : null
            } else {
                availLinked = (srcRow.linkedLocally == true)
            }
        }
        if (localHasLink || availLinked == true) {
            linked = true; break
        } else if (availLinked == false) {
            // available list is readable and still offers this source as unlinked, and the name has
            // not appeared locally -> confirmed no-op.
            linked = false
        }
        if (attempt < 2) pauseExecution(500)
    }

    // A link that may have landed adds a local variable that kept pages' variable selectors do not list.
    if (linked != false || linkThrew != null) _nfForgetAllApps(matchedLocalRow?.name?.toString() ?: meshName)

    // Still unlinked is a failure, and so is a thrown GET the read-back could not settle.
    if (linked == false || (linked == null && linkThrew != null)) {
        return _meshLinkFailure("variables", "the shared variable (hub ${meshHubId}, name ${meshName})", "availableLinkedHubVariables", linked, linkThrew)
    }

    // Could not prove linked OR not-linked (mesh list unreadable) -- warn, don't fail.
    def warnings = []
    if (linked == null) {
        warnings << "Sent the link request, but could not confirm it against hub_get_hub_mesh (read-back lag or an unreadable mesh list). Verify with hub_get_hub_mesh."
    } else if (matchedLocalRow == null) {
        // linked==true via the availableLinkedHubVariables "source row disappeared" path, but the local
        // linked row never resolved in the retry window -- so `name` below falls back to the bare source
        // name, which does NOT identify the decorated variable (and could collide with an unrelated local
        // var of the same name). Warn the caller to confirm the real name before using it.
        warnings << "The link was confirmed, but the linked variable's local name did not resolve within the retry window; the returned name is the bare source name and may not identify the linked variable in hub_get_variable / hub_delete_variable. Verify its actual name with hub_get_hub_mesh (localLinkedHubVariables[])."
    }

    // The linked variable is stored under a DECORATED name ("<name> on <peer>"); return THAT as `name`
    // so it can be fed straight to hub_get_variable / hub_delete_variable (the bare source name would
    // not resolve locally). Fall back to the source name only if the decorated row was unresolved.
    def localName = matchedLocalRow?.name?.toString()
    mcpLog("info", "variables", "hub_create_variable: linked Hub Mesh variable '${meshName}' from hub ${meshHubId}")
    return [
        success: true,
        name: localName ?: meshName,
        sourceName: meshName,
        sourceHubId: meshHubId,
        linked: true,
        warnings: warnings ?: null,
        message: "Linked the Hub Mesh variable '${meshName}' shared by hub ${meshHubId}." + (warnings ? " WARNING: see warnings." : ""),
        note: "This is a linked variable: its source is on the peer hub. Read all linked variables via hub_get_hub_mesh."
    ]
}

// Points an existing linked variable at another variable a peer shares, as the pencil on the hub's Hub Mesh page does.
private Map _relinkMeshVariable(String name, String hubId, String source, boolean force) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (!hubId || !source) throw new IllegalArgumentException("Linking '${name}' to another source needs BOTH meshSourceHubId and meshSourceName (the hubId + name of one hub_get_hub_mesh availableLinkedHubVariables[] row).")
        List why = []
        Map mesh = _meshJson(why)
        if (mesh == null) {
            return [success: false, name: name, error: "Could not read the Hub Mesh lists to check the request (${why.join()}); nothing was changed.".toString(),
                    note: "Retry shortly; the hub may be busy or restarting."]
        }
        def isSource = { row -> row.sourceHubId?.toString() == hubId && row.sourceVarName?.toString() == source }
        def current = mesh.localLinkedHubVariables.find { it.name?.toString() == name }
        if (current == null) {
            throw new IllegalArgumentException("'${name}' is not a linked Hub Mesh variable on this hub. Nothing was changed. " +
                "Linked: ${mesh.localLinkedHubVariables.collect { it.name }.join(', ') ?: 'none'}. To make a new link, use hub_create_variable.")
        }
        if (isSource(current)) throw new IllegalArgumentException("'${name}' is already linked to '${source}' on that hub; nothing to change.")
        def offer = mesh.availableLinkedHubVariables.find { it.hubId?.toString() == hubId && it.name?.toString() == source }
        if (offer == null) {
            throw new IllegalArgumentException("No shared variable with hubId ${hubId} + name '${source}' is offered in hub_get_hub_mesh availableLinkedHubVariables[]. Nothing was changed.")
        }
        // The hub renames the variable to "<source> on <peer>" and first deletes whatever has that name, this variable included.
        if (!offer.hubName) return _hubVarsNativeFailure("hub_set_variable", "the Hub Mesh lists do not name the hub that offers '${source}', so the variable's new name is unknown", true)
        String target = "${source} on ${offer.hubName}".toString()
        List rows
        try { rows = _hubVarsNativeModel().variables }
        catch (Exception e) { return _hubVarsNativeFailure("hub_set_variable", _hubVarsModelError(e), true) }
        Map row = rows.find { it instanceof Map && it.name?.toString() == name }
        if (row == null) return _hubVarsGoneFailure(name)
        if (rows.any { it instanceof Map && it.name?.toString() == target }) {
            throw new IllegalArgumentException("Linking '${name}' to '${source}' would name it '${target}', which ${target == name ? 'is its name now' : 'another variable has'}, and the hub deletes the variable that has that name. Nothing was changed. " +
                "Rename '${target}' with newName first, then link ${target == name ? 'it under its new name' : 'again'}.")
        }
        Map users = _hubVarsRenameUsers(name, row, force)
        // Another local variable may already be linked to the new source; that row proves nothing.
        List others = mesh.localLinkedHubVariables.findAll(isSource).collect { it.name }
        String threw = null
        try { hubInternalGetEncoded("/hub2/updateLinkedHubVar/${_hubVarPathSegment(name)}/${_hubVarPathSegment(hubId)}/${_hubVarPathSegment(source)}".toString()) }
        catch (Exception e) {
            mcpLogError("variables", "hub_set_variable: linking '${name}' to another source errored", e)
            threw = _hubErrorMessage(e)
            if (_hubRefused(e)) return [success: false, name: name, error: "The hub refused to link '${name}' to '${source}': ${threw}".toString(), note: "Nothing was changed."]
        }
        _nfForgetAllApps(name)
        def linked = null
        Map after = null
        for (int attempt = 0; attempt < 3 && linked == null; attempt++) {
            if (attempt > 0) pauseExecution(500)
            after = _meshJson()
            linked = after?.localLinkedHubVariables?.find { isSource(it) && !(it.name in others) }
        }
        if (linked == null) {
            List pending = users.rules.findAll { !it.stopped }.collect { [id: it.id, label: it.label] }
            return [success: false, name: name,
                    error: ((threw ? "The call to link '${name}' to '${source}' failed (${threw})" : "The hub answered the call to link '${name}' to '${source}'") +
                        (after == null ? ", and the Hub Mesh lists could not be read back." : ", but the hub does not show the new source.")).toString(),
                    note: ("Read localLinkedHubVariables[] with hub_get_hub_mesh before retrying: the change may still land." +
                        (pending ? " If it did, open each rule in rulesPendingDone and press Done so it listens on the variable's new name." : "")).toString()] + (pending ? [rulesPendingDone: pending] : [:])
        }
        mcpLog("info", "hub-vars", "Linked hub variable '${name}' to '${source}' on hub ${hubId}")
        Map result = [sourceName: source, sourceHubId: hubId, linked: true, previousSourceName: current.sourceVarName, previousSourceHubId: current.sourceHubId]
        return _hubVarsRenamed(name, linked.name.toString(), users, result)
    }.call(null)
}

// Bulk create driver: requires a non-empty List at the batch level, then creates each item in order.
// Per-item try/catch so one failure never aborts the rest -- a malformed item or a bad name/type/value
// fails only itself and carries its own `error`.
private Map _createVariablesBulk(variables) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (!(variables instanceof List) || variables.isEmpty()) {
            throw new IllegalArgumentException("variables must be a non-empty array of {name, type, value} objects.")
        }

        def results = []
        int createdCount = 0
        int failedCount = 0

        variables.eachWithIndex { item, idx ->
            def itemName = (item instanceof Map) ? item.name?.toString()?.trim() : null
            try {
                if (!(item instanceof Map)) {
                    throw new IllegalArgumentException("variables[${idx}] must be an object with name, type, and value.")
                }
                // Unknown keys first, so a misspelt key is named rather than reported as a missing field.
                def unknown = item.keySet().findAll { !(it in ["name", "type", "value"]) }
                if (unknown) {
                    throw new IllegalArgumentException("variables[${idx}] has unknown key(s): ${unknown.join(', ')}. Each item takes name, type and value.")
                }
                _validateHubVarName(itemName)
                def itemType = _validateHubVarType(item.type?.toString())
                _validateInitialValue(itemName, itemType, item.value)

                // Pre-flight existence check (matches the single-create refusal).
                def existing = null
                try { existing = getGlobalVar(itemName) } catch (Exception e) {
                    mcpLog("debug", "hub-vars", "hub_create_variable bulk: getGlobalVar('${itemName}') threw ${e.class.simpleName}: ${e.message}")
                }
                if (existing != null) {
                    throw new IllegalArgumentException(
                        "Hub variable '${itemName}' already exists (type=${existing.type}). Use hub_set_variable to change the value, or pick a different name.")
                }

                def created = _createOneVariable(itemName, itemType, item.value)
                results << [name: itemName, success: true, type: created.type, value: created.value]
                createdCount++
            } catch (Exception e) {
                // Fall back to the array index when the item carried no usable name, so
                // every failed entry is traceable to its request position. Guard the
                // .name read behind the Map check -- a non-Map item has no name property.
                def rawName = (item instanceof Map) ? item.name : null
                Map failed = [name: (itemName ?: rawName ?: "variables[${idx}]"), success: false, error: e.message ?: e.toString()]
                mcpLog("warn", "hub-vars", "hub_create_variable bulk: '${failed.name}' failed: ${failed.error}")
                // A validation refusal is fixed from its error alone; a hub failure needs to say what may have landed.
                if (!(e instanceof IllegalArgumentException)) {
                    failed.note = _hubVarsRefused(e) ? _hubVarsRefusedNote() : _hubVarsUnknownOutcomeNote()
                }
                results << failed
                failedCount++
            }
        }

        Map result = [
            success: failedCount == 0,
            results: results,
            createdCount: createdCount,
            failedCount: failedCount
        ]
        if (failedCount) {
            result.isError = true
            if (createdCount) result.partial = true
            result.error = "${failedCount} of ${results.size()} variables failed: ${results.findAll { !it.success }*.name.join(', ')}. Check each with hub_get_variable before retrying it${createdCount ? '; do not resend the ones that were created' : ''}.".toString()
        }
        return result
    }.call(null)
}

// A null value cannot be stored; an empty String can.
private void _validateInitialValue(String name, String type, value) {
    if (value == null) {
        throw new IllegalArgumentException("Initial value is required")
    }
}

// The hub stores every DateTime as yyyy-MM-dd'T'HH:mm:ss.SSSZ in hub time. A date-only variable holds
// the time 99:99:99.999-9999 and a time-only one the date 9999-99-99; nothing else records the kind.
private String _dateTimeKind(value) {
    String text = value?.toString()
    if (text == null) return null
    if (text.startsWith("9999-99-99T")) return "time"
    if (text.endsWith("T99:99:99.999-9999")) return "date"
    return "datetime"
}

// A DateTime input as [kind, date, time, stored], stored being the hub's string for that kind. Input is
// hub-local, like the hub's own pickers: an offset is ignored and seconds are dropped.
private Map _dateTimeInput(String name, value) {
    _refuseUnknownDateTimeKeys(value)
    String dateStr = null
    String timeStr = null
    if (value instanceof Map) {
        dateStr = value.date?.toString()?.trim() ?: null
        timeStr = value.time?.toString()?.trim() ?: null
    } else if (value != null) {
        String s = value.toString().trim()
        if (s.startsWith("9999-99-99T")) timeStr = s.substring(11)
        else if (s.endsWith("T99:99:99.999-9999")) dateStr = s.take(s.length() - 18)
        else if (s.contains("T") || s.contains(" ")) {
            def parts = s.split(s.contains("T") ? "T" : " ", 2)
            dateStr = parts[0]
            timeStr = parts[1]
        } else if (s.contains(":")) timeStr = s
        else if (s) dateStr = s
    }
    def zone = location.timeZone
    boolean valid = (dateStr != null || timeStr != null) &&
        (timeStr == null || timeStr ==~ /(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?(?:Z|[+-](?:[01]\d|2[0-3]):?[0-5]\d)?/)
    String hm = timeStr?.take(5)
    // Round-trip each parse: a lenient one would accept 2026-13-45 or a time in a DST gap.
    Date when = null
    if (valid) {
        String fmt = dateStr != null && hm != null ? "yyyy-MM-dd HH:mm" : (dateStr != null ? "yyyy-MM-dd" : "HH:mm")
        String text = [dateStr, hm].findAll { it != null }.join(" ")
        try { when = Date.parse(fmt, text, zone) } catch (Exception ignored) { }
        if (when == null || when.format(fmt, zone) != text) valid = false
    }
    if (!valid) {
        throw new IllegalArgumentException(
            "DateTime variable '${name}' requires a valid date and time, date, or time: pass '2026-05-06T12:00', " +
            "'2026-05-06', '12:00', a {date, time} map with either or both, or a value as hub_get_variable returns it. Got: ${value}")
    }
    if (dateStr != null && hm != null) return [kind: "datetime", date: dateStr, time: hm, stored: when.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ", zone)]
    if (dateStr != null) return [kind: "date", date: dateStr, time: null, stored: "${dateStr}T99:99:99.999-9999".toString()]
    return [kind: "time", date: null, time: hm, stored: "9999-99-99T${hm}:00.000${new Date().format('Z', zone)}".toString()]
}

// A misspelt key would otherwise be dropped and the value read as a different kind; a JSON array is no
// DateTime form at all.
private void _refuseUnknownDateTimeKeys(value) {
    if (value instanceof List) throw new IllegalArgumentException("A DateTime value must be text or a {date, time} map, not a JSON array.")
    if (!(value instanceof Map)) return
    def unknown = value.keySet().collect { it?.toString() } - ["date", "time"]
    if (unknown) {
        throw new IllegalArgumentException("DateTime value accepts only the keys date and time; unknown: ${unknown.join(', ')}")
    }
}

// One create POST, then one read-back that must match the requested type, value and DateTime kind.
// The value is sent as hub_set_variable sends it (canonical text; the hub checks it against the type).
// Throws on validation, a refused POST, or a read-back that disagrees.
private Map _createOneVariable(String name, String type, value) {
    def expectedType = [Number: "integer", Decimal: "bigdecimal", String: "string", Boolean: "boolean", DateTime: "datetime"][type]
    Map dt = (expectedType == "datetime") ? _dateTimeInput(name, value) : null
    String text = (dt != null) ? dt.stored : _hubVarValueText(name, expectedType, value)
    Map body = [name: name, type: expectedType, value: text]
    if (dt != null) body.putAll(_dateTimeBody(dt))
    try { _hubVarsNativePost("create", body) }
    catch (Exception e) {
        if (!_hubVarsRefused(e)) _nfForgetAllApps(name)
        throw _hubVarsWithTypeHint(e, name, expectedType)
    }
    _nfForgetAllApps(name)

    def created = null
    try { created = getGlobalVar(name) } catch (Exception e) {
        mcpLog("debug", "hub-vars", "hub_create_variable: post-write getGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
    }
    if (created == null) {
        throw new IllegalStateException("hub_create_variable: the hub accepted the create, but '${name}' is not visible via getGlobalVar.")
    }
    boolean matches = created.type?.toString()?.toLowerCase() == expectedType
    String createdText = created.value?.toString()
    if (dt?.kind == "date") {
        matches = matches && _dateTimeKind(createdText) == "date" && createdText.take(10) == dt.date
    } else if (dt?.kind == "time") {
        matches = matches && _dateTimeKind(createdText) == "time" && createdText.substring(11, 16) == dt.time
    } else if (dt != null) {
        // Date and hour:minute: the offset text follows the hub zone.
        matches = matches && _dateTimeKind(createdText) == "datetime" && createdText.take(16) == dt.stored.take(16)
    } else if (expectedType in ["integer", "bigdecimal"]) {
        try { matches = matches && new BigDecimal(createdText).compareTo(new BigDecimal(text)) == 0 }
        catch (Exception ignored) { matches = false }
    } else {
        matches = matches && createdText == text
    }
    if (!matches) throw new IllegalStateException(
        "hub_create_variable: '${name}' exists, but reads type=${created.type}, value=${created.value}; " +
        "requested type=${expectedType}, value=${value}. Repair it with hub_set_variable, or delete it with hub_delete_variable before creating it again.")

    mcpLog("info", "hub-vars", "Created hub variable '${name}' type=${type} value=${value}")
    Map result = [
        success: true,
        name: name,
        type: type,
        value: created.value,
        source: "hub",
        message: "Variable '${name}' (${type}) created with initial value ${created.value}."
    ]
    if (dt != null) result.dateTimeKind = dt.kind
    return result
}

def toolCreateConnector(args) {
    args = args ?: [:]
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        requireDestructiveConfirm(args.confirm)
        def name = args.name?.toString()?.trim()
        if (!name) throw new IllegalArgumentException("Variable name is required")
        def requestedType = args.connectorType?.toString()?.trim()

        def existing
        try { existing = getGlobalVar(name) }
        catch (Exception e) { return _hubVarsLookupFailure("hub_create_connector", name, e) }
        if (existing == null) {
            throw new IllegalArgumentException("Hub variable '${name}' does not exist. Create it first with hub_create_variable.")
        }
        if (existing.deviceId != null) {
            Map already = [
                success: true,
                name: name,
                deviceId: existing.deviceId,
                attribute: existing.attribute,
                alreadyExists: true,
                message: "Connector for '${name}' already exists (deviceId=${existing.deviceId})."
            ]
            if (!requestedType) return already
            // Only the Hub Variables model names the existing connector's type.
            def existingRow
            try { existingRow = _hubVarsNativeRow(_hubVarsNativeModel(), name) }
            catch (Exception e) {
                return _hubVarsNativeFailure("hub_create_connector", "'${name}' already has a connector (deviceId=${existing.deviceId}), and its type could not be read to compare with '${requestedType}': ${e.message ?: e.class.simpleName}", true)
            }
            def offered = existingRow.connectorOptions
            def offeredType = offered?.find { it?.toString()?.equalsIgnoreCase(requestedType) }
            if (offered && !offeredType) {
                throw new IllegalArgumentException("Unsupported connector type '${requestedType}' for '${name}'. The hub offers: ${offered.join(', ')}. See hub_get_tool_guide(section='variables').")
            }
            def existingType = existingRow.connectorType?.toString()
            if (existingType?.equalsIgnoreCase(requestedType)) return already + [connectorType: existingType]
            return _hubVarsFailureWithNote("hub_create_connector",
                "'${name}' already has a '${existingType}' connector (deviceId=${existing.deviceId}), not '${offeredType ?: requestedType}'.",
                "Nothing was changed. To change its type, delete the connector with hub_delete_connector, then create it again with connectorType='${offeredType ?: requestedType}'. The new connector is a new device, so apps that used the old one must be pointed at it.") +
                [name: name, deviceId: existing.deviceId, connectorType: existingType]
        }

        def nativeModel
        try { nativeModel = _hubVarsNativeModel() }
        catch (Exception e) { return _hubVarsNativeFailure("hub_create_connector", _hubVarsModelError(e), true) }
        def row
        try { row = _hubVarsNativeRow(nativeModel, name) }
        catch (Exception e) { return _hubVarsNativeFailure("hub_create_connector", e.message ?: e.class.simpleName, true) }
        if (!(row.connectorOptions instanceof List) || row.connectorOptions.isEmpty()) {
            return _hubVarsNativeFailure("hub_create_connector", "Hub Variables did not offer connector types for '${name}'", true)
        }
        def chosenType = requestedType ? (row.connectorOptions.find { it?.toString()?.equalsIgnoreCase(requestedType) } ?: requestedType)
            : (row.connectorOptions.contains("Variable") ? "Variable" : row.connectorOptions[0].toString())
        if (!row.connectorOptions.contains(chosenType)) {
            throw new IllegalArgumentException("Unsupported connector type '${chosenType}' for '${name}'. The hub offers: ${row.connectorOptions.join(', ')}. See hub_get_tool_guide(section='variables').")
        }
        try { _hubVarsNativePost("createConnector", [name: name, connectorType: chosenType]) }
        catch (Exception e) { return _hubVarsPostFailure("hub_create_connector", e) }

        def after = null
        try { after = getGlobalVar(name) } catch (Exception e) {
            mcpLog("debug", "hub-vars", "hub_create_connector: post-write getGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
        }
        if (after?.deviceId == null) {
            return _hubVarsNativeFailure("hub_create_connector", "the hub accepted the '${chosenType}' connector create, but '${name}' still has no deviceId.")
        }

        mcpLog("info", "hub-vars", "Created connector for '${name}' (deviceId=${after.deviceId}, attribute=${after.attribute}, capab=${chosenType})")
        return [
            success: true,
            name: name,
            deviceId: after.deviceId,
            attribute: after.attribute,
            connectorType: chosenType,
            message: "Connector created for '${name}' (deviceId=${after.deviceId})."
        ]
    }.call(null)
}

def toolRemoveConnector(args) {
    requireDestructiveConfirm(args?.confirm)
    def name = args?.name?.toString()?.trim()
    if (!name) throw new IllegalArgumentException("Variable name is required")
    boolean force = args?.force == true

    def existing
    try { existing = getGlobalVar(name) }
    catch (Exception e) { return _hubVarsLookupFailure("hub_delete_connector", name, e) }
    if (existing == null) {
        throw new IllegalArgumentException("Hub variable '${name}' does not exist.")
    }
    if (existing.deviceId == null) {
        return [
            success: true,
            name: name,
            alreadyRemoved: true,
            message: "Variable '${name}' has no connector to remove."
        ]
    }

    def deviceId = existing.deviceId
    def nativeModel
    try { nativeModel = _hubVarsNativeModel() }
    catch (Exception e) { return _hubVarsNativeFailure("hub_delete_connector", _hubVarsModelError(e), true) }
    List connectorApps = null
    String registryError = null
    try { connectorApps = _hubVarsNativeConsumers(_hubVarsNativeRow(nativeModel, name), "connectorUsedBy") }
    catch (IllegalStateException e) {
        registryError = e.message
        mcpLog("warn", "hub-vars", "hub_delete_connector: connector in-use read failed for '${name}': ${e.message}")
    }
    if (!force && connectorApps == null) {
        throw new IllegalArgumentException("Could not read which apps use the connector for '${name}' (${registryError}), so whether deleting it breaks an app is unknown. Retry, or pass force=true to delete anyway. See hub_get_tool_guide(section='variables').")
    }
    if (!force && connectorApps) {
        throw new IllegalArgumentException("The connector for '${name}' is in use by ${_hubVarsConsumerText(connectorApps)}. Deleting it breaks those apps. Update or remove them first, or pass force=true to delete anyway. See hub_get_tool_guide(section='variables').")
    }
    try { _hubVarsNativePost("removeConnector", [name: name, acknowledgeUse: force]) }
    catch (Exception e) { return _hubVarsPostFailure("hub_delete_connector", e) }

    // A removal the hub accepted but did not apply must never report success.
    def after
    try { after = getGlobalVar(name) }
    catch (Exception e) { return _hubVarsNativeFailure("hub_delete_connector", "could not verify '${name}' connector removal: ${e.message}") }
    if (after == null) return _hubVarsNativeFailure("hub_delete_connector", "'${name}' is no longer readable after connector removal")
    if (after.deviceId != null) {
        return _hubVarsNativeFailure("hub_delete_connector", "the hub accepted the connector removal, but variable '${name}' still has deviceId=${after.deviceId}")
    }

    boolean forcedPastUse = force && (connectorApps == null || connectorApps)
    String forcedNote = forcedPastUse ? " (forced; connector in-use: ${connectorApps == null ? 'unreadable' : _hubVarsConsumerText(connectorApps)})" : ""
    mcpLog(forcedNote ? "warn" : "info", "hub-vars", "Removed connector for '${name}' (deviceId=${deviceId})${forcedNote}")
    def result = [
        success: true,
        name: name,
        deviceId: deviceId,
        deviceDeleted: true,
        brokenConsumers: (force && connectorApps) ? connectorApps : null,
        consumersUnknown: (force && connectorApps == null) ?: null,
        message: "Connector for '${name}' (deviceId=${deviceId}) removed. Variable itself is unchanged."
    ]
    if (_hubVarsNoConnectorLeft()) result.note = _hubVarsLastConnectorNote()
    return result
}

// True when no hub variable has a connector any more. Removing the last connector makes the hub
// also delete its "Variable Connectors" device, and that deletion recurses through the driver's
// childRemoved() until it logs a StackOverflowError; the hub's own Remove connector does the same.
private boolean _hubVarsNoConnectorLeft() {
    try { return !(getAllGlobalVars()?.values()?.any { it?.deviceId != null }) }
    catch (Exception e) { return false }
}

private String _hubVarsLastConnectorNote() {
    return "This was the hub's last variable connector, so the hub also removed its 'Variable Connectors' device, and Hubitat logs a java.lang.StackOverflowError (childRemoved) while doing that, as its own Remove connector button does. The connector is removed."
}

// increment sends the sum with the stored text it was computed from as expectedValue. A 409 means another
// write landed in between and this one changed nothing, so it reads the new text and tries again.
private Map _incrementHubVariable(String name, increment) {
    BigDecimal amount
    try { amount = new BigDecimal(increment.toString().trim()) }
    catch (Exception e) { throw new IllegalArgumentException("increment must be a number (negative to subtract), got: ${increment}") }
    // Adding a number such as 1e999999999 builds every one of its digits.
    if (_plainTextLength(amount) > 1024) {
        throw new IllegalArgumentException("increment ${increment} is longer than the 1024 characters a hub variable holds when written out in digits.")
    }
    def hv
    try { hv = getGlobalVar(name) } catch (Exception e) {
        mcpLogError("variables", "getGlobalVar failed for '${name}'", e)
        return [success: false, isError: true, name: name, error: "Could not read hub variable '${name}': ${e.message ?: e}", note: "Nothing was changed. Retry."]
    }
    if (hv == null) throw new IllegalArgumentException("increment applies only to hub variables; '${name}' is not a hub variable.")
    String type = hv.type?.toString()?.toLowerCase()
    if (!(type in ["integer", "bigdecimal"])) throw new IllegalArgumentException("increment needs a Number or Decimal hub variable; '${name}' is ${hv.type}.")
    if (type == "integer" && amount.stripTrailingZeros().scale() > 0) {
        throw new IllegalArgumentException("'${name}' is a Number, which holds whole numbers; increment must be a whole number, got: ${increment}")
    }
    int attempts = 5
    for (int attempt = 1; attempt <= attempts; attempt++) {
        Map row
        try { row = _hubVarsCurrentRow(name) }
        catch (Exception e) { return _hubVarsNativeFailure("hub_set_variable", _hubVarsModelError(e), true) }
        if (row == null) return _hubVarsGoneFailure(name)
        if (_hubVarSourceGone(row)) return _hubVarsSourceGoneFailure(name)
        String before = row.value?.toString()
        String setFirst = "Nothing was changed. Set a number with value first, then increment."
        if (before == null) return _hubVarsFailureWithNote("hub_set_variable", "'${name}' holds no value, so nothing was added.", setFirst)
        BigDecimal current
        try { current = new BigDecimal(before.trim()) }
        catch (Exception e) { return _hubVarsFailureWithNote("hub_set_variable", "'${name}' holds '${before}', which is not a number, so nothing was added.", setFirst) }
        if (_plainTextLength(current) > 1024) {
            return _hubVarsFailureWithNote("hub_set_variable", "'${name}' holds '${before}', which is longer than 1024 characters written out in digits, so nothing was added.", setFirst)
        }
        String text
        try { text = (type == "integer") ? current.add(amount).longValueExact().toString() : _decimalText(current.add(amount)) }
        catch (ArithmeticException e) {
            throw new IllegalArgumentException("'${name}' holds ${before}; adding ${increment} leaves the Number range (-9223372036854775808..9223372036854775807).")
        }
        try { _hubVarsNativePost("update", [name: name, value: text, expectedValue: before]) }
        catch (Exception e) {
            if (_hubVarsStatus(e) != 409) return _hubVarsPostFailure("hub_set_variable", e)
            mcpLog("debug", "hub-vars", "hub_set_variable increment: '${name}' changed before the write (409), attempt ${attempt} of ${attempts}")
            if (attempt < attempts) continue
            return _hubVarsNativeFailure("hub_set_variable",
                "'${name}' changed between each read and write in ${attempts} attempts, so nothing was added.", true)
        }
        mcpLog("info", "hub-vars", "Incremented hub variable '${name}' by ${amount}: ${before} -> ${text}")
        return [success: true, name: name, source: "hub", type: hv.type, increment: amount,
                previousValue: _hubVarTypedValue(type, before), value: _hubVarTypedValue(type, text)] + _hubVarLinkedResult(name, row)
    }
}

// newName renames a hub variable: the hub keeps its value and connector, and its earlier change events
// stay under the old name. The hub's rename repoints a Rule Machine rule's settings to the new name but not a running
// rule's subscription, which stays on variable:<old name> until the rule's Done runs again; so each running or paused
// rule that uses the variable gets one Done. Other apps' handling of a rename is not verified, so they need force.
private Map _renameHubVariable(String name, newName, boolean force) {
    if (!(newName instanceof CharSequence) || !newName.toString().trim()) {
        throw new IllegalArgumentException("newName must be a non-blank string, got: ${newName}")
    }
    // The hub accepts a rename to the same name, but the rules' Done then finds them still on variable:<name> and
    // reports a failure that did not happen. A case-only change is a real rename.
    String target = newName.toString().trim()
    if (target == name) throw new IllegalArgumentException("newName is the variable's current name; nothing to rename.")
    def hv
    try { hv = getGlobalVar(name) } catch (Exception e) {
        return _hubVarsLookupFailure("hub_set_variable", name, e) + [name: name]
    }
    if (hv == null) throw new IllegalArgumentException("newName renames hub variables only; '${name}' is not a hub variable.")
    Map row
    try { row = _hubVarsCurrentRow(name) }
    catch (Exception e) { return _hubVarsNativeFailure("hub_set_variable", _hubVarsModelError(e), true) }
    if (row == null) return _hubVarsGoneFailure(name)
    Map users = _hubVarsRenameUsers(name, row, force)
    try { _hubVarsNativePost("rename", [name: name, newName: target]) }
    catch (Exception e) {
        if (_hubVarsRefused(e)) return _hubVarsPostFailure("hub_set_variable", e)
        _nfForgetAllApps(name)
        List pending = users.rules.findAll { !it.stopped }.collect { [id: it.id, label: it.label] }
        String doneText = pending ? " Then open each rule in rulesPendingDone and press Done so it listens on '${target}'." : ""
        Map failure = _hubVarsFailureWithNote("hub_set_variable", e.message ?: e.class.simpleName,
            ("The hub may or may not have renamed it; check both '${name}' and '${target}' with hub_get_variable before retrying. " +
             "If '${target}' exists and '${name}' does not, the rename landed: do not rename again.${doneText} If '${name}' still exists, retry the rename.").toString())
        if (pending) failure.rulesPendingDone = pending
        return failure
    }
    mcpLog("info", "hub-vars", "Renamed hub variable '${name}' to '${target}'")
    _nfForgetAllApps(name)
    return _hubVarsRenamed(name, target, users, [source: "hub"])
}

// After a rename landed: one Done for each running or paused rule that uses the variable, then the result with `extra` in it.
private Map _hubVarsRenamed(String name, String target, Map users, Map extra) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        List updated = [], notUpdated = []
        users.rules.findAll { !it.stopped }.each { rule ->
            String reason = _hubVarsRenameDone(rule, name, target)
            if (reason == null) updated << [id: rule.id, label: rule.label]
            else notUpdated << [id: rule.id, label: rule.label, reason: reason]
        }
        List stopped = users.rules.findAll { it.stopped }.collect { [id: it.id, label: it.label] }
        Map lists = [rulesUpdated: updated, rulesStopped: stopped, appsNotUpdated: users.others.collect { [id: it.id, label: it.label] }].findAll { k, v -> v }
        String events = "Change events from before the rename stay under variable:${name}; later ones are under variable:${target}."
        String stoppedText = stopped ? " Stopped rules in rulesStopped were left stopped; they listen on the new name once started." : ""
        String forcedText = users.others ? " The apps in appsNotUpdated were renamed past with force; check that each still works." : ""
        if (users.unknown) forcedText += " Which apps use the variable could not be read, so none was updated; check its rules with hub_get_variable(includeDependents=true)."
        if (notUpdated) {
            String text = "hub_set_variable: renamed '${name}' to '${target}', but ${notUpdated.size() == 1 ? 'this rule may still listen' : 'these rules may still listen'} on the old name: " +
                notUpdated.collect { "${it.label} (id=${it.id}): ${it.reason}" }.join("; ")
            mcpLog("warn", "hub-vars", text)
            return [success: false, isError: true, renamed: true, name: target, previousName: name] + extra + lists + [rulesNotUpdated: notUpdated, error: text,
                    note: "The variable WAS renamed; do not rename it again. Open each rule in rulesNotUpdated and press Done (or Stop, then Start) so it listens on '${target}'.${stoppedText}${forcedText} ${events} See hub_get_tool_guide(section='variables').".toString()]
        }
        return [success: true, name: target, previousName: name] + extra + lists + [note: "${events}${stoppedText}${forcedText}".toString()]
    }.call(null)
}

// The apps that use the variable directly (usedBy), each classified from its App Status page. Apps using it through
// its connector reference the device id, which a rename keeps, so they are not read. Throws, before anything is
// written, when an app is protected, or is not a Rule Machine rule or cannot be classified and force is not set.
private Map _hubVarsRenameUsers(String name, Map row, boolean force) {
    List apps
    try { apps = _hubVarsNativeConsumers(row, "usedBy").unique { it.id } }
    catch (Exception e) {
        if (!force) throw new IllegalArgumentException("Could not read which apps use '${name}' (${e.message}), so whether a rule would keep listening on the old name is unknown. Retry, or pass force=true to rename anyway. See hub_get_tool_guide(section='variables').")
        return [rules: [], others: [], unknown: true]
    }
    // A rename rewrites every user's settings, so a protected user refuses it; force covers unverified apps, not protection.
    if (apps) {
        Set<String> protectedIds = _protectedAppIds()
        apps.each { _requireUnprotectedAppMutation(it.id, "rename hub variable '${name}', which it uses", protectedIds) }
    }
    List rules = [], others = []
    apps.each { app ->
        Map seen = _hubVarsRenameUser(app, name)
        if (seen.reason == null) rules << seen else others << seen
    }
    if (others && !force) {
        throw new IllegalArgumentException("'${name}' is used by apps whose handling of a rename is not verified: " +
            others.collect { "${it.label} (id=${it.id}): ${it.reason}" }.join("; ") +
            ". Nothing was changed. Pass force=true to rename anyway, then check those apps. See hub_get_tool_guide(section='variables').")
    }
    return [rules: rules, others: others, unknown: false]
}

// A Rule Machine rule as [id, label, stopped, paused, subscribed]; anything else carries the reason it is not one.
// subscribed: the rule listens on variable:<name> (a trigger), so after Done it must listen on the new name.
private Map _hubVarsRenameUser(Map app, String name) {
    Map base = [id: app.id, label: app.label]
    if (!app.id.toString().isInteger()) return base + [reason: "its app id is not a number"]
    Integer id = app.id.toString().toInteger()
    Map raw, status
    try {
        raw = _rmFetchStatusJson(id)
        status = _appStatusRead(id, raw)
    } catch (Exception e) { return base + [reason: "its status page could not be read (${e.message ?: e.class.simpleName})".toString()] }
    if (status.installedApp?.namespace != "hubitat" || status.installedApp?.typeName != "Rule-5.1") return base + [reason: "not a Rule Machine rule"]
    Map flags = _hubVarsRuleFlags(status)
    if (flags == null) return base + [reason: "its stopped and paused state could not be read"]
    return base + flags + [subscribed: _hubVarsSubscribes(raw?.eventSubscriptions, name)]
}

// The hub's own list (unmasked) and an exact match: variable:Foo must not match variable:FooBar.
private boolean _hubVarsSubscribes(subscriptions, String name) {
    String event = "variable:${name}"
    return subscriptions instanceof List && subscriptions.any { it instanceof Map && it.name?.toString() == event }
}

// [stopped, paused] from an App Status read, or null when either is unreadable. An absent flag is false: a rule that
// was never paused has no paused entry.
private Map _hubVarsRuleFlags(Map status) {
    Map stopped = _appStatusFlag(status, "stopped")
    Map paused = _appStatusFlag(status, "paused")
    if (stopped.missing || (stopped.present && stopped.value == null) || (paused.present && paused.value == null)) return null
    return [stopped: stopped.value == true, paused: paused.value == true]
}

// Presses the rule's Done once, the way its page does, then checks it no longer subscribes to variable:<old name>,
// subscribes to variable:<new name> if it was triggered by the old one, and is still running or paused as before.
// A rule that only uses the variable in an action or condition has no subscription to move; the hub then sends
// eventSubscriptions as null, so a missing list is checked only through the new-name test. Returns why it failed,
// or null. A Done that failed is never resent: it may have landed.
private String _hubVarsRenameDone(Map rule, String oldName, String newName) {
    Integer id = rule.id.toString().toInteger()
    try {
        def done = hubInternalPostFormRaw("/installedapp/update/json", "id=${id}&_action_update=Done&_cancellable=true".toString())
        def status = done instanceof Map ? done.status : null
        if (status != null && status.toString().isInteger() && status.toString().toInteger() >= 400) return "its Done was rejected (HTTP ${status})".toString()
        def body = done instanceof Map ? done.data : null
        if (!(body instanceof Map) && body != null && body.toString().trim()) {
            try { new groovy.json.JsonSlurper().parseText(body.toString()) }
            catch (Exception e) { return "its Done answered with a page that is not the rule's response, so whether it ran is unknown" }
        }
    } catch (Exception e) { return "its Done failed (${_hubErrorMessage(e)})".toString() }
    Map raw, status
    try {
        raw = _rmFetchStatusJson(id)
        status = _appStatusRead(id, raw)
    } catch (Exception e) { return "its subscriptions could not be read after Done (${e.message ?: e.class.simpleName})".toString() }
    if (_hubVarsSubscribes(raw.eventSubscriptions, oldName)) return "it still subscribes to variable:${oldName} after Done".toString()
    if (rule.subscribed && !_hubVarsSubscribes(raw.eventSubscriptions, newName)) return "it does not subscribe to variable:${newName} after Done".toString()
    Map flags = _hubVarsRuleFlags(status)
    if (flags == null) return "its stopped and paused state could not be read after Done"
    if (flags.stopped != rule.stopped || flags.paused != rule.paused) {
        return "Done left it ${flags.stopped ? 'stopped' : flags.paused ? 'paused' : 'running'} (it was ${rule.paused ? 'paused' : 'running'}); set it back with hub_call_rule".toString()
    }
    return null
}

def toolSetVariable(Map args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        args = args ?: [:]
        // Trimmed as create and delete trim it: an untrimmed name misses the hub variable.
        String name = args.name?.toString()?.trim()
        if (!name) throw new IllegalArgumentException("name is required")
        // A `value` key that is PRESENT (even null) is a value write -- omitting the key entirely is the
        // only way to skip the value leg. This preserves the legacy "set a rule_engine var to null" path
        // while still letting meshShared stand alone.
        boolean hasValue = args.containsKey("value")
        boolean hasMeshShared = args.containsKey("meshShared")

        // VALIDATION FIRST -- everything below throws before any hub call / state write, so a rejected
        // call can be corrected and retried without a half-applied change.
        boolean hasMeshSource = args.containsKey("meshSourceHubId") || args.containsKey("meshSourceName")
        if (args.containsKey("force")) {
            if (!args.containsKey("newName") && !hasMeshSource) throw new IllegalArgumentException("force applies only to a rename (newName) or a new mesh source (meshSourceHubId + meshSourceName); drop it from this call.")
            if (!(args.force instanceof Boolean)) throw new IllegalArgumentException("force must be a boolean (true or false), got: ${args.force}")
        }
        if (args.containsKey("newName")) {
            if (hasValue || hasMeshShared || args.containsKey("increment") || hasMeshSource) {
                throw new IllegalArgumentException("newName runs on its own; send value, increment, meshShared or a new mesh source on a separate call.")
            }
            return _renameHubVariable(name, args.newName, args.force == true)
        }
        if (args.containsKey("increment")) {
            if (hasValue || hasMeshShared || hasMeshSource) {
                throw new IllegalArgumentException("increment runs on its own; send value, meshShared or a new mesh source on a separate call.")
            }
            return _incrementHubVariable(name, args.increment)
        }
        if (hasMeshSource) {
            if (hasValue || hasMeshShared) throw new IllegalArgumentException("meshSourceHubId and meshSourceName run on their own; send value or meshShared on a separate call.")
            return _relinkMeshVariable(name, args.meshSourceHubId?.toString()?.trim(), args.meshSourceName?.toString()?.trim(), args.force == true)
        }
        if (!hasValue && !hasMeshShared) {
            throw new IllegalArgumentException("Provide value, meshShared, or both (or increment, newName or meshSourceHubId + meshSourceName on its own).")
        }
        if (hasMeshShared && !(args.meshShared instanceof Boolean)) {
            throw new IllegalArgumentException("meshShared must be a boolean (true or false), got: ${args.meshShared}")
        }
        // Hub Mesh sharing applies only to HUB variables -- reject it on a rule-only var up front (before
        // the value leg runs), so meshShared never silently no-ops against a rule_engine variable. A THROW
        // from getGlobalVar is transient/unknown, NOT proof the name is not a hub variable -- distinguish it
        // from a genuine null so a lookup blip does not misreport the variable as absent.
        if (hasMeshShared) {
            def hv = null
            boolean lookupThrew = false
            String lookupErr = null
            try { hv = getGlobalVar(name) } catch (Exception e) {
                lookupThrew = true
                lookupErr = e.message ?: e.toString()
                mcpLog("debug", "hub-vars", "hub_set_variable: getGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
            }
            if (lookupThrew) {
                throw new IllegalArgumentException(
                    "Unable to verify whether '${name}' is a hub variable (getGlobalVar errored: ${lookupErr}). " +
                    "Retry, or drop meshShared.")
            }
            if (hv == null) {
                throw new IllegalArgumentException(
                    "meshShared applies only to hub variables; '${name}' is not a hub variable. " +
                    "Create it with hub_create_variable first, or drop meshShared.")
            }
        }

        def result = hasValue ? _setVariableValueLeg(name, args.value, args.name) : [success: true, name: name, source: "hub"]
        if (result.success != true) return result

        if (hasMeshShared) {
            String valueNote = result.note
            // What each failed share still says about the value leg, a gone source included.
            Map valueFacts = result.linked ? [linked: true] : [:]
            boolean share = (args.meshShared == true)
            // A throw is an UNKNOWN outcome (a read timeout can fire after the hub applied it), not proof the
            // change did not happen -- capture it and let the sharedHubVariables read-back classify.
            String meshThrew = null
            try {
                hubInternalGetEncoded("/hub2/${share ? 'addVarToMesh' : 'removeVarFromMesh'}/${_hubVarPathSegment(name)}")
            } catch (Exception e) {
                mcpLogError("variables", "hub_set_variable Hub Mesh ${share ? 'share' : 'unshare'} errored for '${name}'", e)
                meshThrew = e.message ?: e.toString()
            }
            result.meshShared = share
            // Read-back against sharedHubVariables (THIS hub's own state, so a readable disagreement is a real
            // no-op, not lag). present: true/false readable, null unreadable.
            def sharedNames = _meshSharedHubVarNames()
            Boolean present = (sharedNames != null) ? sharedNames.contains(name) : null
            String verb = share ? 'share' : 'unshare'
            def valueLegNote = "${valueNote ? valueNote + ' ' : ''}The value leg${hasValue ? ' committed' : ' was not requested'}"

            if (meshThrew != null) {
                if (present != null && present == share) {
                    // The call errored but the hub applied it anyway (timeout fired post-commit).
                    result.meshShareConfirmed = true
                    result.note = "The Hub Mesh ${verb} call errored (${meshThrew}) but the sharedHubVariables read-back confirms it applied."
                } else if (present != null && present != share) {
                    // Errored AND provably not applied -> a real failure.
                    return [success: false, isError: true, name: name, meshShared: share, meshShareConfirmed: false,
                            valueApplied: hasValue ? result.value : null] + valueFacts + [
                            error: "Failed to ${verb} hub variable '${name}' over Hub Mesh: ${meshThrew}",
                            note: "${valueLegNote}; the mesh ${verb} did not take (sharedHubVariables shows '${name}' is ${present ? 'still shared' : 'not shared'}). Retry, and verify Hub Mesh is enabled; read the state with hub_get_hub_mesh."]
                } else {
                    // Errored and unreadable -> UNKNOWN; may have applied, so do not claim it did not happen.
                    return [success: false, isError: true, name: name, meshShared: share, meshShareConfirmed: null,
                            valueApplied: hasValue ? result.value : null] + valueFacts + [
                            error: "The Hub Mesh ${verb} of hub variable '${name}' errored: ${meshThrew}",
                            note: "${valueLegNote}. The mesh ${verb} MAY have applied (a read timeout can fire after the hub commits) -- verify with hub_get_hub_mesh rather than assuming it failed. This is usually transient: Hub Mesh takes time to re-establish a peer connection after a peer reboots or updates."]
                }
            } else if (present == null) {
                // No throw, but the read-back is unreadable -> warn-not-fail (confirmation unknown).
                result.meshShareConfirmed = null
                result.note = "Hub Mesh ${verb} was sent, but the sharedHubVariables list was unreadable so it could not be confirmed. Re-check with hub_get_hub_mesh."
            } else if (present == share) {
                result.meshShareConfirmed = true
            } else {
                // No throw, readable, and it DISAGREES with the request. This is this hub's own state, so a
                // confirmed mismatch is a real failure (mirroring the link paths' confirmed no-op).
                return [success: false, isError: true, name: name, meshShared: share, meshShareConfirmed: false,
                        valueApplied: hasValue ? result.value : null] + valueFacts + [
                        error: "Hub Mesh ${verb} of '${name}' did not take: sharedHubVariables shows it is ${present ? 'still shared' : 'not shared'} after the request.",
                        note: "${valueNote ? valueNote + ' ' : ''}This is this hub's own state, so the change did not apply. Retry, and verify Hub Mesh is enabled; read the state with hub_get_hub_mesh."]
            }
            if (!share) {
                // Why warn on unshare: the owner hub cannot see which peers linked the variable, so a linking
                // hub keeps a STALE local copy after unsharing. Warn, never block.
                def caution = ("Unshared over Hub Mesh: this hub cannot see which peers linked '${name}', and any hub that linked it " +
                    "keeps a STALE local copy (its last value, no orphan flag; a consuming app there keeps reading it). For a clean " +
                    "teardown, unlink the copy on those hubs first (hub_delete_variable there), then unshare here.").toString()
                result.note = result.note ? "${result.note} ${caution}".toString() : caution
            }
            if (valueNote && !result.note.contains(valueNote)) result.note = "${valueNote} ${result.note}".toString()
        }
        return result
    }.call(null)
}

// Value-write leg. An existing hub variable is written only as a hub variable: a write the hub refuses
// is a failure, never a silent rule_engine copy. Any other name is refused, or, while the legacy engine is
// shown, keeps the rule_engine fallback that engine reads.
private Map _setVariableValueLeg(String name, value, given) {
    def hubVar = null
    try { hubVar = getGlobalVar(name) } catch (Exception e) {
        mcpLog("warn", "hub-vars", "hub_set_variable: getGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
        return [success: false, isError: true, name: name,
                error: "hub_set_variable: could not read whether '${name}' is a hub variable: ${e.message ?: e.class.simpleName}",
                note: "Nothing was changed; retry. See hub_get_tool_guide(section='variables')."]
    }
    if (hubVar != null) return _setHubVariableValue(name, hubVar, value)
    if (!_legacyEngineShown()) {
        // A running legacy rule reads a hub variable before its own of the same name, so creating one would freeze what it reads.
        boolean usedByRule = state.ruleVariables?.containsKey(name)
        throw new IllegalArgumentException("Hub variable not found: ${name}. ${usedByRule ? 'Nothing was changed.' : 'Create it with hub_create_variable.'}")
    }
    try {
        if (setGlobalVar(name, value)) {
            return [success: true, name: name, value: value, source: "hub"]
        }
    } catch (Exception e) {
        mcpLog("debug", "hub-vars", "setGlobalVar('${name}') threw ${e.class.simpleName}: ${e.message}")
    }
    name = _ruleVarKey(given, name)
    if (!state.ruleVariables) state.ruleVariables = [:]
    state.ruleVariables.put(name, value)
    return [success: true, name: name, value: value, source: "rule_engine"]
}

// Text the hub stores for `value` on a variable of the stored `type`. The hub checks the text against the
// type and stores it as sent, so text that reads as the type goes in one canonical form (TRUE as true, +7
// and 5.0 as 7 and 5, 1e3 as 1000) and any other text goes as is for the hub to refuse.
private String _hubVarValueText(String name, String type, value) {
    if (value == null) throw new IllegalArgumentException("Hub variable '${name}' needs a value: text, a number or true/false.")
    if (value instanceof Map || value instanceof List) {
        throw new IllegalArgumentException("Hub variable '${name}': value must be text, a number or true/false, not a JSON object or array.")
    }
    String text = value.toString()
    String trimmed = text.trim()
    switch (type) {
        case "integer":
            try { return new BigDecimal(trimmed).longValueExact().toString() }
            catch (ArithmeticException ignored) { return text }
            catch (NumberFormatException ignored) { return text }
        case "bigdecimal":
            try { return _decimalText(new BigDecimal(trimmed)) }
            catch (NumberFormatException ignored) { return text }
        case "boolean":
            return (trimmed.equalsIgnoreCase("true") || trimmed.equalsIgnoreCase("false")) ? trimmed.toLowerCase() : text
        default:
            return text
    }
}

// Plain digits (0.0000001, not 1E-7) while they fit the hub's 1024-character limit, else the exponent form.
private String _decimalText(BigDecimal decimal) {
    return (_plainTextLength(decimal) <= 1024) ? decimal.toPlainString() : decimal.toString()
}

// Length of toPlainString(), counted rather than built: expanding 1e-100000 would make 100,000 characters.
private long _plainTextLength(BigDecimal decimal) {
    long digits = decimal.precision()
    long scale = decimal.scale()
    long length = (scale <= 0) ? digits - scale : (scale >= digits ? scale + 2 : digits + 1)
    if (decimal.signum() < 0) length++
    return length
}

// A value in the Java type the hub's reads give for text it stored.
private _hubVarTypedValue(String type, String text) {
    try {
        if (type == "integer") return Long.parseLong(text)
        if (type == "bigdecimal") return new BigDecimal(text)
    } catch (NumberFormatException ignored) { }
    if (type == "boolean" && text in ["true", "false"]) return text == "true"
    return text
}

// The hub's page posts a DateTime as its kind (mode) with the date and/or time; a date-only or time-only
// value is that part alone.
private Map _dateTimeBody(Map dt) {
    Map body = [mode: dt.kind, value: dt.kind == "datetime" ? dt.stored : (dt.date ?: dt.time)]
    if (dt.date != null) body.date = dt.date
    if (dt.time != null) body.time = dt.time
    return body
}

// A DateTime value of the variable's own kind (`current` is the stored value that encodes it). The hub's
// update would change the kind without a word.
private Map _dateTimeForKind(String name, value, current) {
    String kind = _dateTimeKind(current) ?: "datetime"
    // Ahead of the kind check, which would otherwise hide the misspelt key behind a kind refusal.
    _refuseUnknownDateTimeKeys(value)
    Map dt = null
    try { dt = (value == null) ? null : _dateTimeInput(name, value) } catch (IllegalArgumentException ignored) { }
    if (dt?.kind != kind) throw new IllegalArgumentException("Hub variable '${name}' is ${_dateTimeKindRule(kind)}, got: ${value}")
    return dt
}

// What a set must send for each DateTime kind, as a refusal tells it.
private String _dateTimeKindRule(String kind) {
    switch (kind) {
        case "date": return "a date-only DateTime: value must be a date such as 2026-03-05, {date}, or its stored form 2026-03-05T99:99:99.999-9999"
        case "time": return "a time-only DateTime: value must be a time such as 08:15, {time}, or its stored form 9999-99-99T08:15:00.000-0500"
        default: return "a DateTime with date and time: value must be a date and time such as 2026-03-05T08:15, {date, time}, or its stored form 2026-03-05T08:15:00.000-0500"
    }
}

// One update POST carrying the stored text as expectedValue. The hub refuses (400) a value that does not
// fit the variable's type and answers 409 when the stored text changed after this call read it.
private Map _setHubVariableValue(String name, hubVar, value) {
    String type = hubVar.type?.toString()?.toLowerCase()
    Map body = [name: name]
    String text = null
    if (type != "datetime") {
        text = _hubVarValueText(name, type, value)
        body.value = text
    }
    Map row
    try { row = _hubVarsCurrentRow(name) }
    catch (Exception e) { return _hubVarsNativeFailure("hub_set_variable", _hubVarsModelError(e), true) }
    if (row == null) return _hubVarsGoneFailure(name)
    if (_hubVarSourceGone(row)) return _hubVarsSourceGoneFailure(name)
    // The DateTime kind comes from the same read as expectedValue, so a kind changed after this read fails with 409.
    if (type == "datetime") {
        Map dt = _dateTimeForKind(name, value, row.value)
        body.putAll(_dateTimeBody(dt))
        text = dt.stored
    }
    body.expectedValue = row.value?.toString()
    try { _hubVarsNativePost("update", body) }
    catch (Exception e) {
        if (_hubVarsStatus(e) == 409) return _hubVarsChangedFailure(name)
        return _hubVarsPostFailure("hub_set_variable", _hubVarsWithTypeHint(e, name, type))
    }
    mcpLog("info", "hub-vars", "Set hub variable '${name}' to ${text}")
    return [success: true, name: name, value: (type == "datetime") ? text : _hubVarTypedValue(type, text), source: "hub"] + _hubVarLinkedResult(name, row)
}

// Returns the NAMES of hub variables shared INTO the mesh (sharedHubVariables[].name), off the single
// _meshJson() snapshot. Null when the mesh JSON is unreadable or the section is missing/misshaped --
// callers treat null as "unreadable".
private List _meshSharedHubVarNames() {
    def j = _meshJson()
    if (!(j?.sharedHubVariables instanceof List)) return null
    return j.sharedHubVariables.collect { it?.name?.toString() }
}

def toolDeleteHubVariable(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        requireDestructiveConfirm(args?.confirm)
        def varName = args?.name?.toString()?.trim()
        if (!varName) throw new IllegalArgumentException("name is required")
        // Before the hub lookup, so deleting a leftover 'x ' never deletes the hub variable x.
        varName = _ruleVarKey(args.name, varName)
        def force = args?.force == true

        // Hub variables and rule_engine variables are separate stores: a hub variable is deleted through the
        // hub's Hub Variables page and also checked against the hub's in-use registry; a rule_engine variable
        // is a key in app state. The child-rule scan applies to both.
        def hubVar = null
        try { hubVar = getGlobalVar(varName) }
        catch (Exception e) { return _hubVarsLookupFailure("hub_delete_variable", varName, e) }
        def isHubVar = (hubVar != null)
        boolean legacyShown = _legacyEngineShown()
        def isRuleVar = legacyShown && state.ruleVariables?.containsKey(varName)

        if (!isHubVar && !isRuleVar) {
            throw new IllegalArgumentException(
                "Variable '${varName}' not found${legacyShown ? ' in either the hub-variables namespace or the rule_engine namespace' : ''}.")
        }

        // A child rule that references the variable silently breaks once it is gone (null lookups make
        // conditions false, %name% stays as literal text), so such a delete needs force=true.
        def consumers = []
        try {
            def needles = _hubVarNeedles(varName)
            if (legacyShown) getChildApps()?.each { child ->
                def ruleData = null
                try { ruleData = child.getRuleData() } catch (Exception e) { /* not an MCP rule child */ }
                if (ruleData) {
                    def serialized = groovy.json.JsonOutput.toJson(ruleData)
                    if (needles.any { serialized?.contains(it) }) {
                        consumers << [id: child.id, label: child.label]
                    }
                }
            }
        } catch (Exception e) {
            // Defensive: if the scan itself errors, fall through to apply normal force gate
            // rather than blocking deletion entirely. Log so investigators know the scan
            // didn't run.
            mcpLog("debug", "hub-vars", "hub_delete_variable: getChildApps() scan failed: ${e.class.simpleName}: ${e.message}")
        }
        // Rule Machine and the other apps that register Hub Variable use with the hub are
        // not MCP children, so ask the hub itself. Unreadable means unknown, not unused.
        Boolean platformInUse = null
        List registryApps = null, connectorApps = null
        String registryError = null
        def linkedRow = null
        if (isHubVar) {
            // A linked variable's display name is DECORATED ("<sourceVar> on <peer>") -- the name given is that,
            // so match localLinkedHubVariables[].name against varName (the create/link read-back instead keys
            // on sourceVarName+sourceHubId). Its own path: the row's
            // inUseByApps decides, and the refusal says that only the local copy goes. Unreadable -> null, fall through to the generic guard.
            Map meshJson = _meshJson()
            def meshRows = (meshJson?.localLinkedHubVariables instanceof List) ? meshJson.localLinkedHubVariables : null
            if (meshRows != null) {
                linkedRow = meshRows.find { it instanceof Map && it.name?.toString() == varName }
            }
            try {
                Map using = _hubVarsNativeAppsUsing(_hubVarsNativeRow(_hubVarsNativeModel(), varName))
                registryApps = using.all
                connectorApps = using.connector
                platformInUse = !registryApps.isEmpty()
            } catch (Exception e) {
                registryError = e.message ?: e.class.simpleName
                mcpLog("warn", "hub-vars", "hub_delete_variable: platform in-use check failed: ${e.class.simpleName}: ${e.message}")
            }
            if (linkedRow != null) {
                def srcHub = linkedRow.sourceHubName?.toString() ?: 'the source hub'
                // Relax the force-gate ONLY on a POSITIVE inUseByApps==false. inUseByApps==true means a
                // real app depends on it; null/absent means we couldn't confirm -- both stay
                // cautious and require force (codebase convention: unknown = treat as in-use).
                // A clean unlink still removes only the local copy (peer untouched).
                if (linkedRow.inUseByApps != false && !force) {
                    String why = (linkedRow.inUseByApps == true) ?
                        "But at least one real app on this hub uses it and will break when it is removed." :
                        "This hub could not confirm whether a real app uses it, so it is treated as in use."
                    throw new IllegalArgumentException(
                        "Hub Variable '${varName}' is a Hub Mesh variable linked to '${linkedRow.sourceVarName}' on ${srcHub}: " +
                        "deleting it UNLINKS it -- only this hub's local copy is removed, the source variable on ${srcHub} is untouched. " +
                        "${why} Update or remove the consuming apps first, or pass force=true to unlink anyway.")
                }
                // inUseByApps leaves out apps that use only the connector device, which the unlink deletes too.
                if (!force && hubVar.deviceId != null && (connectorApps == null || connectorApps)) {
                    throw new IllegalArgumentException("Unlinking '${varName}' also deletes its connector device, " + (connectorApps ?
                        "which is in use by ${_hubVarsConsumerText(connectorApps)}. Update or remove those apps first, or pass force=true to unlink anyway." :
                        "and which apps use that device could not be read (${registryError}). Retry, or pass force=true to unlink anyway."))
                }
                // Clean unlink (inUseByApps==false) or forced: the generic in-use force-gate is skipped. requireDestructiveConfirm
                // (confirm + recent backup) still applied above; force is NOT required for the clean case.
            } else if (platformInUse != false && !force) {
                throw new IllegalArgumentException(platformInUse ?
                    "Hub Variable '${varName}' is in use by ${_hubVarsConsumerText(registryApps)}. Deleting it breaks those apps, which is why the hub's own delete prompt warns. Update or remove the consuming apps first, or pass force=true to delete anyway. See hub_get_tool_guide(section='variables')." :
                    "Could not read the hub's in-use registry for Hub Variable '${varName}'${registryError ? " (${registryError})" : ''}, so whether an app uses it is unknown. Check Settings > Hub Variables (an in-use variable is shown in orange), then retry, or pass force=true to delete anyway. See hub_get_tool_guide(section='variables').")
            }
        }
        if (consumers && !force) {
            def consumerCount = consumers.size()
            def consumerWord = consumerCount == 1 ? "rule" : "rules"
            throw new IllegalArgumentException(
                "Variable '${varName}' is referenced by ${consumerCount} ${consumerWord}: " +
                "${consumers.collect { "${it.label} (id=${it.id})" }.join(', ')}. " +
                "Deleting will silently break ${consumerCount == 1 ? 'that rule' : 'those rules'} (null lookups, false conditions, " +
                "literal %${varName}% in substitutions). Pass force=true to proceed anyway, " +
                "or update/remove the consuming ${consumerWord} first."
            )
        }

        if (isHubVar) {
            // Hubitat also deletes the connector device when one exists, so the audit line records its
            // deviceId as also gone.
            def previousValue = hubVar.value
            def previousType  = hubVar.type
            def hadConnector  = hubVar.deviceId != null
            // A linked variable was gated by inUseByApps above.
            try { _hubVarsNativePost("remove", [name: varName, acknowledgeUse: force || linkedRow != null]) }
            catch (Exception e) {
                if (!_hubVarsRefused(e)) _nfForgetAllApps(varName)
                return _hubVarsPostFailure("hub_delete_variable", e)
            }
            def stillThere
            try { stillThere = getGlobalVar(varName) }
            catch (Exception e) {
                _nfForgetAllApps(varName)
                return _hubVarsNativeFailure("hub_delete_variable", "could not verify whether '${varName}' was deleted: ${e.message}")
            }
            if (stillThere != null) return _hubVarsNativeFailure("hub_delete_variable", "the hub accepted the delete, but '${varName}' still exists in getGlobalVar.")
            _nfForgetAllApps(varName)
            // A rule-engine variable of the same name would otherwise outlive the hub variable: hub_get_variable
            // would return its old value and hub_set_variable would write to it.
            boolean ruleEngineCopyDeleted = false
            if (isRuleVar) {
                state.ruleVariables = state.ruleVariables.findAll { k, v -> k != varName }
                ruleEngineCopyDeleted = true
            }

            def prevStr = previousValue?.toString()
            def auditValue = prevStr == null ? "null" : (prevStr.length() > 80 ? "${prevStr.take(80)} [truncated, original length: ${prevStr.length()}]" : prevStr)
            def connectorNote = hadConnector ? " (connector deviceId=${hubVar.deviceId} also deleted)" : ""
            def consumerNote = ""
            if (consumers) {
                def cc = consumers.size()
                consumerNote = " (forced; ${cc} ${cc == 1 ? 'rule' : 'rules'} now broken: ${consumers.collect { "id=${it.id}" }.join(', ')})"
            }
            // A linked variable records the unlink instead of the generic forced-registry note.
            boolean unlinked = (linkedRow != null)
            String unlinkNote = null
            String meshNote = ""
            if (unlinked) {
                def srcHub = linkedRow.sourceHubName?.toString() ?: 'the source hub'
                unlinkNote = "Unlinked the Hub Mesh variable '${varName}' — removed this hub's local copy; the source variable on ${srcHub} is untouched.".toString()
                meshNote = " (mesh unlink; source '${linkedRow.sourceVarName}' on ${srcHub} untouched)"
            }
            String registryState = platformInUse == null ? "unreadable${registryError ? ": ${registryError}" : ''}" :
                _hubVarsConsumerText(registryApps)
            def registryNote = (platformInUse != false && !unlinked) ? " (forced; hub in-use registry: ${registryState})" : ""
            mcpLog("warn", "developer-mode", "hub_delete_variable: removed hub var '${varName}' (type=${previousType}, previous value: ${auditValue})${connectorNote}${registryNote}${consumerNote}${meshNote}${ruleEngineCopyDeleted ? ' (same-name rule-engine variable also deleted)' : ''}")
            def result = [
                success: true,
                name: varName,
                deleted: true,
                unlinked: unlinked ?: null,
                source: "hub",
                type: previousType,
                previousValue: previousValue,
                connectorDeleted: hadConnector,
                ruleEngineCopyDeleted: ruleEngineCopyDeleted,
                brokenConsumers: consumers ?: null,
                platformInUse: platformInUse,
                platformInUseError: registryError,
                coverageNote: _hubVarDeleteCoverageNote(),
                note: unlinkNote ?: ((hadConnector && _hubVarsNoConnectorLeft()) ? _hubVarsLastConnectorNote() : null)
            ]
            if (!legacyShown) result.keySet().removeAll(["ruleEngineCopyDeleted", "brokenConsumers"])
            return result
        }

        // rule_engine fallback (legacy MCP-managed rule variables): replace the map
        // with a filtered copy so sibling variables are preserved.
        def previousValue = state.ruleVariables.get(varName)
        def updated = state.ruleVariables.findAll { k, v -> k != varName }
        state.ruleVariables = updated

        def prevStr = previousValue?.toString()
        def auditValue = prevStr == null ? "null" : (prevStr.length() > 80 ? "${prevStr.take(80)} [truncated, original length: ${prevStr.length()}]" : prevStr)
        def consumerNote = ""
        if (consumers) {
            def cc = consumers.size()
            consumerNote = " (forced; ${cc} ${cc == 1 ? 'rule' : 'rules'} now broken: ${consumers.collect { "id=${it.id}" }.join(', ')})"
        }
        mcpLog("warn", "developer-mode", "hub_delete_variable: removed '${varName}' (previous value: ${auditValue})${consumerNote}")
        return [success: true, name: varName, deleted: true, source: "rule_engine", previousValue: previousValue, brokenConsumers: consumers ?: null]
    }.call(null)
}

String _hubVarDeleteCoverageNote() {
    return "Checked the hub's in-use registry${_legacyEngineShown() ? " and this server's own rules" : ''}. Apps that do not register Hub Variable use with the hub, such as webCoRE pistons, are not covered."
}

String _hubVarDependentsCoverageNote() {
    return "Lists apps that register Hub Variable use with the hub -- what Settings > Hub Variables shows in orange (Rule Machine, Room Lighting, Thermostat Scheduler, and other registering apps). Apps that do not register their use, such as webCoRE pistons, are not covered."
}

def _getAllToolDefinitions_partVariables() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        [
            name: "hub_list_variables",
            description: "List all hub variables[[LEGACY]] and rule-engine variables[[/LEGACY]].[[FLAT_TRIM]] Includes every type, even ones without connectors. A hub variable also carries connectorType/connectorLabel when it has a connector, meshShared, and linked (with sourceHubName) for a variable linked to another hub's over Hub Mesh.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    type: [type: "string", enum: ["Number", "Decimal", "String", "Boolean", "DateTime"], description: "[[FLAT_TRIM]]Optional: only hub variables of this type.[[/FLAT_TRIM]]"],
                    cursor: [type: "string", description: "Opt-in pagination cursor for the hubVariables list.[[FLAT_TRIM]] Omit for unbounded; pass \"\" for the first page, iterate nextCursor (at most 100 a page, fewer when values are long).[[/FLAT_TRIM]]"]
                ]
            ]
        ],
        [
            name: "hub_get_variable",
            description: "Get one variable's current value by name; includeDependents=true also lists the apps referencing a hub variable, includeHistory=true its recent changes. For other windows or more rows, use hub_list_device_events(attribute='variable:<name>') with no deviceId or appId.[[FLAT_TRIM]][[LEGACY]] Searches the hub-variable namespace first, then falls back to rule-engine variables.[[/LEGACY]] Use hub_list_variables to enumerate. includeDependents reads the hub's Hub Variables page, returning appsUsing as {id, label} (including apps that use the connector device, also listed in connectorAppsUsing), coverageNote, and the connector/Hub Mesh details connectorType/connectorLabel, meshShared and linked/sourceHubName — apps that never register their use (e.g. webCoRE) are not covered, and a failed registry read is reported via dependentsError without failing the call. includeHistory returns history {events, count, hoursBack} for the last 24 hours (up to 100 rows, newest first; older rows are left out with truncated=true and a historyNote when they would not fit the response), or historyError without failing the call; events from before a rename stay under the old name. See hub_get_tool_guide(section='variables').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Exact variable name to look up, e.g. \"vacationMode\". Case-sensitive."],
                    includeDependents: [type: "boolean", description: "Opt-in: also list the apps that reference this hub variable.[[FLAT_TRIM]] Returns appsUsing, connectorAppsUsing, count, coverageNote and the connector/Hub Mesh details. Off by default so a plain get makes no hub request.[[/FLAT_TRIM]]", default: false],
                    includeHistory: [type: "boolean", description: "Opt-in: also return this hub variable's changes from the last 24 hours.[[FLAT_TRIM]] The variable:<name> events hub_list_device_events returns, as history {events, count, hoursBack}.[[/FLAT_TRIM]]", default: false]
                ],
                required: ["name"]
            ]
        ],
        [
            name: "hub_set_variable",
            description: "Set an existing variable's value[[FLAT_TRIM]], add to a Number/Decimal hub variable with increment, or rename a hub variable with newName[[/FLAT_TRIM]].[[FLAT_TRIM]] For hub variables, the hub checks the value against the variable's type and refuses it, changing nothing, when it does not fit. A DateTime keeps its kind: date-and-time takes 2026-02-04T14:00, date-only 2026-02-04, time-only 14:00 (hub-local; {date,time} and the stored form from hub_get_variable also work).[[LEGACY]] A name that is not a hub variable falls back to the rule_engine namespace.[[/LEGACY]] Creating new hub variables requires hub_create_variable. meshShared shares/unshares a HUB variable over Hub Mesh[[LEGACY]] (rule-only vars rejected)[[/LEGACY]]; provide value, meshShared, or both; increment, newName and a new mesh source each run alone — see hub_get_tool_guide(section='variables').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Variable name"],
                    value: [description: "New value: text, a number, or true/false; not a JSON object or array.[[FLAT_TRIM]] A DateTime takes text such as 2026-02-04T14:00 or a {date, time} map. Optional when meshShared is given.[[/FLAT_TRIM]]"],
                    increment: [type: "number", description: "[[FLAT_TRIM]]Add this amount to a Number/Decimal hub variable (instead of value; send alone). A Number takes a whole amount only.[[/FLAT_TRIM]]"],
                    newName: [type: "string", description: "Rename this hub variable.[[FLAT_TRIM]] Send alone (force may go with it). The hub keeps the value and connector and repoints Rule Machine rules to the new name; the tool then presses Done on each running or paused rule that uses it so it listens on the new name. Refused when another kind of app uses it, unless force=true; always refused when it is the current name or an app using it is protected. Change events from before the rename stay under the old name. A rename that may have landed drops every kept hub_set_rule or hub_set_native_app form page, so reopen a form in progress once this call returns (see Native Rule Forms in hub_get_tool_guide section='set_rule_reference').[[/FLAT_TRIM]]"],
                    force: [type: "boolean", description: "With newName or a new mesh source: rename even when apps other than Rule Machine rules use the variable.[[FLAT_TRIM]] Their handling of a rename is not verified; they come back in appsNotUpdated. Does not override Protected apps.[[/FLAT_TRIM]]"],
                    meshShared: [type: "boolean", description: "Hub Mesh: share/unshare this hub variable.[[FLAT_TRIM]] true shares into the mesh, false unshares; hub variables only; may accompany value or stand alone.[[/FLAT_TRIM]]"],
                    meshSourceHubId: [type: "string", description: "Hub Mesh: relink to this peer hubId; the hub renames the variable[[FLAT_TRIM]] to '<source> on <peer>'[[/FLAT_TRIM]].[[FLAT_TRIM]] Goes with meshSourceName. Both from one hub_get_hub_mesh availableLinkedHubVariables[] row (hubId + name); send alone (force may go with them). Refused when a variable, this one included, already has that name. Rules, other apps, Protected apps and kept form pages are handled as for newName.[[/FLAT_TRIM]]"],
                    meshSourceName: [type: "string", description: "Hub Mesh: that peer's variable name.[[FLAT_TRIM]] The hub renames this variable after it (see meshSourceHubId).[[/FLAT_TRIM]]"]
                ],
                required: ["name"]
            ]
        ],
        [
            name: "hub_create_variable",
            description: "Create a new hub variable[[FLAT_TRIM]] (global variable visible to apps and Rule Machine)[[/FLAT_TRIM]], one at a time or several in one call.[[FLAT_TRIM]] Single form: name + type + value. Or LINK a variable a peer hub shares over Hub Mesh: meshSourceHubId + meshSourceName from hub_get_hub_mesh availableLinkedHubVariables[], instead of name/type/value/variables; see hub_get_tool_guide(section='variables'). A create or link that may have landed drops every kept hub_set_rule or hub_set_native_app form page, so reopen a form in progress once this call returns.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "New variable name[[FLAT_TRIM]], e.g. \"vacationMode\". Omit when using variables or the Hub Mesh link form.[[/FLAT_TRIM]]"],
                    type: [type: "string", enum: ["Number", "Decimal", "String", "Boolean", "DateTime"], description: "Variable type.[[FLAT_TRIM]] Omit when using variables.[[/FLAT_TRIM]]"],
                    value: [description: "Initial value that fits the type: text, a number, or true/false; not a JSON object or array.[[FLAT_TRIM]] DateTime is hub-local: 2026-02-04T14:00 makes a date-and-time variable, 2026-02-04 a date-only one, 14:00 a time-only one; {date,time} takes either or both and no other key. Offsets are ignored and seconds dropped. Omit when using variables.[[/FLAT_TRIM]]"],
                    meshSourceHubId: [type: "string", description: "Hub Mesh: peer hubId.[[FLAT_TRIM]] From hub_get_hub_mesh availableLinkedHubVariables[]; send with meshSourceName, not name/type/value.[[/FLAT_TRIM]]"],
                    meshSourceName: [type: "string", description: "Hub Mesh: peer variable name.[[FLAT_TRIM]] From the same availableLinkedHubVariables[] row.[[/FLAT_TRIM]]"],
                    variables: [type: "array", description: "Bulk form: several variables in one call.", items: [
                        type: "object",
                        properties: [
                            name: [type: "string", description: "New variable name"],
                            type: [type: "string", enum: ["Number", "Decimal", "String", "Boolean", "DateTime"], description: "Variable type"],
                            value: [description: "Initial value[[FLAT_TRIM]]: text, a number, or true/false that fits the type[[/FLAT_TRIM]]"]
                        ],
                        required: ["name", "type", "value"]
                    ]],
                    confirm: [type: "boolean", description: "REQUIRED: must be true"]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_delete_variable",
            description: "Permanently delete a variable (DESTRUCTIVE — no undo). Also deletes a hub variable's connector device when one exists.[[LEGACY]] Auto-detects whether the target is a hub variable (a rule_engine variable of the same name goes with it) or a rule_engine variable.[[/LEGACY]][[FLAT_TRIM]] Gated on the Write master + confirm=true + a recent backup.\n\n**Reference safety:** for a hub variable the tool first reads the hub's own in-use registry (what Settings > Hub Variables shows in orange, covering Rule Machine and other registering apps) and refuses when it is in use or when the registry cannot be read.[[LEGACY]] It also scans this server's child rules for the name, quoted or as a %name% substitution.[[/LEGACY]] Apps that never register use, such as webCoRE pistons, are not covered (see `coverageNote`). To proceed anyway, pass `force=true` after acknowledging the breakage[[LEGACY]]; `brokenConsumers` then lists the affected child rules[[/LEGACY]].\n\nA hub variable delete that may have landed drops every kept hub_set_rule or hub_set_native_app form page, so reopen a form in progress once this call returns (see Native Rule Forms in hub_get_tool_guide section='set_rule_reference').\n\nIf the transport drops, verify whether the variable still exists before retrying.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Variable name to delete"],
                    confirm: [type: "boolean", description: "REQUIRED: true, with a backup <24h"],
                    force: [type: "boolean", description: "Delete even if in use[[FLAT_TRIM]], or when its use cannot be checked[[/FLAT_TRIM]].[[FLAT_TRIM]] Without it the tool refuses when the hub reports the variable in use, or the in-use registry cannot be read[[LEGACY]], or a child rule references it[[/LEGACY]].[[/FLAT_TRIM]]"],
                ],
                required: ["name", "confirm"]
            ]
        ],
        [
            name: "hub_create_connector",
            description: "Create a virtual-device connector for an existing hub variable[[FLAT_TRIM]] so apps that only consume devices can read/write it. No-op if a connector already exists, unless connectorType names a different type: that is refused and nothing changes; see hub_get_tool_guide(section='variables').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Existing hub-variable name"],
                    connectorType: [type: "string", description: "Optional connector type (default 'Variable').[[FLAT_TRIM]] e.g. 'Dimmer'. It must be a type the hub offers for this variable (Number/Decimal: Dimmer, Variable, Volume, ColorTemp, Humidity, Illuminance); any other is refused before anything is created. When omitted and 'Variable' is not offered, the first offered type is used.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED: must be true"]
                ],
                required: ["name", "confirm"]
            ]
        ],
        [
            name: "hub_delete_connector",
            description: "Delete the connector device backing a hub variable (DESTRUCTIVE, no undo; confirm=true).[[FLAT_TRIM]] The connector device is removed, but the hub variable itself and its value are unchanged. No-op if the variable has no connector. Refuses, naming the apps, when apps use the connector or that use cannot be read; force=true deletes anyway. See hub_get_tool_guide(section='variables').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Hub-variable name"],
                    confirm: [type: "boolean", description: "REQUIRED: must be true"],
                    force: [type: "boolean", description: "Delete even if apps use it.[[FLAT_TRIM]] Needed when the hub lists apps using the connector or cannot say whether any do; affected apps return in brokenConsumers.[[/FLAT_TRIM]]"]
                ],
                required: ["name", "confirm"]
            ]
        ],
    ] }
    return defs()
}

def _readOnlyToolNames_partVariables() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Variables (reads); hub_get_variable folds in the dependents read via includeDependents
        "hub_list_variables", "hub_get_variable"
    ]
}

def _idempotentWriteToolNames_partVariables() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Variables + connectors. hub_set_variable is not here: its increment re-adds on a retry.
        "hub_delete_variable", "hub_create_connector", "hub_delete_connector"
    ]
}

def _toolDisplayMeta_partVariables() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // Variables
        hub_list_variables: [title: "List Variables", summary: "List hub [[LEGACY]]and rule-engine [[/LEGACY]]variables, optionally only hub variables of one type."],
        hub_get_variable: [title: "Get Variable", summary: "Get a variable's value and metadata (optionally the apps that reference it and its recent changes)."],
        hub_set_variable: [title: "Set Variable", summary: "Set an existing variable's value, add to a numeric hub variable, or rename a hub variable."],
        hub_create_variable: [title: "Create Variable", summary: "Create a new hub variable."],
        hub_delete_variable: [title: "Delete Variable", summary: "Permanently delete a hub variable and any connector it has."],
        hub_create_connector: [title: "Create Variable Connector", summary: "Create a virtual-device connector for a hub variable."],
        hub_delete_connector: [title: "Delete Variable Connector", summary: "Remove a hub variable's connector device."]
    ]
}
