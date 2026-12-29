library(name: "McpAppClonerLib", namespace: "mcp", author: "kingpanther13", description: "Native-app cloner tool implementations (hub_clone_native_app/hub_export_native_app/hub_import_native_app) plus the backup-restore primitive built on them for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// A failed cloner call as its tool returns it. sent: the import had been sent, so it may have made an app.
private Map _appClonerFailed(Exception e, boolean sent = false) {
    return { wrapped ->
        Map failed = [success: false, error: e.message ?: e.toString()]
        sent ? failed + [partial: true, outcomeUnknown: true, note: "The import was sent, so a new app may exist, enabled even if stageDisabled was asked for. Look for it with hub_list_apps(scope='instances') before calling again: another call would make another copy."] :
            failed + [note: "No app was created or changed. Call again. If it fails the same way, open the app in the Hubitat UI and try Export/Import/Clone there."]
    }.call(null)
}

// Opens a cloner copy for the app: its ids and URLs, or _appClonerFailed's fields. neededButton: refuse when its main
// page does not offer that button.
private Map _appClonerInit(Integer sourceAppId, String neededButton = null) {
    Integer clonerId = null
    def page = null
    Map opened
    try {
        opened = { wrapped ->
            def resp
            try {
                resp = hubInternalGetRaw("/installedapp/sysAppApi/appCloner/app/${sourceAppId}")
            } catch (Exception e) {
                throw new IllegalStateException("appCloner entry failed for source ${sourceAppId}: ${e.message}. The source app may not exist or appCloner may be unavailable.")
            }
            def loc = resp?.location
            if (!loc) {
                throw new IllegalStateException("appCloner entry returned no Location header for source ${sourceAppId} (status=${resp?.status})")
            }
            def m = (loc =~ /\/apps\/api\/(\d+)/)
            clonerId = m.find() ? (m[0][1] as Integer) : null
            if (clonerId == null) {
                throw new IllegalStateException("Unexpected appCloner Location: ${loc}")
            }
            // Cloner state machine validates `referrer`/`url` against the session that
            // opened the cloner. Use the running hub's IP — hardcoding fails for any
            // other deployment. Falls back to 127.0.0.1 (the loopback the parent app
            // already uses for hubInternal* calls) if location.hub.localIP is null.
            String hubIp = null
            try { hubIp = location?.hub?.localIP?.toString() } catch (Exception ignored) { /* fall through */ }
            if (!hubIp) hubIp = "127.0.0.1"
            String sourceContextUrl = loc.startsWith("http") ? loc : "http://${hubIp}${loc}"
            String configUrl = "http://${hubIp}/installedapp/configure/${clonerId}/main".toString()
            // CRITICAL: follow the redirect target. It is what tells the cloner which
            // app it was opened for (its state `id`). Without this GET, the cloner
            // accepts our form POSTs but never knows what rule to clone, so
            // cloneRuleButton/importNow clicks register but no new rule appears.
            // The Location is OAuth-token-protected (/apps/api/<clonerId>/app/<sourceId>
            // ?access_token=...) — split path + query so HTTPBuilder doesn't URL-encode
            // the `?` and break the access_token lookup.
            def relPath = loc.replaceFirst(/^https?:\/\/[^\/]+/, '')
            def parts = relPath.split(/\?/, 2)
            def query = [:]
            if (parts.length > 1) {
                parts[1].split('&').each { kv ->
                    def eq = kv.indexOf('=')
                    if (eq > 0) query[kv.substring(0, eq)] = kv.substring(eq + 1)
                }
            }
            try {
                hubInternalGet(parts[0], query)
            } catch (Exception followErr) {
                throw new IllegalStateException("appCloner source-context render failed for source ${sourceAppId} (cloner ${clonerId}): ${followErr.message}. Without this step the cloner never learns its source app and subsequent clicks silently produce no rule.")
            }
            def seeded = _awaitHubState(8) {
                _rmFetchStatusJson(clonerId).appState?.find { it?.name?.toString() == "id" }?.value?.toString() == sourceAppId.toString()
            }
            if (!seeded) {
                throw new IllegalStateException("appCloner ${clonerId} did not open for source ${sourceAppId}: its app status never showed that app.")
            }
            // Mimic browser flow: fetch the configPage JSON before any settings POSTs.
            // Without this, file-text widgets (`settings[ruleUpload]`) silently drop
            // their values — the cloner accepts the POST (200, ruleUpload key
            // registered) but stores null. Required for hub_import_native_app.
            try {
                page = _appClonerPage(hubInternalGet("/installedapp/configure/json/${clonerId}/main", [:]))
            } catch (Exception primeErr) {
                throw new IllegalStateException("appCloner configPage prime failed for cloner ${clonerId}: ${primeErr.message}. Without this step settings[ruleUpload] writes are silently dropped on the import path.")
            }
            return [clonerAppId: clonerId, referrer: sourceContextUrl, configUrl: configUrl]
        }.call(null)
    } catch (Exception e) {
        // Callers get the copy's id only from a normal return, so it is removed here.
        _appClonerCleanup(clonerId)
        return _appClonerFailed(e)
    }
    // The hub answers a click on a button its page does not offer: a Button Rule's copy lands under a new parentless
    // controller, and a parent app's export is empty.
    if (neededButton && !_appClonerPageInput(page as Map, neededButton)) {
        _appClonerCleanup(clonerId)
        throw new IllegalArgumentException({ wrapped ->
            List says = page.sections.collect { stripAppConfigHtml(it.title ?: "") } + [_appClonerPageText(page as Map)]
            // A parent app's page has a picker of its child apps in the button's place.
            "The App Cloner offers no ${neededButton - 'RuleButton'} button for app ${sourceAppId}, so nothing was done. Its page says: ${says.findAll { it }.join('. ')}." +
                (_appClonerPageInput(page as Map, neededButton - 'Button') ? " Pass one of its child apps instead." : "")
        }.call(null).toString())
    }
    return opened
}

private Map _appClonerSubmitForm(Integer clonerAppId, String currentPage, String formState, String referrer, String configUrl, Map extras = null) {
    // Build a form-refresh body that mirrors the Hubitat UI's POST shape
    // for the cloner's current rendering state. Each formState corresponds
    // to a distinct view the cloner can render at /main:
    //   "source"        — initial source-context view (3 buttons)
    //   "confirmation"  — after cloneRuleButton: "Clone..." + Cancel
    //   "importRule"    — after navigation: name editor + importNow button
    //   "fileName"      — after exportRuleButton, when the label holds an apostrophe: file-name prompt
    // Each POST must emit the input triplets matching the rendered view —
    // sending the WRONG view's fields stalls the state machine silently.
    def pageBreadcrumbs = currentPage == "main" ? "[]" : '["main"]'
    def body = [
        formAction: "update",
        id: clonerAppId.toString(),
        version: "1",
        appTypeId: "",
        appTypeName: "",
        currentPage: currentPage,
        pageBreadcrumbs: pageBreadcrumbs,
        // The cloner state machine validates that subsequent form POSTs
        // come from the source-authorized session. The UI's referrer is the
        // OAuth-tokened source-context URL (.../apps/api/<cloner>/app/
        // <source>?access_token=...); without it the cloner silently rejects
        // state transitions. Captured during _appClonerInit.
        referrer: referrer ?: "",
        url: configUrl ?: "",
        _cancellable: "false"
    ]
    switch (formState) {
        case "source":
            body["exportRuleButton.type"] = "button"
            body["exportRuleButton.multiple"] = "false"
            body["settings[exportRuleButton]"] = ""
            body["ruleUpload.type"] = "file-text"
            body["ruleUpload.multiple"] = "false"
            body["settings[ruleUpload]"] = ""
            body["cloneRuleButton.type"] = "button"
            body["cloneRuleButton.multiple"] = "false"
            body["settings[cloneRuleButton]"] = ""
            break
        case "confirmation":
            body["cancelUpload.type"] = "button"
            body["cancelUpload.multiple"] = "false"
            body["settings[cancelUpload]"] = ""
            break
        case "importRule":
            // importRule fields are dynamic per source — caller passes them via extras
            break
        default:
            break
    }
    if (extras) body.putAll(extras)
    // A navigation submit (an _action_* marker) is one the UI validates first: refuse it where the
    // cloner's own page would, with the values this POST is about to send overlaid on its current ones.
    if (extras?.keySet()?.any { it.toString().startsWith("_action_") }) {
        def navCfg = null
        try { navCfg = _rmFetchConfigJson(clonerAppId, currentPage) } catch (Exception readExc) {
            // An unreadable page cannot be checked; the cloner's own flow verifies the transition.
            mcpLog("debug", "rm-native", "appCloner: page read for the navigation check on ${currentPage} failed (${readExc.message}); submitting unchecked")
        }
        if (navCfg?.configPage instanceof Map) {
            def navValues = (navCfg.settings instanceof Map) ? new LinkedHashMap(navCfg.settings as Map) : [:]
            extras.each { k, v ->
                def m = (k.toString() =~ /^settings\[(.+)\]$/)
                if (m.find()) navValues.put(m[0][1], v)
            }
            def navSchema = _rmCollectInputSchema(navCfg.configPage as Map)
            _requireUiNavigationValid(clonerAppId, "leaving cloner page '${currentPage}'".toString(), navSchema, navValues)
            // The page submits an unset input's defaultValue with the navigation; send what the check accepted.
            def defaults = navSchema.findAll { k, meta ->
                meta?.disabled != true && meta?.type != "button" && meta?.defaultValue != null && _uiValueIsEmpty(navValues.get(k), meta as Map)
            }.collectEntries { k, meta -> [(k): meta.defaultValue] }
            if (defaults) {
                def defaultBody = _rmBuildSettingsBody(clonerAppId, defaults, navSchema)
                defaultBody.remove("id")
                body.putAll(defaultBody)
            }
        }
    }
    // URL-encode manually — HTTPBuilder's Map auto-encoder mangles backslash
    // sequences inside form-urlencoded bodies, so JSON content with embedded
    // `\"` (e.g. canonical exports' multi-select enum encoding) loses its
    // escaping on the wire and the cloner silently rejects the upload.
    StringBuilder sb = new StringBuilder()
    boolean first = true
    body.each { k, v ->
        if (!first) sb.append('&')
        first = false
        sb.append(URLEncoder.encode(k.toString(), "UTF-8"))
        sb.append('=')
        sb.append(v == null ? "" : URLEncoder.encode(v.toString(), "UTF-8"))
    }
    def resp = hubInternalPostFormRaw("/installedapp/update/json", sb.toString())
    if (resp == null) {
        // Closure never ran -> network call produced no response. Don't coerce
        // to [:] (export's "no JSON content" error would point at the wrong
        // root cause). Bubble so callers see the real failure.
        throw new IllegalStateException("appCloner POST /installedapp/update/json returned no response (cloner ${clonerAppId}, currentPage=${currentPage}, formState=${formState}). Network call failed before delivering a status.")
    }
    return resp
}

private Integer _appClonerFindActionHrefIdx(Integer clonerAppId, String pageName, String targetActionName) {
    // Hubitat assigns action_href elements a numeric id at render time (0 and
    // 55 were both seen on the post-clone page, 55 on the post-upload one), and
    // the cloner's server-side dispatcher matches on the EXACT `<action>|<idx>` pair.
    // Fetch the page JSON and regex out the current id; without this the
    // navigate POST hits a no-op and the importNow click later fires on
    // the wrong page (silent failure — settings persist but no rule).
    def pn = pageName ?: "main"
    String body = null
    try {
        def resp = hubInternalGet("/installedapp/configure/json/${clonerAppId}/${pn}", [:])
        body = (resp instanceof Map) ? (resp.data?.toString()) : (resp?.toString())
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "appCloner: fetch state for href discovery failed: ${e.message}")
        return null
    }
    if (!body) return null
    def m = (body =~ /_action_href_name\|${java.util.regex.Pattern.quote(targetActionName)}\|(\d+)/)
    return m.find() ? (m[0][1] as Integer) : null
}

// Rule Machine's own name setting, which its label decorates with status tags the cloner would copy. Null for an
// app without one, so the cloner's default name stands.
private String _appClonerOrigLabel(settings) {
    def name = settings instanceof Map ? settings.origLabel : (settings instanceof List ? settings.find { it instanceof Map && it.name == 'origLabel' }?.value : null)
    return name ? name.toString() : null
}

// Runs the import the cloner holds: [newAppId: id], or the failure fields with the cloner's own reason.
private Map _appClonerCommitImportRule(Integer clonerAppId, Integer sourceAppId, String newName, String referrer, String configUrl, Integer parentAppId) {
    Map progress = [:]
    try { return _appClonerRunImport(clonerAppId, sourceAppId, newName, referrer, configUrl, parentAppId, progress) }
    catch (Exception e) { return _appClonerFailed(e, progress.sent == true) }
}

private Map _appClonerRunImport(Integer clonerAppId, Integer sourceAppId, String newName, String referrer, String configUrl, Integer parentAppId, Map progress) {
    // A closure, so its literals and calls count against its own class and not the app's.
    return { wrapped ->
        // Step 3: navigate /main → /main/importRule via _action_href_name. The
        // cloner is in either confirmation (post-clone) or restore-or-import
        // (post-upload) state — both expose an importRule action_href, at an
        // index only the page tells.
        // The link appears once the cloner has processed the click or parsed the
        // upload. Fail loudly if it never shows — the import path silently
        // no-ops when this idx is wrong (the very symptom we're fighting).
        Integer hrefIdx = null
        _awaitHubState(16) { (hrefIdx = _appClonerFindActionHrefIdx(clonerAppId, "main", "importRule")) != null }
        if (hrefIdx == null) {
            String says
            try { says = _appClonerPageText(_rmFetchConfigJson(clonerAppId, "main").configPage as Map) } catch (Exception e) { says = e.message }
            throw new IllegalStateException("The App Cloner's page did not offer the import within 4 seconds. ${says ? "It says: ${says}" : 'It gives no reason.'}".toString())
        }
        _appClonerSubmitForm(clonerAppId, "main", "confirmation", referrer, configUrl, [
            ("_action_href_name|importRule|${hrefIdx}".toString()): "",
            ("params_for_action_href_name|importRule|${hrefIdx}".toString()): ""
        ])
        _awaitHubState(4) { _rmCollectInputSchema(_rmFetchConfigJson(clonerAppId, "importRule").configPage as Map)?.containsKey("importNow") }

        // Step 4 (optional): override the cloner's default new-app label. The
        // setting name is dynamic per source: settings[newName<sourceId>].
        def newNameField = "settings[newName${sourceAppId}]".toString()
        def newNameTypeKey = "newName${sourceAppId}.type".toString()
        def newNameMultKey = "newName${sourceAppId}.multiple".toString()
        if (newName) {
            _appClonerSubmitForm(clonerAppId, "importRule", "importRule", referrer, configUrl, [
                (newNameField): newName,
                (newNameTypeKey): "text",
                (newNameMultKey): "false"
            ])
        }

        // Step 5: click importNow — fires the actual create. The button is
        // named `importNow` regardless of which path (clone vs import) brought
        // us here. The hub can drop the first click; the cloner's state holds
        // importNow from a click that took until the next render, which imports.
        def btnBody = [
            id: clonerAppId.toString(),
            name: "importNow",
            ("settings[importNow]".toString()): "clicked",
            ("importNow.type".toString()): "button"
        ]
        def finalExtras = [
            (newNameField): (newName ?: ""),
            (newNameTypeKey): "text",
            (newNameMultKey): "false",
            ("importNow.type".toString()): "button",
            ("importNow.multiple".toString()): "false",
            ("settings[importNow]".toString()): ""
        ]
        def clonerState = { name -> _rmFetchStatusJson(clonerAppId).appState?.find { it?.name == name }?.value }
        boolean clicked = false
        for (int attempt = 0; attempt < 2 && !clicked; attempt++) {
            def resp = hubInternalPostForm("/installedapp/btn", btnBody)
            if (resp?.status != null && resp.status >= 400) {
                throw new IllegalStateException("appCloner importNow click failed: status=${resp.status}")
            }
            clicked = _awaitHubState(3) { clonerState("importNow") }
        }
        if (!clicked) throw new IllegalStateException("appCloner ${clonerAppId} did not take the importNow click.")
        progress.sent = true
        // The form refresh the UI fires after the click. Only its reply shows why an import failed.
        def refresh = _appClonerSubmitForm(clonerAppId, "importRule", "importRule", referrer, configUrl, finalExtras)
        String reason = _appClonerPageText(_appClonerPage(refresh?.data))
        List ids = (_awaitHubState(reason ? 1 : 8) { clonerState("imported") } ? clonerState("importedAppIds") : null) ?: []
        // The ids hold the parent, the new app and its children, in any order. The state's importedAppId can name the parent.
        def newAppId = ids.find { getAppByAppId(it as Long)?.parentAppId?.toString() == parentAppId.toString() }
        if (newAppId != null) return [newAppId: newAppId as Integer]
        // An app this import made is newer than the cloner; an older id is an existing parent.
        List made = ids.findAll { (it as Integer) > clonerAppId }
        Map failed = [success: false, newAppId: null]
        if (made) {
            return failed + [partial: true, importedAppIds: made,
                error: "The hub created app(s) ${made.join(', ')}, but none of them under parent ${parentAppId}.".toString(),
                note: "Each is enabled unless stagedDisabled lists it. Check them with hub_get_app_config and delete the ones you do not want with hub_delete_native_app before calling again, which would create more."]
        }
        return failed + [error: "The App Cloner created no app${reason ? ": ${reason}" : ', and its page gives no reason.'}".toString(),
            note: "The hub reports no new app. Correct the cause, then call again."]
    }.call(null)
}

// The configPage of a configure page's JSON, or null.
private Map _appClonerPage(responseBody) {
    try { return responseBody ? new groovy.json.JsonSlurper().parseText(responseBody.toString()).configPage as Map : null }
    catch (Exception ignored) { return null }
}

// What a configure page's paragraphs say; scripts and markup are left out.
private String _appClonerPageText(Map page) {
    return { wrapped ->
        page?.sections?.collectMany { it.body ?: [] }?.findAll { it.element == "paragraph" }
            ?.collect { stripAppConfigHtml(it.description) }?.findAll { it }?.join(" ")
    }.call(null)
}

private boolean _appClonerCleanup(Integer clonerAppId) {
    if (clonerAppId == null) return false
    try {
        _rmForceDeleteApp(clonerAppId)
        mcpLog("debug", "rm-native", "appCloner: cleaned up temporary cloner ${clonerAppId}")
        return true
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "appCloner: cleanup of temporary cloner ${clonerAppId} failed: ${e.message} -- a hidden 'Export/Import/Clone' app may remain; delete via hub_delete_native_app(appId=${clonerAppId}, force=true)")
        return false
    }
}

private void _appClonerClickClone(Integer clonerAppId, String referrer, String configUrl) {
    // Hubitat can swallow the first click; the importRule link on the main page shows that one took.
    def btnBody = [
        id: clonerAppId.toString(),
        name: "cloneRuleButton",
        ("settings[cloneRuleButton]".toString()): "clicked",
        ("cloneRuleButton.type".toString()): "button"
    ]
    for (int attempt = 0; attempt < 3; attempt++) {
        hubInternalPostForm("/installedapp/btn", btnBody)
        _appClonerSubmitForm(clonerAppId, "main", "source", referrer, configUrl, null)
        if (_awaitHubState(3) { _appClonerFindActionHrefIdx(clonerAppId, "main", "importRule") != null }) return
    }
}

// The page data of the app a caller named; when it cannot be read, the hub's own reason. For an app that is gone the
// page read answers with an HTML page, and the status read with the sentence in it as JSON.
private Map _appClonerNamedApp(String what, Integer appId) {
    try { return _rmFetchConfigJson(appId) }
    catch (Exception e) {
        String says = e.message
        if (_httpStatusOf(e) == 404) try { hubInternalGet("/installedapp/statusJson/${appId}") } catch (Exception gone) { says = _hubErrorMessage(gone) }
        throw new IllegalArgumentException("${what} ${appId} could not be read: ${says}".toString(), e)
    }
}

def toolCloneNativeApp(args) {
    requireDestructiveConfirm(args?.confirm)
    def _srcRaw = (args?.sourceAppId != null) ? args.sourceAppId : args?.appId
    if (_srcRaw == null) throw new IllegalArgumentException("sourceAppId (or appId) is required")
    def sourceAppId = normalizeRuleId(_srcRaw)
    def newName = args?.newName?.toString()?.trim()

    Map sourceCfg = _appClonerNamedApp("Source app", sourceAppId)
    Integer parentAppId = null
    try {
        parentAppId = (sourceCfg.app.parentAppId != null) ? (sourceCfg.app.parentAppId.toString() as Integer) : null
    } catch (NumberFormatException ignored) {
        mcpLog("warn", "rm-native", "hub_clone_native_app: source ${sourceAppId} parentAppId not numeric: ${sourceCfg.app.parentAppId}")
    }

    if (parentAppId == null) {
        throw new IllegalArgumentException("Source app ${sourceAppId} has no numeric parentAppId. MCP cannot safely discover its clone; pass a child of the target parent app.")
    }
    _requireUnprotectedAppMutation(parentAppId, "clone or import a child app under")

    def initRes = _appClonerInit(sourceAppId, "cloneRuleButton")
    if (initRes.error) return initRes
    Integer clonerAppId = initRes.clonerAppId
    String referrer = initRes.referrer
    String configUrl = initRes.configUrl

    try {
        _appClonerClickClone(clonerAppId, referrer, configUrl)

        // Steps 3-5: navigate importRule, optional rename, click importNow.
        Map made = _appClonerCommitImportRule(clonerAppId, sourceAppId, newName ?: _appClonerOrigLabel(sourceCfg.settings), referrer, configUrl, parentAppId)
        Integer newAppId = made.newAppId
        String note = "Cloned source ${sourceAppId} -> new app ${newAppId}${newName ? " (renamed to '${newName}')" : ""}. Use hub_set_rule for RM rules and hub_set_native_app for other classic apps. A copy of a stopped rule runs: stop it with hub_call_rule(action='stop')."
        // A failed import's own success, error and note replace these.
        def result = [success: true, sourceAppId: sourceAppId, clonerAppId: clonerAppId, note: note] + made
        if (args?.stageDisabled == true) _appClonerApplyStageDisabled(result, newAppId, args?.__reqT0 as Long)
        return result
    } catch (Exception e) {
        return _appClonerFailed(e)
    } finally {
        // Reap the transient cloner on every path. The cloned rule is already a
        // child of the RM parent, not of the cloner, so this
        // is safe. Prevents accumulating hidden 'Export/Import/Clone' apps (BUG-8).
        _appClonerCleanup(clonerAppId)
    }
}

def toolExportNativeApp(args) {
    def _srcRaw = (args?.sourceAppId != null) ? args.sourceAppId : args?.appId
    if (_srcRaw == null) throw new IllegalArgumentException("sourceAppId (or appId) is required")
    def sourceAppId = normalizeRuleId(_srcRaw)
    def saveAs = args?.saveAs?.toString()?.trim()
    // The hub answers an upload under a name it does not take as done, and stores no file.
    if (saveAs) _filesRequireRootName(saveAs, "hub_export_native_app")

    Map sourceCfg = _appClonerNamedApp("Source app", sourceAppId)
    def sourceLabel = sourceCfg.app.label?.toString() ?: "app-${sourceAppId}"

    Map exported
    try { exported = _appClonerExportJson(sourceAppId, "exportRuleButton") }
    catch (IllegalArgumentException refused) { throw refused }
    catch (Exception e) { return _appClonerFailed(e) }
    String jsonContent = exported.json
    Integer clonerAppId = exported.clonerAppId
    def result = [
        success: true,
        sourceAppId: sourceAppId,
        sourceLabel: sourceLabel,
        clonerAppId: clonerAppId,
        contentLength: jsonContent.length(),
        jsonContent: jsonContent,
        note: "Exported source ${sourceAppId} via appCloner. Pass jsonContent to hub_import_native_app to re-create the rule."
    ]
    if (saveAs) {
        try {
            uploadHubFile(saveAs, jsonContent.getBytes("UTF-8"))
            result.savedAs = saveAs
            String hubIp = null
            try { hubIp = location?.hub?.localIP?.toString() } catch (Exception ignored) { /* fall through */ }
            if (hubIp) {
                result.savedUrl = "http://${hubIp}/local/${saveAs}"
            } else {
                // Don't emit a literally-broken http://<HUB_IP>/... URL — flag
                // the lookup failure instead.
                mcpLog("warn", "rm-native", "hub_export_native_app: location.hub.localIP unavailable; savedUrl omitted from result")
            }
        } catch (Exception fileErr) {
            result.success = false
            result.partial = true
            result.error = "The export worked, but saving it as '${saveAs}' failed: ${fileErr.message}".toString()
            result.note = "The export is in jsonContent. Call again with another saveAs name (.json or .txt), or save jsonContent with hub_write_file."
            mcpLog("warn", "rm-native", "hub_export_native_app: saveAs '${saveAs}' upload failed: ${fileErr.message}")
        }
    }
    return result
}

// Hubitat's App Cloner export of one app: [json, clonerAppId]. Throws when the cloner renders none. A backup passes no
// neededButton: its export of a Button Rule is replayed through the controller, not imported.
Map _appClonerExportJson(Integer sourceAppId, String neededButton = null) {
    def initRes = _appClonerInit(sourceAppId, neededButton)
    if (initRes.error) throw new IllegalStateException(initRes.error.toString())
    Integer clonerAppId = initRes.clonerAppId
    String referrer = initRes.referrer
    String configUrl = initRes.configUrl

    try {
        // Step 2: click exportRuleButton and take the export from the form refresh,
        // at configPage.sections[].input[].filecontent. The cloner hands it out once,
        // to the first read of its main page after the click, whichever client reads.
        // Only another click brings it back, so a refresh without it clicks again.
        def btnBody = [
            id: clonerAppId.toString(),
            name: "exportRuleButton",
            ("settings[exportRuleButton]".toString()): "clicked",
            ("exportRuleButton.type".toString()): "button"
        ]
        def refreshResp = null
        String jsonContent = null
        Map fileName = null
        _awaitHubState(4) {
            hubInternalPostForm("/installedapp/btn", btnBody)
            refreshResp = _appClonerSubmitForm(clonerAppId, "main", "source", referrer, configUrl, null)
            jsonContent = _appClonerExtractJsonFromResponse(refreshResp?.data)
            // When the app's label holds an apostrophe, the cloner asks for a download file name first. Rule Machine's
            // status tags hold one in their markup: <span class='...'>(Paused)</span>.
            fileName = jsonContent ? null : _appClonerPageInput(_appClonerPage(refreshResp?.data), "fileName")
            jsonContent || fileName
        }
        if (fileName) {
            Map answer = ["fileName.type": fileName.type?.toString(), "settings[fileName]": "mcp-export-${sourceAppId}".toString()]
            if (fileName.multiple != null) answer["fileName.multiple"] = fileName.multiple.toString()
            refreshResp = _appClonerSubmitForm(clonerAppId, "main", "fileName", referrer, configUrl, answer)
            jsonContent = _appClonerExtractJsonFromResponse(refreshResp?.data)
        }
        if (!jsonContent) {
            // A 2xx whose body read failed leaves data null: not the same cause as a page without an export.
            def reason = refreshResp?.data == null ?
                "the cloner response body was empty/unreadable (status ${refreshResp?.status})" :
                "its page carried no export JSON (looked for configPage.sections[].input[].filecontent), so the cloner wire format may have changed. " +
                    "to copy an app that still exists, hub_clone_native_app needs no export"
            throw new IllegalStateException("appCloner export fired but ${reason} (cloner ${clonerAppId})")
        }
        return [json: jsonContent, clonerAppId: clonerAppId]
    } finally {
        // Reap the transient cloner on every path (success or throw) so repeated
        // exports don't accumulate hidden 'Export/Import/Clone' apps (BUG-8).
        _appClonerCleanup(clonerAppId)
    }
}

// The input a configure page declares under configPage.sections[].input[], or null.
private Map _appClonerPageInput(Map page, String name) {
    return page?.sections?.findResult { section -> section.input?.find { it.name == name } } as Map
}

private String _appClonerExtractJsonFromResponse(String responseBody) {
    if (!responseBody || !(responseBody instanceof String)) return null
    def parsed
    try { parsed = new groovy.json.JsonSlurper().parseText(responseBody) }
    catch (Exception e) {
        mcpLog("debug", "rm-native", "appCloner: response JSON parse failed: ${e.message}")
        return null
    }
    def sections = (parsed instanceof Map) ? parsed?.configPage?.sections : null
    if (!(sections instanceof List)) return null
    for (section in sections) {
        // The filecontent lives on input[] entries (download-type inputs)
        // and is mirrored in body[] entries. Either works.
        for (key in ["input", "inputs", "body"]) {
            def items = section?."${key}"
            if (!(items instanceof List)) continue
            for (item in items) {
                def fc = (item instanceof Map) ? item.filecontent : null
                if (fc instanceof String && fc.contains("appReplacements") && fc.startsWith("{")) {
                    // Hubitat appCloner over-escapes multi-select enum values
                    // by one extra level when generating the download payload —
                    // its `filecontent` has `\\"` (2 backslashes + quote) where
                    // canonical JSON requires `\"` (1 backslash + quote). The
                    // result is malformed JSON that won't round-trip back into
                    // import. The pattern `\\"` is unreachable in valid JSON
                    // (a literal `\` + `"` would encode as `\\\"`), so we can
                    // safely collapse it.
                    return fc.replace('\\\\"', '\\"')
                }
            }
        }
    }
    return null
}

// The parents an export's apps had outside it, by type: [[namespace, name]]. The export escapes the sign in
// "Hubitat® Dashboard" once more than its JSON does.
private List _appClonerParentTypes(Map replacements) {
    return { wrapped ->
        replacements.values().findAll { it instanceof Map && it.parentAppTypeName && !replacements.containsKey(it.parentAppInstalledAppId?.toString()) }.collect {
            String name = it.parentAppTypeName.toString()
            try { name = new groovy.json.JsonSlurper().parseText("\"${name}\"").toString() } catch (Exception ignored) { }
            [it.parentAppTypeNamespace?.toString(), name]
        }.unique()
    }.call(null)
}

// The hub puts an imported app under its own app of that parent type, whatever ids the export and the hint hold.
private void _requireUnprotectedImport(hintParentId, List parentTypes) {
    String operation = "clone or import a child app under"
    _requireUnprotectedAppMutation(hintParentId, operation)
    ({ wrapped ->
        (parentTypes ? _protectedAppIds() : []).each { id ->
            def type = getAppByAppId(id.toLong())?.appType
            if (!parentTypes.any { it[0] == type?.namespace?.toString() && it[1] == type?.name?.toString() }) return
            try { _requireUnprotectedAppMutation(id, operation) }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("The export's parent type is '${type.name}', so the hub would put the import under its own ${type.name} app. Nothing was created. ${e.message}".toString())
            }
        }
    }).call(null)
}

def toolImportNativeApp(args) {
    requireDestructiveConfirm(args?.confirm)
    if (args?.parentHintAppId == null) {
        throw new IllegalArgumentException("parentHintAppId is required (any existing rule's id under the target parent — used to seed the cloner)")
    }
    def parentHintAppId = normalizeRuleId(args.parentHintAppId)
    def newName = args?.newName?.toString()?.trim()

    String jsonContent = args?.jsonContent?.toString()
    if (!jsonContent && args?.fromFile) {
        try {
            def bytes = downloadHubFile(args.fromFile.toString())
            jsonContent = new String(bytes, "UTF-8")
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot read fromFile '${args.fromFile}': ${e.message}")
        }
    }
    if (!jsonContent) {
        throw new IllegalArgumentException("jsonContent or fromFile is required")
    }

    // Parse to verify shape + extract original source id (for the dynamic
    // newName<id> field on the importRule sub-page).
    def parsed
    try { parsed = new groovy.json.JsonSlurper().parseText(jsonContent) }
    catch (Exception e) { throw new IllegalArgumentException("jsonContent is not valid JSON: ${e.message}") }
    def appReplacements = (parsed instanceof Map) ? parsed.appReplacements : null
    if (!(appReplacements instanceof Map) || appReplacements.isEmpty()) {
        throw new IllegalArgumentException("jsonContent does not contain an appReplacements map — not an appCloner export")
    }
    Integer originalSourceId = null
    try {
        originalSourceId = ((appReplacements.keySet() as List)[0]).toString() as Integer
    } catch (Exception e) {
        throw new IllegalArgumentException("Could not extract original source id from appReplacements: ${e.message}")
    }
    def originalLabel = appReplacements.get(originalSourceId.toString())?.appLabel?.toString()

    Map parentHintCfg = _appClonerNamedApp("parentHintAppId", parentHintAppId)
    Integer parentAppId = null
    try {
        parentAppId = (parentHintCfg.app.parentAppId != null) ? (parentHintCfg.app.parentAppId.toString() as Integer) : null
    } catch (NumberFormatException nfe) {
        mcpLog("warn", "rm-native", "hub_import_native_app: parentHintAppId ${parentHintAppId} parentAppId not numeric: ${parentHintCfg.app.parentAppId}")
    }
    if (parentAppId == null) {
        // The new rule is told apart from the other imported apps by its parent.
        throw new IllegalArgumentException("parentHintAppId ${parentHintAppId} has no numeric parentAppId — pass a hint that's a child of the target parent app (e.g. an existing RM rule for an RM import).")
    }
    _requireUnprotectedImport(parentAppId, _appClonerParentTypes(appReplacements as Map))

    def initRes = _appClonerInit(parentHintAppId)
    if (initRes.error) return initRes
    Integer clonerAppId = initRes.clonerAppId
    try {
        // For import the cloner's state machine validates session against the
        // local config URL (the page the user uploaded from). The OAuth source-
        // context URL the init returns is correct for clone (that's where the
        // cloneRuleButton lives) but trips a session check on the import path.
        // Verified live: same wire shape with OAuth referrer → no rule created;
        // with local-URL referrer → rule created. Use configUrl for both.
        String referrer = initRes.configUrl
        String configUrl = initRes.configUrl

        // Step 2: stage the JSON via settings[ruleUpload]= — single POST. The
        // UI fires this exactly once (file picker change → FileReader → one
        // jsonSubmit). A second pass is harmful here: the cloner has already
        // transitioned to restore-or-import state and the source-state form
        // body no longer matches.
        _appClonerSubmitForm(clonerAppId, "main", "source", referrer, configUrl, [
            ("settings[ruleUpload]".toString()): jsonContent
        ])

        // Steps 3-5: navigate importRule, optional rename, click importNow.
        String origLabel = _appClonerOrigLabel(parsed.appData?.get(originalSourceId.toString())?.appSettings)
        Map made = _appClonerCommitImportRule(clonerAppId, originalSourceId, newName ?: origLabel, referrer, configUrl, parentAppId)
        Integer newAppId = made.newAppId
        String note = "Imported '${origLabel ?: originalLabel ?: 'app'}' as new app ${newAppId}${newName ? " (renamed to '${newName}')" : ""}. Use hub_set_rule for RM rules and hub_set_native_app for other classic apps."
        // A failed import's own success, error and note replace these.
        def result = [success: true, clonerAppId: clonerAppId, originalSourceId: originalSourceId, originalLabel: originalLabel,
                      contentLength: jsonContent.length(), note: note] + made
        if (args?.stageDisabled == true) _appClonerApplyStageDisabled(result, newAppId, args?.__reqT0 as Long)
        return result
    } catch (Exception e) {
        return _appClonerFailed(e)
    } finally {
        // Reap the transient cloner on every path. The imported rule is already a
        // child of the target parent, not of the cloner.
        // Prevents accumulating hidden 'Export/Import/Clone' apps (BUG-8).
        _appClonerCleanup(clonerAppId)
    }
}

// listed: the apps an import made without the expected one among them; the hub lists their children too.
private Map _appClonerStagePlan(Integer newAppId, listed = null) {
    if (newAppId == null) return [targets: listed ?: [], failures: []]
    // Enumerate every descendant BEFORE disabling anything: a parent's flag can
    // hide deeper levels. The primary traversal is recursive; the fallback is BFS.
    // Child Button Rules can subscribe independently, so staging only the parent
    // would leave live automation behind. A clone/import remains active until disabled.
    List failures = []
    List targets = []
    // Primary enumeration: ONE /hub2/appsList read carries the complete nested
    // app tree -- no per-node configPage render (which for a cloned Button
    // Controller with N children turned one read into N+1 expensive renders on
    // the busy-time counter the per-app load limiter compares against uptime x its threshold).
    try {
        def responseText = hubInternalGet("/hub2/appsList")
        def parsed = new groovy.json.JsonSlurper().parseText(responseText)
        Map root = null
        def findNode
        findNode = { List nodes ->
            for (def n : (nodes ?: [])) {
                if (n?.data?.id?.toString() == newAppId.toString()) { root = n; return }
                findNode(n?.children as List)
                if (root != null) return
            }
        }
        findNode(parsed?.apps as List)
        if (root == null) throw new IllegalStateException("app ${newAppId} not present in /hub2/appsList")
        Set visited = [] as Set
        def collect
        collect = { Map node ->
            def nid = node?.data?.id?.toString()
            if (!nid?.isInteger() || visited.contains(nid)) return
            visited << nid
            targets << nid.toInteger()
            (node?.children as List ?: []).each { c -> if (c instanceof Map) collect(c) }
        }
        collect(root)
    } catch (Exception treeErr) {
        // Fallback: per-node configure/json BFS (the pre-appsList mechanism).
        mcpLog("warn", "rm-native", "stageDisabled: /hub2/appsList enumeration failed (${treeErr.message}) -- falling back to per-node configure/json BFS")
        targets = []
        Set visited = [] as Set
        List queue = [newAppId]
        while (queue) {
            Integer tid = queue.remove(0)
            if (visited.contains(tid)) continue
            visited << tid
            targets << tid
            try {
                def cfg = _rmFetchConfigJson(tid)
                ((cfg?.childApps ?: []) as List).each { c ->
                    def cid = c?.id?.toString()
                    if (cid?.isInteger()) queue << cid.toInteger()
                }
            } catch (Exception childErr) {
                failures << [appId: tid, kind: "childEnumeration", error: "child enumeration failed for app ${tid}: ${childErr.message} -- its DESCENDANTS (if any) were not discovered and were NOT disabled; app ${tid} itself is still attempted below"]
            }
        }
    }
    return [targets: targets.unique(), failures: failures]
}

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
    // A closure, so its literals and calls count against its own class and not the app's.
    ({ wrapped ->
        List staged = outcome.staged
        List failures = outcome.failures
        List stageRemaining = outcome.remaining
        result.stagedDisabled = staged
        if (failures) result.stageFailures = failures
        if (stageRemaining) result.stageRemaining = stageRemaining
        if (newAppId == null) {
            // The result already reports a failed import, and its error names the apps.
            List live = failures*.appId + stageRemaining
            result.error = "${result.error} stageDisabled: ${live ? "app(s) ${live.join(', ')} are still ENABLED; disable them with hub_set_app_disabled(disabled=true)" : 'all of them are disabled'}.".toString()
        } else if (failures || stageRemaining) {
            result.partial = true
            result.success = false
            result.isError = true
            def newAppItselfFailed = failures.any { it.kind == "disable" && it.appId == newAppId }
            def remainderText = stageRemaining ? "Response budget ran out before ${stageRemaining.size()} app(s) were disabled (${stageRemaining.join(', ')}). " : ""
            result.error = "stageDisabled did NOT fully land: ${failures.size()} failure(s)${stageRemaining ? " + ${stageRemaining.size()} not yet attempted" : ""} -- see stageFailures/stageRemaining. ${newAppItselfFailed ? "The NEW APP ITSELF (${newAppId}) is still ENABLED and live. " : ""}${remainderText}The clone/import DID commit (newAppId=${newAppId}) -- do NOT re-issue this call (that would create a duplicate app); disable the listed apps via hub_set_app_disabled(appId=<id>, disabled=true) instead."
            result.note = "${result.note} STAGING ${stageRemaining ? 'INCOMPLETE' : 'FAILED'} -- see error/stageFailures."
        } else {
            result.note = "${result.note} Staged inactive: ${staged.size()} app(s) disabled (the new app${staged.size() > 1 ? ' + descendants' : ''}); re-enable with hub_set_app_disabled(disabled=false)."
        }
    }).call(null)
}

private void _appClonerApplyStageDisabled(Map result, Integer newAppId, Long reqT0 = null) {
    Map plan = _appClonerStagePlan(newAppId, result.importedAppIds)
    if (!plan.targets) return
    Map outcome = _appClonerDisableTargets(plan.targets as List, reqT0, [], plan.failures as List)
    _appClonerFinishStaging(result, newAppId, outcome)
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

// Hubitat's App Cloner export of an app, kept in its backup so a restore can bring back the app
// state exactly. A settings replay cannot rebuild missing triggers or actions.
Map _rmNativeExportForBackup(Integer appId) {
    try {
        return [json: _appClonerExportJson(appId).json]
    } catch (Exception e) {
        mcpLog("warn", "rm-native", "Backup for app ${appId}: App Cloner export failed (${e.message}); this backup restores by settings replay")
        return [error: e.message ?: e.toString()]
    }
}

// The copy an earlier native restore of this backup produced, when it still exists: returned rather
// than importing or recreating again. Null when there is none.
Map _rmPriorNativeCopy(Map entry, Integer savedId, boolean exists, String fileName) {
    def recorded = entry?.restoredAppId
    Integer priorCopy = recorded?.toString()?.isInteger() ? (recorded.toString() as Integer) : null
    if (priorCopy == null || priorCopy == savedId) return null
    // The hub answers {} for an id that no longer exists.
    def copyState = _rmReadRuleState(priorCopy)
    if (!copyState) return null
    boolean keepStopped = entry?.restoredKeepStopped == true
    String stopLater = keepStopped ? " The backed-up rule was stopped: once app ${priorCopy} is enabled, stop it with hub_call_rule(action='stop')." : ""
    def out = [type: "rm-rule", ruleId: priorCopy, originalRuleId: savedId, restoredVia: "nativeImport", backupFile: fileName, alreadyRestored: true]
    if (exists) {
        out.success = false
        out.partial = true
        out.error = "This backup was already imported as app ${priorCopy}, and rule ${savedId} still exists.".toString()
        out.note = "Nothing was created. Keep one of the two: delete rule ${savedId} and enable app ${priorCopy} (hub_set_app_disabled(disabled=false)), or delete app ${priorCopy}, then retry the restore.${stopLater}".toString()
    } else if (entry?.restoredKeepDisabled != true && _rmIsAppDisabled(priorCopy) != false) {
        // A copy the restore meant to enable is disabled (the earlier run stopped before its re-enable),
        // or its state could not be read.
        Boolean disabled = _rmIsAppDisabled(priorCopy)
        out.success = false
        out.partial = true
        out.error = (disabled == true ?
            "This backup was already restored as app ${priorCopy}, but that app is still disabled." :
            "This backup was already restored as app ${priorCopy}, but whether that app is enabled could not be read.").toString()
        out.note = "Nothing was created. Check app ${priorCopy} with hub_list_apps(scope='instances') and enable it with hub_set_app_disabled(disabled=false) if it is disabled.${stopLater}".toString()
    } else if (keepStopped && _rmIsAppDisabled(priorCopy) != true && !_rmIsStopped(priorCopy)) {
        // The earlier run did not stop the copy, it was started or enabled since, or its state cannot be read.
        out.success = false
        out.partial = true
        out.error = "This backup was already restored as app ${priorCopy}. The rule was stopped when it was backed up, but app ${priorCopy} is not confirmed stopped.".toString()
        out.note = "Nothing was created. If app ${priorCopy} should not run, stop it with hub_call_rule(action='stop').".toString()
    } else {
        out.success = true
        out.note = "This backup was already restored as app ${priorCopy}; nothing was created. To restore it again, delete app ${priorCopy} first.${_rmIsAppDisabled(priorCopy) == true ? stopLater : ''}".toString()
    }
    // With the old rule still there the copy may go, so what it lacks is not listed.
    if (exists) return out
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

// Restore through Hubitat's own App Cloner import: an exact copy (settings and app state) as a NEW
// app, then the old app is deleted. Returns [fallback: reason] for the settings replay when the
// export cannot be used: unparseable, no Rule Machine rule left to seed the import, or a device that
// no longer exists (an import would not reuse it). Throws IllegalArgumentException, before a copy is
// created, when the rule is still there and the backup holds an unfinished expression, when the old rule cannot be
// deleted because of app protection, or when the import itself refuses, for example a protected
// parent, an unreadable hint or an export with no app data.
private Map _rmRestoreViaNativeImport(Map snapshot, Integer savedId, boolean exists, String fileName, String backupKey = null) {
    def parsed
    try { parsed = new groovy.json.JsonSlurper().parseText(snapshot.nativeExport.toString()) } catch (Exception e) {
        mcpLog("warn", "rm-native", "Restore of app ${savedId}: the backup's App Cloner export does not parse (${e.message}); restoring by settings replay")
        return [fallback: "the backup's App Cloner export could not be parsed: ${e.message}".toString()]
    }
    // A rule that is still there is not replaced by one with an unfinished expression, the settings replay included; a deleted rule
    // comes back as it was, and the result says so.
    Map models = parsed instanceof Map && parsed.appData instanceof Map ? parsed.appData : [:]
    List unfinished = _rmUnfinishedModel(models.get(savedId.toString()), exists)
    def gone = [:]
    def deadDevices = ((parsed?.deviceReplacements instanceof Map) ? (parsed.deviceReplacements as Map).keySet() : [])
        .collect { it.toString() }.findAll { _rmDeviceGone(it, gone) }
    if (deadDevices) {
        mcpLog("info", "rm-native", "Restore of app ${savedId}: device(s) ${deadDevices} no longer exist, so the App Cloner import is skipped for the settings replay")
        return [fallback: "device(s) ${deadDevices.join(', ')} named by the App Cloner export no longer exist".toString()]
    }
    Integer hint = exists ? savedId : null
    // The cloner opens from an existing rule under the parent. When the deleted rule was the only one, an empty
    // rule is created as that seed and removed once the import has run.
    Integer seed = null
    if (hint == null) {
        try {
            def parentId = _discoverParentAppId(snapshot?.appType ?: "rule_machine")
            hint = _rmFetchConfigJson(parentId as Integer).childApps.find()?.id as Integer
            if (hint == null) {
                _requireUnprotectedAppMutation(parentId, "restore a child app under")
                String seedType = (_appTypeRegistry()[snapshot?.appType ?: "rule_machine"]?.appName ?: "Rule-5.1").toString()
                seed = hint = _rmCreateChildApp(parentId as Integer, "hubitat", seedType)
            }
        } catch (Exception e) {
            mcpLog("warn", "rm-native", "Restore of app ${savedId}: finding or creating a Rule Machine rule to seed the import failed (${e.message})")
            return [fallback: "no Rule Machine rule was found or could be created to seed the App Cloner import: ${e.message}".toString()]
        }
    }
    // The old rule is deleted after the import, so its protection is checked before anything is created.
    if (exists) {
        try { _requireUnprotectedAppDeletion(savedId) } catch (IllegalArgumentException protExc) {
            throw new IllegalArgumentException("Cannot restore rule ${savedId} as a new copy, because the old rule could not then be deleted: ${protExc.message} Pass preserveRuleId:true to restore it in place instead.".toString(), protExc)
        }
    }
    def label = snapshot?.appLabel ?: "rule ${savedId}"
    def imp
    // The import throws only before it is sent, so its own message is the answer.
    try {
        imp = toolImportNativeApp([jsonContent: snapshot.nativeExport, parentHintAppId: hint, stageDisabled: true, confirm: true])
    } finally {
        if (seed != null) {
            try { _rmForceDeleteApp(seed) }
            catch (Exception seedExc) { mcpLog("warn", "rm-native", "Restore of app ${savedId}: the empty seed rule ${seed} could not be deleted (${seedExc.message}); delete it with hub_delete_native_app") }
        }
    }
    Integer newId = imp?.newAppId as Integer
    if (newId == null) {
        def out = [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, restoredVia: "nativeImport", backupFile: fileName]
        if (!imp?.importedAppIds && !imp?.outcomeUnknown) {
            // The hub reports no new app, so nothing was created.
            out.error = "The App Cloner import of the backup did not complete: ${imp?.error ?: imp?.note}".toString()
            out.note = (exists ? "Nothing was created or deleted. Retry, or pass preserveRuleId:true to restore rule ${savedId} in place by settings replay." :
                "Nothing was created. Retry the restore.").toString()
            return out
        }
        // The import ran, but its copy was not found: it may exist, enabled and running.
        out.partial = true
        out.error = "The App Cloner import of the backup ran, but its new app could not be identified: ${imp?.error ?: imp?.note}".toString()
        out.note = ("A copy labelled '${label}' may now exist and be enabled. Find it with hub_list_apps(scope='instances') and disable or delete it before anything else. " +
            (exists ? "Rule ${savedId} was NOT deleted. " : "") + "Do not retry the restore until you have checked.").toString()
        return out
    }
    // The import keeps a paused rule paused, but a stopped one comes back running.
    boolean wasStopped = parsed?.appData?.get(savedId.toString())?.state?.stopped == true
    String stopLater = wasStopped ? " The backed-up rule was stopped: once app ${newId} is enabled, stop it with hub_call_rule(action='stop')." : ""
    if (imp?.success != true) {
        // A copy exists but may not be disabled, so the caller decides what stays.
        def failed = [success: false, partial: true, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, importedAppId: newId,
                      restoredVia: "nativeImport", backupFile: fileName,
                      error: "The backup was imported as app ${newId}, but staging it failed: ${imp?.error ?: imp?.note}".toString(),
                      note: ((exists ?
                          "Rule ${savedId} was NOT deleted, and app ${newId} may be running alongside it. Delete app ${newId} (hub_delete_native_app) to go back to rule ${savedId}, or delete rule ${savedId} to keep the copy. Do not retry the restore before one of them is gone." :
                          "App ${newId} is the restored rule, but it may not be disabled as intended. Check it with hub_get_app_config(appId=${newId}); do not retry the restore, which would create another copy.") + (wasStopped ? " The backed-up rule was stopped: if app ${newId} is enabled, stop it with hub_call_rule(action='stop')." : "")).toString()]
        if (imp?.stageFailures) failed.stageFailures = imp.stageFailures
        return _rmUnfinishedNoted(failed, unfinished)
    }
    // The copy replaces the old rule only once it matches the backup: same triggers and actions, not broken.
    String mismatch = _rmNativeCopyMismatch(newId, snapshot)
    if (mismatch) {
        // A setting the backup left out can leave the copy broken; with no original to fall back on, it is kept to be completed.
        String leftOut = _rmRedactedSettings(snapshot).join(', ')
        boolean keep = leftOut && !exists && mismatch.endsWith('broken')
        def dropped = false
        String notDropped = ''
        if (!keep) {
            def del
            try { del = toolDeleteNativeApp([appId: newId, force: true, confirm: true]) } catch (Exception dropExc) { del = [error: dropExc.message ?: dropExc.toString()] }
            dropped = del?.success == true
            if (!dropped) notDropped = " (it could not be deleted: ${del?.hubMessage ?: del?.error})"
        }
        def failed = [success: false, type: "rm-rule", ruleId: savedId, originalRuleId: savedId, restoredVia: "nativeImport", backupFile: fileName,
                      error: "The App Cloner copy of the backup does not match it: ${mismatch}.${leftOut ? " The backup does not hold the value of ${leftOut}, which can be why." : ''}".toString(),
                      note: (keep ? "The copy is app ${newId}, left disabled. To complete it, enable it with hub_set_app_disabled(disabled=false), which also lets its triggers run, set ${leftOut} (a setting's number is its action's id) with hub_set_rule(operation:'form') from page selectActions or in the Hubitat UI (operation:'update' refuses a broken rule), then check its health with hub_get_rule. Do not retry the restore, which would create another copy." : (dropped ? "The copy was deleted" : "The copy is app ${newId}, left disabled${notDropped}; delete it with hub_delete_native_app") +
                          (exists ? ", and rule ${savedId} was not changed. Pass preserveRuleId:true to restore by settings replay instead." : ".")).toString()]
        if (!dropped) { failed.partial = true; failed.importedAppId = newId }
        return _rmUnfinishedNoted(failed, dropped ? [] : unfinished)
    }
    // A rule disabled now stays disabled through the restore.
    boolean liveDisabled = exists && _rmIsAppDisabled(savedId) == true
    boolean stayDisabled = liveDisabled || snapshot?.configJson?.app?.disabled == true
    _rmRecordNativeRestore(backupKey, newId, stayDisabled, wasStopped)
    def out = [success: true, type: "rm-rule", ruleId: newId, originalRuleId: savedId, recreated: true,
               restoredVia: "nativeImport", backupFile: fileName]
    if (exists) {
        def del
        try { del = toolDeleteNativeApp([appId: savedId, confirm: true]) } catch (Exception delExc) {
            del = [success: false, error: delExc.message ?: delExc.toString()]
        }
        if (del?.success != true) {
            out.success = false
            out.partial = true
            out.error = "The backup was imported as app ${newId}, but the old rule ${savedId} could not be deleted: ${del?.hubMessage ?: del?.error}".toString()
            out.note = "App ${newId} is the restored copy and is left DISABLED so the two never run together. Delete rule ${savedId} (hub_delete_native_app, force:true if it has children), then enable ${newId} with hub_set_app_disabled(disabled=false).${stopLater}".toString()
            return out
        }
        out.replacedRuleBackup = del?.backup?.backupKey
    }
    // The import is staged disabled; leave it disabled when the app was disabled at backup time or before the restore.
    def reenableFailed = []
    if (liveDisabled) out.leftDisabled = true
    if (!stayDisabled) {
        List reasons = []
        def failed = (imp.stagedDisabled ?: [newId]).findAll { id ->
            def enabled
            try { enabled = toolSetAppDisabled([appId: id, disabled: false]) } catch (Exception enableExc) { enabled = [error: enableExc.message ?: enableExc.toString()] }
            if (enabled?.success != true) reasons << "${id}: ${enabled?.error}"
            enabled?.success != true
        }
        if (failed) {
            reenableFailed = failed
            out.success = false
            out.partial = true
            out.error = "The backup was restored as app ${newId}, but app(s) ${failed} could not be re-enabled (${reasons.join('; ')}).".toString()
        }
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
    out.note = ("Restored with Hubitat's App Cloner import as a NEW app ${newId} -- an exact copy of the backup, triggers and actions included" +
        (exists ? "; the old rule ${savedId} was deleted" : "") +
        ". Update anything that referenced rule ${savedId} (Run Rule actions, dashboards)." +
        (exists ? " Pass preserveRuleId:true to restore in place by settings replay instead." : "") +
        (reenableFailed ? " Re-enable app(s) ${reenableFailed} with hub_set_app_disabled(disabled=false)." : "") +
        (liveDisabled ? " Rule ${savedId} was disabled, so app ${newId} is left disabled too." : "") +
        (stopFailed ? " App ${newId} is enabled and may be running: stop it now with hub_call_rule(action='stop')." : "") +
        (copyDisabled ? stopLater : "")).toString()
    def saved = models.get(savedId.toString())
    String blockHint = saved?.state instanceof Map ? _nmBlockHint(saved.state) : null
    if (blockHint) out.note = "${out.note} ${blockHint}".toString()
    _rmUnfinishedNoted(out, unfinished)
    _rmReportPasswords(out, snapshot, newId)
    return out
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

// Record on the backup entry the app a native restore created (and whether it is meant to stay
// disabled or stopped), so a retry returns it instead of importing again.
void _rmRecordNativeRestore(String backupKey, Integer newId, boolean keepDisabled = false, boolean keepStopped = false) {
    if (!backupKey) return
    try {
        _withBackupLock("record restore of ${backupKey}") {
            Map manifest = _itemBackupManifest()
            if (manifest[backupKey] instanceof Map) {
                (manifest[backupKey] as Map).restoredAppId = newId
                (manifest[backupKey] as Map).restoredKeepDisabled = keepDisabled
                (manifest[backupKey] as Map).restoredKeepStopped = keepStopped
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

// The live label is the restored name itself, or that name followed only by RM's status spans; the name is the
// boundary, so a span the user put at the end of the name (even one reading "(Stopped)") is never taken for status.
private boolean _rmLabelCarriesName(label, String name) {
    String live = label?.toString() ?: ''
    live == name || (live.startsWith(name) && _rmLabelName(live.substring(name.length())).trim().isEmpty())
}

// A snapshot may hold RM's status spans (_rmLabelName), HTML-stripped to plain text. Compare and restore the name
// only: the lifecycle state the spans display is verified on its own.
private String _rmRestoredRuleName(List plan, Map identity) {
    def name = plan.find { it.name == 'origLabel' }?.value
    if (name != null) return name.toString()
    String label = _rmLabelName(identity.appLabel)
    ['*BROKEN*', '(Not Installed)', '(Stopped)', '(Paused)', '(Required Expression false)', '(Repeating)'].each { decoration ->
        if (label.endsWith(' ' + decoration)) label = label.substring(0, label.length() - decoration.length() - 1)
    }
    label
}

// A restore's result, saying what is unfinished in the rule it made or found.
private Map _rmUnfinishedNoted(Map out, List unfinished) {
    if (unfinished) {
        out.structuralIssues = ((out.structuralIssues ?: []) + unfinished).unique()
        out.note = "${out.note ? out.note + ' ' : ''}The restored rule is unfinished, as it was backed up: repair what structuralIssues lists with hub_set_rule(operation='update'), enabling the rule first if it is disabled.".toString()
    }
    out
}

// What is left unfinished in a rule's model (data: its state and settings, as App Cloner exports them). Empty too when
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

private Map _rmRestoreNativeEdit(Map snapshot, String sourceBackupKey) {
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
        } catch (Exception ignored) { }
        String note = "Restore did not pass complete verification. Inspect the native rule; the pre-restore backup backup.backupKey restores it with hub_restore_backup; see hub_get_tool_guide(section='backup')."
        if (stopped == true) note += " The rule is currently stopped; hub_call_rule(ruleId, action:'start') starts it again once inspected."
        [success: false, partial: attempted, type: 'rm-rule', ruleId: id, originalRuleId: id, restoredVia: 'nativeStateReplay', backup: undo,
         error: failure.message?.toString(), stopped: stopped, paused: paused, note: note]
    } finally { NATIVE_FORM_BUSY.remove(formKey) }
}

// The App Cloner export double-escapes control characters in state strings; statusJson does not.
private void _rmUnescapeLegacyIndents(Map nativeState) {
    if (nativeState.actions instanceof Map) nativeState.actions = nativeState.actions.collectEntries { key, action ->
        [(key): action instanceof Map && action.indent instanceof String ? [:] + action + [indent: action.indent.replace('\\t', '\t')] : action]
    }
    if (nativeState.actLabelIndent instanceof String) nativeState.actLabelIndent = nativeState.actLabelIndent.replace('\\t', '\t')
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
        payload = _rmDecodeRuleExport(id.toString().toInteger(), snapshot.nativeExport)
        def exported = payload.appReplacements.find { key, value -> key.toString() == id.toString() }.value
        if (exported.appTypeName != identity.appTypeName || exported.parentAppInstalledAppId.toString() != identity.parentAppInstalledAppId)
            throw new IllegalArgumentException('Legacy native export conflicts with saved rule identity')
        _rmUnescapeLegacyIndents(payload.appData.find { key, value -> key.toString() == id.toString() }.value.state as Map)
    } else {
        payload = [appReplacements: [(id.toString()): identity], deviceReplacements: [:],
            appData: [(id.toString()): [state: savedState, appSettings: status.appSettings, subscriptions: subscriptions]]]
    }
    Map adapted = [:] + snapshot + [captureFormat: 'native-rule-edit-v1', nativeExport: groovy.json.JsonOutput.toJson(payload)]
    _rmDecodeRuleExport(id.toString().toInteger(), adapted.nativeExport)
    adapted
}

// A deleted Button Rule comes back the way the hub makes one, through its Button Controller; the backup's settings
// and state then replay onto the new rule.
// Making the rule and replaying onto it are called from here, not from a closure: both run the app's own code in this
// thread, and a deeper start overflows its stack on the first call after an update.
// backupKey: the backup being restored, which the backups taken on the way must not push out of storage.
private Map _rmRecreateButtonRule(Map snapshot, Integer savedId, String fileName, String backupKey) {
    Map plan = _rmButtonRulePlan(snapshot, savedId)
    Map made = _naCreateButtonRule(plan.create + [protectedBackupKey: backupKey])
    Map restored = null
    if (made.success == true) {
        try { restored = _rmRestoreNativeEdit(plan.replayOnto.call(made.appId), backupKey) }
        catch (Exception e) { restored = [success: false, error: e.message ?: e.toString()] }
    }
    return _rmButtonRuleResult(plan.create.controllerId, made, restored) + [type: 'rm-rule', originalRuleId: savedId, backupFile: fileName]
}

// create: the button rule to make. replayOnto(id): the backup, addressed to that new rule.
private Map _rmButtonRulePlan(Map snapshot, Integer savedId) {
    return { wrapped ->
        Map source = snapshot.containsKey('captureFormat') ? snapshot : _rmLegacyNativeRecovery(snapshot)
        if (source == null) throw new IllegalArgumentException("This backup does not hold the complete state of Button Rule ${savedId}, so nothing was created".toString())
        Map payload = _rmDecodeRuleExport(savedId, source.nativeExport)
        String oldKey = savedId.toString()
        Map settings = payload.appData.get(oldKey).appSettings.collectEntries { [(it.name): it.value] }
        String controllerId = payload.appReplacements.get(oldKey).parentAppInstalledAppId.toString()
        if (getAppByAppId(controllerId.toLong()) == null) throw new IllegalArgumentException(("Button Controller ${controllerId}, which held Button Rule ${savedId}, no longer exists, so nothing was created. " +
            "Make a new rule under another controller with hub_set_native_app (appType button_rule) and set its actions from this backup (hub_get_backup) with hub_set_rule.").toString())
        [create: [controllerId: controllerId, buttonNumber: settings.ButtontDev1, event: settings.tstate1],
         replayOnto: { newId ->
             ['appReplacements', 'appData'].each { part ->
                 payload.put(part, payload.get(part).collectEntries { key, value -> [(key.toString() == oldKey ? newId.toString() : key): value] })
             }
             source + [ruleId: newId, appId: newId, nativeExport: groovy.json.JsonOutput.toJson(payload)]
         }]
    }.call(null)
}

private Map _rmButtonRuleResult(controllerId, Map made, Map restored) {
    return { wrapped ->
        if (restored == null) return made
        // The recovery point holds the new rule while it was empty.
        Map out = [:] + restored
        out.remove('backup')
        out.remove('ruleId')
        if (out.success == true) return out + [ruleId: made.appId, recreated: true,
            note: "The Button Rule was deleted; Button Controller ${controllerId} made it again as app ${made.appId}, an exact copy of the backup. Update anything that referenced the old id.${out.note ? ' ' + out.note : ''}".toString()]
        try {
            _rmForceDeleteApp(made.appId as Integer)
            return out + [partial: false, note: "The new rule was removed again, so the hub is as it was before this call."]
        } catch (Exception e) {
            return out + [partial: true, ruleId: made.appId, note: "Button Controller ${controllerId} now holds incomplete rule ${made.appId}, which could not be removed (${e.message}). Delete it with hub_delete_native_app before calling again.".toString()]
        }
    }.call(null)
}

private Map _rmRestoreFromBackup(Map entry, Map preparedSnapshot = null, boolean preserveRuleId = true, String backupKey = null) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def fileName = entry.fileName
        Map snapshot = preparedSnapshot != null ? preparedSnapshot : _rmReadBackupSnapshot(entry)
        // A pre-edit snapshot stores a Button Rule as rule_machine. The App Cloner cannot copy one, so it keeps its id.
        boolean buttonRule = snapshot.appType == "button_rule" || snapshot.configJson?.app?.appType?.name == _appTypeRegistry().button_rule.appName
        if (buttonRule) preserveRuleId = true
        if (!snapshot.containsKey('captureFormat') && preserveRuleId) {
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

        // Backup snapshots from before the appType-aware code path stored type="rm-rule" without an
        // appType field. Treat those as RM (the only app type the original snapshots covered) for the
        // recreate path; current snapshots carry appType, and appTypeName only for apps the registry lacks.
        def savedAppType = buttonRule ? "button_rule" : (snapshot?.appType ?: "rule_machine")
        // Older snapshots recorded any app the registry lacks (user, community) as rule_machine.
        String savedTypeName = snapshot?.appTypeName?.toString() ?: snapshot?.configJson?.app?.appType?.name?.toString()
        if (savedAppType == "rule_machine" && savedTypeName && !(savedTypeName ==~ /Rule-[0-9.]+/) &&
                !_appTypeRegistry().values().any { it.appName == savedTypeName }) savedAppType = "app"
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
        def reg = savedAppType == "app" ? [:] : _appTypeRegistry()[savedAppType]
        if (reg == null) {
            throw new IllegalArgumentException("Backup references unknown appType '${savedAppType}'. Supported: ${_appTypeRegistry().keySet().join(', ')}")
        }
        if (savedAppType == "app" && !exists) {
            return [success: false, type: "rm-rule", originalRuleId: savedId,
                    error: "App ${savedId} no longer exists and its type '${savedTypeName}' is not a built-in app type, so this backup cannot recreate it. Nothing was created.".toString(),
                    note: "Reinstall the app from its app code, then set its settings again from this backup (hub_get_backup shows them) with hub_set_native_app(operation:'update'). See hub_get_tool_guide(section='set_native_app_reference')."]
        }
        // The caller recreates it (_rmRecreateButtonRule).
        if (savedAppType == "button_rule" && !exists) return [recreateButtonRule: savedId]
        String nativeSkipped = null
        def priorCopy = _rmPriorNativeCopy(entry, savedId, exists, fileName?.toString())
        if (priorCopy && (!exists || !preserveRuleId)) return priorCopy
        // A deleted rule gets a new id either way, so it comes back through the exact copy when the backup has one.
        if ((!preserveRuleId || !exists) && snapshot?.nativeExport) {
            if (savedAppType != "rule_machine") {
                nativeSkipped = "App Cloner restore is used for Rule Machine rules only"
            } else {
                def nativeOut = _rmRestoreViaNativeImport(snapshot, savedId, exists, fileName?.toString(), backupKey)
                if (nativeOut?.fallback && snapshot.captureFormat == 'native-rule-edit-v1') return [success: false, type: 'rm-rule', originalRuleId: savedId, error: "Exact native recovery is unavailable: ${nativeOut.fallback}".toString()]
                if (nativeOut?.fallback) nativeSkipped = nativeOut.fallback.toString()
                else return nativeOut
            }
        } else if ((!preserveRuleId || !exists) && snapshot?.nativeExportSkipped) {
            nativeSkipped = "the backup holds none (${snapshot.nativeExportSkipped})".toString()
        }

        // Nor does the settings replay overwrite a rule with an unfinished expression; every backup holds the App Status state.
        List openBlocks = []
        if (exists && savedAppType in ['rule_machine', 'button_rule']) {
            def saved = snapshot.statusJson?.appState
            if (saved instanceof List) saved = saved.findAll { it instanceof Map }.collectEntries { [(it.name): it.value] }
            openBlocks = _rmUnfinishedModel([state: saved, appSettings: snapshot.statusJson?.appSettings], true)
        }

        def ruleId
        if (exists) {
            ruleId = savedId
            // A disabled app renders no page, and a settings write against it reports success having
            // changed nothing -- the restore would then claim "restored in place". Same gate as an edit.
            _rmRejectDisabledAppEdit(ruleId, "restore")
        } else {
            def parentId = _discoverParentAppId(savedAppType)
            _requireUnprotectedAppMutation(parentId, "restore a child app under")
            ruleId = _rmCreateChildApp(parentId, "hubitat", reg.appName)
            try {
                def firstPage = _rmFetchConfigJson(ruleId)
                def firstSchema = _rmCollectInputSchema(firstPage?.configPage)
                def seedBody = _rmBuildSettingsBody(ruleId, [origLabel: savedLabel ?: "restored-app-${savedId}"], firstSchema)
                hubInternalPostForm("/installedapp/update/json", seedBody)
            } catch (Exception e) {
                try { _rmForceDeleteApp(ruleId) } catch (Exception ce) {
                    mcpLog("warn", "rm-native", "_rmRestoreFromBackup: orphan cleanup of newly-created app ${ruleId} failed after recreate error (${ce.message}) -- app may be left in an empty-label state; clean up manually via hub_delete_native_app(appId=${ruleId})")
                }
                throw new IllegalArgumentException("Restore failed during app recreate (appType=${savedAppType}): ${e.message}")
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
        def settingsCleared = []
        def clearMiss = null
        def commitMiss = null
        String step = "settings replay"
        try {
            _rmUpdateAppSettings(ruleId, replaySettings, savedSchema)
            if (exists && !isRm) {
                // A replay writes back only the backup's keys; a key the app gained later would stay and
                // mix with the restored values. Rule Machine's own removal handles its rows (reconcile below).
                try { settingsCleared = _rmClearSettingsNotInBackup(ruleId, savedSettings, _rmRedactedSettings(snapshot)) } catch (Exception clearExc) {
                    mcpLog("warn", "rm-native", "restore of app ${ruleId}: emptying settings the backup did not have failed (${clearExc.message})")
                    clearMiss = clearExc.message ?: clearExc.toString()
                }
            }
            // The app's page Done runs its update, as the browser's Done does for every app type.
            step = "the closing Done"
            def done = _rmSubmitMainPageDone(ruleId)
            if (done?.done != true) commitMiss = done?.reason ?: "the page's Done did not commit"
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
            ]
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
            note: exists ? "Settings restored in place." : "Rule was deleted; recreated with new id ${ruleId} and replayed settings."
        ]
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
        if (nativeSkipped) {
            out.nativeImportSkipped = nativeSkipped
            out.note = "${out.note} The backup's App Cloner copy was not used: ${nativeSkipped}.".toString()
        }
        if (skippedDevices) {
            out.partial = true
            out.note = "${out.note} Device(s) deleted since the backup were left out: ${skippedDevices.collect { "${it.key} (${it.ids.join(', ')})" }.join(', ')}. Pick replacements using the native device choices returned by hub_set_rule if the rule needs them.".toString()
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
                out.note = "${out.note} Rule ${ruleId} may be running: ${action} it now with hub_call_rule(action='${action}').".toString()
            }
        }
        return _rmUnfinishedNoted(out, openBlocks)
    }.call(null)
}

// Whether a flag (stopped, paused) was set on the backed-up rule, from the App Status state its snapshot holds.
private boolean _rmSnapshotFlag(Map snapshot, String name) {
    def appState = snapshot?.statusJson?.appState
    def v = appState instanceof Map ? appState.get(name) : (appState instanceof List ? appState.find { it instanceof Map && it.name == name }?.value : null)
    return _appStateFlag(v) == true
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
private boolean _rmDeviceGone(String id, Map cache) {
    if (!id) return false
    if (cache.containsKey(id)) return cache.get(id) as boolean
    boolean gone = false
    try {
        def txt = hubInternalGet("/device/fullJson/${id}")
        if (txt) {
            def parsed = new groovy.json.JsonSlurper().parseText(txt)
            gone = (parsed instanceof Map) && parsed.isEmpty()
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
            description: """Clone a classic native automation app (RM rule, Room Lighting, Button Controller, Basic Rule, Notifier, etc.; not a Button Rule on its own or a parent app such as Rule Machine) using Hubitat's first-party appCloner, then edit RM rules with hub_set_rule and other classic apps with hub_set_native_app.[[FLAT_TRIM]] A lower-overhead alternative to rebuilding via the wizard: clone an existing rule that has the shape you want. Preserves the full rule shape (conditions, expressions, IF/THEN/ELSE structure). The clone completes in tens of seconds for typical rules.[[/FLAT_TRIM]] Returns newAppId on success. Requires the Write master + confirm=true (+ a recent backup).""",
            inputSchema: [
                type: "object",
                properties: [
                    sourceAppId: [type: "integer", description: "Installed-app ID of the rule/app to clone. (alias: appId) Either sourceAppId or appId is required."],
                    appId: [type: "integer", description: "Alias for sourceAppId."],
                    newName: [type: "string", description: "Label for the new cloned app.[[FLAT_TRIM]] If omitted, the clone keeps the source's name, and Rule Machine shows its status tag, such as (Paused), once.[[/FLAT_TRIM]]"],
                    stageDisabled: [type: "boolean", description: "true = disable the new app AND every DESCENDANT under it right after the clone. Staged-migration safety: a clone of an ACTIVE or stopped rule lands ACTIVE, and a cloned Button Controller's child Button Rules react to live button events. Re-enable via hub_set_app_disabled(disabled=false)."],
                    confirm: [type: "boolean", description: "Must be true."]
                ],
                // "sourceAppId OR appId" can't be a schema-level anyOf (Anthropic's
                // input_schema validator rejects top-level anyOf/oneOf/allOf); enforced
                // at runtime in toolCloneNativeApp. sourceAppId's description documents the OR.
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_export_native_app",
            description: """Export a classic native automation app (not a Button Rule on its own or a parent app such as Rule Machine) to its canonical JSON shape via Hubitat's first-party appCloner — a self-contained document that round-trips cleanly through hub_import_native_app.[[FLAT_TRIM]] The exported JSON is the same format Hubitat's UI 'Export' button produces. Use for: (1) backup before risky edits, (2) edit-as-text workflows that materialize the rule, mutate the JSON, and re-import as a new rule, (3) hub-to-hub transfer.[[/FLAT_TRIM]] Pass saveAs to also write the JSON to the hub's File Manager[[FLAT_TRIM]] (e.g. for HPM-style distribution)[[/FLAT_TRIM]]. Requires the Write master (no confirm/backup required).[[FLAT_TRIM]] Export instantiates a cloner app and persists, so it counts as a write.[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    sourceAppId: [type: "integer", description: "Installed-app ID of the rule/app to export. (alias: appId)"],
                    appId: [type: "integer", description: "Alias for sourceAppId."],
                    saveAs: [type: "string", description: "Optional File Manager filename (.json or .txt). When provided, the export is also written to /local/<saveAs>."],
                ]
            ]
        ],
        [
            name: "hub_import_native_app",
            description: """Create a new rule/app from a previously-exported JSON via Hubitat's first-party appCloner.[[FLAT_TRIM]] Pair with hub_export_native_app for round-trip edits or backup/restore workflows.[[/FLAT_TRIM]] Pass jsonContent (the exported JSON string) OR fromFile (a File Manager filename written by hub_export_native_app). Pass parentHintAppId — any existing rule id under the parent you expect[[FLAT_TRIM]] (e.g. another RM rule for an RM import); the cloner opens on it, and the hub places the copy by its app type[[/FLAT_TRIM]]. Refused when the hub's own app of the export's parent type is on Protected apps. Requires the Write master + confirm=true (+ a recent backup).""",
            inputSchema: [
                type: "object",
                properties: [
                    jsonContent: [type: "string", description: "The exported JSON content. Either jsonContent or fromFile is required."],
                    fromFile: [type: "string", description: "File Manager filename to read the JSON from."],
                    parentHintAppId: [type: "integer", description: "Any existing rule's id under the parent app you expect.[[FLAT_TRIM]] The hub places the copy by its app type, not by this: one that lands under another parent returns success:false with importedAppIds.[[/FLAT_TRIM]]"],
                    newName: [type: "string", description: "Label for the imported app.[[FLAT_TRIM]] If omitted, the import keeps the original's name, and Rule Machine shows its status tag, such as (Paused), once.[[/FLAT_TRIM]]"],
                    stageDisabled: [type: "boolean", description: "true = disable the new app AND every DESCENDANT under it right after the import (staged-migration safety: an import keeps the original's pause state, so a copy of an ACTIVE or stopped rule lands running until then). Re-enable via hub_set_app_disabled(disabled=false)."],
                    confirm: [type: "boolean", description: "Must be true."]
                ],
                // "jsonContent OR fromFile" is enforced at runtime in
                // toolImportNativeApp (throws IllegalArgumentException) rather
                // than via a schema-level anyOf: Anthropic's MCP input_schema
                // validator rejects top-level anyOf/oneOf/allOf with HTTP 400
                // (first surfaced via Haiku 4.5; Sonnet/Opus accept the same
                // shape, but the constraint applies to every model going
                // forward). Tool + property descriptions document the OR for
                // LLM tool-selection.
                required: ["parentHintAppId", "confirm"]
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

private Map _mrtrCloneNativeAppSlice(Map rec, Map outerArgs) {
    Map args = _mrtrLeafArguments(rec.outerTool?.toString(), rec.leafTool?.toString(), outerArgs) as Map
    // Deep copy: the staging phases append to the checkpoint's own lists, and a
    // shallow copy would land those appends in the shared requestState record
    // before the slice decides what to store.
    Map cp = (rec.checkpoint instanceof Map) ? _mrtrCopyMap(rec.checkpoint as Map) : null
    if (cp == null) {
        requireDestructiveConfirm(args?.confirm)
        def rawSource = (args?.sourceAppId != null) ? args.sourceAppId : args?.appId
        if (rawSource == null) throw new IllegalArgumentException("sourceAppId (or appId) is required")
        Integer sourceAppId = normalizeRuleId(rawSource)
        String newName = args?.newName?.toString()?.trim()
        Map sourceCfg = _appClonerNamedApp("Source app", sourceAppId)
        Integer parentAppId = null
        try {
            parentAppId = sourceCfg.app.parentAppId != null ? sourceCfg.app.parentAppId.toString() as Integer : null
        } catch (NumberFormatException ignored) {
            mcpLog("warn", "rm-native", "hub_clone_native_app: source ${sourceAppId} parentAppId not numeric: ${sourceCfg.app.parentAppId}")
        }
        if (parentAppId == null) {
            throw new IllegalArgumentException("Source app ${sourceAppId} has no numeric parentAppId. MCP cannot safely discover its clone; pass a child of the target parent app.")
        }
        _requireUnprotectedAppMutation(parentAppId, "clone or import a child app under")
        def initRes = _appClonerInit(sourceAppId, "cloneRuleButton")
        if (initRes.error) return initRes
        cp = [phase: "clone_clicks", clonerAppId: initRes.clonerAppId,
              referrer: initRes.referrer, configUrl: initRes.configUrl,
              sourceAppId: sourceAppId, origLabel: _appClonerOrigLabel(sourceCfg.settings),
              parentAppId: parentAppId, newName: newName,
              stageDisabled: args?.stageDisabled == true]
        return _mrtrControl("clone_native_app", cp)
    }

    Integer clonerAppId = cp.clonerAppId as Integer
    try {
        if (cp.phase != "stage_disable") _requireUnprotectedAppMutation(cp.parentAppId, "clone or import a child app under")
        if (cp.phase == "clone_clicks") {
            _appClonerClickClone(clonerAppId, cp.referrer?.toString(), cp.configUrl?.toString())
            cp.phase = "clone_commit"
            return _mrtrControl("clone_native_app", cp)
        }
        if (cp.phase == "clone_commit") {
            Map made = _appClonerCommitImportRule(clonerAppId, cp.sourceAppId as Integer,
                cp.newName?.toString() ?: cp.origLabel?.toString(), cp.referrer?.toString(), cp.configUrl?.toString(),
                cp.parentAppId as Integer)
            Integer newAppId = made.newAppId
            String note = "Cloned source ${cp.sourceAppId} -> new app ${newAppId}${cp.newName ? " (renamed to '${cp.newName}')" : ""}. Use hub_set_rule for RM rules and hub_set_native_app for other classic apps. A copy of a stopped rule runs: stop it with hub_call_rule(action='stop')."
            def baseResult = [success: true, sourceAppId: cp.sourceAppId, clonerAppId: clonerAppId, note: note] + made
            Map stagePlan = cp.stageDisabled == true ? _appClonerStagePlan(newAppId, made.importedAppIds) : null
            if (!stagePlan?.targets) {
                _appClonerCleanup(clonerAppId)
                return baseResult
            }
            cp.phase = "stage_disable"
            cp.newAppId = newAppId
            cp.stageTargets = stagePlan.targets
            cp.stageFailures = stagePlan.failures
            cp.stagedDisabled = []
            cp.baseResult = baseResult
            return _mrtrControl("clone_native_app", cp)
        }
        if (cp.phase == "stage_disable") return _mrtrAppClonerStageSlice(cp, "clone")
        throw new IllegalStateException("Unknown clone continuation phase '${cp.phase}'")
    } catch (Exception e) {
        _appClonerCleanup(clonerAppId)
        if (e instanceof IllegalArgumentException) throw e
        return _appClonerFailed(e)
    }
}

private Map _mrtrImportNativeAppSlice(Map rec, Map outerArgs) {
    Map args = _mrtrLeafArguments(rec.outerTool?.toString(), rec.leafTool?.toString(), outerArgs) as Map
    // Deep copy: the staging phases append to the checkpoint's own lists, and a
    // shallow copy would land those appends in the shared requestState record
    // before the slice decides what to store.
    Map cp = (rec.checkpoint instanceof Map) ? _mrtrCopyMap(rec.checkpoint as Map) : null
    if (cp == null) {
        requireDestructiveConfirm(args?.confirm)
        if (args?.parentHintAppId == null) {
            throw new IllegalArgumentException("parentHintAppId is required (any existing rule's id under the target parent — used to seed the cloner)")
        }
        Integer parentHintAppId = normalizeRuleId(args.parentHintAppId)
        String newName = args?.newName?.toString()?.trim()
        String jsonContent = args?.jsonContent?.toString()
        if (!jsonContent && args?.fromFile) {
            try { jsonContent = new String(downloadHubFile(args.fromFile.toString()), "UTF-8") }
            catch (Exception e) { throw new IllegalArgumentException("Cannot read fromFile '${args.fromFile}': ${e.message}") }
        }
        if (!jsonContent) throw new IllegalArgumentException("jsonContent or fromFile is required")
        def parsed
        try { parsed = new groovy.json.JsonSlurper().parseText(jsonContent) }
        catch (Exception e) { throw new IllegalArgumentException("jsonContent is not valid JSON: ${e.message}") }
        def replacements = (parsed instanceof Map) ? parsed.appReplacements : null
        if (!(replacements instanceof Map) || replacements.isEmpty()) {
            throw new IllegalArgumentException("jsonContent does not contain an appReplacements map — not an appCloner export")
        }
        Integer originalSourceId
        try { originalSourceId = ((replacements.keySet() as List)[0]).toString() as Integer }
        catch (Exception e) { throw new IllegalArgumentException("Could not extract original source id from appReplacements: ${e.message}") }
        String originalLabel = replacements.get(originalSourceId.toString())?.appLabel?.toString()
        Map hintCfg = _appClonerNamedApp("parentHintAppId", parentHintAppId)
        Integer parentAppId = null
        try { parentAppId = hintCfg.app.parentAppId?.toString() as Integer }
        catch (NumberFormatException ignored) {
            mcpLog("warn", "rm-native", "hub_import_native_app: parentHintAppId ${parentHintAppId} parentAppId not numeric: ${hintCfg.app.parentAppId}")
        }
        if (parentAppId == null) {
            throw new IllegalArgumentException("parentHintAppId ${parentHintAppId} has no numeric parentAppId — pass a child of the target parent app")
        }
        List parentTypes = _appClonerParentTypes(replacements as Map)
        _requireUnprotectedImport(parentAppId, parentTypes)
        def initRes = _appClonerInit(parentHintAppId)
        if (initRes.error) return initRes
        Integer clonerAppId = initRes.clonerAppId as Integer
        try {
            String configUrl = initRes.configUrl?.toString()
            _appClonerSubmitForm(clonerAppId, "main", "source", configUrl, configUrl,
                [("settings[ruleUpload]".toString()): jsonContent])
            cp = [phase: "import_commit", clonerAppId: clonerAppId,
                  referrer: configUrl, configUrl: configUrl,
                  parentAppId: parentAppId, parentTypes: parentTypes,
                  originalSourceId: originalSourceId, originalLabel: originalLabel,
                  origLabel: _appClonerOrigLabel(parsed.appData?.get(originalSourceId.toString())?.appSettings),
                  contentLength: jsonContent.length(), newName: newName,
                  stageDisabled: args?.stageDisabled == true]
            return _mrtrControl("import_native_app", cp)
        } catch (Exception e) {
            _appClonerCleanup(clonerAppId)
            return _appClonerFailed(e)
        }
    }

    Integer clonerAppId = cp.clonerAppId as Integer
    try {
        if (cp.phase != "stage_disable") _requireUnprotectedImport(cp.parentAppId, cp.parentTypes as List)
        if (cp.phase == "import_commit") {
            Map made = _appClonerCommitImportRule(clonerAppId, cp.originalSourceId as Integer,
                cp.newName?.toString() ?: cp.origLabel?.toString(), cp.referrer?.toString(), cp.configUrl?.toString(),
                cp.parentAppId as Integer)
            Integer newAppId = made.newAppId
            String note = "Imported '${cp.origLabel ?: cp.originalLabel ?: 'app'}' as new app ${newAppId}${cp.newName ? " (renamed to '${cp.newName}')" : ""}. Use hub_set_rule for RM rules and hub_set_native_app for other classic apps."
            def baseResult = [success: true, clonerAppId: clonerAppId, originalSourceId: cp.originalSourceId,
                              originalLabel: cp.originalLabel, contentLength: cp.contentLength, note: note] + made
            Map stagePlan = cp.stageDisabled == true ? _appClonerStagePlan(newAppId, made.importedAppIds) : null
            if (!stagePlan?.targets) {
                _appClonerCleanup(clonerAppId)
                return baseResult
            }
            cp.phase = "stage_disable"
            cp.newAppId = newAppId
            cp.stageTargets = stagePlan.targets
            cp.stageFailures = stagePlan.failures
            cp.stagedDisabled = []
            cp.baseResult = baseResult
            return _mrtrControl("import_native_app", cp)
        }
        if (cp.phase == "stage_disable") return _mrtrAppClonerStageSlice(cp, "import")
        throw new IllegalStateException("Unknown import continuation phase '${cp.phase}'")
    } catch (Exception e) {
        _appClonerCleanup(clonerAppId)
        if (e instanceof IllegalArgumentException) throw e
        return _appClonerFailed(e)
    }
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
    _appClonerCleanup(cp.clonerAppId as Integer)
    return result
}
