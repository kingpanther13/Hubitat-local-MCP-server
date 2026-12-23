library(name: "McpNativeRuntimeLib", namespace: "mcp", author: "kingpanther13", description: "Native rule runtime primitives.")

private Long _nrCreatedAppId(Object response) {
    String location = response?.location?.toString()?.trim()?.replaceFirst(/(?i)^Location:\s*/, '')
    location = location?.replaceFirst(/(?i)^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::[0-9]+)?(?=\/)/, '')
    def match = location =~ /^\/installedapp\/configure\/(\d+)(?:\?.*)?$/
    match.find() && match.group(1).isLong() && match.group(1).toLong() > 0L ? match.group(1).toLong() : null
}

// The rule tools share one refusal for an id with no app and for an app that is not an editable rule.
private void _nrRequireEditableRule(target, Long ruleId) {
    if (target == null || target.id?.toString() != ruleId.toString()) throw new IllegalArgumentException(_rmMissingAppText(ruleId))
    String typeName = target.appType?.name?.toString()
    def namespace = target.appType?.namespace
    if (!_rmIsEditableRuleType(namespace, typeName)) throw new IllegalArgumentException(_rmNotEditableText(ruleId, namespace, typeName))
}

// An installed app hub_set_rule cannot edit, in hub_get_rule's wording; a rule of another type is named as one.
private String _rmNotEditableText(id, namespace, String typeName) {
    if (_rmIsVisualRuleType(namespace, typeName)) return "App ${id} is a ${typeName} rule: Visual Rules are read with hub_get_visual_rule, but only Rule Machine 5.1 rules and Button Rules can be edited here.".toString()
    if (_rmIsRuleAppType(namespace, typeName)) return "App ${id} is a ${typeName} rule: rules of that type are read with hub_get_rule, but only Rule Machine 5.1 rules and Button Rules can be edited here.".toString()
    return "${_rmNotRuleText([(id): typeName ?: 'unknown type'])}; only Rule Machine 5.1 rules and Button Rules can be edited here.".toString()
}

def _nrHandle(Long ruleId) {
    if (ruleId == null || ruleId <= 0L) throw new IllegalArgumentException('A positive rule ID is required')
    def target = getAppByAppId(ruleId)
    _nrRequireEditableRule(target, ruleId)
    def parentId = target.parentAppId
    if (parentId == null || !parentId.toString().isLong() || parentId.toString().toLong() <= 0L) {
        throw new IllegalArgumentException('Native rule has no valid parent')
    }
    def handle = getChildAppsByParentId(parentId.toString().toLong())?.find { child -> child.id?.toString() == ruleId.toString() }
    if (handle == null) throw new IllegalArgumentException('Native rule is not a child of its recorded parent')
    handle
}

Map _nrState(Long ruleId) {
    def fresh = _nrHandle(ruleId).getState()
    if (!(fresh instanceof Map)) throw new IllegalStateException('Native state is unavailable')
    [:] + fresh
}

Map _nrStatePatch(Long ruleId, Map put, List remove = []) {
    if (put == null || remove == null || put.keySet().any { !(it instanceof String) || !it } || remove.any { !(it instanceof String) || !it }) {
        throw new IllegalArgumentException('State changes require named keys')
    }
    if (remove.any { put.containsKey(it) }) throw new IllegalArgumentException('A state key cannot be assigned and removed together')
    def handle = _nrHandle(ruleId)
    def fresh = handle.getState()
    if (!(fresh instanceof Map)) throw new IllegalStateException('Native state is unavailable')
    def next = [:] + fresh
    remove.each { key -> next.remove(key) }
    next.putAll(put)
    handle.setState(next)
    def result = handle.saveState()
    [verificationNeeded: true, result: result, assigned: put.keySet().toList(), removed: remove.toList()]
}

Map _nrSettings(Long ruleId, List names) {
    if (names == null || names.any { !(it instanceof String) || !it }) throw new IllegalArgumentException('Setting names are required')
    def handle = _nrHandle(ruleId)
    def rows = [:]
    names.each { name -> rows.put(name, [type: handle.getSettingType(name), value: _nrSettingValue(handle.getSetting(name))]) }
    rows
}

private Object _nrSettingValue(Object value) {
    if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return value
    if (value instanceof List) return value.collect { item -> _nrSettingValue(item) }
    def id = value.id
    if (id != null) return id.toString()
    throw new IllegalStateException('Unsupported native setting value')
}

private Object _nrComparableSetting(String type, Object value) {
    if (_nrIsDeviceType(type)) {
        def ids = value instanceof List ? value : (value == null ? [] : [value])
        return ids.collect { id -> id.toString().isLong() ? id.toString().toLong().toString() : id.toString() }.sort()
    }
    if (value instanceof List) return value.collect { item -> _nrComparableSetting(type, item) }.sort()
    if (value == null) return null
    if (type == 'number' || type == 'decimal') return value.toString().isBigDecimal() ? new BigDecimal(value.toString()).stripTrailingZeros().toPlainString() : value.toString()
    if (type == 'bool') return value.toString().toLowerCase()
    if (type == 'time') return _nrClock(value)
    value.toString()
}

// A time as a page's time input sends it: the hub's own functions read it (and throw on anything
// else), printed as the hub's setting writer prints one. Both saves get this form: the page post
// (_nfValue) and the setting writer (_nrWriteSettings). The writer (updateSetting) checks it again;
// given 9:05 untouched it stores that, and Rule Machine then cannot build the row. A page post is not
// checked on the hub: it stores what it is sent, and the page shows any other form as an empty input.
// A bare clock is read in GMT so a DST change cannot move it; a dated value is put in hub time.
private String _nrClock(Object value) {
    // In a closure, whose class carries the call sites: the server class sits at the JVM's constant-pool limit.
    Closure read = { String text ->
        if (text == '') return text
        // The hub reads a bare date as midnight (live: 2026-12-22 was saved as 12:00 AM), and a time input never sends one.
        if (!text.contains(':')) throw new IllegalArgumentException(text)
        try { return toDateTime(text).format('HH:mm', location.timeZone) }
        catch (Exception ignored) {
            TimeZone gmt = TimeZone.getTimeZone('GMT')
            return timeToday(text, gmt).format('HH:mm', gmt)
        }
    }
    read(value.toString())
}

// A device picker: the page declares capability, capability.* or device.* and posts device ids.
boolean _nrIsDeviceType(String type) { type == 'capability' || type?.startsWith('capability.') == true || type?.startsWith('device.') == true }

// One native setting row: name, type and a non-null scalar or list value, with positive device ids
// for a device picker. Authoring callers check the type against the page first (_nmValidateInputs);
// restores and internal writes pass a stored or fixed type.
private void _nrCheckSettingRow(Object row) {
    if (!(row instanceof Map) || !(row.name instanceof String) || !row.name || !(row.type instanceof String) || !row.type.trim() || !row.containsKey('value') || row.keySet().any { !(it in ['name', 'type', 'value']) }) {
        throw new IllegalArgumentException('Each setting requires name, type and value')
    }
    if (row.value == null) throw new IllegalArgumentException('Null setting values are unsupported; they do not reliably clear native settings')
    if (row.value instanceof List) {
        if (row.value.any { !(it instanceof String || it instanceof Number || it instanceof Boolean) }) throw new IllegalArgumentException('Setting lists require scalar values')
    } else if (!(row.value instanceof String || row.value instanceof Number || row.value instanceof Boolean)) {
        throw new IllegalArgumentException('Unsupported native setting value')
    }
    if (_nrIsDeviceType(row.type) && (row.value instanceof List ? row.value : [row.value]).any { !it.toString().isLong() || it.toString().toLong() <= 0L }) throw new IllegalArgumentException('Device picker settings require positive device IDs')
}

Map _nrWriteSettings(Long ruleId, List rows) {
    if (rows == null) throw new IllegalArgumentException('Setting rows are required')
    def names = []
    rows.each { row ->
        _nrCheckSettingRow(row)
        if (row.name in names) throw new IllegalArgumentException('Repeated setting name')
        names << row.name
    }
    def handle = _nrHandle(ruleId)
    def incompatible = rows.findAll { row ->
        def existing = handle.getSettingType(row.name)
        existing != null && existing.toString() != row.type
    }.collect { row -> row.name }
    if (incompatible) return [success: false, partial: false, verificationNeeded: true, attempted: [], rejected: incompatible, reason: 'existing_type_mismatch']
    def attempted = []
    def results = []
    try {
        for (row in rows) {
            attempted << row.name
            results << handle.updateSetting(row.name, [type: row.type, value: row.type == 'time' ? _nrClock(row.value) : row.value])
        }
    } catch (Exception failure) {
        return [success: false, verificationNeeded: true, settingsVerified: false, partial: !attempted.empty, attempted: attempted,
                results: results, error: failure.message?.toString()]
    }
    try {
        def actual = _nrSettings(ruleId, names)
        def rejected = rows.findAll { row ->
            actual.get(row.name).type?.toString() != row.type ||
                _nrComparableSetting(row.type, actual.get(row.name).value) != _nrComparableSetting(row.type, row.value)
        }.collect { row -> row.name }
        return [success: rejected.empty, verificationNeeded: true, settingsVerified: rejected.empty,
                partial: !rejected.empty && !attempted.empty, attempted: attempted, results: results,
                rejected: rejected, settings: actual]
    } catch (Exception failure) {
        return [success: false, verificationNeeded: true, settingsVerified: false, partial: !attempted.empty,
                attempted: attempted, results: results, error: failure.message?.toString()]
    }
}

private Map _nrRulePages(Long ruleId) {
    def target = getAppByAppId(ruleId)
    _nrRequireEditableRule(target, ruleId)
    def type = target.appType
    type.name == 'Button Rule-5.1' ? [primary: 'selectActions', actions: 'selectActionsX'] : [primary: 'mainPage', actions: 'selectActions']
}

Map _nrPage(Long ruleId, String page, Map params = [:]) {
    if (!(page in ['mainPage', 'selectActions', 'selectActionsX', 'doActPage', 'STPage', 'selectTriggers', 'selectConditions', 'localVar'])) throw new IllegalArgumentException('Unsupported native page')
    if (params == null || (params && !(page in ['selectActions', 'STPage', 'selectConditions']))) throw new IllegalArgumentException('This page does not accept parameters')
    def handle = _nrHandle(ruleId)
    def result
    switch (page) {
        case 'mainPage': result = handle.mainPage(); break
        case 'selectActions':
            if (_nrRulePages(ruleId).primary == 'selectActions') {
                if (params) throw new IllegalArgumentException('Button Rule primary page does not accept parameters')
                result = handle.selectActions()
            } else result = handle.selectActions(params)
            break
        case 'selectActionsX':
            if (_nrRulePages(ruleId).actions != 'selectActionsX') throw new IllegalArgumentException('This native rule has no selectActionsX page')
            result = handle.selectActionsX()
            break
        case 'doActPage': result = handle.doActPage(); break
        case 'STPage': result = handle.STPage(params); break
        case 'selectTriggers': result = handle.selectTriggers(); break
        case 'selectConditions': result = handle.selectConditions(params); break
        case 'localVar': result = handle.localVar(); break
    }
    [verificationNeeded: true, result: result]
}

private List _nrChoiceKeys(Object options) {
    // Shared native descriptor checks. Callers retain their own admission and wire encoding.
    if (options instanceof Map) return options.keySet().collect { it.toString() }.unique()
    if (!(options instanceof List)) return null
    List keys = []
    for (Object option in options) {
        if (option instanceof Map) keys.addAll(option.keySet().collect { it.toString() })
        else if (option instanceof String || option instanceof Number || option instanceof Boolean) keys << option.toString()
        else return null
    }
    keys.unique()
}

private List _nrDeviceChoices(Map field) {
    def raw = hubInternalGet('/device/listJson', [capability: field.capability ?: field.type])
    def devices = raw instanceof List ? raw : new groovy.json.JsonSlurper().parseText(raw?.toString() ?: '')
    if (!(devices instanceof List)) throw new IllegalStateException('Native device choices could not be read')
    def ignored = field.containsKey('ignore') ? field.ignore : field.ignoreDevices
    List excluded = (ignored instanceof List ? ignored : (ignored?.toString()?.tokenize(',') ?: [])).collect { it.toString() }
    devices.findAll { device -> device instanceof Map && device.id && !(device.id.toString() in excluded) }
}

private void _nrValidateScalar(Map field, Object value, boolean allowClear = false) {
    if (field.type == 'bool' && !(value instanceof Boolean)) throw new IllegalArgumentException("Boolean required for ${field.name}")
    if (field.type == 'time' && !(allowClear && value == '')) {
        String clock = ''
        try { clock = _nrClock(value) } catch (Exception ignored) { }
        if (!clock) throw new IllegalArgumentException("Time required as HH:mm in hub time for ${field.name}")
    }
    if (field.type in ['number', 'decimal'] && !(allowClear && value.toString() == '') && !value.toString().isBigDecimal()) throw new IllegalArgumentException("Numeric value required for ${field.name}")
    // A date input yields only a calendar date as yyyy-MM-dd, or nothing.
    if (field.type == 'date' && !(allowClear && value == '')) {
        boolean valid = value instanceof String && value ==~ /\d{4}-\d{2}-\d{2}/
        try { valid = valid && Date.parse('yyyy-MM-dd', value).format('yyyy-MM-dd') == value }
        catch (Exception ignored) { valid = false }
        if (!valid) throw new IllegalArgumentException("Date required as yyyy-MM-dd for ${field.name}")
    }
}

private void _nrValidateInput(Map field, Object value, boolean allowClear = false) {
    if (value == null) throw new IllegalArgumentException("Use an empty string or list to clear ${field.name}")
    if (field.multiple != (value instanceof List)) throw new IllegalArgumentException("Incorrect cardinality for ${field.name}")
    List values = value instanceof List ? value : [value]
    if (values.any { !(it instanceof String || it instanceof Number || it instanceof Boolean) }) throw new IllegalArgumentException("Scalar values are required for ${field.name}")
    if (field.required && (!values || values.any { it.toString() == '' })) throw new IllegalArgumentException("Required field: ${field.name}")
    boolean device = _nrIsDeviceType(field.type)
    // Only a choice input is held to its options: Rule Machine leaves a Boolean's true/false ones on a number or text input.
    boolean choice = field.type in ['enum', 'mode', 'menu']
    List options = device ? _nrDeviceChoices(field).collect { it.id.toString() } : (!choice ? null : (field.containsKey('optionKeys') ? field.optionKeys : _nrChoiceKeys(field.options)))
    if ((device || choice) && options == null) throw new IllegalArgumentException("Native choices are unavailable for ${field.name}")
    if (options != null && values.any { !(allowClear && it.toString() == '') && !(it.toString() in options) }) throw new IllegalArgumentException("Invalid native choice for ${field.name}")
    _nrValidateScalar(field, value, allowClear)
    boolean clearing = allowClear && value.toString() == ''
    if (field.type in ['number', 'decimal'] && !clearing) {
        BigDecimal number = value.toString().toBigDecimal()
        List range = field.range?.toString()?.split(/\.\./)?.toList() ?: []
        def minimum = field.min != null ? field.min : (range.size() == 2 ? range.get(0) : null)
        def maximum = field.max != null ? field.max : (range.size() == 2 ? range.get(1) : null)
        if (minimum?.toString()?.isBigDecimal() && number < minimum.toString().toBigDecimal()) throw new IllegalArgumentException("Below minimum for ${field.name}")
        if (maximum?.toString()?.isBigDecimal() && number > maximum.toString().toBigDecimal()) throw new IllegalArgumentException("Above maximum for ${field.name}")
    }
}
