library(name: "McpDebugLoggingLib", namespace: "mcp", author: "kingpanther13", description: "MCP debug-log + bug-report tool implementations (hub_get_logs MCP modes/hub_set_log_level/hub_report_issue) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

def toolGetDebugLogs(args) {
    initDebugLogs()

    if (args.limit != null && !_isWholeNumberIn(args.limit, 0L, Integer.MAX_VALUE)) {
        throw new IllegalArgumentException("limit must be a whole number: 0 for every entry, or the most entries to return (got '${args.limit}')")
    }
    List levels = _logsFilterArgs(args)
    // 0 = every entry: the log keeps at most 100, under the 200-entry cap.
    int limit = args.cursor != null ? 200 : 50
    if (args.limit != null) limit = (args.limit as Long) == 0L ? 200 : (Math.min(args.limit as Long, 200L) as int)
    def component = args.component
    def ruleId = args.ruleId
    Map patterns = _logsPatterns(args)

    def history = getDebugLogReadResult(args)
    if (history.status == "in_progress") return history + [tool: "hub_get_logs"]
    if (history.error) throw new IllegalStateException(history.error)
    def stored = history.entries
    def logs = stored

    // Apply filters
    if (levels != null) {
        logs = logs.findAll { it.level in levels }
    }
    if (component) {
        String part = component.toString().toLowerCase()
        logs = logs.findAll { it.component?.toString()?.toLowerCase()?.contains(part) }
    }
    if (ruleId) {
        logs = logs.findAll { it.ruleId == ruleId }
    }
    if (patterns.list) {
        List fields = _logsSearchFields("mcp")
        logs = logs.findAll { _logsRowMatches(it as Map, fields, patterns) }
    }
    if (args.summary == true) {
        return [totalStored: stored.size(), matched: logs.size(), currentLogLevel: getConfiguredLogLevel()] + _logsSummary(logs, "component")
    }

    // Get most recent entries
    def count = Math.min(limit, logs.size())
    logs = logs.drop(Math.max(0, logs.size() - count))

    def materialized = logs.collect { entry ->
        def e = [
            timestamp: entry.timestamp,
            time: formatTimestamp(entry.timestamp),
            level: entry.level,
            component: entry.component,
            message: entry.message
        ]
        if (entry.ruleId) e.ruleId = entry.ruleId
        if (entry.ruleName) e.ruleName = entry.ruleName
        if (entry.duration) e.durationMs = entry.duration
        if (entry.stackTrace) e.stackTrace = entry.stackTrace
        if (entry.details) e.details = entry.details
        return e
    }
    def cursor = args?.cursor
    def paged = _paginateList(materialized, cursor, 100, "hub_get_logs")
    def result = [
        entries: paged.page,
        count: paged.page.size(),
        totalStored: stored.size(),
        maxEntries: 100,
        currentLogLevel: getConfiguredLogLevel()
    ]
    if (cursor != null) {
        result.total = materialized.size()
        if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    }
    return result
}

def toolSetLogLevel(args) {
    def level = args.level
    if (!getLogLevels().contains(level)) {
        throw new IllegalArgumentException("Invalid log level: ${level}. Valid levels: ${getLogLevels().join(', ')}")
    }

    def previousLevel = getConfiguredLogLevel()

    initDebugLogs()
    // Log BEFORE changing level so confirmation isn't suppressed when raising threshold
    mcpLog("info", "server", "Log level changed from ${previousLevel} to: ${level}")
    setDebugLogLevel(level)
    // Update the setting so UI stays in sync (use [type, value] map for enum settings)
    app.updateSetting("mcpLogLevel", [type: "enum", value: level])

    return [
        success: true,
        previousLevel: previousLevel,
        newLevel: level
    ]
}

def toolGetLoggingStatus(args) {
    initDebugLogs()
    def history = getDebugLogReadResult(args)
    if (history.status == "in_progress") return history + [tool: "hub_get_logs"]
    if (history.error) throw new IllegalStateException(history.error)
    def entries = history.entries

    def result = [
        version: currentVersion(),
        currentLogLevel: getConfiguredLogLevel(),
        availableLevels: getLogLevels(),
        totalEntries: entries.size(),
        maxEntries: 100,
        storage: "hub_native_logs",
        entriesByLevel: [
            debug: entries.count { it.level == "debug" },
            info: entries.count { it.level == "info" },
            warn: entries.count { it.level == "warn" },
            error: entries.count { it.level == "error" }
        ],
        oldestEntry: entries.size() > 0 ? formatTimestamp(entries.first().timestamp) : null,
        newestEntry: entries.size() > 0 ? formatTimestamp(entries.last().timestamp) : null
    ]
    if (appUpdateAvailable()) {
        result.updateAvailable = _latestKnownVersion()
    }
    return result
}

// Called on errors only. Keep the recovery evidence independent of the hub's rolling log
// without retaining tool arguments or stack traces. atomicState, not state: each execution
// holds its own copy of `state` until it ends, so a request that erred before a log clear would
// write the cleared list back on top of it. Each record also carries the clear generation, so a
// late write from before a clear is dropped on read.
void _retainReportError(Map entry) {
    try {
        def scrub = { value, int maxChars -> _bugReportScrubSecrets(value?.toString())?.take(maxChars) }
        def retained = [timestamp: entry.timestamp, level: "error", generation: atomicState.debugLogGeneration,
                        component: scrub(entry.component, 80), message: scrub(entry.message, 500)]
        if (entry.ruleId) retained.ruleId = scrub(entry.ruleId, 80)
        def details = [:]
        ["tool", "appId"].each { key ->
            if (entry.details?.get(key)) details[key] = scrub(entry.details[key], 120)
        }
        if (details) retained.details = details
        def previous = atomicState.reportErrors instanceof List ? atomicState.reportErrors : []
        atomicState.reportErrors = (previous + [retained]).takeRight(10)
    } catch (Exception e) {
        log.warn "MCP error evidence could not be retained (${e.class.simpleName}: ${e.message}); the original error still follows in native logs."
    }
}

private List _reportErrorSnapshot() {
    if (settings?.retainReportErrors != true) return []
    def entries = atomicState.reportErrors instanceof List ? atomicState.reportErrors : []
    def generation = atomicState.debugLogGeneration
    def current = _withoutHiddenRuleRows(entries.findAll { it instanceof Map && it.generation == generation })
    return new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(current.takeRight(10)))
}

// Same any-key match as the native log scope (_bugReportScopedLogs): a caller naming both a
// tool and an app wants the errors of either, not only records carrying both.
private List _reportErrorsForScope(args, List entries) {
    boolean scoped = args.failingTool || args.ruleId || args.nativeAppId
    if (!scoped) return entries
    return entries.findAll { entry ->
        (args.failingTool && entry.details?.tool == args.failingTool) ||
        (args.ruleId && entry.ruleId?.toString() == args.ruleId.toString()) ||
        (args.nativeAppId && entry.details?.appId?.toString() == args.nativeAppId.toString())
    }
}

// A bug report with no failingTool takes the newest retained tool error inside its own log
// window as the title/form default. It is a label only -- the log scope stays the caller's,
// and the report tool's own validation errors never nominate it.
private String _inferredFailingTool(args, String issueType, List retainedErrors, long windowMs) {
    if (issueType != "bug" || args.failingTool) return null
    long cutoff = now() - windowMs
    def hit = retainedErrors.reverse().find { entry ->
        def tool = entry.details?.tool?.toString()
        def ts = entry.timestamp instanceof Number ? entry.timestamp.longValue() : null
        tool && tool != "hub_report_issue" && ts != null && ts >= cutoff
    }
    return hit?.details?.tool?.toString()
}

def toolGenerateBugReport(args) {
    // Validation first: a caller may correct and retry, so nothing may have happened yet.
    def blankArg = { value -> !(value?.toString()?.trim()) }
    if (blankArg(args.title) || blankArg(args.expected) || blankArg(args.actual)) {
        throw new IllegalArgumentException("title, expected and actual are required")
    }
    def issueType = _bugReportNormalizeIssueType(args.issueType)
    // A refusal is written to the hub log, so it names the argument and never repeats the value.
    if (issueType == null) {
        throw new IllegalArgumentException("issueType must be bug, enhancement or agent_behavior. Leave it out for a bug report.")
    }
    // A misspelt mode must not fall back to private, which includes the raw logs and pasted sections.
    def privacyMode = args.privacyMode == null ? "private" : args.privacyMode.toString().trim().toLowerCase()
    if (!(privacyMode in ["private", "public"])) {
        throw new IllegalArgumentException("privacyMode must be 'private' or 'public'. Leave it out for a private report.")
    }
    ["includeRawLogs", "includeUnrelatedRecentLogs"].each { String key ->
        if (args[key] != null && !(args[key] instanceof Boolean)) {
            throw new IllegalArgumentException("${key} must be the JSON boolean true or false.")
        }
    }
    if (args.logWindowSeconds != null && !_isWholeNumberIn(args.logWindowSeconds, 0L, Integer.MAX_VALUE)) {
        throw new IllegalArgumentException("logWindowSeconds must be a whole number of seconds, 0 or more. Leave it out for 120.")
    }
    // The hub log keeps internal tool names, so a name carrying the hub's tool-name digit (hub3_x) is matched without it.
    if (args.failingTool) args = args + [failingTool: _internalToolName(args.failingTool.toString())]
    // Public mode is a hard withhold: a caller cannot opt raw content back in.
    def includeRawLogs = privacyMode == "private" && args.includeRawLogs != false
    def windowMs = ((args.logWindowSeconds == null ? 120 : args.logWindowSeconds) as Long) * 1000L

    def retainedErrors = _reportErrorsForScope(args, _reportErrorSnapshot())
    def inferredTool = _inferredFailingTool(args, issueType, retainedErrors, windowMs)
    // The label-bearing fields (title, form URL, report header) see the inferred tool; the
    // log-scoping helpers keep the caller's args.
    def labelArgs = inferredTool ? args + [failingTool: inferredTool] : args
    def history = getDebugLogReadResult(args)
    boolean logLoading = false
    if (history.status == "in_progress") {
        if (!retainedErrors) return history + [tool: "hub_report_issue"]
        logLoading = true
        history = [error: "Native MCP log history is still loading; retained errors are included in the report.", retryable: true]
    }
    def allEntries = (history.entries ?: []).findAll { it.level == "error" || it.level == "warn" }
    def anchor = _bugReportResolveAnchor(args, allEntries)
    def scopedLogs = _bugReportScopedLogs(args, allEntries, anchor, windowMs)
    def identity = mcpClientIdentity(true)
    def env = _bugReportEnvironmentSummary(args, privacyMode, identity)
    def ruleInfo = _bugReportRuleInfo(args)
    def suggestedTitle = _bugReportSuggestedTitle(labelArgs, issueType)
    def submitUrl = _bugReportSubmitUrl(issueType, suggestedTitle, env, labelArgs)
    def report = _bugReportBuildMarkdown(
        args: labelArgs,
        inferredTool: inferredTool,
        issueType: issueType,
        privacyMode: privacyMode,
        includeRawLogs: includeRawLogs,
        env: env,
        ruleInfo: ruleInfo,
        scopedLogs: scopedLogs,
        retainedErrors: retainedErrors,
        logReadError: history.error,
        logLoading: logLoading
    )

    def result = [
        success: true,
        issueType: issueType,
        privacyMode: privacyMode,
        suggestedTitle: suggestedTitle,
        submitUrl: submitUrl,
        report: report,
        logs: [
            retainedErrorCount: retainedErrors.size(),
            scoped: scopedLogs.scoped,
            relevantCount: scopedLogs.relevant.size(),
            otherRecentLogCount: scopedLogs.scoped && !scopedLogs.includedUnrelated ? scopedLogs.otherCount : 0
        ],
        missingContext: _bugReportMissingContext(args, issueType, identity?.client as Map, identity?.error as String),
        preflight: _bugReportPreflight(issueType, includeRawLogs, privacyMode),
        instructions: "1. Work through preflight and missingContext: gather what is missing; where an item asks you to confirm llmClient or llmModel with the user, ask them rather than guessing. 2. Open submitUrl; the GitHub issue title is pre-filled. 3. Type a short description of what you were doing in the free-text field at the top of the form ('What happened' on the bug template). 4. Paste the 'report' content into the 'Agent report output' field. Privacy: if you are an LLM, attempt to replace any identifiable hub names, rule names, device names, app IDs, hub variable names, IPs, filenames, access tokens, MCP endpoint URLs and any credentials with placeholders before sharing this report. Either way, the user MUST review the final report for sensitive details before submitting -- public mode is a best-effort assist, not a guarantee."
    ]
    if (labelArgs.failingTool) result.failingTool = _bugReportField(labelArgs.failingTool)
    if (inferredTool) result.failingToolSource = "retained_error"
    if (history.error) {
        result.logs.error = history.error
        result.logs.retryable = history.retryable
        result.logs.relevantCount = null
        result.logs.otherRecentLogCount = null
    }
    if (scopedLogs.scoped && !scopedLogs.includedUnrelated && scopedLogs.otherCount > 0) {
        result.logs.hint = "Pass includeUnrelatedRecentLogs=true to include the ${scopedLogs.otherCount} omitted recent log entr${scopedLogs.otherCount == 1 ? 'y' : 'ies'}."
    }
    if (appUpdateAvailable()) {
        result.updateAvailable = _latestKnownVersion()
    }
    return result
}

private String _bugReportNormalizeIssueType(raw) {
    def s = raw?.toString()?.toLowerCase()?.trim()
    if (s in ["bug", "enhancement", "agent_behavior"]) return s
    if (s in ["feature", "feature_request", "feat"]) return "enhancement"
    if (s in ["agent-behavior", "agent", "tool_description"]) return "agent_behavior"
    return s == null ? "bug" : null
}

private Map _bugReportResolveAnchor(args, List entries) {
    if (!entries) return [entry: null, matchedOn: "none"]
    def reversed = entries.reverse()
    if (args.failingTool) {
        def hit = reversed.find { it.details?.tool == args.failingTool }
        if (hit) return [entry: hit, matchedOn: "tool"]
    }
    if (args.ruleId) {
        def hit = reversed.find { it.ruleId?.toString() == args.ruleId?.toString() }
        if (hit) return [entry: hit, matchedOn: "ruleId"]
    }
    if (args.nativeAppId) {
        def hit = reversed.find { it.details?.appId?.toString() == args.nativeAppId?.toString() }
        if (hit) return [entry: hit, matchedOn: "nativeAppId"]
    }
    return [entry: null, matchedOn: "none"]
}

private Map _bugReportScopedLogs(args, List entries, Map anchor, long windowMs) {
    def lastN = entries.takeRight(20)
    def safeTs = { entry ->
        try { return entry?.timestamp as Long } catch (Throwable ignored) { return null }
    }
    if (anchor.entry == null) {
        return [
            relevant: lastN,
            other: [],
            otherCount: 0,
            scoped: false,
            includedUnrelated: true
        ]
    }
    def anchorTs = safeTs(anchor.entry)
    if (anchorTs == null) {
        return [
            relevant: lastN,
            other: [],
            otherCount: 0,
            scoped: false,
            includedUnrelated: true
        ]
    }
    def windowStart = anchorTs - windowMs
    def windowEnd = anchorTs + windowMs
    def matchesContext = { entry ->
        if (args.failingTool && entry.details?.tool == args.failingTool) return true
        if (args.ruleId && entry.ruleId?.toString() == args.ruleId?.toString()) return true
        if (args.nativeAppId && entry.details?.appId?.toString() == args.nativeAppId?.toString()) return true
        return false
    }
    def relevant = []
    def other = []
    entries.each { entry ->
        def ts = safeTs(entry)
        if (ts == null) return
        if (ts >= windowStart && ts <= windowEnd && matchesContext(entry)) {
            relevant << entry
        } else {
            other << entry
        }
    }
    return [
        relevant: relevant.takeRight(20),
        other: other.takeRight(20),
        otherCount: other.size(),
        scoped: true,
        includedUnrelated: (args.includeUnrelatedRecentLogs == true)
    ]
}

private Map _bugReportEnvironmentSummary(args, String privacyMode, Map identity) {
    def hubName = "Unknown"
    def hubModel = _hubHardwareModel() ?: "Unknown"
    def hubFirmware = "Unknown"
    def timeZone = "Unknown"
    try {
        hubName = location.hub?.name?.toString() ?: "Unknown"
        hubFirmware = location.hub?.firmwareVersionString?.toString() ?: "Unknown"
        timeZone = location.timeZone?.ID?.toString() ?: "Unknown"
    } catch (Throwable e) {
        mcpLog("warn", "bug-report", "_bugReportEnvironmentSummary: location access threw (${e.message}); env fields may be incomplete")
    }
    def client = identity?.client
    String identityError = _bugReportScrubSecrets(identity?.error as String)
    return [
        version: currentVersion(),
        hubName: privacyMode == "public" ? "<hub-name>" : hubName,
        hubModel: hubModel,
        hubFirmware: hubFirmware,
        timeZone: privacyMode == "public" ? "<time-zone>" : timeZone,
        logLevel: getConfiguredLogLevel(),
        // Tool-surface shape the client sees on tools/list: gateway (hub_manage_*/hub_read_*
        // consolidation, the default) vs flat (every tool advertised individually). A client's
        // failure mode can differ by mode, so a bug report must carry it.
        toolMode: (settings.useGateways == false) ? "flat" : "gateway",
        customMcpRuleCount: _legacyEngineShown() ? (getChildApps()?.size() ?: 0) : null,
        nativeRm: _bugReportNativeRmStatus(),
        deviceCount: _bugReportDeviceCount(),
        hubState: _bugReportHubState(),
        connection: _isCloudRequest() ? "cloud" : "local",
        clientSelfReport: identityError ? "unavailable (server-side identity read failed: ${identityError})".toString() : _bugReportScrubSecrets(_bugReportClientLine(client as Map)),
        protocolVersion: identityError ? "unavailable (server-side identity read failed: ${identityError})".toString() : (client?.protocolVersion ? "${client.protocolVersion} (${client.era ?: 'unknown'})" : "not reported by client"),
        llmClient: _bugReportField(args.llmClient) ?: "Not provided",
        llmModel: _bugReportField(args.llmModel) ?: "Not provided",
        settingsLines: _bugReportSettingsLines(privacyMode)
    ]
}

private String _bugReportDeviceCount() {
    def reach = _mcpDeviceReach()
    boolean unread = reach.containsKey("error")
    if (unread) mcpLog("warn", "bug-report", "device count: the hub's device list could not be read: ${reach.error}")
    return reach.count + (reach.bypassed ? " (allowlist bypassed)" : "") + (unread ? " (selected and MCP-managed devices only; the hub's device list could not be read)" : "")
}

// What explains a slow call or trouble right after an update. Each part is read on its own, so one failure costs only itself.
private String _bugReportHubState() {
    return { wrapped ->
        def part = { String label, Closure read ->
            def value = null
            try { value = read.call() } catch (Exception e) { mcpLog("warn", "bug-report", "hub state '${label}' could not be read: ${e.message}") }
            return "${label} ${value == null ? 'unavailable' : value}".toString()
        }
        return [
            part("uptime") { _hubUptimeText(location.hub?.uptime) },
            part("free memory") { def kb = _hubNumber(hubInternalGet("/hub/advanced/freeOSMemory")); kb instanceof Number ? "${kb} KB" : null },
            part("database") { def mb = _hubNumber(hubInternalGet("/hub/advanced/databaseSize")); mb instanceof Number ? "${mb} MB" : null },
            part("safe mode") { def hub2 = _getHub2HubData(); hub2 instanceof Map ? (hub2.safeMode == true ? "on" : "off") : null },
            "app setup ${SETUP_CURRENT ? 'matches' : 'does not match'} the installed version".toString()
        ].join(", ")
    }.call(null)
}

// The client's own self-report on THIS request (initialize, or the per-request _meta), not the
// agent-supplied llmClient: the two disagree often enough (a wrapper reports its transport, the
// user names the host app) that a maintainer needs both.
private String _bugReportClientLine(Map client) {
    if (!client?.name) return "not reported on this request"
    def line = client.name.toString()
    if (client.version) line = "${line} ${client.version}"
    if (client.title) line = "${line} (${client.title})"
    if (client.wrapper == true) line = "${line} (transport wrapper -- host app unknown)"
    return line
}

private List _bugReportSettingsLines(String privacyMode) {
    // In a closure for the class-size reason _bugReportScrubSecrets gives.
    return { wrapped ->
        // A settings read reaching the hub (hidden-tool resolution, origin hosts) can fail; a report
        // that loses the whole snapshot is still worth filing.
        try {
            def eff = { raw, fallback -> raw == null ? "${fallback} (default)" : raw.toString() }
            // A numeric setting can be overridden by its own accessor (an out-of-range or zero value
            // falling back), so print what the engine will actually use and name the raw value when the
            // two differ -- a report showing only the raw value explains the wrong behaviour.
            def effNum = { raw, effective ->
                if (raw == null) return "${effective} (default)".toString()
                return raw.toString() == effective.toString() ? effective.toString() : "${effective} (configured ${raw})".toString()
            }
            def nameList = { raw -> (raw ?: []).collect { it.toString() } }
            boolean legacyShown = _legacyEngineShown()
            def namedTools = { raw -> nameList(raw).findAll { legacyShown || !_isLegacyEngineTool(it) } }
            def disabledTools = namedTools(settings.disabled_tools)
            def hiddenTools = namedTools(getHiddenToolNames()).sort()
            def disabledGateways = namedTools(settings.disabled_gateways)
            def extraOrigins = _configuredExtraOriginHosts()
            def onOff = { value -> value ? "on" : "off" }
            // A per-client token has its own switches on top of the main ones.
            def access = _clientAccessInfo()
            String clientLimits = access == null ? "none (main token)" :
                "read ${onOff(access.readEnabled)}, write ${onOff(access.writeEnabled)}, local ${onOff(access.localAccessEnabled)}, cloud ${onOff(access.cloudAccessEnabled)}" +
                (privacyMode == "public" ? "" : " (client: ${_bugReportField(access.client)})")
            // Hub Security is reported as a BOOLEAN only -- the username and password stay out of
            // every report, private mode included. Every line below is posture without a locator
            // (no hostname, no token, no id), which is why the block stays in public mode.
            return [
                "- **Read tools:** ${eff(settings.enableRead, true)}",
                "- **Write tools:** ${eff(settings.enableWrite, true)}",
                "- **Local access:** ${eff(settings.enableLocalAccess, true)}",
                "- **Cloud access:** ${eff(settings.enableCloudAccess, true)}",
                "- **Client token limits:** ${clientLimits}",
                "- **Tool-name digit:** ${_hubToolNumber() ?: 'none'}",
                "- **Protected apps:** ${_protectedAppIds().size()}",
                "- **Developer mode:** ${eff(settings.enableDeveloperMode, false)}",
                "- **Best-practice ack required:** ${eff(settings.enableMandatoryBPS, true)}",
                "- **Bypass device allowlist:** ${eff(settings.bypassDeviceAllowlist, false)}",
                "- **Hub security enabled:** ${eff(settings.hubSecurityEnabled, false)}",
                "- **Hub security retired (firmware cutoff):** ${state.hubSecurityRetired == true}",
                "- **Tool mode (useGateways):** ${settings.useGateways == null ? 'gateway (default)' : (settings.useGateways == false ? 'flat' : 'gateway')}",
                "- **MCP log level (UI setting):** ${settings.mcpLogLevel == null ? 'not set (effective level above)' : settings.mcpLogLevel.toString()}",
                "- **MCP traffic logging:** ${eff(settings.debugLogging, false)}",
                "- **Disabled gateways:** ${disabledGateways ? disabledGateways.join(', ') : 'none (default)'}",
                "- **Disabled tools:** ${disabledTools ? disabledTools.join(', ') : 'none (default)'}",
                "- **Tools hidden from this client:** ${hiddenTools ? hiddenTools.join(', ') : 'none'}",
                "- **Extra allowed origins:** ${privacyMode == 'public' ? "${extraOrigins.size()} configured" : (extraOrigins ? extraOrigins.join(', ') : 'none (default)')}",
                "- **Max concurrent writes:** ${effNum(settings.maxConcurrentWrites, _maxConcurrentWrites())}",
                "- **Cloud-relay budget (ms):** ${effNum(settings.relayBudgetMs, _relayBudgetMs())}",
                "- **LAN budget (ms):** ${effNum(settings.lanBudgetMs, _lanBudgetMs())}",
                "- **Reset app runtime statistics automatically:** ${eff(settings.autoResetAppRuntimeStats, true)}${settings.enableWrite == false ? ' (inactive: Write tools are off)' : ''}",
                "- **Back up native apps before edits:** ${eff(settings.backupBeforeRuleEdits, true)}",
                "- **Fresh snapshot for every update to other classic apps:** ${eff(settings.backupEveryRuleWrite, false)}",
                "- **Backup storage budget (MB):** ${effNum(settings.backupBudgetMb, _itemBackupBudgetMb())}",
                "- **Hide access tokens in responses:** ${eff(settings.redactAccessTokens, false)}",
                "- **Hide credentials in responses:** ${eff(_redactsCredentials(), true)}",
                "- **Keep recent errors for bug reports:** ${eff(settings.retainReportErrors, false)}"
            ] + (!legacyShown ? [] : [
                "- **Legacy custom rule engine:** ${getCustomEngineMode()} (toggle ${settings.enableCustomRuleEngine == null ? 'unset' : settings.enableCustomRuleEngine.toString()})",
                "- **Max captured states:** ${effNum(settings.maxCapturedStates, getMaxCapturedStates())}",
                "- **Loop guard max executions:** ${effNum(settings.loopGuardMax, settings.loopGuardMax ?: 30)}",
                "- **Loop guard window (sec):** ${effNum(settings.loopGuardWindowSec, settings.loopGuardWindowSec ?: 60)}"
            ])
        } catch (Throwable e) {
            return ["- **Settings:** unavailable (${_bugReportField("${e.class.simpleName}: ${e.message}")})".toString()]
        }
    }.call(null)
}

// A pasted payload can carry its own fence, so the block opens on a longer backtick run than
// anything inside it -- otherwise the first inner fence closes the block early.
private String _bugReportFence(String text) {
    def runs = (text ?: "").findAll(/`+/)
    int longest = runs ? runs.collect { it.length() }.max() : 0
    return "`".multiply(Math.max(3, longest + 1))
}

// Wraps only the free-prose fields. Lines inside a ``` fence and any single word longer
// than the width are left alone, so pasted payloads survive intact.
private String _bugReportWrap(String text, int width = 100) {
    if (text == null) return null
    def limit = width > 0 ? width : 100
    boolean inFence = false
    def out = []
    // A pasted payload can arrive CRLF or CR; normalise first so the wrap column and the fence
    // detection below never see a stray carriage return as part of the line.
    String normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    normalized.split("\n", -1).each { String line ->
        if (line.trim().startsWith("```")) {
            inFence = !inFence
            out << line
            return
        }
        // A line that opens with whitespace is preformatted (indented code) and one that opens
        // with a pipe is a table row, so re-wrapping either destroys the layout it carries.
        if (inFence || line.length() <= limit || line.startsWith(" ") || line.startsWith("\t") || line.startsWith("|")) {
            out << line
            return
        }
        // Scan for the break point instead of splitting on spaces: a split collapses runs of
        // spaces into empty tokens, which come back out as blank and leading-space lines.
        String rest = line
        while (rest.length() > limit) {
            int cut = rest.substring(0, limit + 1).lastIndexOf(" ")
            if (cut < 0) cut = rest.indexOf(" ", limit + 1)
            if (cut < 0) break
            // Trim at the break too: a space run straddling it would otherwise leave a trailing
            // space here and an all-spaces line after it.
            out << rest.substring(0, cut).replaceAll(/ +$/, "")
            // Drop the rest of a space run at the break so the next line never opens with a space.
            rest = rest.substring(cut + 1).replaceFirst(/^ +/, "")
        }
        if (rest.trim()) out << rest
    }
    return out.join("\n")
}

private List _bugReportMissingContext(args, String issueType, Map client, String identityError) {
    identityError = _bugReportScrubSecrets(identityError)
    def blank = { value -> !(value?.toString()?.trim()) }
    def missing = []
    boolean wrapper = !identityError && client?.wrapper == true
    boolean unidentified = identityError || !client?.name || wrapper
    def why
    if (identityError) {
        why = "the server could not read the client identity (${identityError})".toString()
    } else if (wrapper) {
        why = "the client identifies as '${client.name}${client.version ? ' ' + client.version : ''}', a transport wrapper (stdio-to-HTTP bridge), not the host app".toString()
    } else {
        why = "the client sent no self-report on this request"
    }
    if (blank(args.llmClient)) {
        def ask = "Ask the user which app they run (Claude Code, Claude Desktop, Claude.ai web, ChatGPT desktop, Cursor, ...) and pass it as llmClient."
        if (unidentified) ask = "${ask} The server could not identify the client (${why}): do NOT guess or infer it -- ask the user.".toString()
        missing << [field: "llmClient", ask: ask]
    } else if (unidentified) {
        missing << [field: "llmClient", ask: "Confirm with the user that '${_bugReportField(args.llmClient)}' is the host app they run: the server could not identify the client (${why}), so an inferred value must not stand.".toString()]
    }
    if (blank(args.llmModel)) {
        missing << [field: "llmModel", ask: "Ask the user which model is in use (Claude Opus 5, Sonnet 5, GPT-5, ...) and pass it as llmModel -- do not guess."]
    }
    // An agent-behavior report is diagnosed from the same evidence as a bug: what was called,
    // what came back, and what the client's own log said.
    if (issueType in ["bug", "agent_behavior"]) {
        if (blank(args.stepsToReproduce)) {
            missing << [field: "stepsToReproduce", ask: "Write the exact sequence that reproduces the failure and pass it as stepsToReproduce."]
        }
        if (blank(args.verbatimToolCalls)) {
            missing << [field: "verbatimToolCalls", ask: "Copy the exact failing tool call(s) and the raw response text out of the transcript and pass them as verbatimToolCalls."]
        }
        if (blank(args.clientLogs)) {
            missing << [field: "clientLogs", ask: "Collect the MCP client host's own log lines for the failure window and pass them as clientLogs."]
        }
    }
    return missing
}

private List _bugReportPreflight(String issueType, boolean includeRawLogs, String privacyMode) {
    def verbatimStep = "Paste the exact tool calls and raw responses in verbatimToolCalls -- do not paraphrase."
    // An agent-behavior report is about what the agent did, so the transcript is the whole
    // evidence; server-side log level changes nothing about it.
    if (issueType == "agent_behavior") return [verbatimStep]
    if (issueType != "bug") return []
    def steps = []
    def level = getConfiguredLogLevel()
    if (level != "debug") {
        // The report embeds only error/warn entries, so debug output reaches the maintainer
        // only when the agent pastes it back in -- say that rather than implying a re-run collects it.
        if (getHiddenToolNames()?.contains("hub_set_log_level")) {
            steps << "MCP log level is ${level} and hub_set_log_level is not available to this client: ask the user to raise it in the app's settings, reproduce, then attach the debug lines from hub_get_logs(mode='mcp') via clientLogs.".toString()
        } else {
            steps << "MCP log level is ${level}. Call hub_set_log_level(level='debug'), reproduce the failure, then attach the debug lines from hub_get_logs(mode='mcp') via clientLogs -- the report itself embeds only error/warn entries.".toString()
        }
    }
    // The embedded error/warn block is the reason mode='mcp' is normally redundant; when it is
    // withheld the agent has to fetch those entries itself, so say which case this is.
    String mcpNote = includeRawLogs ? "error/warn already attached" : (privacyMode == "public" ? "error/warn withheld in public mode" : "error/warn withheld: includeRawLogs=false")
    steps << "Attach logs from every source: hub_get_logs(mode='past') for native hub logs around the failure, mode='mcp' for MCP entries (${mcpNote}), and your client host's own MCP logs via clientLogs.".toString()
    steps << verbatimStep
    return steps
}

private Map _bugReportNativeRmStatus() {
    def ids = [] as Set
    def rmError = null
    try {
        // Each entry is a single-entry Map [<id>: "<label>"].
        def rules = hubitat.helper.RMUtils.getRuleList("5.0") ?: []
        rules.each { r -> if (r instanceof Map) r.keySet().each { ids << it?.toString() } }
    } catch (Throwable e) {
        rmError = e.toString()
    }
    def classMissing = { String msg ->
        if (!msg) return false
        if (msg.contains("NoClassDefFoundError") || msg.contains("ClassNotFoundException") || msg.contains("unable to resolve class")) return true
        return msg.contains("Cannot get property") && msg.contains("'helper'")
    }
    if (rmError && classMissing(rmError)) return [installed: false, count: 0]
    if (rmError) {
        mcpLog("warn", "bug-report", "_bugReportNativeRmStatus: RMUtils error — ${rmError}; count may be inaccurate")
        return [installed: true, count: ids.size(), error: rmError]
    }
    return [installed: true, count: ids.size()]
}

private Map _bugReportRuleInfo(args) {
    if (!args.ruleId) return null
    try {
        def childApp = getChildAppById(args.ruleId)
        if (!childApp) return [id: _bugReportField(args.ruleId), lookupError: "no custom MCP rule has this id"]
        def ruleData = childApp.getRuleData()
        return [
            id: args.ruleId,
            name: ruleData.name,
            enabled: ruleData.enabled,
            triggerCount: ruleData.triggers?.size() ?: 0,
            conditionCount: ruleData.conditions?.size() ?: 0,
            actionCount: ruleData.actions?.size() ?: 0,
            lastTriggered: ruleData.lastTriggered ? formatTimestamp(ruleData.lastTriggered) : "Never",
            executionCount: ruleData.executionCount ?: 0
        ]
    } catch (Throwable e) {
        mcpLog("warn", "bug-report", "_bugReportRuleInfo: getRuleData(${_bugReportField(args.ruleId)}) failed (${_bugReportField(e.message)}) — id may not refer to a custom MCP rule")
        return [id: _bugReportField(args.ruleId), lookupError: _bugReportField(e.message ?: e.toString())]
    }
}

private String _bugReportSuggestedTitle(args, String issueType) {
    def prefix = ["bug": "[bug]", "enhancement": "[feature]", "agent_behavior": "[agent-behavior]"][issueType]
    def toolCtx = _bugReportField(args.failingTool)
    def userTitle = _bugReportTitle(args) ?: "Issue report"
    def body = toolCtx ? "${toolCtx}: ${userTitle}" : userTitle
    def full = "${prefix} ${body}"
    return full.length() > 140 ? (full.take(137) + "...") : full
}

// The title is one line wherever it is used (heading, suggested title, submit link). It is scrubbed
// before and after the join, for the flattening reason _bugReportField gives.
private String _bugReportTitle(args) {
    String joined = _bugReportScrubSecrets(args.title?.toString())?.replaceAll(/[\r\n]+/, " ")
    return _bugReportScrubSecrets(joined?.trim())
}

// Prefills the form field ids mcp_version, hub_firmware, mcp_client and failing_tool, declared in
// .github/ISSUE_TEMPLATE/{bug_report,enhancement,agent_behavior}.yml -- GitHub drops an unknown id.
private String _bugReportSubmitUrl(String issueType, String suggestedTitle, Map env, args) {
    def template = ["bug": "bug_report.yml", "enhancement": "enhancement.yml", "agent_behavior": "agent_behavior.yml"][issueType]
    // A labels= query REPLACES the template's own default label, so it is repeated here.
    def templateLabel = ["bug": "bug", "enhancement": "enhancement", "agent_behavior": "agent-behavior"][issueType]
    def base = "https://github.com/kingpanther13/Hubitat-local-MCP-server/issues/new"
    def encodedTitle = URLEncoder.encode(suggestedTitle ?: "", "UTF-8")
    def encField = { value -> URLEncoder.encode((value ?: "").toString().take(120), "UTF-8") }
    def url = "${base}?template=${template}&title=${encodedTitle}&labels=diag-prefilled,${templateLabel}" +
        "&mcp_version=${encField(env?.version)}" +
        "&hub_firmware=${encField(env?.hubFirmware)}" +
        "&mcp_client=${encField("${env?.llmClient} / ${env?.clientSelfReport}")}"
    def failingTool = _bugReportField(args?.failingTool)
    if (failingTool && issueType != "enhancement") {
        url += "&failing_tool=${encField(failingTool)}"
    }
    return url.toString()
}

// Text rendered into a report on one line: agent fields, the client's self-report, a log tag.
// failingTool and nativeAppId are matched raw when scoping logs, so fields are scrubbed only where
// they are rendered. The text is scrubbed on both sides of the flattening: before it, because
// flattening turns token=`abc` into token= abc (no longer read as a value); after it, because
// flattening joins a value on the next line (password:\nhunter2) to its key. The 120-character
// cut comes last, so it cannot shorten a credential below a rule's length test.
// A report renders a field in up to four places, each scrubbing it twice: a 1 MB field took over
// three minutes on a hub. Only 120 characters show, so a value over 1000 is replaced whole. A cut
// before the scrub could end a quoted credential early, and the unclosed-quote rule then hides
// only its first word.
private String _bugReportField(value) {
    String raw = value?.toString()
    if (raw != null && raw.length() > 1000) return "<${raw.length()} characters omitted>".toString()
    String s = _bugReportScrubSecrets(_mcpClientString(_bugReportScrubSecrets(raw), null))
    return _mcpClientString(s)
}

private String _bugReportFormatLogEntry(entry) {
    def ts = formatTimestamp(entry.timestamp)
    def lvl = entry.level?.toString()?.toUpperCase()
    def tool = entry.details?.tool ? " [tool=${_bugReportField(entry.details.tool)}]" : ""
    def ruleRef = entry.ruleId ? " (Rule: ${entry.ruleId})" : ""
    // Tag known-benign RM-internal noise so a maintainer reading this report
    // doesn't chase it as a real failure (see _isBenignRmInternalNoise).
    def benignTag = _isBenignRmInternalNoise(entry.message) ? " [KNOWN-BENIGN RM-internal noise — non-fatal, not an MCP bug]" : ""
    return "[${ts}] ${lvl}${tool}: ${_bugReportScrubSecrets(entry.message?.toString())}${ruleRef}${benignTag}"
}

private boolean _isBenignRmInternalNoise(message) {
    def m = message?.toString()
    if (m == null) return false
    // RM periodic-render NPE: "...Cannot get property 'n' on null object ... (method periodic)"
    return m.contains("method periodic") && m.contains("Cannot get property 'n' on null")
}

private String _bugReportBuildMarkdown(Map params) {
    def args = params.args
    def issueType = params.issueType
    def privacyMode = params.privacyMode
    def includeRawLogs = params.includeRawLogs
    def env = params.env
    def ruleInfo = params.ruleInfo
    def scopedLogs = params.scopedLogs
    def heading = ["bug": "Bug Report", "enhancement": "Feature Request", "agent_behavior": "Agent-Behavior Report"][issueType]
    def expectedActualHeader = issueType == "enhancement" ? "## Request" : (issueType == "agent_behavior" ? "## Agent Behavior" : "## Bug Description")
    def relevantLines = scopedLogs.relevant.collect { _bugReportFormatLogEntry(it) }
    def otherLines = scopedLogs.includedUnrelated ? scopedLogs.other.collect { _bugReportFormatLogEntry(it) } : []
    // Agent-supplied identifiers land in a markdown bullet, so they are flattened and capped the
    // same way a client's self-reported name is, and scrubbed like any other agent text.
    def failingTool = _bugReportField(args.failingTool)
    def nativeAppId = _bugReportField(args.nativeAppId)
    def failingToolLine = failingTool ? "- **Failing tool:** ${failingTool}${params.inferredTool ? ' (inferred from the newest retained error; not stated by the reporter)' : ''}\n" : ""
    def nativeAppLine = nativeAppId ? "- **Native RM app id:** ${nativeAppId}\n" : ""
    def reproSection = args.stepsToReproduce ? "\n### Steps to Reproduce\n${_bugReportWrap(_bugReportScrubSecrets(args.stepsToReproduce.toString()))}\n" : ""
    def settingsSection = "## MCP Server Settings\n" + (env.settingsLines ?: []).join("\n") + "\n"
    def verbatim = _bugReportScrubSecrets(args.verbatimToolCalls?.toString()?.trim())
    def clientLogText = _bugReportScrubSecrets(args.clientLogs?.toString()?.trim())
    // An absent field is rendered as a visible gap on the reports that need it, so the reader can
    // see the agent skipped it rather than guessing whether it had nothing to paste.
    boolean needsEvidence = issueType in ["bug", "agent_behavior"]
    def verbatimSection = _bugReportRawSection("Verbatim Tool Calls", verbatim, includeRawLogs, needsEvidence, privacyMode)
    def clientLogSection = _bugReportRawSection("Client-Side Logs", clientLogText, includeRawLogs, needsEvidence, privacyMode)
    def ruleSection
    if (!ruleInfo) {
        ruleSection = ""
    } else if (ruleInfo.lookupError) {
        ruleSection = """
## Related Rule (lookup failed)
- **Rule ID:** ${ruleInfo.id}
- **Lookup error:** ${ruleInfo.lookupError}
- **Note:** This id may not refer to a custom MCP rule (e.g. it's a native RM rule or Notifier — those don't expose getRuleData). If you meant a native rule, pass it as `nativeAppId` instead.
"""
    } else {
        ruleSection = """
## Related Custom MCP Rule
- **Rule ID:** ${ruleInfo.id}
- **Rule Name:** ${_bugReportField(ruleInfo.name) ?: 'Unknown'}
- **Enabled:** ${ruleInfo.enabled}
- **Triggers:** ${ruleInfo.triggerCount}
- **Conditions:** ${ruleInfo.conditionCount}
- **Actions:** ${ruleInfo.actionCount}
- **Last Triggered:** ${ruleInfo.lastTriggered}
- **Execution Count:** ${ruleInfo.executionCount}
"""
    }
    def retainedLines = (params.retainedErrors ?: []).collect { _bugReportFormatLogEntry(it) }
    def retainedSection = _bugReportRawSection("Retained Server Errors", retainedLines.join("\n"),
        includeRawLogs, false, privacyMode)
    def logSection
    if (params.logLoading) {
        logSection = "## Recent Error/Warning Logs\n_Native MCP log history was still loading when this report was generated; re-run hub_report_issue to include it._"
    } else if (params.logReadError) {
        logSection = "## Recent Error/Warning Logs\n_MCP log history unavailable. Rolling-log counts and evidence could not be recovered; retry after native logging is available._"
    } else if (!includeRawLogs) {
        def n = relevantLines.size()
        // Steering a private-mode caller at privacyMode='private' would be advice they already took.
        boolean pub = privacyMode == "public"
        String why = pub ? "raw text omitted in public mode" : "raw text omitted"
        String how = pub ? "re-run with privacyMode='private'" : "pass includeRawLogs=true"
        def stand = n > 0 ?
            "_${n} relevant entr${n == 1 ? 'y' : 'ies'} (${why} — ${how} to see them)._" :
            "_No relevant errors logged (${why})._"
        logSection = "## Recent Error/Warning Logs\n${stand}"
    } else {
        def relevantBlock = relevantLines ? "```\n" + relevantLines.join("\n") + "\n```" : "_No relevant errors logged_"
        logSection = "## Recent Error/Warning Logs\n${relevantBlock}"
        if (otherLines) {
            logSection += "\n\n### Other Recent Logs\n```\n" + otherLines.join("\n") + "\n```"
        } else if (scopedLogs.scoped && scopedLogs.otherCount > 0) {
            logSection += "\n\n_${scopedLogs.otherCount} other recent log entr${scopedLogs.otherCount == 1 ? 'y' : 'ies'} omitted — pass includeUnrelatedRecentLogs=true to include them._"
        }
    }

    // The title and the prose fields carry pasted payloads, so they sit outside every
    // multi-line literal below: the hub appends a "// library marker" comment to each physical
    // line of an #include'd library, and only a multi-line literal captures one into the text.
    String titleLine = "# ${heading}: ${_bugReportTitle(args) ?: 'Issue report'}"
    String proseSections = expectedActualHeader +
        "\n\n### Expected\n" + _bugReportWrap(_bugReportScrubSecrets(args.expected?.toString()) ?: "") +
        "\n\n### Actual\n" + _bugReportWrap(_bugReportScrubSecrets(args.actual?.toString()) ?: "") +
        "\n" + reproSection

    def headPart = """

**Generated:** ${formatTimestamp(now())}
**MCP Server Version:** ${env.version}
**Issue type:** ${issueType}
**Privacy mode:** ${privacyMode}

## Environment
- **Hub name:** ${env.hubName}
- **Hub model:** ${env.hubModel}
- **Hub firmware:** ${env.hubFirmware}
- **Time zone:** ${env.timeZone}
- **Connection:** ${env.connection}
- **Client (MCP self-report):** ${env.clientSelfReport}
- **Protocol version:** ${env.protocolVersion}
- **MCP log level:** ${env.logLevel}
- **Tool mode:** ${env.toolMode}
${env.customMcpRuleCount == null ? '' : "- **Rules in legacy custom rule engine:** ${env.customMcpRuleCount}\n"}- ${env.nativeRm.installed == false ? "**Native Rule Machine:** not installed (Rule Machine not detected on this hub)" : "**Native Rule Machine rules:** ${env.nativeRm.count}${env.nativeRm.error ? ' (RMUtils failure — count may be inaccurate)' : ''}"}
- **Devices exposed to MCP:** ${env.deviceCount}
- **Hub state:** ${env.hubState}
- **LLM / client:** ${env.llmClient}
- **Model:** ${env.llmModel}
${failingToolLine}${nativeAppLine}
${settingsSection}
"""
    def tailPart = """${ruleSection}
"""
    def contextPart = """

## Additional Context
_Add any other context, screenshots, or transcripts when filing._
"""
    // The hub appends "// library marker mcp.<Lib>, line N" to every physical line of an
    // #include'd library at compile time; lines INSIDE a multi-line """ string literal capture
    // those markers into the runtime text. Strip them from the server-authored parts only
    // (found via issue #342) -- a pasted transcript, and a hub log entry quoting library code,
    // can legitimately contain a marker, and stripping it would corrupt that evidence.
    // _stripLibraryMarkers lives in the main app (it also cleans tool descriptions).
    return titleLine + _stripLibraryMarkers(headPart) + proseSections +
        verbatimSection + clientLogSection + _stripLibraryMarkers(tailPart) + retainedSection + logSection +
        _stripLibraryMarkers(contextPart)
}

// Credentials reach the report through pasted transcripts and logs, and it is headed for a public issue tracker, so
// they go in BOTH privacy modes. _appConfigSecretName judges a name, as in the app tools, and the value after
// it is hidden. Losing a little evidence after a credential is fine; leaving part of one is not.
// logMcpTraffic masks the debug traffic log with it too.
private String _bugReportScrubSecrets(String text) {
    // In a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (text == null) return null
        // scheme://user:password@host: the password runs to the last @. An = before that @ may be a query's, so the rest goes too.
        String src = text.replaceAll(/(?i)((?<![a-z0-9+.-])[a-z][a-z0-9+.-]*+:\/\/[^\s\/?#@:"']*+:)([^\s"']*+)/) { String all, String head, String rest ->
            int at = rest.lastIndexOf("@")
            at < 1 ? all : head + "<redacted>" + (rest.substring(0, at).contains("=") ? "" : rest.substring(at))
        }
        Map verdicts = [:]
        // find(from) on a \G pattern that fails still tries every later start, so each failed test cost the rest of the
        // text and a long paste of many names took quadratic time. Match at `from` only; the lookbehinds still see before it.
        def matchAt = { m, int from ->
            m.useTransparentBounds(true).region(from, src.length())
            m.lookingAt()
        }
        // The second test takes what the shared check leaves out: access tokens, which have their own setting there, authorization and signature.
        def secret = { String name ->
            if (!verdicts.containsKey(name)) verdicts.put(name, _appConfigSecretName(name) || name ==~ /(?i)(?:.*[._ -])?(?:access_?token|signature)|.*authorization/)
            verdicts.get(name)
        }
        String flagWord = "(?i:true|false|null|none)"
        String nextField = /["'\\]*+[\w.-]++["'\\]*+[ \t]*+(?::|=(?=[^=\s,;&}\])]))/
        // A flag or a null holds no credential, but only where the value ends there: true,hunter2 is one.
        def flag = src =~ /\G(?:\\*+["']${flagWord}\\*+["']|${flagWord}(?:(?=["'\\&}\])\s])|\z|[,;](?:\s|\z|${nextField})))/
        def quoteOpen = src =~ /\G(\\*+)(["'])/
        def quoteOrLine = src =~ /(?<!\\)(\\*+)(["'])|[\r\n]|\z/
        // Where a quoted value ends on its line, or -1. A quote inside it carries more backslashes than its own, at any
        // escaping depth; one with fewer closes the text around it.
        def quoteEnd = { int from, int slashes, String quote ->
            int at = from
            while (quoteOrLine.find(at) && quoteOrLine.group(2) != null) {
                int found = quoteOrLine.group(1).length()
                if (quoteOrLine.group(2) == quote && (found < slashes || found % (2 * slashes + 2) == slashes)) return quoteOrLine.end(1) - Math.min(found, slashes)
                at = quoteOrLine.end()
            }
            -1
        }
        // With no closing quote (a cut-off line), JSON goes to the line end and prose (secret: 'twas fine) to the next space.
        def word = src =~ /\G[ \t]*+\S*+/
        def quoted = { int from, boolean json ->
            if (!matchAt(quoteOpen, from)) return null
            int start = quoteOpen.end()
            int end = quoteEnd(start, quoteOpen.group(1).length(), quoteOpen.group(2))
            if (end < 0) end = json ? quoteOrLine.start() : matchAt(word, start) ? word.end() : start
            [start, end]
        }
        // A list or object ends at its matching bracket, brackets in strings aside, or at the end of the text when it was cut off.
        def bracket = src =~ /(?<!\\)(\\*+)(")|(?<=[\[{:, ])'[^'\r\n]*+'(?=\s*+[,:\]}])|([\[{])|[\]}]/
        def structureEnd = { int from ->
            int depth = 0
            int at = from
            while (bracket.find(at)) {
                at = bracket.end()
                if (bracket.group(2) != null) {
                    if (quoteEnd(at, bracket.group(1).length(), '"') < 0) break
                    at = quoteOrLine.end()
                } else if (bracket.group(3) != null) {
                    depth++
                } else if (bracket.group().length() == 1 && --depth == 0) {
                    return at
                }
            }
            src.length()
        }
        // Several codes pasted after one name, on one line or several, each with a bullet or a slot number.
        String code = /(?:[-*+][ \t]++|\d{1,3}(?:[.)](?=[ \t])|[:=])[ \t]*+)?+\d{3,}+(?!\w|[.:\/-]\w)[^\s"',;&})\]\\]*+/
        def codeList = src =~ /\G${code}(?:\s*+(?:(?:[,;&]|and\b)\s*+)?+${code})*+/
        def oneCode = src =~ /\G${code}/
        def scheme = src =~ /\G(?i:Bearer|Basic|Digest|Token)(?![^\s"'])[ \t]*+/
        def cookie = src =~ /\G[^"'\r\n]++/
        def assigned = src =~ /\G[^&\s"']++/
        def spaced = src =~ /\G[^\s"']++/
        def field = src =~ /\G(?:[^\s"',;]|[,;](?!${nextField}))++/
        // Each run ends where it ends from any start inside it, so a name nested in a value (pw=pw=pw=) reuses the end found.
        // A list of codes does too, from the start of any code in it.
        Map runs = [:]
        // Nested names share a run's end, so its trimmed end and last credential mark are found once: [trimmed, from, last].
        Map shapes = [:]
        def runEnd = { m, int from ->
            def seen = runs.get(m)
            if (seen != null && from >= seen[0] && from < seen[1] && (!m.is(codeList) || (matchAt(oneCode, from) && oneCode.end() <= seen[1]))) return seen[1]
            if (!matchAt(m, from)) return -1
            runs.put(m, [from, m.end()])
            m.end()
        }
        // The [start, end] to hide in the value at `from`, or null to keep it. `json`: the name was quoted.
        def valueSpan = { String name, int from, String sep, boolean json ->
            def ending = name =~ /(?i)(?:(authorization|(?:basic|digest)[._ -]*+auth)|(cookies?)|codes?|pins?)\z/
            boolean ends = ending.find()
            boolean cookies = ends && ending.group(2) != null
            boolean header = cookies || (ends && ending.group(1) != null)
            boolean codes = ends && !header
            boolean password = name =~ /(?i)pass|pwd|psw|pw\z|(?:wi[._ -]*+fi|wpa|wep|preshared|network)[._ -]*+keys?\z/
            if (!header && matchAt(flag, from)) return null
            def span = quoted(from, json)
            if (span != null) return span
            if ((src.startsWith("{", from) || src.startsWith("[", from)) && (json || codes || name.toLowerCase().endsWith("s"))) return [from, structureEnd(from)]
            int listed = codes ? runEnd(codeList, from) : -1
            // Past a line break, an unquoted value counts only as a list of codes, unless the name is JSON.
            if (!json && (sep.contains("\n") || sep.contains("\r"))) return listed < 0 ? null : [from, listed]
            if (cookies) return matchAt(cookie, from) ? [from, cookie.end()] : null
            // After a scheme word (Bearer), which stays, any value goes. A password may itself be such a word, so there both go.
            int start = matchAt(scheme, from) ? scheme.end() : from
            boolean any = header || start > from
            def run = sep == "=" ? assigned : password || any ? spaced : field
            int end = runEnd(run, start)
            if (password) {
                start = from
                if (end < 0) end = runEnd(run, from)
            }
            if (end < 0) return null
            if (sep != "=" && !header) {
                // Only a tight = rules out prose, so here the value must look like a credential: a digit or a mark, 16 characters,
                // or six for a password, a closing mark included. An X-...-Secret style header names nothing else.
                int whole = end - start
                def shape = shapes.get(end)
                if (shape == null || start < shape[1]) {
                    int cut = end
                    while (cut > start && ",;.})]\\".indexOf(src.substring(cut - 1, cut)) >= 0) cut--
                    int last = cut - 1
                    while (last >= start && "0123456789=+/_~.)]}".indexOf(src.substring(last, last + 1)) < 0) last--
                    shape = [cut, start, last]
                    shapes.put(end, shape)
                }
                end = Math.max(shape[0], start)
                any = any || shape[2] >= start || (password ? whole >= 6 : end - start >= 16) || name ==~ /(?i)x-.*(?:secret|passw(?:or)?d|pwd|key)/
                if (!any) end = start
            }
            if (listed > end) end = listed
            end > start ? [start, end] : null
        }
        List spans = []
        // key=, sig= and auth= are ordinary words elsewhere, so they count only right before the value. A plain key=status stays.
        def plain = src =~ /\G(?i:[a-z]{0,15})[^\w\s&"'@$%-]?+(?=[\s&"']|\z)/
        // A device attribute or setting is a {name, ..., value} row (dataType for an attribute, type for a setting), so the name to
        // judge is a value itself, before or after the one to hide. A JSON row's keys are double-quoted; a single-quoted or
        // Groovy-map ([name:x, value:y]) row's are not. A Groovy map's value is unquoted and runs to the next entry or the close;
        // a ] or } inside it (ab}cd) is part of the value, and so is one that cannot close the row's own bracket (a } in [ ]).
        String rowGap = /(?:\\*+")?+[^{}]{0,256}?"/
        // A loose row ends at its own bracket, so the next row's name is not read; a list inside it ([on, off]) is crossed whole.
        // The gap stops at the first key that fits, read as a possessive loop: a lazy group recurses once per character.
        def looseGap = { String stop -> /(?:\\*+')?+(?:(?!(?<![\w.-])\\*+'?+${stop})(?:[^{}\[\]]|\[[^{}\[\]]{0,64}+\])){0,256}+(?<![\w.-])\\*+'?+/ }
        def rowValue = src =~ /\G\\*+"([\w. -]++)${rowGap}(?:current)?[vV]alue\\*+"\s*+:\s*+/
        def rowName = src =~ /\G${rowGap}name\\*+"\s*+:\s*+\\*+"([\w. -]++)\\*+"/
        String valueKey = /(?:current)?[vV]alue\\*+'?+\s*+:/
        String nameKey = /name\\*+'?+\s*+:\s*+\\*+'?+[\w. -]/
        def looseValue = src =~ /\G\\*+'?+([\w. -]++)${looseGap(valueKey)}(?:current)?[vV]alue\\*+'?+\s*+:\s*+/
        def looseName = src =~ /\G${looseGap(nameKey)}name\\*+'?+\s*+:\s*+\\*+'?+([\w. -]++)/
        String entryEnd = /,(?![ \t]*+'?+[\w.-]++'?+[ \t]*+:)/
        // A bracket pair inside the value (correct[ bracket] horse) is crossed whole, so its closer does not end the row.
        String inner = /\[[^\[\]{}\r\n]{0,64}+\]|\{[^\[\]{}\r\n]{0,64}+\}/
        def mapValue = src =~ /\G(?:${inner}|[^,\]}\r\n]|[\]}](?![\s,\])}]|\z)|${entryEnd})++/
        Map mapValues = ["[": src =~ /\G(?:${inner}|[^,\]\r\n]|\](?![\s,\])}]|\z)|${entryEnd})++/, "{": src =~ /\G(?:${inner}|[^,}\r\n]|\}(?![\s,\])}]|\z)|${entryEnd})++/]
        // A loose row's value runs to its entry's end, so a quote that closes before it (value:'correct' horse) is part of it.
        def closesEntry = src =~ /\G\\*+['"][ \t]*+(?:[,\]}]|\z)/
        def looseQuoted = { int from -> def q = quoted(from, true); q && matchAt(closesEntry, q[1]) ? q : null }
        // The bracket that opens the row holding `at`, crossing lists inside it; null when none is near.
        // A closer of the other kind (Kitchen } sensor in a [ ] row) is text, not a list.
        def opener = { int at ->
            List closers = []
            for (int i = at - 1; i >= 0 && i >= at - 512; i--) {
                String c = src.substring(i, i + 1)
                if (c == "]" || c == "}") closers << c
                else if (c == "[" || c == "{") {
                    String close = c == "[" ? "]" : "}"
                    while (closers && closers[-1] != close) closers.remove(closers.size() - 1)
                    if (!closers) return c
                    closers.remove(closers.size() - 1)
                }
            }
            null
        }
        // The unquoted map value at `from` in the row whose key is at `at`; with no row bracket found, the longer reading hides more.
        def mapSpan = { int at, int from ->
            int end = runEnd(mapValue, from)
            if (end < 0) return null
            if (end < src.length() && "]}".contains(src.substring(end, end + 1))) {
                def own = mapValues.get(opener(at))
                end = own != null ? runEnd(own, from) : Math.max(runEnd(mapValues["["], from), runEnd(mapValues["{"], from))
            }
            [from, end]
        }
        // Two words count as one name before code, pin or key: "lock code: 1234".
        def atom = src =~ /\G[^\s,()\[\]{}"'\\]++/
        def key = src =~ /(?<![\w.-])((?:\w++[ \t]++(?=(?:codes?|pins?|keys?)\b))?+[\w.-]++)(\\*+["']?+)(\s*+(?::=|=>(?=[\s"'\\])|[:=])\s*+)/
        int pos = 0
        while (key.find(pos)) {
            String name = key.group(1)
            String sep = key.group(3)
            boolean json = key.group(2).length() > 0
            pos = key.end()
            // An escaped line break before a name (\npin: 1234) reads as its first letter.
            if (!secret(name) && key.start() > 0 && src.substring(key.start() - 1, key.start()) == "\\" && name.length() > 1) name = name.substring(1)
            // pin == 1234 compares; password==abc, written tight, may still be a value that starts with an =.
            if (sep.endsWith("=") && src.startsWith("=", pos)) {
                while (src.startsWith("=", pos)) pos++
                if (sep != "=" || matchAt(flag, pos)) continue
            }
            def span = null
            // A quoted key reads the JSON form first; a key that is not double-quoted (none, or single) reads the loose form.
            boolean loose = !key.group(2).contains('"')
            def row = name != "name" ? null : json && matchAt(rowValue, pos) ? rowValue : loose && matchAt(looseValue, pos) ? looseValue : null
            if (row != null && secret(row.group(1))) {
                def rowSpan = row.is(rowValue) ? valueSpan(row.group(1), row.end(), ":", true) : looseQuoted(row.end()) ?: mapSpan(key.start(), row.end())
                if (rowSpan != null) spans << rowSpan
            } else if (name in ["value", "currentValue"]) {
                // A loose value may hold a comma, so the shorter reading is tried too, and all up to the row's name is hidden.
                // A JSON value that is not quoted is a number or a word, which holds none.
                def q = loose ? looseQuoted(pos) : quoted(pos, true)
                int atomEnd = q ? -1 : runEnd(atom, pos)
                for (def cand : q ? [q] : [loose ? mapSpan(key.start(), pos) : null, atomEnd < 0 ? null : [pos, atomEnd]]) {
                    row = cand == null ? null : json && matchAt(rowName, cand[1]) ? rowName : loose && matchAt(looseName, cand[1]) ? looseName : null
                    if (row != null && secret(row.group(1))) {
                        int cut = q || !loose ? -1 : src.lastIndexOf(",", row.start(1))
                        span = cut > cand[1] ? [cand[0], cut] : cand
                        break
                    }
                }
            } else if (secret(name)) {
                span = valueSpan(name, pos, sep, json)
            } else if (sep == "=") {
                def ordinary = name =~ /(?i)(?:.*([._ -]))?(?:sig|auth|(key))/
                if (ordinary.matches()) {
                    boolean bare = ordinary.group(1) == null || ordinary.group(1) == " "
                    if (matchAt(quoteOpen, pos) ? bare : !(bare && ordinary.group(2) != null && matchAt(plain, pos))) span = valueSpan(name, pos, sep, json)
                }
            }
            // pos stays: a name inside the hidden value may own a value that runs past it. A list or object holds its names.
            if (span != null) spans << span
            if (span != null && (src.startsWith("{", span[0]) || src.startsWith("[", span[0]))) pos = Math.max(pos, span[1])
        }
        // A lock's setCode takes the code as its second argument, in a call, a log line or a command's parameters.
        String second = /[\[(]\s*+[^,\[\]{}()\r\n]{0,32}+,\s*+/
        String parameters = /"parameters\\*+"\s*+:\s*+(?:\\*+"\s*+)?+/
        def isSetCode = src =~ /\G[^{}]{0,256}?"command\\*+"\s*+:\s*+\\*+"setCode\\*+"/
        [[src =~ /(?<![\w$])(?i:setCode)(?:\\*+"[^{}\[]{0,256}?${parameters}|\s*+:?+\s*+)${second}/, false], [src =~ /${parameters}${second}/, true]].each { finder, boolean commandLast ->
            int at = 0
            while (finder.find(at)) {
                at = finder.end()
                def span = quoted(at, true) ?: (matchAt(atom, at) ? [at, atom.end()] : null)
                if (span != null && (!commandLast || matchAt(isSetCode, span[1]))) spans << span
            }
        }
        // A scheme word with no header name needs a credential's shape: "Token expired at midnight" is prose. Found in the
        // original text, so a value glued to it (password:x]Bearer) does not hide the word and leave the token.
        def schemed = src =~ /(?i)\b(?:Bearer|Basic|Digest|Token)[ \t]+(?=[A-Za-z0-9._~+\/=-]*[0-9=+\/])([A-Za-z0-9._~+\/=-]{16,})/
        // Each search starts inside the last token, which may end in another scheme word and its token.
        for (int at = 0; schemed.find(at); at = schemed.start(1)) spans << [schemed.start(1), schemed.end(1)]
        StringBuilder out = new StringBuilder()
        int done = 0
        spans.sort { it[0] }.each { span ->
            if (span[0] >= done) out.append(src.substring(done, span[0])).append("<redacted>")
            done = Math.max(done, span[1])
        }
        return out.append(src.substring(done)).toString()
    }.call(null)
}

// A pasted payload is either fenced verbatim or withheld with its size named, so a reader can
// tell "nothing to show" apart from "held back".
private String _bugReportRawSection(String heading, String body, boolean includeRawLogs, boolean needsEvidence, String privacyMode) {
    if (!body) return needsEvidence ? "\n## ${heading}\n_Not provided_\n".toString() : ""
    if (!includeRawLogs) {
        int n = body.split("\n", -1).size()
        // Steering a private-mode caller at privacyMode='private' would be advice they already took.
        boolean pub = privacyMode == "public"
        String what = pub ? "omitted in public mode" : "omitted"
        String how = pub ? "re-run with privacyMode='private'" : "pass includeRawLogs=true"
        return "\n## ${heading}\n_${n} line(s) ${what} -- ${how}._\n".toString()
    }
    String fence = _bugReportFence(body)
    return "\n## ${heading}\n${fence}text\n${body}\n${fence}\n".toString()
}

def _getAllToolDefinitions_partDebugLogging() {
    return [
        // Debug Logging Tools
        [
            name: "hub_set_log_level",
            description: "Set the minimum log level threshold. Logs below this level won't be stored.",
            inputSchema: [
                type: "object",
                properties: [
                    level: [type: "string", enum: ["debug", "info", "warn", "error"], description: "Minimum log level to store"]
                ],
                required: ["level"]
            ]
        ],
        [
            name: "hub_report_issue",
            description: "File or report a bug, open a GitHub issue, request a feature/enhancement, or flag agent-behavior issues. Does NOT submit the issue itself: returns a prefilled GitHub issue link (template + title) plus the report body.[[FLAT_TRIM]] It gathers scoped recent logs and hub/version info; the user opens the link and posts. Paste real tool calls and client-host log lines rather than describing them; the result's preflight and missingContext name anything still missing.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    title: [type: "string", description: "Short bug/issue narrative. Seeds GitHub title."],
                    expected: [type: "string", description: "What should have happened."],
                    actual: [type: "string", description: "What actually happened."],
                    stepsToReproduce: [type: "string", description: "Exact repro sequence."],
                    issueType: [type: "string", enum: ["bug", "enhancement", "agent_behavior"], description: "Default bug."],
                    failingTool: [type: "string", description: "Failed MCP tool; scopes logs and title."],
                    ruleId: [type: "string", description: "Legacy custom MCP rule-engine rule id; scopes logs to it.[[FLAT_TRIM]] A native Rule Machine rule goes in nativeAppId, not here.[[/FLAT_TRIM]]"],
                    nativeAppId: [type: "string", description: "Native Rule Machine app id; scopes logs to that app.[[FLAT_TRIM]][[LEGACY]] A legacy custom MCP rule goes in ruleId.[[/LEGACY]][[/FLAT_TRIM]]"],
                    llmClient: [type: "string", description: "Host app + version, e.g. Claude Code 2.1 or Claude Desktop; ask the user, never guess."],
                    llmModel: [type: "string", description: "Model in use, e.g. Opus 5; ask if unknown."],
                    verbatimToolCalls: [type: "string", description: "EXACT failing call (tool + args JSON) and raw response text, not paraphrased.[[FLAT_TRIM]] Copy from the transcript: the wording of the real error is usually the whole diagnosis.[[/FLAT_TRIM]]"],
                    clientLogs: [type: "string", description: "Raw MCP client-host log lines for the failure window.[[FLAT_TRIM]] Claude Desktop writes mcp-server-*.log; Claude Code has its own debug log. Paste the lines, not a summary. Also takes pasted hub_get_logs output.[[/FLAT_TRIM]]"],
                    privacyMode: [type: "string", enum: ["private", "public"], description: "'public' placeholders hub name; withholds raw logs and the pasted verbatim/client-log sections.[[FLAT_TRIM]] Default private; any other value is refused.[[/FLAT_TRIM]]"],
                    includeRawLogs: [type: "boolean", description: "Private only (default true). false also hides pasted sections. Public always withholds."],
                    includeUnrelatedRecentLogs: [type: "boolean", description: "When scoped (failingTool/[[LEGACY]]ruleId/[[/LEGACY]]nativeAppId set), also attach recent logs outside that scope.[[FLAT_TRIM]] Default false, no-op when unscoped.[[/FLAT_TRIM]]"],
                    logWindowSeconds: [type: "integer", description: "Default 120."]
                ],
                required: ["title", "expected", "actual"]
            ]
        ],
    ]
}

def _readOnlyToolNames_partDebugLogging() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Diagnostics + logs (read)
        "hub_report_issue"
    ]
}

def _idempotentWriteToolNames_partDebugLogging() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // MCP self-admin + logging
        "hub_set_log_level"
    ]
}

def _toolDisplayMeta_partDebugLogging() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        hub_report_issue: [title: "Generate Diagnostic Report", summary: "Generate a comprehensive diagnostic report for bug reports."],
        hub_set_log_level: [title: "Set MCP Log Level", summary: "Set the MCP log level (debug, info, warn, error)."]
    ]
}
