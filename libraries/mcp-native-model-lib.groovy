library(name: "McpNativeModelLib", namespace: "mcp", author: "kingpanther13", description: "Native rule semantic compiler.")

// The action methods that open a block, and those that continue or close one, each with its name and the block it needs.
@groovy.transform.Field static final Map NM_BLOCK_OPENS = [getIfThen: 'IF', getRepeat: 'repeat', getWhile: 'repeat']
@groovy.transform.Field static final Map NM_BLOCK_ROWS = [getElse: ['ELSE', 'IF'], getElseIf: ['ELSE-IF', 'IF'], getEndIf: ['END-IF', 'IF'], getEndRepeat: ['END-REP', 'repeat'], getUntil: ['Until', 'repeat']]

private String _nmId(Object value, boolean allowZero = false) {
    if (!_nmCanonicalId(value) || value.toString().toInteger() < (allowZero ? 0 : 1)) throw new IllegalArgumentException("A ${allowZero ? 'native row ID of 0 or more' : 'positive native row ID'} is required, written as a plain number with no sign or leading zero".toString())
    value.toString()
}

// An integer row id in the one spelling Rule Machine keys rows by; isInteger() because ten digits can exceed int's range.
private boolean _nmCanonicalId(Object value) { value != null && value.toString() ==~ /0|[1-9]\d{0,9}/ && value.toString().isInteger() }

private Object _nmEntry(Map values, String id) {
    values?.find { key, value -> key.toString() == id }?.value
}

private List _nmFields(List fields, String id) {
    if (fields == null) throw new IllegalArgumentException('Typed fields are required')
    List result = fields.collect { row ->
        if (!(row instanceof Map) || !(row.name instanceof String) || !row.name.contains('#') || !(row.type instanceof String) || !row.containsKey('value') || row.keySet().any { !(it in ['name', 'type', 'value']) }) {
            throw new IllegalArgumentException('Fields require native name templates containing #, type and value')
        }
        _nrCheckSettingRow(row)
        [name: row.name.replace('#', id), type: row.type, value: row.value]
    }
    if (result.collect { it.name }.unique().size() != result.size()) throw new IllegalArgumentException('Native inputs must not be repeated')
    result
}

private void _nmCollectInputs(Object node, Map inputs) {
    if (node instanceof Map) {
        if (node.element == 'input' && node.name instanceof String && node.type instanceof String && !inputs.containsKey(node.name)) inputs.put(node.name, node)
        ['sections', 'input', 'body', 'children'].each { key ->
            def child = node.get(key)
            if (child instanceof Map || child instanceof List) _nmCollectInputs(child, inputs)
        }
    } else if (node instanceof List) node.each { child -> if (child instanceof Map || child instanceof List) _nmCollectInputs(child, inputs) }
}

Map _nmValidateInputs(Object page, List fields) {
    Map inputs = [:]
    if (page instanceof Map) _nmCollectInputs(page, inputs)
    List errors = []
    fields.each { row ->
        def descriptor = inputs.get(row.name)
        String reason = null
        if (!(page instanceof Map)) reason = 'native page did not return input descriptors'
        else if (!(descriptor instanceof Map)) reason = 'input is not exposed by the native page; dependent-field authoring requires an intermediate native render'
        else {
            if (descriptor.type != row.type) reason = "expected native type '${descriptor.type}', received '${row.type}'".toString()
            else if (descriptor.containsKey('multiple') && !(descriptor.multiple instanceof Boolean)) reason = 'native input cardinality metadata is unsupported'
            else if (!descriptor.containsKey('multiple') && row.value instanceof List) reason = 'native list cardinality is not exposed'
            else if (descriptor.containsKey('multiple') && descriptor.multiple != (row.value instanceof List)) reason = descriptor.multiple ? 'native input requires a list' : 'native input requires a scalar'
            else {
                try { _nrValidateInput([:] + descriptor + [multiple: descriptor.multiple == true], row.value) }
                catch (Exception failure) { reason = failure.message ?: 'native descriptor validation failed' }
            }
        }
        if (reason != null) errors << [field: row.name, error: "Native field '${row.name}': ${reason}".toString()]
    }
    [success: errors.isEmpty(), error: errors ? errors.get(0).error : null, fieldErrors: errors, verifiedFields: fields.findAll { row -> !errors.any { it.field == row.name } }.collect { it.name }]
}

private Map _nmWriteExposed(Long ruleId, List fields, List selectors, Object page, Closure render, Closure advance = null) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (fields.collect { it.name }.unique().size() != fields.size()) throw new IllegalArgumentException('Native inputs must not be repeated')
        List pending = new ArrayList(fields)
        while (pending) {
            Map inputs = [:]
            if (page instanceof Map) _nmCollectInputs(page, inputs)
            List selectorRows = pending.findAll { it.name in selectors }
            if (selectorRows) {
                Map saved = _nrSettings(ruleId, selectorRows.collect { it.name })
                for (Object row in selectorRows) {
                    if (!inputs.containsKey(row.name)) {
                        def prior = saved.get(row.name)
                        if (prior?.type == row.type && _nrComparableSetting(row.type, prior.value) == _nrComparableSetting(row.type, row.value)) pending.remove(row)
                    }
                }
                selectorRows = pending.findAll { it.name in selectors }
            }
            if (!pending) break
            List batch = []
            for (Object descriptor in inputs.values()) {
                def row = pending.find { it.name == descriptor.name && (!selectorRows || it.name in selectors) }
                if (row != null) {
                    batch << row
                    if (descriptor.submitOnChange == true || row.name in selectors) break
                }
            }
            if (!batch && !selectorRows && advance != null) {
                Map opened = advance.call(pending)
                if (opened?.error) return [success: false, partial: true, error: opened.error, fieldErrors: []]
                if (opened) { page = opened.page; continue }
            }
            Map validation = _nmValidateInputs(page, batch ?: pending)
            if (!batch || validation.success != true) return [success: false, partial: true, error: validation.error ?: 'Native inputs are not exposed; no authoring progress is possible', fieldErrors: validation.fieldErrors]
            Map written = _nrWriteSettings(ruleId, batch)
            if (written.success != true) return [success: false, partial: true, settings: written, error: (written.error ? "Writing ${written.attempted.join(', ')} failed; settings.error has the hub's message" :
                written.attempted ? "Rule Machine did not keep ${written.rejected.join(', ')} as sent" : "${written.rejected.join(', ')} was not written: the rule stores it with another type").toString()]
            pending.removeAll(batch)
            page = render.call()
        }
        [success: true, page: page]
    }.call(null)
}

// Run Custom Action shows one parameter at a time. Closes the open one and goes to the lowest numbered parameter still
// to be written: [page] that shows a pending field, [error], or null when a parameter is not what is missing. A stored
// parameter is picked by number; a new one gets the number Rule Machine gives it.
private Map _nmOpenParameter(Long ruleId, String id, List pending, Map stored, Closure render) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map inputs = [:]
        Closure look = { Object page ->
            inputs.clear()
            if (page instanceof Map) _nmCollectInputs(page, inputs)
            pending.any { inputs.containsKey(it.name) } ? [page: page] : null
        }
        Map found = look.call(_nmCloseParameter(ruleId, render))
        List waiting = pending.findAll { it.name ==~ /(?:cpType|cpVal|uVar|xVar)\d{1,4}\..*/ }
        if (found || !waiting) return found
        Closure number = { row -> row.name.replaceAll(/\..*|\D/, '').toInteger() }
        Map next = waiting.min(number)
        int slot = number.call(next)
        if (stored.containsKey("cpType${slot}.${id}".toString())) {
            // A new parameter left open in the native form keeps the stored ones from being picked.
            if (inputs.containsKey('cancelParam')) {
                _nrHandle(ruleId).appButtonHandler('cancelParam')
                render.call()
            }
            Map chosen = _nrWriteSettings(ruleId, [[name: 'editParam', type: 'enum', value: slot.toString()]])
            if (chosen.success != true) return [error: "Rule Machine did not open parameter ${slot} for editing: ${chosen.error ?: chosen.reason ?: 'the choice was not saved'}".toString()]
            found = look.call(render.call())
        } else if (inputs.containsKey('moreParams')) {
            _nrHandle(ruleId).appButtonHandler('moreParams')
            found = look.call(render.call())
        }
        String offered = inputs.keySet().find { it ==~ /cpType\d+\..*/ }
        if (found || !offered) return found
        [error: "Rule Machine does not offer '${next.name}', it offers '${offered}'. Number a new action's parameters from 1 without gaps; in an edit, use the stored numbers, or the offered one to add a parameter. Each parameter takes cpType with cpVal, or cpType number or decimal with uVar true and xVar, not both; cpVal alone goes from a variable back to a value".toString()]
    }.call(null)
}

// Rule Machine closes a new parameter on the render after its value lands, and an edited one on its doneParams button.
// Returns the last page. Throws, for the caller to roll back, when the type shown takes no variable and one is stored.
private Object _nmCloseParameter(Long ruleId, Closure render) {
    def page = render.call()
    Map inputs = [:]
    if (page instanceof Map) _nmCollectInputs(page, inputs)
    if (!inputs.containsKey('doneParams')) return page
    // A type that takes no variable shows no uVar, and Rule Machine then runs the command without the parameter.
    String type = inputs.keySet().find { it ==~ /cpType\d+\..*/ }
    String variable = type?.replace('cpType', 'uVar')
    if (type && !inputs.containsKey(variable) && _nrSettings(ruleId, [variable]).get(variable)?.value?.toString() == 'true') {
        String slot = type.replaceAll(/\..*|\D/, '')
        throw new IllegalStateException("Parameter ${slot} is set from a hub variable, which its new type does not take: send cpVal${slot}.# with the type".toString())
    }
    _nrHandle(ruleId).appButtonHandler('doneParams')
    render.call()
}

// Rule Machine saves a parameter that has a type and no value, and then runs the command without it. Returns the first
// such parameter among the fields sent.
private String _nmEmptyParameter(Long ruleId, String id, List fields) {
    Map saved = _nmSettingsInventory(ruleId)
    fields.findAll { it.name ==~ /(?:cpType|uVar)\d+\..*/ }.collect { it.name.replaceAll(/\..*|\D/, '') }.find { slot ->
        String source = saved.get("uVar${slot}.${id}".toString())?.value?.toString() == 'true' ? 'xVar' : 'cpVal'
        !saved.get("${source}${slot}.${id}".toString())?.value?.toString()
    }
}

private void _nmTokens(List tokens, Map conditions) {
    if (!tokens) throw new IllegalArgumentException('An expression must contain an operand')
    boolean operand = true
    int depth = 0
    tokens.each { token ->
        String text = token?.toString()
        if (operand) {
            if (text == '(') depth++
            else if (text == 'NOT') { /* A unary operator still needs an operand. */ }
            else {
                if (text == null || !text.isInteger() || text.toInteger() <= 0 || !_nmEntry(conditions, text)?.toString()?.trim()) throw new IllegalArgumentException('Expression references an unknown condition')
                operand = false
            }
        } else if (text == ')') {
            if (--depth < 0) throw new IllegalArgumentException('Expression parentheses are misordered')
        } else if (text in ['AND', 'OR', 'XOR']) operand = true
        else throw new IllegalArgumentException('Expression requires a binary operator')
    }
    if (operand || depth != 0) throw new IllegalArgumentException('Expression is incomplete or parentheses are unmatched')
}

Map _nmSetExpression(Long ruleId, Object expressionId, List tokens) {
    String id = _nmId(expressionId, true)
    Map before = _nrState(ruleId)
    _nmTokens(tokens, before.capabsfalse instanceof Map ? before.capabsfalse : [:])
    Map expressions = before.eval instanceof Map ? [:] + before.eval : [:]
    Object priorKey = expressions.keySet().find { it.toString() == id }
    boolean existed = priorKey != null
    Object original = existed && expressions.get(priorKey) instanceof List ? new ArrayList(expressions.get(priorKey)) : expressions.get(priorKey)
    Object key = existed ? priorKey : id
    expressions.put(key, new ArrayList(tokens))
    _nrStatePatch(ruleId, [eval: expressions])
    String error = null
    boolean verified = false
    try {
        def nativeError = _nrHandle(ruleId).checkTokens(id)
        error = nativeError?.toString()
        Map after = _nrState(ruleId)
        verified = nativeError instanceof String && nativeError == '' && _nmEntry(after.eval instanceof Map ? after.eval : [:], id) == tokens
        if (!verified && !error) error = 'Native expression did not persist'
    } catch (Exception failure) {
        Map saved = [:]
        try { saved = _nmSettingsInventory(ruleId) } catch (Exception unread) { /* the failure's text is then masked without the rule's lock codes */ }
        error = _nmFailureLogged(ruleId, "Native expression ${id} change failed for rule ${ruleId}".toString(), failure, saved, []) ?: 'Native expression validation failed'
    }
    if (!verified) {
        Map fresh = _nrState(ruleId)
        Map rollback = fresh.eval instanceof Map ? [:] + fresh.eval : [:]
        rollback.keySet().findAll { it.toString() == id }.each { rollback.remove(it) }
        if (existed) rollback.put(priorKey, original)
        _nrStatePatch(ruleId, [eval: rollback])
        Map restored = _nrState(ruleId)
        boolean kept = existed ? _nmEntry(restored.eval instanceof Map ? restored.eval : [:], id) == original : !(restored.eval instanceof Map && restored.eval.keySet().any { it.toString() == id })
        return [success: false, expressionId: id, error: error, originalPreserved: kept, partial: !kept]
    }
    [success: true, expressionId: id, tokens: tokens]
}

Map _nmSetRequired(Long ruleId, List tokens) {
    Map before = _nrState(ruleId)
    _nmTokens(tokens, before.capabsfalse instanceof Map ? before.capabsfalse : [:])
    Map enabled = _nrWriteSettings(ruleId, [[name: 'useST', type: 'bool', value: true]])
    if (enabled.success != true) return [success: false, partial: enabled.partial ?: false, settings: enabled]
    _nrHandle(ruleId).STPage([:])
    Map expression = _nmSetExpression(ruleId, '0', tokens)
    if (expression.success != true) return [success: false, partial: true, expression: expression]
    List operands = tokens.findAll { it.toString().isInteger() }.collect { it.toString().toInteger() }.unique()
    Map fresh = _nrState(ruleId)
    Map first = fresh.firstR instanceof Map ? [:] + fresh.firstR : [:]
    first.put('0', false)
    _nrStatePatch(ruleId, [predCapabs: operands, firstR: first, hasRule: true])
    _nrHandle(ruleId).STPage([:])
    _nrStatePatch(ruleId, [doneST: true])
    _nrHandle(ruleId).STPage([:])
    Map pages = _nrRulePages(ruleId)
    [pages.primary, pages.actions].unique().each { page -> _nrPage(ruleId, page) }
    Map after = _nrState(ruleId)
    Map settings = _nrSettings(ruleId, ['useST'])
    boolean predicate = after.hasPredicate == true && _nmEntry(after.eval instanceof Map ? after.eval : [:], '0') == tokens
    boolean bound = after.predCapabs instanceof List && after.predCapabs.collect { it.toString() }.sort() == operands.collect { it.toString() }.sort()
    boolean persisted = settings.get('useST')?.type == 'bool' && _nrComparableSetting('bool', settings.get('useST')?.value) == 'true'
    boolean verified = predicate && bound && persisted
    [success: verified, partial: !verified, expressionId: '0', tokens: tokens, predicateVerified: predicate && bound, settingsVerified: persisted, verificationNeeded: !verified]
}

private boolean _nmDateTimeValue(Object value) {
    if (!(value instanceof String) || !(value ==~ /(?:\d{4}-\d{2}-\d{2})T(?:\d{2}:\d{2}:\d{2}\.\d{3})(?:Z|[+-]\d{4})/)) return false
    String normalized = value
    // RM uses these sentinels for time-only and date-only variables.
    if (normalized.startsWith('9999-99-99')) normalized = '2000-01-01' + normalized.substring(10)
    if (normalized.endsWith('T99:99:99.999-9999')) normalized = normalized.take(10) + 'T00:00:00.000+0000'
    if (normalized.endsWith('Z')) normalized = normalized.take(normalized.size() - 1) + '+0000'
    String offset = normalized.substring(normalized.size() - 5)
    if (!(offset ==~ /[+-](?:[01]\d|2[0-3])[0-5]\d/)) return false
    try {
        def zone = TimeZone.getTimeZone('GMT' + offset)
        return Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", normalized).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ", zone) == normalized
    } catch (Exception ignored) { return false }
}

private void _nmLocalValue(String type, Object value) {
    boolean valid = false
    switch (type) {
        case 'integer': valid = value instanceof Number && value.toString().isBigDecimal() && new BigDecimal(value.toString()).stripTrailingZeros().scale() <= 0; break
        case 'bigdecimal': valid = value instanceof Number && value.toString().isBigDecimal(); break
        case 'boolean': valid = value instanceof Boolean; break
        case 'string': valid = value instanceof String; break
        case 'datetime': valid = _nmDateTimeValue(value); break
        default: throw new IllegalArgumentException('Unsupported native local variable type')
    }
    if (!valid) throw new IllegalArgumentException('Local variable value does not match its native type')
}

Map _nmLocal(Long ruleId, String operation, String name = null, Object value = null, String type = null) {
    if (!(operation in ['list', 'get', 'create', 'set', 'delete'])) throw new IllegalArgumentException('Unsupported local operation')
    if (operation != 'list' && (!(name instanceof String) || !name || name != name.trim())) throw new IllegalArgumentException('A valid local variable name is required')
    def handle = _nrHandle(ruleId)
    def allBefore = handle.getAllLocalVars()
    if (operation == 'list') return [success: allBefore instanceof Map, localVariables: allBefore]
    if (!(allBefore instanceof Map)) throw new IllegalStateException('Native local variables are unavailable')
    def before = handle.getLocalVar(name)
    if (allBefore.containsKey(name) != (before instanceof Map)) throw new IllegalStateException('Native local variable reads disagree')
    if (operation == 'get') return [success: before instanceof Map, variable: before]
    if (operation == 'create') {
        if (before != null) throw new IllegalArgumentException('Local variable already exists')
        _nmLocalValue(type, value)
        handle.createLocalVar(name, value, type)
    } else {
        if (!(before instanceof Map)) throw new IllegalArgumentException('Local variable does not exist')
        if (operation == 'set') { _nmLocalValue(before.type?.toString(), value); handle.setLocalVar(name, value) }
        else handle.deleteLocalVar(name)
    }
    def after = _nrHandle(ruleId).getLocalVar(name)
    def allAfter = _nrHandle(ruleId).getAllLocalVars()
    def inventoryRow = allAfter instanceof Map ? allAfter.get(name) : null
    boolean verified = allAfter instanceof Map && (operation == 'delete' ? after == null && !allAfter.containsKey(name) : after instanceof Map && inventoryRow instanceof Map && inventoryRow.type == after.type && inventoryRow.value == after.value && after.name == name && after.value == value && after.type == (operation == 'create' ? type : before.type))
    [success: verified, partial: !verified, deleted: operation == 'delete' && verified, variable: after, verificationNeeded: !verified]
}

private void _nmRestoreSettings(Long ruleId, Map savedSettings) {
    Map current = _nmSettingsInventory(ruleId)
    current.keySet().findAll { !savedSettings.containsKey(it) }.each { name -> _nrHandle(ruleId).removeSetting(name) }
    List restore = []
    savedSettings.each { name, original ->
        if (current.get(name) != original) {
            if (current.get(name)?.type != original.type) _nrHandle(ruleId).removeSetting(name)
            def value = original.value
            if (_nrIsDeviceType(original.type)) {
                List devices = original.deviceList instanceof Map ? original.deviceList.keySet().collect { it.toString() } : []
                value = original.multiple == true ? devices : (devices ? devices.get(0) : null)
            } else if (original.multiple == true && value instanceof String) value = new groovy.json.JsonSlurper().parseText(value)
            if (value == null) throw new IllegalStateException("Cannot restore empty native setting '${name}'")
            restore << [name: name, type: original.type, value: value]
        }
    }
    if (restore && _nrWriteSettings(ruleId, restore).success != true) throw new IllegalStateException('Native setting restoration failed')
}

private void _nmRefreshHealth(Long ruleId, Map baseline) {
    def labels = _nrHandle(ruleId).actionLabelText()
    def validated = _nrHandle(ruleId).broken()
    if (!(labels instanceof String) || !(validated instanceof Boolean)) throw new IllegalStateException('Native row health could not be validated after cancellation')
    def raw = hubInternalGet("/app/ruleBuilderJson/${ruleId}")
    def health = raw instanceof Map ? raw : new groovy.json.JsonSlurper().parseText(raw?.toString() ?: '{}')
    if (!(health instanceof Map) || !(health.broken instanceof Boolean)) throw new IllegalStateException('Native row health could not be verified after cancellation')
    if (validated != (baseline.broken == true) || health.broken != validated) throw new IllegalStateException('Native row health was not restored after cancellation')
}

// Rule Machine's current text for one trigger, condition or action line, returned unchanged, markup included: names are
// not escaped, so no pattern can tell a tag from a name. Rule Machine stores a line's text only when the line is edited,
// so the stored text goes stale when a device is renamed. A trigger or condition whose device is gone is
// drawn empty. Null when Rule Machine gives no text, as for a disabled rule.
def _nmLineText(handle, kind, line) {
    return { wrapped ->
        def drawn = null
        try { drawn = kind == 'action' ? handle.thisActionLabel(line) : handle.conditionLabelN(line, kind == 'trigger') }
        catch (Exception unread) { return null }
        drawn instanceof CharSequence ? drawn.toString() : null
    }.call(null)
}

// Rule Machine sets state.broken when an action's label method, or a condition in its IF or wait expression, renders
// nothing. A simple conditional action whose condition renders nothing only draws a **Broken Condition** status span,
// so that span is checked too. The flag is cleared first so only this row can raise it, then restored. Returns null
// for a healthy label, 'marked' when Rule Machine flagged or marked the row, and 'empty' when the label drew nothing.
private String _nmActionLabel(Long ruleId, String id) {
    Map before = _nrState(ruleId)
    List keys = ['actLabelIndent', 'nestedLabel', 'inIf', 'inRepeat', 'broken']
    Map format = before.findAll { key, value -> key in keys }
    if (format.nestedLabel instanceof List) format.put('nestedLabel', new ArrayList(format.nestedLabel))
    def label
    boolean broken
    try {
        _nrStatePatch(ruleId, [broken: false])
        label = _nrHandle(ruleId).thisActionLabel(id)
        broken = _nrState(ruleId).broken == true
    } finally { _nrStatePatch(ruleId, format, keys.findAll { !format.containsKey(it) }) }
    if (!(label instanceof String) || !label.trim()) return 'empty'
    broken || (label =~ /<span\b[^>]*>\s*\*\*Broken [^*]+\*\*\s*<\/span>/).find() ? 'marked' : null
}

private Map _nmRejectEdit(Long ruleId, String id, Map baseline, Map savedSettings, List fields, List keys, Map entries, Closure cancel, Map failure) {
    String cleanupError = null
    boolean verified = false
    try {
        boolean consumed = cancel.call() == true
        _nmRestoreSettings(ruleId, savedSettings)
        Map current = _nrState(ruleId)
        Map values = baseline.findAll { key, value -> key in keys }
        List remove = keys.findAll { !baseline.containsKey(it) }
        entries.each { name, targets ->
            Map original = baseline.get(name) instanceof Map ? baseline.get(name) : [:]
            Map restored = current.get(name) instanceof Map ? [:] + current.get(name) : [:]
            targets.each { target ->
                restored.keySet().findAll { it.toString() == target }.each { restored.remove(it) }
                def priorKey = original.keySet().find { it.toString() == target }
                if (priorKey != null) restored.put(priorKey, original.get(priorKey))
            }
            if (restored || baseline.containsKey(name)) values.put(name, restored)
            else remove << name
        }
        _nrStatePatch(ruleId, values, remove)
        // Read before the health check draws the rows, which sets Rule Machine's own drawing flags again.
        Map fresh = _nrState(ruleId)
        _nmRefreshHealth(ruleId, baseline)
        verified = consumed && _nmSettingsInventory(ruleId) == savedSettings && keys.every { key -> fresh.containsKey(key) == baseline.containsKey(key) && fresh.get(key) == baseline.get(key) } && entries.every { name, targets ->
            Map actual = fresh.get(name) instanceof Map ? fresh.get(name) : [:]
            Map original = baseline.get(name) instanceof Map ? baseline.get(name) : [:]
            targets.every { target -> actual.keySet().any { it.toString() == target } == original.keySet().any { it.toString() == target } && _nmEntry(actual, target) == _nmEntry(original, target) }
        }
        if (!verified) {
            cleanupError = 'Native row cancellation or restoration could not be verified'
            mcpLog('warn', 'rm-native', "Rule ${ruleId} row ${id}: ${cleanupError}".toString())
        }
    } catch (Exception cleanupFailure) {
        cleanupError = _nmFailureLogged(ruleId, "Rule ${ruleId} row ${id} cleanup failed".toString(), cleanupFailure, savedSettings, fields) ?: 'Native row cleanup failed'
    }
    failure + [success: false, id: id, error: failure.error ?: cleanupError ?: 'Native row authoring failed', fieldErrors: failure.fieldErrors ?: [], partial: !verified, rolledBack: verified,
     cleanupError: cleanupError, verificationNeeded: !verified]
}

private Map _nmRejectCondition(Long ruleId, boolean trigger, boolean editing, String id, Map baseline, Map savedSettings, List fields, Closure render, Map failure) {
    String collection = trigger ? 'capabstrue' : 'capabsfalse'
    List keys = ([collection, 'ndx', 'hasAll', 'moreCond', 'editCond', 'capabDone', 'cancelCapab', 'updatingTrig', 'hasConditions', 'isPredicate', 'predCapabs', "hhmmss${id}".toString()] + fields.collect { it.name }).unique()
    Closure cancel = { unused ->
        Map context = [hasAll: false]
        if (editing) context.editCond = id
        else { context.moreCond = true; context.ndx = id.toInteger() }
        _nrStatePatch(ruleId, context, editing ? ['moreCond'] : ['editCond'])
        _nrHandle(ruleId).appButtonHandler('cancelCapab')
        render.call()
        _nrState(ruleId).cancelCapab != true
    }
    _nmRejectEdit(ruleId, id, baseline, savedSettings, fields, keys, [:], cancel, failure)
}

private Map _nmRejectAction(Long ruleId, String id, Map baseline, Map savedSettings, List fields, Closure render, Map failure) {
    Map current = _nrState(ruleId)
    List expressionIds = []
    def prior = _nmEntry(baseline.actions instanceof Map ? baseline.actions : [:], id)
    if (prior instanceof Map && prior.rule != null) expressionIds << prior.rule.toString()
    if (current.ruleNdx != null) expressionIds << current.ruleNdx.toString()
    if (current.eval instanceof Map) expressionIds.addAll(current.eval.keySet().findAll { key -> !(baseline.eval instanceof Map) || !baseline.eval.containsKey(key) }.collect { it.toString() })
    List keys = (['actions', 'actionList', 'capabsfalse', 'capabstrue', 'eval', 'predCapabs', 'isPredicate', 'hasPredicate', 'ndx', 'actNdx', 'ruleNdx', 'waitCondNdx',
                 'doActN', 'editAct', 'editIf', 'editToken', 'action', 'actionDone', 'actionCancel', 'hasDevice', 'hasCondition', 'hasCompleteRule',
                 'hasAll', 'hasRule', 'capabDone', 'capabActDone', 'inSimpleCond', 'simpleCond', 'inIf', 'inRepeat', 'hasWhileRule', 'needRuleButtons',
                 'needWaitButtons', 'needWaitDone', 'needWaitCancel', 'anotherWait', 'doneWaitEvents', 'moreCond', 'editCond',
                 'paramsDone', 'editParam', "paramNdx.${id}".toString()] + fields.collect { it.name }).unique()
    Closure cancel = { unused ->
        _nrHandle(ruleId).appButtonHandler('actionCancel')
        render.call()
        _nrState(ruleId).actionCancel != true
    }
    _nmRejectEdit(ruleId, id, baseline, savedSettings, fields, keys,
        [firstR: expressionIds.unique(), waitNdx: [".${id}".toString()], waitDone: [".${id}".toString()]], cancel, failure)
}

// Rule Machine offers a row's Done once the row is complete. Null when page offers it, else the refusal, naming the
// row's own inputs that hold no value yet.
private String _nmIncomplete(Long ruleId, Object page, String id, String done = 'hasAll') {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        Map inputs = [:]
        _nmCollectInputs(page, inputs)
        if (inputs.containsKey(done)) return null
        Map stored = _nmSettingsInventory(ruleId)
        List empty = inputs.findAll { name, input -> name ==~ /[A-Za-z]+_?${id}/ && !(input.type in ['bool', 'button']) && !stored.get(name)?.value?.toString() && !stored.get(name)?.deviceList }.keySet().toList()
        "Rule Machine does not offer Done for this row, so it is incomplete${empty ? "; without a value: ${empty.collect { "${it} (${inputs.get(it).type})" }.join(', ')}" : ''}".toString()
    }.call(null)
}

Map _nmUpsertCondition(Long ruleId, boolean trigger, Map row) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (row == null || row.keySet().any { !(it in ['id', 'capability', 'fields']) } || !(row.capability instanceof String) || !row.capability.trim()) throw new IllegalArgumentException('A capability and typed fields are required')
        Map before = _nrState(ruleId)
        String collection = trigger ? 'capabstrue' : 'capabsfalse'
        Map prior = before.get(collection) instanceof Map ? [:] + before.get(collection) : [:]
        boolean editing = row.containsKey('id')
        String id = _nmId(editing ? row.id : before.ndx)
        if (editing && !_nmEntry(prior, id)?.toString()?.trim()) throw new IllegalArgumentException('Native row does not exist')
        if (!editing && prior.keySet().any { it.toString() == id }) throw new IllegalArgumentException('Native allocation slot is already occupied')
        List fields = _nmFields(row.get('fields') as List, id)
        String selector = trigger ? "tCapab${id}".toString() : "rCapab_${id}".toString()
        if (fields.any { it.name == selector }) throw new IllegalArgumentException('Capability selector must not be repeated in fields')
        List settings = [[name: selector, type: 'enum', value: row.capability]] + fields
        Map savedSettings = _nmSettingsInventory(ruleId)
        Map baseline = [:] + before
        if (before.containsKey(collection)) baseline.put(collection, prior)
        if (before.predCapabs instanceof List) baseline.predCapabs = new ArrayList(before.predCapabs)
        // Native condition pages only expose edits in the row's predicate group.
        boolean predicate = !trigger && editing && before.predCapabs instanceof List && before.predCapabs.any { it?.toString() == id }
        Closure render = { unused -> trigger ? _nrHandle(ruleId).selectTriggers() : _nrHandle(ruleId).selectConditions([pred: predicate]) }
        try {
            Map context = [hasAll: false]
            if (editing) context.editCond = id
            else { context.moreCond = true; context.ndx = id.toInteger() }
            _nrStatePatch(ruleId, context, editing ? ['moreCond'] : ['editCond'])
            Map inputValidation = _nmWriteExposed(ruleId, settings, [selector], render.call(), render)
            if (inputValidation.success != true) return _nmRejectCondition(ruleId, trigger, editing, id, baseline, savedSettings, settings, render, inputValidation)
            String incomplete = _nmIncomplete(ruleId, inputValidation.page, id)
            if (incomplete) return _nmRejectCondition(ruleId, trigger, editing, id, baseline, savedSettings, settings, render, [error: incomplete])
            _nrStatePatch(ruleId, [hasAll: true])
            render.call()
            Map after = _nrState(ruleId)
            if (predicate && after.predCapabs != baseline.predCapabs) {
                // Editing a predicate must not add a second binding with a different ID type.
                _nrStatePatch(ruleId, [predCapabs: new ArrayList(baseline.predCapabs)])
                after = _nrState(ruleId)
            }
            boolean membership = !predicate || after.predCapabs == baseline.predCapabs
            def label = _nmEntry(after.get(collection) instanceof Map ? after.get(collection) : [:], id)
            Map echoed = _nrSettings(ruleId, settings.collect { it.name })
            boolean persisted = settings.every { echoed.get(it.name)?.type?.toString() == it.type && _nrComparableSetting(it.type, echoed.get(it.name)?.value) == _nrComparableSetting(it.type, it.value) }
            // Only Rule Machine's status span marks a row: a device can be labelled **Broken Pipe** (_nmActionLabel's test).
            boolean compiled = label instanceof String && label.trim() && !(label =~ /<span\b[^>]*>\s*\*\*Broken [^*]+\*\*\s*<\/span>/)
            if (!(compiled && persisted && membership)) return _nmRejectCondition(ruleId, trigger, editing, id, baseline, savedSettings, settings, render,
                [error: compiled ? 'Native input persistence failed' : 'Native row did not compile a valid label', compiledLabel: label?.toString()])
            [success: true, id: id, label: label, partial: false, settingsVerified: true]
        } catch (Exception failure) {
            String error = _nmFailureLogged(ruleId, "Native ${trigger ? 'trigger' : 'condition'} change failed for rule ${ruleId}".toString(), failure, savedSettings, settings)
            _nmRejectCondition(ruleId, trigger, editing, id, baseline, savedSettings, settings, render, [error: error ?: 'Native row authoring failed'])
        }
    }.call(null)
}

Map _nmUpsertAction(Long ruleId, Map row) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (row == null || row.keySet().any { !(it in ['id', 'type', 'subtype', 'fields', 'expression', 'events', 'condition']) } || !(row.type instanceof String) || !row.type.trim() || !(row.subtype instanceof String) || !row.subtype.trim()) throw new IllegalArgumentException('Action type, subtype and typed fields are required')
        boolean waitEvents = row.subtype == 'getWaitEvents'
        boolean waitRule = row.subtype == 'getWaitRule'
        boolean ownDone = waitRule || row.subtype == 'getUntil'
        if (row.subtype.toString().toLowerCase().contains('wait') && !waitEvents && !waitRule) throw new IllegalArgumentException('Unsupported native wait action')
        if (waitEvents) {
            if (!(row.events instanceof List) || row.events.empty || row.events.size() > 16) throw new IllegalArgumentException('Wait actions require between one and sixteen events')
            row.events.each { event ->
                if (!(event instanceof Map) || event.keySet().any { !(it in ['capability', 'fields']) } || !(event.capability instanceof String) || !event.capability.trim()) throw new IllegalArgumentException('Wait events require a capability and typed fields')
                List preview = _nmFields(event.get('fields') as List, '-1')
                if (preview.any { it.name == 'tCapab-1' } || preview.collect { it.name }.unique().size() != preview.size()) throw new IllegalArgumentException('Wait fields must not repeat selectors or native inputs')
            }
        } else if (row.containsKey('events')) throw new IllegalArgumentException('Only Wait for Events accepts event rows')
        Map before = _nrState(ruleId)
        List priorOrder = before.actionList instanceof List ? before.actionList.collect { it.toString() } : []
        boolean editing = row.containsKey('id')
        String id = _nmId(editing ? row.id : before.actNdx)
        def prior = _nmEntry(before.actions instanceof Map ? before.actions : [:], id)
        if (editing && !(prior instanceof Map)) throw new IllegalArgumentException('Native action does not exist')
        if (!editing && prior != null) throw new IllegalArgumentException('Native action allocation slot is already occupied')
        if (waitEvents && editing && (!(prior.wait instanceof List) || prior.wait.size() != row.events.size())) throw new IllegalArgumentException('Editing waits currently requires the existing event count')
        if (!editing && row.subtype in ND_EXPRESSION_SUBTYPES && !row.containsKey('expression')) throw new IllegalArgumentException('New expression actions require expression tokens')
        String expectedExpressionId = null
        if (row.containsKey('expression')) {
            if (!(row.subtype in ND_EXPRESSION_SUBTYPES)) throw new IllegalArgumentException('Unsupported native expression action')
            _nmTokens(row.expression as List, before.capabsfalse instanceof Map ? before.capabsfalse : [:])
        }
        String conditionId = row.containsKey('condition') ? _nmId(row.condition) : (editing && prior.cond ? prior.cond.toString() : null)
        if (row.containsKey('condition')) {
            _nmTokens([conditionId], before.capabsfalse instanceof Map ? before.capabsfalse : [:])
            if (row.containsKey('expression')) throw new IllegalArgumentException('An action takes a simple condition or an expression, not both')
        }
        List fields = _nmFields(row.get('fields') as List, id)
        if (fields.any { it.name in ["actType.${id}".toString(), "actSubType.${id}".toString()] }) throw new IllegalArgumentException('Action selectors must not be repeated')
        List settings = [[name: "actType.${id}".toString(), type: 'enum', value: row.type], [name: "actSubType.${id}".toString(), type: 'enum', value: row.subtype]] + fields
        String editToken = 'N'
        if (editing) {
            // As the row's own button sends it: true for IF and the Repeats with an expression, false for ELSE-IF and
            // Wait for Expression.
            boolean expressionAction = prior.method in ['getIfThen', 'getWhile', 'getUntil']
            editToken = "${id}.${conditionId ?: 0}.${expressionAction}".toString()
        }
        Map savedSettings = _nmSettingsInventory(ruleId)
        Map baseline = [:] + before
        ['actions', 'actionList', 'capabsfalse', 'capabstrue', 'eval', 'predCapabs', 'firstR', 'waitNdx', 'waitDone'].each { key ->
            if (before.get(key) instanceof Map || before.get(key) instanceof List) baseline.put(key, new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(before.get(key))))
        }
        Closure render = { unused -> _nrHandle(ruleId).doActPage() }
        Closure reject = { Map failure -> _nmRejectAction(ruleId, id, baseline, savedSettings, settings, render, failure) }
        try {
            // paramsDone is kept for the whole rule: once any action has set it, an action without parameters hides its first.
            // paramNdx outlives deleted parameters, so the first one added would not be number 1.
            boolean first = row.subtype == 'getDefinedAction' && !(editing && savedSettings.keySet().any { it ==~ /cpType\d+\.${id}/ })
            // An editor left open keeps the listed ones, and Rule Machine then draws the next action as a part of that one.
            _nrStatePatch(ruleId, [doActN: editToken] + (first ? [paramsDone: false] : [:]),
                ['hasDevice', 'hasCondition', 'editIf', 'hasWhileRule', 'needRuleButtons', 'needWaitButtons'] + (first ? ["paramNdx.${id}".toString()] : []))
            if (row.containsKey('condition') && !editing) {
                List conditional = [
                    [name: "actType.${id}".toString(), type: 'enum', value: 'condActs'],
                    [name: "actSubType.${id}".toString(), type: 'enum', value: 'getCondAct'],
                    [name: "useCond.${id}".toString(), type: 'bool', value: true],
                    [name: "useCondNdx.${id}".toString(), type: 'enum', value: conditionId]
                ]
                Map selected = _nmWriteExposed(ruleId, conditional, conditional.take(2).collect { it.name }, render.call(), render)
                if (selected.success != true) return reject.call(selected)
                _nrHandle(ruleId).appButtonHandler('hasAll')
                render.call()
            }
            // Rule Machine shows uVar for some types only and keeps a stored true, which then hides the value from the
            // command. So a parameter that gets a value lets go of its variable first, whether or not its editor is open.
            List freed = fields.findAll { it.name ==~ /cpVal\d+\..*/ }.collect { it.name.replace('cpVal', 'uVar') }.findAll { name ->
                savedSettings.get(name)?.value?.toString() == 'true' && !fields.any { it.name == name && it.value == true }
            }
            if (freed && _nrWriteSettings(ruleId, freed.collect { [name: it, type: 'bool', value: false] }).success != true) return reject.call([error: 'Native input persistence failed'])
            Map inputValidation = _nmWriteExposed(ruleId, waitRule ? settings.take(2) : settings.findAll { !(it.name in freed) }, settings.take(2).collect { it.name }, render.call(), render,
                row.subtype == 'getDefinedAction' ? { List pending -> _nmOpenParameter(ruleId, id, pending, savedSettings, render) } : null)
            if (inputValidation.success != true) return reject.call(inputValidation)
            def drawn = inputValidation.page
            if (row.subtype == 'getDefinedAction') {
                _nmCloseParameter(ruleId, render)
                String empty = _nmEmptyParameter(ruleId, id, fields)
                if (empty) return reject.call([error: "Parameter ${empty} has no value: send cpType${empty}.# with cpVal${empty}.#, or, for a number or decimal, with uVar${empty}.#:true and xVar${empty}.#".toString()])
            }
            List waitIds = null
            if (waitEvents) {
                Map waits = _nmCompileWait(ruleId, id, row.events as List, editing)
                if (waits.success != true) return reject.call(waits + [waitEvents: waits])
                waitIds = waits.eventIds
                settings.addAll(waits.settings)
            }
            if (row.containsKey('expression')) {
                String expressionId = _nmId(editing && prior.rule != null ? prior.rule : _nrState(ruleId).ruleNdx, true)
                expectedExpressionId = expressionId
                Map expression = _nmSetExpression(ruleId, expressionId, row.expression as List)
                if (expression.success != true) return reject.call([error: expression.error ?: 'Native action expression failed', expression: expression])
                if (waitRule && fields) {
                    Map durationInputs = _nmWriteExposed(ruleId, fields, [], render.call(), render)
                    if (durationInputs.success != true) return reject.call(durationInputs)
                }
                _nrHandle(ruleId).appButtonHandler('hasRule')
                drawn = _nrHandle(ruleId).doActPage()
                if (ownDone) _nrHandle(ruleId).doActPage()
            }
            if (waitRule && fields && !row.containsKey('expression')) {
                Map durationInputs = _nmWriteExposed(ruleId, fields, [], render.call(), render)
                if (durationInputs.success != true) return reject.call(durationInputs)
            }
            // Wait for Expression and Repeat Until commit when their expression Done is consumed.
            if (!(ownDone && row.containsKey('expression'))) {
                _nrHandle(ruleId).appButtonHandler('actionDone')
                _nrHandle(ruleId).doActPage()
            }
            if (waitEvents) _nrHandle(ruleId).selectTriggers()
            Map after = _nrState(ruleId)
            def action = _nmEntry(after.actions instanceof Map ? after.actions : [:], id)
            boolean listed = after.actionList instanceof List && after.actionList.any { it.toString() == id }
            List expectedOrder = editing ? priorOrder : priorOrder + [id]
            boolean ordered = after.actionList instanceof List && after.actionList.collect { it.toString() } == expectedOrder
            boolean compiled = action instanceof Map && action.method == row.subtype
            boolean expressionVerified = expectedExpressionId == null || (action instanceof Map && action.rule?.toString() == expectedExpressionId && _nmEntry(after.eval instanceof Map ? after.eval : [:], expectedExpressionId) == row.expression)
            boolean waitsVerified = waitIds == null || (action instanceof Map && action.wait instanceof List && action.wait.collect { it.toString() } == waitIds)
            boolean conditionVerified = conditionId == null || (action instanceof Map && action.cond?.toString() == conditionId)
            Map echoed = _nrSettings(ruleId, settings.collect { it.name })
            boolean persisted = settings.every { echoed.get(it.name)?.type?.toString() == it.type && _nrComparableSetting(it.type, echoed.get(it.name)?.value) == _nrComparableSetting(it.type, it.value) }
            if (!(listed && ordered && compiled && persisted && expressionVerified && waitsVerified && conditionVerified)) return reject.call([error: (compiled ? null : _nmIncomplete(ruleId, drawn, "\\.${id}", 'actionDone')) ?: 'Native action compilation or input verification failed', settingsVerified: persisted, expressionVerified: expressionVerified, waitsVerified: waitsVerified, conditionVerified: conditionVerified])
            // An action left gated on a condition Rule Machine marks turns the rule's own broken() true (C-7), so the write
            // could only end unfinished, with every later update refused: a marked or empty label is always rolled back.
            if (_nmActionLabel(ruleId, id) != null) {
                Map rejected = reject.call([:])
                rejected.error = rejected.rolledBack == true ?
                    'Rule Machine marks this action broken or draws no label for it, so the change was rolled back. If it is gated on a condition Rule Machine marks, move it to another condition, or repair or delete that condition first' :
                    'Rule Machine marks this action broken or draws no label for it, and the rollback did not verify: read the rule and repair it, or restore the pre-edit backup if one was returned'
                return rejected
            }
            [success: true, id: id, action: action, partial: false, settingsVerified: true, expressionVerified: true, waitsVerified: true, conditionVerified: true]
        } catch (Exception failure) {
            String error = _nmFailureLogged(ruleId, "Native action change failed for rule ${ruleId}".toString(), failure, savedSettings, settings)
            reject.call([error: error ?: 'Native action authoring failed'])
        }
    }.call(null)
}

private Map _nmCompileWait(Long ruleId, String actionId, List events, boolean editing) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        String key = ".${actionId}".toString()
        List settings = []
        List eventIds = []
        for (int position = 0; position < events.size(); position++) {
            Map fresh = _nrState(ruleId)
            def allocated = fresh.waitNdx instanceof Map ? fresh.waitNdx.get(key) : null
            if (!(allocated instanceof List) || allocated.size() <= position) return [success: false, error: 'Native wait event allocation failed']
            String eventId = _nmId(allocated.get(position))
            if (eventIds.contains(eventId)) return [success: false, error: 'Native wait event identity was repeated']
            eventIds << eventId
            Map event = events.get(position)
            List fields = [[name: "tCapab-${eventId}".toString(), type: 'enum', value: event.capability]] + _nmFields(event.get('fields') as List, "-${eventId}".toString())
            Closure render = { unused -> _nrHandle(ruleId).doActPage() }
            Map inputValidation = _nmWriteExposed(ruleId, fields, [fields.get(0).name], render.call(), render)
            settings.addAll(fields)
            if (inputValidation.success != true) return [success: false, error: inputValidation.error, fieldErrors: inputValidation.fieldErrors]
            if (!_nmWaitDuration(ruleId, eventId)) return [success: false, error: 'Native wait duration did not compile', eventId: eventId]
            if (!editing) {
                String incomplete = _nmIncomplete(ruleId, inputValidation.page, "-${eventId}".toString())
                if (incomplete) return [success: false, error: incomplete, eventId: eventId]
                _nrHandle(ruleId).appButtonHandler('hasAll')
                _nrHandle(ruleId).doActPage()
                Map completed = _nrState(ruleId)
                def done = completed.waitDone instanceof Map ? completed.waitDone.get(key) : null
                if (!(done instanceof Map) || done.get(eventId) != true) return [success: false, error: 'Native wait event did not complete', eventId: eventId]
                if (position + 1 < events.size()) {
                    _nrStatePatch(ruleId, [anotherWait: true])
                    _nrHandle(ruleId).doActPage()
                }
            }
        }
        _nrStatePatch(ruleId, [doneWaitEvents: true])
        _nrHandle(ruleId).doActPage()
        [success: true, eventIds: eventIds, settings: settings]
    }.call(null)
}

private boolean _nmWaitDuration(Long ruleId, String eventId) {
    String suffix = "-${eventId}".toString()
    Map values = _nrSettings(ruleId, ["stays${suffix}".toString(), "SHours${suffix}".toString(), "SMins${suffix}".toString(), "SSecs${suffix}".toString()])
    if (_nrComparableSetting('bool', values.get("stays${suffix}".toString())?.value) != 'true') return true
    Map nativeState = _nrState(ruleId)
    List expected = []
    for (String component in ['SHours', 'SMins', 'SSecs']) {
        def value = values.get("${component}${suffix}".toString())?.value
        if (value != null && !value.toString().isBigDecimal()) return false
        BigDecimal amount = value == null ? 0G : new BigDecimal(value.toString())
        if (amount < 0G) return false
        expected << amount
        if (value != null) {
            def derived = nativeState.get("${component}${suffix}".toString())
            if (derived == null || !derived.toString().isBigDecimal() || new BigDecimal(derived.toString()) != amount) return false
        }
    }
    def formatted = nativeState.get("hhmmss${suffix}".toString())
    if (!(formatted instanceof String)) return false
    List parts = formatted.tokenize(':')
    parts.size() == 3 && parts.every { it.isBigDecimal() } && parts.collect { new BigDecimal(it) } == expected
}

// Refuses a closer the innermost open block cannot take. Rule Machine works out what is open where a row goes in ('N' is
// the end). It reads only saved rows, so the rows as the batch will have them by then stand in for the moment it takes.
// Its page offers only END-REP while an IF and a repeat are both open, whichever is inside.
void _nmCloserFits(Long ruleId, String subtype, List order, Map actions) {
    Map kept = _nrState(ruleId), now
    try {
        // Copies: the caller goes on planning in its own.
        _nrStatePatch(ruleId, [actionList: order.collect(), actions: [:] + actions])
        _nrHandle(ruleId).getInsertContext('N')
        now = _nrState(ruleId)
    } finally {
        // Only what this changed goes back, so anything the rule saved meanwhile stays.
        Map after = _nrState(ruleId)
        _nrStatePatch(ruleId, kept.findAll { key, value -> after.get(key) != value }, (after.keySet() - kept.keySet()) as List)
    }
    // Its lists hold the IFs open inside the open repeat and outside it. inIf alone is not enough: an END-IF inside a
    // repeat clears it with an outer IF still open.
    boolean repeat = now.inRepeat == true && !now.nestedRepIf, open = now.inRepeat == true || now.nestedInIf || now.inIf == true
    if (subtype in ['endRep', 'getUntil'] ? repeat : (open && !repeat)) return
    throw new IllegalArgumentException("${subtype} does not fit here: ${!open ? 'Rule Machine has no IF or repeat open at the end of the actions' : 'the innermost block Rule Machine has open is ' + (repeat ? 'a repeat, which takes endRep or getUntil' : 'an IF, which takes else or endIf')}".toString())
}

Map _nmAddTerminator(Long ruleId, String subtype) {
    if (!ND_TERMINATOR_METHODS.containsKey(subtype)) throw new IllegalArgumentException('Unsupported structural action')
    Map before = _nrState(ruleId)
    String id = _nmId(before.actNdx)
    List priorOrder = before.actionList instanceof List ? before.actionList.collect { it.toString() } : []
    _nrHandle(ruleId).addAction(subtype)
    Map after = _nrState(ruleId)
    def action = _nmEntry(after.actions instanceof Map ? after.actions : [:], id)
    boolean verified = action instanceof Map && action.method == ND_TERMINATOR_METHODS.get(subtype) && after.actionList instanceof List && after.actionList.collect { it.toString() } == priorOrder + [id]
    if (verified) return [success: true, id: id, action: action, partial: false, verificationNeeded: false]
    // Rule Machine leaves the row's subtype behind, and its editor then takes no new action under this id.
    if (!action) _nrHandle(ruleId).removeSetting("actSubType.${id}".toString())
    [success: false, id: id, action: action, partial: action != null, verificationNeeded: true,
     error: "Rule Machine did not add ${subtype}. An ELSE, END-IF or END-REP left over earlier in the actions can stop it: delete that row, then add ${subtype} again.".toString()]
}

// The texts of a rendered page, at any depth.
private List _nmPageTexts(Object node) {
    if (node instanceof Map) return node.values().collectMany { _nmPageTexts(it) }
    if (node instanceof List) return node.collectMany { _nmPageTexts(it) }
    node instanceof CharSequence ? [node.toString()] : []
}

// What Rule Machine itself says about the rule's blocks: the flags it keeps for an IF or a repeat left open, and the
// *** warning *** it prints, in its own words, on the Actions page it draws as it deletes a row. page: that page.
List _nmBlockNotices(Map nativeState, Object page = null) {
    List notices = []
    if (nativeState.inIf == true) notices << 'Rule Machine shows an IF block still open: it needs END-IF'
    if (nativeState.inRepeat == true) notices << 'Rule Machine shows a repeat still open: it needs END-REP'
    _nmPageTexts(page).findAll { it.contains('***') }.each {
        String text = stripAppConfigHtml(it)
        if (text?.startsWith('***') && text.endsWith('***')) notices << text
    }
    notices.unique()
}

// The server's own hint for a note, never a refusal: the rows that continue or close a block no earlier row opened, and
// a second ELSE in one IF, which Rule Machine does not mark. Null when there are none.
String _nmBlockHint(Map nativeState) {
    Map opens = NM_BLOCK_OPENS, rows = NM_BLOCK_ROWS
    List open = [], stray = []
    (nativeState.actionList instanceof List ? nativeState.actionList : []).each { id ->
        def action = _nmEntry(nativeState.actions instanceof Map ? nativeState.actions : [:], id.toString())
        String method = action instanceof Map ? action.method?.toString() : null
        if (opens.containsKey(method)) open << opens.get(method)
        List row = rows.get(method)
        if (!row) return
        if (!open || !open.last().startsWith(row[1])) stray << "action ${id} (${row[0]}) has no open ${row[1]} right before it".toString()
        else if (method == 'getElse') {
            if (open.last() != row[1]) stray << "action ${id} (ELSE) is a second ELSE in its IF".toString()
            open.set(open.size() - 1, 'IF with its ELSE')
        }
        // The block it does close, when another one crosses it.
        int closed = method.startsWith('getEnd') || method == 'getUntil' ? open.findLastIndexOf { it.startsWith(row[1]) } : -1
        if (closed >= 0) open.remove(closed)
    }
    stray ? "Hint: ${stray.join('; ')}. Check that the actions still run as meant, and delete or move the row if not.".toString() : null
}

// Logs a failed row change and returns its text, both masked: Rule Machine's own exceptions can quote a stored or sent value.
private String _nmFailureLogged(Long ruleId, String what, Exception failure, Map saved, List sent) {
    Map before = saved.collectEntries { name, row -> [(name): row.value] }
    // A replaced lock code is masked as well as the one sent.
    Map lock = _ruleLockParams(before), after = _ruleLockParams(before + sent.collectEntries { [(it.name.toString()): it.value] })
    Map masked = _nfFailureLogged(ruleId, what, failure, lock.collectEntries { key, values -> [(key): (values + after.get(key)).unique()] }, true, true)
    masked.unchecked ? "${masked.error ?: failure.class.name} ${masked.unchecked}".toString() : masked.error
}

private Map _nmSettingsInventory(Long ruleId) {
    def response = hubInternalGet("/installedapp/settings/${ruleId}")
    def decoded = response instanceof Map ? response : new groovy.json.JsonSlurper().parseText(response?.toString() ?: '{}')
    if (!(decoded instanceof Map) || !(decoded.settings instanceof List)) throw new IllegalStateException('Native setting inventory is unavailable')
    Map inventory = [:]
    decoded.settings.each { row ->
        if (!(row instanceof Map) || !(row.name instanceof String) || inventory.containsKey(row.name)) throw new IllegalStateException('Native setting inventory contains invalid names')
        inventory.put(row.name, [type: row.type, value: row.value, multiple: row.multiple, deviceList: row.deviceList])
    }
    inventory
}

boolean _nmCondTrigUses(Map settings, Object triggers, String conditionId) {
    if (!(triggers instanceof Map)) return false
    settings.any { name, setting ->
        boolean binds = name.startsWith('condTrig.') && setting?.value?.toString() == conditionId
        String triggerId = binds ? name.substring(9) : null
        if (binds) binds = triggers.containsKey(triggerId) && settings.get('isCondTrig.' + triggerId)?.value?.toString() == 'true'
        binds
    }
}

// The conditions the rule's own expressions still name: the Required Expression while it is on, each IF or wait
// expression of an action in the action list, and each simple conditional action. Kept beside inUseConds, which a
// delete was seen to pass for a condition only the Required Expression used.
List _nmNamedConditions(Map state, boolean required) {
    Map eval = state.eval instanceof Map ? state.eval : [:]
    Map actions = state.actions instanceof Map ? state.actions : [:]
    List named = required && _nmEntry(eval, '0') instanceof List ? _nmEntry(eval, '0')*.toString() : []
    (state.actionList instanceof List ? state.actionList : []).each { actionId ->
        def action = _nmEntry(actions, actionId.toString())
        if (action instanceof Map && action.cond != null) named << action.cond.toString()
        def tokens = action instanceof Map && action.rule != null ? _nmEntry(eval, action.rule.toString()) : null
        if (tokens instanceof List) named.addAll(tokens*.toString())
    }
    named
}

// Rule Machine's action delete, its own button included, removes every setting ending in the action's number, and so the
// condition of a Conditional Trigger with that number (live). These are the settings to write back once the action is gone.
List _nmTriggerBinding(Object triggers, Map settings, String id) {
    triggers instanceof Map && _nmEntry(triggers, id) ? ["isCondTrig.${id}".toString(), "condTrig.${id}".toString()].findAll { settings.get(it)?.value != null } : []
}

// Writes back the binding settings an action delete removed. Returns why they are not back as they were, else null.
String _nmKeepBinding(Long ruleId, List binding, Map settingsBefore) {
    if (!binding) return null
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        String why
        try {
            Map left = _nmSettingsInventory(ruleId)
            List lost = binding.findAll { !left.containsKey(it) }
            Map written = lost ? _nrWriteSettings(ruleId, lost.collect { [name: it, type: settingsBefore.get(it).type, value: settingsBefore.get(it).value] }) : [success: true]
            Map back = _nmSettingsInventory(ruleId)
            List wrong = binding.findAll { back.get(it) != settingsBefore.get(it) }
            if (!wrong) return null
            why = "${written.error ?: written.reason ?: 'it read back changed or missing'} (${wrong.join(', ')})".toString()
        } catch (Exception failed) {
            why = "${failed.message ?: failed} (${binding.join(', ')})".toString()
        }
        mcpLog('warn', 'rm-native', "Rule ${ruleId}: the settings an action delete removed from a trigger with the same number were not put back: ${why}")
        why
    }.call(null)
}

Map _nmDeleteRow(Long ruleId, String part, Object rowId) {
    // The body runs in a closure, whose class carries its call sites: the server class sits at the JVM's constant-pool limit.
    return { wrapped ->
        if (!(part in ['action', 'condition', 'trigger'])) throw new IllegalArgumentException('Unsupported native row collection')
        String id = _nmId(rowId)
        Map before = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(_nrState(ruleId))) as Map
        String collection = part == 'action' ? 'actions' : (part == 'trigger' ? 'capabstrue' : 'capabsfalse')
        Map rows = before.get(collection) instanceof Map ? [:] + before.get(collection) : [:]
        if (!rows.keySet().any { it.toString() == id }) throw new IllegalArgumentException('Native row does not exist')
        List oldOrder = before.actionList instanceof List ? before.actionList.collect { it.toString() } : []
        Map settingsBefore = new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(_nmSettingsInventory(ruleId))) as Map
        // A condition is in use while Rule Machine lists it in state.inUseConds, the list health reads, or one of the
        // rule's expressions or conditional actions names it.
        boolean inUse = part == 'condition' && id in _rmMarkedRows(_nrHandle(ruleId), before, []).inUse
        inUse = inUse || (part == 'condition' && id in _nmNamedConditions(before, settingsBefore.useST?.value?.toString() == 'true'))
        if (inUse) throw new IllegalArgumentException('Referenced native conditions must be detached before deletion')
        // inUseConds leaves out a condition only a Conditional Trigger uses, and deleting it leaves that trigger naming a
        // condition that no longer exists, unmarked. So a ticked Conditional Trigger on a held trigger keeps it in use.
        if (part == 'condition' && _nmCondTrigUses(settingsBefore, before.capabstrue, id)) throw new IllegalArgumentException('Referenced trigger conditions must be detached before deletion')
        List binding = part == 'action' ? _nmTriggerBinding(before.capabstrue, settingsBefore, id) : []
        List requiredRemoved = part == 'action' ? settingsBefore.keySet().findAll { it.endsWith(".${id}".toString()) && !(it in binding) }.toList() :
            [part == 'trigger' ? "tCapab${id}".toString() : "rCapab_${id}".toString()]
        List warnings = []
        if (part == 'action') {
            _nrStatePatch(ruleId, [delAct: id])
            warnings = _nmBlockNotices([:], _nrPage(ruleId, _nrRulePages(ruleId).actions).result)
        } else {
            _nrStatePatch(ruleId, [deleteCon: id.toInteger()])
            if (part == 'trigger') _nrHandle(ruleId).selectTriggers()
            else _nrHandle(ruleId).selectConditions([pred: false])
        }
        Map after = _nrState(ruleId)
        String unbound = _nmKeepBinding(ruleId, binding, settingsBefore)
        // A failed read after the delete is reported with the delete it follows, which a retry could not repeat.
        Map settingsAfter = null
        try { settingsAfter = _nmSettingsInventory(ruleId) }
        catch (Exception unread) { unbound = unbound ?: (binding ? "${unread.message ?: unread} (${binding.join(', ')})".toString() : null) }
        boolean settingsRead = settingsAfter != null
        settingsAfter = settingsAfter ?: [:]
        Map remaining = after.get(collection) instanceof Map ? after.get(collection) : [:]
        boolean deleted = !remaining.keySet().any { it.toString() == id }
        Map expectedRows = rows.findAll { key, value -> key.toString() != id }
        Closure rowPayloads = { Map source ->
            source.collectEntries { key, value ->
                // Rule Machine derives quick, and nested on an END-IF when an IF block is removed; the other action fields
                // stay authoritative.
                [(key.toString()): part == 'action' && value instanceof Map ? value.findAll { name, ignored -> !(name in ['quick', 'nested']) } : value]
            }
        }
        boolean preserved = rowPayloads.call(remaining) == rowPayloads.call(expectedRows)
        List expectedOrder = part == 'action' ? oldOrder.findAll { it != id } : oldOrder
        boolean ordered = (after.actionList instanceof List ? after.actionList.collect { it.toString() } : []) == expectedOrder
        boolean cleaned = settingsRead && requiredRemoved.every { !settingsAfter.containsKey(it) }
        boolean callbackConsumed = after.get(part == 'action' ? 'delAct' : 'deleteCon') == null
        List removedNames = settingsRead ? settingsBefore.keySet().findAll { !settingsAfter.containsKey(it) }.toList() : []
        boolean settingsPreserved = settingsRead && settingsAfter.every { name, setting -> settingsBefore.containsKey(name) && settingsBefore.get(name) == setting }
        boolean referencesPreserved
        if (part == 'action') {
            List expressions = ['0'] + expectedRows.values().findAll { it instanceof Map && it.rule != null }.collect { it.rule.toString() }
            referencesPreserved = expressions.unique().every { expression ->
                _nmEntry(after.eval instanceof Map ? after.eval : [:], expression) == _nmEntry(before.eval instanceof Map ? before.eval : [:], expression)
            } && after.predCapabs == before.predCapabs
        } else {
            // Rule Machine's own condition delete drops the condition from predCapabs (C-7); nothing else may change.
            boolean bound = after.predCapabs == before.predCapabs || (part == 'condition' && before.predCapabs instanceof List && after.predCapabs instanceof List &&
                after.predCapabs*.toString() == before.predCapabs*.toString().findAll { it != id })
            referencesPreserved = bound && ['eval', 'actions', part == 'trigger' ? 'capabsfalse' : 'capabstrue'].every { after.get(it) == before.get(it) }
        }
        boolean verified = deleted && preserved && ordered && cleaned && settingsPreserved && callbackConsumed && referencesPreserved && !unbound
        [success: verified, partial: !verified, deleted: deleted, part: part, id: id,
         settingsVerified: cleaned && settingsPreserved && !unbound, rowsPreserved: preserved, referencesPreserved: referencesPreserved, callbackConsumed: callbackConsumed, removedSettings: removedNames, remainingSettingCount: settingsAfter.size(), verificationNeeded: !verified] +
            (warnings ? [warnings: warnings] : [:]) + (!unbound ? [:] : [error: "Deleting action ${id} also removed the condition of trigger ${id}, which has the same number, and it could not be put back: ${unbound}. Trigger ${id} may now fire whether or not its condition is true: edit it with its isCondTrig.# and condTrig.# fields to set the condition again.".toString()])
    }.call(null)
}

Map _nmOrderActions(Long ruleId, List ids) {
    if (ids == null) throw new IllegalArgumentException('A complete action order is required')
    List requested = ids.collect { _nmId(it) }
    Map before = _nrState(ruleId)
    if (!(before.actionList instanceof List) || !(before.actions instanceof Map)) throw new IllegalStateException('Native action order is unavailable')
    List original = before.actionList.collect { it.toString() }
    List originalActionList = new ArrayList(before.actionList)
    List originalKeys = before.actions.keySet().collect { it.toString() }.sort()
    if (requested.unique(false).size() != requested.size() || original.unique(false).size() != original.size() || requested.sort(false) != original.sort(false)) throw new IllegalArgumentException('Action order must be an exact permutation of existing action IDs')
    if (requested.any { !(_nmEntry(before.actions, it) instanceof Map) }) throw new IllegalArgumentException('Action order references an unavailable native action')
    Map contracts = [:]
    original.each { id ->
        Map action = _nmEntry(before.actions, id)
        contracts.put(id, [method: action.method, cond: action.cond, rule: action.rule, wait: action.wait instanceof List ? new ArrayList(action.wait) : action.wait])
    }
    List ordered = requested.collect { id -> before.actionList.find { it.toString() == id } }
    Closure actionsHold = { Map current ->
        current.actions instanceof Map && current.actions.keySet().collect { it.toString() }.sort() == originalKeys && contracts.every { id, contract ->
            def action = _nmEntry(current.actions, id)
            action instanceof Map && action.method == contract.method && action.cond == contract.cond && action.rule == contract.rule && action.wait == contract.wait
        }
    }
    _nmWriteActionOrder(ruleId, ordered)
    Map after = _nrState(ruleId)
    boolean orderVerified = after.actionList instanceof List && after.actionList.collect { it.toString() } == requested
    boolean retained = actionsHold.call(after)
    Map checks = [orderVerified: orderVerified, actionsPreserved: retained, ids: requested]
    if (orderVerified && retained) return [success: true, partial: false] + checks + [verificationNeeded: false]
    _nmWriteActionOrder(ruleId, originalActionList)
    Map restored = _nrState(ruleId)
    boolean rolledBack = restored.actionList instanceof List && restored.actionList.collect { it.toString() } == original
    String outcome = rolledBack ? 'the original order was restored' : 'the original order could NOT be restored'
    [success: false, partial: !rolledBack, rolledBack: rolledBack,
     error: "Action order did not verify (order:${orderVerified}, actions preserved:${retained}); ${outcome}".toString()] + checks + [verificationNeeded: true]
}

private void _nmWriteActionOrder(Long ruleId, List actionList) {
    _nrStatePatch(ruleId, [actionList: actionList])
    _nrPage(ruleId, _nrRulePages(ruleId).actions)
    _nrHandle(ruleId).markIfs()
}
