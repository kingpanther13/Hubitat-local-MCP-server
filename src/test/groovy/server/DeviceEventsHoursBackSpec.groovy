package server

import groovy.json.JsonOutput
import support.ToolSpecBase

/**
 * hub_list_device_events hoursBack (libraries/mcp-devices-lib.groovy: toolGetDeviceHistory,
 * _resolveSinceWindow): a fractional window works, a value outside (0, 168] or not a
 * number is a validation error raised before any history read, and since makes hoursBack ignored.
 */
class DeviceEventsHoursBackSpec extends ToolSpecBase {

    private String ago(int minutes) {
        new Date(script.now() - minutes * 60000L).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
    }

    private void locationEvents() {
        hubGet.register('/logs/eventsJson') { params ->
            JsonOutput.toJson([[name: 'mode', value: 'Night', descriptionText: 'recent', date: ago(20)],
                               [name: 'mode', value: 'Day', descriptionText: 'older', date: ago(50)]])
        }
        hubGet.register('/hub/eventsJson') { params -> '[]' }
    }

    def "a fractional hoursBack bounds the window"() {
        given:
        locationEvents()

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 0.5G])

        then:
        result.events*.description == ['recent']
        result.hoursBack == 0.5G
        result.sinceMode == 'relative'
    }

    def "hoursBack 168 is still accepted"() {
        given:
        locationEvents()

        expect:
        script.toolGetDeviceHistory([hoursBack: 168]).count == 2
    }

    def "hoursBack outside (0, 168] or not a number is refused before any read (#value)"() {
        when:
        script.toolGetDeviceHistory([hoursBack: value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('hoursBack must be a number greater than 0 and at most 168')
        hubGet.calls.isEmpty()

        where:
        value << [0, -1, 168.5G, 500, '12']
    }

    def "hoursBack is ignored, not refused, when since is given (#value)"() {
        given:
        locationEvents()

        when:
        def result = script.toolGetDeviceHistory([since: script.now() - 30 * 60000L, hoursBack: value])

        then:
        result.events*.description == ['recent']
        result.sinceMode == 'explicit'
        !result.containsKey('hoursBack')

        where:
        value << [500, 0]
    }

    def "dispatch accepts a fractional hoursBack (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        locationEvents()

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [hoursBack: 0.5])

        then:
        response.error == null
        !response.result.isError
        mcpDriver.parseInner(response).events*.description == ['recent']

        where:
        useGateways << [true, false]
    }

    def "dispatch maps an out-of-range hoursBack to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [hoursBack: 200])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('at most 168')

        where:
        useGateways << [true, false]
    }

    def "the schema declares hoursBack as a number and says what appId lists"() {
        when:
        def tool = script.getAllToolDefinitions().find { it.name == 'hub_list_device_events' }

        then:
        tool.inputSchema.properties.hoursBack.type == 'number'
        tool.description.contains('A command an app sends is not an event of that app')
    }
}
