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
    // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
    return { wrapped ->
        def parsed = _modesJson()
        if (!(parsed instanceof Map)) {
            // A malformed stored block makes the hub fail /modes/json, so return the block needed to repair it.
            def stored = _storedModeConditions()
            boolean readable = stored instanceof Map
            return [success: false, error: parsed] + (readable ? [easyConditions: stored] : [easyConditionsUnavailable: stored]) +
                [note: "The hub may be busy or restarting; retry hub_list_modes in a few seconds. " +
                       (readable ? "If it keeps failing, a malformed value in easyConditions can be the cause: correct it and send the whole block with hub_set_mode_manager(conditions). "
                                 : "The stored conditions could not be read either, so do not send conditions until a retry returns them: a write replaces the whole block. ") +
                       "See hub_get_tool_guide(section='hub_admin_write_modes')."]
        }
        def currentModeId = parsed.currentModeId?.toString()
        def modes = parsed.modes.collect { m ->
            def entry = [id: m?.id?.toString(), name: m?.name, icon: m?.icon]
            if (m instanceof Map && m.containsKey("conditions")) entry.conditions = m.conditions
            entry
        }
        def result = [currentMode: modes.find { it.id == currentModeId }?.name, currentModeId: currentModeId, modes: modes]
        // A payload without the manager keys must not read as "manager unset".
        if (parsed.containsKey("selectedModeManager") || parsed.containsKey("modeManagerAppId")) {
            def modeManager = [selected: parsed.selectedModeManager, appId: parsed.modeManagerAppId?.toString(),
                               legacyAppId: parsed.legacyModeManagerAppId?.toString(),
                               easyModeManagerAppId: parsed.easyModeManagerAppId?.toString()]
            // The Integrated Mode Manager's per-mode conditions, whichever manager is selected ({} when none).
            def conditions = _storedModeConditions()
            if (conditions instanceof Map) modeManager.easyConditions = conditions
            else modeManager.easyConditionsUnavailable = conditions
            result.modeManager = modeManager
        }
        return result
    }.call(null)
}

// GET /modes/json, the Modes page's own read: the parsed Map, or a String saying why it is unusable.
private _modesJson() {
    try {
        def raw = hubInternalGet("/modes/json")
        def parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null
        if (parsed instanceof Map && parsed.modes instanceof List) return parsed
        mcpLog("warn", "modes", "/modes/json did not come back as an object with a modes list")
        return "The hub's mode list (/modes/json) did not come back as an object with a modes list."
    } catch (Exception e) {
        String why = _hubErrorMessage(e)
        mcpLog("warn", "modes", "Could not read /modes/json: ${why}")
        return "Could not read the hub's mode list (/modes/json): ${why}".toString()
    }
}

// The Integrated Mode Manager's stored conditions: the parsed Map, or a String saying why they are unusable.
private _storedModeConditions() {
    String why = "the hub did not return an object"
    try {
        def stored = new groovy.json.JsonSlurper().parseText(hubInternalGet("/modes/easyModeManager/json") ?: "null")
        if (stored instanceof Map) return stored
    } catch (Exception e) { why = _hubErrorMessage(e) }
    mcpLog("warn", "modes", "Integrated Mode Manager conditions unreadable: ${why}")
    return why
}

// The mode with this id (a mode can be named like another mode's id), else with this exact name, else with this name in
// another case. Null if none. The hub accepts a name twice, so a name that fits several modes is refused.
private _findMode(idOrName) {
    def s = idOrName?.toString()?.trim()
    if (!s) return null
    def byId = location.modes?.find { it?.id?.toString() == s }
    if (byId) return byId
    def named = location.modes?.findAll { it?.name == s } ?: location.modes?.findAll { it?.name?.equalsIgnoreCase(s) }
    if (named?.size() > 1) {
        throw new IllegalArgumentException("'${s}' matches ${named.size()} modes: ${named.collect { "${it.id} (${it.name})" }.join(', ')}. Nothing was changed. Pass the mode's id; to activate a mode that shares its exact name, rename one of them first.")
    }
    return named ? named[0] : null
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
            // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
            return { wrapped ->
                def body = [id: mode.id, name: name]
                if (args.icon != null) body.icon = args.icon.toString()
                else {
                    // An update without the icon erases the saved one, so send that one back.
                    def current = _modesJson()
                    def saved = current instanceof Map ? current.modes.find { it?.id?.toString() == mode.id.toString() } : null
                    if (saved == null) {
                        return [success: false, action: "rename", error: "${current instanceof Map ? "The hub's mode list (/modes/json) does not have mode ${mode.id}" : current}. Nothing was changed.".toString(),
                                note: "A rename without 'icon' first reads the mode's saved icon, because the hub would erase it. Retry after a few seconds, or pass 'icon'. See hub_get_tool_guide(section='hub_admin_write_modes')."]
                    }
                    if (saved.icon) body.icon = saved.icon
                }
                // The log names the mode as it was before the rename.
                return _modeWrite("rename", body, (mode.name ?: mode.id).toString(), mode.id)
            }.call(null)
        case "delete":
            def mode = _findMode(args?.mode)
            if (mode?.id == null) throw new IllegalArgumentException("mode not found: '${args?.mode}'. Pass a mode id or name (from hub_list_modes).")
            requireDestructiveConfirm(args.confirm)
            return _modeDelete(mode.id, (mode.name ?: mode.id).toString())
        case "activate":
            return _modeActivate(args?.mode)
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

private Map _modeUnconfirmed(parsed) { _modeRefused(parsed) ? [:] : [outcomeUnknown: true] }

private _modeWriteResult(String op, parsed) {
    if (parsed instanceof Map && parsed.success == true) {
        // Don't re-read the full mode list here -- that's an extra /modes/json round-trip per write,
        // and each extra hub call adds to the busy time the per-app load limiter compares against
        // uptime x its threshold. The caller reads via hub_list_modes when it needs the updated list.
        return [success: true, action: op, note: "Read the updated mode list with hub_list_modes."]
    }
    def err = (parsed instanceof Map) ? (parsed.message ?: parsed.error) : null
    return [success: false, action: op, error: err ?: "/modes/${op == 'create' ? 'jsonCreate' : 'jsonUpdate'} did not report success"] + _modeUnconfirmed(parsed) +
           [note: _modeRefused(parsed) ? "Verify the mode name/id; read current modes with hub_list_modes. Nothing was changed. See hub_get_tool_guide(section='hub_admin_write_modes')."
                : "The ${op} may or may not have landed: read the modes with hub_list_modes before trying again. See hub_get_tool_guide(section='hub_admin_write_modes')."]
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
    return [success: false, action: "delete", error: err ?: "/modes/jsonDelete did not report success", response: raw?.take(300)] + _modeUnconfirmed(parsed) +
           [note: _modeRefused(parsed) ? "Verify the mode name/id; read current modes with hub_list_modes. Nothing was deleted. See hub_get_tool_guide(section='hub_admin_write_modes')."
                : "The delete may or may not have landed: read the modes with hub_list_modes before trying again. See hub_get_tool_guide(section='hub_admin_write_modes')."]
}

// Activates the way the Modes page does (POST /location/mode/update {modeId}), then reads the active mode back.
private _modeActivate(target) {
    // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
    return { wrapped ->
        def s = target?.toString()?.trim()
        if (!s) throw new IllegalArgumentException("mode (the id or name of the mode to activate) is required")
        def mode = _findMode(s)
        def modeId = mode?.id
        if (modeId == null) {
            throw new IllegalArgumentException("Mode '${s}' not found. Available: ${location.modes?.collect { it.name }}")
        }
        def name = mode.name
        // The hub activates by name, also from its own Modes page, so it cannot pick between modes that share one.
        if (location.modes.count { it.name == name } > 1) {
            throw new IllegalArgumentException("Mode ${modeId} shares the name '${name}' with another mode, and the hub can only activate by name. Nothing was changed. Rename one of them, then retry.")
        }
        def previousMode = location.mode
        def result = [success: true, action: "activate", previousMode: previousMode, newMode: name, modeId: modeId.toString()]
        def failed = [success: false, action: "activate", previousMode: previousMode, requestedMode: name, modeId: modeId.toString()]
        if (previousMode == name) {
            result.note = "'${name}' was already the active mode; nothing was sent.".toString()
            return result
        }
        String sendError = null
        boolean refused = false
        try {
            def reply = _modePost("/location/mode/update", [modeId: (modeId instanceof Number) ? modeId : (modeId.toString() as Long)])
            if (reply instanceof Map && (reply.success == false || reply._unparseable)) {
                sendError = reply.message ?: reply.error
                refused = !reply._unparseable
                mcpLog("warn", "modes", "activate mode ${modeId}: /location/mode/update reported: ${sendError}")
            }
        } catch (Exception e) {
            sendError = _hubErrorMessage(e)
            mcpLog("warn", "modes", "activate mode ${modeId}: /location/mode/update failed: ${sendError}")
        }
        def after = _modesJson()
        String sent = sendError ? " (the request reported: ${sendError})" : ""
        if (!(after instanceof Map)) {
            return failed + [outcomeUnknown: true, error: "The change to '${name}' was attempted${sent} but the active mode could not be read back: ${after}".toString(),
                             note: "The rules for '${name}' may already have run: check with hub_list_modes before retrying. See hub_get_tool_guide(section='hub_admin_write_modes').".toString()]
        }
        def nowId = after.currentModeId?.toString()
        if (nowId == modeId.toString()) return result
        def nowName = after.modes.find { it?.id?.toString() == nowId }?.name
        return failed + (refused ? [:] : [outcomeUnknown: true]) + [activeMode: nowName, activeModeId: nowId,
                         error: "The hub did not switch to '${name}'${sent}; '${nowName}' is active.".toString(),
                         note: (sendError ? "" : "A Mode Manager or rule may have changed the mode straight back. ") + "Check with hub_list_modes before retrying. See hub_get_tool_guide(section='hub_admin_write_modes')."]
    }.call(null)
}

def toolSetModeManager(args) {
    // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
    return { wrapped ->
        def manager = args?.manager?.toString()?.trim()
        def conditions = args?.conditions
        if (!manager && conditions == null) {
            throw new IllegalArgumentException("Pass 'manager' (builtIn|legacy|app|none) and/or 'conditions' (Integrated Mode Manager per-mode conditions, from hub_list_modes.modeManager.easyConditions).")
        }
        if (conditions != null && !(conditions instanceof Map)) {
            throw new IllegalArgumentException("conditions must be a JSON object, the shape of hub_list_modes.modeManager.easyConditions. Nothing was changed.")
        }
        // The hub stores any value, and then fails /modes/json when a mode's value is not a list of objects.
        def malformed = conditions?.findAll { k, v -> v != null && !(v instanceof List && v.every { it instanceof Map }) }?.keySet()
        if (malformed) {
            throw new IllegalArgumentException("Each conditions value must be a list of objects ([] or null for none); not so for: ${malformed.join(', ')}. Nothing was changed.")
        }
        // The hub answers success for a manager that is not installed, and then runs none. It also stores any condition key.
        def current = _modesJson()
        if (!(current instanceof Map)) {
            if (manager) {
                return [success: false, error: "${current} Nothing was changed.".toString(), note: "Retry after a few seconds. If it keeps failing, malformed stored conditions can be the cause: send corrected 'conditions' without 'manager'. See hub_get_tool_guide(section='hub_admin_write_modes')."]
            }
            // Conditions alone must still go through: they are what repairs a mode list the hub cannot build.
            current = [modes: location.modes.collect { [id: it.id, name: it.name] }]
        }
        def appIdKey = [legacy: "legacyModeManagerAppId", app: "modeManagerAppId"].get(manager)
        if (appIdKey && !(current.get(appIdKey) as Long)) {
            throw new IllegalArgumentException("No Mode Manager app of type '${manager}' is installed, so selecting it would leave the hub with no Mode Manager; manager='none' does that on purpose. Nothing was changed.")
        }
        // Switching managers enables the chosen Mode Manager app and disables the other.
        if (manager && manager != current.selectedModeManager) {
            [current.modeManagerAppId, current.legacyModeManagerAppId].each { _requireUnprotectedAppMutation(it, "switch Mode Managers, because that enables or disables this app") }
        }
        if (conditions != null) {
            def known = current.modes.collectMany { [it.id.toString(), "alt-${it.id}".toString()] } + ["exitAway"]
            def unknown = conditions.keySet().collect { it.toString() } - known
            // The hub keeps a deleted mode's conditions, so a block read from it and sent back whole can carry them.
            if (unknown) {
                def stored = _storedModeConditions()
                if (!(stored instanceof Map)) {
                    return [success: false, error: "Conditions key(s) ${unknown.join(', ')} match no current mode, and the stored conditions could not be read to check them: ${stored}. Nothing was changed.".toString(),
                            note: "Retry after a few seconds. See hub_get_tool_guide(section='hub_admin_write_modes')."]
                }
                unknown -= stored.keySet()
            }
            if (unknown) {
                throw new IllegalArgumentException("Unknown conditions key(s): ${unknown.join(', ')}. Use a mode id, alt-<modeId> or exitAway; the mode ids are ${current.modes.collect { "${it.id} (${it.name})" }.join(', ')}. Nothing was changed.")
            }
        }
        // The hub's condition setters change only when conditions are sent while builtIn runs. Until then an erased
        // condition still fires and a new one does nothing, so selecting builtIn sends the stored block again.
        boolean resend = manager == "builtIn" && conditions == null
        if (resend) {
            conditions = _storedModeConditions()
            if (!(conditions instanceof Map)) {
                return [success: false, error: "The stored conditions, which selecting builtIn has to send again, could not be read: ${conditions}. Nothing was changed.".toString(),
                        note: "Retry after a few seconds, or send 'conditions' together with manager='builtIn'. See hub_get_tool_guide(section='hub_admin_write_modes')."]
            }
        }
        def result = [success: true]
        if (manager) {
            try {
                def raw = hubInternalGet("/modes/setModeManager/${java.net.URLEncoder.encode(manager, 'UTF-8')}")
                def parsed = null
                try { parsed = raw ? new groovy.json.JsonSlurper().parseText(raw) : null }
                catch (Exception pe) { mcpLog("warn", "modes", "setModeManager ${manager} answered with something other than JSON: ${pe.message}") }
                result.manager = manager
                if (!(parsed instanceof Map && parsed.success == true)) {
                    result.success = false
                    if (!(parsed instanceof Map)) { result.outcomeUnknown = true; result.response = raw?.take(300) }
                    result.error = (parsed instanceof Map ? (parsed.message ?: parsed.error) : null) ?: "/modes/setModeManager did not report success"
                }
            } catch (Exception e) {
                mcpLogError("modes", "setModeManager ${manager} failed", e)
                return [success: false, outcomeUnknown: true, error: "Set mode manager failed: ${_hubErrorMessage(e)}",
                        note: "The switch may or may not have landed${conditions != null ? '; the conditions were not applied' : ''}. Check hub_list_modes before retrying. See hub_get_tool_guide(section='hub_admin_write_modes')."]
            }
        }
        // If a manager switch was requested and failed, don't apply conditions into whatever manager is
        // still active -- that would be a confusing partial apply.
        if (manager && result.success != true) {
            result.note = "The hub did not confirm the manager selection${conditions != null ? '; the conditions were not applied' : ''}. Read the state with hub_list_modes before retrying. See hub_get_tool_guide(section='hub_admin_write_modes')."
            return result
        }
        if (conditions != null) {
            try {
                def cres = hubInternalPostJson("/modes/easyModeManager/json", groovy.json.JsonOutput.toJson(conditions))
                if (cres instanceof Map && cres.success == true) {
                    result.conditionsUpdated = true
                } else {
                    result.success = false
                    if (!(cres instanceof Map) || cres._unparseable) result.outcomeUnknown = true
                    result.conditionsError = (cres instanceof Map ? (cres.message ?: cres.error) : null) ?: "Integrated Mode Manager conditions update did not report success"
                }
            } catch (Exception e) {
                mcpLogError("modes", "easyModeManager update failed", e)
                result.success = false
                result.outcomeUnknown = true
                result.conditionsError = "Integrated Mode Manager conditions update failed: ${_hubErrorMessage(e)}"
            }
        }
        if (result.success == false) {
            result.error = result.conditionsError
            if (manager) result.partial = true
            result.note = (manager ? "The Mode Manager was set to ${result.manager}, but its conditions update was not confirmed. " : "") + "Read the state with hub_list_modes, then retry with conditions only. See hub_get_tool_guide(section='hub_admin_write_modes')."
            return result
        }
        result.note = "${resend ? "The stored conditions were sent again, because the hub starts and stops conditions only when they are sent while builtIn is selected. " : ""}Read current manager state + conditions with hub_list_modes (modeManager block).".toString()
        def sent = conditions?.findAll { k, v -> v }?.collectEntries { k, v -> [(k.toString()): v] }
        if (!sent) return result
        // The hub stores a condition it cannot use without an error, so look for the trigger each one should have.
        def idle = []
        try {
            // existingDeviceIds comes only while builtIn is selected.
            def modes = current.existingDeviceIds ? current : _modesJson()
            if (!(modes instanceof Map)) throw new IllegalStateException(modes.toString())
            if ((manager ?: modes.selectedModeManager) != "builtIn") {
                result.note = "The conditions are stored, but the Integrated Mode Manager is not selected, so they do nothing until this tool selects it with manager='builtIn'."
                return result
            }
            // Each conditions key has its own setter app, with the key in modeId. A condition the hub acts on has a subscription or a job there, named after its place in the list.
            for (setter in new groovy.json.JsonSlurper().parseText(hubInternalGet("/installedapp/configure/json/${modes.easyModeManagerAppId}")).childApps) {
                def app = _installedAppStatus(setter.id.toString())
                String key = app.appState.find { it.name == "modeId" }?.value
                def triggers = ((app.eventSubscriptions ?: []) + (app.scheduledJobs ?: []))*.handler
                sent.remove(key)?.eachWithIndex { cond, i ->
                    // daysOfWeek only limits the mode's other conditions. Nothing the hub returns says so.
                    if (cond.triggerType != "daysOfWeek" && !triggers.contains("checkTriggers_" + i)) {
                        // The ids are in deviceIds, and again in the list for the device type.
                        def ids = cond.findAll { k, v -> v instanceof List && k != "daysOfWeek" }.values().flatten()*.toString().findAll { it.isInteger() }.unique()
                        def gone = modes.existingDeviceIds ? ids - modes.existingDeviceIds*.toString() : []
                        idle << "${key}[${i}] (${cond.triggerType}${gone ? ", not on the hub: device ${gone.join(', ')}" : ""})"
                    }
                }
                if (!sent) break
            }
            // The hub keeps a deleted mode's conditions, but no setter for them.
            def unseen = sent.keySet().findAll { k -> k == "exitAway" || modes.modes.any { it.id.toString() == k - "alt-" } }
            if (unseen) throw new IllegalStateException("no mode setter was found for ${unseen.join(', ')}")
            if (idle) result.note = "Every other condition has a trigger, except daysOfWeek, which has none and is not checked."
        } catch (Exception e) {
            String why = _hubErrorMessage(e)
            mcpLog("warn", "modes", "Could not check the saved Mode Manager conditions: ${why}")
            result.outcomeUnknown = true
            result.note = "The hub stored the conditions, but whether it can use each one could not be checked (${why}). Send them again to check, or see the Modes page in the hub UI.".toString()
        }
        if (idle) {
            result.putAll([success: false, partial: true, note: "${result.note} Compare each condition named with hub_get_tool_guide(section='hub_admin_write_modes'), then send the whole block again.".toString()])
            result.error = result.conditionsError = "The hub stored the conditions in place of the old ones, but it set no trigger for these, so they never change the mode: ${idle.join(', ')}.".toString()
        }
        return result
    }.call(null)
}

def toolGetHsmStatus() {
    // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
    return { wrapped ->
        def status = location.hsmStatus
        if (status == null) return [status: null, note: _hsmMissingNote()]
        def result = [status: status]
        try {
            def hsm = _hsmRead()
            if (hsm.stuck) {
                // The exit delay's job is also gone for a moment when the delay ends.
                pauseExecution(500)
                hsm = _hsmRead()
            }
            result.status = hsm.status
            if (hsm.disabled) result.disabled = true
            if (hsm.stateError) result.stateError = "HSM's own state could not be read, so an alert may be active: ${hsm.stateError}. Retry, or check the HSM app in the hub UI.".toString()
            else result.monitoring = hsm.monitoring
            if (!hsm.stateError || hsm.activeAlert) result.activeAlert = hsm.activeAlert
            if (hsm.exitDelayEnds) result.exitDelayEnds = hsm.exitDelayEnds
            result.rules = hsm.rules
            if (hsm.notes) result.note = hsm.notes.join(" ")
        } catch (Exception e) {
            String why = _hubErrorMessage(e)
            mcpLog("warn", "modes", "Could not read the HSM app: ${why}")
            result.stateError = "The HSM app and its rules could not be read, so an alert may be active: ${why}. Retry, or check the HSM app in the hub UI.".toString()
        }
        // HSM sends an alert only as a location event, and location.hsmAlert stays null, so ask the hub for the newest one.
        try {
            def alert = getLocationEventsSince("hsmAlert", new Date(0), [max: 1])?.find { it }
            result.lastAlert = !alert ? null : [value: alert.value, date: alert.date?.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ"),
                                                description: _devicePublicAttributeValue("hsmAlert", alert.descriptionText?.toString())]
        } catch (Exception e) {
            String why = _hubErrorMessage(e)
            mcpLog("warn", "modes", "Could not read the last HSM alert: ${why}")
            result.lastAlertError = "The last alert could not be read, so there may have been one: ${why}. Retry, or check hub_get_logs(mode='locationEvents').".toString()
        }
        return result
    }.call(null)
}

// HSM and its rules from the hub's app API. Only HSM's status page has its own alert, exit delay and subscriptions;
// stateError says why that page could not be read. Throws when the hub has no HSM app or its rules cannot be read.
private Map _hsmRead() {
    return { wrapped ->
        def id = getInstalledAppIds("hubitat", "Hubitat\u00ae Safety Monitor", null)?.find { it }
        if (!id) throw new IllegalStateException("the hub lists no HSM app")
        // One map per rule, its id to its name. A rule that was never opened is not in it.
        def names = [:]
        getLocationVariableValues("HSMruleList")?.each { it.each { k, v -> names.put(k.toString(), v) } }
        def hsm = [id: id.toString(), disabled: getAppByAppId(id as Long)?.disabled == true, notes: [], off: []]
        def alerting = []
        hsm.rules = getChildAppsByParentId(id as Long).collect { rule ->
            def own = rule.getState()
            // The hub's child app object has no disabled flag of its own.
            def off = getAppByAppId(rule.id as Long)?.disabled == true ? [disabled: true] : [:]
            def entry = [id: rule.id.toString(), name: names.get(rule.id.toString()) ?: rule.name]
            if (own?.alerting == true) alerting << entry + [device: own.lastEvtName, value: own.lastEvtValue] + off
            entry + [armed: own?.armed == true] + off
        }
        def alert = null
        try {
            def page = _installedAppStatus(hsm.id)
            def own = page.appState.collectEntries { [(it.name): it.value] }
            hsm.own = own
            // which, alertDevice and alertValue keep the last alert after it ends, so they count only while a flag is set.
            if (own.alerting == true || own.delayedAlerts == true) {
                alert = [type: own.which, device: own.alertDevice, value: own.alertValue]
                if (own.alerting != true) alert.pending = true
            }
            // One job per intrusion mode, such as delayArmAwayH.
            hsm.exitDelayEnds = page.scheduledJobs?.find { it.handler?.startsWith("delayArm") }?.nextRunTime
            // HSM subscribes to a sensor only while it monitors it, and its rules subscribe on their own. Its arm, disarm and cancel buttons are subscriptions too.
            def watched = hsm.disabled ? [] : (page.eventSubscriptions ?: []).findAll { sub -> sub.type == "DEVICE" && ["smoke", "water", "intrusion"].any { sub.handler?.startsWith(it) } }
            hsm.monitoring = watched*.name.unique()
            // hasSmoke and hasWater describe the sensors chosen; empty means none. A carbon monoxide sensor has the smoke handler.
            if (!hsm.disabled) hsm.off = ["smoke", "water"].findAll { kind -> own.get("has" + kind.capitalize())?.toString()?.trim() && !watched.any { it.handler?.startsWith(kind) } }
        } catch (Exception e) {
            hsm.stateError = _hubErrorMessage(e)
            mcpLog("warn", "modes", "Could not read HSM's own state: ${hsm.stateError}")
        }
        if (alerting) alert = (alert ?: [type: "Rule"]) + [rules: alerting]
        hsm.activeAlert = alert
        hsm.status = location.hsmStatus
        // The delay can end between the two reads.
        if (!hsm.status.toString().startsWith("arming")) hsm.exitDelayEnds = null
        // The status stays arming... when the exit delay was cancelled, and HSM then never arms.
        hsm.stuck = !hsm.stateError && hsm.status.toString().startsWith("arming") && !hsm.exitDelayEnds
        if (hsm.disabled) hsm.notes << "The HSM app is disabled, so its intrusion, smoke and water monitoring is off and it ignores every command, whatever status says. Armed HSM rules still alert. Enable it with hub_set_app_disabled(appId: ${hsm.id}, disabled: false).".toString()
        else if (hsm.stuck) hsm.notes << "HSM reports '${hsm.status}', but no exit delay is running, so it will not arm: send disarm first, then arm it again.".toString()
        if (hsm.off) hsm.notes << "HSM is not monitoring ${hsm.off.join(' or ')} now: send ${hsm.status == "allDisarmed" ? "disarm" : "disarmAll and then disarm (disarm alone does not help)"} to turn that back on.".toString()
        return hsm
    }.call(null)
}

private Map _installedAppStatus(String id) {
    def app = null
    // The state is empty for a moment while the app is saving it.
    for (int i = 0; i < 4 && !app?.appState; i++) {
        if (i) pauseExecution(250)
        app = new groovy.json.JsonSlurper().parseText(hubInternalGet("/installedapp/statusJson/${id}", null, 10))
    }
    if (!app.appState) throw new IllegalStateException("the hub returned no state for app ${id}")
    return app
}

private String _hsmMissingNote() {
    return "HSM is not installed or not set up. In the hub UI add it (Apps > Add Built-In App > Hubitat Safety Monitor), choose what it monitors and click Done. See hub_get_tool_guide(section='hub_admin_write_modes')."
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

def toolSetHsm(args) {
    // Closure body: its call sites stay out of the app class, which is near its constant-pool budget.
    return { wrapped ->
        def cmd = args?.armCommand?.toString()?.trim()
        def valid = _getAllToolDefinitions_partSystem().find { it.name == "hub_set_hsm" }.inputSchema.properties.armCommand.enum
        if (!valid.contains(cmd)) {
            throw new IllegalArgumentException("Invalid HSM arm command: ${cmd}. Valid commands: ${valid.join(', ')}")
        }
        def previous = location.hsmStatus
        if (previous == null) {
            return [success: false, armCommand: cmd, error: "Hubitat Safety Monitor has no status, so nothing was sent.",
                    note: _hsmMissingNote()]
        }
        def targets = _hsmArmTargets()[cmd]
        // These act on intrusion only. disarm is not one: it can also arm HSM's rules.
        boolean armsIntrusion = cmd in ["armAway", "armHome", "armNight"]
        def hsm = null
        String unread = null
        def read = {
            try {
                hsm = _hsmRead()
                unread = hsm.stateError
            } catch (Exception e) {
                hsm = null
                unread = _hubErrorMessage(e)
            }
        }
        read()
        def result = [success: false, armCommand: cmd, previousStatus: previous, status: previous]
        if (hsm?.disabled) return result + [disabled: true, error: "The HSM app is disabled, so it would ignore ${cmd}. Nothing was sent.".toString(), note: hsm.notes.join(" ")]
        String exitDelay = "HSM is in its exit delay and not armed yet; confirm with hub_get_hsm_status."
        // Only a repeated arm command is skipped: disarmed can hide an active alert, and allDisarmed rules armed again.
        if (armsIntrusion && targets.contains(previous)) {
            if (hsm?.stuck) {
                // The exit delay's job is also gone for a moment when the delay ends.
                pauseExecution(500)
                read()
            }
            if (hsm?.stuck) return result + [error: "HSM is stuck in '${previous}' without an exit delay, so ${cmd} would not arm it. Nothing was sent.".toString(), note: hsm.notes.join(" ")]
            result.putAll([success: true, status: location.hsmStatus])
            if (hsm?.exitDelayEnds) result.exitDelayEnds = hsm.exitDelayEnds
            if (unread) result.outcomeUnknown = true
            result.note = (["HSM was already ${previous}; nothing was sent."] + (result.status.toString().startsWith("arming") ? [exitDelay] : []) +
                (unread ? ["HSM's own state could not be read (${unread}), so the app may be disabled."] : hsm.notes)).join(" ").toString()
            return result
        }
        def protectedIds = _protectedAppIds() - app?.id?.toString()
        if (protectedIds) {
            if (!hsm) {
                return [success: false, armCommand: cmd, error: "The HSM app and its rules could not be read to check Protected apps: ${unread}. Nothing was sent.".toString(),
                        note: "Retry after a few seconds; if it keeps failing, use the HSM app in the hub UI. See hub_get_tool_guide(section='hub_admin_write_modes')."]
            }
            ([hsm.id] + (armsIntrusion ? [] : hsm.rules*.id)).eachWithIndex { id, i ->
                _requireUnprotectedAppMutation(id, "send ${cmd} to HSM${i ? ", which acts on this HSM rule (hub_get_tool_guide section 'hub_admin_write_modes')" : ""}", protectedIds)
            }
        }
        if (armsIntrusion) {
            // HSM ignores an arm command for a mode with no sensors chosen. Its state describes each mode's sensors in
            // hasAway, hasHome and hasNight: an empty text is a mode that is not set up.
            String mode = cmd.substring(3)
            def sensors = hsm?.own?.get("has" + mode)
            if (hsm?.own && sensors == null) unread = "its state has no has${mode} value"
            else if (hsm?.own && !sensors.toString().trim()) {
                return result + [error: "HSM has no sensors chosen for Intrusion-${mode}, so it cannot arm that mode. Nothing was sent.".toString(),
                        note: "In the HSM app in the hub UI, open Intrusion-${mode}, choose its sensors and click Done. See hub_get_tool_guide(section='hub_admin_write_modes').".toString()]
            }
        }
        // Send the command anyway: the status read afterwards still shows whether HSM armed.
        String unchecked = unread
        if (unchecked) mcpLog("warn", "modes", "hub_set_hsm ${cmd}: could not read the HSM app's state: ${unchecked}")
        boolean endsAlert = cmd == "disarm" || cmd == "cancelAlerts"
        // Whether the command should leave the rules armed; null when that is not its job.
        Boolean arms = [armRules: true, armAll: true, disarmRules: false, disarmAll: false].get(cmd)
        def armedBefore = hsm?.rules?.findAll { it.armed }*.id
        boolean wasStuck = hsm?.stuck == true
        // HSM lists its rules in hasCustom when its own page opens. Until then disarm, armAll and disarmAll leave them alone.
        def unlisted = { hsm?.own && !hsm.own.hasCustom?.toString()?.trim() }
        // HSM arms its rules on disarm when it has none on record as armed.
        boolean rulesDue = cmd == "disarm" && hsm?.own?.rulesArmed != true && !unlisted()
        long sentAt = now()
        // The hub's own cut is by the whole second, so it can return the events of the command before.
        def since = { name -> (getLocationEventsSince(name, new Date(sentAt), [max: 200]) ?: []).findAll { it && it.date.time >= sentAt } }
        sendLocationEvent(name: "hsmSetArm", value: cmd)
        def status = null
        def reported = []          // HSM's armedRule and disarmedRule events since the command, newest first
        boolean rulesDone = false  // HSM ends each round of those events with an hsmSetArm event of its own
        boolean settling = false   // everything the command must do shows; HSM may still be busy with its rules
        String unsure = null       // what the wait did not show, when that leaves the outcome open
        String noEvents = null
        def reached = { targets == null || targets.contains(status) }
        def left = { hsm.rules.findAll { it.armed != arms && !it.disabled } }
        // Whether the command has taken effect; null when HSM could not be read to tell.
        def landed = {
            settling = false
            unsure = null
            status = location.hsmStatus
            if (!reached()) return false
            read()
            if (armsIntrusion) return hsm?.stuck ? false : unread && status.toString().startsWith("arming") ? null : true
            if (!hsm) return null
            try {
                reported = since("hsmRules")
                rulesDone = since("hsmSetArm").any { it.descriptionText == "hsmEvent" && it.value?.endsWith("Rules") }
                noEvents = null
            } catch (Exception e) {
                noEvents = _hubErrorMessage(e)
            }
            if (endsAlert && hsm.activeAlert || arms != null && left()) return false
            settling = true
            def active = hsm.rules.findAll { !it.disabled }
            boolean rulesMoved = reported || armedBefore != null && hsm.rules.findAll { it.armed }*.id != armedBefore
            // Without the events only the rules' own state can show that HSM is done.
            boolean done = rulesDone || noEvents && (arms != null || active.every { it.armed })
            // armRules and disarmRules always end with that event. disarm arms the rules just after the status changes.
            if (!done && (rulesMoved || active && (cmd.endsWith("Rules") || rulesDue))) {
                if (cmd == "disarm") unsure = "HSM did not show within a few seconds that it was done arming its rules"
                return false
            }
            if (cmd == "disarm" && previous == "allDisarmed" && hsm.off) return false
            if (cmd == "cancelAlerts" && hsm.exitDelayEnds) {
                unsure = "the exit delay is still running"
                return false
            }
            return unread ? null : true
        }
        // HSM applies the command asynchronously: a status shows within about 2 s, and a rule takes up to a second, so
        // each new rule event starts the wait again.
        def ok = null
        def settle = {
            ok = landed()
            long giveUp = now() + 30000
            for (int i = 0; ok == false && i < (armsIntrusion ? 8 : 16) && now() < giveUp; i++) {
                pauseExecution(250)
                int seen = reported.size()
                ok = landed()
                if (reported.size() > seen) i = -1
            }
            // Without the status, the last read is from before the command. The status can also show during this read.
            if (!reached()) {
                read()
                ok = landed()
            }
            if (ok == false && settling) ok = unread || unsure ? null : true
            // The exit delay's job is also gone for a moment when the delay ends.
            if (cmd == "cancelAlerts" && hsm?.stuck) {
                pauseExecution(500)
                read()
                status = location.hsmStatus
            }
        }
        settle()
        def names = { list -> list*.name.join(", ") }
        def notes = []
        // HSM skips an alerting rule it no longer has on record. Each rule also listens for its own cancel event.
        def skipped = ok == false && endsAlert && reached() ? hsm?.activeAlert?.rules?.findAll { !it.disabled } : null
        if (skipped) {
            skipped.each { sendLocationEvent(name: "cancelRule", value: it.id) }
            settle()
            notes << "HSM did not end the alert of these rules, so each was cancelled on its own: ${names(skipped)}."
        }
        if (unread || noEvents) mcpLog("warn", "modes", "hub_set_hsm ${cmd}: could not read what HSM did: ${unread ?: noEvents}")
        result.putAll([success: ok != false, status: status])
        if (hsm?.activeAlert) result.activeAlert = hsm.activeAlert
        def told = { value -> reported.findAll { it.value == value }.reverse().collect { event ->
            String id = new groovy.json.JsonSlurper().parseText(event.data).appId
            hsm?.rules?.find { it.id == id }?.name ?: id
        } }
        def armed = told("armedRule")
        def disarmed = told("disarmedRule")
        if (armed) result.rulesArmed = armed
        if (disarmed) result.rulesDisarmed = disarmed
        // With Arming Alerts set up, HSM answers an arm command it refuses with an arming alert.
        boolean refused = false
        if (ok == false && armsIntrusion) {
            read()
            try { refused = since("hsmAlert").any { it.value == "arming" } }
            catch (Exception e) { unread = _hubErrorMessage(e) }
            if (hsm?.activeAlert) result.activeAlert = hsm.activeAlert
        }
        def alert = hsm?.activeAlert
        def off = alert?.rules?.findAll { it.disabled }
        if (refused) {
            result.error = "HSM refused ${cmd}: ${alert?.type == "Arming" ? "${alert.device} is ${alert.value}" : "a sensor is open"}.".toString()
            notes << "Clear that sensor and send ${cmd} again. The refusal is an active HSM alert, which cancelAlerts ends. See hub_get_tool_guide(section='hub_admin_write_modes')."
        } else if (hsm?.stuck && (armsIntrusion || cmd == "cancelAlerts" && !wasStuck)) {
            result.success = false
            result.error = "HSM reports '${status}' after ${cmd}, but no exit delay is running, so it will not arm.${ok == false && alert ? " An alert is also still active." : ""}".toString()
        } else if (ok == false) {
            // Without a rule event HSM left the rules alone, or has not started on them. It leaves them when it has not listed them, or its own record already says so.
            boolean alone = cmd.endsWith("All") && !reported && reached()
            boolean certain = alone && !noEvents && (unlisted() || hsm.own?.rulesArmed == arms)
            if (endsAlert && off && off.size() == alert.rules.size() && alert.type == "Rule" && reached()) {
                result.error = "${cmd} did not end the alert of these HSM rules, because they are disabled: ${names(off)}.".toString()
                notes << "Enable them with hub_set_app_disabled, then send ${cmd} again."
            } else if (certain) {
                result.error = "HSM left these rules ${arms ? "disarmed" : "armed"} after ${cmd}: ${names(left())}.".toString()
                notes << "Send ${arms ? "armRules" : "disarmRules"} to ${arms ? "arm" : "disarm"} them; ${cmd} again will not."
            } else {
                result.outcomeUnknown = true
                result.error = (!reached() ? "HSM reports '${status}' after ${cmd}, not ${targets.join(' or ')}." :
                    "HSM's state does not show that ${cmd} took effect: ${endsAlert ? "an alert is still active" : "HSM rules ${arms ? "not" : "still"} armed: ${names(left())}"}.").toString()
                notes << "HSM may have refused the command or still be working on it. ${(unread ?: unchecked) ? "HSM's own state could not be checked (${unread ?: unchecked}). " : ""}Check hub_get_hsm_status, and the HSM app in the hub UI, before retrying${alone ? " with ${arms ? "armRules" : "disarmRules"}" : ""}. See hub_get_tool_guide(section='hub_admin_write_modes')."
                if (off) notes << "HSM does not end the alert of a disabled rule: ${names(off)}."
            }
        } else if (ok == null) {
            result.outcomeUnknown = true
            String gap = unread ? "${hsm ? "HSM's own state" : "the HSM app and its rules"} could not be read (${unread}), so " +
                (armsIntrusion ? "whether its exit delay is running is not confirmed" : "an alert may still be active${hsm ? "" : " and its rules are not confirmed"}") : unsure
            notes << "${cmd} was sent and HSM reports '${status}', but ${gap}; check hub_get_hsm_status."
        } else if (status.toString().startsWith("arming") && !hsm?.stuck) {
            notes << exitDelay
            if (hsm?.exitDelayEnds) result.exitDelayEnds = hsm.exitDelayEnds
        }
        if (ok != false && hsm) {
            def disabled = arms == null ? [] : hsm.rules.findAll { it.armed != arms && it.disabled }
            if (arms && !hsm.rules) notes << "HSM has no rules, so ${cmd} had none to arm."
            if (disabled) notes << "HSM does not ${arms ? "arm" : "disarm"} a disabled rule, so these did not change: ${names(disabled)}."
            if (cmd == "disarm" && armed) notes << "disarm also armed HSM rules. Send disarmRules to disarm them again."
            else if (cmd == "disarm" && !unsure && hsm.rules && !hsm.rules.any { it.armed }) notes << "No HSM rule is armed. Send armRules to arm them."
            if (hsm.off && (cmd == "disarm" || cmd == "armAll")) result.partial = true
        }
        if (noEvents) notes << "HSM's rule events could not be read (${noEvents}); see rules in hub_get_hsm_status."
        if (hsm) notes.addAll(hsm.notes)
        if (notes) result.note = notes.join(" ").toString()
        return result
    }.call(null)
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

// The location.hsmStatus values that show each hub_set_hsm armCommand has landed. armed*, arming* (an exit delay)
// and disarmed cover intrusion only. disarmAll sets allDisarmed, which stays after armAll or armRules. A command not
// listed here shows its effect only in the HSM app's own state.
private Map _hsmArmTargets() {
    return [armAway: ["armedAway", "armingAway"], armHome: ["armedHome", "armingHome"], armNight: ["armedNight", "armingNight"],
            disarm: ["disarmed"], disarmAll: ["allDisarmed"]]
}

// The hub_get_tool_guide(section='hub_admin_write_modes') body. Its own section, not part of
// hub_admin_write: one string constant is capped at 65,535 bytes.
private String _modeHsmGuideSection() {
    return '''## Mode, Mode Manager & HSM Tools

Activating a mode, or arming or disarming HSM, runs the hub's automations, so check with the user first unless they asked for it directly. Deleting a mode is a destructive write: it needs `confirm=true` and a backup under 24 hours old (hub_get_tool_guide(section='hub_admin_write_destructive')).

### hub_list_modes

- Use it to get valid mode names + ids (hub-specific, e.g. Day/Night/Away) before activating/renaming/deleting a mode.
- Returns `currentMode` (name) and `currentModeId`, `modes` (`id`, `name`, `icon`, and `conditions` when the hub sends them) and, when the hub reports it, a `modeManager` block: `selected` (`builtIn`, `legacy`, `app`, or `none`, the Modes page's "Other apps": no Mode Manager runs and rules or other apps set the mode), `appId`, `legacyAppId` and `easyModeManagerAppId` (`0` means not installed) and `easyConditions` (the Integrated Mode Manager's per-mode conditions). `easyConditionsUnavailable` in its place means the conditions could not be read this time, and says why.
- When the hub's mode list cannot be read the call returns `success: false`; retry after a few seconds.

### hub_manage_mode

Create, rename, delete, or activate a hub location mode — the full mode-management surface in one tool. Modes (Day/Night/Away/…) are hub-wide states that apps and rules trigger on. Read the current modes + ids with `hub_list_modes` first. Send mode changes one at a time.

**Actions:** `create` | `rename` | `delete` | `activate` a location mode.

- **activate** takes a mode id or name and switches the hub to it the way the Modes page does, which runs every app and rule that triggers on that mode, so confirm with the user first unless they asked for it directly. It then reads the active mode back: the result carries `previousMode`, `newMode` and `modeId`. When the hub shows a different mode afterwards (a Mode Manager or rule may have changed it straight back) the call returns `success: false` with `activeMode`, and `outcomeUnknown: true` unless the hub refused: the mode's rules may have run. Activating the mode that is already active sends nothing and says so in `note`, unless another mode has the same name (see **mode** below).
- **delete** is irreversible and breaks any app/rule referencing that mode, so it requires `confirm=true` + a recent backup. The `confirm` flag (must be `true` for `action=delete`) confirms a backup <24h AND that breaking those mode references is intended. The hub also deletes the mode it is currently in. It then reports its first mode as the current one, without a mode change event, so rules that trigger on modes do not run: activate the mode you want first.
- **create / rename / activate** do NOT require confirm.
- **mode** takes an id or a name. When a mode is named like another mode's id, the id wins. A name in the exact case wins over one in another case; a name that still fits several modes is refused, with their ids. The hub activates by name, so activating a mode, by id or by name, is refused while another mode has the same name: rename one first.
- **icon** (OPTIONAL, for create/rename) — a Font Awesome name, e.g. `fa-moon`, `fa-sun`. A rename without it keeps the mode's icon; `""` removes it.
- A create, rename or delete the hub does not refuse drops every caller's kept `hub_set_rule` or `hub_set_native_app` form page of every app (a mode selector on any page lists the modes): reopen a form in progress once the call returns.

### hub_set_mode_manager

Configure the hub's Mode Manager — select which manager runs and/or set its per-mode conditions. Mode Manager is the automation that changes the location mode automatically, so a change here changes when the hub's mode-triggered automations run.

**`manager`** — which Mode Manager to activate:
- `builtIn` — the Integrated Mode Manager
- `legacy` — the legacy Mode Manager app, only when it is installed
- `app` — the Mode Manager app, only when it is installed
- `none` — "Other apps" on the Modes page: no Mode Manager runs, and rules or other apps set the mode

A manager that is not installed is refused, because the hub would accept it and then run no Mode Manager. Switching enables the chosen Mode Manager app and disables the others, so it is refused when either app is on the Protected apps list.

**`conditions`** (OPTIONAL) — a JSON object of automation conditions, keyed by mode id, plus `alt-<modeId>` (the other days' conditions) and `exitAway`. Replaces the Integrated Mode Manager's per-mode condition set (`POST /modes/easyModeManager/json`). Same shape as `hub_list_modes.modeManager.easyConditions`. Read the current shape from `hub_list_modes.modeManager.easyConditions` first, then modify-then-write the whole block: a key left out is erased. Each value is a list of objects (`[]` or null for none). Anything else, or a key that is neither for a mode on the hub nor already stored, is refused before any change. Write device ids as numbers (`110`, not `"110"`), both in `deviceIds` and in the list for the device type (such as `switches`), times as `HHmm` text (`"1430"`, not `"14:30"`), and events in the Modes page's own words (`"Turns on"`). The hub stores a condition it cannot use without an error, so while `builtIn` is selected the tool then checks that each condition got a trigger. Conditions without one never change the mode: the call returns `success: false` with `partial: true`, and `error` names each by its key and its place in the list, counted from 0 (`2[0]`). The usual causes are a form above, a device that is no longer on the hub, which `error` names (the hub keeps its id in the stored conditions, and one missing device stops the whole condition: drop its id from both lists), and a sunrise or sunset condition on a hub without a location. `outcomeUnknown: true` means the check could not be made or finished. `daysOfWeek` (numbers, 0 for Sunday to 6) only limits the mode's other conditions: it has no trigger, is not checked and never activates the mode alone. While another manager is selected the conditions are only stored. The hub starts and stops conditions only when they are sent while `builtIn` runs, so selecting `builtIn` without `conditions` sends the stored ones again and checks them the same way; when they cannot be read, nothing is changed. The hub keeps a deleted mode's conditions: drop its keys to clear them. A malformed value stored by another client makes `hub_list_modes` fail; its result then carries the stored block as `easyConditions`. Correct it with the user and send it as `conditions` without `manager`, which works while the mode list is unreadable.

When both are passed and the manager selection fails, the conditions are not applied; when only the conditions fail, the result has `partial: true` and the manager stays changed. Read state back with `hub_list_modes`.

### hub_get_hsm_status

Use this to check the security-system state or to confirm a change made via hub_set_hsm. Returns `status` (e.g. `disarmed`, `armedAway`, `armedHome`, `armedNight`, `armingAway`/`armingHome`/`armingNight` during an exit delay, `allDisarmed`), `monitoring`, `activeAlert`, `rules` and `lastAlert`. `monitoring` lists the sensor events HSM acts on now, such as `water.wet` or `contact.open`, for intrusion, smoke and water. HSM rules watch their own sensors, which are not in it: see `rules`. `note` says so when smoke or water sensors are chosen but not monitored. `disabled: true` means the HSM app is disabled: its intrusion, smoke and water monitoring is off and it ignores every command, whatever `status` says, but armed rules still alert. `rules` lists the HSM rules, each with its app `id`, `name`, `armed` and, when the app is disabled, `disabled: true`; HSM does not arm or disarm a disabled rule. `activeAlert` is the alert going on now, or null: `type` in HSM's own word, the `device` and its `value`, and for HSM rules a list in `rules` with each rule's `id`, `name`, the `device` and `value` that set it off and, for a disabled rule, `disabled: true`. `pending: true` means the alert delay is running and the alert has not sounded yet; `disarm` or `cancelAlerts` stops it. `exitDelayEnds` is when a running exit delay ends and HSM is armed. An `arming...` status with neither it nor `stateError` is stuck and never arms, for example after `cancelAlerts` stopped the delay; `note` says so. `stateError` means HSM's own state could not be read, so `monitoring` is missing and an alert may be active; `rules` is still returned unless it could not be read either. `lastAlert` is the newest HSM alert in the hub's event history, with `value`, `description` and `date`, or null when there is none. `lastAlertError` in its place means the event history could not be read, so there may have been an alert. Its `value` is the hub's own word. Cancelling a rule alert logs an `hsmRule` event instead, so a `rule` alert may already be over, and the `description` can name a sensor from an earlier alert: go by `activeAlert`. `description` is the hub's own text and can hold HTML. A null `status` means HSM is not installed or not set up; `note` says how. After `armAll` or `armRules` the status can stay `allDisarmed` although rules are armed again.

### hub_set_hsm

Arming or disarming Hubitat Safety Monitor runs the hub's security automations (sirens, notifications, rules), so confirm the command with the user first unless they asked for it directly. The valid commands are the `armCommand` enum. `armAway`, `armHome` and `armNight` act on intrusion monitoring only. `disarm` disarms intrusion and ends an active alert. Sent while the status is `allDisarmed` it turns smoke and water monitoring back on. When an arm command has changed the status since `disarmAll`, it does not: send `disarmAll` again and then `disarm`. When no HSM rule is armed it also arms all of them; when at least one is, or was until it was deleted, it leaves the rules as they are. Send `disarmRules` afterwards to leave them disarmed. `disarmAll` disarms intrusion, smoke, water and HSM rules. HSM lists its rules only when its own page opens: while it has listed none, for example right after `hub_set_native_app` made them, `disarm`, `armAll` and `disarmAll` leave the rules as they are, and `armRules` and `disarmRules` still act on them. `armRules` arms every HSM rule. `armAll` arms them only when none is armed, or was until it was deleted, does not arm intrusion, and after `disarmAll` leaves smoke and water off.

- A command is refused when HSM is on the Protected apps list, and so is a command that also acts on HSM rules when an HSM rule is. That includes `disarm` and `cancelAlerts`: with an HSM rule protected, HSM can be armed here, but not disarmed, and an alert cannot be cancelled. Before arming in that case, make sure someone can disarm it in the HSM app in the hub UI.
- When HSM is not set up or its app is disabled, every command returns `success: false` and sends nothing. So does `armAway`, `armHome` or `armNight` for a mode with no sensors chosen in the HSM app, or when HSM is stuck in that mode's `arming...` status without an exit delay; `disarm` gets it out. When the chosen sensors cannot be read, the arm command is sent and its status checked as usual.
- After sending, the tool reads the HSM status and HSM's own state, usually for a few seconds and longer with many HSM rules, and returns `previousStatus` and `status`. `success: false` without `outcomeUnknown` means HSM is not in the state the command is for, and `error` says why. It can still have changed something: a `cancelAlerts` that stops an exit delay is one case. Read `error` and `status` before sending anything else. `outcomeUnknown: true`, with either `success` value, means it is not confirmed: check `hub_get_hsm_status` and the HSM app before retrying. It comes with `success: false` when the status or HSM's state does not show the command's effect, and with `success: true` when the status is right but HSM's own state could not be read, or did not show in time that `disarm` was done arming the rules or that `cancelAlerts` stopped the exit delay.
- When HSM refuses to arm because a sensor is open and its Arming Alerts are set up, `error` says so and `activeAlert` holds the alert, which `cancelAlerts` ends. Without Arming Alerts, HSM arms with the sensor open.
- An `arming...` status is an exit delay: HSM is not armed until `exitDelayEnds`. `cancelAlerts` during it stops the delay for good, and the call returns `success: false` once HSM shows that: send `disarm`, then arm again.
- HSM can miss a rule that alerts, for example after Cancel Alerts was pressed on another rule's page. `disarm` and `cancelAlerts` then cancel that rule's alert on its own, and `note` names it. HSM does not act on a disabled rule: enable it first.
- `rulesArmed` and `rulesDisarmed` list the rules HSM reports it armed or disarmed. For `armRules` and `disarmRules` that is every enabled rule, also one that was so already. HSM does not change a disabled rule; `note` names it. When `armAll` or `disarmAll` leaves rules as they were, the call returns `success: false`, names them and points to `armRules` or `disarmRules`.
- `partial: true` means `disarm` or `armAll` worked but smoke or water sensors that are chosen are still not monitored; `note` says what to send.
- An arm command when HSM is already in that state sends nothing and says so in `note`. Every other command is always sent: `disarmed` can hide an active alert, and `allDisarmed` rules that were armed again.
'''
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
            description: "List the location modes, the active mode and Mode Manager state.[[FLAT_TRIM]] Each mode has an id, name and icon. Mode names and ids are hub-specific (e.g. Day/Night/Away): read them here before activating, renaming or deleting a mode.[[/FLAT_TRIM]]",
            inputSchema: [type: "object", properties: [:]]
        ],
        [
            name: "hub_manage_mode",
            description: """⚠️ Create, rename, delete, or activate a hub location mode. Activating a mode runs every app and rule that triggers on it, so confirm with the user first unless they asked for it directly[[FLAT_TRIM]]; the result reports the mode the hub shows afterwards. Delete needs confirm[[/FLAT_TRIM]]. A create, rename or delete drops every kept hub_set_rule / hub_set_native_app form page[[FLAT_TRIM]] (even one whose reply is lost, but not one the hub refuses), so reopen a form in progress afterwards. See hub_get_tool_guide(section='hub_admin_write_modes')[[/FLAT_TRIM]].""",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", enum: ["create", "rename", "delete", "activate"], description: "Which mode operation to perform."],
                    name: [type: "string", description: "The mode's new name[[FLAT_TRIM]] (create, rename)[[/FLAT_TRIM]]."],
                    mode: [type: "string", description: "Target: id or name[[FLAT_TRIM]] (from hub_list_modes), for rename/delete/activate[[/FLAT_TRIM]]."],
                    icon: [type: "string", description: "OPTIONAL icon for create/rename, e.g. fa-moon. A rename without it keeps the icon; \"\" clears it."],
                    confirm: [type: "boolean", description: "true + a backup <24h, for delete[[FLAT_TRIM]] (hub_create_backup): it breaks every app and rule that uses the mode[[/FLAT_TRIM]]."],
                    args: [type: "object"]
                ],
                required: ["action"]
            ]
        ],
        [
            name: "hub_set_mode_manager",
            description: """⚠️ Select the Mode Manager[[FLAT_TRIM]] (the automation that changes the location mode)[[/FLAT_TRIM]] and/or replace the Integrated Mode Manager's per-mode conditions.[[FLAT_TRIM]] Read the current state with hub_list_modes first. See hub_get_tool_guide(section='hub_admin_write_modes').[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    manager: [type: "string", enum: ["builtIn", "legacy", "app", "none"], description: "legacy and app only when installed; none: other apps set the mode."],
                    conditions: [type: "object", description: "REPLACES every condition[[FLAT_TRIM]] (keys: mode id, alt-<modeId>, exitAway)[[/FLAT_TRIM]]: edit hub_list_modes.modeManager.easyConditions and send it whole."],
                    args: [type: "object"]
                ]
            ]
        ],
        [
            name: "hub_get_hsm_status",
            description: "Get the current HSM (Hubitat Safety Monitor) arm status, the alert going on now and the last alert.[[FLAT_TRIM]] status is null when HSM is not set up. See hub_get_tool_guide(section='hub_admin_write_modes').[[/FLAT_TRIM]]",
            inputSchema: [type: "object", properties: [:]]
        ],
        [
            name: "hub_set_hsm",
            description: "⚠️ Arm or disarm Hubitat Safety Monitor (HSM), or send it another command. This runs the hub's security automations, so confirm with the user first unless they asked for it directly. It fails when HSM does not show the command's effect. disarm also arms every HSM rule when none is armed.[[FLAT_TRIM]] See hub_get_tool_guide(section='hub_admin_write_modes').[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    armCommand: [type: "string", enum: ["armAway", "armHome", "armNight", "disarm", "armAll", "disarmAll", "armRules", "disarmRules", "cancelAlerts"], description: "HSM command."],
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
        "hub_set_mode_manager"
        // hub_set_hsm is OMITTED (non-idempotent): a retry of cancelAlerts can cancel a newer alert.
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
        hub_list_modes: [title: "List Modes", summary: "List the hub's location modes with ids and icons, the active one, and Mode Manager state."],
        hub_manage_mode: [title: "Manage Modes", summary: "Create, rename, delete, or activate a hub location mode, confirming the active mode after an activate."],
        hub_set_mode_manager: [title: "Set Mode Manager", summary: "Pick the Mode Manager and update its per-mode conditions."],
        hub_get_hsm_status: [title: "Get HSM Status", summary: "Get the current Hubitat Safety Monitor arm status and alerts."],
        hub_set_hsm: [title: "Set HSM Arm Mode", summary: "Arm or disarm Hubitat Safety Monitor or cancel its alerts, and confirm the result."],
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
