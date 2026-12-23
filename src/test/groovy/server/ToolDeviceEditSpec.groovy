package server

import spock.lang.Shared
import support.TestChildApp
import support.TestDevice
import support.ToolSpecBase

/**
 * Spec for the device edit/create surface added in issue #259:
 *
 *   - hub_update_device  -> toolUpdateDevice  : enabled, tags and dispatch coverage (the full write
 *                                               contract lives in ToolDeviceConfigurationWriteSpec)
 *   - hub_create_device  -> toolCreateDevice  : create from a driver-type id, link a Hub Mesh device,
 *                                               or read and import MQTT devices
 *   - hub_get_compatible_devices -> toolGetCompatibleDevices : Hubitat's static compat catalog
 *
 * Every feature has a direct-call (unit) variant AND a dispatch-envelope variant
 * (mcpDriver.callTool, @Unroll'd over useGateways) per the CONTRIBUTING rule.
 *
 * Mocking strategy (see docs/testing.md + ToolAppsDriversSpec):
 *   - hubInternalGet         : routed by HarnessSpec to the @Shared HubInternalGetMock
 *                              (hubGet.register(key) closures). Production passes query
 *                              parameters as a MAP (an embedded '?' in the path 404s exact hub
 *                              routes -- see the _hubRequest guard), and the mock recomposes
 *                              'path?k=v&k=v' from that map, so a registration key still reads
 *                              like '/device/createVirtual?deviceTypeId=500'. Values in the
 *                              key are RAW -- never pre-encoded, since the query map encodes.
 *   - hubInternalPostFormRaw : not on HubitatAppScript, stubbed per-test on script.metaClass
 *                              (captures the Device Info /device/update form).
 *
 * The Write master defaults ON; dispatch write-disabled tests seed settingsMap.enableWrite=false
 * and assert the central executeTool gate. hub_create_device gates on confirm==true (not a
 * destructive backup), so no lastBackupTimestamp seeding is needed.
 */
class ToolDeviceEditSpec extends ToolSpecBase {

    @Shared private TestChildApp appStub = new TestChildApp(id: 1L, label: 'MCP')

    def setupSpec() {
        appExecutor.getApp() >> appStub
    }

    def cleanup() {
        appStub.settingsStore.clear()
        appStub.updateSettingFailure = null
    }

    private static Map decodeForm(String body) {
        body.split('&').collectEntries { pair ->
            def parts = pair.split('=', 2)
            [(URLDecoder.decode(parts[0], 'UTF-8')): URLDecoder.decode(parts.length > 1 ? parts[1] : '', 'UTF-8')]
        }
    }

    def setup() {
        hubGet.register('/device/drivers') {
            '{"drivers":[{"id":500,"type":"sys"},{"id":12,"type":"sys"},{"id":999,"type":"sys"}]}'
        }
    }

    private static String completeDeviceFormJson(String text) {
        def full = new groovy.json.JsonSlurper().parseText(text)
        def defaults = [id: 10, version: 0, controllerType: 'LAN', name: 'Fixture', label: '',
            zigbeeId: null, maxEvents: 10, maxStates: 10, spammyThreshold: 100,
            deviceNetworkId: 'fixture-10', deviceTypeId: 100, deviceTypeReadableType: 'User',
            roomId: null, meshEnabled: false, retryEnabled: false, meshFullSync: false,
            showOnHome: false, defaultCurrentState: '',
            locationId: 1, hubId: 1, groupId: null, tags: '', defaultIcon: null, notes: null]
        full.device = defaults + full.device
        full.homeKitEnabled = false
        full.dashboards = []
        groovy.json.JsonOutput.toJson(full)
    }


    // ============================================================
    // hub_update_device
    // ============================================================

    private Map deviceModel(Map device = [:]) {
        new groovy.json.JsonSlurper().parseText(completeDeviceFormJson(groovy.json.JsonOutput.toJson(
            [device: [id: 10, name: 'Generic Switch', label: 'Office Lamp', deviceNetworkId: 'AB', version: 3] + device])))
    }

    private void registerModel(Map model) {
        childDevicesList << new TestDevice(id: 10, name: 'Generic Switch', label: 'Office Lamp')
        hubGet.register('/device/fullJson/10') { params -> groovy.json.JsonOutput.toJson(model) }
    }

    private Map callUpdate(boolean useGateways, Map args) {
        useGateways ? mcpDriver.callTool('hub_manage_devices', [tool: 'hub_update_device', args: args]) :
            mcpDriver.callTool('hub_update_device', args)
    }

    @spock.lang.Unroll
    def "enabled=false is #outcome from the single read-back"() {
        given:
        def model = [device: [id: 10, label: 'Switch', disabled: false]]
        childDevicesList << new TestDevice(id: 10, name: 'Sw', label: 'Switch')
        def reads = 0
        hubGet.register('/device/fullJson/10') { params ->
            if (++reads > 1 && after == null) return ''
            if (reads > 1) model.device.disabled = after
            groovy.json.JsonOutput.toJson(model)
        }
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String json, int t = 420, boolean r = false ->
            posts << [path: path, body: new groovy.json.JsonSlurper().parseText(json)]; ''
        }

        when:
        def result = script.toolUpdateDevice([deviceId: '10', fields: [enabled: false]])

        then:
        posts == [[path: '/device/disable', body: [id: 10, disable: true]]]
        reads == 2
        result.success == (outcome == 'confirmed')
        if (outcome == 'confirmed') {
            assert result.changes == [[property: 'enabled', oldValue: true, newValue: false]]
            assert !result.errors
        } else {
            assert result.changes.empty
            assert result.errors*.property == ['enabled']
            assert result.errors[0].error.contains(message)
        }

        where:
        outcome       | after | message
        'confirmed'   | true  | null
        'a mismatch'  | false | 'enabled reads back as true'
        'unconfirmed' | null  | 'could not be read back'
    }

    def "tags are joined into the Device Info form and confirmed against the normalized read-back"() {
        given:
        def model = deviceModel(tags: 'old')
        registerModel(model)
        def forms = []
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean r = false ->
            forms << [path: path, form: decodeForm(body)]
            model.device.tags = [' kitchen ', 'downstairs', '']
            [status: 200, data: '']
        }

        when:
        def result = script.toolUpdateDevice([deviceId: '10', fields: [tags: ['kitchen', 'downstairs']]])

        then: 'one form, the joined tags, and the identity fields at their current values'
        forms*.path == ['/device/update']
        forms[0].form.tags == 'kitchen,downstairs'
        forms[0].form.label == 'Office Lamp'
        forms[0].form.name == 'Generic Switch'
        forms[0].form.deviceNetworkId == 'AB'
        forms[0].form.version == '3'
        result.success == true
        result.changes == [[property: 'tags', oldValue: ['old'], newValue: ['kitchen', 'downstairs']]]
    }

    def "a field that already had the requested value is saved but reported unchanged"() {
        given:
        def model = deviceModel(tags: 'old')
        registerModel(model)
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean r = false ->
            model.device.tags = ['new']
            [status: 200, data: '']
        }

        when:
        def result = script.toolUpdateDevice([deviceId: '10', fields: [label: 'Office Lamp', tags: ['new']]])

        then:
        result.success == true
        result.changes*.property == ['tags']
        result.unchanged == ['label']
    }

    @spock.lang.Unroll
    def "a tags read-back of #nativeTags does not confirm #wanted"() {
        given:
        def model = deviceModel(tags: 'original')
        registerModel(model)
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean r = false ->
            model.device.tags = nativeTags
            [status: 200, data: '']
        }

        when:
        def result = script.toolUpdateDevice([deviceId: '10', fields: [tags: wanted]])

        then:
        result.success == false
        result.changes.empty
        result.errors.find { it.property == 'tags' }?.error?.contains(message)

        where:
        nativeTags    | wanted      | message
        'original'    | ['kitchen'] | 'tags reads back as'
        [1, 2]        | []          | 'could not be read back'
        'kitchen,den' | ['kitchen'] | 'tags reads back as'
    }

    @spock.lang.Unroll
    def "via dispatch: hub_update_device saves fields and preferences (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def model = deviceModel()
        model.settings = [[name: 'logEnable', type: 'bool', value: 'true']]
        model.inputValues = []
        registerModel(model)
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String json, int t = 420, boolean r = false ->
            def body = new groovy.json.JsonSlurper().parseText(json)
            posts << path
            model.device.showOnHome = body.showOnHome
            body.preferences.each { pref -> model.settings.find { it.name == pref.name }.value = pref.value.toString() }
            [success: true]
        }

        when:
        def response = callUpdate(useGateways, [deviceId: '10', fields: [showOnHome: true], preferences: [logEnable: false]])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.changes*.property == ['showOnHome', 'preference.logEnable']
        posts == ['/device/preference/save']

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: #fragment is an isError validation result before any read (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        childDevicesList << new TestDevice(id: 10, label: 'Office Lamp')

        when:
        def response = callUpdate(useGateways, [deviceId: '10'] + args)

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(fragment)
        !hubGet.calls.any { it.path.startsWith('/device/fullJson') }

        where:
        [useGateways, row] << [[true, false], [
            [[label: 'Old top-level shape'], 'Unknown hub_update_device argument: label'],
            [[:], 'Nothing to update'],
            [[fields: [deviceTypeId: 12]], 'SAFETY CHECK FAILED']
        ]].combinations()
        args = row[0]
        fragment = row[1]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_update_device is blocked when the Write master is off (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false
        childDevicesList << new TestDevice(id: 10, label: 'Office Lamp')

        when:
        def response = callUpdate(useGateways, [deviceId: '10', fields: [tags: ['kitchen']]])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Write tools are disabled')
        !hubGet.calls.any { it.path.startsWith('/device/fullJson') }

        where:
        useGateways << [true, false]
    }

    // ============================================================
    // hub_create_device
    // ============================================================

    @spock.lang.Unroll
    def "toolCreateDevice labels a built-in-driver device with one Device Info save when the save #outcome"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 1)]
        def model = new groovy.json.JsonSlurper().parseText(completeDeviceFormJson('{"device":{"id":777,"label":"","name":"Generic LAN Driver","deviceTypeName":"Generic LAN Driver","virtual":false,"capabilities":["Switch"]}}'))
        if (outcome == 'cannot be built') model.device.remove('version')
        def events = []
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '{"success":true,"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params -> events << 'read'; groovy.json.JsonOutput.toJson(model) }
        def forms = []
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean r = false ->
            assert path == '/device/update'
            def form = decodeForm(body)
            forms << form
            events << 'form'
            if (outcome == 'throws') throw new RuntimeException('connection reset')
            if (outcome == 'applies the label') model.device.label = form.label
            [status: 200, data: '']
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', label: 'Garage Bridge', confirm: true])

        then: 'the created device is kept and selected whatever the label save does'
        result.success == true
        result.deviceId == '777'
        appStub.settingsStore.selectedDevices == [type: 'capability.*', value: ['1', '777']]
        events == expectedEvents
        forms.every { it.label == 'Garage Bridge' && it.name == 'Generic LAN Driver' && it.version == '0' }

        and:
        if (outcome == 'applies the label') {
            assert result.label == 'Garage Bridge'
            assert result.warnings == null
            assert result.message.contains("labeled 'Garage Bridge'")
        } else {
            assert result.label == ''
            assert result.warnings.any { it.contains("label 'Garage Bridge' could not be applied") && it.contains(reason) }
            assert result.message.contains('WARNING')
        }

        where:
        outcome             | expectedEvents                   | reason
        'applies the label' | ['read', 'read', 'form', 'read'] | null
        'is a no-op'        | ['read', 'read', 'form', 'read'] | 'the label did not read back'
        'throws'            | ['read', 'read', 'form']         | 'Device Info save failed'
        'cannot be built'   | ['read', 'read']                 | 'missing version'
    }

    def "toolCreateDevice passes the label to a user-driver create and needs no follow-up save"() {
        given:
        hubGet.register('/device/drivers') { '{"drivers":[{"id":500,"type":"usr"}]}' }
        hubGet.register('/device/createVirtual?deviceTypeId=500&deviceLabel=Garage Bridge') { params -> '{"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params ->
            '{"device":{"id":777,"label":"Garage Bridge","name":"Custom Software Driver","virtual":true,"capabilities":["Switch"]}}'
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean r = false ->
            throw new AssertionError('a user-driver create is labelled by the create itself')
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', label: 'Garage Bridge', confirm: true])

        then:
        result.success == true
        result.label == 'Garage Bridge'
        result.warnings == null
        hubGet.calls*.key == [
            '/device/drivers',
            '/device/createVirtual?deviceTypeId=500&deviceLabel=Garage Bridge',
            '/device/fullJson/777'
        ]
    }

    def "toolCreateDevice with present-but-null mesh keys still does a normal driver create (not diverted to link)"() {
        given: 'a driver create with meshSource* explicitly null -- must NOT be pushed onto the link form'
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '{"success":true,"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params ->
            groovy.json.JsonOutput.toJson([device: [id: 777, label: 'X', name: 'Generic LAN Driver',
                deviceTypeName: 'Generic LAN Driver', virtual: false, capabilities: ['Switch']]])
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', meshSourceHubId: null, meshSourceDeviceId: null, confirm: true])

        then: 'the driver-create path runs; no "not both" throw, no divert to the mesh link GET'
        result.success == true
        result.deviceId == '777'
        result.alreadyLinked != true
        !hubGet.calls.any { it.key?.toString()?.startsWith('/device/createLinked/') }
    }

    def "toolCreateDevice warns when the driver looks radio-type"() {
        given:
        hubGet.register('/device/sysDriverByIdJson/12') { params -> '{"success":true,"deviceId":88}' }
        hubGet.register('/device/fullJson/88') { params ->
            '{"device":{"id":88,"label":"Z-Wave Shell","name":"Generic Z-Wave Switch","deviceTypeReadableType":"Z-Wave Plus Switch","controllerType":"ZWV"}}'
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '12', confirm: true])

        then:
        result.success == true
        result.deviceId == '88'
        result.warnings != null
        result.warnings.any { it.contains('radio-type') }
        result.message.contains('WARNING')
    }

    def "toolCreateDevice rejects a missing confirm"() {
        when:
        script.toolCreateDevice([deviceTypeId: '500'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm=true is required')
    }

    def "toolCreateDevice rejects a missing deviceTypeId"() {
        when:
        script.toolCreateDevice([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('deviceTypeId is required')
    }

    def "toolCreateDevice returns a structured error when the hub fails to create"() {
        given:
        hubGet.register('/device/sysDriverByIdJson/999') { params -> '{"success":false,"errorMessage":"No such driver type"}' }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '999', confirm: true])

        then:
        result.success == false
        result.error.contains('No such driver type')
        result.note.contains('hub_list_drivers')
        !hubGet.calls.any { it.path == '/device/createVirtual' }
    }

    def "toolCreateDevice selects the user-driver create route before attempting any creation"() {
        given:
        hubGet.register('/device/drivers') { '{"drivers":[{"id":500,"type":"usr"}]}' }
        hubGet.register('/device/sysDriverByIdJson/500') { params ->
            '{"success":false,"errorMessage":"Driver 500 not found."}'
        }
        hubGet.register('/device/createVirtual?deviceTypeId=500') { params ->
            // Current Vue treats a returned deviceId as success; this response has no success flag.
            '{"deviceId":777}'
        }
        hubGet.register('/device/fullJson/777') { params ->
            '{"device":{"id":777,"label":"Custom Software Device","name":"Custom Software Driver","deviceTypeName":"Custom Software Driver","virtual":true,"capabilities":["Switch"]}}'
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == true
        result.deviceId == '777'
        result.deviceTypeId == '500'
        hubGet.calls*.key == [
            '/device/drivers',
            '/device/createVirtual?deviceTypeId=500',
            '/device/fullJson/777'
        ]
    }

    @spock.lang.Unroll
    def "an unusable driver catalog #catalog refuses creation before either mutating endpoint"() {
        given:
        hubGet.register('/device/drivers') { catalog }
        hubGet.register('/device/sysDriverByIdJson/500') { '{"success":true,"deviceId":777}' }
        hubGet.register('/device/createVirtual?deviceTypeId=500') { '{"deviceId":778}' }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == false
        result.error
        hubGet.calls*.key == ['/device/drivers']

        where:
        catalog << ['<html>Login</html>', '{}', '{"drivers":[]}',
            '{"drivers":[{"id":500}]}', '{"drivers":[{"id":500,"type":"dep"}]}',
            '{"drivers":[{"id":500,"type":"unknown"}]}',
            '{"drivers":[{"id":500,"type":"usr"},{"id":500,"type":"sys"}]}']
    }

    @spock.lang.Unroll
    def "a #driverType creation with #failure never tries a second create route"() {
        given:
        hubGet.register('/device/drivers') { groovy.json.JsonOutput.toJson([drivers: [[id: 500, type: driverType]]]) }
        def path = driverType == 'usr' ? '/device/createVirtual?deviceTypeId=500' : '/device/sysDriverByIdJson/500'
        hubGet.register(path) {
            if (failure == 'transport loss') throw new RuntimeException('connection dropped after request')
            if (failure == 'non-JSON response') return '<html>Proxy error</html>'
            if (failure == 'empty reply') return ''
            if (failure == 'device id 0') return '{"deviceId":0}'
            if (failure == 'possible created ID') return '{"success":false,"deviceId":777,"errorMessage":"Driver not found"}'
            return '{"success":false,"errorMessage":"Driver not found"}'
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == false
        (result.outcomeUnknown == true) == (failure in ['transport loss', 'non-JSON response', 'empty reply'])
        hubGet.calls*.key == ['/device/drivers', path]

        where:
        [driverType, failure] << [['sys', 'usr'], ['transport loss', 'non-JSON response', 'empty reply', 'device id 0', 'possible created ID', 'explicit refusal']].combinations()
    }

    def "toolCreateDevice does not retry after an ambiguous primary create exception"() {
        given:
        hubGet.register('/device/sysDriverByIdJson/500') { params ->
            throw new RuntimeException('connection dropped after request')
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.note.contains("hub_list_devices(scope='all')")
        !hubGet.calls.any { it.path == '/device/createVirtual' }
    }

    def "toolCreateDevice does not retry an explicit refusal that carries a possible created device id"() {
        given:
        hubGet.register('/device/sysDriverByIdJson/500') { params ->
            '{"success":false,"errorMessage":"Driver not found","deviceId":777}'
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == false
        result.error == 'Driver not found'
        !hubGet.calls.any { it.path == '/device/createVirtual' }
    }

    def "toolCreateDevice returns a structured error (not a thrown error) when the create body is not JSON"() {
        given: 'a 200 carrying an HTML/login body instead of JSON'
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '<html><body>Please log in</body></html>' }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then: 'the non-JSON body is caught and returned as the structured runtime-error shape'
        result.success == false
        result.outcomeUnknown == true
        result.error.contains('lost or unreadable')
        !hubGet.calls.any { it.path == '/device/createVirtual' }
    }

    def "toolCreateDevice surfaces a warning when the post-create read-back returns no device"() {
        given: 'create succeeds but the fullJson inspect returns nothing (info == null)'
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '{"success":true,"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params -> '' }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then: 'the radio-orphan-shell warning is not lost'
        result.success == true
        result.deviceId == '777'
        result.warnings != null
        result.warnings.any { it.contains('could not read it back to confirm type') }
    }

    @spock.lang.Unroll
    def "via dispatch: hub_create_device succeeds (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '{"success":true,"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params ->
            '{"device":{"id":777,"label":"My LAN Device","name":"Generic LAN Driver","deviceTypeName":"Generic LAN Driver","virtual":false,"capabilities":["Switch"]}}'
        }

        when:
        def response = mcpDriver.callTool('hub_create_device', [deviceTypeId: '500', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.deviceId == '777'
        inner.deviceTypeId == '500'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_create_device rejects missing confirm with isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_create_device', [deviceTypeId: '500'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('confirm=true is required') || mcpDriver.parseInner(response).error.contains('confirm')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_create_device is blocked when the Write master is off (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false

        when:
        def response = mcpDriver.callTool('hub_create_device', [deviceTypeId: '500', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Write tools are disabled')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_create_device sends no create when the driver catalog #scenario"() {
        given:
        hubGet.register('/device/drivers') { if (catalog == null) throw new RuntimeException('timed out'); catalog }

        when:
        def response = mcpDriver.callTool('hub_create_device', [deviceTypeId: typeId, confirm: true])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.startsWith(error)
        inner.error.endsWith('no device create request sent.')
        inner.note.contains("hub_list_drivers(include='all'")
        !hubGet.calls.any { it.path.startsWith('/device/createVirtual') || it.path.startsWith('/device/sysDriverByIdJson') }

        where:
        scenario               | catalog                                  | typeId      || error
        'lacks the id'         | '{"drivers":[{"id":500,"type":"sys"}]}'  | '999999999' || 'Could not resolve one supported native driver type for 999999999; no device create request sent.'
        'is unreadable'        | '<html>login</html>'                     | '500'       || 'Hub call failed reading the driver catalog ('
        'has no drivers list'  | '{"drivers":null}'                       | '500'       || 'The native driver catalog is unavailable or invalid; no device create request sent.'
        'read fails'           | null                                     | '500'       || 'Hub call failed reading the driver catalog ('
    }

    @spock.lang.Unroll
    def "toolCreateDevice fails when the hub answers success without a real device id (#reply)"() {
        given:
        hubGet.register('/device/sysDriverByIdJson/500') { params -> reply }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == false
        result.error.contains('created nothing')
        !hubGet.calls.any { it.path.startsWith('/device/fullJson') }

        where:
        reply << ['{"success":true,"deviceId":0}', '{"success":true}', '{"success":true,"deviceId":null}']
    }

    // ============================================================
    // hub_create_device -- MQTT read and import
    // ============================================================

    private static final String MQTT_SOURCES = '[{"sourceKey":"s1","alias":"Broker","brokerUri":"tcp://user:pw@10.0.0.9:1883","connected":true}]'

    private List stubMqtt(Object reply) {
        hubGet.register('/device/mqttImport/sourcesJson') { params -> MQTT_SOURCES }
        hubGet.register('/device/mqttImport/capabilitiesJson') { params -> '[{"name":"Switch","attributes":["switch"],"commands":["off","on"],"attributeDetails":[{"name":"switch","values":["on","off"],"defaultValueMappings":{"on":"ON","off":"OFF"}}],"optionalAttributes":[],"optionalAttributeDetails":[]}]' }
        ['ha', 'zigbee', 'tasmota'].each { t -> hubGet.register("/device/mqttImport/${t}/detectedDevicesJson") { params -> '{"sourceKey":"s1","devices":[{"sourceId":"a","rootTopic":"t"},{"sourceId":"b","rootTopic":"u"}]}' } }
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420, boolean isRetry = false ->
            posts << [path: path, body: new groovy.json.JsonSlurper().parseText(body)]
            if (reply instanceof Exception) throw reply
            reply
        }
        return posts
    }

    def "mqttRead lists the hub's connections and capabilities, without broker credentials"() {
        given:
        stubMqtt(null)

        when:
        def result = script.toolCreateDevice([mqttRead: [:]])

        then:
        result.success == true
        result.connections == [[sourceKey: 's1', alias: 'Broker', brokerUri: 'tcp://10.0.0.9:1883', connected: true, redacted: true]]
        result.capabilities*.name == ['Switch']
        result.capabilities[0].attributeDetails[0].defaultValueMappings == [on: 'ON', off: 'OFF']
    }

    def "mqttRead marks only a connection whose broker login was removed as redacted"() {
        given:
        stubMqtt(null)
        hubGet.register('/device/mqttImport/sourcesJson') { params -> '[{"sourceKey":"s2","alias":"Plain","brokerUri":"tcp://10.0.0.9:1883","connected":false}]' }

        when:
        def result = script.toolCreateDevice([mqttRead: [:]])

        then:
        result.connections == [[sourceKey: 's2', alias: 'Plain', brokerUri: 'tcp://10.0.0.9:1883', connected: false]]
    }

    @spock.lang.Unroll
    def "mqttRead {} fails, naming the list, when the hub's #list read is not a list: #reply"() {
        given:
        stubMqtt(null)
        hubGet.register("/device/mqttImport/${list}") { params -> reply }

        when:
        def result = script.toolCreateDevice([mqttRead: [:]])

        then:
        result.success == false
        result.error == "Could not read the hub's MQTT import data: ${error}"

        where:
        list                | reply                          || error
        'capabilitiesJson'  | '{}'                           || 'the hub returned no MQTT capability list'
        'capabilitiesJson'  | ''                             || 'the hub returned no MQTT capability list'
        'capabilitiesJson'  | '{"error":"Integration off"}'  || 'the hub replied: Integration off'
        'sourcesJson'       | '{"error":"Integration off"}'  || 'the hub replied: Integration off'
    }

    def "mqttRead says so when the hub has no MQTT connection"() {
        given:
        stubMqtt(null)
        hubGet.register('/device/mqttImport/sourcesJson') { params -> '[]' }

        when:
        def result = script.toolCreateDevice([mqttRead: [:]])

        then:
        result.success == true
        result.connections == []
        result.note.contains('no MQTT connection')
    }

    def "mqttRead returns one connection's detected devices, or topics for manual"() {
        given:
        stubMqtt(null)
        hubGet.register('/device/mqttImport/zigbee/detectedDevicesJson') { params -> '{"sourceKey":"s1","devices":[{"rootTopic":"z/plug"}]}' }
        hubGet.register('/device/mqttImport/manual/sourceTopicsJson') { params -> '{"topics":["a/b"]}' }

        expect:
        script.toolCreateDevice([mqttRead: [type: 'zigbee', sourceKey: 's1']]).devices == [[rootTopic: 'z/plug']]
        script.toolCreateDevice([mqttRead: [type: 'manual', sourceKey: 's1']]).topics == ['a/b']
        hubGet.calls.findAll { it.params?.sourceKey == 's1' }.size() == 2
    }

    def "mqttRead pages a long detected-device list by default, with cursor for the next page"() {
        given:
        stubMqtt(null)
        def rows = (1..60).collect { [rootTopic: "z/${it}".toString()] }
        hubGet.register('/device/mqttImport/zigbee/detectedDevicesJson') { params -> groovy.json.JsonOutput.toJson([devices: rows]) }

        when: 'the first call names no cursor'
        def first = script.toolCreateDevice([mqttRead: [type: 'zigbee', sourceKey: 's1']])
        def second = script.toolCreateDevice([mqttRead: [type: 'zigbee', sourceKey: 's1', cursor: first.nextCursor]])

        then:
        first.devices.size() == 50
        first.nextCursor == '50'
        first.total == 60
        second.devices*.rootTopic == rows[50..59]*.rootTopic
        !second.containsKey('nextCursor')
    }

    @spock.lang.Unroll
    def "MQTT arguments are checked before anything is created: #fragment"() {
        given:
        def posts = stubMqtt([success: true, deviceId: 9])

        when:
        script.toolCreateDevice(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(fragment)
        posts.isEmpty()

        where:
        args                                                                                  || fragment
        [mqttRead: [type: 'ha', sourceKey: 'nope']]                                            || "Unknown MQTT sourceKey 'nope'. This hub's connections: s1."
        [mqttRead: [typo: 1]]                                                                  || 'mqttRead has unknown keys: typo'
        [mqttRead: [cursor: '']]                                                               || 'cursor needs type and sourceKey'
        [mqttRead: [type: 'ha']]                                                               || 'both type and sourceKey'
        [mqttRead: [:], confirm: true]                                                         || 'takes no confirm'
        [mqttRead: [:], mqttImport: [:]]                                                       || 'not both'
        [mqttRead: [:], label: 'x']                                                            || 'label cannot be combined with mqttRead'
        [mqttRead: [type: 'ha', deviceId: '9']]                                                 || 'mqttRead.deviceId goes with type manual only'
        [mqttRead: [type: 'manual', sourceKey: 's1', deviceId: '9']]                           || 'mqttRead.deviceId goes with type manual only'
        [mqttImport: [type: 'manual', deviceId: '9', label: 'L']]                              || 'confirm=true is required to change'
        [mqttImport: [type: 'zigbee', deviceId: '9'], confirm: true]                           || 'mqttImport has unknown keys: deviceId'
        [mqttImport: [type: 'ha', rootTopc: 'x'], confirm: true]                               || 'mqttImport has unknown keys: rootTopc'
        [mqttImport: [type: 'bad'], confirm: true]                                             || 'mqttImport.type must be one of'
        [mqttImport: [type: 'ha', sourceKey: 's1'], confirm: true]                             || 'sourceIds is required'
        [mqttImport: [type: 'zigbee', sourceKey: 's1', label: 'L'], confirm: true]             || 'needs rootTopic, capabilities'
        [mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a']]]                          || 'confirm=true is required'
        [mqttImport: [type: 'ha', sourceKey: 'nope', sourceIds: ['a']], confirm: true]         || "Unknown MQTT sourceKey 'nope'"
        [mqttImport: [type: 'tasmota', sourceKey: 's1', rootTopic: 't', commandPrefix: 'cmnd', relayCount: 'two', label: 'L', capabilities: ['Switch']], confirm: true] || 'relayCount must be a whole number.'
        [mqttImport: [type: 'tasmota', sourceKey: 's1', rootTopic: 't', commandPrefix: 'cmnd', relayCount: 1.5, label: 'L', capabilities: ['Switch']], confirm: true]   || 'relayCount must be a whole number.'
        [mqttImport: [type: 'zigbee', sourceKey: 's1', rootTopic: 't', label: [a: 1], capabilities: ['Switch']], confirm: true]  || 'mqttImport label must be text.'
        [mqttImport: [type: 'zigbee', sourceKey: 's1', rootTopic: ['t'], label: 'L', capabilities: ['Switch']], confirm: true]  || 'mqttImport rootTopic must be text.'
        [mqttImport: [type: 'tasmota', sourceKey: 's1', rootTopic: 't', commandPrefix: 5, relayCount: 1, label: 'L', capabilities: ['Switch']], confirm: true] || 'mqttImport commandPrefix must be text.'
        [mqttImport: [type: 'ha', sourceKey: 7, sourceIds: ['a']], confirm: true]               || 'mqttImport sourceKey must be text.'
        [mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a'], labelsBySourceId: [a: 5]], confirm: true] || 'labelsBySourceId must be an object of sourceId to label text.'
        [mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a'], labelsBySourceId: 'a'], confirm: true]    || 'labelsBySourceId must be an object of sourceId to label text.'
        [mqttImport: 'x', confirm: true]                                                       || 'mqttImport must be an object'
        [mqttImport: [rootTopic: 't'], confirm: true]                                          || 'Set type first: ha, zigbee, tasmota, manual.'
        [mqttImport: [type: 'zigbee', rootTopic: 't', label: 'L', capabilities: ['Switch']], confirm: true] || 'mqttImport.sourceKey is required'
        [mqttImport: [type: 'manual', sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch'], stateMappings: 'x'], confirm: true] || 'mqttImport stateMappings must be objects.'
        [mqttRead: 'x']                                                                        || 'mqttRead must be an object'
    }

    def "mqttImport ha posts the hub's payload and reports the created ids"() {
        given:
        def posts = stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41]], error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a'], labelsBySourceId: [a: 'Lamp']], confirm: true])

        then:
        result.success == true
        result.deviceIds == ['41']
        result.devices == [[sourceId: 'a', deviceId: '41']]
        posts == [[path: '/device/mqttImport/ha/importDevices', body: [sourceKey: 's1', sourceIds: ['a'], labelsBySourceId: [a: 'Lamp']]]]
    }

    def "mqttImport ha refuses a label for a sourceId it was not asked to import"() {
        given:
        def posts = stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41]], error: null])

        when:
        script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a'], labelsBySourceId: [A: 'Lamp']], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not in sourceIds: A')
        posts.isEmpty()
    }

    def "mqttImport ha names the sourceIds the hub did not import"() {
        given:
        stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41], [sourceId: 'b', deviceId: 0]], error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == false
        result.partial == true
        result.failedSourceIds == ['b']
        result.devices == [[sourceId: 'a', deviceId: '41']]
    }

    @spock.lang.Unroll
    def "mqttImport #type posts to the hub's saveDevice with its own fields"() {
        given:
        def posts = stubMqtt([success: true, deviceId: 42, error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: type, sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']] + extra, confirm: true])

        then:
        result.success == true
        result.deviceId == '42'
        posts[0].path == "/device/mqttImport/${type}/saveDevice"
        posts[0].body == [sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']] + sent

        where:
        type      | extra                                  || sent
        'zigbee'  | [:]                                    || [:]
        'tasmota' | [commandPrefix: 'cmnd', relayCount: '2'] || [commandPrefix: 'cmnd', relayCount: 2]
        'tasmota' | [commandPrefix: 'cmnd', relayCount: 2] || [commandPrefix: 'cmnd', relayCount: 2]
        'manual'  | [stateMappings: ['t/s': 'switch']]       || [stateMappings: ['t/s': 'switch'], stateValueMappings: [:], commandMappings: [:], commandPayloads: [:]]
    }

    @spock.lang.Unroll
    def "mqttImport reports #reply as a failure, never a success"() {
        given:
        stubMqtt(reply)

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'zigbee', sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']], confirm: true])

        then:
        result.success == false
        result.error.contains(error)
        result.outcomeUnknown == unknown

        where:
        reply                                                    || error                | unknown
        [success: false, deviceId: null, error: 'Topic in use']  || 'Topic in use'       | null
        [success: true, deviceId: 0]                             || 'created no device'  | null
        null                                                     || 'not readable'       | true
        new RuntimeException('timed out')                        || 'timed out'          | true
    }

    private static final Map MANUAL = [deviceId: 77, sourceKey: 's1', rootTopic: 't', label: 'Old', capabilities: ['Switch'],
        stateMappings: ['t/s': 'switch'], stateValueMappings: ['t/s': [ON: 'on']], commandMappings: [on: 't/c'], commandPayloads: [on: 'ON']]

    private List stubManual(Object reply, List authorized = ['77']) {
        def posts = stubMqtt(reply)
        settingsMap.selectedDevices = authorized.collect { new TestDevice(id: it as int) }
        hubGet.register('/device/mqttImport/manual/manualDeviceJson') { params -> params.deviceId == '77' ? groovy.json.JsonOutput.toJson(MANUAL) : '{"error":"Manual MQTT device not found"}' }
        return posts
    }

    def "mqttRead returns a manual import's current definition"() {
        given:
        stubManual(null)

        when:
        def result = script.toolCreateDevice([mqttRead: [type: 'manual', deviceId: '77']])

        then:
        result.success == true
        result.device == MANUAL
    }

    def "mqttImport with deviceId changes the named fields, keeps the rest and creates nothing"() {
        given:
        def posts = stubManual([success: true, deviceId: 77, error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: '77', stateMappings: ['t/new': 'switch']], confirm: true])

        then:
        result.success == true
        result.message == 'Changed device 77.'
        posts == [[path: '/device/mqttImport/manual/saveDevice', body: MANUAL + [stateMappings: ['t/new': 'switch']]]]
        !appStub.settingsStore.containsKey('selectedDevices')
    }

    def "a manual MQTT edit keeps a field sent as null and clears one sent as an empty object"() {
        given:
        def posts = stubManual([success: true, deviceId: 77, error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: '77', stateMappings: null, commandPayloads: [:]], confirm: true])

        then:
        result.success == true
        posts == [[path: '/device/mqttImport/manual/saveDevice', body: MANUAL + [commandPayloads: [:]]]]
    }

    def "a manual MQTT edit carrying a masked value is refused before the hub is read or written"() {
        given:
        def posts = stubManual([success: true, deviceId: 77, error: null])

        when:
        script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: '77', commandPayloads: [on: '***redacted (access token)***']], confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('mqttImport contains a redaction marker')
        posts.isEmpty()
        !hubGet.calls.any { it.path == '/device/mqttImport/manual/manualDeviceJson' }
    }

    @spock.lang.Unroll
    def "a manual MQTT edit answered with #reply is a failure"() {
        given:
        stubManual(reply)

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: '77', label: 'New'], confirm: true])

        then:
        result.success == false
        result.error.contains(error)
        result.outcomeUnknown == unknown
        !unknown || (result.error.contains('was changed is unknown') && result.note.contains("mqttRead={type:'manual', deviceId}"))
        !appStub.settingsStore.containsKey('selectedDevices')

        where:
        reply                                      || error          | unknown
        new RuntimeException('timed out')          || 'timed out'    | true
        [success: false, error: 'Topic in use']    || 'Topic in use' | null
        [success: true, deviceId: 0]               || 'did not change the device' | null
    }

    @spock.lang.Unroll
    def "via dispatch: mqttImport creates the device and adds it to the selection (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.selectedDevices = [new TestDevice(id: 5)]
        def posts = stubMqtt([success: true, deviceId: 42, error: null])

        when:
        def response = mcpDriver.callTool('hub_create_device', [mqttImport: [type: 'zigbee', sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']], confirm: true])

        then:
        !response.result.isError
        mcpDriver.parseInner(response).deviceId == '42'
        posts*.path == ['/device/mqttImport/zigbee/saveDevice']
        appStub.settingsStore['selectedDevices'] == [type: 'capability.*', value: ['5', '42']]

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "a manual MQTT edit of #scenario is refused and posts nothing"() {
        given:
        def posts = stubManual([success: true, deviceId: 78], ['77', '78'])

        when:
        script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: id, label: 'New'], confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(error)
        posts.isEmpty()

        where:
        scenario                         | id   || error
        'a device that is not an import' | '78' || 'is not a manually imported MQTT device'
        'a device outside the selection' | '79' || 'Device not found: 79'
    }

    def "mqttRead of a manual device outside the selection is refused before the hub is read"() {
        given:
        stubManual(null)

        when:
        script.toolCreateDevice([mqttRead: [type: 'manual', deviceId: '79']])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'Device not found: 79'
        !hubGet.calls.any { it.path == '/device/mqttImport/manual/manualDeviceJson' }
    }

    @spock.lang.Unroll
    def "a manual MQTT device the hub cannot be read for is a run-time failure, not a bad id: #reply"() {
        given:
        def posts = stubManual([success: true, deviceId: 78], ['77', '78'])
        hubGet.register('/device/mqttImport/manual/manualDeviceJson') { params -> reply }

        when:
        def read = script.toolCreateDevice([mqttRead: [type: 'manual', deviceId: '78']])
        def edit = script.toolCreateDevice([mqttImport: [type: 'manual', deviceId: '78', label: 'New'], confirm: true])

        then:
        read.success == false
        read.error == "Could not read MQTT device 78 (${reason})."
        edit.success == false
        edit.error == "Could not read MQTT device 78 (${reason}); nothing was changed."
        posts.isEmpty()

        where:
        reply                     || reason
        ''                        || 'empty reply'
        '[]'                      || 'unexpected reply'
        '{"error":"DB locked"}'   || 'the hub replied: DB locked'
    }

    def "a manual MQTT device read that names no device is a bad id"() {
        given:
        def posts = stubManual([success: true, deviceId: 78], ['77', '78'])
        hubGet.register('/device/mqttImport/manual/manualDeviceJson') { params -> '{}' }

        when:
        script.toolCreateDevice([mqttRead: [type: 'manual', deviceId: '78']])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('mqttRead.deviceId 78 is not a manually imported MQTT device')
        posts.isEmpty()
    }

    def "mqttImport ha does not count or select a row the hub had already imported"() {
        given:
        def posts = stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41], [sourceId: 'b', deviceId: 43]], error: null])
        hubGet.register('/device/mqttImport/ha/detectedDevicesJson') { params ->
            '{"sourceKey":"s1","devices":[{"sourceId":"a","imported":true,"deviceId":41},{"sourceId":"b","imported":false,"deviceId":null}]}'
        }
        settingsMap.selectedDevices = [new TestDevice(id: 5)]

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == true
        result.message == 'Imported 1 device(s); 1 was already imported.'
        result.devices == [[sourceId: 'b', deviceId: '43']]
        result.deviceIds == ['43']
        result.alreadyImported == [[sourceId: 'a', deviceId: '41']]
        appStub.settingsStore['selectedDevices'] == [type: 'capability.*', value: ['5', '43']]
        posts.size() == 1
    }

    def "mqttImport ha sends nothing when every requested row was already imported"() {
        given:
        def posts = stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41]], error: null])
        hubGet.register('/device/mqttImport/ha/detectedDevicesJson') { params -> '{"sourceKey":"s1","devices":[{"sourceId":"a","imported":true,"deviceId":41}]}' }

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a']], confirm: true])

        then:
        result.success == true
        result.message == 'Nothing imported: every row was already imported.'
        result.alreadyImported == [[sourceId: 'a', deviceId: '41']]
        posts.isEmpty()
        !appStub.settingsStore.containsKey('selectedDevices')
    }

    @spock.lang.Unroll
    def "mqttImport #type sends nothing for a rootTopic the hub already imported"() {
        given:
        def posts = stubMqtt([success: true, deviceId: 42, error: null])
        hubGet.register("/device/mqttImport/${type}/detectedDevicesJson") { params -> '{"sourceKey":"s1","devices":[{"rootTopic":"t","imported":true,"deviceId":41}]}' }

        when:
        def result = script.toolCreateDevice([mqttImport: [type: type, sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']] + extra, confirm: true])

        then:
        result.success == true
        result.alreadyImported == true
        result.deviceId == '41'
        result.message == 'Nothing imported: t was already imported as device 41.'
        posts.isEmpty()
        !appStub.settingsStore.containsKey('selectedDevices')

        where:
        type      | extra
        'zigbee'  | [:]
        'tasmota' | [commandPrefix: 'cmnd', relayCount: 0]
    }

    def "mqttImport creates nothing when the detected-device read fails"() {
        given:
        def posts = stubMqtt([success: true, deviceId: 42])
        hubGet.register('/device/mqttImport/zigbee/detectedDevicesJson') { params -> '{"error":"Integration off"}' }

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'zigbee', sourceKey: 's1', rootTopic: 't', label: 'L', capabilities: ['Switch']], confirm: true])

        then:
        result.success == false
        result.error.contains('the hub replied: Integration off')
        result.error.contains('nothing was created or changed')
        posts.isEmpty()
    }

    def "mqttImport ha adds every imported device to the selection in one write"() {
        given: 'settings do not show an updateSetting made in the same call'
        stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41], [sourceId: 'b', deviceId: 43]], error: null])
        settingsMap.selectedDevices = [new TestDevice(id: 5)]

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == true
        appStub.settingsStore['selectedDevices'] == [type: 'capability.*', value: ['5', '41', '43']]
    }

    def "mqttImport ha that creates nothing is a plain failure with the hub's reason"() {
        given:
        stubMqtt([success: false, devices: [], error: 'Integration off'])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == false
        result.error == 'Integration off'
        result.partial == null
        result.devices == null
        result.failedSourceIds == ['a', 'b']
    }

    def "mqttImport ha names every created device the selection write missed"() {
        given:
        stubMqtt([success: true, devices: [[sourceId: 'a', deviceId: 41], [sourceId: 'b', deviceId: 43]], error: null])
        settingsMap.selectedDevices = [new TestDevice(id: 5)]
        appStub.updateSettingFailure = new IllegalStateException('settings locked')

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == true
        result.deviceIds == ['41', '43']
        result.warnings.any { it.contains('41') && it.contains('43') && it.contains('settings locked') }
    }

    @spock.lang.Unroll
    def "mqttImport #type refuses a row the hub has not detected before anything is sent (#wanted)"() {
        given: 'the hub makes a dead device for an unknown rootTopic, and half-imports an ha list with an unknown sourceId'
        def posts = stubMqtt([success: true, deviceId: 42, devices: [], error: null])

        when:
        script.toolCreateDevice([mqttImport: [type: type, sourceKey: 's1'] + args, confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("is not a detected device on this connection: ${wanted}.")
        e.message.contains('Nothing was imported.')
        posts.isEmpty()

        where:
        type      | args                                                                                                || wanted
        'zigbee'  | [rootTopic: 'typo', label: 'L', capabilities: ['Switch']]                                          || 'typo'
        'zigbee'  | [rootTopic: ' t ', label: 'L', capabilities: ['Switch']]                                           || ' t '
        'tasmota' | [rootTopic: 'typo', label: 'L', capabilities: ['Switch'], commandPrefix: 'cmnd', relayCount: 1]    || 'typo'
        'ha'      | [sourceIds: ['a', 'bogus']]                                                                         || 'bogus'
    }

    def "mqttImport ha that fails does not list an already imported row as failed"() {
        given:
        stubMqtt([success: false, devices: null, error: 'b is no longer available'])
        hubGet.register('/device/mqttImport/ha/detectedDevicesJson') { params ->
            '{"sourceKey":"s1","devices":[{"sourceId":"a","imported":true,"deviceId":41},{"sourceId":"b","imported":false}]}'
        }

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a', 'b']], confirm: true])

        then:
        result.success == false
        result.alreadyImported == [[sourceId: 'a', deviceId: '41']]
        result.failedSourceIds == ['b']
    }

    def "mqttImport ha says so when the hub reports failure but created every device"() {
        given:
        stubMqtt([success: false, devices: [[sourceId: 'a', deviceId: 41]], error: null])

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a']], confirm: true])

        then:
        result.success == false
        result.partial == true
        result.failedSourceIds == null
        result.note.contains('do not re-send')
    }

    @spock.lang.Unroll
    def "mqttRead reports a failed or shapeless hub read as a failure: #reply"() {
        given:
        stubMqtt(null)
        hubGet.register('/device/mqttImport/zigbee/detectedDevicesJson') { params -> if (reply == null) throw new RuntimeException('timed out'); reply }

        when:
        def result = script.toolCreateDevice([mqttRead: [type: 'zigbee', sourceKey: 's1']])

        then:
        result.success == false
        result.error.contains('Could not read')
        result.error.contains(reply == '{"error":"x"}' ? 'the hub replied: x' : '')

        where:
        reply << [null, '', '{"error":"x"}']
    }

    def "mqttImport creates nothing when the connection list cannot be read"() {
        given:
        def posts = stubMqtt([success: true, deviceId: 42])
        hubGet.register('/device/mqttImport/sourcesJson') { params -> throw new RuntimeException('connection refused') }

        when:
        def result = script.toolCreateDevice([mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a']], confirm: true])

        then:
        result.success == false
        result.error.contains('nothing was created or changed')
        posts.isEmpty()
    }

    @spock.lang.Unroll
    def "via dispatch: mqttRead needs only the Read master, mqttImport the Write master (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false
        def posts = stubMqtt([success: true, deviceId: 42])

        when:
        def read = mcpDriver.callTool('hub_create_device', [mqttRead: [:]])
        def write = mcpDriver.callTool('hub_create_device', [mqttImport: [type: 'ha', sourceKey: 's1', sourceIds: ['a']], confirm: true])
        def mixed = mcpDriver.callTool('hub_create_device', [mqttRead: [:], confirm: true])

        then:
        !read.result.isError
        mcpDriver.parseInner(read).connections*.sourceKey == ['s1']
        [write, mixed].every { it.result.isError && mcpDriver.parseInner(it).error.contains('Write tools are disabled') }
        posts.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: an unknown MQTT sourceKey is an isError result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        stubMqtt(null)

        when:
        def response = mcpDriver.callTool('hub_create_device', [mqttRead: [type: 'ha', sourceKey: 'nope']])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("Unknown MQTT sourceKey 'nope'")

        where:
        useGateways << [true, false]
    }

    // ============================================================
    // hub_create_device -- Hub Mesh link
    // ============================================================

    // Outcome 1 (linked): the source appears in localLinkedDevices with sourceHubId AND its
    // availableLinkedDevices row flips linkedLocally -> success with the resolved local id.
    def "toolCreateDevice links a Hub Mesh device and resolves the new local id (outcome: linked)"() {
        given: 'before: source offered unlinked; after createLinked it is linked locally'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: done ? [[id: 900, name: 'Kitchen Bridge', sourceHubId: 'HUB-A']] : [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: done]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
        result.success == true
        result.deviceId == '900'
        result.name == 'Kitchen Bridge'
        result.sourceHubId == 'HUB-A'
        result.sourceDeviceId == '42'
        result.linkedDevice == true
        result.warnings == null

        and: 'the linked device joins the selected devices'
        appStub.settingsStore.selectedDevices == [type: 'capability.*', value: ['900']]
    }

    def "a linked device the read-back cannot tie to the requested hub is not added to the selection"() {
        given: 'the only new local link names a different source hub'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: done ? [[id: 901, name: 'Other Bridge', sourceHubId: 'HUB-B']] : [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: done]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == '901'
        result.warnings.any { it.contains('could not tie it to hub HUB-A') }
        appStub.settingsStore.selectedDevices == null
    }

    def "a created device already selected is not written again, and an empty selection gets just the new id"() {
        when:
        settingsMap.selectedDevices = selected
        def warning = script._selectCreatedDevice('777')

        then:
        warning == null
        appStub.settingsStore.selectedDevices == written

        where:
        selected                                           || written
        [new TestDevice(id: 777)]                          || null
        null                                               || [type: 'capability.*', value: ['777']]
    }

    def "a selection write that fails still reports the created device, with a warning"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 1)]
        appStub.updateSettingFailure = new IllegalStateException('settings locked')
        hubGet.register('/device/sysDriverByIdJson/500') { params -> '{"success":true,"deviceId":777}' }
        hubGet.register('/device/fullJson/777') { params ->
            groovy.json.JsonOutput.toJson([device: [id: 777, name: 'Generic LAN Driver', deviceTypeName: 'Generic LAN Driver', virtual: false, capabilities: ['Switch']]])
        }

        when:
        def result = script.toolCreateDevice([deviceTypeId: '500', confirm: true])

        then:
        result.success == true
        result.deviceId == '777'
        result.warnings.any { it.contains('could not be added') && it.contains('settings locked') }
    }

    // Outcome 2 (silent no-op): the GET returns 200 but the source stays in availableLinkedDevices
    // with linkedLocally:false and localLinkedDevices never changes -> FAILURE, not a warning.
    def "toolCreateDevice mesh link FAILS on a silent no-op (source stays unlinked)"() {
        given: 'the createLinked GET is accepted but no link ever appears'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: false]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == false
        !result.containsKey('outcomeUnknown')
        result.error.contains('did not take')
        result.error.contains('availableLinkedDevices still shows linkedLocally=false')
        !result.note.contains('MAY have applied')
        and: 'the note leads with the transient re-establish/retry guidance, with the peer-token store as the persistent-cause fallback'
        result.note.toLowerCase().contains('retry')
        result.note.toLowerCase().contains('re-establish')
        result.note.contains('mesh token')
        result.note.contains('hub_update_hub_mesh(peerHubId, peerToken)')
    }

    // Outcome 3 (unresolvable): the link GET is accepted but the mesh list cannot be read back at all
    // -- we can prove neither linked nor not-linked -> warn, don't fail.
    def "toolCreateDevice mesh link warns (not fails) when the mesh list is unreadable"() {
        given: 'the link is accepted but hubMeshJson cannot be read back'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params -> throw new RuntimeException('mesh JSON unreachable') }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == null
        result.warnings != null
        result.warnings.any { it.contains('could not confirm') }
    }

    // A throw with an UNREADABLE read-back is an UNKNOWN outcome, not a definite failure: the note must
    // say the link MAY have applied and steer to verification, not that it did not happen.
    def "toolCreateDevice mesh link reports an unknown (may-have-applied) outcome when createLinked throws and the mesh list is unreadable"() {
        given:
        hubGet.register('/device/createLinked/HUB-A/42') { params -> throw new RuntimeException('Hub API 500') }
        hubGet.register('/hub2/hubMeshJson') { params -> throw new RuntimeException('mesh JSON unreachable') }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == false
        result.error.contains('linking the shared device')
        result.error.contains('Hub API 500')
        result.note.contains('MAY have applied')
        result.outcomeUnknown == true
        result.note.contains('hub_get_hub_mesh')
    }

    // A thrown call may still land after the read-back, so the note keeps the warning.
    def "toolCreateDevice mesh link fails but says it may still land when createLinked throws and the read-back shows it unlinked"() {
        given:
        hubGet.register('/device/createLinked/HUB-A/42') { params -> throw new RuntimeException('Hub API 500') }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: false]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == false
        result.error.contains('Hub API 500; ')
        result.error.contains('still shows linkedLocally=false')
        result.note.contains('MAY have applied')
        result.outcomeUnknown == true
    }

    def "toolCreateDevice rejects mixing deviceTypeId with the meshSource pair"() {
        when:
        script.toolCreateDevice([deviceTypeId: '500', meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not both')
    }

    // Item: the mesh-link form rejects create-only fields (a linked proxy mirrors the peer's source, so
    // it cannot carry a local label).
    def "toolCreateDevice mesh link rejects a create-only field (label)"() {
        when:
        script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', label: 'Nope', confirm: true])

        then: 'rejected before any hub call'
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('label')
        !hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
    }

    def "toolCreateDevice mesh link requires BOTH hub id and device id"() {
        when:
        script.toolCreateDevice([meshSourceHubId: 'HUB-A', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BOTH meshSourceHubId and meshSourceDeviceId')
    }

    // An available list that is READABLE but does NOT offer the pair (typo/stale/peer stopped sharing)
    // must throw BEFORE the createLinked GET -- validation-before-side-effect -- rather than let
    // srcRow==null read as a false success.
    def "toolCreateDevice mesh link throws (no GET) when the pair is not offered in a readable available list"() {
        given: 'the available list is readable but offers a DIFFERENT device, not HUB-A/42'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 99, deviceDisplayName: 'Other', linkedLocally: false]]
            ])
        }

        when:
        script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then: 'rejected as a validation error and the createLinked GET was never called'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('availableLinkedDevices')
        !hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
    }

    // Item: linking an already-linked source short-circuits -- no fresh GET, alreadyLinked:true with the
    // existing local id resolved from localLinkedDevices.
    def "toolCreateDevice mesh link short-circuits with alreadyLinked when the source is already linked (no GET)"() {
        given: 'the available row is already flagged linkedLocally:true and a local mirror exists'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [[id: 900, name: 'Kitchen Bridge', sourceHubId: 'HUB-A']],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: true]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.alreadyLinked == true
        result.deviceId == '900'
        result.linkedDevice == true
        !hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
    }

    def "toolCreateDevice mesh link does NOT mark an unoffered device alreadyLinked from an unrelated same-hub proxy"() {
        given: 'HUB-A has a DIFFERENT device linked (local proxy 900); the requested deviceId 42 is not offered'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [[id: 900, name: 'Other Bridge', sourceHubId: 'HUB-A']],
                availableLinkedDevices: []
            ])
        }

        when: 'local device rows carry no source-device-id, so a same-hub proxy must NOT prove 42 is linked'
        script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then: 'rejected as not-offered, not a false alreadyLinked; no GET'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('availableLinkedDevices')
        !hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
    }

    def "toolCreateDevice mesh link links a SECOND device from a peer that already has one linked"() {
        given: 'HUB-A already has device 900 linked; deviceId 42 is offered and not yet linked'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: done
                    ? [[id: 900, name: 'Other Bridge', sourceHubId: 'HUB-A'], [id: 901, name: 'New Bridge', sourceHubId: 'HUB-A']]
                    : [[id: 900, name: 'Other Bridge', sourceHubId: 'HUB-A']],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'New Bridge', linkedLocally: done]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then: 'the link GET IS sent (not short-circuited by the pre-existing same-hub proxy) and it links'
        hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
        result.success == true
        result.alreadyLinked != true
    }

    def "toolCreateDevice mesh link alreadyLinked warns when the existing local id cannot be resolved"() {
        given: 'linkedLocally:true but no localLinkedDevices row for this source'
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: true]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.alreadyLinked == true
        result.deviceId == null
        result.warnings != null
        !hubGet.calls.any { it.key == '/device/createLinked/HUB-A/42' }
    }

    // Item: the source row DISAPPEARS from availableLinkedDevices between pre-check (offered, unlinked)
    // and read-back (gone) -> proves linked, and the new id resolves from the localLinkedDevices diff.
    def "toolCreateDevice mesh link proves linked when the offered source row disappears after the GET"() {
        given: 'source offered pre-call, then absent from availableLinkedDevices after createLinked'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: done ? [[id: 901, name: 'Patio Bridge', sourceHubId: 'HUB-A']] : [],
                availableLinkedDevices: done ? [] : [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Patio Bridge', linkedLocally: false]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == '901'
        result.warnings == null
    }

    // Item: new-id resolution prefers the added row whose sourceHubId matches, over an unrelated add.
    def "toolCreateDevice mesh link picks the added local row matching sourceHubId when several appear"() {
        given: 'two rows are added, only one from this peer'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: done
                    ? [[id: 700, name: 'From Other', sourceHubId: 'HUB-Z'], [id: 900, name: 'Kitchen Bridge', sourceHubId: 'HUB-A']]
                    : [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: done]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == '900'
    }

    // Item: proven linked, but the new local id never resolves (no matching added row) -> success + warn.
    def "toolCreateDevice mesh link warns when linked but the new local id cannot be resolved"() {
        given: 'the availableLinkedDevices row flips linked, but no matching localLinkedDevices row appears'
        def done = false
        hubGet.register('/device/createLinked/HUB-A/42') { params -> done = true; '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Kitchen Bridge', linkedLocally: done]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == null
        result.warnings != null
        result.warnings.any { it.contains('could not resolve its new local id') }
    }

    // Item: new-id resolution POLLS -- the row is absent on the first read-back and appears on a later one.
    def "toolCreateDevice mesh link polls until the new local id resolves"() {
        given: 'localLinkedDevices is empty on the first mesh read and populated on the next'
        int meshReads = 0
        hubGet.register('/device/createLinked/HUB-A/42') { params -> '' }
        hubGet.register('/hub2/hubMeshJson') { params ->
            meshReads++
            // read 1 = before-snapshot (offered, unlinked, no local row);
            // read 2 = first read-back (still no local row); read 3+ = local row present + linked.
            boolean settled = meshReads >= 3
            groovy.json.JsonOutput.toJson([
                localLinkedDevices: settled ? [[id: 902, name: 'Hall Bridge', sourceHubId: 'HUB-A']] : [],
                availableLinkedDevices: [[hubId: 'HUB-A', deviceId: 42, deviceDisplayName: 'Hall Bridge', linkedLocally: settled]]
            ])
        }

        when:
        def result = script.toolCreateDevice([meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == '902'
        result.warnings == null
    }

    @spock.lang.Unroll
    def "via dispatch: hub_create_device mesh link passes through (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def linked = []
        hubGet.register('/device/createLinked/HUB-A/42') { params -> linked = [[id: 900, name: 'Kitchen Bridge']]; '' }
        hubGet.register('/hub2/hubMeshJson') { params -> groovy.json.JsonOutput.toJson([localLinkedDevices: linked]) }

        when:
        def response = mcpDriver.callTool('hub_create_device', [meshSourceHubId: 'HUB-A', meshSourceDeviceId: '42', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.deviceId == '900'
        inner.linkedDevice == true

        where:
        useGateways << [true, false]
    }

    // ============================================================
    // hub_get_compatible_devices
    // ============================================================

    private static final String COMPAT_JSON = '''[
        {"brand":"Aeotec","name":"Smart Switch 7","deviceType":"Outlet","productNumber":"ZWA025","protocol":"Z-Wave","driverName":"Generic Z-Wave Outlet","deviceTypeId":"101","id":"1","joinInstructions":"<p>Press the button <b>twice</b></p>","excludeInstructions":"<p>Hold 20s</p>","factoryResetInstructions":"<p>Hold 30s</p>","notes":"none"},
        {"brand":"Sonoff","name":"Zigbee Plug","deviceType":"Outlet","productNumber":"S31","protocol":"Zigbee","driverName":"Generic Zigbee Outlet","deviceTypeId":"102","id":"2","joinInstructions":"<p>Hold 5s</p>"},
        {"brand":"Aeotec","name":"Multisensor 6","deviceType":"Motion Sensor","productNumber":"ZW100","protocol":"Z-Wave","driverName":"Aeotec Multisensor","deviceTypeId":"103","id":"3"}
    ]'''

    def "toolGetCompatibleDevices filters by brand and projects a summary"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when:
        def result = script.toolGetCompatibleDevices([brand: 'aeotec'])

        then:
        result.success == true
        result.total == 2
        result.devices.every { it.brand == 'Aeotec' }
        and: 'summary mode flags hasInstructions but omits the instruction text'
        result.devices[0].containsKey('hasInstructions')
        !result.devices[0].containsKey('joinInstructions')
    }

    def "toolGetCompatibleDevices returns the hub-support, integration and alliance fields"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params ->
            '[{"brand":"Acme","name":"Bridge","id":"9","supportedHubs":["C-7"],"integrationAppName":"Acme Link","appTypeId":12,"zwaveAllianceId":"3456"}]'
        }

        when:
        def device = script.toolGetCompatibleDevices([:]).devices[0]

        then:
        device.supportedHubs == ['C-7']
        device.integrationAppName == 'Acme Link'
        device.appTypeId == 12
        device.zwaveAllianceId == '3456'
    }

    @spock.lang.Unroll
    def "via dispatch: an empty catalog is an error about cloud access, not a filter miss (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/compatibleDevices') { params -> '[]' }

        when:
        def response = mcpDriver.callTool('hub_get_compatible_devices', [brand: 'aeotec'])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('needs cloud access')
        !inner.toString().contains('Loosen')

        where:
        useGateways << [true, false]
    }

    def "toolGetCompatibleDevices includeInstructions strips HTML from the instruction fields"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when:
        def result = script.toolGetCompatibleDevices([query: 'smart switch 7', includeInstructions: true])

        then:
        result.success == true
        result.total == 1
        def d = result.devices[0]
        d.joinInstructions == 'Press the button twice'
        d.excludeInstructions == 'Hold 20s'
        d.factoryResetInstructions == 'Hold 30s'
        !d.containsKey('hasInstructions')
    }

    def "toolGetCompatibleDevices paginates summary mode at page size 40"() {
        given: 'a catalog larger than one summary page'
        def big = (1..45).collect { i ->
            "{\"brand\":\"Acme\",\"name\":\"Model ${i}\",\"deviceType\":\"Switch\",\"protocol\":\"LAN\",\"id\":\"${i}\"}"
        }.join(',')
        hubGet.register('/hub/compatibleDevices') { params -> "[${big}]" }

        when: 'first page'
        def page1 = script.toolGetCompatibleDevices([brand: 'acme'])

        then:
        page1.total == 45
        page1.count == 40
        page1.nextCursor != null

        when: 'second page via nextCursor'
        def page2 = script.toolGetCompatibleDevices([brand: 'acme', cursor: page1.nextCursor])

        then:
        page2.count == 5
        page2.nextCursor == null
    }

    def "toolGetCompatibleDevices returns an empty result with guidance when nothing matches"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when:
        def result = script.toolGetCompatibleDevices([brand: 'nonexistent'])

        then:
        result.success == true
        result.total == 0
        result.devices == []
        result.note.contains('No compatible-device records matched')
    }

    def "toolGetCompatibleDevices filters by deviceType"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when:
        def result = script.toolGetCompatibleDevices([deviceType: 'motion'])

        then:
        result.success == true
        result.total == 1
        result.devices[0].name == 'Multisensor 6'
    }

    def "toolGetCompatibleDevices query matches a non-name field (driverName)"() {
        given:
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when: 'query matches driverName, not the device name'
        def result = script.toolGetCompatibleDevices([query: 'aeotec multisensor'])

        then:
        result.success == true
        result.total == 1
        result.devices[0].name == 'Multisensor 6'
    }

    def "toolGetCompatibleDevices query does not match the literal null when fields are absent"() {
        given: 'a record with several null fields -- null must not interpolate as the string "null"'
        hubGet.register('/hub/compatibleDevices') { params -> '[{"brand":"Acme","name":"Widget"}]' }

        when:
        def result = script.toolGetCompatibleDevices([query: 'null'])

        then: 'no false match from a stringified null'
        result.success == true
        result.total == 0
    }

    def "toolGetCompatibleDevices returns success:false when the hub is unavailable"() {
        given: 'the catalog fetch throws'
        hubGet.register('/hub/compatibleDevices') { params -> throw new RuntimeException('connection refused') }

        when:
        def result = script.toolGetCompatibleDevices([brand: 'aeotec'])

        then:
        result.success == false
        result.error.contains('Could not read /hub/compatibleDevices')
    }

    def "toolGetCompatibleDevices returns success:false and devices:[] on a non-List shape"() {
        given: 'the endpoint returns an object, not the expected array'
        hubGet.register('/hub/compatibleDevices') { params -> '{"unexpected":"shape"}' }

        when:
        def result = script.toolGetCompatibleDevices([brand: 'aeotec'])

        then:
        result.success == false
        result.devices == []
    }

    @spock.lang.Unroll
    def "via dispatch: hub_get_compatible_devices filters by protocol (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/compatibleDevices') { params -> COMPAT_JSON }

        when:
        def response = mcpDriver.callTool('hub_get_compatible_devices', [protocol: 'zigbee'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.total == 1
        inner.devices[0].brand == 'Sonoff'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "via dispatch: hub_get_compatible_devices is blocked when the Read master is off (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_get_compatible_devices', [brand: 'aeotec'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }
}
