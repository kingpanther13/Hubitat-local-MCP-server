library(name: "McpCodeManagementLib", namespace: "mcp", author: "kingpanther13", description: "App/driver/library code management tool implementations (list/source/install/update/delete, app config + pages, device dependents) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// hub_list_apps: refuses a scope it does not know, and arguments the chosen scope ignores, before any hub read.
def toolListApps(args) {
    String scope = (args?.scope == null) ? "instances" : args.scope.toString()
    if (!(scope in ["instances", "types"])) throw new IllegalArgumentException("scope must be 'instances' or 'types' (got '${scope}').")
    _requireJsonBooleans(args, ["includeHidden"])
    if (scope == "instances") return toolListInstalledApps(args)
    // includeHidden=false is the declared default, which a client may fill in on every call.
    def wrong = ["filter", "includeHidden"].findAll { args?.get(it) != null && !(it == "includeHidden" && args.get(it) == false) }
    if (wrong) throw new IllegalArgumentException("${wrong.join(' and ')} appl${wrong.size() == 1 ? 'ies' : 'y'} only to scope='instances'. Call again without ${wrong.size() == 1 ? 'it' : 'them'}, or with scope='instances'.")
    return toolListHubApps(args)
}

// A quoted "false" is truthy and a quoted "true" is not == true, so a flag that is not a JSON boolean is refused.
private void _requireJsonBooleans(args, List keys, String prefix = "") {
    def bad = keys.find { args?.get(it) != null && !(args.get(it) instanceof Boolean) }
    if (bad) throw new IllegalArgumentException("${prefix}${bad} must be a JSON boolean (true or false, unquoted), got '${args.get(bad)}'. Nothing was changed.".toString())
}

// Parsed JSON of a code list or a single code record. Throws with the reason when the hub answers nothing or not JSON.
def _codeListJson(String path, Map query = null) {
    def text = hubInternalGet(path, query)
    if (!text) throw new RuntimeException("the hub returned an empty response")
    try {
        return new groovy.json.JsonSlurper().parseText(text)
    } catch (Exception e) {
        throw new RuntimeException("the hub's answer was not JSON")
    }
}

private Map _codeListFailure(String tool, String what, String reason) {
    mcpLogError("hub-admin", "${tool} could not read ${what}: ${reason}")
    return [success: false, error: "Could not read the ${what} from the hub: ${reason}.".toString(),
            note: "Nothing was listed. Retry in a moment; if it keeps failing, check that the hub's web UI opens and shows its code pages."]
}

private Map _pagedList(Map result, String key, cursor, String tool) {
    if (cursor == null) return result
    def paged = _paginateList(result[key], cursor, 50, tool)
    result.total = result[key].size()
    result.put(key, paged.page)
    result.count = paged.page.size()
    if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    return result
}

def toolListHubApps(args) {
    // /hub2/userAppTypes is the Apps Code registry: every user code DEFINITION with its
    // class id + usedBy, including child-app templates that have zero running instances.
    // It omits `menu` and the built-in types entirely, so both are layered on from
    // /hub2/appsList (the payload the Apps admin page itself loads) via _appTypeEnrichment().
    def parsed
    try {
        parsed = _codeListJson("/hub2/userAppTypes")
    } catch (Exception e) {
        return _codeListFailure("hub_list_apps", "Apps Code list", e.message)
    }
    if (!(parsed instanceof List)) return _codeListFailure("hub_list_apps", "Apps Code list", "the answer was not a list")
    def enrich = _appTypeEnrichment()
    def types = []
    parsed.each { t -> if (t instanceof Map) types << _projectAppType(t, false, enrich) }
    // Built-in types never appear in the code registry; append them so a caller can answer
    // "community vs built-in" over ALL app types in one call.
    enrich.builtIn.each { t -> if (t instanceof Map) types << _projectAppType(t, true, enrich) }
    if (args?.nameFilter) types = _nameFiltered(types, args.nameFilter)
    def result = [apps: types, count: types.size()]
    if (enrich.note) result.note = enrich.note
    return _pagedList(result, "apps", args?.cursor, "hub_list_apps")
}

def _appTypeEnrichment() {
    // Read /hub2/appsList once to supply what the Apps Code registry cannot: the `menu` tab
    // (Apps/Automations/Integrations) each app type declares and the catalog of built-in
    // (systemAppTypes) types. Returns menu lookups keyed by both class id and namespace+name
    // (the appsList catalog and the code registry share the app-type class id; ns+name is a
    // fallback), the built-in type list, and a `note` when the enrichment could not be read
    // (best-effort: a failure just leaves community menus null and omits built-in types).
    def out = [menuById: [:], menuByNsName: [:], builtIn: [], note: null]
    try {
        def txt = hubInternalGet("/hub2/appsList")
        def parsed = txt ? new groovy.json.JsonSlurper().parseText(txt) : null
        if (parsed instanceof Map && (parsed.userAppTypes != null || parsed.systemAppTypes != null)) {
            def catalog = []
            def notes = []
            // Enrich from whichever list is valid. appsList supplies only the `menu` tab and the
            // built-in catalog; community types themselves come from /hub2/userAppTypes, so a missing
            // appsList.userAppTypes only nulls their menu -- it does NOT drop them from the listing.
            if (parsed.userAppTypes instanceof List) catalog += parsed.userAppTypes
            else notes << "community app types are still listed (from the code registry) but without their menu tab"
            if (parsed.systemAppTypes instanceof List) catalog += parsed.systemAppTypes
            else notes << "built-in app types are missing from this list, so retry before concluding that one is absent"
            if (notes) out.note = "/hub2/appsList did not return a usable list this call; " + notes.join("; ") + "."
            catalog.each { e ->
                if (e instanceof Map) {
                    if (e.id != null) out.menuById[e.id.toString()] = e.menu
                    if (e.namespace != null && e.name != null) {
                        def ns = e.namespace.toString()
                        if (!out.menuByNsName.containsKey(ns)) out.menuByNsName[ns] = [:]
                        out.menuByNsName[ns][e.name.toString()] = e.menu
                    }
                }
            }
            if (parsed.systemAppTypes instanceof List) out.builtIn = parsed.systemAppTypes.findAll { it instanceof Map }
        } else {
            out.note = _appTypeEnrichmentNote(txt ? "an unexpected shape" : "an empty response")
        }
    } catch (Exception e) {
        out.note = _appTypeEnrichmentNote(e.message)
    }
    if (out.note) mcpLog("warn", "hub-admin", "hub_list_apps: ${out.note}")
    return out
}

private String _appTypeEnrichmentNote(String reason) {
    return "Built-in app types are missing from this list and community types have no menu tab: the hub's app catalog could not be read (${reason}). Retry before concluding that a built-in app is absent.".toString()
}

def _projectAppType(Map t, boolean builtIn, Map enrich) {
    // Project one app-type entry: preserve every native field the hub returned, add the
    // built-in-vs-community flags (system / isBuiltIn), and guarantee a `menu` key. `menu` is
    // the Apps/Automations/Integrations tab an app declares in its definition() block: taken
    // inline when the entry already carries it (built-in appsList entries do), else resolved
    // from the enrichment maps by class id then namespace+name. A type that declares none — or
    // that the appsList catalog does not list (e.g. a child-app template) — is surfaced as null
    // (no invented default).
    def out = [:]
    out.putAll(t)
    out.system = builtIn
    out.isBuiltIn = builtIn
    if (!out.containsKey("menu")) {
        def m = null
        if (enrich != null) {
            m = enrich.menuById?.get(t?.id?.toString())
            if (m == null && t?.namespace != null && t?.name != null) {
                m = enrich.menuByNsName?.get(t.namespace.toString())?.get(t.name.toString())
            }
        }
        out.menu = m
    }
    return out
}

private List _nameFiltered(List rows, filter, boolean matchType = false) {
    // Rows whose name (and, for app instances, app type) contains the filter, ignoring case and the hub's HTML. A
    // Button Rule is named after its button, so only its type ("Button Rule-5.1") finds it.
    String f = filter?.toString()?.trim()?.toLowerCase()
    if (!f) return rows
    return rows.findAll { row -> row instanceof Map && (matchType ? [row.name, row.type] : [row.name]).any { (stripAppConfigHtml(it) ?: "").toLowerCase().contains(f) } }
}

def toolListHubDrivers(args) {
    def cursor = args?.cursor
    def include = (args?.include ?: "user").toString().toLowerCase()
    if (!(include in ["user", "all"])) throw new IllegalArgumentException("include must be 'user' or 'all' (got '${args.include}').")
    // The full catalog is larger than the cloud relay's response cap, so include='all' always pages;
    // a call without a cursor gets page one.
    if (include == "all" && cursor == null) cursor = ""
    def drivers
    if (include == "all") {
        // Full instantiable driver-type catalog -- built-in "system" + "virtual" + user drivers (the
        // superset the device add/edit picker uses). Each id is the deviceTypeId hub_create_device takes;
        // hub_manage_virtual_device(customDriver) takes the entry's namespace + name instead.
        def parsed
        try {
            parsed = _codeListJson("/device/drivers")
        } catch (Exception e) {
            return _codeListFailure("hub_list_drivers", "driver catalog", e.message)
        }
        if (!(parsed instanceof Map) || !(parsed.drivers instanceof List)) return _codeListFailure("hub_list_drivers", "driver catalog", "the answer had no driver list")
        drivers = []
        parsed.drivers.each { d ->
            if (!(d instanceof Map) || d.type == "dep" || d.category == "Hidden") return
            def nm = d.name?.toString() ?: ""
            // The hub's own Add Device page files a system driver named "Virtual ..." under Virtual.
            def bucket = (d.type == "usr") ? "user" : (nm.startsWith("Virtual") ? "virtual" : "system")
            drivers << [id: d.id?.toString(), name: nm, namespace: d.namespace, bucket: bucket]
        }
    } else {
        try {
            drivers = _codeListJson("/hub2/userDeviceTypes")
        } catch (Exception e) {
            return _codeListFailure("hub_list_drivers", "Drivers Code list", e.message)
        }
        if (!(drivers instanceof List)) return _codeListFailure("hub_list_drivers", "Drivers Code list", "the answer was not a list")
    }
    if (args?.nameFilter) drivers = _nameFiltered(drivers, args.nameFilter)
    return _pagedList([drivers: drivers, count: drivers.size(), include: include], "drivers", cursor, "hub_list_drivers")
}

def toolListLibraries(args) {
    def parsed
    try {
        parsed = _codeListJson("/hub2/userLibraries")
    } catch (Exception e) {
        return _codeListFailure("hub_list_libraries", "Libraries Code list", e.message)
    }
    if (!(parsed instanceof List)) return _codeListFailure("hub_list_libraries", "Libraries Code list", "the answer was not a list")
    // Summaries only: the source is read with hub_get_source(type='library', id=N).
    def libraries = parsed.findAll { it instanceof Map }.collect { lib ->
        def row = [id: lib.id?.toString(), name: lib.name, namespace: lib.namespace, version: lib.version,
                   usedByAppTypes: lib.usedByAppTypes, usedByDeviceTypes: lib.usedByDeviceTypes]
        if (lib.containsKey("lastModified")) row.lastModified = lib.lastModified
        row
    }
    def result = [libraries: libraries, count: libraries.size()]
    def noId = libraries.count { it.id == null }
    if (noId > 0) {
        result.note = "${noId} librar${noId == 1 ? 'y' : 'ies'} returned by the hub had no id and cannot be read with hub_get_source.".toString()
    }
    return _pagedList(result, "libraries", args?.cursor, "hub_list_libraries")
}

// NOT private: list filters and response builders call it from inside closures, and a closure
// resolves owner calls through the metaClass, which does not expose private methods.
String stripAppConfigHtml(value) {
    if (value == null) return null
    def s = stripHtmlTags(value.toString())
    // Decode the common HTML entities Hubitat escapes user-typed names with: a
    // rule the user named "Heat On <67" is stored (and listed) as "Heat On &lt;67".
    // Decode &amp; LAST so a double-encoded entity doesn't collapse (e.g. "&amp;lt;"
    // must stay "&lt;", not become "<").
    if (s.contains("&")) {
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", '"')
             .replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
             .replace("&amp;", "&")
    }
    return s.trim()
}

private stripOptionsHtml(options) {
    if (options instanceof List) {
        def out = []
        for (entry in options) {
            if (entry instanceof Map) {
                def cleaned = [:]
                entry.each { k, v -> cleaned.put(k, (v instanceof String) ? stripAppConfigHtml(v) : v) }
                out << cleaned
            } else {
                out << entry
            }
        }
        return out
    }
    if (options instanceof Map) {
        def cleaned = [:]
        options.each { k, v -> cleaned.put(k, (v instanceof String) ? stripAppConfigHtml(v) : v) }
        return cleaned
    }
    return options
}

// A 404/410 from a configure or summary read means the app is gone or is an install shell whose
// page cannot render; any other failure returns null. HttpResponseException is duck-typed off the
// exception because it fails to load on the test classpath.
private Map _appConfigNotFound(Exception e, String path, String appIdStr) {
    Integer st = null
    try { st = e.response?.status as Integer } catch (Exception ignored) { st = null }
    if (st != 404 && st != 410) return null
    mcpLog("warn", "hub-admin", "hub_get_app_config app ${appIdStr} not found (HTTP ${st} from ${path})")
    return [success: false, error: "${_appMissingText(appIdStr)} (HTTP ${st} from ${path})".toString(), note: _appConfigNote("Check the id with hub_get_app_config(summary=true) or hub_list_apps(scope='instances')"), appId: appIdStr as Integer, fingerprint: 'app not found (404)', status: st]
}

private String _appConfigNote(String step) {
    return "${step}; see hub_get_tool_guide(section='builtin_app_tools_apps').".toString()
}

def toolGetAppConfig(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->

        if (args?.appId == null || args.appId.toString().trim() == "") {
            throw new IllegalArgumentException("appId is required")
        }
        def appIdStr = args.appId.toString().trim()
        if (!appIdStr.isInteger()) {
            throw new IllegalArgumentException("appId must be numeric: ${appIdStr}")
        }

        def pageName = args?.pageName?.toString()?.trim()
        if (pageName && !pageName.matches(/[A-Za-z0-9_]+/)) {
            throw new IllegalArgumentException("pageName must be alphanumeric/underscore only: ${pageName}")
        }

        boolean includeSettings = args?.includeSettings == true
        boolean includeStatus = args?.includeStatus == true
        if (args?.stateKeys != null) return _appConfigStateEntries(appIdStr as Integer, args.stateKeys, args.cursor)
        if (args?.cursor != null) throw new IllegalArgumentException("cursor goes with stateKeys only: it continues a stateKeys read")

        // The thin per-app record renders no page, so it stays cheap on apps with expensive pages.
        if (args?.summary == true) {
            def summaryPath = "/installedapp/json/${appIdStr}"
            mcpLog("info", "hub-admin", "hub_get_app_config appId=${appIdStr} summary mode")
            def summaryText
            try {
                summaryText = hubInternalGet(summaryPath, null, 30)
            } catch (Exception e) {
                Map gone = _appConfigNotFound(e, summaryPath, appIdStr)
                if (gone) return gone
                mcpLogError("hub-admin", "hub_get_app_config summary fetch failed", e)
                return [success: false, error: "Failed to fetch app summary [${e.class.simpleName}]: ${e.message}", note: _appConfigNote('Retry once; if it fails again, check that the hub answers with hub_get_info'), appId: appIdStr as Integer]
            }
            if (!summaryText) {
                return [success: false, error: "Empty response from ${summaryPath}.", note: _appConfigNote('Retry once; if it fails again, read the app without summary=true'), appId: appIdStr as Integer]
            }
            def summaryParsed
            try {
                summaryParsed = new groovy.json.JsonSlurper().parseText(summaryText)
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_get_app_config summary JSON parse failed", e)
                return [success: false, error: "Failed to parse app summary JSON: ${e.message}", note: _appConfigNote('Retry once; if it fails again, read the app without summary=true'), appId: appIdStr as Integer]
            }
            if (!(summaryParsed instanceof Map)) {
                return [success: false, error: "Unexpected response shape: the app summary is not a JSON object.", note: _appConfigNote('Retry once; if it fails again, read the app without summary=true'), appId: appIdStr as Integer, fingerprint: "top-level not a Map"]
            }
            def summaryResult = [:]
            summaryResult.putAll(summaryParsed)
            // The record names the app's type but not its namespace; the installed app itself carries both.
            try { summaryResult.namespace = getAppByAppId(appIdStr as Long)?.appType?.namespace?.toString() }
            catch (Exception lookup) { mcpLog("warn", "hub-admin", "hub_get_app_config app ${appIdStr}: type namespace unreadable: ${lookup.message}") }
            summaryResult.success = true
            summaryResult.endpoint = summaryPath
            if (includeStatus) _appConfigAttachStatus(summaryResult, appIdStr as Integer)
            return summaryResult
        }

        def path = "/installedapp/configure/json/${appIdStr}"
        if (pageName) path += "/${pageName}"

        mcpLog("info", "hub-admin", "hub_get_app_config appId=${appIdStr} page=${pageName ?: 'main'} includeSettings=${includeSettings}")

        def responseText
        try {
            responseText = hubInternalGet(path, null, 30)
        } catch (Exception e) {
            Map gone = _appConfigNotFound(e, path, appIdStr)
            if (gone) return gone
            mcpLogError("hub-admin", "hub_get_app_config fetch failed", e)
            return [success: false, error: "Failed to fetch app config [${e.class.simpleName}]: ${e.message}", note: _appConfigNote('Retry once; if it fails again, check that the hub answers with hub_get_info'), appId: appIdStr as Integer]
        }

        if (!responseText) {
            return [success: false, error: "Empty response from ${path}.", note: _appConfigNote('Retry once; if it fails again, check that the app still exists with hub_get_app_config(summary=true)'), appId: appIdStr as Integer]
        }

        def parsed
        try {
            parsed = new groovy.json.JsonSlurper().parseText(responseText)
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_get_app_config JSON parse failed", e)
            return [success: false, error: "Failed to parse app config JSON: ${e.message}", note: _appConfigNote('Retry once; if it fails again, check that the app still exists with hub_get_app_config(summary=true)'), appId: appIdStr as Integer]
        }

        if (!(parsed instanceof Map)) {
            return [success: false, error: "Unexpected response shape: the page is not a JSON object.", note: _appConfigNote('Retry once; if it fails again, check that the app still exists with hub_get_app_config(summary=true)'), appId: appIdStr as Integer, fingerprint: "top-level not a Map"]
        }
        if (!(parsed.app instanceof Map)) {
            return [success: false, error: "Unexpected response shape: the page names no app.", note: _appConfigNote("Check the id with hub_list_apps(scope='instances')"), appId: appIdStr as Integer, fingerprint: "missing app"]
        }
        if (!(parsed.configPage instanceof Map)) {
            return [success: false, error: "Unexpected response shape: the page has no configPage.", note: _appConfigNote('Retry once; if it fails again, check that the app still exists with hub_get_app_config(summary=true)'), appId: appIdStr as Integer, fingerprint: "missing configPage"]
        }
        if (!(parsed.configPage.sections instanceof List)) {
            return [success: false, error: "This page has no sections to read.", note: _appConfigNote("Read the app's default page (omit pageName) and read another page from its page.hrefs"), appId: appIdStr as Integer, fingerprint: "sections not a list"] +
                (parsed.configPage.error ? _appConfigErrorMasked(appIdStr as Integer, parsed.configPage.error, parsed.settings instanceof Map ? parsed.settings : [:], [:],
                    [:], _rmIsEditableRuleType(parsed.app.appType instanceof Map ? parsed.app.appType.namespace : null, parsed.app.appType instanceof Map ? parsed.app.appType.name : null)) : [:])
        }

        def appTypeRaw = parsed.app.appType
        def appObj = [
            id: parsed.app.id,
            label: stripAppConfigHtml(parsed.app.trueLabel ?: parsed.app.label),
            name: parsed.app.name,
            appType: appTypeRaw instanceof Map ? [namespace: appTypeRaw.namespace, name: appTypeRaw.name, system: appTypeRaw.system == true, menu: appTypeRaw.menu] : null,
            disabled: parsed.app.disabled == true,
            parentAppId: parsed.app.parentAppId,
            installed: parsed.app.installed == true
        ]

        // The type's namespace is required, so a community app with a rule-like type name is not a rule.
        def appTypeNamespace = appTypeRaw instanceof Map ? appTypeRaw.namespace : null
        List typeNames = [appTypeRaw instanceof Map ? appTypeRaw.name : null, parsed.app.name]
        boolean isRmRule = typeNames.any { _rmIsRuleAppType(appTypeNamespace, it) }
        // RM keeps which rows are disabled in its state; the page only italicises them. Other rule versions, or unreadable
        // state, leave the page as the only marker.
        boolean rmHasDisabled = isRmRule
        if (isRmRule && typeNames.any { _rmIsEditableRuleType(appTypeNamespace, it) }) {
            try {
                Map rmState = _nrState(appIdStr as Long)
                rmHasDisabled = [rmState.disabledActions, rmState.disabledTriggers].any { it instanceof Collection && !it.isEmpty() }
            } catch (Exception unreadable) {
                mcpLog("warn", "hub-admin", "hub_get_app_config app ${appIdStr}: rule state unreadable (${unreadable.class.simpleName}: ${unreadable.message}); disabled rows read from the page")
            }
        }
        // Inputs and controls read as hub_set_native_app / hub_set_rule(operation:'form') return them, with the
        // same redaction: a page input is redacted by its own type or, outside a rule, by a credential-shaped name.
        Map formFields = null
        Map form = null
        String formError = null
        try {
            form = _nfPublic(_nfContext(appIdStr as Long, parsed as Map), [])
            formFields = form.get('fields').collectEntries { [(it.name): it] }
        } catch (IllegalStateException unmodelled) {
            mcpLog("warn", "hub-admin", "hub_get_app_config app ${appIdStr}: page form unreadable: ${unmodelled.message}")
            formError = unmodelled.message
        } catch (Exception unexpected) {
            mcpLogError("hub-admin", "hub_get_app_config app ${appIdStr}: page form read failed", unexpected)
            formError = "${unexpected.class.simpleName}: ${unexpected.message}".toString()
        }
        def passwordInputNames = [] as Set
        // Each page input's own type: the base of pageTypes below, so it types a setting the form gives no type for or could not read.
        Map pageInputTypes = [:]
        def sections = []
        def pageHrefs = []
        for (s in parsed.configPage.sections) {
            if (!(s instanceof Map)) continue
            def section = [title: stripAppConfigHtml(s.title), inputs: []]
            def paragraphs = []
            def components = []
            // The page renders a section from its body. Each input also appears in the section's input list,
            // which is read too, once per name, for a page whose body leaves an input out.
            List elements = (s.body instanceof List ? s.body : []) + (s.input instanceof List ? s.input.findAll { it instanceof Map && (it.element ?: 'input') == 'input' } : [])
            Set seen = [] as Set
            for (b in elements) {
                if (!(b instanceof Map)) continue
                String element = b.element?.toString() ?: 'input'
                if (element == 'input' && b.name && b.type != 'button') {
                    if (!seen.add(b.name.toString())) continue
                    if (b.type == 'password') passwordInputNames << b.name.toString()
                    if (b.type) pageInputTypes.put(b.name.toString(), b.type.toString())
                    section.inputs << _appConfigInput(b, formFields?.get(b.name.toString()), parsed.settings)
                } else if (element in ['label', 'mode']) {
                    Map appField = formFields?.get(element == 'mode' ? 'mode[mode]' : 'label')
                    if (appField) section.inputs << appField
                } else if (element == 'component' && b.name) {
                    components << [name: b.name, title: stripAppConfigHtml(b.title), description: stripAppConfigHtml(b.description)].findAll { k, v -> v }
                } else if (element == 'href' && (b.page || b.url)) {
                    // A link to an external page or a sub-page, with the summary the page prints under it. The page
                    // renders the external link whenever it has a url.
                    Map link = b.url ? [url: b.url.toString()] : [page: b.page.toString()]
                    link.title = _uiPlainTitle(b.title)
                    def description = stripAppConfigHtml(b.description)
                    if (description) link.description = description
                    List disabled = rmHasDisabled ? _appConfigDisabledRows(b.description) : []
                    if (disabled) link.disabled = disabled
                    pageHrefs << link
                } else if (element == 'paragraph') {
                    def rawHtml = (b.description ?: b.title)?.toString()
                    def text = args?.includeHtml == true ? rawHtml : stripAppConfigHtml(rawHtml)
                    if (!text) continue
                    List disabled = rmHasDisabled ? _appConfigDisabledRows(rawHtml) : []
                    paragraphs << (disabled ? [text: text, disabled: disabled] : text)
                }
            }
            if (paragraphs) section.paragraphs = paragraphs
            if (components) section.components = components
            sections << section
        }

        def children = (parsed.childApps instanceof List ? parsed.childApps : []).findAll { it instanceof Map }.collect { c ->
            [id: c.id, label: stripAppConfigHtml(c.label ?: c.name), name: c.name]
        }
        def childDevices = (parsed.childDevices instanceof List ? parsed.childDevices : []).findAll { it instanceof Map }.collect { d ->
            [id: d.id, name: stripAppConfigHtml(d.label ?: d.name)]
        }
        Map modeNames = parsed.modeMap instanceof Map ? parsed.modeMap : [:]
        appObj.restrictedModes = _nfAppValue(parsed as Map, true).collect { id -> [value: id, label: modeNames.get(id)?.toString()] }

        def result = [
            success: true,
            app: appObj,
            page: [
                name: parsed.configPage.name,
                title: stripAppConfigHtml(parsed.configPage.title),
                install: parsed.configPage.install == true,
                refreshInterval: parsed.configPage.refreshInterval,
                sections: sections
            ],
            childApps: children,
            childDevices: childDevices,
            endpoint: path
        ]
        if (parsed.configPage.error) result.configPageError = parsed.configPage.error
        if (pageHrefs) result.page.hrefs = pageHrefs
        if (pageName && parsed.configPage.name != null && parsed.configPage.name.toString() != pageName) {
            String formTool = isRmRule ? "hub_set_rule" : "hub_set_native_app"
            result.pageNote = "The hub rendered '${parsed.configPage.name}' instead of '${pageName}'; this app reaches that page only through its own link: open it with ${formTool}(operation:'form') and activate the href.".toString()
        }
        if (form != null) {
            result.controls = form.get('controls')
            // The page parts a form workflow cannot drive, such as another app's create button.
            if (form.get('unsupported')) result.unsupported = form.get('unsupported')
        } else {
            result.formError = formError
            result.note = _appConfigNote("Input values and controls are withheld: ${formError}. Read the stored values with includeSettings=true")
        }

        // A rule's page repeats its HTTP action URLs, custom action parameters and local variables (the locals table in a
        // control's title too), so they are masked there as in settings.
        Map lock = _ruleLockParams(parsed.settings instanceof Map ? parsed.settings : [:])
        result.page = _ruleSecretsMasked(result.page, _ruleLockOnPage(lock, [result.page, result.controls]))
        if (result.controls != null) result.controls = _ruleSecretsMasked(result.controls, lock)
        // One App Status read serves includeSettings, includeStatus, the page-text check and a page error.
        Map fetched = [:]
        int settingsCount = (parsed.settings instanceof Map) ? parsed.settings.size() : 0
        result.settingsKeyCount = settingsCount
        if (includeSettings) {
            def rawSettings = (parsed.settings instanceof Map) ? parsed.settings : [:]
            if (!rawSettings || !_redactsCredentials()) {
                result.settings = rawSettings
            } else {
                // configure/json carries no types for settings declared on other pages. statusJson lists
                // every setting with its type, passwords included; only the App Status page hides those
                // rows, so one extra GET covers all pages. Without it a
                // password named outside the credential-name pattern cannot be told apart, so fail
                // closed: withhold the map rather than return it partly redacted.
                Map settingTypes = _appConfigSettingTypes(appIdStr as Integer, fetched)
                // A value the types do not cover and no safe rule classifies is the same gap: fail closed.
                List untyped = settingTypes == null ? [] : rawSettings.findAll { k, v ->
                    String key = k?.toString()
                    !passwordInputNames.contains(key) && !settingTypes.containsKey(key) && !_appConfigEmptyValue(v) && !(v instanceof Boolean) && (isRmRule || !_appConfigSecretName(key))
                }.keySet().collect { it.toString() }
                if (settingTypes == null) {
                    result.settingsNote = "Raw settings withheld: the app's setting types could not be read from /installedapp/statusJson/${appIdStr}, so password values could not be identified for redaction. Retry; the config page above is unaffected.".toString()
                } else if (untyped) {
                    mcpLog("warn", "hub-admin", "hub_get_app_config: statusJson for app ${appIdStr} types none of ${untyped}; raw settings withheld")
                    result.settingsNote = "Raw settings withheld: /installedapp/statusJson/${appIdStr} carries no type for ${untyped.take(5).join(', ')}${untyped.size() > 5 ? " and ${untyped.size() - 5} more" : ''}, so a password among them could not be told apart. Retry; the config page above is unaffected.".toString()
                } else {
                    def redactedPw = _appConfigRedactedMarker()
                    def redacted = [:]
                    rawSettings.each { k, v ->
                        String key = k?.toString()
                        String type = passwordInputNames.contains(key) ? "password" : settingTypes.get(key)
                        redacted.put(k, _appConfigIsSecretSetting(key, type, v, isRmRule) ? redactedPw : v)
                    }
                    result.settings = _ruleSecretsMasked(redacted, lock)
                    result.settingsRedactionNote = "Secret values read ${redactedPw}: every setting the hub types as a password, on any page of the app, plus free-text settings whose names look like credentials (not in a Rule Machine rule or Button Rule, whose setting names come from the app: password, passwd, pwd, psw, pass, passphrase, passcode, secret, token, API/access/private key, credential, psk, cookie, session, bearer, a PIN, or a code named for a lock, user, alarm, keypad, installer or similar), the value of a URL query parameter named like one (an HTTP action's apikey= or token=; key= or sig= is shown), the password in a URL's user:password@, and every parameter of a lock-code custom action (setCode) and any of four or more digits on another lock or keypad action, here and in the page text. Other free-text values are not recognised, so masking is best effort; harmless page text equal to a hidden value is hidden too. OAuth accessToken settings follow the Hide access tokens setting instead. Empty values are shown as-is. Turn off Hide passwords and credentials in the MCP app's settings to read them.".toString()
                }
            }
        } else if (settingsCount > 0) {
            result.settingsNote = "Raw settings omitted; pass includeSettings=true to include them."
        }
        // A failed status read is not repeated in the same call: a slow failure would wait again each time.
        if (includeStatus && fetched.status == null && fetched.statusError == null) {
            try { fetched.status = _rmFetchStatusJson(appIdStr as Integer) }
            catch (Exception unread) { fetched.statusError = unread }
        }
        if (includeStatus) _appConfigAttachStatus(result, appIdStr as Integer, fetched.statusError ?: fetched.status)
        // A rule's page prints its local variables and other stored values as plain text (the locals table), so a value
        // masked in this response's settings or appState is masked in the page too.
        // Each hidden value -> the marker that stands in for it.
        Map hidden = [:]
        boolean maskTokens = _redactsAccessTokens()
        _appConfigMaskedLeaves(parsed.settings, result.settings, hidden)
        // The page can print a stored secret (a paragraph quoting a password input) whether or not settings were asked for.
        Map pageTypes = pageInputTypes + (formFields ?: [:]).findAll { k, f -> f?.type }.collectEntries { k, f -> [(k): f.type] } + passwordInputNames.collectEntries { [(it): 'password'] }
        if (parsed.settings instanceof Map) {
            String unchecked = _appConfigPageSecrets(appIdStr as Integer, parsed.settings, pageTypes, fetched, hidden, isRmRule)
            if (unchecked) result.pageTextNote = unchecked
        }
        // An access token is masked by the central pass, after this point, so its raw value is collected here.
        if (maskTokens && parsed.settings instanceof Map) _appConfigMaskedLeaves(parsed.settings, _redactAccessTokens(parsed.settings), hidden)
        def rawState = fetched.status instanceof Map ? fetched.status.appState : null
        Map rawRows = rawState instanceof Map ? rawState : (rawState instanceof List ? rawState.findAll { it instanceof Map }.collectEntries { [(it.name?.toString()): it.value] } : [:])
        // From the full state, not result.appState, which fitting an oversized status can drop entirely.
        if (includeStatus) rawRows.each { name, raw ->
            def masked = _appStateMasked(name?.toString(), raw)
            _appConfigMaskedLeaves(raw, maskTokens ? _redactAccessTokens([(name): masked]).get(name) : masked, hidden)
        }
        // A rule's page prints its locals whether or not includeStatus read them, so a Rule Machine rule's locals are read
        // in-process, as hub_get_rule does (no render, no status read), and the credential-named ones are scrubbed too,
        // as is one named accessToken under Hide access tokens.
        if (typeNames.any { _rmIsEditableRuleType(appTypeNamespace, it) }) {
            try { _nfLocalSecrets(appIdStr as Long, hidden) }
            catch (Exception unread) { mcpLog("warn", "hub-admin", "hub_get_app_config app ${appIdStr}: local variables unreadable (${unread.message}); page text not checked for them") }
        }
        // App Status types every setting, so once read it settles what the page could not.
        if (result.configPageError) result.putAll(_appConfigErrorMasked(appIdStr as Integer, result.configPageError, parsed.settings instanceof Map ? parsed.settings : [:], fetched, hidden))
        else if (fetched.status instanceof Map) _appStatusSecrets(appIdStr as Integer, fetched, hidden, parsed.settings)
        // Kept HTML can write any character of a value as an entity, so the spellings this page uses are hidden as well.
        if (args?.includeHtml == true && result.page instanceof Map) {
            String html = (result.page.sections ?: []).collectMany { it.paragraphs ?: [] }.collect { it instanceof Map ? it.text : it }.join('\n')
            Map spelled = [:]
            hidden.each { text, marker ->
                def written = (html =~ _appConfigHtmlSpellings(text.toString()))
                while (text && written.find()) spelled.put(written.group(), marker)
            }
            hidden.putAll(spelled)
        }
        // Everything but the parts already masked and the server's own notes, whose words a hidden value can equal.
        if (hidden) result.putAll(_appConfigDisplayMasked(result.findAll { k, v -> !(k in ['settings', 'appState', 'settingsNote', 'settingsRedactionNote', 'pageTextNote', 'note']) }, [names: [], codes: [], texts: hidden], null))
        // Last, so the display masking above leaves values a write sends back alone. Over the limit these go first.
        _appConfigAttachHubSettings(result, appIdStr, appTypeNamespace == 'hubitat' ? appTypeRaw.name?.toString() : null)

        return _nfGroupButtons(result)
    }.call(null)
}

// What the hub keeps beside an app's classic page: a parent's child-app groups, as operation 'group' takes them, and the
// settings operation 'config' writes. A failed read leaves a note.
private void _appConfigAttachHubSettings(Map result, String id, String builtInType) {
    def attach = { wrapped ->
        Closure read = { String key, Closure reader ->
            try { reader(null) }
            catch (Exception unread) {
                mcpLog("warn", "hub-admin", "hub_get_app_config app ${id}: ${key} unreadable: ${unread.message}")
                result.put(key + 'Note', "${key} could not be read (${unread.message}); the rest of this read is unaffected. Retry to get it.".toString())
            }
        }
        if (builtInType == 'Climate scheduler') read('config') { ignored ->
            Map answer = _naJson("/app/climateSchedulerJson/${id}")
            if (!(answer.document instanceof Map)) throw new IllegalStateException((answer.message ?: 'the hub returned no document').toString())
            result.config = answer.document
            result.configStatus = answer.status
        }
        if (result.childApps) read('childAppGroups') { ignored -> result.childAppGroups = _naChildGroups(_naJson("/installedapp/grouping/${id}")) }
        Closure over = { ignored -> _toolResultEnvelopeBytes(result) > _responseSizeLimitBytes() - 1024 }
        List dropped = []
        Closure drop = { String key -> if (result.containsKey(key) && over(null)) { result.remove(key); dropped << key } }
        drop('childAppGroups')
        drop('configStatus')
        drop('config')
        if (dropped) result.responseLimitNote = "Left out to fit the response limit: ${dropped.join(', ')}. The hub's web UI shows groups on its Apps page and the rest on the app's own page.".toString()
    }
    attach.call(null)
}

// Only display text gets the values masked elsewhere: an id or control id, name, type, kind, page name, state
// attribute or endpoint, and the value of an option, a choice input (_appConfigChoiceInput), a selected device, a
// mode or a control, is sent back to the hub or names something there, and a short value can sit inside one (temp
// in temperatureSensor). An external link's URL is never sent back, so it is masked like text.
private Object _appConfigDisplayMasked(Object node, Map mask, String key, boolean choice = false) {
    if (!(node instanceof Map) && (key in ['id', 'controlId', 'name', 'type', 'kind', 'page', 'stateAttribute', 'endpoint', 'namespace'] || (choice && key == 'value'))) return node
    if (node instanceof Map) {
        boolean picks = key in ['options', 'selected', 'restrictedModes', 'controls'] || _appConfigChoiceInput(node)
        return node.collectEntries { k, v -> [(k): _appConfigDisplayMasked(v, mask, k?.toString(), picks)] }
    }
    if (node instanceof List) return node.collect { _appConfigDisplayMasked(it, mask, key, choice) }
    node instanceof CharSequence ? _ruleSecretsMasked(node, mask) : node
}

// An input whose value is one of its choices (an option key, device ids, mode ids), sent back as it stands. The options the
// page offers decide: a text input can carry options too, and a value outside them is free text.
// A toggle counts: its value is only true or false, never a secret, though a secret elsewhere can hold the same word.
boolean _appConfigChoiceInput(Map field) {
    if (field.type == 'bool' || _nrIsDeviceType(field.type?.toString())) return true
    List keys = field.options instanceof List ? field.options.collect { it instanceof Map ? it.value?.toString() : it?.toString() } : []
    keys && (field.value instanceof List ? field.value : [field.value]).every { it?.toString() in keys }
}

// The text values (minLength characters or more) that masking replaced, each -> its marker: raw beside its masked copy,
// where a password or access-token marker stands in for a value or a whole map or list. Inside a whole masked map only
// the secret is collected (a row's value, never its name or type): page text rewritten at a variable's name would hide
// a URL's accessToken= parameter name from the access-token pass, and at its type would mask every word "string".
private void _appConfigMaskedLeaves(Object raw, Object masked, Map out, int minLength = 4) {
    if (raw == null || masked == null) return
    List markers = [_appConfigRedactedMarker(), _accessTokenRedactedMarker()]
    if (masked instanceof CharSequence && masked.toString() in markers) {
        Closure leaves
        leaves = { node -> node instanceof Map ? (node.containsKey('value') ? leaves.call(node.value) : node.each { k, v -> if (!(k in ['name', 'type'])) leaves.call(v) }) : (node instanceof List ? node.each { leaves.call(it) } : (node instanceof CharSequence || node instanceof Number ? (node.toString().trim().size() >= minLength && !(node.toString() in markers) ? out.put(node.toString(), masked.toString()) : null) : null)) }
        leaves.call(raw)
    } else if (raw instanceof Map && masked instanceof Map) masked.each { k, v -> _appConfigMaskedLeaves(raw.get(k), v, out, minLength) }
    else if (raw instanceof List && masked instanceof List && raw.size() == masked.size()) for (i in 0..<raw.size()) _appConfigMaskedLeaves(raw.get(i), masked.get(i), out, minLength)
}

// Collects into hidden every stored secret a page's text can print. types covers the page's own inputs, so App Status
// types the rest; one still untyped (App Status unread) is judged by its name (a rule's is not), and only when it holds
// free text: an off-page lock-code device picker holds device ids. Returns the client's note when App Status could not be read.
String _appConfigPageSecrets(Integer appId, Map stored, Map types, Map fetched, Map hidden, boolean ruleMachine) {
    Closure body = { wrapped ->
        boolean offPage = _redactsCredentials() && stored.any { k, v -> !types.containsKey(k?.toString()) && v instanceof CharSequence && !_appConfigEmptyValue(v) }
        Map statusTypes = offPage ? _appConfigSettingTypes(appId, fetched) : [:]
        Map known = (statusTypes ?: [:]) + types
        _appConfigStoredSecrets(stored.findAll { k, v -> known.containsKey(k?.toString()) || v instanceof CharSequence }, known, hidden, ruleMachine)
        statusTypes != null ? null : "The types of settings on this app's other pages could not be read from /installedapp/statusJson/${appId}, so a password among them can show in the page text, and a toggle's true or false can read as hidden. Retry for a full check."
    }
    body.call(null)
}

// Under Hide passwords and credentials, the value of each setting in stored that _appConfigIsSecretSetting calls secret
// -> the marker, in hidden. types maps a name to its input type; a setting missing from it is judged by its name
// (a rule's is not) and value. A value of any length is collected: _ruleSecretsMasked matches one under four characters as a whole word only.
void _appConfigStoredSecrets(Map stored, Map types, Map hidden, boolean ruleMachine = false) {
    if (!_redactsCredentials()) return
    stored?.each { k, v -> if (_appConfigIsSecretSetting(k?.toString(), types.get(k?.toString()), v, ruleMachine)) _appConfigMaskedLeaves(v, _appConfigRedactedMarker(), hidden, 1) }
}

// Every stored secret App Status types, into hidden: a failed page renders no inputs to say which settings are secret,
// yet its error can quote any of them. fetched is the call's shared App Status read, made here when nothing made it yet
// and never repeated after a failure; known fills a value App Status leaves out. Returns why the read failed, or null.
String _appStatusSecrets(Integer appId, Map fetched, Map hidden, Map known = null) {
    if (!_redactsCredentials()) return null
    if (fetched.status == null && fetched.statusError == null) {
        try { fetched.status = _rmFetchStatusJson(appId) }
        catch (Exception unread) { fetched.statusError = unread }
    }
    if (fetched.statusError != null) return (fetched.statusError.message ?: fetched.statusError.toString()).toString()
    def rows = fetched.status instanceof Map ? fetched.status.appSettings : null
    if (!(rows instanceof List)) return 'its App Status page carried no settings'
    rows = rows.findAll { it instanceof Map && it.name != null }
    def type = fetched.status.installedApp?.appType
    _appConfigStoredSecrets(rows.collectEntries { [(it.name.toString()): it.value != null ? it.value : known?.get(it.name.toString())] },
        rows.collectEntries { [(it.name.toString()): it.type?.toString()] }, hidden, _rmIsRuleAppType(type?.namespace, type?.name))
    null
}

// A page error with every stored secret masked, as the page's text is (see _appStatusSecrets), plus, when rule is true,
// the Rule Machine rule's credential-named locals (read here only when nothing else read them). When App Status cannot be read, the
// URL secrets and lock codes are still masked and configPageErrorNote says the stored values went unchecked.
private Map _appConfigErrorMasked(Integer appId, Object error, Map known, Map fetched, Map hidden, boolean rule = false) {
    if (rule) {
        try { _nfLocalSecrets(appId as Long, hidden) }
        catch (Exception unreadLocals) { mcpLog("warn", "hub-admin", "hub_get_app_config app ${appId}: local variables unreadable (${unreadLocals.message}); the page error not checked for them") }
    }
    String unread = _appStatusSecrets(appId, fetched, hidden, known)
    if (unread) mcpLog("warn", "hub-admin", "hub_get_app_config app ${appId}: stored secrets could not be checked against the page error (${unread})")
    [configPageError: _ruleSecretsMasked(error, _ruleLockParams(known) + [texts: hidden])] + (unread ? [configPageErrorNote: _nfUncheckedNote(unread)] : [:])
}

// includeStatus: the app's App Status lists from the one shared read. A failed read leaves the rest of the result standing.
// fetched: the shared read, or the exception it already failed with.
private void _appConfigAttachStatus(Map result, Integer appId, Object fetched = null) {
    try {
        if (fetched instanceof Exception) throw fetched
        Map status = _appStatusRead(appId, fetched)
        result.appState = status.appState
        result.eventSubscriptions = status.eventSubscriptions
        result.scheduledJobs = status.scheduledJobs
        // A status page with no app state is not an app with empty state.
        if (status.appStateMissing) result.appStateMissing = true
        String redaction = _appStateRedactionNote(status.appState)
        if (redaction) result.statusRedactionNote = redaction
        _appConfigFitStatus(result)
    } catch (Exception e) {
        mcpLog("warn", "hub-admin", "hub_get_app_config app ${appId}: status read failed (${e.message})")
        result.statusNote = "The app's status page could not be read (${e.message ?: e.toString()}), so appState, eventSubscriptions and scheduledJobs are omitted. Retry; the rest of this read is unaffected.".toString()
    }
}

// What is hidden in these appState rows and which setting hides it; null when nothing can be.
private String _appStateRedactionNote(List rows) {
    List redaction = []
    // A client token hides both whatever the settings say, so the settings advice below would mislead it.
    if (callerClient != null) redaction << "This client's token always reads credential-named appState values, URL secrets and lock codes inside appState strings and access tokens as redacted, whatever the MCP app's settings say."
    else if (_redactsCredentials()) redaction << "appState values whose names look like credentials, at any depth, read ${_appConfigRedactedMarker()}, as settings do, and so does a credential-named URL query value or a URL's user:password@ password inside any appState string, and the code of a rule's lock or keypad action (every appState row carrying a marker has redacted: true; do not write its value back); turn off Hide passwords and credentials in the MCP app's settings to read them.".toString()
    // Access tokens follow their own setting, so say which way it went when the app stores one; clientTokens is
    // also credential-named, so Hide passwords and credentials masks it whatever Hide access tokens says.
    List held = callerClient == null ? rows.findAll { it.name?.toString() in ['accessToken', 'clientTokens'] }*.name*.toString() : []
    if (held && _redactsAccessTokens()) redaction << "The app's access tokens read as redacted (Hide access tokens is on)."
    else if (held) {
        List shown = _redactsCredentials() ? held - ['clientTokens'] : held
        if (shown) redaction << "The app's ${shown.join(' and ')} ${shown.size() > 1 ? 'are' : 'is'} shown, because Hide access tokens is off in the MCP app's settings.".toString()
        if (shown.size() < held.size()) redaction << "Its clientTokens read as redacted under Hide passwords and credentials."
    }
    redaction ? redaction.join(' ') : null
}

// stateKeys: the named appState entries alone, masked as includeStatus masks them. Entries fill one response in the order
// asked; a value too long for a response of its own is sent as text in parts. cursor is entry:offset:hash, the hash being
// that of the text being cut, so a value the app rewrote between two parts is refused rather than joined.
private Map _appConfigStateEntries(Integer appId, Object requested, Object cursor) {
    return { wrapped ->
        if (!(requested instanceof List) || !requested || requested.any { !(it instanceof CharSequence) || !it }) throw new IllegalArgumentException("stateKeys must be a non-empty list of appState names")
        List at = [0, 0, 0]
        if (cursor != null && cursor.toString() != '') {
            if (!(cursor.toString() ==~ /\d{1,6}:\d{1,9}:-?\d{1,10}/)) throw new IllegalArgumentException("cursor must be the nextCursor of the previous stateKeys read")
            at = cursor.toString().split(':').collect { it as Long }
        }
        Map status
        try { status = _appStatusRead(appId) }
        catch (Exception e) {
            mcpLog("warn", "hub-admin", "hub_get_app_config app ${appId}: stateKeys read failed (${e.message})")
            return [success: false, error: "The app's status page could not be read: ${e.message ?: e.toString()}".toString(), note: _appConfigNote("Retry once; if it fails again, check the id with hub_list_apps(scope='instances')"), appId: appId]
        }
        if (status.appStateMissing) return [success: false, error: "The hub returned no stored state for app ${appId}: it may not exist".toString(), note: _appConfigNote("Check the id with hub_list_apps(scope='instances')"), appId: appId]
        List names = requested*.toString().unique()
        List rows = names.collect { name -> status.appState.find { it.name?.toString() == name } }
        // rows keeps a null for a name the app does not store, so a cursor's index means the same entry on every read.
        List stored = rows.findAll { it != null }
        List absent = names - stored*.name*.toString()
        if (!stored) return [success: false, error: "The app's stored state has no entry named ${absent.take(20).join(', ')}".toString(), note: _appConfigNote('Read the names with includeStatus=true and summary=true'), appId: appId]
        if (at[0] >= rows.size()) throw new IllegalArgumentException("cursor is past the last of the requested entries; start again without cursor")
        Map result = [success: true, appId: appId, appLabel: status.installedApp.label, appState: []]
        if (absent) result.stateKeysNotFound = absent.take(100)
        if (absent.size() > 100) result.stateKeysNotFoundTotal = absent.size()
        String redaction = _appStateRedactionNote(stored)
        if (redaction) result.statusRedactionNote = redaction
        int budget = _responseSizeLimitBytes() - 1024
        int index = at[0] as int
        int offset = at[1] as int
        while (index < rows.size() && offset == 0) {
            if (rows[index] != null) {
                result.appState << rows[index]
                if (_toolResultEnvelopeBytes(result) > budget) { result.appState.remove(result.appState.size() - 1); break }
            }
            index++
        }
        if (index < rows.size() && !result.appState) {
            Map row = rows[index]
            boolean isText = row?.value instanceof CharSequence
            String text = isText ? row.value.toString() : groovy.json.JsonOutput.toJson(row?.value)
            if (offset > 0 && (row == null || at[2] != text.hashCode() || offset >= text.length())) {
                return [success: false, error: "The app changed ${names[index]} since the previous part was read, so the parts would not fit together.".toString(), note: _appConfigNote('Drop the parts already read and start again without cursor'), appId: appId]
            }
            Map part = [name: row.name, valueFormat: isText ? 'text' : 'json', valueOffset: offset, valueLength: text.length()] + (row.redacted ? [redacted: true] : [:])
            result.appState << part
            int size = Math.min(text.length() - offset, budget)
            String tokenMarker = _accessTokenRedactedMarker()
            while (true) {
                // Never cut between the two halves of one character.
                int cut = offset + size
                if (size > 1 && cut < text.length() && Character.isHighSurrogate(text.charAt(cut - 1))) cut--
                // Nor inside an access-token marker: the response's own token masking would rewrite the half.
                int mark = text.lastIndexOf(tokenMarker, cut - 1)
                if (mark > offset && mark + tokenMarker.length() > cut) cut = mark
                part.valuePart = text.substring(offset, cut)
                if (size <= 64 || _toolResultEnvelopeBytes(result) <= budget) { offset = cut; break }
                size = (size * 0.8) as int
            }
            result.valuePartNote = "This value is too long for one response. Call again with the same stateKeys and cursor=nextCursor, and join the valuePart texts of ${row.name} in order; valueFormat json means the joined text is JSON.".toString()
            if (offset >= text.length()) { index++; offset = 0 }
            else result.nextCursor = "${index}:${offset}:${text.hashCode()}".toString()
        }
        if (result.nextCursor == null && rows.drop(index).any { it != null }) result.nextCursor = "${index}:0:0".toString()
        result
    }.call(null)
}

// A large appState (a webCoRE piston) can push the whole read past the tools/call size cap, which would lose all
// of it. Over budget, appState keeps its names only; still over, the subscription and job lists are cut in half
// until it fits, each with its full count; still over, the names go too, leaving appState's count.
private void _appConfigFitStatus(Map result) {
    int budget = _responseSizeLimitBytes() - 1024
    if (_toolResultEnvelopeBytes(result) <= budget) return
    result.appState = result.appState.collect { row -> [name: row?.name] }
    result.statusTruncated = true
    List cut = []
    ['eventSubscriptions', 'scheduledJobs'].each { key ->
        List full = result.get(key)
        int keep = full.size()
        while (keep > 0 && _toolResultEnvelopeBytes(result) > budget) {
            keep = keep.intdiv(2)
            result.put(key, full.take(keep))
        }
        if (keep < full.size()) {
            result.put("${key}Total".toString(), full.size())
            cut << "${key} lists the first ${keep} of ${full.size()}".toString()
        }
    }
    String stateText = "appState lists names only, its values omitted"
    if (_toolResultEnvelopeBytes(result) > budget) {
        result.appStateTotal = result.appState.size()
        result.remove('appState')
        stateText = "appState is omitted (${result.appStateTotal} entries)".toString()
    }
    result.statusTruncatedNote = ("The status lists were too large for one response, so ${stateText}" +
        (cut ? "; ${cut.join('; ')}" : "") + ". Read values with stateKeys=[names]. " +
        "See hub_get_tool_guide(section='builtin_app_tools_apps').").toString()
}

// Rule Machine wraps each disabled action or trigger row, and its "Disabled Action" / "Disabled Trigger" legend,
// in an italic span that is red inline (2.5.2) or danger-classed (2.5.3); only those openers match, so italic HTML in
// a user's own action text is not a disabled row. The page never strikes a disabled action through, so do not key
// on <strike>. One paragraph, or the summary under a rule's action link, can hold the whole block.
private List _appConfigDisabledRows(Object html) {
    List disabled = []
    if (!html) return disabled
    def rows = html.toString() =~ /(?is)<span\s+(?:style=['"]\s*color:\s*red;?\s*['"]|class=['"]text-hubitat-danger['"])\s*>\s*<i>(.*?)<\/i>\s*<\/span>/
    while (rows.find()) {
        String row = stripAppConfigHtml(rows.group(1))?.trim()
        if (row && !(row ==~ /(?i)Disabled (?:Action|Trigger)s?/)) disabled << row
    }
    return disabled
}

// A pattern for a text as HTML can write it: each character as it is, or as a named or numbered entity.
private String _appConfigHtmlSpellings(String text) {
    Map names = ['&': 'amp', '<': 'lt', '>': 'gt', '"': 'quot', "'": 'apos']
    text.collect { String mark ->
        int code = mark.codePointAt(0)
        "(?:${java.util.regex.Pattern.quote(mark)}|&#0*${code};|&#[xX]0*(?i:${Integer.toHexString(code)});${names.containsKey(mark) ? '|&' + names.get(mark) + ';' : ''})"
    }.join('')
}

// One page input: the form engine's field, with a device picker's selected labels and HTML-free
// description. When the form engine has no field for it (the page could not be modelled), only the
// input's identity, never its value.
private Map _appConfigInput(Map element, Map field, Object storedSettings) {
    if (field == null) return [name: element.name, type: element.type, title: stripAppConfigHtml(element.title)]
    Map input = [:] + field
    def description = stripAppConfigHtml(field.description)
    if (description) input.description = description
    else input.remove('description')
    def stored = storedSettings instanceof Map ? storedSettings.get(field.name) : null
    if (_nrIsDeviceType(field.type?.toString()) && stored instanceof Map) input.selected = stored.collect { id, label -> [value: id.toString(), label: stripAppConfigHtml(label)] }
    return input
}

// name -> input type for every setting of an installed app, from statusJson appSettings.
// Null when the read fails or the shape is not the expected list, so the caller can fail closed. fetched is the call's
// shared App Status read, made here when nothing made it yet and never repeated after a failure.
private Map _appConfigSettingTypes(Integer appId, Map fetched = [:]) {
    if (fetched.status == null && fetched.statusError == null) {
        try { fetched.status = _rmFetchStatusJson(appId) }
        catch (Exception e) {
            fetched.statusError = e
            mcpLog("warn", "hub-admin", "App Status read for app ${appId} failed (${e.message}); setting types unread")
        }
    }
    if (fetched.statusError != null) return null
    def status = fetched.status
    if (!(status?.appSettings instanceof List)) {
        mcpLog("warn", "hub-admin", "App Status for app ${appId} carried no appSettings list; setting types unread")
        return null
    }
    Map types = [:]
    for (rec in (status.appSettings as List)) {
        // A row with no type is left out, so the caller's untyped check withholds the map.
        if (rec instanceof Map && rec.name != null && rec.type != null) types.put(rec.name.toString(), rec.type.toString())
    }
    return types
}

// hub_get_source: one reader for app, driver and library code. Apps and drivers use ajax/code, because each read
// of /<type>/list/single/data/<id> keeps about the source's size in hub memory (measured: resources/hub2-source/README.md).
// Libraries are read from that record: a library read keeps no hub memory, and ajax/code leaves out the namespace.
def toolGetSource(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def run = {
        String type = args?.type?.toString()
        if (!(type in ["app", "driver", "library"])) throw new IllegalArgumentException("type is required and must be one of: app, driver, library")
        String id = args?.id?.toString()?.trim()
        if (!id?.isInteger() || id.toInteger() <= 0) throw new IllegalArgumentException("id must be a positive integer (got '${args?.id}').")
        id = id.toInteger().toString()
        int maxChunkSize = 64000
        int requestedOffset = _intArg(args?.offset, "offset", 0, 0, Integer.MAX_VALUE)
        int requestedLength = Math.min(_intArg(args?.length, "length", defaultReadChunkChars() as int, 1, Integer.MAX_VALUE), maxChunkSize)

        String guide = " See ${_codeGuidePointer()}."
        Map notFound = [success: false, type: type, id: id, error: "No ${type} code with ID ${id} was found on the hub.".toString(),
                        note: "Find the ${type} code ID with ${_codeListCall(type)} and call again.${guide}".toString()]
        def parsed
        try {
            parsed = type == "library" ? _codeListJson("/library/list/single/data/${id}") : [_codeListJson("/${type}/ajax/code", [id: id])]
        } catch (Exception e) {
            // The hub answers HTTP 500 for a driver ID that does not exist.
            if (type == "driver" && _httpStatusOf(e) == 500) return notFound
            mcpLogError("hub-admin", "hub_get_source could not read ${type} ${id}: ${e.message}", e)
            return [success: false, type: type, id: id, error: "Could not read ${type} ID ${id} from the hub: ${e.message}.".toString(),
                    note: "Nothing was read. Retry in a moment; if it keeps failing, check that the ${type}'s code page opens in the hub's web UI.${guide}".toString()]
        }
        def rec = (parsed instanceof List && parsed) ? parsed[0] : null
        if (!(rec instanceof Map) || rec.id == null) return notFound
        if (!rec.source) {
            String named = rec.name ? " (${rec.name})" : ""
            if (type == "library") {
                return [success: false, type: type, id: id, error: "The hub returned no source for library ID ${id}${named}.".toString(),
                        note: "Retry; if it stays empty, open the library in the hub's Libraries Code page.${guide}".toString()]
            }
            return [success: false, type: type, id: id,
                    error: "The hub returned no source for ${type} ID ${id}${named}: it does not share the code of its built-in apps and drivers.".toString(),
                    note: ((type == "app" ? "Only user-installed code can be read: pick an app type with isBuiltIn=false from hub_list_apps(scope='types')." :
                        "Only user-installed code can be read: hub_list_drivers lists the user drivers.") + guide).toString()]
        }
        String fullSource = rec.source.toString()
        int totalLength = fullSource.length()

        // Saved on the first chunk only, so a later chunk read never reverts an edit made to the file.
        def savedToFile = null
        def savedToFileError = null
        if (totalLength > maxChunkSize && requestedOffset == 0) {
            def sourceFileName = "mcp-source-${type}-${id}.groovy"
            try {
                uploadHubFile(sourceFileName, fullSource.getBytes("UTF-8"))
                savedToFile = sourceFileName
                mcpLog("info", "hub-admin", "Saved full ${type} ID ${id} source to File Manager: ${sourceFileName} (${totalLength} chars)")
            } catch (Exception saveErr) {
                savedToFileError = saveErr.message ?: saveErr.toString()
                mcpLog("warn", "hub-admin", "Could not save ${type} source to File Manager: ${savedToFileError}")
            }
        }

        Map chunk = _textChunk(fullSource, "source", requestedOffset, requestedLength)
        mcpLog("info", "hub-admin", "Retrieved ${type} ID ${id} source: ${totalLength} chars total, returning ${chunk.chunkLength} from offset ${chunk.offset}${chunk.hasMore ? ' (more available)' : ''}")

        def result = [success: true, type: type, id: id, version: rec.version] + chunk
        if (rec.name) result.name = rec.name
        if (rec.namespace) result.namespace = rec.namespace
        if (savedToFile) {
            result.sourceFile = savedToFile
            result.sourceFileHint = "Full source saved to File Manager. Use hub_update_${type} with sourceFile: '${savedToFile}' to update without cloud size limits. Only a read at offset 0 rewrites this file; later chunk reads leave it as it is.".toString()
        }
        if (savedToFileError) {
            result.sourceFileError = "Failed to auto-save full source to File Manager: ${savedToFileError}. Use chunked reads (offset/length) to retrieve the full source.".toString()
        }
        return result
    }
    return run()
}

private String _appInstanceCreateHint(Integer codeAppId, status) {
    switch (status) {
        case 401:
        case 403:
            return "The hub refused the request (status ${status}). Retry; if it persists, add the app on the hub's Apps page.".toString()
        case 404:
            return "codeAppId ${codeAppId} does not exist in Apps Code.".toString()
        case 500:
            return "Hub returned a server error (status 500). codeAppId ${codeAppId} may not exist in Apps Code (check hub_list_apps(scope='types')), or its code may be in a compile-error state (inspect via hub_get_source(type='app')).".toString()
        case 200:
            return "Hub returned the configure page without redirect (status 200). codeAppId ${codeAppId} may be a driver/library, or an already-instantiated app.".toString()
        default:
            return "Hub returned unexpected status ${status}. The codeAppId may not exist or may not be a user app.".toString()
    }
}

private Map _createUserAppInstance(Integer codeAppId) {
    def result
    try {
        result = hubInternalGetRaw("/installedapp/create/${codeAppId}")
    } catch (Exception e) {
        mcpLog("error", "hub-admin", "_createUserAppInstance(${codeAppId}): ${e.toString()}")
        // The hub answers an unknown code id with a 500, which the client raises as an exception.
        def statusMatch = (e.toString() =~ /status code:?\s*(\d{3})/)
        Integer thrownStatus = statusMatch.find() ? (statusMatch.group(1) as Integer) : null
        return [
            success: false,
            error: thrownStatus != null ? _appInstanceCreateHint(codeAppId, thrownStatus) : "User app instantiation failed: ${e.message ?: e.toString()}".toString(),
            codeAppId: codeAppId,
            status: thrownStatus
        ]
    }
    if (result?.status != 302 || !result.location) {
        def status = result?.status
        mcpLog("warn", "hub-admin", "_createUserAppInstance(${codeAppId}): non-302 (status=${status})")
        return [
            success: false,
            error: _appInstanceCreateHint(codeAppId, status),
            codeAppId: codeAppId,
            status: status,
            hubResponse: result?.data?.toString()?.take(500)
        ]
    }
    def m = (result.location =~ /\/installedapp\/configure\/(\d+)(?:\/([^\/?#]+))?/)
    if (!m) {
        mcpLog("warn", "hub-admin", "_createUserAppInstance(${codeAppId}): could not parse instance id from Location ${result.location}")
        return [
            success: false,
            error: "Could not parse new instance id from Location header: ${result.location}",
            codeAppId: codeAppId
        ]
    }
    def newId = m[0][1] as Integer
    def firstPage = m[0][2]
    mcpLog("info", "hub-admin", "_createUserAppInstance: created shell instance ${newId} from codeAppId ${codeAppId} (page=${firstPage ?: 'default'}); committing install")

    // Step 2: commit the install ("Done"). The GET above only made a pending
    // shell -- this is what fires installed()/initialize().
    def commit
    try {
        commit = _commitUserAppInstall(newId, firstPage)
    } catch (Exception ce) {
        mcpLog("warn", "hub-admin", "_createUserAppInstance: install-commit for instance ${newId} threw: ${ce.toString()}")
        return [
            success: false,
            error: "Instance ${newId} was created from codeAppId ${codeAppId} but the install-commit (Done) failed: ${ce.toString()}. The instance is an uninstalled shell -- delete it via hub_delete_native_app(appId:${newId}, confirm:true) and retry.",
            codeAppId: codeAppId,
            instanceAppId: newId,
            committed: false
        ]
    }
    if (commit?.uiBlocked) {
        // Deleting and retrying would meet the same refusal: keep the shell and fill it in.
        return [
            success: false,
            error: "Instance ${newId} was created but not installed: ${commit.error} Keep it -- write the listed settings with hub_set_native_app(operation:'update', appId:${newId}, args:{fields:{...}}, confirm:true), which presses the first page's Done and so installs it; a page that needs more than one step is finished with operation:'form'.".toString(),
            codeAppId: codeAppId,
            instanceAppId: newId,
            committed: false
        ]
    }
    if (!commit?.success) {
        return [
            success: false,
            error: "Instance ${newId} was created but the install did not commit: ${commit?.error}. It is an uninstalled shell -- delete via hub_delete_native_app(appId:${newId}, confirm:true) and retry.",
            codeAppId: codeAppId,
            instanceAppId: newId,
            committed: false
        ]
    }
    mcpLog("info", "hub-admin", "_createUserAppInstance: committed install of instance ${newId} (scheduledJobs=${commit.scheduledJobCount}, subscriptions=${commit.eventSubscriptionCount}, installedConfirmed=${commit.installedConfirmed})")
    def out = [
        success: true,
        message: "User app instance created and install committed (Done submitted; installed()/initialize() fired). scheduledJobCount/eventSubscriptionCount reflect what initialize() registered.",
        codeAppId: codeAppId,
        instanceAppId: newId,
        committed: true,
        installedConfirmed: (commit.installedConfirmed == true),
        scheduledJobCount: commit.scheduledJobCount,
        eventSubscriptionCount: commit.eventSubscriptionCount,
        mode: "installAsUserApp"
    ]
    if (commit.note) out.note = commit.note
    return out
}

private Map _submitAppDoneForm(Integer instanceId, String pageName, boolean requireLiveSettings = false, boolean readLiveSettings = true) {
    // Done on a pending shell fires installed()/initialize(); on an installed instance it fires
    // updated(). The hub picks the callback; the request is identical. Firmware fact (live,
    // 2.5.0.159): /installedapp/configure/<id>/<page> is the HTML page and answers POST with 405;
    // the submit target is /installedapp/update/json.
    // Returns [status, page, submitted, liveSettingsUnavailable, shapeRejections].
    // requireLiveSettings: a wrong value here overwrites a configured instance, so when the live
    // settings cannot be read, refuse rather than guess. readLiveSettings=false skips the statusJson
    // read for an instance with no stored settings to read.
    def cfg = _rmFetchConfigJson(instanceId, pageName)
    def page = pageName ?: (cfg?.configPage?.name?.toString()) ?: "mainPage"
    def schema = _rmCollectInputSchema(cfg?.configPage)
    // Done re-submits EVERY input, so a wrong value here is a value it overwrites. Precedence:
    // statusJson appSettings -> configure/json settings -> configPage. configPage-as-primary was
    // DISPROVEN LIVE (a configured bool renders its DEFAULT, so Done blanked the instance -- the
    // e2e settings-preservation assertion is the gate). statusJson is primary because it is the
    // only source that survives a DEVICE input: configure/json renders those unencodable with
    // value=null, while _rmLiveSettingsFromStatus rebuilds ids from deviceIdsForDeviceList into
    // the List _rmBuildSettingsBody CSV-encodes -- same helper the native-RM sub-page Done uses,
    // whose comment records the identical wipe on fw 2.5.0.143 (Button Controller buttonDev).
    def pageValues = [:]
    for (s in (cfg?.configPage?.sections ?: [])) {
        for (i in (s?.input ?: [])) {
            if (i instanceof Map && i.name) {
                def nm = i.name.toString()
                if (i.value != null) pageValues.put(nm, i.value)
                // A menu and a device picker show only their stored value; the page never fills them from defaultValue.
                else if (i.defaultValue != null && i.type != "menu" && !_isDevicePickerType(i.type)) pageValues.put(nm, i.defaultValue)
            }
        }
    }
    def liveSettings = [:]
    boolean liveSettingsUnavailable = false
    if (readLiveSettings) try {
        liveSettings = _rmLiveSettingsFromStatus(_rmFetchStatusJson(instanceId)) ?: [:]
    } catch (Exception statusErr) {
        // A dropped statusJson read must not silently degrade into "re-apply defaults".
        liveSettingsUnavailable = true
        mcpLog("error", "hub-admin", "_submitAppDoneForm: statusJson read for ${instanceId} failed (${statusErr.message}) -- the Done body cannot be built from live settings, so a DEVICE input would be re-submitted empty and CLEARED")
    }
    if (requireLiveSettings && liveSettingsUnavailable) {
        // Refuse rather than submit a body that would blank the instance. No POST is issued, so
        // nothing is committed and the caller reports the refusal.
        return [status: null, page: page, submitted: false, liveSettingsUnavailable: true, shapeRejections: 0]
    }
    def cfgSettings = (cfg?.settings instanceof Map) ? cfg.settings : [:]
    def settingsMap = [:]
    int shapeRejections = 0
    schema.each { name, meta ->
        // Each tier is consulted only for a value the previous one does not have, and only when
        // its SHAPE round-trips through _rmBuildSettingsBody (see _isSimpleSettingValue) -- an
        // unencodable value would be POSTed back as junk.
        //
        // A null OR an empty string defers to the next tier. Null means unset; "" is what a
        // never-configured typed input reports, and re-submitting "" for a typed input (a bool
        // especially) makes the hub's update handler 500 -- deferring to the page default is the
        // pre-existing behaviour that avoided exactly that. A stored `false` or `0` is a REAL
        // value and must win, which is why the test is emptiness rather than Groovy truthiness.
        def chosen = null
        for (candidate in [liveSettings.get(name), cfgSettings.get(name)]) {
            if (candidate == null) continue
            if (candidate instanceof CharSequence && candidate.toString().isEmpty()) continue
            if (!_isSimpleSettingValue(candidate)) {
                // Name + shape only, NEVER the value: a setting can be a password. Error level
                // because a rejection here means the Done body carries a page default over a
                // configured value, i.e. this submit may change state the caller did not ask to.
                shapeRejections++
                mcpLog("error", "hub-admin", "_submitAppDoneForm: setting '${name}' on app ${instanceId} has an unencodable shape (${_settingShapeName(candidate)}); the Done body falls back to the page default for it, which may OVERWRITE the configured value")
                continue
            }
            chosen = candidate
            break
        }
        if (chosen != null) {
            settingsMap.put(name, chosen)
        } else {
            settingsMap.put(name, pageValues.containsKey(name) ? pageValues.get(name) : "")
        }
    }
    // The UI will not submit this Done while the page fails its own checks (required fields,
    // number bounds, patterns); refuse the same way. No POST is issued, so nothing is committed.
    def uiProblems = _uiNavigationViolations(schema, settingsMap)
    if (uiProblems) {
        def detail = uiProblems.collect { "${it.name} (${it.title}): ${it.problem}" }.join("; ")
        return [status: null, page: page, submitted: false, uiBlocked: true,
                uiReason: "Hubitat's app page would refuse Done on page '${page}': ${detail}. Set these values first (required fields are the ones marked *), then retry.".toString(),
                liveSettingsUnavailable: liveSettingsUnavailable, shapeRejections: shapeRejections]
    }
    def body = _rmBuildSettingsBody(instanceId, settingsMap, schema)
    body.formAction = "update"
    body.currentPage = page
    body._action_update = "Done"
    body.pageBreadcrumbs = _rmPageBreadcrumbs(instanceId, page, "[]")
    // Per-type sidecars the form-encoded UI emits (matches _rmSubmitMainPageDone).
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
    // Fields the classic "Done" form also submits (_rmSubmitMainPageDone sends them too); the
    // hub's update handler 500s without these (verified live). The UI's referrer/url fields are
    // navigation hints only and are NOT required.
    body.appTypeId = ""
    body.appTypeName = ""
    body._cancellable = "false"

    def resp = hubInternalPostForm("/installedapp/update/json", body)
    return [status: resp?.status, page: page, submitted: true,
            liveSettingsUnavailable: liveSettingsUnavailable, shapeRejections: shapeRejections]
}

// Whether a stored settings value can go straight to _rmBuildSettingsBody, which CSV-encodes a
// List (capability), JSON-encodes an enum List, and toString()s everything else. Scalars and lists
// of scalars round-trip exactly; a Map -- or a List carrying one, which is how a device input can
// render -- would toString() into junk and POST that junk back, so those defer to the page value.
// NOT private: _submitAppDoneForm calls this from inside a schema.each {} closure, and a closure
// resolves owner calls through the metaClass, which does not expose private methods.
boolean _isSimpleSettingValue(v) {
    if (v instanceof Map) return false
    if (v instanceof List) {
        return v.every { it == null || it instanceof CharSequence || it instanceof Number || it instanceof Boolean }
    }
    return (v instanceof CharSequence || v instanceof Number || v instanceof Boolean)
}

// Coarse shape label for a log line: never getClass() (reflection is sandbox-blocked) and never the
// value, which can be a password. Closure-callable for the same reason as above.
def _settingShapeName(v) {
    if (v == null) return "null"
    if (v instanceof Map) return "Map"
    if (v instanceof List) return "List(with a non-scalar element)"
    return "non-scalar"
}

private Map _commitUserAppInstall(Integer instanceId, String pageName) {
    // A shell created a moment ago has no configured values to protect or read, so the Done body
    // is built from the page alone.
    def submit = _submitAppDoneForm(instanceId, pageName, false, false)
    if (submit.uiBlocked) {
        return [
            success: false,
            uiBlocked: true,
            error: submit.uiReason,
            note: "No Done was submitted, so the instance is not installed yet. Write the listed settings with hub_set_native_app(operation:'update', appId:${instanceId}, args:{fields:{...}}, confirm:true), which presses the first page's Done and so installs it; a page that needs more than one step is finished with operation:'form'.".toString(),
            scheduledJobCount: 0,
            eventSubscriptionCount: 0
        ]
    }
    def st = submit.status
    def page = submit.page
    if (st != null && st >= 400) {
        return [
            success: false,
            error: "Done POST to /installedapp/update/json returned status ${st}",
            scheduledJobCount: 0,
            eventSubscriptionCount: 0
        ]
    }
    // Independent commit confirmation: a committed install reads app.installed==true; an inert shell
    // reads false. Gate success on THIS -- the hub can return HTTP 200 on a rejected/re-rendered Done,
    // so "the POST didn't 4xx" is not proof the commit took.
    def installedConfirmed = null   // null = read failed -> committed-but-unconfirmed
    try {
        def postCfg = _rmFetchConfigJson(instanceId, page)
        installedConfirmed = (postCfg?.app?.installed == true)
    } catch (Exception ce) {
        mcpLog("warn", "hub-admin", "_commitUserAppInstall: post-commit installed-confirmation read for ${instanceId} failed (${ce.message}) -- reporting committed but unconfirmed")
    }
    if (installedConfirmed == false) {
        return [
            success: false,
            error: "Done POST returned ${st} but the instance still reads app.installed=false -- the commit did not take (inert shell).",
            scheduledJobCount: 0,
            eventSubscriptionCount: 0
        ]
    }
    // Read back runtime state as evidence installed()/initialize() ran.
    def post = null
    try { post = _rmFetchStatusJson(instanceId) } catch (Exception se) {
        mcpLog("debug", "hub-admin", "_commitUserAppInstall: post-commit statusJson read for ${instanceId} failed (${se.message}) -- reporting zero counts")
    }
    def schedCount = (post?.scheduledJobs instanceof List) ? post.scheduledJobs.size() : 0
    def subCount = (post?.eventSubscriptions instanceof List) ? post.eventSubscriptions.size() : 0
    def out = [success: true, scheduledJobCount: schedCount, eventSubscriptionCount: subCount,
               installedConfirmed: (installedConfirmed == true)]
    // Every degradation on this path gets a sentence -- an unexplained zero count or a silent
    // settings fallback is indistinguishable from a healthy install otherwise.
    def notes = []
    if (installedConfirmed == null) {
        notes << "app.installed could not be independently confirmed (the config read failed); scheduledJobCount/eventSubscriptionCount are the lifecycle evidence."
    }
    if (post == null) {
        notes << "The post-commit statusJson read failed, so scheduledJobCount/eventSubscriptionCount are reported as 0 rather than measured -- they are not evidence that initialize() registered nothing."
    }
    if (submit?.shapeRejections) {
        notes << "${submit.shapeRejections} setting(s) had a shape that cannot be form-encoded and fell back to the page default; see the hub log for their names."
    }
    if (notes) out.note = notes.join(" ")
    return out
}

private Map _resolveCodeSource(args) {
    // Exactly one of source / sourceFile / importUrl. A missing file or a failed fetch throws here,
    // before anything is written to the hub.
    def modesSet = [args.sourceFile, args.source, args.importUrl].count { it }
    if (modesSet > 1) {
        throw new IllegalArgumentException("Provide exactly one of 'source' (inline), 'sourceFile' (File Manager filename), or 'importUrl' (URL the hub will fetch).")
    }
    if (args.sourceFile) {
        mcpLog("info", "hub-admin", "Reading code source from File Manager: ${args.sourceFile}")
        def bytes = null
        // The hub throws for a missing file rather than returning null.
        String readError = null
        try { bytes = downloadHubFile(args.sourceFile) }
        catch (Exception e) {
            readError = e.message ?: e.class.simpleName
            // A missing file throws with just its name, which adds nothing to the message below.
            if (readError == args.sourceFile.toString()) readError = null
            mcpLog("warn", "hub-admin", "Reading ${args.sourceFile} from File Manager failed: ${readError}")
        }
        if (bytes == null) {
            throw new IllegalArgumentException("Source file '${args.sourceFile}' not found in File Manager${readError ? " (the hub's read failed: ${readError})" : ""}".toString())
        }
        String code = new String(bytes, "UTF-8")
        mcpLog("info", "hub-admin", "Read ${code.length()} chars from ${args.sourceFile}")
        return [code: code, mode: "sourceFile"]
    }
    if (args.importUrl) {
        mcpLog("info", "hub-admin", "Reading code source from importUrl: ${args.importUrl}")
        def code = _fetchSourceFromUrl(args.importUrl)
        mcpLog("info", "hub-admin", "Read ${code.length()} chars from importUrl")
        return [code: code, mode: "importUrl"]
    }
    if (args.source) {
        if (!(args.source instanceof CharSequence)) throw new IllegalArgumentException("source must be the Groovy code as a string. Nothing was changed.")
        return [code: args.source.toString(), mode: "source"]
    }
    throw new IllegalArgumentException("One of 'source' (inline Groovy code), 'sourceFile' (File Manager filename), or 'importUrl' (URL the hub will fetch) is required")
}

// NOT private: hub_get_source calls it from inside a closure.
String _codeListCall(String type) {
    return [app: "hub_list_apps(scope='types')", driver: "hub_list_drivers", library: "hub_list_libraries"][type]
}

private Map _codeCreateFailure(String type, String error, String note) {
    return [success: false, error: error, ("${type}Id".toString()): null, note: note, lastBackup: formatTimestamp(state.lastBackupTimestamp)]
}

private String _codeCreateUnknownOutcomeNote(String type) {
    return "Whether the ${type} was saved is unknown. Check ${_codeListCall(type)} before retrying: a retry can create a duplicate at a new id.".toString()
}

private String _codeUpdateUnknownNote(String type, id, version) {
    return "The update may or may not have landed. Compare the version with hub_get_source(type='${type}', id=${id}) before retrying; it was ${version}.".toString()
}

private String _hubMessageText(msg) {
    // The hub marks up the line number in a compile error (boom on line <span id='errorLine'>1</span>).
    return stripHtmlTags(msg?.toString())?.trim()
}

private Map _createCodeItem(String type, args) {
    // The save response is the hub's verdict: compile errors and other refusals come back on it, so no
    // read follows.
    Map resolved = _resolveCodeSource(args)
    String sourceCode = resolved.code
    String sourceMode = resolved.mode
    String label = type.capitalize()

    mcpLog("info", "hub-admin", "Installing new ${type} (mode: ${sourceMode}, sourceLength: ${sourceCode.length()})")
    def parsed
    try {
        parsed = hubInternalPostJson("/${type}/saveOrUpdateJson".toString(), groovy.json.JsonOutput.toJson([id: null, source: sourceCode, version: 1]))
    } catch (Exception e) {
        mcpLogError("hub-admin", "${label} save request failed", e)
        return _codeCreateFailure(type, "${label} installation failed: ${e.message}".toString(), _codeCreateUnknownOutcomeNote(type)) + [outcomeUnknown: true]
    }

    if (parsed instanceof Map && parsed.success == false) {
        String hubMsg = _hubMessageText(parsed.message ?: parsed.errorMessage) ?: "the hub refused the source"
        mcpLog("warn", "hub-admin", "${label} create refused: ${hubMsg}")
        String note = type == "library" ?
            "The source needs a library() block with name, namespace, author and description. Fix the source and retry." :
            "Fix the source and retry."
        return _codeCreateFailure(type, "${label} installation failed: ${hubMsg}".toString(), note)
    }

    def newItemId = (parsed instanceof Map && parsed.success == true) ? parsed.id?.toString() : null
    if (!newItemId) {
        String detail = "an empty response"
        if (parsed instanceof Map && parsed._unparseable) detail = parsed.message?.toString()
        else if (parsed instanceof Map && parsed.success == true) detail = "success with no id"
        else if (parsed != null) detail = "an unrecognized response"
        mcpLog("warn", "hub-admin", "${label} create returned ${detail}")
        return _codeCreateFailure(type, "${label} install unverified: hub returned ${detail}".toString(), _codeCreateUnknownOutcomeNote(type)) + [outcomeUnknown: true]
    }

    mcpLog("info", "hub-admin", "${label} installed (ID: ${newItemId}, version: ${parsed.version}, mode: ${sourceMode})")
    def out = [
        success: true,
        message: "${label} installed successfully".toString(),
        ("${type}Id".toString()): newItemId,
        version: parsed.version,
        sourceMode: sourceMode,
        sourceLength: sourceCode.length(),
        lastBackup: formatTimestamp(state.lastBackupTimestamp)
    ]
    if (sourceMode == "sourceFile") out.note = "Source was read from File Manager file '${args.sourceFile}'.".toString()
    if (sourceMode == "importUrl") out.note = "Source was fetched from importUrl '${args.importUrl}' (hub-side fetch, no agent transcript).".toString()
    return out
}

private Map _createDriversBulk(args) {
    if (args.source != null || args.sourceFile != null || args.importUrl != null) {
        throw new IllegalArgumentException("Cannot supply both 'installs' (bulk mode) and single-item fields (source/sourceFile/importUrl). Use one mode or the other.")
    }
    if (!(args.installs instanceof List)) {
        throw new IllegalArgumentException("'installs' must be an array of objects, each with 'source', 'sourceFile', or 'importUrl'.")
    }
    if (args.installs.isEmpty()) {
        throw new IllegalArgumentException("'installs' array must not be empty.")
    }

    List bulkEntryKeys = _toolCatalogIndexes().installEntryArgs.hub_create_driver
    def itemResults = []
    def allSucceeded = true
    for (int idx = 0; idx < args.installs.size(); idx++) {
        // Each item owns its save; pause only after that outcome is known.
        if (idx > 0 && _resumableBudgetExceeded(null)) {
            return [success: allSucceeded, status: "in_progress", installs: itemResults,
                    installsRemaining: args.installs.subList(idx, args.installs.size()),
                    lastBackup: formatTimestamp(state.lastBackupTimestamp),
                    resume: [note: "Completed driver installs are retained. Continue with only installsRemaining; do not repeat completed installs."]]
        }
        def item = args.installs[idx]
        // Unknown keys first, so a misspelled source key is named rather than reported as missing.
        def unknownKeys = item instanceof Map ? item.keySet().collect { it as String }.findAll { !(it in bulkEntryKeys) } : []
        if (unknownKeys) {
            itemResults << [driverId: null, success: false, error: "Unknown installs[] argument${unknownKeys.size() == 1 ? '' : 's'}: ${unknownKeys.sort().join(', ')}. Nothing was installed for this entry. Valid arguments: ${bulkEntryKeys.join(', ')}.".toString(), note: "Correct or remove the key and send this entry again. See ${_codeGuidePointer()}.".toString()]
            allSucceeded = false
            continue
        }
        if (!(item instanceof Map) || (item.source == null && item.sourceFile == null && item.importUrl == null)) {
            itemResults << [driverId: null, success: false, error: "Each installs entry must have a 'source', 'sourceFile', or 'importUrl' field."]
            allSucceeded = false
            continue
        }
        try {
            def r = _createCodeItem("driver", item)
            def entry = [driverId: r.driverId, success: r.success == true]
            if (r.success) {
                entry.version = r.version
                entry.sourceMode = r.sourceMode
                entry.sourceLength = r.sourceLength
            } else {
                entry.error = r.error ?: "Install failed"
                if (r.note) entry.note = r.note
                if (r.outcomeUnknown) entry.outcomeUnknown = true
                if (r.lastBackup) entry.lastBackup = r.lastBackup
                allSucceeded = false
            }
            itemResults << entry
        } catch (Exception e) {
            mcpLogError("hub-admin", "Bulk driver install item ${idx} threw", e)
            itemResults << [driverId: null, success: false, error: e.message ?: e.toString(), errorClass: e.class.simpleName]
            allSucceeded = false
        }
    }

    def successCount = itemResults.count { it.success == true }
    mcpLog("info", "hub-admin", "Bulk driver install: ${successCount}/${itemResults.size()} succeeded")
    Map out = [
        success: allSucceeded,
        message: allSucceeded ? "All ${itemResults.size()} driver(s) installed successfully." : "${successCount} of ${itemResults.size()} driver(s) installed successfully.",
        installs: itemResults,
        lastBackup: formatTimestamp(state.lastBackupTimestamp)
    ]
    // Some installed and some did not: the write changed the hub, so it is not a plain failure.
    if (successCount > 0 && !allSucceeded) out.partial = true
    if (itemResults.any { it.outcomeUnknown == true }) out.outcomeUnknown = true
    return out
}

def toolCreateApp(args) {
    requireDestructiveConfirm(args.confirm)
    if (args.codeAppId != null) {
        if (args.source || args.sourceFile || args.importUrl) {
            throw new IllegalArgumentException(
                "codeAppId is mutually exclusive with source/sourceFile/importUrl. " +
                "Use two calls: (1) hub_create_app(source|sourceFile|importUrl, confirm:true) " +
                "to install the code, then " +
                "(2) hub_create_app(codeAppId:<codeAppId>, confirm:true) " +
                "to create the running instance."
            )
        }
        Integer codeAppId = _exactIntId(args.codeAppId)
        if (codeAppId == null) {
            throw new IllegalArgumentException("codeAppId must be a positive integer within the hub's id range (got ${_idShown(args.codeAppId)}). Nothing was created.".toString())
        }
        return _createUserAppInstance(codeAppId)
    }
    return _createCodeItem("app", args)
}

def toolCreateDriver(args) {
    requireDestructiveConfirm(args.confirm)
    if (args.installs != null) return _createDriversBulk(args)
    return _createCodeItem("driver", args)
}

def toolCreateLibrary(args) {
    requireDestructiveConfirm(args.confirm)
    return _createCodeItem("library", args)
}

def toolUpdateItemCode(String type, String idParam, args) {
    requireDestructiveConfirm(args.confirm)
    return toolUpdateItemCodeInner(type, idParam, args)
}

// Version of an app/driver from the hub's code list (/app/list/all/data, /driver/list/data). The
// single-item read (/<type>/list/single/data/<id>) carries it too, but the hub compiles the whole
// item to answer it and keeps the memory, so a version check never uses it. Null when the list is
// unreadable, so the caller falls back to the full code fetch.
private _itemRowVersion(String type, itemId) {
    try {
        def txt = type == "driver" ? hubInternalGet("/driver/list/data", null, 30) : hubInternalGet("/app/list/all/data", null, 30)
        def rows = txt ? new groovy.json.JsonSlurper().parseText(txt) : null
        def row = (rows instanceof List) ? rows.find { it instanceof Map && it.id?.toString() == itemId?.toString() } : null
        return (row instanceof Map) ? row.version : null
    } catch (Exception e) {
        mcpLog("warn", "hub-admin", "Could not read ${type} ${itemId} version: ${e.message}")
        return null
    }
}

// Self-save tuning (issue #522). The POST wait is short on purpose: the hub finishes the save on its
// own, and the App Code row's version is the confirmation. A direct call answers its client quickly;
// the detached package worker has nobody waiting and polls until the compile is done.
def _selfSaveRequestTimeoutSec() { 20 }
def _selfSaveWaitMs() { 20000L }
def _packageSelfSaveWaitMs() { 900000L }
def _selfSavePollMs() { 5000L }

// Poll the item's row until its version passes startedVersion. [version: n] when it did, null when
// the budget ran out first (the save may still land; hub_get_info settles the record later).
private Map _awaitSelfSave(String type, itemId, startedVersion, long waitMs) {
    Integer started = null
    try { started = startedVersion as Integer } catch (Exception ignored) { return null }
    long deadline = now() + waitMs
    while (true) {
        Integer cur = null
        try { cur = _itemRowVersion(type, itemId) as Integer } catch (Exception ignored) { cur = null }
        if (cur != null && cur > started) return [version: cur]
        long left = deadline - now()
        if (left <= 0L) return null
        pauseExecution(Math.min(_selfSavePollMs(), left))
    }
}

// Mark the pending self-deploy record landed at the given App Code version.
private void _settleSelfDeploy(confirmedVersion) {
    try {
        def done = [:] + (atomicState.lastSelfDeploy ?: [:])
        done.remove("assumed"); done.remove("status")
        done.confirmedVersion = confirmedVersion
        atomicState.lastSelfDeploy = done
    } catch (Exception e) {
        mcpLog("error", "hub-admin", "lastSelfDeploy settle write failed: ${e}")
    }
}

// A self-deploy record still "saving" is settled by the App Code row: the version passing
// startedVersion is the hub's own confirmation; nothing advancing within 20 minutes is a failure.
// A hub restart ends the compile, so a version saved after one came from another update (HPM, the
// hub UI) and must not be credited to this record. Each save adds one to the version, so with a single
// advance that later save is the only one and this record's was lost; with more, nobody can tell.
// Called by hub_get_info, so a save whose request thread the recompile killed still resolves.
Map _resolveSavingSelfDeploy(Map lsd) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def settle = {
        if (lsd?.status != "saving" || lsd.appId == null) return lsd
        Integer cur = null
        Integer started = null
        try { cur = _itemRowVersion("app", lsd.appId) as Integer } catch (Exception ignored) { cur = null }
        try { started = lsd.startedVersion as Integer } catch (Exception ignored) { started = null }
        // Only a readable row proves anything; an unreadable one (hub still busy, auth hiccup) leaves
        // the record saving for the next read.
        if (cur == null || started == null) return lsd
        Long at = lsd.at instanceof Number ? lsd.at as Long : null
        def up = location?.hub?.uptime
        Long bootAt = up instanceof Number ? now() - (up as long) * 1000L : null
        boolean restarted = at != null && bootAt != null && bootAt > at
        boolean expired = at != null && now() - at > 20L * 60L * 1000L
        boolean unknown = false
        String error = null
        if (cur > started) {
            if (restarted) {
                Long savedAt = _appCodeSavedMs(lsd.appId)
                if (savedAt == null && !expired) return lsd
                if (savedAt != null && savedAt > bootAt && cur == started + 1) {
                    error = "Self save did not land: the hub restarted while compiling it. App Code version ${cur} was saved after the restart, by another update."
                } else if (savedAt == null || savedAt > bootAt) {
                    unknown = true
                    error = "Self save outcome unknown: the hub restarted after accepting it, and App Code went from version ${started} to ${cur}, but not every one of those saves can be traced to it. Read the running code with hub_get_source before updating again."
                }
            }
        } else if (restarted) {
            error = "Self save did not land: the hub restarted while compiling it, and the App Code version is still ${cur}."
        } else if (expired) {
            error = "Self save did not land: the App Code version is still ${cur} twenty minutes after the save was accepted at version ${started}"
        } else {
            return lsd
        }
        def done = [:] + lsd
        done.remove("assumed"); done.remove("status")
        if (error == null) done.confirmedVersion = cur
        else { done.success = false; done.error = error.toString() }
        if (unknown) done.outcomeUnknown = true
        try { atomicState.lastSelfDeploy = done } catch (Exception e) { mcpLog("error", "hub-admin", "lastSelfDeploy settle write failed: ${e}") }
        return done
    }
    return settle()
}

// Epoch ms the hub last saved an app's code, or null when unreadable.
private Long _appCodeSavedMs(appId) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def read = {
        try {
            def rows = new groovy.json.JsonSlurper().parseText(hubInternalGet("/hub2/userAppTypes") ?: "null")
            def saved = rows instanceof List ? rows.find { it?.id?.toString() == appId.toString() }?.lastModified : null
            return saved ? toDateTime(saved.toString()).time : null
        } catch (Exception e) {
            mcpLog("warn", "hub-admin", "Could not read when app ${appId} was last saved: ${e.message}")
            return null
        }
    }
    return read()
}

// Caller must have already invoked requireDestructiveConfirm -- gate fires once per call, not per bulk item.
// packageWorkerContext is supplied only by the scheduled package worker; public tool args never reach it.
private Map toolUpdateItemCodeInner(String type, String idParam, args, Map packageWorkerContext = null) {
    def itemId = args[idParam]
    if (!itemId) throw new IllegalArgumentException("${idParam} is required")

    // Validate source mode: exactly one of resave/sourceFile/source/importUrl. Tool schemas
    // advertise these as mutually exclusive, so the API boundary must reject the combination
    // rather than silently picking one via if/else precedence.
    _requireJsonBooleans(args, ['resave', 'backup'])
    def modesSet = [args.resave, args.sourceFile, args.source, args.importUrl].count { it }
    if (modesSet == 0) {
        throw new IllegalArgumentException("One of 'source', 'sourceFile', 'importUrl', or 'resave' is required")
    }
    if (modesSet > 1) {
        throw new IllegalArgumentException("Provide exactly one of 'source', 'sourceFile', 'importUrl', or 'resave'")
    }

    Integer expectedVersion = _expectedVersionArg(args)

    // Validate id shape up front: bad args are caller-recoverable and belong on the
    // IllegalArgumentException path, not in a runtime-failure envelope from the POST.
    Integer itemIdInt = _exactIntId(itemId)
    if (itemIdInt == null) {
        throw new IllegalArgumentException("${idParam} must be an integer ${type} code id within the hub's id range (got ${_idShown(itemId)}). Nothing was changed.".toString())
    }

    // Self-update guard: blocks overwriting our own app source unless Developer Mode is on.
    // Resolve identity before fetching source. Use the same integer identity as the save POST.
    boolean isSelfUpdate = false
    boolean selfClassIdUnavailable = false
    if (type == "app") {
        def selfAppId = app?.id?.toString()
        if (selfAppId == null) {
            mcpLog("error", "hub-admin", "hub_update_app: self-update guard cannot verify -- app context unavailable (app=${app}); refusing appId=${itemId} to fail closed")
            throw new IllegalArgumentException("hub_update_app cannot verify the self-update guard: app context is unavailable (app=${app}). Refusing to proceed to avoid a silent self-update brick. Retry the call; this is typically a transient lifecycle window.")
        }
        // appId is an Apps Code CLASS id, so match it as well as the running instance id (as the
        // OAuth guard does); an instance-only check never matched a real self-update.
        isSelfUpdate = itemIdInt == (selfAppId as Integer)
        if (!isSelfUpdate) {
            def selfClassId = _resolveSelfAppClassId()
            selfClassIdUnavailable = selfClassId == null
            if (selfClassIdUnavailable && !settings.enableDeveloperMode) {
                throw new IllegalArgumentException("hub_update_app cannot verify the self-update guard: the MCP server's Apps Code class id could not be resolved. No code was changed. Retry when the app-code list is available.")
            }
            isSelfUpdate = selfClassId != null && itemIdInt == (selfClassId as Integer)
        }
        if (isSelfUpdate) {
            if (!settings.enableDeveloperMode) {
                mcpLog("warn", "hub-admin", "hub_update_app: self-update of MCP server app (id=${itemId}) BLOCKED -- Developer Mode is off")
                throw new IllegalArgumentException("hub_update_app refuses to overwrite the MCP server's own app source (appId=${itemId}) while Developer Mode is off. A bad self-update can brick the MCP loop -- enable 'Developer Mode Tools' in the MCP Rule Server app settings to permit self-updates.")
            }
            mcpLog("warn", "hub-admin", "hub_update_app: self-update of MCP server app (id=${itemId}) ALLOWED -- Developer Mode is on")
        }
    }

    def ajaxPath = (type == "app") ? "/app/ajax/code" : "/driver/ajax/code"
    def savePath = (type == "app") ? "/app/saveOrUpdateJson" : "/driver/saveOrUpdateJson"

    // Resolve source from one of three modes: source, sourceFile, or resave
    def sourceCode = null
    def sourceMode = null
    def freshVersion = null  // the version resave read with the source

    if (args.resave) {
        // Resave mode: fetch current source locally and re-save it (no cloud round-trip)
        sourceMode = "resave"
        mcpLog("info", "hub-admin", "Resave mode: fetching current ${type} ID ${itemId} source locally")
        def responseText = hubInternalGet(ajaxPath, [id: itemId])
        if (!responseText) throw new IllegalArgumentException("Could not fetch current source for ${type} ID ${itemId}")
        def parsed = new groovy.json.JsonSlurper().parseText(responseText)
        if (parsed.status == "error" || !parsed.source) {
            throw new IllegalArgumentException("Cannot read ${type} ID ${itemId}: ${parsed.errorMessage ?: 'no source returned'}")
        }
        sourceCode = parsed.source
        freshVersion = parsed.version
    } else {
        Map resolved = _resolveCodeSource(args)
        sourceCode = resolved.code
        sourceMode = resolved.mode
    }

    // Back up the current source unless the new one comes from a URL: whoever publishes at that
    // URL keeps the item's history (owner's call, issue #522), and hub_update_package passes
    // sourceOrigin "published" with the built source it already fetched. The backup would add one
    // more full copy of the old item to this request's heap while the hub compiles. Inline source
    // and File Manager sources keep it. The 1h cache inside backupItemSource means parallel-agent
    // conflicts cost nothing on the second call.
    def noBackupReason = null
    if (sourceMode == "importUrl") noBackupReason = "the source came from a URL, so its history lives where that URL is published"
    else if (args.sourceOrigin == "published") noBackupReason = "the package deploy's source is the published build"
    else if (args.backup == false) noBackupReason = "backup=false was passed"
    def itemBackup = null
    if (!noBackupReason) {
        try { itemBackup = backupItemSource(type, itemId.toString()) }
        catch (Exception backupErr) {
            Map unavailable = _itemBackupIndexUnavailableResult(backupErr)
            if (unavailable == null) throw backupErr
            return unavailable + [(idParam): itemId]
        }
    }
    if (noBackupReason) mcpLog("info", "hub-admin", "Pre-update source backup skipped for ${type} ID ${itemId}: ${noBackupReason}")

    // The current version: the one this call already read (resave's fetch, or a backup taken just
    // now -- a reused backup's may be up to an hour old), else the item's list row, else the full
    // ajax/code fetch.
    def sentVersion = freshVersion
    if (sentVersion == null && itemBackup?.fresh == true) sentVersion = itemBackup.version
    if (sentVersion == null) sentVersion = _itemRowVersion(type, itemId)
    if (sentVersion == null) {
        try {
            def versionResponse = hubInternalGet(ajaxPath, [id: itemId])
            if (versionResponse) sentVersion = new groovy.json.JsonSlurper().parseText(versionResponse).version
        } catch (Exception vErr) {
            mcpLog("warn", "hub-admin", "Could not read the current version of ${type} ID ${itemId}: ${vErr.message}")
        }
        // Nothing readable: a reused backup's version still serves a plain save, which the hub refuses
        // if it is stale. Not a lock, which needs a current read, nor a self save, whose confirmation
        // waits for the version to pass this one and would take a stale one as already landed.
        if (sentVersion == null && expectedVersion == null && !isSelfUpdate) sentVersion = itemBackup?.version
    }
    if (sentVersion == null) {
        throw new IllegalArgumentException("Could not determine current version for ${type} ID ${itemId}. The ${type} may not exist.")
    }
    // A stale lock is refused here, before the hub spends a compile on a save it would refuse.
    if (expectedVersion != null && sentVersion.toString() != expectedVersion.toString()) {
        return _versionConflictResult(type, idParam, itemId, expectedVersion, sentVersion)
    }

    // Self-update detection: when the MCP server updates its OWN app code, a SUCCESS reloads the app
    // (dropping our in-flight cloud response) and a big-file FAILURE 504s before the hub returns --
    // either way the result can't ride back on this call. Record it to atomicState so a later
    // hub_get_info read recovers the hub's verbatim outcome (incl. compile errors). See issue #237.
    //
    // Reuse the identity resolved by the guard so another lookup cannot disagree with it.
    // Developer Mode explicitly allows self-updates even when class lookup is unavailable.
    if (type == "app" && selfClassIdUnavailable && sourceCode.length() > 500000) {
        mcpLog("warn", "hub-admin", "hub_update_app: large app-source update to id ${itemId} but the self app-class lookup returned null -- if this IS the MCP server, #237 self-deploy error capture is disabled for this deploy.")
    }
    mcpLog("info", "hub-admin", "Updating ${type} ID: ${itemId} (version: ${sentVersion}, mode: ${sourceMode}, sourceLength: ${sourceCode.length()})")
    int sourceLen = sourceCode.length()
    try {
        def parsed = _postItemSave(type, itemIdInt, sourceCode, sentVersion, isSelfUpdate, itemId)
        def stale = _staleVersionRejection(parsed)
        sourceCode = null
        if (stale != null) return _versionConflictResult(type, idParam, itemId, sentVersion, stale.currentVersion, expectedVersion != null)

        def success = false
        def errorMsg = null
        // Only a JSON refusal is definite: any other reply, or a save at another id, may have changed the code.
        boolean unknown = !(parsed instanceof Map) || parsed._unparseable || parsed.success == true

        if (parsed instanceof Map) {
            success = parsed.success == true
            if (success && parsed.id != null && parsed.id.toString() != itemIdInt.toString()) {
                // saveOrUpdateJson is an upsert: success echoing a DIFFERENT id means the hub
                // saved somewhere other than the target -- likely a duplicate code entry.
                success = false
                errorMsg = "Hub reported success but saved to ${type} id ${parsed.id} instead of the targeted id ${itemIdInt} -- a duplicate code entry may have been created. Check Apps Code / Drivers Code before retrying."
            } else if (!success) {
                errorMsg = _hubMessageText(parsed.message ?: parsed.errorMessage) ?: "hub response lacked success=true: ${parsed.toString().take(200)}"
            }
        } else if (parsed == null) {
            // null is strictly an EMPTY body (a non-JSON body comes back as the _unparseable
            // sentinel Map and fails above). A SELF-update legitimately drops the response --
            // the recompile kills the in-flight request, and the lastSelfDeploy stash below
            // covers recovery; for anything else, fail closed rather than assume the write landed.
            success = isSelfUpdate
            if (!success) errorMsg = "Empty response from ${savePath} -- the update may or may not have applied. Re-read the ${type} source to verify before retrying."
        } else {
            errorMsg = "Unexpected response shape from ${savePath}: ${parsed.toString().take(200)}"
        }

        // Persist the self-deploy outcome (incl. the hub's verbatim errorMessage) so it survives the
        // post-success app reload AND the failure-case cloud 504 -- a later hub_get_info read recovers it.
        if (isSelfUpdate) {
            try {
                def stash = [
                    success: success,
                    error: success ? null : (errorMsg ?: "Update failed -- the hub returned an error"),
                    sourceMode: sourceMode,
                    importUrl: (args.importUrl ?: null),
                    sourceLength: sourceLen,
                    at: now()
                ]
                def packageCorrelation = _validatedPackageWorkerContext(packageWorkerContext)
                if (packageCorrelation != null) {
                    stash.requestId = packageCorrelation.requestId
                    stash.packageRef = packageCorrelation.packageRef
                }
                if (!success && unknown) stash.outcomeUnknown = true
                // A dropped (empty) response is the expected self-update signature, but the success
                // is inferred, not hub-confirmed -- mark it so consumers can choose to re-verify, and
                // record what the App Code row must pass for the save to count as landed.
                if (success && parsed == null) {
                    stash.assumed = true
                    stash.status = "saving"
                    stash.startedVersion = sentVersion
                    stash.appId = itemId.toString()
                }
                atomicState.lastSelfDeploy = stash
            } catch (Exception stashErr) {
                // Never break the deploy over bookkeeping, but a lost stash means the self-deploy
                // outcome is unrecoverable -- say so instead of failing silently.
                mcpLog("error", "hub-admin", "lastSelfDeploy stash write failed -- self-deploy outcome record lost: ${stashErr}")
            }
        }
        Map landed = null
        if (success && isSelfUpdate && parsed == null) {
            landed = _awaitSelfSave(type, itemId, sentVersion,
                packageWorkerContext != null ? _packageSelfSaveWaitMs() : _selfSaveWaitMs())
            if (landed != null) _settleSelfDeploy(landed.version)
        }

        if (success) {
            mcpLog("info", "hub-admin", "${type} ID ${itemId} updated successfully (mode: ${sourceMode})")
            def successResult = [
                success: true,
                message: "${type.capitalize()} code updated successfully",
                (idParam): itemId,
                previousVersion: sentVersion,
                sourceMode: sourceMode,
                sourceLength: sourceLen,
                lastBackup: formatTimestamp(state.lastBackupTimestamp)
            ]
            if (isSelfUpdate && parsed == null) {
                if (landed != null) {
                    successResult.version = landed.version
                    successResult.verified = true
                } else {
                    successResult.assumed = true
                    successResult.status = "saving"
                    successResult.note = "The hub accepted the save and is still compiling it. Poll hub_get_info.lastSelfDeploy: status disappears and confirmedVersion appears once the App Code version passes ${sentVersion}; a record still saving after 20 minutes turns into a failure."
                }
            }
            def modeNote = null
            if (sourceMode == "resave") modeNote = "Source was fetched and re-saved entirely on-hub — no cloud round-trip."
            if (sourceMode == "sourceFile") modeNote = "Source was read from File Manager file '${args.sourceFile}' — no cloud size limits."
            if (sourceMode == "importUrl") modeNote = "Source was fetched from importUrl '${args.importUrl}' (hub-side fetch, no agent transcript)."
            if (modeNote) successResult.note = successResult.note ? "${successResult.note} ${modeNote}".toString() : modeNote
            if (noBackupReason) successResult.sourceBackup = "skipped: ${noBackupReason}".toString()

            // Optional triggerUpdated: fire updated() on the named running instance so
            // subscriptions/schedules/atomicState re-initialize against the new code.
            // The UI Save flow does NOT do this (empirically verified via JS bundle +
            // Chrome network capture); this is deliberately extra behavior, opt-in only.
            // Apps only -- drivers refresh per-device, libraries are #include'd at compile.
            if (type == "app" && args.containsKey('triggerUpdated') && args.triggerUpdated != null) {
                Integer triggerId = _exactIntId(args.triggerUpdated)
                successResult.triggerUpdated = triggerId
                try {
                    // Submitting Done on an already-installed instance is what fires
                    // updated(). The status check matters: hubInternalPostForm hands back a
                    // status for a response the platform client does not throw on, and
                    // without this a rejected Done would report updatedFired:true.
                    // requireLiveSettings=true: this instance is CONFIGURED, and a Done built from
                    // page defaults would overwrite it. Refusing loses only the refresh.
                    def submit = _submitAppDoneForm(triggerId, null, true)
                    if (submit?.liveSettingsUnavailable) {
                        throw new IllegalStateException("the instance's live settings (statusJson) could not be read, so the Done was NOT submitted -- submitting it would have re-sent this page's defaults and cleared the instance's configured settings, device selections included")
                    }
                    if (submit?.uiBlocked) {
                        throw new IllegalStateException("the Done was NOT submitted: ${submit.uiReason}".toString())
                    }
                    def submitStatus = submit?.status
                    if (submitStatus != null && submitStatus >= 400) {
                        throw new RuntimeException("Done POST to /installedapp/update/json returned status ${submitStatus}")
                    }
                    successResult.updatedFired = true
                    if (submit?.shapeRejections) {
                        // The refresh DID fire, so this is not a failure -- but a setting whose shape
                        // could not be encoded was re-sent as its page default, which may have changed
                        // state the caller never asked to change.
                        successResult.repairHints = ((successResult.repairHints ?: []) + [
                            "${submit.shapeRejections} setting(s) on instance ${triggerId} could not be form-encoded and were re-submitted as this page's defaults, which may have overwritten their configured values -- see the hub log for the setting names, then re-check them via hub_get_app_config(appId:${triggerId}, includeSettings:true)."
                        ])
                    }
                    mcpLog("info", "hub-admin", "triggerUpdated: fired updated() on instance ${triggerId} via /installedapp/update/json after app code save")
                } catch (Exception updErr) {
                    // Half-failure: the code was deployed (success:true holds) but the
                    // opt-in lifecycle refresh failed. The whole point of triggerUpdated
                    // was the lifecycle refresh -- so flag this as partial so callers
                    // checking `result.partial` see the half-failure without having to
                    // drill into updatedFired. Mirrors the partial:true pattern used
                    // elsewhere (e.g. the RM wizard's partial-success envelope).
                    successResult.updatedFired = false
                    successResult.partial = true
                    successResult.repairHints = ["triggerUpdated requested but the Done submit to /installedapp/update/json for instance ${triggerId} failed: ${updErr.toString()}. The new code is deployed (success:true) but subscriptions/schedules may not have refreshed -- open the app in the hub UI and click Done, or toggle it off/on."]
                    mcpLog("warn", "hub-admin", "triggerUpdated failed on instance ${triggerId}: ${updErr.toString()}")
                }
            }

            return successResult
        } else {
            def out = [
                success: false,
                error: errorMsg ?: "Update failed - the hub returned an error",
                (idParam): itemId,
                note: "Check the Groovy source code for syntax errors or compilation issues.",
                lastBackup: formatTimestamp(state.lastBackupTimestamp)
            ]
            if (_isConcurrentSaveRefusal(type, errorMsg)) {
                out.note = _concurrentSaveNote(type)
                out.retryable = true
            }
            if (unknown) out.putAll([outcomeUnknown: true, note: _codeUpdateUnknownNote(type, itemId, sentVersion)])
            return out
        }
    } catch (Exception e) {
        mcpLogError("hub-admin", "${type} update failed", e)
        if (isSelfUpdate) {
            try {
                def stash = [
                    success: false,
                    error: "${type.capitalize()} update failed: ${e.message}",
                    outcomeUnknown: true,
                    sourceMode: sourceMode,
                    importUrl: (args.importUrl ?: null),
                    sourceLength: sourceLen,
                    at: now()
                ]
                def packageCorrelation = _validatedPackageWorkerContext(packageWorkerContext)
                if (packageCorrelation != null) {
                    stash.requestId = packageCorrelation.requestId
                    stash.packageRef = packageCorrelation.packageRef
                }
                atomicState.lastSelfDeploy = stash
            } catch (Exception stashErr) {
                mcpLog("error", "hub-admin", "lastSelfDeploy stash write failed -- self-deploy outcome record lost: ${stashErr}")
            }
        }
        return [
            success: false,
            error: "${type.capitalize()} update failed: ${e.message}",
            outcomeUnknown: true,
            note: _codeUpdateUnknownNote(type, itemId, sentVersion),
            lastBackup: formatTimestamp(state.lastBackupTimestamp)
        ]
    }
}

// An explicit expectedVersion as an Integer, or null when the caller sent none. Rejected before
// any side effect: an explicit null (a templated arg would otherwise read as "no lock" and let the
// write through) and anything but a whole number (2.9 must not truncate into a matching lock).
private Integer _expectedVersionArg(args) {
    if (!(args instanceof Map) || !args.containsKey('expectedVersion')) return null
    def version = args.expectedVersion
    if (version == null) {
        throw new IllegalArgumentException("expectedVersion was supplied as null. Omit the field entirely to skip the optimistic-lock check, or pass an integer.")
    }
    if (!(version instanceof Integer || version instanceof Long) || version < 0 || version > 2147483647L) {
        throw new IllegalArgumentException("expectedVersion must be an integer (got '${version}'): pass the version number hub_get_source returned, unchanged.")
    }
    return version as Integer
}

// POST /app|driver/saveOrUpdateJson: a non-null id updates that code class in place, and the hub
// refuses a version that is no longer current. The answer is {success, id, message[, version]}; a
// compile failure rides verbatim in message. A self save waits only briefly: the hub keeps
// compiling after the caller stops waiting, and a 2.6 MB self save outruns the platform's 300 s
// request cap (issue #522), so a timeout returns null (the dropped response a self save produces
// anyway) and the App Code row's version confirms the save instead.
private _postItemSave(String type, Integer itemIdInt, String sourceCode, version, boolean isSelfUpdate, itemId) {
    String savePath = type == "app" ? "/app/saveOrUpdateJson" : "/driver/saveOrUpdateJson"
    String saveBody = groovy.json.JsonOutput.toJson([id: itemIdInt, source: sourceCode, version: version])
    if (!isSelfUpdate) return hubInternalPostJson(savePath, saveBody)
    try {
        return hubInternalPostJson(savePath, saveBody, _selfSaveRequestTimeoutSec())
    } catch (Exception postErr) {
        if (!(postErr.toString() =~ /(?i)time.?out/)) throw postErr
        mcpLog("info", "hub-admin", "Self save POST for ${type} ID ${itemId} gave no answer within ${_selfSaveRequestTimeoutSec()}s; the hub keeps compiling -- confirming by version")
        return null
    }
}

// The hub's refusal of a stale save version ("Version does not match, attempting to update version
// 1, current version is 2"): [currentVersion: Integer or null], or null for any other answer.
private Map _staleVersionRejection(parsed) {
    if (!(parsed instanceof Map) || parsed.success == true) return null
    String msg = (parsed.message ?: parsed.errorMessage)?.toString()
    if (!msg || !(msg =~ /(?i)version does not match/)) return null
    def m = msg =~ /(?i)current version is (\d+)/
    return [currentVersion: m.find() ? (m.group(1) as Integer) : null]
}

// Overlapping saves of one item get exactly one of these answers, not a verdict on the source, so
// they are retryable: a driver's is this database error, an app's is nothing but its compile path.
// Anything else, such as a compile error naming SQLException, keeps the normal note.
private boolean _isConcurrentSaveRefusal(String type, msg) {
    String text = msg?.toString()?.trim()
    if (!text) return false
    if (type == "driver") return text == "java.sql.SQLException: Failed to update device type"
    return type == "app" && text ==~ /\.\/appTargetDir\/user_app_.+_\d+\.groovy/
}

private String _concurrentSaveNote(String type) {
    return "This is the hub's answer when another save of this ${type} runs at the same moment; the source itself was not rejected. Wait a moment, re-read the ${type} (its version may have changed), then retry. Send saves of the same ${type} one at a time. See ${_codeGuidePointer()}.".toString()
}

private String _codeGuidePointer() { "hub_get_tool_guide(section='hub_admin_write_code')" }

// callerLocked: the caller sent expectedVersion. Without it the version is the one this call read,
// so the answer says another save landed first rather than echoing a lock the caller never sent.
private Map _versionConflictResult(String type, String idParam, itemId, sentVersion, currentVersion, boolean callerLocked = true) {
    String hubSide = currentVersion != null ? "hub has ${currentVersion}" : "the hub reports a different version"
    mcpLog("warn", "hub-admin", "${type} update ID ${itemId} refused: version ${sentVersion} is stale (${hubSide}); nothing was written")
    String error = callerLocked ?
        "Optimistic-lock conflict: expected ${type} version ${sentVersion} but ${hubSide}. Nothing was written. Re-read the source and retry with the new expectedVersion." :
        "Another save of this ${type} landed while this one was being sent, so the hub refused it (${hubSide}). Nothing was written. Re-read the source and send your change again."
    def out = [
        success: false,
        error: error.toString(),
        (idParam): itemId,
        conflict: true,
        note: "Another save changed this ${type}. Read it again with hub_get_source, reapply your change to that source, and pass its version as expectedVersion. See ${_codeGuidePointer()}.".toString(),
        lastBackup: formatTimestamp(state.lastBackupTimestamp)
    ]
    if (callerLocked) out.expectedVersion = sentVersion
    if (currentVersion != null) out.currentVersion = currentVersion
    return out
}

// Validate the scheduled worker's private correlation against the live marker at
// the moment lastSelfDeploy is written. A stale worker or mismatched context is
// treated as an ordinary direct self-update and cannot bind another deploy.
private Map _validatedPackageWorkerContext(packageWorkerContext) {
    if (!(packageWorkerContext instanceof Map) || packageWorkerContext.requestId == null ||
            packageWorkerContext.packageRef == null) return null
    synchronized (WRITE_RESERVATION_LOCK) {
        def marker = _writeStateValueLocked("packageDeployInFlight")
        if (marker instanceof Map && marker.requestId != null && marker.ref != null &&
                marker.requestId.toString() == packageWorkerContext.requestId.toString() &&
                marker.ref.toString() == packageWorkerContext.packageRef.toString()) {
            return [requestId: marker.requestId.toString(), packageRef: marker.ref.toString()]
        }
    }
    return null
}

def toolUpdateAppCode(args) {
    // sourceOrigin is set only by hub_update_package's worker (the source it verified against the
    // published build); from the public argument map it would skip the pre-update backup for
    // arbitrary source, so it is dropped here like the package correlation fields.
    if (args instanceof Map && args.containsKey("sourceOrigin")) {
        args = [:] + args
        args.remove("sourceOrigin")
    }
    return _toolUpdateAppCode(args, null)
}

// Worker-only overload: package identity is an out-of-band execution context,
// never a field accepted from hub_update_app's public argument map.
def _toolUpdateAppCode(args, Map packageWorkerContext) {
    if (args.updates != null) {
        throw new IllegalArgumentException("Bulk mode ('updates' array) is not supported for hub_update_app. Apps do not cluster the way drivers do; update each app individually.")
    }
    // Checked before the confirm gate and any write: the OAuth leg runs only after a source save.
    if (args.oauth != null) _validateOAuthArg(args.oauth)
    if (args.triggerUpdated != null) {
        Integer triggerId = _exactIntId(args.triggerUpdated)
        if (triggerId == null) throw new IllegalArgumentException("triggerUpdated must be the id of a running app, a positive whole number (got ${_idShown(args.triggerUpdated)}). Nothing was changed.".toString())
        if (!settings.enableDeveloperMode && _protectedAppIds().contains(triggerId.toString())) {
            throw new IllegalArgumentException("App ${triggerId} is protected: triggerUpdated requires Developer Mode. Nothing was changed. Save without triggerUpdated, or enable Developer Mode.".toString())
        }
    }
    if (args.oauth == null) {
        requireDestructiveConfirm(args.confirm)
        return toolUpdateItemCodeInner("app", "appId", args, packageWorkerContext)
    }

    // OAuth fold: enable/configure OAuth on the app CODE definition (apps only), optionally alongside
    // a source update. The destructive gate fires once here; the inner source path is then called
    // WITHOUT re-gating. OAuth-only is allowed (no source mode required).
    requireDestructiveConfirm(args.confirm)
    if (!args.appId) throw new IllegalArgumentException("appId is required")
    if (!args.appId.toString().isInteger()) throw new IllegalArgumentException("appId must be an integer app code id (got '${args.appId}')".toString())

    def hasSourceMode = [args.resave, args.sourceFile, args.source, args.importUrl].count { it } > 0
    def result
    if (hasSourceMode) {
        result = toolUpdateItemCodeInner("app", "appId", args, packageWorkerContext)   // gate already fired above
        if (result?.success != true) return result               // source update failed -- leave OAuth untouched
    } else {
        result = [success: true, appId: args.appId.toString(), message: "OAuth settings updated (no source change)."]
    }

    // As a number: the hub reads "0163" as 163, so a padded id would pass the own-app check as text.
    def oauthRes = _updateAppOAuth(args.appId.toString().toInteger(), args.oauth)
    result.oauth = oauthRes
    if (oauthRes.success != true) {
        result.success = false
        result.remove("message")
        // The request may have reached the hub, so the text does not claim that nothing changed.
        result.error = (hasSourceMode ? "The source was saved, but the OAuth change failed: ${oauthRes.error}" : oauthRes.error).toString()
        result.note = [result.note, hasSourceMode ? "Do not send the source again: retry with oauth alone." : null, oauthRes.note].findAll().join(" ")
        if (hasSourceMode) result.partial = true
    }
    return result
}

private void _validateOAuthArg(oauth) {
    if (!(oauth instanceof Map)) {
        throw new IllegalArgumentException("oauth must be an object, e.g. {enabled: true} (optionally clientId, clientSecret, refreshSecret).")
    }
    List unknown = ((oauth as Map).keySet().collect { it.toString() } - ['enabled', 'clientId', 'clientSecret', 'refreshSecret']).sort()
    if (unknown) throw new IllegalArgumentException("Unknown oauth field${unknown.size() == 1 ? '' : 's'}: ${unknown.join(', ')}. Valid: enabled, clientId, clientSecret, refreshSecret. Nothing was changed.".toString())
    _requireJsonBooleans(oauth, ['enabled', 'refreshSecret'], "oauth.")
    ['clientId', 'clientSecret'].each { k ->
        if (oauth[k] != null && !(oauth[k] instanceof String)) throw new IllegalArgumentException("oauth.${k} must be a string. Nothing was changed.".toString())
    }
}

// Enable/configure OAuth on an app code definition via /app/updateOAuth (the UI's "Enable OAuth in
// App" step). Mirrors the admin UI: pre-fills clientId/clientSecret from the app's current values
// unless the caller overrides them, so re-running never clobbers an already-enabled app; a fresh app
// has empty creds and the hub generates them. If the current-creds read FAILS, it refuses (returns
// success:false) rather than submit empty creds and risk blanking a live client. Returns the
// resulting clientId/clientSecret.
private Map _updateAppOAuth(appId, oauth) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def run = {
        // Self-protection: never alter the MCP server's OWN app OAuth -- the clientId/secret back the
        // live /mcp access token, so changing them would break this very connection. Gated like the
        // source self-update guard (Developer Mode required to override). Match BOTH the installed-INSTANCE
        // id (app.id) AND the Apps Code CLASS id -- OAuth targets the class id, which differs from app.id,
        // so an instance-id-only check would miss the real self-OAuth attempt.
        boolean isSelf = false
        def selfInstanceId = app?.id?.toString()
        if (selfInstanceId != null && appId?.toString() == selfInstanceId) {
            isSelf = true
        } else {
            def selfClassId = _resolveSelfAppClassId()
            if (selfClassId == null && !settings.enableDeveloperMode) {
                throw new IllegalArgumentException("hub_update_app cannot verify that appId ${appId} is not the MCP server's own app: the server's Apps Code class id could not be resolved. The OAuth settings were not changed. Retry when the app-code list is available.")
            }
            if (selfClassId != null && appId?.toString() == selfClassId.toString()) isSelf = true
        }
        if (isSelf && !settings.enableDeveloperMode) {
            mcpLog("warn", "hub-admin", "hub_update_app: OAuth change to the MCP server's own app (id=${appId}) BLOCKED -- Developer Mode is off")
            throw new IllegalArgumentException("hub_update_app refuses to change the MCP server's own OAuth (appId=${appId}) while Developer Mode is off -- its client id/secret back the live /mcp access token and changing them would break this connection. Enable Developer Mode to override.")
        }

        boolean enabled = (oauth.enabled != null) ? (oauth.enabled == true) : true
        boolean refreshSecret = (oauth.refreshSecret == true)
        String clientId = (oauth.clientId != null) ? oauth.clientId.toString() : null
        String clientSecret = (oauth.clientSecret != null) ? oauth.clientSecret.toString() : null
        if (clientId == null || clientSecret == null) {
            def cur = _readAppOAuthCreds(appId)
            if (cur?.missing) {
                return [success: false, error: "No app code with ID ${appId} was found on the hub.".toString(),
                        note: "Find the app code ID with ${_codeListCall("app")} and call again. See ${_codeGuidePointer()}.".toString()]
            }
            if (cur == null) {
                // Read FAILED -- can't tell whether the app already has creds. Submitting empty would
                // clobber existing ones, so refuse rather than risk blanking a live OAuth client.
                return [success: false, error: "Could not read the app's current OAuth credentials to preserve them.",
                        note: "Refusing to submit empty credentials (would clobber an already-enabled app's live creds). Pass clientId + clientSecret explicitly, or retry."]
            }
            if (clientId == null) clientId = cur.clientId?.toString() ?: ""
            if (clientSecret == null) clientSecret = cur.clientSecret?.toString() ?: ""
        }

        try {
            // Query MAP, not an embedded querystring: the platform client escapes an embedded '?'
            // into the literal path and /app/updateOAuth is an EXACT route, so the embedded form
            // 404s (see the _hubRequest guard). No manual URLEncoder here either -- the query map
            // encodes the values, and pre-encoding them would double-encode.
            def respText = hubInternalGet("/app/updateOAuth", [
                id: appId.toString(),
                oauthEnabled: enabled,
                clientId: clientId,
                clientSecret: clientSecret,
                refreshSecret: refreshSecret
            ], 30)
            // Distinguish "the hub answered, and said no" from "that was not a hub answer at all",
            // mirroring hubInternalPostJson's _unparseable split. No note blames the app's source: the hub
            // turns OAuth on for an app that declares neither an oauth block nor mappings.
            def parsed = null
            boolean unparseable = false
            if (respText) {
                try { parsed = new groovy.json.JsonSlurper().parseText(respText) }
                catch (Exception parseErr) { unparseable = true }
            }
            if (parsed instanceof Map) {
                if (parsed.success == true) {
                    return [success: true, enabled: enabled,
                            clientId: parsed.clientId ?: (clientId ?: null),
                            clientSecret: parsed.clientSecret ?: (clientSecret ?: null)]
                }
                // Surface the hub's own error text from a structured failure rather than a generic message.
                if (parsed.error || parsed.message) {
                    return [success: false, error: (parsed.error ?: parsed.message)?.toString(), response: respText?.take(300),
                            note: "If the hub did not find the app, get its ID from ${_codeListCall("app")}.".toString()]
                }
            }
            if (unparseable) {
                return [success: false, error: "/app/updateOAuth returned a non-JSON body", response: respText?.take(300),
                        note: "The hub may be restarting, and the change may have landed: check the app's OAuth settings on its code page before retrying."]
            }
            if (!respText) {
                return [success: false, error: "/app/updateOAuth returned an empty body",
                        note: "The request reached the hub but produced no answer, so the change may have landed: check the app's OAuth settings on its code page before retrying."]
            }
            return [success: false, error: "/app/updateOAuth did not report success", response: respText?.take(300),
                    note: "Check the app's OAuth settings on its code page before retrying."]
        } catch (Exception e) {
            mcpLogError("hub-admin", "OAuth update failed", e)
            return [success: false, error: "OAuth update failed: ${e.message}", note: "The change may have landed: check the app's OAuth settings on its code page before retrying, above all with refreshSecret. Check the app id too."]
        }
    }
    return run()
}

// Read an app code definition's current OAuth client id/secret from the app-detail JSON
// (/app/list/single/data/<id> returns [{...oauthClientId, oauthClientSecret...}]). Used to preserve
// existing creds on re-enable. Three answers, which the caller must keep apart:
//   {clientId, clientSecret}: read; null values are a fresh app, so send empty and the hub generates them
//   {missing: true}: the hub has no app with this id
//   null: the read failed, so refuse rather than blank an enabled app's live creds. No other read returns
// the creds; the hub compiles the whole app to answer this one, so only an OAuth change makes it.
private _readAppOAuthCreds(appId) {
    try {
        def txt = hubInternalGet("/app/list/single/data/${java.net.URLEncoder.encode(appId.toString(), 'UTF-8')}", null, 30)
        def d = txt ? new groovy.json.JsonSlurper().parseText(txt) : null
        if (d instanceof List && !d) return [missing: true]   // the hub's answer for an id it does not have
        def o = (d instanceof List && d) ? d[0] : (d instanceof Map ? d : null)
        if (!(o instanceof Map)) return null   // unreadable / unrecognized shape -- NOT "no creds"
        return [clientId: o.oauthClientId, clientSecret: o.oauthClientSecret]
    } catch (Exception e) {
        mcpLogError("hub-admin", "Could not read current OAuth creds for app ${appId}", e)
        return null
    }
}

def toolUpdateDriverCode(args) {
    requireDestructiveConfirm(args.confirm)

    // Bulk mode validation: updates array and single-driver fields are mutually exclusive
    if (args.updates != null) {
        if (args.driverId != null || args.source != null || args.sourceFile != null || args.importUrl != null || args.resave != null || args.expectedVersion != null) {
            throw new IllegalArgumentException("Cannot supply both 'updates' (bulk mode) and single-driver fields (driverId/source/sourceFile/importUrl/resave/expectedVersion). Use one mode or the other -- expectedVersion belongs on each entry inside updates[] for bulk.")
        }
        if (!(args.updates instanceof List)) {
            throw new IllegalArgumentException("'updates' must be an array of objects, each with 'driverId' and 'sourceFile' (or 'source', 'importUrl', or 'resave').")
        }
        if (args.updates.isEmpty()) {
            throw new IllegalArgumentException("'updates' array must not be empty.")
        }

        // Bulk mode: apply each update in sequence, continue on per-item errors
        List bulkEntryKeys = _toolCatalogIndexes().updateEntryArgs.hub_update_driver
        def itemResults = []
        def allSucceeded = true
        for (int idx = 0; idx < args.updates.size(); idx++) {
            // Retain the untouched suffix, including repeated IDs and each expectedVersion.
            if (idx > 0 && _resumableBudgetExceeded(null)) {
                return [success: allSucceeded, status: "in_progress", updates: itemResults,
                        updatesRemaining: args.updates.subList(idx, args.updates.size()),
                        lastBackup: formatTimestamp(state.lastBackupTimestamp),
                        resume: [note: "Completed driver updates are retained. Continue with only updatesRemaining, preserving their order and expectedVersion values."]]
            }
            def item = args.updates[idx]
            // A misspelled lock must not fall through to a lock-free save of this entry, and a
            // misspelled driverId is named rather than reported as missing.
            def unknownKeys = item instanceof Map ? item.keySet().collect { it as String }.findAll { !(it in bulkEntryKeys) } : []
            if (unknownKeys) {
                itemResults << [driverId: item.driverId?.toString() ?: "item[${idx}]", success: false, error: "Unknown updates[] argument${unknownKeys.size() == 1 ? '' : 's'}: ${unknownKeys.sort().join(', ')}. Nothing was changed for this driver. Valid arguments: ${bulkEntryKeys.join(', ')}.", note: "Correct or remove the key and send this entry again. See ${_codeGuidePointer()}.".toString()]
                allSucceeded = false
                continue
            }
            if (!(item instanceof Map) || !item.driverId) {
                itemResults << [driverId: (item instanceof Map ? item.driverId?.toString() : null) ?: "item[${idx}]", success: false, error: "Each updates entry must have a 'driverId' field."]
                allSucceeded = false
                continue
            }
            try {
                def singleArgs = [driverId: item.driverId]
                if (item.sourceFile != null) singleArgs.sourceFile = item.sourceFile
                if (item.source != null) singleArgs.source = item.source
                if (item.importUrl != null) singleArgs.importUrl = item.importUrl
                if (item.backup != null) singleArgs.backup = item.backup
                if (item.resave != null) singleArgs.resave = item.resave
                // Use containsKey so explicit `expectedVersion: null` propagates and hits Inner's
                // null-rejector; the resulting IAE is caught below and recorded per-item.
                if (item.containsKey('expectedVersion')) singleArgs.expectedVersion = item.expectedVersion
                def r = toolUpdateItemCodeInner("driver", "driverId", singleArgs)
                def entry = [driverId: item.driverId.toString(), success: r.success == true]
                if (r.success) {
                    entry.sourceMode = r.sourceMode
                    entry.sourceLength = r.sourceLength
                } else {
                    entry.error = r.error ?: "Update failed"
                    if (r.note) entry.note = r.note
                    if (r.outcomeUnknown) entry.outcomeUnknown = true
                    if (r.retryable) entry.retryable = true
                    if (r.lastBackup) entry.lastBackup = r.lastBackup
                    if (r.conflict) {
                        entry.conflict = true
                        if (r.containsKey('expectedVersion')) entry.expectedVersion = r.expectedVersion
                        if (r.currentVersion != null) entry.currentVersion = r.currentVersion
                    }
                    allSucceeded = false
                }
                itemResults << entry
            } catch (Exception e) {
                mcpLogError("hub-admin", "Bulk hub_update_driver item ${idx} (driverId ${item.driverId}) threw", e)
                itemResults << [driverId: item.driverId.toString(), success: false, error: e.message ?: e.toString(), errorClass: e.class.simpleName]
                allSucceeded = false
            }
        }

        def successCount = itemResults.count { it.success == true }
        mcpLog("info", "hub-admin", "Bulk hub_update_driver: ${successCount}/${itemResults.size()} succeeded")
        Map out = [
            success: allSucceeded,
            message: allSucceeded ? "All ${itemResults.size()} driver(s) updated successfully." : "${successCount} of ${itemResults.size()} driver(s) updated successfully.",
            updates: itemResults,
            lastBackup: formatTimestamp(state.lastBackupTimestamp)
        ]
        if (successCount > 0 && !allSucceeded) out.partial = true
        if (itemResults.any { it.outcomeUnknown == true }) out.outcomeUnknown = true
        return out
    }

    // Single-driver mode: gate already fired above, dispatch to Inner directly.
    return toolUpdateItemCodeInner("driver", "driverId", args)
}

private boolean _isMissingItemBackupFailure(String type, Exception e) {
    // The backup read is the first request a delete makes, so it is where a missing app or library
    // shows: no source for an app (whose delete answers status:true for any id), an empty list for a
    // library. A missing driver's read fails with a server error that does not say why.
    if (!(e instanceof IllegalArgumentException)) return false
    if (type == "app") return e.message?.contains("no source code returned")
    if (type == "library") return e.message?.contains("library not found")
    return false
}

private String _deleteInUseNote(String type) {
    if (type == "library") return "Remove the #include references from apps and drivers first."
    if (type == "driver") return "Switch its devices to another driver first."
    return "Remove its app instances first."
}

private Map _deleteRefusal(String type, String id, hubMsg, String responseText) {
    // The hub refuses a delete of an item in use with a message saying so, and a delete of a driver
    // that does not exist with a bare status:false; only the first gets the in-use advice.
    String listCall = _codeListCall(type)
    Map out = [success: false, id: id, type: type, response: responseText?.take(500)]
    String msg = hubMsg?.toString()?.trim()
    if (!msg) {
        out.error = "The hub refused the delete of ${type} ${id} without giving a reason. The ${type} may not exist.".toString()
        out.note = "Check ${listCall} for the ${type} id.".toString()
    } else if (msg =~ /(?i)\bin use\b/) {
        out.error = msg
        out.note = _deleteInUseNote(type)
    } else {
        out.error = msg
        out.note = "Check ${listCall} for the ${type} id.".toString()
    }
    return out
}

private Integer _deleteIdArg(rawId) {
    // A positive Integer written as plain digits: no sign, no spaces, nothing a hub path would carry
    // verbatim.
    String raw = rawId?.toString()
    if (raw != null && raw ==~ /\d{1,10}/) {
        Long value = raw as Long
        if (value > 0 && value <= Integer.MAX_VALUE) return value as Integer
    }
    throw new IllegalArgumentException("itemId is required and must be a positive integer (got: '${rawId}')")
}

def toolDeleteItem(args) {
    String type = args.type?.toString()
    if (!(type in ["app", "driver", "library"])) {
        throw new IllegalArgumentException("type is required and must be one of: app, driver, library")
    }
    requireDestructiveConfirm(args.confirm)
    Integer idInt = _deleteIdArg(args.itemId)
    // The result carries the canonical digits as a String, the schema type of itemId.
    String id = idInt.toString()
    String label = type.capitalize()

    def backupTaken = null
    try {
        backupTaken = (type == "library") ? backupLibrarySource(id) : backupItemSource(type, id)
    } catch (Exception backupErr) {
        // An unreadable backup index refuses the delete: the backup's fate is unknown.
        Map unavailable = _itemBackupIndexUnavailableResult(backupErr)
        if (unavailable != null) return unavailable + [id: id, type: type]
        // No delete without a backup: the delete is what makes the source unrecoverable.
        mcpLog("warn", "hub-admin", "Pre-delete backup failed for ${type} ${id}: ${backupErr.message} -- delete not sent")
        String listCall = _codeListCall(type)
        if (_isMissingItemBackupFailure(type, backupErr)) {
            return [success: false, error: "${label} ${id} does not exist".toString(), id: id, type: type,
                    note: "Nothing was deleted. ${listCall} lists the ${type} ids.".toString()]
        }
        if (backupErr.message?.contains("file upload failed")) {
            return [success: false, error: "Pre-delete backup failed for ${type} ${id}: ${backupErr.message}".toString(), id: id, type: type,
                    note: "Nothing was deleted. Retry once File Manager accepts writes.".toString()]
        }
        return [success: false, error: "Could not read the source of ${type} ${id} for the pre-delete backup: ${backupErr.message}. The ${type} may not exist.".toString(),
                id: id, type: type, note: "Nothing was deleted. Check ${listCall} for the ${type} id.".toString()]
    }

    String deletePath = [app: "/app/edit/deleteJsonSafe/", driver: "/driver/editor/deleteJson/", library: "/library/edit/deleteJson/"][type]
    mcpLog("warn", "hub-admin", "Deleting ${type} ID: ${id}")
    try {
        def responseText = hubInternalGet("${deletePath}${idInt}".toString())
        def parsed = null
        if (responseText) {
            try { parsed = new groovy.json.JsonSlurper().parseText(responseText) }
            catch (Exception parseErr) { mcpLog("warn", "hub-admin", "Delete ${type} ${id}: response is not JSON") }
        }
        if (!(parsed instanceof Map) || !(parsed.containsKey("success") || parsed.containsKey("status"))) {
            return [success: false, error: "Could not confirm the delete of ${type} ${id}: the hub's reply is not a recognized answer.".toString(),
                    id: id, type: type, response: responseText?.take(500),
                    note: "Check ${_codeListCall(type)} to see whether the ${type} is still there.".toString()]
        }
        if (parsed.success != true && parsed.status?.toString() != "true") {
            def hubMsg = parsed.message ?: parsed.error ?: parsed.errorMessage
            mcpLog("warn", "hub-admin", "Delete ${type} ${id} refused: ${hubMsg ?: 'no reason given'}")
            return _deleteRefusal(type, id, hubMsg, responseText)
        }

        mcpLog("info", "hub-admin", "${label} ID ${id} deleted successfully")
        // .toString() because the stored key is a String but Map.get(GString) does not coerce (hashCode mismatch → silent null).
        def backupEntry = (_itemBackupManifest())?.get("${type}_${id}".toString()) ?: backupTaken
        def result = [
            success: true,
            message: "${label} deleted successfully. Source code backed up to File Manager.".toString(),
            id: id,
            type: type,
            lastBackup: formatTimestamp(state.lastBackupTimestamp),
            backupFile: backupEntry?.fileName,
            backupRetentionNote: backupEntry ? _itemBackupRetentionNote() : null,
            restoreHint: backupEntry ? "To restore: use '${[app: 'hub_create_app', driver: 'hub_create_driver', library: 'hub_create_library'][type]}' with the backup source, or download ${backupEntry.fileName} from Hubitat > Settings > File Manager and re-install manually. ${_itemBackupRetentionNote()}".toString() : null
        ]
        return result
    } catch (Exception e) {
        mcpLogError("hub-admin", "${label} deletion failed", e)
        return [success: false, error: "${label} deletion failed: ${e.message}".toString(), id: id, type: type]
    }
}

def toolUpdateLibraryCode(args) {
    requireDestructiveConfirm(args.confirm)
    def libraryId = args.libraryId
    if (!libraryId) throw new IllegalArgumentException("libraryId is required")
    if (!libraryId.toString().isInteger() || libraryId.toString().toInteger() <= 0) throw new IllegalArgumentException("libraryId must be a positive integer (got: '${libraryId}')")
    Integer expectedVersion = _expectedVersionArg(args)

    // Resolve source: exactly one of resave/sourceFile/source/importUrl. Matches the mutex
    // enforcement in toolUpdateItemCodeInner -- tool schema advertises these as mutually exclusive.
    def sourceCode = null
    def sourceMode = null
    def freshVersion = null
    _requireJsonBooleans(args, ['resave', 'backup'])
    def modesSet = [args.resave, args.sourceFile, args.source, args.importUrl].count { it }
    if (modesSet == 0) {
        throw new IllegalArgumentException("One of 'source', 'sourceFile', 'importUrl', or 'resave' is required")
    }
    if (modesSet > 1) {
        throw new IllegalArgumentException("Provide exactly one of 'source', 'sourceFile', 'importUrl', or 'resave'")
    }

    if (args.resave) {
        sourceMode = "resave"
        mcpLog("info", "hub-admin", "Resave mode: fetching current library ID ${libraryId} source locally")
        def responseText = hubInternalGet("/library/list/single/data/${libraryId}")
        if (!responseText) throw new IllegalArgumentException("Could not fetch current source for library ID ${libraryId}")
        def parsed
        try {
            parsed = new groovy.json.JsonSlurper().parseText(responseText)
        } catch (Exception parseEx) {
            throw new IllegalArgumentException("Could not parse library source response for ID ${libraryId}: ${parseEx.message}")
        }
        if (!(parsed instanceof List) || parsed.isEmpty()) {
            throw new IllegalArgumentException("Library ID ${libraryId} not found")
        }
        def lib = parsed[0]
        sourceCode = lib.source
        freshVersion = lib.version
        if (!sourceCode) throw new IllegalArgumentException("Library ID ${libraryId} has no source to resave")
    } else {
        Map resolved = _resolveCodeSource(args)
        sourceCode = resolved.code
        sourceMode = resolved.mode
    }

    // Fail-closed: a backup that cannot be taken aborts the update, as for app and driver code.
    // backupLibrarySource reuses a backup from the last hour, keeping the pre-edit original.
    def backupEntry = null
    // No backup for a source that came from a URL (its history lives where that URL is published)
    // or when the caller passes backup=false; same rule as hub_update_app.
    def noBackupReason = null
    if (sourceMode == "importUrl") noBackupReason = "the source came from a URL, so its history lives where that URL is published"
    else if (args.backup == false) noBackupReason = "backup=false was passed"
    if (noBackupReason) {
        mcpLog("info", "hub-admin", "Pre-update source backup skipped for library ${libraryId}: ${noBackupReason}")
    } else {
        try {
            backupEntry = backupLibrarySource(libraryId.toString())
        } catch (Exception backupErr) {
            Map unavailable = _itemBackupIndexUnavailableResult(backupErr)
            if (unavailable == null) throw backupErr
            return unavailable + [libraryId: libraryId]
        }
    }
    // Same version rule as app and driver code: the version this call read (resave's fetch or a
    // backup taken just now), else read it; a reused backup's version may be up to an hour old.
    def sentVersion = freshVersion
    if (sentVersion == null && backupEntry?.fresh == true) sentVersion = backupEntry.version
    def versionFetchError = null
    if (sentVersion == null) {
        try {
            def versionText = hubInternalGet("/library/list/single/data/${libraryId}")
            def versionParsed = versionText ? new groovy.json.JsonSlurper().parseText(versionText) : null
            if (versionParsed instanceof List && !versionParsed.isEmpty()) sentVersion = versionParsed[0]?.version
        } catch (Exception vErr) {
            versionFetchError = vErr.message ?: vErr.toString()
            mcpLog("warn", "hub-admin", "Could not read the current version of library ID ${libraryId}: ${versionFetchError}")
        }
        // Nothing readable: a reused backup's version still serves a plain save, which the hub refuses
        // if it is stale; a lock needs a current read.
        if (sentVersion == null && expectedVersion == null) sentVersion = backupEntry?.version
    }
    if (sentVersion == null) {
        throw new IllegalArgumentException("Could not determine current version for library ID ${libraryId} -- version fetch failed (${versionFetchError ?: 'unknown'}) and no usable backup has a version. Check that the library exists.")
    }
    if (expectedVersion != null && sentVersion.toString() != expectedVersion.toString()) {
        return _versionConflictResult("library", "libraryId", libraryId, expectedVersion, sentVersion)
    }

    mcpLog("info", "hub-admin", "Updating library ID: ${libraryId} (version: ${sentVersion}, mode: ${sourceMode}, sourceLength: ${sourceCode.length()})")
    try {
        def result = _postLibrarySave(libraryId, sourceCode, sentVersion)
        def stale = _staleVersionRejection(result)
        if (stale != null) return _versionConflictResult("library", "libraryId", libraryId, sentVersion, stale.currentVersion, expectedVersion != null)

        // An empty body arrives as null and a page that is not JSON as an _unparseable Map: neither says the save landed.
        if (!(result instanceof Map) || !(result.success instanceof Boolean)) {
            String got = result == null ? "an empty answer" : result instanceof Map && result._unparseable ? result.message : result.toString().take(200)
            mcpLog("warn", "hub-admin", "Library ${libraryId} save was not confirmed: ${got}")
            return [success: false, libraryId: libraryId, error: "The hub did not confirm the library update: ${got}".toString(),
                    outcomeUnknown: true, note: _codeUpdateUnknownNote("library", libraryId, sentVersion)]
        }
        if (result.success == false) {
            def msg = _hubMessageText(result?.message) ?: "Hub returned failure"
            mcpLog("warn", "hub-admin", "Library update failed: ${msg}")
            return [
                success: false,
                error: "Library update failed: ${msg}",
                libraryId: libraryId,
                note: "Check the Groovy source code for syntax errors or compilation issues."
            ]
        }

        mcpLog("info", "hub-admin", "Library ID ${libraryId} updated successfully (mode: ${sourceMode})")
        def successResult = [
            success: true,
            message: "Library code updated successfully",
            libraryId: libraryId,
            previousVersion: sentVersion,
            newVersion: result?.version,
            sourceMode: sourceMode,
            sourceLength: sourceCode.length(),
            lastBackup: formatTimestamp(state.lastBackupTimestamp)
        ]
        if (sourceMode == "resave") successResult.note = "Source was fetched and re-saved entirely on-hub -- no cloud round-trip."
        if (sourceMode == "sourceFile") successResult.note = "Source was read from File Manager file '${args.sourceFile}' -- no cloud size limits."
        if (noBackupReason) successResult.sourceBackup = "skipped: ${noBackupReason}".toString()
        return successResult
    } catch (Exception e) {
        mcpLogError("hub-admin", "Library update failed", e)
        return [success: false, libraryId: libraryId, error: "Library update failed: ${e.message}", outcomeUnknown: true,
                note: _codeUpdateUnknownNote("library", libraryId, sentVersion)]
    }
}

private _postLibrarySave(libraryId, String sourceCode, version) {
    def body = groovy.json.JsonOutput.toJson([id: libraryId as Integer, source: sourceCode, version: version as Integer])
    return hubInternalPostJson("/library/saveOrUpdateJson", body)
}

def toolListInstalledApps(args) {
    def filter = args?.filter ?: "all"
    def includeHidden = args?.includeHidden == true
    def cursor = args?.cursor

    def validFilters = ["all", "builtin", "user", "disabled", "parents", "children"]
    if (!validFilters.contains(filter)) {
        throw new IllegalArgumentException("Invalid filter '${filter}'. Must be one of: ${validFilters.join(', ')}")
    }

    try {
        def parsed
        try {
            parsed = _codeListJson("/hub2/appsList")
        } catch (Exception e) {
            return _codeListFailure("hub_list_apps", "installed apps list", e.message)
        }
        if (!(parsed instanceof Map) || !(parsed.apps instanceof List)) return _codeListFailure("hub_list_apps", "installed apps list", "the answer had no app list")
        def apps = parsed.apps

        // Flatten tree to list with parentId.
        // If a parent is hidden and excluded from the output, its children are promoted to the
        // nearest visible ancestor (or null at root) so their parentId always references an
        // app actually present in the results — no orphan references.
        // NOTE: closure parameter is 'node' (not 'app') to avoid shadowing the Hubitat SDK's
        // `app` reference. Hubitat's `app` is used elsewhere for app.label, app.id, etc.
        def flat = []
        def recurse
        recurse = { Map node, parentId ->
            def d = node?.data ?: [:]
            def isHidden = d.hidden == true
            def included = includeHidden || !isHidden
            if (included) {
                flat << [
                    id: d.id,
                    // Strip embedded HTML some apps put in their list name (e.g.
                    // strikethrough/color spans), mirroring hub_get_app_config.
                    name: stripAppConfigHtml(d.name),
                    type: d.type,
                    // The app type's code-class id: the same id scope='types' lists and
                    // hub_get_source(type='app') / the hub's /app/editor/<id> page take, so an
                    // instance resolves to its code without matching on the (ambiguous) type name.
                    appTypeId: d.appTypeId,
                    disabled: d.disabled == true,
                    user: d.user == true,
                    hidden: isHidden,
                    // The hub flags an app whose type is retired (e.g. the legacy Sonos integration).
                    deprecated: d.deprecated == true,
                    parentId: parentId,
                    hasChildren: (node?.children?.size() ?: 0) > 0,
                    childCount: node?.children?.size() ?: 0
                ]
            }
            def childParentId = included ? d.id : parentId
            node?.children?.each { c -> recurse(c, childParentId) }
        }
        apps.each { a -> recurse(a, null) }

        def filtered = flat.findAll { entry ->
            switch (filter) {
                case "all": return true
                case "builtin": return !entry.user
                case "user": return entry.user
                case "disabled": return entry.disabled
                case "parents": return entry.hasChildren
                case "children": return entry.parentId != null
                default:
                    // Whitelist-validated above; reaching here means validFilters and this
                    // switch have drifted. Throw rather than return an over-broad result,
                    // so the mismatch is visible instead of silently shipping stale data.
                    throw new IllegalStateException("filter branch missing for '${filter}' -- validFilters and switch have drifted")
            }
        }

        if (args?.nameFilter) filtered = _nameFiltered(filtered, args.nameFilter, true)
        def paged = _paginateList(filtered, cursor, 50, "hub_list_apps")
        def result = [
            apps: paged.page,
            count: paged.page.size(),
            filter: filter,
            totalOnHub: flat.size()
        ]
        if (cursor != null) {
            result.total = filtered.size()
            if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
        }
        return result
    } catch (IllegalArgumentException e) {
        throw e  // let cursor / arg-validation surface as a validation result; don't reframe as transport failure
    } catch (IllegalStateException e) {
        // Programmer error -- e.g. validFilters / switch drift on the filter whitelist.
        // Don't reframe as a transport failure; surface so the drift gets fixed instead
        // of swallowed under a misleading "hub blip" note.
        mcpLogError("installed-apps", "hub_list_apps internal invariant violated", e)
        throw e
    } catch (Exception e) {
        // The read itself has its own failure answer above, so this is an unexpected shape inside an app entry.
        mcpLogError("installed-apps", "hub_list_apps failed", e)
        return [success: false, error: "Failed to list installed apps: ${e.message}", note: "The hub's app list had an unexpected entry. Retry; if it keeps failing, report it with hub_report_issue."]
    }
}

def _getAllToolDefinitions_partCodeManagement() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        // ==================== HUB ADMIN READ TOOLS ====================
        // get_hub_details merged into hub_get_info (core tool)
        [
            name: "hub_list_apps",
            description: """List apps on the hub — running instances or installed app code/types (see scope).[[FLAT_TRIM]] scope='types' returns both community and built-in app types, each tagged system/isBuiltIn and with its menu tab (Apps/Automations/Integrations). Use system=false/isBuiltIn=false to isolate community (user-installed) types, or menu to group types by the admin UI's Apps/Automations/Integrations tabs. menu is null for a type that declares none. See hub_get_tool_guide(section='builtin_app_tools_apps').[[/FLAT_TRIM]] Per-app event history: hub_list_device_events with appId.[[FLAT_TRIM]] Each instance row carries appTypeId, the app type's code-class id shared with scope='types' and hub_get_source(type='app'), so an instance resolves to its code without matching on the type name. Requires the Read master.[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    scope: [type: "string", enum: ["instances", "types"], description: "What to list. 'instances' (default) = running app instances with parent/child tree; 'types' = installed app-type catalog (community + built-in), each with system/isBuiltIn and menu (Apps/Automations/Integrations tab, null if undeclared).", default: "instances"],
                    filter: [type: "string", enum: ["all", "builtin", "user", "disabled", "parents", "children"], description: "scope='instances' only (refused with 'types'): category filter."],
                    nameFilter: [type: "string", description: "Name contains (case-insensitive); for scope='instances' the app type too, so 'Button Rule' finds Button Rules, which are named after their button."],
                    includeHidden: [type: "boolean", description: "scope='instances' only (refused with 'types'): include hidden apps (typically Hubitat internal). Default: false", default: false],
                    cursor: [type: "string", description: "Opt-in pagination cursor. Omit for unbounded (subject to 99KB guard); pass \"\" for the first page, iterate nextCursor (page size 50)."]
                ]
            ]
        ],
        [
            name: "hub_list_drivers",
            description: "List device driver types on the hub.[[FLAT_TRIM]] Requires Read master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    include: [type: "string", enum: ["user", "all"], description: "Scope: 'user' (default) = user-installed drivers only; 'all' = full catalog (system + virtual + user), paged 50 per page."],
                    nameFilter: [type: "string", description: "Name contains (case-insensitive)."],
                    cursor: [type: "string", description: "Pagination cursor (page size 50): iterate nextCursor until it is absent. include='all' always pages (no cursor = first page); include='user' returns the whole list unless a cursor is given (\"\" for the first page)."]
                ]
            ]
        ],
        [
            name: "hub_list_libraries",
            description: "List all Groovy libraries installed on the hub (id, name, namespace, version, and the app and driver types that use each). Use this to discover a library's id, then read its source with hub_get_source(type='library', id=N)[[FLAT_TRIM]]; the source is omitted here to keep the list lean[[/FLAT_TRIM]].[[FLAT_TRIM]] Requires Read master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    cursor: [type: "string", description: "Opt-in pagination cursor. Omit for unbounded; pass \"\" for the first page, iterate nextCursor (page size 50)."]
                ]
            ]
        ],
        // Hub Admin App/Driver Source Read Tools
        [
            name: "hub_get_source",
            description: "Get the Groovy source of an installed app, driver, or library, with its version. Supports chunked reading (offset/length); large sources are saved to the File Manager on the offset-0 read for the matching update tool's sourceFile mode. Built-in apps and drivers have no readable source.[[FLAT_TRIM]] Requires Read master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    type: [type: "string", enum: ["app", "driver", "library"], description: "What kind of code to read."],
                    id: [type: "string", description: "Code ID (positive integer) from hub_list_apps(scope='types'), hub_list_drivers or hub_list_libraries."],
                    offset: [type: "integer", description: "Char offset to start reading from (0 or more). Default: 0"],
                    length: [type: "integer", description: "Max chars, 1 or more (default 30000, max 64000)."]
                ],
                required: ["type", "id"]
            ]
        ],
        // Hub Admin App/Driver Management Write Tools
        [
            name: "hub_create_app",
            description: """⚠️ Install new app. Show code to user and get confirmation first.

Supply the code via exactly one of source / sourceFile / importUrl (mutually exclusive; see each param).

[[FLAT_TRIM]]
After the code installs, create a running instance with a SECOND call: hub_create_app(codeAppId: <newAppId>, confirm: true).
[[/FLAT_TRIM]]

The hub compiles on save and returns success=false with its error. Requires Write master + confirm + backup <24h. Returns the new appId and version (codeAppId: the instanceAppId).
[[FLAT_TRIM]]
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    source: [type: "string", description: "Inline Groovy source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-app.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    codeAppId: [type: "integer", description: "Second-step mode: instantiate already-installed code (the appId from a prior call, or a built-in type's id from hub_list_apps(scope='types')) and commit the install; not combinable with source/sourceFile/importUrl."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_create_driver",
            description: """⚠️ Install new driver. Show code to user and get confirmation first.

Supply the code via exactly one of source / sourceFile / importUrl (mutually exclusive; see each param). Send driver creates one at a time, never in parallel; for >1 driver use BULK mode (the installs param), which runs them in order.

The hub compiles on save and returns success=false with its error. Requires Write master + confirm + backup <24h. Returns the new driverId and version (bulk: one result per entry).
[[FLAT_TRIM]]
MCP 2026-07-28 clients automatically continue this slow write and can replay its retained terminal response. Older clients can still lose the response on a transport drop; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    source: [type: "string", description: "Inline Groovy source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-code.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    installs: [
                        type: "array",
                        description: "Bulk mode: one round-trip for many drivers. Each entry {source|sourceFile|importUrl}; cannot mix with single-driver fields; continue-on-error.",
                        items: [
                            type: "object",
                            additionalProperties: false,
                            properties: [
                                sourceFile: [type: "string", description: "File Manager filename (preferred)."],
                                source: [type: "string", description: "Inline source (stubs only)."],
                                importUrl: [type: "string", description: "URL the hub fetches directly."]
                            ]
                        ]
                    ],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_update_app",
            description: """⚠️ CRITICAL: Modify existing app code. Read current source first, explain changes, get confirmation.

Supply the new code via exactly one of source / sourceFile / importUrl, or resave to recompile in place (see each param). Optionally enable OAuth via the oauth param (apps only), alone or alongside a source change.

Auto-backs up before modifying. Requires Write master + confirm + backup <24h.[[FLAT_TRIM]]

Self-update guard: refuses to overwrite the MCP server's own app source or OAuth unless Developer Mode is on.[[/FLAT_TRIM]]
[[FLAT_TRIM]]
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    appId: [type: "string", description: "The app ID (Apps Code id) to update"],
                    source: [type: "string", description: "Inline Groovy source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-code.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    resave: [type: "boolean", description: "Re-save the current source without changes.[[FLAT_TRIM]] Runs entirely on-hub.[[/FLAT_TRIM]]"],
                    backup: [type: "boolean", description: "false: no pre-save backup.[[FLAT_TRIM]] Default true: the current source goes to File Manager first (hub_list_backups scope=source). Never taken in importUrl mode: the URL's publisher keeps the history.[[/FLAT_TRIM]]"],
                    expectedVersion: [type: "integer", description: "OPTIONAL lock: saves only if the code is still at this version, else conflict:true, no write."],
                    triggerUpdated: [type: "integer", description: "OPTIONAL: running instance appId to refresh via updated() after saving, by re-submitting its mainPage Done form from live settings.[[FLAT_TRIM]] A protected target without Developer Mode is refused before the save; unreadable live settings refuse the submit; when the refresh fails the code stays deployed (success:true, partial:true, updatedFired:false, repairHints). Omit for the editor's plain Save.[[/FLAT_TRIM]]"],
                    oauth: [type: "object", description: "OPTIONAL: enable/configure OAuth on this app (apps only); e.g. {enabled:true}. Full shape: hub_get_tool_guide(section='hub_admin_write_code')."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."],
                    bestPracticeKey: [type: "string"]
                ],
                required: ["appId", "confirm"]
            ]
        ],
        [
            name: "hub_update_driver",
            description: """⚠️ CRITICAL: Modify existing driver code. Read current source first, explain changes, get confirmation.

Supply the new code via exactly one of source / sourceFile / importUrl, or resave to recompile in place (see each param). For >1 driver use BULK mode (the updates param).

Auto-backs up before modifying. Requires Write master + confirm + backup <24h.
[[FLAT_TRIM]]
MCP 2026-07-28 clients automatically continue this slow write and can replay its retained terminal response. Older clients can still lose the response on a transport drop; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    driverId: [type: "string", description: "The driver ID to update (single-driver mode). Omit when using 'updates' array."],
                    source: [type: "string", description: "Inline Groovy source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-code.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    resave: [type: "boolean", description: "Re-save the current source without changes.[[FLAT_TRIM]] Runs entirely on-hub.[[/FLAT_TRIM]]"],
                    backup: [type: "boolean", description: "false: no pre-save backup.[[FLAT_TRIM]] Default true: the current source goes to File Manager first (hub_list_backups scope=source). Never taken in importUrl mode: the URL's publisher keeps the history.[[/FLAT_TRIM]]"],
                    expectedVersion: [type: "integer", description: "OPTIONAL lock: saves only if the code is still at this version, else conflict:true, no write.[[FLAT_TRIM]] Bulk: inside each updates[] entry.[[/FLAT_TRIM]]"],
                    updates: [
                        type: "array",
                        description: "Bulk mode: one round-trip for many drivers. Each entry {driverId, sourceFile|source|importUrl|resave, optional expectedVersion}; cannot mix with single-driver fields; continue-on-error.",
                        items: [
                            type: "object",
                            additionalProperties: false,
                            properties: [
                                driverId: [type: "string", description: "The driver ID to update"],
                                sourceFile: [type: "string", description: "File Manager filename (preferred)."],
                                source: [type: "string", description: "Inline source (stubs only)."],
                                importUrl: [type: "string", description: "URL the hub fetches directly."],
                                resave: [type: "boolean", description: "Re-save without changes."],
                                backup: [type: "boolean"],
                                expectedVersion: [type: "integer", description: "OPTIONAL lock for this item only."]
                            ],
                            required: ["driverId"]
                        ]
                    ],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."],
                    bestPracticeKey: [type: "string"]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_delete_item",
            description: """⚠️ DESTRUCTIVE: Permanently delete an app, driver, or library. Auto-backs up the source before deletion.

[[FLAT_TRIM]]
Pre-flight by type: apps -- remove app instances via the Hubitat UI first; drivers -- switch any devices to a different driver first; libraries -- ensure no apps/drivers still #include it (else compile errors).
[[/FLAT_TRIM]]

Tell the user the item name/ID, warn it's permanent, get confirmation. Requires Write master + confirm + backup <24h.
[[FLAT_TRIM]]
For type=driver, MCP 2026-07-28 clients automatically continue this slow write and can replay its retained terminal response. Other item types and older clients can still lose the response on a transport drop; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    type: [type: "string", enum: ["app", "driver", "library"], description: "What to delete."],
                    itemId: [type: "string", description: "App/driver/library code ID (positive integer), from hub_list_apps(scope='types') / hub_list_drivers / hub_list_libraries respectively."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."]
                ],
                required: ["type", "itemId", "confirm"]
            ]
        ],
        // Hub Admin Library Management Tools
        [
            name: "hub_create_library",
            description: """⚠️ Install new Groovy library code. Libraries are #include'd by drivers/apps. Show code to user and get confirmation first.

Provide exactly one of source / sourceFile / importUrl (see each param).

Source must include a library() block with name/namespace/author/description (all required). The hub does NOT compile-check libraries at install -- syntax errors surface only when an app/driver #includes it. Requires Write master + confirm + backup <24h. Returns the new libraryId and version.
[[FLAT_TRIM]]
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    source: [type: "string", description: "Inline source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-code.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_update_library",
            description: """⚠️ CRITICAL: Modify existing library code. Read current source first, explain changes, get confirmation.

Supply the new code via exactly one of source / sourceFile / importUrl, or resave to recompile in place (see each param). Not compile-checked at save (see hub_create_library).

Auto-backs up before modifying. Requires Write master + confirm + backup <24h.
[[FLAT_TRIM]]
A transport drop can lose the response while the hub still commits this write; verify current hub state before retrying. See hub_get_tool_guide(section='slow_ops').
[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                additionalProperties: false,
                properties: [
                    libraryId: [type: "string", description: "The library ID to update"],
                    source: [type: "string", description: "Inline source (stubs only)."],
                    sourceFile: [type: "string", description: "File Manager filename (write it first via hub_write_file), e.g. my-code.groovy."],
                    importUrl: [type: "string", description: "URL the hub fetches directly (http/https)."],
                    resave: [type: "boolean", description: "Re-save the current source without changes.[[FLAT_TRIM]] Runs entirely on-hub.[[/FLAT_TRIM]]"],
                    backup: [type: "boolean", description: "false: no pre-save backup.[[FLAT_TRIM]] Default true: the current source goes to File Manager first (hub_list_backups scope=source). Never taken in importUrl mode: the URL's publisher keeps the history.[[/FLAT_TRIM]]"],
                    expectedVersion: [type: "integer", description: "OPTIONAL lock: saves only if the code is still at this version, else conflict:true, no write."],
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved."],
                    bestPracticeKey: [type: "string"]
                ],
                required: ["libraryId", "confirm"]
            ]
        ],
        // Hub Admin App Configuration Read (grouped with installed-apps peers)
        [
            name: "hub_get_app_config",
            description: """Read an installed classic app's page as the Hubitat UI renders it: the app's identity, the page's sections with each input in the shape hub_set_native_app(operation:'form') returns it, and its child apps and devices. The pages it links to are listed in page.hrefs. buttons ({title: [controlIds]}) and controls list what can be pressed, by the controlId that hub_set_native_app or hub_set_rule(operation:'form') takes as a step's activate value, and pageNote says when the hub rendered another page than pageName.[[FLAT_TRIM]] A parent's childAppGroups reads as hub_set_native_app operation 'group' takes it; config holds the settings of a Climate Scheduler, which operation 'config' writes.[[/FLAT_TRIM]] Secret values are redacted unless Hide passwords and credentials is off (always for a per-client token).""",
            inputSchema: [
                type: "object",
                properties: [
                    appId: [type: "string", description: "Installed-app ID (decimal). From hub_list_apps (scope='instances'), hub_list_rules, or the numeric id in the Hubitat UI URL (/installedapp/configure/<id>)."],
                    pageName: [type: "string", description: "The page to read instead of the default page: a page.hrefs[].page name from a page of this app already read."],
                    includeSettings: [type: "boolean", description: "Include the raw app-internal settings key-value map (default false). Set true only for power-user inspection.", default: false],
                    includeHtml: [type: "boolean", description: "Return each paragraph's HTML as the hub sends it instead of its text (default false). Use it when unsupported lists a button that needs a browser: the page's script shows which input it fills, and that input can be submitted directly.", default: false],
                    includeStatus: [type: "boolean", description: "Also return the app's App Status lists: appState (the app's stored state as [{name, value}], credential-named values redacted), eventSubscriptions and scheduledJobs[[FLAT_TRIM]], whose map data is masked by key name and string data shown as stored, a credential-named URL query value masked[[/FLAT_TRIM]] (default false). Works with summary=true. Lists too large for one response come back cut, with statusTruncated=true; read the values with stateKeys.", default: false],
                    stateKeys: [type: "array", items: [type: "string"], description: "Read only these appState entries, by name, with no page; every other option is ignored. A value too long for one response comes in parts: call again with cursor=nextCursor and join the valuePart texts."],
                    cursor: [type: "string", description: "With stateKeys: the nextCursor of the previous read."],
                    summary: [type: "boolean", description: "Fast identity-only read: returns the thin app record (id, name, type, disabled, user) and the type's namespace, no config page; pageName/includeSettings ignored.", default: false]
                ],
                required: ["appId"]
            ]
        ],
    ] }
    return defs()
}

def _readOnlyToolNames_partCodeManagement() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Apps/drivers (read)
        "hub_list_apps", "hub_list_drivers", "hub_list_libraries", "hub_get_source",
        // Installed apps (read) -- instances list folded into hub_list_apps(scope='instances').
        "hub_get_app_config"
    ]
}

def _idempotentWriteToolNames_partCodeManagement() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Code (apps/drivers/libraries/bundles/backups)
        "hub_update_app", "hub_update_driver", "hub_update_library", "hub_delete_item"
    ]
}

def _openWorldToolNames_partCodeManagement() {
    // Tools in this library that reach BEYOND the hub to the open internet (MCP
    // openWorldHint) -- contributed to the app's getOpenWorldToolNames() aggregator.
    return [
        "hub_create_app", "hub_create_driver", "hub_create_library", "hub_update_app", "hub_update_driver", "hub_update_library"
    ]
}

def _toolDisplayMeta_partCodeManagement() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // Apps / drivers / libraries / backups / HPM
        hub_list_apps: [title: "List Apps", summary: "List installed app types or enumerate app instances."],
        hub_list_drivers: [title: "List Drivers", summary: "List all installed drivers."],
        hub_list_libraries: [title: "List Libraries", summary: "List installed Groovy libraries."],
        hub_get_source: [title: "Get Source Code", summary: "Read Groovy source for an app, driver, or library."],
        hub_create_app: [title: "Install App", summary: "Install a new app from source, a File Manager file, or a URL, or instantiate installed app code."],
        hub_create_driver: [title: "Install Driver", summary: "Install one or more drivers from source, File Manager files, or a URL."],
        hub_update_app: [title: "Update App Code", summary: "Modify an existing app's source code, or enable/configure its OAuth (client id/secret)."],
        hub_update_driver: [title: "Update Driver Code", summary: "Modify an existing driver's source code."],
        hub_create_library: [title: "Install Library", summary: "Install a new Groovy library."],
        hub_update_library: [title: "Update Library Code", summary: "Modify an existing library's source code."],
        hub_delete_item: [title: "Delete Code Item", summary: "Permanently delete an app, driver, or library (auto-backs up first)."],
        hub_get_app_config: [title: "Get App Configuration", summary: "Read an installed app's configuration page."]
    ]
}
