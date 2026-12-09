package server

import groovy.json.JsonOutput
import java.util.concurrent.atomic.AtomicLong
import spock.lang.Shared
import support.TestLocation
import support.ToolSpecBase

/**
 * hub_get_radio_details(includeChannelScan=true): the hub runs a fresh Zigbee energy scan on every
 * GET of /hub/zigbeeChannelScanJson (up to a minute), so a modern budgeted request serves it from a
 * background snapshot and continues; every other radio read stays inline.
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
            JsonOutput.toJson([[channel: 11, lastHopRssi: -70, lastHopLqi: 255, panId: 'A1B2', extendedPanId: '00124B0001020304'],
                               [channel: 15, lastHopRssi: -88, lastHopLqi: 120, panId: 'C3D4', extendedPanId: '00124B0005060708']])
        }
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

    def 'a pending channel scan snapshot outlives the 90 s scan fetch'() {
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
        result.note.contains('No hub state was changed')
        result.note.contains('wait a minute')
        hubGet.calls.empty
    }
}
