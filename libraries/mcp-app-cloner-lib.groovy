library(name: "McpAppClonerLib", namespace: "mcp", author: "kingpanther13", description: "Native-app cloner tool implementations (hub_clone_native_app/hub_export_native_app/hub_import_native_app) plus the backup-restore primitive built on them for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// The hub's own export and import calls answer only from an enabled child app, whichever app they are given.
private def _appDataHandle(Map live) {
    List ids = live.findAll { id, row -> row.parentId != null && row.disabled != true }.keySet().toList()
    // Built-in apps first: a user app may define methods of its own by these names.
    for (id in ids.sort { live.get(it).user == true }) {
        def handle = getChildAppsByParentId(live.get(id).parentId as Long)?.find { it.id?.toString() == id.toString() }
        if (handle != null) return handle
    }
    null
}

// Runs work with such a handle. A hub with no child app gets one of the given type for the length of the call. One that
// could not be removed stays in live, marked leftover, so it is never taken for a copy.
private def _appDataCall(Map live, Map kind, Closure work) {
    def handle = _appDataHandle(live)
    if (handle != null) return work.call(handle)
    Map parent
    // 0L: any of several parents of the type will do.
    try { parent = kind?.parentType ? _discoverParentAppId(kind.parentType.toString(), 0L) : null }
    catch (IllegalArgumentException refused) { mcpLog('warn', 'rm-native', "No temporary app was made: ${refused.message}") }
    if (parent?.refused) {
        String left = _naRemoveUnfinished(parent.id as Long)
        throw new IllegalStateException("the hub did not install ${kind.parentType}, which its export and import calls need here: ${parent.refused}${left ? " App ${parent.id} could not be removed: ${left}" : ''}".toString())
    }
    if (parent == null) throw new IllegalStateException('the hub has no enabled child app to run its own export and import calls from: enable or create one first')
    _requireUnprotectedAppMutation(parent.id, 'create a temporary child app under')
    Integer helper = null
    try {
        helper = _rmCreateChildApp(parent.id as Integer, 'hubitat', kind.type.toString())
        handle = getChildAppsByParentId(parent.id as Long)?.find { it.id?.toString() == helper.toString() }
        if (handle == null) throw new IllegalStateException('the hub did not return the app its import call runs from')
        return work.call(handle)
    } finally {
        String left = helper == null ? null : _naRemoveUnfinished(helper as Long)
        if (left) live.put(helper, [type: kind.type, parentId: parent.id as Integer, leftover: true])
    }
}

private void _appDataNoteLeftovers(Map result, Map live) {
    List left = live.findAll { id, row -> row.leftover }.keySet().toList()
    if (!left) return
    result.temporaryApps = left
    result.note = ([result.note] + _appDataLeftNotes(left)).findAll { it }.join(' ')
}

private List _appDataLeftNotes(List ids) {
    ids.collect { "Temporary app ${it}, made to run the hub's own call, could not be removed: delete it with hub_delete_native_app(appId=${it}, force=true).".toString() }
}

// The app with every app below it, each parent before its children.
private List _appFamily(Map live, Integer appId) {
    List family = [appId]
    live.each { id, row -> if (family.contains(row.parentId)) family << id }
    family
}

private Map _appClonerLiveApps() {
    Map live = _collectLiveApps()
    if (live == null) throw new IllegalStateException("the hub's list of installed apps could not be read")
    live
}

private void _appClonerMissing(Integer appId) {
    throw new IllegalArgumentException("${_appMissingText(appId)} List the installed apps with hub_list_apps(scope='instances').".toString())
}

// The hub's own export of an app and its child apps, as JSON text. Throws when the hub gives none.
private String _appDataExport(Integer appId, Map live) {
    Map row = live.get(appId)
    String json = _appDataCall(live, [type: row?.type, parentType: live.get(row?.parentId)?.type]) { handle -> handle.exportAppData(_appFamily(live, appId).collect { it as Long }) }?.toString()
    def parsed = json ? new groovy.json.JsonSlurper().parseText(json) : null
    if (!(parsed instanceof Map && parsed.appReplacements instanceof Map && parsed.appReplacements.get(appId.toString()))) {
        throw new IllegalStateException("Hubitat exports nothing for app ${appId}".toString())
    }
    json
}

// A failure before the hub was asked for the copy: nothing was created, so there is no 'partial'.
private Map _appClonerRefused(String op, Exception failed) {
    if (failed instanceof IllegalArgumentException) throw failed
    mcpLogError("rm-native", "hub_${op}_native_app failed before creating anything", failed)
    [success: false, error: "The ${op} did not start: ${failed.message ?: failed}".toString(),
     note: "No copy was created. If the error is a failed or timed-out hub read, check the hub with hub_get_info and retry."]
}

// An app whose parent is itself a child app (a Button Rule) would come back under a new controller that belongs to nothing.
private void _appClonerRefuseNested(parentType, String advice) {
    throw new IllegalArgumentException("Hubitat cannot copy this app alone, because it belongs to a '${parentType}' app: ${advice}".toString())
}

private Map _appClonerCopy(String op, Map args) {
    Map live = [:]
    Map result = _appClonerMakeCopy(op, args, live)
    _appDataNoteLeftovers(result, live)
    result
}

// Checks a clone or import request and has the hub create the copy. Returns the result, with the copy and its
// descendants under family: the caller takes that key off and disables them when stageDisabled was asked for. live is filled with the apps from before.
private Map _appClonerMakeCopy(String op, Map args, Map live) {
    return { wrapped ->
        requireDestructiveConfirm(args?.confirm)
        boolean importing = op == "import"
        if (!importing && args?.appId == null) throw new IllegalArgumentException("appId is required")
        Map file = importing ? _appClonerReadUpload(args) : null
        Integer sourceId = importing ? file.id as Integer : normalizeRuleId(args.appId)
        _booleanArg("stageDisabled", args?.stageDisabled)
        String newName = args?.newName?.toString()?.trim()
        // Stored as the hub's own editor stores a name, which drops markup.
        String kept = newName ? _nfValue([name: 'newName', type: 'text', supported: true, multiple: false], newName) : newName
        if (newName && kept != newName.replace('<', '&lt;')) throw new IllegalArgumentException("newName cannot hold HTML markup: the hub drops it, which would leave '${kept.replace('&lt;', '<')}'. Nothing was created.".toString())
        Map data
        Map row
        List differ
        def parentAppId
        try {
            live.putAll(_appClonerLiveApps())
            if (!importing && !live.containsKey(sourceId)) _appClonerMissing(sourceId)
            if (!importing) {
                Map above = live.get(live.get(sourceId).parentId)
                if (above?.parentId != null) _appClonerRefuseNested(above.type, "clone app ${live.get(sourceId).parentId} instead. Nothing was created.")
            }
            data = importing ? file.data : new groovy.json.JsonSlurper().parseText(_appDataExport(sourceId, live)) as Map
            row = data.appReplacements.get(sourceId.toString()) as Map
            // The hub adds the copy to the installed top-level app of the parent's type, and adds that parent when there is none.
            List tops = live.findAll { id, app -> app.parentId == null }*.key
            List parents = row.parentAppTypeName == null ? [] : tops.findAll { live.get(it).type == row.parentAppTypeName && (row.parentAppTypeNamespace == null ||
                getAppByAppId(it as Long)?.appType?.namespace?.toString() in [null, row.parentAppTypeNamespace.toString()]) }
            if (row.parentAppTypeName != null) parentAppId = parents ? parents[0] : null
            else if (row.singleInstance == true && tops.any { live.get(it).type == row.appTypeName }) {
                throw new IllegalArgumentException("The hub holds only one '${row.appTypeName}' app and has it already. ${importing ? 'Export and import' : 'Clone'} its child apps instead. Nothing was created.".toString())
            }
            // Only an app of its own can hold the copy, so a built-in parent the hub does not list as one is itself a child.
            if (importing && parentAppId == null && row.parentAppTypeNamespace == 'hubitat' && !_parentAppCatalog().types.any { it.name == row.parentAppTypeName }) {
                _appClonerRefuseNested(row.parentAppTypeName, 'export that app and import its file instead. Nothing was created.')
            }
            // Which of several parents the hub takes is not known, so each must allow it.
            parents.each { _requireUnprotectedAppMutation(it, "clone or import a child app under") }
            differ = _appClonerKeepDevices(data)
        } catch (Exception failed) { return _appClonerRefused(op, failed) }
        List stored = (data.appData?.get(sourceId.toString())?.appSettings ?: []).findAll { it instanceof Map }
        String label = _rmLabelName(row.appLabel, stored.collectEntries { [it.name, it.value] }, [appState: data.appData?.get(sourceId.toString())?.state])
        // A Basic Rule or Simple Automation Rule takes appName from this label, so a status in it such as Paused would become
        // part of the name. Other apps keep the label: some never write it anew.
        data.appReplacements.each { id, app ->
            def name = data.appData?.get(id)?.state?.appName
            if (app instanceof Map && name != null && _rmLabelCarriesName(app.appLabel, name.toString())) app.appLabel = name.toString()
        }
        if (newName) {
            // Rule Machine takes its label from origLabel, a Group or Scene from name; another app's name may be an input of its own.
            stored.each { if (it.name == 'origLabel' || it.name == 'name' && it.value?.toString() in [row.appLabel?.toString(), label]) it.value = kept }
            row.appLabel = kept
        }
        String broken = null
        Map answer = null
        def caller = null
        String asked = new Date().format('yyyy-MM-dd HH:mm:ss.SSS', _hubTimeZone())
        try {
            def said = _appDataCall(live, [type: row.appTypeName, parentType: row.parentAppTypeName]) { handle ->
                caller = handle.id
                handle.importAppData(groovy.json.JsonOutput.toJson(data))
            }
            if (said) answer = _appClonerAnswer(said.toString(), row.parentAppTypeName != null)
        } catch (Exception failed) {
            broken = failed.message ?: failed.toString()
            mcpLogError("rm-native", "hub_${op}_native_app: the hub's import call failed", failed)
        }
        Map after = null, made = [:]
        if (answer == null) {
            // The answer was lost, or the hub refused: only the app list shows whether it made the app.
            after = _collectLiveApps()
            made = after?.findAll { id, app -> !live.containsKey(id) } ?: [:]
            List found = made.findAll { id, app -> app.type == row.appTypeName && made.get(app.parentId)?.type != row.appTypeName }*.key
            if (found.size() == 1) answer = [app: found[0], parent: made.get(found[0]).parentId, family: _appFamily(made, found[0])]
            else if (after != null && !made && !broken) broken = _appClonerLogged(caller, asked)
        }
        Integer newAppId = answer?.app
        Map result = [success: newAppId != null && !broken, newAppId: newAppId]
        if (importing) result.putAll([originalSourceId: sourceId, originalLabel: label, contentLength: file.length])
        else result.sourceAppId = sourceId
        if (newAppId == null) {
            boolean nothing = after != null && !made
            if (!nothing) result.partial = true
            if (after == null) result.outcomeUnknown = true
            result.error = (nothing ? "The hub created no app from this ${importing ? 'file' : 'export'}${broken ? ": ${broken}" : " (type '${row.appTypeName}') and logged no reason"}" :
                (broken ? "The hub did not confirm the ${op} (${broken}), and" : "The ${op} ran, but") +
                (after == null ? " the hub's app list could not be read to find the new app." : " the new app could not be identified.")).toString()
            result.note = (nothing ? "Nothing was created." : (made ? "Apps created since it started: ${made.keySet().join(', ')}. " : "") +
                "Check hub_list_apps(scope='instances') before retrying: a second try may create a duplicate.").toString()
            if (args.stageDisabled == true && !nothing) _appClonerStagingDiscoveryMiss(result, op)
            return result
        }
        result.family = answer.family
        List below = answer.family.findAll { it != newAppId }
        if (below) result.childAppIds = below
        if (differ) result.devicesDiffer = differ
        def newParent = answer.parent != null && !live.containsKey(answer.parent) ? answer.parent : null
        if (newParent != null) result.newParentAppId = newParent
        String shown = newName ? getAppByAppId(newAppId as Long)?.label : null
        boolean unnamed = newName && !_rmLabelCarriesName(shown, kept)
        if (unnamed) shown = stripAppConfigHtml(shown)
        if (broken || unnamed) result.partial = true
        if (broken) result.error = "App ${newAppId} was created, but the hub did not confirm the ${op} finished: ${broken}".toString()
        result.note = ((importing ? "Imported '${label ?: 'app'}' as new app ${newAppId}" : "Cloned app ${sourceId} as new app ${newAppId}") +
            (newName && !unnamed ? " (renamed to '${newName}')" : "") + (unnamed ? ". The hub named it '${shown}', not '${newName}': an unfinished app takes its name when its page is finished" : "") +
            (newParent != null ? " under app ${newParent}, which the hub created for it" : "") +
            (broken ? ". Check the new app before using it, and delete it before trying again." :
                ". Edit it with hub_set_rule (Rule Machine), hub_set_visual_rule (Visual Rule) or hub_set_native_app (another app)." + (importing ? "" : " A copy of a stopped rule runs: stop it with hub_call_rule(action='stop').")) +
            (differ ? " The app uses the devices with the ids in the file, and devicesDiffer lists those with another name here: if the file came from another hub, they are other devices, so correct the app before it runs." : "")).toString()
        // A restore settles its copy itself, from what its backup recorded.
        if (!args.__restoring) result.note = "${result.note}${_appClonerSettle(result, data, sourceId, importing ? null : live, args)}".toString()
        return result
    }.call(null)
}

// Does for a copy what the hub's import leaves out: points actions that name an app of the source at that app's copy, and
// disables the copies of disabled apps. live is null for a file, which does not say what was disabled. Returns the note on it.
private String _appClonerSettle(Map result, Map data, Integer sourceId, Map live, Map args) {
    return { wrapped ->
        Integer newId = result.newAppId as Integer
        boolean staged = args.stageDisabled == true
        List notes = []
        List left = []
        def fail = { String text ->
            result.success = false
            result.error = "${result.error ? result.error.toString().replaceFirst(/\.?$/, '. ') : ''}${text} The copy was made: do not repeat this call.".toString()
        }
        List off = live == null ? [] : _appFamily(live, sourceId).findAll { live.get(it)?.disabled == true }.collect { it.toString() }
        Map models = data.appData instanceof Map ? data.appData : [:]
        Map own = _rmRepointOwnId(newId, [(sourceId.toString()): newId], (models.get(sourceId.toString())?.appSettings ?: []) as List)
        Map kids = _rmImportedChildren([appReplacements: data.appReplacements, appData: models], sourceId, newId, result.family as List, off)
        String mine = own.settings ? "${newId} (${own.settings.join(', ')}${own.error ? ': ' + own.error : ''})".toString() : null
        String moved = [own.error ? null : mine, kids.renamed].findAll { it }.join(', ')
        String stale = [own.error ? mine : null, kids.stale ? "${kids.unknown == null ? '' : 'the copies of '}${kids.stale}" : null].findAll { it }.join(', ')
        if (moved) notes << "Actions that named an app of the source now name its copy, in app(s) ${moved}."
        if (stale) notes << "Actions that name an app of the source may still name it instead of its copy, in app(s) ${stale}: pick the new one there with hub_set_rule."
        List disable = kids.disabled + (sourceId.toString() in off ? [newId] : [])
        if (disable && staged) notes << "App(s) ${disable.join(', ')} are copies of disabled apps: leave those disabled when you enable the others."
        else if (disable) {
            Map done = _appClonerDisableTargets(disable.collect { it as Integer }, args.__reqT0 as Long, [], [])
            if (done.staged) notes << "App(s) ${done.staged.join(', ')} are copies of disabled apps, so they were disabled right after the copy was made."
            left = (done.failures*.appId + done.remaining).collect { it.toString() }
            List why = done.failures*.error + (done.remaining ? ["the time for this call ran out before app(s) ${done.remaining.join(', ')}"] : [])
            if (left) {
                result.partial = true
                fail("App(s) ${left.join(', ')} are copies of disabled apps and could not be disabled, so they may be running (${why.join('; ')}). Disable them with hub_set_app_disabled(disabled=true).".toString())
            }
        }
        if (kids.unknown != null) notes << "The new child apps could not be told apart${kids.why}${kids.unknown ? ", and these were disabled or stopped in the source: ${kids.unknown}. Their copies are ${staged ? 'disabled like the rest' : 'enabled'}: set each one yourself" : ''}."
        if (kids.unknown && !staged && off - sourceId.toString()) {
            fail("The copy of a disabled child app is enabled and may be running, because the new child apps could not be told apart: see note.")
        }
        List running = (staged ? [] : kids.stopped) + kids.both.findAll { it.toString() in left }
        [[running, 'are running now'], [kids.stopped + kids.both - running, 'run once enabled']].each { ids, how ->
            if (ids) notes << "Child rule(s) ${ids.join(', ')} are copies of stopped rules, and ${how}: stop them with hub_call_rule(action='stop')."
        }
        if (live == null) notes << "The file does not say which apps were disabled${staged ? '' : ', so every new app is enabled'}."
        if (stale || kids.unknown != null) result.partial = true
        notes.collect { ' ' + it }.join('')
    }.call(null)
}

// The hub's answer to an import, as {app, parent, family}. newAppMap holds the copy under its parent, or at the top when it has none
// (its child apps are below it then), and newAppList holds every app of the copy, and that parent, which the hub may have had already.
private Map _appClonerAnswer(String json, boolean hasParent) {
    Map said = new groovy.json.JsonSlurper().parseText(json) as Map
    def top = said.newAppMap?.keySet()?.find { true }
    if (top == null) return null
    def app = top
    if (hasParent) {
        def below = said.newAppMap.get(top).childIds
        app = below instanceof Map ? below.keySet().find { true } : null
        if (app == null) return null
    }
    Integer above = hasParent ? top as Integer : null
    app = app as Integer
    [app: app, parent: above, family: [app] + said.newAppList.collect { it as Integer }.findAll { it != app && it != above }]
}

// The error the hub logged for the app its import call ran from: the call itself answers nothing when the hub refuses a file.
private String _appClonerLogged(caller, String since) {
    if (caller == null) return null
    try {
        List rows = new groovy.json.JsonSlurper().parseText(hubInternalGet('/logs/past/json', [type: 'app', id: caller], 30)) as List
        Map last = rows.collect { _parseHubLogLine(it?.toString()) }.findAll { it?.hubLocalTime && it.level.equalsIgnoreCase('error') && it.time >= since }.max { it.time }
        return last?.message?.split('\\|', 4)?.last()
    } catch (Exception unread) { mcpLog('warn', 'rm-native', "The hub's log of app ${caller} could not be read: ${unread.message}"); return "the reason could not be read from the hub's log" }
    null
}

// Tells the hub to keep every device the export names. Without that it creates a new virtual device for each, and it
// has no answer for one that is not here. Returns the devices this hub knows by another name than the export does.
private List _appClonerKeepDevices(Map data) {
    Map devices = data.deviceReplacements instanceof Map ? data.deviceReplacements : [:]
    Map cache = [:]
    Map names = [:]
    List missing = devices.keySet().findAll { _rmDeviceGone(it.toString(), cache, names) }.toList()
    if (missing) throw new IllegalArgumentException("The app uses device(s) this hub does not have: ${missing.collect { "${it}${devices.get(it)?.deviceLabel ? " (${devices.get(it).deviceLabel})" : ''}" }.join(', ')}. Nothing was created.".toString())
    devices.each { id, device -> if (device instanceof Map && id.toString().isInteger()) device.useThisDeviceId = id.toString().toInteger() }
    devices.collect { id, device -> [id: id, inFile: device instanceof Map ? (device.deviceLabel ?: device.deviceName) : null, here: names.get(id.toString())] }
        .findAll { it.inFile && it.here && it.inFile.toString() != it.here.toString() }
}

// The export of an import request, parsed, with the id of the app it was exported from.
private Map _appClonerReadUpload(Map args) {
    String json = args?.jsonContent?.toString()
    if (json && args?.fromFile) throw new IllegalArgumentException("Pass jsonContent or fromFile, not both. Nothing was created.")
    if (!json && args?.fromFile) {
        try { json = new String(downloadHubFile(args.fromFile.toString()), "UTF-8") }
        catch (Exception e) { throw new IllegalArgumentException("Cannot read fromFile '${args.fromFile}': ${e.message == args.fromFile.toString() ? 'File Manager has no file of that name (hub_list_files lists them)' : e.message}") }
    }
    if (!json) throw new IllegalArgumentException("jsonContent or fromFile is required")
    String from = args?.jsonContent ? 'jsonContent' : 'fromFile'
    if (_isRedactionMarker(json)) throw new IllegalArgumentException("${from} contains a redaction marker in place of a hidden value, so the import would lose it. Export again with saveAs, and import that file with fromFile.")
    def parsed
    try { parsed = new groovy.json.JsonSlurper().parseText(_appClonerPlainJson(json)) }
    catch (Exception e) { throw new IllegalArgumentException("${from} is not valid JSON as the hub writes an export, where each backslash of a value is written as four: ${e.message}") }
    def replacements = (parsed instanceof Map) ? parsed.appReplacements : null
    if (!(replacements instanceof Map) || replacements.isEmpty()) {
        throw new IllegalArgumentException("${from} does not contain an appReplacements map — not a Hubitat app export")
    }
    // An export lists the child apps beside the app itself, whose parent is not in the file. The hub would create every such app, and the checks cover one.
    // The hub finds a parent only by its id as text, so a row that gives it as a number is a separate app too.
    List tops = replacements.findAll { id, row -> !(row?.parentAppInstalledAppId instanceof String && replacements.containsKey(row.parentAppInstalledAppId)) }*.key
    if (tops.size() > 1) throw new IllegalArgumentException("${from} holds ${tops.size()} separate apps (${tops.join(', ')}), and one import takes one app with its child apps. Export and import each app by itself. Nothing was created.".toString())
    String sourceId = (tops ? tops[0] : '').toString()
    if (!sourceId.isInteger()) throw new IllegalArgumentException("Could not find the exported app's id in appReplacements")
    return [data: parsed, id: sourceId as Integer, length: json.length()]
}

private Map _appClonerRun(String op, Map args) {
    Map result = _appClonerCopy(op, args)
    List family = result.remove('family') as List
    if (args.stageDisabled == true && family) _appClonerFinishStaging(result, result.newAppId as Integer, _appClonerDisableTargets(family, args.__reqT0 as Long, [], []))
    result
}

def toolCloneNativeApp(args) { _appClonerRun("clone", args as Map) }

def toolImportNativeApp(args) { _appClonerRun("import", args as Map) }

def toolExportNativeApp(args) {
    if (args?.appId == null) throw new IllegalArgumentException("appId is required")
    Integer appId = normalizeRuleId(args.appId)
    String saveAs = args?.saveAs?.toString()?.trim()
    // The hub drops a file with a name it does not accept, without an error.
    if (saveAs) _filesRequireRootName(saveAs, "hub_export_native_app")
    String json
    Map source
    Map live = [:]
    try {
        live.putAll(_appClonerLiveApps())
        source = live.get(appId)
        if (source == null) _appClonerMissing(appId)
        Map above = live.get(source.parentId)
        if (above?.parentId != null) _appClonerRefuseNested(above.type, "export app ${source.parentId} instead.")
        json = _appClonerExportJson(appId, live)
    } catch (IllegalArgumentException refused) { throw refused }
    catch (Exception failed) {
        mcpLogError("rm-native", "hub_export_native_app failed for app ${appId}", failed)
        Map refusal = [success: false, sourceAppId: appId, error: "The export failed: ${failed.message ?: failed}".toString(),
                note: "The app was not changed. If the error is a failed or timed-out hub read, check the hub with hub_get_info and retry."]
        _appDataNoteLeftovers(refusal, live)
        return refusal
    }
    Map result = [success: true, sourceAppId: appId, sourceLabel: source.name?.toString() ?: "app-${appId}".toString(),
                  contentLength: json.length(), jsonContent: json, note: "Pass jsonContent to hub_import_native_app to create the app again.".toString()]
    // The response hides access tokens after this returns, and an import refuses the marker.
    boolean masked = _redactsAccessTokens() && _isRedactionMarker(_redactAccessTokens(json))
    if (masked)
        result.note = "jsonContent has an access token hidden, so it cannot be imported. ${saveAs ? 'Pass the saved file to hub_import_native_app as fromFile' : 'Export again with saveAs, then import that file with fromFile'}.".toString()
    if (!saveAs && !_responseFitsSizeLimits(result, 0))
        result.note = "The export is too large to return here. Export again with saveAs, then import that file with fromFile.".toString()
    if (saveAs) {
        try {
            uploadHubFile(saveAs, json.getBytes("UTF-8"))
            result.savedAs = saveAs
            String hubIp = location?.hub?.localIP?.toString()
            if (hubIp) result.savedUrl = "http://${hubIp}/local/${saveAs}".toString()
            // The size guard would drop savedAs along with the text.
            if (!_responseFitsSizeLimits(result, 0)) {
                result.remove('jsonContent')
                result.note = "The export is too large to return here, so it is only in '${saveAs}'. Pass that name as fromFile to hub_import_native_app to create the app again.".toString()
            }
        } catch (Exception fileErr) {
            mcpLogError("rm-native", "hub_export_native_app: saving '${saveAs}' failed", fileErr)
            boolean fits = _responseFitsSizeLimits(result, 0)
            if (!fits) {
                result.remove('jsonContent')
                result.note = "Free space with hub_list_files and hub_delete_file, then export again with saveAs.".toString()
            } else if (masked) {
                result.note = "No file was saved, and jsonContent has an access token hidden, so it cannot be imported. Export again with saveAs, and import that file with fromFile once savedAs names it.".toString()
            }
            result.putAll([success: false, partial: fits, error: ((fits ? "The export is in jsonContent, but it" : "The export is too large to return here, and it") + " could not be saved as '${saveAs}': ${fileErr.message}").toString()])
        }
    }
    _appDataNoteLeftovers(result, live)
    return result
}

// An export file holds every backslash of the hub's JSON twice, as a file from the hub's own Export page does.
// Only an escaped quote (4n+2 backslashes) must lose one for the file to parse; 4n end a value.
private String _appClonerQuotes(String json) { json.replaceAll(/(?<!\\)((?:\\{4})*+)\\\\"/, '$1\\\\"') }

// An export file as the plain JSON the hub reads.
private String _appClonerPlainJson(String json) { json.replace('\\\\', '\\') }

// An app's export in the form of an export file. Throws when the hub gives none.
String _appClonerExportJson(Integer appId, Map live) { _appClonerQuotes(_appDataExport(appId, live).replace('\\', '\\\\')) }

private Map _appClonerDisableTargets(List targets, Long reqT0, List staged, List failures) {
    // Each disable includes read-back. Retain unattempted IDs when the budget
    // expires so the result/checkpoint keeps the committed app and a safe remedy.
    List stageRemaining = []
    for (int i = 0; i < targets.size(); i++) {
        if (i > 0 && _timeBudgetExceeded(reqT0)) {
            stageRemaining = targets.subList(i, targets.size()).collect { it }
            break
        }
        def tid = targets[i]
        def dres
        try { dres = toolSetAppDisabled([appId: tid, disabled: true]) }
        catch (Exception dErr) { dres = [success: false, error: dErr.message ?: dErr.toString()] }
        if (dres?.success == true) staged << tid
        else failures << [appId: tid, kind: "disable", error: dres?.error ?: "disable read-back mismatch"]
    }
    return [staged: staged.unique(), failures: failures, remaining: stageRemaining]
}

private void _appClonerFinishStaging(Map result, Integer newAppId, Map outcome) {
    // Staging is the requested safety property, but creation already committed.
    // Report partial failure with a disable remedy; retrying creation makes duplicates.
    List staged = outcome.staged
    List failures = outcome.failures
    List stageRemaining = outcome.remaining
    // Set when the hub did not confirm the create.
    String unconfirmed = result.error
    result.stagedDisabled = staged
    if (failures || stageRemaining) {
        if (failures) result.stageFailures = failures
        if (stageRemaining) result.stageRemaining = stageRemaining
        result.partial = true
        result.success = false
        def newAppItselfFailed = failures.any { it.kind == "disable" && it.appId == newAppId }
        def remainderText = stageRemaining ? "Response budget ran out before ${stageRemaining.size()} app(s) were disabled (${stageRemaining.join(', ')}). " : ""
        result.error = "${unconfirmed ? unconfirmed + '. ' : ''}stageDisabled did NOT fully land: ${failures.size()} failure(s)${stageRemaining ? " + ${stageRemaining.size()} not yet attempted" : ""} -- see stageFailures/stageRemaining. ${newAppItselfFailed ? "The NEW APP ITSELF (${newAppId}) is still ENABLED and live. " : ""}${remainderText}The clone/import DID commit (newAppId=${newAppId}) -- do NOT re-issue this call (that would create a duplicate app); disable the listed apps via hub_set_app_disabled(appId=<id>, disabled=true) instead."
        result.note = "${result.note} STAGING ${stageRemaining ? 'INCOMPLETE' : 'FAILED'} -- see error/stageFailures."
    } else {
        result.note = "${result.note} Staged inactive: ${staged.size()} app(s) disabled (the new app${staged.size() > 1 ? ' + descendants' : ''}); re-enable with hub_set_app_disabled(disabled=false)."
    }
    if (unconfirmed) result.note = "${result.note} The hub may still have been adding child apps: look for more under app ${newAppId} with hub_list_apps(scope='instances') and disable those too.".toString()
}

private void _appClonerStagingDiscoveryMiss(Map result, String operationLabel) {
    result.stagedDisabled = []
    result.success = false
    result.error = "${result.error ?: ''} stageDisabled was requested but could NOT run: no newAppId was discovered. If the ${operationLabel} did land, it is ENABLED and live -- find it via hub_list_apps (scope='instances') and disable it with hub_set_app_disabled. Do NOT re-issue creation: it may already have committed.".toString().trim()
}

private Map _appClonerCappedStaging(Map cp) {
    // The latest returned checkpoint includes the final slice's disables. The
    // generic MRTR aggregate has no cloner ledger, and terminal storage drops cp.
    Map result = (cp.baseResult instanceof Map) ? ([:] + cp.baseResult) : [:]
    _appClonerFinishStaging(result, cp.newAppId as Integer, [
        staged: (cp.stagedDisabled ?: []) as List,
        failures: (cp.stageFailures ?: []) as List,
        remaining: (cp.stageTargets ?: []) as List
    ])
    return result
}

// A clone or import refused or failed while its copy was being disabled: names the copy and what is still enabled.
private void _appClonerAttachStaging(Map failure, Map cp) {
    Map made = (cp.baseResult instanceof Map) ? cp.baseResult as Map : [:]
    List left = (cp.stageTargets ?: []) as List
    def why = failure.error
    failure.putAll(made + [success: false, partial: true, error: why, stagedDisabled: cp.stagedDisabled ?: []])
    if (why == null) failure.remove('error')
    if (cp.stageFailures) failure.stageFailures = cp.stageFailures
    failure.stageRemaining = left
    failure.note = ("The copy was created as app ${cp.newAppId}: do not repeat the call, which would create another. " +
        "Not confirmed disabled, so possibly running: ${(left + (cp.stageFailures ?: [])*.appId).unique().join(', ')}. Disable each with hub_set_app_disabled(appId=<id>, disabled=true)." +
        [made.error, made.note].findAll().collect { ' ' + it }.join('')).toString()
}

private Map _rmReadBackupSnapshot(Map entry) {
    def fileName = entry.fileName
    def jsonBytes
    try {
        jsonBytes = downloadHubFile(fileName)
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot read RM backup file '${fileName}': ${e.message}")
    }
    def snapshot
    try {
        snapshot = new groovy.json.JsonSlurper().parseText(new String(jsonBytes, "UTF-8"))
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot parse RM backup file '${fileName}': ${e.message}")
    }
    if (snapshot?.schemaVersion != 1) {
        throw new IllegalArgumentException("Unsupported RM backup schemaVersion: ${snapshot?.schemaVersion} (expected 1)")
    }

    return snapshot as Map
}

// The hub's own export of an app, kept in its backup so a restore can bring back the app
// state exactly. A settings replay cannot rebuild missing triggers or actions.
Map _rmNativeExportForBackup(Integer appId) {
    Map live = [:]
    Map result = [:]
    try {
        live.putAll(_appClonerLiveApps())
        Map above = live.get(live.get(appId)?.parentId)
        if (above?.parentId != null) throw new IllegalStateException("Hubitat does not export it alone, because it belongs to a '${above.type}' app".toString())
        result.json = _appClonerExportJson(appId, live)
        // The export does not say which apps are disabled.
        result.disabledChildren = _appFamily(live, appId).findAll { it.toString() != appId.toString() && live.get(it)?.disabled == true }.collect { it.toString() }
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "Backup for app ${appId}: the hub's export failed (${e.message}); this backup restores by settings replay")
        result.error = e.message ?: e.toString()
    }
    _appDataNoteLeftovers(result, live)
    result
}

// The copy an earlier native restore of this backup produced, when it still exists: returned rather
// than importing or recreating again. Null when there is none.
Map _rmPriorNativeCopy(Map entry, Integer savedId, boolean exists, String fileName, boolean rule = true) {
    def recorded = entry?.restoredAppId
    Integer priorCopy = recorded?.toString()?.isInteger() ? (recorded.toString() as Integer) : null
    if (priorCopy == null || priorCopy == savedId) return null
    // The hub answers {} for an id that no longer exists, and for an app that keeps no state.
    def copyState = _rmReadRuleState(priorCopy)
    if (!copyState && (rule || getAppByAppId(priorCopy as Long) == null)) return null
    String noun = rule ? 'rule' : 'app'
    boolean keepStopped = entry?.restoredKeepStopped == true
    boolean keepDisabled = entry?.restoredKeepDisabled == true
    String stopLater = keepStopped ? " The backed-up rule was stopped: once app ${priorCopy} is enabled, stop it with hub_call_rule(action='stop')." : ""
    def out = [type: "rm-rule", ruleId: priorCopy, originalRuleId: savedId, backupFile: fileName, alreadyRestored: true]
    if (exists) {
        out.success = false
        out.partial = true
        out.error = "This backup was already imported as app ${priorCopy}, and ${noun} ${savedId} still exists.".toString()
        out.note = "Nothing was created. Keep one of the two: delete ${noun} ${savedId} and enable app ${priorCopy} (hub_set_app_disabled(disabled=false)), or delete app ${priorCopy}, then retry the restore.${stopLater}".toString()
    } else if (keepStopped && _rmIsAppDisabled(priorCopy) != true && !_rmIsStopped(priorCopy)) {
        // The earlier run did not stop the copy, it was started or enabled since, or its state cannot be read.
        out.success = false
        out.partial = true
        out.error = "This backup was already restored as app ${priorCopy}. The rule was stopped when it was backed up, but app ${priorCopy} is not confirmed stopped.".toString()
        out.note = "Nothing was created. If app ${priorCopy} should not run, stop it with hub_call_rule(action='stop').".toString()
    } else if (_rmIsAppDisabled(priorCopy) != keepDisabled) {
        // The earlier run stopped before it enabled or disabled the copy, it was changed since, or its state could not be read.
        out.success = false
        out.partial = true
        out.error = "This backup was already restored as app ${priorCopy}, but that app is not confirmed ${keepDisabled ? "disabled, as the ${noun} was when it was backed up" : 'enabled'}.".toString()
        out.note = "Nothing was created. Check app ${priorCopy} with hub_list_apps(scope='instances') and set it with hub_set_app_disabled(disabled=${keepDisabled}).${stopLater}".toString()
    } else {
        out.success = true
        out.note = "This backup was already restored as app ${priorCopy}; nothing was created. To restore it again, delete app ${priorCopy} first.${_rmIsAppDisabled(priorCopy) == true ? stopLater : ''}".toString()
    }
    // The first restore did not finish its child apps, and they can have been set right since.
    if (!exists && entry?.restoredChildrenLeft) {
        out.partial = true
        out.note = "${out.note} That restore left this to do, if it is not done yet:${entry.restoredChildrenLeft}".toString()
    }
    // With the old rule still there the copy may go, so what it lacks is not listed.
    if (exists || !rule) return out
    // The copy can have been repaired since, so its own state is judged, not the backup's.
    try {
        _rmUnfinishedNoted(out,_rmUnfinishedModel([state: copyState, appSettings: _rmNativeCurrentSettings(priorCopy.toLong())], false))
        String blockHint = copyState instanceof Map ? _nmBlockHint(copyState) : null
        if (blockHint) out.note = "${out.note} ${blockHint}".toString()
    }
    catch (Exception unread) {
        mcpLog("warn", "rm-native", "App ${priorCopy}: whether the restored rule is finished could not be read (${unread.message})")
        out.note = "${out.note} Whether it is finished could not be read (${unread.message}): check its health with hub_get_rule.".toString()
    }
    return out
}

// False when the rule runs or its state cannot be read.
private boolean _rmIsStopped(Integer ruleId) {
    try { return _rmRuntimeFlag(ruleId, "stopped") } catch (Exception unreadable) {
        mcpLog("warn", "rm-native", "Rule ${ruleId}: its stopped state could not be read (${unreadable.message})")
        return false
    }
}

// Restore through the hub's own import: a copy with its settings and app state as a NEW
// app, then the old app is deleted. Returns [fallback: reason] for the settings replay when the
// export cannot be used: unparseable, or a device that no longer exists (the import refuses it). A deleted app that is
// not a rule (rule false) also falls back when this server refuses the import or the copy did not match and was deleted. Throws
// IllegalArgumentException, before a copy is created, when the rule is still there and the backup holds an unfinished expression,
// or when the old app cannot be deleted because of app protection.
// leftNotes gets a note for each temporary app the hub would not remove, from the import and from the backup each delete makes.
private Map _rmRestoreViaNativeImport(Map snapshot, Integer savedId, boolean exists, String fileName, String backupKey = null, List leftNotes = [], boolean rule = true) {
    String noun = rule ? 'rule' : 'app'
    def parsed
    String held = snapshot.nativeExport.toString()
    // An edit backup holds the rule's plain JSON, any other backup an export file's.
    boolean plain = snapshot.captureFormat == 'native-rule-edit-v1'
    try { parsed = new groovy.json.JsonSlurper().parseText(plain ? held : _appClonerPlainJson(held)) } catch (Exception e) {
        mcpLog("warn", "rm-native", "Restore of app ${savedId}: the export in the backup does not parse (${e.message}); restoring by settings replay")
        return [fallback: "the export in the backup could not be parsed: ${e.message}".toString()]
    }
    // A rule that is still there is not replaced by one with an unfinished expression, the settings replay included; a deleted rule
    // comes back as it was, and the result says so.
    Map models = parsed instanceof Map && parsed.appData instanceof Map ? parsed.appData : [:]
    List unfinished = rule ? _rmUnfinishedModel(models.get(savedId.toString()), exists) : []
    def gone = [:]
    def deadDevices = ((parsed?.deviceReplacements instanceof Map) ? (parsed.deviceReplacements as Map).keySet() : [])
        .collect { it.toString() }.findAll { _rmDeviceGone(it, gone) }
    if (deadDevices) {
        mcpLog("info", "rm-native", "Restore of app ${savedId}: device(s) ${deadDevices} no longer exist, so the hub's import is skipped for the settings replay")
        return [fallback: "device(s) ${deadDevices.join(', ')} named by the hub's export no longer exist".toString()]
    }
    // The old rule is deleted after the import, so its protection is checked before anything is created.
    if (exists) {
        try { _requireUnprotectedAppDeletion(savedId) } catch (IllegalArgumentException protExc) {
            throw new IllegalArgumentException("Cannot restore ${noun} ${savedId} as a new copy, because the old ${noun} could not then be deleted: ${protExc.message} Pass preserveRuleId:true to restore it in place instead.".toString(), protExc)
        }
    }
    // The hub deletes the old app's children with it, so only child apps that the copy brings back may go.
    if (exists && !rule) {
        String lost
        try {
            Map page = _naTree(_rmFetchConfigJson(savedId))
            lost = _naChildren([childApps: page.childApps.findAll { !models.containsKey(it.id?.toString()) }, childDevices: page.childDevices])
        } catch (Exception unread) { lost = "child apps or devices that could not be read (${unread.message})" }
        if (lost) return [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, backupFile: fileName,
            error: "App ${savedId} was not replaced, because the hub would delete with it what this backup does not hold: ${lost}.".toString(),
            note: "Nothing was changed. Pass preserveRuleId:true to put back its settings in place, or delete app ${savedId} with hub_delete_native_app(force:true) and restore this backup again.".toString()]
    }
    def label = snapshot?.appLabel ?: "${noun} ${savedId}"
    def imp
    try {
        String export = plain ? _appClonerQuotes(held.replace('\\', '\\\\')) : held
        imp = toolImportNativeApp([jsonContent: export, stageDisabled: true, confirm: true, __restoring: true])
    } catch (IllegalArgumentException refused) {
        // Refused before anything was created, such as a protected parent, or an app the hub holds only one of. A retry gets the same answer.
        if (!rule && !exists) return [fallback: (refused.message ?: 'the import was refused') - ~/\.?\s*(Nothing was created)?\.?\s*$/]
        imp = [success: false, error: refused.message]
    } catch (Exception impExc) {
        mcpLog("error", "rm-native", "Restore of app ${savedId}: the hub's import threw (${impExc.message})")
        imp = [success: false, partial: true, error: impExc.message ?: impExc.toString()]
    }
    if (imp?.temporaryApps) leftNotes.addAll(_appDataLeftNotes(imp.temporaryApps as List))
    if (imp?.newParentAppId) leftNotes << "Its parent app was gone too, so the hub has a new one, app ${imp.newParentAppId}.".toString()
    Integer newId = imp?.newAppId as Integer
    if (newId == null) {
        def out = [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, restoredVia: "nativeImport", backupFile: fileName]
        if (imp?.partial != true) {
            out.error = "The import of the backup created nothing: ${imp?.error ?: imp?.note}".toString()
            out.note = (exists ? "Nothing was created or deleted. Retry, or pass preserveRuleId:true to restore ${noun} ${savedId} in place by settings replay." :
                "Nothing was created. Retry the restore.${rule ? '' : ' If it fails again, add the app again and set its settings from this backup (hub_get_backup shows them).'}").toString()
            return out
        }
        // The import ran, but its copy was not found: it may exist, enabled and running.
        out.partial = true
        out.error = "The import of the backup ran, but its new app could not be identified: ${imp?.error ?: imp?.note}".toString()
        out.note = ("A copy labelled '${label}' may now exist, enabled. Find it with hub_list_apps(scope='instances') and disable or delete it before anything else. " +
            (exists ? "${noun.capitalize()} ${savedId} was NOT deleted. " : "") + "Do not retry the restore until you have checked.").toString()
        return out
    }
    // The import keeps a paused rule paused, but a stopped one comes back running.
    boolean wasStopped = rule && parsed?.appData?.get(savedId.toString())?.state?.stopped == true
    String stopLater = wasStopped ? " The backed-up rule was stopped: once app ${newId} is enabled, stop it with hub_call_rule(action='stop')." : ""
    if (imp?.success != true) {
        // A copy exists but may not be disabled, so the caller decides what stays.
        def failed = [success: false, partial: true, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, importedAppId: newId,
                      restoredVia: "nativeImport", backupFile: fileName,
                      error: "The backup was imported as app ${newId}, but the import did not finish cleanly: ${imp?.error ?: imp?.note}".toString(),
                      note: ((exists ?
                          "${noun.capitalize()} ${savedId} was NOT deleted, and app ${newId} may be running alongside it. Delete app ${newId} (hub_delete_native_app) to go back to ${noun} ${savedId}, or delete ${noun} ${savedId} to keep the copy. Do not retry the restore before one of them is gone." :
                          "App ${newId} is the restored ${noun}, but it may not be disabled as intended. Check it with hub_get_app_config(appId=${newId}); do not retry the restore, which would create another copy.") + (wasStopped ? " The backed-up rule was stopped: if app ${newId} is enabled, stop it with hub_call_rule(action='stop')." : "")).toString()]
        if (imp?.stageFailures) failed.stageFailures = imp.stageFailures
        return _rmUnfinishedNoted(failed, unfinished)
    }
    // The copy replaces the old app only once it matches the backup: a rule's triggers and actions, another app's settings.
    String mismatch = rule ? _rmNativeCopyMismatch(newId, snapshot) : _rmAppCopyMismatch(newId, models.get(savedId.toString()))
    if (mismatch) {
        // A setting the backup left out can leave the copy broken; with no original to fall back on, it is kept to be completed.
        String leftOut = _rmRedactedSettings(snapshot).join(', ')
        boolean keep = leftOut && !exists && mismatch.endsWith('broken')
        def dropped = false
        String notDropped = ''
        if (!keep) {
            def removed
            try { removed = toolDeleteNativeApp([appId: newId, force: true, confirm: true, protectedBackupKey: backupKey]) } catch (Exception dropExc) { removed = [error: dropExc.message ?: dropExc.toString()] }
            dropped = removed?.success == true
            if (!dropped) notDropped = " (it could not be deleted: ${removed?.hubMessage ?: removed?.error})"
            if (removed?.backup?.note) leftNotes << removed.backup.note
        }
        if (!rule && !exists && dropped) return [fallback: "the copy the hub's import made did not match the backup and was deleted: ${([mismatch] + leftNotes).join('. ')}".toString()]
        def failed = [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, restoredVia: "nativeImport", backupFile: fileName,
                      error: "The copy made from the backup does not match it: ${mismatch}.${leftOut ? " The backup does not hold the value of ${leftOut}, which can be why." : ''}".toString(),
                      note: (keep ? "The copy is app ${newId}, left disabled. To complete it, enable it with hub_set_app_disabled(disabled=false), which also lets its triggers run, set ${leftOut} (a setting's number is its action's id) with hub_set_rule(operation:'form') from page selectActions or in the Hubitat UI (operation:'update' refuses a broken rule), then check its health with hub_get_rule. Do not retry the restore, which would create another copy." : (dropped ? "The copy was deleted" : "The copy is app ${newId}, left disabled${notDropped}; delete it with hub_delete_native_app") +
                          (exists ? ", and ${noun} ${savedId} was not changed. Pass preserveRuleId:true to restore by settings replay instead." : ".")).toString()]
        if (!dropped) { failed.partial = true; failed.importedAppId = newId }
        return _rmUnfinishedNoted(failed, dropped ? [] : unfinished)
    }
    // Before the copy can run: a rule that pauses itself would otherwise act on the old id.
    Map own = !rule ? [:] : _rmRepointOwnId(newId, [(savedId.toString()): newId], (snapshot.statusJson?.appSettings ?: parsed?.appData?.get(savedId.toString())?.appSettings ?: []) as List)
    // A rule disabled now stays disabled through the restore.
    boolean liveDisabled = exists && _rmIsAppDisabled(savedId) == true
    boolean stayDisabled = liveDisabled || snapshot?.configJson?.app?.disabled == true
    if (own.error) {
        // Not recorded as restored: a retry must not return this copy as done.
        def failed = [success: false, partial: true, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, importedAppId: newId, restoredVia: "nativeImport", backupFile: fileName,
            error: "The backup was imported as app ${newId}, but its actions that name the rule itself may still name ${savedId}: ${own.error}".toString(),
            note: ("App ${newId} is left DISABLED${exists ? ", and rule ${savedId} was not changed" : ''}. Either delete app ${newId} with hub_delete_native_app and retry the restore, or finish it: " +
                "${exists ? "disable rule ${savedId} so the two never run together, " : ''}enable app ${newId} with hub_set_app_disabled(disabled=false), point ${own.settings.join(', ')} at ${newId} with hub_set_rule${exists ? ", and then delete rule ${savedId}" : ''}." +
                "${stayDisabled ? " The rule was disabled, so disable app ${newId} again afterwards." : ''}${stopLater}").toString()]
        _rmReportPasswords(failed, snapshot, newId)
        return _rmUnfinishedNoted(failed, unfinished)
    }
    Map kids = rule ? [disabled: [], stopped: [], both: [], unknown: null] : _rmImportedChildren(parsed as Map, savedId, newId, (imp.stagedDisabled ?: []) as List, (snapshot.disabledChildApps ?: []) as List)
    if (exists && kids.stale) {
        // Not recorded as restored either: the old app still works, and the copy's child rules would act on deleted ones.
        def failed = [success: false, partial: true, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, importedAppId: newId, restoredVia: "nativeImport", backupFile: fileName,
            error: "The backup was imported as app ${newId}, but actions in its child rule(s) may still name an app of the backup by its old id${kids.why ?: ''}: ${kids.stale}".toString(),
            note: ("App ${newId} and its child apps are left DISABLED, and ${noun} ${savedId} was not changed. Delete app ${newId} with hub_delete_native_app (force:true) before another restore; " +
                "preserveRuleId:true then restores ${noun} ${savedId} in place by settings replay.").toString()]
        return _rmUnfinishedNoted(failed, unfinished)
    }
    _rmRecordNativeRestore(backupKey, newId, stayDisabled, wasStopped)
    def out = [success: true, type: "rm-rule", ruleId: newId, originalRuleId: savedId, recreated: true,
               restoredVia: "nativeImport", backupFile: fileName] + (imp.newParentAppId ? [newParentAppId: imp.newParentAppId] : [:])
    if (exists) {
        def del
        // Its child apps were checked above: the copy has them all.
        try { del = toolDeleteNativeApp([appId: savedId, confirm: true, protectedBackupKey: backupKey] + (rule ? [:] : [force: true])) } catch (Exception delExc) {
            del = [success: false, error: delExc.message ?: delExc.toString()]
        }
        if (del?.backup?.note) leftNotes << del.backup.note
        if (del?.success != true) {
            out.success = false
            out.partial = true
            out.error = "The backup was imported as app ${newId}, but the old ${noun} ${savedId} could not be deleted: ${del?.hubMessage ?: del?.error}".toString()
            out.note = "App ${newId} is the restored copy and is left DISABLED so the two never run together. Delete ${noun} ${savedId} (hub_delete_native_app, force:true if it has children), then enable ${newId} with hub_set_app_disabled(disabled=false).${stopLater}${_rmChildrenLeft(kids, (imp.stagedDisabled ?: []) - newId)}".toString()
            _rmRecordNativeRestore(backupKey, newId, stayDisabled, wasStopped, _rmChildrenLeft(kids, (imp.stagedDisabled ?: []) - newId))
            return out
        }
        out.replacedRuleBackup = del?.backup?.backupKey
    }
    // The import is staged disabled; leave it disabled when the app was disabled at backup time or before the restore.
    def reenableFailed = []
    if (stayDisabled) out.leftDisabled = true
    List enable = (imp.stagedDisabled ?: [newId]).findAll { id -> id.toString() == newId.toString() ? !stayDisabled : !kids.unknown && !(id.toString() in kids.disabled) }
    List reasons = []
    enable.each { id ->
        def enabled
        try { enabled = toolSetAppDisabled([appId: id, disabled: false]) } catch (Exception enableExc) { enabled = [error: enableExc.message ?: enableExc.toString()] }
        if (enabled?.success == true) return
        reasons << "${id}: ${enabled?.error}"
        reenableFailed << id
    }
    if (reenableFailed) {
        out.success = false
        out.partial = true
        out.error = "The backup was restored as app ${newId}, but app(s) ${reenableFailed} could not be re-enabled (${reasons.join('; ')}).".toString()
    }
    List notStopped = []
    kids.stopped.each { id ->
        if (reenableFailed.any { it.toString() == id }) { kids.both << id; return }
        def stop
        try { stop = _rmToggleStopped(id as Integer, "stop") } catch (Exception stopExc) { stop = [error: stopExc.message ?: stopExc.toString()] }
        if (stop?.success != true) notStopped << "${id} (${stop?.error})".toString()
    }
    if (notStopped) {
        mcpLog("warn", "rm-native", "Restore of app ${savedId}: child rules that could not be stopped: ${notStopped}")
        out.success = false
        out.partial = true
        out.error = [out.error, "Child rule(s) ${notStopped.join(', ')} were stopped when they were backed up and could not be stopped, so they may be running: stop them with hub_call_rule(action='stop')."].findAll { it }.join(' ').toString()
    }
    if (kids.unknown || kids.stale) out.partial = true
    if (kids.stale) {
        out.success = false
        out.error = [out.error, "Actions in child rule(s) ${kids.stale} may still name an app of the backup by its old id."].findAll { it }.join(' ').toString()
    }
    // A disabled rule cannot be stopped, so the note says to do it later.
    boolean stopFailed = false
    boolean copyDisabled = stayDisabled || reenableFailed.any { it.toString() == newId.toString() }
    if (wasStopped && !copyDisabled) {
        def stop
        try { stop = _rmToggleStopped(newId, "stop") } catch (Exception stopExc) { stop = [success: false, error: stopExc.message ?: stopExc.toString()] }
        if (stop?.success != true) {
            mcpLog("warn", "rm-native", "Restore of app ${savedId}: stopping the copy ${newId} failed (${stop?.error})")
            stopFailed = true
            out.success = false
            out.partial = true
            out.error = "The backup was restored as app ${newId}, but the rule was stopped when it was backed up and the copy could not be stopped: ${stop?.error}".toString()
        }
    }
    out.note = ("Restored with the hub's own import as a NEW app ${newId}, from the export in the backup, which holds its settings and stored state. Compared with the backup: ${!rule ? 'every setting is there, with the same devices; other values and the stored state were not compared' : snapshot.captureFormat == 'native-rule-edit-v1' ? 'its triggers, actions, settings and local variables match' : 'it has the same triggers and actions, by number; their settings were not compared'}" +
        (exists ? "; the old ${noun} ${savedId} was deleted" : "") +
        ". Update anything that referenced ${noun} ${savedId} (${rule ? 'Run Rule actions' : 'rules'}, dashboards)." +
        (exists ? " Pass preserveRuleId:true to restore in place by settings replay instead." : "") +
        (reenableFailed ? " Re-enable app(s) ${reenableFailed} with hub_set_app_disabled(disabled=false)." : "") +
        (liveDisabled ? " ${noun.capitalize()} ${savedId} was disabled, so app ${newId} is left disabled too." : stayDisabled ? " It was disabled when it was backed up, so it is left disabled." : "") +
        (stopFailed ? " App ${newId} is enabled and may be running: stop it now with hub_call_rule(action='stop')." : "") +
        (copyDisabled ? stopLater : "")).toString()
    _rmReportOwnId(out, own, savedId)
    def saved = models.get(savedId.toString())
    String blockHint = rule && saved?.state instanceof Map ? _nmBlockHint(saved.state) : null
    if (blockHint) out.note = "${out.note} ${blockHint}".toString()
    _rmUnfinishedNoted(out, unfinished)
    String childNote = _rmChildrenLeft(kids, [])
    if (childNote) out.note = "${out.note}${childNote}".toString()
    if (kids.unknown || kids.stale || notStopped || reenableFailed) _rmRecordNativeRestore(backupKey, newId, stayDisabled, wasStopped,
        "${notStopped || reenableFailed ? ' ' + out.error : ''}${childNote}".toString())
    if (!rule) _rmNoteLostDevices(out, snapshot)
    _rmReportPasswords(out, snapshot, newId)
    if (snapshot.redactedChildSettings) out.note = "${out.note} Secret settings of its child apps are not stored in backups; enter them again on those apps' pages: ${snapshot.redactedChildSettings.join(', ')}.".toString()
    return out
}

// For a restore or a copy: the new ids of the child apps that were disabled, of the enabled ones that were stopped, and of those
// that were both in the source: an import keeps neither. The new apps come in no fixed order, so each is found by its settings;
// when that fails, unknown names the ones that were disabled or stopped instead, and why gives a failed read. Rules that named an app of the source are
// pointed at its new id: renamed lists them, stale those that still name the old one.
private Map _rmImportedChildren(Map parsed, Integer savedId, Integer newId, List family, List disabledIds) {
    return { wrapped ->
        Map types = parsed.appReplacements instanceof Map ? parsed.appReplacements : [:]
        Map data = parsed.appData.findAll { it.key.toString() != savedId.toString() }.collectEntries { id, app -> [(id.toString()): app] }
        List old = data.keySet() as List
        List stopped = old.findAll { _rmIsRuleAppType(types.get(it)?.appTypeNamespace, types.get(it)?.appTypeName) && data.get(it)?.state?.stopped == true }
        List disabled = old.findAll { it in disabledIds }
        Map oldIds = (old + savedId).collectEntries { [(it.toString()): it] }
        List refer = old.findAll { _rmOwnIdSettings((data.get(it)?.appSettings ?: []) as List, oldIds) }
        if (!stopped && !disabled && !refer) return [disabled: [], stopped: [], both: [], unknown: null]
        def called = { List ids -> ids.collect { "'${stripAppConfigHtml(types.get(it)?.appLabel) ?: it}'" }.join(', ') }
        Map made = [:]
        Map found = [:]
        String why = ''
        try {
            family.collect { it.toString() }.findAll { it != newId.toString() }.each { made.put(it, _rmSettingValues(_rmFetchStatusJson(it as Integer)?.appSettings)) }
            // The one with the most settings first: another's settings can be a part of them. Two with the same settings cannot be told apart.
            Map held = old.collectEntries { [(it): _rmSettingValues(data.get(it)?.appSettings)] }
            boolean twins = held.keySet().groupBy { held.get(it) }.values().any { same -> same.collect { [it in stopped, it in disabled] }.unique().size() > 1 }
            if (!twins) held.sort { -it.value.size() }.each { id, wanted ->
                String match = made.keySet().find { copy -> !found.containsValue(copy) && wanted.every { name, value -> made.get(copy).get(name) == value } }
                if (match) found.put(id, match)
            }
        } catch (Exception unread) {
            why = " (reading them failed: ${unread.message})"
            mcpLog("warn", "rm-native", "Copy of app ${savedId}: its new child apps could not be read (${unread.message})")
        }
        if (made.size() != old.size() || found.size() != old.size())
            return [disabled: [], stopped: [], both: [], unknown: called((disabled + stopped).unique()), stale: called(refer), why: why]
        Map ids = [(savedId.toString()): newId] + found
        List renamed = []
        List stale = []
        refer.each { id ->
            Map own = _rmRepointOwnId(found.get(id) as Integer, ids, data.get(id).appSettings as List)
            (own.error ? stale : renamed) << "${found.get(id)} (${own.settings.join(', ')}${own.error ? ': ' + own.error : ''})".toString()
        }
        [disabled: disabled.collect { found.get(it) }, stopped: (stopped - disabled).collect { found.get(it) }, both: stopped.intersect(disabled).collect { found.get(it) }, unknown: null,
         renamed: renamed.join(', '), stale: stale.join(', ')]
    }.call(null)
}

// What setting rows hold, by name: the device ids of a picker, else the value. Buttons and empty rows are left out.
private Map _rmSettingValues(rows) {
    Map values = [:]
    (rows instanceof List ? rows : []).each { row ->
        if (!(row instanceof Map) || row.name == null || row.type == 'button') return
        def held = row.deviceList instanceof Map && row.deviceList ? row.deviceList.keySet().collect { it.toString() }.sort().join(',') : row.value?.toString()
        if (held) values.put(row.name.toString(), held)
    }
    values
}

// What is left to do for the child apps of a restored app, or ''. off lists those still disabled that are to be enabled.
private String _rmChildrenLeft(Map kids, List off) {
    return { wrapped ->
        List enable = off.collect { it.toString() } - kids.disabled
        [kids.unknown ? "Its child apps are left disabled, because the new ones could not be told apart${kids.why ?: ''}, and these were disabled or stopped: ${kids.unknown}. Enable the others with hub_set_app_disabled(disabled=false)." :
             enable ? "Then enable its child app(s) ${enable.join(', ')} too." : null,
         kids.disabled ? "Child app(s) ${kids.disabled.join(', ')} were disabled when they were backed up, so they are left disabled." : null,
         kids.renamed ? "Actions that named an app of this backup now name its new id, in child rule(s) ${kids.renamed}." : null,
         kids.stale ? "Actions that name an app of this backup may still name its old id, in child rule(s) ${kids.stale}: pick the new one there with hub_set_rule." : null,
         (kids.both + (enable ? kids.stopped : [])) ? "Child rule(s) ${(kids.both + (enable ? kids.stopped : [])).join(', ')} were stopped: once enabled, stop them with hub_call_rule(action='stop')." : null
        ].findAll { it }.collect { ' ' + it }.join('')
    }.call(null)
}

// The settings of a rule's own actions on rules (pause, resume, run, cancel timers, private boolean) that name a key of ids,
// the rule itself or an app copied with it: [setting: its value with the new id in place of the old one].
Map _rmOwnIdSettings(List rows, Map ids) {
    Map found = [:]
    rows.each { row ->
        if (!(row instanceof Map) || row.type != 'enum' || row.value == null) return
        String name = row.name?.toString() ?: ''
        String action = name.substring(name.lastIndexOf('.') + 1)
        if (rows.find { it instanceof Map && it.name == "actType.${action}".toString() }?.value != 'rulesActs') return
        def value = row.value
        if (value instanceof String && value.startsWith('[')) value = new groovy.json.JsonSlurper().parseText(value)
        List named = (value instanceof Collection ? value : [value]).collect { it.toString() }
        if (!named.any { ids.containsKey(it) }) return
        named = named.collect { (ids.get(it) ?: it).toString() }
        found.put(name, value instanceof Collection ? named : named[0])
    }
    found
}

// Points the settings of the copy newId that named a key of ids in the source at the new id; the copy is read back only when there are any.
private Map _rmRepointOwnId(Integer newId, Map ids, List savedRows) {
    Map wanted = _rmOwnIdSettings(savedRows, ids)
    if (!wanted) return [:]
    try {
        wanted.each { name, value -> _nrHandle(newId as Long).updateSetting(name, [type: 'enum', value: value]) }
        List left = _rmOwnIdSettings(_rmNativeCurrentSettings(newId as Long), ids).keySet().toList()
        return [settings: wanted.keySet().toList(), error: left ? "the hub kept the old id in ${left.join(', ')}".toString() : null]
    } catch (Exception failure) {
        mcpLog("warn", "rm-native", "Copy: the references of rule ${newId} to the old ids ${ids.keySet()} could not be changed (${failure.message})")
        return [settings: wanted.keySet().toList(), error: failure.message ?: failure.toString()]
    }
}

private void _rmReportOwnId(Map out, Map own, Integer savedId) {
    if (own.settings) {
        out.ownReferencesUpdated = own.settings
        out.note = "${out.note} Its own actions that named rule ${savedId} now name ${out.ruleId}.".toString()
    }
}

// The built-in parent app that creates a deleted app's type again, by the hub's name for it, or null. A backup from before
// parentTypeName was recorded is matched by the parent it names, else by the installed parent whose page offers the type.
// unreadable collects the parents whose page could not be looked at.
private String _rmSavedParentType(Map snapshot, String kind, String typeName, List unreadable) {
    return { wrapped ->
        if (snapshot.parentTypeName) return snapshot.parentTypeName.toString()
        Map app = snapshot.configJson?.app instanceof Map ? snapshot.configJson.app : [:]
        def parent = app.parentAppId?.toString()?.isLong() ? getAppByAppId(app.parentAppId.toString().toLong()) : null
        if (parent?.appType?.namespace == 'hubitat' && app.appType?.namespace == 'hubitat') return parent.appType.name.toString()
        if (kind == 'rule_machine') return 'Rule Machine'
        if (app.parentAppId == null || app.appType?.namespace != 'hubitat') return null
        _parentAppCatalog().installed.find { row ->
            try { return _nfContext(row.id as Long, _nfPage(row.id as Long)).controls.values().any { it.kind == 'create_child' && it.value == typeName } }
            catch (Exception failed) { unreadable << "${row.type} (${failed.message ?: failed})".toString(); return false }
        }?.type?.toString()
    }.call(null)
}

// A deleted Button Rule comes back through its own Button Controller, the only app that can create one: the controller
// makes the rule for the same button and event, and the saved state then goes into it as in an in-place restore.
// Both steps are called from here, not from a closure: they run the app's own code in this thread, and a deeper start
// overflows its stack on the first call after an update.
// backupKey: the backup being restored, which the backups taken on the way must not push out of storage.
private Map _rmRecreateButtonRule(Map snapshot, Integer savedId, String fileName, String backupKey) {
    Map plan = _rmButtonRulePlan(snapshot, savedId)
    Map made = plan.create ? _naCreateButtonRule(plan.create + [protectedBackupKey: backupKey]) : null
    Map restored = null
    if (made?.success == true) {
        try { restored = _rmRestoreNativeEdit(plan.replayOnto.call(made.appId as Integer), backupKey) }
        catch (Exception refused) { restored = [error: refused.message ?: refused.toString()] }
    }
    return [type: "rm-rule", originalRuleId: savedId, backupFile: fileName] + (made == null ? plan : _rmButtonRuleResult(plan, snapshot, made, restored, savedId, backupKey))
}

// create: the button rule to make. replayOnto(id): the backup, addressed to that new rule. A refusal has neither.
private Map _rmButtonRulePlan(Map snapshot, Integer savedId) {
    return { wrapped ->
        Map complete = snapshot.containsKey('captureFormat') ? snapshot : _rmLegacyNativeRecovery(snapshot)
        if (complete == null) return [success: false, error: "Button Rule ${savedId} no longer exists and this backup does not hold its complete state. Nothing was created.".toString()]
        Map payload = _rmDecodeRuleExport(savedId, complete.nativeExport)
        String oldKey = savedId.toString()
        Map identity = payload.appReplacements.get(oldKey) as Map
        Map data = payload.appData.get(oldKey) as Map
        Long controllerId = identity.parentAppInstalledAppId.toString().toLong()
        def setting = { String name -> data.appSettings.find { it.name == name }?.value?.toString() }
        String button = setting('ButtontDev1')
        String event = setting('tstate1')
        if (getAppByAppId(controllerId) == null) return [success: false, error: "Button Rule ${savedId} belonged to Button Controller ${controllerId}, which no longer exists. Nothing was created.".toString(),
            note: "Create a Button Controller and a Button Rule for button ${button} ${event} with hub_set_native_app(operation:'create'), then set its actions with hub_set_rule; hub_get_backup shows them.".toString()]
        if (!button?.isInteger() || !event) return [success: false, error: "The backup of Button Rule ${savedId} does not say which button and event it was for. Nothing was created.".toString()]
        [create: [controllerId: controllerId, buttonNumber: button as Integer, event: event],
         ownReferences: _rmOwnIdSettings(data.appSettings, [(oldKey): savedId]).keySet().toList(),
         stopped: data.state.stopped == true,
         replayOnto: { Integer newId ->
             Map own = _rmOwnIdSettings(data.appSettings, [(oldKey): newId])
             data.appSettings.each { row -> if (own.containsKey(row.name)) row.value = own.get(row.name) instanceof List ? groovy.json.JsonOutput.toJson(own.get(row.name)) : own.get(row.name) }
             payload.appReplacements = [(newId.toString()): identity]
             payload.appData = [(newId.toString()): data]
             [:] + complete + [ruleId: newId, appId: newId, nativeExport: groovy.json.JsonOutput.toJson(payload)]
         }]
    }.call(null)
}

private Map _rmButtonRuleResult(Map plan, Map snapshot, Map made, Map restored, Integer savedId, String backupKey) {
    return { wrapped ->
        def controllerId = plan.create.controllerId
        if (restored == null) return [success: false, partial: made.partial == true, error: "Button Controller ${controllerId} did not create the rule again: ${made.error}".toString(), note: made.note]
        Integer newId = made.appId as Integer
        if (restored.success != true) {
            mcpLog("error", "rm-native", "Restore of Button Rule ${savedId}: its state could not be put into the new rule ${newId} (${restored.error})")
            String left = null
            // No backup of the unfinished rule: in full storage it would push out an older one.
            try {
                _rmForceDeleteApp(newId)
                if (getAppByAppId(newId as Long) != null) left = "the hub accepted the delete, but the rule still exists"
            } catch (Exception dropExc) { left = dropExc.message ?: dropExc.toString() }
            Map failed = [success: false, error: "Button Rule ${savedId} could not be restored: ${restored.error}".toString(),
                note: (left ? "The rule created for it, ${newId}, is still there (${left}): delete it with hub_delete_native_app before retrying." : "The rule created for it was deleted again, so nothing was left behind.").toString()]
            if (restored.missingDeviceIds) failed.missingDeviceIds = restored.missingDeviceIds
            if (left) failed.putAll([partial: true, ruleId: newId])
            return failed
        }
        boolean stayDisabled = snapshot.configJson?.app?.disabled == true
        _rmRecordNativeRestore(backupKey, newId, stayDisabled, plan.stopped)
        // The recovery point holds the new rule while it was empty.
        Map out = restored.findAll { key, value -> !(key in ['backup', 'originalRuleId']) }
        out.putAll([recreated: true, controllerId: controllerId,
            note: "Rule was deleted; Button Controller ${controllerId} created it again as ${newId}, and its saved state was put back. Update anything that referenced rule ${savedId}.${restored.note ? ' ' + restored.note : ''}".toString()])
        _rmReportOwnId(out, [settings: plan.ownReferences], savedId)
        if (stayDisabled) {
            def disabled
            try { disabled = toolSetAppDisabled([appId: newId, disabled: true]) } catch (Exception failure) { disabled = [error: failure.message] }
            if (disabled?.success != true) {
                out.putAll([success: false, partial: true, error: "Rule ${newId} was restored, but it was disabled when it was backed up and could not be disabled: ${disabled?.error}".toString()])
                out.note = "${out.note} Disable it with hub_set_app_disabled(appId=${newId}, disabled=true).".toString()
            } else out.note = "${out.note} It was disabled when it was backed up, so it is disabled again.".toString()
        }
        return out
    }.call(null)
}

// Finishes the restore of a classic app: its page's Done, with the app's own name and mode restriction when they differ
// from the backup, then its Pause button when the app is not paused, or running, as the backup has it. The page posts the
// name and modes beside the settings, so a settings replay never carries them.
// Returns [reason: why the Done did not commit, left: what still differs after it, restored: what was put back,
// pause: what to tell the caller when whether the app is paused could not be read].
private Map _rmFinishAppRestore(Integer appId, Map snapshot) {
    return { wrapped ->
        Long id = appId as Long
        Map saved = snapshot.configJson
        Map backup = saved?.app ? saved : [app: [:]]
        // The saved name or mode ids when the app's differ; null when they match or the backup holds no name.
        def differs = { Map model, String key, status ->
            boolean mode = key != 'label'
            Map shape = [name: key, type: mode ? 'mode' : 'text', multiple: mode, supported: true]
            def was = _nfAppValue(backup, mode), live = _nfAppValue(model, mode)
            // A status the hub shows in the name (Paused, On) is not part of it.
            if (!mode) (was, live) = [_rmLabelName(was, backup.settings, snapshot.statusJson), _rmLabelName(live, model.settings, status)]
            (!mode && !was) || _naComparable(shape, was, true) == _naComparable(shape, live, false) ? null : (was ?: [])
        }
        Map gone = [:], want = [:]
        String reason = null
        _nfAcquire(id)
        try {
            Map model = _nfPage(id)
            Map context = _nfContext(id, model)
            // A state that cannot be read must not keep the Done from being pressed.
            Closure state = { ignored ->
                try { return _rmFetchStatusJson(appId) }
                catch (Exception unread) { mcpLogError('rm-native', "Restore of app ${id}: its state could not be read", unread); return null }
            }
            def status = state(null)
            ['label', 'mode[mode]'].each { String key ->
                def was = differs(model, key, status)
                Map field = context.get('fields').get(key)
                if (was == null || field == null) return
                List missing = key == 'label' ? [] : was.findAll { modeId -> !field.options.any { it.value.toString() == modeId.toString() } }
                if (missing) gone.put(key, missing) else want.put(key, was)
            }
            if (want || !context.page.name) reason = _naSave(id, context, want, null, true, [], [], [:]).committed ? null : "the hub did not accept the page's Done"
            else {
                Map done = _rmSubmitMainPageDone(appId)
                if (done?.done != true) reason = done?.reason ?: "the page's Done did not commit"
            }
            Map after = _nfPage(id)
            status = state(null)
            List left = ['label', 'mode[mode]'].findAll { String key -> differs(after, key, status) != null }
            Closure isPaused = { read -> read == null ? null : _appStateFlag(_rmStateValue(read, 'paused')) == true }
            boolean wasPaused = _rmSnapshotFlag(snapshot, 'paused') == true, pressed = false
            Boolean paused = isPaused(status)
            if (snapshot.statusJson?.appState != null && paused != null && paused != wasPaused) {
                try {
                    // btnDefault is the Pause button of Basic Rule, Motion Lighting and Simple Automation Rule apps. It toggles.
                    Map shown = _nfContext(id, after)
                    if (shown.controls.containsKey('btnDefault||')) {
                        _nfExecute(id, _nfPrepare(id, shown, [:], 'btnDefault||', 'hub_restore_backup'))
                        paused = isPaused(state(null))
                        pressed = paused == wasPaused
                    }
                } catch (Exception failed) { mcpLogError('rm-native', "Restore of app ${id}: pressing its Pause button failed", failed) }
            }
            String pause = null
            boolean pauseLeft = snapshot.statusJson?.appState != null && paused != null && paused != wasPaused
            if (paused == null && _rmStateValue(snapshot.statusJson, 'paused') != null) {
                pause = "The app was ${wasPaused ? 'paused' : 'running'} when it was backed up, and whether it is paused now could not be read: check it with hub_get_app_config(appId:${id}, includeStatus:true).".toString()
            }
            return [reason: reason, pause: pause,
                restored: want.keySet().findAll { !left.contains(it) }.collect { it == 'label' ? 'name' : 'mode restriction' } + (pressed ? [wasPaused ? 'paused state' : 'running state'] : []),
                left: left.collect { String key ->
                    def was = _nfAppValue(backup, key != 'label')
                    (key == 'label' ? "name (backup: '${was}')" : "mode restriction (backup: ${was ? 'mode ids ' + was.join(', ') : 'none'}${gone.get(key) ? '; no longer on the hub: ' + gone.get(key).join(', ') : ''})").toString()
                } + (pauseLeft ? ["${wasPaused ? 'paused' : 'running'} state (the app is ${paused ? 'paused' : 'running'} now)".toString()] : [])]
        } finally {
            _nfForgetApp(id, true)
            _nfRelease(id)
        }
    }.call(null)
}

// Null when the imported copy matches the backup (not broken, and for a v1 export the same compiled
// model, settings and local variables; older snapshots compare trigger and action ids only);
// otherwise why not. Unreadable counts as a mismatch, since the old rule goes next.
String _rmNativeCopyMismatch(Integer copyId, Map snapshot) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def snap = [:]
        (snapshot?.statusJson?.appState ?: []).each { if (it instanceof Map && it.name != null) snap.put(it.name.toString(), it.value) }
        def copy = _rmReadRuleState(copyId)
        if (!copy) return "app ${copyId}'s state could not be read".toString()
        if (copy.broken == true) return "app ${copyId} reads as broken".toString()
        if (snapshot.captureFormat == 'native-rule-edit-v1') {
            try {
                Map payload = _rmDecodeRuleExport(_ndId(snapshot.ruleId).toString().toInteger(), snapshot.nativeExport)
                Map data = payload.appData.find { key, value -> key.toString() == snapshot.ruleId.toString() }.value as Map
                def expected = _rmNativeModelSignature(data.state)
                def actual = _rmNativeModelSignature(copy).findAll { key, value -> expected.containsKey(key) }
                if (_rmNativeComparable(actual) != _rmNativeComparable(expected)) return 'the compiled native configuration differs from recovery'
                List redacted = _rmRedactedSettings(snapshot)
                if (_rmNativeComparable(_rmNativeSettingsSignature(_rmNativeCurrentSettings(copyId.toLong()).findAll { !(it.name in redacted) })) != _rmNativeComparable(_rmNativeSettingsSignature(data.appSettings))) return 'the native settings differ from recovery'
                // Imported copies are staged disabled, so verify persisted locals without executing app code.
                def locals = _rmNativeLocalSignature(copy)
                if (_rmNativeComparable(locals) != _rmNativeComparable(_rmNativeLocalSignature(data.state))) return 'the native local variables differ from recovery'
                return null
            } catch (Exception failure) { return "the native recovery configuration could not be verified: ${failure.message}".toString() }
        }
        def keys = { m -> (m instanceof Map) ? (m as Map).keySet().collect { it.toString() }.sort() : [] }
        def list = { l -> (l instanceof List) ? (l as List).collect { it.toString() } : [] }
        def problems = []
        if (keys(copy.capabstrue) != keys(snap.capabstrue)) problems << "triggers ${keys(copy.capabstrue)} vs the backup's ${keys(snap.capabstrue)}".toString()
        if (list(copy.actionList) != list(snap.actionList)) problems << "actions ${list(copy.actionList)} vs the backup's ${list(snap.actionList)}".toString()
        return problems ? problems.join("; ") : null
    }.call(null)
}

// Null when the imported copy of an app that is not a rule has every setting of the export, with the same devices picked.
// Other values and the state are not compared: an app may work them out again when it is installed.
String _rmAppCopyMismatch(Integer copyId, exported) {
    return { wrapped ->
        List rows
        try { rows = _rmFetchStatusJson(copyId)?.appSettings as List } catch (Exception unread) { return "app ${copyId}'s settings could not be read (${unread.message})".toString() }
        if (rows == null) return "app ${copyId}'s settings could not be read".toString()
        Map held = _rmSettingValues(rows)
        List picks = (exported?.appSettings ?: []).findAll { it instanceof Map && it.deviceList }.collect { it.name.toString() }
        List missing = _rmSettingValues(exported?.appSettings).findAll { name, value -> !held.containsKey(name) || (name in picks && held.get(name) != value) }.keySet() as List
        missing ? "app ${copyId} does not have the backup's settings ${missing.join(', ')}".toString() : null
    }.call(null)
}

// Record on the backup entry the app a native restore created (and whether it is meant to stay
// disabled or stopped), so a retry returns it instead of importing again.
void _rmRecordNativeRestore(String backupKey, Integer newId, boolean keepDisabled = false, boolean keepStopped = false, String childrenLeft = null) {
    if (!backupKey) return
    try {
        _withBackupLock("record restore of ${backupKey}") {
            Map manifest = _itemBackupManifest()
            if (manifest[backupKey] instanceof Map) {
                (manifest[backupKey] as Map).restoredAppId = newId
                (manifest[backupKey] as Map).restoredKeepDisabled = keepDisabled
                (manifest[backupKey] as Map).restoredKeepStopped = keepStopped
                (manifest[backupKey] as Map).restoredChildrenLeft = childrenLeft
                _commitItemBackupManifest(manifest)
            }
        }
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "Recording that backup ${backupKey} was restored as app ${newId} failed (${e.message}); a retry would import it again")
    }
}

// The live typed settings without the secret rows a snapshot never stored.
private List _rmUnredactedSettings(Long id, List redacted) {
    _rmNativeCurrentSettings(id).findAll { !(it.name in redacted) }
}

// The secret settings a snapshot left out (an older one also lists valToken.<n>); empty for one taken before redaction.
private List _rmRedactedSettings(Map snapshot) {
    snapshot?.redactedSettings instanceof List ? snapshot.redactedSettings.collect { it.toString() } : []
}

// A restore never writes a password, so each redacted name is reported from the restored app: kept
// when it still holds a value, otherwise to be entered again in the native UI, and unverified when its
// settings cannot be read. readRows, when given, reads the app's typed settings; otherwise statusJson does.
private void _rmReportPasswords(Map out, Map snapshot, Integer appId, Closure readRows = null) {
    List names = _rmRedactedSettings(snapshot)
    if (!names) return
    List rows = null
    String why = "the read returned no settings list"
    try {
        def read = readRows != null ? readRows.call() : _rmFetchStatusJson(appId)?.appSettings
        if (read instanceof List) rows = read
    } catch (Exception unreadable) { why = unreadable.message ?: unreadable.toString() }
    if (rows == null) {
        mcpLog("warn", "rm-native", "Restore of app ${appId}: its settings could not be read to confirm the kept passwords (${why})")
        out.passwordsUnverified = names
        out.note = "${out.note ?: ''} Password settings ${names.join(', ')} are not stored in backups, and the app's settings could not be read to confirm them (${why}); check them in the app's native page.".toString().trim()
        return
    }
    List kept = names.findAll { name -> rows.any { it instanceof Map && it.name?.toString() == name && it.value != null && it.value.toString() != '' } }
    List missing = names - kept
    if (kept) out.passwordsKept = kept
    if (!missing) return
    out.passwordsToReenter = missing
    out.note = "${out.note ?: ''} Password settings ${missing.join(', ')} are not stored in backups and the app holds no value for them; enter them again in the app's native page.".toString().trim()
}

private Object _rmNativeComparable(Object value) {
    if (value instanceof Map) return value.collectEntries { key, item -> [(key.toString()): _rmNativeComparable(item)] }
    if (value instanceof List) return value.collect { item -> _rmNativeComparable(item) }
    if (value instanceof Number) return new BigDecimal(value.toString()).stripTrailingZeros()
    value
}

private List _rmNativeSettingPlan(List rows) {
    List plan = []
    rows.each { row ->
        String settingName = row instanceof Map && row.name != null ? row.name.toString() : 'an unnamed setting'
        try {
            if (!(row instanceof Map) || !(row.name instanceof String) || !row.name || !(row.type instanceof String) || !row.type ||
                (row.multiple != null && !(row.multiple instanceof Boolean))) throw new IllegalArgumentException('Invalid native recovery setting')
            if (row.type == 'button') {
                if (row.value != null && row.value != '') throw new IllegalArgumentException('Recovery contains an unfinished native button operation')
            } else {
                boolean device = row.type == 'capability' || row.type.startsWith('capability.')
                def value = row.value
                if (device) {
                    if (row.deviceList != null && !(row.deviceList instanceof Map)) throw new IllegalArgumentException('Invalid recovery device selection')
                    List ids = row.deviceList instanceof Map ? row.deviceList.keySet().collect { it.toString() } :
                        (row.deviceIdsForDeviceList instanceof List ? row.deviceIdsForDeviceList.collect { it.toString() } : [])
                    if (ids.any { !it.isLong() || it.toLong() <= 0L } || (row.multiple != true && ids.size() > 1)) throw new IllegalArgumentException('Invalid recovery device IDs')
                    value = ids ? (row.multiple == true ? ids : ids[0]) : null
                } else if (row.multiple == true && value instanceof String) {
                    try { value = new groovy.json.JsonSlurper().parseText(value) }
                    catch (Exception e) { throw new IllegalArgumentException('Recovery setting is not valid JSON', e) }
                }
                if (value != null) {
                    if (row.multiple == true && !(value instanceof List)) throw new IllegalArgumentException('Recovery setting requires a list')
                    if (row.multiple != true && value instanceof List) throw new IllegalArgumentException('Recovery setting requires a scalar')
                    List values = value instanceof List ? value : [value]
                    if (values.any { !(it instanceof String || it instanceof Number || it instanceof Boolean) }) throw new IllegalArgumentException('Recovery settings require scalar values')
                    _nrComparableSetting(row.type, value)
                    plan << [name: row.name, type: row.type, multiple: row.multiple == true, value: value]
                }
            }
        } catch (IllegalArgumentException failure) { throw new IllegalArgumentException("${failure.message} for ${settingName}".toString(), failure) }
    }
    List names = rows.collect { it.name }
    List duplicates = names.findAll { names.count(it) > 1 }.unique()
    if (duplicates) throw new IllegalArgumentException("Duplicate recovery setting for ${duplicates.join(', ')}".toString())
    plan
}

private Map _rmNativeSettingsSignature(List rows) {
    _rmNativeSettingPlan(rows).collectEntries { row -> [(row.name): [type: row.type, multiple: row.multiple, value: _nrComparableSetting(row.type, row.value)]] }
}

private List _rmNativeCurrentSettings(Long id) {
    _nmSettingsInventory(id).collect { name, row -> [name: name] + row }
}

private Map _rmNativeModelSignature(Map state) {
    // Compare complete compiled records and references, not just row membership.
    def keys = ['actions', 'actionList', 'capabstrue', 'capabsfalse', 'eval', 'disabledActions', 'disabledTriggers',
                'actNdx', 'ndx', 'ruleNdx', 'waitCondNdx', 'predCapabs', 'hasPredicate']
    Map result = state.findAll { key, value -> key in keys }
    ['actions', 'capabstrue', 'capabsfalse', 'eval'].each { key -> result[key] = state.get(key) instanceof Map ? state.get(key) : [:] }
    // Rule Machine sets quick when it next draws the actions, so a backup taken before that lacks it.
    result.actions = result.actions.collectEntries { id, row -> [(id): row instanceof Map ? row.findAll { it.key != 'quick' } : row] }
    result.actionList = state.actionList instanceof List ? state.actionList : []
    result
}

private Map _rmNativeLocalSignature(Map state) {
    // Native getAllLocalVars enumerates lv_ records; allLocalVars is only a rendered cache.
    Map locals = [:]
    state.each { key, value -> if (key.toString().startsWith('lv_') && value instanceof Map) locals.put(key.toString().substring(3), value) }
    locals.collectEntries { name, row -> [(name.toString()): [type: row.type, value: row.value]] }
}

private void _rmNativeRestoreFlags(Long id, Map savedState) {
    Map live = _nrState(id)
    if ((live.stopped == true) != (savedState.stopped == true)) _nrHandle(id).appButtonHandler('stopRule')
    live = _nrState(id)
    if ((live.paused == true) != (savedState.paused == true)) _nrHandle(id).appButtonHandler('pausRule')
}

// The live label is the name itself, or the name followed only by spans, whatever they say; the name is the
// boundary, so a span the user put at the end of the name (even one reading "(Stopped)") is never taken for status.
private boolean _rmLabelCarriesName(label, String name) {
    String live = label?.toString() ?: ''
    live.startsWith(name) && live.substring(name.length()).replaceAll(/<span\b[^>]*>[^<]*<\/span>/, '').trim().isEmpty()
}

// The label also shows status spans, so the name comes from the setting Rule Machine keeps it in. The state the spans
// display is verified on its own. A backup without that setting has only the label it was saved with.
private String _rmRestoredRuleName(List plan, Map identity) {
    (plan.find { it.name == 'origLabel' }?.value ?: identity.appLabel)?.toString()
}

// A restore's result, saying what is unfinished in the rule it made or found.
private Map _rmUnfinishedNoted(Map out, List unfinished) {
    if (unfinished) {
        out.structuralIssues = ((out.structuralIssues ?: []) + unfinished).unique()
        out.note = "${out.note ? out.note + ' ' : ''}The restored rule is unfinished, as it was backed up: repair what structuralIssues lists with hub_set_rule(operation='update'), enabling the rule first if it is disabled.".toString()
    }
    out
}

// What is left unfinished in a rule's model (data: its state and settings, as the hub exports them). Empty too when
// data holds no state. refuse: throw on an unfinished expression.
private List _rmUnfinishedModel(Object data, boolean refuse) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (!(data?.state instanceof Map)) return []
        List unfinished = _ndExpressionIssues(data.state, data.appSettings.any { it.name == 'useST' && it.value?.toString() == 'true' })
        if (unfinished && refuse) throw new IllegalArgumentException("Recovery contains an unfinished native rule model (${unfinished.join('; ')}), so nothing was restored. Use an older backup, or repair the rule itself with hub_set_rule(operation='update').")
        // Rule Machine saves a rule with an open block, so a backup of one is restored, and the block reported.
        unfinished + _nmBlockNotices(data.state)
    }.call(null)
}

Map _rmRestoreNativeEdit(Map snapshot, String sourceBackupKey) {
    Long id = _ndId(snapshot.ruleId)
    Map payload = _rmDecodeRuleExport(id.toString().toInteger(), snapshot.nativeExport)
    Map identity = payload.appReplacements.find { key, value -> key.toString() == id.toString() }.value as Map
    Map data = payload.appData.find { key, value -> key.toString() == id.toString() }.value as Map
    def target = getAppByAppId(id)
    _requireUnprotectedAppMutation(id, 'restore native rule configuration')
    if (target?.id?.toString() != id.toString() || target?.appType?.namespace != 'hubitat' || target?.appType?.name != identity.appTypeName ||
        target.parentAppId?.toString() != identity.parentAppInstalledAppId?.toString()) throw new IllegalArgumentException('Recovery target must be the original native rule under its original parent')
    if (target.disabled == true) throw new IllegalArgumentException('Enable the native rule before restoring its configuration')
    Map expectedState = data.state as Map
    _rmUnfinishedModel(data, true)
    List plan = _rmNativeSettingPlan(data.appSettings)
    List redacted = _rmRedactedSettings(snapshot)
    def deviceIds = payload.deviceReplacements.keySet().collect { it.toString() }
    plan.findAll { it.type == 'capability' || it.type.startsWith('capability.') }.each { row -> deviceIds.addAll(row.value instanceof List ? row.value : [row.value]) }
    List missingDeviceIds = []
    deviceIds.unique().each { wanted ->
        if (!wanted.toString().isLong() || wanted.toString().toLong() <= 0L) throw new IllegalArgumentException('Invalid recovery device reference')
        def raw
        try { raw = hubInternalGet("/device/fullJson/${wanted}") }
        catch (Exception failure) {
            Integer status = _httpStatusOf(failure)
            String message = failure.message ?: ''
            boolean missing = status != null ? status == 404 : message ==~ /(?s).*status code:? 404\b.*/ && message.contains('Not Found')
            if (!missing) throw failure
            missingDeviceIds << wanted.toString()
            return
        }
        def device = raw instanceof Map ? raw : new groovy.json.JsonSlurper().parseText(raw?.toString() ?: '')
        if (device instanceof Map && device.isEmpty()) { missingDeviceIds << wanted.toString(); return }
        if (!(device instanceof Map) || device.device?.id?.toString() != wanted.toString()) throw new IllegalArgumentException("Recovery device ${wanted} could not be verified; nothing was restored".toString())
    }
    if (missingDeviceIds) return [success: false, partial: false, type: 'rm-rule', ruleId: id, originalRuleId: id,
        failedStep: 'devicePreflight', missingDeviceIds: missingDeviceIds,
        error: "Recovery references devices that no longer exist: ${missingDeviceIds.join(', ')}. Nothing was restored; the rule was not changed.".toString()]
    String formKey = _nfKey(id)
    if (NATIVE_FORM_BUSY.putIfAbsent(formKey, true) != null) throw new IllegalStateException('This rule already has an active native form operation')
    Map undo = null
    boolean attempted = false
    try {
        undo = _rmBackupRuleSnapshot(id.toString().toInteger(), 'pre-native-restore', true, sourceBackupKey)
        if (!(undo?.backupKey instanceof String) || !undo.backupKey) throw new IllegalStateException('Pre-restore recovery capture returned no handle')
        _nfForgetApp(id, true)
        attempted = true
        if (_nrState(id).stopped != true) _nrHandle(id).appButtonHandler('stopRule')
        def wantedNames = plan.collect { it.name }
        _rmUnredactedSettings(id, redacted).each { row -> if (!(row.name in wantedNames) || !plan.any { it.name == row.name && it.type == row.type && it.multiple == (row.multiple == true) }) _nrHandle(id).removeSetting(row.name) }
        plan.each { row ->
            // updateSetting refuses an empty time; the settings page saves it the way the rule editor does.
            if (row.type == 'time' && row.value?.toString() == '') {
                _rmPostSettings(id.toString().toInteger(), [id: id.toString(), ("settings[${row.name}]".toString()): '', ("${row.name}.type".toString()): 'time',
                    ("${row.name}.multiple".toString()): 'false', formAction: 'update', currentPage: 'mainPage'])
            } else {
                _nrHandle(id).updateSetting(row.name, [type: row.type, value: row.value])
            }
        }
        if (_rmNativeComparable(_rmNativeSettingsSignature(_rmUnredactedSettings(id, redacted))) != _rmNativeComparable(_rmNativeSettingsSignature(data.appSettings))) throw new IllegalStateException('Native typed settings did not restore exactly')
        Map restoreState = [:] + expectedState + [stopped: true]
        _nrStatePatch(id, restoreState, _nrState(id).keySet().findAll { !restoreState.containsKey(it) }.collect { it.toString() })
        if (_rmNativeComparable(_nrState(id)) != _rmNativeComparable(restoreState)) throw new IllegalStateException('Complete native state did not persist exactly')
        String restoredName = _rmRestoredRuleName(plan, identity)
        _nrHandle(id).updateLabel(restoredName)
        _nrHandle(id).appButtonHandler('updateRule')
        _rmNativeRestoreFlags(id, expectedState)
        Map rebuilt = _ndApply(id, [], false)
        if (rebuilt.success != true || rebuilt.broken != false) throw new IllegalStateException(rebuilt.error?.toString() ?: 'Native rule rebuild failed')
        Map actual = _nrState(id)
        def expectedModel = _rmNativeModelSignature(expectedState)
        def actualModel = _rmNativeModelSignature(actual).findAll { key, value -> expectedModel.containsKey(key) }
        if (_rmNativeComparable(actualModel) != _rmNativeComparable(expectedModel)) throw new IllegalStateException('Rebuilt native actions, triggers, conditions or expressions differ from recovery')
        Map actualLocals = _nrHandle(id).getAllLocalVars().collectEntries { name, row -> [(name.toString()): [type: row.type, value: row.value]] }
        if (_rmNativeComparable(actualLocals) != _rmNativeComparable(_rmNativeLocalSignature(expectedState))) throw new IllegalStateException('Native local variables differ from recovery')
        if (_rmNativeComparable(_rmNativeSettingsSignature(_rmUnredactedSettings(id, redacted))) != _rmNativeComparable(_rmNativeSettingsSignature(data.appSettings))) throw new IllegalStateException('Native rebuild changed restored settings')
        if ((actual.stopped == true) != (expectedState.stopped == true) || (actual.paused == true) != (expectedState.paused == true) ||
            !_rmLabelCarriesName(_nrHandle(id).label, restoredName)) throw new IllegalStateException('Native label or lifecycle state differs from recovery')
        Map restored = [success: true, type: 'rm-rule', ruleId: id, originalRuleId: id, restoredVia: 'nativeStateReplay', backup: undo,
         stateVerified: true, settingsVerified: true, localVariablesVerified: true, broken: rebuilt.broken, stopped: rebuilt.stopped, paused: rebuilt.paused,
         eventSubscriptions: rebuilt.eventSubscriptions, scheduledJobs: rebuilt.scheduledJobs]
        _rmReportPasswords(restored, snapshot, id.toInteger()) { _rmNativeCurrentSettings(id) }
        String hint = _nmBlockHint(actual)
        if (hint) restored.note = ([restored.note, hint] - null).join(' ')
        _rmUnfinishedNoted(restored, rebuilt.structuralIssues)
    } catch (Exception failure) {
        if (!attempted) throw failure
        mcpLogError('rm-native', "native restore of rule ${id} failed after changes: ${failure.message}".toString(), failure)
        Boolean stopped = null
        Boolean paused = null
        try {
            Map live = _nrState(id)
            stopped = live.stopped == true
            paused = live.paused == true
        } catch (Exception unread) { mcpLog("warn", "rm-native", "Rule ${id}: its state after the failed restore could not be read (${unread.message})") }
        String note = "Restore did not pass complete verification. Inspect the native rule; the pre-restore backup backup.backupKey restores it with hub_restore_backup; see hub_get_tool_guide(section='backup')."
        if (stopped == true) note += " The rule is currently stopped; hub_call_rule(ruleId, action:'start') starts it again once inspected."
        [success: false, partial: attempted, type: 'rm-rule', ruleId: id, originalRuleId: id, restoredVia: 'nativeStateReplay', backup: undo,
         error: failure.message?.toString(), stopped: stopped, paused: paused, note: note]
    } finally { NATIVE_FORM_BUSY.remove(formKey) }
}

private Map _rmLegacyNativeRecovery(Map snapshot) {
    def config = snapshot.configJson
    def status = snapshot.statusJson
    def app = config instanceof Map ? config.app : null
    if (!(app instanceof Map) || !(app.appType instanceof Map) ||
        !_rmIsEditableRuleType(app.appType.namespace, app.appType.name)) return null
    if (!(status instanceof Map) || !status.containsKey('appState') || !status.containsKey('appSettings') ||
        !(status.containsKey('eventSubscriptions') || status.containsKey('appSubscriptions'))) return null
    Long id = _ndId(snapshot.ruleId)
    if (app.appType.namespace != 'hubitat' || app.id?.toString() != id.toString() || (snapshot.appId != null && snapshot.appId.toString() != id.toString()) ||
        (status.installedApp != null && status.installedApp.id?.toString() != id.toString()) ||
        (status.installedApp?.parentAppId != null && status.installedApp.parentAppId.toString() != app.parentAppId?.toString()) ||
        (status.installedApp?.appType?.name != null && status.installedApp.appType.name != app.appType.name) ||
        (status.installedApp?.appType?.namespace != null && status.installedApp.appType.namespace != app.appType.namespace) ||
        !app.parentAppId?.toString()?.isLong() || app.parentAppId.toString().toLong() <= 0L ||
        !(status.appSettings instanceof List)) throw new IllegalArgumentException('Legacy recovery contains inconsistent native rule identity or settings')
    Map savedState = [:]
    if (status.appState instanceof Map) savedState.putAll(status.appState)
    else if (status.appState instanceof List) {
        status.appState.each { row ->
            if (!(row instanceof Map) || !(row.name instanceof String) || !row.name || !row.containsKey('value') || savedState.containsKey(row.name))
                throw new IllegalArgumentException('Legacy recovery contains invalid or duplicate native state records')
            savedState.put(row.name, row.value)
        }
    } else throw new IllegalArgumentException('Legacy recovery is missing complete native state')
    // statusJson reports a rule with no subscriptions (no triggers, or stopped) as null.
    def appSubscriptions = status.appSubscriptions
    def eventSubscriptions = status.eventSubscriptions
    if ([appSubscriptions, eventSubscriptions].any { it != null && !(it instanceof List) } ||
        (appSubscriptions != null && eventSubscriptions != null && _rmNativeComparable(appSubscriptions) != _rmNativeComparable(eventSubscriptions)))
        throw new IllegalArgumentException('Legacy recovery contains invalid native subscriptions')
    def subscriptions = [appSubscriptions, eventSubscriptions, []].find { it != null }
    def originalLabel = config.settings instanceof Map ? config.settings.origLabel : null
    if (app.label != null && !(app.label instanceof String)) throw new IllegalArgumentException('Legacy recovery contains an invalid installed label')
    Map identity = [appTypeNamespace: app.appType.namespace, appTypeName: app.appType.name,
        parentAppInstalledAppId: app.parentAppId.toString(), appLabel: app.label instanceof String ? app.label : (originalLabel instanceof String ? originalLabel : snapshot.appLabel)]
    Map payload
    if (snapshot.nativeExport) {
        payload = _rmDecodeRuleExport(id.toString().toInteger(), _appClonerPlainJson(snapshot.nativeExport.toString()))
        def exported = payload.appReplacements.find { key, value -> key.toString() == id.toString() }.value
        if (exported.appTypeName != identity.appTypeName || exported.parentAppInstalledAppId.toString() != identity.parentAppInstalledAppId)
            throw new IllegalArgumentException('Legacy native export conflicts with saved rule identity')
    } else {
        payload = [appReplacements: [(id.toString()): identity], deviceReplacements: [:],
            appData: [(id.toString()): [state: savedState, appSettings: status.appSettings, subscriptions: subscriptions]]]
    }
    Map adapted = [:] + snapshot + [captureFormat: 'native-rule-edit-v1', nativeExport: groovy.json.JsonOutput.toJson(payload), exactCopy: snapshot.nativeExport != null]
    _rmDecodeRuleExport(id.toString().toInteger(), adapted.nativeExport)
    adapted
}

private Map _rmRestoreFromBackup(Map entry, Map preparedSnapshot = null, boolean preserveRuleId = true, String backupKey = null) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def fileName = entry.fileName
        Map snapshot = preparedSnapshot != null ? preparedSnapshot : _rmReadBackupSnapshot(entry)
        // The hub's own type name decides; appType alone, or neither, comes from older backups.
        String savedTypeName = snapshot?.appTypeName?.toString() ?: snapshot?.configJson?.app?.appType?.name?.toString()
        String savedAppType = savedTypeName ? _rmSavedKind(snapshot.configJson?.app?.appType?.namespace, savedTypeName) : (snapshot?.appType ?: "rule_machine").toString()
        // The hub copies no Button Rule on its own, so one that still exists keeps its id.
        if (savedAppType == 'button_rule') preserveRuleId = true
        // Without the hub's export there is no new id to restore under, and a settings replay would report success without the state.
        if (!snapshot.containsKey('captureFormat') && (preserveRuleId || !snapshot.nativeExport)) {
            Map adapted = _rmLegacyNativeRecovery(snapshot)
            if (adapted != null && getAppByAppId(_ndId(snapshot.ruleId)) != null) return _rmRestoreNativeEdit(adapted, backupKey)
        }
        if (snapshot.containsKey('captureFormat')) {
            if (snapshot.captureFormat != 'native-rule-edit-v1') throw new IllegalArgumentException('Unsupported native recovery format')
            _rmDecodeRuleExport(_ndId(snapshot.ruleId).toString().toInteger(), snapshot.nativeExport)
            if (preserveRuleId) {
                if (getAppByAppId(_ndId(snapshot.ruleId)) != null) return _rmRestoreNativeEdit(snapshot, backupKey)
                def inventory = _collectLiveApps()
                if (!(inventory instanceof Map) || inventory.keySet().any { it.toString() == snapshot.ruleId.toString() }) throw new IllegalArgumentException('The original native rule could not be confirmed absent; nothing was restored')
            }
        }
        def savedId = snapshot.ruleId as Integer
        def savedSettings = (snapshot?.configJson?.settings ?: [:]) as Map
        def savedLabel = snapshot?.appLabel

        if (savedAppType == "visual_rule") {
            // Visual Rules don't speak the classic createchild + settings-replay protocol below
            // (incl. the configure/json exists-probe, which Vue children may not serve); their
            // snapshots carry the captured VRB definition and replay through the ruleBuilder
            // endpoints (impl in McpVisualRulesLib).
            return _vrbRestoreFromSnapshot(snapshot, fileName?.toString())
        }

        _requireUnprotectedAppMutation(savedId, "restore settings for")
        def exists = true
        try {
            _rmFetchConfigJson(savedId)
        } catch (Exception e) {
            def liveApps = _collectLiveApps()
            if (liveApps == null || liveApps.containsKey(savedId)) {
                String detail = liveApps == null ? "the app inventory could not confirm its absence" : "it is still present in the app inventory"
                mcpLog("warn", "rm-native", "Restore target ${savedId} could not be inspected (${e.message}); ${detail}")
                return [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId,
                        error: "Cannot restore rule ${savedId}: its configuration could not be read (${e.message}) and ${detail}.".toString(),
                        note: "No replacement was created and no settings were changed. Inspect hub_list_apps and hub_get_app_config(appId=${savedId}), then retry when the rule is readable or its deletion is confirmed."]
            }
            exists = false
        }
        if (!exists && !savedTypeName && !(savedAppType in ["rule_machine", "button_rule"])) throw new IllegalArgumentException("This backup of app ${savedId} does not say what type of app it was, so it cannot be restored".toString())
        String nativeSkipped = null
        def priorCopy = _rmPriorNativeCopy(entry, savedId, exists, fileName?.toString(), savedAppType in ['rule_machine', 'button_rule'])
        if (priorCopy && (!exists || !preserveRuleId)) return priorCopy
        // The caller recreates it (_rmRecreateButtonRule).
        if (!exists && savedAppType == 'button_rule') return [recreateButtonRule: savedId]
        // A deleted app gets a new id either way, so it comes back through the hub's export when the backup has one.
        if ((!preserveRuleId || !exists) && snapshot?.nativeExport) {
            List leftNotes = []
            def nativeOut = _rmRestoreViaNativeImport(snapshot, savedId, exists, fileName?.toString(), backupKey, leftNotes, savedAppType == "rule_machine")
            if (nativeOut?.fallback && snapshot.captureFormat == 'native-rule-edit-v1') return [success: false, type: 'rm-rule', originalRuleId: savedId, error: "Exact native recovery is unavailable: ${nativeOut.fallback}".toString()]
            if (nativeOut?.fallback) nativeSkipped = nativeOut.fallback.toString()
            else {
                if (leftNotes) nativeOut.note = ([nativeOut.note] + leftNotes).findAll { it }.join(' ')
                return nativeOut
            }
        } else if ((!preserveRuleId || !exists) && snapshot?.nativeExportSkipped) {
            nativeSkipped = "the backup holds none (${snapshot.nativeExportSkipped})".toString()
        }

        List unreadable = []
        // Room Occupancy Lighting has one app per room, which the room's own switch makes.
        boolean roomApp = savedTypeName == 'Room Occupancy Lighting' && snapshot.configJson?.app?.appType?.namespace == 'hubitat'
        String parentType = exists || roomApp || savedAppType == 'button_rule' ? null : _rmSavedParentType(snapshot, savedAppType, savedTypeName, unreadable)
        if (parentType == null && unreadable) {
            return [success: false, type: "rm-rule", originalRuleId: savedId,
                    error: "App ${savedId} no longer exists, and the app that creates '${savedTypeName}' apps was not found, because these pages could not be read: ${unreadable.join('; ')}. Nothing was created.".toString(),
                    note: "Retry the restore; if it fails again, check that those apps open in the hub's Apps page."]
        }
        if (parentType == null && !exists && !roomApp && savedAppType != 'button_rule') {
            return [success: false, type: "rm-rule", originalRuleId: savedId,
                    error: "App ${savedId} no longer exists and its type '${savedTypeName}' is not one a restore can add, so this backup cannot recreate it${nativeSkipped ? " (its export was not used: ${nativeSkipped})" : ''}. Nothing was created.".toString(),
                    note: "Add the app again (a built-in app with hub_set_native_app(operation:'create', args:{appType}), a user app with hub_create_app), then set its settings again from this backup (hub_get_backup shows them) with hub_set_native_app(operation:'update'). See hub_get_tool_guide(section='set_native_app_reference')."]
        }

        // Nor does the settings replay overwrite a rule with an unfinished expression; every backup holds the App Status state.
        List openBlocks = []
        if (exists && savedAppType in ['rule_machine', 'button_rule']) {
            def saved = snapshot.statusJson?.appState
            if (saved instanceof List) saved = saved.findAll { it instanceof Map }.collectEntries { [(it.name): it.value] }
            openBlocks = _rmUnfinishedModel([state: saved, appSettings: snapshot.statusJson?.appSettings], true)
        }

        def ruleId
        Integer newParentId = null
        if (exists) {
            ruleId = savedId
            // A disabled app renders no page, and a settings write against it reports success having
            // changed nothing -- the restore would then claim "restored in place". Same gate as an edit.
            _rmRejectDisabledAppEdit(ruleId, "restore")
        } else if (roomApp) {
            def room = _rmStateValue(snapshot.statusJson, 'roomId')
            if (room == null) return [success: false, type: "rm-rule", originalRuleId: savedId,
                error: "App ${savedId} no longer exists and this backup does not name its room, so it cannot recreate it. Nothing was created.".toString(),
                note: "Turn it on for its room with hub_set_native_app(operation:'config', args:{roomId, config:{enabled:true}}), then set what hub_get_backup shows with operation:'update'."]
            Map on = _naRoomSwitch(room, [enabled: true])
            // Its settings would be overwritten, and nothing holds a copy of them.
            if (on.changed == false) throw new IllegalArgumentException("Room Occupancy Lighting is on in room ${room} already, as app ${on.appId}. Nothing was restored. Turn it off with hub_set_native_app(operation:'config', args:{roomId:${room}, config:{enabled:false}}), which backs it up, and repeat the restore; or set what hub_get_backup shows with operation:'update'.".toString())
            if (!on.success) return on + [type: "rm-rule", originalRuleId: savedId,
                note: "The settings in the backup were not restored. Repeat the restore; if it then says the room is on already, turn it off with hub_set_native_app(operation:'config', args:{roomId:${room}, config:{enabled:false}}) first.".toString()]
            ruleId = on.appId.toString().toInteger()
            // The first render of a new room app's page writes its defaults, over anything saved before it.
            try { _rmFetchConfigJson(ruleId) }
            catch (Exception unread) {
                return [success: false, partial: true, type: "rm-rule", ruleId: ruleId, originalRuleId: savedId, error: "Room Occupancy Lighting is on again in room ${room}, as app ${ruleId}, but its page could not be read, so its settings were not restored: ${unread.message}".toString(),
                    note: "Turn it off again with hub_set_native_app(operation:'config', args:{roomId:${room}, config:{enabled:false}}) and repeat the restore.".toString()]
            }
        } else {
            def savedParent = snapshot?.configJson?.app?.parentAppId
            Map parent = _discoverParentAppId(parentType, savedParent?.toString()?.isLong() ? savedParent.toString().toLong() : 0L)
            Integer parentId = parent.id
            // Takes back a parent this restore added; returns what to tell the caller.
            Closure unparent = { ignored ->
                String left = parent.added ? _naRemoveUnfinished(parentId as Long) : null
                left ? " Its new parent app ${parentId} could not be removed: ${left}".toString() : ''
            }
            if (parent.refused) return [success: false, type: "rm-rule", originalRuleId: savedId,
                error: "The hub did not install ${parentType}, which the restored app needs: ${parent.refused}${unparent(null)}".toString(), note: "Nothing was restored."]
            _requireUnprotectedAppMutation(parentId, "restore a child app under")
            try { ruleId = _rmCreateChildApp(parentId, "hubitat", savedTypeName ?: "Rule-5.1") }
            catch (Exception e) { throw new IllegalArgumentException("Restore failed creating ${savedTypeName ?: savedAppType}: ${e.message}${unparent(null)}".toString(), e) }
            if (parent.added) newParentId = parentId
            try {
                def firstPage = _rmFetchConfigJson(ruleId)
                def firstSchema = _rmCollectInputSchema(firstPage?.configPage)
                def seedBody = _rmBuildSettingsBody(ruleId, [origLabel: savedLabel ?: "restored-app-${savedId}"], firstSchema)
                hubInternalPostForm("/installedapp/update/json", seedBody)
            } catch (Exception e) {
                String reason = "Restore failed during app recreate (${savedTypeName ?: savedAppType}): ${e.message}".toString()
                String left = _naRemoveUnfinished(ruleId as Long)
                // A parent this restore added stays while its child does.
                if (left) return [success: false, partial: true, type: "rm-rule", ruleId: ruleId, originalRuleId: savedId,
                    error: "${reason}. The unfinished app ${ruleId} could not be removed: ${left}".toString(),
                    note: "Delete app ${ruleId} with hub_delete_native_app before restoring again.${newParentId ? " Its new parent app ${newParentId} was kept." : ''}".toString()] + (newParentId ? [newParentAppId: newParentId] : [:])
                throw new IllegalArgumentException("${reason}${unparent(null)}".toString())
            }
        }

        // Schema sourcing: configPage covers only the main page, but classic
        // apps (especially RM) keep most device pickers on sub-pages whose
        // schema isn't in the main configPage. Without their type+multiple
        // metadata, _rmBuildSettingsBody can't emit the .multiple=true
        // sidecar — exactly the poisoning we're trying to avoid. Supplement
        // from the snapshotted statusJson.appSettings, which carries the
        // live marshal flags for every setting regardless of which page
        // declared it. Page-derived entries take precedence (they include
        // `required` and other UI-only metadata) so this is additive only.
        def savedSchema = _rmCollectInputSchema(snapshot?.configJson?.configPage) ?: [:]
        snapshot?.statusJson?.appSettings?.each { s ->
            def n = s?.name?.toString()
            if (n && !savedSchema.containsKey(n)) {
                savedSchema.put(n, [
                    name: n,
                    type: s?.type?.toString(),
                    multiple: s?.multiple == true
                ])
            }
        }
        // Two steps that fail differently: a rejected replay leaves the rule as it was (nothing is
        // committed on a 4xx/5xx), while a failed closing Done after a committed replay leaves the
        // restored settings in place with subscriptions not yet rebuilt. Name the step, and log it --
        // a caller reading only the envelope could not tell the two apart (seen live: a 500 on rule 37).
        // A button input has no persisted value: RM keeps its row buttons (edit/insert/cut/disable, and
        // the bare "1"/"2"/"3" condition-row buttons) in settings with an empty value, and replaying
        // those through the update endpoint is at best a no-op and at worst a press. The replay of one
        // such snapshot answered 500 on a live 2.5.1.177 hub; the same shapes replay cleanly without
        // the button rows. Replay only value-bearing inputs.
        def replaySettings = savedSettings.findAll { k, v -> savedSchema.get(k.toString())?.type != "button" }
        def skippedButtons = (savedSettings.keySet() - replaySettings.keySet()).collect { it.toString() }.sort()
        // A device picker is snapshotted as configure/json renders it, an {id: label} map.
        // statusJson's deviceIdsForDeviceList (the id list the hub stores for the picker) is used when
        // the snapshot carries it; otherwise the map's keys are the id list.
        // An EMPTY id list is not authoritative (every sibling reader falls back on empty or absent):
        // trusting it would post an empty picker and report the key applied.
        def liveDeviceIds = [:]
        snapshot?.statusJson?.appSettings?.each { st ->
            def n = st?.name?.toString()
            if (n && st?.deviceIdsForDeviceList instanceof List && st.deviceIdsForDeviceList) liveDeviceIds.put(n, st.deviceIdsForDeviceList)
        }
        def skippedMaps = []
        // A device deleted since the backup must not go back into a picker: RM's pages then dereference
        // a null device and stop rendering (seen live on fw 2.5.2.129).
        def deviceGone = [:]
        def skippedDevices = []
        replaySettings = replaySettings.collectEntries { k, v ->
            String key = k.toString()
            boolean isPicker = _isDevicePickerType(savedSchema.get(key)?.type)
            if (!isPicker) {
                // A Map that is NOT a device picker cannot be replayed through the settings endpoint as
                // its keys; rewriting it silently would be a value change reported as applied.
                if (v instanceof Map) { skippedMaps << key; return [:] }
                return [(key): v]
            }
            def ids = liveDeviceIds.containsKey(key) ? liveDeviceIds.get(key) : _devicePickerIds(v)
            if (ids instanceof List) {
                ids = ids.collect { it?.toString() }
                def gone = ids.findAll { _rmDeviceGone(it, deviceGone) }
                if (gone) {
                    skippedDevices << [key: key, ids: gone]
                    ids = ids - gone
                    if (!ids) return [:]
                }
            }
            return [(key): ids]
        }
        boolean isRm = savedAppType == "rule_machine"
        Map own = !exists && isRm ? _rmOwnIdSettings((snapshot?.statusJson?.appSettings ?: []) as List, [(savedId.toString()): ruleId]) : [:]
        own = own.findAll { key, value -> replaySettings.containsKey(key) }
        replaySettings.putAll(own)
        def settingsCleared = []
        def clearMiss = null
        def commitMiss = null
        Map finished = null
        String step = "settings replay"
        try {
            _rmUpdateAppSettings(ruleId, replaySettings, savedSchema)
            if ((exists || roomApp) && !isRm) {
                // A replay writes back only the backup's keys; a key the app gained later would stay and
                // mix with the restored values. A room app just turned on holds its page's defaults. Rule Machine's own removal handles its rows (reconcile below).
                try { settingsCleared = _rmClearSettingsNotInBackup(ruleId, savedSettings, _rmRedactedSettings(snapshot)) } catch (Exception clearExc) {
                    mcpLog("warn", "rm-native", "restore of app ${ruleId}: emptying settings the backup did not have failed (${clearExc.message})")
                    clearMiss = clearExc.message ?: clearExc.toString()
                }
            }
            // The app's page Done runs its update, as the browser's Done does for every app type.
            step = "the closing Done"
            finished = isRm ? _rmSubmitMainPageDone(ruleId) : _rmFinishAppRestore(ruleId, snapshot)
            if (isRm ? finished?.done != true : finished.reason) commitMiss = finished?.reason ?: "the page's Done did not commit"
        } catch (Exception e) {
            mcpLog("error", "rm-native", "restore of rule ${ruleId} from ${fileName} failed during ${step}: ${e.message}")
            // Rule Machine rules take their form through hub_set_rule; every other app through hub_set_native_app.
            boolean ruleForm = savedAppType in ['rule_machine', 'button_rule']
            String formCall = ruleForm ? "hub_set_rule(operation:\"form\", ruleId:${ruleId}" : "hub_set_native_app(operation:\"form\", appId:${ruleId}"
            return [
                success: false,
                type: "rm-rule",
                ruleId: ruleId,
                originalRuleId: savedId,
                failedStep: step,
                restoredVia: "settingsReplay",
                nativeImportSkipped: nativeSkipped,
                error: "Restore applied partially; failed during ${step}: ${e.message}",
                note: (step == "settings replay"
                    ? "Rule ${ruleId} exists but may have incomplete settings. Inspect with hub_get_app_config(appId=${ruleId}) and compare against hub_get_backup(backupKey) before retrying."
                    : "The settings were replayed but the app's Done did not run, so its subscriptions may still reflect the pre-restore state: press Done in the app, or run ${formCall}, args:{steps:[{kind:\"open\"},{kind:\"submit\",expectPage:\"<returned page>\",activate:\"_action_update|Done|\"}]}, confirm:true).").toString()
            ] + (newParentId != null ? [newParentAppId: newParentId] : [:])
        }

        // A skipped BUTTON is nothing lost -- a button input holds no state. A skipped MAP is saved
        // state this restore did not put back, so the envelope says partial: a caller that reads
        // success:true and stops would leave the rule short of its snapshot without being told.
        def out = [
            success: true,
            type: "rm-rule",
            ruleId: ruleId,
            originalRuleId: savedId,
            recreated: !exists,
            restoredVia: "settingsReplay",
            backupFile: fileName,
            settingsApplied: replaySettings.keySet().toList(),
            settingsSkipped: skippedButtons.collect { key -> [key: key, reason: "button input excluded from replay"] }
                + skippedMaps.collect { key -> [key: key, reason: "map value without a device-picker schema; not replayable through the settings endpoint"] }
                + skippedDevices.collect { sd -> [key: sd.key, reason: "device(s) ${sd.ids.join(', ')} no longer exist on the hub; left out of the replay".toString()] },
            note: exists ? "Settings restored in place." : "${isRm ? 'Rule' : 'App'} was deleted; recreated with new id ${ruleId} and replayed settings."
        ]
        if (newParentId != null) {
            out.newParentAppId = newParentId
            out.note = "${out.note} Its parent ${parentType} was gone too, so the hub has a new one, app ${newParentId}.".toString()
        }
        _rmReportOwnId(out, [settings: own.keySet().toList()], savedId)
        if (!isRm && finished.restored) out.note = "${out.note} Put back from the backup: ${finished.restored.join(' and ')}.".toString()
        if (!isRm && finished.pause) {
            out.partial = true
            out.note = "${out.note} ${finished.pause}".toString()
        }
        List lostChildren = !exists && snapshot?.configJson?.childApps instanceof List ? snapshot.configJson.childApps : []
        if (lostChildren) {
            out.partial = true
            out.note = "${out.note} The app had child apps, which were not restored: ${_naRowNames(lostChildren)}. Restore each from a backup of its own (hub_list_backups) or create it again.".toString()
        }
        if (!exists) _rmNoteLostDevices(out, snapshot)
        if (settingsCleared) {
            out.settingsCleared = settingsCleared
            out.note = "${out.note} Settings the app gained after the backup were emptied: ${settingsCleared.join(', ')}.".toString()
        }
        if (clearMiss) {
            out.partial = true
            out.note = "${out.note} Settings the app gained after the backup could not be emptied (${clearMiss}); compare hub_get_app_config(appId=${ruleId}, includeSettings=true) with hub_get_backup.".toString()
        }
        if (commitMiss) {
            out.success = false
            out.partial = true
            out.error = "Settings were replayed, but the app's closing Done did not commit: ${commitMiss}".toString()
            out.note = "${out.note} Open the app and click Done so its subscriptions match the restored settings.".toString()
        }
        if (!isRm && finished.left) {
            out.putAll([success: false, partial: true])
            out.error = [out.error, "Not put back from the backup: ${finished.left.join(' and ')}."].findAll { it }.join(" ").toString()
            out.note = "${out.note} Set what was not put back on the app's page with hub_set_native_app.".toString()
        }
        if ((!exists || nativeSkipped) && !isRm && !roomApp) {
            out.partial = true
            out.note = "${out.note} Only its settings were replayed: what the app keeps outside them, such as the light levels of a Room Lights app, is not back. Check the app's page.".toString()
        }
        if (nativeSkipped) {
            out.nativeImportSkipped = nativeSkipped
            out.note = "${out.note} The hub's export in the backup was not used: ${nativeSkipped}.".toString()
        }
        if (skippedDevices) {
            out.partial = true
            out.note = "${out.note} Device(s) deleted since the backup were left out: ${skippedDevices.collect { "${it.key} (${it.ids.join(', ')})" }.join(', ')}. Pick replacements using the native device choices returned by ${isRm ? 'hub_set_rule if the rule' : 'hub_set_native_app if the app'} needs them.".toString()
        }
        if (skippedMaps) {
            out.partial = true
            out.note = "${out.note} ${skippedMaps.size()} saved setting(s) could NOT be replayed (see settingsSkipped): ${skippedMaps.join(', ')}. Inspect with hub_get_app_config(appId=${ruleId}) and set them by hand if the rule needs them.".toString()
        }
        // A Required Expression lives in RM app state, which the settings replay cannot write: bring it
        // back to the snapshot's expression explicitly, and never report success over a missing gate.
        // Both live in Rule Machine's own app state; other app types have neither.
        def reOutcome = [:]
        def structure = [:]
        if (isRm) {
            try {
                reOutcome = _rmRestoreRequiredExpression(ruleId, snapshot)
            } catch (Exception reExc) {
                reOutcome = [requiredExpressionRestored: false, requiredExpressionError: reExc.message ?: reExc.toString()]
            }
            try {
                structure = _rmReconcileRuleStructure(ruleId, snapshot)
            } catch (Exception stExc) {
                structure = [structureRestored: false, structureError: stExc.message ?: stExc.toString()]
            }
        }
        if (reOutcome) out.putAll(reOutcome)
        if (structure) out.putAll(structure)
        def hint = out.remove('blockHint')
        if (hint) out.note = "${out.note} ${hint}".toString()
        _rmReportPasswords(out, snapshot, ruleId as Integer)
        if (out.leftoverConditionIds && structure?.removedConditionIds) {
            def gone = (structure.removedConditionIds as List)*.toString()
            out.leftoverConditionIds = (out.leftoverConditionIds as List).findAll { !gone.contains(it.toString()) }
            if (!out.leftoverConditionIds) out.remove("leftoverConditionIds")
        }
        if (structure?.structureRestored == false) {
            out.success = false
            out.partial = true
            out.error = "Settings were restored, but the rule's triggers/actions do not match the backup: ${structure.structureError}".toString()
            out.note = "${out.note} Triggers and actions live in Rule Machine state, which a settings replay cannot rebuild -- rebuild the missing structures with hub_set_rule trigger/action changes, checking hub_get_app_config(appId=${ruleId}) against hub_get_backup.".toString()
        } else if (structure?.removedTriggers || structure?.removedActions || structure?.removedConditionIds) {
            out.note = "${out.note} Removed what the backup did not have (triggers ${structure.removedTriggers ?: []}, actions ${structure.removedActions ?: []}, conditions ${structure.removedConditionIds ?: []}).".toString()
        }
        if (reOutcome?.requiredExpressionRestored == false) {
            out.success = false
            out.partial = true
            out.error = [out.error, "Settings were restored, but the rule's Required Expression does not match the backup: ${reOutcome.requiredExpressionError}"].findAll { it }.join(" ").toString()
            out.note = "${out.note} The Required Expression was NOT restored -- inspect it with hub_get_app_config(appId=${ruleId}) and rebuild it with hub_set_rule required tokens.".toString()
        } else if (reOutcome?.requiredExpressionRemoved == true) {
            out.note = "${out.note} The backup had no Required Expression, so the rule's expression was removed.".toString()
        } else if (reOutcome?.requiredExpressionRestored == true) {
            out.note = "${out.note} Required Expression confirmed to match the backup.".toString()
        }
        // A replay does not write the run state: a recreated rule runs, and one restored in place keeps its current state.
        if (isRm) {
            [stop: "stopped", pause: "paused"].each { String action, String flag ->
                if (!_rmSnapshotFlag(snapshot, flag)) return
                def r
                try { r = action == "stop" ? _rmToggleStopped(ruleId as Integer, action) : _rmTogglePaused(ruleId as Integer, action) } catch (Exception e) { r = [success: false, error: e.message ?: e.toString()] }
                if (r?.success == true) return
                mcpLog("warn", "rm-native", "Restore of rule ${savedId}: could not ${action} rule ${ruleId} (${r?.error})")
                out.success = false
                out.partial = true
                out.error = [out.error, "The rule was ${flag} when it was backed up, and rule ${ruleId} could not be ${flag}: ${r?.error}"].findAll { it }.join(" ").toString()
                out.note = "${out.note} Rule ${ruleId} may be running: ${action} it now with hub_call_rule(action='${action}').${exists ? '' : ' Do not repeat the restore, which would create another copy.'}".toString()
            }
        }
        // Last: a disabled app's pages cannot be driven, and the steps above drive them.
        if (!exists) _rmDisableRestored(out, snapshot, " Do not repeat the restore, which would create another copy.")
        return _rmUnfinishedNoted(out, openBlocks)
    }.call(null)
}

private void _rmNoteLostDevices(Map out, Map snapshot) {
    List lost = snapshot?.configJson?.childDevices instanceof List ? snapshot.configJson.childDevices : []
    if (lost) out.note = "${out.note} The app, or an app under it, had child devices: ${_naRowNames(lost)}. A device made again has a new id, so rules, dashboards and apps that used the old one need it picked again.".toString()
}

// Disables the app a restore made again when the backed-up one was disabled.
private void _rmDisableRestored(Map out, Map snapshot, String warning) {
    { wrapped ->
        if (snapshot?.configJson?.app?.disabled != true) return
        Map off
        try { off = toolSetAppDisabled([appId: out.ruleId, disabled: true]) as Map } catch (Exception failed) { off = [error: failed.message ?: failed.toString()] }
        if (off?.success == true) out.note = "${out.note ? out.note + ' ' : ''}It was disabled when it was backed up, so it is disabled again.".toString()
        else {
            out.putAll([success: false, partial: true])
            out.error = [out.error, "App ${out.ruleId} was restored, but it was disabled when it was backed up and could not be disabled: ${off?.error}"].findAll { it }.join(" ").toString()
            out.note = "${out.note ? out.note + ' ' : ''}App ${out.ruleId} may be enabled: disable it with hub_set_app_disabled(appId=${out.ruleId}, disabled=true).${warning}".toString()
        }
    }.call(null)
}

// Whether a flag (stopped, paused) was set on the backed-up rule, from the App Status state its snapshot holds.
private boolean _rmSnapshotFlag(Map snapshot, String name) { _appStateFlag(_rmStateValue(snapshot?.statusJson, name)) == true }

// One value of an app's state from its App Status page, or null.
def _rmStateValue(status, String name) {
    def state = status?.appState
    state instanceof Map ? state.get(name) : state instanceof List ? state.find { it instanceof Map && it.name == name }?.value : null
}

// Empty every non-button setting the app has that the backup does not, through the same update
// endpoint as the replay (an emptied setting reads as unset; the hub keeps no way to delete one).
// keep names settings to leave alone (the passwords a snapshot redacts). Returns the keys emptied.
List _rmClearSettingsNotInBackup(Integer appId, Map savedSettings, Collection keep = []) {
    def status = _rmFetchStatusJson(appId)
    if (!(status?.appSettings instanceof List)) return []
    def saved = (savedSettings.keySet().collect { it.toString() } + keep.collect { it.toString() }) as Set
    def extra = (status.appSettings as List).findAll { rec ->
        def n = rec?.name?.toString()
        // A device picker reports its devices in deviceIdsForDeviceList, with a null value.
        boolean hasValue = (rec?.value != null && rec?.value != "") ||
            (rec?.deviceIdsForDeviceList instanceof List && !(rec.deviceIdsForDeviceList as List).isEmpty())
        n && !saved.contains(n) && rec?.type?.toString() != "button" && hasValue
    }
    if (!extra) return []
    def body = [id: appId.toString()]
    extra.each { rec ->
        def n = rec.name.toString()
        body["settings[${n}]".toString()] = ""
        if (rec.type) body["${n}.type".toString()] = rec.type.toString()
        body["${n}.multiple".toString()] = (rec.multiple == true).toString()
    }
    _rmPostSettings(appId, body)
    return extra.collect { it.name.toString() }.sort()
}

// True only when the hub positively says the device is gone (404 or an empty object). An empty or
// unreadable answer keeps the id: dropping a live device from a restore is worse than keeping it.
private boolean _rmDeviceGone(String id, Map cache, Map names = null) {
    if (!id) return false
    if (cache.containsKey(id)) return cache.get(id) as boolean
    boolean gone = false
    try {
        def txt = hubInternalGet("/device/fullJson/${id}")
        if (txt) {
            def parsed = new groovy.json.JsonSlurper().parseText(txt)
            gone = (parsed instanceof Map) && parsed.isEmpty()
            if (parsed instanceof Map && parsed.device instanceof Map) names?.put(id, parsed.device.label ?: parsed.device.name)
        }
    } catch (Exception e) {
        // Without a status, only the hub's own "status code: 404 ... Not Found" wording counts.
        Integer status = _httpStatusOf(e)
        def msg = e.message ?: ""
        gone = (status != null) ? status == 404 : (msg ==~ /(?s).*status code:? 404\b.*/ && msg.contains("Not Found"))
    }
    cache.put(id, gone)
    return gone
}

def _getAllToolDefinitions_partAppCloner() {
    return [
        [
            name: "hub_clone_native_app",
            description: """Clone a classic native automation app (RM rule, Room Lighting, Button Controller, Basic Rule, Notifier, etc.; a Button Rule only through its Button Controller) with the hub's own export and import, then edit RM rules with hub_set_rule and other classic apps with hub_set_native_app.[[FLAT_TRIM]] A lower-overhead alternative to rebuilding via the wizard: clone an existing rule that has the shape you want. Preserves the full rule shape (conditions, expressions, IF/THEN/ELSE structure).[[/FLAT_TRIM]] Returns newAppId, and childAppIds when it has child apps. Requires the Write master + confirm=true (+ a recent backup).""",
            inputSchema: [
                type: "object",
                properties: [
                    appId: [type: "integer", description: "Installed-app ID of the app to clone."],
                    newName: [type: "string", description: "Label for the new cloned app.[[FLAT_TRIM]] If omitted, the clone keeps the source's name, and Rule Machine shows its status tag, such as (Paused), once.[[/FLAT_TRIM]]"],
                    stageDisabled: [type: "boolean", description: "true = disable the new app and every descendant right after the clone. Without it, a copy of an active or stopped rule runs[[FLAT_TRIM]], and a copied Button Controller's rules react to live button events. Re-enable with hub_set_app_disabled(disabled=false)[[/FLAT_TRIM]]."],
                    confirm: [type: "boolean", description: "Must be true."]
                ],
                required: ["appId", "confirm"]
            ]
        ],
        [
            name: "hub_export_native_app",
            description: """Export a classic native automation app (a Button Rule only through its Button Controller) to its canonical JSON shape with the hub's own export, for hub_import_native_app.[[FLAT_TRIM]] The exported JSON is the same format Hubitat's UI 'Export' button produces. Use for: (1) backup before risky edits, (2) edit-as-text workflows that materialize the rule, mutate the JSON, and re-import as a new rule, (3) a copy for another hub, which needs the same devices under the same ids.[[/FLAT_TRIM]] Pass saveAs to also write the JSON to the hub's File Manager[[FLAT_TRIM]] (e.g. for HPM-style distribution)[[/FLAT_TRIM]]. Requires the Write master (no confirm/backup required).""",
            inputSchema: [
                type: "object",
                properties: [
                    appId: [type: "integer", description: "Installed-app ID of the app to export."],
                    saveAs: [type: "string", description: "Optional File Manager filename (.json or .txt). When provided, the export is also written to /local/<saveAs>."]
                ],
                required: ["appId"]
            ]
        ],
        [
            name: "hub_import_native_app",
            description: """Create a new rule/app from a previously-exported JSON with the hub's own import.[[FLAT_TRIM]] Pair with hub_export_native_app for round-trip edits or backup/restore workflows.[[/FLAT_TRIM]] Pass jsonContent (the exported JSON string) OR fromFile (a File Manager filename written by hub_export_native_app). The hub places the app itself: under the installed parent app of its type, or under a new parent it creates. Every device the export names must exist on this hub under the same id, and devicesDiffer names those with another name here. Returns newAppId, and childAppIds when it has child apps.[[FLAT_TRIM]] A Button Rule's own file is refused: import its Button Controller's.[[/FLAT_TRIM]] Requires the Write master + confirm=true (+ a recent backup).""",
            inputSchema: [
                type: "object",
                properties: [
                    jsonContent: [type: "string", description: "The exported JSON content. Either jsonContent or fromFile is required."],
                    fromFile: [type: "string", description: "File Manager filename to read the JSON from."],
                    newName: [type: "string", description: "Label for the imported app.[[FLAT_TRIM]] If omitted, the import keeps the original's name, and Rule Machine shows its status tag, such as (Paused), once.[[/FLAT_TRIM]]"],
                    stageDisabled: [type: "boolean", description: "true = disable the new app and every descendant right after the import. Without it, a copy of an active or stopped rule runs[[FLAT_TRIM]], and a copied Button Controller's rules react to live button events. Re-enable with hub_set_app_disabled(disabled=false)[[/FLAT_TRIM]]."],
                    confirm: [type: "boolean", description: "Must be true."]
                ],
                // jsonContent or fromFile: checked at runtime, because clients reject a top-level anyOf.
                required: ["confirm"]
            ]
        ],
    ]
}

def _idempotentWriteToolNames_partAppCloner() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Native rules / classic apps
        "hub_export_native_app"
    ]
}

def _toolDisplayMeta_partAppCloner() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        hub_clone_native_app: [title: "Clone Native App", summary: "Clone an existing classic app."],
        hub_export_native_app: [title: "Export Native App", summary: "Export a classic app to JSON, optionally saving it to the File Manager."],
        hub_import_native_app: [title: "Import Native App", summary: "Import previously exported app JSON as a new instance."]
    ]
}

// One slice of a clone or import: the first creates the copy, the later ones disable it app by app.
private Map _mrtrAppClonerSlice(String op, Map rec, Map outerArgs) {
    // Deep copy: the staging phase appends to the checkpoint's own lists, and a
    // shallow copy would land those appends in the shared requestState record
    // before the slice decides what to store.
    Map cp = (rec.checkpoint instanceof Map) ? _mrtrCopyMap(rec.checkpoint as Map) : null
    if (cp != null) return _mrtrAppClonerStageSlice(cp, op)
    Map args = _mrtrLeafArguments(rec.outerTool?.toString(), rec.leafTool?.toString(), outerArgs) as Map
    Map result = _appClonerCopy(op, args)
    List family = result.remove('family') as List
    if (args.stageDisabled != true || !family) return result
    _mrtrControl("${op}_native_app".toString(), [phase: "stage_disable", newAppId: result.newAppId, stageTargets: family,
        stageFailures: [], stagedDisabled: [], baseResult: result])
}

private Map _mrtrAppClonerStageSlice(Map cp, String operationLabel) {
    List targets = (cp.stageTargets instanceof List) ? cp.stageTargets as List : []
    List staged = (cp.stagedDisabled instanceof List) ? cp.stagedDisabled as List : []
    List failures = (cp.stageFailures instanceof List) ? cp.stageFailures as List : []
    Map outcome = _appClonerDisableTargets(targets, now(), staged, failures)
    List remaining = outcome.remaining
    if (remaining) {
        cp.stageTargets = remaining
        cp.stagedDisabled = staged
        cp.stageFailures = failures
        return _mrtrControl("${operationLabel}_native_app".toString(), cp)
    }
    def result = (cp.baseResult instanceof Map) ? ([:] + cp.baseResult) : [:]
    _appClonerFinishStaging(result, cp.newAppId as Integer, outcome)
    return result
}
