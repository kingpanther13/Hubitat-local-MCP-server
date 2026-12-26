package server

import groovy.json.JsonOutput
import java.util.concurrent.atomic.AtomicLong
import spock.lang.Shared
import support.TestDevice
import support.TestLocation
import support.ToolSpecBase

// Background-snapshot continuation for the two slow mcp-diagnostics-lib reads: the
// hub_get_device_health probes and the hub_get_radio_details Zigbee channel scan.
class HealthMrtrSpec extends ToolSpecBase {
    private static final String RADIO = 'hub_get_radio_details'
    private static final String SCAN_PATH = '/hub/zigbeeChannelScanJson'
    private static final Map SCAN = [radio: 'zigbee', includeChannelScan: true]
    // The radio read dereferences location.hub.
    @Shared private TestLocation sharedLocation = new TestLocation()
    AtomicLong clock
    List<Integer> scanTimeouts

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def setup() {
        clock = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ clock.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> clock.addAndGet(ms) })
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        settingsMap.enableMandatoryBPS = true
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { true }
        scanTimeouts = []
        def mock = hubGet
        def timeouts = scanTimeouts
        script.metaClass.hubInternalGet = { String p, Map pp = [:], Integer t = 30 ->
            if (p == SCAN_PATH) timeouts << t
            mock.call(p, pp)
        }
        hubGet.register('/hub/zigbeeDetails/json') { JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register(SCAN_PATH) {
            JsonOutput.toJson([scanRow(11, -70, 255, 'A1B2', '00124B0001020304'),
                               scanRow(15, -88, 120, 'C3D4', '00124B0005060708')])
        }
    }

    // The live scan row shape: exactly these eight keys.
    private static Map scanRow(int channel, int rssi, int lqi, String panId, String extendedPanId) {
        [allowingJoin: false, channel: channel, extendedPanId: extendedPanId, lastHopLqi: lqi,
         lastHopRssi: rssi, nwkUpdateId: 0, panId: panId, stackProfile: 2]
    }

    private Map call(String outer, Map leafArgs, String token = null, String tool = 'hub_get_device_health') {
        Map args = outer == tool ? leafArgs : [tool: tool, args: leafArgs]
        Map params = [name: outer, arguments: args]
        if (token != null) params.requestState = token
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call', 'Mcp-Name': outer])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId,
            method: 'tools/call', params: params])
        script.handleMcpRequest()
        mcpDriver.parseResponseJson() as Map
    }

    private void finish(List scheduled) {
        script."${scheduled[1]}"(new LinkedHashMap(scheduled[2].data as Map))
    }

    private Map scan(String token = null, String outer = RADIO, Map args = SCAN) {
        call(outer, new LinkedHashMap(args), token, RADIO)
    }

    // Continues until the clock passes elapsedMs after the first call started, or the call ends.
    private List continueScanUntil(String token, long startedAt, long elapsedMs, Map args = SCAN) {
        List legs = []
        while (clock.get() - startedAt < elapsedMs) {
            legs << scan(token, RADIO, args)
            if (legs.last().result.resultType != 'input_required') break
        }
        legs
    }

    def 'health #outer runs probes once outside HTTP and replays the original result'() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88)]
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') {
            clock.addAndGet(30000L)
            'original route'
        }
        hubGet.register('/hub/advanced/blinkLED') { 'ok' }
        hubGet.register('/hub/networkTest/ping/gateway') { 'original gateway ping' }
        Map args = [tracerouteHost: '8.8.8.8', pingGateway: true, identifyHub: true]
        long started = clock.get()

        when:
        def first = call(outer, args)
        String token = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        token != null
        clock.get() - started < 10000L
        hubGet.calls.empty
        script._activeWrites().empty

        when:
        finish(runInMillisCalls[0])
        finish(runInMillisCalls[0])
        def complete = call(outer, args, token)
        def replay = call(outer, args, token)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.traceroute.output == 'original route'
        payload.identifyHubTriggered == true
        payload.pingGateway.output == 'original gateway ping'
        payload.remove('mrtr')
        mcpDriver.parseInner(replay) == payload
        hubGet.calls*.path.sort() == ['/hub/advanced/blinkLED', '/hub/networkTest/ping/gateway',
            '/hub/networkTest/traceroute/8.8.8.8']
        !JsonOutput.toJson(mrtrRecords()).contains('original route')
        !JsonOutput.toJson(payload).contains('readSnapshotFetchedAt')
        script._activeWrites().empty

        where:
        outer << ['hub_get_device_health', 'hub_read_diagnostics', 'hub_manage_diagnostics']
    }

    def 'a budgeted health call with a removed argument is refused at once, with no worker queued: #outer'() {
        when:
        def response = call(outer, [staleHours: 24, identifyHub: true])

        then:
        response.error == null
        response.result.resultType == 'complete'
        response.result.isError == true
        response.result.requestState == null
        mcpDriver.parseInner(response).error.contains('hub_list_devices(staleHours=N)')
        runInMillisCalls.empty
        hubGet.calls.empty
        script._activeWrites().empty

        where:
        outer << ['hub_get_device_health', 'hub_read_diagnostics']
    }

    def 'a fast health worker answers once and a new call fetches again'() {
        given:
        int probes = 0
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { "route ${++probes}".toString() }
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            finish(scheduled)
        })

        when:
        def first = call('hub_get_device_health', [tracerouteHost: '8.8.8.8'])
        def second = call('hub_get_device_health', [tracerouteHost: '8.8.8.8'])

        then:
        first.result.resultType == 'complete'
        second.result.resultType == 'complete'
        mcpDriver.parseInner(first).traceroute.output == 'route 1'
        mcpDriver.parseInner(second).traceroute.output == 'route 2'
        probes == 2
    }

    def 'a queued #tool worker honors revoked #gate before any hub call'() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88)]
        String token = call('hub_read_diagnostics', args, null, tool).result.requestState
        assert token != null

        when:
        if (gate == 'gateway') settingsMap.disabled_gateways = ['hub_read_diagnostics']
        if (gate == 'read') settingsMap.enableRead = false
        if (gate == 'scope') settingsMap.selectedDevices = []
        if (gate == 'tool override') settingsMap.disabled_tools = [tool]
        finish(runInMillisCalls[0])
        def denied = call('hub_read_diagnostics', args, token, tool)

        then:
        denied.error == null
        denied.result.isError == true
        hubGet.calls.empty
        error == null || mcpDriver.parseInner(denied).error == error

        where:
        tool                    | args                         | gate            | error
        'hub_get_device_health' | [tracerouteHost: '8.8.8.8']  | 'gateway'       | null
        'hub_get_device_health' | [tracerouteHost: '8.8.8.8']  | 'read'          | null
        'hub_get_device_health' | [tracerouteHost: '8.8.8.8']  | 'scope'         | null
        RADIO                   | SCAN                         | 'read'          | "Read tools are disabled. Enable 'Read Tools' in MCP Rule Server app settings to use hub_get_radio_details."
        RADIO                   | SCAN                         | 'tool override' | 'hub_get_radio_details is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.'
    }

    def 'health terminal replay honors revoked #gate without repeating a probe'() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88)]
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { 'private-route' }
        Map args = [tracerouteHost: '8.8.8.8']
        String token = call('hub_read_diagnostics', args).result.requestState
        finish(runInMillisCalls[0])
        assert call('hub_read_diagnostics', args, token).result.isError != true
        int callsBefore = hubGet.calls.size()

        when:
        if (gate == 'gateway') settingsMap.disabled_gateways = ['hub_read_diagnostics']
        if (gate == 'read') settingsMap.enableRead = false
        if (gate == 'scope') settingsMap.selectedDevices = []
        def denied = call('hub_read_diagnostics', args, token)

        then:
        denied.error == null
        denied.result.isError == true
        !JsonOutput.toJson(denied).contains('private-route')
        hubGet.calls.size() == callsBefore

        where:
        gate << ['gateway', 'read', 'scope']
    }

    def 'unfinished health returns a bounded timeout and never promises an automatic retry'() {
        given:
        Map args = [speedtest: true, identifyHub: true]
        String token = call('hub_get_device_health', args).result.requestState
        assert token != null

        when:
        def legs = (1..8).collect { this.call('hub_get_device_health', args, token) }
        def result = mcpDriver.parseInner(legs.last())

        then:
        legs.last().result.resultType == 'complete'
        legs.last().result.isError == true
        result.status == 'slow_read_timeout'
        result.note.contains('may still be running')
        result.note.contains('Do not automatically retry')
        result.note.contains('LED')
        !result.note.contains('No hub state was changed')
        result.mrtr.rounds == 8
        mcpDriver.parseInner(call('hub_get_device_health', args, token)) == result
        hubGet.calls.empty
    }

    def 'health pending snapshot survives combined traceroute and speedtest deadlines'() {
        given:
        Map args = [tracerouteHost: '8.8.8.8', speedtest: true]
        String token = call('hub_get_device_health', args).result.requestState
        assert token != null
        List queued = runInMillisCalls[0]
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long queuedAt = snapshots[queued[2].data.key].at
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { 'route' }
        hubGet.register('/hub/networkTest/speedtest') { 'speed' }

        when: 'a later continuation sweeps stale snapshots while the health worker is queued'
        clock.set(queuedAt + 120000L)
        def pending = call('hub_get_device_health', args, token)
        finish(queued)
        def complete = call('hub_get_device_health', args, token)

        then:
        pending.result.resultType == 'input_required'
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).speedtest.output == 'speed'
        hubGet.calls*.path == ['/hub/networkTest/traceroute/8.8.8.8', '/hub/networkTest/speedtest']
    }

    def 'late health terminal expires with its snapshot without refetching'() {
        given:
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { 'route' }
        Map args = [tracerouteHost: '8.8.8.8']
        String token = call('hub_get_device_health', args).result.requestState
        finish(runInMillisCalls[0])
        long fetchedAt = clock.get()
        clock.addAndGet(20000L)

        when:
        def complete = call('hub_get_device_health', args, token)

        then:
        complete.result.resultType == 'complete'
        mrtrRecords()[token].expiresAt == fetchedAt + 30000L

        when:
        clock.set(fetchedAt + 30001L)
        def expired = call('hub_get_device_health', args, token)

        then:
        expired.error.code == -32602
        hubGet.calls.size() == 1
    }

    def 'health continuation rejects changed arguments and missing snapshots without new work'() {
        given:
        Map args = [tracerouteHost: '8.8.8.8']
        String token = call('hub_get_device_health', args).result.requestState
        assert token != null

        when:
        def changed = call('hub_get_device_health', [tracerouteHost: '1.1.1.1'], token)
        (scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map).clear()
        def lost = call('hub_get_device_health', args, token)
        finish(runInMillisCalls[0])

        then:
        changed.error.code == -32602
        lost.error == null
        lost.result.isError == true
        mcpDriver.parseInner(lost).error.contains('Background read snapshot expired or was lost')
        hubGet.calls.empty
    }

    // The hub runs a fresh Zigbee energy scan on every GET of the scan endpoint (16-20 s on a
    // hardware hub), so a budgeted modern-era scan is served from a background snapshot too.
    private static final String RADIO_TIMEOUT_NOTE = "No hub state was changed. The channel scan may still be running, and an overlapping scan returns partial results; wait a minute before calling again. A scan slower than the cloud path's ~40 seconds should be run over the LAN endpoint with a client that waits for one response."

    def 'a channel scan through #outer over the #transport runs once in the background and the continuation returns it'() {
        given:
        if (transport == 'LAN') {
            script.metaClass._isCloudRequest = { false }
            settingsMap.lanBudgetMs = 6000
        }

        when:
        def first = scan(null, outer)
        String token = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        token != null
        hubGet.calls.empty
        runInMillisCalls.size() == 1

        when:
        finish(runInMillisCalls[0])
        def complete = scan(token, outer)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.channelScan*.channel == [11, 15]
        payload.channelScan[0].lastHopRssi == -70
        hubGet.calls*.path.count(SCAN_PATH) == 1
        scanTimeouts == [90]

        where:
        outer                  | transport
        RADIO                  | 'cloud'
        'hub_read_diagnostics' | 'cloud'
        'hub_manage_radio'     | 'cloud'
        RADIO                  | 'LAN'
    }

    // A one-response tools/call: the modern era through scan(), the legacy era directly.
    private Map oneCall(String version, Map args, String outer = RADIO) {
        if (version == '2026-07-28') return scan(null, outer, args)
        mcpDriver.pushHeaders(['MCP-Protocol-Version': version])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId, method: 'tools/call',
            params: [name: outer, arguments: outer == RADIO ? args : [tool: RADIO, args: args]]])
        script.handleMcpRequest()
        mcpDriver.parseResponseJson() as Map
    }

    def 'a radio read runs inline in one response: #label'() {
        given:
        script.metaClass._isCloudRequest = { cloud }
        settingsMap.relayBudgetMs = relayBudgetMs
        settingsMap.remove('lanBudgetMs')
        hubGet.register('/hub/zwaveDetails/json') { JsonOutput.toJson([enabled: true]) }
        hubGet.register(RadioGatewaySpec.THREAD_PATH) { RadioGatewaySpec.THREAD_DETAILS }

        when:
        def response = oneCall(version, args)
        def payload = mcpDriver.parseInner(response)

        then: 'legacy-era results carry no resultType'
        response.result.resultType == (version == '2026-07-28' ? 'complete' : null)
        response.result.requestState == null
        response.result.isError != true
        payload.zigbeeData?.channel == (args.radio?.toLowerCase() in ['zwave', 'thread'] ? null : 20)
        (payload.threadData?.enabled == false) == (args.radio?.toLowerCase() == 'thread')
        payload.channelScan*.channel == (scans ? [11, 15] : null)
        hubGet.calls*.path.count(SCAN_PATH) == scans
        scanTimeouts == (scans ? [90] : [])
        runInMillisCalls.empty

        where:
        label                      | cloud | relayBudgetMs | version      | args              | scans
        'LAN without lanBudgetMs'  | false | 6000          | '2026-07-28' | SCAN              | 1
        'LAN legacy'               | false | 6000          | '2025-11-25' | SCAN              | 1
        'Thread over cloud legacy' | true  | 6000          | '2025-11-25' | [radio: 'Thread'] | 0
    }

    // Like every other read, a radio read with no scan runs in the background on a budgeted call.
    def 'a budgeted radio read with no scan runs in the background like any read: #label'() {
        given:
        hubGet.register('/hub/zwaveDetails/json') { JsonOutput.toJson([enabled: true]) }

        when:
        def first = scan(null, RADIO, args)
        String token = first.result.requestState

        then:
        script._deviceSnapshotRead(RADIO, args)
        first.result.resultType == 'input_required'
        runInMillisCalls.size() == 1
        hubGet.calls.empty

        when:
        finish(runInMillisCalls[0])
        def complete = scan(token, RADIO, args)
        def payload = mcpDriver.parseInner(complete)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        payload.zigbeeData?.channel == (args.radio == 'zwave' ? null : 20)
        payload.channelScan == null
        hubGet.calls*.path.count(SCAN_PATH) == 0

        where:
        label                      | args
        'no includeChannelScan'    | [radio: 'zigbee']
        'includeChannelScan false' | [radio: 'zigbee', includeChannelScan: false]
        'Z-Wave'                   | [radio: 'zwave']
    }

    // Only a Zigbee or omitted radio takes a scan: any other radio is refused inline, before a requestState is reserved.
    def 'includeChannelScan with radio #label is refused in one response with nothing reserved'() {
        when:
        def response = oneCall(version, args, outer)

        then:
        response.result.isError == true
        response.result.requestState == null
        mcpDriver.parseInner(response).error.contains("includeChannelScan applies to radio 'zigbee' or an omitted radio.")
        hubGet.calls.empty
        runInMillisCalls.empty
        mrtrRecords().isEmpty()

        where:
        label                    | version      | args                                         | outer
        'Z-Wave, legacy'         | '2025-11-25' | [radio: 'zwave', includeChannelScan: true]   | RADIO
        'capitalised Z-Wave'     | '2026-07-28' | [radio: 'ZWave', includeChannelScan: true]   | RADIO
        'Thread, legacy'         | '2025-11-25' | [radio: 'Thread', includeChannelScan: true]  | 'hub_read_diagnostics'
        'Thread, modern'         | '2026-07-28' | [radio: 'thread', includeChannelScan: true]  | 'hub_manage_radio'
        'Matter, modern'         | '2026-07-28' | [radio: 'MATTER', includeChannelScan: true]  | RADIO
    }

    // The cloud relay drops a one-response scan long before it ends, so such a call is refused before it starts one.
    def 'a cloud channel scan that cannot continue is refused before any hub call: #label through #outer'() {
        given:
        settingsMap.relayBudgetMs = relayBudgetMs

        when:
        def response = oneCall(version, args, outer)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error == "A Zigbee channel scan takes about 20 seconds and cannot be answered in one response over the cloud. Call the hub's LAN address, or use an MCP 2026-07-28 client with the cloud time budget on. If the cloud time budget is already on, the hub could not start the background read; try again."
        hubGet.calls.empty
        runInMillisCalls.empty

        where:
        label                | relayBudgetMs | version      | args                       | outer
        'no relay budget'    | 0             | '2026-07-28' | SCAN                       | RADIO
        'legacy 2025-11-25'  | 6000          | '2025-11-25' | SCAN                       | RADIO
        'omitted radio'      | 6000          | '2025-11-25' | [includeChannelScan: true] | RADIO
        'no relay budget'    | 0             | '2026-07-28' | SCAN                       | 'hub_read_diagnostics'
        'legacy 2025-11-25'  | 6000          | '2025-11-25' | SCAN                       | 'hub_manage_diagnostics'
        'omitted radio'      | 6000          | '2025-11-25' | [includeChannelScan: true] | 'hub_read_diagnostics'
    }

    // A budgeted modern call takes the background path; the worker's validation refusal still comes back.
    def 'an unknown radio with includeChannelScan on a budgeted modern cloud call returns the validation text, with no scan'() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            finish(scheduled)
        })

        when:
        def response = scan(null, RADIO, [radio: 'bluetooth', includeChannelScan: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("radio must be 'zwave', 'zigbee', 'matter', or 'thread'")
        !hubGet.calls*.path.contains(SCAN_PATH)
        scanTimeouts.empty
        mrtrRecords().isEmpty()
    }

    // The unscheduled fallback runs the read in its request, where the cloud refusal applies with the budget on.
    def 'a channel scan that cannot be scheduled returns the error and keeps no record'() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled -> throw new IllegalStateException('scheduler unavailable') })

        when:
        def response = scan()

        then:
        response.result.isError == true
        response.result.requestState == null
        mcpDriver.parseInner(response).error == "A Zigbee channel scan takes about 20 seconds and cannot be answered in one response over the cloud. Call the hub's LAN address, or use an MCP 2026-07-28 client with the cloud time budget on. If the cloud time budget is already on, the hub could not start the background read; try again."
        hubGet.calls.empty
        mrtrRecords().isEmpty()
    }

    // A worker fault is named by tool and exception class only; its text can quote what the read fetched.
    def 'a channel scan whose background read throws ends with the wait-a-minute text and no exception message'() {
        given:
        script.metaClass.toolGetRadioDetails = { Map radioArgs -> throw new IllegalStateException('fetch http://h/x?token=S14KEY failed') }
        String token = scan().result.requestState
        assert token != null

        when:
        finish(runInMillisCalls[0])
        def done = scan(token)
        def inner = mcpDriver.parseInner(done)

        then:
        done.result.isError == true
        inner.error.contains('hub_get_radio_details read failed (IllegalStateException); wait a minute before calling again (an overlapping channel scan returns partial rows).')
        !JsonOutput.toJson(done).contains('S14KEY')
    }

    def 'a radio read with no scan whose background read throws says to call it again, not to wait for a scan'() {
        given:
        Map args = [radio: 'zwave']
        script.metaClass.toolGetRadioDetails = { Map radioArgs -> throw new IllegalStateException('boom') }
        String token = scan(null, RADIO, args).result.requestState
        assert token != null

        when:
        finish(runInMillisCalls[0])
        def inner = mcpDriver.parseInner(scan(token, RADIO, args))

        then:
        inner.error.contains('hub_get_radio_details read failed (IllegalStateException); call it again.')
        !inner.error.contains('channel scan')
    }

    def 'a channel scan that lands inside the first observe window answers complete in one response'() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            finish(scheduled)
        })

        when:
        def response = scan()

        then:
        response.result.resultType == 'complete'
        response.result.requestState == null
        response.result.isError != true
        mcpDriver.parseInner(response).channelScan*.channel == [11, 15]
        runInMillisCalls.size() == 1
        hubGet.calls*.path.count(SCAN_PATH) == 1

        and: 'a scan that answers inline reserves no requestState'
        mrtrRecords().isEmpty()
    }

    def 'a channel scan with every read requestState record active is refused and says it was already started'() {
        given:
        long at = clock.get()
        def pool = [:]
        (1..(script._mrtrMaxReadRecords() as Integer)).each {
            pool["mrtr-read-${it}".toString()] = [schemaVersion: 1, status: 'active', read: true, outerTool: 'hub_get_logs',
                leafTool: 'hub_get_logs', argDigest: "d-${it}".toString(), startedAt: at - it, updatedAt: at - it,
                expiresAt: at + 600000L, rounds: 1, generation: 1]
        }
        seedMrtrRecords(pool)

        when:
        def response = scan()
        def payload = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        response.result.requestState == null
        payload.status == 'request_state_capacity'
        payload.note == "All 8 retained read requestState records are active. This read was started in the background, but its result cannot be handed back. Let an existing read finish or expire, then call again."
        runInMillisCalls.size() == 1
        hubGet.calls.empty
        mrtrRecords().keySet() == pool.keySet()
    }

    def 'a channel scan still running after 20 s of continuation legs is returned complete by the next leg'() {
        given:
        long window = script._logsJsonObserveWaitMs()
        long startedAt = clock.get()
        String token = scan().result.requestState
        assert token != null
        List queued = runInMillisCalls[0]

        when: 'each leg waits out its own observe window, as a real continuation does'
        List legs = continueScanUntil(token, startedAt, 20000L)
        finish(queued)
        def complete = scan(token)

        then: 'the first call and four continuations (4.5 s each over the cloud) pass 20 s'
        window == 4500L
        legs.size() == 4
        clock.get() - startedAt == window * (legs.size() + 1)
        legs.every { it.result.resultType == 'input_required' }
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.channelScan*.channel == [11, 15]
        payload.zigbeeData.channel == 20
        hubGet.calls*.path.count(SCAN_PATH) == 1
    }

    def 'a channel scan still running at 60 s outlasts the continuation slices and ends in slow_read_timeout'() {
        given:
        long startedAt = clock.get()
        String token = scan().result.requestState
        assert token != null

        when: 'the client keeps continuing; the worker has not landed'
        List legs = continueScanUntil(token, startedAt, 60000L)
        def result = mcpDriver.parseInner(legs.last())

        then: 'the first call and every slice each wait one cloud observe window'
        legs.last().result.isError == true
        result.status == 'slow_read_timeout'
        result.note == RADIO_TIMEOUT_NOTE
        legs.size() == script._mrtrMaxContinuationSlices()
        clock.get() - startedAt == script._logsJsonObserveWaitMs() * (script._mrtrMaxContinuationSlices() + 1)
        hubGet.calls.empty
    }

    // Only a read that scans may blame an overlapping scan.
    def 'a radio read with no scan that outlasts the continuation slices ends with the generic background-read note'() {
        given:
        Map args = [radio: 'zwave']
        long startedAt = clock.get()
        String token = scan(null, RADIO, args).result.requestState
        assert token != null

        when:
        List legs = continueScanUntil(token, startedAt, 60000L, args)
        def result = mcpDriver.parseInner(legs.last())

        then:
        result.status == 'slow_read_timeout'
        result.note == 'No hub state was changed. The background read may still be running. Start a fresh call with a smaller selection; if this repeats, inspect hub performance.'
    }

    // A client may pause between legs; the pending scan snapshot is kept 240 s, not the 90 s
    // default, so a late continuation still finds the scan running.
    def 'a pending channel scan snapshot outlives the 90 s scan fetch for a client that continues late'() {
        given:
        String token = scan().result.requestState
        assert token != null
        List queued = runInMillisCalls[0]
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long queuedAt = snapshots[queued[2].data.key].at

        when: 'a later continuation sweeps stale snapshots while the scan is still running'
        clock.set(queuedAt + 120000L)
        def pending = scan(token)
        finish(queued)
        def complete = scan(token)

        then:
        pending.result.resultType == 'input_required'
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).channelScan*.channel == [11, 15]
    }

    def 'a finished channel scan is kept for a client that first continues #lateMs ms later, then replays for 30 s'() {
        given:
        String token = scan().result.requestState
        assert token != null
        long reservedAt = clock.get()
        finish(runInMillisCalls[0])

        when:
        clock.set(reservedAt + lateMs)
        def complete = scan(token)
        clock.addAndGet(29000L)
        def replay = scan(token)

        then:
        [complete, replay].every { it.result.resultType == 'complete' && it.result.isError != true }
        mcpDriver.parseInner(complete).channelScan*.channel == [11, 15]
        mcpDriver.parseInner(replay).channelScan*.channel == [11, 15]

        when:
        clock.addAndGet(1001L)
        def expired = scan(token)

        then:
        expired.error.message == 'Invalid params: Invalid or expired requestState'
        hubGet.calls*.path.count(SCAN_PATH) == 1
        runInMillisCalls.size() == 1

        where:
        lateMs << [35000L, 170000L]
    }

    def 'a finished channel scan nobody collects frees its slot once its requestState has expired'() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        String token = scan().result.requestState
        List queued = runInMillisCalls[0]
        String key = queued[2].data.key
        finish(queued)

        when:
        clock.addAndGet(script._mrtrActiveTtlMs() + 5000L)
        def late = scan(token)
        scan()

        then:
        late.error.message == 'Invalid params: Invalid or expired requestState'
        !snapshots.containsKey(key)
        snapshots.size() == 1
    }

    // The snapshot follows its requestState, not the scan's completion, so abandoned scans cannot fill the eight slots.
    def 'a channel scan that finishes late frees its slot when its requestState expires'() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        scan()
        List queued = runInMillisCalls[0]
        long answeredAt = clock.get()
        clock.set(answeredAt + 100000L)
        finish(queued)

        when:
        clock.set(answeredAt + script._mrtrActiveTtlMs() + 5000L)
        scan()

        then:
        !snapshots.containsKey(queued[2].data.key)
        snapshots.size() == 1
    }

    // Each continuation that finds the scan running restarts the 3 minutes, for the snapshot as for the requestState.
    def 'a channel scan still running past 240 s is returned to a client that continued it in time'() {
        given:
        String token = scan().result.requestState
        List queued = runInMillisCalls[0]
        long startedAt = clock.get()

        when:
        clock.set(startedAt + 170000L)
        def first = scan(token)
        clock.set(startedAt + 340000L)
        def second = scan(token)
        finish(queued)
        def complete = scan(token)

        then:
        [first, second].every { it.result.resultType == 'input_required' }
        complete.result.resultType == 'complete'
        complete.result.isError != true
        mcpDriver.parseInner(complete).channelScan*.channel == [11, 15]
        hubGet.calls*.path.count(SCAN_PATH) == 1
    }

    def 'replaying a finished channel scan returns the same rows without a new scan, and is refused once its snapshot expires'() {
        given:
        String token = scan().result.requestState
        finish(runInMillisCalls[0])
        long fetchedAt = clock.get()
        def complete = scan(token)
        assert complete.result.resultType == 'complete'

        when: 'within the 30 s snapshot TTL'
        clock.set(fetchedAt + 20000L)
        def replay = scan(token)

        then:
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).channelScan == mcpDriver.parseInner(complete).channelScan
        hubGet.calls*.path.count(SCAN_PATH) == 1

        when: 'past the TTL'
        clock.set(fetchedAt + 30001L)
        def expired = scan(token)

        then:
        expired.result == null
        expired.error.code == -32602
        expired.error.message == 'Invalid params: Invalid or expired requestState'
        hubGet.calls*.path.count(SCAN_PATH) == 1
        runInMillisCalls.size() == 1
    }

    def 'a channel scan continuation that changes the arguments is refused without a hub call: #label'() {
        given:
        String token = scan().result.requestState
        assert token != null

        when:
        def changed = scan(token, RADIO, args)

        then:
        changed.result == null
        changed.error.code == -32602
        changed.error.message == 'Invalid params: requestState does not match this tool and its original arguments'
        hubGet.calls.empty
        runInMillisCalls.size() == 1

        where:
        label          | args
        'flag false'   | [radio: 'zigbee', includeChannelScan: false]
        'flag dropped' | [radio: 'zigbee']
    }

    def 'a channel scan that fails in the background ends complete with channelScan.error and the other radio data'() {
        given:
        hubGet.register(SCAN_PATH) { '<html><body>Login</body></html>' }
        String token = scan().result.requestState
        assert token != null

        when:
        finish(runInMillisCalls[0])
        def complete = scan(token)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.zigbeeData.channel == 20
        payload.channelScan.error == '/hub/zigbeeChannelScanJson returned an unexpected shape'
        payload.channelScan.note == "The hub answered with a web page, not the scan: check that the Zigbee radio is enabled (hub_get_radio_details(radio='zigbee')), then retry."
    }

    // Each first call starts its own scan, which is why the description says to send one scan at a
    // time: overlapping scans on the hub return partial results.
    def 'two identical first channel scan calls each start their own scan'() {
        when:
        def first = scan()
        def second = scan()
        List queued = new ArrayList(runInMillisCalls)
        queued.each { finish(it) }

        then:
        first.result.requestState != null
        second.result.requestState != null
        first.result.requestState != second.result.requestState
        queued.size() == 2
        hubGet.calls*.path.count(SCAN_PATH) == 2
    }
}
