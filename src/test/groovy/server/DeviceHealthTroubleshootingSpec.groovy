package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.TestDevice
import support.ToolSpecBase

class DeviceHealthTroubleshootingSpec extends ToolSpecBase {
    static final String CHECKINS = '/hub/reliability/checkins'

    // Shaped like a live 2.5.3 reply: device findings carry no id/title/metrics, app findings carry no
    // id, general findings do; device ids are numbers; snooze keys are device:/app:<kind>:<id> or a
    // general finding's id, whose middle part need not equal its findingType (device:network:<id>).
    private static Map checkins() {
        [
            generatedAt: '2026-11-17T17:35:35+0000', thresholdHours: 24, monitoredDeviceCount: 3,
            backgroundMonitoringEnabled: true, backgroundScanIntervalHours: 1,
            lastBackgroundScanAt: '2026-11-17T17:18:57+0000', scanDurationMillis: 4748,
            findings: [
                deviceFinding(1, 'Kitchen Motion'),
                deviceFinding(7, 'Garage Contact')
            ],
            appFindings: [[appId: 55, appName: 'Porch Lights', appType: 'Rule-5.1', findingType: 'missingSubscriptions',
                title: 'Porch Lights has no automatic trigger evidence', severity: 'warning',
                explanation: 'This enabled rule has no event subscriptions, pending schedules, or recognized endpoint triggers.',
                metrics: [[label: 'Event subscriptions', value: 'None'], [label: 'Pending schedules', value: 'None']],
                recommendations: ['Review whether the rule should have an automatic trigger.']]],
            generalFindings: [
                [id: 'radio:zwaveUnhealthy', findingType: 'zwaveRadioUnhealthy', deviceId: null,
                    title: 'Z-Wave radio is not healthy', severity: 'critical',
                    explanation: 'The Z-Wave controller health check is reporting a problem.', subtitle: 'Z-Wave radio',
                    observedAt: '2026-11-17T17:35:35+0000', metrics: [[label: 'Status', value: 'Unhealthy']],
                    recommendations: ['Review Z-Wave Details and hub logs before restarting or resetting the radio.'], affectedApps: []],
                [id: 'device:network:7', findingType: 'missingIp', deviceId: 7, title: 'Garage Contact has no known IP address',
                    severity: 'critical', explanation: 'The integration currently has no address for this device.',
                    subtitle: 'Generic Matter Contact · Matter', observedAt: '2026-11-17T17:35:35+0000',
                    metrics: [[label: 'IP address', value: 'Not available']],
                    recommendations: ['Check device power and network connectivity.'],
                    affectedApps: [[disabled: false, id: 55, label: 'Porch Lights']]]
            ],
            history: [[id: 'radio:zwaveUnhealthy:1794934626181', findingId: 'radio:zwaveUnhealthy',
                findingType: 'zwaveRadioUnhealthy', title: 'Z-Wave radio is not healthy',
                firstSeenAt: 1794934626181L, lastSeenAt: 1794934681765L, resolvedAt: null]],
            settings: [backgroundMonitoringEnabled: true, checkinThresholdHours: 24, lowBatteryWarningPercent: 20,
                lowBatteryCriticalPercent: 10, zWaveWeakRssiThreshold: -95, zWaveRouteChangesThreshold: 10,
                zigbeeWeakRssiThreshold: -85, zigbeeWeakLqiThreshold: 80, excludedDeviceIds: [1, 7],
                ignoredRuleTriggerAppIds: [55], onDemandDeviceIds: [7],
                snoozedUntil: ['device:silentDevice:1': 1894934626181L, 'device:silentDevice:7': 1894934626181L,
                               'device:network:7': 1894934626181L, 'app:missingSubscriptions:55': 1894934626181L]]
        ]
    }

    private static Map deviceFinding(int id, String name) {
        [deviceId: id, deviceName: name, deviceType: 'Generic Zigbee Motion Sensor', protocol: 'Zigbee',
            findingType: 'silentDevice', severity: 'warning', hoursSilent: 2583, thresholdHours: 24,
            lastCommunicationAt: '2026-08-02T01:35:56+0000', evidenceSource: 'Last device activity',
            expectedWakeupIntervalSeconds: null, missedWakeups: null,
            recommendations: ['Wake the device manually and verify or replace its battery.'],
            affectedApps: [[disabled: false, id: 55, label: 'Porch Lights']]]
    }

    private void devices(boolean bypass) {
        settingsMap.bypassDeviceAllowlist = bypass
        settingsMap.selectedDevices = [new TestDevice(id: 1, name: 'Kitchen Motion')]
        hubGet.register('/hub2/devicesList') {
            JsonOutput.toJson([devices: [[data: [id: 1, name: 'Kitchen Motion', lastActivity: '2009-02-13T23:31:30.000Z']],
                                         [data: [id: 7, name: 'Garage Contact', lastActivity: '2009-02-13T23:31:30.000Z']]]])
        }
    }

    def 'the default call does not read the Troubleshooting Center'() {
        given:
        devices(false)

        when:
        def result = script.toolDeviceHealthCheck([:])

        then:
        !hubGet.calls.any { it.path == CHECKINS }
        !result.containsKey('troubleshootingCenter')
        result.summary.totalDevices == 1
    }

    def 'with bypass ON every finding passes through and history and duplicate keys are dropped'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])
        def tc = result.troubleshootingCenter

        then:
        hubGet.calls.count { it.path == CHECKINS } == 1
        tc.keySet() as List == ['generatedAt', 'thresholdHours', 'monitoredDeviceCount', 'findings', 'appFindings',
                                'generalFindings', 'settings', 'backgroundScanIntervalHours', 'lastBackgroundScanAt']
        tc.findings*.deviceId == [1, 7]
        tc.findings[0].deviceName == 'Kitchen Motion'
        tc.appFindings*.appId == [55]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy', 'device:network:7']
        tc.settings.excludedDeviceIds == [1, 7]
        tc.settings.snoozedUntil.size() == 4
        !tc.containsKey('findingsWithheld')
        result.summary.totalDevices == 2
    }

    def 'a finding snoozed now carries snoozedUntil, matched by its own snooze key; an expired snooze is not shown'() {
        given:
        devices(true)
        def reply = checkins()
        reply.settings.snoozedUntil['device:silentDevice:7'] = 1000L
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].snoozedUntil == 1894934626181L
        !tc.findings[1].containsKey('snoozedUntil')
        tc.appFindings[0].snoozedUntil == 1894934626181L
        !tc.generalFindings[0].containsKey('snoozedUntil')
        tc.generalFindings[1].snoozedUntil == 1894934626181L
    }

    def 'with bypass OFF out-of-scope device findings and their settings entries are withheld'() {
        given:
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings*.deviceId == [1]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy']
        tc.findingsWithheld == 2
        tc.appFindings*.appId == [55]
        tc.settings.excludedDeviceIds == [1]
        tc.settings.onDemandDeviceIds == []
        tc.settings.ignoredRuleTriggerAppIds == [55]
        tc.settings.snoozedUntil.keySet() == ['device:silentDevice:1', 'app:missingSubscriptions:55'] as Set
        tc.settings.lowBatteryWarningPercent == 20
        !tc.containsKey('history')
    }

    def 'an MCP-owned child is in scope with bypass OFF'() {
        given:
        devices(false)
        childDevicesList << new TestDevice(id: 7, name: 'Garage Contact')
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings*.deviceId == [1, 7]
        !tc.containsKey('findingsWithheld')
        tc.settings.onDemandDeviceIds == [7]
    }

    @Unroll
    def 'an unreadable Troubleshooting Center (#label) leaves the rest of the result intact'() {
        given:
        devices(false)
        hubGet.register(CHECKINS, handler)

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        result.summary.totalDevices == 1
        result.troubleshootingCenter.keySet() == ['error', 'note'] as Set
        result.troubleshootingCenter.note.contains('2.5.3')
        !result.containsKey('success')

        where:
        label         | handler
        'HTTP 404'    | { throw new IOException('Not Found') }
        'non-JSON'    | { '<html>Not Found</html>' }
        'JSON array'  | { '[]' }
        'no findings' | { '{"settings":{}}' }
    }

    def 'the failed-inventory path still carries the Troubleshooting Center'() {
        given:
        devices(true)
        hubGet.register('/hub2/devicesList') { throw new IOException('offline') }
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        result.success == false
        result.troubleshootingCenter.findings.size() == 2
    }

    def 'the empty-inventory path still carries the Troubleshooting Center and withholds every device finding'() {
        given:
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        result.summary.totalDevices == 0
        result.troubleshootingCenter.findings == []
        result.troubleshootingCenter.findingsWithheld == 3
        result.troubleshootingCenter.appFindings.size() == 1
    }

    @Unroll
    def 'includeTroubleshooting=#value is refused before any hub read'() {
        given:
        devices(true)

        when:
        script.toolDeviceHealthCheck([includeTroubleshooting: value, identifyHub: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('includeTroubleshooting must be a boolean')
        hubGet.calls.isEmpty()

        where:
        value << ['true', 1]
    }

    @Unroll
    def 'dispatch through #outer returns the Troubleshooting Center section'() {
        given:
        settingsMap.useGateways = outer != 'hub_get_device_health'
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }
        Map args = outer == 'hub_get_device_health' ? [includeTroubleshooting: true] :
            [tool: 'hub_get_device_health', args: [includeTroubleshooting: true]]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.troubleshootingCenter.findings*.deviceId == [1]
        inner.troubleshootingCenter.findingsWithheld == 2

        where:
        outer << ['hub_get_device_health', 'hub_read_diagnostics', 'hub_manage_diagnostics']
    }

    def 'dispatch refuses a non-boolean includeTroubleshooting as a tool error'() {
        given:
        settingsMap.useGateways = true

        when:
        def response = mcpDriver.callTool('hub_read_diagnostics',
            [tool: 'hub_get_device_health', args: [includeTroubleshooting: 'yes']])

        then:
        response.result.isError == true
        response.toString().contains('includeTroubleshooting must be a boolean')
        !hubGet.calls.any { it.path == CHECKINS }
    }
}
