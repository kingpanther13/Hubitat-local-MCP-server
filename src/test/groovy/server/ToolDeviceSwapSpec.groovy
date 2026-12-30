package server

import groovy.json.JsonOutput
import spock.lang.Shared
import support.ToolSpecBase

/**
 * Spec for hub_call_device_swap, over the hub's own /hub2/swapDevice endpoints, and
 * hub_call_device_replace. Reviews come through the hubGet registry; the apply POST is recorded at
 * httpPost, so the review header is checked as it leaves the app. Response bodies match fw 2.5.3.149.
 */
class ToolDeviceSwapSpec extends ToolSpecBase {

    private static final String TOKEN = '4cf7c925992399b63c77fbfb0db1eb2abfacefa4da101a90fb00730aaa1ead5d'
    private static final String PATH = '/hub2/swapDevice/101/202'
    private static final List APPS = [[id: 2, name: 'All Devices'], [id: 7, name: 'MCP']]

    @Shared private List posts = []
    @Shared private Closure postHook = null

    def setupSpec() {
        appExecutor.httpPost(_, _) >> { args ->
            posts << args[0]
            args[1].call([status: 200, headers: [:], data: postHook.call()])
        }
    }

    def setup() {
        posts.clear()
        postHook = { reviewJson() }
    }

    /** An HTTP error the way the platform client raises it: response.status plus the hub's body. */
    private static class HubRefusal extends RuntimeException {
        final Map response

        HubRefusal(int status, Object data) {
            super("status code: ${status}".toString())
            this.response = [status: status, data: data]
        }
    }

    private void enableWriteWithBackup() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches HarnessSpec's fixed now()
    }

    private void registerDevices() {
        settingsMap.selectedDevices = [[id: '101', label: 'BAT Swap Source'], [id: '202', label: 'BAT Swap Target'], [id: '303', label: 'Spare']]
    }

    private static String reviewJson(Map o = [:]) {
        Map body = [
            original   : [apps: APPS + [[id: 40, name: 'Swap Rule']], id: 101, features: o.features ?: ['Switch'], name: 'BAT Swap Source'],
            token      : TOKEN,
            replacement: [apps: APPS, id: o.toId ?: 202, features: o.toFeatures ?: ['Switch'], name: 'BAT Swap Target']].findAll { it.key != o.without }
        // drop: 'part.field' removes one field; set: [part.field: value] replaces it.
        if (o.drop) { def (part, field) = o.drop.tokenize('.'); body[part].remove(field) }
        o.set?.each { k, v -> def (part, field) = k.tokenize('.'); body[part][field] = v }
        JsonOutput.toJson(body)
    }

    private List captureLogs() {
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map data = null -> logged << "${message} ${data}".toString() }
        return logged
    }

    private Map swap() {
        script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', confirm: true])
    }

    // -------- hub_call_device_swap --------

    @spock.lang.Unroll
    def "swap reviews the pair, applies it with the review header and returns the hub's app lists (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson() }

        when:
        def args = [fromDeviceId: '101', toDeviceId: '202', confirm: true]
        def response = useGateways ? mcpDriver.callTool('hub_manage_devices', [tool: 'hub_call_device_swap', args: args]) :
            mcpDriver.callTool('hub_call_device_swap', args)
        def result = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        result.success == true
        result.swapped == [from: '101', to: '202']
        result.fromDevice == [id: '101', name: 'BAT Swap Target', apps: APPS + [[id: 40, name: 'Swap Rule']]]
        result.toDevice == [id: '202', name: 'BAT Swap Source', apps: APPS]
        !result.containsKey('missingFeatures')
        hubGet.calls*.path == [PATH]
        posts*.path == [PATH]
        posts[0].headers['X-Hubitat-Swap-Review'] == TOKEN
        posts[0].body == null
        !JsonOutput.toJson(response).contains(TOKEN)

        where:
        useGateways << [true, false]
    }

    def "the review header is sent alongside the Hub Security cookie"() {
        given:
        enableWriteWithBackup()
        registerDevices()
        settingsMap.hubSecurityEnabled = true
        settingsMap.hubSecurityUser = 'u'
        settingsMap.hubSecurityPassword = 'p'
        atomicStateMap.hubSecurityCookie = 'HUBSESSION=abc'
        atomicStateMap.hubSecurityCookieExpiry = Long.MAX_VALUE
        hubGet.register(PATH) { params -> reviewJson() }

        expect:
        swap().success == true
        posts[0].headers == ['X-Hubitat-Swap-Review': TOKEN, Cookie: 'HUBSESSION=abc']
    }

    @spock.lang.Unroll
    def "each side names the functions the hardware its apps move to lacks: #label (review=#review)"() {
        given:
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson(features: fromFeatures, toFeatures: toFeatures) }
        postHook = { reviewJson(features: fromFeatures, toFeatures: toFeatures) }

        when:
        def result = script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', confirm: true, review: review])

        then:
        result.success == true
        result.fromDevice.name == (review ? 'BAT Swap Source' : 'BAT Swap Target')
        result.toDevice.name == (review ? 'BAT Swap Target' : 'BAT Swap Source')
        result.fromDevice.missingFeatures == fromMissing
        result.toDevice.missingFeatures == toMissing
        result.fromDevice.containsKey('missingFeatures') == (fromMissing != null)
        result.toDevice.containsKey('missingFeatures') == (toMissing != null)
        !result.containsKey('missingFeatures')
        result.note.contains('Check the apps under') == (fromMissing || toMissing)
        result.note.contains('fromDevice and toDevice:') == (fromMissing && toMissing)
        posts.size() == (review ? 0 : 1)

        where:
        [label, fromFeatures, toFeatures, fromMissing, toMissing, review] << [
            ['switch to dimmer', ['Switch'], ['Switch', 'SwitchLevel'], null, ['SwitchLevel']],
            ['dimmer to switch', ['Switch', 'SwitchLevel'], ['Switch'], ['SwitchLevel'], null],
            ['both lose one', ['Switch', 'SwitchLevel'], ['Switch', 'ColorControl'], ['SwitchLevel'], ['ColorControl']],
            ['same functions', ['Switch'], ['Switch'], null, null],
        ].collectMany { row -> [false, true].collect { row + [it] } }
    }

    // -------- review: true --------

    @spock.lang.Unroll
    def "review returns both sides as they are today, never posts and needs no confirm or backup (useGateways=#useGateways)"() {
        given:
        def logged = captureLogs()
        settingsMap.useGateways = useGateways
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson(toFeatures: ['Switch', 'SwitchLevel']) }

        when:
        def args = [fromDeviceId: '101', toDeviceId: '202', review: true]
        def response = useGateways ? mcpDriver.callTool('hub_manage_devices', [tool: 'hub_call_device_swap', args: args]) :
            mcpDriver.callTool('hub_call_device_swap', args)
        def result = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        result == [success: true, review: true,
                   fromDevice: [id: '101', name: 'BAT Swap Source', apps: APPS + [[id: 40, name: 'Swap Rule']]],
                   toDevice: [id: '202', name: 'BAT Swap Target', apps: APPS, missingFeatures: ['SwitchLevel']],
                   note: result.note]
        result.note.startsWith('Nothing was swapped.')
        result.note.contains("fromDevice apps on 'BAT Swap Target'")
        result.note.contains("toDevice apps on 'BAT Swap Source'")
        result.note.contains('Check the apps under toDevice:')
        result.note.contains('confirm: true')
        hubGet.calls*.path == [PATH]
        posts.empty
        !(JsonOutput.toJson(response) + logged).contains(TOKEN)

        where:
        useGateways << [true, false]
    }

    def "review plus confirm never swaps"() {
        given:
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson() }

        when:
        def result = script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', review: true, confirm: true])

        then:
        result.success == true
        result.review == true
        !result.containsKey('swapped')
        hubGet.calls*.path == [PATH]
        posts.empty
    }

    def "a non-Boolean review is refused even with confirm, before the hub is read"() {
        given:
        enableWriteWithBackup()

        when:
        script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', review: 'true', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('review must be true or false')
        hubGet.calls.empty
        posts.empty
    }

    def "hub_call_device_replace refuses a non-Boolean listOptions even with confirm, before the hub is read"() {
        given:
        enableWriteWithBackup()

        when:
        script.toolCallDeviceReplace([oldDeviceId: '101', newDeviceId: '202', listOptions: 'true', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('listOptions must be true or false. Nothing was replaced.')
        hubGet.calls.empty
        posts.empty
    }

    def "review: false does not skip confirm"() {
        given:
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson() }

        when:
        script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', review: false])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm=true')
        ex.message.endsWith('Or pass review: true to preview the swap without changing anything.')
        hubGet.calls.empty
        posts.empty
    }

    @spock.lang.Unroll
    def "a review that lacks #field swaps nothing and points at the relationships read (review=#review)"() {
        given:
        def logged = captureLogs()
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson(answer) }

        when:
        def result = script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202'] + (review ? [review: true] : [confirm: true]))

        then:
        result.success == false
        result.error == "The hub's swap review for devices 101 and 202 lacked ${field}.".toString()
        result.note.startsWith('Nothing was swapped.')
        result.note.contains("hub_get_device(mode='details', sections=['relationships'])")
        !(JsonOutput.toJson(result) + logged).contains(TOKEN)
        hubGet.calls*.path == [PATH]
        posts.empty

        where:
        [field, answer, review] << [
            ['original.apps', [drop: 'original.apps']],
            ['replacement.apps', [drop: 'replacement.apps']],
            ['original.features', [drop: 'original.features']],
            ['replacement.features', [set: ['replacement.features': 'Switch']]],
            ['original.apps, replacement.features', [set: ['original.apps': null, 'replacement.features': [:]]]],
        ].collectMany { row -> [false, true].collect { row + [it] } }
    }

    @spock.lang.Unroll
    def "review still validates and checks access before any hub request: #label"() {
        given:
        registerDevices()

        when:
        script.toolCallDeviceSwap(args + [review: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        hubGet.calls.empty
        posts.empty

        where:
        label            | args                                       || message
        'no fromDevice'  | [toDeviceId: '202']                        || 'fromDeviceId is required'
        'no toDevice'    | [fromDeviceId: '101']                      || 'toDeviceId is required'
        'same device'    | [fromDeviceId: '101', toDeviceId: '101']   || 'must be different'
        'from no access' | [fromDeviceId: '999', toDeviceId: '202']   || 'Device not found'
        'to no access'   | [fromDeviceId: '101', toDeviceId: '999']   || 'Device not found'
    }

    def "review maps the hub's refusal like a swap does"() {
        given:
        registerDevices()
        hubGet.register(PATH) { params -> throw new HubRefusal(409, [message: 'Not this pair.']) }
        hubGet.register('/hub2/swapDevice/devices') { params -> JsonOutput.toJson([row(101, 'Switch')]) }

        when:
        def result = script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', review: true])

        then:
        result.success == false
        result.error == 'Not this pair.'
        result.notEligible == ['202']
        result.note.contains('Nothing was swapped')
        posts.empty
    }

    @spock.lang.Unroll
    def "a review that fails returns the not-swapped error: #label"() {
        given:
        def logged = captureLogs()
        registerDevices()
        hubGet.register(PATH) { params -> answer instanceof Exception ? { throw answer }() : answer }

        when:
        def result = script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', review: true])

        then:
        result.success == false
        result.error.contains(error)
        result.note.contains('Nothing was swapped')
        !(JsonOutput.toJson(result) + logged).contains(TOKEN)
        posts.empty

        where:
        label         | answer                                 || error
        'hub error'   | new HubRefusal(500, [message: 'Boom']) || 'could not review the swap: Boom'
        'a login page'| '<html>login</html>'                   || 'not a usable swap review'
        'no token'    | reviewJson(without: 'token')           || 'not a usable swap review'
    }

    @spock.lang.Unroll
    def "a refused review keeps the hub's reason and never applies: #label"() {
        given:
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> throw new HubRefusal(409, body) }
        hubGet.register('/hub2/swapDevice/devices') { params -> list instanceof Exception ? { throw list }() : JsonOutput.toJson(list) }

        when:
        def result = swap()

        then:
        result.success == false
        result.error == 'Not this pair.'
        result.note.contains('Nothing was swapped')
        result.note.contains(noteHas)
        result.notEligible == notEligible
        result.compatibleOptions == options
        result.compatibleOptionCount == options?.size()
        posts.empty

        where:
        label                        | body                                          | list                                                                                  || notEligible    | options                                                  | noteHas
        'both ineligible, Map body'  | [message: 'Not this pair.']                   | []                                                                                    || ['101', '202'] | null                                                     | 'an app owns the device'
        'one ineligible, text body'  | '{"message":"Not this pair."}'                | [row(101, 'Switch')]                                                                  || ['202']        | null                                                     | 'an app owns the device'
        'no shared function, Reader' | new StringReader('{"message":"Not this pair."}') | [row(101, 'Switch'), row(202, 'MotionSensor'), row(303, 'Switch'), row(404, 'Switch')] || null           | [[id: '303', name: 'Device 303', features: ['Switch']]] | 'compatibleOptions'
        'nothing else fits'          | [message: 'Not this pair.']                   | [row(101, 'Switch'), row(202, 'MotionSensor')]                                        || null           | []                                                       | 'No other device'
        'device list unreadable'     | [message: 'Not this pair.']                   | new IOException('offline')                                                            || null           | null                                                     | 'could not be read'
    }

    private static Map row(int id, String feature) {
        [id: id, name: "Device ${id}".toString(), room: null, features: [feature]]
    }

    def "compatible options are capped at 30 with the full count, and bypass widens them past the selected devices"() {
        given:
        enableWriteWithBackup()
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register(PATH) { params -> throw new HubRefusal(409, [message: 'Not this pair.']) }
        hubGet.register('/hub2/swapDevice/devices') { params ->
            JsonOutput.toJson([row(101, 'Switch'), row(202, 'MotionSensor')] + (1001..1035).collect { row(it, 'Switch') })
        }

        when:
        def result = swap()

        then:
        result.compatibleOptions.size() == 30
        result.compatibleOptionCount == 35
    }

    @spock.lang.Unroll
    def "a review that cannot be used swaps nothing: #label"() {
        given:
        def logged = captureLogs()
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> answer instanceof Exception ? { throw answer }() : answer }

        when:
        def result = swap()

        then:
        result.success == false
        result.error.contains(error)
        result.note.contains('Nothing was swapped')
        !(JsonOutput.toJson(result) + logged).contains(TOKEN)
        !logged.empty
        posts.empty

        where:
        label                | answer                             || error
        'hub error'          | new HubRefusal(500, [message: 'Boom']) || 'could not review the swap: Boom'
        'hub unreachable'    | new IOException('offline')         || 'could not review the swap: offline'
        'a login page'       | '<html>login</html>'               || 'not a usable swap review for devices 101 and 202'
        'another device'     | reviewJson(toId: 203)              || 'not a usable swap review for devices 101 and 202'
        'no token'           | reviewJson(without: 'token')       || 'not a usable swap review for devices 101 and 202'
        'no replacement'     | reviewJson(without: 'replacement') || 'not a usable swap review for devices 101 and 202'
    }

    @spock.lang.Unroll
    def "an apply the hub did not confirm: #label"() {
        given:
        def logged = captureLogs()
        settingsMap.useGateways = true
        enableWriteWithBackup()
        registerDevices()
        hubGet.register(PATH) { params -> reviewJson() }
        postHook = { answer instanceof Exception ? { throw answer }() : answer }

        when:
        def response = mcpDriver.callTool('hub_manage_devices',
            [tool: 'hub_call_device_swap', args: [fromDeviceId: '101', toDeviceId: '202', confirm: true]])
        def result = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        result.success == false
        result.error.contains(error)
        result.note.contains('Nothing was swapped') == refused
        result.note.contains('Do NOT retry') == !refused
        result.outcomeUnknown == (refused ? null : true)
        !(JsonOutput.toJson(result) + logged).contains(TOKEN)
        !logged.empty
        posts.size() == 1

        where:
        label              | answer                                                                                             || refused | error
        'stale review'     | new HubRefusal(409, [message: 'The devices or their apps changed. Review the swap again.'])        || true    | 'Review the swap again'
        'no review header' | new HubRefusal(400, [message: 'Review the swap before confirming it.'])                            || true    | 'before confirming it'
        'hub error'        | new HubRefusal(500, [message: 'Boom'])                                                             || false   | 'did not confirm the swap: Boom'
        'timeout'          | new RuntimeException('Read timed out')                                                             || false   | 'Read timed out'
        'a login page'     | '<html>login</html>'                                                                               || false   | 'not a swap result'
    }

    @spock.lang.Unroll
    def "a device id that is not all digits never reaches the hub, bypass on: #from -> #to"() {
        given:
        enableWriteWithBackup()
        settingsMap.bypassDeviceAllowlist = true

        when:
        script.toolCallDeviceSwap([fromDeviceId: from, toDeviceId: to, confirm: true])

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.empty
        posts.empty

        where:
        from         | to
        '../devices' | '202'
        '101/202'    | '202'
        '1 2'        | '202'
        '101'        | '../devices'
    }

    def "missing confirm throws SAFETY CHECK before device validation (devices intentionally unregistered)"() {
        when:
        script.toolCallDeviceSwap([fromDeviceId: '999', toDeviceId: '888'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
        ex.message.endsWith('Or pass review: true to preview the swap without changing anything.')
        hubGet.calls.empty
    }

    @spock.lang.Unroll
    def "confirm=#confirm is refused as not a boolean, without the review hint"() {
        when:
        script.toolCallDeviceSwap([fromDeviceId: '999', toDeviceId: '888', confirm: confirm])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith("confirm must be true or false (got '${confirm}')")
        !ex.message.contains('review: true')
        hubGet.calls.empty

        where:
        confirm << ['false', 'true']
    }

    def "confirm without a recent backup throws BACKUP REQUIRED"() {
        given: 'no lastBackupTimestamp seeded'
        settingsMap.enableWrite = true

        when:
        script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '202', confirm: true])

        then: 'the review hint is only for a missing confirm'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
        !ex.message.contains('review: true')
    }

    @spock.lang.Unroll
    def "hub_call_device_swap via dispatch maps missing confirm to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_call_device_swap', [fromDeviceId: '101', toDeviceId: '202'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('confirm=true')
        mcpDriver.parseInner(response).error.contains('Or pass review: true to preview the swap without changing anything.')

        where:
        useGateways << [true, false]
    }

    def "identical from and to device IDs are rejected"() {
        given:
        enableWriteWithBackup()
        registerDevices()

        when:
        script.toolCallDeviceSwap([fromDeviceId: '101', toDeviceId: '101', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('must be different')
    }

    @spock.lang.Unroll
    def "a device outside MCP access (#from -> #to) throws Device not found before any hub request"() {
        given:
        enableWriteWithBackup()
        registerDevices()

        when:
        script.toolCallDeviceSwap([fromDeviceId: from, toDeviceId: to, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Device not found')
        ex.message.contains('999')
        hubGet.calls.empty
        posts.empty

        where:
        from  | to
        '999' | '202'
        '101' | '999'
    }

    // --- hub_call_device_replace (toolCallDeviceReplace) ---
    // Replace re-points a device onto new hardware via GET /device/replace?oldId&newId,
    // PRESERVING the old id + references (distinct from swap). listOptions reads the hub's
    // compatible candidates from /device/getReplacementOptions/<id> (read-only, no confirm).

    def "device replace listOptions returns the hub's compatible replacement candidates (read-only, no confirm)"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        hubGet.register('/device/getReplacementOptions/80') { params ->
            '[{"deviceTypes":["Graph"],"id":23,"name":"Alice T&H 2"},{"deviceTypes":["Graph"],"id":55,"name":"Hue Group"}]'
        }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', listOptions: true])

        then:
        result.success == true
        result.listOptions == true
        result.optionCount == 2
        result.options[0].id == '23'
        result.options[0].name == 'Alice T&H 2'
        result.options[0].deviceTypes == ['Graph']
    }

    def "device replace listOptions with newDeviceId says whether the hub lists it as compatible"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        hubGet.register('/device/getReplacementOptions/80') { params -> '[{"deviceTypes":["Switch"],"id":23,"name":"New"}]' }

        expect:
        script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', listOptions: true]).compatible == true
        script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '55', listOptions: true]).compatible == false
    }

    def "device replace happy path: GET /device/replace?oldId&newId, old id preserved"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()
        hubGet.register('/device/replace?oldId=80&newId=23') { params -> '{"success":true}' }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        result.success == true
        result.replaced.oldDeviceId == '80'
        result.replaced.newDeviceId == '23'
        result.preservedDeviceId == '80'
    }

    def "hub_call_device_replace via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        settingsMap.useGateways = useGateways
        enableWriteWithBackup()
        hubGet.register('/device/replace?oldId=80&newId=23') { params -> '{"success":true}' }

        when:
        def response = mcpDriver.callTool('hub_call_device_replace', [oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.preservedDeviceId == '80'

        where:
        useGateways << [true, false]
    }

    def "device replace without confirm maps to isError validation result via dispatch (useGateways=#useGateways)"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_call_device_replace', [oldDeviceId: '80', newDeviceId: '23'])

        then:
        response.error == null
        response.result.isError == true

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "device replace surfaces the hub's own answer and what it means: #answer"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()
        hubGet.register('/device/replace?oldId=80&newId=23') { params -> groovy.json.JsonOutput.toJson([success: false, message: answer]) }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        result.success == false
        result.error == answer
        result.note.contains('Nothing was replaced')
        result.note.contains(meaning)

        where:
        answer                     || meaning
        'Incompatible devices'     || 'share no device type'
        'Failed to replace device' || 'its own swap of the two devices failed'
    }

    def "device replace rejects identical old and new device ids"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()

        when:
        script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '80', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('must be different')
    }

    def "device replace without newDeviceId (and no listOptions) throws asking for it"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()

        when:
        script.toolCallDeviceReplace([oldDeviceId: '80', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('newDeviceId is required')
    }

    def "device replace listOptions read FAILURE returns success:false (not an empty no-candidates result)"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        // The read endpoint throws (relay/auth/transient) -- must surface as a failure, NOT as
        // success:true with empty options (which would read as 'this device is unreplaceable').
        hubGet.register('/device/getReplacementOptions/80') { params -> throw new RuntimeException("hub unreachable") }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', listOptions: true])

        then:
        result.success == false
        result.error.contains('Could not read replacement options')
    }

    def "device replace listOptions non-list response returns success:false (not empty success)"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        // A 2xx-but-non-array body (e.g. an {error:...} object or HTML) is a failed read, not
        // 'no candidates'.
        hubGet.register('/device/getReplacementOptions/80') { params -> '{"error":"unknown device"}' }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', listOptions: true])

        then:
        result.success == false
        result.error.contains('non-list')
    }

    def "device replace listOptions empty array is a clean no-candidates success"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        hubGet.register('/device/getReplacementOptions/80') { params -> '[]' }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', listOptions: true])

        then:
        result.success == true
        result.optionCount == 0
        result.note.contains('No compatible replacement')
    }

    def "device replace apply: a thrown hub error returns a structured failure with a recovery note"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()
        hubGet.register('/device/replace?oldId=80&newId=23') { params -> throw new RuntimeException("relay 504") }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        result.success == false
        result.error.contains('Device replace failed')
        result.note.contains('reply was lost or was an error')
        result.note.contains('hub_get_device')   // tells the caller how to verify whether it committed
        result.outcomeUnknown == true
    }

    def "device replace apply: an unparseable hub response is not greened"() {
        given:
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        enableWriteWithBackup()
        hubGet.register('/device/replace?oldId=80&newId=23') { params -> '<html>error</html>' }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        result.success == false
        result.error.contains('did not report success')
        result.response                            // raw body echoed for debugging
        result.outcomeUnknown == true
    }

    def "device replace apply without a recent backup throws BACKUP REQUIRED"() {
        given: 'no lastBackupTimestamp seeded'
        childDevicesList.addAll([[id: '80'], [id: '23'], [id: '55']])
        settingsMap.enableWrite = true

        when:
        script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
    }
    @spock.lang.Unroll
    def 'replace rejects inaccessible #deniedId before any endpoint call in options=#options'() {
        given:
        enableWriteWithBackup()
        childDevicesList.addAll([[id: '80'], [id: '23']].findAll { it.id != deniedId })

        when:
        script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', listOptions: options, confirm: true])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(deniedId)
        hubGet.calls.empty

        where:
        [deniedId, options] << [['80', '23'], [false, true]].combinations()
    }

    @spock.lang.Unroll
    def 'replace authorizes both IDs for #ownership with bypass=#bypass via MCP'() {
        given:
        enableWriteWithBackup()
        settingsMap.bypassDeviceAllowlist = bypass
        if (ownership == 'selected') settingsMap.selectedDevices = [[id: '80'], [id: '23']]
        if (ownership == 'child') childDevicesList.addAll([[id: '80'], [id: '23']])
        hubGet.register('/device/replace?oldId=80&newId=23') { '{"success":true}' }
        // A bypass-only id is verified against native metadata before the replace fires.
        hubGet.register('/device/fullJson/80') { '{"device":{"id":80,"label":"Old"}}' }
        hubGet.register('/device/fullJson/23') { '{"device":{"id":23,"label":"New"}}' }

        when:
        def response = mcpDriver.callTool('hub_call_device_replace', [oldDeviceId: '80', newDeviceId: '23', confirm: true])

        then:
        if (ownership == 'unlisted' && !bypass) {
            assert response.result.isError == true
            assert hubGet.calls.empty
        } else {
            assert mcpDriver.parseInner(response).success == true
            assert hubGet.calls.count { it.path == '/device/replace' } == 1
            assert hubGet.calls.count { it.path.startsWith('/device/fullJson/') } == (ownership == 'unlisted' ? 2 : 0)
        }

        where:
        [ownership, bypass] << [['selected', 'child', 'unlisted'], [false, true]].combinations()
    }

    @spock.lang.Unroll
    def 'replace refuses a bypass-only id whose native metadata is #failure before any native write (options=#options)'() {
        given:
        enableWriteWithBackup()
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/80') {
            if (failure == 'mismatched') return '{"device":{"id":99,"label":"Other"}}'
            throw new IOException('offline')
        }
        hubGet.register('/device/fullJson/23') { '{"device":{"id":23}}' }
        hubGet.register('/device/replace?oldId=80&newId=23') { throw new AssertionError('replace reached the hub') }
        hubGet.register('/device/getReplacementOptions/80') { throw new AssertionError('options read reached the hub') }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', newDeviceId: '23', listOptions: options, confirm: true])

        then:
        result.success == false
        result.error.contains('could not be verified for 80')
        result.note.contains('Nothing was replaced')
        !hubGet.calls.any { it.path == '/device/replace' || it.path.startsWith('/device/getReplacementOptions/') }

        where:
        [failure, options] << [['mismatched', 'unreadable'], [false, true]].combinations()
    }

    @spock.lang.Unroll
    def 'replacement options expose only permitted candidate metadata with bypass=#bypass'() {
        given:
        settingsMap.bypassDeviceAllowlist = bypass
        childDevicesList.addAll([[id: '80'], [id: '23']])
        hubGet.register('/device/getReplacementOptions/80') { '[{"id":23,"name":"Owned"},{"id":55,"name":"Unselected"}]' }

        when:
        def result = script.toolCallDeviceReplace([oldDeviceId: '80', listOptions: true])

        then:
        result.options*.id == (bypass ? ['23', '55'] : ['23'])
        result.optionCount == (bypass ? 2 : 1)
        !JsonOutput.toJson(result).contains('Unselected') == !bypass

        where:
        bypass << [false, true]
    }
}
