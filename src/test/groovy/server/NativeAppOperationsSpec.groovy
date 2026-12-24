package server

import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.TestLocation
import support.ToolSpecBase

/**
 * hub_set_native_app create and update run the native form engine the way the browser does
 * the parent's create_child control, the new app's first page and its Done; on an
 * existing app the page's Done, and on a sub-page the Done of the page it returns to. A refusal
 * fires before the page is posted; a create refused once its child exists removes the child and
 * returns success:false. An update input whose own save reveals a required one stops before the
 * Done and reports partial. The hub answers an accepted Done with a location; a Done it answers by
 * rendering a page again fails the call. One read-back after the Done reports what the hub stored.
 */
class NativeAppOperationsSpec extends ToolSpecBase {
    @Shared TestChildApp serverApp = new TestChildApp(id: 1L, label: 'MCP')
    @Shared TestLocation sharedLocation = new TestLocation()
    // The hub answers a Done it accepts with the page the browser goes to next.
    static final Map DONE = [status: 'success', location: '/installedapp/list']

    // Carries an HTTP status the way the hub's HttpResponseException does (duck-typed response.status).
    private static class FakeHttpException extends RuntimeException {
        final def response
        FakeHttpException(int status, String message) {
            super(message)
            this.response = [status: status]
        }
    }
    Map pages
    Map apps
    Map replies
    List gets
    List posts
    List raws
    List deleted
    List devices
    boolean deleteFails
    boolean deleteSilent
    Closure postFailure

    void setupSpec() {
        appExecutor.getApp() >> serverApp
        appExecutor.getLocation() >> sharedLocation
        appExecutor.toDateTime(_ as String) >> { String value -> hubToDateTime(value) }
        appExecutor.timeToday(_ as String, _ as TimeZone) >> { String value, TimeZone zone -> hubTimeToday(value, zone) }
    }

    void setup() {
        script.callerClient = null
        pages = [:]; apps = [:]; replies = [:]
        gets = []; posts = []; raws = []; deleted = []
        devices = [[id: 7, label: 'Lamp'], [id: 8, label: 'Fan']]
        deleteFails = false
        deleteSilent = false
        postFailure = null
        sharedLocation.timeZone = TimeZone.getTimeZone('UTC')
        settingsMap.enableMandatoryBPS = false
        settingsMap.backupBeforeRuleEdits = false
        stateMap.lastBackupTimestamp = 1234567890000L
        atomicStateMap.parentAppIds = [notifier: 40, rule_machine: 43, thermostat_scheduler: 45, basic_rule: 46, button_controller: 47, groups_scenes: 48]
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_BUSY', 'NATIVE_FORM_OVERSIZED'].each { name -> sharedMap(name).clear() }
        script.metaClass.getAppByAppId = { Long id -> apps[id] }
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            gets << path
            if (path == '/device/listJson') return JsonOutput.toJson(devices)
            def page = pages[path]
            if (page instanceof List) page = page.size() > 1 ? page.remove(0) : page[0]
            if (page instanceof Closure) page = page.call()
            if (page == null) throw new IllegalStateException("status code: 404, unexpected GET ${path}")
            JsonOutput.toJson(page)
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            raws << path
            def created = path =~ /^\/installedapp\/createchild\/hubitat\/.+\/parent\/\d+$/
            if (created.find()) return [status: 302, location: "/installedapp/configure/${replies.createdId}", data: '']
            def removal = path =~ /^\/installedapp\/forcedelete\/(\d+)\/quiet$/
            if (removal.find()) {
                if (deleteFails) return [status: 500, data: '']
                if (deleteSilent) return null
                deleted << (removal.group(1) as Integer)
                apps.remove(removal.group(1) as Long)
                return [status: 302, location: '/installedapp/list', data: '']
            }
            throw new IllegalStateException("unexpected raw GET ${path}")
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, int timeout = 420, boolean retry = false ->
            Map body = decodeForm(encoded)
            posts << [path: path, body: body]
            if (postFailure) postFailure.call(path, body)
            List queue = replies[path]
            def reply = queue ? (queue.size() > 1 ? queue.remove(0) : queue[0]) : (body._action_update == 'Done' ? DONE : [status: 'success'])
            [status: 200, data: JsonOutput.toJson(reply)]
        }
    }

    void cleanup() { script.callerClient = null }

    private Map sharedMap(String name) {
        def field = script.class.getDeclaredField(name)
        field.accessible = true
        field.get(null) as Map
    }

    private static Map decodeForm(String encoded) {
        encoded.split('&').collectEntries { part ->
            List pair = part.split('=', 2).toList()
            [(URLDecoder.decode(pair[0], 'UTF-8')): URLDecoder.decode(pair.size() > 1 ? pair[1] : '', 'UTF-8')]
        }
    }

    private static Map input(String name, String type, Map extra = [:]) { [element: 'input', name: name, type: type] + extra }

    private static Map page(Long id, List inputs, Map opts = [:]) {
        Map model = [app: [id: id, label: opts.label, installed: opts.containsKey('installed') ? opts.installed : false, version: 3],
                     configPage: [name: opts.page ?: 'mainPage', title: 'Page', install: opts.containsKey('install') ? opts.install : true, sections: [[input: inputs]]],
                     settings: opts.settings ?: [:]]
        if (opts.modeMap) model.modeMap = opts.modeMap
        if (opts.defaultFields) model.defaultFields = true
        model
    }

    private void parentAt(Long id, String control, String appName) {
        pages["/installedapp/configure/json/${id}".toString()] = page(id, [[element: 'app', namespace: 'hubitat', appName: appName, name: control, appId: id, title: "Create New ${appName}"]])
    }

    private void childAt(Long id, Long parentId, String typeName, List renders) {
        replies.createdId = id
        apps[id] = [id: id, parentAppId: parentId, appType: [namespace: 'hubitat', name: typeName], disabled: false]
        pages["/installedapp/configure/json/${id}".toString()] = renders
    }

    private List notifierInputs() {
        [input('origLabel', 'text', [required: true]), input('logging', 'bool'), input('devType', 'enum', [options: ['Email', 'Push']]),
         input('switches', 'capability.switch', [multiple: true]), input('go', 'button', [title: 'Go'])]
    }

    private Map create(Map args) { script.toolSetNativeApp([operation: 'create', args: args, confirm: true]) }

    private Map update(Long id, Map args) { script.toolSetNativeApp([operation: 'update', appId: id, args: args, confirm: true]) }

    private void existing(Long id, String typeName = 'Notifier') {
        apps[id] = [id: id, appType: [namespace: 'hubitat', name: typeName], disabled: false]
    }

    // ---------------------------------------------------------------- create

    def 'create uses the parent page create control, fills the first page and presses its Done in one post'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs()),
            page(90L, notifierInputs(), [label: 'Front door', installed: true, settings: [origLabel: 'Front door', logging: 'true']])])

        when:
        def result = create([appType: 'notifier', name: 'Front door', fields: [logging: true]])

        then:
        result.success
        result.appId == 90L
        result.appType == 'notifier'
        result.label == 'Front door'
        result.fieldsApplied == ['logging', 'origLabel']
        !result.containsKey('backup')
        !result.containsKey('installed')
        result.note.contains("hub_set_native_app(operation:'update', appId:90")
        raws == ['/installedapp/createchild/hubitat/Notifier/parent/40']
        posts.size() == 1
        posts[0].path == '/installedapp/update/json'
        posts[0].body['settings[origLabel]'] == 'Front door'
        posts[0].body['settings[logging]'] == 'true'
        posts[0].body._action_update == 'Done'
        gets.count { it == '/installedapp/configure/json/90' } == 2
        deleted.isEmpty()
    }

    def 'a Rule Machine rule is created through the Rule Machine page and pointed at hub_set_rule'() {
        given:
        parentAt(43L, 'childRules51', 'Rule-5.1')
        childAt(91L, 43L, 'Rule-5.1', [page(91L, [input('origLabel', 'text', [required: true])]),
            page(91L, [input('origLabel', 'text', [required: true])], [label: 'Hall', installed: true, settings: [origLabel: 'Hall']])])

        when:
        def result = create([appType: 'rule_machine', name: 'Hall'])

        then:
        result.success
        raws == ['/installedapp/createchild/hubitat/Rule-5.1/parent/43']
        posts*.body*._action_update == ['Done']
        result.note.contains("hub_set_rule(operation:'update', ruleId:91")
    }

    def 'a create that sent its create request drops every caller\'s cached form context of the parent; one that sent none drops only the caller\'s: #label'() {
        given:
        if (control) parentAt(40L, 'notifierChild', 'Notifier')
        else pages['/installedapp/configure/json/40'] = page(40L, [])
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs()),
            page(90L, notifierInputs(), [label: 'N', installed: true, settings: [origLabel: 'N']])])
        if (lost) {
            script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
                if (path.contains('/createchild/')) throw new IllegalStateException('Read timed out')
                raws << path
                null
            }
        }
        sharedMap('NATIVE_FORM_CONTEXTS')[script._nfCallerKey()] = [appId: 40L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 40L, page: [name: 'mainPage']]

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        result.success == (control && !lost)
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set

        where:
        label                                 | control | lost  | kept
        'a child was made'                    | true    | false | []
        'the create request had no reply'     | true    | true  | []
        'the parent offers no create control' | false   | false | ['other:caller']
    }

    def 'a parent page without a create control for the type refuses before anything is created'() {
        given:
        pages['/installedapp/configure/json/40'] = page(40L, [[element: 'app', namespace: 'hubitat', appName: 'Notifier Plus', name: 'other', appId: 40L]])

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.error.contains('offers no control that creates Notifier')
        result.error.contains('Notifier Plus')
        raws.isEmpty()
        posts.isEmpty()
    }

    @Unroll
    def 'a create its first page refuses removes the new app, posts nothing and returns success false: #label'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])

        when:
        def result = create(args)

        then:
        !result.success
        result.appType == 'notifier'
        !result.containsKey('appId')
        result.error.contains(message)
        result.error.contains('The new app was removed, so nothing was created.')
        result.note.contains("hub_get_tool_guide(section='set_native_app_reference')")
        deleted == [90]
        posts.isEmpty()

        where:
        label                     | args                                                                   | message
        'unknown field'           | [appType: 'notifier', name: 'N', fields: [nope: 1]]                   | 'Field is not present on the current native page: nope'
        'button in fields'        | [appType: 'notifier', name: 'N', fields: [go: 'x']]                   | 'go is a button on the current native page'
        'bad enum'                | [appType: 'notifier', name: 'N', fields: [devType: 'Fax']]            | 'Invalid native choice for devType'
        'unknown device id'       | [appType: 'notifier', name: 'N', fields: [switches: ['99']]]          | 'Invalid native choice for switches'
        'device cardinality'      | [appType: 'notifier', name: 'N', fields: [switches: '7']]             | 'Incorrect cardinality for switches'
        'required empty for Done' | [appType: 'notifier']                                                 | 'Complete required native fields before navigating: origLabel'
    }

    def 'a label passed as name and in fields is refused from the arguments alone, before any parent is found or rendered'() {
        when:
        create([appType: 'notifier', name: 'N', fields: [origLabel: 'M']])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'Pass the label once, as name or as fields.origLabel'
        deleted.isEmpty()
        posts.isEmpty()
        raws.isEmpty()
        gets.isEmpty()
    }

    @spock.lang.Unroll
    def 'a button_controller create without buttonDev (#label) is refused before the parent is found or installed'() {
        given:
        atomicStateMap.parentAppIds = [:]

        when:
        create(args)

        then:
        IllegalArgumentException e = thrown()
        e.message.contains('button_controller requires fields.buttonDev')
        e.message.contains('Nothing was created.')
        gets.isEmpty()
        raws.isEmpty()
        posts.isEmpty()
        deleted.isEmpty()

        where:
        label            | args
        'no fields'      | [appType: 'button_controller']
        'other fields'   | [appType: 'button_controller', fields: [origLabel: 'Kitchen']]
        'empty buttonDev'| [appType: 'button_controller', fields: [buttonDev: []]]
    }

    def 'name is refused, and the new app removed, when the first page renders no label input'() {
        given:
        parentAt(47L, 'childButtons', 'Button Controller-5.1')
        childAt(92L, 47L, 'Button Controller-5.1', [page(92L, [input('buttonDev', 'capability.pushableButton', [multiple: true, required: true])])])

        when:
        def result = create([appType: 'button_controller', name: 'Kitchen', fields: [buttonDev: ['7']]])

        then:
        !result.success
        result.error.contains("renders no label input (origLabel, name or the app's own label)")
        result.error.contains('The new app was removed, so nothing was created.')
        deleted == [92]
        posts.isEmpty()
    }

    def 'a refused create whose removal fails reports the app it left'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        deleteFails = true

        when:
        def result = create([appType: 'notifier', name: 'N', fields: [nope: 1]])

        then:
        !result.success
        result.appId == 90L
        result.error.contains('Removing the unfinished app then failed')
        result.note.contains('hub_delete_native_app')
        posts.isEmpty()
    }

    def 'a first page that cannot be read removes the new app'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [{ -> throw new IOException('read timed out') }])

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.appId == 90L
        result.orphanCleanup == 'removed'
        deleted == [90]
        posts.isEmpty()
    }

    def 'a lost response to the Done keeps the new app and says how to inspect it'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        postFailure = { String path, Map body -> throw new IOException('read timed out') }

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.partial
        result.appId == 90L
        result.note.contains('do not create it again')
        deleted.isEmpty()
    }

    def 'a read-back failure after the Done reports the written fields as unverified'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs()), { -> throw new IOException('read timed out') }])

        when:
        def result = create([appType: 'notifier', name: 'N', fields: [logging: true]])

        then:
        !result.success
        result.appId == 90L
        result.fieldsUnverified == ['logging', 'origLabel']
        result.error.contains('reading it back failed')
        deleted.isEmpty()
    }

    def 'a field the hub did not store as written fails the create and is named'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs()),
            page(90L, notifierInputs(), [label: 'N', installed: true, settings: [origLabel: 'N', logging: 'false']])])

        when:
        def result = create([appType: 'notifier', name: 'N', fields: [logging: true]])

        then:
        !result.success
        result.fieldsNotLanded == ['logging']
        result.fieldsApplied == ['origLabel']
        result.note.contains('did not store the value written for logging')
    }

    def 'a submitOnChange input posts first and the Done goes on the page that post renders, with its new defaults'() {
        given:
        parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
        List first = [input('therm', 'capability.switch', [multiple: true, required: true, submitOnChange: true])]
        List revealed = first + [input('setOnStart', 'bool', [defaultValue: true])]
        childAt(93L, 45L, 'Thermostat Scheduler 2.0', [page(93L, first),
            page(93L, revealed, [label: 'Sched', installed: true, settings: [therm: ['7': 'Lamp'], setOnStart: 'true']])])
        replies['/installedapp/update/json'] = [page(93L, revealed, [settings: [therm: ['7': 'Lamp']]]), DONE]

        when:
        def result = create([appType: 'thermostat_scheduler', fields: [therm: ['7']]])

        then:
        result.success
        posts.size() == 2
        !posts[0].body.containsKey('_action_update')
        posts[0].body['settings[therm]'] == '7'
        posts[1].body._action_update == 'Done'
        posts[1].body['settings[setOnStart]'] == 'true'
        !posts[1].body.containsKey('settings[therm]')
        result.defaultsPosted == ['setOnStart']
        result.fieldsApplied == ['therm']
    }

    def 'a create whose Done fails after the first post still reports the defaults that post sent'() {
        given:
        parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
        List first = [input('therm', 'capability.switch', [multiple: true, required: true, submitOnChange: true]), input('lux', 'number', [defaultValue: 10]),
                      input('pick', 'enum', [defaultValue: 'zzz', options: ['a']])]
        childAt(93L, 45L, 'Thermostat Scheduler 2.0', [page(93L, first)])
        replies['/installedapp/update/json'] = [page(93L, first, [settings: [therm: ['7': 'Lamp'], lux: 10]])]
        postFailure = { String path, Map body -> if (body._action_update == 'Done') throw new IllegalStateException('relay dropped') }

        when:
        def result = create([appType: 'thermostat_scheduler', fields: [therm: ['7']]])

        then:
        !result.success
        result.partial == true
        result.appId == 93L
        posts.size() == 2
        result.defaultsPosted == ['lux']
        result.defaultsNotPosted*.name == ['pick']
    }

    // Live: the hub saves the fields and the page then throws; an update's Done still runs, as in the browser.
    @Unroll
    def 'a submitOnChange post whose page fails is followed by the Done only on an update the hub saved: #label'() {
        given:
        List first = [input('note', 'text', [submitOnChange: true]), input('lux', 'number', [defaultValue: 10])]
        if (operation == 'create') {
            parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
            childAt(93L, 45L, 'Thermostat Scheduler 2.0', [page(93L, first)])
        } else {
            existing(93L)
            pages['/installedapp/configure/json/93'] = [page(93L, first), page(93L, first, [settings: [note: 'x']])]
        }
        replies['/installedapp/update/json'] = answers
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << message }

        when:
        def result = operation == 'create' ? create([appType: 'thermostat_scheduler', fields: [note: 'x']]) : update(93L, [fields: [note: 'x']])

        then:
        posts.findAll { it.path == '/installedapp/update/json' }*.body*._action_update == sent
        posts.drop(1).every { !it.body.containsKey('settings[note]') && !it.body.containsKey('settings[lux]') }
        result.success == succeeds
        !result.success || (result.fieldsApplied == ['note'] && !result.containsKey('committed') && result.defaultsPosted == ['lux'])
        (result.note + result.error).contains(told)
        records.any { it.contains(told) }
        !(JsonOutput.toJson(result) + records).contains('PW77')

        where:
        label                            | operation | sent           | succeeds | told | answers
        'an update'                      | 'update'  | [null, 'Done'] | true     | 'page boom at http://u:***redacted (password)***@h.example/' | [erroredPage(93L, 'page boom at http://u:PW77@h.example/'), DONE]
        'an update whose Done fails too' | 'update'  | [null, 'Done'] | false    | 'page boom at http://u:***redacted (password)***@h.example/' | [erroredPage(93L, 'page boom at http://u:PW77@h.example/'), erroredPage(93L, 'still broken')]
        'a create'                       | 'create'  | [null]         | false    | 'page boom at http://u:***redacted (password)***@h.example/' | [erroredPage(93L, 'page boom at http://u:PW77@h.example/')]
        'a post the hub rejects'         | 'update'  | [null]         | false    | 'Native form rejected the request' | [[status: 'error', message: 'page boom at http://u:PW77@h.example/']]
    }

    def 'the Done after a failed page is sent also when that save removed the device it names'() {
        given:
        List first = [input('therm', 'capability.switch', [multiple: true, submitOnChange: true]), input('lux', 'number', [defaultValue: 10])]
        existing(93L)
        pages['/installedapp/configure/json/93'] = [page(93L, first), page(93L, first, [settings: [therm: ['7': 'Lamp']]])]
        replies['/installedapp/update/json'] = [erroredPage(93L, 'page boom'), DONE]
        postFailure = { String path, Map body -> devices.clear() }

        when:
        def result = update(93L, [fields: [therm: ['7']]])

        then:
        posts.findAll { it.path == '/installedapp/update/json' }*.body*._action_update == [null, 'Done']
        result.success
        result.defaultsPosted == ['lux']
        result.note.contains('page boom')
    }

    def 'a create refused after the first post reports that post\'s defaults only when the new app could not be removed: #label'() {
        given:
        parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
        List first = [input('therm', 'capability.switch', [multiple: true, required: true, submitOnChange: true]), input('lux', 'number', [defaultValue: 10])]
        childAt(93L, 45L, 'Thermostat Scheduler 2.0', [page(93L, first)])
        replies['/installedapp/update/json'] = [page(93L, first + [input('need', 'text', [required: true])], [settings: [therm: ['7': 'Lamp'], lux: 10]])]
        deleteFails = removalFails

        when:
        def result = create([appType: 'thermostat_scheduler', fields: [therm: ['7']]])

        then:
        !result.success
        posts.size() == 1
        result.appId == (removalFails ? 93L : null)
        result.defaultsPosted == (removalFails ? ['lux'] : null)

        where:
        label                | removalFails
        'removed'            | false
        'left in place'      | true
    }

    def 'a first page with no Done is saved as the page posts it and reported uninstalled'() {
        given:
        parentAt(46L, 'childButtons', 'Basic Rule-1.0')
        List inputs = [input('comments', 'textarea')]
        childAt(94L, 46L, 'Basic Rule-1.0', [page(94L, inputs, [install: false]), page(94L, inputs, [install: false, settings: [comments: 'note']])])

        when:
        def result = create([appType: 'basic_rule', fields: [comments: 'note']])

        then:
        result.success
        result.installed == false
        posts.size() == 1
        !posts[0].body.containsKey('_action_update')
        result.note.contains('renders no Done yet')
    }

    def 'a create through the native gateway returns the new app id'() {
        given:
        settingsMap.useGateways = true
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs()), page(90L, notifierInputs(), [label: 'GW', installed: true, settings: [origLabel: 'GW']])])

        when:
        def result = script.handleGateway('hub_manage_native_rules_and_apps', 'hub_set_native_app',
            [operation: 'create', args: [appType: 'notifier', name: 'GW'], confirm: true])

        then:
        result.isError != true
        result.appId == 90L
        result.label == 'GW'
    }

    // ---------------------------------------------------------------- update

    def 'an update sets the fields and presses the page Done in one post, then reads the app back once'() {
        given:
        existing(70L)
        List inputs = [input('origLabel', 'text', [required: true]), input('logging', 'bool'), input('count', 'number', [defaultValue: 5])]
        pages['/installedapp/configure/json/70'] = [page(70L, inputs, [settings: [origLabel: 'N']]),
            page(70L, inputs, [settings: [origLabel: 'N', logging: 'true', count: 5]])]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        result.success
        result.appId == 70L
        result.fieldsApplied == ['logging']
        result.defaultsPosted == ['count']
        result.backup.skipped == true
        posts.size() == 1
        posts[0].body['settings[logging]'] == 'true'
        posts[0].body['settings[count]'] == '5'
        !posts[0].body.containsKey('settings[origLabel]')
        posts[0].body._action_update == 'Done'
        !posts.any { it.path == '/installedapp/btn' }
        gets.count { it == '/installedapp/configure/json/70' } == 2
    }

    def 'an update on a page that names both a next and a done page presses that Done, which the hub answers with the page'() {
        given:
        existing(73L, 'Community App')
        apps[73L].appType.namespace = 'someDeveloper'
        List inputs = [input('second', 'text')]
        Map two = page(73L, inputs, [page: 'pageTwo', install: false])
        two.configPage.nextPage = 'pageThree'
        two.configPage.donePage = 'pageDone'
        pages['/installedapp/configure/json/73'] = page(73L, [input('first', 'text')], [page: 'pageOne', install: false])
        pages['/installedapp/configure/json/73/pageTwo'] = [two, page(73L, inputs, [page: 'pageTwo', install: false, settings: [second: 'two']])]
        replies['/installedapp/update/json'] = [two]

        when:
        def result = update(73L, [fields: [second: 'two'], page: 'pageTwo'])

        then:
        result.success
        result.committed == false
        result.fieldsApplied == ['second']
        posts.size() == 1
        posts[0].body._action_done == 'Done'
        result.note.contains("names both a next and a done page, so the hub answers its Done by saving and rendering the page again")
    }

    def 'a sub-page update presses its Done back to the main page, whose Done then commits the app'() {
        given:
        existing(71L, 'Room Lights')
        List sub = [input('motions', 'capability.switch', [multiple: true, required: true])]
        List main = [input('origLabel', 'text')]
        pages['/installedapp/configure/json/71/onMeansPage'] = page(71L, sub, [page: 'onMeansPage', install: false, settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        pages['/installedapp/configure/json/71'] = page(71L, main, [settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        replies['/installedapp/update/json'] = [page(71L, main, [settings: [origLabel: 'Room']]), DONE]

        when:
        def result = update(71L, [fields: [motions: ['8']], page: 'onMeansPage'])

        then:
        result.success
        !result.containsKey('committed')
        result.page == 'onMeansPage'
        result.fieldsApplied == ['motions']
        gets.last() == '/installedapp/configure/json/71/onMeansPage'
        posts.size() == 2
        posts[0].body.currentPage == 'onMeansPage'
        posts[0].body.pageBreadcrumbs == '%5B%22mainPage%22%5D'
        posts[0].body['settings[motions]'] == '8'
        posts[0].body._action_previous == 'Done'
        posts[1].body.currentPage == 'mainPage'
        posts[1].body._action_update == 'Done'
    }

    def 'a sub-page update on an app whose root page is not named mainPage returns to that root'() {
        given:
        apps[73L] = [id: 73L, appType: [namespace: 'mcptest', name: 'BAT user app'], disabled: false]
        List sub = [input('subNote', 'text')]
        List main = [input('note', 'text')]
        pages['/installedapp/configure/json/73'] = page(73L, main, [page: 'pageMain', settings: [note: 'root', subNote: 'x']])
        pages['/installedapp/configure/json/73/pageSub'] = page(73L, sub, [page: 'pageSub', install: false, settings: [note: 'root', subNote: 'x']])
        replies['/installedapp/update/json'] = [page(73L, main, [page: 'pageMain', settings: [note: 'root']]), DONE]

        when:
        def result = update(73L, [fields: [subNote: 'x'], page: 'pageSub'])

        then:
        result.success
        result.fieldsApplied == ['subNote']
        posts.size() == 2
        posts[0].body.currentPage == 'pageSub'
        posts[0].body.pageBreadcrumbs == '%5B%22pageMain%22%5D'
        posts[0].body._action_previous == 'Done'
        posts[1].body.currentPage == 'pageMain'
        posts[1].body._action_update == 'Done'
    }

    def 'naming the root page itself is not a sub-page update, whatever the root is called'() {
        given:
        apps[73L] = [id: 73L, appType: [namespace: 'mcptest', name: 'BAT user app'], disabled: false]
        pages['/installedapp/configure/json/73'] = [page(73L, [input('note', 'text')], [page: 'pageMain']),
            page(73L, [input('note', 'text')], [page: 'pageMain', settings: [note: 'root']])]

        when:
        def result = update(73L, [fields: [note: 'root'], page: 'pageMain'])

        then:
        result.success
        posts.size() == 1
        posts[0].body.currentPage == 'pageMain'
        posts[0].body._action_update == 'Done'
        !gets.any { it.endsWith('/pageMain') }
    }

    @Unroll
    def 'an update the page refuses writes nothing: #label'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = page(70L, notifierInputs(), [settings: [origLabel: 'N']])

        when:
        update(70L, [fields: fields])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(message)
        posts.isEmpty()

        where:
        label               | fields                 | message
        'unknown field'     | [nope: 1]              | 'Field is not present on the current native page: nope'
        'button in fields'  | [go: 'x']              | 'go is a button on the current native page'
        'bad enum'          | [devType: 'Fax']       | 'Invalid native choice for devType'
        'unknown device id' | [switches: ['99']]     | 'Invalid native choice for switches'
        'required emptied'  | [origLabel: '']        | 'Required field: origLabel'
        'object value'      | [logging: [a: 1]]      | 'Scalar values are required for logging'
    }

    // A read masks a secret inside a value too (an HTTP URL's apikey=), so a value that merely contains a marker is one.
    @spock.lang.Unroll
    def 'a masked read passed back is refused before the backup and before any page render (#label)'() {
        given:
        settingsMap.backupBeforeRuleEdits = true
        script.metaClass._rmBackupBeforeEdit = { Integer id, String reason, String page = null -> gets << "backup:${id}".toString(); [backupKey: "k${id}".toString()] }
        existing(70L)
        pages['/installedapp/configure/json/70'] = page(70L, notifierInputs(), [settings: [origLabel: 'N']])

        when:
        update(70L, [fields: [origLabel: value]])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('origLabel contains a redaction marker')
        !gets.any { it.startsWith('backup:') || it.startsWith('/installedapp/configure/json/70') }
        posts.isEmpty()

        where:
        label                  | value
        'the whole marker'     | '***redacted (password)***'
        'a URL with one'       | 'http://x/api?apikey=***redacted (password)***&mode=on'
        'an access token one'  | 'http://x/cb?access_token=***redacted (access token)***'
    }

    def 'a device input takes the {id: label} map a configuration read returns, posted as its ids'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', switches: ['7': 'Lamp', '8': 'Fan']]])]

        when:
        def result = update(70L, [fields: [switches: ['7': 'a', '8': 'b']]])

        then:
        result.success
        result.fieldsApplied == ['switches']
        posts[0].body['settings[switches]'] == '7,8'
        posts[0].body['switches.multiple'] == 'true'
    }

    def 'a page the hub renders under another name is refused before any write'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = page(70L, notifierInputs())
        pages['/installedapp/configure/json/70/noSuchPage'] = page(70L, notifierInputs(), [page: ''])

        when:
        update(70L, [fields: [logging: true], page: 'noSuchPage'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("renders no page 'noSuchPage'")
        posts.isEmpty()
    }

    def 'a disabled app is refused before any read'() {
        given:
        apps[70L] = [id: 70L, appType: [namespace: 'hubitat', name: 'Notifier'], disabled: true]

        when:
        update(70L, [fields: [logging: true]])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('Enable the app')
        gets.isEmpty()
    }

    def 'an app another form operation holds is refused before any read'() {
        given:
        existing(70L)
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(70L)] = true

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        !result.success
        result.error.contains('active form operation')
        result.note.contains('retry')
        gets.isEmpty()
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(70L)]
    }

    def 'a lost response to the Done is a partial failure with its backup and recovery'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = page(70L, notifierInputs(), [settings: [origLabel: 'N']])
        postFailure = { String path, Map body -> throw new IOException('read timed out') }

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        !result.success
        result.partial
        result.backup.skipped == true
        result.note.contains('Some fields may already be saved')
        result.note.contains("operation:'form'")
    }

    def 'a read-back failure after a fully posted update reports the fields unverified, not partial'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]), { -> throw new IOException('read timed out') }]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        !result.success
        !result.containsKey('partial')
        result.fieldsUnverified == ['logging']
        result.error == 'App 70 was updated, but reading it back failed: read timed out'
        result.note.contains('hub_get_app_config(appId=70, includeSettings=true)')
        result.backup.skipped == true
        posts.size() == 1
    }

    def 'a field the hub did not store as written fails the update and is named'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', devType: 'Email']])]

        when:
        def result = update(70L, [fields: [devType: 'Push', logging: true]])

        then:
        !result.success
        result.fieldsNotLanded == ['devType', 'logging']
        result.fieldsApplied == []
    }

    // Thermostat Scheduler's mode table: posting perX adds the row and the page stops rendering perX.
    def 'a submitOnChange field the read-back page no longer renders and the app did not store is consumed, not lost'() {
        given:
        existing(76L, 'Thermostat Scheduler 2.0')
        List picker = [input('origLabel', 'text'), input('perX', 'enum', [multiple: true, submitOnChange: true, options: ['1', '2']])]
        List row = [input('origLabel', 'text'), input('tsFM1', 'decimal')]
        pages['/installedapp/configure/json/76'] = [page(76L, picker), page(76L, row, [settings: [tsFM1: 68]])]
        replies['/installedapp/update/json'] = [page(76L, row), DONE]

        when:
        def result = update(76L, [fields: [perX: ['1']]])

        then:
        result.success
        result.fieldsConsumed == ['perX']
        result.fieldsApplied == []
        !result.containsKey('fieldsNotLanded')
        result.note.contains('handled the value written for perX in its own code')
        posts.size() == 2
        posts[0].body['settings[perX]'] == '["1"]'
        posts[1].body._action_update == 'Done'
    }

    def 'a submitOnChange field the read-back page still renders with another value is not landed'() {
        given:
        existing(76L, 'Thermostat Scheduler 2.0')
        List picker = [input('origLabel', 'text'), input('perX', 'enum', [multiple: true, submitOnChange: true, options: ['1', '2']])]
        pages['/installedapp/configure/json/76'] = [page(76L, picker), page(76L, picker, [settings: [perX: ['2']]])]
        replies['/installedapp/update/json'] = [page(76L, picker, [settings: [perX: ['2']]]), DONE]

        when:
        def result = update(76L, [fields: [perX: ['1']]])

        then:
        !result.success
        result.fieldsNotLanded == ['perX']
        result.fieldsApplied == []
        !result.containsKey('fieldsConsumed')
    }

    def 'an update whose #label after the first post still reports the defaults that post sent'() {
        given:
        existing(76L, 'Thermostat Scheduler 2.0')
        List picker = [input('origLabel', 'text'), input('perX', 'enum', [multiple: true, submitOnChange: true, options: ['1', '2']]),
                       input('count', 'number', [defaultValue: 5]), input('pick', 'enum', [defaultValue: 'zzz', options: ['a']])]
        List after = picker + [input('need', 'text', [required: true])]
        pages['/installedapp/configure/json/76'] = [page(76L, picker)]
        replies['/installedapp/update/json'] = [page(76L, refuses ? after : picker, [settings: [perX: ['1'], count: 5]])]
        if (!refuses) postFailure = { String path, Map body -> if (body._action_update == 'Done') throw new IllegalStateException('relay dropped') }

        when:
        def result = update(76L, [fields: [perX: ['1']]])

        then:
        !result.success
        result.partial == true
        result.defaultsPosted == ['count']
        result.defaultsNotPosted*.name == ['pick']
        posts.size() == (refuses ? 1 : 2)

        where:
        label                               | refuses
        'Done fails'                        | false
        'Done is refused by the next page'  | true
    }

    def 'a password the hub did not keep is reported not landed, and its value never returned'() {
        given:
        existing(72L, 'Community App')
        apps[72L].appType.namespace = 'someDeveloper'
        List inputs = [input('p', 'password')]
        pages['/installedapp/configure/json/72'] = [page(72L, inputs), page(72L, inputs, [settings: [p: 'old-secret']])]

        when:
        def result = update(72L, [fields: [p: 'BAT-secret']])

        then:
        !result.success
        result.fieldsNotLanded == ['p']
        !JsonOutput.toJson(result).contains('BAT-secret')
        !JsonOutput.toJson(result).contains('old-secret')
    }

    def 'a password is written and read back by value in process, and never returned'() {
        given:
        existing(72L, 'Community App')
        apps[72L].appType.namespace = 'someDeveloper'
        List inputs = [input('p', 'password'), input('note', 'text')]
        pages['/installedapp/configure/json/72'] = [page(72L, inputs), page(72L, inputs, [settings: [p: 'BAT-secret', note: 'n']])]

        when:
        def result = update(72L, [fields: [p: 'BAT-secret', note: 'n']])

        then:
        result.success
        result.fieldsApplied == ['p', 'note']
        posts[0].body['settings[p]'] == 'BAT-secret'
        !JsonOutput.toJson(result).contains('BAT-secret')
    }

    def 'an input whose save reveals a required one stops before the Done and says what was saved'() {
        given:
        existing(71L, 'Room Lights')
        List sub = [input('onMeans', 'enum', [multiple: true, submitOnChange: true, options: ['motion becomes active']])]
        pages['/installedapp/configure/json/71'] = page(71L, [input('origLabel', 'text')])
        pages['/installedapp/configure/json/71/onMeansPage'] = page(71L, sub, [page: 'onMeansPage', install: false])
        replies['/installedapp/update/json'] = [page(71L, sub + [input('motions', 'capability.switch', [multiple: true, required: true])],
            [page: 'onMeansPage', install: false, settings: [onMeans: ['motion becomes active']]])]

        when:
        def result = update(71L, [fields: [onMeans: ['motion becomes active']], page: 'onMeansPage'])

        then:
        !result.success
        result.partial
        result.error.contains('onMeans saved, but the page that save rendered refused its Done')
        result.error.contains('motions')
        posts.size() == 1
        !posts[0].body.containsKey('_action_previous')
    }

    def 'a page with no Done is saved as it posts and the note says the update did not run'() {
        given:
        existing(73L, 'Basic Rule-1.0')
        List inputs = [input('comments', 'textarea')]
        pages['/installedapp/configure/json/73'] = [page(73L, inputs, [install: false]), page(73L, inputs, [install: false, settings: [comments: 'x']])]

        when:
        def result = update(73L, [fields: [comments: 'x']])

        then:
        result.success
        result.committed == false
        posts.size() == 1
        !posts[0].body.containsKey('_action_update')
        result.note.contains("Page 'mainPage' renders no Done, so the fields were saved as the page posts them and the app's update did not run.")
    }

    // ---------------------------------------------------------------- button_rule

    private Map controllerPage(List inputs) { page(60L, inputs) }

    private static Map addButton(boolean disabled = false) { input('true', 'button', [title: 'Add Button', state: 'addBut', submitOnChange: true] + (disabled ? [disabled: true] : [:])) }

    private static Map setButton(String name, boolean disabled = false) { input(name, 'button', [title: "Create Button Rule for ${name}".toString(), state: 'setBut', submitOnChange: true] + (disabled ? [disabled: true] : [:])) }

    private void controller(String typeName = 'Button Controller-5.1') {
        apps[60L] = [id: 60L, appType: [namespace: 'hubitat', name: typeName], disabled: false]
    }

    private Map openedRule(Long id) {
        [app: [id: 60L], configPage: [name: 'mainPage', sections: [[body: [[element: 'paragraph',
            description: "<script>{window.open('/installedapp/configure/${id}/selectActions?resetScroll=true', '_self');}</script>".toString()]]]]]]
    }

    def 'a button rule runs the controller page: Add Button, the number, the reload, then that event create control'() {
        given:
        controller()
        apps[95L] = [id: 95L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], label: 'Btn: button 1 pushed', disabled: false]
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton()]), controllerPage([setButton('1 pushed'), setButton('1 held'), addButton()])]
        replies['/installedapp/update/json'] = [
            controllerPage([input('newBut', 'enum', [multiple: true, submitOnChange: true, options: ['1', '2']]), input('cancelBtn', 'button', [title: 'Cancel'])]),
            controllerPage([]),
            openedRule(95L)]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        result.success
        result.appId == 95L
        result.label == 'Btn: button 1 pushed'
        result.controllerId == 60L
        result.backup.skipped == true
        posts*.path == ['/installedapp/btn', '/installedapp/update/json', '/installedapp/update/json', '/installedapp/btn', '/installedapp/update/json']
        posts[0].body.stateAttribute == 'addBut'
        posts[2].body['settings[newBut]'] == '["1"]'
        posts[3].body.name == '1 pushed'
        posts[3].body.stateAttribute == 'setBut'
        gets.count { it == '/installedapp/configure/json/60' } == 2
    }

    def 'a button rule create that fails at its last step still reports the defaults its controller page posts sent'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton(), input('dfl', 'number', [defaultValue: 3])]), controllerPage([setButton('1 pushed'), addButton()])]
        replies['/installedapp/update/json'] = [
            controllerPage([input('newBut', 'enum', [multiple: true, submitOnChange: true, options: ['1', '2']]), input('cancelBtn', 'button', [title: 'Cancel'])]),
            controllerPage([])]
        postFailure = { String path, Map body -> if (path == '/installedapp/btn' && body.name == '1 pushed') throw new IllegalStateException('relay dropped') }

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial == true
        posts[1].body['settings[dfl]'] == '3'
        result.defaultsPosted == ['dfl']
    }

    def 'a button the controller already defines goes straight to its create control'() {
        given:
        controller()
        apps[95L] = [id: 95L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], label: 'B', disabled: false]
        pages['/installedapp/configure/json/60'] = controllerPage([setButton('1 held'), addButton()])
        replies['/installedapp/update/json'] = [openedRule(95L)]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'held'])

        then:
        result.success
        result.appId == 95L
        posts*.body*.stateAttribute == ['setBut', null]
    }

    def 'a button rule create that writes to the controller drops every caller form context and too-large record of it, and only it'() {
        given:
        controller()
        apps[95L] = [id: 95L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], label: 'B', disabled: false]
        pages['/installedapp/configure/json/60'] = controllerPage([setButton('1 held'), addButton()])
        replies['/installedapp/update/json'] = [openedRule(95L)]
        sharedMap('NATIVE_FORM_CONTEXTS')[script._nfCallerKey()] = [appId: 60L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 60L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['third:caller'] = [appId: 61L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_OVERSIZED')['fourth:caller'] = [appId: 60L, page: 'mainPage', expires: Long.MAX_VALUE]
        sharedMap('NATIVE_FORM_OVERSIZED')['fifth:caller'] = [appId: 61L, page: 'mainPage', expires: Long.MAX_VALUE]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'held'])

        then:
        result.success
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['third:caller'] as Set
        sharedMap('NATIVE_FORM_OVERSIZED').keySet() == ['fifth:caller'] as Set
    }

    def 'a button rule create refused before it writes drops only the calling caller form context and too-large record of the controller'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = controllerPage([setButton('1 held'), addButton()])
        sharedMap('NATIVE_FORM_CONTEXTS')[script._nfCallerKey()] = [appId: 60L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 60L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_OVERSIZED')[script._nfCallerKey()] = [appId: 60L, page: 'mainPage', expires: Long.MAX_VALUE]
        sharedMap('NATIVE_FORM_OVERSIZED')['fourth:caller'] = [appId: 60L, page: 'mainPage', expires: Long.MAX_VALUE]

        when:
        create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        thrown(IllegalArgumentException)
        posts.isEmpty()
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['other:caller'] as Set
        sharedMap('NATIVE_FORM_OVERSIZED').keySet() == ['fourth:caller'] as Set
    }

    def 'a button number the Add Button picker does not offer is refused after the page Cancel'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = controllerPage([addButton()])
        pages['/installedapp/configure/json/60/mainPage'] = controllerPage([addButton()])
        replies['/installedapp/update/json'] = [controllerPage([input('newBut', 'enum', [multiple: true, submitOnChange: true, options: ['2', '3']]), input('cancelBtn', 'button', [title: 'Cancel'])])]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        !result.partial
        result.error.contains('offers buttons [2, 3], not 1')
        result.error.contains('The controller was left unchanged.')
        result.note.contains('Cancel was pressed; the controller renders as before.')
        result.backup.skipped == true
        posts.findAll { it.path == '/installedapp/btn' }*.body*.name == ['true', 'cancelBtn']
        !posts.any { it.body.stateAttribute == 'setBut' }
        gets.count { it == '/installedapp/configure/json/60' } == 2
    }

    @Unroll
    def 'a button rule the controller page cannot make is refused before any write: #label'() {
        given:
        controller(typeName)
        pages['/installedapp/configure/json/60'] = controllerPage(inputs)

        sharedMap('NATIVE_FORM_CONTEXTS').anotherCaller = [appId: 60L, page: [name: 'mainPage']]

        when:
        create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(message)
        posts.isEmpty()
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['anotherCaller'] as Set

        where:
        label                     | typeName                | inputs                              | message
        'event already has one'   | 'Button Controller-5.1' | [setButton('1 held'), addButton()]   | 'offers no rule to create for pushed'
        'no button device yet'    | 'Button Controller-5.1' | []                                  | 'renders no Add Button control'
        'Add Button disabled'     | 'Button Controller-5.1' | [addButton(true)]                   | 'The native control is disabled'
        'create button disabled'  | 'Button Controller-5.1' | [setButton('1 pushed', true), addButton()] | 'The native control is disabled'
        'not a Button Controller' | 'Rule-5.1'              | [addButton()]                       | 'is not an installed Button Controller'
    }

    // ---------------------------------------------------------------- create and button_rule edge cases

    @Unroll
    def 'a create whose first page names both a next and a done page reports committed false, as update does'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        Map first = page(91L, notifierInputs(), [install: false])
        first.configPage.nextPage = 'pageTwo'
        first.configPage.donePage = 'pageDone'
        childAt(91L, 40L, 'Notifier', [first, page(91L, notifierInputs(), [label: 'Front door', settings: [origLabel: 'Front door']])])
        replies['/installedapp/update/json'] = [first]

        when:
        def result = create([appType: 'notifier', name: 'Front door'])

        then:
        result.success
        result.committed == false
        result.installed == false
        posts[0].body._action_done == 'Done'
        result.note.contains('names both a next and a done page, so the hub answered its Done by saving and rendering the page again')
        !result.note.contains('reports the app not installed')
        deleted.isEmpty()
    }

    def 'a done-page create whose read-back fails still reports committed false'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        Map first = page(92L, notifierInputs(), [install: false])
        first.configPage.nextPage = 'pageTwo'
        first.configPage.donePage = 'pageDone'
        childAt(92L, 40L, 'Notifier', [first, { -> throw new IOException('read timed out') }])
        replies['/installedapp/update/json'] = [first]

        when:
        def result = create([appType: 'notifier', name: 'Front door'])

        then:
        !result.success
        result.committed == false
        result.error.contains('reading it back failed')
    }

    def 'a done-page create the hub reports installed does not say the app did not install'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        Map first = page(93L, notifierInputs(), [install: false])
        first.configPage.nextPage = 'pageTwo'
        first.configPage.donePage = 'pageDone'
        childAt(93L, 40L, 'Notifier', [first, page(93L, notifierInputs(), [label: 'Front door', settings: [origLabel: 'Front door'], installed: true])])
        replies['/installedapp/update/json'] = [first]

        when:
        def result = create([appType: 'notifier', name: 'Front door'])

        then:
        result.committed == false
        !result.containsKey('installed')
        result.note.contains('names both a next and a done page')
        !result.note.contains('did not install')
    }

    def 'a created child that is not the requested type under the parent is left in place and its id named: #label'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        replies.createdId = 90L
        if (record != null) apps[90L] = record

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.appId == 90L
        result.error.contains('Created app 90 did not match the native parent and child type')
        result.error.contains('left in place')
        result.note.contains('hub_get_app_config(appId=90)')
        deleted.isEmpty()
        posts.isEmpty()
        !gets.contains('/installedapp/configure/json/90')

        where:
        label           | record
        'wrong parent'  | [id: 90L, parentAppId: 41L, appType: [namespace: 'hubitat', name: 'Notifier'], disabled: false]
        'no app record' | null
    }

    def 'a create whose first post reveals a required input removes the app and does not ask for another call'() {
        given:
        parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
        List first = [input('therm', 'capability.switch', [multiple: true, required: true, submitOnChange: true])]
        childAt(93L, 45L, 'Thermostat Scheduler 2.0', [page(93L, first)])
        replies['/installedapp/update/json'] = [page(93L, first + [input('heatSet', 'number', [required: true])], [settings: [therm: ['7': 'Lamp']]])]

        when:
        def result = create([appType: 'thermostat_scheduler', fields: [therm: ['7']]])

        then:
        !result.success
        !result.containsKey('appId')
        result.error == 'The first page accepted therm, but the page that save rendered needs more before its Done (Complete required native fields before navigating: heatSet). ' +
            'The new app was removed, so nothing was created; create without therm and finish it with update or form.'
        !result.error.contains('another call')
        !result.error.contains('saved')
        deleted == [93]
        posts.size() == 1
        !posts[0].body.containsKey('_action_update')
    }

    def 'a force delete that answers without a status while the app still exists is reported as a failed removal'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        deleteSilent = true

        when:
        def result = create([appType: 'notifier', name: 'N', fields: [nope: 1]])

        then:
        !result.success
        result.appId == 90L
        result.error.contains('Removing the unfinished app then failed: the app still exists after its force delete')
        !result.error.contains('was removed')
        result.note.contains('Delete app 90 with hub_delete_native_app')
        posts.isEmpty()
    }

    def 'a create whose first page renders only name writes the label there'() {
        given:
        parentAt(48L, 'childGroups', 'Group-2.1')
        List inputs = [input('name', 'text', [required: true])]
        childAt(96L, 48L, 'Group-2.1', [page(96L, inputs), page(96L, inputs, [label: 'Hall group', installed: true, settings: [name: 'Hall group']])])

        when:
        def result = create([appType: 'groups_scenes', name: 'Hall group'])

        then:
        result.success
        result.appId == 96L
        result.fieldsApplied == ['name']
        raws == ['/installedapp/createchild/hubitat/Group-2.1/parent/48']
        posts.size() == 1
        posts[0].body['settings[name]'] == 'Hall group'
        !posts[0].body.containsKey('settings[origLabel]')
    }

    def 'a create whose first page renders only the hub default fields writes name to their label, not to a setting'() {
        given:
        parentAt(48L, 'childGroups', 'Group-2.1')
        List inputs = [input('members', 'capability.switch', [multiple: true])]
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night']]
        childAt(97L, 48L, 'Group-2.1', [page(97L, inputs, opts), page(97L, inputs, opts + [label: 'Porch group', installed: true])])

        when:
        def result = create([appType: 'groups_scenes', name: 'Porch group'])

        then:
        result.success
        result.appId == 97L
        result.label == 'Porch group'
        result.fieldsApplied == ['label']
        posts.size() == 1
        posts[0].body.label == 'Porch group'
        posts[0].body._action_update == 'Done'
        !posts[0].body.keySet().any { it.startsWith('settings[') }
        !posts[0].body.containsKey('mode[mode]')
    }

    def 'a create whose Done the hub answers by rendering the page again fails, removes the app and names what the page asks for'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        replies['/installedapp/update/json'] = [page(90L, notifierInputs() + [input('extra', 'text', [required: true])], [settings: [origLabel: 'N']])]

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        !result.containsKey('appId')
        result.error == 'The hub rendered the first page again instead of accepting its Done, so the app was not installed; the page asks for extra. ' +
            'The new app was removed, so nothing was created.'
        result.note.contains("hub_set_native_app(operation:'form', appId:40")
        posts*.body*._action_update == ['Done']
        deleted == [90]
    }

    def 'a cached parent that no longer exists is dropped and the refusal names its type'() {
        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.error.contains('The Notifications app recorded for this type no longer exists')
        result.note.contains('Retry')
        !atomicStateMap.parentAppIds.containsKey('notifier')
        atomicStateMap.parentAppIds.rule_machine == 43
        raws.isEmpty()
        posts.isEmpty()
    }

    def 'a create while another form operation holds the parent is refused before anything is created'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(40L)] = true

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        result.error.contains('active form operation')
        raws.isEmpty()
        gets.isEmpty()
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(40L)]
    }

    def 'without a recent backup a create makes no child and an update posts nothing'() {
        given:
        stateMap.lastBackupTimestamp = 0
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        existing(70L)
        pages['/installedapp/configure/json/70'] = page(70L, notifierInputs(), [settings: [origLabel: 'N']])

        when:
        create([appType: 'notifier', name: 'N'])

        then:
        def refusedCreate = thrown(IllegalArgumentException)
        refusedCreate.message.contains('BACKUP REQUIRED')
        raws.isEmpty()

        when:
        update(70L, [fields: [logging: true]])

        then:
        def refusedUpdate = thrown(IllegalArgumentException)
        refusedUpdate.message.contains('BACKUP REQUIRED')
        posts.isEmpty()
        !gets.any { it.startsWith('/installedapp/configure/json/') }
    }

    def 'an update drops every caller cached form context and too-large record of the app it changed, and only that app'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', logging: 'true']])]
        sharedMap('NATIVE_FORM_CONTEXTS')[script._nfCallerKey()] = [appId: 70L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 70L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['third:caller'] = [appId: 71L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_OVERSIZED')['fourth:caller'] = [appId: 70L, page: 'onDevicesPage', expires: Long.MAX_VALUE]
        sharedMap('NATIVE_FORM_OVERSIZED')['fifth:caller'] = [appId: 71L, page: 'onDevicesPage', expires: Long.MAX_VALUE]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        result.success
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['third:caller'] as Set
        sharedMap('NATIVE_FORM_OVERSIZED').keySet() == ['fifth:caller'] as Set

        when: 'the form the update closed is submitted'
        int sent = posts.size()
        def submitted = script.toolSetNativeApp([operation: 'form', appId: 70L, confirm: true,
            args: [steps: [[kind: 'submit', expectPage: 'mainPage', fields: [logging: false]]]]])

        then: 'it is refused before anything is sent, and asks for a reopen'
        submitted.success == false
        submitted.error.contains('Open the native form first')
        submitted.reopenRequired == true && submitted.partial == false
        posts.size() == sent
    }

    def 'an update refused before it writes drops only the calling caller cached form context'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']])]
        sharedMap('NATIVE_FORM_CONTEXTS')[script._nfCallerKey()] = [appId: 70L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 70L, page: [name: 'mainPage']]

        when:
        update(70L, [fields: [notAnInput: true]])

        then:
        thrown(IllegalArgumentException)
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['other:caller'] as Set
    }

    def 'an app whose default page does not render is refused before any write'() {
        given:
        existing(70L)

        when:
        update(70L, [fields: [logging: true]])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("App 70 renders no page 'its default page'")
        e.message.contains('Nothing was written.')
        posts.isEmpty()
    }

    def 'a sub-page update whose returned main page renders no Done reports the app uncommitted'() {
        given:
        existing(71L, 'Room Lights')
        List sub = [input('motions', 'capability.switch', [multiple: true, required: true])]
        List main = [input('origLabel', 'text')]
        pages['/installedapp/configure/json/71/onMeansPage'] = page(71L, sub, [page: 'onMeansPage', install: false, settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        pages['/installedapp/configure/json/71'] = page(71L, main, [settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        replies['/installedapp/update/json'] = [page(71L, main, [install: false, settings: [origLabel: 'Room']])]

        when:
        def result = update(71L, [fields: [motions: ['8']], page: 'onMeansPage'])

        then:
        result.success
        result.committed == false
        result.fieldsApplied == ['motions']
        result.note.contains("Page 'mainPage', which the sub-page returned to, renders no Done, so the app's update did not run.")
        posts.size() == 1
        posts[0].body._action_previous == 'Done'
    }

    def 'a Done the hub answers without a location fails the update, uncommitted, and still lists what landed'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', logging: 'true']])]
        replies['/installedapp/update/json'] = [[status: 'success']]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        !result.success
        result.committed == false
        result.fieldsApplied == ['logging']
        result.error.startsWith("The hub rendered page 'mainPage' again instead of accepting its Done, so the app's update did not run")
        result.note.contains('fieldsApplied lists the fields the hub stored')
        !result.containsKey('partial')
        posts*.body*._action_update == ['Done']
    }

    def 'a sub-page update whose root Done the hub answers without a location fails, uncommitted'() {
        given:
        existing(71L, 'Room Lights')
        List sub = [input('motions', 'capability.switch', [multiple: true, required: true])]
        List main = [input('origLabel', 'text')]
        pages['/installedapp/configure/json/71/onMeansPage'] = page(71L, sub, [page: 'onMeansPage', install: false, settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        pages['/installedapp/configure/json/71'] = page(71L, main, [settings: [origLabel: 'Room', motions: ['8': 'Fan']]])
        replies['/installedapp/update/json'] = [page(71L, main, [settings: [origLabel: 'Room']]), [status: 'success']]

        when:
        def result = update(71L, [fields: [motions: ['8']], page: 'onMeansPage'])

        then:
        !result.success
        result.committed == false
        result.fieldsApplied == ['motions']
        result.error.startsWith("The hub rendered page 'mainPage' again instead of accepting its Done, so the app's update did not run")
        posts.size() == 2
        posts[0].body._action_previous == 'Done'
        posts[1].body._action_update == 'Done'
    }

    @Unroll
    def 'a parent render that fails drops the cached parent id only when the hub reports the page not found: #label'() {
        given:
        pages['/installedapp/configure/json/40'] = { -> throw failure }

        when:
        def result = create([appType: 'notifier', name: 'N'])

        then:
        !result.success
        atomicStateMap.parentAppIds.containsKey('notifier') == kept
        result.error.contains(message)
        raws.isEmpty()
        posts.isEmpty()

        where:
        label                                | failure                                           | kept  | message
        'a 404 status'                       | new FakeHttpException(404, 'Not Found')           | false | 'The Notifications app recorded for this type no longer exists'
        'a timeout'                          | new IOException('read timed out')                 | true  | 'read timed out'
        'a 500 status whose text names 404'  | new FakeHttpException(500, 'upstream /404 page')  | true  | 'upstream /404 page'
    }

    @Unroll
    def 'an update whose page does not render names that page: #label'() {
        given:
        existing(71L, 'Room Lights')
        if (rootRenders) pages['/installedapp/configure/json/71'] = page(71L, [input('origLabel', 'text')])

        when:
        update(71L, [fields: [motions: ['8']], page: 'onMeansPage'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith("App 71 renders no page '${named}';".toString())
        e.message.contains('Nothing was written.')
        posts.isEmpty()

        where:
        label           | rootRenders | named
        'the root page' | false       | 'its default page'
        'the sub-page'  | true        | 'onMeansPage'
    }

    // A page whose error quotes a stored value: its model, and App Status typing that value as a password.
    private Map erroredPage(Long id, String error) {
        Map model = page(id, [input('note', 'text')], [page: 'pageBoom'])
        model.configPage.error = error
        model
    }

    // Live: an update of a page that throws on a stored password (parseInt of it) returned and logged the password.
    def 'an update whose page error quotes a stored password is masked in the result and the log'() {
        given:
        existing(72L)
        pages['/installedapp/configure/json/72'] = page(72L, [input('note', 'text')])
        pages['/installedapp/configure/json/72/pageBoom'] = erroredPage(72L, 'For input string: "R18SECRETPW"')
        pages['/installedapp/statusJson/72'] = [appSettings: [[name: 'brokerPw', type: 'password', value: 'R18SECRETPW']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def result = update(72L, [page: 'pageBoom', fields: [note: 'x']])

        then:
        !result.success
        result.error == 'Native form reported an error: For input string: "***redacted (password)***"; inspect the native editor and logs'
        !JsonOutput.toJson(result).contains('R18SECRETPW')
        !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.message.contains('***redacted (password)***') }
        posts.isEmpty()
    }

    @Unroll
    def 'a read-back page error quoting a stored password is masked in the #operation result and the log'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        Map broken = erroredPage(93L, 'For input string: "R18SECRETPW" at http://u:PW77@h.example/')
        if (operation == 'create') childAt(93L, 40L, 'Notifier', [page(93L, notifierInputs(), [install: false]), broken])
        else {
            existing(93L)
            pages['/installedapp/configure/json/93'] = [page(93L, notifierInputs(), [settings: [origLabel: 'N']]), broken]
        }
        if (readable) pages['/installedapp/statusJson/93'] = [installedApp: [installed: true], appSettings: [[name: 'brokerPw', type: 'password', value: 'R18SECRETPW']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def result = operation == 'create' ? create([appType: 'notifier', name: 'Front door']) : update(93L, [fields: [logging: true]])

        then:
        !result.success
        result.error.contains('reading it back failed')
        result.error.contains('http://u:***redacted (password)***@h.example/')
        !(JsonOutput.toJson(result) + records).contains('PW77')
        !readable || !(JsonOutput.toJson(result) + records).contains('R18SECRETPW')
        result.note.contains('Stored secrets could not be checked against this error text') == !readable
        records.any { it.level == 'error' && it.message.contains('reading back') && it.extra?.stackTrace }

        where:
        operation | readable
        'create'  | true
        'update'  | true
        'update'  | false
    }

    @Unroll
    def 'a button rule whose page error quotes a stored password is masked, #when the first write'() {
        given:
        controller()
        Map broken = erroredPage(60L, 'For input string: "R18SECRETPW"')
        pages['/installedapp/configure/json/60'] = posted ? controllerPage([setButton('1 pushed'), addButton()]) : broken
        replies['/installedapp/update/json'] = [broken]
        pages['/installedapp/statusJson/60'] = [appSettings: [[name: 'brokerPw', type: 'password', value: 'R18SECRETPW']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        (result.partial == true) == posted
        result.error.contains('***redacted (password)***')
        !(JsonOutput.toJson(result) + records).contains('R18SECRETPW')
        records.any { it.level == 'error' && it.extra?.stackTrace }

        where:
        when     | posted
        'before' | false
        'after'  | true
    }

    def 'an update page error is masked as far as it can be when App Status cannot be read, and the note says so'() {
        given:
        existing(73L)
        pages['/installedapp/configure/json/73'] = erroredPage(73L, 'bad http://u:PW77@h.example/')

        when:
        def result = update(73L, [fields: [note: 'x']])

        then:
        result.error.contains('http://u:***redacted (password)***@h.example/')
        result.note.contains('Stored secrets could not be checked against this error text (App Status unreadable:')
    }

    def 'a create whose new page errors on a stored password is masked; one whose parent page errors masks URL secrets with no App Status read'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(91L, 40L, 'Notifier', [erroredPage(91L, 'For input string: "R18SECRETPW"')])
        pages['/installedapp/statusJson/91'] = [appSettings: [[name: 'brokerPw', type: 'password', value: 'R18SECRETPW']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def child = create([appType: 'notifier', name: 'N'])

        then: 'the log entry, its stackTrace included, carries no raw value'
        !child.success
        child.error.contains('"***redacted (password)***"') && !child.error.contains('R18SECRETPW')
        !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.extra?.stackTrace }

        when: 'the parent page itself errors, before any child exists'
        gets.clear()
        pages['/installedapp/configure/json/40'] = erroredPage(40L, 'bad http://u:PW77@h.example/')
        def parent = create([appType: 'notifier', name: 'N'])

        then:
        parent.error.contains('http://u:***redacted (password)***@h.example/')
        !gets.any { it.startsWith('/installedapp/statusJson/') }
    }

    def 'an update takes its backup before the first render, and a refused update still took it'() {
        given:
        settingsMap.backupBeforeRuleEdits = true
        script.metaClass._rmBackupBeforeEdit = { Integer id, String reason, String page = null -> gets << "backup:${id}".toString(); [backupKey: "k${id}".toString(), reason: reason] }
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', logging: 'true']])]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        result.success
        result.backup.backupKey == 'k70'
        result.backup.reason == 'pre-native-update'
        gets.take(2) == ['backup:70', '/installedapp/configure/json/70']

        when: 'a field the page does not render is refused after the backup, before any post'
        gets.clear()
        posts.clear()
        update(70L, [fields: [nope: 1]])

        then:
        thrown(IllegalArgumentException)
        gets == ['backup:70', '/installedapp/configure/json/70']
        posts.isEmpty()
    }

    def 'a button rule takes its backup before the first controller render'() {
        given:
        controller()
        settingsMap.backupBeforeRuleEdits = true
        script.metaClass._rmBackupBeforeEdit = { Integer id, String reason, String page = null -> gets << "backup:${id}".toString(); [backupKey: "k${id}".toString(), reason: reason] }
        apps[95L] = [id: 95L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], label: 'B', disabled: false]
        pages['/installedapp/configure/json/60'] = controllerPage([setButton('1 held'), addButton()])
        replies['/installedapp/update/json'] = [openedRule(95L)]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'held'])

        then:
        result.success
        result.backup.backupKey == 'k60'
        result.backup.reason == 'pre-native-create'
        gets.take(2) == ['backup:60', '/installedapp/configure/json/60']
    }

    @Unroll
    def 'a mode restriction posted as mode[mode] reads back from the app restricted modes: #label'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night'], label: 'G']
        Map back = page(75L, [], opts)
        back.app.restrictedModes = stored
        pages['/installedapp/configure/json/75'] = [page(75L, [], opts), back]
        pages['/installedapp/statusJson/75'] = [installedApp: back.app]

        when:
        def result = update(75L, [fields: ['mode[mode]': ['1']]])

        then:
        result.success == landed
        posts.size() == 2
        posts[0].body['mode[mode]'] == '["1"]'
        posts[0].body.label == 'G' && !posts[0].body.containsKey('_action_update')
        posts[1].body._action_update == 'Done' && !posts[1].body.containsKey('mode[mode]')
        result.fieldsApplied == (landed ? ['mode[mode]'] : [])
        result.fieldsNotLanded == (landed ? null : ['mode[mode]'])

        where:
        label       | stored | landed
        'landing'   | [1]    | true
        'differing' | [2]    | false
    }

    @Unroll
    def 'an update whose mode write puts back an older label posts the label again on its own: #label'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night']]
        Map stale = page(75L, [], opts + [label: 'Old G'])
        Map kept = page(75L, [], opts + [label: 'G'])
        [stale, kept].each { it.app.restrictedModes = [1] }
        pages['/installedapp/configure/json/75'] = [page(75L, [], opts + [label: 'G']), restored ? kept : stale]
        pages['/installedapp/statusJson/75'] = [[installedApp: stale.app], [installedApp: (restored ? kept : stale).app]]

        when:
        def result = update(75L, [fields: ['mode[mode]': ['1']]])

        then:
        result.success == restored
        posts.size() == (restored ? 3 : 4)
        posts[0].body['mode[mode]'] == '["1"]'
        posts.drop(1).dropRight(1).every { it.body.label == 'G' && !it.body.containsKey('mode[mode]') }
        posts*.body*.containsKey('_action_update') == [false] * (posts.size() - 1) + [true]
        result.fieldsApplied == ['mode[mode]']
        result.labelRestored == (restored ? true : null)
        result.fieldsNotLanded == (restored ? null : ['label'])
        restored ? result.note.contains("put back an older label, so the label was posted again on its own") :
            result.error == "The hub's mode write put back an older label, and posting 'G' again on its own did not change it."

        where:
        label         | restored
        'restored'    | true
        'not landing' | false
    }

    @Unroll
    def 'an update whose Done fails after its mode write still reports the label check: #label'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night']]
        Map stale = page(75L, [], opts + [label: 'Old G'])
        Map kept = page(75L, [], opts + [label: 'G'])
        pages['/installedapp/configure/json/75'] = [page(75L, [], opts + [label: 'G'])]
        pages['/installedapp/statusJson/75'] = [[installedApp: stale.app], [installedApp: (restored ? kept : stale).app]]
        postFailure = { String path, Map body -> if (body._action_update == 'Done') throw new IllegalStateException('relay dropped') }

        when:
        def result = update(75L, [fields: ['mode[mode]': ['1']]])

        then:
        !result.success && result.partial == true
        result.error.contains('relay dropped')
        result.error.count('put back an older label') == (restored ? 0 : 1)
        result.labelRestored == (restored ? true : null)
        result.fieldsNotLanded == (restored ? null : ['label'])
        result.note.contains('the label was posted again on its own') == restored
        result.note.contains('Some fields may already be saved')

        where:
        label         | restored
        'restored'    | true
        'not landing' | false
    }

    def 'a label the mode write lost is masked in the repair log and the error when it holds a URL password'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night']]
        Map stale = page(75L, [], opts + [label: 'http://u:OLD77@h.example/'])
        pages['/installedapp/configure/json/75'] = [page(75L, [], opts)]
        pages['/installedapp/statusJson/75'] = [installedApp: stale.app]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message] }

        when:
        def result = update(75L, [fields: [label: 'http://u:PW77@h.example/', 'mode[mode]': ['1']]])

        then:
        !result.success
        'label' in result.fieldsNotLanded
        result.error.contains("put back an older label")
        !JsonOutput.toJson(result).contains('PW77') && !JsonOutput.toJson(result).contains('OLD77')
        records.any { it.message.contains("the hub's mode write left an older label") }
        !records.toString().contains('PW77') && !records.toString().contains('OLD77')
        posts.find { it.body.label }?.body?.label == 'http://u:PW77@h.example/'
    }

    @Unroll
    def 'a lock code an update replaces stays masked when the mode write puts it back as the name: #label'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night'], label: '735102']
        Map before = page(75L, [input('note', 'text', [submitOnChange: revealing])], opts)
        Map after = page(75L, [input('note', 'text', [submitOnChange: revealing])], opts)
        before.settings = (before.settings ?: [:]) + ['cCmd.1': 'setCode', 'cpVal1.1': '735102']
        after.settings = (after.settings ?: [:]) + ['cCmd.1': 'setCode', 'cpVal1.1': '482913']
        pages['/installedapp/configure/json/75'] = [before, after]
        pages['/installedapp/statusJson/75'] = [installedApp: after.app]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << message }

        when:
        def result = update(75L, [fields: [note: 'x', label: 'Porch', 'mode[mode]': ['1']]])

        then:
        'label' in result.fieldsNotLanded
        result.error.contains("put back an older label")
        !JsonOutput.toJson(result).contains('735102') && !records.toString().contains('735102')

        where:
        label                        | revealing
        'one post'                   | false
        'a post, then the Done page' | true
    }

    @Unroll
    def 'a page error after an update replaced a lock code masks the old and the new code (#failing)'() {
        given:
        existing(76L)
        Map before = page(76L, [input('note', 'text', [submitOnChange: true])])
        before.settings = (before.settings ?: [:]) + ['cCmd.1': 'setCode', 'cpVal1.1': '735102']
        Map after = page(76L, [input('note', 'text', [submitOnChange: true])])
        after.settings = (after.settings ?: [:]) + ['cCmd.1': 'setCode', 'cpVal1.1': '482913']
        Map broken = erroredPage(76L, 'code 735102 was replaced by 482913')
        pages['/installedapp/configure/json/76'] = [before, broken]
        replies['/installedapp/update/json'] = failing == 'read-back' ? [after, DONE] : [broken]
        pages['/installedapp/statusJson/76'] = [appSettings: [[name: 'cCmd.1', type: 'enum', value: 'setCode'], [name: 'cpVal1.1', type: 'string', value: '482913']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def result = update(76L, [fields: [note: 'x']])

        then:
        !result.success
        result.error.contains('code ***redacted (password)*** was replaced by ***redacted (password)***')
        result.error.contains('reading it back failed') == (failing == 'read-back')
        !(JsonOutput.toJson(result) + records).contains('735102')
        !(JsonOutput.toJson(result) + records).contains('482913')

        where:
        failing << ['read-back', 'page the save renders']
    }

    def 'a read-back error after an update replaced a password masks the old and the new one'() {
        given:
        existing(77L)
        Map before = page(77L, [input('brokerPw', 'password')], [settings: [brokerPw: 'R18OLDPW']])
        pages['/installedapp/configure/json/77'] = [before, erroredPage(77L, 'login R18OLDPW was replaced by R18NEWPW')]
        pages['/installedapp/statusJson/77'] = [appSettings: [[name: 'brokerPw', type: 'password', value: 'R18NEWPW']], appState: []]
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def result = update(77L, [fields: [brokerPw: 'R18NEWPW']])

        then:
        !result.success
        result.error.contains('login ***redacted (password)*** was replaced by ***redacted (password)***')
        !(JsonOutput.toJson(result) + records).contains('R18OLDPW')
        !(JsonOutput.toJson(result) + records).contains('R18NEWPW')
    }

    def 'a create whose read-back fails after its mode write still reports the label check'() {
        given:
        parentAt(48L, 'childGroups', 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night']]
        Map stale = page(97L, [], opts + [label: 'Old porch'])
        Map kept = page(97L, [], opts + [label: 'Porch group'])
        childAt(97L, 48L, 'Group-2.1', [page(97L, [], opts), { throw new IllegalStateException('relay 504') }])
        pages['/installedapp/statusJson/97'] = [[installedApp: stale.app], [installedApp: kept.app]]

        when:
        def result = create([appType: 'groups_scenes', name: 'Porch group', fields: ['mode[mode]': ['1']]])

        then:
        !result.success
        result.appId == 97L
        result.error.contains('reading it back failed')
        result.labelRestored == true
        result.note.contains('the label was posted again on its own')
    }

    def 'an update whose label check fails after the post still reports the defaults that post sent'() {
        given:
        existing(75L, 'Group-2.1')
        Map opts = [defaultFields: true, modeMap: ['1': 'Day', '2': 'Night'], label: 'G']
        pages['/installedapp/configure/json/75'] = [page(75L, [input('count', 'number', [defaultValue: 5])], opts)]
        pages['/installedapp/statusJson/75'] = { throw new IllegalStateException('relay 504') }

        when:
        def result = update(75L, [fields: ['mode[mode]': ['1']]])

        then: 'the update still finishes, and its error says the name could not be checked'
        !result.success
        'label' in result.fieldsNotLanded
        result.error.contains("The app's name could not be checked after its mode write (relay 504)")
        posts.size() == 2
        posts[1].body._action_update == 'Done'
        posts[0].body['settings[count]'] == '5'
        result.defaultsPosted == ['count']
    }

    def 'a #operation reply too long for the response limit gives the defaults reports as counts and keeps its outcome'() {
        given:
        List inputs = (0..<40).collect { input("d${it}_" + ('n' * 200), 'number', [defaultValue: 5]) }
        Map stored = [settings: inputs.collectEntries { [(it.name): 5] }, installed: true, label: 'T']
        if (operation == 'update') {
            existing(70L)
            pages['/installedapp/configure/json/70'] = [page(70L, inputs), page(70L, inputs, stored)]
        } else {
            parentAt(45L, 'Thermostat Scheduler 2.0', 'Thermostat Scheduler 2.0')
            childAt(70L, 45L, 'Thermostat Scheduler 2.0', [page(70L, inputs), page(70L, inputs, stored)])
        }
        script.metaClass._responseSizeLimitBytes = { -> 6000 }

        when:
        def result = operation == 'update' ? update(70L, [fields: [(inputs[0].name): 5]]) : create([appType: 'thermostat_scheduler', fields: [(inputs[0].name): 5]])

        then:
        result.success
        result.appId == 70L
        result.defaultsPostedCount == 39
        !result.containsKey('defaultsPosted')

        where:
        operation << ['update', 'create']
    }

    def 'a button rule while another form operation holds the controller is refused before any read'() {
        given:
        controller()
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(60L)] = true

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.controllerId == 60L
        result.error.contains('active form operation')
        gets.isEmpty()
        posts.isEmpty()
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(60L)]
    }

    def 'an accepted Done reports no committed flag'() {
        given:
        existing(70L)
        pages['/installedapp/configure/json/70'] = [page(70L, notifierInputs(), [settings: [origLabel: 'N']]),
            page(70L, notifierInputs(), [settings: [origLabel: 'N', logging: 'true']])]

        when:
        def result = update(70L, [fields: [logging: true]])

        then:
        result.success
        !result.containsKey('committed')
        !result.containsKey('note')
    }

    def 'a time, a mode list and a multi-select enum read back as the hub stores them'() {
        given:
        existing(74L, 'Community App')
        List inputs = [input('at', 'time'), input('modes', 'mode', [multiple: true]), input('pick', 'enum', [multiple: true, options: ['a', 'b', 'c']])]
        Map modeMap = ['1': 'Day', '2': 'Night', '3': 'Away']
        pages['/installedapp/configure/json/74'] = [page(74L, inputs, [modeMap: modeMap]),
            page(74L, inputs, [modeMap: modeMap, settings: [at: '2026-10-26T07:30:00.000+0000', modes: [2, 1], pick: ['a', 'b']]])]

        when:
        def result = update(74L, [fields: [at: '07:30', modes: ['1', '2'], pick: ['b', 'a']]])

        then:
        result.success
        result.fieldsApplied == ['at', 'modes', 'pick']
        !result.containsKey('fieldsNotLanded')
        posts[0].body['settings[at]'] == '07:30'
        posts[0].body['settings[modes]'] == '["1","2"]'
        posts[0].body['settings[pick]'] == '["b","a"]'
    }

    def 'a time stored at another clock is named as not landed'() {
        given:
        existing(74L, 'Community App')
        List inputs = [input('at', 'time')]
        pages['/installedapp/configure/json/74'] = [page(74L, inputs), page(74L, inputs, [settings: [at: '2026-10-25T08:30:00.000+0000']])]

        when:
        def result = update(74L, [fields: [at: '2026-10-25T07:30:00.000+0000']])

        then:
        !result.success
        result.fieldsNotLanded == ['at']
        posts[0].body['settings[at]'] == '07:30'  // the page shows any other form as an empty input
    }

    private Map pickerPage(List options) {
        controllerPage([input('newBut', 'enum', [multiple: true, submitOnChange: true, options: options]), input('cancelBtn', 'button', [title: 'Cancel'])])
    }

    def 'a picker Cancel after which the controller still renders the picker is a partial failure'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton()]), pickerPage(['2', '3'])]
        pages['/installedapp/configure/json/60/mainPage'] = pickerPage(['2', '3'])
        replies['/installedapp/update/json'] = [pickerPage(['2', '3'])]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial
        result.error.contains('Its Cancel was pressed, but the controller still renders the Add Button picker')
        !result.note.contains('renders as before')
        !result.note.contains('Nothing was changed')
        result.note.contains("hub_set_native_app(operation:'form', appId:60")
    }

    def 'a picker Cancel after which the controller renders no Add Button is a partial failure'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton()]), controllerPage([])]
        pages['/installedapp/configure/json/60/mainPage'] = controllerPage([])
        replies['/installedapp/update/json'] = [pickerPage(['2', '3'])]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial
        result.error.contains('Its Cancel was pressed, but the controller no longer renders its Add Button')
        !result.note.contains('renders as before')
    }

    def 'a Cancel post that fails during the picker refusal is a partial failure'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = controllerPage([addButton()])
        replies['/installedapp/update/json'] = [pickerPage(['2', '3'])]
        postFailure = { String path, Map body -> if (path == '/installedapp/btn' && body.name == 'cancelBtn') throw new IOException('read timed out') }

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial
        result.error.contains('read timed out')
        !result.note.contains('Nothing was changed')
    }

    def 'a button added without a rule control for the event is a partial failure'() {
        given:
        controller()
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton()]), controllerPage([addButton()])]
        replies['/installedapp/update/json'] = [pickerPage(['1', '2']), controllerPage([])]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial
        result.error.contains('Button 1 was added, but the controller offers no rule to create for pushed')
        !result.note.contains('Nothing was changed')
        posts.find { it.body.containsKey('settings[newBut]') }.body['settings[newBut]'] == '["1"]'
    }

    @Unroll
    def 'a rule control that opens no new Button Rule is a partial failure with its recovery backup: #label'() {
        given:
        controller()
        settingsMap.backupBeforeRuleEdits = true
        script.metaClass._rmBackupBeforeEdit = { Integer id, String reason, String page = null -> [backupKey: 'k1'] }
        if (other != null) apps[other.id] = other
        pages['/installedapp/configure/json/60'] = controllerPage([setButton('1 pushed'), addButton()])
        replies['/installedapp/update/json'] = [other == null ? controllerPage([]) : openedRule(other.id)]

        when:
        def result = create([appType: 'button_rule', controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        !result.success
        result.partial
        result.error.contains('The controller did not open a new Button Rule')
        result.backup.backupKey == 'k1'
        result.note.contains("hub_restore_backup(backupKey:'k1')")
        !result.note.contains('Nothing was changed')
        result.openedAppId == (other == null ? null : other.id)
        result.containsKey('openedAppId') == (other != null)

        where:
        label                   | other
        'no app opened'         | null
        'another app type'      | [id: 96L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Notifier'], label: 'N', disabled: false]
    }
}
