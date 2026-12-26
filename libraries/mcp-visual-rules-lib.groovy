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
    // GET /app/ruleBuilder20Json/<id>. Every id that is not an enabled 2.0 rule (nonexistent, RM, 1.0, disabled)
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
    return parsed instanceof Map && parsed.success != false ? _vrbData(parsed) : null
}

// A 2.0 rule's data, from its builder read or (a disabled rule) its stored state, which use the same keys.
private Map _vrbData(Map parsed) {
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

// A disabled 2.0 rule: its builder read answers {success:false}, but GET /app/ruleBuilderJson/<id> still
// returns the rule's stored state ({} when it was never saved). The state holds no name, so the caller
// passes the app list's, which carries the pause marker. An unreadable answer throws: it must not read
// as a rule that was never saved.
private Map _vrbFetchDisabled(Integer appId, Object listedName) {
    def text = hubInternalGet("/app/ruleBuilderJson/${appId}")
    if (!text) throw new IllegalStateException("/app/ruleBuilderJson answered an empty body")
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(text)
    } catch (Exception e) {
        throw new IllegalStateException("/app/ruleBuilderJson answered no JSON: ${text.take(120)}")
    }
    if (!(parsed instanceof Map)) throw new IllegalStateException("/app/ruleBuilderJson answered no JSON object")
    def out = _vrbData(parsed)
    out.name = _vrbBareName(listedName, out.rulePaused)
    out.disabled = true
    out.remove("runtimeActive")
    return out
}

// hub_get_rule's health read of a disabled rule, in _ruleCompiledState's shape. A rule never saved reads broken, as an enabled one does.
private Map _vrbDisabledState(Integer appId) {
    try {
        Map d = _vrbFetchDisabled(appId, null)
        List errors = d.validationErrors ?: (d.ruleJson ? [] : ["The rule has no saved document"])
        return [ruleFormat: "vrb-graph", broken: !errors.isEmpty(), validationErrors: errors,
                paused: d.rulePaused, label: null]
    } catch (Exception e) {
        return [ruleFormat: null, readError: e.message]
    }
}

// The hub's own pause marker on a paused rule's name in its app list. The builder read returns the plain name.
private String _vrbPausedSuffix() { " <span class='text-red'>(Paused)</span>" }

private String _vrbBareName(Object raw, boolean paused) {
    // Names are raw strings: remove only the exact runtime suffix, never decode or strip other markup.
    def s = raw?.toString()
    if (s != null && paused && s.endsWith(_vrbPausedSuffix())) s = s.substring(0, s.length() - _vrbPausedSuffix().length())
    return s
}

// The hub UI's own create: a GET that redirects to the new rule's page, and adds the Visual Rules Builder
// app first on a hub without it.
private Integer _vrbCreateChild() {
    def parent = _protectedAppIds().find { getAppByAppId(it as Long)?.appType?.name?.toString() == "Visual Rules Builder" }
    if (parent != null) _requireUnprotectedAppMutation(parent, "create a visual rule under")
    def location = hubInternalGetRaw("/app/createVisualRuleBuilder20Rule")?.location?.toString() ?: ""
    def m = location =~ /\/app\/ruleBuilder20\/(\d+)/
    if (!m.find()) throw new IllegalStateException("the hub's create did not return the new rule's id")
    Integer id = m.group(1).toInteger()
    mcpLog("info", "vrb", "Created Visual Rule Builder 2.0 rule ${id}")
    return id
}

// The hub's own check of a document, on the rule's app; it stores nothing. Null when the document is valid,
// else the failure fields with the hub's errors. A check that gives no verdict refuses the save.
private Map _vrbRefusal(Integer appId, String ruleJson) {
    def check
    try {
        def parentId = getAppByAppId(appId as Long)?.parentAppId
        def handle = parentId == null ? null : getChildAppsByParentId(parentId as Long)?.find { it.id?.toString() == appId.toString() }
        check = handle?.validateRuleJson(ruleJson)
    } catch (Exception e) {
        return [error: "The hub could not check the document (${e.message}), so it was not saved.".toString()]
    }
    if (check instanceof Map && check.valid == true) return null
    if (!(check instanceof Map) || !check.validationErrors) return [error: "The hub gave no verdict on the document, so it was not saved."]
    def out = [error: "The hub refused the document: ${check.validationErrors.join('; ')}. It was not saved.".toString(), validationErrors: check.validationErrors]
    if (check.validationIssues) out.validationIssues = check.validationIssues
    return out
}

private Map _vrbPostGraph(Integer appId, String name, String ruleJson) {
    // The builder's save: {name, ruleJson} with ruleJson a JSON STRING. The hub answers with its own
    // verdict, read the way the UI reads it; the UI does no read-back and neither does this.
    def resp
    try {
        resp = hubInternalPostJson("/app/ruleBuilder20Json/${appId}", groovy.json.JsonOutput.toJson([name: name, ruleJson: ruleJson]))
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
    // It answers success:true for a paused or inactive rule too and runs nothing, so the builder's own state is read
    // first. A rule with validationErrors that is still active does run. As for a Rule Machine rule, a state that cannot
    // be read does not block the run.
    Map rule = null
    String unread = null
    try { rule = _vrbFetchGraph(appId) } catch (Exception e) { unread = e.message ?: e.toString() }
    if (rule?.rulePaused == true) return [success: false, ruleId: appId, dispatched: false, paused: true,
        error: "Visual Rule ${appId} is paused, and the hub does not run a paused rule's actions, so nothing was run.".toString(),
        note: "Resume it first with action:'resume', then run its actions. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
    if (rule?.runtimeActive == false) return [success: false, ruleId: appId, dispatched: false, activated: false,
        error: "Visual Rule ${appId} is not active${rule.validationErrors ? " (${rule.validationErrors.join('; ')})" : ''}, so nothing was run.".toString(),
        note: "Save a valid document with hub_set_visual_rule first, then run its actions. See hub_get_tool_guide(section='visual_rule_reference')."]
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
                note: "Nothing else was tried. Read the rule with hub_get_visual_rule."]
    }
    if (parsed.success != true) {
        return [success: false, ruleId: appId, error: "hub_call_rule action=actions: /app/ruleBuilderRun answered without a success verdict: ${text?.take(200)}".toString(),
                note: _vrbRunUncertainNote()]
    }
    def out = [success: true, ruleId: appId, rmAction: "ruleBuilderRun"]
    if (parsed.message) out.message = parsed.message.toString()
    if (rule == null) {
        out.pausedUnread = true
        out.note = "The rule's state could not be read${unread ? " (${unread})" : ''}, so the run was sent; if the rule is paused or not active, nothing ran. Check with hub_get_visual_rule.".toString()
    }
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

// The one answer to a Visual Rule Builder 1.0 rule, wherever one is named.
private String _vrbClassicText() {
    "Visual Rule Builder 1.0 rules are not supported here, because the hub keeps them read-only. Open the Visual Rules Builder app on the hub and use its Migrate a 1.0 rule page, which makes a paused 2.0 copy to work with. To remove a 1.0 rule, delete it on the hub's Apps page."
}

// A 2.0 rule by id: [data: <its data>], with data.disabled on a disabled one, or [result: <failure result>].
// A 1.0 rule throws the refusal.
private Map _vrbRead(Integer ruleId) {
    def data = _vrbFetchGraph(ruleId)
    if (data != null) return [data: data]
    def existence = _vrbAppExistence(ruleId)
    def info = existence.state == "found" ? existence.info : [:]
    String type = info.type?.toString()
    if (type == "Visual Rule Builder 1.0") throw new IllegalArgumentException("Rule ${ruleId} is a Visual Rule Builder 1.0 rule. Nothing was changed. ${_vrbClassicText()}")
    if (type == "Visual Rule Builder 2.0" && info.disabled == true) return [data: _vrbFetchDisabled(ruleId, info.name)]
    if (type == "Visual Rule Builder 2.0") {
        mcpLog("warn", "vrb", "Visual Rule ${ruleId} is typed 2.0 but ruleBuilder20Json answered no rule")
        return [result: [success: false, ruleId: ruleId,
                         error: "Visual Rule ${ruleId} could not be read (the hub lists it as a Visual Rule Builder 2.0 rule but its builder endpoint answered no rule); nothing was changed. Retry.".toString(),
                         note: "Likely a transient hub error."]]
    }
    return [result: _vrbNotVisualRuleError(ruleId, existence)]
}

private Map _vrbDisabledRefusal(Integer ruleId) {
    return [success: false, ruleId: ruleId, disabled: true,
            error: "Visual Rule ${ruleId} is disabled, and the hub does not save a disabled rule. Nothing was changed.".toString(),
            note: "Enable it first with hub_set_app_disabled(appId=${ruleId}, disabled=false), then retry.".toString()]
}

private Map _vrbNotVisualRuleError(Integer appId, Map existence) {
    // Names the app's real type when it exists, so the caller can route to the right tool.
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

// The 2.0 document to save. Throws before any write; the hub validates the document's content itself.
private Map _vrbDocument(def raw) {
    def doc = raw
    if (raw instanceof CharSequence) {
        try { doc = new groovy.json.JsonSlurper().parseText(raw.toString()) }
        catch (Exception e) { throw new IllegalArgumentException("definition is not valid JSON: ${e.message}") }
    }
    if (!(doc instanceof Map) || !(doc.nodes instanceof List)) throw new IllegalArgumentException("definition must be a Visual Rule Builder 2.0 document ({version, nodes, edges}), with nodes a list. See hub_get_tool_guide(section='visual_rule_reference').")
    return doc
}

// A document as the text the hub stores and caps at 100,000 UTF-8 bytes. JsonOutput writes every non-ASCII character as
// a six-byte unicode escape, which tripled the size of Hebrew text. An escaped backslash is matched first, so text that spells
// out an escape is left alone. Half an emoji pair cannot be written as UTF-8 and stays escaped.
private String _vrbText(Object doc) {
    groovy.json.JsonOutput.toJson(doc).replaceAll(/\\\\|\\ud[89ab][0-9a-f]{2}\\ud[c-f][0-9a-f]{2}|\\u(?!00[0-7]|d[89a-f])[0-9a-f]{4}/) { String run ->
        run == '\\\\' ? run : (run.split(/\\u/) as List).findAll { it }.collect { ((char) Integer.parseInt(it, 16)).toString() }.join('')
    }
}

// Pauses or resumes a rule: null once the hub says it did, else why not. Never throws, so a create or
// restore keeps track of the rule it is working on.
private String _vrbPauseTo(Integer appId, boolean target) {
    try {
        Map sent = _vrbSetPaused(appId, target)
        return sent.confirmed == true ? null : (sent.error ?: "the pause endpoint gave no success verdict")
    } catch (Exception e) {
        return "the ${target ? 'pause' : 'resume'} request failed (${e.message})"
    }
}

def toolGetVisualRule(args) {
    if (args?.ruleId == null) throw new IllegalArgumentException("ruleId is required. hub_list_rules lists Visual Rules (kind 'visualRule') with their ids.")
    def ruleId = normalizeRuleId(args.ruleId)
    Map found
    try {
        found = _vrbRead(ruleId)
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        mcpLog("warn", "vrb", "hub_get_visual_rule failed for ${ruleId}: ${e.message}")
        return [success: false, ruleId: ruleId, error: "Could not read Visual Rule ${ruleId}: ${e.message}", note: "Likely a transient hub error; retry."]
    }
    if (found.result != null) return found.result
    def d = found.data
    def out = [success: true, ruleId: ruleId, name: d.name, version: "2.0", paused: d.rulePaused == true]
    if (d.disabled) out.disabled = true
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
    requireDestructiveConfirm(args?.confirm)
    String name = args?.name?.toString()?.trim()
    Map doc = args?.definition != null ? _vrbDocument(args.definition) : null
    // Compact: the hub stores the text as sent and caps it at 100,000 bytes.
    String ruleJson = doc != null ? _vrbText(doc) : null
    if (_isRedactionMarker(groovy.json.JsonOutput.toJson([args?.name, doc]))) {
        throw new IllegalArgumentException("name or definition contains a redaction marker: the stored value holds a secret that reads hide. Send the real value in its place; nothing was written.")
    }
    Map out
    if (args?.ruleId == null) {
        if (args?.paused != null && !(args.paused instanceof Boolean)) throw new IllegalArgumentException("paused must be true or false (a Boolean), got: ${args.paused}. Nothing was written.")
        if (!name) throw new IllegalArgumentException("name is required when creating a Visual Rule (ruleId omitted).")
        if (ruleJson == null) throw new IllegalArgumentException("definition is required when creating a Visual Rule. See hub_get_tool_guide(section='visual_rule_reference').")
        out = _vrbCreate(name, ruleJson, args.paused == true)
    } else {
        if (args.paused != null) throw new IllegalArgumentException("paused only applies to a new rule. Pause and resume Visual Rule ${args.ruleId} with hub_call_rule; nothing was written.")
        if (ruleJson == null && !name) {
            throw new IllegalArgumentException("Nothing to change: send definition (a full replacement) and/or name (a rename) with ruleId. Pause and resume a Visual Rule with hub_call_rule.")
        }
        Integer ruleId = normalizeRuleId(args.ruleId)
        _requireUnprotectedAppMutation(ruleId, "edit visual rule")
        out = _vrbEdit(ruleId, name, ruleJson)
    }
    // The hub's reason goes to the log too; the generic failure record does not carry it.
    if (out.success != true) mcpLog("warn", "vrb", "hub_set_visual_rule ${args.ruleId == null ? "create of '${name}'" : "edit of rule ${args.ruleId}"} failed: ${out.error}")
    return out
}

private Map _vrbEdit(Integer ruleId, String name, String ruleJson) {
    Map found
    try {
        found = _vrbRead(ruleId)
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        return [success: false, ruleId: ruleId, error: "Could not read Visual Rule ${ruleId}: ${e.message}", note: "Nothing was written. Likely a transient hub error; retry."]
    }
    if (found.result != null) return found.result
    Map d = found.data
    if (d.disabled) return _vrbDisabledRefusal(ruleId)
    // A rename re-sends the stored text, or the parsed document when the rule holds no text.
    String sent = ruleJson ?: (d.ruleJson?.toString()?.trim() ? d.ruleJson.toString() : (d.definition != null ? _vrbText(d.definition) : null))
    if (sent == null) {
        return [success: false, ruleId: ruleId, error: "Rename refused: rule ${ruleId} has no stored document yet; nothing was written.".toString(),
                note: "Send the new name together with a definition."]
    }
    Map out = _vrbSave(ruleId, d, name ?: d.name?.toString(), sent, d.rulePaused == true)
    if (out.success != true && out.validationErrors && ruleJson == null) out.note = "The rule keeps its name and document. To rename it, send the new name together with a definition that fixes these errors."
    if (ruleJson != null && out.stored != false && d.definition instanceof Map) {
        // An extra: one too large for the response is left out, so the edit's own result still fits.
        out.previousDefinition = d.definition
        if (_toolResultEnvelopeBytes(out) > 95000) {
            out.remove("previousDefinition")
            out.previousDefinitionOmitted = "The previous document is too large to return with this result."
        }
    }
    out.remove("stored")
    return out
}

// Checks a document and saves it to an existing rule (d, as read before), leaving the rule paused or not as asked.
// The result's stored is false when the rule still holds its old document and null when that is unknown.
private Map _vrbSave(Integer ruleId, Map d, String name, String ruleJson, boolean paused) {
    def out = [success: false, ruleId: ruleId, name: d.name, version: "2.0", stored: false]
    String kept = "The rule keeps its name and document."
    Map refusal = _vrbRefusal(ruleId, ruleJson)
    if (refusal != null) return out + refusal + [note: "${kept} See hub_get_tool_guide(section='visual_rule_reference').".toString()]
    boolean toPause = paused && d.rulePaused != true
    // Paused before the save, so a document meant to be paused never runs first.
    String pauseError = toPause ? _vrbPauseTo(ruleId, true) : null
    if (pauseError) return out + [error: "The rule could not be paused (${pauseError}), so nothing was saved.".toString(), note: "${kept} Check whether it is paused with hub_get_visual_rule(ruleId=${ruleId}).".toString()]
    Map verdict = _vrbPostGraph(ruleId, name, ruleJson)
    out.putAll(_vrbVerdictFields(verdict))
    out.stored = verdict.stored
    if (verdict.stored != true) {
        out.remove("activated") // the refused document's, not the rule's
        if (verdict.stored == null) out.remove("name")
        out.error = (verdict.stored == null ? "Whether the hub stored the rule is unknown: ${verdict.error}." : "The hub did not store the rule: ${verdict.error}.").toString()
        out.note = verdict.stored == null ? "Read the rule with hub_get_visual_rule(ruleId=${ruleId}) before retrying.".toString() : kept
        // Resumed only when the old document is known to be kept.
        if (toPause) {
            String notResumed = verdict.stored == null ? "its document is unknown" : _vrbPauseTo(ruleId, false)
            out.note += (notResumed ? " It was paused first and is still paused (${notResumed}): use hub_call_rule(action:'resume') if it should run." : " It was paused for this and is running again.").toString()
        }
        return out
    }
    out.success = true
    out.name = name
    pauseError = !paused && d.rulePaused == true ? _vrbPauseTo(ruleId, false) : null
    if (pauseError) {
        out.success = false
        out.error = "The document was saved but the rule could not be resumed (${pauseError}).".toString()
        out.note = "Resume it with hub_call_rule(action:'resume')."
    } else {
        _vrbStateNote(out, paused)
    }
    return out
}

// Says why a stored rule does not run.
private void _vrbStateNote(Map out, boolean paused) {
    if (out.activated == false) {
        out.note = "Stored but NOT activated: ${out.activationError ?: 'the hub reports no active runtime'}. Saving the document again retries activation.".toString()
    } else if (paused) {
        out.note = "Stored. The rule is paused, so it does not run until hub_call_rule(action:'resume')."
    }
}

private Map _vrbCreate(String name, String ruleJson, boolean paused) {
    Integer id
    try {
        id = _vrbCreateChild()
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        return [success: false, error: "Creating the Visual Rule failed: ${e.message}".toString(),
                note: "Before retrying, look in hub_list_rules for a Visual Rule named 'New rule' and delete it with hub_delete_native_app; if there is none, no rule was created."]
    }
    Map failed = _vrbRefusal(id, ruleJson)
    if (failed != null) {
        failed.note = "${_vrbTryCleanupShell(id)} ${failed.validationErrors ? 'Fix the document and create it again' : 'Retry the create'}. See hub_get_tool_guide(section='visual_rule_reference').".toString()
        return [success: false] + failed
    }
    // Paused before the save, so it never runs first.
    String notPaused = paused ? _vrbPauseTo(id, true) : null
    Map verdict = notPaused ? null : _vrbPostGraph(id, name, ruleJson)
    if (verdict?.stored != true) {
        failed = [success: false] + (verdict ? _vrbVerdictFields(verdict) : [:])
        failed.remove("activated")
        failed.error = "Creating the Visual Rule failed: ${notPaused ? "the new rule could not be paused (${notPaused}), so its document was not saved" : (verdict.stored == false ? "the hub did not store it (${verdict.error})" : "the hub's answer could not be read (${verdict.error})")}.".toString()
        failed.note = "${_vrbTryCleanupShell(id)} Then retry the create.".toString()
        return failed
    }
    def out = [success: true, ruleId: id, name: name, version: "2.0", created: true, paused: paused] + _vrbVerdictFields(verdict)
    _vrbStateNote(out, paused)
    return out
}

private Map _vrbRestoreFromSnapshot(Map snapshot, String fileName) {
    // Restore arm for visual_rule backups (routed here by _rmRestoreFromBackup): the captured document
    // (vrbRuleJson, written by _rmBuildRuleSnapshot) is saved through the builder's own save, in place when
    // the rule still exists, else into a new rule.
    def savedId = (snapshot.appId ?: snapshot.ruleId) as Integer
    _requireUnprotectedAppMutation(savedId, "restore visual rule")
    def base = [type: "visual-rule", originalRuleId: savedId, backupFile: fileName]
    def fail = { error, note -> base + [success: false, error: error.toString(), note: note.toString()] }
    if (snapshot.vrbFormat == "classic") return fail("This backup holds a Visual Rule Builder 1.0 rule, which the hub no longer saves; nothing was written.", _vrbClassicText())
    String ruleJson = snapshot.vrbRuleJson?.toString()
    if (!ruleJson) {
        return fail(snapshot.vrbGraphEmpty == true ? "This Visual Rule had no stored document when the backup was taken, so there is nothing to restore." :
                "This Visual Rule snapshot carries no captured document.", "Recreate the rule with hub_set_visual_rule; see hub_get_tool_guide(section='visual_rule_reference').")
    }
    String name = snapshot.appLabel?.toString()?.trim() ?: "restored-visual-rule-${savedId}".toString()
    boolean paused = snapshot.vrbRulePaused == true
    Map out
    try {
        def existence = _vrbAppExistence(savedId)
        if (existence.state == "unknown") {
            return fail("Could not determine whether app ${savedId} still exists (${existence.error}); nothing was written.", "Retry once the hub answers; a restore never recreates on an unknown answer.")
        }
        // An id the hub gave to another kind of app since is left alone: the rule is recreated.
        boolean recreate = !existence.info?.type?.toString()?.startsWith("Visual Rule Builder")
        if (recreate) {
            out = _vrbCreate(name, ruleJson, paused)
            out.remove("created")
        } else {
            Map found = _vrbRead(savedId)
            out = found.result ?: (found.data.disabled ? _vrbDisabledRefusal(savedId) : _vrbSave(savedId, found.data, name, ruleJson, paused))
            out.remove("stored")
        }
        out = base + out + [recreated: recreate && out.success == true]
        if (out.success) {
            out.paused = paused
            String done = recreate ? "The Visual Rule was deleted; it was recreated as app ${out.ruleId} with its document." : "The Visual Rule's document was restored in place."
            // A new rule starts enabled, and the hub saves only an enabled one.
            if (snapshot.configJson?.app?.disabled == true) {
                Map off = toolSetAppDisabled([appId: out.ruleId, disabled: true])
                out.disabled = off.success == true
                if (off.success == true) done += " It is disabled again, as it was when backed up."
                else {
                    out.success = false
                    out.error = "The document was restored, but the rule was disabled when backed up and could not be disabled again (${off.error}), so it may run.".toString()
                    done = "Disable app ${out.ruleId} with hub_set_app_disabled."
                }
            }
            out.note = "${done}${out.note ? " ${out.note}" : ''}".toString()
        } else if (out.validationErrors) {
            out.note += " The backup's document is in vrbRuleJson in its backup file: correct it and send it with hub_set_visual_rule."
        }
    } catch (IllegalArgumentException refusal) {
        throw refusal
    } catch (Exception e) {
        out = fail("Visual Rule restore failed: ${e.message}", "Check hub_list_rules and hub_get_visual_rule(ruleId=${out?.ruleId ?: savedId}) before retrying, so a retry does not make a second copy.")
    }
    mcpLog(out.success ? "info" : "warn", "vrb", "Visual Rule restore of ${savedId} -> ${out.ruleId ?: 'none'} (recreated=${out.recreated == true}): ${out.success ? 'restored' : out.error}")
    return out
}

// The hub_get_tool_guide(section='visual_rule_reference') body. A method, not a field: the Groovy
// sandbox has no static field initializers.
private String _vrbGuideSection() {
    return '''## Visual Rules reference (`hub_get_visual_rule` / `hub_set_visual_rule`)

A Visual Rule is one rule made in the hub's Visual Rules Builder: triggers (any one fires it), a condition gate, then/else actions and a common tail. Each rule is ONE JSON document, the same one the builder edits. The tools pass that document through unchanged; the hub validates it and answers with its own errors.

- List: `hub_list_rules` returns Visual Rules beside Rule Machine rules (`kind: 'visualRule'`, `version` '2.0' or '1.0', `status`).
- Read: `hub_get_visual_rule(ruleId)` returns `name`, `version`, `paused`, `definition` (the hub's document), `activated` (the hub has a live runtime for it; a rule whose device was deleted later can stay activated and list `validationErrors`; a paused rule keeps it but starts no new runs; one already waiting may still finish), `validationErrors`, `validationIssues`, `referencedDeviceIds`, `revision` and `ruleAppCount` (`includeRuleApps: true` lists `ruleApps`, the apps a `runRule` action may target). A disabled rule also reads: it has `disabled: true` and no `activated`.
- Write: `hub_set_visual_rule` (below). Pause, resume and run: `hub_call_rule`. Delete: `hub_delete_native_app`, which saves a backup first.

### The document

```text
{"version": 1,
 "nodes": [{"id": "...", "kind": "trigger|merge|decision|action", "type": "...", "config": {...}}, ...],
 "edges": [{"from": "...", "to": "...", "port": "next|true|false"}, ...]}
```

- Structure nodes: exactly one `{kind: "merge", type: "triggerMerge"}` and one `{kind: "decision", type: "all"|"any"}`; at most one `{kind: "merge", type: "branchMerge"}` before a common tail. The builder's ids are `trigger-merge`, `decision`, `branch-merge`.
- Edges: every trigger -> triggerMerge (`next`); triggerMerge -> decision (`next`); decision -> first THEN action (`true`) and first ELSE action (`false`); each action -> the next (`next`); the last action of each branch may go to the branchMerge (`next`), which leads on (`next`) through the common actions. With a branchMerge, both branches must reach it: a branch without actions needs its own decision -> branchMerge edge (`true` for an empty THEN, `false` for an empty ELSE).
- Conditions are not nodes: they sit in the decision as `config.conditions: [{id, type, config}]` (no `kind`). `all` needs every condition, `any` at least one (and needs at least one condition); an empty list is unconditional.
- Every per-type field lives in `config`; device fields are lists of device ids (`hub_list_devices`) except `pushButton`'s `button`, which is one id, mode fields mode ids (`hub_list_modes`), times `HHmm` strings ("0730"). Names are never accepted in place of ids.
- Type names (the hub says a type is unsupported but not which ones exist):
  - Triggers: switch, motion, contact, presence, button, lock, garageDoor, temperature, humidity, illuminance, power, water, smoke, co, acceleration, shock, alarm, timeOfDay, sunriseSunset, systemMode.
  - Conditions: timeIsBetween, daysOfWeek, systemModeCondition, thermostatModeCondition; with the suffix `Condition` (switchCondition): motion, contact, presence, acceleration, water, smoke, co, temperature, humidity, illuminance, power, switch, lock, garageDoor.
  - Actions: turnOn, turnOff, toggle, setBrightness, setColorTemp, setColor, setLightEffect, lock, unlock, turnOnAlarm, turnOffAlarm, openValve, closeValve, openGarageDoor, closeGarageDoor, openWindowShade, closeWindowShade, setShadePosition, pushButton, sendNotification, speakNotification, controlPlayer, controlThermostat, setFanSpeed, setMode, setModeUnlessAway, exitAwayMode, runRule, wait, cancelWait, repeatAction, sample.
- Find a type's `config` fields by sending it: `validationErrors` names each missing or wrong field with the values it accepts. An unknown `config` key is stored and ignored, with no error. `hub_get_visual_rule` on a rule built in the hub's builder shows a working document to copy from.

Example: a switch turning on dims a light after sunset, otherwise turns it off.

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

### Version 1.0 rules

Not supported: the hub keeps 1.0 rules read-only. `hub_list_rules` lists them with `version` '1.0', `hub_get_rule` reports it as unreadable, and the other rule tools refuse one. Its owner opens the Visual Rules Builder app on the hub and uses its Migrate a 1.0 rule page, which makes a paused 2.0 copy and keeps the original.

### hub_set_visual_rule

- Create: omit `ruleId`, send `name` and `definition`. `paused: true` pauses the new rule before its document is saved, so it never runs first. A hub without the Visual Rules Builder app gets it added.
- Edit: `ruleId` plus `definition` (a whole replacement, never a patch) and/or `name` (a rename re-saves the stored document under the new name). The rule's pause state is kept. The hub does not save a disabled rule: enable it first with `hub_set_app_disabled`. An edit that sends `definition` returns the document it replaced as `previousDefinition`, when that could be read; one too large for the response is left out and `previousDefinitionOmitted` says so.
- The hub checks the document before anything is saved. A refused one returns `success: false` with the hub's `validationErrors` and `validationIssues` (`{nodeId, field, message}`): an edited rule keeps its name and document, and a new rule is deleted again (if that delete fails, the note names the rule to delete). A rename checks the stored document too, so a rule that uses a deleted device needs a corrected `definition` with the new name.
- `success: true` means the hub stored the document; `activated` says whether the hub made it live. `activationError`, `deviceTrackingError`, `revision` and `referencedDeviceIds` are passed through when the hub sends them. A rule stored but not activated is kept and returns `activated: false` with a note.
- `hub_restore_backup` checks the backup's document the same way, in place when the rule still exists, else as a new rule. It refuses to restore over a disabled rule: enable the rule first with `hub_set_app_disabled`. A delete's reply says in `backup.rollbackScope` when the hub already refuses the document, for example because a device it uses was deleted.
- Write master, `confirm=true` and a hub backup from the last 24 hours are required. Make tool calls one at a time.

'''
}

// Tool definitions for the Visual Rules tools; concatenated into getAllToolDefinitions() in the main app.
def _getAllToolDefinitions_partVisualRules() {
    return [
        [
            name: "hub_get_visual_rule",
            description: "Read one Visual Rules Builder 2.0 rule: its name, paused flag and definition, the hub's own document.[[FLAT_TRIM]] Also activated (the hub has a live runtime for it; a paused rule stays activated), validationErrors, validationIssues, referencedDeviceIds and revision; a disabled rule has disabled:true instead of activated. hub_list_rules lists Visual Rules (kind 'visualRule').[[/FLAT_TRIM]] Document format: hub_get_tool_guide(section='visual_rule_reference').",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    ruleId: [type: "integer", minimum: 1, description: "The Visual Rule's app id, from hub_list_rules (kind 'visualRule')."],
                    includeRuleApps: [type: "boolean", description: "List ruleApps, the apps a runRule action may target (default: only ruleAppCount)."]
                ],
                required: ["ruleId"]
            ]
        ],
        [
            name: "hub_set_visual_rule",
            description: "Create or replace a Visual Rules Builder 2.0 rule, or rename one, by sending the hub's own rule document. 1.0 rules are refused.[[FLAT_TRIM]] The hub checks the document before it is saved: on a refused one an edited rule stays as it was and a new rule is deleted again. Pause and resume with hub_call_rule; delete with hub_delete_native_app.[[/FLAT_TRIM]] Requires confirm=true and a hub backup from the last 24 hours. Format, examples and the save contract: hub_get_tool_guide(section='visual_rule_reference').",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    ruleId: [type: "integer", minimum: 1, description: "Visual Rule app id to edit. Omit to create."],
                    name: [type: "string", description: "Rule name. Required on create; renames on edit."],
                    definition: [type: "object", description: "The whole 2.0 rule document: {version, nodes, edges}. Replaces the rule's document; never a patch."],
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
        hub_get_visual_rule: [title: "Get Visual Rule", summary: "Read one Visual Rules Builder rule's document, paused flag and activation."],
        hub_set_visual_rule: [title: "Author Visual Rule", summary: "Create, replace or rename a Visual Rules Builder 2.0 rule from the hub's own rule document."]
    ]
}
