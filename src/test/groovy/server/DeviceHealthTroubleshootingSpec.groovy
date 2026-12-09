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
    // History times are epoch ms; the harness clock (now()) is 2009-02-13T23:31:30Z.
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
                    affectedApps: [[disabled: false, id: 55, label: 'Porch Lights']]],
                [id: ZIGBEE_ID, findingType: 'zigbeePossibleInterference', deviceId: null,
                    title: 'Another Zigbee network is nearby', severity: 'warning', subtitle: 'Zigbee radio',
                    explanation: 'A nearby Zigbee network shares this channel.', observedAt: '2026-11-19T05:57:00+0000',
                    metrics: [[label: 'Channel', value: '25'], [label: 'Received signal', value: '-45 dBm']],
                    recommendations: ['Consider moving the hub to a different Zigbee channel.'], affectedApps: []]
            ],
            history: [
                history('radio:zwaveUnhealthy', 'zwaveRadioUnhealthy', 1234519200000L, null),
                history('device:silentDevice:1', 'silentDevice', 1234224000000L, 1234555200000L),
                history('device:silentDevice:1', 'silentDevice', 1234558800000L, null),
                history('app:missingSubscriptions:55', 'missingSubscriptions', 1230768000000L, 1230854400000L),
                history('app:missingSubscriptions:55', 'missingSubscriptions', 1231113600000L, 1234396800000L),
                history('device:lowBattery:8', 'lowBattery', 1233446400000L, 1234560690000L),
                history(ZIGBEE_ID, 'zigbeePossibleInterference', 1234501200000L, null),
                history('cloud:offline', 'cloudOffline', 1234486800000L, 'not a time')
            ],
            settings: [backgroundMonitoringEnabled: true, checkinThresholdHours: 24, lowBatteryWarningPercent: 20,
                lowBatteryCriticalPercent: 10, zWaveWeakRssiThreshold: -95, zWaveRouteChangesThreshold: 10,
                zigbeeWeakRssiThreshold: -85, zigbeeWeakLqiThreshold: 80, excludedDeviceIds: [1, 7],
                ignoredRuleTriggerAppIds: [55], onDemandDeviceIds: [7],
                snoozedUntil: ['device:silentDevice:1': 1894934626181L, 'device:silentDevice:7': 1894934626181L,
                               'device:network:7': 1894934626181L, 'app:missingSubscriptions:55': 1894934626181L,
                               (ZIGBEE_ID): 1894934626181L]]
        ]
    }

    static final String ZIGBEE_ID = 'radio:zigbeeNearby:25:00124B0001ABCDEF'

    private static Map history(String findingId, String type, firstSeenAt, resolvedAt) {
        [id: "${findingId}:${firstSeenAt}".toString(), findingId: findingId, findingType: type, title: "${type} title".toString(),
            firstSeenAt: firstSeenAt, lastSeenAt: resolvedAt ?: 1234566000000L, resolvedAt: resolvedAt]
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

    def 'with bypass ON every finding passes through and history and keys outside the projection are dropped'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])
        def tc = result.troubleshootingCenter

        then:
        hubGet.calls.count { it.path == CHECKINS } == 1
        tc.keySet() as List == ['findingsWithheld', 'generatedAt', 'thresholdHours', 'monitoredDeviceCount', 'findings', 'appFindings',
                                'generalFindings', 'settings', 'backgroundScanIntervalHours', 'lastBackgroundScanAt']
        tc.findings*.deviceId == [1, 7]
        tc.findings[0].deviceName == 'Kitchen Motion'
        tc.appFindings*.appId == [55]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy', 'device:network:7', ZIGBEE_ID]
        tc.settings.excludedDeviceIds == [1, 7]
        tc.settings.snoozedUntil.size() == 5
        tc.findingsWithheld == 0
        !tc.containsKey('recentlyResolved')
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
        tc.generalFindings[2].snoozedUntil == 1894934626181L
    }

    def 'each finding carries firstSeenAt from its history entry: the open one for a reopened finding, else the latest'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].firstSeenAt == 1234558800000L
        !tc.findings[1].containsKey('firstSeenAt')
        tc.appFindings[0].firstSeenAt == 1231113600000L
        tc.generalFindings[0].firstSeenAt == 1234519200000L
        !tc.generalFindings[1].containsKey('firstSeenAt')
        tc.generalFindings[2].firstSeenAt == 1234501200000L
    }

    def 'the open history entry wins even when a resolved one started later'() {
        given:
        devices(true)
        def reply = checkins()
        reply.history = [history('device:silentDevice:1', 'silentDevice', 1234562400000L, 1234564200000L),
                         history('device:silentDevice:1', 'silentDevice', 1234558800000L, null)]
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].firstSeenAt == 1234558800000L
    }

    @Unroll
    def 'with #label no finding carries firstSeenAt and recentlyResolved is empty'() {
        given:
        devices(true)
        def reply = checkins()
        if (history == null) reply.remove('history') else reply.history = history
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 24]).troubleshootingCenter

        then:
        (tc.findings + tc.appFindings + tc.generalFindings).every { !it.containsKey('firstSeenAt') }
        tc.recentlyResolved == []
        tc.findingsWithheld == 0

        where:
        label           | history
        'no history'    | null
        'empty history' | []
    }

    @Unroll
    def 'resolvedSinceHours=#hours lists entries resolved in the window, newest first, skipping unparseable times'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: hours]).troubleshootingCenter

        then:
        tc.recentlyResolved*.findingId == expected
        tc.recentlyResolved.every { it.keySet() as List == ['findingId', 'findingType', 'title', 'firstSeenAt', 'resolvedAt'] }
        tc.findingsWithheld == 0

        where:
        hours | expected
        1     | []
        2.5   | ['device:lowBattery:8']
        24    | ['device:lowBattery:8', 'device:silentDevice:1']
        48    | ['device:lowBattery:8', 'device:silentDevice:1', 'app:missingSubscriptions:55']
    }

    def 'with bypass OFF out-of-scope device findings and their settings entries are withheld'() {
        given:
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings*.deviceId == [1]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy', ZIGBEE_ID]
        tc.generalFindings[1].snoozedUntil == 1894934626181L
        tc.findingsWithheld == 2
        tc.keySet().first() == 'findingsWithheld'
        tc.appFindings*.appId == [55]
        tc.settings.excludedDeviceIds == [1]
        tc.settings.onDemandDeviceIds == []
        tc.settings.ignoredRuleTriggerAppIds == [55]
        tc.settings.snoozedUntil.keySet() == ['device:silentDevice:1', 'app:missingSubscriptions:55', ZIGBEE_ID] as Set
        tc.settings.lowBatteryWarningPercent == 20
        !tc.containsKey('history')
    }

    def 'with bypass OFF recentlyResolved entries for out-of-scope devices are withheld and counted'() {
        given:
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 48]).troubleshootingCenter

        then:
        tc.recentlyResolved*.findingId == ['device:silentDevice:1', 'app:missingSubscriptions:55']
        tc.findingsWithheld == 3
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
        tc.findingsWithheld == 0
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
        e.message.contains("includeTroubleshooting must be a boolean (got ${value})")
        hubGet.calls.isEmpty()

        where:
        value << ['true', 1]
    }

    @Unroll
    def 'resolvedSinceHours #label is refused before any hub read'() {
        given:
        devices(true)

        when:
        script.toolDeviceHealthCheck(args + [identifyHub: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(message)
        hubGet.calls.isEmpty()

        where:
        label                               | args                                                     | message
        'without includeTroubleshooting'    | [resolvedSinceHours: 24]                                 | 'needs includeTroubleshooting=true'
        'with includeTroubleshooting=false' | [resolvedSinceHours: 24, includeTroubleshooting: false]  | 'needs includeTroubleshooting=true'
        '0'                                 | [resolvedSinceHours: 0, includeTroubleshooting: true]    | 'above 0 and at most 168'
        'negative'                          | [resolvedSinceHours: -1, includeTroubleshooting: true]   | 'above 0 and at most 168'
        '200'                               | [resolvedSinceHours: 200, includeTroubleshooting: true]  | 'above 0 and at most 168'
        'a string'                          | [resolvedSinceHours: '24', includeTroubleshooting: true] | 'above 0 and at most 168'
    }

    def 'resolvedSinceHours=168 is accepted'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        expect:
        script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 168]).troubleshootingCenter.recentlyResolved.size() == 3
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
        response.toString().contains('includeTroubleshooting must be a boolean (got yes)')
        !hubGet.calls.any { it.path == CHECKINS }
    }

    @Unroll
    def 'dispatch through #outer refuses resolvedSinceHours #inner as a tool error'() {
        given:
        settingsMap.useGateways = outer != 'hub_get_device_health'
        Map args = outer == 'hub_get_device_health' ? inner : [tool: 'hub_get_device_health', args: inner]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.error == null
        response.result.isError == true
        response.toString().contains(message)
        !hubGet.calls.any { it.path == CHECKINS }

        where:
        outer                    | inner                                                   | message
        'hub_get_device_health'  | [resolvedSinceHours: 24]                                | 'needs includeTroubleshooting=true'
        'hub_get_device_health'  | [resolvedSinceHours: 0, includeTroubleshooting: true]   | 'above 0 and at most 168'
        'hub_read_diagnostics'   | [resolvedSinceHours: 24]                                | 'needs includeTroubleshooting=true'
        'hub_read_diagnostics'   | [resolvedSinceHours: 200, includeTroubleshooting: true] | 'above 0 and at most 168'
    }
}
