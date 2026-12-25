package server

import me.biocomp.hubitat_ci.api.common_api.ChildDeviceWrapper
import me.biocomp.hubitat_ci.app.HubitatAppScript
import support.ToolSpecBase
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/**
 * Spec for hub_manage_virtual_device (create path) in libraries/mcp-virtual-devices-lib.groovy.
 *
 * Covers:
 *   - Dispatch validation: mutually exclusive deviceType / customDriver, both missing
 *   - customDriver shape validation: non-Map, missing namespace, missing name, unknown key
 *   - Built-in types read from the hub's driver catalog, and the refusal when it cannot be read
 *   - addChildDevice run-time failures: success:false with a recovery note (outcomeUnknown when the cause is unknown)
 *   - Built-in deviceType path: success + unsupported type rejection
 *   - customDriver path: success (addChildDevice gets correct namespace + name)
 *   - customDriver not-found error translates to hub_list_drivers hint
 *   - Built-in path regression: still works after the dual-path refactor
 *
 * Mocking strategy for addChildDevice (5-arg form):
 *   addChildDevice(namespace, name, dni, null, props) routes through HubitatAppScript's
 *   private `childDeviceFactory` closure -- same pattern as addChildApp / childAppFactory.
 *   We reflect into childDeviceFactory and replace it with a test closure per feature.
 *   The closure receives (namespace, name, dni, hubId, props) and must return an object
 *   whose .id is readable. Device metadata and namespace persistence use native
 *   HTTP fixtures installed by the factory and the per-test POST recorder.
 *   Throw to simulate addChildDevice errors (UnknownDeviceTypeException shape, etc.).
 *
 * requireDestructiveConfirm seeding (confirm + 24h backup; the Write master gates
 * centrally at executeTool and defaults ON, so it needs no seed here):
 *   stateMap.lastBackupTimestamp    = 1234567890000L  (matches HarnessSpec fixed now())
 *   args.confirm                    = true
 */
class ToolManageVirtualDeviceSpec extends ToolSpecBase {

    // Per-test factory closure. wireChildDeviceFactory() installs it into the script.
    // Null means "not configured; addChildDevice should not be called in this test."
    Closure childDeviceFactoryStub = null
    Map nativeDataValues = [:]
    boolean nativeWriteFailure = false

    // Live /device/drivers shape (fw 2.5.3.149): built-in virtual drivers are type "sys" rows named
    // "Virtual ..." in the hubitat or demo namespace; user and non-virtual rows must not match.
    static final String DRIVER_CATALOG = JsonOutput.toJson([drivers: [
        [id: 101, name: 'Virtual Switch', namespace: 'hubitat', type: 'sys', category: 'Virtual'],
        [id: 102, name: 'Virtual Omni Sensor', namespace: 'hubitat', type: 'sys'],
        [id: 103, name: 'Virtual Demo Light', namespace: 'demo', type: 'sys'],
        [id: 104, name: 'Virtual Toaster', namespace: 'me', type: 'usr'],
        [id: 105, name: 'Generic Zigbee Outlet', namespace: 'hubitat', type: 'sys']
    ]])

    def setup() {
        hubGet.register('/device/drivers') { DRIVER_CATALOG }
        wireChildDeviceFactory()
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            assert path == '/device/runmethod'
            def payload = new JsonSlurper().parseText(body)
            assert payload.method == 'updateDataValue'
            if (nativeWriteFailure) throw new RuntimeException('simulated native data write failure')
            nativeDataValues[payload.args[0].value] = payload.args[1].value
            [success: true]
        }
    }

    /**
     * Reflect into HubitatAppScript's private childDeviceFactory field.
     *
     * HubitatAppScript uses childDeviceFactory as a combined accessor + factory closure:
     *   - getChildDevices()    calls childDeviceFactory("list")
     *   - addChildDevice(5-arg) calls childDeviceFactory(ns, name, dni, hubId, props)
     *
     * This dispatcher handles both ops: "list" returns childDevicesList (the shared
     * HarnessSpec fixture); any other first arg (a namespace String) routes to the
     * per-test childDeviceFactoryStub for create-time interception.
     */
    private void wireChildDeviceFactory() {
        def self = this
        def devListRef = childDevicesList
        def factoryField = HubitatAppScript.getDeclaredField('childDeviceFactory')
        factoryField.accessible = true
        factoryField.set(script, { Object... callArgs ->
            if (callArgs.length == 1 && callArgs[0] == 'list') {
                return devListRef
            }
            // 5-arg form: (namespace, typeName, dni, hubId, props)
            if (self.childDeviceFactoryStub == null) {
                throw new IllegalStateException(
                    "addChildDevice(${callArgs[0]}, ${callArgs[1]}, ${callArgs[2]}, ...) was called but " +
                    "childDeviceFactoryStub is null. Set it in given: before calling " +
                    "toolCreateVirtualDevice.")
            }
            def child = self.childDeviceFactoryStub.call(*callArgs)
            if (child) {
                def id = child.id.toString()
                self.hubGet.register("/device/fullJson/${id}") {
                    JsonOutput.toJson([device: [id: id.toInteger(), name: callArgs[4].name,
                        label: callArgs[4].label, deviceNetworkId: callArgs[2],
                        deviceTypeName: callArgs[1], deviceTypeNamespace: callArgs[0],
                        data: self.nativeDataValues, capabilities: [], currentStates: [:]], commands: []])
                }
            }
            child
        } as Closure)
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches HarnessSpec fixed now()
    }

    // -------- Safety gate --------

    def "create fails when the Write master is disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    @spock.lang.Unroll
    def "via dispatch: create fails when the Write master is disabled (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Write tools are disabled')

        where:
        useGateways << [true, false]
    }

    // -------- Dispatch validation: mutually exclusive / both missing / missing deviceLabel --------

    def "create rejects when both deviceType and customDriver are provided"() {
        given:
        enableWrite()

        when:
        script.toolManageVirtualDevice([
            action: 'create',
            deviceType: 'Virtual Switch',
            customDriver: [namespace: 'x', name: 'y'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('mutually exclusive')
    }

    @spock.lang.Unroll
    def "via dispatch: create rejects when both deviceType and customDriver are provided (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            customDriver: [namespace: 'x', name: 'y'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('mutually exclusive')

        where:
        useGateways << [true, false]
    }

    def "create rejects when neither deviceType nor customDriver is provided"() {
        given:
        enableWrite()

        when:
        script.toolManageVirtualDevice([
            action: 'create',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Either deviceType or customDriver is required')
    }

    @spock.lang.Unroll
    def "via dispatch: create rejects when neither deviceType nor customDriver is provided (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Either deviceType or customDriver is required')

        where:
        useGateways << [true, false]
    }

    def "dispatch rejects create with missing deviceLabel"() {
        given:
        enableWrite()

        when:
        script.toolManageVirtualDevice([
            action: 'create',
            deviceType: 'Virtual Switch',
            confirm: true
            // deviceLabel intentionally omitted
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('deviceLabel is required')
    }

    @spock.lang.Unroll
    def "via dispatch: rejects create with missing deviceLabel (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('deviceLabel is required')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "create refuses a #key that is not a non-blank string before anything is created (#value, useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device',
            [action: 'create', deviceType: 'Virtual Switch', deviceLabel: 'Porch', confirm: true] + [(key): value])

        then: 'an addChildDevice call would fail on the unset factory with another message'
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("${key} must be a non-blank string (got: ")

        where:
        key               | value   | useGateways
        'deviceLabel'     | '   '   | true
        'deviceLabel'     | ['x']   | false
        'deviceNetworkId' | 12345   | true
        'deviceNetworkId' | '  '    | false
    }

    // -------- customDriver shape validation --------

    def "create with customDriver not a Map throws"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            customDriver: 'not-a-map',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("customDriver must be an object")
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver not a Map returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: 'not-a-map',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("customDriver must be an object")

        where:
        useGateways << [true, false]
    }

    def "create with customDriver missing namespace throws"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            customDriver: [name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'namespace'")
        ex.message.contains("'name'")
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver missing namespace returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("'namespace'")
        mcpDriver.parseInner(response).error.contains("'name'")

        where:
        useGateways << [true, false]
    }

    def "create with customDriver missing name throws"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'my-ns'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'namespace'")
        ex.message.contains("'name'")
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver missing name returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'my-ns'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("'namespace'")
        mcpDriver.parseInner(response).error.contains("'name'")

        where:
        useGateways << [true, false]
    }

    // -------- customDriver success path --------

    @spock.lang.Unroll
    def "via dispatch: create with customDriver delegates to addChildDevice with correct namespace and name (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def capturedArgs = [:]
        def capturedDataValues = nativeDataValues
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '77'
            getIdAsLong() >> 77L
            getName() >> 'Levoit Classic 200S Humidifier'
            getLabel() >> 'Kitchen Humidifier Test'
            getDeviceNetworkId() >> 'mcp-virtual-TEST'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedArgs.namespace = ns
            capturedArgs.name      = name
            capturedArgs.dni       = dni
            capturedArgs.hubId     = hubId
            capturedArgs.props     = props
            fakeDevice
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'level99-vesync', name: 'Levoit Classic 200S Humidifier'],
            deviceLabel: 'Kitchen Humidifier Test',
            confirm: true
        ])

        then:
        capturedArgs.namespace == 'level99-vesync'
        capturedArgs.name      == 'Levoit Classic 200S Humidifier'
        capturedArgs.hubId     == null
        capturedArgs.props?.label == 'Kitchen Humidifier Test'
        capturedArgs.props?.name  == 'Levoit Classic 200S Humidifier'
        capturedDataValues['mcpDriverNamespace'] == 'level99-vesync'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.device.id == '77'
        inner.device.driverNamespace == 'level99-vesync'
        inner.device.driverType      == 'Levoit Classic 200S Humidifier'
        inner.device.typeName == inner.device.driverType

        where:
        useGateways << [true, false]
    }

    def "create with customDriver delegates to addChildDevice with correct namespace and name"() {
        given:
        enableWrite()
        def capturedArgs = [:]
        def capturedDataValues = nativeDataValues
        // ChildDeviceWrapper mock satisfies the HubitatAppScript castToType check in addChildDevice.
        // The factory installs native information using the lifecycle arguments.
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '77'
            getIdAsLong() >> 77L
            getName() >> 'Levoit Classic 200S Humidifier'
            getLabel() >> 'Kitchen Humidifier Test'
            getDeviceNetworkId() >> 'mcp-virtual-TEST'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            // Native writes are recorded separately; SDK calls remain forbidden.
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedArgs.namespace = ns
            capturedArgs.name      = name
            capturedArgs.dni       = dni
            capturedArgs.hubId     = hubId
            capturedArgs.props     = props
            fakeDevice
        }

        when:
        def result = script.toolCreateVirtualDevice([
            customDriver: [namespace: 'level99-vesync', name: 'Levoit Classic 200S Humidifier'],
            deviceLabel: 'Kitchen Humidifier Test',
            confirm: true
        ])

        then:
        capturedArgs.namespace == 'level99-vesync'
        capturedArgs.name      == 'Levoit Classic 200S Humidifier'
        capturedArgs.hubId     == null  // always null per 5-arg form convention
        capturedArgs.props?.label == 'Kitchen Humidifier Test'  // label propagates to addChildDevice props map
        capturedArgs.props?.name  == 'Levoit Classic 200S Humidifier'  // driver type name propagates to props
        // Verify namespace was persisted as a data value so hub_list_devices(scope:'owned') can read it back
        capturedDataValues['mcpDriverNamespace'] == 'level99-vesync'
        result.success == true
        result.device.id == '77'
        result.device.driverNamespace == 'level99-vesync'
        result.device.driverType      == 'Levoit Classic 200S Humidifier'
        // typeName is a deprecated alias for driverType; both must be present and equal in create response
        result.device.typeName == result.device.driverType
    }

    // -------- customDriver updateDataValue failure (defensive contract) --------

    @spock.lang.Unroll
    def "via dispatch: create succeeds with partial warning when native namespace persistence fails (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        nativeWriteFailure = true
        def mcpLogCalls = []
        script.metaClass.mcpLog = { String level, String component, String msg ->
            mcpLogCalls << [level: level, component: component, msg: msg]
        }
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '88'
            getIdAsLong() >> 88L
            getName() >> 'Levoit Classic 200S Humidifier'
            getLabel() >> 'Persistence Failure Test'
            getDeviceNetworkId() >> 'mcp-virtual-TEST-88'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> fakeDevice }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'NiklasGustafsson', name: 'Levoit Classic 200S Humidifier'],
            deviceLabel: 'Persistence Failure Test',
            confirm: true
        ])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.device.driverNamespace == 'NiklasGustafsson'
        inner.partialSuccess == true
        inner.warnings
        mcpLogCalls.any { it.level == 'warn' && it.msg.contains('mcpDriverNamespace') }

        where:
        useGateways << [true, false]
    }

    def "create succeeds with partial warning when native namespace persistence fails"() {
        // Defensive contract: create must NOT fail just because the data-value persistence step fails.
        // The namespace in the response is sourced from the validated arg, not from the data value,
        // so it is unaffected by the persistence failure.
        // A mcpLog("warn", ...) must fire so operators can diagnose the fallback condition.
        given:
        enableWrite()
        nativeWriteFailure = true
        def mcpLogCalls = []
        script.metaClass.mcpLog = { String level, String component, String msg ->
            mcpLogCalls << [level: level, component: component, msg: msg]
        }
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '88'
            getIdAsLong() >> 88L
            getName() >> 'Levoit Classic 200S Humidifier'
            getLabel() >> 'Persistence Failure Test'
            getDeviceNetworkId() >> 'mcp-virtual-TEST-88'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            // Simulate persistence failure
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> fakeDevice }

        when:
        def result = script.toolCreateVirtualDevice([
            customDriver: [namespace: 'NiklasGustafsson', name: 'Levoit Classic 200S Humidifier'],
            deviceLabel: 'Persistence Failure Test',
            confirm: true
        ])

        then:
        // (a) create still succeeds despite the persistence failure
        result.success == true
        // (b) driverNamespace in the response comes from the resolved arg, not the data value
        result.device.driverNamespace == 'NiklasGustafsson'
        result.partialSuccess == true
        result.warnings
        // (c) a warn-level mcpLog fired mentioning mcpDriverNamespace
        mcpLogCalls.any { it.level == 'warn' && it.msg.contains('mcpDriverNamespace') }
    }

    // -------- customDriver not-found error path --------

    def "create with customDriver: UnknownDeviceTypeException translates to hub_list_drivers hint"() {
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("UnknownDeviceTypeException: Driver not found")
        }

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'fake-namespace', name: 'fake-driver'],
            deviceLabel: 'Test Device',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fake-namespace:fake-driver')
        ex.message.contains('hub_list_drivers')
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver UnknownDeviceTypeException returns isError validation result with hub_list_drivers hint (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("UnknownDeviceTypeException: Driver not found")
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'fake-namespace', name: 'fake-driver'],
            deviceLabel: 'Test Device',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('fake-namespace:fake-driver')
        mcpDriver.parseInner(response).error.contains('hub_list_drivers')

        where:
        useGateways << [true, false]
    }

    def "create with customDriver: not-found error (message 'not found') also translates"() {
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("driver not found")
        }

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'my-ns', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('hub_list_drivers')
        ex.message.contains('my-ns:My Driver')  // namespace:name echo present (parity with sibling specs)
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver not-found error also translates (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("driver not found")
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'my-ns', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('hub_list_drivers')
        mcpDriver.parseInner(response).error.contains('my-ns:My Driver')

        where:
        useGateways << [true, false]
    }

    def "create with customDriver: any hub exception always surfaces hub_list_drivers hint (fail-closed)"() {
        // Invariant: any addChildDevice exception on the customDriver path surfaces as IllegalArgumentException
        // with the hub_list_drivers hint regardless of the exception class or message text.
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("some unexpected hub error that does not mention not-found")
        }

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'my-ns', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('hub_list_drivers')
        ex.message.contains('my-ns:My Driver')
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver any hub exception surfaces hub_list_drivers hint fail-closed (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("some unexpected hub error that does not mention not-found")
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'my-ns', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('hub_list_drivers')
        mcpDriver.parseInner(response).error.contains('my-ns:My Driver')

        where:
        useGateways << [true, false]
    }

    // -------- Built-in deviceType path (regression pin) --------

    @spock.lang.Unroll
    def "via dispatch: create with built-in deviceType still works after dual-path refactor (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def capturedArgs = [:]
        def capturedDataValues = nativeDataValues
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '42'
            getIdAsLong() >> 42L
            getName() >> 'Virtual Switch'
            getLabel() >> 'BAT Test Switch'
            getDeviceNetworkId() >> 'mcp-virtual-TEST'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedArgs.namespace = ns
            capturedArgs.name      = name
            capturedArgs.props     = props
            fakeDevice
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'BAT Test Switch',
            confirm: true
        ])

        then:
        capturedArgs.namespace == 'hubitat'
        capturedArgs.name      == 'Virtual Switch'
        capturedArgs.props?.label == 'BAT Test Switch'
        capturedArgs.props?.name  == 'Virtual Switch'
        capturedDataValues['mcpDriverNamespace'] == 'hubitat'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.device.id == '42'
        inner.device.driverNamespace == 'hubitat'
        inner.device.driverType      == 'Virtual Switch'
        inner.device.typeName == inner.device.driverType

        where:
        useGateways << [true, false]
    }

    def "create with built-in deviceType still works after dual-path refactor"() {
        given:
        enableWrite()
        def capturedArgs = [:]
        def capturedDataValues = nativeDataValues
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '42'
            getIdAsLong() >> 42L
            getName() >> 'Virtual Switch'
            getLabel() >> 'BAT Test Switch'
            getDeviceNetworkId() >> 'mcp-virtual-TEST'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedArgs.namespace = ns
            capturedArgs.name      = name
            capturedArgs.props     = props
            fakeDevice
        }

        when:
        def result = script.toolCreateVirtualDevice([
            deviceType: 'Virtual Switch',
            deviceLabel: 'BAT Test Switch',
            confirm: true
        ])

        then:
        capturedArgs.namespace == 'hubitat'
        capturedArgs.name      == 'Virtual Switch'
        capturedArgs.props?.label == 'BAT Test Switch'  // label propagates to addChildDevice props map
        capturedArgs.props?.name  == 'Virtual Switch'   // driver type name propagates to props
        // Verify namespace was persisted as a data value so hub_list_devices(scope:'owned') can read it back
        capturedDataValues['mcpDriverNamespace'] == 'hubitat'
        result.success == true
        result.device.id == '42'
        result.device.driverNamespace == 'hubitat'
        result.device.driverType      == 'Virtual Switch'
        // typeName is a deprecated alias for driverType; both must be present and equal in create response
        result.device.typeName == result.device.driverType
    }

    def "create with unsupported built-in deviceType throws descriptive error"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            deviceType: 'Virtual Toaster',
            deviceLabel: 'Test',
            confirm: true
        ])

        then: 'a user driver named Virtual ... is not a built-in; the refusal lists the hub\'s built-in virtual drivers only'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Virtual Toaster')
        ex.message.contains('Unsupported device type')
        ex.message.contains("This hub's built-in virtual drivers: Virtual Demo Light, Virtual Omni Sensor, Virtual Switch.")
        !ex.message.contains('Generic Zigbee Outlet')
    }

    def "create accepts any built-in virtual driver the hub lists and uses its namespace"() {
        given:
        enableWrite()
        def captured = [:]
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '77'
            getIdAsLong() >> 77L
            getDeviceNetworkId() >> 'mcp-virtual-DEMO'
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            captured = [ns: ns, name: name]
            fakeDevice
        }

        when:
        script.toolCreateVirtualDevice([deviceType: ' Virtual Demo Light ', deviceLabel: 'Demo', confirm: true])

        then: 'a type not in any hand-written list is accepted from the hub catalog, with the demo namespace'
        captured == [ns: 'demo', name: 'Virtual Demo Light']
    }

    @spock.lang.Unroll
    def "create refuses when the hub driver catalog cannot be read, before addChildDevice (#reply)"() {
        given:
        enableWrite()
        hubGet.register('/device/drivers') { if (reply == null) throw new IOException('offline'); reply }
        int created = 0
        childDeviceFactoryStub = { Object[] a -> created++; null }

        when:
        def result = script.toolCreateVirtualDevice([deviceType: 'Virtual Switch', deviceLabel: 'X', confirm: true])

        then:
        result.success == false
        result.error.contains('Nothing was created')
        created == 0

        where:
        reply << ['<html>login</html>', '{"rows":[]}', '', null]
    }

    def "tools/list does not read the hub driver catalog"() {
        when:
        def defs = script.getAllToolDefinitions()

        then:
        def vd = defs.find { it.name == 'hub_manage_virtual_device' }
        vd.inputSchema.properties.deviceType.enum == null
        !hubGet.calls.any { it.path == '/device/drivers' }
    }

    @spock.lang.Unroll
    def "customDriver refuses an unknown key (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [action: 'create',
            customDriver: [namespace: 'me', name: 'Drv', version: '1'], deviceLabel: 'X', confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('customDriver has an unknown key: version')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: create with unsupported built-in deviceType returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Toaster',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Virtual Toaster')
        mcpDriver.parseInner(response).error.contains('Unsupported device type')

        where:
        useGateways << [true, false]
    }

    def "create with built-in deviceType: UnknownDeviceTypeException returns a failure with the driver hint"() {
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("UnknownDeviceTypeException")
        }

        when:
        def result = script.toolCreateVirtualDevice([
            deviceType: 'Virtual Switch',
            deviceLabel: 'BAT Built-in Not-Found Test',
            confirm: true
        ])

        then:
        result.success == false
        result.error.contains('could not create it')
    }

    @spock.lang.Unroll
    def "via dispatch: create with built-in deviceType UnknownDeviceTypeException becomes isError with firmware hint (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            throw new Exception("UnknownDeviceTypeException")
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'BAT Built-in Not-Found Test',
            confirm: true
        ])

        then: 'a run-time failure: success false, marked isError'
        response.error == null
        response.result.isError == true
        response.result.content[0].text.contains('could not create it')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: a built-in create whose addChildDevice throws '#hubMessage' is a run-time failure with its note"() {
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> throw new Exception(hubMessage) }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create', deviceType: 'Virtual Switch', deviceLabel: 'Throwing Create', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains(error)
        inner.note == note
        (inner.outcomeUnknown == true) == unknown

        where:
        hubMessage       | unknown || error                                     | note
        'already exists' | false   || "already exists or conflicts"             | 'Pass another deviceNetworkId, or omit it to have one generated.'
        'boom'           | true    || 'Failed to create virtual device: boom'   | "Check hub_list_devices(scope='owned') before retrying."
    }

    // -------- hub_list_devices(scope='owned') --------

    def "the owned inventory honors limit and cursor and clamps the maximum limit"() {
        given:
        (0..<6).each { int index ->
            childDevicesList << new support.TestDevice(id: 200 + index, name: 'Virtual Switch', label: "Paged Virtual ${index}",
                deviceNetworkId: "mcp-virtual-page-${index}", typeName: 'Virtual Switch')
        }
        support.NativeInventoryFixture.registerDevicesPage(hubGet) { -> childDevicesList }

        when: 'the limit is smaller than the virtual inventory'
        def first = script.toolListDevices([scope: 'owned', limit: 3])

        then:
        first.devices*.id == ['200', '201', '202']
        first.devices[0].driver == 'Virtual Switch'
        first.count == 3
        first.total == 6
        first.offset == 0
        first.limit == 3
        first.hasMore == true
        first.nextCursor == '3'

        when: 'the maximum declared integer limit would overflow start plus limit'
        def maximumLimitPage = script.toolListDevices([scope: 'owned', cursor: '1', limit: Integer.MAX_VALUE])

        then: 'the end is clamped to the inventory without wrapping negative'
        maximumLimitPage.devices*.id == ['201', '202', '203', '204', '205']
        maximumLimitPage.offset == 1
        maximumLimitPage.limit == Integer.MAX_VALUE
        maximumLimitPage.hasMore == false
        !maximumLimitPage.containsKey('nextCursor')

        when: 'cursor selects the next page and emits the next cursor'
        def cursorPage = script.toolListDevices([scope: 'owned', cursor: '2', limit: 2])

        then:
        cursorPage.devices*.id == ['202', '203']
        cursorPage.nextCursor == '4'
    }

    @spock.lang.Unroll
    def "owned detail prefers the saved driver namespace over the native one (data=#stored, native=#namespace, gateway=#gateway)"() {
        given:
        settingsMap.useGateways = gateway
        childDevicesList << new support.TestDevice(id: 99, name: 'SDK stale', deviceNetworkId: 'mcp-99')
        hubGet.register('/hub2/devicesList') {
            JsonOutput.toJson([devices: [[key: 'DEV-99', data: [id: 99, name: 'Native label', secondaryName: 'Generic Component',
                type: 'My Custom Driver', dni: 'mcp-99', isVirtual: true], children: []]]])
        }
        hubGet.register('/hub2/vrb/devices') { JsonOutput.toJson([[id: 99, capabilities: []]]) }
        hubGet.register('/device/fullJson/99') {
            JsonOutput.toJson([device: [id: 99, name: 'Generic Component', label: 'Native label',
                deviceNetworkId: 'mcp-99', deviceTypeName: 'My Custom Driver', deviceTypeNamespace: namespace,
                data: stored ? [mcpDriverNamespace: stored] : [:], capabilities: [], currentStates: [:]], commands: []])
        }

        when:
        def response = mcpDriver.callTool('hub_list_devices', [scope: 'owned', format: 'detailed'])

        then:
        response.error == null
        !response.result.isError
        def result = mcpDriver.parseInner(response)
        result.devices.size() == 1
        result.devices[0].id == '99'
        result.devices[0].label == 'Native label'
        result.devices[0].name == 'Generic Component'
        result.devices[0].driverNamespace == expected
        result.devices[0].driver == 'My Custom Driver'
        result.devices[0].deviceNetworkId == 'mcp-99'

        where:
        [stored, namespace, expected, gateway] << [true, false].collectMany { gw ->
            [['persisted-ns', 'native-ns', 'persisted-ns'], [null, 'native-ns', 'native-ns'],
             ['hubitat', 'wrong-ns', 'hubitat'], [null, 'hubitat', 'hubitat']].collect { it + [gw] }
        }
    }

    // -------- M3: cause-chain probe (two-arg IllegalArgumentException ctor) --------

    def "create with customDriver: thrown IllegalArgumentException preserves cause chain"() {
        // Verifies that the two-arg constructor IllegalArgumentException(msg, e) preserves the
        // original exception as .cause. If the Hubitat sandbox strips cause chains, .cause would be
        // null; this spec detects that regression.
        given:
        enableWrite()
        def originalEx = new Exception("root cause message")
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> throw originalEx }

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'x-ns', name: 'X Driver'],
            deviceLabel: 'Cause Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.cause != null           // two-arg ctor preserved the cause
        ex.cause.is(originalEx)    // exact same instance
    }

    @spock.lang.Unroll
    def "via dispatch: create with customDriver IllegalArgumentException root cause echoed in isError validation result message (useGateways=#useGateways)"() {
        // Dispatch envelope flattens exception to message string -- can't inspect .cause through render.
        // Parallel assertion: root-cause text is woven into the isError validation result message via the
        // "(Hub reported: ...)" suffix in toolCreateVirtualDevice (libraries/mcp-virtual-devices-lib.groovy).
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def originalEx = new Exception("root cause message")
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> throw originalEx }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'x-ns', name: 'X Driver'],
            deviceLabel: 'Cause Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('root cause message')
        mcpDriver.parseInner(response).error.contains('hub_list_drivers')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: create with built-in failure root cause echoed in isError message (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def originalEx = new Exception("UnknownDeviceTypeException: not found")
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> throw originalEx }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'Cause Test Built-in',
            confirm: true
        ])

        then:
        response.error == null
        response.result.isError == true
        response.result.content[0].text.contains('UnknownDeviceTypeException: not found')

        where:
        useGateways << [true, false]
    }

    // -------- M6: blank deviceType + customDriver mutex, whitespace namespace/name, non-String --------

    def "create: blank-after-trim deviceType with customDriver present triggers mutex error"() {
        // Groovy truthiness: '  ' (whitespace) is truthy, so without explicit trimming
        // the dispatch would silently route to customDriver, hiding a caller ambiguity.
        // After trim '  ' becomes '' which is falsy -- but that alone would drop to the
        // "both provided" false branch and silently take customDriver. The guard must reject explicitly.
        given:
        enableWrite()

        when:
        script.toolManageVirtualDevice([
            action: 'create',
            deviceType: '   ',
            customDriver: [namespace: 'x', name: 'y'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('mutually exclusive')
    }

    @spock.lang.Unroll
    def "via dispatch: create blank-after-trim deviceType with customDriver present triggers mutex error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: '   ',
            customDriver: [namespace: 'x', name: 'y'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('mutually exclusive')

        where:
        useGateways << [true, false]
    }

    def "create: blank-after-trim deviceType without customDriver triggers missing-arg error"() {
        // A blank-after-trim deviceType with no customDriver should surface the "either required" error,
        // not a cryptic null/empty failure from deeper in the chain.
        given:
        enableWrite()

        when:
        script.toolManageVirtualDevice([
            action: 'create',
            deviceType: '   ',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Either deviceType or customDriver is required')
    }

    @spock.lang.Unroll
    def "via dispatch: create blank-after-trim deviceType without customDriver triggers missing-arg error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: '   ',
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Either deviceType or customDriver is required')

        where:
        useGateways << [true, false]
    }

    def "create: whitespace-only customDriver namespace throws descriptive error"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: '   ', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('non-empty strings')
        ex.message.contains("'namespace'")
    }

    @spock.lang.Unroll
    def "via dispatch: create whitespace-only customDriver namespace returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: '   ', name: 'My Driver'],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('non-empty strings')
        mcpDriver.parseInner(response).error.contains("'namespace'")

        where:
        useGateways << [true, false]
    }

    def "create: whitespace-only customDriver name throws descriptive error"() {
        given:
        enableWrite()

        when:
        script.toolCreateVirtualDevice([
            customDriver: [namespace: 'my-ns', name: '   '],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('non-empty strings')
        ex.message.contains("'name'")
    }

    @spock.lang.Unroll
    def "via dispatch: create whitespace-only customDriver name returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 'my-ns', name: '   '],
            deviceLabel: 'Test',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('non-empty strings')
        mcpDriver.parseInner(response).error.contains("'name'")

        where:
        useGateways << [true, false]
    }

    def "create: non-String (numeric) customDriver namespace coerces then rejects if blank"() {
        // Non-String values (e.g. 123) coerce via toString() then trim() -- a numeric 123 is
        // non-blank so it gets passed through to the hub (which will reject it with a clear error);
        // a whitespace-only String gets caught here before reaching the hub.
        given:
        enableWrite()
        def capturedNs = null
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '55'
            getIdAsLong() >> 55L
            getName() >> 'test-driver'
            getLabel() >> 'Coerce Test'
            getDeviceNetworkId() >> 'mcp-virtual-coerce'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedNs = ns
            fakeDevice
        }

        when:
        def result = script.toolCreateVirtualDevice([
            customDriver: [namespace: 123, name: 'test-driver'],
            deviceLabel: 'Coerce Test',
            confirm: true
        ])

        then:
        // Numeric 123 coerces to String "123" -- non-blank, passes validation, reaches hub
        capturedNs == '123'
        result.success == true
    }

    @spock.lang.Unroll
    def "via dispatch: create non-String numeric customDriver namespace coerces then succeeds (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def capturedNs = null
        def fakeDevice = Mock(ChildDeviceWrapper) {
            getId() >> '55'
            getIdAsLong() >> 55L
            getName() >> 'test-driver'
            getLabel() >> 'Coerce Test'
            getDeviceNetworkId() >> 'mcp-virtual-coerce'
            getCapabilities() >> { throw new AssertionError('SDK capabilities read') }
            getSupportedCommands() >> { throw new AssertionError('SDK commands read') }
            getSupportedAttributes() >> { throw new AssertionError('SDK attributes read') }
            currentValue(_) >> { throw new AssertionError('SDK state read') }
            updateDataValue(_, _) >> { throw new AssertionError('SDK data write') }
        }
        childDeviceFactoryStub = { ns, name, dni, hubId, props ->
            capturedNs = ns
            fakeDevice
        }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            customDriver: [namespace: 123, name: 'test-driver'],
            deviceLabel: 'Coerce Test',
            confirm: true
        ])

        then:
        capturedNs == '123'
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true

        where:
        useGateways << [true, false]
    }

    // -------- M8: addChildDevice returns null --------

    def "create: addChildDevice returning null is an unknown outcome with partial-registration guidance"() {
        given:
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> null }

        when:
        def result = script.toolCreateVirtualDevice([
            deviceType: 'Virtual Switch',
            deviceLabel: 'Null Return Test',
            confirm: true
        ])

        then:
        result.success == false
        result.error.contains('addChildDevice returned null')
        result.error.contains('partially registered')
        result.outcomeUnknown == true
    }

    @spock.lang.Unroll
    def "via dispatch: create addChildDevice returning null becomes isError with partial-registration guidance (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        childDeviceFactoryStub = { ns, name, dni, hubId, props -> null }

        when:
        def response = mcpDriver.callTool('hub_manage_virtual_device', [
            action: 'create',
            deviceType: 'Virtual Switch',
            deviceLabel: 'Null Return Test',
            confirm: true
        ])

        then: 'a run-time failure: success false, marked isError'
        response.error == null
        response.result.isError == true
        response.result.content[0].text.contains('addChildDevice returned null')
        response.result.content[0].text.contains('partially registered')

        where:
        useGateways << [true, false]
    }
}
