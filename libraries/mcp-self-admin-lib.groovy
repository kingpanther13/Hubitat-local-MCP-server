library(name: "McpSelfAdminLib", namespace: "mcp", author: "kingpanther13", description: "MCP self-administration tool implementations (hub_update_mcp_settings + the hub_update_package Developer Mode deploy) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

def toolUpdateMcpSettings(args) {
    // IllegalArgumentException (not IllegalStateException) so the dispatcher routes this
    // through handleToolsCall's IllegalArgumentException branch (an isError validation result) — same exception
    // type the other gates throw (requireDestructiveConfirm, the central master gate).
    // Toggle-off is a config refusal, not an unexpected runtime error worth a stack trace.
    if (!settings.enableDeveloperMode) {
        throw new IllegalArgumentException("Developer Mode tools are disabled. Enable 'Developer Mode Tools' in MCP rule app settings to use hub_update_mcp_settings.")
    }
    requireDestructiveConfirm(args.confirm)

    if (args.clientToken != null) {
        if (args.settings) throw new IllegalArgumentException("Send clientToken on its own, without settings.")
        return _mcpClientTokenOperation(args.clientToken)
    }
    if (!args.settings || !(args.settings instanceof Map) || args.settings.isEmpty()) {
        throw new IllegalArgumentException("settings must be a non-empty map of {settingName: newValue}, or pass clientToken instead")
    }

    // Every input on the app's pages is writable except the blocked ones; the type, range and options of each come
    // from the page's own definition. selectedDevices routes to _validateMcpDeviceScope: it is a device list
    // with its own id validation and lockout guard.
    Set blocked = _mcpSettingsBlocked()
    Map inputs = null
    boolean advancedRead = false
    def updates = [:]
    def types = [:]
    def previous = [:]   // each scalar key's stored value before this call (null: never set, so its default applied); selectedDevices is not recorded
    boolean hasDeviceScope = false
    def deviceScopeRaw = null
    args.settings.each { key, value ->
        def keyStr = key.toString()
        if (keyStr == "selectedDevices") {
            hasDeviceScope = true
            deviceScopeRaw = value
            return  // continue the each-closure
        }
        if (blocked.contains(keyStr)) {
            throw new IllegalArgumentException("Setting '${keyStr}' can only be changed on the MCP Rule Server app page in the hub UI. Blocked here: ${(blocked as List).sort().join(', ')}.")
        }
        if (inputs == null) inputs = _mcpSettingInputs(mainPage())
        if (!advancedRead && !inputs.containsKey(keyStr)) {
            // The option lists left empty are those of blocked settings; filling them reads the hub's app list.
            inputs.putAll(_mcpSettingInputs(_advancedPage([options: [:]], [gateways: [:], tools: [:]])))
            advancedRead = true
        }
        Map input = inputs.get(keyStr) instanceof Map ? inputs.get(keyStr) as Map : null
        if (input == null || input.type == "button") {
            def known = (inputs.findAll { k, v -> v?.type != "button" && !blocked.contains(k) }.keySet() as List).sort()
            throw new IllegalArgumentException("'${keyStr}' is not a setting on the MCP Rule Server app's pages. A setting the page shows only while another is on appears once that one is set. Settings: ${known.join(', ')}.")
        }
        def coerced = coerceSettingValue(keyStr, value, input)
        String ownTransportKey = _isCloudRequest() ? "enableCloudAccess" : "enableLocalAccess"
        if (keyStr == ownTransportKey && coerced == false) {
            throw new IllegalArgumentException("Refusing to set '${keyStr}' to false over the connection it controls: this request arrived through it, so the change would lock this client out. Turn it off from the other connection or the MCP Rule Server app page on the hub.")
        }
        types.put(keyStr, input.type.toString())
        previous.put(keyStr, settings?.get(keyStr))
        updates.put(keyStr, coerced)
    }

    // selectedDevices is VALIDATED FIRST (still no write): _validateMcpDeviceScope does its own
    // atomic id validation (one unknown id throws) and the lockout guard up front, so a bad device
    // list rejects the whole batch before ANY write -- scalar or scope -- lands. A runtime fetch
    // failure returns a [success:false] envelope (no throw); surface it as-is so nothing is written.
    def deviceScopeResult = null
    if (hasDeviceScope) {
        deviceScopeResult = _validateMcpDeviceScope(deviceScopeRaw)
        if (deviceScopeResult?.success != true) {
            return deviceScopeResult
        }
    }

    // ===== APPLY PHASE =====
    // Reached only after ALL validation (scalar coerce/sub-validation + scope) has passed, so this
    // is validate-everything-then-apply: nothing above this line writes hub state.
    //
    // NOT fully atomic: Hubitat exposes no rollback primitive, so once the apply phase begins, a
    // later write throwing leaves earlier writes persisted (e.g. the scope write lands, then a scalar
    // write throws -> the scope change stays). This is a narrow window BECAUSE all validation is
    // already complete by here -- the remaining app.updateSetting calls write pre-validated, type-
    // coerced values. The audit ordering below reflects this: the "applied" lines fire only AFTER all
    // writes complete, so an audit can never over-claim success on a partially-applied batch.

    // Two-phase audit so post-mortem investigators can distinguish "validation accepted N
    // keys" (attempted) from "all N writes landed" (applied). Both fire at WARN.
    mcpLog("warn", "developer-mode", "hub_update_mcp_settings: attempted=${updates}")
    if (hasDeviceScope) {
        mcpLog("warn", "developer-mode", "hub_update_mcp_settings selectedDevices: attempted mode=${deviceScopeResult.mode} resulting=${deviceScopeResult.resultIds} added=${deviceScopeResult.added} removed=${deviceScopeResult.removed}")
        // WRITE the device-access scope: re-scope the selectedDevices capability multi-select. The
        // single-device wizard paths write [type:"capability.*", value:<id>]; the multi-select takes
        // the SAME type with a List value. Ids are the String form the hub accepts. Done here (in the
        // apply phase) rather than inside the validate helper so no write happens until every
        // validation passed. The "applied" audit for this is deferred to AFTER the scalar loop below.
        // The hub keeps a deleted device in the stored input (Troubleshooting Center lists it as a
        // missing selection) and updateSetting leaves it there; clearing the input first drops it.
        app.removeSetting("selectedDevices")
        app.updateSetting("selectedDevices", [type: "capability.*", value: deviceScopeResult.resultIds])
    }

    // Apply each scalar update via app.updateSetting() — the documented Hubitat sandbox API for
    // self-modifying app settings. mcpLogLevel needs special handling:
    // The small logging config and JVM threshold mirror are updated together.
    //
    // Apply order is intentional: app.updateSetting calls first, then mcpLogLevel last via
    // toolSetLogLevel. If toolSetLogLevel ever evolves to throw on an unexpected condition,
    // the rest of the batch has already landed. Per-key validation above is the primary
    // safeguard; this ordering is belt-and-suspenders.
    updates.each { key, value ->
        if (key == "mcpLogLevel") {
            // Delegate to existing helper — it updates both state cache + setting
            toolSetLogLevel([level: value.toString()])
        } else {
            app.updateSetting(key, [type: types.get(key), value: value])
        }
    }
    // The app page's Done runs updated(), which drops the kept errors when retention is turned off; this write does not.
    if (updates.containsKey("retainReportErrors") && updates.retainReportErrors != true) atomicState.remove("reportErrors")

    // "applied" audits fire only now -- after EVERY write (scope + scalars) has completed -- so a
    // scalar write that throws mid-loop can never leave a falsely-reassuring "applied" line behind.
    mcpLog("warn", "developer-mode", "hub_update_mcp_settings: applied=${updates}")
    if (hasDeviceScope) {
        mcpLog("warn", "developer-mode", "hub_update_mcp_settings selectedDevices: applied mode=${deviceScopeResult.mode} authorizedCount=${deviceScopeResult.resultIds.size()}")
    }

    def updateCount = updates.size() + (hasDeviceScope ? 1 : 0)
    def settingWord = updateCount == 1 ? "setting" : "settings"
    // The base "...may need to reconnect to refresh cached tool schemas..." advisory only applies
    // when a scalar key that reshapes tools/list actually changed. Append it conditionally so a
    // device-scope-only (or non-schema scalar) batch doesn't carry a spurious schema-reconnect
    // note -- and so a combined scalar+scope batch doesn't double up (the device-scope message
    // already carries its own device-visibility reconnect advisory).
    // Settings that reshape tools/list (the catalog or its advertised schemas). The blocked ones never land here.
    def schemaAffectingKeys = ["enableRead", "enableCustomRuleEngine", "enableCustomRuleReadOnly", "useGateways", "enableHubToolNumber", "hubToolNumber"] as Set
    def touchedSchemaKey = updates.keySet().any { schemaAffectingKeys.contains(it) }
    def message = "Updated ${updateCount} ${settingWord}."
    if (touchedSchemaKey) {
        message += " MCP clients (Claude Code, etc.) may need to reconnect to refresh cached tool schemas: this change reshapes the tool list."
    }
    def result = [
        success: true,
        updated: updates,
        previous: previous,
        message: message
    ]
    if (hasDeviceScope) {
        // Fold the device-scope outcome under its own sub-key so a caller sees the resulting
        // authorized set + added/removed diff (and the applied mode) alongside the scalar updates.
        result.selectedDevices = [
            mode: deviceScopeResult.mode,
            authorizedDeviceIds: deviceScopeResult.authorizedDeviceIds,
            authorizedCount: deviceScopeResult.authorizedCount,
            added: deviceScopeResult.added,
            removed: deviceScopeResult.removed,
            removedMissing: deviceScopeResult.removedMissing
        ]
        if (deviceScopeResult.missingWarning) result.selectedDevices.warning = deviceScopeResult.missingWarning
        result.message = result.message + " " + deviceScopeResult.message
    }
    return result
}

// Per-client access tokens through the Developer Mode tool: the same operations as the Advanced
// page (the page buttons share these helpers). Only the main token reaches it -- the tool cannot
// be granted to a client -- so returning tokens here gives nothing the caller lacks.
private Map _mcpClientTokenOperation(op) {
    Map result = _mcpClientTokenResult(op)
    // redactAccessTokens masks the URLs on the way out; mask the bare tokens the same way.
    if (settings.redactAccessTokens == true) {
        String marker = "***redacted (access token)***"
        if (result.token) result.token = marker
        if (result.clients instanceof List) result.clients = result.clients.collect { it + [token: marker] }
    }
    return result
}

private Map _mcpClientTokenResult(op) {
    if (!(op instanceof Map)) throw new IllegalArgumentException("clientToken must be an object: {action: list|create|update|rotate|revoke|revokeUntracked, clientId?, label?, access?}")
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def unknownKeys = op.keySet().findAll { !(it in ["action", "clientId", "label", "access"]) }
        if (unknownKeys) throw new IllegalArgumentException("Unknown clientToken keys: ${unknownKeys.sort()}. Allowed: action, clientId, label, access. Nothing was changed.")
        String action = op.action?.toString()
        String id = op.clientId?.toString()
        // A key the action does not use would be dropped while the call reports success.
        def takes = [create: ["action", "label", "access"], update: ["action", "clientId", "access"],
                     rotate: ["action", "clientId"], revoke: ["action", "clientId"],
                     list: ["action"], revokeUntracked: ["action"]].get(action)
        def unused = takes ? op.keySet().findAll { !(it in takes) } : null
        if (unused) throw new IllegalArgumentException("clientToken action '${action}' does not take: ${unused.sort().join(', ')}. It takes: ${takes.join(', ')}. Nothing was changed.")
        if (action in ["update", "rotate", "revoke"]) {
            if (!id) throw new IllegalArgumentException("clientToken.clientId is required for action '${action}' (see action 'list').")
            if (!_clientTokens().containsKey(id)) throw new IllegalArgumentException("No client token with clientId ${id} (see action 'list').")
        }
        if (op.access != null && !(op.access instanceof Map)) throw new IllegalArgumentException("clientToken.access must be an object: {tools, read, write, local, cloud, toolNumber}.")
        switch (action) {
            case "revokeUntracked":
                return _revokeUntrackedAccessTokens()
            case "list":
                def clients = _clientTokens().collect { cid, c ->
                    [clientId: cid.toString(), label: c?.label, token: c?.token, access: _clientAccessView(cid.toString())]
                }
                return [success: true, clients: clients.sort { it.clientId.isInteger() ? (it.clientId as Integer) : 0 },
                        untrackedTokens: _untrackedAccessTokens().size()]
            case "create":
                // Validated before the token exists, so a bad access map creates nothing.
                if (op.access) _clientAccessWrites("0", op.access as Map)
                def created = _createClientToken(op.label?.toString())
                if (!created.success) return created
                String newId = created.clientId.toString()
                if (op.access) _clientAccessWrites(newId, op.access as Map).each { name, value -> app.updateSetting(name, value) }
                mcpLog("warn", "developer-mode", "hub_update_mcp_settings clientToken: created client '${created.label}' (id ${newId})")
                return created + [access: _clientAccessView(newId),
                                  localUrl: "${getFullLocalApiServerUrl()}/mcp?access_token=${created.token}".toString(),
                                  cloudUrl: "${getFullApiServerUrl()}/mcp?access_token=${created.token}".toString()]
            case "update":
                if (!op.access) throw new IllegalArgumentException("clientToken.access is required for action 'update'.")
                def writes = _clientAccessWrites(id, op.access as Map)
                writes.each { name, value -> app.updateSetting(name, value) }
                mcpLog("warn", "developer-mode", "hub_update_mcp_settings clientToken: updated access of client id ${id}: ${writes.keySet().sort()}")
                return [success: true, clientId: id, label: _clientTokens().get(id)?.label, access: _clientAccessView(id)]
            case "rotate":
                def rotated = _rotateClientToken(id)
                if (rotated.success) mcpLog("warn", "developer-mode", "hub_update_mcp_settings clientToken: rotated client id ${id}")
                return rotated
            case "revoke":
                def revoked = _revokeClientToken(id)
                if (revoked.success) mcpLog("warn", "developer-mode", "hub_update_mcp_settings clientToken: revoked client id ${id}")
                return revoked
            default:
                throw new IllegalArgumentException("clientToken.action must be one of list, create, update, rotate, revoke, revokeUntracked (got: ${action}).")
        }
    }.call(null)
}

// VALIDATE + COMPUTE a device-access scope change to selectedDevices (no write). Used by
// toolUpdateMcpSettings when the settings batch carries a selectedDevices key. selectedDevices is
// one of the self-admin settings, but it routes here instead of the generic scalar coerce/allowlist
// path BECAUSE its wire format is a capability.* multi-select (it needs a List write,
// app.updateSetting("selectedDevices", [type:"capability.*", value:<List>]), which coerceSettingValue
// cannot produce) and its safety semantics (atomic id validation against the hub + a self-lockout
// guard) have no analogue among the scalar settings. NO dev-mode/confirm gate inside -- the caller
// already gated those.
//
// This function ONLY validates + computes; it does NOT call app.updateSetting and does NOT emit the
// "applied" audit. The caller performs the write in its apply phase, so nothing is written until
// EVERY validation (scalar + scope) has passed (true all-validate-then-all-apply atomicity).
//
// Accepts the structured value {mode: "replace"|"add"|"remove" (default "replace"),
// ids: [<id strings>] (required), allowEmpty: <bool, default false>}, OR a bare array shorthand
// (selectedDevices: ["1","2"] == {mode:"replace", ids:["1","2"]}). replace sets the authorized set
// to exactly ids; add unions; remove subtracts. All three are idempotent for fixed ids.
//
// Returns [success:true, mode, resultIds, added, removed, authorizedDeviceIds, authorizedCount,
// message] on success; returns [success:false, error, note] for a runtime fetch failure; throws
// IllegalArgumentException for caller-recoverable validation errors. Touches no hub state.
private Map _validateMcpDeviceScope(scopeValue) {
    // Accept a bare array (replace shorthand) or a structured {mode, ids, allowEmpty} object.
    def mode = "replace"
    def rawIds
    def allowEmpty = false
    if (scopeValue instanceof List) {
        rawIds = scopeValue
    } else if (scopeValue instanceof Map) {
        def unknownKeys = scopeValue.keySet().findAll { !(it in ["mode", "ids", "allowEmpty"]) }
        if (unknownKeys) throw new IllegalArgumentException("Unknown selectedDevices keys: ${unknownKeys.sort()}. Allowed: mode, ids, allowEmpty. Nothing was changed.")
        mode = (scopeValue.mode == null) ? "replace" : scopeValue.mode.toString().trim()
        rawIds = scopeValue.ids
        allowEmpty = (scopeValue.allowEmpty == true)
    } else {
        throw new IllegalArgumentException("selectedDevices must be an array of device ID strings, or an object {mode, ids, allowEmpty}")
    }

    if (!(mode in ["replace", "add", "remove"])) {
        throw new IllegalArgumentException("selectedDevices mode must be one of: replace, add, remove (got: '${mode}')")
    }
    if (rawIds == null || !(rawIds instanceof List)) {
        throw new IllegalArgumentException("selectedDevices ids is required and must be an array of device ID strings")
    }
    // Normalize every requested id to its String form up front (the hub returns Long ids; MCP
    // callers send strings/ints). Reject a non-scalar or blank-after-trim element before any hub call.
    def requestedIds = []
    rawIds.each { raw ->
        if (raw == null || raw instanceof Map || raw instanceof List) {
            throw new IllegalArgumentException("selectedDevices ids entries must be device ID strings or integers, got: ${raw}")
        }
        def s = raw.toString().trim()
        if (!s) {
            throw new IllegalArgumentException("selectedDevices ids entries must be non-empty device IDs")
        }
        if (!requestedIds.contains(s)) requestedIds << s
    }

    // Current authorized set = the ids on the selectedDevices input. Normally a
    // List<DeviceWrapper>; tolerate raw String/Number ids defensively too. FAIL LOUD on an element
    // that resolves to neither (no .id, not a scalar) -- silently dropping it would shrink the scope
    // without telling anyone (this is the current-scope read, so it guards against corrupt stored
    // state). Per the AGENTS.md error contract: surface, don't swallow.
    def currentIds = (settings.selectedDevices ?: []).collect { dev ->
        def id = (dev instanceof String || dev instanceof Number) ? dev.toString() : dev?.id?.toString()
        if (id == null) {
            throw new IllegalArgumentException("settings.selectedDevices contains an unrecognized element (neither a device with an id nor a String/Number id): ${dev}. Nothing was changed.")
        }
        id
    } as List
    def currentSet = currentIds as Set

    // ATOMIC validation: for replace/add, every requested id must be a device on the hub's Devices
    // page, checked before any write so one bad id cannot leave a half-applied scope. remove does
    // not validate: removing an absent or since-deleted id is a harmless no-op.
    if (mode in ["replace", "add"] && !requestedIds.isEmpty()) {
        Set hubDeviceIds
        try {
            hubDeviceIds = _readDevicesPage().collect { it.id } as Set
        } catch (IllegalStateException e) {
            // isError so handleToolsCall surfaces it as an error: validation failed and nothing was written.
            return [success: false, isError: true, error: "The hub's device list (/hub2/devicesList) could not be read to validate selectedDevices: ${e.message}".toString(),
                    note: "Retry; if it persists check the hub's Devices page. Nothing was changed."]
        }
        def unknown = requestedIds.findAll { !hubDeviceIds.contains(it) }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Unknown device id(s): ${unknown.join(', ')}. Use hub_list_devices(scope='all') to see valid ids. Nothing was changed.")
        }
    }

    // Compute the resulting set per mode. add uses a Set-backed union (LinkedHashSet) so the dedupe
    // is O(n) instead of O(n*m) -- current ids first (insertion order), then the new requested ids.
    def resultIds
    switch (mode) {
        case "replace": resultIds = new ArrayList(requestedIds); break
        case "add":     def u = new LinkedHashSet(currentIds); u.addAll(requestedIds); resultIds = new ArrayList(u); break
        case "remove":  resultIds = currentIds.findAll { !requestedIds.contains(it) }; break
    }
    def resultSet = resultIds as Set

    // Self-lockout guard: an empty resulting set blinds the MCP server to every selected device
    // (only MCP-managed virtual devices would remain reachable). Same footgun class as why
    // enableWrite/enableDeveloperMode are excluded from the scalar allowlist -- require an explicit
    // allowEmpty:true to proceed. A scope that is already empty loses nothing: the hub hides deleted
    // devices, so a setting that holds only those reads as empty and can still be cleared.
    if (resultSet.isEmpty() && !currentSet.isEmpty() && !allowEmpty) {
        throw new IllegalArgumentException("Refusing to empty the MCP device-access scope: the resulting set is empty, which blinds the MCP server to every selected device. Pass selectedDevices.allowEmpty:true to confirm you intend to clear the scope.")
    }

    def added = (resultSet - currentSet) as List
    def removed = (currentSet - resultSet) as List
    // Deleted devices the hub still keeps in the input; settings.selectedDevices hides them and the write drops them.
    def removedMissing = []
    String missingWarning = null
    try {
        String body = hubInternalGet("/installedapp/configure/json/${app.id}")
        if (!body?.trim()) throw new IllegalStateException("the hub returned an empty page")
        def page = new groovy.json.JsonSlurper().parseText(body)
        removedMissing = (page?.missingDeviceSelections ?: []).findAll { it?.inputName == "selectedDevices" && it?.deviceId != null }
            .collect { it.deviceId.toString() }.unique()
    } catch (Exception e) {
        missingWarning = "The app page could not be read to list the deleted devices this write drops from the setting (${e.message}). They are dropped all the same.".toString()
    }

    // Proper singular/plural for the human-readable message (1 device vs 2 devices).
    def dw = { n -> n == 1 ? "device" : "devices" }
    return [
        success: true,
        mode: mode,
        resultIds: resultIds,
        authorizedDeviceIds: resultIds,
        authorizedCount: resultIds.size(),
        added: added,
        removed: removed,
        removedMissing: removedMissing,
        missingWarning: missingWarning,
        message: "MCP device-access scope updated (mode=${mode}): ${resultIds.size()} ${dw(resultIds.size())} authorized, ${added.size()} ${dw(added.size())} added, ${removed.size()} ${dw(removed.size())} removed${removedMissing ? ", ${removedMissing.size()} deleted ${dw(removedMissing.size())} cleared from the setting" : ""}. Device visibility changed -- MCP clients may need to reconnect to refresh which devices are exposed."
    ]
}

// Settings an agent must not change: they could cut off this tool or its write path, or weaken a protection
// (Protected apps, Origin validation). Every other setting on the app's pages is writable.
private Set _mcpSettingsBlocked() {
    return ["enableWrite", "enableDeveloperMode", "disabled_tools", "disabled_gateways",
            "protectedAppIds", "additionalAllowedOrigins"] as Set
}

// The inputs a page of this app declares, name -> input, from what its page method returns.
private Map _mcpSettingInputs(page) {
    Map inputs = [:]
    (page?.sections ?: []).each { section ->
        (section?.input ?: []).each { input -> if (input?.name) inputs.put(input.name.toString(), input) }
    }
    return inputs
}

// A value in the type its input takes, within the input's range and options. A JSON-RPC client may send "true" or
// "50" as strings, and a bool written as the string "false" would read as true.
private coerceSettingValue(String key, value, Map input) {
    if (value == null) {
        throw new IllegalArgumentException("Setting '${key}' value cannot be null")
    }
    String type = input.type?.toString()
    switch (type) {
        case "bool":
            if (value instanceof Boolean) return value
            def s = value.toString().toLowerCase()
            if (s == "true") return true
            if (s == "false") return false
            throw new IllegalArgumentException("Setting '${key}' expects a boolean (true/false), got: ${_describeValueForError(value)}")

        case "number":
        case "decimal":
            def s = value.toString()
            if (!(value instanceof Number) && !s.isBigDecimal()) {
                throw new IllegalArgumentException("Setting '${key}' expects a number, got: ${_describeValueForError(value)}")
            }
            BigDecimal n = s.toBigDecimal()
            if (type == "number" && n.remainder(BigDecimal.ONE) != BigDecimal.ZERO) {
                throw new IllegalArgumentException("Setting '${key}' expects a whole number, got: ${s}")
            }
            def range = input.range?.toString()?.split(/\.\./)
            if (range?.size() == 2 && range.every { it.isBigDecimal() } && (n < range[0].toBigDecimal() || n > range[1].toBigDecimal())) {
                throw new IllegalArgumentException("Setting '${key}' must be from ${range[0]} to ${range[1]}, got: ${s}")
            }
            return type == "number" ? (n.abs() <= Integer.MAX_VALUE ? n.intValue() : n.longValue()) : n

        case "enum":
            // A map, a list of values, or a list of one-entry maps.
            def options = input.options instanceof Map ? [input.options] : (input.options ?: [])
            List allowed = options.collectMany { it instanceof Map ? it.keySet() : [it] }*.toString()
            List chosen = input.multiple == true ? (value instanceof List ? value : [value])*.toString() : [value.toString()]
            def bad = chosen.findAll { !allowed.contains(it) }
            if (bad || (input.multiple != true && value instanceof List)) {
                throw new IllegalArgumentException("Setting '${key}' must be ${input.multiple == true ? 'a list of' : 'one of'}: ${allowed.join(', ')}; got: ${_describeValueForError(value)}")
            }
            return input.multiple == true ? chosen : chosen[0]

        case "text":
        case "textarea":
        case "string":
        case "email":
        case "phone":
            if (value instanceof Map || value instanceof List) {
                throw new IllegalArgumentException("Setting '${key}' expects text, got: ${_describeValueForError(value)}")
            }
            return value.toString()

        default:
            // A password input is refused here too: its value would land in the result and the audit log.
            throw new IllegalArgumentException("Setting '${key}' is a ${type} input, which this tool cannot write. Change it on the MCP Rule Server app page.")
    }
}

// Canonical raw-source base for the MCP package. Per-call URLs are "${base}/${ref}/${path}";
// mirrors packageManifest.json's location (.../Hubitat-local-MCP-server/main/hubitat-mcp-server.groovy).
// Overridable per call via baseUrl for forks / CI branches on a different remote.
def getPackageSourceBase() {
    return "https://raw.githubusercontent.com/kingpanther13/Hubitat-local-MCP-server"
}

// Re-anchor a packageManifest.json item location to the deploy `ref`. Manifest locations
// are full raw URLs committed against a fixed branch (e.g. .../main/bundles/mcp-libraries.zip);
// strip the scheme://host/owner/repo/<branch>/ prefix to the repo-relative path, then rebuild
// against base+ref. This is what lets hub_update_package install an UNMERGED PR's artifacts --
// HPM repair trusts the manifest's branch-pinned URL; we can't. Same 4-segment prefix-strip as
// .github/scripts/mcp_watchdog_deploy.sh (that one hard-codes the raw.githubusercontent.com host;
// this regex is host-agnostic). Returns null when the location is not in the expected
// scheme://host/owner/repo/ref/<path> shape, so the caller fails closed.
def _reanchorToRef(location, String base, String ref) {
    if (!(location instanceof String) || !location.trim()) return null
    def loc = location.trim()
    def rel = loc.replaceFirst(/^https?:\/\/[^\/]+\/[^\/]+\/[^\/]+\/[^\/]+\//, '')
    if (rel == loc || !rel) return null
    return "${base}/${ref}/${rel}".toString()
}

// Bot-published bundle artifact URL for a ref (the bundle-artifacts branch). PRs stopped
// rebuilding the committed bundles/*.zip (the post-merge workflow owns it on main), so the
// publish-bundle-artifact workflow builds the zip on every library-touching push and stores
// it under shas/<full-sha>/ and branches/<branch>/ -- the fresh-zip source that lets this
// tool install an unmerged PR's libraries commit by commit. The zip KEEPS its manifest
// basename inside the artifact path: the hub appears to key the bundle entity on the zip
// filename, so a renamed zip would import as a SECOND entity (duplicate libraries) instead
// of updating the existing one. Returns null when the manifest location shape is unusable.
def _bundleArtifactUrlForRef(location, String base, String ref) {
    if (!(location instanceof String) || !location.trim() || !ref) return null
    def loc = location.trim()
    def rel = loc.replaceFirst(/^https?:\/\/[^\/]+\/[^\/]+\/[^\/]+\/[^\/]+\//, '')
    if (rel == loc || !rel) return null
    def baseName = rel.tokenize('/').last()
    // Full 40-hex refs key by SHA; everything else is treated as a branch name. A SHORT
    // sha has no artifact path (the workflow stores full SHAs only) -- it probes the
    // branches/ path, misses, and falls back to the committed zip.
    def keyPath = (ref ==~ /[0-9a-f]{40}/) ? "shas/${ref}" : "branches/${ref}"
    return "${base}/bundle-artifacts/${keyPath}/${baseName}".toString()
}

// Probe the artifact's tiny .size marker (written atomically alongside the file by the
// publish workflow) instead of downloading the artifact just to check existence. Returns
// the byte count it records, or null when there is no artifact: a 404 (throws), an HTML
// error page, or any non-integer body.
def _artifactSizeMarker(String artifactUrl) {
    try {
        def r = _httpFetchUrl("${artifactUrl}.size")
        def body = r?.body?.toString()?.trim()
        return ((r?.status as Integer) == 200 && body ==~ /\d+/) ? (body as Long) : null
    } catch (Exception e) {
        // A legitimate miss (404) and a transient probe failure (rate limit, network blip) both
        // land here; log so a fallback caused by a TRANSIENT failure is at least diagnosable
        // instead of silently indistinguishable from "no artifact published for this ref".
        mcpLog("warn", "developer-mode", "_artifactSizeMarker: probe of ${artifactUrl}.size failed (${e.toString()}) -- treating as no artifact")
        return null
    }
}

def _bundleArtifactExists(String artifactUrl) {
    return _artifactSizeMarker(artifactUrl) != null
}

// Parse "#include namespace.Name" directives from Groovy source. Returns an ordered,
// de-duplicated list of include tokens ("namespace.Name") in first-seen order so the
// install order is deterministic across runs.
def _parseIncludeDirectives(String source) {
    def tokens = []
    def seen = [] as Set
    def matcher = (source =~ /(?m)^[ \t]*#include[ \t]+([A-Za-z0-9_]+\.[A-Za-z0-9_]+)[ \t]*$/)
    while (matcher.find()) {
        def tok = matcher.group(1)
        if (!seen.contains(tok)) { seen << tok; tokens << tok }
    }
    return tokens
}

// Resolve the MCP server's own Apps Code CLASS id (distinct from the running INSTANCE
// id) by matching definition()'s namespace+name against /hub2/userAppTypes -- the same
// lookup the e2e deploy script does. Returns the id String, or null when it can't be
// resolved (the caller fails closed and writes nothing).
def _resolveSelfAppClassId() {
    try {
        def responseText = hubInternalGet("/hub2/userAppTypes")
        if (!responseText) return null
        def parsed = new groovy.json.JsonSlurper().parseText(responseText)
        if (!(parsed instanceof List)) return null
        def match = parsed.find { it?.namespace == "mcp" && it?.name == "MCP Rule Server" }
        return match?.id?.toString()
    } catch (Exception e) {
        // Reached from the code-update path too (not just hub_update_package); keep the label neutral.
        mcpLog("warn", "hub-admin", "_resolveSelfAppClassId: self app-class lookup failed (${e.toString()}) -- caller must handle the unavailable class identity")
        return null
    }
}

// Public package-deploy boundary. A real repair is scheduled and acknowledged
// immediately so the MCP/Hubitat cloud request never has to remain open for the
// minutes-long bundle + app repair. dryRun stays synchronous because it performs
// no writes and is expected to return the complete plan.
def toolUpdatePackage(args) {
    if (!settings.enableDeveloperMode) {
        throw new IllegalArgumentException("Developer Mode tools are disabled. Enable 'Developer Mode Tools' in MCP rule app settings to use hub_update_package.")
    }
    def ref = args?.ref
    if (!(ref instanceof String) || !ref.trim()) {
        throw new IllegalArgumentException("ref is required: a branch, tag, or commit SHA to deploy (e.g. 'main' or a PR head SHA).")
    }
    ref = ref.trim()
    if (args?.dryRun == true) return _updatePackageBody(args as Map, ref, true)

    requireDestructiveConfirm(args?.confirm)
    long startedAt = now()
    String requestId = "pkg-${java.util.UUID.randomUUID()}".toString()
    def storedArgs = [ref: ref, confirm: true]
    if (args?.baseUrl instanceof String && args.baseUrl.trim()) storedArgs.baseUrl = args.baseUrl.trim()
    Map refusal = null
    synchronized (WRITE_RESERVATION_LOCK) {
        _packageSweepMarkerLocked()
        def inFlight = _writeStateValueLocked("packageDeployInFlight")
        if (inFlight instanceof Map) {
            def summary = [ref: inFlight.ref, requestId: inFlight.requestId,
                           startedAt: inFlight.startedAt]
            if (inFlight.startedAt != null) {
                try { summary.elapsedMs = now() - (inFlight.startedAt as Long) }
                catch (Exception ignored) { }
            }
            refusal = [
                success: false, isError: true, status: "duplicate_in_flight",
                inFlight: summary,
                error: "A package deploy (ref '${inFlight.ref}') is already running on this hub. Nothing was changed.",
                note: "Do not re-run the deploy. Watch hub_get_info.lastSelfDeploy for a record whose requestId matches the original acceptance response."
            ]
        }
        if (refusal == null) {
            _writeStateSetLocked("packageDeployInFlight", [
                requestId: requestId, ref: ref, startedAt: startedAt,
                phase: "queued", expiresAt: startedAt + _packageDeployRecoveryMs(),
                args: storedArgs
            ])
        }
    }
    if (refusal != null) return refusal
    try {
        runIn(1, "runPackageDeploy", [data: [requestId: requestId]])
    } catch (Exception scheduleErr) {
        synchronized (WRITE_RESERVATION_LOCK) {
            def current = _writeStateValueLocked("packageDeployInFlight")
            if (current instanceof Map && current.requestId?.toString() == requestId) {
                _writeStateSetLocked("packageDeployInFlight", null)
                try { atomicState.remove("packageDeployInFlight") } catch (Exception ignored) { }
            }
        }
        return [success: false, isError: true, status: "schedule_failed", ref: ref,
                error: "Package deploy could not be scheduled: ${scheduleErr.message}. Nothing was changed.",
                note: "The in-flight marker was released, so this call is safe to retry with the same ref. If it keeps failing, the hub's scheduler is refusing jobs -- check hub_get_logs, then deploy each app with hub_update_app instead."]
    }
    return [
        success: true,
        status: "in_progress",
        ref: ref,
        requestId: requestId,
        startedAt: startedAt,
        message: "Package deploy accepted and is running in the background.",
        note: "Do not submit it again. Read hub_get_info.lastSelfDeploy until its requestId matches this response; success/error then carries the final outcome."
    ]
}

// Scheduled worker for the real repair. The scheduled requestId prevents an old
// delayed invocation from running or clearing a newer deploy marker.
def runPackageDeploy(Map job = [:]) { _loadGuardTimed { _runPackageDeployBody(job) } }

def _runPackageDeployBody(Map job = [:]) {
    String requestId = job?.requestId?.toString()
    Map marker = null
    synchronized (WRITE_RESERVATION_LOCK) {
        def current = _writeStateValueLocked("packageDeployInFlight")
        if (current instanceof Map && current.requestId?.toString() == requestId
                && current.args instanceof Map && current.ref
                && !_writeExecutionLiveLocked(requestId)) {
            marker = [:] + (current as Map)
            marker.phase = "running"
            marker.expiresAt = now() + _packageDeployRecoveryMs()
            _writeStateSetLocked("packageDeployInFlight", marker)
            LIVE_WRITE_EXECUTIONS.add(requestId)
        }
    }
    if (marker == null) return
    def result = null
    try {
        Map workerContext = [requestId: requestId, packageRef: marker.ref.toString()]
        result = _updatePackageBody(marker.args as Map, marker.ref.toString(), false, workerContext)
        def last = atomicState.lastSelfDeploy
        if (!(last instanceof Map) || last.requestId?.toString() != requestId) {
            atomicState.lastSelfDeploy = [
                success: result?.success == true,
                error: result?.success == true ? null : (result?.error ?: result?.message ?: "Package deploy failed"),
                sourceMode: "package",
                ref: marker.ref,
                requestId: requestId,
                packageResult: result,
                at: now()
            ]
        }
    } catch (Exception e) {
        mcpLog("error", "developer-mode", "Background package deploy for ref ${marker.ref} failed: ${e.message}")
        // Same guard as the success path: when the self-app leg already stamped this
        // requestId, a throw from a LATER statement must not flip that persisted
        // success into a failure the client would then re-deploy.
        def last = atomicState.lastSelfDeploy
        if (!(last instanceof Map) || last.requestId?.toString() != requestId) {
            atomicState.lastSelfDeploy = [success: false, error: e.message ?: e.toString(),
                                          sourceMode: "package", ref: marker.ref,
                                          requestId: requestId, at: now()]
        }
    } finally {
        synchronized (WRITE_RESERVATION_LOCK) {
            try {
                def current = _writeStateValueLocked("packageDeployInFlight")
                if (current instanceof Map && current.requestId?.toString() == requestId) {
                    _writeStateSetLocked("packageDeployInFlight", null)
                    atomicState.remove("packageDeployInFlight")
                }
            } catch (Exception ignored) {
            } finally {
                LIVE_WRITE_EXECUTIONS.remove(requestId)
            }
        }
    }
}

// Deterministic deploy body used by the scheduled worker and synchronous dry-run.
def _updatePackageBody(Map args, String ref, boolean dryRun, Map packageWorkerContext = null) {

    def base = (args?.baseUrl instanceof String && args.baseUrl.trim())
        ? args.baseUrl.trim().replaceAll('/+$', '')
        : getPackageSourceBase()
    // .toString() throughout: _fetchSourceFromUrl / hub_update_app
    // reject a GString importUrl (instanceof String is false for GStringImpl).
    def appUrl = "${base}/${ref}/hubitat-mcp-server.groovy".toString()

    // Fetch packageManifest.json AT THE REF -- the authoritative list of what to deploy
    // (HPM's manifest, but at the PR ref so an unmerged PR installs). Fail closed on a
    // fetch or parse error: deploying without the manifest could miss a bundle or app.
    def manifestUrl = "${base}/${ref}/packageManifest.json".toString()
    def manifestText
    try {
        manifestText = _fetchSourceFromUrl(manifestUrl)
    } catch (Exception e) {
        return [
            success: false, aborted: true, abortReason: "manifest_fetch_failed", ref: ref, manifestUrl: manifestUrl,
            error: "Failed to fetch packageManifest.json at ref '${ref}' (${manifestUrl}): ${e.message ?: e.toString()}. Nothing was changed."
        ]
    }
    def manifest
    try {
        manifest = new groovy.json.JsonSlurper().parseText(manifestText)
    } catch (Exception e) {
        manifest = null
    }
    if (!(manifest instanceof Map)) {
        return [
            success: false, aborted: true, abortReason: "manifest_unparseable", ref: ref, manifestUrl: manifestUrl,
            error: "packageManifest.json at ref '${ref}' was not a JSON object. Nothing was changed."
        ]
    }
    def manifestBundles = (manifest.bundles instanceof List) ? manifest.bundles : []
    def manifestApps = (manifest.apps instanceof List) ? manifest.apps : []

    // Inlined layout (issue #522): no bundle, and every app ships as a built artifact on the
    // bundle-artifacts branch (the parent with its libraries inlined). Older refs keep the
    // bundle path unchanged.
    boolean inlined = manifestBundles.isEmpty() && !manifestApps.isEmpty() &&
        manifestApps.every { it?.location instanceof String && it.location.contains("/bundle-artifacts/") }
    def includeTokens = []
    def plannedBundles = []
    if (!inlined) {
        def bundlePlan = _planPackageBundles(manifestBundles, base, ref, appUrl)
        if (bundlePlan.abort) return bundlePlan.abort
        includeTokens = bundlePlan.includes
        plannedBundles = bundlePlan.bundles
    }

    // Plan the app leg: resolve every manifest app's Apps Code CLASS id by namespace+name
    // (one /hub2/userAppTypes fetch). The SELF app (mcp / "MCP Rule Server", the running
    // parent) is flagged so it can be deployed LAST -- its recompile drops the in-flight
    // response (#237), so it must be the final act with the rest already in place.
    def appTypes
    try {
        def typesText = hubInternalGet("/hub2/userAppTypes")
        appTypes = typesText ? new groovy.json.JsonSlurper().parseText(typesText) : null
    } catch (Exception e) {
        appTypes = null
    }
    if (!(appTypes instanceof List)) {
        return [
            success: false, aborted: true, abortReason: "app_class_unresolved", ref: ref,
            error: "Could not list Apps Code classes via /hub2/userAppTypes to resolve the manifest's apps. Nothing was changed; the app remains updatable via hub_update_app."
        ]
    }
    def plannedApps = []
    for (a in manifestApps) {
        def match = appTypes.find { it?.namespace == a?.namespace && it?.name == a?.name }
        def classId = match?.id?.toString()
        def url = inlined ? _bundleArtifactUrlForRef(a?.location, base, ref) : _reanchorToRef(a?.location, base, ref)
        if (!classId || !url) {
            return [
                success: false, aborted: true, abortReason: "app_class_unresolved", ref: ref,
                error: "Could not resolve app '${a?.namespace}:${a?.name}' (class id: ${classId ?: 'unresolved'}, url: ${url ?: 'unusable location'}). Nothing was changed; the app remains updatable via hub_update_app."
            ]
        }
        def entry = [
            name: a?.name, namespace: a?.namespace, classId: classId, url: url,
            isSelf: (a?.namespace == "mcp" && a?.name == "MCP Rule Server")
        ]
        if (inlined) {
            def artifact = _planAppArtifact(a.name?.toString(), a.location.trim(), url, ref)
            if (artifact.abort) return artifact.abort
            entry.url = artifact.url
            entry.source = artifact.source
            entry.expectedBytes = artifact.expectedBytes
        }
        plannedApps << entry
    }
    // Non-self apps first, the self app last (so the self recompile is the final act).
    def orderedApps = plannedApps.findAll { !it.isSelf } + plannedApps.findAll { it.isSelf }

    if (dryRun) {
        return [
            success: true, dryRun: true, ref: ref, appUrl: appUrl, includes: includeTokens,
            plannedBundles: plannedBundles, plannedApps: orderedApps,
            message: "Dry run: would install ${plannedBundles.size()} bundle(s) then deploy ${orderedApps.size()} app(s) (self app last) to ref ${ref}. No changes made."
        ]
    }

    // Inlined layout: download and verify every app BEFORE the first write, so a truncated,
    // mid-publish or un-inlined artifact never leaves a half-updated package.
    def verifiedSources = [:]
    if (inlined) {
        for (a in orderedApps) {
            def src
            try {
                src = _fetchSourceFromUrl(a.url)
            } catch (Exception e) {
                return [
                    success: false, aborted: true, abortReason: "app_artifact_fetch_failed", ref: ref, app: a.name, url: a.url,
                    error: "Failed to fetch ${a.name} from ${a.url}: ${e.message ?: e.toString()}. Nothing was changed."
                ]
            }
            long actualBytes = src.getBytes("UTF-8").length
            if (actualBytes != (a.expectedBytes as Long)) {
                return [
                    success: false, aborted: true, abortReason: "app_artifact_size_mismatch", ref: ref, app: a.name, url: a.url,
                    expectedBytes: a.expectedBytes, actualBytes: actualBytes,
                    error: "${a.name} from ${a.url} is ${actualBytes} bytes but its .size marker records ${a.expectedBytes} (truncated download or a publish in progress). Nothing was changed; retry in a minute."
                ]
            }
            if (!_parseIncludeDirectives(src).isEmpty()) {
                return [
                    success: false, aborted: true, abortReason: "app_artifact_not_inlined", ref: ref, app: a.name, url: a.url,
                    error: "${a.name} from ${a.url} still has #include directives, and the manifest declares no bundle to deliver them, so it would not compile. Nothing was changed."
                ]
            }
            verifiedSources.put(a.classId, src)
        }
    }

    // BUNDLES FIRST (override). HPM repair installs every manifest bundle via the hub's
    // uploadZipFromUrl endpoint, which overwrites the libraries in place. Abort the WHOLE
    // deploy on the first failure, BEFORE touching any app, so an app is never saved
    // against a missing/stale library. We trust the hub's success signal (no separate
    // library-presence re-read): uploadZipFromUrl unpacks + registers the libraries
    // SYNCHRONOUSLY before returning success -- the same signal HPM relies on -- and the
    // self app #includes them, so the final backstop is its compile: a missing #include
    // makes the self app save fail (app_update_failed/threw, reported), never silently land.
    def bundleResults = []
    for (b in plannedBundles) {
        def r
        try {
            r = _installBundleFromUrl(b.url?.toString(), false)
        } catch (Exception e) {
            mcpLog("warn", "developer-mode", "hub_update_package: bundle ${b.url} install threw: ${e.toString()}")
            return [
                success: false, aborted: true, abortReason: "bundle_install_threw", ref: ref, bundles: bundleResults,
                error: "Bundle ${b.name ?: b.url} failed to install: ${e.message ?: e.toString()}. Apps NOT touched -- they remain as-is and updatable via hub_update_app."
            ]
        }
        def ok = (r?.ok == true)
        bundleResults << [name: b.name, url: b.url, source: b.source, success: ok, error: (ok ? null : r?.error)]
        if (!ok) {
            return [
                success: false, aborted: true, abortReason: "bundle_install_failed", ref: ref, bundles: bundleResults,
                error: "Bundle ${b.name ?: b.url} install reported failure: ${r?.error ?: 'unknown'}. Apps NOT touched -- they remain as-is and updatable via hub_update_app."
            ]
        }
    }

    // APPS LAST, the self app last of all. Each non-self app must succeed before the self
    // app is touched (fail-closed: a child-app failure never advances to the self deploy,
    // so the running server is left as-is and updatable). Reuse hub_update_app's exact
    // update path (post-save verify + #237 compile-error capture). No pre-update source
    // backup: the previous build is published under its own ref, and the copy would sit in
    // this heap while the hub compiles (issue #522). An inlined-layout app saves the source
    // verified above, never a second download, and drops that copy once it is handed over.
    def appResults = []
    for (a in orderedApps) {
        def r
        try {
            def updateArgs = inlined ? [appId: a.classId, source: verifiedSources.remove(a.classId), sourceOrigin: "published", confirm: true]
                                     : [appId: a.classId, importUrl: a.url, confirm: true]
            r = _toolUpdateAppCode(updateArgs, a.isSelf ? packageWorkerContext : null)
        } catch (Exception e) {
            if (a.isSelf) {
                // A self-update recompiles the running server mid-call, so the response can
                // be lost even though the save landed. Surface it: the bundle(s) and other
                // apps are already in place, and hub_update_app remains available to retry.
                appResults << [name: a.name, namespace: a.namespace, classId: a.classId, isSelf: true, success: false, error: (e.message ?: e.toString())]
                return [
                    success: false, partial: true, abortReason: "app_update_threw", ref: ref,
                    bundles: bundleResults, apps: appResults,
                    error: "Bundle(s) and other apps installed, but the self app update call did not return cleanly (likely the self-update recompile): ${e.message ?: e.toString()}. Verify with hub_get_source; re-run hub_update_app(importUrl) if needed."
                ]
            }
            mcpLog("warn", "developer-mode", "hub_update_package: app ${a.namespace}:${a.name} update threw: ${e.toString()}")
            return [
                success: false, aborted: true, abortReason: "app_update_threw", ref: ref,
                bundles: bundleResults, apps: appResults,
                error: "App ${a.namespace}:${a.name} update threw before the self app was touched: ${e.message ?: e.toString()}. The self (server) app was NOT touched -- it remains as-is and updatable via hub_update_app."
            ]
        }
        def ok = (r?.success == true)
        appResults << [name: a.name, namespace: a.namespace, classId: a.classId, url: a.url, isSelf: a.isSelf, success: ok, app: r]
        if (!ok) {
            if (a.isSelf) {
                // Self app is last; a clean failure return (not a throw) is surfaced as-is. Same
                // partial state as the throw path above (bundles + other apps landed, self did not
                // update), so flag partial=true too -- the difference is only threw vs returned-false.
                mcpLog("warn", "developer-mode", "hub_update_package: ref=${ref} self app update reported failure")
                return [
                    success: false, partial: true, ref: ref, includes: includeTokens, bundles: bundleResults, apps: appResults, app: r,
                    message: "Bundle(s) + other apps installed; the self (server) app update reported failure -- see apps[].app.error. hub_update_app remains available to retry."
                ]
            }
            return [
                success: false, aborted: true, abortReason: "app_update_failed", ref: ref,
                bundles: bundleResults, apps: appResults,
                error: "App ${a.namespace}:${a.name} update reported failure: ${r?.error ?: r?.message ?: 'unknown'}. The self (server) app was NOT touched -- it remains as-is and updatable via hub_update_app."
            ]
        }
    }

    mcpLog("info", "developer-mode", "hub_update_package: ref=${ref} bundles=${bundleResults.size()} apps=${appResults.size()} repaired")
    def result = [
        success: true, ref: ref, includes: includeTokens, bundles: bundleResults, apps: appResults,
        message: "Package repaired to ref ${ref}: ${bundleResults.size()} bundle(s) + ${appResults.size()} app(s) deployed (self app last)."
    ]
    // Whenever a bundle leg FELL BACK from the per-ref artifact, say so. The wording keys
    // on what was actually installed: "manifest-current" = the manifest's bundle-artifacts
    // branches/main zip (exactly what HPM users install; only wrong if this ref's libraries
    // differ from current main); "committed-at-ref" = a legacy ref's in-tree zip (only
    // wrong if the ref changed library code relative to its base).
    if (bundleResults.any { it.source == "manifest-current" }) {
        if (ref == "main") {
            result.bundleFreshnessWarning = "The per-ref artifact probe failed, so the bundle leg installed the manifest's branches/main zip directly -- for ref=main that is the correct, current bundle (the same bytes HPM users install). Noted only because the probe failing may indicate a transient raw.githubusercontent issue."
            mcpLog("warn", "developer-mode", "hub_update_package: ref=main artifact probe failed; installed the manifest's branches/main zip directly (correct bytes for main)")
        } else {
            result.bundleFreshnessWarning = "Ref '${ref}': no bundle-artifacts zip was found for this ref, so the bundle leg installed CURRENT MAIN's bundle (the manifest's branches/main zip). That is only correct if this ref's libraries match current main. If this ref changed library code, push it to this repo (publish-bundle-artifact stores a fresh zip per push, keyed by branch and full SHA) and re-run."
            mcpLog("warn", "developer-mode", "hub_update_package: non-main ref '${ref}' fell back to current main's bundle -- wrong if the ref changed library code")
        }
    } else if (bundleResults.any { it.source == "committed-at-ref" }) {
        result.bundleFreshnessWarning = "Ref '${ref}' (legacy manifest): no bundle-artifacts zip was found for this ref, so the bundle leg installed the zip COMMITTED at the ref. That is only stale if this ref CHANGED library code without rebuilding the zip."
        mcpLog("warn", "developer-mode", "hub_update_package: legacy ref '${ref}' fell back to the committed bundle zip -- stale if the ref changed library code")
    }
    // Only ref=main can reach an app fallback (_planAppArtifact refuses every other ref).
    if (orderedApps.any { it.source == "manifest-current" }) {
        result.artifactFreshnessWarning = "No app artifact was found under ${base} for ref=main, so the apps were installed from the manifest's own branches/main build -- the same files HPM users install."
        mcpLog("warn", "developer-mode", "hub_update_package: ref=main app artifact probe missed under ${base}; installed the manifest's branches/main build")
    }
    return result
}

// Legacy (bundle) layout: read the self app's #includes at the ref and plan the bundle leg.
// Returns [includes, bundles], or [abort: <result>] to return as-is with nothing written.
private Map _planPackageBundles(List manifestBundles, String base, String ref, String appUrl) {
    // Fetch the SELF app source at ref, ONLY to read its #include directives for the
    // bundle-coverage guard below. A fetch failure is a clean abort -- nothing written.
    def appSource
    try {
        appSource = _fetchSourceFromUrl(appUrl)
    } catch (Exception e) {
        return [abort: [
            success: false, aborted: true, abortReason: "app_source_fetch_failed", ref: ref, appUrl: appUrl,
            error: "Failed to fetch app source at ref '${ref}' (${appUrl}): ${e.message ?: e.toString()}. Nothing was changed."
        ]]
    }
    def includeTokens = _parseIncludeDirectives(appSource)

    // Plan the bundle leg: prefer the bot-published per-ref artifact (fresh for any
    // same-repo ref -- see _bundleArtifactUrlForRef). The fallback depends on the
    // MANIFEST SHAPE AT THE REF, which is what keeps old refs working unchanged:
    //   * unified-delivery manifests (location on the bundle-artifacts branch) fall
    //     back to that location AS-IS -- the branches/main zip, exactly what HPM users
    //     currently install; correct whenever the ref's libraries match current main,
    //     surfaced via bundleFreshnessWarning otherwise.
    //   * legacy manifests (in-tree location) fall back to the zip COMMITTED at the
    //     ref via _reanchorToRef -- correct whenever the ref did not change libraries/
    //     relative to its base.
    def plannedBundles = []
    for (b in manifestBundles) {
        def loc = (b?.location instanceof String) ? b.location.trim() : null
        def entry
        if (loc && loc.contains("/bundle-artifacts/")) {
            entry = [name: (b?.name ?: b?.id), url: loc, source: "manifest-current"]
        } else {
            def url = _reanchorToRef(loc, base, ref)
            if (!url) {
                return [abort: [
                    success: false, aborted: true, abortReason: "bundle_location_unusable", ref: ref,
                    error: "Bundle '${b?.name ?: b?.id ?: '?'}' in packageManifest.json has an unusable location '${b?.location}' (expected a scheme://host/owner/repo/ref/<path> raw URL or a bundle-artifacts URL). Nothing was changed."
                ]]
            }
            entry = [name: (b?.name ?: b?.id), url: url, source: "committed-at-ref"]
        }
        def artifactUrl = _bundleArtifactUrlForRef(loc, base, ref)
        if (artifactUrl && _bundleArtifactExists(artifactUrl)) {
            entry.url = artifactUrl
            entry.source = "bundle-artifacts"
        }
        // SHA guard: a SHA-shaped ref (hex) with NO per-ref artifact would fall back to the manifest's
        // branches/main zip -- i.e. deliver MAIN's libraries, not this commit's (silently wrong, and
        // exactly how an abbreviated/typo'd SHA loads the wrong bundle). A pushed commit ALWAYS has a
        // per-SHA artifact (publish-bundle-artifact builds one per push, keyed by FULL sha), so a
        // SHA-shaped ref with none is abbreviated, unpushed, or typo'd -- fail loudly instead of
        // installing the wrong bundle. (Branch/tag refs legitimately fall back to branches/main with a
        // freshness warning; only commit-SHA refs are guarded, since that's where a hallucinated value bites.)
        if (entry.source == "manifest-current" && ref != null && (ref.toString().trim() ==~ /(?i)^[0-9a-f]{7,40}$/)) {
            return [abort: [
                success: false, aborted: true, abortReason: "no_bundle_artifact_for_ref", ref: ref,
                bundle: (b?.name ?: b?.id), artifactUrlProbed: artifactUrl,
                error: "No per-ref bundle artifact exists for ref '${ref}' (probed ${artifactUrl ?: 'n/a'}); the manifest's bundle points at branches/main, so installing it would deliver MAIN's libraries, not this ref's. Pass the FULL 40-char commit SHA of a PUSHED commit (not an abbreviation), or push the branch so its bundle artifact is built. Nothing was changed."
            ]]
        }
        plannedBundles << entry
    }

    // Coverage guard (mirrors mcp_watchdog_deploy.sh): if the app #includes libraries but
    // the manifest declares NO bundle to deliver them, a deploy would leave the #includes
    // unresolved and the app would not compile. Refuse before any write.
    if (!includeTokens.isEmpty() && plannedBundles.isEmpty()) {
        return [abort: [
            success: false, aborted: true, abortReason: "bundle_required_but_undeclared", ref: ref, includes: includeTokens,
            error: "App source #includes ${includeTokens.size()} library(ies) (${includeTokens.join(', ')}) but packageManifest.json at ref '${ref}' declares no bundle to deliver them. A bundle-less deploy would leave the #includes unresolved and the app would not compile. Nothing was changed."
        ]]
    }
    return [includes: includeTokens, bundles: plannedBundles]
}

// Inlined layout: the built artifact for this ref, with the byte count its .size marker
// records. Only ref=main may fall back to the manifest's literal location (the same
// branches/main build HPM serves); any other ref without its own artifact would install
// main's code, so it is refused.
private Map _planAppArtifact(String name, String location, String artifactUrl, String ref) {
    def bytes = _artifactSizeMarker(artifactUrl)
    if (bytes != null) return [url: artifactUrl, source: "bundle-artifacts", expectedBytes: bytes]
    if (ref == "main" && location != artifactUrl) {
        bytes = _artifactSizeMarker(location)
        if (bytes != null) return [url: location, source: "manifest-current", expectedBytes: bytes]
    }
    return [abort: [
        success: false, aborted: true, abortReason: "no_app_artifact_for_ref", ref: ref, app: name, artifactUrlProbed: artifactUrl,
        error: "No built artifact exists for app '${name}' at ref '${ref}' (probed ${artifactUrl}.size). Pass the FULL 40-char SHA of a pushed commit, or a branch pushed to this repo -- the publish workflow builds both on every push. Nothing was changed."
    ]]
}

def _getAllToolDefinitions_partSelfAdmin() {
    return [
        [
            name: "hub_update_mcp_settings",
            description: "Update one or more of the MCP rule app's own settings (toggles, log levels, tuning, the device-access scope) in place[[FLAT_TRIM]], or manage its per-client access tokens[[/FLAT_TRIM]] — self-administer the app without the Hubitat UI. Gated on enableDeveloperMode + the Write master + confirm=true + a recent backup.[[FLAT_TRIM]] Every successful write is logged at WARN for audit. Changing an enable* toggle or useGateways reshapes tools/list, and changing selectedDevices changes which devices are visible, so MCP clients may need to reconnect to refresh cached schemas / device visibility.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    settings: [type: "object", description: "Map of setting key → new value[[FLAT_TRIM]] (e.g. {\"mcpLogLevel\":\"warn\",\"debugLogging\":true})[[/FLAT_TRIM]]. Any setting on the app's pages except the UI-only ones[[FLAT_TRIM]] (enableWrite, enableDeveloperMode, disabled_tools, disabled_gateways, protectedAppIds and additionalAllowedOrigins)[[/FLAT_TRIM]]; its type, range and options come from the page, and an unknown key or bad value is refused with what is accepted. bypassDeviceAllowlist (bool, default OFF): DANGEROUS escape hatch — when ON native device tools[[FLAT_TRIM]] (reads, writes, commands, inventory, health, dependents, swaps and replacements)[[/FLAT_TRIM]] reach ANY hub device by id, IGNORING selectedDevices. selectedDevices = the device-access scope[[FLAT_TRIM]]: {mode:replace|add|remove, ids:[device id strings], allowEmpty?}; a bare array is shorthand for a destructive replace[[/FLAT_TRIM]] — see hub_get_tool_guide(section='hub_admin_write_system')."],
                    clientToken: [type: "object", description: "Per-client tokens, instead of settings: see hub_get_tool_guide(section='hub_admin_write_system').[[FLAT_TRIM]] {action: list|create|update|rotate|revoke|revokeUntracked, ...}. Shape: clientId (update/rotate/revoke), label (create), access? {tools: [names]|\"all\", read, write, local, cloud, toolNumber: main|none|0-9}. create and rotate return the new token; a new client starts with every grantable tool on and access narrows it.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED: must be true to confirm the operation"]
                ],
                required: ["confirm"]
            ]
        ],
        [
            name: "hub_update_package",
            description: """Developer Mode self-deploy: full HPM-repair of the MCP package at a git ref in one call -- OVERRIDES whatever is installed, anchored to packageManifest.json AT `ref` so an UNMERGED PR installs.[[FLAT_TRIM]] (Plain HPM Repair only reads the PUBLISHED manifest, so it can't reach an unmerged PR's artifacts.)[[/FLAT_TRIM]]

Gated on enableDeveloperMode[[FLAT_TRIM]] (the tool is hidden from tools/list when Developer Mode is off)[[/FLAT_TRIM]] + the Write master + confirm=true + a recent backup. Use dryRun=true to fetch + parse + plan with ZERO writes (no confirm/backup needed)[[FLAT_TRIM]] and see exactly which bundles and apps would deploy[[/FLAT_TRIM]].

A real deploy is accepted quickly with `status: "in_progress"` and runs in the background; do NOT submit it again while one is in flight.[[FLAT_TRIM]] The background run uses Hubitat's own scheduler, so neither the cloud relay nor the MCP client's request timeout has to stay open for the minutes-long repair; a concurrent second deploy is refused. Poll hub_get_info.lastSelfDeploy until its `requestId` matches the acceptance response; that bound record's `success`/`error` fields carry the outcome. No client extension or custom token is required.[[/FLAT_TRIM]]
""",
            inputSchema: [
                type: "object",
                properties: [
                    ref: [type: "string", description: "Branch, tag, or commit SHA to deploy (e.g. 'main' or a PR head SHA)."],
                    dryRun: [type: "boolean", description: "OPTIONAL. When true, report the deploy plan with NO writes (skips the confirm/backup gate). Default false."],
                    baseUrl: [type: "string", description: "OPTIONAL raw-source base override (no trailing slash); defaults to the canonical repo.[[FLAT_TRIM]] Per-call URLs are built as <baseUrl>/<ref>/<path>. Use for forks / CI branches on a different remote.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED for a real deploy (omit for dryRun). Must be true; confirms a recent backup exists and the user approved the self-deploy."],
                    args: [type: "object"]
                ],
                required: ["ref"]
            ]
        ],
    ]
}

def _idempotentWriteToolNames_partSelfAdmin() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // hub_update_mcp_settings is NOT here: its clientToken create / rotate issue a new token on
        // every call, so a retry is not safe.
        // Developer Mode self-deploy (full repair to a ref converges, while the
        // public boundary refuses a duplicate that is already in flight)
        "hub_update_package"
    ]
}

def _openWorldToolNames_partSelfAdmin() {
    // Tools in this library that reach BEYOND the hub to the open internet (MCP
    // openWorldHint) -- contributed to the app's getOpenWorldToolNames() aggregator.
    return [
        "hub_update_package"
    ]
}

def _developerModeOnlyToolNames_partSelfAdmin() {
    // Developer-Mode-only tools in this library (catalog-hidden until the toggle is on) --
    // contributed to the app's getDeveloperModeOnlyToolNames() aggregator.
    //
    // Invariant: exactly ONE self-admin tool stays catalog-VISIBLE (runtime-refused when the
    // toggle is off) to serve as the hub_manage_mcp gateway anchor -- it keeps the gateway
    // present on tools/list and gives the operator the "Developer Mode is off; enable it"
    // discoverability surface. hub_update_mcp_settings is that anchor, so it is deliberately
    // absent from this list. Every OTHER self-admin tool hides when the toggle is off (the
    // anchor already provides discoverability), so they go here.
    return [
        "hub_update_package"
    ]
}

def _toolDisplayMeta_partSelfAdmin() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // MCP self-administration (Developer Mode)
        hub_update_mcp_settings: [title: "Update MCP Settings", summary: "Update the MCP app's own settings, device-access scope and per-client tokens (Developer Mode)."],
        hub_update_package: [title: "Deploy MCP Package", summary: "Full repair-install of the MCP package at a git ref (Developer Mode)."]
    ]
}
