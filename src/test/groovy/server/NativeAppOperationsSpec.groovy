package server

import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Unroll
import support.HubHttpException
import support.TestChildApp
import support.TestLocation
import support.ToolSpecBase

/**
 * hub_set_native_app create and update run the native form engine the way the browser does:
 * the parent's create_child control, the new app's first page and its Done; on an
 * existing app the page's Done, and on a sub-page the Done of the page it returns to. A refusal
 * fires before the page is posted; a create refused once its child exists removes the child and
 * returns success:false. An update input whose own save reveals a required one stops before the
 * Done and reports partial. The hub answers an accepted Done with a location; a Done it answers by
 * rendering a page again fails the call. One read-back after the Done reports what the hub stored.
 * group, set_type and config use the hub's own endpoints instead of a page; their stubs return the
 * answers a hub gave.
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
        pages['/hub2/appsList'] = [apps: [40: 'Notifications', 43: 'Rule Machine', 45: 'Thermostat Schedulers', 46: 'Basic Rules', 47: 'Button Controllers', 48: 'Groups and Scenes'].collect { id, type ->
            [data: [id: id, name: type, type: type, user: false, hidden: false], children: []] }, systemAppTypes: []]
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_BUSY', 'NATIVE_FORM_OVERSIZED'].each { name -> sharedMap(name).clear() }
        script.metaClass.getAppByAppId = { Long id -> apps[id] }
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            gets << path
            if (path == '/device/listJson') return JsonOutput.toJson(devices)
            def page = pages[path]
            if (page instanceof List) page = page.size() > 1 ? page.remove(0) : page[0]
            if (page instanceof Closure) page = page.call()
            if (page == null) throw new IllegalStateException("status code: 404, unexpected GET ${path}")
            page instanceof CharSequence ? page.toString() : JsonOutput.toJson(page)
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
        def result = create([appType: 'Notifications', name: 'Front door', fields: [logging: true]])

        then:
        result.success
        result.appId == 90L
        result.appType == 'Notifier'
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
        def result = create([appType: 'Rule Machine', name: 'Hall'])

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
        def result = create([appType: 'Notifications', name: 'N'])

        then:
        result.success == (control && !lost)
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == kept as Set

        where:
        label                                 | control | lost  | kept
        'a child was made'                    | true    | false | []
        'the create request had no reply'     | true    | true  | []
        'the parent offers no create control' | false   | false | ['other:caller']
    }

    @Unroll
    def 'a parent page that does not settle which child to create refuses before anything is created: #offers for #childType'() {
        given:
        pages['/installedapp/configure/json/40'] = page(40L, offers.collect { [element: 'app', namespace: 'hubitat', appName: it, name: it, appId: 40L] })

        when:
        def result = create([appType: 'Notifications', name: 'N'] + (childType ? [childType: childType] : [:]))

        then:
        !result.success
        result.error == "${made}. Nothing was created.".toString()
        result.childTypes == types
        raws.isEmpty()
        posts.isEmpty()

        where:
        offers                     | childType  || made                                                 | types
        ['Notifier Plus']          | 'Notifier' || 'The Notifications page creates Notifier Plus; pass one as childType'        | ['Notifier Plus']
        ['Group-2.1', 'Scene-1.2'] | null       || 'The Notifications page creates Group-2.1, Scene-1.2; pass one as childType' | ['Group-2.1', 'Scene-1.2']
        []                         | null       || 'Notifications is installed already, as app 40, and creates no child apps'  | null
        []                         | 'Notifier' || 'The Notifications page creates no child apps'                               | null
    }

    def 'childType picks among the apps a parent page creates'() {
        given:
        pages['/installedapp/configure/json/48'] = page(48L, ['Group-2.1', 'Scene-1.2'].collect { [element: 'app', namespace: 'hubitat', appName: it, name: it, appId: 48L] })
        childAt(90L, 48L, 'Scene-1.2', [page(90L, notifierInputs()), page(90L, notifierInputs(), [label: 'S', installed: true, settings: [origLabel: 'S']])])

        when:
        def result = create([appType: 'Groups and Scenes', childType: 'Scene-1.2', name: 'S'])

        then:
        result.success
        result.appType == 'Scene-1.2'
        raws == ['/installedapp/createchild/hubitat/Scene-1.2/parent/48']
    }

    @Unroll
    def 'a parent installed for a create it cannot do is reported: page offers #offers, delete fails #fails'() {
        given:
        pages['/hub2/appsList'] = [apps: [], systemAppTypes: [[id: 7, name: 'Notifications', allowNewInstances: true]]]
        pages['/installedapp/sysAppByIdJson/7'] = [success: true, appId: 40]
        script.metaClass._commitUserAppInstall = { Integer id, String label -> [success: true] }
        script.metaClass.getChildAppsByParentId = { Object id -> [] }
        existing(40L, 'Notifications')
        pages['/installedapp/configure/json/40'] = page(40L, offers.collect { [element: 'app', namespace: 'hubitat', appName: it, name: it, appId: 40L] })
        deleteFails = fails

        when:
        def result = create([appType: 'Notifications', name: 'N'] + (offers ? [:] : [childType: 'Notifier']))

        then:
        !result.success
        result.error.contains('Nothing was created.')
        result.error.contains(message)
        deleted == removed

        where:
        offers     | fails || removed | message
        []         | false || [40]    | 'Notifications was added to the hub for this, and removed again.'
        []         | true  || []      | 'Notifications was added to the hub for this as app 40 and could not be removed: '
        ['A', 'B'] | false || [40]    | 'Notifications was added to the hub for this, and removed again.'
    }

    // The hub adds Notifications (type 7) as app 40, whose first page renders these inputs and create controls.
    // The hub takes the first Done with a 200, but the app reads installed only when installed is true.
    private void addable(List inputs, List offers, boolean installed = false) {
        pages['/hub2/appsList'] = [apps: [], systemAppTypes: [[id: 7, name: 'Notifications', allowNewInstances: true]]]
        pages['/installedapp/sysAppByIdJson/7'] = [success: true, appId: 40]
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: '{}'] }
        script.metaClass.getChildAppsByParentId = { Object id -> [] }
        existing(40L, 'Notifications')
        Map first = page(40L, inputs + offers.collect { [element: 'app', namespace: 'hubitat', appName: it, name: it, appId: 40L] }, [installed: installed])
        pages['/installedapp/configure/json/40/mainPage'] = first
        pages['/installedapp/configure/json/40'] = [first, first]
    }

    def 'an app that makes no child apps is itself what create makes, with its name and fields set'() {
        given: 'the hub does not install it before its fields are filled'
        addable(notifierInputs(), [])
        pages['/installedapp/configure/json/40'] << page(40L, notifierInputs(), [label: 'N', installed: true, settings: [origLabel: 'N', logging: 'true']])

        when:
        def result = create([appType: 'Notifications', name: 'N', fields: [logging: true]])

        then:
        result.success
        result.appId == 40L
        result.appType == 'Notifications'
        result.fieldsApplied == ['logging', 'origLabel']
        posts*.body*._action_update == ['Done']
        deleted.isEmpty()
        raws.isEmpty()
    }

    @Unroll
    def 'an app of its own is removed once when its #scenario is refused'() {
        given:
        addable([input('logging', 'bool')], [])
        deleteFails = fails

        when:
        def result = create([appType: 'Notifications'] + args)

        then:
        !result.success
        result.error.contains(message)
        !result.error.contains('was added to the hub for this')
        result.appId == (fails ? 40L : null)
        deleted == (fails ? [] : [40])

        where:
        scenario                   | args                | fails || message
        'field'                    | [fields: [nope: 1]] | false || 'nope'
        'name'                     | [name: 'N']         | false || 'renders no label input'
        'field, and not removable' | [fields: [nope: 1]] | true  || 'Removing the unfinished app then failed: '
    }

    def 'a new Climate scheduler is changed with config'() {
        given:
        addable([], [], true)
        pages['/hub2/appsList'].systemAppTypes[0].name = 'Climate scheduler'
        existing(40L, 'Climate scheduler')

        when:
        def result = create([appType: 'Climate scheduler'])

        then:
        result.success
        result.note.startsWith("Created Climate scheduler app 40. Change its settings with hub_set_native_app(operation:'config', appId:40,")
    }

    def 'an installed Climate scheduler is changed with config'() {
        given:
        pages['/hub2/appsList'] = [apps: [[id: 40, data: [id: 40, name: 'Climate scheduler', type: 'Climate scheduler'], children: []]]]
        existing(40L, 'Climate scheduler')
        pages['/installedapp/configure/json/40'] = page(40L, [])

        when:
        def result = create([appType: 'Climate scheduler'])

        then:
        !result.success
        result.note.startsWith("Change it with hub_set_native_app(operation:'config', appId:40).")
    }

    def 'an app of its own whose Done the hub refuses is removed once, and the error names what its page asks for'() {
        given:
        addable([input('logging', 'bool')], [])
        replies['/installedapp/update/json'] = [page(40L, notifierInputs())]

        when:
        def result = create([appType: 'Notifications'])

        then:
        !result.success
        result.error.contains('the page asks for origLabel')
        result.error.contains('The new app was removed, so no Notifications was created')
        result.note.startsWith('Create it again with a value for each in fields.')
        !result.error.contains('was added to the hub for this')
        deleted == [40]
    }

    def 'a parent the hub did not install is removed, and the hub\'s reason is the error'() {
        given:
        addable([], ['Notifier'])

        when:
        def result = create([appType: 'Notifications', name: 'N'])

        then:
        !result.success
        result.error == 'The hub did not install Notifications: Done POST returned 200 but the instance still reads app.installed=false -- ' +
            'the commit did not take (inert shell). Notifications was added to the hub for this, and removed again.'
        deleted == [40]
        raws.size() == 1
    }

    def 'the parent of the room lighting apps is not created by itself'() {
        when:
        create([appType: 'Room Occupancy Lighting Parent'])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains("use operation:'config' with args:{roomId, config:{enabled:true}}")
        gets.isEmpty()
        raws.isEmpty()
    }

    @Unroll
    def 'a parent added for a create the new app\'s page refuses goes with the new app (another child: #others)'() {
        given:
        pages['/hub2/appsList'] = [apps: [], systemAppTypes: [[id: 7, name: 'Notifications', allowNewInstances: true]]]
        pages['/installedapp/sysAppByIdJson/7'] = [success: true, appId: 40]
        script.metaClass._commitUserAppInstall = { Integer id, String label -> [success: true] }
        existing(40L, 'Notifications')
        script.metaClass.getChildAppsByParentId = { Object id -> others }
        pages['/installedapp/configure/json/40'] = page(40L, [[element: 'app', namespace: 'hubitat', appName: 'Notifier', name: 'Notifier', appId: 40L]])
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])

        when:
        def result = create([appType: 'Notifications', fields: [noSuchField: '1']])

        then:
        !result.success
        deleted == (others ? [90] : [90, 40])
        result.error.endsWith('Notifications was added to the hub for this, and removed again.') == !others

        where:
        others << [[], [[id: 91]]]
    }

    @Unroll
    def 'several installed parents need parentId, and a wrong one is refused before anything is installed: #parentId of #ids'() {
        given:
        pages['/hub2/appsList'] = [apps: ids.collect { [data: [id: it, type: 'Notifications', user: false, hidden: false], children: []] },
            systemAppTypes: [[id: 7, name: 'Notifications']]]
        ids.each { parentAt(it as Long, 'notifierChild', 'Notifier') }
        childAt(90L, 41L, 'Notifier', [page(90L, notifierInputs()), page(90L, notifierInputs(), [label: 'N', installed: true, settings: [origLabel: 'N']])])

        when:
        def result = null
        String refused = null
        try { result = create([appType: 'Notifications', name: 'N'] + (parentId ? [parentId: parentId] : [:])) }
        catch (IllegalArgumentException e) { refused = e.message }

        then:
        refused == message
        (result?.success == true) == (message == null)
        raws == (message ? [] : ['/installedapp/createchild/hubitat/Notifier/parent/41'])
        gets == ['/hub2/appsList'] || message == null

        where:
        ids      | parentId || message
        [40, 41] | 41       || null
        [40, 41] | null     || "The hub has 2 'Notifications' apps (40, 41); pass parentId to choose one. Nothing was created."
        [40, 41] | 99       || "parentId 99 is not an installed 'Notifications' app; 40, 41 is. Nothing was created."
        []       | 99       || "parentId 99 is not an installed 'Notifications' app; none is installed, so omit it. Nothing was created."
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
        result.appType == 'Notifier'
        !result.containsKey('appId')
        result.error.contains(message)
        result.error.contains('The new app was removed, so no Notifier was created.')
        result.note.contains("hub_get_tool_guide(section='set_native_app_reference')")
        deleted == [90]
        posts.isEmpty()

        where:
        label                     | args                                                                   | message
        'unknown field'           | [appType: 'Notifications', name: 'N', fields: [nope: 1]]                   | 'Field is not present on the current native page: nope'
        'button in fields'        | [appType: 'Notifications', name: 'N', fields: [go: 'x']]                   | 'go is a button on the current native page'
        'bad enum'                | [appType: 'Notifications', name: 'N', fields: [devType: 'Fax']]            | 'Invalid native choice for devType'
        'unknown device id'       | [appType: 'Notifications', name: 'N', fields: [switches: ['99']]]          | 'Invalid native choice for switches'
        'device cardinality'      | [appType: 'Notifications', name: 'N', fields: [switches: '7']]             | 'Incorrect cardinality for switches'
        'required empty for Done' | [appType: 'Notifications']                                                 | 'Complete required native fields before navigating: origLabel'
    }

    def 'a label passed as name and in fields is refused from the arguments alone, before any parent is found or rendered'() {
        when:
        create([appType: 'Notifications', name: 'N', fields: [origLabel: 'M']])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'Pass the label once, as name or as fields.origLabel'
        deleted.isEmpty()
        posts.isEmpty()
        raws.isEmpty()
        gets.isEmpty()
    }

    def 'a Button Controller create without its button device is refused by its own first page and the app removed'() {
        given:
        parentAt(47L, 'childButtons', 'Button Controller-5.1')
        childAt(92L, 47L, 'Button Controller-5.1', [page(92L, [input('buttonDev', 'capability.pushableButton', [multiple: true, required: true])])])

        when:
        def result = create([appType: 'Button Controllers'])

        then:
        !result.success
        result.error.contains('Complete required native fields before navigating: buttonDev')
        deleted == [92]
        posts.isEmpty()
    }

    def 'name is refused, and the new app removed, when the first page renders no label input'() {
        given:
        parentAt(47L, 'childButtons', 'Button Controller-5.1')
        childAt(92L, 47L, 'Button Controller-5.1', [page(92L, [input('buttonDev', 'capability.pushableButton', [multiple: true, required: true])])])

        when:
        def result = create([appType: 'Button Controllers', name: 'Kitchen', fields: [buttonDev: ['7']]])

        then:
        !result.success
        result.error.contains("renders no label input (origLabel, name or the app's own label)")
        result.error.contains('The new app was removed, so no Button Controller-5.1 was created.')
        deleted == [92]
        posts.isEmpty()
    }

    def 'a refused create whose removal fails reports the app it left'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        childAt(90L, 40L, 'Notifier', [page(90L, notifierInputs())])
        deleteFails = true

        when:
        def result = create([appType: 'Notifications', name: 'N', fields: [nope: 1]])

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
        def result = create([appType: 'Notifications', name: 'N'])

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
        def result = create([appType: 'Notifications', name: 'N'])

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
        def result = create([appType: 'Notifications', name: 'N', fields: [logging: true]])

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
        def result = create([appType: 'Notifications', name: 'N', fields: [logging: true]])

        then:
        !result.success
        result.fieldsNotLanded == ['logging']
        result.fieldsApplied == ['origLabel']
        result.note.contains('did not store the value written for logging')
    }

    def 'a text whose markup the page post removes has landed when the hub holds the text without it'() {
        given:
        existing(74L, 'Community App')
        List inputs = [input('note', 'text')]
        pages['/installedapp/configure/json/74'] = [page(74L, inputs), page(74L, inputs, [settings: [note: 'a b']])]

        when:
        def result = update(74L, [fields: [note: 'a <i>b</i>']])

        then:
        result.success
        posts[0].body['settings[note]'] == 'a b'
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
        def result = create([appType: 'Thermostat Schedulers', fields: [therm: ['7']]])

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
        def result = create([appType: 'Thermostat Schedulers', fields: [therm: ['7']]])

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
        def result = operation == 'create' ? create([appType: 'Thermostat Schedulers', fields: [note: 'x']]) : update(93L, [fields: [note: 'x']])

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
        def result = create([appType: 'Thermostat Schedulers', fields: [therm: ['7']]])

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
        def result = create([appType: 'Basic Rules', fields: [comments: 'note']])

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
            [operation: 'create', args: [appType: 'Notifications', name: 'GW'], confirm: true])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'held'])

        then:
        result.success
        result.appId == 95L
        posts*.body*.stateAttribute == ['setBut', null]
    }

    @Unroll
    def 'a button whose recorded rule #scenario'() {
        given:
        controller()
        apps[60L].parentAppId = 50L
        if (ruleExists) apps[94L] = [id: 94L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], disabled: true]
        apps[95L] = [id: 95L, parentAppId: 60L, appType: [namespace: 'hubitat', name: 'Button Rule-5.1'], label: 'B', disabled: false]
        Map saved = [childApps: ['1.pushed': 94, '1.held': 96], buttons: ['1': '1 pushed', '2': '1 held'], btnNdx: 2]
        def handle = new Expando(id: 60L, getState: { -> saved }, setState: { Map next -> saved = next }, saveState: { -> true })
        script.metaClass.getChildAppsByParentId = { Object parent -> parent == 50L ? [handle] : [] }
        pages['/installedapp/configure/json/60'] = [controllerPage([setButton('1 released'), addButton()]), controllerPage([setButton('1 pushed'), addButton()])]
        replies['/installedapp/update/json'] = [openedRule(95L)]
        Map result = null
        String refusal = null

        when:
        try { result = create([controllerId: 60, buttonNumber: 1, event: 'pushed']) }
        catch (IllegalArgumentException e) { refusal = e.message }

        then:
        result?.appId == created
        (refusal != null) == ruleExists
        !ruleExists || refusal.contains('offers no rule to create for pushed')
        saved.childApps == kept
        saved.buttons == buttons
        saved.btnNdx == 2

        where:
        scenario                                        | ruleExists || created | kept                           | buttons
        'is gone from the hub is offered again'         | false      || 95L     | ['1.held': 96]                 | ['2': '1 held']
        'still exists is refused and the entry stays'   | true       || null    | ['1.pushed': 94, '1.held': 96] | ['1': '1 pushed', '2': '1 held']
    }

    def 'a page that cannot be read after a dead entry was removed is reported as a write'() {
        given:
        controller()
        apps[60L].parentAppId = 50L
        Map saved = [childApps: ['1.pushed': 94], buttons: ['1': '1 pushed']]
        def handle = new Expando(id: 60L, getState: { -> saved }, setState: { Map next -> saved = next }, saveState: { -> true })
        script.metaClass.getChildAppsByParentId = { Object parent -> [handle] }
        pages['/installedapp/configure/json/60'] = [controllerPage([addButton()]), [:]]
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 60L, page: [name: 'mainPage']]

        when:
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

        then:
        saved.childApps == [:]
        result.success == false
        result.partial == true
        !result.note.contains('Nothing was changed')
        !sharedMap('NATIVE_FORM_CONTEXTS').containsKey('other:caller')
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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'held'])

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
        create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([appType: 'Notifications', name: 'Front door'])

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
        def result = create([appType: 'Notifications', name: 'Front door'])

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
        def result = create([appType: 'Notifications', name: 'Front door'])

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
        def result = create([appType: 'Notifications', name: 'N'])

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
        def result = create([appType: 'Thermostat Schedulers', fields: [therm: ['7']]])

        then:
        !result.success
        !result.containsKey('appId')
        result.error == 'The first page accepted therm, but the page that save rendered needs more before its Done (Complete required native fields before navigating: heatSet). ' +
            'The new app was removed, so no Thermostat Scheduler 2.0 was created; create without therm and finish it with update or form.'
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
        def result = create([appType: 'Notifications', name: 'N', fields: [nope: 1]])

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
        def result = create([appType: 'Groups and Scenes', name: 'Hall group'])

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
        def result = create([appType: 'Groups and Scenes', name: 'Porch group'])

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
        def result = create([appType: 'Notifications', name: 'N'])

        then:
        !result.success
        !result.containsKey('appId')
        result.error == 'The hub rendered the first page again instead of accepting its Done, so the app was not installed; the page asks for extra. ' +
            'The new app was removed, so no Notifier was created.'
        result.note.contains("hub_set_native_app(operation:'form', appId:40")
        posts*.body*._action_update == ['Done']
        deleted == [90]
    }

    def 'a create while another form operation holds the parent is refused before anything is created'() {
        given:
        parentAt(40L, 'notifierChild', 'Notifier')
        sharedMap('NATIVE_FORM_BUSY')[script._nfKey(40L)] = true

        when:
        def result = create([appType: 'Notifications', name: 'N'])

        then:
        !result.success
        result.error.contains('active form operation')
        raws.isEmpty()
        gets == ['/hub2/appsList']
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
        create([appType: 'Notifications', name: 'N'])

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

    def 'a parent page that cannot be read refuses the create'() {
        given:
        pages['/installedapp/configure/json/40'] = { -> throw new IOException('read timed out') }

        when:
        def result = create([appType: 'Notifications', name: 'N'])

        then:
        !result.success
        result.error.contains('read timed out')
        raws.isEmpty()
        posts.isEmpty()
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
        def result = operation == 'create' ? create([appType: 'Notifications', name: 'Front door']) : update(93L, [fields: [logging: true]])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def child = create([appType: 'Notifications', name: 'N'])

        then: 'the log entry, its stackTrace included, carries no raw value'
        !child.success
        child.error.contains('"***redacted (password)***"') && !child.error.contains('R18SECRETPW')
        !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.extra?.stackTrace }

        when: 'the parent page itself errors, before any child exists'
        gets.clear()
        pages['/installedapp/configure/json/40'] = erroredPage(40L, 'bad http://u:PW77@h.example/')
        def parent = create([appType: 'Notifications', name: 'N'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'held'])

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
        def result = create([appType: 'Groups and Scenes', name: 'Porch group', fields: ['mode[mode]': ['1']]])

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
        def result = operation == 'update' ? update(70L, [fields: [(inputs[0].name): 5]]) : create([appType: 'Thermostat Schedulers', fields: [(inputs[0].name): 5]])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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
        def result = create([controllerId: 60, buttonNumber: 1, event: 'pushed'])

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

    def "hub_delete_native_app refuses this server's own app before the backup (#mode)"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        def backups = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason -> backups << id; [:] }

        when:
        script.toolDeleteNativeApp([appId: '1'] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "hub_delete_native_app cannot target the MCP Rule Server app itself. Remove it or clear its state from its page under Apps in the hub's web UI."
        backups.isEmpty()
        gets.isEmpty() && raws.isEmpty() && posts.isEmpty()

        where:
        mode         | args
        'delete'     | [confirm: true]
        'force'      | [force: true, confirm: true]
        'stateOnly'  | [stateOnly: true, confirm: true]
        'no confirm' | [force: true, confirm: false]
    }

    def "hub_delete_native_app via dispatch refuses this server's own app (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        def backups = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason -> backups << id; [:] }

        when:
        def response = mcpDriver.callTool('hub_delete_native_app', [appId: 1, force: true, confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toString().contains('cannot target the MCP Rule Server app itself')
        backups.isEmpty()

        where:
        useGateways << [true, false]
    }

    // ---- group, set_type and config: the hub's own app endpoints ----

    private List jsonPosts = []
    private List jsonTimeouts = []

    // Answers each JSON POST from a queue per path, or from a closure given the body; an exception is thrown.
    private void hubPosts(Map answers) {
        jsonPosts = []
        jsonTimeouts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420, boolean retry = false, Map query = null ->
            Map sent = new groovy.json.JsonSlurper().parseText(body) as Map
            jsonPosts << [path: path, body: sent]
            jsonTimeouts << timeout
            def answer = answers[path]
            if (answer instanceof List) answer = answer.size() > 1 ? answer.remove(0) : answer[0]
            if (answer instanceof Closure) answer = answer.call(sent)
            if (answer instanceof Exception) throw answer
            if (answer == null) throw new IllegalStateException("unexpected POST ${path}")
            new groovy.json.JsonSlurper().parseText(JsonOutput.toJson(answer))
        }
    }

    private Map run(String operation, Map args, Object appId = null) {
        script.toolSetNativeApp([operation: operation, args: args, confirm: true] + (appId == null ? [:] : [appId: appId]))
    }

    private Map dispatched(Map arguments) {
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        mcpDriver.parseInner(mcpDriver.callTool('hub_manage_native_rules_and_apps', [tool: 'hub_set_native_app', args: arguments]))
    }

    private static Map grouping(List groups, List ungrouped = []) {
        [success: true, message: null, grouping: [parent: [id: 15, name: 'Rule Machine'], groups: groups, ungroupedApps: ungrouped, childCount: 2]]
    }

    @Unroll
    def 'without confirm #operation returns its schema and reaches no hub'() {
        when:
        Map result = script.toolSetNativeApp([operation: operation])

        then:
        result.confirmRequired
        result.inputSchema.properties.args.properties.keySet() == keys as Set
        result.inputSchema.properties.args.required == required
        result.inputSchema.required.contains('appId') == needsAppId
        result.inputSchema.properties.containsKey('appId')
        gets.isEmpty()

        where:
        operation  | keys                 | required      | needsAppId
        'group'    | ['groups']           | ['groups']    | true
        'set_type' | ['appTypeId']        | ['appTypeId'] | true
        'config'   | ['config', 'roomId'] | ['config']    | false
    }

    def 'set_type is refused for a per-client token before any hub request (confirm=#confirm)'() {
        given:
        script.callerClient = [id: '2', label: 'phone']

        when:
        script.toolSetNativeApp([operation: 'set_type', appId: 23, args: [appTypeId: 175]] + (confirm ? [confirm: true] : [:]))

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'set_type needs the main access token: a per-client token cannot change the code an app runs. Nothing was changed.'
        hubGet.calls.empty

        cleanup:
        script.callerClient = null

        where:
        confirm << [false, true]
    }

    def 'set_type on this server is refused even without confirm'() {
        when:
        script.toolSetNativeApp([operation: 'set_type', appId: 1, args: [appTypeId: 175]])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'set_type cannot target the MCP Rule Server app itself'
    }

    def 'the help lists every operation, and so does the refusal of an unknown one'() {
        when:
        List listed = script.toolSetNativeApp([:]).operations
        script.toolSetNativeApp([operation: 'rename'])

        then:
        listed == ['create', 'update', 'form', 'group', 'set_type', 'config']
        def refused = thrown(IllegalArgumentException)
        refused.message == 'Unknown native app operation; use create, update, form, group, set_type, config'
    }

    @Unroll
    def 'a bad argument is refused before any read or write: #label'() {
        given:
        hubPosts([:])

        when:
        script.toolSetNativeApp([operation: operation, args: args, confirm: true] + extra)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(text)
        gets.isEmpty()
        jsonPosts.isEmpty()

        where:
        label                | operation  | args                                             | extra       || text
        'groups missing'     | 'group'    | [:]                                              | [appId: 15] || 'Missing required args.groups property'
        'group key unknown'  | 'group'    | [groups: [[name: 'A', appIds: [], apps: []]]]    | [appId: 15] || 'Unknown args.groups[0] property: apps'
        'group no appIds'    | 'group'    | [groups: [[name: 'A']]]                          | [appId: 15] || 'Missing required args.groups[0].appIds property'
        'app id as text'     | 'group'    | [groups: [[name: 'A', appIds: ['16']]]]          | [appId: 15] || 'Invalid args.groups[0].appIds[0]'
        'group no appId'     | 'group'    | [groups: []]                                     | [:]         || 'appId is required'
        'type missing'       | 'set_type' | [:]                                              | [appId: 23] || 'Missing required args.appTypeId property'
        'type as text'       | 'set_type' | [appTypeId: '175']                               | [appId: 23] || 'Invalid args.appTypeId'
        'config missing'     | 'config'   | [:]                                              | [appId: 19] || 'Missing required args.config property'
        'config empty'       | 'config'   | [config: [:]]                                    | [appId: 19] || 'config must name at least one setting'
        'config no target'   | 'config'   | [config: [season: 'off']]                        | [:]         || 'config takes either appId'
        'config two targets' | 'config'   | [config: [season: 'off'], roomId: 1]             | [appId: 19] || 'config takes either appId'
    }

    @Unroll
    def '#operation without a recent backup, on a protected app or on this app reads and writes nothing: #label'() {
        given:
        hubPosts([:])
        if (noBackup) stateMap.lastBackupTimestamp = null
        settingsMap.protectedAppIds = ['19']

        when:
        run(operation, args, appId)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(text)
        gets.findAll { it != '/hub2/localBackups' }.isEmpty()
        jsonPosts.isEmpty()

        where:
        label               | operation  | args                      | appId | noBackup || text
        'group backup'      | 'group'    | [groups: []]              | 15    | true     || 'BACKUP REQUIRED'
        'type backup'       | 'set_type' | [appTypeId: 175]          | 23    | true     || 'BACKUP REQUIRED'
        'config backup'     | 'config'   | [config: [season: 'off']] | 15    | true     || 'BACKUP REQUIRED'
        'group protected'   | 'group'    | [groups: []]              | 19    | false    || 'App 19 is protected: cannot group the child apps of'
        'type protected'    | 'set_type' | [appTypeId: 175]          | 19    | false    || 'App 19 is protected: cannot change the type of'
        'config protected'  | 'config'   | [config: [season: 'off']] | 19    | false    || 'App 19 is protected: cannot edit'
        'type of this app'  | 'set_type' | [appTypeId: 175]          | 1     | false    || 'set_type cannot target the MCP Rule Server app itself'
    }

    @Unroll
    def 'group replaces the whole list and returns the groups before and after (dispatch=#viaDispatch)'() {
        given:
        pages['/installedapp/grouping/15'] = grouping([[id: 1, name: 'Lights', apps: [[id: 16, name: 'G one']]], [id: 2, name: 'Old', apps: []]], [[id: 17, name: 'G two']])
        hubPosts(['/installedapp/grouping/15': grouping([[id: 1, name: 'Lights', apps: [[id: 17, name: 'G two'], [id: 16, name: 'G one']]], [id: 3, name: 'New', apps: []]])])
        Map args = [groups: [[id: 1, name: 'Lights', appIds: [16, 17]], [name: 'New', appIds: []]]]

        when:
        Map result = viaDispatch ? dispatched([operation: 'group', appId: 15, args: args, confirm: true]) : run('group', args, 15)

        then:
        result.success
        result.groups == [[id: 1, name: 'Lights', appIds: [17, 16]], [id: 3, name: 'New', appIds: []]]
        result.previousGroups == [[id: 1, name: 'Lights', appIds: [16]], [id: 2, name: 'Old', appIds: []]]
        jsonPosts == [[path: '/installedapp/grouping/15', body: [groups: [[id: 1, name: 'Lights', appIds: [16, 17]], [id: null, name: 'New', appIds: []]]]]]

        where:
        viaDispatch << [false, true]
    }

    @Unroll
    def 'the hub refusal of a group list is relayed: #message'() {
        given:
        pages['/installedapp/grouping/15'] = grouping([])
        hubPosts(['/installedapp/grouping/15': [success: false, message: message]])

        when:
        Map result = run('group', [groups: [[name: 'Lights', appIds: [16]]]], 15)

        then:
        !result.success
        !result.partial
        result.error == "The hub refused the groups: ${message}"
        result.note.startsWith('Nothing was changed.')

        where:
        message << ['App is not a direct child of this parent', 'An app can only appear in one group', 'Every group needs a name',
                    'App collection does not belong to this parent', 'Invalid child app id']
    }

    def 'a group call for an app the hub does not have relays that and posts nothing'() {
        given:
        pages['/installedapp/grouping/999'] = [success: false, message: 'Installed app not found']
        hubPosts([:])

        when:
        Map result = run('group', [groups: []], 999)

        then:
        !result.success
        result.error == 'The child-app groups of app 999 could not be read: Installed app not found'
        jsonPosts.isEmpty()
    }

    @Unroll
    def 'a group save that is not confirmed fails: #label'() {
        given:
        pages['/installedapp/grouping/15'] = grouping([])
        hubPosts(['/installedapp/grouping/15': answer])

        when:
        Map result = run('group', [groups: [[name: 'Lights', appIds: [16]]]], 15)

        then:
        !result.success
        result.partial
        result.previousGroups == []
        result.error.contains(text)

        where:
        label         | answer                                                                 || text
        'lost reply'  | new RuntimeException('Read timed out')                                 || 'got no usable answer: Read timed out'
        'other apps'  | grouping([[id: 1, name: 'Lights', apps: []]])                          || 'saved other groups for app 15'
        'other name'  | grouping([[id: 1, name: 'Light', apps: [[id: 16, name: 'G one']]]])    || 'saved other groups for app 15'
        'extra group' | grouping([[id: 1, name: 'Lights', apps: [[id: 16]]], [id: 2, name: 'B', apps: []]]) || 'saved other groups for app 15'
    }

    // Two user app types; app 23 runs type 174 until the hub reads the stored type again on a code save.
    private Map typeHub(Map opts = [:]) {
        Map hub = [stored: 174L, live: 174L, saves: []]
        Map names = [174L: 'NA561 A', 175L: opts.targetName ?: 'NA561 B']
        pages['/hub2/userAppTypes'] = { ->
            [[id: 2, name: 'MCP Rule Server', namespace: 'mcp', usedBy: [[id: 1, name: 'MCP']]]] + names.collect { id, name ->
                [id: id, name: name, namespace: id == 174L ? 'e2e' : 'fork', usedBy: hub.stored == id ? [[id: 23, name: name]] : []]
            }
        }
        pages['/installedapp/json/23'] = { -> [id: 23, name: '', type: names[hub.live], disabled: false, user: true] }
        pages['/installedapp/configure/json/23'] = { -> [app: [id: 23, appTypeId: hub.live]] }
        pages['/hub/advanced/setAppType/23/175'] = { -> hub.stored = 175L; 'done' }
        pages['/app/ajax/code'] = [id: 175, version: 4, source: 'definition(name: "NA561 B")', status: 'success']
        hubPosts(['/app/saveOrUpdateJson': { Map body -> hub.saves << body; hub.live = hub.stored; [success: true, id: 175, message: '', version: 5] }])
        hub
    }

    @Unroll
    def 'set_type stores the type, saves its unchanged code and succeeds only once the app reads as it (dispatch=#viaDispatch)'() {
        given:
        Map hub = typeHub()

        when:
        Map result = viaDispatch ? dispatched([operation: 'set_type', appId: 23, args: [appTypeId: 175], confirm: true]) : run('set_type', [appTypeId: 175], 23)

        then:
        result.success
        result.type == 'NA561 B'
        result.previousType == 'NA561 A'
        result.previousTypeId == 174
        result.note.contains("updated() has not run")
        gets.count('/hub/advanced/setAppType/23/175') == 1
        hub.saves == [[id: 175, source: 'definition(name: "NA561 B")', version: 4]]

        where:
        viaDispatch << [false, true]
    }

    def 'types that share a name are told apart by the type id the app page carries'() {
        given:
        typeHub(targetName: 'NA561 A')

        when:
        Map moved = run('set_type', [appTypeId: 175], 23)
        Map again = run('set_type', [appTypeId: 175], 23)

        then:
        moved.success && moved.changed == null
        again.success && again.changed == false

        and: 'a repeat after a lost answer still says what to move back to'
        [moved, again].every { it.previousType == 'NA561 A' && it.previousTypeId == 174 }
        gets.count('/hub/advanced/setAppType/23/175') == 1
    }

    def 'an app that already has the type is left alone'() {
        given:
        Map hub = typeHub()
        hub.stored = hub.live = 175L

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        result.success && result.changed == false
        result.note == 'App 23 already has this type; nothing was changed.'
        !gets.contains('/hub/advanced/setAppType/23/175')
        jsonPosts.isEmpty()
    }

    def 'a third type sent while a change is not in effect still names the type the app runs'() {
        given: 'the hub stored 176 and runs 174'
        Map hub = typeHub()
        hub.stored = 176L
        Closure listed = pages['/hub2/userAppTypes']
        pages['/hub2/userAppTypes'] = { -> listed() + [[id: 176, name: 'NA561 C', namespace: 'other', usedBy: hub.stored == 176L ? [[id: 23, name: 'x']] : []]] }

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        result.success && result.previousType == 'NA561 A' && result.previousTypeId == 174
    }

    def 'the old type of a pending change is the one the app runs, also when both types share its name'() {
        given: 'the hub stored 176 and runs 174, both named the same'
        Map hub = typeHub()
        hub.stored = 176L
        Closure listed = pages['/hub2/userAppTypes']
        pages['/hub2/userAppTypes'] = { -> listed() + [[id: 176, name: 'NA561 A', namespace: 'fork', usedBy: hub.stored == 176L ? [[id: 23, name: 'x']] : []]] }

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        result.success && result.previousType == 'NA561 A' && result.previousTypeId == 174
    }

    @Unroll
    def 'a retry names the old type the first call could not tell apart (still unknown: #unknown)'() {
        given: 'two types named as the old one, and a first call that can neither read the page nor save the code'
        Map hub = typeHub()
        Closure listed = pages['/hub2/userAppTypes']
        pages['/hub2/userAppTypes'] = { -> listed() + [[id: 176, name: 'NA561 A', namespace: 'third', usedBy: []]] }
        def page = pages['/installedapp/configure/json/23']
        pages['/installedapp/configure/json/23'] = { -> throw new RuntimeException('Read timed out') }
        hubPosts(['/app/saveOrUpdateJson': { Map body -> [success: false, message: 'busy'] }])

        when:
        Map first = run('set_type', [appTypeId: 175], 23)
        if (!unknown) pages['/installedapp/configure/json/23'] = page
        hubPosts(['/app/saveOrUpdateJson': { Map body -> hub.live = hub.stored; [success: true, id: 175, message: '', version: 5] }])
        Map retry = run('set_type', [appTypeId: 175], 23)
        Map again = run('set_type', [appTypeId: 175], 23)

        then:
        first.partial && first.previousType == 'NA561 A' && first.previousTypeId == null
        retry.success && again.success && again.changed == false
        [retry, again].every { it.previousType == 'NA561 A' && it.previousTypeId == (unknown ? null : 174) && it.containsKey('previousTypeId') == !unknown }

        where:
        unknown << [false, true]
    }

    def 'a refused type change keeps the record of the last one that landed'() {
        given:
        typeHub()
        run('set_type', [appTypeId: 175], 23)
        pages['/hub/advanced/setAppType/23/176'] = 'App type 176 not found'

        when:
        Map refused = run('set_type', [appTypeId: 176], 23)
        Map again = run('set_type', [appTypeId: 175], 23)

        then:
        !refused.success
        again.changed == false && again.previousTypeId == 174
    }

    @Unroll
    def 'a stored type that is not in effect is finished without sending the change again (old name shared=#shared)'() {
        given:
        Map hub = typeHub()
        hub.stored = 175L
        if (shared) {
            Closure listed = pages['/hub2/userAppTypes']
            pages['/hub2/userAppTypes'] = { -> listed() + [[id: 176, name: 'NA561 A', namespace: 'other', usedBy: []]] }
        }

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then: 'the old type is the one the app runs, also when another type has its name'
        result.success && result.type == 'NA561 B' && result.previousType == 'NA561 A'
        result.previousTypeId == 174
        !gets.contains('/hub/advanced/setAppType/23/175')
        hub.saves.size() == 1

        where:
        shared << [false, true]
    }

    @Unroll
    def 'the hub refusal of a type change is relayed: #answer'() {
        given:
        Map hub = typeHub()
        pages['/hub/advanced/setAppType/23/175'] = answer

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        !result.success && !result.partial
        result.error == "The hub refused the type change: ${answer}"
        hub.saves.isEmpty()

        where:
        answer << ['App 23 not found', 'App type 175 not found', 'App type 175 is not a user app type']
    }

    @Unroll
    def 'set_type refuses before it sends the change: #label'() {
        given:
        typeHub()
        if (record) pages["/installedapp/json/${appId}".toString()] = record
        if (noTypes) pages['/hub2/userAppTypes'] = []

        when:
        run('set_type', [appTypeId: typeId], appId)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(text)
        !gets.any { it.startsWith('/hub/advanced/') }
        jsonPosts.isEmpty()

        where:
        label                | appId | typeId | record                                                   | noTypes || text
        'a built-in app'     | 16    | 175    | [id: 16, name: 'G one', type: 'Rule-5.1', disabled: false, user: false] | false || 'App 16 is a built-in app (Rule-5.1); only a user app can change its type'
        'this server type'   | 23    | 2      | null                                                     | false   || "appTypeId 2 is the MCP Rule Server's own app type"
        'own type unknown'   | 23    | 175    | null                                                     | true    || "this server's own app type could not be read"
        'no such app'        | 99    | 175    | null                                                     | false   || 'appId must identify an installed app'
    }

    def 'set_type is refused while hub_update_app is disabled, before the type is stored'() {
        given:
        typeHub()
        script.metaClass.getEffectiveDisabledTools = { -> ['hub_update_app'] as Set }

        when:
        run('set_type', [appTypeId: 175], 23)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('needs hub_update_app, and that tool is disabled')
        !gets.any { it.startsWith('/hub/advanced/') }
        jsonPosts.isEmpty()
    }

    @Unroll
    def 'a type change whose later step fails is partial and says how to finish: #label'() {
        given:
        Map hub = typeHub()
        if (label == 'not listed') pages['/hub/advanced/setAppType/23/175'] = 'done'
        if (label == 'save refused') hubPosts(['/app/saveOrUpdateJson': [success: false, message: 'compile failed']])
        if (label == 'still old') hubPosts(['/app/saveOrUpdateJson': [success: true, id: 175]])
        if (label == 'empty, stored') pages['/hub/advanced/setAppType/23/175'] = { -> hub.stored = 175L; '' }
        if (label == 'empty, unread') pages['/hub/advanced/setAppType/23/175'] = { -> pages['/hub2/userAppTypes'] = [oops: true]; '' }
        if (label == 'no answer') pages['/hub/advanced/setAppType/23/175'] = { -> throw new RuntimeException('Read timed out') }

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        !result.success
        result.partial
        result.previousType == 'NA561 A'
        result.error.contains(text)
        result.note.contains('Call set_type again with the same arguments')

        where:
        label          || text
        'not listed'   || 'does not show the app under type 175'
        'save refused' || "saving the type's code again failed: compile failed"
        'still old'    || 'the hub still runs the app as NA561 A'
        'no answer'    || 'The hub gave no usable answer to the type change: Read timed out'
        'empty, stored' || 'The hub gave no usable answer to the type change'
        'empty, unread' || 'The hub gave no usable answer to the type change'
    }

    def 'an unreadable app whose id holds 404 is not called missing'() {
        given:
        typeHub()
        pages['/installedapp/json/1404'] = ''

        when:
        Map result = run('set_type', [appTypeId: 175], 1404)

        then:
        !result.success && !result.partial
        result.error == "App 1404 and its type could not be read: the hub's answer from /installedapp/json/1404 was empty"
    }

    private static Map climateDocument() {
        [version: 1, unit: 'F', season: 'off', areas: [[id: 'house', name: 'House', scheduleId: 'home', thermostats: [], limits: [enabled: false, heatMax: 68]]], schedules: [], fanGroups: []]
    }

    private void climateHub(Object answer = null) {
        pages['/app/climateSchedulerJson/19'] = [document: climateDocument(), revision: 4, status: [errors: []]]
        hubPosts(['/app/climateSchedulerJson/19': answer ?: { Map body -> [success: true, document: body.document, revision: 5, status: [errors: []]] }])
    }

    @Unroll
    def 'config merges the supplied keys into the Climate Scheduler document at its revision (dispatch=#viaDispatch)'() {
        given:
        climateHub()
        Map config = [season: 'heat', ceilingFans: []]

        when:
        Map result = viaDispatch ? dispatched([operation: 'config', appId: 19, args: [config: config], confirm: true]) : run('config', [config: config], 19)

        then:
        result.success
        result.configApplied == ['season', 'ceilingFans']
        result.previousConfig == [season: 'off']
        result.revision == 5
        jsonPosts == [[path: '/app/climateSchedulerJson/19', body: [document: climateDocument() + config, revision: 4]]]

        where:
        viaDispatch << [false, true]
    }

    @Unroll
    def 'the Climate Scheduler refusal is relayed: #errors'() {
        given:
        climateHub([success: false, errors: errors])

        when:
        Map result = run('config', [config: [season: 'bananas']], 19)

        then:
        !result.success && !result.partial
        result.error == "The hub refused the settings: ${errors.join(' ')}"
        result.note.startsWith('Nothing was changed.')

        where:
        errors << [['Settings changed. Reload before saving.'], ['Configuration must be an object under 100 KB.'], ['Invalid version, temperature unit, or season.'],
                   ['Thermostat 99999 is missing or does not support the selected controls.']]
    }

    @Unroll
    def 'config refuses #label before it writes'() {
        given:
        climateHub()
        pages['/app/climateSchedulerJson/16'] = [success: false, message: 'Climate scheduler not found']

        when:
        run('config', [config: config], appId)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(text)
        jsonPosts.isEmpty()

        where:
        label                          | appId | config                      || text
        'a key the document lacks'     | 19    | [bogus: 1, season: 'off']   || 'Unknown config key: bogus. Valid: version, unit, season, areas, schedules, fanGroups, ceilingFans.'
        'an app that is no scheduler'  | 16    | [season: 'off']             || "App 16 has no config to write: the hub answered 'Climate scheduler not found'"
    }

    @Unroll
    def 'a Climate Scheduler save that did not land as sent is partial: #label'() {
        given:
        climateHub(answer)

        when:
        Map result = run('config', [config: [season: 'heat', unit: 'C']], 19)

        then:
        !result.success && result.partial
        result.configNotLanded == lost
        result.previousConfig == [season: 'off', unit: 'F']
        result.error.contains(text)

        where:
        label        | answer                                                                                  || lost       | text
        'one key'    | [success: true, document: climateDocument() + [unit: 'C'], revision: 5]                  || ['season'] | 'but not as sent: season'
        'lost reply' | new RuntimeException('Read timed out')                                                  || null       | 'got no usable answer: Read timed out'
    }

    // Room Occupancy Lighting: turning it on answers HTTP 500 yet lands. stores=false drops every other value; stores='rendered' keeps them once the app's page was read.
    private List roomBackups = []

    private Map roomHub(Map opts = [:]) {
        Map on = [enabled: true, appId: 25, roomId: 1, selectedLightIds: [], targetLevel: null, dimBeforeOff: false, dimLevelBeforeOff: 25, offDelayMinutes: 5,
                  manualPresenceButtons: [], manualPresenceButtonNumber: null, triggerDevice: [:], logging: true, debugLogging: false,
                  state: [roomId: 1, lastActivityTs: null, verificationActiveUntil: null]]
        Map hub = [config: opts.on ? on : [:], rendered: false]
        pages['/hub2/devicesList'] = [devices: [[key: 'DEV-9', data: [id: 9, name: 'NA561 dim'], children: []]]]
        pages['/installedapp/configure/json/25'] = { -> hub.rendered = true; [app: [id: 25], configPage: [name: 'mainPage', sections: []]] }
        script.metaClass.getRooms = { -> [[id: 1, name: 'NA561 room', deviceIds: []]] }
        pages['/hub2/appsList'] = [apps: [[id: 24, data: [id: 24, name: 'Room Occupancy Lighting Parent', type: 'Room Occupancy Lighting Parent'], children: []]]]
        pages['/app/roomOccupancyLighting/1/config'] = { -> [success: true, message: '', config: hub.config] }
        if (!opts.realBackup) script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason ->
            if (opts.noBackup) throw opts.noBackup
            roomBackups << [id: id, reason: reason, postsBefore: jsonPosts.size()]
            [backupKey: 'rm-rule_25_a']
        }
        hub.post = { Map body ->
            if (opts.dead) return [success: false, message: null]
            if (opts.silent) return new RuntimeException('Read timed out')
            if (body.enabled != true && opts.stuck) return [success: false, message: 'busy']
            if (body.enabled != true) { hub.config = [:]; on = on + [appId: 26]; return [success: true, message: '', config: [:]] }
            boolean keeps = opts.stores == true || (opts.stores == 'rendered' && hub.rendered)
            // The hub merges triggerDevice into the one it holds, and drops an entry sent as null.
            Map triggers = (((hub.config ?: on).triggerDevice ?: [:]) + (body.triggerDevice ?: [:])).findAll { it.value != null }
            hub.config = (hub.config ?: on) + (keeps ? body + [triggerDevice: triggers] : [:])
            keeps ? [success: true, message: '', config: hub.config] : new HubHttpException(500, 'java.lang.StackOverflowError')
        }
        hubPosts(['/app/roomOccupancyLighting/1/config': hub.post])
        hub
    }

    @Unroll
    def 'config turns Room Occupancy Lighting on, then sends the rest over what the room holds (dispatch=#viaDispatch)'() {
        given:
        roomHub(stores: true)
        Map args = [roomId: 1, config: [enabled: true, targetLevel: 40, selectedLightIds: [9]]]

        when:
        Map result = viaDispatch ? dispatched([operation: 'config', args: args, confirm: true]) : run('config', args)

        then:
        result.success
        result.roomId == '1'
        result.configApplied == ['enabled', 'targetLevel', 'selectedLightIds']
        result.config.targetLevel == 40
        jsonPosts*.body*.keySet()*.size() == [1, 14]
        jsonPosts[1].body.offDelayMinutes == 5
        jsonPosts[1].body.state.roomId == 1

        where:
        viaDispatch << [false, true]
    }

    def 'the page of a room app just turned on is read before its settings are sent'() {
        given:
        Map hub = roomHub(stores: 'rendered')

        when:
        Map result = run('config', [roomId: 1, config: [enabled: true, targetLevel: 40]])

        then:
        hub.rendered
        result.success
        result.config.targetLevel == 40
        jsonPosts.size() == 2
    }

    @Unroll
    def 'a device the hub does not have is refused before any write: #config'() {
        given:
        roomHub(on: true, stores: true)

        when:
        run('config', [roomId: 1, config: config])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'No device has id 999999. Nothing was changed. Call hub_list_devices for device ids.'
        jsonPosts.isEmpty()

        where:
        config << [[selectedLightIds: [9, 999999]], [manualPresenceButtons: [999999]], [triggerDevice: ['999999': true]]]
    }

    def 'a trigger device is added to those the room has, and sending previousConfig back turns it off again'() {
        given: 'device 7, which the room uses, is gone from the hub'
        Map hub = roomHub(on: true, stores: true)
        hub.config = hub.config + [triggerDevice: ['7': true]]

        when:
        Map added = run('config', [roomId: 1, config: [triggerDevice: ['9': true]]])
        Map undone = run('config', [roomId: 1, config: added.previousConfig])

        then:
        added.success && added.config.triggerDevice == ['7': true, '9': true]
        added.previousConfig == [triggerDevice: ['7': true, '9': false]]
        undone.success && undone.config.triggerDevice == ['7': true, '9': false]
    }

    def 'a trigger device sent as false is not checked, so a room can be restored after that device was deleted'() {
        given:
        roomHub(stores: true)

        when:
        Map result = run('config', [roomId: 1, config: [enabled: true, triggerDevice: ['7': false, '9': true]]])

        then:
        result.success
        result.config.triggerDevice['9'] == true
    }

    def 'an empty triggerDevice changes nothing, so it is reported while the room uses a device'() {
        given:
        Map hub = roomHub(on: true, stores: true)
        hub.config = hub.config + [triggerDevice: ['9': using]]

        when:
        Map result = run('config', [roomId: 1, config: [triggerDevice: [:]]])

        then:
        result.success == !using
        result.configNotLanded == (using ? ['triggerDevice'] : null)

        where:
        using << [true, false]
    }

    def 'a trigger device the hub did not store is reported'() {
        given:
        roomHub(on: true)

        when:
        Map result = run('config', [roomId: 1, config: [triggerDevice: ['9': true]]])

        then:
        !result.success && result.configNotLanded == ['triggerDevice']
    }

    def 'a restore over a room that is on turns off the trigger devices the backup does not have'() {
        given:
        settingsMap.enableWrite = true
        Map hub = roomHub(on: true, stores: true)
        hub.config = hub.config + [triggerDevice: ['7': true, '9': true]]

        when:
        Map back = script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 25, appType: 'app', appTypeName: 'Room Occupancy Lighting',
            roomConfig: [roomId: 1, enabled: true, triggerDevice: ['9': true]]], true)

        then:
        back.success
        hub.config.triggerDevice == ['7': false, '9': true]
    }

    def 'an unreadable device list stops the write'() {
        given:
        roomHub(on: true, stores: true)
        pages['/hub2/devicesList'] = [oops: true]

        when:
        Map result = run('config', [roomId: 1, config: [selectedLightIds: [9]]])

        then:
        !result.success && !result.partial
        result.error.contains("device list could not be read")
        jsonPosts.isEmpty()
    }

    def 'an answer of HTTP 500 to a change that landed is a success that says so'() {
        given:
        roomHub()

        when:
        Map result = run('config', [roomId: 1, config: [enabled: true]])

        then:
        result.success
        result.config.appId == 25
        result.note.contains('StackOverflowError')
        result.note.contains('so the change landed')
        jsonPosts*.body == [[enabled: true]]
    }

    @Unroll
    def 'settings the hub did not keep are named, never claimed: #label'() {
        given:
        roomHub(opts)

        when:
        Map result = run('config', [roomId: 1, config: config])

        then:
        !result.success
        result.partial == partial
        result.configNotLanded == lost
        result.configApplied == applied
        result.error.contains(text)

        where:
        label                | opts                     | config                             || partial | lost                       | applied     | text
        'values dropped'     | [on: true]               | [targetLevel: 40, logging: true]   || true    | ['targetLevel']            | ['logging'] | 'The hub did not store targetLevel. The save returned: status code: 500'
        'on, then dropped'   | [:]                      | [enabled: true, targetLevel: 40]   || true    | ['targetLevel']            | ['enabled'] | 'The hub did not store targetLevel.'
        'never turned on'    | [dead: true]             | [enabled: true, targetLevel: 40]   || null    | ['enabled', 'targetLevel'] | []          | 'The hub did not store enabled, targetLevel. The save returned: success:false without a reason'
        'never turned off'   | [on: true, dead: true]   | [enabled: false]                   || true    | ['enabled']                | []          | 'The hub did not store enabled.'
        'on, no answer'      | [silent: true]           | [enabled: true]                    || true    | ['enabled']                | []          | 'The room does not show enabled yet, and the hub may still be storing it. The save returned: Read timed out.'
        'unknown, stuck on'  | [stuck: true]            | [enabled: true, bogus: 1]          || true    | ['bogus']                  | ['enabled'] | 'Turning Room Occupancy Lighting off again failed, so it is on in room 1 with its default settings. The save returned: status code: 500, reason phrase: java.lang.StackOverflowError; busy.'
    }

    def 'enabled false turns the room off and is confirmed by the read-back'() {
        given:
        roomHub(on: true)

        when:
        Map result = run('config', [roomId: 1, config: [enabled: false]])

        then:
        result.success
        result.config == [:]
        result.previousConfig.appId == 25
        jsonPosts*.body == [[enabled: false]]

        and: 'the settings were saved to a file before the delete was sent'
        result.backup.backupKey == 'rm-rule_25_a'
        roomBackups == [[id: 25, reason: 'pre-delete', postsBefore: 0]]
    }

    @Unroll
    def 'the backup of a deleted room app turns its room on again with its settings (deleted by #tool)'() {
        given:
        settingsMap.enableWrite = true
        Map hub = roomHub(on: true, stores: true, realBackup: true)
        Map files = [:]
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> files.put(name, bytes) }
        script.metaClass.downloadHubFile = { String name -> files.get(name) }
        Map type = [namespace: 'hubitat', name: 'Room Occupancy Lighting']
        [25, 26].each { id ->
            pages['/installedapp/configure/json/' + id] = [app: [id: id, label: 'NA561 room', appType: type, parentAppId: 24], configPage: [name: 'mainPage', sections: []], settings: [offDelayMinutes: 7], childApps: []]
            pages['/installedapp/statusJson/' + id] = [appSettings: [[name: 'offDelayMinutes', type: 'number', value: '7']], appState: roomless ? [] : [[name: 'roomId', value: 1]]]
        }
        apps[24L] = [id: 24L, appType: [namespace: 'hubitat', name: 'Room Occupancy Lighting Parent']]
        apps[25L] = [id: 25L, appType: type, parentAppId: 24L]
        hub.config = hub.config + [offDelayMinutes: 7, targetLevel: 40]
        pages['/hub2/appsList'].apps << [data: [id: 24, name: 'Room Occupancy Lighting Parent', type: 'Room Occupancy Lighting Parent', user: false, hidden: false],
            children: [[data: [id: 25, name: 'NA561 room', type: 'Room Occupancy Lighting', user: false, hidden: false], children: []]]]

        when:
        Map off = tool == 'config' ? run('config', [roomId: 1, config: [enabled: false]]) : script.toolDeleteNativeApp([appId: 25, force: true, confirm: true])

        then:
        off.success == !(roomless && tool == 'config')

        when:
        if (tool != 'config') { hub.config = [:]; pages.remove('/installedapp/configure/json/25') }
        jsonPosts.clear()
        Map back = roomless ? null : script.toolRestoreItemBackup([backupKey: off.backup.backupKey, confirm: true])

        then: 'the room holds the saved settings, under the app the hub made for it'
        roomless || (back.success && back.restoredVia == 'roomConfig' && back.originalRuleId == 25 && back.ruleId == hub.config.appId)
        roomless || (hub.config.enabled && hub.config.offDelayMinutes == 7 && hub.config.targetLevel == 40)
        roomless || jsonPosts.every { it.path == '/app/roomOccupancyLighting/1/config' }

        and: 'an app whose room cannot be read is kept by config, and deleted with a settings-only backup by the delete tool'
        !roomless || (tool == 'config' ? off.error.contains("the app's state does not name its room") && off.note.contains('hub_delete_native_app(appId=25)') && jsonPosts.isEmpty() :
            off.backup.settingsOnly == true && off.note.contains("the app's state does not name its room") && off.note.contains("operation:'config'") && !off.note.contains('Add Built-In App'))

        where:
        [tool, roomless] << [['config', 'hub_delete_native_app'], [false, true]].combinations()
    }

    @Unroll
    def 'a room restore reports what it made, keeps a room app it did not make, and says how to go on: #label'() {
        given: 'a backup of app 20, which was disabled unless the row says otherwise; a disabled app reads enabled:false'
        settingsMap.enableWrite = true
        Map hub = roomHub(hubIs)
        List asked = []
        script.metaClass.toolSetAppDisabled = { Map args -> asked << args; refused ? [success: false, error: 'busy'] : [success: true] }
        Map snapshot = [schemaVersion: 1, ruleId: savedId, appType: 'app', appTypeName: 'Room Occupancy Lighting', roomConfig: [roomId: 1, appId: savedId, enabled: !wasDisabled, offDelayMinutes: 7],
            configJson: [app: [id: savedId, disabled: wasDisabled, appType: [namespace: 'hubitat', name: 'Room Occupancy Lighting']]]]

        when:
        Map back = script._rmRestoreFromBackup([fileName: 'f.json'], snapshot, true)

        then:
        back.success == ok
        back.recreated == made
        back.ruleId == (made == null ? null : 25)
        asked == (disables ? [[appId: 25, disabled: true]] : [])
        ok == false || hub.config.offDelayMinutes == 7
        text.every { (back.note ?: '').contains(it) }
        !(back.note ?: '').contains('config again')
        !refused || back.partial && back.error.contains('could not be disabled: busy')

        where:
        label                        | hubIs                      | savedId | wasDisabled | refused || ok    | made  | disables | text
        'room was off'               | [stores: true]             | 20      | true        | false   || true  | true  | true     | ['so it is disabled again']
        'disable refused'            | [stores: true]             | 20      | true        | true    || false | true  | true     | ['hub_set_app_disabled(appId=25, disabled=true)']
        'room was off, app enabled'  | [stores: true]             | 20      | false       | false   || true  | true  | false    | []
        'room already on, other app' | [on: true, stores: true]   | 20      | true        | false   || true  | false | false    | ['this restore did not disable']
        'the same app, enabled now'  | [on: true, stores: true]   | 25      | true        | false   || true  | false | false    | []
        'no answer to the switch-on' | [silent: true]             | 20      | true        | false   || false | null  | false    | ['repeat hub_restore_backup', 'A repeat that succeeds disables it again']
        'the hub refuses it'         | [dead: true]               | 20      | true        | false   || false | null  | false    | ['repeat hub_restore_backup']
        'on, but settings not kept'  | [:]                        | 20      | true        | false   || false | true  | false    | ['repeat hub_restore_backup', 'A repeat that succeeds disables it again', "operation:'config'"]
    }

    def 'a room restore whose read-back fails in a room that was on does not promise to disable the app'() {
        given:
        settingsMap.enableWrite = true
        Map hub = roomHub(on: true, stores: true)
        Closure read = pages['/app/roomOccupancyLighting/1/config']
        int reads = 0
        pages['/app/roomOccupancyLighting/1/config'] = { -> if (hub.rendered && ++reads > 1) throw new RuntimeException('Read timed out'); read() }

        when:
        Map back = script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 20, appType: 'app', appTypeName: 'Room Occupancy Lighting',
            roomConfig: [roomId: 1, offDelayMinutes: 7], configJson: [app: [id: 20, disabled: true]]], true)

        then:
        back.partial && back.previousConfig
        back.note.contains("this restore did not disable the room's app")
        !back.note.contains('A repeat that succeeds')
    }

    @Unroll
    def 'a repeated room restore disables the app the first try made: #label'() {
        given: 'a first try that fails after the room was turned on, or before the hub answers'
        settingsMap.enableWrite = true
        Map opts = [:] + first
        Map hub = roomHub(opts)
        List asked = []
        boolean busy = refused
        script.metaClass.toolSetAppDisabled = { Map args -> asked << args.appId; busy ? [success: false, error: 'busy'] : [success: true] }
        Closure restore = { String name, int room = 1 -> script._rmRestoreFromBackup([fileName: name], [ruleId: 20, appType: 'app', appTypeName: 'Room Occupancy Lighting',
            roomConfig: [roomId: room, offDelayMinutes: 7], configJson: [app: [id: 20, disabled: true]]], true) }
        Map other = between == 'other config' ? [enabled: true, appId: 27, offDelayMinutes: 5] : [:]
        script.metaClass.getRooms = { -> [[id: 1, name: 'NA561 room', deviceIds: []], [id: 2, name: 'NA561 other', deviceIds: []]] }
        pages['/installedapp/configure/json/27'] = [app: [id: 27], configPage: [name: 'mainPage', sections: []]]
        pages['/app/roomOccupancyLighting/2/config'] = { -> [success: true, config: other] }
        hubPosts(['/app/roomOccupancyLighting/1/config': hub.post,
                  '/app/roomOccupancyLighting/2/config': { Map body ->
                      other = (other ?: [appId: 27, offDelayMinutes: 5]) + (between == 'other config' ? body : [enabled: true])
                      [success: true, config: other]
                  }])

        when:
        Map failed = restore('f.json')
        asked.clear()
        busy = false
        opts.silent = false
        opts.stores = true
        if (late) hub.config = [enabled: true, appId: 25, offDelayMinutes: 5]
        if (between == 'other config') assert run('config', [roomId: 2, config: [offDelayMinutes: 9]]).configApplied == ['offDelayMinutes']
        if (between == 'other restore') assert restore('g.json', 2).configNotLanded == ['offDelayMinutes']
        if (between == 'config') run('config', [roomId: 1, config: [offDelayMinutes: 9]])
        if (between == 'enable') assert run('config', [roomId: 1, config: [enabled: true]]).changed == false
        Map back = restore(file)
        List disabled = asked.collect()
        Map after = restore(file)

        then: 'an app that was already there for another backup, or once the restore is finished, is not disabled'
        failed.success == false
        back.success && back.recreated == ours
        disabled == (ours ? [25] : [])
        after.success && after.recreated == false && asked == disabled

        where:
        label                     | first          | refused | late  | between  | file     || ours
        'settings not kept'       | [:]            | false   | false | null     | 'f.json' || true
        'disable refused'         | [stores: true] | true    | false | null     | 'f.json' || true
        'no answer to switch-on'  | [silent: true] | false   | true  | null     | 'f.json' || true
        'finished with config'    | [:]            | false   | false | 'config' | 'f.json' || false
        'kept on with config'     | [:]            | false   | false | 'enable' | 'f.json' || false
        'another room set'        | [:]            | false   | false | 'other config'  | 'f.json' || true
        'another room unfinished' | [:]            | false   | false | 'other restore' | 'f.json' || true
        'another backup'          | [:]            | false   | false | null     | 'g.json' || false
    }

    @Unroll
    def 'a disabled room app is left alone, because the hub resets its settings when it is sent enabled:true: #label'() {
        given:
        settingsMap.enableWrite = true
        Map hub = roomHub(on: true)
        hub.config = hub.config + [enabled: false, offDelayMinutes: 7]

        when:
        config ? run('config', [roomId: 1, config: config]) :
            script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 25, appType: 'app', appTypeName: 'Room Occupancy Lighting', roomConfig: [roomId: 1, enabled: true]], true)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('Room Occupancy Lighting app 25 of room 1 is disabled. Nothing was changed. Enable it with hub_set_app_disabled(appId=25, disabled=false)')
        jsonPosts.isEmpty()
        hub.config.offDelayMinutes == 7

        where:
        label      | config
        'settings' | [offDelayMinutes: 11]
        'on'       | [enabled: true]
        'off'      | [enabled: false]
        'restore'  | null
    }

    def 'a room restore with a setting the hub no longer has leaves the room off and says how to use the rest'() {
        given:
        Map hub = roomHub(stores: true)

        when:
        Map back = script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 25, appType: 'app', appTypeName: 'Room Occupancy Lighting', roomConfig: [roomId: 1, enabled: true, bogus: 1]], true)

        then:
        back.success == false
        back.error.contains('Unknown config key: bogus')
        back.note.contains("a saved setting no longer exists, or the hub does not accept a saved value, send the rest of the backup's roomConfig (hub_get_backup shows it) with hub_set_native_app(operation:'config')")
        hub.config == [:]
    }

    def 'a refused room restore says how to use the rest of the backup'() {
        given:
        roomHub(stores: true)

        when:
        script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 25, appType: 'app', appTypeName: 'Room Occupancy Lighting', roomConfig: [roomId: 1, enabled: true, selectedLightIds: [99]]], true)

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('No device has id 99')
        refused.message.contains("hub_set_native_app(operation:'config')")
        jsonPosts.isEmpty()
    }

    def 'a deleted room app is not created again from a backup without its room settings'() {
        given:
        Map hub = roomHub(stores: true)
        pages.remove('/installedapp/configure/json/25')
        apps[24L] = [id: 24L, appType: [namespace: 'hubitat', name: 'Room Occupancy Lighting Parent']]

        when:
        Map back = script._rmRestoreFromBackup([fileName: 'f.json'], [ruleId: 25, appType: 'app', appTypeName: 'Room Occupancy Lighting',
            configJson: [app: [id: 25, parentAppId: 24, appType: [namespace: 'hubitat', name: 'Room Occupancy Lighting']], settings: [offDelayMinutes: 7]]], true)

        then:
        back.success == false
        back.error == 'App 25 no longer exists and this backup does not hold its room settings, so it cannot recreate it. Nothing was created.'
        back.note.contains("operation:'config'")
        hub.config == [:]
        jsonPosts.isEmpty()
    }

    @Unroll
    def 'a room whose settings cannot be backed up is not turned off: #label'() {
        given:
        roomHub(on: true, noBackup: failure)

        when:
        Map result = run('config', [roomId: 1, config: [enabled: false]])

        then:
        !result.success && !result.partial
        result.error.contains(error)
        result.note.startsWith('Nothing was changed')
        !result.containsKey('previousConfig') && !result.containsKey('backup')
        jsonPosts.isEmpty()

        where:
        label              | failure                                                                    || error
        'settings unread'  | new IllegalStateException('App 25: its settings could not be read')         || 'was not turned off, because its settings could not be backed up: App 25: its settings could not be read'
        'file not written' | new IllegalArgumentException("Cannot save backup file 'x' for rule/app 25") || "could not be backed up: Cannot save backup file 'x'"
        'index unreadable' | new IllegalStateException('Backup index unavailable: timed out')           || 'Backup index unavailable: timed out'
    }

    @Unroll
    def 'a room that cannot be read back after a switch says which was sent: #config'() {
        given:
        roomHub(on: on)
        def page = pages['/app/roomOccupancyLighting/1/config']
        pages['/app/roomOccupancyLighting/1/config'] = { -> if (jsonPosts.size() == sent) throw new RuntimeException('Read timed out'); page.call() }

        when:
        Map result = run('config', [roomId: 1, config: config])

        then:
        !result.success && result.partial
        result.error.contains(text)
        result.previousConfig?.appId == held
        result.backup?.backupKey == (held ? 'rm-rule_25_a' : null)
        result.note.contains(retry)

        where:
        on    | config                    | sent || held | retry                | text
        true  | [enabled: false]          | 1    || 25   | 'the same arguments' | 'The request to turn it off was sent, but reading the room back failed: Read timed out'
        false | [enabled: true]           | 1    || null | 'the same arguments' | 'The request to turn it on was sent and no other setting, but'
        false | [enabled: true, bogus: 1] | 2    || null | 'only valid keys'    | 'Unknown config key: bogus. Valid: enabled,'
    }

    def 'a failed read of the app page before a save is named when the save is dropped'() {
        given:
        roomHub(on: true, stores: 'rendered')
        pages['/installedapp/configure/json/25'] = { -> throw new RuntimeException('page timed out') }

        when:
        Map result = run('config', [roomId: 1, config: [targetLevel: 40]])

        then:
        !result.success && result.partial
        result.configNotLanded == ['targetLevel']
        result.error.contains("The save returned: the app's page did not render first (page timed out)")
    }

    def 'an oversized config reply drops previousConfig, not the result'() {
        given:
        climateHub()
        pages['/app/climateSchedulerJson/19'].document.areas = [[id: 'x' * 130000]]

        when:
        Map result = run('config', [config: [areas: []]], 19)

        then:
        result.success && result.configApplied == ['areas']
        !result.containsKey('previousConfig')
        result.note == 'previousConfig was left out to fit the response limit.'
    }

    @Unroll
    def 'a room already #word is left alone'() {
        given:
        roomHub(on: on)

        when:
        Map result = run('config', [roomId: 1, config: [enabled: on]])

        then:
        result.success && result.changed == false
        result.note == "Room Occupancy Lighting is already ${word} in room 1; nothing was changed."
        jsonPosts.isEmpty()

        where:
        on << [true, false]
        word = on ? 'on' : 'off'
    }

    @Unroll
    def 'a Room Occupancy Lighting change is refused before any write: #label'() {
        given:
        roomHub(on: on)
        settingsMap.protectedAppIds = guarded

        when:
        run('config', [roomId: roomId, config: config])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(text)
        jsonPosts.isEmpty()

        where:
        label                 | on    | roomId | guarded | config                           || text
        'no such room'        | true  | 7      | []      | [enabled: true]                  || "No room has id '7'"
        'enabled as text'     | true  | 1      | []      | [enabled: 'yes']                 || 'config.enabled must be true or false'
        'a read-only key'     | true  | 1      | []      | [appId: 3, logging: true]        || 'Read-only config key: appId'
        'off with settings'   | true  | 1      | []      | [enabled: false, logging: true]  || 'so send it alone'
        'an unknown key'      | true  | 1      | []      | [bogus: 1]                       || 'Unknown config key: bogus. Valid: enabled, selectedLightIds,'
        'settings while off'  | false | 1      | []      | [targetLevel: 40]                || 'Room Occupancy Lighting is off in room 1'
        'protected child'     | true  | 1      | ['25']  | [logging: false]                 || 'App 25 is protected: cannot edit'
        'protected, off'      | true  | 1      | ['25']  | [enabled: false]                 || 'App 25 is protected: cannot delete'
        'protected parent'    | false | 1      | ['24']  | [enabled: true]                  || 'App 24 is protected: cannot create a child app under'
    }

    @Unroll
    def 'a room that cannot be read back says what was sent (before the save=#before)'() {
        given:
        roomHub(on: true)
        int reads = 0
        def page = pages['/app/roomOccupancyLighting/1/config']
        pages['/app/roomOccupancyLighting/1/config'] = { -> if (jsonPosts || (before && reads++)) throw new RuntimeException('Read timed out'); page.call() }

        when:
        Map result = run('config', [roomId: 1, config: [targetLevel: 40]])

        then:
        !result.success
        result.partial == (before ? null : true)
        result.error == error
        result.note.startsWith(before ? 'Nothing was changed.' : 'The change may be saved.')

        where:
        before || error
        false  || 'The settings were sent, but reading the room back failed: Read timed out. The save returned: status code: 500, reason phrase: java.lang.StackOverflowError'
        true   || 'Nothing was sent, but reading the room back failed: Read timed out'
    }

    @Unroll
    def 'a setting for a room already on is one save of its whole config, after its page was read (sent=#config)'() {
        given:
        Map hub = roomHub(on: true, stores: 'rendered')

        when:
        Map result = run('config', [roomId: 1, config: config])

        then:
        hub.rendered
        jsonTimeouts == [60]
        result.success && !result.note
        result.configApplied == config.keySet() as List
        result.previousConfig == [enabled: true, offDelayMinutes: 5].subMap(config.keySet())
        jsonPosts.size() == 1
        jsonPosts[0].body.offDelayMinutes == 7
        jsonPosts[0].body.dimLevelBeforeOff == 25

        where:
        config << [[offDelayMinutes: 7], [enabled: true, offDelayMinutes: 7]]
    }

    def 'an unknown key found only once the room is on turns it off again'() {
        given:
        Map hub = roomHub()

        when:
        Map result = run('config', [roomId: 1, config: [enabled: true, bogus: 1]])

        then:
        !result.success && !result.partial
        result.error.startsWith('Unknown config key: bogus. Valid: enabled, selectedLightIds,')
        result.error.endsWith('Room Occupancy Lighting was turned off again in room 1.')
        jsonPosts*.body == [[enabled: true], [enabled: false]]
        hub.config == [:]
    }

    def 'an unreadable app list stops turning a room on, since Protected apps cannot be checked'() {
        given:
        roomHub()
        pages['/hub2/appsList'] = [oops: true]

        when:
        Map result = run('config', [roomId: 1, config: [enabled: true]])

        then:
        !result.success && !result.partial
        result.error.contains('Protected apps could not be checked')
        jsonPosts.isEmpty()
    }

    @Unroll
    def 'turning a room off needs hub_delete_native_app: #label'() {
        given:
        roomHub(on: true)
        if (label == 'override') settingsMap.disabled_tools = ['hub_delete_native_app']
        else script.callerClient = [id: '2', label: 'phone']

        when:
        run('config', [roomId: 1, config: [enabled: false]])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.startsWith('Turning Room Occupancy Lighting off deletes its app, which needs hub_delete_native_app.')
        refused.message.contains(text)
        jsonPosts.isEmpty()

        cleanup:
        settingsMap.remove('disabled_tools')
        script.callerClient = null

        where:
        label      || text
        'override' || 'disabled in Advanced settings'
        'client'   || "is not enabled for client 'phone'"
    }

    @Unroll
    def 'a stored value counts as landed only when it says the same: #label'() {
        given:
        Map saved = climateDocument() + [areas: held]
        pages['/app/climateSchedulerJson/19'] = [document: climateDocument(), revision: 4, status: [:]]
        hubPosts(['/app/climateSchedulerJson/19': [success: true, document: saved, revision: 5]])

        expect:
        run('config', [config: [areas: sent]], 19).success == lands

        where:
        label             | sent                                       | held                                       || lands
        'keys reordered'  | [[id: 'a', limits: [low: 1, high: 2]]]     | [[limits: [high: 2, low: 1], id: 'a']]     || true
        'number as text'  | [[id: 'a', limits: [low: 1.0]]]            | [[id: 'a', limits: [low: 1]]]              || true
        'ids reordered'   | [[id: 'a', devices: [9, 3]]]               | [[id: 'a', devices: ['3', '9']]]           || true
        'null left out'   | [[id: 'a', note: null]]                    | [[id: 'a']]                                || true
        'nested change'   | [[id: 'a', limits: [low: 1]]]              | [[id: 'a', limits: [low: 2]]]              || false
        'areas reordered' | [[id: 'a'], [id: 'b']]                     | [[id: 'b'], [id: 'a']]                     || false
    }

    @Unroll
    def 'a type change drops every cached form of the app (save fails=#fails)'() {
        given:
        typeHub()
        if (fails) hubPosts(['/app/saveOrUpdateJson': [success: false, message: 'compile failed']])
        sharedMap('NATIVE_FORM_CONTEXTS')['other:caller'] = [appId: 23L, page: [name: 'mainPage']]
        sharedMap('NATIVE_FORM_CONTEXTS')['third:caller'] = [appId: 71L, page: [name: 'mainPage']]

        when:
        Map result = run('set_type', [appTypeId: 175], 23)

        then:
        result.success == !fails
        sharedMap('NATIVE_FORM_CONTEXTS').keySet() == ['third:caller'] as Set

        where:
        fails << [false, true]
    }
}
