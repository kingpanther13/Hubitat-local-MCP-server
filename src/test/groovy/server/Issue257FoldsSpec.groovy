package server

import support.TestDevice
import support.TestLocation
import support.ToolSpecBase
import groovy.json.JsonOutput
import spock.lang.Shared

/**
 * Hub capabilities folded into existing tools (no new tools):
 *  - hub_get_radio_details radio='matter'  -> toolGetMatterDetails (/hub/matterDetails/json)
 *  - hub_get_device_health tracerouteHost  -> /hub/networkTest/traceroute/<ipv4>
 *  - hub_get_device_health speedtest       -> /hub/networkTest/speedtest
 *  - hub_get_device_health pingGateway     -> /hub/networkTest/ping/gateway
 *
 * Mocking: hubInternalGet -> hubGet.register(path){...}. radio reads location.hub,
 * so wire a non-null @Shared TestLocation in setupSpec (same pattern as
 * Issue257DeviceAppMeshSpec).
 */
class Issue257FoldsSpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        // toolGetMatterDetails does not read location.hub, but the radio-details
        // dispatch and the sibling Z-Wave/Zigbee helpers do; wire a stub so any
        // shared-script path that touches location.hub resolves.
        appExecutor.getLocation() >> sharedLocation
    }

    // ---- FOLD 1: Matter into hub_get_radio_details -----------------------

    def "radio='matter' returns parsed matterData from /hub/matterDetails/json"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params ->
            JsonOutput.toJson([
                enabled: true, installed: true, networkState: "Online",
                fabricId: "3E4FEE8CED4BBA2C",
                devices: [[nodeId: 3001, online: true, name: "HW1", manufacturer: "Leedarson"]]
            ])
        }

        when:
        def result = script.toolGetMatterDetails([:])

        then:
        result.source == "hub_api"
        result.endpoint == "/hub/matterDetails/json"
        result.matterData.fabricId == "3E4FEE8CED4BBA2C"
        result.matterData.networkState == "Online"
        result.matterData.devices[0].name == "HW1"
    }

    def "radio='matter' falls back to sdk_only with a C-8 note when the endpoint is empty (benign: no error field)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params -> null }

        when:
        def result = script.toolGetMatterDetails([:])

        then:
        result.source == "sdk_only"
        result.note?.toLowerCase()?.contains("c-8")
        !result.containsKey("matterData")
        // Empty 2xx is the benign "no Matter radio" signal -- NOT a fault, so no error field.
        !result.containsKey("error")
    }

    def "radio='matter' captures a raw body when the response is not JSON"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params -> "<html>not json</html>" }

        when:
        def result = script.toolGetMatterDetails([:])

        then:
        result.source == "hub_api_raw"
        result.rawResponse?.contains("not json")
        result.note == "Response was not JSON format"
    }

    def "radio='matter' surfaces a structured error when the fetch throws (fault != absent hardware)"() {
        given:
        settingsMap.enableRead = true
        // No handler registered -> HubInternalGetMock throws, exercising the catch path.

        when:
        def result = script.toolGetMatterDetails([:])

        then:
        result.source == "sdk_only"
        // A thrown request is a genuine fault, distinguished from the benign empty-2xx
        // "no Matter radio" case by the error field (silent-failure-hunter finding).
        result.error?.toLowerCase()?.contains("matter query failed")
        result.note?.toLowerCase()?.contains("matter")
    }

    def "invalid radio value throws"() {
        when:
        script.toolGetRadioDetails([radio: "bluetooth"])

        then:
        thrown(IllegalArgumentException)
    }

    def "radio is case-normalized so a capitalized 'Matter' still dispatches"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params ->
            JsonOutput.toJson([enabled: true, fabricId: "CAFE", devices: []])
        }

        when:
        def result = script.toolGetRadioDetails([radio: "Matter"])

        then:
        result.source == "hub_api"
        result.matterData.fabricId == "CAFE"
    }

    def "radio case-normalization also covers Z-Wave ('ZWAVE' dispatches, does not throw)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { params -> JsonOutput.toJson([enabled: true]) }

        when:
        def result = script.toolGetRadioDetails([radio: "ZWAVE"])

        then:
        // Routed to the Z-Wave helper (single-radio shape), not the both-shape or a throw.
        !result.containsKey("zigbee")
        result.source == "hub_api"
    }

    def "omitting radio keeps the Z-Wave + Zigbee both-shape (Matter not added to OMIT)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { params -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zigbeeDetails/json') { params -> JsonOutput.toJson([enabled: true]) }

        when:
        def result = script.toolGetRadioDetails([:])

        then:
        result.containsKey("zwave")
        result.containsKey("zigbee")
        !result.containsKey("matter")
        !result.containsKey("matterData")
    }

    def "omitting radio: a failed Zigbee details read fails the whole read and keeps the Z-Wave data"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { params -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/zigbeeDetails/json') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolGetRadioDetails([:])

        then:
        result.success == false
        result.error == 'Zigbee query failed: Read timed out'
        result.zigbee.success == false
        result.zwave.source == 'hub_api'
        !result.zwave.containsKey('success')
    }

    // ---- FOLD 2: traceroute into hub_get_device_health -------------------

    def "traceroute happy path returns the route table under result.traceroute"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        hubGet.register('/hub/networkTest/traceroute/1.2.3.4') { params ->
            "traceroute to 1.2.3.4 (1.2.3.4), 30 hops max\n 1  router (192.168.1.1)  0.8 ms\n 2  1.2.3.4  10 ms"
        }

        when:
        def result = script.toolDeviceHealthCheck([tracerouteHost: "1.2.3.4"])

        then:
        result.traceroute.host == "1.2.3.4"
        result.traceroute.endpoint == "/hub/networkTest/traceroute/1.2.3.4"
        result.traceroute.output.contains("hops max")
        !result.traceroute.containsKey("error")
    }

    def "the traceroute rename is hard -- the old 'traceroute' param key is inert, no alias (#296)"() {
        given: 'no traceroute endpoint is registered, so an actual fetch would throw an unstubbed hubInternalGet'
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []

        when: 'a stale client passes the PRE-#296 key (traceroute) instead of tracerouteHost'
        script.toolDeviceHealthCheck([traceroute: "1.2.3.4"])

        then: 'the rename shipped without an alias: the old key is ignored, so the call requested no check'
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('No check was requested.')
        hubGet.calls.isEmpty()
    }

    def "traceroute rejects a non-IPv4 host with IllegalArgumentException"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolDeviceHealthCheck([tracerouteHost: "example.com"])

        then:
        thrown(IllegalArgumentException)
    }

    def "traceroute rejects malformed/dangerous host '#bad' (IPv4 gate guards the path interpolation)"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolDeviceHealthCheck([tracerouteHost: bad])

        then:
        thrown(IllegalArgumentException)

        where:
        // Out-of-range octet, wrong arity, empty (post-trim), and a shell/path-injection
        // attempt -- all must be rejected before the host reaches the endpoint path.
        bad << ["256.1.1.1", "1.2.3.999", "1.2.3", "1.2.3.4.5", "", "8.8.8.8/../../hub/reboot", "8.8.8.8; ls"]
    }

    def "traceroute fetch failure sets result.traceroute.error instead of throwing"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        // No handler registered for the traceroute path -> fetch throws -> caught.

        when:
        def result = script.toolDeviceHealthCheck([tracerouteHost: "9.9.9.9"])

        then: 'it was the only check, so the call fails with the section kept'
        result.success == false
        result.error == 'Every requested check failed: tracerouteHost.'
        result.traceroute.host == "9.9.9.9"
        result.traceroute.error?.toLowerCase()?.contains("traceroute failed")
        !result.traceroute.containsKey("output")
    }

    // ---- FOLD 2: speedtest into hub_get_device_health -------------------

    def "speedtest happy path returns the wget log under result.speedtest"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        hubGet.register('/hub/networkTest/speedtest') { params ->
            "--2026-06-16--  https://hubitat-public-files.s3.us-east-2.amazonaws.com/speedtest.bin\n" +
            "2026-06-16 (2.76 MB/s) - '/dev/null' saved [10485760/10485760]"
        }

        when:
        def result = script.toolDeviceHealthCheck([speedtest: true])

        then:
        result.speedtest.endpoint == "/hub/networkTest/speedtest"
        result.speedtest.output.contains("MB/s")
        !result.speedtest.containsKey("error")
    }

    def "speedtest fetch failure sets result.speedtest.error instead of throwing"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        // No handler registered -> fetch throws -> caught.

        when:
        def result = script.toolDeviceHealthCheck([speedtest: true])

        then:
        result.success == false
        result.speedtest.error?.toLowerCase()?.contains("speedtest failed")
        !result.speedtest.containsKey("output")
    }

    def "speedtest=false (or omitted) does not run the speedtest"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        hubGet.register('/hub/networkTest/ping/gateway') { params -> "0% packet loss" }

        when:
        def result = script.toolDeviceHealthCheck([speedtest: false, pingGateway: true])

        then:
        result.speedtest == null
        hubGet.calls*.path == ['/hub/networkTest/ping/gateway']
    }

    // ---- pingGateway on hub_get_device_health ----------------------------

    def "pingGateway happy path returns the hub's plain-text ping log under result.pingGateway"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/networkTest/ping/gateway') { params ->
            "PING 192.168.1.1 (192.168.1.1): 56 data bytes\n64 bytes from 192.168.1.1: icmp_seq=0 ttl=64 time=0.6 ms\n" +
            "3 packets transmitted, 3 packets received, 0% packet loss"
        }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: true])

        then:
        result.pingGateway.endpoint == "/hub/networkTest/ping/gateway"
        result.pingGateway.output.contains("0% packet loss")
        !result.pingGateway.containsKey("error")
        !result.containsKey("note")
        hubGet.calls*.path == ['/hub/networkTest/ping/gateway']
    }

    def "pingGateway output is capped at 8000 characters, like traceroute's"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/networkTest/ping/gateway') { params -> 'x' * 9000 }

        expect:
        script.toolDeviceHealthCheck([pingGateway: true]).pingGateway.output.length() == 8000
    }

    def "pingGateway fetch failure sets result.pingGateway.error and leaves the other sections intact"() {
        given:
        settingsMap.enableRead = true
        // No handler registered for the ping path -> fetch throws -> caught.
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { params -> "route ok" }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: true, tracerouteHost: "8.8.8.8"])

        then: 'a partial failure is still a success'
        result.pingGateway.error?.toLowerCase()?.contains("gateway ping failed")
        !result.pingGateway.containsKey("output")
        result.traceroute.output == "route ok"
        !result.containsKey("success")
        !result.containsKey("error")
    }

    def "a failed gateway ping on its own fails the call and keeps the section"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/networkTest/ping/gateway') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: true])

        then:
        result.success == false
        result.error == 'Every requested check failed: pingGateway.'
        result.note.contains('retry')
        result.pingGateway.error == 'gateway ping failed: Read timed out'
        result.checkedAt instanceof String
    }

    def "a failure with no message names the exception instead of null"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/networkTest/ping/gateway') { params -> throw new IOException() }

        expect:
        script.toolDeviceHealthCheck([pingGateway: true]).pingGateway.error == 'gateway ping failed: java.io.IOException'
    }

    def "every requested check failing names each one; one success keeps the call a success"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/blinkLED') { params -> throw new RuntimeException('LED unavailable') }
        hubGet.register('/hub/reliability/checkins') { params -> throw new RuntimeException('offline') }
        if (gatewayOk) hubGet.register('/hub/networkTest/ping/gateway') { params -> "0% packet loss" }
        else hubGet.register('/hub/networkTest/ping/gateway') { params -> '' }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: true, speedtest: true, tracerouteHost: '8.8.8.8',
                                                   identifyHub: true, includeTroubleshooting: true])

        then:
        result.containsKey('success') == !gatewayOk
        result.error == (gatewayOk ? null :
            'Every requested check failed: pingGateway, tracerouteHost, speedtest, identifyHub, includeTroubleshooting.')
        result.traceroute.error != null
        result.speedtest.error != null
        result.identifyHubTriggered == false
        result.troubleshootingCenter.error != null

        where:
        gatewayOk << [false, true]
    }

    def "a ping host that answers nothing is a result, not a failed check"() {
        given:
        settingsMap.enableRead = true
        def network = new support.NetworkUtilsMock()
        network.pingResponses['192.0.2.1'] = [packetsTransmitted: 3, packetsReceived: 0, packetLoss: 100]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['192.0.2.1']])

        then:
        !result.containsKey('success')
        result.pingResults[0].reachable == false

        cleanup:
        network.uninstall()
    }

    @spock.lang.Unroll
    def "an empty #label body is an error, not an empty output: #body"() {
        given:
        settingsMap.enableRead = true
        hubGet.register(path) { params -> body }
        hubGet.register('/hub/advanced/blinkLED') { params -> 'true' }

        when:
        def result = script.toolDeviceHealthCheck(args + [identifyHub: true])

        then:
        result[section].error == error
        !result[section].containsKey('output')
        !result.containsKey('success')

        where:
        [label, path, args, section, error, body] << [
            ['gateway ping', '/hub/networkTest/ping/gateway', [pingGateway: true], 'pingGateway', 'the hub returned an empty gateway ping log'],
            ['traceroute', '/hub/networkTest/traceroute/8.8.8.8', [tracerouteHost: '8.8.8.8'], 'traceroute', 'the hub returned an empty traceroute'],
            ['speedtest', '/hub/networkTest/speedtest', [speedtest: true], 'speedtest', 'the hub returned an empty speedtest log'],
        ].collectMany { row -> [null, '', '  \n '].collect { row + [it] } }
    }

    @spock.lang.Unroll
    def "a non-boolean pingGateway is refused before any hub call: #value"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolDeviceHealthCheck([pingGateway: value, identifyHub: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('pingGateway must be a boolean')
        hubGet.calls.isEmpty()

        where:
        value << ['true', 1]
    }

    def "a bad traceroute host is refused before the Troubleshooting Center read or the LED blink"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/blinkLED') { params -> 'true' }

        when:
        script.toolDeviceHealthCheck([tracerouteHost: 'example.com', includeTroubleshooting: true, identifyHub: true])

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.isEmpty()
    }

    def "pingGateway=false does not ping the gateway"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { params -> "route ok" }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: false, tracerouteHost: '8.8.8.8'])

        then: 'an unstubbed hubInternalGet would have thrown had it fired'
        result.pingGateway == null
        hubGet.calls*.path == ['/hub/networkTest/traceroute/8.8.8.8']
    }

    def "traceroute + speedtest + pingGateway attach together without any device inventory read"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = [new TestDevice(id: 1, name: "d1", label: "Living Room Light")]
        hubGet.register('/hub/networkTest/traceroute/8.8.8.8') { params -> "1  router  0.5 ms\n2  8.8.8.8  12 ms" }
        hubGet.register('/hub/networkTest/speedtest') { params -> "(2.7 MB/s) saved [10485760/10485760]" }
        hubGet.register('/hub/networkTest/ping/gateway') { params -> "0% packet loss" }

        when:
        def result = script.toolDeviceHealthCheck([tracerouteHost: "8.8.8.8", speedtest: true, pingGateway: true])

        then:
        result.traceroute.output.contains("8.8.8.8")
        result.speedtest.output.contains("MB/s")
        result.pingGateway.output == "0% packet loss"
        result.checkedAt instanceof String
        !result.containsKey("note")
        !result.containsKey("summary")
        !hubGet.calls.any { it.path == '/hub2/devicesList' }
    }

    // ---- Dispatch via executeTool ---------------------------------------

    def "dispatch: hub_get_radio_details radio='matter' routes through executeTool"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params ->
            JsonOutput.toJson([enabled: true, fabricId: "ABCD", devices: []])
        }

        when:
        def result = script.executeTool("hub_get_radio_details", [radio: "matter"])

        then:
        result.source == "hub_api"
        result.matterData.fabricId == "ABCD"
    }

    def "dispatch: hub_get_device_health traceroute routes through executeTool"() {
        given:
        settingsMap.enableRead = true
        settingsMap.selectedDevices = []
        hubGet.register('/hub/networkTest/traceroute/1.2.3.4') { params -> "hops here" }

        when:
        def result = script.executeTool("hub_get_device_health", [tracerouteHost: "1.2.3.4"])

        then:
        result.traceroute.host == "1.2.3.4"
        result.traceroute.output == "hops here"
    }

    def "dispatch: case-normalized radio='Matter' survives the executeTool layer"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { params ->
            JsonOutput.toJson([enabled: true, fabricId: "BEEF", devices: []])
        }

        when:
        // executeTool does not enum-validate args (only master/override gating), so a
        // capitalized value reaches the handler -- this proves the fold works end-to-end
        // for a client that capitalizes the enum.
        def result = script.executeTool("hub_get_radio_details", [radio: "Matter"])

        then:
        result.source == "hub_api"
        result.matterData.fabricId == "BEEF"
    }
}
