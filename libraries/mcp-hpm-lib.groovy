library(name: "McpHpmLib", namespace: "mcp", author: "kingpanther13", description: "Hubitat Package Manager read tool implementations (hub_list_hpm_packages + drift detection) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

private Map _fetchAppsListTree(String caller) {
    def responseText
    try {
        responseText = hubInternalGet("/hub2/appsList")
    } catch (Exception e) {
        throw new IllegalStateException("Failed to fetch installed apps for ${caller} [${e.class.simpleName}]: ${e.message ?: e.toString()}")
    }
    if (!responseText) {
        throw new IllegalStateException("Empty response from /hub2/appsList during ${caller} -- hub internal API may be unavailable")
    }
    try {
        return new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception e) {
        throw new IllegalStateException("Failed to parse /hub2/appsList for ${caller}: ${e.message ?: e.toString()}")
    }
}

private String _hpmDiscoverAppId() {
    def parsed = _fetchAppsListTree("HPM discovery")
    // Breadth-first over the installed-app tree (HPM may sit under a parent app); the first HPM wins.
    def workQueue = [] + (parsed?.apps ?: [])
    int qi = 0
    while (qi < workQueue.size()) {
        def node = workQueue[qi++]
        def d = node?.data ?: [:]
        if (d.type?.toString() == "Hubitat Package Manager" && d.id != null) return d.id.toString()
        (node?.children ?: []).each { workQueue << it }
    }
    throw new IllegalArgumentException("HPM not found in installed apps -- Hubitat Package Manager does not appear to be installed")
}

private void _hpmAssertAppIsHpm(String explicitAppId) {
    def parsed = _fetchAppsListTree("hpmAppId validation")
    // Walk the installed-app instance tree looking for the entry with the given id.
    // Early-exit on match: children[] are only enqueued when the current node does NOT match,
    // avoiding unnecessary BFS expansion after the target is found.
    def workQueue = [] + (parsed?.apps ?: [])
    int qi = 0
    def foundEntry = null
    while (qi < workQueue.size() && foundEntry == null) {
        def node = workQueue[qi++]
        def d = node?.data ?: [:]
        if (d.id?.toString() == explicitAppId) {
            foundEntry = d
        } else {
            (node?.children ?: []).each { workQueue << it }
        }
    }
    if (foundEntry == null) {
        throw new IllegalArgumentException("hpmAppId ${explicitAppId} not found in installed apps -- verify the ID or omit hpmAppId to use auto-discovery")
    }
    def actualType = foundEntry.type?.toString() ?: "unknown"
    if (actualType != "Hubitat Package Manager") {
        throw new IllegalArgumentException("hpmAppId ${explicitAppId} is not Hubitat Package Manager (actual type: ${actualType}) -- verify the ID or omit hpmAppId to use auto-discovery")
    }
}

private Map _hpmFetchManifests(String hpmAppId) {
    def responseText
    try {
        responseText = hubInternalGet("/installedapp/statusJson/${hpmAppId}")
    } catch (Exception e) {
        throw new IllegalArgumentException("Failed to fetch HPM statusJson [${e.class.simpleName}]: ${e.message ?: e.toString()}")
    }
    if (!responseText) {
        throw new IllegalArgumentException("Empty response from /installedapp/statusJson/${hpmAppId} -- app may not exist or hub internal API is unavailable")
    }
    def outer
    try {
        outer = new groovy.json.JsonSlurper().parseText(responseText)
    } catch (Exception e) {
        throw new IllegalArgumentException("Failed to parse HPM statusJson [${e.class.simpleName}]: ${e.message ?: e.toString()}")
    }
    if (!(outer instanceof Map)) {
        // actualTypeName diagnostic labels: "List", "null", or "non-object" (any non-Map, non-List, non-null scalar).
        def actualTypeName = (outer instanceof List) ? "List" : (outer == null ? "null" : "non-object")
        throw new IllegalArgumentException("Unexpected HPM statusJson shape: expected a JSON object, got ${actualTypeName}")
    }
    // HPM keeps its package records in state.manifests: {manifestUrl: manifest}.
    def manifestsEntry = (outer.appState ?: []).find { it?.name?.toString() == "manifests" }
    def manifests = manifestsEntry?.value
    if (manifests == null) return [:]   // HPM installed but tracking no packages yet
    if (!(manifests instanceof Map)) {
        throw new IllegalArgumentException("Unexpected HPM manifests shape: expected a JSON object keyed by manifest URL, got ${_typeName(manifests)}")
    }
    return manifests
}

// HPM's own component records, with only the keys a caller acts on (HPM also stores the source URL
// and alternate names of each; bundles keep `location`). heID is the hub's code id HPM installed it as;
// HPM gives a component the user never selected no heID at all, reported as null.
private List _hpmComponents(list, List keys, packageName) {
    if (list != null && !(list instanceof List)) mcpLog("warn", "hpm", "hub_list_hpm_packages: component list in '${packageName}' is not a list -- read as empty")
    return (list instanceof List) ? list.collect { c ->
        if (c instanceof Map) return c.subMap(keys) + (keys.contains("heID") ? [heID: c.heID] : [:])
        mcpLog("warn", "hpm", "hub_list_hpm_packages: non-object component in '${packageName}' (value: ${c?.toString()?.take(60) ?: 'null'}) -- returned as is")
        return c
    } : []
}

private String _hpmResolveAppId(args) {
    if (args?.hpmAppId != null && args.hpmAppId.toString().trim() != "") {
        def hpmAppId = args.hpmAppId.toString().trim()
        if (!hpmAppId.isInteger()) throw new IllegalArgumentException("hpmAppId must be numeric: ${hpmAppId}")
        _hpmAssertAppIsHpm(hpmAppId)
        return hpmAppId
    }
    return _hpmDiscoverAppId()
}

// HPM's id and package records, or the failure result when the hub could not be read or HPM's record has an
// unexpected shape. A bad hpmAppId, or no HPM, throws.
private Map _hpmLoad(args) {
    def hpmAppId
    try { hpmAppId = _hpmResolveAppId(args) } catch (IllegalStateException e) {
        return [success: false, error: e.message, note: "The hub's installed-app list could not be read, so HPM was not looked up. Retry in a minute."]
    }
    try {
        return [hpmAppId: hpmAppId, manifests: _hpmFetchManifests(hpmAppId)]
    } catch (IllegalArgumentException e) {
        return [success: false, error: e.message, hpmAppId: hpmAppId, note: "HPM's own record could not be read. Retry; if it persists, open Hubitat Package Manager in the hub UI to check it loads."]
    }
}

def toolListHpmPackages(args, Map loaded = _hpmLoad(args)) {
    def hpmAppId = loaded.hpmAppId
    mcpLog("info", "hpm", "hub_list_hpm_packages hpmAppId=${hpmAppId}")
    if (loaded.success == false) return loaded
    def manifests = loaded.manifests

    def packages = manifests.collect { manifestUrl, m ->
        def rec = (m instanceof Map) ? m : [:]
        if (!(m instanceof Map)) mcpLog("warn", "hpm", "hub_list_hpm_packages: HPM record for ${manifestUrl} is not an object -- read as empty")
        [
            manifestUrl: manifestUrl?.toString(),
            packageName: rec.packageName,
            version    : rec.version,
            beta       : rec.beta,
            author     : rec.author,
            apps       : _hpmComponents(rec.apps, ["id", "name", "required", "version", "heID"], rec.packageName),
            drivers    : _hpmComponents(rec.drivers, ["id", "name", "required", "version", "heID"], rec.packageName),
            bundles    : _hpmComponents(rec.bundles, ["id", "name", "location", "required", "version"], rec.packageName),
            files      : _hpmComponents(rec.files, ["id", "name"], rec.packageName)
        ]
    }

    def cursor = args?.cursor
    def paged = _paginateList(packages, cursor, 25, "hub_list_hpm_packages")
    def result = [success: true, hpmAppId: hpmAppId, count: paged.page.size(), packages: paged.page]
    if (cursor != null) {
        result.total = packages.size()
        if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    }
    return result
}

// The ids in a code registry (/hub2/userAppTypes or /hub2/userDeviceTypes), or a failure result.
private Map _hpmRegistryIds(String path, Closure fetch) {
    def parsed
    try {
        def text = fetch()
        parsed = text ? new groovy.json.JsonSlurper().parseText(text) : null
    } catch (Exception e) {
        return [error: "Could not read ${path} for drift detection: ${e.message ?: e.toString()}"]
    }
    if (!(parsed instanceof List)) return [error: "Unexpected ${path} reply for drift detection (expected a JSON array, got ${_typeName(parsed)})"]
    return [ids: parsed.collect { it?.id?.toString() }.findAll { it } as Set]
}

// Drift: compare HPM's records with the hub's Apps Code and Drivers Code registries. missing-required
// is a required component with no heID; orphan-app / orphan-driver is an heID no longer in the
// registry. /hub2/userAppTypes lists code definitions, so a child-app template with no installed
// instance is not reported as an orphan.
def toolGetHpmDrift(args, Map loaded = _hpmLoad(args)) {
    def hpmAppId = loaded.hpmAppId
    def packageFilter = args?.packageFilter?.toString()?.trim() ?: null
    mcpLog("info", "hpm", "hub_list_hpm_packages drift hpmAppId=${hpmAppId} packageFilter=${packageFilter ?: 'none'}")
    if (loaded.success == false) return loaded
    def manifests = loaded.manifests
    def registries = [app   : _hpmRegistryIds("/hub2/userAppTypes") { hubInternalGet("/hub2/userAppTypes") },
                      driver: _hpmRegistryIds("/hub2/userDeviceTypes") { hubInternalGet("/hub2/userDeviceTypes") }]
    def failed = registries.values()*.error.findAll { it }
    if (failed) {
        mcpLog("warn", "hpm", failed.join(" "))
        return [success: false, error: failed.join(" "), hpmAppId: hpmAppId,
                note: "No drift was computed. Retry for the drift check."]
    }

    def filtered = packageFilter
        ? manifests.findAll { url, m -> m instanceof Map && m.packageName?.toString()?.toLowerCase()?.contains(packageFilter.toLowerCase()) }
        : manifests
    def driftEntries = []
    int totalSignals = 0
    filtered.each { manifestUrl, m ->
        def rec = (m instanceof Map) ? m : [:]
        def signals = []
        [app: rec.apps, driver: rec.drivers].each { componentType, list ->
            (list instanceof List ? list : []).findAll { it instanceof Map }.each { c ->
                def base = [componentType: componentType, componentName: c.name?.toString(), componentId: c.id?.toString()]
                def heId = c.heID?.toString()
                if (c.required == true && !heId) {
                    signals << [type: "missing-required"] + base +
                        [note: "Required but HPM has no hub code id for it -- the install never finished or HPM removed the component."]
                } else if (heId && !registries.get(componentType).ids.contains(heId)) {
                    def where = componentType == "app" ? "Apps Code" : "Drivers Code"
                    signals << [type: "orphan-${componentType}".toString()] + base +
                        [heID: heId, note: "HPM tracks code id ${heId}, which is no longer in ${where} -- likely deleted there instead of through HPM Uninstall."]
                }
            }
        }
        if (signals) {
            driftEntries << [manifestUrl: manifestUrl?.toString(), packageName: rec.packageName, version: rec.version, signals: signals]
            totalSignals += signals.size()
        }
    }
    def out = [success: true, packagesChecked: filtered.size(), packagesWithDrift: driftEntries.size(),
               totalDriftSignals: totalSignals, packages: driftEntries]
    if (packageFilter && !filtered) out.note = "No package name contains '${packageFilter}', so nothing was checked."
    return out
}

// Attaches the drift block when includeDrift=true, from the same HPM read as the list.
def toolListHpmPackagesWithDrift(args) {
    _requireBooleanOptions(args, ["includeDrift"])
    if (args?.packageFilter != null && args?.includeDrift != true) {
        throw new IllegalArgumentException("packageFilter needs includeDrift=true: it only narrows the drift check.")
    }
    def loaded = _hpmLoad(args)
    def listResult = toolListHpmPackages(args, loaded)
    if (args?.includeDrift != true || listResult?.success != true) return listResult
    def drift = toolGetHpmDrift(args, loaded)
    // A failed drift check is reported inside `drift`; the list was read and stays.
    if (drift.success == true) drift.remove("success")
    else drift.remove("hpmAppId")
    return listResult + [drift: drift]
}

def _getAllToolDefinitions_partHpm() {
    return [
        // HPM Package State Tools
        [
            name: "hub_list_hpm_packages",
            description: """List the packages Hubitat Package Manager (HPM) tracks, as HPM recorded them: name, version, beta, author, and the apps, drivers, bundles and files each installed[[FLAT_TRIM]] (heID = the hub code id)[[/FLAT_TRIM]]. HPM must be installed.[[FLAT_TRIM]] includeDrift=true also checks those records against Apps Code and Drivers Code. Guide: hub_get_tool_guide(section='builtin_app_tools_apps').[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    hpmAppId: [type: "string", description: "HPM's installed-app ID (decimal). Auto-discovered if omitted.[[FLAT_TRIM]] Scans installed apps for type='Hubitat Package Manager'; an explicit id is checked to be HPM.[[/FLAT_TRIM]]"],
                    includeDrift: [type: "boolean", description: "Also attach a `drift` block: missing-required, orphan-app and orphan-driver signals (2 more hub reads).", default: false],
                    packageFilter: [type: "string", description: "With includeDrift: case-insensitive substring of packageName to check."],
                    cursor: [type: "string", description: "Pagination cursor: pass \"\" for the first page (25 packages), then nextCursor. Omit for all."]
                ]
            ]
        ],
    ]
}

def _readOnlyToolNames_partHpm() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // HPM (read)
        "hub_list_hpm_packages"
    ]
}

def _toolDisplayMeta_partHpm() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        hub_list_hpm_packages: [title: "List HPM Packages", summary: "List packages tracked by Hubitat Package Manager, optionally with drift detection."]
    ]
}
