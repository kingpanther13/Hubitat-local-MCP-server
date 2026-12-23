package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Unroll
import support.HubHttpException
import support.ToolSpecBase

/**
 * Spec for hub_get_visual_rule and hub_set_visual_rule (McpVisualRulesLib): the read of both builder
 * versions, the 1.0 conversion and refusals, the create route and the argument checks. The 2.0 save contract is in
 * ToolVisualRule20Spec; backup and restore in ToolVisualRuleRestoreSpec; listing in ToolListRmRulesSpec.
 *
 * Hub API contracts exercised here:
 *   GET  /hub2/appsList                          -> {apps:[{data:{id,name,type,disabled},children:[...]}]}
 *   GET  /app/ruleBuilder20Json/<id>             -> 2.0 rule {name,rulePaused,ruleJson:<JSON STRING>,validationErrors,...}
 *                                                   or {"success":false,...} for every other id
 *   GET  /app/ruleBuilderJson/<id>               -> raw state of ANY app ({} when nonexistent); only the
 *                                                   whenNodes+thenNodes shape identifies a 1.0 rule
 *                                                   (GET only: the 1.0 builder is read-only)
 *   GET  /installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/<id> -> 302 to the new child
 *   GET  /installedapp/forcedelete/<id>/quiet    -> delete
 *   GET  /installedapp/json/<id>                 -> {id,name,type,disabled,user}
 *
 * hubInternalGet routes through hubGet.register; hubInternalGetRaw and hubInternalPostJson are stubbed
 * per-test on script.metaClass.
 */
class ToolVisualRulesSpec extends ToolSpecBase {

    private static final String GRAPH_NOT_FOUND = '{"success":false,"message":"Internal error occurred"}'
    private static final String CREATE_2_0 = '/installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/700'
    private static final String PAUSED = " <span class='text-red'>(Paused)</span>"

    List rawPaths = []
    List posts = []

    def setup() {
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat']] }
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    private static String json(Object o) { JsonOutput.toJson(o) }

    private static Map classicDefinition() {
        [whenNodes: [[deviceIds: [59], switches: [59], switchEvent: 'Turns off', index: 0, triggerType: 'switch', type: 'when']],
         thenNodes: [[actionType: 'turnOff', deviceIds: [122], switches: [122], index: 0, type: 'then']],
         elseNodes: []]
    }

    private static Map graphDefinition() {
        [version: 1,
         nodes: [[id: 'n1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns off']],
                 [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                 [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                 [id: 'n2', kind: 'action', type: 'turnOff', config: [switches: [59]]]],
         edges: [[from: 'n1', to: 'trigger-merge', port: 'next'],
                 [from: 'trigger-merge', to: 'decision', port: 'next'],
                 [from: 'decision', to: 'n2', port: 'true']]]
    }

    private void registerAppsList(List children) {
        hubGet.register('/hub2/appsList') { params ->
            json([apps: [
                [key: 5, data: [id: 5, name: 'Rule Machine', type: 'Rule Machine 5.1', disabled: false], children: []],
                [key: 700, data: [id: 700, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false], children: children]
            ]])
        }
    }

    private void stubRaw(Integer newId) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (path.startsWith('/installedapp/createchild/')) {
                return newId == null ? [status: 200, location: null, data: '<html/>'] : [status: 302, location: "/installedapp/configure/${newId}", data: null]
            }
            [status: 302, location: '/installedapp/list', data: null]
        }
    }

    private void stubPostJson(Closure responder = null) {
        def captured = posts
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            captured << [path: path, body: new JsonSlurper().parseText(jsonBody)]
            responder ? responder.call(path, jsonBody) : null
        }
    }

    private void registerGraph(int id, Map body) {
        hubGet.register("/app/ruleBuilder20Json/${id}") { json(body) }
    }

    private void registerClassic(int id, Map body) {
        hubGet.register("/app/ruleBuilder20Json/${id}") { GRAPH_NOT_FOUND }
        hubGet.register("/app/ruleBuilderJson/${id}") { json(body) }
    }

    // ==================== hub_get_visual_rule ====================

    def "a 2.0 read returns the parsed document, version, activation and the hub's extras"() {
        given:
        registerGraph(31, [name: 'Hall', rulePaused: false, ruleJson: json(graphDefinition()), validationErrors: [],
                           revision: 'abc', referencedDeviceIds: [59], runtimeGraph: [nodes: []],
                           ruleApps: [[id: 5, label: "Other <span class='x'>rule</span>"]]])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.success == true
        result.ruleId == 31
        result.name == 'Hall'
        result.version == '2.0'
        result.paused == false
        result.activated == true
        result.definition == graphDefinition()
        result.revision == 'abc'
        result.validationErrors == []
        result.referencedDeviceIds == [59]
        result.ruleAppCount == 1
        !result.containsKey('ruleApps')
        !result.containsKey('format')
        !result.containsKey('editor')
    }

    def "includeRuleApps lists the run-rule targets with their labels cleaned"() {
        given:
        registerGraph(31, [name: 'Hall', rulePaused: false, ruleJson: json(graphDefinition()), ruleApps: [[id: 5, label: "Other <span class='x'>rule</span>"]]])

        when:
        def result = script.toolGetVisualRule([ruleId: 31, includeRuleApps: true])

        then:
        result.ruleApps == [[id: 5, label: 'Other rule']]
        !result.containsKey('ruleAppCount')
    }

    def "a paused 2.0 rule reads its bare name and keeps the hub's activated state"() {
        given:
        registerGraph(31, [name: "Hall${PAUSED}", rulePaused: true, ruleJson: json(graphDefinition()), runtimeGraph: [nodes: []]])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.name == 'Hall'
        result.paused == true
        result.activated == true
    }

    def "a stored draft with no runtime reads activated false with the hub's validation errors"() {
        given:
        registerGraph(31, [name: 'Hall', rulePaused: false, ruleJson: json(graphDefinition()), runtimeGraph: null,
                           validationErrors: ["Node 'n2' bad"], validationIssues: [[nodeId: 'n2', field: 'type', message: 'bad']]])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.activated == false
        result.validationErrors == ["Node 'n2' bad"]
        result.validationIssues[0].nodeId == 'n2'
    }

    def "the read prefers the hub's parsed graphDocument over the stored string"() {
        given:
        def doc = graphDefinition() + [edges: []]
        registerGraph(31, [name: 'Hall', rulePaused: false, ruleJson: '', graphDocument: doc])

        expect:
        script.toolGetVisualRule([ruleId: 31]).definition == doc
    }

    def "an unreadable stored document returns definitionError and the raw string"() {
        given:
        registerGraph(31, [name: 'Hall', rulePaused: false, ruleJson: '{not json'])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.success == true
        result.definition == null
        result.definitionError.contains('did not parse')
        result.ruleJson == '{not json'
    }

    def "a never-saved 2.0 rule reads a null definition with a note"() {
        given:
        registerGraph(31, [name: '', rulePaused: false, ruleJson: ''])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.definition == null
        result.note.contains('never saved')
    }

    def "a 1.0 read returns the node lists and keeps a literal pause suffix in its name"() {
        given:
        registerClassic(100, classicDefinition() + [name: 'Literal (Paused)', rulePaused: true])

        when:
        def result = script.toolGetVisualRule([ruleId: 100])

        then:
        result.success == true
        result.version == '1.0'
        result.name == 'Literal (Paused)'
        result.paused == true
        result.definition == classicDefinition()
        result.note.startsWith('The hub keeps Visual Rule Builder 1.0 rules read-only')
        !result.containsKey('activated')
    }

    def "an app that is not a Visual Rule names its real type and points at the rule tools"() {
        given:
        registerClassic(42, [broken: false, eval: []])
        hubGet.register('/installedapp/json/42') { json([id: 42, name: 'Porch', type: 'Rule-5.1']) }

        when:
        def result = script.toolGetVisualRule([ruleId: 42])

        then:
        result.success == false
        result.appType == 'Rule-5.1'
        result.note.contains('hub_get_rule')
        !result.containsKey('definition')
    }

    def "a missing app says so and points at hub_list_rules"() {
        given:
        registerClassic(9, [:])
        hubGet.register('/installedapp/json/9') { throw new HubHttpException(404) }

        when:
        def result = script.toolGetVisualRule([ruleId: 9])

        then:
        result.success == false
        result.error.contains('No installed app with id 9')
        result.note.contains('hub_list_rules')
    }

    def "an existence probe that throws reports could-not-be-determined"() {
        given:
        registerClassic(9, [:])
        hubGet.register('/installedapp/json/9') { throw new RuntimeException('timeout') }

        when:
        def result = script.toolGetVisualRule([ruleId: 9])

        then:
        result.success == false
        result.error.contains('could not be determined')
    }

    def "hub_get_visual_rule without ruleId throws"() {
        when:
        script.toolGetVisualRule([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('ruleId is required')
    }

    // ==================== hub_set_visual_rule: arguments, 1.0 conversion and refusals ====================

    @Unroll
    def "a bad definition is refused before any hub call: #label"() {
        given:
        enableWrite()
        stubRaw(801)
        stubPostJson()

        when:
        script.toolSetVisualRule([name: 'New', definition: definition, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        rawPaths.isEmpty()
        posts.isEmpty()

        where:
        label                 | definition                                                   | message
        'unknown 1.0 key'     | [whenNodes: [], thenNodez: []]                               | 'Unknown key(s) in the 1.0 definition: thenNodez'
        '1.0 list not a list' | [whenNodes: [], thenNodes: [a: 1]]                           | 'definition.thenNodes must be a list of 1.0 nodes'
        '1.0 node no type'    | [whenNodes: [[switches: [59]]]]                              | 'each with its triggerType'
        '1.0 node + config'   | [whenNodes: [[triggerType: 'switch', config: [switches: [59]]]]] | 'definition.whenNodes has a 1.0 node with a config object'
        'both shapes'         | classicDefinition() + [nodes: [], edges: []]                 | 'definition mixes 2.0 keys'
        'editor-form shape'   | [triggers: [], thenActions: []]                              | 'definition must be'
        'nodes not a list'    | [nodes: [a: 1], edges: []]                                   | 'definition.nodes must be a list'
        'JSON array string'   | '[1,2]'                                                      | 'definition must be'
        'invalid JSON string' | '{nope'                                                      | 'not valid JSON'
    }

    @Unroll
    def "argument checks throw before any hub call: #label"() {
        given:
        enableWrite()
        stubRaw(801)
        stubPostJson()

        when:
        script.toolSetVisualRule(args + [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        rawPaths.isEmpty()
        posts.isEmpty()

        where:
        label                 | args                                  | message
        'create without name' | [definition: graphDefinition()]       | 'name is required'
        'create without doc'  | [name: 'X']                           | 'definition is required'
        'paused as a string'  | [name: 'X', definition: graphDefinition(), paused: 'true'] | 'paused must be true or false'
        'paused as a number'  | [name: 'X', definition: graphDefinition(), paused: 1]      | 'paused must be true or false'
        'edit with nothing'   | [ruleId: 31]                          | 'Nothing to change'
        'edit with paused'    | [ruleId: 31, name: 'X', paused: true] | 'with hub_call_rule; nothing was written'
    }

    @Unroll
    def "a 1.0 rule is refused before writing: #label"() {
        given:
        enableWrite()
        registerClassic(31, stored)
        hubGet.register('/installedapp/json/31') { json([id: 31, name: 'R', type: 'Visual Rule Builder 1.0']) }
        stubPostJson()

        when:
        script.toolSetVisualRule([ruleId: 31, confirm: true] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Rule 31 is a Visual Rule Builder 1.0 rule; nothing was written')
        ex.message.contains('press Migrate to 2.0')
        posts.isEmpty()

        where:
        label               | args                            | stored
        'rename'            | [name: 'New']                   | classicDefinition() + [name: 'R', rulePaused: false]
        '2.0 document'      | [definition: graphDefinition()] | classicDefinition() + [name: 'R', rulePaused: false]
        'never-saved rule'  | [definition: graphDefinition()] | [:]
    }

    @Unroll
    def "a 1.0 definition sent as #form creates a 2.0 rule that does the same"() {
        given:
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }
        def classic = [
            whenNodes: [
                // index gives the order, which the list need not be in
                [index: 3, type: 'when', triggerType: 'sampleTrigger'],
                [index: 2, type: 'when', triggerType: 'timeIsBetween', triggerCondition: 'sunsetToSunrise'],
                [index: 4, type: 'when', kind: 'when', triggerType: 'daysOfWeek', daysOfWeek: [1]],
                [index: 1, type: 'when', triggerType: 'switchCondition', switches: [60], deviceIds: [60], switchState: 'on'],
                [index: 0, type: 'when', id: 'old', triggerType: 'switch', switches: [59], deviceIds: [59], switchEvent: 'Turns on',
                 description: 'Hall turns on', result: true]],
            thenNodes: [[index: 0, type: 'then', actionType: 'turnOn', switches: [122], deviceIds: [122]],
                        [index: 1, type: 'then', actionType: 'wait', minutes: 5, seconds: 0, predefinedColor: 'Red']],
            elseNodes: [[index: 0, type: 'else', actionType: 'turnOff', switches: [122], deviceIds: [122]]]]

        when:
        def result = script.toolSetVisualRule([name: 'Converted', definition: form == 'an object' ? classic : json(classic), confirm: true])

        then:
        result.success == true
        result.version == '2.0'
        result.convertedFrom == '1.0'
        result.conversionNotes.size() == 1
        result.conversionNotes[0].startsWith('Left out 1 unfinished 1.0 row')
        new JsonSlurper().parseText(posts[0].body.ruleJson) == [
            version: 1,
            nodes: [[id: 'trigger-1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns on']],
                    [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                    [id: 'decision', kind: 'decision', type: 'all', config: [conditions: [
                        [id: 'condition-1', type: 'switchCondition', config: [switches: [60], switchState: 'on']],
                        [id: 'condition-2', type: 'timeIsBetween', config: [triggerCondition: 'sunsetToSunrise']],
                        [id: 'condition-3', type: 'daysOfWeek', config: [daysOfWeek: [1]]]]]],
                    [id: 'then-1', kind: 'action', type: 'turnOn', config: [switches: [122]]],
                    [id: 'then-2', kind: 'action', type: 'wait', config: [minutes: 5, seconds: 0]],
                    [id: 'else-1', kind: 'action', type: 'turnOff', config: [switches: [122]]]],
            edges: [[from: 'trigger-1', to: 'trigger-merge', port: 'next'],
                    [from: 'trigger-merge', to: 'decision', port: 'next'],
                    [from: 'decision', to: 'then-1', port: 'true'],
                    [from: 'then-1', to: 'then-2', port: 'next'],
                    [from: 'decision', to: 'else-1', port: 'false']]]

        where:
        form << ['an object', 'a JSON string']
    }

    def "a 1.0 definition replaces a 2.0 rule's document, converted"() {
        given:
        enableWrite()
        registerGraph(31, [name: 'R', rulePaused: false, ruleJson: json(graphDefinition()), runtimeGraph: [:]])
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: classicDefinition(), confirm: true])

        then:
        result.success == true
        result.convertedFrom == '1.0'
        !result.containsKey('conversionNotes')
        result.previousDefinition == graphDefinition()
        new JsonSlurper().parseText(posts[0].body.ruleJson).nodes*.id == ['trigger-1', 'trigger-merge', 'decision', 'then-1']
    }

    def "a rule created paused is paused before its document is saved"() {
        given:
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        def order = []
        hubGet.register('/app/ruleBuilderPause/801/true') { order << 'pause'; '{"success":true}' }
        stubPostJson { path, body -> order << 'save'; [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), paused: true, confirm: true])

        then:
        result.success == true
        result.paused == true
        result.note.contains("hub_call_rule(action:'resume')")
        order == ['pause', 'save']
        posts[0].body.name == "New <span class='text-red'>(Paused)</span>"
    }

    def "a pause the hub answers with an error but applies does not fail the create"() {
        given: "what a hub on 2.5.3.158 answers for a rule never saved"
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        hubGet.register('/app/ruleBuilderPause/801/true') { '{"success":false,"message":"Internal error occurred"}' }
        registerGraph(801, [rulePaused: true, ruleJson: '', validationErrors: ['Rule JSON is empty']])
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), paused: true, confirm: true])

        then:
        result.success == true
        result.paused == true
        posts.size() == 1
        rawPaths == [CREATE_2_0]
    }

    @Unroll
    def "a rule that cannot be created paused (#label) is not saved and not left behind"() {
        given:
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        stubPostJson()
        hubGet.register('/app/ruleBuilderPause/801/true') { answer() }
        registerGraph(801, [rulePaused: false, ruleJson: ''])
        hubGet.register('/installedapp/json/801') { throw new HubHttpException(404) }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), paused: true, confirm: true])

        then:
        result.success == false
        result.error.contains(fragment)
        result.error.contains('its document was not saved')
        result.note.contains('app 801) was deleted again')
        posts.isEmpty()
        rawPaths == [CREATE_2_0, '/installedapp/forcedelete/801/quiet']

        where:
        label        | fragment         | answer
        'refused'    | 'nope'           | { '{"success":false,"message":"nope"}' }
        'no verdict' | 'still not paused' | { '{}' }
        'throws'     | 'Read timed out' | { throw new RuntimeException('Read timed out') }
    }

    def "an edit of an app that is not a Visual Rule writes nothing"() {
        given:
        enableWrite()
        registerClassic(42, [broken: false])
        hubGet.register('/installedapp/json/42') { json([id: 42, name: 'Porch', type: 'Rule-5.1']) }
        stubPostJson()

        when:
        def result = script.toolSetVisualRule([ruleId: 42, name: 'X', confirm: true])

        then:
        result.success == false
        result.appType == 'Rule-5.1'
        posts.isEmpty()
    }

    // ==================== create route ====================

    def "a create whose answer carries no id adopts the one fresh empty rule, without a second create"() {
        given:
        enableWrite()
        int reads = 0
        hubGet.register('/hub2/appsList') { params ->
            reads++
            def kids = reads == 1 ? [] : [[key: 802, data: [id: 802, name: '', type: 'Visual Rule Builder 2.0', disabled: false], children: []]]
            json([apps: [[key: 700, data: [id: 700, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false], children: kids]]])
        }
        hubGet.register('/installedapp/json/802') { json([id: 802, name: '', type: 'Visual Rule Builder 2.0']) }
        registerGraph(802, [name: '', rulePaused: false, ruleJson: ''])
        stubRaw(null)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        result.success == true
        result.ruleId == 802
        rawPaths == [CREATE_2_0]
    }

    def "a create whose answer carries no id and makes no new rule fails without creating again"() {
        given:
        enableWrite()
        registerAppsList([])
        stubRaw(null)
        stubPostJson()

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.error.contains('did not return its id')
        result.error.contains('hub_delete_native_app')
        rawPaths == [CREATE_2_0]
        posts.isEmpty()
    }

    @Unroll
    def "a create route the hub answers #status created nothing, so nothing is looked for"() {
        given:
        enableWrite()
        registerAppsList([])
        stubPostJson()
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            rawPaths << path
            throw new HubHttpException(status)
        }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.error.contains("refused the create route (HTTP ${status}); nothing was created")
        rawPaths == [CREATE_2_0]
        hubGet.calls.count { it.path == '/hub2/appsList' } == 1
        posts.isEmpty()

        where:
        status << [404, 405, 501]
    }

    def "a create on a hub that does not add the Visual Rules Builder app says how to install it"() {
        given:
        enableWrite()
        hubGet.register('/hub2/appsList') { json([apps: []]) }
        stubRaw(801)

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.error.contains('Automations -> Add Automation -> Visual Rules Builder')
        rawPaths == ['/installedapp/sysApp/Visual Rules Builder']
    }

    def "an empty answer from the app summary is unknown, not absent"() {
        given:
        registerClassic(9, [:])
        hubGet.register('/installedapp/json/9') { '' }

        when:
        def result = script.toolGetVisualRule([ruleId: 9])

        then:
        result.success == false
        result.error.contains('could not be determined')
    }

    def "the 2.0 save body is indented two spaces, as the builder's JSON.stringify(doc, null, 2)"() {
        expect:
        script._vrbPretty([a: [b: 1, c: ['x  y']]]) == '{\n  "a": {\n    "b": 1,\n    "c": [\n      "x  y"\n    ]\n  }\n}'
    }

    // ==================== read failures and never-saved rules ====================

    def "get and set report a rule read that throws, and set writes nothing"() {
        given:
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/31') { throw new RuntimeException('status code: 500') }
        stubPostJson()

        when:
        def read = script.toolGetVisualRule([ruleId: 31])
        def write = script.toolSetVisualRule([ruleId: 31, name: 'X', confirm: true])

        then:
        read.success == false
        read.error.contains('Could not read Visual Rule 31')
        write.success == false
        write.note.contains('Nothing was written')
        posts.isEmpty()
    }

    def "a 1.0 rule created and never saved reads an empty definition with a note"() {
        given:
        registerClassic(105, [:])
        hubGet.register('/installedapp/json/105') { json([id: 105, name: '', type: 'Visual Rule Builder 1.0']) }

        when:
        def result = script.toolGetVisualRule([ruleId: 105])

        then:
        result.success == true
        result.version == '1.0'
        result.paused == false
        result.definition == [whenNodes: [], thenNodes: [], elseNodes: []]
        result.note.startsWith('This rule has no document: it was never saved, or its stored state was cleared (a backup can bring it back). The hub keeps Visual Rule Builder 1.0 rules read-only')
    }

    def "a 2.0 rule whose read fails is reported unreadable, never as not a Visual Rule"() {
        given:
        enableWrite()
        registerClassic(106, [:])
        hubGet.register('/installedapp/json/106') { json([id: 106, name: 'Hall', type: 'Visual Rule Builder 2.0']) }
        stubPostJson()

        when:
        def read = script.toolGetVisualRule([ruleId: 106])
        def write = script.toolSetVisualRule([ruleId: 106, definition: graphDefinition(), confirm: true])

        then:
        read.success == false
        read.error.contains('Visual Rule 106 could not be read')
        !read.error.contains('not a Visual Rule')
        write.success == false
        write.error.contains('nothing was written')
        write.error.contains('Retry')
        posts.isEmpty()
    }

    @Unroll
    def "a failed #tool call is logged under its rule's app id, so a report scoped by nativeAppId finds it"() {
        expect:
        script._toolLogDetails(tool, 'hub_manage_rule_machine', [tool: tool, args: [ruleId: 500]]).appId == '500'

        where:
        tool << ['hub_set_visual_rule', 'hub_get_visual_rule']
    }

    // ==================== create reconcile ====================

    @Unroll
    def "a create with no id that cannot prove which rule it made refuses, with no save and no second create: #label"() {
        given:
        enableWrite()
        int reads = 0
        hubGet.register('/hub2/appsList') { params ->
            reads++
            if (reads > 1 && readFails) throw new RuntimeException('appsList timeout')
            json([apps: [[key: 700, data: [id: 700, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false],
                          children: reads == 1 ? [] : kids]]])
        }
        hubGet.register('/installedapp/json/802') { json([id: 802, name: name802, type: type802]) }
        hubGet.register('/app/ruleBuilder20Json/802') {
            if (graphThrows) throw new RuntimeException('status code: 500')
            json([name: name802, rulePaused: false, ruleJson: ruleJson802])
        }
        stubRaw(null)
        stubPostJson()

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.error.contains(message)
        result.error.contains('hub_list_rules')
        rawPaths == [CREATE_2_0]
        posts.isEmpty()

        where:
        label            | kids                         | readFails | graphThrows | name802 | type802                   | ruleJson802                 | message
        'two new rules'  | [child(802), child(803)]     | false     | false       | ''      | 'Visual Rule Builder 2.0' | ''                          | 'app(s) 802, 803 appeared'
        'one named'      | [child(802)]                 | false     | false       | 'Mine'  | 'Visual Rule Builder 2.0' | ''                          | 'none is provably'
        'one with a doc' | [child(802)]                 | false     | false       | ''      | 'Visual Rule Builder 2.0' | json(graphDefinition())     | 'none is provably'
        'other version'  | [child(802)]                 | false     | false       | ''      | 'Visual Rule Builder 1.0' | ''                          | 'none is provably'
        're-read fails'  | [child(802)]                 | true      | false       | ''      | 'Visual Rule Builder 2.0' | ''                          | 'whether a rule was created is unknown'
        'shell read fails' | [child(802)]               | false     | true        | ''      | 'Visual Rule Builder 2.0' | ''                          | 'whether a rule was created is unknown'
    }

    private static Map child(int id) {
        [key: id, data: [id: id, name: '', type: 'Visual Rule Builder 2.0', disabled: false], children: []]
    }

    def "a create with no id looks again after a pause and adopts the one fresh rule"() {
        given:
        enableWrite()
        int reads = 0
        hubGet.register('/hub2/appsList') { params ->
            reads++
            json([apps: [[key: 700, data: [id: 700, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false],
                          children: reads < 3 ? [] : [child(804)]]]])
        }
        hubGet.register('/installedapp/json/804') { json([id: 804, name: '', type: 'Visual Rule Builder 2.0']) }
        registerGraph(804, [name: '', rulePaused: false, ruleJson: ''])
        stubRaw(null)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        reads == 3
        result.success == true
        result.ruleId == 804
        rawPaths == [CREATE_2_0]
        posts.size() == 1
    }

    def "a create under a protected Visual Rules Builder parent throws before any write"() {
        given:
        enableWrite()
        settingsMap.protectedAppIds = ['700']
        atomicStateMap.protectedAppsPolicy = [ids: ['700']]
        registerAppsList([])
        stubRaw(801)
        stubPostJson()

        when:
        script.toolSetVisualRule([name: 'New', definition: graphDefinition(), confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('protected')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    // ==================== gates and dispatch ====================

    def "hub_set_visual_rule throws SAFETY CHECK FAILED when confirm is not provided"() {
        when:
        script.toolSetVisualRule([name: 'X', definition: classicDefinition()])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_set_visual_rule is blocked by the Write master via executeTool"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_set_visual_rule', [name: 'X', definition: classicDefinition(), confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    @Unroll
    def "hub_get_visual_rule via dispatch reads one rule (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        registerGraph(31, [name: "Hall${PAUSED}", rulePaused: true, ruleJson: json(graphDefinition())])

        when:
        def response = mcpDriver.callTool('hub_get_visual_rule', [ruleId: 31])

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.name == 'Hall'
        inner.paused == true
        inner.version == '2.0'

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_get_visual_rule dispatches through the #gateway gateway"() {
        given:
        settingsMap.useGateways = true
        registerClassic(100, classicDefinition() + [name: 'Classic', rulePaused: false])
        mcpDriver.pushBody([jsonrpc: '2.0', id: 215, method: 'tools/call',
                            params: [name: gateway, arguments: [tool: 'hub_get_visual_rule', args: [ruleId: 100]]]])

        when:
        script.handleMcpRequest()
        def inner = mcpDriver.parseInner(mcpDriver.parseResponseJson())

        then:
        inner.success == true
        inner.version == '1.0'

        where:
        gateway << ['hub_manage_rule_machine', 'hub_read_rules']
    }

    @Unroll
    def "hub_set_visual_rule via dispatch refuses #label as an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(message)

        where:
        label              | useGateways | args                                                                    | message
        'a missing confirm'| true        | [name: 'X', definition: [whenNodes: [], thenNodes: []]]                 | 'SAFETY CHECK FAILED'
        'a missing confirm'| false       | [name: 'X', definition: [whenNodes: [], thenNodes: []]]                 | 'SAFETY CHECK FAILED'
        'paused on an existing rule' | false | [ruleId: 31, paused: true, confirm: true]                       | 'paused'
        'an unknown 1.0 key' | false     | [name: 'X', definition: [whenNodes: [], thenNodez: []], confirm: true]  | 'Unknown key(s) in the 1.0 definition: thenNodez'
    }

    @Unroll
    def "hub_set_visual_rule via dispatch creates a 2.0 rule (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true, revision: 'r1'] }

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', [name: 'New', definition: graphDefinition(), confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.ruleId == 801
        inner.created == true
        inner.version == '2.0'
        inner.activated == true
        posts.size() == 1

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_set_visual_rule via dispatch returns a create the hub would not activate as isError with its validationErrors (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        hubGet.register('/installedapp/json/801') { throw new HubHttpException(404) }
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ["Node 'n2' bad type"]] }

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', [name: 'New', definition: graphDefinition(), confirm: true])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.validationErrors == ["Node 'n2' bad type"]
        inner.note.contains('was deleted again')
        rawPaths == [CREATE_2_0, '/installedapp/forcedelete/801/quiet']

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_set_visual_rule via dispatch accepts a definition sent as a JSON string (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        registerAppsList([])
        stubRaw(801)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', [name: 'New', definition: json(graphDefinition()), confirm: true])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.version == '2.0'
        new JsonSlurper().parseText(posts[0].body.ruleJson as String) == graphDefinition()

        where:
        useGateways << [true, false]
    }
}
