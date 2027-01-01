package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.TestDevice
import support.ToolSpecBase

// Native device reads (libraries/mcp-devices-lib.groovy): allowlist gating before any fetch, hub_get_device
// waitFor polling, numeric and credential values, hub_list_device_events row provenance, its hoursBack window and
// its cursor pages in the recent, device-window, app and location modes.
class ToolNativeDeviceReadsSpec extends ToolSpecBase {
    private Map nativeModel

    // hub_get_device(waitFor) on device 10.
    private Map wait(Map waitFor) { script.toolGetDevice('10', 'summary', null, null, null, waitFor) }

    private void fixture(String ownership) {
        def sdk = new TestDevice(id: 10, name: 'Stale SDK name',
            capabilities: [[name: 'Switch']], supportedCommands: [[name: 'on']],
            supportedAttributes: [[name: 'switch', dataType: 'ENUM']], attributeValues: [switch: 'off'])
        sdk.metaClass.currentValue = { String attribute -> throw new AssertionError('SDK values must not be read') }
        sdk.metaClass.getCurrentStates = { throw new AssertionError('SDK states must not be read') }
        sdk.metaClass.events = { Map options -> throw new AssertionError('SDK events must not be read') }
        sdk.metaClass.eventsSince = { Date since, Map options -> throw new AssertionError('SDK history must not be read') }
        sdk.metaClass.getSupportedAttributes = { throw new AssertionError('SDK declarations must not be read') }
        sdk.metaClass.getSupportedCommands = { throw new AssertionError('SDK commands must not be read') }
        sdk.metaClass.getCapabilities = { throw new AssertionError('SDK capabilities must not be read') }
        if (ownership == 'selected') settingsMap.selectedDevices = [sdk]
        if (ownership == 'child') childDevicesList << sdk
        nativeModel = [device: [id: 10, name: 'Native fixture', label: null, capabilities: ['Switch'],
                               currentStates: [switch: [value: 'on', dataType: 'ENUM']]],
                       commands: [[name: 'on', arguments: []]]]
        hubGet.register('/device/fullJson/10') { JsonOutput.toJson(nativeModel) }
        hubGet.register('/device/eventsJson/10') { JsonOutput.toJson([
            [name: 'switch', value: 'on', date: '2026-09-10T10:01:00+0000', descriptionText: 'turned on']
        ]) }
    }

    @Unroll
    def '#operation reads #ownership device natively with bypass #bypass'() {
        given:
        settingsMap.bypassDeviceAllowlist = bypass
        fixture(ownership)

        when:
        def result
        switch (operation) {
            case 'summary': result = script.toolGetDevice('10'); break
            case 'wait': result = wait([attribute: 'switch', expectedValue: 'on']); break
            case 'events': result = script.toolGetDeviceEvents('10', 10); break
            case 'history': result = script.toolGetDeviceHistory([deviceId: '10', since: '2026-09-10T10:00:00Z']); break
        }

        then:
        switch (operation) {
            case 'summary':
                assert result.name == 'Native fixture'
                assert result.attributes.find { it.name == 'switch' }.value == 'on'
                break
            case 'wait':
                assert result.waitFor.converged == true && result.waitFor.finalValue == 'on'
                assert result.attributes.find { it.name == 'switch' }.value == 'on'
                break
            default:
                assert result.count == 1
                assert result.events[0].value == 'on'
        }

        where:
        [operation, ownership, bypass] << ['summary', 'wait', 'events', 'history'].collectMany { op ->
            ['selected', 'child'].collectMany { owner -> [false, true].collect { enabled -> [op, owner, enabled] } }
        }
    }

    @Unroll
    def '#operation denies unselected device before native fetch when bypass disabled'() {
        given:
        fixture('unselected')
        settingsMap.bypassDeviceAllowlist = false

        when:
        switch (operation) {
            case 'summary': script.toolGetDevice('10'); break
            case 'wait': wait([attribute: 'switch', expectedValue: 'on']); break
            case 'events': script.toolGetDeviceEvents('10', 10); break
            case 'history': script.toolGetDeviceHistory([deviceId: '10', hoursBack: 1]); break
        }

        then:
        thrown(IllegalArgumentException)
        !hubGet.calls.any { it.path.startsWith('/device/') }

        where:
        operation << ['summary', 'wait', 'events', 'history']
    }

    @Unroll
    def 'native access rejects nonnumeric device path #deviceId before HTTP'() {
        given:
        settingsMap.bypassDeviceAllowlist = true

        when:
        script.toolGetDevice(deviceId, 'summary', null, null, null, [attribute: 'switch', expectedValue: 'on'])

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.empty

        where:
        deviceId << ['../sysDriverByIdJson/430', '10/../../device/delete/10', '10?other=1',
                     '10#fragment', '%2e%2e%2f', 'abc', '-1', '1.5']
    }

    @Unroll
    def 'a disable is not confirmed by an unreadable disabled flag #disabled'() {
        given:
        fixture('selected')
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            posts << path
            nativeModel.device.disabled = disabled
            [success: true]
        }

        when:
        def result = script.toolUpdateDevice([deviceId: '10', fields: [enabled: false]])

        then:
        posts == ['/device/disable']
        result.success == false
        result.changes.empty
        result.errors*.property == ['enabled']

        where:
        disabled << [null, '', 'unknown', 0, [:], []]
    }

    def 'a native read failure during a wait is a read error rather than a never reported attribute'() {
        given: 'the summary read lands, every later check fails'
        fixture('selected')
        int reads = 0
        hubGet.register('/device/fullJson/10') {
            if (++reads > 1) throw new IOException('unreachable')
            JsonOutput.toJson(nativeModel)
        }

        when:
        def result = wait([attribute: 'switch', expectedValue: 'off', timeoutMs: 100, pollIntervalMs: 50])

        then: 'the summary comes from the last read that landed'
        result.attributes.find { it.name == 'switch' }.value == 'on'
        result.waitFor.converged == false
        result.waitFor.readError == true
        !result.waitFor.neverReported
        reads > 1
    }

    def 'a failed first read is a tool error, not a wait'() {
        given:
        fixture('selected')
        hubGet.register('/device/fullJson/10') { throw new IOException('unreachable') }

        when:
        def result = wait([attribute: 'switch', expectedValue: 'on', timeoutMs: 100, pollIntervalMs: 100])

        then:
        result.success == false
        result.error.contains('/device/fullJson/10')
        !result.containsKey('waitFor')
    }

    @Unroll
    def 'a request deadline already reached stops the #label poll after one read and says so'() {
        given:
        settingsMap.bypassDeviceAllowlist = true
        fixture('selected')
        hubGet.register('/hub2/devicesList') { JsonOutput.toJson([devices: [10, 11].collect { [data: [id: it, name: "D${it}".toString(), currentStates: [[key: 'switch', value: 'on']]]] }]) }
        def spec = script._waitForSpec([attribute: 'switch', expectedValue: 'off', timeoutMs: 20000], page, 60000, 200)

        when:
        def result = script._waitForCore(spec, ids, page, null, script.now() - 1L)

        then:
        result.converged == false
        result.timedOut == true
        result.budgetStopped == true
        result.polledCount == 1
        hubGet.calls.size() == 1

        where:
        label    | page  | ids
        'single' | false | ['10']
        'multi'  | true  | ['10', '11']
    }

    def 'with no request deadline the engine keeps its own timeout and reports no budget stop'() {
        given:
        fixture('selected')

        when:
        def result = script._waitForCore(script._waitForSpec([attribute: 'switch', expectedValue: 'off', timeoutMs: 100, pollIntervalMs: 100], false, 60000, 200), ['10'], false, null, null)

        then:
        result.timedOut == true
        !result.containsKey('budgetStopped')
    }

    def 'native numeric values retain their numeric JSON type in summaries attributes and polling'() {
        given:
        fixture('selected')
        nativeModel.device.currentStates = [temperature: [value: '74.29', numberValue: 74.29, dataType: 'NUMBER']]

        expect:
        script.toolGetDevice('10').attributes[0].value == 74.29
        wait([attribute: 'temperature', expectedValue: '74.29']).waitFor.finalValue == 74.29
    }

    @Unroll
    def 'lockCodes reads masked=#hide in the summary, a command snapshot and the event rows; a wait on it is refused only while masked'() {
        given:
        fixture('selected')
        settingsMap.redactCredentials = hide
        String stored = '{"1":{"name":"Guest","code":"1234"}}'
        nativeModel.device.currentStates.lockCodes = [value: stored, dataType: 'STRING']
        hubGet.register('/device/eventsJson/10') { JsonOutput.toJson([
            [name: 'lockCodes', value: stored, date: '2026-09-10T10:02:00+0000', descriptionText: "lockCodes is ${stored}".toString()],
            [name: 'switch', value: 'on', date: '2026-09-10T10:01:00+0000', descriptionText: 'turned on']
        ]) }
        def shown = hide ? script._appConfigRedactedMarker() : stored

        when:
        def summary = script.toolGetDevice('10')
        def poll = null
        String pollRefusal = null
        try { poll = wait([attribute: 'lockCodes', expectedValue: stored]).waitFor }
        catch (IllegalArgumentException e) { pollRefusal = e.message }
        def snapshot = script._snapshotBypassDeviceState('10', 'fixture')
        def events = script.toolGetDeviceEvents('10', 10).events
        def history = script.toolGetDeviceHistory([deviceId: '10', since: '2026-09-10T10:00:00Z']).events

        then:
        summary.attributes.find { it.name == 'lockCodes' }.value == shown
        summary.attributes.find { it.name == 'switch' }.value == 'on'
        hide ? (poll == null && pollRefusal.contains('Cannot wait for a value of lockCodes')) : (pollRefusal == null && poll.converged == true && poll.finalValue == stored)
        snapshot.lockCodes.value == shown
        snapshot.switch.value == 'on'

        and: 'an event row hides the value and the description that repeats it'
        [events, history].every { rows ->
            def code = rows.find { it.name == 'lockCodes' }
            code.value == shown && code.description == (hide ? shown : "lockCodes is ${stored}".toString()) &&
                rows.find { it.name == 'switch' }.description == 'turned on'
        }

        where:
        hide << [true, false]
    }

    @Unroll
    def 'waitFor.finalValue masks a URL secret while the wait compares the stored value (#surface, Hide #hide)'() {
        given:
        fixture('selected')
        settingsMap.redactCredentials = hide
        String stored = 'http://u:I607WPW@h.invalid/snap?token=I607WTOK'
        nativeModel.device.currentStates.image = [value: stored, dataType: 'STRING']
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }
        Closure run = { String expected ->
            Map w = [attribute: 'image', expectedValue: expected, timeoutMs: 100, pollIntervalMs: 50]
            surface == 'hub_get_device' ? wait(w) : script.toolSendCommand('10', 'on', [], w)
        }
        String shown = hide ? 'http://u:***redacted (password)***@h.invalid/snap?token=***redacted (password)***' : stored

        when:
        def right = run(stored)
        def wrong = run('http://u:WRONG@h.invalid/snap?token=NOPE')

        then:
        right.waitFor.finalValue == shown
        wrong.waitFor.finalValue == shown
        right.waitFor.converged == true
        wrong.waitFor.converged == false
        surface != 'hub_get_device' || right.attributes.find { it.name == 'image' }.value == right.waitFor.finalValue
        JsonOutput.toJson([right.waitFor.finalValue, wrong.waitFor.finalValue, right.attributes, right.state]).contains('I607W') == !hide

        where:
        [surface, hide] << [['hub_get_device', 'hub_call_device_command'], [true, false]].combinations()
    }

    @Unroll
    def 'location and app event rows mask URL secrets and credential-named values as device rows do (Hide #hide)'() {
        given:
        settingsMap.redactCredentials = hide
        String url = 'http://u:I607EPW@h.invalid/?apikey=I607EKEY'
        List rows = [[name: 'variable:feedUrl', value: url, descriptionText: "feedUrl is ${url}".toString(), date: '2026-09-10T10:02:00.000+0000', isStateChange: true],
                     [name: 'variable:apiToken', value: 'I607ETOKVAL', descriptionText: 'apiToken is I607ETOKVAL', date: '2026-09-10T10:01:00.000+0000', isStateChange: true]]
        hubGet.register('/logs/eventsJson') { JsonOutput.toJson(rows) }
        hubGet.register('/hub/eventsJson') { JsonOutput.toJson([]) }
        hubGet.register('/installedapp/eventsJson/974') { JsonOutput.toJson(rows) }
        script.metaClass.getAppByAppId = { Long id -> id == 974L ? [id: id] : null }
        String marker = script._appConfigRedactedMarker()
        String shownUrl = hide ? 'http://u:***redacted (password)***@h.invalid/?apikey=***redacted (password)***' : url

        when:
        def location = script.toolGetDeviceHistory([since: '2026-09-10T10:00:00Z'])
        def app = script.toolGetDeviceHistory([appId: 974, since: '2026-09-10T10:00:00Z'])

        then:
        [location, app].every { result ->
            def feed = result.events.find { it.name == 'variable:feedUrl' }
            def token = result.events.find { it.name == 'variable:apiToken' }
            feed.value == shownUrl && feed.description == "feedUrl is ${shownUrl}".toString() &&
                token.value == (hide ? marker : 'I607ETOKVAL') && token.description == (hide ? marker : 'apiToken is I607ETOKVAL')
        }
        JsonOutput.toJson([location, app]).contains('I607E') == !hide

        where:
        hide << [true, false]
    }

    @Unroll
    def 'a wait for a credential-named attribute is refused before any read while redaction is on (#surface)'() {
        given:
        fixture('selected')
        nativeModel.device.currentStates.lockCodes = [value: '{"1":{"code":"1234"}}', dataType: 'STRING']
        def commands = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> commands << path; [success: true] }
        hubGet.calls.clear()

        when:
        if (surface == 'hub_get_device') wait([attribute: 'lockCodes', expectedValue: '{"1":{"code":"1234"}}'])
        else if (surface == 'hub_list_devices') script.toolListDevices([deviceIds: ['10'], waitFor: [attribute: 'lockCodes', expectedValue: 'x']])
        else script.toolSendCommand('10', 'on', [], [attribute: 'lockCodes', expectedValue: '{"1":{"code":"1234"}}'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Cannot wait for a value of lockCodes')
        commands.empty
        surface == 'hub_call_device_command' || hubGet.calls.empty

        where:
        surface << ['hub_get_device', 'hub_list_devices', 'hub_call_device_command']
    }

    def 'with redaction off a wait for a credential-named attribute matches the stored value'() {
        given:
        fixture('selected')
        settingsMap.redactCredentials = false
        nativeModel.device.currentStates.lockCodes = [value: 'x1', dataType: 'STRING']

        expect:
        wait([attribute: 'lockCodes', expectedValue: 'x1']).waitFor.converged == true
    }

    def 'unreported attribute discovery stays empty while a wait on one stays distinguishable from fetch failure'() {
        given:
        fixture('selected')
        nativeModel.device.currentStates = [:]

        when:
        def summary = script.toolGetDevice('10')
        def waited = wait([attribute: 'learnedCode', expectedValue: 'x', timeoutMs: 100, pollIntervalMs: 50])

        then:
        summary.attributes == []
        waited.waitFor.finalValue == null
        waited.waitFor.neverReported == true
        !waited.waitFor.readError
        !waited.error
    }

    // Real wire shapes: /device/eventsJson renders producedBy and triggered as HTML (triggered keeps each subscribed
    // handler method), and /activity/events gives the same causes as fields, keyed by the event id.
    private static final String BUTTON_RULE_LINK = "<a href='/installedapp/configure/173' target='_blank' class='text-base'>Test Button: button 1 pushed</a>"
    private static final String BUTTON_TRIGGERED = "<ul class='pr-0 mb-0 -mx-2'><li class='pb-1'><a href='/installedapp/configure/173' target='_blank'>Test Button: button 1 pushed</a> (allHandlerX)</li><li>\n<a href='/installedapp/configure/62' target='_blank'>Maker API</a> (eventHandler)</li><li>\nUnknown app</li></ul>"
    private static final Map RULE = [href: '/installedapp/configure/173', key: 'APP-173', label: 'Test Button: button 1 pushed']

    private static Map feedRow(id, String name, Map producer, List triggered = []) {
        [id: id.toString(), time: 1798746529589L, device: 10, name: name, value: 'on', unit: null, type: null, oldest: false,
         producer: producer == null ? null : producer + [copyright: 'Copyright 2026 Hubitat Inc. All Rights Reserved.'], requester: null, triggered: triggered]
    }

    private void registerEvents(List rows, List feed = null) {
        hubGet.register('/device/eventsJson/10') { JsonOutput.toJson(rows) }
        if (feed != null) hubGet.register('/activity/events') { params -> JsonOutput.toJson([events: feed, more: false]) }
    }

    def 'command events, which the feed leaves out, name the producing app from the event page'() {
        given: 'live: the feed has the switch event and not the command'
        fixture('selected')
        registerEvents([
            [id: 2, name: 'switch', value: 'on', unit: null, descriptionText: 'Lamp was turned on', source: 'DEVICE', type: 'digital',
             date: '2026-09-23T07:20:37.330-0400', producedBy: BUTTON_RULE_LINK, triggered: '', isStateChange: true,
             physical: false, digital: false, deviceId: 10],
            [id: 1, name: 'command-on', value: null, unit: null, descriptionText: 'Command called: on()', source: 'DEVICE', type: 'command',
             date: '2026-09-23T07:20:37.300-0400', producedBy: BUTTON_RULE_LINK, triggered: '', isStateChange: false,
             physical: false, digital: false, deviceId: 10]
        ], [feedRow(2, 'switch', RULE)])

        when:
        def recent = script.toolGetDeviceEvents('10', 10)
        def windowed = script.toolGetDeviceHistory([deviceId: '10', since: '2026-09-23T07:00:00.000-0400', attribute: 'command-on'])

        then: 'the rule app is named and chainable by appId; an empty triggered is omitted'
        recent.events[1].name == 'command-on'
        recent.events[1].type == 'command'
        recent.events[1].producedBy == [name: 'Test Button: button 1 pushed', appId: 173]
        !recent.events[1].containsKey('triggered')
        recent.events[0].type == 'digital'
        recent.events[0].producedBy == [name: 'Test Button: button 1 pushed', appId: 173]
        !recent.containsKey('provenanceError')
        hubGet.calls.find { it.path == '/activity/events' }.params == [device: '10', attributes: 'all']

        and: 'the windowed branch maps rows through the same shape'
        windowed.count == 1
        windowed.events[0].producedBy == [name: 'Test Button: button 1 pushed', appId: 173]
        windowed.events[0].type == 'command'
    }

    def 'a button event lists the apps it fired from the feed, each with the handler the event page names'() {
        given:
        fixture('selected')
        registerEvents([
            [id: 3, name: 'pushed', value: '1', unit: null, descriptionText: 'Test Button button 1 was pushed', source: 'DEVICE', type: 'physical',
             date: '2026-09-23T07:20:36.920-0400', producedBy: "<a href='/device/edit/10' target='_blank' class='text-base'>Test Button</a>",
             triggered: BUTTON_TRIGGERED, isStateChange: true, physical: false, digital: false, deviceId: 10]
        ], [feedRow(3, 'pushed', [href: '/device/edit/10', key: 'DEV-10', label: 'Test Button'],
                    [[key: 'APP-173', label: RULE.label], [key: 'APP-62', label: 'Maker API'], [key: 'APP-4154', label: 'Unknown app']])])

        when:
        def event = script.toolGetDeviceEvents('10', 10).events[0]

        then: 'device producers carry a string deviceId; an app the event page calls Unknown app keeps its appId'
        event.type == 'physical'
        event.producedBy == [name: 'Test Button', deviceId: '10']
        event.triggered == [
            [name: 'Test Button: button 1 pushed', appId: 173, handler: 'allHandlerX'],
            [name: 'Maker API', appId: 62, handler: 'eventHandler'],
            [name: 'Unknown app', appId: 4154]
        ]
    }

    // Live on a C-7: HSM's label carries its status as HTML, in the event page's links and the feed's labels alike.
    private static final String HSM_LABEL = "Hubitat® Safety Monitor<span class='text-hubitat-warning'> Intrusion Disarmed</span>"

    def 'an app label with HTML in it reads as text in producedBy and triggered (#path)'() {
        given:
        fixture('selected')
        registerEvents([
            [id: 4, name: 'switch', value: 'off', unit: null, descriptionText: 'Lamp was turned off', source: 'DEVICE', type: 'digital',
             date: '2026-09-23T07:20:37.330-0400', producedBy: "<a href='/installedapp/configure/2093' target='_blank' class='text-base'>${HSM_LABEL}</a>",
             triggered: "<ul class='pr-0 mb-0 -mx-2'><li class='pb-1'><a href='/installedapp/configure/2093' target='_blank'>${HSM_LABEL}</a> (switchHandler)</li></ul>",
             isStateChange: true, physical: false, digital: false, deviceId: 10]
        ], feed ? [feedRow(4, 'switch', [href: '/installedapp/configure/2093', key: 'APP-2093', label: HSM_LABEL],
                           [[key: 'APP-2093', label: HSM_LABEL]])] : [])

        when:
        def event = script.toolGetDeviceEvents('10', 10).events[0]

        then:
        event.producedBy == [name: 'Hubitat® Safety Monitor Intrusion Disarmed', appId: 2093]
        event.triggered == [[name: 'Hubitat® Safety Monitor Intrusion Disarmed', appId: 2093, handler: 'switchHandler']]

        where:
        path                      | feed
        'event page'              | false
        'activity feed'           | true
    }

    def 'the live feed and event page shapes join by event id'() {
        given: 'answers captured from a hub for one device'
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/5') { JsonOutput.toJson([device: [id: 5, label: 'BAT_E2E_KEEP_Configuration_StandaloneSDK', currentStates: [:]]]) }
        hubGet.register('/device/eventsJson/5') {
            '[{"id":9,"name":"lanProbeAck","value":"idle","unit":null,"descriptionText":null,"source":"DEVICE","type":null,"date":"2026-12-31T14:48:49.589-0500","producedBy":"<a href=\'/device/edit/5\' target=\'_blank\' class=\'text-base\'>BAT_E2E_KEEP_Configuration_StandaloneSDK</a>","triggered":"","isStateChange":true,"physical":false,"digital":false,"deviceId":5}]'
        }
        hubGet.register('/activity/events') { params ->
            '{"events":[{"id":"9","time":1798746529589,"device":5,"name":"lanProbeAck","value":"idle","unit":null,"type":null,"oldest":true,"producer":{"href":"/device/edit/5","key":"DEV-5","label":"BAT_E2E_KEEP_Configuration_StandaloneSDK","copyright":"Copyright 2026 Hubitat Inc. All Rights Reserved."},"requester":null,"triggered":[]}],"more":false}'
        }

        when:
        Map result = script.toolGetDeviceEvents('5', 10)

        then:
        result.events == [[name: 'lanProbeAck', value: 'idle', unit: null, description: null, date: '2026-12-31T14:48:49.589-0500', isStateChange: true,
                           producedBy: [name: 'BAT_E2E_KEEP_Configuration_StandaloneSDK', deviceId: '5']]]
        !result.containsKey('provenanceError')
    }

    def 'the feed is read page by page only as far as the events returned need'() {
        given: 'three rows; the feed holds the first on its first page and the second on its next'
        fixture('selected')
        List rows = (3..1).collect { [id: it, name: 'switch', value: 'on', descriptionText: "e${it}", date: '2026-09-23T07:00:00.000-0400'] }
        registerEvents(rows)
        Map first = feedRow(3, 'switch', RULE) + [time: 1790161200000L]  // the rows' own time
        hubGet.register('/activity/events') { params ->
            JsonOutput.toJson(params.before == null ? [events: [first], more: true] : [events: [feedRow(2, 'switch', [key: 'DEV-10', label: 'Lamp'])], more: true])
        }

        when:
        def events = script.toolGetDeviceEvents('10', 2).events

        then:
        events*.producedBy == [[name: RULE.label, appId: 173], [name: 'Lamp', deviceId: '10']]
        hubGet.calls.findAll { it.path == '/activity/events' }*.params == [[device: '10', attributes: 'all'], [device: '10', attributes: 'all', before: 1790161200000L, id: '3']]
    }

    def 'a feed that answers the same page again stops being read'() {
        given:
        fixture('selected')
        registerEvents([[id: 7, name: 'switch', value: 'on', descriptionText: 'on', date: '2026-09-23T07:00:00.000-0400']])
        int reads = 0
        hubGet.register('/activity/events') { params ->
            if (++reads > 5) throw new AssertionError('the feed kept being read')
            JsonOutput.toJson([events: [feedRow(8, 'switch', RULE)], more: true])
        }

        when:
        Map recent = script.toolGetDeviceEvents('10', 10)

        then:
        !recent.events[0].containsKey('producedBy') && !recent.containsKey('provenanceError')
        hubGet.calls.count { it.path == '/activity/events' } == 2
    }

    def 'when the feed cannot be read the causes come from the event page and the result says why'() {
        given:
        fixture('selected')
        registerEvents([[id: 9, name: 'switch', value: 'on', descriptionText: 'on', date: '2026-09-23T07:00:00.000-0400', producedBy: BUTTON_RULE_LINK, triggered: '']])
        hubGet.register('/activity/events') { params -> throw new support.HubHttpException(500, 'Server Error') }

        when:
        Map recent = script.toolGetDeviceEvents('10', 10)
        Map paged = script.toolGetDeviceEvents('10', 10, '')
        Map windowed = script.toolGetDeviceHistory([deviceId: '10', since: '2026-09-23T06:00:00.000-0400'])

        then:
        [recent, paged, windowed].every { Map r ->
            r.count == 1 && r.events[0].producedBy == [name: 'Test Button: button 1 pushed', appId: 173] &&
                r.provenanceError == "The hub's activity feed could not be read: status code: 500, reason phrase: Server Error. producedBy and triggered come from the event page instead, which names an app the hub no longer has without its id. Retry for the ids."
        }
    }

    def 'an event the feed leaves out takes its causes from the event page'() {
        given: 'live: the feed left out command events and hub variable events with long values that the event page listed'
        fixture('selected')
        registerEvents([[id: 9, name: 'variable', value: 'x' * 954, descriptionText: 'set', date: '2026-09-23T07:00:00.000-0400',
                         producedBy: "<a href='/device/edit/10' target='_blank' class='text-base'>Lamp</a>", triggered: BUTTON_TRIGGERED]])
        hubGet.register('/activity/events') { params -> JsonOutput.toJson([events: [feedRow(8, 'variable', RULE)], more: false]) }

        when:
        Map recent = script.toolGetDeviceEvents('10', 10)

        then:
        recent.events[0].producedBy == [name: 'Lamp', deviceId: '10']
        recent.events[0].triggered == [[name: 'Test Button: button 1 pushed', appId: 173, handler: 'allHandlerX'],
                                       [name: 'Maker API', appId: 62, handler: 'eventHandler'], [name: 'Unknown app']]
        !recent.containsKey('provenanceError')
    }

    def 'the feed stops being read once it is past an event it left out'() {
        given: 'a long feed: one page newer than the event, then pages older than it'
        fixture('selected')
        registerEvents([[id: 9, name: 'variable', value: 'x' * 954, descriptionText: 'set', date: '2026-09-23T07:00:00.000-0400',
                         producedBy: "<a href='/device/edit/10' target='_blank' class='text-base'>Lamp</a>", triggered: '']])
        int reads = 0
        hubGet.register('/activity/events') { params ->
            reads++
            long time = reads == 1 ? 1798746529589L : 1790000000000L - reads
            JsonOutput.toJson([events: [feedRow(100 - reads, 'variable', RULE) + [time: time]], more: true])
        }

        when:
        Map recent = script.toolGetDeviceEvents('10', 1)

        then:
        recent.events[0].producedBy == [name: 'Lamp', deviceId: '10']
        reads == 2
    }

    def 'rows without provenance keep the base event shape'() {
        given:
        fixture('selected')
        registerEvents([
            [name: 'switch', value: 'off', unit: null, descriptionText: 'turned off', source: 'DEVICE', type: null,
             date: '2026-09-23T07:00:00.000-0400', producedBy: '', triggered: '', isStateChange: true],
            [name: 'switch', value: 'on', descriptionText: 'turned on', date: '2026-09-23T06:00:00.000-0400']
        ])

        when:
        def events = script.toolGetDeviceEvents('10', 10).events

        then:
        events.every { it.keySet() == ['name', 'value', 'unit', 'description', 'date', 'isStateChange'] as Set }
    }

    // hub_list_device_events hoursBack: a fractional window works, a value outside (0, 168] or not a number is a validation error raised before any history read, and since makes hoursBack ignored.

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

    def 'a fractional hoursBack bounds the window'() {
        given:
        locationEvents()

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 0.5G])

        then:
        result.events*.description == ['recent']
        result.hoursBack == 0.5G
        result.sinceMode == 'relative'
    }

    def 'hoursBack 168 is still accepted'() {
        given:
        locationEvents()

        expect:
        script.toolGetDeviceHistory([hoursBack: 168]).count == 2
    }

    def 'hoursBack outside (0, 168] or not a number is refused before any read (#value)'() {
        when:
        script.toolGetDeviceHistory([hoursBack: value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('hoursBack must be a number greater than 0 and at most 168')
        hubGet.calls.isEmpty()

        where:
        value << [0, -1, 168.5G, 500, '12']
    }

    def 'hoursBack is ignored, not refused, when since is given (#value)'() {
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

    def 'dispatch accepts a fractional hoursBack (useGateways=#useGateways)'() {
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

    def 'dispatch maps an out-of-range hoursBack to an isError validation result (useGateways=#useGateways)'() {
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

    def 'the schema declares hoursBack as a number and says what appId lists'() {
        when:
        def tool = script.getAllToolDefinitions().find { it.name == 'hub_list_device_events' }

        then:
        tool.inputSchema.properties.hoursBack.type == 'number'
        tool.description.contains('A command an app sends is not an event of that app')
    }

    // hub_list_device_events cursor: pages in every mode, a pinned first page, pages sized to the response, refusals.

    // Five rows a minute apart, newest first, in the shape each endpoint returns.
    private List eventRows(String mode, int n = 5, int textChars = 0) {
        (1..n).collect { int i ->
            String text = "event ${i}".toString() + ('x' * textChars)
            Map row = [name: 'switch', value: i % 2 ? 'on' : 'off', descriptionText: text, date: ago(i)]
            if (mode == 'location') row += [name: 'mode', unit: null, isStateChange: true, type: null]
            if (mode in ['recent', 'device']) row += [unit: null, isStateChange: true, type: 'digital', producedBy: '', triggered: '', deviceId: 10]
            row
        }
    }

    private void serve(String mode, List rows) {
        if (mode in ['recent', 'device']) {
            fixture('selected')
            hubGet.register('/device/eventsJson/10') { JsonOutput.toJson(rows) }
        } else if (mode == 'app') {
            script.metaClass.getAppByAppId = { Long id -> id == 974L ? [id: id] : null }
            hubGet.register('/installedapp/eventsJson/974') { JsonOutput.toJson(rows) }
        } else {
            hubGet.register('/logs/eventsJson') { JsonOutput.toJson(rows) }
            hubGet.register('/hub/eventsJson') { '[]' }
        }
    }

    private Map events(String mode, Map extra) {
        switch (mode) {
            case 'recent': return script.toolGetDeviceEvents('10', extra.limit, extra.cursor)
            case 'device': return script.toolGetDeviceHistory([deviceId: '10', hoursBack: 1] + extra)
            case 'app': return script.toolGetDeviceHistory([appId: 974, hoursBack: 1] + extra)
            default: return script.toolGetDeviceHistory([hoursBack: 1] + extra)
        }
    }

    private List follow(String mode, int limit) {
        List pages = []
        def cursor = ''
        while (cursor != null) {
            Map page = events(mode, [limit: limit, cursor: cursor])
            pages << page
            cursor = page.nextCursor
            assert pages.size() < 50
        }
        pages
    }

    @Unroll
    def 'cursor pages #mode events in order without gaps or repeats'() {
        given:
        serve(mode, eventRows(mode))

        when:
        List pages = follow(mode, 2)
        Map whole = events(mode, [limit: 500])

        then:
        pages*.count == [2, 2, 1]
        pages.every { it.matchedCount == 5 && !it.containsKey('truncated') }
        pages[0].nextCursor ==~ /2@\d+\.1/
        pages.collectMany { it.events } == whole.events
        whole.events*.description == (1..5).collect { "event ${it}".toString() }
        !whole.containsKey('nextCursor') && !whole.containsKey('matchedCount')

        where:
        mode << ['recent', 'device', 'app', 'location']
    }

    @Unroll
    def 'later #mode pages leave out events that arrived after the first page'() {
        given:
        List rows = eventRows(mode)
        serve(mode, rows)
        Map first = events(mode, [limit: 2, cursor: ''])
        // One newer event, and one more at the first page's newest time, arrive between pages.
        Map late = rows[0] + [descriptionText: 'late', date: rows[0].date]
        Map newer = rows[0] + [descriptionText: 'newer', date: new Date(script.now()).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")]
        rows.add(0, late)
        rows.add(0, newer)

        when:
        Map second = events(mode, [limit: 2, cursor: first.nextCursor])
        Map third = events(mode, [limit: 2, cursor: second.nextCursor])

        then:
        (first.events + second.events + third.events)*.description == (1..5).collect { "event ${it}".toString() }
        third.nextCursor == null
        events(mode, [limit: 2, cursor: '']).events*.description == ['newer', 'late']

        where:
        mode << ['recent', 'device', 'app']
    }

    @Unroll
    def 'a location page refuses to continue when a #kind event arrived at the first page newest time'() {
        given: 'the newest location row and a hub row share a time'
        List rows = eventRows('location')
        List hubRows = [[name: 'systemStart', value: 'x', descriptionText: 'hub tie', date: rows[0].date]]
        hubGet.register('/logs/eventsJson') { JsonOutput.toJson(rows) }
        hubGet.register('/hub/eventsJson') { JsonOutput.toJson(hubRows) }
        Map first = events('location', [limit: 2, cursor: ''])
        Map late = (kind == 'hub' ? hubRows[0] : rows[0]) + [descriptionText: 'late']
        (kind == 'hub' ? hubRows : rows).add(0, late)

        when:
        Map second = events('location', [limit: 2, cursor: first.nextCursor])

        then:
        first.nextCursor ==~ /2@\d+\.2/
        second.success == false
        second.error == "An event arrived at the first page's newest time, so this page cannot continue it. Start again with cursor ''."
        !second.containsKey('events')

        where:
        kind << ['hub', 'location']
    }

    @Unroll
    def 'a location page refuses to continue when the hub events read #change'() {
        given:
        List rows = eventRows('location')
        boolean hubOk = firstOk
        hubGet.register('/logs/eventsJson') { JsonOutput.toJson(rows) }
        hubGet.register('/hub/eventsJson') { if (!hubOk) throw new RuntimeException('boom'); '[]' }
        Map first = events('location', [limit: 2, cursor: ''])
        hubOk = !firstOk

        when:
        Map second = events('location', [limit: 2, cursor: first.nextCursor])
        hubOk = firstOk
        Map same = events('location', [limit: 2, cursor: first.nextCursor])

        then:
        first.nextCursor.endsWith('n') == !firstOk
        second.success == false
        second.error == "The hub's own events could be read on one page but not the other, so this page cannot continue it. Start again with cursor ''."
        same.events*.description == ['event 3', 'event 4']
        same.nextCursor.endsWith('n') == !firstOk

        where:
        change            | firstOk
        'failed later'    | true
        'recovered later' | false
    }

    @Unroll
    def 'a #mode page that would not fit the response holds fewer rows and nextCursor continues'() {
        given:
        serve(mode, eventRows(mode, 30, 5000))

        when:
        List pages = follow(mode, 50)

        then:
        pages.size() > 1
        pages[0].count < 30
        pages.every { script._toolResultEnvelopeBytes(it) <= script._responseSizeLimitBytes() - 2048 }
        pages.collectMany { it.events }*.description == (1..30).collect { "event ${it}".toString() + ('x' * 5000) }
        pages*.count.sum() == 30

        where:
        mode << ['recent', 'device', 'app', 'location']
    }

    @Unroll
    def 'a full page of large events keeps every value whole when the page with its nextCursor fits (#chars chars)'() {
        given: 'many events whose page fills the response to within a cursor of the limit'
        List rows = eventRows('recent', 150, chars)
        rows.each { it.value = it.descriptionText }
        serve('recent', rows)

        when:
        List pages = follow('recent', 500)

        then:
        pages.size() > 1
        pages.every { it.count > 1 && !it.containsKey('note') }
        pages.every { script._toolResultEnvelopeBytes(it) <= script._responseSizeLimitBytes() - 2048 }
        pages.collectMany { it.events }*.value == rows*.descriptionText
        pages.collectMany { it.events }*.description == rows*.descriptionText

        where:
        chars << (900..940)
    }

    def 'one event too large for the response alone has its text cut and the paging goes on'() {
        given:
        serve('location', eventRows('location', 2, 150000))

        when:
        Map first = events('location', [limit: 10, cursor: ''])
        Map second = events('location', [limit: 10, cursor: first.nextCursor])

        then:
        first.count == 1
        first.events[0].description.length() == 200
        first.note.contains('cut to 200 characters')
        script._toolResultEnvelopeBytes(first) <= script._responseSizeLimitBytes()
        second.count == 1 && second.events[0].description.startsWith('event 2')
        second.nextCursor == null
    }

    @Unroll
    def '#operation of a device the hub does not have returns the hub reason with the bypass on'() {
        given: 'the live answer to /device/fullJson for a missing device'
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/99999999') { throw new support.HubHttpException(404, 'Not Found', '{"userMessage":"This device could not be found. Refresh the Devices list and try again."}') }

        when:
        Map result
        switch (operation) {
            case 'hub_get_device': result = script.toolGetDevice('99999999'); break
            case 'recent events': result = script.toolGetDeviceEvents('99999999', 10, ''); break
            default: result = script.toolGetDeviceHistory([deviceId: '99999999', hoursBack: 1])
        }

        then:
        result.success == false
        result.error == 'Device 99999999: This device could not be found. Refresh the Devices list and try again.'
        result.note == 'Find device ids with hub_list_devices.'

        where:
        operation << ['hub_get_device', 'recent events', 'window events']
    }

    def 'a cursor past the rows left says so and returns no rows'() {
        given:
        serve('location', eventRows('location', 2))
        Map first = events('location', [limit: 1, cursor: ''])

        when:
        Map past = events('location', [limit: 1, cursor: first.nextCursor.replaceFirst(/^1@/, '9@')])

        then:
        past.events == [] && past.count == 0 && past.matchedCount == 2
        past.note.contains("Start again with cursor ''")
        past.nextCursor == null
    }

    @Unroll
    def 'a #mode call refuses cursor #cursor before any read'() {
        given:
        serve(mode, eventRows(mode))
        hubGet.calls.clear()

        when:
        events(mode, [limit: 2, cursor: cursor])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("cursor must be '' for the first page or the nextCursor")
        e.message.contains("Start again with cursor ''")
        hubGet.calls.isEmpty()

        where:
        [mode, cursor] << [['recent', 'device', 'app', 'location'], ['2', 'abc', '2@x.1', '-1@5.1', 7, ' 2@5.1']].combinations()
    }

    @Unroll
    def 'without a cursor a #mode read keeps its limit, truncated and matchedCount and has no nextCursor'() {
        given:
        serve(mode, eventRows(mode))

        when:
        Map result = events(mode, [limit: 2])

        then:
        result.count == 2 && result.truncated == true && result.matchedCount == 5
        !result.containsKey('nextCursor')

        where:
        mode << ['recent', 'device', 'app', 'location']
    }

    @Unroll
    def 'dispatch pages #mode events and refuses a bad cursor as isError (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        serve(mode, eventRows(mode))
        settingsMap.bypassDeviceAllowlist = true
        Map scope = mode == 'location' ? [hoursBack: 1] : [deviceId: '10']

        when:
        def first = mcpDriver.parseInner(mcpDriver.callTool('hub_list_device_events', scope + [limit: 3, cursor: '']))
        def second = mcpDriver.parseInner(mcpDriver.callTool('hub_list_device_events', scope + [limit: 3, cursor: first.nextCursor]))
        def bad = mcpDriver.callTool('hub_list_device_events', scope + [cursor: 'abc'])

        then:
        first.count == 3 && first.nextCursor
        second.count == 2 && second.nextCursor == null
        (first.events + second.events)*.description == (1..5).collect { "event ${it}".toString() }
        bad.result.isError == true
        mcpDriver.parseInner(bad).error.contains("cursor must be ''")

        where:
        [mode, useGateways] << [['location', 'recent'], [true, false]].combinations()
    }
}
