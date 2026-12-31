package server

import support.HubHttpException
import support.TestLocation
import support.ToolSpecBase
import spock.lang.Shared

/**
 * Spec for the mode and HSM surface in libraries/mcp-system-lib.groovy:
 *   toolGetModes        -> hub_list_modes (the hub's /modes/json read + Mode Manager state)
 *   toolManageMode      -> hub_manage_mode (action: create | rename | delete | activate)
 *   toolSetModeManager  -> hub_set_mode_manager
 *   toolGetHsmStatus    -> hub_get_hsm_status
 *   toolSetHsm          -> hub_set_hsm
 *
 * location.modes / location.mode / location.hsmStatus are served by a shared TestLocation; the
 * /modes/*, /location/mode/update and /installedapp/* HTTP surface is stubbed via hubGet.register (GETs) and
 * script.metaClass.hubInternalPostJson (POSTs). HSM and its rules come from the hub's app API (getInstalledAppIds,
 * getAppByAppId, getChildAppsByParentId on script.metaClass) and LOCATION_VARIABLE_VALUES_OVERRIDE; sendLocationEvent via
 * SEND_LOCATION_EVENT_OVERRIDE and getLocationEventsSince via LOCATION_EVENTS_SINCE_OVERRIDE.
 */
class ToolModeSpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def cleanup() {
        sharedLocation.modes = []
        sharedLocation.setMode('Home')
        sharedLocation.modeSetCalls.clear()
        sharedLocation.hsmStatus = null
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L   // matches the harness fixed now()
    }

    private void seedModes() {
        sharedLocation.modes = [[id: 1, name: 'Day'], [id: 2, name: 'Night'], [id: 3, name: 'Away']]
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"},{"id":2,"name":"Night"},{"id":3,"name":"Away"}],"currentModeId":1}' }
    }

    // ---------- hub_list_modes (extended) ----------

    def "hub_list_modes returns per-mode icon + Mode Manager state from /modes/json"() {
        given:
        seedModes()
        hubGet.register('/modes/json') { params ->
            '{"modes":[{"id":1,"name":"Day","icon":"fa-sun"},{"id":2,"name":"Night","icon":"fa-moon"}],"currentModeId":1,"selectedModeManager":"builtIn","modeManagerAppId":1814,"easyModeManagerAppId":65}'
        }

        when:
        def result = script.toolGetModes()

        then:
        result.modes.find { it.name == 'Day' }?.icon == 'fa-sun'
        result.modeManager.selected == 'builtIn'
        result.modeManager.appId == '1814'
    }

    def "hub_list_modes reads the Integrated Mode Manager conditions regardless of which manager is selected"() {
        given:
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"}],"selectedModeManager":"builtIn","modeManagerAppId":1814,"easyModeManagerAppId":65}' }
        hubGet.register('/modes/easyModeManager/json') { params -> '{"1":[{"type":"time"}]}' }

        when:
        def result = script.toolGetModes()

        then:
        result.modeManager.selected == 'builtIn'
        result.modeManager.easyConditions == ['1': [[type: 'time']]]
    }

    def "hub_list_modes returns success:false and asks for a retry when /modes/json is unreadable"() {
        given:
        hubGet.register('/modes/json') { params -> throw new HubHttpException(500, 'Error', '{"message":"the list is busy"}') }
        hubGet.register('/modes/easyModeManager/json') { params -> throw new HubHttpException(500, 'Error', '{"message":"the conditions are busy"}') }

        when:
        def result = script.toolGetModes()

        then:
        result.success == false
        result.error.contains('/modes/json')
        result.error.contains('the list is busy')
        result.note.contains('retry')
        !result.containsKey('modes')
        !result.containsKey('easyConditions')
        result.easyConditionsUnavailable == 'the conditions are busy'
        result.note.contains('do not send conditions until a retry returns them')
    }

    // Live: /modes/json then answers 500 with the hub's HTML error page, which gives no reason.
    def "hub_list_modes returns the stored conditions when the hub cannot build its mode list"() {
        given:
        hubGet.register('/modes/json') { params -> throw new HubHttpException(500, 'Server Error', '\n<!doctype html><html><body>Something went wrong</body></html>') }
        hubGet.register('/modes/easyModeManager/json') { params -> '{"1":"x"}' }

        when:
        def result = script.toolGetModes()

        then:
        result.success == false
        result.easyConditions == ['1': 'x']
        !result.error.contains('<')
        result.error.contains('500')
        result.note.contains('hub_set_mode_manager(conditions)')
    }

    def "hub_list_modes returns currentModeId, legacyAppId and per-mode conditions from the hub's payload"() {
        given:
        hubGet.register('/modes/json') { params ->
            '{"modes":[{"id":1,"name":"Day","icon":"fa-sun","conditions":{"time":"07:00"}},{"id":2,"name":"Night","icon":"fa-moon"}],"currentModeId":2,"selectedModeManager":"legacy","modeManagerAppId":1814,"legacyModeManagerAppId":77,"easyModeManagerAppId":65}'
        }
        hubGet.register('/modes/easyModeManager/json') { params -> '{}' }

        when:
        def result = script.toolGetModes()

        then:
        result.currentMode == 'Night'
        result.currentModeId == '2'
        result.modes[0] == [id: '1', name: 'Day', icon: 'fa-sun', conditions: [time: '07:00']]
        result.modes[1] == [id: '2', name: 'Night', icon: 'fa-moon']
        result.modeManager == [selected: 'legacy', appId: '1814', legacyAppId: '77', easyModeManagerAppId: '65', easyConditions: [:]]
    }

    def "hub_list_modes says so when the Integrated Mode Manager conditions read gets #label"() {
        given:
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"}],"currentModeId":1,"selectedModeManager":"builtIn","modeManagerAppId":1814}' }
        hubGet.register('/modes/easyModeManager/json') { params -> if (body == null) throw new RuntimeException('relay down'); body }

        when:
        def result = script.toolGetModes()

        then:
        result.modeManager.easyConditionsUnavailable == why
        !result.modeManager.containsKey('easyConditions')

        where:
        label           | body | why
        'no reply'      | null | 'relay down'
        'an empty body' | ''   | 'the hub did not return an object'
        'a list'        | '[]' | 'the hub did not return an object'
    }

    def "hub_list_modes via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"}],"currentModeId":1}' }

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_list_modes', [:]))

        then:
        inner.currentMode == 'Day'
        inner.currentModeId == '1'

        where:
        useGateways << [true, false]
    }

    // ---------- hub_manage_mode ----------

    def "hub_manage_mode create posts /modes/jsonCreate"() {
        given:
        enableWrite()
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.path = path; sent.body = body; return [success: true] }
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"}]}' }

        when:
        def result = script.toolManageMode([action: 'create', name: 'Vacation'])

        then:
        sent.path == '/modes/jsonCreate'
        sent.body.contains('Vacation')
        result.success == true
        result.action == 'create'
    }

    def "hub_manage_mode create returns the new mode's id from the location's mode list"() {
        given:
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            sharedLocation.modes = sharedLocation.modes + [[id: 7, name: 'Vacation']]
            [success: true]
        }

        when:
        def result = script.toolManageMode([action: 'create', name: 'Vacation'])

        then:
        result.success == true
        result.modeId == '7'
        result.name == 'Vacation'
    }

    def "hub_manage_mode create of a name already in use returns the new mode's id, not the old one's"() {
        given:
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            sharedLocation.modes = sharedLocation.modes + [[id: 7, name: 'Night']]
            [success: true]
        }

        expect:
        script.toolManageMode([action: 'create', name: 'night']).modeId == '7'
    }

    def "hub_manage_mode create of a numeric name returns the new mode's id, not a mode whose id is that number"() {
        given:
        enableWrite()
        seedModes()
        def existingId = sharedLocation.modes[0].id.toString()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            sharedLocation.modes = sharedLocation.modes + [[id: 9, name: existingId]]
            [success: true]
        }

        when:
        def result = script.toolManageMode([action: 'create', name: existingId])

        then:
        result.modeId == '9'
    }

    def "hub_manage_mode create says so when the new mode is not in this request's list yet"() {
        given:
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when: 'the name is an older mode\'s, whose id must not be reported either'
        def result = script.toolManageMode([action: 'create', name: 'Night'])

        then:
        result.success == true
        !result.containsKey('modeId')
        result.note.contains('hub_list_modes')
    }

    def "hub_manage_mode rename resolves the target by name and posts /modes/jsonUpdate with its id"() {
        given:
        enableWrite()
        seedModes()
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.path = path; sent.body = body; return [success: true] }

        when:
        def result = script.toolManageMode([action: 'rename', mode: 'Night', name: 'Evening'])

        then:
        sent.path == '/modes/jsonUpdate'
        sent.body.contains('"id":2')      // Night -> id 2
        sent.body.contains('Evening')
        result.success == true
    }

    // Live: /modes/jsonUpdate sets the icon to null when the body has none.
    def "hub_manage_mode rename of a mode with icon #saved and icon argument #icon sends #sent"() {
        given:
        enableWrite()
        seedModes()
        def body = null
        script.metaClass.hubInternalPostJson = { String path, String json, int t = 420, boolean r = false -> body = new groovy.json.JsonSlurper().parseText(json); return [success: true] }
        hubGet.register('/modes/json') { params ->
            groovy.json.JsonOutput.toJson([modes: [[id: 1, name: 'Day', icon: 'fa-sun', conditions: []], [id: 2, name: 'Night', icon: saved, conditions: []]], currentModeId: 1])
        }

        when:
        def result = script.toolManageMode([action: 'rename', mode: 'Night', name: 'Evening', icon: icon])

        then:
        result.success == true
        body == sent

        where:
        saved     | icon      | sent
        'fa-moon' | null      | [id: 2, name: 'Evening', icon: 'fa-moon']
        'fa-moon' | 'fa-star' | [id: 2, name: 'Evening', icon: 'fa-star']
        'fa-moon' | ''        | [id: 2, name: 'Evening', icon: '']
        null      | null      | [id: 2, name: 'Evening']
    }

    def "hub_manage_mode rename without an icon sends nothing when #label"() {
        given:
        enableWrite()
        seedModes()
        def posted = []
        script.metaClass.hubInternalPostJson = { String path, String json, int t = 420, boolean r = false -> posted << json; return [success: true] }
        hubGet.register('/modes/json') { params -> if (list == null) throw new HubHttpException(500, 'Error', '{"message":"the hub says why"}'); list }

        when:
        def result = script.toolManageMode([action: 'rename', mode: 'Night', name: 'Evening'])
        def withIcon = script.toolManageMode([action: 'rename', mode: 'Night', name: 'Evening', icon: 'fa-star'])

        then:
        posted.size() == 1
        withIcon.success == true
        result.success == false
        result.error.endsWith("${why}. Nothing was changed.")
        result.note.contains("pass 'icon'")
        !result.containsKey('outcomeUnknown')

        where:
        label                       | list                                  | why
        'the mode list fails'       | null                                  | 'the hub says why'
        'the list lacks the mode'   | '{"modes":[{"id":1,"name":"Day"}]}'   | 'does not have mode 2'
    }

    def "hub_manage_mode delete requires confirm and hits /modes/jsonDelete"() {
        given:
        enableWrite()
        seedModes()
        hubGet.register('/modes/jsonDelete/3') { params -> '{"success":true}' }
        hubGet.register('/modes/json') { params -> '{"modes":[]}' }

        when:
        def result = script.toolManageMode([action: 'delete', mode: 'Away', confirm: true])

        then:
        result.success == true
        result.action == 'delete'
        result.deletedModeId == '3'
    }

    def "hub_manage_mode delete without confirm throws (destructive gate)"() {
        given:
        settingsMap.enableWrite = true   // no backup, no confirm
        seedModes()

        when:
        script.toolManageMode([action: 'delete', mode: 'Away'])

        then:
        thrown(IllegalArgumentException)
    }

    private Map stubActivate(Closure<String> currentAfter) {
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.path = path; sent.body = body; return [status: 'success'] }
        hubGet.register('/modes/json') { params ->
            '{"modes":[{"id":1,"name":"Day"},{"id":2,"name":"Night"},{"id":3,"name":"Away"}],"currentModeId":' + currentAfter.call() + '}'
        }
        return sent
    }

    def "hub_manage_mode activate by #label posts /location/mode/update with the mode id and confirms it"() {
        given:
        enableWrite()
        seedModes()
        def sent = stubActivate { '2' }

        when:
        def result = script.toolManageMode([action: 'activate', mode: target])

        then:
        sent.path == '/location/mode/update'
        sent.body == '{"modeId":2}'
        result == [success: true, action: 'activate', previousMode: 'Home', newMode: 'Night', modeId: '2']
        sharedLocation.modeSetCalls.empty

        where:
        label  | target
        'id'   | '2'
        'name' | 'night'
    }

    def "hub_manage_mode activate fails when the hub shows another mode afterwards"() {
        given:
        enableWrite()
        seedModes()
        stubActivate { '3' }

        when:
        def result = script.toolManageMode([action: 'activate', mode: 'Night'])

        then:
        result.success == false
        result.requestedMode == 'Night'
        result.activeMode == 'Away'
        result.activeModeId == '3'
        result.error.contains("'Away' is active")
        result.note.contains('changed the mode straight back')
        result.outcomeUnknown == true
        !result.containsKey('newMode')
    }

    def "hub_manage_mode activate fails when the active mode cannot be read back"() {
        given:
        enableWrite()
        seedModes()
        hubGet.register('/modes/json') { params -> throw new RuntimeException('Read timed out') }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> null }

        when:
        def result = script.toolManageMode([action: 'activate', mode: 'Night'])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.error.contains('could not be read back')
        result.note.startsWith("The rules for 'Night' may already have run: check with hub_list_modes before retrying.")
    }

    def "hub_manage_mode activate confirms a change whose reply was lost"() {
        given:
        enableWrite()
        seedModes()
        stubActivate { '2' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolManageMode([action: 'activate', mode: 'Night'])

        then:
        result.success == true
        result.newMode == 'Night'
    }

    def "hub_manage_mode activate confirms a change whose reply was not JSON"() {
        given:
        enableWrite()
        seedModes()
        stubActivate { '2' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [_unparseable: true, message: 'non-JSON body'] }

        expect:
        script.toolManageMode([action: 'activate', mode: 'Night']).success == true
    }

    def "hub_manage_mode activate takes an id before another mode named like that id"() {
        given:
        enableWrite()
        sharedLocation.modes = [[id: 1, name: '3'], [id: 3, name: 'Away']]
        def sent = stubActivate { '3' }

        when:
        def result = script.toolManageMode([action: 'activate', mode: '3'])

        then:
        sent.body == '{"modeId":3}'
        result.newMode == 'Away'
    }

    def "hub_manage_mode activate of the active mode sends nothing"() {
        given:
        enableWrite()
        seedModes()
        sharedLocation.setMode('Night')
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; null }

        when:
        def result = script.toolManageMode([action: 'activate', mode: '2'])

        then:
        result.success == true
        result.note.contains('already the active mode')
        !posted
        hubGet.calls.empty
    }

    def "hub_manage_mode activate via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        seedModes()
        stubActivate { '3' }

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_manage_mode', [action: 'activate', mode: 'Away']))

        then:
        inner.success == true
        inner.newMode == 'Away'

        where:
        useGateways << [true, false]
    }

    def "hub_manage_mode activate by #target is refused while two modes share the name (active mode #active)"() {
        given:
        enableWrite()
        sharedLocation.modes = [[id: 1, name: 'Day'], [id: 2, name: 'Night'], [id: 3, name: 'Night']]
        sharedLocation.mode = active
        def sent = stubActivate { '2' }

        when:
        script.toolManageMode([action: 'activate', mode: target])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(target == 'Night' ? "'Night' matches 2 modes: 2 (Night), 3 (Night)" : "shares the name 'Night'")
        ex.message.contains('Nothing was changed')
        sent.path == null

        where:
        [target, active] << [['2', '3', 'Night'], ['Day', 'Night']].combinations()
    }

    def "hub_manage_mode #action by '#target' is refused when the name fits several modes"() {
        given:
        enableWrite()
        sharedLocation.modes = modes
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posts << path; [success: true] }

        when:
        script.toolManageMode([action: action, mode: target, name: 'Late', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'${target}' matches 2 modes: 2 (${modes[0].name}), 3 (${modes[1].name})")
        ex.message.contains('Nothing was changed')
        posts.empty
        hubGet.calls.empty

        where:
        [action, target, modes] << [['activate', 'rename', 'delete'],
            [['Night', [[id: 2, name: 'Night'], [id: 3, name: 'Night']]], ['NIGHT', [[id: 2, name: 'Night'], [id: 3, name: 'night']]]]]
            .combinations().collect { [it[0]] + it[1] }
    }

    def "hub_manage_mode #action takes the mode with the exact name over an earlier one in another case"() {
        given:
        enableWrite()
        sharedLocation.modes = [[id: 1, name: 'Day'], [id: 2, name: 'Night'], [id: 3, name: 'night']]
        def ids = []
        hubGet.register('/modes/jsonDelete/3') { params -> ids << 3; '{"success":true}' }
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":3,"name":"night"}],"currentModeId":3}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            def sent = new groovy.json.JsonSlurper().parseText(body); ids << (sent.modeId ?: sent.id); [success: true]
        }

        when:
        def result = script.toolManageMode([action: action, mode: 'night', name: 'Late', confirm: true])

        then:
        result.success == true
        ids == [3]

        where:
        action << ['activate', 'rename', 'delete']
    }

    def "hub_manage_mode #action picks the mode with that id over an earlier mode named like it"() {
        given:
        enableWrite()
        sharedLocation.modes = [[id: 1, name: '2'], [id: 2, name: 'Night']]
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"2"},{"id":2,"name":"Night"}],"currentModeId":1}' }
        def calls = []
        hubGet.register('/modes/jsonDelete/2') { params -> calls << 'delete 2'; '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            calls << "${path} ${new groovy.json.JsonSlurper().parseText(body).id}".toString(); [success: true]
        }

        when:
        def result = script.toolManageMode([action: action, mode: '2'] + extra)

        then:
        result.success == true
        calls == expected

        where:
        action     | extra           | expected
        'delete'   | [confirm: true] | ['delete 2']
        'rename'   | [name: 'Late']  | ['/modes/jsonUpdate 2']
    }

    def "hub_manage_mode rejects an unknown target mode"() {
        given:
        enableWrite()
        seedModes()

        when:
        script.toolManageMode([action: 'rename', mode: 'Nonexistent', name: 'X'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not found')
    }

    def "hub_manage_mode surfaces a create failure without false-greening"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: false, message: 'duplicate mode name'] }

        when:
        def result = script.toolManageMode([action: 'create', name: 'Day'])

        then:
        result.success == false
        result.error.contains('duplicate')
    }

    def "hub_manage_mode rejects a missing or unknown action (#action)"() {
        when:
        script.toolManageMode([action: action])

        then:
        thrown(IllegalArgumentException)

        where:
        action << [null, '', '   ', 'frobnicate']
    }

    def "hub_manage_mode create/rename without a name throws (#args)"() {
        given:
        enableWrite()
        seedModes()

        when:
        script.toolManageMode(args)

        then:
        thrown(IllegalArgumentException)

        where:
        args << [[action: 'create'], [action: 'rename', mode: 'Night']]
    }

    def "hub_manage_mode activate rejects an unknown target mode"() {
        given:
        seedModes()

        when:
        script.toolManageMode([action: 'activate', mode: 'Nonexistent'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not found')
    }

    def "hub_manage_mode create includes the icon in the body when provided"() {
        given:
        enableWrite()
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.body = body; return [success: true] }

        when:
        script.toolManageMode([action: 'create', name: 'Vacation', icon: 'fa-plane'])

        then:
        sent.body.contains('fa-plane')
        sent.body.contains('Vacation')
    }

    def "hub_manage_mode delete surfaces a transport exception without false-greening"() {
        given:
        enableWrite()
        seedModes()
        hubGet.register('/modes/jsonDelete/3') { params -> throw new RuntimeException('relay down') }

        when:
        def result = script.toolManageMode([action: 'delete', mode: 'Away', confirm: true])

        then:
        result.success == false
        result.error.contains('relay down')
    }

    def "hub_manage_mode via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }
        hubGet.register('/modes/json') { params -> '{"modes":[]}' }

        when:
        def response = mcpDriver.callTool('hub_manage_mode', [action: 'create', name: 'Vacation'])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true

        where:
        useGateways << [true, false]
    }

    // ---------- hub_set_mode_manager ----------

    def "hub_set_mode_manager selects the manager via /modes/setModeManager"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/legacy') { params -> '{"success":true}' }

        when:
        def result = script.toolSetModeManager([manager: 'legacy'])

        then:
        result.success == true
        result.manager == 'legacy'
    }

    def "hub_set_mode_manager updates Integrated Mode Manager conditions"() {
        given:
        def conditions = ['1': [SWITCH_ON], 'alt-1': [[triggerType: 'timeOfDay', timeOfDay: '2300']], exitAway: [SWITCH_ON]]
        enableWrite()
        seedManagers()
        seedSetters(['1': [0], 'alt-1': [0], exitAway: [0]])
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.path = path; sent.body = body; return [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: conditions])

        then:
        sent.path == '/modes/easyModeManager/json'
        new groovy.json.JsonSlurper().parseText(sent.body) == conditions
        result.conditionsUpdated == true
        result.success == true
        !result.containsKey('outcomeUnknown')
        result.note.startsWith('Read current manager state')
    }

    def "hub_set_mode_manager with neither manager nor conditions throws"() {
        given:
        enableWrite()

        when:
        script.toolSetModeManager([:])

        then:
        thrown(IllegalArgumentException)
    }

    def "hub_set_mode_manager via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/builtIn') { params -> '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def response = mcpDriver.callTool('hub_set_mode_manager', [manager: 'builtIn'])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true

        where:
        useGateways << [true, false]
    }

    // ---------- failure / resolution branches (review follow-ups) ----------

    def "hub_manage_mode delete surfaces a hub refusal without false-greening"() {
        given:
        enableWrite()
        seedModes()
        hubGet.register('/modes/jsonDelete/3') { params -> '{"success":false,"message":"mode is in use"}' }

        when:
        def result = script.toolManageMode([action: 'delete', mode: 'Away', confirm: true])

        then:
        result.success == false
        result.error.contains('in use')
    }

    def "hub_manage_mode rename surfaces a hub failure without false-greening"() {
        given:
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: false, message: 'name taken'] }

        when:
        def result = script.toolManageMode([action: 'rename', mode: 'Night', name: 'Day'])

        then:
        result.success == false
        result.error.contains('name taken')
    }

    def "hub_manage_mode resolves the target by numeric id and case-insensitively (#id)"() {
        given:
        enableWrite()
        seedModes()
        def sent = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent.body = body; return [success: true] }

        when:
        script.toolManageMode([action: 'rename', mode: id, name: 'Evening'])

        then:
        sent.body.contains('"id":2')   // both '2' (id string) and 'night' (lowercase) resolve to Night = id 2

        where:
        id << ['2', 'night']
    }

    def "hub_set_mode_manager surfaces a manager-select failure and skips the conditions leg"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/builtIn') { params -> '{"success":false,"message":"Invalid mode manager"}' }
        def condCalled = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> condCalled = true; return [success: true] }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn', conditions: ['1': []]])

        then:
        result.success == false
        result.toString().contains('Invalid mode manager')
        !result.outcomeUnknown
        condCalled == false   // conditions NOT applied after the manager leg failed (no partial apply)
    }

    def "hub_set_mode_manager applies manager + conditions in one call"() {
        given:
        enableWrite()
        seedManagers()
        seedSetters(['1': [0]])
        hubGet.register('/modes/setModeManager/builtIn') { params -> '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn', conditions: ['1': [SWITCH_ON]]])

        then:
        result.success == true
        result.manager == 'builtIn'
        result.conditionsUpdated == true
    }

    def "hub_set_mode_manager surfaces a conditions-update failure"() {
        given:
        enableWrite()
        seedManagers()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: false, message: 'bad conditions'] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': []]])

        then:
        result.success == false
        result.conditionsError.contains('bad conditions')
        result.error == result.conditionsError
        !result.partial
    }

    def "hub_set_mode_manager says the manager changed when only the conditions fail"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/app') { params -> '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolSetModeManager([manager: 'app', conditions: ['1': []]])

        then:
        result.success == false
        result.partial == true
        result.outcomeUnknown == true
        result.manager == 'app'
        result.error.contains('Read timed out')
        result.note.contains('set to app')
    }

    def "hub_set_mode_manager reports an unknown outcome when the switch gets #label"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/app') { params -> if (body == null) throw new RuntimeException('Read timed out'); body }

        when:
        def result = script.toolSetModeManager([manager: 'app'])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.error
        result.note.contains('hub_list_modes')

        where:
        label             | body
        'no reply'        | null
        'a non-JSON page' | '<html>login</html>'
    }

    def "hub_manage_mode activate carries the hub's reason when the mode did not change (#label)"() {
        given:
        enableWrite()
        seedModes()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> if (reply == null) throw new RuntimeException('HTTP 500'); reply }
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"},{"id":2,"name":"Night"}],"currentModeId":1}' }

        when:
        def result = script.toolManageMode([action: 'activate', mode: 'Night'])

        then:
        result.success == false
        result.error.contains(reason)
        result.activeMode == 'Day'
        !result.note.contains('straight back')
        (result.outcomeUnknown == true) == unknown

        where:
        label             | reply                                              | reason          | unknown
        'the POST throws' | null                                               | 'HTTP 500'      | true
        'a refusal'       | [success: false, message: 'no such mode']          | 'no such mode'  | false
        'a non-JSON body' | [_unparseable: true, message: 'non-JSON body']     | 'non-JSON body' | true
    }

    def "hub_manage_mode activate needs a mode (#mode) and sends nothing without one"() {
        given:
        enableWrite()
        seedModes()
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        script.toolManageMode([action: 'activate', mode: mode])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('is required')
        !posted

        where:
        mode << [null, '   ']
    }

    def "hub_list_modes returns success:false for a 2xx body that is not a mode list (#body)"() {
        given:
        seedModes()
        hubGet.register('/modes/json') { params -> body }

        when:
        def result = script.toolGetModes()

        then:
        result.success == false
        result.note.contains('retry')

        where:
        body << ['[]', '{"success":false}', '']
    }

    private Map formMap(String name) {
        def field = script.class.getDeclaredField(name)
        field.accessible = true
        field.get(null) as Map
    }

    def "hub_manage_mode #label drops every caller's kept form page of every app and records the drop at the default log level"() {
        given:
        enableWrite()
        seedModes()
        settingsMap.mcpLogLevel = 'error'
        def entries = script.initDebugLogs().entries
        entries.clear()
        formMap('NATIVE_FORM_CONTEXTS').putAll(['a|50': [appId: 50L, page: [name: 'p'], expires: 0L], 'b|77': [appId: 77L, page: [name: 'p'], expires: 0L]])
        formMap('NATIVE_FORM_OVERSIZED')['c|77'] = [appId: 77L, page: 'big', expires: 0L]
        def answer = { if (lost instanceof Exception) throw lost; lost }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> lost == null ? [success: true] : answer() ?: null }
        hubGet.register('/modes/jsonDelete/2') { params -> lost == null ? '{"success":true}' : answer() }

        when:
        def thrown = null
        def result = null
        try { result = script.toolManageMode(args) } catch (RuntimeException failure) { thrown = failure }

        then:
        thrown == null
        result.success == (lost == null)
        (result.outcomeUnknown == true) == (lost != null)
        !(lost instanceof Exception) || result.error == "Mode ${args.action} failed: ${lost.message}".toString()
        lost == null || result.note == "The ${args.action} may or may not have landed: read the modes with hub_list_modes before trying again. See hub_get_tool_guide(section='hub_admin_write_modes').".toString()
        formMap('NATIVE_FORM_CONTEXTS').isEmpty() && formMap('NATIVE_FORM_OVERSIZED').isEmpty()
        entries.any { it.entry.level == 'info' && it.entry.message == "Dropped 2 kept form page(s) of every caller: a change to mode ${mode} may have landed".toString() }

        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }

        where:
        label                          | lost                                              | mode             | args
        'create that landed'           | null                                              | "'Evening'"      | [action: 'create', name: 'Evening']
        'create with no reply'         | new RuntimeException('Read timed out')            | "'Evening'"      | [action: 'create', name: 'Evening']
        'create answered 500'          | new HubHttpException(500)                         | "'Evening'"      | [action: 'create', name: 'Evening']
        'create with an empty reply'   | ''                                                | "'Evening'"      | [action: 'create', name: 'Evening']
        'create with a non-JSON reply' | [_unparseable: true, message: 'non-JSON body']    | "'Evening'"      | [action: 'create', name: 'Evening']
        'rename that landed'           | null                                              | "'Night' (id 2)" | [action: 'rename', mode: 'Night', name: 'Evening']
        'rename by id'                 | null                                              | "'Night' (id 2)" | [action: 'rename', mode: '2', name: 'Evening']
        'rename with no reply'         | new RuntimeException('Read timed out')            | "'Night' (id 2)" | [action: 'rename', mode: 'Night', name: 'Evening']
        'rename with an empty reply'   | ''                                                | "'Night' (id 2)" | [action: 'rename', mode: 'Night', name: 'Evening']
        'delete that landed'           | null                                              | "'Night' (id 2)" | [action: 'delete', mode: 'Night', confirm: true]
        'delete by id'                 | null                                              | "'Night' (id 2)" | [action: 'delete', mode: '2', confirm: true]
        'delete with a failed reply'   | new RuntimeException('relay down')                | "'Night' (id 2)" | [action: 'delete', mode: 'Night', confirm: true]
        'delete with an empty reply'   | ''                                                | "'Night' (id 2)" | [action: 'delete', mode: 'Night', confirm: true]
        'delete with an HTML reply'    | '<html>login</html>'                              | "'Night' (id 2)" | [action: 'delete', mode: 'Night', confirm: true]
    }

    def "a mode #action the hub refuses (HTTP #status) keeps every kept form page and says nothing changed"() {
        given:
        enableWrite()
        seedModes()
        formMap('NATIVE_FORM_CONTEXTS')['a|50'] = [appId: 50L, page: [name: 'p'], expires: 0L]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> if (status) throw new HubHttpException(status); [success: false, message: 'refused by the hub'] }
        hubGet.register('/modes/jsonDelete/2') { params -> if (status) throw new HubHttpException(status); '{"success":false,"message":"refused by the hub"}' }

        when:
        def result = script.toolManageMode(args)

        then:
        result.success == false
        result.error == (status ? "Mode ${action} failed: status code: ${status}, reason phrase: Error".toString() : 'refused by the hub')
        result.note.contains(action == 'delete' ? 'Nothing was deleted' : 'Nothing was changed')
        !result.note.contains('Hub Security')
        !result.containsKey('outcomeUnknown')
        formMap('NATIVE_FORM_CONTEXTS').keySet() == ['a|50'] as Set

        cleanup:
        formMap('NATIVE_FORM_CONTEXTS').clear()

        where:
        [action, status] << [['create', 'rename', 'delete'], [null, 401, 400]].combinations()
        args = [create: [action: 'create', name: 'Evening'], rename: [action: 'rename', mode: 'Night', name: 'Evening'],
                delete: [action: 'delete', mode: 'Night', confirm: true]][action]
    }

    def "hub_manage_mode keeps every kept form page for #action"() {
        given:
        enableWrite()
        seedModes()
        formMap('NATIVE_FORM_CONTEXTS')['a|50'] = [appId: 50L, page: [name: 'p'], expires: 0L]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def thrown = null
        try { script.toolManageMode(args) } catch (Exception refusal) { thrown = refusal }

        then:
        (thrown != null) == refused
        formMap('NATIVE_FORM_CONTEXTS').keySet() == ['a|50'] as Set

        cleanup:
        formMap('NATIVE_FORM_CONTEXTS').clear()

        where:
        action                         | refused | args
        'a create without a name'      | true    | [action: 'create']
        'an activate'                  | false   | [action: 'activate', mode: 'Night']
        'a rename of an unknown mode'  | true    | [action: 'rename', mode: 'Nope', name: 'Evening']
        'a rename without a name'      | true    | [action: 'rename', mode: 'Night']
        'a delete of an unknown mode'  | true    | [action: 'delete', mode: 'Nope', confirm: true]
        'a delete without confirm'     | true    | [action: 'delete', mode: 'Night']
    }

    def "hub_list_modes omits modeManager when the payload lacks the manager keys"() {
        given:
        seedModes()
        hubGet.register('/modes/json') { params -> '{"modes":[{"id":1,"name":"Day"}]}' }   // Map, no manager keys

        when:
        def result = script.toolGetModes()

        then:
        !result.containsKey('modeManager')   // no all-null block when the hub sends no manager keys
    }

    def "hub_set_mode_manager refuses #args before any write"() {
        given:
        enableWrite()
        seedManagers(0, 0)
        hubGet.register('/modes/easyModeManager/json') { params -> '{}' }
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        script.toolSetModeManager(args)

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(reason)
        error.message.contains('Nothing was changed')
        hubGet.calls*.path == (args.conditions ? ['/modes/json', '/modes/easyModeManager/json'] : ['/modes/json'])
        !posted

        where:
        args                                            | reason
        [manager: 'app']                                | "type 'app' is installed"
        [manager: 'legacy']                             | "type 'legacy' is installed"
        [conditions: ['1': [], Day: [], '99': []]]      | 'Day, 99. Use a mode id'
        [manager: 'builtIn', conditions: ['alt-9': []]] | 'alt-9'
    }

    private static final Map SWITCH_ON = [triggerType: 'switch', deviceIds: [110], switches: [110], switchEvent: 'Turns on']

    def "hub_set_mode_manager sends the conditions as given and finds the trigger of each"() {
        given:
        enableWrite()
        seedManagers()
        seedSetters(['1': [0, 1, 3]])
        def sent = null
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent = body; [success: true] }
        def conditions = ['1': [SWITCH_ON,
                                [triggerType: 'timeOfDay', deviceIds: [], timeOfDay: '0905', startTime: null],
                                [triggerType: 'daysOfWeek', deviceIds: [], daysOfWeek: [0, 6]],
                                [triggerType: 'systemMode', deviceIds: [], modes: [1]]], '2': [], 'exitAway': null]

        when:
        def result = script.toolSetModeManager([conditions: conditions])

        then:
        result.keySet() == ['success', 'conditionsUpdated', 'note'] as Set
        result.success == true
        new groovy.json.JsonSlurper().parseText(sent) == conditions
    }

    // Live: the hub answers success, and the mode's setter app then has no checkTriggers_<n> for the condition.
    def "hub_set_mode_manager names the conditions the hub stored but cannot use (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        seedManagers()
        seedSetters(['1': [0], '2': [1], 'alt-2': [], exitAway: null])
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = mcpDriver.parseInner(mcpDriver.callTool('hub_set_mode_manager', [conditions: [
            '1': [SWITCH_ON], '2': [SWITCH_ON + [switches: ['110']], SWITCH_ON, SWITCH_ON + [triggerType: 'timeIsBetween', daysOfWeek: [1, 2]]],
            'alt-2': [SWITCH_ON + [deviceIds: [110, 99, 98]], SWITCH_ON + [switches: [110, 97]]], exitAway: [SWITCH_ON]]]))

        then:
        result.success == false
        result.partial == true
        result.conditionsUpdated == true
        result.error.endsWith('so they never change the mode: 2[0] (switch), 2[2] (timeIsBetween), alt-2[0] (switch, not on the hub: device 99, 98), alt-2[1] (switch, not on the hub: device 97), exitAway[0] (switch).')
        result.conditionsError == result.error
        result.note.contains('hub_admin_write_modes')
        !result.containsKey('outcomeUnknown')

        where:
        useGateways << [true, false]
    }

    def "hub_set_mode_manager says so when the saved conditions cannot be checked: #label"() {
        given:
        enableWrite()
        seedModes()
        seedManagers()
        seedSetters(setters)
        if (failing) hubGet.register(failing) { params -> throw new HubHttpException(500, 'Error', '{"message":"the hub is busy"}') }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': [SWITCH_ON]]])

        then:
        result.success == true
        result.conditionsUpdated == true
        result.outcomeUnknown == true
        !result.containsKey('error')
        result.note.contains("could not be checked (${why})")

        where:
        label                        | setters    | failing                            | why
        'the setter list fails'      | ['1': [0]] | '/installedapp/configure/json/15'  | 'the hub is busy'
        'a setter cannot be read'    | ['1': [0]] | '/installedapp/statusJson/50'      | 'the hub is busy'
        'the mode has no setter'     | ['2': [0]] | null                               | 'no mode setter was found for 1'
        'the mode list fails'        | ['1': [0]] | '/modes/json'                      | "Could not read the hub's mode list (/modes/json): the hub is busy"
    }

    def "hub_set_mode_manager names an unusable condition although the rest could not be checked"() {
        given:
        enableWrite()
        seedManagers()
        seedSetters(['1': [0], '2': []])
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': [SWITCH_ON], '2': [SWITCH_ON], exitAway: [SWITCH_ON]]])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.error.endsWith('so they never change the mode: 2[0] (switch).')
        result.note.contains('no mode setter was found for exitAway')
    }

    def "hub_set_mode_manager checks the conditions with a mode list that can be read only after the save"() {
        given:
        enableWrite()
        seedManagers()
        seedSetters(['1': []])
        hubGet.register('/modes/json') { params -> throw new HubHttpException(500, 'Error', '{"message":"the hub is busy"}') }
        hubGet.register('/modes/easyModeManager/json') { params -> '{"1":[]}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> seedManagers(); [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': [SWITCH_ON]]])

        then:
        result.success == false
        result.error.contains('1[0] (switch)')
        !result.containsKey('outcomeUnknown')
    }

    def "hub_set_mode_manager does not look for a setter of a deleted mode"() {
        given:
        enableWrite()
        seedManagers()
        seedSetters(['1': [0]])
        hubGet.register('/modes/easyModeManager/json') { params -> '{"9":[],"alt-9":[]}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': [SWITCH_ON], '9': [SWITCH_ON], 'alt-9': [SWITCH_ON]]])

        then:
        result.success == true
        !result.containsKey('outcomeUnknown')
    }

    // Live: the setters change only when conditions are sent while builtIn runs, so an erased condition still fired after
    // builtIn was selected again, and one stored under another manager did nothing.
    def "hub_set_mode_manager sends the stored conditions again when it selects builtIn: #label"() {
        given:
        enableWrite()
        boolean selected = false
        hubGet.register('/modes/json') { params ->
            '{"modes":[{"id":1,"name":"Day"}],"currentModeId":1,"selectedModeManager":"' + (selected ? 'builtIn","existingDeviceIds":[110]' : 'none"') +
                ',"modeManagerAppId":0,"legacyModeManagerAppId":0,"easyModeManagerAppId":15}'
        }
        hubGet.register('/modes/setModeManager/builtIn') { params -> selected = true; '{"success":true}' }
        hubGet.register('/modes/easyModeManager/json') { params -> groovy.json.JsonOutput.toJson(stored) }
        seedSetters(['1': triggers])
        def sent = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> assert selected; sent << new groovy.json.JsonSlurper().parseText(body); [success: true] }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn'])

        then:
        sent == [stored]
        result.manager == 'builtIn'
        result.conditionsUpdated == true
        result.success == (error == null)
        result.error?.endsWith(error ?: '') != false
        error || result.note.startsWith('The stored conditions were sent again')

        where:
        label               | stored                                | triggers | error
        'none are stored'   | [:]                                   | []       | null
        'one works'         | ['1': [SWITCH_ON]]                    | [0]      | null
        'a device is gone'  | ['1': [SWITCH_ON + [deviceIds: [9]]]] | []       | '1[0] (switch, not on the hub: device 9).'
    }

    def "hub_set_mode_manager does not select builtIn when the stored conditions cannot be read"() {
        given:
        enableWrite()
        seedManagers(24, 23, 'none')
        hubGet.register('/modes/easyModeManager/json') { params -> throw new RuntimeException('relay down') }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn'])

        then:
        result.success == false
        result.error.contains('relay down')
        result.error.contains('Nothing was changed')
        result.note.contains("send 'conditions' together with manager='builtIn'")
        !hubGet.calls*.path.any { it.startsWith('/modes/setModeManager') }
    }

    def "hub_set_mode_manager says that conditions saved under manager #selected (sent: #manager) do nothing yet"() {
        given:
        enableWrite()
        seedManagers(24, 23, selected)
        if (manager) hubGet.register("/modes/setModeManager/${manager}".toString()) { params -> '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        when:
        def result = script.toolSetModeManager([conditions: ['1': [SWITCH_ON]]] + (manager ? [manager: manager] : [:]))

        then:
        result.success == true
        result.conditionsUpdated == true
        result.note.contains('is not selected, so they do nothing')
        !hubGet.calls*.path.any { it.startsWith('/installedapp/') }

        where:
        selected  | manager
        'none'    | null
        'builtIn' | 'legacy'
    }

    def "hub_set_mode_manager returns the hub's own answer to an unknown manager"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/a+b%2Fc') { params -> '{"success":false,"message":"Invalid mode manager"}' }

        when:
        def result = script.toolSetModeManager([manager: ' a b/c '])

        then:
        result.success == false
        result.error == 'Invalid mode manager'
        !result.containsKey('outcomeUnknown')
    }

    def "hub_set_mode_manager #label a deleted mode's conditions when the hub #stored"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/easyModeManager/json') { params -> body }
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String b, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        String error = null
        try { script.toolSetModeManager([conditions: ['1': [], '9': [], 'alt-9': []]]) } catch (IllegalArgumentException e) { error = e.message }

        then:
        posted == (label == 'accepts')
        error?.contains('9, alt-9') == (posted ? null : true)

        where:
        label     | stored                   | body
        'accepts' | 'still stores them'      | '{"9":[],"alt-9":[]}'
        'refuses' | 'does not store them'    | '{"1":[]}'
    }

    def "hub_set_mode_manager says the stored conditions could not be checked when #label"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/easyModeManager/json') { params -> if (body == null) throw new RuntimeException('relay down'); body }
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String b, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn', conditions: ['1': [], '9': []]])

        then:
        result.success == false
        result.error.contains('key(s) 9 match no current mode')
        result.error.contains(reason)
        result.error.contains('Nothing was changed')
        !posted
        !hubGet.calls*.path.any { it.startsWith('/modes/setModeManager') }

        where:
        label                        | body   | reason
        'the read fails'             | null   | 'relay down'
        'the reply is not an object' | '[]'   | 'did not return an object'
    }

    def "hub_set_mode_manager refuses to switch managers when Mode Manager app #appId is protected"() {
        given:
        enableWrite()
        seedManagers()
        atomicStateMap.protectedAppsPolicy = [ids: [appId]]

        when:
        script.toolSetModeManager([manager: manager])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("App ${appId} is protected: cannot switch Mode Managers, because that enables or disables this app.")
        hubGet.calls*.path == ['/modes/json']

        where:
        manager | appId
        'app'   | '24'
        'app'   | '23'
        'none'  | '24'
    }

    def "hub_set_mode_manager reports an unknown outcome when the conditions write gets #label"() {
        given:
        enableWrite()
        seedManagers()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> if (label == 'no reply') throw new RuntimeException('Read timed out'); reply }

        when:
        def result = script.toolSetModeManager([conditions: ['1': []]])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.error

        where:
        label             | reply
        'no reply'        | null
        'an empty body'   | null
        'a non-JSON page' | [_unparseable: true, message: 'non-JSON body']
    }

    def "hub_set_mode_manager #label goes through"() {
        given:
        enableWrite()
        seedManagers()
        atomicStateMap.protectedAppsPolicy = [ids: [protectedId]]
        hubGet.register("/modes/setModeManager/${manager}") { params -> '{"success":true}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        expect:
        script.toolSetModeManager([manager: manager]).success == true

        where:
        label                                            | manager   | protectedId
        'reselecting the active manager, app protected'  | 'builtIn' | '24'
        'switching managers, an unrelated app protected' | 'app'     | '40'
        'turning the Mode Manager off'                   | 'none'    | '40'
    }

    def "hub_set_mode_manager writes conditions alone while a Mode Manager app is protected"() {
        given:
        enableWrite()
        seedManagers()
        atomicStateMap.protectedAppsPolicy = [ids: ['24']]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> [success: true] }

        expect:
        script.toolSetModeManager([conditions: ['1': []]]).conditionsUpdated == true
    }

    def "hub_set_mode_manager does not write the conditions when the switch may not have landed"() {
        given:
        enableWrite()
        seedManagers()
        hubGet.register('/modes/setModeManager/app') { params -> throw new RuntimeException('Read timed out') }
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        def result = script.toolSetModeManager([manager: 'app', conditions: ['1': []]])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.note.contains('the conditions were not applied')
        !posted
    }

    def "hub_set_mode_manager changes nothing when the mode list cannot be read"() {
        given:
        enableWrite()
        hubGet.register('/modes/json') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolSetModeManager([manager: 'builtIn'])

        then:
        result.success == false
        result.error.contains('Nothing was changed')
        hubGet.calls*.path == ['/modes/json']
    }

    def "hub_set_mode_manager refuses conditions that are not an object (#label) before any request"() {
        given:
        enableWrite()
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        script.toolSetModeManager([manager: 'builtIn', conditions: conditions])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('JSON object')
        hubGet.calls.empty
        !posted

        where:
        label    | conditions
        'list'   | [[type: 'time']]
        'string' | '{"1":[]}'
        'number' | 5
    }

    def "hub_set_mode_manager refuses a conditions value that is not a list of objects (#label) before any request"() {
        given:
        enableWrite()
        def posted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> posted = true; [success: true] }

        when:
        script.toolSetModeManager([conditions: ['1': [], (key): value]])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains("not so for: ${key}. Nothing was changed.")
        hubGet.calls.empty
        !posted

        where:
        label             | key        | value
        'string'          | '2'        | 'x'
        'number'          | 'alt-1'    | 5
        'object'          | 'exitAway' | [type: 'time']
        'list of strings' | '2'        | ['x']
        'list with null'  | '2'        | [null]
    }

    def "hub_set_mode_manager writes conditions alone while the mode list cannot be read"() {
        given:
        enableWrite()
        seedModes()
        hubGet.register('/modes/json') { params -> throw new RuntimeException('status code: 500') }
        hubGet.register('/modes/easyModeManager/json') { params -> '{"1":"x"}' }
        def sent = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> sent << body; [success: true] }

        expect: 'a key for one of the location modes goes through'
        script.toolSetModeManager([conditions: ['1': [], '2': null]]).conditionsUpdated == true
        sent == ['{"1":[],"2":null}']

        when: 'an unknown key is still refused'
        script.toolSetModeManager([conditions: ['99': []]])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('99')
        sent.size() == 1

        when: 'a manager change still needs the mode list'
        def refused = script.toolSetModeManager([manager: 'builtIn', conditions: ['1': []]])

        then:
        refused.success == false
        refused.error.contains('Nothing was changed')
        refused.note.contains("without 'manager'")
        sent.size() == 1
    }

    // ---------- hub_get_hsm_status / hub_set_hsm ----------

    // Live: getLocationEventsSince returns the events of the name it is given, newest first, with date as a Date.
    private static final Date ALERT_DATE = Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", '2026-12-15T02:44:24.573-0500')

    private List recordAlertQuery(List<Map> alerts) {
        def queries = []
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> queries << args; alerts.take(args[2].max) })
        return queries
    }

    def "hub_get_hsm_status returns the status, the rules and the newest alert as the hub words it (#descr)"() {
        given:
        sharedLocation.hsmStatus = 'armedAway'
        // A rule never armed has no armed value.
        stubHsmState([rules: ['28': null, '29': true, '30': false], disabled: ['30']])
        def queries = recordAlertQuery([
            [name: 'hsmAlert', value: 'rule', descriptionText: descr, date: ALERT_DATE],
            [name: 'hsmAlert', value: 'cancel', descriptionText: 'hsmEvent', date: ALERT_DATE - 1]])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.keySet() == ['status', 'monitoring', 'rules', 'activeAlert', 'lastAlert'] as Set
        result.rules == [[id: '28', name: 'Rule 28', armed: false], [id: '29', name: 'Rule 29', armed: true], [id: '30', name: 'Rule 30', armed: false, disabled: true]]
        result.activeAlert == null
        result.status == 'armedAway'
        result.lastAlert.value == 'rule'
        result.lastAlert.date == ALERT_DATE.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
        queries == [['hsmAlert', new Date(0), [max: 1]]]
        result.lastAlert.description == descr

        where:
        descr << ['hsmEvent Door <front> open', "Patio &lt;front&gt; rule<span class='text-hubitat-danger'> ALERT!</span>"]
    }

    // Live: which, alertDevice and alertValue keep the last alert after it ends; childAlerting is true, false or a list.
    def "hub_get_hsm_status reports the active alert: #label"() {
        given:
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState([which: 'Water', alertDevice: 'Sink', alertValue: 'wet'] + state)
        recordAlertQuery([])

        expect:
        script.toolGetHsmStatus().activeAlert == expected

        where:
        label                | state                                                                    | expected
        'none, one is over'  | [childAlerting: []]                                                      | null
        'none, HSM lists an old one' | [childAlerting: true, alertingRules: ['Rule 28']]                | null
        'water'              | [alerting: true]                                                         | [type: 'Water', device: 'Sink', value: 'wet']
        'an alert delay'     | [delayedAlerts: true]                                                    | [type: 'Water', device: 'Sink', value: 'wet', pending: true]
        'a rule'             | [childAlerting: true, alertingRules: ['Rule 28'], alerts: ['28': DOOR]]  | [type: 'Rule', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open']]]
        'a rule HSM forgot'  | [childAlerting: false, alerts: ['28': DOOR]]                             | [type: 'Rule', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open']]]
        'more than HSM lists' | [childAlerting: true, alertingRules: ['Rule 28'], rules: ['28': true, '29': true], alerts: ['28': DOOR, '29': DOOR]] | [type: 'Rule', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open'], [id: '29', name: 'Rule 29', device: 'Door', value: 'open']]]
        'a disabled rule'    | [rules: ['29': true], disabled: ['29'], alerts: ['29': DOOR]]            | [type: 'Rule', rules: [[id: '29', name: 'Rule 29', device: 'Door', value: 'open', disabled: true]]]
        'water and a rule'   | [alerting: true, childAlerting: true, alerts: ['28': DOOR]]              | [type: 'Water', device: 'Sink', value: 'wet', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open']]]
    }

    private static final List DOOR = ['Door', 'open']
    // Live: HSM describes the sensors chosen as text; empty means none.
    private static final Map WATER = [hasWater: 'Water Detectors: Sink\n']
    // Live: the job an exit delay ends with, one per intrusion mode.
    private static final List EXIT_DELAY = [[handler: 'delayArmAwayH', nextRunTime: '2026-12-31T13:26:02+0000', status: 'PENDING']]

    def "hub_get_hsm_status returns when the exit delay ends (#ends)"() {
        given:
        sharedLocation.hsmStatus = 'armingAway'
        stubHsmState([jobs: jobs])
        recordAlertQuery([])

        when:
        def result = script.toolGetHsmStatus()

        then: 'without that job HSM never arms'
        result.exitDelayEnds == ends
        (result.note?.contains("'armingAway', but no exit delay is running, so it will not arm: send disarm first") ?: false) == (ends == null)

        where:
        jobs                                              | ends
        [[handler: 'other', nextRunTime: 'x']] + EXIT_DELAY | '2026-12-31T13:26:02+0000'
        [[handler: 'delayArmHomeH', nextRunTime: 'y']]    | 'y'
        [[handler: 'other', nextRunTime: 'x']]            | null
    }

    // Live, once in 396 reads: the delay ended between the read of HSM's jobs and that of its status.
    def "hub_get_hsm_status leaves out the exit delay once HSM is armed"() {
        given:
        sharedLocation.hsmStatus = 'armedAway'
        stubHsmState([jobs: EXIT_DELAY])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.status == 'armedAway'
        !result.containsKey('exitDelayEnds')
    }

    def "hub_get_hsm_status does not call HSM stuck in the moment its exit delay ends"() {
        given:
        sharedLocation.hsmStatus = 'armingAway'
        stubHsmState()
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> sharedLocation.hsmStatus = 'armedAway' })

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.status == 'armedAway'
        !result.containsKey('note')
    }

    // Live: HSM subscribes to a sensor only while it monitors it, and to its arm button and cancel switch at all times.
    def "hub_get_hsm_status returns what HSM monitors: #label"() {
        given:
        sharedLocation.hsmStatus = status
        stubHsmState(WATER + [hasSmoke: smoke, subs: subs])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.monitoring == monitoring
        result.note == note

        where:
        label                 | status        | smoke      | subs                                     | monitoring                   | note
        'water and a door'    | 'armedAway'   | ''         | ['water.wet', 'water.wet', 'contact.open'] | ['water.wet', 'contact.open'] | null
        'nothing'             | 'allDisarmed' | ' Kitchen' | []                                       | []                           | 'HSM is not monitoring smoke or water now: send disarm to turn that back on.'
        'water off, disarmed' | 'disarmed'    | ''         | []                                       | []                           | 'HSM is not monitoring water now: send disarmAll and then disarm (disarm alone does not help) to turn that back on.'
        'carbon monoxide'     | 'disarmed'    | ' Kitchen' | ['carbonMonoxide.detected', 'water.wet'] | ['carbonMonoxide.detected', 'water.wet'] | null
        'smoke only'          | 'disarmed'    | ' Kitchen' | ['smoke.detected']                       | ['smoke.detected']           | 'HSM is not monitoring water now: send disarmAll and then disarm (disarm alone does not help) to turn that back on.'
    }

    def "hub_get_hsm_status says that a disabled HSM app ignores commands while its rules still alert"() {
        given:
        sharedLocation.hsmStatus = 'armedAway'
        stubHsmState(WATER + [subs: ['contact.open'], disabled: ['27']])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.status == 'armedAway'
        result.disabled == true
        result.monitoring == []
        result.note.startsWith('The HSM app is disabled')
        result.note.contains('Armed HSM rules still alert')
        result.note.contains('hub_set_app_disabled(appId: 27, disabled: false)')
        !result.note.contains('not monitoring')
    }

    // Live: such a rule has an empty state, no label, and is not in HSMruleList.
    def "hub_get_hsm_status lists a rule that was created but never opened"() {
        given:
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState([rules: ['28': true, '31': null]])

        expect:
        script.toolGetHsmStatus().rules == [[id: '28', name: 'Rule 28', armed: true], [id: '31', name: 'HSM Rule', armed: false]]
    }

    def "hub_get_hsm_status still returns the rules when HSM's own state cannot be read: #why (a rule alerts: #alerts)"() {
        given:
        sharedLocation.hsmStatus = 'armingAway'
        stubHsmState([alerts: alerts])
        hubGet.register('/installedapp/statusJson/27') { params -> if (body == null) throw new HubHttpException(500, 'Error', '{"message":"the state is busy"}'); body }
        recordAlertQuery([])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.keySet() == (['status', 'stateError', 'rules', 'lastAlert'] + (alerts ? ['activeAlert'] : [])) as Set
        result.stateError.contains(why)
        result.rules == [[id: '28', name: 'Rule 28', armed: false]]
        result.activeAlert == (alerts ? [type: 'Rule', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open']]] : null)

        where:
        body              | why                 | alerts
        null              | 'the state is busy' | [:]
        null              | 'the state is busy' | ['28': DOOR]
        '{"appState":[]}' | 'no state'          | [:]
    }

    // Live: the state is empty for a moment while HSM is saving it.
    def "hub_get_hsm_status reads HSM's state again when it is empty"() {
        given:
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState()
        int reads = 0
        hubGet.register('/installedapp/statusJson/27') { params -> ++reads < 3 ? '{"appState":[]}' : hsmState([alerting: true, which: 'Water']) }

        when:
        def result = script.toolGetHsmStatus()

        then:
        !result.containsKey('stateError')
        result.activeAlert.type == 'Water'
    }

    def "hub_get_hsm_status says so when the hub lists no HSM app"() {
        given:
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState()
        script.metaClass.getInstalledAppIds = { String namespace, String name, x -> [] }

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.keySet() == ['status', 'stateError', 'lastAlert'] as Set
        result.stateError.contains('the hub lists no HSM app')
    }

    def "hub_get_hsm_status hides a credential in the alert description"() {
        given:
        sharedLocation.hsmStatus = 'armedAway'
        recordAlertQuery([[name: 'hsmAlert', value: 'rule', descriptionText: 'http://cam.local/snap?password=hunter2', date: ALERT_DATE]])

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.lastAlert.value == 'rule'
        result.lastAlert.description.startsWith('http://cam.local/snap?password=')
        !result.lastAlert.description.contains('hunter2')
    }

    def "hub_get_hsm_status still returns the status when the event history is #label"() {
        given:
        sharedLocation.hsmStatus = 'disarmed'
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> if (failed) throw new IllegalStateException('the events are busy'); alerts })

        when:
        def result = script.toolGetHsmStatus()

        then:
        result.status == 'disarmed'
        result.lastAlert == null
        result.containsKey('lastAlert') != failed
        (result.lastAlertError != null) == failed
        !failed || result.lastAlertError.contains('the events are busy')

        where:
        label        | alerts | failed
        'empty'      | []     | false
        'null'       | null   | false
        'unreadable' | null   | true
    }

    def "hub_get_hsm_status says HSM is not set up when it reports no status"() {
        when:
        def result = script.toolGetHsmStatus()

        then:
        result.status == null
        result.note.contains('Hubitat Safety Monitor')
        hubGet.calls.empty
    }

    def "hub_get_hsm_status via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState([rules: ['28': true], childAlerting: true, alertingRules: ['Rule 28'], alerts: ['28': DOOR]])
        recordAlertQuery([[name: 'hsmAlert', value: 'rule', descriptionText: 'x', date: ALERT_DATE]])

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_get_hsm_status', [:]))

        then:
        inner.status == 'disarmed'
        inner.lastAlert.value == 'rule'
        inner.rules == [[id: '28', name: 'Rule 28', armed: true]]
        inner.activeAlert == [type: 'Rule', rules: [[id: '28', name: 'Rule 28', device: 'Door', value: 'open']]]

        where:
        useGateways << [true, false]
    }

    // Live: the Integrated Mode Manager has one setter app per key. Its triggers are named checkTriggers_<place in the list>,
    // device ones as subscriptions and timed ones as jobs, and either list is null when empty.
    private void seedSetters(Map<String, List<Integer>> triggers) {
        def ids = [:]
        triggers.keySet().eachWithIndex { key, i -> ids[key] = 50 + i }
        hubGet.register('/installedapp/configure/json/15') { params -> groovy.json.JsonOutput.toJson([childApps: ids.values().collect { [id: it] }]) }
        ids.each { key, id ->
            def named = triggers[key]?.collect { [handler: "checkTriggers_${it}".toString()] }
            hubGet.register("/installedapp/statusJson/${id}".toString()) { params ->
                groovy.json.JsonOutput.toJson([appState: [[name: 'modeId', value: key.isInteger() ? key as int : key]],
                    eventSubscriptions: named?.take(1), scheduledJobs: named?.drop(1) ?: null])
            }
        }
    }

    private void seedManagers(int appId = 24, int legacyAppId = 23, String selected = 'builtIn') {
        hubGet.register('/modes/json') { params ->
            '{"modes":[{"id":1,"name":"Day"},{"id":2,"name":"Night"}],"currentModeId":1,"selectedModeManager":"' + selected + '",' + (selected == 'builtIn' ? '"existingDeviceIds":[110,111],' : '') +
                '"modeManagerAppId":' + appId + ',"legacyModeManagerAppId":' + legacyAppId + ',"easyModeManagerAppId":15}'
        }
        hubGet.register('/modes/easyModeManager/json') { params -> '{}' }
    }

    private List<Map> recordHsmEvents(Closure<String> statusAfter) {
        def events = []
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event ->
            events << event
            def next = statusAfter.call(event.value)
            if (next != null) sharedLocation.hsmStatus = next
        })
        return events
    }

    def "hub_set_hsm sends nothing and fails when HSM is not set up"() {
        given:
        enableWrite()
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        result.success == false
        result.error.contains('nothing was sent')
        result.note.contains('Hubitat Safety Monitor')
        events.empty
    }

    def "hub_set_hsm #cmd from #before reaches #after"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = before
        stubHsmState([rules: [:], jobs: after.startsWith('arming') ? EXIT_DELAY : null])
        def events = recordHsmEvents { after }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events == [[name: 'hsmSetArm', value: cmd]]
        !result.containsKey('outcomeUnknown')
        result.subMap(['success', 'armCommand', 'previousStatus', 'status']) == [success: true, armCommand: cmd, previousStatus: before, status: after]
        (result.note?.contains('not armed yet') ?: false) == after.startsWith('arming')

        where:
        cmd         | before        | after
        'armAway'   | 'disarmed'    | 'armingAway'
        'armHome'   | 'disarmed'    | 'armedHome'
        'armNight'  | 'armedHome'   | 'armedNight'
        'disarm'    | 'armedAway'   | 'disarmed'
        'disarm'    | 'allDisarmed' | 'disarmed'
        'disarmAll' | 'armedAway'   | 'allDisarmed'
        'disarmAll' | 'disarmed'    | 'allDisarmed'
    }

    def "hub_set_hsm polls the status until HSM applies the command"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        def events = recordHsmEvents { null }
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> if (++pauses == 3) sharedLocation.hsmStatus = 'armedAway' })

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        events.size() == 1
        pauses == 3
        result.success == true
        result.status == 'armedAway'
    }

    def "hub_set_hsm #cmd is judged by a status that shows during the last read"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> pauses++ })
        stubHsmReads { ->
            if (pauses == tries) sharedLocation.hsmStatus = target
            if (unread) throw new RuntimeException('relay down')
            [state: [hasAway: 'x', rulesArmed: false]]
        }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        result.success == true
        result.status == target
        !result.error
        (result.outcomeUnknown == true) == unread

        where:
        cmd          | tries | target        | unread
        'armAway'    | 8     | 'armedAway'   | false
        'disarmAll'  | 16    | 'allDisarmed' | false
        'disarmAll'  | 16    | 'allDisarmed' | true
    }

    def "hub_set_hsm waits past a status on the way to the target"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armedHome'
        stubHsmState([jobs: EXIT_DELAY])
        recordHsmEvents { 'disarmed' }
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> if (++pauses == 2) sharedLocation.hsmStatus = 'armingAway' })

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        result.success == true
        result.status == 'armingAway'
        !result.containsKey('outcomeUnknown')
    }

    def "hub_set_hsm fails with the status seen when HSM does not reach the target"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEvents { null }
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> pauses++ })

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        pauses == 8
        result.success == false
        result.status == 'disarmed'
        result.error.contains("'disarmed'")
        result.note.contains('hub_get_hsm_status')
        result.outcomeUnknown == true
    }

    private static Map hsmEvent(String name, String value, String text, long at = 1234567890000L) {
        return [name: name, value: value, descriptionText: text, date: new Date(at)]
    }

    // Live: data is JSON text with the rule's app id; the text is the rule's name, or "null" for one never opened, and its status.
    private static Map ruleEvent(String id, boolean armed, long at = 1234567890000L) {
        String name = id == '31' ? 'null' : "Rule ${id}"
        return hsmEvent('hsmRules', armed ? 'armedRule' : 'disarmedRule', "${name}<span class='x'> ${armed ? 'Armed' : 'Disarmed'}</span>", at) +
            [data: '{"device":"","value":"","appId":"' + id + '"}']
    }

    // HSM applies a command to its state a few polls after the event. Live: it logs an hsmRules event for each rule it
    // arms or disarms, and then an hsmSetArm event with the text hsmEvent.
    private List<Map> recordHsmEventsWithState(Map before, Map after, String statusAfter = null, int delay = 3) {
        def events = []
        def log = []
        int pauses = 0
        Map state = before
        stubHsmReads { state }
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> log.findAll { it.name == args[0] }.reverse() })
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event -> events << event })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            if (++pauses == delay && events) {
                def was = state.rules ?: ['28': false]
                state.putAll(after)
                def moved = (after.rules ?: [:]).findAll { id, armed -> armed != null && armed != was[id] }
                moved.each { id, armed -> log << ruleEvent(id, armed) }
                if (moved) log << hsmEvent('hsmSetArm', moved.values().any { it } ? 'armRules' : 'disarmRules', 'hsmEvent')
                if (statusAfter) sharedLocation.hsmStatus = statusAfter
            }
        })
        return events
    }

    def "hub_set_hsm #cmd from #status is confirmed by HSM's own state: #label"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = status
        Map state = [:] + before
        def events = recordHsmEventsWithState(state, after, statusAfter)

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events == [[name: 'hsmSetArm', value: cmd]]
        result.success == true
        result.status == (statusAfter ?: status)
        !result.containsKey('outcomeUnknown')
        !result.containsKey('activeAlert')
        after.every { k, v -> state[k] == v }
        result.partial == partial
        (note == null && result.note == null) || result.note.contains(note)

        where:
        cmd            | status        | before                                              | after                                    | statusAfter   | partial | note                 | label
        'disarm'       | 'disarmed'    | [alerting: true, rules: ['28': true]]               | [alerting: false]                        | null          | null    | null                 | 'ends an alert'
        'disarm'       | 'disarmed'    | [rules: ['28': true], alerts: ['28': DOOR]]         | [alerts: [:]]                            | null          | null    | null                 | 'ends a rule alert'
        'disarm'       | 'disarmed'    | [rules: ['28': false]]                              | [rules: ['28': true]]                    | null          | null    | 'Send disarmRules'   | 'arms the rules'
        'disarm'       | 'disarmed'    | [rules: ['28': true, '29': null]]                   | [:]                                      | null          | null    | null                 | 'one rule is armed'
        'disarm'       | 'disarmed'    | [rules: ['28': false], rulesArmed: true]            | [:]                                      | null          | null    | 'No HSM rule is armed. Send armRules' | 'HSM leaves its rules alone'
        'disarm'       | 'disarmed'    | [rules: ['28': false], hasCustom: '']               | [:]                                      | null          | null    | 'No HSM rule is armed. Send armRules' | 'HSM has not listed its rules'
        'disarm'       | 'disarmed'    | [rules: [:]]                                        | [:]                                      | null          | null    | null                 | 'no rules'
        'disarm'       | 'allDisarmed' | WATER + [rules: [:]]                                | [subs: ['water.wet']]                    | 'disarmed'    | null    | null                 | 'restores water'
        'disarm'       | 'armedAway'   | WATER + [rules: [:]]                                | [:]                                      | 'disarmed'    | true    | 'send disarmAll and then disarm' | 'leaves water off'
        'disarmAll'    | 'allDisarmed' | [rules: ['28': true]]                               | [rules: ['28': false]]                   | null          | null    | null                 | 'rules armed since'
        'disarmAll'    | 'disarmed'    | [rules: ['28': true]]                               | [rules: ['28': false]]                   | 'allDisarmed' | null    | null                 | 'from disarmed'
        'disarmAll'    | 'disarmed'    | WATER + [rules: ['28': null], subs: ['water.wet']]  | [subs: []]                               | 'allDisarmed' | null    | 'send disarm to turn that back on' | 'never used'
        'armRules'     | 'disarmed'    | [rules: ['28': null]]                               | [rules: ['28': true]]                    | null          | null    | null                 | 'never used'
        'armRules'     | 'disarmed'    | [rules: ['28': true, '29': null]]                   | [rules: ['28': true, '29': true]]        | null          | null    | null                 | 'one was armed'
        'armRules'     | 'disarmed'    | [rules: ['28': true]]                               | [:]                                      | null          | null    | null                 | 'all were armed'
        'armRules'     | 'disarmed'    | [rules: ['28': null, '29': null], disabled: ['29']] | [rules: ['28': true, '29': null]]        | null          | null    | 'did not change: Rule 29' | 'one is disabled'
        'armRules'     | 'disarmed'    | [rules: [:]]                                        | [:]                                      | null          | null    | 'HSM has no rules'   | 'no rules'
        'armAll'       | 'allDisarmed' | WATER + [rules: ['28': false]]                      | [rules: ['28': true]]                    | null          | true    | 'not monitoring water' | 'water stays off'
        'armAll'       | 'disarmed'    | [rules: ['28': false]]                              | [rules: ['28': true]]                    | null          | null    | null                 | 'none was armed'
        'armAll'       | 'allDisarmed' | [rules: ['28': false]]                              | [rules: ['28': true]]                    | null          | null    | null                 | 'no smoke or water sensors'
        'armAll'       | 'allDisarmed' | WATER + [rules: [:]]                                | [:]                                      | null          | true    | 'HSM has no rules'   | 'no rules, water stays off'
        'disarmRules'  | 'armedAway'   | [rules: ['28': true, '29': true]]                   | [rules: ['28': false, '29': false]]      | null          | null    | null                 | 'rules were armed'
        'disarmRules'  | 'disarmed'    | [rules: ['28': true, '29': true], disabled: ['29']] | [rules: ['28': false, '29': true]]       | null          | null    | 'does not disarm a disabled rule' | 'one is disabled'
        'cancelAlerts' | 'armedAway'   | [alerting: true]                                    | [alerting: false]                        | null          | null    | null                 | 'an alert'
        'cancelAlerts' | 'armingAway'  | [alerting: true, which: 'Water']                    | [alerting: false]                        | null          | null    | 'send disarm first'  | 'an alert while HSM was stuck before'
        'cancelAlerts' | 'armedAway'   | [delayedAlerts: true]                               | [delayedAlerts: false]                   | null          | null    | null                 | 'an alert delay'
        'cancelAlerts' | 'armedAway'   | [alerts: ['28': DOOR]]                              | [alerts: [:]]                            | null          | null    | null                 | 'a rule alert'
    }

    // Live: HSM skips its alerting rules once it no longer has any on record, such as after one rule's own Cancel Alerts.
    // Each rule ends its alert on a cancelRule event with its own id, and stays armed.
    def "hub_set_hsm #cmd cancels on its own a rule alert that HSM skips"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        Map state = [rules: ['28': true, '29': true], alerts: ['29': DOOR]]
        stubHsmReads { state }
        def events = []
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event -> events << event; if (event.name == 'cancelRule' && works) state.alerts = [:] })

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events == [[name: 'hsmSetArm', value: cmd], [name: 'cancelRule', value: '29']]
        result.success == works
        result.outcomeUnknown == (works ? null : true)
        result.containsKey('activeAlert') != works
        result.note.contains('each was cancelled on its own: Rule 29.')
        works || result.error.contains('an alert is still active')

        where:
        cmd            | works
        'cancelAlerts' | true
        'disarm'       | true
        'cancelAlerts' | false
    }

    def "hub_set_hsm cancelAlerts names the disabled HSM rule that keeps alerting"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        def events = recordHsmEventsWithState([rules: ['28': true, '29': true], alerts: ['29': DOOR], disabled: ['29']], [:])

        when:
        def result = script.toolSetHsm([armCommand: 'cancelAlerts'])

        then:
        events*.name == ['hsmSetArm']
        result.success == false
        !result.containsKey('outcomeUnknown')
        result.error == 'cancelAlerts did not end the alert of these HSM rules, because they are disabled: Rule 29.'
        result.activeAlert.rules*.name == ['Rule 29']
        result.note.contains('Enable them with hub_set_app_disabled')
    }

    // Live: HSM arms its rules on armAll only when it has none on record as armed, and logs no rule event then.
    def "hub_set_hsm #cmd points to #instead when HSM leaves its rules alone"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEventsWithState([rules: rules, rulesArmed: record] + listed, [:], cmd == 'disarmAll' ? 'allDisarmed' : null)

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        result.success == false
        !result.containsKey('outcomeUnknown')
        !result.containsKey('partial')
        result.error == error
        result.note.contains("Send ${instead} to")

        where:
        cmd         | rules                      | record | listed          | instead       | error
        'armAll'    | ['28': true, '29': false]  | true   | [:]             | 'armRules'    | 'HSM left these rules disarmed after armAll: Rule 29.'
        'disarmAll' | ['28': true, '29': true]   | false  | [:]             | 'disarmRules' | 'HSM left these rules armed after disarmAll: Rule 28, Rule 29.'
        'armAll'    | ['28': false, '29': false] | false  | [hasCustom: ''] | 'armRules'    | 'HSM left these rules disarmed after armAll: Rule 28, Rule 29.'
        'disarmAll' | ['28': true, '29': true]   | true   | [hasCustom: ''] | 'disarmRules' | 'HSM left these rules armed after disarmAll: Rule 28, Rule 29.'
    }

    def "hub_set_hsm reports the rules HSM armed or disarmed and waits until HSM is done with them"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        Map state = [rules: ['28': true, '31': true]]
        stubHsmReads { state }
        // The hub cuts by the whole second, so the end of an earlier command comes back too.
        def log = [ruleEvent('28', true, 1234567889999L), hsmEvent('hsmSetArm', 'armRules', 'hsmEvent', 1234567889999L),
                   hsmEvent('hsmSetArm', 'disarmRules', null)]
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> log.findAll { it.name == args[0] }.reverse() })
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event -> state.rules = ['28': false, '31': false] })
        // Longer in all than one round of polls: each rule event starts the wait again.
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            if (++pauses == 14) log << ruleEvent('28', false)
            if (pauses == 28) log << ruleEvent('31', false)
            if (pauses == 42) log << hsmEvent('hsmSetArm', 'disarmRules', 'hsmEvent')
        })

        when:
        def result = script.toolSetHsm([armCommand: 'disarmRules'])

        then:
        pauses == 42
        result.success == true
        result.rulesDisarmed == ['Rule 28', 'HSM Rule']
        !result.containsKey('rulesArmed')
    }

    def "hub_set_hsm gives a rule's id when the rules can no longer be read for its name"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState([rules: ['28': true]])
        def log = []
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> log.findAll { it.name == args[0] } })
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event -> log << ruleEvent('28', false) })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> script.metaClass.getChildAppsByParentId = { Long id -> throw new IllegalStateException('the hub is busy') } })

        when:
        def result = script.toolSetHsm([armCommand: 'disarmRules'])

        then:
        result.success == true
        result.outcomeUnknown == true
        result.rulesDisarmed == ['28']
    }

    def "hub_set_hsm #cmd goes by the rules' own state when HSM's events cannot be read"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEventsWithState([rules: ['28': cmd == 'disarmRules']], [rules: ['28': cmd == 'armRules']])
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> throw new IllegalStateException('the events are busy') })

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        result.success == true
        !result.containsKey('outcomeUnknown')
        result.note.contains("rule events could not be read (the events are busy)")

        where:
        cmd << ['armRules', 'disarmRules']
    }

    // Live: cancelAlerts also stops a running exit delay, and the status then stays armingAway for good.
    def "hub_set_hsm #cmd fails when HSM is left without its exit delay (HSM was #before)"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = before
        Map state = [rules: [:], jobs: before == 'armingAway' ? EXIT_DELAY : null]
        def events = recordHsmEventsWithState(state, [jobs: null], 'armingAway')

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.size() == 1
        result.success == false
        !result.containsKey('outcomeUnknown')
        !result.containsKey('exitDelayEnds')
        result.error == "HSM reports 'armingAway' after ${cmd}, but no exit delay is running, so it will not arm."
        result.note.contains('send disarm first')

        where:
        cmd            | before
        'cancelAlerts' | 'armingAway'
        'armAway'      | 'disarmed'
    }

    def "hub_set_hsm armAway sends nothing when HSM is stuck in armingAway"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armingAway'
        stubHsmState()
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        events.empty
        result.success == false
        result.error.contains("stuck in 'armingAway'")
        result.note.contains('send disarm first')
    }

    def "hub_set_hsm disarmRules works while HSM is stuck in armingAway, and says so"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armingAway'
        recordHsmEventsWithState([rules: ['28': true]], [rules: ['28': false]])

        when:
        def result = script.toolSetHsm([armCommand: 'disarmRules'])

        then:
        result.success == true
        result.note.contains('send disarm first')
        !result.note.contains('is in its exit delay')
    }

    def "hub_set_hsm #cmd sends nothing to a disabled HSM app"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armedAway'
        stubHsmState([disabled: ['27']])
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.empty
        result.success == false
        result.disabled == true
        result.error == "The HSM app is disabled, so it would ignore ${cmd}. Nothing was sent."
        result.note.contains('hub_set_app_disabled(appId: 27, disabled: false)')

        where:
        cmd << ['armAway', 'disarm']
    }

    def "hub_set_hsm armAway returns when the exit delay ends (HSM was #before, readable=#readable)"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = before
        stubHsmState([jobs: EXIT_DELAY])
        def events = recordHsmEvents {
            if (!readable) hubGet.register('/installedapp/statusJson/27') { params -> throw new HubHttpException(500, 'Error', '{"message":"busy"}') }
            'armingAway'
        }

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        events.size() == (before == 'disarmed' ? 1 : 0)
        result.success == true
        result.status == 'armingAway'
        result.exitDelayEnds == (readable ? '2026-12-31T13:26:02+0000' : null)
        result.containsKey('exitDelayEnds') == readable
        result.outcomeUnknown == (readable ? null : true)
        result.note.contains(readable ? 'not armed yet' : 'whether its exit delay is running is not confirmed')

        where:
        before       | readable
        'disarmed'   | true
        'disarmed'   | false
        'armingAway' | true
    }

    def "hub_set_hsm #cmd fails when HSM's state never shows it"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = status
        def events = recordHsmEventsWithState(before, [:])

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.size() == 1
        result.success == false
        result.outcomeUnknown == true
        result.error.contains(error)
        result.activeAlert?.type == alert
        !result.containsKey('partial')

        where:
        cmd            | status        | before                                  | error                      | alert
        'disarm'       | 'disarmed'    | [alerting: true, which: 'Water']        | 'an alert is still active' | 'Water'
        'cancelAlerts' | 'disarmed'    | [alerting: true, which: 'Water']        | 'an alert is still active' | 'Water'
        'armRules'     | 'disarmed'    | [rules: ['28': true, '29': null]]       | 'HSM rules not armed: Rule 29.' | null
        'disarmRules'  | 'disarmed'    | [rules: ['28': true]]                   | 'HSM rules still armed: Rule 28.' | null
        'disarmRules'  | 'disarmed'    | [rules: ['28': true], alerting: true, which: 'Water'] | 'HSM rules still armed: Rule 28.' | 'Water'
        'disarm'       | 'allDisarmed' | [:]                                     | "not disarmed"             | null
    }

    def "hub_set_hsm #cmd reaches its status but is not confirmed when HSM's state cannot be read"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armedAway'
        stubHsmState()
        hubGet.register('/installedapp/statusJson/27') { params -> throw new HubHttpException(500, 'Error', '{"message":"the state is busy"}') }
        recordHsmEvents { status }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        result.success == true
        result.status == status
        result.outcomeUnknown == true
        result.note.contains("HSM reports '${status}'")

        where:
        cmd         | status
        'disarm'    | 'disarmed'
        'disarmAll' | 'allDisarmed'
    }

    // An alert that is not a new refusal does not explain why the arm command did not land.
    def "hub_set_hsm does not blame #label for an arm command that did not land"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        Map alert = [alerting: true, which: which, alertDevice: 'Sink', alertValue: 'wet']
        recordHsmEventsWithState(earlier ? alert : [:], alert)
        def queries = recordAlertQuery(alerts)

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.error.startsWith("HSM reports 'disarmed' after armAway")
        result.activeAlert.type == which
        queries == [['hsmAlert', new Date(1234567890000L), [max: 200]]]

        where:
        label                | which    | earlier | alerts
        'a new water alert'  | 'Water'  | false   | [hsmEvent('hsmAlert', 'water', null)]
        'an old refusal'     | 'Arming' | true    | [hsmEvent('hsmAlert', 'arming', null, 1234567889999L)]
        'an earlier refusal' | 'Arming' | true    | []
    }

    def "hub_set_hsm #cmd is not confirmed when #label cannot be read"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState([rules: ['28': true]])
        if (label == 'the HSM app') script.metaClass.getChildAppsByParentId = { Long id -> throw new IllegalStateException('the state is busy') }
        else hubGet.register('/installedapp/statusJson/27') { params -> throw new HubHttpException(500, 'Error', '{"message":"the state is busy"}') }
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events == [[name: 'hsmSetArm', value: cmd]]
        result.success == true
        result.outcomeUnknown == true
        result.note.contains('could not be read (the state is busy), so an alert may still be active')
        result.note.contains('its rules are not confirmed') == (label == 'the HSM app')

        where:
        [cmd, label] << [['armAll', 'armRules', 'cancelAlerts', 'disarm'], ['the HSM app', "HSM's own state"]].combinations()
    }

    // Live: with Arming Alerts set up, a refused arm command is an active alert of type Arming.
    def "hub_set_hsm gives HSM's reason when it refuses to arm (#label)"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEventsWithState(before, [alerting: true, which: which, alertDevice: 'Front Door', alertValue: 'open'])
        recordAlertQuery([hsmEvent('hsmAlert', 'arming', null)])

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        result.success == false
        result.error == "HSM refused armAway: ${reason}."
        result.activeAlert == [type: which, device: 'Front Door', value: 'open']
        result.note.contains('cancelAlerts')
        !result.containsKey('outcomeUnknown')

        where:
        label                 | which    | reason               | before
        'first time'          | 'Arming' | 'Front Door is open' | [:]
        'again'               | 'Arming' | 'Front Door is open' | [alerting: true, which: 'Arming', alertDevice: 'Front Door', alertValue: 'open']
        'a newer other alert' | 'Water'  | 'a sensor is open'   | [:]
    }

    def "hub_set_hsm says so when the alert history cannot show whether HSM refused to arm"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEventsWithState([:], [:])
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> throw new IllegalStateException('the events are busy') })

        when:
        def result = script.toolSetHsm([armCommand: 'armAway'])

        then:
        result.success == false
        result.outcomeUnknown == true
        result.note.contains('the events are busy')
    }

    def "hub_set_hsm #cmd when HSM is already #status sends nothing"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = status
        stubHsmState([jobs: EXIT_DELAY])
        if (!readable) script.metaClass.getInstalledAppIds = { String namespace, String name, x -> [] }
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.empty
        result.success == true
        result.status == status
        result.outcomeUnknown == (readable ? null : true)
        result.note.contains('could not be read (the hub lists no HSM app)') != readable
        result.note.contains('nothing was sent')
        result.note.contains('not armed yet') == status.startsWith('arming')

        where:
        cmd        | status       | readable
        'armAway'  | 'armingAway' | true
        'armNight' | 'armedNight' | true
        'armNight' | 'armedNight' | false
    }

    def "hub_set_hsm #cmd with protected app #protectedId is #label"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        atomicStateMap.protectedAppsPolicy = [ids: [protectedId]]
        stubHsmState()
        def events = recordHsmEvents { cmd == 'disarm' ? 'disarmed' : 'armedAway' }

        when:
        String error = null
        try { script.toolSetHsm([armCommand: cmd]) } catch (IllegalArgumentException e) { error = e.message }

        then:
        (error?.contains("App ${protectedId} is protected: cannot send ${cmd} to HSM${protectedId == '28' ? ', which acts on this HSM rule' : '.'}") ?: false) == refused
        events.empty == refused

        where:
        cmd            | protectedId | refused
        'armAway'      | '27'        | true
        'armRules'     | '27'        | true
        'cancelAlerts' | '28'        | true
        'disarmAll'    | '28'        | true
        'disarm'       | '28'        | true
        'armAway'      | '28'        | false
        'armHome'      | '28'        | false
        'armNight'     | '28'        | false
        'disarm'       | '40'        | false
        'armAway'      | '40'        | false
        label = refused ? 'refused' : 'sent'
    }

    def "hub_set_hsm sends nothing when Protected apps cannot be checked: #why"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        atomicStateMap.protectedAppsPolicy = [ids: ['27']]
        stubHsmState()
        if (listed) script.metaClass.getChildAppsByParentId = { Long id -> throw new IllegalStateException('the app list is busy') }
        else script.metaClass.getInstalledAppIds = { String namespace, String name, x -> [] }
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: 'disarm'])

        then:
        result.success == false
        result.error.contains('Nothing was sent')
        result.error.contains(why)
        !result.containsKey('outcomeUnknown')
        events.empty

        where:
        listed | why
        true   | 'the app list is busy'
        false  | 'the hub lists no HSM app'
    }

    def "hub_set_hsm #cmd is refused when HSM has no sensors chosen for it (protected app #protectedId)"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'allDisarmed'
        if (protectedId) atomicStateMap.protectedAppsPolicy = [ids: [protectedId]]
        stubHsmState()
        hubGet.register('/installedapp/statusJson/27') { params -> hsmState((key): '') }
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.empty
        result.success == false
        result.previousStatus == 'allDisarmed'
        result.status == 'allDisarmed'
        result.error.contains("Intrusion-${key - 'has'}")
        result.error.contains('Nothing was sent')
        result.note.contains('choose its sensors')
        !result.containsKey('outcomeUnknown')

        where:
        cmd        | key        | protectedId
        'armAway'  | 'hasAway'  | null
        'armHome'  | 'hasHome'  | null
        'armNight' | 'hasNight' | null
        'armAway'  | 'hasAway'  | '40'
    }

    def "hub_set_hsm #cmd is sent when only other modes have no sensors"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = before
        stubHsmState(empty)
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events == [[name: 'hsmSetArm', value: cmd]]
        !result.error.contains('sensors')

        where:
        cmd        | before      | empty
        'armNight' | 'disarmed'  | [hasAway: '', hasHome: '']
        'disarm'   | 'armedAway' | [hasAway: '', hasHome: '', hasNight: '']
    }

    def "hub_set_hsm sends the arm command and says so when it ignores it and #label"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        stubHsmState()
        if (label == 'HSM is not found') script.metaClass.getInstalledAppIds = { String namespace, String name, x -> [] }
        hubGet.register('/installedapp/statusJson/27') { params -> if (state == null) throw new HubHttpException(500, 'Error', '{"message":"the state is busy"}'); state }
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: 'armHome'])

        then:
        events == [[name: 'hsmSetArm', value: 'armHome']]
        result.success == false
        result.outcomeUnknown == true
        result.note.contains("could not be checked (${why})")

        where:
        label                      | state               | why
        'its state cannot be read' | null                | 'the state is busy'
        'its state lacks the mode' | hsmState([hasHome: null]) | 'its state has no hasHome value'
        'its state has no list'    | '{}'                | 'the hub returned no state for app 27'
        'HSM is not found'         | null                | 'the hub lists no HSM app'
    }

    // Live: HSM's appState rows; the text lists the mode's sensors, and is empty when none are chosen. hasCustom lists
    // the rules in the same way, and is empty until HSM's own page was opened after they were created.
    // rules (id to armed, null when never armed), disabled (HSM is 27) and alerts (id to sensor and value) describe the
    // apps instead; jobs are HSM's scheduled jobs, null when there are none, and subs the names of its device subscriptions.
    private static String hsmState(Map changed) {
        def rows = [hasAway: '   Contact sensors: Door\n', hasHome: '   Contact sensors: Door\n', hasNight: '   Contact sensors: Door\n',
                    hasSmoke: '', hasWater: '', hasCustom: (changed.rules == null ? ['28': false] : changed.rules).collect { k, v -> "Rule ${k}<span class='x'> ${v ? 'Armed' : 'Disarmed'}</span>\n" }.join(''),
                    rulesArmed: changed.rules.any { it.value }, alerting: false, delayedAlerts: false, childAlerting: [], alertingRules: []] + changed.findAll { k, v -> !(k in ['rules', 'disabled', 'alerts', 'jobs', 'subs']) }
        def subs = changed.subs.collect { [type: 'DEVICE', name: it, handler: it.startsWith('water') ? 'waterHandler' : it.startsWith('contact') ? 'intrusionHandlerAway' : 'smokeHandler'] } +
            [[type: 'DEVICE', name: 'switch.on', handler: 'cancelSwitchHandler'], [type: 'DEVICE', name: 'pushed.1', handler: 'armAwayHandler'], [type: 'LOCATION', name: 'hsmSetArm', handler: 'appArmHandler']]
        return groovy.json.JsonOutput.toJson([appState: rows.collect { k, v -> [name: k, value: v, type: 'String'] }, scheduledJobs: changed.jobs, eventSubscriptions: subs])
    }

    private void stubHsmState(Map changed = [:]) {
        stubHsmReads { changed }
    }

    // Live: the app API finds HSM and hands out its rules, whose getState() is their own state; the disabled flag is only on
    // what getAppByAppId returns. HSMruleList has one map per rule that was opened. Rule 31 never was.
    private void stubHsmReads(Closure<Map> state) {
        hubGet.register('/installedapp/statusJson/27') { params -> hsmState(state.call()) }
        def rules = { state.call().rules ?: (state.call().rules == null ? ['28': false] : [:]) }
        script.metaClass.getInstalledAppIds = { String namespace, String name, x ->
            assert [namespace, name, x] == ['hubitat', 'Hubitat\u00ae Safety Monitor', null]
            [27L]
        }
        script.metaClass.getAppByAppId = { Long id -> [id: id, disabled: id.toString() in (state.call().disabled ?: [])] }
        LOCATION_VARIABLE_VALUES_OVERRIDE.set({ String name ->
            assert name == 'HSMruleList'
            (rules().keySet() - '31').collect { [(it): "Rule ${it}".toString()] }
        })
        script.metaClass.getChildAppsByParentId = { Long id ->
            assert id == 27L
            rules().collect { rule, armed ->
                def alert = state.call().alerts?.get(rule)
                Map own = rule == '31' ? [:] : [pauseUpdated: true, alerting: alert != null, lastEvtName: alert ? alert[0] : 'Old sensor', lastEvtValue: alert ? alert[1] : 'old'] + (armed == null ? [:] : [armed: armed])
                new Expando(id: rule as Long, name: 'HSM Rule', getState: { -> own })
            }
        }
    }

    // HSM's own record says the rules still need the command, or its events cannot say that it is done.
    def "hub_set_hsm #cmd is not confirmed when #label"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = before
        recordHsmEventsWithState([:] + state, after, statusAfter)
        if (unread) LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> throw new IllegalStateException('the events are busy') })

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        result.success == success
        result.outcomeUnknown == true
        (result.error ?: result.note).contains(told)
        !result.note.contains('No HSM rule is armed')
        !result.note.contains('again will not')
        result.note.contains('the events are busy') == unread

        where:
        cmd            | before       | state                                             | after                   | statusAfter   | unread | success | told | label
        'disarm'       | 'disarmed'   | [rules: ['28': false]]                            | [:]                     | null          | false  | true    | 'did not show within a few seconds' | 'the rules it should arm do not move'
        'disarm'       | 'disarmed'   | [rules: ['28': false]]                            | [:]                     | null          | true   | true    | 'did not show within a few seconds' | 'the events cannot be read either'
        'armAll'       | 'disarmed'   | [rules: ['28': false]]                            | [:]                     | null          | false  | false   | 'HSM rules not armed: Rule 28' | 'HSM is slow to arm its rules'
        'disarmAll'    | 'disarmed'   | [rules: ['28': true]]                             | [:]                     | 'allDisarmed' | false  | false   | 'HSM rules still armed: Rule 28' | 'HSM is slow to disarm its rules'
        'armAll'       | 'disarmed'   | [rules: ['28': true, '29': false]]                | [:]                     | null          | true   | false   | 'HSM rules not armed: Rule 29' | 'the events cannot be read'
        'armAll'       | 'disarmed'   | [rules: ['28': false, '29': false]]               | [rules: ['28': true, '29': false]] | null | false | false | 'HSM rules not armed: Rule 29' | 'one rule was armed and one was not'
        'cancelAlerts' | 'armingAway' | [jobs: EXIT_DELAY]                                | [:]                     | null          | false  | true    | 'the exit delay is still running' | 'the exit delay goes on'
    }

    def "hub_set_hsm disarm goes by the rules' own state when HSM's events cannot be read"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        recordHsmEventsWithState([rules: ['28': false]], [rules: ['28': true]])
        LOCATION_EVENTS_SINCE_OVERRIDE.set({ List args -> throw new IllegalStateException('the events are busy') })

        when:
        def result = script.toolSetHsm([armCommand: 'disarm'])

        then:
        result.success == true
        !result.containsKey('outcomeUnknown')
        result.note.contains('the events are busy')
    }

    // The exit delay's job is gone just before the status changes.
    def "hub_set_hsm #cmd succeeds when the exit delay ends at that moment"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armingAway'
        stubHsmState([rules: [:]])
        def events = recordHsmEvents { null }
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> if (ms >= 500) sharedLocation.hsmStatus = 'armedAway' })

        when:
        def result = script.toolSetHsm([armCommand: cmd])

        then:
        events.size() == sent
        result.success == true
        result.status == 'armedAway'
        !result.note?.contains('no exit delay is running')

        where:
        cmd            | sent
        'armAway'      | 0
        'cancelAlerts' | 1
    }

    // Live: smoke and water come back a moment after the status changes.
    def "hub_set_hsm disarm waits for the water sensors to come back after disarmAll"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'allDisarmed'
        Map state = WATER + [rules: [:]]
        stubHsmReads { state }
        recordHsmEvents { 'disarmed' }
        int pauses = 0
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> if (++pauses == 4) state.subs = ['water.wet'] })

        when:
        def result = script.toolSetHsm([armCommand: 'disarm'])

        then:
        pauses == 4
        result.success == true
        !result.containsKey('partial')
        !result.containsKey('note')
    }

    def "hub_set_hsm disarm that never lands returns the alert going on now and cancels nothing"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'armedAway'
        def events = recordHsmEventsWithState([rules: ['28': true]], [alerts: ['28': DOOR]])

        when:
        def result = script.toolSetHsm([armCommand: 'disarm'])

        then:
        events*.name == ['hsmSetArm']
        result.success == false
        result.outcomeUnknown == true
        result.error == "HSM reports 'armedAway' after disarm, not disarmed."
        result.activeAlert.rules*.name == ['Rule 28']
    }

    def "hub_set_hsm cancelAlerts ends an enabled rule's alert and names the disabled rule that is left"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        Map state = [rules: ['28': true, '29': true], alerts: ['28': DOOR, '29': DOOR], disabled: ['29']]
        stubHsmReads { state }
        def events = []
        SEND_LOCATION_EVENT_OVERRIDE.set({ Map event -> events << event; if (works && event.name == 'cancelRule') state.alerts = ['29': DOOR] })

        when:
        def result = script.toolSetHsm([armCommand: 'cancelAlerts'])

        then:
        events.findAll { it.name == 'cancelRule' }*.value*.toString() == ['28']
        result.success == false
        result.outcomeUnknown == (works ? null : true)
        result.error.contains(works ? 'because they are disabled: Rule 29.' : 'an alert is still active')
        result.note.contains(works ? 'Enable them' : 'does not end the alert of a disabled rule: Rule 29')

        where:
        works << [true, false]
    }

    def "hub_set_hsm sends disarmAll from allDisarmed, which can hide rules armed since"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'allDisarmed'
        def events = recordHsmEvents { null }

        when:
        def result = script.toolSetHsm([armCommand: 'disarmAll'])

        then:
        events == [[name: 'hsmSetArm', value: 'disarmAll']]
        result.success == true
        result.status == 'allDisarmed'
        result.outcomeUnknown == true
        result.note.contains('not confirmed')
    }

    def "hub_set_hsm rejects a command outside the schema enum (#cmd) before sending"() {
        given:
        enableWrite()
        sharedLocation.hsmStatus = 'disarmed'
        def events = recordHsmEvents { null }

        when:
        script.toolSetHsm([armCommand: cmd])

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('armAway, armHome, armNight, disarm')
        events.empty

        where:
        cmd << [null, '', 'armaway', 'intrusion', 'rearm', 'cancelRuleAlerts']
    }

    def "every hub_set_hsm command with a target status is in the schema enum"() {
        given:
        def schemaEnum = script.getAllToolDefinitions().find { it.name == 'hub_set_hsm' }.inputSchema.properties.armCommand.enum

        expect:
        schemaEnum.containsAll(script._hsmArmTargets().keySet())
    }

    def "hub_set_hsm via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        sharedLocation.hsmStatus = 'armedHome'
        def events = recordHsmEvents { 'disarmed' }

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_set_hsm', [armCommand: 'disarm']))

        then:
        inner.success == true
        inner.status == 'disarmed'
        events.size() == 1

        where:
        useGateways << [true, false]
    }
}
