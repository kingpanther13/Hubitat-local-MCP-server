package server

import support.ToolSpecBase
import support.TestLocation
import spock.lang.Shared

class NativeModelSpec extends ToolSpecBase {
    @Shared TestLocation sharedLocation = new TestLocation()
    Map nativeState
    Map locals
    Map settings
    List writes
    Expando nativeRule
    String nativeType
    boolean rowComplete

    void setupSpec() {
        appExecutor.getLocation() >> sharedLocation
        appExecutor.toDateTime(_ as String) >> { String value -> hubToDateTime(value) }
        appExecutor.timeToday(_ as String, _ as TimeZone) >> { String value, TimeZone zone -> hubTimeToday(value, zone) }
    }

    void setup() {
        sharedLocation.timeZone = TimeZone.getTimeZone('UTC')
        nativeType = 'Rule-5.1'
        rowComplete = true
        nativeState = [keep: [unknown: true], ndx: 4, actNdx: 1,
                       capabsfalse: ['1': 'Switch A on', '2': 'Switch B off'], eval: ['0': ['1']]]
        locals = [:]
        settings = [:]
        writes = []
        nativeRule = new Expando()
        nativeRule.checkTokens = { Object id -> '' }
        nativeRule.thisActionLabel = { Object actionId -> 'Native action ' + actionId }
        nativeRule.actionLabelText = { -> '' }
        // Rule Machine's own line methods, which draw each row ('' for a gone device), and actionLabel(), which builds
        // state.inUseConds, as the hub reads them.
        nativeRule.conditionLabelN = { Object rowId, Object trigger -> (trigger ? 'Native trigger ' : 'Native condition ') + rowId }
        nativeRule.actionLabel = { -> '' }
        nativeRule.getState = { -> nativeState }
        nativeRule.getInsertContext = { Object at -> }
        nativeRule.broken = { -> nativeState.broken = false; false }
        nativeRule.selectActions = { Map params -> nativeState.broken = false; nativeForm([]) }
        nativeRule.getLocalVar = { String name -> locals.get(name) }
        nativeRule.getAllLocalVars = { -> locals.collectEntries { localName, variable -> [(localName): [type: variable.type, value: variable.value]] } }
        nativeRule.createLocalVar = { String name, Object value, String type -> locals.put(name, [name: name, value: value, type: type]) }
        nativeRule.setLocalVar = { String name, Object value -> locals.get(name).value = value }
        nativeRule.deleteLocalVar = { String name -> locals.remove(name) }
        nativeRule.selectConditions = { Map params ->
            assert params == [pred: false]
            if (nativeState.hasAll == true) nativeState.capabsfalse.put('4', 'Switch A on')
            authorForm([[name: 'state_4', type: 'enum', multiple: false, options: ['on', 'off']], [name: 'rCapab_5', type: 'enum', options: ['Switch']]])
        }
        nativeRule.selectTriggers = { ->
            if (nativeState.hasAll == true) nativeState.capabstrue = ['4': 'Switch A on']
            authorForm([[name: 'tstate4', type: 'enum', multiple: false, options: ['on', 'off']]])
        }
        script.metaClass._nrHandle = { Long id -> nativeRule }
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: nativeType]] }
        script.metaClass._nrState = { Long id -> [:] + nativeState }
        script.metaClass._nrStatePatch = { Long id, Map values, List remove = [] -> remove.each { nativeState.remove(it) }; nativeState.putAll(values); writes << values; [:] }
        script.metaClass._nrWriteSettings = { Long id, List rows ->
            rows.each { settings.put(it.name, [type: it.type, value: it.value]) }
            writes << rows
            [success: true]
        }
        script.metaClass._nrSettings = { Long id, List names -> settings.subMap(names) }
        script.metaClass.hubInternalGet = { String path, Map query = null ->
            if (path == '/device/listJson') return query?.capability == 'capability.temperatureMeasurement' ? [[id: 9]] : (query?.capability == 'capability.switch' ? [[id: 7], [id: 8]] : [])
            if (path.startsWith('/app/ruleBuilderJson/')) return [broken: nativeState.broken == true]
            [settings: settings.collect { name, row ->
                [name: name, type: row.type, value: row.value, multiple: row.multiple, deviceList: row.deviceList]
            }]
        }
    }

    private Map nativeForm(List descriptors) {
        List inputs = descriptors.collect { [element: 'input'] + it }
        [sections: [[input: inputs]], body: [[element: 'section', children: inputs]]]
    }

    private Map authorForm(List descriptors) {
        List selectors = [
            [name: 'rCapab_4', type: 'enum', multiple: false, options: ['Switch', 'Variable'], submitOnChange: true],
            [name: 'tCapab4', type: 'enum', multiple: false, options: ['Switch', 'Variable'], submitOnChange: true],
            [name: 'actType.1', type: 'enum', multiple: false, options: ['messageActs', 'delayActs', 'modeActs'], submitOnChange: true],
            [name: 'actSubType.1', type: 'enum', multiple: false, options: ['getLogMsg', 'getWaitEvents', 'getSetVariable'], submitOnChange: true]
        ]
        if (nativeState.waitNdx instanceof Map) nativeState.waitNdx.values().flatten().unique().each { eventId ->
            selectors << [name: "tCapab-${eventId}".toString(), type: 'enum', multiple: false, options: ['Switch'], submitOnChange: true]
        }
        // Rule Machine draws a row's Done (hasAll) once the row is complete.
        nativeForm(selectors + descriptors + (rowComplete ? [[name: 'hasAll', type: 'button']] : []))
    }

    def 'a dated Certain Time trigger writes atDate as the date type the page declares'() {
        given:
        List rows = script._nmFields([
            [name: 'time#', type: 'enum', value: 'A specific time'],
            [name: 'atTime#', type: 'time', value: '2026-11-10T15:35:00.000+0000'],
            [name: 'date#', type: 'bool', value: true],
            [name: 'atDate#', type: 'date', value: '2026-11-10']], '1')
        Map page = nativeForm([
            [name: 'time1', type: 'enum', multiple: false, options: ['A specific time']],
            [name: 'atTime1', type: 'time', multiple: false],
            [name: 'date1', type: 'bool', multiple: false],
            [name: 'atDate1', type: 'date', multiple: false]])
        expect:
        rows.find { it.name == 'atDate1' } == [name: 'atDate1', type: 'date', value: '2026-11-10']
        script._nmValidateInputs(page, rows).success

        when:
        def mismatched = script._nmValidateInputs(page, [[name: 'atDate1', type: 'text', value: '2026-11-10']])
        def invalid = script._nmValidateInputs(page, [[name: 'atDate1', type: 'date', value: '2026-11-31']])
        def numeric = script._nmValidateInputs(page, [[name: 'atDate1', type: 'date', value: 20261110]])
        then:
        mismatched.error.contains("expected native type 'date', received 'text'")
        invalid.error.contains('takes only a calendar date')
        numeric.error.contains('takes only a calendar date')
    }

    def 'malformed expressions refuse before state write even when native validation would accept'() {
        when:
        script._nmSetExpression(42L, '0', tokens)
        then:
        thrown(IllegalArgumentException)
        writes.empty
        nativeState.eval['0'] == ['1']
        where:
        tokens << [[], ['1', 'AND'], ['(', '1'], ['1', ')'], ['1', '2'], ['999'], ['AND', '1']]
    }

    def 'full expression replaces tokens at the same identity preserving unknown state'() {
        when:
        def result = script._nmSetExpression(42L, '0', ['(', '1', 'OR', 'NOT', '2', ')', 'AND', '1'])
        then:
        result.success
        nativeState.eval.keySet() == ['0'] as Set
        nativeState.eval['0'] == ['(', '1', 'OR', 'NOT', '2', ')', 'AND', '1']
        nativeState.keep == [unknown: true]
    }

    def 'native token rejection restores original while preserving concurrent unrelated expressions'() {
        given:
        nativeRule.checkTokens = { Object id -> nativeState.eval['9'] = ['2']; 'native rejection' }
        when:
        def result = script._nmSetExpression(42L, '0', ['2'])
        then:
        !result.success
        result.originalPreserved
        !result.partial
        nativeState.eval == ['0': ['1'], '9': ['2']]
    }

    def 'empty native error does not hide swallowed expression persistence'() {
        given:
        nativeRule.checkTokens = { Object id -> nativeState.eval['0'] = ['1']; '' }
        when:
        def result = script._nmSetExpression(42L, '0', ['2'])
        then:
        !result.success
        result.originalPreserved
        nativeState.eval['0'] == ['1']
    }

    def 'null native token validation is failure even if tokens were persisted'() {
        given:
        nativeRule.checkTokens = { Object id -> null }
        when:
        def result = script._nmSetExpression(42L, '0', ['2'])
        then:
        !result.success
        result.originalPreserved
        nativeState.eval['0'] == ['1']
    }

    def 'required expression binds reused condition IDs and finalizes before returning to actions'() {
        given:
        List pages = []
        nativeRule.STPage = { Map params ->
            pages << 'STPage'
            if (nativeState.doneST == true) nativeState.hasPredicate = true
        }
        nativeRule.mainPage = { -> pages << 'mainPage' }
        nativeRule.selectActions = { Map params -> pages << 'selectActions' }
        when:
        def result = script._nmSetRequired(42L, ['1', 'AND', '2', 'OR', '1'])
        then:
        result.success
        result.predicateVerified
        nativeState.predCapabs == [1, 2]
        nativeState.firstR == ['0': false]
        nativeState.eval['0'] == ['1', 'AND', '2', 'OR', '1']
        pages == ['STPage', 'STPage', 'STPage', 'mainPage', 'selectActions']
        nativeState.keep == [unknown: true]
    }

    def 'required expression does not call a swallowed native finalize success'() {
        given:
        nativeRule.STPage = { Map params -> }
        nativeRule.mainPage = { -> }
        nativeRule.selectActions = { Map params -> }
        when:
        def result = script._nmSetRequired(42L, ['1'])
        then:
        !result.success
        result.partial
        !result.predicateVerified
    }

    def 'Button Rule required expression returns through its primary and action editor pages'() {
        given:
        nativeType = 'Button Rule-5.1'
        List pages = []
        nativeRule.STPage = { Map params -> if (nativeState.doneST == true) nativeState.hasPredicate = true }
        nativeRule.mainPage = { -> throw new AssertionError('Button Rule has no mainPage') }
        nativeRule.selectActions = { -> pages << 'selectActions' }
        nativeRule.selectActionsX = { -> pages << 'selectActionsX' }
        when:
        def result = script._nmSetRequired(42L, ['1'])
        then:
        result.success
        pages == ['selectActions', 'selectActionsX']
        nativeState.keep == [unknown: true]
    }

    def 'invalid required expression refuses before enabling predicate settings'() {
        when:
        script._nmSetRequired(42L, ['1', 'AND'])
        then:
        thrown(IllegalArgumentException)
        settings.isEmpty()
        writes.empty
    }

    def 'invalid native local types values and names refuse without creating locals'() {
        when:
        script._nmLocal(42L, 'create', name, value, type)
        then:
        thrown(IllegalArgumentException)
        locals.isEmpty()
        where:
        name    | value | type
        'value' | null  | 'string'
        'value' | '1'   | 'integer'
        'value' | 1.5G  | 'integer'
        'value' | 1     | 'boolean'
        'value' | true  | 'Boolean'
        ' bad'  | ''    | 'string'
        ''      | ''    | 'string'
        null    | ''    | 'string'
        'value' | -1L   | 'datetime'
        'value' | '2026-02-30T12:30:00.000-0500' | 'datetime'
    }

    def 'incomplete typed field rows and zero collection identities refuse before writes'() {
        when:
        script._nmUpsertCondition(42L, false, row)
        then:
        thrown(IllegalArgumentException)
        writes.empty
        settings.isEmpty()
        where:
        row << [[capability: 'Switch', fields: [[name: 'state_#', type: 'enum']]],
                [capability: 'Switch', fields: [[name: 'state_#', value: 'on']]],
                [id: '0', capability: 'Switch', fields: []]]
    }

    def 'local CRUD preserves correctly typed false zero empty decimal and datetime values'() {
        when:
        def created = script._nmLocal(42L, 'create', 'value', value, type)
        def read = script._nmLocal(42L, 'get', 'value')
        def listed = script._nmLocal(42L, 'list')
        def removed = script._nmLocal(42L, 'delete', 'value')
        then:
        created.success && read.success && listed.success && removed.success
        !created.partial && !removed.partial
        read.variable.value == value
        listed.localVariables.value.type == type
        removed.deleted
        locals.isEmpty()
        where:
        value | type
        false | 'boolean'
        0     | 'integer'
        ''    | 'string'
        1.25G | 'bigdecimal'
        '2026-01-01T12:30:00.000-0500' | 'datetime'
        '2026-01-01T99:99:99.999-9999' | 'datetime'
        '9999-99-99T12:30:00.000-0500' | 'datetime'
    }

    // Live: Rule Machine creates, sets and deletes locals with these names; the name check refused them.
    @spock.lang.Unroll
    def 'a local named #name is created, set and deleted'() {
        when:
        def created = script._nmLocal(42L, 'create', name, 1, 'integer')
        def changed = script._nmLocal(42L, 'set', name, 2)
        def removed = script._nmLocal(42L, 'delete', name)
        then:
        created.success && changed.success && changed.variable.value == 2 && removed.deleted
        locals.isEmpty()
        where:
        name << ['1', '100', '7up', 'my-var', 'my.var']
    }

    def 'set and delete take any name the rule lists, and refuse one it does not'() {
        given:
        locals.put('odd-name', [name: 'odd-name', type: 'integer', value: 7])
        when:
        def changed = script._nmLocal(42L, 'set', 'odd-name', 8)
        def removed = script._nmLocal(42L, 'delete', 'odd-name')
        then:
        changed.success && removed.deleted && locals.isEmpty()
        when:
        script._nmLocal(42L, 'set', 'odd-name', 9)
        then:
        def failure = thrown(IllegalArgumentException)
        failure.message == 'Local variable does not exist'
    }

    def 'swallowed local write cannot report success and duplicate create cannot overwrite'() {
        given:
        locals.value = [name: 'value', type: 'integer', value: 7]
        nativeRule.setLocalVar = { String name, Object value -> }
        when:
        def result = script._nmLocal(42L, 'set', 'value', 9)
        then:
        !result.success
        locals.value.value == 7
        when:
        script._nmLocal(42L, 'create', 'value', 9, 'integer')
        then:
        thrown(IllegalArgumentException)
        locals.value.value == 7
    }

    def 'unavailable local inventory cannot report success or permit mutation'() {
        given:
        nativeRule.getAllLocalVars = { -> null }
        when:
        def listed = script._nmLocal(42L, 'list')
        then:
        !listed.success
        when:
        script._nmLocal(42L, 'create', 'value', 1, 'integer')
        then:
        thrown(IllegalStateException)
        locals.isEmpty()
    }

    def 'local verification compares projected inventory fields and rejects a conflicting value'() {
        given:
        nativeRule.getAllLocalVars = { -> locals.collectEntries { localName, variable -> [(localName): [type: variable.type, value: variable.value + 1]] } }
        when:
        def result = script._nmLocal(42L, 'create', 'Counter', 1, 'integer')
        then:
        !result.success
        result.variable == [name: 'Counter', type: 'integer', value: 1]
        locals.Counter.value == 1
    }

    def 'failed local write readback reports partial after create set or delete mutates native storage'() {
        given:
        if (operation != 'create') locals.Counter = [name: 'Counter', type: 'integer', value: 7]
        boolean mutated = false
        nativeRule.createLocalVar = { String name, Object value, String type ->
            locals[name] = [name: name, type: type, value: value]; mutated = true
        }
        nativeRule.setLocalVar = { String name, Object value -> locals[name].value = value; mutated = true }
        nativeRule.deleteLocalVar = { String name -> locals.remove(name); mutated = true }
        nativeRule.getAllLocalVars = { ->
            if (mutated) return operation == 'delete' ? [Counter: [type: 'integer', value: 7]] : [Counter: [type: 'integer', value: 99]]
            locals.collectEntries { localName, variable -> [(localName): [type: variable.type, value: variable.value]] }
        }
        when:
        def result = script._nmLocal(42L, operation, 'Counter', 9, 'integer')
        then:
        mutated
        !result.success && result.partial && result.verificationNeeded
        !result.deleted
        if (operation == 'delete') assert !locals.containsKey('Counter')
        else assert locals.Counter.value == 9
        where:
        operation << ['create', 'set', 'delete']
    }

    def 'condition compile uses native selector and placeholder fields preserves unrelated state'() {
        when:
        def result = script._nmUpsertCondition(42L, false, [capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: 'on']]])
        then:
        result.success
        result.id == '4'
        settings.rCapab_4.value == 'Switch'
        settings.state_4.value == 'on'
        nativeState.keep == [unknown: true]
        nativeState.ndx == 4
    }

    def 'blank native compiled label is failure despite persisted settings'() {
        given:
        nativeRule.selectTriggers = { -> nativeState.capabstrue = ['4': '']; authorForm([[name: 'tstate4', type: 'enum', multiple: false, options: ['on', 'off']]]) }
        when:
        def result = script._nmUpsertCondition(42L, true, [capability: 'Switch', fields: [[name: 'tstate#', type: 'enum', value: 'on']]])
        then:
        !result.success
        result.partial
        !result.rolledBack
        result.cleanupError
        settings.tCapab4.value == 'Switch'
        !settings.containsKey('tCapab_4')
    }

    // Rule Machine's own exceptions can quote what it stores or was sent.
    @spock.lang.Unroll
    def 'a #kind change whose native failure quotes a stored secret or a URL password is masked in the result and the log'() {
        given:
        settings.put('httpPw', [type: 'password', value: 'R18SECRETPW'])
        String text = 'For input string: "R18SECRETPW" at http://u:PW77@h.example/'
        nativeRule.selectConditions = { Map params -> throw new NumberFormatException(text) }
        nativeRule.selectTriggers = { -> throw new NumberFormatException(text) }
        nativeRule.doActPage = { -> throw new NumberFormatException(text) }
        nativeRule.appButtonHandler = { String name -> }
        script.metaClass.hubInternalGet = { String path, Map query = null ->
            List rows = settings.collect { name, row -> [name: name, type: row.type, value: row.value, multiple: row.multiple, deviceList: row.deviceList] }
            if (path.startsWith('/installedapp/statusJson/')) return groovy.json.JsonOutput.toJson([appSettings: rows, appState: []])
            path.startsWith('/app/ruleBuilderJson/') ? [broken: false] : [settings: rows]
        }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def result = kind == 'action' ?
            script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'hello']]]) :
            script._nmUpsertCondition(42L, kind == 'trigger', [capability: 'Switch', fields: [[name: kind == 'trigger' ? 'tstate#' : 'state_#', type: 'enum', value: 'on']]])
        then:
        !result.success
        result.error.contains('***redacted (password)***')
        result.cleanupError.contains('***redacted (password)***')
        !(result.toString() + records).contains('R18SECRETPW')
        !(result.toString() + records).contains('PW77')
        records.any { it.level == 'error' && it.message.startsWith("Native ${kind} change failed for rule 42: ") && it.extra?.stackTrace }
        where:
        kind << ['condition', 'trigger', 'action']
    }

    def 'an expression whose native check quotes a stored secret is masked, and one App Status could not check says so'() {
        given:
        settings.put('httpPw', [type: 'password', value: 'R18SECRETPW'])
        nativeRule.checkTokens = { Object id -> throw new NumberFormatException('For input string: "R18SECRETPW" at http://u:PW77@h.example/') }
        boolean readable = true
        script.metaClass.hubInternalGet = { String path, Map query = null ->
            List rows = settings.collect { name, row -> [name: name, type: row.type, value: row.value, multiple: row.multiple, deviceList: row.deviceList] }
            if (!path.startsWith('/installedapp/statusJson/')) return [settings: rows]
            if (!readable) throw new IllegalStateException('status down')
            groovy.json.JsonOutput.toJson([appSettings: rows, appState: []])
        }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def result = script._nmSetExpression(42L, '0', ['1'])
        then:
        !result.success
        result.error == 'For input string: "***redacted (password)***" at http://u:***redacted (password)***@h.example/'
        !records.toString().contains('R18SECRETPW') && !records.toString().contains('PW77')
        records.any { it.level == 'error' && it.message.startsWith('Native expression 0 change failed for rule 42: ') && it.extra?.stackTrace }
        when:
        readable = false
        result = script._nmSetExpression(42L, '0', ['1'])
        then:
        result.error.contains('http://u:***redacted (password)***@h.example/')
        result.error.contains('Stored secrets could not be checked against this error text')
    }

    def 'a failed change of a lock code masks the code it replaces as well as the one sent'() {
        given:
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> }
        Map saved = ['cCmd.1': [type: 'enum', value: 'setCode'], 'cpVal2.1': [type: 'text', value: '482100']]
        when:
        String error = script._nmFailureLogged(42L, 'Native action change failed for rule 42', new IllegalStateException('was 482100, sent 999111'), saved, [[name: 'cpVal2.1', type: 'text', value: '999111']])
        then:
        error.startsWith('was ') && !error.contains('482100') && !error.contains('999111')
    }

    // Live: a condition on a device labelled "**Broken Pipe**" was refused; only Rule Machine's status span marks a row.
    @spock.lang.Unroll
    def 'a #kind label is refused only for Rule Machine status span, not for a device label with asterisks (#label)'() {
        given:
        nativeRule.selectConditions = { Map params ->
            if (nativeState.hasAll == true) nativeState.capabsfalse.put('4', label)
            authorForm([[name: 'state_4', type: 'enum', multiple: false, options: ['on', 'off']]])
        }
        nativeRule.selectTriggers = { ->
            if (nativeState.hasAll == true) nativeState.capabstrue = ['4': label]
            authorForm([[name: 'tstate4', type: 'enum', multiple: false, options: ['on', 'off']]])
        }
        when:
        def result = script._nmUpsertCondition(42L, kind == 'trigger', [capability: 'Switch', fields: [[name: kind == 'trigger' ? 'tstate#' : 'state_#', type: 'enum', value: 'on']]])
        then:
        result.success == compiles
        compiles || result.error == 'Native row did not compile a valid label'
        where:
        kind        | label                                                                  | compiles
        'condition' | '**Broken Pipe** sensor is on'                                         | true
        'trigger'   | '**Broken Pipe** sensor turns on'                                      | true
        'condition' | "<span class='text-hubitat-danger'>**Broken Condition**</span> is on"  | false
        'trigger'   | "<span style='color:red'>**Broken Trigger**</span>"                    | false
    }

    // Live: a name or compared text with null or BROKEN in it is a complete row, which Rule Machine offers its Done for.
    @spock.lang.Unroll
    def 'a #kind Rule Machine offers its Done for is written whatever its label reads (#label)'() {
        given:
        nativeRule.selectConditions = { Map params ->
            if (nativeState.hasAll == true) nativeState.capabsfalse.put('4', label)
            authorForm([[name: 'state_4', type: 'text', multiple: false]])
        }
        nativeRule.selectTriggers = { ->
            if (nativeState.hasAll == true) nativeState.capabstrue = ['4': label]
            authorForm([[name: 'tstate4', type: 'text', multiple: false]])
        }
        when:
        def result = script._nmUpsertCondition(42L, kind == 'trigger', [capability: 'Variable', fields: [[name: kind == 'trigger' ? 'tstate#' : 'state_#', type: 'text', value: 'null BROKEN']]])
        then:
        result.success
        result.label == label
        where:
        kind        | label
        'condition' | "Variable nullCount is = 'null BROKEN'"
        'trigger'   | "Variable nullCount becomes = 'null BROKEN'"
        'condition' | 'BROKEN window sensor is on'
        'trigger'   | 'Annulled null zone turns on'
    }

    // Live: Rule paused with a rule and no state, and Between two times with no end, were saved as finished rows, and an
    // IF on them then went the wrong way. Rule Machine offers no Done for either.
    @spock.lang.Unroll
    def 'a #kind Rule Machine offers no Done for is refused, names what has no value and leaves the rule as it was'() {
        given:
        rowComplete = false
        script.metaClass.hubInternalGet = { String path, Map query = null ->
            // The hub returns a device picker's choice as deviceList, with no value.
            path.startsWith('/app/ruleBuilderJson/') ? [broken: false] : [settings: settings.collect { name, row ->
                boolean picker = name in ['rDev_4', 'tDev4']
                [name: name, type: row.type, value: picker ? null : row.value, multiple: picker, deviceList: picker ? ['7': 'Switch A'] : null] }]
        }
        Map before = [:] + nativeState
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.appButtonHandler = { String name -> nativeState.cancelCapab = true }
        Closure page = { String device, String state ->
            nativeState.remove('cancelCapab')
            nativeForm([[name: kind == 'trigger' ? 'tCapab4' : 'rCapab_4', type: 'enum', multiple: false, options: ['Switch'], submitOnChange: true], [name: device, type: 'enum', multiple: true, options: ['7': 'Rule 7']], [name: state, type: 'enum', multiple: false, options: ['true', 'false']],
                        [name: 'not4', type: 'bool', multiple: false], [name: 'cancelCapab', type: 'button'], [name: 'state_9', type: 'enum', options: ['on']]])
        }
        nativeRule.selectConditions = { Map params -> page('rDev_4', 'state_4') }
        nativeRule.selectTriggers = { -> page('tDev4', 'tstate4') }
        when:
        def result = script._nmUpsertCondition(42L, kind == 'trigger', [capability: 'Switch', fields: [[name: kind == 'trigger' ? 'tDev#' : 'rDev_#', type: 'enum', value: ['7']]]])
        then:
        !result.success && result.rolledBack
        result.error == "Rule Machine does not offer Done for this row, so it is incomplete; without a value: ${empty} (enum)"
        !writes.any { it instanceof Map && it.hasAll == true }
        settings.isEmpty()
        nativeState.capabsfalse == before.capabsfalse && nativeState.capabstrue == before.capabstrue
        where:
        kind        | empty
        'condition' | 'state_4'
        'trigger'   | 'tstate4'
    }

    @spock.lang.Unroll
    def 'a refused row id names the range it takes (allowZero=#allowZero)'() {
        when:
        script._nmId('-3', allowZero)
        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith(expected)
        where:
        allowZero | expected
        true      | 'A native row ID of 0 or more is required'
        false     | 'A positive native row ID is required'
    }

    // Ten digits pass the spelling check, so the int range must refuse what Rule Machine could never key a row by.
    @spock.lang.Unroll
    def 'a row id is canonical only in the plain spelling within int range (#id -> #ok)'() {
        expect:
        script._nmCanonicalId(id) == ok
        where:
        id           | ok
        '0'          | true
        '7'          | true
        7            | true
        '2147483647' | true
        '9999999999' | false
        '2147483648' | false
        '07'         | false
        '-0'         | false
        '+7'         | false
        null         | false
    }

    def 'terminator must actually enter native action list with correct method'() {
        given:
        nativeState.inIf = true
        nativeRule.addAction = { String subtype -> nativeState.actions = ['1': [method: 'getEndIf', label: 'END-IF']]; nativeState.actionList = ['1'] }
        when:
        def result = script._nmAddTerminator(42L, 'endIf')
        then:
        result.success
        when: 'a leftover END-IF makes Rule Machine fail, which leaves the subtype setting behind (live)'
        List removed = []
        nativeRule.removeSetting = { String name -> removed << name }
        nativeRule.addAction = { String subtype -> }
        nativeState.actions = [:]
        nativeState.actionList = []
        def ignored = script._nmAddTerminator(42L, 'endIf')
        then:
        !ignored.success && !ignored.partial
        ignored.error.contains('delete that row')
        removed == ['actSubType.1']
    }

    def "Rule Machine's own nesting decides which closers fit: #rows"() {
        given: 'the fields a live hub gave for these rows'
        Map before = [:] + nativeState
        List asked = []
        nativeRule.getInsertContext = { Object at -> asked << [at, nativeState.actionList, nativeState.actions]; nativeState.putAll(fields) }
        when:
        List fitting = ['else', 'endIf', 'endRep', 'getUntil'].findAll { subtype ->
            try { script._nmCloserFits(42L, subtype, ['7'], ['7': [method: 'planned']]); true } catch (IllegalArgumentException refused) { false }
        }
        then: 'it is asked about the planned rows, and the rule is as it was afterwards'
        fitting == fits
        asked.unique() == [['N', ['7'], ['7': [method: 'planned']]]]
        nativeState == before
        where:
        rows                          | fields                                                                                | fits
        'log'                                | [nestedInIf: [], nestedRepIf: []]                                  | []
        'IF'                                 | [inIf: true, nestedInIf: [null], nestedRepIf: []]                  | ['else', 'endIf']
        'IF, IF, END-IF'                     | [nestedInIf: [null], nestedRepIf: [], inIf: true]                  | ['else', 'endIf']
        'Repeat'                             | [inRepeat: true, nestedInIf: [], nestedRepIf: []]                  | ['endRep', 'getUntil']
        'IF, Repeat'                         | [inRepeat: true, inRepIf: true, nestedInIf: [null], nestedRepIf: []] | ['endRep', 'getUntil']
        'Repeat, IF'                         | [inIf: true, inRepeat: true, nestedInIf: [], nestedRepIf: [null]]  | ['else', 'endIf']
        'Repeat, IF, IF, END-IF'             | [inRepeat: true, inRepIf: true, nestedInIf: [], nestedRepIf: [null]] | ['else', 'endIf']
        'Repeat, IF, IF, END-IF, END-IF'     | [inRepeat: true, nestedInIf: [], nestedRepIf: []]                  | ['endRep', 'getUntil']
        'IF, Repeat, IF, IF, END-IF'         | [inRepeat: true, inRepIf: true, nestedInIf: [null], nestedRepIf: [true]] | ['else', 'endIf']
        'IF, Repeat, END-REP'                | [inIf: true, nestedInIf: [null], nestedRepIf: []]                  | ['else', 'endIf']
    }

    def 'an action write (#row) starts without what an editor left open keeps in the rule state'() {
        given: 'the keys a C-7 keeps when the editor of an IF, While, Wait, END-IF or gated action is left open'
        List left = ['hasDevice', 'hasCondition', 'editIf', 'hasWhileRule', 'needRuleButtons', 'needWaitButtons']
        left.each { key -> nativeState.put(key, key == 'hasDevice' ? 'THEN' : true) }
        if (row.id) {
            nativeState.actions = ['1': [method: 'getLogMsg', cond: null]]
            nativeState.actionList = ['1']
        }
        List seen = []
        nativeRule.doActPage = { -> seen << nativeState.keySet().findAll { it in left }.toList(); authorForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'actionDone') {
                nativeState.actions = ['1': [method: 'getLogMsg', indent: '']]
                nativeState.actionList = ['1']
            }
        }
        when:
        def result = script._nmUpsertAction(42L, row + [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'hello']]])
        then:
        result.success
        seen && seen.every { it == [] }
        nativeState.keep == [unknown: true]
        where:
        row << [[:], [id: '1']]
    }

    def 'new action commits through native context and verifies persisted inputs and compiled method'() {
        given:
        List contexts = []
        nativeRule.doActPage = { -> contexts << nativeState.doActN; authorForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'actionDone') {
                nativeState.actions = ['1': [method: 'getLogMsg', indent: '']]
                nativeState.actionList = ['1']
            }
        }
        when:
        def result = script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'hello']]])
        then:
        result.success
        result.settingsVerified
        contexts == ['N', 'N', 'N', 'N', 'N']
        settings['logmsg.1'].value == 'hello'
        nativeState.keep == [unknown: true]
    }

    // Rule Machine's Run Custom Action editor as a C-7 draws it: one open parameter at a time, its number counted in paramNdx.<action>.
    // paramsDone is one flag for the whole rule. A new parameter closes on the render after its value lands, an edited
    // one on doneParams. Returns the buttons pressed.
    private List customActionEditor(String id) {
        List buttons = []
        String counter = "paramNdx.${id}".toString()
        Closure stored = { int slot -> ['cpVal', 'xVar'].any { settings.containsKey("${it}${slot}.${id}".toString()) } }
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.appButtonHandler = { String button ->
            buttons << button
            if (button == 'moreParams') { nativeState.put(counter, ((nativeState.get(counter) ?: 1) as int) + 1); nativeState.paramsDone = false }
            if (button == 'doneParams') settings.remove('editParam')
            if (button == 'cancelParam') nativeState.paramsDone = true
            if (button == 'actionDone') {
                nativeState.actions = (nativeState.actions ?: [:]) + [(id): [method: 'getDefinedAction']]
                nativeState.actionList = ((nativeState.actionList ?: []) + [id]).unique()
            }
        }
        nativeRule.doActPage = { ->
            List inputs = [[name: "actType.${id}", type: 'enum', multiple: false, options: ['modeActs'], submitOnChange: true],
                           [name: "actSubType.${id}", type: 'enum', multiple: false, options: ['getDefinedAction'], submitOnChange: true],
                           [name: "cCmd.${id}", type: 'enum', multiple: false, options: ['setLevel', 'on'], submitOnChange: true]]
            // Left by a saved action's editor that was not closed.
            if (nativeState.hasDevice && nativeState.doActN == 'N') inputs = inputs.take(1)
            int slot = (nativeState.get(counter) ?: 1) as int
            if (settings.editParam) slot = settings.editParam.value as int
            else if (stored.call(slot)) nativeState.paramsDone = true
            if (settings["cCmd.${id}".toString()] && (settings.editParam || !nativeState.paramsDone)) {
                inputs << [name: "cpType${slot}.${id}", type: 'enum', multiple: false, options: ['number', 'string'], submitOnChange: true]
                if (settings.containsKey("cpType${slot}.${id}".toString())) {
                    boolean variable = settings["cpType${slot}.${id}".toString()].value != 'string'
                    if (variable) inputs << [name: "uVar${slot}.${id}", type: 'bool', multiple: false, submitOnChange: true]
                    inputs << (variable && settings["uVar${slot}.${id}".toString()]?.value == true ? [name: "xVar${slot}.${id}", type: 'enum', multiple: false, options: ['Level']]
                                                                                      : [name: "cpVal${slot}.${id}", type: 'text', multiple: false])
                }
                if (settings.editParam) inputs << [name: 'doneParams', type: 'button']
                else if (!settings.containsKey("cpType${slot}.${id}".toString())) inputs << [name: 'cancelParam', type: 'button']
            } else if (settings["cCmd.${id}".toString()]) inputs << [name: 'moreParams', type: 'button']
            nativeForm(inputs.collect { it + [name: it.name.toString()] })
        }
        buttons
    }

    private static final List COMMAND = [[name: 'cCmd.#', type: 'enum', value: 'setLevel']]

    private List customParameter(int slot, String value) {
        [[name: "cpType${slot}.#".toString(), type: 'enum', value: 'number'], [name: "cpVal${slot}.#".toString(), type: 'text', value: value]]
    }

    // A saved Run Custom Action, row 2, with parameters 1 and 2.
    private void savedCustomAction() {
        nativeState.putAll([actions: ['2': [method: 'getDefinedAction']], actionList: ['2'], actNdx: 3, paramsDone: true, 'paramNdx.2': 2])
        settings.putAll(['actType.2': [type: 'enum', value: 'modeActs'], 'actSubType.2': [type: 'enum', value: 'getDefinedAction'],
                         'cCmd.2': [type: 'enum', value: 'setLevel'], 'cpType1.2': [type: 'enum', value: 'number'], 'cpVal1.2': [type: 'text', value: '10'],
                         'cpType2.2': [type: 'enum', value: 'number'], 'cpVal2.2': [type: 'text', value: '1']])
    }

    def 'a new custom action writes #count parameters numbered from 1 after an earlier action set paramsDone=#done, in any field order'() {
        given:
        nativeState.paramsDone = done
        List buttons = customActionEditor('1')
        when:
        def result = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getDefinedAction', fields:
            (count..1).collectMany { customParameter(it, "${it}0".toString()) } + [[name: 'cCmd.#', type: 'enum', value: 'setLevel']]])
        then:
        result.success
        (1..count).every { settings["cpVal${it}.1".toString()].value == "${it}0".toString() && settings["cpType${it}.1".toString()].value == 'number' }
        buttons == ['moreParams'] * (count - 1) + ['actionDone']
        where:
        count | done
        1     | true
        2     | null
        3     | true
    }

    def 'editing a custom action rewrites stored parameters, adds the next one and leaves the rest (#label)'() {
        given:
        savedCustomAction()
        List buttons = customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: fields])
        then:
        result.success
        (1..3).collect { settings["cpVal${it}.2".toString()]?.value } == values
        buttons == pressed
        !settings.containsKey('editParam')
        where:
        label           | fields                                                      | values            | pressed
        'both'          | customParameter(1, '11') + customParameter(2, '2')           | ['11', '2', null] | ['doneParams', 'doneParams', 'actionDone']
        'second only'   | customParameter(2, '5')                                     | ['10', '5', null] | ['doneParams', 'actionDone']
        'value only'    | [[name: 'cpVal1.#', type: 'text', value: '15']]             | ['15', '1', null] | ['doneParams', 'actionDone']
        'a third added' | customParameter(3, '9')                                     | ['10', '1', '9']  | ['moreParams', 'actionDone']
        'new command'   | [[name: 'cCmd.#', type: 'enum', value: 'on']]                       | ['10', '1', null] | ['actionDone']
    }

    def 'the first parameter added to a saved custom action is number 1, whatever the rule did before (paramsDone=#done, paramNdx=#counter)'() {
        given:
        savedCustomAction()
        settings.keySet().removeAll { it.startsWith('cp') }
        nativeState.paramsDone = done
        if (counter) nativeState['paramNdx.2'] = counter
        else nativeState.remove('paramNdx.2')
        customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: customParameter(1, '50')])
        then:
        result.success
        settings['cpVal1.2'].value == '50' && !settings.containsKey('cpType2.2')
        where:
        done | counter
        true | null
        null | null
        true | 2
    }

    def 'a hub variable and a value mix in one custom action, and an edit turns the variable back into a value'() {
        given:
        nativeState.paramsDone = true
        nativeState.hasDevice = true
        customActionEditor('1')
        List variable = [[name: 'cpType1.#', type: 'enum', value: 'number'], [name: 'uVar1.#', type: 'bool', value: true], [name: 'xVar1.#', type: 'enum', value: 'Level']]
        when:
        def added = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getDefinedAction', fields:
            [[name: 'cCmd.#', type: 'enum', value: 'setLevel']] + variable + customParameter(2, '5')])
        then:
        added.success
        settings['xVar1.1'].value == 'Level' && !settings.containsKey('cpVal1.1') && settings['cpVal2.1'].value == '5'

        when:
        def edited = script._nmUpsertAction(42L, [id: '1', type: 'modeActs', subtype: 'getDefinedAction', fields:
            [[name: 'uVar1.#', type: 'bool', value: false], [name: 'cpVal1.#', type: 'text', value: '12']]])
        then:
        edited.success
        settings['uVar1.1'].value == false && settings['cpVal1.1'].value == '12'
    }

    // Live: Rule Machine shows no uVar for text, kept the stored true and ran the command without the parameter.
    def 'an edit from a hub variable to #type lets go of the variable first (uVar sent: #sent, editor left open: #open)'() {
        given:
        savedCustomAction()
        settings.remove('cpVal2.2')
        settings.putAll(['uVar2.2': [type: 'bool', value: true], 'xVar2.2': [type: 'enum', value: 'Level']])
        if (open) settings.editParam = [type: 'enum', value: '2']
        customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields:
            [[name: 'cpType2.#', type: 'enum', value: type], [name: 'cpVal2.#', type: 'text', value: '5678']] + (sent ? [[name: 'uVar2.#', type: 'bool', value: false]] : [])])
        then:
        result.success
        settings['uVar2.2'].value == false && settings['cpVal2.2'].value == '5678' && settings['cpType2.2'].value == type
        settings['cpVal1.2'].value == '10'
        where:
        type     | sent  | open
        'string' | false | false
        'string' | true  | false
        'string' | false | true
        'number' | false | false
    }

    def 'an edit that gives a hub variable parameter a type that takes none, and no value, is refused and rolled back'() {
        given:
        savedCustomAction()
        settings.remove('cpVal2.2')
        settings.putAll(['uVar2.2': [type: 'bool', value: true], 'xVar2.2': [type: 'enum', value: 'Level']])
        Map before = [:] + settings
        customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: [[name: 'cpType2.#', type: 'enum', value: 'string']]])
        then:
        !result.success && result.rolledBack
        result.error.contains('Parameter 2 is set from a hub variable, which its new type does not take: send cpVal2.# with the type')
        settings == before
    }

    def 'a new custom action is refused before its commit and rolled back, naming what is wrong (#label)'() {
        given:
        nativeState.paramsDone = true
        List buttons = customActionEditor('1')
        when:
        def result = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getDefinedAction', fields: fields])
        then:
        !result.success && result.rolledBack
        result.error.contains(error)
        settings.isEmpty() && nativeState.paramsDone == true
        !buttons.contains('actionDone')
        where:
        label                | fields                                                                                                | error
        'starts at 2'        | COMMAND + customParameter(2, '9')                                                                     | "does not offer 'cpType2.1', it offers 'cpType1.1'"
        'value with no type' | COMMAND + [[name: 'cpVal1.#', type: 'text', value: '9']]                                              | "does not offer 'cpVal1.1', it offers 'cpType1.1'"
        'no command'         | customParameter(1, '9')                                                                               | "Native field 'cpType1.1'"
        'misspelled command' | [[name: 'cmd.#', type: 'enum', value: 'on']] + customParameter(1, '9')                                | "Native field 'cmd.1'"
        'type with no value' | COMMAND + [[name: 'cpType1.#', type: 'enum', value: 'number']]                                         | 'Parameter 1 has no value'
        'variable, no name'  | COMMAND + [[name: 'cpType1.#', type: 'enum', value: 'number'], [name: 'uVar1.#', type: 'bool', value: true]] | 'Parameter 1 has no value'
        'value and variable' | COMMAND + customParameter(1, '9') + [[name: 'uVar1.#', type: 'bool', value: true], [name: 'xVar1.#', type: 'enum', value: 'Level']] | 'uVar true and xVar, not both'
    }

    def 'an edit closes the new parameter a form left open before it opens a stored one'() {
        given:
        savedCustomAction()
        List buttons = customActionEditor('2')
        nativeState.paramsDone = false
        nativeState['paramNdx.2'] = 3
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: customParameter(1, '11')])
        then:
        result.success
        settings['cpVal1.2'].value == '11'
        buttons.first() == 'cancelParam'
    }

    def 'an edit refused while a stored parameter is open leaves it closed and the rule as it was'() {
        given:
        savedCustomAction()
        Map before = [:] + settings
        customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: [[name: 'cpType1.#', type: 'enum', value: 'bogus']]])
        then:
        !result.success && result.rolledBack && !result.partial
        result.error.contains('cpType1.2')
        settings == before
    }

    def 'a custom action parameter Rule Machine does not offer is refused with the one it offers, and the action is rolled back'() {
        given:
        savedCustomAction()
        Map before = [:] + settings
        List buttons = customActionEditor('2')
        when:
        def result = script._nmUpsertAction(42L, [id: '2', type: 'modeActs', subtype: 'getDefinedAction', fields: customParameter(1, '11') + customParameter(5, '9')])
        then:
        !result.success && result.rolledBack && !result.partial
        result.error.startsWith("Rule Machine does not offer 'cpType5.2', it offers 'cpType3.2'. Number a new action's parameters from 1 without gaps")
        settings == before
        nativeState['paramNdx.2'] == 2
        nativeState.paramsDone == true
        buttons.last() == 'actionCancel'
    }

    def 'action editing reuses native address and swallowed commit cannot pass'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', label: 'old', cond: null]]
        nativeState.actionList = ['1']
        nativeRule.doActPage = { -> authorForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        nativeRule.appButtonHandler = { String name -> nativeState.actions = [:] }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'new']]])
        then:
        !result.success
        result.partial
        nativeState.doActN == '1.0.false'
        nativeState.actNdx == 1
    }

    def 'wait expression supplies timing before expression Done automatically commits and advances'() {
        given:
        nativeState.ruleNdx = 5
        boolean expressionDone = false
        int completionRenders = 0
        nativeRule.doActPage = { ->
            if (expressionDone && ++completionRenders == 2) {
                nativeState.actions = ['1': [method: 'getWaitRule', rule: 5, delay: "0:00:0${seconds}".toString()]]
                nativeState.actionList = ['1']
                nativeState.actNdx = 2
            }
            nativeForm([
                [name: 'actType.1', type: 'enum', options: ['delayActs'], submitOnChange: true],
                [name: 'actSubType.1', type: 'enum', options: ['getWaitRule'], submitOnChange: true]
            ] + (nativeState.eval.'5' && !expressionDone ? [
                [name: 'durChoice.1', type: 'bool', submitOnChange: true],
                [name: 'delayAct.1', type: 'enum', options: ['none', 'hrs:min:sec'], submitOnChange: true],
                [name: 'delaySec.1', type: 'decimal']
            ] : []))
        }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'hasRule') {
                assert nativeState.eval.'5' == ['1']
                assert settings.'delaySec.1'.value == seconds
                expressionDone = true
                nativeState.actionDone = true
            }
            assert name != 'actionDone'
        }
        when:
        def result = script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitRule', expression: ['1'], fields: [
            [name: 'durChoice.#', type: 'bool', value: duration],
            [name: 'delayAct.#', type: 'enum', value: 'hrs:min:sec'],
            [name: 'delaySec.#', type: 'decimal', value: seconds]
        ]])
        then:
        result.success
        result.expressionVerified
        nativeState.actions.'1'.rule == 5
        settings.'durChoice.1'.value == duration
        completionRenders == 2
        nativeState.actionDone == true
        where:
        duration | seconds
        false    | 4
        true     | 2
    }

    def 'wait expression edit retains its expression identity and native expression edit token'() {
        given:
        nativeState.ruleNdx = 99
        nativeState.actions = ['1': [method: 'getWaitRule', rule: 5]]
        nativeState.actionList = ['1']
        nativeState.eval.'5' = ['1']
        nativeRule.doActPage = { ->
            assert nativeState.doActN == '1.0.false'
            nativeForm([[name: 'actType.1', type: 'enum', options: ['delayActs']],
                        [name: 'actSubType.1', type: 'enum', options: ['getWaitRule']]])
        }
        nativeRule.appButtonHandler = { String name -> }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'delayActs', subtype: 'getWaitRule', expression: ['2'], fields: []])
        then:
        result.success
        nativeState.eval.'5' == ['2']
        !nativeState.eval.containsKey('99')
        nativeState.actionList == ['1']
    }

    def '#subtype completion rendering is bounded and a missing compiled row cannot pass'() {
        given:
        nativeState.ruleNdx = 5
        nativeState.actions = [:]
        nativeState.actionList = []
        int completionRenders = 0
        nativeRule.doActPage = { ->
            if (nativeState.actionCancel) nativeState.remove('actionCancel')
            else if (nativeState.actionDone) completionRenders++
            nativeForm([[name: 'actType.1', type: 'enum', options: [type]],
                        [name: 'actSubType.1', type: 'enum', options: [subtype]]])
        }
        nativeRule.appButtonHandler = { String name ->
            assert name in ['hasRule', 'actionCancel']
            if (name == 'hasRule') nativeState.actionDone = true
            else nativeState.actionCancel = true
        }
        when:
        def result = script._nmUpsertAction(42L, [type: type, subtype: subtype, expression: ['2'], fields: []])
        then:
        !result.success
        result.partial
        completionRenders == 2
        nativeState.actionList == []
        where:
        type         | subtype
        'delayActs'  | 'getWaitRule'
        'repeatActs' | 'getUntil'
    }

    def 'simple conditional action uses native condition selection and verifies compiled binding'() {
        given:
        if (editing) {
            nativeState.actions = ['1': [method: 'getLogMsg', cond: '1']]
            nativeState.actionList = ['1']
        }
        List buttons = []
        nativeRule.doActPage = { ->
            if (editing) nativeState.hasCondition = true
            List inputs = [
                [name: 'actType.1', type: 'enum', options: ['condActs', 'messageActs'], submitOnChange: true],
                [name: 'actSubType.1', type: 'enum', options: ['getCondAct', 'getLogMsg'], submitOnChange: true]
            ]
            if (settings.'actSubType.1'?.value == 'getCondAct') {
                inputs << [name: 'useCond.1', type: 'bool', submitOnChange: true]
                if (settings.'useCond.1'?.value == true) inputs << [name: 'useCondNdx.1', type: 'enum', options: ['1', '2'], submitOnChange: true]
            } else if (nativeState.hasCondition) inputs << [name: 'logmsg.1', type: 'text']
            nativeForm(inputs)
        }
        nativeRule.appButtonHandler = { String name ->
            buttons << name
            if (name == 'hasAll') nativeState.hasCondition = true
            if (name == 'actionDone') {
                nativeState.actions = ['1': [method: 'getLogMsg', cond: persist ? (editing ? nativeState.doActN.tokenize('.')[1] : settings.'useCondNdx.1'.value) : '1']]
                nativeState.actionList = ['1']
            }
        }
        when:
        def row = [type: 'messageActs', subtype: 'getLogMsg', condition: '2', fields: [[name: 'logmsg.#', type: 'text', value: 'conditional']]]
        if (editing) row.id = '1'
        def result = script._nmUpsertAction(42L, row)
        then:
        result.success == persist
        result.conditionVerified == persist
        buttons == (editing ? ['actionDone'] : ['hasAll', 'actionDone']) + (persist ? [] : ['actionCancel'])
        nativeState.actionList == ['1']
        editing || settings.'useCondNdx.1'.value == '2'
        !editing || nativeState.doActN == '1.2.false'
        nativeState.keep == [unknown: true]
        where:
        editing | persist
        false   | true
        true    | true
        true    | false
    }

    // An action left gated on a marked condition turns broken() true (C-7), so any marked or empty label is rolled back.
    def 'an action whose label comes back marked or empty is refused and rolled back, even when it was marked before (#label)'() {
        given: "condition 2's device was deleted: Rule Machine draws it empty, lists it in use, and an action naming it draws the marker"
        if (editing) {
            nativeState.actions = ['1': prior]
            nativeState.actionList = ['1']
            nativeState.eval = ['0': ['1'], '3': ['NOT', '2'], '4': ['1']]
        }
        nativeState.inUseConds = ['2']
        settings.put('rDev_2', [type: 'capability.switch', value: null, deviceList: null])
        nativeRule.conditionLabelN = { Object rowId, Object trigger -> rowId.toString() == '2' ? '' : 'Switch A on' }
        nativeRule.thisActionLabel = { Object actionId -> brokenAfter == 'empty' ? '' : (brokenAfter ? "IF (<span class='text-hubitat-danger'>**Broken Condition**</span>) Log: 'gated'" : "Log: 'edited'") }
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        List buttons = []
        nativeRule.doActPage = { ->
            if (editing) nativeState.hasCondition = true
            List inputs = [
                [name: 'actType.1', type: 'enum', options: ['condActs', 'messageActs'], submitOnChange: true],
                [name: 'actSubType.1', type: 'enum', options: ['getCondAct', 'getLogMsg'], submitOnChange: true]
            ]
            if (settings.'actSubType.1'?.value == 'getCondAct') {
                inputs << [name: 'useCond.1', type: 'bool', submitOnChange: true]
                if (settings.'useCond.1'?.value == true) inputs << [name: 'useCondNdx.1', type: 'enum', options: ['1', '2'], submitOnChange: true]
            } else if (nativeState.hasCondition) inputs << [name: 'logmsg.1', type: 'text']
            nativeForm(inputs)
        }
        nativeRule.appButtonHandler = { String name ->
            buttons << name
            if (name == 'hasAll') nativeState.hasCondition = true
            if (name == 'actionDone') {
                nativeState.actions = ['1': (prior ?: [:]) + [method: 'getLogMsg', cond: editing ? nativeState.doActN.tokenize('.')[1] : settings.'useCondNdx.1'.value]]
                nativeState.actionList = ['1']
            }
        }
        when:
        def row = [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'edited']]]
        if (condition != null) row.condition = condition
        if (editing) row.id = '1'
        def result = script._nmUpsertAction(42L, row)
        then:
        result.success == allowed
        allowed || result.error == 'Rule Machine marks this action broken or draws no label for it, so the change was rolled back. If it is gated on a condition Rule Machine marks, move it to another condition, or repair or delete that condition first'
        allowed || buttons.contains('actionCancel')
        allowed || result.rolledBack == true
        where:
        label                                                           | editing | prior                             | condition | brokenAfter | allowed
        'an edit kept on the marked condition'                          | true    | [method: 'getLogMsg', cond: '2']  | '2'       | true        | false
        'an edit moved to a healthy condition with a clean label'       | true    | [method: 'getLogMsg', cond: '2']  | '1'       | false       | true
        'an edit moved to a healthy condition, its label still broken'  | true    | [method: 'getLogMsg', cond: '2']  | '1'       | true        | false
        'an edit of an action whose expression names it'                | true    | [method: 'getLogMsg', rule: '3']  | null      | true        | false
        'a new action gated on the marked one'                          | false   | null                              | '2'       | true        | false
        'an edit of an action that named no marked condition'           | true    | [method: 'getLogMsg', cond: '1']  | '2'       | true        | false
        'an edit of an action whose expression names no marked one'     | true    | [method: 'getLogMsg', rule: '4']  | null      | true        | false
        'an edit kept on the marked condition whose label draws nothing' | true   | [method: 'getLogMsg', cond: '2']  | '2'       | 'empty'     | false
    }

    def 'a marked action label says the change was rolled back only when the rollback verified (rolledBack=#verified)'() {
        given: "action 1 stays gated on condition 2, whose device was deleted"
        nativeState.actions = ['1': [method: 'getLogMsg', cond: '2']]
        nativeState.actionList = ['1']
        nativeState.inUseConds = ['2']
        settings.put('rDev_2', [type: 'capability.switch', value: null, deviceList: null])
        // Marked only while the committed action is still gated on condition 2, so an edit that dropped the gate would pass.
        nativeRule.thisActionLabel = { Object actionId -> nativeState.actions?.get(actionId?.toString())?.cond?.toString() == '2' ?
            "IF (<span class='text-hubitat-danger'>**Broken Condition**</span>) Log: 'gated'" : "Log: 'edited'" }
        nativeRule.doActPage = { ->
            nativeState.hasCondition = true
            nativeForm([[name: 'actType.1', type: 'enum', options: ['messageActs'], submitOnChange: true],
                        [name: 'actSubType.1', type: 'enum', options: ['getLogMsg'], submitOnChange: true],
                        [name: 'logmsg.1', type: 'text']])
        }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'actionDone') nativeState.actions = ['1': [method: 'getLogMsg', cond: nativeState.doActN.tokenize('.')[1]]]
        }
        // The rollback removes the settings the edit added; a removal that runs but leaves the setting in place leaves
        // the rollback unverified.
        nativeRule.removeSetting = { String name -> if (verified) settings.remove(name) }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'messageActs', subtype: 'getLogMsg', condition: '2', fields: [[name: 'logmsg.#', type: 'text', value: 'edited']]])
        then:
        result.success == false
        result.rolledBack == verified
        result.partial == !verified
        result.error == (verified ?
            'Rule Machine marks this action broken or draws no label for it, so the change was rolled back. If it is gated on a condition Rule Machine marks, move it to another condition, or repair or delete that condition first' :
            'Rule Machine marks this action broken or draws no label for it, and the rollback did not verify: read the rule and repair it, or restore the pre-edit backup if one was returned')
        where:
        verified << [true, false]
    }

    // The row step alone is covered above; this runs it through the whole update, as the review asked: preflight, the
    // health check's marked rows, the row step's rollback and the result the caller sees.
    def 'a whole update that edits an action kept on the marked condition is rolled back: the rule is unchanged and not partial'() {
        given: "action 1 is marked though condition 2, which gates it, is drawn (a kept gate on a condition drawn empty is refused by the preflight before any write), and an edit that leaves condition out keeps that gate"
        settingsMap.backupBeforeRuleEdits = false
        stateMap.lastBackupTimestamp = 1234567890000L
        nativeState.actions = ['1': [method: 'getLogMsg', cond: '2']]
        nativeState.actionList = ['1']
        nativeState.inUseConds = ['2']
        settings.put('actType.1', [type: 'enum', value: 'messageActs'])
        settings.put('actSubType.1', [type: 'enum', value: 'getLogMsg'])
        settings.put('logmsg.1', [type: 'text', value: 'gated'])
        settings.put('rDev_2', [type: 'capability.switch', value: ['789'], deviceList: ['789': 'Lamp']])
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.getSetting = { String name -> settings[name]?.value }
        // Marked only while the committed action is still gated on condition 2, so an edit that dropped the gate would pass.
        nativeRule.thisActionLabel = { Object actionId -> nativeState.actions?.get(actionId?.toString())?.cond?.toString() == '2' ?
            "IF (<span class='text-hubitat-danger'>**Broken Condition**</span>) Log: 'gated'" : "Log: 'edited'" }
        nativeRule.doActPage = { ->
            nativeState.hasCondition = true
            nativeForm([[name: 'actType.1', type: 'enum', options: ['messageActs'], submitOnChange: true],
                        [name: 'actSubType.1', type: 'enum', options: ['getLogMsg'], submitOnChange: true],
                        [name: 'logmsg.1', type: 'text']])
        }
        List buttons = []
        nativeRule.appButtonHandler = { String name ->
            buttons << name
            if (name == 'actionDone') nativeState.actions = ['1': [method: 'getLogMsg', cond: nativeState.doActN.tokenize('.')[1]]]
        }
        // The health check's own path is covered by ToolRuleHealthSpec: here it reports the rule healthy with action 1 marked.
        script.metaClass._rmCheckRuleHealth = { Integer id, Map marked ->
            marked.putAll([lock: [names: [], codes: []], rows: [[kind: 'action', id: '1', text: nativeRule.thisActionLabel('1')]], inUse: ['2'], emptied: []])
            [broken: false, disabledActions: [], brokenRows: marked.rows, checkErrors: []]
        }
        List posts = []
        script.metaClass.hubInternalPostFormRaw = { String path, String body, int t = 420, boolean retry = false -> posts << path; [status: 200] }
        Map stateBefore = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(nativeState.subMap(['actions', 'actionList', 'eval', 'capabsfalse'])))
        Map settingsBefore = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(settings))

        when:
        def result = script.toolUpdateRuleDocument([ruleId: 42, confirm: true, changes: [[part: 'action', value: [id: '1', type: 'messageActs', subtype: 'getLogMsg',
            fields: [[name: 'logmsg.#', type: 'text', value: 'edited']]]]]])

        then: 'refused at the action, rolled back, and never finished with Done'
        result.success == false
        result.partial == false
        result.error.startsWith('Rule Machine marks this action broken or draws no label for it, so the change was rolled back.')
        result.results*.result*.rolledBack == [true]
        result.note.startsWith('No change was written.')
        result.brokenRowsBefore*.subMap(['kind', 'id']) == [[kind: 'action', id: '1']]
        buttons.contains('actionCancel')
        posts.isEmpty()

        and: 'the rule is as it was'
        nativeState.subMap(['actions', 'actionList', 'eval', 'capabsfalse']) == stateBefore
        settings == settingsBefore

        when: 'the same edit through hub_set_rule'
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 42, confirm: true, args: [changes: [[part: 'action', value: [id: '1', type: 'messageActs', subtype: 'getLogMsg',
            fields: [[name: 'logmsg.#', type: 'text', value: 'edited']]]]]]])
        def inner = mcpDriver.parseInner(response)

        then: "rolledBack is the action's own outcome, in its results entry, not a top-level key"
        response.result.isError == true
        inner.partial == false
        !inner.containsKey('rolledBack')
        inner.results == [[part: 'action', result: inner.results[0].result]]
        inner.results[0].result.success == false
        inner.results[0].result.rolledBack == true
    }

    def 'unknown simple action condition refuses before native editor or settings mutation'() {
        when:
        script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', condition: '999', fields: []])
        then:
        thrown(IllegalArgumentException)
        writes.empty
    }

    private void configureWaitNative(boolean derive) {
        nativeRule.doActPage = { ->
            if (!(nativeState.waitNdx instanceof Map)) nativeState.waitNdx = ['.1': [7]]
            if (!(nativeState.waitDone instanceof Map)) nativeState.waitDone = ['.1': [:]]
            if (nativeState.anotherWait == true) {
                def ids = nativeState.waitNdx.get('.1')
                ids.add(ids.last() + 1)
                nativeState.remove('anotherWait')
            }
            if (derive) {
                nativeState.waitNdx.get('.1').each { eventId ->
                    def hours = settings.get("SHours-${eventId}".toString())?.value ?: 0
                    def minutes = settings.get("SMins-${eventId}".toString())?.value ?: 0
                    def seconds = settings.get("SSecs-${eventId}".toString())?.value ?: 0
                    nativeState.put("SHours-${eventId}".toString(), hours)
                    nativeState.put("SMins-${eventId}".toString(), minutes)
                    nativeState.put("SSecs-${eventId}".toString(), seconds)
                    nativeState.put("hhmmss-${eventId}".toString(), "${hours}:${minutes}:${seconds}".toString())
                }
            }
            List descriptors = []
            nativeState.waitNdx.get('.1').each { eventId ->
                descriptors << [name: "tstate-${eventId}".toString(), type: 'enum', multiple: false, options: ['on', 'off']]
                descriptors << [name: "stays-${eventId}".toString(), type: 'bool', multiple: false]
                ['SHours', 'SMins', 'SSecs'].each { component -> descriptors << [name: "${component}-${eventId}".toString(), type: 'number', multiple: false] }
            }
            authorForm(descriptors)
        }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'hasAll') nativeState.waitDone.get('.1').put(nativeState.waitNdx.get('.1').last().toString(), true)
            if (name == 'actionDone') {
                nativeState.actions = ['1': [method: 'getWaitEvents', indent: '', wait: new ArrayList(nativeState.waitNdx.get('.1'))]]
                if (!(nativeState.actionList instanceof List)) nativeState.actionList = ['1']
            }
        }
    }

    def 'wait events allocate offset native IDs and render duration before committing all events'() {
        given:
        configureWaitNative(true)
        when:
        def result = script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [
                [capability: 'Switch', fields: [[name: 'tstate#', type: 'enum', value: 'on'], [name: 'stays#', type: 'bool', value: true], [name: 'SMins#', type: 'number', value: 1], [name: 'SSecs#', type: 'number', value: 5]]],
                [capability: 'Switch', fields: [[name: 'tstate#', type: 'enum', value: 'off']]]]])
        then:
        result.success
        result.waitsVerified
        nativeState.actions.get('1').wait == [7, 8]
        nativeState.get('SSecs-7') == 5
        nativeState.get('SMins-7') == 1
        settings.get('tCapab-7').value == 'Switch'
        settings.get('tstate-8').value == 'off'
        nativeState.keep == [unknown: true]
    }

    def 'a new wait event Rule Machine offers no Done for is refused and rolled back'() {
        given:
        configureWaitNative(true)
        List buttons = []
        Closure press = nativeRule.appButtonHandler
        nativeRule.appButtonHandler = { String name -> buttons << name; press.call(name) }
        rowComplete = false
        when:
        def result = script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [[capability: 'Switch', fields: []]]])
        then:
        !result.success
        result.error.startsWith('Rule Machine does not offer Done for this row, so it is incomplete; without a value: tstate-7')
        !('hasAll' in buttons) && !('actionDone' in buttons)
        !nativeState.actions
    }

    def 'persisted wait settings without native derived duration cannot report success'() {
        given:
        configureWaitNative(false)
        nativeState.put('SSecs-7', 0)
        when:
        def result = script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [
                [capability: 'Switch', fields: [[name: 'stays#', type: 'bool', value: true], [name: 'SSecs#', type: 'number', value: 5]]]]])
        then:
        !result.success
        result.partial
        result.waitEvents.error.contains('duration')
        settings.get('SSecs-7').value == 5
        !nativeState.actions
    }

    def 'same-count wait edits preserve native identities and recompute derived duration'() {
        given:
        configureWaitNative(true)
        nativeState.actions = ['1': [method: 'getWaitEvents', indent: '', wait: [7]]]
        nativeState.actionList = ['1']
        nativeState.waitNdx = ['.1': [7]]
        nativeState.waitDone = ['.1': ['7': true]]
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [
                [capability: 'Switch', fields: [[name: 'stays#', type: 'bool', value: true], [name: 'SSecs#', type: 'number', value: 9]]]]])
        then:
        result.success
        nativeState.doActN == '1.0.false'
        nativeState.actionList == ['1']
        nativeState.actions.get('1').wait == [7]
        nativeState.get('SSecs-7') == 9
    }

    def 'invalid later wait events refuse before any earlier action or event write'() {
        when:
        script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [
                [capability: 'Switch', fields: [[name: 'tstate#', type: 'enum', value: 'on']]],
                [capability: 'Switch', fields: [[name: 'tDev#', type: 'capability.switch', value: [0]]]]]])
        then:
        thrown(IllegalArgumentException)
        writes.empty
        settings.isEmpty()
    }

    def 'changing wait event count is refused before writing existing action'() {
        given:
        nativeState.actions = ['1': [method: 'getWaitEvents', wait: [7, 8]]]
        when:
        script._nmUpsertAction(42L, [id: '1', type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [[capability: 'Switch', fields: []]]])
        then:
        thrown(IllegalArgumentException)
        writes.empty
        settings.isEmpty()
    }

    def 'action deletion verifies arbitrary action settings removed and surviving order retained'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg'], '2': [method: 'getLogMsg']]
        nativeState.actionList = ['2', '1']
        settings.put('actSubType.1', [type: 'enum', value: 'getLogMsg'])
        settings.put('unknownActionField.1', [type: 'text', value: 'owned'])
        settings.put('unknownOtherField', [type: 'text', value: 'retain'])
        nativeRule.selectActions = { Map params ->
            assert nativeState.delAct == '1'
            nativeState.actions.remove(nativeState.delAct)
            nativeState.actionList.remove(nativeState.delAct)
            settings.keySet().findAll { it.endsWith('.1') }.each { settings.remove(it) }
            nativeState.remove('delAct')
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '1')
        then:
        result.success && result.deleted && result.settingsVerified
        nativeState.actionList == ['2']
        nativeState.actions.keySet() == ['2'] as Set
        settings.keySet() == ['unknownOtherField'] as Set
        nativeState.keep == [unknown: true]
    }

    private void actionTwoBesideConditionalTriggerTwo() {
        nativeState.actions = ['1': [method: 'getLogMsg'], '2': [method: 'getLogMsg']]
        nativeState.actionList = ['1', '2']
        nativeState.capabstrue = ['2': 'Switch A turns on - ONLY IF(Switch B is on)']
        settings.put('logmsg.2', [type: 'text', value: 'owned'])
        settings.put('isCondTrig.2', [type: 'bool', value: 'true'])
        settings.put('condTrig.2', [type: 'enum', value: '1'])
        nativeRule.selectActions = { Map params ->
            nativeState.actions.remove(nativeState.delAct)
            nativeState.actionList.remove(nativeState.delAct)
            settings.keySet().findAll { it.endsWith('.2') }.each { settings.remove(it) }
            nativeState.remove('delAct')
        }
    }

    // Live: Rule Machine's delete of action 2 removes trigger 2's isCondTrig.2 and condTrig.2, so the trigger fired
    // with its condition false.
    def 'deleting an action keeps the condition of the Conditional Trigger with the same number'() {
        given:
        actionTwoBesideConditionalTriggerTwo()
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        result.success && result.settingsVerified && !result.containsKey('error')
        result.removedSettings == ['logmsg.2']
        settings['isCondTrig.2'].value == 'true'
        settings['condTrig.2'].value == '1'
        !settings.containsKey('logmsg.2')
    }

    def 'an action delete that cannot put the trigger condition back is partial and names the trigger'() {
        given:
        actionTwoBesideConditionalTriggerTwo()
        script.metaClass._nrWriteSettings = { Long id, List rows ->
            rows.findAll { it.name != 'condTrig.2' }.each { settings.put(it.name, [type: it.type, value: it.value]) }
            [success: false, error: 'condTrig.2 was refused']
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        !result.success && result.partial && result.deleted && !result.settingsVerified
        result.error.startsWith('Deleting action 2 also removed the condition of trigger 2')
        result.error.contains('it could not be put back: condTrig.2 was refused (condTrig.2). Trigger 2 may now fire')
    }

    def 'a settings read that fails after an action delete reports the delete and the trigger condition (read #failing)'() {
        given:
        actionTwoBesideConditionalTriggerTwo()
        int reads = 0
        def served = script.metaClass.getMetaMethod('hubInternalGet', [String, Map] as Class[])
        script.metaClass.hubInternalGet = { String path, Map query = null ->
            if (path.startsWith('/installedapp/settings/') && ++reads == failing) throw new IllegalStateException('Hub timed out')
            served.invoke(delegate, path, query)
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        !result.success && result.partial && result.deleted && !result.settingsVerified
        result.error.startsWith('Deleting action 2 also removed the condition of trigger 2')
        result.error.contains('Hub timed out (isCondTrig.2, condTrig.2)')
        where:
        failing << [2, 3, 4]
    }

    def 'deleting an action clears condition settings no trigger holds any more'() {
        given:
        actionTwoBesideConditionalTriggerTwo()
        nativeState.capabstrue = [:]
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        result.success
        !settings.keySet().any { it.endsWith('.2') }
    }

    def 'deleting after a log edit accepts native derived quick on a surviving action'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', indent: ''], '2': [method: 'getLogMsg']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params ->
            nativeState.actions.remove(nativeState.delAct)
            nativeState.actionList.remove(nativeState.delAct)
            nativeState.actions['1'].quick = true
            nativeState.remove('delAct')
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        result.success && result.rowsPreserved
        nativeState.actions == ['1': [method: 'getLogMsg', indent: '', quick: true]]
    }

    // Live: removing an IF block from nested IFs made Rule Machine recompute nested on the remaining END-IF rows.
    def 'deleting an IF accepts the nested flag Rule Machine recomputes on a surviving END-IF'() {
        given:
        nativeState.actions = ['1': [method: 'getIfThen', indent: ''], '2': [method: 'getIfThen', indent: '  '],
                               '3': [method: 'getEndIf', indent: '', nested: true]]
        nativeState.actionList = ['1', '2', '3']
        nativeRule.selectActions = { Map params ->
            nativeState.actions.remove(nativeState.delAct)
            nativeState.actionList.remove(nativeState.delAct)
            nativeState.actions['3'].remove('nested')
            nativeState.remove('delAct')
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        result.success && result.rowsPreserved
    }

    def 'native deletion still rejects any changed surviving action payload beyond top level quick'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', cond: '1', rule: '7', wait: ['8'], delay: 5,
            modes: ['Home'], label: 'Original', indent: '', unknown: [nested: [quick: true, value: 'original']]],
            '2': [method: 'getLogMsg']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params ->
            nativeState.actions.remove(nativeState.delAct)
            nativeState.actionList.remove(nativeState.delAct)
            nativeState.actions['1'].quick = true
            if (field == 'unknown') nativeState.actions['1'].unknown.nested.quick = false
            else nativeState.actions['1'][field] = replacement
            nativeState.remove('delAct')
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '2')
        then:
        result.deleted && result.partial && !result.success && !result.rowsPreserved
        where:
        field     | replacement
        'method'  | 'getNotify'
        'cond'    | '9'
        'rule'    | '9'
        'wait'    | ['9']
        'delay'   | 10
        'modes'   | ['Away']
        'label'   | 'Changed'
        'indent'  | '  '
        'unknown' | null
    }

    def 'native deletion leaving settings behind reports partial rather than clean success'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg']]
        nativeState.actionList = ['1']
        settings.put('unknownActionField.1', [type: 'text', value: 'stale'])
        nativeRule.selectActions = { Map params -> nativeState.actions.remove(nativeState.delAct); nativeState.actionList.remove(nativeState.delAct); nativeState.remove('delAct') }
        when:
        def result = script._nmDeleteRow(42L, 'action', '1')
        then:
        !result.success && result.partial && result.deleted
        !result.settingsVerified
    }

    def 'unreferenced condition deletes with native condition selector and settings cleanup'() {
        given:
        settings.put('rCapab_2', [type: 'enum', value: 'Switch'])
        settings.put('state_2', [type: 'enum', value: 'off'])
        nativeRule.selectConditions = { Map params ->
            assert params == [pred: false] && nativeState.deleteCon == 2
            nativeState.capabsfalse.remove('2')
            settings.remove('rCapab_2')
            settings.remove('state_2')
            nativeState.remove('deleteCon')
        }
        when:
        def result = script._nmDeleteRow(42L, 'condition', '2')
        then:
        result.success
        nativeState.capabsfalse == ['1': 'Switch A on']
        nativeState.eval == ['0': ['1']]
    }

    def 'a condition deletes unless Rule Machine lists it in state.inUseConds: an orphan eval entry does not hold it, a live IF does'() {
        given: 'Rule Machine lists a condition a live IF uses (as numbers here), not one only an orphan eval entry names'
        nativeState.inUseConds = liveIf ? [2] : []
        nativeState.eval = ['0': ['1'], '3': ['2']]
        nativeState.actionList = ['5']
        nativeState.actions = ['5': [method: liveIf ? 'getIfThen' : 'getLogMsg', rule: liveIf ? 3 : null]]
        settings.put('rCapab_2', [type: 'enum', value: 'Switch'])
        nativeRule.selectConditions = { Map params ->
            nativeState.capabsfalse.remove('2')
            settings.remove('rCapab_2')
            nativeState.remove('deleteCon')
        }
        when:
        def result = null
        Exception failure = null
        try { result = script._nmDeleteRow(42L, 'condition', '2') } catch (IllegalArgumentException e) { failure = e }
        then:
        if (liveIf) {
            assert failure?.message == 'Referenced native conditions must be detached before deletion'
            assert writes.empty
            assert nativeState.capabsfalse.containsKey('2')
        } else {
            assert failure == null && result.success
            assert nativeState.capabsfalse == ['1': 'Switch A on']
            // The orphan entry stays, as Rule Machine keeps it.
            assert nativeState.eval == ['0': ['1'], '3': ['2']]
        }
        where:
        liveIf << [false, true]
    }

    def 'predicate editing and rejection retain the correct native group after the last ordinary condition is deleted'() {
        given:
        nativeState.capabsfalse = ['1': 'Switch A on', '2': 'Switch B off', '3': 'Unused switch']
        nativeState.predCapabs = [1, 2]
        nativeState.isPredicate = false
        settings.put('rCapab_1', [type: 'enum', value: 'Switch'])
        settings.put('state_1', [type: 'enum', value: 'on'])
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.appButtonHandler = { String name -> assert name == 'cancelCapab'; nativeState.cancelCapab = true }
        nativeRule.selectConditions = { Map params ->
            nativeState.isPredicate = params.pred
            if (nativeState.deleteCon != null) {
                assert params.pred == false
                nativeState.capabsfalse.remove(nativeState.deleteCon.toString())
                nativeState.remove('deleteCon')
                nativeState.capabDone = true
                return nativeForm([])
            }
            boolean hasConditions = nativeState.capabsfalse.keySet().any { key ->
                nativeState.predCapabs.contains(key.toInteger()) == params.pred
            }
            if (!hasConditions || nativeState.editCond != '1') return nativeForm([])
            assert params.pred == true
            if (nativeState.cancelCapab == true) {
                nativeState.remove('cancelCapab')
                nativeState.remove('editCond')
                nativeState.capabDone = true
                return nativeForm([])
            }
            // The native input renderer consumes the prior operation's Done flag.
            nativeState.remove('capabDone')
            if (nativeState.hasAll == true) {
                nativeState.capabsfalse['1'] = compiledLabel
                // Native string membership checks can append a String beside an Integer ID.
                nativeState.predCapabs = nativeState.predCapabs + ['1']
                nativeState.capabDone = true
                nativeState.remove('editCond')
            }
            nativeForm([[name: 'rCapab_1', type: 'enum', options: ['Switch'], submitOnChange: true],
                [name: 'rDev_1', type: 'capability.switch', multiple: true],
                [name: 'state_1', type: 'enum', options: ['on', 'off']], [name: 'hasAll', type: 'button']])
        }
        List fields = [[name: 'rDev_#', type: 'capability.switch', value: ['7']],
            [name: 'state_#', type: 'enum', value: 'off']]
        when:
        def deleted = script._nmDeleteRow(42L, 'condition', '3')
        def edited = script._nmUpsertCondition(42L, false, [id: '1', capability: 'Switch', fields: fields])
        then:
        deleted.success
        edited.success == !reject
        !edited.partial
        nativeState.capabsfalse == ['1': reject ? 'Switch A on' : compiledLabel, '2': 'Switch B off']
        nativeState.predCapabs == [1, 2]
        settings.state_1.value == (reject ? 'on' : 'off')
        if (reject) {
            assert edited.rolledBack
            assert edited.compiledLabel == compiledLabel
            assert nativeState.isPredicate == false
            assert !settings.containsKey('rDev_1')
        } else assert settings.rDev_1.value == ['7']
        where:
        reject | compiledLabel
        false  | 'Switch A off'
        true   | "<span class='text-hubitat-danger'>**Broken Condition**</span>"
        // null in a label, here a device with no value yet, does not refuse the row.
        false  | "Switch A(<span style='color:black'>null</span>) is off"
        false  | "Switch A(<span class='text-color'>null</span>) is off"
        false  | "Counter <span class='text-color'>(null)</span> is > 5"
        // Rule Machine's own type-mismatch label is no Broken marker.
        false  | "<span class='text-hubitat-danger'>Mismatched attribute value(power: NUMBER) and type(70: STRING)</span>"
        false  | "<span style='color:red'>Mismatched attribute value(power: NUMBER) and type(70: STRING)</span>"
    }

    def 'trigger deletion uses native delete callback and verifies setting cleanup'() {
        given:
        nativeState.capabstrue = ['2': 'Switch A off']
        settings.put('tCapab2', [type: 'enum', value: 'Switch'])
        settings.put('tstate2', [type: 'enum', value: 'off'])
        nativeRule.selectTriggers = { ->
            assert nativeState.deleteCon == 2
            nativeState.capabstrue.remove('2')
            settings.remove('tCapab2')
            settings.remove('tstate2')
            nativeState.remove('deleteCon')
        }
        when:
        def result = script._nmDeleteRow(42L, 'trigger', '2')
        then:
        result.success && result.deleted && result.settingsVerified
        nativeState.capabstrue.isEmpty()
        !nativeState.containsKey('deleteCon')
    }

    def 'periodic trigger deletion lets native cleanup own schedule fields while verifying surviving configuration'() {
        given:
        nativeState.capabstrue = ['1': 'Periodic Schedule', '2': [label: 'Surviving trigger', nested: [value: 'retain']]]
        settings.tCapab1 = [type: 'enum', value: 'Periodic Schedule']
        settings.everyNMinutesC1 = [type: 'number', value: 5]
        settings.cronStr1 = [type: 'text', value: '0 */5 * ? * *']
        settings.unrelated = [type: 'text', value: 'retain']
        nativeRule.selectTriggers = { ->
            nativeState.capabstrue.remove('1')
            ['tCapab1', 'everyNMinutesC1', 'cronStr1'].each { settings.remove(it) }
            nativeState.remove('deleteCon')
            if (damage == 'addition') settings.unexpected = [type: 'text', value: 'new']
            if (damage == 'value') settings.unrelated.value = 'changed'
            if (damage == 'type') settings.unrelated.type = 'enum'
            if (damage == 'row') nativeState.capabstrue['2'].nested.value = 'corrupted'
            if (damage == 'reference') nativeState.eval['0'] = ['2']
        }
        when:
        def result = script._nmDeleteRow(42L, 'trigger', '1')
        then:
        result.deleted && result.callbackConsumed
        result.success == (damage == 'none')
        result.partial == (damage != 'none')
        result.removedSettings as Set == ['tCapab1', 'everyNMinutesC1', 'cronStr1'] as Set
        !result.containsKey('remainingSettings')
        result.remainingSettingCount == settings.size()
        if (damage == 'none') {
            assert result.settingsVerified && result.rowsPreserved && result.referencesPreserved
            assert settings == [unrelated: [type: 'text', value: 'retain']]
        }
        where:
        damage << ['none', 'addition', 'value', 'type', 'row', 'reference']
    }

    // Live (C-7): Rule Machine's own condition delete removes the condition from predCapabs, and nothing else changes.
    def 'a condition delete verifies when Rule Machine drops only that condition from predCapabs (#label)'() {
        given:
        nativeState.predCapabs = [1, 2]
        settings.put('rCapab_2', [type: 'enum', value: 'Switch'])
        nativeRule.selectConditions = { Map params ->
            nativeState.capabsfalse.remove('2')
            settings.remove('rCapab_2')
            nativeState.remove('deleteCon')
            nativeState.predCapabs = after
        }
        when:
        def result = script._nmDeleteRow(42L, 'condition', '2')
        then:
        result.deleted
        result.referencesPreserved == verified
        result.success == verified
        result.partial == !verified
        where:
        label                                  | after  | verified
        'only the deleted condition dropped'   | [1]    | true
        'left as it was'                       | [1, 2] | true
        'another condition dropped too'        | []     | false
        'another condition dropped instead'    | [2]    | false
    }

    def 'condition deletion cannot succeed over removed settings while native condition remains'() {
        given:
        settings.put('rCapab_2', [type: 'enum', value: 'Switch'])
        nativeRule.selectConditions = { Map params -> settings.remove('rCapab_2'); nativeState.remove('deleteCon') }
        when:
        def result = script._nmDeleteRow(42L, 'condition', '2')
        then:
        !result.success && result.partial && !result.deleted
        result.settingsVerified
        nativeState.capabsfalse.containsKey('2')
    }

    def 'a condition Rule Machine lists as in use, and missing rows, refuse before any native write'() {
        given:
        nativeState.inUseConds = ['1']
        nativeRule.deleteCapab = { Object deletedId, Object trigger, Object action -> writes << 'unexpected' }
        when:
        script._nmDeleteRow(42L, part, id)
        then:
        thrown(IllegalArgumentException)
        writes.empty
        where:
        part        | id
        'condition' | '1'
        'condition' | '99'
        'action'    | '99'
        'trigger'   | '0'
    }

    def 'a condition only the Required Expression names is refused for deletion, even when the labels rebuild inUseConds without it (#label)'() {
        given: "conditions 1 and 2, the Required Expression on and naming 1 (live: inUseConds ['1'], yet the delete was let through)"
        nativeState.eval = ['0': ['1']]
        nativeState.inUseConds = listed ? ['1'] : []
        settings.put('useST', [type: 'bool', value: true])
        settings.put('rCapab_1', [type: 'enum', value: 'Switch'])
        // The labels rebuild the list in memory without the Required Expression's conditions.
        nativeRule.actionLabel = { -> nativeState.inUseConds = []; '' }
        nativeRule.selectConditions = { Map params -> nativeState.capabsfalse.remove('1'); settings.remove('rCapab_1'); nativeState.remove('deleteCon') }
        when:
        script._nmDeleteRow(42L, 'condition', '1')
        then:
        def error = thrown(IllegalArgumentException)
        error.message == 'Referenced native conditions must be detached before deletion'
        writes.empty
        nativeState.capabsfalse.containsKey('1')
        where:
        label                                    | listed
        'Rule Machine lists it'                  | true
        'Rule Machine leaves it out'             | false
    }

    def 'a condition the labels drop from a stale inUseConds deletes: the list is read after they rebuild it'() {
        given: "an earlier change in the batch moved the only action off condition 1; the stored list still names it until the labels run"
        nativeState.inUseConds = ['1', '2']
        nativeState.actions = ['1': [method: 'getLogMsg', cond: '2']]
        nativeState.actionList = ['1']
        settings.put('rCapab_1', [type: 'enum', value: 'Switch'])
        nativeRule.actionLabel = { -> nativeState.inUseConds = ['2']; '' }
        nativeRule.selectConditions = { Map params -> nativeState.capabsfalse.remove('1'); settings.remove('rCapab_1'); nativeState.remove('deleteCon') }
        when:
        def result = script._nmDeleteRow(42L, 'condition', '1')
        then:
        result.success
        !nativeState.capabsfalse.containsKey('1')
    }

    def 'a condition only an unticked Conditional Trigger names deletes, while a ticked one holds it (ticked=#ticked)'() {
        given: "the hub keeps condTrig's value after its box is unticked, and inUseConds never lists a condition only a Conditional Trigger uses"
        nativeState.capabstrue = ['3': 'Switch C on']
        nativeState.inUseConds = ['1']
        settings.put('isCondTrig.3', [type: 'bool', value: ticked])
        settings.put('condTrig.3', [type: 'enum', value: '2'])
        settings.put('rCapab_2', [type: 'enum', value: 'Switch'])
        nativeRule.selectConditions = { Map params ->
            nativeState.capabsfalse.remove('2')
            settings.remove('rCapab_2')
            nativeState.remove('deleteCon')
        }
        when:
        def result = null
        Exception failure = null
        try { result = script._nmDeleteRow(42L, 'condition', '2') } catch (IllegalArgumentException e) { failure = e }
        then:
        ticked ? failure?.message == 'Referenced trigger conditions must be detached before deletion' && writes.empty : failure == null && result.success
        nativeState.capabsfalse.containsKey('2') == ticked
        where:
        ticked << [false, true]
    }

    def 'action order requires exact permutation before state writes'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg'], '2': [method: 'getLogMsg']]
        nativeState.actionList = ['1', '2']
        when:
        script._nmOrderActions(42L, order)
        then:
        thrown(IllegalArgumentException)
        writes.empty
        nativeState.actionList == ['1', '2']
        where:
        order << [['1'], ['1', '1'], ['1', '99'], ['1', '2', '3'], ['0', '2']]
    }

    def 'action order changes native runtime sequence without dropping action contracts'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', indent: ''], '2': [method: 'getLogMsg', indent: '']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params -> }
        nativeRule.markIfs = { -> nativeState.actions.get('1').quick = true }
        when:
        def result = script._nmOrderActions(42L, ['2', '1'])
        then:
        result.success && result.orderVerified && result.actionsPreserved
        nativeState.actionList == ['2', '1']
        nativeState.actions.keySet() == ['1', '2'] as Set
        nativeState.keep == [unknown: true]
    }

    def 'Button Rule action order refreshes its action editor without calling its primary page'() {
        given:
        nativeType = 'Button Rule-5.1'
        nativeState.actions = ['1': [method: 'getLogMsg', indent: ''], '2': [method: 'getLogMsg', indent: '']]
        nativeState.actionList = ['1', '2']
        List pages = []
        nativeRule.selectActions = { -> throw new AssertionError('Action edit must use selectActionsX') }
        nativeRule.selectActionsX = { -> pages << 'selectActionsX' }
        nativeRule.markIfs = { -> }
        when:
        def result = script._nmOrderActions(42L, ['2', '1'])
        then:
        result.success && result.orderVerified && result.actionsPreserved
        pages == ['selectActionsX']
        nativeState.actionList == ['2', '1']
        nativeState.keep == [unknown: true]
    }

    def 'an action order that changes an action restores the original order'() {
        given:
        nativeState.actions = ['1': [method: 'getRepeat', indent: ''], '2': [method: 'getEndRepeat', indent: '']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params -> }
        nativeRule.markIfs = { -> nativeState.actions['1'].rule = nativeState.actionList.collect { it.toString() } == ['1', '2'] ? null : 9 }
        when:
        def result = script._nmOrderActions(42L, ['2', '1'])
        then:
        !result.success
        result.rolledBack
        !result.partial
        !result.actionsPreserved
        result.error.contains('the original order was restored')
        nativeState.actionList == ['1', '2']
    }

    def 'an action order whose rollback does not land reports that the original order was not restored'() {
        given:
        nativeState.actions = ['1': [method: 'getRepeat', indent: ''], '2': [method: 'getEndRepeat', indent: '']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params -> }
        nativeRule.markIfs = { -> nativeState.actionList = ['2', '1']; nativeState.actions['1'].rule = 9 }
        when:
        def result = script._nmOrderActions(42L, ['2', '1'])
        then:
        !result.success
        result.rolledBack == false
        result.partial == true
        result.error.contains('the original order could NOT be restored')
        nativeState.actionList == ['2', '1']
    }

    def "an open block is reported from Rule Machine's own flags, inIf #inIf and inRepeat #inRepeat"() {
        when:
        def notices = script._nmBlockNotices([inIf: inIf, inRepeat: inRepeat])
        then:
        notices.size() == words.size()
        words.every { word -> notices.any { it.contains(word) } }
        where:
        inIf  | inRepeat | words
        true  | false    | ['END-IF']
        null  | true     | ['END-REP']
        true  | true     | ['END-IF', 'END-REP']
        null  | null     | []
    }

    def "the block hint names the rows no earlier row opened a block for: #label"() {
        given:
        Map actions = [:]
        methods.eachWithIndex { method, index -> actions.put((index + 1).toString(), [method: method]) }
        when:
        String hint = script._nmBlockHint([actionList: actions.keySet() as List, actions: actions])
        then:
        (hint == null) == named.empty
        named.every { hint.contains(it) }
        hint == null || hint.startsWith('Hint: action')
        hint == null || hint.count('action ') == named.size()
        where:
        label                       | methods                                                                  | named
        'balanced blocks'           | ['getIfThen', 'getRepeat', 'getEndRepeat', 'getElse', 'getEndIf']         | []
        'an IF still open'          | ['getIfThen', 'getLogMsg']                                               | []
        'a lone ELSE'               | ['getLogMsg', 'getElse']                                                 | ['action 2 (ELSE)']
        'a leftover END-REP'        | ['getIfThen', 'getEndRepeat', 'getEndIf']                                | ['action 2 (END-REP)']
        'ELSE moved before its IF'  | ['getElse', 'getIfThen', 'getEndIf']                                     | ['action 1 (ELSE)']
        'an IF and repeat crossed'  | ['getIfThen', 'getRepeat', 'getEndIf', 'getEndRepeat']                    | ['action 3 (END-IF)']
        'a repeat closed by Until'  | ['getIfThen', 'getRepeat', 'getUntil', 'getElse', 'getEndIf']             | []
        'an Until with no repeat'   | ['getIfThen', 'getUntil', 'getEndIf']                                    | ['action 2 (Until)']
        'a second ELSE'             | ['getIfThen', 'getElse', 'getIfThen', 'getElse', 'getEndIf', 'getElse', 'getEndIf'] | ['action 6 (ELSE) is a second ELSE']
        'no actions'                | []                                                                       | []
    }

    def "the warning Rule Machine prints while deleting a row comes back in its own words"() {
        given: 'the page a live hub drew for a delete that left an END-IF without its IF'
        nativeState.actions = ['1': [method: 'getIfThen', rule: 1], '2': [method: 'getEndIf']]
        nativeState.actionList = ['1', '2']
        nativeRule.selectActions = { Map params ->
            nativeState.actions.remove('1')
            nativeState.actionList = ['2']
            nativeState.remove('delAct')
            [name: 'selectActions', sections: [[body: [
                [element: 'paragraph', description: "<span class='text-hubitat-danger'>*** malformed IF-THEN-ENDIF ***</span>"],
                [element: 'paragraph', description: "Log: '*** not a warning'"]]]]]
        }
        when:
        def result = script._nmDeleteRow(42L, 'action', '1')
        then:
        result.deleted
        result.warnings == ['*** malformed IF-THEN-ENDIF ***']
    }

    def "an edit of a #method row sends #token, as the row's own button does"() {
        given:
        nativeState.actions = ['1': [method: method, rule: 5]]
        nativeState.actionList = ['1']
        nativeState.eval.'5' = ['1']
        String sent = null
        nativeRule.doActPage = { ->
            sent = sent ?: nativeState.doActN
            nativeForm([[name: 'actType.1', type: 'enum', options: [type]], [name: 'actSubType.1', type: 'enum', options: [method]]])
        }
        nativeRule.appButtonHandler = { String name -> }
        when:
        script._nmUpsertAction(42L, [id: '1', type: type, subtype: method, fields: []])
        then:
        sent == token
        where:
        method      | type         | token
        'getIfThen' | 'condActs'   | '1.0.true'
        'getElseIf' | 'condActs'   | '1.0.false'
        'getWhile'  | 'repeatActs' | '1.0.true'
    }

    def 'native input validation uses enum option keys and deduplicates section and body descriptors'() {
        given:
        def page = nativeForm([[name: 'state_4', type: 'enum', multiple: false, options: options]])
        when:
        def valid = script._nmValidateInputs(page, [[name: 'state_4', type: 'enum', value: 'on']])
        def invalid = script._nmValidateInputs(page, [[name: 'state_4', type: 'enum', value: 'INVALID']])
        then:
        valid.success
        valid.verifiedFields == ['state_4']
        !invalid.success
        invalid.fieldErrors.size() == 1
        invalid.error.contains('state_4')
        where:
        options << [['on', 'off'], [on: 'On', off: 'Off'], [[on: 'On'], [off: 'Off']]]
    }

    def 'native input validation rejects type value cardinality and unsupported enum descriptors'() {
        when:
        def result = script._nmValidateInputs(nativeForm([descriptor]), [field])
        then:
        !result.success
        result.error.contains(field.name)
        result.fieldErrors.size() == 1
        where:
        descriptor                                                                 | field
        [name: 'device', type: 'capability.switch', multiple: false]                 | [name: 'device', type: 'capability.switch', value: [1]]
        [name: 'device', type: 'capability.switch', multiple: true]                  | [name: 'device', type: 'capability.switch', value: 1]
        [name: 'amount', type: 'decimal', multiple: false]                          | [name: 'amount', type: 'number', value: 1]
        [name: 'amount', type: 'decimal', multiple: false]                          | [name: 'amount', type: 'decimal', value: 'not a number']
        [name: 'enabled', type: 'bool', multiple: false]                            | [name: 'enabled', type: 'bool', value: 'true']
        [name: 'choice', type: 'enum', multiple: false]                             | [name: 'choice', type: 'enum', value: 'on']
        [name: 'choice', type: 'enum', options: ['on']]                             | [name: 'choice', type: 'enum', value: ['on']]
    }

    def 'native input validation ignores option metadata and unmarked name type maps'() {
        given:
        def page = [sections: [[input: [[name: 'unmarked', type: 'text']]]], options: [[element: 'input', name: 'hidden', type: 'text']]]
        when:
        def result = script._nmValidateInputs(page, [[name: 'unmarked', type: 'text', value: 'x'], [name: 'hidden', type: 'text', value: 'x']])
        then:
        !result.success
        result.fieldErrors*.field == ['unmarked', 'hidden']
        result.error.contains('not exposed')
    }

    def 'single device scalar matches native cardinality without category mappings'() {
        expect:
        script._nmValidateInputs(nativeForm([[name: 'valDev.3', type: 'capability.temperatureMeasurement', multiple: false]]),
                [[name: 'valDev.3', type: 'capability.temperatureMeasurement', value: 9]]).success
    }

    def 'invalid condition enum never persists and stops before native hasAll commit'() {
        given:
        List renders = []
        nativeRule.selectConditions = { Map params ->
            renders << nativeState.hasAll
            if (nativeState.hasAll == true) nativeState.capabsfalse.put('4', 'must not commit')
            authorForm([[name: 'state_4', type: 'enum', multiple: false, options: ['on', 'off']]])
        }
        when:
        def result = script._nmUpsertCondition(42L, false, [capability: 'Switch', fields: [[name: 'state_#', type: 'enum', value: 'INVALID']]])
        then:
        !result.success && result.partial
        result.error.contains('state_4')
        result.fieldErrors*.field == ['state_4']
        renders == [false, false]
        nativeState.capabsfalse.keySet() == ['1', '2'] as Set
        !settings.containsKey('state_4')
    }

    def 'an action Rule Machine does not take names its inputs that hold no value: #label'() {
        given: 'the page draws Done with Action only once the row is complete'
        nativeRule.doActPage = { -> authorForm([[name: 'logmsg.1', type: 'text', multiple: false], [name: 'quiet.1', type: 'bool', multiple: false]] + done) }
        nativeRule.appButtonHandler = { String button -> }
        when:
        def result = script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: []])
        then:
        !result.success
        result.error == error
        !nativeState.actions
        where:
        label                       | done                                     | error
        'Done is not offered'       | []                                       | 'Rule Machine does not offer Done for this row, so it is incomplete; without a value: logmsg.1 (text)'
        'Done is offered and fails' | [[name: 'actionDone', type: 'button']]   | 'Native action compilation or input verification failed'
    }

    def 'an action input Rule Machine does not keep is named in the refusal'() {
        given:
        nativeRule.doActPage = { -> authorForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        nativeRule.appButtonHandler = { String button -> }
        script.metaClass._nrWriteSettings = { Long ruleId, List rows ->
            rows.any { it.name == 'logmsg.1' } ? [success: false, attempted: ['logmsg.1'], rejected: ['logmsg.1']] : [success: true, rejected: []]
        }
        when:
        def result = script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'x']]])
        then:
        !result.success
        result.error == 'Rule Machine did not keep logmsg.1 as sent'
    }

    def 'invalid or unrevealed action input stops before actionDone with explicit native field error'() {
        given:
        List buttons = []
        nativeRule.doActPage = { -> authorForm([[name: 'numOp.1', type: 'enum', multiple: false, options: ['number', 'add number', 'variable']]]) }
        nativeRule.appButtonHandler = { String button -> buttons << button }
        when:
        def result = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getSetVariable', fields: [[name: fieldTemplate, type: 'enum', value: 'INVALID']]])
        then:
        !result.success && result.partial
        result.error.contains(fieldTemplate.replace('#', '1'))
        !settings.containsKey(fieldTemplate.replace('#', '1'))
        buttons == ['actionCancel']
        !nativeState.actions
        !nativeState.actionList
        where:
        fieldTemplate << ['numOp.#', 'unrevealed.#']
    }

    def 'invalid wait enum stops before native waitDone and action commit'() {
        given:
        configureWaitNative(true)
        when:
        def result = script._nmUpsertAction(42L, [type: 'delayActs', subtype: 'getWaitEvents', fields: [], events: [
                [capability: 'Switch', fields: [[name: 'tstate#', type: 'enum', value: 'INVALID']]]]])
        then:
        !result.success && result.partial
        result.error.contains('tstate-7')
        result.fieldErrors*.field == ['tstate-7']
        !settings.containsKey('tstate-7')
        nativeState.waitDone.get('.1').isEmpty()
        !nativeState.actions
    }
    def 'dependent enum is validated against freshly rendered choices before its value can persist'() {
        given:
        int renders = 0
        nativeRule.doActPage = { ->
            renders++
            authorForm([
                [name: 'numOp.1', type: 'enum', multiple: false, options: ['number', 'variable'], submitOnChange: true],
                [name: 'xVar3.1', type: 'enum', multiple: false,
                    options: settings.get('numOp.1')?.value == 'variable' ? ['Counter'] : ['staleChoice']]
            ])
        }
        List buttons = []
        nativeRule.appButtonHandler = { String button -> buttons << button }
        when:
        def result = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getSetVariable', fields: [
            [name: 'xVar3.#', type: 'enum', value: 'staleChoice'],
            [name: 'numOp.#', type: 'enum', value: 'variable']]])
        then:
        !result.success && result.partial
        result.error.contains('xVar3.1')
        settings.get('numOp.1').value == 'variable'
        !settings.containsKey('xVar3.1')
        buttons == ['actionCancel']
        renders == 5
        writes.findAll { it instanceof List }.collectMany { it }.every { it.value != 'staleChoice' }
    }

    def 'dependent fields progress through selector renders and batch ordinary fields together'() {
        given:
        int renders = 0
        nativeRule.doActPage = { ->
            renders++
            List descriptors = []
            if (!settings.containsKey('actType.1')) descriptors << [name: 'actType.1', type: 'enum', multiple: false, options: ['messageActs'], submitOnChange: true]
            else if (!settings.containsKey('actSubType.1')) descriptors << [name: 'actSubType.1', type: 'enum', multiple: false, options: ['getLogMsg'], submitOnChange: true]
            else descriptors.addAll([[name: 'logmsg.1', type: 'text', multiple: false], [name: 'description.1', type: 'text', multiple: false]])
            nativeForm(descriptors)
        }
        nativeRule.appButtonHandler = { String button ->
            if (button == 'actionDone') { nativeState.actions = ['1': [method: 'getLogMsg']]; nativeState.actionList = ['1'] }
        }
        when:
        def result = script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: [
            [name: 'description.#', type: 'text', value: 'second'], [name: 'logmsg.#', type: 'text', value: 'first']]])
        then:
        result.success
        writes.findAll { it instanceof List }*.size() == [1, 1, 2]
        writes.findAll { it instanceof List }.last()*.name == ['logmsg.1', 'description.1']
        renders == 5
    }

    def 'hidden unchanged selectors are preserved but changed hidden selectors stop without settings writes'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg']]
        nativeState.actionList = ['1']
        settings.put('actType.1', [type: 'enum', value: 'messageActs'])
        settings.put('actSubType.1', [type: 'enum', value: 'getLogMsg'])
        nativeRule.doActPage = { -> nativeForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        List buttons = []
        nativeRule.appButtonHandler = { String button -> buttons << button }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'modeActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'must not write']]])
        then:
        !result.success && !result.partial && result.rolledBack
        result.error.contains('actType.1')
        !writes.any { it instanceof List }
        !settings.containsKey('logmsg.1')
        settings.get('actType.1').value == 'messageActs'
        buttons == ['actionCancel']
    }

    def 'invalid exposed capability selector never reaches settings or native completion'() {
        given:
        List renders = []
        nativeRule.selectConditions = { Map params ->
            renders << nativeState.hasAll
            nativeForm([[name: 'rCapab_4', type: 'enum', multiple: false, options: ['Switch'], submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertCondition(42L, false, [capability: 'INVALID', fields: []])
        then:
        !result.success && result.partial
        result.fieldErrors*.field == ['rCapab_4']
        !settings.containsKey('rCapab_4')
        !writes.any { it instanceof List }
        renders == [false]
        nativeState.capabsfalse.keySet() == ['1', '2'] as Set
    }

    def "a rule's number input takes what its page box saves: any number, in range or not"() {
        when:
        def result = script._nmValidateInputs(nativeForm([[name: 'amount', type: type, multiple: false] + bounds]),
            [[name: 'amount', type: type, value: value]])
        then:
        result.success == accepted
        if (!accepted) assert result.error.contains('amount')
        where:
        type      | bounds                       | value | accepted
        'number'  | [:]                          | 1.5   | true
        'number'  | [range: '0..10']             | 11    | true
        'decimal' | [range: '*..2']              | 2.1   | true
        'number'  | [:]                          | ''    | true
        'number'  | [range: '0..10']             | 'ten' | false
        'decimal' | [:]                          | true  | false
    }

    def 'model device values must belong to native capability choices and respect excluded devices'() {
        given:
        List queries = []
        script.metaClass.hubInternalGet = { String path, Map query ->
            queries << [path: path, query: query]
            [[id: 7, label: 'Allowed'], [id: 8, label: 'Excluded']]
        }
        when:
        def result = script._nmValidateInputs(nativeForm([[name: 'device', type: 'capability.switch', multiple: false, ignoreDevices: ['8']]]),
            [[name: 'device', type: 'capability.switch', value: deviceId]])
        then:
        result.success == accepted
        queries == [[path: '/device/listJson', query: [capability: 'capability.switch']]]
        if (!accepted) assert result.error.contains('device')
        where:
        deviceId | accepted
        7        | true
        8        | false
        999      | false
    }

    def 'rejected new trigger cancels its draft without removing the successful batch prefix'() {
        given:
        nativeState.capabstrue = ['1': 'Successful prefix']
        settings.tCapab1 = [type: 'enum', value: 'Switch']
        Map originalSettings = [:] + settings
        List removed = []
        nativeRule.removeSetting = { String name -> removed << name; settings.remove(name) }
        nativeRule.appButtonHandler = { String button ->
            assert button == 'cancelCapab'
            nativeState.cancelCapab = true
        }
        nativeRule.selectTriggers = { ->
            nativeState.runtimeEvents = (nativeState.runtimeEvents ?: 0) + 1
            if (nativeState.cancelCapab) {
                nativeState.remove('cancelCapab')
                nativeState.remove('moreCond')
                nativeState.capabsTrueUnused = 'native-owned'
                nativeState.capabstrue.remove('4')
                settings.remove('tCapab4')
                nativeState.ndx = 5
                nativeState.capabDone = true
                return nativeForm([])
            }
            nativeState.capabstrue.put('4', [:])
            if (settings.containsKey('tCapab4')) {
                settings.generated4 = [type: 'number', value: '1']
                if (renderThrows) throw new IllegalStateException('native render refused')
                return nativeForm([[name: 'time4', type: 'time', multiple: false]])
            }
            nativeForm([[name: 'tCapab4', type: 'enum', multiple: false,
                         options: ['Certain Time (and optional date)'], submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertCondition(42L, true, [capability: 'Certain Time (and optional date)',
            fields: [[name: 'time#', type: 'enum', value: '17:30']]])
        then:
        !result.success && !result.partial && result.rolledBack
        result.error.contains(renderThrows ? 'native render refused' : 'time4')
        settings == originalSettings
        nativeState.capabstrue == ['1': 'Successful prefix']
        nativeState.ndx == 4
        !nativeState.containsKey('hasAll')
        !nativeState.containsKey('moreCond')
        !nativeState.containsKey('capabDone')
        nativeState.runtimeEvents == 3
        nativeState.capabsTrueUnused == 'native-owned'
        nativeState.keep == [unknown: true]
        removed.contains('generated4')
        where:
        renderThrows << [false, true]
    }

    def 'rejected existing trigger restores an earlier staged typed value and closes the editor'() {
        given:
        nativeState.capabstrue = ['2': 'Timer original', '3': 'Unrelated trigger']
        nativeState.time2 = 'old native derived time'
        settings.tCapab2 = [type: 'enum', value: 'Certain Time (and optional date)']
        settings.time2 = [type: 'time', value: '2026-10-20T17:30:00.000-0400']
        settings.unknown = [type: 'text', value: 'keep']
        Map originalSettings = [:] + settings
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.appButtonHandler = { String button -> nativeState.cancelCapab = true }
        nativeRule.selectTriggers = { ->
            if (nativeState.cancelCapab) {
                nativeState.remove('cancelCapab')
                nativeState.remove('editCond')
                nativeState.capabDone = true
                return nativeForm([])
            }
            nativeState.capabstrue.put('2', [:])
            nativeState.time2 = settings.time2.value
            nativeState.runtimeCounter = (nativeState.runtimeCounter ?: 0) + 1
            nativeForm([[name: 'time2', type: 'time', multiple: false, submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertCondition(42L, true, [id: '2', capability: 'Certain Time (and optional date)', fields: [
            [name: 'time#', type: 'time', value: '2026-10-20T18:30:00.000-0400'],
            [name: 'tstate#', type: 'enum', value: 'on']]])
        then:
        !result.success && !result.partial && result.rolledBack
        result.error.contains('tstate2')
        writes.findAll { it instanceof List }.collectMany { it }.any {
            it.name == 'time2' && it.value == '2026-10-20T18:30:00.000-0400'
        }
        settings == originalSettings
        nativeState.capabstrue == ['2': 'Timer original', '3': 'Unrelated trigger']
        nativeState.time2 == 'old native derived time'
        nativeState.runtimeCounter == 2
        !nativeState.containsKey('editCond')
        !nativeState.containsKey('moreCond')
        !nativeState.containsKey('hasAll')
        !nativeState.containsKey('capabDone')
    }

    def 'native cancellation that fails setting cleanup remains an explicit partial refusal'() {
        given:
        nativeState.capabstrue = [:]
        nativeRule.removeSetting = { String name -> null }
        nativeRule.appButtonHandler = { String button -> nativeState.cancelCapab = true }
        nativeRule.selectTriggers = { ->
            if (nativeState.cancelCapab) {
                nativeState.remove('cancelCapab')
                nativeState.capabstrue.remove('4')
                return nativeForm([])
            }
            nativeState.capabstrue.put('4', [:])
            nativeForm(settings.containsKey('tCapab4') ? [[name: 'time4', type: 'time', multiple: false]] :
                [[name: 'tCapab4', type: 'enum', multiple: false, options: ['Certain Time'], submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertCondition(42L, true, [capability: 'Certain Time', fields: [[name: 'time#', type: 'enum', value: '17:30']]])
        then:
        !result.success && result.partial && !result.rolledBack
        result.error.contains('time4')
        result.cleanupError.contains('could not be verified')
        result.verificationNeeded
        settings.containsKey('tCapab4')
        nativeState.capabstrue == [:]
    }


    def 'new action rejection restores selectors and compiler scratch while retaining earlier actions and runtime events'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', indent: '']]
        nativeState.actionList = ['1']
        nativeState.actNdx = 2
        nativeState.ruleNdx = 1
        nativeState.firstR = ['0': false, '9': false]
        nativeState.waitDone = ['.9': ['7': false]]
        settings.put('logmsg.1', [type: 'textarea', value: 'successful prefix'])
        Map originalSettings = [:] + settings
        nativeRule.removeSetting = { String name -> if (!ignoreRemoval) settings.remove(name) }
        List buttons = []
        nativeRule.appButtonHandler = { String name -> buttons << name; nativeState.actionCancel = true }
        nativeRule.doActPage = { ->
            if (nativeState.actionCancel) {
                nativeState.remove('actionCancel')
                nativeState.actionDone = true
                settings.remove('actType.2')
                nativeState.firstR.put('9', true)
                nativeState.waitDone.get('.9').put('7', true)
                nativeState.runtimeEvent = 'arrived during cancellation'
                return nativeForm([])
            }
            nativeState.capabsfalse.put('6', '')
            nativeState.ndx = 7
            settings.generated2 = [type: 'number', value: '1']
            if (settings.containsKey('actType.2')) {
                if (renderThrows) throw new IllegalStateException('native action render failed')
                return nativeForm([[name: 'actSubType.2', type: 'enum', multiple: false,
                                    options: ['getSetVariable'], submitOnChange: true]])
            }
            nativeForm([[name: 'actType.2', type: 'enum', multiple: false,
                         options: ['modeActs'], submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertAction(42L, [type: 'modeActs', subtype: 'getReturnValue', fields: []])
        then:
        !result.success
        result.partial == ignoreRemoval
        result.rolledBack == !ignoreRemoval
        result.error.contains(renderThrows ? 'native action render failed' : 'actSubType.2')
        buttons == ['actionCancel']
        nativeState.actions == ['1': [method: 'getLogMsg', indent: '']]
        nativeState.actionList == ['1']
        nativeState.capabsfalse == ['1': 'Switch A on', '2': 'Switch B off']
        nativeState.ndx == 4
        nativeState.actNdx == 2
        nativeState.ruleNdx == 1
        nativeState.eval == ['0': ['1']]
        nativeState.firstR == ['0': false, '9': true]
        nativeState.waitDone == ['.9': ['7': true]]
        nativeState.runtimeEvent == 'arrived during cancellation'
        !nativeState.containsKey('doActN')
        !nativeState.containsKey('actionDone')
        !nativeState.containsKey('actionCancel')
        if (ignoreRemoval) {
            assert settings.generated2.value == '1'
            assert result.cleanupError
        } else assert settings == originalSettings
        where:
        ignoreRemoval | renderThrows
        false         | false
        false         | true
        true          | false
    }

    def 'rejected existing action restores staged typed value and deep compiled row without restoring runtime state'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', indent: '', label: 'old']]
        nativeState.actionList = ['1']
        settings.put('actType.1', [type: 'enum', value: 'messageActs'])
        settings.put('actSubType.1', [type: 'enum', value: 'getLogMsg'])
        settings.put('logmsg.1', [type: 'text', value: 'old'])
        Map originalSettings = [:] + settings
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        List buttons = []
        nativeRule.appButtonHandler = { String name -> buttons << name; nativeState.actionCancel = true }
        nativeRule.doActPage = { ->
            nativeState.runtimeEvents = (nativeState.runtimeEvents ?: 0) + 1
            if (nativeState.actionCancel) {
                nativeState.remove('actionCancel')
                nativeState.actionDone = true
                return nativeForm([])
            }
            nativeState.actions.get('1').label = settings.get('logmsg.1').value
            nativeForm([[name: 'logmsg.1', type: 'text', multiple: false, submitOnChange: true]])
        }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'messageActs', subtype: 'getLogMsg', fields: [
            [name: 'logmsg.#', type: 'text', value: 'new'],
            [name: 'noSuchField.#', type: 'enum', value: 'on']]])
        then:
        !result.success && !result.partial && result.rolledBack
        result.error.contains('noSuchField.1')
        settings == originalSettings
        nativeState.actions == ['1': [method: 'getLogMsg', indent: '', label: 'old']]
        nativeState.actionList == ['1']
        nativeState.runtimeEvents == 3
        nativeState.keep == [unknown: true]
        !nativeState.containsKey('doActN')
        !nativeState.containsKey('actionDone')
        buttons == ['actionCancel']
    }


    def 'an edited action with empty native label rolls back its original target and recomputes native health'() {
        given:
        nativeState.actions = ['1': [method: 'getRuleActions', indent: '']]
        nativeState.actionList = ['1']
        nativeState.broken = false
        settings.put('actType.1', [type: 'enum', value: 'rulesActs'])
        settings.put('actSubType.1', [type: 'enum', value: 'getRuleActions'])
        settings.put('ruleAct.1', [type: 'enum', multiple: true, value: ['8']])
        Map original = [:] + settings
        int rowChecks = 0
        int pageValidations = 0
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        script.metaClass._nrWriteSettings = { Long id, List rows ->
            rows.each { setting -> settings.put(setting.name, [type: setting.type, multiple: true, value: setting.value]) }
            [success: true]
        }
        nativeRule.doActPage = { ->
            if (nativeState.actionCancel) nativeState.remove('actionCancel')
            nativeForm([[name: 'ruleAct.1', type: 'enum', multiple: true, options: ['8'], submitOnChange: true]])
        }
        nativeRule.appButtonHandler = { String name ->
            if (name == 'actionCancel') nativeState.actionCancel = true
        }
        // Rule Machine only ever raises the flag while labelling; it never clears it there.
        nativeRule.thisActionLabel = { Object actionId ->
            rowChecks++
            boolean empty = settings.get('ruleAct.1').value.isEmpty()
            if (empty && raisesFlag) nativeState.broken = true
            nativeState.nestedLabel = ['temporary label scope']
            nativeState.actLabelIndent = 'changed by label render'
            empty ? brokenLabel : 'Run Actions: target'
        }
        nativeRule.broken = { ->
            pageValidations++
            nativeState.broken = settings.get('ruleAct.1').value.isEmpty() || unhealthyAfterRestore
            nativeState.broken
        }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'rulesActs', subtype: 'getRuleActions',
            fields: [[name: 'ruleAct.#', type: 'enum', value: []]]])
        then:
        !result.success
        result.error.contains('label')
        result.partial == unhealthyAfterRestore
        result.rolledBack == !unhealthyAfterRestore
        settings == original
        nativeState.actionList == ['1']
        nativeState.actions.'1'.method == 'getRuleActions'
        nativeState.broken == unhealthyAfterRestore
        !nativeState.containsKey('nestedLabel')
        !nativeState.containsKey('actLabelIndent')
        rowChecks == 1
        pageValidations == 1
        if (unhealthyAfterRestore) assert result.cleanupError.contains('health was not restored')
        where:
        // Rule Machine's state flag decides, whatever the firmware's markup around the label; a simple conditional
        // action whose condition renders nothing draws only a Broken Condition status span and raises no flag.
        unhealthyAfterRestore | brokenLabel                                                                                 | raisesFlag
        false                 | "<span style='color:red'>**Broken Action**</span>"                                          | true
        true                  | "<span style='color:red'>**Broken Action**</span>"                                          | true
        false                 | "<span class='text-hubitat-danger'>**Broken Action**</span>"                                | true
        false                 | 'Run Actions: '                                                                             | true
        false                 | "IF (<span class='text-hubitat-danger'>**Broken Condition**</span>) Run Actions: target"    | false
        false                 | "IF (<span style='color:red'>**Broken Condition**</span>) Run Actions: target"              | false
    }

    def 'rejected dependent fields recover stale broken health through native validation rather than a state flag patch'() {
        given:
        nativeState.actions = ['1': [method: 'getLogMsg', indent: '']]
        nativeState.actionList = ['1']
        nativeState.broken = false
        settings.put('actType.1', [type: 'enum', value: 'messageActs'])
        settings.put('actSubType.1', [type: 'enum', value: 'getLogMsg'])
        settings.put('logmsg.1', [type: 'text', value: 'original'])
        Map original = [:] + settings
        int validations = 0
        nativeRule.removeSetting = { String name -> settings.remove(name) }
        nativeRule.appButtonHandler = { String name -> nativeState.actionCancel = true }
        nativeRule.doActPage = { ->
            if (nativeState.actionCancel) nativeState.remove('actionCancel')
            else nativeState.broken = true
            nativeForm([[name: 'logmsg.1', type: 'text', multiple: false, submitOnChange: true]])
        }
        nativeRule.broken = { ->
            validations++
            assert settings == original
            assert nativeState.broken == true
            nativeState.broken = false
            false
        }
        when:
        def result = script._nmUpsertAction(42L, [id: '1', type: 'messageActs', subtype: 'getLogMsg', fields: [
            [name: 'logmsg.#', type: 'text', value: 'staged'],
            [name: 'hidden.#', type: 'number', value: 40]]])
        then:
        !result.success && !result.partial && result.rolledBack
        result.error.contains('hidden.1')
        settings == original
        !nativeState.broken
        validations == 1
        !writes.any { it instanceof Map && it.containsKey('broken') }
    }

    def 'cleanup health uses fresh native readback even when the wrapper state snapshot remains stale'() {
        given:
        nativeState.broken = true
        List validations = []
        nativeRule.actionLabelText = { -> validations << 'labels'; 'Original valid action' }
        nativeRule.broken = { -> validations << 'broken'; false }
        script.metaClass.hubInternalGet = { String path ->
            assert path == '/app/ruleBuilderJson/42'
            validations << 'readback'
            [broken: false]
        }
        when:
        script._nmRefreshHealth(42L, [broken: false])
        then:
        validations == ['labels', 'broken', 'readback']
        nativeState.broken
        writes.empty
    }

    def 'successful row label validation preserves formatting context and avoids a complete native page render'() {
        given: 'a rule that may already be broken elsewhere; the label check clears the flag for this row and restores it'
        if (brokenBefore != null) nativeState.broken = brokenBefore
        List flagAtLabel = []
        List stack = ['existing block']
        nativeState.nestedLabel = stack
        nativeState.actLabelIndent = '\t'
        nativeState.inIf = true
        nativeRule.doActPage = { -> authorForm([[name: 'logmsg.1', type: 'text', multiple: false]]) }
        nativeRule.appButtonHandler = { String name ->
            nativeState.actions = ['1': [method: 'getLogMsg']]
            nativeState.actionList = ['1']
        }
        nativeRule.thisActionLabel = { Object actionId ->
            flagAtLabel << nativeState.broken
            nativeState.nestedLabel.pop()
            nativeState.inIf = false
            nativeState.actLabelIndent = ''
            'Log: valid'
        }
        nativeRule.selectActions = { Map params -> assert false: 'No complete page render should be needed for a valid row' }
        nativeRule.broken = { -> assert false: 'No whole-rule validation should be needed for a valid row' }
        nativeRule.actionLabelText = { -> assert false: 'Only the edited row should be rendered on success' }
        when:
        def result = script._nmUpsertAction(42L, [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'text', value: 'valid']]])
        then:
        result.success
        flagAtLabel == [false]
        nativeState.broken == brokenBefore
        nativeState.containsKey('broken') == (brokenBefore != null)
        nativeState.nestedLabel == ['existing block']
        nativeState.actLabelIndent == '\t'
        nativeState.inIf
        where:
        brokenBefore << [null, false, true]
    }


}
