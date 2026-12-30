library(name: "McpSystemLib", namespace: "mcp", author: "kingpanther13", description: "Hub system tool implementations (hub info/modes/HSM/backup/reboot/shutdown/firmware-update) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// /hub2/hubData is the data the modern hub UI computes server-side. It carries the hub's OWN
// authoritative health alerts plus the pending-platform-update flag (what the UI "bell" reads) --
// neither is in hub.data or any /hub/advanced/* metric. The availability check is cloud-driven
// (cloud.hubitat.com); the hub caches the result here so it is readable locally. Defensive: returns
// null on any fetch/parse failure so callers degrade gracefully (older firmware may not serve it).
def _getHub2HubData() {
    try {
        def raw = hubInternalGet("/hub2/hubData")
        if (!raw) return null
        def parsed = new groovy.json.JsonSlurper().parseText(raw)
        return (parsed instanceof Map) ? parsed : null
    } catch (Exception e) {
        // warn, not debug, so it shows as soon as the log level is raised from its "error" default:
        // a /hub2/hubData fetch/parse failure (transient 5xx, auth hiccup, or a firmware that
        // changed the JSON shape) is exactly the cause an operator needs when platformUpdate degrades.
        mcpLog("warn", "server", "_getHub2HubData read/parse failed: ${e.message}")
        return null
    }
}

// platformUpdate block: the pending HUB FIRMWARE update. Distinct from the appUpdate MCP-server-app
// version check (hub_get_info with includeAppUpdate=true). The running firmware is hub_get_info's
// firmwareVersion (compared here, not repeated); available + availableVersion come from the platformUpdateAvailable flag in /hub2/hubData.alerts on
// older firmware; from 2.5.2.129 from that block's PLATFORM_UPDATE_AVAILABLE alert item or, without
// one, the platform's getLatestAvailablePlatformVersion().
def _platformUpdateFromHub2(hub2) {
    def fw = null
    try { fw = location?.hub?.firmwareVersionString?.toString() } catch (Exception e) { }
    def hubVer = (hub2 instanceof Map) ? hub2.version?.toString() : null
    def current = fw ?: hubVer
    // available:null is the schema's documented "unreadable" signal -- honor it for a missing
    // /hub2/hubData and a present-but-unrecognized shape (alerts not a Map, or a non-Boolean
    // platformUpdateAvailable), so neither can masquerade as a confident "no update available".
    def alerts = (hub2 instanceof Map && hub2.alerts instanceof Map) ? hub2.alerts : null
    def pa = alerts?.platformUpdateAvailable
    if (alerts == null || (pa != null && !(pa instanceof Boolean))) {
        return [available: null,
                note: "Pending-firmware status unreadable (/hub2/hubData missing, or its alerts block has an unrecognized shape)."]
    }
    // Firmware 2.5.2.129+ drops the flag: a pending update is a PLATFORM_UPDATE_AVAILABLE alert item
    // carrying the version. Without one (none pending, or the alert was dismissed), ask the platform:
    // getLatestAvailablePlatformVersion() names the newest release; only a newer one is an update
    // (a beta hub can run ahead of it).
    if (pa == null) {
        def item = (alerts.alertItems instanceof List) ? alerts.alertItems.find { it instanceof Map && it.key == "PLATFORM_UPDATE_AVAILABLE" } : null
        if (item != null) return [available: true, availableVersion: item.version?.toString()]
        def latest = null
        try { latest = getLatestAvailablePlatformVersion()?.toString() } catch (Exception e) {
            mcpLog("warn", "server", "getLatestAvailablePlatformVersion failed: ${e.message}")
        }
        Integer cmp = (latest && current) ? _compareVersions(latest, current) : null
        if (cmp != null) {
            def out = [available: cmp > 0]
            if (cmp > 0) out.availableVersion = latest
            return out
        }
        return [available: null,
                note: "The hub data has no pending-update flag and the platform's latest-version check did not answer. Check Settings > Check for Updates in the Hubitat web UI."]
    }
    boolean avail = (pa == true)
    def out = [available: avail]
    if (avail) out.availableVersion = alerts.platformUpdateVersion?.toString()
    return out
}

// healthAlerts block: the hub's own active health determinations. `active` lists the currently-firing
// alerts; `details` is the full alert map. Firmware 2.5.2.129+ reports alerts as alertItems
// [{key, message, dismissible, version}] and drops the per-alert boolean flags older firmware sends,
// so `active` comes from the item keys when present. On that firmware this also reads the hub's own
// alert feed (GET /hub/alertsJson). The platform-update flag fields are surfaced separately
// (platformUpdate), so they are dropped here.
def _healthAlertsFromHub2(hub2) {
    if (!(hub2 instanceof Map)) return null
    def alerts = (hub2.alerts instanceof Map) ? ([:] + hub2.alerts) : [:]
    // /hub/alertsJson (2.5.2.129+) is the hub's own alert feed: the hubData alert block plus
    // spammyDeviceDetails (the devices behind a too-many-events alert), maxEvents and maxStates.
    if (!_hubFirmwareBefore("2.5.2.129")) {
        def feed = _hubAlertsJson()
        if (feed != null) alerts = [:] + feed
        else alerts.feed = "unavailable"  // no spammyDeviceDetails this time
    }
    alerts.remove("platformUpdateAvailable"); alerts.remove("platformUpdateVersion")
    def out = [safeMode: hub2.safeMode == true]
    if (alerts.alertItems instanceof List) {
        def items = (alerts.alertItems as List).findAll { it instanceof Map && it.key }
        out.active = items.collect { it.key.toString() }.unique().sort()
        // The handle hub_set_system_settings(dismissAlert) takes. Messages lose the hub's link markup.
        out.items = items.collect { [key: it.key, message: stripAppConfigHtml(it.message), version: it.version, dismissible: it.dismissible == true] }
    } else {
        out.active = alerts.findAll { k, v -> v == true }.collect { k, v -> k.toString() }.sort()
    }
    out.details = alerts
    return out
}

// The firing alerts of a hub alert block, as the hub words them; "unavailable" when it was not readable.
def _activeHubAlerts(alerts) {
    if (!(alerts instanceof Map && alerts.alertItems instanceof List)) return "unavailable"
    return alerts.alertItems.findAll { it instanceof Map && it.key }.collect { [key: it.key, message: stripAppConfigHtml(it.message)] }.unique()
}

private Map _hubAlertsJson() {
    try {
        def raw = hubInternalGet("/hub/alertsJson", null, 10)
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        return (parsed instanceof Map && parsed.alertItems instanceof List) ? parsed : null
    } catch (Exception e) {
        mcpLog("warn", "server", "/hub/alertsJson unavailable (${e.message})")
        return null
    }
}

// Hubitat subscriptions from GET /hub/subscriptions/json (firmware 2.5.2+): every entry with an
// isActive flag, so a service Hubitat adds or renames is reported under the hub's own name.
private Map _hubSubscriptions() {
    def raw
    try {
        def txt = hubInternalGet("/hub/subscriptions/json", [t: now()])
        raw = txt ? new groovy.json.JsonSlurper().parseText(txt) : null
    } catch (Exception e) {
        mcpLogError("hub-admin", "subscription status read failed", e)
        def out = [error: "Could not read /hub/subscriptions/json: ${e.message}"]
        if (_hubFirmwareBefore("2.5.2")) out.note = "Subscription status needs firmware 2.5.2 or later."
        return out
    }
    if (!(raw instanceof Map)) return [error: "/hub/subscriptions/json returned an unexpected shape."]
    def out = [:]
    raw.each { k, v ->
        if (v instanceof Map && v.containsKey("isActive")) out.put(k, [active: v.isActive == true, pendingCancellation: v.pendingCancellation == true, endsAt: v.end_ts, trialAvailable: v.trialAvailable == true])
    }
    out.fullLocalBackupSupported = raw.fullLocalBackupSupported
    out.hasAvailableTrial = raw.hasAvailableTrial
    out.loaded = raw.loaded
    out.updatedAt = raw.updatedAt instanceof Number ? formatTimestamp(raw.updatedAt as Long) : raw.updatedAt
    return out
}

// One read of /hub/details/json (the Hub Details page). Null when unreadable, logged at warn under
// `caller` (shown once the log level is raised from its "error" default).
private Map _hubDetailsJson(String caller) {
    try {
        def raw = hubInternalGet("/hub/details/json")
        def details = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (details instanceof Map) return details
        mcpLog("warn", "server", "${caller}: /hub/details/json did not return a JSON object")
    } catch (Exception e) {
        mcpLog("warn", "server", "${caller}: /hub/details/json read/parse failed: ${e.message}")
    }
    return null
}

// The hardware model the Hub Details page shows ("C-7", "C-8 Pro"): hardwareVersion. Null (never a
// placeholder) when unreadable. A caller that already holds the details passes them in.
def _hubHardwareModel(details = _hubDetailsJson("_hubHardwareModel")) {
    def hw = (details instanceof Map) ? details.hardwareVersion : null
    if (hw instanceof String && hw.trim()) return hw.trim()
    if (details instanceof Map) mcpLog("warn", "server", "_hubHardwareModel: /hub/details/json has no usable hardwareVersion")
    return null
}

// GET one of the hub's Settings > Check for Updates reads: checkUpdateStatus (install progress) or firmwareStorage
// (busy, canUpdate, lowSpace). The parsed reply, or null when it is not a JSON object.
private Map _firmwareRead(String path) {
    def parsed = _parseJsonOrNull(hubInternalGet(path, null, 30))
    if (parsed instanceof Map) return parsed
    mcpLog("warn", "hub-admin", "${path} did not answer with a JSON object")
    return null
}

String _hubUptimeText(seconds) {
    if (!(seconds instanceof Number)) return null
    long s = seconds.longValue()
    return "${s.intdiv(86400)}d ${(s % 86400).intdiv(3600)}h ${(s % 3600).intdiv(60)}m".toString()
}

def toolGetHubInfo(args = null) {
    // A non-boolean option would be left out of the result without a word.
    _requireBooleanOptions(args, ["identifyHub", "includeUpdateStatus", "includeHealthAlerts", "includeAppUpdate", "includeNetwork", "includeSubscriptions"])
    def hub = location.hub
    def details = _hubDetailsJson("hub_get_info")
    def info = [
        temperatureScale: location.temperatureScale
    ]
    // Hub Details settings hub_set_system_settings writes (same /hub/details/json read as the model).
    if (details != null) {
        info.ttsVoice = details.ttsCurrent
        info.timeFormat = details.timeFormat
        info.dateFormat = details.dateFormat
    }

    // Hub hardware and radio info (always available)
    // hub.hardwareID is an internal platform id ("000D" on both a C-7 and a C-8 Pro), so it is
    // surfaced separately as platformHardwareId and NEVER used as the model.
    try { info.platformHardwareId = hub?.hardwareID } catch (Exception e) { info.platformHardwareId = null }
    info.model = _hubHardwareModel(details)
    try { info.firmwareVersion = hub?.firmwareVersionString } catch (Exception e) { info.firmwareVersion = "unavailable" }
    // The Zigbee channel is in hubData and hub_get_radio_details; zwaveVersion is
    // included only where the Hub object provides it.
    try { def zv = hub?.zwaveVersion; if (zv != null) info.zwaveVersion = zv } catch (Exception e) { }
    try { info.zigbeeId = hub?.zigbeeId } catch (Exception e) { info.zigbeeId = "unavailable" }
    try { info.type = hub?.type } catch (Exception e) { info.type = "unavailable" }

    // Uptime (always available)
    try {
        def uptimeSec = hub?.uptime
        if (uptimeSec && uptimeSec instanceof Number) {
            info.uptimeSeconds = uptimeSec
            info.uptimeFormatted = _hubUptimeText(uptimeSec)
        }
    } catch (Exception e) { info.uptimeSeconds = "unavailable" }

    // Health data (always available — uses internal API)
    try {
        def freeMemory = hubInternalGet("/hub/advanced/freeOSMemory")
        if (freeMemory) {
            info.freeMemoryKB = _hubNumber(freeMemory)
        }
    } catch (Exception e) { info.freeMemoryKB = "unavailable" }

    try {
        def tempC = hubInternalGet("/hub/advanced/internalTempCelsius")
        if (tempC) {
            info.internalTempCelsius = _hubNumber(tempC)
        }
    } catch (Exception e) { info.internalTempCelsius = "unavailable" }

    _putDatabaseSize(info)

    info.mcpServerVersion = currentVersion()
    info.setupCurrent = SETUP_CURRENT
    info.setupVersion = state.setupVersion
    info.mcpClient = mcpClientIdentity()
    Map reach = _mcpDeviceReach()
    if (reach.bypassed) info.deviceAllowlistBypassed = true
    if (reach.containsKey("error")) info.mcpDeviceCountNote = "The allowlist is bypassed, so every hub device is reachable, but the hub's device list could not be read (${reach.error}); the count covers the selected and MCP-managed devices only.".toString()
    info.mcpDeviceCount = reach.count
    boolean legacyShown = _legacyEngineShown()
    if (legacyShown) info.mcpRuleCount = getChildApps()?.size() ?: 0
    // Counted only once the MCP log history is loaded (hub_get_logs mode=mcp loads it): loading it
    // here would make this read wait on the hub's whole past-log history.
    def logBuffer = initDebugLogs()
    synchronized (logBuffer) { info.mcpLogEntries = logBuffer.hydrated ? logBuffer.entries.size() : null }
    if (legacyShown) info.mcpCapturedStates = countCapturedStates()
    // Last hub_create_backup epoch (millis): lets a client decide whether a fresh backup is
    // actually needed (the destructive-confirm gate's 24h window reads this same state key) --
    // e2e uses it to skip per-run backups, a hub-heavy op that adds to the busy time the per-app load limiter counts.
    info.lastBackupEpoch = state.lastBackupTimestamp ?: null

    // Settings visibility (always available). hubSecurityConfigured is whether this app holds
    // hub-login credentials, not whether the hub's login is on; once the firmware retires them
    // (hubSecurityRetired) it is always false and is left out, so it is not read as the hub's.
    info.hubSecurityRetired = (state.hubSecurityRetired == true)
    if (!info.hubSecurityRetired) info.hubSecurityConfigured = settings.hubSecurityEnabled ?: false
    info.readEnabled = settings.enableRead != false
    info.writeEnabled = settings.enableWrite != false
    if (legacyShown) info.customRuleEngineEnabled = settings.enableCustomRuleEngine == true
    info.developerModeEnabled = settings.enableDeveloperMode ?: false
    info.localAccessEnabled = settings.enableLocalAccess != false
    info.cloudAccessEnabled = settings.enableCloudAccess != false

    // Last self-deploy outcome (issue #237): hub_update_app on the MCP server's own app can't return
    // its result on the call (success reloads the app; a big-file compile failure 504s), so it records
    // the hub's verbatim outcome here for a follow-up read to recover -- e.g. CI surfacing the real
    // compile error after a failed self-deploy. Null until the first self-update.
    //
    // STALENESS (important for any consumer, e.g. the e2e recover step): this record lives in
    // atomicState and PERSISTS across app code reloads/restores -- it is NOT cleared on an app update.
    // So a read can return a record left by an EARLIER deploy (even a prior session) and be mistaken
    // for the latest outcome. Two freshness aids: `ageMs` (now - at) is added here so age is visible at
    // a glance, and a consumer comparing across its own deploy should baseline `at` first and require it
    // to advance (see .github/scripts/test_self_deploy_recovery.sh recover_self_deploy_error).
    if (atomicState.lastSelfDeploy != null) {
        def lsd = [:] + atomicState.lastSelfDeploy
        if (lsd.status == "saving") lsd = [:] + _resolveSavingSelfDeploy(lsd)
        if (lsd.at instanceof Number) lsd.ageMs = now() - (lsd.at as long)
        info.lastSelfDeploy = lsd
    }

    // Transport header readability (see _noteHeadersReadable). Null until the first MCP request has
    // been served. When false, Origin validation cannot run and every request but initialize is
    // refused for want of a readable version header, and nothing else says why.
    if (state.headersReadable != null) {
        def hv = [requestHeadersReadable: (state.headersReadable == true),
                  originValidation: (state.headersReadable != true) ? "INACTIVE (headers unreadable)" : "enforcing (403 on mismatch)",
                  protocolVersionDetection: (state.headersReadable == true) ? "active" : "INACTIVE (every request but initialize is refused)"]
        if (state.originLocalIpReadable == false) {
            hv.originAllowlist = "NARROWED -- location.hub.localIP unreadable, so a LAN browser origin naming this hub by address is rejected"
        }
        info.headerValidation = hv
    }

    info.name = hub?.name
    if (details != null) info.mdnsName = details.mdnsName
    info.localIP = hub?.localIP
    info.timeZone = location.timeZone?.ID
    info.latitude = location.latitude
    info.longitude = location.longitude
    info.zipCode = location.zipCode
    try { info.hubData = hub?.data } catch (Exception e) { info.hubData = null }

    if (args?.identifyHub == true) {
        try {
            hubInternalGet("/hub/advanced/blinkLED")
            info.identifyHubTriggered = true
        } catch (Exception e) {
            def msg = e.message ?: e.toString()
            info.identifyHubTriggered = false
            info.identifyHubError = msg
            mcpLog("warn", "server", "identifyHub blinkLED request failed [${e.class.simpleName}]: ${msg}")
        }
    }

    // Pending hub firmware update + hub health alerts from /hub2/hubData (one fetch). platformUpdate, safeMode and activeAlerts always; the full
    // alerts block only when asked (it needs a second read, and lives in full on hub_get_metrics too).
    def hub2 = _getHub2HubData()
    info.platformUpdate = _platformUpdateFromHub2(hub2)
    // In a closure, whose class carries its constants: the server class sits at the JVM's constant-pool limit.
    if (args?.includeUpdateStatus == true) ({ Map update ->
        def read = { String path ->
            try { return _firmwareRead(path) } catch (Exception e) {
                mcpLog("warn", "hub-admin", "${path} read failed: ${e.message}")
                return null
            }
        }
        update.installStatus = read("/hub/cloud/checkUpdateStatus") ?: "unavailable"
        // The cloud check hub_update_firmware acts on. Like the Settings page, not asked while an install runs,
        // nor when the hub does not say ("unavailable"). Capped at 5 s: offline, the hub takes 10 s to answer, longer than the relay waits.
        def busy = read("/hub/cloud/firmwareStorage")?.busy
        if (!(busy instanceof Boolean)) update.updateCheck = "unavailable"
        if (busy == false) {
            def check = null
            try { check = _parseFirmwareCheck(hubInternalGet("/hub/cloud/checkForUpdate", null, 5)) } catch (Exception e) {
                check = [parseError: e.message]
            }
            if (check.parseError) mcpLog("warn", "hub-admin", "/hub/cloud/checkForUpdate read failed: ${check.parseError}")
            update.updateCheck = check.parseError ? "unavailable" : check
            // The hub's alert and latest-version call can lag this live check, which is what an install acts on. It also
            // offers an older version (upgrade false), which an install refuses.
            boolean offered = check.status == "UPDATE_AVAILABLE" && check.version
            String upgrade = check.upgrade?.toString()
            if (check.status == "NO_UPDATE_AVAILABLE" || (offered && upgrade != null)) {
                ["availableVersion", "note"].each { update.remove(it) }
                update.available = offered && upgrade == "true"
                if (update.available) update.availableVersion = check.version.toString()
            }
        }
    }).call(info.platformUpdate)
    if (hub2 instanceof Map) info.safeMode = (hub2.safeMode == true)
    info.activeAlerts = _activeHubAlerts(hub2 instanceof Map ? hub2.alerts : null)
    if (args?.includeHealthAlerts == true) {
        def ha = _healthAlertsFromHub2(hub2)
        if (ha != null) info.healthAlerts = ha
    }
    // Opt-in MCP Rule Server APP version check on GitHub (distinct from platformUpdate, the hub's
    // own firmware). Off by default: it is asynchronous (the first call may return latestVersion
    // 'unknown (check in progress)' -- call again in a few seconds) AND reaches the open internet,
    // so it must not run on a basic info read.
    if (args?.includeAppUpdate == true) {
        try {
            // Kick the async refresh off first so checkInProgress reflects whether it actually
            // started (asynchttpGet can throw before scheduling). It's async -- handleUpdateCheckResponse
            // writes state LATER -- so the snapshot below still reflects the PRIOR check. A check that
            // succeeded in the last five minutes is reported as is, with no new one started, so a
            // repeat call settles at checkInProgress:false; a failed one is retried.
            def uc = state.updateCheck ?: [:]
            long sinceCheck = uc.checkedAt instanceof Number ? now() - (uc.checkedAt as long) : -1L
            boolean fresh = !uc.lastError && sinceCheck >= 0L && sinceCheck < 300000L
            def refreshStarted = fresh ? false : doUpdateCheck()
            def installed = currentVersion()
            info.appUpdate = [
                installedVersion: installed,
                latestVersion: uc.latestVersion ?: "unknown (check in progress)",
                updateAvailable: appUpdateAvailable(),
                lastChecked: uc.checkedAt ? formatTimestamp(uc.checkedAt) : "never",
                checkInProgress: refreshStarted
            ]
            // When the last completed check FAILED, checkedAt/lastError advanced but latestVersion did
            // not -- surface the error so lastChecked doesn't imply the version is fresher than it is.
            if (uc.lastError) info.appUpdate.lastCheckError = uc.lastError
        } catch (Exception e) {
            info.appUpdate = [error: "App-version check failed: ${e.message}", installedVersion: currentVersion()]
        }
    }

    // Opt-in hub network configuration (the read counterpart of hub_set_system_settings(network:...)).
    // Off by default: it adds a /hub2/networkConfiguration round-trip. The block omits the current LAN
    // address -- hub_get_info already reports it as localIP, so this block does not duplicate it.
    if (args?.includeNetwork == true) {
        info.network = _readHubNetworkSettings()
        info.network.accessLimit = _readAccessLimit()
        info.network.uiSslEnabled = _readUiSslEnabled()
    }

    if (args?.includeSubscriptions == true) info.subscriptions = _hubSubscriptions()

    // A client that saw only a generic error for a write can learn here whether it ran.
    info.recentWrites = _mrtrRecentOperations()
    // Only on a per-client token: what this token may do, so an agent can ask for access.
    def clientAccess = _clientAccessInfo()
    if (clientAccess != null) info.clientAccess = clientAccess
    return info
}

// hub_set_system_settings. Each group of fields has its own hub endpoint, sent in this order:
//   location   POST /location/update, the Hub Details page's save. It blanks omitted fields, so the payload is
//              built from GET /hub/details/json with only the given args overridden (timeFormat -> clock,
//              ttsVoice -> voice, hubName -> name).
//   darkMode   GET /hub/applyDarkMode/<bool>: empty 200, and the hub reports the value nowhere.
//   restartBonjour, dismissAlert, then the Settings > Network page's setters (_applyNetworkConfig),
//   accessLimit and uiSsl. The last two can lock clients out of the hub UI, so they run last.
// A failed leg stops the call; `applied` lists what already took effect. timeZone, network,
// accessLimit and uiSsl need confirm. Bad arguments throw before any leg; hub failures return success:false.
def toolSetSystemSettings(args) {
    args = args ? new LinkedHashMap(args) : [:]
    String mdnsNote = ""
    boolean networkSent = false
    String cloudNote = args.containsKey("network") && _isCloudRequest() ? " This call came over the cloud: a network change can cut off this connection, possibly only after the next reboot, and undoing it then takes LAN access to the hub." : ""
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    def result = { wrapped ->
        def locationFields = ["hubName", "timeZone", "latitude", "longitude", "zipCode", "temperatureScale",
                              "ttsVoice", "timeFormat", "dateFormat", "mdnsName"]
        def settable = locationFields + ["darkMode", "restartBonjour", "dismissAlert", "network", "accessLimit", "uiSsl"]
        if (!settable.any { args.containsKey(it) }) {
            throw new IllegalArgumentException("Provide at least one field to change: ${settable.join(', ')}. All are optional; pass only what changes.")
        }
        if (args.containsKey("temperatureScale") && !(args.temperatureScale?.toString() in ["F", "C"])) {
            throw new IllegalArgumentException("temperatureScale must be 'F' or 'C' (uppercase), got: ${args.temperatureScale}")
        }
        if (args.containsKey("timeFormat") && !(args.timeFormat?.toString() in ["12", "24"])) {
            throw new IllegalArgumentException("timeFormat must be '12' or '24', got: ${args.timeFormat}")
        }
        if (args.containsKey("dateFormat") && !(args.dateFormat?.toString() in ["MDY", "DMY", "YMD"])) {
            throw new IllegalArgumentException("dateFormat must be 'MDY', 'DMY' or 'YMD', got: ${args.dateFormat}")
        }
        ["hubName", "mdnsName", "timeZone", "ttsVoice"].each { f ->
            if (args.containsKey(f) && !(args[f] instanceof String && args[f].trim())) {
                throw new IllegalArgumentException("${f} must be a non-empty string, got: ${args[f] == null ? 'null' : "'" + args[f] + "'"}")
            }
        }
        // The hub saves an object or null as its text and answers success. Blank clears it.
        if (args.containsKey("zipCode") && !(args.zipCode instanceof String || args.zipCode instanceof Number)) {
            throw new IllegalArgumentException("zipCode must be a string, got: ${args.zipCode}")
        }
        _validateCoordinate("latitude", args, -90, 90)
        _validateCoordinate("longitude", args, -180, 180)

        // Validate the network object's shape up front (-> isError validation result) so a malformed request never reaches the hub.
        if (args.containsKey("network")) _validateNetworkArgs(args.network)
        if (args.containsKey("dismissAlert")) {
            def da = args.dismissAlert
            def usage = "dismissAlert must be {key, version?}: an alert key from hub_get_info(includeHealthAlerts=true) healthAlerts.items (only items with dismissible:true), plus its version when it has one."
            if (!(da instanceof Map)) throw new IllegalArgumentException(usage)
            def unknown = da.keySet().findAll { !(it in ["key", "version"]) }
            if (unknown) throw new IllegalArgumentException("dismissAlert has unknown key(s) ${unknown.join(', ')}. ${usage}")
            if (!(da.key instanceof String && da.key.trim())) throw new IllegalArgumentException(usage)
            if (da.version != null && !(da.version instanceof String || da.version instanceof Number)) throw new IllegalArgumentException(usage)
        }
        _requireTrueFalse(args, "", ["darkMode", "restartBonjour", "uiSsl"])
        // Real booleans from here on: Groovy treats the String "false" as truthy.
        ["darkMode", "restartBonjour", "uiSsl"].each { f -> if (args.containsKey(f)) args[f] = args[f].toString().equalsIgnoreCase("true") }
        if (args.containsKey("accessLimit")) _validateAccessLimit(args.accessLimit)

        // The hub recommends a reboot after a timeZone change; network, access-limit and HTTPS changes can cut clients off.
        if (["timeZone", "network", "accessLimit", "uiSsl"].any { args.containsKey(it) }) {
            try { requireDestructiveConfirm(args.confirm) } catch (IllegalArgumentException e) {
                throw cloudNote ? new IllegalArgumentException(e.message + cloudNote) : e
            }
        }

        // Read the current settings and check values against the hub's own lists BEFORE any leg runs, so a
        // bad timeZone or ttsVoice changes nothing (dark mode, alert and network legs included).
        def cur = null
        if (locationFields.any { args.containsKey(it) }) {
            try {
                def raw = hubInternalGet("/hub/details/json")
                cur = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_set_system_settings could not read current settings", e)
                return [success: false, error: "Could not read current hub settings (/hub/details/json): ${e.message}",
                        applied: [], note: "Nothing was changed. Verify the hub is reachable and retry."]
            }
            if (!(cur instanceof Map)) {
                return [success: false, error: "Unexpected /hub/details/json response; cannot safely merge.",
                        applied: [], note: "Nothing was changed."]
            }
            // The hub saves an unknown zone as GMT and ignores an unknown voice, answering success for both.
            def unchecked = [timeZone: cur.timeZones, ttsVoice: cur.ttsVoices].findAll { k, v ->
                args.containsKey(k) && !(v instanceof List && v.any { it instanceof Map && it.id != null })
            }.keySet()
            if (unchecked) {
                return [success: false, error: "The hub returned no list to check ${unchecked.join(' and ')} against.",
                        applied: [], note: "Nothing was changed. Retry, or use Settings > Hub Details in the hub UI."]
            }
            _validateAgainstHubList(args, "timeZone", cur.timeZones, 5)
            _validateAgainstHubList(args, "ttsVoice", cur.ttsVoices, 60)
        }

        // Both DNS saves replace every DNS value, so the ones the call leaves out are filled from the current settings.
        Map dns = null
        def net = args.network
        if (net && (net.ipMode == null ? (net.containsKey("nameserver") || net.containsKey("useDNSFallover")) :
                net.ipMode.toString() == "dhcp" && !(net.containsKey("nameserver") && net.containsKey("useDNSFallover")))) {
            dns = _readHubNetworkSettings()
            if (!dns.success || !(dns.useDNSFallover instanceof Boolean) || dns.ipMode == "unknown") {
                return [success: false, error: "Could not read the hub's current DNS settings, which this change would overwrite. ${dns.error ?: 'The hub left out its IP mode or DNS fallback.'}",
                        applied: [], note: "Nothing was changed. Retry" + (net.ipMode ? ", or name both network.nameserver and network.useDNSFallover." : " in a minute, or change DNS in the hub UI (Settings > Network).")]
            }
        }

        def applied = []

        // The wholesale /location/update leg runs ONLY when a location field was provided -- a darkMode-only
        // call must NOT POST /location/update.
        if (cur != null) {
            // Read-merge the FULL wholesale payload from the current values, overriding only the provided args
            // (the POST blanks omitted fields).
            def payload = [
                name:             args.containsKey("hubName")          ? args.hubName.trim()   : cur.hubName,
                timeZone:         args.containsKey("timeZone")         ? args.timeZone         : cur.timeZone,
                latitude:         args.containsKey("latitude")         ? args.latitude         : cur.latitude,
                longitude:        args.containsKey("longitude")        ? args.longitude        : cur.longitude,
                clock:            args.containsKey("timeFormat")       ? args.timeFormat.toString() : cur.timeFormat,
                dateFormat:       args.containsKey("dateFormat")       ? args.dateFormat.toString() : cur.dateFormat,
                zipCode:          args.containsKey("zipCode")          ? args.zipCode          : cur.zipCode,
                temperatureScale: args.containsKey("temperatureScale") ? args.temperatureScale : cur.tempScale,
                voice:            args.containsKey("ttsVoice")         ? args.ttsVoice         : cur.ttsCurrent,
                mdnsName:         args.containsKey("mdnsName")         ? args.mdnsName.trim()  : cur.mdnsName,
            ]

            String unknownSave = _settingsLegNote(args, [], "location") + "The settings are saved together, so either all or none changed, and the save may still have landed: read the values with hub_get_info before retrying."
            def parsed
            try {
                parsed = hubInternalPostJson("/location/update", groovy.json.JsonOutput.toJson(payload))
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_set_system_settings /location/update failed", e)
                return [success: false, error: "Failed to apply hub settings: ${_hubErrorMessage(e)}",
                        applied: [], note: unknownSave]
            }
            if (!(parsed instanceof Map && parsed.success == true)) {
                def err = (parsed instanceof Map) ? (parsed.message ?: parsed.error) : null
                return [success: false, error: err ?: "/location/update did not report success", applied: [],
                        note: parsed instanceof Map && !parsed._unparseable ? _settingsLegNote(args, [], "location") + "Nothing was changed. Read current values with hub_get_info." : unknownSave]
            }
            applied.addAll(locationFields.findAll { args.containsKey(it) })
            // The hub drops characters it does not accept and shortens a long LAN name without saying so.
            if (args.containsKey("mdnsName")) {
                def stored = null
                try { stored = _parseJsonOrNull(hubInternalGet("/hub/details/json"))?.mdnsName } catch (Exception ignored) { }
                if (!stored) mdnsNote = " mdnsName could not be read back; the hub may have altered it."
                else if (stored != payload.mdnsName) mdnsNote = " The hub stored mdnsName as '${stored}', not '${payload.mdnsName}'."
            }
        }

        if (args.containsKey("darkMode")) {
            try {
                hubInternalGet("/hub/applyDarkMode/${args.darkMode}")
                applied << "darkMode"
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_set_system_settings /hub/applyDarkMode failed", e)
                return [success: false, error: "Failed to apply dark mode: ${_hubErrorMessage(e)}", applied: applied,
                        note: _settingsLegNote(args, applied, "darkMode") + "The change may still have landed; dark mode has no read-back, so check the hub UI."]
            }
        }

        // The Settings > Network page's own setter for its scheduled Bonjour restart.
        if (args.containsKey("restartBonjour")) {
            try {
                hubInternalGet("/hub/advanced/setRestartBonjour/${args.restartBonjour}")
                applied << "restartBonjour"
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_set_system_settings setRestartBonjour failed", e)
                return [success: false, error: "Failed to set restartBonjour: ${_hubErrorMessage(e)}", applied: applied,
                        note: _settingsLegNote(args, applied, "restartBonjour") + "The change may still have landed: check hub_get_info(includeNetwork=true) network.restartBonjourOnSchedule before retrying."]
            }
        }

        // GET /hub/dismissAlert?key=&version= (firmware 2.5.2.129+; replaces the per-alert dismiss endpoints).
        if (args.containsKey("dismissAlert")) {
            def q = [key: args.dismissAlert.key.toString()]
            if (args.dismissAlert.version != null && args.dismissAlert.version.toString()) q.version = args.dismissAlert.version.toString()
            try {
                hubInternalGet("/hub/dismissAlert", q)
                applied << "dismissAlert"
            } catch (Exception e) {
                mcpLogError("hub-admin", "hub_set_system_settings /hub/dismissAlert failed", e)
                return [success: false, error: "Failed to dismiss alert '${q.key}': ${_hubErrorMessage(e)}", applied: applied,
                        note: _settingsLegNote(args, applied, "dismissAlert") + "Take key and version from a dismissible item in hub_get_info(includeHealthAlerts=true) healthAlerts.items."]
            }
        }

        // Network config -- each present piece is its own request (Settings -> Network page), applied in order;
        // a failure stops the rest, and `applied` lists what already took effect.
        if (args.containsKey("network")) {
            def netResult = _applyNetworkConfig(args.network, applied, dns)
            networkSent = !(netResult?.remove("refused") && !applied.any { it.startsWith("network.") })
            if (netResult != null) {   // non-null == a sub-op failed; success path returns null
                netResult.note = (netResult.note + " " + _settingsLegNote(args, [], "network")).trim()
                return netResult
            }
        }

        // Access limits and HTTPS can lock clients out of the hub UI, so they run last.
        if (args.containsKey("accessLimit")) {
            def failed = _applyAccessLimit(args, applied)
            if (failed != null) return failed
        }
        def alreadySet = []
        if (args.containsKey("uiSsl")) {
            def failed = _applyUiSsl(args, applied, alreadySet)
            if (failed != null) return failed
        }

        def out = [success: true, applied: applied,
                note: "Read back the current values with hub_get_info." +
                      (args.containsKey("timeZone") ? " Reboot the hub (hub_reboot) after a timeZone change, as its own settings page recommends; saving does not reboot it." : "") +
                      (args.containsKey("network") && !cloudNote ? " A network change can briefly disconnect the hub." : "") +
                      (applied.contains("accessLimit") && args.accessLimit.mode != "unrestricted" ? " Browsers and LAN clients outside the new access list can no longer open the hub UI." : "") +
                      (applied.contains("uiSsl") ? " Browsers and LAN clients must now use ${args.uiSsl ? 'https' : 'http'} for the hub UI." : "")]
        if (alreadySet) out.alreadySet = alreadySet
        return out
    }.call(null)
    // On a later leg's failure too.
    if (result.applied?.any { it == "network.staticIp" || it == "network.dhcp" }) result.note = result.note + " The IP-mode change takes effect at the next reboot (hub_reboot); until then the hub answers on its current address."
    result.note = result.note + (networkSent ? cloudNote : "") + mdnsNote
    return result
}

// Anything but true/false (or the same as a string) would be sent as false, so it is refused.
private void _requireTrueFalse(Map from, String prefix, List fields) {
    fields.each { f ->
        if (from.containsKey(f) && !(from[f]?.toString()?.toLowerCase() in ["true", "false"])) {
            throw new IllegalArgumentException("${prefix}${f} must be true or false, got: ${from[f]}")
        }
    }
}

// The note for a failed leg: what already applied, and which later legs of this call were not sent.
private String _settingsLegNote(Map args, List applied, String failedLeg) {
    def order = ["location", "darkMode", "restartBonjour", "dismissAlert", "network", "accessLimit", "uiSsl"]
    def notSent = order.drop(order.indexOf(failedLeg) + 1).findAll { args.containsKey(it) }
    return (applied ? "Already applied: ${applied}. " : "") + (notSent ? "Not sent: ${notSent.join(', ')}. " : "")
}

private void _validateAccessLimit(al) {
    def usage = "accessLimit must be {mode, entries}: mode 'unrestricted', 'addresses' or 'subnets'; entries a list of IP addresses or subnets (e.g. 192.168.1.0/24)."
    if (!(al instanceof Map)) throw new IllegalArgumentException(usage)
    def unknown = al.keySet().findAll { !(it in ["mode", "entries"]) }
    if (unknown) throw new IllegalArgumentException("accessLimit has unknown key(s) ${unknown.join(', ')}. ${usage}")
    // The hub drops these entries, opens the UI to everyone and answers success.
    if (al.mode == "unrestricted" && al.entries) throw new IllegalArgumentException("accessLimit.entries cannot be used with mode 'unrestricted', which lets every address in. ${usage}")
}

// POST /hub/advanced/limitAccessJson the way the Settings > Network page does (form mode + newline-joined
// entries). The hub checks the mode and the entries and answers 200 {success, message}.
private Map _applyAccessLimit(Map args, List applied) {
    def al = args.accessLimit
    def entries = al.entries == null ? [] : al.entries instanceof List ? al.entries : [al.entries]
    def reply = null
    String failure = null
    try {
        def resp = hubInternalPostForm("/hub/advanced/limitAccessJson", [mode: "${al.mode ?: ''}".toString(), entries: entries.collect { "${it}".trim() }.join("\n")], 30)
        reply = _parseJsonOrNull(resp?.data)
    } catch (Exception e) {
        mcpLogError("hub-admin", "hub_set_system_settings limitAccessJson failed", e)
        failure = _hubErrorMessage(e)
    }
    if (reply instanceof Map && reply.success == true) {
        applied << "accessLimit"
        return null
    }
    return [success: false, error: "The hub did not save the access limit: ${(reply instanceof Map ? reply.message : null) ?: failure ?: 'no success in its reply'}",
               applied: applied, note: _settingsLegNote(args, applied, "accessLimit") + (reply instanceof Map ? "The access limit is unchanged." : "Check it with hub_get_info(includeNetwork=true) before retrying.")]
}

// Toggle the admin UI's HTTPS only when it differs from what the hub reports.
private Map _applyUiSsl(Map args, List applied, List alreadySet) {
    def current = _readUiSslEnabled()
    if (!(current instanceof Boolean)) {
        return [success: false, error: "Could not read the hub's HTTPS setting (/hub/advanced/certificateJson).", applied: applied,
                note: _settingsLegNote(args, applied, "uiSsl") + "HTTPS was not changed."]
    }
    if (current == args.uiSsl) {
        alreadySet << "uiSsl"
        return null
    }
    def reply = null
    try {
        reply = hubInternalPostJson("/hub/toggleUISSLEnabled", groovy.json.JsonOutput.toJson([toggleSSLEnableFlag: args.uiSsl]), 30)
    } catch (Exception e) {
        mcpLogError("hub-admin", "hub_set_system_settings toggleUISSLEnabled failed", e)
        return [success: false, error: "Failed to set uiSsl: ${_hubErrorMessage(e)}", applied: applied,
                note: _settingsLegNote(args, applied, "uiSsl") + "Check hub_get_info(includeNetwork=true) uiSslEnabled before retrying."]
    }
    if (reply instanceof Map && reply.status == "success") {
        applied << "uiSsl"
        return null
    }
    return [success: false, error: "The hub did not confirm the HTTPS change (${(reply instanceof Map ? reply.message : null) ?: "status ${reply instanceof Map ? reply.status : 'missing'}"}).", applied: applied,
            note: _settingsLegNote(args, applied, "uiSsl") + "Check hub_get_info(includeNetwork=true) uiSslEnabled."]
}

// The admin UI's HTTPS switch only: certificateJson also carries the certificate and private key,
// which never leave this method (not returned, not logged).
private _readUiSslEnabled() {
    try {
        def p = _parseJsonOrNull(hubInternalGet("/hub/advanced/certificateJson"))
        if (p instanceof Map && p.sslEnabled instanceof Boolean) return p.sslEnabled
        mcpLog("warn", "server", "certificateJson had no boolean sslEnabled")
    } catch (Exception e) {
        mcpLog("warn", "server", "certificateJson read failed: ${e.class.simpleName}")
    }
    return "unavailable"
}

// Settings > Network access limits as {mode, entries, enabled}; the hub's clientAddress (always the
// server's own loopback) and supported flag are dropped.
private _readAccessLimit() {
    try {
        def p = _parseJsonOrNull(hubInternalGet("/hub/advanced/getLimitedAccessAddressesJson"))
        if (p instanceof Map && p.mode) return [mode: p.mode, entries: p.entries ?: [], enabled: p.enabled]
        mcpLog("warn", "server", "getLimitedAccessAddressesJson had no mode")
    } catch (Exception e) {
        mcpLog("warn", "server", "getLimitedAccessAddressesJson read failed: ${e.message}")
    }
    return "unavailable"
}

// Refuse a value the hub's own list (from /hub/details/json: [{id, ...}]) does not hold, naming a few
// valid ids and where the full list is.
private void _validateAgainstHubList(Map args, String field, list, int maxShown) {
    if (!args.containsKey(field)) return
    def ids = list.findAll { it instanceof Map && it.id != null }.collect { it.id.toString() }
    if (ids.contains(args[field].toString())) return
    def shown = ids.size() <= maxShown ? "Valid: ${ids.join(', ')}." :
        "The hub offers ${ids.size()}, e.g. ${ids.take(maxShown).join(', ')}; the full list is the dropdown in Settings > Hub Details."
    throw new IllegalArgumentException("${field} '${args[field]}' is not one the hub offers. ${shown}")
}

// Validate the network arg shape BEFORE any hub call (-> isError validation result), so that every accepted
// shape forms at least one leg of _applyNetworkConfig and no field is silently ignored.
private _validateNetworkArgs(network) {
    if (!(network instanceof Map)) {
        throw new IllegalArgumentException("network must be an object, e.g. {ipMode:'static', address, netmask, gateway, nameserver}, {ipMode:'dhcp'}, {nameserver:'1.1.1.1'}, {ethernetAutoneg:'AUTONEG'} or {wifiSsid, wifiPassword}.")
    }
    def known = ["ipMode", "address", "netmask", "gateway", "nameserver", "useDNSFallover", "ethernetAutoneg", "wifiSsid", "wifiPassword"]
    def unknown = network.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown network field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    if (network.isEmpty()) {
        throw new IllegalArgumentException("network is empty -- provide at least one of: ${known.join(', ')}.")
    }
    _requireTrueFalse(network, "network.", ["useDNSFallover"])
    if (network.containsKey("nameserver") && !(network.nameserver instanceof String)) {
        throw new IllegalArgumentException("network.nameserver must be a string of DNS server addresses separated by commas ('' for none), got: ${network.nameserver}")
    }
    if (network.containsKey("ipMode")) {
        def mode = network.ipMode?.toString()
        if (!(mode in ["dhcp", "static"])) {
            throw new IllegalArgumentException("network.ipMode must be 'dhcp' or 'static', got: ${network.ipMode}")
        }
        if (mode == "static") {
            def missing = ["address", "netmask", "gateway", "nameserver"].findAll { !network.get(it) }
            if (missing) throw new IllegalArgumentException("network.ipMode='static' requires ${missing.join(', ')} (address, netmask, gateway and nameserver are all required for a static IP).")
        }
    }
    ["wifiSsid", "ethernetAutoneg"].each { f ->
        if (network.containsKey(f) && !(network[f] instanceof String && network[f].trim())) {
            throw new IllegalArgumentException("network.${f} must be a non-empty string${f == 'wifiSsid' ? '' : ", the hub's name for the Ethernet mode (e.g. AUTONEG)"}, got: ${network[f]}")
        }
    }
    def unused = (network.ipMode?.toString() == "static" ? ["useDNSFallover"] : ["address", "netmask", "gateway"]).findAll { network.containsKey(it) }
    if (unused && network.containsKey("ipMode")) {
        throw new IllegalArgumentException("${unused.collect { 'network.' + it }.join(', ')} cannot be used with network.ipMode='${network.ipMode}': address, netmask and gateway need 'static', useDNSFallover needs 'dhcp'.")
    }
    if (unused) {
        throw new IllegalArgumentException("${unused.collect { 'network.' + it }.join(', ')} can only be set with network.ipMode='static'.")
    }
    if (network.containsKey("wifiPassword") && !network.wifiSsid) {
        throw new IllegalArgumentException("network.wifiPassword requires network.wifiSsid (a password alone joins no network).")
    }
}

// Apply the network config legs in order (IP mode or DNS -> Ethernet mode -> Wi-Fi), appending each that succeeds to
// `applied`. Returns null on full success, else the {success:false, error, applied, note} result, with refused:true
// when the hub answered that it did not make the change. `dns` holds the current settings when the call leaves DNS
// values out. The GET setters answer 200 with an empty body (ethernetMode with "done") or else the reason; dnsSettings
// answers {success, message}. The new values are not read back: check with hub_get_info(includeNetwork=true).
private Map _applyNetworkConfig(Map network, List applied, Map dns) {
    def legs = []
    def fallover = network.containsKey("useDNSFallover") ? "${network.useDNSFallover}".equalsIgnoreCase("true") : dns?.useDNSFallover
    if (network.ipMode?.toString() == "static") {
        legs << [name: "network.staticIp", keys: ["ipMode"], what: "apply network IP mode 'static'", path: "/hub/advanced/switchToStaticIp",
                 query: [address: network.address, netmask: network.netmask, gateway: network.gateway, nameserver: network.nameserver]]
    } else if (network.containsKey("ipMode")) {
        legs << [name: "network.dhcp", keys: ["ipMode"], what: "apply network IP mode 'dhcp'", path: "/hub/advanced/switchToDhcp",
                 query: [nameserver: network.containsKey("nameserver") ? network.nameserver : dns.dhcpNameServers.join(", "), useDNSFallover: fallover]]
    } else if (dns) {
        // The list of the mode the hub is in; the other one is sent back as it was.
        def form = [dhcpNameservers: dns.dhcpNameServers.join(", "), staticNameservers: dns.staticNameServers.join(", "), useDNSFallover: fallover]
        if (network.containsKey("nameserver")) form[dns.ipMode + "Nameservers"] = network.nameserver
        legs << [name: "network.dns", keys: ["nameserver", "useDNSFallover"].findAll { network.containsKey(it) }, what: "save the DNS settings",
                 path: "/hub/advanced/dnsSettings", form: form]
    }
    if (network.ethernetAutoneg) {
        legs << [name: "network.ethernetAutoneg", keys: ["ethernetAutoneg"], what: "set the Ethernet mode", ok: "done",
                 path: "/hub/advanced/network/ethernetMode/" + java.net.URLEncoder.encode(network.ethernetAutoneg.trim(), "UTF-8")]
    }
    if (network.wifiSsid) {
        legs << [name: "network.wifi", keys: ["wifiSsid"], what: "set WiFi network", path: "/hub/advanced/setWiFiNetworkInfo",
                 query: [ssid: network.wifiSsid, psk: (network.wifiPassword ?: '')]]
    }
    // findResult: the first failed leg's result, or null when every leg applied.
    return legs.findResult { leg ->
        String failure = null
        boolean refused = false
        try {
            if (leg.form) {
                def reply = _parseJsonOrNull(hubInternalPostForm(leg.path, leg.form, 30)?.data)
                refused = reply instanceof Map && reply.success != true
                if (!(reply instanceof Map) || refused) failure = reply instanceof Map && reply.message ? reply.message : "no success in the hub's reply"
            } else {
                failure = hubInternalGet(leg.path, leg.query)?.toString()?.trim()
                if (failure == leg.ok) failure = null
                refused = failure as boolean
            }
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_set_system_settings could not ${leg.what}", e)
            failure = _hubErrorMessage(e)
        }
        if (failure) {
            if (network.wifiPassword) failure = failure.replace(network.wifiPassword.toString(), "***")
            failure = failure.take(200)
            def missing = legs.drop(legs.indexOf(leg)).collectMany { it.get("keys") }.collect { "network." + it }.join(", ")
            return [success: false, error: "Failed to ${leg.what}: ${failure}", applied: applied, refused: refused,
                    note: (applied ? "Already applied: ${applied}. " : "") + "Not applied: ${missing}" +
                          (refused ? "; the hub refused the change." : " (the failed change may still have landed). Check hub_get_info(includeNetwork=true) before retrying." +
                              (leg.get("keys") == ["ipMode"] ? " If the IP mode changed, it takes effect at the next reboot." : ""))]
        }
        applied << leg.name
        return null
    }
}

// Validate an optional lat/long arg: coerce a string to a number and bound the range (-> isError validation result on a
// bad value), so an out-of-range coordinate is rejected before it reaches the hub.
private _validateCoordinate(String key, Map args, Number lo, Number hi) {
    if (!args.containsKey(key)) return
    def v = args.get(key)
    if (v instanceof String) {
        try { v = v.toBigDecimal() } catch (Exception e) {
            throw new IllegalArgumentException("${key} must be a number, got: ${args.get(key)}")
        }
    }
    if (!(v instanceof Number) || v < lo || v > hi) {
        throw new IllegalArgumentException("${key} must be a number between ${lo} and ${hi}, got: ${args.get(key)}")
    }
    args.put(key, v)   // write back the coerced number so the /location/update payload sends a number, not a string
    return v
}

// ---------------------------------------------------------------------------
// Hub Mesh (hub-to-hub device/variable sharing). Endpoints RE'd from the Vue
// Hub Mesh page in resources/hub2-source/vue-hub2-hub-mesh.min.js, except the always-fetch
// routes, which are on no hub page -- see that folder's README endpoint inventory.
// NOT the Z-Wave/Zigbee radio mesh.
// ---------------------------------------------------------------------------

// What the hub returns as hubMeshToken until a token is generated.
private String _meshNoToken() { "No token defined yet" }

// The "always fetch on full refresh" switch; null when the hub's answer cannot be read.
private Boolean _meshAlwaysFetch() {
    return { wrapped ->
        try {
            // A short timeout: hub_get_hub_mesh already holds its main data when it asks.
            String answer = hubInternalGet("/hub/advanced/isHubMeshAlwaysFetchOnFullRefreshEnabled", null, 10)?.toString()?.trim()
            if (!(answer in ["true", "false"])) mcpLog("warn", "hub-admin", "The always-fetch switch answered neither true nor false: ${answer?.take(100)}")
            return ["true": true, "false": false].get(answer)
        } catch (Exception e) {
            mcpLog("warn", "hub-admin", "Could not read the always-fetch switch: ${e.message}")
            return null
        }
    }.call(null)
}

// What the caller still has to do after the steps in `applied`; a later step's failure must not hide it.
private String _meshFollowUp(List applied) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        String note = ""
        if ("enabled" in applied) {
            note += " Enabling/disabling Hub Mesh requires a hub REBOOT to take effect " +
                    "(hub_reboot in hub_manage_destructive_ops) -- the tool itself does not reboot."
        }
        if ("regenerateToken" in applied) {
            note += " This hub's mesh token changed: every peer that stored the old one must be given the new one " +
                    "(read it with hub_get_hub_mesh(includeToken=true), store it on each peer with hub_update_hub_mesh(peerHubId, peerToken))."
        }
        return note
    }.call(null)
}

def toolGetHubMesh(args = null) {
    args = args ?: [:]
    if (args.containsKey("includeToken") && !(args.includeToken instanceof Boolean)) {
        throw new IllegalArgumentException("includeToken must be a boolean (true or false), got: ${args.includeToken}")
    }
    List why = []
    Map parsed = _meshJson(why)
    if (parsed == null) {
        return [success: false,
                error: "Could not read the Hub Mesh config from the hub (/hub2/hubMeshJson): ${why.join()}.".toString(),
                note: "Retry shortly; the hub may be busy or restarting. Hub Mesh is hub-to-hub sharing, " +
                      "not the Z-Wave/Zigbee radio mesh (that is hub_get_radio_details)."]
    }

    // The hub's own keys, except the credential (opt-in) and the two lists that can run to hundreds of rows.
    def result = [success: true]
    parsed.each { k, v ->
        if (!(k in ["hubMeshToken", "privateDevices", "localHubVariables"])) result.put(k, v)
    }
    if (args.cursor != null) {
        // One cursor steps through every shared/linked list together; the settings and hub lists come on each page.
        def paged = ["sharedDevices", "localLinkedDevices", "availableLinkedDevices",
                     "sharedHubVariables", "localLinkedHubVariables", "availableLinkedHubVariables"].findAll { result.get(it) instanceof List }
        int total = paged.collect { result.get(it).size() }.max() ?: 0
        int start = _parseListCursor(args.cursor, total, "hub_get_hub_mesh")
        paged.each { result.put(it, result.get(it).drop(start).take(50)) }
        if (start + 50 < total) result.nextCursor = (start + 50).toString()
    }
    result.modeHubId = parsed.modeHubId ?: "none"
    result.alwaysFetchOnFullRefresh = _meshAlwaysFetch()
    result.privateDeviceCount = (parsed.privateDevices ?: []).size()
    result.localHubVariableCount = (parsed.localHubVariables ?: []).size()
    if (args.includeToken == true) {
        result.hubMeshToken = parsed.hubMeshToken
        if (parsed.hubMeshToken == _meshNoToken()) {
            result.tokenNote = "This hub has no mesh token yet, so that text is not one. Make one with hub_update_hub_mesh(regenerateToken=true, confirm=true) on this hub."
        }
    }
    if (parsed.hubMeshEnabled == false) {
        result.note = "Hub Mesh is DISABLED on this hub. Enable it with hub_update_hub_mesh(enabled=true), " +
                      "then reboot the hub (hub_reboot) for the change to take effect."
    }
    return result
}

def toolUpdateHubMesh(args) {
    args = args ?: [:]
    def settable = ["enabled", "fullRefreshInterval", "modeHubId", "peerHubId", "peerToken", "alwaysFetchOnFullRefresh",
                    "refreshNow", "reconnect", "regenerateToken", "migrateLinkedDevices"]

    // Every check runs before any change, so a refused call can be corrected and retried safely.
    if (!settable.any { args.containsKey(it) }) {
        throw new IllegalArgumentException(
            "Provide at least one field to change: ${settable.join(', ')}. All are optional; pass only what changes. " +
            "Read the current config with hub_get_hub_mesh.")
    }
    ["enabled", "alwaysFetchOnFullRefresh", "confirm"].each { k ->
        if (args.containsKey(k) && !(args.get(k) instanceof Boolean)) {
            throw new IllegalArgumentException("${k} must be a boolean (true or false), got: ${args.get(k)}")
        }
    }
    ["refreshNow", "reconnect", "regenerateToken"].each { k ->
        if (args.containsKey(k) && args.get(k) != true) {
            throw new IllegalArgumentException(args.get(k) == false ?
                "${k}=false does nothing; omit it, or pass true to run it." :
                "${k} must be true when given, got: ${args.get(k)}")
        }
    }

    Integer interval = null
    if (args.containsKey("fullRefreshInterval")) {
        def raw = args.fullRefreshInterval
        if (raw instanceof Number) {
            // Leaves out a fractional value (300.7) and one that wraps under intValue().
            if (raw == raw.intValue()) interval = raw.intValue()
        } else if (raw != null) {
            def s = raw.toString().trim()
            if (s.isInteger()) interval = s.toInteger()
        }
        if (interval == null || interval < 0) {
            throw new IllegalArgumentException(
                "fullRefreshInterval must be a whole number of seconds (0 = never full-sync), got: ${args.fullRefreshInterval}")
        }
    }

    boolean hasPeerId = args.containsKey("peerHubId")
    boolean hasPeerToken = args.containsKey("peerToken")
    if (hasPeerId != hasPeerToken) {
        throw new IllegalArgumentException(
            "peerHubId and peerToken must be provided TOGETHER (they store one peer hub's mesh auth token). " +
            "Got only ${hasPeerId ? 'peerHubId' : 'peerToken'}.")
    }
    String peerHubId = args.peerHubId?.toString()?.trim()
    String peerToken = args.peerToken?.toString()?.trim()
    if (hasPeerId && (!peerHubId || !peerToken)) {
        throw new IllegalArgumentException(
            "peerHubId and peerToken must both be non-empty. Read peer hub ids from hub_get_hub_mesh hubList[].hubId.")
    }
    if (peerToken == _meshNoToken()) {
        throw new IllegalArgumentException("peerToken '${peerToken}' is what a hub without a mesh token answers, not a token. Nothing was changed. " +
            "Run hub_update_hub_mesh(regenerateToken=true, confirm=true) on the peer, read its token with hub_get_hub_mesh(includeToken=true), then retry.")
    }

    String modeHubId = args.modeHubId?.toString()?.trim()
    if (args.containsKey("modeHubId") && !modeHubId) {
        throw new IllegalArgumentException(
            "modeHubId must be a peer hubId from hub_get_hub_mesh hubList[].hubId, or 'none' to go back to local modes.")
    }

    Map migrate = null
    if (args.containsKey("migrateLinkedDevices")) {
        def m = args.migrateLinkedDevices
        if (!(m instanceof Map)) {
            throw new IllegalArgumentException(
                "migrateLinkedDevices must be an object {sourceHubId, targetHubId}, got: ${m}")
        }
        def unknown = m.keySet().collect { it.toString() } - ["sourceHubId", "targetHubId"]
        if (unknown) {
            throw new IllegalArgumentException(
                "migrateLinkedDevices has unknown key(s): ${unknown.join(', ')}. Accepted keys: sourceHubId, targetHubId.")
        }
        ["sourceHubId", "targetHubId"].each { k ->
            if (!(m.get(k) instanceof String) || !m.get(k).trim()) {
                throw new IllegalArgumentException(
                    "migrateLinkedDevices.${k} must be a non-empty string: an id from hub_get_hub_mesh " +
                    "${k == 'sourceHubId' ? 'migrationSourceHubs' : 'migrationDestinationHubs'}[].id.")
            }
        }
        migrate = [sourceHub: m.sourceHubId.trim(), targetHub: m.targetHubId.trim()]
    }
    if (args.regenerateToken || migrate) requireDestructiveConfirm(args.confirm)

    // The hub answers 200 for a hub id it does not know, so check each id against its own lists.
    boolean followPeer = modeHubId && modeHubId != "none"
    Map mesh = null
    if (followPeer || hasPeerId || migrate || args.refreshNow || args.reconnect || args.regenerateToken) {
        List why = []
        mesh = _meshJson(why)
        if (mesh == null) {
            return [success: false, applied: [],
                    error: "Could not read the hub's Hub Mesh data to check the request (${why.join()}); nothing was changed.".toString(),
                    note: "Retry shortly; the hub may be busy or restarting."]
        }
        // The hub answers ok to both while Hub Mesh is off, when there is nothing to sync or reconnect.
        if ((args.refreshNow || args.reconnect) && mesh.hubMeshEnabled == false) {
            throw new IllegalArgumentException("refreshNow and reconnect cannot run while Hub Mesh is off. Nothing was changed. " +
                "Turn it on with enabled=true on its own, reboot the hub, then retry.")
        }
        def known = { String field, String id, String listKey, String idKey ->
            def row = mesh.get(listKey).find { it.get(idKey)?.toString() == id }
            if (row) return row
            throw new IllegalArgumentException("${field} '${id}' is not in this hub's ${listKey}. Nothing was changed. " +
                "Known ids: ${mesh.get(listKey).collect { it.get(idKey) }.join(', ') ?: 'none'}. See hub_get_hub_mesh.")
        }
        if (followPeer) known("modeHubId", modeHubId, "hubList", "hubId")
        if (hasPeerId) known("peerHubId", peerHubId, "hubList", "hubId")
        if (migrate) {
            known("sourceHubId", migrate.sourceHub, "migrationSourceHubs", "id")
            known("targetHubId", migrate.targetHub, "migrationDestinationHubs", "id")
        }
    }

    // The steps run in order; `run` makes the hub calls and returns the problem text, empty or null when
    // the step worked; a step without `run` is a plain GET of `path`.
    def steps = []
    String adjusted = ""
    if (args.containsKey("enabled")) {
        steps << [key: "enabled", what: "${args.enabled ? 'enable' : 'disable'} Hub Mesh",
                  path: args.enabled ? "/hub/advanced/enableHubMesh" : "/hub/advanced/disableHubMesh",
                  hint: "If it did change, it needs a hub reboot (hub_reboot) to take effect."]
    }
    if (interval != null) {
        steps << [key: "fullRefreshInterval", what: "set the Hub Mesh full-refresh interval",
                  run: {
            hubInternalGet("/device/setHubMeshFullRefreshInterval/${interval}".toString())
            def stored = _meshJson()?.fullRefreshInterval
            if (stored == null) return "the hub answered, but the interval could not be read back, so it may have changed"
            if (stored != interval) adjusted = " The hub stored a fullRefreshInterval of ${stored} seconds, not ${interval}."
            return null
        }]
    }
    if (args.containsKey("alwaysFetchOnFullRefresh")) {
        String verb = args.alwaysFetchOnFullRefresh ? "enable" : "disable"
        steps << [key: "alwaysFetchOnFullRefresh", what: "${verb} always fetch on full refresh",
                  run: {
            hubInternalGet("/hub/advanced/${verb}HubMeshAlwaysFetchOnFullRefresh".toString())
            Boolean now = _meshAlwaysFetch()
            if (now == null) return "the hub answered, but the setting could not be read back, so it may have changed"
            return now == args.alwaysFetchOnFullRefresh ? null : "the hub answered, but the setting did not change"
        }]
    }
    if (modeHubId) {
        steps << [key: "modeHubId", what: "set the mode-following hub",
                  path: "/device/followModes/${modeHubId}"]
    }
    if (hasPeerId) {
        steps << [key: "peerToken", what: "store the peer hub's mesh token",
                  hint: "The store is unconfirmed: on this hub, check the warning in that peer's hub_get_hub_mesh hubList[] row, and that " +
                        "the token came from the peer's own hub_get_hub_mesh(includeToken=true).",
                  run: {
            def res = hubInternalPostJson("/device/setHubMeshToken", groovy.json.JsonOutput.toJson(
                [hubId: peerHubId, token: peerToken]))
            // The endpoint answers 200 {} on success; anything else leaves the store unconfirmed.
            if (res == [:]) return null
            String got = res == null ? 'empty' : res instanceof Map && res._unparseable ? 'not JSON' : res.toString()
            return "the hub did not confirm the store (response: ${got})".toString()
        }]
    }
    if (args.refreshNow) steps << [key: "refreshNow", what: "start a Hub Mesh full sync", path: "/device/hubMeshFullRefreshNow"]
    if (args.reconnect) steps << [key: "reconnect", what: "reconnect the Hub Mesh links", path: "/device/hubMeshReconnect"]
    if (migrate) {
        steps << [key: "migrateLinkedDevices", what: "migrate the linked devices",
                  // The hub answers an empty body on success and its own error text otherwise.
                  run: { hubInternalGet("/device/migrateAllLinkedDevices", migrate)?.toString()?.trim() }]
    }
    if (args.regenerateToken) {
        steps << [key: "regenerateToken", what: "regenerate this hub's mesh token",
                  hint: "If the token did change, every peer holding the old one has lost access. Do not regenerate again to check: read the current token with hub_get_hub_mesh(includeToken=true) and store it on each peer.",
                  run: {
            hubInternalGet("/device/generateHubMeshToken")
            def token = _meshJson()?.hubMeshToken
            if (!token) return "the hub answered, but the token could not be read back"
            return token == mesh.hubMeshToken ? "the hub answered, but the token did not change" : null
        }]
    }

    // The steps run in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def applied = []
        for (step in steps) {
            String problem = null
            Exception thrown = null
            try {
                if (step.run) problem = step.run.call()
                else hubInternalGet(step.path.toString())
            } catch (Exception e) {
                thrown = e
                problem = _hubErrorMessage(e)
            }
            if (problem) {
                String error = "Failed to ${step.what}: ${problem.take(300)}"
                mcpLogError("hub-admin", "hub_update_hub_mesh: ${error}", thrown)
                return [success: false, error: error, applied: applied,
                        note: (applied ? "Already applied: ${applied.join(', ')}. " : "") +
                              (thrown && !_hubRefused(thrown) ? "This step is unconfirmed: a timeout can fire after the hub made the change. " : "") +
                              "Later steps were not attempted. Read the current state with hub_get_hub_mesh before retrying." +
                              (step.hint ? " ${step.hint}" : "") + adjusted + _meshFollowUp(applied)]
            }
            applied << step.key
        }

        // These three read the new value back; the other replies carry none.
        List unproven = applied - ["fullRefreshInterval", "alwaysFetchOnFullRefresh", "regenerateToken"]
        return [success: true, applied: applied,
                note: ((unproven ? "The hub accepted ${unproven.join(', ')}, which does not prove a setting changed: " +
                      "read the current values back with hub_get_hub_mesh." : "Read back from the hub.") + adjusted + _meshFollowUp(applied)).toString()]
    }.call(null)
}

def toolGetModes() {
    def currentMode = location.mode
    def modes = location.modes?.collect { [id: it.id.toString(), name: it.name] }
    def modeManager = null
    // Enrich with per-mode icon + Mode Manager state from the HTTP surface (the SDK exposes
    // neither). Best-effort: fall back to the SDK list if /modes/json can't be read.
    try {
        def raw = hubInternalGet("/modes/json")
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (parsed instanceof Map) {
            if (parsed.modes instanceof List) {
                modes = parsed.modes.collect { [id: it?.id?.toString(), name: it?.name, icon: it?.icon] }
            }
            // Only surface modeManager when the payload actually carries it -- a Map that lacks the
            // manager keys (an error envelope, or a firmware shape change) must NOT yield an all-null
            // block that masks the read as "manager unset".
            if (parsed.containsKey("selectedModeManager") || parsed.containsKey("modeManagerAppId")) {
                modeManager = [selected: parsed.selectedModeManager, appId: parsed.modeManagerAppId?.toString(),
                               easyModeManagerAppId: parsed.easyModeManagerAppId?.toString()]
                // The Integrated/built-in Mode Manager's per-mode conditions live at a separate endpoint
                // that's independent of which manager is selected (returns {} when none are set). Read it
                // best-effort so callers see the current automation conditions.
                try {
                    def craw = hubInternalGet("/modes/easyModeManager/json")
                    if (craw) modeManager.easyConditions = new groovy.json.JsonSlurper().parseText(craw)
                } catch (Exception ce) {
                    mcpLog("debug", "modes", "Integrated Mode Manager conditions unreadable (omitted from modeManager): ${ce.message}")
                }
            }
        }
    } catch (Exception e) {
        mcpLog("warn", "modes", "Could not read /modes/json (using SDK mode list): ${e.message}")
    }
    def result = [currentMode: currentMode, modes: modes]
    if (modeManager != null) result.modeManager = modeManager
    return result
}

// The mode with this id, else the one with this name: a mode can be named like another mode's id. Null if neither.
private _findMode(idOrName) {
    def s = idOrName?.toString()?.trim()
    if (!s) return null
    return location.modes?.find { it?.id?.toString() == s } ?: location.modes?.find { it?.name?.equalsIgnoreCase(s) }
}

def toolManageMode(args) {
    def action = args?.action?.toString()?.trim()?.toLowerCase()
    if (!action) throw new IllegalArgumentException("action is required: one of create, rename, delete, activate")
    switch (action) {
        case "create":
            def name = args?.name?.toString()?.trim()
            if (!name) throw new IllegalArgumentException("name is required to create a mode")
            def body = args?.icon ? [name: name, icon: args.icon.toString()] : [name: name]
            def oldIds = location.modes?.collect { it?.id?.toString() } ?: []
            def created = _modeWrite("create", body, name)
            // The hub's answer carries no id; the location's own mode list does, with no extra request.
            if (created.success == true) {
                // Not an id from before the create: the hub accepts a second mode of the same name.
                def newId = location.modes?.find { it?.name?.equalsIgnoreCase(name) && !oldIds.contains(it?.id?.toString()) }?.id
                if (newId != null) { created.modeId = newId.toString(); created.name = name }
                else created.note = "Created; its id was not in this request's mode list yet -- read it with hub_list_modes."
            }
            return created
        case "rename":
            def name = args?.name?.toString()?.trim()
            def mode = _findMode(args?.mode)
            if (!name) throw new IllegalArgumentException("name (the new mode name) is required to rename a mode")
            if (mode?.id == null) throw new IllegalArgumentException("mode not found: '${args?.mode}'. Pass a mode id or current name (from hub_list_modes).")
            def body = args?.icon ? [id: mode.id, name: name, icon: args.icon.toString()] : [id: mode.id, name: name]
            // The log names the mode as it was before the rename.
            return _modeWrite("rename", body, (mode.name ?: mode.id).toString(), mode.id)
        case "delete":
            def mode = _findMode(args?.mode)
            if (mode?.id == null) throw new IllegalArgumentException("mode not found: '${args?.mode}'. Pass a mode id or name (from hub_list_modes).")
            requireDestructiveConfirm(args.confirm)
            return _modeDelete(mode.id, (mode.name ?: mode.id).toString())
        case "activate":
            return _modeActivate(args?.mode?.toString()?.trim())
        default:
            throw new IllegalArgumentException("Unknown action '${action}'. Valid: create, rename, delete, activate.")
    }
}

private _modePost(String path, Map body) {
    return hubInternalPostJson(path, groovy.json.JsonOutput.toJson(body))
}

// A form page's mode selector lists every mode, so kept pages go unless the hub refused the write.
private _modeWrite(String op, Map body, String name, Object id = null) {
    def parsed = null
    try { parsed = op == "create" ? _modePost("/modes/jsonCreate", body) : _modePost("/modes/jsonUpdate", body) }
    catch (Exception e) { parsed = _modeThrown(op, name, e) }
    if (!_modeRefused(parsed)) _nfForgetAllApps(name, 'mode', id)
    return _modeWriteResult(op, parsed)
}

// A mode call that threw, in the shape of the hub's own answer: a 4xx is a refusal, anything else may have landed.
private Map _modeThrown(String op, String name, Exception e) {
    mcpLogError("modes", "${op} mode '${name}' failed", e)
    return [message: "Mode ${op} failed: ${_hubErrorMessage(e)}"] + (_hubRefused(e) ? [success: false] : [:])
}

private boolean _modeRefused(parsed) { parsed instanceof Map && parsed.success == false }

private _modeWriteResult(String op, parsed) {
    if (parsed instanceof Map && parsed.success == true) {
        // Don't re-read the full mode list here -- that's an extra /modes/json round-trip per write,
        // and each extra hub call adds to the busy time the per-app load limiter compares against
        // uptime x its threshold. The caller reads via hub_list_modes when it needs the updated list.
        return [success: true, action: op, note: "Read the updated mode list with hub_list_modes."]
    }
    def err = (parsed instanceof Map) ? (parsed.message ?: parsed.error) : null
    return [success: false, action: op, error: err ?: "/modes/${op == 'create' ? 'jsonCreate' : 'jsonUpdate'} did not report success",
            note: _modeRefused(parsed) ? "Verify the mode name/id and Hub Security credentials; read current modes with hub_list_modes. Nothing was changed."
                : "The ${op} may or may not have landed: read the modes with hub_list_modes before trying again."]
}

private _modeDelete(modeId, String name) {
    def raw = null
    def parsed = null
    try {
        raw = hubInternalGet("/modes/jsonDelete/${java.net.URLEncoder.encode(modeId.toString(), 'UTF-8')}")
        try { parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null } catch (Exception ignore) { }
    } catch (Exception e) { parsed = _modeThrown("delete", name, e) }
    if (!_modeRefused(parsed)) _nfForgetAllApps(name, 'mode', modeId)
    if (parsed instanceof Map && parsed.success == true) {
        return [success: true, action: "delete", deletedModeId: modeId.toString(),
                note: "Read the updated mode list with hub_list_modes."]
    }
    def err = (parsed instanceof Map) ? (parsed.message ?: parsed.error) : null
    return [success: false, action: "delete", error: err ?: "/modes/jsonDelete did not report success", response: raw?.take(300),
            note: _modeRefused(parsed) ? "Verify the mode name/id and Hub Security credentials; read current modes with hub_list_modes. Nothing was deleted."
                : "The delete may or may not have landed: read the modes with hub_list_modes before trying again."]
}

private _modeActivate(String modeName) {
    if (!modeName) throw new IllegalArgumentException("mode (the id or name of the mode to activate) is required")
    def mode = _findMode(modeName)
    if (!mode) {
        def available = location.modes?.collect { it.name }
        throw new IllegalArgumentException("Mode '${modeName}' not found. Available: ${available}")
    }
    // The hub activates by name, also from its own Modes page, and takes the first mode with that name.
    if (mode.id?.toString() == modeName && location.modes.count { it.name == mode.name } > 1) {
        throw new IllegalArgumentException("Mode ${modeName} shares the name '${mode.name}' with another mode, and the hub can only activate by name. Nothing was changed. Rename one of them, then retry.")
    }
    def previousMode = location.mode
    location.setMode(mode.name)
    return [success: true, action: "activate", previousMode: previousMode, newMode: mode.name,
            note: "Verify the active mode with hub_list_modes (setMode is a fire-and-return SDK call)."]
}

def toolSetModeManager(args) {
    def manager = args?.manager?.toString()?.trim()?.toLowerCase()
    def conditions = args?.conditions
    if (!manager && conditions == null) {
        throw new IllegalArgumentException("Pass 'manager' (builtIn|legacy|app) and/or 'conditions' (Integrated Mode Manager per-mode conditions, from hub_list_modes.modeManager.easyConditions).")
    }
    def result = [success: true]
    if (manager) {
        def wireByKey = [builtin: "builtIn", legacy: "legacy", app: "app"]
        def wire = wireByKey.get(manager)
        if (!wire) throw new IllegalArgumentException("manager must be one of builtIn, legacy, app")
        try {
            def raw = hubInternalGet("/modes/setModeManager/${wire}")
            def parsed = null
            try { parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null } catch (Exception ignore) { }
            result.manager = wire
            if (!(parsed instanceof Map && parsed.success == true)) {
                result.success = false
                result.error = (parsed instanceof Map ? (parsed.message ?: parsed.error) : null) ?: "/modes/setModeManager did not report success"
            }
        } catch (Exception e) {
            mcpLogError("modes", "setModeManager ${wire} failed", e)
            return [success: false, error: "Set mode manager failed: ${e.message}", note: "Verify Hub Security credentials."]
        }
    }
    // If a manager switch was requested and failed, don't apply conditions into whatever manager is
    // still active -- that would be a confusing partial apply.
    if (manager && result.success != true) {
        result.note = "Manager selection failed; conditions were not applied. Read state with hub_list_modes."
        return result
    }
    if (conditions != null) {
        try {
            def cres = hubInternalPostJson("/modes/easyModeManager/json", groovy.json.JsonOutput.toJson(conditions))
            if (cres instanceof Map && cres.success == true) {
                result.conditionsUpdated = true
            } else {
                result.success = false
                result.conditionsError = (cres instanceof Map ? (cres.message ?: cres.error) : null) ?: "Integrated Mode Manager conditions update did not report success"
            }
        } catch (Exception e) {
            mcpLogError("modes", "easyModeManager update failed", e)
            result.success = false
            result.conditionsError = "Integrated Mode Manager conditions update failed: ${e.message}"
        }
    }
    result.note = "Read current manager state + conditions with hub_list_modes (modeManager block)."
    return result
}

def toolGetHsmStatus() {
    def hsmStatus = location.hsmStatus
    def hsmAlerts = location.hsmAlert

    return [
        status: hsmStatus,
        // Interpret a null/empty status so callers don't see a bare null (HSM may
        // be disabled, or hasn't reported a status yet). Known values: disarmed,
        // armedAway, armedHome, armedNight.
        statusText: hsmStatus ?: "unknown — HSM may be disabled or has not reported a status yet",
        alert: hsmAlerts,
        // Renamed from the overloaded `modes`: these are the HSM ARM commands for
        // hub_set_hsm, NOT hub Day/Night/Away location modes (a separate concept).
        armCommands: ["disarm", "armAway", "armHome", "armNight"]
    ]
}

// READ the hub's current network configuration -- the `network` block hub_get_info(includeNetwork=true)
// folds in; hub_set_system_settings also reads it, to fill in the DNS values a call leaves out. Reads GET
// /hub2/networkConfiguration (the JSON the Settings -> Network page loads via
// reloadNetworkConfiguration()/processNetworkConfiguration(); field names RE'd from
// resources/hub2-source/vue-hub2-network-settings.min.js, see that folder's README endpoint inventory). SECURITY: the
// endpoint returns the joined WiFi SSID (wifiNetwork) but NEVER the password/psk, and this helper
// projects an explicit allowlist of fields -- a psk-like key would be dropped even if a future firmware
// added one. The current LAN address is deliberately omitted: hub_get_info already reports it as localIP.
// A degraded read returns the structured {success:false,error,note} block, never a throw.
private Map _readHubNetworkSettings() {
    // (a) HTTP round-trip: a throw here is an unreachable endpoint or a firmware lacking the
    // /hub2/networkConfiguration surface -- NOT a body that came back and failed to parse.
    String raw
    try {
        raw = hubInternalGet("/hub2/networkConfiguration")
    } catch (Exception e) {
        mcpLog("warn", "server", "/hub2/networkConfiguration request failed: ${e.message}")
        return [success: false,
                error: "Could not read network configuration (/hub2/networkConfiguration): ${e.message}",
                note: "The endpoint was unreachable; verify the hub responds. " +
                      "See hub_get_tool_guide(section='hub_admin_settings')."]
    }
    if (!raw?.trim()) {
        mcpLog("warn", "server", "/hub2/networkConfiguration returned an empty body")
        return [success: false,
                error: "The /hub2/networkConfiguration response was empty.",
                note: "The hub may be busy or mid-reboot; retry shortly. " +
                      "See hub_get_tool_guide(section='hub_admin_settings')."]
    }
    def parsed
    try {
        parsed = new groovy.json.JsonSlurper().parseText(raw)
    } catch (Exception e) {
        mcpLog("warn", "server", "/hub2/networkConfiguration body did not parse as JSON: ${e.message}")
        return [success: false,
                error: "The /hub2/networkConfiguration response did not parse as JSON: ${e.message}",
                note: "The hub returned a non-JSON body (transient error or a changed response shape); retry. " +
                      "See hub_get_tool_guide(section='hub_admin_settings')."]
    }
    if (!(parsed instanceof Map)) {
        mcpLog("warn", "server", "/hub2/networkConfiguration parsed to a non-object shape")
        return [success: false,
                error: "Unexpected /hub2/networkConfiguration response; it parsed as JSON but not as an object.",
                note: "The endpoint returned an unrecognized shape. See hub_get_tool_guide(section='hub_admin_settings')."]
    }
    // An empty or error object ({} or {success:false,...}) would otherwise project to success:true with
    // every field null and dnsList:[] -- indistinguishable from a real "no DNS". Require at least one
    // recognized network key before trusting the shape.
    def knownKeys = ["usingStaticIP", "lanAddr", "wlanAddr", "dnsServers", "staticIP", "staticGateway",
                     "staticSubnetMask", "staticNameServers", "dhcpNameServers", "useDNSFallover",
                     "lanAutoneg", "hasEthernet", "hasWiFi", "wifiNetwork", "wifiDriversInstalled",
                     "restartBonjourOnSchedule", "hubVersion"]
    if (!knownKeys.any { parsed.containsKey(it) }) {
        mcpLog("warn", "server", "/hub2/networkConfiguration had none of the expected network keys")
        return [success: false,
                error: "The /hub2/networkConfiguration response carried none of the expected network fields.",
                note: "The hub returned an empty or unexpected object (transient error or a changed response shape); retry. See hub_get_tool_guide(section='hub_admin_settings')."]
    }

    // Normalize a DNS list the hub may send as an array OR a comma/space-joined string into a clean list.
    def dnsList = { v ->
        if (v instanceof List) return v.collect { it?.toString() }.findAll { it }
        if (v instanceof String && v.trim()) return v.split(/[,\s]+/).findAll { it }.toList()
        return []
    }

    // usingStaticIP must be a real Boolean to decide the mode. A missing/null/non-Boolean value means
    // the hub did not report it -- report ipMode "unknown" rather than silently claiming "dhcp".
    def rawStatic = parsed.usingStaticIP
    String ipMode = (rawStatic instanceof Boolean) ? (rawStatic ? "static" : "dhcp") : "unknown"
    // EXPLICIT allowlist projection -- never a passthrough. The endpoint returns the SSID (wifiNetwork)
    // but no password; projecting a fixed field set guarantees no secret leaks even if firmware changes.
    return [
        success: true,
        ipMode: ipMode,
        currentWifiAddress: parsed.wlanAddr,
        activeDnsServers: dnsList(parsed.dnsServers),
        // Static-IP config (the hub reports the saved values whether or not static is the active mode).
        staticIp: parsed.staticIP,
        staticGateway: parsed.staticGateway,
        staticSubnetMask: parsed.staticSubnetMask,
        staticNameServers: dnsList(parsed.staticNameServers),
        // DHCP config.
        dhcpNameServers: dnsList(parsed.dhcpNameServers),
        useDNSFallover: parsed.useDNSFallover,
        // Ethernet / WiFi (SSID only).
        ethernetAutoneg: parsed.lanAutoneg,
        hasEthernet: parsed.hasEthernet,
        hasWiFi: parsed.hasWiFi,
        wifiSsid: parsed.wifiNetwork,
        wifiDriversInstalled: parsed.wifiDriversInstalled,
        restartBonjourOnSchedule: parsed.restartBonjourOnSchedule,
        hubVersion: parsed.hubVersion,
        note: "The Wi-Fi password is never returned (wifiSsid only). The current LAN address is reported as localIP on hub_get_info. Change these with hub_set_system_settings(network:...). " +
              "See hub_get_tool_guide(section='hub_admin_settings')."
    ]
}

def toolSetHsm(armCommand) {
    def validCommands = ["armAway", "armHome", "armNight", "disarm"]
    if (!validCommands.contains(armCommand)) {
        throw new IllegalArgumentException("Invalid HSM arm command: ${armCommand}. Valid commands: ${validCommands}")
    }

    // Capture current status BEFORE sending the change event
    def previousStatus = location.hsmStatus ?: "unknown"
    sendLocationEvent(name: "hsmSetArm", value: armCommand)

    return [
        success: true,
        previousStatus: previousStatus,
        newMode: armCommand
    ]
}

// hub_create_backup (toolCreateHubBackup) + backupResponseSink moved to McpItemBackupsLib
// (issue #259 item #1: the whole hub-DB backup domain — create/list/restore/delete/schedule/upload
// — is consolidated there under the hub_manage_backup gateway).

def toolRebootHub(args) {
    // A non-boolean option would reboot without it, so it is refused before the reboot.
    _requireBooleanOptions(args, ["rebuildDatabase", "purgeLogs"])
    requireDestructiveConfirm(args.confirm)

    boolean rebuildDatabase = args.rebuildDatabase == true
    boolean purgeLogs = args.purgeLogs == true
    mcpLog("warn", "hub-admin", "Hub reboot initiated by MCP${rebuildDatabase ? ' with database rebuild' : ''}${purgeLogs ? ' with past-log purge' : ''}")

    try {
        _hubReboot(rebuildDatabase, purgeLogs)
        Map out = [
            success: true,
            message: "Hub reboot initiated. The hub will be unreachable for 1-3 minutes.",
            lastBackup: formatTimestamp(state.lastBackupTimestamp),
            warning: "All automations and device communications will stop during reboot. The hub will restart automatically."
        ]
        if (rebuildDatabase) out.rebuildDatabase = true
        if (purgeLogs) out.purgeLogs = true
        return out
    } catch (Exception e) {
        mcpLogError("hub-admin", "Hub reboot failed", e)
        return [
            success: false,
            error: "Reboot failed: ${e.message}",
            note: "If the request reached the hub it may already be restarting: wait 3 minutes and check hub_get_info before trying again. Otherwise reboot from the Hubitat web UI at Settings → Reboot Hub."
        ]
    }
}

// The hub's Reboot dialog request; its two advanced options ride in the JSON body.
def _hubReboot(boolean rebuildDatabase, boolean purgeLogs) {
    return _hubRequest('POST', '/hub/reboot', [body: groovy.json.JsonOutput.toJson([rebuildDatabase: rebuildDatabase, purgeLogs: purgeLogs]),
                                               requestContentType: "application/json", timeout: 30, returnShape: 'text'])
}

def toolShutdownHub(args) {
    requireDestructiveConfirm(args.confirm)

    mcpLog("warn", "hub-admin", "Hub SHUTDOWN initiated by MCP -- hub will NOT restart automatically")

    try {
        hubInternalPost("/hub/shutdown")
        return [
            success: true,
            message: "Hub shutdown initiated. The hub will power off and will NOT restart automatically.",
            lastBackup: formatTimestamp(state.lastBackupTimestamp),
            warning: "The hub is powering down. To restart, you must physically unplug and replug the hub power cable. ALL smart home functionality will stop until the hub is manually restarted."
        ]
    } catch (Exception e) {
        mcpLogError("hub-admin", "Hub shutdown failed", e)
        return [
            success: false,
            error: "Shutdown failed: ${e.message}",
            note: "If the request reached the hub it may already be shutting down: check whether hub_get_info still answers. If it does, shut the hub down from the Hubitat web UI (Settings > Shutdown) instead."
        ]
    }
}

def isNewerVersion(String remote, String local) {
    // Null guard: callers may pass null when the remote manifest fetch
    // returns no version field. Treat as "not newer" so update prompts
    // are suppressed rather than NPE-crashing the version-check path.
    if (remote == null || local == null) return false
    // Strict semver only. Non-numeric or suffixed versions (e.g., "0.10.0-rc1",
    // "v0.10.0", whitespace) would otherwise throw NumberFormatException inside
    // the tokenize/collect below -- caught but silently returning false, which
    // means users stop getting update prompts without knowing why.
    def semverPattern = ~/^\d+\.\d+\.\d+$/
    if (!(remote ==~ semverPattern)) {
        mcpLog("warn", "server", "Remote version not strict semver: '${remote}' -- skipping comparison")
        return false
    }
    if (!(local ==~ semverPattern)) {
        mcpLog("warn", "server", "Local version not strict semver: '${local}' -- skipping comparison")
        return false
    }
    try {
        def remoteParts = remote.tokenize('.').collect { it as int }
        def localParts = local.tokenize('.').collect { it as int }
        def maxLen = Math.max(remoteParts.size(), localParts.size())
        for (int i = 0; i < maxLen; i++) {
            def r = i < remoteParts.size() ? remoteParts[i] : 0
            def l = i < localParts.size() ? localParts[i] : 0
            if (r > l) return true
            if (r < l) return false
        }
        return false
    } catch (Exception e) {
        mcpLog("warn", "server", "Version comparison failed: ${e.message}")
        return false
    }
}

// Derived LIVE from the last-checked latestVersion vs the version installed NOW, so a stored flag
// can't go stale after an upgrade (a boolean stays true until the next async check overwrites it, so
// a hub already on the newest release would read "update available: <older>"). isNewerVersion
// null-guards and rejects non-semver, so the "check in progress" sentinel compares as not-newer.
def appUpdateAvailable() {
    return isNewerVersion(_latestKnownVersion(), currentVersion())
}

def _latestKnownVersion() {
    String appKey = _stateOwnerKey()
    synchronized (LATEST_VERSION_SEEN) {
        if (LATEST_VERSION_SEEN.containsKey(appKey)) return LATEST_VERSION_SEEN.get(appKey)
    }
    def latest = state.updateCheck?.latestVersion
    // A response handled since the state read above wins over this possibly older snapshot.
    synchronized (LATEST_VERSION_SEEN) {
        if (!LATEST_VERSION_SEEN.containsKey(appKey)) LATEST_VERSION_SEEN.put(appKey, latest)
        return LATEST_VERSION_SEEN.get(appKey)
    }
}

def checkForUpdate() {
    try {
        // Skip if checked within last 24 hours (unless forced)
        if (state.updateCheck?.checkedAt) {
            def msSinceCheck = now() - state.updateCheck.checkedAt
            if (msSinceCheck < 24 * 60 * 60 * 1000) {
                def hoursSinceCheck = (int)(msSinceCheck / (1000 * 60 * 60))
                mcpLog("debug", "server", "Version check skipped - last checked ${hoursSinceCheck} hours ago")
                return
            }
        }
        doUpdateCheck()
    } catch (Exception e) {
        mcpLog("warn", "server", "Version update check failed: ${e.message}")
    }
}

// Returns true when the async request was scheduled, false when asynchttpGet threw before scheduling
// it -- the boolean lets a caller surface an honest checkInProgress rather than claim a refresh that
// isn't actually pending.
def doUpdateCheck() {
    try {
        def params = [
            uri: "https://raw.githubusercontent.com/kingpanther13/Hubitat-local-MCP-server/main/packageManifest.json",
            contentType: "application/json",
            timeout: 30
        ]
        asynchttpGet("handleUpdateCheckResponse", params)
        return true
    } catch (Exception e) {
        mcpLog("warn", "server", "Failed to initiate version check: ${e.message}")
        return false
    }
}

def handleUpdateCheckResponse(resp, data) {
    try {
        if (resp.status != 200) {
            mcpLog("warn", "server", "Version check HTTP error: ${resp.status}")
            // Merge checkedAt + lastError onto the existing record (do NOT replace it)
            // so the first-install gate in initialize() flips and the 24h guard engages
            // even when the check never succeeds (e.g. a hub that can't reach GitHub),
            // WITHOUT clobbering a previously-known latestVersion -- a transient failure
            // must not silently drop an already-surfaced update banner.
            state.updateCheck = (state.updateCheck ?: [:]) + [checkedAt: now(), lastError: "http ${resp.status}"]
            return
        }
        def json = new groovy.json.JsonSlurper().parseText(resp.data)
        def latestVersion = json.version
        if (!latestVersion) {
            mcpLog("warn", "server", "Version check: no version field in response")
            state.updateCheck = (state.updateCheck ?: [:]) + [checkedAt: now(), lastError: "no version field"]
            return
        }
        def installed = currentVersion()
        // Store only the raw inputs; "is an update available" is derived live at read time
        // (appUpdateAvailable) so a stored flag can't survive an upgrade and read as stale.
        def updateAvailable = isNewerVersion(latestVersion, installed)
        state.updateCheck = [
            latestVersion: latestVersion,
            checkedAt: now()
        ]
        synchronized (LATEST_VERSION_SEEN) { LATEST_VERSION_SEEN.put(_stateOwnerKey(), latestVersion) }
        if (updateAvailable) {
            log.info "MCP Rule Server update available: v${latestVersion} (installed: v${installed})"
        } else {
            mcpLog("debug", "server", "MCP Rule Server is up to date (v${installed})")
        }
    } catch (Exception e) {
        mcpLog("warn", "server", "Version check response parsing failed: ${e.message}")
        state.updateCheck = (state.updateCheck ?: [:]) + [checkedAt: now(), lastError: e.message]
    }
}

// hub_update_firmware: install the hub's pending platform update the way its Settings page does:
// read whether the hub can update, then the cloud check, then GET /hub/cloud/updatePlatform for that version
// on this hub only (allHubs=false). The hub downloads, installs and reboots itself. Install progress is
// hub_get_info(includeUpdateStatus=true).
def toolUpdateFirmware(args) {
    args = args ?: [:]
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (args.containsKey("version") && !(args.version instanceof String && args.version.trim())) {
            throw new IllegalArgumentException("version must be a firmware version string, e.g. '2.5.3.150' (hub_get_info platformUpdate.availableVersion), got: ${args.version}")
        }
        requireDestructiveConfirm(args.confirm)
        String nothingSent = "Nothing was sent to the hub."

        Map storage
        try { storage = _firmwareRead("/hub/cloud/firmwareStorage") } catch (Exception e) {
            mcpLogError("hub-admin", "Firmware storage read failed", e)
            return [success: false, error: "Could not read whether the hub can update (/hub/cloud/firmwareStorage): ${e.message}",
                    note: "${nothingSent} Retry in a minute, or update from the hub UI (Settings > Check for Updates)."]
        }
        if (storage?.busy == true) {
            return [success: false, error: "The hub says a firmware update is already in progress.",
                    note: "${nothingSent} Follow it with hub_get_info(includeUpdateStatus=true); the hub restarts on its own when it finishes."]
        }
        if (storage?.canUpdate != true) {
            return [success: false, error: storage?.canUpdate == false ? "The hub says it cannot install an update now${storage.lowSpace == true ? ': its disk space is low' : ''}." :
                        "The hub's reply did not say whether it can update.",
                    note: "${nothingSent} Check the firmware storage in the hub UI (Settings > Check for Updates), then retry."]
        }

        def check = null
        try { check = _parseFirmwareCheck(hubInternalGet("/hub/cloud/checkForUpdate", null, 60)) } catch (Exception e) {
            mcpLogError("hub-admin", "Firmware update check failed", e)
            return [success: false, error: "The hub's update check (/hub/cloud/checkForUpdate) failed: ${e.message}",
                    note: "${nothingSent} The check reaches Hubitat's cloud; confirm the hub has internet access and retry."]
        }
        if (check.parseError) return [success: false, error: check.parseError, note: "${nothingSent} Retry, or update from the hub UI (Settings > Check for Updates)."]
        def version = check.version?.toString()
        if (check.status != "UPDATE_AVAILABLE" || !version) {
            boolean none = check.status == "NO_UPDATE_AVAILABLE"
            return [success: false, check: check,
                    error: none ? "No firmware update is pending (the hub's check answered NO_UPDATE_AVAILABLE)." :
                        "The hub's update check gave no usable answer (status ${check.status ?: 'missing'}), so whether an update is pending is unknown.",
                    note: nothingSent + (none ? " The hub gives this answer without internet access too." : " Retry in a minute, or check from the hub UI (Settings > Check for Updates).")]
        }
        if (check.upgrade == false || check.upgrade == "false") {
            return [success: false, error: "The version the hub is offered (${version}) is not newer than the running firmware; a downgrade is not installed by this tool.", check: check,
                    note: "${nothingSent} Install a downgrade from the hub UI (Settings > Check for Updates) if it is really wanted."]
        }
        if (!(check.upgrade == true || check.upgrade == "true")) {
            return [success: false, error: "The hub's update check did not say whether ${version} is newer than the running firmware.", check: check,
                    note: "${nothingSent} Install it from the hub UI (Settings > Check for Updates)."]
        }
        if (args.version && args.version.trim() != version) {
            return [success: false, error: "The pending update is ${version}, not the requested ${args.version.trim()}.", check: check,
                    note: "${nothingSent} Confirm the version with the user, then call again with version '${version}' or without version."]
        }

        mcpLog("warn", "hub-admin", "Hub firmware update to ${version} initiated by MCP (install + self-reboot)")
        def reply = null
        try {
            def raw = hubInternalGet("/hub/cloud/updatePlatform", [allHubs: "false", purgeLogs: "false", version: version], 60)
            try { reply = raw ? new groovy.json.JsonSlurper().parseText(raw) : null } catch (Exception ignored) { }
        } catch (Exception e) {
            mcpLogError("hub-admin", "Hub firmware update failed", e)
            return [success: false, error: "The update request (/hub/cloud/updatePlatform) failed: ${_hubErrorMessage(e)}",
                    note: "If it reached the hub the install may have started: check hub_get_info(includeUpdateStatus=true) before calling again."]
        }
        if (!(reply instanceof Map)) {
            mcpLog("error", "hub-admin", "/hub/cloud/updatePlatform did not answer with a JSON object")
            return [success: false, error: "The hub's reply to the update request could not be read; the install of ${version} may have started.",
                    note: "Check hub_get_info(includeUpdateStatus=true) before calling again."]
        }
        if (!(reply.success == true || reply.success == "true")) {
            def hubSays = reply.message ?: reply.error
            return [success: false, error: "The hub did not accept the update to ${version}${hubSays ? ': ' + hubSays : '.'}",
                    note: "Check hub_get_info(includeUpdateStatus=true); if no install is running, update from the hub UI (Settings > Check for Updates)."]
        }
        def out = [
            success: true,
            message: "Firmware ${version} is downloading and installing; the hub then reboots itself (5-10 minutes in all).",
            version: version,
            lastBackup: formatTimestamp(state.lastBackupTimestamp),
            warning: "All automations and device communications stop during the install and reboot.",
            note: "Follow progress with hub_get_info(includeUpdateStatus=true); once the hub is back, its firmwareVersion is ${version}."
        ]
        if (check.releaseNotesUrl) out.releaseNotesUrl = check.releaseNotesUrl
        if (check.containsKey("beta")) out.beta = check.beta
        return out
    }.call(null)
}

// Parse /hub/cloud/checkForUpdate: the cloud check's own fields {version, upgrade, status,
// releaseNotesUrl, beta, hubCount}. accountEmails (the owner's account email) is dropped so the
// owner's address never reaches a client. A reply that is not a JSON object is not returned, since
// it cannot be redacted.
private Map _parseFirmwareCheck(rawText) {
    try {
        def p = rawText ? new groovy.json.JsonSlurper().parseText(rawText) : null
        if (p instanceof Map) {
            def out = [:] + p
            out.remove("accountEmails")
            return out
        }
        return [parseError: "The update check did not answer with a JSON object."]
    } catch (Exception ignored) {
        return [parseError: "The update check's answer could not be parsed as JSON."]
    }
}

// The hub_get_tool_guide(section='hub_admin_settings') body, kept out of hub_admin_write: the JVM
// caps one string constant at 65,535 bytes.
private String _systemSettingsGuideSection() {
    return '''## Hub Info & System Settings

### hub_get_info

Read-only diagnostics tool. Beyond the default payload (model, firmware, uptime, memory, temperature, DB size, MCP stats, security/toggle settings), it always returns four extra fields and supports five optional `include*` flags (below). Use it for health checks, version lookups, or when triaging hub performance.

**Hardware identity (part of the default payload):**
- `model` — the hub HARDWARE model string (e.g. "C-7", "C-8 Pro"), read from /hub/details/json (hardwareVersion). Null if that read fails or hardwareVersion is missing or blank — never a placeholder.
- `platformHardwareId` — the raw internal platform id (e.g. "000D"). It is the same on different hub models, so it is NOT the model.

**After a reboot, and the self-deploy record:**
- Right after a reboot the hub can take a few minutes to answer its internal reads: `model` may be null, readings such as `freeMemoryKB` missing or "unavailable", and the first call may fail. When `uptimeSeconds` is under about 300, wait and read again.
- `lastSelfDeploy` (once one has run) — the last attempt to update this server's own code through its own tools (hub_update_package, hub_update_app on this app, hub_restore_backup), with `at` and `ageMs`. Check `success`/`error`; `status: "saving"` means the compile is still running or its outcome is not known yet, and `assumed: true` that the hub's answer was lost, so `success` is inferred until `confirmedVersion` appears or the source is read back. `outcomeUnknown: true` means the server stopped waiting without learning whether the save landed: read the source back before trying again. The previous record stays until the new attempt is recorded, so note `at` before an update and wait for a later one (hub_update_package: match its `requestId`). An update through Hubitat Package Manager or the hub UI is not recorded, so the record can be older than the running code; `mcpServerVersion` is the running version.

**Always returned (regardless of the flags below):**
- `platformUpdate` — the pending hub FIRMWARE/platform update (hub_update_firmware installs it); the running version is `firmwareVersion`. On firmware 2.5.2.129 and later, which dropped the pending-update flag, `available` comes from the hub's PLATFORM_UPDATE_AVAILABLE alert, or from the platform's latest-version check when that alert is absent or dismissed (true only when that version is newer than the running one); it is null when the hub data is unreadable or neither answers.
- `safeMode` — whether the hub is running in Safe Mode (from /hub2/hubData; absent if /hub2/hubData was unreadable).
- `activeAlerts` — the hub's own firing alerts, each with the hub's `key` and `message` (low memory, load, database size and others); [] when none fires, "unavailable" if the hub data was unreadable. `includeHealthAlerts=true` adds the details.
- `mcpClient` — the client that sent THIS request, derived from the request itself and never stored: under `client`, the name/version/title as this request declared them (all null when it declared none), `wrapper` (computed from that name and version) true when the name is a stdio-to-HTTP bridge rather than the host app, the protocol version and, on an `initialize` call, the version the client asked for, plus the era (modern/legacy) and the source (cloud/local). `client` is null when the request carried no message that could name one, and an `error` key is present instead when the read failed.

**On a per-client access token only:** `clientAccess` -- what this token may use: `client` (the name the hub owner gave it), `readEnabled`, `writeEnabled`, `localAccessEnabled`, `cloudAccessEnabled`, and `tools` (the tools it can call right now). `recentWrites` then lists only this token's writes. A call the token may not make is refused with a message that names the client and what blocks it, so an agent can ask the hub owner for that access instead of retrying. A client token cannot read or change the MCP Rule Server app itself, and access tokens are always masked in its results.

**Hub Details settings:** `ttsVoice`, `timeFormat` (`12`/`24`), `dateFormat` (`MDY`/`DMY`/`YMD`), and `mdnsName` (the hub's `<name>.local` LAN name) — the values `hub_set_system_settings` writes. Absent when /hub/details/json is unreadable. The Zigbee channel is in `hubData` and `hub_get_radio_details`.

**`mcpLogEntries`** counts the MCP log history only once it is loaded (`hub_get_logs(mode='mcp')` loads it); before that it is null.

**`includeUpdateStatus=true`** (default false): adds the firmware install progress under `platformUpdate.installStatus`, the hub's own `/hub/cloud/checkUpdateStatus` reply (`status` IDLE when no install runs; DOWNLOAD_IN_PROGRESS carries `percent`), or "unavailable". Use it to follow `hub_update_firmware`; it goes dark while the hub reboots. While the hub's `/hub/cloud/firmwareStorage` says no update is in progress (`busy` false), it also adds `platformUpdate.updateCheck`, the hub's own live cloud check that `hub_update_firmware` acts on (`status` UPDATE_AVAILABLE with `version`, `upgrade`, `beta` and `releaseNotesUrl`, or NO_UPDATE_AVAILABLE), or "unavailable" when it fails, takes over 5 seconds or the hub does not say whether it is busy; call again then, and if it repeats, check the hub's internet connection. A hub without internet can also answer NO_UPDATE_AVAILABLE. Once it answers, `available` and `availableVersion` follow it: true only for a version newer than the running one.

**`includeHealthAlerts=true`** (default false): returns the hub's full health-alerts block under `healthAlerts`: `active` lists the firing alerts (the alert item keys on firmware 2.5.2.129 and later, the alert flags before that), `items` (2.5.2.129+) gives each alert's `key`, `message`, `version` and `dismissible` flag, and `details` carries the hub's full alert data and messages, including `spammyDeviceDetails` (the devices behind a too-many-events alert) when the hub's alert feed is available. Covers radio offline, backup failures, low memory, DB bloat, weak mesh, and power-loss recovery. Dismiss a dismissible alert with hub_set_system_settings(dismissAlert={key, version}). `platformUpdate` and `safeMode` are returned regardless of this flag.

**`includeSubscriptions=true`** (default false): returns the hub's Hubitat subscriptions under `subscriptions`: one entry per service the hub lists, under the hub's own name (such as `hubProtect`, `remoteAdmin`, `cloudExtend`), each `{active, pendingCancellation, endsAt, trialAvailable}`, plus `fullLocalBackupSupported`, `hasAvailableTrial`, `loaded` and `updatedAt`.

**`includeAppUpdate=true`** (default false): also checks GitHub for a newer MCP (Rule) Server APP version, returned under `appUpdate`. The check is ASYNCHRONOUS — the first call may return `latestVersion: 'unknown (check in progress)'`; call again in a few seconds. This is DISTINCT from `platformUpdate` (the hub's own firmware). To INSTALL a pending hub firmware update, use hub_update_firmware.

**`includeNetwork=true`** (default false): attaches the hub's network config under `network` — the READ counterpart of `hub_set_system_settings(network:...)`, reading `/hub2/networkConfiguration`. Opt-in because it adds a round-trip. Fields:
- `ipMode` — `dhcp` or `static`, or `unknown` when the hub did not report `usingStaticIP` (missing/null/non-Boolean).
- `currentWifiAddress` — the hub's current Wi-Fi IP. (The current LAN address is NOT in this block — it is the top-level `localIP` field — so `network` does not duplicate it.)
- `activeDnsServers` — the DNS servers in effect now (list).
- `staticIp`, `staticGateway`, `staticSubnetMask`, `staticNameServers` — the SAVED static-IP config; reported whether or not static is the active mode.
- `dhcpNameServers`, `useDNSFallover` — the saved DHCP DNS overrides.
- `ethernetAutoneg` — the Ethernet mode by the hub's own name (`AUTONEG`, `FIXED_100` or `FIXED_10`), plus the `hasEthernet` / `hasWiFi` / `wifiDriversInstalled` capability flags.
- `wifiSsid` — the joined Wi-Fi SSID.
- `restartBonjourOnSchedule`, `hubVersion`.
- `accessLimit` — `{mode, entries, enabled}`: which LAN addresses may open the hub UI (`/hub/advanced/getLimitedAccessAddressesJson`).
- `uiSslEnabled` — whether the hub UI is served over HTTPS (`/hub/advanced/certificateJson`; only this flag, never the certificate or key).
- Each of the last two is `"unavailable"` when its read fails.

**SECURITY:** the Wi-Fi password is NEVER returned — only the SSID (`wifiSsid`). The `network` block is an explicit field allowlist, so a `psk`-like key is dropped even if a future firmware returns one. When the endpoint is unreadable, or its body is empty or not JSON, `network` is a structured `{success:false, error, note}` block, not a throw.

**Location and identity data:** the result holds the hub name, mdnsName (when readable), local IP, time zone, coordinates, zip code and hub data. With the Read master off the whole call is refused.

### hub_set_system_settings

Set hub-GLOBAL settings: hub name, time zone, location (latitude/longitude), zip code, temperature scale, TTS voice, time and date format, LAN (mDNS) name, admin-UI dark mode, the scheduled Bonjour restart, network config, which LAN addresses may open the hub UI, and whether the UI is served over HTTPS. All fields optional — pass only what changes.

**Write model:**
- `hubName`, `latitude`, `longitude`, `timeZone`, `zipCode`, `temperatureScale`, `ttsVoice`, `timeFormat`, `dateFormat` and `mdnsName` are written together via ONE endpoint that read-merges the current values, so omitted fields keep their current value. `timeZone` and `ttsVoice` are checked against the hub's own lists first; a bad value is refused with valid ones before anything is applied.
- `darkMode` and the network legs are each applied via SEPARATE setters. `darkMode` goes through `/hub/applyDarkMode` and has no read-back; read the network values with `hub_get_info(includeNetwork=true)`.
- `restartBonjour` (boolean) sets the Settings > Network page's scheduled Bonjour (mDNS) restart; read it back as `hub_get_info(includeNetwork=true)` `network.restartBonjourOnSchedule`. No confirm needed.
- `dismissAlert={key, version?}` dismisses one hub alert (firmware 2.5.2.129+, via `/hub/dismissAlert`). Take `key` and `version` (only when the item has one) from `hub_get_info(includeHealthAlerts=true)` `healthAlerts.items`; only items with `dismissible: true` can be dismissed. No confirm needed.
- `accessLimit={mode, entries}` sets which LAN addresses may open the hub UI (Settings > Network). `mode` is `unrestricted`, `addresses` or `subnets`; `entries` lists IP addresses, or subnets such as `192.168.1.0/24`, for the last two; IPv4 only, subnets /24 to /32. The hub refuses an unknown mode, a missing list or a malformed entry with its own message, but it accepts a list that leaves out the owner's browser and LAN clients: confirm the user's own address is covered first. The server's own calls to the hub keep working under any list, because they come from the hub itself; an MCP client reaching the hub over the LAN must itself be covered by the list. Read the current limit with `hub_get_info(includeNetwork=true)` `network.accessLimit`.
- `uiSsl` (boolean) serves the hub UI over HTTPS (true) or HTTP. The current value is read first and left alone when it already matches (reported in `alreadySet`). After a change, browsers and LAN clients must use the new scheme. A call made over the LAN may end in a redirect error instead of a result, because the hub changes scheme under it: read the value back at the new address before trying again. The hub's own certificate is self-signed, so a client that verifies certificates cannot use HTTPS on the LAN and is locked out. The cloud URL keeps working either way. Read it with `hub_get_info(includeNetwork=true)` `network.uiSslEnabled`; the certificate and private key are never returned.
- Order: location fields → `darkMode` → `restartBonjour` → `dismissAlert` → `network` → `accessLimit` → `uiSsl`, so the lock-out risks run last. A failed leg stops the call; `applied` lists what already took effect and the note names the legs not sent.
- Read back applied values with `hub_get_info`.
- Command retry is set per device (`hub_update_device` `retryEnabled`); the hub UI has no hub-wide switch.

**Safety gating:**
- Changing `timeZone` does not reboot the hub; its own settings page recommends a reboot afterwards (`hub_reboot`, 1-3 min downtime). Ask the user before rebooting.
- Any `network` change can DISCONNECT the hub. Made over the cloud, it can cut off that connection, possibly only after the next reboot (a DNS server that does not answer does this), and undoing it then takes LAN access to the hub. Ask the user whether they can reach the hub on its LAN first.
- `accessLimit` and `uiSsl` can cut browsers and LAN clients off the hub UI, an MCP client on the LAN included; the cloud URL keeps working.
- `timeZone`, `network`, `accessLimit` and `uiSsl` changes therefore require `confirm=true` plus a backup <24h. All other fields need only the Write master (no confirm). The `confirm` parameter (must be `true`) confirms a backup <24h exists and that the disruption is intended.

**Network config (`network` object):**
- All sub-fields optional; only the legs you provide are applied, in order — IP mode or DNS → Ethernet mode → WiFi — and the sequence is NOT atomic, so a mid-sequence failure leaves the earlier legs applied (see the `applied` array in the response).
- `ipMode='static'` requires `address` + `netmask` + `gateway` + `nameserver`.
- `ipMode='dhcp'` takes `nameserver` and `useDNSFallover` (the hub's well-known DNS services as a fallback); whichever is left out keeps its current value.
- An IP-mode change takes effect at the next reboot (`hub_reboot`); until then the hub answers on its current address, although `hub_get_info` already shows the new mode. Ask the user before rebooting.
- `nameserver` and/or `useDNSFallover` without `ipMode` change DNS only and leave the IP mode alone (applied as `network.dns`). The hub uses the fallback only with DHCP. `nameserver` sets the list of the mode the hub is in; what is left out keeps its current value.
- `nameserver` is one string, addresses separated by commas; `''` clears the DHCP list.
- `ethernetAutoneg` sets the Ethernet mode by the hub's own name: `AUTONEG`, `FIXED_100` or `FIXED_10`. The hub refuses any other value and lists the valid ones.
- When the hub refuses a change, the result is a failure with the hub's own text. `address`, `netmask` and `gateway` are refused without `ipMode='static'`, and `useDNSFallover` with it.
- `wifiSsid` (+ `wifiPassword`) joins a WiFi network.

**Parameter examples / formats:**
- `timeZone` — IANA time zone ID, e.g. `America/New_York`. The hub's settings page recommends a reboot afterwards. Requires `confirm=true` + a recent backup.
- `latitude` — decimal degrees, e.g. `40.7128`.
- `longitude` — decimal degrees, e.g. `-74.006`.
- `zipCode` — postal/zip code, e.g. `10001`.
- `temperatureScale` — `F` or `C`.
- `ttsVoice` — a voice id the hub offers (current one: `hub_get_info` `ttsVoice`).
- `timeFormat` — `12` or `24`; `dateFormat` — `MDY`, `DMY` or `YMD`.
- `hubName`, `mdnsName` — non-blank strings. The hub lowercases `mdnsName`, drops characters it does not accept (spaces, dots, underscores) and shortens a long one; the result's `note` names what it stored when that differs.'''
}

def _getAllToolDefinitions_partSystem() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        // System Tools
        [
            name: "hub_get_info",
            description: "Get hub diagnostics in one call: model, firmware, uptime, memory, temperature, DB size, MCP stats, the calling MCP client, and security/toggle settings. See hub_get_tool_guide(section='hub_admin_settings')[[FLAT_TRIM]] for the optional deep-dive flags[[/FLAT_TRIM]].",
            inputSchema: [
                type: "object",
                properties: [
                    identifyHub: [type: "boolean", description: "Blink the hub LED to identify it.", default: false],
                    includeHealthAlerts: [type: "boolean", description: "Include the full health-alerts block.", default: false],
                    includeAppUpdate: [type: "boolean", description: "Also check GitHub for a newer MCP Rule Server APP version, returned under appUpdate.[[FLAT_TRIM]] The check is async, so appUpdate reflects the prior completed check and carries checkInProgress; call again in a few seconds for the freshest result.[[/FLAT_TRIM]]", default: false],
                    includeSubscriptions: [type: "boolean", description: "[[FLAT_TRIM]]Include Hubitat subscription status under `subscriptions`.[[/FLAT_TRIM]]", default: false],
                    includeUpdateStatus: [type: "boolean", description: "Add firmware install progress and the hub's update check[[FLAT_TRIM]] (platformUpdate.installStatus, updateCheck)[[/FLAT_TRIM]].", default: false],
                    includeNetwork: [type: "boolean", description: "Include the hub's network config under `network`.[[FLAT_TRIM]] UI access limits (accessLimit), UI HTTPS (uiSslEnabled), IP mode, the saved static IP/gateway/subnet (reported whether or not static is the active mode; null on DHCP-only hubs), DNS, Ethernet mode and Wi-Fi SSID (never the Wi-Fi password); the read counterpart of hub_set_system_settings(network:...).[[/FLAT_TRIM]]", default: false]
                ]
            ]
        ],
        [
            name: "hub_list_modes",
            description: "List the hub's location modes (with the active one) + Mode Manager state.[[FLAT_TRIM]] Use it to get valid mode names + ids (hub-specific, e.g. Day/Night/Away) before activating/renaming/deleting a mode.[[/FLAT_TRIM]]",
            inputSchema: [type: "object", properties: [:]]
        ],
        [
            name: "hub_manage_mode",
            description: """⚠️ Create, rename, delete, or activate a hub location mode. A create, rename or delete drops every kept hub_set_rule / hub_set_native_app form page.[[FLAT_TRIM]] It does so even when its reply is lost, but not when the hub refuses it. Reopen a form in progress afterwards.[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", enum: ["create", "rename", "delete", "activate"], description: "Which mode operation to perform."],
                    name: [type: "string", description: "New mode name (create), or the new name (rename)."],
                    mode: [type: "string", description: "Target: id or name[[FLAT_TRIM]] (from hub_list_modes), for rename/delete/activate[[/FLAT_TRIM]]."],
                    icon: [type: "string", description: "OPTIONAL icon for create/rename, e.g. fa-moon."],
                    confirm: [type: "boolean", description: "REQUIRED for action=delete: true + a backup <24h (hub_create_backup).[[FLAT_TRIM]] Confirms that breaking mode references is intended.[[/FLAT_TRIM]]"],
                    args: [type: "object"]
                ],
                required: ["action"]
            ]
        ],
        [
            name: "hub_set_mode_manager",
            description: """Configure the hub's Mode Manager — select which manager runs and/or set its per-mode conditions.""",
            inputSchema: [
                type: "object",
                properties: [
                    manager: [type: "string", enum: ["builtIn", "legacy", "app"], description: "Which Mode Manager to activate."],
                    conditions: [type: "object", description: "OPTIONAL per-mode conditions keyed by mode id; REPLACES the whole set, so read-modify-write from hub_list_modes.[[FLAT_TRIM]] See hub_get_tool_guide(section='hub_admin_write_system').[[/FLAT_TRIM]]"],
                    args: [type: "object"]
                ]
            ]
        ],
        [
            name: "hub_get_hsm_status",
            description: "Get the current HSM (Hubitat Safety Monitor) armed status, any active alert, and the valid HSM arm commands.[[FLAT_TRIM]] See hub_get_tool_guide(section='hub_admin_write_system').[[/FLAT_TRIM]]",
            inputSchema: [type: "object", properties: [:]]
        ],
        [
            name: "hub_set_hsm",
            description: "Set Hubitat Safety Monitor (HSM) arm state. Always verify HSM changed after.",
            inputSchema: [
                type: "object",
                properties: [
                    armCommand: [type: "string", enum: ["armAway", "armHome", "armNight", "disarm"], description: "HSM arm command."],
                    args: [type: "object"]
                ],
                required: ["armCommand"]
            ]
        ],
        [
            name: "hub_set_system_settings",
            description: """Set hub-GLOBAL settings: hub name, time zone, location, zip code, temperature scale, TTS voice, time/date format, LAN name, dark mode, network config, UI access limits and HTTPS[[FLAT_TRIM]], Bonjour restart, and dismissing a hub alert[[/FLAT_TRIM]].[[FLAT_TRIM]] All optional — pass only what changes.[[/FLAT_TRIM]] See hub_get_tool_guide(section='hub_admin_settings')[[FLAT_TRIM]] for the per-field write model[[/FLAT_TRIM]].""",
            inputSchema: [
                type: "object",
                properties: [
                    hubName: [type: "string", description: "[[FLAT_TRIM]]New hub name.[[/FLAT_TRIM]]"],
                    timeZone: [type: "string", description: "IANA time zone ID, e.g. America/New_York.[[FLAT_TRIM]] The hub's settings page recommends a reboot afterwards.[[/FLAT_TRIM]]"],
                    latitude: [type: "number", description: "[[FLAT_TRIM]]Latitude in decimal degrees, e.g. 40.7128.[[/FLAT_TRIM]]"],
                    longitude: [type: "number", description: "[[FLAT_TRIM]]Longitude in decimal degrees, e.g. -74.006.[[/FLAT_TRIM]]"],
                    zipCode: [type: "string", description: "[[FLAT_TRIM]]Postal/zip code, e.g. 10001.[[/FLAT_TRIM]]"],
                    temperatureScale: [type: "string", enum: ["F", "C"], description: "[[FLAT_TRIM]]Temperature scale.[[/FLAT_TRIM]]"],
                    ttsVoice: [type: "string", description: "Text-to-speech voice id.[[FLAT_TRIM]] A bad id is refused with the valid ones.[[/FLAT_TRIM]]"],
                    timeFormat: [type: "string", enum: ["12", "24"]],
                    dateFormat: [type: "string", enum: ["MDY", "DMY", "YMD"]],
                    mdnsName: [type: "string", description: "LAN (mDNS) name.[[FLAT_TRIM]] The hub answers at <mdnsName>.local.[[/FLAT_TRIM]]"],
                    darkMode: [type: "boolean", description: "Hub admin UI dark mode[[FLAT_TRIM]] (true) or light (false)[[/FLAT_TRIM]]."],
                    dismissAlert: [type: "object", description: "[[FLAT_TRIM]]Dismiss a hub alert from healthAlerts.items.[[/FLAT_TRIM]]", properties: [
                        key: [type: "string", description: "[[FLAT_TRIM]]Alert key.[[/FLAT_TRIM]]"],
                        version: [type: "string", description: "[[FLAT_TRIM]]Alert version, when it has one.[[/FLAT_TRIM]]"]
                    ]],
                    network: [type: "object", description: "⚠️ Hub network config — can DISCONNECT the hub; needs confirm=true + a backup <24h.", properties: [
                        ipMode: [type: "string", enum: ["dhcp", "static"], description: "[[FLAT_TRIM]]IP mode.[[/FLAT_TRIM]]"],
                        address: [type: "string", description: "[[FLAT_TRIM]]Static IP address.[[/FLAT_TRIM]]"],
                        netmask: [type: "string", description: "[[FLAT_TRIM]]Static subnet mask.[[/FLAT_TRIM]]"],
                        gateway: [type: "string", description: "[[FLAT_TRIM]]Static gateway.[[/FLAT_TRIM]]"],
                        nameserver: [type: "string", description: "[[FLAT_TRIM]]DNS servers, comma-separated. Without ipMode, changes DNS only.[[/FLAT_TRIM]]"],
                        useDNSFallover: [type: "boolean", description: "[[FLAT_TRIM]]DHCP DNS fallback.[[/FLAT_TRIM]]"],
                        ethernetAutoneg: [type: "string", description: "Ethernet mode: AUTONEG, FIXED_100 or FIXED_10."],
                        wifiSsid: [type: "string", description: "[[FLAT_TRIM]]WiFi SSID to join.[[/FLAT_TRIM]]"],
                        wifiPassword: [type: "string", description: "[[FLAT_TRIM]]WiFi password (psk).[[/FLAT_TRIM]]"]
                    ]],
                    restartBonjour: [type: "boolean", description: "[[FLAT_TRIM]]Restart Bonjour (mDNS) on the hub's schedule (Settings > Network).[[/FLAT_TRIM]]"],
                    accessLimit: [type: "object", description: "LAN addresses allowed to open the hub UI; can lock LAN clients out.[[FLAT_TRIM]] entries: IP addresses or subnets (e.g. 192.168.1.0/24), left out for unrestricted.[[/FLAT_TRIM]]", properties: [
                        mode: [type: "string", enum: ["unrestricted", "addresses", "subnets"]],
                        entries: [type: "array", items: [type: "string"]]
                    ]],
                    uiSsl: [type: "boolean", description: "Hub UI over HTTPS (true) or HTTP. Can lock out LAN clients[[FLAT_TRIM]]: they must switch scheme, the certificate is self-signed, and a LAN call may end in a redirect error. The cloud URL keeps working[[/FLAT_TRIM]]."],
                    confirm: [type: "boolean", description: "REQUIRED (true) for timeZone, network, accessLimit, uiSsl; needs a backup <24h."],
                    args: [type: "object"]
                ]
            ]
        ],
        [
            name: "hub_get_hub_mesh",
            description: """Read Hub Mesh config: enabled state, peer hubs (hubList), shared/linked devices + variables (hub-to-hub sharing, NOT the Z-Wave/Zigbee radio mesh).[[FLAT_TRIM]] Radio topology is hub_get_radio_details. Keys are the hub's own. Unshared devices and local hub variables come back as counts only (privateDeviceCount / localHubVariableCount; hub_list_devices / hub_list_variables carry the lists); modeHubId 'none' = local modes. Field reference: hub_get_tool_guide(section='hub_admin_write_system').[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    includeToken: [type: "boolean", description: "Also return this hub's mesh token (a credential; off by default).[[FLAT_TRIM]] A peer hub needs it to reach THIS hub when THIS hub has UI login security.[[/FLAT_TRIM]]"],
                    cursor: [type: "string", description: "\"\" first, then nextCursor[[FLAT_TRIM]]: pages the shared/linked lists, 50 rows of each. Omit for all[[/FLAT_TRIM]]."]
                ]
            ]
        ],
        [
            name: "hub_update_hub_mesh",
            description: """Change Hub Mesh settings or run its actions (hub-to-hub sharing[[FLAT_TRIM]], NOT the Z-Wave/Zigbee radios[[/FLAT_TRIM]]). ⚠️ An `enabled` change needs a hub REBOOT[[FLAT_TRIM]] (hub_reboot)[[/FLAT_TRIM]].[[FLAT_TRIM]] The tool never reboots. All parameters are optional; pass only what changes. Applied fields are echoed in `applied`. Peers on the same LAN find each other; per-DEVICE sharing is hub_update_device (meshEnabled). Read ids via hub_get_hub_mesh; full write model in hub_get_tool_guide(section='hub_admin_write_system').[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    enabled: [type: "boolean", description: "Hub Mesh on/off."],
                    fullRefreshInterval: [type: "integer", minimum: 0, description: "Full-sync interval in seconds; 0 = never.[[FLAT_TRIM]] The hub's own page offers 0, 120, 300 and 3600.[[/FLAT_TRIM]]"],
                    alwaysFetchOnFullRefresh: [type: "boolean", description: "Re-fetch everything on each full sync.[[FLAT_TRIM]] Going by the hub's name for it; Hubitat does not document it.[[/FLAT_TRIM]]"],
                    modeHubId: [type: "string", description: "Peer hubId whose modes to follow, or 'none' for local modes.[[FLAT_TRIM]] From hub_get_hub_mesh hubList[].hubId.[[/FLAT_TRIM]]"],
                    peerHubId: [type: "string", description: "peerToken's hubId.[[FLAT_TRIM]] From hub_get_hub_mesh hubList[].hubId.[[/FLAT_TRIM]]"],
                    peerToken: [type: "string", description: "That peer's mesh token[[FLAT_TRIM]], stored here; needs peerHubId. Read it on the peer via hub_get_hub_mesh(includeToken=true); needed when the peer has UI login security.[[/FLAT_TRIM]]"],
                    refreshNow: [type: "boolean", description: "true: full sync now."],
                    reconnect: [type: "boolean", description: "true: reconnect (links drop briefly)."],
                    regenerateToken: [type: "boolean", description: "true: new token here; peers with the old one lose access."],
                    migrateLinkedDevices: [type: "object", description: "{sourceHubId, targetHubId}: ⚠️ repoint ALL linked devices to another hub, only after restoring the source's backup there.[[FLAT_TRIM]] Ids from hub_get_hub_mesh migrationSourceHubs[].id / migrationDestinationHubs[].id.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED for regenerateToken and migrateLinkedDevices: true + a backup <24h."]
                ]
            ]
        ],
        [
            name: "hub_reboot",
            description: """⚠️ DESTRUCTIVE: Reboots the hub (1-3 min downtime, all automations stop). To install a pending hub firmware update instead, use hub_update_firmware.[[FLAT_TRIM]] Requires Write master.[[/FLAT_TRIM]][[FLAT_TRIM]]

PRE-FLIGHT: 1) Ensure backup <24h old 2) Tell user 3) Get explicit confirmation 4) Set confirm=true[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved the reboot."],
                    rebuildDatabase: [type: "boolean", description: "Rebuild the hub database while restarting (a Reboot dialog advanced option)."],
                    purgeLogs: [type: "boolean", description: "Ask the hub to purge its past logs while restarting (a Reboot dialog advanced option)."]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_shutdown",
            description: """⚠️ EXTREME: Powers OFF the hub (requires physical restart). NOT a reboot.[[FLAT_TRIM]] Requires Write master.[[/FLAT_TRIM]][[FLAT_TRIM]]

PRE-FLIGHT: 1) Ensure backup <24h old 2) Tell user it won't restart automatically 3) Get explicit confirmation 4) Set confirm=true[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    confirm: [type: "boolean", description: "REQUIRED: Must be true. Confirms backup was created and user approved the shutdown."]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_update_firmware",
            description: """⚠️ DESTRUCTIVE: Install the hub's pending firmware update. The hub downloads and installs it, then REBOOTS ITSELF (5-10 min of full downtime).[[FLAT_TRIM]] Refused, with nothing sent, when no update is pending, it would be a downgrade, an install is already running, or the hub says it cannot update (e.g. low disk space). Progress: hub_get_info(includeUpdateStatus=true).

PRE-FLIGHT: 1) Backup <24h 2) Read the pending version from hub_get_info platformUpdate 3) Tell the user about the downtime and get explicit confirmation 4) confirm=true[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    confirm: [type: "boolean", description: "REQUIRED: must be true. Confirms a backup <24h exists and the user approved the install and reboot."],
                    version: [type: "string", description: "Optional: the version the user approved[[FLAT_TRIM]] (hub_get_info platformUpdate.availableVersion); refused if the pending update differs[[/FLAT_TRIM]]."],
                    args: [type: "object"]
                ],
                required: ["confirm"]
            ]
        ],
    ] }
    return defs()
}

def _readOnlyToolNames_partSystem() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Hub state reads (hub_get_info folds in the network-config read via includeNetwork)
        "hub_get_info", "hub_list_modes", "hub_get_hsm_status", "hub_get_hub_mesh"
    ]
}

def _idempotentWriteToolNames_partSystem() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Hub state
        "hub_set_hsm", "hub_set_mode_manager"
        // hub_update_hub_mesh is OMITTED (non-idempotent): a retry of regenerateToken mints another
        // token, and refreshNow / reconnect re-fire.
        // hub_set_system_settings is deliberately OMITTED here (non-idempotent): a retried
        // network change is applied again and can drop the hub off the network a second time.
    ]
}

def _openWorldToolNames_partSystem() {
    // Tools in this library that reach BEYOND the hub to the open internet (MCP
    // openWorldHint) -- contributed to the app's getOpenWorldToolNames() aggregator.
    return [
        // hub_get_info reaches GitHub (includeAppUpdate) and the hub's cloud update check (includeUpdateStatus);
        // hub_update_firmware drives the hub's cloud download/install of the platform update.
        "hub_get_info", "hub_update_firmware"
    ]
}

def _toolDisplayMeta_partSystem() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // Hub state + modes
        hub_get_info: [title: "Get Hub Info", summary: "Comprehensive hub info: hardware, health, firmware/platform-update status, network, and MCP stats."],
        hub_list_modes: [title: "List Modes", summary: "List the hub's location modes, the active one, and Mode Manager state."],
        hub_manage_mode: [title: "Manage Modes", summary: "Create, rename, delete, or activate a hub location mode."],
        hub_set_mode_manager: [title: "Set Mode Manager", summary: "Pick the Mode Manager and update its per-mode conditions."],
        hub_get_hsm_status: [title: "Get HSM Status", summary: "Get the current Hubitat Safety Monitor arm status."],
        hub_set_hsm: [title: "Set HSM Arm Mode", summary: "Arm or disarm Hubitat Safety Monitor."],
        hub_set_system_settings: [title: "Set System Settings", summary: "Set hub name, time zone, location, formats, voice, dark mode, network config, UI access limits and HTTPS, or dismiss a hub alert."],
        // Hub Mesh (hub-to-hub sharing; NOT the Z-Wave/Zigbee radio mesh)
        hub_get_hub_mesh: [title: "Get Hub Mesh", summary: "Read Hub Mesh config: enabled state, peer hubs, shared and linked devices/variables, sync interval."],
        hub_update_hub_mesh: [title: "Update Hub Mesh", summary: "Change Hub Mesh settings and peer tokens, or sync, reconnect, regenerate the token or migrate linked devices."],
        // Hub utilities
        hub_update_firmware: [title: "Update Hub Firmware", summary: "Install the hub's pending platform/firmware update (downloads, installs, and reboots the hub)."],
        // Destructive hub ops
        hub_reboot: [title: "Reboot Hub", summary: "Reboot the hub (1-3 minutes of downtime)."],
        hub_shutdown: [title: "Shut Down Hub", summary: "Power the hub off; a physical restart is required afterwards."]
    ]
}
