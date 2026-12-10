package server

import groovy.json.JsonOutput
import java.util.concurrent.atomic.AtomicLong
import spock.lang.Shared
import support.TestLocation
import support.ToolSpecBase

/**
 * hub_get_radio_details(includeChannelScan=true): the hub runs a fresh Zigbee energy scan on every
 * GET of /hub/zigbeeChannelScanJson (16-20 s measured on a hardware hub). A request that
 * carries the 2026-07-28 headers AND whose transport has a non-zero budget (relayBudgetMs over the
 * cloud, lanBudgetMs on the LAN) serves it from a background snapshot and continues; a legacy-era
 * request, an unbudgeted transport and every other radio read run inline.
 */
class RadioScanMrtrSpec extends ToolSpecBase {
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
            if (p == '/hub/zigbeeChannelScanJson') timeouts << t
            mock.call(p, pp)
        }
        hubGet.register('/hub/zigbeeDetails/json') { JsonOutput.toJson([enabled: true, channel: 20]) }
        hubGet.register('/hub/zigbeeChannelScanJson') {
            JsonOutput.toJson([scanRow(11, -70, 255, 'A1B2', '00124B0001020304'),
                               scanRow(15, -88, 120, 'C3D4', '00124B0005060708')])
        }
    }

    // The live row shape: exactly these eight keys.
    private static Map scanRow(int channel, int rssi, int lqi, String panId, String extendedPanId) {
        [allowingJoin: false, channel: channel, extendedPanId: extendedPanId, lastHopLqi: lqi,
         lastHopRssi: rssi, nwkUpdateId: 0, panId: panId, stackProfile: 2]
    }

    private static final String EXPIRED_MESSAGE = 'Invalid params: Invalid or expired requestState'
    private static final String CHANGED_MESSAGE = 'Invalid params: requestState is not valid for this tool call.'

    private static final String RADIO_TIMEOUT_NOTE = "No hub state was changed. The channel scan may still be running, and an overlapping scan returns partial results; wait a minute before calling again. A scan slower than the cloud path's ~40 seconds should be run over the LAN endpoint."

    // Continues until the clock passes elapsedMs after the first call started, or the call ends.
    private List continueUntil(Map args, String token, long startedAt, long elapsedMs) {
        List legs = []
        while (clock.get() - startedAt < elapsedMs) {
            def leg = call('hub_get_radio_details', args, token)
            legs << leg
            if (leg.result.resultType != 'input_required') break
        }
        legs
    }

    private Map call(String outer, Map leafArgs, String token = null) {
        Map args = outer == 'hub_get_radio_details' ? leafArgs : [tool: 'hub_get_radio_details', args: leafArgs]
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

    def 'a channel scan through #outer runs once in the background and the continuation returns it'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]

        when:
        def first = call(outer, args)
        String token = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        token != null
        hubGet.calls.empty
        runInMillisCalls.size() == 1

        when:
        finish(runInMillisCalls[0])
        def complete = call(outer, args, token)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.channelScan*.channel == [11, 15]
        payload.channelScan[0].lastHopRssi == -70
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1
        scanTimeouts == [90]

        where:
        outer << ['hub_get_radio_details', 'hub_read_diagnostics', 'hub_manage_radio']
    }

    def 'a radio read without includeChannelScan stays inline: #label'() {
        when:
        def response = call('hub_read_diagnostics', args)

        then:
        response.result.resultType == 'complete'
        response.result.isError != true
        mcpDriver.parseInner(response).zigbeeData.channel == 20
        runInMillisCalls.empty
        !hubGet.calls*.path.contains('/hub/zigbeeChannelScanJson')
        !script._mrtrEligibleCall('hub_read_diagnostics', 'hub_get_radio_details', [tool: 'hub_get_radio_details', args: args])
        !script._deviceSnapshotRead('hub_get_radio_details', args)

        where:
        label           | args
        'no include'    | [radio: 'zigbee']
        'include false' | [radio: 'zigbee', includeChannelScan: false]
    }

    def 'a channel scan read is continuation-eligible and a snapshot read'() {
        expect:
        script._mrtrEligibleCall('hub_read_diagnostics', 'hub_get_radio_details',
            [tool: 'hub_get_radio_details', args: [includeChannelScan: true]])
        script._deviceSnapshotRead('hub_get_radio_details', [includeChannelScan: true])
    }

    def 'a channel scan without a transport budget runs inline in one response'() {
        given:
        settingsMap.relayBudgetMs = 0

        when:
        def response = call('hub_get_radio_details', [radio: 'zigbee', includeChannelScan: true])

        then:
        response.result.resultType == 'complete'
        mcpDriver.parseInner(response).channelScan*.channel == [11, 15]
        runInMillisCalls.empty
        scanTimeouts == [90]
    }

    // A client may pause between legs; the pending snapshot is retained past the 90 s scan fetch
    // (240 s, not the 90 s default), so a late continuation still finds the scan running.
    def 'a pending channel scan snapshot outlives the 90 s scan fetch for a client that continues late'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null
        List queued = runInMillisCalls[0]
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long queuedAt = snapshots[queued[2].data.key].at

        when: 'a later continuation sweeps stale snapshots while the scan is still running'
        clock.set(queuedAt + 120000L)
        def pending = call('hub_get_radio_details', args, token)
        finish(queued)
        def complete = call('hub_get_radio_details', args, token)

        then:
        pending.result.resultType == 'input_required'
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).channelScan*.channel == [11, 15]
    }

    def 'an unfinished channel scan ends in a bounded timeout that says to wait before a fresh call'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null

        when:
        def legs = (1..8).collect { this.call('hub_get_radio_details', args, token) }
        def result = mcpDriver.parseInner(legs.last())

        then:
        legs.last().result.isError == true
        result.status == 'slow_read_timeout'
        result.note == RADIO_TIMEOUT_NOTE
        hubGet.calls.empty
    }

    def 'a scan still running after 20 s of continuation legs is returned complete by the next leg'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        long window = script._logsJsonObserveWaitMs()
        long startedAt = clock.get()
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null
        List queued = runInMillisCalls[0]

        when: 'each leg waits out its own observe window, as a real continuation does'
        List legs = continueUntil(args, token, startedAt, 20000L)
        finish(queued)
        def complete = call('hub_get_radio_details', args, token)

        then: 'the first call and four continuations (4.5 s each over the cloud) pass 20 s'
        window == 4500L
        legs.size() == 4
        clock.get() - startedAt == window * (legs.size() + 1)
        clock.get() - startedAt >= 20000L
        legs.every { it.result.resultType == 'input_required' }
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.channelScan*.channel == [11, 15]
        payload.zigbeeData.channel == 20
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1
    }

    def 'a scan still running at 60 s outlasts the eight continuation slices and ends in slow_read_timeout'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        long startedAt = clock.get()
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null

        when: 'the client keeps continuing; the worker has not landed'
        List legs = continueUntil(args, token, startedAt, 60000L)
        def result = mcpDriver.parseInner(legs.last())

        then: 'the slices run out before a 60 s scan lands'
        legs.last().result.isError == true
        result.status == 'slow_read_timeout'
        result.note == RADIO_TIMEOUT_NOTE
        legs.size() == script._mrtrMaxContinuationSlices()
        // The first call and every continuation slice each wait one cloud observe window: about 40 s.
        clock.get() - startedAt == script._logsJsonObserveWaitMs() * (script._mrtrMaxContinuationSlices() + 1)
        clock.get() - startedAt == 40500L
        hubGet.calls.empty
    }

    def 'a scan that fails in the background ends complete with channelScan.error and the other radio data'() {
        given:
        hubGet.register('/hub/zigbeeChannelScanJson') { '<html><body>Login</body></html>' }
        Map args = [radio: 'zigbee', includeChannelScan: true]
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null

        when:
        finish(runInMillisCalls[0])
        def complete = call('hub_get_radio_details', args, token)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        def payload = mcpDriver.parseInner(complete)
        payload.zigbeeData.channel == 20
        payload.channelScan.error == '/hub/zigbeeChannelScanJson returned an unexpected shape'
        payload.channelScan.note == 'A scan may still be running: wait a minute before another scan, and check that the Zigbee radio is enabled.'
    }

    @spock.lang.Unroll
    def 'a legacy-era call (#label) with a relay budget runs the scan inline in one response'() {
        given:
        settingsMap.relayBudgetMs = 6000
        if (version != null) mcpDriver.pushHeaders(['MCP-Protocol-Version': version])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId, method: 'tools/call',
            params: [name: 'hub_get_radio_details', arguments: [radio: 'zigbee', includeChannelScan: true]]])

        when:
        script.handleMcpRequest()
        def response = mcpDriver.parseResponseJson() as Map

        then:
        response.result.isError != true
        mcpDriver.parseInner(response).channelScan*.channel == [11, 15]
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1
        runInMillisCalls.empty
        scanTimeouts == [90]

        where:
        label        | version
        'headerless' | null
        '2025-11-25' | '2025-11-25'
    }

    // Each first call starts its own background scan; this is why the description says to send
    // one scan at a time (overlapping scans on the hub return partial results).
    def 'two identical first calls each start their own scan'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]

        when:
        def first = call('hub_get_radio_details', args)
        def second = call('hub_get_radio_details', args)
        List queued = new ArrayList(runInMillisCalls)
        queued.each { finish(it) }

        then:
        first.result.requestState != null
        second.result.requestState != null
        first.result.requestState != second.result.requestState
        queued.size() == 2
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 2
    }

    def 'a scan that lands inside the first observe window answers complete in one response'() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            finish(scheduled)
        })

        when:
        def response = call('hub_get_radio_details', [radio: 'zigbee', includeChannelScan: true])

        then:
        response.result.resultType == 'complete'
        response.result.requestState == null
        response.result.isError != true
        mcpDriver.parseInner(response).channelScan*.channel == [11, 15]
        runInMillisCalls.size() == 1
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1
    }

    def 'replaying a finished scan returns the same rows without a new scan, and is refused once its snapshot expires'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        String token = call('hub_get_radio_details', args).result.requestState
        finish(runInMillisCalls[0])
        long fetchedAt = clock.get()
        def complete = call('hub_get_radio_details', args, token)
        assert complete.result.resultType == 'complete'

        when: 'within the 30 s snapshot TTL'
        clock.set(fetchedAt + 20000L)
        def replay = call('hub_get_radio_details', args, token)

        then:
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).channelScan == mcpDriver.parseInner(complete).channelScan
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1

        when: 'past the TTL'
        clock.set(fetchedAt + 30001L)
        def expired = call('hub_get_radio_details', args, token)

        then:
        expired.result == null
        expired.error.code == -32602
        expired.error.message == EXPIRED_MESSAGE
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 1
        runInMillisCalls.size() == 1
    }

    def 'a continuation that changes the arguments is refused without a hub call: #label'() {
        given:
        String token = call('hub_get_radio_details', [radio: 'zigbee', includeChannelScan: true]).result.requestState
        assert token != null

        when:
        def changed = call('hub_get_radio_details', args, token)

        then:
        changed.result == null
        changed.error.code == -32602
        changed.error.message == CHANGED_MESSAGE
        hubGet.calls.empty
        runInMillisCalls.size() == 1

        where:
        label           | args
        'flag false'    | [radio: 'zigbee', includeChannelScan: false]
        'flag dropped'  | [radio: 'zigbee']
    }

    def 'a queued scan worker issues no scan once #gate is revoked after the first leg'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        String token = call('hub_read_diagnostics', args).result.requestState
        assert token != null

        when:
        if (gate == 'the Read master') settingsMap.enableRead = false
        if (gate == 'the tool override') settingsMap.disabled_tools = ['hub_get_radio_details']
        finish(runInMillisCalls[0])
        def denied = call('hub_read_diagnostics', args, token)

        then:
        hubGet.calls.empty
        denied.error == null
        denied.result.isError == true
        mcpDriver.parseInner(denied).error == error

        where:
        gate                | error
        'the Read master'   | "Read tools are disabled. Enable 'Read Tools' in MCP Rule Server app settings to use hub_get_radio_details."
        'the tool override' | 'hub_get_radio_details is disabled in Advanced settings (Per-tool Overrides). Re-enable it in MCP Rule Server app settings.'

    }

    def 'over the LAN with no LAN budget a channel scan runs inline in one response'() {
        given:
        script.metaClass._isCloudRequest = { false }
        settingsMap.remove('lanBudgetMs')

        when:
        def response = call('hub_get_radio_details', [radio: 'zigbee', includeChannelScan: true])

        then:
        response.result.resultType == 'complete'
        response.result.requestState == null
        mcpDriver.parseInner(response).channelScan*.channel == [11, 15]
        runInMillisCalls.empty
        scanTimeouts == [90]
    }

    def 'over the LAN with a LAN budget a channel scan continues'() {
        given:
        script.metaClass._isCloudRequest = { false }
        settingsMap.lanBudgetMs = 6000
        Map args = [radio: 'zigbee', includeChannelScan: true]

        when:
        def first = call('hub_get_radio_details', args)
        String token = first.result.requestState
        finish(runInMillisCalls[0])
        def complete = call('hub_get_radio_details', args, token)

        then:
        first.result.resultType == 'input_required'
        token != null
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).channelScan*.channel == [11, 15]
        scanTimeouts == [90]
    }
}
