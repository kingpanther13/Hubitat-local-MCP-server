package server

import groovy.json.JsonOutput
import support.ToolSpecBase

/**
 * Spec for the dependents list in hub_get_device(mode='details', sections=['relationships'])
 * (libraries/mcp-devices-lib.groovy: _deviceDependents, _platformAppsUsingDevice,
 * _installedAppHierarchy). Gateway: hub_read_devices -> hub_get_device.
 *
 * Covers: the device page's appsUsing joined with the apps only getAppsUsingDevice reports,
 * the source / legacyDashboard / notAddedByUser markers, the /hub2/appsList read only
 * when platform-only rows exist, parentApp identity-only redaction, count and countMismatch,
 * a malformed appsUsing, both lookups failing, dependentsCursor paging and its validation,
 * the paging and lookup keys a fields selection keeps, an oversized read's continuation
 * bound to its dependentsCursor, and the dispatch envelope in both catalog modes.
 */
class ToolDeviceDependentsSpec extends ToolSpecBase {

    private void device(String id, Map extra = [:]) {
        childDevicesList << [id: id, label: 'Kitchen Switch', name: 'Generic Switch']
        hubGet.register("/device/fullJson/${id}") { params ->
            JsonOutput.toJson([device: [id: id as Integer, name: 'Generic Switch', label: 'Kitchen Switch']] + extra)
        }
    }

    private Map relationships(String id, cursor = null) {
        def result = script.toolGetDevice(id, 'details', ['relationships'], null, null, null, null, cursor)
        return result.sections.relationships
    }

    def "joins the device page's apps with the ones only the platform lookup reports"() {
        given:
        device('42', [appsUsing: [[id: 100, name: 'Rule-5.1', label: 'R', disabled: false]], appsUsingCount: 1, dashboards: []])
        script.metaClass.getAppsUsingDevice = { Long id ->
            [[id: 100L, name: 'Rule-5.1', label: 'R'], [id: 3L, name: 'Easy Mobile Dashboard', label: 'Favorites', disabled: false]]
        }
        hubGet.register('/hub2/appsList') { p ->
            JsonOutput.toJson([apps: [[data: [id: 2, name: 'Easy Mobile Dashboards', hidden: true],
                                       children: [[data: [id: 3, name: 'Easy Mobile Dashboard', hidden: false], children: []]]]]])
        }

        when:
        def r = relationships('42')

        then:
        r.appsUsing*.id == [100, 3L]
        r.appsUsing[0].source == 'devicePage'
        !r.appsUsing[0].containsKey('notAddedByUser')
        r.appsUsing[1] == [id: 3L, name: 'Easy Mobile Dashboard', label: 'Favorites', trueLabel: null, disabled: false,
                           source: 'platform', parentAppId: '2', notAddedByUser: true]
        r.appsUsingCount == 2
        !r.containsKey('countMismatch')
        !r.containsKey('platformLookup')
        !r.containsKey('appListLookup')
    }

    def "marks a platform-only app the Apps list hides as not added by the user"() {
        given:
        device('42', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 9L, name: 'Internal', label: 'Internal']] }
        hubGet.register('/hub2/appsList') { p -> JsonOutput.toJson([apps: [[data: [id: 9, hidden: true], children: []]]]) }

        when:
        def row = relationships('42').appsUsing[0]

        then:
        row.notAddedByUser == true
        !row.containsKey('hidden')
        !row.containsKey('parentAppId')
    }

    def "marks a platform-only app missing from the Apps list as not added by the user"() {
        given: 'the hub leaves its own Easy Mobile Dashboards off the Apps list entirely'
        device('42', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 12L, name: 'Easy Mobile Dashboard', label: 'All Devices']] }
        hubGet.register('/hub2/appsList') { p -> JsonOutput.toJson([apps: [[data: [id: 88, name: 'Easy Dashboards', hidden: false], children: []]]]) }

        when:
        def row = relationships('42').appsUsing[0]

        then:
        row.source == 'platform'
        row.notAddedByUser == true
        !row.containsKey('parentAppId')
    }

    def "leaves a platform-only app the user added unmarked, with its parent"() {
        given:
        device('42', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 582L, name: 'Easy Dashboard', label: 'Mine']] }
        hubGet.register('/hub2/appsList') { p ->
            JsonOutput.toJson([apps: [[data: [id: 88, name: 'Easy Dashboards', hidden: false],
                                       children: [[data: [id: 582, name: 'Mine', hidden: false], children: []]]]]])
        }

        when:
        def row = relationships('42').appsUsing[0]

        then:
        row.parentAppId == '88'
        !row.containsKey('notAddedByUser')
    }

    def "skips the app list when the platform lookup adds nothing"() {
        given:
        device('42', [appsUsing: [[id: 100, name: 'Rule-5.1', label: 'R']], appsUsingCount: 1])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 100L, name: 'Rule-5.1', label: 'R']] }

        when:
        def r = relationships('42')

        then:
        r.appsUsing*.id == [100]
        !hubGet.calls.any { it.path == '/hub2/appsList' }
    }

    def "marks legacy Hubitat Dashboards that have the device selected"() {
        given:
        device('42', [appsUsing: [[id: 100, name: 'Rule-5.1', label: 'R'], [id: 7, name: 'Dashboard', label: 'Kitchen'],
                                  [id: 8, name: 'Dashboard', label: 'Hall']],
                      appsUsingCount: 3, dashboards: [[id: 7, name: 'Kitchen', selected: true], [id: 8, name: 'Hall', selected: false]]])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def rows = relationships('42').appsUsing

        then:
        !rows[0].containsKey('legacyDashboard')
        rows[1].legacyDashboard == true
        !rows[2].containsKey('legacyDashboard')
    }

    def "keeps the platform rows unmarked and says so when the app list cannot be read"() {
        given:
        device('42', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 3L, name: 'Easy Mobile Dashboard', label: 'Favorites']] }
        hubGet.register('/hub2/appsList') { p -> throw new IOException('offline') }

        when:
        def r = relationships('42')

        then:
        r.appsUsing*.id == [3L]
        r.appsUsing[0].source == 'platform'
        !r.appsUsing[0].containsKey('parentAppId')
        !r.appsUsing[0].containsKey('notAddedByUser')
        r.appListLookup == 'unavailable'
        r.appsUsingCount == 1
    }

    def "keeps the device page's list when the platform lookup is missing"() {
        given:
        device('42', [appsUsing: [[id: 100, name: 'Rule-5.1', label: 'R']], appsUsingCount: 1])

        when:
        def r = relationships('42')

        then:
        r.appsUsing*.id == [100]
        r.appsUsingCount == 1
        r.platformLookup == 'unavailable'
    }

    def "keeps only the parent app's identity"() {
        given:
        device('42', [appsUsing: [], appsUsingCount: 0,
                      parentApp: [id: 194, name: 'MCP Rule Server', label: 'MCP', parentAppId: null, appType: [oauthClientSecret: 's3cret']]])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def result = script.toolGetDevice('42', 'details', ['relationships'])

        then:
        result.sections.relationships.parentApp == [id: 194, name: 'MCP Rule Server', label: 'MCP', parentAppId: null]
        !JsonOutput.toJson(result).contains('s3cret')
        !JsonOutput.toJson(result).contains('oauthClientSecret')
    }

    def "a non-numeric appsUsingCount falls back to the list size and logs a warning"() {
        given:
        device('77', [appsUsing: [[id: 1, name: 'App A', label: 'App A'], [id: 2, name: 'App B', label: 'App B']], appsUsingCount: '42+'])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }
        def warnings = []
        script.metaClass.mcpLog = { String level, String component, String msg -> if (level == 'warn') warnings << msg }

        when:
        def r = relationships('77')

        then:
        r.appsUsingCount == 2
        warnings.any { it.contains('appsUsingCount') }
    }

    def "a count that disagrees with the device page's list is reported"() {
        given:
        device('11', [appsUsing: [[id: 1], [id: 2], [id: 3]], appsUsingCount: 42])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def r = relationships('11')

        then:
        r.appsUsingCount == 42
        r.appsUsing.size() == 3
        r.countMismatch.contains('42')
        r.countMismatch.contains('3')
    }

    def "an appsUsing in an unexpected shape is reported instead of producing empty rows"() {
        given:
        device('12', [appsUsing: [foo: 'bar'], appsUsingCount: 1])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 5L, name: 'Rule-5.1', label: 'R']] }
        hubGet.register('/hub2/appsList') { p -> JsonOutput.toJson([apps: []]) }

        when:
        def result = script.toolGetDevice('12', 'details', ['relationships'])
        def r = result.sections.relationships

        then:
        r.appsUsingError.contains('not a list')
        r.appsUsing*.id == [5L]
        !r.containsKey('countMismatch')
        result.sectionRead.relationships.status == 'partial'
    }

    def "dependentsCursor pages appsUsing 100 at a time"() {
        given: 'a heavily-shared device with 150 apps referencing it'
        def apps = (0..<150).collect { i -> [id: i + 100, name: 'Rule-5.1', label: "Rule ${i}", trueLabel: "Rule ${i}", disabled: false] }
        device('10', [appsUsing: apps, appsUsingCount: 150])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def whole = relationships('10')
        def page1 = relationships('10', '')
        def page2 = relationships('10', page1.dependentsNextCursor)

        then: 'omitting the cursor returns the whole list'
        whole.appsUsing.size() == 150
        !whole.containsKey('dependentsTotal')

        and: 'the first page is bounded and carries the total'
        page1.appsUsing.size() == 100
        page1.dependentsTotal == 150
        page1.dependentsNextCursor == '100'
        page1.appsUsingCount == 150

        and: 'the last page has no next cursor'
        page2.appsUsing.size() == 50
        !page2.containsKey('dependentsNextCursor')
    }

    def "paging counts and pages device-page and platform rows as one list"() {
        given:
        device('10', [appsUsing: (0..<99).collect { [id: it + 100, name: 'Rule-5.1', label: "R${it}"] }, appsUsingCount: 99])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 1L, name: 'D', label: 'A'], [id: 2L, name: 'D', label: 'B']] }
        hubGet.register('/hub2/appsList') { p -> JsonOutput.toJson([apps: []]) }

        when:
        def page1 = relationships('10', '')
        def page2 = relationships('10', page1.dependentsNextCursor)

        then:
        page1.dependentsTotal == 101
        page1.appsUsing[-1].source == 'platform'
        page2.appsUsing*.id == [2L]
        page2.dependentsTotal == 101
    }

    def "dependentsCursor works with sections omitted"() {
        given:
        device('10', [appsUsing: [[id: 1]], appsUsingCount: 1])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        expect:
        script.toolGetDevice('10', 'details', null, null, null, null, null, '').sections.relationships.dependentsTotal == 1
    }

    @spock.lang.Unroll
    def "dependentsCursor '#cursor' on a device no app uses returns an empty page"() {
        given:
        device('10', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def r = relationships('10', cursor)

        then:
        r.appsUsing == []
        r.dependentsTotal == 0
        !r.containsKey('dependentsNextCursor')

        where:
        cursor << ['', '0']
    }

    def "a fields selection keeps the paging keys of the dependents list"() {
        given:
        def apps = (0..<150).collect { i -> [id: i + 100, name: 'Rule-5.1', label: "Rule ${i}"] }
        device('10', [appsUsing: apps, appsUsingCount: 150])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def r = script.toolGetDevice('10', 'details', ['relationships'], ['appsUsing'], null, null, null, '').sections.relationships

        then:
        r.appsUsing.size() == 100
        r.dependentsNextCursor == '100'
        r.dependentsTotal == 150
        !r.containsKey('appsUsingCount')
    }

    def "a fields selection keeps the lookup status when the platform lookup is missing"() {
        given:
        device('42', [appsUsing: [[id: 100, name: 'Rule-5.1', label: 'R']], appsUsingCount: 1])

        when:
        def r = script.toolGetDevice('42', 'details', ['relationships'], ['appsUsing']).sections.relationships

        then:
        r.appsUsing*.id == [100]
        r.platformLookup == 'unavailable'
    }

    def "a fields selection keeps the app-list status"() {
        given:
        device('42', [appsUsing: [], appsUsingCount: 0])
        script.metaClass.getAppsUsingDevice = { Long id -> [[id: 3L, name: 'Easy Mobile Dashboard', label: 'Favorites']] }
        hubGet.register('/hub2/appsList') { p -> throw new IOException('offline') }

        when:
        def r = script.toolGetDevice('42', 'details', ['relationships'], ['appsUsing']).sections.relationships

        then:
        r.appListLookup == 'unavailable'
    }

    @spock.lang.Unroll
    def "a fields selection keeps #key"() {
        given:
        device('42', page)
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def r = script.toolGetDevice('42', 'details', ['relationships'], ['appsUsing']).sections.relationships

        then:
        r.containsKey(key)

        where:
        key              | page
        'appsUsingError' | [appsUsing: [foo: 'bar'], appsUsingCount: 1]
        'countMismatch'  | [appsUsing: [[id: 1]], appsUsingCount: 5]
    }

    def "the device page's dialog summary of the same apps is not repeated"() {
        given:
        device('42', [appsUsing: [[id: 1]], appsUsingCount: 1, appsUsingForDialog: [[id: 1]], appsUsingForDialogMore: '2 more'])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def result = script.toolGetDevice('42', 'details', ['relationships'])

        then:
        !result.sections.relationships.keySet().any { it.startsWith('appsUsingForDialog') }
    }

    def "an oversized read continues only with the dependentsCursor it started with"() {
        given: 'a dependents page too large for one result, so it comes back in fragments'
        def apps = (0..<150).collect { i -> [id: i + 100, name: 'Rule-5.1', label: 'x' * 1500] }
        device('10', [appsUsing: apps, appsUsingCount: 150])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }
        def first = script.toolGetDevice('10', 'details', ['relationships'], null, null, null, null, '')
        assert first.contentFormat == 'json-fragment' && first.nextCursor

        when: 'the same arguments continue'
        def next = script.toolGetDevice('10', 'details', ['relationships'], null, first.nextCursor, null, null, '')

        then:
        next.offset > 0

        when: 'the cursor is reused with another dependentsCursor'
        script.toolGetDevice('10', 'details', ['relationships'], null, first.nextCursor, null, null, '100')

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('selection changed')
    }

    @spock.lang.Unroll
    def "a dependentsCursor outside the list names dependentsCursor ('#cursor')"() {
        given:
        device('10', [appsUsing: [[id: 1], [id: 2], [id: 3]], appsUsingCount: 3])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        relationships('10', cursor)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('dependentsCursor ')
        e.message.contains('relationships.dependentsNextCursor')

        where:
        cursor << ['500', '3', '99999999999']
    }

    def "a dependentsCursor inside the list pages from it"() {
        given:
        device('10', [appsUsing: [[id: 1], [id: 2], [id: 3]], appsUsingCount: 3])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def r = relationships('10', '2')

        then:
        r.appsUsing*.id == [3]
        r.dependentsTotal == 3
    }

    @spock.lang.Unroll
    def "dependentsCursor is refused outside details mode with relationships, before any fetch (#mode, #sections, '#cursor')"() {
        given:
        device('10', [appsUsing: [], appsUsingCount: 0])

        when:
        script.toolGetDevice('10', mode, sections, null, null, null, null, cursor)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('dependentsCursor')
        !hubGet.calls.any { it.path.startsWith('/device/fullJson/') }

        where:
        mode            | sections   | cursor
        'configuration' | null       | ''
        'details'       | ['state']  | ''
        'details'       | null       | 'abc'
    }

    def "an unknown device is refused before any fetch"() {
        when:
        script.toolGetDevice('999', 'details', ['relationships'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('Device not found')
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "dispatch returns the dependents (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        device('42', [appsUsing: [[id: 100, name: 'Room Lighting', label: 'Kitchen Lights', trueLabel: null, disabled: false],
                                  [id: 200, name: 'Rule-5.1', label: '<b>Auto Rule</b>', trueLabel: 'Auto Rule', disabled: true]],
                      appsUsingCount: 2, parentApp: null])
        script.metaClass.getAppsUsingDevice = { Long id -> [] }

        when:
        def response = mcpDriver.callTool('hub_get_device', [deviceId: '42', mode: 'details', sections: ['relationships'], dependentsCursor: ''])

        then:
        response.error == null
        !response.result.isError
        def r = mcpDriver.parseInner(response).sections.relationships
        r.appsUsingCount == 2
        r.appsUsing*.name == ['Room Lighting', 'Rule-5.1']
        r.appsUsing[1].disabled == true
        r.appsUsing[1].trueLabel == 'Auto Rule'
        r.dependentsTotal == 2

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "dispatch maps a misplaced dependentsCursor to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        device('42', [appsUsing: [], appsUsingCount: 0])

        when:
        def response = mcpDriver.callTool('hub_get_device', [deviceId: '42', mode: 'summary', dependentsCursor: ''])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('dependentsCursor')

        where:
        useGateways << [true, false]
    }

    def "the dedicated dependents tool is gone from every surface"() {
        when:
        settingsMap.useGateways = false
        def flat = script.getToolDefinitions()*.name
        def all = script.getAllToolDefinitions()*.name
        def gatewayTools = script.getGatewayConfig().values().collectMany { it.tools }

        then:
        !flat.contains('hub_list_device_dependents')
        !all.contains('hub_list_device_dependents')
        !gatewayTools.contains('hub_list_device_dependents')
        !script.getReadOnlyToolNames().contains('hub_list_device_dependents')
        !script.getToolDisplayMeta().containsKey('hub_list_device_dependents')
    }
}
