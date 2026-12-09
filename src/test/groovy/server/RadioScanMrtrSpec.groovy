package server

import groovy.json.JsonOutput
import java.util.concurrent.atomic.AtomicLong
import spock.lang.Shared
import support.TestLocation
import support.ToolSpecBase

/**
 * hub_get_radio_details(includeChannelScan=true): the hub runs a fresh Zigbee energy scan on every
 * GET of /hub/zigbeeChannelScanJson (about 20 s on a hardware hub, up to a minute). A request that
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

    private static final String RADIO_TIMEOUT_NOTE = 'No hub state was changed. The channel scan may still be running, and an overlapping scan returns partial results; wait a minute before calling again.'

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

    def 'a scan that lands about 20 s in completes within the continuation slices'() {
        given:
        Map args = [radio: 'zigbee', includeChannelScan: true]
        long startedAt = clock.get()
        String token = call('hub_get_radio_details', args).result.requestState
        assert token != null
        List queued = runInMillisCalls[0]

        when: 'each leg waits out its own observe window, as a real continuation does'
        List legs = continueUntil(args, token, startedAt, 20000L)
        finish(queued)
        def complete = call('hub_get_radio_details', args, token)

        then:
        legs.size() == 4
        clock.get() - startedAt == 22500L   // the worker lands on the fifth 4.5 s window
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
        legs.size() == 8
        clock.get() - startedAt == 40500L   // nine 4.5 s cloud observe windows: the first call and eight continuations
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
        payload.channelScan.note == 'Check that the Zigbee radio is enabled, then retry once.'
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
        queued.size() == 2
        hubGet.calls*.path.count('/hub/zigbeeChannelScanJson') == 2
    }
}
