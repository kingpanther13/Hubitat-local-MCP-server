package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Unroll
import support.TestDevice
import support.ToolSpecBase

class ToolCommandParameterTypesSpec extends ToolSpecBase {
    @Unroll
    def 'an argument declared #type reaches the hub in the form it takes: #input (#path)'() {
        given:
        def received = []
        if (path == 'bypass') {
            settingsMap.bypassDeviceAllowlist = true
        } else {
            def device = new TestDevice(id: 10, name: 'Fixture', supportedCommands: [[name: 'probe', arguments: [type]]])
            device.metaClass.probe = { value -> throw new AssertionError('SDK command must not execute') }
            if (path == 'selected') settingsMap.selectedDevices = [device]
            else childDevicesList << device
        }
        hubGet.register('/device/fullJson/10') { JsonOutput.toJson([
            device: [id: 10, name: 'Fixture'],
            commands: [[name: 'probe', parameters: [[name: 'value', type: type]]]]
        ]) }
        script.metaClass.hubInternalPostJson = { String url, String body, int timeout = 420, boolean retry = false ->
            assert url == '/device/runmethod'
            def payload = new JsonSlurper().parseText(body)
            assert payload.id == 10
            assert payload.method == 'probe'
            assert payload.args[0].type == (type ?: (expected instanceof Number ? 'NUMBER' : 'STRING'))
            received << payload.args[0].value
            [success: true]
        }

        when:
        def result = script.toolSendCommand('10', 'probe', [input], null, null, null, false)

        then:
        result.success == true
        result.parameters == [expected]
        received == [expected]
        received[0].getClass() == expected.getClass()

        where:
        [path, type, input, expected] << ['selected', 'child', 'bypass'].collectMany { path ->
            [
                ['STRING', '6858', '6858'],
                ['STRING', '0007', '0007'],
                ['STRING', '3.14', '3.14'],
                ['STRING', '{"a":1}', '{"a":1}'],
                ['STRING', '[1,2]', '[1,2]'],
                ['ENUM', '01', '01'],
                ['NUMBER', '75', '75'],
                ['NUMBER', 75, 75],
                ['number', '75', '75'],
                ['COLOR_MAP', '{"hue":1}', '{"hue":1}'],
                ['COLOR_MAP', [hue: 1], '{"hue":1}'],
                ['DATE', '2026-01-02', '2026-01-02'],
                ['JSON_OBJECT', '{"a":1}', '{"a":1}'],
                ['JSON_OBJECT', [a: 1], '{"a":1}'],
                ['JSON_OBJECT', [1, 2], '[1,2]'],
                [null, '75', 75],
                [null, '{"a":1}', '{"a":1}'],
                [null, [a: 1], '{"a":1}'],
                [null, 'on', 'on'],
            ].collect { [path] + it }
        }
    }

    def 'serialized argument array respects declared text before legacy embedded JSON repair'() {
        expect:
        script.normalizeCommandParams('["0007","{\\"a\\":1}"]', ['STRING', 'STRING']) == ['0007', '{"a":1}']
    }

    @Unroll
    def 'an array the hub could not parse is split by the declared types #types: #raw'() {
        expect:
        script.normalizeCommandParams(raw, types) == expected

        where:
        raw                                    | types                 || expected
        '["{"hue":120,"saturation":50}"]'      | ['COLOR_MAP']         || ['{"hue":120,"saturation":50}']
        '["{"a":1}"]'                          | ['JSON_OBJECT']       || ['{"a":1}']
        '["say "a","b" now"]'                  | ['STRING']            || ['say "a","b" now']
        '["{"hue":1}","5"]'                    | ['COLOR_MAP', 'NUMBER'] || ['{"hue":1}', '5']
        'plain'                                | ['STRING']            || ['plain']
    }
}
