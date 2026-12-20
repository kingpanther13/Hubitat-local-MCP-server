library(name: "McpDebugLoggingLib", namespace: "mcp", author: "kingpanther13", description: "MCP debug-log + bug-report tool implementations (hub_get_logs MCP modes/hub_set_log_level/hub_report_issue) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

def toolGetDebugLogs(args) {
    initDebugLogs()

    if (args.limit != null && !_isWholeNumberIn(args.limit, 0L, Integer.MAX_VALUE)) {
        throw new IllegalArgumentException("limit must be a whole number: 0 for every entry, or the most entries to return (got '${args.limit}')")
    }
    if (args.level != null && !(args.level.toString().toLowerCase() in ["trace", "debug", "info", "warn", "error", "all"])) {
        throw new IllegalArgumentException("level must be one of trace, debug, info, warn, error, all (got '${args.level}')")
    }
    // 0 = every entry: the log keeps at most 100, under the 200-entry cap.
    int limit = 50
    if (args.limit != null) limit = (args.limit as Long) == 0L ? 200 : (Math.min(args.limit as Long, 200L) as int)
    def level = args.level?.toString()?.toLowerCase() ?: "all"
    def component = args.component
    def ruleId = args.ruleId
    Map patterns = _logsPatterns(args)

    def history = getDebugLogReadResult(args)
    if (history.status == "in_progress") return history + [tool: "hub_get_logs"]
    if (history.error) throw new IllegalStateException(history.error)
    def stored = history.entries
    def logs = stored

    // Apply filters
    if (level && level != "all") {
        logs = logs.findAll { it.level == level }
    }
    if (component) {
        logs = logs.findAll { it.component?.contains(component) }
    }
    if (ruleId) {
        logs = logs.findAll { it.ruleId == ruleId }
    }
    if (patterns.list) {
        List fields = _logsSearchFields("mcp")
        logs = logs.findAll { _logsRowMatches(it as Map, fields, patterns) }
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
    def current = entries.findAll { it instanceof Map && it.generation == generation }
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
        customMcpRuleCount: getChildApps()?.size() ?: 0,
        nativeRm: _bugReportNativeRmStatus(),
        deviceCount: selectedDevices?.size() ?: 0,
        connection: _isCloudRequest() ? "cloud" : "local",
        clientSelfReport: identityError ? "unavailable (server-side identity read failed: ${identityError})".toString() : _bugReportScrubSecrets(_bugReportClientLine(client as Map)),
        protocolVersion: identityError ? "unavailable (server-side identity read failed: ${identityError})".toString() : (client?.protocolVersion ? "${client.protocolVersion} (${client.era ?: 'unknown'})" : "not reported by client"),
        llmClient: _bugReportField(args.llmClient) ?: "Not provided",
        llmModel: _bugReportField(args.llmModel) ?: "Not provided",
        settingsLines: _bugReportSettingsLines(privacyMode)
    ]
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
        def disabledGateways = nameList(settings.disabled_gateways)
        def disabledTools = nameList(settings.disabled_tools)
        def hiddenTools = (getHiddenToolNames() ?: []).collect { it.toString() }.sort()
        def extraOrigins = _configuredExtraOriginHosts()
        // Hub Security is reported as a BOOLEAN only -- the username and password stay out of
        // every report, private mode included. Every line below is posture without a locator
        // (no hostname, no token, no id), which is why the block stays in public mode.
        return [
            "- **Read tools:** ${eff(settings.enableRead, true)}",
            "- **Write tools:** ${eff(settings.enableWrite, true)}",
            "- **Developer mode:** ${eff(settings.enableDeveloperMode, false)}",
            "- **Best-practice ack required:** ${eff(settings.enableMandatoryBPS, true)}",
            "- **Legacy custom rule engine:** ${getCustomEngineMode()} (toggle ${settings.enableCustomRuleEngine == null ? 'unset' : settings.enableCustomRuleEngine.toString()})",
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
            "- **Back up before every native app edit:** ${eff(settings.backupEveryRuleWrite, false)}",
            "- **Backup storage budget (MB):** ${effNum(settings.backupBudgetMb, _itemBackupBudgetMb())}",
            "- **Hide access tokens in responses:** ${eff(settings.redactAccessTokens, false)}",
            "- **Hide credentials in responses:** ${eff(_redactsCredentials(), true)}",
            "- **Keep recent errors for bug reports:** ${eff(settings.retainReportErrors, false)}",
            "- **Max captured states:** ${effNum(settings.maxCapturedStates, getMaxCapturedStates())}",
            "- **Loop guard max executions:** ${effNum(settings.loopGuardMax, settings.loopGuardMax ?: 30)}",
            "- **Loop guard window (sec):** ${effNum(settings.loopGuardWindowSec, settings.loopGuardWindowSec ?: 60)}"
        ]
    } catch (Throwable e) {
        return ["- **Settings:** unavailable (${e.class.simpleName}: ${e.message})".toString()]
    }
}

// A pasted payload can carry its own fence, so the block opens on a longer backtick run than
// anything inside it -- otherwise the first inner fence closes the block early.
private String _bugReportFence(String text) {
    def runs = (text ?: "").findAll(/`+/)
    int longest = runs ? runs.collect { it.length() }.max() : 0
    return "`".multiply(Math.max(3, longest + 1))
}

// A prose field keeps its own line breaks: GitHub renders each one, so re-wrapping would split
// pasted code. A fence the field leaves open is closed at its end, or it would swallow the rest
// of the report. Blockquotes and list items are tracked as GitHub reads them: a fence opened in
// one closes only inside it, and a line that leaves it ends the fence there and may open another.
// A fence line inside an HTML block is text. A comment or <pre> left open swallows the rest too, so
// it is closed the same way.
private String _bugReportProse(String text) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (text == null) return null
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        // Outermost first: -1 for a blockquote, else a list item's content column.
        List containers = []
        List fenceContainers = []
        String open = null
        String openPrefix = ""
        boolean paragraph = false
        // An open HTML block: the pattern that ends it and what closes it, both blank for a block that a
        // blank line ends.
        List html = null
        // The HTML block a line opens, or null. A lone tag that is not a block tag cannot interrupt a paragraph.
        def htmlStart = { String rest, boolean inParagraph ->
            if (!rest.startsWith("<")) return null
            String tag = rest.find(/(?i)^<(?:pre|script|style|textarea)(?=[\s>]|$)/)
            if (tag) return [/(?i)<\/(?:pre|script|style|textarea)>/, "</" + tag.substring(1) + ">"]
            if (rest.startsWith("<!--")) return ["-->", "-->"]
            if (rest.startsWith("<?")) return [/\?>/, "?>"]
            if (rest.startsWith("<![CDATA[")) return [/\]\]>/, "]]>"]
            if (rest =~ /^<![A-Z]/) return [">", ">"]
            if (rest =~ /(?i)^<\/?(?:address|article|aside|base|basefont|blockquote|body|caption|center|col|colgroup|dd|details|dialog|dir|div|dl|dt|fieldset|figcaption|figure|footer|form|frame|frameset|h[1-6]|head|header|hr|html|iframe|legend|li|link|main|menu|menuitem|nav|noframes|ol|optgroup|option|p|param|section|source|summary|table|tbody|td|tfoot|th|thead|title|tr|track|ul)(?=\s|\/?>|$)/) return ["", ""]
            !inParagraph && rest =~ /^<(?:\/[A-Za-z][A-Za-z0-9-]*+\s*+|[A-Za-z][A-Za-z0-9-]*+(?:\s++[A-Za-z_:][\w.:-]*+(?:\s*+=\s*+(?:[^\s"'=<>`]++|'[^']*+'|"[^"]*+"))?+)*+\s*+\/?)>\s*+$/ ? ["", ""] : null
        }
        // A horizontal rule (- - -, * * *) is not a list.
        String rule = /(?:(?:\*[ \t]*+){3,}+|(?:-[ \t]*+){3,}+|(?:_[ \t]*+){3,}+)$/
        normalized.split("\n", -1).each { String line ->
            boolean blank = !line.trim()
            List cs = open != null ? fenceContainers : containers
            int pos = 0
            int col = 0
            // A blank line continues every list item up to the first blockquote, so none is walked.
            int quote = blank ? cs.indexOf(-1) : 0
            int matched = !blank ? 0 : quote < 0 ? cs.size() : quote
            List walked = blank ? [] : cs
            for (Object c in walked) {
                // Read no further than this container needs: the whole indent each time would be quadratic.
                List ws = _mdSkipSpace(line, pos, col, c == -1 ? col + 4 : c as int)
                if (c == -1) {
                    if (ws[1] - col > 3 || ws[0] >= line.length() || line.charAt(ws[0]) != ('>' as char)) break
                    List after = _mdSkipSpace(line, ws[0] + 1, ws[1] + 1, ws[1] + 2)
                    pos = after[0]
                    col = after[1]
                } else {
                    if (ws[1] < (c as int)) break
                    pos = ws[0]
                    col = ws[1]
                }
                matched++
            }
            if (open != null) {
                if (matched == cs.size()) {
                    List ws = _mdSkipSpace(line, pos, col)
                    String run = ws[1] - col <= 3 ? line.substring(ws[0]).find(/^(?:`{3,}+|~{3,}+)[ \t]*+$/)?.trim() : null
                    if (run && run[0] == open[0] && run.length() >= open.length()) open = null
                    return
                }
                // Fenced code has no lazy continuation: leaving the container ends the fence.
                open = null
                containers = cs.take(matched)
                paragraph = false
            } else if (html != null && matched == cs.size()) {
                String rest = line.substring(pos)
                if (html[0] ? rest =~ html[0] : !rest.trim()) html = null
                return
            } else if (matched < cs.size()) {
                html = null
                String rest = line.substring(_mdSkipSpace(line, pos, col)[0])
                // GitHub lets a lone tag open a block here, though not inside the paragraph's own container.
                if (paragraph && !blank && !htmlStart(rest, false) && !(rest =~ /^(?:>|`{3}|~{3}|#{1,6}(?:[ \t]|$)|(?:[-*+]|\d{1,9}[.)])(?:[ \t]|$)|${rule})/)) return
                containers = cs.take(matched)
                paragraph = false
            }
            boolean fresh = false
            // Mid-paragraph, an empty item or a number other than 1 is text, not a new list.
            boolean interrupts = paragraph && matched == cs.size()
            // Where the line's closing run of one rule character starts, found once to stay linear.
            int ruleFrom = line.length() - (line.reverse().find(/^[ \t]*+([-*_])(?:[ \t]*+\1)*+/)?.length() ?: 0)
            while (true) {
                List ws = _mdSkipSpace(line, pos, col)
                if (ws[1] - col > 3 || ws[0] >= line.length()) break
                if (line.charAt(ws[0]) == ('>' as char)) {
                    containers << -1
                    List after = _mdSkipSpace(line, ws[0] + 1, ws[1] + 1, ws[1] + 2)
                    pos = after[0]
                    col = after[1]
                } else {
                    if (ws[0] >= ruleFrom && line.substring(ws[0]) =~ /^${rule}/) {
                        paragraph = false
                        return
                    }
                    // A marker is at most ten characters; reading the whole rest each time would be quadratic.
                    String marker = line.substring(ws[0], Math.min(line.length(), ws[0] + 11)).find(/^(?:[-*+]|\d{1,9}[.)])(?=[ \t]|$)/)
                    if (marker == null) break
                    if (interrupts && !fresh && (!line.substring(ws[0] + marker.length()).trim() || marker.length() > 1 && !(marker ==~ /0*1[.)]/))) break
                    int markerPos = ws[0] + marker.length()
                    int markerCol = ws[1] + marker.length()
                    List after = _mdSkipSpace(line, markerPos, markerCol)
                    // Five or more spaces after the marker start indented code one column in.
                    if (after[0] >= line.length() || after[1] - markerCol > 4) after = _mdSkipSpace(line, markerPos, markerCol, markerCol + 1)
                    // An item with nothing after its marker still has its content one column past it.
                    containers << Math.max(after[1] as int, markerCol + 1)
                    pos = after[0]
                    col = after[1]
                }
                fresh = true
            }
            List ws = _mdSkipSpace(line, pos, col)
            boolean indentedCode = ws[1] - col > 3
            String rest = line.substring(ws[0])
            // A closer keeps the opener's container (quote marks, a list marker as spaces).
            def prefix = { line.substring(0, ws[0]).replaceAll(/[-*+]|\d{1,9}[.)]/) { String m -> " " * m.length() } }
            html = indentedCode ? null : htmlStart(rest, paragraph && !fresh)
            if (html != null) {
                if (html[0] && rest =~ html[0]) html = null
                openPrefix = prefix()
                paragraph = false
                return
            }
            String run = indentedCode ? null : rest.find(/^(?:`{3,}+|~{3,}+)/)
            // A backtick fence's info string cannot hold a backtick; such a line opens nothing.
            if (run != null && !(run.startsWith("`") && rest.substring(run.length()).contains("`"))) {
                open = run
                fenceContainers = new ArrayList(containers)
                openPrefix = prefix()
                paragraph = false
                return
            }
            // A heading, whether # or underlined with = or -, ends the paragraph.
            paragraph = rest && (indentedCode ? paragraph && !fresh :
                !(rest =~ /^#{1,6}(?:[ \t]|$)/) && !(paragraph && !fresh && rest =~ /^(?:=++|-++)[ \t]*+$/))
        }
        String closer = open ?: html?.getAt(1)
        return closer ? normalized + "\n" + openPrefix + closer : normalized
    }.call(null)
}

// Skips spaces and tabs (to the next multiple of four) from pos, stopping at column limit. A limit inside
// a tab leaves pos on it, so the rest of its columns still count as indentation.
private List _mdSkipSpace(String line, int pos, int col, int limit = Integer.MAX_VALUE) {
    while (pos < line.length() && col < limit) {
        char ch = line.charAt(pos)
        if (ch == (' ' as char)) col++
        else if (ch == ('\t' as char)) {
            int stop = (col.intdiv(4) + 1) * 4
            if (stop > limit) return [pos, limit]
            col = stop
        } else break
        pos++
    }
    return [pos, col]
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
    def reproSection = args.stepsToReproduce ? "\n### Steps to Reproduce\n${_bugReportProse(_bugReportScrubSecrets(args.stepsToReproduce.toString()))}\n" : ""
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
- **Rule Name:** ${ruleInfo.name ?: 'Unknown'}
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
        "\n\n### Expected\n" + _bugReportProse(_bugReportScrubSecrets(args.expected?.toString()) ?: "") +
        "\n\n### Actual\n" + _bugReportProse(_bugReportScrubSecrets(args.actual?.toString()) ?: "") +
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
- **Rules in legacy custom rule engine:** ${env.customMcpRuleCount}
- ${env.nativeRm.installed == false ? "**Native Rule Machine:** not installed (Rule Machine not detected on this hub)" : "**Native Rule Machine rules:** ${env.nativeRm.count}${env.nativeRm.error ? ' (RMUtils failure — count may be inaccurate)' : ''}"}
- **Devices exposed to MCP:** ${env.deviceCount}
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

// Credentials reach these sections through pasted transcripts and client logs, and the report is
// headed for a public issue tracker -- redact in BOTH privacy modes, not just public.
private String _bugReportScrubSecrets(String text) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (text == null) return null
        // Each pattern ends at the credential, never at the end of the line (except a Cookie header and
        // an unclosed escaped-JSON, device-row or lockCodes value, below), so evidence sitting next to a secret (the
        // following log line, a closing quote, the URL) survives.
        // Tool arguments and results are camelCase (clientSecret, peerToken, wifiPassword), and the
        // lookbehinds below stop the plain names from matching inside such a word, so a compound
        // suffix form is listed too. It is case-sensitive -- the capital marks the word boundary, and
        // the head may be capitalised too (ClientSecret, SessionToken) -- and leaves out a bare `Key`
        // suffix: deviceKey, sortKey and monkey are not credentials, at the cost of missing an
        // unusual one such as `hubKey`.
        String compoundHead = "(?-i:[a-zA-Z][a-zA-Z0-9]*(?:"
        String pwSuffixes = "Password|Passwd|Pwd"
        String camel = "${compoundHead}Secret|Token|${pwSuffixes}|ApiKey|AccessKey|SecretKey|PrivateKey))"
        String pwKeys = "password|passwd|pwd|${compoundHead}${pwSuffixes}))"
        String named = "access_token|refresh_token|id_token|auth_token|authtoken|access_key|accesskey|secret_key|secretkey|private_key|privatekey|api_key|apikey|api-key|client_secret|${camel}|secret|${pwKeys}|token|bearer"
        // The colon-separated forms below drop sig, auth and key, which are also prose words ("Unknown
        // key:", "auth: failed"). The `=` form takes them too, but key only with a credential-shaped
        // value, as `key=status` is an ordinary query parameter.
        String narrowKeys = "${named}|signature|authorization|cookie"
        // An environment variable or header carries the key as a SUFFIX (MCP_ACCESS_TOKEN=,
        // X-Client-Secret:), so a key may start right after a separator; a plain word ending in the
        // key (monkey=) is not matched. Starting at a separator, instead of matching the whole name
        // before the key, keeps a long dotted run linear, and a name of any length still works.
        String start = /(?:(?<![\w-])|(?<=[_.-]))/
        // A flag or a null field (includeToken=true, hasStoredPassword:false, password=none) holds no
        // credential, and redacting it only hides what the call asked for. It counts as a flag only where the
        // value ends (a comma or semicolon then a space or the end of the text counts), a structure
        // closes or the next field starts; `true,hunter2` is a credential that begins with a flag,
        // while `true, hunter2` (with a space) reads as a flag, then prose, and is kept: an accepted
        // cost.
        // A next field's `=` has its value (a character or a quote) right after it. Base64 padding
        // (YWJj==, aGk=) ends at a space or the end, so it ends a credential instead. A field name
        // cannot be told from a base64 value, so `= 401` after one is not taken as a field: in
        // `<base64>= 401 Unauthorized` that would leak the secret. `status= 401` after a flag is
        // redacted as a result.
        String nextField = /\\*+["']?[\w.-]+\\*+["']?[ \t]*(?::|=(?=[^=\s,;&}\])]))/
        String flagWord = "(?:true|false|null|none)"
        String notFlag = /(?!${flagWord}(?:(?![^\s"'&}\])])|[,;](?:(?!\S)|[ \t]*${nextField})))/
        // URL userinfo (https://user:pass@host, redis://:pass@host) loses only the password. The scheme
        // may not start inside a longer run of scheme characters, so a long dotted run is scanned once.
        // A pasted password can hold a raw # / ? or @, so it runs to the last @ before whitespace or a
        // quote, an angle bracket included. The cost: host:port/path/a@b loses its port and path, as
        // no @ separates a user there.
        String out = text.replaceAll(/(?i)((?<![a-z0-9+.-])[a-z][a-z0-9+.-]*+:\/\/[^\s\/?#@:"']*+:)([^\s"']*+)/) { String all, String head, String rest ->
            int at = rest.lastIndexOf("@")
            if (at <= 0) return all
            // An @ inside a query or fragment value (host:80/x?token=a@b) takes the rest of that value along:
            // its name is gone, so no later rule would know it.
            String field = rest.substring(Math.max(rest.lastIndexOf("&", at), 0), at)
            String tail = rest.substring(at)
            head + "<redacted>" + (field =~ /[?&#][^=&?#]*+=/ ? tail.replaceFirst(/^[^&#]*+/, '') : tail)
        }
        // A lock's lockCodes value holds every user code under a bare "code" key, which no rule here
        // takes alone ("code": 404 is not a credential), so the whole value goes. A quoted value
        // (escaped to any depth) ends at its opener's quote with no extra backslash before it, or at
        // the line end if left open. An object or a list ends at its matching bracket, two levels deep,
        // either kind nested in the other; one nested deeper or left open runs to the last closing
        // bracket of its opener's kind in the text, or to its end. Any other value runs to whitespace;
        // prose may follow the key too, so on the next line, or under a key written as words, such a
        // value needs a digit and is no list number ("1."). Any other plural code name (userCodes, pins)
        // is taken the same way where its value is quoted, an object or a list.
        String gap = /(?:[ \t]++|[_-])?/
        // JSON allows a line break on either side of the colon after a quoted key.
        String colon = /\s*+:\s*+/
        String codeWords = "(?:lock|user|alarm|access|door|master|admin|guest|entry|security|keypad|arm|disarm|unlock|hsm)"
        String lockCodesKey = /(?i)${start}((?:[a-z0-9]*?${codeWords}${gap}(?:codes|pins|pin_?codes)|pass${gap}codes|pins|pin${gap}codes)(?:\\*["']${colon}|\\*["']?[ \t]*[:=]\s*+))/
        out = out.replaceAll(/${lockCodesKey}((\\*)(["']))(?:(?!(?<!\\)\3\4)[^\r\n])*+((?<!\\)\3\4)?/, '$1$2<redacted>$5')
        // A quoted string inside is one unit, so a brace or bracket in a name does not end the value.
        // It may be in single quotes where it fills a key or a value, or in JSON escaped once or twice,
        // where a quote or backslash inside it carries more backslashes than its closing quote.
        String flat = /(?:(?<!\\)"[^"\\]*+(?:\\[\s\S][^"\\]*+)*+"|(?<!\\)\\"(?:\\{4}|\\{3}"|(?!\\")[^\n])*+\\"|\\{3}"(?:\\{8}|\\{7}"|(?!\\{3}")[^\n])*+\\{3}"|\\"(?:(?!\\")[^\n])*+\\"|\\"|(?<=[\[{:, ])'[^'\n]*+'(?=[ \t]*[,:\]}])|[^\[\]{}"])/
        String inner = /[\[{](?:${flat}|[\[{]${flat}*+[\]}])*+[\]}]/
        out = out.replaceAll(/${lockCodesKey}(?:[\[{](?:${flat}|${inner})*+[\]}]|\{(?:[^}]*+\})*+(?:(?<!\})[\s\S]*+)?|\[(?:[^\]]*+\])*+(?:(?<!\])[\s\S]*+)?)/, '$1<redacted>')
        out = out.replaceAll(/(?i)${start}((?:lock_?codes\\*["']?[ \t]*[:=][ \t]*|lock${gap}codes\\*["']?[ \t]*[:=][ \t]*+(?:(?:\r\n?|\n)\s*+(?!\d++[.:\/-]\d))?+(?!\d{1,9}[.)](?!\S))(?=\S{0,64}?\d)))${notFlag}(?![\[{"'\\]|<redacted>)\S++/, '$1<redacted>')
        // A device attribute is printed as a {name, dataType, value} row, so a lock code or PIN sits in
        // the value (or currentValue) of a row whose name says so, plain or escaped JSON, the name
        // before or after it, on one line or several. The run between them stays inside the row and is
        // bounded, so a long paste stays linear.
        // A compound PIN or code key (userPin, HSMPIN, master_pin, lockUserCode) names a credential too;
        // a code key with any other head (statusCode, zipCode) does not, but a passcode under any head
        // (devicePasscode) does. The words may be apart (lock code, pin-code). The cost: a board pin
        // (ledPin: 13) is hidden.
        String codeKeys = /[a-z0-9]*?(?:${codeWords}${gap}(?:codes?|pins?(?:_?codes?)?)|pass${gap}codes?)|(?-i:[a-zA-Z][a-zA-Z0-9]*(?:Pin|(?<=[a-z0-9])PIN))(?:_?codes?|s)?/
        String rowName = /(?:pins?(?:${gap}codes?)?|pass${gap}codes?|password|passwd|pwd|${codeKeys}|[a-z0-9][a-z0-9_]*_pins?)/
        String rowValue = /(?:(\2")(?:\2\\(?:\2\\|\2"|[^\\"\r\n])|(?!\2")[^\r\n])*+(\2")?|[^\s,}\]\\"]++)/
        out = out.replaceAll(/(?i)((?<!\\)(\\*)"name\2"${colon}\2"${rowName}\2"(?:(?!\2"(?:current)?value\2"\s*+:)[^{}]){0,256}+\2"(?:current)?value\2"${colon})${rowValue}/, '$1$3<redacted>$4')
        out = out.replaceAll(/(?i)((?<!\\)(\\*)"(?:current)?value\2"${colon})(?!\2"<redacted>)${rowValue}(?=(?:(?!\2"name\2")[^{}]){0,256}+\2"name\2"${colon}\2"${rowName}\2")/, '$1$3<redacted>$4')
        // A lock's setCode takes the code as its second argument, in a device command's parameters (a
        // list, or a string holding one; either side of the command name, the run between bounded) or
        // in a call or log line.
        String codeArg = /\[\s*+[^,\[\]{}()\n]{0,32}+,\s*+/
        // A quoted code runs to its own closing quote, or to the line end without one; a bare one stops
        // at a delimiter. The opening quote is group n or n + 3.
        def codeValue = { int n, String bare ->
            String level = "\\" + (n + 1)
            String close = level + "\\" + (n + 2)
            /(?:((\\*+)(["']))(?!<redacted>)(?:${level}\\(?:${level}\\|${close}|[^\\"'\r\n])|(?!${close})[^\r\n])++|(\\*+["']?)(?!<redacted>)${bare}++)/
        }
        String listCode = codeValue(3, /[^,\]\\"'\r\n]/)
        String paramsLead = /"parameters\2"${colon}(?:\\*+"[ \t]*+)?${codeArg}/
        out = out.replaceAll(/(?i)((?<!\\)(\\*)"command\2"${colon}\2"setCode\2"(?:(?!\2"parameters\2")[^{}]){0,256}+\2${paramsLead})${listCode}/, '$1$3$6<redacted>')
        out = out.replaceAll(/(?i)((?<!\\)(\\*)${paramsLead})${listCode}(?=(?:(?!\2"command\2")[^{}]){0,256}+\2"command\2"${colon}\2"setCode\2")/, '$1$3$6<redacted>')
        out = out.replaceAll(/(?i)((?<![\w$])setCode[ \t]*:?[ \t]*(?:\(|(?=\[))(?:${codeArg}|[^,\[\]{}()\n]{0,32}+,\s*+))${codeValue(2, /(?:[^\s,()\[\]"'\\]|\\++(?!["']))/)}/, '$1$2$5<redacted>')
        // A comma or semicolon inside a value is crossed, unless a space, the end of the text or the
        // next field follows it, so the rest of an inline object survives.
        String sep = /[,;](?=\S)(?!${nextField})/
        // An unquoted `=` value crosses a comma or semicolon the same way, so password=hunter2;x9 goes
        // whole while token=abc1,deviceId=5 keeps its next field; text such as token=abc1;next loses
        // ";next". A password often holds punctuation, so it crosses those too: password=foo,bar=baz
        // goes whole. It ends at `&`, and at `#` only in a URL query (?token=abc1#frag): elsewhere, a form
        // body (user=bob&password=P@ss#1) included, `#` is part of a password. So a query is scrubbed
        // first, up to its `#`. A value opening with an escaped quote is left to the quoted rule.
        // A bare key keeps a value of up to 15 letters, the last of which may be a sentence, bracket
        // or markup mark instead, as ?key=status is an ordinary parameter. Every other name takes any
        // value but a flag.
        String v = /[^&\s"',;]/
        // Only a whole placeholder is skipped: a value that merely starts with one is still taken.
        String lead = /${notFlag}(?!\\["']|<redacted>(?:(?![^&\s"'#])|[,;](?:(?!\S)|${nextField})))/
        String value = /(?:${v}|${sep})++/
        def scrubEquals = { String part ->
            part.replaceAll(/(?i)${start}(${pwKeys})=${lead}(?:${v}|[,;](?=\S))++/, '$1=<redacted>')
                .replaceAll(/(?i)${start}(${named}|authorization|cookie|signature|sig|auth)=${lead}${value}/, '$1=<redacted>')
                .replaceAll(/(?i)${start}(key)=${lead}(?!(?:[a-z]{0,15}|[a-z]{0,14}[.!?:)\]}>*`|\\])(?!${v}|${sep}))${value}/, '$1=<redacted>')
        }
        // A `?` after an earlier `=` may sit in a form value (q=why?&password=P@ss#1), so `#` ends nothing
        // there. The cost: url=https://host/x?token=abc#frag loses #frag.
        // A vertical tab holds a URL's fragment apart, so the later passes do not read it as more value.
        out = out.replaceAll(/(?<![^\s"'])[^\s"'?=&]*+\?[^\s"'#]++#?+/) { String url ->
            url.endsWith('#') ? scrubEquals(url[0..-2]) + '\u000B#' : scrubEquals(url)
        }
        out = scrubEquals(out).replace('\u000B#', '#')
        // Escaped JSON ({\"clientSecret\":\"...\"}) gets its own pass: a quote inside such a value is
        // escaped twice (\\\"). The generic rule below pairs that doubled backslash as one escape and
        // takes the \" ending \\\" as the close, leaving the rest of the value behind. Here a doubled
        // backslash escapes the next token, so only a single \" closes the value; with no close (a
        // truncated line) it runs to the line end, so the generic rule never sees it. A double-escaped
        // flag word survives, as in the quoted rule. The loop is possessive for the stack reason given
        // on the quoted rule.
        out = out.replaceAll(/(?i)${start}((?:\\")?(?:${narrowKeys})\\"${colon}\\")(?!${flagWord}\\")(?:\\\\(?:\\.|[^\\\r\n])|\\[^"\\\r\n]|[^\\"\r\n])*+(\\"|(?![^\r\n]))/, '$1<redacted>$2')
        // The quoted forms take the narrow keys after `=` or a colon. sig, auth and key are also
        // ordinary words (auth: 'failed', key = "deviceId", data-key="row1"), so they count only
        // written tight against `=` and not as the tail of a longer name.
        String keyed = /(?:${start}\\?["']?(?:${narrowKeys})(?:\\?["']${colon}|\\?["']?[ \t]*[:=][ \t]*)|(?<![\w.-])\\?["']?(?:sig|auth|key)\\?["']?=)/
        // A quoted value is a credential whatever it looks like, a quoted flag word (true, false, null,
        // none) aside. It runs to the MATCHING quote, steps over a backslash escape inside it, and takes
        // an escaped quote too, so clientSecret=\"...\" and "clientSecret": "..." are covered;
        // double-escaped JSON is the pass above. The loop is possessive: the scan is deterministic
        // anyway, and a backtracking loop overflows the stack on a value of several thousand characters.
        out = out.replaceAll(/(?i)(${keyed})(\\?["'])(?!${flagWord}\2)(?:(?!\2)(?:\\[^\r\n]|[^\\\r\n]))*+\2/, '$1$2<redacted>$2')
        // A quoted value with no closing quote (a truncated line, or a trailing backslash that escaped
        // it) is still a credential. It is redacted to the next whitespace: running to the line end
        // would take the evidence after it, and a secret rarely holds a space. The cost: prose such as
        // secret: 'twas fine loses its next word. Spaces right after the quote are skipped, so
        // password=" hunter2 is not left whole.
        out = out.replaceAll(/(?i)(${keyed}(\\?["']))(?!${flagWord}\2)(?![ \t]*<redacted>)[ \t]*\S+/, '$1<redacted>')
        // A header name (X-Client-Secret:, X-Auth-Token:, a bare Api-Key:) is not prose, but a
        // hyphenated word in a sentence ("the one-time-token: expired") looks the same. An `X-` name
        // ending in secret, password or a two-word key (api-key, access-key, secret-key, private-key)
        // names nothing but a credential, so its value goes whatever it looks like, a flag aside (the
        // strongHeader rule); so does prose after one ("X-Client-Secret: not set" loses "not"). Any
        // other header's value must look like a credential: a digit or a marker (= + / _ ~, an inner
        // dot, or an inner closing bracket), or 16+ characters. A value of up to 15
        // characters with no digit or marker (letters, `-`, and punctuation such as @ ! #) is missed
        // under any name strongHeader does not take (a token name, a bare Api-Key:, a name with no
        // `X-`), the price of leaving "X-Request-Token: missing" readable. The bare-key colon rule below
        // uses the same gate. After a scheme word (Bearer, Basic, Digest, Token) any
        // value goes: the scheme shows it is a header value. Authorization and Cookie headers have
        // their own rules below.
        // The value ends at whitespace, a quote or a closing bracket that closes a structure. A run
        // of closing brackets followed by more value (`abc)def`, `abc]]def`, `abc),def`, a leading
        // `)abc`) is part of the credential; a dot after it counts as more value only when another
        // value character follows, so a sentence ending in "abc123)." keeps its bracket.
        String hv = /(?:[^\s"',;})\]]|[})\]]++(?=[^\s"',;})\].]|\.[^\s"',;})\]]|${sep}))/
        // `plain` is a value with no credential marker, so `shaped` asks for anything else, or length.
        String plain = /[^\s"',;})\]0-9=+\/_~.]*+(?:\.(?!${hv}))?+/
        String shaped = /(?:(?!${plain}(?:${sep}${plain})*+(?!${hv}|${sep}))|(?=(?:${hv}|${sep}){16}))/
        // The name starts at `X-` with no word character or hyphen before it. The loop over its parts
        // is possessive (a backtracking group loop overflows the stack on a long hyphenated run) and
        // cannot give a part back, so a lookahead stops it before a two-word key such as Api-Key.
        // A scheme word alone before whitespace is not taken as the value: its credential may be on
        // the next line, which flattening joins to it before the second scrub.
        String strongHeader = /(?<![\w-])x-(?:(?!(?:api|access|secret|private)-key\b(?!-))[a-z0-9_]++-)*+[a-z0-9_]*?(?:secret|password|passwd|pwd|api-?key|access-?key|secret-?key|private-?key)/
        out = out.replaceAll(/(?i)(${strongHeader})[ \t]*:[ \t]*((?:Bearer|Basic|Digest|Token)[ \t]+(?!<redacted>)|${notFlag}(?!<redacted>)(?!(?:Bearer|Basic|Digest|Token)(?=\s|\z)))${hv}++(?:${sep}${hv}*+)*+/, '$1: $2<redacted>')
        // The match starts at the hyphen before the key and the name before it stays in place, so a
        // name of any length is caught and a long hyphenated run costs linear time.
        out = out.replaceAll(/(?i)((?<=[A-Za-z0-9-])-(?:${named})|(?:(?<![\w-])|(?<=-))api-key)[ \t]*:[ \t]*((?:Bearer|Basic|Digest|Token)[ \t]+(?!<redacted>)|${notFlag}(?!<redacted>)${shaped})${hv}++(?:${sep}${hv}*+)*+/, '$1: $2<redacted>')
        // Unquoted after a colon, or after an `=` with a space beside it, only a credential-SHAPED value
        // goes (the header gate above), so prose ("secret: rotated at midnight") survives. A tight `=`
        // was handled first, and a comparison (token == null) is left alone. The separator and the spacing before it are kept; one space follows it.
        String spacedSep = /([ \t]*)(:|(?<=[ \t])=(?!=)|=(?=[ \t]))[ \t]*/
        out = out.replaceAll(/(?i)${start}(${narrowKeys})(\\?["']?)${spacedSep}${notFlag}(?!<redacted>)${shaped}${hv}++(?:${sep}${hv}*+)*+/, '$1$2$3$4 <redacted>')
        // A password is often short and never prose-shaped, so the password family also goes at
        // six or more non-space characters, with or without the credential shape above.
        out = out.replaceAll(/(?i)${start}(${pwKeys})${spacedSep}${notFlag}(?!<redacted>)[^\s"']{6,}/, '$1$2$3 <redacted>')
        // A PIN, lock code or passcode is often four digits, so it goes once it holds a digit, a
        // marker or an inner dot (or runs 16+ characters), after `=` or a colon, under a plain or
        // compound key. A quoted one goes to its closing quote; an unquoted one crosses `#`, and a
        // comma or semicolon as above. The cost: a pin number in prose ("pin: 5") is hidden too;
        // "pin: high" survives. On the next line only a number of three or more digits goes, or a list of
        // them, so a list number, a date or a time there survives.
        String pinName = /${start}(pins?|pin${gap}codes?|pass${gap}codes?|${codeKeys})/
        String pinValue = /[^\s"'&,;})\]\\]/
        // More value glued on by a mark (1234#x) goes with the number; a closing mark (1234!) stays.
        String codeTail = /(?:[#@!%^*+=~?$]++${pinValue}++)?+/
        out = out.replaceAll(/(?i)${pinName}(\\?["'](?![ \t]*+:[ \t]*+\S)${colon}|\\?["']?[ \t]*[:=][ \t]*[\r\n]\s*+)\d{3,}+(?:[,;]\d++)*+(?!\w|[.:\/-]\w)${codeTail}/, '$1$2<redacted>')
        String pinKey = /${pinName}(\\?["']?[ \t]*[:=][ \t]*)/
        String quotedPin = /(?:(?!\3)(?:\\[^\r\n]|[^\\\r\n]))/
        out = out.replaceAll(/(?i)${pinName}(\\?["']${colon}|\\?["']?[ \t]*[:=][ \t]*)(\\?["'])(?!${flagWord}\3|<redacted>)(?=(?:(?!\3)(?:\\[^\r\n]|[^\\\r\n0-9+\/=_~]))*+[0-9+\/=_~])${quotedPin}*+\3/, '$1$2$3<redacted>$3')
        out = out.replaceAll(/(?i)${pinKey}(\\?["']?)${notFlag}(?!<redacted>)(?=${pinValue}{0,15}?(?:[0-9+\/=_~]|\.${pinValue})|${pinValue}{16})(?:${pinValue}|${sep})++/, '$1$2$3<redacted>')
        // The rules above take one value, so the rest of a bare list goes here: after a plural name any
        // run of numbers of three or more digits, on one line or one per line, with a bullet or a slot
        // number before each; after a single name only numbers joined by a comma, a semicolon or "and".
        String codeNumber = /\d{3,}+(?!\w|[.:\/-]\w)${codeTail}/
        String codeMark = /(?:[-*+][ \t]++|\d{1,3}(?:[.)](?=[ \t])|[:=])[ \t]*+)/
        String joiner = /[ \t]*+(?:[,;&]|and\b)[ \t]*+/
        out = out.replaceAll(/${lockCodesKey}${codeMark}${codeNumber}/, '$1<redacted>')
        out = out.replaceAll(/${lockCodesKey}<redacted>(?:(?:${joiner}|[ \t]*+)(?:(?:\r\n?|\n)[ \t]*+)?+${codeMark}?+${codeNumber})++/, '$1<redacted>')
        out = out.replaceAll(/(?i)${pinName}(\\?["']?[ \t]*[:=]\s*+<redacted>)(?:${joiner}(?:(?:\r\n?|\n)[ \t]*+)?+${codeNumber})++/, '$1$2')
        // Keep the scheme word and whatever follows the credential (a closing quote, a URL). Two
        // passes: with a scheme word, then without one, so no replacement depends on an absent group.
        out = out.replaceAll(/(?i)((?:Proxy-)?Authorization:[ \t]*(?:Bearer|Basic|Digest|Token)[ \t]+)[^\s"']+/, '$1<redacted>')
        out = out.replaceAll(/(?i)((?:Proxy-)?Authorization:[ \t]*)(?!(?:Bearer|Basic|Digest|Token)\b)[^\s"']+/, '$1<redacted>')
        // A cookie header value ends at a quote or the line end, so the quote closing a pasted command
        // -- and the URL after it -- survive.
        out = out.replaceAll(/(?i)((?:Set-)?Cookie:[ \t]*)[^"'\r\n]+/, '$1<redacted>')
        // A bare scheme redacts the same credential shape only: "Token expired-at-midnight-rotation"
        // and "Basic authentication failed" are prose.
        out = out.replaceAll(/(?i)\b(Bearer|Basic|Digest|Token)[ \t]+(?=[A-Za-z0-9._~+\/=-]{16,})(?=[A-Za-z0-9._~+\/=-]*[0-9=+\/])[A-Za-z0-9._~+\/=-]{16,}/, '$1 <redacted>')
        return out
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
                    nativeAppId: [type: "string", description: "Native Rule Machine app id; scopes logs to that app.[[FLAT_TRIM]] A legacy custom MCP rule goes in ruleId.[[/FLAT_TRIM]]"],
                    llmClient: [type: "string", description: "Host app + version, e.g. Claude Code 2.1 or Claude Desktop; ask the user, never guess."],
                    llmModel: [type: "string", description: "Model in use, e.g. Opus 5; ask if unknown."],
                    verbatimToolCalls: [type: "string", description: "EXACT failing call (tool + args JSON) and raw response text, not paraphrased.[[FLAT_TRIM]] Copy from the transcript: the wording of the real error is usually the whole diagnosis.[[/FLAT_TRIM]]"],
                    clientLogs: [type: "string", description: "Raw MCP client-host log lines for the failure window.[[FLAT_TRIM]] Claude Desktop writes mcp-server-*.log; Claude Code has its own debug log. Paste the lines, not a summary. Also takes pasted hub_get_logs output.[[/FLAT_TRIM]]"],
                    privacyMode: [type: "string", enum: ["private", "public"], description: "'public' placeholders hub name; withholds raw logs and the pasted verbatim/client-log sections.[[FLAT_TRIM]] Default private; any other value is refused.[[/FLAT_TRIM]]"],
                    includeRawLogs: [type: "boolean", description: "Private only (default true). false also hides pasted sections. Public always withholds."],
                    includeUnrelatedRecentLogs: [type: "boolean", description: "When scoped (failingTool/ruleId/nativeAppId set), also attach recent logs outside that scope.[[FLAT_TRIM]] Default false, no-op when unscoped.[[/FLAT_TRIM]]"],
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
