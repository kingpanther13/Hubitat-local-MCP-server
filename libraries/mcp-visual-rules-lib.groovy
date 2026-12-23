library(name: "McpVisualRulesLib", namespace: "mcp", author: "kingpanther13", description: "Visual Rules Builder tool implementations for the MCP Rule Server (hub_get_visual_rule/hub_set_visual_rule); included by the main app. Gateway entries and dispatch stay in the app; tool definitions live here alongside the impl.")

private Map _vrbAppExistence(Integer appId) {
    // GET /installedapp/json/<id> -> {id, name, type, disabled, user} for any installed app.
    // Returns [state: "found", info: <map>] | [state: "absent"] | [state: "unknown", error: <msg>]:
    // a network error, an empty 200 or an unparseable 200 (a login page) is "unknown", never a claim
    // either way: only a 404 or a parsed answer without an id says the app is gone.
    def text
    try {
        text = hubInternalGet("/installedapp/json/${appId}")
    } catch (Exception e) {
        def status = null
        try { status = e.response?.status } catch (Exception ignored) { }
        if (status == 404) return [state: "absent"]
        return [state: "unknown", error: e.message]
    }
    if (!text) return [state: "unknown", error: "/installedapp/json answered an empty body"]
    try {
        def parsed = new groovy.json.JsonSlurper().parseText(text)
        if (parsed instanceof Map && parsed.id != null) return [state: "found", info: parsed]
        return [state: "absent"]
    } catch (Exception e) {
        return [state: "unknown", error: "unparseable response from /installedapp/json: ${text?.take(120)}"]
    }
}

private Map _vrbFetchGraph(Integer appId) {
    // GET /app/ruleBuilder20Json/<id>. Every id that is not a 2.0 rule (nonexistent, RM, 1.0 rule)
    // answers {success:false}. Null means that answer, or an empty or non-JSON one, so it does not
    // prove the id is not a 2.0 rule; a transport error throws.
    def text = hubInternalGet("/app/ruleBuilder20Json/${appId}")
    if (!text) return null
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(text)
    } catch (Exception e) {
        mcpLog("debug", "vrb", "ruleBuilder20Json/${appId} did not parse: ${text.take(120)}")
        return null
    }
    if (!(parsed instanceof Map) || parsed.success == false) return null
    def out = [name: parsed.name, rulePaused: parsed.rulePaused == true,
               validationErrors: parsed.validationErrors ?: [], ruleJson: parsed.ruleJson]
    ["revision", "validationIssues", "referencedDeviceIds"].each { k -> if (parsed[k] != null) out[k] = parsed[k] }
    if (parsed.ruleApps instanceof List) {
        // The hub decorates these labels with its status span, as on the apps list.
        out.ruleApps = parsed.ruleApps.collect { app ->
            (app instanceof Map && app.label != null) ? (app + [label: stripAppConfigHtml(app.label)]) : app
        }
    }
    // runtimeGraph is null whenever nothing is active, including a stored document that failed validation.
    if (parsed.containsKey("runtimeGraph")) out.runtimeActive = (parsed.runtimeGraph != null)
    // The builder's loader: graphDocument || parseRuleJson(ruleJson).
    def raw = parsed.ruleJson?.toString()
    if (parsed.graphDocument instanceof Map) {
        out.definition = parsed.graphDocument
    } else if (raw?.trim()) {
        try {
            def doc = new groovy.json.JsonSlurper().parseText(raw)
            if (doc instanceof Map) out.definition = doc
            else out.definitionParseError = "ruleJson is not a JSON object (got ${doc instanceof List ? 'an array' : 'a scalar'})."
        } catch (Exception e) {
            out.definitionParseError = "ruleJson did not parse as JSON: ${e.message}"
        }
    }
    return out
}

private Map _vrbFetchClassic(Integer appId) {
    // GET /app/ruleBuilderJson/<id> serializes the state of ANY app ({} for a missing id): only the
    // whenNodes+thenNodes shape proves a 1.0 Visual Rule, so nothing else is ever surfaced. An empty or
    // non-JSON answer throws: null would read as a rule that was never saved.
    def text = hubInternalGet("/app/ruleBuilderJson/${appId}")
    if (!text) throw new IllegalStateException("/app/ruleBuilderJson answered an empty body")
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(text)
    } catch (Exception e) {
        throw new IllegalStateException("/app/ruleBuilderJson answered no JSON: ${text.take(120)}")
    }
    if (!(parsed instanceof Map)) return null
    if (!parsed.containsKey("whenNodes") || !parsed.containsKey("thenNodes")) return null
    return [name: parsed.name, rulePaused: parsed.rulePaused == true,
            whenNodes: parsed.whenNodes ?: [], thenNodes: parsed.thenNodes ?: [],
            elseNodes: parsed.elseNodes ?: []]
}

// Which builder a rule speaks: graph (2.0) or classic (1.0). Null = neither endpoint answered a rule:
// not a Visual Rule, a 1.0 rule never saved, or a failed 2.0 read (_vrbDetectRule tells them apart).
private Map _vrbDetect(Integer appId) {
    def graph = _vrbFetchGraph(appId)
    if (graph != null) return [format: "graph", data: _vrbWithBareName(graph, true)]
    def classic = _vrbFetchClassic(appId)
    if (classic != null) return [format: "classic", data: _vrbWithBareName(classic, false)]
    return null
}

private Map _vrbWithBareName(Map data, boolean graph) {
    // Only the 2.0 endpoint carries the pause suffix in the name.
    if (data?.name != null) {
        data.rawName = data.name
        data.name = graph ? _vrbBareName(data.name, data.rulePaused == true) : data.name.toString()
    }
    return data
}

// The builder's own pause marker: on a paused 2.0 rule's stored name (getStoredRuleName), and on a paused
// rule of either version in the hub's app list.
private String _vrbPausedSuffix() { " <span class='text-red'>(Paused)</span>" }

private String _vrbBareName(Object raw, boolean paused) {
    // Names are raw strings: remove only the exact runtime suffix, never decode or strip other markup.
    def s = raw?.toString()
    if (s != null && paused && s.endsWith(_vrbPausedSuffix())) s = s.substring(0, s.length() - _vrbPausedSuffix().length())
    return s
}

private String _vrbStoredName(String name, boolean paused) {
    return paused ? "${name ?: ''}${_vrbPausedSuffix()}".toString() : name
}

private Map _vrbParentNode(boolean install = false) {
    // The "Visual Rules Builder" parent in /hub2/appsList: its id is what the child-create route needs.
    def text = hubInternalGet("/hub2/appsList")
    if (!text) throw new IllegalStateException("Empty response from /hub2/appsList")
    def parsed = new groovy.json.JsonSlurper().parseText(text)
    // An unreadable inventory must not pass for a missing parent, which the create installs.
    if (!(parsed instanceof Map) || !(parsed.apps instanceof List) ||
            !parsed.apps.every { it instanceof Map && it.data instanceof Map && it.data.id != null && it.data.type }) {
        throw new IllegalStateException("Cannot find the Visual Rules Builder app: the hub's app list is malformed.")
    }
    def parent = parsed.apps.find { it.data.type == "Visual Rules Builder" }
    if (parent == null && install) {
        // The hub's own Add Automation link. The app is a singleton, so this cannot add a second one.
        hubInternalGetRaw("/installedapp/sysApp/Visual Rules Builder")
        return _vrbParentNode()
    }
    if (parent == null) {
        throw new IllegalStateException("The Visual Rules Builder app is not on this hub (a create tries to add it first). Install it in the hub UI (Automations -> Add Automation -> Visual Rules Builder), then retry.")
    }
    return parent
}

// The children's ids that are not in before.
private List _vrbNewChildIds(Collection before) {
    return (_vrbParentNode().children ?: []).collect { it?.data?.id?.toString() }.findAll { it && !before.contains(it) }
}

private Map _vrbCreateChild() {
    // The parent's own "Build New Visual Rule" link: a GET that 302s to the new child's page.
    def parent = _vrbParentNode(true)
    _requireUnprotectedAppMutation(parent.data.id, "create a visual rule under")
    def before = ((parent.children ?: []).collect { it?.data?.id?.toString() }.findAll { it }) as Set
    def resp = null
    String failure = null
    try {
        resp = hubInternalGetRaw("/installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/${parent.data.id}".toString())
    } catch (Exception e) {
        // Only a status that says the route does not exist proves nothing was created.
        def status = null
        try { status = e.response?.status as Integer } catch (Exception ignored) { }
        if (status in [404, 405, 501]) throw new IllegalStateException("the hub refused the create route (HTTP ${status}); nothing was created")
        failure = e.message ?: e.toString()
    }
    def location = resp?.location?.toString() ?: ""
    def m = location =~ /\/installedapp\/configure\/(\d+)|\/app\/ruleBuilder(?:20)?\/(\d+)/
    if (m.find()) {
        def newId = (m.group(1) ?: m.group(2)).toInteger()
        mcpLog("info", "vrb", "Created Visual Rule Builder 2.0 child under parent ${parent.data.id} -> app ${newId}")
        return [appId: newId]
    }
    // The HTTP client can follow an absolute redirect and drop the Location, so a child may exist even
    // though no id came back. Reconcile with the parent's children; never create again on an unknown outcome.
    String why = failure ?: "it answered ${resp?.status ?: 'nothing'} with no usable Location"
    List appeared
    boolean fresh
    try {
        appeared = _vrbNewChildIds(before)
        if (appeared.isEmpty()) {
            pauseExecution(1500)
            appeared = _vrbNewChildIds(before)
        }
        fresh = appeared.size() == 1 && _vrbIsFreshShell(appeared[0] as Integer)
    } catch (Exception readError) {
        throw new IllegalStateException("Creating the Visual Rule did not return its id (${why}) and the Visual Rules Builder's rules could not be re-read (${readError.message}), so whether a rule was created is unknown; nothing else was written. List Visual Rules with hub_list_rules, delete an empty unnamed one with hub_delete_native_app, and retry.")
    }
    if (fresh) {
        mcpLog("warn", "vrb", "Visual Rule create returned no id (${why}); adopted the new empty rule ${appeared[0]}")
        return [appId: appeared[0] as Integer]
    }
    String seen = appeared ? "app(s) ${appeared.join(', ')} appeared but none is provably this request's empty 2.0 rule" : "no new rule appeared"
    throw new IllegalStateException("Creating the Visual Rule did not return its id (${why}) and ${seen}; nothing else was written. List Visual Rules with hub_list_rules, delete an empty unnamed one with hub_delete_native_app, and retry.")
}

private boolean _vrbIsFreshShell(Integer appId) {
    // What the create makes: typed 2.0, nameless and never saved.
    def existence = _vrbAppExistence(appId)
    if (existence.state != "found") return false
    def info = existence.info
    if (info.type?.toString() != "Visual Rule Builder 2.0") return false
    if (stripAppConfigHtml(info.name)?.toString()?.trim()) return false
    def graph = _vrbFetchGraph(appId)
    return graph != null && !(graph.ruleJson?.toString()?.trim())
}

private String _vrbPretty(Map doc) {
    // The builder posts JSON.stringify(doc, null, 2). prettyPrint indents 4 spaces; halving each line's
    // leading indent gives 2. JSON strings hold no raw newline, so only indentation changes.
    // It matters because the hub caps a document at 100,000 bytes.
    String four = groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(doc))
    return four.readLines().collect { String line ->
        int n = line.length() - line.replaceFirst(/^ +/, "").length()
        line.substring(n - n.intdiv(2))
    }.join("\n")
}

private Map _vrbPostGraph(Integer appId, String storedName, String ruleJson) {
    // The builder's save: {name, ruleJson} with ruleJson a JSON STRING. The hub answers with its own
    // verdict, read the way the UI reads it; the UI does no read-back and neither does this.
    def resp
    try {
        resp = hubInternalPostJson("/app/ruleBuilder20Json/${appId}", groovy.json.JsonOutput.toJson([name: storedName, ruleJson: ruleJson]))
    } catch (Exception e) {
        return [stored: null, error: "the save request failed (${e.message})".toString()]
    }
    if (!(resp instanceof Map) || resp._unparseable) {
        return [stored: null, error: (resp?.message ?: "the hub's answer was empty").toString()]
    }
    def out = [stored: resp.containsKey("storedSuccessfully") ? resp.storedSuccessfully == true : resp.success != false]
    // activated says the document has a runtime; a paused rule's save answers true as well.
    if (resp.containsKey("activatedSuccessfully")) out.activated = resp.activatedSuccessfully == true
    ["validationErrors", "validationIssues", "revision", "referencedDeviceIds", "activationError", "storageError", "deviceTrackingError"].each { k ->
        if (resp[k] != null) out[k] = resp[k]
    }
    if (!out.stored) out.error = (resp.storageError ?: resp.errorMessage ?: resp.message ?: (out.validationErrors ? out.validationErrors.join('; ') : "the hub gave no reason")).toString()
    return out
}

// The hub's own verdict fields of a 2.0 save, as the result carries them.
private Map _vrbVerdictFields(Map verdict) {
    def out = [:] + verdict
    out.remove("stored")
    out.remove("error")
    return out
}

private boolean _vrbHasValidationErrors(Map verdict) {
    return (verdict.validationErrors instanceof List && verdict.validationErrors) || (verdict.validationIssues instanceof List && verdict.validationIssues)
}

// What to do about a save the hub did not store or did not activate.
private String _vrbFixText(Map verdict) {
    return _vrbHasValidationErrors(verdict) ? "Fix the document; validationErrors names each problem." : "Retry once the hub can store and activate the rule."
}

// Why a save left the rule without a runtime.
private String _vrbInactiveReason(Map verdict) {
    return verdict.activationError ?: (verdict.validationErrors ? verdict.validationErrors.join('; ') : 'no active runtime')
}

private Map _vrbSetPaused(Integer appId, boolean paused) {
    // GET /app/ruleBuilderPause/<id>/<true|false> -> {success}. The boolean rides in the path.
    def text = hubInternalGet("/app/ruleBuilderPause/${appId}/${paused}")
    try {
        def parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null
        if (parsed instanceof Map && parsed.success == false) {
            return [success: false, error: parsed.message ? "pause endpoint reported: ${parsed.message}" : "pause endpoint returned success=false"]
        }
        // An empty or verdict-less answer is not a refusal, but it does not confirm the change either.
        return [success: true, confirmed: parsed instanceof Map && parsed.success == true]
    } catch (Exception e) {
        return [success: false, error: "pause endpoint returned a non-JSON response: ${text?.take(200)}"]
    }
}

// A run request whose answer was lost or unreadable may still have reached the hub.
private String _vrbRunUncertainNote() {
    "The request may have reached the hub and run the rule before failing. Check the rule's effects and hub_get_logs before retrying, because a retry runs it again. See hub_get_tool_guide(section='builtin_app_tools_rules')."
}

private Map _vrbRunNow(Integer appId) {
    // GET /app/ruleBuilderRun/<id> -> {success, message?}: the builder's run button. Conditions still pick the branch.
    def text
    try {
        text = hubInternalGet("/app/ruleBuilderRun/${appId}")
    } catch (Exception e) {
        return [success: false, ruleId: appId, error: "hub_call_rule action=actions: /app/ruleBuilderRun failed (${e.message})".toString(),
                note: _vrbRunUncertainNote()]
    }
    def parsed = null
    try { parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null } catch (Exception ignored) { }
    if (!(parsed instanceof Map)) {
        return [success: false, ruleId: appId, error: "hub_call_rule action=actions: /app/ruleBuilderRun returned a non-JSON response: ${text?.take(200)}".toString(),
                note: _vrbRunUncertainNote()]
    }
    if (parsed.success == false) {
        return [success: false, ruleId: appId, error: "The hub did not run Visual Rule ${appId}: ${parsed.message ?: 'its run endpoint answered success:false'}".toString(),
                note: "Nothing else was tried. Read the rule with hub_get_visual_rule; a rule whose definition has validation errors does not run."]
    }
    if (parsed.success != true) {
        return [success: false, ruleId: appId, error: "hub_call_rule action=actions: /app/ruleBuilderRun answered without a success verdict: ${text?.take(200)}".toString(),
                note: _vrbRunUncertainNote()]
    }
    def out = [success: true, ruleId: appId, rmAction: "ruleBuilderRun"]
    if (parsed.message) out.message = parsed.message.toString()
    return out
}

private String _vrbTryCleanupShell(Integer appId) {
    // Removes a rule this call created and could not finish. Never throws, so it cannot mask the
    // original error, and always names the id so a survivor can be deleted by hand.
    try {
        _rmForceDeleteApp(appId)
        def existence = _vrbAppExistence(appId)
        if (existence.state == "absent") return "The rule this call created (app ${appId}) was deleted again, so nothing was left behind."
        if (existence.state == "found") return "The rule this call created (app ${appId}) still exists; delete it with hub_delete_native_app(appId=${appId}, confirm=true)."
        return "The rule this call created (app ${appId}) was deleted, but that could not be confirmed (${existence.error}); check with hub_list_rules."
    } catch (Exception e) {
        return "The rule this call created (app ${appId}) could not be deleted (${e.message}); delete it with hub_delete_native_app(appId=${appId}, confirm=true)."
    }
}

// _vrbDetect, plus what an app the hub types as a Visual Rule means when no endpoint answers a rule:
// a 1.0 rule never saved (its endpoint answers {} until the first save) or a 2.0 read that failed.
// Returns [detected: <as _vrbDetect>] or [result: <failure result>].
private Map _vrbDetectRule(Integer ruleId, boolean write) {
    def detected = _vrbDetect(ruleId)
    if (detected != null) return [detected: detected]
    def existence = _vrbAppExistence(ruleId)
    String type = existence.state == "found" ? existence.info.type?.toString() : null
    if (type == "Visual Rule Builder 1.0") {
        return [detected: [format: "classic", neverSaved: true,
                           data: [name: existence.info.name?.toString() ?: "", rulePaused: false, whenNodes: [], thenNodes: [], elseNodes: []]]]
    }
    if (type == "Visual Rule Builder 2.0") {
        mcpLog("warn", "vrb", "Visual Rule ${ruleId} is typed 2.0 but ruleBuilder20Json answered no rule")
        return [result: [success: false, ruleId: ruleId,
                         error: "Visual Rule ${ruleId} could not be read (the hub lists it as a Visual Rule Builder 2.0 rule but its builder endpoint answered no rule)${write ? '; nothing was written' : ''}. Retry.".toString(),
                         note: "Likely a transient hub error."]]
    }
    return [result: _vrbNotVisualRuleError(ruleId, existence)]
}

private Map _vrbNotVisualRuleError(Integer appId, Map existence = null) {
    // Names the app's real type when it exists, so the caller can route to the right tool.
    if (existence == null) existence = _vrbAppExistence(appId)
    if (existence.state == "unknown") {
        return [success: false, ruleId: appId,
                error: "App ${appId} did not answer as a Visual Rule, and whether it exists could not be determined (${existence.error}).",
                note: "Likely a transient hub error; retry. hub_list_rules lists Visual Rules (kind 'visualRule')."]
    }
    if (existence.state == "absent") {
        return [success: false, ruleId: appId,
                error: "No installed app with id ${appId} was found.",
                note: "hub_list_rules lists Rule Machine rules and Visual Rules (kind 'visualRule') with their ids."]
    }
    def info = existence.info
    return [success: false, ruleId: appId, appName: info.name, appType: info.type,
            error: "App ${appId} ('${info.name}') is type '${info.type}', not a Visual Rule.",
            note: info.type?.toString()?.startsWith("Rule") ?
                "For Rule Machine rules use hub_get_rule and hub_set_rule; delete with hub_delete_native_app." :
                "Read other apps with hub_get_app_config, edit them with hub_set_native_app, delete them with hub_delete_native_app."]
}

// The hub's 1.0 builder can only show, pause and delete a rule; it has no save.
private String _vrbReadOnlyText() {
    "The hub keeps Visual Rule Builder 1.0 rules read-only. To change this one, open it on the hub and press Migrate to 2.0, which makes a paused 2.0 copy to edit; or create a new rule from its definition, which is converted to 2.0."
}

// The 2.0 document to save. Throws before any write; the hub validates the document's content itself.
// A 1.0 node list is converted, and notes says what the conversion left out.
private Map _vrbDocument(def raw, List notes) {
    def doc = raw
    if (raw instanceof CharSequence) {
        try { doc = new groovy.json.JsonSlurper().parseText(raw.toString()) }
        catch (Exception e) { throw new IllegalArgumentException("definition is not valid JSON: ${e.message}") }
    }
    String shape = "a Visual Rule Builder 2.0 document ({version, nodes, edges}). See hub_get_tool_guide(section='visual_rule_reference')."
    if (_vrbIsClassic(doc)) {
        if (doc.containsKey("nodes") || doc.containsKey("edges")) throw new IllegalArgumentException("definition mixes 2.0 keys (nodes, edges) with 1.0 keys (whenNodes, thenNodes, elseNodes); send one or the other.")
        return _vrbFromClassic(doc, notes)
    }
    if (!(doc instanceof Map) || !doc.containsKey("nodes")) throw new IllegalArgumentException("definition must be ${shape}")
    if (!(doc.nodes instanceof List)) throw new IllegalArgumentException("definition.nodes must be a list of nodes: definition must be ${shape}")
    return doc
}

private boolean _vrbIsClassic(def doc) {
    return doc instanceof Map && ["whenNodes", "thenNodes", "elseNodes"].any { doc.containsKey(it) }
}

// A 1.0 node list as the 2.0 document that does the same. 1.0 keeps triggers and conditions in one list
// (every condition must hold) and a node's fields beside its type; 2.0 names both the same.
private Map _vrbFromClassic(Map classic, List notes) {
    def lists = ["whenNodes", "thenNodes", "elseNodes"]
    def unknown = classic.keySet().collect { it.toString() } - lists
    if (unknown) throw new IllegalArgumentException("Unknown key(s) in the 1.0 definition: ${unknown.join(', ')}. It takes only ${lists.join(', ')}.")
    def nodes = lists.collectEntries { key ->
        def list = classic.get(key) == null ? [] : classic.get(key)
        String typeKey = key == "whenNodes" ? "triggerType" : "actionType"
        if (!(list instanceof List) || !list.every { it instanceof Map && it.get(typeKey)?.toString()?.trim() }) {
            throw new IllegalArgumentException("definition.${key} must be a list of 1.0 nodes, each with its ${typeKey}.")
        }
        // The hub stores an unknown config key without an error, so fields nested there would be lost silently.
        if (list.any { it.containsKey("config") }) throw new IllegalArgumentException("definition.${key} has a 1.0 node with a config object. A 1.0 node keeps its fields beside ${typeKey}; only a 2.0 node has config.")
        [(key): list.every { it.index instanceof Number } ? list.sort(false) { it.index as Integer } : list]
    }
    // The 1.0 builder's "click to edit" rows hold no choice yet, and 2.0 refuses their types.
    def when = nodes.whenNodes.findAll { !(it.triggerType.toString() in ["sampleTrigger", "sampleCondition"]) }
    int dropped = nodes.whenNodes.size() - when.size()
    if (dropped) notes << "Left out ${dropped} unfinished 1.0 row(s) (sampleTrigger or sampleCondition), which 2.0 does not accept.".toString()
    def convert = { List list, String typeKey, String prefix ->
        // Not fields of the rule: the list position, the text the builder shows and copies of other fields.
        def notConfig = [typeKey, "id", "kind", "index", "type", "result", "description", "deviceIds", "predefinedColor"]
        def out = []
        list.eachWithIndex { node, i ->
            out << [id: "${prefix}-${i + 1}".toString(), type: node.get(typeKey).toString(), config: node.findAll { k, v -> !(k.toString() in notConfig) }]
        }
        out
    }
    def isCondition = { it.triggerType.toString().endsWith("Condition") || it.triggerType.toString() in ["timeIsBetween", "daysOfWeek"] }
    def triggers = convert(when.findAll { !isCondition(it) }, "triggerType", "trigger")
    def branches = ["true": convert(nodes.thenNodes, "actionType", "then"), "false": convert(nodes.elseNodes, "actionType", "else")]
    def doc = [version: 1, nodes: triggers.collect { [id: it.id, kind: "trigger", type: it.type, config: it.config] },
               edges: triggers.collect { [from: it.id, to: "trigger-merge", port: "next"] }]
    doc.nodes << [id: "trigger-merge", kind: "merge", type: "triggerMerge", config: [:]]
    doc.nodes << [id: "decision", kind: "decision", type: "all", config: [conditions: convert(when.findAll(isCondition), "triggerType", "condition")]]
    doc.edges << [from: "trigger-merge", to: "decision", port: "next"]
    branches.each { port, actions ->
        actions.eachWithIndex { action, i ->
            doc.nodes << [id: action.id, kind: "action", type: action.type, config: action.config]
            doc.edges << (i == 0 ? [from: "decision", to: action.id, port: port] : [from: actions[i - 1].id, to: action.id, port: "next"])
        }
    }
    return doc
}

// Pauses or resumes a rule; null once the change landed, else why not. The hub can answer an error for a change
// that landed (it does when a rule never saved is paused), so without its success the rule's own flag decides.
// Never throws: a create or restore must not lose track of the rule it is working on.
private String _vrbPauseTo(Integer appId, boolean target) {
    Map sent
    try {
        sent = _vrbSetPaused(appId, target)
    } catch (Exception e) {
        sent = [error: "the ${target ? 'pause' : 'resume'} request failed (${e.message})"]
    }
    if (sent.confirmed == true) return null
    def actual = null
    String unread = "the rule did not read back"
    try {
        actual = _vrbFetchGraph(appId)?.rulePaused
    } catch (Exception e) {
        unread = "its pause state could not be read: ${e.message}"
    }
    if (actual == target) return null
    return sent.error ?: (actual == null ? unread : "it is still ${actual ? 'paused' : 'not paused'}")
}

def toolGetVisualRule(args) {
    if (args?.ruleId == null) throw new IllegalArgumentException("ruleId is required. hub_list_rules lists Visual Rules (kind 'visualRule') with their ids.")
    def ruleId = normalizeRuleId(args.ruleId)
    Map found
    try {
        found = _vrbDetectRule(ruleId, false)
    } catch (Exception e) {
        mcpLog("warn", "vrb", "hub_get_visual_rule failed for ${ruleId}: ${e.message}")
        return [success: false, ruleId: ruleId, error: "Could not read Visual Rule ${ruleId}: ${e.message}", note: "Likely a transient hub error; retry."]
    }
    if (found.result != null) return found.result
    def detected = found.detected
    def d = detected.data
    def out = [success: true, ruleId: ruleId, name: d.name, version: detected.format == "graph" ? "2.0" : "1.0", paused: d.rulePaused == true]
    if (detected.format == "classic") {
        out.definition = [whenNodes: d.whenNodes, thenNodes: d.thenNodes, elseNodes: d.elseNodes]
        out.note = "${detected.neverSaved ? 'This rule has no document: it was never saved, or its stored state was cleared (a backup can bring it back). ' : ''}${_vrbReadOnlyText()}".toString()
        return out
    }
    out.definition = d.definition
    if (d.definitionParseError) {
        out.definitionError = d.definitionParseError
        out.ruleJson = d.ruleJson
    } else if (d.definition == null) {
        out.note = "This rule has no document: it was never saved, or its stored state was cleared (a backup can bring it back)."
    }
    ["revision", "validationErrors", "validationIssues", "referencedDeviceIds"].each { k -> if (d[k] != null) out[k] = d[k] }
    if (d.containsKey("runtimeActive")) out.activated = d.runtimeActive
    if (d.ruleApps instanceof List) {
        if (args.includeRuleApps == true) out.ruleApps = d.ruleApps
        else out.ruleAppCount = d.ruleApps.size()
    }
    return out
}

def toolSetVisualRule(args) {
    requireDestructiveConfirm(args?.confirm as Boolean)
    String name = args?.name?.toString()?.trim()
    def notes = []
    Map doc = args?.definition != null ? _vrbDocument(args.definition, notes) : null
    if (_isRedactionMarker(groovy.json.JsonOutput.toJson([args?.name, doc]))) {
        throw new IllegalArgumentException("name or definition contains a redaction marker: the stored value holds a secret that reads hide. Send the real value in its place; nothing was written.")
    }
    if (args?.ruleId == null) {
        if (args?.paused != null && !(args.paused instanceof Boolean)) throw new IllegalArgumentException("paused must be true or false (a Boolean), got: ${args.paused}. Nothing was written.")
        if (!name) throw new IllegalArgumentException("name is required when creating a Visual Rule (ruleId omitted).")
        if (doc == null) throw new IllegalArgumentException("definition is required when creating a Visual Rule. See hub_get_tool_guide(section='visual_rule_reference').")
        return _vrbConverted(_vrbCreate(name, doc, args.paused == true), notes, args.definition)
    }
    if (args.paused != null) throw new IllegalArgumentException("paused only applies to a new rule. Pause and resume Visual Rule ${args.ruleId} with hub_call_rule; nothing was written.")
    if (doc == null && !name) {
        throw new IllegalArgumentException("Nothing to change: send definition (a full replacement) and/or name (a rename) with ruleId. Pause and resume a Visual Rule with hub_call_rule.")
    }
    def ruleId = normalizeRuleId(args.ruleId)
    _requireUnprotectedAppMutation(ruleId, "edit visual rule")
    Map found
    try {
        found = _vrbDetectRule(ruleId, true)
    } catch (Exception e) {
        mcpLog("warn", "vrb", "hub_set_visual_rule could not read rule ${ruleId}: ${e.message}")
        return [success: false, ruleId: ruleId, error: "Could not read Visual Rule ${ruleId}: ${e.message}", note: "Nothing was written. Likely a transient hub error; retry."]
    }
    if (found.result != null) return found.result
    def detected = found.detected
    if (detected.format == "classic") {
        throw new IllegalArgumentException("Rule ${ruleId} is a Visual Rule Builder 1.0 rule; nothing was written. ${_vrbReadOnlyText()}")
    }
    def d = detected.data
    String newName = name ?: d.name?.toString()
    try {
        return _vrbFitPrevious(_vrbConverted(_vrbEditGraph(ruleId, d, newName, doc), notes, args.definition))
    } catch (Exception e) {
        mcpLog("error", "vrb", "hub_set_visual_rule edit failed for ${ruleId}: ${e.message}")
        return [success: false, ruleId: ruleId, error: "Saving Visual Rule ${ruleId} failed: ${e.message}",
                note: "Read the rule with hub_get_visual_rule(ruleId=${ruleId}) before retrying; the save may have landed."]
    }
}

// previousDefinition is an extra: one too large for the response is left out, so the edit's own result still fits.
private Map _vrbFitPrevious(Map out) {
    if (out.previousDefinition != null && _toolResultEnvelopeBytes(out) > 95000) {
        out.remove("previousDefinition")
        out.previousDefinitionOmitted = "The previous document is too large to return with this result."
    }
    return out
}

// Says that a 1.0 definition was converted, and what the conversion left out.
private Map _vrbConverted(Map out, List notes, def raw) {
    boolean classic = raw instanceof CharSequence ? _vrbIsClassic(new groovy.json.JsonSlurper().parseText(raw.toString())) : _vrbIsClassic(raw)
    if (classic) out.convertedFrom = "1.0"
    if (notes) out.conversionNotes = notes
    return out
}

private Map _vrbCreate(String name, Map doc, boolean paused) {
    Map created
    try {
        created = _vrbCreateChild()
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        mcpLog("error", "vrb", "hub_set_visual_rule create failed: ${e.message}")
        return [success: false, error: "Creating the Visual Rule failed: ${e.message}",
                note: "Before retrying, check hub_list_rules for an empty unnamed Visual Rule and delete it with hub_delete_native_app; if there is none, no rule was created."]
    }
    Integer id = created.appId
    String notPaused = paused ? _vrbPauseTo(id, true) : null
    if (notPaused) {
        return [success: false, error: "Creating the Visual Rule failed: the new rule could not be paused (${notPaused}), so its document was not saved.".toString(),
                note: "${_vrbTryCleanupShell(id)} Retry the create.".toString()]
    }
    Map verdict = _vrbPostGraph(id, _vrbStoredName(name, paused), _vrbPretty(doc))
    if (verdict.stored != true || (verdict.activated == false && _vrbHasValidationErrors(verdict))) {
        // A new rule whose document failed validation, or that the hub did not store, is not left behind;
        // one stored but not activated for another reason (activationError) is kept.
        String why = verdict.stored == true ? "the hub stored it but did not activate it because the document has validation errors" :
                (verdict.stored == false ? "the hub did not store it (${verdict.error})" : "the hub's answer could not be read (${verdict.error})")
        def out = [success: false, error: "Creating the Visual Rule failed: ${why}.".toString()] + _vrbVerdictFields(verdict)
        out.remove("activated")
        out.note = verdict.stored == null ?
                "The hub's answer to the save was lost. ${_vrbTryCleanupShell(id)} Retry the create.".toString() :
                "${_vrbTryCleanupShell(id)} ${_vrbFixText(verdict)} See hub_get_tool_guide(section='visual_rule_reference').".toString()
        return out
    }
    def out = [success: true, ruleId: id, name: name, version: "2.0", created: true, paused: paused] + _vrbVerdictFields(verdict)
    if (verdict.activated == false) {
        out.note = "Stored but NOT activated: ${verdict.activationError ?: 'the hub reports no active runtime'}. Saving the document again retries activation.".toString()
    } else if (paused) {
        out.note = "Stored. The rule is paused, so it does not run until hub_call_rule(action:'resume')."
    }
    return out
}

// What re-sends a 2.0 rule's document: the stored string when it holds the rule, else the parsed
// graphDocument the read used.
private String _vrbStoredJson(Map d) {
    def stored = d.ruleJson?.toString()
    def parsed = null
    try { parsed = stored?.trim() ? new groovy.json.JsonSlurper().parseText(stored) : null } catch (Exception ignored) { }
    return (parsed instanceof Map && parsed.nodes instanceof List && parsed.nodes) ? stored : _vrbPretty(d.definition as Map)
}

// The hub keeps a document it cannot activate as an inactive draft, which would break a working rule, paused
// or not: d, the rule as it was read before the save, goes back as it was stored. out becomes the failure.
private void _vrbUndo(Integer ruleId, Map d, Map verdict, Map out, String sent) {
    boolean paused = d.rulePaused == true
    Map back = _vrbPostGraph(ruleId, (d.rawName ?: "").toString(), _vrbStoredJson(d))
    boolean restored = back.stored == true && back.activated != false
    out.success = false
    out.restored = restored
    // These describe the rule as it now is, not the refused document.
    if (back.stored == true) {
        out.name = d.name
        ["revision", "referencedDeviceIds"].each { k ->
            out.remove(k)
            if (back[k] != null) out[k] = back[k]
        }
    }
    if (back.stored != false) out.activated = back.activated
    if (out.activated == null) out.remove("activated")
    out.error = "The hub stored the ${sent} but did not activate the rule, so the rule would no longer run: ${_vrbInactiveReason(verdict)}.".toString()
    String fix = _vrbFixText(verdict)
    if (restored) {
        out.note = "The previous document and name were saved back and the rule ${paused ? 'is still paused' : 'is active again'}. ${fix}".toString()
    } else if (back.stored == true) {
        out.note = "The previous document was saved back but is not running: the hub did not activate it either (${_vrbInactiveReason(back)}). Read the rule with hub_get_visual_rule(ruleId=${ruleId}). ${fix}".toString()
    } else if (back.stored == false) {
        out.note = "Saving the previous document back failed (${back.error}): the rule is stored as an inactive draft and is NOT running. ${fix}${out.previousDefinition != null ? ' Saving the previous document again also restores the rule.' : ''}".toString()
    } else {
        out.note = "Whether the previous document was saved back is unknown (${back.error}); read the rule with hub_get_visual_rule(ruleId=${ruleId}) before retrying.".toString()
    }
    if (!restored) mcpLog("warn", "vrb", "Visual Rule ${ruleId} save not activated; save-back stored=${back.stored}, activated=${back.activated} (${_vrbInactiveReason(back)}): the rule is not active or its state is unknown")
}

private Map _vrbEditGraph(Integer ruleId, Map d, String name, Map doc) {
    String ruleJson
    if (doc != null) {
        ruleJson = _vrbPretty(doc)
    } else {
        if (!(d.definition instanceof Map)) {
            return [success: false, ruleId: ruleId,
                    error: d.definitionParseError ? "Rename refused: rule ${ruleId}'s stored document could not be read (${d.definitionParseError}); nothing was written." :
                            "Rename refused: rule ${ruleId} has no stored document yet; nothing was written.",
                    note: "Send the new name together with a definition."]
        }
        if (d.runtimeActive == true && d.validationErrors) {
            // The hub checks the document again on every save, so re-sending this one would stop the rule.
            return [success: false, ruleId: ruleId, name: d.name, version: "2.0", validationErrors: d.validationErrors,
                    error: "Rename refused: rule ${ruleId} is active, but its stored document now has validation errors (${d.validationErrors.join('; ')}), so saving it again would stop the rule. Nothing was written.".toString(),
                    note: "Send the new name together with a definition that fixes them."]
        }
        ruleJson = _vrbStoredJson(d)
    }
    boolean paused = d.rulePaused == true
    Map verdict = _vrbPostGraph(ruleId, _vrbStoredName(name, paused), ruleJson)
    def out = [success: verdict.stored == true, ruleId: ruleId, name: name, version: "2.0"] + _vrbVerdictFields(verdict)
    if (doc != null && d.definition instanceof Map) out.previousDefinition = d.definition
    if (verdict.stored == null) {
        out.remove("name")
        out.error = "Whether the hub stored the rule is unknown: ${verdict.error}.".toString()
        out.note = "Read the rule with hub_get_visual_rule(ruleId=${ruleId}) before retrying.".toString()
    } else if (verdict.stored == false) {
        out.name = d.name
        out.remove("activated") // the refused document's, not the rule's
        out.error = "The hub did not store the rule: ${verdict.error}.".toString()
        out.note = "The rule's previous name and document are unchanged. See hub_get_tool_guide(section='visual_rule_reference')."
    } else if (verdict.activated == false && d.runtimeActive == true) {
        _vrbUndo(ruleId, d, verdict, out, doc != null ? 'new document' : 'new name')
    } else if (verdict.activated == false) {
        out.note = "Stored as an inactive draft: the hub did not activate it${_vrbHasValidationErrors(verdict) ? ' because of the validation errors listed' : (verdict.activationError ? " (${verdict.activationError})" : '')}. The rule was not active before this save; fix the document and save again to activate it.".toString()
    } else if (paused) {
        out.note = "Stored. The rule is paused, so it does not run until hub_call_rule(action:'resume')."
    }
    return out
}

private Map _vrbRestoreFromSnapshot(Map snapshot, String fileName) {
    // Restore arm for visual_rule backup snapshots (routed here by _rmRestoreFromBackup): the captured
    // document (vrbFormat + vrbRuleJson, written by _rmBackupRuleSnapshot) is saved back
    // through the builder's own save, in place when the rule still exists, else into a new rule.
    def savedId = (snapshot.appId ?: snapshot.ruleId) as Integer
    _requireUnprotectedAppMutation(savedId, "restore visual rule")
    def fail = { error, note -> [success: false, type: "visual-rule", originalRuleId: savedId, backupFile: fileName, error: error.toString(), note: note.toString()] }
    String format = snapshot.vrbFormat?.toString()
    String ruleJson = null
    def notes = []
    if (format == "classic" && snapshot.vrbDefinition instanceof Map) {
        try { ruleJson = _vrbPretty(_vrbFromClassic(snapshot.vrbDefinition.subMap(["whenNodes", "thenNodes", "elseNodes"]), notes)) }
        catch (IllegalArgumentException e) {
            return fail("This backup's 1.0 rule could not be converted to 2.0: ${e.message}", "Nothing was written. Recreate the rule with hub_set_visual_rule from the backup file's vrbDefinition.")
        }
    }
    if (format == "graph" && snapshot.vrbRuleJson) {
        def parsed = null
        String parseError = null
        try { parsed = new groovy.json.JsonSlurper().parseText(snapshot.vrbRuleJson.toString()) } catch (Exception e) { parseError = e.message }
        if (!(parsed instanceof Map)) {
            return fail("This Visual Rule snapshot's captured document is not a JSON object${parseError ? " (${parseError})" : ''}.", "Recreate the rule with hub_set_visual_rule.")
        }
        ruleJson = snapshot.vrbRuleJson.toString()
    }
    if (ruleJson == null) {
        return fail(snapshot.vrbGraphEmpty == true ? "This Visual Rule had no stored document when the backup was taken, so there is nothing to restore." :
                "This Visual Rule snapshot carries no captured document.", "Recreate the rule with hub_set_visual_rule; see hub_get_tool_guide(section='visual_rule_reference').")
    }
    String name = snapshot.appLabel?.toString()?.trim() ?: "restored-visual-rule-${savedId}".toString()
    boolean pausedWanted = snapshot.vrbRulePaused == true
    // Outside the try, so a failure after the recreate can clean up the rule it made.
    Integer targetId = null
    boolean recreated = false
    try {
        def existence = _vrbAppExistence(savedId)
        if (existence.state == "unknown") {
            return fail("Could not determine whether app ${savedId} still exists (${existence.error}); nothing was written.", "Retry once the hub answers; a restore never recreates on an unknown answer.")
        }
        def existing = null
        if (existence.state == "found") {
            try { existing = _vrbDetect(savedId) }
            catch (Exception readError) {
                return fail("App ${savedId} still exists but could not be read (${readError.message}); nothing was written.", "Retry once the hub answers; a restore never recreates a rule that still exists.")
            }
        }
        String installedType = existence.info?.type?.toString() ?: ""
        if (existing == null && installedType.startsWith("Visual Rule Builder")) {
            return fail("App ${savedId} still exists as a ${installedType} but its document could not be read; nothing was written.", "Retry once the hub answers, or delete the rule with hub_delete_native_app and restore again to recreate it.")
        }
        if (existing?.format == "classic" || installedType == "Visual Rule Builder 1.0") {
            return fail("App ${savedId} still exists as a Visual Rule Builder 1.0 rule, which the hub keeps read-only; nothing was written.", "Delete the rule with hub_delete_native_app and restore again: it comes back as a 2.0 rule with a new id.")
        }
        recreated = existing == null
        targetId = recreated ? _vrbCreateChild().appId : savedId
        boolean pausedBefore = existing?.data?.rulePaused == true
        boolean pausedNow = pausedBefore
        if (pausedWanted && !pausedNow) {
            String notPaused = _vrbPauseTo(targetId, true)
            if (notPaused) {
                return recreated ? fail("The recreated rule could not be paused (${notPaused}), so its document was not saved.", "${_vrbTryCleanupShell(targetId)} Restore again.") :
                        fail("Visual Rule ${targetId} could not be paused (${notPaused}), so the backup's document was not saved.", "The rule keeps its document. Check whether it is paused with hub_get_visual_rule(ruleId=${targetId}) before retrying.")
            }
            pausedNow = true
        }
        def out = [type: "visual-rule", ruleId: targetId, originalRuleId: savedId, recreated: recreated, backupFile: fileName, version: "2.0", name: name]
        Map verdict = _vrbPostGraph(targetId, _vrbStoredName(name, pausedNow), ruleJson)
        boolean stored = verdict.stored == true
        out.success = stored
        out.putAll(_vrbVerdictFields(verdict))
        if (!stored) out.error = "${verdict.stored == false ? 'The hub did not store the restored document' : 'Whether the hub stored the restored document is unknown'}: ${verdict.error}.".toString()
        if (format == "classic") out.convertedFrom = "1.0"
        if (notes) out.conversionNotes = notes
        out.paused = pausedNow
        boolean refused = verdict.stored == false && !recreated
        if (refused || (stored && verdict.activated == false && existing?.data?.runtimeActive == true)) {
            Map before = existing.data
            if (refused) {
                out.name = before.name
                out.remove("activated") // the refused document's, not the rule's
                out.note = "The rule keeps its name and document."
            } else {
                // The backup's document would stop a working rule: undone, as an edit is.
                if (before.definition instanceof Map) out.previousDefinition = before.definition
                _vrbUndo(targetId, before + [rawName: _vrbStoredName(before.name?.toString(), pausedNow)], verdict, out, "backup's document")
            }
            if (pausedNow != pausedBefore) {
                String notResumed = _vrbPauseTo(targetId, false)
                out.paused = notResumed != null
                if (notResumed) out.note += " The rule was paused for the restore and is not confirmed running again (${notResumed}): resume it with hub_call_rule(action:'resume').".toString()
            }
            mcpLog("warn", "vrb", "Visual Rule snapshot restore for ${savedId} -> ${targetId} did not take: ${out.error}")
            return _vrbFitPrevious(out)
        }
        if (stored && pausedNow && !pausedWanted) {
            String notResumed = _vrbPauseTo(targetId, false)
            out.paused = notResumed != null
            if (notResumed) {
                out.success = false
                out.error = "The document was restored but the rule is not confirmed running (${notResumed}).".toString()
            }
        }
        if (out.success) {
            out.note = recreated ? "The Visual Rule was deleted; it was recreated as app ${targetId} with its document." : "The Visual Rule's document was restored in place."
            if (out.activated == false) out.note += " It is stored but NOT activated: ${out.activationError ?: (out.validationErrors ? 'validationErrors names the problems' : 'the hub reports no active runtime')}.".toString()
        } else if (recreated && !stored) {
            // The note names the rule and whether it is gone.
            out.remove("ruleId")
            out.recreated = false
            out.note = "${_vrbTryCleanupShell(targetId)} Check hub_list_rules before retrying, so a retry does not make a second copy.".toString()
        } else if (stored) {
            out.note = "The document was restored as app ${targetId}; resume it with hub_call_rule(action:'resume') and confirm with hub_get_visual_rule(ruleId=${targetId}).".toString()
        } else {
            out.note = "Read the rule with hub_get_visual_rule(ruleId=${targetId}) to see what the hub kept.${pausedNow != pausedBefore ? " It was paused for the restore: resume it with hub_call_rule(action:'resume') if it should run." : ''}".toString()
        }
        mcpLog(out.success ? "info" : "warn", "vrb", "Visual Rule snapshot restore for ${savedId} -> ${targetId} (recreated=${recreated}): ${out.success ? 'restored' : out.error}")
        return out
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        mcpLog("error", "vrb", "Visual Rule restore failed for snapshot of ${savedId}: ${e.message}")
        def out = fail("Visual Rule restore failed: ${e.message}".toString(), "")
        if (recreated && targetId != null) {
            out.note = "${_vrbTryCleanupShell(targetId)} Check hub_list_rules before retrying, so a retry does not make a second copy.".toString()
        } else if (targetId != null) {
            out.ruleId = targetId
            out.note = "Read the rule with hub_get_visual_rule(ruleId=${targetId}) before retrying; the restore may have landed.".toString()
        } else {
            out.note = "Check hub_list_rules before retrying, so a retry does not make a second copy; or recreate the rule with hub_set_visual_rule."
        }
        return out
    }
}

// The hub_get_tool_guide(section='visual_rule_reference') body. A method, not a field: the Groovy
// sandbox has no static field initializers.
private String _vrbGuideSection() {
    return '''## Visual Rules reference (`hub_get_visual_rule` / `hub_set_visual_rule`)

A Visual Rule is one rule made in the hub's Visual Rules Builder: triggers (any one fires it), a condition gate, then/else actions and, in 2.0, a common tail. Each rule is ONE JSON document, the same one the builder edits. The tools pass that document through unchanged; the hub validates it and answers with its own errors.

- List: `hub_list_rules` returns Visual Rules beside Rule Machine rules (`kind: 'visualRule'`, `version` '2.0' or '1.0', `status`).
- Read: `hub_get_visual_rule(ruleId)` returns `name`, `version`, `paused` and `definition` (the hub's document). A 2.0 read adds `activated` (the document passed validation and has a live runtime; a paused rule keeps it but starts no new runs; one already waiting may still finish), `validationErrors`, `validationIssues`, `referencedDeviceIds`, `revision` and `ruleAppCount` (`includeRuleApps: true` lists `ruleApps`, the apps a `runRule` action may target).
- Write: `hub_set_visual_rule` (below). Pause, resume and run: `hub_call_rule`. Delete: `hub_delete_native_app`, which saves a backup first.

### Version 2.0 document

```text
{"version": 1,
 "nodes": [{"id": "...", "kind": "trigger|merge|decision|action", "type": "...", "config": {...}}, ...],
 "edges": [{"from": "...", "to": "...", "port": "next|true|false"}, ...]}
```

- Structure nodes: exactly one `{kind: "merge", type: "triggerMerge"}` and one `{kind: "decision", type: "all"|"any"}`; at most one `{kind: "merge", type: "branchMerge"}` before a common tail. The builder's ids are `trigger-merge`, `decision`, `branch-merge`.
- Edges: every trigger -> triggerMerge (`next`); triggerMerge -> decision (`next`); decision -> first THEN action (`true`) and first ELSE action (`false`); each action -> the next (`next`); the last action of each branch may go to the branchMerge (`next`), which leads on (`next`) through the common actions.
- Conditions are not nodes: they sit in the decision as `config.conditions: [{id, type, config}]` (no `kind`). `all` needs every condition, `any` at least one (and needs at least one condition); an empty list is unconditional.
- Every per-type field lives in `config`; device fields are lists of device ids (`hub_list_devices`) except `pushButton`'s `button`, which is one id, mode fields mode ids (`hub_list_modes`), times `HHmm` strings ("0730"). Names are never accepted in place of ids.
- Type names (the hub says a type is unsupported but not which ones exist):
  - Triggers: switch, motion, contact, presence, button, lock, garageDoor, temperature, humidity, illuminance, power, water, smoke, co, acceleration, shock, alarm, timeOfDay, sunriseSunset, systemMode.
  - Conditions: timeIsBetween, daysOfWeek, systemModeCondition, thermostatModeCondition; with the suffix `Condition` (switchCondition): motion, contact, presence, acceleration, water, smoke, co, temperature, humidity, illuminance, power, switch, lock, garageDoor.
  - Actions: turnOn, turnOff, toggle, setBrightness, setColorTemp, setColor, setLightEffect, lock, unlock, turnOnAlarm, turnOffAlarm, openValve, closeValve, openGarageDoor, closeGarageDoor, openWindowShade, closeWindowShade, setShadePosition, pushButton, sendNotification, speakNotification, controlPlayer, controlThermostat, setFanSpeed, setMode, setModeUnlessAway, exitAwayMode, runRule, wait, cancelWait, repeatAction, sample.
- Find a type's `config` fields by sending it: `validationErrors` names each missing or wrong field with the values it accepts. An unknown `config` key is stored and ignored, with no error. `hub_get_visual_rule` on a rule built in the hub's builder shows a working document to copy from.

Example (2.0): a switch turning on dims a light after sunset, otherwise turns it off.

```text
hub_set_visual_rule(name="Hall light", confirm=true, definition={
  "version": 1,
  "nodes": [
    {"id": "t1", "kind": "trigger", "type": "switch", "config": {"switches": [59], "switchEvent": "Turns on"}},
    {"id": "trigger-merge", "kind": "merge", "type": "triggerMerge", "config": {}},
    {"id": "decision", "kind": "decision", "type": "all", "config": {"conditions": [
      {"id": "c1", "type": "timeIsBetween", "config": {"triggerCondition": "sunsetToSunrise"}}]}},
    {"id": "a1", "kind": "action", "type": "setBrightness", "config": {"dimmers": [201], "brightness": 45}},
    {"id": "a2", "kind": "action", "type": "turnOff", "config": {"switches": [201]}}],
  "edges": [
    {"from": "t1", "to": "trigger-merge", "port": "next"},
    {"from": "trigger-merge", "to": "decision", "port": "next"},
    {"from": "decision", "to": "a1", "port": "true"},
    {"from": "decision", "to": "a2", "port": "false"}]})
```

### Version 1.0 rules (read-only)

The hub keeps existing 1.0 rules read-only. `hub_get_visual_rule` reads one (`definition` is `{whenNodes, thenNodes, elseNodes}`), `hub_call_rule` pauses and resumes it, and `hub_delete_native_app` deletes it. Editing or renaming one is refused before any write.

- To change a 1.0 rule, the owner opens it on the hub and presses Migrate to 2.0. The hub makes a paused 2.0 copy and keeps the original; edit the copy here.
- A 1.0 definition is still accepted for a new rule or an edit of a 2.0 rule, and is converted: `whenNodes` that are conditions go into the decision (`all`), the others become triggers, and `thenNodes` / `elseNodes` become the two branches. The result has `convertedFrom: "1.0"`, and `conversionNotes` when unfinished rows were left out. So the definition read from a 1.0 rule can be sent back without `ruleId` to make a 2.0 copy; then pause or delete the original, or both run.
- `hub_restore_backup` brings a deleted 1.0 rule back as a 2.0 rule, converted the same way. While the 1.0 rule still exists, the restore is refused.

### hub_set_visual_rule

- Create: omit `ruleId`, send `name` and `definition`. `paused: true` pauses the new rule before its document is saved, so it never runs first. A hub without the Visual Rules Builder app gets it added.
- Edit: `ruleId` plus `definition` (a whole replacement, never a patch) and/or `name` (a rename re-saves the stored document under the new name). The rule must be a 2.0 rule; its pause state is kept. An edit that sends `definition` returns the document it replaced as `previousDefinition`, when that could be read; one too large for the response is left out and `previousDefinitionOmitted` says so.
- A 2.0 save is one POST, as the builder makes, plus one more to save the previous document back when an edit would break a working rule; the result is the hub's answer: `success` means the hub stored the document; `activated` says whether the hub made it live; `validationErrors` / `validationIssues` (`{nodeId, field, message}`), `activationError`, `storageError`, `deviceTrackingError`, `revision` and `referencedDeviceIds` are passed through when the hub sends them.
- Stored is not running. The hub stores a document that fails validation as an inactive draft and does not run it:
  - a create whose document has validation errors, or that the hub does not store, is deleted again and returns `success: false` with the hub's errors, so no broken rule is left behind (if that delete fails, the note names the rule to delete); a create stored but not activated for another reason (`activationError`) is kept and returns `activated: false` with a note;
  - an edit that would break a working rule, paused or not, is undone: the previous document and name are saved back, and the result is `success: false` with the hub's errors and `restored: true|false`. A rule whose stored document already has `validationErrors` (a device it uses was deleted) keeps running only until the next save, so its old document cannot be put back: fix those errors in the same edit. `hub_restore_backup` over a rule that still exists is undone the same way;
  - an edit of a rule that was not activated keeps the draft and returns `activated: false` with a note.
- Write master, `confirm=true` and a hub backup from the last 24 hours are required. Make tool calls one at a time.

'''
}

// Tool definitions for the Visual Rules tools; concatenated into getAllToolDefinitions() in the main app.
def _getAllToolDefinitions_partVisualRules() {
    return [
        [
            name: "hub_get_visual_rule",
            description: "Read one Visual Rules Builder rule: its name, builder version ('2.0' or '1.0'), paused flag and definition, the hub's own document.[[FLAT_TRIM]] A 2.0 read adds activated (its document is valid and live; a paused rule stays activated), validationErrors, validationIssues, referencedDeviceIds and revision. hub_list_rules lists Visual Rules (kind 'visualRule').[[/FLAT_TRIM]] Document format: hub_get_tool_guide(section='visual_rule_reference').",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    ruleId: [type: "integer", minimum: 1, description: "The Visual Rule's app id, from hub_list_rules (kind 'visualRule')."],
                    includeRuleApps: [type: "boolean", description: "2.0 rule: list ruleApps, the apps a runRule action may target (default: only ruleAppCount)."]
                ],
                required: ["ruleId"]
            ]
        ],
        [
            name: "hub_set_visual_rule",
            description: "Create or replace a Visual Rules Builder 2.0 rule, or rename one, by sending the hub's own rule document. Existing 1.0 rules are read-only on the hub and are refused.[[FLAT_TRIM]] A 1.0 definition is converted to 2.0. The hub validates the document: a create whose document fails validation, or that the hub does not store, is deleted again (one stored but not activated for another reason is kept, activated:false), and an edit that would break a working rule is undone (restored). Pause and resume with hub_call_rule; delete with hub_delete_native_app.[[/FLAT_TRIM]] Requires confirm=true and a hub backup from the last 24 hours. Format, examples and the save contract: hub_get_tool_guide(section='visual_rule_reference').",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    ruleId: [type: "integer", minimum: 1, description: "Visual Rule app id to edit. Omit to create."],
                    name: [type: "string", description: "Rule name. Required on create; renames on edit."],
                    definition: [type: "object", description: "The whole 2.0 rule document: {version, nodes, edges}. Replaces the rule's document; never a patch. A 1.0 {whenNodes, thenNodes, elseNodes} is converted."],
                    paused: [type: "boolean", description: "Create only: true makes the new rule paused. For an existing rule use hub_call_rule."],
                    confirm: [type: "boolean", description: "REQUIRED: must be true (recent backup + user approval)."]
                ],
                required: ["confirm"]
            ]
        ]
    ]
}

def _readOnlyToolNames_partVisualRules() {
    // Read-only classification for this library's tools (a tool absent from every list is a destructive write).
    return ["hub_get_visual_rule"]
}

def _idempotentWriteToolNames_partVisualRules() {
    // hub_set_visual_rule creates when ruleId is omitted, so it is not idempotent.
    return []
}

def _toolDisplayMeta_partVisualRules() {
    return [
        hub_get_visual_rule: [title: "Get Visual Rule", summary: "Read one Visual Rules Builder rule's document, version, paused flag and activation."],
        hub_set_visual_rule: [title: "Author Visual Rule", summary: "Create, replace or rename a Visual Rules Builder 2.0 rule from the hub's own rule document."]
    ]
}
