package support

/**
 * Base class for server-tool specs. Extends HarnessSpec — the fixture maps
 * (settingsMap, childDevicesList, childAppsList) and all runtime shims
 * (state, atomicState, log, now) are already wired via HarnessSpec's
 * AppExecutor mock + userSettingValues. This class holds the helpers several
 * tool specs share: the hub's date parsing, the App Cloner, and the MRTR
 * records and workers.
 */
abstract class ToolSpecBase extends HarnessSpec {

    /** The hub's toDateTime: a full date and time with or without milliseconds, or a bare date read as midnight (seen live); it throws on anything else. */
    protected static Date hubToDateTime(String value) {
        if (value ==~ /\d{4}-\d{2}-\d{2}/) return Date.parse('yyyy-MM-dd', value)
        // Milliseconds are optional, and the offset is Z, +0000 or +00:00 (live).
        String text = value.replaceAll(/Z$/, '+0000').replaceAll(/([+-]\d{2}):(\d{2})$/, '$1$2')
        Date.parse(text.contains('.') ? "yyyy-MM-dd'T'HH:mm:ss.SSSZ" : "yyyy-MM-dd'T'HH:mm:ssZ", text)
    }

    /** Everything a form or page reply lists to press, buttons and controls alike, with the name, value and state its controlId holds. */
    protected static List<Map> allControls(Map reply) {
        List rows = (reply.buttons ?: [:]).collectMany { title, ids -> ids.collect { [controlId: it, title: title] } } + (reply.controls ?: [])
        rows.collect { Map row ->
            List parts = row.controlId.split(/\|/, -1).collect { URLDecoder.decode(it, 'UTF-8') }
            [name: parts[0], value: parts[1], stateAttribute: parts[2] ?: null, kind: 'button'] + row
        }
    }

    /** The hub's timeToday: today at the clock of an HH:mm or a full date and time; it throws on anything else. */
    protected static Date hubTimeToday(String value, TimeZone zone) {
        def clock = value =~ /^(?:\d{4}-(?:0\d|1[0-2])-\d{2}T)?((?:[01]?\d|2[0-3]):[0-5]\d)(?::\d{2}\.\d{3}[+-]\d{4})?$/
        if (!clock.matches()) throw new IllegalArgumentException("Unparseable time: ${value}")
        Date.parse('yyyy-MM-dd HH:mm', "${new Date().format('yyyy-MM-dd', zone)} ${clock.group(1)}", zone)
    }

    /**
     * The App Cloner opened for sourceId, answering as a hub does: a click on importNow stays in its App Status until
     * the next render of importRule, which imports and shows a failure once. Options, also settable on the result:
     *   created      what an import makes, new app id -> its parent id; empty makes nothing
     *   named        the importedAppId the cloner then shows; the parent when left out
     *   error        the paragraph a failed import shows
     *   dropped      how many clicks of each button the hub ignores
     *   href         the index of the page's importRule link; null for a page that never shows one
     *   offers       what the main page has: 'buttons', 'nothing' for a Button Rule, 'pickers' for a parent app
     *   unanswered   closure over a form refresh's fields, true when the hub does not answer it
     * posts and deleted record the form posts and the force-deletes.
     */
    protected Map stubCloner(int clonerId, int sourceId, Map options = [:]) {
        Map cloner = [created: [:], error: null, dropped: 0, href: 55, offers: 'buttons', linked: false,
                      posts: [], deleted: [], state: [id: sourceId.toString()]] + options
        def button = { String name -> [name: name, type: 'button', multiple: false, element: 'input'] }
        def paragraph = { String html -> [title: '', element: 'paragraph', type: 'paragraph', description: html] }
        def page = { String name, List inputs, List paragraphs, String title = '' ->
            groovy.json.JsonOutput.toJson([app: [id: clonerId], settings: [:], childApps: [], status: 'success',
                configPage: [name: name, error: null, sections: [[title: title, input: inputs, body: inputs + paragraphs]]]])
        }
        def mainPage = {
            if (cloner.linked && cloner.href != null) {
                return page('main', [button('cancelUpload')],
                    [paragraph("<button type='button' name='_action_href_name|importRule|${cloner.href}'>Clone ...</button>".toString())])
            }
            Map upload = [name: 'ruleUpload', type: 'file-text', multiple: false, element: 'input']
            def picker = { String name -> [name: name, type: 'enum', multiple: false, element: 'input'] }
            if (cloner.offers == 'nothing') return page('main', [upload], [paragraph('Use parent app to Export or Clone Button Rules')],
                "<h2>'Btn: button 1 pushed' cannot be Exported or Cloned</h2>")
            if (cloner.offers == 'pickers') return page('main', [picker('exportRule'), upload, picker('cloneRule')], [], '<h2>Export, Import or Clone Apps</h2>')
            page('main', [button('exportRuleButton'), upload, button('cloneRuleButton')], [], '<h2>Export, Import or Clone Apps</h2>')
        }
        def importPage = {
            List shown = [paragraph('<script>{changeSubmit(this)}</script>')]
            if (cloner.state.remove('importNow')) {
                if (cloner.error) shown << paragraph(cloner.error)
                else if (cloner.created) {
                    // The hub lists an existing parent too, and its importedAppId named that parent for a paused rule.
                    List ids = cloner.created.values().findAll { it != null && !cloner.created.containsKey(it) }.unique() + (cloner.created.keySet() as List)
                    cloner.state.putAll([imported: true, importedAppIds: ids, importedAppId: cloner.named ?: ids[0]])
                }
            }
            page('importRule', [button('importNow')], shown)
        }
        hubGet.register("/apps/api/${clonerId}/app/${sourceId}") { '<html>source context</html>' }
        hubGet.register("/installedapp/statusJson/${clonerId}") {
            groovy.json.JsonOutput.toJson([installedApp: [id: clonerId], appSettings: [],
                appState: cloner.state.collect { name, value -> [name: name, value: value] }])
        }
        hubGet.register("/installedapp/configure/json/${clonerId}/main") { mainPage() }
        hubGet.register("/installedapp/configure/json/${clonerId}/importRule") { importPage() }
        script.metaClass.getAppByAppId = { id -> [id: id, parentAppId: cloner.created[id as Integer], appType: [name: 'Rule-5.1', namespace: 'hubitat']] }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            if (path.startsWith('/installedapp/forcedelete/')) {
                cloner.deleted << path
                return [status: 302]
            }
            [status: 302, location: "/apps/api/${clonerId}/app/${sourceId}".toString(), data: '']
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            if (path == '/installedapp/update/json') throw new AssertionError('a cloner form refresh goes through hubInternalPostFormRaw: the Map encoder drops backslashes')
            cloner.posts << [path: path, body: new LinkedHashMap(body)]
            if (path == '/installedapp/btn' && cloner.posts.count { it.path == path && it.body.name == body.name } > cloner.dropped) {
                if (body.name == 'cloneRuleButton') cloner.linked = true
                if (body.name == 'importNow') cloner.state.importNow = true
            }
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, Integer timeout = 420 ->
            Map body = encoded.split('&').collectEntries { pair ->
                def (key, value) = (pair.split('=', 2) as List).collect { URLDecoder.decode(it, 'UTF-8') }
                [(key): value ?: '']
            }
            cloner.posts << [path: path, body: body]
            if (cloner.unanswered?.call(body)) throw new IOException('read timed out')
            if (body['settings[ruleUpload]']) cloner.linked = true
            boolean importing = body.currentPage == 'importRule' || body.keySet().any { it.startsWith('_action_href_name|importRule|') }
            [status: 200, location: null, data: importing ? importPage() : mainPage()]
        }
        return cloner
    }

    /** How many times the cloner's button was clicked. */
    protected static int clonerClicks(Map cloner, String button) {
        cloner.posts.count { it.path == '/installedapp/btn' && it.body.name == button } as int
    }

    /**
     * Every MRTR continuation record the server holds. They live in the app class's memory only,
     * never in atomicState.
     */
    protected Map mrtrRecords() {
        return script._writeStateMapLocked('mrtrRequests') as Map
    }

    /**
     * Run each background worker the moment it is scheduled, as a fast hub does, so a call finishes in
     * its first request. A feature that sets its own RUN_IN_MILLIS_OVERRIDE replaces this.
     */
    protected void runBackgroundWorkersAtOnce() {
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            if (call[1] in ['runMrtrSlice', 'runNativeLogFetch']) script."${call[1]}"(call[2].data as Map)
        })
    }

    /** Replace the records the server holds with copies of these, as if it had made them. */
    protected void seedMrtrRecords(Map records) {
        script._writeStateCacheInvalidate()
        script._writeStateMapLocked('mrtrRequests').putAll(script._mrtrCopyMap(records))
    }
}
