package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared
import support.HubHttpException
import support.TestLocation
import support.ToolSpecBase

class NativeHubVariablesSpec extends ToolSpecBase {
    @Shared private TestLocation sharedLocation = new TestLocation()
    private static final Object NATIVE_MODEL = new Object()
    private static final String NUMBER_HINT = "'v' is a Number: send a whole number from -9223372036854775808 to 9223372036854775807."
    private Map variables = [:]
    private List requests = []
    private boolean persistWrites = true
    private Object modelBody = NATIVE_MODEL
    private RuntimeException endpointFailure = null
    private Set hiddenFromModel = [] as Set
    private Set rejectNames = [] as Set
    private Map meshJson = [localLinkedHubVariables: [], availableLinkedHubVariables: [], sharedHubVariables: []]
    // null is the hub's success answer: HTTP 204 with an empty body, which hubInternalPostJson returns as null.
    private Map postResponse = null
    // Writes another client lands just before each of the next N updates, so their expectedValue is stale.
    private int racingWrites = 0

    def setupSpec() { appExecutor.getLocation() >> sharedLocation }

    def setup() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        script.metaClass.getGlobalVar = { String name -> variables[name]?.sdk }
        script.metaClass.getAllGlobalVars = { -> variables.collectEntries { name, row -> [name, row.sdk] } }
        script.metaClass.pauseExecution = { Long millis -> }
        script.metaClass.backupItemSource = { String type, String id -> [:] }
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30 ->
            requests << [method: 'GET', path: path]
            if (path == '/hub2/hubMeshJson') return JsonOutput.toJson(meshJson)
            if (path.startsWith('/installedapp/statusJson/')) return appStatusJson(path.substring('/installedapp/statusJson/'.length()))
            if (path != '/hub2/variables') throw new AssertionError("Unexpected GET ${path}")
            if (endpointFailure != null) throw endpointFailure
            if (!modelBody.is(NATIVE_MODEL)) return modelBody
            JsonOutput.toJson([variables: variables.findAll { name, row -> !(name in hiddenFromModel) }.values().collect { it.nativeRow }])
        }
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            Map body = new JsonSlurper().parseText(json) as Map
            requests << [method: 'POST', path: path, body: body]
            if (body.name in rejectNames) throw new HttpFailure(400, '{"message":"Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >."}')
            if (persistWrites && postResponse == null) {
                if (path == '/hub2/variables/create') {
                    String sdkType = [integer: 'Number', bigdecimal: 'Decimal', string: 'String', boolean: 'Boolean', datetime: 'DateTime'][body.type]
                    def value = body.type == 'integer' ? body.value.toLong() : body.type == 'bigdecimal' ? body.value.toBigDecimal() : body.type == 'boolean' ? body.value.toBoolean() : body.value
                    seed(body.name.toString(), sdkType, value)
                } else if (path == '/hub2/variables/createConnector') {
                    variables[body.name].sdk.deviceId = 905
                    variables[body.name].sdk.attribute = 'variable'
                    variables[body.name].nativeRow.connectorId = 905
                    variables[body.name].nativeRow.connectorType = body.connectorType
                } else if (path == '/hub2/variables/removeConnector') {
                    variables[body.name].sdk.deviceId = null
                    variables[body.name].sdk.attribute = null
                    variables[body.name].nativeRow.connectorId = null
                } else if (path == '/hub2/variables/remove') {
                    variables.remove(body.name)
                } else if (path == '/hub2/variables/update') {
                    hubUpdate(body)
                } else if (path == '/hub2/variables/rename') {
                    hubRename(body)
                } else throw new AssertionError("Unexpected POST ${path}")
            }
            postResponse
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, int timeout = 420, boolean retry = false ->
            Map body = encoded.split('&').collectEntries { it.split('=', 2) as List }
            requests << [method: 'POST', path: path, body: body]
            if (path != '/installedapp/update/json' || body._action_update != 'Done') throw new AssertionError("Unexpected form POST ${path} ${encoded}")
            Map app = apps[body.id]
            if (doneReply != null) return doneReply.call(app)
            if (app.subscriptionsMove != false && lastRename) {
                app.subscriptions = app.subscriptions?.collect { it == "variable:${lastRename.from}".toString() ? "variable:${lastRename.to}".toString() : it }
            }
            [status: 200, data: '{"status":"success"}']
        }
    }

    // App Status pages by app id: installedApp, appState [{name, value}] and eventSubscriptions as the hub serves them.
    private Map apps = [:]
    private Map lastRename = null
    private Closure doneReply = null

    private void app(String id, String label, Map opts = [:]) {
        apps[id] = [label: label, typeName: opts.typeName ?: 'Rule-5.1', namespace: opts.namespace ?: 'hubitat',
                    appState: opts.appState ?: [], subscriptions: opts.subscriptions, subscriptionsMove: opts.subscriptionsMove,
                    statusFailure: opts.statusFailure]
    }

    private String appStatusJson(String id) {
        Map app = apps[id]
        if (app == null) throw new HubHttpException(404)
        if (app.statusFailure) throw new RuntimeException(app.statusFailure.toString())
        JsonOutput.toJson([installedApp: [id: id.toInteger(), label: app.label, disabled: false, appType: [name: app.typeName, namespace: app.namespace]],
            appSettings: [], appState: app.appState, scheduledJobs: [],
            eventSubscriptions: !app.subscriptions ? null : app.subscriptions.collect { [name: it, handler: 'handler', filter: null, subscriptionData: null] }])
    }

    private List donePosts() { posts().findAll { it.path == '/installedapp/update/json' } }

    // POST /hub2/variables/update as measured on firmware 2.5.3.123: the type check runs before the
    // expectedValue check, and the hub stores the value text as sent.
    private void hubUpdate(Map body) {
        def row = variables[body.name]
        if (!(body.value instanceof String)) throw new HttpFailure(400, '{"message":"value must be text."}')
        if (body.containsKey('expectedValue') && body.expectedValue != null && !(body.expectedValue instanceof String)) {
            throw new HttpFailure(400, '{"message":"expectedValue must be text."}')
        }
        if (row == null) throw new HttpFailure(400, '{"message":"This variable no longer exists. Refresh the table."}')
        String type = row.nativeRow.type
        String text = body.value
        if (text.length() > 1024) throw new HttpFailure(400, '{"message":"Max global variable value size is 1024 characters."}')
        if (type == 'datetime' && !body.mode) throw new HttpFailure(400, '{"message":"Select a date/time mode."}')
        boolean fits = true
        try {
            if (type == 'integer') Long.parseLong(text)
            if (type == 'bigdecimal') new BigDecimal(text)
        } catch (NumberFormatException ignored) { fits = false }
        if (type == 'boolean') fits = text.equalsIgnoreCase('true') || text.equalsIgnoreCase('false')
        if (!fits) throw new HttpFailure(400, '{"message":"The value does not match the variable type."}')
        if (racingWrites > 0) {
            racingWrites--
            row.nativeRow.value = (new BigDecimal(row.nativeRow.value) + 100).toString()
        }
        if (body.expectedValue == null || body.expectedValue != row.nativeRow.value) {
            throw new HttpFailure(409, '{"message":"The value changed while you were editing. Reopen the editor and try again."}')
        }
        row.nativeRow.value = text
        row.sdk.value = type == 'integer' ? text.toLong() : type == 'bigdecimal' ? text.toBigDecimal() : type == 'boolean' ? text.toBoolean() : text
    }

    private void hubRename(Map body) {
        def row = variables[body.name]
        if (row == null) throw new HttpFailure(400, '{"message":"This variable no longer exists. Refresh the table."}')
        String newName = body.newName
        if (!newName || newName.contains('[')) throw new HttpFailure(400, '{"message":"Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >."}')
        if (newName != body.name && variables.containsKey(newName)) throw new HttpFailure(400, '{"message":"A variable with this name already exists."}')
        lastRename = [from: body.name, to: newName]
        variables.remove(body.name)
        row.sdk.name = newName
        row.nativeRow.name = newName
        variables[newName] = row
    }

    private void seed(String name, String type = 'Number', value = 1, List usedBy = [], List connectorUsedBy = []) {
        String storedType = [Number: 'integer', Decimal: 'bigdecimal', String: 'string', Boolean: 'boolean', DateTime: 'datetime'][type] ?: type
        variables[name] = [sdk: [name: name, type: storedType, value: value, deviceId: null, attribute: null],
            nativeRow: [name: name, type: storedType, value: value?.toString(), connectorId: null, connectorLabel: null,
                connectorType: null, connectorOptions: ['Variable', 'Dimmer'], usedBy: usedBy, connectorUsedBy: connectorUsedBy]]
    }

    private void seedConnector(String name, String type = 'Variable') {
        variables[name].sdk.deviceId = 905
        variables[name].sdk.attribute = 'variable'
        variables[name].nativeRow.connectorId = 905
        variables[name].nativeRow.connectorLabel = name
        variables[name].nativeRow.connectorType = type
    }

    private List posts() { requests.findAll { it.method == 'POST' } }

    static class HttpFailure extends RuntimeException {
        Map response
        HttpFailure(Integer status, String body = null) {
            super("HTTP ${status}".toString())
            response = [status: status, data: body]
        }
    }

    def 'create mismatch reports the existing variable and repair steps without rollback'() {
        given:
        script.metaClass.getGlobalVar = { String name ->
            if (posts() && variables[name]) {
                variables[name].sdk.type = 'string'
                variables[name].sdk.value = 'observed'
            }
            variables[name]?.sdk
        }
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Counter', type: 'Number', value: 17])
        then:
        !result.success
        result.error.contains("'Counter' exists")
        result.error.contains('type=string, value=observed')
        result.error.contains('requested type=integer, value=17')
        result.error.contains('hub_set_variable')
        result.error.contains('hub_delete_variable')
        result.note.contains("hub_get_tool_guide(section='variables')")
        variables.Counter.sdk.value == 'observed'
        posts()*.path == ['/hub2/variables/create']
    }
    def 'single create sends current JSON type and verifies SDK storage'() {
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Counter', type: 'Number', value: 17])
        then:
        result.success
        variables.Counter.sdk.value == 17
        posts() == [[method: 'POST', path: '/hub2/variables/create', body: [name: 'Counter', type: 'integer', value: '17']]]
    }

    def 'bulk creation sends independent JSON DTOs and reads each persisted variable'() {
        when:
        def result = script.toolCreateVariable([confirm: true, variables: [
            [name: 'DecimalValue', type: 'Decimal', value: 1.25],
            [name: 'Flag', type: 'Boolean', value: false],
            [name: 'Text', type: 'String', value: 'hello']]])
        then:
        result.success
        result.createdCount == 3
        result.failedCount == 0
        posts()*.body == [[name: 'DecimalValue', type: 'bigdecimal', value: '1.25'],
            [name: 'Flag', type: 'boolean', value: 'false'], [name: 'Text', type: 'string', value: 'hello']]
        variables.Flag.sdk.value == false
        variables.Text.sdk.value == 'hello'
    }

    def 'DateTime creation sends date and time with normalized value'() {
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Schedule', type: 'DateTime', value: [date: '2026-05-06', time: '12:34']])
        then:
        result.success
        posts().size() == 1
        posts()[0].body.name == 'Schedule'
        posts()[0].body.type == 'datetime'
        posts()[0].body.mode == 'datetime'
        posts()[0].body.date == '2026-05-06'
        posts()[0].body.time == '12:34'
        posts()[0].body.value == '2026-05-06T12:34:00.000+0000'
        result.value == '2026-05-06T12:34:00.000+0000'
    }

    def 'successful POST without persisted variable fails readback'() {
        given:
        persistWrites = false
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Missing', type: 'Number', value: 3])
        then:
        !result.success
        result.error == "hub_create_variable: the hub accepted the create, but 'Missing' is not visible via getGlobalVar."
        result.isError == true
        result.note.startsWith('The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.')
        posts().size() == 1
        !variables.containsKey('Missing')
    }

    // Defensive: no live capture of a 2xx error body; a success is HTTP 204 with an empty body.
    def 'a POST answered with an error body instead of the empty 204 is a failure'() {
        given:
        postResponse = [success: false, error: 'Rejected']
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Rejected', type: 'Number', value: 3])
        then:
        !result.success
        result.error == 'hub_create_variable: Hub Variables create failed: Rejected'
        posts().size() == 1
        variables.isEmpty()
    }

    def 'connector create and remove use native payloads and verify SDK linkage'() {
        given:
        seed('Counter')
        when:
        def created = script.toolCreateConnector([confirm: true, name: 'Counter', connectorType: 'Dimmer'])
        then:
        created.success
        created.deviceId == 905
        posts()[0].body == [name: 'Counter', connectorType: 'Dimmer']
        when:
        def removed = script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        removed.success
        removed.note.contains('StackOverflowError')
        removed.brokenConsumers == null
        removed.consumersUnknown == null
        variables.Counter.sdk.deviceId == null
        posts()[1] == [method: 'POST', path: '/hub2/variables/removeConnector', body: [name: 'Counter', acknowledgeUse: false]]
    }

    def 'a connector create for a variable that already has one: #label'() {
        given:
        seed('Counter')
        seedConnector('Counter', 'Variable')
        when:
        def result = script.toolCreateConnector(args)
        then:
        posts().isEmpty()
        result.success == succeeded
        result.deviceId == 905
        result.alreadyExists == (succeeded ? true : null)
        result.connectorType == reportedType
        succeeded || result.error == "hub_create_connector: 'Counter' already has a 'Variable' connector (deviceId=905), not 'Dimmer'."
        succeeded || result.note.startsWith("Nothing was changed. To change its type, delete the connector with hub_delete_connector, then create it again with connectorType='Dimmer'.")
        variables.Counter.nativeRow.connectorType == 'Variable'
        where:
        label                         | args                                                       | succeeded | reportedType
        'no type asked for'           | [confirm: true, name: 'Counter']                           | true      | null
        'the same type'               | [confirm: true, name: 'Counter', connectorType: 'Variable'] | true      | 'Variable'
        'the same type in other case' | [confirm: true, name: 'Counter', connectorType: 'variable'] | true      | 'Variable'
        'a different type'            | [confirm: true, name: 'Counter', connectorType: 'Dimmer']   | false     | 'Variable'
        'a different type in other case' | [confirm: true, name: 'Counter', connectorType: 'dimmer'] | false    | 'Variable'
    }

    def 'a connector create sends the hub\'s own spelling of a type asked for in other case'() {
        given:
        seed('Counter')
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter', connectorType: 'dimmer'])
        then:
        result.success
        result.connectorType == 'Dimmer'
        posts()*.body == [[name: 'Counter', connectorType: 'Dimmer']]
    }

    def 'a connector create for a variable that already has one refuses a type the hub does not offer, before any write'() {
        given:
        seed('Counter')
        seedConnector('Counter', 'Variable')
        when:
        script.toolCreateConnector([confirm: true, name: 'Counter', connectorType: 'Dimer'])
        then:
        def e = thrown(IllegalArgumentException)
        e.message == "Unsupported connector type 'Dimer' for 'Counter'. The hub offers: Variable, Dimmer. See hub_get_tool_guide(section='variables')."
        posts().isEmpty()
        variables.Counter.nativeRow.connectorType == 'Variable'
    }

    def 'a connector create that cannot read the existing connector\'s type changes nothing'() {
        given:
        seed('Counter')
        seedConnector('Counter')
        modelBody = ''
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter', connectorType: 'Dimmer'])
        then:
        posts().isEmpty()
        !result.success
        result.error == "hub_create_connector: 'Counter' already has a connector (deviceId=905), and its type could not be read to compare with 'Dimmer': Hub Variables returned an empty response"
        result.note.startsWith('Nothing was changed; retry.')
    }

    def 'removing a connector while another variable keeps one carries no last-connector note'() {
        given:
        seed('Counter')
        seed('Keeper')
        seedConnector('Counter')
        variables.Keeper.sdk.deviceId = 906
        variables.Keeper.nativeRow.connectorId = 906
        when:
        def removed = script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        removed.success
        removed.note == null
    }

    def 'connector creation must persist linkage even when POST succeeds'() {
        given:
        seed('Counter')
        persistWrites = false
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error.contains("hub_create_connector: the hub accepted the 'Variable' connector create")
        variables.Counter.sdk.deviceId == null
        posts().size() == 1
    }

    def 'connector removal the hub accepts but does not apply is a failure'() {
        given:
        seed('Counter')
        seedConnector('Counter')
        persistWrites = false
        when:
        def result = script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.isError == true
        result.error == "hub_delete_connector: the hub accepted the connector removal, but variable 'Counter' still has deviceId=905"
        result.note.startsWith('The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.')
        variables.Counter.sdk.deviceId == 905
        posts() == [[method: 'POST', path: '/hub2/variables/removeConnector', body: [name: 'Counter', acknowledgeUse: false]]]
    }

    def 'native dependents list direct and connector users once each'() {
        given:
        seed('Counter', 'Number', 1, [[id: 81, label: 'Heating'], [id: 82, label: 'Dashboard']], [[id: 82, label: 'Dashboard']])
        when:
        def result = script.toolGetVariable([name: 'Counter', includeDependents: true])
        then:
        result.appsUsing == [[id: '81', label: 'Heating'], [id: '82', label: 'Dashboard']]
        result.connectorAppsUsing == [[id: '82', label: 'Dashboard']]
        result.count == 2
        posts().isEmpty()
    }

    def 'unknown native consumers are reported and deletion refuses to write'() {
        given:
        seed('Counter')
        variables.Counter.nativeRow.usedBy = null
        when:
        def result = script.toolGetVariable([name: 'Counter', includeDependents: true])
        then:
        result.dependentsError.contains("could not confirm 'Counter' consumers")
        result.dependentsNote.contains("section='variables'")
        !result.containsKey('appsUsing')
        when:
        script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains("could not confirm 'Counter' consumers")
        posts().isEmpty()
        variables.containsKey('Counter')
        when:
        def forced = script.toolDeleteHubVariable([confirm: true, name: 'Counter', force: true])
        then:
        forced.success
        forced.platformInUse == null
        forced.platformInUseError.contains("could not confirm 'Counter' consumers")
        posts() == [[method: 'POST', path: '/hub2/variables/remove', body: [name: 'Counter', acknowledgeUse: true]]]
    }

    def 'connector consumers prevent removal until force acknowledges them'() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        seed('Counter', 'Number', 1, [], [[id: 82, label: 'Dashboard']])
        seedConnector('Counter')
        when:
        script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains('is in use by Dashboard (id=82)')
        refusal.message.contains('force=true')
        refusal.message.contains("hub_get_tool_guide(section='variables')")
        posts().isEmpty()
        variables.Counter.sdk.deviceId == 905
        when:
        def result = script.toolRemoveConnector([confirm: true, name: 'Counter', force: true])
        then:
        result.success
        result.brokenConsumers == [[id: '82', label: 'Dashboard']]
        result.consumersUnknown == null
        variables.Counter.sdk.deviceId == null
        posts() == [[method: 'POST', path: '/hub2/variables/removeConnector', body: [name: 'Counter', acknowledgeUse: true]]]
    }

    def 'unknown connector consumers prevent removal until force'() {
        given:
        seed('Counter')
        seedConnector('Counter')
        variables.Counter.nativeRow.remove('connectorUsedBy')
        when:
        script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains("could not confirm 'Counter' consumers")
        posts().isEmpty()
        variables.Counter.sdk.deviceId == 905
        when:
        def result = script.toolRemoveConnector([confirm: true, name: 'Counter', force: true])
        then:
        result.success
        result.brokenConsumers == null
        result.consumersUnknown == true
        posts() == [[method: 'POST', path: '/hub2/variables/removeConnector', body: [name: 'Counter', acknowledgeUse: true]]]
    }

    def 'connector removal fails when the variable cannot be read back (#mode)'() {
        given:
        seed('Counter')
        seedConnector('Counter')
        script.metaClass.getGlobalVar = { String name ->
            if (!posts()) return variables[name]?.sdk
            if (mode == 'throws') throw new IllegalStateException('SDK read unavailable')
            null
        }
        when:
        def result = script.toolRemoveConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error.contains(expected)
        result.note.contains('hub_get_variable')
        posts()*.path == ['/hub2/variables/removeConnector']

        where:
        mode      | expected
        'missing' | 'no longer readable'
        'throws'  | 'SDK read unavailable'
    }

    def 'connector type the hub does not offer is refused before any POST'() {
        given:
        seed('Counter')
        when:
        script.toolCreateConnector([confirm: true, name: 'Counter', connectorType: 'Volume'])
        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('The hub offers: Variable, Dimmer')
        error.message.contains("hub_get_tool_guide(section='variables')")
        posts().isEmpty()
    }

    def 'connector create refuses when the hub offers no connector types'() {
        given:
        seed('Counter')
        variables.Counter.nativeRow.connectorOptions = []
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error.contains("did not offer connector types for 'Counter'")
        result.note.startsWith('Nothing was changed; retry.')
        posts().isEmpty()
    }

    def 'connector create defaults to the first offered type when Variable is not offered'() {
        given:
        seed('Counter')
        variables.Counter.nativeRow.connectorOptions = ['Dimmer', 'Volume']
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        result.connectorType == 'Dimmer'
        posts()*.body == [[name: 'Counter', connectorType: 'Dimmer']]
    }

    def 'unreadable SDK deletion readback cannot prove success'() {
        given:
        seed('Counter')
        script.metaClass.getGlobalVar = { String name ->
            if (posts()) throw new IllegalStateException('SDK read unavailable')
            variables[name]?.sdk
        }
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error.contains("could not verify whether 'Counter' was deleted: SDK read unavailable")
        posts().size() == 1
    }

    def 'idle deletion sends false acknowledgement and requires actual removal'() {
        given:
        seed('Counter')
        persistWrites = false
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error.contains('hub_delete_variable: the hub accepted the delete')
        !result.error.contains('click-sequence')
        variables.containsKey('Counter')
        posts() == [[method: 'POST', path: '/hub2/variables/remove', body: [name: 'Counter', acknowledgeUse: false]]]
    }

    def 'deleting a hub variable also deletes a same-name rule-engine variable and keeps the others'() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        seed('Counter')
        stateMap.ruleVariables = [Counter: 'old rule value', other: 'kept']
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        result.success
        result.source == 'hub'
        result.ruleEngineCopyDeleted == true
        !variables.containsKey('Counter')
        stateMap.ruleVariables == [other: 'kept']
        when: 'the name is gone from both stores'
        script.toolGetVariable([name: 'Counter'])
        then:
        def notFound = thrown(IllegalArgumentException)
        notFound.message.contains('Variable not found: Counter')
    }

    def 'deleting a hub variable without a same-name rule-engine variable reports ruleEngineCopyDeleted false'() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        seed('Counter')
        stateMap.ruleVariables = [other: 'kept']
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        result.success
        result.ruleEngineCopyDeleted == false
        stateMap.ruleVariables == [other: 'kept']
    }

    def 'a hub delete that does not land leaves the same-name rule-engine variable alone'() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        seed('Counter')
        persistWrites = false
        stateMap.ruleVariables = [Counter: 'old rule value']
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        !result.success
        !result.containsKey('ruleEngineCopyDeleted')
        stateMap.ruleVariables == [Counter: 'old rule value']
    }

    def 'in use deletion refuses without force then sends explicit acknowledgeUse'() {
        given:
        seed('Counter', 'Number', 1, [[id: 81, label: 'Heating']])
        when:
        script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains('is in use by Heating (id=81)')
        posts().isEmpty()
        variables.containsKey('Counter')
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: 'Counter', force: true])
        then:
        result.success
        !variables.containsKey('Counter')
        posts() == [[method: 'POST', path: '/hub2/variables/remove', body: [name: 'Counter', acknowledgeUse: true]]]
    }

    def 'connector-only consumers block deletion and appear as dependents'() {
        given:
        seed('Counter', 'Number', 1, [], [[id: 82, label: 'Dashboard']])
        seedConnector('Counter')
        when:
        def found = script.toolGetVariable([name: 'Counter', includeDependents: true])
        then:
        found.appsUsing == [[id: '82', label: 'Dashboard']]
        found.connectorAppsUsing == [[id: '82', label: 'Dashboard']]
        found.count == 1
        when:
        script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains('Dashboard (id=82)')
        posts().isEmpty()
        variables.containsKey('Counter')
    }

    def 'an unused Hub Mesh linked variable is unlinked without force'() {
        given:
        String mirror = 'Counter on Peer'
        seed(mirror)
        meshJson.localLinkedHubVariables = [[name: mirror, sourceVarName: 'Counter', sourceHubName: 'Peer', inUseByApps: false]]
        when:
        def result = script.toolDeleteHubVariable([confirm: true, name: mirror])
        then:
        result.success
        result.unlinked
        posts() == [[method: 'POST', path: '/hub2/variables/remove', body: [name: mirror, acknowledgeUse: true]]]
        !variables.containsKey(mirror)
    }

    @spock.lang.Unroll
    def 'unlinking a linked variable whose connector device #label'() {
        given: 'inUseByApps leaves out apps that use only the connector, as measured on 2.5.3'
        String mirror = 'Counter on Peer'
        seed(mirror, 'Number', 1, [], connectorUsedBy)
        seedConnector(mirror)
        if (unreadable) variables[mirror].nativeRow.remove('connectorUsedBy')
        meshJson.localLinkedHubVariables = [[name: mirror, sourceVarName: 'Counter', sourceHubName: 'Peer', inUseByApps: false]]
        when:
        def result = null
        String refused = null
        try { result = script.toolDeleteHubVariable([confirm: true, name: mirror] + (force ? [force: true] : [:])) }
        catch (IllegalArgumentException e) { refused = e.message }
        then:
        (needle == null) ? (result.unlinked && posts().size() == 1) : (refused.contains(needle) && refused.contains('force=true') && posts().isEmpty())
        where:
        label                                  | connectorUsedBy              | unreadable | force | needle
        'an app uses is refused'               | [[id: 50, label: 'Porch']]   | false      | false | 'also deletes its connector device, which is in use by Porch (id=50)'
        'an app uses goes with force'          | [[id: 50, label: 'Porch']]   | false      | true  | null
        'has unreadable use is refused'        | []                           | true       | false | 'which apps use that device could not be read'
        'nothing uses goes without force'      | []                           | false      | false | null
    }

    def 'variable missing from the native model is unknown, not unused'() {
        given:
        seed('Counter')
        hiddenFromModel << 'Counter'
        when:
        def found = script.toolGetVariable([name: 'Counter', includeDependents: true])
        then:
        found.dependentsError.contains("does not list 'Counter'")
        !found.containsKey('appsUsing')
        when:
        script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains("does not list 'Counter'")
        posts().isEmpty()
        variables.containsKey('Counter')
    }

    def 'bulk native create reports a rejected item and keeps the others'() {
        given:
        rejectNames << 'Bad'
        when:
        def result = script.toolCreateVariable([confirm: true, variables: [
            [name: 'First', type: 'Number', value: 1],
            [name: 'Bad', type: 'Number', value: 2],
            [name: 'Last', type: 'Number', value: 3]]])
        then:
        !result.success
        result.createdCount == 2
        result.failedCount == 1
        result.results*.name == ['First', 'Bad', 'Last']
        result.results*.success == [true, false, true]
        result.results[1].error == 'Hub Variables create failed: Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >.'
        result.results[1].note == 'Nothing was changed: the hub refused the request. Correct what the error names, then retry.'
        !result.results[0].containsKey('note')
        posts()*.body*.name == ['First', 'Bad', 'Last']
        variables.keySet() == ['First', 'Last'] as Set
    }

    def 'empty Hub Variables body is a model-read failure (#label)'() {
        given:
        seed('Counter')
        modelBody = body
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error == 'hub_create_connector: Could not read the Hub Variables model: Hub Variables returned an empty response'
        result.note.startsWith('Nothing was changed; retry.')
        posts().isEmpty()

        where:
        label   | body
        'null'  | null
        'empty' | ''
        'blank' | '  '
    }

    def 'every Hub Variables endpoint failure, 404 included, is a model-read failure (#status)'() {
        given:
        seed('Counter')
        endpointFailure = new HttpFailure(status)
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error == "hub_create_connector: Could not read the Hub Variables model: HTTP ${status}".toString()
        posts().isEmpty()

        where:
        status << [404, 500, 302, null]
    }

    def 'unreadable Hub Variables model is reported (#label)'() {
        given:
        seed('Counter')
        modelBody = body
        when:
        def result = script.toolCreateConnector([confirm: true, name: 'Counter'])
        then:
        !result.success
        result.error == "hub_create_connector: Could not read the Hub Variables model: ${expected}".toString()
        posts().isEmpty()

        where:
        label            | body                    | expected
        'malformed JSON' | '{"variables": ['       | 'Could not read the Hub Variables JSON model'
        'login page'     | '<html><title>Login</title></html>' | 'Could not read the Hub Variables JSON model'
        'JSON array'     | '[1, 2]'                | 'Hub Variables returned an unexpected JSON model'
        'no variables'   | '{"variables": "none"}' | 'Hub Variables returned an unexpected JSON model'
    }

    def 'a non-JSON 2xx create body is an unknown outcome, not a success'() {
        given: 'hubInternalPostJson reports a non-JSON 2xx body (a login page), and the variable did land'
        postResponse = [_unparseable: true, message: 'hub returned a non-JSON body']
        int reads = 0
        script.metaClass.getGlobalVar = { String n -> reads++ == 0 ? null : [name: n, type: 'integer', value: 3L] }
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Counter', type: 'Number', value: 3])
        then:
        result.success == false
        result.isError == true
        result.error.startsWith('hub_create_variable: Hub Variables create: the hub answered with a page that is not the Hub Variables response, so whether it applied the change is unknown')
        result.note.startsWith('The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.')
        posts()*.path == ['/hub2/variables/create']
    }

    def 'a create sends its POST without reading the Hub Variables page'() {
        given:
        modelBody = '{"variables": [{"name": "Counter"}, "not-a-row", 7]}'
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'Counter', type: 'Number', value: 3])
        then:
        result.success
        requests.findAll { it.method == 'GET' }.isEmpty()
        posts()*.path == ['/hub2/variables/create']
    }

    def 'via dispatch: native create and delete succeed through the tools/call envelope'() {
        when:
        def created = mcpDriver.callTool('hub_create_variable', [confirm: true, name: 'Counter', type: 'Number', value: 17])
        then:
        created.error == null
        !created.result.isError
        mcpDriver.parseInner(created).success == true
        variables.Counter.sdk.value == 17
        when:
        def deleted = mcpDriver.callTool('hub_delete_variable', [confirm: true, name: 'Counter'])
        then:
        deleted.error == null
        !deleted.result.isError
        mcpDriver.parseInner(deleted).deleted == true
        !variables.containsKey('Counter')
        posts()*.path == ['/hub2/variables/create', '/hub2/variables/remove']
    }

    def 'via dispatch: an unoffered connectorType is a validation error with no POST: #label'() {
        given:
        seed('Counter')
        if (hasConnector) seedConnector('Counter', 'Variable')
        when:
        def response = mcpDriver.callTool('hub_create_connector', [confirm: true, name: 'Counter', connectorType: 'Volume'])
        then:
        response.error == null
        response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('The hub offers: Variable, Dimmer')
        posts().isEmpty()
        where:
        label                       | hasConnector
        'no connector yet'          | false
        'a connector already there' | true
    }

    def 'via dispatch: a connector of another type is refused with no POST'() {
        given:
        seed('Counter')
        seedConnector('Counter', 'Variable')
        when:
        def response = mcpDriver.callTool('hub_create_connector', [confirm: true, name: 'Counter', connectorType: 'Dimmer'])
        then:
        response.error == null
        response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.connectorType == 'Variable'
        inner.error.contains("already has a 'Variable' connector")
        inner.note.contains('hub_delete_connector')
        posts().isEmpty()
    }

    def 'via dispatch: a connector apps use is refused without force'() {
        given:
        seed('Counter', 'Number', 1, [], [[id: 82, label: 'Dashboard']])
        seedConnector('Counter')
        when:
        def response = mcpDriver.callTool('hub_delete_connector', [confirm: true, name: 'Counter'])
        then:
        response.error == null
        response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('Dashboard (id=82)')
        inner.error.contains('force=true')
        posts().isEmpty()
        variables.Counter.sdk.deviceId == 905
    }

    def 'via dispatch: a native runtime failure returns the structured error'() {
        given:
        seed('Counter')
        modelBody = ''
        when:
        def response = mcpDriver.callTool('hub_create_connector', [confirm: true, name: 'Counter'])
        then:
        response.error == null
        response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('Hub Variables returned an empty response')
        inner.note.startsWith('Nothing was changed')
        posts().isEmpty()
    }

    // -------- hub_set_variable value through POST /hub2/variables/update --------

    private List updates() { posts().findAll { it.path == '/hub2/variables/update' } }

    def 'set sends #input on a #type variable as the text #sent, with the stored text as expectedValue'() {
        given:
        seed('v', type, initial)
        when:
        def result = script.toolSetVariable([name: 'v', value: input])
        then:
        updates()*.body == [[name: 'v', value: sent, expectedValue: initial.toString()]]
        variables.v.nativeRow.value == sent
        result == [success: true, name: 'v', value: typed, source: 'hub']
        result.value.getClass() == typed.getClass()
        where:
        type      | initial | input                         | sent                                 | typed
        'Number'  | 1       | '42'                          | '42'                                 | 42L
        'Number'  | 1       | -7                            | '-7'                                 | -7L
        'Number'  | 1       | 5.0                           | '5'                                  | 5L
        'Number'  | 1       | '5.0'                         | '5'                                  | 5L
        'Number'  | 1       | '+8'                          | '8'                                  | 8L
        'Number'  | 1       | '1e3'                         | '1000'                               | 1000L
        'Number'  | 1       | '1.5e1'                       | '15'                                 | 15L
        'Number'  | 1       | '3000000000'                  | '3000000000'                         | 3000000000L
        'Decimal' | 1.5     | '1e999999999'                 | '1E+999999999'                       | new BigDecimal('1E+999999999')
        'Number'  | 1       | '-9223372036854775808'        | '-9223372036854775808'               | Long.MIN_VALUE
        'Decimal' | 1.5     | '0.0000001'                   | '0.0000001'                          | new BigDecimal('0.0000001')
        'Decimal' | 1.5     | new BigDecimal('1E-7')        | '0.0000001'                          | new BigDecimal('0.0000001')
        'Decimal' | 1.5     | '1.50'                        | '1.50'                               | new BigDecimal('1.50')
        'Decimal' | 1.5     | 3                             | '3'                                  | new BigDecimal('3')
        'Decimal' | 1.5     | '1e3'                         | '1000'                               | new BigDecimal('1000')
        'Boolean' | false   | 'TRUE'                        | 'true'                               | true
        'Boolean' | true    | false                         | 'false'                              | false
        'String'  | 'old'   | 5                             | '5'                                  | '5'
        'String'  | 'old'   | ''                            | ''                                   | ''
    }

    // The hub refuses text past 1024 characters, so a Decimal goes in plain digits only while they fit.
    def 'a Decimal #input is sent as #label text of #length characters'() {
        given:
        seed('v', 'Decimal', 1.5)
        when:
        def result = script.toolSetVariable([name: 'v', value: input])
        then:
        result.success
        updates()[0].body.value == sent
        sent.length() == length
        where:
        input       | label      | sent                              | length
        '1e1023'    | 'plain'    | '1' + '0' * 1023                  | 1024
        '1e1024'    | 'exponent' | '1E+1024'                         | 7
        '1e-1022'   | 'plain'    | '0.' + '0' * 1021 + '1'           | 1024
        '1e-1023'   | 'exponent' | '1E-1023'                         | 7
        '-1e1022'   | 'plain'    | '-1' + '0' * 1022                 | 1024
        '-1e1023'   | 'exponent' | '-1E+1023'                        | 8
        '-1e-1021'  | 'plain'    | '-0.' + '0' * 1020 + '1'          | 1024
        '-1e-1022'  | 'exponent' | '-1E-1022'                        | 8
        '1.5e-1021' | 'plain'    | '0.' + '0' * 1020 + '15'          | 1024
        '1.5e-1022' | 'exponent' | '1.5E-1022'                       | 9
    }

    def 'create sends a Decimal #input as #sent, bounded like set'() {
        when:
        def result = script.toolCreateVariable([confirm: true, name: 'd', type: 'Decimal', value: input])
        then:
        result.success
        posts()[0].body.value == sent
        where:
        input     | sent
        '1e1023'  | '1' + '0' * 1023
        '1e1024'  | '1E+1024'
        '1e-1022' | '0.' + '0' * 1021 + '1'
        '1e-1023' | '1E-1023'
    }

    def 'set leaves #input on a #type variable to the hub, which refuses it and changes nothing'() {
        given:
        seed('v', type, initial)
        when:
        def result = script.toolSetVariable([name: 'v', value: input])
        then:
        updates()*.body.value == [input]
        result.success == false
        result.isError == true
        result.error == "hub_set_variable: Hub Variables update failed: The value does not match the variable type. ${hint}".toString()
        result.note.startsWith('Nothing was changed: the hub refused the request.')
        variables.v.nativeRow.value == initial.toString()
        stateMap.ruleVariables == null
        where:
        type      | initial | input                 | hint
        'Number'  | 5       | 'abc'                 | NUMBER_HINT
        'Number'  | 5       | '1.5'                 | NUMBER_HINT
        'Number'  | 5       | '9223372036854775808' | NUMBER_HINT
        'Number'  | 5       | ''                    | NUMBER_HINT
        'Number'  | 5       | '1e999999999'         | NUMBER_HINT
        'Number'  | 5       | '1e-999999999'        | NUMBER_HINT
        'Decimal' | 1.5     | 'x'                   | "'v' is a Decimal: send a number."
        'Boolean' | true    | 'yes'                 | "'v' is a Boolean: send true or false."
        'Boolean' | true    | '1'                   | "'v' is a Boolean: send true or false."
    }

    def 'set relays the hub refusal of text past 1024 characters'() {
        given:
        seed('s', 'String', 'old')
        when:
        def result = script.toolSetVariable([name: 's', value: 'x' * 1025])
        then:
        result.success == false
        result.error.endsWith('Max global variable value size is 1024 characters.')
        variables.s.nativeRow.value == 'old'
    }

    def 'a JSON #label value is refused before any request by #tool'() {
        given:
        seed('s', 'String', 'old')
        seed('n', 'Number', 1)
        when:
        if (tool == 'create') script.toolCreateVariable([confirm: true, name: 'fresh', type: 'String', value: input])
        else script.toolSetVariable([name: tool == 'set String' ? 's' : 'n', value: input])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('value must be text, a number or true/false, not a JSON object or array')
        posts().isEmpty()
        variables.s.nativeRow.value == 'old'
        where:
        label    | input        | tool
        'object' | [text: 'hi'] | 'set String'
        'array'  | ['a', 'b']   | 'set String'
        'object' | [text: 'hi'] | 'set Number'
        'array'  | ['a', 'b']   | 'set Number'
        'object' | [text: 'hi'] | 'create'
        'array'  | ['a', 'b']   | 'create'
    }

    def 'a null value on a hub variable is refused and nothing is written'() {
        given:
        seed('s', 'String', 'old')
        when:
        script.toolSetVariable([name: 's', value: null])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Hub variable 's' needs a value")
        posts().isEmpty()
        variables.s.nativeRow.value == 'old'
    }

    def 'a JSON array on a DateTime variable is refused before any request'() {
        given:
        seed('dt', 'DateTime', '2026-03-05T08:15:00.000+0000')
        when:
        script.toolSetVariable([name: 'dt', value: ['2026-04-01', '10:00']])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not a JSON array')
        posts().isEmpty()
    }

    def 'bulk create fails only the item whose value is a JSON object, before its POST'() {
        when:
        def result = script.toolCreateVariable([confirm: true, variables: [
            [name: 'good', type: 'String', value: 'ok'], [name: 'bad', type: 'String', value: [text: 'hi']]]])
        then:
        result.success == false
        result.createdCount == 1
        result.results[1].error.contains('not a JSON object or array')
        posts()*.body.name == ['good']
    }

    def 'a bulk item the hub refuses is logged with its name and the hub message'() {
        given:
        settingsMap.mcpLogLevel = 'debug'
        script.log.messages.clear()
        rejectNames << 'bad[1]'
        when:
        def result = script.toolCreateVariable([confirm: true, variables: [
            [name: 'good', type: 'String', value: 'ok'], [name: 'bad[1]', type: 'String', value: 'x']]])
        then:
        result.failedCount == 1
        script.log.messages.any {
            it.contains('"component":"hub-vars"') && it.contains("hub_create_variable bulk: 'bad[1]' failed") &&
                it.contains('Use a name of 1-255 characters')
        }
    }

    def 'a set whose value changed after the read fails once, without retrying'() {
        given:
        seed('n', 'Number', 5)
        racingWrites = 1
        when:
        def result = script.toolSetVariable([name: 'n', value: 7])
        then:
        updates().size() == 1
        result.success == false
        result.isError == true
        result.error == "hub_set_variable: the value of 'n' changed between this call's read and its write, so nothing was written."
        result.note.startsWith('Nothing was changed. Read the variable with hub_get_variable, then retry.')
        variables.n.nativeRow.value == '105'
    }

    @spock.lang.Unroll
    def 'a linked variable takes #args like any other variable'() {
        given:
        seed('m', 'Number', 5)
        variables.m.nativeRow.putAll([linked: true, sourceName: 'Upstairs', sourceIp: '192.0.2.7'])
        when:
        def result = script.toolSetVariable([name: 'm'] + args)
        then:
        updates()*.body*.value == ['7']
        result.success == true
        where:
        args << [[value: 7], [increment: 2]]
    }

    // The row as the hub serves it once it has lost the source hub (read live from two meshed hubs).
    @spock.lang.Unroll
    def 'a linked variable whose source hub is unreachable is not written: #args'() {
        given:
        seed('m', 'Number', 5)
        variables.m.nativeRow.putAll([linked: true, sourceName: 'Unknown hub', sourceIp: null])
        when:
        def result = script.toolSetVariable([name: 'm'] + args)
        then:
        posts().isEmpty()
        result.success == false
        result.name == 'm'
        result.error.contains('cannot reach its source hub')
        result.note.contains('hubAvailable')
        where:
        args << [[value: 7], [increment: 2]]
    }

    def 'set fails, writing nothing, when the Hub Variables page cannot be read'() {
        given:
        seed('n', 'Number', 5)
        endpointFailure = new RuntimeException('busy')
        when:
        def result = script.toolSetVariable([name: 'n', value: 7])
        then:
        posts().isEmpty()
        result.success == false
        result.error.contains('Could not read the Hub Variables model: busy')
        result.note.startsWith('Nothing was changed')
    }

    def 'a DateTime set sends the mode, date and time the create sends'() {
        given:
        seed('dt', 'DateTime', '2026-03-05T08:15:00.000+0000')
        when:
        def result = script.toolSetVariable([name: 'dt', value: '2026-02-04T14:00'])
        then:
        updates()*.body == [[name: 'dt', mode: 'datetime', date: '2026-02-04', time: '14:00',
                             value: '2026-02-04T14:00:00.000+0000', expectedValue: '2026-03-05T08:15:00.000+0000']]
        result == [success: true, name: 'dt', value: '2026-02-04T14:00:00.000+0000', source: 'hub']
    }

    def 'via dispatch: a value the hub refuses is an isError result with the hub reason'() {
        given:
        seed('n', 'Number', 5)
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 'n', value: 'abc'])
        then:
        response.error == null
        response.result.isError
        mcpDriver.parseInner(response).error.endsWith("The value does not match the variable type. 'n' is a Number: send a whole number from -9223372036854775808 to 9223372036854775807.")
        variables.n.nativeRow.value == '5'
    }

    def 'via dispatch: a JSON object value is an isError validation result with no request'() {
        given:
        seed('s', 'String', 'old')
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 's', value: [text: 'hi']])
        then:
        response.error == null
        response.result.isError
        response.result.content[0].text.contains('not a JSON object or array')
        posts().isEmpty()
    }

    // -------- increment through update --------

    def 'increment adds to the stored text and reports the write that applied'() {
        given:
        seed('c', type, initial)
        when:
        def result = script.toolSetVariable([name: 'c', increment: amount])
        then:
        updates()*.body == [[name: 'c', value: sent, expectedValue: initial.toString()]]
        result.success == true
        result.previousValue == previous
        result.value == value
        result.source == 'hub'
        !result.containsKey('note')
        where:
        type      | initial | amount | sent     | previous                | value
        'Number'  | 10      | 5      | '15'     | 10L                     | 15L
        'Number'  | 10      | -12    | '-2'     | 10L                     | -2L
        'Number'  | 10      | 2.0    | '12'     | 10L                     | 12L
        'Decimal' | 1.5     | 0.25   | '1.75'   | new BigDecimal('1.5')   | new BigDecimal('1.75')
        'Decimal' | 0.0000001 | 0.0000001 | '0.0000002' | new BigDecimal('0.0000001') | new BigDecimal('0.0000002')
    }

    def 'increment re-reads and retries when another write lands first'() {
        given:
        seed('c', 'Number', 1)
        racingWrites = 2
        when:
        def result = script.toolSetVariable([name: 'c', increment: 5])
        then:
        updates()*.body.expectedValue == ['1', '101', '201']
        result.success == true
        result.previousValue == 201L
        result.value == 206L
        variables.c.nativeRow.value == '206'
    }

    def 'increment gives up after five lost races, having added nothing'() {
        given:
        seed('c', 'Number', 1)
        racingWrites = 5
        when:
        def result = script.toolSetVariable([name: 'c', increment: 5])
        then:
        updates().size() == 5
        result.success == false
        result.isError == true
        result.error.contains('changed between each read and write in 5 attempts')
        result.note.startsWith('Nothing was changed')
        variables.c.nativeRow.value == '501'
    }

    def 'increment is refused before any request: #label'() {
        given:
        if (type) seed('c', type, initial)
        when:
        script.toolSetVariable([name: 'c'] + args)
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(phrase)
        posts().isEmpty()
        where:
        label                  | type     | initial | args                          | phrase
        'fraction on a Number' | 'Number' | 1       | [increment: 1.5]              | 'increment must be a whole number'
        'not a number'         | 'Number' | 1       | [increment: 'abc']            | 'increment must be a number'
        'String variable'      | 'String' | 'x'     | [increment: 1]                | 'Number or Decimal hub variable'
        'no hub variable'      | null     | null    | [increment: 1]                | 'applies only to hub variables'
        'with a value'         | 'Number' | 1       | [increment: 1, value: 2]      | 'increment runs on its own'
        'past the Long range'  | 'Number' | Long.MAX_VALUE | [increment: 1]         | 'leaves the Number range'
        'huge exponent'        | 'Decimal' | 1.5    | [increment: '1e999999999']    | 'longer than the 1024 characters'
        'tiny exponent'        | 'Decimal' | 1.5    | [increment: '1e-999999999']   | 'longer than the 1024 characters'
        'huge on a Number'     | 'Number' | 1       | [increment: '1e999999999']    | 'longer than the 1024 characters'
    }

    def 'an increment on stored text that is not a number writes nothing and says to set a number first'() {
        given:
        seed('c', 'Number', 1)
        variables.c.nativeRow.value = 'garbage'
        when:
        def result = script.toolSetVariable([name: 'c', increment: 1])
        then:
        posts().isEmpty()
        result.success == false
        result.isError == true
        result.error.contains("'c' holds 'garbage', which is not a number")
        result.note.startsWith('Nothing was changed. Set a number with value first, then increment.')
    }

    def 'via dispatch: increment retries a lost race and succeeds'() {
        given:
        seed('c', 'Number', 1)
        racingWrites = 1
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 'c', increment: 2])
        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.previousValue == 101
        inner.value == 103
    }

    // -------- rename through POST /hub2/variables/rename --------

    def 'newName renames a hub variable, keeping its value'() {
        given:
        seed('old', 'Number', 7)
        when:
        def result = script.toolSetVariable([name: ' old', newName: 'new '])
        then:
        posts()*.body == [[name: 'old', newName: 'new']]
        posts()*.path == ['/hub2/variables/rename']
        result.success == true
        result.name == 'new'
        result.previousName == 'old'
        result.note.contains('variable:old')
        variables.new.sdk.value == 7
        !variables.containsKey('old')
    }

    def 'a rename the hub refuses returns its reason and changes nothing (#label)'() {
        given:
        seed('old', 'Number', 7)
        seed('taken', 'Number', 1)
        when:
        def result = script.toolSetVariable([name: 'old', newName: target])
        then:
        result.success == false
        result.isError == true
        result.error == "hub_set_variable: Hub Variables rename failed: ${message}".toString()
        result.note.startsWith('Nothing was changed: the hub refused the request.')
        variables.containsKey('old')
        where:
        label         | target    | message
        'name in use' | 'taken'   | 'A variable with this name already exists.'
        'bad name'    | 'bad[1]'  | 'Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >.'
    }

    def 'a rename of a variable gone from the hub model sends nothing'() {
        given:
        script.metaClass.getGlobalVar = { String n -> [name: n, type: 'integer', value: 1] }
        when:
        def result = script.toolSetVariable([name: 'ghost', newName: 'new'])
        then:
        posts().isEmpty()
        result.success == false
        result.isError == true
        result.error == "hub_set_variable: 'ghost' no longer exists on the hub, so nothing was written."
        result.note.startsWith('Nothing was changed.')
    }

    def 'a rename whose model read fails sends nothing'() {
        given:
        seed('old', 'Number', 7)
        endpointFailure = new RuntimeException('down')
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts().isEmpty()
        result.success == false
        result.error.contains('Could not read the Hub Variables model: down')
        result.note.startsWith('Nothing was changed; retry.')
    }

    def 'a rename with no apps using it reports no rule lists'() {
        given:
        seed('old', 'Number', 7, [], [[id: 2, label: 'All Devices']])
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts()*.path == ['/hub2/variables/rename']
        result.success == true
        !result.containsKey('rulesUpdated') && !result.containsKey('rulesStopped') && !result.containsKey('appsNotUpdated')
    }

    def 'a rename presses Done once on a running rule and checks its subscription moved'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:old', 'switch']])
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts()*.path == ['/hub2/variables/rename', '/installedapp/update/json']
        donePosts()[0].body == [id: '50', _action_update: 'Done', _cancellable: 'true']
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
        !result.containsKey('rulesStopped')
        apps['50'].subscriptions == ['variable:new', 'switch']
    }

    def 'a paused rule gets Done and stays paused; a stopped rule is left alone'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Paused'], [id: 51, label: 'Stopped']])
        app('50', 'Paused', [subscriptions: ['variable:old'], appState: [[name: 'paused', value: true]]])
        app('51', 'Stopped', [appState: [[name: 'stopped', value: 'true'], [name: 'paused', value: 'false']]])
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        donePosts()*.body*.id == ['50']
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Paused']]
        result.rulesStopped == [[id: '51', label: 'Stopped']]
        result.note.contains('Stopped rules in rulesStopped were left stopped')
    }

    def 'Done that changes a rule from running to paused is reported, and no button is pressed'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:old']])
        doneReply = { Map a -> a.subscriptions = ['variable:new']; a.appState = [[name: 'paused', value: true]]; [status: 200, data: '{}'] }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        donePosts().size() == 1
        posts().size() == 2
        result.success == false
        result.renamed == true
        result.rulesNotUpdated == [[id: '50', label: 'Porch', reason: 'Done left it paused (it was running); set it back with hub_call_rule']]
    }

    def 'an app that is not a Rule Machine rule refuses the rename without force: #label'() {
        given:
        seed('old', 'Number', 7, [[id: 60, label: 'Other']])
        app('60', 'Other', opts)
        when:
        script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'old' is used by apps whose handling of a rename is not verified: Other (id=60): ${reason}")
        ex.message.contains('Pass force=true to rename anyway')
        posts().isEmpty()
        variables.containsKey('old')
        where:
        label          | opts                                          | reason
        'Button Rule'  | [typeName: 'Button Rule-5.1']                 | 'not a Rule Machine rule'
        'Hub Mesh app' | [typeName: 'Hub Mesh']                        | 'not a Rule Machine rule'
        'other ns'     | [namespace: 'someone']                        | 'not a Rule Machine rule'
        'status fails' | [statusFailure: 'timeout']                    | 'its status page could not be read (timeout)'
        'flag garbled' | [appState: [[name: 'stopped', value: 'maybe']]] | 'its stopped and paused state could not be read'
    }

    def 'an app that is gone (its status page answers 404) counts as unverified'() {
        given:
        seed('old', 'Number', 7, [[id: 61, label: 'Gone']])
        when:
        script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Gone (id=61): not a Rule Machine rule')
        posts().isEmpty()
    }

    def 'force renames past a non-rule app and still updates the rules'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch'], [id: 60, label: 'Hub mesh']])
        app('50', 'Porch', [subscriptions: ['variable:old']])
        app('60', 'Hub mesh', [typeName: 'Hub Mesh'])
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new', force: true])
        then:
        donePosts()*.body*.id == ['50']
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
        result.appsNotUpdated == [[id: '60', label: 'Hub mesh']]
        result.note.contains('renamed past with force')
    }

    def 'unreadable usedBy refuses without force and renames with it'() {
        given:
        seed('old', 'Number', 7)
        variables.old.nativeRow.remove('usedBy')
        when:
        script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith("Could not read which apps use 'old'")
        posts().isEmpty()
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new', force: true])
        then:
        result.success == true
        result.note.contains('Which apps use the variable could not be read')
        posts()*.path == ['/hub2/variables/rename']
    }

    def 'a rule whose Done #label is reported as renamed but not updated, and Done is not resent'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch'], [id: 52, label: 'Hall']])
        app('50', 'Porch', [subscriptions: ['variable:old']])
        app('52', 'Hall', [subscriptions: ['variable:old']])
        doneReply = { Map a -> a.label == 'Porch' ? reply.call() : { a.subscriptions = ['variable:new']; [status: 200, data: '{}'] }.call() }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        donePosts()*.body*.id == ['50', '52']
        result.success == false
        result.isError == true
        result.renamed == true
        result.name == 'new'
        result.previousName == 'old'
        result.rulesUpdated == [[id: '52', label: 'Hall']]
        result.rulesNotUpdated == [[id: '50', label: 'Porch', reason: reason]]
        result.error.startsWith("hub_set_variable: renamed 'old' to 'new', but this rule may still listen on the old name: Porch (id=50): ")
        result.note.startsWith("The variable WAS renamed; do not rename it again. Open each rule in rulesNotUpdated and press Done (or Stop, then Start) so it listens on 'new'.")
        variables.containsKey('new')
        where:
        label                   | reply                                                                  | reason
        'is rejected (4xx)'     | { -> throw new HttpFailure(400, '{"message":"bad page"}') }            | 'its Done failed (bad page)'
        'answers 500 status'    | { -> [status: 500, data: ''] }                                         | 'its Done was rejected (HTTP 500)'
        'throws'                | { -> throw new RuntimeException('read timeout') }                       | 'its Done failed (read timeout)'
        'answers a login page'  | { -> [status: 200, data: '<html>login</html>'] }                        | "its Done answered with a page that is not the rule's response, so whether it ran is unknown"
        'leaves the old subscription' | { -> [status: 200, data: '{}'] }                                 | 'it still subscribes to variable:old after Done'
    }

    def 'the old-name check matches the exact event: variable:Foo is not variable:FooBar'() {
        given:
        seed('Foo', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:FooBar', 'variable:Foo2'], subscriptionsMove: false])
        when:
        def result = script.toolSetVariable([name: 'Foo', newName: 'Baz'])
        then:
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
    }

    def 'a rename to the current name is refused before any request; a case-only change is a rename'() {
        given:
        seed('Foo', 'Number', 7)
        when:
        script.toolSetVariable([name: 'Foo', newName: 'Foo'])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "newName is the variable's current name; nothing to rename."
        requests.isEmpty()
        when:
        def result = script.toolSetVariable([name: 'Foo', newName: 'foo'])
        then:
        result.success == true
        posts()*.body == [[name: 'Foo', newName: 'foo']]
    }

    def 'a protected app using the variable refuses the rename even with force: #label, force=#force'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', opts + [subscriptions: ['variable:old']])
        atomicStateMap.protectedAppsPolicy = [ids: ['50']]
        when:
        script.toolSetVariable([name: 'old', newName: 'new', force: force])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith("App 50 is protected: cannot rename hub variable 'old', which it uses.")
        posts().isEmpty()
        variables.containsKey('old')
        where:
        label            | opts                          | force
        'a rule'         | [:]                           | false
        'a rule'         | [:]                           | true
        'a non-rule app' | [typeName: 'Button Rule-5.1'] | false
        'a non-rule app' | [typeName: 'Button Rule-5.1'] | true
    }

    def 'an unprotected rule proceeds when another app is protected'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:old']])
        atomicStateMap.protectedAppsPolicy = [ids: ['77']]
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
    }

    def 'a rename whose reply is lost lists the running and paused rules that still need Done'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch'], [id: 51, label: 'Stopped'], [id: 52, label: 'Paused']])
        app('50', 'Porch', [subscriptions: ['variable:old']])
        app('51', 'Stopped', [appState: [[name: 'stopped', value: true]]])
        app('52', 'Paused', [subscriptions: ['variable:old'], appState: [[name: 'paused', value: true]]])
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
            throw new HttpFailure(500, '{"message":"boom"}')
        }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts()*.path == ['/hub2/variables/rename']
        result.success == false
        result.isError == true
        result.rulesPendingDone == [[id: '50', label: 'Porch'], [id: '52', label: 'Paused']]
        result.note.contains("If 'new' exists and 'old' does not, the rename landed: do not rename again.")
        result.note.contains("open each rule in rulesPendingDone and press Done so it listens on 'new'.")
        result.note.contains("If 'old' still exists, retry the rename.")
    }

    private Map formMap(String name) {
        def field = script.class.getDeclaredField(name)
        field.accessible = true
        field.get(null) as Map
    }

    // Kept form pages of a user rule and of an app that does not use the variable, and a too-large-page record.
    private void keepFormPages() {
        long later = System.currentTimeMillis() + 300000L
        Map kept = formMap('NATIVE_FORM_CONTEXTS')
        kept.clear()
        kept['a|50'] = [appId: 50L, page: [name: 'p'], expires: later]
        kept['b|50'] = [appId: 50L, page: [name: 'p'], expires: later]
        kept['a|77'] = [appId: 77L, page: [name: 'p'], expires: later]
        formMap('NATIVE_FORM_OVERSIZED').clear()
        formMap('NATIVE_FORM_OVERSIZED')['c|77'] = [appId: 77L, page: 'big', expires: later]
    }

    def 'a rename that may have landed drops every caller\'s kept form page of every app: #label'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        seed('taken', 'Number', 1)
        app('50', 'Porch', [subscriptions: ['variable:old']])
        keepFormPages()
        if (failure) {
            script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
                requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
                throw failure()
            }
        }
        when:
        script.toolSetVariable([name: 'old', newName: target])
        then:
        posts()*.path.contains('/hub2/variables/rename')
        formMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set
        formMap('NATIVE_FORM_OVERSIZED').keySet() == oversized as Set
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label             | target  | failure                                            | kept                     | oversized
        'it landed'       | 'new'   | null                                               | []                       | []
        'it answered 500' | 'new'   | { new HttpFailure(500, '{"message":"boom"}') }     | []                       | []
        'no reply came'   | 'new'   | { new RuntimeException('Read timed out') }         | []                       | []
        'it was refused'  | 'taken' | null                                               | ['a|50', 'b|50', 'a|77'] | ['c|77']
    }

    def 'a create that may have landed drops every caller\'s kept form page of every app: #label'() {
        given:
        keepFormPages()
        if (failure) {
            script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
                requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
                throw failure()
            }
        }
        rejectNames << 'Bad"Name'
        settingsMap.mcpLogLevel = 'error'
        def entries = script.initDebugLogs().entries
        entries.clear()
        when:
        try { call(script) } catch (IllegalArgumentException ignored) { }
        then:
        posts().size() == (written ? 1 : 0)
        formMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set
        formMap('NATIVE_FORM_OVERSIZED').keySet() == oversized as Set
        !kept || !entries.any { it.entry.message.startsWith('Dropped') }
        kept || entries.any { it.entry.level == 'info' && it.entry.message == "Dropped 3 kept form page(s) of every caller: a change to hub variable '${name}' may have landed".toString() }
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label                    | name       | written | failure                                        | kept                     | oversized | call
        'it landed'              | 'Fresh'    | true    | null                                           | []                       | []        | { s -> s.toolCreateVariable([confirm: true, name: 'Fresh', type: 'Number', value: 1]) }
        'a bulk item landed'     | 'Fresh'    | true    | null                                           | []                       | []        | { s -> s.toolCreateVariable([confirm: true, variables: [[name: 'Fresh', type: 'Number', value: 1]]]) }
        'it answered 500'        | 'Fresh'    | true    | { new HttpFailure(500, '{"message":"boom"}') } | []                       | []        | { s -> s.toolCreateVariable([confirm: true, name: 'Fresh', type: 'Number', value: 1]) }
        'no reply came'          | 'Fresh'    | true    | { new RuntimeException('Read timed out') }     | []                       | []        | { s -> s.toolCreateVariable([confirm: true, name: 'Fresh', type: 'Number', value: 1]) }
        'it was refused'         | 'Bad"Name' | true    | null                                           | ['a|50', 'b|50', 'a|77'] | ['c|77']  | { s -> s.toolCreateVariable([confirm: true, name: 'Bad"Name', type: 'Number', value: 1]) }
        'it failed validation'   | 'Fresh'    | false   | null                                           | ['a|50', 'b|50', 'a|77'] | ['c|77']  | { s -> s.toolCreateVariable([confirm: true, name: 'Fresh', type: 'Nope', value: 1]) }
    }

    def 'linking a variable to another source drops every caller\'s kept form page of every app unless the hub refused: #label'() {
        given:
        keepFormPages()
        seedLinked()
        relinkFailure = failure
        relinkLands = lands
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new'])
        then:
        result.success == lands
        formMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label              | lands | failure                                         | kept
        'it linked'        | true  | null                                            | []
        'it was not shown' | false | null                                            | []
        'no reply came'    | false | new RuntimeException('Read timed out')          | []
        'it was refused'   | false | new HttpFailure(400, '{"message":"Unknown"}')   | ['a|50', 'b|50', 'a|77']
    }

    // 'temp on Peer' is linked to temp on HUB-A, whose peer hub is named Peer, as is HUB-B: a replacement hub with the old one's name.
    private void seedLinked(List usedBy = []) {
        seed('temp on Peer', 'Number', 5, usedBy)
        variables['temp on Peer'].nativeRow += [linked: true, sourceIp: '10.0.0.2']
        meshJson = [localLinkedHubVariables: [[name: 'temp on Peer', sourceVarName: 'temp', sourceHubId: 'HUB-A', sourceHubName: 'Peer']],
                    availableLinkedHubVariables: [[hubId: 'HUB-A', name: 'new', hubName: 'Peer', linkedLocally: false], [hubId: 'HUB-B', name: 'temp', hubName: 'Peer', linkedLocally: false],
                                                  [hubId: 'HUB-C', name: 'temp', hubName: null, linkedLocally: false]],
                    hubList: [[hubId: 'HUB-A', name: 'Peer', hubVarNames: ['temp', 'new']]]]
        script.metaClass.hubInternalGetEncoded = { String path, int timeout = 30 ->
            requests << [method: 'GET', path: path]
            if (relinkLands) hubRelink(path.split('/')[3..5].collect { URLDecoder.decode(it, 'UTF-8') })
            if (relinkFailure) throw relinkFailure
            ''
        }
    }
    private Exception relinkFailure = null
    private boolean relinkLands = true

    // As measured on firmware 2.5.3: the hub deletes whatever has "<source> on <peer>", then renames the variable to it. The link
    // is gone when that was the variable itself.
    private void hubRelink(List parts) {
        def (String name, String hubId, String source) = parts
        String target = "${source} on ${meshJson.availableLinkedHubVariables.find { it.hubId == hubId }.hubName}"
        variables.remove(target)
        def row = variables[name]
        meshJson.localLinkedHubVariables.removeAll { it.name in [name, target] }
        if (row == null) return
        hubRename([name: name, newName: target])
        meshJson.localLinkedHubVariables << [name: target, sourceVarName: source, sourceHubId: hubId, sourceHubName: 'Peer']
    }

    private List relinks() { requests.findAll { it.path.startsWith('/hub2/updateLinkedHubVar/') } }

    @spock.lang.Unroll
    def 'linking to another source is refused before the call when the new name is taken: #label'() {
        given:
        seedLinked()
        if (other) seed(other, 'Number', 9)
        when:
        script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: hubId, meshSourceName: source, force: true])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        ex.message.contains('Nothing was changed')
        relinks().isEmpty()
        variables.containsKey('temp on Peer')
        where:
        label                            | other         | hubId   | source | needle
        'a peer with the same hub name'  | null          | 'HUB-B' | 'temp' | "would name it 'temp on Peer', which is its name now"
        'another variable has the name'  | 'new on Peer' | 'HUB-A' | 'new'  | "would name it 'new on Peer', which another variable has"
    }

    def 'a linked variable renamed first can then be linked to a peer with the same hub name'() {
        given:
        seedLinked()
        hubRename([name: 'temp on Peer', newName: 'spare'])
        meshJson.localLinkedHubVariables[0].name = 'spare'
        when:
        def result = script.toolSetVariable([name: 'spare', meshSourceHubId: 'HUB-B', meshSourceName: 'temp'])
        then:
        result.success == true
        result.name == 'temp on Peer'
        result.sourceHubId == 'HUB-B'
    }

    @spock.lang.Unroll
    def 'linking to another source sends nothing when #label'() {
        given:
        seedLinked()
        change.call(this)
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: hubId, meshSourceName: 'temp'])
        then:
        result.success == false
        result.error.contains(needle)
        result.note.contains('Nothing was changed')
        relinks().isEmpty()
        where:
        label                                 | hubId   | needle                             | change
        'the lists do not name the peer hub'  | 'HUB-C' | "do not name the hub that offers"  | { s -> }
        'the Hub Variables page is unreadable' | 'HUB-B' | 'Could not read the Hub Variables' | { s -> s.endpointFailure = new RuntimeException('timeout') }
        'the variable is gone'                | 'HUB-B' | 'no longer exists on the hub'      | { s -> s.hiddenFromModel << 'temp on Peer' }
    }

    def 'linking to another source presses Done on the rules that use the variable, and reports the lists of a rename'() {
        given:
        seedLinked([[id: 50, label: 'Porch'], [id: 51, label: 'Stopped']])
        app('50', 'Porch', [subscriptions: ['variable:temp on Peer']])
        app('51', 'Stopped', [appState: [[name: 'stopped', value: true]]])
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new'])
        then:
        donePosts()*.body*.id == ['50']
        apps['50'].subscriptions == ['variable:new on Peer']
        result.success == true
        result.name == 'new on Peer'
        result.previousName == 'temp on Peer'
        result.sourceName == 'new'
        result.linked == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
        result.rulesStopped == [[id: '51', label: 'Stopped']]
    }

    def 'a rule left on the old name after a link to another source is a failure that keeps the link facts'() {
        given:
        seedLinked([[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:temp on Peer'], subscriptionsMove: false])
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new'])
        then:
        donePosts().size() == 1
        result.success == false
        result.renamed == true
        result.name == 'new on Peer'
        result.sourceHubId == 'HUB-A'
        result.rulesNotUpdated*.id == ['50']
    }

    @spock.lang.Unroll
    def 'linking to another source is refused before the call for #label'() {
        given:
        seedLinked([[id: 50, label: 'Porch']])
        app('50', 'Porch', opts + [subscriptions: ['variable:temp on Peer']])
        atomicStateMap.protectedAppsPolicy = [ids: protectedIds]
        when:
        script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new', force: force])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        relinks().isEmpty()
        where:
        label                                | opts                          | protectedIds | force | needle
        'a protected rule'                   | [:]                           | ['50']       | false | 'App 50 is protected'
        'a protected rule, even with force'  | [:]                           | ['50']       | true  | 'App 50 is protected'
        'an app that is not a rule'          | [typeName: 'Button Rule-5.1'] | []           | false | 'Pass force=true to rename anyway'
    }

    def 'force links past an app that is not a rule and names it'() {
        given:
        seedLinked([[id: 60, label: 'Button']])
        app('60', 'Button', [typeName: 'Button Rule-5.1'])
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new', force: true])
        then:
        result.success == true
        result.appsNotUpdated == [[id: '60', label: 'Button']]
    }

    def 'a link whose outcome is not shown lists the rules that would still need Done'() {
        given:
        seedLinked([[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: ['variable:temp on Peer']])
        relinkLands = false
        relinkFailure = new RuntimeException('Read timed out')
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', meshSourceHubId: 'HUB-A', meshSourceName: 'new'])
        then:
        result.success == false
        result.rulesPendingDone == [[id: '50', label: 'Porch']]
        result.note.contains('open each rule in rulesPendingDone and press Done')
        donePosts().isEmpty()
    }

    @spock.lang.Unroll
    def 'a write to a linked variable says so, with a note when #label'() {
        given:
        seedLinked()
        change.call(meshJson)
        when:
        def set = script.toolSetVariable([name: 'temp on Peer', value: 7])
        def added = script.toolSetVariable([name: 'temp on Peer', increment: 1])
        then:
        [set, added].every { it.success == true && it.linked == true && (needle == null ? !it.containsKey('note') : it.note.contains(needle)) }
        added.value == 8
        where:
        label                                 | needle                                                        | change
        'never: the peer lists the source'    | null                                                          | { m -> }
        'the peer no longer lists the source' | "no longer lists its source 'temp' on Peer"                   | { m -> m.hubList[0].hubVarNames = ['new'] }
        'the peer row has no variable list'   | 'could not be checked'                                        | { m -> m.hubList[0].remove('hubVarNames') }
        'the variable has no link row'        | 'whether the peer hub still has its source could not be checked' | { m -> m.localLinkedHubVariables = [] }
        'the lists cannot be read'            | 'could not be checked'                                        | { m -> m.clear(); m.localLinkedHubVariables = null }
    }

    def 'a deleted source\'s note survives a share on the same call'() {
        given:
        seedLinked()
        meshJson.hubList[0].hubVarNames = []
        meshJson.sharedHubVariables = []
        relinkLands = false
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', value: 7, meshShared: false])
        then:
        result.success == true
        result.note.contains('no longer lists its source')
        result.note.contains('STALE local copy')
    }

    @spock.lang.Unroll
    def 'a failed share of a linked variable keeps the note about its gone source: #label'() {
        given: 'the hub answers a share of a linked variable but does not do it'
        seedLinked()
        meshJson.hubList[0].hubVarNames = []
        meshJson.sharedHubVariables = shared
        relinkLands = false
        relinkFailure = failure
        when:
        def result = script.toolSetVariable([name: 'temp on Peer', value: 7, meshShared: true])
        then:
        result.success == false
        result.valueApplied == 7
        result.linked == true
        result.note.contains('no longer lists its source')
        where:
        label                              | shared | failure
        'not shared'                       | []     | null
        'the call failed'                  | []     | new RuntimeException('Read timed out')
        'the call failed, list unreadable' | null   | new RuntimeException('Read timed out')
    }

    def 'via dispatch: linking to a taken name is an isError result (useGateways=#useGateways)'() {
        given:
        seedLinked()
        settingsMap.useGateways = useGateways
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 'temp on Peer', meshSourceHubId: 'HUB-B', meshSourceName: 'temp'])
        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('which is its name now')
        where:
        useGateways << [true, false]
    }

    def 'a Hub Mesh link that may have landed drops every caller\'s kept form page of every app: #label'() {
        given:
        keepFormPages()
        boolean done = false
        script.metaClass.hubInternalGetEncoded = { String path, int timeout = 30 ->
            requests << [method: 'GET', path: path]
            assert path == '/hub2/createLinkedHubVar/HUB-A/porch%20temp'
            if (takes) done = true
            if (failure) throw failure
            ''
        }
        meshJson = [sharedHubVariables: [], localLinkedHubVariables: [], availableLinkedHubVariables: [[hubId: 'HUB-A', name: 'porch temp', linkedLocally: false]]]
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30 ->
            assert path == '/hub2/hubMeshJson'
            if (done && unreadableAfter) return 'not json'
            JsonOutput.toJson(done
                ? [localLinkedHubVariables: [[name: 'porch temp on Peer', sourceVarName: 'porch temp', sourceHubId: 'HUB-A']], availableLinkedHubVariables: []]
                : meshJson)
        }
        if (alreadyLinked) meshJson = [localLinkedHubVariables: [[name: 'porch temp on Peer', sourceVarName: 'porch temp', sourceHubId: 'HUB-A']],
                                       availableLinkedHubVariables: [[hubId: 'HUB-A', name: 'porch temp', linkedLocally: true]]]
        when:
        def result = script.toolCreateVariable([confirm: true, meshSourceHubId: 'HUB-A', meshSourceName: 'porch temp'])
        then:
        result.success == succeeded
        (result.alreadyLinked == true) == alreadyLinked
        formMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label                                       | takes | unreadableAfter | failure                                | succeeded | kept
        'it linked'                                 | true  | false           | null                                   | true      | []
        'it linked with no reply'                   | true  | false           | new RuntimeException('Read timed out') | true      | []
        'the mesh list is unreadable afterwards'    | true  | true            | null                                   | true      | []
        'no reply and an unreadable mesh list'      | true  | true            | new RuntimeException('Read timed out') | false     | []
        'it was a silent no-op'                     | false | false           | null                                   | false     | ['a|50', 'b|50', 'a|77']
        'no reply, and not linked yet'              | false | false           | new RuntimeException('Read timed out') | false     | []
        'it was linked before the call'             | false | false           | null                                   | true      | ['a|50', 'b|50', 'a|77']
        alreadyLinked = label == 'it was linked before the call'
    }

    def 'a rename\'s drop of the kept form pages is logged at the default log level'() {
        given:
        settingsMap.mcpLogLevel = 'error'
        seed('old', 'Number', 7)
        keepFormPages()
        def entries = script.initDebugLogs().entries
        entries.clear()
        when:
        script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        entries.any { it.entry.level == 'info' && it.entry.message.startsWith('Dropped 3 kept form page(s)') && it.entry.message.contains("hub variable 'old'") }
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
    }

    def 'a failure to log the drop of the kept form pages does not fail the #label, and the pages are still dropped'() {
        given:
        settingsMap.mcpLogLevel = 'error'
        seed(name, 'Number', 7)
        keepFormPages()
        persistWrites = true
        // Recording a log entry reads the caller's label; at the default level only the drop's record gets that far,
        // and it runs right after the kept pages are cleared.
        List failedAfterDrop = []
        Map kept = formMap('NATIVE_FORM_CONTEXTS')
        script.callerClient = new LinkedHashMap([id: 'c1']) {
            Object get(Object key) {
                if (key == 'label') {
                    failedAfterDrop << kept.isEmpty()
                    throw new IllegalStateException('log buffer unavailable')
                }
                super.get(key)
            }
        }
        when:
        def result = call(script)
        then:
        noExceptionThrown()
        result.success != false && !result.error
        failedAfterDrop == [true]
        posts()*.path.any { it.startsWith(path) }
        formMap('NATIVE_FORM_CONTEXTS').isEmpty() && formMap('NATIVE_FORM_OVERSIZED').isEmpty()
        cleanup:
        script.callerClient = null
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label    | name      | path                     | call
        'rename' | 'old'     | '/hub2/variables/rename' | { s -> s.toolSetVariable([name: 'old', newName: 'new']) }
        'delete' | 'Counter' | '/hub2/variables/'       | { s -> s.toolDeleteHubVariable([confirm: true, name: 'Counter']) }
    }

    def 'a hub variable delete that may have landed drops every caller\'s kept form page of every app: #label'() {
        given:
        seed('Counter')
        keepFormPages()
        persistWrites = applied
        if (failure) {
            script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
                requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
                throw failure()
            }
        }
        if (checkFails) {
            script.metaClass.getGlobalVar = { String name ->
                if (posts()) throw new IllegalStateException('SDK read unavailable')
                variables[name]?.sdk
            }
        }
        when:
        script.toolDeleteHubVariable([confirm: true, name: 'Counter'])
        then:
        posts()*.path.any { it.startsWith('/hub2/variables/') }
        formMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set
        formMap('NATIVE_FORM_OVERSIZED').keySet() == oversized as Set
        cleanup:
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_OVERSIZED'].each { formMap(it).clear() }
        where:
        label                         | applied | failure                                        | checkFails | kept                     | oversized
        'it landed'                   | true    | null                                           | false      | []                       | []
        'it answered 500'             | true    | { new HttpFailure(500, '{"message":"boom"}') } | false      | []                       | []
        'no reply came'               | true    | { new RuntimeException('Read timed out') }     | false      | []                       | []
        'the check after it failed'   | true    | null                                           | true       | []                       | []
        'it was refused'              | true    | { new HttpFailure(400, '{"message":"no"}') }   | false      | ['a|50', 'b|50', 'a|77'] | ['c|77']
        'the variable is still there' | false   | null                                           | false      | ['a|50', 'b|50', 'a|77'] | ['c|77']
    }

    def 'after Done a rule is reported when #label'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: before])
        doneReply = { Map a -> a.subscriptions = after; [status: 200, data: '{}'] }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        result.success == false
        result.renamed == true
        result.rulesNotUpdated == [[id: '50', label: 'Porch', reason: reason]]
        where:
        label                                    | before                      | after              | reason
        'a triggered rule comes back with null'  | ['variable:old']            | null               | 'it does not subscribe to variable:new after Done'
        'it still subscribes to the old name'    | ['variable:old']            | ['variable:old']   | 'it still subscribes to variable:old after Done'
        'a triggered rule lacks the new name'    | ['variable:old', 'switch']  | ['switch']         | 'it does not subscribe to variable:new after Done'
    }

    def 'a rule that uses the variable only in an action needs no subscription after Done'() {
        given:
        seed('old', 'Number', 7, [[id: 50, label: 'Porch']])
        app('50', 'Porch', [subscriptions: null])
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        donePosts()*.body*.id == ['50']
        result.success == true
        result.rulesUpdated == [[id: '50', label: 'Porch']]
        apps['50'].subscriptions == null
    }

    def 'a DateTime set takes its kind from the model row it sends as expectedValue'() {
        given:
        seed('dt', 'DateTime', '2026-03-05T08:15:00.000+0000')
        variables.dt.sdk.value = '2026-03-05T99:99:99.999-9999'
        when:
        def result = script.toolSetVariable([name: 'dt', value: '2026-02-04T14:00'])
        then:
        result.success == true
        posts().size() == 1
        posts()[0].body.mode == 'datetime'
        posts()[0].body.expectedValue == '2026-03-05T08:15:00.000+0000'
    }

    def 'force without newName, or a non-boolean force, is refused before any request: #label'() {
        given:
        seed('old', 'Number', 7)
        when:
        script.toolSetVariable(args)
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(phrase)
        requests.isEmpty()
        where:
        label              | args                                          | phrase
        'with value'       | [name: 'old', value: 3, force: true]          | 'force applies only to a rename (newName)'
        'alone'            | [name: 'old', force: false]                   | 'force applies only to a rename (newName)'
        'not a boolean'    | [name: 'old', newName: 'n', force: 'yes']     | 'force must be a boolean'
    }

    def 'via dispatch: a rename refused for a non-rule app is an isError result'() {
        given:
        seed('old', 'Number', 7, [[id: 60, label: 'Other']])
        app('60', 'Other', [typeName: 'Button Rule-5.1'])
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 'old', newName: 'new'])
        then:
        response.error == null
        response.result.isError
        mcpDriver.parseInner(response).error.contains('Other (id=60): not a Rule Machine rule')
        posts().isEmpty()
    }

    def 'newName is refused before any request: #label'() {
        given:
        seed('old', 'Number', 7)
        stateMap.ruleVariables = [ruleOnly: 3]
        when:
        script.toolSetVariable(args)
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(phrase)
        posts().isEmpty()
        stateMap.ruleVariables == [ruleOnly: 3]
        where:
        label                 | args                                         | phrase
        'blank'               | [name: 'old', newName: '  ']                 | 'newName must be a non-blank string'
        'not a string'        | [name: 'old', newName: 5]                    | 'newName must be a non-blank string'
        'with a value'        | [name: 'old', newName: 'n', value: 1]        | 'newName runs on its own'
        'with increment'      | [name: 'old', newName: 'n', increment: 1]    | 'newName runs on its own'
        'with meshShared'     | [name: 'old', newName: 'n', meshShared: true] | 'newName runs on its own'
        'with a mesh source'  | [name: 'old', newName: 'n', meshSourceName: 's'] | 'newName runs on its own'
        'rule-engine name'    | [name: 'ruleOnly', newName: 'n']             | 'newName renames hub variables only'
    }

    def 'via dispatch: a rename to a name in use is an isError result'() {
        given:
        seed('old', 'Number', 7)
        seed('taken', 'Number', 1)
        when:
        def response = mcpDriver.callTool('hub_set_variable', [name: 'old', newName: 'taken'])
        then:
        response.error == null
        response.result.isError
        mcpDriver.parseInner(response).error.endsWith('A variable with this name already exists.')
    }

    // -------- review round 2: unknown outcomes, vanished rows, bounds --------

    def 'an increment whose update fails with a 500 on the first attempt does not retry'() {
        given:
        seed('c', 'Number', 1)
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
            throw new HttpFailure(500, '{"message":"boom"}')
        }
        when:
        def result = script.toolSetVariable([name: 'c', increment: 1])
        then:
        updates().size() == 1
        result.success == false
        result.isError == true
        result.error == 'hub_set_variable: Hub Variables update failed: boom'
        result.note.startsWith('The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.')
    }

    def 'an increment whose retry after a 409 fails with a 500 stops there'() {
        given:
        seed('c', 'Number', 1)
        int calls = 0
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
            calls++
            throw new HttpFailure(calls == 1 ? 409 : 500, '{"message":"x"}')
        }
        List logs = []
        script.metaClass.mcpLog = { String level, String component, String message -> logs << [level, message] }
        when:
        def result = script.toolSetVariable([name: 'c', increment: 1])
        then:
        updates().size() == 2
        result.success == false
        result.note.startsWith('The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.')
        logs.any { it[0] == 'debug' && it[1].contains('attempt 1 of 5') }
    }

    def 'an increment fails, writing nothing, when the Hub Variables page cannot be read'() {
        given:
        seed('c', 'Number', 1)
        endpointFailure = new RuntimeException('busy')
        when:
        def result = script.toolSetVariable([name: 'c', increment: 1])
        then:
        posts().isEmpty()
        result.success == false
        result.error.contains('Could not read the Hub Variables model: busy')
        result.note.startsWith('Nothing was changed')
    }

    def 'an increment on a stored Decimal too long to write out in digits writes nothing'() {
        given:
        seed('d', 'Decimal', 1.5)
        variables.d.nativeRow.value = '1e999999999'
        when:
        def result = script.toolSetVariable([name: 'd', increment: 1])
        then:
        posts().isEmpty()
        result.success == false
        result.error.contains('longer than 1024 characters')
        result.note.startsWith('Nothing was changed. Set a number with value first')
    }

    def '#tool on a #type variable gone from the Hub Variables page writes nothing'() {
        given: 'getGlobalVar still sees it, but the page no longer lists it'
        seed('v', type, initial)
        hiddenFromModel << 'v'
        when:
        def result = script.toolSetVariable([name: 'v'] + args)
        then:
        posts().isEmpty()
        result.success == false
        result.isError == true
        result.name == 'v'
        result.error == "hub_set_variable: 'v' no longer exists on the hub, so nothing was written."
        result.note.startsWith('Nothing was changed. List the variables with hub_list_variables')
        where:
        tool        | type       | initial                          | args
        'set'       | 'Number'   | 1                                | [value: 2]
        'set'       | 'Decimal'  | 1.5                              | [value: 2.5]
        'set'       | 'Boolean'  | true                             | [value: false]
        'set'       | 'String'   | 'a'                              | [value: 'b']
        'set'       | 'DateTime' | '2026-03-05T08:15:00.000+0000'   | [value: '2026-02-04T14:00']
        'increment' | 'Number'   | 1                                | [increment: 1]
        'increment' | 'Decimal'  | 1.5                              | [increment: 1]
    }

    def 'an increment on a #type variable whose page row holds no value says to set a number first'() {
        given:
        seed('v', type, initial)
        variables.v.nativeRow.value = null
        when:
        def result = script.toolSetVariable([name: 'v', increment: 1])
        then:
        posts().isEmpty()
        result.success == false
        result.error == "hub_set_variable: 'v' holds no value, so nothing was added."
        result.note.startsWith('Nothing was changed. Set a number with value first, then increment.')
        where:
        type      | initial
        'Number'  | 1
        'Decimal' | 1.5
    }

    def 'a set on a #type variable whose page row holds no value sends a null expectedValue, which the hub answers 409'() {
        given:
        seed('v', type, initial)
        variables.v.nativeRow.value = null
        when:
        def result = script.toolSetVariable([name: 'v', value: input])
        then:
        updates().size() == 1
        updates()[0].body.containsKey('expectedValue')
        updates()[0].body.expectedValue == null
        result.success == false
        result.error.contains("changed between this call's read and its write")
        where:
        type       | initial                        | input
        'Number'   | 1                              | 2
        'Decimal'  | 1.5                            | 2.5
        'Boolean'  | true                           | false
        'String'   | 'a'                            | 'b'
        'DateTime' | '2026-03-05T08:15:00.000+0000' | '2026-02-04T14:00'
    }

    def 'a non-JSON 2xx #label body is an unknown outcome, and nothing is retried'() {
        given:
        seed('c', 'Number', 1)
        postResponse = [_unparseable: true, message: 'hub returned a non-JSON body']
        when:
        def result = script.toolSetVariable([name: 'c'] + args)
        then:
        posts().size() == 1
        posts()[0].path == "/hub2/variables/${action}".toString()
        result.success == false
        result.isError == true
        result.error.startsWith("hub_set_variable: Hub Variables ${action}: the hub answered with a page that is not the Hub Variables response, so whether it applied the change is unknown".toString())
        result.note.startsWith(note)
        where:
        label       | args                | action   | note
        'update'    | [value: 5]          | 'update' | 'The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.'
        'increment' | [increment: 1]      | 'update' | 'The hub may or may not have applied the change; check the variable with hub_get_variable before retrying.'
        'rename'    | [newName: 'c2']     | 'rename' | "The hub may or may not have renamed it; check both 'c' and 'c2' with hub_get_variable before retrying."
    }

    def 'an impossible date on a DateTime set is refused before any request'() {
        given:
        seed('dt', 'DateTime', '2026-03-05T08:15:00.000+0000')
        when:
        script.toolSetVariable([name: 'dt', value: '2026-02-30T08:00'])
        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('is a DateTime with date and time')
        posts().isEmpty()
    }

    def 'a rename that fails with a 500 says to check both names'() {
        given:
        seed('old', 'Number', 7)
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            requests << [method: 'POST', path: path, body: new JsonSlurper().parseText(json)]
            throw new HttpFailure(500, '{"message":"boom"}')
        }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts().size() == 1
        result.success == false
        result.isError == true
        result.error == 'hub_set_variable: Hub Variables rename failed: boom'
        result.note.startsWith("The hub may or may not have renamed it; check both 'old' and 'new' with hub_get_variable before retrying.")
    }

    def 'a rename whose variable lookup throws writes nothing'() {
        given:
        script.metaClass.getGlobalVar = { String n -> throw new RuntimeException('busy') }
        when:
        def result = script.toolSetVariable([name: 'old', newName: 'new'])
        then:
        posts().isEmpty()
        result.success == false
        result.isError == true
        result.error.contains("could not read whether 'old' is a hub variable: busy")
        result.note.startsWith('Nothing was changed; retry.')
    }

    def 'a bulk create entry the hub refuses for its type says what the type takes'() {
        given:
        script.metaClass.hubInternalPostJson = { String path, String json, int timeout = 420 ->
            Map body = new JsonSlurper().parseText(json) as Map
            requests << [method: 'POST', path: path, body: body]
            if (body.name == 'flag') throw new HttpFailure(400, '{"message":"The value does not match the variable type."}')
            seed(body.name.toString(), 'Number', body.value.toLong())
            null
        }
        when:
        def result = script.toolCreateVariable([confirm: true, variables: [
            [name: 'flag', type: 'Boolean', value: 'yes'], [name: 'n', type: 'Number', value: 3]]])
        then:
        result.success == false
        result.createdCount == 1
        result.results[0].error == "Hub Variables create failed: The value does not match the variable type. 'flag' is a Boolean: send true or false."
        result.results[0].note.startsWith('Nothing was changed: the hub refused the request.')
        result.results[1].success == true
    }
}
