library(name: "McpDiagnosticsLib", namespace: "mcp", author: "kingpanther13", description: "Diagnostics + maintenance tool implementations (hub logs/performance/jobs/metrics/memory/radio/device-health/GC/Z-Wave repair/captured states) for the MCP Rule Server; #include'd by the main app. Gateway entries and dispatch cases stay in the app; tool definitions, implementations, domain helpers, and per-tool metadata live here.")

// Radio-details dispatch helper. Extracted from the executeTool switch so the
// case body is a plain method call: a bare `{ ... }` block right after a
// `case X:` label is rejected by the hub's Groovy parser (ambiguous
// parameterless-closure vs open-block) even though hubitat_ci's parser accepts it.
def toolGetRadioDetails(args) {
    def scan = args.includeChannelScan
    // Normalize case so clients that capitalize the arg (e.g. "Matter") still dispatch.
    def radio = args.radio?.toString()?.toLowerCase()
    // One throw keeps the class constant pool small.
    // Every include* flag is a JSON boolean: the text "false" is truthy and would turn the flag on.
    def flag = args.keySet().find { it.toString().startsWith("include") && args[it] != null && !(args[it] instanceof Boolean) }
    String node = args.nodeId?.toString()?.trim()
    // __reqT0 reaches this leaf only on the one-response path or when the hub could not schedule the
    // background read and runs it in the request (a continuation reads the background snapshot, and the
    // worker drops the key). Over the cloud relay that response is dropped long before a scan ends, so the
    // call is refused before the scan starts.
    String refusal = flag != null ? "${flag} must be a boolean (true or false), got: ${_radioEcho(args[flag])}" :
        radio != null && !(radio in ["zwave", "zigbee", "matter", "thread"]) ? "radio must be 'zwave', 'zigbee', 'matter', or 'thread' (or omit for both Z-Wave and Zigbee)" :
        radio == "thread" && args.nodeId != null ? "nodeId applies to radio 'zwave' or 'matter', not 'thread'." :
        args.cursor != null && args.nodeId != null ? "cursor does not go with nodeId, which already returns only that node's row." :
        args.cursor != null && radio in ["matter", "thread"] ? "cursor pages the Z-Wave node list and the Zigbee device list: use radio 'zwave', 'zigbee' or omit radio." :
        scan && radio in ["zwave", "matter", "thread"] ? "includeChannelScan applies to radio 'zigbee' or an omitted radio." :
        scan && args.__reqT0 != null && _isCloudRequest() ?
            "A Zigbee channel scan takes about 20 seconds and cannot be answered in one response over the cloud. Call the hub's LAN address, or use an MCP 2026-07-28 client with the cloud time budget on. If the cloud time budget is already on, the hub could not start the background read; try again." : null
    if (refusal) throw new IllegalArgumentException(refusal)
    if (node && radio != "matter") _zwNodeNumber(node)
    if (args.cursor != null) _parseListCursor(args.cursor, Integer.MAX_VALUE, "hub_get_radio_details")
    def result
    if (radio == "zwave") result = toolGetZwaveDetails(args)
    else if (radio == "zigbee") result = toolGetZigbeeDetails(args)
    else if (radio == "matter") result = toolGetMatterDetails(args)
    else if (radio == "thread") result = toolGetThreadDetails()
    // OMIT (both-shape) is deliberately Z-Wave + Zigbee only -- Matter and Thread are opt-in
    // so existing callers that omit radio keep their shape.
    else {
        result = [zwave: toolGetZwaveDetails(args), zigbee: toolGetZigbeeDetails(args)]
        if (result.zwave.success == false || result.zigbee.success == false) {
            result.success = false
            result.error = [result.zwave.error, result.zigbee.error].findAll().join("; ")
        }
    }
    _attachRadioIncludes(result, args, radio)
    if (result instanceof Map) _radioListPage(result, args, radio)
    if (result instanceof Map && result.matterLogs instanceof Map && result.matterLogs.text instanceof String) _radioFitLogs(result)
    return result
}

// The log is the optional extra: when the whole result would exceed the response limit, the details stay and
// the log keeps its newest lines that fit, flagged as cut.
private _radioFitLogs(Map result) {
    return { wrapped ->
        int budget = _responseSizeLimitBytes() - 2048
        if (_toolResultEnvelopeBytes(result) <= budget) return
        Map logs = result.matterLogs
        String text = logs.text
        Map cut = logs + [truncated: true, totalChars: text.length(),
                          note: "The log was too large for one response with the details, so only its newest lines are returned."]
        int fits = 0, most = Math.min(text.length(), budget)
        while (fits < most) {
            int half = (fits + most + 1).intdiv(2)
            result.matterLogs = cut + [text: text.substring(text.length() - half)]
            if (_toolResultEnvelopeBytes(result) <= budget) fits = half
            else most = half - 1
        }
        String tail = text.substring(text.length() - fits)
        // Start at a whole line.
        int nl = tail.indexOf("\n")
        if (nl >= 0 && nl < tail.length() - 1) tail = tail.substring(nl + 1)
        result.matterLogs = cut + [text: tail]
    }.call(null)
}

// A Z-Wave nodeId keeps only that node's row of the node list and zwDevices; cursor pages the
// Z-Wave node list (with its zwDevices) and the Zigbee device list together, 25 at a time.
private void _radioListPage(Map result, args, String radio) {
    Map zw = result.zwaveData instanceof Map ? result.zwaveData : result.zwave instanceof Map && result.zwave.zwaveData instanceof Map ? result.zwave.zwaveData : null
    Map zb = result.zigbeeData instanceof Map ? result.zigbeeData : result.zigbee instanceof Map && result.zigbee.zigbeeData instanceof Map ? result.zigbee.zigbeeData : null
    String node = args.nodeId?.toString()?.trim()
    if (node && radio != "matter") {
        if (zw?.nodes instanceof List) _radioKeepNodes(zw, zw.nodes.findAll { it instanceof Map && it.nodeId?.toString() == (node as Integer).toString() })
        return
    }
    if (args.cursor == null) return
    Map totals = [:]
    if (zw?.nodes instanceof List) totals.zwaveNodes = zw.nodes.size()
    if (zb?.devices instanceof List) totals.zigbeeDevices = zb.devices.size()
    // Neither list could be read: the result already carries the read errors, and there is nothing to page.
    if (!totals) return
    int total = totals.values().max() as int
    int start = _parseListCursor(args.cursor, total, "hub_get_radio_details")
    int end = Math.min(start + 25, total)
    Closure slice = { List l -> start < l.size() ? new ArrayList(l.subList(start, Math.min(end, l.size()))) : [] }
    if (totals.zwaveNodes != null) _radioKeepNodes(zw, slice(zw.nodes))
    if (totals.zigbeeDevices != null) zb.devices = slice(zb.devices)
    result.pageTotals = totals
    if (end < total) result.nextCursor = end.toString()
}

private void _radioKeepNodes(Map zw, List rows) {
    zw.nodes = rows
    Set ids = rows.collect { it.nodeId?.toString() } as Set
    if (zw.zwDevices instanceof Map) zw.zwDevices = zw.zwDevices.findAll { k, v -> k.toString() in ids }
}

// Attach the opt-in read-only include blocks to a hub_get_radio_details result.
// Each include is a separate hub GET attached under a named key; all read-only,
// so none touch the radio-mutation guardrail. radio scopes which radio-specific
// includes are relevant, but the cross-radio ones (nodeId, includeStatus with
// its mixed pollers) always attach when requested so a both-shape call still sees
// them. Errors are recorded per-include rather than thrown -- an absent radio
// should not fail the whole read.
private void _attachRadioIncludes(result, args, String radio) {
    if (!(result instanceof Map)) return

    // Per-node state, radio-aware: Matter -> per-node commissioning poller; otherwise
    // the Z-Wave node-state read (text on the legacy stack, a JSON object on Z-Wave JS). radio arrives lower-cased.
    def nodeId = args?.nodeId?.toString()?.trim()
    def zwData = null
    if (result.zwaveData instanceof Map) zwData = result.zwaveData
    else if (result.zwave instanceof Map && result.zwave.zwaveData instanceof Map) zwData = result.zwave.zwaveData
    boolean zwaveJs = zwData?.zwaveJS == true
    if (nodeId) {
        if (radio == "matter") {
            result.matterPairStatus = _radioGetSafe("/hub/matterPairDeviceStatus", [nodeId: nodeId])
        } else if (zwData?.nodes instanceof List && !_zwNodeListed(zwData.nodes as List, nodeId)) {
            // The hub answers "Done" for any node number, so its own node list decides.
            result.nodeError = _zwNodeMissing(zwData, nodeId)
            nodeId = null
        } else {
            result.nodeState = _radioGetSafe("/hub/zwave2/getNodeState", [node: nodeId])
            // Z-Wave JS only: the interview/command-class detail and the link-reliability test status.
            if (zwaveJs) {
                result.nodeDetails = _radioGetSafe("/hub/zwave2/nodeDetails", [node: nodeId])
                result.linkReliability = _radioGetSafe("/hub/zwave2/linkReliability/status", [node: nodeId])
            } else if (!(radio in ["zigbee", "thread"])) {
                result.nodeDetailsNote = (zwData == null) ? "nodeDetails and linkReliability need the Z-Wave details, which could not be read." :
                                                            "nodeDetails and linkReliability need the Z-Wave JS stack; this hub runs the legacy stack."
            }
        }
    }

    if (radio == "matter") result.wifiCredentials = _radioGetSafe("/hub/matter/wifiCredentials")

    // The Zigbee includes run for radio='zigbee' or an omitted radio; a Z-Wave, Matter or Thread read asked for no Zigbee work.
    boolean zigbee = !(radio in ["zwave", "matter", "thread"])

    if (args?.backupJobId) {
        result.zwaveBackupJob = _radioGetSafe("/hub/zwave/localBackup/job/${URLEncoder.encode(args.backupJobId.toString(), 'UTF-8')}")
    }

    // Lifecycle status pollers -- the in-flight progress reads for the hub_call_zwave
    // operations plus Zigbee network state. (Matter commissioning status is per-node:
    // hub_get_radio_details(radio='matter', nodeId=N).)
    if (args?.includeStatus) {
        result.status = [
            zwaveRepair: _radioGetSafe("/hub/zwaveRepair2Status"),
            zwaveRepairRunning: _radioGetSafe("/hub/checkZwaveRepairRunning"),
            zwaveExclude: _radioGetSafe("/hub/getZwaveExcludeModeStatus"),
            zwaveJoinDiscovery: _radioGetSafe("/hub/searchZwaveDevices"),
            zwaveAntennaTest: _radioGetSafe("/hub/zwave2/antennaTestProgress"),
            zwaveNodeReplace: _radioGetSafe("/hub/zwave/nodeReplace/status"),
            zigbee: _radioGetSafe("/hub/zigbeeInfo/status"),
            // Z-Wave JS stack readiness + interview progress, the Z-Wave local-backup availability
            // ({available, entitled, firmwareVersion, zwaveJSVersion}) and a batch firmware run.
            zwaveJs: _radioGetSafe("/hub/zwave2/updateStatus"),
            zwaveLocalBackup: _radioGetSafe("/hub/zwave/localBackup/status"),
            zwaveFirmwareBatch: _radioGetSafe("/hub/zwave/deviceFirmware/batchProgress"),
            // The hub radio's own firmware update ({stage, status, message}), started by hub_call_destructive_ops.
            zwaveChipFirmware: _radioGetSafe("/hub/zwave/updateHubFirmwareStatus")
        ]
        // Legacy-stack only: Z-Wave JS answers these routes with a 500.
        if (zwData != null && !zwaveJs) {
            result.status.failedNodes = _radioGetSafe("/hub/zwave/getFailedNodes")
            result.status.backgroundRssi = _radioGetSafe("/hub/zwaveRssi")
        }
    }

    // Matter chip-tool logs ({text}, ANSI).
    if (args?.includeLogs) result.matterLogs = _radioGetSafe("/hub/matterLogs/json")

    // The hub runs a fresh Zigbee energy scan on every GET of this endpoint (about 20 s, up to a minute).
    // Anything but a row list is a failed scan; never hand back an error page as scan data.
    if (args?.includeChannelScan && zigbee) {
        String path = "/hub/zigbeeChannelScanJson"
        def scan
        try { scan = _radioGet(path, null, 90) }
        catch (IllegalStateException guardErr) { throw guardErr }
        catch (Exception e) {
            scan = [error: "Failed to fetch ${path}: ${_radioFault(e)}"]
        }
        if (!(scan instanceof List)) {
            def error = scan instanceof Map ? scan.error : null
            String text = ""
            if (!error) {
                String body = scan instanceof Map ? groovy.json.JsonOutput.toJson(scan) : scan ?: ""
                text = body.take(200)
                error = text ?: "${path} returned an unexpected shape"
                text = " (${scan instanceof Map ? "Map" : scan ? "String" : "empty body"}: ${text})"
            }
            mcpLog("warn", "hub-admin", "hub_get_radio_details failed: ${error}${text}")
            scan = [error: error, note: "A scan may still be running: wait a minute before another scan, and check that the Zigbee radio is enabled."]
        }
        result.channelScan = scan
    }

    // SmartStart provisioning entries (cache-bust the list like the UI does).
    if (args?.includeSmartStart) result.smartStart = _radioGetSafe("/mobileapi/zwave/smartstart/list", [t: now()])

    // Firmware-eligible Z-Wave devices + available files.
    if (args?.includeFirmware) {
        result.firmware = [
            devices: _radioGetSafe("/hub/zwave/deviceFirmware/devices"),
            files: _radioGetSafe("/hub/zwave/deviceFirmware/files")
        ]
        // Per node: the device's firmware targets, any update the hub's firmware service offers
        // for it (updateId feeds device_firmware_start_available), the flash progress, and the
        // other nodes a batch run could include (Z-Wave JS).
        if (nodeId && radio != "matter") {
            def q = [nodeId: nodeId]
            result.firmware.node = [
                details: _radioGetSafe("/hub/zwave/deviceFirmware/details", q),
                available: _radioGetSafe("/hub/zwave/deviceFirmware/available", q),
                progress: _radioGetSafe("/hub/zwave/deviceFirmware/progress", q),
                batchCandidates: _radioGetSafe("/hub/zwave/deviceFirmware/batchCandidates", q)
            ]
        }
    }
}

// Shared radio GET: authenticated internal GET, parsed as JSON when the body is
// JSON, returned as a trimmed raw string otherwise (several radio endpoints return
// plain text -- getNodeState, the topology table). THROWS on a hub fault (4xx/5xx/
// timeout) so a WRITE path's existing catch reports success:false rather than a
// fabricated success:true with the error buried in the response. Resilient READS
// (the hub_get_radio_details includes) use _radioGetSafe instead.
// `query` rides hubInternalGet's query MAP -- an embedded '?' in the path is escaped into the
// literal path by the platform client, which 404s these exact routes (see the _hubRequest guard).
private _radioGet(String path, Map query = null, int timeout = 30) {
    def txt = hubInternalGet(path, query, timeout)
    if (!txt) return null
    try { return new groovy.json.JsonSlurper().parseText(txt) }
    catch (Exception parseErr) { return txt.take(8000) }
}

// Non-throwing read variant: a hub fault becomes an {error} map instead of
// propagating, so one bad include (an absent radio) does not
// fail the whole hub_get_radio_details read -- the miss stays visible per-include.
private _radioGetSafe(String path, Map query = null, int timeout = 30) {
    try { return _radioGet(path, query, timeout) }
    catch (IllegalStateException guardErr) {
        // The ?-in-path guard is a server coding bug, not a hub fault -- rethrow it so it cannot
        // be laundered into an {error} map that a caller reports as a per-include miss (see
        // _hubRequest's rethrow contract).
        throw guardErr
    }
    catch (Exception e) {
        mcpLog("debug", "hub-admin", "_radioGetSafe ${path} failed: ${e.message}")
        return [error: "Failed to fetch ${path}: ${e.message}"]
    }
}

// Shared radio POST. body=null -> bare POST (GET-style fetch endpoints accept this);
// a Map -> form-urlencoded (the zwaveNodeId maintenance ops); a String -> raw JSON
// body (the securityKeys/securityCode/nodeReplace/deviceFirmware/smartstart-delete
// endpoints). Returns the parsed-or-raw response body; rethrows so the caller's
// structured error path owns the failure shape.
private _radioPost(String path, body = null) {
    String txt
    if (body == null) {
        txt = hubInternalPost(path)
    } else if (body instanceof Map) {
        txt = hubInternalPostForm(path, body)?.data
    } else {
        // String -> JSON body. hubInternalPostJson already parses JSON for us.
        return hubInternalPostJson(path, body.toString())
    }
    if (!txt) return null
    try { return new groovy.json.JsonSlurper().parseText(txt) }
    catch (Exception parseErr) { return txt.take(2000) }
}

def toolGetMatterDetails(args) {

    def result = [:]

    // Matter fabric + commissioned-device details; `available` says whether the hub offers Matter.
    def endpoint = "/hub/matterDetails/json"
    def matterSuccess = false
    def matterFault = null
    try {
        def responseText = hubInternalGet(endpoint)
        if (responseText) {
            try {
                result.matterData = new groovy.json.JsonSlurper().parseText(responseText)
                result.source = "hub_api"
                result.endpoint = endpoint
                matterSuccess = true
            } catch (Exception parseErr) {
                result.rawResponse = responseText?.take(3000)
                result.source = "hub_api_raw"
                result.endpoint = endpoint
                result.note = "Response was not JSON format"
                matterSuccess = true
            }
        }
    } catch (Exception e) {
        // A thrown request (timeout/500/auth) is a fault, told apart from an empty reply below.
        matterFault = e.message
        mcpLog("warn", "hub-admin", "Matter endpoint ${endpoint} failed: ${matterFault}")
    }

    if (!matterSuccess) {
        result.source = "sdk_only"
        if (matterFault) {
            result.error = "Matter query failed: ${matterFault}"
            result.note = "The hub's Matter details read failed: retry."
        } else {
            result.note = "The hub returned no Matter details."
        }
    } else if (result.matterData instanceof Map && result.matterData.available == false) {
        result.note = "The hub reports Matter is unavailable on it (matterData.available is false)."
    }

    mcpLog("info", "hub-admin", "Retrieved Matter details")
    return result
}

// borderRouterDataset is the Thread operational dataset, which carries the network key.
private Map _threadMasked(Map d) {
    d.borderRouterDataset != null && _redactsCredentials() ? d + [borderRouterDataset: _appConfigRedactedMarker(), redacted: true] : d
}

// The hub's HTTP status leads a fault's text when its message does not already carry it.
private String _radioFault(Exception e) {
    Integer st = _httpStatusOf(e)
    String msg = e.message ?: e.toString()
    return st != null && !msg.contains(st.toString()) ? "HTTP ${st}: ${msg}" : msg
}

// A request that got no answer (a timeout or a dropped connection, no HTTP status): only such a request may still have landed.
private boolean _radioTimedOut(Exception e) {
    if (_httpStatusOf(e) != null) return false
    for (Throwable t = e; t != null; t = t.cause == t ? null : t.cause) {
        if (t.class.name in ["java.net.SocketTimeoutException", "java.net.SocketException"] || t.message?.contains("timed out")) return true
    }
    return false
}

// A write that got no answer may still have landed.
private Map _radioNoAnswer(String what, String radio) {
    [success: false, radio: radio, outcome: "unknown", error: "The ${what} got no answer in time.",
     note: "The outcome is unknown. Read hub_get_radio_details(radio='${radio}') before repeating it."]
}

// The hub's Thread page, separate from Matter. A hub without a Thread radio still answers (enabled:false).
// The details already carry borderRouters and borderRouterDiscovery, so this read does not call
// /hub/thread/borderRouters/json, whose GET starts a discovery (hub_call_matter thread_discover_border_routers does).
def toolGetThreadDetails() {
    def endpoint = "/hub/threadDetails/json"
    def fault = "empty response"
    String detail = ""
    try {
        def data = _radioGet(endpoint)
        if (data instanceof Map && !_radioRefused(data)) return [source: "hub_api", endpoint: endpoint, threadData: _threadMasked(data)]
        if (data instanceof Map) fault = _radioReason(data)
        else if (data != null) {
            detail = ": ${data.toString().take(200)}"
            fault = "the reply was not the Thread details"
        }
    } catch (IllegalStateException g) {
        throw g
    } catch (Exception e) {
        fault = _radioFault(e)
    }
    mcpLog("warn", "hub-admin", "Thread endpoint ${endpoint} failed: ${fault}${detail}")
    return [success: false, endpoint: endpoint, error: "Thread query failed: ${fault}${detail}",
            note: "A hub without a Thread radio still answers this read (enabled:false), so this is a hub fault: retry."]
}

// Reads one radio's details JSON into result[dataKey]. A thrown read is a fault, told apart
// from the empty reply a hub without the radio gives.
private void _radioDetailsRead(String endpoint, Map result, String dataKey, String label) {
    def text
    try { text = hubInternalGet(endpoint) }
    catch (Exception e) {
        mcpLog("warn", "hub-admin", "${label} endpoint ${endpoint} failed: ${e.message}")
        result.success = false
        result.source = "sdk_only"
        result.error = "${label} query failed: ${e.message}"
        result.note = "The hub's ${label} details read failed, so this is not a missing or disabled radio. Retry; if it keeps failing, check the hub's ${label} page."
        return
    }
    if (!text) {
        result.source = "sdk_only"
        result.note = "The hub returned no ${label} details. Showing basic info from the hub SDK."
        return
    }
    result.endpoint = endpoint
    try {
        result.put(dataKey, new groovy.json.JsonSlurper().parseText(text))
        result.source = "hub_api"
    } catch (Exception parseErr) {
        result.rawResponse = text.take(3000)
        result.source = "hub_api_raw"
        result.note = "Response was not JSON format"
    }
}

def toolGetZwaveDetails(args) {

    def result = [:]
    _radioDetailsRead("/hub/zwaveDetails/json", result, "zwaveData", "Z-Wave")
    result.zwaveVersion = (result.zwaveData instanceof Map ? result.zwaveData.firmwareVersion : null) ?: "unavailable"

    if (args?.includeTopology) result.topology = _fetchRadioTopology("zwave")

    mcpLog("info", "hub-admin", "Retrieved Z-Wave details")
    return result
}

// Read-only mesh route map for a radio, from its getChildAndRouteInfoJson GET: Z-Wave nodes and
// source->target connectors, or Zigbee children, neighbours and routes (status, age, nextHopId).
private Map _fetchRadioTopology(String radio) {
    def topo = [:]
    def jsonEndpoint = (radio == "zwave") ? "/hub/zwave/getChildAndRouteInfoJson" : "/hub/zigbee/getChildAndRouteInfoJson"
    topo.endpoint = jsonEndpoint
    try {
        def txt = hubInternalGet(jsonEndpoint)
        if (txt) {
            try { topo.routes = new groovy.json.JsonSlurper().parseText(txt) }
            catch (Exception parseErr) { topo.rawRoutes = txt?.take(8000); topo.note = "Route info was not JSON format" }
        }
    } catch (Exception e) {
        topo.error = "Failed to fetch ${jsonEndpoint}: ${e.message}"
    }
    return topo
}

def toolGetZigbeeDetails(args) {

    def hub = location.hub
    def result = [:]

    // Basic Zigbee info from hub object
    try { result.zigbeeChannel = hub?.zigbeeChannel } catch (Exception e) { result.zigbeeChannel = null }
    try { result.zigbeeId = hub?.zigbeeId } catch (Exception e) { result.zigbeeId = "unavailable" }

    _radioDetailsRead("/hub/zigbeeDetails/json", result, "zigbeeData", "Zigbee")
    if (result.zigbeeChannel == null) result.zigbeeChannel = (result.zigbeeData instanceof Map ? result.zigbeeData.channel : null) ?: "unavailable"

    if (args?.includeTopology) result.topology = _fetchRadioTopology("zigbee")

    mcpLog("info", "hub-admin", "Retrieved Zigbee details")
    return result
}

private Map _parseHubLogLine(String line) {
    if (!line?.trim()) return null
    def parts = line.split("\t", -1)
    if (parts.size() < 2) return null
    if (parts.size() >= 3 && (parts[0] ==~ /\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}(\.\d+)?/)) {
        String message = parts[2..-1].join("\t").trim()
        def source = message.split("\\|", 4)
        boolean identified = source.size() == 4 && (source[0] in ["app", "dev"])
        return [name: identified ? source[2] : "", level: parts[1].trim(), message: message,
                time: parts[0].trim(), type: identified ? source[0] : "",
                sourceId: identified ? source[1] : null, hubLocalTime: true]
    }
    def entry = [name: parts[0].trim(), level: parts[1].trim(),
                 message: parts.size() > 2 ? parts[2].trim() : "",
                 time: parts.size() > 3 ? parts[3].trim() : "",
                 type: parts.size() > 4 ? parts[4].trim() : ""]
    if (parts.size() > 5) {
        entry.message = parts[2..(parts.size() - 3)].join("\t")
        entry.time = parts[-2].trim()
        entry.type = parts[-1].trim()
    }
    return entry
}

// Scoped snapshots live only long enough for a continuation or terminal replay. Bound
// simultaneous snapshots, never their content; retain continuation snapshots until replay expires.
def _nativeLogSnapshot(Map query, Map args) {
    if (!_mrtrReadContinuationActive()) {
        return [state: "ready", text: hubInternalGet("/logs/past/json", query, 30)]
    }
    return _hubReadSnapshot(query, args, null)
}

private String _deviceReadAccessScope() {
    return groovy.json.JsonOutput.toJson([
        selected: (settings.selectedDevices ?: []).collect { it.id.toString() }.sort(),
        children: (getChildDevices() ?: []).collect { it.id.toString() }.sort(),
        bypass: _bypassEnabled()
    ])
}

private def _deviceReadSnapshot(String tool, Map args, Map context) {
    // The worker runs without the request clock: the request's budget belongs to the observing request,
    // and a leaf that honours it would cut a read the continuation exists to finish.
    Map workArgs = _mrtrCopyMap(args)
    workArgs.remove("__reqT0")
    // client: the worker runs as the client that asked, so its tool access and forced masking (hub_get_rule's
    // settings and locals) still apply there.
    Map work = [id: context.id, fresh: context.fresh, tool: tool,
                outerTool: context.outerTool ?: tool,
                args: workArgs, scope: _deviceReadAccessScope(), client: callerClient, cloud: _isCloudRequest()]
    Map snapshot = _hubReadSnapshot(null, args, work)
    if (work.scope != _deviceReadAccessScope()) {
        throw new IllegalArgumentException("Device access changed during this read; start a fresh call.")
    }
    if (snapshot.state == "unscheduled") {
        mcpLog("warn", "mrtr", "Could not schedule the background read for ${tool}; running it in its request")
        return _executeWithDeviceReadContext(tool, args, null)
    }
    if (snapshot.state == "pending") return [status: "in_progress", tool: tool]
    context.fetchedAt = snapshot.fetchedAt
    return _snapshotKeyOrder(new groovy.json.JsonSlurper().parseText(snapshot.text), snapshot.keys)
}

// A parsed snapshot with its top-level keys back in the leaf's order; any key the list lacks follows.
Object _snapshotKeyOrder(Object parsed, List keys) {
    if (!(parsed instanceof Map) || !keys) return parsed
    Map ordered = [:]
    keys.each { key -> if (parsed.containsKey(key)) ordered.put(key, parsed.get(key)) }
    parsed.each { key, value -> if (!ordered.containsKey(key)) ordered.put(key, value) }
    ordered
}

private Map _hubReadSnapshot(Map query, Map args, Map deviceRead) {
    String owner = app?.id?.toString() ?: "0"
    String key = deviceRead != null ? "${owner}:device:${deviceRead.id}".toString() :
        "${owner}:${query?.type ?: 'all'}:${query?.id ?: ''}".toString()
    Map job = null
    String fetchId
    synchronized (NATIVE_LOG_SNAPSHOTS) {
        NATIVE_LOG_SNAPSHOTS.entrySet().findAll { entry ->
            Map value = entry.value as Map
            // Health permits serial 30s traceroute + 30s gateway ping + 90s speedtest + ping work, plus
            // the Troubleshooting Center scan and the LED blink; 240 s outlasts those HTTP deadlines. Every other
            // read gets 90 s, which a channel scan (a 90 s timeout after the details read) can outlast: its worker's
            // result is then discarded with a warning. Neither is a worker cancellation timer.
            long pendingTtl = value.work?.tool == "hub_get_device_health" ? 240000L : 90000L
            // A call that passed fresh counts a finished slot for its own scope (deviceId/appId) only while
            // it is about 5 s old (once no reader holds it). Not for a device read, whose continuation slot
            // keeps its replay TTL; a pending slot keeps its pending TTL.
            long ttl = value.pending == true ? pendingTtl :
                (deviceRead == null && args?.fresh == true && entry.key == key ? 5000L : 30000L)
            // Readers protect normal TTL expiry. A leaked counter must not reserve
            // one of the eight slots forever: recover after ten minutes in this
            // phase. Worker completion resets at, preserving the full replay TTL
            // (a fresh call drops its own slot once it is about 5 s old);
            // fetchId fencing prevents an expired worker publishing into a new slot.
            long age = now() - (value.at as Long)
            age >= 600000L || (age >= ttl && ((value.readers ?: 0) as Integer) == 0)
        }.collect { it.key }.each { NATIVE_LOG_SNAPSHOTS.remove(it) }
        if (deviceRead != null) {
            def current = NATIVE_LOG_SNAPSHOTS[key]
            if (current instanceof Map && current.scope != deviceRead.scope) {
                throw new IllegalArgumentException("Device access changed during this read; start a fresh call.")
            }
            if (!(current instanceof Map) && deviceRead.fresh != true) {
                throw new IllegalArgumentException("Background read snapshot expired or was lost; start a fresh call.")
            }
        }
        // Returning a continuation reserves its snapshot through terminal replay.
        // Completed one-round reads can be evicted after every active caller observes them.
        if (!(NATIVE_LOG_SNAPSHOTS[key] instanceof Map) && NATIVE_LOG_SNAPSHOTS.size() >= 8) {
            def ready = NATIVE_LOG_SNAPSHOTS.findAll { k, v ->
                v.pending != true && v.replayProtected != true && ((v.readers ?: 0) as Integer) == 0
            }
            if (ready) NATIVE_LOG_SNAPSHOTS.remove(ready.min { it.value.at }.key)
            else throw new IllegalStateException("Background read capacity is full; retry after existing snapshots expire.")
        }
        if (!(NATIVE_LOG_SNAPSHOTS[key] instanceof Map) && NATIVE_LOG_SNAPSHOTS.size() < 8) {
            fetchId = java.util.UUID.randomUUID().toString()
            NATIVE_LOG_SNAPSHOTS.put(key, [at: now(), pending: true, fetchId: fetchId])
            if (deviceRead != null) {
                NATIVE_LOG_SNAPSHOTS[key].work = deviceRead
                NATIVE_LOG_SNAPSHOTS[key].scope = deviceRead.scope
            }
            job = [key: key, owner: owner, fetchId: fetchId, query: query, device: deviceRead != null]
        }
        def snapshot = NATIVE_LOG_SNAPSHOTS[key]
        fetchId = snapshot.fetchId
        snapshot.readers = ((snapshot.readers ?: 0) as Integer) + 1
    }
    try {
        return _observeHubReadSnapshot(key, fetchId, job, args)
    } finally {
        synchronized (NATIVE_LOG_SNAPSHOTS) {
            def snapshot = NATIVE_LOG_SNAPSHOTS[key]
            if (snapshot instanceof Map && snapshot.fetchId == fetchId) {
                snapshot.readers = Math.max(0, ((snapshot.readers ?: 0) as Integer) - 1)
            }
        }
    }
}

private Map _observeHubReadSnapshot(String key, String fetchId, Map job, Map args) {
    if (job != null) {
        try {
            runInMillis(WORKER_START_DELAY_MS, "runNativeLogFetch", [overwrite: false, data: job])
        } catch (Exception scheduleError) {
            synchronized (NATIVE_LOG_SNAPSHOTS) {
                if (NATIVE_LOG_SNAPSHOTS[key]?.fetchId == job.fetchId) NATIVE_LOG_SNAPSHOTS.remove(key)
            }
            // A tool read the hub refused to schedule runs in its request instead (see _deviceReadSnapshot).
            if (job.device == true) return [state: "unscheduled"]
            throw scheduleError
        }
    }
    long t0 = args?.__reqT0 instanceof Number ? args.__reqT0 as Long : now()
    long deadline = t0 + _logsJsonObserveWaitMs()
    long remainingBudget = Math.max(0L, deadline - now())
    while (true) {
        long remaining
        synchronized (NATIVE_LOG_SNAPSHOTS) {
            def snapshot = NATIVE_LOG_SNAPSHOTS[key]
            if (!(snapshot instanceof Map) || snapshot.fetchId != fetchId) {
                throw new IllegalStateException("Background read snapshot expired or was lost; start a fresh call.")
            }
            if (snapshot.pending != true) {
                if (snapshot.error) {
                    NATIVE_LOG_SNAPSHOTS.remove(key)
                    if (snapshot.invalid == true) throw new IllegalArgumentException(snapshot.error.toString())
                    throw new IllegalStateException(snapshot.error.toString())
                }
                return [state: "ready", text: snapshot.text, fetchedAt: snapshot.at, keys: snapshot.keys]
            }
            remaining = Math.min(remainingBudget, Math.max(0L, deadline - now()))
            if (remaining <= 0L) {
                snapshot.replayProtected = true
                return [state: "pending"]
            }
        }
        long waitMs = Math.min(WORKER_POLL_MS, remaining)
        pauseExecution(waitMs)
        remainingBudget -= waitMs
    }
}

def runNativeLogFetch(Map job = [:]) { _loadGuardTimed { _runNativeLogFetchBody(job) } }

def _runNativeLogFetchBody(Map job = [:]) {
    if (job.owner != (app?.id?.toString() ?: "0")) return
    Map work = null
    synchronized (NATIVE_LOG_SNAPSHOTS) {
        def current = NATIVE_LOG_SNAPSHOTS[job.key]
        if (!(current instanceof Map) || current.fetchId != job.fetchId || current.pending != true || current.started == true) return
        current.started = true
        work = current.work as Map
    }
    Map result
    Map caller = callerClient
    Long previousWorkerStart = mrtrWorkerSliceStartedAt
    try {
        if (work != null) {
            _keepRequestSettings([cloud: work.cloud == true])
            mrtrWorkerSliceStartedAt = now()
            if (work.scope != _deviceReadAccessScope()) {
                throw new IllegalArgumentException("Device access changed during this read; start a fresh call.")
            }
            // Re-enter the original route so a gateway disabled while this job was queued
            // is checked alongside the live read master and leaf permissions.
            String outer = work.outerTool?.toString() ?: work.tool.toString()
            Map outerArgs = outer == work.tool ? work.args as Map : [tool: work.tool, args: work.args]
            callerClient = work.client as Map
            def payload = _executeWithDeviceReadContext(outer, outerArgs, null)
            String text = groovy.json.JsonOutput.toJson(payload)
            int bytes = text.getBytes("UTF-8").length
            int limit = _responseSizeLimitBytes()
            boolean fits = bytes <= limit
            if (!fits) text = groovy.json.JsonOutput.toJson(_responseTooLargeEnvelope(work.tool.toString(), bytes, limit, payload))
            // The hub's JSON parser sorts keys, so the leaf's top-level order (hub_get_rule's health first) is kept beside the text.
            result = [text: text, scope: work.scope, keys: fits && payload instanceof Map ? payload.keySet().collect { it.toString() } : null]
        } else {
            result = [text: hubInternalGet("/logs/past/json", job.query as Map, 30)]
        }
    } catch (Exception fetchError) {
        boolean invalid = fetchError instanceof IllegalArgumentException
        String error = fetchError.message ?: fetchError.toString()
        if (work != null && !invalid) {
            // Only the class: the text can quote a stored secret the tool read (a page error quoting a password).
            error = "${work.tool} read failed (${fetchError.class.simpleName}); ${work.tool == 'hub_get_radio_details' && (work.args as Map)?.includeChannelScan == true ? 'wait a minute before calling again (an overlapping channel scan returns partial rows)' : 'call it again'}.".toString()
            mcpLog('error', 'hub-admin', "${work.tool} background read failed (${fetchError.class.name})")
        }
        result = [error: error, invalid: invalid]
        if (work != null) result.scope = work.scope
    } finally {
        callerClient = caller
        if (work != null) {
            _keepRequestSettings(null)
            mrtrWorkerSliceStartedAt = previousWorkerStart
        }
    }
    boolean kept = false
    synchronized (NATIVE_LOG_SNAPSHOTS) {
        if (NATIVE_LOG_SNAPSHOTS[job.key]?.fetchId == job.fetchId) {
            NATIVE_LOG_SNAPSHOTS.put(job.key, result + [at: now(), fetchId: job.fetchId, pending: false,
                replayProtected: NATIVE_LOG_SNAPSHOTS[job.key].replayProtected == true,
                readers: NATIVE_LOG_SNAPSHOTS[job.key].readers ?: 0])
            kept = true
        }
    }
    if (!kept) mcpLog("warn", "hub-admin", "A finished ${work?.tool ?: 'log'} read was discarded: its snapshot had expired.")
}

// hub_get_logs reads tabs of the hub's Logs page (mode = the page's own tab key, or a list of them), or
// the MCP app's own log. What each mode accepts; a list of modes also takes pageSize for mcp and
// status (see toolGetHubLogs).
private Map _logsModeArgs() {
    List shared = ["pattern", "patterns", "patternMode", "limit", "cursor", "pageSize"]
    List jobs = shared + ["deviceId", "appId", "fresh"]
    return [
        past: shared + ["level", "minLevel", "summary", "fresh", "deviceId", "appId", "since", "until"],
        devices: shared + ["deviceId", "sortBy", "fresh"],
        apps: shared + ["appId", "sortBy", "fresh"],
        cloudCalls: shared + ["appId"],
        locationEvents: shared + ["since", "until"],
        hubEvents: shared + ["since", "until"],
        scheduledJobs: jobs,
        runningJobs: jobs,
        hubActions: jobs,
        mcp: ["level", "minLevel", "summary", "component"] + (_legacyEngineShown() ? ["ruleId"] : []) + ["pattern", "patterns", "patternMode", "limit", "cursor"],
        status: []
    ]
}

// The fields each tab's own filter box searches.
private List _logsSearchFields(String mode) {
    switch (mode) {
        case "past": return ["name", "message"]
        case "scheduledJobs": case "runningJobs": return ["name", "methodName"]
        case "locationEvents": case "hubEvents": return ["name", "descriptionText", "value"]
        case "mcp": return ["component", "message"]
        default: return ["name"]
    }
}

// Jobs, running jobs and hub actions link to their owner's page; the owner is read from that link.
private Map _logsOwner(link) {
    def m = (link?.toString() ?: "") =~ /^\/(installedapp\/configure|device\/edit)\/(\d+)$/
    if (!m.matches()) return null
    return [type: m.group(1) == "device/edit" ? "device" : "app", id: m.group(2) as Integer]
}

// pattern counts as one more entry of patterns, so a client sending both gets their union ('any', the
// default) or intersection ('all'), never an implicit AND of the two arguments. A row matches a regex
// when any of its tab's searchable fields does.
private Map _logsPatterns(Map args) {
    if (args.pattern != null && !(args.pattern instanceof String)) {
        throw new IllegalArgumentException("pattern must be a string (got ${args.pattern instanceof List ? 'list' : 'non-string'})")
    }
    if (args.patterns != null && !(args.patterns instanceof List)) {
        throw new IllegalArgumentException("patterns must be a list of strings (got ${args.patterns instanceof String ? 'string' : 'non-list'})")
    }
    String patternMode = args.patternMode?.toString()?.toLowerCase()
    if (patternMode != null && !(patternMode in ["any", "all"])) {
        throw new IllegalArgumentException("patternMode must be 'any' or 'all' (got '${args.patternMode}')")
    }
    def compile = { String label, p ->
        if (p != null && !(p instanceof String)) throw new IllegalArgumentException("${label} must be a string")
        if (!p) throw new IllegalArgumentException("${label} must not be null or empty")
        // A backreference turns off the regex engine's memoizing of greedy group loops. Other slow forms
        // (reluctant group repeats, long chains of repeats) are still accepted.
        // Any backslash before 1-9 or k< is refused, whatever precedes it: \c\ and \Q..\E change how escapes pair up.
        if ((p =~ /\\(?:[1-9]|k<)/).find()) {
            throw new IllegalArgumentException("${label} must not hold a backslash followed by 1-9 or k< (a backreference): matching one can take unbounded time")
        }
        if (p.length() > 100) throw new IllegalArgumentException("${label} exceeds 100 char limit (was ${p.length()} chars); split an alternation's alternatives across patterns (patternMode 'any'); otherwise shorten it")
        try {
            return java.util.regex.Pattern.compile(p, java.util.regex.Pattern.CASE_INSENSITIVE)
        } catch (java.util.regex.PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid regex ${label} '${p}': ${e.message}")
        }
    }
    List list = args.pattern != null ? [compile("pattern", args.pattern)] : []
    (args.patterns ?: []).eachWithIndex { p, int i -> list << compile("patterns[${i}]", p) }
    return [list: list, all: patternMode == "all"]
}

private boolean _logsRowMatches(Map row, List fields, Map patterns) {
    List texts = fields.collect { row[it] == null ? "" : row[it].toString() }
    def hit = { java.util.regex.Pattern p -> texts.any { p.matcher(it).find() } }
    if (!patterns.list) return true
    return patterns.all ? patterns.list.every(hit) : patterns.list.any(hit)
}

// since is exclusive and until inclusive, so a row's time passed back as since never returns it again.
private boolean _logsOutsideWindow(Date at, Map query) {
    return (query.since != null && !at.after(query.since)) || (query.until != null && at.after(query.until))
}

private Long _logsRowTime(Map row) {
    return row.date != null ? _parseSinceArg(row.date)?.time : null
}

// since/until for past and the event tabs: a relative age ('90s', '30m', '2h', '7d'; a leading '-'
// is ignored, since clients write ages either way; at most 30 days), ISO-8601 with an offset or Z,
// epoch milliseconds, or a time without a zone, read in the hub's own time zone because that is how
// current past rows give their time.
private Date _logsTimeArg(String name, value) {
    if (value == null) return null
    if (!(value instanceof String) && !(value instanceof Number)) {
        throw new IllegalArgumentException("${name} must be a string or epoch milliseconds")
    }
    String s = value.toString().trim()
    String formats = "use a relative age like '90s', '30m', '2h' or '1d', a time like '2026-06-23 10:00:00' (hub time) or '2026-06-23T16:00:00Z', or epoch milliseconds"
    def rel = s =~ /^-?(\d+)([smhd])$/
    if (rel.matches()) {
        long unitMs = [s: 1000L, m: 60000L, h: 3600000L, d: 86400000L][rel.group(2)] as Long
        // Compare the count before multiplying: a huge count would overflow into a future time.
        if (rel.group(1).length() > 9 || rel.group(1).toLong() > (30L * 86400000L).intdiv(unitMs)) {
            throw new IllegalArgumentException("${name} exceeds the 30d cap (got '${s}'); use an ISO-8601 time for older bounds")
        }
        return new Date(now() - rel.group(1).toLong() * unitMs)
    }
    if (s.isLong()) {
        // A small bare number is a missing unit ('30' for '30m'), not a time in 1970.
        if (s.toLong() < 946684800000L) throw new IllegalArgumentException("Cannot read ${name}='${s}' as a time: ${formats}")
        return new Date(s.toLong())
    }
    def stamp = s =~ /^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2})(\.\d{1,3})?(.*)$/
    if (!stamp.matches()) throw new IllegalArgumentException("Cannot parse ${name}='${s}': ${formats}")
    // toDateTime cannot do this (probed live on 2.5.3.161): it throws on a time without a zone, the form of a
    // past row's time that callers pass back, and rolls '2026-02-30' into March.
    def strict = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
    strict.setLenient(false)
    String zone = stamp.group(4)
    strict.setTimeZone(zone ? TimeZone.getTimeZone("UTC") : _hubTimeZone())
    Date local
    try {
        local = strict.parse("${stamp.group(1)} ${stamp.group(2)}".toString())
    } catch (Exception e) {
        throw new IllegalArgumentException("Cannot parse ${name}='${s}': no such date and time")
    }
    if (!zone) {
        // '.5' is 500 ms: pad the fraction to three digits.
        long fractionMs = stamp.group(3) ? (stamp.group(3).substring(1) + "00").take(3).toLong() : 0L
        return new Date(local.time + fractionMs)
    }
    Date parsed = _parseSinceArg(s)
    if (parsed == null) throw new IllegalArgumentException("Cannot parse ${name}='${s}': ${formats}")
    return parsed
}

// Validate one log tab's arguments and build its query. Throws before anything is read.
private Map _logsQuery(Map args, String mode) {
    if (args.deviceId != null && args.appId != null) {
        throw new IllegalArgumentException("deviceId and appId are mutually exclusive: set only one")
    }
    String deviceId = args.deviceId?.toString()?.trim() ?: null
    String appId = args.appId?.toString()?.trim() ?: null
    // The hub answers an id it cannot read, 0 included, with every owner's rows.
    [deviceId: deviceId, appId: appId].each { key, id ->
        if (id && !(id ==~ /[1-9]\d{0,8}/)) throw new IllegalArgumentException("${key} must be a positive whole number of at most 9 digits (got '${id}')")
    }
    if (args.sortBy != null && !(args.sortBy in ["pct", "count", "total", "stateSize", "name"])) {
        throw new IllegalArgumentException("sortBy must be one of pct, count, total, stateSize, name (got '${args.sortBy}')")
    }
    List levels = _logsFilterArgs(args)
    Map patterns = _logsPatterns(args)
    Date since = _logsTimeArg("since", args.since)
    Date until = _logsTimeArg("until", args.until)
    // A relative age read again on a later page would move the window, so a cursor carries the first page's.
    def kept = (args.cursor ?: "").toString() =~ /~(\d*)~(\d*)$/
    if (kept.find()) {
        since = kept.group(1) ? new Date(kept.group(1).toLong()) : null
        until = kept.group(2) ? new Date(kept.group(2).toLong()) : null
    }
    if (since != null && until != null && !until.after(since)) {
        throw new IllegalArgumentException("until must be later than since (relative ages count back from now, so since='2h' is earlier than until='1h')")
    }
    if (args.limit != null && !_isWholeNumberIn(args.limit, 0L, Integer.MAX_VALUE)) {
        throw new IllegalArgumentException("limit must be a whole number: 0 for every row, or the most rows to return (got '${args.limit}')")
    }
    _logsCheckPageSize(args.pageSize)
    // Defaults: the newest 100 log lines and events, the 20 busiest stat rows, every other row. A paged
    // call has none, since its pages would end there as if the list did.
    int limit
    if (args.limit != null) limit = args.limit as Integer
    else if (args.cursor != null || args.pageSize != null) limit = 0
    else if (mode in ["devices", "apps"]) limit = 20
    else if (mode in ["past", "locationEvents", "hubEvents"]) limit = 100
    else limit = 0
    return [patterns: patterns, since: since, until: until, limit: limit, deviceId: deviceId, appId: appId,
            sortBy: args.sortBy ?: "pct", level: levels,
            window: since != null || until != null ? "~${since?.time ?: ''}~${until?.time ?: ''}".toString() : "",
            // pageSize alone starts paging from the first row.
            cursor: args.cursor != null ? args.cursor : (args.pageSize != null ? "" : null),
            pageSize: args.pageSize != null ? (args.pageSize as Integer) : 100]
}

// The levels a past or mcp row may have, or null for every row. minLevel keeps its level and each more
// severe one, so a row whose level is none of these never passes it. Also holds the summary and fresh
// checks, the cursor refusals included, since every mode that takes either of them passes through here.
private List _logsFilterArgs(Map args) {
    for (String flag in ["summary", "fresh"]) {
        def value = args[flag]
        if (value != null && !(value instanceof Boolean)) {
            throw new IllegalArgumentException("${flag} must be true or false (got '${value.toString().take(40)}').")
        }
    }
    List levels = ["trace", "debug", "info", "warn", "error"]
    String level = args.level?.toString()?.toLowerCase()
    if (level != null && !(level in levels + ["all"])) {
        throw new IllegalArgumentException("level must be one of trace, debug, info, warn, error, all (got '${args.level}')")
    }
    // Truthy, not non-null: a mode list passes cursor '' to every tab, which is a first page.
    if (args.fresh == true && args.cursor) {
        throw new IllegalArgumentException("fresh applies to the first page only: call with cursor '' (or none), then follow nextCursor without fresh")
    }
    if (args.summary == true && args.cursor) {
        throw new IllegalArgumentException("summary returns counts, not pages: drop cursor")
    }
    if (args.minLevel == null) return level && level != "all" ? [level] : null
    if (level && level != "all") throw new IllegalArgumentException("level and minLevel are mutually exclusive: set only one")
    int at = levels.indexOf(args.minLevel.toString().toLowerCase())
    if (at < 0) throw new IllegalArgumentException("minLevel must be one of trace, debug, info, warn, error (got '${args.minLevel}')")
    return levels.drop(at)
}

// summary: counts over every row that passed the filters, in place of the rows. Levels are lowercased
// because the hub writes past rows as WARN/INFO while the MCP log writes warn/info. Sources are capped
// at 50 to bound the response, busiest first with ties by name so the order is stable.
private Map _logsSummary(List rows, String sourceField) {
    Map byLevel = [:]
    Map bySource = [:]
    for (Map row in rows) {
        String lv = row.level?.toString()?.toLowerCase() ?: ""
        String src = row[sourceField]?.toString() ?: ""
        byLevel.put(lv, ((byLevel[lv] ?: 0) as int) + 1)
        bySource.put(src, ((bySource[src] ?: 0) as int) + 1)
    }
    List ranked = bySource.entrySet().sort { a, b -> b.value <=> a.value ?: a.key <=> b.key }
    Map top = [:]
    for (e in ranked.take(50)) top.put(e.key, e.value)
    Map out = [byLevel: byLevel, bySource: top]
    if (ranked.size() > 50) out.sourcesOmitted = ranked.size() - 50
    return out
}

private void _logsCheckPageSize(pageSize) {
    if (pageSize != null && !_isWholeNumberIn(pageSize, 1L, 100L)) {
        throw new IllegalArgumentException("pageSize must be a whole number from 1 to 100 (got '${pageSize}')")
    }
}

private TimeZone _hubTimeZone() {
    return location?.timeZone ?: TimeZone.getTimeZone("UTC")
}

def toolGetHubLogs(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map modeArgs = _logsModeArgs()
        List allModeArgs = modeArgs.values().flatten().unique()
        List modes = args.mode instanceof List ? args.mode*.toString().unique() : [args.mode == null ? "past" : args.mode.toString()]
        if (!modes) throw new IllegalArgumentException("mode must name at least one tab")
        for (m in modes) {
            if (!modeArgs.containsKey(m)) {
                throw new IllegalArgumentException("Invalid log mode: ${m}. Valid modes: ${modeArgs.keySet().join(', ')}")
            }
            boolean listed = args.mode instanceof List
            // In a list, pageSize sets every tab's row count: the MCP log takes it as its limit, status ignores it.
            List takes = modeArgs[m] + (listed && m in ["mcp", "status"] ? ["pageSize"] : [])
            def supplied = (allModeArgs - takes).findAll(this.&_argPresent.curry(args))
            if (supplied) throw new IllegalArgumentException(_logsArgRefusal(m, takes, supplied, modeArgs, listed))
        }
        if (args.mode instanceof List) {
            if (args.cursor != null) throw new IllegalArgumentException("cursor pages one mode: each listed tab returns its first page; call that mode alone with its nextCursor")
            // Validate the list's pageSize and every Logs-page tab before reading any of them; mcp and
            // status check their own arguments when they run.
            _logsCheckPageSize(args.pageSize)
            (modes - ["mcp", "status"]).each(this.&_logsQuery.curry(args))
            // Every tab is answered under its own key, in the listed order, each paged tab as its first page with
            // its own nextCursor. Once a background read is pending the call answers in_progress, so the tabs
            // that can go pending run first and the inline tabs are read only on the leg that answers.
            List inline = ["cloudCalls", "locationEvents", "hubEvents", "status"]
            Map results = [:]
            for (m in modes) results.put(m, null)
            boolean pending = false
            for (m in (modes - inline) + (modes - (modes - inline))) {
                if (pending && m in inline) continue
                Map paging = [:]
                if (modeArgs[m].contains("pageSize")) paging = [cursor: "", pageSize: args.pageSize != null ? args.pageSize : 50]
                else if (modeArgs[m].contains("cursor")) paging = [cursor: ""]
                Map tabArgs = args
                if (m in ["mcp", "status"] && args.pageSize != null) {
                    tabArgs = args.subMap(args.keySet() - ["pageSize"])
                }
                if (m == "mcp" && args.limit == null) tabArgs = tabArgs + [limit: args.pageSize ?: 50]
                Map r
                try {
                    r = toolGetHubLogs(tabArgs + [mode: m] + paging)
                } catch (IllegalArgumentException e) {
                    throw e
                } catch (Exception e) {
                    mcpLogError("monitoring", "hub_get_logs tab ${m} failed", e)
                    r = [success: false, isError: true, error: e.message ?: e.class.simpleName, note: "Call hub_get_logs(mode='${m}') alone to retry it."]
                }
                if (r.status == "in_progress") pending = true
                r.remove("mode")
                results.put(m, r)
            }
            if (pending) {
                return [status: "in_progress", tool: "hub_get_logs", retryable: true,
                        note: "Some tabs are still loading on the hub. Continue with requestState, or repeat the same call on a legacy client."]
            }
            Map out = [modes: results]
            // The Logs page tabs share one fetch: state its uptime and snapshot once, not per tab.
            List shared = results.values().findAll(this.&_logsHasFetchSnapshot)
            if (shared.size() > 1 && shared*.snapshot*.fetchedAt.unique(false).size() == 1 && shared*.uptime.unique(false).size() == 1) {
                out.uptime = shared[0].uptime
                out.snapshot = shared[0].snapshot
                shared*.remove("uptime")
                shared*.remove("snapshot")
            }
            List failed = results.findAll(this.&_logsTabFailed).keySet() as List
            if (failed) {
                out.failedModes = failed
                if (failed.size() == results.size()) {
                    out.success = false
                    out.isError = true
                    out.error = "Every listed tab failed: ${failed.join(', ')}"
                }
            }
            return out
        }
        String mode = modes[0]
        if (mode == "mcp") return toolGetDebugLogs(args)
        if (mode == "status") return toolGetLoggingStatus(args)
        Map query = _logsQuery(args, mode)
        if (mode == "past") {
            Map past = _pastLogs(args, query)
            if (query.deviceId && past.status != "in_progress") {
                // The hub answers [] for an unknown id and for a quiet device alike; an empty scoped read
                // checks the id once so a typo does not read as a silent device.
                past.deviceIdResolved = past.matched > 0 || _fetchDeviceFullJson(query.deviceId)?.device?.id?.toString() == query.deviceId
            }
            return past
        }

        List rows
        Map result = [mode: mode]
        Map logsJsonTables = [devices: "deviceStats", apps: "appStats", scheduledJobs: "jobs", runningJobs: "runningJobs", hubActions: "hubCommands"]
        if (logsJsonTables.containsKey(mode)) {
            def snap
            try {
                snap = _logsJsonSnapshot(args)
            } catch (Exception e) {
                mcpLogError("monitoring", "Failed to read the Logs page", e)
                return _logsJsonFailure("hub_get_logs", e.message ?: e.class.simpleName)
            }
            if (snap.state == "failed") return _logsJsonFailure("hub_get_logs", snap.error)
            if (snap.state == "pending") return _logsJsonInProgress("hub_get_logs")
            Map data = snap.snapshot
            rows = data[logsJsonTables[mode]] ?: []
            query.readAt = data.at
            result.uptime = data.uptime
            if (mode == "devices") result.summary = [devicesUptime: data.devicesUptime, totalDevicesRuntime: data.totalDevicesRuntime, devicePct: data.devicePct]
            if (mode == "apps") result.summary = [appsUptime: data.appsUptime, totalAppsRuntime: data.totalAppsRuntime, appPct: data.appPct]
            result.snapshot = _logsJsonProvenance(data)
        } else {
            // The other tabs are small enough to read inline.
            String path = [cloudCalls: "/logs/cloudCalls/json", locationEvents: "/logs/eventsJson", hubEvents: "/hub/eventsJson"][mode]
            def parsed
            try {
                def text = hubInternalGet(path, null, 30)
                parsed = text?.toString()?.trim() ? new groovy.json.JsonSlurper().parseText(text.toString()) : null
            } catch (Exception e) {
                mcpLogError("monitoring", "${path} read failed", e)
                return [success: false, isError: true, error: "Could not read ${path}: ${e.message ?: e.class.simpleName}",
                        note: "Retry once; the same endpoint feeds the hub's Logs page."]
            }
            boolean shaped = mode == "cloudCalls" ? parsed instanceof Map : parsed instanceof List && !parsed.any { !(it instanceof Map) }
            if (!shaped) {
                return [success: false, isError: true, error: "${path} returned an unexpected shape",
                        note: "The hub's Logs page format may have changed; report it with hub_report_issue."]
            }
            rows = mode == "cloudCalls" ? _cloudCallRows(parsed) : parsed
            if (mode == "cloudCalls") {
                result.timeZone = parsed.timeZone
                if (parsed.startedAt != null) result.countingSince = formatTimestamp(parsed.startedAt as Long)
            }
        }
        return result + _logsPage(mode, rows, query)
    }.call(null)
}

// Names what the mode takes and which modes each refused argument belongs to, so one retry is enough.
private String _logsArgRefusal(String mode, List takes, List supplied, Map modeArgs, boolean listed) {
    String where = supplied.collect { String p ->
        "${p} applies to ${modeArgs.findAll { it.value.contains(p) }.keySet().join(', ')}"
    }.join("; ")
    String fix = listed ? " A list of modes takes only arguments every listed mode accepts: drop ${supplied.join(', ')}, or read those modes in a separate call." : ""
    return "Parameters ${supplied.join(', ')} do not apply to log mode '${mode}', which takes ${takes ? takes.join(', ') : 'no arguments'}. ${where}.${fix}"
}

// Method references over small, fixed-size lists only; see the note above _snapshotFetchedAt.
private boolean _argPresent(Map args, key) {
    return args[key] != null
}

private boolean _logsHasFetchSnapshot(r) {
    return r.snapshot instanceof Map && r.snapshot.background != null
}

// Map.findAll passes key and value, so the unused tab name stays in the signature.
private boolean _logsTabFailed(mode, r) {
    return _isFailureResult(r)
}

// Apps from /logs/cloudCalls/json, each with its hourly counts (newest first, at most 48),
// busiest first.
private List _cloudCallRows(Map raw) {
    Map hoursByApp = [:]
    (raw.hours instanceof List ? raw.hours : []).each { h ->
        if (!(h instanceof Map) || h.appId == null || h.hourStart == null) return
        String key = h.appId.toString()
        if (!hoursByApp.containsKey(key)) hoursByApp.put(key, [])
        hoursByApp.get(key) << [epoch: h.hourStart as Long, count: h.count]
    }
    return (raw.apps instanceof List ? raw.apps : []).findAll { it instanceof Map }.collect { a ->
        List series = (hoursByApp.get(a.id?.toString()) ?: []).sort { -(it.epoch as long) }
        a + [hours: series.take(48).collect { [hourStart: formatTimestamp(it.epoch as Long), count: it.count] }]
    }.sort { -((it.total ?: 0) as long) }
}

// Filter, sort, limit and page one tab's native rows. Rows keep the hub's own field names; jobs,
// running jobs and hub actions gain an owner read from their link.
private Map _logsPage(String mode, List rows, Map query) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        List fields = _logsSearchFields(mode)
        boolean owned = mode in ["scheduledJobs", "runningJobs", "hubActions"]
        boolean timed = mode in ["locationEvents", "hubEvents"]
        int unparseable = 0
        List matched = []
        String wantId = query.deviceId ?: query.appId
        String wantType = query.deviceId ? "device" : "app"
        String statType = mode == "devices" ? "device" : "app"
        for (row in rows) {
            if (!(row instanceof Map)) continue
            Map owner = owned ? _logsOwner(row.link) : null
            Map entry = owner != null ? row + [owner: owner] : row
            if (wantId) {
                Map scope = owned ? owner : [type: statType, id: row.id]
                if (scope?.type != wantType || scope.id?.toString() != wantId) continue
            }
            if (!_logsRowMatches(entry, fields, query.patterns)) continue
            if (timed && (query.since != null || query.until != null)) {
                Date at = row.date != null ? _parseSinceArg(row.date) : null
                if (at == null) unparseable++
                else if (_logsOutsideWindow(at, query)) continue
            }
            matched << entry
        }
        if (mode in ["devices", "apps"]) {
            if (query.sortBy == "name") matched.sort { (it.name ?: "").toString().toLowerCase() }
            else matched.sort { -((it[query.sortBy] ?: 0) as double) }
        }
        // The event tabs and past logs are re-read between pages, newest first, so a row arriving between pages
        // would shift an offset. Their cursor is offset@newestRowTime.rowsAtThatTime, then ~since~until in epoch ms
        // when the call has either: later pages skip newer rows and any row that arrived later with that same time.
        // A stats or job tab has no row order to resume from, so its cursor is offset@readTime and a page from
        // another read says so.
        def cursor = query.cursor
        Long anchor = null
        Integer anchorRows = null
        boolean reread = false
        boolean resumed = false
        if (cursor != null && (timed || mode == "past" || query.readAt != null)) {
            def keyed = cursor.toString() =~ /^(\d+)@(\d+)(?:\.(\d+))?(?:~\d*~\d*)?$/
            resumed = keyed.matches()
            if (resumed) {
                cursor = keyed.group(1)
                anchor = keyed.group(2).toLong()
            }
            if (query.readAt != null) {
                if (resumed) reread = anchor != (query.readAt as Long)
                else anchor = query.readAt as Long
            } else {
                TimeZone pastZone = mode == "past" ? _hubTimeZone() : null
                def rowTime = { Map row -> pastZone != null ? _pastLogTime(row, pastZone)?.time : _logsRowTime(row) }
                if (!resumed) anchor = matched.collect(rowTime).findAll { it != null }.max()
                List atAnchor = anchor == null ? [] : matched.findAll { Map row -> rowTime(row) == anchor }
                anchorRows = resumed && keyed.group(3) != null ? keyed.group(3).toInteger() : atAnchor.size()
                if (resumed) {
                    int late = Math.max(0, atAnchor.size() - anchorRows)
                    matched = matched.findAll { Map row ->
                        Long at = rowTime(row)
                        at == null || at < anchor || (at == anchor && late-- <= 0)
                    }
                }
            }
        }
        Map out = [total: rows.size(), matched: matched.size()]
        if (query.limit > 0 && matched.size() > query.limit) matched = matched.take(query.limit)
        // A list that shrank to before this page has no rows left for it; the note below says why. A past log
        // or event list shrinks when the hub drops its oldest rows or the log is deleted between pages.
        boolean shrunk = (reread || (resumed && query.readAt == null)) && cursor.toBigInteger() >= Math.max(1, matched.size())
        def paged = shrunk ? [page: [], nextCursor: null] : _paginateList(matched, cursor, query.pageSize as int, "hub_get_logs")
        // _pastLogs ends a page early with these when its rows do not fit.
        query.cursorTail = anchor != null ? "@${anchor}${anchorRows != null ? '.' + anchorRows : ''}${query.window ?: ''}".toString() : ""
        query.pageStart = shrunk || !cursor ? 0 : cursor.toString().toInteger()
        if (paged.nextCursor != null) paged.nextCursor = paged.nextCursor + query.cursorTail
        if (reread) {
            out.snapshotChanged = true
            out.note = "The Logs page was read again after this list's first page, so rows may repeat or be missing across its pages. For one consistent list start again with cursor ''."
        }
        else if (shrunk) out.note = "The list now ends before this page: the hub dropped or deleted rows since its first page. Start again with cursor '' for what is left."
        // Null fields are left out of each row and named once in nullFields, so a row without a listed
        // field had it null (location events, for example, have no device fields).
        Set nullFields = new TreeSet()
        out.entries = paged.page.collect { Map row ->
            row.findAll { k, v ->
                if (v == null) nullFields << k.toString()
                v != null
            }
        }
        if (nullFields) out.nullFields = nullFields as List
        out.count = paged.page.size()
        if (paged.nextCursor != null) out.nextCursor = paged.nextCursor
        if (unparseable > 0) out.timeFilterUnparseable = unparseable
        return out
    }.call(null)
}

// Past logs: the hub's log history, newest first. deviceId/appId scope the read on the hub, the
// way the Logs page opened from a device or app does.
private Map _pastLogs(Map args, Map query) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map scope = null
        if (query.deviceId) scope = [type: "dev", id: query.deviceId]
        else if (query.appId) scope = [type: "app", id: query.appId]
        def responseText
        def fetchedAt = null
        try {
            def snapshot = _nativeLogSnapshot(scope, args)
            if (snapshot.state == "pending") {
                return [status: "in_progress", tool: "hub_get_logs", retryable: true,
                        note: "Native log history is still loading. Continue with requestState, or repeat the same call on a legacy client."]
            }
            responseText = snapshot.text
            fetchedAt = snapshot.fetchedAt
        } catch (Exception e) {
            mcpLogError("monitoring", "Failed to fetch hub logs", e)
            throw new IllegalStateException("Failed to fetch hub logs: ${e.message}")
        }
        def rows = null
        try {
            rows = responseText ? new groovy.json.JsonSlurper().parseText(responseText) : []
        } catch (Exception e) {
            mcpLogError("monitoring", "/logs/past/json is not JSON", e)
        }
        if (!(rows instanceof List)) throw new IllegalStateException("Unexpected /logs/past/json response: expected a JSON array")
        // The hub sends each line of a multi-line message as its own row; only the first starts with a time.
        List lines = []
        boolean timed = false
        for (row in rows) {
            String text = row?.toString() ?: ""
            boolean starts = (text =~ /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}(\.\d+)?\t/).find()
            if (timed && !starts) lines[-1] = lines[-1] + "\n" + text
            else lines << text
            timed = timed || starts
        }
        // Current rows carry hub-local time; legacy five-column rows carry UTC.
        TimeZone hubZone = _hubTimeZone()
        List fields = _logsSearchFields("past")
        List entries = []
        int unparseable = 0
        for (line in lines.reverse()) {
            Map entry = _parseHubLogLine(line)
            if (entry == null) continue
            boolean hubLocal = entry.remove("hubLocalTime") == true
            entry.remove("sourceId")
            if (query.level != null && !(entry.level?.toLowerCase() in query.level)) continue
            if (!_logsRowMatches(entry, fields, query.patterns)) continue
            if (query.since != null || query.until != null) {
                Date at = _pastLogTime(entry, hubLocal ? hubZone : TimeZone.getTimeZone("UTC"))
                if (at == null) unparseable++
                else if (_logsOutsideWindow(at, query)) continue
            }
            entries << entry
        }
        // The rows are already filtered above (the hub scoped the read), so a summary counts them as they
        // are and _logsPage only limits and pages them.
        Map page = query + [patterns: [list: []], since: null, until: null, deviceId: null, appId: null]
        Map out = [mode: "past"] + (args.summary == true ? [matched: entries.size()] + _logsSummary(entries, "name") : _logsPage("past", entries, page))
        out.total = lines.size()
        if (!lines && scope == null) {
            out.note = ((out.note ? out.note + " " : "") + "The hub's past log is empty, which does not mean the hub is quiet: once its past logs are deleted, the hub writes no new rows until it reboots (hub_reboot(confirm=true)).").toString()
        }
        if (unparseable > 0) out.timeFilterUnparseable = unparseable
        if (fetchedAt != null) out.snapshot = [fetchedAt: fetchedAt, ageMs: Math.max(0L, now() - (fetchedAt as Long))]
        if (args.summary == true) {
            _pastLogsNoiseNote(out, entries.count { _isBenignRmInternalNoise(it.message) } as int)
            return out
        }
        int budget = _responseSizeLimitBytes() - 2048
        if (_toolResultEnvelopeBytes(out) > budget) {
            List all = out.entries
            // The most rows, newest first, that fit; one row at least, so a page always moves on.
            Closure fitting = { List some ->
                int fits = 1, most = some.size()
                while (fits < most) {
                    int half = (fits + most + 1).intdiv(2)
                    if (_toolResultEnvelopeBytes(out + [entries: some.take(half)]) <= budget) fits = half
                    else most = half - 1
                }
                some.take(fits)
            }
            if (query.cursor == null) {
                all.each { it.message = it.message?.take(200) }
                out.truncated = true
                out.note = "Messages cut to 200 characters to fit the response size limit."
                if (_toolResultEnvelopeBytes(out) > budget) out.entries = fitting(all)
                if (out.entries.size() < all.size()) {
                    out.count = out.entries.size()
                    out.rowsOmitted = all.size() - out.count
                    out.note = out.note + " The oldest ${out.rowsOmitted} of these rows were left out; page with cursor '' to read them all.".toString()
                }
            } else {
                out.entries = fitting(all)
                out.count = out.entries.size()
                List notes = []
                if (out.count < all.size()) {
                    out.nextCursor = "${page.pageStart + out.count}${page.cursorTail}".toString()
                    notes << "This page ended early to fit the response size limit; nextCursor continues with the next row."
                }
                if (_toolResultEnvelopeBytes(out) > budget) {
                    out.entries = out.entries.collect { Map row -> row.collectEntries { k, v -> [(k): v instanceof String ? v.take(200) : v] } }
                    out.truncated = true
                    notes << "This row alone is over the limit, so its text is cut to 200 characters."
                }
                out.note = notes.join(" ")
            }
        }
        _pastLogsNoiseNote(out, out.entries.count { _isBenignRmInternalNoise(it.message) } as int)
        return out
    }.call(null)
}

private void _pastLogsNoiseNote(Map out, int noise) {
    if (noise > 0) {
        out.benignRmNoiseCount = noise
        out.benignRmNoiseNote = "${noise} of these entr${noise == 1 ? 'y is' : 'ies are'} known-benign RM-internal noise (RM 5.1's own 'periodic' method logging an NPE on params.n while it renders the periodic sub-page during a periodic-trigger build). NON-FATAL, NOT an MCP-tool failure -- the trigger bakes correctly. Safe to ignore."
    }
}

private Date _pastLogTime(Map entry, TimeZone zone) {
    // Some firmware puts the timestamp in the first column and leaves time empty.
    String text = entry.time?.toString()?.trim() ?: entry.name?.toString()?.trim()
    if (!text) return null
    def m = text =~ /^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})(\.\d{1,3})?$/
    if (!m.matches()) return _parseSinceArg(text)
    def sdf = new java.text.SimpleDateFormat(m.group(2) ? "yyyy-MM-dd HH:mm:ss.SSS" : "yyyy-MM-dd HH:mm:ss")
    sdf.setTimeZone(zone)
    return sdf.parse(text)
}

// hub_delete_logs: clear the MCP app's own log, delete the hub's past logs, delete one scheduled job the
// way the Logs page's Delete button does (/hub/advanced/deleteScheduledJob, which removes that one
// Quartz job; the page offers no Delete on system jobs, so neither does this) or every job of one app
// or device, or reset the hub's app or device runtime statistics.
def toolDeleteLogs(args) {
    String mode = args.mode?.toString()
    if (!(mode in ["mcp", "past", "scheduledJobs", "appRuntimeStats", "deviceRuntimeStats"])) {
        throw new IllegalArgumentException("mode must be 'mcp' (clear the MCP log), 'past' (delete the hub's past logs), 'scheduledJobs' (delete one scheduled job, or every job of one app or device), 'appRuntimeStats' or 'deviceRuntimeStats' (reset every app's or device's runtime statistics).")
    }
    List owners = ["jobId", "appId", "deviceId"].findAll(this.&_argPresent.curry(args))
    if (mode != "scheduledJobs" && owners) throw new IllegalArgumentException("Only mode='scheduledJobs' takes ${owners.join(', ')}")
    if (mode == "appRuntimeStats") return _deleteAppRuntimeStats(args)
    if (mode == "mcp") {
        if (_argPresent(args, "confirm")) throw new IllegalArgumentException("Parameter confirm does not apply to mode='mcp'")
        Map cleared = clearDebugLogEntries()
        mcpLog("info", "server", "MCP log cleared (${cleared.clearedCount != null ? "${cleared.clearedCount} entries" : 'entry count not loaded'})")
        return [success: true, mode: mode] + cleared
    }
    if (mode != "scheduledJobs") {
        if (args.confirm != true) throw new IllegalArgumentException("mode='${mode}' needs confirm=true: it cannot be undone.${mode == 'past' ? ' The hub then writes no new past-log rows until it reboots, and the MCP log, rebuilt from the past log, loses every entry written before that reboot: those from before the last app update or hub restart at its next read, if it has not been read since, and the rest at the next app update or hub restart; hub_reboot(confirm=true, purgeLogs=true) clears them and keeps logging.' : ''}")
        return _deleteHubLogData(mode)
    }
    if (owners.size() > 1) throw new IllegalArgumentException("Pass one of jobId, appId or deviceId, not ${owners.join(' and ')}")
    if (owners && owners[0] != "jobId") return _deleteOwnerJobs(args, owners[0] as String)
    if (args.jobId != null && !(args.jobId instanceof String)) throw new IllegalArgumentException("jobId must be a string, e.g. app12Recur.poll")
    String jobId = args.jobId?.trim()
    if (!jobId) throw new IllegalArgumentException("jobId is required: the id of a row from hub_get_logs(mode='scheduledJobs'), e.g. app12Recur.poll; or pass appId or deviceId to delete every job of one app or device")
    def key = jobId =~ /^([^.]+)\.(.+)$/
    if (!key.matches()) throw new IllegalArgumentException("jobId '${jobId}' is not a scheduled-job id (group.name, e.g. app12Recur.poll)")
    if (jobId.startsWith("system.")) throw new IllegalArgumentException("System jobs cannot be deleted; the Logs page offers no Delete for them either")
    def ownerMatch = key.group(1) =~ /^(app|dev)(\d+)(Recur|Once)$/
    if (ownerMatch.matches() && ownerMatch.group(2).length() > 9) {
        throw new IllegalArgumentException("jobId '${jobId}' names no app or device on this hub; read current ids with hub_get_logs(mode='scheduledJobs')")
    }
    Map owner = ownerMatch.matches() ? [type: ownerMatch.group(1) == "dev" ? "device" : "app", id: ownerMatch.group(2) as Integer] : null
    if (owner) _requireJobOwnerAccess(owner.type as String, owner.id.toString(), jobId)
    if (args.confirm != true) throw new IllegalArgumentException("Deleting scheduled job ${jobId} needs confirm=true")
    Map sent = _sendJobDelete(jobId, _budgetedRequestTimeoutS(now()))
    if (sent.state == "failed") {
        return [success: false, isError: true, jobId: jobId, error: sent.error,
                note: "Check hub_get_logs(mode='scheduledJobs') before retrying: the job may already be gone."]
    }
    if (sent.state == "deleted") {
        Map out = [success: true, mode: mode, jobId: jobId,
                   note: "Only this scheduled run is gone. Its owner is unchanged and schedules it again if its own code does, for example when its settings are saved."]
        if (owner) out.owner = owner
        return out
    }
    if (sent.state == "gone") {
        return [success: false, isError: true, jobId: jobId, error: "No scheduled job ${jobId} exists",
                note: "A one-time job is gone once it has run, and an earlier delete of it may already have worked. Read current ids with hub_get_logs(mode='scheduledJobs')."]
    }
    return [success: false, isError: true, jobId: jobId, error: sent.error]
}

// Deletes one job with the Logs page's own request: [state: deleted | gone (no such job) | refused | failed],
// the last two with an error.
private Map _sendJobDelete(String jobId, int timeoutS) {
    String reply
    try {
        reply = hubInternalGet("/hub/advanced/deleteScheduledJob", [id: jobId], timeoutS)?.toString()?.trim()
    } catch (Exception e) {
        mcpLogError("monitoring", "deleteScheduledJob ${jobId} failed", e)
        return [state: "failed", error: "The delete request failed: ${e.message ?: e.class.simpleName}".toString()]
    } finally {
        // Whatever the hub answered, the cached jobs table may now be wrong, and so may the copy a
        // fetch already in flight is about to publish.
        _logsJsonInvalidate()
    }
    if (reply == "done") {
        mcpLog("info", "monitoring", "Deleted scheduled job ${jobId}")
        return [state: "deleted"]
    }
    return reply == "job does not exist" ? [state: "gone"] :
        [state: "refused", error: "The hub did not delete ${jobId}: ${reply ?: 'empty reply'}".toString()]
}

// A job's owner is guarded like the owner itself: a device outside this server's device access,
// a protected app, and (for a client token) the MCP app's own background workers. jobId is null
// when every job of the owner is the target.
private void _requireJobOwnerAccess(String type, String ownerId, String jobId) {
    if (type == "device") {
        try {
            _requireDeviceToolAccess(ownerId)
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("${jobId ? "Job ${jobId} belongs to device ${ownerId}, which is" : "Device ${ownerId} is"} outside this server's device access, so ${jobId ? 'it' : 'its scheduled jobs'} cannot be deleted here.")
        }
        return
    }
    if (callerClient != null && ownerId == app.id?.toString()) {
        throw new IllegalArgumentException("A per-client access token cannot delete the MCP Rule Server app's own scheduled jobs.")
    }
    if (_protectedAppIds().contains(ownerId)) {
        throw new IllegalArgumentException("App ${ownerId} is protected, so its scheduled jobs cannot be deleted. Manage Protected apps on the Advanced page of the MCP server's Hubitat app.")
    }
}

// mode='scheduledJobs' with appId or deviceId: reads the owner's jobs once, then deletes each one the way
// jobId does, because the hub answers that request for each job (deleteAppJobs/deleteDeviceJobs reply "done"
// for any id).
private Map _deleteOwnerJobs(Map args, String idKey) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        def raw = args[idKey]
        String id = raw instanceof String || raw instanceof Integer || raw instanceof Long ? raw.toString().trim() : ""
        if (!(id ==~ /[1-9]\d{0,8}/)) throw new IllegalArgumentException("${idKey} must be a positive whole number, as a string or an integer, e.g. 12")
        String type = idKey == "appId" ? "app" : "device"
        _requireJobOwnerAccess(type, id, null)
        if (args.confirm != true) throw new IllegalArgumentException("Deleting every scheduled job of ${type} ${id} needs confirm=true")
        Map out = [success: false, mode: "scheduledJobs", (idKey): id]
        long t0 = now()
        Map read = _logsJsonOwnerJobIds([type: type, id: id as Integer], [__reqT0: t0, fresh: true])
        if (read.state == "pending") {
            return out + [error: "Nothing was deleted: the Logs page read is still in progress.",
                          note: "Repeat the identical call promptly (within a few seconds): it is then served by the read this call started."]
        }
        if (read.state == "failed") {
            Map failure = _logsJsonFailure("hub_delete_logs", read.error as String)
            return out + [error: "Nothing was deleted: ${failure.error}".toString(), note: failure.note]
        }
        List jobIds = read.ids
        String check = "hub_get_logs(mode='scheduledJobs', ${idKey}='${id}', fresh=true)"
        if (!jobIds) return out + [error: "The hub lists no scheduled jobs for ${type} ${id}, so nothing was deleted.",
                                   note: "A job scheduled in the last few seconds may not be listed yet: wait 5 seconds, then repeat this call or read ${check}.".toString()]
        List deleted = [], gone = [], failed = [], unsent = []
        jobIds.eachWithIndex { String jobId, int i ->
            // Past the time budget the rest wait for another call, so the answer still carries what was deleted.
            if (i > 0 && (unsent || _resumableBudgetExceeded(t0))) {
                unsent << jobId
                return
            }
            Map sent = _sendJobDelete(jobId, _budgetedRequestTimeoutS(t0))
            if (sent.state == "deleted") deleted << jobId
            else if (sent.state == "gone") gone << jobId
            else failed << [jobId: jobId, error: sent.error]
        }
        out.success = !failed && !unsent
        out.deletedJobIds = deleted
        if (gone) out.alreadyGoneJobIds = gone
        if (failed) out.failedJobs = failed
        if (unsent) out.notSentJobIds = unsent
        String again = "The ${type} schedules jobs again only if its own code does, for example when its settings are saved."
        if (out.success) {
            out.note = again
            return out
        }
        if (deleted) out.partial = true
        out.error = [failed ? "${failed.size()} of ${jobIds.size()} jobs could not be deleted." : null,
                     unsent ? "The call's time ran out before ${unsent.size()} of ${jobIds.size()} jobs." : null].findAll().join(" ")
        out.note = "${failed ? "A job whose request failed may still have been deleted: read ${check} first. " : ''}Repeat the same call for the jobs still listed. ${again}".toString()
        return out
    }.call(null)
}

// The ids of the owner's jobs on the Logs page: [state: ready, ids], [state: pending] or [state: failed, error].
private Map _logsJsonOwnerJobIds(Map owner, Map window) {
    try {
        Map snap = _logsJsonSnapshot(window)
        if (snap.state != "ready") return [state: snap.state, error: snap.error]
        return [state: "ready", ids: (snap.snapshot.jobs ?: []).findAll { it.id && _logsOwner(it.link) == owner }.collect { it.id.toString() }]
    } catch (Exception e) {
        mcpLogError("monitoring", "hub_delete_logs could not read the hub's Logs page", e)
        return [state: "failed", error: e.message ?: e.class.simpleName]
    }
}

// mode='past' empties the past log, after which the hub writes no new rows to it until it reboots (the MCP
// log loses every entry written before that reboot: its in-memory entries last until the next app update or
// reboot, and its first read after one finds nothing older to recover);
// mode='deviceRuntimeStats' zeroes every Device Stats row's total and count, keeping the rows.
private Map _deleteHubLogData(String mode) {
    boolean past = mode == "past"
    String path = past ? "/hub/advanced/deletePastLogs" : "/hub/advanced/resetDeviceRuntimeStats"
    String verify = past ? "hub_get_logs(mode='past', limit=1)" : "hub_get_logs(mode='devices')"
    String unsure = "The hub may still have applied it: read ${verify} before repeating.${past ? ' If that log is empty, the hub writes no new past-log rows until it reboots: hub_reboot(confirm=true).' : ''}"
    String reply
    try {
        reply = hubInternalGet(path, null, _budgetedRequestTimeoutS(now()))?.toString()?.trim()
    } catch (Exception e) {
        mcpLogError("monitoring", "${path} failed", e)
        return [success: false, mode: mode, error: "The request failed: ${e.message ?: e.class.simpleName}", note: unsure]
    } finally {
        _logsJsonInvalidate()
        // A kept or pending past-log read would serve the deleted rows; a device read (the only kind with a scope) stays.
        if (past) {
            synchronized (NATIVE_LOG_SNAPSHOTS) {
                NATIVE_LOG_SNAPSHOTS.keySet().removeAll(NATIVE_LOG_SNAPSHOTS.findAll { k, v -> v.scope == null }.keySet())
            }
        }
    }
    if (!(past ? reply?.startsWith("done") : reply == "ok")) {
        mcpLog("warn", "monitoring", "hub_delete_logs mode=${mode}: the hub did not accept ${path}: ${reply ?: 'empty reply'}")
        return [success: false, mode: mode, reply: reply, error: "The hub did not accept ${path}: ${reply ?: 'empty reply'}", note: unsure]
    }
    mcpLog("warn", "monitoring", "hub_delete_logs mode=${mode}: ${reply}")
    if (!past) return [success: true, mode: mode, reply: reply]
    return [success: true, mode: mode, reply: reply,
            note: "The hub writes no new past-log rows until it reboots: hub_reboot(confirm=true). The MCP log, rebuilt from the past log, loses every entry written before that reboot: those from before the last app update or hub restart at its next read, if it has not been read since, and the rest at the next app update or hub restart."]
}

// Seconds a hub request may take, t0 being when the call started. A call that runs in its own request (a 2025-11-25
// client's, or one the hub refused a worker for) gets what is left of the time budget, at least 2 s (so it can overrun
// by that much) and at most 10 s. A background worker, whose length no reply depends on, and a call with no budget get 30 s.
private int _budgetedRequestTimeoutS(long t0) {
    if (mrtrWorkerSliceStartedAt != null) return 30
    long budget = _isCloudRequest() ? _relayBudgetMs() : _lanBudgetMs()
    return budget > 0L ? Math.max(2L, Math.min(10L, (budget - (now() - t0)).intdiv(1000L))) as int : 30
}

// mode='appRuntimeStats': zero every app's App Stats busy counter (the limiter compares this app's
// busy time plus that of the app or device it calls -- its own a second time when it calls itself --
// against uptime x its threshold), reading this app's row before and after to prove it.
private Map _deleteAppRuntimeStats(Map args) {
    if (args.confirm != true) {
        throw new IllegalArgumentException("Resetting the hub's app runtime statistics needs confirm=true: it zeroes the busy time of every app on the Logs page's App Stats tab, not only this one.")
    }
    // Both reads share one observation window from here, which keeps the call near the request's budget.
    Map window = [__reqT0: now()]
    _logsJsonInvalidate()
    Map before = _logsJsonOwnAppStat(false, window)
    // A reset that timed out may still run, which a retry repeats harmlessly.
    String reply = _resetAppRuntimeStatsNow(_budgetedRequestTimeoutS(window.__reqT0 as long))
    mcpLog("warn", "monitoring", reply == "ok" ? "The hub's app runtime statistics were reset (hub_delete_logs)"
                                               : "Resetting the hub's app runtime statistics failed (hub_delete_logs): ${reply ?: 'empty reply'}")
    Map after = _logsJsonOwnAppStat(false, window)
    // After the reset an absent row is total 0 (the hub lists only apps with activity since the last reset).
    if (after.missing == true) after = [totalMs: 0L, count: 0L]
    Long uptimeS = null
    try { def up = location?.hub?.uptime; if (up != null) uptimeS = up as long } catch (Exception ignored) { }
    int pct = _loadGuardThresholdPct()
    Map out = [success: reply == "ok", mode: "appRuntimeStats",
               before: before.totalMs != null ? [totalMs: before.totalMs, count: before.count] : null,
               after: after.totalMs != null ? [totalMs: after.totalMs, count: after.count] : null,
               verified: after.totalMs != null && before.totalMs != null &&
                   ((after.totalMs as long) < (before.totalMs as long) || ((before.totalMs as long) == 0L && (after.totalMs as long) == 0L)),
               uptimeSeconds: uptimeS, thresholdPct: pct,
               limitMs: uptimeS != null ? uptimeS * pct * 10L : null]
    if (reply != "ok") {
        out.isError = true
        out.error = "The hub did not reset its app runtime statistics: ${reply ?: 'empty reply'}".toString()
    } else if (before.totalMs != null && after.totalMs != null && (before.totalMs as long) > 0L
               && (after.totalMs as long) >= (before.totalMs as long)) {
        out.success = false
        out.isError = true
        out.error = "The reset did not take: this app's App Stats total was ${before.totalMs} ms before and ${after.totalMs} ms after."
    }
    List unread = []
    if (before.totalMs == null) unread << "before: ${before.error}"
    if (after.totalMs == null) unread << "after: ${after.error}"
    if (unread) out.note = "This app's App Stats row could not be read (${unread.join('; ')}), so the reset is not verified; read it with hub_get_logs(mode='apps')."
    else mcpLog("info", "monitoring", "App runtime statistics reset: this app ${before.totalMs} ms -> ${after.totalMs} ms")
    return out
}

// /logs/json is the hub's whole live Logs page in one document: every device and app stat and
// the job tables behind five of hub_get_logs' modes. It grows with device and app count, so on a
// large hub one fetch can outrun the cloud relay's ceiling, and a client then sees a 502 with
// nothing to retry. When the request's transport carries a time budget (relayBudgetMs over the
// cloud, lanBudgetMs on the LAN) the fetch therefore runs in a scheduled worker, and its tables
// are held in the JVM for a short window so every mode and cursor page answers from one fetch.
// Keep any new /logs/json consumer on _logsJsonSnapshot (sandbox_lint enforces it).
def _logsJsonSnapshotTtlMs() { 30000L }
// A fetch marker or failure older than this is treated as stale: the marker no longer blocks a
// new worker, and the failure is no longer reported. It is a bound, not proof the worker died,
// so every publish is fenced by the fetchId the worker was scheduled with.
def _logsJsonFetchStaleMs() { 45000L }

// How long a budgeted request may wait for the worker before handing back in_progress. The
// leg does nothing else, so it keeps 1500 ms of headroom under the budget (the write
// observer's cloud path keeps 2000 ms), capped so eight continuation slices still cover the
// Logs fetch's own 30 s timeout. They do not cover a channel scan's 90 s fetch: a scan that outlasts
// the first leg and eight slices (about 40 s over the cloud) ends in slow_read_timeout.
def _logsJsonObserveWaitMs() {
    boolean cloud = _isCloudRequest()
    long cap = cloud ? 4500L : 6000L
    long budget = cloud ? _relayBudgetMs() : _lanBudgetMs()
    if (budget <= 0L) return cap
    return Math.max(1L, Math.min(cap, budget - 1500L))
}

def _logsJsonUsesBackgroundFetch() { _mrtrReadContinuationActive() }

// The page's formatted* columns are display copies of the raw values beside them.
private List _logsJsonStats(List statsList) {
    return statsList.collect { stat -> stat.findAll { k, v -> !k.toString().startsWith("formatted") } }
}

// A present table that is not an array, or a table row that is not an object, is a changed
// contract and must fail loudly rather than be reported as an empty hub.
private List _logsJsonTable(Map data, String key) {
    def table = data[key]
    if (table == null) return []
    if (!(table instanceof List)) throw new IllegalStateException("Unexpected /logs/json response: '${key}' is not an array")
    if (table.any { !(it instanceof Map) }) {
        throw new IllegalStateException("Unexpected /logs/json response: '${key}' contains a non-object entry")
    }
    return table
}

// Fetch, keep the page's tables and summary fields, and publish. Runs inline on an unbudgeted request
// and inside runLogsJsonFetch for budgeted ones. A worker passes the fetchId it was scheduled
// with and an inline fetch takes the current one; a fetch whose id was replaced meanwhile (a
// newer worker, a job delete or a runtime-statistics reset) parses for nothing and publishes nothing.
def _logsJsonFetchAndPublish(Long fetchId = null, boolean background = false) {
    if (fetchId == null) fetchId = _logsJsonFetchId()
    long t0 = now()
    def responseText = hubInternalGet("/logs/json", null, 30)
    if (!responseText) throw new RuntimeException("No data returned from /logs/json")
    def data = new groovy.json.JsonSlurper().parseText(responseText)
    if (!(data instanceof Map)) throw new IllegalStateException("Unexpected /logs/json response: expected a JSON object")
    if (data.jobs == null && data.deviceStats == null && data.appStats == null) {
        throw new IllegalStateException("Unexpected /logs/json response: no jobs or stats tables (page shape changed?)")
    }
    def snap = [
        at: now(), fetchMs: now() - t0, background: background,
        uptime: data.uptime,
        devicesUptime: data.devicesUptime, totalDevicesRuntime: data.totalDevicesRuntime, devicePct: data.devicePct,
        appsUptime: data.appsUptime, totalAppsRuntime: data.totalAppsRuntime, appPct: data.appPct,
        deviceStats: _logsJsonStats(_logsJsonTable(data, "deviceStats")),
        appStats: _logsJsonStats(_logsJsonTable(data, "appStats")),
        jobs: _logsJsonTable(data, "jobs"),
        runningJobs: _logsJsonTable(data, "runningJobs"),
        hubCommands: _logsJsonTable(data, "hubCommands")
    ]
    synchronized (LOGS_JSON_SNAPSHOT) {
        if (_logsJsonFetchId() != fetchId) return snap
        LOGS_JSON_SNAPSHOT.snapshot = snap
        LOGS_JSON_SNAPSHOT.remove("fetchError")
        // The hub's own count of this app's busy time also covers what the load guard's estimate
        // misses. Inside the fence, so a fetch a reset has fenced off can never raise it.
        try {
            String appId = app?.id?.toString()
            def own = appId ? snap.appStats.find { it.id?.toString() == appId } : null
            if (own?.total != null) {
                synchronized (LOAD_GUARD) { LOAD_GUARD.busyMs = Math.max(_loadGuardBusyMs(), own.total as long) }
            }
        } catch (Exception ignored) { }   // a correction only; it must never fail the fetch
    }
    return snap
}

// Provenance a client can read back: whether this answer came from a cached snapshot, how old
// it is, and whether the fetch ran in the background worker. Makes cache reuse observable.
private Map _logsJsonProvenance(Map snap) {
    return [fetchedAt: snap.at, ageMs: Math.max(0L, now() - (snap.at as Long)),
            fetchMs: snap.fetchMs, background: snap.background == true,
            budgeted: _logsJsonUsesBackgroundFetch()]
}

// The kept Logs page read, or null when there is none or it is too old: past the 30 s TTL, or, with
// withinFiveSeconds (a read that passed fresh), past about 5 s since it was published.
private Map _logsJsonFreshSnapshot(boolean withinFiveSeconds) {
    synchronized (LOGS_JSON_SNAPSHOT) {
        def snap = LOGS_JSON_SNAPSHOT.snapshot
        if (snap instanceof Map && snap.at instanceof Long
                && now() - (snap.at as Long) < (withinFiveSeconds ? 5000L : _logsJsonSnapshotTtlMs())) return snap
        return null
    }
}

private long _logsJsonFetchId() {
    synchronized (LOGS_JSON_SNAPSHOT) {
        return (LOGS_JSON_SNAPSHOT.fetchId instanceof Long) ? (LOGS_JSON_SNAPSHOT.fetchId as Long) : 0L
    }
}

// Drop the snapshot and fence off any fetch in flight: advancing fetchId keeps it from
// publishing, and clearing the worker's marker lets the next read schedule a new one at once.
private void _logsJsonInvalidate() {
    synchronized (LOGS_JSON_SNAPSHOT) {
        LOGS_JSON_SNAPSHOT.remove("snapshot")
        LOGS_JSON_SNAPSHOT.remove("fetchStartedAt")
        LOGS_JSON_SNAPSHOT.fetchId = _logsJsonFetchId() + 1L
    }
}

// Schedule the worker unless a non-stale fetch is already in flight. The marker is owned by a
// fetchId; a scheduling failure rolls back exactly that marker and propagates.
private void _logsJsonEnsureFetchScheduled() {
    long fetchId
    synchronized (LOGS_JSON_SNAPSHOT) {
        def startedAt = LOGS_JSON_SNAPSHOT.fetchStartedAt
        if (startedAt instanceof Long && now() - (startedAt as Long) < _logsJsonFetchStaleMs()) return
        fetchId = _logsJsonFetchId() + 1L
        LOGS_JSON_SNAPSHOT.fetchId = fetchId
        LOGS_JSON_SNAPSHOT.fetchStartedAt = now()
    }
    try {
        runInMillis(WORKER_START_DELAY_MS, "runLogsJsonFetch", [overwrite: false, data: [fetchId: fetchId]])
    } catch (Exception scheduleErr) {
        synchronized (LOGS_JSON_SNAPSHOT) {
            if (LOGS_JSON_SNAPSHOT.fetchId == fetchId) LOGS_JSON_SNAPSHOT.remove("fetchStartedAt")
        }
        throw scheduleErr
    }
}

def runLogsJsonFetch(Map job = [:]) { _loadGuardTimed { _runLogsJsonFetchBody(job) } }

def _runLogsJsonFetchBody(Map job = [:]) {
    Long fetchId = null
    try { fetchId = job?.fetchId as Long } catch (Exception ignored) { fetchId = null }
    try {
        _logsJsonFetchAndPublish(fetchId, true)
    } catch (Exception e) {
        mcpLogError("monitoring", "Background /logs/json fetch failed", e)
        String detail = e.message?.toString()?.trim()
        if (!detail) detail = "${e.class.simpleName} while fetching /logs/json".toString()
        synchronized (LOGS_JSON_SNAPSHOT) {
            if (fetchId == null || LOGS_JSON_SNAPSHOT.fetchId == fetchId) {
                LOGS_JSON_SNAPSHOT.fetchError = [at: now(), message: detail]
            }
        }
    } finally {
        synchronized (LOGS_JSON_SNAPSHOT) {
            if (fetchId == null || LOGS_JSON_SNAPSHOT.fetchId == fetchId) LOGS_JSON_SNAPSHOT.remove("fetchStartedAt")
        }
    }
}

// The most recent worker failure, while it is younger than the stale bound. It stays visible to
// every caller until a later fetch succeeds (publishing clears it) or it ages out, so a legacy
// client repeating the call sees the same error and stops instead of polling.
private Map _logsJsonRecentFetchError() {
    synchronized (LOGS_JSON_SNAPSHOT) {
        def failure = LOGS_JSON_SNAPSHOT.fetchError
        if (!(failure instanceof Map)) return null
        if (!(failure.at instanceof Long) || now() - (failure.at as Long) >= _logsJsonFetchStaleMs()) {
            LOGS_JSON_SNAPSHOT.remove("fetchError")
            return null
        }
        return [:] + failure
    }
}

// Resolve the snapshot for one request. Exactly one of:
//   [state: "ready", snapshot: ...]   a snapshot inside its TTL (5 s when args carry fresh;
//                                     fetched inline when unbudgeted)
//   [state: "pending"]                a budgeted request whose worker has not landed yet
//   [state: "failed", error: ...]     the most recent worker failure; a retry is already scheduled
def _logsJsonSnapshot(Map args) {
    boolean wantFresh = args?.fresh == true
    def fresh = _logsJsonFreshSnapshot(wantFresh)
    if (fresh != null) return [state: "ready", snapshot: fresh]
    if (!_logsJsonUsesBackgroundFetch()) return [state: "ready", snapshot: _logsJsonFetchAndPublish()]
    def failure = _logsJsonRecentFetchError()
    if (failure != null) {
        _logsJsonEnsureFetchScheduled()
        return [state: "failed", error: failure.message]
    }
    long t0 = (args?.__reqT0 instanceof Number) ? (args.__reqT0 as Long) : now()
    _logsJsonEnsureFetchScheduled()
    long deadline = t0 + _logsJsonObserveWaitMs()
    // remainingBudget bounds the loop even when the clock does not advance between pauses.
    long remainingBudget = Math.max(0L, deadline - now())
    while (true) {
        fresh = _logsJsonFreshSnapshot(wantFresh)
        if (fresh != null) return [state: "ready", snapshot: fresh]
        failure = _logsJsonRecentFetchError()
        // The retry after a failure, or the replacement for a fetch that a job delete or a statistics reset fenced off meanwhile.
        _logsJsonEnsureFetchScheduled()
        if (failure != null) return [state: "failed", error: failure.message]
        long remaining = Math.min(remainingBudget, Math.max(0L, deadline - now()))
        if (remaining <= 0L) return [state: "pending"]
        long sleepMs = Math.min(WORKER_POLL_MS, remaining)
        try {
            pauseExecution(sleepMs as Long)
        } catch (Exception waitErr) {
            // Not an ordinary timeout: name the exception so a scheduler fault does not hide
            // behind normal-looking in_progress traffic.
            mcpLog("warn", "monitoring", "Snapshot wait interrupted (${waitErr.class.simpleName}): ${waitErr.message}")
            return [state: "pending"]
        }
        remainingBudget -= sleepMs
    }
}

// This app's App Stats row from the Logs page: [totalMs, count], or [error] when unreadable.
// fresh: read the page inline, as the load guard's scheduled jobs need -- outside a request a LAN
// time budget would route them through the background fetch and its retained failure.
// args: the observation window (__reqT0) a budgeted read waits against; two reads can share one.
Map _logsJsonOwnAppStat(boolean fresh = false, Map args = null) {
    try {
        Map snap = fresh ? [state: "ready", snapshot: _logsJsonFetchAndPublish()] : _logsJsonSnapshot(args ?: [:])
        if (snap.state != "ready") return [error: snap.state == "failed" ? "Logs page read failed: ${snap.error}".toString() : "Logs page read still in progress"]
        def row = (snap.snapshot.appStats ?: []).find { it.id?.toString() == app.id?.toString() }
        if (row == null) return [error: "no App Stats row for app ${app.id}".toString(), missing: true]
        return [totalMs: (row.total ?: 0) as long, count: (row.count ?: 0) as long]
    } catch (Exception e) {
        return [error: "Logs page read failed: ${e.message ?: e.class.simpleName}".toString()]
    }
}

// The remainder envelope for a budgeted request whose fetch is still running. A modern client
// continues it through requestState; a legacy client repeats the identical call.
private Map _logsJsonInProgress(String tool) {
    return [
        status: "in_progress", tool: tool, retryable: true,
        note: "The hub is still producing its Logs page payload (every device and app stat plus the job tables, which grows with hub size). Call ${tool} again with the same arguments; once the fetch finishes, its result is served from a ${(_logsJsonSnapshotTtlMs() / 1000L) as Long} s cache (about 5 s with fresh=true, so repeat promptly)."
    ]
}

// The runtime-error contract for a Logs-page read that could not be served.
private Map _logsJsonFailure(String tool, String detail) {
    String reason = detail?.toString()?.trim() ?: "unknown /logs/json fetch failure"
    return [
        success: false, isError: true, tool: tool,
        error: "${tool} could not read the hub's Logs page: ${reason}",
        note: "Repeat the identical call once${_logsJsonUsesBackgroundFetch() ? ' after a few seconds; a fresh fetch is already scheduled' : ''}. If it fails again, read hub_get_logs(mode='mcp') for the hub-side error.".toString()
    ]
}

def toolGetHubPerformance(args) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        for (String flag in ["recordSnapshot", "includeTableRowCounts"]) {
            def value = args[flag]
            if (value != null && !(value instanceof Boolean)) {
                throw new IllegalArgumentException("${flag} must be true or false (got '${value.toString().take(40)}').")
            }
        }
        def recordSnapshot = args.recordSnapshot == true
        if (args.trendPoints != null && !_isWholeNumberIn(args.trendPoints, 1L, Integer.MAX_VALUE)) {
            throw new IllegalArgumentException("trendPoints must be a whole number of 1 or more (at most 50 are returned; got '${args.trendPoints.toString().take(40)}').")
        }
        int trendPoints = Math.min(args.trendPoints ?: 10, 50) as int

        // Gather current metrics
        def current = [timestamp: formatTimestamp(now()), timestampEpoch: now()]

        try {
            current.freeMemoryKB = _hubNumber(hubInternalGet("/hub/advanced/freeOSMemory"))
        } catch (Exception e) { current.freeMemoryKB = "unavailable" }

        try {
            current.internalTempC = _hubNumber(hubInternalGet("/hub/advanced/internalTempCelsius"))
        } catch (Exception e) { current.internalTempC = "unavailable" }

        _putDatabaseSize(current)

        for (m in [5, 15]) {
            def load = "unavailable"
            try {
                def raw = hubInternalGet("/hub/advanced/cpu${m}min")?.trim()
                if (raw) load = _hubNumber(raw)
                else mcpLog("debug", "monitoring", "cpu${m}min answered empty")
            } catch (Exception e) { mcpLog("debug", "monitoring", "cpu${m}min unreadable: ${e.message}") }
            current.put("cpuLoad${m}min".toString(), load)
        }
        // Plain text: "Processors <n>", then "Load Average <x>", the 1-minute load.
        current.cpuLoad1min = "unavailable"
        current.cpuCount = "unavailable"
        try {
            String cpuText = hubInternalGet("/hub/cpuInfo") ?: ""
            def cpu = cpuText =~ /(?m)^Processors (\d+)/
            def load = cpuText =~ /(?m)^Load Average ([\d.]+)/
            if (cpu.find()) current.cpuCount = cpu.group(1).toLong()
            else mcpLog("warn", "monitoring", "cpuInfo answered without a Processors line: ${cpuText.take(80)}")
            if (load.find()) current.cpuLoad1min = _hubNumber(load.group(1))
            else mcpLog("warn", "monitoring", "cpuInfo answered without a Load Average line: ${cpuText.take(80)}")
        } catch (Exception e) { mcpLog("debug", "monitoring", "cpuInfo unreadable: ${e.message}") }

        try { current.uptimeSeconds = location.hub?.uptime } catch (Exception e) { current.uptimeSeconds = "unavailable" }
        if (current.uptimeSeconds && current.uptimeSeconds instanceof Number) {
            current.uptimeFormatted = _hubUptimeText(current.uptimeSeconds)
        }

        // CSV history management. The database column holds the hub's MB figure; the reader skips the
        // header line, so a file written under the old databaseSizeKB header reads the same.
        def csvFileName = "mcp-performance-history.csv"
        def csvHeader = "timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds"
        def history = []
        String historyError = null

        // Read existing CSV from File Manager
        try {
            def existingBytes = downloadHubFile(csvFileName)
            if (existingBytes) {
                def csvText = new String(existingBytes, "UTF-8")
                def csvLines = csvText.split("\n")
                // Not this tool's file: a write would destroy it.
                if (csvText.trim() && !csvLines[0].startsWith("timestamp,")) throw new IllegalStateException("it does not start with the trend history header")
                for (int i = 1; i < csvLines.size(); i++) {
                    if (csvLines[i]?.trim()) history << csvLines[i].trim()
                }
            }
        } catch (Exception e) {
            // No file yet is an empty history. Any other failure hides rows that a write would destroy.
            if (!_hubFileMissing(e)) {
                historyError = "The trend history ${csvFileName} could not be read: ${e.message ?: e.class.simpleName}".toString()
                mcpLogError("monitoring", "Failed to read performance CSV", e)
            }
        }
        String saveError = recordSnapshot && historyError ? "The snapshot was not saved, so the history file is unchanged. ${historyError}".toString() : null

        // Record current snapshot to CSV
        if (recordSnapshot && !historyError) {
            def csvRow = "${now()},${current.freeMemoryKB},${current.internalTempC},${current.databaseSizeMB},${current.uptimeSeconds}"
            // Trim to 500 rows (rolling window)
            List updated = history + csvRow
            if (updated.size() > 500) updated = updated.drop(updated.size() - 500)

            // Write back to File Manager
            def csvContent = csvHeader + "\n" + updated.join("\n") + "\n"
            try {
                uploadHubFile(csvFileName, csvContent.getBytes("UTF-8"))
                history = updated
            } catch (Exception e) {
                saveError = "The snapshot was not saved to ${csvFileName}: ${e.message ?: e.class.simpleName}".toString()
                mcpLogError("monitoring", "Failed to write performance CSV", e)
            }
        }

        // Parse recent trend points for response
        def trends = []
        int skippedRows = 0
        for (row in history) {
            def parts = row.split(",", -1)
            if (parts.size() < 5) skippedRows++
            else {
                try {
                    def point = [
                        timestamp: formatTimestamp(parts[0] as Long),
                        timestampEpoch: parts[0] as Long,
                        freeMemoryKB: _hubNumber(parts[1]),
                        internalTempC: _hubNumber(parts[2]),
                        databaseSizeMB: _hubNumber(parts[3]),
                        uptimeSeconds: _hubNumber(parts[4])
                    ]
                    // A reading that failed when the point was recorded was stored as text ("unavailable").
                    if (!(point.freeMemoryKB instanceof Number && point.internalTempC instanceof Number && point.databaseSizeMB instanceof Number && point.uptimeSeconds instanceof Number)) point.incomplete = true
                    trends << point
                } catch (Exception e) {
                    skippedRows++
                }
            }
        }
        trends = trends.drop(Math.max(0, trends.size() - (trendPoints as int)))

        mcpLog("info", "monitoring", "Hub performance snapshot recorded=${recordSnapshot && !saveError}, trendPoints=${trends.size()}")
        // Trend rows exist only where a call passed recordSnapshot=true; say so when they are missing
        // or more than a day old, so an empty or months-old trend is not read as the hub's history.
        String trendNote = null
        Long newest = trends ? trends[-1].timestampEpoch as Long : null
        if (historyError) trendNote = historyError
        else if (newest == null && skippedRows > 0) trendNote = "No readable trend points: ${skippedRows} row(s) of ${csvFileName} could not be read. For the hub's own memory history use hub_get_memory_history.".toString()
        else if (newest == null) trendNote = "No trend points: they are recorded only by calls with recordSnapshot=true. For the hub's own memory history use hub_get_memory_history."
        else if (now() - newest > 86400000L) trendNote = "The newest trend point is from ${formatTimestamp(newest)}: points are recorded only by calls with recordSnapshot=true. For the hub's own memory history use hub_get_memory_history.".toString()
        def result = [
            current: current,
            // The hub's OWN active health alerts (on current firmware its alert feed /hub/alertsJson, with
            // keys such as HUB_LARGE_DATABASE; /hub2/hubData's alert flags before that). null when
            // /hub2/hubData is unreadable.
            healthAlerts: _healthAlertsFromHub2(_getHub2HubData()),
            trends: trends,
            trendPointsAvailable: historyError ? null : history.size(),
            trendNote: trendNote,
            trendRowsSkipped: skippedRows ?: null,
            historyFile: csvFileName
        ]
        if (saveError) {
            result.putAll([success: false, error: saveError,
                note: "The current readings are valid; only the trend point is missing. Check ${csvFileName} and the free space with hub_list_files, then repeat with recordSnapshot=true.".toString()])
        }
        if (args.includeTableRowCounts == true) {
            // CSV with a header naming the columns (Name,Size,Rows; size in bytes), largest first. The columns
            // are found by header name; a reply without that header, or with no table at all, is unreadable.
            result.tableRowCounts = "unavailable"
            try {
                List lines = (hubInternalGet("/hub/advanced/getTableRowCounts") ?: "").readLines()
                String first = lines ? lines[0].toString() : ""
                List header = first.split(",").collect { it.trim().toLowerCase() }
                int nameAt = header.indexOf("name"), sizeAt = header.indexOf("size"), rowsAt = header.indexOf("rows")
                if (nameAt < 0 || sizeAt < 0 || rowsAt < 0) {
                    String shown = first.length() > 80 ? first.take(80) + "..." : first
                    result.tableRowCountsNote = "The hub's table list did not start with a Name, Size, Rows header; its first line was: '${shown}'".toString()
                    mcpLog("warn", "monitoring", "getTableRowCounts header not recognised: ${shown}")
                } else {
                    def tables = []
                    int empty = 0, skipped = 0
                    int width = [nameAt, sizeAt, rowsAt].max() + 1
                    for (line in lines.drop(1)) {
                        if (!line.trim()) continue
                        def parts = line.split(",", -1) as List
                        def size = parts.size() >= width ? _hubNumber(parts[sizeAt]) : null
                        def rows = parts.size() >= width ? _hubNumber(parts[rowsAt]) : null
                        if (!(size instanceof Number && rows instanceof Number)) skipped++
                        else if (rows == 0) empty++
                        else tables << [name: parts[nameAt].trim(), sizeBytes: size, rows: rows]
                    }
                    if (tables || empty) {
                        result.tableRowCounts = tables
                        result.tablesEmpty = empty
                        if (skipped) result.tableRowsSkipped = skipped
                    } else if (skipped) {
                        result.tableRowsSkipped = skipped
                        result.tableRowCountsNote = "None of the ${skipped} lines of the hub's table list could be read as a table with a size and a row count.".toString()
                        mcpLog("warn", "monitoring", "getTableRowCounts: none of ${skipped} table lines readable")
                    } else result.tableRowCountsNote = "The hub's table list names no tables."
                }
            } catch (Exception e) {
                result.tableRowCountsNote = "The hub's table list could not be read: ${e.message ?: e.class.simpleName}".toString()
                mcpLog("warn", "monitoring", "getTableRowCounts unreadable: ${e.message}")
            }
        }
        return result
    }.call(null)
}

def toolGetMemoryHistory(args) {

    if (args.limit != null && !_isWholeNumberIn(args.limit, 0L, Integer.MAX_VALUE)) {
        throw new IllegalArgumentException("limit must be a whole number of 0 or more (0 returns all; got '${args.limit.toString().take(40)}').")
    }
    def limit = args.limit != null ? args.limit : 100

    def rawText = hubInternalGet("/hub/advanced/freeOSMemoryHistory")
    if (!rawText) {
        return [entries: [], summary: [message: "No memory history data available"], activeAlerts: _activeHubAlerts(_hubAlertsJson())]
    }

    // CSV; the columns are found by the names in its header line.
    List lines = rawText.trim().readLines()
    List header = lines[0].split(",").collect { it.trim() }
    Map column = [timestamp: "Date/time", freeMemoryKB: "Free OS", cpuLoad5min: "5m CPU avg", totalJavaKB: "Total Java",
                  freeJavaKB: "Free Java", directJavaKB: "Direct Java"].collectEntries { k, v -> [(k): header.indexOf(v)] }
    if (column.timestamp < 0 || column.freeMemoryKB < 0) {
        mcpLog("warn", "monitoring", "freeOSMemoryHistory header not recognised: ${lines[0].take(80)}")
        return [success: false, error: "The hub's memory history did not start with a header naming Date/time and Free OS; its first line was: '${lines[0].take(80)}'".toString(),
                note: "The hub's format may have changed; report it with hub_report_issue. hub_get_metrics has the current free memory."]
    }
    def allEntries = []
    def memValues = []

    for (line in lines.drop(1)) {
        List parts = line.split(",", -1) as List
        Map entry = [:]
        column.each { k, at ->
            def value = at >= 0 && at < parts.size() ? parts[at].trim() : null
            if (value) entry.put(k, k == "timestamp" ? value : _hubNumber(value))
        }
        if (!(entry.freeMemoryKB instanceof Number)) continue
        allEntries << entry
        memValues << entry.freeMemoryKB
    }

    // Summary is computed from ALL entries regardless of limit
    def summary = [totalEntries: allEntries.size()]
    if (memValues) {
        summary.currentMemoryKB = memValues[-1]
        summary.minMemoryKB = memValues.min()
        summary.maxMemoryKB = memValues.max()
        summary.avgMemoryKB = (memValues.sum() / memValues.size()).toInteger()

        // Java heap and direct memory summary from latest entry
        def latest = allEntries[-1]
        if (latest.totalJavaKB != null) summary.totalJavaKB = latest.totalJavaKB
        if (latest.freeJavaKB != null) summary.freeJavaKB = latest.freeJavaKB
        if (latest.directJavaKB != null) {
            summary.directJavaKB = latest.directJavaKB
            // Track direct memory growth (potential NIO buffer leak indicator)
            def directValues = allEntries.findAll { it.directJavaKB != null }.collect { it.directJavaKB }
            if (directValues.size() >= 2) {
                summary.directJavaMinKB = directValues.min()
                summary.directJavaMaxKB = directValues.max()
            }
        }
    }

    // Apply limit — return most recent entries
    def entries = allEntries
    if (limit > 0 && allEntries.size() > limit) {
        entries = allEntries.takeRight(limit)
        summary.truncated = true
        summary.showing = "${entries.size()} of ${allEntries.size()} (most recent)"
    }

    // Cursor pages within the limit-trimmed candidate pool; limit=0 + cursor pages the full ring buffer.
    def cursor = args?.cursor
    def paged = _paginateList(entries, cursor, 100, "hub_get_memory_history")
    def result = [entries: paged.page, summary: summary, activeAlerts: _activeHubAlerts(_hubAlertsJson())]
    if (cursor != null) {
        result.total = entries.size()
        if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    }

    mcpLog("info", "server", "Memory history retrieved: ${paged.page.size()} entries (${allEntries.size()} total)")
    return result
}

// The hub answers {"message":"DONE"}. Free OS memory cannot show a collection (the Java heap keeps what it
// reserved), so no before/after reading is taken here.
def toolForceGarbageCollection(args) {
    String reply
    try {
        reply = hubInternalGet("/hub/forceGC")?.toString()?.trim()
    } catch (Exception e) {
        mcpLogError("monitoring", "/hub/forceGC failed", e)
        return [success: false, error: "The garbage collection request failed: ${e.message ?: e.class.simpleName}", note: "The hub may still have run it. Calling again is safe."]
    }
    def parsed = null
    try { parsed = new groovy.json.JsonSlurper().parseText(reply ?: "") } catch (Exception ignored) { }
    if (parsed instanceof Map && parsed.message != null) reply = parsed.message.toString()
    if (reply != "DONE") {
        mcpLog("warn", "monitoring", "hub_call_gc: the hub did not confirm the collection: ${reply ?: 'empty reply'}")
        return [success: false, reply: reply, error: "The hub did not confirm the garbage collection: ${reply ?: 'empty reply'}", note: "Calling again is safe."]
    }
    mcpLog("info", "monitoring", "hub_call_gc: ${reply}")
    return [success: true, reply: reply, timestamp: formatTimestamp(now()),
            note: "To see the effect, compare freeJavaKB in hub_get_memory_history before and after this time; the hub samples it every 5 minutes. Free operating-system memory (freeMemoryKB) does not show it."]
}

// GET /hub/reliability/checkins is the Troubleshooting Center's only read; its other endpoints
// (snooze, exclude, settings save, device test) change the hub and stay in the hub UI.
private Map _troubleshootingCenter(Number resolvedSinceHours = null) {
    try {
        def data = new groovy.json.JsonSlurper().parseText(hubInternalGet("/hub/reliability/checkins") ?: "")
        if (!(data instanceof Map) || !(data.findings instanceof List)) throw new IllegalStateException("unexpected shape")
        // null (bypass) sees every device; otherwise selected devices plus MCP-owned children.
        Set allowed = _mcpAuthorizedIds(getChildDevices() ?: [])
        Map out = [findingsWithheld: 0]
        ["generatedAt", "thresholdHours", "monitoredDeviceCount", "findings", "appFindings", "generalFindings",
         "settings", "backgroundScanIntervalHours", "lastBackgroundScanAt"].each { if (data.containsKey(it)) out.put(it, data.get(it)) }
        // Snoozes and history entries share one key per finding: a general finding's id, else
        // device:/app:<findingType>:<id>. The hub lists a snoozed finding like any other.
        Map snoozes = (data.settings instanceof Map && data.settings.snoozedUntil instanceof Map) ? data.settings.snoozedUntil : [:]
        List history = data.history instanceof List ? data.history.findAll { it instanceof Map } : []
        long nowMs = now()
        [findings: "device:", appFindings: "app:", generalFindings: null].each { key, prefix ->
            def list = out.get(key)
            if (!(list instanceof List)) return
            list.each { f ->
                if (!(f instanceof Map)) return
                String fKey = prefix == null ? f.id?.toString() : "${prefix}${f.findingType}:${prefix == 'device:' ? f.deviceId : f.appId}".toString()
                def until = snoozes.get(fKey)
                if (until instanceof Number && ((Number) until).longValue() > nowMs) f.put("snoozedUntil", until)
                // A reopened finding keeps its resolved entry beside the open one; the open one dates this occurrence.
                List seen = history.findAll { it.findingId?.toString() == fKey }
                def entry = seen.find { it.resolvedAt == null } ?: seen.max { _tcTimeMs(it.firstSeenAt) ?: 0L }
                if (entry?.firstSeenAt != null) f.put("firstSeenAt", entry.firstSeenAt)
            }
        }
        if (resolvedSinceHours != null) {
            long since = nowMs - (long) (resolvedSinceHours.doubleValue() * 3600000d)
            List recent = history.findAll { Long at = _tcTimeMs(it.resolvedAt); at != null && at >= since }
            out.recentlyResolved = recent.sort { -_tcTimeMs(it.resolvedAt) }.collect {
                [findingId: it.findingId, findingType: it.findingType, title: it.title, firstSeenAt: it.firstSeenAt, resolvedAt: it.resolvedAt]
            }
        }
        if (allowed == null) return out
        // Device-keyed general findings (low battery, weak signal, failed node) name a device too.
        Set hiddenIds = []
        int withheld = 0
        ["findings", "generalFindings"].each { key ->
            if (out[key] instanceof List) {
                out[key] = out[key].findAll { f ->
                    boolean keep = !(f instanceof Map) || f.deviceId == null || allowed.contains(f.deviceId.toString())
                    if (!keep) { withheld++; hiddenIds << f.id?.toString() }
                    keep
                }
            }
        }
        // Device-related keys start device: and end in the device id even when the middle part is not
        // the findingType (device:network:<id>). Other general keys (radio:..., hub:...) are not
        // per-device, so only the current finding's id can match them.
        Closure hiddenKey = { String k -> hiddenIds.contains(k) || (k.startsWith("device:") && !allowed.contains(k.tokenize(":").last())) }
        if (out.recentlyResolved instanceof List) {
            out.recentlyResolved = out.recentlyResolved.findAll { e ->
                boolean hide = hiddenKey(e.findingId?.toString() ?: "")
                if (hide) withheld++
                !hide
            }
        }
        if (out.settings instanceof Map) {
            Map settings = new LinkedHashMap(out.settings)
            ["excludedDeviceIds", "onDemandDeviceIds"].each { key ->
                if (settings[key] instanceof List) settings[key] = settings[key].findAll { allowed.contains(it?.toString()) }
            }
            if (settings.snoozedUntil instanceof Map) {
                settings.snoozedUntil = settings.snoozedUntil.findAll { k, v -> !hiddenKey(k.toString()) }
            }
            out.settings = settings
        }
        out.findingsWithheld = withheld
        return out
    } catch (Exception e) {
        // Response text is not logged: the hub's reply can carry device names and settings.
        mcpLog("warn", "monitoring", "hub_get_device_health Troubleshooting Center read failed (${e.class.simpleName})")
        return [error: "Troubleshooting Center read failed (${e.class.simpleName}).",
            note: "Retry the read. The rest of this result is unaffected. See hub_get_tool_guide(section='performance_devices')."]
    }
}

// Pages the findings lists and recentlyResolved as one sequence, so a page is bounded whichever list is long.
private Map _pageTroubleshooting(Map tc, String pageCursor) {
    if (pageCursor == null || tc.error) return tc
    List keys = ["findings", "appFindings", "generalFindings", "recentlyResolved"].findAll { tc.get(it) instanceof List }
    int total = keys.sum(0) { tc.get(it).size() } as int
    int start = pageCursor ? pageCursor.toInteger() : 0
    if (start > 0 && start >= total) {
        throw new IllegalArgumentException("troubleshootingCursor ${pageCursor} is out of range (size=${total}): the findings changed, or resolvedSinceHours differs from the first page. Start again with ''.")
    }
    int end = Math.min(start + 50, total)
    int before = 0
    keys.each { key ->
        List rows = tc.get(key)
        int from = Math.min(Math.max(start - before, 0), rows.size())
        int to = Math.min(Math.max(end - before, 0), rows.size())
        tc.put(key, rows.subList(from, to))
        before += rows.size()
    }
    tc.total = total
    if (end < total) tc.nextCursor = end.toString()
    return tc
}

// History times are epoch ms; anything else reads as no time.
private Long _tcTimeMs(v) {
    return v instanceof Number ? ((Number) v).longValue() : null
}

def toolDeviceHealthCheck(args) {
    def pingHosts = (args.pingHosts ?: []) as List
    // ?: treats explicit 0 as absent, so distinguish null from 0 here. Accept Number to keep
    // the friendly "between 1 and 5" message for non-numeric input instead of a cast exception.
    def pingCount
    if (args.pingCount == null) {
        pingCount = 3
    } else if (args.pingCount instanceof Number) {
        pingCount = ((Number) args.pingCount).intValue()
    } else {
        throw new IllegalArgumentException("pingCount must be an integer between 1 and 5 (got ${args.pingCount})")
    }

    if (pingHosts.size() > 5) {
        throw new IllegalArgumentException("pingHosts is limited to 5 entries per call (got ${pingHosts.size()})")
    }
    if (pingCount < 1 || pingCount > 5) {
        throw new IllegalArgumentException("pingCount must be between 1 and 5 (got ${pingCount})")
    }
    if (args.includeTroubleshooting != null && !(args.includeTroubleshooting instanceof Boolean)) {
        throw new IllegalArgumentException("includeTroubleshooting must be a boolean (got ${args.includeTroubleshooting})")
    }
    if (args.pingGateway != null && !(args.pingGateway instanceof Boolean)) {
        throw new IllegalArgumentException("pingGateway must be a boolean (got ${args.pingGateway})")
    }
    def resolvedHours = args.resolvedSinceHours
    if (resolvedHours != null) {
        if (args.includeTroubleshooting != true) throw new IllegalArgumentException("resolvedSinceHours needs includeTroubleshooting=true")
        if (!(resolvedHours instanceof Number) || resolvedHours <= 0 || resolvedHours > 168) {
            throw new IllegalArgumentException("resolvedSinceHours must be a number above 0 and at most 168 (got ${resolvedHours})")
        }
    }

    def tcCursor = args.troubleshootingCursor
    if (tcCursor != null) {
        if (args.includeTroubleshooting != true) throw new IllegalArgumentException("troubleshootingCursor needs includeTroubleshooting=true")
        if (!(tcCursor instanceof String) || !(tcCursor ==~ /\d{0,9}/)) {
            throw new IllegalArgumentException('troubleshootingCursor must be "" for the first page or a prior troubleshootingCenter.nextCursor')
        }
    }

    // Validated before any read: the Troubleshooting Center read and the pings run first below.
    String tracerouteHost = null
    if (args?.tracerouteHost != null) {
        tracerouteHost = args.tracerouteHost.toString().trim()
        // Same dotted-quad IPv4 validation runPingChecks uses; hostnames are rejected
        // (the hub's traceroute endpoint takes a literal IPv4 in the path).
        if (!(tracerouteHost ==~ /^(?:(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|[01]?\d\d?)$/)) {
            throw new IllegalArgumentException("traceroute must be a dotted-quad IPv4 literal (hostnames not supported, pass an IP), got '${tracerouteHost}'")
        }
    }

    if (!pingHosts && args.pingGateway != true && tracerouteHost == null && args.speedtest != true &&
            args.identifyHub != true && args.includeTroubleshooting != true) {
        throw new IllegalArgumentException("No check was requested. For devices with no recent activity use hub_list_devices(staleHours=24); " +
            "for the hub's own device findings pass includeTroubleshooting: true; for network checks pass pingHosts, pingGateway, tracerouteHost or speedtest.")
    }

    // Read before the probes: an out-of-range cursor is refused before the LED blinks.
    Map troubleshooting = args.includeTroubleshooting ?
        _pageTroubleshooting(_troubleshootingCenter((Number) resolvedHours), (String) tcCursor) : null

    def pingResults = pingHosts ? runPingChecks(pingHosts, pingCount) : null

    // Optional WAN/route network diagnostics, each read-only (GET, no hub mutation).
    Map tracerouteResult = null
    if (tracerouteHost != null) {
        String endpoint = "/hub/networkTest/traceroute/${tracerouteHost}".toString()
        tracerouteResult = [host: tracerouteHost] +
            _healthTextProbe(endpoint, "traceroute", "traceroute") { hubInternalGet(endpoint, [:], 30) }
    }

    // The hub's Network Test page pings its default gateway through this endpoint (plain text).
    Map pingGatewayResult = args?.pingGateway == true ?
        _healthTextProbe("/hub/networkTest/ping/gateway", "gateway ping", "gateway ping log") { hubInternalGet("/hub/networkTest/ping/gateway", [:], 30) } : null

    // Synchronous WAN download test (~10 MB from a fixed Hubitat S3 URL). Slow links are
    // exactly what's being diagnosed, so allow 90s -- 10 MB under ~1 Mbps exceeds the 30s default.
    Map speedtestResult = args?.speedtest == true ?
        _healthTextProbe("/hub/networkTest/speedtest", "speedtest", "speedtest log") { hubInternalGet("/hub/networkTest/speedtest", [:], 90) } : null

    Map identifyHubFields = null
    if (args?.identifyHub == true) {
        try {
            hubInternalGet("/hub/advanced/blinkLED")
            identifyHubFields = [identifyHubTriggered: true]
        } catch (Exception e) {
            def msg = e.message ?: e.toString()
            identifyHubFields = [identifyHubTriggered: false, identifyHubError: msg]
            mcpLog("warn", "monitoring", "hub_get_device_health identifyHub blinkLED request failed [${e.class.simpleName}]: ${msg}")
        }
    }

    def result = [checkedAt: formatTimestamp(now())]
    if (pingResults != null) result.pingResults = pingResults
    if (pingGatewayResult != null) result.pingGateway = pingGatewayResult
    if (tracerouteResult != null) result.traceroute = tracerouteResult
    if (speedtestResult != null) result.speedtest = speedtestResult
    if (identifyHubFields != null) result.putAll(identifyHubFields)
    if (troubleshooting != null) result.troubleshootingCenter = troubleshooting

    // A reachable host that does not answer is a result; only a probe that could not run failed.
    Map failed = [pingHosts: pingResults != null && pingResults.every { it.error != null },
                  pingGateway: pingGatewayResult?.error != null,
                  tracerouteHost: tracerouteResult?.error != null,
                  speedtest: speedtestResult?.error != null,
                  identifyHub: identifyHubFields?.identifyHubTriggered == false,
                  includeTroubleshooting: troubleshooting?.error != null]
    int requested = [pingResults, pingGatewayResult, tracerouteResult, speedtestResult, identifyHubFields, troubleshooting].count { it != null }
    List failedChecks = failed.findAll { it.value }.collect { it.key }
    if (failedChecks.size() == requested) {
        return [success: false, error: "Every requested check failed: ${failedChecks.join(', ')}.".toString(),
                note: "Each section below carries the hub's error. Check that the hub is reachable, then retry the checks that failed."] + result
    }
    return result
}

// One plain-text Network Test read: output on success, error when the request fails or the body is blank.
private Map _healthTextProbe(String endpoint, String label, String emptyName, Closure fetch) {
    Map out = [endpoint: endpoint]
    try {
        def txt = fetch()
        if (txt?.toString()?.trim()) out.output = txt.toString().take(8000)
        else out.error = "the hub returned an empty ${emptyName}".toString()
    } catch (Exception e) {
        String msg = e.message ?: e.toString()
        out.error = "${label} failed: ${msg}".toString()
        mcpLog("warn", "monitoring", "hub_get_device_health ${label} ${endpoint} failed: ${msg}")
    }
    return out
}

def runPingChecks(List rawHosts, Integer count) {
    def results = []
    rawHosts.each { rawHost ->
        if (rawHost == null || !(rawHost instanceof CharSequence)) {
            results << [ipAddress: rawHost, reachable: false, error: "missing or non-string host"]
            return
        }
        def host = rawHost.toString().trim()
        // Range-validated IPv4 dotted-quad. Hostnames are not supported by NetworkUtils.ping.
        if (!(host ==~ /^(?:(?:25[0-5]|2[0-4]\d|[01]?\d\d?)\.){3}(?:25[0-5]|2[0-4]\d|[01]?\d\d?)$/)) {
            results << [ipAddress: host, reachable: false, error: "not a dotted-quad IPv4 literal (hostnames not supported, pass an IP)"]
            return
        }
        try {
            def pd = hubitat.helper.NetworkUtils.ping(host, count)
            // Explicit null guards (not ?:) so a real platform-reported 0 is preserved.
            def transmitted = (pd?.packetsTransmitted == null ? count : pd.packetsTransmitted) as Integer
            def received = (pd?.packetsReceived == null ? 0 : pd.packetsReceived) as Integer
            results << [
                ipAddress: host,
                reachable: transmitted > 0 && received > 0,
                packetsTransmitted: transmitted,
                packetsReceived: received,
                packetLoss: pd?.packetLoss,
                rttAvg: pd?.rttAvg,
                rttMin: pd?.rttMin,
                rttMax: pd?.rttMax
            ]
        } catch (Exception e) {
            def errorType
            if (e instanceof java.net.UnknownHostException) errorType = "unknown_host"
            else if (e instanceof java.net.SocketException) errorType = "socket"
            else if (e instanceof SecurityException) errorType = "security"
            else errorType = "other"
            mcpLog("warn", "monitoring", "ping failed for ${host} (count=${count}, type=${errorType}): ${e.message}")
            results << [ipAddress: host, reachable: false, errorType: errorType, error: e.message ?: e.toString()]
        }
    }
    return results
}

// hub_set_zwave: enable/disable the Z-Wave radio, or switch the stack. Disable is confirm-gated (radio off strands
// every Z-Wave device). The region and the long-range channel are changed on the hub's Z-Wave page.
def toolSetZwave(args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        def hasEnabled = args.containsKey("enabled")
        def hasStack = args.zwaveJs != null
        def enabled = args.enabled
        // Each branch returns, so a second group would be dropped unread. A non-boolean is refused: coerced
        // below, a string "true" would read as false and take the disable path. One throw keeps the constant pool small.
        String refusal = !hasEnabled && !hasStack ? "Specify enabled (true/false) or zwaveJs (true/false)." :
            hasStack && hasEnabled ? "zwaveJs switches the Z-Wave stack and reboots the hub; send it on its own call, without enabled." :
            hasEnabled && !(enabled instanceof Boolean) ? "enabled must be a boolean (true or false), got: ${_radioEcho(enabled)}" :
            hasStack && !(args.zwaveJs instanceof Boolean) ? "zwaveJs must be true (switch to Z-Wave JS) or false (switch back to the legacy stack)." : null
        if (refusal) throw new IllegalArgumentException(refusal)

        if (hasStack) {
            requireDestructiveConfirm(_confirmFlag(args.confirm))
            boolean toJs = (args.zwaveJs == true)
            // The running stack decides: the same stack is a no-op (so a repeat never reboots twice),
            // and an unreadable one is refused rather than guessed.
            def details = _radioGetSafe("/hub/zwaveDetails/json")
            if (!(details instanceof Map) || details.error || !(details.zwaveJS instanceof Boolean)) {
                return [success: false, radio: "zwave", error: "Could not read which Z-Wave stack the hub runs${(details instanceof Map && details.error) ? ': ' + details.error : '.'}",
                        note: "Nothing was sent. Check hub_get_radio_details(radio='zwave') and retry."]
            }
            if (details.zwaveJS == toJs) {
                return [success: true, radio: "zwave", zwaveJs: toJs, changed: false, message: "The hub already runs ${toJs ? 'Z-Wave JS' : 'the legacy Z-Wave stack'}; nothing was sent."]
            }
            try {
                def resp = _radioGet(toJs ? "/hub/zwave2/enable" : "/hub/zwave2/disable")
                if (_radioRefused(resp, true)) {
                    // The same call makes the hub download Z-Wave JS, so its own state after the attempt is returned.
                    Map out = [success: false, radio: "zwave", error: "The hub refused the Z-Wave stack switch: ${_radioReason(resp)}"]
                    def after = _radioGetSafe("/hub/zwaveDetails/json")
                    if (after instanceof Map && !after.error) {
                        ["zwaveJSInstallationValid", "stackSelectionInProgress", "updateInProgress"].each { if (after.containsKey(it)) out.put(it, after.get(it)) }
                    }
                    def st = _radioGetSafe("/hub/zwave2/updateStatus")
                    if (st instanceof Map && st.interviewStatus instanceof Map) out.interviewStatus = st.interviewStatus.findAll { k, v -> k != "nodes" }
                    out.note = "Read hub_get_radio_details(radio='zwave', includeStatus=true) before repeating it."
                    return out
                }
                mcpLog("warn", "hub-admin", "Z-Wave stack switch to ${toJs ? 'Z-Wave JS' : 'legacy'} requested via MCP; hub reboots")
                return [success: true, radio: "zwave", zwaveJs: toJs, changed: true, rebooting: true,
                        message: "Switching the Z-Wave stack to ${toJs ? 'Z-Wave JS' : 'the legacy stack'}. The hub reboots now.",
                        note: "After the reboot, check hub_get_radio_details(radio='zwave', includeStatus=true): status.zwaveJs.zwaveJSReady and interviewStatus show when the devices are re-interviewed.",
                        response: resp]
            } catch (Exception e) {
                mcpLogError("hub-admin", "Z-Wave stack switch request failed", e)
                if (_httpStatusOf(e) != null) {
                    return [success: false, radio: "zwave", error: "The hub refused the Z-Wave stack switch: ${_radioFault(e)}", note: "Nothing changed."]
                }
                return [success: false, radio: "zwave", outcome: "unknown", error: "The Z-Wave stack switch request got no answer: ${e.message}",
                        note: "The hub may already be rebooting into the new stack. Wait a few minutes, then read status.zwaveJs with hub_get_radio_details(radio='zwave', includeStatus=true); a repeated call does nothing once the stack has switched."]
            }
        }

        enabled = (enabled == true)
        if (!enabled) requireDestructiveConfirm(_confirmFlag(args.confirm))
        try {
            def resp = _radioGet("/hub/zwave/enable/${enabled}")
            mcpLog("info", "hub-admin", "Z-Wave radio ${enabled ? 'enabled' : 'disabled'} via MCP")
            return _radioChecked([success: true, radio: "zwave", action: enabled ? "enable" : "disable", enabled: enabled,
                    message: "Z-Wave radio ${enabled ? 'enabled' : 'disabled'}.",
                    response: resp], "zwave")
        } catch (Exception e) {
            if (!_radioTimedOut(e)) {
                mcpLogError("hub-admin", "Z-Wave enable/disable failed", e)
                return [success: false, radio: "zwave", error: "Z-Wave enable/disable failed: ${_radioFault(e)}",
                        note: "Read hub_get_radio_details(radio='zwave') before repeating it."]
            }
            // Turning the radio on (Z-Wave JS especially) can outlast the read timeout; the radio's own state says whether it landed.
            mcpLog("warn", "hub-admin", "Z-Wave ${enabled ? 'enable' : 'disable'} got no answer in time (${e.message}); reading the radio back")
            def after = _radioGetSafe("/hub/zwaveDetails/json")
            if (after instanceof Map && after.enabled == enabled) {
                return [success: true, radio: "zwave", enabled: enabled, message: "Z-Wave radio ${enabled ? 'enabled' : 'disabled'}.",
                        note: !enabled ? "The hub answered late; the radio reads disabled." : after.zwaveJS == true ?
                            "The hub answered late and the radio may still be starting; zwaveJSReady in hub_get_radio_details(radio='zwave') turns true when it is ready." :
                            "The hub answered late and the radio may still be starting: read hub_get_radio_details(radio='zwave') before using Z-Wave devices."]
            }
            return [success: false, radio: "zwave", outcome: "unknown",
                    error: "The Z-Wave ${enabled ? 'enable' : 'disable'} got no answer in time, and the radio does not read ${enabled ? 'enabled' : 'disabled'} yet.",
                    note: "The outcome is unknown: the radio may still be changing. Read hub_get_radio_details(radio='zwave') before repeating it."]
        }
    }.call(null)
}

// The hub_get_tool_guide(section='hub_admin_write_radios') body. Its own section, not part of
// hub_admin_write: one string constant is capped at 65,535 bytes.
private String _radioGuideSection() {
    return '''## Radio Write Tools (Z-Wave, Zigbee, Matter, Thread)

Configuration and lifecycle tools for the hub's radios. Radio reset, firmware flashes and the Z-Wave network restore are hub_call_destructive_ops actions: see hub_get_tool_guide(section='hub_admin_write_destructive').

### hub_call_zwave (Z-Wave lifecycle action grouping + routing)

- Action groups: repair_start/repair_cancel + repair_node (network rebuild); inclusion_start/inclusion_stop + grant_keys/grant_code (S2 pairing); exclusion_start/exclusion_stop; node_refresh/node_rediscover/node_reinitialize + refresh_stats (per-node maintenance); node_replace + node_replace_stop; node_remove (failed-node removal); antenna_test_start/antenna_test_continue; smartstart_add/smartstart_edit/smartstart_delete; radio_reboot.
- `nodeId` is the decimal Z-Wave node number (`nodeId` in hub_get_radio_details(radio='zwave') zwaveData.nodes); anything else, or a node the hub does not list, is refused before anything is sent. The tool reads the Z-Wave details first for every action that takes a node, and for `refresh_stats` and `failed_node_check`, and refuses when they cannot be read.
- `node_rediscover`, `node_reinitialize` and `refresh_stats` change nothing on Z-Wave JS, so they are refused there before anything is sent; `node_refresh` and `reinterview` re-read a node on Z-Wave JS.
- A reply in which the hub refuses (`success:false` or an `error`) returns `success:false` with the hub's reason. A text or empty reply means the hub took the request, not that it finished: confirm in hub_get_radio_details(includeStatus=true).
- `failed_node_check` (legacy stack only; refused on Z-Wave JS, where each node's `nodeState` in hub_get_radio_details(radio='zwave', nodeId=N) shows its state): asks the radio which nodes have failed. The hub accepts it with a redirect to its Z-Wave page; a redirect anywhere else (a login page) or an error status is `success:false`. Read the list in hub_get_radio_details(radio='zwave', includeStatus=true) under `status.failedNodes`.
- `node_ping` (nodeId; legacy stack only, refused on Z-Wave JS, where `node_refresh` contacts the node): the ping button of the hub's legacy Z-Wave page. Success means the hub accepted the ping, not that the node answered; read the node again in hub_get_radio_details(radio='zwave').
- `node_remove` succeeds only when the node has left `zwaveData.nodes`. The hub keeps a node that answers its ping (`success:false`): use `exclusion_start` for a live device.
- `exclusion_start` starts exclusion as the hub's pairing page does and reads its `excluding` answer: while an inclusion is still running the hub starts nothing and the call is `success:false` (stop it with `inclusion_stop` first). Follow it in hub_get_radio_details(includeStatus=true) `status.zwaveExclude`.
- Pairing is usually done by a person in the hub's UI: use these actions only when the user asks. The SmartStart actions are not officially supported: SmartStart is meant to be set up by a person on the hub's SmartStart page, so use them only when the user asks for them by name.
- `smartstart_add` adds a SmartStart entry from the device's QR code text (`smartStart.qrCode`, with optional nodeName and nodeLocation) or from its DSK (`nodeDsk`, with optional `smartStart` nodeName, nodeLocation, grantKeys and bootMode), as the hub's SmartStart page does. `smartstart_edit` (nodeDsk = an entry's `dsk` from hub_get_radio_details(includeSmartStart=true)) changes an entry: fields left out keep the entry's own values, and a DSK the list lacks is refused before anything is sent. grantKeys is the page's bitmask (1 S2 Unauthenticated, 2 S2 Authenticated, 4 S2 Access Control, 128 S0) and bootMode 1 SmartStart or 2 Long Range; a QR code carries them itself. An add by DSK without them sends grantKeys 0 (no S2 keys granted) and bootMode 1 (SmartStart), and a DSK already on the list is refused before anything is sent: change that entry with `smartstart_edit`. `smartstart_delete` (nodeDsk) removes an entry; a DSK the list lacks is refused before anything is sent. DSKs match by their digits, as on the hub's page. Every SmartStart action reads the list before and after: it succeeds only on the hub's status `success` and when the list shows the change (an add's DSK, or any new entry for a QR code with no readable DSK; an edit's values; a deleted DSK gone), and the result carries the entry as listed. A QR code's DSK is read as the page does; one already listed is refused before anything is sent.
- `radio_reboot` restarts the Z-Wave radio, as the Reboot radio button of the hub's Z-Wave page does. It is refused before anything is sent unless hub_get_radio_details(radio='zwave') shows `supportsRadioReboot: true`. Only the hub's `success: true` counts; its refusal (for example "Radio reboot is unsupported.") returns `success:false` with the hub's text. Z-Wave devices do not answer while the radio restarts. When `radio_reboot`, `exclusion_start`, `node_remove` or a SmartStart action gets no answer in time the result is `outcome: unknown`: read hub_get_radio_details(radio='zwave') before repeating it.
- S2 pairing payloads: during an S2 inclusion, `status.zwaveJoinDiscovery.userRequest` in hub_get_radio_details(includeStatus=true) lists the keys the device asks for. grant_keys takes those key names, each true to grant it; the tool adds `accept: true`, without which the hub grants nothing (pass `accept: false` to decline). grant_code (DSK confirmation) takes e.g. {accept:true, securityCode:'12345'}. Both succeed only on the hub's status `success`; any other answer is `success:false` with the hub's reply.
- Poll repair/operation progress with hub_get_radio_details(includeStatus=true): `status.zwaveRepair` lists the nodes pending and skipped. (repair_start disruption and off-peak guidance: see hub_call_zwave in hub_get_tool_guide(section='hub_admin_write_destructive').)
- Related radio tools: enable/disable and the Z-Wave JS stack switch via hub_set_zwave; radio reset (unpairs every device), Z-Wave firmware flashes and the Z-Wave network restore via hub_call_destructive_ops.
- **Z-Wave JS actions** (the hub must run the Z-Wave JS stack; `zwaveJS` in hub_get_radio_details(radio='zwave'). On the legacy stack the hub refuses them and the backup actions itself, and its reason is returned; `reinterview` is refused before anything is sent, because the hub accepts it on either stack):
  - `reinterview` (nodeId): re-runs the node interview; watch `interviewComplete` / `interviewStage` on the node.
  - `link_test_start` (nodeId, linkTest={rounds default 10, intervalMs default 1000}) / `link_test_stop` (nodeId): the link reliability test. `link_test_start` needs confirm=true and a hub backup less than 24 hours old. It switches the device on and off and may leave it in a different state. Read results with hub_get_radio_details(radio='zwave', nodeId=N) under `linkReliability`.
  - `cc_command` (nodeId, cc={commandClass, methodName, endpoint default 0, args}, confirm=true): sends one command-class method, as the node page's command list does. The node's command classes and methods come from hub_get_radio_details(radio='zwave', nodeId=N) `nodeDetails`. It talks to the device directly, outside the device allowlist, so it needs confirm and a recent backup.
- **Z-Wave network backup** (`status.zwaveLocalBackup` in hub_get_radio_details(includeStatus=true) shows `available` and `entitled`; when the hub refuses, its reason is returned):
  1. `local_backup_create` returns a `jobId`; poll hub_get_radio_details(backupJobId=<jobId>) until `stage` is DONE.
  2. `local_backup_download` (jobId = the jobId, confirm=true) saves the archive to File Manager as `zwave-backup-<jobId>.tar.gz`.
  3. To bring a network in: `local_backup_import` (backupUrl, confirm=true, 8 MB max; a Hubitat backup, Z-Wave JS UI backup, archive or raw NVM file) returns an `importId`; poll its job until READY and read its `report`. Supply missing keys with `local_backup_keys` (importId = the importId, securityKeys {S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl, longRange: {S2_Authenticated, S2_AccessControl}}, each a 32-hex-digit network key, a 0x prefix stripped; other names or values are refused). Then, with the user's approval, restore with hub_call_destructive_ops(target='zwave', action='local_backup_restore', importId=..., confirm=true).

### hub_set_zigbee (configure the Zigbee radio: enable/disable, channel/power, radio settings, per-device ping)

- Idempotent config, one operation per call; read current values first with hub_get_radio_details(radio='zigbee'). Disabling the radio strands every Zigbee device and is confirm-gated (confirm=true + backup <24h).
- `channel` and `powerLevel` are whole numbers from the hub's own lists, `channels` and `powerLevels` in hub_get_radio_details(radio='zigbee') zigbeeData; when those lists cannot be read the call is refused and nothing is sent; when they are not empty, another value is refused before anything is sent (an empty list sends the values unchecked).
- **Channel changes** can drop devices that do not follow the new channel (they may need re-pairing); a channel/power update returns a `warning` describing the disruption.
- **pingDevice** `{deviceId, enabled}` toggles keep-alive ping for one authorized device (deviceId is the numeric Hubitat device ID); with the allowlist bypass on, an unselected device is accepted too.
- **Radio settings** (rebuildOnReboot / pingInactive) MERGE over current values -- an unspecified flag is preserved, so pass only the flag you intend to change.
- **Sibling tools:** for reboot / rebuild-network use hub_call_zigbee, for a channel scan hub_get_radio_details(includeChannelScan=true); for radio reset or firmware flash use hub_call_destructive_ops.

### hub_call_matter (Matter radio: enable/disable, pair, cancel_pair, open pairing window; Thread radio: the thread_ actions)

- `action=pair` (the 11- or 21-digit Matter setup code, or the MT: QR payload) sends the hub's pairing request, which carries Wi-Fi credentials for Wi-Fi Matter devices. Without `wifiSsid` the hub's selected network is sent, as the web UI does; when that is the network the hub stores a password for, the hub's own password placeholder keeps the stored password. A network without a stored password needs `wifiPassword` (`""` for an open network), and the call is refused when the hub's network cannot be read. Thread devices ignore the credentials. Read the stored network with hub_get_radio_details(radio='matter') `wifiCredentials` (the password is never returned).
- A started pairing returns its `nodeId`; poll it with hub_get_radio_details(radio='matter', nodeId=<nodeId>) and stop it with `action=cancel_pair` (nodeId). A nodeId of 0 or an `error` means the pairing did not start.
- `matterData.available` in hub_get_radio_details(radio='matter') says whether the hub offers Matter. A failed action returns the hub's own answer.
- `enable` / `disable` return the hub's `rebootRequired` and `enabled` when the details can be read back after the change; reboot only when `rebootRequired` is true. When the setting the hub's Matter page shows (`enabledByPreference`) still differs from the request and no reboot is pending, the result is `success:false`. When the details cannot be read back, the result keeps a note to check hub_get_radio_details(radio='matter').
- `action=open_pairing_window` opens a share window for a commissioned nodeId; the response carries the setup code to add that device to another fabric. A reply in which the hub refuses (`success:false` or an `error`), here or for enable/disable, returns `success:false`. `action=disable` needs confirm=true and a hub backup less than 24 hours old.
- `action=reinstall` and `action=unpair` each need confirm=true AND a hub backup less than 24 hours old (hub_create_backup makes one).
- `action=reinstall` reinstalls the hub's Matter software. The hub then reports `installInProgress: true` for about 10 to 20 seconds; poll hub_get_radio_details(radio='matter') until it is false. A hub that cannot start the installation returns `success:false`; `installInProgress` shows whether one is already running.
- `action=unpair` (deviceId = the Hubitat device id, not the Matter node id) removes one Matter device from the Matter fabric: the tool finds the device in `matterData.devices` and sends its `nodeId` to the hub. An id that is not in `matterData.devices`, or any id while Matter is disabled or when the Matter device list cannot be read, is refused before anything is sent. The hub answers with an empty body, so the tool reads the Matter device list back: it succeeds only when the node is no longer listed, and returns success:false when the node is still there. The Hubitat device stays behind; hub_delete_device removes it.
- To RESET the Matter fabric (wipes commissioning, unpairs every Matter device) use hub_call_destructive_ops(target='matter', action='reset').

**Thread actions** (prefixed `thread_`; channel, network create/join/leave, log snapshot, border router discovery):

- Read the Thread state first with hub_get_radio_details(radio='thread'). A hub without a Thread radio reads `threadRcpDetected: false`. Each thread_ action takes only its own arguments (channel, ipAddress, confirm); any other argument is refused before anything is sent.
- The hub checks each request itself and refuses with its own reason, returned as `success:false` with the hub's text and reply under `response`: for example "Thread is disabled" (enable Thread first) or "Thread channel must be between 11 and 26". A reply that is not JSON (none, plain text, a page) is also `success:false`.
- A success means the hub accepted the request, not that it is done: confirm the result in hub_get_radio_details(radio='thread'). A call that fails with no answer has an unknown outcome; read the Thread state before repeating it.
- `thread_enable` / `thread_disable` (thread_disable needs confirm=true plus a hub backup <24h): the tool reads the Thread state back and returns `enabled` and `status`. If the hub accepted the request but the state did not change, the result is `success:false`. If the hub accepted it but the state could not be read back, the result is `success:true` with a note and without `enabled` or `status`: read hub_get_radio_details(radio='thread') before relying on it.
- `thread_set_channel` (channel 11 to 26): the network moves after a delay. `threadChannelChangeDelayMs` is returned only when the hub reports it; follow `threadChannelChangeInProgress` and `threadChannelChangeRemainingMs` in the Thread details.
- `thread_network_create` (optional channel) forms a new network with this hub as border router. It is refused before anything is sent unless the hub's page would offer Create: a Thread radio (`threadRcpDetected` not false), Thread enabled, no network yet (`borderRouterDatasetConfigured` false) and the border router running (`otbrRunning` true). `thread_network_join` (ipAddress) imports the network of another border router: get its `ipAddress` from `thread_discover_border_routers`. Both return `otbrAttached`; while it is false the border router is still attaching, so poll hub_get_radio_details(radio='thread').
- `thread_network_detach` (confirm=true plus a backup <24h) makes the hub leave its Thread network; Thread devices on it can no longer reach this hub. It is refused before anything is sent without a network (`borderRouterDatasetConfigured` false) and while the hub sets `threadNetworkResetWarningRequired`: there the hub's page offers only a reset, hub_call_destructive_ops(target='thread', action='reset').
- `thread_discover_border_routers` starts a discovery and returns the hub's answer with the hub's own keys (seen: `borderRouters`, `discovery`). Results arrive over time: call it again or read hub_get_radio_details(radio='thread'). `thread_stop_discovery` ends a running discovery and returns the hub's answer (`running`).
- `thread_log_snapshot` asks the hub to save a Thread log snapshot.
- hub_call_destructive_ops(target='thread', action='reset') replaces the hub's Thread network with a new one: existing Thread devices must be factory reset and added again. It is refused before anything is sent unless `otbrRunning` and `borderRouterDatasetConfigured` are true. Its success, too, means the hub accepted the reset: confirm it in hub_get_radio_details(radio='thread').

### hub_set_zwave (configure the Z-Wave radio: enable/disable, Z-Wave JS stack)

- Read the current values first with hub_get_radio_details(radio='zwave'). The region and the Z-Wave Long Range channel are set on the hub's Z-Wave page, not with this tool (the hub warns that a Long Range channel change stops every Long Range device). Both stay readable in hub_get_radio_details(radio='zwave').
- Disabling the radio strands every Z-Wave device, so it is confirm-gated (confirm=true plus a hub backup <24h).
- `zwaveJs=true` switches the hub to the Z-Wave JS stack, downloading it first when the hub lacks it, and `zwaveJs=false` back to the legacy stack. The hub REBOOTS immediately, so it is confirm-gated and must be sent alone. It reads the running stack first: a hub already on the requested stack is left alone (`changed: false`), and an unreadable stack is refused, so a repeated call never reboots twice. When the hub refuses the switch, the result carries its message and, when the hub reports them, `zwaveJSInstallationValid`, `stackSelectionInProgress`, `updateInProgress` and `interviewStatus`. After the reboot, `status.zwaveJs` (includeStatus=true) shows when the stack is ready and how many nodes still await their interview.
- Scope routing: for repair / inclusion (join + S2 grants) / exclusion / per-node maintenance use hub_call_zwave; for radio reset or firmware flash use hub_call_destructive_ops.

### hub_call_zigbee (non-idempotent Zigbee radio ops)
- Actions: radio_reboot (restart the Zigbee chip), rebuild_network (rebuild the mesh), clear_trust_center_keys (clear the Zigbee radio's trust center keys), pairing_start / pairing_status / pairing_stop (add devices). radio_reboot and rebuild_network have no confirm gate, but the Write master applies.
- Each action except pairing_status and pairing_stop reads the Zigbee details first and is refused before anything is sent while Zigbee is disabled. radio_reboot needs `showReboot` and rebuild_network `showRebuild` to be true there, as the hub's Zigbee page offers them only then. radio_reboot and rebuild_network succeed only on the hub's answer `done`; any other reply is `success:false` with the hub's text, and no answer in time is `outcome: unknown` (read the details before repeating it).
- clear_trust_center_keys changes the radio's security state, so it needs confirm=true and a hub backup <24h. The hub answers the plain text `done`, returned as-is under `response`; any other reply is `success:false`. Afterwards check that Zigbee devices still report: `zigbeeData.devices` in hub_get_radio_details(radio='zigbee').
- Pairing is usually done by a person in the hub's UI: use the pairing actions only when the user asks. `pairing_start` opens Zigbee pairing as the hub's Add Device page does, in `pairingMode` REGULAR (default), STRICT_Z3, KEYS_IN_CLEAR or IRIS_V1; STRICT_Z3 and KEYS_IN_CLEAR need confirm=true, as the page asks first (KEYS_IN_CLEAR sends the network key unencrypted). Its first answer can take up to 30 seconds while the hub prepares the network; it runs in the background, so a slow answer returns a requestState to continue with. It then reads the hub's join state and succeeds only when `joining` is true; otherwise it is `success:false` and nothing is joining (the hub takes a mode it does not have without starting pairing). Pairing stays open until the hub ends it or pairing_stop; pairing_status shows `joining` and `elapsed`, and pairing_start again reopens it. A pairing_start that gets no answer in time returns `outcome: unknown`: pairing may be open, so end it with pairing_stop; a pairing_status that gets none is a plain `success:false`. `pairing_status` only reads the hub's join state (`joining`, `deviceMap` for the devices added, `initMap` for the ones still being set up, `reconfiguredDevices`, `elapsed`); it takes no pairingMode or confirm and sends nothing to the radio. `pairing_stop` ends pairing; the hub's stop also ends a Z-Wave inclusion, and only its status `success` counts.
- rebuild_network takes time; Zigbee devices may be briefly unresponsive during the rebuild.
- For a channel energy scan use hub_get_radio_details(includeChannelScan=true).
- For enable/disable, channel, or power use hub_set_zigbee (idempotent config); for radio reset or firmware flash use hub_call_destructive_ops.
'''
}

// hub_set_zigbee: enable/disable the Zigbee radio, set channel + power, set radio
// settings (rebuild-on-reboot / inactive-device ping), or toggle keep-alive ping
// for one device. Idempotent. Disable is confirm-gated.
def toolSetZigbee(args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        def hasEnabled = args.containsKey("enabled")
        def hasChannel = (args.channel != null || args.powerLevel != null)
        def hasSettings = (args.rebuildOnReboot != null || args.pingInactive != null)
        def hasPingDevice = (args.pingDevice != null)
        if (!hasEnabled && !hasChannel && !hasSettings && !hasPingDevice) {
            throw new IllegalArgumentException("Specify enabled, channel + powerLevel, rebuildOnReboot/pingInactive, or pingDevice.")
        }
        // Each branch returns, so a second group would be dropped unread.
        if ([hasEnabled, hasChannel, hasSettings, hasPingDevice].count(true) > 1) {
            throw new IllegalArgumentException("One operation per call; got ${args.keySet().intersect(["enabled", "channel", "powerLevel", "rebuildOnReboot", "pingInactive", "pingDevice"])}.")
        }
        // A string "true" would otherwise read as false: it would take the disable path or clear a setting.
        for (String name in ["enabled", "rebuildOnReboot", "pingInactive"]) {
            def value = args[name]
            if ((value != null || (name == "enabled" && hasEnabled)) && !(value instanceof Boolean)) {
                throw new IllegalArgumentException("${name} must be a boolean (true or false), got: ${_radioEcho(value)}")
            }
        }

        if (hasEnabled) {
            boolean enabled = (args.enabled == true)
            if (!enabled) requireDestructiveConfirm(_confirmFlag(args.confirm))
            try {
                def resp = _radioGet("/hub/zigbee/enable/${enabled}")
                mcpLog("info", "hub-admin", "Zigbee radio ${enabled ? 'enabled' : 'disabled'} via MCP")
                return _radioChecked([success: true, radio: "zigbee", action: enabled ? "enable" : "disable", enabled: enabled,
                        message: "Zigbee radio ${enabled ? 'enabled' : 'disabled'}.",
                        response: resp], "zigbee")
            } catch (Exception e) {
                mcpLogError("hub-admin", "Zigbee enable/disable failed", e)
                if (_radioTimedOut(e)) return _radioNoAnswer("Zigbee ${enabled ? 'enable' : 'disable'}", "zigbee")
                return [success: false, error: "Zigbee enable/disable failed: ${_radioFault(e)}", note: "Read hub_get_radio_details(radio='zigbee') before repeating it."]
            }
        }

        if (hasPingDevice) {
            def pd = _zwArgObject(args.pingDevice, "pingDevice", ["deviceId", "enabled"])
            // A non-boolean is refused: coerced below, a string "true" would read as false and turn pinging off.
            def on = pd.enabled
            String refusal = pd.deviceId == null || on == null ? "pingDevice requires {deviceId, enabled} -- toggle keep-alive pinging for one Zigbee device." :
                !(on instanceof Boolean) ? "pingDevice.enabled must be a boolean (true or false), got: ${_radioEcho(on)}" : null
            if (refusal) throw new IllegalArgumentException(refusal)
            on = (on == true)
            _requireDeviceToolAccess(pd.deviceId)
            if (!(_fetchDeviceFullJson(pd.deviceId)?.device instanceof Map)) {
                return [success: false,
                    error: "Native device identity is unavailable for ${pd.deviceId}; keep-alive ping was not changed.",
                    note: "Use the numeric Hubitat device ID and verify the device exists before retrying."]
            }
            try {
                def resp = _radioGet("/hub/zigbee/updatePingDevice/${java.net.URLEncoder.encode(pd.deviceId.toString(), 'UTF-8')}/${on}")
                mcpLog("info", "hub-admin", "Zigbee keep-alive ping ${on ? 'on' : 'off'} for device ${pd.deviceId} via MCP")
                return _radioChecked([success: true, radio: "zigbee", action: "pingDevice", pingDevice: [deviceId: pd.deviceId.toString(), enabled: on],
                        message: "Zigbee keep-alive ping ${on ? 'enabled' : 'disabled'} for device ${pd.deviceId}.", response: resp], "zigbee")
            } catch (Exception e) {
                mcpLogError("hub-admin", "Zigbee ping-device update failed", e)
                if (_radioTimedOut(e)) return _radioNoAnswer("Zigbee ping-device update", "zigbee")
                return [success: false, error: "Zigbee ping-device update failed: ${_radioFault(e)}", note: "Check the device id and that the Zigbee radio is enabled (hub_get_radio_details(radio='zigbee'))."]
            }
        }

        if (hasSettings) {
            // updateSettings is a full-set GET (sends both flags), so an omitted flag must be merged
            // from the current zigbeeDetails to "keep its value". If that current value can't be read
            // (non-Map response / missing key on older firmware), fabricating false would silently flip
            // a live setting -- refuse instead so the caller passes the flag explicitly.
            try {
                // A failed read is an {error} map, so a timeout below is the update's own.
                def current = _radioGetSafe("/hub/zigbeeDetails/json")
                def cur = (current instanceof Map && !current.error) ? current : [:]
                def rebuildCur = cur.rebuildNetworkOnReboot
                def pingCur = cur.inactiveDevicePingEnabled
                if (args.rebuildOnReboot == null && !(rebuildCur instanceof Boolean)) {
                    return [success: false, error: "Could not read the current rebuild-on-reboot setting to preserve it.",
                            note: "Pass rebuildOnReboot explicitly, or read hub_get_radio_details(radio='zigbee') first."]
                }
                if (args.pingInactive == null && !(pingCur instanceof Boolean)) {
                    return [success: false, error: "Could not read the current ping-inactive setting to preserve it.",
                            note: "Pass pingInactive explicitly, or read hub_get_radio_details(radio='zigbee') first."]
                }
                boolean rebuild = (args.rebuildOnReboot != null) ? (args.rebuildOnReboot == true) : (rebuildCur == true)
                boolean ping = (args.pingInactive != null) ? (args.pingInactive == true) : (pingCur == true)
                def resp = _radioGet("/hub/zigbee/updateSettings",
                                  [rebuildNetworkOnReboot: rebuild, inactiveDevicePingEnabled: ping])
                mcpLog("info", "hub-admin", "Zigbee radio settings updated via MCP")
                return _radioChecked([success: true, radio: "zigbee", action: "settings", rebuildNetworkOnReboot: rebuild, inactiveDevicePingEnabled: ping,
                        message: "Zigbee radio settings updated.", response: resp], "zigbee")
            } catch (Exception e) {
                mcpLogError("hub-admin", "Zigbee settings update failed", e)
                if (_radioTimedOut(e)) return _radioNoAnswer("Zigbee settings update", "zigbee")
                return [success: false, error: "Zigbee settings update failed: ${_radioFault(e)}",
                        note: "hub_get_radio_details(radio='zigbee') shows the radio's state."]
            }
        }

        if (args.channel == null || args.powerLevel == null) {
            throw new IllegalArgumentException("channel and powerLevel must be set together.")
        }
        for (String name in ["channel", "powerLevel"]) {
            def value = args[name]
            if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException("${name} must be a whole number, got: ${_radioEcho(value)}")
        }
        // The hub lists the values it accepts (its Zigbee page offers only these). A failed read refuses: an
        // unchecked channel change can drop devices. An empty list still sends unchecked.
        def offered = _radioGetSafe("/hub/zigbeeDetails/json")
        if (!(offered instanceof Map) || offered.error) {
            return [success: false, radio: "zigbee", error: "The hub's Zigbee channel and power lists could not be read: ${offered instanceof Map ? offered.error : 'no details returned'}",
                    note: "Nothing was sent. Retry; if it keeps failing, check hub_get_radio_details(radio='zigbee')."]
        }
        for (String name in ["channel", "powerLevel"]) {
            def list = offered instanceof Map ? offered.get(name + "s") : null
            if (list instanceof List && list && !list.any { it?.toString() == args[name].toString() }) {
                return [success: false, radio: "zigbee", error: "The hub does not offer ${name} ${args[name]}; it accepts ${list.join(', ')}.",
                        note: "Nothing was sent. The hub's lists are ${name}s in hub_get_radio_details(radio='zigbee') zigbeeData."]
            }
        }
        try {
            def resp = _radioGet("/hub/zigbee/updateChannelAndPower",
                                 [channel: args.channel, powerLevel: args.powerLevel])
            mcpLog("info", "hub-admin", "Zigbee channel/power updated via MCP")
            return _radioChecked([success: true, radio: "zigbee", action: "channel/power", channel: args.channel, powerLevel: args.powerLevel,
                    message: "Zigbee radio channel/power updated.",
                    warning: "Changing the Zigbee channel can drop Zigbee devices that do not follow; they may need re-pairing.",
                    response: resp], "zigbee")
        } catch (Exception e) {
            mcpLogError("hub-admin", "Zigbee config update failed", e)
            if (_radioTimedOut(e)) return _radioNoAnswer("Zigbee channel/power update", "zigbee")
            return [success: false, error: "Zigbee config update failed: ${_radioFault(e)}", note: "Check the channel and powerLevel values and that the Zigbee radio is enabled (hub_get_radio_details(radio='zigbee'))."]
        }
    }.call(null)
}

// hub_call_zwave: non-idempotent Z-Wave operations. Actions that unpair a device or make it act
// (exclusion_start, node_remove, link_test_start, cc_command) need requireDestructiveConfirm;
// local_backup_download and local_backup_import take a plain confirm: they move the network backup, keys included.
def toolCallZwave(args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        def action = args.action?.toString()
        if (!action) throw new IllegalArgumentException("action is required. See hub_get_tool_guide for the full action list.")
        def nodeId = args.nodeId?.toString()?.trim()
        def needsNode = action in ["repair_node", "node_refresh", "node_rediscover", "node_reinitialize", "node_remove", "node_replace", "node_ping"]
        if (needsNode && !nodeId) {
            throw new IllegalArgumentException("nodeId is required for action '${action}'.")
        }
        if (nodeId && (needsNode || action in ["antenna_test_start", "reinterview", "link_test_start", "link_test_stop", "cc_command"])) _zwNodeNumber(nodeId)

        try {
            def resp
            switch (action) {
                case "repair_start":
                    // The hub's Z-Wave page sends these query values.
                    resp = _radioGet("/hub/zwaveRepair2", [resetStats: false, maxHealth: 10])
                    return _radioChecked([success: true, action: action,
                            message: "Z-Wave network repair requested (runs in the background).",
                            warning: "Z-Wave devices may be temporarily unresponsive during repair. Do not start another repair until this one completes.",
                            note: "Poll hub_get_radio_details(includeStatus=true): status.zwaveRepair shows the stage and the nodes pending and skipped.", response: resp], "zwave")
                case "repair_cancel":
                    resp = _radioGet("/hub/zwaveCancelRepair")
                    return _radioChecked([success: true, action: action, message: "Z-Wave repair cancel requested.", response: resp], "zwave")
                case "repair_node":
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioGet("/hub/zwaveNodeRepair2", [zwaveNodeId: nodeId])
                    return _radioChecked([success: true, action: action, nodeId: nodeId, message: "Per-node Z-Wave repair requested for node ${nodeId}.", response: resp], "zwave")
                case "inclusion_start":
                    resp = _radioGet("/hub/startZwaveJoin")
                    return _radioChecked([success: true, action: action,
                            message: "Z-Wave inclusion (join) requested. Put the device into pairing mode now.",
                            note: "Poll hub_get_radio_details(includeStatus=true). For S2 devices, follow with grant_keys / grant_code once the hub requests them.", response: resp], "zwave")
                case "inclusion_stop":
                    resp = _radioGet("/hub/stopJoin")
                    return _radioChecked([success: true, action: action, message: "Z-Wave inclusion stop requested.", response: resp], "zwave")
                case "grant_keys":
                    if (!(args.securityKeys instanceof Map)) throw new IllegalArgumentException("grant_keys requires securityKeys: the keys the device asked for in hub_get_radio_details(includeStatus=true) status.zwaveJoinDiscovery.userRequest, each true to grant it, plus accept (default true; false declines).")
                case "grant_code":
                    boolean keys = action == "grant_keys"
                    if (!keys && !(args.securityCode instanceof Map)) throw new IllegalArgumentException("grant_code requires securityCode: a map (e.g. {accept:true, securityCode:'12345'}).")
                    // The hub grants nothing without accept:true, as its pairing page sends it.
                    resp = keys ? _radioPost("/hub/zwave/securityKeys", groovy.json.JsonOutput.toJson([accept: true] + args.securityKeys)) :
                        _radioPost("/hub/zwave/securityCode", groovy.json.JsonOutput.toJson(args.securityCode))
                    def granted = _radioChecked([success: true, action: action, message: keys ? "S2 security key grants submitted." : "S2 DSK / security code submitted.",
                            note: "Check the keys the device was granted in the node's `security` in hub_get_radio_details(radio='zwave') zwaveData.nodes.", response: resp], "zwave")
                    // The hub's pairing page counts only status "success" as done.
                    if (granted.success == true && !(resp instanceof Map && resp.status == "success")) {
                        return [success: false, action: action, error: "The hub did not accept the ${keys ? 'security key grants' : 'security code'}: it answered ${resp instanceof Map ? 'status ' + _radioEcho(resp.status) : _radioEcho(resp)}",
                                note: "status.zwaveJoinDiscovery in hub_get_radio_details(includeStatus=true) shows what the device still asks for; check it before retrying.", response: resp]
                    }
                    return granted
                case "exclusion_start":
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    // As the hub's pairing page does; it answers {excluding} and starts nothing while an inclusion runs.
                    resp = _radioGet("/hub/zwaveExclude", [ensureStarted: true])
                    if (!(resp instanceof Map) || resp.excluding != true) {
                        return [success: false, action: action, error: "The hub did not start exclusion: ${resp instanceof Map && resp.containsKey('excluding') ? 'it answered excluding false' : _radioReason(resp)}",
                                note: "Nothing is being excluded. An inclusion still running blocks it: stop it with action='inclusion_stop', then retry. status.zwaveJoinDiscovery in hub_get_radio_details(includeStatus=true) shows it.", response: resp]
                    }
                    return [success: true, action: action,
                            message: "Z-Wave exclusion started. Activate the device to remove it from the mesh.",
                            warning: "Exclusion unpairs a device from the hub. Triggering a generic exclusion can remove a device from ANOTHER controller too.",
                            note: "Poll hub_get_radio_details(includeStatus=true) status.zwaveExclude for exclusion status.", response: resp]
                case "exclusion_stop":
                    resp = _radioGet("/hub/stopZWaveExclude")
                    return _radioChecked([success: true, action: action, message: "Z-Wave exclusion stop requested.", response: resp], "zwave")
                case "node_refresh":
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave/refreshNodeStatus", [zwaveNodeId: nodeId])
                    return _radioChecked([success: true, action: action, nodeId: nodeId, message: "Status refresh requested for node ${nodeId}.", response: resp], "zwave")
                case "node_rediscover":
                    resp = _zwPreCheck(action, nodeId, "legacy")
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave/discoverDevice", [zwaveNodeId: nodeId])
                    return _radioChecked([success: true, action: action, nodeId: nodeId, message: "Rediscovery requested for node ${nodeId}.", response: resp], "zwave")
                case "node_reinitialize":
                    resp = _zwPreCheck(action, nodeId, "legacy")
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave/nodeReinitialize", [zwaveNodeId: nodeId])
                    return _radioChecked([success: true, action: action, nodeId: nodeId, message: "Reinitialize requested for node ${nodeId}.", response: resp], "zwave")
                case "refresh_stats":
                    resp = _zwPreCheck(action, null, "legacy")
                    if (resp) return resp
                    // Vue uses a plain GET fetch for zwaveNodeDetailGet.
                    resp = _radioGet("/hub/zwaveNodeDetailGet")
                    return _radioChecked([success: true, action: action, message: "Z-Wave statistics refresh requested.", response: resp], "zwave")
                case "node_replace":
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub2/zwave/nodeReplace", groovy.json.JsonOutput.toJson([zwaveNodeId: nodeId]))
                    return _radioChecked([success: true, action: action, nodeId: nodeId,
                            message: "Node replace requested for node ${nodeId}.",
                            note: "Poll hub_get_radio_details(includeStatus=true) (status.zwaveNodeReplace) and add the replacement device; abort with action='node_replace_stop'.", response: resp], "zwave")
                case "node_replace_stop":
                    resp = _radioPost("/hub/zwave/nodeReplace/stop")   // bare POST (UI sends empty body)
                    return _radioChecked([success: true, action: action, message: "Z-Wave node replace stop requested.", response: resp], "zwave")
                case "node_remove":
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave/nodeRemove", [zwaveNodeId: nodeId])
                    def removed = _radioChecked([success: true, action: action, nodeId: nodeId,
                            message: "Failed node ${nodeId} removed: the hub no longer lists it.", response: resp], "zwave")
                    if (removed.success != true) return removed
                    // As the hub's page does, the node list is read right after: the hub keeps a node that answers its ping.
                    def after = _radioGetSafe("/hub/zwaveDetails/json")
                    if (!(after instanceof Map) || after.error || !(after.nodes instanceof List)) {
                        return [success: false, action: action, nodeId: nodeId, outcome: "unknown", response: resp,
                                error: "The hub answered, but its Z-Wave node list could not be read back${after instanceof Map && after.error ? ': ' + after.error : '.'}",
                                note: "Read hub_get_radio_details(radio='zwave', nodeId=${nodeId}) before repeating it."]
                    }
                    if (_zwNodeListed(after.nodes as List, nodeId)) {
                        return [success: false, action: action, nodeId: nodeId, response: resp,
                                error: "The hub answered, but node ${nodeId} is still listed.",
                                note: "Either the node answered the hub's ping, so it is not failed and the hub kept it, or the removal is still running. Read hub_get_radio_details(radio='zwave', nodeId=${nodeId}) again; a node that answers is excluded with action='exclusion_start' instead."]
                    }
                    return removed
                case "antenna_test_start":
                    if (!nodeId) throw new IllegalArgumentException("antenna_test_start requires nodeId (the device to test against).")
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioGet("/hub/zwave2/startAntennaTest", [node: nodeId])
                    return _radioChecked([success: true, action: action, nodeId: nodeId, message: "Z-Wave antenna test requested.", response: resp], "zwave")
                case "antenna_test_continue":
                    resp = _radioGet("/hub/zwave2/antennaTestContinue")
                    return _radioChecked([success: true, action: action, message: "Z-Wave antenna test continue requested.", response: resp], "zwave")
                case "reinterview":
                    if (!nodeId) throw new IllegalArgumentException("reinterview requires nodeId.")
                    // The hub answers Done on either stack, so the stack is checked here.
                    resp = _zwPreCheck(action, nodeId, "js")
                    if (resp) return resp
                    resp = _radioGet("/hub/zwave2/reinterview", [node: nodeId])
                    // The UI checks only the HTTP status here, so only an explicit refusal counts.
                    if (resp instanceof Map && (resp.success == false || resp.error)) return [success: false, action: action, nodeId: nodeId, error: "The hub did not start the re-interview: ${_radioReason(resp)}", response: resp]
                    return [success: true, action: action, nodeId: nodeId, message: "Z-Wave JS re-interview requested for node ${nodeId}.",
                            note: "Watch interviewComplete / interviewStage on the node in hub_get_radio_details(radio='zwave'). Z-Wave JS only.", response: resp]
                case "link_test_start":
                    if (!nodeId) throw new IllegalArgumentException("link_test_start requires nodeId.")
                    def lt = _zwArgObject(args.linkTest, "linkTest", ["rounds", "intervalMs"])
                    int rounds = (lt.rounds != null) ? _zwIntArg(lt.rounds, "linkTest.rounds") : 10
                    int intervalMs = (lt.intervalMs != null) ? _zwIntArg(lt.intervalMs, "linkTest.intervalMs") : 1000
                    if (rounds < 1 || intervalMs < 0) throw new IllegalArgumentException("rounds must be at least 1 and intervalMs 0 or more.")
                    Integer ltNode = _zwNodeNumber(nodeId)
                    // The test switches the device on and off, outside the device allowlist.
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave2/linkReliability/start", groovy.json.JsonOutput.toJson([nodeId: ltNode, rounds: rounds, intervalMs: intervalMs]))
                    if (_radioRefused(resp)) {
                        return [success: false, action: action, nodeId: nodeId, error: "The hub did not start the link test: ${(resp instanceof Map && resp.status) ? resp.status : _radioReason(resp)}", response: resp]
                    }
                    return [success: true, action: action, nodeId: nodeId, rounds: rounds, intervalMs: intervalMs,
                            message: "Link reliability test started for node ${nodeId}.",
                            warning: "The test switches the device on and off and may leave it in a different state.",
                            note: "Read results with hub_get_radio_details(radio='zwave', nodeId=${nodeId}) (linkReliability). Z-Wave JS only.", response: resp]
                case "link_test_stop":
                    if (!nodeId) throw new IllegalArgumentException("link_test_stop requires nodeId.")
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave2/linkReliability/abort", groovy.json.JsonOutput.toJson([nodeId: _zwNodeNumber(nodeId)]))
                    if (_radioRefused(resp)) return [success: false, action: action, nodeId: nodeId, error: "The hub did not stop the link test: ${(resp instanceof Map && resp.status) ? resp.status : _radioReason(resp)}", response: resp]
                    return [success: true, action: action, nodeId: nodeId, message: "Link reliability test stop requested.", response: resp]
                case "cc_command":
                    if (!nodeId) throw new IllegalArgumentException("cc_command requires nodeId.")
                    def cc = _zwArgObject(args.cc, "cc", ["commandClass", "methodName", "endpoint", "args"])
                    if (cc.commandClass == null || !cc.methodName) throw new IllegalArgumentException("cc_command requires cc={commandClass (numeric id), methodName, endpoint?, args?}, from the node's commandClasses in hub_get_radio_details(radio='zwave', nodeId=N).")
                    if (cc.args != null && !(cc.args instanceof List)) throw new IllegalArgumentException("cc.args must be an array of the method's arguments, in order (or a one-element array holding an object for object-style methods).")
                    def ccBody = [nodeId: _zwNodeNumber(nodeId), endpoint: (cc.endpoint != null ? _zwIntArg(cc.endpoint, "cc.endpoint") : 0),
                                  commandClass: _zwIntArg(cc.commandClass, "cc.commandClass"), methodName: cc.methodName.toString(), args: (cc.args ?: [])]
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    resp = _zwPreCheck(action, nodeId, null)
                    if (resp) return resp
                    resp = _radioPost("/hub/zwave2/ccCommand", groovy.json.JsonOutput.toJson(ccBody))
                    if (_radioRefused(resp)) {
                        return [success: false, action: action, nodeId: nodeId, error: "Command failed: ${_radioReason(resp)}", response: resp]
                    }
                    return [success: true, action: action, nodeId: nodeId, message: "Command ${cc.methodName} sent to node ${nodeId}.", response: resp]
                case "local_backup_create":
                    resp = _radioPost("/hub/zwave/localBackup/create")
                    if (!(resp instanceof Map) || resp.success != true) {
                        return [success: false, action: action, error: "The hub did not start a Z-Wave backup: ${_radioReason(resp)}",
                                note: "status.zwaveLocalBackup in hub_get_radio_details(includeStatus=true) shows whether this hub offers the backup (available, entitled)."]
                    }
                    return [success: true, action: action, jobId: resp.jobId, message: "Z-Wave network backup started.",
                            note: "Poll hub_get_radio_details(backupJobId='${resp.jobId}') until stage is DONE, then save it with action='local_backup_download'.", response: resp]
                case "local_backup_download":
                    if (!args.jobId) throw new IllegalArgumentException("local_backup_download requires jobId (the jobId from local_backup_create).")
                    if (_confirmFlag(args.confirm) != true) throw new IllegalArgumentException("local_backup_download writes the network backup (with its security keys) to File Manager: pass confirm=true.")
                    return _zwaveBackupDownload(args.jobId.toString())
                case "local_backup_import":
                    if (!args.backupUrl) throw new IllegalArgumentException("local_backup_import requires backupUrl: an http(s) URL to a Hubitat or Z-Wave JS UI backup, archive, or raw NVM file.")
                    if (_confirmFlag(args.confirm) != true) throw new IllegalArgumentException("local_backup_import fetches backupUrl and uploads it to the hub: pass confirm=true.")
                    _requireBackupUrl(args.backupUrl.toString(), "backupUrl")
                    return _zwaveBackupImport(args.backupUrl.toString())
                case "local_backup_keys":
                    if (!args.importId) throw new IllegalArgumentException("local_backup_keys requires importId (the importId from local_backup_import).")
                    if (!(args.securityKeys instanceof Map)) throw new IllegalArgumentException("local_backup_keys requires securityKeys: {S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl} as 32-hex-digit strings, plus optional longRange: {S2_Authenticated, S2_AccessControl}.")
                    if (args.securityKeys.longRange != null && !(args.securityKeys.longRange instanceof Map)) {
                        throw new IllegalArgumentException("securityKeys.longRange must be an object: {S2_Authenticated, S2_AccessControl}.")
                    }
                    def lrKeys = args.securityKeys.longRange ?: [:]
                    def mainKeys = args.securityKeys.findAll { k, v -> k != "longRange" }
                    _zwValidateNetworkKeys(mainKeys, ["S0_Legacy", "S2_Unauthenticated", "S2_Authenticated", "S2_AccessControl"], "securityKeys", ["longRange"])
                    _zwValidateNetworkKeys(lrKeys, ["S2_Authenticated", "S2_AccessControl"], "securityKeys.longRange")
                    def keyBody = [securityKeys: _zwNormalizeKeys(mainKeys), securityKeysLongRange: _zwNormalizeKeys(lrKeys)]
                    resp = _radioPost("/hub/zwave/localBackup/securityKeys/${URLEncoder.encode(args.importId.toString(), 'UTF-8')}", groovy.json.JsonOutput.toJson(keyBody))
                    if (!(resp instanceof Map) || resp.success != true) {
                        return [success: false, action: action, error: "The hub did not accept the security keys: ${_radioReason(resp)}"]
                    }
                    return [success: true, action: action, importId: args.importId.toString(), report: resp.report,
                            message: "Security keys saved for the imported backup.",
                            note: "Restore it with hub_call_destructive_ops(target='zwave', action='local_backup_restore', importId=...)."]
                case "smartstart_delete":
                case "smartstart_add":
                case "smartstart_edit":
                    return _zwSmartStartSave(action, args)
                case "radio_reboot":
                    // The hub's Z-Wave page shows Reboot radio only when its details say supportsRadioReboot.
                    Map pre = _preRead("/hub/zwaveDetails/json")
                    if (!(pre.data instanceof Map) || pre.data.supportsRadioReboot != true) {
                        return [success: false, action: action, error: "radio_reboot not sent: ${pre.data instanceof Map ? "this hub's Z-Wave radio does not support a reboot (supportsRadioReboot is ${pre.data.supportsRadioReboot})" : "the Z-Wave details could not be read${pre.error ? ' (' + pre.error + ')' : ''}"}.",
                                note: "Nothing was sent. hub_get_radio_details(radio='zwave') shows supportsRadioReboot."]
                    }
                    resp = _radioGet("/hub/zwave/rebootRadio")
                    if (!(resp instanceof Map) || resp.success != true) {
                        return [success: false, action: action, error: "The hub did not reboot the Z-Wave radio: ${_radioReason(resp)}",
                                note: "Read hub_get_radio_details(radio='zwave') before repeating it.", response: resp]
                    }
                    return [success: true, action: action, message: "Z-Wave radio reboot requested.",
                            note: "Z-Wave devices do not answer until the radio is back: check hub_get_radio_details(radio='zwave').", response: resp]
                case "failed_node_check":
                case "node_ping":
                    Integer pingNode = action == "node_ping" ? _zwNodeNumber(nodeId) : null
                    // Legacy stack only (Z-Wave JS answers the check 500).
                    resp = _zwPreCheck(action, pingNode != null ? nodeId : null, "legacy")
                    if (resp) return resp
                    if (action == "node_ping") {
                        resp = _radioPost("/hub/zwave/pingNode", [zwaveNodeId: pingNode.toString()])
                        if (resp instanceof Map && (resp.success == false || resp.error)) {
                            return [success: false, action: action, nodeId: nodeId,
                                    error: "The hub did not accept the ping: ${_radioReason(resp)}",
                                    note: "Check the nodeId and that the Z-Wave radio is enabled (hub_get_radio_details(radio='zwave'))."]
                        }
                        return [success: true, action: action, nodeId: nodeId, message: "Ping requested for node ${nodeId}.",
                                note: "This does not say whether the node answered: read it again in hub_get_radio_details(radio='zwave').", response: resp]
                    }
                    // The legacy hub answers with a redirect to its Z-Wave page and no body; a 4xx/5xx throws.
                    // A redirect elsewhere, or a 2xx page (a followed redirect to the login page), is not that answer.
                    def raw = hubInternalGetRaw("/hub/zwave/failedNodeCheck")
                    int st = (raw?.status ?: 0) as int
                    String where = raw?.location?.toString()
                    boolean redirect = st >= 300 && st < 400
                    if (!redirect || !where?.contains("/hub/zwaveInfo")) {
                        return [success: false, action: action,
                                error: redirect ? "The hub did not accept the failed node check (HTTP ${st}${where ? ' to ' + where : ''})." : "The hub did not confirm the failed node check started (HTTP ${st}).",
                                note: "Check that the Z-Wave radio is enabled, then read hub_get_radio_details(radio='zwave', includeStatus=true)."]
                    }
                    return [success: true, action: action, message: "Failed node check started.",
                            note: "Read the result in hub_get_radio_details(radio='zwave', includeStatus=true) under status.failedNodes."]
                default:
                    throw new IllegalArgumentException("Unknown action ${_radioEcho(action)}. See hub_get_tool_guide for valid Z-Wave actions.")
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_call_zwave action '${action}' failed", e)
            // A pre-read never throws, so a request with no answer is the action's own, and it may have landed.
            if (action in ["radio_reboot", "exclusion_start", "node_remove", "smartstart_add", "smartstart_edit", "smartstart_delete"] && _radioTimedOut(e)) {
                return _radioNoAnswer("Z-Wave ${action}", "zwave") + [action: action]
            }
            def note = action in ["failed_node_check", "node_ping"] ? "${action} needs the legacy Z-Wave stack with the radio enabled: check hub_get_radio_details(radio='zwave')." :
                "Check that the Z-Wave radio is enabled (hub_get_radio_details(radio='zwave'))."
            return [success: false, action: action, error: "Z-Wave action '${action}' failed: ${_radioFault(e)}", note: note]
        }
    }.call(null)
}

// SmartStart add, edit and delete, as the hub's SmartStart page sends them: a QR code goes to /add, a DSK to /edit
// (the page's manual DSK form posts there too), a delete to /delete. An edit sends the entry's own values for the fields not given.
// The hub's answer is not the proof: the list is read before and after, and the change must show there.
private Map _zwSmartStartSave(String action, args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        // The page compares DSKs by their digits only, so dashes and spaces do not matter.
        Closure digits = { v -> v == null ? "" : v.toString().replaceAll(/\D/, "") }
        // The list's entries, or null when it cannot be read; t stops a cached answer, as the page sends it.
        Closure listed = { wrapped2 ->
            def list = _radioGetSafe("/mobileapi/zwave/smartstart/list", [t: now()])
            list instanceof Map && list.items instanceof List ? (list.items as List).findAll { it instanceof Map } : null
        }
        boolean del = action == "smartstart_delete"
        boolean edit = action == "smartstart_edit"
        Map ss = del ? [:] : _zwArgObject(args.smartStart, "smartStart", ["qrCode", "nodeName", "nodeLocation", "grantKeys", "bootMode"])
        String dsk = args.nodeDsk?.toString()?.trim()
        String qr = ss.qrCode?.toString()?.trim()
        if ((edit || del) ? !dsk : !dsk == !qr) {
            throw new IllegalArgumentException((edit || del) ? "${action} requires nodeDsk (an entry's dsk from hub_get_radio_details(includeSmartStart=true))." :
                "smartstart_add takes either smartStart.qrCode (the device's SmartStart QR code text) or nodeDsk (its DSK), not ${dsk ? 'both' : 'neither'}.")
        }
        if (del && args.smartStart != null) throw new IllegalArgumentException("smartstart_delete takes only nodeDsk.")
        if (qr && edit) throw new IllegalArgumentException("smartstart_edit takes nodeDsk, not smartStart.qrCode.")
        if (qr && (ss.grantKeys != null || ss.bootMode != null)) throw new IllegalArgumentException("grantKeys and bootMode go with nodeDsk; the hub reads them from the QR code.")
        // The page reads a QR code's DSK from its digits 12-51 (extractDskFromQRCode); another code gives none.
        String qrDsk = qr && qr ==~ /900[01]\d{48,}/ ? (0..7).collect { qr.substring(12 + it * 5, 17 + it * 5) }.join("-") : null
        String key = dsk ? digits(dsk) : qrDsk ? digits(qrDsk) : null
        if (dsk && !key) throw new IllegalArgumentException("nodeDsk must be a DSK (its digits, dashes optional), got ${_radioEcho(dsk)}.")
        Integer keys = ss.grantKeys == null ? null : _zwIntArg(ss.grantKeys, "smartStart.grantKeys")
        Integer boot = ss.bootMode == null ? null : _zwIntArg(ss.bootMode, "smartStart.bootMode")
        // The list decides: an edit or delete needs the DSK listed, and an add refuses one already listed.
        List before = listed(null)
        if (before == null) {
            return [success: false, action: action, error: "Could not read the SmartStart list, so nothing was sent.",
                    note: "hub_get_radio_details(radio='zwave', includeSmartStart=true) shows the list."]
        }
        Map entry = key ? before.find { digits(it.dsk) == key } : null
        if (!edit && !del && entry != null) {
            return [success: false, action: action, nodeDsk: dsk ?: qrDsk, error: "A SmartStart entry already has this DSK; nothing was sent.",
                    note: "Change it with action='smartstart_edit' (nodeDsk), or remove it with action='smartstart_delete'."]
        }
        if ((edit || del) && entry == null) {
            return [success: false, action: action, nodeDsk: dsk, error: "No SmartStart entry has this DSK; nothing was sent.",
                    note: "Read the entries' dsk from hub_get_radio_details(radio='zwave', includeSmartStart=true)${del ? '' : ", or add it with action='smartstart_add'"}."]
        }
        def resp
        Map body = null
        if (del) {
            // The page sends the entry's own dsk.
            resp = _radioPost("/mobileapi/zwave/smartstart/delete", groovy.json.JsonOutput.toJson([nodeDSK: entry.dsk]))
        } else if (qr) {
            resp = _radioPost("/mobileapi/zwave/smartstart/add", groovy.json.JsonOutput.toJson([nodeQRcode: qr, nodeName: ss.nodeName?.toString()?.trim() ?: "", nodeLocation: ss.nodeLocation?.toString()?.trim() ?: ""]))
        } else {
            Map cur = entry ?: [:]
            body = [nodeDSK: entry ? entry.dsk : dsk, nodeName: (ss.nodeName != null ? ss.nodeName : cur.nodeName ?: "").toString().trim(),
                    nodeLocation: (ss.nodeLocation != null ? ss.nodeLocation : cur.nodeLocation ?: "").toString().trim(),
                    grantKeys: keys != null ? keys : ((cur.grantKeys ?: 0) as Integer), bootMode: boot != null ? boot : ((cur.bootMode ?: 1) as Integer)]
            resp = _radioPost("/mobileapi/zwave/smartstart/edit", groovy.json.JsonOutput.toJson(body))
        }
        Map out = [action: action] + (dsk || qrDsk ? [nodeDsk: dsk ?: qrDsk] : [:]) + (body ? [sent: body] : [:])
        // The SmartStart page counts only status "success" as done.
        if (!(resp instanceof Map && resp.status == "success")) {
            return out + [success: false, error: "The hub did not save the SmartStart change: ${_radioReason(resp)}",
                          note: "Read hub_get_radio_details(radio='zwave', includeSmartStart=true) before repeating it.", response: resp]
        }
        List after = listed(null)
        if (after == null) {
            return out + [success: false, outcome: "unknown", error: "The hub answered success, but the SmartStart list could not be read back.",
                          note: "Read hub_get_radio_details(radio='zwave', includeSmartStart=true) before repeating it."]
        }
        Map got = key ? after.find { digits(it.dsk) == key } : null
        // A QR code without a DSK the page can read is matched by any new entry.
        List added = qr && !key ? after.findAll { e -> !before.any { digits(it.dsk) == digits(e.dsk) } } : []
        boolean landed = del ? got == null : qr ? (key ? got != null : !added.isEmpty()) :
            got != null && body.findAll { k, v -> k != "nodeDSK" }.every { k, v -> (got.get(k)?.toString() ?: "") == (v?.toString() ?: "") }
        if (!landed) {
            return out + [success: false, response: resp,
                          error: "The hub answered success, but the SmartStart list does not show the change${del ? ': the DSK is still listed' : qr && !key ? ': no new entry appeared' : got == null ? ': the DSK is not listed' : ': the entry does not carry the values sent'}.",
                          note: "Read hub_get_radio_details(radio='zwave', includeSmartStart=true) before repeating it."]
        }
        return out + [success: true, message: del ? "SmartStart entry deleted." : edit ? "SmartStart entry saved." : "SmartStart entry added.", response: resp] +
            (del ? [:] : [entry: qr && !key ? added[0] : got])
    }.call(null)
}

private Integer _zwNodeNumber(String nodeId) {
    // Nine digits at most: a longer number overflows Integer, and no node number is that long.
    if (!(nodeId ==~ /\d{1,9}/)) throw new IllegalArgumentException("nodeId must be a decimal Z-Wave node number, got ${_radioEcho(nodeId)}.")
    return nodeId as Integer
}

// Whole-number argument, decimal or 0x hex (command classes are usually written in hex).
private Integer _zwIntArg(v, String name) {
    def s = v?.toString()?.trim()
    try {
        if (s ==~ /\d{1,9}/) return s as Integer
        if (s ==~ /(?i)0x[0-9a-f]{1,7}/) return Integer.parseInt(s.substring(2), 16)
    } catch (NumberFormatException ignored) { }
    throw new IllegalArgumentException("${name} must be a whole number of 0 or more (decimal or 0x hex), got ${_radioEcho(v)}.")
}

// A nested argument object with a closed set of keys; a misspelt key is refused, not ignored.
private Map _zwArgObject(v, String name, List known) {
    if (v == null) return [:]
    if (!(v instanceof Map)) throw new IllegalArgumentException("${name} must be an object with ${known.join(', ')}.")
    def unknown = v.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown ${name} field(s): ${unknown.join(', ')}. Valid: ${known.join(', ')}.")
    return v
}

// alsoValid lists keys validated separately (longRange), so a misspelling of one (long_range) is
// still pointed at its real name.
private void _zwValidateNetworkKeys(Map keys, List known, String label, List alsoValid = []) {
    def unknown = keys.keySet().findAll { !(it in known) }
    if (unknown) throw new IllegalArgumentException("Unknown ${label} key(s): ${unknown.join(', ')}. Valid: ${(known + alsoValid).join(', ')}.")
    keys.each { k, v ->
        if (!(v?.toString()?.trim() ==~ /(?i)(0x)?[0-9a-f]{32}/)) throw new IllegalArgumentException("${label}.${k} must be a 32-hex-digit network key.")
    }
}

// A radio write the hub did not confirm. strict: only success:true counts (how the UI reads the
// firmware writes). Otherwise an explicit failure, an error, or an answer that is not JSON.
private boolean _radioRefused(resp, boolean strict = false) {
    if (strict) return !(resp instanceof Map) || resp.success != true
    if (resp instanceof Map) return resp.success == false || resp.error || resp._unparseable
    return resp != null
}

// The pair answer: {nodeId, error} or a bare node id, as the UI reads it; node "0" or none means the hub did not start pairing.
private Map _matterPairAnswer(resp, String action, String wifiSsid) {
    def node = (resp instanceof Map) ? resp.nodeId : resp
    String nodeId = node?.toString()?.trim()
    def err = (resp instanceof Map) ? resp.error : null
    if (!(nodeId ==~ /[0-9A-Za-z_-]{1,40}/) || nodeId == "0" || err) {
        return [success: false, action: action, error: "Matter pairing did not start: ${err ?: 'the hub returned no node'}",
                note: "Check the setup code and that the device is in pairing mode. A Wi-Fi device also needs the right wifiSsid / wifiPassword.", response: resp]
    }
    def out = [success: true, action: action, nodeId: nodeId, message: "Matter commissioning started (node ${nodeId}).",
               note: "Poll hub_get_radio_details(radio='matter', nodeId='${nodeId}') for progress; stop it with action='cancel_pair'.", response: resp]
    if (wifiSsid != null) out.wifiSsid = wifiSsid
    return out
}

// A reply that is a refusal ({success:false} or an error) fails the call; text or no reply is the hub's acceptance.
private Map _radioChecked(Map ok, String radio) {
    def r = ok.response
    if (!(r instanceof Map) || !_radioRefused(r)) return ok
    def out = [success: false, action: ok.action, error: "The hub refused ${ok.action}: ${_radioReason(r)}",
               note: "Read hub_get_radio_details(radio='${radio}'${radio == 'matter' ? '' : ', includeStatus=true'}) before repeating it.", response: r]
    if (ok.nodeId != null) out.nodeId = ok.nodeId
    return out
}

// Whether the hub's Z-Wave node list carries this node number.
private boolean _zwNodeListed(List nodes, String nodeId) {
    String want = (nodeId as Integer).toString()
    return nodes.any { n -> n instanceof Map && n.nodeId?.toString() == want }
}

// Refuses, before anything is sent, when the Z-Wave details cannot be read, when the hub runs another stack
// than `stack` ("legacy" or "js", the stack the action needs; null for either), or when the hub does not list
// nodeId. Null when the call may go ahead.
private Map _zwPreCheck(String act, String nodeId, String stack) {
    def d = _radioGetSafe("/hub/zwaveDetails/json")
    if (!(d instanceof Map) || d.error || !(d.zwaveJS instanceof Boolean) || (nodeId && !(d.nodes instanceof List))) {
        return [success: false, action: act, error: "Could not read the hub's Z-Wave stack and node list, so nothing was sent${d instanceof Map && d.error ? ': ' + d.error : ''}",
                note: "Try again; hub_get_radio_details(radio='zwave') shows whether the radio answers."]
    }
    if (stack == "js" && d.zwaveJS == false) {
        return [success: false, action: act, error: "${act} needs the Z-Wave JS stack; this hub runs the legacy stack.",
                note: "Nothing was sent. On the legacy stack action='node_rediscover' re-reads a node; hub_set_zwave(zwaveJs=true) switches the hub to Z-Wave JS (it reboots)."]
    }
    if (stack == "legacy" && d.zwaveJS == true) {
        return [success: false, action: act, error: "${act} needs the legacy Z-Wave stack; this hub runs Z-Wave JS.",
                note: "Nothing was sent. ${act == 'refresh_stats' || act == 'failed_node_check' ? "Read each node's state with hub_get_radio_details(radio='zwave', nodeId=N) (nodeState)." : act == 'node_ping' ? "Use action='node_refresh' with the same nodeId." : "action='node_refresh' or 'reinterview' re-reads a node on Z-Wave JS."}"]
    }
    if (nodeId && !_zwNodeListed(d.nodes as List, nodeId)) {
        return [success: false, action: act, nodeId: nodeId, error: _zwNodeMissing(d, nodeId),
                note: "Nothing was sent. Read the node numbers from hub_get_radio_details(radio='zwave')."]
    }
    return null
}

// Why the hub's node list lacks a node: the radio is off or Z-Wave JS is still starting (both list no nodes), or it is not on this hub.
private String _zwNodeMissing(Map d, String nodeId) {
    return { wrapped ->
        d.enabled == false ? "Z-Wave node ${nodeId} is not listed: Z-Wave is turned off on this hub (enabled is false), so zwaveData.nodes is empty." :
            d.zwaveJS == true && d.zwaveJSReady == false ? "Z-Wave node ${nodeId} is not listed: Z-Wave JS is still starting (zwaveJSReady is false), so zwaveData.nodes is empty until it is ready." :
            "Z-Wave node ${nodeId} is not on this hub: zwaveData.nodes does not list it."
    }.call(null).toString()
}

// An argument echoed in an error: cut to 40 characters, and text quoted so 'true' reads as text.
private String _radioEcho(v, boolean quote = v instanceof CharSequence) {
    String s = "${v}"
    if (s.length() > 40) s = s.take(40) + "\u2026"
    return quote ? "'${s}'" : s
}

private String _radioReason(resp) {
    if (resp == null) return "the hub returned nothing"
    if (resp instanceof Map) return (resp.message ?: resp.error ?: "no reason given").toString()
    return resp.toString().take(200)
}

// confirm as a JSON boolean: the text "false" would otherwise count as a yes.
private Boolean _confirmFlag(v) {
    if (v == null || v instanceof Boolean) return v as Boolean
    throw new IllegalArgumentException("confirm must be true or false (got ${_radioEcho(v)}): send the JSON boolean, not text or a number.")
}

// Saves a finished Z-Wave local backup to File Manager (the UI only offers it as a browser download).
private Map _zwaveBackupDownload(String jobId) {
    String name = "zwave-backup-${jobId.replaceAll(/[^A-Za-z0-9_.-]/, '_')}.tar.gz"
    try {
        def got = hubInternalBytes("GET", "/hub/zwave/localBackup/download/${URLEncoder.encode(jobId, 'UTF-8')}")
        byte[] bytes = got.bytes
        if (!bytes || bytes.length == 0) {
            return [success: false, action: "local_backup_download", error: "The hub returned no backup data for job ${jobId}${got.error ? ': ' + got.error : '.'}",
                    note: "The job must have finished (stage DONE in hub_get_radio_details(backupJobId=...))."]
        }
        if (!_isGzip(bytes)) {
            return [success: false, action: "local_backup_download", error: "The hub did not return a backup archive for job ${jobId}: ${_bytesPreview(bytes)}",
                    note: "Nothing was saved. The job must have finished (stage DONE in hub_get_radio_details(backupJobId=...))."]
        }
        uploadHubFile(name, bytes)
        return [success: true, action: "local_backup_download", jobId: jobId, fileName: name, sizeBytes: bytes.length,
                message: "Z-Wave backup saved to File Manager as ${name}.",
                note: "Download it from http://<HUB_IP>/local/${name} and keep a copy off the hub. It holds the Z-Wave network security keys and anyone who can read File Manager can fetch it, so delete it with hub_delete_file once copied."]
    } catch (IllegalArgumentException iae) {
        throw iae
    } catch (Exception e) {
        mcpLogError("hub-admin", "Z-Wave backup download failed", e)
        return [success: false, action: "local_backup_download", error: "Could not save the Z-Wave backup: ${e.message}"]
    }
}

// Uploads a Z-Wave backup from a URL for inspection; the hub answers with an importId whose job
// reaches READY with a report (which keys it still needs) before a restore.
private Map _zwaveBackupImport(String url) {
    _requireBackupUrl(url, "backupUrl")
    def got = _fetchCappedBackup(url, 8L * 1024 * 1024)
    if (got.error) {
        return [success: false, action: "local_backup_import", error: "backupUrl: ${got.error}",
                note: "Import it from Settings > Z-Wave Details > Z-Wave local backup in the Hubitat web UI. Nothing was imported."]
    }
    byte[] bytes = got.bytes
    def segs = url.replaceFirst(/(?i)^https?:\/\/[^\/]*/, "").replaceFirst(/[?#].*$/, "").tokenize("/")
    // A gzip or zip archive is named by its content (a download link's name, such as get.php, would be
    // refused); anything else keeps the link's name and the hub's upload checks it.
    String fileName = _isGzip(bytes) ? "zwave-backup.tar.gz" : (bytes.length > 1 && bytes[0] == 0x50 && bytes[1] == 0x4B) ? "zwave-backup.zip"
        : (segs && segs[-1].contains(".")) ? segs[-1] : "zwave-backup.bin"
    try {
        def up = _postMultipartBackup("/hub/zwave/localBackup/upload", "uploadFile", fileName, bytes)
        if (!(up instanceof Map) || up.success != true) {
            return [success: false, action: "local_backup_import", error: "The hub rejected the upload: ${(up instanceof Map) ? (up.message ?: 'no reason given') : up}"]
        }
        if (!up.importId) {
            return [success: false, action: "local_backup_import", error: "The hub accepted the upload but returned no importId, so it cannot be inspected or restored.",
                    note: "Check Settings > Z-Wave Details > Z-Wave local backup in the Hubitat web UI before uploading it again."]
        }
        return [success: true, action: "local_backup_import", importId: up.importId,
                message: "Backup uploaded for inspection.",
                note: "Poll hub_get_radio_details(backupJobId='${up.importId}') until stage is READY and read its report. Supply any missing keys with action='local_backup_keys', then restore with hub_call_destructive_ops(target='zwave', action='local_backup_restore', importId='${up.importId}')."]
    } catch (Exception e) {
        mcpLogError("hub-admin", "Z-Wave backup import failed", e)
        return [success: false, action: "local_backup_import", error: "Upload failed: ${e.message}"]
    }
}

// The UI accepts keys with a 0x prefix or stray whitespace and sends bare hex.
private Map _zwNormalizeKeys(Map keys) {
    return keys.collectEntries { k, v -> [(k.toString()): (v == null ? "" : v.toString().trim().replaceFirst(/(?i)^0x/, ""))] }
}

// hub_call_zigbee: non-idempotent Zigbee operations (radio reboot, network rebuild, trust center key clear, pairing).
def toolCallZigbee(args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        def action = args.action?.toString()
        String valid = "radio_reboot, rebuild_network, clear_trust_center_keys, pairing_start, pairing_status, pairing_stop. For a channel scan use hub_get_radio_details(includeChannelScan=true)."
        if (!action) throw new IllegalArgumentException("action is required. Valid: ${valid}")
        if (args.pairingMode != null && action != "pairing_start") throw new IllegalArgumentException("pairingMode applies only to pairing_start.")
        String mode = (args.pairingMode ?: "REGULAR").toString().trim()
        // The mode is a path segment. The hub ignores a mode it does not have, so pairing_start reads the join state after.
        if (!(mode ==~ /[A-Z0-9_]{1,20}/)) throw new IllegalArgumentException("pairingMode must be REGULAR, STRICT_Z3, KEYS_IN_CLEAR or IRIS_V1, got ${_radioEcho(args.pairingMode)}.")
        // The hub's pairing page asks before starting either of these modes.
        if (action == "pairing_start" && mode != "REGULAR" && mode != "IRIS_V1" && _confirmFlag(args.confirm) != true) {
            throw new IllegalArgumentException("pairingMode ${mode} needs confirm=true: the hub's pairing page asks first, since it changes how devices join (KEYS_IN_CLEAR sends the network key unencrypted).")
        }
        try {
            def resp
            if (!(action in ["radio_reboot", "rebuild_network", "clear_trust_center_keys", "pairing_start", "pairing_status", "pairing_stop"])) {
                throw new IllegalArgumentException("Unknown action ${_radioEcho(action)}. Valid: ${valid}")
            }
            if (action == "clear_trust_center_keys") requireDestructiveConfirm(_confirmFlag(args.confirm))
            if (action == "pairing_stop") {
                // The route stops any join, Z-Wave inclusion too; the hub's page counts only status "success".
                resp = _radioGet("/hub/stopJoin")
                if (!(resp instanceof Map) || resp.status != "success") {
                    return [success: false, action: action, error: "The hub did not stop pairing: ${_radioReason(resp)}",
                            note: "Call pairing_stop again; hub_get_radio_details(radio='zigbee') shows the radio state.", response: resp]
                }
                return [success: true, action: action, message: "Pairing stopped.", response: resp]
            }
            if (action == "pairing_status") {
                // Read-only: the hub's join state, without opening pairing.
                resp = _radioGet("/hub/getZigbeeJoinModeStatus")
                if (!(resp instanceof Map) || _radioRefused(resp) || !(resp.joining instanceof Boolean)) {
                    return [success: false, action: action, error: "The hub did not answer with the pairing state: ${_radioReason(resp)}",
                            note: "Check hub_get_radio_details(radio='zigbee').", response: resp]
                }
                return [success: true, action: action] + resp +
                    [note: "joining says whether pairing is open; deviceMap lists the devices added and initMap the ones still being set up. End pairing with action='pairing_stop'."]
            }
            // The hub's Zigbee page offers reboot and rebuild only while it sets showReboot / showRebuild.
            Map pre = _preRead("/hub/zigbeeDetails/json")
            def zd = pre.data
            String flag = action == "radio_reboot" ? "showReboot" : action == "rebuild_network" ? "showRebuild" : null
            String why = !(zd instanceof Map) ? "the Zigbee details could not be read${pre.error ? ' (' + pre.error + ')' : ''}" :
                zd.enabled != true ? "Zigbee is disabled" : flag && zd.get(flag) != true ? "the hub does not offer it now (${flag} is ${zd.get(flag)})" : null
            if (why) {
                return [success: false, action: action, error: "${action} not sent: ${why}.",
                        note: "Nothing was sent. hub_get_radio_details(radio='zigbee') shows enabled, showReboot and showRebuild."]
            }
            switch (action) {
                case "radio_reboot":
                    // Vue uses plain GET fetch for these Zigbee ops. The hub answers "done", as for a rebuild.
                    resp = _radioGet("/hub/rebootZigbeeRadio")
                    if (resp?.toString()?.trim() != "done") {
                        return [success: false, action: action, error: "The hub did not reboot the Zigbee radio: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='zigbee') before trying again.", response: resp]
                    }
                    return [success: true, action: action, message: "Zigbee radio reboot requested.",
                            note: "Verify with hub_get_radio_details(radio='zigbee', includeStatus=true).", response: resp]
                case "pairing_start":
                    // One GET starts pairing and keeps it open; the hub's page repeats it every second. Its first answer
                    // can take up to 30 seconds while the hub prepares the network.
                    resp = _radioGet("/hub/searchZigbeeDevices/${mode}", null, 45)
                    if (!(resp instanceof Map) || _radioRefused(resp) || !(resp.deviceMap instanceof Map)) {
                        return [success: false, action: action, pairingMode: mode, error: "The hub did not answer with the pairing state: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='zigbee'); stop any pairing with action='pairing_stop'.", response: resp]
                    }
                    def join = _radioGetSafe("/hub/getZigbeeJoinModeStatus")
                    if (!(join instanceof Map) || !(join.joining instanceof Boolean)) {
                        return [success: false, action: action, pairingMode: mode, outcome: "unknown",
                                error: "The hub took the pairing request, but its join state could not be read: ${_radioReason(join)}",
                                note: "Pairing may be open: check it with action='pairing_status', or end it with action='pairing_stop'."]
                    }
                    if (join.joining != true) {
                        return [success: false, action: action, pairingMode: mode, joining: false,
                                error: "The hub did not start pairing: it reads joining false after the request.",
                                note: mode == "REGULAR" ? "Nothing is joining. Check that Zigbee is enabled and ready in hub_get_radio_details(radio='zigbee')." :
                                    "Nothing is joining. pairingMode ${mode} may not be a mode this hub has; REGULAR is the hub page's default."]
                    }
                    return [success: true, action: action, pairingMode: mode] + join +
                        [note: "Pairing stays open until the hub ends it or action='pairing_stop'. pairing_status shows joining and elapsed (deviceMap lists the devices added, initMap the ones still being set up); send pairing_start again if it closed."]
                case "rebuild_network":
                    // The hub answers "done" when it starts the rebuild, and text such as "cannot rebuild network" when it does not.
                    resp = _radioGet("/hub/rebuildZigbeeNetwork")
                    if (resp?.toString()?.trim() != "done") {
                        return [success: false, action: action, error: "The hub did not start the Zigbee rebuild: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='zigbee') before trying again.", response: resp]
                    }
                    return [success: true, action: action, message: "Zigbee network rebuild started.",
                            warning: "Rebuilding takes time; Zigbee devices may be briefly unresponsive.", response: resp]
                case "clear_trust_center_keys":
                    // The hub's own web UI never calls this endpoint; it answers the plain text "done".
                    resp = _radioGet("/hub/clearZigbeeTrustCenterKeys")
                    if (resp?.toString()?.trim() != "done") {
                        return [success: false, action: action, error: "The hub did not confirm the trust center key clear: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='zigbee') and that Zigbee devices still report before trying again.", response: resp]
                    }
                    return [success: true, action: action, message: "Zigbee trust center key clear requested.",
                            warning: "This changes the Zigbee radio's security state. Check that Zigbee devices still report: hub_get_radio_details(radio='zigbee') zigbeeData.devices.", response: resp]
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_call_zigbee action '${action}' failed", e)
            // pairing_status only reads. For the writes the pre-read never throws, so no answer is the write's own and it may have landed.
            if (_radioTimedOut(e)) {
                if (action == "pairing_status") {
                    return [success: false, action: action, error: "The hub's join state could not be read in time.", note: "Call pairing_status again."]
                }
                Map unknown = _radioNoAnswer("Zigbee ${action}", "zigbee") + [action: action]
                if (action == "pairing_start") unknown.note += " Pairing may be open: end it with action='pairing_stop'."
                return unknown
            }
            return [success: false, action: action, error: "Zigbee action '${action}' failed: ${_radioFault(e)}", note: "Check that the Zigbee radio is enabled (hub_get_radio_details(radio='zigbee'))."]
        }
    }.call(null)
}

// hub_call_matter: non-idempotent Matter operations (enable/disable, pair a device by setup
// code with the network credentials the hub requires, cancel a pairing, open a
// pairing/share window for a commissioned node, reinstall the Matter software, unpair a device),
// and the Thread page's actions, prefixed thread_, since Matter devices are what use the Thread network.
def toolCallMatter(args) {
    // A closure carries its call sites in its own class, off the server class's constant pool.
    return { wrapped ->
        def action = args.action?.toString()
        if (action?.startsWith("thread_")) return _matterThread(args, action)
        if (!action) throw new IllegalArgumentException("action is required. Valid: ${_matterActions()}.")
        def threadArg = ["channel", "ipAddress"].find { args.containsKey(it) }
        if (threadArg) throw new IllegalArgumentException("${threadArg} does not apply to action ${_radioEcho(action)}: it is for the thread_ actions. Nothing was changed.")
        // nodeId 0 is a value, not a missing one. The hub's pages send the id the hub gave; they take the same shape `pair` returns.
        String matterNode = args.nodeId == null ? null : args.nodeId.toString().trim()
        if (matterNode == "") matterNode = null
        if (matterNode != null && action in ["cancel_pair", "open_pairing_window"] && !(matterNode ==~ /[0-9A-Za-z_-]{1,40}/)) {
            throw new IllegalArgumentException("nodeId must be the Matter node id the hub reports (letters, digits, - or _), got ${_radioEcho(args.nodeId)}.")
        }
        try {
            def resp
            switch (action) {
                case "enable":
                case "disable":
                    boolean enable = (action == "enable")
                    if (!enable) requireDestructiveConfirm(_confirmFlag(args.confirm))
                    resp = _radioGet("/hub/matter/enable/${enable}")
                    def done = _radioChecked([success: true, action: action,
                            message: "Matter ${enable ? 'enable' : 'disable'} requested.", response: resp], "matter")
                    if (done.success != true) return done
                    // The hub says itself whether a reboot is needed. Its page reads the setting from enabledByPreference;
                    // enabled is the running state, which waits for that reboot.
                    def after = _radioGetSafe("/hub/matterDetails/json")
                    if (after instanceof Map && !after.error) {
                        done.rebootRequired = after.rebootRequired
                        done.enabled = after.enabled
                        def setting = after.enabledByPreference instanceof Boolean ? after.enabledByPreference : after.enabled
                        if (setting != enable && after.rebootRequired != true) {
                            done.remove("message")
                            return done + [success: false, enabledByPreference: after.enabledByPreference,
                                    error: "The hub accepted the request but Matter still reads ${setting ? 'enabled' : 'disabled'}.",
                                    note: "Nothing changed. hub_get_radio_details(radio='matter') shows enabledByPreference, enabled and available."]
                        }
                        if (after.rebootRequired == true) done.note = "The hub reports rebootRequired: reboot with hub_reboot when ready."
                    } else {
                        done.note = "The hub accepted the request, but the Matter details could not be read back: read enabled and rebootRequired in hub_get_radio_details(radio='matter')."
                    }
                    return done
                case "pair":
                    if (!args.setupCode) throw new IllegalArgumentException("pair requires setupCode (the 11- or 21-digit Matter setup code, or the MT: QR payload).")
                    if (args.wifiPassword != null && args.wifiSsid == null) throw new IllegalArgumentException("wifiPassword needs wifiSsid.")
                    // The hub's pairing page always sends Wi-Fi credentials; Thread devices ignore them. Like the UI,
                    // default to the hub's selected network, with the password placeholder (the hub reads
                    // it as "use the stored password") only when that network is the stored one.
                    String ssid = args.wifiSsid?.toString()
                    String password = args.wifiPassword?.toString()
                    if (password == null) {
                        def creds = _radioGetSafe("/hub/matter/wifiCredentials")
                        if (!(creds instanceof Map) || creds.error) {
                            return [success: false, action: action, error: "Could not read the hub's Wi-Fi network for pairing: ${(creds instanceof Map) ? creds.error : creds}",
                                    note: "Retry, or pass wifiSsid and wifiPassword. Nothing was paired."]
                        }
                        if (ssid == null) ssid = (creds.selectedSsid ?: creds.storedSsid ?: "").toString()
                        if (ssid && !(creds.hasStoredPassword == true && ssid == creds.storedSsid)) {
                            throw new IllegalArgumentException("pair on network '${ssid}' needs wifiPassword: the hub stores a password only for '${creds.storedSsid ?: 'no network'}'. Pass wifiSsid='${ssid}' with wifiPassword (\"\" for an open network).")
                        }
                        password = ssid ? (creds.passwordPlaceholder ?: "") : ""
                    }
                    resp = _radioPost("/hub/matter/pairWithNetworkCredentials",
                        groovy.json.JsonOutput.toJson([setupCode: args.setupCode.toString().trim(), ssid: ssid ?: "", password: password ?: ""]))
                    return _matterPairAnswer(resp, action, ssid ?: null)
                case "cancel_pair":
                    if (matterNode == null) throw new IllegalArgumentException("cancel_pair requires nodeId (the nodeId pair returned).")
                    resp = _radioGet("/hub/matter/cancelPair", [nodeId: matterNode])
                    if (_radioRefused(resp)) return [success: false, action: action, nodeId: matterNode, error: "The hub did not cancel the pairing: ${_radioReason(resp)}", response: resp]
                    return [success: true, action: action, nodeId: matterNode, message: "Matter pairing cancel requested.", response: resp]
                case "open_pairing_window":
                    if (matterNode == null) throw new IllegalArgumentException("open_pairing_window requires nodeId (the commissioned Matter node to share).")
                    resp = _radioGet("/hub/matter/openPairingWindow", [node: matterNode])
                    return _radioChecked([success: true, action: action, nodeId: matterNode,
                            message: "Matter pairing/share window requested.",
                            note: "The response carries the setup code for sharing this device to another fabric.", response: resp], "matter")
                case "reinstall":
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    resp = _radioGet("/hub/matter/reinstall")
                    if (_radioRefused(resp, true)) {
                        return [success: false, action: action, error: "The hub could not start the Matter installation: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='matter'): installInProgress shows an installation already running.", response: resp]
                    }
                    return [success: true, action: action, message: "Matter reinstall started.",
                            note: "Poll hub_get_radio_details(radio='matter') until installInProgress is false (about 10 to 20 seconds).", response: resp]
                case "unpair":
                    String deviceId = args.deviceId?.toString()?.trim()
                    if (!deviceId) throw new IllegalArgumentException("unpair requires deviceId (the Hubitat device id of the Matter device, from hub_get_radio_details(radio='matter')).")
                    requireDestructiveConfirm(_confirmFlag(args.confirm))
                    _requireDeviceToolAccess(deviceId)
                    // The hub answers 200 with an empty body for any id, so the id is checked against its Matter device list first.
                    def fabric = _radioGetSafe("/hub/matterDetails/json")
                    if (!(fabric instanceof Map) || fabric.containsKey("error")) {
                        return [success: false, action: action, deviceId: deviceId, error: "The hub's Matter device list could not be read; nothing was unpaired.",
                                note: "Check that Matter is enabled in hub_get_radio_details(radio='matter'), then retry."]
                    }
                    // With Matter off the details read enabled:false and carry no devices key at all.
                    if (fabric.enabled == false || (fabric.enabled != true && !fabric.containsKey("devices"))) {
                        return [success: false, action: action, deviceId: deviceId, error: "Matter is disabled on this hub; nothing was unpaired.",
                                note: "hub_get_radio_details(radio='matter') shows the Matter state."]
                    }
                    def entry = fabric.devices instanceof List ? fabric.devices.find { it instanceof Map && it.id?.toString() == deviceId } : null
                    if (entry != null && entry.nodeId == null) {
                        return [success: false, action: action, deviceId: deviceId, error: "The hub lists no Matter node for device ${deviceId}; nothing was unpaired.",
                                note: "hub_get_radio_details(radio='matter') matterData.devices shows the device without a nodeId."]
                    }
                    if (entry == null) {
                        return [success: false, action: action, deviceId: deviceId, error: "Device ${deviceId} is not a Matter device on this hub; nothing was unpaired.",
                                note: "deviceId is the device's `id` in hub_get_radio_details(radio='matter') matterData.devices, not its nodeId."]
                    }
                    // The route's deviceId parameter takes the Matter node id, as the device list gives it.
                    String node = entry.nodeId.toString()
                    resp = _radioGet("/hub/matter/unpair", [deviceId: node])
                    if (_radioRefused(resp)) {
                        return [success: false, action: action, deviceId: deviceId, nodeId: node, error: "The hub did not unpair device ${deviceId}: ${_radioReason(resp)}",
                                note: "Check hub_get_radio_details(radio='matter') before repeating it.", response: resp]
                    }
                    // The hub answers with an empty body, so its device list says whether the node left. It drops the
                    // node a moment after answering, so the list is read up to 10 times, 500 ms apart.
                    def after = null
                    for (int read = 0; read < 10; read++) {
                        if (read > 0) pauseExecution(500)
                        after = _radioGetSafe("/hub/matterDetails/json")
                        if (after instanceof Map && !after.error && after.devices instanceof List && !after.devices.any { it instanceof Map && it.nodeId?.toString() == node }) break
                    }
                    if (!(after instanceof Map) || after.error || !(after.devices instanceof List)) {
                        return [success: false, action: action, deviceId: deviceId, nodeId: node, outcome: "unknown",
                                error: "The hub answered, but its Matter device list could not be read back${after instanceof Map && after.error ? ': ' + after.error : '.'}",
                                note: "Read hub_get_radio_details(radio='matter') before repeating it."]
                    }
                    if (after.devices.any { it instanceof Map && it.nodeId?.toString() == node }) {
                        return [success: false, action: action, deviceId: deviceId, nodeId: node,
                                error: "The hub answered, but node ${node} is still listed in its Matter devices.",
                                note: "Read hub_get_radio_details(radio='matter') again before repeating it: the device may still be leaving."]
                    }
                    return [success: true, action: action, deviceId: deviceId, nodeId: node, message: "Matter node ${node} unpaired: the hub no longer lists it.",
                            note: "The Hubitat device ${deviceId} stays behind; remove it with hub_delete_device."]
                default:
                    throw new IllegalArgumentException("Unknown action ${_radioEcho(action)}. Valid: ${_matterActions()}.")
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_call_matter action '${action}' failed", e)
            // The pre-reads never throw, so no answer is the write's own and it may have landed.
            if (action in ["unpair", "reinstall"] && _radioTimedOut(e)) return _radioNoAnswer("Matter ${action}", "matter") + [action: action]
            return [success: false, action: action, error: "Matter action '${action}' failed: ${_radioFault(e)}",
                    note: "hub_get_radio_details(radio='matter') shows whether the hub offers Matter (matterData.available) and its state."]
        }
    }.call(null)
}

private String _matterActions() {
    "enable, disable, pair, cancel_pair, open_pairing_window, reinstall, unpair, thread_enable, thread_disable, thread_set_channel, " +
        "thread_network_create, thread_network_join, thread_network_detach, thread_log_snapshot, thread_discover_border_routers, thread_stop_discovery"
}

// hub_call_matter's thread_ actions: the hub's Thread page. The hub itself checks the channel range and whether
// Thread is on, refusing with HTTP 200 {success:false, error}, so those checks are not repeated here.
// Captured live: create, channel, detach and reset answer the Thread details map with success:true; join answers
// {success, exporterHubUid, exporterModel, exporterSerial, threadState, otbrAttached, status}. A reply that is not
// a Map counts as a refusal, and a success means accepted.
private Map _matterThread(args, String action) {
    // A closure carries its constants in its own class, off the server class's constant pool.
    return { wrapped ->
        String op = action.substring(7)
        // The arguments each action takes besides action; any other key is refused before a hub call.
        Map takes = [thread_enable: [], thread_disable: ["confirm"], thread_set_channel: ["channel"], thread_network_create: ["channel"],
                     thread_network_join: ["ipAddress"], thread_network_detach: ["confirm"], thread_log_snapshot: [],
                     thread_discover_border_routers: [], thread_stop_discovery: []]
        if (!(action in takes.keySet())) throw new IllegalArgumentException("Unknown action ${_radioEcho(action)}. Valid: ${_matterActions()}.")
        def extra = args.keySet().collect { it.toString() }.findAll { !(it in takes[action]) && it != "action" && it != "bestPracticeKey" && !it.startsWith("__") }
        if (extra) throw new IllegalArgumentException("${extra.sort().join(', ')} ${extra.size() == 1 ? 'does' : 'do'} not apply to action '${action}'. Nothing was changed. Valid: ${(['action'] + takes[action]).join(', ')}.")
        Integer channel = null
        if (op == "set_channel") {
            if (args.channel == null) throw new IllegalArgumentException("${action} requires channel (the Thread channel, 11 to 26).")
            channel = _zwIntArg(args.channel, "channel")
        } else if (op == "network_create" && args.channel != null) {
            channel = _zwIntArg(args.channel, "channel")
        }
        String ip = null
        if (op == "network_join") {
            ip = args.ipAddress?.toString()?.trim()
            if (!ip) throw new IllegalArgumentException("${action} requires ipAddress (a border router's ipAddress from action='thread_discover_border_routers').")
        }
        if (op in ["disable", "network_detach"]) requireDestructiveConfirm(_confirmFlag(args.confirm))

        try {
            def resp
            switch (op) {
                case "enable":
                case "disable":
                    boolean enable = (op == "enable")
                    resp = _radioGet("/hub/thread/enable/${enable}")
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    def details = _radioGetSafe("/hub/threadDetails/json")
                    def readBack = (details instanceof Map && !details.containsKey("error")) ? details : null
                    String rcpNote = (readBack?.threadRcpDetected == false) ? " The hub reports no Thread radio (threadRcpDetected is false)." : ""
                    if (readBack == null) {
                        return [success: true, action: action, message: "Thread ${op} requested.", response: _threadMasked(resp),
                                note: "The hub accepted the request, but its Thread state could not be read back: check hub_get_radio_details(radio='thread')."]
                    }
                    if (readBack.enabled != enable) {
                        return [success: false, action: action, enabled: readBack.enabled, status: readBack.status, response: _threadMasked(resp),
                                error: "The hub accepted the request but Thread still reads ${readBack.enabled ? 'enabled' : 'disabled'}.",
                                note: "Check hub_get_radio_details(radio='thread').${rcpNote}"]
                    }
                    def out = [success: true, action: action, enabled: readBack.enabled, status: readBack.status,
                               message: "Thread ${enable ? 'enabled' : 'disabled'}.", response: _threadMasked(resp)]
                    if (rcpNote) out.note = rcpNote.trim()
                    return out
                case "set_channel":
                    resp = _radioPost("/hub/thread/channel", groovy.json.JsonOutput.toJson([channel: channel]))
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    def moved = [success: true, action: action, channel: channel,
                            message: "Thread channel change to ${channel} accepted by the hub.",
                            note: "Confirm it in hub_get_radio_details(radio='thread'): threadChannelChangeInProgress and threadChannelChangeRemainingMs show the pending move, threadChannel the result.", response: _threadMasked(resp)]
                    if (resp.threadChannelChangeDelayMs != null) moved.threadChannelChangeDelayMs = resp.threadChannelChangeDelayMs
                    return moved
                case "network_create":
                case "network_join":
                    boolean create = (op == "network_create")
                    if (create) {
                        // The hub's Thread page shows Create only while Thread is enabled with no network dataset, and
                        // enables it only while the border router runs (otbrRunning), which needs a Thread radio.
                        resp = _threadPreCheck(action) { td -> td.threadRcpDetected == false ? "this hub has no Thread radio (threadRcpDetected is false)" :
                            td.enabled != true ? "Thread is disabled (enable it with action='thread_enable')" :
                            td.borderRouterDatasetConfigured == true ?
                            "this hub already has a Thread network (borderRouterDatasetConfigured is true${td.threadChannel != null ? ', channel ' + td.threadChannel : ''})" :
                            td.otbrRunning != true ? "the border router is not running (otbrRunning is ${td.otbrRunning}, status ${_radioEcho(td.status)})" : null }
                        if (resp) return resp
                    }
                    resp = create ? _radioGet("/hub/thread/network/create", channel != null ? [channel: channel] : null) :
                                    _radioPost("/hub/thread/network/import", groovy.json.JsonOutput.toJson([ipAddress: ip]))
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    def attached = (resp instanceof Map) ? resp.otbrAttached : null
                    def out = [success: true, action: action, otbrAttached: attached,
                               message: create ? "Thread network create accepted by the hub." : "Thread network import from ${ip} accepted by the hub.", response: _threadMasked(resp)]
                    out.note = (attached == true) ? "The hub reports the border router attached; confirm the network in hub_get_radio_details(radio='thread')." :
                        "The border router is still attaching: poll hub_get_radio_details(radio='thread') until otbrAttached is true."
                    return out
                case "network_detach":
                    // The hub's Thread page offers Detach only for a configured network and shows Reset in its
                    // place while threadNetworkResetWarningRequired is set.
                    resp = _threadPreCheck(action) { td -> td.borderRouterDatasetConfigured != true ? "this hub has no Thread network to detach (borderRouterDatasetConfigured is false)" :
                        td.threadNetworkResetWarningRequired == true ? "the hub offers only a reset here (threadNetworkResetWarningRequired is true). Reset will create a new Thread network: existing Thread devices must be factory reset and added again. That reset is hub_call_destructive_ops(target='thread', action='reset')" : null }
                    if (resp) return resp
                    resp = _radioPost("/hub/thread/network/detach", "{}")
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    return [success: true, action: action, message: "Thread network detach accepted by the hub.",
                            note: "Confirm it in hub_get_radio_details(radio='thread'). Once detached, Thread devices on that network cannot reach this hub until it joins or creates a network.", response: _threadMasked(resp)]
                case "log_snapshot":
                    resp = _radioGet("/hub/thread/createLogSnapshot")
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    return [success: true, action: action, message: "Thread log snapshot accepted by the hub.",
                            note: "Confirm the Thread state in hub_get_radio_details(radio='thread').", response: _threadMasked(resp)]
                case "discover_border_routers":
                    resp = _radioGet("/hub/thread/borderRouters/json")
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    return [success: true, action: action] + _threadMasked(resp) + [
                            note: "Discovery keeps running after this call: call again, or read hub_get_radio_details(radio='thread'), for later results. Pass a router's ipAddress to action='thread_network_join'."]
                case "stop_discovery":
                    resp = _radioGet("/hub/thread/borderRouters/stop")
                    if (_threadRefused(resp)) return _threadRefusal(action, resp)
                    return [success: true, action: action] + _threadMasked(resp) + [message: "Border-router discovery stop accepted by the hub."]
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_call_matter action '${action}' failed", e)
            Integer st = _httpStatusOf(e)
            return [success: false, action: action, error: "Thread action '${action}' failed: ${_radioFault(e)}",
                    note: "${st != null ? "The hub answered HTTP ${st}: read" : 'The outcome is unknown: read'} hub_get_radio_details(radio='thread') before repeating it; threadRcpDetected there says whether the hub has a Thread radio."]
        }
    }.call(null)
}

// Reads the Thread details before a write; the check returns why the hub's page would not offer the action, or null.
private Map _threadPreCheck(String action, Closure check) {
    Map pre = _preRead("/hub/threadDetails/json")
    def td = pre.data
    String why = !(td instanceof Map) ? "the Thread details could not be read${pre.error ? ' (' + pre.error + ')' : ''}" : check(td)
    if (!why) return null
    return [success: false, action: action, error: "${action} not sent: ${why}.",
            note: "Nothing was sent. hub_get_radio_details(radio='thread') shows the Thread network state."]
}

// A Thread write the hub did not accept: a refusal, or a reply that is not a Map (none, text, a page).
private boolean _threadRefused(resp) { !(resp instanceof Map) || _radioRefused(resp) }

// A reply that is not JSON (text, or a POST's _unparseable map) is passed on like the other radio routes do.
private Map _threadRefusal(String action, resp, String subject = action) {
    return [success: false, action: action, response: resp instanceof Map ? _threadMasked(resp) : resp,
            error: resp == null ? "The hub returned no answer to ${subject}." : "The hub refused ${subject}: ${_radioReason(resp)}",
            note: "Read the Thread state with hub_get_radio_details(radio='thread') before repeating it; see hub_get_tool_guide(section='hub_admin_write_radios')."]
}

// A pre-check read before a destructive call: [data: answer], or [error: reason] on a fault, which reads
// as "could not be read, nothing was changed", not as the destructive call's unknown outcome.
// The path guard (IllegalStateException) is a coding bug, so it is rethrown, not reported as a hub fault.
private Map _preRead(String path) {
    try { return [data: _radioGet(path)] }
    catch (IllegalStateException guardErr) { throw guardErr }
    catch (Exception e) {
        String why = _radioFault(e)
        mcpLog("warn", "hub-admin", "Pre-check read of ${path} failed: ${why}")
        return [error: why]
    }
}

// hub_call_destructive_ops: the confirm-gated destructive tool. Each action calls its endpoint as the
// hub's own page does and reads the answer at least as strictly as that page does. Arguments are
// checked first (no hub call), then confirm and the backup, then the hub.
def toolCallDestructiveOps(args) {
    // A closure carries its constants in its own class, off the server class's constant pool.
    return { wrapped ->
        // action: [targets, required arguments, optional arguments]
        Map actions = [
            reset: [["zwave", "zigbee", "matter", "thread"]],
            device_firmware_start: [["zwave"], ["nodeId", "fileName"], ["targetIndex"]],
            device_firmware_start_available: [["zwave"], ["nodeId", "updateId"]],
            device_firmware_batch_start: [["zwave"], ["nodeId", "batch", "fileName"], ["targetIndex"]],
            device_firmware_batch_start_available: [["zwave"], ["nodeId", "batch", "updateId"]],
            device_firmware_batch_abort: [["zwave"]],
            device_firmware_abort: [["zwave"], ["nodeId"]],
            local_backup_restore: [["zwave"], ["importId"]],
            zwave_chip_firmware: [["zwave"]],
            zigbee_firmware: [["zigbee"]],
            disconnect_wifi: [["network"]],
            disconnect_ethernet: [["network"]],
            disable: [["cloud"]],
            enable: [["cloud"]]
        ]
        List targets = ["zwave", "zigbee", "matter", "thread", "network", "cloud"]
        String target = args.target?.toString()
        String action = args.action?.toString()
        if (!(target in targets)) throw new IllegalArgumentException("${target ? "Unknown target ${_radioEcho(target)}" : 'target is required'}. Valid: ${targets.join(', ')}.")
        def forTarget = actions.findAll { k, v -> target in v[0] }.keySet()
        if (!(action in forTarget)) throw new IllegalArgumentException("${action ? "Unknown action ${_radioEcho(action)}" : 'action is required'} for target '${target}'. Valid: ${forTarget.join(', ')}.")
        List spec = actions[action]
        List req = spec.size() > 1 ? spec[1] : []
        List valid = ["target", "action", "confirm"] + req + (spec.size() > 2 ? spec[2] : [])
        def extra = args.keySet().collect { it.toString() }.findAll { !(it in valid) && it != "bestPracticeKey" && !it.startsWith("__") }
        if (extra) throw new IllegalArgumentException("${extra.sort().join(', ')} ${extra.size() == 1 ? 'does' : 'do'} not apply to target '${target}' action '${action}'. Nothing was changed. Valid: ${valid.join(', ')}.")
        def batch = ("batch" in req) ? _zwArgObject(args.batch, "batch", ["nodeIds", "inactivityTimeoutSeconds"]) : [:]
        def missing = req.findAll { it != "batch" && (args[it] == null || args[it].toString().trim() == "") }
        if ("batch" in req && !(batch.nodeIds instanceof List && batch.nodeIds)) missing << "batch.nodeIds"
        if (missing) throw new IllegalArgumentException("${target} ${action} requires ${missing.join(' and ')}. Nothing was changed. See hub_get_tool_guide(section='hub_admin_write_destructive').")
        // Sent as given in the JSON body, so a list or an object would reach the hub unchecked.
        if (args.fileName != null && !(args.fileName instanceof String)) throw new IllegalArgumentException("fileName must be text (a file name from hub_get_radio_details(includeFirmware=true)), got: ${_radioEcho(args.fileName)}. Nothing was changed.")
        if (args.updateId != null && !(args.updateId instanceof String || args.updateId instanceof Number)) {
            throw new IllegalArgumentException("updateId must be text or a number (from hub_get_radio_details(includeFirmware=true, nodeId=N)), got: ${_radioEcho(args.updateId)}. Nothing was changed.")
        }
        Integer node = args.nodeId != null ? _zwNodeNumber(args.nodeId.toString()) : null
        Integer fwTarget = args.targetIndex != null ? _zwIntArg(args.targetIndex, "targetIndex") : 0
        List batchNodes = batch.nodeIds ? batch.nodeIds.collect { _zwNodeNumber(it.toString()) } : null
        Integer inactivity = batch.inactivityTimeoutSeconds != null ? _zwIntArg(batch.inactivityTimeoutSeconds, "batch.inactivityTimeoutSeconds") : 600
        requireDestructiveConfirm(_confirmFlag(args.confirm))

        String guide = "See hub_get_tool_guide(section='hub_admin_write_destructive')."
        Closure refused = { String what, r, String note, String lead = null ->
            String text = r instanceof Map ? (r._unparseable ? r.message?.toString() : null) : r?.toString()
            [success: false, target: target, action: action,
             error: "${lead ?: "The hub did not ${what}"}: ${r != null && !(r instanceof Map) ? "it answered ${text.take(200)}" : _radioReason(r)}",
             note: note, response: r instanceof Map ? r : null]
        }
        // An answer that is neither an acceptance nor a refusal: the hub may have acted, so it is not called a refusal.
        Closure unknown = { String what, r, String read ->
            if (r != null) mcpLog("warn", "hub-admin", "hub_call_destructive_ops ${target}/${action}: unrecognised answer ${(r instanceof Map && r._unparseable ? r.message : r).toString().take(200)}")
            [success: false, target: target, action: action, outcome: "unknown",
             error: "The hub's answer to the ${what} was ${r == null ? 'empty' : 'not recognised'}.",
             note: "The outcome is unknown. Read ${read} before repeating it. ${guide}"]
        }
        String zigbeeStopped = null
        def resp
        try {
            switch (action) {
                case "reset":
                    // The Zigbee and Matter pages offer Reset only while the radio is enabled, and the hub answers
                    // {"success":true} even with the radio off.
                    if (target in ["zigbee", "matter"]) {
                        Map pre = _preRead("/hub/${target}Details/json")
                        if (!(pre.data instanceof Map) || pre.data.enabled != true) {
                            String name = target == "zigbee" ? "Zigbee" : "Matter"
                            String why = pre.data instanceof Map ? "${name} is disabled" : "the ${name} details could not be read${pre.error ? ' (' + pre.error + ')' : ''}"
                            return [success: false, target: target, action: action, error: "Not sent: ${why}. Nothing was changed.",
                                    note: "The hub offers the reset only while the radio is enabled in hub_get_radio_details(radio='${target}')."]
                        }
                    }
                    if (target == "thread") {
                        // The hub's Thread page shows Reset while Thread is enabled and enables the button only while the
                        // border router runs with a network dataset: these two conditions are checked.
                        Map pre = _preRead("/hub/threadDetails/json")
                        def td = pre.data
                        String why = !(td instanceof Map) ? "the Thread details could not be read${pre.error ? ' (' + pre.error + ')' : ''}" :
                            td.otbrRunning != true ? "the Thread border router is not running (otbrRunning is false)" :
                            td.borderRouterDatasetConfigured != true ? "this hub has no Thread network (borderRouterDatasetConfigured is false)" : null
                        if (why) {
                            return [success: false, target: target, action: action, error: "Not sent: ${why}. Nothing was changed.",
                                    note: "hub_get_radio_details(radio='thread') shows the Thread network state."]
                        }
                    }
                    resp = target == "thread" ? _radioPost("/hub/thread/network/reset", "{}") : _radioGet("/hub/${target}/${target == 'zwave' ? 'resetJson' : 'reset'}")
                    // Z-Wave answers a bare true or false, Zigbee and Matter {success}. Thread's success answer was never
                    // captured, so any JSON that is not a refusal counts. Any other answer leaves the outcome unknown.
                    boolean json = resp instanceof Map && !resp._unparseable
                    boolean accepted = target == "thread" ? json && !_radioRefused(resp) : resp == true || (json && resp.success == true)
                    if (!accepted) {
                        if (target == "thread" && json) return [target: target] + _threadRefusal(action, resp, "the Thread network reset")
                        if (resp == false || (json && _radioRefused(resp))) {
                            mcpLog("warn", "hub-admin", "${target} reset via MCP: the hub answered ${resp}")
                            return [success: false, target: target, action: action, error: "The hub reported that the ${target} reset failed${json ? ': ' + _radioReason(resp) : '.'}",
                                    note: "hub_get_radio_details(radio='${target}') shows whether the radio is enabled and which devices are still paired.", response: resp]
                        }
                        return unknown("${target} reset", resp, "hub_get_radio_details(radio='${target}')")
                    }
                    mcpLog("warn", "hub-admin", "DESTRUCTIVE: ${target} reset via MCP")
                    String radioName = [zwave: "Z-Wave", zigbee: "Zigbee", matter: "Matter", thread: "Thread network"][target]
                    return [success: true, target: target, action: action, message: "${radioName} reset accepted by the hub.",
                            warning: target == "thread" ? "The hub replaces its Thread network with a new one: existing Thread devices must be factory reset and added again." :
                                "This is irreversible. Every ${radioName} device on it must be re-paired.",
                            note: "Confirm it in hub_get_radio_details(radio='${target}').",
                            lastBackup: formatTimestamp(state.lastBackupTimestamp), response: target == "thread" ? _threadMasked(resp) : resp]
                case "device_firmware_start":
                case "device_firmware_start_available":
                case "device_firmware_batch_start":
                case "device_firmware_batch_start_available":
                    boolean isBatch = action.contains("batch")
                    Map body = isBatch ? [sourceNodeId: node, nodeIds: batchNodes, inactivityTimeoutSeconds: inactivity] : [nodeId: node]
                    if (args.updateId != null) body.updateId = args.updateId
                    else body += [target: fwTarget, fileName: args.fileName.toString()]
                    String path = "/hub/zwave/deviceFirmware/" + (args.updateId != null ? "startAvailable" : "start") + (isBatch ? "Batch" : "")
                    resp = _radioPost(path, groovy.json.JsonOutput.toJson(body))
                    if (resp == null) return unknown("firmware update start", resp, isBatch ? "hub_get_radio_details(includeStatus=true) status.zwaveFirmwareBatch" : "hub_get_radio_details(includeFirmware=true, nodeId=${node})")
                    if (_radioRefused(resp, true)) return refused("start the firmware update", resp, guide)
                    return [success: true, target: target, action: action, nodeId: node.toString(),
                            message: "Z-Wave device firmware update started.",
                            warning: "Do NOT power-cycle the devices or the hub during the flash; interruption can brick a device.",
                            note: isBatch ? "Follow the run in hub_get_radio_details(includeStatus=true) status.zwaveFirmwareBatch." :
                                "Poll hub_get_radio_details(includeFirmware=true, nodeId=${node}) firmware.node.progress.",
                            response: resp]
                case "device_firmware_abort":
                case "device_firmware_batch_abort":
                    boolean one = action == "device_firmware_abort"
                    resp = _radioPost("/hub/zwave/deviceFirmware/" + (one ? "abort" : "abortBatch"), one ? groovy.json.JsonOutput.toJson([nodeId: node]) : "{}")
                    if (_radioRefused(resp, true)) {
                        if (!one) return refused("abort the firmware update", resp, guide)
                        return refused("abort the firmware update", resp,
                            "hub_get_radio_details(radio='zwave', includeFirmware=true, nodeId='${node}') shows the radio's state and the node's firmware progress.", "Abort failed")
                    }
                    def st = one ? resp.progress : resp.batch
                    return [success: true, target: target, action: action,
                            message: (st instanceof Map && st.status) ? st.status.toString() : (one ? "Firmware update aborted for node ${node}." : "Stopping the batch firmware update."),
                            response: resp]
                case "local_backup_restore":
                    resp = _radioPost("/hub/zwave/localBackup/restore/${URLEncoder.encode(args.importId.toString(), 'UTF-8')}", groovy.json.JsonOutput.toJson([confirmation: "RESTORE"]))
                    // The restore is followed by its jobId, so an acceptance without one leaves nothing to follow.
                    if (resp == null || (resp instanceof Map && resp.success == true && !resp.jobId)) {
                        return unknown("restore start", resp, "hub_get_radio_details(radio='zwave', includeStatus=true) status.zwaveLocalBackup")
                    }
                    if (_radioRefused(resp, true)) {
                        return refused("start the restore", resp, "The import must be READY with every security key supplied (hub_get_radio_details(backupJobId=...)).")
                    }
                    mcpLog("warn", "hub-admin", "DESTRUCTIVE: Z-Wave network restore from import ${args.importId} via MCP")
                    return [success: true, target: target, action: action, jobId: resp.jobId,
                            message: "Z-Wave network restore started. It replaces the hub's Z-Wave network with the imported one.",
                            warning: "Do not power off or reboot the hub during the restore. Z-Wave devices are unavailable while Z-Wave JS restarts.",
                            note: "Poll hub_get_radio_details(backupJobId='${resp.jobId}') until stage is DONE.", response: resp]
                case "zwave_chip_firmware":
                    // The hub's page ignores this reply and follows the update status instead.
                    resp = _radioGet("/hub/zwave/startUpdateHubFirmware")
                    pauseExecution(1000)
                    def chip = _radioGetSafe("/hub/zwave/updateHubFirmwareStatus")
                    String poll = "Poll hub_get_radio_details(includeStatus=true) status.zwaveChipFirmware"
                    if (!(chip instanceof Map) || chip.error) {
                        return [success: false, target: target, action: action, outcome: "unknown", firmwareStatus: chip,
                                error: "The start was sent but the update status could not be read, so the outcome is unknown.",
                                note: "${poll} before repeating it. ${guide}"]
                    }
                    if (chip.status?.toString()?.contains("ERROR")) {
                        return [success: false, target: target, action: action, error: "The hub reported the Z-Wave chip update failed: ${chip.status}",
                                firmwareStatus: chip, note: guide]
                    }
                    if (chip.stage?.toString() == "IDLE") {
                        return [success: true, target: target, action: action, firmwareStatus: chip,
                                message: "Start sent; the hub shows no update running yet (stage IDLE). ${poll}.", note: guide]
                    }
                    return [success: true, target: target, action: action, firmwareStatus: chip,
                            message: "Z-Wave chip (hub radio) firmware update started.",
                            warning: "Do NOT power-cycle the hub during the flash; interruption can brick the radio.",
                            note: "Poll hub_get_radio_details(includeStatus=true) status.zwaveChipFirmware. At stage REBOOT the flash needs a hub reboot (hub_reboot), which the hub's own page does itself; a status containing ERROR means it failed. ${guide}"]
                case "zigbee_firmware":
                    Map pre = _preRead("/hub/zigbeeDetails/json")
                    def zd = pre.data
                    if (!(zd instanceof Map) || zd.enabled != true || zd.firmwareUpdateAvailable != true || zd.firmwareUpdateInProgress == true) {
                        String why = !(zd instanceof Map) ? "the Zigbee details could not be read${pre.error ? ' (' + pre.error + ')' : ''}" : zd.enabled != true ? "Zigbee is disabled" :
                            zd.firmwareUpdateInProgress == true ? "a Zigbee firmware update is already running" : "the hub offers no Zigbee firmware update"
                        return [success: false, target: target, action: action, error: "Not started: ${why}. Nothing was changed.",
                                note: "The hub's Zigbee page offers the update only while Zigbee is enabled and firmwareUpdateAvailable is true in hub_get_radio_details(radio='zigbee')."]
                    }
                    // As the hub's page does: stop Zigbee, flash, start Zigbee, each answering {success}.
                    String restart = "Turn it back on with hub_set_zigbee(enabled=true) once hub_get_radio_details(radio='zigbee') shows no update running."
                    // Set before the stop is sent: a stop that gets no answer may still have stopped Zigbee.
                    zigbeeStopped = "Zigbee may be stopped. ${restart}"
                    resp = _radioGet("/hub/zigbee/enable/false")
                    if (_radioRefused(resp, true)) return refused("stop Zigbee for the update", resp, "Nothing was flashed. ${guide}")
                    zigbeeStopped = "Zigbee was stopped for the update. ${restart}"
                    pauseExecution(1000)
                    resp = _radioGet("/hub/zigbee/updateFirmware/latest", null, 300)
                    if (_radioRefused(resp, true)) return refused("update the Zigbee firmware", resp, zigbeeStopped)
                    pauseExecution(1000)
                    def started
                    try { started = _radioGet("/hub/zigbee/enable/true") }
                    catch (IllegalStateException guardErr) { throw guardErr }
                    catch (Exception restartErr) {
                        mcpLog("warn", "hub-admin", "zigbee_firmware: the restart after the flash failed: ${_radioFault(restartErr)}")
                        return [success: false, target: target, action: action, firmwareUpdated: true,
                                error: "The Zigbee firmware was updated, but starting Zigbee again failed: ${_radioFault(restartErr)}",
                                note: restart, response: resp]
                    }
                    if (_radioRefused(started, true)) return refused("start Zigbee after the update", started, "The firmware was updated. ${restart}")
                    return [success: true, target: target, action: action, message: "Zigbee firmware updated and Zigbee restarted.", response: resp]
                case "disconnect_wifi":
                case "disconnect_ethernet":
                    boolean wifi = action == "disconnect_wifi"
                    Map netRead = _preRead("/hub2/networkConfiguration")
                    def net = netRead.data
                    boolean wifiUp = net instanceof Map && net.hasWiFi && net.wlanAddr
                    boolean lanUp = net instanceof Map && net.hasEthernet && net.lanAddr
                    // The hub's Network page offers the Wi-Fi disconnect while Wi-Fi is connected, and the Ethernet
                    // shutdown only while both links are, so the hub stays reachable over Wi-Fi.
                    if (!(wifi ? wifiUp : wifiUp && lanUp)) {
                        String why = !(net instanceof Map) ? "the network configuration could not be read${netRead.error ? ' (' + netRead.error + ')' : ''}" : wifi ? "the hub has no Wi-Fi connection" :
                            lanUp ? "Wi-Fi is not connected, so the hub would be unreachable" : "the hub has no Ethernet connection"
                        return [success: false, target: target, action: action, error: "Not sent: ${why}. Nothing was changed.",
                                note: "Check the hub's links with hub_get_info(includeNetwork=true)."]
                    }
                    resp = _radioGet("/hub/advanced/" + (wifi ? "disconnectWiFi" : "disconnectEthernet"), null, 15)
                    // The page reads any answer to the Wi-Fi disconnect as its error. It ignores the Ethernet reply; an explicit
                    // {success:false} or error map is still a refusal here.
                    if (wifi ? resp != null : _radioRefused(resp instanceof Map ? resp : null)) return refused("disconnect", resp, "Check the hub's links with hub_get_info(includeNetwork=true).")
                    mcpLog("warn", "hub-admin", "DESTRUCTIVE: hub ${action} via MCP")
                    return [success: true, target: target, action: action,
                            message: "The hub accepted the ${wifi ? 'Wi-Fi disconnect' : 'Ethernet shutdown'}.",
                            warning: wifi ? (lanUp ? "The hub stays reachable over Ethernet at ${net.lanAddr}." : "The hub has no Ethernet link and may be unreachable until Wi-Fi is joined again.") :
                                "The hub stays reachable over Wi-Fi at ${net.wlanAddr}.",
                            response: resp]
                case "disable":
                case "enable":
                    boolean disabling = action == "disable"
                    resp = _radioGet("/hub/advanced/${action}CloudController")
                    if (_radioRefused(resp instanceof Map ? resp : null)) return refused("${action} the cloud controller", resp, guide)
                    mcpLog("warn", "hub-admin", "DESTRUCTIVE: cloud controller ${action} via MCP")
                    def flag = _getHub2HubData()?.disableCloudController?.toString()
                    def out = [success: true, target: target, action: action, message: "Hubitat cloud ${disabling ? 'disabled' : 'enabled'}.",
                               warning: disabling ? "Alexa/Google voice integrations, cloud dashboards, cloud firmware updates, and Hub Protect/subscription features stay off until action='enable'." :
                                   "Allow a short time for cloud services to reconnect.", response: resp]
                    if (flag in ["true", "false"]) {
                        out.cloudDisabled = flag == "true"
                        if (out.cloudDisabled != disabling) {
                            return [success: false, target: target, action: action, cloudDisabled: out.cloudDisabled, response: resp,
                                    error: "The hub accepted the request but the cloud still reads ${out.cloudDisabled ? 'disabled' : 'enabled'}.",
                                    note: "Repeating the call is safe. ${guide}"]
                        }
                    } else {
                        out.note = "The hub accepted the request, but its cloud setting could not be read back."
                    }
                    return out
            }
        } catch (IllegalArgumentException iae) {
            throw iae
        } catch (Exception e) {
            mcpLogError("hub-admin", "hub_call_destructive_ops ${target}/${action} failed", e)
            return [success: false, target: target, action: action, error: "${target} ${action} failed: ${_radioFault(e)}",
                    note: "The outcome is unknown: read the state (hub_get_radio_details, or hub_get_info(includeNetwork=true) for the network) before repeating it.${zigbeeStopped ? ' ' + zigbeeStopped : ''}"]
        }
    }.call(null)
}

// Get the user-configured max captured states limit (default: 20, minimum: 1)
def getMaxCapturedStates() {
    def max = settings.maxCapturedStates ?: 20
    // Ensure minimum of 1 to prevent infinite loops in cleanup logic
    return max < 1 ? 1 : (max > 100 ? 100 : max)
}

private Map _captureStore() {
    String owner = app?.id?.toString()
    if (!owner) throw new IllegalStateException("Capture storage requires an installed app ID")
    synchronized (CAPTURE_STORES) {
        if (!CAPTURE_STORES.containsKey(owner)) {
            CAPTURE_STORES.put(owner, [entries: [:], loaded: false])
        }
        return CAPTURE_STORES[owner]
    }
}

private void _resetCaptureStore() {
    if (!app?.id) return
    synchronized (CAPTURE_STORES) { CAPTURE_STORES.remove(app.id.toString()) }
}

private Map _captureEntriesLocked(Map store) {
    if (!store.loaded) {
        // Import once per class lifetime; stale execution-local state must never
        // resurrect a snapshot deleted from the shared memory store.
        Map legacy = [:]
        if (state.capturedDeviceStates instanceof Map) legacy.putAll(state.capturedDeviceStates)
        if (atomicState.capturedDeviceStates instanceof Map) legacy.putAll(atomicState.capturedDeviceStates)
        Map entries = [:]
        legacy.each { id, raw ->
            def devices = raw instanceof Map && raw.containsKey("devices") ? raw.devices : raw
            if (!(devices instanceof Map) && !(devices instanceof List)) {
                throw new IllegalStateException("Legacy capture has an invalid device payload")
            }
            entries.put(id.toString(), [text: groovy.json.JsonOutput.toJson(devices),
                timestamp: raw instanceof Map ? raw.timestamp : null, deviceCount: devices.size()])
        }
        store.entries = entries
        store.loaded = true
    }
    // Retry removal after a failed state write without importing stale values again.
    if (atomicState.containsKey("capturedDeviceStates")) atomicState.remove("capturedDeviceStates")
    if (state.containsKey("capturedDeviceStates")) state.remove("capturedDeviceStates")
    return store.entries
}

def countCapturedStates() {
    if (!app?.id) return 0
    Map store = _captureStore()
    synchronized (store) { return _captureEntriesLocked(store).size() }
}

def saveCapturedState(stateId, capturedStates) {
    String id = stateId?.toString()
    if (id == null || (!(capturedStates instanceof Map) && !(capturedStates instanceof List))) {
        throw new IllegalArgumentException("A state ID and device map or list are required")
    }
    // JSON detaches caller-owned maps; readers receive their own parsed copy too.
    String text = groovy.json.JsonOutput.toJson(capturedStates)
    Map store = _captureStore()
    synchronized (store) {
        Map entries = _captureEntriesLocked(store)
        entries.put(id, [text: text, timestamp: now(), deviceCount: capturedStates.size()])
        List deleted = []
        int max = getMaxCapturedStates()
        while (entries.size() > max) {
            def oldest = entries.findAll { key, row -> key != id }.min { it.value.timestamp ?: 0 }
            deleted << oldest.key
            entries.remove(oldest.key)
        }
        return [stateId: stateId, deviceCount: capturedStates.size(), totalStored: entries.size(),
                maxLimit: max, deletedStates: deleted, nearLimit: entries.size() >= max - 4]
    }
}

def getCapturedState(stateId) {
    Map store = _captureStore()
    String text
    synchronized (store) { text = _captureEntriesLocked(store)[stateId?.toString()]?.text }
    return text == null ? null : new groovy.json.JsonSlurper().parseText(text)
}

def listCapturedStates() {
    Map store = _captureStore()
    synchronized (store) {
        return _captureEntriesLocked(store).entrySet().toList().sort { a, b ->
            (b.value.timestamp ?: 0) <=> (a.value.timestamp ?: 0)
        }.collect { item ->
            [stateId: item.key, deviceCount: item.value.deviceCount, timestamp: item.value.timestamp,
             capturedAt: formatTimestamp(item.value.timestamp)]
        }
    }
}

def deleteCapturedState(stateId) {
    Map store = _captureStore()
    synchronized (store) {
        Map entries = _captureEntriesLocked(store)
        String id = stateId?.toString()
        if (!entries) return [success: false, message: "No captured states exist"]
        if (!entries.containsKey(id)) return [success: false, message: "Captured state '${stateId}' not found"]
        entries.remove(id)
        return [success: true, message: "Captured state '${stateId}' deleted", remaining: entries.size()]
    }
}

def clearAllCapturedStates() {
    Map store = _captureStore()
    synchronized (store) {
        Map entries = _captureEntriesLocked(store)
        int count = entries.size()
        entries.clear()
        return [success: true, message: "Cleared ${count} captured state(s)", cleared: count]
    }
}

def toolListCapturedStates(args = null) {
    def states = listCapturedStates()
    def count = states.size()
    def cursor = args?.cursor
    def paged = _paginateList(states, cursor, 50, "hub_list_captured_states")
    def result = [
        capturedStates: paged.page,
        count: paged.page.size(),
        maxLimit: getMaxCapturedStates()
    ]
    if (cursor != null) {
        result.total = count
        if (paged.nextCursor != null) result.nextCursor = paged.nextCursor
    }

    // Add warnings when approaching or at limit (always reported regardless of pagination)
    if (count >= getMaxCapturedStates()) {
        result.warning = "At maximum capacity (${getMaxCapturedStates()}). New captures will delete the oldest entry."
    } else if (count >= getMaxCapturedStates() - 4) {
        result.warning = "Approaching limit: ${count}/${getMaxCapturedStates()} slots used. Consider cleaning up unused captures."
    }

    return result
}

// hub_delete_captured_state: stateId present -> delete that one; omitted -> delete all
// (no-ID = delete all, per the verb vocabulary). Accepts either an args map or a
// raw stateId for backward-compatible internal calls.
def toolDeleteCapturedState(args) {
    def stateId = (args instanceof Map) ? args.stateId : args
    return stateId ? deleteCapturedState(stateId) : clearAllCapturedStates()
}

def _getAllToolDefinitions_partDiagnostics() {
    // The list builds in a closure so its strings live in the closure's own class: the app class is
    // near the JVM 65,535 constant-pool limit.
    def defs = { [
        [
            name: "hub_get_logs",
            description: """Read tabs of the hub's Logs page, one or a list, or the MCP app's own log. The stats and job tabs are cached for 30 s. See hub_get_tool_guide(section='performance_diagnostics').""",
            inputSchema: [
                type: "object",
                properties: [
                    mode: [anyOf: [[type: "string", enum: _logsModeArgs().keySet() as List], [type: "array", items: [type: "string", enum: _logsModeArgs().keySet() as List]]], default: "past", description: "A Logs page tab, or a list of them. past = log history; devices/apps = runtime stats; mcp = this app's own log; status = its level[[FLAT_TRIM]]; locationEvents = mode, HSM and variable changes; hubEvents = reboots, backups and low memory. A list takes only arguments every listed tab accepts[[/FLAT_TRIM]]."],
                    level: [type: "string", enum: ["trace", "debug", "info", "warn", "error", "all"], description: "past and mcp."],
                    minLevel: [type: "string", enum: ["trace", "debug", "info", "warn", "error"], description: "past and mcp: this level and more severe. Not with level."],
                    summary: [type: "boolean", description: "past and mcp: byLevel and bySource counts instead of rows."],
                    fresh: [type: "boolean", description: "past, stats and job tabs: reuse a cached read only if under ~5 s old."],
                    deviceId: [type: "string", description: "Numeric device id to scope past logs, stats or jobs to."],
                    appId: [type: "string", description: "Numeric app id, the same way."],
                    pattern: [type: "string", maxLength: 100, description: "Case-insensitive regex over the row's name and text[[FLAT_TRIM]]: its message, methodName, descriptionText or value where it has one; mcp: component and message. No backreferences[[/FLAT_TRIM]]."],
                    patterns: [type: "array", items: [type: "string", maxLength: 100], description: "More regexes[[FLAT_TRIM]]. pattern counts as one more entry: a row is returned when any of them matches, or every one with patternMode all[[/FLAT_TRIM]]."],
                    patternMode: [type: "string", enum: ["any", "all"], description: "Default any."],
                    since: [type: ["string", "integer"], description: "past and events: rows after this time[[FLAT_TRIM]], so a returned time never repeats[[/FLAT_TRIM]]. '90s', '30m', '2h', '7d', a time as rows show it, ISO-8601 with a zone, or epoch ms[[FLAT_TRIM]]; no zone = hub time[[/FLAT_TRIM]]."],
                    until: [type: ["string", "integer"], description: "Rows at or before this time."],
                    sortBy: [type: "string", enum: ["pct", "count", "total", "stateSize", "name"], description: "devices and apps only: row order, default pct (share of all listed run time)."],
                    limit: [type: "integer", description: "Max rows; 0 = all."],
                    component: [type: "string", description: "mcp: component substring."],
                    ruleId: [type: "string", description: "mcp: custom rule id."],
                    cursor: [type: "string", description: "\"\" for the first page, then nextCursor."],
                    pageSize: [type: "integer", description: "Rows per page, 1-100."]
                ]
            ]
        ],
        [
            name: "hub_delete_logs",
            description: """Clear the MCP app's own log (mcp), delete the hub's past logs (past), delete one scheduled job (jobId) or every job of one app or device (appId, deviceId) (scheduledJobs), or reset app or device runtime statistics (appRuntimeStats, deviceRuntimeStats). Every mode but mcp needs confirm=true and cannot be undone. After past the hub writes no new past-log rows until it reboots, and the MCP log can lose every entry written before that reboot[[FLAT_TRIM]]: it is rebuilt from the past log, so entries from before the last app update or hub restart go at its next read, if it has not been read since, and the rest at the next app update or hub restart; hub_reboot(confirm=true, purgeLogs=true) clears them and keeps logging. A scheduled-job delete removes only the timers; their app or device schedules them again only if its own code does. Deleting an app's or device's jobs reads its jobs from the Logs page, deletes each one and returns deletedJobIds, plus the jobs that were already gone, failed or were not sent; an owner with no listed jobs is refused and nothing is deleted. The app runtime-statistics reset zeroes every app's App Stats busy time -- the hub's per-app load limiter compares this app's busy time plus that of the app or device it calls (its own a second time when it calls itself) against uptime x its threshold, refusing an app's calls with "generates excessive hub load" once over -- and returns this app's row before and after.[[/FLAT_TRIM]] See hub_get_tool_guide(section='performance_diagnostics').""",
            inputSchema: [
                type: "object",
                properties: [
                    mode: [type: "string", enum: ["mcp", "past", "scheduledJobs", "appRuntimeStats", "deviceRuntimeStats"]],
                    jobId: [type: "string", description: "Job id from hub_get_logs(mode='scheduledJobs')."],
                    appId: [type: ["string", "integer"], description: "scheduledJobs: delete every job of this app."],
                    deviceId: [type: ["string", "integer"], description: "scheduledJobs: delete every job of this device."],
                    confirm: [type: "boolean", description: "Required true except for mcp, which takes none."]
                ],
                required: ["mode"]
            ]
        ],
        [
            name: "hub_get_metrics",
            description: "Retrieve hub metrics (memory, CPU load, temp, DB size) with CSV trend history. Trend history is sparse/stale[[FLAT_TRIM]] — the hub never auto-samples, so points exist only from earlier recordSnapshot=true calls[[/FLAT_TRIM]].[[FLAT_TRIM]] Requires Read master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    recordSnapshot: [type: "boolean", description: "Also append this snapshot to the trend CSV in File Manager, the tool's only write.", default: false],
                    trendPoints: [type: "integer", description: "Recent historical data points to include, max 50.", default: 10],
                    includeTableRowCounts: [type: "boolean", description: "Also return tableRowCounts: name, sizeBytes and rows per database table.", default: false]
                ]
            ]
        ],
        [
            name: "hub_get_memory_history",
            description: "Get the hub's free-memory and CPU-load history (the platform's own timestamped ring buffer[[FLAT_TRIM]], each entry with freeMemoryKB and cpuLoad5min, plus the hub's own active alerts[[/FLAT_TRIM]]). Use to diagnose memory leaks or load trends over time.[[FLAT_TRIM]] For a single current snapshot plus temp/DB-size, use hub_get_metrics instead.[[/FLAT_TRIM]][[FLAT_TRIM]] Requires Read master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    limit: [type: "integer", description: "Max entries to return (most recent); 0 for all.[[FLAT_TRIM]] Hub may have thousands of entries.[[/FLAT_TRIM]]", default: 100],
                    cursor: [type: "string", description: "Opt-in pagination cursor.[[FLAT_TRIM]] Pages within the limit-filtered entries. Pass \"\" for the first page, iterate nextCursor (page size 100).[[/FLAT_TRIM]]"]
                ]
            ]
        ],
        [
            name: "hub_get_device_health",
            description: "Hub network diagnostics (ping LAN hosts or the default gateway, traceroute, WAN speedtest, identify-LED blink) and, with includeTroubleshooting, the hub's own Troubleshooting Center findings (silent devices, low battery, weak signal, rules with no trigger evidence). Run any combination; a call with no option is refused. For devices with no activity in N hours use hub_list_devices(staleHours=N).",
            inputSchema: [
                type: "object",
                properties: [
                    pingHosts: [type: "array", items: [type: "string"], description: "IPv4 addresses to ping (max 5)."],
                    pingCount: [type: "integer", description: "Packets per host (1-5).", default: 3],
                    pingGateway: [type: "boolean", description: "Ping the hub's default gateway (router)[[FLAT_TRIM]], as the hub's Network Test page does; plain-text ping log returned under pingGateway.output[[/FLAT_TRIM]].", default: false],
                    tracerouteHost: [type: "string", description: "One IPv4 address to traceroute, e.g. '8.8.8.8'[[FLAT_TRIM]]; plain-text route table returned under traceroute.output[[/FLAT_TRIM]]."],
                    speedtest: [type: "boolean", description: "Run the hub's WAN download speedtest[[FLAT_TRIM]]; plain-text wget log with the measured speed returned under speedtest.output[[/FLAT_TRIM]]."],
                    identifyHub: [type: "boolean", description: "Blink the hub LED to identify the hub.", default: false],
                    includeTroubleshooting: [type: "boolean", description: "Also read the hub's Troubleshooting Center findings under troubleshootingCenter.[[FLAT_TRIM]] See hub_get_tool_guide(section='performance_devices').[[/FLAT_TRIM]]", default: false],
                    resolvedSinceHours: [type: "number", description: "With includeTroubleshooting: also list findings resolved in the last N hours (max 168)."],
                    troubleshootingCursor: [type: "string", description: "Page the findings 50 at a time: '' first, then troubleshootingCenter.nextCursor."]
                ]
            ]
        ],
        [
            name: "hub_get_radio_details",
            description: """Get Z-Wave/Zigbee/Matter/Thread radio info (read-only).[[FLAT_TRIM]] The include* flags and nodeId attach extra read blocks. Requires Read master.[[/FLAT_TRIM]]""",
            inputSchema: [
                type: "object",
                properties: [
                    radio: [type: "string", enum: ["zwave", "zigbee", "matter", "thread"], description: "Which radio. Omit for both Z-Wave and Zigbee.[[FLAT_TRIM]] With radio='matter' it also returns the commissioned-device list and the Wi-Fi network the hub gives Matter devices when pairing (never the password). radio='thread' returns the hub's Thread page (state, channel, border routers) under threadData.[[/FLAT_TRIM]]"],
                    includeTopology: [type: "boolean", description: "Also include the mesh route/topology map. Z-Wave/Zigbee only."],
                    nodeId: [type: "string", description: "Per-node status for this id (Z-Wave, or Matter commissioning with radio='matter'). [[FLAT_TRIM]] A Z-Wave nodeId also cuts zwaveData.nodes and zwDevices to that node's row. On Z-Wave JS it adds the interview details and link-test status.[[/FLAT_TRIM]]"],
                    cursor: [type: "string", description: "Pages Z-Wave nodes and Zigbee devices, 25 at a time: '' first, then nextCursor.[[FLAT_TRIM]] Not with nodeId, radio='matter' or 'thread'.[[/FLAT_TRIM]]"],
                    includeStatus: [type: "boolean", description: "Attach lifecycle status pollers under result.status.[[FLAT_TRIM]] Repair, join, exclude, antenna test, node replace, Zigbee, Z-Wave JS readiness, Z-Wave local backup, batch firmware.[[/FLAT_TRIM]]"],
                    includeLogs: [type: "boolean", description: "Matter chip-tool logs under result.matterLogs.[[FLAT_TRIM]] A log too large to fit with the details keeps its newest lines (matterLogs.truncated).[[/FLAT_TRIM]]"],
                    includeChannelScan: [type: "boolean", description: "Run a fresh Zigbee channel energy scan (about 20 seconds); rows land in result.channelScan (channelScan.error when it fails). Zigbee or omitted radio only; over the cloud relay a client without requestState continuation is refused. Send one at a time: an overlapping scan returns partial results.[[FLAT_TRIM]] On MCP 2026-07-28 over a time-budgeted transport a scan that ends within the first wait comes back inline; one still pending returns a requestState to continue with at once: a finished scan's rows are kept for 30 seconds, and a scan still running 90 seconds after the call is dropped. Over the cloud a scan gets eight continuations, about 40 seconds of waiting in all; pauses between them do not count. A scan still running at the eighth ends in slow_read_timeout and its rows are lost. Other clients wait for the whole scan in one response over the LAN; over the cloud relay their call is refused before any scan starts.[[/FLAT_TRIM]]"],
                    includeSmartStart: [type: "boolean", description: "Z-Wave SmartStart list under result.smartStart."],
                    includeFirmware: [type: "boolean", description: "Attach firmware-eligible Z-Wave devices + files under result.firmware.[[FLAT_TRIM]] With nodeId also that node's targets, offered updates (updateId), progress, and batch candidates.[[/FLAT_TRIM]]"],
                    backupJobId: [type: "string", description: "[[FLAT_TRIM]]Z-Wave backup/import/restore job id to read under result.zwaveBackupJob.[[/FLAT_TRIM]]"]
                ]
            ]
        ],
        [
            name: "hub_call_gc",
            description: "Force a Java garbage collection on the hub. Returns the hub's answer, not the memory freed: for that compare freeJavaKB in hub_get_memory_history before and after (sampled every 5 minutes). Non-destructive but may cause a brief pause.[[FLAT_TRIM]] Requires the Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [:]
            ]
        ],
        [
            name: "hub_set_zwave",
            description: "Configure the Z-Wave radio[[FLAT_TRIM]]: enable/disable it, or switch between the legacy and Z-Wave JS stacks (reboots the hub)[[/FLAT_TRIM]]. One operation per call: enabled or zwaveJs.[[FLAT_TRIM]] Read current values with hub_get_radio_details(radio='zwave'). Requires Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    enabled: [type: "boolean", description: "Turn the Z-Wave radio on or off."],
                    zwaveJs: [type: "boolean", description: "true=Z-Wave JS, false=legacy stack. REBOOTS the hub.[[FLAT_TRIM]] Send alone with confirm=true.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "Required true to DISABLE the radio or switch the stack (backup <24h also enforced)."]
                ]
            ]
        ],
        [
            name: "hub_set_zigbee",
            description: "Configure the Zigbee radio (idempotent)[[FLAT_TRIM]]: enable/disable, channel + power, radio settings (rebuild-on-reboot / inactive-device ping), or per-device keep-alive ping[[/FLAT_TRIM]]. One operation per call.[[FLAT_TRIM]] Read current values with hub_get_radio_details(radio='zigbee'). Requires Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    enabled: [type: "boolean", description: "Turn the Zigbee radio on or off."],
                    channel: [type: "integer", description: "Zigbee channel (typically 11-26). Set together with powerLevel."],
                    powerLevel: [type: "integer", description: "Zigbee transmit power level (hub-dependent dBm scale). Set together with channel."],
                    rebuildOnReboot: [type: "boolean", description: "Rebuild the Zigbee network on each hub reboot."],
                    pingInactive: [type: "boolean", description: "Keep-alive ping inactive Zigbee devices."],
                    pingDevice: [type: "object", description: "Keep-alive ping for one authorized device: {deviceId (numeric Hubitat ID), enabled}.[[FLAT_TRIM]] Allowlist bypass permits unselected devices.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "Required true to DISABLE the radio (backup <24h also enforced)."]
                ]
            ]
        ],
        [
            name: "hub_call_zwave",
            description: "Z-Wave network lifecycle operations (NOT idempotent)[[FLAT_TRIM]]: repair, device inclusion (join + S2 grants), exclusion, per-node maintenance, node replace/remove, antenna test, SmartStart add/edit/delete, radio reboot; on Z-Wave JS also re-interview, link reliability test, raw command-class commands, and Z-Wave network backup/import[[/FLAT_TRIM]]. Pick the operation with action.[[FLAT_TRIM]] Requires Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", enum: ["repair_start", "repair_cancel", "repair_node", "inclusion_start", "inclusion_stop", "grant_keys", "grant_code", "exclusion_start", "exclusion_stop", "node_refresh", "node_rediscover", "node_reinitialize", "refresh_stats", "node_replace", "node_replace_stop", "node_remove", "antenna_test_start", "antenna_test_continue", "smartstart_add", "smartstart_edit", "smartstart_delete", "radio_reboot", "reinterview", "link_test_start", "link_test_stop", "cc_command", "local_backup_create", "local_backup_download", "local_backup_import", "local_backup_keys", "failed_node_check", "node_ping"], description: "[[FLAT_TRIM]]The Z-Wave operation. reinterview, link_test_*, cc_command and local_backup_* need the Z-Wave JS stack; failed_node_check and node_ping need the legacy stack.[[/FLAT_TRIM]]"],
                    nodeId: [type: "string", description: "Decimal Z-Wave node number."],
                    securityKeys: [type: "object", description: "grant_keys: the keys in status.zwaveJoinDiscovery.userRequest, each true to grant it (accept:true is added; accept:false declines); local_backup_keys: the network keys as hex.[[FLAT_TRIM]] local_backup_keys {S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl, longRange: {S2_Authenticated, S2_AccessControl}}.[[/FLAT_TRIM]]"],
                    securityCode: [type: "object", description: "grant_code only: S2 DSK, e.g. {accept:true, securityCode:'12345'}."],
                    nodeDsk: [type: "string", description: "A SmartStart DSK. SmartStart actions are not officially supported: a person sets SmartStart up in the hub's UI.[[FLAT_TRIM]] smartstart_edit/smartstart_delete: an entry's dsk from hub_get_radio_details(includeSmartStart=true); smartstart_add: a new device's DSK (or smartStart.qrCode).[[/FLAT_TRIM]]"],
                    smartStart: [type: "object", description: "smartstart_add/smartstart_edit: {qrCode? (add only), nodeName?, nodeLocation?, grantKeys?, bootMode?}.[[FLAT_TRIM]] grantKeys is the bitmask the hub's SmartStart page sends (1 S2 Unauthenticated, 2 S2 Authenticated, 4 S2 Access Control, 128 S0), bootMode 1 SmartStart or 2 Long Range; both go with nodeDsk, not qrCode. An edit keeps the entry's own value for each field not given.[[/FLAT_TRIM]]"],
                    backupUrl: [type: "string", description: "[[FLAT_TRIM]]local_backup_import: http(s) URL of the backup (8 MB max).[[/FLAT_TRIM]]"],
                    linkTest: [type: "object", description: "[[FLAT_TRIM]]link_test_start (confirm=true): {rounds? (10), intervalMs? (1000)}.[[/FLAT_TRIM]]"],
                    cc: [type: "object", description: "[[FLAT_TRIM]]cc_command: {commandClass (decimal or 0x hex), methodName, endpoint?, args?}.[[/FLAT_TRIM]]"],
                    jobId: [type: "string", description: "[[FLAT_TRIM]]local_backup_download: the jobId from local_backup_create.[[/FLAT_TRIM]]"],
                    importId: [type: "string", description: "[[FLAT_TRIM]]local_backup_keys: the importId from local_backup_import.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "Required true for exclusion_start, node_remove, link_test_start, cc_command, local_backup_download, local_backup_import.[[FLAT_TRIM]] A hub backup <24h is also enforced, except for local_backup_download and local_backup_import.[[/FLAT_TRIM]]"]
                ],
                required: ["action"]
            ]
        ],
        [
            name: "hub_call_zigbee",
            description: "Zigbee radio operations (NOT idempotent); select with action. Pairing is usually done by a person in the hub's UI: use the pairing actions only when the user asks.[[FLAT_TRIM]] Requires Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", enum: ["radio_reboot", "rebuild_network", "clear_trust_center_keys", "pairing_start", "pairing_status", "pairing_stop"], description: "[[FLAT_TRIM]]The Zigbee operation. radio_reboot (restart the Zigbee chip), rebuild_network (rebuild the mesh), clear_trust_center_keys (changes radio security), or pairing_start / pairing_status (read-only) / pairing_stop (add devices).[[/FLAT_TRIM]]"],
                    pairingMode: [type: "string", enum: ["REGULAR", "STRICT_Z3", "KEYS_IN_CLEAR", "IRIS_V1"], description: "pairing_start only. Default REGULAR; STRICT_Z3 and KEYS_IN_CLEAR need confirm.[[FLAT_TRIM]] The hub pairing page's mode.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "Required true for clear_trust_center_keys (changes radio security; backup <24h) and for pairing_start in STRICT_Z3 or KEYS_IN_CLEAR."]
                ],
                required: ["action"]
            ]
        ],
        [
            name: "hub_call_matter",
            description: "Matter and Thread radio operations (NOT idempotent); select with action. thread_disable and thread_network_detach cut Thread devices off this hub: check its Thread state, tell the user, then set confirm (backup <24h).[[FLAT_TRIM]] The thread_ actions enable/disable Thread, change its channel, create or join a network, leave it, take a log snapshot, or discover border routers; the hub refuses with its own reason (for example when Thread is disabled). Requires Write master.[[/FLAT_TRIM]]",
            inputSchema: [
                type: "object",
                properties: [
                    action: [type: "string", enum: ["enable", "disable", "pair", "cancel_pair", "open_pairing_window", "reinstall", "unpair",
                                                    "thread_enable", "thread_disable", "thread_set_channel", "thread_network_create", "thread_network_join",
                                                    "thread_network_detach", "thread_log_snapshot", "thread_discover_border_routers", "thread_stop_discovery"], description: "[[FLAT_TRIM]]The Matter operation: enable/disable (returns the hub's rebootRequired), pair by setupCode, cancel_pair, open_pairing_window to share a commissioned node, reinstall the hub's Matter software, unpair one device by deviceId. Or a Thread operation: thread_network_join imports the network of another border router; thread_network_detach leaves the current network.[[/FLAT_TRIM]]"],
                    setupCode: [type: "string", description: "pair only: the 11- or 21-digit Matter setup code, or the MT: QR payload."],
                    wifiSsid: [type: "string", description: "[[FLAT_TRIM]]pair: Wi-Fi SSID (default: the hub's selected network). Thread devices ignore it; the stored network is in hub_get_radio_details(radio='matter') wifiCredentials.[[/FLAT_TRIM]]"],
                    wifiPassword: [type: "string", description: "[[FLAT_TRIM]]pair: Wi-Fi password; omit only for the network the hub stores a password for.[[/FLAT_TRIM]]"],
                    nodeId: [type: "string", description: "Node id (open_pairing_window, cancel_pair)."],
                    deviceId: [type: "string", description: "unpair only: the Hubitat device id (not the Matter node id). First check it is in hub_get_radio_details(radio='matter') matterData.devices."],
                    channel: [type: "integer", description: "11 to 26 (thread_set_channel, thread_network_create)."],
                    ipAddress: [type: "string", description: "thread_network_join: a border router's IP address.[[FLAT_TRIM]] Take it from action='thread_discover_border_routers'.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "Required true (backup <24h) for disable, reinstall (replaces the hub's Matter software), unpair (removes the device from Matter), thread_disable and thread_network_detach."]
                ],
                required: ["action"]
            ]
        ],
        [
            name: "hub_call_destructive_ops",
            description: """⚠️ DESTRUCTIVE hub ops by `target` + `action` (no defaults — both required): radio WIPE/FIRMWARE, network DISCONNECT, or cloud DISABLE.

PRE-FLIGHT: 1) Backup <24h old 2) Tell the user what is affected (irreversible / can brick / disconnects) 3) Get explicit confirmation 4) Set confirm=true.
Requires Write master.""",
            inputSchema: [
                type: "object",
                properties: [
                    target: [type: "string", enum: ["zwave", "zigbee", "matter", "thread", "network", "cloud"], description: "REQUIRED: what to act on.[[FLAT_TRIM]] thread supports reset only.[[/FLAT_TRIM]]"],
                    action: [type: "string", enum: ["reset", "device_firmware_start", "device_firmware_start_available", "device_firmware_batch_start", "device_firmware_batch_start_available", "device_firmware_batch_abort", "device_firmware_abort", "local_backup_restore", "zwave_chip_firmware", "zigbee_firmware", "disconnect_wifi", "disconnect_ethernet", "disable", "enable"], description: "REQUIRED: depends on target."],
                    nodeId: [description: "Z-Wave node id."],
                    fileName: [type: "string", description: "Firmware file name (device_firmware_start, batch_start)."],
                    targetIndex: [description: "Optional Z-Wave firmware target index."],
                    updateId: [description: "[[FLAT_TRIM]]*_start_available: updateId from firmware.node.available.[[/FLAT_TRIM]]"],
                    batch: [type: "object", description: "[[FLAT_TRIM]]Batch actions: {nodeIds, inactivityTimeoutSeconds? (600)}.[[/FLAT_TRIM]]"],
                    importId: [type: "string", description: "[[FLAT_TRIM]]local_backup_restore: importId.[[/FLAT_TRIM]]"],
                    confirm: [type: "boolean", description: "REQUIRED: must be true.[[FLAT_TRIM]] Confirms backup was created and the user approved this destructive op.[[/FLAT_TRIM]]"]
                ],
                required: ["target", "action", "confirm"]
            ]
        ],
        // Captured State Management
        [
            name: "hub_list_captured_states",
            description: "List temporary device-state snapshots used by the legacy custom rule engine. Captures are held only in memory and are lost on hub restart or app code reload.",
            inputSchema: [
                type: "object",
                properties: [
                    cursor: [type: "string", description: "Opt-in pagination cursor.[[FLAT_TRIM]] Omit for unbounded; pass \"\" for the first page, iterate nextCursor (page size 50).[[/FLAT_TRIM]]"]
                ]
            ]
        ],
        [
            name: "hub_delete_captured_state",
            description: "Delete a saved device-state snapshot by its stateId, OR delete ALL captured states when stateId is omitted (get stateIds from hub_list_captured_states). Cannot be undone; use the delete-all mode with caution.",
            inputSchema: [
                type: "object",
                properties: [
                    stateId: [type: "string", description: "The ID of the captured state to delete. Omit to delete ALL captured states."],
                ]
            ]
        ],
    ] }
    return defs()
}

def _readOnlyToolNames_partDiagnostics() {
    // Read-only classification membership for this library's tools, contributed to the
    // app's getReadOnlyToolNames() aggregator (issue #209: per-tool metadata lives with
    // the tool). A tool absent from every part list is write+destructive by default.
    return [
        // Captured states (read)
        "hub_list_captured_states",
        // Diagnostics + logs (read)
        "hub_get_logs", "hub_get_memory_history", "hub_get_radio_details",
        // hub_get_metrics is read by default (recordSnapshot defaults false;
        // pass recordSnapshot=true to also persist a CSV snapshot to File Manager).
        "hub_get_metrics",
        // hub_get_device_health has an optional identifyHub LED blink, and its Troubleshooting
        // Center read updates the last-seen time of open history entries as opening that page
        // does, but its primary mode is network probes + Troubleshooting Center reads; treating
        // as read matches user expectation for a "health check" tool.
        "hub_get_device_health"
    ]
}

def _idempotentWriteToolNames_partDiagnostics() {
    // Retry-safe writes (MCP idempotentHint) for this library's tools -- contributed to the
    // app's getIdempotentWriteToolNames() aggregator; see the classification rules there.
    return [
        // Diagnostics + logs
        "hub_delete_captured_state", "hub_delete_logs",
        // Radio config is a state assignment: identical args land the radio in the same state. The
        // zwaveJs switch reads the running stack first and does nothing when it already matches.
        "hub_set_zwave", "hub_set_zigbee"
    ]
}

def _openWorldToolNames_partDiagnostics() {
    // Tools in this library that reach BEYOND the hub to the open internet (MCP
    // openWorldHint) -- contributed to the app's getOpenWorldToolNames() aggregator.
    return [
        // pingHosts sends caller-directed ICMP to ANY routable IPv4, traceroute
        // traces a route to an arbitrary IPv4, and speedtest pulls from a fixed
        // Hubitat S3 URL -- all three reach beyond the LAN to the open internet.
        "hub_get_device_health",
        // local_backup_import fetches backupUrl from any http(s) host.
        "hub_call_zwave"
    ]
}

def _toolDisplayMeta_partDiagnostics() {
    // Human-facing title/summary per tool (MCP annotations.title + the Advanced per-tool
    // overrides menu) -- merged into the app's getToolDisplayMeta() aggregator (issue #209).
    return [
        // Diagnostics + logs
        hub_get_logs: [title: "Get Logs", summary: "Any Logs page tab (log history, stats, cloud calls, events, jobs, hub actions) or the MCP log."],
        hub_delete_logs: [title: "Delete Logs", summary: "Clear the MCP log or the hub's past logs, delete scheduled jobs, or reset app or device runtime statistics."],
        hub_get_metrics: [title: "Get Hub Metrics", summary: "Hub metrics with CSV trend history."],
        hub_get_memory_history: [title: "Get Memory History", summary: "Free-memory and CPU-load history with summary stats."],
        hub_call_gc: [title: "Force Garbage Collection", summary: "Force a Java garbage collection on the hub."],
        hub_get_device_health: [title: "Get Device Health", summary: "Read Troubleshooting Center findings, ping LAN hosts or the gateway, run traceroute/speedtest, or blink the hub LED."],
        hub_get_radio_details: [title: "Get Radio Details", summary: "Radio details (paged node lists), topology, node state, status, channel scan, SmartStart, firmware, Z-Wave backup jobs."],
        hub_set_zwave: [title: "Set Z-Wave Radio", summary: "Enable/disable the Z-Wave radio, or switch to or from Z-Wave JS."],
        hub_set_zigbee: [title: "Set Zigbee Radio", summary: "Enable/disable the radio, set channel/power, radio settings (rebuild-on-reboot, ping-inactive), or per-device keep-alive ping."],
        hub_call_zwave: [title: "Z-Wave Operations", summary: "Z-Wave repair, inclusion, exclusion, node maintenance, SmartStart, radio reboot, link tests, CC commands, network backup."],
        hub_call_zigbee: [title: "Zigbee Operations", summary: "Reboot the Zigbee radio, rebuild the network, clear its trust center keys, or run pairing."],
        hub_call_matter: [title: "Matter and Thread Operations", summary: "Enable/disable Matter, pair, unpair or share a device, reinstall Matter; Thread on/off, channel, networks, border routers."],
        hub_call_destructive_ops: [title: "Destructive Hub Ops", summary: "Reset a radio, flash firmware, disconnect WiFi/Ethernet, or disable the cloud controller (irreversible)."],
        hub_list_captured_states: [title: "List Captured States", summary: "List saved device state snapshots."],
        hub_delete_captured_state: [title: "Delete Captured State", summary: "Delete one or all captured device state snapshots."]
    ]
}

// Returned in place of the real result when the size guard trips. A write has already run by then, so the cut result's
// outcome survives (success, partial, isError, rejoined, the batch counts, stoppedEarly, outcomeUnknown) with as much
// of its detail as still fits: the texts, errors, and a command's waitFor, failedDeviceIds and remainingCommands. Past
// the limit, errors becomes errorCount first, then the longest detail goes.
def _responseTooLargeEnvelope(String toolName, int actualBytes, int limitBytes, result, rpcId = 0) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map envelope = [responseTooLarge: true, truncated: true, estimatedBytes: actualBytes, sizeLimitBytes: limitBytes, tool: _externalToolName(toolName)]
        String suggestion = _responseTooLargeSuggestion(toolName)
        if (!(result instanceof Map)) return envelope + [suggestion: suggestion]
        Map cut = result as Map
        ["success", "partial"].each { if (cut.get(it) instanceof Boolean) envelope.put(it, cut.get(it)) }
        ["createdCount", "sentCount", "failedCount"].each { if (cut.get(it) instanceof Number) envelope.put(it, cut.get(it)) }
        ["isError", "rejoined", "stoppedEarly", "outcomeUnknown"].each { if (cut.get(it) == true) envelope.put(it, true) }
        Map reason = [:]
        ["status", "error", "message", "note", "stateError"].each { if (cut.get(it) instanceof CharSequence) reason.put(it, cut.get(it).toString()) }
        ["errors", "failedDeviceIds", "remainingCommands"].each { if (cut.get(it) instanceof List) reason.put(it, cut.get(it)) }
        // finalValue can be the long value itself; converged must outlive it.
        if (cut.waitFor instanceof Map) reason.waitFor = cut.waitFor.findAll { groovy.json.JsonOutput.toJson(it.value).length() <= 1000 }
        while (reason && !_responseFitsSizeLimits(envelope + reason + [suggestion: suggestion], rpcId)) {
            if (reason.remove("errors") != null) envelope.errorCount = (cut.errors as List).size()
            else reason.remove(reason.max { it.value.toString().length() }.key)
        }
        return envelope + reason + [suggestion: suggestion]
    }.call(null)
}

// The whole JSON-RPC response, and that response escaped once more as the cloud relay carries it. A background read has
// no request id, so it measures with 0.
private boolean _responseFitsSizeLimits(Map content, rpcId) {
    String wire = groovy.json.JsonOutput.toJson(jsonRpcResult(rpcId, [content: [[type: "text", text: groovy.json.JsonOutput.toJson(content)]], isError: true]))
    return wire.getBytes("UTF-8").length <= _responseSizeLimitBytes() &&
        groovy.json.JsonOutput.toJson(wire).getBytes("UTF-8").length <= _relayMessageLimitBytes()
}
