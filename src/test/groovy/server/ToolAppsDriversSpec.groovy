package server

import support.HubHttpException
import support.ToolSpecBase

/**
 * Spec for the hub_read_apps_code gateway tools: the list and source tools live in libraries/mcp-code-management-lib.groovy,
 * the backup tools in libraries/mcp-item-backups-lib.groovy:
 *
 * - toolListHubApps       -> hub_list_apps(scope='types')
 * - toolListHubDrivers    -> hub_list_drivers
 * - toolListApps          -> hub_list_apps     (scope check; then toolListHubApps or toolListInstalledApps)
 * - toolListLibraries     -> hub_list_libraries
 * - toolGetSource         -> hub_get_source    (type:'app'|'driver'|'library', apps and drivers read /<type>/ajax/code)
 * - toolListItemBackups   -> hub_list_backups  (reads the backup index kept in File Manager)
 * - toolGetItemBackup     -> hub_get_backup    (reads that index + downloadHubFile)
 *
 * All of them are gated centrally on the Read master in executeTool —
 * tests that exercise the happy path seed settingsMap.enableRead = true. The
 * OFF-state tests drive the central gate via script.executeTool(...).
 *
 * Mocking strategy (see docs/testing.md):
 *   - hubInternalGet   — routed by HarnessSpec via hubGet.register(path) closures.
 *   - downloadHubFile  — purely dynamic, stubbed per-test on script.metaClass.
 *   - uploadHubFile    — purely dynamic, stubbed per-test on script.metaClass
 *                        (only needed for large-source paths in hub_get_source).
 *
 * Each tool also has "via dispatch" features that fire
 * it through {@code mcpDriver.callTool} so the production
 * envelope path (JSON-RPC parse → tools/call → executeTool routing → error
 * mapping → response wrapping) is covered alongside the unit-level tool
 * internals. Most dispatch features are @Unroll'd across useGateways true/false.
 */
class ToolAppsDriversSpec extends ToolSpecBase {

    private void enableRead() {
        settingsMap.enableRead = true
    }

    // -------- toolListHubApps --------

    def "hub_list_apps throws when Read tools are disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_list_apps', [scope: 'types'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    @spock.lang.Unroll
    def "hub_list_apps via dispatch returns an isError validation result when Read tools disabled (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_list_apps', [scope: 'types'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    // scope='types' keeps /hub2/userAppTypes as its primary source (the Apps Code registry:
    // user code classes with class id + usedBy, incl. child-app templates). It layers `menu`
    // and the built-in (systemAppTypes) types on from one supplementary /hub2/appsList read.
    // App One is present in the appsList catalog (menu enriched by id); App Two is a child-app
    // template absent from that catalog (menu stays null).
    private static final String USER_APP_TYPES = '''[
        {"id": 1, "name": "App One", "namespace": "acme", "oauth": "enabled", "lastModified": "2026-12-15T01:38:36+0000", "usedBy": [{"id": 50, "name": "My App"}]},
        {"id": 2, "name": "App Two", "namespace": "acme", "oauth": "disabled", "lastModified": "2026-12-15T01:38:36+0000", "usedBy": []}
    ]'''
    private static final String APPS_LIST_ENRICH = '''{
        "apps": [],
        "userAppTypes": [
            {"id": 1, "name": "App One", "namespace": "acme", "menu": "Integrations"}
        ],
        "systemAppTypes": [
            {"id": 90, "name": "Rule Machine", "namespace": "hubitat", "menu": "Automations"}
        ]
    }'''

    private void registerTypeEndpoints() {
        hubGet.register('/hub2/userAppTypes') { params -> USER_APP_TYPES }
        hubGet.register('/hub2/appsList') { params -> APPS_LIST_ENRICH }
    }

    def "hub_list_apps returns community code types enriched with menu, then appended built-in types"() {
        given:
        enableRead()
        registerTypeEndpoints()

        when:
        def result = script.toolListHubApps([:])

        then: 'community code types first (menu enriched from appsList), then built-in types'
        !result.containsKey('source')
        result.count == 3
        result.apps*.name == ['App One', 'App Two', 'Rule Machine']

        and: '#6 — bulk built-in vs community flags (both aliases carry the same value)'
        result.apps*.system == [false, false, true]
        result.apps*.isBuiltIn == [false, false, true]

        and: '#5 — menu enriched for a catalog type, null for an unlisted child template, inline for built-in'
        result.apps*.menu == ['Integrations', null, 'Automations']

        and: 'the Apps Code registry fields (class id + usedBy) survive untouched for community types'
        def appOne = result.apps.find { it.name == 'App One' }
        appOne.id == 1
        appOne.usedBy == [[id: 50, name: 'My App']]
    }

    @spock.lang.Unroll
    def "hub_list_apps via dispatch returns menu + built-in split (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        registerTypeEndpoints()

        when:
        def response = mcpDriver.callTool('hub_list_apps', [scope: 'types'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        !inner.containsKey('source')
        inner.count == 3
        inner.apps*.name == ['App One', 'App Two', 'Rule Machine']
        inner.apps*.system == [false, false, true]
        inner.apps*.isBuiltIn == [false, false, true]
        inner.apps*.menu == ['Integrations', null, 'Automations']

        where:
        useGateways << [true, false]
    }

    def "hub_list_apps enriches community menu by namespace+name when the class id does not line up"() {
        given: 'appsList keys the same type under a different id (matched by namespace+name)'
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params ->
            '[{"id": 1, "name": "App One", "namespace": "acme"}]'
        }
        hubGet.register('/hub2/appsList') { params ->
            '{"apps": [], "userAppTypes": [{"id": 777, "name": "App One", "namespace": "acme", "menu": "Apps"}], "systemAppTypes": []}'
        }

        when:
        def result = script.toolListHubApps([:])

        then:
        result.apps*.menu == ['Apps']
        result.apps*.system == [false]
    }

    def "hub_list_apps degrades to community-only with a note when appsList enrichment fails"() {
        given: 'the code registry reads, but the enrichment endpoint is unavailable'
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> USER_APP_TYPES }
        hubGet.register('/hub2/appsList') { params -> throw new RuntimeException('appsList down') }

        when:
        def result = script.toolListHubApps([:])

        then: 'community types still list (system=false, menu null); no built-ins; a note explains'
        !result.containsKey('source')
        result.count == 2
        result.apps*.name == ['App One', 'App Two']
        result.apps*.system == [false, false]
        result.apps*.menu == [null, null]
        result.note.startsWith('Built-in app types are missing from this list and community types have no menu tab')
        result.note.contains('appsList down')
        result.note.contains('Retry before concluding')
    }

    @spock.lang.Unroll
    def "hub_list_apps says built-in types are missing when appsList answers #label"() {
        given:
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> USER_APP_TYPES }
        hubGet.register('/hub2/appsList') { params -> body }

        when:
        def result = script.toolListApps([scope: 'types', nameFilter: 'Rule Machine'])

        then:
        result.count == 0
        result.note.contains(expected)

        where:
        label                   | body                                | expected
        'nothing'               | null                                | 'could not be read (an empty response)'
        'an unexpected shape'   | '{"apps": []}'                      | 'could not be read (an unexpected shape)'
        'no built-in type list' | '{"apps": [], "userAppTypes": []}'  | 'built-in app types are missing from this list'
    }

    def "hub_list_apps scope=types pages with a cursor and stays whole without one"() {
        given:
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> groovy.json.JsonOutput.toJson((1..60).collect { [id: it, name: "App ${it}".toString(), namespace: 'acme'] }) }
        hubGet.register('/hub2/appsList') { params -> '{"apps": [], "userAppTypes": [], "systemAppTypes": []}' }

        when:
        def whole = script.toolListApps([scope: 'types'])
        def first = script.toolListApps([scope: 'types', cursor: ''])
        def second = script.toolListApps([scope: 'types', cursor: first.nextCursor])

        then:
        whole.count == 60 && !whole.containsKey('nextCursor') && !whole.containsKey('total')
        first.count == 50 && first.total == 60 && first.nextCursor == '50'
        second.count == 10 && second.total == 60 && !second.containsKey('nextCursor')
        (first.apps + second.apps)*.name == whole.apps*.name
    }

    @spock.lang.Unroll
    def "hub_list_apps scope='types' returns success:false when the Apps Code list #label"() {
        given:
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> if (body instanceof Exception) throw body; body }

        def records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message] }

        when:
        def result = script.toolListApps([scope: 'types'])

        then: 'a failure, not a partial list from somewhere else'
        records.any { it.level == 'error' && it.message.startsWith('hub_list_apps could not read') && it.message.contains(reason) }
        result.success == false
        result.error.contains(reason)
        result.note.contains('Retry')
        !result.containsKey('apps')
        !result.containsKey('rawResponse')

        where:
        label                 | body                                     | reason
        'is not JSON'         | '<html>not json</html>'                  | 'not JSON'
        'is not a list'       | '{"unexpected":"shape"}'                 | 'not a list'
        'is empty'            | null                                     | 'empty response'
        'cannot be read'      | new RuntimeException('endpoint down')    | 'endpoint down'
    }

    @spock.lang.Unroll
    def "hub_list_apps via dispatch marks an unreadable Apps Code list as an error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> '<html>not json</html>' }

        when:
        def response = mcpDriver.callTool('hub_list_apps', [scope: 'types'])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('not JSON')
        !inner.containsKey('rawResponse')

        where:
        useGateways << [true, false]
    }

    def "hub_list_apps scope='types' never lists the MCP child apps in place of a failed read"() {
        given:
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params -> throw new RuntimeException('endpoint not available') }
        childAppsList << new support.TestChildApp(id: 77L, label: 'MCP Rule A')

        when:
        def result = script.toolListApps([scope: 'types'])

        then:
        result.success == false
        result.error.contains('endpoint not available')
        !groovy.json.JsonOutput.toJson(result).contains('MCP Rule A')
    }

    @spock.lang.Unroll
    def "hub_list_apps refuses #label before any hub read"() {
        given:
        enableRead()

        when:
        script.toolListApps(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                              | args                                           | expected
        'an unknown scope'                 | [scope: 'everything']                          | "scope must be 'instances' or 'types'"
        'filter with scope=types'          | [scope: 'types', filter: 'user']               | "filter applies only to scope='instances'"
        'includeHidden with scope=types'   | [scope: 'types', includeHidden: true]          | "includeHidden applies only to scope='instances'"
        'both with scope=types'            | [scope: 'types', filter: 'all', includeHidden: true] | "filter and includeHidden apply only to scope='instances'"
        'a quoted includeHidden'           | [includeHidden: 'true']                        | "includeHidden must be a JSON boolean (true or false, unquoted), got 'true'"
        'a quoted false with scope=types'  | [scope: 'types', includeHidden: 'false']       | "includeHidden must be a JSON boolean (true or false, unquoted), got 'false'"
    }

    def "hub_list_apps scope='types' accepts the includeHidden default a client may fill in"() {
        given:
        enableRead()
        registerTypeEndpoints()

        expect:
        script.toolListApps([scope: 'types', includeHidden: false, filter: null]).count == 3
        mcpDriver.parseInner(mcpDriver.callTool('hub_list_apps', [scope: 'types', includeHidden: false])).count == 3
    }

    @spock.lang.Unroll
    def "hub_list_apps via dispatch refuses #label as a validation error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()

        when:
        def response = mcpDriver.callTool('hub_list_apps', args)

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                     | args                               | expected                                    | useGateways
        'an unknown scope'        | [scope: 'everything']              | "scope must be 'instances' or 'types'"      | true
        'an unknown scope'        | [scope: 'everything']              | "scope must be 'instances' or 'types'"      | false
        'filter with scope=types' | [scope: 'types', filter: 'user']   | "filter applies only to scope='instances'"  | true
        'filter with scope=types' | [scope: 'types', filter: 'user']   | "filter applies only to scope='instances'"  | false
    }

    // -------- toolListHubDrivers --------

    def "hub_list_drivers throws when Read tools are disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_list_drivers', [:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    @spock.lang.Unroll
    def "hub_list_drivers via dispatch returns an isError validation result when Read tools disabled (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_list_drivers', [:])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    def "hub_list_drivers returns parsed drivers from the hub API"() {
        given:
        enableRead()
        hubGet.register('/hub2/userDeviceTypes') { params ->
            '[{"id": 10, "name": "Generic Z-Wave Switch", "namespace": "acme", "capabilities": "Switch", "lastModified": "2026-12-15T01:38:32+0000", "usedBy": [{"id": 4, "name": "Hall Switch"}]}]'
        }

        when:
        def result = script.toolListHubDrivers([:])

        then:
        !result.containsKey('source')
        result.count == 1
        result.drivers[0].name == 'Generic Z-Wave Switch'
    }

    @spock.lang.Unroll
    def "hub_list_drivers via dispatch returns parsed drivers from the hub API (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/hub2/userDeviceTypes') { params ->
            '[{"id": 10, "name": "Generic Z-Wave Switch", "namespace": "acme", "capabilities": "Switch", "lastModified": "2026-12-15T01:38:32+0000", "usedBy": [{"id": 4, "name": "Hall Switch"}]}]'
        }

        when:
        def response = mcpDriver.callTool('hub_list_drivers', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        !inner.containsKey('source')
        inner.count == 1
        inner.drivers[0].name == 'Generic Z-Wave Switch'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_drivers include=#include returns success:false when the hub list #label"() {
        given:
        enableRead()
        hubGet.register(path) { params -> if (body instanceof Exception) throw body; body }

        when:
        def result = script.toolListHubDrivers([include: include])

        then:
        result.success == false
        result.error.contains(reason)
        result.note.contains('Retry')
        !result.containsKey('drivers')
        !result.containsKey('rawResponse')

        where:
        include | path                    | label             | body                                         | reason
        'user'  | '/hub2/userDeviceTypes' | 'cannot be read'  | new RuntimeException('Connection refused')   | 'Connection refused'
        'user'  | '/hub2/userDeviceTypes' | 'is not JSON'     | '<html>login</html>'                         | 'not JSON'
        'user'  | '/hub2/userDeviceTypes' | 'is not a list'   | '{"a":1}'                                    | 'not a list'
        'user'  | '/hub2/userDeviceTypes' | 'is empty'        | null                                         | 'empty response'
        'all'   | '/device/drivers'       | 'cannot be read'  | new RuntimeException('Connection refused')   | 'Connection refused'
        'all'   | '/device/drivers'       | 'has no drivers'  | '{"unexpected":"shape"}'                     | 'no driver list'
        'all'   | '/device/drivers'       | 'is not JSON'     | '<html>login</html>'                         | 'not JSON'
        'all'   | '/device/drivers'       | 'is empty'        | null                                         | 'empty response'
    }

    @spock.lang.Unroll
    def "hub_list_drivers via dispatch marks an unreadable include=#include list as an error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register(path) { params -> throw new RuntimeException('Connection refused') }

        when:
        def response = mcpDriver.callTool('hub_list_drivers', [include: include])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('Connection refused')

        where:
        include | path                    | useGateways
        'user'  | '/hub2/userDeviceTypes' | true
        'user'  | '/hub2/userDeviceTypes' | false
        'all'   | '/device/drivers'       | true
        'all'   | '/device/drivers'       | false
    }

    // -------- toolListHubDrivers include=all (full driver-type catalog) --------

    def "hub_list_drivers include=all classifies user/virtual/system buckets and skips dep + Hidden"() {
        given:
        enableRead()
        hubGet.register('/device/drivers') { params ->
            '''{"drivers":[
                {"id":1,"name":"My Custom Driver","namespace":"acme","type":"usr","category":"User"},
                {"id":2,"name":"Virtual Switch","namespace":"hubitat","type":"sys","category":"Switches"},
                {"id":3,"name":"Generic Z-Wave Switch","namespace":"hubitat","type":"sys","category":"Switches"},
                {"id":4,"name":"Some Dependency","namespace":"hubitat","type":"dep","category":"Lib"},
                {"id":5,"name":"Internal Thing","namespace":"hubitat","type":"sys","category":"Hidden"}
            ]}'''
        }

        when:
        def result = script.toolListHubDrivers([include: 'all'])

        then: 'dep + Hidden rows are dropped, the rest are bucketed'
        !result.containsKey('source')
        result.include == 'all'
        result.count == 3
        result.drivers.find { it.name == 'My Custom Driver' }.bucket == 'user'
        result.drivers.find { it.name == 'Virtual Switch' }.bucket == 'virtual'
        result.drivers.find { it.name == 'Generic Z-Wave Switch' }.bucket == 'system'
        !result.drivers.any { it.name == 'Some Dependency' }
        !result.drivers.any { it.name == 'Internal Thing' }

        and: 'each id is stringified for chaining into hub_create_device'
        result.drivers.find { it.name == 'My Custom Driver' }.id == '1'
    }

    @spock.lang.Unroll
    def "hub_list_drivers via dispatch include=all returns the bucketed catalog (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/device/drivers') { params ->
            '{"drivers":[{"id":2,"name":"Virtual Switch","namespace":"hubitat","type":"sys","category":"Switches"}]}'
        }

        when:
        def response = mcpDriver.callTool('hub_list_drivers', [include: 'all'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        !inner.containsKey('source')
        inner.include == 'all'
        inner.count == 1
        inner.drivers[0].bucket == 'virtual'
        inner.drivers[0].id == '2'

        where:
        useGateways << [true, false]
    }

    def "hub_list_drivers include=user (default) still uses the userDeviceTypes endpoint"() {
        given:
        enableRead()
        hubGet.register('/hub2/userDeviceTypes') { params -> '[{"id": 10, "name": "Generic Z-Wave Switch", "namespace": "acme", "capabilities": "Switch", "lastModified": "2026-12-15T01:38:32+0000", "usedBy": [{"id": 4, "name": "Hall Switch"}]}]' }

        when:
        def result = script.toolListHubDrivers([:])

        then: 'the all-catalog endpoint was never touched'
        result.include == 'user'
        !result.containsKey('source')
        !hubGet.calls.any { it.path == '/device/drivers' }
    }

    def "hub_list_apps types nameFilter narrows the list and its count, ignoring case and markup"() {
        given:
        enableRead()
        hubGet.register('/hub2/userAppTypes') { params ->
            '[{"id": 1, "name": "App One", "namespace": "acme", "usedBy": []}, {"id": 2, "name": "<b>APP</b> Two", "namespace": "acme", "usedBy": []}]'
        }
        hubGet.register('/hub2/appsList') { params -> APPS_LIST_ENRICH }

        when:
        def result = script.toolListHubApps([nameFilter: 'app two'])

        then:
        result.apps*.id == [2]
        result.count == 1
    }

    def "hub_list_drivers nameFilter keeps only drivers whose name contains the text"() {
        given:
        enableRead()
        hubGet.register('/device/drivers') { params ->
            '{"drivers":[{"id":837,"name":"Virtual Switch","namespace":"hubitat","type":"sys"},{"id":812,"name":"Virtual Dimmer","namespace":"hubitat","type":"sys"},{"id":5,"name":"Generic Zigbee Switch","namespace":"hubitat","type":"sys"}]}'
        }

        when:
        def result = script.toolListHubDrivers([include: 'all', nameFilter: 'virtual switch'])

        then:
        result.drivers*.id == ['837']
        result.count == 1
    }

    def "hub_list_drivers nameFilter matches the name only, not the driver's type"() {
        given:
        enableRead()
        hubGet.register('/device/drivers') { params ->
            '{"drivers":[{"id":837,"name":"Virtual Switch","namespace":"hubitat","type":"sys"}]}'
        }

        expect:
        script.toolListHubDrivers([include: 'all', nameFilter: 'sys']).drivers == []
    }

    def "hub_list_drivers include=user keeps each row's type, and nameFilter still matches the name only"() {
        given: "the user list returns rows whole, type included, so a type match would show here"
        enableRead()
        hubGet.register('/hub2/userDeviceTypes') { params ->
            '[{"id":901,"name":"Porch Sensor","namespace":"me","type":"usr"},{"id":902,"name":"usr helper","namespace":"me","type":"usr"}]'
        }

        when:
        def result = script.toolListHubDrivers([include: 'user', nameFilter: 'usr'])

        then:
        result.drivers*.id == [902]
        result.drivers[0].type == 'usr'
    }

    def "hub_list_drivers include=all pages without a cursor; include=user stays whole"() {
        given: 'sixty drivers in each list'
        enableRead()
        def rows = (1..60).collect { [id: it, name: "Driver ${it}".toString(), namespace: 'hubitat', type: 'sys', category: 'Switches'] }
        hubGet.register('/device/drivers') { params -> groovy.json.JsonOutput.toJson([drivers: rows]) }
        hubGet.register('/hub2/userDeviceTypes') { params -> groovy.json.JsonOutput.toJson(rows.collect { [id: it.id, name: it.name] }) }

        when: 'include=all with no cursor'
        def first = script.toolListHubDrivers([include: 'all'])

        then: 'the first page of 50, with the whole catalog size and the next cursor'
        first.drivers*.id == (1..50).collect { it.toString() }
        first.count == 50
        first.total == 60
        first.nextCursor == '50'

        when: 'its nextCursor is passed back'
        def second = script.toolListHubDrivers([include: 'all', cursor: first.nextCursor])

        then: 'the rest, and no further cursor'
        second.drivers*.id == (51..60).collect { it.toString() }
        !second.containsKey('nextCursor')

        when: 'include=user with no cursor'
        def user = script.toolListHubDrivers([:])

        then: 'the whole list, unpaged'
        user.drivers.size() == 60
        !user.containsKey('nextCursor')
        !user.containsKey('total')

        when: 'include=user with a cursor'
        def userPage = script.toolListHubDrivers([cursor: '50'])

        then:
        userPage.drivers.size() == 10
        userPage.total == 60
        !userPage.containsKey('nextCursor')
    }

    def "hub_list_drivers include=all applies nameFilter to the whole catalog before paging"() {
        given: 'sixty drivers, the one match at row 55'
        enableRead()
        def rows = (1..60).collect { [id: it, name: (it == 55 ? 'Target Driver' : "Driver ${it}").toString(), namespace: 'hubitat', type: 'sys'] }
        hubGet.register('/device/drivers') { params -> groovy.json.JsonOutput.toJson([drivers: rows]) }

        when:
        def result = script.toolListHubDrivers([include: 'all', nameFilter: 'target'])

        then: 'the match past the first fifty rows, on a single page'
        result.drivers*.id == ['55']
        result.total == 1
        !result.containsKey('nextCursor')
    }

    @spock.lang.Unroll
    def "an uncursored include=all over the cloud returns a page instead of responseTooLarge (useGateways=#useGateways)"() {
        given: 'a catalog whose projection is over the cloud relay limit (99,000 bytes)'
        settingsMap.useGateways = useGateways
        enableRead()
        def pad = 'x' * 60
        def rows = (1..1000).collect { [id: it, name: "Driver ${it} ${pad}".toString(), namespace: 'hubitat', type: 'sys'] }
        assert groovy.json.JsonOutput.toJson([drivers: rows.collect { [id: it.id.toString(), name: it.name, namespace: it.namespace, bucket: 'system'] }])
            .getBytes('UTF-8').length > 99000
        hubGet.register('/device/drivers') { params -> groovy.json.JsonOutput.toJson([drivers: rows]) }
        script.metaClass._isCloudRequest = { -> true }

        when:
        def response = mcpDriver.callTool('hub_list_drivers', [include: 'all'])

        then:
        response.error == null
        def inner = mcpDriver.parseInner(response)
        inner.responseTooLarge == null
        inner.drivers.size() == 50
        inner.total == 1000
        inner.nextCursor == '50'

        where:
        useGateways << [true, false]
    }

    def "hub_list_drivers refuses an unknown include: #label"() {
        when:
        script.toolListHubDrivers(args)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(expected)

        when:
        enableRead()
        def response = mcpDriver.callTool('hub_list_drivers', args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(expected)

        where:
        label            | args                           || expected
        'unknown include'| [include: 'everything']        || "include must be 'user' or 'all'"
    }

    // -------- toolListLibraries --------

    def "hub_list_libraries returns library summaries (source omitted) from the hub API"() {
        given:
        enableRead()
        hubGet.register('/hub2/userLibraries') { params ->
            '[{"id": 7, "name": "McpRoomsLib", "namespace": "mcp", "version": 1, "source": null, "usedByAppTypes": "App One", "usedByDeviceTypes": "", "lastModified": "2026-05-08T00:00:00+0000", "private": false, "type": "usr"}, {"id": 9, "name": "OtherLib", "namespace": "foo", "version": 3, "source": null, "usedByAppTypes": "", "usedByDeviceTypes": "Drv"}]'
        }

        when:
        def result = script.toolListLibraries([:])

        then:
        !result.containsKey('source')
        result.count == 2
        result.libraries*.name == ['McpRoomsLib', 'OtherLib']
        result.libraries*.id == ['7', '9']
        result.libraries[0].namespace == 'mcp'
        result.libraries[0].version == 1

        and: 'which code uses each library comes from the hub row; lastModified only when the row has it'
        result.libraries*.usedByAppTypes == ['App One', '']
        result.libraries*.usedByDeviceTypes == ['', 'Drv']
        result.libraries[0].lastModified == '2026-05-08T00:00:00+0000'
        !result.libraries[1].containsKey('lastModified')

        and: 'full source is omitted to keep the list lean (read it via hub_get_source)'
        !result.libraries[0].containsKey('source')
    }

    @spock.lang.Unroll
    def "hub_list_libraries returns success:false when the hub list #label"() {
        given:
        enableRead()
        hubGet.register('/hub2/userLibraries') { params -> if (body instanceof Exception) throw body; body }

        when:
        def result = script.toolListLibraries([:])

        then:
        result.success == false
        result.error.contains(reason)
        result.note.contains('Retry')
        !result.containsKey('libraries')
        !result.containsKey('rawResponse')

        where:
        label            | body                                        | reason
        'cannot be read' | new RuntimeException('Connection refused')  | 'Connection refused'
        'is not a list'  | '{"unexpected":"shape"}'                    | 'not a list'
        'is not JSON'    | '<html>not json</html>'                     | 'not JSON'
        'is empty'       | null                                        | 'empty response'
    }

    @spock.lang.Unroll
    def "hub_list_libraries via dispatch marks an unreadable list as an error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/hub2/userLibraries') { params -> '<html>not json</html>' }

        when:
        def response = mcpDriver.callTool('hub_list_libraries', [:])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('not JSON')
        inner.note.contains('Retry')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_libraries via dispatch returns library summaries (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/hub2/userLibraries') { params ->
            '[{"id": 7, "name": "McpRoomsLib", "namespace": "mcp", "version": 1, "source": null, "usedByAppTypes": "App One", "usedByDeviceTypes": "", "lastModified": "2026-05-08T00:00:00+0000"}]'
        }

        when:
        def response = mcpDriver.callTool('hub_list_libraries', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        !inner.containsKey('source')
        inner.count == 1
        inner.libraries[0].name == 'McpRoomsLib'
        inner.libraries[0].id == '7'
        inner.libraries[0].usedByAppTypes == 'App One'
        inner.libraries[0].usedByDeviceTypes == ''
        inner.libraries[0].lastModified == '2026-05-08T00:00:00+0000'
        !inner.libraries[0].containsKey('source')

        where:
        useGateways << [true, false]
    }

    def "hub_list_libraries paginates with opt-in cursor (page size 50)"() {
        given:
        enableRead()
        // 60 libraries -> first page caps at 50 and emits a nextCursor; second page returns the rest.
        def libs = (1..60).collect { i -> [id: i, name: "Lib${i}", namespace: "ns", version: 1] }
        hubGet.register('/hub2/userLibraries') { params ->
            groovy.json.JsonOutput.toJson(libs)
        }

        when: 'first page (cursor="")'
        def page1 = script.toolListLibraries([cursor: ''])

        then:
        page1.total == 60
        page1.count == 50
        page1.libraries.size() == 50
        page1.libraries.first().name == 'Lib1'
        page1.nextCursor != null

        when: 'second page via nextCursor'
        def page2 = script.toolListLibraries([cursor: page1.nextCursor])

        then:
        page2.count == 10
        page2.libraries.size() == 10
        page2.libraries.last().name == 'Lib60'
        page2.nextCursor == null
    }

    def "hub_list_libraries flags library rows that have no id"() {
        given:
        enableRead()
        hubGet.register('/hub2/userLibraries') { params ->
            '[{"id": 7, "name": "GoodLib", "namespace": "mcp", "version": 1}, {"name": "NoIdLib", "namespace": "mcp", "version": 1}]'
        }

        when:
        def result = script.toolListLibraries([:])

        then:
        !result.containsKey('source')
        result.count == 2
        result.libraries.find { it.name == 'NoIdLib' }.id == null
        result.note.contains('no id')
    }

    // -------- toolGetSource (app / driver; library cases are in ToolLibraryCodeSpec) --------

    // What /app/ajax/code and /driver/ajax/code return (shapes checked live): a driver answer has no name,
    // an unknown app id answers nulls, and an unknown driver id answers HTTP 500.
    private static String appCode(Map over = [:]) {
        groovy.json.JsonOutput.toJson([id: 123, name: 'Hello', version: 7, source: 'definition(name: "Hello")', status: 'success'] + over)
    }

    private static String driverCode(Map over = [:]) {
        groovy.json.JsonOutput.toJson([id: 88, version: 1, source: 'metadata { }', status: 'success'] + over)
    }

    private static final Set SOURCE_KEYS = ['success', 'type', 'id', 'version', 'source', 'totalLength', 'offset',
                                            'chunkLength', 'hasMore'] as Set


    def "hub_get_source throws when Read tools are disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_source', [type: 'app', id: '1'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    @spock.lang.Unroll
    def "hub_get_source via dispatch returns an isError validation result when Read tools disabled (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: 'app', id: '1'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_source offset #offset past the end returns an empty last chunk"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params ->
            appCode(id: 5, source: 'abcdef')
        }

        when:
        def result = script.toolGetSource([type: 'app', id: '5', offset: offset])

        then:
        result.success == true
        result.source == ''
        result.chunkLength == 0
        result.hasMore == false
        !result.containsKey('nextOffset')

        where:
        offset << [6, 100, Integer.MAX_VALUE]
    }

    @spock.lang.Unroll
    def "hub_get_source refuses #label before any hub read"() {
        given:
        enableRead()
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name; true }

        when:
        script.toolGetSource(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()
        uploads.isEmpty()

        where:
        label              | args                                        | expected
        'a missing id'     | [type: 'app']                               | 'id must be a positive integer'
        'a text id'        | [type: 'driver', id: 'abc']                 | 'id must be a positive integer'
        'a zero id'        | [type: 'app', id: '0']                      | 'id must be a positive integer'
        'a negative id'    | [type: 'app', id: '-4']                     | 'id must be a positive integer'
        'a decimal id'     | [type: 'app', id: '1.5']                    | 'id must be a positive integer'
        'a missing type'   | [id: '5']                                   | 'type is required'
        'an unknown type'  | [type: 'bundle', id: '5']                   | 'type is required'
        'a negative offset'| [type: 'app', id: '5', offset: -1]          | 'offset must be an integer from 0 to 2147483647'
        'offset -5'        | [type: 'app', id: '5', offset: -5]          | 'offset must be an integer from 0 to 2147483647'
        'a text offset'    | [type: 'app', id: '5', offset: 'ten']       | 'offset must be an integer from 0 to 2147483647'
        'a zero length'    | [type: 'app', id: '5', length: 0]           | 'length must be an integer from 1 to 2147483647'
        'a negative length'| [type: 'app', id: '5', length: -1]         | 'length must be an integer from 1 to 2147483647'
        'a decimal length' | [type: 'library', id: '5', length: 2.5]     | 'length must be an integer from 1 to 2147483647'
        'a huge offset'    | [type: 'app', id: '5', offset: 1E+1000000000G] | 'offset must be an integer from 0 to 2147483647'
    }

    @spock.lang.Unroll
    def "hub_get_source via dispatch refuses #label as a validation error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()

        when:
        def response = mcpDriver.callTool('hub_get_source', args)

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label             | args                                 | expected                                  | useGateways
        'a missing id'    | [type: 'app']                        | 'id must be a positive integer'           | true
        'a missing id'    | [type: 'app']                        | 'id must be a positive integer'           | false
        'a text id'       | [type: 'driver', id: 'abc']          | 'id must be a positive integer'           | true
        'a text id'       | [type: 'driver', id: 'abc']          | 'id must be a positive integer'           | false
        'the old appId'   | [type: 'app', appId: '5']            | 'appId'                                   | true
        'the old appId'   | [type: 'app', appId: '5']            | 'appId'                                   | false
        'length -1'       | [type: 'app', id: '5', length: -1]   | 'length must be an integer from 1 to 2147483647' | true
        'length -1'       | [type: 'app', id: '5', length: -1]   | 'length must be an integer from 1 to 2147483647' | false
        'offset -5'       | [type: 'app', id: '5', offset: -5]   | 'offset must be an integer from 0 to 2147483647' | true
        'offset -5'       | [type: 'app', id: '5', offset: -5]   | 'offset must be an integer from 0 to 2147483647' | false
        'length 0'        | [type: 'driver', id: '5', length: 0] | 'length must be an integer from 1 to 2147483647' | true
        'length 0'        | [type: 'driver', id: '5', length: 0] | 'length must be an integer from 1 to 2147483647' | false
        'a missing type'  | [id: '5']                            | 'type is required and must be one of'     | true
        'a missing type'  | [id: '5']                            | 'type is required and must be one of'     | false
        'an unknown type' | [type: 'bundle', id: '5']            | 'type is required and must be one of'     | true
        'an unknown type' | [type: 'bundle', id: '5']            | 'type is required and must be one of'     | false
    }

    def "hub_get_source app reads ajax/code and never the record that keeps hub memory"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode() }

        when:
        def result = script.toolGetSource([type: 'app', id: '123'])

        then:
        result.success == true
        result.type == 'app'
        result.id == '123'
        result.name == 'Hello'
        result.version == 7
        result.source == 'definition(name: "Hello")'
        result.hasMore == false
        result.offset == 0
        result.totalLength == result.source.length()

        result.keySet() == SOURCE_KEYS + 'name'

        and:
        hubGet.calls*.path == ['/app/ajax/code']
        hubGet.calls[0].params == [id: '123']
    }

    @spock.lang.Unroll
    def "hub_get_source app via dispatch returns the source and its metadata (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode() }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: 'app', id: '123'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.id == '123'
        inner.version == 7
        inner.source.contains('Hello')
        inner.keySet() == SOURCE_KEYS + 'name'

        where:
        useGateways << [true, false]
    }

    def "hub_get_source driver reads ajax/code with the same result shape, without a name"() {
        given:
        enableRead()
        hubGet.register('/driver/ajax/code') { params -> driverCode() }

        when:
        def result = script.toolGetSource([type: 'driver', id: '88'])

        then:
        result.success == true
        result.type == 'driver'
        result.id == '88'
        result.source.contains('metadata')
        result.keySet() == SOURCE_KEYS
        hubGet.calls*.path == ['/driver/ajax/code']
        hubGet.calls[0].params == [id: '88']
    }

    @spock.lang.Unroll
    def "hub_get_source driver via dispatch reads the driver code (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/driver/ajax/code') { params -> driverCode() }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: 'driver', id: '88'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.id == '88'
        inner.source.contains('metadata')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_source via dispatch reports a missing #type code ID as not found (useGateways=#useGateways)"() {
        given: "the hub's own answers: an app ID reads back as nulls, a driver ID as HTTP 500"
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register("/${type}/ajax/code".toString()) { params ->
            if (type == 'driver') throw new HubHttpException(500, 'Server Error')
            '{"id":null,"name":null,"version":null,"source":null,"status":"success"}'
        }

        when:
        def result = script.toolGetSource([type: type, id: '999999'])
        def response = mcpDriver.callTool('hub_get_source', [type: type, id: '999999'])

        then:
        result == [success: false, type: type, id: '999999', error: "No ${type} code with ID 999999 was found on the hub.".toString(),
                   note: "Find the ${type} code ID with ${listTool} and call again. See hub_get_tool_guide(section='hub_admin_write_code').".toString()]
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response) == result

        where:
        type     | listTool                         | useGateways
        'app'    | "hub_list_apps(scope='types')"   | true
        'app'    | "hub_list_apps(scope='types')"   | false
        'driver' | 'hub_list_drivers'               | true
        'driver' | 'hub_list_drivers'               | false
    }

    @spock.lang.Unroll
    def "hub_get_source via dispatch keeps an HTTP #status on a #type read as a read failure (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register("/${type}/ajax/code".toString()) { params -> throw new HubHttpException(status, 'Server Error') }
        def records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: type, id: '999999'])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.startsWith("Could not read ${type} ID 999999 from the hub: status code: ${status}")
        inner.note.contains('Retry')
        // At error level: the default log level records nothing below it.
        records.any { it.level == 'error' && it.message.startsWith("hub_get_source could not read ${type} 999999") && it.extra?.stackTrace }

        where: "only the driver read's 500 means not found"
        type     | status | useGateways
        'driver' | 404    | true
        'app'    | 500    | false
    }

    @spock.lang.Unroll
    def "hub_get_source #type says the hub does not share built-in code"() {
        given:
        enableRead()
        hubGet.register("/${type}/ajax/code".toString()) { params -> body }

        when:
        def result = script.toolGetSource([type: type, id: '5'])
        def response = mcpDriver.callTool('hub_get_source', [type: type, id: '5'])

        then:
        result.success == false
        result.error == "The hub returned no source for ${type} ID 5${named}: it does not share the code of its built-in apps and drivers.".toString()
        result.note.contains(recovery)
        result.note.endsWith("See hub_get_tool_guide(section='hub_admin_write_code').")
        response.result.isError == true
        mcpDriver.parseInner(response).error == result.error

        where:
        type     | body                              | named             | recovery
        'app'    | appCode(id: 5, name: 'Rule Machine', source: '') | ' (Rule Machine)' | 'isBuiltIn=false'
        'driver' | driverCode(id: 5, source: '')     | ''                | 'hub_list_drivers lists the user drivers'
    }

    @spock.lang.Unroll
    def "hub_get_source returns success:false when the hub read #label"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> if (body instanceof Exception) throw body; body }

        when:
        def result = script.toolGetSource([type: 'app', id: '7'])

        then:
        result.success == false
        result.error.contains(reason)
        result.note.contains('Retry')

        where:
        label            | body                                  | reason
        'fails'          | new RuntimeException('HTTP 500')      | 'HTTP 500'
        'is not JSON'    | '<html>login</html>'                  | 'not JSON'
        'is empty'       | null                                  | 'empty response'
    }

    @spock.lang.Unroll
    def "hub_get_source fails when the hub returns success with no source: #expected"() {
        given: "the hub's own answers for built-in code and for an app ID that does not exist"
        enableRead()
        hubGet.register("/${type}/ajax/code".toString()) { params -> body }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: type, id: '1'])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner[type + 'Id'] == '1'
        inner.error.contains(expected)
        !inner.containsKey('source')

        where:
        type     | body                                                                          || expected
        'app'    | '{"id":1,"name":"ActionTiles","version":1,"source":"","status":"success"}'    || 'no source for app ID 1 (ActionTiles)'
        'driver' | '{"id":1,"version":1,"source":"","status":"success"}'                         || 'no source for driver ID 1: it does not share'
        'app'    | '{"id":null,"name":null,"version":null,"source":null,"status":"success"}'     || 'No app code with ID 1 was found'
    }

    @spock.lang.Unroll
    def "toolGetSource returns success:false with a recovery note when the hub sends no source: #type #body"() {
        given:
        enableRead()
        hubGet.register("/${type}/ajax/code".toString()) { params -> body }

        when:
        def result = script.toolGetSource([type: type, id: '1'])

        then:
        result.success == false
        result[type + 'Id'] == '1'
        result.error.contains(error)
        result.note.contains(note)
        !result.containsKey('source')

        where:
        type     | body                                                                          || error                              | note
        'app'    | '{"id":1,"name":"ActionTiles","version":1,"source":"","status":"success"}'    || 'no source for app ID 1'          | 'isBuiltIn=false'
        'driver' | '{"id":1,"version":1,"source":"","status":"success"}'                         || 'no source for driver ID 1'       | 'hub_list_drivers'
        'app'    | '{"id":null,"name":null,"version":null,"source":null,"status":"success"}'     || 'No app code with ID 1 was found' | "hub_list_apps(scope='types')"
    }

    def "hub_get_source app chunks large sources and saves a File Manager copy"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, version: 3, source: 'x' * 70000) }
        and: 'uploadHubFile succeeds and records the call'
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, size: content.length]
            return true
        }

        when:
        def result = script.toolGetSource([type: 'app', id: '456'])

        then: 'first chunk returned with pagination metadata'
        result.success == true
        result.totalLength == 70000
        result.chunkLength == 30000
        result.hasMore == true
        result.nextOffset == 30000
        result.remainingChars == 40000
        result.sourceFile == 'mcp-source-app-456.groovy'
        result.sourceFileHint.contains('hub_update_app')

        and: 'full source was uploaded to File Manager'
        uploads.size() == 1
        uploads[0].name == 'mcp-source-app-456.groovy'
        uploads[0].size == 70000
    }

    @spock.lang.Unroll
    def "hub_get_source app via dispatch chunks large sources and saves File Manager copy (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, version: 3, source: 'x' * 70000) }
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content ->
            uploads << [name: name, size: content.length]
            return true
        }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: 'app', id: '456'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.totalLength == 70000
        inner.chunkLength == 30000
        inner.hasMore == true
        inner.nextOffset == 30000
        inner.remainingChars == 40000
        inner.sourceFile == 'mcp-source-app-456.groovy'
        uploads.size() == 1
        uploads[0].name == 'mcp-source-app-456.groovy'
        uploads[0].size == 70000

        where:
        useGateways << [true, false]
    }

    def "hub_get_source app saves the File Manager copy only on the offset-0 read"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, version: 3, source: 'x' * 70000) }
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name; true }

        when: 'a later chunk is read'
        def later = script.toolGetSource([type: 'app', id: '456', offset: 30000])

        then: 'the file a client may have edited is left alone'
        later.success == true
        later.offset == 30000
        later.chunkLength == 30000
        uploads.isEmpty()
        !later.containsKey('sourceFile')
        !later.containsKey('sourceFileError')

        when: 'the first chunk is read'
        def first = script.toolGetSource([type: 'app', id: '456', offset: 0])

        then:
        uploads == ['mcp-source-app-456.groovy']
        first.sourceFile == 'mcp-source-app-456.groovy'
        first.sourceFileHint.contains('Only a read at offset 0 rewrites this file')
    }

    @spock.lang.Unroll
    def "hub_get_source via dispatch never rewrites the File Manager copy on a later chunk read (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableRead()
        hubGet.register('/driver/ajax/code') { params -> driverCode(source: 'y' * 70000) }
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name; true }

        when:
        def response = mcpDriver.callTool('hub_get_source', [type: 'driver', id: '88', offset: 64000, length: 64000])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.chunkLength == 6000
        inner.hasMore == false
        !inner.containsKey('sourceFile')
        uploads.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_source #type chunks join back to the exact source"() {
        given: 'numbered blocks ending in an emoji, and a length that puts every chunk boundary inside one'
        enableRead()
        String source = (0..<12500).collect { String.format('%04x', it) + '\uD83D\uDE00' }.join('')
        def record = [id: 456, name: 'Big', version: 3, source: source]
        hubGet.register(path) { params -> groovy.json.JsonOutput.toJson(type == 'library' ? [record] : record) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> true }

        when:
        def joined = new StringBuilder()
        def offset = 0
        def reads = 0
        def halves = 0
        while (offset != null && reads < 10) {
            def r = script.toolGetSource([type: type, id: '456', offset: offset, length: 20003])
            if (Character.isHighSurrogate(r.source.charAt(r.source.length() - 1))) halves++
            joined << r.source
            offset = r.nextOffset
            reads++
        }

        then:
        reads == 4
        halves == 0
        joined.toString() == source

        where:
        type      | path
        'app'     | '/app/ajax/code'
        'driver'  | '/driver/ajax/code'
        'library' | '/library/list/single/data/456'
    }

    @spock.lang.Unroll
    def "hub_get_source #type keeps an emoji whole at offset #offset, length #length"() {
        given: 'an emoji at offsets 2 and 3'
        enableRead()
        def record = [id: 456, name: 'Emoji', version: 3, source: 'ab\uD83D\uDE00cd']
        hubGet.register(path) { params -> groovy.json.JsonOutput.toJson(type == 'library' ? [record] : record) }

        when:
        def args = [type: type, id: '456', offset: offset, length: length]
        def results = [script.toolGetSource(args), mcpDriver.parseInner(mcpDriver.callTool('hub_get_source', args))]

        then:
        results.every { [it.source, it.offset, it.chunkLength, it.nextOffset, it.hasMore] == [source, start, source.length(), next, next != null] }

        where:
        [[type, path], [offset, length, source, start, next]] << [
            [['app', '/app/ajax/code'], ['driver', '/driver/ajax/code'], ['library', '/library/list/single/data/456']],
            [[0, 2, 'ab', 0, 2], [0, 3, 'ab\uD83D\uDE00', 0, 4], [2, 1, '\uD83D\uDE00', 2, 4], [3, 2, 'c', 4, 5], [4, 2, 'cd', 4, null]]
        ].combinations()
    }

    @spock.lang.Unroll
    def "hub_get_source accepts whole numbers sent as decimals: offset #offset, length #length"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 5, source: 'abcdef') }

        when:
        def args = [type: 'app', id: '5', offset: offset, length: length]
        def results = [script.toolGetSource(args), mcpDriver.parseInner(mcpDriver.callTool('hub_get_source', args))]

        then:
        results.every { [it.source, it.offset, it.nextOffset] == ['cde', 2, 5] }

        where:
        offset | length
        2.0    | 3.0
        2.0d   | 3.0d
        '2'    | 3
    }

    @spock.lang.Unroll
    def "hub_get_source still returns the chunk and says why when the File Manager save fails (dispatch=#dispatch)"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, source: 'x' * 70000) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> throw new RuntimeException('disk full') }

        when:
        def args = [type: 'app', id: '456']
        def result = dispatch ? mcpDriver.parseInner(mcpDriver.callTool('hub_get_source', args)) : script.toolGetSource(args)

        then:
        result.success == true
        result.chunkLength == 30000
        !result.containsKey('sourceFile')
        result.sourceFileError.contains('disk full')

        where:
        dispatch << [false, true]
    }

    @spock.lang.Unroll
    def "hub_get_source of #size characters saves a copy: #saved"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, source: 'x' * size) }
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name; true }

        when:
        def result = script.toolGetSource([type: 'app', id: '456'])

        then:
        result.hasMore == true
        result.containsKey('sourceFile') == saved
        uploads.size() == (saved ? 1 : 0)

        where:
        size  || saved
        30001 || false
        64000 || false
        64001 || true
    }

    @spock.lang.Unroll
    def "hub_get_source reads id #id as 123"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode() }

        expect:
        script.toolGetSource([type: 'app', id: id]).id == '123'
        hubGet.calls[0].params == [id: '123']

        where:
        id << [123, ' 123 ', '0123']
    }

    def "hub_get_source caps length at 64000"() {
        given:
        enableRead()
        hubGet.register('/app/ajax/code') { params -> appCode(id: 456, source: 'x' * 70000) }
        script.metaClass.uploadHubFile = { String name, byte[] content -> true }

        when:
        def result = script.toolGetSource([type: 'app', id: '456', length: 100000])

        then:
        result.chunkLength == 64000
        result.nextOffset == 64000
    }

    // -------- toolListItemBackups --------

    def "hub_list_backups returns empty list and guidance when no backups exist"() {
        when:
        def result = script.toolListItemBackups()

        then:
        result.backups == []
        result.total == 0
        result.message.contains('No item backups')
        result.storageBudget.limitBytes == 10L * 1024L * 1024L
        result.retentionPolicy == script._itemBackupRetentionNote()
    }

    @spock.lang.Unroll
    def "hub_list_backups via dispatch returns empty list envelope when no backups exist (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_list_backups', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.backups == []
        inner.total == 0
        inner.message.contains('No item backups')
        inner.storageBudget.limitBytes == 10L * 1024L * 1024L
        inner.storageBudget.usedBytes == 0

        where:
        useGateways << [true, false]
    }

    def "hub_list_backups returns all manifest entries sorted newest first"() {
        given: 'two manifest entries with different timestamps'
        backupIndex = [
            'app_10'   : [type: 'app',    id: '10', fileName: 'mcp-backup-app-10.groovy',
                          version: 5, timestamp: 1_000_000_000_000L, sourceLength: 100],
            'driver_20': [type: 'driver', id: '20', fileName: 'mcp-backup-driver-20.groovy',
                          version: 2, timestamp: 2_000_000_000_000L, sourceLength: 200]
        ]

        when:
        def result = script.toolListItemBackups()

        then:
        result.total == 2
        result.backups[0].backupKey == 'driver_20'  // newer timestamp listed first
        result.backups[1].backupKey == 'app_10'
        result.backups[0].type == 'driver'
        result.backups[0].version == 2
        result.backups[0].sourceLength == 200
    }

    def "hub_list_backups returns one page of 50 and says where the next page starts"() {
        given: '60 manifest entries'
        backupIndex = (1..60).collectEntries { i ->
            ["app_${i}".toString(), [type: 'app', id: i.toString(), fileName: "mcp-backup-app-${i}.groovy".toString(),
                                     version: 1, timestamp: 1_000_000_000_000L + i, sourceLength: 10]]
        }

        when:
        def first = script.toolListItemBackups()
        def second = script.toolListItemBackups([cursor: first.nextCursor])

        then: 'newest first, 50 then the remaining 10'
        first.total == 60
        first.count == 50
        first.backups[0].backupKey == 'app_60'
        first.hasMore == true
        first.nextCursor == '50'
        first.note.contains("Showing 50 of 60")
        second.count == 10
        second.backups[-1].backupKey == 'app_1'
        !second.containsKey('hasMore')
        !second.containsKey('nextCursor')
    }

    @spock.lang.Unroll
    def "hub_list_backups via dispatch returns all manifest entries sorted newest first (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'app_10'   : [type: 'app',    id: '10', fileName: 'mcp-backup-app-10.groovy',
                          version: 5, timestamp: 1_000_000_000_000L, sourceLength: 100],
            'driver_20': [type: 'driver', id: '20', fileName: 'mcp-backup-driver-20.groovy',
                          version: 2, timestamp: 2_000_000_000_000L, sourceLength: 200]
        ]

        when:
        def response = mcpDriver.callTool('hub_list_backups', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.total == 2
        inner.backups[0].backupKey == 'driver_20'
        inner.backups[1].backupKey == 'app_10'
        inner.backups[0].type == 'driver'
        inner.backups[0].version == 2
        inner.backups[0].sourceLength == 200

        where:
        useGateways << [true, false]
    }

    // -------- toolGetItemBackup --------

    def "hub_get_backup throws when backupKey is missing"() {
        when:
        script.toolGetItemBackup([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('backupKey is required')
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch returns isError validation result envelope when backupKey is missing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_get_backup', [:])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('backupKey is required')

        where:
        useGateways << [true, false]
    }

    def "hub_get_backup returns helpful error when the key is unknown"() {
        given:
        backupIndex = [
            'app_1': [type: 'app', id: '1', fileName: 'mcp-backup-app-1.groovy',
                      version: 1, timestamp: 1_000_000_000_000L, sourceLength: 0]
        ]

        when:
        def result = script.toolGetItemBackup([backupKey: 'app_missing'])

        then:
        result.error.contains("'app_missing'")
        result.availableBackups.contains('app_1')
        result.hint.contains('hub_list_backups')
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch returns helpful error envelope when key is unknown (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'app_1': [type: 'app', id: '1', fileName: 'mcp-backup-app-1.groovy',
                      version: 1, timestamp: 1_000_000_000_000L, sourceLength: 0]
        ]

        when:
        def response = mcpDriver.callTool('hub_get_backup', [backupKey: 'app_missing'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.error.contains("'app_missing'")
        inner.availableBackups.contains('app_1')
        inner.hint.contains('hub_list_backups')

        where:
        useGateways << [true, false]
    }

    def "hub_get_backup reads the backup source from File Manager"() {
        given:
        backupIndex = [
            'app_5': [type: 'app', id: '5', fileName: 'mcp-backup-app-5.groovy',
                      version: 2, timestamp: 1_234_000_000_000L, sourceLength: 123]
        ]

        and: 'downloadHubFile returns the backup contents'
        script.metaClass.downloadHubFile = { String fileName ->
            fileName == 'mcp-backup-app-5.groovy' ? 'definition(name: "App Five")'.getBytes('UTF-8') : null
        }

        when:
        def result = script.toolGetItemBackup([backupKey: 'app_5'])

        then:
        result.backupKey == 'app_5'
        result.type == 'app'
        result.id == '5'
        result.version == 2
        result.source == 'definition(name: "App Five")'
        result.sourceLength == result.source.length()
        result.howToRestore.contains('hub_restore_backup')
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch reads backup source from File Manager (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'app_5': [type: 'app', id: '5', fileName: 'mcp-backup-app-5.groovy',
                      version: 2, timestamp: 1_234_000_000_000L, sourceLength: 123]
        ]
        script.metaClass.downloadHubFile = { String fileName ->
            fileName == 'mcp-backup-app-5.groovy' ? 'definition(name: "App Five")'.getBytes('UTF-8') : null
        }

        when:
        def response = mcpDriver.callTool('hub_get_backup', [backupKey: 'app_5'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.backupKey == 'app_5'
        inner.type == 'app'
        inner.id == '5'
        inner.version == 2
        inner.source == 'definition(name: "App Five")'
        inner.sourceLength == inner.source.length()
        inner.howToRestore.contains('hub_restore_backup')

        where:
        useGateways << [true, false]
    }

    def "hub_get_backup reports error when the backup file cannot be read"() {
        given:
        backupIndex = [
            'app_6': [type: 'app', id: '6', fileName: 'mcp-backup-app-6.groovy',
                      version: 1, timestamp: 1_234_000_000_000L, sourceLength: 0]
        ]
        script.metaClass.downloadHubFile = { String fileName -> null }  // file missing

        when:
        def result = script.toolGetItemBackup([backupKey: 'app_6'])

        then:
        result.error.contains("'mcp-backup-app-6.groovy'")
        result.backupKey == 'app_6'
        result.suggestion.contains('File Manager')
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch reports error envelope when backup file cannot be read (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'app_6': [type: 'app', id: '6', fileName: 'mcp-backup-app-6.groovy',
                      version: 1, timestamp: 1_234_000_000_000L, sourceLength: 0]
        ]
        script.metaClass.downloadHubFile = { String fileName -> null }

        when:
        def response = mcpDriver.callTool('hub_get_backup', [backupKey: 'app_6'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.error.contains("'mcp-backup-app-6.groovy'")
        inner.backupKey == 'app_6'
        inner.suggestion.contains('File Manager')

        where:
        useGateways << [true, false]
    }

    def "hub_get_backup omits inline source when the file exceeds the MCP response limit"() {
        given:
        backupIndex = [
            'driver_9': [type: 'driver', id: '9', fileName: 'mcp-backup-driver-9.groovy',
                         version: 1, timestamp: 1_234_000_000_000L, sourceLength: 0]
        ]
        def hugeSource = 'y' * 60001  // > 60000 cap
        script.metaClass.downloadHubFile = { String fileName -> hugeSource.getBytes('UTF-8') }

        when:
        def result = script.toolGetItemBackup([backupKey: 'driver_9'])

        then:
        result.sourceTooLargeForResponse == true
        result.source == null
        result.message.contains('60001')
        result.manualDownload.contains('mcp-backup-driver-9.groovy')
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch omits inline source when file exceeds the MCP response limit (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'driver_9': [type: 'driver', id: '9', fileName: 'mcp-backup-driver-9.groovy',
                         version: 1, timestamp: 1_234_000_000_000L, sourceLength: 0]
        ]
        def hugeSource = 'y' * 60001
        script.metaClass.downloadHubFile = { String fileName -> hugeSource.getBytes('UTF-8') }

        when:
        def response = mcpDriver.callTool('hub_get_backup', [backupKey: 'driver_9'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.sourceTooLargeForResponse == true
        inner.source == null
        inner.message.contains('60001')
        inner.manualDownload.contains('mcp-backup-driver-9.groovy')

        where:
        useGateways << [true, false]
    }

    def "hub_get_backup library-type uses hub_update_library restore path, not hub_restore_backup"() {
        given:
        // Library backups cannot go through hub_restore_backup -- that tool only handles
        // apps and drivers. The howToRestore text must point to hub_update_library.
        backupIndex = [
            'library_42': [type: 'library', id: '42', fileName: 'mcp-backup-library-42.groovy',
                           version: 3, timestamp: 1_234_000_000_000L, sourceLength: 50]
        ]
        script.metaClass.downloadHubFile = { String fileName ->
            fileName == 'mcp-backup-library-42.groovy' ? 'library(name:"Foo")'.getBytes('UTF-8') : null
        }

        when:
        def result = script.toolGetItemBackup([backupKey: 'library_42'])

        then: 'standard fields are present'
        result.backupKey == 'library_42'
        result.type == 'library'
        result.id == '42'
        result.version == 3
        result.source == 'library(name:"Foo")'
        result.directDownload.contains('mcp-backup-library-42.groovy')

        and: 'restore path names hub_update_library as the action; hub_restore_backup mentioned only as not applicable'
        result.howToRestore.contains('hub_update_library')
        result.howToRestore.contains('cannot be restored via hub_restore_backup')

        and: 'restore path includes the correct library ID and file reference'
        result.howToRestore.contains("libraryId='42'")
        result.howToRestore.contains("sourceFile='mcp-backup-library-42.groovy'")
    }

    @spock.lang.Unroll
    def "hub_get_backup via dispatch library-type uses hub_update_library restore path (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        backupIndex = [
            'library_42': [type: 'library', id: '42', fileName: 'mcp-backup-library-42.groovy',
                           version: 3, timestamp: 1_234_000_000_000L, sourceLength: 50]
        ]
        script.metaClass.downloadHubFile = { String fileName ->
            fileName == 'mcp-backup-library-42.groovy' ? 'library(name:"Foo")'.getBytes('UTF-8') : null
        }

        when:
        def response = mcpDriver.callTool('hub_get_backup', [backupKey: 'library_42'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.backupKey == 'library_42'
        inner.type == 'library'
        inner.id == '42'
        inner.version == 3
        inner.source == 'library(name:"Foo")'
        inner.directDownload.contains('mcp-backup-library-42.groovy')
        inner.howToRestore.contains('hub_update_library')
        inner.howToRestore.contains('cannot be restored via hub_restore_backup')
        inner.howToRestore.contains("libraryId='42'")
        inner.howToRestore.contains("sourceFile='mcp-backup-library-42.groovy'")

        where:
        useGateways << [true, false]
    }

    def "hub_restore_backup retry keeps the existing pre-restore undo when the live source already matches the backup"() {
        // The idempotentHint contract: a retry after a dropped response finds the
        // live source already restored; capturing it again would overwrite the
        // real pre-restore undo with the restored content.
        given: 'a manifest entry whose backup content equals the CURRENT live source'
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        backupIndex = [
            app_228: [type: 'app', id: '228', fileName: 'mcp-backup-app-228.groovy', version: 5, timestamp: 1234567880000L, sourceLength: 9]
        ]
        script.metaClass.downloadHubFile = { String name ->
            name == 'mcp-backup-app-228.groovy' ? 'BACKUPSRC'.getBytes('UTF-8') : null
        }
        def uploads = []
        script.metaClass.uploadHubFile = { String name, byte[] content -> uploads << name }
        script.metaClass.hubInternalGet = { String path, Map params = null -> '{"source":"BACKUPSRC","version":7}' }
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            [success: true, id: 228]
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'app_228', confirm: true])

        then: 'the restore reports success without touching the undo artifacts'
        result.success == true
        uploads.isEmpty()
        (backupIndex ?: [:]).prerestore_app_228 == null
        result.undoAvailable == false
        result.warning
        !result.containsKey('preRestoreBackup')
        !result.containsKey('preRestoreFile')
        !result.containsKey('undoHint')
    }

    @spock.lang.Unroll
    def "restore aborts without writing after pre-restore capture fails at #failure"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        backupIndex = [
            app_228: [type: 'app', id: '228', fileName: 'backup.groovy', version: 5, timestamp: 1L],
            prerestore_app_228: [type: 'app', id: '228', fileName: 'mcp-prerestore-app-228.groovy', version: 2, timestamp: 1L]
        ]
        def files = ['backup.groovy': 'BACKUPSRC'.getBytes('UTF-8'),
                     'mcp-prerestore-app-228.groovy': 'UNRELATED OLD UNDO'.getBytes('UTF-8')]
        script.metaClass.downloadHubFile = { String name -> files.get(name) }
        script.metaClass.uploadHubFile = { String name, byte[] bytes ->
            if (failure == 'upload') throw new IOException('File Manager unavailable')
            if (failure != 'readback') files.put(name, bytes)
        }
        def reads = 0
        script.metaClass.hubInternalGet = { String path, Map params = null ->
            reads++
            if (reads == 1) {
                if (failure == 'fetch') throw new IOException('temporary fetch failure')
                if (failure == 'empty') return ''
                if (failure == 'parse') return 'not JSON'
                if (failure == 'missing source') return '{"version":7}'
            }
            return '{"source":"CURRENT SOURCE","version":7}'
        }
        def saved = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420, boolean isRetry = false ->
            saved << new groovy.json.JsonSlurper().parseText(body).source
            [success: true, id: 228]
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'app_228', confirm: true])

        then:
        result.success == false
        saved.isEmpty()
        result.undoAvailable == false
        result.error.contains('Nothing was restored')
        !result.containsKey('preRestoreBackup')
        !result.containsKey('preRestoreFile')
        !result.containsKey('undoHint')

        where:
        failure << ['fetch', 'empty', 'parse', 'missing source', 'upload', 'readback']
    }

    @spock.lang.Unroll
    def "restore retry advertises only its verified undo when #undoState"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        backupIndex = [
            app_228: [type: 'app', id: '228', fileName: 'backup.groovy', version: 5, timestamp: 1L],
            prerestore_app_228: [type: 'app', id: '228', fileName: 'mcp-prerestore-app-228.groovy', version: 2, timestamp: 1L]
        ]
        def files = ['backup.groovy': 'BACKUPSRC'.getBytes('UTF-8')]
        def liveSource = 'CURRENT SOURCE'
        def uploads = []
        def downloads = []
        script.metaClass.downloadHubFile = { String name -> downloads << name; files.get(name) }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> uploads << name; files.put(name, bytes) }
        script.metaClass.hubInternalGet = { String path, Map params = null ->
            groovy.json.JsonOutput.toJson([source: liveSource, version: 7])
        }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420, boolean isRetry = false ->
            liveSource = new groovy.json.JsonSlurper().parseText(body).source
            [success: true, id: 228]
        }

        when:
        def first = script.toolRestoreItemBackup([backupKey: 'app_228', confirm: true])

        then:
        first.success == true
        first.undoAvailable == true
        new String(files.get(first.preRestoreFile.toString()), 'UTF-8') == 'CURRENT SOURCE'

        when:
        def undoFile = first.preRestoreFile.toString()
        if (undoState == 'file missing') files.remove(undoFile)
        if (undoState == 'file changed') files.put(undoFile, 'OTHER UNDO'.getBytes('UTF-8'))
        if (undoState == 'different backup key') {
            script._publishItemBackup('app_alias', script._itemBackupManifest().get('app_228'))
        }
        if (undoState == 'different backup contents') {
            files.put('backup.groovy', 'DIFFERENT SNAPSHOT'.getBytes('UTF-8'))
            liveSource = 'DIFFERENT SNAPSHOT'
        }
        def result = script.toolRestoreItemBackup([
            backupKey: undoState == 'different backup key' ? 'app_alias' : 'app_228', confirm: true])

        then:
        result.success == true
        uploads == [first.preRestoreFile]
        first.preRestoreFile ==~ /mcp-prerestore-app-228-[a-f0-9-]+\.groovy/
        downloads.count(first.preRestoreFile) == (undoState in ['different backup key', 'different backup contents'] ? 1 : 2)
        result.undoAvailable == expectedUndo
        if (expectedUndo) {
            assert result.preRestoreBackup == first.preRestoreBackup
            assert result.preRestoreFile == first.preRestoreFile
            assert result.undoHint
            assert !result.warning
        } else {
            assert result.warning
            assert !result.containsKey('preRestoreBackup')
            assert !result.containsKey('preRestoreFile')
            assert !result.containsKey('undoHint')
        }

        where:
        undoState                    | expectedUndo
        'unchanged'                  | true
        'file missing'               | false
        'file changed'               | false
        'different backup key'       | false
        'different backup contents'  | false
    }
}
