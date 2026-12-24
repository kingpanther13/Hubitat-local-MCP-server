package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.VisualRuleSpecBase

/**
 * How hub_set_visual_rule saves (McpVisualRulesLib): the hub checks the document with the rule app's own
 * validateRuleJson before anything is stored, a refused create leaves no rule behind, a refused edit changes
 * nothing, and the one save's own answer is the result, with no read-back. The hub's answers are in VisualRuleSpecBase.
 */
class ToolVisualRule20Spec extends VisualRuleSpecBase {

    def setup() { enableWrite() }

    private Map create(Map args = [:]) { script.toolSetVisualRule([name: 'Porch', definition: graph(), confirm: true] + args) }

    private Map edit(Map args) { script.toolSetVisualRule([ruleId: 31, confirm: true] + args) }

    // ==================== create ====================

    def "a create checks the document, saves it once and passes the hub's verdict through"() {
        given:
        saveAnswer = [revision: 'r1']

        when:
        def result = create()

        then:
        sent == ['create', 'check 801', 'save 801']
        result == [success: true, ruleId: 801, name: 'Porch', version: '2.0', created: true, paused: false, activated: true,
                   validationErrors: [], validationIssues: [], revision: 'r1', referencedDeviceIds: [59]]

        and: 'the text checked is the text saved, compact because the hub caps its size'
        saves == [[name: 'Porch', ruleJson: json(graph())]]
        checked == [saves[0].ruleJson]
        warnings().isEmpty()
    }

    def "a create the hub's check refuses saves nothing, deletes the empty rule and logs the reason"() {
        given:
        verdict = refusedVerdict()

        when:
        def result = create(definition: graph('bogus'), paused: true)

        then:
        sent == ['create', 'check 801', 'delete 801']
        result.success == false
        result.error == "The hub refused the document: Action node 'a1' has unsupported type 'bogus'. It was not saved."
        result.validationErrors == refusedVerdict().validationErrors
        result.validationIssues == refusedVerdict().validationIssues
        result.note.contains('app 801) was deleted again')
        result.note.contains('Fix the document')
        !result.containsKey('ruleId')
        warnings() == ["hub_set_visual_rule create of 'Porch' failed: ${result.error}".toString()]
    }

    @Unroll
    def "a check that gives no verdict (#label) refuses the create"() {
        given:
        verdict = answer

        when:
        def result = create()

        then:
        sent == ['create', 'check 801', 'delete 801']
        result.success == false
        result.error.contains(error)
        !result.containsKey('validationErrors')
        result.note.contains('Retry the create')
        !result.note.contains('Fix the document')
        warnings().size() == 1

        where:
        label            | answer                            | error
        'null'           | null                              | 'gave no verdict'
        'invalid, no why'| [valid: false]                    | 'gave no verdict'
        'an exception'   | new RuntimeException('app gone')  | 'could not check the document (app gone)'
    }

    def "a create whose app handle cannot be found is refused, not saved unchecked"() {
        given:
        script.metaClass.getChildAppsByParentId = { Long id -> [] }

        when:
        def result = create()

        then:
        result.error.contains('gave no verdict')
        sent == ['create', 'delete 801']
    }

    @Unroll
    def "a create whose checked document is still not saved (#label) is deleted again"() {
        given:
        saveAnswer = answer

        when:
        def result = create()

        then:
        sent == ['create', 'check 801', 'save 801', 'delete 801']
        result.success == false
        result.error.contains(error)
        result.note.contains('was deleted again')
        result.note.contains('Then retry the create')
        !result.containsKey('ruleId')
        !result.containsKey('activated')
        warnings()[-1].contains(error)

        where:
        label           | answer                                                                                          | error
        'storage error' | [success: false, storedSuccessfully: false, activatedSuccessfully: false, storageError: 'full'] | 'did not store it (full)'
        'refused again' | [success: false, storedSuccessfully: false, validationErrors: ['too big']]                      | 'did not store it (too big)'
        'no answer'     | null                                                                                            | 'could not be read (the hub\'s answer was empty)'
        'not JSON'      | [_unparseable: true, message: 'login page']                                                     | 'could not be read (login page)'
        'save threw'    | new RuntimeException('timeout')                                                                 | 'could not be read (the save request failed (timeout))'
    }

    def "a failed create whose rule cannot be deleted names it for hub_delete_native_app"() {
        given:
        verdict = refusedVerdict()
        deleteFails = true

        expect:
        create().note.contains('still exists; delete it with hub_delete_native_app(appId=801, confirm=true)')
    }

    def "a stored create the hub does not activate is kept and says why"() {
        given:
        saveAnswer = [activatedSuccessfully: false, activationError: 'scheduler busy', deviceTrackingError: 'not tracked']

        when:
        def result = create()

        then:
        result.success == true
        result.ruleId == 801
        result.activated == false
        result.activationError == 'scheduler busy'
        result.deviceTrackingError == 'not tracked'
        !result.containsKey('stored')
        result.note.contains('NOT activated: scheduler busy')
        sent == ['create', 'check 801', 'save 801']
    }

    def "a rule created paused is paused before its document is saved, under its plain name"() {
        when:
        def result = create(paused: true)

        then:
        sent == ['create', 'check 801', 'pause 801', 'save 801']
        result.success == true
        result.paused == true
        result.note.contains("hub_call_rule(action:'resume')")
        saves[0].name == 'Porch'
    }

    @Unroll
    def "a rule that cannot be created paused (#label) is not saved and not left behind"() {
        given:
        stubPause(801, true, answer)

        when:
        def result = create(paused: true)

        then:
        sent == ['create', 'check 801', 'pause 801', 'delete 801']
        result.success == false
        result.error.contains(error)
        result.error.contains('its document was not saved')

        where:
        label        | error                | answer
        'refused'    | 'nope'               | '{"success":false,"message":"nope"}'
        'no verdict' | 'no success verdict' | '{}'
        'throws'     | 'Read timed out'     | new RuntimeException('Read timed out')
    }

    // ==================== edit ====================

    @Unroll
    def "an edit checks and saves once, returns the previous document and leaves the pause state alone (paused=#paused)"() {
        given: "the builder read gives a paused rule's plain name; the hub keeps the marker itself"
        registerRule(31, [rulePaused: paused])
        saveAnswer = [revision: 'r2']

        when:
        def result = edit(definition: graph('turnOn'))

        then:
        sent == ['check 31', 'save 31']
        saves == [[name: 'Hall', ruleJson: json(graph('turnOn'))]]
        result.success == true
        result.name == 'Hall'
        result.activated == true
        result.revision == 'r2'
        result.previousDefinition == graph()
        !result.containsKey('stored')
        (result.note?.contains('rule is paused') ?: false) == paused
        hubGet.calls.count { it.path == '/app/ruleBuilder20Json/31' } == 1

        where:
        paused << [false, true]
    }

    @Unroll
    def "an edit the hub's check refuses (#label) posts nothing and keeps the rule's name and document"() {
        given:
        registerRule(31)
        verdict = answer

        when:
        def result = edit(name: 'Renamed', definition: graph('bogus'))

        then:
        sent == ['check 31']
        result.success == false
        result.name == 'Hall'
        result.error.contains(error)
        result.validationErrors == errors
        result.note.contains('keeps its name and document')
        !result.containsKey('activated')
        !result.containsKey('previousDefinition')
        !result.containsKey('stored')
        warnings() == ["hub_set_visual_rule edit of rule 31 failed: ${result.error}".toString()]

        where:
        label        | answer                       | errors                              | error
        'invalid'    | refusedVerdict()             | refusedVerdict().validationErrors   | "unsupported type 'bogus'"
        'no verdict' | null                         | null                                | 'gave no verdict'
        'throws'     | new RuntimeException('busy') | null                                | 'could not check the document (busy)'
    }

    def "an edit the hub does not store after its check gives the hub's reason and no activation state"() {
        given:
        registerRule(31)
        saveAnswer = [success: false, storedSuccessfully: false, activatedSuccessfully: false,
                      validationErrors: ['Rule JSON must be at most 100000 UTF-8 bytes; received 101427']]

        when:
        def result = edit(name: 'Porch', definition: graph('turnOn'))

        then:
        result.success == false
        result.error.contains('did not store the rule: Rule JSON must be at most 100000 UTF-8 bytes')
        result.name == 'Hall'
        result.note.contains('keeps its name and document')
        !result.containsKey('activated')
        !result.containsKey('previousDefinition')
        saves.size() == 1
        warnings()[-1].contains('at most 100000 UTF-8 bytes')
    }

    def "an edit whose answer is lost says the outcome is unknown and to read the rule"() {
        given:
        registerRule(31)
        saveAnswer = new RuntimeException('timeout')

        when:
        def result = edit(definition: graph('turnOn'))

        then:
        result.success == false
        result.error.contains('is unknown: the save request failed (timeout)')
        result.note.contains('hub_get_visual_rule(ruleId=31)')
        result.previousDefinition == graph()
        !result.containsKey('name')
    }

    def "a stored edit the hub does not activate succeeds with activated false"() {
        given:
        registerRule(31)
        saveAnswer = [activatedSuccessfully: false, activationError: 'scheduler busy']

        when:
        def result = edit(definition: graph('turnOn'))

        then:
        result.success == true
        result.activated == false
        result.note.contains('scheduler busy')
        sent == ['check 31', 'save 31']
    }

    def "a previous document too large for the response is left out and the edit's result kept"() {
        given: 'quotes and backslashes, which the response escapes twice'
        def big = graph()
        big.nodes[3].config.note = '"\\' * 20000
        registerRule(31, [ruleJson: json(big)])

        when:
        def result = edit(definition: graph('turnOn'))

        then:
        result.success == true
        result.activated == true
        !result.containsKey('previousDefinition')
        result.previousDefinitionOmitted.contains('too large')
    }

    @Unroll
    def "a definition holding a redaction marker is refused before any hub call (#form)"() {
        given:
        registerRule(31)
        def masked = graph()
        masked.nodes[3].config.notificationMessage = script._appConfigRedactedMarker()
        String escaped = json(masked).replace('***redacted', '\\u002a\\u002a\\u002aredacted')
        assert escaped.contains('u002aredacted')

        when:
        edit(definition: form == 'an object' ? masked : escaped)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('redaction marker')
        sent.isEmpty()

        where:
        form << ['an object', 'a JSON string that escapes it']
    }

    def "a masked access token inside a definition's text is refused too"() {
        given:
        def masked = graph()
        masked.nodes[3].config.notificationMessage = "http://hub/apps?access_token=${script._accessTokenRedactedMarker()}".toString()

        when:
        edit(definition: masked)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('redaction marker')
        sent.isEmpty()
    }

    // ==================== rename ====================

    @Unroll
    def "a rename re-sends the stored text unchanged under the plain new name (paused=#paused)"() {
        given:
        def stored = JsonOutput.prettyPrint(json(graph()))
        registerRule(31, [ruleJson: stored, rulePaused: paused])

        when:
        def result = edit(name: 'Porch')

        then:
        result.success == true
        result.name == 'Porch'
        !result.containsKey('previousDefinition')
        saves == [[name: 'Porch', ruleJson: stored]]
        sent == ['check 31', 'save 31']

        where:
        paused << [false, true]
    }

    def "a rename of a rule whose stored text is blank sends the hub's graphDocument"() {
        given:
        registerRule(31, [ruleJson: '', graphDocument: graph()])

        when:
        edit(name: 'Porch')

        then:
        parsed(saves[0].ruleJson) == graph()
    }

    def "a rename whose stored document no longer validates changes nothing and says how to rename it"() {
        given: 'its device was deleted after the rule was saved'
        registerRule(31)
        verdict = [valid: false, validationErrors: ["Node 't1' config.switches references missing device '59'"], validationIssues: []]

        when:
        def result = edit(name: 'Porch')

        then:
        result.success == false
        result.name == 'Hall'
        result.error.contains("missing device '59'")
        result.note.contains('together with a definition')
        saves.isEmpty()
    }

    def "a rename of a rule that was never saved is refused before any write"() {
        given:
        registerRule(31, [ruleJson: '', runtimeGraph: null])

        when:
        def result = edit(name: 'Porch')

        then:
        result.success == false
        result.error.contains('no stored document yet')
        result.note.contains('with a definition')
        sent.isEmpty()
        warnings().size() == 1
    }
}
