library(name: "McpNativeDocumentsLib", namespace: "mcp", author: "kingpanther13", description: "Native Rule Machine document tools.")

@groovy.transform.Field static final List ND_EXPRESSION_SUBTYPES = ['getIfThen', 'getElseIf', 'getWhile', 'getUntil', 'getWaitRule']
@groovy.transform.Field static final Map ND_TERMINATOR_METHODS = [endIf: 'getEndIf', 'else': 'getElse', endRep: 'getEndRepeat']
@groovy.transform.Field static final Map ND_CHANGE_KEYS = [condition: ['id', 'capability', 'fields'], trigger: ['id', 'capability', 'fields'],
    action: ['id', 'type', 'subtype', 'fields', 'expression', 'events', 'condition'], expression: ['id', 'tokens'],
    variable: ['operation', 'name', 'type', 'value'], required: ['tokens'], delete: ['part', 'id'], order: ['ids'], terminator: ['subtype']]

private Long _ndId(Object id) {
    Integer exact = _exactIntId(id)
    if (exact == null) throw new IllegalArgumentException("A positive native application ID is required, got: ${_idShown(id)}.".toString())
    exact as Long
}

private Object _ndJson(Object value) {
    value instanceof Map || value instanceof List ? value : new groovy.json.JsonSlurper().parseText(value?.toString() ?: '{}')
}

private Object _ndRuleHealth(Long id) { _ndJson(hubInternalGet("/app/ruleBuilderJson/${id}")) }

// A never-written lifecycle flag is false; one stored in any other form than a flag is malformed (null).
private Boolean _ndNativeFlag(Map health, String name) {
    if (!health.containsKey(name)) return false
    _appStateFlag(health.get(name))
}

// out, when given, receives the lock-code parameters (lock) the settings name. ruleMachine: a Rule Machine rule's settings.
private List _ndSettings(Long id, Map out = null, boolean ruleMachine = false) {
    def response = _ndJson(hubInternalGet("/installedapp/settings/${id}"))
    if (!(response instanceof Map) || !(response.settings instanceof List)) throw new IllegalStateException('Native settings are unavailable')
    if (response.settings.any { !(it instanceof Map) || !(it.name instanceof String) }) throw new IllegalStateException('Unexpected native setting row')
    // A lock-code action's parameters, the PIN among them, are masked like a credential, and an HTTP URL's secret query
    // parameters within their values.
    Map lock = _ruleLockParams(response.settings.collectEntries { [(it.name): it.value] })
    if (out != null) out.lock = lock
    response.settings.collect { row ->
        boolean secret = _redactsCredentials() && (row.type == 'password' || _appConfigIsSecretSetting(row.name, row.type, row.value, ruleMachine) || row.name in lock.names)
        def setting = [name: row.name, type: row.type, multiple: row.multiple, value: secret ? null : _ruleSecretsMasked(row.value, lock), deviceIds: row.deviceList instanceof Map ? row.deviceList.keySet().collect { it.toString() }.sort() : null]
        // A {name, value} row: the token pass keys on map keys, so it never sees a setting named accessToken. The
        // result-wide token pass would mask an access_token= in a string value's URL only after this comparison, leaving
        // the row unmarked, so it is masked here first.
        if (!secret && _redactsAccessTokens() && row.name ==~ /(?i)access_?token/ && row.value instanceof CharSequence) setting.value = _accessTokenRedactedMarker()
        else if (!secret && _redactsAccessTokens() && setting.value instanceof CharSequence) setting.value = _redactAccessTokens(setting.value)
        // A value hidden or carrying a marker (an HTTP action URL with its secret masked) must not be written back.
        if (secret || setting.value != row.value) setting.redacted = true
        setting
    }
}

// The expressions the rule uses that are missing or left half built.
private List _ndExpressionIssues(Map nativeState, boolean requiredEnabled) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    Closure check = {
        def actions = nativeState.actions instanceof Map ? nativeState.actions : [:]
        def order = nativeState.actionList instanceof List ? nativeState.actionList : []
        def conditions = nativeState.capabsfalse instanceof Map ? nativeState.capabsfalse : [:]
        def expressions = nativeState.eval instanceof Map ? nativeState.eval : [:]
        def expressionIds = []
        def issues = []
        order.each { id ->
            def action = _nmEntry(actions, id.toString())
            if (action instanceof Map && action.rule != null) expressionIds << action.rule.toString()
        }
        // Switched on but empty (no entry, or the [] that opening its page leaves), Rule Machine runs the rule as if it had none.
        if (requiredEnabled && _nmEntry(expressions, '0')) expressionIds << '0'
        expressionIds.unique().each { id ->
            def tokens = _nmEntry(expressions, id)
            try {
                if (!(tokens instanceof List)) throw new IllegalArgumentException('Missing native expression')
                _nmTokens(tokens, conditions)
            } catch (Exception failure) { issues << "Native expression ${id}: ${failure.message}".toString() }
        }
        issues
    }
    check()
}

private List _ndPageIssues(Object node) {
    def issues = []
    if (node instanceof List) node.each { child -> issues.addAll(_ndPageIssues(child)) }
    else if (node instanceof Map) {
        // A broken row is read from the rule's state (_ndRuleHealth), not from the rendered page.
        if (node.error || node.errors) issues << 'Native editor returned an error'
        ['sections', 'body', 'children'].each { key -> if (node.get(key) != null) issues.addAll(_ndPageIssues(node.get(key))) }
    }
    issues
}

private Map _ndRender(Long id, String page) {
    def rendered = _nrPage(id, page).result
    if (!(rendered instanceof Map) || rendered.name != page || !(rendered.sections instanceof List) || rendered.sections.isEmpty()) throw new IllegalStateException('Native editor page is unavailable or unexpected')
    def issues = _ndPageIssues(rendered)
    if (issues) throw new IllegalStateException(issues.join('; '))
    rendered
}

// The document read's section, cursor and limit arguments, checked before anything is read.
private Map _ndDocumentArgs(Map args, List allowed, String toolName) {
    def sections = args.sections == null ? allowed : args.sections
    String guide = "See hub_get_tool_guide(section='${toolName == 'hub_get_rule' ? 'builtin_app_tools_rules' : 'set_rule_reference'}')."
    if (!(sections instanceof List) || sections.any { !(it in allowed) }) {
        def bad = sections instanceof List ? sections.findAll { !(it in allowed) } : sections
        throw new IllegalArgumentException("${sections instanceof List ? 'Unknown section' : 'sections must be a list of names, not'} ${groovy.json.JsonOutput.toJson(bad)}; ${toolName} sections are ${allowed.join(', ')}. ${guide}".toString())
    }
    boolean paged = args.containsKey('cursor') || args.containsKey('limit')
    if (paged && sections.size() != 1) throw new IllegalArgumentException("Paged reads require exactly one section, got ${groovy.json.JsonOutput.toJson(sections)}. ${guide}".toString())
    def cursor = args.containsKey('cursor') ? args.cursor : ''
    def limit = args.containsKey('limit') ? args.limit : 50
    if (paged && (!(cursor instanceof String) || !(limit instanceof Number) || !limit.toString().isLong() || limit < 1 || limit > 100))
        throw new IllegalArgumentException("Read cursor must be a string and limit an integer from 1 to 100, got cursor ${groovy.json.JsonOutput.toJson(cursor)} and limit ${groovy.json.JsonOutput.toJson(limit)}. ${guide}".toString())
    if (paged) _parseListCursor(cursor, Integer.MAX_VALUE, toolName)
    [sections: sections, paged: paged, cursor: cursor, limit: limit]
}

// A rule's local variables as name/type/value rows, credential-named values hidden.
private List _ndLocalVariables(Long id) {
    def all = _nrHandle(id).getAllLocalVars()
    // A rule with no locals answers an empty map, so a null is a failed read, not an empty list.
    if (all == null) throw new IllegalStateException("Rule ${id}'s local variables could not be read")
    if (!(all instanceof Map)) throw new IllegalStateException("Rule ${id} returned its local variables in an unexpected shape")
    all.collect { name, row -> _rmPublicLocalVariable(name?.toString(), row instanceof Map ? [type: row.type?.toString(), value: row.value] : [value: row]) }.sort { it.name }
}

// localVariables:true is hub_get_rule's read: the local variables ride as their own list instead of the variables
// section, and page as a section of their own. Health comes first and always returns; a read that would pass the
// response cap keeps the parts that fit whole, pages the first that does not, and lists the others that do not fit
// in omittedSections.
// health: the health a caller already holds (a write's read-back, whose own checks stand for it); false leaves it out.
// lock: the rule's lock-code parameters when already known, for a read-back that reads no health; null means unknown.
Map toolGetRuleDocument(Map args, Object health = null, Map lock = null) {
    Long id = _ndId(args.ruleId)
    boolean withLocals = args.localVariables == true
    String toolName = withLocals ? 'hub_get_rule' : 'hub_set_rule'
    List allowed = withLocals ? ['actions', 'conditions', 'triggers', 'expressions', 'settings', 'localVariables'] : ['actions', 'conditions', 'triggers', 'expressions', 'variables', 'settings']
    Map read = _ndDocumentArgs(args, allowed, toolName)
    List sections = read.sections
    def cursor = read.cursor
    def limit = read.limit
    _nrHandle(id)
    // The health check's status read carries the settings, so it also yields the lock-code parameters (marked.lock).
    Map marked = [:]
    try {
        def document = health == false ? [ruleId: id] : [health: health ?: _rmCheckRuleHealth(id as Integer, marked), ruleId: id]
        // Only these sections come from native state, so a read of health, settings or the locals alone never reads it.
        Map nativeState = sections.any { it in ['actions', 'conditions', 'triggers', 'expressions'] } ? _nrState(id) : null
        // hub_get_rule returns the locals with every read except a page of another section.
        String key = withLocals ? 'localVariables' : 'variables'
        boolean readLocals = withLocals ? !(read.paged && sections[0] != key) : key in sections
        if (readLocals) {
            // The health is already read, so a failed locals read is reported beside it rather than losing it.
            try {
                List locals = _ndLocalVariables(id)
                document.put(key, withLocals ? locals : locals.collectEntries { row -> [(row.name): row.findAll { k, v -> k != 'name' }] })
            } catch (Exception localsFailure) {
                mcpLog('warn', 'rm-native', "${toolName}: rule ${id}'s local variables could not be read (${localsFailure.message})")
                document.put(key, null)
                document.localVariablesError = (localsFailure.message ?: localsFailure.toString()).toString()
                // A page of the locals that did not come back must not read as their end.
                if (read.paged && sections[0] == key) return [success: false, health: document.health, ruleId: id, localVariablesError: document.localVariablesError, cursor: cursor,
                    error: "Rule ${id}'s local variables could not be read: ${document.localVariablesError}".toString(),
                    note: "Nothing was read past this point; retry with the same cursor. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
            }
        }
        // Each line carries Rule Machine's current text, not the stored one; an action's stored label is left out of its
        // value, so stale text is never returned. In a closure for the constant-pool limit.
        Closure body = { wrapped ->
            def handle = _nrHandle(id)
            if ('actions' in sections) document.actions = (nativeState.actionList instanceof List ? nativeState.actionList : []).collect { actionId ->
                def entry = nativeState.actions instanceof Map ? _nmEntry(nativeState.actions, actionId.toString()) : null
                String label = _nmLineText(handle, 'action', actionId.toString())
                [id: actionId.toString()] + (label == null ? [:] : [label: label]) + [value: entry instanceof Map ? entry.findAll { name, value -> name != 'label' } : entry]
            }
            [conditions: ['condition', nativeState?.capabsfalse], triggers: ['trigger', nativeState?.capabstrue]].each { section, source ->
                if (section in sections) document.put(section, (source[1] instanceof Map ? source[1] : [:]).collectEntries { line, text -> [(line): _nmLineText(handle, source[0], line.toString())] })
            }
            if ('expressions' in sections) document.expressions = nativeState.eval instanceof Map ? nativeState.eval : [:]
        }
        body.call(null)
        Map settingsRead = [:]
        if ('settings' in sections) {
            // A requested section that did not come back is a failed read, as on the Basic Rule path; the health stays.
            try { document.settings = _ndSettings(id, settingsRead, true) }
            catch (Exception settingsFailure) {
                String why = (settingsFailure.message ?: settingsFailure.toString()).toString()
                return [success: false, health: document.health, ruleId: id, settings: null, settingsError: why, error: "Rule ${id} could not be read: ${why}".toString(),
                    note: "The read does not open the rule's page or change its configuration, so retrying once is safe. If it fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules')."]
            }
        }
        _ndMaskRows(document, lock ?: marked.lock ?: settingsRead.lock)
        // Match the tools/call JSON-within-text envelope; reserve 1 KiB for its actual request ID and response metadata.
        int budget = _responseSizeLimitBytes() - 1024
        String section = read.paged ? sections[0] : null
        // Held in locals: a compound condition makes Groovy 2.4 compile the whole if statement twice.
        boolean overCap = !read.paged && _toolResultEnvelopeBytes(document) > budget
        Map parts = [:]
        if (overCap) {
            // Put back each part that still fits, in order; the first that does not is paged below.
            for (part in new ArrayList(document.keySet())) {
                def value = document.get(part)
                boolean listed = value instanceof Collection || value instanceof Map
                if (listed && part != 'health') parts.put(part, document.remove(part))
            }
            List omitted = []
            for (part in parts.keySet()) {
                document.put(part, parts.get(part))
                if (_toolResultEnvelopeBytes(document) > budget) { document.remove(part); omitted << part }
            }
            // No part is left over only when there is none, so the health alone is over the cap: the size guard answers.
            if (omitted) {
                section = omitted.remove(0)
                document.put(section, parts.get(section))
                document.pagedSection = section
                document.omittedSections = omitted
                document.note = 'The whole rule does not fit in one response: read on with the same tool, naming only pagedSection in sections and passing nextCursor as cursor, then each of omittedSections from cursor "".'
            }
        }
        // A section whose read failed (the locals) is reported by its error, so there is nothing to page.
        boolean paging = section != null && document.get(section) != null
        if (!paging) return document
        // The page is cut inside a closure, whose class carries its call sites: the server class sits at the JVM's
        // constant-pool limit.
        Closure cut = { unused ->
            def complete = document.get(section)
            List rows = complete instanceof Map ? complete.entrySet().toList().sort { a, b -> a.key.toString() <=> b.key.toString() } :
                (section == 'settings' ? complete.sort { a, b -> a.name <=> b.name } : complete)
            int total = rows.size()
            int start = _parseListCursor(cursor, total, toolName)
            int end = Math.min(start + limit.toInteger(), total)
            // Line text can carry live device values, so the revision hashes the stored rows: adding, removing or reordering
            // a line changes it, a device event or rename does not.
            def stored = section == 'actions' ? complete.collect { row -> row.findAll { name, value -> name != 'label' } } :
                section in ['conditions', 'triggers'] ? _ruleSecretsMasked(nativeState.get(section == 'triggers' ? 'capabstrue' : 'capabsfalse') ?: [:], [names: [], codes: []]) : complete
            document.page = [offset: start, limit: limit, total: total,
                revision: _mrtrSha256(groovy.json.JsonOutput.toJson(_mrtrCanonicalArgs(stored)))]
            while (true) {
                List selected = rows.subList(start, end)
                document.put(section, complete instanceof Map ? selected.collectEntries { entry -> [(entry.key): entry.value] } : selected)
                document.nextCursor = end < total ? end.toString() : null
                if (_toolResultEnvelopeBytes(document) <= budget) break
                if (end - start > 1) { end = start + (end - start).intdiv(2); continue }
                // One row does not fit beside the parts kept whole: leave them out one at a time, in order, and try again.
                def kept = parts.keySet().find { it != section && document.containsKey(it) }
                // A row too large to send beside the health alone: the read fails, but the health still comes back.
                if (kept == null) return [success: false, health: document.health, ruleId: id, section: section,
                    error: 'A native document row or its health exceeds the response size limit; it cannot be returned without truncation',
                    note: "Nothing was cut. Read the other sections one at a time; the rule's page in the Hubitat UI shows this row."]
                document.remove(kept)
                document.omittedSections = document.omittedSections + [kept]
            }
            document
        }
        cut.call(null)
    } catch (IllegalArgumentException refused) {
        throw refused
    } catch (Exception failure) {
        Map masked = _nfFailureLogged(id, "${toolName} read failed for rule ${id}".toString(), failure, lock ?: marked.lock, true, true)
        [success: false, ruleId: id, error: "Rule ${id} could not be read: ${masked.error ?: failure.class.name}".toString(),
         note: "The read does not open the rule's page or change its configuration, so retrying once is safe. If it fails again, check that the hub answers with hub_get_info. See hub_get_tool_guide(section='builtin_app_tools_rules').${masked.unchecked ? ' ' + masked.unchecked : ''}".toString()]
    }
}

private List _ndChanges(Object changes, boolean allowEmpty = false) {
    if (!(changes instanceof List) || (!allowEmpty && changes.isEmpty()) || changes.size() > 100) throw new IllegalArgumentException(allowEmpty ? 'changes must contain between 0 and 100 changes' : 'changes must contain between 1 and 100 changes')
    changes.eachWithIndex { change, index ->
        // Every check here depends only on the arguments: a refusal names its row and fires before any write.
        try { _ndValidateChange(change) }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("changes[${index}]: ${failure.message}".toString()) }
    }
    changes
}

// The typed field rows of one native row: valid native settings whose names carry the row's #
// placeholder, none repeated once it is filled in, and none naming the row's own selector inputs.
private void _ndValidateFields(Object fields, List selectors, String selectorMessage) {
    if (!(fields instanceof List)) throw new IllegalArgumentException('Native typed fields are required')
    fields.each { row ->
        if (!(row instanceof Map) || !(row.name instanceof String) || !row.name.contains('#')) throw new IllegalArgumentException('Invalid native typed field: its name must contain #')
        _nrCheckSettingRow(row)
        _nrValidateScalar(row, row.value)
    }
    List names = fields.collect { it.name.replace('#', '1') }
    if (names.unique(false).size() != names.size()) throw new IllegalArgumentException('Native inputs must not be repeated')
    if (names.any { it in selectors }) throw new IllegalArgumentException(selectorMessage)
}

private void _ndValidateChange(Object change) {
    // The checks run in a closure, whose class carries their call sites: the server class sits at the JVM's constant-pool limit.
    Closure checks = { wrapped ->
        if (!(change instanceof Map) || change.keySet().any { !(it in ['part', 'value']) } || !(change.value instanceof Map)) throw new IllegalArgumentException('Each change requires part and value')
        def value = change.value
        if (!ND_CHANGE_KEYS.containsKey(change.part) || value.keySet().any { !(it in ND_CHANGE_KEYS.get(change.part)) }) throw new IllegalArgumentException('Unknown change part or field')
        // Rule Machine keys its rows by the plain number, so 07, -0 or +7 would not name row 7 or 0: an expression upsert
        // would add a new row, and a condition or action edit would report its row missing.
        if (value.containsKey('id') && (!_nmCanonicalId(value.id) || value.id.toString().toInteger() < (change.part == 'expression' ? 0 : 1))) throw new IllegalArgumentException("Invalid native row ID ${groovy.json.JsonOutput.toJson(value.id)}: send the row's id as a plain number such as 3, with no sign or leading zero".toString())
        if (change.part in ['condition', 'trigger']) {
            if (!(value.capability instanceof String) || !value.capability.trim()) throw new IllegalArgumentException('Native capability is required')
            _ndValidateFields(value.get('fields'), ['tCapab1', 'rCapab_1'], 'Capability selector must not be repeated in fields')
        }
        if (change.part == 'action') {
            if (!(value.type instanceof String) || !value.type.trim() || !(value.subtype instanceof String) || !value.subtype.trim() || (value.subtype.toLowerCase().contains('wait') && !(value.subtype in ['getWaitEvents', 'getWaitRule']))) throw new IllegalArgumentException('A supported native action type and subtype are required')
            _ndValidateFields(value.get('fields'), ['actType.1', 'actSubType.1'], 'Action selectors must not be repeated')
            if (value.containsKey('expression') && (!(value.expression instanceof List) || !value.expression || !(value.subtype in ND_EXPRESSION_SUBTYPES))) throw new IllegalArgumentException("Invalid action expression: send the token list itself, such as expression:[\"2\",\"AND\",\"3\"], on ${ND_EXPRESSION_SUBTYPES.join(', ')} only".toString())
            if (!value.containsKey('id') && value.subtype in ND_EXPRESSION_SUBTYPES && !value.containsKey('expression')) throw new IllegalArgumentException('New expression actions require expression tokens')
            if (value.containsKey('condition')) {
                _nmId(value.condition)
                if (value.containsKey('expression')) throw new IllegalArgumentException('An action takes a simple condition or an expression, not both')
            }
            if (value.subtype == 'getWaitEvents') {
                if (!(value.events instanceof List) || !value.events || value.events.size() > 16) throw new IllegalArgumentException('Wait events require between 1 and 16 events')
                value.events.eachWithIndex { event, index ->
                    try {
                        if (!(event instanceof Map) || event.keySet().any { !(it in ['capability', 'fields']) } || !(event.capability instanceof String) || !event.capability.trim()) throw new IllegalArgumentException('Wait events require a capability and typed fields')
                        _ndValidateFields(event.get('fields'), ['tCapab1'], 'Wait fields must not repeat selectors or native inputs')
                    } catch (IllegalArgumentException failure) { throw new IllegalArgumentException("events[${index}]: ${failure.message}".toString()) }
                }
            } else if (value.containsKey('events')) throw new IllegalArgumentException('Only wait-event actions accept events')
        }
        if (change.part == 'expression' && (!value.containsKey('id') || !(value.tokens instanceof List) || !value.tokens)) throw new IllegalArgumentException('Expression ID and tokens are required')
        // Expression 0 is the Required Expression, whose conditions Rule Machine also keeps in predCapabs; only a required
        // change rebinds them, so an expression change there would leave the two disagreeing.
        if (change.part == 'expression' && value.id.toString().toInteger() == 0) throw new IllegalArgumentException("Expression 0 is the Required Expression: change it with {part:'required', value:{tokens}}, which also updates the conditions it uses")
        if (change.part == 'delete' && (!(value.part in ['action', 'condition', 'trigger']) || !value.containsKey('id'))) throw new IllegalArgumentException('Deletion requires a native collection and ID')
        if (change.part == 'order') {
            if (!(value.ids instanceof List) || value.ids.any { !_nmCanonicalId(it) || it.toString().toInteger() <= 0 } || value.ids.collect { it.toString() }.unique(false).size() != value.ids.size()) throw new IllegalArgumentException('Ordering requires unique positive native action IDs, each a plain number with no sign or leading zero')
        }
        if (change.part == 'required' && (!(value.tokens instanceof List) || !value.tokens)) throw new IllegalArgumentException('Required expression tokens are required')
        if (change.part == 'terminator' && !(value.subtype in ND_TERMINATOR_METHODS.keySet())) throw new IllegalArgumentException('Unsupported terminator')
        def tokens = change.part in ['expression', 'required'] ? value.tokens : (change.part == 'action' ? value.expression : null)
        if (tokens instanceof List) {
            def operands = [:]
            tokens.each { token -> if (token != null && token.toString().isInteger() && token.toString().toInteger() > 0) operands.put(token.toString(), 'condition') }
            _nmTokens(tokens, operands)
        }
        if (change.part == 'variable') {
            // Rule Machine decides which names it takes: a create reads the stored name back, set and delete check the rule lists it.
            if (!(value.operation in ['create', 'set', 'delete']) || !(value.name instanceof String) || !value.name || value.name != value.name.trim()) throw new IllegalArgumentException('Invalid native variable change')
            if (value.operation in ['create', 'set'] && !value.containsKey('value')) throw new IllegalArgumentException('Variable value is required')
            // The stored type governs set and delete; a type there would be silently ignored.
            if (value.operation != 'create' && value.containsKey('type')) throw new IllegalArgumentException('Variable type is accepted only when creating a local variable')
            // Before the type check, so a masked value is refused for what it is.
            if (_isRedactionMarker(value.value)) throw new IllegalArgumentException("Local variable ${value.name}'s value contains a redaction marker from a masked read, not its real value; send the real value, or leave the variable out of the changes to keep the stored one".toString())
            if (value.operation == 'create') _nmLocalValue(value.type?.toString(), value.value)
        }
        // A read masks a secret inside a value (an HTTP action URL's apikey=), and writing that value back would store the marker.
        List rows = (value.get('fields') instanceof List ? value.get('fields') : []) + (value.events instanceof List ? value.events.collectMany { event -> event instanceof Map && event.get('fields') instanceof List ? event.get('fields') : [] } : [])
        def masked = rows.find { row -> row instanceof Map && _isRedactionMarker(row.value) }
        if (masked != null) throw new IllegalArgumentException("Field ${masked.name} contains a redaction marker from a masked read, not its real value; send the real value, or omit the field to keep the stored one".toString())
    }
    checks.call(null)
}

// Whether a batch may name this row of one native collection: true for an existing row, false when
// the id may name a row the batch appended (its id is assigned only by the write), and a refusal
// with `missing` for an id the batch already deleted or that never existed.
private boolean _ndKnownRow(Map rows, String rowId, String missing) {
    if (rowId in rows.deleted) throw new IllegalArgumentException(missing)
    if (rowId in rows.ids) return true
    if (rowId in rows.predicted) return false
    throw new IllegalArgumentException(missing)
}

// Rule Machine gives a new trigger or condition the rule's ndx and a new action or terminator its
// actNdx, then advances that counter; a new rule starts both at 1. The batch may name the row by it.
// A Button Rule's own trigger is row 1 without advancing ndx, and its first condition is 1 too (live), so only rows of
// the same kind can hold the id.
private String _ndPredictAppend(Map rows, Map counters, String part) {
    String family = part == 'action' ? 'action' : 'condition'
    Set taken = rows.get(part).ids
    int next = _ndCounter(counters.get(family), !taken.isEmpty())
    counters.put(family, next + 1)
    String predicted = next.toString()
    if (predicted in taken) throw new IllegalArgumentException("Rule Machine's next ${family} id ${predicted} is already in use; read the rule again before appending")
    rows.get(part).predicted << predicted
    rows.get(part).added++
    predicted
}

// hasRows: the rule has rows of the kind being added, so it must carry the counter. A new Button Rule has a trigger and
// no counter, and its first condition is 1.
private int _ndCounter(Object value, boolean hasRows) {
    if (value != null && value.toString().isInteger() && value.toString().toInteger() > 0) return value.toString().toInteger()
    if (hasRows) throw new IllegalArgumentException("The rule's row counter is unreadable; read the rule again before appending")
    return 1
}

// Rule Machine draws no label for a Button Rule's own trigger. Deleting that row leaves the rule deaf to its button, and
// the rule's pages offer no Required Expression: one written anyway fails its check, yet from the next update on it
// holds the rule back while false, with no page to see or clear it on (both live). So neither is written.
private void _ndButtonRuleChange(String part, Map value, Map triggers, Map counters) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    String refusal = { wrapped ->
        if (part == 'required') return 'A Button Rule has no Required Expression; put its actions inside an IF action instead'
        if (part != 'trigger' && value.part != 'trigger') return null
        String row = value.id?.toString()
        if (row != null) return triggers.containsKey(row) && !triggers.get(row)?.toString()?.trim() ? "Trigger ${row} is this Button Rule's own button and cannot be edited or deleted; delete the rule with hub_delete_native_app, or create one for another button or event with hub_set_native_app".toString() : null
        (counters.condition ?: 1).toString() == '1' && triggers.containsKey('1') ? "A new Button Rule's own button holds the next trigger id, 1; add a condition first, which moves the next id on" : null
    }.call(null)
    if (refusal) throw new IllegalArgumentException(refusal)
}

private void _ndDropRow(Map rows, String rowId, String missing) {
    if (_ndKnownRow(rows, rowId, missing)) rows.ids.remove(rowId)
    else { rows.predicted.remove(rowId); rows.added-- }
    rows.deleted << rowId
}

// Whether a change closes or continues a block. Until is an action to Rule Machine; an edit of one adds no row.
private boolean _ndCloser(Map change) {
    change.part == 'terminator' || (change.part == 'action' && change.value.subtype == 'getUntil' && !change.value.containsKey('id'))
}

// marked: _rmMarkedRows as the update's health check read it (the conditions in use, and those whose device is gone).
private void _ndPreflight(Long id, List changes, Map marked = null) {
    List inUse = marked?.inUse
    // A condition the batch gives a device again stops counting as gone for its later changes; the update checks it
    // right after that write and stops the batch there if the repair did not take.
    List emptied = (marked?.emptied ?: []).collect { it.toString() }
    Map before = id == null ? [:] : _nrState(id)
    Map conditions = before.capabsfalse instanceof Map ? [:] + before.capabsfalse : [:]
    Map triggers = before.capabstrue instanceof Map ? [:] + before.capabstrue : [:]
    Map expressions = before.eval instanceof Map ? before.eval.collectEntries { key, value -> [(key.toString()): value] } : [:]
    List actionOrder = before.actionList instanceof List ? before.actionList.collect { it.toString() } : []
    Map projectedActions = before.actions instanceof Map ? before.actions.collectEntries { key, value -> [(key.toString()): value] } : [:]
    List projectedOrder = new ArrayList(actionOrder)
    Map rows = [action: [ids: (actionOrder + projectedActions.keySet()) as Set, added: 0, deleted: [] as Set, predicted: [] as Set],
                condition: [ids: conditions.keySet().collect { it.toString() } as Set, added: 0, deleted: [] as Set, predicted: [] as Set],
                trigger: [ids: triggers.keySet().collect { it.toString() } as Set, added: 0, deleted: [] as Set, predicted: [] as Set]]
    // Read when the batch first appends to a family, so a counter it never uses cannot refuse it.
    Map counters = [condition: before.ndx, action: before.actNdx]
    // A rule's first Required Expression advances ndx by one (live); later ones leave it.
    boolean hasRequired = expressions.get('0') instanceof List && !expressions.get('0').isEmpty()
    boolean appendedActions = false
    boolean buttonRule = id != null && _nrRulePages(id).primary == 'selectActions'
    Map locals = id == null ? [:] : null
    // For a batch that deletes a condition: the references the batch projects (its actions' conditions and expressions,
    // the Required Expression while it is on, ticked Conditional Triggers), and the ones its earlier changes removed.
    boolean deletes = changes.any { it.part == 'delete' && it.value?.part == 'condition' }
    Map condTrigs = null
    boolean requiredOn = false
    Set freed = [] as Set
    Closure references = { unused ->
        List names = requiredOn && expressions.get('0') instanceof List ? expressions.get('0')*.toString() : []
        projectedOrder.each { actionId ->
            def action = projectedActions.get(actionId)
            def tokens = action instanceof Map ? (action.containsKey('tokens') ? action.tokens : expressions.get(action.rule?.toString())) : null
            if (action instanceof Map && action.cond != null) names << action.cond.toString()
            if (tokens instanceof List) names.addAll(tokens*.toString())
        }
        names + condTrigs.values().findAll { it.ticked && it.cond != null }*.cond
    }
    changes.eachWithIndex { change, index ->
        try {
            Map value = change.value
            if (buttonRule) _ndButtonRuleChange(change.part, value, triggers, counters)
            if (deletes && condTrigs == null) {
                condTrigs = [:]
                Map inventory = id == null ? [:] : _nmSettingsInventory(id)
                triggers.keySet().each { trigger -> condTrigs.put(trigger.toString(), [ticked: inventory.get('isCondTrig.' + trigger)?.value?.toString() == 'true', cond: inventory.get('condTrig.' + trigger)?.value?.toString()]) }
                requiredOn = id != null && _nrHandle(id).getSetting('useST') == true
            }
            List was = deletes ? references(null) : []
            if (change.part in ['condition', 'trigger'] && value.containsKey('id')) _ndKnownRow(rows.get(change.part), value.id.toString(), 'Native row does not exist')
            if (change.part == 'action' && value.containsKey('id')) {
                boolean stored = _ndKnownRow(rows.action, value.id.toString(), 'Native action does not exist')
                def prior = projectedActions.get(value.id.toString())
                if (stored && !(prior instanceof Map)) throw new IllegalArgumentException('Native action does not exist')
                if (value.subtype == 'getWaitEvents' && (!(prior?.wait instanceof List) || prior.wait.size() != value.events.size())) throw new IllegalArgumentException('Editing waits currently requires the existing event count')
                // Rule Machine's editor shows no type or subtype selector for an action that exists, one added earlier in
                // this batch included, so the write would stop there after the batch's earlier changes landed. The type is
                // compared with the stored one (the batch's for an action it added) and the subtype with the action's method.
                // An ELSE, END-IF or END-REP row stores no type and its page has no type input, so any edit of it is refused,
                // one added earlier in this batch included. So is an ELSE-IF that Rule Machine's own page saved without a
                // type: the write cannot set the type it lacks.
                String typeName = "actType.${value.id}".toString()
                def type = stored ? _nrSettings(id, [typeName]).get(typeName)?.value : prior?.type
                if (!(type instanceof String && type)) {
                    def row = [getElse: 'ELSE', getElseIf: 'ELSE-IF', getEndIf: 'END-IF', getEndRepeat: 'END-REP'].get(prior?.method) ?: prior?.method
                    throw new IllegalArgumentException("Action ${value.id} (${row}) has no stored type, so it cannot be edited. Delete it and add the new action without id; see hub_get_tool_guide(section='set_rule_reference')".toString())
                }
                def keptAs = type instanceof String && type && type != value.type ? type :
                    (prior instanceof Map && prior.method && value.subtype && prior.method != value.subtype ? prior.method : null)
                if (keptAs) throw new IllegalArgumentException("Action ${value.id} is ${keptAs}, not ${keptAs == type ? value.type : value.subtype}; an edit keeps an action's type and subtype. Delete it and add the new action without id; see hub_get_tool_guide(section='set_rule_reference')".toString())
            }
            // Every condition an expression or a simple conditional action names must be in the batch's view.
            List named = change.part in ['expression', 'required'] ? value.tokens :
                (change.part == 'action' ? (value.expression instanceof List ? value.expression : []) + (value.containsKey('condition') ? [value.condition] : []) : [])
            named.findAll { it != null && it.toString().isInteger() }.each { token -> _ndKnownRow(rows.condition, token.toString(), "Expression references an unknown condition: ${token}. Triggers and conditions share one count of IDs; the conditions here are ${((rows.condition.ids + rows.condition.predicted) - rows.condition.deleted).join(', ') ?: 'none'}".toString()) }
            // Rule Machine marks an action that names a condition whose device is gone, which would fail the write after it lands.
            def gone = named.find { it?.toString() in emptied }
            if (gone != null) throw new IllegalArgumentException("${change.part == 'action' ? 'Action' : 'Expression'} names condition ${gone}, whose device is gone, so Rule Machine would mark it broken; name another condition, or give condition ${gone} a device first (earlier in the same batch works)".toString())
            // An action edit that leaves out condition keeps the action's simple condition (the write sends it), so
            // that gate is checked too. (An expression gate on a condition whose device is gone already makes Rule
            // Machine call the rule broken, which the update refuses before this runs.)
            def kept = change.part == 'action' && value.containsKey('id') ? projectedActions.get(value.id.toString()) : null
            if (kept instanceof Map && !value.containsKey('condition') && kept.cond?.toString() in emptied) {
                throw new IllegalArgumentException("Action ${value.id} stays gated on condition ${kept.cond}, whose device is gone, so Rule Machine would mark it broken; move it to another condition in this change, or give condition ${kept.cond} a device first (earlier in the same batch works)".toString())
            }
            // Only the condition's own device picker repairs it; a relative device (relDevice_#) leaves it gone.
            if (change.part == 'condition' && value.containsKey('id') && value.get('fields')?.any { it instanceof Map && it.name == 'rDev_#' && it.type?.toString()?.startsWith('capability') && it.value }) emptied.remove(value.id.toString())
            if (change.part == 'variable') {
                if (locals == null) {
                    def fresh = _nrHandle(id).getAllLocalVars()
                    if (!(fresh instanceof Map)) throw new IllegalStateException('Native local variables are unavailable')
                    locals = [:] + fresh
                }
                if (value.operation == 'create') {
                    if (locals.containsKey(value.name)) throw new IllegalArgumentException('Local variable already exists')
                    locals.put(value.name, [type: value.type, value: value.value])
                } else {
                    if (!(locals.get(value.name) instanceof Map)) throw new IllegalArgumentException('Local variable does not exist')
                    if (value.operation == 'set') {
                        _nmLocalValue(locals.get(value.name).type?.toString(), value.value)
                        locals.put(value.name, locals.get(value.name) + [value: value.value])
                    } else locals.remove(value.name)
                }
            }
            if (id != null && _ndCloser(change)) _nmCloserFits(id, value.subtype, projectedOrder, projectedActions)
            String appended = change.part in ['condition', 'trigger'] && !value.containsKey('id') ? _ndPredictAppend(rows, counters, change.part) : null
            if (change.part in ['action', 'terminator']) {
                boolean newRow = !value.containsKey('id')
                String actionId = newRow ? _ndPredictAppend(rows, counters, 'action') : value.id.toString()
                if (newRow) appendedActions = true
                if (newRow) projectedOrder << actionId
                String method = change.part == 'terminator' ? ND_TERMINATOR_METHODS.get(value.subtype) : value.subtype
                def prior = projectedActions.get(actionId)
                // Merge over the prior record so a second edit of the same existing row still sees its wait events and condition.
                Map record = (prior instanceof Map ? [:] + prior : [:]) + [method: method]
                // A later edit of an action added in this batch is checked against these.
                if (change.part == 'action') record.type = value.type
                if (change.part == 'action' && value.subtype == 'getWaitEvents' && value.events instanceof List) record.wait = value.events
                if (change.part == 'action' && value.containsKey('condition')) record.cond = value.condition.toString()
                if (change.part == 'action' && value.expression instanceof List) record.tokens = value.expression
                projectedActions.put(actionId, record)
            }
            if (change.part == 'order') {
                if (appendedActions) throw new IllegalArgumentException('Action order cannot follow new actions in the same batch; add the actions first and order them in a later call')
                List requested = value.ids.collect { it.toString() }
                if (requested.sort(false) != actionOrder.sort(false)) throw new IllegalArgumentException('Action order must be an exact permutation of existing action IDs')
                actionOrder = requested
                projectedOrder = new ArrayList(requested)
            }
            if (change.part == 'delete' && value.part == 'action') {
                String target = value.id.toString()
                _ndDropRow(rows.action, target, 'Native action does not exist')
                projectedOrder = projectedOrder.findAll { it != target }
                projectedActions.remove(target)
                actionOrder = actionOrder.findAll { it != target }
            }
            if (change.part in ['expression', 'required']) {
                String evalId = change.part == 'required' ? '0' : value.id.toString()
                expressions.put(evalId, value.tokens)
                if (change.part == 'required') requiredOn = true
                // The newest write to an eval entry wins: an action edited earlier in the batch reads its expression from here.
                projectedActions.each { key, action ->
                    if (action instanceof Map && action.containsKey('tokens') && action.rule?.toString() == evalId) projectedActions.put(key, action.findAll { it.key != 'tokens' })
                }
            }
            if (change.part == 'trigger' && deletes) {
                // A trigger the batch appends is keyed by the id it will take, so a later change can name it.
                String trigger = value.containsKey('id') ? value.id.toString() : appended
                Map binding = condTrigs.get(trigger) ?: [ticked: false, cond: null]
                value.get('fields').each { field ->
                    String name = field?.name?.toString()
                    if (name?.startsWith('isCondTrig')) binding.ticked = field.value?.toString() == 'true'
                    if (name?.startsWith('condTrig')) binding.cond = field.value?.toString()
                }
                condTrigs.put(trigger, binding)
            }
            if (change.part == 'delete' && value.part == 'trigger' && deletes) condTrigs.remove(value.id.toString())
            if (change.part == 'required' && !hasRequired) { counters.put('condition', _ndCounter(counters.get('condition'), !rows.condition.ids.isEmpty()) + 1); hasRequired = true }
            if (change.part == 'delete' && value.part == 'condition') {
                String target = value.id.toString()
                _ndKnownRow(rows.condition, target, 'Native row does not exist')
                // Refused before anything is written while the batch's projected rows still reference the condition, or
                // Rule Machine lists it in use (state.inUseConds) and no earlier change in the batch removed a reference
                // to it. The delete itself checks again as things stand then.
                if (target in condTrigs.values().findAll { it.ticked }*.cond) throw new IllegalArgumentException('Referenced trigger conditions must be detached before deletion')
                boolean held = target in references(null) || (inUse != null && target in inUse && !(target in freed))
                if (held) throw new IllegalArgumentException('Referenced native conditions must be detached before deletion')
                _ndDropRow(rows.condition, target, 'Native row does not exist')
            }
            if (deletes) freed.addAll(was - references(null))
            if (change.part == 'delete' && value.part == 'trigger') _ndDropRow(rows.trigger, value.id.toString(), 'Native row does not exist')
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("changes[${index}]: ${failure.message}".toString())
        }
    }
    // An expression left half built in the editor would fail the check after the write, so one the batch leaves as it is
    // refuses here. (A Required Expression in that state also keeps the rule from running; an empty one does not.) A
    // closure for the reason _ndExpressionIssues gives.
    Closure checkExpressions = {
        Map stored = before.eval instanceof Map ? before.eval : [:]
        List ids = projectedOrder.collect { projectedActions.get(it) }.findAll { it instanceof Map && it.rule != null && !it.containsKey('tokens') }*.rule*.toString()
        if (_nmEntry(stored, '0') && _nrHandle(id).getSetting('useST') == true) ids << '0'
        // Live: Rule Machine draws no label for an action added before a half-built Required Expression is rewritten.
        // An action's own expression can be rewritten anywhere in the batch.
        List rewritten = changes.findAll { it.part == 'expression' }*.value*.id*.toString()
        if (changes.takeWhile { !(it.part in ['action', 'terminator']) }.any { it.part == 'required' }) rewritten << '0'
        (ids.unique() - rewritten).each { evalId ->
            try { _nmTokens(_nmEntry(stored, evalId) as List, before.capabsfalse instanceof Map ? before.capabsfalse : [:]) }
            catch (IllegalArgumentException failure) {
                boolean required = evalId == '0'
                throw new IllegalArgumentException("${required ? "The rule's Required Expression" : "Expression ${evalId}, which an action uses,"} is unfinished or broken (${failure.message}), so no change was written. Send ${required ? "{part:'required', value:{tokens}}" : "{part:'expression', value:{id:${evalId}, tokens}}"} with the whole expression${required ? ' ahead of any action change' : ''}, or finish or undo it in the Hubitat UI. See hub_get_tool_guide(section='set_rule_reference').".toString())
            }
        }
    }
    checkExpressions()
}

// The rows Rule Machine draws as broken right now, from the rule's live state and settings, so a write is compared with itself.
private Map _ndMarkedNow(Long id) {
    Map state = _nrState(id)
    List settings = _nmSettingsInventory(id).collect { name, row -> [name: name, value: row.value] }
    _rmMarkedRows(_nrHandle(id), state, settings)
}

// before: the health's marked map from before an update (its rows, and its lock when the status settings were read);
// a write fails only for a row it newly marks.
private Map _ndApply(Long id, List changes, boolean created, Map before = null) {
    Map writeLock = _ndWriteLock(before, changes, created)
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    Map applied = { wrapped ->
    def outcomes = []
    boolean started = created
    // 0 while the changes run, 1 once every change is written, 2 once Done was pressed: the failure note says which.
    int stage = 0
    try {
        def beforeHealth = _ndRuleHealth(id)
        // A rule that has not run its own check yet (a new one) has no stored flag: the check stores it.
        if (beforeHealth instanceof Map && !(beforeHealth.broken instanceof Boolean)) { _nrHandle(id).broken(); beforeHealth = _ndRuleHealth(id) }
        if (!(beforeHealth instanceof Map) || !(beforeHealth.broken instanceof Boolean)) throw new IllegalStateException('Native rule health is unavailable before changes')
        if (_ndNativeFlag(beforeHealth, 'stopped') == null || _ndNativeFlag(beforeHealth, 'paused') == null) throw new IllegalStateException('Native rule lifecycle state is malformed')
        boolean wasStopped = _ndNativeFlag(beforeHealth, 'stopped')
        boolean wasPaused = _ndNativeFlag(beforeHealth, 'paused')
        Map pages = _nrRulePages(id)
        Map beforeState = _nrState(id)
        if (beforeState.actNdx == null && !beforeState.actions && !beforeState.actionList) {
            started = true
            _ndRender(id, pages.actions)
        }
        for (change in changes) {
            def value = change.value
            Map outcome
            // A change refuses its arguments before it writes anything, so a refusal leaves started as it was.
            boolean wrote = started
            started = true
            try {
                switch (change.part) {
                    case 'condition': outcome = _nmUpsertCondition(id, false, value); break
                    case 'trigger': outcome = _nmUpsertCondition(id, true, value); break
                    case 'action': outcome = _nmUpsertAction(id, value); break
                    case 'expression': outcome = _nmSetExpression(id, value.id, value.tokens); break
                    case 'delete': outcome = _nmDeleteRow(id, value.part, value.id); break
                    case 'order': outcome = _nmOrderActions(id, value.ids); break
                    case 'required': outcome = _nmSetRequired(id, value.tokens); break
                    case 'variable': outcome = _nmLocal(id, value.operation, value.name, value.value, value.type); break
                    case 'terminator': outcome = _nmAddTerminator(id, value.subtype); break
                }
            } catch (IllegalArgumentException refused) { started = wrote; throw refused }
            // A repair of a condition whose device was gone must take before a later change names it.
            if (outcome?.success == true && change.part == 'condition' && value.containsKey('id') && value.id.toString() in (before?.emptied ?: [])*.toString()
                    && value.id.toString() in (_ndMarkedNow(id).emptied ?: [])*.toString())
                outcome = outcome + [success: false, partial: true, error: "Condition ${value.id} still has no device after the change, so the repair did not take".toString()]
            outcomes << [part: change.part, result: outcome]
            if (outcome?.success != true) {
                boolean landed = created || outcomes.size() > 1 || outcome?.partial == true
                return [success: false, partial: landed, ruleId: id, created: created, results: outcomes, remaining: changes.drop(outcomes.size()),
                    error: outcome?.error?.toString() ?: "Native ${change.part} change did not verify".toString(), note: _ndFailureNote(landed, created)]
            }
        }
        stage = 1
        ['selectTriggers', pages.actions, pages.primary].unique().each { page -> _ndRender(id, page) }
        def health = _ndRuleHealth(id)
        Map renderedState = _nrState(id) + (health instanceof Map ? health : [:])
        def structuralIssues = _ndExpressionIssues(renderedState, _nrHandle(id).getSetting('useST') == true)
        // An open block is saved, as in the rule editor, and reported.
        // Of several deletes the last one speaks for the rule: deleting an IF and then its END-IF warns only in between.
        // Rule Machine gives that warning once, and only about an IF, so it stands only while a row is still without its IF: a later change can mend it.
        List warned = outcomes.findAll { it.part == 'delete' && it.result.part == 'action' }.with { it ? it.last().result.warnings ?: [] : [] }
        List blockNotices = _nmBlockNotices(renderedState) + (_nmBlockHint(renderedState)?.contains('no open IF') ? warned : [])
        // A row marked now but not before the write fails it (broken() can stay false for one); one already marked may stay or be
        // repaired. A restore rebuild (no baseline, not created) is verified against its recovery state instead.
        List marked = before != null ? before.rows : (created ? [] : null)
        List added = marked == null ? [] : _ndMarkedNow(id).rows.findAll { row -> !marked.any { it.kind == row.kind && it.id == row.id } }.collect { "${it.kind} ${it.id}".toString() }
        if (added) structuralIssues << "The write adds rows Rule Machine marks broken: ${added.join('; ')}".toString()
        if (structuralIssues) throw new IllegalStateException(structuralIssues.join('; '))
        // The verdict is the rule's own broken(), not the stored flag. Editing an action gated on a condition whose
        // device was deleted turns broken() true, though the rule's name gains no *BROKEN* marker; broken() decides.
        def flag = _nrHandle(id).broken()
        boolean healthy = health instanceof Map && flag == false
        String unhealthy = flag == true ? "The change was written, but Rule Machine's own broken() check now calls rule ${id} broken, so Done was not pressed".toString() : 'Native rule health is broken or unverified'
        if (!healthy) return [success: false, partial: true, ruleId: id, created: created, results: outcomes, broken: flag, error: unhealthy, note: _ndFailureNote(true, created, 1)]
        // Set before the POST: one that throws in transport may still have landed.
        stage = 2
        String failed = null
        // A Done that is rejected, throws, or answers an unreadable body may still have landed and restarted the rule, so
        // its error is kept and the lifecycle below is still put back. Done is never sent twice.
        try {
            def done = hubInternalPostFormRaw('/installedapp/update/json', 'id=' + id.toString() + '&_action_update=Done&_cancellable=true')
            def doneStatus = done instanceof Map ? done.get('status') : null
            failed = doneStatus != null && doneStatus.toString().isInteger() && doneStatus.toInteger() >= 400 ? 'Native Done was rejected' : null
            def doneBody = done instanceof Map ? done.get('data') : null
            if (failed == null && (doneBody instanceof Map || (doneBody != null && doneBody.toString().trim()))) _nfJson(doneBody)
        } catch (Exception doneError) { failed = 'Native Done failed: ' + (doneError.message ?: doneError.toString()) }
        boolean doneFailed = failed != null
        // A stopped or paused rule that Done restarted is put back before any check below can fail. Its flags are
        // trusted only beside a readable broken flag: a partial read would have a button pressed on a guess.
        def finalHealth = null
        boolean readable = false
        boolean pressed = false
        String unread = null
        try {
            finalHealth = _ndRuleHealth(id)
            readable = finalHealth instanceof Map && finalHealth.broken instanceof Boolean
            if (!created && readable) {
                Boolean nowStopped = _ndNativeFlag(finalHealth, 'stopped')
                Boolean nowPaused = _ndNativeFlag(finalHealth, 'paused')
                if (nowStopped != null && nowStopped != wasStopped) { pressed = true; _nrHandle(id).appButtonHandler('stopRule') }
                if (nowPaused != null && nowPaused != wasPaused) { pressed = true; _nrHandle(id).appButtonHandler('pausRule') }
                finalHealth = _ndRuleHealth(id)
                readable = finalHealth instanceof Map && finalHealth.broken instanceof Boolean
            }
        } catch (Exception restoreError) {
            _nfFailureLogged(id, "Reading or restoring rule ${id}'s stopped and paused state after Done failed".toString(), restoreError, writeLock, true, true)
            readable = false
            unread = " (${restoreError.message ?: restoreError.toString()}${pressed ? '; a stop or pause button press was already sent' : ''})".toString()
        }
        // Null: present but not a flag, which proves nothing either way (an absent flag reads false).
        Boolean finalStopped = readable ? _ndNativeFlag(finalHealth, 'stopped') : null
        Boolean finalPaused = readable ? _ndNativeFlag(finalHealth, 'paused') : null
        boolean stopped = finalStopped == true
        boolean paused = finalPaused == true
        boolean lifecycleKept = finalStopped != null && finalPaused != null && wasStopped == stopped && wasPaused == paused
        if (!created && (doneFailed || unread != null)) failed = (failed ?: 'Native Done was sent') + (lifecycleKept ? "; the rule's stopped and paused state was verified unchanged" : "; the rule's stopped and paused state could not be verified unchanged: check it with hub_get_rule" + (unread ?: ''))
        else if (unread != null) failed = (failed ?: 'Native rule health failed after Done') + unread
        if (failed == null && !(readable && _nrHandle(id).broken() == false)) failed = 'Native rule health failed after Done'
        if (failed == null && (finalStopped == null || finalPaused == null)) failed = 'Native stopped or paused state could not be read after Done'
        if (failed == null && !created && !lifecycleKept) failed = 'Native stopped or paused state was not preserved'
        if (failed != null) throw new IllegalStateException(failed)
        def status = _ndJson(hubInternalGet("/installedapp/statusJson/${id}"))
        if (!(status instanceof Map) || !status.containsKey('eventSubscriptions') || !status.containsKey('scheduledJobs')) throw new IllegalStateException('Native activation status is unavailable')
        def subscriptions = status.get('eventSubscriptions')
        def jobs = status.get('scheduledJobs')
        if (subscriptions == null || jobs == null) {
            def installed = status.installedApp
            if (!(installed instanceof Map) || installed.id?.toString() != id.toString() || installed.installed != true) throw new IllegalStateException('Native activation status cannot verify an installed rule')
            if (subscriptions == null) subscriptions = []
            if (jobs == null) jobs = []
        }
        if (!(subscriptions instanceof List) || !(jobs instanceof List)) throw new IllegalStateException('Native activation status is malformed')
        if (stopped && (jobs || subscriptions)) throw new IllegalStateException('Stopped native rule retained jobs or subscriptions')
        def persistedState = _nrState(id)
        def requiredTokens = persistedState.eval instanceof Map ? _nmEntry(persistedState.eval, '0') : null
        // Native Done evaluates expression 0 into stPrimed before removing trigger subscriptions.
        boolean suppressed = !stopped && !paused && _nrHandle(id).getSetting('useST') == true &&
            persistedState.hasPredicate == true && requiredTokens instanceof List && !requiredTokens.isEmpty() &&
            persistedState.stPrimed == false
        if (created && getAppByAppId(id)?.installed != true) throw new IllegalStateException('Native rule is not installed after Done')
        // The same masking as hub_get_app_config's App Status lists: an app may pass credentials as subscription or job data.
        Map lists = _appStatusLists(subscriptions, jobs)
        Map written = [success: true, ruleId: id, created: created, results: outcomes, broken: false, stopped: stopped, paused: paused, eventSubscriptions: lists.eventSubscriptions, scheduledJobs: lists.scheduledJobs, verification: 'Native persistence, compilation and activation checks passed; verify intended device behavior independently.']
        if (blockNotices) written.structuralIssues = blockNotices
        List notes = [blockNotices ? "The rule was saved with its blocks unfinished, as the rule editor allows. Add what is missing with a {part:'terminator'} change, or delete the row left over, before relying on the rule." : null, _nmBlockHint(renderedState)] - null
        written.putAll(_uiUncheckedNote())
        if (suppressed) written.subscriptionSettle = 'SUPPRESSED: Required Expression is false'
        // The size guard keeps only an oversized result's outcome, which would drop this receipt and its backup key
        // (added after this returns, so room is kept for it): long lists are cut to counts first.
        int budget = _responseSizeLimitBytes() - 3072
        if (_toolResultEnvelopeBytes(written) > budget) {
            written.remove('eventSubscriptions')
            written.remove('scheduledJobs')
            written.eventSubscriptionCount = subscriptions.size()
            written.scheduledJobCount = jobs.size()
            written.results = outcomes.collect { [part: it.part, success: it.result?.success] }
            written.trimmed = "The receipt is too large to return whole: results keep each change's part and success, and the activation lists are counts. hub_get_app_config(appId: ${id}, includeStatus: true) lists the subscriptions and jobs.".toString()
        }
        // The write is verified by now, so a failed read-back, returned or thrown, must not read as a failed write that a caller would re-send.
        Map document
        try { document = toolGetRuleDocument([ruleId: id, sections: ['actions', 'conditions', 'triggers', 'expressions', 'variables']], false, writeLock) }
        catch (Exception readBack) { document = [success: false, error: readBack.message ?: readBack.toString()] }
        if (document.success == false) {
            written.documentReadError = document.error
            written.note = "The changes were written and verified; only reading the rule back failed. Do not send them again: read the rule with hub_set_rule(operation:'read') or hub_get_rule. See hub_get_tool_guide(section='set_rule_reference')."
        } else if (document.pagedSection != null || _toolResultEnvelopeBytes(written + [document: document]) > budget) {
            // A read-back that came back paged is left out the same way: its note would have the caller send the write again.
            written.documentOmitted = true
            written.note = "The changes were written and verified; the rule's document is too large to return with them. Do not send them again: read it one section at a time with hub_set_rule(operation:'read', args:{sections:['actions'], cursor:'', limit:50}) and follow nextCursor. See hub_get_tool_guide(section='set_rule_reference')."
        } else written.document = document
        if (notes) written.note = (([written.note] - null) + notes).join(' ')
        written
    } catch (Exception failure) {
        // Rule Machine's own exceptions, not only a page's error (Done's), can quote a stored value.
        Map masked = _nfFailureLogged(id, "hub_set_rule ${created ? 'create' : 'update'} failed for rule ${id}".toString(), failure, writeLock, true, true)
        [success: false, partial: started, ruleId: id, created: created, results: outcomes, remaining: changes.drop(outcomes.size()), error: masked.error,
         note: _ndFailureNote(started, created, stage) + (masked.unchecked ? ' ' + masked.unchecked : '')]
    }
    }.call(null)
    _ndMaskResults(applied, writeLock)
}

// What the caller should do after a failed batch: the hub log carries the detail, the response the recovery. stage is
// _ndApply's: 1 when every change was written before a check failed, 2 when Done was pressed too.
private String _ndFailureNote(boolean landed, boolean created, int stage = 0) {
    String written = stage == 2 ? "Every change was written and Done was sent, but it may or may not have taken, or a check after it failed. Do not send the changes again: read the rule with hub_get_rule before anything else." :
        stage == 1 ? "Every change was written, but a check after the write failed, so Done was not pressed. Do not send the changes again: read the rule with hub_get_rule, then repair it or restore the backup." :
        landed ? "Changes before the failure may have been written; read the rule with hub_set_rule(operation:'read') and resubmit only what is missing." : 'No change was written.'
    String recovery = created ? ' The new rule exists; delete it with hub_delete_native_app if it is not wanted.' : " An update's response carries backup.backupKey for hub_restore_backup when pre-edit backups are on."
    (written + recovery + " See hub_get_tool_guide(section='set_rule_reference').").toString()
}

Map toolUpdateRuleDocument(Map args) {
    Long id = _ndId(args.ruleId)
    List changes = _ndChanges(args.changes)
    requireDestructiveConfirm(args.confirm)
    _requireUnprotectedAppMutation(id, 'edit native rule document')
    String appKey = _nfKey(id)
    if (NATIVE_FORM_BUSY.putIfAbsent(appKey, true) != null) throw new IllegalStateException('This rule already has an active native editing operation')
    boolean attempted = false
    try {
        _nrHandle(id)
        def rule = getAppByAppId(id)
        if (rule?.disabled == true) throw new IllegalArgumentException('Enable the native rule before editing its document')
        // A Button Rule has no page while its controller is disabled; a Rule Machine rule keeps its own.
        def parent = rule?.parentAppId?.toString()?.isLong() ? getAppByAppId(rule.parentAppId.toString().toLong()) : null
        if (parent?.disabled == true && !_nrPage(id, _nrRulePages(id).primary.toString()).result?.sections)
            throw new IllegalArgumentException("Rule ${id} cannot be edited while app ${rule.parentAppId}, which holds it, is disabled. Enable that app with hub_set_app_disabled(appId=${rule.parentAppId}, disabled=false) first; no change was written.".toString())
        // A rule that is already broken is refused here, not reported broken after the write; hub_get_rule reports the
        // same health, so the read and the refusal agree. Only broken() refuses: a row Rule Machine's page marks
        // without calling the rule broken is editable in the Hubitat UI, so the write is checked for new marks instead.
        // The health check's marked rows and conditions in use serve the batch check and the write's baseline, so the
        // rule's labels and settings are read once before the write.
        Map marked = [:]
        Map beforeHealth = _rmCheckRuleHealth(id as Integer, marked)
        if (beforeHealth.broken == true) {
            String rows = beforeHealth.brokenRows ? ': ' + beforeHealth.brokenRows.collect { "${it.kind} ${it.id}" + (it.text ? " ('${it.text}')" : '') }.unique().join('; ') : ''
            return [success: false, partial: false, ruleId: id, broken: true, brokenRows: beforeHealth.brokenRows, checkErrors: beforeHealth.checkErrors,
                error: "Rule ${id} is already broken${rows}; no change was written.".toString(),
                note: "Repair the broken rows first: open the rule with hub_set_rule(operation:'form') or in the Hubitat UI and replace or remove what refers to the missing device or variable, then retry. hub_get_rule lists the broken rows; see hub_get_tool_guide(section='set_rule_reference').".toString()]
        }
        // disabledActions stays null only when the rule's compiled state went unread or is malformed; the writes below
        // verify against that same state, so a rule whose state cannot be read is not edited either. Unread marked
        // rows would let a newly marked row go unnoticed.
        boolean unread = beforeHealth.broken == null || beforeHealth.disabledActions == null || beforeHealth.brokenRows == null || !marked.containsKey('rows')
        if (unread) {
            String why = beforeHealth.broken == null ? "broken flag could not be read before the write, so whether it is already broken is unknown" :
                beforeHealth.disabledActions == null ? "compiled state could not be read before the write, so it is not known to be intact" :
                "marked rows could not be read before the write, so a newly marked row would go unnoticed"
            return [success: false, partial: false, ruleId: id, broken: beforeHealth.broken, checkErrors: beforeHealth.checkErrors,
                error: "Rule ${id}'s ${why}; no change was written.".toString(),
                note: "checkErrors says why. Check that the hub answers with hub_get_info, then read the rule with hub_get_rule: send the update once its health reads broken:false and lists disabledActions and brokenRows. If it stays unreadable, check the rule in the Hubitat UI or with hub_set_rule(operation:'form') before editing it. See hub_get_tool_guide(section='set_rule_reference')."]
        }
        try { _ndPreflight(id, changes, marked) }
        catch (Exception failure) { return [success: false, partial: false, ruleId: id, error: failure.message?.toString()] }
        Map backup
        try { backup = _ndEditBackup(id, 'pre-document-update') }
        catch (Exception failure) { return [success: false, partial: false, ruleId: id, error: "Pre-edit backup failed; no document changes were applied: ${failure.message}".toString()] }
        attempted = true
        Map written = _ndApply(id, changes, false, marked) + [backup: backup]
        if (marked.rows) written.brokenRowsBefore = marked.rows
        written
    } finally {
        if (attempted) _nfForgetApp(id, true)
        NATIVE_FORM_BUSY.remove(appKey)
    }
}

// The rule's rows print device labels and action parameters (an HTTP URL, a lock code), so the document sections are
// masked as the health's brokenRows are. lock: the rule's lock-code parameters if known (nothing is read for them);
// null means unknown, so a PIN cannot be told apart and every standalone number of four or more digits in the actions
// is masked, which lockCodesNote says. A section whose masking fails is left out, never returned in clear, and the
// health stays.
private void _ndMaskRows(Map document, Map lock) {
    Closure body = { wrapped ->
        List keys = ['actions', 'conditions', 'triggers', 'expressions'].findAll { document.get(it) != null }
        if (!keys || !_redactsCredentials()) return
        String marker = _appConfigRedactedMarker()
        Closure digits
        digits = { node -> node instanceof Map ? node.collectEntries { k, v -> [(k): digits.call(v)] } : node instanceof List ? node.collect { digits.call(it) } :
            node instanceof CharSequence ? node.toString().replaceAll(/(?<![\w.])\d{4,}(?![\w.])/, marker) : node }
        keys.each { key ->
            try { document.put(key, lock == null && key == 'actions' ? digits.call(_ruleSecretsMasked(document.get(key), [names: [], codes: []])) : _ruleSecretsMasked(document.get(key), lock ?: [names: [], codes: []])) }
            catch (Exception failure) {
                document.put(key, null)
                // The failure's message can quote the value it choked on, so only its class is named.
                document.put("${key}Error".toString(), "The ${key} could not be masked (${failure.class.name}), so they are left out; read them again.".toString())
            }
        }
        if (lock == null && 'actions' in keys) document.lockCodesNote = "The rule's settings went unread, so a lock code could not be told apart: every standalone number of four or more digits in the actions reads ${marker}.".toString()
    }
    body.call(null)
}

// The lock-code parameters a write's results and read-back are masked with: the rule's before the write (an update's
// health), plus every custom action parameter of four or more digits the batch itself sends, since a setCode action the
// batch adds or edits holds its PIN there. Null when the rule's own are unknown.
Map _ndWriteLock(Map before, List changes, boolean created) {
    return { wrapped ->
        Map base = before?.lock instanceof Map ? before.lock : (created ? [names: [], codes: []] : null)
        if (base == null) return null
        List sent = (changes ?: []).findAll { it instanceof Map && it.part == 'action' && it.value instanceof Map && it.value.get('fields') instanceof List }
            .collectMany { change -> change.value.get('fields').findAll { row -> row instanceof Map && row.name ==~ /cpVal\d+\.#/ && row.value?.toString() ==~ /\d{4,}/ }*.value*.toString() }
        [names: base.names ?: [], codes: ((base.codes ?: []) + sent).unique(), commands: base.commands ?: []]
    }.call(null)
}

// A write's per-change results (labels and errors print device labels and action parameters) masked like the document.
// When the masking cannot be done they are cut to each change's part and success, as for an oversized receipt, so the
// write's verdict and backup key still come back. A write with no per-change results (a restore) has nothing to mask.
private Map _ndMaskResults(Map result, Map lock) {
    return { wrapped ->
        if (!(result?.results instanceof List) || !result.results) return result
        String why = null
        try {
            // A variable change returns the local as Rule Machine stores it, which no URL or lock-code pass would hide, so
            // it reads as the document's localVariables row does: a credential-named or accessToken value hidden, redacted:true.
            result.results.each { row ->
                def variable = row instanceof Map && row.result instanceof Map ? row.result.variable : null
                if (variable instanceof Map && variable.name instanceof CharSequence) row.result.variable = variable + _rmPublicLocalVariable(variable.name.toString(), variable)
            }
            if (_redactsCredentials()) {
                if (lock == null) why = "the rule's lock-code parameters were not read"
                else result.results = _ruleSecretsMasked(result.results, lock)
            }
        } catch (Exception failure) { why = "masking them failed (${failure.message ?: failure.toString()})".toString() }
        if (why == null) return result
        mcpLog('warn', 'rm-native', "hub_set_rule: rule ${result.ruleId}'s per-change results were cut to part and success: ${why}".toString())
        result.results = result.results.collect { row -> [part: row instanceof Map ? row.part : null, success: row instanceof Map && row.result instanceof Map ? row.result.success : null] }
        result.resultsNote = "Each change's result keeps only its part and success, because ${why}; read the rule with hub_get_rule for its rows.".toString()
        result
    }.call(null)
}

private Map _ndEditBackup(Long id, String reason) {
    if (_effectiveBackupSetting('backupBeforeRuleEdits') == 'false') return [skipped: true, reason: 'Automatic pre-edit backups are disabled']
    Map backup = _rmBackupRuleSnapshot(id.toString().toInteger(), reason, true)
    if (!(backup?.backupKey instanceof String) || !backup.backupKey) throw new IllegalStateException('No recovery handle was returned')
    backup
}

Map toolCreateRuleDocument(Map args) {
    Long parentId = _ndId(args.parentId)
    def requestedName = args.get('name')
    if (!(requestedName instanceof String) || !requestedName.trim() || requestedName.size() > 200) throw new IllegalArgumentException('A rule name is required (maximum 200 characters)')
    String name = requestedName.trim()
    List changes = _ndChanges(args.changes, true)
    requireDestructiveConfirm(args.confirm)
    _requireUnprotectedAppMutation(parentId, 'create native rule child')
    def parent = getAppByAppId(parentId)
    if (parent?.appType?.namespace != 'hubitat' || parent?.appType?.name != 'Rule Machine') throw new IllegalArgumentException('parentId must identify native Rule Machine: hub_list_apps(scope:"instances") lists its app id')
    try { _ndPreflight(null, changes) }
    catch (IllegalArgumentException failure) { return [success: false, partial: false, error: failure.message?.toString()] }
    Long id = null
    boolean verifiedChild = false
    try {
        def response = hubInternalGetRaw("/installedapp/createchild/hubitat/Rule-5.1/parent/${parentId}")
        id = _nrCreatedAppId(response)
        if (id == null) return [success: false, partial: true, error: 'Native child creation did not return its rule ID; inspect the parent before retrying']
        def child = getAppByAppId(id)
        if (child?.parentAppId?.toString() != parentId.toString() || child?.appType?.namespace != 'hubitat' || child?.appType?.name != 'Rule-5.1') throw new IllegalStateException('Created child did not match the requested native parent and rule type')
        verifiedChild = true
        _nrHandle(id).initState()
        _nrHandle(id).updateSetting('origLabel', [type: 'text', value: name])
        _nrHandle(id).updateLabel(name)
        // Only a rule can say which closer fits, so a new one's closers are checked here, and a refusal removes it again.
        if (changes.any { _ndCloser(it) }) {
            try { _ndPreflight(id, changes) }
            catch (IllegalArgumentException misfit) {
                _rmForceDeleteApp(id.toInteger())
                return [success: false, partial: false, error: misfit.message]
            }
        }
        _ndApply(id, changes, true)
    } catch (Exception failure) {
        Map masked = _nfFailureLogged(verifiedChild ? id : null, "hub_set_rule create failed for rule ${id} under parent ${parentId}".toString(), failure, null, true, true)
        [success: false, partial: true, ruleId: verifiedChild ? id : null, created: verifiedChild, error: masked.error,
         note: (verifiedChild ? _ndFailureNote(true, true) : 'No rule was created.') + (masked.unchecked ? ' ' + masked.unchecked : '')]
    }
}

boolean _isRuleReadCall(String toolName, args) {
    toolName == 'hub_set_rule' && args instanceof Map && (!args.containsKey('operation') || args.operation == 'read' || args.confirm != true)
}

// hub_set_native_app's help and unconfirmed schema replies write nothing, so they need no write worker,
// write slot or best-practice key; they are still a write tool's calls, gated by the Write master.
boolean _isNativeAppSchemaOnlyCall(args) {
    args instanceof Map && (!args.containsKey('operation') || args.confirm != true)
}

private Map _ndOperationSchema(String operation) {
    def changes = [type: 'array', minItems: operation == 'create' ? 0 : 1, maxItems: 100,
        items: [type: 'object', additionalProperties: false, properties: [part: [type: 'string', enum: ['condition', 'trigger', 'action', 'expression', 'required', 'variable', 'terminator', 'delete', 'order']], value: [type: 'object']], required: ['part', 'value']]]
    Map properties = [:]
    List required = []
    if (operation == 'read') {
        properties.sections = [type: 'array', items: [type: 'string', enum: ['actions', 'conditions', 'triggers', 'expressions', 'variables', 'settings']]]
        properties.cursor = [type: 'string']
        properties.limit = [type: 'integer', minimum: 1, maximum: 100]
    } else if (operation == 'create') {
        properties = [parentId: [type: 'integer', minimum: 1, description: 'The installed Rule Machine app id (the parent of every rule): hub_list_apps(scope:"instances") lists it as "Rule Machine".'], name: [type: 'string', minLength: 1, maxLength: 200], changes: changes]
        required = ['parentId', 'name', 'changes']
    } else if (operation == 'update') {
        properties.changes = changes
        required = ['changes']
    } else if (operation == 'form') {
        properties = [steps: [type: 'array', minItems: 1, maxItems: 16, items: [type: 'object', additionalProperties: false,
            properties: [kind: [type: 'string', enum: ['open', 'submit']], page: [type: 'string'], from: [type: 'string'], expectPage: [type: 'string'], fields: [type: 'object'], activate: [type: 'string'], confirmation: [type: 'string'], removeMissingDevices: [type: 'object']], required: ['kind']]],
            optionsFor: [type: 'array', maxItems: 32, items: [type: 'string']], controlsFor: [type: 'array', maxItems: 32, items: [type: 'string'], description: 'controlIds of the final page, exactly as a reply returns them, to return whole when the reply is shortened to fit the response limit (left out only when even they cannot fit; a reply that shortens or drops control titles, short of the minimal reply, says in its note when none matched)']]
        required = ['steps']
    } else throw new IllegalArgumentException('Unknown rule operation; use read, create, update or form')
    [type: 'object', additionalProperties: false, properties: properties, required: required]
}

private void _ndValidateSchema(Object value, Map schema, String path, boolean complete) {
    boolean valid = schema.type == 'object' ? value instanceof Map : schema.type == 'array' ? value instanceof List :
        schema.type == 'string' ? value instanceof String : schema.type == 'boolean' ? value instanceof Boolean :
        schema.type == 'integer' ? value instanceof Number && value.toString().isLong() : true
    if (!valid) throw new IllegalArgumentException("Invalid ${path}")
    // A value outside the list is named beside the list, so a caller can correct it without reading the schema.
    if (schema.enum != null && !(value in schema.enum)) throw new IllegalArgumentException("Invalid ${path}: ${groovy.json.JsonOutput.toJson(value)} is not one of ${schema.enum.join(', ')}".toString())
    if (schema.type == 'object') {
        def unknown = schema.additionalProperties == false ? value.keySet().find { !schema.properties.containsKey(it) } : null
        if (unknown != null) throw new IllegalArgumentException("Unknown ${path} property: ${unknown}. Valid: ${schema.properties.keySet().join(', ')}.".toString())
        def missing = complete ? schema.required?.find { !value.containsKey(it) } : null
        if (missing != null) throw new IllegalArgumentException("Missing required ${path}.${missing} property".toString())
        value.each { key, item -> if (schema.properties?.containsKey(key)) _ndValidateSchema(item, schema.properties.get(key), "${path}.${key}".toString(), complete) }
    } else if (schema.type == 'array') {
        if ((schema.minItems != null && value.size() < schema.minItems) || (schema.maxItems != null && value.size() > schema.maxItems)) throw new IllegalArgumentException("Invalid ${path} length")
        value.eachWithIndex { item, i -> _ndValidateSchema(item, schema.items, "${path}[${i}]".toString(), complete) }
    } else if (schema.type == 'string') {
        if ((schema.minLength != null && value.trim().size() < schema.minLength) || (schema.maxLength != null && value.size() > schema.maxLength)) throw new IllegalArgumentException("Invalid ${path} length")
    } else if (schema.minimum != null) {
        if (value < schema.minimum) throw new IllegalArgumentException("Invalid ${path}")
    }
}

Map toolSetRule(Map request) {
    if (request.containsKey('confirm') && !(request.confirm instanceof Boolean)) throw new IllegalArgumentException('confirm must be boolean')
    // The rule tools share one id check, so a numeric string or an id past the int range reads as it does in hub_call_rule.
    if (request.containsKey('ruleId')) _ndId(request.ruleId)
    if (request.containsKey('args') && !(request.args instanceof Map)) throw new IllegalArgumentException('args must be an object')
    if (!request.containsKey('operation')) {
        if (request.args) throw new IllegalArgumentException('Choose an operation before supplying args')
        return [operations: ['read', 'create', 'update', 'form'], usage: 'Choose operation for its schema. Writes return schema until confirm=true. See set_rule_reference.']
    }
    if (!(request.operation instanceof String)) throw new IllegalArgumentException('operation must be a string')
    String operation = request.operation
    Map schema = _ndOperationSchema(operation)
    Map arguments = request.args ?: [:]
    boolean execute = operation == 'read' || request.confirm == true
    _ndValidateSchema(arguments, schema, 'args', execute)
    if (operation == 'create' && request.containsKey('ruleId')) throw new IllegalArgumentException('create uses args.parentId, not ruleId')
    if (!execute) {
        Map properties = [operation: [type: 'string', enum: [operation]], args: schema, confirm: [type: 'boolean'], bestPracticeKey: [type: 'string']]
        List required = ['operation', 'args', 'confirm']
        if (operation != 'create') { properties.ruleId = [type: 'integer', minimum: 1]; required << 'ruleId' }
        return [operation: operation, confirmRequired: true, inputSchema: [type: 'object', additionalProperties: false, properties: properties, required: required],
            usage: 'Supply these arguments with confirm=true and a recent backup to execute. See set_rule_reference.']
    }
    if (operation != 'create' && !request.containsKey('ruleId')) throw new IllegalArgumentException('ruleId is required')
    if (operation == 'read') return toolGetRuleDocument(arguments + [ruleId: request.ruleId])
    if (operation == 'create') return toolCreateRuleDocument(arguments + [confirm: true])
    if (operation == 'update') return toolUpdateRuleDocument(arguments + [ruleId: request.ruleId, confirm: true])
    Long id = _ndId(request.ruleId)
    def target = getAppByAppId(id)
    boolean rmParent = target?.appType?.namespace == 'hubitat' && target?.appType?.name == 'Rule Machine'
    if (target?.id?.toString() != id.toString() || !rmParent) _nrRequireEditableRule(target, id)
    toolCallAppForm(arguments + [ruleId: request.ruleId, confirm: true], 'hub_set_rule')
}

def _getAllToolDefinitions_partNativeDocuments() {
    return [[
      name: 'hub_set_rule', description: 'Read, create or update native Rule Machine rules, or use their native forms. Omit operation for help; select a write operation without confirm for its schema. Writes require confirm=true and a recent backup; partial changes can remain. Guide: set_rule_reference.',
      inputSchema: [type: 'object', additionalProperties: false, properties: [operation: [type: 'string', enum: ['read', 'create', 'update', 'form']], ruleId: [type: 'integer', minimum: 1], args: [type: 'object'], confirm: [type: 'boolean'], bestPracticeKey: [type: 'string']]]]]
}

def _readOnlyToolNames_partNativeDocuments() { [] }

def _toolDisplayMeta_partNativeDocuments() {
    [hub_set_rule: [title: 'Set Native Rule', summary: 'Read, create and update native rules or use their native editor forms.']]
}

String _ndGuide() {
    return '''## Set Rule Reference

Call hub_set_rule without operation for help, or choose a write operation without confirm to inspect its schema without changing the rule. Top-level ruleId identifies the target; args cannot override it or confirm. When mandatory guide acknowledgment is enabled, pass its key as top-level bestPracticeKey alongside operation, ruleId, args and confirm.

Read hub_set_rule(operation:"read",ruleId,args:{sections:[...]}) before editing an existing native rule; hub_get_rule returns the same document from the read-only tools, with the local variables as a localVariables list in place of the variables section. A read does not open the rule's page: it returns health, the same report hub_get_rule returns (broken from the rule's own check, brokenRows for the rows its page marks, paused, stopped, privateBoolean, structuralIssues; see builtin_app_tools_rules). The sections come from native state and typed settings, except each action, condition and trigger line's text, which is Rule Machine's current text as it draws it, markup included (a <span> around a marker, live value or result, <i> in a disabled action's line; names are not escaped, so a <...> can also be part of a name): an action row is {id, label, value} and conditions and triggers map each ID to its text. Rule Machine draws a condition or trigger whose device is gone as an empty line, so it reads "" (health.brokenRows names it by id), and such an action's label carries its marker: **Broken Action**, or **Broken Condition** for a gate, IF or wait on such a condition. Rule Machine gives no line text for a disabled rule (health.disabled): its conditions and triggers then map to null and its actions have no label. With Display current values on, the text also carries live device values. Sections: actions, conditions, triggers, expressions, variables, settings. variables and settings mask secrets as hub_get_rule does; every row that carries a marker has redacted:true, and its value must never be written back. Action IDs and order are native IDs, preserved for in-place edits; omitted parts and unknown settings remain native-owned.

For large rules, read one section with args:{sections:["settings"],cursor:"",limit:50}. Paging requires exactly one section; limit is 1..100 (default 50). The section keeps its usual map or list shape. Pass the returned top-level nextCursor into args.cursor until nextCursor is null. page returns offset, limit, total and revision, a hash of the complete section; restart if revision changes. For actions, conditions and triggers it covers the rows Rule Machine stores, not the line text, so a device event or rename does not change it; neither does an edit of an action's settings alone. Pages may contain fewer than limit rows to fit the response size cap; a row too large to send beside the health alone returns success:false with the health, never truncated. Actions retain native order, settings sort by name, and map sections sort by string key. Omit cursor and limit for an unpaged read; one too large for the response cap returns health and the parts that fit whole, pages the first part that does not (pagedSection, nextCursor) and lists the other parts that do not fit in omittedSections.

Writes require confirm=true and a recent hub backup. Automatic pre-edit recovery is enabled by default: an update captures one recovery point for its whole changes batch, and a rule form captures one before its first render and reuses it through that workflow. Recovery metadata is returned as backup, including after partial failure; capture failure stops the requested edit. Rule Machine parent creation/navigation has no existing child configuration to recover; opening the child starts its own protected workflow. hub_set_rule(operation:"update",ruleId,args:{changes:[...]},confirm:true) applies changes in order. hub_set_rule(operation:"create",args:{parentId,name,changes:[...]},confirm:true) creates a Rule-5.1 child under native Rule Machine; parentId is the installed Rule Machine app's id, which hub_list_apps(scope:"instances") lists. A failed creation can leave a native child: inspect returned ruleId and parent before retrying. A partial update can leave preceding changes committed; inspect before resubmitting. An update first reads the same health and, before any backup or write, refuses a rule that is already broken (its own broken() check), naming each marked row by kind and native id (trigger 2), or a rule whose broken flag, compiled state or marked rows cannot be read, with checkErrors saying why: repair broken rows with operation:"form" or in the Hubitat UI. A rule whose page marks rows without being broken (a condition whose device was deleted) is updated: brokenRowsBefore lists the rows marked before the write, and the write fails only if it adds a newly marked row, so it can also repair them. An expression or action that names a condition whose device is gone, or an action edit that keeps its simple condition on one (sent without condition), is refused before any backup. An action change whose action comes back marked or with no label is refused and rolled back, even when it was marked before: its results entry reads {part:"action",result:{success:false,rolledBack:true}}. An action left gated on a marked condition turns the rule's own broken() check true, so move the action to another condition, or repair or delete that condition, first. If that rollback does not verify (result.rolledBack:false in that entry, and the update reads partial:true), read the rule and repair it, or restore the pre-edit backup if one was returned. After a check that follows the writes fails, every change is on the rule: do not send them again, read the rule and repair it or restore the backup.

Each change is {part,value}. Supported parts:
- condition or trigger: {id?,capability,fields:[{name,type,value}]}. A row Rule Machine's page offers no Done for is refused as incomplete, naming its inputs that hold no value; so are an action and a new wait event. New triggers and conditions take their IDs from one count, in the order sent: after one trigger in a new rule, the first condition is 2.
- action: {id?,type,subtype,fields:[{name,type,value}],expression?:["2","AND","3"],events?,condition?}. expression is the token list itself. condition is an existing native condition ID for a Simple Conditional Action; Rule Machine's own list decides which action types can have one (Exit Rule and Delay can). An edit (with id) keeps the action's type and subtype, also for an action added earlier in the same batch; one that changes either is refused before any backup or write, and so is any edit of a row with no stored type (ELSE, END-IF, END-REP, or an ELSE-IF saved by Rule Machine's page). To change them, delete the action and add the new one without id; it is appended last, so move it with order in a later call (order cannot follow new actions in the same batch). On an active rule, pause it first with hub_call_rule(action:'pause') and resume it after the order call, so the new action cannot run outside its block in between.
- expression: {id,tokens}, id 1 or more; required: {tokens} sets the Required Expression (expression 0, which an expression change refuses). Switched on but left empty, Rule Machine runs the rule as if it had none, and updates are accepted. One left unfinished in the editor keeps the rule from running. An update to a rule with an unfinished expression, the Required Expression or an action's, is refused before any backup or write unless its batch rewrites it (the Required Expression ahead of any action change; an action's expression by its id, anywhere), edits that action with a whole new expression, or deletes the action; the backup that repair takes holds the unfinished rule, so hub_restore_backup refuses it while the rule exists.
- getWaitEvents actions accept events:[{capability,fields}] (1 through 16 native event rows); an edit preserves the event count. Duration fields remain native typed fields.
- getWaitRule actions accept expression tokens, with optional native timeout/duration fields. New IF, ELSE-IF, Repeat While (repeatActs getWhile, closed by an endRep terminator), Until (repeatActs getUntil, which closes the open Repeat itself; Rule Machine offers it inside a plain Repeat only) and Wait for Expression actions require expression tokens.
- Fields take Rule Machine's stored values, which for some flags are the inverse of what the page shows: Set Private Boolean pvTF.# false sets it True and true sets it False; pause/resume pR.# false pauses and true resumes. Read the rule's page with hub_get_app_config to confirm the wording.
- Run Custom Action (modeActs getDefinedAction) parameters are cpType1.# (number, decimal or string) with cpVal1.# (text), then cpType2.#, cpVal2.# and so on. For a hub variable, send cpType1.# number or decimal with uVar1.#:true and xVar1.# (its name) instead of cpVal1.#; a string parameter takes no variable. cpVal1.# alone, or with a new cpType1.#, goes back to a value. Number a new action's parameters from 1 without gaps. An edit keeps every parameter it does not name, also when it changes the command, and uses the stored numbers, which start at 2 for some actions made in Rule Machine's page; a parameter it adds takes the next number, 1 when the action has none. To delete a parameter, open the action with operation:"form" and submit its number in delParam.
- A Certain Time trigger's atTime# keeps only the time of day, so it runs every day whatever date the value carries. For one date, add date#:true and atDate#:"yyyy-MM-dd" (trigger capability "Certain Time (and optional date)").
- variable: {operation:create|set|delete,name,type?,value?}. Rule Machine decides which names it takes. Create types: integer,bigdecimal,boolean,string,datetime. DateTime uses native ISO text, e.g. 2026-01-01T12:30:00.000-0500; native date-only/time-only sentinels are accepted.
- terminator: {subtype:endIf|else|endRep}, closing the innermost open block first; an IF takes one ELSE. A rule with an unfinished block is saved, as in the rule editor: structuralIssues and note in the result say what is left open or left over.
- delete: {part:action|condition|trigger,id}; a condition still in use (Rule Machine lists it, a ticked Conditional Trigger, the Required Expression, an IF or wait expression or a conditional action uses it) must be detached first. Detaching and deleting can share a batch. Delete actions this way, not with Rule Machine's own delete button through operation:"form": that button also removes the isCondTrig and condTrig fields, the condition, of the trigger with the action's number, and only this change puts them back.
- order: {ids:[native action IDs]}; a complete exact permutation is required.
- A Button Rule takes conditions and actions like any rule. Its trigger 1 is its own button, which an update refuses to edit or delete, and it has no Required Expression (use an IF action). Its first condition is also number 1.

Typed fields use exact native names containing # for the allocated ID, for example logmsg.#. Expressions use existing native condition IDs and (, ), NOT, AND, OR, XOR. Omit an id to append; provide an existing native id to edit. Field names and capability/action variants require verified native contracts; not every capability-specific variant is supported. Discover native options through operation:"form" when a document contract is unavailable. Unknown fields cannot be assumed to compile correctly merely because a setting persists. A successful result establishes native model checks, typed readback, native editor diagnostics, expression-reference checks and nonbroken health with activation status; independently verify device behavior and native UI editing for the intended automation.

Example changes: [{part:"action",value:{type:"messageActs",subtype:"getLogMsg",fields:[{name:"logmsg.#",type:"textarea",value:"Document action"}]}}]. Writes render the native trigger/action/main pages, check health, submit native Done, and read subscriptions plus a fresh document (without health: the write's own checks stand for it); a document too large to send with the result is left out (documentOmitted:true), so read it by section, and a receipt still too large keeps each change's part and success and counts the subscriptions and jobs (trimmed says so). These pages can mutate native state; a document read renders none of them.

A read and a write's per-change results mask secrets as hub_get_rule does (a credential-named URL parameter, a lock code; no redacted flag on the sections; lockCodesNote and <section>Error as there). When a write's per-change results cannot be masked, each keeps only its part and success and resultsNote says why; the write's verdict and backup stand, so read the rule with hub_get_rule for its rows. A field or variable value that contains a marker from such a read, whole or inside a URL, is refused before anything is written: send the real value, or leave the field or variable out to keep the stored one.

## Native Rule Forms

hub_set_rule(operation:"form",ruleId,args:{steps:[{kind:"open"}]},confirm:true) operates an enabled Rule-5.1 or Button Rule-5.1 rule, or its Rule Machine parent; hub_set_native_app(operation:"form",appId,...) runs the same steps, with the same keys, on any other classic app. Read action variants, input names and option values from the returned forms instead of guessing them. Even open renders execute app code and can change state or cause side effects. An open's optional page names a registered native page, and from names the page that links to it, so a sub-page opened directly offers its Done back to that parent. Follow returned controls for page parameters and breadcrumbs. A create_child control creates the parent's native child type, returns createdAppId and closes the parent context; open the child separately to configure it. Apps are deleted with hub_delete_native_app.

Submit with {kind:"submit",expectPage:"last returned page",fields:{"native field name":value},activate:"returned controlId"}; without activate it saves the fields and refreshes the page. Plain buttons are listed in buttons as {title:[controlIds]}, everything else in controls. A control with a confirmation is one the hub asks the user about first: show the user that text, get their OK, then activate it with the step's confirmation set to that exact text; without it the press is refused. Control IDs tell apart native buttons that share a name, such as editing and deleting the same variable. Same-named buttons that differ only in title are one control titled with both: Rule Machine's 'Cancel editing Action / Done editing Action' closes the editor and keeps what was submitted. Form results mask the page much as hub_get_app_config does. With Hide passwords and credentials on (the default), password-typed fields and, outside a Rule Machine rule or Button Rule, text or number fields whose names look like credentials (API keys, tokens, passwords, PINs, lock codes) read the same marker (a toggle or picker reads as stored), and so do, in field values (not a choice field's option keys, which are sent back as they are), option and device labels, control titles, messages, unsupported entries and a failed step's error, a credential-named URL parameter, a URL's user:password@ password, a lock-code action's parameters (outside their own fields, those of four or more digits), a rule's credential-named local variable values and the stored value of any such field, on this page or another of the app's pages, wherever else the page prints it (a value under four characters only where it stands as a whole word, and a local's value that short not at all); with it off they read as stored, except for a per-client token. Unlike hub_get_app_config, a form does not search the page text for App Status values other than a rule's locals. Access tokens, an accessToken local's value included, follow Hide access tokens. A field whose value carries a marker has redacted:true. When a rule's local variables cannot be read the form still returns, and localVariablesError says their values are not masked in the page text. A field value that contains a marker, whole or inside a URL, is refused: send the real value, or omit the field to keep the stored one. A page with both a next page and a done page renders its Done as the _action_done control, which the hub answers by saving the page and rendering that same page again. An app without pages also shows the hub's default fields, label (the app's name) and mode[mode] (a list of mode IDs from its options), and a page's own label and mode elements are the same two fields; the hub does not always keep the label posted with mode[mode], so after such a submit the label is checked and posted again on its own when the hub put back an older one (labelRestored). A value the page's own control cannot hold (a choice or device it does not offer, text in a number box, a list where it takes one value) is refused before the request. Required fields and a number's limits are checked when the page checks them, only when a step leaves the page (Done, Next, Back or a sub-page link), so an out-of-range number can be saved by a step that stays. The rules come from the hub's own page; pageChecksNote says when they could not be read and the values went unchecked. A file-text input takes the file's text, not a path. Each submit posts the supplied settings and, as the browser does, the shown default of every other input with no stored value; a password's default is never posted, and page code can still change its own settings. args.optionsFor:["field name"] expands a device field's choices on the final returned page and, on a compact page, keeps any named field's whole option list. args.controlsFor:["controlId"] keeps each named control whole (its full title, kind and flags) in a reply shortened to fit the response limit.

A device field whose stored selection still holds devices that were deleted from the hub lists them in missingDevices, as id and label. Saving the field does not remove them. To remove them, submit removeMissingDevices:{"native field name":[ids from its missingDevices]}, with or without a Done or Next in activate; the devices that stay selected are sent again for you, unless fields gives the field a new value. An id the field does not list is refused before anything is written. The hub is checked afterwards, and success:false with the ids says that it still lists them. Only the fields of the page that is open can be cleaned, so open each page that has such a field.

A batch holds 1 through 16 steps, each using the form the step before it returned, so dependent fields require another submit after they appear. A button handler runs before its step's fields are saved, as in the browser: submit the fields it needs in an earlier step. A button without submitOnChange reloads and needs a separate field submission.

The context expires after five minutes or an app reload and keeps no messages or option labels, and of field values only the app's label and each input's default; all callers' contexts together are limited to 96 KiB and eight caller workflows, and a page that would pass that is not kept either but runs for the rest of its call, as a page too large to keep does: its step has retained:false, and when it is the last page the result has oversizedNote and notRetained with full:true, the reason (which limit), the page's field and control counts and bytes, and cachedBytes and cachedCallers (the other callers' kept pages), and the page is put in compact form only as far as the response limit needs. A full cache first gives up the kept pages of apps deleted since; a revoked client token's kept page goes with it. A page with more than 256 fields or controls, or whose kept descriptors would pass 24 KiB, still runs for the rest of the call that returned it but is not kept for a later call: its step in completed has retained:false, and when it is the last page the result has notRetained (the reason and the counts), compact:true and oversizedNote (in the minimal reply, its text ends responseLimitNote instead), and no closed:true, since the form did not close. Send the open, the submits and the Done (or Dones) that save such a page in one call; a call holds at most 16 steps, so a larger change goes in several such calls, each with its own open and Dones. A later submit is refused and says why.

A reply that would pass the response limit is shortened rather than replaced, so completed always arrives, with remainingSteps when an error stopped the steps. A reply with a page says what it left out in oversizedNote for a page not kept between calls, otherwise in responseLimitNote; the minimal reply, the last step, always says it in responseLimitNote. A reply without a page first gives the defaults reports as counts, then, as far as it must, cuts a long note or error in the middle, marking the cut in that text, before it becomes the minimal reply. compact:true means fields without descriptions; on its own it does not mean the page was dropped (notRetained does). A shortened reply can give optionCount in place of an option list of more than 32 entries (a field named in optionsFor keeps its list), valueLength in place of a long text value or a download-only file's content (which also has supported:false), defaultsPostedCount and defaultsNotPostedCount in place of the defaults reports, a page title over 360 characters and control titles cut in the middle, and controlIds (a list) in place of the controls; a control named in controlsFor keeps its title, kind and flags, and the page title is left out (page has only its name) before a named control is. A control title shows a button's state only where the app puts it there, as Room Lighting's per-mode activation buttons do at its end. When titles are cut or missing, open the page again with the controls you need named in controlsFor (at most 32, matching a reply's controlIds exactly) and read them before pressing any; when even those cannot fit, name fewer, or change the page in the hub's own UI. A reply that shortens or drops control titles, short of the minimal reply, says in its note when none of the named controlIds is on the page. For a button that switches a setting its title does not show, change that setting in the hub's own UI.

Opening another app replaces only that caller's context; reopen the previous app before submitting it again. A form submit, a native app update, a hub_set_native_app create (on the parent it creates under), a Button Rule creation that writes to the app, a rule document update or a restore drops every caller's context of that app (a submit then keeps the page it returns for its own caller); a hub variable create, rename, delete or Hub Mesh link made with hub_create_variable, hub_set_variable newName or meshSourceName, or hub_delete_variable, and a mode create, rename or delete made with hub_manage_mode, drop every caller's context of every app, since a variable or mode selector on any page lists them. A submit with no context left is refused with reopenRequired:true: open the page again. A create, rename or delete made any other way (the hub's own UI, another app) drops nothing. expectPage guards the caller's latest context, not edits in a browser, so avoid editing concurrently. After an error, completed operations stay and the last can be uncertain: inspect the app and reopen instead of replaying buttons. When an error stops the steps, partial says whether any step was attempted (an open included), reopenRequired:true means open the page again before submitting, and reopenRequired:false means no step was attempted and the kept page is still kept, so correct the submit and send it again. A call refused before its steps start (a bad argument, a disabled or protected app, or another operation already running for this caller or on this app) has neither field and changed nothing. defaultsNotPosted lists each rejected default as its name and reason, once per distinct pair. Terminal navigation closes the context without following redirects. childApps lists the app's children (appId and label): open one with its own appId instead of following a link on the page. A press that makes a child app returns its createdAppId. No script is evaluated: app JavaScript, links to other sites and other browser-only controls are listed in unsupported as {label, reason}, label being the page's own words. A link or input box that an app writes into its own text shows only as text in messages; hub_get_app_config(includeHtml:true) returns the HTML. Success means the native form operation returned, not that the app's intended runtime behavior was independently verified.'''
}
