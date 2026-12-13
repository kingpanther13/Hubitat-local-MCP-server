package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.TestDevice
import support.ToolSpecBase

class ToolNativeAccessSurfacesSpec extends ToolSpecBase {
    @Unroll
    def 'health Troubleshooting Center findings keep selected devices and MCP-owned children with bypass #bypass'() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 1, name: 'SDK selected')]
        childDevicesList << new TestDevice(id: 2, name: 'SDK child')
        settingsMap.bypassDeviceAllowlist = bypass
        hubGet.register('/hub/reliability/checkins') {
            JsonOutput.toJson([findings: (1..3).collect { id ->
                [deviceId: id, deviceName: "Native ${id}", findingType: 'silentDevice', severity: 'warning']
            }, appFindings: [], generalFindings: []])
        }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        result.troubleshootingCenter.findings*.deviceId == (bypass ? [1, 2, 3] : [1, 2])
        result.troubleshootingCenter.findingsWithheld == (bypass ? 0 : 1)
        !hubGet.calls.any { it.path == '/hub2/devicesList' || it.path.startsWith('/device/fullJson/') }

        where:
        bypass << [false, true]
    }

    @Unroll
    def 'dependents native lookup permits #ownership with bypass #bypass'() {
        given:
        def sdk = new TestDevice(id: 42)
        if (ownership == 'selected') settingsMap.selectedDevices = [sdk]
        if (ownership == 'child') childDevicesList << sdk
        settingsMap.bypassDeviceAllowlist = bypass
        hubGet.register('/device/fullJson/42') {
            JsonOutput.toJson([device: [id: 42], appsUsing: [[id: 8, name: 'Rule']], appsUsingCount: 1])
        }

        when:
        def result = script.toolGetDevice('42', 'details', ['relationships'])

        then:
        result.sections.relationships.appsUsingCount == 1
        result.sections.relationships.appsUsing*.id == [8]

        where:
        ownership    | bypass
        'selected'   | false
        'selected'   | true
        'child'      | false
        'child'      | true
        'unselected' | true
    }

    @Unroll
    def 'dependents bypass rejects unavailable or mismatched identity #body'() {
        given:
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/42') { body }

        when:
        def result = script.toolGetDevice('42', 'details', ['relationships'])

        then:
        result.success == false
        result.error
        !result.containsKey('sections')

        where:
        body << ['{}', '{"device":{},"appsUsing":[]}', '{"device":{"id":99},"appsUsing":[]}', '[]', 'invalid']
    }

    def 'dependents denies unselected without bypass before HTTP'() {
        when:
        script.toolGetDevice('42', 'details', ['relationships'])

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.isEmpty()
    }
}
