package server

import spock.lang.Unroll
import support.HubHttpException
import support.VisualRuleSpecBase

/**
 * hub_get_visual_rule and hub_set_visual_rule (McpVisualRulesLib): reads of enabled, disabled and never-saved
 * rules, the refusal of 1.0 and disabled rules, argument checks, the create route, the gates and dispatch. The save
 * itself is in ToolVisualRule20Spec, backup, delete and restore in ToolVisualRuleRestoreSpec, listing in
 * ToolListRmRulesSpec, hub_call_rule in ToolRunRmRuleSpec and health in ToolRuleHealthSpec. The hub's answers are
 * in VisualRuleSpecBase.
 */
class ToolVisualRulesSpec extends VisualRuleSpecBase {

    // ==================== hub_get_visual_rule ====================

    @Unroll
    def "a read returns the parsed document, version, activation and the hub's extras (paused=#paused)"() {
        given:
        registerRule(31, [rulePaused: paused, revision: 'abc', referencedDeviceIds: [59],
                          ruleApps: [[id: 5, label: "Other <span class='x'>rule</span>"]]])

        expect: 'a paused rule stays activated'
        script.toolGetVisualRule([ruleId: 31]) == [
            success: true, ruleId: 31, name: 'Hall', version: '2.0', paused: paused, definition: graph(), revision: 'abc',
            validationErrors: [], referencedDeviceIds: [59], activated: true, ruleAppCount: 1]

        where:
        paused << [false, true]
    }

    def "includeRuleApps lists the run-rule targets with their labels cleaned"() {
        given:
        registerRule(31, [ruleApps: [[id: 5, label: "Other <span class='x'>rule</span>"]]])

        when:
        def result = script.toolGetVisualRule([ruleId: 31, includeRuleApps: true])

        then:
        result.ruleApps == [[id: 5, label: 'Other rule']]
        !result.containsKey('ruleAppCount')
    }

    def "a stored draft with no runtime reads activated false with the hub's validation errors"() {
        given:
        registerRule(31, [runtimeGraph: null] + refusedVerdict().subMap(['validationErrors', 'validationIssues']))

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.activated == false
        result.validationErrors == refusedVerdict().validationErrors
        result.validationIssues[0].nodeId == 'a1'
    }

    def "the read prefers the hub's parsed graphDocument over the stored string"() {
        given:
        def doc = graph() + [edges: []]
        registerRule(31, [ruleJson: '', graphDocument: doc])

        expect:
        script.toolGetVisualRule([ruleId: 31]).definition == doc
    }

    def "an unreadable stored document returns definitionError and the raw string"() {
        given:
        registerRule(31, [ruleJson: '{not json'])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.success == true
        result.definition == null
        result.definitionError.contains('did not parse')
        result.ruleJson == '{not json'
    }

    def "a never-saved rule reads a null definition with a note"() {
        given:
        registerRule(31, [name: '', ruleJson: '', runtimeGraph: null])

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.success == true
        result.definition == null
        result.note.contains('never saved')
    }

    // ==================== disabled rules ====================

    @Unroll
    def "a disabled rule reads its document from its stored state and its name from the app list (paused=#paused)"() {
        given:
        registerDisabledRule(31, storedState(rulePaused: paused), "Hall${paused ? PAUSED_MARK : ''}")

        expect: 'activated is left out, because the stored state does not say'
        script.toolGetVisualRule([ruleId: 31]) == [success: true, ruleId: 31, name: 'Hall', version: '2.0', paused: paused,
                                                   disabled: true, definition: graph(), validationErrors: []]

        where:
        paused << [false, true]
    }

    def "a disabled rule that was never saved reads a null definition with a note"() {
        given:
        registerDisabledRule(31)

        when:
        def result = script.toolGetVisualRule([ruleId: 31])

        then:
        result.success == true
        result.disabled == true
        result.definition == null
        result.note.contains('never saved')
    }

    @Unroll
    def "a disabled rule whose stored state is #label is unreadable, never taken as never saved"() {
        given:
        enableWrite()
        registerDisabledRule(31)
        hubGet.register('/app/ruleBuilderJson/31') { answer() }

        when:
        def read = script.toolGetVisualRule([ruleId: 31])
        def write = script.toolSetVisualRule([ruleId: 31, name: 'X', confirm: true])

        then:
        read.success == false
        read.error.contains('Could not read Visual Rule 31')
        read.error.contains(why)
        write.success == false
        write.note.contains('Nothing was written')
        sent.isEmpty()

        where:
        label      | why            | answer
        'empty'    | 'empty body'   | { '' }
        'not JSON' | 'no JSON'      | { '<html>Login</html>' }
        'a list'   | 'no JSON'      | { '[]' }
        'lost'     | 'timed out'    | { throw new RuntimeException('Read timed out') }
    }

    @Unroll
    def "an edit of a disabled rule is refused before any write and logged (#label)"() {
        given:
        enableWrite()
        registerDisabledRule(31, storedState())

        when:
        def result = script.toolSetVisualRule([ruleId: 31, confirm: true] + args)

        then:
        result.success == false
        result.disabled == true
        result.error.contains('Visual Rule 31 is disabled')
        result.note.contains('hub_set_app_disabled(appId=31, disabled=false)')
        sent.isEmpty()
        warnings() == ["hub_set_visual_rule edit of rule 31 failed: ${result.error}".toString()]

        where:
        label         | args
        'rename'      | [name: 'New']
        'replacement' | [definition: graph('turnOn')]
    }

    // ==================== 1.0 rules ====================

    @Unroll
    def "a 1.0 rule is refused by #tool"() {
        given:
        enableWrite()
        registerClassicRule(31)

        when:
        script."${tool}"([ruleId: 31] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        isClassicRefusal(ex.message, 31)
        ex.message.contains('Nothing was changed')
        sent.isEmpty()

        where:
        tool                | args
        'toolGetVisualRule' | [:]
        'toolSetVisualRule' | [name: 'New', confirm: true]
        'toolSetVisualRule' | [definition: graph(), confirm: true]
    }

    // ==================== ids that are not a readable Visual Rule ====================

    def "an app that is not a Visual Rule names its real type, and an edit writes nothing"() {
        given:
        enableWrite()
        registerApp(42, 'Porch', 'Rule-5.1')
        hubGet.register('/app/ruleBuilder20Json/42') { NOT_READ }

        when:
        def read = script.toolGetVisualRule([ruleId: 42])
        def write = script.toolSetVisualRule([ruleId: 42, name: 'X', confirm: true])

        then:
        [read, write].every { it.success == false && it.appType == 'Rule-5.1' && it.note.contains('hub_get_rule') }
        !read.containsKey('definition')
        sent.isEmpty()
    }

    def "a missing app says so and points at hub_list_rules"() {
        given:
        registerGone(9)

        when:
        def result = script.toolGetVisualRule([ruleId: 9])

        then:
        result.success == false
        result.error.contains('No installed app with id 9')
        result.note.contains('hub_list_rules')
    }

    @Unroll
    def "an app summary that is #label leaves the app's existence undetermined"() {
        given:
        hubGet.register('/app/ruleBuilder20Json/9') { NOT_READ }
        hubGet.register('/installedapp/json/9') { answer() }

        when:
        def result = script.toolGetVisualRule([ruleId: 9])

        then:
        result.success == false
        result.error.contains('could not be determined')

        where:
        label   | answer
        'lost'  | { throw new RuntimeException('timeout') }
        'empty' | { '' }
    }

    def "an enabled 2.0 rule whose builder read answers no rule is unreadable, never not a Visual Rule"() {
        given:
        enableWrite()
        registerApp(31, 'Hall', TYPE_2_0)
        hubGet.register('/app/ruleBuilder20Json/31') { NOT_READ }

        when:
        def read = script.toolGetVisualRule([ruleId: 31])
        def write = script.toolSetVisualRule([ruleId: 31, definition: graph(), confirm: true])

        then:
        [read, write].every { it.success == false && it.error.contains('Visual Rule 31 could not be read') && it.error.contains('Retry') }
        !read.error.contains('not a Visual Rule')
        sent.isEmpty()
    }

    def "get and set report a rule read that throws, and set writes nothing"() {
        given:
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/31') { throw new HubHttpException(500) }

        when:
        def read = script.toolGetVisualRule([ruleId: 31])
        def write = script.toolSetVisualRule([ruleId: 31, name: 'X', confirm: true])

        then:
        read.success == false
        read.error.contains('Could not read Visual Rule 31')
        write.success == false
        write.note.contains('Nothing was written')
        sent.isEmpty()
        warnings()[-1].contains('edit of rule 31 failed: Could not read Visual Rule 31')
    }

    // ==================== arguments ====================

    def "hub_get_visual_rule without ruleId throws"() {
        when:
        script.toolGetVisualRule([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('ruleId is required')
    }

    @Unroll
    def "a bad argument throws before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolSetVisualRule(args + [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        sent.isEmpty()
        hubGet.calls.isEmpty()

        where:
        label                 | args                                              | message
        'create without name' | [definition: graph()]                             | 'name is required'
        'create without doc'  | [name: 'X']                                       | 'definition is required'
        'paused as a string'  | [name: 'X', definition: graph(), paused: 'true']  | 'paused must be true or false'
        'paused as a number'  | [name: 'X', definition: graph(), paused: 1]       | 'paused must be true or false'
        'edit with nothing'   | [ruleId: 31]                                      | 'Nothing to change'
        'edit with paused'    | [ruleId: 31, name: 'X', paused: true]             | 'with hub_call_rule; nothing was written'
        'a 1.0 definition'    | [name: 'X', definition: [whenNodes: [], thenNodes: []]] | 'must be a Visual Rule Builder 2.0 document'
        '1.0 on an edit'      | [ruleId: 31, definition: [whenNodes: [], thenNodes: []]] | 'must be a Visual Rule Builder 2.0 document'
        'nodes not a list'    | [name: 'X', definition: [nodes: [a: 1], edges: []]] | 'with nodes a list'
        'a JSON array'        | [name: 'X', definition: '[1,2]']                  | 'must be a Visual Rule Builder 2.0 document'
        'invalid JSON'        | [name: 'X', definition: '{nope']                  | 'not valid JSON'
    }

    // ==================== create route ====================

    @Unroll
    def "the new rule's id is read from the create route's Location (#location)"() {
        given:
        enableWrite()
        createLocation = location

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graph(), confirm: true])

        then:
        result.success == true
        result.ruleId == 801
        sent == ['create', 'check 801', 'save 801']

        where:
        location << ['http://127.0.0.1:8080/app/ruleBuilder20/801', '/app/ruleBuilder20/801']
    }

    @Unroll
    def "a create whose answer names no new rule (Location #location) fails, writes nothing more and is logged"() {
        given:
        enableWrite()
        createLocation = location

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graph(), confirm: true])

        then:
        result.success == false
        result.error.contains("did not return the new rule's id")
        result.note.contains("named 'New rule'")
        !result.containsKey('ruleId')
        sent == ['create']
        warnings() == ["hub_set_visual_rule create of 'New' failed: ${result.error}".toString()]

        where:
        location << [null, 'http://127.0.0.1:8080/installedapp/list']
    }

    def "a create route the hub does not serve fails with the hub's error"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            sent << path
            throw new HubHttpException(404)
        }

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: graph(), confirm: true])

        then:
        result.success == false
        result.error.contains('status code: 404')
        sent == [CREATE]
    }

    def "a create under a protected Visual Rules Builder app throws before any write"() {
        given:
        enableWrite()
        settingsMap.protectedAppIds = ['700']
        atomicStateMap.protectedAppsPolicy = [ids: ['700']]

        when:
        script.toolSetVisualRule([name: 'New', definition: graph(), confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('App 700 is protected')
        sent.isEmpty()
    }

    // ==================== gates and dispatch ====================

    def "hub_set_visual_rule throws SAFETY CHECK FAILED when confirm is not provided"() {
        when:
        script.toolSetVisualRule([name: 'X', definition: graph()])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_set_visual_rule is blocked by the Write master via executeTool"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_set_visual_rule', [name: 'X', definition: graph(), confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    @Unroll
    def "a failed #tool call is logged under its rule's app id, so a report scoped by nativeAppId finds it"() {
        expect:
        script._toolLogDetails(tool, 'hub_manage_rule_machine', [tool: tool, args: [ruleId: 500]]).appId == '500'

        where:
        tool << ['hub_set_visual_rule', 'hub_get_visual_rule']
    }

    @Unroll
    def "hub_get_visual_rule via dispatch reads a disabled rule and refuses a 1.0 one (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        registerDisabledRule(31, storedState(rulePaused: true), "Hall${PAUSED_MARK}")
        registerClassicRule(100)

        when:
        def response = mcpDriver.callTool('hub_get_visual_rule', [ruleId: 31])

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        with(mcpDriver.parseInner(response)) {
            success == true
            name == 'Hall'
            paused == true
            disabled == true
            version == '2.0'
        }

        when:
        response = mcpDriver.callTool('hub_get_visual_rule', [ruleId: 100])

        then:
        response.result.isError == true
        isClassicRefusal(mcpDriver.parseInner(response).error, 100)

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_get_visual_rule dispatches through the #gateway gateway"() {
        given:
        settingsMap.useGateways = true
        registerRule(31)
        mcpDriver.pushBody([jsonrpc: '2.0', id: 215, method: 'tools/call',
                            params: [name: gateway, arguments: [tool: 'hub_get_visual_rule', args: [ruleId: 31]]]])

        when:
        script.handleMcpRequest()
        def inner = mcpDriver.parseInner(mcpDriver.parseResponseJson())

        then:
        inner.success == true
        inner.version == '2.0'

        where:
        gateway << ['hub_manage_rule_machine', 'hub_read_rules']
    }

    @Unroll
    def "hub_set_visual_rule via dispatch refuses #label as an isError result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        registerClassicRule(100)
        registerDisabledRule(31, storedState())

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(message)
        sent.isEmpty()

        where:
        label                        | useGateways | args                                                                   | message
        'a missing confirm'          | true        | [name: 'X', definition: graph()]                                       | 'SAFETY CHECK FAILED'
        'a missing confirm'          | false       | [name: 'X', definition: graph()]                                       | 'SAFETY CHECK FAILED'
        'paused on an existing rule' | false       | [ruleId: 31, paused: true, confirm: true]                              | 'paused only applies to a new rule'
        'a 1.0 definition'           | false       | [name: 'X', definition: [whenNodes: [], thenNodes: []], confirm: true] | 'must be a Visual Rule Builder 2.0 document'
        'a 1.0 rule'                 | true        | [ruleId: 100, name: 'X', confirm: true]                                | 'Migrate a 1.0 rule page'
        'a disabled rule'            | true        | [ruleId: 31, name: 'X', confirm: true]                                 | 'Visual Rule 31 is disabled'
    }

    @Unroll
    def "hub_set_visual_rule via dispatch creates a rule from a definition sent as #form (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule',
            [name: 'New', definition: form == 'an object' ? graph() : json(graph()), confirm: true])

        then:
        response.error == null
        !response.result.isError
        with(mcpDriver.parseInner(response)) {
            success == true
            ruleId == 801
            created == true
            version == '2.0'
            activated == true
        }
        sent == ['create', 'check 801', 'save 801']
        parsed(saves[0].ruleJson) == graph()

        where:
        [useGateways, form] << [[true, false], ['an object', 'a JSON string']].combinations()
    }

    def "a document is saved with its non-English text as characters, not six-byte escapes"() {
        given:
        enableWrite()
        String text = "\u05e9\u05dc\u05d5\u05dd caf\u00e9 \ud83d\ude00 \\u05d0 \\\\u05d0 \"q\" \n\t\u007f end"
        Map document = graph()
        document.nodes[0].config.label = text

        when:
        def result = script.toolSetVisualRule([name: 'New', definition: document, confirm: true])

        then: 'the hub caps the text in bytes, and it stays valid JSON for the same document'
        result.success == true
        saves[0].ruleJson.contains('\u05e9\u05dc\u05d5\u05dd caf\u00e9 \ud83d\ude00 ')
        saves[0].ruleJson.contains('\\n\\t\\u007f end')
        parsed(saves[0].ruleJson) == document
    }

    def "half an emoji pair stays escaped, because it cannot be sent as UTF-8"() {
        expect:
        script._vrbText([a: 'x\ud83d', b: '\ude00\ud83d\ude00']) == '{"a":"x\\ud83d","b":"\\ude00\ud83d\ude00"}'
    }

    @Unroll
    def "hub_set_visual_rule via dispatch returns a create the hub's check refused as isError with its reasons (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        verdict = refusedVerdict()

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', [name: 'New', definition: graph('bogus'), confirm: true])
        def inner = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        inner.success == false
        inner.validationErrors == refusedVerdict().validationErrors
        inner.validationIssues == refusedVerdict().validationIssues
        inner.note.contains('was deleted again')
        sent == ['create', 'check 801', 'delete 801']

        where:
        useGateways << [true, false]
    }
}
