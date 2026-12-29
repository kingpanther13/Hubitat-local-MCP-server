package server

import groovy.json.JsonOutput
import support.HubHttpException
import support.ToolSpecBase

/**
 * Spec for toolGetAppConfig (libraries/mcp-code-management-lib.groovy).
 * Gateway tool under hub_read_apps_code — executeTool() dispatches via case "hub_get_app_config".
 *
 * Covers:
 *  - Read master central gate (throws when disabled)
 *  - Missing appId validation (throws before HTTP)
 *  - Non-numeric appId validation (throws before HTTP)
 *  - pageName sanitization (throws on path-separator characters)
 *  - Golden path: single-page app with sections, inputs, child apps
 *  - pageName arg: URL includes the page segment
 *  - includeSettings=false (default): settings key absent, settingsNote present
 *  - includeSettings=true: settings key populated
 *  - includeStatus=true: appState, eventSubscriptions and scheduledJobs from the one App Status read,
 *    credential-named appState values masked; a failed status read leaves the page read standing
 *  - childAppGroups, and config (with configStatus) of a Climate Scheduler or Room Occupancy Lighting app: a failed read
 *    leaves a note, and past the response limit they are left out first
 *  - summary=true: identity-only fast path via /installedapp/json (pass-through + namespace + error paths)
 *  - Empty hub response: returns success=false
 *  - Unknown appId (hub returns {app:null}): 'missing app' fingerprint, success=false
 *  - Not-found 404/410 throw (deleted / mid-delete / install shell whose config page
 *    can't render): clean 'app not found (404)' degrade at warn, full + summary modes
 *  - HTML stripping: span tags removed from labels
 *  - controls: the form engine's controls for the page (button titles, control ids as controlId, navigation)
 *  - RM disabled actions: a paragraph with RM's red italic spans reads {text, disabled: [row text, ...]};
 *    the legend, *BROKEN* spans and non-RM apps stay out
 *  - mode inputs read their stored setting as value; pageNote on a page-name mismatch
 *
 * Each direct-call feature has a parallel "via dispatch" feature that fires
 * the same tool through {@code mcpDriver.callTool} so the production
 * envelope path (JSON-RPC parse → tools/call → executeTool routing → error
 * mapping → response wrapping) is covered alongside the unit-level tool
 * internals. Dispatch features are @Unroll'd across useGateways true/false.
 */
class ToolGetAppConfigSpec extends ToolSpecBase {

    // An exception that carries an HTTP status the way HttpResponseException does
    // (duck-typed via .response.status). hubInternalGet's mock responder can throw
    // this to drive the catch-block status-detection path. Mirrors the shape used in
    // HubInternalRetrySpec.FakeHttpException.
    private static class FakeHttpException extends RuntimeException {
        final def response
        FakeHttpException(int status) {
            super("HTTP ${status}")
            this.response = [status: status]
        }
    }

    // An app whose setting names are its developer's; makeAppConfigJson's default is a Rule Machine rule.
    private static String userAppConfigJson(Map overrides = [:]) {
        makeAppConfigJson([app: [id: 35, trueLabel: 'My App', label: 'My App', name: 'My App', disabled: false, installed: true, parentAppId: null,
                                 appType: [name: 'My App', namespace: 'user', system: false]]] + overrides)
    }

    // Canonical hub response for a simple single-page app.
    // Shape mirrors what /installedapp/configure/json/<id> actually returns
    // for legacy SmartApps (Rule Machine, Basic Rules, etc.).
    private static String makeAppConfigJson(Map overrides = [:]) {
        def base = [
            app: [
                id        : 35,
                trueLabel : 'My Rule',
                label     : 'My Rule',
                name      : 'Rule-5.1',
                disabled  : false,
                installed : true,
                parentAppId: null,
                appType: [
                    name     : 'Rule Machine',
                    namespace: 'hubitat',
                    author   : 'Hubitat',
                    category : 'Utility',
                    classLocation: 'builtin',
                    deprecated: false,
                    system   : true,
                    menu     : 'Automations',
                    documentationLink: null
                ]
            ],
            configPage: [
                name    : 'mainPage',
                title   : 'Rule Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Triggers',
                        input: [
                            [
                                name        : 'triggerDevice',
                                type        : 'capability.*',
                                title       : 'Which device triggers this rule?',
                                description : null,
                                multiple    : true,
                                required    : false,
                                defaultValue: 'Kitchen Switch',
                                options     : null
                            ]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [
                triggerDevice: 'Kitchen Switch',
                ruleEnable   : true
            ],
            childApps : [
                [id: 101, label: 'Sub Rule', name: 'Rule-5.1']
            ]
        ]
        // Merge overrides at top level
        overrides.each { k, v -> base[k] = v }
        storedSettings = base.settings instanceof Map ? base.settings : [:]
        return JsonOutput.toJson(withElements(base))
    }

    // The hub tags every page element: section inputs are element 'input', and a fixture body entry
    // without a tag is a paragraph.
    private static Map withElements(Map page) {
        (page.configPage instanceof Map ? page.configPage.sections : null)?.each { section ->
            if (!(section instanceof Map)) return
            (section.input ?: []).each { if (it instanceof Map && !it.element) it.element = 'input' }
            (section.body ?: []).each { if (it instanceof Map && !it.element) it.element = 'paragraph' }
        }
        page
    }

    // The settings of the configure page last served, so App Status answers with the same values.
    private static Map storedSettings = [:]

    def setup() { storedSettings = [:] }

    // /installedapp/statusJson/<id>: appSettings types every setting of the app, whichever page declares it, with its
    // value as text; a device picker's value is null and its ids are in deviceIdsForDeviceList.
    private void registerStatusJson(Map<String, String> types, int appId = 35, Map appType = null) {
        hubGet.register("/installedapp/statusJson/${appId}".toString()) { params ->
            JsonOutput.toJson([installedApp: [id: appId] + (appType ? [appType: appType] : [:]),
                               appSettings: types.collect { n, t ->
                                   def stored = storedSettings.get(n)
                                   boolean picker = t?.startsWith('capability')
                                   [name: n, type: t, value: picker ? null : stored?.toString(), multiple: false,
                                    deviceIdsForDeviceList: picker && stored instanceof List ? stored : []] },
                               appState: []])
        }
    }

    // -------------------------------------------------------------------------
    // Gate enforcement
    // -------------------------------------------------------------------------

    def "throws when Read tools are disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_app_config', [appId: 35])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns an isError validation result when Read tools disabled (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // Input validation (all must throw before any HTTP call)
    // -------------------------------------------------------------------------

    def "throws when appId is missing from args"() {
        given:
        settingsMap.enableRead = true
        // Do NOT register the endpoint; if HTTP fires the HubInternalGetMock throws,
        // exposing a different failure mode than the expected validation exception.

        when:
        script.toolGetAppConfig([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('appid is required')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns isError validation result envelope when appId is missing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [:])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toLowerCase().contains('appid is required')

        where:
        useGateways << [true, false]
    }

    def "throws when appId is blank string"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetAppConfig([appId: '   '])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('appid is required')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns isError validation result envelope when appId is blank (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: '   '])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toLowerCase().contains('appid is required')

        where:
        useGateways << [true, false]
    }

    def "throws when appId is non-numeric (no HTTP call made)"() {
        given:
        settingsMap.enableRead = true
        // Do NOT register the hub endpoint — if the code reaches HTTP before
        // validation, HubInternalGetMock will throw an unregistered-path error,
        // which would surface as a different failure than the expected IAE.

        when:
        script.toolGetAppConfig([appId: 'not-a-number'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('numeric')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns isError validation result envelope when appId is non-numeric (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 'not-a-number'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toLowerCase().contains('numeric')

        where:
        useGateways << [true, false]
    }

    def "throws when pageName contains a path separator"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetAppConfig([appId: 35, pageName: '../etc/passwd'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('pagename')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns isError validation result envelope when pageName contains a path separator (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, pageName: '../etc/passwd'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toLowerCase().contains('pagename')

        where:
        useGateways << [true, false]
    }

    def "throws when pageName contains a space"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetAppConfig([appId: 35, pageName: 'page name'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('pagename')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns isError validation result envelope when pageName contains a space (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, pageName: 'page name'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.toLowerCase().contains('pagename')

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // Sub-page links (issue #461)
    // -------------------------------------------------------------------------

    // Room Lighting's motion/illuminance inputs live on sub-pages; without the links in the
    // result an AI had no way to know those pages exist.
    def "page.hrefs lists the page's sub-page and external links with their summaries; a page with no links omits it"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [
            [element: 'paragraph', description: 'Set up Automation for the Lights in a Room'],
            [element: 'href', page: 'onMeansPage', title: 'Select Means to Activate Lights', description: 'Motion <b>active</b>'],
            [element: 'href', page: 'offMeansPage', title: '<b>Select Means to Turn Off Lights</b>', description: 'Click to set'],
            [element: 'href', url: 'https://docs.example/lights', title: 'Documentation'],
            [element: 'href', page: 'helpPage', url: 'https://docs.example/help', title: 'Help', description: 'Click to show']
        ]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Kitchen Lights', install: true, refreshInterval: null, sections: sections]])
        }
        hubGet.register('/installedapp/configure/json/36') { params -> makeAppConfigJson() }

        when:
        def linked = script.toolGetAppConfig([appId: 35])
        def unlinked = script.toolGetAppConfig([appId: 36])

        then:
        linked.page.hrefs == [[page: 'onMeansPage', title: 'Select Means to Activate Lights', description: 'Motion active'],
                              [page: 'offMeansPage', title: 'Select Means to Turn Off Lights'],
                              [url: 'https://docs.example/lights', title: 'Documentation'],
                              [url: 'https://docs.example/help', title: 'Help']]
        linked.page.sections[0].paragraphs == ['Set up Automation for the Lights in a Room']
        !unlinked.page.containsKey('hrefs')
    }

    // -------------------------------------------------------------------------
    // Golden path — single-page app
    // -------------------------------------------------------------------------

    def "golden path: returns app identity, sections, inputs, and child apps"() {
        given:
        settingsMap.enableRead = true

        and: 'hub returns a well-formed config page for app 35'
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson()
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then: 'top-level success'
        result.success == true

        and: 'app identity fields populated'
        result.app.id == 35
        result.app.label == 'My Rule'
        result.app.name == 'Rule-5.1'
        result.app.disabled == false

        and: 'page structure correct'
        result.page.name == 'mainPage'
        result.page.title == 'Rule Settings'
        result.page.sections.size() == 1
        result.page.sections[0].title == 'Triggers'
        result.page.sections[0].inputs.size() == 1
        result.page.sections[0].inputs[0].name == 'triggerDevice'
        result.page.sections[0].inputs[0].value == 'Kitchen Switch'

        and: 'child apps listed'
        result.childApps.size() == 1
        result.childApps[0].id == 101
        result.childApps[0].label == 'Sub Rule'

        and: 'appType carries the namespace and name of the type, built-in flag and declared menu tab, and nothing else (#5/#6, #575)'
        result.app.appType == [namespace: 'hubitat', name: 'Rule Machine', system: true, menu: 'Automations']

        and: 'endpoint field present for debugging'
        result.endpoint == '/installedapp/configure/json/35'
    }

    def "inputs read as form fields, with the page's child devices, mode restriction and components (#575)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                app: [id: 35, trueLabel: 'My Rule', label: 'My Rule', name: 'Rule-5.1', disabled: false, installed: true, parentAppId: null,
                      restrictedModes: ['1', '3'], appType: [name: 'Rule Machine', namespace: 'hubitat', system: true, menu: 'Automations']],
                modeMap: ['1': 'Day', '2': 'Evening', '3': 'Night'],
                childDevices: [[id: 7, name: 'Child <b>one</b>']],
                settings: [lights: ['7': 'Kitchen'], onDate: '2026-11-10'],
                configPage: [name: 'mainPage', title: 'Rule Settings', install: true, refreshInterval: null, sections: [[title: 'S', input: [], body: [
                    [element: 'input', name: 'lights', type: 'capability.switch', title: 'Lights', multiple: true, submitOnChange: true, description: 'Kitchen'],
                    [element: 'input', name: 'onDate', type: 'date', title: 'Date'],
                    [element: 'input', name: 'level', type: 'number', title: 'Level', range: '1..100', defaultValue: 50],
                    [element: 'input', name: 'pick', type: 'menu', title: 'Pick', options: ['a', 'b']],
                    [element: 'input', name: 'export', type: 'download-text', title: 'Export', filename: 'rule.json', filecontent: '{"a":1}'],
                    [element: 'component', name: 'schedule-grid', title: 'Schedule', description: '<i>grid</i>']
                ]]]]
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def inputs = result.page.sections[0].inputs.collectEntries { [(it.name): it] }

        then:
        result.success
        inputs.lights.value == ['7'] && inputs.lights.submitOnChange && inputs.lights.selected == [[value: '7', label: 'Kitchen']]
        and: 'computed, not passed through: a menu input submits on pick without the key, a date input does not'
        inputs.pick.submitOnChange == true
        !inputs.onDate.submitOnChange
        and:
        inputs.onDate.value == '2026-11-10' && inputs.onDate.valueSource == 'stored'
        inputs.level.value == 50 && inputs.level.valueSource == 'default' && inputs.level.range == '1..100'
        inputs.export.filename == 'rule.json' && inputs.export.value == '{"a":1}' && inputs.export.supported == false
        result.page.sections[0].components == [[name: 'schedule-grid', title: 'Schedule', description: 'grid']]
        result.childDevices == [[id: 7, name: 'Child one']]
        result.app.restrictedModes == [[value: '1', label: 'Day'], [value: '3', label: 'Night']]
    }

    def "a page with more inputs than a form workflow caches still reads every value"() {
        given:
        settingsMap.enableRead = true
        def inputs = (1..260).collect { [name: "f${it}".toString(), type: 'text', title: "Field ${it}".toString()] }
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([settings: [f1: 'one', f260: 'last'], configPage: [name: 'mainPage', title: 'Big', install: true, refreshInterval: null,
                sections: [[title: 'S', input: inputs, body: []]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def read = result.page.sections[0].inputs.collectEntries { [(it.name): it] }

        then:
        !result.containsKey('formError')
        read.size() == 260
        read.f1.value == 'one' && read.f260.value == 'last'
    }

    def "label and mode page elements read as the app's own name and mode fields; an input in body and input reads once"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                app: [id: 35, trueLabel: 'My App', label: 'My App', name: 'Community App', disabled: false, installed: true, parentAppId: null,
                      restrictedModes: ['2'], appType: [name: 'Community App', namespace: 'acme', system: false]],
                modeMap: ['1': 'Day', '2': 'Night'],
                settings: [note: 'kept'],
                configPage: [name: 'mainPage', title: 'Main', install: true, refreshInterval: null, sections: [[title: 'S',
                    input: [[element: 'input', name: 'note', type: 'text', title: 'Note']],
                    body: [[element: 'input', name: 'note', type: 'text', title: 'Note'],
                           [element: 'label', title: 'Name this app'], [element: 'mode', title: 'Only in modes']]]]]
            ])
        }

        when:
        def inputs = script.toolGetAppConfig([appId: 35]).page.sections[0].inputs

        then:
        inputs*.name == ['note', 'label', 'mode[mode]']
        inputs[0].value == 'kept'
        inputs[1].value == 'My App' && inputs[1].type == 'text'
        inputs[2].value == ['2'] && inputs[2].options == [[value: '1', label: 'Day'], [value: '2', label: 'Night']]
        inputs.every { !it.containsKey('appField') && !it.containsKey('sidecars') }
    }

    def "a community parent's create button is listed in unsupported, not dropped"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Main', install: true, refreshInterval: null, sections: [[title: 'S', input: [], body: [
                [element: 'app', name: 'childRules', appName: 'Community Rule', namespace: 'acme', title: '+ Add New Rule']]]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.unsupported == [[label: 'app', reason: 'A form cannot drive this page element.']]
        !allControls(result).any { it.kind == 'create_child' }
    }

    def "appType.menu is null when the app type declares no menu"() {
        given:
        settingsMap.enableRead = true

        and: 'hub returns an app whose appType omits the menu key'
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson(app: [
                id        : 35,
                trueLabel : 'My Rule',
                label     : 'My Rule',
                name      : 'Rule-5.1',
                disabled  : false,
                installed : true,
                parentAppId: null,
                appType: [
                    name     : 'Community App',
                    namespace: 'acme',
                    author   : 'Third Party',
                    system   : false
                ]
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then: 'menu surfaces as null (no invented default) and system reflects community'
        result.success == true
        result.app.appType.system == false
        result.app.appType.menu == null
    }

    def "a mode input reads its stored setting as its value, as the form engine does"() {
        given:
        settingsMap.enableRead = true

        and: 'a type="mode" input renders no value; the page JSON stores it in settings[name]'
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                settings: [mode1Override: ['1', '3']],
                configPage: [name: 'ModeOptions', title: 'Mode Options', install: false, refreshInterval: null, sections: [
                    [title: 'Override 1', input: [
                        [name: 'mode1Override', type: 'mode', title: 'Mode', description: null, multiple: true, required: false],
                        [name: 'mode2Override', type: 'mode', title: 'Mode', description: null, multiple: true, required: false]
                    ], body: []]
                ]]
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def inputs = result.page.sections[0].inputs

        then: 'the stored list is the value; an unset mode input reads null from its default; no side list or note'
        result.success == true
        inputs.find { it.name == 'mode1Override' }.value == ['1', '3']
        def unsetMode = inputs.find { it.name == 'mode2Override' }
        unsetMode.value == null
        unsetMode.valueSource == 'default'
        !result.containsKey('modeInputs')
        !result.containsKey('modeInputsNote')
    }

    def "a page input reads its stored setting over the code default; a device input reads its stored ids and labels"() {
        given:
        settingsMap.enableRead = true

        and: 'the page JSON carries only the code defaultValue; the stored values are in settings[name]'
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                settings: [debugLogging: 'true', flagOn: 'false', logLevel: 'debug', origLabel: 'Kitchen', lights: ['12': 'Lamp']],
                configPage: [name: 'mainPage', title: 'Main', install: true, refreshInterval: null, sections: [
                    [title: 'S', input: [
                        [name: 'debugLogging', type: 'bool', title: 'Debug', defaultValue: false],
                        [name: 'flagOn', type: 'bool', title: 'On', defaultValue: true],
                        [name: 'logLevel', type: 'enum', title: 'Level', defaultValue: 'error', options: ['error', 'debug']],
                        [name: 'origLabel', type: 'text', title: 'Label'],
                        [name: 'retries', type: 'number', title: 'Retries', defaultValue: 3],
                        [name: 'lights', type: 'capability.switch', title: 'Lights', defaultValue: true, description: 'Lamp']
                    ], body: []]
                ]]
            ])
        }

        when:
        def inputs = script.toolGetAppConfig([appId: 35]).page.sections[0].inputs.collectEntries { [(it.name): it] }

        then: 'stored values win; an unset input shows its default; the device input reads its ids with their labels'
        inputs.debugLogging.value == 'true'
        inputs.flagOn.value == 'false'
        inputs.logLevel.value == 'debug'
        inputs.origLabel.value == 'Kitchen'
        inputs.retries.value == 3
        inputs.lights.value == '12'
        inputs.lights.selected == [[value: '12', label: 'Lamp']]
        inputs.lights.description == 'Lamp'
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns app identity, sections, inputs, child apps (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.app.id == 35
        inner.app.label == 'My Rule'
        inner.app.name == 'Rule-5.1'
        inner.app.disabled == false
        inner.page.name == 'mainPage'
        inner.page.title == 'Rule Settings'
        inner.page.sections.size() == 1
        inner.page.sections[0].title == 'Triggers'
        inner.page.sections[0].inputs.size() == 1
        inner.page.sections[0].inputs[0].name == 'triggerDevice'
        inner.page.sections[0].inputs[0].value == 'Kitchen Switch'
        inner.childApps.size() == 1
        inner.childApps[0].id == 101
        inner.childApps[0].label == 'Sub Rule'
        inner.endpoint == '/installedapp/configure/json/35'

        where:
        useGateways << [true, false]
    }

    def "golden path: hub endpoint includes pageName segment when supplied"() {
        given:
        settingsMap.enableRead = true

        and: 'hub endpoint must include the pageName path segment'
        boolean correctPathCalled = false
        hubGet.register('/installedapp/configure/json/35/prefPkgModify') { params ->
            correctPathCalled = true
            makeAppConfigJson()
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, pageName: 'prefPkgModify'])

        then:
        result.success == true
        correctPathCalled == true
        result.endpoint == '/installedapp/configure/json/35/prefPkgModify'
    }

    // HPM's prefSettings renders only through its href; a direct read returns prefOptions (live, C-7).
    def "pageNote names the page the hub rendered instead of pageName and the form tool that reaches it"() {
        given:
        settingsMap.enableRead = true
        def page = { String name -> [name: name, title: 'Package Manager', install: true, refreshInterval: null, sections: []] }
        hubGet.register('/installedapp/configure/json/35/prefSettings') { params ->
            makeAppConfigJson([app: [id: 35, label: 'HPM', name: 'Hubitat Package Manager', disabled: false, installed: true,
                                     appType: [name: 'Hubitat Package Manager', namespace: 'dcm.hpm']], configPage: page('prefOptions')])
        }
        hubGet.register('/installedapp/configure/json/35/selectActions') { params -> makeAppConfigJson([configPage: page('mainPage')]) }
        hubGet.register('/installedapp/configure/json/35/prefOptions') { params -> makeAppConfigJson([configPage: page('prefOptions')]) }

        when:
        def hpm = script.toolGetAppConfig([appId: 35, pageName: 'prefSettings'])
        def rule = script.toolGetAppConfig([appId: 35, pageName: 'selectActions'])
        def same = script.toolGetAppConfig([appId: 35, pageName: 'prefOptions'])

        then:
        hpm.pageNote == "The hub rendered 'prefOptions' instead of 'prefSettings'; this app reaches that page only through its own link: open it with hub_set_native_app(operation:'form') and activate the href."
        rule.pageNote.startsWith("The hub rendered 'mainPage' instead of 'selectActions';")
        rule.pageNote.contains("hub_set_rule(operation:'form')")
        !same.containsKey('pageNote')
    }

    def "configPageError passes through the page's own error"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, error: 'For input string: "updateRule"', sections: []]])
        }
        hubGet.register('/installedapp/configure/json/36') { params -> makeAppConfigJson() }

        expect:
        script.toolGetAppConfig([appId: 35]).configPageError == 'For input string: "updateRule"'
        !script.toolGetAppConfig([appId: 36]).containsKey('configPageError')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch includes pageName segment in endpoint (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        boolean correctPathCalled = false
        hubGet.register('/installedapp/configure/json/35/prefPkgModify') { params ->
            correctPathCalled = true
            makeAppConfigJson()
        }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, pageName: 'prefPkgModify'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        correctPathCalled == true
        inner.endpoint == '/installedapp/configure/json/35/prefPkgModify'

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // HTML stripping
    // -------------------------------------------------------------------------

    def "HTML span tags in app label are stripped from the response"() {
        given:
        settingsMap.enableRead = true

        def jsonWithHtml = makeAppConfigJson([
            app: [
                id       : 42,
                trueLabel: '<span style="color:green">Colored Rule</span>',
                label    : 'Colored Rule (raw)',
                name     : 'Rule-5.1',
                disabled : false,
                installed: true,
                parentAppId: null,
                appType  : null
            ]
        ])
        hubGet.register('/installedapp/configure/json/42') { params -> jsonWithHtml }

        when:
        def result = script.toolGetAppConfig([appId: 42])

        then:
        result.success == true
        result.app.label == 'Colored Rule'
        !result.app.label.contains('<span')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch strips HTML span tags from app label (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def jsonWithHtml = makeAppConfigJson([
            app: [
                id       : 42,
                trueLabel: '<span style="color:green">Colored Rule</span>',
                label    : 'Colored Rule (raw)',
                name     : 'Rule-5.1',
                disabled : false,
                installed: true,
                parentAppId: null,
                appType  : null
            ]
        ])
        hubGet.register('/installedapp/configure/json/42') { params -> jsonWithHtml }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 42])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.app.label == 'Colored Rule'
        !inner.app.label.contains('<span')

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // includeSettings flag
    // -------------------------------------------------------------------------

    def "includeSettings=false (default): settings key absent, settingsNote present when count > 0"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson()
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        result.containsKey('settingsKeyCount')
        result.settingsKeyCount > 0
        !result.containsKey('settings')
        result.settingsNote != null
        result.settingsNote.contains('includeSettings=true')

        and: 'no settings are returned, so the setting-type read is skipped'
        !hubGet.calls.any { it.path.startsWith('/installedapp/statusJson/') }
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch with includeSettings=false omits settings key (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.containsKey('settingsKeyCount')
        inner.settingsKeyCount > 0
        !inner.containsKey('settings')
        inner.settingsNote != null
        inner.settingsNote.contains('includeSettings=true')

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // includeStatus flag
    // -------------------------------------------------------------------------

    // statusJson as the hub serves it: appState is a LIST of {name, value} rows.
    private void registerAppStatus(List appState, int appId = 35) {
        hubGet.register("/installedapp/statusJson/${appId}".toString()) { params ->
            JsonOutput.toJson([installedApp: [id: appId], appSettings: [],
                               eventSubscriptions: [[deviceId: 12, name: 'switch', handler: 'handler']],
                               scheduledJobs: [[handler: 'poll', nextRunTime: '2026-11-20T10:00:00+0000']],
                               appState: appState])
        }
    }

    def "includeStatus=true returns appState, eventSubscriptions and scheduledJobs, credential-named values hidden at any depth"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'paused', value: false],
                           [name: 'apiKey', value: 'secret-api-key'],
                           [name: 'allLocalVars', value: [counter: [type: 'integer', value: 3], doorCode: [type: 'string', value: '4321']]],
                           [name: 'lv_doorCode', value: [type: 'string', value: '4321']],
                           [name: 'history', value: [[when: 1, alarmPin: '9999'], 'plain']],
                           [name: 'batches', value: [[[apiKey: 'nested-api-key']], 'plain']],
                           // App Status returns a state toggle as a Boolean, so the string is text and stays masked.
                           [name: 'authToken', value: 'true'],
                           [name: 'creds', value: [apiKey: 'false']],
                           [name: 'useToken', value: true]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.success == true
        result.eventSubscriptions == [[deviceId: 12, name: 'switch', handler: 'handler']]
        result.scheduledJobs == [[handler: 'poll', nextRunTime: '2026-11-20T10:00:00+0000']]
        result.appState.find { it.name == 'paused' }.value == false
        result.appState.find { it.name == 'apiKey' }.value == '***redacted (password)***'
        result.appState.find { it.name == 'allLocalVars' }.value.counter == [type: 'integer', value: 3]
        result.appState.find { it.name == 'allLocalVars' }.value.doorCode == '***redacted (password)***'
        result.appState.find { it.name == 'lv_doorCode' }.value == '***redacted (password)***'
        result.appState.find { it.name == 'history' }.value == [[when: 1, alarmPin: '***redacted (password)***'], 'plain']
        result.appState.find { it.name == 'batches' }.value == [[[apiKey: '***redacted (password)***']], 'plain']
        result.appState.find { it.name == 'authToken' }.value == '***redacted (password)***'
        result.appState.find { it.name == 'creds' }.value == [apiKey: '***redacted (password)***']
        result.appState.find { it.name == 'useToken' }.value == true
        and: 'a row masked by name, whole or nested, is marked; a plain row carries no key'
        ['apiKey', 'allLocalVars', 'lv_doorCode', 'history', 'batches', 'authToken', 'creds'].every { n -> result.appState.find { it.name == n }.redacted == true }
        ['paused', 'useToken'].every { n -> !result.appState.find { it.name == n }.containsKey('redacted') }
        result.statusRedactionNote.contains('***redacted (password)***')
        !JsonOutput.toJson(result).contains('4321') && !JsonOutput.toJson(result).contains('secret-api-key')
        !JsonOutput.toJson(result).contains('nested-api-key')
        hubGet.calls.count { it.path == '/installedapp/statusJson/35' } == 1
    }

    // Live (C-7): a rule local whose value was a URL with token= came back in clear in appState while settings masked it.
    def "includeStatus masks a secret URL query value and a URL password in appState strings, nested ones too"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'allLocalVars', value: [note: [type: 'string', value: 'http://x.invalid/?token=QTOK333']]],
                           [name: 'endpoint', value: 'http://user:UPW444@h/x'],
                           [name: 'plainUrl', value: 'http://192.0.2.1:8080/x?mode=on']])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])
        Map state = result.appState.collectEntries { [(it.name): it.value] }
        Map rows = result.appState.collectEntries { [(it.name): it] }

        then:
        state.allLocalVars.note.value == 'http://x.invalid/?token=***redacted (password)***'
        state.endpoint == 'http://user:***redacted (password)***@h/x'
        rows.allLocalVars.redacted == true
        rows.endpoint.redacted == true
        rows.plainUrl == [name: 'plainUrl', value: 'http://192.0.2.1:8080/x?mode=on']
        !JsonOutput.toJson(result).contains('QTOK333') && !JsonOutput.toJson(result).contains('UPW444')
    }

    def "includeStatus hides a lock code in the state's action text, also one the settings no longer hold"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([appState: [[name: 'actionTable', value: "deleteCode(3, '735102') on Front door"], [name: 'lampText', value: 'setColorTemperature(2700) on Lamp']],
                appSettings: lock ? [[name: 'myCapab.1', type: 'enum', value: 'Lock'], [name: 'cCmd.1', type: 'enum', value: 'deleteCode'], [name: 'cpVal2.1', type: 'text', value: '12']] : [],
                eventSubscriptions: [], scheduledJobs: []])
        }

        when:
        def state = script.toolGetAppConfig([appId: 35, includeStatus: true]).appState.collectEntries { [(it.name): it.value] }

        then:
        state.actionTable == "deleteCode(3, '${lock ? '***redacted (password)***' : '735102'}') on Front door"
        state.lampText == 'setColorTemperature(2700) on Lamp'

        where:
        lock << [true, false]
    }

    // Live: with Hide access tokens on and Hide credentials off, allLocalVars.accessToken.value read in clear while the
    // page's locals paragraph in the same response read the access-token marker.
    @spock.lang.Unroll
    def "an accessToken local nested in appState follows Hide access tokens whatever the credentials setting (credentials=#credentials)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = credentials
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'allLocalVars', value: [accessToken: [type: 'string', value: 'N3LOCALTOK'], counter: [type: 'integer', value: 3]]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])
        Map row = result.appState.find { it.name == 'allLocalVars' }

        then:
        row.value.accessToken == expected
        row.value.counter == [type: 'integer', value: 3]
        row.redacted == true
        !JsonOutput.toJson(result).contains('N3LOCALTOK')

        where:
        credentials || expected
        false       || [type: 'string', value: '***redacted (access token)***']
        true        || '***redacted (access token)***'
    }

    def "hub_get_app_config via dispatch keeps an accessToken local nested in appState out of the response with only Hide access tokens on"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'allLocalVars', value: [accessToken: [type: 'string', value: 'N3LOCALTOK']]]])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeStatus: true])

        then:
        response.result.isError != true
        mcpDriver.parseInner(response).appState.find { it.name == 'allLocalVars' }.value.accessToken == [type: 'string', value: '***redacted (access token)***']
        !response.toString().contains('N3LOCALTOK')
    }

    def "a URL password in a setting is masked in settings and in the page text"() {
        given:
        settingsMap.enableRead = true
        String url = 'http://user:USERPW888@192.0.2.1/x?mode=on'
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: "GET ${url} then".toString()]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections],
                               settings: ['httper.1': url]])
        }
        registerStatusJson(['httper.1': 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.settings['httper.1'] == 'http://user:***redacted (password)***@192.0.2.1/x?mode=on'
        result.page.sections[0].paragraphs[0] == 'GET http://user:***redacted (password)***@192.0.2.1/x?mode=on then'
        !JsonOutput.toJson(result).contains('USERPW888')
        result.settingsRedactionNote.contains("the password in a URL's user:password@")
    }

    def "includeStatus masks session cookies, bearer strings and psw names, and judges nested keys and rows by their names"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'hubSecurityCookie', value: 'JSESSIONID=abc123'],
                           [name: 'hubSecurityCookieExpiry', value: 1700000000000L],
                           [name: 'sessionId', value: 'sess-1'],
                           [name: 'bearerAuth', value: 'Bearer xyz'],
                           [name: 'mqttPsw', value: 'psw-1'],
                           [name: 'lock', value: [code: '2468', battery: 90]],
                           [name: 'users', value: [[name: 'apiKey', value: 'row-api-key'], [name: 'mode', value: 'Home']]],
                           [name: 'lockCodes', value: ['1': [name: 'Guest', code: '1357']]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])
        Map state = result.appState.collectEntries { [(it.name): it.value] }

        then: 'a live login is masked; metadata about it is not'
        ['hubSecurityCookie', 'sessionId', 'bearerAuth', 'mqttPsw'].every { state[it] == '***redacted (password)***' }
        state.hubSecurityCookieExpiry == 1700000000000L

        and: "a bare code is judged after its parent's name, a {name, value} row by its name, and a secret-named map whole"
        state.lock == [code: '***redacted (password)***', battery: 90]
        state.users == [[name: 'apiKey', value: '***redacted (password)***'], [name: 'mode', value: 'Home']]
        state.lockCodes == '***redacted (password)***'
        !JsonOutput.toJson(result).contains('2468') && !JsonOutput.toJson(result).contains('1357') && !JsonOutput.toJson(result).contains('row-api-key')
    }

    // Live (C-7): a rule's page prints its local variables as a table whose text runs together, so a local masked in
    // appState still came back in clear in page.sections[].paragraphs.
    def "a value masked in appState is masked in the page text too, even run together with other words"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [
            [element: 'paragraph', description: 'NameTypeValuePrivate BooleanBooleantrue%value%Value0e2eSessionCookieStringe2e-cookie-value']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections]])
        }
        registerAppStatus([[name: 'allLocalVars', value: [value: [type: 'integer', value: 0], e2eSessionCookie: [type: 'string', value: 'e2e-cookie-value']]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState.find { it.name == 'allLocalVars' }.value.e2eSessionCookie == '***redacted (password)***'
        result.page.sections[0].paragraphs == ['NameTypeValuePrivate BooleanBooleantrue%value%Value0e2eSessionCookieString***redacted (password)***']
        !JsonOutput.toJson(result).contains('e2e-cookie-value')
        hubGet.calls.count { it.path == '/installedapp/statusJson/35' } == 1
    }

    // Live (C-7): a local holding a URL prints in the control's locals table too, where its secret query value is
    // masked as the same URL is in settings, though no credential-named value was masked elsewhere.
    def "a URL local's secret query value is masked in a control's title"() {
        given:
        settingsMap.enableRead = true
        String table = '<table class="mdl-data-table"><tr><td>e2eNote</td><td>String</td><td>http://x.invalid/?token=QTOK9</td></tr></table>'
        def sections = [[title: '', input: [[element: 'input', name: 'localVars', type: 'button', title: table]], body: []]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections]])
        }
        script.metaClass._nrState = { Long id -> [:] }
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> [e2eNote: [type: 'string', value: 'http://x.invalid/?token=QTOK9']] }] as Expando }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        !JsonOutput.toJson(result).contains('QTOK9')
        allControls(result).find { it.name == 'localVars' }.title.contains('?token=***redacted (password)***')
    }

    // Live (C-7): the rule page's locals table also rides in a control's title as HTML, and the page prints it whether
    // or not includeStatus read the app's state.
    @spock.lang.Unroll
    def "a Rule Machine rule's credential-named local is masked in page text and control titles (includeStatus=#withStatus)"() {
        given:
        settingsMap.enableRead = true
        String table = '<style>.mdl-data-table tbody tr:hover{background-color:inherit}</style><table class="mdl-data-table"><tr><td>e2eSessionCookie</td><td>String</td><td>e2e-cookie-value</td></tr></table>'
        def sections = [[title: '', input: [[element: 'input', name: 'localVars', type: 'button', title: table]], body: [
            [element: 'paragraph', description: 'NameTypeValuePrivate BooleanBooleantrue%value%Value0e2eSessionCookieStringe2e-cookie-value']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections]])
        }
        registerAppStatus([[name: 'paused', value: false]])
        script.metaClass._nrState = { Long id -> [:] }
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> [e2eSessionCookie: [type: 'string', value: 'e2e-cookie-value'], count: [type: 'integer', value: 12345]] }] as Expando }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: withStatus])
        String text = JsonOutput.toJson(result)

        then:
        !text.contains('e2e-cookie-value')
        result.page.sections[0].paragraphs == ['NameTypeValuePrivate BooleanBooleantrue%value%Value0e2eSessionCookieString***redacted (password)***']
        allControls(result).find { it.name == 'localVars' }.title.endsWith('e2eSessionCookieString***redacted (password)***')

        where:
        withStatus << [false, true]
    }

    private Map pageWithLocals(String paragraph, Map locals) {
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: paragraph]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections]])
        }
        registerAppStatus([[name: 'paused', value: false]])
        script.metaClass._nrState = { Long id -> [:] }
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> locals }] as Expando }
        [:]
    }

    // Live: with Hide access tokens on, the token stayed in the title, which is a key of the buttons map.
    @spock.lang.Unroll
    def "an access token in a plain button's title is hidden through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        pageWithLocals(script.buttonLink('1.0.false', 'x', '', 'doAct', 'Send GET to: http://h/api?access_token=TITLETOK9', '15px'), [:])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        mcpDriver.parseInner(response).buttons == ['Send GET to: http://h/api?access_token=***redacted (access token)***': ['1.0.false||doAct']]
        !response.toString().contains('TITLETOK9')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "includeHtml returns the page's HTML with a stored password and a credential-named local masked (useGateways=#useGateways)"() {
        given: 'the page prints the password fully escaped, with only some characters escaped, with a letter as a number, and as it is'
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        String secret = "a&b<c\"d'e"
        String html = "<b onclick=\"x()\">pw a&amp;b&lt;c&quot;d&#39;e and ${secret} and a&amp;b&lt;c\"d'e and a&#x26;&#98;&lt;c\"d'e, local HUNTER2LOCAL</b>"
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'pw', type: 'password', title: 'Password'], [element: 'paragraph', description: html]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections], settings: [pw: secret]])
        }
        registerAppStatus([[name: 'paused', value: false]])
        script.metaClass._nrState = { Long id -> [:] }
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> [apiKey: [type: 'string', value: 'HUNTER2LOCAL']] }] as Expando }

        when:
        String kept = mcpDriver.parseInner(mcpDriver.callTool('hub_get_app_config', [appId: 35, includeHtml: true])).page.sections[0].paragraphs[0]
        String plain = mcpDriver.parseInner(mcpDriver.callTool('hub_get_app_config', [appId: 35])).page.sections[0].paragraphs[0]

        then:
        kept == '<b onclick="x()">pw ' + (['***redacted (password)***'] * 4).join(' and ') + ', local ***redacted (password)***</b>'
        !plain.contains('<b') && !plain.contains('HUNTER2LOCAL')

        where:
        useGateways << [true, false]
    }

    // Live: a local named accessToken was masked in hub_get_rule but printed in clear in this page's locals table.
    @spock.lang.Unroll
    def "a Rule Machine rule's accessToken local follows Hide access tokens in the page text (redactAccessTokens=#tokens)"() {
        given:
        settingsMap.redactAccessTokens = tokens
        pageWithLocals('NameTypeValueaccessTokenStringN16LOCALTOK', [accessToken: [type: 'string', value: 'N16LOCALTOK']])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].paragraphs == [tokens ? 'NameTypeValueaccessTokenString***redacted (access token)***' : 'NameTypeValueaccessTokenStringN16LOCALTOK']

        where:
        tokens << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch masks an accessToken local in the page text (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        pageWithLocals('NameTypeValueaccessTokenStringN16LOCALTOK', [accessToken: [type: 'string', value: 'N16LOCALTOK']])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.result.isError != true
        mcpDriver.parseInner(response).page.sections[0].paragraphs == ['NameTypeValueaccessTokenString***redacted (access token)***']
        !response.toString().contains('N16LOCALTOK')

        where:
        useGateways << [true, false]
    }

    // Live: a pin of 1234 replaced first left hunter***redacted (password)*** of a password hunter1234.
    def "a short hidden value inside a longer one cannot leave the longer one's rest in the page text"() {
        given:
        pageWithLocals('pinString1234passwordStringhunter1234', [pin: [type: 'string', value: '1234'], password: [type: 'string', value: 'hunter1234']])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].paragraphs == ['pinString***redacted (password)***passwordString***redacted (password)***']
    }

    // Live: with both Hide settings on, an HTTP action's cb?accessToken=TOK1 read cb?***redacted (password)***=TOK1 (and
    // access_token=TOK2 read access_***redacted (password)***=TOK2): a masked lv_ row's name was collected as a hidden
    // value and replaced before the access-token pass could see the parameter. Its type word was masked everywhere too.
    @spock.lang.Unroll
    def "only a masked local's value is hidden in the page text, so a URL access token is masked as one (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        Map locals = [accessToken: [type: 'string', value: 'R16LOCA'], token: [type: 'string', value: 'R16LOCB']]
        pageWithLocals('GET http://192.0.2.1/cb?accessToken=TOK1&mode=on and http://192.0.2.1/cb?access_token=TOK2&mode=on NameTypeValuetokenstringR16LOCB', locals)
        registerAppStatus([[name: 'lv_accessToken', value: [name: 'accessToken', type: 'string', value: 'R16LOCA']],
                           [name: 'lv_token', value: [name: 'token', type: 'string', value: 'R16LOCB']], [name: 'allLocalVars', value: locals]])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeStatus: true])
        def inner = mcpDriver.parseInner(response)

        then:
        inner.page.sections[0].paragraphs == ['GET http://192.0.2.1/cb?accessToken=***redacted (access token)***&mode=on and http://192.0.2.1/cb?access_token=***redacted (access token)***&mode=on NameTypeValuetokenstring***redacted (password)***']
        ['TOK1', 'TOK2', 'R16LOCA', 'R16LOCB'].every { !response.toString().contains(it) }

        where:
        useGateways << [true, false]
    }

    // Live: a secret parameter after ; or # stayed in clear while one after ? or & was masked (the page reader decodes &amp;).
    def "a secret URL parameter after a semicolon, a hash or an ampersand is masked in the page text"() {
        given:
        pageWithLocals('GET http://h/x;apikey=SEMI1 then http://h/x#token=HASH1 then http://h/x?a=1&amp;api_key=AMP1&amp;mode=on', [:])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].paragraphs == ['GET http://h/x;apikey=***redacted (password)*** then http://h/x#token=***redacted (password)*** then http://h/x?a=1&api_key=***redacted (password)***&mode=on']
    }

    def "a value masked in settings is masked in the page text too"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Broker login: brokerPwd=hunter22 (saved)']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            userAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections], settings: [brokerPassword: 'hunter22']])
        }
        registerStatusJson([brokerPassword: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.settings.brokerPassword == '***redacted (password)***'
        result.page.sections[0].paragraphs == ['Broker login: brokerPwd=***redacted (password)*** (saved)']
    }

    // Live: a community app's paragraph quoting its password input came back in clear unless includeSettings was set.
    def "the default call masks a stored secret the page prints, without returning settings"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'brokerPw', type: 'password', title: 'Password'],
            [element: 'paragraph', description: 'Broker login: S3CRETPW, key APIKEY99, count 1234']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [brokerPw: 'S3CRETPW', apiKey: 'APIKEY99', count: 1234]])
        }
        registerStatusJson([brokerPw: 'password', apiKey: 'text', count: 'number'])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)***, key ***redacted (password)***, count 1234']
        !result.containsKey('settings')
        !result.containsKey('pageTextNote')
    }

    // Live: the configure page leaves another page's inputs untyped, so a password under an ordinary name was not
    // searched for in the page text.
    @spock.lang.Unroll
    def "settings another page declares are masked in the page text by their App Status types (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'echo: true; login OFFPAGE77; count 1234']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [authToken2: 'true', broker: 'OFFPAGE77', count: '1234']])
        }
        registerStatusJson([authToken2: 'text', broker: 'password', count: 'number'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then:
        result.page.sections[0].paragraphs == ['echo: ***redacted (password)***; login ***redacted (password)***; count 1234']
        hubGet.calls.count { it.path.toString().startsWith('/installedapp/statusJson') } == 1

        where:
        flags << [[:], [includeSettings: true], [includeStatus: true]]
    }

    def "page text falls back to setting names, and says so, when App Status cannot be read (#label)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'key APIKEY99, login OFFPAGE77, toggle true']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            userAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [apiKey: 'APIKEY99', broker: 'OFFPAGE77', usePassword: 'true']])
        }
        hubGet.register('/installedapp/statusJson/35', responder)

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then: 'one failed read serves the settings and the page text, and a hidden "true" leaves the notes as written'
        result.page.sections[0].paragraphs == ['key ***redacted (password)***, login OFFPAGE77, toggle ***redacted (password)***']
        result.pageTextNote.contains('a password among them can show') && result.pageTextNote.contains("a toggle's true or false can read as hidden")
        result.settingsNote.startsWith('Raw settings withheld')
        hubGet.calls.count { it.path.toString().startsWith('/installedapp/statusJson') } == 1

        where:
        label            | responder
        'read fails'     | { params -> throw new IllegalStateException('hub busy') }
        'no settings'    | { params -> '{"installedApp":{"id":35}}' }
    }

    @spock.lang.Unroll
    def "a page that types every setting, or Hide off, reads no App Status (#label)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = hide
        def sections = [[title: '', input: [[name: 'note', type: 'text', title: 'Note']], body: []]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections], settings: settings])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        !result.containsKey('pageTextNote')
        !hubGet.calls.any { it.path.toString().startsWith('/installedapp/statusJson') }

        where:
        label              | hide  | settings
        'all typed'        | true  | [note: 'x', picker: ['12'], empty: '']
        'Hide is off'      | false | [note: 'x', broker: 'OFFPAGE77']
    }

    // A rule's setting name says nothing, so one App Status does not type could be a password: the map is withheld.
    @spock.lang.Unroll
    def "a credential-named setting App Status does not type withholds a rule's settings, not a user app's (#name)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([app: [id: 35, label: 'A', trueLabel: 'A', name: name, installed: true, appType: [name: name, namespace: namespace]],
                               configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: []], settings: [authToken: 'UNTYPED77']])
        }
        registerStatusJson([note: 'text'], 35, [namespace: namespace, name: name])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        !JsonOutput.toJson(result).contains('UNTYPED77')
        result.containsKey('settings') == !withheld
        (result.settingsNote?.contains('carries no type for authToken') ?: false) == withheld

        where:
        namespace | name              | withheld
        'hubitat' | 'Rule-5.1'        | true
        'hubitat' | 'Button Rule-5.1' | true
        'user'    | 'My App'          | false
    }

    // Live: a text input with options was taken for a choice, so a password it repeated read in clear.
    def "a hidden value is masked in a text input that carries options, and a choice keeps its value"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', body: [], input: [[name: 'mirror', type: 'text', title: 'Mirror', options: ['1', '2']],
                                                      [name: 'pick', type: 'enum', title: 'Pick', options: ['OFFPAGE77', '2']]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [mirror: 'OFFPAGE77', pick: 'OFFPAGE77', broker: 'OFFPAGE77']])
        }
        registerStatusJson([mirror: 'text', pick: 'enum', broker: 'password'])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].inputs.collectEntries { [(it.name): it.value] } == [mirror: '***redacted (password)***', pick: 'OFFPAGE77']
    }

    def "includeStatus masks a rule's local named like a token position"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35, appType: [namespace: 'hubitat', name: 'Rule-5.1']], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: [[name: 'allLocalVars', value: ['valToken.1': [type: 'string', value: 'VTLOCAL1'], apiKey: [type: 'string', value: 'VTLOCAL1']]], [name: 'apiKey', value: 'VTLOCAL1'],
                                          [name: 'lv_valToken.1', value: [name: 'valToken.1', type: 'string', value: 'VTLOCAL1']]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        !JsonOutput.toJson(result).contains('VTLOCAL1')
        result.appState.every { it.redacted == true }
    }

    // Live: the configure page returns toggles as strings, and one declared on another page has no type here, so its
    // "true" was collected as a secret and masked in every sentence the page printed.
    @spock.lang.Unroll
    def "a credential-named toggle's true or false is not masked in the page text (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [[name: 'debugLogging', type: 'bool', title: 'Debug'], [name: 'note', type: 'text', title: 'Note']],
            body: [[element: 'paragraph', description: 'Returns true or false; key APIKEY99, PIN 13']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [debugLogging: 'true', note: 'false', redactCredentials: 'true', redactAccessTokens: 'false', apiKey: 'APIKEY99', alarmPin: '13']])
        }
        registerStatusJson([debugLogging: 'bool', note: 'text', redactCredentials: 'bool', redactAccessTokens: 'bool', apiKey: 'text', alarmPin: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then: 'a real secret beside them, a short PIN included, is still masked'
        result.page.sections[0].paragraphs == ['Returns true or false; key ***redacted (password)***, PIN ***redacted (password)***']
        result.page.sections[0].inputs.collectEntries { [(it.name): it.value.toString()] } == [debugLogging: 'true', note: 'false']

        where:
        flags << [[:], [includeSettings: true], [includeStatus: true]]
    }

    def "the word true is masked in a password or credential-named text setting"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> userAppConfigJson([settings: [brokerPw: 'true', authToken: 'true']]) }
        registerStatusJson([brokerPw: 'password', authToken: 'text'])

        expect:
        script.toolGetAppConfig([appId: 35, includeSettings: true]).settings == [brokerPw: '***redacted (password)***', authToken: '***redacted (password)***']
    }

    // Live: a toggle beside a credential holding the same word read as the marker.
    def "a toggle's value reads as stored when a secret on the page holds the same word"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [[name: 'usePassword', type: 'bool', title: 'Use'], [name: 'lockPin', type: 'text', title: 'PIN']],
            body: [[element: 'paragraph', description: 'PIN is true']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            userAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [usePassword: 'true', lockPin: 'true']])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].inputs.collectEntries { [(it.name): it.value.toString()] } == [usePassword: 'true', lockPin: '***redacted (password)***']
        result.page.sections[0].paragraphs == ['PIN is ***redacted (password)***']
    }

    // Live: the 2 in a Set Variable "Token" action read as a secret, and masked the 2 in unrelated text too.
    @spock.lang.Unroll
    def "a Rule Machine token position reads as stored and masks nothing (#flags)"() {
        given:
        settingsMap.enableRead = true
        String summary = "Set out635 with token(2) delimited by ',' from 'variable: src635"
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: summary], [element: 'paragraph', description: "Log: 'step 2 of 12 done'"]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections],
                               settings: ['valToken.1': '2', 'valStringOp.1': 'Token']])
        }
        registerStatusJson(['valToken.1': 'number', 'valStringOp.1': 'enum'], 35, [namespace: 'hubitat', name: 'Rule-5.1'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then:
        result.page.sections[0].paragraphs == [summary, "Log: 'step 2 of 12 done'"]
        !flags.includeSettings || result.settings['valToken.1'] == '2'

        where:
        flags << [[:], [includeSettings: true], [includeStatus: true]]
    }

    // Only a rule's settings skip the name test: another app's valToken.1 can hold a real token.
    @spock.lang.Unroll
    def "another app's valToken setting stays masked (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [[name: 'valToken.1', type: 'text', title: 'Token']], body: [[element: 'paragraph', description: 'Using vt-live-7c3a']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([app: [id: 35, trueLabel: 'My App', label: 'My App', name: 'My App', disabled: false, installed: true, parentAppId: null,
                                     appType: [name: 'My App', namespace: 'user', system: false]],
                               configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: ['valToken.1': 'vt-live-7c3a']])
        }
        registerStatusJson(['valToken.1': 'text'], 35, [namespace: 'user', name: 'My App'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then:
        result.page.sections[0].inputs.find { it.name == 'valToken.1' }.value == '***redacted (password)***'
        result.page.sections[0].paragraphs == ['Using ***redacted (password)***']
        !flags.includeSettings || result.settings['valToken.1'] == '***redacted (password)***'

        where:
        flags << [[:], [includeSettings: true]]
    }

    // Live: a page that throws on its stored password renders no inputs, so neither the page nor the setting's name said
    // it was one, and the default call returned it in configPageError.
    def "a page error quoting a stored password is masked by its App Status type (#label)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections,
                                            error: 'java.lang.NumberFormatException: For input string: "R18SECRETPW" on line 9'],
                               settings: known])
        }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appState: [], appSettings: [[name: 'brokerPw', type: 'password', value: statusValue],
                [name: 'boom', type: 'bool', value: true]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.configPageError == 'java.lang.NumberFormatException: For input string: "***redacted (password)***" on line 9'
        !JsonOutput.toJson(result).contains('R18SECRETPW')

        where:
        label                                        | sections | known                                  | statusValue
        'App Status carries the value'               | []       | [boom: true]                           | 'R18SECRETPW'
        'the value comes from the page settings'     | []       | [brokerPw: 'R18SECRETPW', boom: true]  | null
        'a page that rendered no sections'           | null     | [brokerPw: 'R18SECRETPW']              | 'R18SECRETPW'
    }

    // App Status types the Token action's position as a number; on a rule it is no credential, so the error keeps it.
    def "a Rule Machine page error keeps a token position App Status carries"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([app: [id: 35, trueLabel: 'My Rule', label: 'My Rule', name: 'Rule-5.1', disabled: false, installed: true, parentAppId: null,
                                     appType: [name: 'Rule-5.1', namespace: 'hubitat', system: true]],
                               configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: [],
                                            error: 'java.lang.NumberFormatException: For input string: "2" on line 9'],
                               settings: [boom: true]])
        }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35, appType: [namespace: 'hubitat', name: 'Rule-5.1']], appState: [],
                               appSettings: [[name: 'valToken.1', type: 'number', value: '2'], [name: 'boom', type: 'bool', value: true]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.configPageError == 'java.lang.NumberFormatException: For input string: "2" on line 9'
    }

    def "a page error is masked as far as it can be when App Status cannot be read, and the log says so"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: [],
                                            error: 'bad http://u:PW77@h.example/'], settings: [:]])
        }
        hubGet.register('/installedapp/statusJson/35') { params -> throw new IllegalStateException('hub busy') }
        List warned = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warned << message }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.configPageError == 'bad http://u:***redacted (password)***@h.example/'
        result.configPageErrorNote.startsWith('Stored secrets could not be checked against this error text (App Status unreadable: hub busy)')
        warned.any { it.contains('stored secrets could not be checked against the page error') && it.contains('hub busy') }
    }

    // Live: with a password temp, the control id temperatureSensor came back as ***redacted (password)***eratureSensor.
    def "a stored password is masked in display text only, never in an id, name, page name or option value (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: 'temp setup', input: [[name: 'pw', type: 'password', title: 'Password'],
            [name: 'temperatureSensor', type: 'enum', title: 'temp sensor', options: [[temperature: 'temp probe']], value: 'temperature']],
            body: [[element: 'paragraph', description: 'Broker login: temp (saved), temperature 21'],
            [element: 'href', page: 'tempPage', title: 'Open temp']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'tempPage0', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [pw: 'temp', temperatureSensor: 'temperature']])
        }
        registerStatusJson([pw: 'password', temperatureSensor: 'enum'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)
        def inputs = result.page.sections[0].inputs

        then:
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)*** (saved), ***redacted (password)***erature 21']
        result.page.sections[0].title == '***redacted (password)*** setup'
        inputs*.name == ['pw', 'temperatureSensor']
        inputs[1].title == '***redacted (password)*** sensor'
        inputs[1].options == [[value: 'temperature', label: '***redacted (password)*** probe']]
        inputs[1].value == 'temperature'
        result.page.name == 'tempPage0'
        result.page.hrefs[0].page == 'tempPage'
        result.page.hrefs[0].title == 'Open ***redacted (password)***'
        result.controls == null || !JsonOutput.toJson(allControls(result)*.name).contains('redacted')

        where:
        flags << [[:], [includeStatus: true], [includeSettings: true]]
    }

    // Live: a button named temperatureSensor kept its name but its controlId read ***redacted (password)***eratureSensor||.
    def "a button whose name holds a stored password keeps its controlId and name; its title is masked"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'pw', type: 'password', title: 'Password'],
            [element: 'input', name: 'temperatureSensor', type: 'button', title: 'Read temp']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections], settings: [pw: 'temp']])
        }

        when:
        def control = allControls(script.toolGetAppConfig([appId: 35])).find { it.name == 'temperatureSensor' }

        then:
        control.controlId == 'temperatureSensor||'
        control.title == 'Read ***redacted (password)***'
    }

    // Live: a text input holding the password (note = "login hunter42 here") and an external link carrying it in a
    // non-secret parameter both came back in clear.
    def "a text input's value and an external link's URL that print a stored password are masked (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'brokerPw', type: 'password', title: 'Password'],
            [element: 'input', name: 'note', type: 'text', title: 'Note'],
            [element: 'href', url: 'https://broker.example/login?u=me&next=hunter42', title: 'Open broker']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [brokerPw: 'hunter42', note: 'login hunter42 here']])
        }
        registerStatusJson([brokerPw: 'password', note: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then:
        result.page.sections[0].inputs.find { it.name == 'note' }.value == 'login ***redacted (password)*** here'
        result.page.hrefs[0].url == 'https://broker.example/login?u=me&next=***redacted (password)***'
        !JsonOutput.toJson(result.page).contains('hunter42')

        where:
        flags << [[:], [includeStatus: true], [includeSettings: true]]
    }

    def "a choice input's value equal to a short secret, and a picked device id equal to one, are kept"() {
        given: 'pin and the enum value are both pw1; pinCode and the picked device id are both 13'
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'pw', type: 'password', title: 'Password'],
            [element: 'input', name: 'pinCode', type: 'text', title: 'PIN'],
            [element: 'input', name: 'preset', type: 'enum', title: 'Preset', options: [[pw1: 'First'], [pw2: 'Second']]],
            [element: 'input', name: 'gone', type: 'enum', title: 'No longer offered', options: ['a', 'b']],
            [element: 'input', name: 'lights', type: 'capability.switch', title: 'Lights', multiple: true],
            [element: 'paragraph', description: 'PIN 13 and pw1 set']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            userAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [pw: 'pw1', pinCode: '13', preset: 'pw1', gone: 'pw1', lights: ['13': 'Porch']]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def inputs = result.page.sections[0].inputs.collectEntries { [(it.name): it] }

        then:
        result.page.sections[0].paragraphs == ['PIN ***redacted (password)*** and ***redacted (password)*** set']
        inputs.preset.value == 'pw1'
        inputs.preset.options*.value == ['pw1', 'pw2']
        inputs.gone.value == '***redacted (password)***'
        inputs.lights.value == ['13']
        inputs.lights.selected == [[value: '13', label: 'Porch']]
    }

    // Live: a 3-character password pw1 came back in clear even with includeSettings.
    def "a short stored password is masked as a whole word only (#flags)"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'input', name: 'pw', type: 'password', title: 'Password'],
            [element: 'paragraph', description: 'Broker login: pw1 (saved); pw12 and xpw1 stay']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [pw: 'pw1']])
        }
        registerStatusJson([pw: 'password'])

        when:
        def result = script.toolGetAppConfig([appId: 35] + flags)

        then:
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)*** (saved); pw12 and xpw1 stay']

        where:
        flags << [[:], [includeStatus: true], [includeSettings: true]]
    }

    def "the default call leaves an off-page setting that holds no free text alone, whatever its name"() {
        given: 'an off-page lock-code device picker holding a device id that the page also prints'
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Device 12345 and key APIKEY99']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [lockCodeDevices: ['12345'], apiKey: 'APIKEY99']])
        }
        registerStatusJson([lockCodeDevices: 'capability.lockCodes', apiKey: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].paragraphs == ['Device 12345 and key ***redacted (password)***']
    }

    def "includeStatus runs eventSubscriptions and scheduledJobs through the same masking before any truncation"() {
        given: 'the live subscription shape, plus one whose data an app filled with a credential-named map'
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        Map live = [filter: 'true', handler: 'switchHandler', name: 'switch', subscriptionData: '3', type: 'DEVICE', typeId: 12, typeName: 'Kitchen']
        Map url = live + [subscriptionData: 'http://x.test/hook?token=SUBTOK&room=den', type: 'LOCATION', typeId: null, typeName: null]
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], appState: [],
                               eventSubscriptions: [live, live + [subscriptionData: [apiKey: 'sub-api-key']], url, live + [subscriptionData: [authToken: 'false']]],
                               // Map data is judged as appState is: a credential-named "true" is text, not a toggle.
                               scheduledJobs: [[handler: 'poll', data: [token: 'job-token']], [handler: 'poll2', data: [apiKey: 'true']]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.eventSubscriptions[0] == live
        result.eventSubscriptions[1].subscriptionData == [apiKey: '***redacted (password)***']
        result.eventSubscriptions[2].subscriptionData == 'http://x.test/hook?token=***redacted (password)***&room=den'
        !JsonOutput.toJson(result).contains('SUBTOK')
        result.eventSubscriptions[3].subscriptionData == [authToken: '***redacted (password)***']
        result.scheduledJobs == [[handler: 'poll', data: [token: '***redacted (password)***']], [handler: 'poll2', data: [apiKey: '***redacted (password)***']]]
        !JsonOutput.toJson(result).contains('sub-api-key') && !JsonOutput.toJson(result).contains('job-token')
    }

    // hub_list_rules and the toggles need only the lifecycle flags, so nothing else of the app's state is copied or masked.
    def "the flag-only status read keeps paused, stopped and private and nothing else"() {
        given:
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: [[name: 'paused', value: true], [name: 'stopped', value: false], [name: 'private', value: 'true'],
                                          [name: 'apiKey', value: 'k'], [name: 'allLocalVars', value: [a: 1]]]])
        }
        hubGet.register('/installedapp/statusJson/36') { params -> JsonOutput.toJson([installedApp: [id: 36]]) }

        expect:
        script._appStatusFlagsRead(35) == [appStateMissing: false, appState: [[name: 'paused', value: true], [name: 'stopped', value: false], [name: 'private', value: 'true']]]
        script._appStatusFlagsRead(36) == [appStateMissing: true, appState: []]
    }

    def "a gone app's status page (the hub answers 404) reads as an empty page, and any other failure still throws"() {
        given:
        hubGet.register('/installedapp/statusJson/37') { params -> throw new HubHttpException(404) }
        hubGet.register('/installedapp/statusJson/38') { params -> throw new HubHttpException(500, 'Server Error') }

        expect:
        script._rmFetchStatusJson(37) == [:]
        script._appStatusFlagsRead(37) == [appStateMissing: true, appState: []]

        when:
        script._rmFetchStatusJson(38)

        then:
        def e = thrown(HubHttpException)
        e.response.status == 500
    }

    def "a password-typed App Status setting is masked whatever its name"() {
        given:
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appState: [], eventSubscriptions: [], scheduledJobs: [],
                               appSettings: [[name: 'loginField', type: 'password', value: 'pw-1', deviceIdsForDeviceList: []],
                                             [name: 'greeting', type: 'text', value: 'hello', deviceIdsForDeviceList: []]]])
        }

        when:
        List rows = script._appStatusRead(35).appSettings

        then:
        rows.find { it.name == 'loginField' }.value == '***redacted (password)***'
        rows.find { it.name == 'greeting' }.value == 'hello'
    }

    private Map stateRead(List rows, Map args) {
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35, label: 'Piston'], appSettings: [], eventSubscriptions: [], scheduledJobs: [], appState: rows])
        }
        script.toolGetAppConfig([appId: 35] + args)
    }

    def "stateKeys returns the stored entry when the names it does not find would fill the response"() {
        when:
        def result = stateRead([[name: 'present', value: 'ok']], [stateKeys: ['present'] + (1..1600).collect { "missing${it}".padRight(64, 'x') }])

        then:
        result.appState == [[name: 'present', value: 'ok']]
        result.stateKeysNotFound.size() == 100
        result.stateKeysNotFoundTotal == 1600
        script._responseFitsSizeLimits(result, 0)
    }

    def "stateKeys reads the named entries alone, masked, and names the ones the app does not store"() {
        when:
        def result = stateRead([[name: 'small', value: [a: 1]], [name: 'mqttPassword', value: 'hunter22secret'], [name: 'other', value: 'no']], [stateKeys: ['mqttPassword', 'small', 'nope']])

        then:
        result.success
        result.appLabel == 'Piston'
        result.appState == [[name: 'mqttPassword', value: '***redacted (password)***', redacted: true], [name: 'small', value: [a: 1]]]
        result.stateKeysNotFound == ['nope']
        result.statusRedactionNote.contains('Hide passwords')
        !result.containsKey('nextCursor')
        !result.containsKey('page')
        !hubGet.calls.any { it.path.startsWith('/installedapp/configure') }
    }

    @spock.lang.Unroll
    def "a #kind state value too long for one response comes in parts that join to the stored value"() {
        given:
        script.metaClass._responseSizeLimitBytes = { -> 9000 }
        List rows = [[name: 'first', value: 1], [name: 'piston', value: value], [name: 'last', value: 2]]
        List seen = []
        String joined = ''
        def cursor = null

        when:
        for (int i = 0; i < 40; i++) {
            Map read = stateRead(rows, [stateKeys: ['first', 'piston', 'last']] + (cursor == null ? [:] : [cursor: cursor]))
            assert read.success && script._toolResultEnvelopeBytes(read) <= 9000
            read.appState.each { row ->
                seen << row.name
                if (row.valuePart != null) { assert row.valueOffset == joined.length() && row.valueFormat == format; joined += row.valuePart }
            }
            cursor = read.nextCursor
            if (cursor == null) break
        }

        then:
        cursor == null
        seen.unique() == ['first', 'piston', 'last']
        seen.size() >= 3
        (format == 'json' ? new groovy.json.JsonSlurper().parseText(joined) : joined) == value

        where:
        kind   | format | value
        'text' | 'text' | ('a "q" \\ \n \uD83D\uDE00' * 900)
        'map'  | 'json' | [chunks: (1..20).collect { [id: it, text: 'say "hi" ' * 150] }]
    }

    def "a cursor keeps its place when the app drops an entry between two reads"() {
        given:
        script.metaClass._responseSizeLimitBytes = { -> 9000 }
        List keys = ['first', 'piston', 'last']
        List rows = [[name: 'first', value: 1], [name: 'piston', value: 'x' * 9000], [name: 'last', value: 2]]
        def opened = stateRead(rows, [stateKeys: keys])

        when: 'the entry already read is gone'
        def next = stateRead(rows.drop(1), [stateKeys: keys, cursor: opened.nextCursor])

        then:
        opened.nextCursor == '1:0:0'
        next.appState*.name == ['piston']
        next.stateKeysNotFound == ['first']

        when: 'the entry being read is gone'
        def gone = stateRead([rows[2]], [stateKeys: keys, cursor: next.nextCursor])

        then:
        !gone.success
        gone.error.contains('changed piston')

        when: 'the entry after it is gone'
        def end = stateRead(rows.take(2), [stateKeys: keys, cursor: next.nextCursor])

        then:
        end.appState*.name == ['piston']
        !end.containsKey('nextCursor')
    }

    def "no part of a long value cuts through a masked access token"() {
        given: 'masked tokens so close together that most cuts would hit one'
        script.metaClass._responseSizeLimitBytes = { -> 9000 }
        settingsMap.redactAccessTokens = true
        List rows = [[name: 'urls', value: (1..900).collect { "/a?access_token=secret${it}&n=${it}" }.join(' ')]]
        String joined = ''
        def cursor = null
        int parts = 0

        when: 'each part is sent through the masking every response gets'
        while (parts++ < 60) {
            Map read = script._redactAccessTokens(stateRead(rows, [stateKeys: ['urls']] + (cursor == null ? [:] : [cursor: cursor])))
            assert read.appState[0].valueOffset == joined.length()
            joined += read.appState[0].valuePart
            cursor = read.nextCursor
            if (cursor == null) break
        }

        then:
        parts > 5
        joined == (1..900).collect { "/a?access_token=***redacted (access token)***&n=${it}" }.join(' ')
    }

    def "a state value that changed between two parts is refused instead of joined"() {
        given:
        script.metaClass._responseSizeLimitBytes = { -> 9000 }
        String cursor = stateRead([[name: 'piston', value: 'x' * 20000]], [stateKeys: ['piston']]).nextCursor

        when:
        def result = stateRead([[name: 'piston', value: 'y' * 20000]], [stateKeys: ['piston'], cursor: cursor])

        then:
        !result.success
        result.error.contains('changed piston')
        result.note.contains('start again without cursor')
    }

    def "stateKeys fails when the app stores none of the names or its status cannot be read"() {
        expect:
        with(stateRead([[name: 'a', value: 1]], [stateKeys: ['nope']])) { !success; error.contains('no entry named nope') }

        when: 'the hub answers for an id it has no app for'
        hubGet.register('/installedapp/statusJson/35') { params -> '{}' }
        def missing = script.toolGetAppConfig([appId: 35, stateKeys: ['a']])

        then:
        !missing.success
        missing.error == 'The hub returned no stored state for app 35: it may not exist'

        when:
        hubGet.register('/installedapp/statusJson/35') { params -> throw new IOException('hub busy') }
        def unread = script.toolGetAppConfig([appId: 35, stateKeys: ['a']])

        then:
        !unread.success
        unread.error.contains('hub busy')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch refuses #args"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/statusJson/35') { params -> JsonOutput.toJson([installedApp: [id: 35], appSettings: [], appState: [[name: 'a', value: 1]]]) }

        expect:
        mcpDriver.callTool('hub_get_app_config', [appId: 35] + args).toString().contains(message)

        where:
        args                                   || message
        [cursor: '0:5:1']                      || 'cursor goes with stateKeys only'
        [stateKeys: []]                        || 'non-empty list'
        [stateKeys: [5]]                       || 'non-empty list'
        [stateKeys: ['a'], cursor: 'junk']     || 'nextCursor of the previous'
        [stateKeys: ['a'], cursor: '4:0:0']    || 'past the last'
    }

    def "a state value masked in an oversized status is still masked in the page text after the status is trimmed"() {
        given:
        settingsMap.enableRead = true
        script.metaClass._responseSizeLimitBytes = { -> 12000 }
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Broker login: hunter22secret (saved)']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections]])
        }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: [[name: 'piston', value: 'x' * 20000], [name: 'mqttPassword', value: 'hunter22secret']]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.statusTruncated == true
        result.appState == [[name: 'piston'], [name: 'mqttPassword']]
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)*** (saved)']
        !JsonOutput.toJson(result).contains('hunter22secret')
    }

    def "a state value is still masked in the page text when fitting the status drops appState entirely"() {
        given:
        settingsMap.enableRead = true
        script.metaClass._responseSizeLimitBytes = { -> 12000 }
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Broker login: hunter22secret (saved)']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections]])
        }
        List rows = (1..400).collect { [name: "pistonVariable${it}".padRight(48, 'x'), value: 'v'] } + [[name: 'mqttPassword', value: 'hunter22secret']]
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [], appState: rows])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        !result.containsKey('appState')
        result.appStateTotal == 401
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)*** (saved)']
        !JsonOutput.toJson(result).contains('hunter22secret')
    }

    @spock.lang.Unroll
    def "an access token masked in appState is masked in the page text too (redactAccessTokens=#tokens, redactCredentials=#credentials)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactAccessTokens = tokens
        settingsMap.redactCredentials = credentials
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Endpoint key tok-abc-12345 (copy it)']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections]])
        }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: [[name: 'accessToken', value: 'tok-abc-12345']]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.page.sections[0].paragraphs == [tokens ? 'Endpoint key ***redacted (access token)*** (copy it)' : 'Endpoint key tok-abc-12345 (copy it)']

        where:
        tokens | credentials
        true   | true
        true   | false
        false  | true
    }

    def "a failed status read is not repeated in the same call, and its note is unchanged"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> throw new IOException('status timeout') }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true, includeStatus: true])

        then:
        result.success == true
        hubGet.calls.count { it.path == '/installedapp/statusJson/35' } == 1
        !result.containsKey('appState')
        result.statusNote == "The app's status page could not be read (status timeout), so appState, eventSubscriptions and scheduledJobs are omitted. Retry; the rest of this read is unaffected."
        result.settingsNote.contains('withheld')
    }

    def "a sub-page link's page name is kept when a masked value appears in it"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: 'Broker login: hunter22 (saved)'],
                                                     [element: 'href', page: 'hunter22Page', title: 'Open hunter22']]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections], settings: [brokerPassword: 'hunter22']])
        }
        registerStatusJson([brokerPassword: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.page.sections[0].paragraphs == ['Broker login: ***redacted (password)*** (saved)']
        result.page.hrefs[0].page == 'hunter22Page'
        result.page.hrefs[0].title == 'Open ***redacted (password)***'
    }

    def "includeSettings and includeStatus together read the status page once"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], eventSubscriptions: [], scheduledJobs: [], appState: [[name: 'paused', value: false]],
                               appSettings: [[name: 'triggerDevice', type: 'capability.*', value: null], [name: 'ruleEnable', type: 'bool', value: true]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true, includeStatus: true])

        then:
        result.settings == [triggerDevice: 'Kitchen Switch', ruleEnable: true]
        result.appState == [[name: 'paused', value: false]]
        hubGet.calls.count { it.path == '/installedapp/statusJson/35' } == 1
    }

    // Live (C-7): an HTTP Get action keeps its URL in httper.<n>, and a Run Custom Action's setCode keeps the PIN in
    // cpVal2.<n>; both came back in clear from the settings and from the page's link summaries.
    def "a secret URL parameter and a lock-code action's parameters are masked in settings and in the page's text"() {
        given:
        settingsMap.enableRead = true
        String url = 'http://x.test/api?apikey=KEY123&mode=on&token=TOK456&access_token=AT789'
        def sections = [[title: '', input: [[name: 'editParam', type: 'enum', title: 'Edit parameter', options: [['1': '1'], ['2': '482913']]]], body: [
            [element: 'href', page: 'doActPage', title: 'Edit Actions', description: "GET ${url}<br>Lock: setCode(1, 482913, Guest)".toString()],
            [element: 'paragraph', description: "Run: setCode(1, 482913, Guest) then GET ${url}".toString()]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: sections],
                               settings: ['httper.1': url, 'cCmd.2': 'setCode', 'cpVal1.2': '1', 'cpVal2.2': '482913', 'cpVal3.2': 'Guest', 'cpVal2.3': '482913',
                                          'myCapab.4': 'Lock', 'cCmd.4': 'deleteCode', 'cpVal1.4': '3', 'cpVal2.4': '735102',
                                          'myCapab.5': 'SecurityKeypad', 'cCmd.5': 'deleteCode', 'cpVal1.5': '3', 'cpVal2.5': '648205']])
        }
        registerStatusJson(['myCapab.5': 'enum', 'cCmd.5': 'enum', 'cpVal1.5': 'text', 'cpVal2.5': 'text', 'myCapab.4': 'enum', 'cCmd.4': 'enum', 'cpVal1.4': 'text', 'cpVal2.4': 'text', 'httper.1': 'text', 'cCmd.2': 'enum', 'cpVal1.2': 'text', 'cpVal2.2': 'text', 'cpVal3.2': 'text', 'cpVal2.3': 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])
        String text = JsonOutput.toJson(result)

        then: 'the secret query values and every setCode parameter read the marker; access_token follows its own setting'
        result.settings['httper.1'] == 'http://x.test/api?apikey=***redacted (password)***&mode=on&token=***redacted (password)***&access_token=AT789'
        ['cpVal1.2', 'cpVal2.2', 'cpVal3.2'].every { result.settings[it] == '***redacted (password)***' }
        result.settings['cpVal2.3'] == '482913'
        // A lock or keypad action whose command was changed still holds the code.
        ['4', '5'].every { result.settings["cpVal1.${it}".toString()] == '3' && result.settings["cpVal2.${it}".toString()] == '***redacted (password)***' }
        result.page.hrefs[0].description == 'GET http://x.test/api?apikey=***redacted (password)***&mode=on&token=***redacted (password)***&access_token=AT789Lock: setCode(1, ***redacted (password)***, ***redacted (password)***)'
        !text.contains('KEY123') && !text.contains('TOK456')
        // Guest is a setCode parameter masked in settings, so the page masks it too.
        result.page.sections[0].paragraphs[0].contains('setCode(1, ***redacted (password)***, ***redacted (password)***)')
        result.settingsRedactionNote.contains('lock-code custom action (setCode) and any of four or more digits on another lock or keypad action')
        result.page.sections[0].inputs.find { it.name == 'editParam' }.options*.label == ['1', '***redacted (password)***']
    }

    // Live: Rule Machine's action editor prints the open action's values in a Parameters line.
    @spock.lang.Unroll
    def "with a lock action in the rule, the Parameters line of open action #open reads #shown"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [[name: "cCmd.${open}".toString(), type: 'text', title: 'Command']], body: [
            [element: 'paragraph', description: "Editing: ${command}(2700) on X".toString()], [element: 'paragraph', description: 'Parameters: 2700']]]]
        hubGet.register('/installedapp/configure/json/35/doActPage') { params ->
            makeAppConfigJson([configPage: [name: 'doActPage', title: 'Action', install: false, refreshInterval: null, sections: sections],
                               settings: ['myCapab.5': 'Lock', 'cCmd.5': 'deleteCode', 'myCapab.3': 'SwitchLevel', 'cCmd.3': 'setLevel']])
        }
        registerStatusJson(['myCapab.5': 'enum', 'cCmd.5': 'enum', 'myCapab.3': 'enum', 'cCmd.3': 'enum'])

        expect:
        JsonOutput.toJson(script.toolGetAppConfig([appId: 35, pageName: 'doActPage']).page).contains("Parameters: ${shown}")

        where:
        open | command      | shown
        3    | 'setLevel'   | '2700'
        5    | 'deleteCode' | '***redacted'
    }

    // A URL parameter is judged by the credential-name test settings use, as a device value is: key= reads as stored.
    def "a text setting's URL reads #url in settings and in the page text"() {
        given:
        settingsMap.enableRead = true
        def sections = [[title: '', input: [], body: [[element: 'paragraph', description: "Calls ${stored}".toString()]]]]
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: sections],
                               settings: [endpoint: stored]])
        }
        registerStatusJson([endpoint: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.settings.endpoint == url
        result.page.sections[0].paragraphs == ["Calls ${url}".toString()]

        where:
        stored                                           | url
        'http://h.invalid/?key=APPKEY607'                | 'http://h.invalid/?key=APPKEY607'
        'http://h.invalid/?key=APPKEY607&sig=S1&auth=A1' | 'http://h.invalid/?key=APPKEY607&sig=S1&auth=A1'
        'http://h.invalid/?key=APPKEY607&apikey=AK1'     | 'http://h.invalid/?key=APPKEY607&apikey=***redacted (password)***'
        'http://h.invalid/?key=APPKEY607&token=TK1'      | 'http://h.invalid/?key=APPKEY607&token=***redacted (password)***'
        'http://h.invalid/?password=PW1&key=APPKEY607'   | 'http://h.invalid/?password=***redacted (password)***&key=APPKEY607'
        'http://bob:UPW1@h.invalid/?key=APPKEY607'       | 'http://bob:***redacted (password)***@h.invalid/?key=APPKEY607'
    }

    // A secret value is masked whole, '?' included; a nested URL carried in another value has its own parameters judged.
    def "a secret URL value is masked whole and a nested URL's secret is masked: #url"() {
        expect:
        script._ruleSecretsMasked(url, [names: [], codes: []]) == expected

        where:
        url                                                     | expected
        'http://hub/cb?next=https://api.x.com/v1?apikey=SECRET' | 'http://hub/cb?next=https://api.x.com/v1?apikey=***redacted (password)***'
        'http://h/a?url=http://h/?password=pw'                  | 'http://h/a?url=http://h/?password=***redacted (password)***'
        'http://h/x?psw=ab?cd&room=den'                         | 'http://h/x?psw=***redacted (password)***&room=den'
        'http://h/y?psw=?abcd&room=den'                         | 'http://h/y?psw=***redacted (password)***&room=den'
        'http://h/z?next=http://i/?a=1&psw=pw?x#frag'           | 'http://h/z?next=http://i/?a=1&psw=***redacted (password)***#frag'
        'http://h/w?q=a?b&room=den'                             | 'http://h/w?q=a?b&room=den'
        'http://h/a?q=?apikey=X&room=den'                       | 'http://h/a?q=?apikey=***redacted (password)***&room=den'
        'http://h/t?access_token=T?psw=x&room=den'              | 'http://h/t?access_token=T?psw=***redacted (password)***&room=den'
        'http://u:VIS;token=SEC@cam.invalid/x'                  | 'http://u:***redacted (password)***@cam.invalid/x'
        'http://u:VIS&key=SEC@cam.invalid/x?psw=pw'             | 'http://u:***redacted (password)***@cam.invalid/x?psw=***redacted (password)***'
        // A secret value holding a URL with a password is masked whole, not cut at that password's marker.
        'http://o/?token=PRE://u:pw@in/TAILSECRET&room=den'    | 'http://o/?token=***redacted (password)***&room=den'
        // A whole marker is left as it is; a value that only starts with one is masked like any other.
        'http://o/?token=***redacted (password)***&room=den'   | 'http://o/?token=***redacted (password)***&room=den'
        'http://o/?token=***redactedSECRET&room=den'            | 'http://o/?token=***redacted (password)***&room=den'
        'http://o/?token=***redacted (password)***SECRET&r=1'  | 'http://o/?token=***redacted (password)***&r=1'
        'GET http://h/x?psw=ab?cd<br>then'                      | 'GET http://h/x?psw=***redacted (password)***<br>then'
        // Every nested query is judged, however deep.
        'http://h/?a=?b=?c=?apikey=SECRET'                      | 'http://h/?a=?b=?c=?apikey=***redacted (password)***'
        'http://h/?a=?b=?c=?d=?e=?apikey=SECRET&room=den'       | 'http://h/?a=?b=?c=?d=?e=?apikey=***redacted (password)***&room=den'
        'http://h/a?n=http://i/?m=http://j/?o=http://k/?token=T' | 'http://h/a?n=http://i/?m=http://j/?o=http://k/?token=***redacted (password)***'
        // A URL's own password goes, its user name stays; an email address has no '://', so it is not a URL.
        'http://user:USERPW888@192.0.2.1/x?mode=on'             | 'http://user:***redacted (password)***@192.0.2.1/x?mode=on'
        'GET https://:pw1@h/a<br>then'                          | 'GET https://:***redacted (password)***@h/a<br>then'
        'http://h/cb?next=ftp://u:pw2@f/x'                      | 'http://h/cb?next=ftp://u:***redacted (password)***@f/x'
        'http://user@h/x'                                       | 'http://user@h/x'
        'mail bob@example.com or x:y@z'                         | 'mail bob@example.com or x:y@z'
        // The password runs to the authority's last '@'; a raw '/' in it cannot be told from the path, so it stays.
        'http://u:p@ss@h/x'                                     | 'http://u:***redacted (password)***@h/x'
        'http://u:pa/ss@h/x'                                    | 'http://u:pa/ss@h/x'
        // A URL glued to the text before it is still a URL.
        '1.http://u:pw@h'                                       | '1.http://u:***redacted (password)***@h'
        '_http://u:pw@h'                                        | '_http://u:***redacted (password)***@h'
        'next%3Dhttp://u:pw@h'                                  | 'next%3Dhttp://u:***redacted (password)***@h'
        'a+http://u:pw@h'                                       | 'a+http://u:***redacted (password)***@h'
        'x-http://u:pw@h'                                       | 'x-http://u:***redacted (password)***@h'
        'http://192.0.2.1:8080/x?mode=on'                       | 'http://192.0.2.1:8080/x?mode=on'
        'http://192.0.2.1:8080/x?mode=on, mail bob@example.com' | 'http://192.0.2.1:8080/x?mode=on, mail bob@example.com'
        // Text that already carries the marker is left as it is, so masking twice changes nothing.
        'http://u:***redacted (password)***@h/x?psw=***redacted (password)***&room=den' | 'http://u:***redacted (password)***@h/x?psw=***redacted (password)***&room=den'
    }

    // With Hide access tokens on, an access token holding a URL with a password is masked whole, not cut at that password.
    def "an access token holding a URL password is masked whole with Hide access tokens on (#tokens)"() {
        given:
        settingsMap.redactAccessTokens = tokens

        expect:
        String masked = script._ruleSecretsMasked(url, [names: [], codes: []])
        // The result renderer runs the token pass only with the setting on.
        (tokens ? script._redactAccessTokens(masked) : masked) == expected

        where:
        tokens | url                                                        | expected
        true   | 'http://h/?access_token=http://u:pw@i.invalid/TAIL&x=1'   | 'http://h/?access_token=***redacted (access token)***&x=1'
        true   | 'http://h/?access_token=***redacted (access token)***&x=1' | 'http://h/?access_token=***redacted (access token)***&x=1'
        false  | 'http://h/?access_token=http://u:pw@i.invalid/TAIL&x=1'   | 'http://h/?access_token=http://u:***redacted (password)***@i.invalid/TAIL&x=1'
    }

    // Every appState string and string local is scanned, so a long one must not cost quadratic time or the stack.
    def "a 100 KB #shape string is masked in linear time"() {
        when:
        long t0 = System.currentTimeMillis()
        def out = script._ruleSecretsMasked(text, [names: [], codes: []])
        long elapsed = System.currentTimeMillis() - t0

        then:
        out == (expected ?: text)
        elapsed < 2000

        where:
        shape                 | text                         | expected
        'word'                | 'a' * 100000                 | null
        'query pairs'         | 'http://h/x?' + ('a=a&' * 25000) | null
        'nested query values' | 'http://h/x' + ('?a=' * 33000)   | null
        'scheme-like words'   | ('ab://' * 20000)            | null
        'password of @s'      | 'x://u:' + ('p@' * 50000)    | 'x://u:***redacted (password)***@'
        'masked values'       | ('&psw=***redacted (password)***' * 6000) | null
        'marker-led values'   | ('?psw=***redacted (password)***A' * 6000) | '?psw=***redacted (password)***'
    }

    // A parameter is judged by the credential-name test settings use (_appConfigSecretName), as device values are, so a
    // plain key, sig or auth reads as stored, and a word that merely ends in a credential word is kept.
    def "a URL query parameter named #param is #outcome"() {
        expect:
        script._ruleSecretsMasked("http://x.test/a?${param}=V123&room=den".toString(), [names: [], codes: []]) ==
            "http://x.test/a?${param}=${masked ? '***redacted (password)***' : 'V123'}&room=den".toString()

        where:
        param           | masked
        'apikey'        | true
        'api_key'       | true
        'x-api-key'     | true
        'auth_token'    | true
        'token'         | true
        'Password'      | true
        'psw'           | true
        'authToken'     | true
        'clientSecret'  | true
        'client_secret' | true
        'secret'        | true
        'pwd'           | true
        'passwd'        | true
        'session'       | true
        'cookie'        | true
        'pin'           | true
        'user_pass'     | true
        'pass'          | true
        'user_pin'      | true
        'door_pin'      | true
        'auth_key'      | true
        'private_key'   | true
        'passcode'      | true
        'bearer'        | true
        'X-Amz-Credential' | true
        // Not credential names: read as stored.
        'key'           | false
        'auth'          | false
        'sig'           | false
        'signature'     | false
        'code'          | false
        'monkey'        | false
        'hotkey'        | false
        'oauth'         | false
        'access_token'  | false
        'accessToken'   | false
        'app_key'       | false
        'user_key'      | false
        'led_pin'       | false
        'X-Amz-Signature' | false
        outcome = masked ? 'masked' : 'kept'
    }

    def "with Hide passwords and credentials off, URL parameters and lock-code parameters read as stored"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([settings: ['httper.1': 'http://x.test/?apikey=KEY123', 'cCmd.2': 'setCode', 'cpVal2.2': '482913']])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.settings == ['httper.1': 'http://x.test/?apikey=KEY123', 'cCmd.2': 'setCode', 'cpVal2.2': '482913']
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch masks a lock-code action's PIN in settings (useGateways=#useGateways)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = useGateways
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson([settings: ['cCmd.2': 'setCode', 'cpVal2.2': '482913']]) }
        registerStatusJson(['cCmd.2': 'enum', 'cpVal2.2': 'text'])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])

        then:
        !response.result.isError
        mcpDriver.parseInner(response).settings['cpVal2.2'] == '***redacted (password)***'
        !JsonOutput.toJson(response).contains('482913')

        where:
        useGateways << [true, false]
    }

    def "includeStatus=true reads values as stored with Hide passwords and credentials off"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'apiKey', value: 'secret-api-key']])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState == [[name: 'apiKey', value: 'secret-api-key']]
        !result.containsKey('statusRedactionNote')
    }

    def "statusRedactionNote says whether an app's access token is shown"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = redactTokens
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'accessToken', value: 'tok-123']])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.statusRedactionNote.contains(expected)

        where:
        redactTokens | expected
        true         | 'read as redacted'
        false        | "The app's accessToken is shown, because Hide access tokens is off"
    }

    // clientTokens is also credential-named, so Hide passwords and credentials masks it whatever Hide access tokens says.
    @spock.lang.Unroll
    def "statusRedactionNote names clientTokens as redacted while Hide passwords and credentials is on (redactCredentials=#redactCreds)"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = redactCreds
        settingsMap.redactAccessTokens = false
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'accessToken', value: 'tok-123'], [name: 'clientTokens', value: [c1: [label: 'Desk', token: 'client-tok']]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.statusRedactionNote.contains(expected)
        JsonOutput.toJson(result).contains('client-tok') == !redactCreds

        where:
        redactCreds | expected
        true        | "The app's accessToken is shown, because Hide access tokens is off in the MCP app's settings. Its clientTokens read as redacted under Hide passwords and credentials."
        false       | "The app's accessToken and clientTokens are shown, because Hide access tokens is off in the MCP app's settings."
    }

    def "for a per-client token, statusRedactionNote says both are always hidden and offers no settings advice"() {
        given: 'both settings are off, which a client token overrides'
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = false
        script.callerClient = [id: 'c1']
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'accessToken', value: 'tok-123'], [name: 'apiKey', value: 'secret-api-key']])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.statusRedactionNote == "This client's token always reads credential-named appState values, URL secrets and lock codes inside appState strings and access tokens as redacted, whatever the MCP app's settings say."
        !JsonOutput.toJson(result).contains('tok-123') && !JsonOutput.toJson(result).contains('secret-api-key')

        cleanup:
        script.callerClient = null
    }

    def "a status page with no app state is marked appStateMissing, unlike an app whose state is empty"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: []] + (empty ? [appState: []] : [:]))
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState == []
        result.containsKey('appStateMissing') == !empty
        if (!empty) assert result.appStateMissing == true

        where:
        empty << [true, false]
    }

    def "without includeStatus no status lists are returned and the status page is not read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        !result.containsKey('appState') && !result.containsKey('eventSubscriptions') && !result.containsKey('scheduledJobs')
        !hubGet.calls.any { it.path.startsWith('/installedapp/statusJson/') }
    }

    def "a failed status read leaves the page read standing and says why the lists are missing"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> throw new IOException('status timeout') }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.success == true
        result.page != null
        !result.containsKey('appState')
        result.statusNote.contains('status timeout')
    }

    def "includeStatus works with summary=true and renders no page"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/json/35') { params -> JsonOutput.toJson([id: 35, name: 'webCoRE Piston', type: 'webCoRE Piston', disabled: false, user: true]) }
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'ady624', name: 'webCoRE Piston']] }
        registerAppStatus([[name: 'piston', value: [o: [], s: [[t: 'action']]]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, summary: true, includeStatus: true])

        then:
        result.success == true
        result.appState == [[name: 'piston', value: [o: [], s: [[t: 'action']]]]]
        result.scheduledJobs.size() == 1
        !hubGet.calls.any { it.path.startsWith('/installedapp/configure/json/') }
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns the status lists with includeStatus (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'stopped', value: true]])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeStatus: true])
        def inner = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        inner.appState == [[name: 'stopped', value: true]]
        inner.eventSubscriptions.size() == 1

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "includeStatus masks an accessToken state row for #who"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactAccessTokens = setting
        if (client) script.callerClient = [id: 'c1']
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'accessToken', value: 'a1b2c3d4-live-token'], [name: 'paused', value: false]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState.find { it.name == 'accessToken' }.value == shown
        // A row carrying the marker says so; a plain one has no redacted key.
        result.appState.find { it.name == 'accessToken' }.redacted == (shown.startsWith('***redacted') ? true : null)
        result.appState.find { it.name == 'paused' }.value == false
        !result.appState.find { it.name == 'paused' }.containsKey('redacted')

        cleanup:
        script.callerClient = null

        where:
        who                               | setting | client | shown
        'the main token, setting on'      | true    | false  | '***redacted (access token)***'
        'a per-client token, setting off' | false   | true   | '***redacted (access token)***'
        'the main token, setting off'     | false   | false  | 'a1b2c3d4-live-token'
    }

    def "includeStatus masks each per-client token inside a clientTokens state row"() {
        given: "credentials shown, so only the access-token setting can hide the tokens"
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'clientTokens', value: [c1: [label: 'Desk', token: 'client-token-one'], c2: [label: 'Phone', token: 'client-token-two']]]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState.find { it.name == 'clientTokens' }.value == [c1: [label: 'Desk', token: '***redacted (access token)***'],
                                                                     c2: [label: 'Phone', token: '***redacted (access token)***']]
        result.appState.find { it.name == 'clientTokens' }.redacted == true
        !JsonOutput.toJson(result).contains('client-token-')
    }

    def "includeStatus too large for one response lists appState names only, then cuts subscriptions and jobs with their totals"() {
        given:
        settingsMap.enableRead = true
        script.metaClass._responseSizeLimitBytes = { -> limit }
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [],
                               eventSubscriptions: (1..subs).collect { [deviceId: it, name: 'switch', handler: 'handler'] },
                               scheduledJobs: [[handler: 'poll', nextRunTime: '2026-11-20T10:00:00+0000']],
                               appState: [[name: 'piston', value: 'x' * 20000], [name: 'paused', value: false]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.success == true
        result.statusTruncated == true
        result.appState == [[name: 'piston'], [name: 'paused']]
        result.statusTruncatedNote.contains('values omitted')
        result.statusTruncatedNote.contains("hub_get_tool_guide(section='builtin_app_tools_apps')")
        (result.eventSubscriptions.size() < subs) == cut
        result.containsKey('eventSubscriptionsTotal') == cut
        !cut || (result.eventSubscriptionsTotal == subs && result.statusTruncatedNote.contains("eventSubscriptions lists the first ${result.eventSubscriptions.size()} of ${subs}"))
        result.scheduledJobs.size() == 1
        !result.containsKey('scheduledJobsTotal')
        script._toolResultEnvelopeBytes(result) <= limit - 1024

        where:
        limit | subs | cut
        12000 | 3    | false
        12000 | 400  | true
    }

    def "includeStatus whose appState names alone are too large leaves appState out with its count"() {
        given:
        settingsMap.enableRead = true
        script.metaClass._responseSizeLimitBytes = { -> 12000 }
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: (1..2000).collect { [name: "key${it}x".toString(), value: it] }])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.success == true
        result.statusTruncated == true
        !result.containsKey('appState')
        result.appStateTotal == 2000
        result.statusTruncatedNote.contains('appState is omitted (2000 entries)')
        script._toolResultEnvelopeBytes(result) <= 12000 - 1024
    }

    def "includeStatus within the size budget is returned whole"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerAppStatus([[name: 'piston', value: 'x' * 20000]])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeStatus: true])

        then:
        result.appState[0].value.size() == 20000
        !result.containsKey('statusTruncated')
    }

    def "includeSettings=true: settings map present and populated"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson()
        }
        registerStatusJson([triggerDevice: 'capability.*', ruleEnable: 'bool'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.success == true
        result.containsKey('settings')
        result.settings instanceof Map
        result.settings.size() == 2
        result.settings.triggerDevice == 'Kitchen Switch'
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch with includeSettings=true exposes settings (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        registerStatusJson([triggerDevice: 'capability.*', ruleEnable: 'bool'])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.containsKey('settings')
        inner.settings instanceof Map
        inner.settings.size() == 2
        inner.settings.triggerDevice == 'Kitchen Switch'

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // summary=true — identity-only fast path via /installedapp/json/<id>
    // -------------------------------------------------------------------------

    def "summary=true passes the thin identity record through with the type's namespace and never renders the config page"() {
        given:
        settingsMap.enableRead = true
        // configure/json deliberately NOT registered -- if summary mode rendered the
        // config page, HubInternalGetMock would throw on the unregistered path.
        // extraField proves unknown hub fields pass through untouched.
        hubGet.register('/installedapp/json/35') { params ->
            JsonOutput.toJson([id: 35, name: 'My Rule', type: 'Rule-5.1', disabled: false, user: false, extraField: 'future-firmware-key'])
        }
        script.metaClass.getAppByAppId = { Long id -> id == 35L ? [id: id, appType: [namespace: 'hubitat', name: 'Rule-5.1']] : null }

        when:
        def result = script.toolGetAppConfig([appId: 35, summary: true])

        then: 'identity fields pass through as-is, with the namespace the installed app carries'
        result == [id: 35, name: 'My Rule', type: 'Rule-5.1', disabled: false, user: false, extraField: 'future-firmware-key',
                   namespace: 'hubitat', success: true, endpoint: '/installedapp/json/35']

        and: 'only the thin endpoint was hit'
        hubGet.calls.every { it.path == '/installedapp/json/35' }
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch summary=true returns the thin identity record (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/json/35') { params ->
            JsonOutput.toJson([id: 35, name: 'My Rule', type: 'Rule-5.1', disabled: false, user: false])
        }
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: 'Rule-5.1']] }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, summary: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.id == 35
        inner.name == 'My Rule'
        inner.type == 'Rule-5.1'
        inner.namespace == 'hubitat'
        inner.disabled == false
        inner.user == false
        inner.endpoint == '/installedapp/json/35'
        !inner.containsKey('page')

        where:
        useGateways << [true, false]
    }

    def "summary=true still answers when the installed app cannot be looked up, without a namespace"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/json/35') { params -> JsonOutput.toJson([id: 35, name: 'My Rule', type: 'Rule-5.1']) }
        script.metaClass.getAppByAppId = { Long id -> throw new IllegalStateException('lookup refused') }

        when:
        def result = script.toolGetAppConfig([appId: 35, summary: true])

        then:
        result.success == true
        result.type == 'Rule-5.1'
        result.namespace == null
    }

    def "summary=true returns success=false when hub returns empty body"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/json/99') { params -> '' }

        when:
        def result = script.toolGetAppConfig([appId: 99, summary: true])

        then:
        result.success == false
        result.error.toLowerCase().contains('empty')
        result.appId == 99
    }

    def "summary=true returns success=false with fingerprint when response is not a JSON object"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/json/35') { params -> '"just a string"' }

        when:
        def result = script.toolGetAppConfig([appId: 35, summary: true])

        then:
        result.success == false
        result.fingerprint == 'top-level not a Map'
    }

    def "summary=true still validates appId before any HTTP call"() {
        given:
        settingsMap.enableRead = true
        // No endpoint registered: reaching HTTP would throw the unstubbed-path
        // error instead of the expected validation exception.

        when:
        script.toolGetAppConfig([appId: 'not-a-number', summary: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains('numeric')
    }

    // -------------------------------------------------------------------------
    // Password redaction (issue #105 PR2a #3): type="password" input values must
    // never surface raw, on EITHER the structured inputs path (always returned)
    // or the raw settings map (includeSettings=true). The Hubitat UI masks these
    // inputs; this tool must not de-mask the stored secret into the MCP response.
    // -------------------------------------------------------------------------

    private static String makePasswordConfigJson() {
        makeAppConfigJson([
            configPage: [
                name: 'mainPage', title: 'Credentials', install: true, refreshInterval: null,
                sections: [[
                    title: 'API',
                    input: [
                        [name: 'apiKey', type: 'password', title: 'API Key', defaultValue: 'hunter2-SECRET', required: true],
                        [name: 'username', type: 'text', title: 'Username', defaultValue: 'alice']
                    ],
                    body: []
                ]]
            ],
            settings: [apiKey: 'hunter2-SECRET', username: 'alice']
        ])
    }

    def "redacts password-type input values on the structured inputs path even without includeSettings"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makePasswordConfigJson() }

        when: 'includeSettings is NOT set (default false) -- the structured inputs path still runs'
        def result = script.toolGetAppConfig([appId: 35])

        then: 'the password input is still listed (so the AI knows it is set) but carries no value, as the form engine reads it'
        def pw = result.page.sections[0].inputs.find { it.name == 'apiKey' }
        pw != null
        pw.redacted == true && pw.hasValue == true && !pw.containsKey('value')

        and: 'non-password inputs keep their real values'
        result.page.sections[0].inputs.find { it.name == 'username' }.value == 'alice'

        and: 'the secret never appears anywhere in the serialized result'
        !JsonOutput.toJson(result).contains('hunter2-SECRET')
    }

    def "with Hide passwords and credentials off, inputs and settings read back as stored"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        hubGet.register('/installedapp/configure/json/35') { params -> makePasswordConfigJson() }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.page.sections[0].inputs.find { it.name == 'apiKey' }.value == 'hunter2-SECRET'
        result.settings.apiKey == 'hunter2-SECRET'
        !result.containsKey('settingsRedactionNote')
    }

    def "a per-client token sees credentials hidden even with Hide passwords and credentials off"() {
        given:
        settingsMap.enableRead = true
        settingsMap.redactCredentials = false
        script.callerClient = [id: 'c1']
        hubGet.register('/installedapp/configure/json/35') { params -> makePasswordConfigJson() }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        def apiKeyInput = result.page.sections[0].inputs.find { it.name == 'apiKey' }
        apiKeyInput.redacted == true
        !apiKeyInput.containsKey('value')
        !JsonOutput.toJson(result).contains('hunter2-SECRET')

        cleanup:
        script.callerClient = null
    }

    def "redacts password-type keys in the raw settings map when includeSettings=true"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makePasswordConfigJson() }
        registerStatusJson([apiKey: 'password', username: 'text'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then: 'the password key is present (so the AI knows it is configured) but its value is redacted'
        result.settings.containsKey('apiKey')
        result.settings.apiKey == '***redacted (password)***'

        and: 'non-secret settings are unchanged'
        result.settings.username == 'alice'

        and: 'no secret in the serialized result'
        !JsonOutput.toJson(result).contains('hunter2-SECRET')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch redacts password values on both paths (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makePasswordConfigJson() }
        registerStatusJson([apiKey: 'password', username: 'text'])

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])

        then:
        response.error == null
        def inner = mcpDriver.parseInner(response)
        inner.settings.apiKey == '***redacted (password)***'
        def apiKeyInput = inner.page.sections[0].inputs.find { it.name == 'apiKey' }
        apiKeyInput.redacted == true
        !apiKeyInput.containsKey('value')
        !JsonOutput.toJson(inner).contains('hunter2-SECRET')

        where:
        useGateways << [true, false]
    }

    def "redacts a password that appears only in the settings map when the input echoes no value (the common masked case)"() {
        given:
        settingsMap.enableRead = true
        // Hubitat masks type=password fields and often does NOT echo them into the config-page
        // input, yet the secret IS present in the flat settings map. The redaction must still
        // fire (password names are collected regardless of whether the input carries a value).
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson([
            configPage: [
                name: 'mainPage', title: 'Credentials', install: true, refreshInterval: null,
                sections: [[title: 'API', input: [[name: 'apiKey', type: 'password', title: 'API Key', required: true]], body: []]]
            ],
            settings: [apiKey: 'hunter2-SECRET']
        ]) }
        // statusJson knows nothing about the key: the page's own password input still redacts it.
        registerStatusJson([:])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then: 'the settings map redacts the password key even though the input carried no value'
        result.settings.apiKey == '***redacted (password)***'

        and: 'the structured input reports a stored value without reading it'
        def apiKeyInput = result.page.sections[0].inputs.find { it.name == 'apiKey' }
        apiKeyInput.redacted == true
        apiKeyInput.hasValue == true
        !apiKeyInput.containsKey('value')

        and: 'no secret anywhere in the result'
        !JsonOutput.toJson(result).contains('hunter2-SECRET')
    }

    // -------------------------------------------------------------------------
    // Cross-page password redaction: a multi-page app declares its passwords on pages the
    // fetched configPage never renders, so the settings map is redacted from statusJson's
    // per-setting types (every page) plus a credential-name fallback.
    // -------------------------------------------------------------------------

    // Hubitat Package Manager's shape: the default page prefOptions is navigation only (no
    // inputs), while hpmPassword -- often the hub admin password -- lives on prefSettings.
    private static String makeHpmConfigJson() {
        makeAppConfigJson([
            app: [id: 35, trueLabel: 'Hubitat Package Manager', label: 'Hubitat Package Manager',
                  name: 'Hubitat Package Manager', disabled: false, installed: true, parentAppId: null,
                  appType: [name: 'Hubitat Package Manager', namespace: 'dcm.hpm', author: 'Dominick Meglio']],
            configPage: [
                name: 'prefOptions', title: 'Package Manager', install: true, refreshInterval: null,
                sections: [[
                    title: '',
                    input: [],
                    body: [[description: 'What would you like to do?']]
                ]]
            ],
            settings: [hpmPassword: 'HubAdmin-S3cret!', hpmUsername: 'admin', hpmSecurity: true,
                       updateMismatchBehavior: 'ignore', linkPhrase: 'xpage-typed-secret'],
            childApps: []
        ])
    }

    private static final Map<String, String> HPM_TYPES = [hpmPassword: 'password', hpmUsername: 'text',
                                                          hpmSecurity: 'bool', updateMismatchBehavior: 'enum',
                                                          linkPhrase: 'password']

    def "a password declared on another page (HPM hpmPassword) is redacted in the settings map"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeHpmConfigJson() }
        registerStatusJson(HPM_TYPES)

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then: 'the fetched page has no inputs at all, yet both password-typed settings are redacted'
        result.success == true
        result.page.sections[0].inputs.isEmpty()
        result.settings.hpmPassword == '***redacted (password)***'

        and: 'a password-typed setting whose name looks harmless is redacted by its hub type alone'
        result.settings.linkPhrase == '***redacted (password)***'

        and: 'non-secret settings are untouched'
        result.settings.hpmUsername == 'admin'
        result.settings.hpmSecurity == true
        result.settings.updateMismatchBehavior == 'ignore'

        and: 'neither secret appears anywhere, and the note describes all-page redaction'
        def json = JsonOutput.toJson(result)
        !json.contains('HubAdmin-S3cret!')
        !json.contains('xpage-typed-secret')
        result.settingsRedactionNote.contains('any page')
        !result.settingsRedactionNote.contains('#')

        and: 'the setting types came from the one statusJson read'
        hubGet.calls.count { it.path == '/installedapp/statusJson/35' } == 1
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch redacts a password declared on another page (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeHpmConfigJson() }
        registerStatusJson(HPM_TYPES)

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])

        then:
        response.error == null
        !response.result.isError
        !response.result.content[0].text.contains('HubAdmin-S3cret!')
        !response.result.content[0].text.contains('xpage-typed-secret')
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.settings.hpmPassword == '***redacted (password)***'
        inner.settings.linkPhrase == '***redacted (password)***'
        inner.settings.hpmUsername == 'admin'

        where:
        useGateways << [true, false]
    }

    def "a credential-named setting is redacted even when statusJson does not type it"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> userAppConfigJson([
            settings: [mqttPassword: 'mqtt-pw-value', cloudApiKey: 'ak-123', authToken: 'tok-456',
                       tokenCount: 7, usePassword: true, passThrough: 'yes', bypassMode: 'strict',
                       emptyPassword: '', ruleEnable: true, disarmPin: '4321', lockCode: 1234, pinCode: '9', userCode: '77',
                       zipCode: '02134', pinnedBaseline: 'b', spinnerSpeed: 'fast', lockCodeLength: 4]
        ]) }
        // mqttPassword, cloudApiKey, authToken: missing from statusJson, so only the name decides.
        registerStatusJson([tokenCount: 'number', usePassword: 'bool', passThrough: 'text', bypassMode: 'enum',
                            emptyPassword: 'text', ruleEnable: 'bool', disarmPin: 'text', lockCode: 'number', pinCode: 'text',
                            userCode: 'text', zipCode: 'text', pinnedBaseline: 'text', spinnerSpeed: 'text', lockCodeLength: 'number'])

        when:
        def s = script.toolGetAppConfig([appId: 35, includeSettings: true]).settings

        then:
        s.mqttPassword == '***redacted (password)***'
        s.cloudApiKey == '***redacted (password)***'
        s.authToken == '***redacted (password)***'

        and: 'PINs and lock or user codes are secrets too'
        s.disarmPin == '***redacted (password)***'
        s.lockCode == '***redacted (password)***'
        s.pinCode == '***redacted (password)***'
        s.userCode == '***redacted (password)***'
        s.zipCode == '02134'
        s.pinnedBaseline == 'b'
        s.spinnerSpeed == 'fast'
        s.lockCodeLength == 4

        and: 'metadata, toggles, look-alike names, and empty values are left as they are'
        s.tokenCount == 7
        s.usePassword == true
        s.passThrough == 'yes'
        s.bypassMode == 'strict'
        s.emptyPassword == ''
        s.ruleEnable == true
    }

    def "a credential-named free-text input on the page is redacted without includeSettings"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> userAppConfigJson([
            configPage: [
                name: 'mainPage', title: 'Broker', install: true, refreshInterval: null,
                sections: [[
                    title: 'MQTT',
                    input: [
                        [name: 'brokerPassword', type: 'text', title: 'Password', defaultValue: 'plain-text-pw'],
                        [name: 'brokerUser', type: 'text', title: 'User', defaultValue: 'mqttuser'],
                        [name: 'tokenDevice', type: 'capability.switch', title: 'Device'],
                        [name: 'requirePassword', type: 'bool', title: 'Require password', defaultValue: true]
                    ],
                    body: []
                ]]
            ],
            settings: [brokerPassword: 'plain-text-pw', brokerUser: 'mqttuser', tokenDevice: ['5': 'Porch Light']]
        ]) }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def inputs = result.page.sections[0].inputs.collectEntries { [(it.name): it] }

        then:
        inputs.brokerPassword.value == '***redacted (password)***'
        inputs.brokerUser.value == 'mqttuser'
        inputs.tokenDevice.value == '5' && inputs.tokenDevice.selected == [[value: '5', label: 'Porch Light']]
        inputs.requirePassword.value == true
        !JsonOutput.toJson(result).contains('plain-text-pw')
    }

    @spock.lang.Unroll
    def "raw settings are withheld, not returned partly redacted, when the setting types cannot be read (#why)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeHpmConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> statusBody }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then: 'the config page still comes back'
        result.success == true
        result.page.name == 'prefOptions'
        result.settingsKeyCount == 5

        and: 'the settings map is absent and the note says why'
        !result.containsKey('settings')
        !result.containsKey('settingsRedactionNote')
        result.settingsNote.contains('withheld')
        !JsonOutput.toJson(result).contains('HubAdmin-S3cret!')

        where:
        why                | statusBody
        'empty body'       | ''
        'no appSettings'   | JsonOutput.toJson([installedApp: [id: 35], appState: []])
        'unparseable body' | 'not json'
    }

    def "raw settings are withheld when the setting types leave a non-empty neutral-named value uncovered"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> userAppConfigJson([
            settings: [customField: 'HubAdmin-S3cret!', ruleEnable: true, authToken: 'tok-456', spare: '', flag: false]
        ]) }
        // customField is missing from statusJson and nothing about its name says secret: the map is withheld.
        registerStatusJson([ruleEnable: 'bool'])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.success == true
        !result.containsKey('settings')
        result.settingsNote.contains('withheld')
        result.settingsNote.contains('customField')
        !result.settingsNote.contains('authToken')
        !JsonOutput.toJson(result).contains('HubAdmin-S3cret!')
        !JsonOutput.toJson(result).contains('tok-456')
    }

    def "a statusJson row with a name but no type does not count as typed, so the map is withheld"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson([
            settings: [customField: 'HubAdmin-S3cret!', ruleEnable: true]
        ]) }
        registerStatusJson([ruleEnable: 'bool', customField: null])

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.success == true
        !result.containsKey('settings')
        result.settingsNote.contains('carries no type for customField')
        !JsonOutput.toJson(result).contains('HubAdmin-S3cret!')
    }

    def "untyped settings that are empty, boolean or credential-named do not withhold the map"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> userAppConfigJson([
            settings: [authToken: 'tok-456', spare: '', flag: false, ruleEnable: true]
        ]) }
        registerStatusJson([ruleEnable: 'bool'])

        when:
        def s = script.toolGetAppConfig([appId: 35, includeSettings: true]).settings

        then:
        s.authToken == '***redacted (password)***'
        s.spare == ''
        s.flag == false
        s.ruleEnable == true
    }

    def "raw settings are withheld when the statusJson read throws"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeHpmConfigJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> throw new RuntimeException('read timed out') }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.success == true
        !result.containsKey('settings')
        result.settingsNote.contains('withheld')
        !JsonOutput.toJson(result).contains('HubAdmin-S3cret!')
    }

    def "an app with no settings skips the setting-type read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson([settings: [:]]) }

        when:
        def result = script.toolGetAppConfig([appId: 35, includeSettings: true])

        then:
        result.settings == [:]
        !result.containsKey('settingsRedactionNote')
        !hubGet.calls.any { it.path.startsWith('/installedapp/statusJson/') }
    }

    @spock.lang.Unroll
    def "_appConfigSecretName('#name') == #expected"() {
        expect:
        script._appConfigSecretName(name) == expected

        where:
        name                    | expected
        // a live login: a session cookie, a session id, a bearer string, a psw
        'hubSecurityCookie'     | true
        'sessionCookies'        | true
        'sessionId'             | true
        'session'               | true
        'bearerToken'           | true
        'bearer'                | true
        'mqttPsw'               | true
        'APIkey'                | true
        'PASSwd'                | true
        'sortKey'               | false
        'hubSecurityCookieExpiry' | false
        'sessionCount'          | false
        'cookieTimeout'         | false
        // credential-shaped names
        'hpmPassword'           | true
        'HPMPassword'           | true
        'password'              | true
        'hubpassword'           | true
        'password2'             | true
        'smtp_passwd'           | true
        'routerPwd'             | true
        'mqttPass'              | true
        'MQTT_PASS'             | true
        'passWord'              | true
        'wifiPassphrase'        | true
        'lockPasscode'          | true
        'clientSecret'          | true
        'oauthClientSecret'     | true
        'refresh_token'         | true
        'authtoken'             | true
        'apiTokens'             | true
        'apiKey'                | true
        'API_KEY'               | true
        'apikey'                | true
        'openWeatherApiKey'     | true
        'privateKey'            | true
        'awsAccessKey'          | true
        'credentials'           | true
        'cloudCredential'       | true
        'psk'                   | true
        'accessTokenRefresh'    | true
        // look-alikes and metadata about a secret
        'bypass'                | false
        'bypassDeviceAllowlist' | false
        'byPass'                | false
        'passThrough'           | false
        'passMode'              | false
        'compass'               | false
        'passive'               | false
        'tokenizer'             | false
        'secretary'             | false
        'tokenCount'            | false
        'tokenExpiry'           | false
        'passwordSet'           | false
        'passwordLength'        | false
        'apiKeyCount'           | false
        'tokenUrl'              | false
        // OAuth access tokens are left to the redactAccessTokens setting
        'accessToken'           | false
        'access_token'          | false
        'ACCESS_TOKEN'          | false
        'keypadDevice'          | false
        'monkey'                | false
        'triggerDevice'         | false
        'dm~123~Day'            | false
        ''                      | false
        null                    | false
    }

    @spock.lang.Unroll
    def "_appConfigIsSecretSetting(#name, #type, #value) == #expected"() {
        expect:
        script._appConfigIsSecretSetting(name, type, value) == expected

        where:
        name           | type                | value      | expected
        'linkPhrase'   | 'password'          | 'abc'      | true
        'linkPhrase'   | 'password'          | ''         | false
        'linkPhrase'   | 'password'          | null       | false
        'linkPhrase'   | 'text'              | 'abc'      | false
        'hubPassword'  | null                | 'abc'      | true
        'hubPassword'  | 'text'              | 'abc'      | true
        'hubPassword'  | 'textarea'          | 'abc'      | true
        'lockPin'      | 'number'            | 1234       | true
        'lockCodes'    | 'text'              | '1111'     | true
        'userCodes'    | 'text'              | '2222'     | true
        'userPins'     | 'text'              | '3333'     | true
        'pin'          | 'text'              | '4444'     | true
        'ledPin'       | 'number'            | 2          | false
        'relayPin'     | 'number'            | 4          | false
        'gpioPin'      | 'number'            | 13         | false
        'pinCodeLength' | 'number'           | 4          | false
        'pinMode'      | 'text'              | 'output'   | false
        'sirenPin'     | 'text'              | '5555'     | true
        'keypadInputPin' | 'text'            | '1111'     | true
        'alarmResetPin' | 'number'           | 2222       | true
        'alarmResetCode' | 'text'            | '2323'     | true
        'userpin'      | 'text'              | '3333'     | true
        'alarmcode'    | 'text'              | '4444'     | true
        'HSMPIN'       | 'text'              | '5555'     | true
        'installerCode' | 'text'             | '6666'     | true
        'duressCode'   | 'text'              | '7777'     | true
        'gateCode'     | 'text'              | '8888'     | true
        'zipCode'      | 'text'              | '02139'    | false
        'opcode'       | 'text'              | 'x'        | false
        'doorLedPin'   | 'text'              | '13'       | false
        'garageRelayPin' | 'number'          | 5          | false
        'lockErrorCode' | 'text'             | 'E42'      | false
        'alarmStatusCode' | 'text'           | 'S7'       | false
        'lockPasscode' | 'number'            | 1234       | true
        'apiTokens'    | null                | ['a', 'b'] | true
        'apiTokens'    | null                | []         | false
        'usePassword'  | 'bool'              | true       | false
        'usePassword'  | null                | false      | false
        'usePassword'  | 'bool'              | 'true'     | false
        // No type to say it is a toggle, so the name decides.
        'usePassword'  | null                | 'true'     | true
        'hubPassword'  | 'password'          | 'true'     | true
        'passwordMode' | 'enum'              | 'strict'   | false
        'tokenDevice'  | 'capability.switch' | 'Porch'    | false
        'tokenDevice'  | 'device.Switch'     | 'Porch'    | false
    }

    // A rule's setting names come from the app, so only the type tells a secret; another app's name can.
    @spock.lang.Unroll
    def "_appConfigIsSecretSetting(#name, #type, #value, ruleMachine: #ruleMachine) == #expected"() {
        expect:
        script._appConfigIsSecretSetting(name, type, value, ruleMachine) == expected

        where:
        name           | type       | value       | ruleMachine | expected
        'valToken.1'   | 'number'   | '2'         | true        | false
        'valToken.12'  | null       | '2'         | true        | false
        'valToken.1'   | 'password' | '2'         | true        | true
        'authToken'    | 'password' | 'abc'       | true        | true
        'valToken.1'   | 'number'   | '2'         | false       | true
        'valToken.1'   | 'text'     | 'abc'       | false       | true
        'valToken.12'  | null       | 'vt-secret' | false       | true
        'authToken'    | 'text'     | 'abc'       | true        | false
        'authToken'    | 'text'     | 'abc'       | false       | true
    }

    // -------------------------------------------------------------------------
    // Error paths
    // -------------------------------------------------------------------------

    def "returns success=false when hub returns empty body"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/99') { params -> '' }

        when:
        def result = script.toolGetAppConfig([appId: 99])

        then:
        result.success == false
        result.error != null
        result.error.toLowerCase().contains('empty')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope when hub returns empty body (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/99') { params -> '' }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 99])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error != null
        inner.error.toLowerCase().contains('empty')

        where:
        useGateways << [true, false]
    }

    def "returns success=false with fingerprint when app.app is null (unknown appId)"() {
        given:
        settingsMap.enableRead = true
        // Hub returns a 200 body whose top-level object has app=null -- the configure page
        // rendered but found no app. This is the {app:null}-BODY not-found (fingerprint
        // 'missing app'), distinct from the 404/410-THROW not-found below (fingerprint
        // 'app not found (404)') where the page never renders at all.
        hubGet.register('/installedapp/configure/json/9999') { params ->
            JsonOutput.toJson([
                app       : null,
                configPage: [:],
                settings  : [:],
                childApps : []
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 9999])

        then:
        result.success == false
        result.error != null
        result.error.toLowerCase().contains('app')
        // Fingerprint distinguishes "app not found" (missing app) from firmware contract drift
        result.fingerprint == 'missing app'
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope for unknown appId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/9999') { params ->
            JsonOutput.toJson([
                app       : null,
                configPage: [:],
                settings  : [:],
                childApps : []
            ])
        }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 9999])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error != null
        inner.error.toLowerCase().contains('app')
        inner.fingerprint == 'missing app'

        where:
        useGateways << [true, false]
    }

    def "returns a clean not-found (warn, not error) when the configure page fetch throws a 404"() {
        given:
        settingsMap.enableRead = true
        // A deleted / mid-delete / not-yet-committed install shell: the configure page
        // can't render, so hubInternalGet raises an HttpResponseException-shaped 404.
        // The tool must degrade gracefully -- structured not-found, not an opaque error.
        hubGet.register('/installedapp/configure/json/9999') { params ->
            throw new FakeHttpException(404)
        }

        when:
        def result = script.toolGetAppConfig([appId: 9999])

        then:
        result.success == false
        result.fingerprint == 'app not found (404)'
        result.status == 404
        result.appId == 9999
        result.error.toLowerCase().contains('not found')
        // Steers the agent to the cheap identity probe instead of dead-end retries
        result.note.contains('summary')
        result.note.contains("hub_get_tool_guide(section='builtin_app_tools_apps')")
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns a clean 404 not-found envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/9999') { params ->
            throw new FakeHttpException(404)
        }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 9999])

        then: 'a graceful not-found is a tool error result, not a transport error'
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.fingerprint == 'app not found (404)'
        inner.status == 404
        inner.error.toLowerCase().contains('not found')
        inner.note.contains('summary')

        where:
        useGateways << [true, false]
    }

    def "a configure page fetch that throws a 410 is the same clean not-found"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/9999') { params ->
            throw new FakeHttpException(410)
        }

        when:
        def result = script.toolGetAppConfig([appId: 9999])

        then:
        result.success == false
        result.fingerprint == 'app not found (404)'
        result.status == 410
        result.error.contains('not found (HTTP 410')
    }

    def "summary=true returns a clean not-found when the identity fetch throws a 404"() {
        given:
        settingsMap.enableRead = true
        // The thin /installedapp/json record 404s when the app is gone -- same graceful
        // degrade as the full-mode path, via the summary catch block.
        hubGet.register('/installedapp/json/9999') { params ->
            throw new FakeHttpException(404)
        }

        when:
        def result = script.toolGetAppConfig([appId: 9999, summary: true])

        then:
        result.success == false
        result.fingerprint == 'app not found (404)'
        result.status == 404
        result.appId == 9999
        result.error.toLowerCase().contains('not found')
        result.note.contains('summary')
    }

    def "returns success=false with fingerprint when response is not a JSON object"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> '"just a string"' }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == false
        result.error != null
        // Production code's fingerprint for "top-level not a Map"
        result.fingerprint == 'top-level not a Map'
        result.note.contains("hub_get_tool_guide(section='builtin_app_tools_apps')")
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope when response is not a JSON object (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> '"just a string"' }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error != null
        inner.fingerprint == 'top-level not a Map'

        where:
        useGateways << [true, false]
    }

    def "returns success=false when hub response is unparseable JSON"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> '{not valid json' }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == false
        result.error?.toLowerCase()?.contains('parse') == true
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope when hub response is unparseable JSON (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> '{not valid json' }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error?.toLowerCase()?.contains('parse') == true

        where:
        useGateways << [true, false]
    }

    def "returns success=false with fingerprint when configPage is missing (app exists but no configPage)"() {
        given:
        settingsMap.enableRead = true
        // Hub returns a well-formed app object but no configPage key -- can happen
        // for apps that have been partially uninstalled or on edge-case firmware builds.
        hubGet.register('/installedapp/configure/json/35') { params ->
            JsonOutput.toJson([
                app      : [id: 35, label: 'My Rule', name: 'Rule-5.1', disabled: false],
                childApps: []
                // configPage intentionally absent
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == false
        result.fingerprint == 'missing configPage'
        result.error?.toLowerCase()?.contains('configpage') == true
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope when configPage is missing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            JsonOutput.toJson([
                app      : [id: 35, label: 'My Rule', name: 'Rule-5.1', disabled: false],
                childApps: []
            ])
        }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.fingerprint == 'missing configPage'
        inner.error?.toLowerCase()?.contains('configpage') == true

        where:
        useGateways << [true, false]
    }

    def "returns success=false with fingerprint and a page.hrefs note when configPage.sections is not a list"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            JsonOutput.toJson([
                app       : [id: 35, label: 'X', name: 'X', disabled: false],
                configPage: [name: 'mainPage', title: 'X', sections: 'not-a-list'],
                settings  : [:],
                childApps : []
            ])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == false
        result.fingerprint == 'sections not a list'
        // The note must point the agent at the default page's page.hrefs instead of dead-end retries
        result.note.contains('page.hrefs')
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns success=false envelope when configPage.sections is not a list (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            JsonOutput.toJson([
                app       : [id: 35, label: 'X', name: 'X', disabled: false],
                configPage: [name: 'mainPage', title: 'X', sections: 'not-a-list'],
                settings  : [:],
                childApps : []
            ])
        }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.fingerprint == 'sections not a list'
        inner.note.contains('page.hrefs')

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // stripOptionsHtml -- List and Map option shapes
    // -------------------------------------------------------------------------

    def "enum input with List-shape options has HTML stripped from option labels"() {
        given:
        settingsMap.enableRead = true
        // Room Lighting scenes and RM rule references use List<Map> options --
        // each entry is a single-key map {value: label} where label may have HTML badges.
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Mode',
                        input: [
                            [name: 'modeSelect', type: 'enum', title: 'Select mode',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: [
                                ['day': '<span style="color:blue">Day</span>'],
                                ['night': 'Night']
                             ], value: 'day']
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [modeSelect: 'day'],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        def modeInput = result.page.sections[0].inputs.find { it.name == 'modeSelect' }
        modeInput != null
        // Options read as the form engine lists them, labels without HTML
        modeInput.options == [[value: 'day', label: 'Day'], [value: 'night', label: 'Night']]
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch strips HTML from List-shape enum option labels including data keys (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Mode',
                        input: [
                            [name: 'modeSelect', type: 'enum', title: 'Select mode',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: [
                                ['day': '<span style="color:blue">Day</span>'],
                                ['night': 'Night'],
                                ['fields': '<b>Lowercase</b>'],
                                ['Fields': '<b>Uppercase</b>'],
                                ['class': '<b>Class data</b>'],
                                ['metaClass': '<b>Metaclass data</b>'],
                                ['getClass': '<b>Method name data</b>'],
                                ['disabled': false, 'count': 0, 'unset': null]
                             ], value: 'day']
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [modeSelect: 'day'],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        def modeInput = inner.page.sections[0].inputs.find { it.name == 'modeSelect' }
        modeInput != null
        and: 'Map keys stay data and every label reads as the text the page shows'
        modeInput.options == [[value: 'day', label: 'Day'], [value: 'night', label: 'Night'], [value: 'fields', label: 'Lowercase'],
                              [value: 'Fields', label: 'Uppercase'], [value: 'class', label: 'Class data'],
                              [value: 'metaClass', label: 'Metaclass data'], [value: 'getClass', label: 'Method name data'],
                              [value: 'disabled', label: 'false'], [value: 'count', label: '0'], [value: 'unset', label: '']]

        where:
        useGateways << [true, false]
    }

    def "enum input with Map-shape options has HTML stripped from option values"() {
        given:
        settingsMap.enableRead = true
        // Some capability inputs encode options as a plain Map {value: label}.
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Scene',
                        input: [
                            [name: 'sceneSelect', type: 'enum', title: 'Select scene',
                             description: null, multiple: false, required: false,
                             defaultValue: null,
                             options: [
                                on : '<span style="color:green">On</span>',
                                off: 'Off',
                                fields: '<b>Lowercase</b>',
                                metaClass: '<b>Metaclass data</b>',
                                disabled: false, count: 0, unset: null
                             ], value: 'on']
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [sceneSelect: 'on'],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        def sceneInput = result.page.sections[0].inputs.find { it.name == 'sceneSelect' }
        sceneInput != null
        // Map keys stay data; labels read without HTML, as the text the page shows
        sceneInput.options == [[value: 'on', label: 'On'], [value: 'off', label: 'Off'], [value: 'fields', label: 'Lowercase'],
                               [value: 'metaClass', label: 'Metaclass data'], [value: 'disabled', label: 'false'],
                               [value: 'count', label: '0'], [value: 'unset', label: '']]
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch strips HTML from Map-shape enum option values (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Scene',
                        input: [
                            [name: 'sceneSelect', type: 'enum', title: 'Select scene',
                             description: null, multiple: false, required: false,
                             defaultValue: null,
                             options: [
                                on : '<span style="color:green">On</span>',
                                off: 'Off'
                             ], value: 'on']
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [sceneSelect: 'on'],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        def sceneInput = inner.page.sections[0].inputs.find { it.name == 'sceneSelect' }
        sceneInput != null
        sceneInput.options == [[value: 'on', label: 'On'], [value: 'off', label: 'Off']]

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // appId type coercion (integer arg passes isInteger check)
    // -------------------------------------------------------------------------

    def "integer appId arg is accepted (passes isInteger after toString)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson()
        }

        when:
        // Pass as native integer rather than string — production does .toString().trim().isInteger()
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        result.app.id == 35
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch accepts integer appId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.app.id == 35

        where:
        useGateways << [true, false]
    }

    def "string numeric appId arg '35' is accepted"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson()
        }

        when:
        def result = script.toolGetAppConfig([appId: '35'])

        then:
        result.success == true
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch accepts string numeric appId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: '35'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // bool input sentinel fix (value==true must not be filtered for type="bool")
    // -------------------------------------------------------------------------

    def "bool input with value=true is preserved (not filtered by sentinel)"() {
        given:
        settingsMap.enableRead = true
        // i.value==true is the legitimate "checkbox enabled" state for type="bool".
        // Before the fix, this would be filtered out (sentinel path), making the
        // AI believe the setting was unconfigured.
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Logging',
                        input: [
                            [name: 'logging', type: 'bool', title: 'Enable logging',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: null, value: true]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [logging: true],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        def loggingInput = result.page.sections[0].inputs.find { it.name == 'logging' }
        loggingInput != null
        loggingInput.containsKey('value')
        loggingInput.value == true
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch preserves bool input with value=true (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Logging',
                        input: [
                            [name: 'logging', type: 'bool', title: 'Enable logging',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: null, value: true]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [logging: true],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        def loggingInput = inner.page.sections[0].inputs.find { it.name == 'logging' }
        loggingInput != null
        loggingInput.containsKey('value')
        loggingInput.value == true

        where:
        useGateways << [true, false]
    }

    def "bool input with value=false is preserved"() {
        given:
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Logging',
                        input: [
                            [name: 'logging', type: 'bool', title: 'Enable logging',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: null, value: false]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [logging: false],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        def loggingInput = result.page.sections[0].inputs.find { it.name == 'logging' }
        loggingInput != null
        loggingInput.containsKey('value')
        loggingInput.value == false
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch preserves bool input with value=false (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Logging',
                        input: [
                            [name: 'logging', type: 'bool', title: 'Enable logging',
                             description: null, multiple: false, required: false,
                             defaultValue: null, options: null, value: false]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [logging: false],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        def loggingInput = inner.page.sections[0].inputs.find { it.name == 'logging' }
        loggingInput != null
        loggingInput.containsKey('value')
        loggingInput.value == false

        where:
        useGateways << [true, false]
    }

    def "non-bool input with defaultValue=true is still filtered (sentinel preserved)"() {
        given:
        settingsMap.enableRead = true
        // capability.* inputs use defaultValue=true as a "has configured value" sentinel -- NOT as the
        // selection: with nothing stored the picker reads null (valueSource 'default'), never true.
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Devices',
                        input: [
                            [name: 'mySensor', type: 'capability.motionSensor',
                             title: 'Motion sensor', description: 'Kitchen Motion',
                             multiple: false, required: false,
                             defaultValue: true, options: null, value: null]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [:],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        def sensorInput = result.page.sections[0].inputs.find { it.name == 'mySensor' }
        sensorInput != null
        // Sentinel: a device picker's defaultValue true is never its value; the page fills a picker only from settings
        sensorInput.value == null && sensorInput.valueSource == 'default'
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch filters non-bool input with defaultValue=true sentinel (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def json = JsonOutput.toJson(withElements([
            app       : [id: 35, trueLabel: 'My Rule', label: 'My Rule',
                         name: 'Rule-5.1', disabled: false, installed: true,
                         parentAppId: null, appType: null],
            configPage: [
                name    : 'mainPage',
                title   : 'Settings',
                install : true,
                refreshInterval: null,
                sections: [
                    [
                        title: 'Devices',
                        input: [
                            [name: 'mySensor', type: 'capability.motionSensor',
                             title: 'Motion sensor', description: 'Kitchen Motion',
                             multiple: false, required: false,
                             defaultValue: true, options: null, value: null]
                        ],
                        body: []
                    ]
                ]
            ],
            settings  : [:],
            childApps : []
        ]))
        hubGet.register('/installedapp/configure/json/35') { params -> json }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        def sensorInput = inner.page.sections[0].inputs.find { it.name == 'mySensor' }
        sensorInput != null
        sensorInput.value == null && sensorInput.valueSource == 'default'

        where:
        useGateways << [true, false]
    }

    // -------------------------------------------------------------------------
    // Page controls and Rule Machine disabled actions
    // -------------------------------------------------------------------------

    // RM 5.1's thisActionLabel wraps a disabled action in a red italic span (fw 2.5.2; the
    // selectActions header legend uses the same markup). Shape mirrors a live mainPage actions
    // paragraph, including a condition's green (T) span and a *BROKEN* marker, which is red but
    // NOT italic.
    private static final String RM_ACTIONS_PARAGRAPH =
        "IF (Switch on<span style='color:green'>(T)</span>) THEN\n" +
        "\t<span style='color:red'><i>Notify Pushover: 'Fixed mismatch'\n</i></span>" +
        "\tNotify Pushover: 'still cooling'\n" +
        "\tOn: Lamp <span style='color:red'>*BROKEN*</span>\n" +
        "END-IF"

    private static String rmActionsPageJson(String paragraphHtml, String pageName = 'mainPage') {
        makeAppConfigJson([configPage: [name: pageName, title: 'Rule', install: true, refreshInterval: null,
            sections: [[title: 'Actions', input: [], body: [[element: 'paragraph', description: paragraphHtml]]]]]])
    }

    // Verbatim selectActions row (fw 2.5.2 / RM 5.1; a disabled row's disable<N> button reads
    // 'Enable Action' with a checked icon). N is RM's action index, so after
    // removeAction(index:2) on a 3-action rule the rows are 1 and 3 and there is no disable2.
    private static String rmSelectActionsRow(int n, String rowText, String title) {
        "<tr><th><div class='form-group'><input type='hidden' name='chkBox${n}.type' value='button'></div><div><div class='submitOnChange' onclick='buttonClick(this)' style='color:purple;cursor:pointer;font-size:15px' title='Select for Copy Action'><i class='he-checkbox-unchecked'></i></div></div><input type='hidden' name='settings[chkBox${n}]' value=''></th>" +
        "<td style='text-align:left;min-width:250px' title='Edit Action'><div class='form-group'><input type='hidden' name='${n}.0.false.type' value='button'></div><div><div class='submitOnChange' onclick='buttonClick(this)' data-stateAttribute='doAct' style='color:purple;cursor:pointer;font-size:15px'>${rowText}</div></div><input type='hidden' name='settings[${n}.0.false]' value='' /></td>" +
        "<td><div class='form-group'><input type='hidden' name='disable${n}.type' value='button'></div><div><div class='submitOnChange' onclick='buttonClick(this)' style='color:purple;cursor:pointer;font-size:15px' title='${title}'><i class='${title == 'Enable Action' ? 'he-checkbox-checked' : 'he-checkbox-unchecked'}'></i></div></div><input type='hidden' name='settings[disable${n}]' value=''></td></tr>"
    }

    private static final String RM_SELECT_ACTIONS =
        "<table><tr><th>Actions for <b>R</b><span style='color:red'>           <i>Disabled Action</i></span></th></tr>" +
        rmSelectActionsRow(1, "Log: 'one'", 'Disable Action') +
        rmSelectActionsRow(3, "<span style='color:red'><i>Log: 'three'\n</i></span>", 'Enable Action') +
        "</table>"

    def "a Rule Machine paragraph holding a disabled action lists exactly that row's text; others stay plain text"() {
        given:
        settingsMap.enableRead = true
        def p2 = "\tLog: live4\n\tOn: Lamp <span style='color:red'>*BROKEN*</span>"
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null,
                sections: [
                    [title: 'Actions', input: [], body: [[element: 'paragraph', description: RM_ACTIONS_PARAGRAPH]]],
                    [title: 'More', input: [], body: [[element: 'paragraph', description: p2]]]
                ]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])
        def para = result.page.sections[0].paragraphs[0]

        then: 'of three actions, only the one in the hub marker is listed; the text is the stripped paragraph, no mark of ours'
        para.disabled == ["Notify Pushover: 'Fixed mismatch'"]
        para.text.contains("\tNotify Pushover: 'Fixed mismatch'\n")
        para.text.contains("\tNotify Pushover: 'still cooling'")
        para.text.contains("On: Lamp *BROKEN*")
        !para.text.contains('[DISABLED]')
        !para.text.contains('<span')

        and: 'a red *BROKEN* span is not the disabled marker'
        result.page.sections[1].paragraphs == ["Log: live4\n\tOn: Lamp *BROKEN*"]

        and: 'the scraped lists are gone'
        !result.containsKey('disabledActions')
        !result.containsKey('disabledActionsNote')
        !result.page.sections[0].containsKey('embeddedActions')
    }

    def "disabled rows read the same when firmware classes the spans, and only while Rule Machine's state lists one"() {
        given: 'the 2.5.3 markup: theme classes instead of inline colors'
        settingsMap.enableRead = true
        String classed = RM_ACTIONS_PARAGRAPH.replace("style='color:red'", "class='text-hubitat-danger'").replace("style='color:green'", "class='text-hubitat-success'")
        hubGet.register('/installedapp/configure/json/35') { params -> rmActionsPageJson(classed) }
        script.metaClass._nrState = { Long id -> [disabledActions: disabled, disabledTriggers: []] }

        when:
        def para = script.toolGetAppConfig([appId: 35]).page.sections[0].paragraphs[0]
        def text = para instanceof Map ? para.text : para

        then:
        (para instanceof Map ? para.disabled : null) == listed
        text.contains("Notify Pushover: 'Fixed mismatch'") && !text.contains('<span')

        where:
        disabled | listed
        ['2']    | ["Notify Pushover: 'Fixed mismatch'"]
        []       | null
    }

    def "italic HTML in a live action's own text is not a disabled row"() {
        given:
        settingsMap.enableRead = true
        String paragraph = "\tLog: '<span style='font-size:20px'><i>Alert</i></span> live'\n" +
            "\t<span class='text-hubitat-danger'><i>Log: 'to disable'\n</i></span>"
        hubGet.register('/installedapp/configure/json/35') { params -> rmActionsPageJson(paragraph) }
        script.metaClass._nrState = { Long id -> [disabledActions: ['2'], disabledTriggers: []] }

        expect:
        script.toolGetAppConfig([appId: 35]).page.sections[0].paragraphs[0].disabled == ["Log: 'to disable'"]
    }

    def "a disabled trigger is listed from the trigger table, without the Disabled Trigger legend"() {
        given:
        settingsMap.enableRead = true
        String table = "<table><tr><th>Trigger Events<span class='text-hubitat-danger'>           <i>Disabled Trigger</i></span></th></tr>" +
            "<tr><td><span class='text-hubitat-danger'><i>Switch A turns on</i></span></td></tr><tr><td>Switch B turns off</td></tr></table>"
        hubGet.register('/installedapp/configure/json/35/selectTriggers') { params -> rmActionsPageJson(table, 'selectTriggers') }
        script.metaClass._nrState = { Long id -> [disabledActions: [], disabledTriggers: ['1']] }

        expect:
        script.toolGetAppConfig([appId: 35, pageName: 'selectTriggers']).page.sections[0].paragraphs[0].disabled == ['Switch A turns on']
    }

    def "disabled rows fall back to the page when the rule state cannot be read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            def json = new groovy.json.JsonSlurper().parseText(rmActionsPageJson(RM_ACTIONS_PARAGRAPH))
            json.app.name = appName
            groovy.json.JsonOutput.toJson(json)
        }
        int stateReads = 0
        script.metaClass._nrState = { Long id -> stateReads++; throw new IllegalStateException('Native state is unavailable') }

        when:
        def para = script.toolGetAppConfig([appId: 35]).page.sections[0].paragraphs[0]

        then:
        para.disabled == ["Notify Pushover: 'Fixed mismatch'"]
        stateReads == 1

        where:
        appName << ['Rule-5.1', 'Button Rule-5.1']
    }

    def "a Rule Machine main page's action link lists the disabled rows its summary holds"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null,
                sections: [[title: '', input: [], body: [
                    [element: 'href', page: 'selectTriggers', title: 'Select Trigger Events', description: 'When time is 3:35 PM'],
                    [element: 'href', page: 'selectActions', title: 'Select Actions to Run', description: RM_ACTIONS_PARAGRAPH]
                ]]]]])
        }

        when:
        def hrefs = script.toolGetAppConfig([appId: 35]).page.hrefs

        then:
        hrefs[0] == [page: 'selectTriggers', title: 'Select Trigger Events', description: 'When time is 3:35 PM']
        hrefs[1].disabled == ["Notify Pushover: 'Fixed mismatch'"]
        hrefs[1].description.contains("Notify Pushover: 'still cooling'") && !hrefs[1].description.contains('<span')
    }

    def "selectActions controls name each row's buttons; a disabled action's disable<N> reads 'Enable Action'"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35/selectActions') { params -> rmActionsPageJson(RM_SELECT_ACTIONS, 'selectActions') }

        when:
        def result = script.toolGetAppConfig([appId: 35, pageName: 'selectActions'])
        def buttons = allControls(result).findAll { it.kind == 'button' }
        def named = { String n -> buttons.find { it.name == n } }

        then: 'the form engine read the row buttons, keyed by action index (no disable2)'
        buttons*.name as Set == ['chkBox1', '1.0.false', 'disable1', 'chkBox3', '3.0.false', 'disable3'] as Set
        result.buttons['Select for Copy Action'] == ['chkBox1||', 'chkBox3||']
        named('1.0.false').controlId == '1.0.false||doAct'

        and: 'which action is disabled, and the control that re-enables it'
        named('disable3').title == 'Enable Action'
        named('disable1').title == 'Disable Action'
        named('3.0.false').title.trim() == "Log: 'three'"
        named('1.0.false').title.trim() == "Log: 'one'"

        and: 'the paragraph lists the disabled row, not the legend shown while an action is disabled'
        result.page.sections[0].paragraphs[0].disabled == ["Log: 'three'"]
        !result.page.sections[0].paragraphs[0].text.contains('[DISABLED]')
    }

    def "a page with no disabled Rule Machine action has plain paragraphs and every disable<N> reads 'Disable Action'"() {
        given:
        settingsMap.enableRead = true
        def html = "<table>" + rmSelectActionsRow(1, "Log: 'one'", 'Disable Action') + "</table>"
        hubGet.register('/installedapp/configure/json/35/selectActions') { params -> rmActionsPageJson(html, 'selectActions') }

        when:
        def result = script.toolGetAppConfig([appId: 35, pageName: 'selectActions'])

        then:
        result.page.sections[0].paragraphs[0] instanceof String
        allControls(result).find { it.name == 'disable1' }.title == 'Disable Action'
    }

    def "controls carry an HTML button's title, stateAttribute-keyed controlId and the page's navigation"() {
        given:
        settingsMap.enableRead = true
        def html = "<div class='form-group'><input type='hidden' name='928.type' value='button'></div>" +
            "<div><div class='submitOnChange app-button-link' title='' onclick='buttonClick(this); return false;' " +
            "data-stateAttribute='setManHeat' style='color:red;cursor:pointer;font-size:1em' " +
            "title='Set Heating Setpoint'>68°</div></div><input type='hidden' name='settings[928]' value=''>"
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                app: [id: 35, trueLabel: 'Tstat', label: 'Tstat', name: 'Thermostat Controller', disabled: false, installed: true,
                      appType: [name: 'Thermostat Controller', namespace: 'hubitat']],
                configPage: [name: 'mainPage', title: 'Tstat', install: true, refreshInterval: null,
                    sections: [[title: 'Main', input: [], body: [[element: 'paragraph', description: html]]]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.buttons == ['Set Heating Setpoint': ['928||setManHeat']]
        allControls(result).find { it.kind == 'navigation' }.controlId == '_action_update|Done|'
    }

    @spock.lang.Unroll
    def "RM's raw less-than comparator survives tag stripping (#cmp) in paragraphs and control titles"() {
        given:
        settingsMap.enableRead = true
        // RM renders the comparator as a raw `<` inside span markup (captured from a hub log line);
        // a bare `<[^>]+>` tag pattern swallowed "< 100<span ...>" as one tag (issue #508).
        def cond = "IF (Variable local<span style='color:black'>(0)</span> is ${cmp} 100<span style='color:green'>(T)</span><span style='color:green'> [TRUE]</span>) THEN"
        def html = "${cond}\n" +
            "<input type='hidden' name='1.0.true.type' value='button'>" +
            "<div class='submitOnChange' onclick='buttonClick(this)' data-stateAttribute='doAct' style='color:purple'>${cond}</div>" +
            "<input type='hidden' name='settings[1.0.true]' value=''>"
        hubGet.register('/installedapp/configure/json/35/selectActions') { params -> rmActionsPageJson(html, 'selectActions') }

        when:
        def result = script.toolGetAppConfig([appId: 35, pageName: 'selectActions'])

        then:
        result.page.sections[0].paragraphs[0].contains("IF (Variable local(0) is ${cmp} 100(T) [TRUE]) THEN")
        allControls(result).find { it.name == '1.0.true' }.title == "IF (Variable local(0) is ${cmp} 100(T) [TRUE]) THEN"

        and: 'the direct helper agrees'
        script.stripAppConfigHtml(cond) == "IF (Variable local(0) is ${cmp} 100(T) [TRUE]) THEN"

        where:
        cmp << ['<', '<=']
    }

    def "a long Rule Machine action summary holding a raw '<' and brace text comes back whole, in linear time"() {
        given:
        settingsMap.enableRead = true
        // RM joins every action row into the action link's summary without escaping user text (#603): one
        // '<' turned on a brace strip that was quadratic (~40 s here at this size) and erased every row
        // before a '{...:...}'.
        def rows = ["Log: 'Battery < 20%'", "Log: 'payload {\"mode\": \"away\"}'"] +
            (1..30).collect { "Log: '${it} ${'abcdefghij' * 350}'".toString() }
        def summary = rows.join('\n')
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null,
                sections: [[title: '', input: [], body: [
                    [element: 'href', page: 'selectActions', title: 'Select Actions to Run', description: summary]]]]]])
        }

        when:
        long started = System.currentTimeMillis()
        def hrefs = script.toolGetAppConfig([appId: 35]).page.hrefs
        long elapsed = System.currentTimeMillis() - started

        then:
        hrefs[0].description == summary
        elapsed < 5000
    }

    def "the Local Variables table button's title carries no CSS (fw 2.5.3 rule page)"() {
        given:
        settingsMap.enableRead = true
        def table = "<b>Local Variables</b> (Manage on Actions Page)\n<div class='form-group'><input type='hidden' name='lvTable.type' value='button'></div>" +
            "<div><div class='submitOnChange app-button-link text-color' onclick='buttonClick(this); return false;' data-stateAttribute='lvTable' style='cursor:pointer;font-size:15px' title=''>" +
            "<style>.mdl-data-table tbody tr:hover{background-color:inherit} .tstat-col td {font-size:15px }</style>" +
            "<div style='overflow-x:auto'><table class='mdl-data-table tstat-col'><thead><tr><th>Name</th><th>Type</th><th>Value</th></tr></thead>" +
            "<tr><td><i>count</i></td><td>Number</td><td>5</td></tr></table></div></div></div><input type='hidden' name='settings[lvTable]' value=''>"
        hubGet.register('/installedapp/configure/json/35') { params -> rmActionsPageJson(table) }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        def button = allControls(result).find { it.name == 'lvTable' }
        button.title == 'NameTypeValuecountNumber5'
        !result.page.sections[0].paragraphs[0].contains('{')
    }

    def "embedded <style> and <script> elements are dropped with their bodies; brace text outside them stays"() {
        expect:
        script.stripAppConfigHtml(html) == expected

        where:
        html                                                                                                                    || expected
        "<style>.mdl-data-table tbody tr:hover{background-color:inherit} .tstat-col td {font-size:12px }</style><b>Local Variables</b>" || 'Local Variables'
        "Pick <script>{ \$(\"[name*=x]\").click(); }</script>actions"                                                           || 'Pick actions'
        "<SCRIPT type='text/javascript'>\nvar a = {b: 1};\n</SCRIPT>Log: 'x < y {k: v}'"                                        || "Log: 'x < y {k: v}'"
        "Log: 'a < b' then <script>"                                                                                             || "Log: 'a < b' then"
    }

    def "a raw '<' that starts no tag is kept, and no tag match runs across one"() {
        expect:
        script.stripAppConfigHtml(html) == expected

        where:
        html                                                                  || expected
        "<div>Log: 'a<b'\n</div><div>Log: 'x<y and z'\n</div>"                || "Log: 'a<b'\nLog: 'x<y and z'"
        "Log: 'a<b'\nLog: 'c>d'"                                              || "Log: 'a<b'\nLog: 'c>d'"
        "IF a<b</div>"                                                        || 'IF a<b'
        "Log: 'x<y and z'\nLog: 'c>d'"                                        || "Log: 'x<y and z'\nLog: 'c>d'"
        "<div>Log: 'a<b c>d'\n</div>"                                         || "Log: 'a<b c>d'"
        "<option value='1' selected>one</option><input type=checkbox checked/>" || 'one'
        "<font color=red>r</font><a href=/x/y>l</a><span data-x='1' >s</span>"  || 'rls'
        "<i style='font-size:1.25rem' class='material-icons' style:'vertical-align:middle'>x</i>" || 'x'
        "<option selected>one</option><td nowrap class='a'>two</td>"           || 'onetwo'
        "<div class='x'>t</div><br/><BR><input type='hidden' name='n'><!-- c -->" || 't'
        "<td\n class='a'>cell</td><my-el data-x='1'>e</my-el>"                 || 'celle'
    }

    def "a non-RM app's red italic span is ordinary emphasis, not a disabled flag"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([
                app: [id: 35, trueLabel: 'Hall', label: 'Hall', name: 'Room Lights', disabled: false, installed: true,
                      appType: [name: 'Room Lights', namespace: 'hubitat']],
                configPage: [name: 'mainPage', title: 'Hall', install: true, refreshInterval: null,
                    sections: [[title: 'Main', input: [], body: [[element: 'paragraph', description: "<span style='color:red'><i>Warning: battery low\n</i></span>"]]]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        result.page.sections[0].paragraphs == ['Warning: battery low']
    }

    def "a page the form engine cannot model still reads its inputs' identity, with formError instead of controls and no values"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            makeAppConfigJson([configPage: [name: 'mainPage', title: 'Rule', install: true, refreshInterval: null, sections: [[title: 'S', input: [
                [element: 'input', name: 'dup', type: 'text', title: 'First'],
                [element: 'input', name: 'dup', type: 'text', title: 'Second']], body: []]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.success == true
        result.page.sections[0].inputs == [[name: 'dup', type: 'text', title: 'First']]
        !result.containsKey('controls')
        result.formError == 'Native form contains ambiguous fields'
        result.note.contains('Input values and controls are withheld') && result.note.contains('includeSettings=true')
    }

    def "a page the form engine cannot model still masks a credential-named text input's stored true in its text"() {
        given: 'the page types authToken as text, so its stored "true" is a credential'
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params ->
            userAppConfigJson([settings: [authToken: 'true'], configPage: [name: 'mainPage', title: 'App', install: true, refreshInterval: null, sections: [[title: 'S', input: [
                [element: 'input', name: 'authToken', type: 'text', title: 'First'],
                [element: 'input', name: 'authToken', type: 'text', title: 'Second']],
                body: [[element: 'paragraph', description: 'Token is true']]]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.formError == 'Native form contains ambiguous fields'
        result.page.sections[0].paragraphs == ['Token is ***redacted (password)***']
    }

    @spock.lang.Unroll
    def "_rmIsRuleAppType('#namespace', '#name') == #expected"() {
        expect:
        script._rmIsRuleAppType(namespace, name) == expected

        where:
        namespace | name               | expected
        'hubitat' | 'Rule-5.1'         | true
        'hubitat' | 'Button Rule-5.1'  | true
        'hubitat' | 'Rule-6.0'         | true
        'hubitat' | 'Rule Machine'     | false
        'hubitat' | 'Room Lights'      | false
        'hubitat' | 'My Rule-5.1'      | false
        'hubitat' | 'rule-5.1'         | false
        'hubitat' | null               | false
        'acme'    | 'Rule-5.1'         | false
        null      | 'Rule-5.1'         | false
    }

    @spock.lang.Unroll
    def "hub_get_app_config via dispatch returns controls and the disabled rows (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35/selectActions') { params -> rmActionsPageJson(RM_SELECT_ACTIONS, 'selectActions') }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, pageName: 'selectActions'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.page.sections[0].paragraphs[0].disabled == ["Log: 'three'"]
        allControls(inner).find { it.name == 'disable3' }.title == 'Enable Action'

        where:
        useGateways << [true, false]
    }

    // ---- what the hub keeps beside the page: child-app groups, and the config of apps with their own editor ----

    private static String builtInAppJson(int id, String type) {
        makeAppConfigJson([app: [id: id, trueLabel: null, label: type, name: type, disabled: false, installed: true, parentAppId: null,
                                 appType: [name: type, namespace: 'hubitat', system: true]], settings: [:], childApps: []])
    }

    @spock.lang.Unroll
    def "an app with child apps lists its groups in the shape the group operation takes (dispatch=#viaDispatch)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/grouping/35') { params ->
            '{"success":true,"message":null,"grouping":{"parent":{"id":35,"name":"Rule Machine"},"groups":[{"id":1,"name":"Lights","apps":[{"id":101,"name":"Sub Rule"}]},{"id":2,"name":"Empty","apps":[]}],"ungroupedApps":[],"childCount":1}}'
        }

        when:
        def result = viaDispatch ? mcpDriver.parseInner(mcpDriver.callTool('hub_get_app_config', [appId: '35'])) : script.toolGetAppConfig([appId: '35'])

        then:
        result.success == true
        result.childAppGroups == [[id: 1, name: 'Lights', appIds: [101]], [id: 2, name: 'Empty', appIds: []]]
        !result.containsKey('childAppGroupsNote')

        where:
        viaDispatch << [false, true]
    }

    @spock.lang.Unroll
    def "a failed group read leaves a note and the rest of the answer: #label"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/grouping/35') { params -> if (!body) throw new RuntimeException('Read timed out'); body }

        when:
        def result = script.toolGetAppConfig([appId: '35'])

        then:
        result.success == true
        result.childApps*.id == [101]
        !result.containsKey('childAppGroups')
        result.childAppGroupsNote.contains(text)

        where:
        label         | body                                                    || text
        'the read'    | null                                                    || 'Read timed out'
        'the hub'     | '{"success":false,"message":"Installed app not found"}' || 'Installed app not found'
        'not JSON'    | '<html></html>'                                         || 'was not a JSON object'
    }

    def "an app without child apps costs no group read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson([childApps: []]) }

        when:
        def result = script.toolGetAppConfig([appId: '35'])

        then:
        !result.containsKey('childAppGroups') && !result.containsKey('childAppGroupsNote')
        !hubGet.calls.any { it.path.toString().startsWith('/installedapp/grouping/') }
    }

    def "groups that would pass the response limit are left out, and the page still comes back"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/35') { params -> makeAppConfigJson() }
        hubGet.register('/installedapp/grouping/35') { params ->
            JsonOutput.toJson([success: true, grouping: [groups: [[id: 1, name: 'x' * 99000, apps: []]]]])
        }

        when:
        def result = script.toolGetAppConfig([appId: '35'])

        then:
        result.success == true
        result.page.sections
        !result.containsKey('childAppGroups')
        result.responseLimitNote.contains('childAppGroups')
    }

    @spock.lang.Unroll
    def "a Climate Scheduler read carries its config and status (dispatch=#viaDispatch)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/19') { params -> builtInAppJson(19, 'Climate scheduler') }
        hubGet.register('/app/climateSchedulerJson/19') { params ->
            '{"document":{"version":1,"unit":"F","season":"off","areas":[],"schedules":[],"fanGroups":[],"ceilingFans":[]},"revision":0,"status":{"lastRun":1,"errors":[],"devices":[]}}'
        }

        when:
        def result = viaDispatch ? mcpDriver.parseInner(mcpDriver.callTool('hub_get_app_config', [appId: '19'])) : script.toolGetAppConfig([appId: '19'])

        then:
        result.success == true
        result.config.season == 'off'
        result.configStatus.errors == []

        where:
        viaDispatch << [false, true]
    }

    def "a Climate Scheduler whose config cannot be read still returns its page, with a note"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/19') { params -> builtInAppJson(19, 'Climate scheduler') }
        hubGet.register('/app/climateSchedulerJson/19') { params -> '{"success":false,"message":"Climate scheduler not found"}' }

        when:
        def result = script.toolGetAppConfig([appId: '19'])

        then:
        result.success == true
        !result.containsKey('config')
        result.configNote.contains('Climate scheduler not found')
    }

    @spock.lang.Unroll
    def "a Room Occupancy Lighting read takes the room from the app's state: #label"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/25') { params -> builtInAppJson(25, 'Room Occupancy Lighting') }
        hubGet.register('/installedapp/statusJson/25') { params -> JsonOutput.toJson([installedApp: [id: 25], appSettings: [], appState: state]) }
        hubGet.register('/app/roomOccupancyLighting/1/config') { params ->
            JsonOutput.toJson([success: true, message: '', config: [enabled: true, appId: owner, roomId: 1, offDelayMinutes: 5]])
        }

        when:
        def result = script.toolGetAppConfig([appId: '25'])

        then:
        result.success == true
        result.config?.offDelayMinutes == delay
        note == null ? result.configNote == null : result.configNote.contains(note)

        where:
        label                      | state                         | owner || delay | note
        'named'                    | [[name: 'roomId', value: 1]]  | 25    || 5     | null
        'not in the state'         | []                            | 25    || null  | "the app's state does not name its room"
        'a room of another app'    | [[name: 'roomId', value: 1]]  | 26    || null  | 'room 1 is held by app 26'
    }

    def "a room app whose status cannot be read says why, after one try"() {
        given:
        settingsMap.enableRead = true
        int tries = 0
        hubGet.register('/installedapp/configure/json/25') { params -> builtInAppJson(25, 'Room Occupancy Lighting') }
        hubGet.register('/installedapp/statusJson/25') { params -> tries++; throw new RuntimeException('status timed out') }

        when:
        def result = script.toolGetAppConfig([appId: '25', includeStatus: true])

        then:
        tries == 1
        !result.containsKey('config')
        result.configNote.contains('status timed out')
    }

    @spock.lang.Unroll
    def "an oversized #big of a Climate Scheduler is left out before anything the caller asked for"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/installedapp/configure/json/19') { params -> builtInAppJson(19, 'Climate scheduler') }
        hubGet.register('/installedapp/statusJson/19') { params -> JsonOutput.toJson([installedApp: [id: 19], appSettings: [], appState: [[name: 'lastRun', value: 7]]]) }
        hubGet.register('/app/climateSchedulerJson/19') { params ->
            JsonOutput.toJson([document: [season: big == 'config' ? 'x' * 99000 : 'off'], revision: 0, status: [errors: [big == 'configStatus' ? 'x' * 99000 : '']]])
        }

        when:
        def result = script.toolGetAppConfig([appId: '19', includeStatus: true])

        then:
        result.success == true
        result.appState*.value == [7]
        !result.containsKey(big)
        result.containsKey('config') == (big != 'config')
        result.responseLimitNote.contains(big)

        where:
        big << ['configStatus', 'config']
    }
}
