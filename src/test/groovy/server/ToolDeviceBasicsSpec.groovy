package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import support.TestDevice
import support.ToolSpecBase

/**
 * Device-tool primitives: findDevice (the resolver used by every
 * device-targeting tool), toolGetDevice (summary response shape), and
 * toolSendCommand (command dispatch, both the single-device form and the
 * commands batch form).
 *
 * Consolidated from FindDeviceSpec + ToolGetDeviceSpec + ToolSendCommandSpec —
 * same harness fixture, same support imports, three thematically adjacent
 * slices of the device-tool surface. Sandbox compile is amortised across
 * every feature here instead of three separate spec-class compiles.
 *
 * findDevice search order: settings.selectedDevices first, then
 * getChildDevices(). Returns null on miss. Both String and Integer ids
 * are accepted (internally coerces via .toString() equality).
 */
class ToolDeviceBasicsSpec extends ToolSpecBase {

    // The harness clock (HarnessSpec stubs now() to this whenever NOW_OVERRIDE is unset), so a
    // request clock expressed relative to it makes the time-budget trip deterministic.
    private static final long FIXED_NOW = 1234567890000L

    // ---- findDevice resolver -------------------------------------------------

    def "findDevice finds device in settings.selectedDevices by integer id"() {
        given:
        def device = new TestDevice(id: 10, label: 'In Settings')
        settingsMap.selectedDevices = [device]

        expect:
        script.findDevice(10)?.is(device)
    }

    def "findDevice finds device in settings.selectedDevices by string id"() {
        given:
        def device = new TestDevice(id: 10, label: 'In Settings')
        settingsMap.selectedDevices = [device]

        expect:
        script.findDevice('10')?.is(device)
    }

    def "findDevice falls through to getChildDevices when not in settings.selectedDevices"() {
        given:
        settingsMap.selectedDevices = []
        def virtual = new TestDevice(id: 20, label: 'Virtual Child')
        childDevicesList << virtual

        expect:
        script.findDevice('20')?.is(virtual)
    }

    def "findDevice finds device in getChildDevices by integer id (fallthrough branch coercion)"() {
        given:
        settingsMap.selectedDevices = []
        def virtual = new TestDevice(id: 20, label: 'Virtual Child')
        childDevicesList << virtual

        expect:
        script.findDevice(20)?.is(virtual)
    }

    def "findDevice gives settings.selectedDevices priority over getChildDevices on id collision"() {
        given:
        def fromSettings = new TestDevice(id: 30, label: 'From Settings')
        def fromChildren = new TestDevice(id: 30, label: 'From Children')
        settingsMap.selectedDevices = [fromSettings]
        childDevicesList << fromChildren

        expect:
        script.findDevice('30')?.is(fromSettings)
    }

    def "findDevice returns null when id is not found anywhere"() {
        given:
        settingsMap.selectedDevices = []
        childDevicesList.clear()

        expect:
        script.findDevice('404') == null
    }

    def "findDevice returns null for null id without throwing"() {
        expect:
        script.findDevice(null) == null
    }

    // no dispatch counterparts for findDevice: helper, not a tool

    private void registerNativeSummaryDevice(TestDevice device) {
        def states = device.attributeValues.collectEntries { name, value ->
            [(name): [value: value, dataType: device.supportedAttributes.find { it.name == name }?.dataType]]
        }
        def model = [device: [id: device.id, name: device.name, label: device.label,
            roomName: device.roomName, capabilities: device.capabilities, currentStates: states],
            commands: device.supportedCommands]
        hubGet.register("/device/fullJson/${device.id}") { JsonOutput.toJson(model) }
        device.metaClass.currentValue = { String attribute -> throw new AssertionError('SDK value read is forbidden') }
        device.metaClass.getSupportedAttributes = { -> throw new AssertionError('SDK declaration read is forbidden') }
    }

    // ---- toolGetDevice response shape ---------------------------------------

    def "toolGetDevice returns device summary shape for an existing device"() {
        given:
        def device = new TestDevice(
            id: 10,
            name: 'TestSwitch',
            label: 'Test Switch',
            roomName: 'Living Room',
            capabilities: [[name: 'Switch']],
            supportedAttributes: [[name: 'switch', dataType: 'ENUM']],
            supportedCommands: [[name: 'on', arguments: null], [name: 'off', arguments: null]],
            attributeValues: [switch: 'off']
        )
        childDevicesList << device
        registerNativeSummaryDevice(device)

        when:
        def result = script.toolGetDevice('10')

        then:
        hubGet.calls.count { it.path == '/device/fullJson/10' } == 1
        result.id == '10'
        result.label == 'Test Switch'
        result.room == 'Living Room'
        result.capabilities == ['Switch']
        result.attributes.size() == 1
        result.attributes[0].name == 'switch'
        result.attributes[0].value == 'off'
    }

    @spock.lang.Unroll
    def "via dispatch: hub_get_device returns device summary shape for an existing device (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def device = new TestDevice(
            id: 10,
            name: 'TestSwitch',
            label: 'Test Switch',
            roomName: 'Living Room',
            capabilities: [[name: 'Switch']],
            supportedAttributes: [[name: 'switch', dataType: 'ENUM']],
            supportedCommands: [[name: 'on', arguments: null], [name: 'off', arguments: null]],
            attributeValues: [switch: 'off']
        )
        childDevicesList << device
        registerNativeSummaryDevice(device)

        when:
        def response = mcpDriver.callTool('hub_get_device', [deviceId: '10'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        hubGet.calls.count { it.path == '/device/fullJson/10' } == 1
        inner.id == '10'
        inner.label == 'Test Switch'
        inner.room == 'Living Room'
        inner.capabilities == ['Switch']
        inner.attributes.size() == 1
        inner.attributes[0].name == 'switch'
        inner.attributes[0].value == 'off'

        where:
        useGateways << [true, false]
    }

    def "toolGetDevice throws when device is not found"() {
        given:
        childDevicesList.clear()
        settingsMap.selectedDevices = []

        when:
        script.toolGetDevice('999')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == 'Device not found: 999'
    }

    @spock.lang.Unroll
    def "via dispatch: hub_get_device returns isError validation result when device is not found (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        childDevicesList.clear()
        settingsMap.selectedDevices = []

        when:
        def response = mcpDriver.callTool('hub_get_device', [deviceId: '999'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Device not found: 999')

        where:
        useGateways << [true, false]
    }

    private List nativeWrites = []

    def setup() {
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420, boolean retry = false ->
            assert path == '/device/runmethod'
            nativeWrites << new JsonSlurper().parseText(body)
            [success: true]
        }
    }

    private void registerNativeCommandDevice(device) {
        // Reuse the existing behavioral state fixtures as the simulated native HTTP server.
        // SDK command invocations remain forbidden; ToolNativeCommandRoutingSpec separately traps
        // all SDK state access so this transport adapter cannot hide a production SDK fallback.
        // The nativeWrites gate below is load-bearing: toolSendCommand reads fullJson BEFORE the
        // command (command resolution) and again AFTER it (the snapshot); the gate keeps the
        // pre-command read clean so only the snapshot read observes a throwing or partial
        // currentStates fixture. Without it those fixtures fail during command resolution.
        hubGet.register("/device/fullJson/${device.id}") {
            def states = [:]
            // Keep command metadata readable before dispatch; only the later snapshot
            // should observe the throwing or partial currentStates fixtures.
            if (nativeWrites.any { it.id == device.id }) {
                (device.currentStates ?: []).each { st ->
                    states.put(st.name, [value: st.value,
                        date: st.date instanceof Date ? st.date.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ") : st.date])
                }
            }
            JsonOutput.toJson([
                device: [id: device.id, name: device.name, label: device.label, currentStates: states],
                commands: device.supportedCommands ?: []
            ])
        }
    }

    // ---- toolSendCommand dispatch -------------------------------------------

    def "toolSendCommand dispatches command to device and returns success"() {
        given: 'a TestDevice that supports on/off and reports its switch state'
        // The fixture adapter serializes this timestamp to the native ISO representation.
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [[name: 'switch', value: 'on', date: stateDate]]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the native command was posted exactly once'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()

        and: 'the result shape reflects success'
        result.success == true
        result.command == 'on'
        result.device == 'Test Switch'

        and: 'the post-command state snapshot carries the attribute value (not just an empty map)'
        result.state instanceof Map
        result.state.switch?.value == 'on'
    }

    def "toolSendCommand returns a post-command state snapshot from currentStates (value + timestamp)"() {
        given: 'native state fixtures with a timestamp, null timestamps, and unusual attribute names'
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [
                [name: 'switch', value: 'on', date: stateDate],
                [name: 'level', value: 75, date: null],
                [name: 'fields', value: 'driver fields', date: null],
                [name: 'getClass', value: 42, date: null]
            ]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the native ISO timestamp is normalized to yyyy-MM-dd HH:mm:ss'
        result.state.switch.value == 'on'
        result.state.switch.timestamp == '2025-01-15 10:30:00'
        result.state.switch.timestamp ==~ /\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}/

        and: 'an attribute with no event date carries a null timestamp (never the literal "Never")'
        result.state.level.value == 75
        result.state.level.timestamp == null

        and: 'fields and ordinary driver attribute names retain their values'
        result.state.get('fields') == [value: 'driver fields', timestamp: null]
        result.state.get('getClass') == [value: 42, timestamp: null]
    }

    @spock.lang.Unroll
    def "toolSendCommand native snapshot stays empty when no values have reported (#emptyStates)"() {
        given: 'a device with no currentStates (null OR empty list both falsy) but declared attributes'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> emptyStates
            getSupportedAttributes() >> [[name: 'switch'], [name: 'fields'], [name: 'getClass']]
            currentValue('switch') >> 'on'
            currentValue('fields') >> 'driver fields'
            currentValue('getClass') >> 42
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'unreported attributes do not trigger SDK value fallback'
        result.success == true
        result.state == [:]
        !result.containsKey('stateError')
        0 * device.currentValue(_)

        where: 'both falsy shapes -- guards a future "if (states != null)" refactor from skipping the empty-list case'
        emptyStates << [null, []]
    }

    def "toolSendCommand native snapshot preserves explicit null alongside reported values"() {
        given: 'native states include both an explicit null and a reported level'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [[name: 'switch', value: null], [name: 'level', value: '50']]
            getSupportedAttributes() >> [[name: 'switch'], [name: 'level']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the null attribute retains its key without discarding the other state'
        result.success == true
        result.state.switch.value == null
        // This fixture declares no dataType, so the value stays the native String; the typed
        // fixtures (dataType NUMBER) elsewhere in this spec read back as Numbers. One rule,
        // driver-declared: NUMBER attributes are numbers, everything else is a string.
        result.state.level.value == '50'
        !result.containsKey('stateError')
    }

    def "toolSendCommand snapshot is an empty map when the device exposes no states and no attributes"() {
        given: 'a device that reports neither currentStates nor supportedAttributes'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> []
            getSupportedAttributes() >> []
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the command succeeds with an empty snapshot and NO stateError (legitimately empty, not a failed read)'
        result.success == true
        result.state == [:]
        !result.containsKey('stateError')
    }

    def "toolSendCommand snapshot read-back failure never breaks the command response and surfaces stateError"() {
        given: 'a device whose state read throws after the command fires'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> { throw new RuntimeException('boom') }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the command still succeeds and stateError identifies the failed native confirmation read'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.state == [:]
        result.stateError?.contains('device-state read-back failed')
        result.stateError?.contains('fullJson currentStates unavailable')

        and: 'a degraded confirmation step flags partial=true'
        result.partial == true
    }

    def "toolSendCommand snapshot discards the partial map when a later attribute throws mid-iteration"() {
        given: 'currentStates whose SECOND entry throws when read, after the first was already added'
        def goodDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def throwingState = new Object() {
            String getName() { throw new RuntimeException('exploding state') }
            Object getValue() { 'x' }
            Date getDate() { null }
        }
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [[name: 'switch', value: 'on', date: goodDate], throwingState]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the partial snapshot (the switch entry built before the throw) is discarded, not leaked, and stateError marks the failed read'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.state == [:]
        result.stateError?.contains('device-state read-back failed')
    }

    def "toolSendCommand native snapshot preserves an unparseable timestamp without dropping other attributes"() {
        given: 'a native state has an unparseable timestamp alongside a clean ISO timestamp'
        def goodDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def explodingDate = 'unparseable native date'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [
                [name: 'switch', value: 'on', date: explodingDate],
                [name: 'level', value: 75, date: goodDate]
            ]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'the unparseable date passes through while keeping its attribute value'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.state.switch.value == 'on'
        result.state.switch.timestamp == 'unparseable native date'

        and: 'the other attribute and its formatted timestamp survive (snapshot not discarded)'
        result.state.level.value == 75
        result.state.level.timestamp == '2025-01-15 10:30:00'
    }

    // ---- toolSendCommand waitFor (block-poll to the resulting state) --------

    def "a command's waitFor poll gets the request clock and reports a deadline stop"() {
        given:
        def device = new TestDevice(id: 10, name: 'TestSwitch', label: 'Test Switch',
            supportedCommands: [[name: 'on'], [name: 'off']], supportedAttributes: [[name: 'switch']])
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }
        script.metaClass._isCloudRequest = { -> true }
        def captured = [:]
        script.metaClass._waitForCore = { Map s, List ids, boolean page, first, Long d ->
            captured.deadline = d
            [converged: false, timedOut: true, elapsedMs: 5000, budgetStopped: true, devices: [[deviceId: '10', finalValue: 'off', matched: false]]]
        }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'never', timeoutMs: 30000], null, 1234567890000L - 500L)

        then: 'the relay deadline counts from the request clock'
        captured.deadline == 1234567890000L - 500L + 6000L
        result.waitFor.converged == false
        result.waitFor.finalValue == 'off'
        result.waitFor.budgetLimited == true
        result.waitFor.requestedTimeoutMs == 30000
        result.waitFor.budgetNote.contains('5000 ms')
    }

    def "a command's waitFor whose stableForMs cannot settle in the time left is refused before the command fires"() {
        given:
        script.metaClass._isCloudRequest = { -> true }
        def device = new TestDevice(id: 10, name: 'TestSwitch', label: 'Test Switch',
            supportedCommands: [[name: 'on'], [name: 'off']], supportedAttributes: [[name: 'switch']])
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', stableForMs: 20000, timeoutMs: 30000], null, 1234567890000L - 500L)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('waitFor.stableForMs 20000 cannot settle')
        nativeWrites.isEmpty()
    }

    def "toolSendCommand with waitFor that converges reports converged + snapshot reflects the target (taken AFTER the poll)"() {
        given: 'a device whose switch is OFF until the poll runs, then converges to ON'
        // Stateful: currentStates reads off on the first poll read, then on. The poll engine
        // AND the post-poll snapshot both read currentStates, so a snapshot taken BEFORE the
        // poll would read off; taken AFTER (the production order) it reads the converged on.
        // This makes the "snapshot reflects the converged value" assertion non-vacuous: it
        // would FAIL if the snapshot were moved ahead of the poll.
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def reads = 0
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> { [[name: 'switch', value: ((++reads >= 2) ? 'on' : 'off'), date: stateDate]] }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 5000, pollIntervalMs: 50])

        then: 'the command fired and the waitFor block reports convergence'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.attribute == 'switch'
        result.waitFor.expected == 'on'
        result.waitFor.converged == true
        result.waitFor.finalValue == 'on'
        result.waitFor.elapsedMs instanceof Integer
        result.waitFor.elapsedMs >= 0

        and: 'the snapshot taken AFTER the poll reflects the converged value (not the pre-poll off)'
        result.state.switch.value == 'on'

        and: 'a fully clean result carries NO partial flag'
        !result.containsKey('partial')
    }

    def "toolSendCommand with waitFor converges off the live event store even when currentValue AND currentState stay stale (real async device)"() {
        given: 'a device where currentValue AND currentState are frozen at the PRE-command value while currentStates reports the FRESH value'
        // Real-device failure mode (confirmed on real hardware): on Matter/Zigbee/Z-Wave/cloud
        // devices the hub caches BOTH currentValue() and currentState(attr) at request start and
        // never refreshes them within the request, so a poll reading either would read the
        // pre-command value for the whole loop and ALWAYS time out -- even though the device
        // already reported the new value. Only the full currentStates list re-reads live. This
        // guard FAILS (times out, converged=false) if the poll source reverts to currentValue()
        // OR currentState(attr).
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            // currentValue is FROZEN stale (pre-command), as the hub returns within a request.
            currentValue('switch') >> 'off'
            // currentState(attr) is ALSO frozen stale -- it is cached the same way.
            currentState('switch') >> [value: 'off']
            // currentStates reports the FRESH post-command value -- the only source that re-reads live.
            getCurrentStates() >> [[name: 'switch', value: 'on', date: stateDate]]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 1000, pollIntervalMs: 50])

        then: 'the poll converges on the fresh native value'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == true
        result.waitFor.finalValue == 'on'
        result.waitFor.timedOut == null
    }

    def "toolSendCommand with waitFor that never matches reports converged=false + finalValue"() {
        given: 'a device whose switch stays off so the poll times out'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'off']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a short timeout keeps the test fast'
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 100, pollIntervalMs: 50])

        then: 'the command still fired and waitFor reports non-convergence with the last value read, flagged timedOut'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == false
        result.waitFor.finalValue == 'off'
        result.waitFor.timedOut == true

        and: 'a stable non-target value copies transitioning=false through the waitFor block'
        result.waitFor.transitioning == false
    }

    def "toolSendCommand with waitFor copies transitioning=true through when the value was still changing on timeout"() {
        given: 'a level that keeps moving across polls but never reaches the target'
        def readCount = 0
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'setLevel'], [name: 'on']]
            getSupportedAttributes() >> [[name: 'level']]
            getCurrentStates() >> {
                readCount++
                return [[name: 'level', value: (readCount * 10).toString()]]
            }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'setLevel', [99], [attribute: 'level', expectedValue: '99', timeoutMs: 200, pollIntervalMs: 50])

        then: 'the timeout block carries transitioning=true (copied from the poll result)'
        result.success == true
        result.waitFor.converged == false
        result.waitFor.timedOut == true
        result.waitFor.transitioning == true
    }

    def "toolSendCommand with waitFor on an attribute that never reports flags neverReported"() {
        given: 'a device whose attribute exists but always reads null (driver never emitted it)'
        // The attribute is absent from currentStates until it has reported -- find returns
        // null, the neverReported signal. An empty list keeps the snapshot fallback path too.
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> []
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a short timeout keeps the test fast'
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 100, pollIntervalMs: 50])

        then: 'non-convergence is flagged neverReported (distinct from a wrong-value timeout)'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == false
        result.waitFor.neverReported == true
    }

    def "toolSendCommand with waitFor propagates nonNumericAttribute AND its note through the waitFor block"() {
        given: 'a switch that reports "on" the whole window under a numeric comparator -- gt can never match'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'on']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'gt 5 on the non-numeric switch attribute, short timeout'
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', comparator: 'gt', expectedValue: '5', timeoutMs: 100, pollIntervalMs: 50])

        then: 'both the boolean flag AND the actionable note reach the waitFor caller; neverReported absent'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == false
        result.waitFor.nonNumericAttribute == true
        result.waitFor.note?.contains('can never match')
        !result.waitFor.containsKey('neverReported')
    }

    def "toolSendCommand with waitFor surfaces interrupted when the poll is interrupted (hub reload)"() {
        given: 'a non-matching attribute so the poll reaches the sleep, where pauseExecution throws'
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'off', date: stateDate]]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }
        script.metaClass.pauseExecution = { long ms -> throw new InterruptedException('hub reloading') }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 5000, pollIntervalMs: 250])

        then: 'the command fired and the waitFor block carries the interrupt flag (not a plain timeout)'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == false
        result.waitFor.interrupted == true
    }

    def "toolSendCommand with waitFor expectedValues (list OR) converges on any member"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'on']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValues: ['on', 'dim']])

        then:
        result.waitFor.converged == true
        result.waitFor.expected == ['on', 'dim']
        result.waitFor.finalValue == 'on'
    }

    def "toolSendCommand with waitFor matches a level attribute reported as a numeric string against a string expectedValue"() {
        given: 'a level attribute whose event store reports "50.0" while the spec awaits the string "50"'
        // A State's value is a String in Hubitat -- a driver that stores a numeric attribute
        // may report it as "50.0". The engine's numeric-string fallback matches that against
        // expectedValue "50", and finalValue is the String form (same source as the snapshot).
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'setLevel'], [name: 'on']]
            getSupportedAttributes() >> [[name: 'level']]
            getCurrentStates() >> [[name: 'level', value: '50.0']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'setLevel', [50], [attribute: 'level', expectedValue: '50'])

        then: 'the engine numeric-string fallback matches; the converged finalValue is the String "50.0"'
        result.success == true
        result.waitFor.converged == true
        result.waitFor.finalValue == '50.0'
    }

    def "toolSendCommand without waitFor omits the waitFor block (unchanged immediate snapshot)"() {
        given:
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [[name: 'switch', value: 'off', date: stateDate]]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [])

        then: 'no waitFor block; the snapshot is the immediate (pre-effect) read'
        result.success == true
        !result.containsKey('waitFor')
        result.state.switch.value == 'off'
    }

    def "toolSendCommand waitFor missing attribute throws IllegalArgumentException before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [expectedValue: 'on'])

        then: 'rejected on validation, and the command never fired (no side effect)'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor.attribute')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with both expectedValue and expectedValues throws"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', expectedValues: ['on']])

        then: 'the BOTH-provided path is distinguished by its own substring'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not both')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with neither expectedValue nor expectedValues throws"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch'])

        then: 'the NEITHER-provided path is distinguished by its own substring'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('exactly one of expectedValue or expectedValues is required')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with out-of-range timeoutMs throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'timeoutMs above the command-flow cap (30000) -- stricter than the standalone engine because a waitFor poll pins a hub thread for the full timeout'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 30001])

        then: 'rejected pre-fire so the device is never actuated'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('timeoutMs')
        ex.message.contains('30000')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with out-of-range pollIntervalMs throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'pollIntervalMs above the engine ceiling (5000)'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', pollIntervalMs: 5001])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('pollIntervalMs')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor accepts timeoutMs at the exact command-flow cap (30000) and fires the command"() {
        given: 'a device already at the target so the poll converges immediately'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'on']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'timeoutMs exactly at the accepting edge -- locks the boundary against a > -> >= drift'
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 30000])

        then: 'not rejected pre-fire; the command fired and the poll converged'
        notThrown(IllegalArgumentException)
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.waitFor.converged == true
    }

    def "toolSendCommand waitFor with timeoutMs one below the floor (99) throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'timeoutMs just below the 100 floor -- locks the lower bound against a < -> <= drift'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 99])

        then: 'rejected pre-fire so the device is never actuated'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('timeoutMs')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with pollIntervalMs one below the floor (49) throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'pollIntervalMs just below the 50 floor -- locks the lower bound against a < -> <= drift'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', pollIntervalMs: 49])

        then: 'rejected pre-fire so the device is never actuated'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('pollIntervalMs')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with an empty expectedValues list throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValues: []])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('expectedValues')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with a non-string expectedValues element throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a numeric element 42 in the list -- rejected before the command fires'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValues: [42]])

        then: 'the bad element is named with its typed render, and the command never fired'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('expectedValues')
        ex.message.contains('42 (number)')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with a whitespace-only expectedValue throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a whitespace-only expectedValue -- .trim() rejects it for parity with attribute'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: '   '])

        then: 'rejected non-empty before fire; the empty render is quoted, not a bare gap'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor.expectedValue')
        ex.message.contains('"   "')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor that is not a Map throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], 'on')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor must be an object')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor with an unknown key throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', bogus: 1])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('unknown key')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand names an unknown waitFor key before a missing deviceId"() {
        when:
        script.toolSendCommand(null, 'on', [], [attribute: 'switch', expectedValue: 'on', timeout: 5])

        then: 'the misspelled key is named, not the missing deviceId'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor has an unknown key: timeout')
    }

    @spock.lang.Unroll
    def "via dispatch: an unknown waitFor key is named before a missing deviceId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_call_device_command',
            [command: 'on', waitFor: [attribute: 'switch', expectedValue: 'on', timeout: 5]]))

        then:
        inner.success == false
        inner.error.contains('waitFor has an unknown key: timeout')

        where:
        useGateways << [false, true]
    }

    def "toolSendCommand waitFor with an unreported attribute actuates then times out"() {
        given: 'reported native states cannot prove whether an absent attribute is supported'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> { throw new AssertionError('SDK declaration read is forbidden') }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [],
            [attribute: 'level', expectedValue: '50', timeoutMs: 100, pollIntervalMs: 50])

        then: 'the command is native and waitFor reports the absent attribute honestly'
        result.success == true
        result.waitFor.converged == false
        result.waitFor.timedOut == true
        result.waitFor.neverReported == true
        result.waitFor.finalValue == null
        !result.waitFor.readError
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
    }

    def "toolSendCommand waitFor with a blank attribute throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: '   ', expectedValue: 'on'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor.attribute is required')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    @spock.lang.Unroll
    def "toolSendCommand waitFor with a non-string/empty expectedValue throws before firing the command (#badValue)"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: badValue])

        then: 'rejected pre-fire -- a non-String or empty scalar never reaches the device'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor.expectedValue')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()

        where: 'integer, boolean, null, and empty-string all rejected'
        badValue << [42, false, null, '']
    }

    def "toolSendCommand waitFor with an out-of-range fractional timeoutMs throws before firing the command"() {
        given:
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a fractional value above the command-flow cap (30000)'
        script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: 30000.5])

        then: 'rejected out-of-range before the device is actuated'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('timeoutMs')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "toolSendCommand waitFor accepts an in-range non-Integer Number for timeoutMs/pollIntervalMs (#desc)"() {
        given: 'a device that converges immediately so an accepted spec fires the command'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'on']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'an in-range Long / BigDecimal that the engine accepts via instanceof Number'
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on', timeoutMs: t, pollIntervalMs: p])

        then: 'the spec is accepted (not rejected pre-fire) and the command fires'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == true

        where:
        desc                  | t          | p
        'Long'                | 5000L      | 50L
        'in-range BigDecimal' | 5000.0G    | 50.0G
    }

    def "toolSendCommand waitFor poll-loop read Exception degrades to readError and still converges + snapshot"() {
        given: 'native identity initially reads off, a later poll read throws, then a valid read converges'
        // Fault after preflight so this exercises mid-poll recovery, not missing identity rejection.
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def reads = 0
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> {
                if (++reads == 1) return [[name: 'switch', value: 'off', date: stateDate]]
                if (reads == 2) throw new RuntimeException('read exploded')
                return [[name: 'switch', value: 'on', date: stateDate]]
            }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on'])

        then: 'the command succeeded; the transient read Exception is flagged but the poll recovered and converged'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == true
        result.waitFor.readError == true
        result.waitFor.finalValue == 'on'
        result.state.switch.value == 'on'

        and: 'a recovered read hiccup is not a degraded confirmation -- no waitFor.error, not partial'
        !result.waitFor.containsKey('error')
        result.partial != true
    }

    def "toolSendCommand waitFor poll-loop NON-Exception throwable still returns success + snapshot (catch Throwable)"() {
        given: 'the poll loop throws a bare Error (not an Exception) after the command fires'
        // The poll AND the snapshot both read currentStates. Throw on the poll's first read,
        // then return a valid list so the post-fire snapshot still succeeds.
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def reads = 0
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> {
                if (++reads == 1) throw new StackOverflowError('deep')
                return [[name: 'switch', value: 'on', date: stateDate]]
            }
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = script.toolSendCommand('10', 'on', [], [attribute: 'switch', expectedValue: 'on'])

        then: 'a non-Exception Throwable does NOT escape: command still succeeds, state present, waitFor.error carries the class'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        result.success == true
        result.waitFor.converged == false
        result.waitFor.error?.contains('waitFor poll failed')
        result.waitFor.error?.contains('StackOverflowError')
        result.state.switch.value == 'on'
    }

    @spock.lang.Unroll
    def "via dispatch: hub_call_device_command dispatches command to device and returns success (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def stateDate = Date.parse("yyyy-MM-dd HH:mm:ss", "2025-01-15 10:30:00")
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getCurrentStates() >> [[name: 'switch', value: 'on', date: stateDate]]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [deviceId: '10', command: 'on', parameters: []])

        then: 'the native command was posted exactly once'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()

        and: 'the dispatch envelope carries the success result plus the post-command state snapshot'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.command == 'on'
        inner.device == 'Test Switch'
        inner.state.switch.value == 'on'
        inner.state.switch.timestamp == '2025-01-15 10:30:00'

        where:
        useGateways << [true, false]
    }

    def "via dispatch: hub_call_device_command threads the waitFor arg through executeTool"() {
        given: 'a device already at the target so the poll converges immediately'
        def device = Spy(TestDevice) {
            getId() >> 10
            getName() >> 'TestSwitch'
            getLabel() >> 'Test Switch'
            getSupportedCommands() >> [[name: 'on'], [name: 'off']]
            getSupportedAttributes() >> [[name: 'switch']]
            getCurrentStates() >> [[name: 'switch', value: 'on']]
        }
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [
            deviceId: '10', command: 'on', parameters: [],
            waitFor: [attribute: 'switch', expectedValue: 'on']
        ])

        then: 'the waitFor result block survives the dispatch envelope'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.waitFor.converged == true
        inner.waitFor.finalValue == 'on'
    }

    def "toolSendCommand throws when device is not found"() {
        given:
        childDevicesList.clear()

        when:
        script.toolSendCommand('999', 'on', [])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == 'Device not found: 999'
    }

    @spock.lang.Unroll
    def "via dispatch: hub_call_device_command returns isError validation result when device is not found (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        childDevicesList.clear()

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [deviceId: '999', command: 'on', parameters: []])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Device not found: 999')

        where:
        useGateways << [true, false]
    }

    // ---- hub_call_device_command, commands form (batch) -------------------------------------------

    private def switchDevice(int id, String label, List commandNames = ['on', 'off', 'setLevel']) {
        Spy(TestDevice) {
            getId() >> id
            getName() >> "Switch${id}"
            getLabel() >> label
            getSupportedCommands() >> commandNames.collect { [name: it] }
            getCurrentStates() >> [[name: 'switch', value: 'off']]
        }
    }

    // The batch form's leading positional nulls are noise in tests whose subject is the batch
    // itself. Tests that ARE about those arguments (mutual exclusion, waitFor, the budget
    // clock) keep the full call so the argument under test stays visible.
    private def sendBatch(commands) {
        script.toolSendCommand(null, null, null, null, commands)
    }

    def "commands form fires every entry and reports per-entry results in request order"() {
        given:
        def a = switchDevice(10, 'Lamp A')
        def b = switchDevice(11, 'Lamp B')
        childDevicesList << a << b
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '11', command: 'off']
        ])

        then: 'each device saw exactly its own command'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        nativeWrites.count { it.id == b.id && it.method == 'off' && it.args*.value == [] } == 1
        0 * b.off()

        and: 'failedCount is reported even at zero, so a caller never has to infer it from absence'
        result.success == true
        result.count == 2
        result.sentCount == 2
        result.failedCount == 0

        and: 'results carry the per-entry deviceId, in request order'
        result.results*.deviceId == ['10', '11']
        result.results*.command == ['on', 'off']
        result.results.every { it.success == true }

        and: 'each entry keeps the device label but drops the per-device snapshot fields'
        result.results[0].device == 'Lamp A'
        result.results.every { !it.containsKey('state') && !it.containsKey('stateError') && !it.containsKey('partial') }

        and: 'a parameterless command still reports the key, valued null'
        result.results.every { it.containsKey('parameters') && it.parameters == null }
    }

    def "commands form passes parameters through to the device command"() {
        given:
        def device = switchDevice(10, 'Dimmer')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([[deviceId: '10', command: 'setLevel', parameters: ['75']]])

        then: 'normalized to a number, as on the single-device path'
        nativeWrites.count { it.id == device.id && it.method == 'setLevel' && it.args*.value == [75] } == 1
        0 * device.setLevel(75)
        result.results[0].parameters == [75]
    }

    def "commands form keeps sending after a failing entry and reports it individually"() {
        given: 'the middle entry names a device that does not exist'
        def a = switchDevice(10, 'Lamp A')
        def c = switchDevice(12, 'Lamp C')
        childDevicesList << a << c
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '999', command: 'on'],
            [deviceId: '12', command: 'on']
        ])

        then: 'the entry AFTER the failure still fired -- one bad device does not abandon the batch'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        nativeWrites.count { it.id == c.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * c.on()

        and:
        result.success == false
        result.count == 3
        result.sentCount == 2
        result.failedCount == 1

        and: 'the failure is reported in its own slot, naming the device, the cause and the recovery'
        result.results[1].success == false
        result.results[1].deviceId == '999'
        result.results[1].command == 'on'
        result.results[1].error.contains('Device not found: 999')
        result.results[1].note?.contains('not confirmed to actuate')

        and: 'its neighbours are unaffected'
        result.results[0].success == true
        result.results[2].success == true
    }

    def "commands form reports an unsupported command per entry rather than failing the batch"() {
        given:
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '10', command: 'lock']
        ])

        then:
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        result.sentCount == 1
        result.failedCount == 1
        result.results[1].error.contains('does not support command: lock')
    }

    @spock.lang.Unroll
    def "commands form rejects a malformed batch BEFORE firing anything (#scenario)"() {
        given: 'a valid first entry, so a fire-then-validate implementation would actuate it'
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        sendBatch(commands)

        then: 'rejected on validation, with nothing sent'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()

        where: 'a String parameters value is NOT here -- it is accepted and repaired by normalizeCommandParams'
        scenario                  | commands                                                                    || expected
        'not a list'              | [deviceId: '10', command: 'on']                                             || 'non-empty array'
        'empty list'              | []                                                                          || 'non-empty array'
        'entry not an object'     | [[deviceId: '10', command: 'on'], 'off']                                    || 'must be an object'
        'missing deviceId'        | [[deviceId: '10', command: 'on'], [command: 'on']]                          || 'deviceId is required'
        'blank deviceId'          | [[deviceId: '10', command: 'on'], [deviceId: ' ', command: 'on']]           || 'deviceId is required'
        'missing command'         | [[deviceId: '10', command: 'on'], [deviceId: '11']]                         || 'command is required'
        'parameters not an array' | [[deviceId: '10', command: 'on'], [deviceId: '11', command: 'on', parameters: [level: 5]]] || 'must be an array'
        'unknown key'             | [[deviceId: '10', command: 'on'], [deviceId: '11', command: 'on', waitFor: [:]]]      || 'an unknown key: waitFor'
        'misspelled key first'    | [[deviceId: '10', command: 'on'], [device_id: '11', command: 'on']]          || 'commands[1] has an unknown key: device_id'
        'unknown before missing'  | [[deviceId: '10', command: 'on'], [device_id: '11', cmd: 'on']]              || 'unknown keys: cmd, device_id'
        'masked token'            | [[deviceId: '10', command: 'on'], [deviceId: '11', command: 'on', parameters: ['http://x/?access_token=***redacted (access token)***']]] || 'commands[1].parameters contains a redaction marker'
    }

    @spock.lang.Unroll
    def "a parameter holding a redaction marker is refused before anything is sent (#scenario)"() {
        given:
        def device = switchDevice(10, 'Lamp A', ['speak'])
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'speak', parameters)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('parameters contains a redaction marker')
        nativeWrites.isEmpty()

        where:
        scenario          | parameters
        'token in a URL'  | ['http://x/?access_token=***redacted (access token)***']
        'password'        | ['***redacted (password)***']
        'inside a map'    | [[url: 'http://x/', token: '***redacted (access token)***']]
        'String form'     | '["***redacted (access token)***"]'
    }

    @spock.lang.Unroll
    def "a rejected entry renders the offending VALUE and its runtime type (#scenario)"() {
        given: 'a device that would answer, so only the message shape is under test'
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        sendBatch([entry])

        then: 'the caller is shown what they actually passed, not only which key was wrong'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()

        where:
        scenario          | entry                                                   || expected
        'boolean id'      | [deviceId: true, command: 'on']                         || 'deviceId is required and must be a non-empty string or integral number (got: true (boolean))'
        'fractional id'   | [deviceId: 1.5, command: 'on']                          || 'deviceId is required and must be a non-empty string or integral number (got: 1.5 (number))'
        'Map parameters'  | [deviceId: '10', command: 'on', parameters: [level: 5]] || 'parameters must be an array when present (got: [level:5] (object))'
        'numeric command' | [deviceId: '10', command: 7]                            || 'command is required and must be a non-empty string (got: 7 (number))'
    }

    @spock.lang.Unroll
    def "a single command refuses parameters that are not an array before anything is sent (#shown, useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        childDevicesList << switchDevice(10, 'Lamp A')
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand('10', 'on', value)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "parameters must be an array when present (got: ${shown}). Nothing was sent."

        when:
        def response = useGateways ?
            mcpDriver.callTool('hub_manage_devices', [tool: 'hub_call_device_command', args: [deviceId: '10', command: 'on', parameters: value]]) :
            mcpDriver.callTool('hub_call_device_command', [deviceId: '10', command: 'on', parameters: value])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("parameters must be an array when present (got: ${shown})")
        nativeWrites.isEmpty()

        where:
        value       | shown                  | useGateways
        50          | '50 (number)'          | true
        0           | '0 (number)'           | false
        [level: 50] | '[level:50] (object)'  | true
        [level: 50] | '[level:50] (object)'  | false
        false       | 'false (boolean)'      | true
    }

    def "batch entries carry no state key while the single-device form still returns one"() {
        given:
        def a = switchDevice(10, 'Lamp A')
        def b = switchDevice(11, 'Lamp B')
        childDevicesList << a << b
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a clean two-entry batch'
        def batch = sendBatch([[deviceId: '10', command: 'on'], [deviceId: '11', command: 'on']])

        then: 'entries skip the read-back -- no state, stateError, or partial anywhere'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        nativeWrites.count { it.id == b.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * b.on()
        batch.success == true
        batch.results.every { !it.containsKey('state') && !it.containsKey('stateError') && !it.containsKey('partial') }

        when: 'the same device through the single-device form'
        def single = script.toolSendCommand('10', 'off', null)

        then: 'the single-device contract still returns its snapshot key'
        nativeWrites.count { it.id == a.id && it.method == 'off' && it.args*.value == [] } == 1
        0 * a.off()
        single.success == true
        single.containsKey('state')
    }

    def "commands form rejects more than 20 entries"() {
        given:
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        sendBatch((1..21).collect { [deviceId: '10', command: 'on'] })

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('at most 20 entries (got 21)')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    def "commands form accepts exactly 20 entries (the boundary is inclusive)"() {
        given:
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch((1..20).collect { [deviceId: '10', command: 'on'] })

        then:
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 20
        0 * device.on()
        result.success == true
        result.sentCount == 20
        result.failedCount == 0
    }

    def "commands counts a returned success:false as a failure, not only a thrown one"() {
        given: 'the non-throwing failure path - a bypass fire that could not be confirmed'
        // Returned rather than thrown is this project's contract for a runtime (non-argument)
        // error, so the batch has to notice it. Stubbed because reaching it for real needs the
        // allowlist bypass plus a hub that answers the runmethod endpoint unconfirmably.
        script.metaClass.toolSendCommand = { d, c, p = null, w = null, cmds = null, t0 = null, st = true ->
            d == '11' ? [success: false, error: 'Command not confirmed', note: 'retry'] : [success: true, device: 'Lamp A']
        }

        when:
        def result = script._sendCommandBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '11', command: 'on']
        ])

        then: 'the aggregate tells the truth, so the documented fast path is not misleading'
        result.success == false
        result.sentCount == 1
        result.failedCount == 1

        and: 'the failed entry still carries the fields its schema promises'
        result.results[1].success == false
        result.results[1].deviceId == '11'
        result.results[1].command == 'on'
    }

    def "a batch with an entry whose reply was lost carries outcomeUnknown at the top, so recentWrites shows it"() {
        given:
        script.metaClass.toolSendCommand = { d, c, p = null, w = null, cmds = null, t0 = null, st = true ->
            d == '11' ? [success: false, outcomeUnknown: true, error: 'runmethod returned an empty/dropped response'] :
                [success: false, error: 'refused']
        }

        when:
        def lost = script._sendCommandBatch([[deviceId: '10', command: 'on'], [deviceId: '11', command: 'on']])
        def refused = script._sendCommandBatch([[deviceId: '10', command: 'on']])

        then:
        lost.outcomeUnknown == true
        script._writeOutcome(lost).outcome == 'unknown'
        !refused.containsKey('outcomeUnknown')
    }

    def "a batch where EVERY entry failed reports success false, listing every device"() {
        given: 'neither device exists'
        childDevicesList.clear()

        when:
        def result = sendBatch([
            [deviceId: '998', command: 'on'],
            [deviceId: '999', command: 'off']
        ])

        then: 'nothing landed, so the call genuinely did nothing and says so; the envelope flag comes from success:false'
        result.success == false
        !result.containsKey('isError')
        result.count == 2
        result.sentCount == 0
        result.failedCount == 2
        result.failedDeviceIds == ['998', '999']
        result.error.contains('2 of 2')
        result.note.contains('may still have actuated')

        and: 'partial is for a batch that half-landed -- this one did not'
        !result.containsKey('partial')
    }

    def "a partially failed batch is marked partial -- some devices already moved"() {
        given:
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '999', command: 'on']
        ])

        then:
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()

        and: 'partial and the note tell the caller Lamp A is already on'
        result.success == false
        result.partial == true
        !result.containsKey('isError')
        result.failedDeviceIds == ['999']
        result.error.contains('1 of 2')
        result.note.contains('ALREADY actuated')
    }

    def "a batch entry may carry a NUMERIC deviceId, resolving the same device as the string form"() {
        given: 'one device, addressed as a JSON number in the batch and as a string on its own'
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def batched = sendBatch([[deviceId: 10, command: 'on']])
        def single = script.toolSendCommand('10', 'on', [])

        then: 'both forms actuated the same device'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 2
        0 * a.on()

        and: 'the entry agrees with the single-device call, and reports the id coerced to a string'
        batched.results[0].success == true
        batched.results[0].device == single.device
        batched.results[0].deviceId == '10'
        batched.failedCount == 0
    }

    def "a batch entry's String parameters normalize exactly as the single-device form's do"() {
        given: 'the mangled wrapper the hub JSON parser hands through when a nested object defeats it'
        def mangled = '["{"hue":120,"saturation":50,"level":75}"]'
        def bulb = switchDevice(10, 'Colour Bulb', ['setColor'])
        childDevicesList << bulb
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def batched = sendBatch([[deviceId: '10', command: 'setColor', parameters: mangled]])
        def single = script.toolSendCommand('10', 'setColor', mangled)

        then: 'both routes handed the device the same repaired JSON text'
        nativeWrites.count { it.id == bulb.id && it.method == 'setColor' && it.args == [[type: 'STRING', value: '{"hue":120,"saturation":50,"level":75}']] } == 2
        0 * bulb.setColor(_)

        and: 'both report the same normalized parameters back'
        batched.results[0].parameters == single.parameters
        single.parameters == ['{"hue":120,"saturation":50,"level":75}']
    }

    def "a batch nearing the relay time budget stops early and hands back the untried tail"() {
        given: 'a cloud request whose budget was already spent before the loop started'
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }
        def tail = [[deviceId: '10', command: 'off'], [deviceId: '10', command: 'on']]

        when: 'the request clock reads 7000ms ago against a 6000ms budget'
        def result = script.toolSendCommand(null, null, null, null,
            [[deviceId: '10', command: 'on']] + tail, FIXED_NOW - 7000L)

        then: 'the first entry always goes; the rest never fired'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        nativeWrites.count { it.id == a.id && it.method == 'off' && it.args*.value == [] } == 0
        0 * a.off()

        and: 'the untried tail comes back, with what to do when a token in it is masked'
        result.success == false
        result.stoppedEarly == true
        result.count == 1
        result.results.size() == 1
        result.remainingCommands == tail
        result.error.contains('Stopped after attempting 1 of 3')
        result.note.contains('re-send ONLY remainingCommands')
        result.note.contains('use the value you sent')
    }

    def "a stopped batch's remainingCommands, masked by Hide access tokens, are refused when sent back as shown"() {
        given:
        settingsMap.relayBudgetMs = 6000
        settingsMap.redactAccessTokens = true
        script.metaClass._isCloudRequest = { -> true }
        childDevicesList << switchDevice(10, 'Lamp A', ['on', 'speak'])
        childDevicesList.each { registerNativeCommandDevice(it) }
        def tail = [[deviceId: '10', command: 'speak', parameters: ['http://x/cb?access_token=REALTOKEN123456789']]]
        def stopped = script.toolSendCommand(null, null, null, null, [[deviceId: '10', command: 'on']] + tail, FIXED_NOW - 7000L)

        when: 'the client re-sends exactly what the server showed it'
        def shown = script._redactAccessTokens(stopped).remainingCommands
        script.toolSendCommand(null, null, null, null, shown)

        then:
        stopped.remainingCommands == tail
        shown != tail
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('commands[0].parameters contains a redaction marker')
        !nativeWrites.any { it.method == 'speak' }
    }

    def "a batch with NO request clock times itself from the loop start, so nothing stops early"() {
        given: 'the same cloud budget, but the tool was called without a request clock'
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def result = sendBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '10', command: 'off'],
            [deviceId: '10', command: 'on']
        ])

        then: 'every entry went -- the fallback clock is this loop, not an epoch the budget is always past'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 2
        0 * a.on()
        nativeWrites.count { it.id == a.id && it.method == 'off' && it.args*.value == [] } == 1
        0 * a.off()

        and:
        result.success == true
        result.count == 3
        result.sentCount == 3
        !result.containsKey('stoppedEarly')
        !result.containsKey('remainingCommands')
    }

    def "both entry-failure shapes log at error under the send-command component"() {
        given: 'one entry throws; the other returns the structured failure the bypass path produces'
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String msg ->
            logged << [level: level, component: component, msg: msg]
        }
        script.metaClass.toolSendCommand = { d, c, p = null, w = null, cmds = null, t0 = null, st = true ->
            if (d == '11') return [success: false, error: 'Command not confirmed', note: 'retry']
            throw new IllegalArgumentException("Device not found: ${d}")
        }

        when:
        def result = script._sendCommandBatch([
            [deviceId: '10', command: 'on'],
            [deviceId: '11', command: 'on']
        ])

        then: 'neither shape is silent, and neither logs below the hub default level'
        result.failedCount == 2
        logged.size() == 2
        logged.every { it.level == 'error' && it.component == 'send-command' }
        logged[0].msg.contains('batch entry threw for 10 (on)')
        logged[1].msg.contains('batch entry failed for 11 (on)')
    }

    @spock.lang.Unroll
    def "commands is mutually exclusive with the single-device arguments (#scenario)"() {
        given: 'a device that would answer either form, so only the validation can stop it'
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand(deviceId, command, parameters, null, [[deviceId: '10', command: 'on']])

        then: 'rejected by name, and nothing fired'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('mutually exclusive')
        ex.message.contains(named)
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()

        where:
        scenario             | deviceId | command | parameters || named
        'deviceId as well'   | '10'     | null    | null       || 'deviceId'
        'command as well'    | null     | 'on'    | null       || 'command'
        'both as well'       | '10'     | 'on'    | null       || 'deviceId and command'
        'parameters as well' | null     | null    | ['75']     || 'parameters'
    }

    def "a padded string deviceId is trimmed to the canonical id in both forms"() {
        given:
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'a batch entry and a single-device call, both padded'
        def batch = sendBatch([[deviceId: ' 10 ', command: 'on']])
        def single = script.toolSendCommand('  10', 'off', null)

        then: 'both resolve device 10, and the batch reports the canonical id'
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * device.on()
        nativeWrites.count { it.id == device.id && it.method == 'off' && it.args*.value == [] } == 1
        0 * device.off()
        batch.success == true
        batch.results[0].deviceId == '10'
        single.success == true
    }

    def "commands rejects waitFor rather than silently ignoring it"() {
        given: 'a caller asking to confirm a batch the way they would confirm one device'
        def device = switchDevice(10, 'Lamp A')
        childDevicesList << device
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        script.toolSendCommand(null, null, null, [attribute: 'switch', expectedValue: 'on'],
            [[deviceId: '10', command: 'on']])

        then: 'told why, and pointed at the call that does confirm a whole set'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('waitFor is not supported with commands')
        ex.message.contains('hub_list_devices using deviceIds + waitFor')
        nativeWrites.count { it.id == device.id && it.method == 'on' && it.args*.value == [] } == 0
        0 * device.on()
    }

    @spock.lang.Unroll
    def "the single-device form still requires #missing"() {
        when:
        script.toolSendCommand(deviceId, command, null)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("${missing} is required")
        ex.message.contains('commands')      // names the alternative, rather than only the omission

        where:
        missing    | deviceId | command
        'deviceId' | null     | 'on'
        'command'  | '10'     | null
    }

    @spock.lang.Unroll
    def "via dispatch: hub_call_device_command with commands sends the batch and returns per-entry results (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def a = switchDevice(10, 'Lamp A')
        def b = switchDevice(11, 'Lamp B')
        childDevicesList << a << b
        childDevicesList.each { registerNativeCommandDevice(it) }

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [commands: [
            [deviceId: '10', command: 'on'],
            [deviceId: '11', command: 'on']
        ]])

        then:
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        nativeWrites.count { it.id == b.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * b.on()

        and:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.sentCount == 2
        inner.results*.deviceId == ['10', '11']

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_call_device_command with commands returns isError validation result on a malformed batch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [commands: [[command: 'on']]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('deviceId is required')

        where:
        useGateways << [true, false]
    }

    // The two forms need different arguments, so the tool declares no `required` array and the
    // gateway's missing-parameter pre-check cannot answer for it -- the handler's own runtime
    // message is what the caller has to see, and it has to name the batch form as the alternative.
    def "via the gateway envelope: an argument-less call reports the runtime requirement, naming both forms"() {
        given: 'gateway mode, so the call rides the gateway envelope rather than the leaf name'
        settingsMap.useGateways = true

        when:
        def response = mcpDriver.callTool('hub_manage_devices', [tool: 'hub_call_device_command', args: [:]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('deviceId is required (or pass a commands array')
    }

    @spock.lang.Unroll
    def "via dispatch: a partial batch and an all-failed batch both render isError (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def a = switchDevice(10, 'Lamp A')
        childDevicesList << a
        childDevicesList.each { registerNativeCommandDevice(it) }

        when: 'one entry lands and one does not'
        def partialResponse = mcpDriver.callTool('hub_call_device_command', [commands: [
            [deviceId: '10', command: 'on'],
            [deviceId: '999', command: 'on']
        ]])

        then: 'a failed entry is a tool execution error; partial says Lamp A is already on'
        nativeWrites.count { it.id == a.id && it.method == 'on' && it.args*.value == [] } == 1
        0 * a.on()
        partialResponse.error == null
        partialResponse.result.isError == true
        def partialInner = mcpDriver.parseInner(partialResponse)
        partialInner.partial == true
        !partialInner.containsKey('isError')

        when: 'nothing lands at all'
        def allFailedResponse = mcpDriver.callTool('hub_call_device_command', [commands: [
            [deviceId: '998', command: 'on'],
            [deviceId: '999', command: 'on']
        ]])

        then: 'the envelope says so too'
        allFailedResponse.error == null
        allFailedResponse.result.isError == true
        mcpDriver.parseInner(allFailedResponse).failedDeviceIds == ['998', '999']

        where:
        useGateways << [true, false]
    }

    // ---- Z-Wave manufacturer-id resolution ----------------------------------

    @spock.lang.Unroll
    def "_zwaveManufacturerName resolves #id -> #expected"() {
        expect:
        script._zwaveManufacturerName(id) == expected

        where:
        id        | expected
        '634'     | 'Zooz'        // Hubitat decimal wire form (0x027A)
        '99'      | 'GE/Jasco'    // decimal 0x0063
        '0x027A'  | 'Zooz'        // canonical hex, 0x-prefixed
        '027A'    | 'Zooz'        // bare hex (leading zero + hex letter)
        '0x63'    | 'GE/Jasco'    // hex short form
        '271'     | 'Fibaro'      // decimal 0x010F
        '9999'    | null          // unknown numeric id -> no invented name
        'Zooz'    | null          // already a brand name string -> untouched
        'Aeotec'  | null
        ''        | null
        null      | null
    }

    def "_withResolvedManufacturer adds manufacturerName beside a numeric id and keeps the raw"() {
        when:
        def out = script._withResolvedManufacturer([manufacturer: '634', zwNodeInfo: 'x', deviceModel: 'ZEN04'])

        then:
        out.manufacturer == '634'          // raw preserved for chaining
        out.manufacturerName == 'Zooz'
        out.deviceModel == 'ZEN04'
    }

    def "_withResolvedManufacturer leaves an unknown numeric id without a name"() {
        expect:
        def out = script._withResolvedManufacturer([manufacturer: '9999', zwNodeInfo: 'x'])
        out.manufacturer == '9999'
        !out.containsKey('manufacturerName')
    }

    def "_withResolvedManufacturer does not label a non-Z-Wave device (no zwNodeInfo/inClusters)"() {
        expect: "a numeric 'manufacturer' on data lacking any Z-Wave marker is NOT read as a Z-Wave id"
        def out = script._withResolvedManufacturer([manufacturer: '0', endpointId: '01'])
        out.manufacturer == '0'
        !out.containsKey('manufacturerName')
    }

    def "_withResolvedManufacturer leaves a brand-name manufacturer untouched"() {
        expect:
        def out = script._withResolvedManufacturer([manufacturer: 'Zooz'])
        out.manufacturer == 'Zooz'
        !out.containsKey('manufacturerName')
    }

    def "_withResolvedManufacturer never overwrites a manufacturerName already present"() {
        expect:
        def out = script._withResolvedManufacturer([manufacturer: '634', manufacturerName: 'Custom'])
        out.manufacturerName == 'Custom'
    }

    def "_withResolvedManufacturer passes through maps without a manufacturer and non-maps"() {
        expect:
        script._withResolvedManufacturer([firmwareVersion: '2.30']) == [firmwareVersion: '2.30']
        script._withResolvedManufacturer('scalar') == 'scalar'
        script._withResolvedManufacturer(null) == null
    }

    def "toolGetDevice details data section resolves a Z-Wave manufacturer id to a brand name"() {
        given:
        def device = new TestDevice(id: 10, deviceNetworkId: 'mcp-10')
        childDevicesList << device
        def model = [device: [id: 10, name: 'Zooz Plug', label: 'Zooz Plug',
            data: [manufacturer: '634', zwNodeInfo: '53-9C-...', deviceModel: 'ZEN04', firmwareVersion: '2.30']]]
        hubGet.register('/device/fullJson/10') { JsonOutput.toJson(model) }

        when:
        def result = script.toolGetDevice('10', 'details', ['data'])

        then:
        result.sections.data.manufacturer == '634'
        result.sections.data.manufacturerName == 'Zooz'
        result.sections.data.deviceModel == 'ZEN04'
    }

    def "toolGetDevice details data section omits manufacturerName for an unknown id"() {
        given:
        def device = new TestDevice(id: 10, deviceNetworkId: 'mcp-10')
        childDevicesList << device
        def model = [device: [id: 10, name: 'Odd Device', label: 'Odd Device',
            data: [manufacturer: '9999', zwNodeInfo: '53-9C-...']]]
        hubGet.register('/device/fullJson/10') { JsonOutput.toJson(model) }

        when:
        def result = script.toolGetDevice('10', 'details', ['data'])

        then:
        result.sections.data.manufacturer == '9999'
        !result.sections.data.containsKey('manufacturerName')
    }
}
