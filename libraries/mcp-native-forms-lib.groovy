library(name: "McpNativeFormsLib", namespace: "mcp", author: "kingpanther13", description: "Native classic app form inspection and submission.")

@groovy.transform.Field static final Map NATIVE_FORM_CONTEXTS = new java.util.concurrent.ConcurrentHashMap()
@groovy.transform.Field static final Map NATIVE_FORM_BUSY = new java.util.concurrent.ConcurrentHashMap()
@groovy.transform.Field static final Map NATIVE_FORM_OVERSIZED = new java.util.concurrent.ConcurrentHashMap()
// _nfButtonMarks for this execution: a rule's page has hundreds of texts to match against them.
@groovy.transform.Field Map nfHubMarks = null

// A function whose body is a closure called in place ({ wrapped -> ... }.call(null)) keeps that body's call sites in the
// closure's class: the server class sits at the JVM's constant-pool limit.

private String _nfEncode(Object value) { java.net.URLEncoder.encode(value == null ? '' : value.toString(), 'UTF-8') }
private String _nfBody(Map values) { values.collect { key, value -> "${_nfEncode(key)}=${_nfEncode(value)}" }.join('&') }
private boolean _nfTrue(Object value) { value == true || value == 'true' }
private String _nfText(Object value) { _nfEntities(stripHtmlTags(value?.toString()) ?: '') }
private String _nfEntities(String value) {
    value.replace('&quot;', '"').replace('&#39;', "'").replace('&apos;', "'").replace('&lt;', '<').replace('&gt;', '>').replace('&nbsp;', ' ').replace('&amp;', '&')
}
private String _nfKey(Long id) { "${app?.id}:${id}".toString() }
private String _nfCallerKey() { _nfClientKey(callerClient == null ? null : callerClient.id) }
private String _nfClientKey(Object clientId) { "${app.id}:caller:${clientId == null ? 'main' : 'client:' + clientId}".toString() }

// Drops a revoked client's kept page and record, which nothing can use again.
void _nfForgetCaller(Object clientId) {
    String key = _nfClientKey(clientId)
    NATIVE_FORM_CONTEXTS.remove(key)
    NATIVE_FORM_OVERSIZED.remove(key)
}

private Map _nfJson(Object value) {
    def parsed
    try { parsed = value instanceof Map ? value : new groovy.json.JsonSlurper().parseText(value?.toString() ?: '') }
    catch (Exception unreadable) {
        String reason = (unreadable.message ?: unreadable.toString()).toString()
        throw new IllegalStateException("Native form returned unreadable JSON (${reason.take(200)}); inspect the app before retrying".toString())
    }
    if (!(parsed instanceof Map)) throw new IllegalStateException('Native form returned an invalid response')
    if (parsed.status && parsed.status != 'success') throw new IllegalStateException('Native form rejected the request')
    def reported = parsed.configPage instanceof Map && parsed.configPage.error ? parsed.configPage.error : (parsed.error ?: parsed.errorMessage)
    if (reported) throw new IllegalStateException("Native form reported an error: ${reported}; inspect the native editor and logs".toString())
    parsed
}

// mark.posted is set once the hub took the post: it answered with a page, possibly one reporting an app error.
private Map _nfPost(String path, Map values, Map mark = null) {
    def response = hubInternalPostFormRaw(path, _nfBody(values))
    if (response?.status != 200) throw new IllegalStateException("Native form request returned HTTP ${response?.status ?: 'no status'}; inspect the app before retrying".toString())
    Map answer
    try { answer = _nfJson(response.data) }
    catch (IllegalStateException failed) {
        if (mark != null && failed.message?.startsWith('Native form reported an error')) mark.posted = true
        throw failed
    }
    if (mark != null) mark.posted = true
    answer
}

// A post that another step follows (a mode write before its Done, a label repair). The hub can save the fields and then
// fail to render the page; in the browser's one request the Done still runs then, so that failure does not stop the step.
// It is logged, and kept masked in mark.labelSeen for the reply.
private Map _nfPostSaved(Long id, Map values, Map mark) {
    try { return _nfPost('/installedapp/update/json', values, mark) }
    catch (Exception broken) {
        if (!mark.posted) throw broken
        _nfPageError(id, broken, mark)
        return [:]
    }
}

private void _nfPageError(Long id, Exception broken, Map mark) {
    Map masked = _nfFailureLogged(id, "App ${id}: the page failed after its fields were saved".toString(), broken, mark.lock, mark.locals == true)
    if (mark.labelSeen instanceof Map) mark.labelSeen.pageError = "The hub saved the fields, but the app's page then failed: ${masked.error ?: broken.class.name}.${masked.unchecked ? ' ' + masked.unchecked : ''}".toString()
}

private List _nfOptions(Object options) {
    if (options instanceof Map) return options.collect { key, value -> [value: key.toString(), label: _nfText(value)] }
    if (options instanceof List) return options.collectMany { item ->
        item instanceof Map ? _nfOptions(item) : [[value: item.toString(), label: _nfText(item)]]
    }
    null
}

// How the hub marks a button drawn as HTML, read from the button its own buttonLink draws around placeholders.
private Map _nfButtonMarks() {
    String drawn = buttonLink('@name@', '@text@', '@class@', '@state@', '@title@', '@size@')
    String asked = buttonLinkWithConfirm('@name@', '@text@', '@ask@')
    int name = drawn.indexOf('@name@'), text = drawn.indexOf('@text@')
    // From the attribute on: an app's own script can ask first and then make the hub's call, and must not be skipped.
    Closure click = { String html -> int call = html.indexOf('(this)'); html.substring(html.lastIndexOf(' ', call) + 1, call + 6) }
    [named: drawn.substring(name + 6, drawn.indexOf('>', name) + 1), end: drawn.substring(drawn.lastIndexOf('<'), drawn.lastIndexOf('@name@')),
     tagEnd: drawn.substring(text - 2, text), click: click(drawn), askClick: click(asked),
     state: _nfMarkBefore(drawn, '@state@'), title: _nfMarkBefore(drawn, '@title@'), ask: _nfMarkBefore(asked, '@ask@'),
     label: _nfMarkBefore(buttonLinkDisabled('@text@', '@label@', '@title@'), '@label@')]
}

private String _nfMarkBefore(String drawn, String placeholder) {
    String before = drawn.substring(0, drawn.indexOf(placeholder))
    before.substring(before.lastIndexOf(' ') + 1)
}

// Where mark is, quoted as the hub does or with double quotes as some apps do; -1 when it is not there.
private int _nfMarkAt(String html, String mark, int from = 0) {
    int at = html.indexOf(mark, from), other = html.indexOf(mark.replace("'", '"'), from)
    at < 0 || (other >= 0 && other < at) ? other : at
}

private String _nfMarked(String tag, String mark) {
    int at = tag.lastIndexOf(mark)
    if (at < 0) return null
    int from = at + mark.length(), to = tag.indexOf(mark.substring(mark.length() - 1), from)
    _nfEntities(tag.substring(from, to < 0 ? tag.length() : to))
}

// A button that runs the app's own script instead of the hub's click is not one the hub can press.
private void _nfHtml(String html, Map controls, List unsupported) {
    Map hubMarks = nfHubMarks ?: (nfHubMarks = _nfButtonMarks())
    Map doubled = hubMarks.collectEntries { key, mark -> [(key): mark.replace("'", '"')] }
    // The scripts that belong to a listed button.
    int known = 0
    int at = _nfMarkAt(html, hubMarks.named)
    while (at >= 0) {
        int next = _nfMarkAt(html, hubMarks.named, at + 1)
        // The rest of the button is read in the quotes its name is written in.
        boolean twice = html.startsWith(doubled.named, at)
        Map marks = twice ? doubled : hubMarks
        String name = html.substring(html.lastIndexOf(twice ? '"' : "'", at - 1) + 1, at)
        String drawn = html.substring(at + marks.named.length(), next < 0 ? html.length() : next)
        int end = drawn.indexOf("${marks.end}${name}]".toString())
        if (end >= 0) drawn = drawn.substring(0, end)
        int asked = _nfMarkAt(drawn, hubMarks.askClick), click = asked < 0 ? _nfMarkAt(drawn, hubMarks.click) : asked
        boolean asks = asked >= 0
        if (name && end >= 0 && click >= 0) {
            int tagEnd = drawn.indexOf(marks.tagEnd, click)
            String tag = tagEnd < 0 ? drawn : drawn.substring(0, tagEnd)
            Map control = [name: _nfEntities(name), kind: 'button', title: _nfMarked(tag, marks.label) ?: _nfMarked(tag, marks.title) ?: _nfText(drawn), stateAttribute: _nfMarked(tag, marks.state), disabled: false, submitOnChange: tag.contains('submitOnChange')]
            // The page asks this when the app gives no question of its own.
            if (asks) control.confirmation = _nfMarked(tag, marks.ask) ?: 'Are you sure?'
            _nfControl(controls, control)
            known++
        } else {
            unsupported << [label: _nfMarked(drawn, marks.label) ?: _nfMarked(drawn, marks.title) ?: (end >= 0 ? _nfText(drawn) : null) ?: _nfEntities(name),
                            reason: "This button only runs the page's own script in a browser. hub_get_app_config(includeHtml=true) shows what the script does."]
            if (end >= 0) known += drawn.count('onclick=')
        }
        at = next
    }
    if (html.contains('<script') || html.count('onclick=') > known) unsupported << [label: 'Page script', reason: 'The page has a script that only runs in a browser.']
}

// Lists plain buttons as {title: [controlIds]}: a rule's action page repeats the same few titles on every row. Access
// tokens are hidden first, as the pass over the whole reply reads values, not keys.
Map _nfGroupButtons(Map reply) {
    if (!(reply.controls instanceof List)) return reply
    Map buttons = [:]
    List others = []
    reply.controls.each { Map control ->
        if (control.size() > 2) { others << control; return }
        String title = (_redactsAccessTokens() ? _redactAccessTokens(control.title) : control.title) ?: ''
        if (!buttons.containsKey(title)) buttons.put(title, [])
        buttons.get(title) << control.controlId
    }
    reply.controls = others
    if (buttons) reply.buttons = buttons
    if (others.any { it.confirmation }) reply.confirmationNote = "The hub asks the user before it presses a control that has a confirmation. You MUST show the user that confirmation text and get their OK before you activate it, then pass the text as the step's confirmation."
    reply
}

// A child app that a press made: the hub's page lists the app's children, so the new one is the id that was not there before.
private Long _nfNewChild(Map context, Map model) {
    List made = (model.childApps ?: [])*.id*.toString() - context.children
    made.size() == 1 ? made[0].toLong() : null
}

private void _nfControl(Map controls, Map control) {
    String key = [control.name, control.value ?: '', control.stateAttribute ?: ''].collect { _nfEncode(it) }.join('|')
    control.controlId = key
    Map known = controls[key]
    // A page may show one button under two titles (Rule Machine's Cancel and Done editing an action):
    // the browser posts the same request for both, so they are one control.
    if (known != null && control.kind == 'button' && known.kind == 'button' && known.findAll { it.key != 'title' } == control.findAll { it.key != 'title' }) {
        if (control.title && !" / ${known.title} / ".contains(" / ${control.title} / ")) known.title = [known.title, control.title].findAll().join(' / ')
        return
    }
    if (known != null && known != control) throw new IllegalStateException('Native form contains ambiguous controls')
    controls.put(key, control)
}

// The app's own name and mode restriction: the page shows the label and app.restrictedModes, and the
// browser posts them as label and mode[mode], never as settings. trueLabel is the label without the
// HTML an app may decorate it with.
private Object _nfAppValue(Map model, boolean mode) {
    def value = mode ? model.app?.restrictedModes : (model.app?.trueLabel ?: model.app?.label)
    if (!mode) return value
    (value instanceof Map ? value.keySet() : (value instanceof Collection ? value : (value == null ? [] : [value]))).collect { it.toString() }
}

private void _nfAppField(Map fields, Map model, boolean mode, Map node) {
    def current = _nfAppValue(model, mode)
    Map field = [name: mode ? 'mode[mode]' : 'label', title: mode ? 'Set for specific mode(s)' : (_nfText(node.title) ?: 'Assign a name'), type: mode ? 'mode' : 'text',
                 multiple: mode, required: !mode && _nfTrue(node.required), submitOnChange: !mode && _nfTrue(node.submitOnChange), supported: true, device: false,
                 disabled: false, appField: true, value: current, valueSource: 'stored', present: current != null && current != '' && !(current instanceof Collection && current.isEmpty())]
    if (mode) field.options = _nfOptions(model.modeMap)
    field.sidecars = mode ? ['mode[mode].multiple': 'true'] : (node.name && node.type ? [("${node.name}.type".toString()): node.type.toString()] : [:])
    if (fields.containsKey(field.name) && fields[field.name] != field) throw new IllegalStateException('Native form contains ambiguous fields')
    fields.put(field.name, field)
}

// The keys the browser posts for one input.
private Map _nfWire(Map field, String encoded) {
    if (field.appField) return [(field.name): encoded] + (field.sidecars ?: [:])
    [("settings[${field.name}]".toString()): encoded, ("${field.name}.type".toString()): field.type, ("${field.name}.multiple".toString()): field.multiple.toString()]
}

private void _nfWalk(Object node, Map fields, Map controls, List messages, List unsupported, Map model, int position = 0) {
    Closure body = { wrapped ->
    if (node instanceof List) { node.eachWithIndex { item, index -> _nfWalk(item, fields, controls, messages, unsupported, model, index) }; return }
    if (!(node instanceof Map)) return
    // Read before the chain: a comparison chain inside an else-if makes Groovy 2.4 compile the whole chain twice,
    // and the server class is close to its constant-pool limit.
    boolean childApp = node.element == 'app' && node.namespace == 'hubitat' && node.appName instanceof String && node.appName && node.name && node.appId?.toString() == model.app?.id?.toString()
    if (node.element == 'input' && node.name && node.type) {
        String name = node.name.toString()
        String type = node.type.toString()
        if (type == 'button') {
            _nfControl(controls, [name: name, kind: 'button', title: _nfText(node.title), stateAttribute: node.state, disabled: _nfTrue(node.disabled),
                                  submitOnChange: _nfTrue(node.submitOnChange)])
        } else {
            boolean device = _nrIsDeviceType(type)
            // A download-text input only offers its content for download; the page posts nothing for it.
            boolean supported = type != 'download-text'
            // Picking a menu option saves it and submits the page at once.
            Map field = [name: name, title: _nfText(node.title), type: type, multiple: _nfTrue(node.multiple), required: _nfTrue(node.required),
                         submitOnChange: type == 'menu' || _nfTrue(node.submitOnChange), supported: supported, device: device, disabled: _nfTrue(node.disabled)]
            if (!supported) {
                field.filename = node.filename
                field.value = node.filecontent
            } else {
                ['range', 'min', 'max', 'step', 'pattern', 'description'].each { key -> if (node.containsKey(key)) field[key] = node[key] }
                def stored = model.settings instanceof Map ? model.settings.get(name) : null
                boolean exists = model.settings instanceof Map && model.settings.containsKey(name)
                // A device picker and a menu show only their stored value; the page never fills them from defaultValue.
                def current = exists ? stored : ((device || type == 'menu') ? null : node.defaultValue)
                if (device && current instanceof Map) current = current.keySet().collect { it.toString() }
                if (device && !field.multiple && current instanceof List) current = current ? current[0] : null
                if (type == 'password') field.hasValue = current != null && current != ''
                // With Hide passwords and credentials off, a stored password reads back as stored.
                if (type != 'password' || (exists && !_redactsCredentials())) { field.value = current; field.valueSource = exists ? 'stored' : 'default' }
                // The page default the browser posts for an input with no stored value; a password's default is never posted.
                if (!exists && type != 'password' && current != null && current != '' && !(current instanceof Collection && current.isEmpty())) field.defaultValue = current
                field.present = exists && current != null && current != '' && (!(current instanceof Collection) || !current.empty)
                // The page checks every stored value again on each navigation. Only the verdict is kept with
                // the form, and it is bounded.
                if (field.present && !device) {
                    Map checks = [:], storedValue = [:]
                    checks.put(name, [type: type, range: field.range, pattern: node.pattern])
                    storedValue.put(name, current)
                    List problems = _uiNavigationViolations(checks, storedValue)
                    if (problems) field.navProblem = problems[0].problem.toString().take(200)
                }
                field.options = _nfOptions(type == 'mode' ? model.modeMap : node.options)
                if (device) {
                    field.capability = type
                    field.ignore = (node.ignoreDevices instanceof List ? node.ignoreDevices : (node.ignoreDevices?.toString()?.tokenize(',') ?: [])).collect { it.toString() }
                }
            }
            if (fields.containsKey(name) && fields[name] != field) throw new IllegalStateException('Native form contains ambiguous fields')
            fields.put(name, field)
        }
    } else if (childApp) {
        _nfControl(controls, [name: node.name.toString(), value: node.appName, kind: 'create_child', title: _nfText(node.title)])
    } else if (node.element in ['label', 'mode']) {
        _nfAppField(fields, model, node.element == 'mode', node)
    } else if (node.element == 'href') {
        if (node.page && !node.url) {
            String name = "_action_href_${node.name ?: 'name'}|${node.page}|${position + 1}"
            _nfControl(controls, [name: name, kind: 'href', title: _nfText(node.title), page: node.page.toString(),
                                  value: '', params: node.params instanceof Map ? node.params : null])
        } else unsupported << [label: _nfText(node.title), reason: 'This link opens in a browser.']
    } else if (node.element && !(node.element in ['paragraph', 'section', 'input'])) {
        unsupported << [label: node.element.toString(), reason: 'A form cannot drive this page element.']
    }
    ['title', 'description', 'text'].each { key ->
        def value = node[key]
        if (value instanceof String && value.contains('<')) _nfHtml(value, controls, unsupported)
        if (node.element == 'paragraph' && value instanceof String && _nfText(value)) messages << _nfText(value)
    }
    ['sections', 'input', 'body', 'children'].each { key -> if (node[key] instanceof Map || node[key] instanceof List) _nfWalk(node[key], fields, controls, messages, unsupported, model) }
    }
    body.call(null)
}

// Whether a configure page belongs to a Rule Machine rule, matched on its type or app name as hub_get_app_config does.
private boolean _nfRuleMachine(Map model) {
    def type = model?.app?.appType instanceof Map ? model.app.appType : [:]
    [type.name, model?.app?.name].any { _rmIsRuleAppType(type.namespace, it) }
}

// from: the parent page of a sub-page opened directly. A direct render carries no breadcrumb trail,
// so the page's Done would have nowhere to return; the parent becomes the trail, as a link would make it.
// earlier: the lock codes and passwords of the pages before it, as a name or text can still show one a save replaced.
private Map _nfContext(Long id, Map model, String from = null, Map earlier = null) {
    Closure body = { wrapped ->
    if (model.app?.id?.toString() != id.toString() || !(model.configPage instanceof Map)) throw new IllegalStateException('Native response does not identify the requested app and classic form')
    Map page = model.configPage
    Map fields = [:], controls = [:]
    List messages = [], unsupported = []
    _nfWalk(page, fields, controls, messages, unsupported, model)
    if (model.defaultFields) [false, true].each { mode ->
        String name = mode ? 'mode[mode]' : 'label'
        if (!fields.containsKey(name)) _nfAppField(fields, model, mode, [:])
    }
    // A picker's selections of devices the hub no longer has: the browser lists them as "(missing)", still ticked.
    _nfMissing(model).each { row ->
        Map field = fields.get(row.inputName?.toString())
        if (field?.device) field.put('missingDevices', (field.missingDevices ?: []) + [[id: row.deviceId.toString(), label: _nfText(row.displayName)]])
    }
    String trail = model.pageBreadcrumbs && model.pageBreadcrumbs != '%5B%5D' ? model.pageBreadcrumbs.toString() :
        (from ? _nfEncode(groovy.json.JsonOutput.toJson([from])) : '%5B%5D')
    if (page.install || model.doneButton) _nfControl(controls, [name: '_action_update', value: 'Done', kind: 'navigation', title: model.cancelButton ? 'Save' : 'Done'])
    else if (page.nextPage && !page.donePage) _nfControl(controls, [name: '_action_next', value: page.nextPageLabel ?: 'Next', kind: 'navigation', title: page.nextPageLabel ?: 'Next'])
    else if (page.nextPage && page.donePage) _nfControl(controls, [name: '_action_done', value: 'Done', kind: 'navigation', title: 'Done'])
    else if (trail != '%5B%5D') _nfControl(controls, [name: '_action_previous', value: 'Done', kind: 'navigation', title: 'Done (previous page)'])
    if (model.cancelButton) _nfControl(controls, [name: '_action_update', value: 'Cancel', kind: 'navigation', title: 'Cancel'])
    if (model.removeButton) unsupported << [label: 'Remove', reason: 'Use hub_delete_native_app.']
    Map envelope = [id: id.toString(), currentPage: page.name ?: '', pageBreadcrumbs: trail]
    ['returnPath', 'referrer', 'url', 'formAction'].each { key -> if (model.containsKey(key)) envelope[key] = model[key] }
    ['nextPage', 'donePage'].each { key -> if (page[key]) envelope[key] = page[key] }
    if (page.returnPath != null) envelope.returnPath = page.returnPath
    if (page.returnPath == 'list') envelope.referrer = '/installedapp/list?section='
    if (model.app.containsKey('version')) envelope.version = model.app.version
    if (model.cancelButton != null) envelope._cancellable = model.cancelButton
    if (model.paramsForPage instanceof Map) envelope.paramsForPage = _nfEncode(groovy.json.JsonOutput.toJson(model.paramsForPage))
    Map context = [appId: id, children: (model.childApps ?: [])*.id*.toString(), childApps: (model.childApps ?: []).collect { [appId: it.id, label: _nfText(it.label ?: it.name)] }, page: [name: page.name ?: '', title: _nfText(page.title)], fields: fields, controls: controls, messages: messages.unique(),
                   unsupported: unsupported.unique(), envelope: envelope, expires: now() + 300000L, ruleMachine: _nfRuleMachine(model),
                   lock: _nfPageLock(model.settings, earlier)]
    // Only a setting on the page can be replaced from it; App Status types the rest when a text is masked.
    if (model.settings instanceof Map) _appConfigStoredSecrets(model.settings.findAll { k, v -> fields.containsKey(k?.toString()) }, fields.collectEntries { k, f -> [(k): f.type] }, context.lock.texts, context.ruleMachine)
    context
    }
    body.call(null)
}

// The app's selections of deleted devices, on any of its pages. The hub leaves the key out when there are none.
private List _nfMissing(Map model) { (model.missingDeviceSelections ?: []).findAll { it instanceof Map && it.deviceId != null } }

// The lock-code parameters of settings (earlier's own when there are none), with earlier's codes and passwords (texts) added.
private Map _nfPageLock(Object settings, Map earlier) {
    Map lock = settings instanceof Map ? _ruleLockParams(settings) : (earlier ?: [names: [], codes: []])
    lock + [codes: (lock.codes + (earlier?.codes ?: [])).unique(), texts: [:] + (earlier?.texts ?: [:])]
}

private String _nfReloadPath(Long id, Map context) {
    def crumbs = new groovy.json.JsonSlurper().parseText(java.net.URLDecoder.decode(context.envelope.pageBreadcrumbs.toString(), 'UTF-8'))
    if (!(crumbs instanceof List)) throw new IllegalStateException('Native breadcrumbs are malformed')
    List pages = crumbs + (context.page.name ? [context.page.name] : [])
    if (pages.any { !(it instanceof String) || !(it ==~ /[A-Za-z_][A-Za-z0-9_.-]*/) }) throw new IllegalStateException('Native breadcrumbs contain unsupported page names')
    "/installedapp/configure/json/${id}" + (pages ? '/' + pages.collect { _nfEncode(it) }.join('/') : '')
}

// Returns null when the page was kept for later calls, or why it was not. A page past the per-page bounds still
// runs for the rest of the current call, since each step works from the page the step before it returned; only
// keeping it between calls is bounded, so the shared cache stays small.
private Map _nfCache(String key, Map context) {
    Map info = [fields: context.get('fields').size(), controls: context.controls.size()]
    if (info.get('fields') > 256 || info.controls > 256) return _nfNotRetained(key, context, [reason: 'more than 256 fields or controls'] + info)
    // Retain only execution descriptors, and those compactly (_nfKept restores them): a null or false entry is left out,
    // a field's name is its key, and a control's name, value and stateAttribute are in its controlId. Titles, messages,
    // values and option labels stay in the current response, except the app's label, which a mode[mode] submit posts again,
    // and the lock codes and passwords that label is masked by. _nfPrepare reads the other passwords when a submit replaces one.
    String label = context.get('fields').get('label')?.value?.toString() ?: ''
    Map texts = (context.lock?.texts ?: [:]).findAll { text, marker -> label.contains(text.toString()) }
    Map cached = [appId: context.appId, children: context.children, page: [name: context.page.name], envelope: context.envelope, expires: context.expires,
                  fields: [:], controls: [:], backup: context.backup] + (context.lock?.codes || texts ? [lock: [names: [], codes: context.lock.codes, texts: texts]] : [:])
    context.get('fields').each { name, field ->
        Map descriptor = field.findAll { k, v -> v != null && (v != false || k == 'defaultValue') && k in ['type', 'multiple', 'required', 'device', 'disabled', 'present', 'capability', 'ignore', 'range', 'min', 'max', 'step', 'pattern', 'defaultValue', 'appField', 'sidecars', 'navProblem'] }
        if (field.supported == false) descriptor.supported = false
        if (field.options != null) descriptor.optionKeys = field.options*.value
        if (field.appField && name == 'label') descriptor.value = field.value
        // A removal posts the picker's remaining devices again.
        if (field.missingDevices) descriptor.putAll([value: field.value, missingDevices: field.missingDevices.collect { [id: it.id] }])
        cached.get('fields').put(name, descriptor)
    }
    context.controls.each { id, control ->
        cached.controls.put(id, control.findAll { k, v -> v != null && v != false && !(k == 'kind' && v == 'button') && k in ['kind', 'submitOnChange', 'params', 'disabled', 'page', 'confirmation'] })
    }
    int size = groovy.json.JsonOutput.toJson(cached).getBytes('UTF-8').length
    if (size > 24576) return _nfNotRetained(key, context, [reason: 'execution descriptors over 24 KiB'] + info + [bytes: size])
    cached.bytes = size
    // This page replaces any too-large one; a full shared cache records it again below.
    NATIVE_FORM_OVERSIZED.remove(key)
    String full = null
    Map shared = [:]
    synchronized (NATIVE_FORM_CONTEXTS) {
        NATIVE_FORM_CONTEXTS.entrySet().findAll { entry -> entry.value.expires < now() && !NATIVE_FORM_BUSY.containsKey(entry.key) }.each { entry -> NATIVE_FORM_CONTEXTS.remove(entry.key) }
        Map others = [:]
        int total = 0
        // A full cache must not fail the step: a submit's post has already landed, and the next step (its Done) still runs.
        for (pass in [0, 1]) {
            if (pass == 1) {
                if (!full) break
                // A kept page of an app deleted since (by any tool, or in the hub UI) gives up its place.
                others.each { k, v ->
                    try { if (getAppByAppId(v.appId as Long) == null) NATIVE_FORM_CONTEXTS.remove(k) }
                    catch (Exception unread) { mcpLog('warn', 'rm-native', "Could not check whether app ${v.appId} of a kept form page still exists: ${unread.class.name}") }
                }
            }
            others = NATIVE_FORM_CONTEXTS.findAll { k, v -> k != key }
            total = others.values().sum { it.bytes } ?: 0
            full = total + size > 98304 ? 'would pass 96 KiB with this page' : others.size() >= 8 ? 'holds eight other caller workflows' : null
        }
        if (full) shared = [bytes: size, cachedBytes: total, cachedCallers: others.size()]
        else NATIVE_FORM_CONTEXTS.put(key, cached)
    }
    full ? _nfNotRetained(key, context, [reason: "the shared form cache is full: it ${full}; inactive workflows expire after five minutes".toString(), full: true] + info + shared) : null
}

// A kept page with the entries _nfCache leaves out put back, as _nfPrepare reads a page.
private Map _nfKept(Map kept) {
    if (kept == null) return null
    Map fields = [:], controls = [:]
    (kept.get('fields') ?: [:]).each { name, d -> fields.put(name, [name: name] + d + [supported: d.supported != false, multiple: d.multiple == true, required: d.required == true, device: d.device == true, disabled: d.disabled == true, present: d.present == true]) }
    (kept.controls ?: [:]).each { id, c ->
        List parts = id.toString().split('\\|', -1).collect { it ? java.net.URLDecoder.decode(it, 'UTF-8') : null }
        controls.put(id, [name: parts[0], value: parts[1], stateAttribute: parts[2], kind: 'button'] + c + [submitOnChange: c.submitOnChange == true, disabled: c.disabled == true])
    }
    kept + [fields: fields, controls: controls]
}

// Drops the caller's kept page and records, for this caller only, which page was not kept (too large, or the shared
// cache full), so a later submit can say why it has nothing to submit against. The record holds no page content.
private Map _nfNotRetained(String key, Map context, Map why) {
    NATIVE_FORM_CONTEXTS.remove(key)
    NATIVE_FORM_OVERSIZED.entrySet().each { entry -> if (entry.value.expires < now()) NATIVE_FORM_OVERSIZED.remove(entry.key, entry.value) }
    NATIVE_FORM_OVERSIZED.put(key, [appId: context.appId, page: context.page.name, expires: context.expires, full: why.full == true])
    why
}

// Drops kept pages of an app, and their too-large records: every caller's once an operation (a form submit included)
// may have changed the app's pages, otherwise only the calling caller's.
void _nfForgetApp(Object id, Boolean all) {
    String own = all ? null : _nfCallerKey()
    for (Map kept in [NATIVE_FORM_CONTEXTS, NATIVE_FORM_OVERSIZED]) {
        kept.entrySet().each { entry -> if (entry.value.appId?.toString() == id.toString() && (all || entry.key == own)) kept.remove(entry.key, entry.value) }
    }
}

// Drops every caller's kept pages of every app: a created, linked, renamed or deleted hub variable or mode leaves every selector of them stale.
void _nfForgetAllApps(String name, String kind = 'hub variable', Object id = null) {
    int dropped = NATIVE_FORM_CONTEXTS.size()
    NATIVE_FORM_CONTEXTS.clear()
    NATIVE_FORM_OVERSIZED.clear()
    // Recorded past the log level, as the write audit records are, so the drop is on record at the default level.
    // A failure to log must not turn the write that called this into an error.
    if (dropped) { try { _mcpLogRecord(initDebugLogs(), "info", "rm-native", "Dropped ${dropped} kept form page(s) of every caller: a change to ${kind} '${name}'${id == null ? '' : " (id ${id})"} may have landed".toString(), null, null) } catch (Exception ignored) { } }
}

private String _nfOneCallAdvice() {
    'Open it again and send the open, the submits and the Done (or Dones) that save the page in one call, using the controlIds from that page (args.controlsFor returns the controls it names whole); a call holds at most 16 steps, so a larger change goes in several such calls, each with its own open and Dones. See Native Rule Forms in hub_get_tool_guide(section=\'set_rule_reference\').'
}

// The refusal for a submit with nothing kept to submit against.
private String _nfNoContextError(String key, Long id) {
    Map record = NATIVE_FORM_OVERSIZED[key]
    if (record && record.appId == id && record.expires >= now()) {
        String why = record.full ? 'was not kept between calls because the shared form cache was full (inactive caller workflows expire after five minutes)' : 'was too large to keep between calls'
        return "The last page returned for this app (${record.page ?: 'default page'}) ${why}, so there is nothing to submit against. ${_nfOneCallAdvice()}".toString()
    }
    'Open the native form first; its context has expired or is unavailable'
}

private List _nfDevices(Map field) {
    _nrDeviceChoices(field).collect { device ->
        [value: device.id.toString(), label: _nfText(device.label ?: device.name)]
    }
}

private String _nfValue(Map field, Object value) {
    if (!field.supported || field.disabled || (!field.appField && field.name =~ /[\[\]\r\n]/)) throw new IllegalArgumentException("Unsupported or disabled native field: ${field.name}")
    if (_isRedactionMarker(value)) throw new IllegalArgumentException("${field.name} contains a redaction marker, not its real value; send the real value, or omit the field to keep the stored one")
    // A device input also takes the {id: label} map a configuration read returns.
    if (field.device && value instanceof Map) {
        List ids = value.keySet().collect { it.toString() }
        value = field.multiple ? ids : (ids.size() == 1 ? ids[0] : ids)
    }
    Map descriptor = [:] + field
    if (!field.containsKey('optionKeys') && field.options != null) descriptor.optionKeys = field.options*.value
    _nrValidateInput(descriptor, value)
    List values = value instanceof List ? value : [value]
    if (field.device) return values.collect { it.toString() }.join(',')
    if (field.multiple) return groovy.json.JsonOutput.toJson(values.collect { it.toString() })
    if (field.type == 'time') return _nrClock(value)
    // The classic browser removes markup from visible scalar inputs and escapes any remaining '<'; selects
    // and the hidden inputs behind menu and file-text post their value as is.
    if (!(field.type in ['bool', 'enum', 'mode', 'menu', 'file-text'])) {
        String text = value.toString(), prior = null
        while (text != prior) { prior = text; text = text.replaceAll(/(?is)<!--.*?-->|<script\b[^>]*>.*?<\/script\s*>|<style\b[^>]*>.*?<\/style\s*>|<\/?[a-z](?:[^"'>]|"[^"]*"|'[^']*')*>/, '') }
        return text.replace('<', '&lt;')
    }
    value.toString()
}

private Map _nfPublic(Map context, List optionsFor) {
    return { wrapped ->
    List fields = context.get('fields').values().collect { field ->
        Map result = [:] + field
        ['device', 'ignore', 'capability', 'present', 'defaultValue', 'appField', 'sidecars', 'navProblem'].each { result.remove(it) }
        if (field.type == 'password' && _redactsCredentials()) result.redacted = true
        // The whole-result pass keys on a setting's name, and here the token sits under value.
        else if (field.name ==~ /(?i)access_?token/ && result.value instanceof CharSequence && result.value && _redactsAccessTokens()) { result.value = _accessTokenRedactedMarker(); result.redacted = true }
        // The same name rule as hub_get_app_config: a free-text apiKey or brokerPassword is a secret too, outside a rule.
        else if (_appConfigMasksSetting(field.name, field.type, result.value, context.ruleMachine == true)) { result.value = _appConfigRedactedMarker(); result.redacted = true }
        if (field.device && field.name in optionsFor) result.options = _nfDevices(field)
        if (field.device) result.optionsAvailable = true
        result
    }
    // The controlId already holds the name, value and state attribute; a control with no kind is a button.
    [page: context.page, fields: fields, controls: context.controls.values().collect { control ->
        Map out = [controlId: control.controlId, title: control.title]
        if (control.kind != 'button') out.kind = control.kind
        else if (!control.submitOnChange) out.submitOnChange = false
        ['page', 'confirmation'].each { key -> if (control[key]) out[key] = control[key] }
        if (control.disabled) out.disabled = true
        out
    }, messages: context.messages, unsupported: context.unsupported] + (context.childApps ? [childApps: context.childApps] : [:])
    }.call(null)
}

// A Rule Machine rule's page prints its local variables as text (the locals table, the variable editor's value), so the
// values hub_get_rule hides are collected, each -> its marker: a credential-named local, and one named accessToken
// under Hide access tokens. A value under four characters is left out, since it would match ordinary page text.
void _nfLocalSecrets(Long id, Map hidden) {
    def locals = _nrHandle(id).getAllLocalVars()
    (locals instanceof Map ? locals : [:]).each { name, row ->
        def value = row instanceof Map ? row.value : row
        if (value?.toString()?.size() < 4) return
        if (_appConfigMasksSetting(name?.toString(), row instanceof Map && row.type?.toString() == 'boolean' ? 'bool' : 'text', value)) hidden.put(value.toString(), _appConfigRedactedMarker())
        else if (_redactsAccessTokens() && name?.toString() ==~ /(?i)access_?token/ && value instanceof CharSequence) hidden.put(value.toString(), _accessTokenRedactedMarker())
    }
}

// What a form result is masked with, much as hub_get_app_config masks the same page: credential-named URL parameters, the lock-code
// parameters lock names, and the values masked elsewhere wherever the page prints them (a rule's hidden local variables,
// and every stored secret, on any page of the app). unread says why a rule's locals could not be read, unchecked that
// the settings' types were not; fetched is the App Status read, for a failure to reuse.
private Map _nfPageMask(Long id, def nativeApp, Map lock, Map context, Map stored = null) {
    Map hidden = [:] + (lock?.texts ?: [:]), fetched = [:]
    String unread = null
    // The page's own verdict, as its fields are masked with; a call that failed before any page opened has none.
    boolean rm = context?.containsKey('ruleMachine') ? context.ruleMachine == true : _rmIsRuleAppType(nativeApp?.appType?.namespace, nativeApp?.appType?.name)
    if (_rmIsEditableRuleType(nativeApp?.appType?.namespace, nativeApp?.appType?.name)) {
        try { _nfLocalSecrets(id, hidden) }
        catch (Exception failure) {
            mcpLog('warn', 'rm-native', "form on app ${id}: local variables unreadable (${failure.message}); page text not checked for them")
            unread = (failure.message ?: failure.toString()).toString()
        }
    }
    Map fields = context?.get('fields') instanceof Map ? context.get('fields') : [:]
    fields.values().each { Map field ->
        if (_appConfigMasksSetting(field.name, field.type, field.value, rm)) _appConfigMaskedLeaves(field.value, _appConfigRedactedMarker(), hidden, 1)
    }
    // A password field carries no value here, and another page's setting no field, yet the page can print either.
    String unchecked = stored == null ? null : _appConfigPageSecrets(id as Integer, stored, fields.collectEntries { k, f -> [(k): f.type] }, fetched, hidden, rm)
    [mask: (lock ?: [names: [], codes: []]) + [texts: hidden], unread: unread, unchecked: unchecked, fetched: fetched]
}

// mask with every stored secret App Status types (see _appStatusSecrets) and every stored lock code added: for a
// failure's text, which can quote any stored value. unread says why it failed, and the log says so too.
Map _nfFailureMask(Long id, Map mask, Map known = null, Map fetched = [:]) {
    Map hidden = [:] + (mask.texts ?: [:])
    String unread = _appStatusSecrets(id as Integer, fetched, hidden, known)
    if (unread) mcpLog('warn', 'rm-native', "app ${id}: stored secrets could not be checked against a failure's text (${unread})")
    def rows = fetched.status instanceof Map ? fetched.status.appSettings : null
    Map stored = rows instanceof List ? rows.findAll { it instanceof Map && it.name != null }.collectEntries { [(it.name.toString()): it.value] } : [:]
    [mask: mask + [texts: hidden, codes: _nfPageLock(stored, mask).codes], unread: unread]
}

// What a client is told when App Status could not be read for a failure's text: it is masked only as far as it could be.
String _nfUncheckedNote(String unread) {
    "Stored secrets could not be checked against this error text (App Status unreadable: ${unread}), so only URL secrets and lock codes are masked in it; retry for a fully masked error.".toString()
}

// A failure's text and its log entry, masked: lock (URL secrets, lock codes and replaced passwords), a rule's credential-named locals when
// locals, and, for a page's error (any failure when always), every stored secret App Status types, since a failed page
// names no secret input. With no id only URL secrets are masked. Returns [error], plus unchecked (a note for the
// client) when App Status could not be read.
Map _nfFailureLogged(Long id, String what, Throwable failure, Map lock = null, boolean locals = false, boolean always = false) {
    Closure body = { wrapped ->
        String error
        Map mask = null
        String unread = null
        try {
            Map hidden = [:] + (lock?.texts ?: [:])
            if (id != null && locals) {
                try { _nfLocalSecrets(id, hidden) }
                catch (Exception unreadLocals) { mcpLog('warn', 'rm-native', "app ${id}: local variables unreadable (${unreadLocals.message}); the failure's text not checked for them") }
            }
            mask = (lock ?: [names: [], codes: []]) + [texts: hidden]
            if (id != null && (always || failure.message?.contains('Native form reported an error'))) {
                Map checked = _nfFailureMask(id, mask)
                mask = checked.mask
                unread = checked.unread
            }
            error = failure.message == null ? null : _ruleSecretsMasked(failure.message.toString(), mask)
        } catch (Exception unmasked) {
            mask = null
            error = "The operation failed, and its error text could not be masked (${unmasked.class.name}), so it is left out.".toString()
        }
        _nfLogFailure("${what}: ${error}".toString(), failure, mask)
        [error: error] + (unread ? [unchecked: _nfUncheckedNote(unread)] : [:])
    }
    body.call(null)
}

// Logs a failure whose text can quote stored values, its message already masked. The stack is masked whole, then cut,
// so a secret across the cut cannot leave a prefix; with no mask (masking failed) only the class name and the first
// frames are logged, which carry no page values.
void _nfLogFailure(String message, Throwable failure, Map mask) {
    String stack
    if (mask == null) stack = "${failure.class.name} (message withheld: masking failed)\n${_nfFrames(failure)}".toString()
    else {
        try {
            String trace = null
            try { trace = getStackTrace(failure)?.toString() } catch (Exception ignored) { }
            if (!trace) trace = "${failure.class.name}: ${failure.message}\n${_nfFrames(failure)}".toString()
            String line = _exceptionWithLine(failure)
            stack = _ruleSecretsMasked(trace.startsWith(line) ? trace : "${line}\n${trace}".toString(), mask).take(2000)
        } catch (Exception unmasked) { stack = 'stack withheld: masking failed' }
    }
    mcpLog('error', 'rm-native', message, null, [stackTrace: stack])
}

// A failure's first frames, read only where they are logged: frame text names code, never page values.
private String _nfFrames(Throwable failure) {
    try { return failure.getStackTrace()?.take(5)?.collect { it.toString() }?.join('\n') ?: '' }
    catch (Exception ignored) { return '' }
}

// Only display text is rewritten (titles, descriptions, option and device labels, messages, field values); names,
// control ids, option values and page names are sent back to the hub, so they stay. scrub hands _ruleSecretsMasked the
// row's name, by which it judges a {name, value} row (a lock-code parameter's value). A field whose value changed has
// redacted:true and must not be written back.
private Map _nfMaskPage(Map pub, Map pageMask) {
    return { wrapped ->
    Map mask = pageMask.mask
    if (pageMask.unread) pub.localVariablesError = "The rule's local variables could not be read (${pageMask.unread}), so a credential-named local's value is not masked where the page prints it.".toString()
    if (pageMask.unchecked) pub.pageTextNote = pageMask.unchecked
    Closure scrub = { Map row, List keys -> row + _ruleSecretsMasked(row.findAll { k, v -> k in keys || k == 'name' }, mask).findAll { k, v -> k != 'name' } }
    pub.put('fields', pub.get('fields').collect { Map field ->
        // A choice input's value is an option key, device or mode id, sent back as it stands (see _appConfigChoiceInput).
        Map out = scrub(field, _appConfigChoiceInput(field) ? ['title', 'description'] : ['title', 'description', 'value'])
        if (_redactsAccessTokens() && out.value instanceof CharSequence) out.value = _redactAccessTokens(out.value)
        if (out.value != field.value) out.redacted = true
        // Passed under its key, which is how a label that is only a PIN is masked.
        ['options', 'missingDevices'].each { key -> if (out[key] instanceof List) out[key] = out[key].collect { it instanceof Map ? it + _ruleSecretsMasked([label: it.label], mask) : it } }
        out
    })
    pub.controls = pub.controls.collect { scrub(it, ['title']) }
    if (pub.childApps) pub.childApps = pub.childApps.collect { it + _ruleSecretsMasked([label: it.label], mask) }
    pub.page = scrub(pub.page, ['title'])
    pub.messages = _ruleSecretsMasked(pub.messages, _ruleLockOnPage(mask, [pub.get('fields')*.name, pub.messages]))
    pub.unsupported = _ruleSecretsMasked(pub.unsupported, mask)
    pub
    }.call(null)
}

// A page too large to keep is often too large to return whole (a 300-control Room Lighting page is over 50,000
// characters), so it comes back compact; a page left out of a full shared cache comes back whole, as the fitter allows.
// The form is not closed: the page is not kept.
private Map _nfOversizedReply(Map pub, Map notRetained, List optionsFor) {
    if (!notRetained) return pub
    String note = "${notRetained.full ? 'The shared form cache is full, so this page is not kept between calls and' : 'This page is too large to keep between calls, so it'} ran within this call only. To change it: ${_nfOneCallAdvice()}".toString()
    notRetained.full ? pub + [notRetained: notRetained, oversizedNote: note] : _nfCompactPage(pub, optionsFor) + [notRetained: notRetained, compact: true, oversizedNote: note]
}

// Replaces the page's fields with their compact forms, in place.
private Map _nfCompactPage(Map pub, List optionsFor) {
    pub.put('fields', pub.get('fields').collect { Map field ->
        Map out = new LinkedHashMap(field)
        out.remove('description')
        if (field.options instanceof List && field.options.size() > 32 && !(field.name in optionsFor)) {
            out.remove('options')
            out.optionCount = field.options.size()
        }
        if (field.supported == false && field.value instanceof CharSequence) {
            out.remove('value')
            out.valueLength = field.value.length()
        }
        out
    })
    pub
}

// Past the response limit the server replaces the whole result, losing which steps already ran (a button pressed in
// this call has taken effect), so a reply is shortened until it fits, measured after access-token redaction as the
// server measures it. A failure while fitting returns a reply not yet known to be too large unchanged.
private Map _nfFitReply(Map result, String idKey, List controlsFor = null) { _nfFit(result, idKey, null, 1, controlsFor) }
private Map _nfFitRetained(Map result, String idKey, List optionsFor, List controlsFor = null) { _nfFit(result, idKey, optionsFor, 2, controlsFor) }
private Map _nfFitPageless(Map result, String idKey) { _nfFit(result, idKey, null, 0, null) }

// shape: 0 a reply with no page, 1 a page too large to keep, 2 a page kept for the next call or left out of a full
// shared cache (oversizedNote says which).
private Map _nfFit(Map result, String idKey, List optionsFor, shape, List controlsFor) {
    return { wrapped ->
    def known = shape == 1
    try {
        if (_redactsAccessTokens()) result = _redactAccessTokens(result)
        def budget = _responseSizeLimitBytes() - 2048
        Closure fits = { Map reply -> _toolResultEnvelopeBytes(reply) <= budget }
        if (fits(result)) return result
        known = true
        // The reply lists plain buttons by title, which is far shorter than one entry each.
        Map grouped = shape == 0 ? [:] : _nfGroupButtons(new LinkedHashMap(result))
        if (grouped.buttons && fits(grouped)) return grouped
        if (shape == 0) {
            Map base = _nfCountDefaults(result)
            Map error = base.error == null ? [:] : [error: _cutTextMiddle(base.error, 3000, 500, 500, null)]
            Map note = base.note == null ? [:] : [note: _cutTextMiddle(base.note, 3000, 500, 500, null)]
            return [base, base + note, base + error, base + error + note].find(fits) ?: _nfMinimalReply(result, idKey, fits, null)
        }
        // A page title is cut as a message is, first, so a long one cannot crowd out the page's content.
        def titleCut = result.page instanceof Map && result.page.title instanceof CharSequence && result.page.title.length() > 360
        if (titleCut) result = result + [page: result.page + [title: _cutTextMiddle(result.page.title, 200, 100, 60, null)]]
        String cutTitle = titleCut ? ', and cuts the middle of the page title' : ''
        if (shape == 1 && titleCut) {
            Map candidate = _nfFirstFit([[result, 'cuts the middle of the page title']], 'oversizedNote', "${result.oversizedNote} This reply would pass the response limit, so it", '.', fits)
            if (candidate) return candidate
        }
        if (shape == 2) {
            Map compact = _nfCompactPage(new LinkedHashMap(result), optionsFor) + [compact: true]
            Map trimmed = new LinkedHashMap(compact), base = new LinkedHashMap(result)
            trimmed.remove('messages')
            base.remove('messages')
            String summary = 'gives the page in compact form (no field descriptions, long option lists or download contents)'
            def messages = result.messages instanceof List && !result.messages.isEmpty()
            Map candidate = _nfFirstFit([[result, titleCut ? 'cuts the middle of the page title' : null], messages ? [base, "leaves out the page's messages${cutTitle}"] : null,
                [compact, "${summary}${cutTitle}"], messages ? [trimmed, "${summary}, without its messages${cutTitle}"] : null],
                result.oversizedNote ? 'oversizedNote' : 'responseLimitNote', "${result.oversizedNote ? result.oversizedNote + ' This reply' : 'This page is kept for the next call, but this reply'} would pass the response limit, so it", '.', fits)
            if (candidate) return candidate
            result = compact
        }
        Map outcome = result.findAll { k, v -> k in ['success', idKey, 'completed', 'backup', 'closed', 'notRetained', 'compact', 'page', 'createdAppId', 'pageChecksNote', 'localVariablesError', 'defaultsPosted', 'defaultsNotPosted', 'labelRestored', 'note', 'fieldsNotLanded', 'error'] }
        // A control named in controlsFor stays whole at every step that lists controls, and on its own after them.
        List wanted = controlsFor ?: [], named = result.controls.findAll { it.controlId in wanted }
        Map titled = [controls: result.controls.collect { Map control ->
            control.title instanceof CharSequence && !(control.controlId in wanted) ? control + [title: _cutTextMiddle(control.title, 20, 40, 4, '...')] : control
        }, unsupported: result.unsupported], ids = [controlIds: result.controls*.controlId, unsupported: result.unsupported] + (named ? [controls: named] : [:])
        // Each field keeps its compact form, with a long text value given as its length, as a download-only file's
        // content is (supported:false tells the two apart).
        Map page = outcome + [fields: (result.get('fields') ?: []).collect { Map field ->
            Map out = new LinkedHashMap(field)
            if (field.value instanceof CharSequence && field.value.length() > 200) out.put('valueLength', out.remove('value').length())
            out
        }, messages: (result.messages ?: []).collect { _cutTextMiddle(it, 200, 100, 60, null) }]
        String cut = "any field's text value over 200 characters (given as valueLength; the fields are otherwise in compact form) and the middle of each message over 360 characters"
        String whole = named ? 'except the controls named in controlsFor, which come back whole' : wanted ? 'no controlId in controlsFor is on this page' : 'name a control in controlsFor to get it whole'
        String shortened = "shortens each control title over 64 characters to its first 20 and last 40 (${whole})"
        String dropped = "each control's title, kind, link page, confirmation, disabled flag and submitOnChange flag, and lists only its controlIds (${whole})"
        _nfFirstFit([[page + titled, "${cut}, and ${shortened}${cutTitle}"], [page + ids, "${cut}, and ${dropped}${cutTitle}"],
            [outcome + titled, "its fields and messages and ${shortened}${cutTitle}"],
            [outcome + ids, "its fields, its messages and ${dropped}${cutTitle}"],
            named ? [outcome + [controls: named], "its fields, its messages, its controlIds, unsupported and every control except those named in controlsFor${cutTitle}"] : null,
            named ? [outcome + [page: [name: result.page?.name], controls: named], "its fields, its messages, its controlIds, unsupported, the page's title and every control except those named in controlsFor"] : null,
            [outcome, "its fields, its messages, its controls, its controlIds and unsupported (${named ? 'the controls named in controlsFor too, so name fewer' : wanted ? 'no controlId in controlsFor is on this page, so name ones that are' : 'name the controls you need in controlsFor to get them'}, or change this page in the hub's own UI)${cutTitle}"]],
            result.oversizedNote ? 'oversizedNote' : 'responseLimitNote',
            "${result.oversizedNote ?: 'This page is kept for the next call.'} The page is too large to show within the response limit, so this reply leaves out",
            '; the steps listed in completed ran.', fits) ?: _nfMinimalReply(result, idKey, fits, null)
    } catch (Exception e) {
        // The last resort reuses the helpers that may have thrown; if it throws too, the status keys, each step's kind, the
        // backup key and the start of the error are kept without any helper, so the size guard cannot replace them. The
        // logs carry only the class (a failed serialization's message can quote the reply) and cannot fail the reply.
        Map reply
        String failed = "Fitting a form reply to the response limit failed: ${e.class.name}"
        try { reply = known ? _nfMinimalReply(result, idKey, null, 'This reply could not be fitted to the response limit, so it keeps only') : result }
        catch (Exception again) {
            failed += "; the last-resort reply failed too: ${again.class.name}"
            reply = result.findAll { k, v -> k in ['success', idKey, 'partial', 'remainingSteps', 'reopenRequired', 'closed', 'createdAppId', 'pageChecksNote', 'labelRestored', 'fieldsNotLanded'] } +
                [completed: (result.completed ?: []).collect { Map step -> [kind: step.kind] }, backup: [backupKey: result.backup instanceof Map ? result.backup.backupKey?.toString()?.take(200) : null],
                 error: result.error?.toString()?.take(1000), responseLimitNote: "This reply could not be fitted to the response limit, so it keeps only the status keys, each step's kind, the backup key and the start of the error. Inspect the app before acting again.${result.oversizedNote ? ' ' + result.oversizedNote : ''}".toString()]
        }
        try { mcpLog('warn', 'rm-native', failed) } catch (Exception unlogged) { }
        reply
    }
    }.call(null)
}

// The first of steps, each [reply, the phrase that completes lead in the note under key], that fits, tried as it is and
// then with its defaults reports as counts; a step with no phrase is tried only with counts (so not at all when it has
// no defaults reports), and a null step is skipped.
private Map _nfFirstFit(List steps, String key, String lead, String end, Closure fits) {
    for (List step in steps) {
        if (step == null) continue
        Map reply = step[0]
        for (count in [false, true]) {
            if (count && !reply.containsKey('defaultsPosted') && !reply.containsKey('defaultsNotPosted')) break
            String what = [step[1], count ? 'gives the defaults reports as counts' : null].findAll().join(', and ')
            if (!what) continue
            Map candidate = (count ? _nfCountDefaults(reply) : reply) + [(key): "${lead} ${what}${end}".toString()]
            if (fits(candidate)) return candidate
        }
    }
    null
}

// The reply with defaultsPosted and defaultsNotPosted replaced by defaultsPostedCount and defaultsNotPostedCount.
private Map _nfCountDefaults(Map reply) {
    Map out = new LinkedHashMap(reply)
    ['defaultsPosted', 'defaultsNotPosted'].each { key -> if (out.containsKey(key)) out.put(key + 'Count', out.remove(key).size()) }
    out
}

// The last step of every fitter. Without fits, or when even this does not fit, it is built from short values only and
// not measured; a page name or backup key over 200 characters is left out, since a cut one would not work.
private Map _nfMinimalReply(Map result, String idKey, Closure fits, String why) {
    return { wrapped ->
    def full = fits != null
    Closure kept = { v -> v instanceof CharSequence && (full || v.length() <= 200) ? v.toString() : null }
    Map reply = _nfCountDefaults(result.findAll { k, v -> k in ['success', idKey, 'partial', 'remainingSteps', 'reopenRequired', 'closed', 'notRetained', 'compact', 'createdAppId', 'pageChecksNote', 'labelRestored', 'fieldsNotLanded', 'defaultsPosted', 'defaultsNotPosted'] || (full && k in ['completed', 'backup']) })
    if (!full) reply.completed = (result.completed ?: []).collect { Map step -> [kind: step.kind] + (step.retained == false ? [retained: false] : [:]) }
    def pageName = kept(result.page instanceof Map ? result.page.name : null)
    def backupKey = full ? null : kept(result.backup instanceof Map ? result.backup.backupKey : null)
    if (pageName != null) reply.page = [name: pageName]
    if (backupKey) reply.backup = [backupKey: backupKey]
    for (key in ['error', 'note']) {
        def text = result.get(key)
        if (text != null) reply.put(key, _cutTextMiddle(text, 700, 300, 0, null))
    }
    def counted = result.containsKey('defaultsPosted') || result.containsKey('defaultsNotPosted')
    reply.responseLimitNote = "${full ? "Even the outcome is too long for the response limit, so this reply leaves out the page's title and content and localVariablesError, if any, ${counted ? 'gives the defaults reports as counts, ' : ''}and cuts a long error or note in the middle; the steps listed in completed ran." : "${why} the kind of each step that ran, the page name and backup key when short, the error and note cut in the middle, the label result, the defaults counts and the short status keys."} Inspect the app before acting again.${result.oversizedNote ? ' ' + result.oversizedNote : ''}".toString()
    full && !fits(reply) ? _nfMinimalReply(result, idKey, null, 'Even the minimal reply is too long for the response limit, so this reply keeps only') : reply
    }.call(null)
}

// The recovery point a form workflow takes before its first render: Rule Machine rules and Button
// Rules use their exact native export, the Rule Machine parent has no child state to restore, and
// every other classic app uses the generic configuration snapshot of the page being worked on (page
// is null for the default page), since rendering another page can reset a stateful wizard. Skipped
// when pre-edit backups are off. reason names the operation the backup is taken for.
private Map _nfBackup(Long id, def nativeApp, String page, String reason, String protectedKey = null) {
    boolean builtIn = nativeApp?.appType?.namespace == 'hubitat'
    if (builtIn && nativeApp.appType.name == 'Rule Machine') return [skipped: true, reason: 'Parent creation/navigation has no existing child state to restore; opening a child starts its own protected workflow']
    if (_rmIsEditableRuleType(nativeApp?.appType?.namespace, nativeApp?.appType?.name)) return _ndEditBackup(id, reason)
    if (_effectiveBackupSetting('backupBeforeRuleEdits') == 'false') return [skipped: true, reason: 'Automatic pre-edit backups are disabled']
    protectedKey == null ? _rmBackupBeforeEdit(id.toInteger(), reason, page) : _rmBackupBeforeEdit(id.toInteger(), reason, page, protectedKey)
}

private Map _nfDefaultsReport(List posted, List rejected) {
    (posted ? [defaultsPosted: new LinkedHashSet(posted) as List] : [:]) + (rejected ? [defaultsNotPosted: new LinkedHashSet(rejected) as List] : [:]) + _uiUncheckedNote()
}

// One form operation at a time per caller and per app.
private void _nfAcquire(Long id) {
    String key = _nfCallerKey()
    if (NATIVE_FORM_BUSY.putIfAbsent(key, true) != null) throw new IllegalStateException('This caller already has an active form operation')
    if (NATIVE_FORM_BUSY.putIfAbsent(_nfKey(id), true) != null) {
        NATIVE_FORM_BUSY.remove(key)
        throw new IllegalStateException('This app already has an active form operation')
    }
}

private void _nfRelease(Long id) { NATIVE_FORM_BUSY.remove(_nfKey(id)); NATIVE_FORM_BUSY.remove(_nfCallerKey()) }

private Map _nfPage(Long id, String page = null) {
    _nfJson(hubInternalGet("/installedapp/configure/json/${id}" + (page ? "/${_nfEncode(page)}" : '')))
}

// One submit of the current page, checked in full before anything is written: the supplied fields,
// the page defaults the browser posts with them, the activated control, and the required inputs a
// navigation would leave empty.
private Map _nfPrepare(Long id, Map context, Map supplied, String activate, String toolName, String confirmation = null, Map removals = null) {
    return { wrapped ->
    Map body = [:] + context.envelope
    supplied.each { name, value ->
        Map field = context.get('fields').get(name)
        if (!field && context.controls.values().any { it.kind == 'button' && it.name == name }) throw new IllegalArgumentException("${name} is a button on the current native page, not a field; activate its controlId instead")
        if (!field) throw new IllegalArgumentException("Field is not present on the current native page: ${name}")
        body.putAll(_nfWire(field, _nfValue(field, value)))
    }
    // As the browser's picker does when a missing device is unticked: the removed ids go beside the devices that stay.
    // Posting only the devices that stay leaves the missing ones stored.
    removals?.each { name, ids ->
        Map field = context.get('fields').get(name)
        List gone = ids*.toString().unique()
        List unlisted = gone - (field?.missingDevices ?: [])*.id
        if (unlisted || !field.supported || field.disabled) throw new IllegalArgumentException("removeMissingDevices: ${field?.missingDevices ? "${name} is disabled or does not list ${unlisted.join(', ')} in missingDevices" : "${name} is not a field with missingDevices on the current native page"}. Nothing was written.".toString())
        body.put("removeMissingDevices[${name}]".toString(), gone.join(','))
        if (!supplied.containsKey(name)) body.putAll(_nfWire(field, ((field.value instanceof List ? field.value : [field.value]) - null)*.toString().findAll { it && !(it in gone) }.join(',')))
    }
    // The browser posts label with every mode[mode]; a mode post without it puts back the label the hub last persisted.
    Map label = context.get('fields').get('label')
    if (body.containsKey('mode[mode]') && !body.containsKey('label') && label?.appField && label.present) body.putAll(_nfWire(label, _nfValue(label, label.value)))
    // The browser posts every input on the page, so an unset input saves its default.
    List defaults = []
    List rejected = []
    context.get('fields').each { name, field ->
        if (supplied.containsKey(name) || field.present || !field.containsKey('defaultValue') || field.disabled || !field.supported) return
        String encoded
        try { encoded = _nfValue(field, field.defaultValue) }
        catch (IllegalArgumentException refused) {
            mcpLog('debug', 'rm-native', "${toolName} form: page default of ${name} on app ${id} not posted: ${refused.message}")
            rejected << [name: name, reason: refused.message]
            return
        }
        defaults << name
        body.putAll(_nfWire(field, encoded))
    }
    Map control = null
    String reloadPath = null
    String schedule = null
    if (activate) {
        control = context.controls[activate]
        if (!control) throw new IllegalArgumentException('Choose one exact returned native controlId')
        if (control.disabled) throw new IllegalArgumentException('The native control is disabled')
        if (removals && (control.value == 'Cancel' || control.kind == 'create_child' || (control.kind == 'button' && !control.submitOnChange))) throw new IllegalArgumentException('This control does not save the page: submit removeMissingDevices without it, in its own step')
        if (control.confirmation && confirmation != control.confirmation) throw new IllegalArgumentException("The hub asks the user before it presses this control: \"${control.confirmation}\" You MUST show the user that text and get their OK, then activate it again with the step's confirmation set to that exact text.".toString())
        if (control.kind == 'create_child' && supplied) throw new IllegalArgumentException('Submit parent fields separately before creating a child')
        if (control.kind == 'button' && !control.submitOnChange && supplied) throw new IllegalArgumentException('Submit fields separately before a button that reloads the native page')
        if (control.kind == 'button' && !control.submitOnChange) reloadPath = _nfReloadPath(id, context)
        if (control.kind in ['href', 'navigation'] && control.value != 'Cancel') {
            // The page validates the whole form before it navigates: what this submit posts, required inputs
            // left empty, and the stored values, whose verdict was taken when the page was read.
            Map schema = [:], values = [:]
            List stored = []
            context.get('fields').each { name, field ->
                String key = _nfWire(field, '').keySet().first()
                if (!body.containsKey(key) && field.present) {
                    if (field.navProblem && !field.disabled) stored << [name: name, problem: field.navProblem]
                    return
                }
                schema.put(name, [type: field.type, required: field.required, range: field.range, pattern: field.pattern, disabled: field.disabled])
                values.put(name, body.containsKey(key) ? body[key] : null)
            }
            List problems = _uiNavigationViolations(schema, values) + stored
            if (problems) throw new IllegalArgumentException("The page refuses to leave until these are fixed: ${problems.collect { "${it.name}: ${it.problem}" }.join('; ')}")
        }
        schedule = _nfScheduleNumber(id, context, control)
        if (schedule && !supplied && !defaults) _nfCheckSchedule(id, schedule)
    }
    if (confirmation && !control?.confirmation) throw new IllegalArgumentException("${control ? "${activate} asks for no confirmation" : 'A confirmation needs activate, the control that asks for it'}, so nothing was sent. Check that this is the control you meant; send a confirmation only with one that shows it.".toString())
    // Cancel posts no label check: the caller gives the page's changes up.
    Map named = body.containsKey('label') && control?.value != 'Cancel' ? [field: label, value: body.label, supplied: supplied.containsKey('label')] : null
    Map relabel = body.containsKey('mode[mode]') ? named : null
    // With the passwords this submit sends; a kept page does not say whether it is a rule's, so type alone decides there.
    Map lock = _nfPageLock(null, context.lock)
    _appConfigStoredSecrets(supplied, context.get('fields').collectEntries { name, field -> [(name): field.type] }, lock.texts, context.ruleMachine != false)
    // A kept page holds no other password, and after this submit the hub no longer holds one it replaces, so it is read
    // now or not replaced: the page could print it unmasked.
    if (context.ruleMachine == null && supplied.any { name, v ->
        Map field = context.get('fields').get(name)
        field.present && _appConfigIsSecretSetting(name.toString(), field.type, 'x', false)
    }) {
        Map stored = _nfFailureMask(id, lock)
        if (stored.unread) throw new IllegalStateException("Nothing was written: the password this replaces could not be read to mask it (App Status unreadable: ${stored.unread}). Retry, or open the page and submit in one call.".toString())
        lock = stored.mask
    }
    [body: body, control: control, schedule: schedule, writes: supplied || defaults, reload: reloadPath, defaults: defaults, rejected: rejected, envelope: context.envelope, relabel: relabel, named: named, lock: lock]
    }.call(null)
}

// The number of the trigger whose Periodic Schedule page this control leaves by Done, or null. Cancel gives the page up.
private String _nfScheduleNumber(Long id, Map context, Map control) {
    if (control.kind != 'navigation' || control.value == 'Cancel' || context.page.name != 'periodic') return null
    String field = context.get('fields').keySet().find { it.startsWith('whichPeriod') }
    def type = field ? getAppByAppId(id)?.appType : null
    _rmIsEditableRuleType(type?.namespace, type?.name) ? field - 'whichPeriod' : null
}

// The page's Done saves an unfinished schedule as an empty trigger, so the rule's own check runs first.
private void _nfCheckSchedule(Long id, String number) {
    def problem = _nrHandle(id).periodicScheduleError(number)
    if (problem) throw new IllegalArgumentException("Done was not pressed, because the Periodic Schedule is not complete: ${problem}".toString())
}

// Performs a prepared submit as the browser does, except that a mode write with a Done, Next or link is posted as two
// requests (below), and a Periodic Schedule's fields are saved and checked before its Done. Returns the hub's answer as model, plus createdId
// for a child it created (with createdMismatch when that child is not the requested type under this
// parent), posted when the page itself was posted, and the label repair
// of a mode write (labelRestored or labelLost). plan.posted is set once the hub took the page post, so a caller
// knows it even when the answer reports an error or the label repair throws. plan.labelSeen gets the label check: the
// label posted, unmasked, as wanted, whether the caller supplied it, and labelRestored or labelLost; and pageError, the
// masked note on a page that failed after its fields were saved. plan.timeout,
// in seconds, replaces the default for the page read after a click on a button that does not submit the page.
private Map _nfExecute(Long id, Map plan) {
    Map control = plan.control
    Map body = plan.body
    if (control?.kind == 'create_child') {
        // The native HTTP client encodes the path; pre-encoding names escapes percent signs twice.
        Long createdId = _nrCreatedAppId(hubInternalGetRaw("/installedapp/createchild/hubitat/${control.value}/parent/${id}"))
        if (createdId == null) throw new IllegalStateException('Native child creation did not return an app ID; inspect the parent before retrying')
        def child = getAppByAppId(createdId)
        boolean matches = child?.parentAppId?.toString() == id.toString() && child?.appType?.namespace == 'hubitat' && child?.appType?.name == control.value
        return [model: [location: 'child_created'], createdId: createdId,
                createdMismatch: matches ? null : "Created app ${createdId} did not match the native parent and child type".toString()]
    }
    if (control?.kind == 'button') {
        Map button = [id: id, name: control.name]
        button["settings[${control.name}]".toString()] = 'clicked'
        button["${control.name}.type".toString()] = 'button'
        if (control.stateAttribute) button.stateAttribute = control.stateAttribute
        _nfPost('/installedapp/btn', button)
        if (!control.submitOnChange) return [model: _nfJson(plan.timeout ? hubInternalGet(plan.reload, null, plan.timeout) : hubInternalGet(plan.reload))]
    } else if (control) {
        // A mode write can lose the app's name, and the app's own code, which may set a name of its own, runs on the
        // Done. So the fields are posted first, the name is checked, and the Done, Next or link follows on its own.
        if (plan.relabel) {
            Map fieldsOnly = plan + [control: null, pressing: true]
            Map saved
            try { saved = _nfExecute(id, fieldsOnly) }
            finally { if (fieldsOnly.posted) plan.posted = true }
            body = [:] + plan.envelope
            if (saved.model.app?.containsKey('version')) body.version = saved.model.app.version
            Map pressed
            try { pressed = _nfExecute(id, plan + [body: body, relabel: null]) }
            catch (Exception failed) {
                // A caller that keeps labelSeen reports the label beside the failure; for any other, the error says it.
                if (!saved.labelLost || plan.labelSeen instanceof Map) throw failed
                throw new IllegalStateException("${failed.message ?: failed} ${_nfLabelLostError(saved.labelLost)}".toString(), failed)
            }
            return saved.findAll { k, v -> k in ['labelRestored', 'labelLost'] } + pressed
        }
        if (plan.schedule && plan.writes) {
            // The rule checks what it has stored, so the fields are saved before the check and the Done.
            Map fieldsOnly = plan + [control: null]
            Map saved
            try { saved = _nfExecute(id, fieldsOnly) }
            finally { if (fieldsOnly.posted) plan.posted = true }
            body = [:] + plan.envelope
            if (saved.model.app?.containsKey('version')) body.version = saved.model.app.version
            _nfCheckSchedule(id, plan.schedule)
        }
        body = [:] + body
        body.put(control.name, control.value ?: '')
        if (control.params != null) body["params_for${control.name}".toString()] = _nfEncode(groovy.json.JsonOutput.toJson(control.params))
    }
    Exception broken = null
    Map model = [:]
    if (plan.pressing) model = _nfPostSaved(id, body, plan)
    else {
        try { model = _nfPost('/installedapp/update/json', body, plan) }
        catch (Exception failed) {
            // The hub took the mode write, so the name is checked all the same.
            if (!(plan.posted && plan.relabel)) throw failed
            broken = failed
        }
    }
    Map label = plan.relabel ? _nfRelabel(id, plan, model) : [:]
    if (plan.relabel && plan.labelSeen instanceof Map) plan.labelSeen.putAll([wanted: _nfLabelText(plan.relabel.field, plan.relabel.value), supplied: plan.relabel.supplied] + label.findAll { k, v -> k in ['labelRestored', 'labelLost'] })
    if (broken != null) {
        // The label repair renders the same failing page, and the caller reports that failure.
        if (plan.labelSeen instanceof Map) plan.labelSeen.remove('pageError')
        if (!label.labelLost || plan.labelSeen instanceof Map) throw broken
        throw new IllegalStateException("${broken.message} ${_nfLabelLostError(label.labelLost)}".toString(), broken)
    }
    [model: model, posted: true] + label
}

// _nfExecute, adding the plan's defaults reports to posted and rejected once the hub took its page post, even when
// what follows the post throws.
private Map _nfRun(Long id, Map plan, List posted, List rejected) {
    try { return _nfExecute(id, plan) }
    finally { if (plan.posted) { posted.addAll(plan.defaults); rejected.addAll(plan.rejected) } }
}

// The posted label as the hub shows it: markup removed and '<' escaped, as the browser posts it.
private String _nfLabelText(Map field, Object value) {
    if (value == null || value.toString().trim() == '') return ''
    try { return _nfValue(field, value.toString()).trim() }
    catch (IllegalArgumentException unusable) { return value.toString().trim() }
}

// The hub's save of a mode write can store an older label than the one posted with it (live, 4 of 8
// writes), while a label posted alone lands. So the stored label is read back, and the label is posted
// again on its own, at most twice. The answer to the post is no proof: it shows the label posted (live).
// statusJson runs none of the app's page code, which can reset a wizard.
// A failed read or repair is reported as an unchecked label, so the Done, Next or link that follows is still sent.
private Map _nfRelabel(Long id, Map plan, Map answer) {
    String wanted = _nfLabelText(plan.relabel.field, plan.relabel.value)
    // The posted name or a page's error can hold a lock code or password this save replaced, so the page's are kept
    // beside the answer's.
    plan = plan + [lock: _nfPageLock(answer.settings, plan.lock)]
    try { return _nfRelabelChecked(id, plan, answer, wanted) }
    catch (Exception unchecked) {
        // The error can quote a stored value, so it is masked as a failed step's is.
        Map masked = _nfFailureLogged(id, "App ${id}: the label could not be checked after a mode write".toString(), unchecked, plan.lock, plan.locals == true)
        return [labelLost: [posted: _nfLabelMasked(wanted, plan), unchecked: masked.error ?: unchecked.class.name, note: masked.unchecked]]
    }
}

private Map _nfRelabelChecked(Long id, Map plan, Map answer, String wanted) {
    Map field = plan.relabel.field
    Map status = _nfJson(hubInternalGet("/installedapp/statusJson/${id}"))
    Map app = _nfStoredApp(status)
    String shown = _nfLabelText(field, app?.trueLabel ?: app?.label)
    if (shown == wanted) return [:]
    // The posted name can hold a password of any of the app's pages, which the same App Status read types. The older one is
    // never quoted: it can come from several saves back (live) and hold a secret the hub no longer stores.
    plan.lock = _nfFailureMask(id, plan.lock, null, [status: status]).mask
    Map rendered = null
    for (int attempt = 1; attempt <= 2 && shown != wanted; attempt++) {
        mcpLog('warn', 'rm-native', "App ${id}: the hub's mode write left an older label; posting the label again (${attempt} of 2)")
        // The label alone, as a label posted with mode[mode] is the one that gets lost.
        Map repair = [:] + plan.envelope + _nfWire(field, plan.relabel.value)
        if (app?.containsKey('version')) repair.version = app.version
        Map reply = _nfPostSaved(id, repair, [lock: plan.lock, locals: plan.locals, labelSeen: plan.labelSeen])
        if (reply.configPage instanceof Map) rendered = reply
        app = _nfStoredApp(_nfJson(hubInternalGet("/installedapp/statusJson/${id}")))
        shown = _nfLabelText(field, app?.trueLabel ?: app?.label)
    }
    Map page = rendered ?: answer
    Map current = answer.location == null && page.configPage instanceof Map ? [model: page + [app: (page.app ?: [:]) + app]] : [:]
    (shown == wanted ? [labelRestored: true] : [labelLost: [posted: _nfLabelMasked(wanted, plan)]]) + current
}

// A label as it is reported: a URL password or credential parameter in it is masked as in any page text, and
// so are a lock code that is the whole label and a stored password.
private String _nfLabelMasked(String label, Map plan) { _ruleSecretsMasked([label: label], plan.lock ?: [names: [], codes: []]).label }

private Map _nfStoredApp(Map status) { status.installedApp.subMap(['label', 'trueLabel', 'version']) }

private String _nfLabelRestoredNote() { "The hub's mode write put back an older label, so the label was posted again on its own." }

private String _nfLabelLostError(Map lost) {
    if (lost.unchecked) return ("The app's name could not be checked after its mode write (${lost.unchecked}): read the app and set its label again if it is not '${lost.posted}'." + (lost.note ? " ${lost.note}" : '')).toString()
    "The hub's mode write put back an older label, and posting '${lost.posted}' again on its own did not change it.".toString()
}

// The label outcome so far, with a step's check added. A lost label is settled only by a check of that label or of a new
// one the caller sent: the page shows the older label after a loss, so the next mode write posts and confirms that one.
private Map _nfLabelSettled(Map earlier, Map step) {
    if (!step || (earlier.labelLost && !step.supplied && step.wanted != earlier.wanted)) return earlier
    step.labelLost || step.labelRestored || earlier.labelLost ? step : earlier
}

// The label outcome of a form workflow's submits, as result keys.
private Map _nfLabelReport(Map outcome) {
    if (outcome?.labelLost) return [success: false, fieldsNotLanded: ['label'], error: _nfLabelLostError(outcome.labelLost)]
    outcome?.labelRestored ? [labelRestored: true, note: _nfLabelRestoredNote()] : [:]
}

Map toolCallAppForm(Map args, String toolName = 'hub_set_native_app') {
    return { wrapped ->
    String idKey = toolName == 'hub_set_rule' ? 'ruleId' : 'appId'
    def rawId = args.get(idKey)
    List validKeys = [idKey, 'steps', 'optionsFor', 'controlsFor', 'confirm', 'bestPracticeKey']
    List unknownArgs = args.keySet().findAll { !(it in validKeys) }.collect { it.toString() }
    if (unknownArgs) throw new IllegalArgumentException("Unknown args property: ${unknownArgs.join(', ')}. Valid: ${validKeys.join(', ')}.".toString())
    if (_exactIntId(rawId) == null) throw new IllegalArgumentException("A positive ${idKey} is required".toString())
    if (!(args.steps instanceof List) || args.steps.size() < 1 || args.steps.size() > 16) throw new IllegalArgumentException('Provide 1 through 16 open/submit steps')
    List optionsFor = args.optionsFor ?: [], controlsFor = args.controlsFor ?: []
    if (!(optionsFor instanceof List) || optionsFor.size() > 32 || optionsFor.any { !(it instanceof String) }) throw new IllegalArgumentException('optionsFor must contain at most 32 field names')
    if (!(controlsFor instanceof List) || controlsFor.size() > 32 || controlsFor.any { !(it instanceof String) }) throw new IllegalArgumentException('controlsFor must contain at most 32 controlIds')
    args.steps.each { step ->
        if (!(step instanceof Map) || !(step.kind in ['open', 'submit'])) throw new IllegalArgumentException('Unknown form step')
        List keys = step.kind == 'open' ? ['kind', 'page', 'from'] : ['kind', 'expectPage', 'fields', 'activate', 'confirmation', 'removeMissingDevices']
        def unknownKey = step.keySet().find { !(it in keys) }
        if (unknownKey != null) throw new IllegalArgumentException("Unknown form step property: ${unknownKey}. Valid for ${step.kind}: ${keys.join(', ')}.".toString())
        if (step.kind == 'open' && step.page != null && (!(step.page instanceof String) || !(step.page ==~ /[A-Za-z_][A-Za-z0-9_.-]*/))) throw new IllegalArgumentException('A registered native page name is required')
        if (step.kind == 'open' && step.from != null && (step.page == null || !(step.from instanceof String) || !(step.from ==~ /[A-Za-z_][A-Za-z0-9_.-]*/))) throw new IllegalArgumentException('from names the parent page of the opened page and requires page')
        if (step.kind == 'submit' && (!(step.get('expectPage') instanceof String) || (step.get('fields') != null && !(step.get('fields') instanceof Map)))) throw new IllegalArgumentException('Submit requires expectPage and an optional fields object')
        if (step.activate != null && !(step.activate instanceof String)) throw new IllegalArgumentException('activate requires a returned controlId string')
        if (step.confirmation != null && !(step.confirmation instanceof String)) throw new IllegalArgumentException("confirmation takes the control's returned confirmation text")
        def removals = step.removeMissingDevices
        if (removals != null && (!(removals instanceof Map) || !removals || removals.any { k, ids -> !(ids instanceof List) || !ids || ids.any { _exactIntId(it) == null } })) throw new IllegalArgumentException("removeMissingDevices maps a field name to a list of device ids from that field's missingDevices")
        def marked = step.get('fields') instanceof Map ? step.get('fields').find { k, v -> _isRedactionMarker(v) } : null
        if (marked) throw new IllegalArgumentException("${marked.key} contains a redaction marker, not its real value; send the real value, or omit the field to keep the stored one")
    }
    requireDestructiveConfirm(args.confirm)
    Long id = _exactIntId(rawId) as Long
    _requireUnprotectedAppMutation(id, 'edit native form')
    def nativeApp = getAppByAppId(id)
    if (nativeApp?.id?.toString() != id.toString()) throw new IllegalArgumentException("${idKey} must identify an installed app".toString())
    if (nativeApp.disabled == true) throw new IllegalArgumentException('Enable the app before editing its form')
    String key = _nfCallerKey()
    try { _nfAcquire(id) }
    catch (IllegalStateException busy) { return [success: false, (idKey): id, error: busy.message, note: 'Wait for the running form operation to finish, then retry.'] }
    List completed = []
    List defaultsPosted = []
    List defaultsNotPosted = []
    boolean attempted = false
    // Set once this call has discarded the caller's kept page (an open) or found none usable for a submit (none,
    // expired, not kept, another app's), so an error before any step ran still says to open the page again.
    boolean reopen = false
    Long createdId = null
    Map labelOutcome = [:]
    // The label outcome of the submit in progress, filled before its Done, Next or link is sent, and its pageError.
    Map stepLabel = [:]
    String pageError = null
    Map context = _nfKept(NATIVE_FORM_CONTEXTS[key])
    Map backup = null
    Map pageLock = null
    Map pageSettings = null
    // The mask of the page last read, once it was needed.
    Map pageMask = null
    Map notRetained = null
    try {
        if (context && context.expires < now()) { NATIVE_FORM_CONTEXTS.remove(key); context = null }
        if (context && context.appId != id) context = null
        backup = args.steps[0].kind == 'open' ? null : context?.backup
        pageLock = args.steps[0].kind == 'open' ? null : context?.lock
        args.steps.eachWithIndex { step, index ->
            Map model
            if (step.kind == 'open') {
                // An explicit open starts this caller's next workflow, even if rendering fails.
                NATIVE_FORM_CONTEXTS.remove(key)
                NATIVE_FORM_OVERSIZED.remove(key)
                context = null
                reopen = true
                if (backup == null) backup = _nfBackup(id, nativeApp, step.page, 'pre-native-form')
                attempted = true
                model = _nfPage(id, step.page)
                // The hub answers a page the app does not have with a page that has no name.
                if (step.page && !model.location && model.configPage instanceof Map && !model.configPage.name) throw new IllegalArgumentException("App ${id} has no page named '${step.page}'")
            } else {
                if (!context) {
                    reopen = true
                    throw new IllegalArgumentException(_nfNoContextError(key, id))
                }
                if (step.get('expectPage') != context.page.name) throw new IllegalArgumentException('expectPage does not match the last returned native page')
                Map plan = _nfPrepare(id, context, step.get('fields') ?: [:], step.activate, toolName, step.confirmation, step.removeMissingDevices)
                pageLock = plan.lock
                if (backup == null) backup = _nfBackup(id, nativeApp, context.page.name ?: null, 'pre-native-form')
                attempted = true
                // A submit can change what any caller's page of this app shows; this caller's page is kept again below.
                _nfForgetApp(id, true)
                pageError = stepLabel.pageError ?: pageError
                stepLabel = [:]
                // After a loss, a label sent without a mode write is checked too, as it can settle it.
                if (labelOutcome.labelLost && plan.named?.supplied) plan.relabel = plan.named
                Map answer = _nfRun(id, plan + [locals: _rmIsEditableRuleType(nativeApp?.appType?.namespace, nativeApp?.appType?.name), labelSeen: stepLabel], defaultsPosted, defaultsNotPosted)
                model = answer.model
                createdId = answer.createdId ?: _nfNewChild(context, model) ?: createdId
                if (answer.createdMismatch) throw new IllegalStateException(answer.createdMismatch)
                labelOutcome = _nfLabelSettled(labelOutcome, stepLabel)
                if (step.removeMissingDevices) {
                    // A submit that closed the form returns no page, so the app is read again.
                    List left = _nfMissing(model.location ? _nfPage(id) : model).findAll { row -> row.deviceId.toString() in step.removeMissingDevices.get(row.inputName)*.toString() }
                    if (left) throw new IllegalStateException("The page was submitted, but the hub still lists these deleted devices as selected: ${left.collect { "${it.deviceId} in ${it.inputName}" }.join(', ')}")
                }
            }
            if (model.location) {
                NATIVE_FORM_CONTEXTS.remove(key); NATIVE_FORM_OVERSIZED.remove(key); context = null; notRetained = null
                completed << [kind: step.kind, navigationEnded: true]
                if (index + 1 < args.steps.size()) throw new IllegalStateException('Native navigation ended the form; remaining steps were not executed')
            } else {
                context = _nfContext(id, model, step.kind == 'open' ? step.from : null, pageLock)
                pageSettings = model.settings instanceof Map ? model.settings : [:]
                pageLock = context.lock
                context.backup = backup
                // Masked before the page is kept: the text shown is the text the step sends back.
                List asked = context.controls.values().findAll { it.confirmation }
                pageMask = asked ? _nfPageMask(id, nativeApp, pageLock, context, pageSettings) : null
                if (asked) {
                    Map shown = pageMask.mask
                    asked.each { it.confirmation = _redactsAccessTokens() ? _redactAccessTokens(_ruleSecretsMasked(it.confirmation, shown)) : _ruleSecretsMasked(it.confirmation, shown) }
                }
                notRetained = _nfCache(key, context)
                completed << [kind: step.kind, page: context.page.name] + (notRetained ? [retained: false] : [:])
            }
        }
        Map result = [success: true, (idKey): id, completed: completed, backup: backup] + _nfDefaultsReport(defaultsPosted, defaultsNotPosted) + (createdId == null ? [:] : [createdAppId: createdId]) + (context ? _nfOversizedReply(_nfMaskPage(_nfPublic(context, optionsFor), pageMask ?: _nfPageMask(id, nativeApp, pageLock, context, pageSettings)), notRetained, optionsFor) : [closed: true]) + _nfLabelReport(labelOutcome)
        pageError = stepLabel.pageError ?: pageError
        if (pageError) result.note = ([result.note, pageError] - null).join(' ')
        context ? _nfGroupButtons(notRetained && !notRetained.full ? _nfFitReply(result, idKey, controlsFor) : _nfFitRetained(result, idKey, optionsFor, controlsFor)) : _nfFitPageless(result, idKey)
    } catch (Exception failure) {
        // The page's own error text can quote a stored value (RM's "For input string" quotes the setting it failed on),
        // so it is masked as the page would be.
        // A lost response can follow a successful write; stale controls must never be replayed automatically.
        if (attempted) { NATIVE_FORM_CONTEXTS.remove(key); NATIVE_FORM_OVERSIZED.remove(key) }
        String error
        String unread = null
        Map mask = null
        try {
            pageMask = _nfPageMask(id, nativeApp, pageLock, context, pageSettings)
            mask = pageMask.mask
            // A failed page renders no inputs to say which settings are secret, and a context cached by an earlier call
            // keeps no values.
            if (failure.message?.contains('Native form reported an error')) {
                Map checked = _nfFailureMask(id, mask, pageSettings, pageMask.fetched)
                mask = checked.mask
                unread = checked.unread
            }
            error = failure.message == null ? null : _ruleSecretsMasked(failure.message.toString(), mask)
        }
        catch (Exception unmasked) {
            mask = null
            error = "The form failed, and its error text could not be masked (${unmasked.class.name}), so it is left out.".toString()
        }
        _nfLogFailure("${toolName} form failed for app ${id}: ${error}".toString(), failure, mask)
        // What this or an earlier step did to the label, kept beside the failure's own error and note.
        Map labelled = _nfLabelReport(_nfLabelSettled(labelOutcome, stepLabel))
        String note = ([unread ? _nfUncheckedNote(unread) : null, labelled.note, stepLabel.pageError ?: pageError] - null).join(' ')
        if (labelled.error) labelled.error = ([error, labelled.error] - null).join(' ')
        _nfFitPageless([success: false, (idKey): id, partial: attempted, completed: completed, error: error,
         reopenRequired: attempted || reopen, remainingSteps: args.steps.size() - completed.size()] + labelled + (note ? [note: note] : [:]) + _nfDefaultsReport(defaultsPosted, defaultsNotPosted) + (backup == null ? [:] : [backup: backup]) + (createdId == null ? [:] : [createdAppId: createdId]), idKey)
    } finally { _nfRelease(id) }
    }.call(null)
}

