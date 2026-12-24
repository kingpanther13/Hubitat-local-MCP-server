library(name: "McpDashboardsLib", namespace: "mcp", author: "kingpanther13", description: "Dashboard tools (list, get, create/copy, update, delete) covering Easy Dashboards and legacy Hubitat® Dashboards for the MCP Rule Server.")

// Held across a dashboard update's read and its writes: a legacy update reads the layout and device
// list, edits them and saves them back, so two overlapping updates would each save over the other.
@groovy.transform.Field static final Object DASHBOARD_UPDATE_LOCK = new Object()

def toolListDashboards(args = null) {
    def cursor = args?.cursor
    Map out = _readDashboards().out
    if (cursor != null && out.dashboards instanceof List) {
        def paged = _paginateList(out.dashboards, cursor, 50, "hub_list_dashboards")
        out.total = out.dashboards.size()
        out.dashboards = paged.page
        out.count = paged.page.size()
        if (paged.nextCursor != null) out.nextCursor = paged.nextCursor
    }
    return _dashboardFailureNote(out)
}

def toolGetDashboard(args) {
    args = args ?: [:]
    String wantId = _requireDashboardId(args.dashboardId, "dashboardId", " to read")
    def read = _readDashboards()
    return _dashboardFailureNote(read.out.success == false ? read.out : _getDashboard(wantId, read))
}

// A failure's note ends with the guide pointer so the model reads the recovery reference; a note
// that already names it is left alone so the pointer never appears twice.
private Map _dashboardFailureNote(Map result) {
    if (result?.success != false) return result
    String guide = "See hub_get_tool_guide(section='dashboards')."
    String note = result.note?.toString()
    return result + [note: !note ? guide : (note.contains(guide) ? note : note + " " + guide)]
}

// One read of the hub's dashboard list: [out: <the public list result>, records: <one row per
// dashboard>]. records are the raw /dashboard/all rows, which carry the legacy accessToken and so never
// leave this library; on the child-app fallback they are the same id + name + type summaries as out.
// /dashboard/all returns [] unless given the page-global pinToken from /dashboard/select, and the hub
// honours that token only in the session (HUBSESSION cookie) that served the page.
private Map _readDashboards() {
    def page = _fetchDashboardPinToken()
    def q = page?.token ? [pinToken: page.token] : [:]
    def parsed = null
    boolean allErrored = false   // true iff /dashboard/all threw (hub error), not merely empty
    try {
        def raw = page?.session ? hubInternalGetInSession("/dashboard/all", q, page.session as String) : hubInternalGet("/dashboard/all", q)
        parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : []
    } catch (Exception e) {
        mcpLogError("dashboard", "list dashboards via /dashboard/all failed", e)
        allErrored = true
    }
    // Keep Easy (2.x) AND legacy Hubitat® (1.x) dashboards; an absent version is classified easy.
    def records = (parsed instanceof List) ? parsed.findAll { r ->
        def v = (r instanceof Map) ? r.version?.toString() : "x"
        v == null || v.startsWith("2") || v.startsWith("1")
    } : []
    if (records) {
        def dashboards = records.collect { _summarizeDashboard(it) }
        return [out: [dashboards: dashboards, count: dashboards.size(), source: "dashboard-all"], records: records]
    }
    def viaApps = null   // null = the child-app read FAILED; [] = it read and found none
    boolean incomplete = false   // the app tree had nodes of an unexpected shape, so some may be missing
    try {
        def tree = _dashboardAppTree()
        incomplete = tree.malformed
        viaApps = tree.rows.findAll { row ->
            row.id != null && (row.parentType == "Easy Dashboard Parent" ||
                (_isLegacyDashboardParentType(row.parentType) && row.type?.toString() == "Dashboard"))
        }.collect { row ->
            [id: row.id.toString(), name: row.name, type: row.parentType == "Easy Dashboard Parent" ? "easy" : "legacy"]
        }
    } catch (Exception e) {
        mcpLogError("dashboard", "enumerate dashboards via child apps failed", e)
    }
    String partialNote = incomplete ? " Part of the app inventory had an unexpected shape, so this list may be missing dashboards." : ""
    if (viaApps) {
        def note = (allErrored
            ? "/dashboard/all errored (logged); listed via the dashboard parents' child apps instead. Each entry carries id + name + type only; call hub_get_dashboard for the full config."
            : "Listed from the dashboard parents' child apps (/dashboard/all returned nothing${page?.session ? '' : ': the dashboard page token or its session could not be read'}). Each entry carries id + name + type only; call hub_get_dashboard for the full config.") + partialNote
        def out = [dashboards: viaApps, count: viaApps.size(), source: "child-apps", note: note]
        if (incomplete) out.partial = true
        return [out: out, records: viaApps]
    }
    if (viaApps == null) {
        // Neither source could be read: never claim a confident "zero dashboards".
        return [out: [success: false,
                error: allErrored
                    ? "Could not list dashboards: both /dashboard/all and the child-app fallback failed to read."
                    : "Could not confirm the dashboard list: /dashboard/all returned nothing and the child-app fallback read failed.",
                note: "Transient hub error (details logged). Retry; if it persists, check hub connectivity."], records: []]
    }
    def empty = [dashboards: [], count: 0,
            note: (allErrored
                ? "No dashboards found: /dashboard/all errored (logged) and the dashboard parents have no child apps. Retry; if it persists, check hub connectivity."
                : "No dashboards found: /dashboard/all returned empty and no dashboard-parent child apps were present.") + partialNote]
    if (incomplete) empty.partial = true
    return [out: empty, records: []]
}

// Scrape globalDashboardPinToken from the /dashboard/select page, with the session cookie that page
// opened ([token, session]). Null if unreadable (the list then degrades to child-app enumeration).
private Map _fetchDashboardPinToken() {
    try {
        // hubInternalGetRaw returns a struct [status, location, data, setCookie]; the body is .data.
        def pageResp = hubInternalGetRaw("/dashboard/select")
        def html = pageResp?.data?.toString()
        def matcher = html ? (html =~ /globalDashboardPinToken\s*=\s*['"]([^'"]+)['"]/) : null
        if (!matcher?.find()) {
            mcpLog("warn", "dashboard", "No dashboard pin token on /dashboard/select (HTTP ${pageResp?.status}); listing without it.")
            return null
        }
        if (!pageResp?.setCookie) mcpLog("warn", "dashboard", "/dashboard/select set no session cookie; its pin token cannot be used.")
        return [token: matcher.group(1), session: pageResp?.setCookie]
    } catch (Exception e) {
        mcpLogError("dashboard", "fetch dashboard pinToken failed", e)
        return null
    }
}

// One /hub2/appsList read flattened to [id, type, parentType, name, installed, hidden, hasData] rows,
// so every parent/child lookup filters a single read. malformed is set when a node is not the
// expected shape, since a skipped node may be a dashboard. Throws when unreadable.
private Map _dashboardAppTree() {
    def raw = hubInternalGet("/hub2/appsList")
    def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
    if (!(parsed instanceof Map) || !(parsed.apps instanceof List)) throw new IllegalStateException("the app inventory is unavailable")
    def rows = []
    boolean malformed = false
    def walk
    walk = { node, String parentType ->
        if (!(node instanceof Map) || (node.data != null && !(node.data instanceof Map)) ||
                (node.children != null && !(node.children instanceof List))) {
            malformed = true
            return
        }
        def d = node.data ?: [:]
        def type = d.type != null ? d.type : node.type
        rows << [id: (d.id != null ? d.id : node.id), type: type, parentType: parentType, name: d.name,
                 installed: d.installed, hidden: d.hidden, hasData: node.data != null]
        (node.children ?: []).each { walk(it, type?.toString()) }
    }
    parsed.apps.each { walk(it, null) }
    return [rows: rows, malformed: malformed]
}

// The legacy parent's app-type name carries the (R) glyph between the words ("Hubitat® Dashboard"),
// so match the stable ASCII prefix/suffix -- an encoding difference anywhere in the chain would
// otherwise hide every legacy dashboard.
private boolean _isLegacyDashboardParentType(String t) {
    return t && t.startsWith("Hubitat") && t.endsWith("Dashboard")
}

// Dashboard ids are app ids: digits within the Integer range. Anything else could be spliced into
// a path, or overflow a later toInteger().
private String _requireDashboardId(rawId, String param, String verbNote) {
    def s = rawId?.toString()?.trim()
    if (!s) {
        throw new IllegalArgumentException("${param} is required (the dashboard id${verbNote}). Call hub_list_dashboards to find it.")
    }
    if (!(s ==~ /\d+/) || !s.isInteger()) {
        String problem = (s ==~ /\d+/) ? "is too large for a dashboard id" : "must be a numeric dashboard id"
        throw new IllegalArgumentException("${param} ${problem}; got '${rawId}'. Call hub_list_dashboards to find it.")
    }
    return s
}

private Map _dashboardRecord(String id, Map read) {
    return (read.records ?: []).find { r -> (r.installedAppId ?: r.id)?.toString() == id }
}

// The failure for an id that is not in an already-read dashboard list.
private Map _dashboardNotFound(String id, Map read) {
    def available = (read.out.dashboards ?: []).collect { it.id }.findAll { it != null }
    if (read.out.partial) {
        return [success: false, error: "Dashboard '${id}' was not among the dashboards read, but the dashboard list was incomplete, so it may still exist.",
                availableIds: available, partial: true,
                note: "Part of the hub's app inventory had an unexpected shape. Retry, or check the hub's Dashboards page."]
    }
    return [success: false, error: "No dashboard found with id '${id}'.",
            availableIds: available,
            note: available.isEmpty()
                ? "The list returned no dashboards; check the hub's Dashboards page."
                : "Call hub_list_dashboards to see valid ids."]
}

// The full read of one dashboard from an already-read list (no single-dashboard endpoint exists).
private Map _getDashboard(String id, Map read) {
    def rec = _dashboardRecord(id, read)
    if (rec == null) return _dashboardNotFound(id, read)
    boolean fromAll = read.out.source == "dashboard-all"
    Map summary = fromAll ? _summarizeDashboard(rec) : rec
    if (summary.type == "legacy") return _getLegacyDashboard(id, summary, fromAll ? rec : null)
    // A /dashboard/all row already carries the full Easy config; a child-app row has only id + name.
    if (summary.containsKey("showClockTile")) return summary
    def full = _dashboardConfigFromApp(id)
    if (full != null) {
        if (!full.name) full.name = summary.name
        // The app-config page carries no theme, so a read-then-update would reset it to the default.
        full.note = "Read from the dashboard's app config because the dashboard list was unreadable; it carries no theme. Pass the dashboard's theme in options when updating, or it reverts to 'legacy'."
        return full
    }
    // The enrichment read FAILED: flag it, so "config unreadable" isn't mistaken for an all-default config.
    return summary + [partial: true, note: "Only id + name could be read (the dashboard's config page was unreadable); tile/device/pin fields are unavailable, not defaulted. Retry hub_get_dashboard."]
}

// ---- legacy Hubitat® Dashboard helpers ----
// A legacy dashboard is a classic child app of the "Hubitat® Dashboard" parent. Its design lives in
// the app's own state.layout, served by /apps/api/<id>/dashboard/<id>/layout -- authenticated with
// the app's OAuth access_token PLUS a per-page-load requestToken minted by rendering the dashboard
// page. GET returns the layout JSON (tiles + grid + colors); POST replaces it and echoes it back.

// Read /installedapp/statusJson/<id>. TRI-STATE: null when the read FAILED (the dashboard's kind is
// then unknown, and an Easy write at a legacy id would misfire); else [present, legacy, easy] plus,
// for a legacy dashboard, label and, when readable, accessToken / deviceIds / localAccess. A removed
// or never-existing id reads as {} (the hub's 404), so present:false is a definitive "gone".
// A present app that is neither kind may still be an Easy Dashboard under another app name, so
// _notADashboard settles it from the dashboard list.
private Map _dashboardStatus(String id) {
    Map parsed
    try {
        parsed = _rmFetchStatusJson(id as Integer)
    } catch (Exception e) {
        mcpLogError("dashboard", "dashboard status read failed for ${id}", e)
        return null
    }
    def ia = parsed.installedApp
    boolean present = ia instanceof Map && !ia.isEmpty()
    boolean systemApp = present && ia.systemAppType == true
    if (!systemApp || ia.name?.toString() != "Dashboard") {
        return [present: present, legacy: false, easy: systemApp && ia.name?.toString() == "Easy Dashboard"]
    }
    def out = [present: true, legacy: true, easy: false, label: ia.label]
    def token = (parsed.appState ?: []).find { it?.name?.toString() == "accessToken" }
    if (token?.value != null) out.accessToken = token.value.toString()
    // The hub lists devicesPicked only once devices have been picked, so a settings list without it
    // means none. A missing settings list, or an entry without a device list, leaves deviceIds unset.
    def appSettings = parsed.appSettings instanceof List ? parsed.appSettings : null
    def devices = appSettings?.find { it?.name?.toString() == "devicesPicked" }
    if (appSettings != null && devices == null) {
        out.deviceIds = []
    } else if (devices instanceof Map && (devices.deviceIdsForDeviceList instanceof Collection || devices.deviceIdsForDeviceList instanceof String)) {
        out.deviceIds = _normalizeDeviceIdList(devices.deviceIdsForDeviceList)
    }
    def la = (appSettings ?: []).find { it?.name?.toString() == "localAccess" }
    if (la != null) out.localAccess = la.value?.toString() != "false"
    return out
}

// The layout endpoint can be blocked by a disabled 'Allow LAN access'; say so as precisely as known.
private String _lanAccessHint(Map status) {
    if (status?.localAccess == true) return ""
    if (status?.localAccess == false) return " Note: this dashboard has 'Allow LAN access' disabled, which can block its layout endpoint."
    return " If this dashboard has 'Allow LAN access' disabled, that can block its layout endpoint."
}

// Null when a present app is a dashboard; else the failure to return before any write. A
// non-dashboard id gets hub_get_dashboard's not-found answer, read from the same dashboard list.
private Map _notADashboard(String id, Map status, String verb) {
    if (status.legacy == true || status.easy == true) return null
    def read = _readDashboards()
    if (read.out.success == false) {
        return [success: false, id: id,
                error: "Could not confirm that app ${id} is a dashboard (the dashboard list was unreadable), so no ${verb} was attempted.",
                note: read.out.note ?: "Transient hub error (details logged); retry."]
    }
    if (_dashboardRecord(id, read) != null) return null
    return _dashboardNotFound(id, read) + [id: id]
}

// Render the dashboard page to mint the requestToken the layout endpoint demands. Every page load
// mints a fresh one and stale ones are rejected, so each read/write mints its own.
private String _legacyMintRequestToken(String id, String accessToken) {
    def html = hubInternalGet("/apps/api/${id}/dashboard/${id}", [access_token: accessToken])
    if (!html) return null
    def m = (html =~ /javascriptRequestToken\s*=\s*["']([^"']+)["']/)
    return m.find() ? m.group(1) : null
}

// Read the current layout JSON. Null when the token/page/layout read came up empty; a transport
// error throws instead, so its message can be logged with the context of the failed operation.
private Map _legacyLayoutFetch(String id, String accessToken) {
    def rt = _legacyMintRequestToken(id, accessToken)
    if (!rt) return null
    def raw = hubInternalGet("/apps/api/${id}/dashboard/${id}/layout", [access_token: accessToken, requestToken: rt])
    def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
    return (parsed instanceof Map) ? parsed : null
}

// Save a layout wholesale: [sent: false] when no requestToken could be minted (nothing was posted),
// else [sent: true, saved: <echo>]. The endpoint echoes the saved layout back (with `name` re-stamped
// from the app label); only an echo carrying a tiles List confirms the save, so saved is otherwise null.
// A mint that fails or throws posts nothing; a transport error on the post itself throws.
private Map _legacyLayoutPost(String id, String accessToken, Map layout) {
    String rt = null
    try { rt = _legacyMintRequestToken(id, accessToken) } catch (Exception e) {
        mcpLogError("dashboard", "dashboard requestToken mint failed for ${id}", e)
    }
    if (!rt) return [sent: false]
    def resp = hubInternalPostJson("/apps/api/${id}/dashboard/${id}/layout",
        groovy.json.JsonOutput.toJson(layout), 420, false, [access_token: accessToken, requestToken: rt])
    return [sent: true, saved: (resp instanceof Map && resp.tiles instanceof List) ? resp : null]
}

// Full legacy read: id, name, authorized deviceIds, and the layout. The /dashboard/all row carries
// the access token and devices, so the status page is read only when one of them is missing.
private Map _getLegacyDashboard(String id, Map summary, Map rec) {
    def out = [id: id, name: summary.name, type: "legacy"]
    if (summary.deviceIds != null) out.deviceIds = summary.deviceIds
    String token = _dashboardRealValue(rec?.accessToken) ? rec.accessToken.toString() : null
    Map status = null
    if (!token || out.deviceIds == null) {
        status = _dashboardStatus(id)
        if (status?.legacy != true) {
            return out + [partial: true, note: "Listed as a legacy dashboard but its status page was unreadable; layout unavailable (not empty). Retry hub_get_dashboard."]
        }
        if (status.label) out.name = status.label
        if (out.deviceIds == null && status.deviceIds != null) out.deviceIds = status.deviceIds
        if (!token) token = status.accessToken
    }
    if (!token) {
        return out + [partial: true, note: "The dashboard's access token could not be read, so its layout endpoint is unreachable. Open the dashboard app page once and retry."]
    }
    def layout = null
    try { layout = _legacyLayoutFetch(id, token) } catch (Exception e) {
        mcpLogError("dashboard", "legacy layout read failed for ${id}", e)
    }
    if (layout instanceof Map) {
        if (out.deviceIds == null) {
            return out + [layout: layout, partial: true,
                          note: "The dashboard's authorized device list could not be read (unavailable, not empty). Retry hub_get_dashboard."]
        }
        return out + [layout: layout]
    }
    return out + [partial: true, note: "The dashboard's layout endpoint was unreadable (details logged); tiles/grid are unavailable, not empty. Retry hub_get_dashboard." + _lanAccessHint(status)]
}

// Read one Easy dashboard's full config from /installedapp/configure/json/<id> (no token): tile
// toggles and localOnly (as "true"/"false"), navigationSelection, dashboardPin/hsmPin, devicesPicked
// ({id:name}). No theme.
private Map _dashboardConfigFromApp(String id) {
    try {
        def raw = hubInternalGet("/installedapp/configure/json/${id}")
        if (!raw) return null
        def parsed = new groovy.json.JsonSlurper().parseText(raw)
        def s = parsed?.settings
        if (!(s instanceof Map)) return null
        def out = [id: id, name: parsed?.app?.label, type: "easy"]
        _dashboardTileKeys().each { k ->
            if (s.containsKey(k)) out.put(k, s.get(k)?.toString() == "true")
        }
        if (s.containsKey("navigationSelection")) out.navigationSelection = _dashboardNavSelectionCsv(s.navigationSelection)
        if (s.containsKey("localOnly")) out.localOnly = s.localOnly?.toString() == "true"
        // No devicesPicked, or null once its last device is deleted, means no devices; any other non-map is unreadable.
        if (s.devicesPicked == null) out.deviceIds = []
        else if (s.devicesPicked instanceof Map) out.deviceIds = s.devicesPicked.keySet().collect { it.toString() }
        // app-config returns "" for an unset PIN ("null" and "None" are treated as unset too).
        if (_dashboardRealValue(s.dashboardPin)) out.dashboardPin = s.dashboardPin
        if (_dashboardRealValue(s.hsmPin)) out.hsmPin = s.hsmPin
        return out
    } catch (Exception e) {
        mcpLogError("dashboard", "read dashboard config from app failed", e)
        return null
    }
}

def toolCreateDashboard(args) {
    _requireDashboardPins(args?.options)
    return _dashboardFailureNote(_createDashboard(args ?: [:]))
}

private Map _createDashboard(Map args) {
    if (args.sourceId != null) return _copyDashboard(args)
    // Create requires name; Easy additionally needs >=1 deviceId. Legacy starts as an empty grid;
    // deviceIds is its authorized-device list.
    if (!args.name?.toString()?.trim()) {
        throw new IllegalArgumentException("name is required (the dashboard's display name), unless sourceId copies an existing dashboard.")
    }
    if (_dashboardTypeArg(args.type) == "legacy") {
        return _createLegacyDashboard(args)
    }
    def deviceCsv = _dashboardDeviceCsv(args.deviceIds, true)
    def q = _buildDashboardConfigQuery(args, deviceCsv)
    _requireDashboardDevicesSelected(deviceCsv.split(",") as List, "this dashboard write", "add")
    _requireUnprotectedEasyDashboardParent()
    Map created
    try {
        // CREATE-ONLY: the hub's editor sends version=2.0 on create (and drops it on update).
        created = _dashboardWriteResult(hubInternalGet("/dashboard/create", q + [version: "2.0"]), "create", null)
    } catch (Exception e) {
        mcpLogError("dashboard", "create dashboard failed", e)
        return [success: false, outcomeUnknown: true, error: "Failed to confirm dashboard creation: ${e.message}",
                note: "A dashboard may have been created. Inspect hub_list_dashboards before retrying; retrying blindly may create a duplicate."]
    }
    return created.success == true ? _applyEasyCreateIgnoredSettings(created, q) : created
}

// The hub's create stores showEdit and showNavigation as true and drops navigationSelection, whatever it is
// sent, so a create that turns either switch off or sets the third re-sends the same config as an update. The dashboard exists either
// way, so a failed follow-up stays a success with a warning naming the settings.
private Map _applyEasyCreateIgnoredSettings(Map created, Map q) {
    def off = ["showEdit", "showNavigation"].findAll { q.get(it) == "false" }
    def ignored = off + (q.navigationSelection ? ["navigationSelection"] : [])
    if (!ignored) return created
    String failure = null
    if (created.id == null) {
        failure = "the create answer carried no dashboard id"
    } else {
        try {
            def upd = _dashboardWriteResult(hubInternalGet("/dashboard/update", q + [id: created.id.toString()]), "update", created.id.toString())
            if (upd.success != true) failure = upd.error ?: "the hub reported failure"
        } catch (Exception e) {
            mcpLogError("dashboard", "follow-up update after dashboard create failed", e)
            failure = e.message
        }
    }
    if (failure == null) return _warnDroppedNavigation(created + (off ? [offAfterCreate: off] : [:]), q.navigationSelection)
    def warnings = (created.warnings ?: []) + ["The dashboard was created, but ${ignored.join(' and ')} may not have taken effect: the hub's create ignores that, and the follow-up update that sets it failed (${failure}). Set it with hub_update_dashboard."]
    return created + [warnings: warnings]
}

// The hub answers with success for an id that is not a dashboard, and can store it, so the ids sent are compared
// with the dashboards that exist. 0 is the Home button. A list without the dashboard just written proves nothing.
private Map _warnDroppedNavigation(Map result, String sent) {
    if (!sent || result.success != true) return result
    def out = _readDashboards().out
    if (out.success == false || out.partial) return result
    def known = ["0"] + (out.dashboards ?: []).collect { it.id?.toString() }
    def dropped = (sent.split(",") as List).findAll { !(it in known) }
    if (!dropped || !(result.id?.toString() in known)) return result
    return result + [warnings: (result.warnings ?: []) + ["navigationSelection ${dropped.join(', ')} is not shown, because the hub has no such dashboard: use ids from hub_list_dashboards."]]
}

private void _requireUnprotectedEasyDashboardParent() {
    def protectedIds = _protectedAppIds()
    if (protectedIds.isEmpty()) return
    Map tree
    try {
        tree = _dashboardAppTree()
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot verify Easy Dashboard parent protection: ${e.message}. No create request was sent.")
    }
    if (tree.malformed) {
        throw new IllegalArgumentException("Cannot verify Easy Dashboard parent protection: the app inventory is malformed. No create request was sent.")
    }
    tree.rows.each { row ->
        def id = _protectedAppId(row.id)
        boolean easyParent = row.type == "Easy Dashboard Parent"
        // Only protected IDs need a known type; unrelated apps cannot be a protected parent.
        if (((row.hasData || row.id != null) && !id) || (protectedIds.contains(id) && !(row.type instanceof String && row.type.trim())) ||
                (easyParent && !id)) {
            throw new IllegalArgumentException("Cannot verify Easy Dashboard parent protection: an app ID or type is missing. No create request was sent.")
        }
        if (easyParent) _requireUnprotectedAppMutation(id, "create a dashboard under", protectedIds)
    }
}

// type arg: easy (default) | legacy. Rejects anything else so a typo can't silently create the wrong kind.
private String _dashboardTypeArg(raw) {
    def t = raw?.toString()?.trim()?.toLowerCase()
    if (!t) return "easy"
    if (!(t in ["easy", "legacy"])) {
        throw new IllegalArgumentException("type must be 'easy' or 'legacy' (got '${raw}').")
    }
    return t
}

// Find the legacy "Hubitat® Dashboard" parent's installed-app id. When the built-in parent isn't
// installed, bootstrap it through the hub's Add Built-In App link (GET /installedapp/sysApp/<type
// name>). The parent is a self-installing singleton (installOnOpen), so the GET can never duplicate it.
private Integer _legacyDashboardParentId() {
    def node = _findLegacyDashboardParent()
    if (node == null) {
        // Literal name, no pre-encoding -- the HTTP layer encodes the path; pre-encoding gets
        // double-encoded and the hub then matches no app.
        def created = null
        try {
            created = hubInternalGetRaw("/installedapp/sysApp/Hubitat® Dashboard")
        } catch (Exception e) {
            mcpLogError("dashboard", "legacy dashboard parent bootstrap (Add Built-In App) failed", e)
        }
        node = _findLegacyDashboardParent()
        if (node == null && created?.location) {
            // /hub2/appsList can lag right after creation -- fall back to the id in the redirect.
            def lm = (created.location.toString() =~ /\/installedapp\/configure\/(\d+)/)
            if (lm.find()) node = [id: lm.group(1), installed: true]
        }
        if (node != null) {
            if (node.installed != true) {
                // installOnOpen normally self-installs the singleton; commit it when it surfaces
                // install-pending.
                try { _commitUserAppInstall(node.id.toString().toInteger(), null) } catch (Exception e) {
                    mcpLog("warn", "dashboard", "legacy dashboard parent install commit unverified: ${e.message}")
                }
            }
            mcpLog("info", "dashboard", "legacy Hubitat® Dashboard parent bootstrapped via Add Built-In App (id ${node.id})")
        }
    }
    if (node?.id == null) return null
    try { return node.id.toString().toInteger() } catch (NumberFormatException ignored) { return null }
}

private Map _findLegacyDashboardParent() {
    try {
        def row = _dashboardAppTree().rows.find { r ->
            _isLegacyDashboardParentType(r.type?.toString()) && r.id != null && r.hidden != true
        }
        return row ? [id: row.id, installed: row.installed] : null
    } catch (Exception e) {
        mcpLogError("dashboard", "legacy dashboard parent lookup failed", e)
        return null
    }
}

// Classic-page form POST against a legacy dashboard child. Its mainPage is submitOnChange with no
// commit button, so a bare /installedapp/update/json POST commits each field directly.
private void _legacyDashboardFormPost(String appId, Map fields) {
    def body = [formAction: "update", id: appId, version: "1", appTypeId: "", appTypeName: "",
                currentPage: "mainPage", pageBreadcrumbs: "[]", referrer: "", url: "", _cancellable: "false"]
    body.putAll(fields)
    def resp = hubInternalPostForm("/installedapp/update/json", body)
    if (resp?.status != null && resp.status >= 400) {
        throw new IllegalStateException("classic form POST failed for app ${appId}: status=${resp.status}")
    }
}

private void _legacyDashboardSetLabel(String appId, String name) {
    _legacyDashboardFormPost(appId, [label: name, ("label.type"): "text", ("label.multiple"): "false"])
}

// A capability multi-select needs the type + multiple=true sidecars in the same POST, or the
// setting's multi flag flips and the app page breaks.
private void _legacyDashboardSetDevices(String appId, String deviceCsv) {
    _legacyDashboardFormPost(appId, [("settings[devicesPicked]"): deviceCsv,
                                     ("devicesPicked.type"): "capability.*", ("devicesPicked.multiple"): "true"])
}

// Create a legacy dashboard: createchild under the legacy parent (the shell self-installs and mints
// its OAuth access token), then set the label and (optionally) the authorized devices.
private Map _createLegacyDashboard(Map args) {
    def name = args.name.toString().trim()
    if (args.options != null) {
        throw new IllegalArgumentException("options applies only to Easy Dashboards. A legacy dashboard's look lives in its layout -- create it first, then pass setOptions/addTiles to hub_update_dashboard.")
    }
    def deviceCsv = _dashboardDeviceCsv(args.deviceIds, false)
    if (deviceCsv) _requireDashboardDevicesSelected(deviceCsv.split(",") as List, "this dashboard write", "add")
    def parentId = _legacyDashboardParentId()
    if (parentId == null) {
        return [success: false,
                error: "The legacy Hubitat® Dashboard parent app was not found and could not be auto-installed via Add Built-In App (details logged), so no legacy dashboard can be created.",
                note: "Install the built-in 'Hubitat® Dashboard' app via Apps > Add built-in app and retry, or create an Easy Dashboard instead (omit type)."]
    }
    _requireUnprotectedAppMutation(parentId, "create a dashboard under")
    def resp
    try {
        resp = hubInternalGetRaw("/installedapp/createchild/hubitat/Dashboard/parent/${parentId}")
    } catch (Exception e) {
        mcpLogError("dashboard", "legacy dashboard createchild outcome unknown under parent ${parentId}", e)
        return [success: false, outcomeUnknown: true, parentAppId: parentId,
                error: "The legacy dashboard create request did not return successfully: ${e.message}",
                note: "A dashboard may have been created under parent app ${parentId}. Inspect hub_list_dashboards and hub_list_apps for an unnamed Dashboard before retrying; retrying blindly may create a duplicate."]
    }
    def loc = resp?.location?.toString()
    // != null, not truthiness: Groovy coerces a Matcher to boolean via find(), which would consume
    // the match before the explicit find() below.
    def m = loc ? (loc =~ /\/installedapp\/configure\/(\d+)/) : null
    def newId = (m != null && m.find()) ? m.group(1) : null
    if (!newId) {
        return [success: false,
                error: "createchild did not return a new app id (status=${resp?.status}).",
                note: "Nothing may have been created; check hub_list_dashboards for an unnamed 'Dashboard' entry."]
    }
    def warnings = []
    boolean labelApplied = false
    try {
        _legacyDashboardSetLabel(newId, name)
        labelApplied = true
    } catch (Exception e) {
        warnings << "label write failed (${e.message}) -- the dashboard keeps the default 'Dashboard' label; rename via hub_update_dashboard(name=...)."
    }
    if (deviceCsv) {
        try { _legacyDashboardSetDevices(newId, deviceCsv) } catch (Exception e) {
            warnings << "device authorization failed (${e.message}) -- re-apply via hub_update_dashboard(deviceIds=[...])."
        }
    }
    def out = [success: true, id: newId, type: "legacy",
               note: "Legacy dashboard created with an empty layout. Add tiles with hub_update_dashboard (addTiles / setOptions)."]
    // Echo name only when the label write took -- on failure the hub label is the default
    // 'Dashboard', and a result claiming the requested name would contradict its own warning.
    if (labelApplied) out.name = name
    if (warnings) out.warnings = warnings
    return out
}

// Copy by value (the hub's /dashboard/cloneAsEasy is session-bound and fails from the server): read
// the source, then create a new dashboard from it. The source is never touched. Only name may be
// given with sourceId; everything else comes from the source, and the copy is edited afterwards.
private Map _copyDashboard(Map args) {
    String sourceId = _requireDashboardId(args.sourceId, "sourceId", " to copy")
    def extra = ["type", "deviceIds", "options"].findAll { args.get(it) != null }
    if (extra) {
        throw new IllegalArgumentException("${extra.join(', ')} cannot be combined with sourceId: a copy keeps the source's kind, devices and settings. Copy it, then change the copy with hub_update_dashboard.")
    }
    def read = _readDashboards()
    def src = read.out.success == false ? read.out : _getDashboard(sourceId, read)
    if (src.success == false) {
        return [success: false, sourceId: sourceId,
                error: "Could not read the source dashboard to copy it" + (src.error ? ": ${src.error}" : "."),
                note: "Verify the id with hub_list_dashboards."]
    }
    String name = args.name?.toString()?.trim() ?: "${src.name ?: 'Dashboard'} (copy)".toString()
    if (src.type == "legacy") return _copyLegacyDashboard(sourceId, src, name)
    // A real Easy Dashboard always has >=1 device, so an empty list means the source read came up short.
    if (!src.deviceIds) {
        return [success: false, sourceId: sourceId,
                error: "Could read the source dashboard's id/name but not its device list, so it can't be copied.",
                note: "Retry; if it persists, read it with hub_get_dashboard and recreate it with hub_create_dashboard."]
    }
    _requireDashboardDevicesSelected(src.deviceIds, "a copy of dashboard ${sourceId}", "authorize")
    def opts = [:]
    _dashboardOptionKeys().each { k ->
        if (src.containsKey(k)) opts.put(k, src.get(k))
    }
    def created = _createDashboard([name: name, deviceIds: src.deviceIds, options: opts])
    if (created.success == true) {
        def ok = [success: true, id: created.id, sourceId: sourceId, type: "easy", name: name,
                  message: "Copied dashboard ${sourceId} into a new dashboard${created.id ? ' (' + created.id + ')' : ''}."]
        if (created.offAfterCreate) ok.offAfterCreate = created.offAfterCreate
        def warnings = (created.warnings ?: []) as List
        // The app-config fallback read carries no theme, so the copy fell back to the default.
        if (!src.containsKey("theme")) {
            warnings << "The source dashboard's theme could not be read, so the copy uses the default 'legacy' theme. Set it with hub_update_dashboard."
        }
        if (warnings) ok.warnings = warnings
        return ok
    }
    def out = [success: false, sourceId: sourceId, error: created.error ?: "creating the copy failed",
               note: created.note ?: "The copy may not have been created; verify with hub_list_dashboards."]
    if (created.outcomeUnknown) out.outcomeUnknown = true
    return out
}

// Legacy copy: create a fresh legacy dashboard with the same authorized devices, then save the
// source's layout into it wholesale.
private Map _copyLegacyDashboard(String sourceId, Map src, String name) {
    if (!(src.layout instanceof Map)) {
        return [success: false, sourceId: sourceId,
                error: "Could read the legacy dashboard but not its layout, so it can't be copied.",
                note: "Retry; if it persists, inspect it with hub_get_dashboard(dashboardId=${sourceId})."]
    }
    // An absent deviceIds means the device list was unreadable; an empty list is a real, valid answer.
    if (src.deviceIds == null) {
        return [success: false, sourceId: sourceId,
                error: "Could read the legacy dashboard's layout but not its authorized device list, so a copy would show no device data. Nothing was created.",
                note: "Retry; if it persists, open the dashboard's app page once, or read it with hub_get_dashboard(dashboardId=${sourceId}) and recreate it with hub_create_dashboard(type='legacy', deviceIds=[...]) plus hub_update_dashboard(layout=...)."]
    }
    _requireDashboardDevicesSelected(src.deviceIds, "a copy of dashboard ${sourceId}", "authorize")
    def created = _createLegacyDashboard([name: name, deviceIds: src.deviceIds])
    if (created.success != true) {
        return created + [sourceId: sourceId]
    }
    def newId = created.id.toString()
    def status = _dashboardStatus(newId)
    String saveError
    List notStored = []
    if (status?.legacy == true && status.accessToken) {
        try {
            def post = _legacyLayoutPost(newId, status.accessToken, new LinkedHashMap(src.layout as Map))
            if (!post.sent) saveError = "Could not mint a dashboard requestToken (the dashboard page render failed), so the layout was not saved."
            else if (post.saved == null) saveError = "the layout endpoint did not echo a saved layout (outcome unconfirmed)"
            else notStored = _layoutFieldsNotStored(src.layout as Map, post.saved as Map)
        } catch (Exception e) {
            mcpLogError("dashboard", "legacy copy layout save failed", e)
            saveError = e.message ?: e.toString()
        }
    } else {
        saveError = "the new dashboard's access token was unreadable"
    }
    if (saveError) {
        return [success: false, id: newId, sourceId: sourceId, type: "legacy",
                error: "Copy ${newId} was created but its layout could not be written: ${saveError}",
                note: "Re-apply with hub_update_dashboard(dashboardId=${newId}, layout=<the layout from hub_get_dashboard(dashboardId=${sourceId})>). It names any field the copy cannot take, such as the PINs; leave out a key it refuses as unknown."]
    }
    def out = [success: true, id: newId, sourceId: sourceId, type: "legacy",
               message: "Copied legacy dashboard ${sourceId} with its devices and layout into a new dashboard (${newId})."]
    if (created.name) out.name = created.name
    // A copy that landed with caveats (e.g. device authorization didn't take) must say so.
    def warnings = (created.warnings ?: []) as List
    if (notStored) warnings << "The copy did not take ${notStored.join(', ')} from the source. ${_notStoredHelp()}".toString()
    if (warnings) out.warnings = warnings
    return out
}

def toolUpdateDashboard(args) {
    return _dashboardFailureNote(_updateDashboard(args ?: [:]))
}

private Map _updateDashboard(Map args) {
    def updateId = _requireDashboardId(args.dashboardId, "dashboardId", " to update")
    _requireUnprotectedAppMutation(updateId, "edit dashboard")
    synchronized (DASHBOARD_UPDATE_LOCK) {
        return _updateDashboardLocked(updateId, args)
    }
}

private Map _updateDashboardLocked(String updateId, Map args) {
    def status = _dashboardStatus(updateId)
    if (status == null) {
        // Unknown target type: the Easy path's wholesale /dashboard/update MUST NOT be blind-fired
        // at a possibly-legacy id, so fail safe instead of guessing.
        return [success: false, id: updateId,
                error: "Could not determine the dashboard's type (the status read failed), so no update was attempted.",
                note: "Transient hub error (details logged); retry."]
    }
    if (status.present != true) {
        // A removed id reads as {}: don't route a write at it as if it were Easy.
        return [success: false, id: updateId,
                error: "No dashboard found with id '${updateId}', so no update was attempted.",
                note: "Call hub_list_dashboards to see valid ids."]
    }
    def notDashboard = _notADashboard(updateId, status, "update")
    if (notDashboard != null) return notDashboard
    if (status.legacy == true) {
        return _updateLegacyDashboard(updateId, status, args)
    }
    def legacyOnlyArgs = ["layout", "setOptions", "addTiles", "updateTiles", "removeTileIds"].findAll { args.get(it) != null }
    if (legacyOnlyArgs) {
        throw new IllegalArgumentException("${legacyOnlyArgs.join(', ')} appl${legacyOnlyArgs.size() == 1 ? 'ies' : 'y'} only to legacy Hubitat® Dashboards; dashboard ${updateId} is an Easy Dashboard. Easy updates replace the config wholesale: pass name, deviceIds, and options (read it with hub_get_dashboard first).")
    }
    if (!args.name?.toString()?.trim()) {
        throw new IllegalArgumentException("name is required. Update REPLACES the dashboard's config wholesale (there is no server-side read-merge), so pass the full desired config every time.")
    }
    if (args.options instanceof Map && args.options.showTutorial != null) {
        throw new IllegalArgumentException("options.showTutorial applies only when a dashboard is created: the hub ignores it on an update. Leave it out. Nothing was changed.")
    }
    _requireDashboardPins(args.options)
    // Update is wholesale and requires the full device set, so an omitted list never blanks the devices.
    def deviceCsv = _dashboardDeviceCsv(args.deviceIds, true)
    // A wholesale replace would CLEAR an omitted dashboardPin/hsmPin and turn localOnly off, so re-send
    // the stored values. A read returns PINs masked while Hide passwords and credentials is on;
    // passing that back keeps the stored PIN. A null counts as omitted.
    String pinMarker = _appConfigRedactedMarker()
    args = [:] + args
    def opts = _dashboardOptionsArg(args.options).findAll { k, v -> !(k in ["dashboardPin", "hsmPin", "localOnly"] && (v == null || v.toString() == pinMarker)) }
    def kept = ["dashboardPin", "hsmPin", "localOnly"].findAll { k -> !opts.containsKey(k) }
    boolean selectionGate = _mcpAuthorizedIds(getChildDevices() ?: []) != null
    def cur = (kept || selectionGate) ? _dashboardConfigFromApp(updateId) : null
    if (cur != null) kept.each { k -> if (cur.containsKey(k)) opts.put(k, cur.get(k)) }
    args.options = opts
    def q = _buildDashboardConfigQuery(args, deviceCsv)
    if (selectionGate) {
        if (cur?.deviceIds == null) {
            return [success: false, id: updateId,
                    error: "Could not read the dashboard's current device list to check it against the MCP device selection, so no update was attempted.",
                    note: "Transient hub error (details logged); retry."]
        }
        _requireDashboardDevicesSelected(_dashboardChangedDeviceIds(cur.deviceIds, deviceCsv.split(",") as List),
            "this dashboard write", "add or remove", true)
    }
    q.id = updateId
    try {
        def result = _dashboardWriteResult(hubInternalGet("/dashboard/update", q), "update", updateId)
        if (cur == null && kept && result.success == true) {
            def pins = kept.findAll { it != "localOnly" }
            def lost = []
            if (pins) {
                result.pinPreserveFailed = true
                lost << "any ${pins.join(' or ')} it had is cleared"
            }
            if (kept.contains("localOnly")) {
                result.localOnlyPreserveFailed = true
                lost << "'Local access only' is off"
            }
            result.note = "Update applied, but the current config couldn't be read to keep the omitted settings: ${lost.join(', and ')}. Re-set them with another update if needed."
        }
        return _warnDroppedNavigation(result, q.navigationSelection)
    } catch (Exception e) {
        mcpLogError("dashboard", "update dashboard failed", e)
        return [success: false, error: "Failed to update dashboard: ${e.message}", note: "The dashboard may be unchanged; verify with hub_get_dashboard."]
    }
}

// Legacy update surface: name (app label), deviceIds (authorized-device list, wholesale), and the
// layout -- either `layout` (wholesale replace) or the granular ops (removeTileIds -> updateTiles ->
// addTiles -> setOptions, applied in that order in ONE save). At least one of those args is required.
private Map _updateLegacyDashboard(String id, Map status, Map args) {
    def granular = ["setOptions", "addTiles", "updateTiles", "removeTileIds"].findAll { args.get(it) != null }
    def hasWholesale = args.layout != null
    def hasName = args.name?.toString()?.trim()
    def hasDevices = args.deviceIds != null
    if (hasWholesale && granular) {
        throw new IllegalArgumentException("Pass either layout (wholesale replace) or the granular ops (${granular.join(', ')}), not both.")
    }
    if (!hasWholesale && !granular && !hasName && !hasDevices) {
        throw new IllegalArgumentException("Dashboard ${id} is a legacy Hubitat® Dashboard: pass name (label), deviceIds (authorized devices), layout (wholesale), or any of setOptions / addTiles / updateTiles / removeTileIds. The Easy-Dashboard options arg does not apply. See hub_get_tool_guide(section='dashboards').")
    }
    if (args.options != null) {
        throw new IllegalArgumentException("options applies only to Easy Dashboards. For a legacy dashboard, grid/color/font settings are layout fields -- pass them via setOptions (e.g. setOptions: [bgColor: '#000000', cols: 6]).")
    }
    if (hasWholesale && !(args.layout instanceof Map)) {
        throw new IllegalArgumentException("layout must be an object -- the full layout JSON, as returned by hub_get_dashboard.")
    }
    def deviceCsv = hasDevices ? _dashboardDeviceCsv(args.deviceIds, false) : null
    List newDeviceIds = hasDevices ? (deviceCsv ? (deviceCsv.split(",") as List) : []) : null
    def out = [success: true, id: id, type: "legacy"]
    def applied = []
    def warnings = []
    def failed = { String error, String note -> [success: false, id: id, type: "legacy", applied: applied, error: error, note: note] }
    // Build the new layout before any write, so a bad granular op throws while nothing has changed.
    Map newLayout = null
    if (hasWholesale || granular) {
        if (!status.accessToken) {
            return failed("The dashboard's access token could not be read from its app state, so its layout endpoint is unreachable. Nothing was changed.",
                "Open the dashboard app page once (or reset its token) and retry.")
        }
        Map current = null
        try { current = _legacyLayoutFetch(id, status.accessToken) } catch (Exception e) {
            mcpLogError("dashboard", "legacy layout read-before-edit failed", e)
        }
        if (hasWholesale) {
            newLayout = new LinkedHashMap(args.layout as Map)
            // A wholesale save can repair a layout that cannot be read, so it goes ahead unchecked then.
            if (current != null) _requireKnownKeys(newLayout, "layout", "key", _legacyLayoutKeys(current))
            else warnings << "The current layout could not be read, so the keys of the layout sent were not checked."
        } else {
            if (current == null) {
                return failed("Could not read the current layout to apply the edits. Nothing was changed.", "Retry; if it persists, check hub connectivity." + _lanAccessHint(status))
            }
            // Warn against the device list as it will stand after this call.
            def planStatus = hasDevices ? (status + [deviceIds: newDeviceIds]) : status
            newLayout = _applyLegacyLayoutOps(current, args, planStatus, warnings)
        }
    }
    if (hasDevices && _mcpAuthorizedIds(getChildDevices() ?: []) != null) {
        if (status.deviceIds == null) {
            return failed("Could not read the dashboard's current device list to check it against the MCP device selection. Nothing was changed.",
                "Retry; if it persists, open the dashboard's app page once.")
        }
        _requireDashboardDevicesSelected(_dashboardChangedDeviceIds(status.deviceIds, newDeviceIds), "this dashboard write", "add or remove", true)
    }
    if (hasName) {
        def newName = args.name.toString().trim()
        try {
            _legacyDashboardSetLabel(id, newName)
        } catch (Exception e) {
            mcpLogError("dashboard", "legacy dashboard rename failed", e)
            return failed("Rename failed: ${e.message}", "Nothing after the rename was attempted; the layout is unchanged.")
        }
        out.name = newName
        applied << "name"
    }
    if (hasDevices) {
        try {
            _legacyDashboardSetDevices(id, deviceCsv)
        } catch (Exception e) {
            mcpLogError("dashboard", "legacy dashboard device authorization failed", e)
            return failed("Device authorization write failed: ${e.message}", "The layout was not touched; retry deviceIds (and any layout ops) once the hub responds.")
        }
        status.deviceIds = newDeviceIds
        out.deviceIds = newDeviceIds
        applied << "deviceIds"
    }
    if (newLayout != null) {
        String wholeLayout = hasWholesale ? " A wholesale layout must be the whole object hub_get_dashboard returns as layout (every top-level field, not only cols, rows and tiles)." : ""
        Map post
        try { post = _legacyLayoutPost(id, status.accessToken, newLayout) } catch (Exception e) {
            mcpLogError("dashboard", "legacy layout save failed", e)
            return failed("Layout save failed: ${e.message}", "The layout may be unchanged; verify with hub_get_dashboard." + wholeLayout + _lanAccessHint(status))
        }
        if (!post.sent) {
            return failed("Could not mint a dashboard requestToken (the dashboard page render failed), so the layout was not saved.",
                "Retry; if it persists, check hub connectivity." + _lanAccessHint(status))
        }
        Map saved = post.saved
        if (saved == null) return failed("The layout endpoint did not echo a saved layout; outcome unconfirmed.", "Verify with hub_get_dashboard." + wholeLayout + _lanAccessHint(status))
        // One entry per op, in the order they are applied within the single save.
        applied.addAll(hasWholesale ? ["layout"] : ["removeTileIds", "updateTiles", "addTiles", "setOptions"].findAll { it in granular })
        out.tileCount = saved.tiles.size()
        out.layout = saved
        def notStored = _layoutFieldsNotStored(hasWholesale ? newLayout : (args.setOptions ?: [:]), saved)
        if (notStored) {
            out.success = false
            out.error = "The hub kept its own value for ${notStored.join(', ')}. The other layout fields sent were stored; the returned layout shows the tiles as saved."
            out.note = _notStoredHelp()
        }
        if (hasWholesale && !hasName && newLayout.name != null && newLayout.name?.toString() != saved.name?.toString()) {
            warnings << "layout.name was ignored: the dashboard name is its app label; pass the top-level name arg to change it."
        }
    }
    out.applied = applied
    if (warnings) out.warnings = warnings
    return out
}

// The hub keeps some layout fields elsewhere: a layout save ignores them and still answers with success, echoing
// its own values. A masked PIN counts as stored when the dashboard has one.
private List _layoutFieldsNotStored(Map sent, Map saved) {
    return sent.findAll { k, v ->
        if (k in ["tiles", "name"]) return false
        def kept = saved.get(k)
        return v?.toString() == _appConfigRedactedMarker() ? !kept : (kept != v && kept?.toString() != v?.toString())
    }.keySet() as List
}

private String _notStoredHelp() {
    return "Set the PINs, lanRefresh and readOnly with hub_set_native_app(operation='update', appId=<dashboardId, as a number>, args={fields: {...}}, confirm=true): the fields are hsmPin and modesPin (the PIN itself, not the hash a layout holds), lanRefresh, and dbReadOnly for readOnly. tempScale follows the hub's temperature scale. For any other field, the hub did not accept the value."
}

// Apply the granular ops to a copy of the current layout: removals, then updates, then adds, then
// options. Pure: it writes nothing and throws IllegalArgumentException for a bad op.
private Map _applyLegacyLayoutOps(Map current, Map args, Map status, List warnings) {
    def layout = new LinkedHashMap(current)
    def tiles = (layout.tiles instanceof List) ? layout.tiles.findAll { it instanceof Map }.collect { new LinkedHashMap(it as Map) } : []
    if (args.removeTileIds != null) {
        def rawIds = (args.removeTileIds instanceof Collection) ? args.removeTileIds : [args.removeTileIds]
        def ids = rawIds.collect { _requireTileId(it, "removeTileIds") }
        // Delete semantics are retry-safe: an id that is already gone is skipped with a warning, not an error.
        ids.each { tid ->
            if (!tiles.any { _tileIdOf(it) == tid }) warnings << "removeTileIds: no tile with id ${tid} (already removed?); skipped."
        }
        tiles.removeAll { _tileIdOf(it) in ids }
    }
    if (args.updateTiles != null) {
        if (!(args.updateTiles instanceof Collection)) {
            throw new IllegalArgumentException("updateTiles must be an array of {id, ...fields-to-change} objects.")
        }
        args.updateTiles.each { spec ->
            if (spec instanceof Map) _requireKnownTileKeys(spec, "updateTiles")
            if (!(spec instanceof Map) || spec.id == null) {
                throw new IllegalArgumentException("Each updateTiles entry needs an id plus the fields to change (e.g. [id: 3, col: 2, colSpan: 2]).")
            }
            def tid = _requireTileId(spec.id, "updateTiles")
            def tile = tiles.find { _tileIdOf(it) == tid }
            if (tile == null) {
                throw new IllegalArgumentException("updateTiles: no tile with id ${tid}. Existing tile ids: ${tiles.collect { it.id }}.")
            }
            spec.each { k, v -> if (k?.toString() != "id") tile.put(k, v) }
            _warnUnauthorizedTileDevice(tile, status, warnings)
        }
    }
    if (args.addTiles != null) {
        if (!(args.addTiles instanceof Collection)) {
            throw new IllegalArgumentException("addTiles must be an array of tile objects ({template, col, row, device?, colSpan?, rowSpan?, ...}).")
        }
        // isEmpty check, not Elvis: a real max id of 0 is falsy in Groovy, so `.max() ?: -1` would
        // hand the next add id 0 again -- two tiles sharing an id makes later id-addressed ops ambiguous.
        def existingIds = tiles.collect { _tileIdOf(it) }.findAll { it != null }
        int nextId = (existingIds.isEmpty() ? -1 : existingIds.max()) + 1
        args.addTiles.each { spec ->
            if (!(spec instanceof Map)) throw new IllegalArgumentException("Each addTiles entry must be a tile object.")
            _requireKnownTileKeys(spec, "addTiles")
            def missing = ["template", "col", "row"].findAll { spec.get(it) == null }
            if (missing) {
                throw new IllegalArgumentException("addTiles: each tile needs template, col, and row (missing ${missing.join(', ')} in ${spec}).")
            }
            // Skip an add identical to an existing tile so a retried call can't stack duplicates
            // (keeps hub_update_dashboard honest about its idempotent annotation).
            def dup = tiles.find { t ->
                (_legacyTileKeys() - ["id", "colSpan", "rowSpan"]).every { k -> t.get(k)?.toString() == spec.get(k)?.toString() } &&
                    (t.colSpan ?: 1).toString() == (spec.colSpan ?: 1).toString() &&
                    (t.rowSpan ?: 1).toString() == (spec.rowSpan ?: 1).toString()
            }
            if (dup != null) {
                warnings << "addTiles: an identical tile already exists (id ${dup.id}); skipped (retry-safe)."
                return
            }
            def tile = new LinkedHashMap(spec as Map)
            tile.id = nextId++
            if (tile.colSpan == null) tile.colSpan = 1
            if (tile.rowSpan == null) tile.rowSpan = 1
            _warnUnauthorizedTileDevice(tile, status, warnings)
            tiles << tile
        }
    }
    if (args.setOptions != null) {
        if (!(args.setOptions instanceof Map)) {
            throw new IllegalArgumentException("setOptions must be an object of top-level layout fields (e.g. cols, rows, bgColor, iconSize, fontSize, gridGap, roundedCorners).")
        }
        if (args.setOptions.containsKey("tiles")) throw new IllegalArgumentException("setOptions cannot replace tiles; use addTiles / updateTiles / removeTileIds (or a wholesale layout).")
        if (args.setOptions.containsKey("name")) throw new IllegalArgumentException("The dashboard name is its app label; pass the top-level name arg, not setOptions.name.")
        _requireKnownKeys(args.setOptions, "setOptions", "key", _legacyLayoutKeys(current) - ["tiles", "name"])
        layout.putAll(args.setOptions)
    }
    layout.tiles = tiles
    return layout
}

// The keys the hub's tile editor saves on a tile. Any other key would be stored verbatim and ignored
// by the dashboard, so a typo is refused before anything is saved. An addTiles id is tolerated
// because it is reassigned.
private List _legacyTileKeys() {
    return "id,template,device,col,row,colSpan,rowSpan,templateExtra,globalVar,linkName,bgImage,hideUnit,refreshInterval".tokenize(",")
}

// A layout's own fields, plus those the hub's layout editor saves that a new layout does not hold yet.
// The hub returns no such list; resources/hub2-source/README.md says where these come from.
private List _legacyLayoutKeys(Map current) {
    return ((current.keySet() as List) +
            "iconSize,hideLabels,hideIconText,hideTextShadow,hideEvents,hide3dot,goBack,dateFormat,background,customCSS".tokenize(",")).unique()
}

private void _requireKnownTileKeys(Map spec, String op) {
    _requireKnownKeys(spec, op, "tile key", _legacyTileKeys())
}

private void _requireKnownKeys(Map spec, String op, String what, List allowed) {
    def unknown = spec.keySet().collect { it?.toString() }.findAll { !(it in allowed) }
    if (unknown) {
        throw new IllegalArgumentException("${op}: unknown ${what}${unknown.size() == 1 ? '' : 's'} ${unknown.join(', ')}. Allowed keys: ${allowed.join(', ')}.")
    }
}

// Tile ids are small integers assigned at add time; accept a number or a numeric string.
private Integer _tileIdOf(tile) {
    def raw = (tile instanceof Map) ? tile.id : tile
    if (raw == null) return null
    try { return raw.toString().trim() as Integer } catch (Exception ignored) { return null }
}

private Integer _requireTileId(raw, String op) {
    def id = _tileIdOf(raw)
    if (id == null) {
        throw new IllegalArgumentException("${op}: tile ids are integers (got '${raw}'). Read the current layout with hub_get_dashboard to see them.")
    }
    return id
}

// A tile bound to a device the dashboard hasn't authorized renders empty. Warn rather than refuse,
// since the device can be authorized afterwards through deviceIds.
private void _warnUnauthorizedTileDevice(Map tile, Map status, List warnings) {
    def dev = tile.device?.toString()
    if (dev && dev ==~ /\d+/ && status.deviceIds != null && !status.deviceIds.contains(dev)) {
        warnings << "Tile ${tile.id}: device ${dev} is not in this dashboard's authorized devices, so the tile will show no data. Authorize it via hub_update_dashboard(deviceIds=[...full list...])."
    }
}

def toolDeleteDashboard(args) {
    return _dashboardFailureNote(_deleteDashboard(args ?: [:]))
}

private Map _deleteDashboard(Map args) {
    requireDestructiveConfirm(args.confirm)
    def dashId = _requireDashboardId(args.dashboardId, "dashboardId", " to delete")
    def absent = [success: true, id: dashId, alreadyAbsent: true, message: "Dashboard ${dashId} is already absent; no delete was needed."]
    if (!_requireUnprotectedAppDeletion(dashId.toInteger(), true)) return absent
    def status = _dashboardStatus(dashId)
    if (status == null) {
        // Unknown target type: the Easy /dashboard/delete is a no-op for a legacy dashboard, so a
        // mis-route could end in a false verdict -- fail safe.
        return [success: false, id: dashId,
                error: "Could not determine the dashboard's type (the status read failed), so no delete was attempted.",
                note: "Transient hub error (details logged); retry."]
    }
    if (!status.present) return absent
    def notDashboard = _notADashboard(dashId, status, "delete")
    if (notDashboard != null) return notDashboard
    def out = [id: dashId]
    String hubError = null
    if (status.legacy) {
        out.type = "legacy"
        // /dashboard/delete does NOT remove a legacy child (success:false and the app stays), so use
        // the classic force-delete. It can answer 500 for a delete that committed: confirm by effect.
        try { _rmForceDeleteApp(dashId as Integer) } catch (Exception e) {
            mcpLog("debug", "dashboard", "legacy dashboard forcedelete answered '${e.message}' -- verifying by effect")
        }
    } else {
        def parsed = null
        try {
            def raw = hubInternalGet("/dashboard/delete", [id: dashId])
            parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        } catch (Exception e) {
            // The request may still have committed (e.g. the response body was lost): verify by effect.
            mcpLogError("dashboard", "delete dashboard request failed; verifying by effect", e)
            hubError = "the delete request failed (${e.message})"
        }
        // /dashboard/delete answers success:false even on a real delete, so a success:false answer is
        // checked against statusJson below; a success:true answer is taken at its word.
        if (parsed instanceof Map && parsed.success == true) return out + [success: true, message: "Dashboard ${dashId} deleted."]
        if (parsed instanceof Map) hubError = parsed.message ?: parsed.error
    }
    // A removed app reads as {} (the hub's 404): one small read confirms the delete by effect.
    def present = _dashboardStatus(dashId)?.present
    if (present == false) {
        return out + [success: true, message: "${status.legacy ? 'Legacy dashboard' : 'Dashboard'} ${dashId} deleted."]
    }
    if (present == null) {
        return out + [success: false, outcomeUnknown: true,
                      error: "Delete request was sent, but removal could not be confirmed (the verification read failed)" + (hubError ? "; ${hubError}." : "."),
                      note: "The dashboard may or may not have been deleted. Verify with hub_list_dashboards before retrying."]
    }
    return out + [success: false, error: hubError ?: "the dashboard is still present after the delete call",
                  note: status.legacy
                      ? "Nothing was deleted. hub_delete_native_app(appId=${dashId}, force=true) snapshots first and uses the same delete path."
                      : "Nothing was deleted. Verify the id with hub_list_dashboards."]
}

// ---- domain helpers ----

// A dashboard's deviceIds authorizes it to show and control those devices, so while the allowlist
// bypass is off it may gain or lose only devices MCP may configure, the boundary hub_update_device
// keeps. Throws for any of ids outside the selection; withKeptIdHint adds to the message that ids
// already on the dashboard are not checked.
private void _requireDashboardDevicesSelected(Collection ids, String write, String verb, boolean withKeptIdHint = false) {
    if (!ids) return
    Set authorized = _mcpAuthorizedIds(getChildDevices() ?: [])
    if (authorized == null) return
    List outside = ids.collect { it.toString() }.unique().findAll { !authorized.contains(it) }
    if (outside) {
        boolean one = outside.size() == 1
        throw new IllegalArgumentException("deviceIds ${outside.join(', ')} ${one ? 'is' : 'are'} outside the MCP device selection, so ${write} cannot ${verb} ${one ? 'it' : 'them'}. Select ${one ? 'it' : 'them'} in the MCP app's device list, or turn on Bypass Device Allowlist." +
            (withKeptIdHint ? " An id hub_get_dashboard returns stays in the list you send." : ""))
    }
}

// Ids added, then ids dropped.
private List _dashboardChangedDeviceIds(Collection current, Collection next) {
    List cur = current.collect { it.toString() }
    List nxt = next.collect { it.toString() }
    return (nxt.findAll { !cur.contains(it) } + cur.findAll { !nxt.contains(it) }).unique()
}

private List _dashboardTileKeys() {
    return "showModeTile,showClockTile,showCalendarTile,showHSMTile,showEdit,showNavigation,showTutorial".tokenize(",")
}

private List _dashboardOptionKeys() {
    return _dashboardTileKeys() + ["theme", "navigationSelection", "dashboardPin", "hsmPin", "localOnly"]
}

// Normalize one /dashboard/all record (or a create/update echo) into the public shape. Fields are
// copied by name, so the record's accessToken never reaches a result.
private Map _summarizeDashboard(Map raw) {
    def out = [
        id: (raw.installedAppId ?: raw.id)?.toString(),
        name: raw.name,
        // version 1.x = legacy Hubitat® Dashboard; 2.x = Easy. A create/update echo carries no
        // version, and only the Easy endpoints produce those.
        type: raw.version?.toString()?.startsWith("1") ? "legacy" : "easy"
    ]
    // /dashboard/all gives deviceIds as a JSON array of numbers; normalize to a list of id strings (a
    // JSON-array string such as "[8,1,9]" is accepted too).
    if (raw.containsKey("deviceIds")) out.deviceIds = _normalizeDeviceIdList(raw.deviceIds)
    // A legacy row carries the Easy config keys too, with values that mean nothing for it.
    if (out.type == "legacy") return out
    // Config fields (when present) pass through so a read round-trips back through hub_update_dashboard.
    (_dashboardTileKeys() + ["theme", "localOnly"]).each { k ->
        if (raw.containsKey(k)) out.put(k, raw.get(k))
    }
    if (raw.containsKey("navigationSelection")) out.navigationSelection = _dashboardNavSelectionCsv(raw.navigationSelection)
    if (_dashboardRealValue(raw.dashboardPin)) out.dashboardPin = raw.dashboardPin
    if (_dashboardRealValue(raw.hsmPin)) out.hsmPin = raw.hsmPin
    return out
}

// The hub renders unset optional fields as "", "null" or "None" depending on the endpoint; all mean absent.
private boolean _dashboardRealValue(v) {
    def s = v?.toString()
    return s && s != "null" && s != "None"
}

// Serialize deviceIds to CSV for the hub. Coerce shape first (a String "12" is not a char
// collection): Collection as-is, String split on commas, else wrap; validate each token is numeric.
private String _dashboardDeviceCsv(deviceIds, boolean required) {
    def tokens
    if (deviceIds == null) {
        tokens = []
    } else if (deviceIds instanceof Collection) {
        tokens = deviceIds as List
    } else if (deviceIds instanceof String) {
        tokens = deviceIds.split(",") as List
    } else {
        tokens = [deviceIds]
    }
    def ids = tokens.collect { it?.toString()?.trim() }.findAll { it }
    ids.each {
        if (!(it ==~ /\d+/)) {
            throw new IllegalArgumentException("deviceIds must be numeric device ids; got '${it}'. Use hub_list_devices to find device ids.")
        }
    }
    if (required && ids.isEmpty()) {
        throw new IllegalArgumentException("deviceIds must contain at least one device id -- an Easy Dashboard requires >=1 device.")
    }
    return ids.join(",")
}

// Normalize a deviceIds value to a list of id strings: a JSON-array string ("[8,1,9]") or a real collection.
private List _normalizeDeviceIdList(raw) {
    if (raw instanceof Collection) return raw.collect { it?.toString() }.findAll { it }
    if (raw instanceof String) {
        try {
            def p = new groovy.json.JsonSlurper().parseText(raw)
            if (p instanceof List) return p.collect { it?.toString() }.findAll { it }
        } catch (Exception ignored) { }
        return (raw.replaceAll(/[\[\]\s]/, "").split(",") as List).findAll { it }
    }
    return (raw != null) ? [raw.toString()] : []
}

// A dashboard's PINs are app settings, and a legacy layout carries a plain hash of its HSM and mode PINs.
// Hide passwords and credentials masks them in every dashboard tool result, at the tool boundary only,
// so internal reads keep the real PINs.
private _dashboardPublic(result) {
    if (!_redactsCredentials()) return result
    if (result instanceof Map) {
        return result.collectEntries { k, v ->
            [(k): (k in ["dashboardPin", "hsmPin", "modesPin"] && v != null && v.toString()) ? _appConfigRedactedMarker() : _dashboardPublic(v)]
        }
    }
    if (result instanceof List) return result.collect { _dashboardPublic(it) }
    return result
}

// Build the /dashboard/create|update query, without an id. Booleans serialize as "true"/"false";
// an omitted showEdit/showNavigation takes the hub's default (on), the other tile toggles default
// off; theme empty == legacy; localOnly is sent only when given. Every config value comes from the
// `options` object; name and deviceIds are the only top-level args.
private Map _buildDashboardConfigQuery(Map args, String deviceCsv) {
    def opts = _dashboardOptionsArg(args.options)
    def opt = { String k -> opts.get(k) }
    def q = [name: args.name.toString(), deviceIds: deviceCsv]
    _dashboardTileKeys().each { k ->
        def v = opt(k)
        if (v == null && k in ["showEdit", "showNavigation"]) v = true
        q.put(k, _dashboardToggle(k, v))
    }
    ["dashboardPin", "hsmPin"].each { k ->
        def v = opt(k)
        if (v?.toString() == _appConfigRedactedMarker()) {
            throw new IllegalArgumentException("${k} is the redaction marker, not a PIN. Pass the real PIN, or omit it on hub_update_dashboard to keep the stored one.")
        }
        q.put(k, v != null ? v.toString() : "")
    }
    def localOnly = opt("localOnly")
    if (localOnly != null) q.localOnly = _dashboardToggle("localOnly", localOnly)
    q.navigationSelection = _dashboardNavSelectionCsv(opt("navigationSelection"))
    // The hub stores 0 for anything that is not an id and answers with success.
    if (!(q.navigationSelection ==~ /(\d+(,\d+)*)?/)) {
        throw new IllegalArgumentException("options.navigationSelection must be dashboard ids, as an array or comma-separated (got '${opt("navigationSelection")}').")
    }
    q.theme = _dashboardTheme(opt("theme"))
    return q
}

// Checks only a PIN the caller sends. A stored one the server re-sends (omitted, null or masked) is not checked, so
// a dashboard that already has a PIN of another length can still be edited.
private void _requireDashboardPins(options) {
    ["dashboardPin", "hsmPin"].each { k ->
        def v = (options instanceof Map) ? options.get(k)?.toString() : null
        // The hub stores any text, and its PIN prompt takes exactly four digits, so another length locks the dashboard.
        if (v && v != _appConfigRedactedMarker() && !(v ==~ /\d{4}/)) {
            throw new IllegalArgumentException("options.${k} must be exactly 4 digits. Nothing was changed. On an update, leave it out to keep the stored PIN.")
        }
    }
}

// A misspelt key, if ignored, would change the real setting without an error.
private Map _dashboardOptionsArg(options) {
    if (options == null) return [:]
    if (!(options instanceof Map)) throw new IllegalArgumentException("options must be an object of dashboard settings.")
    _requireKnownKeys(options, "options", "key", _dashboardOptionKeys())
    return options
}

private String _dashboardToggle(String key, value) {
    def v = value == null ? "false" : value.toString().toLowerCase()
    if (!(v in ["true", "false"])) throw new IllegalArgumentException("options.${key} must be true or false (got '${value}').")
    return v
}

// navigationSelection: a CSV of dashboard ids. The hub PERSISTS + returns it as a
// JSON-array STRING ("[1,2]", "[]"), but /dashboard/create+update parse it as a bare CSV,
// so feeding a read value back verbatim misparses (the hub reads "[1]" as 0) and corrupts nav on a
// read->update round-trip. Normalize every form (array, "[1,2]", "1,2") to "1,2".
private String _dashboardNavSelectionCsv(navigationSelection) {
    if (!_dashboardRealValue(navigationSelection)) return ""
    def items
    if (navigationSelection instanceof Collection) {
        items = navigationSelection
    } else {
        def s = navigationSelection.toString().trim()
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1)
        items = s.split(",")
    }
    return items.collect { it?.toString()?.trim() }.findAll { it }.join(",")
}

// theme: legacy|light|dark|auto; empty == legacy. A value outside the set is rejected (catch a typo).
private String _dashboardTheme(theme) {
    if (theme == null || !theme.toString().trim()) return "legacy"
    def t = theme.toString().trim().toLowerCase()
    if (!(t in ["legacy", "light", "dark", "auto"])) {
        throw new IllegalArgumentException("theme must be one of: legacy, light, dark, auto (got '${theme}').")
    }
    return t
}

// Parse a create/update response into a structured write result. Honor an explicit `success` flag; only
// infer success from an echoed id when `success` is absent (a rejected write can echo an unchanged id).
private Map _dashboardWriteResult(raw, String op, String reqId) {
    def parsed
    try {
        parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
    } catch (Exception ignored) {
        parsed = null
    }
    if (parsed instanceof Map) {
        def ok = parsed.containsKey("success") ? (parsed.success == true) : ((parsed.installedAppId ?: parsed.id) != null)
        if (ok) {
            def out = [success: true, message: parsed.message ?: "Dashboard ${op} succeeded."]
            def dash = _summarizeDashboard(parsed)
            if (dash.id != null) out.id = dash.id
            else if (reqId != null) out.id = reqId
            if (dash.name != null) out.dashboard = dash
            return out
        }
        return [success: false,
                error: parsed.message ?: parsed.error ?: "hub reported failure",
                note: "The dashboard may be unchanged; verify with hub_list_dashboards."]
    }
    if (parsed instanceof List) {
        // A list body is NOT proof the write applied (the hub can re-render the list on a no-op too).
        return [success: false,
                error: "Dashboard ${op} returned the dashboard list instead of a status object; outcome unconfirmed.",
                note: "The ${op} may or may not have applied; verify with hub_list_dashboards."]
    }
    return [success: false, error: "Unexpected (non-JSON) response from /dashboard/${op}.",
            note: "The ${op} may or may not have applied; verify with hub_list_dashboards."]
}

// Tool definitions live with the impl; gateway membership + dispatch stay in main.
def _getAllToolDefinitions_partDashboards() {
    def idParam = [type: "string", description: "Dashboard id, from hub_list_dashboards."]
    return [
        [
            name: "hub_list_dashboards",
            description: "List the hub's dashboards -- Easy Dashboards and legacy Hubitat® Dashboards -- with id, name and type ('easy' or 'legacy').[[FLAT_TRIM]] Easy entries also carry their tile/theme config. Read one in full with hub_get_dashboard. See hub_get_tool_guide(section='dashboards').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    cursor: [type: "string", description: "Opt-in pagination cursor. Omit for unbounded; pass \"\" for the first page, iterate nextCursor (page size 50)."]
                ]
            ]
        ],
        [
            name: "hub_get_dashboard",
            description: "Get one dashboard in full by id: an Easy Dashboard's config (tiles, navigation, theme, devices, PINs, localOnly), or a legacy Hubitat® Dashboard's authorized deviceIds plus its tile layout.[[FLAT_TRIM]] hub_update_dashboard takes it back with name and deviceIds top level and the config fields inside options. A read that partly fails returns partial:true with a note. See hub_get_tool_guide(section='dashboards').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    dashboardId: idParam
                ],
                required: ["dashboardId"]
            ]
        ],
        [
            name: "hub_create_dashboard",
            description: "Create a dashboard, or copy one with sourceId. type='easy' (default) builds an Easy Dashboard from devices + options; type='legacy' creates an empty legacy Hubitat® Dashboard. PRE-FLIGHT: 1) verify deviceIds with hub_list_devices (or sourceId with hub_list_dashboards) 2) tell the user what will be created.[[FLAT_TRIM]] A copy duplicates an Easy config, or a legacy dashboard's devices and layout; the source is never changed. A legacy dashboard starts empty -- add tiles with hub_update_dashboard. While Bypass Device Allowlist is off, every device in deviceIds (or the source's devices, for a copy) must be in the MCP device selection. See hub_get_tool_guide(section='dashboards').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    name: [type: "string", description: "Display name. Required unless sourceId is given (a copy defaults to '<source name> (copy)')."],
                    type: [type: "string", enum: ["easy", "legacy"], description: "Dashboard kind (default easy)."],
                    deviceIds: [type: "array", description: "Device ids: >=1 for Easy; a legacy dashboard's authorized devices (optional).", items: [type: "string"]],
                    options: [type: "object", description: "Easy-only config; see hub_get_tool_guide(section='dashboards')."],
                    sourceId: [type: "string", description: "Dashboard id to copy. Only name may accompany it."]
                ]
            ]
        ],
        [
            name: "hub_update_dashboard",
            description: "Update a dashboard by id. Easy Dashboard: wholesale config replace -- read it with hub_get_dashboard and pass the FULL config back (name + deviceIds required; omitted fields revert to default, except omitted PINs and localOnly, which are kept (pass \"\" to clear a PIN)). Legacy Hubitat® Dashboard: edit its name, deviceIds (authorized devices) and/or layout. PRE-FLIGHT: 1) hub_get_dashboard to confirm the id and read the current config 2) tell the user what will change.[[FLAT_TRIM]] Legacy layout edits are EITHER `layout` (wholesale) OR the granular ops removeTileIds / updateTiles / addTiles / setOptions, applied in that order in one save; an already-gone removal and an identical add are skipped with a warning. Args for the other kind are rejected. While Bypass Device Allowlist is off, a device added to or dropped from deviceIds must be in the MCP device selection. Send updates one at a time; a change made on the hub's Dashboards page between the read and the save is overwritten. See hub_get_tool_guide(section='dashboards').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    dashboardId: idParam,
                    name: [type: "string", description: "Display name (Easy) or app label (legacy)."],
                    deviceIds: [type: "array", description: "Full device id set. Required (>=1) for Easy; replaces a legacy dashboard's authorized devices.", items: [type: "string"]],
                    options: [type: "object", description: "Easy-only. Every config field (tile toggles, navigationSelection, theme, PINs, localOnly) goes here, never top level; same keys as hub_create_dashboard.options except showTutorial, which only a create uses."],
                    layout: [type: "object", description: "Legacy-only. Wholesale layout replace: the whole layout object hub_get_dashboard returns, edited (every top-level field, not only cols/rows/tiles)."],
                    setOptions: [type: "object", description: "Legacy-only. Merge top-level layout fields (cols, rows, bgColor, iconSize, fontSize, gridGap)."],
                    addTiles: [type: "array", description: "Legacy-only. Tiles to add; each needs template, col, row.", items: [type: "object"]],
                    updateTiles: [type: "array", description: "Legacy-only. Tile edits, each {id, ...fields-to-change}.", items: [type: "object"]],
                    removeTileIds: [type: "array", description: "Legacy-only. Tile ids to remove.", items: [type: "integer"]]
                ],
                required: ["dashboardId"]
            ]
        ],
        [
            name: "hub_delete_dashboard",
            description: "⚠️ Permanently delete a dashboard by id (irreversible), Easy or legacy Hubitat®. PRE-FLIGHT: 1) verify the id with hub_list_dashboards/hub_get_dashboard 2) backup <24h 3) explicit user approval naming the dashboard 4) confirm=true.[[FLAT_TRIM]] Removal is confirmed by effect. See hub_get_tool_guide(section='dashboards').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    dashboardId: idParam,
                    confirm: [type: "boolean", description: "Must be true (requires a recent backup + user approval)."]
                ],
                required: ["dashboardId", "confirm"]
            ]
        ]
    ]
}

def _readOnlyToolNames_partDashboards() {
    // Read-only tools, contributed to getReadOnlyToolNames(). Absent => write+destructive by default.
    return ["hub_list_dashboards", "hub_get_dashboard"]
}

def _idempotentWriteToolNames_partDashboards() {
    // Retry-safe writes: an Easy update and a wholesale layout replace set the same state again; the
    // legacy granular ops skip an identical add and an already-gone removal; delete is a no-op once gone.
    // create (including a copy) makes ANOTHER dashboard, so it is NOT idempotent.
    return ["hub_update_dashboard", "hub_delete_dashboard"]
}

def _toolDisplayMeta_partDashboards() {
    // Title + Advanced-menu summary per tool, merged into getToolDisplayMeta().
    return [
        hub_list_dashboards: [title: "List Dashboards", summary: "List Easy and legacy Hubitat® Dashboards with ids, names, and type."],
        hub_get_dashboard: [title: "Get Dashboard", summary: "Get one dashboard's full config by id (Easy config or legacy layout)."],
        hub_create_dashboard: [title: "Create Dashboard", summary: "Create an Easy or empty legacy Hubitat® Dashboard, or copy an existing one."],
        hub_update_dashboard: [title: "Update Dashboard", summary: "Update a dashboard: Easy wholesale, or legacy name/devices/layout edits."],
        hub_delete_dashboard: [title: "Delete Dashboard", summary: "Permanently delete an Easy or legacy Hubitat® Dashboard by id."]
    ]
}
