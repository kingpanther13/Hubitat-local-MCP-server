package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Unroll
import support.HubHttpException
import support.ToolSpecBase

/**
 * Spec for the Visual Rule Builder 2.0 save in hub_set_visual_rule (McpVisualRulesLib): one POST of
 * {name, ruleJson} per save, the result read from the hub's own answer with no read-back, a create that
 * fails validation or is not stored deleted again, a working rule's broken edit restored, and a rename
 * re-sending the stored document.
 *
 * The answer's keys (storedSuccessfully, activatedSuccessfully, validationErrors, validationIssues,
 * revision, referencedDeviceIds, activationError, storageError) follow the hub's VRB2 authoring guide
 * (resources/hub2-source/vrb2-authoring-guide.md, "Save response contract"); all are optional on the
 * wire. Hub API contracts otherwise as ToolVisualRulesSpec documents.
 */
class ToolVisualRule20Spec extends ToolSpecBase {

    private static final String CREATE_2_0 = '/installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/700'
    private static final String FORCE_DELETE = '/installedapp/forcedelete/801/quiet'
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

    private static Map graph(String action = 'turnOff') {
        [version: 1,
         nodes: [[id: 't1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns off']],
                 [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                 [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                 [id: 'a1', kind: 'action', type: action, config: [switches: [59]]]],
         edges: [[from: 't1', to: 'trigger-merge', port: 'next'],
                 [from: 'trigger-merge', to: 'decision', port: 'next'],
                 [from: 'decision', to: 'a1', port: 'true']]]
    }

    private void registerParent() {
        hubGet.register('/hub2/appsList') { params ->
            json([apps: [[key: 700, data: [id: 700, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false], children: []]]])
        }
    }

    private void stubRaw() {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            path.startsWith('/installedapp/createchild/') ? [status: 302, location: '/installedapp/configure/801', data: null] :
                    [status: 302, location: '/installedapp/list', data: null]
        }
    }

    /** Records each POST with its ruleJson string parsed, and answers with the next queued answer. */
    private void stubPosts(List answers) {
        def captured = posts
        def queue = new ArrayList(answers)
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            def body = new JsonSlurper().parseText(jsonBody)
            captured << [path: path, body: body, raw: jsonBody]
            def next = queue ? queue.remove(0) : null
            if (next instanceof Throwable) throw next
            next
        }
    }

    private void registerRule(int id, Map body) {
        hubGet.register("/app/ruleBuilder20Json/${id}") { json(body) }
    }

    // ==================== create ====================

    def "a 2.0 create posts the document once as a pretty-printed string and passes the hub's verdict through"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: true, validationErrors: [],
                    revision: 'r1', referencedDeviceIds: [59], graphDocument: graph()]])

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph(), confirm: true])

        then:
        result.success == true
        result.ruleId == 801
        result.version == '2.0'
        result.created == true
        result.activated == true
        result.revision == 'r1'
        result.referencedDeviceIds == [59]
        result.validationErrors == []
        !result.containsKey('graphDocument')
        rawPaths == [CREATE_2_0]
        posts.size() == 1
        posts[0].path == '/app/ruleBuilder20Json/801'
        posts[0].body.name == 'Hall'
        posts[0].body.ruleJson instanceof String
        posts[0].body.ruleJson.contains('\n')
        new JsonSlurper().parseText(posts[0].body.ruleJson) == graph()
    }

    def "a create the hub stores but does not activate for validation errors is deleted again"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false,
                    validationErrors: ["Action node 'a1' has unsupported type 'bogus'"],
                    validationIssues: [[nodeId: 'a1', field: 'type', message: 'unsupported']]]])
        hubGet.register('/installedapp/json/801') { throw new HubHttpException(404) }

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.error.contains('did not activate it')
        result.validationErrors == ["Action node 'a1' has unsupported type 'bogus'"]
        result.validationIssues[0].nodeId == 'a1'
        result.note.contains('was deleted again')
        result.note.contains('Fix the document')
        !result.containsKey('ruleId')
        !result.containsKey('activated')
        rawPaths == [CREATE_2_0, FORCE_DELETE]
    }

    def "a create whose cleanup leaves the rule behind names it for hub_delete_native_app"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([[success: true, storedSuccessfully: false, storageError: 'too large']])
        hubGet.register('/installedapp/json/801') { json([id: 801, name: '', type: 'Visual Rule Builder 2.0']) }

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph(), confirm: true])

        then:
        result.success == false
        result.error.contains('did not store it (too large)')
        result.storageError == 'too large'
        result.note.contains('hub_delete_native_app(appId=801')
        result.note.contains('Retry once the hub can store')
        !result.note.contains('validationErrors')
    }

    @Unroll
    def "a create whose answer cannot be read is cleaned up: #label"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([answer])
        hubGet.register('/installedapp/json/801') { throw new HubHttpException(404) }

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph(), confirm: true])

        then:
        result.success == false
        result.error.contains("answer could not be read")
        result.note.startsWith("The hub's answer to the save was lost.")
        result.note.contains('was deleted again')
        result.note.contains('Retry the create')
        !result.note.contains('Fix the document')
        rawPaths == [CREATE_2_0, FORCE_DELETE]

        where:
        label         | answer
        'empty'       | null
        'not JSON'    | [_unparseable: true, message: 'login page']
        'POST threw'  | new RuntimeException('timeout')
    }

    def "a create activated false with no validation errors keeps the rule and says why"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, activationError: 'scheduler busy', deviceTrackingError: 'not tracked']])

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph(), confirm: true])

        then:
        result.success == true
        result.activated == false
        result.activationError == 'scheduler busy'
        result.deviceTrackingError == 'not tracked'
        !result.containsKey('stored')
        result.note.contains('NOT activated: scheduler busy')
        rawPaths == [CREATE_2_0]
    }

    def "an answer without storedSuccessfully is stored unless success is false"() {
        given:
        enableWrite()
        registerParent()
        stubRaw()
        stubPosts([[success: true, name: 'Hall', validationErrors: []]])

        when:
        def result = script.toolSetVisualRule([name: 'Hall', definition: graph(), confirm: true])

        then:
        result.success == true
        !result.containsKey('activated')
    }

    // ==================== edit ====================

    def "an edit posts once, returns the previous document and does not read back"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: true, revision: 'r2']])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('turnOn'), confirm: true])

        then:
        result.success == true
        result.activated == true
        result.revision == 'r2'
        result.previousDefinition == graph()
        posts.size() == 1
        new JsonSlurper().parseText(posts[0].body.ruleJson) == graph('turnOn')
    }

    def "an edit of a paused rule keeps the builder's pause marker on the stored name"() {
        given:
        enableWrite()
        registerRule(31, [name: "Hall${PAUSED}", rulePaused: true, ruleJson: json(graph())])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', definition: graph('turnOn'), confirm: true])

        then:
        result.success == true
        result.name == 'Porch'
        result.note.contains('paused')
        posts.size() == 1
        posts[0].body.name == "Porch${PAUSED}"
    }

    def "a running rule whose new document is not activated is restored to its previous document and name"() {
        given:
        enableWrite()
        def storedJson = JsonOutput.prettyPrint(json(graph()))
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: storedJson, runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type'], revision: 8, referencedDeviceIds: [5]],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: true, revision: 9]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Renamed', definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.restored == true
        result.validationErrors == ['bad type']
        result.error.contains('bad type')
        result.note.contains('active again')
        result.activated == true
        result.name == 'Hall'
        result.revision == 9
        !result.containsKey('referencedDeviceIds')
        result.previousDefinition == graph()
        posts.size() == 2
        posts[1].body.name == 'Hall'
        posts[1].body.ruleJson == storedJson
    }

    def "a save-back whose answer is lost says whether the previous document went back is unknown"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   new RuntimeException('timeout')])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.restored == false
        result.note.contains('Whether the previous document was saved back is unknown')
        !result.containsKey('activated')
        result.note.contains('hub_get_visual_rule(ruleId=31)')
        posts.size() == 2
    }

    def "a save-back the hub refuses says the new document is an inactive draft and NOT running"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   [success: false, storedSuccessfully: false, storageError: 'disk full']])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.restored == false
        result.note.contains('disk full')
        result.note.contains('NOT running')
        result.activated == false
    }

    @Unroll
    def "a save-back the hub stores but does not activate says the previous document is not running and why (#field)"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: false, (field): value]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.restored == false
        result.note.contains('The previous document was saved back but is not running')
        result.note.contains(why)
        result.validationErrors == ['bad type']
        result.activated == false

        where:
        field              | value                              | why
        'activationError'  | 'scheduler busy'                   | 'scheduler busy'
        'validationErrors' | ["references missing device '59'"] | "references missing device '59'"
    }

    def "a running rule whose stored string is blank is rolled back with the hub's graphDocument"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: '', graphDocument: graph(), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.restored == true
        posts.size() == 2
        new JsonSlurper().parseText(posts[1].body.ruleJson) == graph()
    }

    def "a paused working rule whose new document fails validation is restored, still paused"() {
        given:
        enableWrite()
        registerRule(31, [name: "Hall${PAUSED}", rulePaused: true, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.success == false
        result.restored == true
        result.validationErrors == ['bad type']
        result.note.contains('still paused')
        !result.note.contains('active again')
        posts.size() == 2
        posts[1].body.name == "Hall${PAUSED}"
        new JsonSlurper().parseText(posts[1].body.ruleJson) == graph()
    }

    def "a rename the hub does not activate is undone and blames no document the caller sent"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, activationError: 'scheduler busy'],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', confirm: true])

        then:
        result.success == false
        result.restored == true
        result.name == 'Hall'
        result.error.contains('scheduler busy')
        !result.error.contains('new document')
        !result.note.contains('validationErrors')
        !result.note.contains('Fix the document')
        posts*.body.name == ['Porch', 'Hall']
    }

    def "a previous document too large for the response is left out and the edit's result kept"() {
        given: 'quotes and backslashes, which the response escapes twice'
        enableWrite()
        def big = graph()
        big.nodes[3].config.note = '"\\' * 20000
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(big), runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']],
                   [success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.ruleId == 31
        result.restored == true
        result.validationErrors == ['bad type']
        !result.containsKey('previousDefinition')
        result.previousDefinitionOmitted.contains('too large')
    }

    def "a rename of an active rule whose stored document no longer validates is refused before any write"() {
        given: 'its device was deleted after the rule was saved, so a re-save would stop the rule'
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []],
                          validationErrors: ["Node 't1' config.switches references missing device '59'"]])
        stubPosts([])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', confirm: true])

        then:
        result.success == false
        result.name == 'Hall'
        result.error.contains('Rename refused')
        result.error.contains("missing device '59'")
        result.note.contains('together with a definition')
        posts.isEmpty()
    }

    def "an edit the hub refuses for its size gives the hub's reason and no activation state"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: false, storedSuccessfully: false, activatedSuccessfully: false,
                    validationErrors: ['Rule JSON must be at most 100000 UTF-8 bytes; received 101427']]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('turnOn'), confirm: true])

        then:
        result.success == false
        result.error.contains('at most 100000 UTF-8 bytes')
        !result.containsKey('activated')
        posts.size() == 1
    }

    def "a definition holding a redaction marker is refused before any write"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph())])
        stubPosts([])
        def masked = graph()
        masked.nodes[3].config.notificationMessage = "http://hub/apps?access_token=${script._accessTokenRedactedMarker()}".toString()

        when:
        script.toolSetVisualRule([ruleId: 31, definition: masked, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('redaction marker')
        posts.isEmpty()
    }

    def "a JSON-string definition whose escapes decode to a redaction marker is refused before any write"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph())])
        stubPosts([])
        def masked = graph()
        masked.nodes[3].config.notificationMessage = script._appConfigRedactedMarker()
        String escaped = json(masked).replace('***redacted', '\\u002a\\u002a\\u002aredacted')

        when:
        script.toolSetVisualRule([ruleId: 31, definition: escaped, confirm: true])

        then:
        escaped.contains('u002aredacted')
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('redaction marker')
        posts.isEmpty()
    }

    def "a rule that was not running keeps the new document as an inactive draft"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: null])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ['bad type']]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('bogus'), confirm: true])

        then:
        result.success == true
        result.activated == false
        result.validationErrors == ['bad type']
        result.note.contains('inactive draft')
        !result.containsKey('restored')
        posts.size() == 1
    }

    def "an edit the hub does not store leaves the previous document and fails"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph()), runtimeGraph: [nodes: []]])
        stubPosts([[success: false, storedSuccessfully: false, storageError: 'too large']])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', definition: graph('turnOn'), confirm: true])

        then:
        result.success == false
        result.error.contains('too large')
        result.note.contains('unchanged')
        result.name == 'Hall'
        posts.size() == 1
    }

    def "an edit whose answer cannot be read fails and says to read the rule"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: json(graph())])
        stubPosts([null])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, definition: graph('turnOn'), confirm: true])

        then:
        result.success == false
        result.error.contains('unknown')
        result.note.contains('hub_get_visual_rule(ruleId=31)')
    }

    // ==================== rename ====================

    def "a rename re-sends the stored document string unchanged"() {
        given:
        enableWrite()
        def storedJson = JsonOutput.prettyPrint(json(graph()))
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: storedJson, runtimeGraph: [nodes: []]])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', confirm: true])

        then:
        result.success == true
        result.name == 'Porch'
        !result.containsKey('previousDefinition')
        posts[0].body == [name: 'Porch', ruleJson: storedJson]
    }

    def "a rename of a rule whose stored string is blank re-sends the hub's graphDocument"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: '', graphDocument: graph()])
        stubPosts([[success: true, storedSuccessfully: true, activatedSuccessfully: true]])

        when:
        script.toolSetVisualRule([ruleId: 31, name: 'Porch', confirm: true])

        then:
        new JsonSlurper().parseText(posts[0].body.ruleJson) == graph()
    }

    @Unroll
    def "a rename of a rule with no readable document writes nothing: #label"() {
        given:
        enableWrite()
        registerRule(31, [name: 'Hall', rulePaused: false, ruleJson: ruleJson])
        stubPosts([])

        when:
        def result = script.toolSetVisualRule([ruleId: 31, name: 'Porch', confirm: true])

        then:
        result.success == false
        result.error.contains(message)
        result.note.contains('with a definition')
        posts.isEmpty()

        where:
        label         | ruleJson | message
        'never saved' | ''       | 'no stored document yet'
        'unreadable'  | '{nope'  | 'could not be read'
    }
}
