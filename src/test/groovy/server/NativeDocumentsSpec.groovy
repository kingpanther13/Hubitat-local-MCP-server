package server

import groovy.json.JsonOutput
import support.ToolSpecBase
import support.TestChildApp
import spock.lang.Shared

class NativeDocumentsSpec extends ToolSpecBase {
    @Shared TestChildApp serverApp = new TestChildApp(id: 7L, label: 'MCP')

    void setupSpec() { appExecutor.getApp() >> serverApp }

    List events
    List renders
    Map pageBody
    Map nativeState
    boolean failAction
    Boolean broken
    Map lifecycle
    Map typedSettings
    List statusSettings
    // Rule Machine's per-line text, by 'conditionLabelN:<id>:<trigger>' or 'thisActionLabel:<id>' ('' for a condition or trigger
    // whose device is gone); any other line draws as its own key. labelCalls holds each call made.
    Map lineTexts
    List mainSections = [[body: []]]
    List labelCalls

    void setup() {
        statusSettings = []
        lineTexts = [:]
        labelCalls = []
        events = []
        renders = []
        pageBody = null
        failAction = false
        broken = false
        // Rule Machine stores the type of every action row except ELSE, END-IF and END-REP.
        typedSettings = ['actType.3': 'messageActs', 'actType.1': 'messageActs']
        lifecycle = [stopped: false, paused: false]
        nativeState = [actionList: ['3', '1'], actions: ['3': [method: 'getLogMsg'], '1': [method: 'getLogMsg']],
                       capabsfalse: ['4': 'Switch is on'], capabstrue: ['5': 'Switch changed'], eval: ['0': ['4']], ndx: 6, actNdx: 4,
                       allLocalVars: [counter: [type: 'integer', value: 0]]]
        settingsMap.enableMandatoryBPS = false
        // Snapshot behavior has dedicated NativeRuleEditBackupSpec coverage.
        settingsMap.backupBeforeRuleEdits = false
        stateMap.lastBackupTimestamp = 1234567890000L
        script.metaClass.getAppByAppId = { Long id -> id == 28L ? [id: 28L, appType: [namespace: 'hubitat', name: 'Rule Machine']] : [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Rule-5.1'], installed: true] }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean retry = false -> events << 'create'; [status: 302, location: '/installedapp/configure/42'] }
        def spec = this
        script.metaClass._nrHandle = { Long id ->
            if (id != 42L) throw new IllegalArgumentException('missing rule')
            def child = new NativeDocumentChild(events, lifecycle, nativeState.allLocalVars, typedSettings)
            // The rule's own broken() check, which health reads in place of the compiled flag.
            child.brokenCheck = { -> spec.broken }
            child.mainSections = spec.mainSections
            child.stateOf = { -> spec.nativeState }
            child.lineText = { String method, List args ->
                spec.labelCalls << ([method] + args)
                String line = ([method] + args).join(':')
                def text = spec.lineTexts.getOrDefault(line, line)
                text instanceof Closure ? text() : text
            }
            child
        }
        script.metaClass._nrState = { Long id -> [:] + nativeState }
        script.metaClass._nmUpsertAction = { Long id, Map value -> events << 'action'; [success: !failAction, partial: failAction, id: '6'] }
        script.metaClass._nmUpsertCondition = { Long id, boolean trigger, Map value -> events << (trigger ? 'trigger' : 'condition'); [success: true, id: '7'] }
        script.metaClass._nmSetExpression = { Long id, Object expressionId, List tokens -> events << 'expression'; [success: true] }
        script.metaClass._nmLocal = { Long id, String op, String name = null, Object value = null, String type = null -> events << 'variable'; [success: true] }
        script.metaClass._nmDeleteRow = { Long id, String part, Object row -> events << ('delete:' + part + ':' + row); [success: true] }
        script.metaClass._nmOrderActions = { Long id, List ids -> events << 'order'; [success: true] }
        script.metaClass._nmAddTerminator = { Long id, String subtype -> events << 'terminator'; [success: true] }
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'flag', type: 'bool', multiple: false, value: false], [name: 'count', type: 'number', value: 0]]]) }
        // /app/ruleBuilderJson serializes the rule's whole state, and statusJson lists the same state as appState rows.
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + [broken: broken] + lifecycle) }
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([eventSubscriptions: lifecycle.stopped ? [] : [[name: 'switch']], scheduledJobs: [],
            installedApp: [id: 42, label: 'Doc rule', disabled: false, installed: true, appType: [name: 'Rule-5.1', namespace: 'hubitat']],
            appSettings: statusSettings + (typedSettings.useST == true ? [[name: 'useST', type: 'bool', value: 'true', deviceIdsForDeviceList: [], deviceList: null]] : []), appState: (nativeState + lifecycle).collect { k, v -> [name: k, value: v] }]) }
        hubGet.register('/installedapp/configure/json/42') { q -> renders << 'mainPage'; pageJson() }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false -> events << [path: path, body: body]; lifecycle.stopped = false; lifecycle.paused = false; [status: 200] }
    }

    // The rule's main page as /installedapp/configure/json renders it.
    private String pageJson() {
        JsonOutput.toJson([app: [id: 42, label: 'Doc rule', name: 'Rule-5.1', disabled: false, appType: [namespace: 'hubitat', name: 'Rule-5.1']],
            configPage: [name: 'mainPage', sections: [[title: '', input: [], body: pageBody ? [pageBody] : []]]],
            settings: [useST: typedSettings.useST == true]])
    }

    private Map logChange() {
        [part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg',
            fields: [[name: 'logmsg.#', type: 'textarea', value: 'Document fixture']]]]
    }

    def 'paged native reads concatenate complete ordered actions maps and typed settings without persistence'() {
        given:
        nativeState.capabsfalse = ['9': 'nine', '2': 'two', '10': 'ten']
        lineTexts = ['conditionLabelN:9:false': 'nine', 'conditionLabelN:2:false': 'two', 'conditionLabelN:10:false': 'ten',
                     'thisActionLabel:3': 'Log: three', 'thisActionLabel:1': 'Log: one']
        // The mapped transport probes header support before dispatching a tool.
        script.jsonRpcResult(0, [:])
        def beforeAtomic = [:] + atomicStateMap
        def beforeState = [:] + stateMap
        when:
        def actionPages = (0..1).collect { offset -> script.toolSetRule([operation: 'read', ruleId: 42,
            args: [sections: ['actions'], cursor: offset.toString(), limit: 1]]) }
        def conditionPages = (0..2).collect { offset -> script.toolSetRule([operation: 'read', ruleId: 42,
            args: [sections: ['conditions'], cursor: offset.toString(), limit: 1]]) }
        def settingPages = (0..1).collect { offset -> script.toolSetRule([operation: 'read', ruleId: 42,
            args: [sections: ['settings'], cursor: offset.toString(), limit: 1]]) }
        then:
        actionPages.collectMany { it.actions }*.id == ['3', '1']
        conditionPages.collectMany { it.conditions.keySet().toList() } == ['10', '2', '9']
        conditionPages.collectEntries { it.conditions } == nativeState.capabsfalse
        settingPages.collectMany { it.settings }*.name == ['count', 'flag']
        settingPages[0].settings[0].value == 0
        settingPages[1].settings[0].value == false
        [actionPages, conditionPages, settingPages].every { pages ->
            pages.collect { it.page.revision }.unique().size() == 1 && (pages[0].page.revision ==~ /[0-9a-f]{64}/) &&
                pages[0].page.total == pages.size() && pages[0].nextCursor == '1' && pages.last().nextCursor == null
        }
        atomicStateMap == beforeAtomic
        stateMap == beforeState
        events.empty
    }

    def 'paged read revisions cover data outside the current page and canonicalize map insertion order'() {
        given:
        nativeState.capabsfalse = ['2': 'two', '1': 'one']
        when:
        def first = script.toolGetRuleDocument([ruleId: 42, sections: ['conditions'], limit: 1])
        nativeState.capabsfalse = ['1': 'one', '2': 'two']
        def reordered = script.toolGetRuleDocument([ruleId: 42, sections: ['conditions'], limit: 1])
        nativeState.capabsfalse['2'] = 'changed outside page'
        def changed = script.toolGetRuleDocument([ruleId: 42, sections: ['conditions'], limit: 1])
        then:
        first.conditions == reordered.conditions && first.conditions == changed.conditions
        first.page.revision == reordered.page.revision
        first.page.revision != changed.page.revision
        first.page.offset == 0 && first.page.limit == 1
        !script.toolGetRuleDocument([ruleId: 42, sections: ['conditions']]).containsKey('page')
    }

    def 'paging defaults return an explicit final cursor including an empty section'() {
        given:
        nativeState.actions = [:]
        nativeState.actionList = []
        when:
        def result = script.toolGetRuleDocument([ruleId: 42, sections: ['actions'], cursor: ''])
        then:
        result.actions == []
        result.page.offset == 0
        result.page.limit == 50
        result.page.total == 0
        result.containsKey('nextCursor') && result.nextCursor == null
        !result.page.containsKey('next_offset')
    }

    def 'invalid document paging refuses before native rendering or reads'() {
        given:
        script.metaClass._nrHandle = { Long id -> throw new AssertionError('invalid paging must not access native app') }
        when:
        script.toolSetRule([operation: 'read', ruleId: 42, args: args])
        then:
        thrown(IllegalArgumentException)
        where:
        args << [[limit: 1], [sections: [], limit: 1], [sections: ['actions', 'settings'], cursor: ''],
            [sections: ['actions'], cursor: '-1'], [sections: ['actions'], cursor: 'bad'],
            [sections: ['actions'], cursor: true], [sections: ['actions'], cursor: 0.5],
            [sections: ['actions'], offset: 0],
            [sections: ['actions'], limit: 0], [sections: ['actions'], limit: 101],
            [sections: ['actions'], limit: false], [sections: ['actions'], limit: 1.5]]
    }

    def 'cursor at or beyond section end refuses instead of returning a misleading empty page'() {
        when:
        script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['actions'], cursor: cursor]])
        then:
        thrown(IllegalArgumentException)
        where:
        cursor << ['2', '99', '2147483648']
    }

    def 'byte bounded pages account for unicode and JSON text escaping without dropping rows'() {
        given:
        String text = ('\u263a"\\\n' * 90)
        nativeState.capabsfalse = ['1': text, '2': text, '3': text]
        ['1', '2', '3'].each { lineTexts['conditionLabelN:' + it + ':false'] = text }
        def unpaged = script.toolGetRuleDocument([ruleId: 42, sections: ['conditions']])
        script.metaClass._responseSizeLimitBytes = { -> 5000 }
        List pages = []
        String cursor = ''
        when:
        while (cursor != null) {
            def result = script.toolSetRule([operation: 'read', ruleId: 42,
                args: [sections: ['conditions'], cursor: cursor, limit: 3]])
            pages << result
            cursor = result.nextCursor
        }
        then:
        JsonOutput.toJson(unpaged).getBytes('UTF-8').length < 5000 - 1024
        JsonOutput.toJson(script.jsonRpcResult(0, [content: [[type: 'text', text: JsonOutput.toJson(unpaged)]]])).getBytes('UTF-8').length > 5000 - 1024
        pages.size() > 1
        pages.collectEntries { it.conditions } == ['1': text, '2': text, '3': text]
        pages.collectMany { it.conditions.keySet().toList() } == ['1', '2', '3']
        pages.every { result ->
            JsonOutput.toJson(script.jsonRpcResult(0, [content: [[type: 'text', text: JsonOutput.toJson(result)]]])).getBytes('UTF-8').length <= 5000 - 1024
        }
        pages[0].conditions.size() < pages[0].page.limit
        pages.collect { it.page.revision }.unique().size() == 1
    }

    def 'one oversized native row fails the read with its health, without mutation or truncation'() {
        given:
        nativeState.capabsfalse = ['1': 'old text']
        lineTexts['conditionLabelN:1:false'] = '\u263a"\\' * 2000
        script.metaClass._responseSizeLimitBytes = { -> 5000 }
        def before = JsonOutput.toJson(nativeState)
        when:
        def result = script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['conditions'], cursor: '', limit: 1]])
        then:
        result.success == false
        result.health.ruleFormat == 'rm'
        result.error.contains('exceeds the response size limit')
        !result.containsKey('conditions')
        JsonOutput.toJson(nativeState) == before
        events.empty
    }

    def 'read document returns native stable order typed values and locals, rendering no page'() {
        when:
        def result = script.executeTool('hub_set_rule', [operation: 'read', ruleId: 42, args: [:]])
        then:
        result.ruleId == 42L
        !result.containsKey('rule_id')
        result.health.ok == true
        result.health.ruleFormat == 'rm'
        !result.containsKey('validation') && !result.containsKey('nativeHealth')
        renders == []
        result.actions*.id == ['3', '1']
        result.settings.find { it.name == 'flag' }.value == false
        result.settings.find { it.name == 'count' }.value == 0
        result.variables.counter.value == 0
        events.empty
    }

    // Live (C-7): a local whose value is a URL with token= came back in clear while the same URL in settings was masked.
    @spock.lang.Unroll
    def 'hub_get_rule masks a secret URL query value and a URL password in a local variable (redactCredentials=#redact)'() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = redact
        nativeState.allLocalVars.note = [type: 'string', value: 'http://x.invalid/?token=QTOK333']
        nativeState.allLocalVars.site = [type: 'string', value: 'http://user:UPW444@h/x']
        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_get_rule', [ruleId: 42, sections: []]))
        Map locals = inner.localVariables.collectEntries { [(it.name): it] }
        then:
        locals.note == (redact ? [name: 'note', type: 'string', value: 'http://x.invalid/?token=***redacted (password)***', redacted: true] : [name: 'note', type: 'string', value: 'http://x.invalid/?token=QTOK333'])
        locals.site.value == (redact ? 'http://user:***redacted (password)***@h/x' : 'http://user:UPW444@h/x')
        locals.site.redacted == (redact ? true : null)
        locals.counter == [name: 'counter', type: 'integer', value: 0]
        where:
        redact << [true, false]
    }

    // A partly masked value must not be written back, so the hub_set_rule read marks it as hub_get_rule does.
    def 'the hub_set_rule read marks a local variable whose URL was masked, and leaves a plain one unmarked'() {
        given:
        nativeState.allLocalVars.site = [type: 'string', value: 'http://user:p@ss@h/x']
        nativeState.allLocalVars.plain = [type: 'string', value: 'http://192.0.2.1:8080/x?mode=on']
        when:
        def document = script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['variables']]])
        then:
        document.variables.site.value == 'http://user:***redacted (password)***@h/x'
        document.variables.site.redacted == true
        document.variables.plain.value == 'http://192.0.2.1:8080/x?mode=on'
        !document.variables.plain.containsKey('redacted')
    }

    @spock.lang.Unroll
    def 'the hub_set_rule read names an unknown section beside its own sections and its guide section (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        when:
        script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['bogus']]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'Invalid args.sections[0]: "bogus" is not one of actions, conditions, triggers, expressions, variables, settings'
        when: 'through dispatch the error points at the hub_set_rule guide section'
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_set_rule', [operation: 'read', ruleId: 42, args: [sections: ['bogus']]]))
        then:
        inner.error.startsWith('Invalid args.sections[0]: "bogus" is not one of actions, conditions, triggers, expressions, variables, settings')
        inner.error.contains("set_rule_reference")
        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def 'hub_get_rule returns the same document with health and the local variables as their own list (useGateways=#useGateways)'() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        nativeState.allLocalVars.doorCode = [type: 'string', value: '4321']
        // Named like a Token action's position, but a local variable's name is the user's own.
        nativeState.allLocalVars['valToken.1'] = [type: 'string', value: 'vt-local-1']
        when:
        def response = mcpDriver.callTool('hub_get_rule', [ruleId: 42])
        def inner = mcpDriver.parseInner(response)
        def read = script.toolGetRuleDocument([ruleId: 42])
        then:
        !response.result.isError
        inner.ruleId == 42
        inner.health.ok == true
        inner.health.privateBoolean == null
        inner.localVariables == [[name: 'counter', type: 'integer', value: 0], [name: 'doorCode', type: 'string', value: null, redacted: true],
                                 [name: 'valToken.1', type: 'string', value: null, redacted: true]]
        !inner.containsKey('variables')
        inner.actions*.id == read.actions*.id
        inner.conditions == read.conditions
        inner.triggers == read.triggers
        inner.expressions == read.expressions
        inner.settings*.name == read.settings*.name
        !JsonOutput.toJson(inner).contains('4321')
        events.empty
        where:
        useGateways << [true, false]
    }

    def 'hub_get_rule pages one section with its health first, leaving the local variables to a page of their own'() {
        when:
        def first = script.toolGetNativeRule([ruleId: 42, sections: ['actions'], cursor: '', limit: 1])
        def second = script.toolGetNativeRule([ruleId: 42, sections: ['actions'], cursor: first.nextCursor, limit: 1])
        def locals = script.toolGetNativeRule([ruleId: 42, sections: ['localVariables'], cursor: '', limit: 10])
        then:
        first.actions*.id == ['3']
        second.actions*.id == ['1']
        second.nextCursor == null
        [first, second].every { it.keySet().first() == 'health' && !it.containsKey('localVariables') && !it.containsKey('conditions') }
        locals.keySet().first() == 'health'
        locals.localVariables*.name == ['counter']
        locals.page.total == 1 && locals.nextCursor == null
        !locals.containsKey('actions')
    }

    def 'hub_get_rule over the response cap keeps health first, pages the first part that does not fit and returns the rest whole (#pad)'() {
        given: "twelve 10 KB string locals, more than one response holds"
        nativeState.allLocalVars = (1..12).collectEntries { n -> [(String.format('big%02d', n)): [type: 'string', value: pad * 10000]] }
        when:
        def first = script.toolGetNativeRule([ruleId: 42])
        List pages = [first]
        while (pages[-1].nextCursor != null) pages << script.toolGetNativeRule([ruleId: 42, sections: ['localVariables'], cursor: pages[-1].nextCursor])
        then: 'health comes first and the small parts after the locals still come back whole'
        first.keySet().first() == 'health'
        first.health.ok == true
        first.pagedSection == 'localVariables'
        first.omittedSections == []
        first.actions*.id == ['3', '1']
        first.settings*.name == ['flag', 'count']
        first.note.contains('pagedSection') && !first.note.contains('sections:[]')
        first.localVariables.size() < 12
        and: 'every page carries the health and fits the cap, and the pages together hold every local once, in order'
        pages.size() > 1
        pages.every { it.health != null && script._toolResultEnvelopeBytes(it) <= script._responseSizeLimitBytes() - 1024 }
        pages.collectMany { it.localVariables*.name } == (1..12).collect { n -> String.format('big%02d', n) }
        pages.every { page -> page.health.ruleFormat == 'rm' && page.localVariables.every { it.value == pad * 10000 } }
        and: 'escaped once more, as the cloud relay carries it, every page stays under the relay limit too'
        pages.every { page ->
            String sent = groovy.json.JsonOutput.toJson(script.jsonRpcResult(0, [content: [[type: 'text', text: groovy.json.JsonOutput.toJson(page)]]]))
            groovy.json.JsonOutput.toJson(sent).getBytes('UTF-8').length <= script._relayMessageLimitBytes()
        }
        where:
        pad << ['x', '\\']
    }

    def 'over the cap, a row that does not fit beside the parts kept whole leaves those out too, and the health still comes first'() {
        given: 'a cap of 20 KB: the locals fit on their own, but no settings row fits beside them'
        script.metaClass._responseSizeLimitBytes = { -> 20000 }
        nativeState.allLocalVars = [big: [type: 'string', value: 'x' * 12000]]
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: (1..4).collect { n -> [name: "text${n}".toString(), type: 'text', multiple: false, value: 'y' * 7000] }]) }
        when:
        def first = script.toolGetNativeRule([ruleId: 42])
        then:
        first.keySet().first() == 'health'
        first.success != false
        first.pagedSection == 'settings'
        first.omittedSections == ['localVariables']
        !first.containsKey('localVariables')
        first.settings.size() >= 1
        script._toolResultEnvelopeBytes(first) <= 20000 - 1024
    }

    def 'a row too large to send beside the health alone fails the read with the health kept (#how)'() {
        given:
        script.metaClass._responseSizeLimitBytes = { -> 20000 }
        nativeState.allLocalVars = [huge: [type: 'string', value: 'x' * 30000]]
        when:
        def result = script.toolGetNativeRule(args)
        then:
        result.success == false
        result.health.ruleFormat == 'rm'
        result.section == 'localVariables'
        result.error.contains('exceeds the response size limit')
        where:
        how                | args
        'an unpaged read'  | [ruleId: 42]
        'an explicit page' | [ruleId: 42, sections: ['localVariables'], cursor: '', limit: 5]
    }

    def 'a part after the paged one that does not fit either is listed in omittedSections, through the dispatcher (useGateways=#useGateways)'() {
        given: 'the locals and the settings are each too large to send with the other'
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        nativeState.allLocalVars = (1..12).collectEntries { n -> [("big${n}".toString()): [type: 'string', value: 'x' * 10000]] }
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: (1..12).collect { n -> [name: "text${n}".toString(), type: 'text', multiple: false, value: 'y' * 10000] }]) }
        when:
        def response = useGateways ? mcpDriver.callTool('hub_read_rules', [tool: 'hub_get_rule', args: [ruleId: 42]]) : mcpDriver.callTool('hub_get_rule', [ruleId: 42])
        def first = mcpDriver.parseInner(response)
        then:
        first.keySet().first() == 'health'
        first.pagedSection == 'localVariables'
        first.omittedSections == ['settings']
        !first.containsKey('settings')
        first.actions*.id == ['3', '1']
        !first.containsKey('responseTooLarge')
        where:
        useGateways << [false, true]
    }

    // A long rule's whole document can exceed the response cap, so its health must stay readable on its own.
    def 'hub_get_rule with no sections returns the health and local variables alone'() {
        given:
        settingsMap.enableRead = true
        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_get_rule', [ruleId: 42, sections: []]))
        then:
        inner.keySet() as List == ['health', 'ruleId', 'localVariables']
        inner.health.ok == true
        inner.localVariables*.name == ['counter']
    }

    def 'hub_get_rule reports a failed local-variable read beside the health it read, not as no locals'() {
        given:
        script.metaClass._nrHandle = { Long id -> new NativeDocumentChild(events, lifecycle, null, typedSettings) }
        when:
        def result = script.toolGetNativeRule([ruleId: 42, sections: ['actions']])
        then:
        result.success == null
        result.containsKey('localVariables') && result.localVariables == null
        result.localVariablesError.contains("Rule 42's local variables could not be read")
        result.health.ok == true
        result.actions*.id == ['3', '1']
    }

    def 'hub_get_rule reports an unexpected local-variable shape instead of an empty list'() {
        given:
        script.metaClass._nrHandle = { Long id -> new Expando(getAllLocalVars: { -> 'unexpected' }) }
        when:
        def result = script.toolGetNativeRule([ruleId: 42, sections: ['actions']])
        then:
        result.localVariables == null
        result.localVariablesError.contains('unexpected shape')
        result.health != null
    }

    def 'health does not read a status page with no appState as a rule never paused or stopped'() {
        given:
        hubGet.register('/installedapp/statusJson/42') { q -> '{}' }
        when:
        def health = script.toolGetNativeRule([ruleId: 42, sections: []]).health
        then:
        health.stopped == null
        health.privateBoolean == null
        !health.ok
        health.checkErrors.any { it.contains('carried no appState') }
    }

    def 'hub_get_rule(sections: []) reads health and locals without the native state'() {
        given:
        script.metaClass._nrState = { Long id -> throw new IllegalStateException('Native state is unavailable') }
        when:
        def result = script.toolGetNativeRule([ruleId: 42, sections: []])
        then:
        result.success == null
        result.health.ok == true
        result.localVariables*.name == ['counter']
    }

    def 'hub_get_rule still fails when a section it was asked for needs the native state'() {
        given:
        script.metaClass._nrState = { Long id -> throw new IllegalStateException('Native state is unavailable') }
        when:
        def result = script.toolGetNativeRule([ruleId: 42, sections: ['triggers']])
        then:
        result.success == false
        result.error.contains('Native state is unavailable')
        !result.note.contains('Nothing was changed')
    }

    // Rule Machine's broken-row marker, as its action lines and page draw it.
    private static String marker(String kind) { "<span class='text-hubitat-danger'>**Broken ${kind}**</span>".toString() }

    // Pre-write refusals run with pre-edit backups on, so a check moved below the backup fails here.
    private List backupsOn() {
        settingsMap.backupBeforeRuleEdits = true
        def backups = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean force -> backups << id; [backupKey: 'k'] }
        backups
    }

    def 'an update whose broken check fails is refused before its backup and any write, with a note that does not say retry'() {
        given: "the compiled flag says not broken, but the rule's own check, the one health reads, fails"
        def backups = backupsOn()
        broken = null
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        result.success == false
        result.partial == false
        result.broken == null
        result.error.contains('broken flag could not be read before the write')
        result.error.contains('no change was written')
        result.checkErrors == ["the rule's broken() check returned null, not true or false"]
        result.note.contains('hub_get_rule') && result.note.contains("operation:'form'")
        !result.note.toLowerCase().contains('retry')
        backups.isEmpty()
        events.empty
        renders.isEmpty()
    }

    def 'hub_get_rule lists a rule with no locals as an empty list'() {
        given:
        nativeState.allLocalVars.clear()
        expect:
        script.toolGetNativeRule([ruleId: 42, sections: ['actions']]).localVariables == []
    }

    def 'a rule masks its password-typed settings, whatever their names, without rendering or altering false and zero'() {
        given:
        String secret = 'native-password-secret'
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [
            [name: 'credential', type: 'password', value: secret],
            [name: 'apiKey', type: 'text', value: 'text-typed-api-key'],
            [name: 'lockCode', type: 'number', value: 4321],
            [name: 'passwordHint', type: 'text', value: 'visible hint'],
            [name: 'flag', type: 'bool', value: false],
            [name: 'valToken.1', type: 'number', multiple: false, value: '2', deviceIds: null],
            [name: 'count', type: 'number', value: 0]
        ]]) }
        when:
        def result = script.toolGetRuleDocument([ruleId: 42, sections: ['settings']])
        then:
        def credential = result.settings.find { it.name == 'credential' }
        credential.value == null
        credential.redacted == true
        !JsonOutput.toJson(result).contains(secret)
        result.settings.find { it.name == 'apiKey' }.value == 'text-typed-api-key'
        result.settings.find { it.name == 'lockCode' }.value == 4321
        result.settings.find { it.name == 'passwordHint' }.value == 'visible hint'
        result.settings.findAll { it.name != 'credential' }.every { !it.containsKey('redacted') }
        result.settings.find { it.name == 'flag' }.value == false
        result.settings.find { it.name == 'count' }.value == 0
        result.settings.find { it.name == 'valToken.1' }.value == '2'
        events.isEmpty()
    }

    def 'password-typed settings and credential-named local variables read as stored with Hide passwords and credentials off, hidden by default'() {
        given:
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'apiKey', type: 'password', value: 'key-1']]]) }
        nativeState.allLocalVars.doorCode = [type: 'string', value: '4321']
        when:
        def hidden = script.toolGetRuleDocument([ruleId: 42, sections: ['settings', 'variables']])
        settingsMap.redactCredentials = false
        def shown = script.toolGetRuleDocument([ruleId: 42, sections: ['settings', 'variables']])
        then:
        hidden.settings[0].value == null && hidden.settings[0].redacted == true
        hidden.variables.doorCode.value == null && hidden.variables.doorCode.redacted == true
        hidden.variables.counter.value == 0 && !hidden.variables.counter.containsKey('redacted')
        shown.settings[0].value == 'key-1' && !shown.settings[0].containsKey('redacted')
        shown.variables.doorCode.value == '4321'
    }

    def 'a Required Expression switched off and stored as #expression is ignored, stale predicate flags included, without rendering'() {
        given:
        typedSettings.useST = false
        nativeState.hasPredicate = true
        nativeState.isPredicate = false
        nativeState.predCapabs = [4]
        nativeState.eval = expression
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['expressions']])
        then:
        document.health.structuralIssues.isEmpty()
        nativeState.hasPredicate == true
        nativeState.eval == expression
        events.isEmpty()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]], confirm: true])
        then:
        result.success
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
        where:
        expression << [[:], ['0': ['4', 'AND']]]
    }

    def 'a batch that rewrites the unfinished #kind passes the check that refuses one that leaves it'() {
        given:
        typedSettings.useST = true
        nativeState.eval = stored
        if (kind == 'action expression') {
            // A deleted IF would leave its END-IF alone, so that row uses a wait.
            boolean alone = repair.part == 'delete'
            nativeState.actions = alone ? ['1': [method: 'getWaitRule', rule: '7']] : ['1': [method: 'getIfThen', rule: '7'], '2': [method: 'getEndIf']]
            nativeState.actionList = alone ? ['1'] : ['1', '2']
            typedSettings.putAll(['actType.1': alone ? 'delayActs' : 'condActs', 'actSubType.1': alone ? 'getWaitRule' : 'getIfThen'])
        }
        Map unrelated = [part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]
        Map log = [part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]]
        when:
        script._ndPreflight(42L, [unrelated, repair])
        then:
        noExceptionThrown()
        when:
        script._ndPreflight(42L, [unrelated])
        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains('unfinished')
        refusal.message.contains(hint)
        when: 'an action change comes before the rewrite, which only a Required Expression refuses'
        String early = null
        try { script._ndPreflight(42L, [log, repair]) } catch (IllegalArgumentException refused) { early = refused.message }
        then:
        kind == 'action expression' ? early == null : early.contains(hint) && early.contains('ahead of any action change')
        when: 'an action change comes after it'
        script._ndPreflight(42L, [repair, log])
        then:
        noExceptionThrown()
        where:
        kind                  | stored                             | repair                                                      | hint
        'Required Expression' | ['0': ['4', 'AND']]                | [part: 'required', value: [tokens: ['4']]]                  | "{part:'required'"
        'action expression'   | ['0': ['4'], '7': ['4', 'AND']]   | [part: 'expression', value: [id: '7', tokens: ['4']]]       | "{part:'expression', value:{id:7,"
        'action expression'   | ['0': ['4']]                       | [part: 'expression', value: [id: '7', tokens: ['4']]]       | "{part:'expression', value:{id:7,"
        'action expression'   | ['0': ['4'], '7': ['4', 'AND']]   | [part: 'action', value: [id: '1', type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]] | "{part:'expression', value:{id:7,"
        'action expression'   | ['0': ['4'], '7': ['4', 'AND']]   | [part: 'delete', value: [part: 'action', id: '1']]          | "{part:'expression', value:{id:7,"
    }

    def 'an empty Required Expression (#expression) is no structural issue and does not fail an update'() {
        given: 'Rule Machine runs such a rule as if it had no Required Expression'
        typedSettings.useST = true
        nativeState.hasPredicate = false
        nativeState.eval = expression
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['expressions']])
        then:
        document.health.structuralIssues.isEmpty()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]], confirm: true])
        then:
        result.success
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
        where:
        expression << [[:], ['0': []]]
    }

    def 'an unfinished Required Expression (#expression) refuses an update before anything is written'() {
        given:
        typedSettings.useST = true
        nativeState.hasPredicate = false
        nativeState.eval = expression
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['expressions']])
        then:
        document.health.structuralIssues.any { it.contains(expected) }
        events.isEmpty()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]], confirm: true])
        then:
        !result.success
        result.partial == false
        result.error.contains(expected)
        result.error.contains("{part:'required'")
        !result.containsKey('backup')
        events.isEmpty()
        where:
        expression               | expected
        ['0': ['999999']]        | 'unknown condition'
        ['0': ['4', 'AND']]      | 'incomplete'
    }

    def 'projection suppresses unrequested native sections'() {
        when:
        def result = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        result.actions*.id == ['3', '1']
        !result.containsKey('settings')
        !result.containsKey('variables')
    }

    def 'unknown change fails before every mutation'() {
        when:
        script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]], [part: 'state', value: [unsafe: true]]], confirm: true])
        then:
        thrown(IllegalArgumentException)
        events.empty
    }

    def 'a repeated field name in a later change refuses create and update before any write'() {
        given:
        settingsMap.remove('backupBeforeRuleEdits')
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean strict -> events << 'backup'; [backupKey: 'unexpected'] }
        String beforeState = JsonOutput.toJson(nativeState)
        def repeated = [part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg',
            fields: [[name: 'logmsg.#', type: 'textarea', value: 'one'], [name: 'logmsg.#', type: 'textarea', value: 'two']]]]
        when:
        script.toolCreateRuleDocument([parentId: 28, name: 'Repeated create', changes: [logChange(), repeated], confirm: true])
        then:
        def created = thrown(IllegalArgumentException)
        created.message == 'changes[1]: Native inputs must not be repeated'
        events.empty
        when:
        script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange(), repeated], confirm: true])
        then:
        def updated = thrown(IllegalArgumentException)
        updated.message == 'changes[1]: Native inputs must not be repeated'
        events.empty
        JsonOutput.toJson(nativeState) == beforeState
    }

    def 'an edit naming a missing row after a valid change is refused before any write or backup'() {
        given:
        settingsMap.remove('backupBeforeRuleEdits')
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean strict -> events << 'backup'; [backupKey: 'unexpected'] }
        // A condition edit after a new action is still checked against the rule's conditions.
        def missing = [part: 'condition', value: [id: '99', capability: 'Switch',
            fields: [[name: 'rDev_#', type: 'capability.switch', value: ['7']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange(), missing], confirm: true])
        then:
        !result.success && !result.partial
        result.error == 'changes[1]: Native row does not exist'
        events.empty
    }

    // The batch check leaves the name to Rule Machine: the write reads a created name back, or
    // checks the rule lists it.
    @spock.lang.Unroll
    def 'a variable #operation of #name passes the batch check'() {
        when:
        script._ndValidateChange([part: 'variable', value: [operation: operation, name: name] + (operation == 'delete' ? [:] : [value: 1]) + (operation == 'create' ? [type: 'integer'] : [:])])
        then:
        noExceptionThrown()
        where:
        operation | name
        'create'  | '100'
        'create'  | '7up'
        'create'  | 'my-var'
        'create'  | 'my.var'
        'set'     | '1'
        'delete'  | 'odd-name'
    }

    @spock.lang.Unroll
    def 'a variable #operation of #name is refused before any write'() {
        when:
        script._ndValidateChange([part: 'variable', value: [operation: operation, name: name] + (operation == 'delete' ? [:] : [value: 1]) + (operation == 'create' ? [type: 'integer'] : [:])])
        then:
        def failure = thrown(IllegalArgumentException)
        failure.message.contains('Invalid native variable change')
        where:
        operation | name
        'create'  | ' 1'
        'set'     | ''
        'delete'  | ' x'
    }

    def 'a variable set carrying a type is refused before any write'() {
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'set', name: 'counter', type: 'integer', value: 7]]]])
        then:
        def failure = thrown(IllegalArgumentException)
        failure.message == 'changes[0]: Variable type is accepted only when creating a local variable'
        nativeState.allLocalVars.counter.value == 0
        events.empty
    }

    // Live: a variable create followed by an action-type edit wrote the variable and a backup, then stopped at actType.1.
    @spock.lang.Unroll
    def 'an action edit that changes the stored type is refused before the backup and any write (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        def backups = backupsOn()
        typedSettings.put('actType.1', 'messageActs')
        List changes = [[part: 'variable', value: [operation: 'create', name: 'lvI607', type: 'integer', value: 1]],
                        [part: 'action', value: [id: '1', type: 'delayActs', subtype: 'getWaitRule', fields: [], expression: ['4']]]]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: changes])
        then:
        result.success == false && result.partial == false
        result.error == "changes[1]: Action 1 is messageActs, not delayActs; an edit keeps an action's type and subtype. Delete it and add the new action without id; see hub_get_tool_guide(section='set_rule_reference')"
        backups.isEmpty()
        events.empty
        when: 'through dispatch the refusal is an isError result'
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: changes]])
        def inner = mcpDriver.parseInner(response)
        then:
        response.result.isError == true
        inner.success == false && inner.partial == false
        inner.error.contains("an edit keeps an action's type and subtype")
        backups.isEmpty()
        events.empty
        where:
        useGateways << [true, false]
    }

    // Live: a subtype-only edit, and an edit retyping an action added earlier in the batch, wrote the variable, then
    // stopped at actSubType.N / actType.N.
    def 'an action edit changing the subtype, or retyping an action added earlier in the batch, is refused before any write'() {
        given:
        def backups = backupsOn()
        typedSettings.put('actType.1', 'messageActs')
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes:
            [[part: 'variable', value: [operation: 'create', name: 'lvI607', type: 'integer', value: 1]]] + batch])
        then:
        result.success == false && result.partial == false
        result.error.startsWith(prefix)
        result.error.contains("an edit keeps an action's type and subtype")
        backups.isEmpty()
        events.empty
        where:
        batch << [
            [[part: 'action', value: [id: '1', type: 'messageActs', subtype: 'getNotifyMsg', fields: []]]],
            [logChange(), [part: 'action', value: [id: '4', type: 'delayActs', subtype: 'getWaitRule', fields: [], expression: ['4']]]],
            [logChange(), [part: 'action', value: [id: '4', type: 'messageActs', subtype: 'getNotifyMsg', fields: []]]]]
        prefix << ['changes[1]: Action 1 is getLogMsg, not getNotifyMsg',
                   'changes[2]: Action 4 is messageActs, not delayActs',
                   'changes[2]: Action 4 is getLogMsg, not getNotifyMsg']
    }

    def 'an action added earlier in the batch can be edited when type and subtype stay'() {
        given:
        def backups = backupsOn()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange(), [part: 'action', value: logChange().value + [id: '4']]]])
        then:
        result.success
        backups == [42]
        events.findAll { it == 'action' } == ['action', 'action']
    }

    def 'an action edit keeping its stored type still goes through'() {
        given:
        def backups = backupsOn()
        typedSettings.put('actType.1', 'messageActs')
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'create', name: 'lvI607', type: 'integer', value: 1]],
            [part: 'action', value: logChange().value + [id: '1']]]])
        then:
        result.success
        backups == [42]
        events[0..1] == ['variable', 'action']
    }

    // Live: an edit of an END-IF (no stored type) after a variable create wrote the variable and a backup, then stopped
    // at actType.N, which the page does not expose. So did an edit of an END-IF added earlier in the batch, and of an
    // ELSE-IF that Rule Machine's page saved without a type.
    def 'an edit of an action with no stored type is refused before any write (#label)'() {
        given:
        def backups = backupsOn()
        typedSettings.remove('actType.1')
        nativeState.actions['1'] = [method: method]
        List condIf = [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]], [part: 'terminator', value: [subtype: 'endIf']]]
        Map edit = [log: logChange().value + [id: '1'], notify: logChange().value + [id: '1', subtype: 'getNotifyMsg', fields: []],
                    elseIf: [id: '1', type: 'condActs', subtype: 'getElseIf', fields: [], expression: ['4']],
                    endIf: [id: '5', type: 'condActs', subtype: 'getEndIf', fields: []]].get(kind)
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'create', name: 'lvI607', type: 'integer', value: 1]]] +
            (kind == 'endIf' ? condIf : []) + [[part: 'action', value: edit]]])
        then:
        result.success == false && result.partial == false
        result.error.startsWith(prefix + ' has no stored type, so it cannot be edited.')
        backups.isEmpty()
        events.empty
        where:
        label                     | method      | kind     | prefix
        'same subtype'            | 'getLogMsg' | 'log'    | 'changes[1]: Action 1 (getLogMsg)'
        'another subtype'         | 'getLogMsg' | 'notify' | 'changes[1]: Action 1 (getLogMsg)'
        'UI-saved ELSE-IF'        | 'getElseIf' | 'elseIf' | 'changes[1]: Action 1 (ELSE-IF)'
        'END-IF added in a batch' | 'getLogMsg' | 'endIf'  | 'changes[3]: Action 5 (END-IF)'
    }

    // Live: [variable create, add a 1-event wait, edit it by its predicted id with 2 events] wrote the variable, the
    // wait and a backup, then stopped at the event count.
    def 'an edit of a wait added earlier in the batch keeps its event count'() {
        given:
        def backups = backupsOn()
        Map wait = [part: 'action', value: [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [[capability: 'Switch', fields: []]]]]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'create', name: 'lvI607', type: 'integer', value: 1]], wait,
            [part: 'action', value: wait.value + [id: '4', events: wait.value.events * count]]]])
        then:
        result.success == ok
        ok || (result.partial == false && result.error == 'changes[2]: Editing waits currently requires the existing event count' && events.empty)
        ok == !backups.isEmpty()
        where:
        count | ok
        2     | false
        1     | true
    }

    def 'failed change stops and returns truthful partial outcomes'() {
        given:
        failAction = true
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]], logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.results.size() == 1
        events == ['action']
    }

    def 'an unverified first variable write reports partial and stops the document batch'() {
        given:
        script.metaClass._nmLocal = { Long id, String operation, String name = null, Object value = null, String type = null ->
            events << 'variable'
            nativeState.allLocalVars[name].value = value
            [success: false, partial: true, verificationNeeded: true]
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'set', name: 'counter', value: 7]], logChange()]])
        then:
        !result.success && result.partial
        result.results.size() == 1
        result.results[0].part == 'variable'
        result.results[0].result.verificationNeeded
        result.remaining == [logChange()]
        nativeState.allLocalVars.counter.value == 7
        events == ['variable']
    }

    def 'native Done error bodies cannot pass using previously healthy installed rule state'() {
        given:
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int timeout = 420, boolean retry = false ->
            events << [path: path, body: body]
            [status: 200, data: JsonOutput.toJson(response)]
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        !result.success && result.partial
        result.error.contains('Native form')
        events.any { it instanceof Map && it.body.contains('_action_update=Done') }
        where:
        response << [[status: 'error'], [error: 'Save refused'], [errorMessage: 'Save refused'],
            [configPage: [error: 'Save refused']]]
    }

    def 'native Done allows success and redirect responses before health verification'() {
        given:
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int timeout = 420, boolean retry = false ->
            [status: status, data: response]
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        result.success
        where:
        status | response
        200    | [status: 'success']
        200    | '{"redirect":"/installedapp/list"}'
        302    | null
    }

    def 'successful update keeps ID then checks native health and subscriptions after Done'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]]], confirm: true])
        then:
        result.success
        result.ruleId == 42L
        result.eventSubscriptions.size() == 1
        events[0..3] == ['action', 'selectTriggers', 'selectActions', 'mainPage']
        events[4].path == '/installedapp/update/json'
        events[4].body.contains('_action_update=Done')
    }

    def 'fresh Button Rule opens its native action editor before allocating and preserves its button binding'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], installed: true] }
        nativeState = [buttonRule: true, isButtonRule: true, trigDevs: ['7'], capabstrue: ['1': ' '], keep: [unknown: true]]
        typedSettings.putAll([tDev1: ['7'], tCapab1: 'Button', tstate1: 'pushed', ButtontDev1: 1])
        Map bindingBefore = [:] + typedSettings
        script.metaClass._nrHandle = { Long id -> new NativeDocumentButtonChild(events, lifecycle, nativeState, typedSettings) }
        script.metaClass._nmUpsertAction = { Long id, Map value ->
            assert nativeState.actNdx == 1
            events << 'action'
            nativeState.actions = ['1': [method: 'getLogMsg']]
            nativeState.actionList = ['1']
            [success: true, id: '1']
        }

        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]]], confirm: true])

        then:
        result.success
        result.ruleId == 42L
        events[0..4] == ['selectActionsX', 'action', 'selectTriggers', 'selectActionsX', 'selectActions']
        events[5].path == '/installedapp/update/json'
        !events.contains('mainPage')
        !events.contains('initState')
        !events.contains('selectActionsWithParams')
        typedSettings == bindingBefore
        nativeState.buttonRule && nativeState.isButtonRule
        nativeState.trigDevs == ['7']
        nativeState.capabstrue == ['1': ' ']
        nativeState.keep == [unknown: true]
        result.document.actions*.id == ['1']
    }

    def 'the first edit of a rule with no action counter opens its actions page first'() {
        given: 'a Rule Machine rule as hub_set_native_app creates it'
        nativeState.remove('actNdx'); nativeState.remove('actions'); nativeState.remove('actionList')
        def state = nativeState
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentChild(events, lifecycle, nativeState.allLocalVars, typedSettings) {
                Object selectActions(Map params) { if (state.actNdx == null) state.actNdx = 1; super.selectActions(params) }
            }
            child.stateOf = { -> state }
            child
        }
        script.metaClass._nmUpsertAction = { Long id, Map value -> assert nativeState.actNdx == 1; events << 'action'; [success: true, id: '1'] }

        when:
        script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: []]]], confirm: true])

        then:
        events.findAll { it instanceof String }.take(2) == ['selectActions', 'action']
    }

    def 'existing Button Rule edits capture verified native recovery with default backups enabled'() {
        given:
        settingsMap.remove('backupBeforeRuleEdits')
        nativeState.actNdx = 8
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], installed: true] }
        def child = new NativeDocumentBackupButtonChild(events, lifecycle, nativeState, typedSettings)
        script.metaClass._nrHandle = { Long id -> child }
        byte[] saved
        script.metaClass._withBackupLock = { String label, Closure work -> work.call() }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> events << 'backupUpload'; saved = bytes }
        script.metaClass.downloadHubFile = { String name -> events << 'backupReadback'; saved }
        script.metaClass._publishUploadedItemBackup = { String key, Map entry, String protectedKey -> }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        result.success && result.backup.backupKey
        events.indexOf('export') < events.indexOf('backupUpload')
        events.indexOf('backupUpload') < events.indexOf('backupReadback')
        events.indexOf('backupReadback') < events.indexOf('action')
        def recovery = new groovy.json.JsonSlurper().parseText(new String(saved, 'UTF-8'))
        recovery.captureFormat == 'native-rule-edit-v1'
        recovery.configJson.app.appType.name == 'Button Rule-5.1'
        recovery.configJson.configPage.name == 'selectActions'
        !events.contains('mainPage')
    }

    def 'existing Button Rule validates its action editor and primary page without resetting native state'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], installed: true] }
        nativeState.actNdx = 8
        Map before = [:] + nativeState
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentButtonChild(events, lifecycle, nativeState, typedSettings, brokenEditor)
            // A broken action editor breaks the rule by Rule Machine's own check, not only its stored flag.
            child.brokenCheck = { -> lifecycle.broken == true }
            child
        }

        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [id: '3', type: 'messageActs', subtype: 'getLogMsg', fields: []]]], confirm: true])

        then:
        result.success == !brokenEditor
        result.ruleId == 42L
        events.take(3) == ['action', 'selectTriggers', 'selectActionsX']
        events.contains('selectActions')
        events.any { it instanceof Map && it.path == '/installedapp/update/json' } == !brokenEditor
        !events.contains('mainPage')
        !events.contains('initState')
        !events.contains('selectActionsWithParams')
        nativeState == before

        where:
        brokenEditor << [false, true]
    }

    def 'an update of a disabled rule is refused before its health read, its backup and any write'() {
        given:
        def backups = backupsOn()
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, disabled: true, installed: true, appType: [namespace: 'hubitat', name: 'Rule-5.1']] }
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'Enable the native rule before editing its document'
        labelCalls.isEmpty()
        backups.isEmpty()
        events.empty
    }

    def 'an edit under a disabled parent app is refused before any write only when the hub returns no page for the rule'() {
        given:
        def backups = backupsOn()
        script.metaClass.getAppByAppId = { Long id -> id == 28L ? [id: 28L, disabled: true] :
            [id: 42L, parentAppId: 28L, disabled: false, installed: true, appType: [namespace: 'hubitat', name: 'Rule-5.1']] }
        if (noPage) mainSections = []
        when:
        String refusal = null
        def result = null
        try { result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]]) }
        catch (IllegalArgumentException refused) { refusal = refused.message }
        then:
        noPage ? refusal.contains('hub_set_app_disabled(appId=28, disabled=false)') && !result : result.success
        noPage == backups.isEmpty()
        !noPage || events == ['mainPage']
        where:
        noPage << [true, false]
    }

    def 'a rule that is already broken is refused before its backup and any change, naming each broken row by kind and native id'() {
        given: "two triggers whose devices were deleted; the compiled flag still reads false, the rule's own check true"
        def backups = backupsOn()
        broken = true
        lineTexts = ['conditionLabelN:5:true': '', 'conditionLabelN:6:true': '']
        nativeState.capabstrue = ['5': 'Porch switch turns on', '6': 'Hall switch turns on']
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + [broken: false] + lifecycle) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.broken
        result.brokenRows == [[kind: 'trigger', id: '5', text: ''], [kind: 'trigger', id: '6', text: '']]
        result.error == 'Rule 42 is already broken: trigger 5; trigger 6; no change was written.'
        result.note.contains("operation:'form'")
        backups.isEmpty()
        events.empty
        renders.isEmpty()
        nativeState.actionList == ['3', '1']
    }

    def 'deleting a trigger does not free a condition the Required Expression still uses: the batch is refused before any backup or write'() {
        given: 'the Required Expression is on and names condition 4; trigger 5 has no Conditional Trigger'
        def backups = backupsOn()
        typedSettings.useST = true
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'delete', value: [part: 'trigger', id: '5']],
                                                                          [part: 'delete', value: [part: 'condition', id: '4']]], confirm: true])
        then:
        !result.success
        !result.partial
        result.error == 'changes[1]: Referenced native conditions must be detached before deletion'
        backups.isEmpty()
        events.empty
    }

    def 'deleting the trigger whose ticked Conditional Trigger names a condition frees it for a delete later in the batch'() {
        given: "condition 8 is in use only through trigger 5's ticked Conditional Trigger, which inUseConds never lists; Rule Machine lists 4"
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.inUseConds = ['4']
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'isCondTrig.5', type: 'bool', multiple: false, value: true],
                                                                                         [name: 'condTrig.5', type: 'enum', multiple: false, value: '8']]]) }
        when: 'the condition alone'
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'condition', id: '8']]]))
        then:
        def error = thrown(IllegalArgumentException)
        error.message == 'changes[0]: Referenced trigger conditions must be detached before deletion'
        when: 'the trigger first, then the condition'
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'trigger', id: '5']], [part: 'delete', value: [part: 'condition', id: '8']]]))
        then:
        noExceptionThrown()
        when: 'the trigger first, then a condition another reference still holds (the update passes the health check\'s conditions in use)'
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'trigger', id: '5']], [part: 'delete', value: [part: 'condition', id: '4']]]), [inUse: ['4']])
        then:
        def held = thrown(IllegalArgumentException)
        held.message == 'changes[1]: Referenced native conditions must be detached before deletion'
    }

    def 'a trigger edit or append in the batch moves what its Conditional Trigger holds before a later condition delete (#label)'() {
        given: "trigger 5's ticked Conditional Trigger names condition 8; Rule Machine lists 4"
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.inUseConds = ['4']
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'isCondTrig.5', type: 'bool', multiple: false, value: true],
                                                                                         [name: 'condTrig.5', type: 'enum', multiple: false, value: '8']]]) }
        when:
        Exception failure = null
        try { script._ndPreflight(42L, script._ndChanges(batch + [[part: 'delete', value: [part: 'condition', id: '8']]])) }
        catch (IllegalArgumentException e) { failure = e }
        then:
        failure?.message == refusal
        where:
        label                                                     | batch                                                                                                 | refusal
        'trigger 5 unticked'                                      | [trigger('5', [field('isCondTrig.#', 'bool', false)])]                                                | null
        'trigger 5 moved to condition 4'                          | [trigger('5', [field('condTrig.#', 'enum', '4')])]                                                     | null
        'a new trigger ticking condition 8'                       | [trigger(null, [field('isCondTrig.#', 'bool', true), field('condTrig.#', 'enum', '8')]), trigger('5', [field('isCondTrig.#', 'bool', false)])] | 'changes[2]: Referenced trigger conditions must be detached before deletion'
        'a new trigger ticking 8, then unticked by its predicted id' | [trigger(null, [field('isCondTrig.#', 'bool', true), field('condTrig.#', 'enum', '8')]), trigger('6', [field('isCondTrig.#', 'bool', false)]), trigger('5', [field('isCondTrig.#', 'bool', false)])] | null
    }

    private static Map field(String name, String type, Object value) { [name: name, type: type, value: value] }

    private static Map trigger(String id, List fields) { [part: 'trigger', value: (id ? [id: id] : [:]) + [capability: 'Switch', fields: fields]] }

    def 'a batch that writes something else and then deletes a condition in use is refused before anything is written'() {
        given:
        def backups = backupsOn()
        nativeState.inUseConds = ['4']
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange(), [part: 'delete', value: [part: 'condition', id: '4']]], confirm: true])
        then:
        !result.success
        !result.partial
        result.error == 'changes[1]: Referenced native conditions must be detached before deletion'
        events.empty
        backups.isEmpty()
    }

    def 'a condition only the Required Expression names is refused for deletion up front, even when Rule Machine\'s list leaves it out'() {
        given: 'the Required Expression is on and names condition 4'
        typedSettings.useST = true
        nativeState.eval = ['0': ['4']]
        nativeState.inUseConds = []
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'delete', value: [part: 'condition', id: '4']]], confirm: true])
        then:
        !result.success
        !result.partial
        result.error == 'changes[0]: Referenced native conditions must be detached before deletion'
        events.empty
    }

    def 'a rule whose page marks a condition (its device deleted) is updated, reporting the rows marked before the write'() {
        given: "Rule Machine's broken() says false; the condition draws empty and the action it gates carries the marker"
        def backups = backupsOn()
        lineTexts = ['conditionLabelN:4:false': '', 'thisActionLabel:3': 'IF (' + marker('Condition') + ") Log: 'gated'"]
        nativeState.inUseConds = ['4']
        nativeState.actions = ['3': [method: 'getLogMsg', cond: '4'], '1': [method: 'getLogMsg']]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.broken == false
        result.brokenRowsBefore == [[kind: 'condition', id: '4', text: ''], [kind: 'action', id: '3', text: 'IF (' + marker('Condition') + ") Log: 'gated'"]]
        backups == [42]
        events.contains('action')
    }

    def 'an update that adds a row Rule Machine newly marks fails after the write, naming the row'() {
        given: "action 3 is already gated on gone condition 4; the write leaves action 1 gated on it too"
        def backups = backupsOn()
        String gated = 'IF (' + marker('Condition') + ") Log: 'gated'"
        lineTexts = ['conditionLabelN:4:false': '', 'thisActionLabel:3': gated, 'thisActionLabel:1': { -> events.contains('action') ? gated : "Log: 'free'" }]
        nativeState.inUseConds = ['4']
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == 'The write adds rows Rule Machine marks broken: action 1'
        result.brokenRowsBefore == [[kind: 'condition', id: '4', text: ''], [kind: 'action', id: '3', text: gated]]
        result.note.startsWith('Every change was written, but a check after the write failed, so Done was not pressed. Do not send the changes again')
        backups == [42]
        !events.any { it instanceof Map && it.path == '/installedapp/update/json' }
    }

    def 'a write that repairs one marked row and breaks another of the same kind fails, naming the new one'() {
        given:
        nativeState.capabsfalse = ['4': 'Switch is on', '2': 'Lamp is on']
        lineTexts = ['conditionLabelN:4:false': { -> events.contains('action') ? 'Switch is on' : '' }, 'conditionLabelN:2:false': { -> events.contains('action') ? '' : 'Lamp is on' }]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error == 'The write adds rows Rule Machine marks broken: condition 2'
    }

    def 'a create whose rule Rule Machine marks fails, since a new rule has no marked rows before it'() {
        given:
        lineTexts['thisActionLabel:3'] = marker('Action')
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Marked', changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error.contains('The write adds rows Rule Machine marks broken: action 3')
    }

    def 'an update whose status page carries no appSettings is refused before its backup and any write, as settings that went unread'() {
        given: "the status page answers without an appSettings list, so the conditions in use are unknown"
        def backups = backupsOn()
        nativeState.actions = ['3': [method: 'getLogMsg', cond: '4'], '1': [method: 'getLogMsg']]
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([eventSubscriptions: [[name: 'switch']], scheduledJobs: [],
            installedApp: [id: 42, label: 'Doc rule', disabled: false, installed: true, appType: [name: 'Rule-5.1', namespace: 'hubitat']],
            appState: (nativeState + lifecycle).collect { k, v -> [name: k, value: v] }]) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.broken == false
        result.error == "Rule 42's marked rows could not be read before the write, so a newly marked row would go unnoticed; no change was written."
        result.checkErrors.any { it == "the rule's settings went unread, so brokenRows was not listed" }
        backups.isEmpty()
        events.empty
    }

    def 'the document read reports a condition Rule Machine marks without calling the rule broken'() {
        given:
        lineTexts['conditionLabelN:4:false'] = ''
        when:
        def health = script.toolGetRuleDocument([ruleId: 42, sections: []]).health
        then:
        health.broken == false
        health.ok == false
        health.brokenRows == [[kind: 'condition', id: '4', text: '']]
        health.issues == ["Rule Machine marks 1 row(s) on the rule's page (brokenRows) but does not call the rule broken; an update that marks no new row is allowed."]
        renders.isEmpty()
    }

    def 'an update whose compiled state cannot be read is refused before its backup and any write, though its broken check answers'() {
        given:
        def backups = backupsOn()
        hubGet.register('/app/ruleBuilderJson/42') { q -> throw new RuntimeException('read timed out') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.broken == false
        result.error.contains('compiled state could not be read before the write')
        result.checkErrors.any { it.contains('compiled-state read failed') && it.contains('read timed out') }
        !result.note.toLowerCase().contains('retry')
        backups.isEmpty()
        events.empty
    }

    def 'an update whose App Status read fails is refused before its backup and any write, since a deleted condition device would go unseen'() {
        given: "broken() and the compiled state both answer, as they do for a deleted condition device; only the settings read fails"
        def backups = backupsOn()
        hubGet.register('/installedapp/statusJson/42') { q -> throw new RuntimeException('read timed out') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.broken == false
        result.error == "Rule 42's marked rows could not be read before the write, so a newly marked row would go unnoticed; no change was written."
        result.checkErrors.any { it == "the rule's settings went unread, so brokenRows was not listed" }
        result.note.contains('brokenRows')
        backups.isEmpty()
        events.empty
    }

    def 'a broken rule whose compiled state cannot be read is refused as already broken, before its backup and any write'() {
        given:
        def backups = backupsOn()
        broken = true
        hubGet.register('/app/ruleBuilderJson/42') { q -> throw new RuntimeException('read timed out') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.broken == true
        result.error == 'Rule 42 is already broken; no change was written.'
        result.checkErrors.any { it.contains('brokenRows was not listed') }
        result.note.contains("operation:'form'")
        backups.isEmpty()
        events.empty
    }

    def 'the document read reports broken from the rule\'s own check without rendering, while the compiled flag still reads false'() {
        given:
        broken = true
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + [broken: false] + lifecycle) }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.broken == true
        document.health.ok == false
        renders.isEmpty()
        events.empty
    }

    def 'the hub_set_rule read keeps its health when the local variables cannot be read'() {
        given:
        nativeState.allLocalVars = null
        when:
        def document = script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['variables', 'actions']]])
        then:
        document.success == null
        document.health.ok == true
        document.containsKey('variables') && document.variables == null
        document.localVariablesError.contains('could not be read')
        document.actions*.id == ['3', '1']
    }

    def 'a paged read of the local variables whose read fails is a failure with the cursor to retry, not the end (#tool)'() {
        given:
        nativeState.allLocalVars = null
        when:
        def document = tool == 'hub_set_rule' ? script.toolSetRule([operation: 'read', ruleId: 42, args: [sections: ['variables'], cursor: '1']]) :
            script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: ['localVariables'], cursor: '1'])
        then:
        document.success == false
        document.health.ok == true
        document.cursor == '1'
        document.localVariablesError.contains('could not be read')
        document.note.contains('retry with the same cursor')
        !document.containsKey('page') && !document.containsKey('nextCursor')
        where:
        tool << ['hub_set_rule', 'hub_get_rule']
    }

    def 'a local variable named accessToken is a {name, value} row the token pass would miss, so it is masked as one'() {
        given:
        settingsMap.redactAccessTokens = redact
        nativeState.allLocalVars.accessToken = [type: 'string', value: 'tok-local']
        when:
        def row = script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: []]).localVariables.find { it.name == 'accessToken' }
        then:
        row.value == (redact ? '***redacted (access token)***' : 'tok-local')
        row.redacted == (redact ? true : null)
        where:
        redact << [true, false]
    }

    def 'a settings read that fails keeps the health and names the failure in settingsError'() {
        given:
        hubGet.register('/installedapp/settings/42') { q -> throw new IllegalStateException('settings timed out') }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: ['settings']])
        then:
        document.success == false
        document.health.ok == true
        document.settings == null
        document.settingsError == 'settings timed out'
        document.error == 'Rule 42 could not be read: settings timed out'
    }

    @spock.lang.Unroll
    def 'a failed rule read masks a stored password, a URL password and a lock code in its error and the log (App Status readable=#readable)'() {
        given:
        statusSettings = [[name: 'httpPw', type: 'password', value: 'R18SECRETPW', deviceIdsForDeviceList: [], deviceList: null]]
        if (!readable) hubGet.register('/installedapp/statusJson/42') { q -> throw new IllegalStateException('status down') }
        script.metaClass._nrState = { Long id -> throw new IllegalStateException('For input string: "R18SECRETPW" or 482913 at http://u:PW77@h.example/') }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']], false, [names: [], codes: ['482913'], commands: ['setCode']])
        then:
        !document.success
        document.error.startsWith('Rule 42 could not be read: For input string: ')
        document.error.contains('http://u:***redacted (password)***@h.example/')
        !(document.toString() + records).contains('PW77') && !(document.toString() + records).contains('482913')
        !readable || !(document.toString() + records).contains('R18SECRETPW')
        document.note.contains('Stored secrets could not be checked against this error text') == !readable
        records.any { it.level == 'error' && it.message.contains('read failed for rule 42: ') && it.extra?.stackTrace }
        where:
        readable << [true, false]
    }

    // Live (C-7): an HTTP Get action keeps its URL in httper.<n>, and a Run Custom Action's setCode keeps the PIN in
    // cpVal2.<n>; hub_get_rule returned both in clear.
    def 'a rule read masks a secret URL parameter, every parameter of a lock-code action and an accessToken row (redactCredentials=#redact)'() {
        given:
        settingsMap.redactCredentials = redact
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [
            [name: 'httper.1', type: 'text', multiple: false, value: 'http://x.test/api?apikey=KEY123&mode=on'],
            [name: 'cCmd.2', type: 'enum', multiple: false, value: 'setCode'],
            [name: 'cpVal1.2', type: 'number', multiple: false, value: 1],
            [name: 'cpVal2.2', type: 'text', multiple: false, value: '482913'],
            [name: 'cpVal2.3', type: 'text', multiple: false, value: '482913'],
            [name: 'httper.4', type: 'text', multiple: false, value: 'http://user:USERPW888@192.0.2.1/x'],
            [name: 'httper.5', type: 'text', multiple: false, value: 'http://h.invalid/?key=APPKEY607'],
            [name: 'accessToken', type: 'text', multiple: false, value: 'tok-1']]]) }
        when:
        Map rows = script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: ['settings']]).settings.collectEntries { [(it.name): it] }
        then:
        rows['httper.1'].value == (redact ? 'http://x.test/api?apikey=***redacted (password)***&mode=on' : 'http://x.test/api?apikey=KEY123&mode=on')
        rows['httper.4'].value == (redact ? 'http://user:***redacted (password)***@192.0.2.1/x' : 'http://user:USERPW888@192.0.2.1/x')
        // key= is not a credential name, so it reads as stored, unmarked.
        rows['httper.5'].value == 'http://h.invalid/?key=APPKEY607' && !rows['httper.5'].containsKey('redacted')
        ['cpVal1.2', 'cpVal2.2'].every { rows[it].value == (redact ? null : (it == 'cpVal1.2' ? 1 : '482913')) && rows[it].redacted == (redact ? true : null) }
        rows['cpVal2.3'].value == '482913'
        rows['accessToken'].value == '***redacted (access token)***'
        and: 'a value carrying any marker is marked, and an unmasked one is not'
        ['httper.1', 'httper.4'].every { rows[it].redacted == (redact ? true : null) }
        rows['accessToken'].redacted == true
        !rows['cCmd.2'].containsKey('redacted')
        !rows['cpVal2.3'].containsKey('redacted')
        where:
        redact << [true, false]
    }

    // An access_token= inside a URL follows Hide access tokens (always on for a per-client token); the row it changes is
    // marked like any other, beside a credential the other setting masks.
    @spock.lang.Unroll
    def 'a URL access_token in a setting and in a local is masked and marked: #state'() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = creds
        settingsMap.redactAccessTokens = tokens
        if (client) script.callerClient = [id: 'c1']
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [
            [name: 'httper.1', type: 'text', multiple: false, value: 'http://h/cb?apikey=K1&access_token=TOK777&mode=on']]]) }
        nativeState.allLocalVars.callback = [type: 'string', value: 'http://h/cb?access_token=TOK888']
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: ['settings']])
        Map setting = document.settings.find { it.name == 'httper.1' }
        Map local = document.localVariables.find { it.name == 'callback' }
        boolean hide = tokens || client
        then:
        setting.value == "http://h/cb?apikey=${creds || client ? '***redacted (password)***' : 'K1'}&access_token=${hide ? '***redacted (access token)***' : 'TOK777'}&mode=on".toString()
        setting.redacted == (hide || creds || client ? true : null)
        local.value == (hide ? 'http://h/cb?access_token=***redacted (access token)***' : 'http://h/cb?access_token=TOK888')
        local.redacted == (hide ? true : null)
        cleanup:
        script.callerClient = null
        where:
        state                          | creds | tokens | client
        'tokens hidden'                | false | true   | false
        'nothing hidden'               | false | false  | false
        'both hidden'                  | true  | true   | false
        'a per-client token'           | false | false  | true
    }

    def 'a verified write whose document read-back fails says so in its own key, not as a nested document'() {
        given:
        def reads = 0
        def passed = null
        script.metaClass.toolGetRuleDocument = { Map args, Object health, Map lock -> reads++; passed = health; [success: false, ruleId: 42L, error: 'Rule 42 could not be read: boom', note: 'retrying once is safe'] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        reads == 1
        passed == false
        !result.containsKey('document')
        result.documentReadError == 'Rule 42 could not be read: boom'
        result.note.contains('written and verified') && result.note.contains('Do not send them again')
    }

    def 'a verified write whose document is too large to send keeps its receipt and backup key and leaves the document out'() {
        given:
        def backups = backupsOn()
        script.metaClass.toolGetRuleDocument = { Map args, Object health, Map lock -> [ruleId: 42L, actions: [[id: '1', text: 'x' * 200000]]] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.ruleId == 42L
        result.backup.backupKey == 'k'
        backups == [42]
        result.documentOmitted == true
        !result.containsKey('document')
        result.note.contains('written and verified') && result.note.contains('Do not send them again') && result.note.contains('nextCursor')
    }

    def 'a verified write whose read-back comes back paged leaves the document out rather than passing on its read-on note'() {
        given:
        script.metaClass._responseSizeLimitBytes = { -> 20000 }
        nativeState.allLocalVars = (1..6).collectEntries { n -> [("big${n}".toString()): [type: 'string', value: 'x' * 5000]] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.documentOmitted == true
        !result.containsKey('document')
        !result.containsKey('pagedSection') && !result.containsKey('nextCursor')
        result.note.contains('Do not send them again')
    }

    def 'a verified write whose document fits returns it inline'() {
        given:
        script.metaClass.toolGetRuleDocument = { Map args, Object health, Map lock -> [ruleId: 42L, actions: [[id: '1', text: 'x' * 1000]]] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.document.actions[0].text.size() == 1000
        !result.containsKey('documentOmitted')
    }

    def 'a verified write whose document read-back throws is still a successful write with the read error beside it'() {
        given: "the read-back's rule lookup throws instead of returning a failed read"
        script.metaClass.toolGetRuleDocument = { Map args, Object health, Map lock -> throw new IllegalStateException('lookup timed out') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        !result.containsKey('document')
        result.documentReadError == 'lookup timed out'
        result.note.contains('written and verified') && result.note.contains('Do not send them again')
    }

    def 'an expression change on id 0 is refused before anything is read or written, pointing at a required change'() {
        given:
        def backups = backupsOn()
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'expression', value: [id: id, tokens: ['4']]]]])
        then:
        def e = thrown(IllegalArgumentException)
        e.message == "changes[0]: Expression 0 is the Required Expression: change it with {part:'required', value:{tokens}}, which also updates the conditions it uses"
        backups.isEmpty()
        events.empty
        where:
        id << [0, '0']
    }

    @spock.lang.Unroll
    def 'hub_set_rule via dispatch refuses an expression change on id 0 as an isError validation result (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [[part: 'expression', value: [id: 0, tokens: ['4']]]]]])
        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Expression 0 is the Required Expression')
        events.empty
        where:
        useGateways << [true, false]
    }

    // Live: expression ids "00" and "-0" were accepted as new expressions, since a text compare let them past the id-0 check.
    @spock.lang.Unroll
    def 'a non-canonical row id #id in a #part change is refused before anything is read or written'() {
        given:
        def backups = backupsOn()
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [change]])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('changes[0]: ')
        e.message.contains('plain number')
        backups.isEmpty()
        events.empty
        where:
        part         | id    | change
        'expression' | '00'  | [part: 'expression', value: [id: '00', tokens: ['4']]]
        'expression' | '-0'  | [part: 'expression', value: [id: '-0', tokens: ['4']]]
        'expression' | '+1'  | [part: 'expression', value: [id: '+1', tokens: ['4']]]
        'condition'  | '04'  | [part: 'condition', value: [id: '04', capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: 'on']]]]
        'delete'     | '01'  | [part: 'delete', value: [part: 'action', id: '01']]
        'order'      | '03'  | [part: 'order', value: [ids: ['03', '1']]]
        'action'     | '-1'  | [part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', condition: '-1', fields: [[name: 'logmsg.#', type: 'textarea', value: 'x']]]]
    }

    @spock.lang.Unroll
    def 'hub_set_rule via dispatch refuses expression id #id as an isError validation result (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [[part: 'expression', value: [id: id, tokens: ['4']]]]]])
        then:
        response.result.isError == true
        // The message has no end punctuation of its own, so a period keeps it from running into the guide pointer.
        mcpDriver.parseInner(response).error.contains('with no sign or leading zero. See hub_get_tool_guide(')
        events.empty
        where:
        [id, useGateways] << [['00', '-0'], [true, false]].combinations()
    }

    // Live: a URL read back with its apikey masked, edited and written back, stored the marker in place of the key.
    @spock.lang.Unroll
    def 'a change whose #what carries a redaction marker is refused before the backup and any write'() {
        given:
        def backups = backupsOn()
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [change]])
        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('changes[0]: ')
        e.message.contains(named)
        e.message.contains('redaction marker')
        backups.isEmpty()
        events.empty
        where:
        what                     | named                    | change
        'URL field, part masked' | 'Field httper.#'         | [part: 'action', value: [id: '3', type: 'httpActs', subtype: 'getHTTPGet', fields: [[name: 'httper.#', type: 'text', value: 'http://192.0.2.1/api2?apikey=***redacted (password)***&mode=on']]]]
        'access token marker'    | 'Field httper.#'         | [part: 'action', value: [type: 'httpActs', subtype: 'getHTTPGet', fields: [[name: 'httper.#', type: 'text', value: 'http://h/cb?accessToken=***redacted (access token)***']]]]
        'list field value'       | 'Field state_#'          | [part: 'condition', value: [capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: ['on', '***redacted (password)***']]]]]
        'wait event field'       | 'Field tstate#'          | [part: 'action', value: [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [[capability: 'Switch', fields: [[name: 'tstate#', type: 'text', value: 'x ***redacted (password)***']]]]]]
        'local variable value'   | 'Local variable webhook' | [part: 'variable', value: [operation: 'set', name: 'webhook', value: 'http://h/x?key=***redacted (password)***']]
        'typed local create'     | 'Local variable count'   | [part: 'variable', value: [operation: 'create', name: 'count', type: 'integer', value: '***redacted (password)***']]
    }

    @spock.lang.Unroll
    def 'hub_set_rule via dispatch refuses a field value carrying a redaction marker as an isError validation result (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        def backups = backupsOn()
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [[part: 'action', value: [id: '3', type: 'httpActs', subtype: 'getHTTPGet',
            fields: [[name: 'httper.#', type: 'text', value: 'http://192.0.2.1/api2?apikey=***redacted (password)***&mode=on']]]]]]])
        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('httper.# contains a redaction marker')
        backups.isEmpty()
        events.empty
        where:
        useGateways << [true, false]
    }

    // Live: a condition on a device labelled with a URL showed its apikey in document.conditions while brokenRows masked it.
    @spock.lang.Unroll
    def 'the document sections mask a secret URL parameter and a lock code the way brokenRows do (redactCredentials=#redact)'() {
        given:
        settingsMap.redactCredentials = redact
        nativeState.capabsfalse = ['4': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        nativeState.capabstrue = ['5': 'cam http://192.0.2.1/?token=N15TRIG changed']
        // key= is not a credential name, so it reads as stored.
        nativeState.actions = ['3': [method: 'getLogMsg', text: 'Lock: setCode(1, 482913, Guest)'], '1': [method: 'getHTTPGet', url: 'http://h/x?api_key=N15ACT'],
                               '2': [method: 'getHTTPGet', url: 'http://h.invalid/?key=APPKEY607&token=N15TOK']]
        nativeState.actionList = ['3', '1', '2']
        nativeState.eval = ['0': ['4'], '7': ['http://h/?password=N15EXPR']]
        // Rule Machine's live line text prints the same secrets.
        lineTexts = ['conditionLabelN:4:false': 'cam http://192.0.2.1/?apikey=N15KEY is on', 'conditionLabelN:5:true': 'cam http://192.0.2.1/?token=N15TRIG changed',
                     'thisActionLabel:3': 'Lock: setCode(1, 482913, Guest)', 'thisActionLabel:1': 'GET http://h/x?api_key=N15ACT',
                     'thisActionLabel:2': 'GET http://h.invalid/?key=APPKEY607&token=N15TOK']
        // The lock-code parameters come from the health's status read, which carries the settings.
        statusSettings = [[name: 'cCmd.3', type: 'enum', value: 'setCode', deviceIdsForDeviceList: [], deviceList: null],
                          [name: 'cpVal2.3', type: 'text', value: '482913', deviceIdsForDeviceList: [], deviceList: null]]
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions', 'conditions', 'triggers', 'expressions']])
        String text = JsonOutput.toJson(document)
        then:
        ['N15KEY', 'N15TRIG', 'N15ACT', 'N15TOK', 'N15EXPR', '482913'].every { text.contains(it) == !redact }
        document.actions.find { it.id == '2' }.value.url == 'http://h.invalid/?key=APPKEY607&token=' + (redact ? '***redacted (password)***' : 'N15TOK')
        document.conditions['4'] == (redact ? 'cam http://192.0.2.1/?apikey=***redacted (password)*** is on' : 'cam http://192.0.2.1/?apikey=N15KEY is on')
        document.actions*.label.every { it instanceof String }
        document.actions[0].label.contains('482913') == !redact
        document.actions[1].label.contains('N15ACT') == !redact
        where:
        redact << [true, false]
    }

    @spock.lang.Unroll
    def 'hub_get_rule via dispatch masks a secret URL parameter in document.conditions (useGateways=#useGateways)'() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        nativeState.capabsfalse = ['4': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        lineTexts = ['conditionLabelN:4:false': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        when:
        def response = useGateways ? mcpDriver.callTool('hub_read_rules', [tool: 'hub_get_rule', args: [ruleId: 42, sections: ['conditions']]]) :
            mcpDriver.callTool('hub_get_rule', [ruleId: 42, sections: ['conditions']])
        def inner = mcpDriver.parseInner(response)
        then:
        inner.conditions['4'] == 'cam http://192.0.2.1/?apikey=***redacted (password)*** is on'
        !response.toString().contains('N15KEY')
        where:
        useGateways << [false, true]
    }

    def "a write's per-change label is masked as the document is"() {
        given:
        script.metaClass._nmUpsertCondition = { Long id, boolean trigger, Map value -> events << 'condition'; [success: true, id: '7', label: 'cam http://192.0.2.1/?apikey=N15KEY is on'] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'condition', value: [capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: 'on']]]]]])
        then:
        result.success == true
        result.results[0].result.label == 'cam http://192.0.2.1/?apikey=***redacted (password)*** is on'
        !JsonOutput.toJson(result).contains('N15KEY')
    }

    // Live: results[1].result.variable read {name:'apiKey', value:<secret>} while document.variables.apiKey in the same
    // response read {value:null, redacted:true}.
    @spock.lang.Unroll
    def "a variable change's result reads #name like the document's local (credentials=#credentials, tokens=#tokens)"() {
        given:
        settingsMap.redactCredentials = credentials
        settingsMap.redactAccessTokens = tokens
        nativeState.allLocalVars.put(name, [type: 'string', value: 'before'])
        script.metaClass._nmLocal = { Long id, String op, String n = null, Object value = null, String type = null ->
            events << 'variable'; [success: true, partial: false, variable: [name: n, type: 'string', value: value]] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'variable', value: [operation: 'set', name: name, value: stored]]]])
        then:
        result.success == true
        result.results[0].result.variable == expected
        where:
        name          | stored        | credentials | tokens || expected
        'apiKey'      | 'SECRETV9'    | true        | false  || [name: 'apiKey', type: 'string', value: null, redacted: true]
        'apiKey'      | 'SECRETV9'    | false       | false  || [name: 'apiKey', type: 'string', value: 'SECRETV9']
        'accessToken' | 'TOKV9TOKV9'  | false       | true   || [name: 'accessToken', type: 'string', value: '***redacted (access token)***', redacted: true]
        'webhook'     | 'http://h/x?apikey=K9' | true | false || [name: 'webhook', type: 'string', value: 'http://h/x?apikey=***redacted (password)***', redacted: true]
        'plainNote'   | 'plain'       | true        | false  || [name: 'plainNote', type: 'string', value: 'plain']
    }

    def "hub_set_rule create via dispatch keeps a credential-named variable's value out of its per-change result"() {
        given:
        script.metaClass._nmLocal = { Long id, String op, String n = null, Object value = null, String type = null ->
            events << 'variable'; [success: true, partial: false, variable: [name: n, type: type, value: value]] }
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'create', confirm: true, args: [parentId: 28, name: 'Masked var',
            changes: [[part: 'variable', value: [operation: 'create', name: 'apiKey', type: 'string', value: 'SECRETV9']]]]])
        def inner = mcpDriver.parseInner(response)
        then:
        inner.results[0].result.variable.redacted == true
        !response.toString().contains('SECRETV9')
    }

    // The rows are masked with what the read already holds: no settings read of their own.
    @spock.lang.Unroll
    def 'a #what read masks its rows from the reads it already makes (#gets settings reads)'() {
        given:
        nativeState.capabsfalse = ['4': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        lineTexts = ['conditionLabelN:4:false': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        when:
        def document = script.toolGetRuleDocument(args)
        then:
        document.success != false
        document.health instanceof Map
        document.conditions['4'] == 'cam http://192.0.2.1/?apikey=***redacted (password)*** is on'
        hubGet.calls.count { it.path == '/installedapp/settings/42' } == gets
        hubGet.calls.count { it.path == '/installedapp/statusJson/42' } == 1
        where:
        what              | args                                                                   | gets
        'default'         | [ruleId: 42, localVariables: true]                                     | 1
        'conditions-only' | [ruleId: 42, localVariables: true, sections: ['conditions']]           | 0
        'hub_set_rule'    | [ruleId: 42]                                                           | 1
    }

    // With the status read failing, the lock-code parameters come from the settings section when it is read; when it is
    // not, the rows are still returned with URL secrets masked, every long number in the actions masked, and a note.
    @spock.lang.Unroll
    def 'a #what read whose status read fails keeps its health and does not return a lock code in clear'() {
        given:
        hubGet.register('/installedapp/statusJson/42') { q -> throw new IllegalStateException('status down') }
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'cCmd.3', type: 'enum', multiple: false, value: 'setCode'],
            [name: 'cpVal2.3', type: 'text', multiple: false, value: '482913']]]) }
        nativeState.capabsfalse = ['4': 'cam http://192.0.2.1/?apikey=N15KEY is on']
        nativeState.actions = ['3': [method: 'getDefinedAction', text: 'Lock: setCode(1, 482913, Guest)'], '1': [method: 'getLogMsg']]
        lineTexts = ['conditionLabelN:4:false': 'cam http://192.0.2.1/?apikey=N15KEY is on', 'thisActionLabel:3': 'Lock: setCode(1, 482913, Guest)']
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, localVariables: true] + (sections ? [sections: sections] : [:]))
        String text = JsonOutput.toJson(document)
        then:
        document.success != false
        document.health.checkErrors.any { it.contains('status down') }
        !text.contains('N15KEY') && !text.contains('482913')
        document.containsKey('lockCodesNote') == noted
        where:
        what              | sections                    | noted
        'default'         | null                        | false
        'actions-only'    | ['actions', 'conditions']   | true
    }

    @spock.lang.Unroll
    def 'a verified update whose results cannot be masked keeps its success and backup key, its results cut to part and success (#why)'() {
        given:
        def backups = backupsOn()
        // A lock whose texts are not a map makes the masking itself throw.
        script.metaClass._ndWriteLock = { Map before, List changes, boolean created -> why == 'no lock' ? null : [names: [], codes: [], texts: 'not a map'] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.backup.backupKey == 'k'
        result.results == [[part: 'action', success: true]]
        result.resultsNote.contains('keeps only its part and success')
        backups == [42]
        where:
        why << ['no lock', 'masking throws']
    }

    // The variable-row pass ran outside the guard, so a throw there lost the verified write's receipt and backup key.
    def "a verified update whose variable result cannot be masked still returns its receipt, results cut to part and success"() {
        given:
        def backups = backupsOn()
        script.metaClass._nmLocal = { Long id, String op, String n = null, Object value = null, String type = null ->
            events << 'variable'; [success: true, partial: false, variable: [name: n, type: 'integer', value: value]] }
        script.metaClass._rmPublicLocalVariable = { String name, Map row -> throw new IllegalStateException('variable pass failed') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 5]]]])
        then:
        result.success == true
        result.backup.backupKey == 'k'
        result.results == [[part: 'variable', success: true]]
        result.resultsNote.contains('variable pass failed')
        backups == [42]
    }

    def 'a condition or trigger label in the per-change results comes back as Rule Machine drew it, as in the document'() {
        expect:
        script._ndMaskResults([results: [[part: 'condition', result: [success: true, label: "Temp <5> A(<span class='text-color'>72</span>) is < 70.0"]],
                                         [part: 'action', result: [success: true, id: '4']], [part: 'order', result: null]]], [names: [], codes: []]) ==
            [results: [[part: 'condition', result: [success: true, label: "Temp <5> A(<span class='text-color'>72</span>) is < 70.0"]],
                       [part: 'action', result: [success: true, id: '4']], [part: 'order', result: null]]]
    }

    // A native restore rebuilds with no changes and no before-health, so it has no per-change results and no lock.
    def 'a write with no per-change results is neither cut nor logged as cut'() {
        given:
        List warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warnings << message }
        when:
        def result = script._ndApply(42L, [], false)
        then:
        result.success == true
        result.results == []
        !result.containsKey('resultsNote')
        !warnings.any { it.contains('per-change results were cut') }
    }

    // The before-health also yields the lock-code parameters, so a PIN the rule already stores is masked in the
    // per-change results and in the read-back document, which reads no health of its own.
    def 'an update on a rule that already stores a setCode PIN keeps it out of the whole result, its results whole'() {
        given:
        statusSettings = [[name: 'cCmd.3', type: 'enum', value: 'setCode', deviceIdsForDeviceList: [], deviceList: null],
                          [name: 'cpVal2.3', type: 'text', value: '482913', deviceIdsForDeviceList: [], deviceList: null]]
        nativeState.actions = ['3': [method: 'getDefinedAction', text: 'Lock: setCode(1, 482913, Guest)'], '1': [method: 'getLogMsg']]
        script.metaClass._nmUpsertAction = { Long id, Map value -> events << 'action'; [success: true, partial: false, id: '6', label: 'Log: the code is 482913 now'] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        !JsonOutput.toJson(result).contains('482913')
        result.results[0].result.label == 'Log: the code is ***redacted (password)*** now'
        result.results[0].result.id == '6'
        !result.containsKey('resultsNote')
    }

    def 'a document section whose masking throws is left out with its error, the health and the other sections stay'() {
        given:
        def bomb = new Object() { String toString() { throw new IllegalStateException('unreadable row key') } }
        Map document = [health: [ok: true], ruleId: 42L, conditions: [(bomb): 'cam http://h/?apikey=N16KEY is on'], actions: ['1': 'GET http://h/?apikey=N16ACT']]
        when:
        script._ndMaskRows(document, [names: [], codes: []])
        then:
        document.conditions == null
        document.conditionsError.contains('IllegalStateException')
        !document.conditionsError.contains('unreadable row key')
        document.health == [ok: true]
        document.actions == ['1': 'GET http://h/?apikey=***redacted (password)***']
        !document.toString().contains('N16KEY') && !document.toString().contains('N16ACT')
    }

    // A health that read the status settings fills marked.lock, which is not the marked rows: an update must still refuse.
    def 'an update whose before-health filled only the lock and not the marked rows is refused before its backup'() {
        given:
        def backups = backupsOn()
        script.metaClass._rmCheckRuleHealth = { Integer id, Map marked = null ->
            if (marked != null) marked.lock = [names: [], codes: []]
            [broken: false, disabledActions: [], brokenRows: [], checkErrors: []]
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == false
        result.error.contains('marked rows could not be read before the write')
        backups.isEmpty()
        events.empty
    }

    def "a create's per-change label is masked, with nothing read for it"() {
        given:
        script.metaClass._nmUpsertCondition = { Long id, boolean trigger, Map value -> events << 'condition'; [success: true, id: '7', label: 'cam http://192.0.2.1/?apikey=N15KEY is on'] }
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Masked create', confirm: true,
            changes: [[part: 'condition', value: [capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: 'on']]]]]])
        then:
        result.success == true
        result.results[0].result.label == 'cam http://192.0.2.1/?apikey=***redacted (password)*** is on'
        !JsonOutput.toJson(result).contains('N15KEY')
    }

    def "a write that adds a setCode action has the PIN it sends masked in that change's result"() {
        given:
        script.metaClass._nmUpsertAction = { Long id, Map value -> events << 'action'; [success: true, id: '6', label: 'Lock: setCode(1, 482913, Guest)'] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'action', value: [type: 'modeActs', subtype: 'getDefinedAction', fields: [
            [name: 'cCmd.#', type: 'enum', value: 'setCode'], [name: 'cpVal1.#', type: 'number', value: 1], [name: 'cpVal2.#', type: 'text', value: '482913']]]]]])
        then:
        result.success == true
        result.results[0].result.label == 'Lock: setCode(1, ***redacted (password)***, Guest)'
        !JsonOutput.toJson(result).contains('482913')
    }

    // Live: http://h/cb?accessToken=W2TOK came back in clear with Hide access tokens on.
    @spock.lang.Unroll
    def 'a camelCase accessToken URL parameter in a setting and a local follows Hide access tokens (redactAccessTokens=#tokens)'() {
        given:
        settingsMap.redactAccessTokens = tokens
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [
            [name: 'httper.1', type: 'text', multiple: false, value: 'http://h/cb?accessToken=W2TOK&mode=on']]]) }
        nativeState.allLocalVars.callback = [type: 'string', value: 'http://h/cb?accessToken=W2LOC']
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, localVariables: true, sections: ['settings']])
        Map setting = document.settings.find { it.name == 'httper.1' }
        Map local = document.localVariables.find { it.name == 'callback' }
        then:
        setting.value == (tokens ? 'http://h/cb?accessToken=***redacted (access token)***&mode=on' : 'http://h/cb?accessToken=W2TOK&mode=on')
        setting.redacted == (tokens ? true : null)
        local.value == (tokens ? 'http://h/cb?accessToken=***redacted (access token)***' : 'http://h/cb?accessToken=W2LOC')
        local.redacted == (tokens ? true : null)
        where:
        tokens << [true, false]
    }

    @spock.lang.Unroll
    def 'hub_get_rule via dispatch masks a camelCase accessToken URL parameter (useGateways=#useGateways)'() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [
            [name: 'httper.1', type: 'text', multiple: false, value: 'http://h/cb?accessToken=W2TOK&mode=on']]]) }
        nativeState.allLocalVars.callback = [type: 'string', value: 'http://h/cb?accessToken=W2LOC']
        when:
        def response = useGateways ? mcpDriver.callTool('hub_read_rules', [tool: 'hub_get_rule', args: [ruleId: 42, sections: ['settings']]]) :
            mcpDriver.callTool('hub_get_rule', [ruleId: 42, sections: ['settings']])
        def inner = mcpDriver.parseInner(response)
        then:
        inner.settings.find { it.name == 'httper.1' }.redacted == true
        inner.localVariables.find { it.name == 'callback' }.redacted == true
        !response.toString().contains('W2TOK') && !response.toString().contains('W2LOC')
        where:
        useGateways << [false, true]
    }

    def 'an expression or Required Expression naming a condition whose device is gone is refused before the backup (#part)'() {
        given: "condition 4's device is gone, so Rule Machine draws it empty"
        def backups = backupsOn()
        nativeState.inUseConds = []
        lineTexts['conditionLabelN:4:false'] = ''
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [change]])
        then:
        !result.success
        !result.partial
        result.error == "changes[0]: Expression names condition 4, whose device is gone, so Rule Machine would mark it broken; name another condition, or give condition 4 a device first (earlier in the same batch works)"
        backups.isEmpty()
        events.empty
        where:
        part         | change
        'expression' | [part: 'expression', value: [id: '3', tokens: ['4']]]
        'required'   | [part: 'required', value: [tokens: ['NOT', '4']]]
    }

    def 'an action naming a condition whose device is gone is refused before the backup, so an earlier variable never lands (#label)'() {
        given: "condition 4's device is gone, so Rule Machine draws it empty, used or not"
        def backups = backupsOn()
        nativeState.inUseConds = inUse
        lineTexts['conditionLabelN:4:false'] = ''
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'create', name: 'v17a', type: 'integer', value: 1]]] + batch])
        then:
        !result.success
        !result.partial
        result.error == "changes[1]: Action names condition 4, whose device is gone, so Rule Machine would mark it broken; name another condition, or give condition 4 a device first (earlier in the same batch works)"
        backups.isEmpty()
        events.empty
        where:
        label                        | inUse | batch
        'IF expression'              | []    | [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]], logChange(), [part: 'terminator', value: [subtype: 'endIf']]]
        'IF then END-IF'             | []    | [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]], [part: 'terminator', value: [subtype: 'endIf']]]
        'IF then END-IF, marked'     | ['4'] | [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]], [part: 'terminator', value: [subtype: 'endIf']]]
        'simple condition'           | []    | [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', condition: '4', fields: [[name: 'logmsg.#', type: 'textarea', value: 'x']]]]]
    }

    // Live: [create a local, edit action 1 without a condition key] on an action gated on a condition whose device was
    // deleted wrote the local, rolled the action back and reported partial:true.
    def 'an action edit that keeps its gate on a gone condition is refused before the backup, so an earlier variable never lands (#label)'() {
        given: "action 3 is gated on condition 4, whose device is gone"
        def backups = backupsOn()
        nativeState.inUseConds = ['4']
        nativeState.actions = ['3': gated, '1': [method: 'getLogMsg']]
        nativeState.capabsfalse = ['4': 'Switch is on', '2': 'two']
        lineTexts['conditionLabelN:4:false'] = ''
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'variable', value: [operation: 'create', name: 'lvB', type: 'integer', value: 1]], edit]])
        then:
        !result.success
        !result.partial
        result.error == "changes[1]: Action 3 stays gated on condition 4, whose device is gone, so Rule Machine would mark it broken; move it to another condition in this change, or give condition 4 a device first (earlier in the same batch works)"
        backups.isEmpty()
        events.empty
        where:
        label                      | gated                                   | edit
        'simple condition kept'    | [method: 'getLogMsg', cond: '4']        | [part: 'action', value: logChange().value + [id: '3']]
    }

    def 'an action edit that keeps a gone gate passes when the batch repairs the condition first or the edit replaces the gate (#label)'() {
        given:
        Map marked = [inUse: ['4'], emptied: ['4']]
        nativeState.actions = ['3': [method: 'getLogMsg', cond: '4'], '1': [method: 'getLogMsg']]
        nativeState.capabsfalse = ['4': 'Switch is on', '2': 'two']
        def repair = [part: 'condition', value: [id: '4', capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges(batch.collect { it == 'repair' ? repair : it }), marked)
        then:
        noExceptionThrown()
        where:
        label                                   | batch
        'repaired first'                        | ['repair', [part: 'action', value: logChange().value + [id: '3']]]
        'gate moved'                            | [[part: 'action', value: logChange().value + [id: '3', condition: '2']]]
    }

    def 'a batch that gives a gone condition a device again may then name it in an action'() {
        given:
        Map marked = [inUse: [], emptied: ['4']]
        def repair = [part: 'condition', value: [id: '4', capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([repair] + actions), marked)
        then:
        noExceptionThrown()
        where:
        actions << [
            [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]], [part: 'terminator', value: [subtype: 'endIf']]],
            [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', condition: '4', fields: [[name: 'logmsg.#', type: 'textarea', value: 'x']]]]]
        ]
    }

    def 'a batch that gives a gone condition a device again may then name it in the Required Expression'() {
        given: "condition 4's device is gone"
        Map marked = [inUse: [], emptied: ['4']]
        def repair = [part: 'condition', value: [id: '4', capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        def required = [part: 'required', value: [tokens: ['4']]]
        when:
        script._ndPreflight(42L, script._ndChanges([repair, required]), marked)
        then:
        noExceptionThrown()
        when: 'the repair comes after the expression, supplies no device, or fills only a relative device, not the picker'
        script._ndPreflight(42L, script._ndChanges(batch), marked)
        then:
        def error = thrown(IllegalArgumentException)
        error.message.endsWith('Expression names condition 4, whose device is gone, so Rule Machine would mark it broken; name another condition, or give condition 4 a device first (earlier in the same batch works)')
        where:
        batch << [
            [[part: 'required', value: [tokens: ['4']]], [part: 'condition', value: [id: '4', capability: 'Switch', fields: [
                [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]],
            [[part: 'condition', value: [id: '4', capability: 'Switch', fields: [
                [name: 'rDev_#', type: 'capability.switch', value: []], [name: 'state_#', type: 'enum', value: 'on']]]], [part: 'required', value: [tokens: ['4']]]],
            [[part: 'condition', value: [id: '4', capability: 'Switch', fields: [
                [name: 'relDevice_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]], [part: 'required', value: [tokens: ['4']]]]
        ]
    }

    def 'a repair whose device does not take fails at the condition, before the Required Expression that names it is sent'() {
        given: "condition 4's device is gone, and the condition write reports success but leaves it so"
        backupsOn()
        nativeState.inUseConds = []
        lineTexts['conditionLabelN:4:false'] = ''
        script.metaClass._nmUpsertCondition = { Long id, boolean trigger, Map value -> events << 'condition'; [success: true, id: '4', partial: false] }
        script.metaClass._nmSetRequired = { Long id, List tokens -> events << 'required'; [success: true] }
        def repair = [part: 'condition', value: [id: '4', capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [repair, [part: 'required', value: [tokens: ['4']]]]])
        then:
        !result.success
        result.partial
        result.results.size() == 1
        result.results[0].result.success == false
        result.error == 'Condition 4 still has no device after the change, so the repair did not take'
        result.remaining == [[part: 'required', value: [tokens: ['4']]]]
        events.contains('condition') && !events.contains('required')
        !events.any { it instanceof Map && it.path == '/installedapp/update/json' }
    }

    def 'a change refused by its own arguments leaves the update unwritten; any other failure of the first change may have written'() {
        given:
        script.metaClass._nmUpsertAction = { Long id, Map value -> events << 'action'; throw failure }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial == landed
        result.note.startsWith(landed ? 'Changes before the failure may have been written' : 'No change was written.')
        where:
        failure                                          | landed
        new IllegalArgumentException('Native action does not exist') | false
        new IllegalStateException('hub stopped answering')            | true
    }

    def 'a Done the hub rejects still puts a stopped and paused rule back, then fails saying Done was pressed'() {
        given:
        lifecycle.stopped = true
        lifecycle.paused = true
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]; lifecycle.stopped = false; lifecycle.paused = false; [status: 500] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == "Native Done was rejected; the rule's stopped and paused state was verified unchanged"
        result.note.startsWith('Every change was written and Done was sent, but it may or may not have taken, or a check after it failed.')
        events.count { it == 'stopRule' } == 1
        events.count { it == 'pausRule' } == 1
        lifecycle.stopped && lifecycle.paused
    }

    def 'a rule broken after Done is put back stopped and paused before the failure returns'() {
        given:
        lifecycle.stopped = true
        lifecycle.paused = true
        def spec = this
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentChild(events, lifecycle, nativeState.allLocalVars, typedSettings)
            child.brokenCheck = { -> spec.events.any { it instanceof Map && it.path == '/installedapp/update/json' } }
            child.stateOf = { -> spec.nativeState }
            child
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error == 'Native rule health failed after Done'
        events.count { it == 'stopRule' } == 1
        events.count { it == 'pausRule' } == 1
        lifecycle.stopped && lifecycle.paused
    }

    def 'a health read after Done that carries no broken flag presses no stop or pause button'() {
        given: 'after Done the compiled read answers without broken, stopped or paused, which would read as false'
        lifecycle.paused = true
        hubGet.register('/app/ruleBuilderJson/42') { q ->
            boolean done = events.any { it instanceof Map && it.path == '/installedapp/update/json' }
            JsonOutput.toJson(done ? [actionList: nativeState.actionList] : nativeState + [broken: broken] + lifecycle)
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error == 'Native rule health failed after Done'
        !events.contains('pausRule') && !events.contains('stopRule')
    }

    def 'a receipt too large for the response keeps success and the backup key, with its lists cut to counts'() {
        given:
        def backups = backupsOn()
        script.metaClass._responseSizeLimitBytes = { -> 12000 }
        script.metaClass.toolGetRuleDocument = { Map args, Object health, Map lock -> [ruleId: 42L] }
        List many = (1..200).collect { [filter: 'true', handler: 'h', name: "switch${it}".toString(), subscriptionData: null, type: 'DEVICE', typeId: it, typeName: 'Lamp'] }
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([eventSubscriptions: many, scheduledJobs: [],
            installedApp: [id: 42, label: 'Doc rule', disabled: false, installed: true, appType: [name: 'Rule-5.1', namespace: 'hubitat']],
            appSettings: statusSettings, appState: (nativeState + lifecycle).collect { k, v -> [name: k, value: v] }]) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.backup.backupKey == 'k'
        backups == [42]
        !result.containsKey('eventSubscriptions') && !result.containsKey('scheduledJobs')
        result.eventSubscriptionCount == 200
        result.scheduledJobCount == 0
        result.results == [[part: 'action', success: true]]
        result.trimmed.contains('hub_get_app_config(appId: 42, includeStatus: true)')
    }

    def 'the tool-result cap is 99,000 bytes in a request, a detached slice and a background worker alike'() {
        given:
        def field = script.class.getDeclaredField('mrtrWorkerSliceStartedAt')
        field.accessible = true
        when:
        field.set(script, inWorker ? 1L : null)
        script._keepRequestSettings(snapshot)
        def cap = script._responseSizeLimitBytes()
        then:
        cap == expected
        cleanup:
        field.set(script, null)
        script._keepRequestSettings(null)
        where:
        inWorker | snapshot                                                    | expected
        false    | null                                                        | 99000
        true     | [backupBeforeRuleEdits: 'true', backupEveryRuleWrite: null] | 99000
        true     | null                                                        | 99000
    }

    def 'the request snapshot a worker carries no transport, whatever the transport'() {
        when:
        def seen = null
        script.metaClass.toolUpdateRuleDocument = { Map args -> seen = script._requestSettingsSnapshot(); [success: true] }
        mcpDriver.requestSource = source
        mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [logChange()]]])
        then:
        !seen.containsKey('requestSource')
        where:
        source << ['local', 'cloud']
    }

    def 'a Done POST that throws in transport says Done was sent and may have taken'() {
        given:
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false -> events << [path: path, body: body]; throw new IOException('connection reset') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == "Native Done failed: connection reset; the rule's stopped and paused state was verified unchanged"
        result.note.startsWith('Every change was written and Done was sent, but it may or may not have taken, or a check after it failed. Do not send the changes again: read the rule with hub_get_rule before anything else.')
    }

    // Done renders the rule's page, whose error can quote a stored value; nothing rendered says which settings are secret.
    def 'a Done page error quoting a stored secret is masked in the result and the log'() {
        given:
        statusSettings = [[name: 'httpPw', type: 'password', value: 'R18SECRETPW', deviceIdsForDeviceList: [], deviceList: null]]
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]
            [status: 200, data: JsonOutput.toJson([configPage: [name: 'mainPage', error: 'For input string: "R18SECRETPW"']])]
        }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error.startsWith('Native Done failed: Native form reported an error: For input string: "***redacted (password)***"')
        !JsonOutput.toJson(result).contains('R18SECRETPW')
        !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.message.contains('***redacted (password)***') && it.extra?.stackTrace }
    }

    def 'a Done that lands and then throws, or answers a body that is not JSON, still puts a stopped and paused rule back, once (#why)'() {
        given:
        lifecycle.stopped = true
        lifecycle.paused = true
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]; lifecycle.stopped = false; lifecycle.paused = false
            if (answer == null) throw new IOException('connection reset')
            answer
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error.startsWith('Native Done failed: ' + error)
        result.error.endsWith("; the rule's stopped and paused state was verified unchanged")
        events.count { it instanceof Map && it.path == '/installedapp/update/json' } == 1
        events.count { it == 'stopRule' } == 1
        events.count { it == 'pausRule' } == 1
        lifecycle.stopped && lifecycle.paused
        where:
        why            | answer                              | error
        'transport'    | null                                | 'connection reset'
        'not JSON'     | [status: 200, data: '<html>oops']   | 'Native form returned unreadable JSON'
        'rejected'     | [status: 200, data: [status: 'error']] | 'Native form rejected the request'
    }

    def 'a Done that throws with the lifecycle unreadable after it says the restore was not verified'() {
        given:
        lifecycle.paused = true
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]; throw new IOException('connection reset') }
        hubGet.register('/app/ruleBuilderJson/42') { q ->
            boolean done = events.any { it instanceof Map && it.path == '/installedapp/update/json' }
            if (done) throw new IOException('hub busy')
            JsonOutput.toJson(nativeState + [broken: broken] + lifecycle)
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == "Native Done failed: connection reset; the rule's stopped and paused state could not be verified unchanged: check it with hub_get_rule (hub busy)"
        !events.contains('pausRule') && !events.contains('stopRule')
    }

    def 'a restore press that throws after a successful Done fails saying the lifecycle could not be verified, and why'() {
        given:
        lifecycle.paused = true
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]; lifecycle.paused = false; [status: 200, data: [:]] }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << "${message} ${extra}".toString() }
        def spec = this
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentChild(events, lifecycle, nativeState.allLocalVars, typedSettings)
            child.brokenCheck = { -> spec.broken }
            child.stateOf = { -> spec.nativeState }
            child.pressFailure = { String name -> throw new IOException('button timeout at http://u:PW77@h.example/') }
            child
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == "Native Done was sent; the rule's stopped and paused state could not be verified unchanged: check it with hub_get_rule (button timeout at http://u:***redacted (password)***@h.example/; a stop or pause button press was already sent)"
        records.any { it.contains('stopped and paused state after Done failed: button timeout') }
        !records.toString().contains('PW77')
        events.count { it == 'pausRule' } == 1
    }

    def 'a create whose Done throws reports the Done failure without a stopped or paused verdict'() {
        given:
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false ->
            events << [path: path, body: body]; throw new IOException('connection reset') }
        when:
        def result = script._ndApply(42L, [logChange()], true)
        then:
        !result.success
        result.error == 'Native Done failed: connection reset'
        !result.error.contains('stopped and paused')
    }

    def 'a paused flag that reads but is not a flag after Done fails the update rather than passing as unpaused'() {
        given:
        hubGet.register('/app/ruleBuilderJson/42') { q ->
            boolean done = events.any { it instanceof Map && it.path == '/installedapp/update/json' }
            JsonOutput.toJson(nativeState + [broken: broken] + lifecycle + (done ? [paused: 'unknown'] : [:]))
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error == 'Native stopped or paused state could not be read after Done'
        !events.contains('pausRule') && !events.contains('stopRule')
    }

    def 'a marked row whose live value changes during the write is not a new row'() {
        given: "live: Rule Machine draws a condition's current result in a span of its own"
        lineTexts['thisActionLabel:3'] = { -> 'IF (' + marker('Condition') + "<span class='text-hubitat-warning'> ${events.contains('action') ? 'TRUE' : 'FALSE'}</span>) Log: 'gated'\n" }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
    }

    def 'an update that marks an action while another is disabled fails after the write'() {
        given:
        nativeState.disabledActions = ['3']
        lineTexts = ['thisActionLabel:3': "<span class='text-hubitat-danger'><i>Log: 'off'\n</i></span>",
                     'thisActionLabel:1': { -> events.contains('action') ? 'IF (' + marker('Condition') + ") Log: 'gated'\n" : "Log: 'gated'\n" }]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error.contains('The write adds rows Rule Machine marks broken: action 1')
    }

    def 'moving an action off a marked condition leaves that condition marked, which is not a new row'() {
        given: "before the write the action is gated on marked condition 4; after it nothing uses 4"
        lineTexts = ['conditionLabelN:4:false': '', 'thisActionLabel:3': { -> events.contains('action') ? "Log: 'moved'" : 'IF (' + marker('Condition') + ") Log: 'gated'" }]
        nativeState.inUseConds = ['4']
        nativeState.actions = ['3': [method: 'getLogMsg', cond: '4'], '1': [method: 'getLogMsg']]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.brokenRowsBefore == [[kind: 'condition', id: '4', text: ''], [kind: 'action', id: '3', text: 'IF (' + marker('Condition') + ") Log: 'gated'"]]
    }

    def 'an update checks each rule line once before its write and runs no second health check for its read-back'() {
        given:
        int labelReads = 0
        def spec = this
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentChild(events, lifecycle, nativeState.allLocalVars, typedSettings)
            child.lineText = { String method, List args -> if (args == ['5', true]) labelReads++; 'drawn' }
            child.stateOf = { -> spec.nativeState }
            child
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange(), [part: 'delete', value: [part: 'condition', id: '4']]], confirm: true])
        then: 'one read for the health check before the write (the batch check reuses it), one for the check after it and one for the returned document'
        result.success == true
        labelReads == 3
        !result.document.containsKey('health')
    }

    // Rule Machine saves a line's text only when the line is edited, so after a device rename the saved strings are stale.
    private void staleRule() {
        nativeState.actions = ['3': [method: 'getLogMsg', indent: 0], '1': [method: 'getLogMsg', indent: 1, label: 'Log: Old name']]
        nativeState.capabsfalse = ['4': 'Old name is on']
        nativeState.capabstrue = ['5': 'Old name turns on']
        lineTexts = ['conditionLabelN:4:false': 'New name is on', 'conditionLabelN:5:true': 'New name turns on',
                     'thisActionLabel:3': 'On: New name', 'thisActionLabel:1': "\tLog: 'New name'"]
    }

    def 'a read takes each line text from Rule Machine, not the saved strings'() {
        given:
        staleRule()
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions', 'conditions', 'triggers']])
        then:
        document.conditions == ['4': 'New name is on']
        document.triggers == ['5': 'New name turns on']
        document.actions == [[id: '3', label: 'On: New name', value: [method: 'getLogMsg', indent: 0]],
                             [id: '1', label: "\tLog: 'New name'", value: [method: 'getLogMsg', indent: 1]]]
        nativeState.actions['1'].label == 'Log: Old name'
        labelCalls.findAll { it[0] == 'conditionLabelN' } as Set == [['conditionLabelN', '4', false], ['conditionLabelN', '5', true]] as Set
        labelCalls.findAll { it[0] == 'thisActionLabel' }.takeRight(2) == [['thisActionLabel', '3'], ['thisActionLabel', '1']]
    }

    def 'a page of the actions labels every action in order, and keeps the nesting tab Rule Machine draws'() {
        given:
        staleRule()
        when:
        def page = script.toolGetRuleDocument([ruleId: 42, sections: ['actions'], cursor: '1', limit: 1])
        then:
        page.actions == [[id: '1', label: "\tLog: 'New name'", value: [method: 'getLogMsg', indent: 1]]]
        labelCalls.takeRight(2) == [['thisActionLabel', '3'], ['thisActionLabel', '1']]
    }

    def 'each line comes back as Rule Machine draws it: markup, nesting tab, line break, a name that holds tags, and nothing for a gone device'() {
        given: 'the live shape of a disabled action: a danger span around an italic line that ends in a line break'
        staleRule()
        lineTexts['thisActionLabel:3'] = "<span class='text-hubitat-danger'><i>Off: New name\n</i></span>"
        lineTexts['thisActionLabel:1'] = "\t<span class='text-hubitat-danger'><i>Log: 'New name'\n</i></span>"
        lineTexts['conditionLabelN:4:false'] = "Fan <b>Office</b> <Den>(<span class='text-color'>on</span>) is < 70 "
        lineTexts['conditionLabelN:5:true'] = ''
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions', 'conditions', 'triggers']])
        then:
        document.actions*.label == [lineTexts['thisActionLabel:3'], lineTexts['thisActionLabel:1']]
        document.conditions == ['4': lineTexts['conditionLabelN:4:false']]
        document.triggers == ['5': lineTexts['conditionLabelN:5:true']]
    }

    @spock.lang.Unroll
    def 'a line Rule Machine gives no text for (#drawn) returns no text, never the stored one'() {
        given:
        staleRule()
        ['conditionLabelN:4:false', 'conditionLabelN:5:true', 'thisActionLabel:3', 'thisActionLabel:1'].each {
            lineTexts[it] = drawn == 'a failure' ? { -> throw new IllegalStateException('disabled') } : null
        }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions', 'conditions', 'triggers']])
        then:
        document.success == null
        document.conditions == ['4': null]
        document.triggers == ['5': null]
        document.actions == [[id: '3', value: [method: 'getLogMsg', indent: 0]], [id: '1', value: [method: 'getLogMsg', indent: 1]]]
        !JsonOutput.toJson(document).contains('Old name')
        where:
        drawn << ['null', 'a failure']
    }

    @spock.lang.Unroll
    def 'a paged revision of #section survives a device event or rename, and changes when the stored rows do'() {
        given:
        staleRule()
        Map read = [ruleId: 42, sections: [section], cursor: '', limit: 1]
        when:
        String first = script.toolGetRuleDocument(read).page.revision
        lineTexts.keySet().toList().each { lineTexts[it] = 'IF (Newer name(on) is on(T) [TRUE]) THEN' }
        String afterEvent = script.toolGetRuleDocument(read).page.revision
        edit.call(nativeState)
        String afterEdit = script.toolGetRuleDocument(read).page.revision
        then:
        first ==~ /[0-9a-f]{64}/
        afterEvent == first
        afterEdit != first
        where:
        section      | edit
        'actions'    | { state -> state.actionList = state.actionList.reverse() }
        'conditions' | { state -> state.capabsfalse = ['4': 'Old name is off'] }
        'triggers'   | { state -> state.capabstrue = ['5': 'Old name turns on', '6': 'Other turns on'] }
    }

    def 'a settings-only read draws each line once, for its health'() {
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['settings']])
        then:
        document.settings*.name as Set == ['count', 'flag'] as Set
        labelCalls.size() == 4 && labelCalls.unique(false).size() == 4
    }

    def 'a Button Rule read takes its trigger text from Rule Machine, where the saved text is blank'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], installed: true] }
        nativeState = [buttonRule: true, isButtonRule: true, trigDevs: ['7'], capabstrue: ['1': ' '], actionList: [], actions: [:]]
        def spec = this
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentButtonChild(events, lifecycle, nativeState, typedSettings)
            child.lineText = { String method, List args -> spec.labelCalls << ([method] + args); method == 'conditionLabelN' && args == ['1', true] ? 'Btn button 1 pushed' : null }
            child
        }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['triggers']])
        then:
        document.triggers == ['1': 'Btn button 1 pushed']
        nativeState.capabstrue == ['1': ' ']
    }

    def 'a write returns its document with Rule Machine line text'() {
        given:
        staleRule()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.document.conditions == ['4': 'New name is on']
        result.document.triggers == ['5': 'New name turns on']
        result.document.actions*.label == ['On: New name', "\tLog: 'New name'"]
        !result.document.actions[1].value.containsKey('label')
    }

    def 'a broken health result does not fail the document read'() {
        given:
        broken = true
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.broken == true
        document.actions*.id == ['3', '1']
        !document.containsKey('success')
    }

    def 'Stop Repeating in an IF / Repeat / END-REP / ELSE / END-IF sequence reads with no structural issue'() {
        given:
        nativeState.actionList = ['1', '2', '3', '4', '5', '6', '7']
        nativeState.actions = ['1': [method: 'getIfThen', rule: '1'], '2': [method: 'getRepeat'], '3': [method: 'getLogMsg'],
                               '4': [method: 'getEndRepeat'], '5': [method: 'getElse'], '6': [method: 'getStopRepeat'], '7': [method: 'getEndIf']]
        nativeState.eval = ['1': ['4']]
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.structuralIssues == []
        document.health.ok == true
    }

    def 'a runtime failure in the document read returns success false with a recovery note instead of throwing'() {
        given:
        script.metaClass._nrState = { Long id -> throw new IllegalStateException('Native state is unavailable') }
        when:
        def result = script.executeTool('hub_set_rule', [operation: 'read', ruleId: 42, args: [:]])
        then:
        result.success == false
        result.ruleId == 42L
        result.error.contains('Native state is unavailable')
        result.note.contains("hub_get_tool_guide(section='builtin_app_tools_rules')")
    }

    def 'native time triggers return their scheduled jobs'() {
        given:
        nativeState.capabstrue = ['5': 'When time is 11:59 PM']
        List jobs = scheduled ? [[handler: 'allHandlerT', status: 'PENDING',
                                 nextRunTime: '2026-10-21T03:59:00+0000']] : []
        hubGet.register('/installedapp/statusJson/42') { q ->
            JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [],
                              eventSubscriptions: null, scheduledJobs: jobs])
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true,
            changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]]])
        then:
        result.success == true
        result.eventSubscriptions == []
        result.scheduledJobs == jobs
        where:
        scheduled << [true, false]
    }

    // The Switch row is deliberate: a device trigger with no subscription is left to Rule Machine's broken() verdict.
    def "a rule whose triggers register no subscription or job still writes: Rule Machine's own verdict decides (#capabilities)"() {
        given:
        nativeState.capabstrue = [:]
        capabilities.eachWithIndex { capability, i ->
            nativeState.capabstrue[(i + 1).toString()] = capability.toLowerCase()
            typedSettings['tCapab' + (i + 1)] = capability
        }
        hubGet.register('/installedapp/statusJson/42') { q ->
            JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [], eventSubscriptions: [], scheduledJobs: []])
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.eventSubscriptions == []
        result.scheduledJobs == []
        !result.containsKey('subscriptionSettle')
        where:
        capabilities << [['Private Boolean'], ['Rule paused'], ['Local End Point', 'Cloud End Point'], ['Switch']]
    }

    def 'false required expression reports native suppression with or without tracking subscriptions'() {
        given:
        typedSettings.useST = true
        nativeState.hasPredicate = true
        nativeState.stPrimed = false
        hubGet.register('/installedapp/statusJson/42') { q ->
            JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [],
                              eventSubscriptions: subscriptions, scheduledJobs: []])
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true,
            changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]]])
        then:
        result.success
        result.subscriptionSettle == 'SUPPRESSED: Required Expression is false'
        result.eventSubscriptions == subscriptions
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
        where:
        subscriptions << [[], [[name: 'required-expression-tracking']]]
    }

    def 'no suppression is reported unless the Required Expression is enabled, primed false and predicate-backed'() {
        given:
        typedSettings.useST = enabled
        nativeState.hasPredicate = predicate
        nativeState.stPrimed = primed
        hubGet.register('/installedapp/statusJson/42') { q ->
            JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [],
                              eventSubscriptions: [], scheduledJobs: []])
        }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true,
            changes: [[part: 'variable', value: [operation: 'set', name: 'counter', value: 0]]]])
        then:
        result.success == true
        !result.containsKey('subscriptionSettle')
        where:
        enabled | predicate | primed
        false   | true      | false
        true    | false     | false
        true    | true      | true
        true    | true      | null
        true    | true      | 'false'
    }

    def 'delete and order parts dispatch only fixed model operations'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'delete', value: [part: 'action', id: '1']], [part: 'order', value: [ids: ['3']]]], confirm: true])
        then:
        result.success
        events[0..1] == ['delete:action:1', 'order']
    }

    def 'invalid action order is refused before any change or render'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'order', value: [ids: ['3']]]], confirm: true])
        then:
        !result.success
        !result.partial
        events.empty
        nativeState.actionList == ['3', '1']
    }

    def 'invalid typed scalar later in a batch cannot delete earlier actions'() {
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg',
                fields: [[name: 'flag.#', type: type, value: value]]]]
        ]])
        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains('flag.#')
        events.empty
        nativeState.actionList == ['3', '1']
        where:
        type      | value
        'bool'    | 'blink'
        'number'  | 'many'
        'decimal' | true
        'time'    | 12345
    }

    def 'an IF and its END-IF are deleted in one batch'() {
        given:
        nativeState.actionList = ['1', '2', '3']
        nativeState.actions = ['1': [method: 'getIfThen'], '2': [method: 'getLogMsg'], '3': [method: 'getEndIf']]
        when:
        def accepted = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'delete', value: [part: 'action', id: '3']]
        ]])
        then:
        accepted.success
        events[0..1] == ['delete:action:1', 'delete:action:3']
    }

    def 'unknown expression operands are refused before any change or render'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'required', value: [tokens: ['999999']]]], confirm: true])
        then:
        !result.success
        !result.partial
        result.error.contains('unknown condition')
        events.empty
    }

    def 'unknown simple action condition refuses the complete batch before rendering'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [
            [part: 'variable', value: [operation: 'set', name: 'counter', value: 7]],
            [part: 'action', value: [type: 'switchActs', subtype: 'getOnOffSwitch', condition: '999999', fields: []]]
        ], confirm: true])
        then:
        !result.success
        !result.partial
        result.error.contains('unknown condition')
        events.empty
    }

    def 'new simple conditional action prevents deleting its condition later in the same batch'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [
            [part: 'action', value: [type: 'switchActs', subtype: 'getOnOffSwitch', condition: '4', fields: []]],
            [part: 'delete', value: [part: 'condition', id: '4']]
        ], confirm: true])
        then:
        !result.success
        !result.partial
        result.error.contains('Referenced')
        events.empty
    }

    def 'a required expression moved off a condition lets a later change in the batch delete it'() {
        given:
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.predCapabs = ['4']
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'required', value: [tokens: ['8']]],
            [part: 'delete', value: [part: 'condition', id: '4']]
        ]))
        then:
        noExceptionThrown()
    }

    def 'a conditional action deleted earlier in the batch no longer holds its condition'() {
        given:
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.actionList = ['3', '1']
        nativeState.actions = ['3': [method: 'getLogMsg'], '1': [method: 'getOnOffSwitch', cond: '8']]
        typedSettings.put('actType.1', 'switchActs')
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'delete', value: [part: 'condition', id: '8']]
        ]))
        then:
        noExceptionThrown()
    }

    def 'an action deleted earlier in the batch cannot be edited later in it'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'action', value: logChange().value + [id: '1']]
        ]])
        then:
        !result.success
        !result.partial
        result.error.contains('Native action does not exist')
        events.empty
    }

    def 'an action deleted earlier in the batch stays refused for edits after an append'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            logChange(),
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'action', value: logChange().value + [id: '1']]
        ]])
        then:
        !result.success
        !result.partial
        result.error.contains('changes[2]: Native action does not exist')
        events.empty
    }

    def 'rows deleted after an append stay gone: a second delete of the same action or condition is refused before any write'() {
        given:
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        def actions = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            logChange(),
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'delete', value: [part: 'action', id: '1']]
        ]])
        then:
        !actions.success
        !actions.partial
        actions.error == 'changes[2]: Native action does not exist'
        events.empty
        when:
        script._ndPreflight(42L, script._ndChanges([
            condition,
            [part: 'delete', value: [part: 'condition', id: '8']],
            [part: 'condition', value: condition.value + [id: '8']]
        ]))
        then:
        def conditions = thrown(IllegalArgumentException)
        conditions.message == 'changes[2]: Native row does not exist'
    }

    def 'one appended action leaves room for one unknown action id: a second unknown delete is refused before any write'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            logChange(),
            [part: 'delete', value: [part: 'action', id: '4']],
            [part: 'delete', value: [part: 'action', id: '5']]
        ]])
        then:
        !result.success
        !result.partial
        result.error == 'changes[2]: Native action does not exist'
        events.empty
    }

    def 'an appended trigger lets a later change name one unknown trigger id as its placeholder, never two'() {
        given:
        def trigger = [part: 'trigger', value: [capability: 'Switch', fields: [
            [name: 'tDev#', type: 'capability.switch', value: ['789']], [name: 'tstate#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([trigger, [part: 'trigger', value: trigger.value + [id: '6']]]))
        then:
        noExceptionThrown()
        when:
        script._ndPreflight(42L, script._ndChanges([
            trigger,
            [part: 'delete', value: [part: 'trigger', id: '6']],
            [part: 'delete', value: [part: 'trigger', id: '7']]
        ]))
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'changes[2]: Native row does not exist'
    }

    def 'an action expression sent as a map is refused with the shape it takes'() {
        when:
        script._ndChanges([[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: [tokens: ['1']]]]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('Invalid action expression: send the token list itself, such as expression:["2","AND","3"]')
    }

    def 'an unknown id outside the ids the appends will take is refused before any write, even after an append'() {
        given:
        def condition = [part: 'condition', value: [capability: 'Switch',
            fields: [[name: 'rDev_#', type: 'capability.switch', value: ['7']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([condition, [part: 'required', value: [tokens: ['999999']]]]))
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.startsWith('changes[1]: Expression references an unknown condition: ')
        when: 'the id the append will take is accepted'
        script._ndPreflight(42L, script._ndChanges([condition, [part: 'required', value: [tokens: ['6']]]]))
        then:
        noExceptionThrown()
        when: 'the id an appended trigger will take is not a condition'
        def trigger = [part: 'trigger', value: [capability: 'Switch', fields: [
            [name: 'tDev#', type: 'capability.switch', value: ['789']], [name: 'tstate#', type: 'enum', value: 'on']]]]
        script._ndPreflight(42L, script._ndChanges([trigger, [part: 'required', value: [tokens: ['6']]]]))
        then:
        def wrongKind = thrown(IllegalArgumentException)
        wrongKind.message.startsWith('changes[1]: Expression references an unknown condition: ')
    }

    def 'appended rows take the ids Rule Machine counters give them: ndx for triggers and conditions, actNdx for actions'() {
        given: 'the condition counter is ahead of the highest condition, as after its highest row was deleted'
        nativeState.ndx = 9
        nativeState.actNdx = 7
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([condition, [part: 'required', value: [tokens: ['9']]]]))
        then:
        noExceptionThrown()
        when: 'the next id above the highest row is not the one Rule Machine gives'
        script._ndPreflight(42L, script._ndChanges([condition, [part: 'required', value: [tokens: ['6']]]]))
        then:
        def stale = thrown(IllegalArgumentException)
        stale.message.startsWith('changes[1]: Expression references an unknown condition: ')
        when: 'an appended action takes actNdx, which is not a condition'
        script._ndPreflight(42L, script._ndChanges([logChange(), [part: 'required', value: [tokens: ['7']]]]))
        then:
        def wrongKind = thrown(IllegalArgumentException)
        wrongKind.message.startsWith('changes[1]: Expression references an unknown condition: ')
        when: 'a later change names the appended action by the actNdx id'
        script._ndPreflight(42L, script._ndChanges([logChange(), [part: 'delete', value: [part: 'action', id: '7']]]))
        then:
        noExceptionThrown()
        when: 'the next id above the highest action is not the one Rule Machine gives'
        script._ndPreflight(42L, script._ndChanges([logChange(), [part: 'delete', value: [part: 'action', id: '4']]]))
        then:
        def staleAction = thrown(IllegalArgumentException)
        staleAction.message.contains('Native action does not exist')
    }

    def 'an append refuses an unreadable counter on a rule with rows and a predicted id already in use'() {
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when: 'the condition counter is missing on a rule that has conditions'
        nativeState.remove('ndx')
        script._ndPreflight(42L, script._ndChanges([condition]))
        then:
        def missing = thrown(IllegalArgumentException)
        missing.message.contains('row counter is unreadable')
        when: 'the action counter names an action the rule already has'
        nativeState.ndx = 6
        nativeState.actNdx = 3
        script._ndPreflight(42L, script._ndChanges([logChange()]))
        then:
        def taken = thrown(IllegalArgumentException)
        taken.message.contains('next action id 3 is already in use')
    }

    def "a Button Rule's own trigger does not hold the first condition's id: #state"() {
        given: 'the button is trigger 1 with a blank label, and its counter has not moved past it'
        script.metaClass.getAppByAppId = { Long id -> [id: 42L, parentAppId: 28L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], installed: true] }
        nativeState = [capabstrue: ['1': ' '], eval: [:]] + counters
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        def ifAction = { String id -> [part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: [id]]] }
        def endIf = [part: 'terminator', value: [subtype: 'endIf']]
        def trigger = [part: 'trigger', value: [capability: 'Switch', fields: [
            [name: 'tDev#', type: 'capability.switch', value: ['789']], [name: 'tstate#', type: 'enum', value: 'on']]]]
        def refusal = { List changes ->
            try { script._ndPreflight(42L, script._ndChanges(changes)); null }
            catch (IllegalArgumentException refused) { refused.message }
        }

        expect: 'the first condition is 1, and a trigger after it takes the next id'
        refusal([condition, ifAction('1'), endIf, trigger]) == null
        refusal([condition, [part: 'delete', value: [part: 'condition', id: '1']]]) == null

        and: "what would unbind the button or store an expression no page of the rule shows is refused"
        refusal([[part: 'delete', value: [part: 'trigger', id: '1']]]).startsWith("changes[0]: Trigger 1 is this Button Rule's own button")
        refusal([[part: 'trigger', value: trigger.value + [id: '1']]]).startsWith("changes[0]: Trigger 1 is this Button Rule's own button")
        refusal([condition, [part: 'required', value: [tokens: ['1']]]]).startsWith('changes[1]: A Button Rule has no Required Expression')
        refusal([trigger]).contains('add a condition first')

        and: 'a trigger added to the rule is edited and deleted like any other'
        [[part: 'trigger', value: trigger.value + [id: '2']], [part: 'delete', value: [part: 'trigger', id: '2']]].every { change ->
            nativeState.putAll([ndx: 3, capabstrue: ['1': ' ', '2': 'Switch A turns on'], capabsfalse: ['1': 'Switch A is on']])
            refusal([change]) == null
        }

        where:
        state             | counters
        'just created'    | [:]
        'with an action'  | [ndx: 1, actNdx: 2, capabsfalse: [:], actions: ['1': [method: 'getLogMsg']], actionList: ['1']]
    }

    def "a rule's first Required Expression advances the condition counter, so a later append takes the next id"() {
        given:
        nativeState.eval = [:]
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([[part: 'required', value: [tokens: ['4']]], condition, [part: 'required', value: [tokens: ['7']]]]))
        then:
        noExceptionThrown()
        when:
        script._ndPreflight(42L, script._ndChanges([[part: 'required', value: [tokens: ['4']]], condition, [part: 'required', value: [tokens: ['6']]]]))
        then:
        def stale = thrown(IllegalArgumentException)
        stale.message.startsWith('changes[2]: Expression references an unknown condition: ')
        stale.message.endsWith('the conditions here are 4, 7')
        when: 'a rule that already has one keeps its counter'
        nativeState.eval = ['0': ['4']]
        script._ndPreflight(42L, script._ndChanges([[part: 'required', value: [tokens: ['4']]], condition, [part: 'required', value: [tokens: ['6']]]]))
        then:
        noExceptionThrown()
    }

    def 'a condition deleted after an append cannot be named by a later Required Expression'() {
        given:
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        def condition = [part: 'condition', value: [capability: 'Switch', fields: [
            [name: 'rDev_#', type: 'capability.switch', value: ['789']], [name: 'state_#', type: 'enum', value: 'on']]]]
        when:
        script._ndPreflight(42L, script._ndChanges([
            condition,
            [part: 'delete', value: [part: 'condition', id: '8']],
            [part: 'required', value: [tokens: ['8']]]
        ]))
        then:
        def error = thrown(IllegalArgumentException)
        error.message.startsWith('changes[2]: Expression references an unknown condition: ')
    }

    def 'an IF retargeted to another condition frees the old condition for deletion in the same batch'() {
        given: 'the health check lists condition 1 in use before the batch; the delete itself checks the list as it stands then'
        Map marked = [inUse: ['1']]
        nativeState.capabsfalse = ['1': 'Switch 789 on', '2': 'Switch 746 on']
        nativeState.actionList = ['1', '2', '3']
        nativeState.actions = ['1': [method: 'getIfThen', rule: 1], '2': [method: 'getLogMsg'], '3': [method: 'getEndIf']]
        nativeState.eval = ['1': ['1']]
        typedSettings.putAll(['actType.1': 'condActs', 'actType.2': 'messageActs'])
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'action', value: [id: '1', type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['2']]],
            [part: 'delete', value: [part: 'condition', id: '1']]
        ]), marked)
        then:
        noExceptionThrown()
        when: 'the same delete without the retarget'
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'condition', id: '1']]]), marked)
        then:
        def held = thrown(IllegalArgumentException)
        held.message == 'changes[0]: Referenced native conditions must be detached before deletion'
        when: 'a conditional action moved off a condition and then deleted no longer holds either condition'
        nativeState.actions['2'] = [method: 'getLogMsg', cond: '2']
        script._ndPreflight(42L, script._ndChanges([
            [part: 'action', value: [id: '2', type: 'messageActs', subtype: 'getLogMsg', condition: '1', fields: []]],
            [part: 'delete', value: [part: 'action', id: '2']],
            [part: 'delete', value: [part: 'condition', id: '2']]
        ]), marked)
        then:
        noExceptionThrown()
    }

    def 'an existing conditional action moved to another condition lets the batch delete the old one'() {
        given: 'the health check lists condition 8 in use'
        Map marked = [inUse: ['8']]
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.actions = ['3': [method: 'getLogMsg'], '1': [method: 'getOnOffSwitch', cond: '8']]
        typedSettings.put('actType.1', 'switchActs')
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'action', value: [id: '1', type: 'switchActs', subtype: 'getOnOffSwitch', condition: '4', fields: []]],
            [part: 'delete', value: [part: 'condition', id: '8']]
        ]), marked)
        then:
        noExceptionThrown()
        when: 'the same delete with the action still on it'
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'condition', id: '8']]]), marked)
        then:
        def held = thrown(IllegalArgumentException)
        held.message == 'changes[0]: Referenced native conditions must be detached before deletion'
    }

    def 'an expression written after an action edit in the same batch is the one a condition delete is checked against'() {
        given:
        nativeState.capabsfalse = ['1': 'Switch is on', '5': 'Switch is off']
        nativeState.actionList = ['1', '2']
        nativeState.actions = ['1': [method: 'getIfThen', rule: 1], '2': [method: 'getEndIf']]
        nativeState.eval = ['0': [], '1': ['1']]
        typedSettings.put('actType.1', 'condActs')
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'action', value: [id: '1', type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['1']]],
            [part: 'expression', value: [id: '1', tokens: ['5']]],
            [part: 'delete', value: [part: 'condition', id: '5']]
        ]))
        then:
        def error = thrown(IllegalArgumentException)
        error.message == 'changes[2]: Referenced native conditions must be detached before deletion'
    }

    def 'a condition freed by deleting its IF earlier in the batch deletes; alone, while Rule Machine lists it in use, it is refused'() {
        given:
        nativeState.inUseConds = ['4', '8']
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.actionList = ['1', '2', '3']
        nativeState.actions = ['1': [method: 'getIfThen', rule: 1], '2': [method: 'getLogMsg'], '3': [method: 'getEndIf']]
        // Rule Machine keeps the eval entry of a deleted IF.
        nativeState.eval = ['0': ['4'], '1': ['8']]
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'delete', value: [part: 'action', id: '1']],
            [part: 'delete', value: [part: 'action', id: '3']],
            [part: 'delete', value: [part: 'condition', id: '8']]
        ]))
        then:
        noExceptionThrown()
        when:
        script._ndPreflight(42L, script._ndChanges([
            [part: 'delete', value: [part: 'condition', id: '8']]
        ]))
        then:
        def error = thrown(IllegalArgumentException)
        error.message == 'changes[0]: Referenced native conditions must be detached before deletion'
    }

    def 'an order after a new action in the same batch is refused before any write'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            logChange(),
            [part: 'order', value: [ids: ['1', '3']]]
        ]])
        then:
        !result.success
        !result.partial
        result.error.contains('cannot follow new actions')
        events.empty
    }

    def 'an update that leaves a block open is saved and carries what Rule Machine shows'() {
        given:
        nativeState.inIf = true
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        result.success
        result.structuralIssues.size() == 1 && result.structuralIssues[0].contains('needs END-IF')
        result.note.contains('terminator')
    }

    def "a leftover ELSE is saved with this server's hint beside Rule Machine's own word"() {
        given:
        nativeState.actionList = ['1', '3']
        nativeState.actions = ['1': [method: 'getLogMsg'], '3': [method: 'getElse']]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange()]])
        then:
        result.success
        result.note.contains('action 3 (ELSE) has no open IF')
        !result.containsKey('structuralIssues')
    }

    def 'a closer with no block of its kind open is refused before the change ahead of it is written: #label'() {
        given:
        nativeState.actionList = ['1', '3']
        nativeState.actions = ['1': [method: 'getLogMsg'], '3': [method: 'getLogMsg']]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [ahead, [part: 'terminator', value: [subtype: closer]]]])
        then:
        !result.success && !result.partial
        result.error.startsWith('changes[1]') && result.error.contains("${closer} does not fit here")
        events.empty
        where:
        label                       | closer   | ahead
        'a log action added'        | 'endIf'  | logChange()
        'a log action deleted'      | 'endIf'  | [part: 'delete', value: [part: 'action', id: '1']]
        'an IF does not open a repeat' | 'endRep' | [part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]]
        'a repeat does not open an IF' | 'endIf'  | [part: 'action', value: [type: 'repeatActs', subtype: 'getWhile', fields: [], expression: ['4']]]
    }

    def 'an Until with no repeat open is refused before the change ahead of it is written'() {
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [logChange(),
            [part: 'action', value: [type: 'repeatActs', subtype: 'getUntil', fields: [], expression: ['4']]]]])
        then:
        !result.success && !result.partial
        result.error.startsWith('changes[1]') && result.error.contains('getUntil does not fit here: Rule Machine has no IF or repeat open')
        events.empty
    }

    def 'Rule Machine judges a closer by the rows the batch will have by then: #stored, then #batch'() {
        given:
        nativeState.actions = stored.withIndex().collectEntries { method, index -> [((index + 1).toString()): [method: method]] }
        nativeState.actionList = nativeState.actions.keySet() as List
        nativeState.actNdx = stored.size() + 1
        Map before = [:] + nativeState
        Map openers = [IF: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']], Repeat: [type: 'repeatActs', subtype: 'getRepeat', fields: []],
                       getUntil: [type: 'repeatActs', subtype: 'getUntil', fields: [], expression: ['4']]]
        List changes = batch.collect { openers.containsKey(it) ? [part: 'action', value: openers.get(it)] : (it == 'log' ? logChange() : [part: 'terminator', value: [subtype: it]]) }
        when:
        String refused = null
        try { script._ndPreflight(42L, script._ndChanges(changes)) } catch (IllegalArgumentException failure) { refused = failure.message }
        then: 'and the rule is left exactly as it was'
        refused == error
        nativeState == before
        where:
        stored                                  | batch                                            | error
        ['getIfThen', 'getRepeat', 'getLogMsg'] | ['log', 'endRep', 'endIf']                       | null
        ['getIfThen', 'getRepeat', 'getLogMsg'] | ['log', 'endIf']                                 | 'changes[1]: endIf does not fit here: the innermost block Rule Machine has open is a repeat, which takes endRep or getUntil'
        ['getIfThen', 'getLogMsg']              | ['Repeat', 'endIf']                              | 'changes[1]: endIf does not fit here: the innermost block Rule Machine has open is a repeat, which takes endRep or getUntil'
        ['getRepeat', 'getLogMsg']              | ['IF', 'getUntil']                               | 'changes[1]: getUntil does not fit here: the innermost block Rule Machine has open is an IF, which takes else or endIf'
        ['getLogMsg']                           | ['Repeat', 'IF', 'IF', 'endIf', 'else', 'endIf', 'getUntil'] | null
        ['getRepeat', 'getIfThen', 'getIfThen', 'getEndIf'] | ['endIf', 'endRep']                  | null
        ['getIfThen']                           | ['endIf', 'endIf']                               | 'changes[1]: endIf does not fit here: Rule Machine has no IF or repeat open at the end of the actions'
    }

    def 'a new rule whose closer does not fit is removed again'() {
        given:
        nativeState.clear()
        List asked = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean retry = false -> asked << path; [status: 302, location: '/installedapp/configure/42'] }
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Crossed', confirm: true, changes: [[part: 'action', value: [type: 'repeatActs', subtype: 'getRepeat', fields: []]],
            [part: 'terminator', value: [subtype: 'endIf']]]])
        then:
        !result.success && !result.partial && !result.ruleId
        result.error == 'changes[1]: endIf does not fit here: the innermost block Rule Machine has open is a repeat, which takes endRep or getUntil'
        asked == ['/installedapp/createchild/hubitat/Rule-5.1/parent/28', '/installedapp/forcedelete/42/quiet']
        !('action' in events)
    }

    def 'an END-IF Rule Machine fails to add stops the batch there: #label'() {
        given:
        nativeState.actionList = ['3', '1']
        nativeState.actions = ['3': [method: 'getIfThen'], '1': [method: 'getEndIf']]
        script.metaClass._nmAddTerminator = { Long id, String subtype -> throw new IllegalStateException('Rule Machine did not add endIf') }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: ahead + [[part: 'terminator', value: [subtype: 'endIf']]]])
        then:
        !result.success
        result.partial == partial
        result.remaining == [[part: 'terminator', value: [subtype: 'endIf']]]
        where:
        label                 | partial | ahead
        'after another IF'    | true    | [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4']]]]
        'after a delete'      | true    | [[part: 'delete', value: [part: 'action', id: '1']]]
    }

    def 'an action takes a simple condition or an expression, not both'() {
        when:
        script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'action', value: [type: 'condActs', subtype: 'getIfThen', fields: [], expression: ['4'], condition: '4']]]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('a simple condition or an expression, not both')
        events.empty
    }

    def "an Exit Rule takes a simple condition, and a reply without the hub's page rules says so"() {
        given:
        List received = []
        script.metaClass._nmUpsertAction = { Long id, Map value -> received << value; [success: true] }
        script.metaClass._uiPageRules = { -> [:] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'action', value: [type: 'delayActs', subtype: 'getExitRule', fields: [], condition: '4']]]])
        then:
        result.success
        received*.condition == ['4']
        result.pageChecksNote.contains('could not be read')
    }

    def 'only the last delete of a batch speaks for its blocks: #label'() {
        given:
        List answers = warnings.collect()
        script.metaClass._nmDeleteRow = { Long id, String part, Object row ->
            boolean warned = answers.remove(0)
            nativeState.actionList = left
            nativeState.actions = left.collectEntries { [(it): [method: it == '7' ? 'getEndRepeat' : 'getEndIf']] }
            [success: true, part: part, id: row.toString()] + (warned ? [warnings: ['*** malformed IF-THEN-ENDIF ***']] : [:])
        }
        nativeState.actionList = ['1', '3', '5']
        nativeState.actions = ['1': [method: 'getIfThen'], '3': [method: 'getEndIf'], '5': [method: 'getEndIf']]
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [
            [part: 'delete', value: [part: 'action', id: '1']], [part: 'delete', value: [part: 'action', id: '3']]]])
        then:
        result.success
        result.structuralIssues == expected
        where:
        label                        | warnings       | left  | expected
        'IF first, then its END-IF'  | [true, false]  | []    | null
        'a row is still left over'   | [false, true]  | ['5'] | ['*** malformed IF-THEN-ENDIF ***']
        'no row is left over at the end' | [false, true] | [] | null
        'only an END-REP is left over' | [false, true] | ['7'] | null
    }

    def 'two edits of the same wait in one batch keep its event count'() {
        given:
        nativeState.actionList = ['3', '1']
        nativeState.actions = ['3': [method: 'getLogMsg'], '1': [method: 'getWaitEvents', wait: [7]]]
        typedSettings.put('actType.1', 'delayActs')
        Map edit = [part: 'action', value: [id: '1', type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [[capability: 'Switch', fields: []]]]]
        when:
        script._ndPreflight(42L, script._ndChanges([edit, edit]))
        then:
        noExceptionThrown()
    }

    def 'wait expression and simple condition changes retain their native semantic fields'() {
        given:
        List received = []
        script.metaClass._nmUpsertAction = { Long id, Map value -> received << value; [success: true] }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [
            [part: 'action', value: [type: 'delayActs', subtype: 'getWaitRule', expression: ['4'], fields: []]],
            [part: 'action', value: [type: 'switchActs', subtype: 'getOnOffSwitch', condition: '4', fields: []]],
            [part: 'action', value: [type: 'repeatActs', subtype: 'getWhile', expression: ['4'], fields: []]],
            [part: 'terminator', value: [subtype: 'endRep']]
        ], confirm: true])
        then:
        result.success
        received*.subtype == ['getWaitRule', 'getOnOffSwitch', 'getWhile']
        received[0].expression == ['4']
        received[1].condition == '4'
        received[2].expression == ['4']
    }

    def 'new #subtype without expression tokens refuses before any mutation'() {
        when:
        script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'action', value: [type: type, subtype: subtype, fields: []]]], confirm: true])
        then:
        thrown(IllegalArgumentException)
        events.empty
        where:
        type         | subtype
        'delayActs'  | 'getWaitRule'
        'repeatActs' | 'getWhile'
        'repeatActs' | 'getUntil'
    }

    def 'a condition Rule Machine does not list as in use passes the batch check, whatever an unticked Conditional Trigger still names'() {
        given: "trigger 5's unticked box keeps condTrig.5 = 8; Rule Machine lists only condition 4"
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.inUseConds = ['4']
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'isCondTrig.5', type: 'bool', value: false], [name: 'condTrig.5', type: 'enum', value: '8']]]) }
        when:
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'condition', id: '8']]]))
        then:
        noExceptionThrown()
    }

    def 'a condition only a ticked Conditional Trigger uses is refused by the batch check, though inUseConds leaves it out'() {
        given: "trigger 5 is held and its box is ticked with condTrig.5 = 8; Rule Machine lists only condition 4"
        nativeState.capabsfalse = ['4': 'Switch is on', '8': 'Switch is off']
        nativeState.capabstrue = ['5': 'Switch B on']
        nativeState.inUseConds = ['4']
        hubGet.register('/installedapp/settings/42') { q -> JsonOutput.toJson([settings: [[name: 'isCondTrig.5', type: 'bool', value: true], [name: 'condTrig.5', type: 'enum', value: '8']]]) }
        when:
        script._ndPreflight(42L, script._ndChanges([[part: 'delete', value: [part: 'condition', id: '8']]]))
        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'changes[0]: Referenced trigger conditions must be detached before deletion'
    }

    def 'a condition Rule Machine lists as in use is refused for deletion before any change or render'() {
        given:
        nativeState.inUseConds = ['4']
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [[part: 'delete', value: [part: 'condition', id: '4']]], confirm: true])
        then:
        !result.success
        !result.partial
        result.error == 'changes[0]: Referenced native conditions must be detached before deletion'
        events.empty
        nativeState.capabsfalse.'4' == 'Switch is on'
    }

    def 'native expression with missing condition cannot pass a false broken flag'() {
        given:
        nativeState.actions.'3' = [method: 'getIfThen', rule: '1']
        nativeState.eval.'1' = ['999999']
        nativeState.actions.'6' = [method: 'getEndIf']
        nativeState.actionList = ['3', '1', '6']
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.error.contains('unknown condition')
        !events.any { it instanceof Map }
    }


    def "Rule Machine's own broken() blocks Done once the write breaks the rule, and a user's text that reads like its marker does not"() {
        given: 'the render breaks the rule, and broken() says so'
        script.metaClass._nrHandle = { Long id ->
            def child = new NativeDocumentDiagnosticChild(events, lifecycle, true)
            child.brokenCheck = { -> lifecycle.broken == true }
            child
        }
        when:
        def failed = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !failed.success
        failed.partial
        failed.broken == true
        failed.error == "The change was written, but Rule Machine's own broken() check now calls rule 42 broken, so Done was not pressed"
        !events.any { it instanceof Map }
        when:
        events.clear()
        lifecycle.broken = false
        script.metaClass._nrHandle = { Long id -> new NativeDocumentDiagnosticChild(events, lifecycle, false) }
        def passed = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        passed.success
    }

    def 'a stored broken flag the render leaves true does not fail the write while the rule\'s own broken() says false'() {
        given: 'the render raises the stored flag, but the rule\'s own broken() says false, and broken() decides'
        script.metaClass._nrHandle = { Long id -> new NativeDocumentDiagnosticChild(events, lifecycle, true) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        lifecycle.broken == true
        result.success == true
        result.broken == false
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
    }

    def 'an unrelated edit succeeds while an action Rule Machine marked before the write stays marked, and typed text is no marker (#markup)'() {
        given: 'action 1, gated by condition 4, carries the marker'
        nativeState.actions['1'] = [method: 'getLogMsg', cond: 4]
        nativeState.inUseConds = ['4']
        lineTexts['thisActionLabel:1'] = "IF (${markup}) Log: 'gated'".toString()
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success == true
        result.brokenRowsBefore == (marked ? [[kind: 'action', id: '1', text: lineTexts['thisActionLabel:1']]] : null)
        where:
        markup                                                        | marked
        "<span class='text-hubitat-danger'>**Broken Condition**</span>" | true
        "<span style='color:red'>**Broken Condition**</span>"           | true
        "Switch is on) Log: '**Broken Condition** typed by the user'"   | false
    }

    def 'a broken marker on the rendered page does not block Done while the rule state reports healthy'() {
        given:
        def child = new NativeDocumentDiagnosticChild(events, lifecycle, true)
        child.raisesFlag = false
        script.metaClass._nrHandle = { Long id -> child }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
    }

    def 'Done preserves an existing stopped and paused native rule using verified toggles'() {
        given:
        lifecycle.stopped = true
        lifecycle.paused = true
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success
        result.stopped
        result.paused
        result.eventSubscriptions == []
        events.count { it == 'stopRule' } == 1
        events.count { it == 'pausRule' } == 1
    }

    def 'malformed native lifecycle flags remain unknown on reads and refuse writes before mutation'() {
        given:
        Map health = [broken: false, stopped: false, paused: false]
        health.put(flag, malformed)
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + health) }
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([eventSubscriptions: [], scheduledJobs: [], appSettings: [],
            appState: health.collect { k, v -> [name: k, value: v] }]) }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.get(flag) == null
        document.health.get(flag == 'stopped' ? 'paused' : 'stopped') == false
        events.empty
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.error.contains('lifecycle state is malformed')
        events.empty
        nativeState.actionList == ['3', '1']
        where:
        flag      | malformed
        'stopped' | 'no'
        'stopped' | null
        'stopped' | 0
        'paused'  | 'yes'
        'paused'  | [:]
        'paused'  | []
    }

    def 'lifecycle flags stored as true or false text read as flags, as hub_list_rules reads them'() {
        given:
        lifecycle.stopped = 'true'
        lifecycle.paused = 'false'
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.stopped == true
        document.health.paused == false
        script._ndNativeFlag([stopped: 'true'], 'stopped') == true
        script._ndNativeFlag([paused: 'false'], 'paused') == false
    }

    def 'absent native lifecycle flags retain the platform false default'() {
        given:
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson([broken: false]) }
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([eventSubscriptions: [[name: 'switch']], scheduledJobs: [], appSettings: [], appState: []]) }
        when:
        def document = script.toolGetRuleDocument([ruleId: 42, sections: ['actions']])
        then:
        document.health.stopped == false
        document.health.paused == false
        events.empty
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success
        !result.stopped
        !result.paused
        events.any { it instanceof Map && it.body.contains('_action_update=Done') }
    }

    def 'missing native health refuses the update before anything is written'() {
        given:
        def backups = backupsOn()
        hubGet.register('/app/ruleBuilderJson/42') { q -> '{}' }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        !result.partial
        result.error.contains('compiled state could not be read')
        result.checkErrors.any { it.contains('compiled-state read failed') }
        backups.isEmpty()
        !events.any { it instanceof Map }
    }

    def 'a rule whose stored broken flag is missing and whose broken check fails reads not ok, and the update refuses it the same way'() {
        given: "Rule Machine state without its broken key, and no answer from the rule's own check"
        def backups = backupsOn()
        broken = null
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + lifecycle) }
        when:
        def health = script.toolGetRuleDocument([ruleId: 42, sections: []]).health
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        health.broken == null
        health.ok == false
        health.checkErrors == result.checkErrors
        !result.success
        result.error.contains('broken flag could not be read')
        backups.isEmpty()
        events.empty
    }

    def 'explicit null activation collections are empty only for the verified installed rule'() {
        given:
        nativeState.capabstrue = [:]
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [], eventSubscriptions: null, scheduledJobs: null]) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        result.success
        result.eventSubscriptions == []
    }

    def 'null activation collections cannot stand in for missing or mismatched rule identity'() {
        given:
        hubGet.register('/installedapp/statusJson/42') { q -> JsonOutput.toJson([installedApp: [id: 99, installed: true], appSettings: [], eventSubscriptions: null, scheduledJobs: null]) }
        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        result.error.contains('cannot verify')
    }

    def 'create rejects deterministic changes before allocating a child'() {
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Rejected create', changes: changes, confirm: true])

        then:
        !result.success && !result.partial
        !result.ruleId
        result.error.contains(message)
        events.empty

        where:
        changes | message
        [[part: 'variable', value: [operation: 'set', name: 'missing', value: 1]]] | 'Local variable does not exist'
        [[part: 'variable', value: [operation: 'delete', name: 'missing']]] | 'Local variable does not exist'
        [[part: 'delete', value: [part: 'action', id: '3']]] | 'Native action does not exist'
        [[part: 'order', value: [ids: ['3']]]] | 'exact permutation'
        [logChange(), [part: 'action', value: [id: '1', type: 'messageActs', subtype: 'getNotifyMsg', fields: []]]] | 'Action 1 is getLogMsg, not getNotifyMsg'
    }

    def 'create uses native child identity label and actual Done installation'() {
        when:
        def result = script.executeTool('hub_set_rule', [operation: 'create', confirm: true, args: [parentId: 28, name: 'New document', changes: [logChange()]]])
        then:
        result.success
        result.created
        result.ruleId == 42L
        events[0..3] == ['create', 'initState', 'origLabel:New document', 'label:New document']
        events.find { it instanceof Map }.body.contains('_action_update=Done')
    }

    def 'a new rule with no stored broken flag gets it from its own check before the first change'() {
        given: "the flag is stored only once the rule's own check has run, as when the rule's install stopped early"
        int checks = 0
        NativeDocumentChild.metaClass.broken = { -> checks++; false }
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + (checks ? [broken: false] : [:]) + lifecycle) }
        when:
        def result = script.executeTool('hub_set_rule', [operation: 'create', confirm: true, args: [parentId: 28, name: 'New document', changes: [logChange()]]])
        then:
        result.success
        result.created
        checks > 0
        cleanup:
        GroovySystem.metaClassRegistry.removeMetaClass(NativeDocumentChild)
    }

    def 'a new rule whose own check stores no broken flag is refused before any change'() {
        given:
        int checks = 0
        NativeDocumentChild.metaClass.broken = { -> checks++; false }
        hubGet.register('/app/ruleBuilderJson/42') { q -> JsonOutput.toJson(nativeState + lifecycle) }
        when:
        def result = script.executeTool('hub_set_rule', [operation: 'create', confirm: true, args: [parentId: 28, name: 'New document', changes: [logChange()]]])
        then:
        checks == 1
        result.success == false
        JsonOutput.toJson(result).contains('Native rule health is unavailable before changes')
        !events.contains('action')
        cleanup:
        GroovySystem.metaClassRegistry.removeMetaClass(NativeDocumentChild)
    }

    def 'empty create installs a native rule while empty update remains a prewrite refusal'() {
        given:
        nativeState = [actionList: [], actions: [:], capabsfalse: [:], capabstrue: [:],
                       eval: [:], allLocalVars: [:]]
        hubGet.register('/installedapp/statusJson/42') { q ->
            JsonOutput.toJson([installedApp: [id: 42, installed: true], appSettings: [],
                              eventSubscriptions: [], scheduledJobs: []])
        }
        when:
        def result = script.executeTool('hub_set_rule',
            [operation: 'create', confirm: true, args: [parentId: 28, name: 'Empty document', changes: []]])
        then:
        result.success
        result.created
        result.ruleId == 42L
        result.results == []
        result.document.actions == []
        result.document.conditions == [:]
        result.document.triggers == [:]
        events[0..3] == ['create', 'initState', 'origLabel:Empty document', 'label:Empty document']
        events.any { it instanceof Map && it.path == '/installedapp/update/json' }
        when:
        events.clear()
        script.toolUpdateRuleDocument([ruleId: 42, changes: [], confirm: true])
        then:
        thrown(IllegalArgumentException)
        events.empty
        when:
        def definitions = script._getAllToolDefinitions_partNativeDocuments()
        then:
        script._ndOperationSchema('create').properties.changes.minItems == 0
        script._ndOperationSchema('update').properties.changes.minItems == 1
    }

    def 'create accepts the native Location header prefix and absolute loopback origin'() {
        given:
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean retry = false ->
            events << 'create'
            [status: 302, location: 'Location: http://127.0.0.1:8080/installedapp/configure/42']
        }
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Header child', changes: [logChange()], confirm: true])
        then:
        result.success
        result.ruleId == 42L
    }

    def 'create refuses an unexpected child parent before changing its state or label'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> id == 28L ? [id: 28L, appType: [namespace: 'hubitat', name: 'Rule Machine']] : [id: 42L, parentAppId: 99L, appType: [namespace: 'hubitat', name: 'Rule-5.1']] }
        when:
        def result = script.toolCreateRuleDocument([parentId: 28, name: 'Wrong child', changes: [logChange()], confirm: true])
        then:
        !result.success
        result.partial
        !result.created
        result.ruleId == null
        events == ['create']
    }

    def 'invalid parent prevents native child creation'() {
        when:
        script.toolCreateRuleDocument([parentId: 42, name: 'Bad parent', changes: [logChange()], confirm: true])
        then:
        thrown(IllegalArgumentException)
        events.empty
    }

    def 'read and write masters and confirmation apply through real dispatcher'() {
        when:
        settingsMap.enableRead = false
        script.executeTool('hub_set_rule', [operation: 'read', ruleId: 42, args: [:]])
        then:
        def readOff = thrown(IllegalArgumentException)
        readOff.message.contains('Read tools are disabled')
        when: 'a valid batch, so only the Write master can refuse it'
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        script.executeTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [logChange()]]])
        then:
        def writeOff = thrown(IllegalArgumentException)
        writeOff.message.contains('Write tools are disabled')
        events.empty
        when:
        settingsMap.enableWrite = true
        def probe = script.executeTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: false, args: [changes: [logChange()]]])
        then:
        probe.confirmRequired
        probe.operation == 'update'
        events.empty
    }
}

class NativeDocumentChild {
    List events
    Map lifecycle
    Map locals
    Map typedSettings
    NativeDocumentChild(List events, Map lifecycle, Map locals = [:], Map typedSettings = [:]) { this.events = events; this.lifecycle = lifecycle; this.locals = locals; this.typedSettings = typedSettings }
    Closure brokenCheck = { -> false }
    // Rule Machine's own state, where its label code keeps inUseConds.
    Closure stateOf = { -> [:] }
    Object actionLabel() { null }
    // The per-line label methods the rule's editor calls: conditionLabelN(id, true) draws a trigger, (id, false) a condition.
    Closure lineText = { String method, List args -> "${method} ${args[0]}".toString() }
    Object conditionLabelN(Object id, Object trigger) { lineText('conditionLabelN', [id, trigger]) }
    Object thisActionLabel(Object id) { lineText('thisActionLabel', [id]) }
    Object getState() { stateOf() }
    void setState(Map next) { Map kept = stateOf(); kept.clear(); kept.putAll(next) }
    Object saveState() { null }
    // The nesting fields a live hub's rule keeps for its saved rows: the IFs open outside the open repeat and inside it,
    // and an inIf that an END-IF inside a repeat clears.
    void getInsertContext(Object at) {
        Map state = stateOf()
        List outside = [], inside = []
        ['inIf', 'inRepeat'].each { state.remove(it) }
        state.actionList.each { id ->
            String method = state.actions.get(id.toString())?.method
            if (method == 'getIfThen') { (state.inRepeat ? inside : outside).add(null); state.inIf = true }
            else if (method in ['getRepeat', 'getWhile']) { state.inRepeat = true; state.remove('inIf') }
            else if (method in ['getEndRepeat', 'getUntil']) { state.remove('inRepeat'); if (outside) state.inIf = true }
            else if (method == 'getEndIf') {
                List open = state.inRepeat ? inside : outside
                if (open) open.remove(open.size() - 1)
                if (state.inRepeat || !open) state.remove('inIf')
            }
        }
        state.putAll([nestedInIf: outside, nestedRepIf: inside])
    }
    Object getSetting(String name) { typedSettings.get(name) }
    String getSettingType(String name) { typedSettings.containsKey(name) ? 'enum' : null }
    Map getAllLocalVars() { locals }
    Object broken() { brokenCheck() }
    // Runs after a press is recorded: a hub that times out on the press.
    Closure pressFailure = null
    void appButtonHandler(String name) {
        events << name
        if (pressFailure != null) pressFailure(name)
        if (name == 'stopRule') lifecycle.stopped = !lifecycle.stopped
        if (name == 'pausRule') lifecycle.paused = !lifecycle.paused
    }
    void initState() { events << 'initState' }
    void updateSetting(String name, Map value) { events << (name + ':' + value.value) }
    void updateLabel(String name) { events << ('label:' + name) }
    Object selectTriggers() { events << 'selectTriggers'; [name: 'selectTriggers', sections: [[body: []]]] }
    Object selectActions(Map params) { events << 'selectActions'; [name: 'selectActions', sections: [[body: []]]] }
    List mainSections = [[body: []]]
    Object mainPage() { events << 'mainPage'; [name: 'mainPage', sections: mainSections] }
}

class NativeDocumentDiagnosticChild extends NativeDocumentChild {
    boolean diagnostic
    boolean raisesFlag = true
    NativeDocumentDiagnosticChild(List events, Map lifecycle, boolean diagnostic) { super(events, lifecycle); this.diagnostic = diagnostic }
    // Rendering a broken rule sets Rule Machine's broken flag; the page marker's markup varies by firmware.
    Object selectActions(Map params) {
        events << 'selectActions'
        if (diagnostic && raisesFlag) lifecycle.broken = true
        [name: 'selectActions', sections: [[input: [[name: 'logmsg.1', value: '**Broken Condition**']], body: [[type: 'paragraph', description: diagnostic ? "<span class='text-hubitat-danger'>**Broken Condition**</span>" : 'Log: **Broken Condition**']]]]]
    }
}

class NativeDocumentButtonChild extends NativeDocumentChild {
    Map nativeState
    boolean brokenEditor
    NativeDocumentButtonChild(List events, Map lifecycle, Map nativeState, Map typedSettings, boolean brokenEditor = false) {
        super(events, lifecycle, nativeState.allLocalVars ?: [:], typedSettings)
        this.nativeState = nativeState
        this.brokenEditor = brokenEditor
    }
    Object mainPage() { events << 'mainPage'; null }
    Object selectActions(Map params) { events << 'selectActionsWithParams'; null }
    Object selectActions() { events << 'selectActions'; [name: 'selectActions', sections: [[body: []]]] }
    Object getState() { nativeState }
    Object selectActionsX() {
        events << 'selectActionsX'
        if (nativeState.actNdx == null && !nativeState.actions && !nativeState.actionList) nativeState.actNdx = 1
        if (brokenEditor) lifecycle.broken = true
        [name: 'selectActionsX', sections: [[body: brokenEditor ? [[type: 'paragraph', description: '<span style="color:red">**Broken Action**</span>']] : []]]]
    }
}

class NativeDocumentBackupButtonChild extends NativeDocumentButtonChild {
    NativeDocumentBackupButtonChild(List events, Map lifecycle, Map nativeState, Map typedSettings) {
        super(events, lifecycle, nativeState, typedSettings)
    }
    String exportAppData(List ids) {
        assert ids == [42L]
        events << 'export'
        JsonOutput.toJson([appReplacements: ['42': [appTypeNamespace: 'hubitat', appTypeName: 'Button Rule-5.1',
            parentAppInstalledAppId: '28', appLabel: 'Button fixture']], deviceReplacements: [:],
            appData: ['42': [state: nativeState, appSettings: [], subscriptions: []]]])
    }
}
