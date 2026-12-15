package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.TestDevice
import support.ToolSpecBase

class ToolNativeDiagnosticsReviewSpec extends ToolSpecBase {
    @Unroll
    def 'Zigbee ping targets require authorized existing hub device ID for #ownership bypass #bypass'() {
        given:
        settingsMap.bypassDeviceAllowlist = bypass
        if (ownership == 'selected') settingsMap.selectedDevices = [new TestDevice(id: 42)]
        if (ownership == 'child') childDevicesList << new TestDevice(id: 42)
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 42]]) }
        hubGet.register('/hub/zigbee/updatePingDevice/42/true') { 'ok' }

        when:
        def result = script.toolSetZigbee([pingDevice: [deviceId: '42', enabled: true]])

        then:
        result.success == true
        hubGet.calls*.path == ['/device/fullJson/42', '/hub/zigbee/updatePingDevice/42/true']

        where:
        ownership    | bypass
        'selected'   | false
        'selected'   | true
        'child'      | false
        'child'      | true
        'unselected' | true
    }

    @Unroll
    def 'Zigbee ping rejects unauthorized or non-hub ID #deviceId before HTTP'() {
        when:
        def response = mcpDriver.callTool('hub_set_zigbee', [pingDevice: [deviceId: deviceId, enabled: true]])

        then:
        response.result.isError == true
        hubGet.calls.empty

        where:
        deviceId << ['42', '0x1234']
    }

    def 'Zigbee ping refuses native identity mismatch before mutation'() {
        given:
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 43]]) }

        when:
        def response = mcpDriver.callTool('hub_set_zigbee', [pingDevice: [deviceId: '42', enabled: true]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).success == false
        hubGet.calls*.path == ['/device/fullJson/42']
    }

    def 'health Troubleshooting Center exception records operation and class without logging the response text'() {
        given:
        def logs = []
        script.metaClass.mcpLog = { String level, String component, String message ->
            logs << [level: level, component: component, message: message]
        }
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/hub/reliability/checkins') {
            throw new IllegalStateException('private native response sentinel')
        }
        hubGet.register('/hub/networkTest/traceroute/1.1.1.1') { 'route output' }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true, tracerouteHost: '1.1.1.1'])

        then:
        !result.containsKey('success')
        result.troubleshootingCenter.error.contains('IllegalStateException')
        result.traceroute.output == 'route output'
        logs.any { it.level == 'warn' && it.component == 'monitoring' &&
            it.message.contains('hub_get_device_health') && it.message.contains('IllegalStateException') }
        !logs.any { it.message.contains('private native response sentinel') }
        !hubGet.calls.any { it.path == '/hub2/devicesList' }
    }

    def 'health description points stale-device checks at hub_list_devices and the Troubleshooting Center'() {
        when:
        def description = script.getAllToolDefinitions().find { it.name == 'hub_get_device_health' }.description

        then:
        description.contains('hub_list_devices(staleHours=N)')
        description.contains('includeTroubleshooting')
        description.contains('default gateway')
        !description.contains('staleness')
    }
}
