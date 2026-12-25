package server

import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.TestDevice
import support.TestLocation
import support.ToolSpecBase

/**
 * Spec for the hub_manage_logs gateway tools (libraries/mcp-diagnostics-lib.groovy, mcp-debug-logging-lib.groovy):
 *
 * - toolGetHubLogs         -> hub_get_logs          (additional coverage beyond ToolGetHubLogsSpec)
 * - toolGetHubLogs         -> hub_get_logs (Logs page tabs: events, stats, jobs, hub actions)
 * - toolGetDeviceHistory   -> hub_list_device_events (core tool; windowed device and app branches)
 * - toolGetDebugLogs       -> hub_get_logs(mode:'mcp')
 * - toolDeleteLogs         -> hub_delete_logs
 * - toolSetLogLevel        -> hub_set_log_level
 * - toolGetLoggingStatus   -> hub_get_logs(mode:'status')
 *
 * Mocking strategy (see docs/testing.md):
 *   - hubInternalGet     -> HarnessSpec's hubGet.register(path) closures
 *   - device events     -> native fullJson/eventsJson HTTP fixtures with SDK traps
 *   - app.updateSetting  -> the @Shared appExecutor Mock has getApp() stubbed
 *                           once in setupSpec to return sharedAppStub (a
 *                           TestChildApp). HubitatAppScript's @Delegate to
 *                           AppExecutor resolves script.app through this stub
 *                           rather than returning null and NPE'ing when the
 *                           server calls app.updateSetting(...). cleanup()
 *                           clears the settingsStore between tests.
 *   - MCP debug logs     -> seedDebugLogHistory populates the in-memory history
 *
 * Additional hub_get_logs coverage — this spec complements ToolGetHubLogsSpec
 * with level/source/limit/empty-response/deviceId/appId/truncation cases.
 */
class ToolManageLogsSpec extends ToolSpecBase {

    private void nativeDeviceEvents(TestDevice device, Closure rows) {
        hubGet.register("/device/fullJson/${device.id}") {
            JsonOutput.toJson([device: [id: device.id, name: device.name, label: device.label, currentStates: [:]]])
        }
        hubGet.register("/device/eventsJson/${device.id}") { Map params ->
            assert params == [:]
            JsonOutput.toJson(rows().collect { row ->
                row + [date: row.date instanceof Date ? row.date.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ") : row.date]
            })
        }
        device.metaClass.eventsSince = { Date since, Map opts -> throw new AssertionError('SDK event history is forbidden') }
        device.metaClass.events = { Map opts -> throw new AssertionError('SDK recent events are forbidden') }
    }

    @Shared private TestChildApp sharedAppStub = new TestChildApp(id: 1L, label: 'MCP')
    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        // HarnessSpec.setupSpec runs first (Spock auto-invokes superclass
        // fixtures in declaration order). Layering getApp() onto the
        // already-built mock here gives toolSetLogLevel's app.updateSetting
        // call a non-null target. Same additive-stub pattern that
        // ToolRoomsSpec uses for appExecutor.httpPost(_, _).
        appExecutor.getApp() >> sharedAppStub
        // Keep location context available to the non-device monitoring tools.
        appExecutor.getLocation() >> sharedLocation
    }

    def cleanup() {
        sharedAppStub.settingsStore.clear()
    }

    // -------- toolGetHubLogs (additional coverage) --------

    def "hub_get_logs filters by level=#level"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                'App 1\tdebug\tDebug msg\t2026-04-19 10:00:00.000\ttype',
                'App 1\tinfo\tInfo msg\t2026-04-19 10:00:01.000\ttype',
                'App 1\twarn\tWarn msg\t2026-04-19 10:00:02.000\ttype',
                'App 1\terror\tError msg\t2026-04-19 10:00:03.000\ttype'
            ])
        }

        when:
        def result = script.toolGetHubLogs([level: level])

        then:
        result.entries.size() == 1
        result.entries[0].level == level
        result.entries[0].message == expectedMsg

        where:
        level   | expectedMsg
        'debug' | 'Debug msg'
        'info'  | 'Info msg'
        'warn'  | 'Warn msg'
        'error' | 'Error msg'
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch filters by level=warn (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                'App 1\tdebug\tDebug msg\t2026-04-19 10:00:00.000\ttype',
                'App 1\tinfo\tInfo msg\t2026-04-19 10:00:01.000\ttype',
                'App 1\twarn\tWarn msg\t2026-04-19 10:00:02.000\ttype',
                'App 1\terror\tError msg\t2026-04-19 10:00:03.000\ttype'
            ])
        }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [level: 'warn'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.entries.size() == 1
        inner.entries[0].level == 'warn'
        inner.entries[0].message == 'Warn msg'

        where:
        useGateways << [true, false]
    }

    private static final String MIXED_PAST = JsonOutput.toJson([
        'App 1\tdebug\tDebug msg\t2026-04-19 10:00:00.000\ttype',
        'App 1\tinfo\tInfo msg\t2026-04-19 10:00:01.000\ttype',
        'App 2\twarn\tWarn msg\t2026-04-19 10:00:02.000\ttype',
        'App 2\terror\tError msg\t2026-04-19 10:00:03.000\ttype',
        'App 2\terror\tError two\t2026-04-19 10:00:04.000\ttype',
        'App 3\tfatal\tOdd level\t2026-04-19 10:00:05.000\ttype'
    ])

    def "hub_get_logs minLevel keeps that level and the more severe ones, never an unknown level"() {
        given:
        hubGet.register('/logs/past/json') { params -> MIXED_PAST }

        when:
        def result = script.toolGetHubLogs([minLevel: minLevel, level: level])

        then:
        result.entries*.level == expected
        result.matched == expected.size()

        where:
        minLevel | level || expected
        'warn'   | null  || ['error', 'error', 'warn']
        'error'  | 'all' || ['error', 'error']
        'trace'  | null  || ['error', 'error', 'warn', 'info', 'debug']
        'WARN'   | null  || ['error', 'error', 'warn']
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch takes minLevel (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/past/json') { params -> MIXED_PAST }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'past', minLevel: 'warn'])

        then:
        !response.result.isError
        mcpDriver.parseInner(response).entries*.level == ['error', 'error', 'warn']

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs summary counts every filtered past row by level and source, ignoring limit and pageSize"() {
        given:
        hubGet.register('/logs/past/json') { params -> MIXED_PAST }

        when:
        def result = script.toolGetHubLogs([summary: true, minLevel: 'info', limit: 1, pageSize: 1, cursor: ''])

        then:
        result.mode == 'past'
        result.total == 6
        result.matched == 4
        result.byLevel == [info: 1, warn: 1, error: 2]
        result.bySource == ['App 2': 3, 'App 1': 1]
        (result.bySource.keySet() as List) == ['App 2', 'App 1']
        !result.containsKey('entries')
        !result.containsKey('nextCursor')
        !result.containsKey('sourcesOmitted')
    }

    def "hub_get_logs summary keeps the 50 busiest sources and counts the rest"() {
        given:
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson((1..60).collectMany { n ->
                (1..(n == 7 ? 3 : 1)).collect { "Src ${String.format('%02d', n)}\tinfo\tm\t2026-04-19 10:00:00.000\ttype".toString() }
            })
        }

        when:
        def result = script.toolGetHubLogs([mode: 'past', summary: true])

        then:
        result.matched == 62
        result.bySource.size() == 50
        (result.bySource.keySet() as List)[0..1] == ['Src 07', 'Src 01']
        result.sourcesOmitted == 10
        result.byLevel.values().sum() == result.matched
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch returns a past summary (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/past/json') { params -> MIXED_PAST }

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [summary: true, pattern: 'error']))

        then:
        inner.matched == 2
        inner.byLevel == [error: 2]
        inner.bySource == ['App 2': 2]

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs minLevel with summary counts current-firmware rows by lowercase level, a sourceless row under ''"() {
        given:
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                '2026-04-19 10:00:00.000\tWARN\tapp|1|X|first warning',
                '2026-04-19 10:00:01.000\tINFO\tapp|1|X|info line',
                '2026-04-19 10:00:02.000\tERROR\tdev|7|Lamp|failed',
                '2026-04-19 10:00:03.000\tWARN\tplain warning with no source prefix',
                '2026-04-19 10:00:04.000\tDEBUG\tapp|1|X|debug line'
            ])
        }

        when:
        def result = script.toolGetHubLogs([mode: 'past', minLevel: 'warn', summary: true])

        then:
        result.total == 5
        result.matched == 3
        result.byLevel == [warn: 2, error: 1]
        result.bySource == ['': 1, Lamp: 1, X: 1]
        !result.containsKey('entries')
    }

    def "hub_get_logs past summary counts the benign RM noise among the matched rows"() {
        given:
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                "Rule 1606\terror\tjava.lang.NullPointerException: Cannot get property 'n' on null object on line 1576 (method periodic)\t2026-04-19 10:00:01.000\ttype",
                'App 1\tinfo\tordinary message\t2026-04-19 10:00:00.000\ttype'
            ])
        }

        when:
        def result = script.toolGetHubLogs([mode: 'past', summary: true])

        then:
        result.matched == 2
        result.byLevel == [error: 1, info: 1]
        result.benignRmNoiseCount == 1
        result.benignRmNoiseNote.contains('NON-FATAL')
        !result.containsKey('entries')
    }

    def "hub_get_logs with past and mcp listed takes summary and minLevel for both"() {
        given:
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(['2026-09-06 12:00:00.000\tWARN\tapp|1|A|careful', '2026-09-06 12:00:01.000\tINFO\tapp|1|A|hello'])
        }
        // The harness keeps the MCP log at error, so only error lines are stored.
        2.times { script.mcpLog('error', 'server', "mcp failure ${it}") }

        when:
        def result = script.toolGetHubLogs([mode: ['past', 'mcp'], summary: true, minLevel: 'warn'])

        then:
        result.modes.keySet() as List == ['past', 'mcp']
        result.modes.past.byLevel == [warn: 1]
        result.modes.mcp.byLevel == [error: 2]
        result.modes.mcp.bySource == [server: 2]
        !result.modes.past.containsKey('entries')
        !result.modes.mcp.containsKey('entries')
    }

    def "hub_get_logs pattern searches the source name and the message (case-insensitive)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                'Kitchen Light\tinfo\tSwitch turned on\t2026-04-19 10:00:00.000\ttype',
                'Bedroom Fan\tinfo\tSpeed set\t2026-04-19 10:00:01.000\ttype',
                'Kitchen Motion\tinfo\tMotion detected\t2026-04-19 10:00:02.000\ttype'
            ])
        }

        when:
        def result = script.toolGetHubLogs([pattern: 'kitchen'])

        then: 'case-insensitive match against name or message'
        result.entries.size() == 2
        result.entries.every { it.name.toLowerCase().contains('kitchen') }
    }

    def "hub_get_logs trims to the limit argument (keeping newest)"() {
        given:
        settingsMap.enableRead = true
        def lines = (1..10).collect { i ->
            "App 1\tinfo\tMessage ${i}\t2026-04-19 10:00:0${i}.000\ttype".toString()
        }
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(lines) }

        when:
        def result = script.toolGetHubLogs([limit: 3])

        then:
        result.entries.size() == 3
        result.count == 3
        result.entries[0].message == 'Message 10'
        result.entries[1].message == 'Message 9'
        result.entries[2].message == 'Message 8'
    }

    def "hub_get_logs scopes to a selected device and passes type=dev&id=X in query"() {
        given: 'selected ownership and matching native identity'
        settingsMap.enableRead = true
        def device = new TestDevice(id: 42, name: 'K', label: 'K')
        settingsMap.selectedDevices = [device]
        hubGet.register('/device/fullJson/42') { JsonOutput.toJson([device: [id: 42, name: 'K']]) }
        def capturedParams = null
        hubGet.register('/logs/past/json') { params ->
            capturedParams = params
            JsonOutput.toJson(['K\tinfo\thi\t2026-04-19 10:00:00.000\ttype'])
        }

        when:
        def result = script.toolGetHubLogs([deviceId: '42'])

        then:
        capturedParams == [type: 'dev', id: '42']
        result.entries.size() == 1
    }

    def "hub_get_logs rejects a malformed deviceId before hitting the hub"() {
        given:
        settingsMap.enableRead = true
        // If the tool ever called hubInternalGet, HubInternalGetMock would throw
        // (unstubbed), so the IllegalArgumentException below proves the pre-HTTP
        // validation fired.

        when:
        script.toolGetHubLogs([deviceId: '../999'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('deviceId')
        hubGet.calls.empty
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch maps malformed-deviceId IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_logs', [deviceId: '../999'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('deviceId')
        hubGet.calls.empty

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs scopes to an app and passes type=app&id=X in query"() {
        given:
        settingsMap.enableRead = true
        def capturedParams = null
        hubGet.register('/logs/past/json') { params ->
            capturedParams = params
            JsonOutput.toJson(['App 7\tinfo\thi\t2026-04-19 10:00:00.000\ttype'])
        }

        when:
        def result = script.toolGetHubLogs([appId: '7'])

        then:
        capturedParams == [type: 'app', id: '7']
        result.entries.size() == 1
    }

    def "hub_get_logs truncates messages when estimated JSON exceeds the 99,000-byte result cap"() {
        given: 'many entries with long messages so estimatedJsonSize trips the 99,000-byte truncation guard'
        settingsMap.enableRead = true
        def longMsg = 'x' * 2000
        def lines = (1..200).collect { i ->
            "App 1\tinfo\t${longMsg}\t2026-04-19 10:00:${String.format('%02d', (i % 60))}.000\ttype".toString()
        }
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(lines) }

        when: 'limit=200 means ~200 entries × (2000 message + overhead) > 99000'
        def result = script.toolGetHubLogs([limit: 200])

        then:
        result.truncated == true
        result.note.contains('cut to 200 characters')
        result.entries.every { it.message.length() <= 200 }
    }

    def "hub_get_logs past with limit 0 keeps the newest rows that fit and counts the ones it left out"() {
        given: 'more rows than fit even with their messages cut; quotes count twice over the relay'
        settingsMap.enableRead = true
        def lines = (1..1500).collect { i -> "2026-09-06 12:00:00.000\tINFO\tapp|1|A|row ${i} ${'"' * 300}".toString() }
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(lines) }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [limit: 0])
        def inner = mcpDriver.parseInner(response)

        then:
        !inner.containsKey('responseTooLarge')
        inner.truncated == true
        inner.matched == 1500
        inner.entries[0].message.startsWith('app|1|A|row 1500 ')
        inner.count == inner.entries.size()
        inner.count > 50
        inner.rowsOmitted == 1500 - inner.count
        inner.note.contains("oldest ${inner.rowsOmitted} of these rows were left out")
    }

    def "hub_get_logs past joins the rows the hub splits a multi-line message into"() {
        given: 'rows as the hub sends them, one per line of a message'
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson([
                '2026-12-23 05:07:32.650\tINFO \tdev|7|Rig|AA one', 'AA two', 'AA three\ttab',
                '2026-12-23 05:07:32.672\tWARN \tapp|7|Server|next',
                '2026-12-23 05:07:32.700\tINFO \tplain hub line\twith a tab'
            ])
        }

        when:
        def result = script.toolGetHubLogs([:])
        def later = script.toolGetHubLogs([pattern: 'AA two'])

        then:
        result.total == 3
        result.entries*.message == ['plain hub line\twith a tab', 'app|7|Server|next', 'dev|7|Rig|AA one\nAA two\nAA three\ttab']
        result.entries*.level == ['INFO', 'WARN', 'INFO']
        later.entries*.name == ['Rig']
    }

    @spock.lang.Unroll
    def "hub_get_logs pages reach every row past the default limit, and a passed limit still caps them (#mode)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson((1..130).collect { "2026-09-06 12:00:00.000\tINFO\tapp|1|A|row ${it}".toString() })
        }
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([deviceStats: (1..130).collect { [id: it, name: "D${it}".toString(), pct: it] }])
        }

        when:
        def unpaged = script.toolGetHubLogs([mode: mode])
        def first = script.toolGetHubLogs([mode: mode, cursor: ''])
        def second = script.toolGetHubLogs([mode: mode, cursor: first.nextCursor])
        def capped = script.toolGetHubLogs([mode: mode, cursor: '', pageSize: 50, limit: 60])
        def cappedEnd = script.toolGetHubLogs([mode: mode, cursor: capped.nextCursor, pageSize: 50, limit: 60])

        then:
        unpaged.count == byDefault
        first.count == 100
        second.count == 30
        !second.containsKey('nextCursor')
        cappedEnd.count == 10
        !cappedEnd.containsKey('nextCursor')

        where:
        mode      | byDefault
        'past'    | 100
        'devices' | 20
    }

    def "hub_get_logs handles empty hub response gracefully"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/past/json') { params -> null }

        when:
        def result = script.toolGetHubLogs([:])

        then:
        result.entries == []
        result.count == 0
        result.total == 0
    }

    // -------- toolGetDeviceHistory --------

    // -------- hub_get_logs: location and hub events --------

    private static final String LOCATION_ROWS = '''[
      {"name":"mode","value":"Night","unit":null,"descriptionText":"Mode changed to Night","isStateChange":true,"type":"API","date":"2009-02-13T22:30:00.000+0000"},
      {"name":"hsmStatus","value":"armedAway","unit":null,"descriptionText":"HSM armed away","isStateChange":true,"type":"API","date":"2009-02-13T22:00:00.000+0000"},
      {"name":"variable:guestCount","value":"3","unit":null,"descriptionText":"hub variable updated","isStateChange":true,"type":"HUB_VARIABLE_SET","date":"2009-02-13T21:00:00.000+0000"}
    ]'''

    def "hub_get_logs locationEvents returns the Logs page's rows with the hub's own field names"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }

        when:
        def result = script.toolGetHubLogs([mode: 'locationEvents'])

        then: 'it reads the endpoint the Logs page uses, once'
        hubGet.calls*.path == ['/logs/eventsJson']

        and: 'rows are the native rows, in the hub\'s order'
        result.mode == 'locationEvents'
        result.total == 3
        result.matched == 3
        result.count == 3
        result.entries*.name == ['mode', 'hsmStatus', 'variable:guestCount']
        result.entries[0] == [name: 'mode', value: 'Night', descriptionText: 'Mode changed to Night',
                              isStateChange: true, type: 'API', date: '2009-02-13T22:30:00.000+0000']

        and: 'the null unit is left out of each row and named once'
        result.nullFields == ['unit']
        result.entries.every { !it.containsKey('unit') }
    }

    def "hub_get_logs names a field in nullFields when it is null on some rows and keeps it where it is set"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '[{"name":"temp","value":"70","unit":"F","deviceId":null},{"name":"mode","value":"Day","unit":null,"deviceId":null}]'
        }

        when:
        def result = script.toolGetHubLogs([mode: 'locationEvents'])

        then:
        result.nullFields == ['deviceId', 'unit']
        result.entries == [[name: 'temp', value: '70', unit: 'F'], [name: 'mode', value: 'Day']]
    }

    def "hub_get_logs leaves nullFields out when no row has a null field"() {
        given:
        hubGet.register('/hub/eventsJson') { params -> '[{"name":"systemStart","value":"","date":"2009-02-13T22:15:00.000+0000"}]' }

        when:
        def result = script.toolGetHubLogs([mode: 'hubEvents'])

        then:
        !result.containsKey('nullFields')
        result.entries == [[name: 'systemStart', value: '', date: '2009-02-13T22:15:00.000+0000']]
    }

    def "hub_get_logs with a list of modes answers every tab under its own key in one call"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        hubGet.register('/hub/eventsJson') { params -> '[{"name":"lowMemory","value":"","date":"2009-02-13T22:15:00.000+0000"}]' }

        when:
        def result = script.toolGetHubLogs([mode: ['locationEvents', 'hubEvents'], since: '2009-02-13T21:30:00.000+0000'])

        then: 'each tab is read once and filtered by the shared arguments'
        hubGet.calls*.path == ['/logs/eventsJson', '/hub/eventsJson']
        result.modes.keySet() as List == ['locationEvents', 'hubEvents']
        result.modes.locationEvents.entries*.name == ['mode', 'hsmStatus']
        result.modes.hubEvents.entries*.name == ['lowMemory']
        !result.modes.locationEvents.containsKey('mode')
        !result.containsKey('failedModes')
    }

    def "hub_get_logs with a list of job modes serves all three from one /logs/json fetch"() {
        given:
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(2) }

        when:
        def result = script.toolGetHubLogs([mode: ['scheduledJobs', 'runningJobs', 'hubActions'], deviceId: '900'])

        then:
        fetches.get() == 1
        result.modes.keySet() as List == ['scheduledJobs', 'runningJobs', 'hubActions']
        result.modes.runningJobs.entries*.owner == [[type: 'device', id: 900]]
        result.modes.hubActions.entries*.owner == [[type: 'device', id: 900]]
        result.modes.scheduledJobs.matched == 0

        and: 'the shared fetch is stated once'
        result.uptime == '1d'
        result.snapshot.fetchedAt instanceof Number
        result.modes.values().every { !it.containsKey('uptime') && !it.containsKey('snapshot') }
    }

    def "hub_get_logs with a list of modes keeps the other tabs when one fails"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        hubGet.register('/hub/eventsJson') { params -> '{"a":1}' }

        when:
        def result = script.toolGetHubLogs([mode: ['locationEvents', 'hubEvents']])

        then:
        result.failedModes == ['hubEvents']
        result.modes.hubEvents.isError == true
        result.modes.hubEvents.error.contains('unexpected shape')
        result.modes.locationEvents.count == 3
    }

    // Issue 584: a tab's success:false marks it failed even without an isError key.
    def "hub_get_logs with a list of modes counts a tab that returns success:false as failed"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        script.metaClass.toolGetLoggingStatus = { a -> [success: false, error: 'status unavailable'] }

        when:
        def result = script.toolGetHubLogs([mode: ['locationEvents', 'status']])

        then:
        result.failedModes == ['status']
        !result.modes.status.containsKey('isError')
        !result.containsKey('success')
        result.modes.locationEvents.count == 3
    }

    def "hub_get_logs with a list of modes returns each tab's first page with its own cursor"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(150) }
        hubGet.register('/hub/eventsJson') { params -> '[]' }

        when:
        def result = script.toolGetHubLogs([mode: ['scheduledJobs', 'hubEvents']])
        def sized = script.toolGetHubLogs([mode: ['scheduledJobs', 'hubEvents'], pageSize: 70])

        then: '50 rows per tab by default'
        result.modes.scheduledJobs.count == 50
        result.modes.scheduledJobs.matched == 150
        result.modes.scheduledJobs.nextCursor ==~ /50@\d+/
        result.modes.hubEvents.count == 0
        !result.modes.hubEvents.containsKey('nextCursor')

        and: 'pageSize sets it'
        sized.modes.scheduledJobs.count == 70
        sized.modes.scheduledJobs.nextCursor ==~ /70@\d+/
    }

    def "hub_get_logs pageSize pages a single tab, alone or with a cursor"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(150) }

        when:
        def first = script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 40])
        def next = script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 40, cursor: first.nextCursor])
        def whole = script.toolGetHubLogs([mode: 'scheduledJobs'])

        then:
        first.entries*.id == (1..40).collect { "app${it}Recur.run".toString() }
        first.nextCursor == "40@${first.snapshot.fetchedAt}".toString()
        next.entries*.id == (41..80).collect { "app${it}Recur.run".toString() }
        next.nextCursor == "80@${first.snapshot.fetchedAt}".toString()
        !next.containsKey('snapshotChanged')
        whole.count == 150
        !whole.containsKey('nextCursor')
    }

    def "hub_get_logs with a list of modes validates every tab before reading any"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(1) }

        when: 'the MCP log comes first, so only the up-front check can catch the bad pageSize for the jobs tab'
        script.toolGetHubLogs([mode: ['mcp', 'scheduledJobs'], pageSize: 500])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('pageSize must be a whole number from 1 to 100')
        hubGet.calls.empty
    }

    def "hub_get_logs with a list of modes is an error when every tab fails, and keeps the other tabs when one does"() {
        given:
        hubGet.register('/logs/past/json') { params -> throw new RuntimeException('store down') }
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        hubGet.register('/hub/eventsJson') { params -> '{"a":1}' }

        when:
        def one = script.toolGetHubLogs([mode: ['past', 'locationEvents']])
        def all = script.toolGetHubLogs([mode: ['past', 'hubEvents']])

        then:
        one.failedModes == ['past']
        !one.containsKey('isError')
        one.modes.past.note.contains("hub_get_logs(mode='past')")
        one.modes.locationEvents.count == 3
        all.isError == true
        all.success == false
        all.error.contains('Every listed tab failed')
    }

    def "hub_get_logs with past and mcp listed returns both, each as its first page"() {
        given:
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(['2026-09-06 12:00:00.000\tINFO\tapp|1|A|hello']) }

        when:
        def result = script.toolGetHubLogs([mode: ['past', 'mcp']])

        then:
        result.modes.keySet() as List == ['past', 'mcp']
        result.modes.past.count == 1
        result.modes.mcp.entries instanceof List
    }

    def "hub_get_logs with a list of modes takes pageSize for every tab, the MCP log as its limit"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(3) }
        3.times { script.mcpLog('error', 'server', "entry ${it}") }

        when:
        def result = script.toolGetHubLogs([mode: ['scheduledJobs', 'mcp', 'status'], pageSize: 2])

        then:
        !result.containsKey('isError')
        result.modes.keySet() as List == ['scheduledJobs', 'mcp', 'status']
        result.modes.scheduledJobs.count == 2
        result.modes.scheduledJobs.nextCursor != null
        result.modes.mcp.entries.size() == 2
        !result.modes.status.containsKey('isError')
    }

    @Unroll
    def "hub_get_logs with a list of modes refuses #args before reading anything"() {
        when:
        script.toolGetHubLogs(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(says)
        hubGet.calls.empty

        where:
        args                                                              || says
        [mode: ['locationEvents', 'scheduledJobs'], deviceId: '5']        || "do not apply to log mode 'locationEvents'"
        [mode: ['apps', 'hubEvents'], sortBy: 'pct']                      || 'sortBy applies to devices, apps. A list of modes takes only arguments every listed mode accepts'
        [mode: ['mcp', 'status'], pattern: 'x']                           || "Parameters pattern do not apply to log mode 'status', which takes pageSize."
        [mode: ['mcp', 'status'], pageSize: 5, since: '1h']               || "Parameters since do not apply to log mode 'mcp', which takes level, minLevel, summary, component, pattern, patterns, patternMode, limit, cursor, pageSize."
        [mode: ['hubEvents', 'locationEvents'], cursor: '']               || 'cursor pages one mode'
        [mode: ['hubEvents', 'nope']]                                     || 'Invalid log mode: nope'
        [mode: []]                                                        || 'at least one tab'
        [mode: ['mcp', 'status'], pageSize: 0]                            || 'pageSize must be a whole number from 1 to 100'
        [mode: ['mcp', 'status'], pageSize: 101]                          || 'pageSize must be a whole number from 1 to 100'
        [mode: ['mcp', 'status'], pageSize: '20']                         || 'pageSize must be a whole number from 1 to 100'
        [mode: 'mcp', limit: -1]                                          || 'limit must be a whole number'
        [mode: 'mcp', limit: 'abc']                                       || 'limit must be a whole number'
        [mode: 'mcp', limit: 4294967301L]                                 || 'limit must be a whole number'
        [mode: 'mcp', level: 'bogus']                                     || 'level must be one of'
    }

    @Unroll
    def "hub_get_logs via dispatch takes a list of modes (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        hubGet.register('/hub/eventsJson') { params -> '[]' }

        when:
        def inner = useGateways ?
            mcpDriver.parseInner(mcpDriver.callTool('hub_read_diagnostics', [tool: 'hub_get_logs', args: [mode: ['locationEvents', 'hubEvents']]])) :
            mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: ['locationEvents', 'hubEvents']]))

        then:
        inner.modes.locationEvents.count == 3
        inner.modes.hubEvents.count == 0

        where:
        useGateways << [false, true]
    }

    def "hub_get_logs hubEvents reads the Hub events tab"() {
        given:
        hubGet.register('/hub/eventsJson') { params ->
            '[{"name":"lowMemory","value":"","descriptionText":"Hub memory is critically low, rebooting now","date":"2009-02-13T22:15:00.000+0000"}]'
        }

        when:
        def result = script.toolGetHubLogs([mode: 'hubEvents', pattern: 'lowMemory'])

        then:
        hubGet.calls*.path == ['/hub/eventsJson']
        result.count == 1
        result.entries[0].descriptionText.contains('rebooting now')
    }

    @Unroll
    def "hub_get_logs locationEvents pattern #pattern searches name, descriptionText and value"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }

        when:
        def result = script.toolGetHubLogs([mode: 'locationEvents', pattern: pattern])

        then:
        result.entries*.name == names
        result.matched == names.size()
        result.total == 3

        where:
        pattern        || names
        '^mode$'       || ['mode']
        'armed'        || ['hsmStatus']
        '^3$'          || ['variable:guestCount']
        'HUB VARIABLE' || ['variable:guestCount']
        'variable:guestCount' || ['variable:guestCount']
        '^variable:guestcount$' || ['variable:guestCount']
        '^variable:guest$'      || []
    }

    def "hub_get_logs event since excludes the bookmarked instant and until bounds the window"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }

        when: 'since is the hsmStatus row\'s own date'
        def after = script.toolGetHubLogs([mode: 'locationEvents', since: '2009-02-13T22:00:00.000+0000'])
        def slice = script.toolGetHubLogs([mode: 'locationEvents', since: '2009-02-13T20:00:00.000+0000', until: '2009-02-13T22:00:00.000+0000'])
        def relative = script.toolGetHubLogs([mode: 'locationEvents', since: '2h'])
        def seconds = script.toolGetHubLogs([mode: 'locationEvents', since: '7200s'])
        def signed = script.toolGetHubLogs([mode: 'locationEvents', since: '-2h'])

        then:
        after.entries*.name == ['mode']
        slice.entries*.name == ['hsmStatus', 'variable:guestCount']
        relative.entries*.name == ['mode', 'hsmStatus']
        seconds.entries*.name == relative.entries*.name
        signed.entries*.name == relative.entries*.name
    }

    def "hub_get_logs event rows whose date cannot be read stay and are counted"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"in window","date":"2009-02-13T22:00:00.000+0000"},
              {"name":"mode","value":"Day","descriptionText":"no date"}
            ]'''
        }

        when:
        def result = script.toolGetHubLogs([mode: 'locationEvents', since: '6h'])

        then:
        result.count == 2
        result.timeFilterUnparseable == 1
    }

    def "hub_get_logs event limit keeps the first rows and cursor pages them"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }

        when:
        def limited = script.toolGetHubLogs([mode: 'locationEvents', limit: 2])
        def firstPage = script.toolGetHubLogs([mode: 'locationEvents', cursor: ''])

        then:
        limited.entries*.name == ['mode', 'hsmStatus']
        limited.matched == 3
        firstPage.count == 3
        !firstPage.containsKey('nextCursor')
    }

    def "hub_get_logs event cursor neither repeats nor skips a row when an event arrives between pages"() {
        given: 'the hub lists one more event, newest first, by the time the second page is read'
        String newer = '{"name":"mode","value":"Day","descriptionText":"Mode changed to Day","date":"2009-02-13T23:00:00.000+0000"},'
        def reads = 0
        hubGet.register('/logs/eventsJson') { params -> reads++ == 0 ? LOCATION_ROWS : LOCATION_ROWS.replaceFirst(/\[/, '[' + newer) }

        when:
        def first = script.toolGetHubLogs([mode: 'locationEvents', pageSize: 2])
        def second = script.toolGetHubLogs([mode: 'locationEvents', pageSize: 2, cursor: first.nextCursor])
        def fresh = script.toolGetHubLogs([mode: 'locationEvents', pageSize: 2])

        then: 'the second page holds the row after the first page, not the first page\'s last row again'
        first.entries*.name == ['mode', 'hsmStatus']
        second.entries*.name == ['variable:guestCount']
        second.total == 4
        !second.containsKey('nextCursor')

        and: 'a new first page starts from the newest event'
        fresh.entries*.value == ['Day', 'Night']
    }

    def "hub_get_logs past cursor neither repeats nor skips a row when a log line arrives between pages"() {
        given: 'the hub lists one more line, oldest first, by the time the second page is read'
        List lines = (1..4).collect { n -> "2026-09-06 12:00:0${n}.000\tinfo\tapp|1|A|line ${n}".toString() }
        String newer = '2026-09-06 12:00:09.000\tinfo\tapp|1|A|line 9'
        def reads = 0
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(reads++ == 0 ? lines : lines + [newer]) }

        when:
        def first = script.toolGetHubLogs([mode: 'past', pageSize: 2])
        def second = script.toolGetHubLogs([mode: 'past', pageSize: 2, cursor: first.nextCursor])
        def fresh = script.toolGetHubLogs([mode: 'past', pageSize: 2])

        then: 'the second page holds the two lines after the first page'
        first.entries*.message == ['app|1|A|line 4', 'app|1|A|line 3']
        first.nextCursor ==~ /2@\d+\.1/
        second.entries*.message == ['app|1|A|line 2', 'app|1|A|line 1']
        second.total == 5
        !second.containsKey('nextCursor')

        and: 'a new first page starts from the newest line'
        fresh.entries*.message == ['app|1|A|line 9', 'app|1|A|line 4']
    }

    def "hub_get_logs event cursor skips a later event that has the first page's newest time"() {
        given:
        def row = { String value, int sec -> [name: 'mode', value: value, descriptionText: value, date: "2009-02-13T22:00:0${sec}.000+0000".toString()] }
        List rows = [row('D', 4), row('C', 4), row('B', 2)]
        def reads = 0
        hubGet.register('/logs/eventsJson') { params -> JsonOutput.toJson(reads++ == 0 ? rows : [row('E', 4)] + rows) }

        when:
        def first = script.toolGetHubLogs([mode: 'locationEvents', pageSize: 1])
        def second = script.toolGetHubLogs([mode: 'locationEvents', pageSize: 2, cursor: first.nextCursor])

        then:
        first.entries*.value == ['D']
        first.nextCursor ==~ /1@\d+\.2/
        second.entries*.value == ['C', 'B']
    }

    def "hub_get_logs past cursor skips a later line that has the first page's newest time"() {
        given: 'lines 3 and 4 share the newest time, and two more lines with that time arrive between pages'
        def line = { int n, int sec -> "2026-09-06 12:00:0${sec}.000\tinfo\tapp|1|A|line ${n}".toString() }
        List lines = [line(1, 1), line(2, 2), line(3, 4), line(4, 4)]
        def reads = 0
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(reads++ == 0 ? lines : lines + [line(5, 4), line(6, 4)]) }

        when:
        def first = script.toolGetHubLogs([mode: 'past', pageSize: 1])
        def second = script.toolGetHubLogs([mode: 'past', pageSize: 1, cursor: first.nextCursor])
        def third = script.toolGetHubLogs([mode: 'past', pageSize: 2, cursor: second.nextCursor])

        then: 'the older line with the shared time is kept, the late ones are left out'
        first.entries*.message == ['app|1|A|line 4']
        first.nextCursor ==~ /1@\d+\.2/
        second.entries*.message == ['app|1|A|line 3']
        second.nextCursor == '2' + first.nextCursor.substring(1)
        third.entries*.message == ['app|1|A|line 2', 'app|1|A|line 1']
        !third.containsKey('nextCursor')
    }

    @Unroll
    def "hub_get_logs #mode says so when a later page comes from another read of the Logs page"() {
        given:
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        List rows = (1..5).collect { [id: it, name: "row ${it}".toString(), total: 100 - it, link: ''] }
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', jobs: rows, runningJobs: rows, hubCommands: rows, deviceStats: rows, appStats: rows])
        }
        def first = script.toolGetHubLogs([mode: mode, pageSize: 2])

        when: 'the next page reuses the first page\'s read, and the one after it reads again'
        def same = script.toolGetHubLogs([mode: mode, pageSize: 2, cursor: first.nextCursor])
        virtualNow.addAndGet(31000L)
        def other = script.toolGetHubLogs([mode: mode, pageSize: 2, cursor: same.nextCursor])

        then:
        !first.containsKey('snapshotChanged')
        same.count == 2
        !same.containsKey('snapshotChanged')
        !same.containsKey('note')
        other.count == 1
        other.snapshotChanged == true
        other.note.contains("start again with cursor ''")

        where:
        mode << ['devices', 'apps', 'scheduledJobs', 'runningJobs', 'hubActions']
    }

    @Unroll
    def "hub_get_logs answers a page past the end of a list that shrank with no rows and the restart note (#left left)"() {
        given:
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def count = new java.util.concurrent.atomic.AtomicInteger(5)
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(count.get()) }
        def first = script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 2])

        when:
        count.set(left)
        virtualNow.addAndGet(31000L)
        def second = script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 2, cursor: first.nextCursor])

        then:
        second.entries == []
        second.count == 0
        second.matched == left
        second.snapshotChanged == true
        second.note.contains("start again with cursor ''")
        !second.containsKey('nextCursor')

        where:
        left << [1, 2]
    }

    @Unroll
    def "hub_get_logs answers a #mode page past the end of a list that lost rows since page 1 with no rows and the restart note (#left left)"() {
        given:
        def count = new java.util.concurrent.atomic.AtomicInteger(5)
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson((0..<5).toList().takeRight(count.get()).collect { "2026-09-06 12:00:0${it}.000\tinfo\tapp|1|A|line ${it}".toString() })
        }
        hubGet.register('/logs/eventsJson') { params ->
            JsonOutput.toJson((0..<5).toList().takeRight(count.get()).collect { [name: "e${it}".toString(), date: "2026-09-06T12:00:0${it}.000+0000".toString()] })
        }
        def first = script.toolGetHubLogs([mode: mode, pageSize: 2, cursor: ''])
        def second = script.toolGetHubLogs([mode: mode, pageSize: 2, cursor: first.nextCursor])
        assert second.nextCursor

        when:
        count.set(left)
        def third = script.toolGetHubLogs([mode: mode, pageSize: 2, cursor: second.nextCursor])

        then:
        third.entries == []
        third.count == 0
        third.note.contains("Start again with cursor ''")
        !third.containsKey('nextCursor')

        where:
        mode             | left
        'past'           | 0
        'past'           | 4
        'locationEvents' | 0
        'locationEvents' | 4
    }

    def "hub_get_logs still refuses an offset past the end of the read it came from"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(5) }
        def first = script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 2])

        when:
        script.toolGetHubLogs([mode: 'scheduledJobs', pageSize: 2, cursor: "9@${first.snapshot.fetchedAt}".toString()])

        then:
        def failure = thrown(IllegalArgumentException)
        failure.message.contains('out of range (size=5)')
    }

    @Unroll
    def "hub_get_logs #mode reports an unreadable endpoint as an error result"() {
        given:
        hubGet.register(path) { params -> body() }

        when:
        def result = script.toolGetHubLogs([mode: mode])

        then:
        result.success == false
        result.isError == true
        result.error.contains(says)

        where:
        mode             | path                    | body                                         || says
        'locationEvents' | '/logs/eventsJson'      | { throw new RuntimeException('store down') } || 'store down'
        'hubEvents'      | '/hub/eventsJson'       | { '{"a":1}' }                                || 'unexpected shape'
        'cloudCalls'     | '/logs/cloudCalls/json' | { '[1]' }                                    || 'unexpected shape'
    }

    @Unroll
    def "hub_get_logs refuses #args for mode #mode before reading anything"() {
        when:
        script.toolGetHubLogs([mode: mode] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(says)
        hubGet.calls.empty

        where:
        mode             | args                            || says
        'locationEvents' | [deviceId: '5']                 || 'do not apply'
        'hubEvents'      | [level: 'warn']                 || 'do not apply'
        'devices'        | [since: '1h']                   || 'do not apply'
        'scheduledJobs'  | [sortBy: 'pct']                 || 'do not apply'
        'status'         | [limit: 5]                      || 'do not apply'
        'hubEvents'      | [sortBy: 'name']                || "Parameters sortBy do not apply to log mode 'hubEvents', which takes pattern, patterns, patternMode, limit, cursor, pageSize, since, until. sortBy applies to devices, apps."
        'status'         | [limit: 5, sortBy: 'pct']       || "Parameters limit, sortBy do not apply to log mode 'status', which takes no arguments. limit applies to past, devices, apps, cloudCalls, locationEvents, hubEvents, scheduledJobs, runningJobs, hubActions, mcp; sortBy applies to devices, apps."
        'mcp'            | [pattern: '(']                  || 'Invalid regex pattern'
        'mcp'            | [pattern: '(a+)+\\1']            || 'pattern must not hold a backslash followed by 1-9 or k< (a backreference)'
        'past'           | [patterns: ['ok', '(?<x>a)\\k<x>']] || 'patterns[1] must not hold a backslash followed by 1-9 or k<'
        'mcp'            | [pattern: '(a+)+\\c\\\\1']        || 'pattern must not hold a backslash followed by 1-9 or k<'
        'past'           | [pattern: 'a\\\\1']                || 'pattern must not hold a backslash followed by 1-9 or k<'
        'devices'        | [sortBy: 'totalMs']             || 'sortBy must be one of'
        'past'           | [since: '31d']                  || '30d cap'
        'past'           | [since: '43201m']               || '30d cap'
        'past'           | [since: '2592001s']             || '30d cap'
        'past'           | [since: '+2h']                  || "use a relative age like '90s', '30m', '2h' or '1d'"
        'past'           | [since: '- 2h']                 || 'Cannot parse since'
        'past'           | [since: '--2h']                 || 'Cannot parse since'
        'locationEvents' | [since: '999999999999999d']     || '30d cap'
        'past'           | [until: '9999999999999999999m'] || '30d cap'
        'past'           | [since: 'yesterday']            || 'Cannot parse since'
        'past'           | [since: '1h', until: '2h']      || 'until must be later than since'
        'past'           | [deviceId: '5', appId: '6']     || 'mutually exclusive'
        'scheduledJobs'  | [appId: 'x']                    || "appId must be a positive whole number of at most 9 digits (got 'x')"
        'past'           | [appId: '0']                    || "appId must be a positive whole number of at most 9 digits (got '0')"
        'past'           | [deviceId: '0']                 || "deviceId must be a positive whole number of at most 9 digits (got '0')"
        'devices'        | [deviceId: '99999999999999999999'] || 'deviceId must be a positive whole number'
        'past'           | [patterns: ['ok', '(']]         || 'Invalid regex patterns[1]'
        'nope'           | [:]                             || 'Invalid log mode'
        'scheduledJobs'  | [pageSize: 0]                   || 'pageSize must be a whole number from 1 to 100'
        'scheduledJobs'  | [pageSize: 101]                 || 'pageSize must be a whole number from 1 to 100'
        'scheduledJobs'  | [pageSize: '20']                || 'pageSize must be a whole number from 1 to 100'
        'scheduledJobs'  | [pageSize: 20.5]                || 'pageSize must be a whole number from 1 to 100'
        'mcp'            | [pageSize: 20]                  || 'do not apply'
        'past'           | [limit: 'abc']                  || 'limit must be a whole number'
        'past'           | [limit: -1]                     || 'limit must be a whole number'
        'scheduledJobs'  | [pageSize: 4294967301L]         || 'pageSize must be a whole number from 1 to 100'
        'past'           | [since: '2026-02-30 10:00:00']  || 'no such date and time'
        'past'           | [since: '2026-13-01T00:00:00Z'] || 'no such date and time'
        'past'           | [since: '30']                   || "Cannot read since='30' as a time"
        'past'           | [until: 30]                     || "Cannot read until='30' as a time"
        'past'           | [level: 'warn', minLevel: 'info'] || 'level and minLevel are mutually exclusive: set only one'
        'mcp'            | [level: 'error', minLevel: 'warn'] || 'level and minLevel are mutually exclusive: set only one'
        'past'           | [minLevel: 'all']               || "minLevel must be one of trace, debug, info, warn, error (got 'all')"
        'mcp'            | [minLevel: 'fatal']             || "minLevel must be one of trace, debug, info, warn, error (got 'fatal')"
        'past'           | [summary: true, cursor: '5']    || 'summary returns counts, not pages: drop cursor'
        'mcp'            | [summary: true, cursor: '5']    || 'summary returns counts, not pages: drop cursor'
        'past'           | [fresh: true, cursor: '5']      || "fresh applies to the first page only: call with cursor '' (or none), then follow nextCursor without fresh"
        'scheduledJobs'  | [fresh: true, cursor: '100']    || "fresh applies to the first page only: call with cursor '' (or none), then follow nextCursor without fresh"
        'past'           | [summary: 'true']               || "summary must be true or false (got 'true')."
        'mcp'            | [summary: 'true']               || "summary must be true or false (got 'true')."
        'past'           | [fresh: 1]                      || "fresh must be true or false (got '1')."
        'devices'        | [fresh: 1]                      || "fresh must be true or false (got '1')."
        'devices'        | [minLevel: 'warn']              || "minLevel applies to past, mcp"
        'scheduledJobs'  | [summary: true]                 || "summary applies to past, mcp"
        'mcp'            | [fresh: true]                   || "fresh applies to past, devices, apps, scheduledJobs, runningJobs, hubActions"
        'cloudCalls'     | [fresh: true]                   || "Parameters fresh do not apply to log mode 'cloudCalls'"
    }

    @spock.lang.Unroll
    def "via dispatch: hub_get_logs refuses #args as a tool error before reading anything (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_get_logs', args)

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(says)
        hubGet.calls.empty

        where:
        [args, says, useGateways] << [[
            [[level: 'warn', minLevel: 'info'], 'level and minLevel are mutually exclusive'],
            [[mode: 'mcp', summary: true, cursor: '5'], 'summary returns counts, not pages: drop cursor'],
            [[mode: 'scheduledJobs', fresh: true, cursor: '100'], "then follow nextCursor without fresh"],
            [[mode: 'mcp', summary: 'true'], "summary must be true or false (got 'true')."],
            [[mode: 'hubEvents', minLevel: 'warn'], "Parameters minLevel do not apply to log mode 'hubEvents'"]
        ], [true, false]].combinations().collect { [it[0][0], it[0][1], it[1]] }
    }

    def "via dispatch: a hub_get_logs filter from an older catalog is refused, not ignored"() {
        when:
        script.executeTool('hub_get_logs', [mode: 'devices', type: 'app', includeCloudCalls: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Unknown hub_get_logs arguments: includeCloudCalls, type')
    }

    def "hub_list_device_events returns location events when deviceId is omitted (reads /logs/eventsJson)"() {
        given: '/logs/eventsJson stubbed with mode + HSM + hub-variable rows (real wire shape)'
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","unit":null,"descriptionText":"Mode changed to Night","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.073-0400"},
              {"name":"hsmStatus","value":"armedAway","unit":null,"descriptionText":"HSM armed away","isStateChange":true,"type":"API","date":"2026-06-02T20:18:00.000-0400"},
              {"name":"variable:guestCount","value":"3","unit":null,"descriptionText":"hub variable updated","isStateChange":true,"type":"HUB_VARIABLE_SET","date":"2026-06-02T20:17:00.000-0400"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 6, limit: 25])

        then: 'it reads the same endpoint the hub Logs page uses'
        hubGet.calls.any { it.path == '/logs/eventsJson' }

        and:
        result.source == 'location'
        !result.containsKey('device')
        !result.containsKey('deviceId')
        result.hoursBack == 6
        result.count == 3
        result.events*.name == ['mode', 'hsmStatus', 'variable:guestCount']
        result.events[0].value == 'Night'
        result.events[0].description == 'Mode changed to Night'
    }

    def "hub_list_device_events location mode merges the hub events newest first and tags each row's kind"() {
        given: 'a reboot the Logs page lists under Hub events, between two location events'
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"m1","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"},
              {"name":"mode","value":"Day","descriptionText":"m2","isStateChange":true,"type":"API","date":"2026-06-02T20:10:00.000-0400"}
            ]'''
        }
        hubGet.register('/hub/eventsJson') { params ->
            '[{"name":"lowMemory","value":"","descriptionText":"Hub memory is critically low, rebooting now","date":"2026-06-02T20:15:00.000-0400"}]'
        }

        when:
        def all = script.toolGetDeviceHistory([hoursBack: 168])
        def reboots = script.toolGetDeviceHistory([hoursBack: 168, attribute: 'lowMemory'])

        then:
        all.events*.name == ['mode', 'lowMemory', 'mode']
        all.events*.kind == ['location', 'hub', 'location']
        !all.containsKey('hubEventsError')
        reboots.count == 1
        reboots.events[0].description.contains('rebooting now')
    }

    def "hub_list_device_events location mode keeps the location events when the hub events read fails"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '[{"name":"mode","value":"Night","descriptionText":"m1","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"}]'
        }
        hubGet.register('/hub/eventsJson') { params -> throw new RuntimeException('hub events unavailable') }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 168])

        then:
        result.count == 1
        result.events[0].kind == 'location'
        result.hubEventsError.contains('hub events unavailable')
    }

    @spock.lang.Unroll
    def "hub_list_device_events location mode reports a hub events read that is #label"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '[{"name":"mode","value":"Night","descriptionText":"m1","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"}]'
        }
        hubGet.register('/hub/eventsJson') { params -> body }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 168])

        then:
        result.count == 1
        result.hubEventsError.contains(says)

        where:
        label            | body          || says
        'empty'          | ''            || 'empty response'
        'not an array'   | '{"a":1}'     || 'not a JSON array'
    }

    def "hub_list_device_events limit keeps the newest rows across both kinds and says it cut"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"m1","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"},
              {"name":"mode","value":"Day","descriptionText":"m2","isStateChange":true,"type":"API","date":"2026-06-02T20:10:00.000-0400"}
            ]'''
        }
        hubGet.register('/hub/eventsJson') { params ->
            '[{"name":"lowMemory","value":"","descriptionText":"low","date":"2026-06-02T20:15:00.000-0400"}]'
        }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 168, limit: 2])

        then:
        result.events*.description == ['m1', 'low']
        result.truncated == true
        result.matchedCount == 3
    }

    def "hub_list_device_events since drops hub events at or before the bookmark"() {
        given:
        hubGet.register('/logs/eventsJson') { params -> '[]' }
        hubGet.register('/hub/eventsJson') { params ->
            '''[
              {"name":"systemStart","value":"","descriptionText":"after","date":"2026-06-02T20:16:00.000-0400"},
              {"name":"lowMemory","value":"","descriptionText":"at","date":"2026-06-02T20:15:00.000-0400"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([since: '2026-06-02T20:15:00.000-0400'])

        then:
        result.events*.description == ['after']
        result.events[0].kind == 'hub'
        !result.containsKey('truncated')
    }

    def "hub_list_device_events applies attribute filter to location events"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"m1","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"},
              {"name":"hsmStatus","value":"armedAway","descriptionText":"h1","isStateChange":true,"type":"API","date":"2026-06-02T20:18:00.000-0400"},
              {"name":"mode","value":"Day","descriptionText":"m2","isStateChange":true,"type":"API","date":"2026-06-02T20:17:00.000-0400"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([attribute: 'mode'])

        then:
        result.source == 'location'
        result.attributeFilter == 'mode'
        result.count == 2
        result.events.every { it.name == 'mode' }
    }

    def "hub_list_device_events attribute variable:<name> returns only that hub variable's changes"() {
        given: 'another variable whose value is the text variable:Count, and a longer name sharing the prefix'
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"variable:Note","value":"variable:Count","descriptionText":"Note","isStateChange":true,"type":"API","date":"2026-06-02T20:19:00.000-0400"},
              {"name":"variable:Count","value":"5","descriptionText":"Count","isStateChange":true,"type":"API","date":"2026-06-02T20:18:00.000-0400"},
              {"name":"variable:Counter","value":"1","descriptionText":"Counter","isStateChange":true,"type":"API","date":"2026-06-02T20:17:30.000-0400"},
              {"name":"variable:Count","value":"2","descriptionText":"Count","isStateChange":true,"type":"API","date":"2026-06-02T20:17:00.000-0400"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([attribute: 'variable:Count'])
        def bare = script.toolGetDeviceHistory([attribute: 'Count'])

        then:
        result.source == 'location'
        result.events*.value == ['5', '2']
        result.events.every { it.name == 'variable:Count' }
        bare.count == 0
    }

    def "hub_list_device_events returns an error map when /logs/eventsJson fetch fails"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            throw new RuntimeException('location event store unavailable')
        }

        when:
        def result = script.toolGetDeviceHistory([:])

        then:
        result.success == false
        result.source == 'location'
        result.error.contains('failed')
        result.error.contains('location event store unavailable')
        result.note.contains('retry')
    }

    @Unroll
    def "hub_list_device_events validates supplied #idCase instead of reading location history"() {
        given:
        hubGet.register('/logs/eventsJson') { '[]' }

        when:
        script.toolGetDeviceHistory([deviceId: inputId, hoursBack: 1])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expectedError)
        hubGet.calls.empty

        where:
        idCase          | inputId | expectedError
        'integer zero'  | 0       | 'Device not found: 0'
        'string zero'   | '0'     | 'Device not found: 0'
        'empty string'  | ''      | 'deviceId must be a non-empty string or integral number'
        'blank string'  | ' '     | 'deviceId must be a non-empty string or integral number'
        'boolean false' | false   | 'deviceId must be a non-empty string or integral number'
    }

    @Unroll
    def "hub_list_device_events via dispatch preserves location history for #idCase deviceId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/eventsJson') { '[]' }

        when:
        def response = mcpDriver.callTool('hub_list_device_events', args)

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.source == 'location'
        inner.events == []
        hubGet.calls*.path == ['/logs/eventsJson', '/hub/eventsJson']

        where:
        useGateways | idCase    | args
        false       | 'omitted' | [hoursBack: 1]
        false       | 'null'    | [deviceId: null, hoursBack: 1]
        true        | 'omitted' | [hoursBack: 1]
        true        | 'null'    | [deviceId: null, hoursBack: 1]
    }

    def "hub_list_device_events location mode surfaces timeFilterUnparseable the same way"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"in window","isStateChange":true,"type":"API","date":"2009-02-13T22:00:00.000+0000"},
              {"name":"mode","value":"Day","descriptionText":"no date","isStateChange":true,"type":"API"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 6])

        then: 'the dateless row survives and is counted'
        result.count == 2
        result.timeFilterUnparseable == 1
    }

    def "hub_list_device_events location mode: since drops pre-bookmark rows and echoes the bookmark"() {
        given: 'no deviceId/appId -> location branch; one row after the bookmark, one before it'
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"after bookmark","isStateChange":true,"type":"API","date":"2009-02-13T22:30:00.000+0000"},
              {"name":"mode","value":"Day","descriptionText":"before bookmark","isStateChange":true,"type":"API","date":"2009-02-13T21:00:00.000+0000"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([since: '2009-02-13T22:00:00.000+0000'])

        then: 'location source; only the post-bookmark row survives'
        result.source == 'location'
        result.count == 1
        result.events*.description == ['after bookmark']

        and: 'the explicit window is reported (caller string echoed verbatim); no hoursBack as if it bounded the result'
        result.sinceMode == 'explicit'
        result.since == '2009-02-13T22:00:00.000+0000'
        !result.containsKey('hoursBack')
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
    }

    def "hub_list_device_events location mode without since reports sinceMode=relative and echoes hoursBack"() {
        given:
        hubGet.register('/logs/eventsJson') { params ->
            '[{"name":"mode","value":"Night","descriptionText":"in window","isStateChange":true,"type":"API","date":"2009-02-13T22:00:00.000+0000"}]'
        }

        when:
        def result = script.toolGetDeviceHistory([hoursBack: 6])

        then: 'the relative path is labelled and hoursBack is the bounding field; no spurious since'
        result.sinceMode == 'relative'
        result.hoursBack == 6
        !result.containsKey('since')
        result.sinceTimestamp == new Date(1234567890000L - (6 * 3600000L)).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
    }

    def "hub_list_device_events location mode: the bookmarked instant is EXCLUDED (strictly after)"() {
        given: 'one row exactly AT the bookmark, one strictly after it'
        hubGet.register('/logs/eventsJson') { params ->
            '''[
              {"name":"mode","value":"Night","descriptionText":"after bookmark","isStateChange":true,"type":"API","date":"2009-02-13T22:30:00.000+0000"},
              {"name":"mode","value":"Day","descriptionText":"at the bookmark","isStateChange":true,"type":"API","date":"2009-02-13T22:00:00.000+0000"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([since: '2009-02-13T22:00:00.000+0000'])

        then: 'the at-bookmark row is dropped; only the strictly-newer row survives'
        result.source == 'location'
        result.count == 1
        result.events*.description == ['after bookmark']
    }

    def "hub_list_device_events throws when device is not found"() {
        when:
        script.toolGetDeviceHistory([deviceId: '999'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Device not found')
    }

    @Unroll
    def "hub_list_device_events validates supplied #idCase before any read"() {
        given:
        when:
        script.toolGetDeviceHistory([deviceId: inputId, hoursBack: 1])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expectedError)
        hubGet.calls.empty

        where:
        idCase          | inputId | expectedError
        'integer zero'  | 0       | 'Device not found: 0'
        'string zero'   | '0'     | 'Device not found: 0'
        'empty string'  | ''      | 'deviceId must be a non-empty string or integral number'
        'blank string'  | ' '     | 'deviceId must be a non-empty string or integral number'
        'boolean false' | false   | 'deviceId must be a non-empty string or integral number'
    }

    @Unroll
    def "hub_list_device_events via dispatch rejects #idCase in history mode (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: inputId, hoursBack: 1])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Device not found: 0')
        hubGet.calls.empty

        where:
        useGateways | idCase         | inputId
        false       | 'integer zero' | 0
        false       | 'string zero'  | '0'
        true        | 'integer zero' | 0
        true        | 'string zero'  | '0'
    }

    @Unroll
    def "hub_list_device_events with bypass refuses #inputId at native metadata (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/device/fullJson/0') { '{"device":null}' }

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: inputId, hoursBack: 1])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error == 'Device metadata fetch failed (/device/fullJson/0)'
        hubGet.calls*.path == ['/device/fullJson/0']

        where:
        useGateways | inputId
        false       | 0
        false       | '0'
        true        | 0
        true        | '0'
    }

    // -------- toolGetDeviceHistory: per-app events (appId) --------
    // Pinned now() is 1234567890000L = 2009-02-13T23:31:30Z; in-window event
    // dates below are chosen relative to that.

    def "hub_list_device_events returns app events when appId is given (reads /installedapp/eventsJson)"() {
        given: '/installedapp/eventsJson stubbed with app-emitted rows (real wire shape: name/value/descriptionText/date) plus one row outside the 6h window'
        hubGet.register('/installedapp/eventsJson/974') { params ->
            '''[
              {"name":"pushed","value":"1","descriptionText":"Rule triggered","date":"2009-02-13T22:00:00.000+0000"},
              {"name":"switch","value":"on","descriptionText":"Rule turned on Kitchen","date":"2009-02-13T21:00:00.000+0000"},
              {"name":"switch","value":"off","descriptionText":"too old","date":"2009-02-10T00:00:00.000+0000"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([appId: 974, hoursBack: 6, limit: 25])

        then: 'it reads the per-app events endpoint'
        hubGet.calls.any { it.path == '/installedapp/eventsJson/974' }

        and: 'source/appId identify the mode; no device keys leak in'
        result.source == 'app'
        result.appId == 974
        !result.containsKey('device')
        !result.containsKey('deviceId')
        result.hoursBack == 6

        and: 'relative mode is labelled and does not echo a since'
        result.sinceMode == 'relative'
        !result.containsKey('since')

        and: 'rows are normalized to {name, value, description, date} and the out-of-window row is dropped'
        result.count == 2
        result.events*.name == ['pushed', 'switch']
        result.events[0].value == '1'
        result.events[0].description == 'Rule triggered'
        result.events[0].date == '2009-02-13T22:00:00.000+0000'
        result.events[0].keySet() == ['name', 'value', 'description', 'date'] as Set

        and: 'every date parsed, so the unparseable counter stays absent'
        !result.containsKey('timeFilterUnparseable')
    }

    def "hub_list_device_events app mode: rows with malformed or missing dates survive the window and are counted in timeFilterUnparseable"() {
        given: 'one in-window row, one garbage date, one missing date, one parseable out-of-window row'
        hubGet.register('/installedapp/eventsJson/974') { params ->
            '''[
              {"name":"pushed","value":"1","descriptionText":"in window","date":"2009-02-13T22:00:00.000+0000"},
              {"name":"pushed","value":"2","descriptionText":"garbage date","date":"not-a-date"},
              {"name":"pushed","value":"3","descriptionText":"missing date"},
              {"name":"pushed","value":"4","descriptionText":"too old","date":"2009-02-10T00:00:00.000+0000"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([appId: 974, hoursBack: 6])

        then: 'unparseable-date rows pass through the always-active window; only the parseable out-of-window row is dropped'
        result.count == 3
        result.events*.value == ['1', '2', '3']

        and: 'the silent escape is surfaced with the affected row count'
        result.timeFilterUnparseable == 2
    }

    def "hub_list_device_events applies attribute and limit filters to app events client-side"() {
        given: 'the endpoint takes no query params, so filtering must happen client-side; 5 switch rows exceed the limit of 3'
        hubGet.register('/installedapp/eventsJson/974') { params ->
            JsonOutput.toJson((1..10).collect { i ->
                [name: (i % 2 == 0 ? 'switch' : 'level'), value: "${i}".toString(),
                 descriptionText: "evt ${i}".toString(), date: '2009-02-13T22:00:00.000+0000']
            })
        }

        when:
        def result = script.toolGetDeviceHistory([appId: 974, attribute: 'switch', limit: 3])

        then: 'limit is enforced while collecting (before the response is built)'
        result.count == 3
        result.events.size() == 3
        result.events.every { it.name == 'switch' }
        result.attributeFilter == 'switch'
    }

    def "hub_list_device_events returns an error map when /installedapp/eventsJson fetch fails"() {
        given:
        hubGet.register('/installedapp/eventsJson/974') { params ->
            throw new RuntimeException('app event store unavailable')
        }

        when:
        def result = script.toolGetDeviceHistory([appId: 974])

        then:
        result.success == false
        result.source == 'app'
        result.appId == 974
        result.error.contains('failed')
        result.error.contains('app event store unavailable')
        result.note.contains('retry')
    }

    def "hub_list_device_events throws when appId is non-numeric (no HTTP call made)"() {
        // No endpoint registered: reaching HTTP would surface the unstubbed-path
        // error instead of the expected validation exception.
        when:
        script.toolGetDeviceHistory([appId: 'not-a-number'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('numeric')
    }

    @spock.lang.Unroll
    def "hub_list_device_events via dispatch returns app events for appId (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/installedapp/eventsJson/974') { params ->
            '[{"name":"pushed","value":"1","descriptionText":"Rule triggered","date":"2009-02-13T22:00:00.000+0000"}]'
        }

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [appId: 974])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.source == 'app'
        inner.appId == 974
        inner.count == 1
        inner.events[0].name == 'pushed'
        inner.events[0].description == 'Rule triggered'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_device_events via dispatch rejects deviceId+appId together with isError validation result (useGateways=#useGateways)"() {
        given: 'no endpoint registered and no device needed -- the exclusivity check fires before any routing'
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: '42', appId: 974])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('mutually exclusive')

        where:
        useGateways << [true, false]
    }

    def "hub_list_device_events returns events for a selected device"() {
        given: 'a selected device whose native event endpoint returns 2 events'
        def fixedDate = new Date(1234567880000L)
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', unit: null, descriptionText: 'turned on', date: fixedDate, isStateChange: true],
                [name: 'level', value: '75', unit: '%', descriptionText: 'dimmed', date: fixedDate, isStateChange: true]
            ]
        }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: '42', hoursBack: 12, limit: 50])

        then: 'the native endpoint is read and the response uses the hoursBack-derived window'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234567890000L - (12 * 3600000L)
        hubGet.calls.findAll { it.path == '/device/eventsJson/42' }.size() == 1

        and:
        result.deviceId == '42'
        result.device == 'Kitchen Light'
        result.hoursBack == 12
        result.count == 2
        result.events[0].name == 'switch'
        result.events[0].value == 'on'
        result.events[1].name == 'level'

        and: 'relative mode is labelled and does not echo a since'
        result.sinceMode == 'relative'
        !result.containsKey('since')
    }

    @spock.lang.Unroll
    def "hub_list_device_events via dispatch returns events for a selected device (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        def fixedDate = new Date(1234567880000L)
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', unit: null, descriptionText: 'turned on', date: fixedDate, isStateChange: true],
                [name: 'level', value: '75', unit: '%', descriptionText: 'dimmed', date: fixedDate, isStateChange: true]
            ]
        }
        settingsMap.selectedDevices = [device]

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: '42', hoursBack: 12, limit: 50])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.deviceId == '42'
        inner.device == 'Kitchen Light'
        inner.count == 2
        inner.events[0].name == 'switch'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_list_device_events via dispatch returns recent-N events when no window/filter is given (useGateways=#useGateways)"() {
        given: 'no hoursBack and no attribute -> executeTool routes deviceId to toolGetDeviceEvents (native recent-N history)'
        settingsMap.useGateways = useGateways
        def fixedDate = new Date(1234567880000L)
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on',  unit: null, descriptionText: 'turned on', date: fixedDate, isStateChange: true],
                [name: 'level',  value: '75',  unit: '%',  descriptionText: 'dimmed',    date: fixedDate, isStateChange: true]
            ]
        }
        settingsMap.selectedDevices = [device]

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: '42', limit: 5])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.device == 'Kitchen Light'
        inner.count == 2
        inner.events.size() == 2
        inner.events[0].name == 'switch'
        inner.events[0].value == 'on'
        inner.events[1].name == 'level'

        and: 'the recent-N path is NOT history mode -- no sinceMode/sinceTimestamp leak in'
        !inner.containsKey('sinceMode')
        !inner.containsKey('sinceTimestamp')

        where:
        useGateways << [true, false]
    }

    def "hub_list_device_events applies attribute filter"() {
        given:
        def fixedDate = new Date(1234567880000L)
        def device = new TestDevice(id: 42, name: 'Multi', label: 'Multi')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on',  date: fixedDate, isStateChange: true],
                [name: 'level',  value: '50',  date: fixedDate, isStateChange: true],
                [name: 'switch', value: 'off', date: fixedDate, isStateChange: true]
            ]
        }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: '42', attribute: 'switch'])

        then:
        result.count == 2
        result.events.every { it.name == 'switch' }
        result.attributeFilter == 'switch'
    }

    def "hub_list_device_events applies the limit after native time and attribute filtering"() {
        given:
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'level', value: '50', date: new Date(1234562500000L)],
                [name: 'switch', value: 'on', date: new Date(1234562490000L)],
                [name: 'switch', value: 'off', date: new Date(1234562480000L)],
                [name: 'switch', value: 'on', date: new Date(1234562470000L)],
                [name: 'switch', value: 'off', date: new Date(1234562300000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: '42', since: 1234562400000L, attribute: 'switch', limit: 2])

        then:
        result.count == 2
        result.events*.name == ['switch', 'switch']
        result.events*.value == ['on', 'off']
        result.events*.date == [1234562490000L, 1234562480000L].collect {
            new Date(it).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
        }
    }

    def "hub_list_device_events returns an error map when the native event endpoint throws"() {
        given:
        def device = new TestDevice(id: 42, name: 'Broken', label: 'Broken')
        nativeDeviceEvents(device) { ->
            throw new RuntimeException('event store unavailable; access_token=TRANSPORT_SECRET')
        }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: '42'])

        then: 'the native read failure is explicit, recoverable, and redacts transport details'
        result.success == false
        result.error.contains('Device event history fetch failed')
        result.note
        !JsonOutput.toJson(result).contains('TRANSPORT_SECRET')
        result.deviceId == '42'
    }

    // -------- toolGetDeviceHistory: since (absolute bookmark) --------
    // Pinned now() is 1234567890000L = 2009-02-13T23:31:30Z. A `since` of
    // 2009-02-13T22:00:00.000+0000 is ~1.5h in the past; rows are placed on
    // either side of it to prove the filter.

    def "hub_list_device_events device mode: since drives the window, sinceMode=explicit, hoursBack omitted"() {
        given: 'a selected device; verify the native history window'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [[name: 'switch', value: 'on', date: new Date(1234567880000L), isStateChange: true]]
        }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '2009-02-13T22:00:00.000+0000'])

        then: 'the history window starts at the explicit since'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", '2009-02-13T22:00:00.000+0000').time

        and: 'the response echoes the caller string verbatim and omits hoursBack'
        result.sinceMode == 'explicit'
        result.since == '2009-02-13T22:00:00.000+0000'
        !result.containsKey('hoursBack')
        // sinceTimestamp is the canonical-formatted window start; assert the INSTANT
        // (its TZ rendering follows the JVM-local zone, so a string match is fragile).
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
        result.count == 1
    }

    def "hub_list_device_events: since takes precedence over hoursBack when both are given"() {
        given:
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'both since and a relative hoursBack are supplied'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '2009-02-13T22:00:00.000+0000', hoursBack: 6])

        then: 'the absolute since wins -- the window start is the since, not now()-6h'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", '2009-02-13T22:00:00.000+0000').time
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time != 1234567890000L - (6 * 3600000L)
        result.events*.value == ['on']
        result.sinceMode == 'explicit'
        !result.containsKey('hoursBack')
    }

    def "hub_list_device_events app mode: since drops pre-bookmark rows and echoes the bookmark"() {
        given: 'one row after the bookmark, one before it'
        hubGet.register('/installedapp/eventsJson/974') { params ->
            '''[
              {"name":"switch","value":"on","descriptionText":"after bookmark","date":"2009-02-13T22:30:00.000+0000"},
              {"name":"switch","value":"off","descriptionText":"before bookmark","date":"2009-02-13T21:00:00.000+0000"}
            ]'''
        }

        when:
        def result = script.toolGetDeviceHistory([appId: 974, since: '2009-02-13T22:00:00.000+0000'])

        then: 'only the post-bookmark row survives'
        result.count == 1
        result.events*.description == ['after bookmark']

        and: 'the explicit window is reported (caller string echoed verbatim); no hoursBack as if it bounded the result'
        result.sinceMode == 'explicit'
        result.since == '2009-02-13T22:00:00.000+0000'
        !result.containsKey('hoursBack')
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
    }

    def "hub_list_device_events: a future since yields an empty list, not an error"() {
        given: 'native events include an existing row before the future window'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562400000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: '2030 is well past the pinned now() of 2009'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '2030-01-01T00:00:00.000+0000'])

        then: 'a valid empty result, not a thrown error'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time > 1234567890000L
        result.count == 0
        result.events == []
        result.sinceMode == 'explicit'
    }

    def "hub_list_device_events: since as epoch milliseconds parses"() {
        given:
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562400000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'since is an epoch-ms integer (2009-02-13T22:00:00Z)'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: 1234562400000L])

        then: 'it parses to the same instant and drives an explicit window'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
        result.events*.value == ['on']
        result.sinceMode == 'explicit'
        result.since == new Date(1234562400000L).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
    }

    @spock.lang.Unroll
    def "hub_list_device_events: schema and handler accept #declaredType deviceId"() {
        given:
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { -> [[name: 'switch', value: 'on', date: new Date(1234562460000L)]] }
        settingsMap.selectedDevices = [device]

        when:
        def result = script.toolGetDeviceHistory([deviceId: inputId, since: 1234562400000L])

        then:
        result.deviceId == '42'
        result.events*.value == ['on']
        script.getAllToolDefinitions().find { it.name == 'hub_list_device_events' }.inputSchema.properties.deviceId.type.contains(declaredType)

        where:
        inputId | declaredType
        42      | 'integer'
        '42'    | 'string'
    }

    def "hub_list_device_events: a fractional deviceId is refused"() {
        when:
        script.toolGetDeviceHistory([deviceId: 42.5])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('deviceId must be a non-empty string or integral number')
    }

    def "hub_list_device_events: a returned date round-trips as since"() {
        given: 'capture an emitted date, then feed it straight back as since'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        def emittedDate = new Date(1234567880000L)
        nativeDeviceEvents(device) { ->
            [[name: 'switch', value: 'on', date: emittedDate, isStateChange: true]]
        }
        settingsMap.selectedDevices = [device]
        def first = script.toolGetDeviceHistory([deviceId: '42', hoursBack: 1])
        def bookmark = first.events[0].date

        when: 'the emitted ISO date is passed back verbatim as since'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: bookmark])

        then: 'it parses cleanly (no exception) to the original instant'
        bookmark == emittedDate.format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == emittedDate.time
        result.sinceMode == 'explicit'
        result.count == 0
        result.events == []
    }

    def "hub_list_device_events: a trailing-Z since is parsed as UTC, not hub-local"() {
        given: 'capture the sinceDate; Z means Zulu/UTC regardless of the JVM default zone'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562400000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'a Zulu bookmark (literal Z) is supplied'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '2009-02-13T22:00:00.000Z'])

        then: 'it resolves to the UTC instant (22:00Z == epoch 1234562400000), not 22:00 hub-local'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
        result.events*.value == ['on']
        result.sinceMode == 'explicit'
        // echoed verbatim (a real ISO string, not epoch digits)
        result.since == '2009-02-13T22:00:00.000Z'
    }

    def "hub_list_device_events: a millis-less ISO since (no .SSS) parses via the fallback format"() {
        given: 'exercises the second probe format -- yyyy-MM-dd\'T\'HH:mm:ssZ -- which has no other spec'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562400000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'since omits the milliseconds'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '2009-02-13T22:00:00+0000'])

        then: 'it resolves to the same instant as the with-millis form (22:00:00Z == epoch 1234562400000)'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
        result.events*.value == ['on']
        result.sinceMode == 'explicit'
        result.since == '2009-02-13T22:00:00+0000'
    }

    def "hub_list_device_events: an epoch since passed as a digit STRING echoes canonical ISO (parity with the Number form)"() {
        given:
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on', date: new Date(1234562460000L)],
                [name: 'switch', value: 'off', date: new Date(1234562400000L)],
                [name: 'switch', value: 'off', date: new Date(1234562340000L)]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'since is the epoch-ms as a String'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: '1234562400000'])

        then: 'it parses to the same instant and the echo is canonical ISO, not the raw digits'
        Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", result.sinceTimestamp).time == 1234562400000L
        result.events*.value == ['on']
        result.sinceMode == 'explicit'
        result.since == new Date(1234562400000L).format("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
        result.since != '1234562400000'
    }

    def "hub_list_device_events app mode: the bookmarked instant is EXCLUDED (strictly after, not at-or-after)"() {
        given: 'one row exactly AT the bookmark, one strictly after it'
        hubGet.register('/installedapp/eventsJson/974') { params ->
            '''[
              {"name":"switch","value":"on","descriptionText":"after bookmark","date":"2009-02-13T22:30:00.000+0000"},
              {"name":"switch","value":"off","descriptionText":"at the bookmark","date":"2009-02-13T22:00:00.000+0000"}
            ]'''
        }

        when: 'since equals the second row\'s timestamp'
        def result = script.toolGetDeviceHistory([appId: 974, since: '2009-02-13T22:00:00.000+0000'])

        then: 'the at-bookmark row is dropped (re-passing a returned date must not replay it); only the strictly-newer row survives'
        result.count == 1
        result.events*.description == ['after bookmark']
    }

    def "hub_list_device_events device mode: the bookmarked instant is EXCLUDED (strictly after)"() {
        given: 'the native endpoint returns a row AT the bookmark and one after it; the filter must drop the at-bookmark row'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [
                [name: 'switch', value: 'on',  unit: null, descriptionText: 'after bookmark', date: new Date(1234562460000L), isStateChange: true],
                [name: 'switch', value: 'off', unit: null, descriptionText: 'at the bookmark', date: new Date(1234562400000L), isStateChange: true]
            ]
        }
        settingsMap.selectedDevices = [device]

        when: 'since == the at-bookmark row instant (1234562400000)'
        def result = script.toolGetDeviceHistory([deviceId: '42', since: 1234562400000L])

        then: 'only the strictly-after row survives the native history filter'
        result.count == 1
        result.events*.description == ['after bookmark']
    }

    @spock.lang.Unroll
    def "hub_list_device_events: an unparseable since (#desc) throws isError validation result-style IllegalArgumentException"() {
        given: 'a selected device so routing reaches the since parse before any HTTP'
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        settingsMap.selectedDevices = [device]

        when:
        script.toolGetDeviceHistory([deviceId: '42', since: badSince])

        then: 'the clean caller-error path -- never a StringIndexOutOfBounds from stripping the trailing Z off a 1-char input'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('since is not a valid timestamp')
        ex.message.contains('epoch milliseconds')

        where:
        desc            | badSince
        'plain garbage' | 'not-a-timestamp'
        'bare Z'        | 'Z'   // 1-char Z-strip: old s[0..-2] threw StringIndexOutOfBounds; substring yields a clean caller error
    }

    @spock.lang.Unroll
    def "hub_list_device_events via dispatch routes since to history mode (useGateways=#useGateways)"() {
        given: 'since alone (no hoursBack/attribute) must NOT take the recent-N path'
        settingsMap.useGateways = useGateways
        def device = new TestDevice(id: 42, name: 'Kitchen Light', label: 'Kitchen Light')
        nativeDeviceEvents(device) { ->
            [[name: 'switch', value: 'on', date: new Date(1234567880000L), isStateChange: true]]
        }
        settingsMap.selectedDevices = [device]

        when:
        def response = mcpDriver.callTool('hub_list_device_events', [deviceId: '42', since: '2009-02-13T22:00:00.000+0000'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.source == 'device'
        inner.sinceMode == 'explicit'
        inner.since == '2009-02-13T22:00:00.000+0000'

        where:
        useGateways << [true, false]
    }

    // -------- hub_get_logs: device/app stats --------

    private String logsJsonStats(Map extra = [:]) {
        JsonOutput.toJson([
            uptime: '5d 2h', devicesUptime: '5d 2h', totalDevicesRuntime: '0m 9s', devicePct: '0.1%',
            appsUptime: '5d 2h', totalAppsRuntime: '3m 44s', appPct: '0.1%',
            deviceStats: [
                [id: 1, name: 'SlowDevice', pct: 15.0, count: 100, total: 500, average: 5.0, stateSize: 1000, largeState: true,
                 formattedPct: '15.0', formattedCount: '100', customAttributes: [eventsCount: 8, statesCount: 9]],
                [id: 2, name: 'FastDevice', pct: 2.0, count: 900, total: 10, average: 0.1, stateSize: 100, largeState: false,
                 formattedPct: '2.0', formattedCount: '900']
            ],
            appStats: [[id: 99, name: 'MyApp', pct: 5.0, count: 10, total: 200, stateSize: 50, formattedPct: '5.0']],
            jobs: [], runningJobs: [], hubCommands: []
        ] + extra)
    }

    def "hub_get_logs devices returns the native stat rows by % busy with the page summary"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonStats() }

        when:
        def result = script.toolGetHubLogs([mode: 'devices'])

        then: 'native rows, highest pct first; the formatted display copies are dropped'
        result.mode == 'devices'
        result.entries*.name == ['SlowDevice', 'FastDevice']
        result.entries[0] == [id: 1, name: 'SlowDevice', pct: 15.0, count: 100, total: 500, average: 5.0, stateSize: 1000,
                              largeState: true, customAttributes: [eventsCount: 8, statesCount: 9]]
        result.summary == [devicesUptime: '5d 2h', totalDevicesRuntime: '0m 9s', devicePct: '0.1%']
        result.uptime == '5d 2h'
        result.total == 2
    }

    @Unroll
    def "hub_get_logs devices via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/json') { params -> logsJsonStats() }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'devices', sortBy: 'count'])

        then:
        !response.result.isError
        mcpDriver.parseInner(response).entries*.name == ['FastDevice', 'SlowDevice']

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_get_logs devices sortBy=#sortBy"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonStats() }

        expect:
        script.toolGetHubLogs([mode: 'devices', sortBy: sortBy]).entries*.id == ids

        where:
        sortBy      || ids
        'pct'       || [1, 2]
        'count'     || [2, 1]
        'total'     || [1, 2]
        'stateSize' || [1, 2]
        'name'      || [2, 1]
    }

    def "hub_get_logs apps returns only app rows with the apps summary"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonStats() }

        when:
        def result = script.toolGetHubLogs([mode: 'apps'])

        then:
        result.entries*.name == ['MyApp']
        result.summary == [appsUptime: '5d 2h', totalAppsRuntime: '3m 44s', appPct: '0.1%']
    }

    def "hub_get_logs stats limit defaults to 20, 0 returns every row, and an id keeps one row"() {
        given:
        def many = (1..25).collect { [id: it, name: "D${it}".toString(), pct: it as double] }
        hubGet.register('/logs/json') { params -> logsJsonStats(deviceStats: many) }

        when:
        def byDefault = script.toolGetHubLogs([mode: 'devices'])
        def all = script.toolGetHubLogs([mode: 'devices', limit: 0])
        def one = script.toolGetHubLogs([mode: 'devices', deviceId: '7'])
        def app = script.toolGetHubLogs([mode: 'apps', appId: '99'])

        then:
        byDefault.count == 20
        byDefault.matched == 25
        byDefault.entries[0].id == 25
        all.count == 25
        one.entries*.id == [7]
        app.entries*.name == ['MyApp']
    }

    def "hub_get_logs is blocked by the central Read master gate"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool("hub_get_logs", [mode: 'scheduledJobs'])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("Read tools are disabled")
    }

    // -------- hub_get_logs: scheduled jobs, running jobs, hub actions --------

    private static final String NO_JOBS = JsonOutput.toJson([uptime: '1d', jobs: [], runningJobs: [], hubCommands: []])

    private String logsJsonWithJobs(int jobCount) {
        JsonOutput.toJson([
            uptime: '1d',
            jobs: (1..jobCount).collect {
                [id: "app${it}Recur.run".toString(), name: "Job${it}".toString(), link: "/installedapp/configure/${it}".toString(),
                 recurring: true, methodName: 'run', nextRun: '2026-04-21 02:00:00 EDT', nextRunDt: '2026-04-21T06:00:00+0000']
            },
            runningJobs: [[name: 'HubCheck', link: '/device/edit/900', methodName: 'checkHealth', runningFor: '2s']],
            hubCommands: [[type: 'dev', id: 900, name: 'Porch', link: '/device/edit/900']]
        ])
    }

    def "hub_get_logs scheduledJobs keeps the native link and nextRunDt and adds the owner from the link"() {
        given: 'one app job, one device job, one system job (empty link), as the Logs page reports them'
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: [
                [id: 'app2Recur.checkForUpdate', name: 'MCP', link: '/installedapp/configure/2', recurring: true,
                 methodName: 'checkForUpdate', nextRun: '2026-10-23 03:00:00 EDT', nextRunDt: '2026-10-23T07:00:00+0000'],
                [id: 'dev54Recur.deviceHealthCheck', name: 'Sensor', link: '/device/edit/54', recurring: true,
                 methodName: 'deviceHealthCheck', nextRun: '2026-10-22 22:46:54 EDT', nextRunDt: '2026-10-23T02:46:54+0000'],
                [id: 'system.sunJob', name: 'sunJob', link: '', recurring: false, methodName: null,
                 nextRun: '2026-10-22 23:00:00 EDT', nextRunDt: '2026-10-23T03:00:00+0000']
            ]])
        }

        when:
        def result = script.toolGetHubLogs([mode: 'scheduledJobs'])

        then:
        result.entries[0] == [id: 'app2Recur.checkForUpdate', name: 'MCP', link: '/installedapp/configure/2', recurring: true,
                              methodName: 'checkForUpdate', nextRun: '2026-10-23 03:00:00 EDT', nextRunDt: '2026-10-23T07:00:00+0000',
                              owner: [type: 'app', id: 2]]
        result.entries[1].owner == [type: 'device', id: 54]
        !result.entries[2].containsKey('owner')
        result.entries[2].link == ''
        result.uptime == '1d'
    }

    def "hub_get_logs job modes filter by owner and search name and methodName"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(3) }

        when:
        def byApp = script.toolGetHubLogs([mode: 'scheduledJobs', appId: '2'])
        def byMethod = script.toolGetHubLogs([mode: 'scheduledJobs', pattern: '^run$'])
        def running = script.toolGetHubLogs([mode: 'runningJobs', deviceId: '900'])
        def actions = script.toolGetHubLogs([mode: 'hubActions'])
        def wrongKind = script.toolGetHubLogs([mode: 'runningJobs', appId: '900'])

        then:
        byApp.entries*.id == ['app2Recur.run']
        byMethod.count == 3
        running.entries == [[name: 'HubCheck', link: '/device/edit/900', methodName: 'checkHealth', runningFor: '2s',
                             owner: [type: 'device', id: 900]]]
        actions.entries == [[type: 'dev', id: 900, name: 'Porch', link: '/device/edit/900', owner: [type: 'device', id: 900]]]
        wrongKind.count == 0
    }

    @Unroll
    def "hub_get_logs scheduledJobs via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(1) }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs'])

        then:
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.entries[0].owner == [type: 'app', id: 1]
        inner.uptime == '1d'

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs scheduledJobs cursor pages 100 at a time"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(150) }

        when:
        def full = script.toolGetHubLogs([mode: 'scheduledJobs'])
        def first = script.toolGetHubLogs([mode: 'scheduledJobs', cursor: ''])
        def second = script.toolGetHubLogs([mode: 'scheduledJobs', cursor: first.nextCursor])

        then:
        full.count == 150
        !full.containsKey('nextCursor')
        first.count == 100
        first.entries*.name == (1..100).collect { "Job${it}".toString() }
        first.nextCursor ==~ /100@\d+/
        second.count == 50
        second.entries*.name == (101..150).collect { "Job${it}".toString() }
        !second.containsKey('nextCursor')
    }

    // -------- /logs/json snapshot --------

    def "every Logs-page mode shares one /logs/json fetch inside the snapshot TTL and refetches after it"() {
        given:
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(2) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })

        when:
        def jobs = script.toolGetHubLogs([mode: 'scheduledJobs'])
        def stats = script.toolGetHubLogs([mode: 'apps'])
        def running = script.toolGetHubLogs([mode: 'runningJobs'])
        def paged = script.toolGetHubLogs([mode: 'scheduledJobs', cursor: ''])

        then: 'one inline fetch served all four; no worker on an unbudgeted LAN request'
        fetches.get() == 1
        jobs.count == 2
        jobs.snapshot.background == false
        jobs.snapshot.budgeted == false
        jobs.snapshot.ageMs == 0L
        stats.snapshot.fetchedAt == jobs.snapshot.fetchedAt
        stats.entries == []
        running.count == 1
        paged.count == 2
        runInMillisCalls.isEmpty()

        when: 'the TTL passes'
        virtualNow.addAndGet(script._logsJsonSnapshotTtlMs() as Long)
        script.toolGetHubLogs([mode: 'hubActions'])

        then:
        fetches.get() == 2
    }

    def "fresh uses a /logs/json snapshot only while it is at most 5 s old, refetching inline when unbudgeted"() {
        given:
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(fetches.get()) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })

        when:
        def cached = script.toolGetHubLogs([mode: 'scheduledJobs'])
        virtualNow.addAndGet(4999L)
        def young = script.toolGetHubLogs([mode: 'scheduledJobs', fresh: true])
        virtualNow.addAndGet(1L)
        def refetched = script.toolGetHubLogs([mode: 'scheduledJobs', fresh: true])
        def after = script.toolGetHubLogs([mode: 'apps'])

        then: 'a 4.999 s old snapshot serves fresh; at 5 s fresh fetches again, and plain reads share the new one'
        cached.count == 1
        young.count == 1
        young.snapshot.ageMs == 4999L
        refetched.count == 2
        refetched.snapshot.ageMs == 0L
        fetches.get() == 2
        after.snapshot.fetchedAt == refetched.snapshot.fetchedAt
        runInMillisCalls.isEmpty()
    }

    @spock.lang.Unroll
    def "a relay-bound fresh read past 5 s schedules the background fetch, and its repeat waits on that fetch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(fetches.get()) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs'])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        virtualNow.addAndGet(5000L)

        when: 'inside the 30 s TTL a plain read is served from the cache, a fresh one is not'
        def cached = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs']))
        def pending = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs', fresh: true]))
        def repeat = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs', fresh: true]))

        then: 'one new fetch, which the repeat waits on'
        cached.count == 1
        pending.status == 'in_progress'
        repeat.status == 'in_progress'
        runInMillisCalls.size() == 2

        when: 'it lands'
        script.runLogsJsonFetch(runInMillisCalls[1][2].data as Map)
        def served = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs', fresh: true]))

        then:
        served.count == 2
        served.snapshot.ageMs < 5000L
        fetches.get() == 2
        runInMillisCalls.size() == 2

        where:
        useGateways << [true, false]
    }

    def "a relay-bound legacy hub_get_logs job read schedules the background fetch, answers in_progress, then serves the landed snapshot"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(3) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        def waitedMs = new java.util.concurrent.atomic.AtomicLong(0L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> waitedMs.addAndGet(ms); virtualNow.addAndGet(ms) })

        when: 'the legacy dispatch path runs the read'
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs'])
        def inner = mcpDriver.parseInner(response)

        then: 'nothing was fetched on the request thread; one worker was scheduled; the call waited out its observe window'
        response.error == null
        !response.result.isError
        inner.status == 'in_progress'
        inner.tool == 'hub_get_logs'
        inner.retryable == true
        fetches.get() == 0
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runLogsJsonFetch']
        runInMillisCalls[0][2].overwrite == false
        waitedMs.get() == 4500L   // 6000 ms budget - 1500 ms headroom, capped at 4500 over the cloud

        when: 'another mode arrives while the worker is still queued'
        def again = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'devices']))

        then: 'no second worker'
        again.status == 'in_progress'
        runInMillisCalls.size() == 1

        when: 'Hubitat runs the worker and the client repeats the identical call'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def served = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs']))

        then:
        fetches.get() == 1
        served.count == 3
        served.snapshot.background == true
        served.snapshot.budgeted == true
        served.uptime == '1d'
        runInMillisCalls.size() == 1
    }

    def "a relay-bound hub_get_logs list of modes answers in_progress without reading the inline tabs, then serves every tab"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(3) }
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when:
        def first = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: ['scheduledJobs', 'locationEvents']]))

        then: 'the Logs page fetch is scheduled and the inline tab waits for the repeat'
        first.status == 'in_progress'
        first.tool == 'hub_get_logs'
        runInMillisCalls.size() == 1
        hubGet.calls.findAll { it.path == '/logs/eventsJson' }.empty

        when:
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def served = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: ['scheduledJobs', 'locationEvents']]))

        then:
        fetches.get() == 1
        served.modes.scheduledJobs.count == 3
        served.modes.locationEvents.count == 3
    }

    def "an inline tab listed before a tab that goes pending is not read on the pending leg, and keeps its place in the answer"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(3) }
        hubGet.register('/logs/eventsJson') { params -> LOCATION_ROWS }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when:
        def first = script.toolGetHubLogs([mode: ['locationEvents', 'scheduledJobs'], __reqT0: virtualNow.get()])

        then:
        first.status == 'in_progress'
        hubGet.calls.findAll { it.path == '/logs/eventsJson' }.empty

        when:
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def served = script.toolGetHubLogs([mode: ['locationEvents', 'scheduledJobs'], __reqT0: virtualNow.get()])

        then:
        hubGet.calls.findAll { it.path == '/logs/eventsJson' }.size() == 1
        served.modes.keySet() as List == ['locationEvents', 'scheduledJobs']
        served.modes.locationEvents.count == 3
        served.modes.scheduledJobs.count == 3
    }

    def "a non-object hub actions row fails the Logs page read instead of being counted and dropped"() {
        given:
        hubGet.register('/logs/json') { params -> JsonOutput.toJson([uptime: '1d', jobs: [], runningJobs: [], hubCommands: ['Porch']]) }

        when:
        def result = script.toolGetHubLogs([mode: 'hubActions'])

        then:
        result.isError == true
        result.error.contains("'hubCommands' contains a non-object entry")
    }

    @Unroll
    def "a LAN request with lanBudgetMs=#lanBudget uses the background fetch and waits #expectedWait"() {
        given: 'budget - 1500 below the 6000 LAN cap (distinct from the 4500 cloud cap), the cap above it'
        settingsMap.lanBudgetMs = lanBudget
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(2) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        def waitedMs = new java.util.concurrent.atomic.AtomicLong(0L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> waitedMs.addAndGet(ms); virtualNow.addAndGet(ms) })

        when:
        def first = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def second = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then:
        script._isCloudRequest() == false
        script._mrtrReadContinuationActive() == true
        first.status == 'in_progress'
        waitedMs.get() == expectedWait
        runInMillisCalls.size() == 1
        fetches.get() == 1
        second.count == 2

        where:
        lanBudget | expectedWait
        6000      | 4500L
        7499      | 5999L
        10000     | 6000L
    }

    def "a failed background /logs/json fetch is reported as an error result with a retry already scheduled"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def attempts = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params ->
            if (attempts.incrementAndGet() == 1) throw new RuntimeException('logs page timed out')
            logsJsonWithJobs(1)
        }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when: 'the first call schedules the worker, which fails; the repeat observes the failure'
        def first = script.toolGetHubLogs([mode: 'devices', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def second = script.toolGetHubLogs([mode: 'devices', __reqT0: virtualNow.get()])

        then: 'the runtime-error contract, not another in_progress, and a replacement worker is queued'
        first.status == 'in_progress'
        second.success == false
        second.isError == true
        second.error == "hub_get_logs could not read the hub's Logs page: logs page timed out"
        second.note.contains('Repeat the identical call once')
        runInMillisCalls.size() == 2

        when: 'a second caller arrives before the retry lands'
        def third = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then: 'it sees the same failure (not a silent in_progress) and does not stack a third worker'
        third.isError == true
        third.error.contains('logs page timed out')
        runInMillisCalls.size() == 2

        when: 'the retry worker succeeds'
        script.runLogsJsonFetch(runInMillisCalls[1][2].data as Map)
        def fourth = script.toolGetHubLogs([mode: 'devices', __reqT0: virtualNow.get()])

        then: 'the failure is cleared by the successful publish'
        attempts.get() == 2
        fourth.uptime == '1d'
        fourth.isError == null
    }

    def "a fetch that fails while the request waits queues the retry its note promises"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def attempts = 0
        hubGet.register('/logs/json') { params ->
            if (++attempts == 1) throw new RuntimeException('logs page timed out')
            logsJsonWithJobs(1)
        }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            virtualNow.addAndGet(ms)
            if (attempts == 0) script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        })

        when:
        def failed = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then:
        failed.isError == true
        failed.note.contains('a fresh fetch is already scheduled')
        runInMillisCalls.size() == 2

        when:
        script.runLogsJsonFetch(runInMillisCalls[1][2].data as Map)
        def repeat = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then:
        repeat.count == 1
    }

    def "a worker failure with no exception message still reports a failure, naming the exception class"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> throw new IllegalStateException() }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when:
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def result = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then:
        result.isError == true
        result.error.contains('IllegalStateException while fetching /logs/json')
    }

    def "a fetch failure reaches the legacy dispatch envelope as isError"() {
        given:
        hubGet.register('/logs/json') { params -> throw new RuntimeException('boom') }

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'scheduledJobs'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('boom')
    }

    def "an unexpected /logs/json shape is an error, not an empty hub"() {
        given:
        hubGet.register('/logs/json') { params -> JsonOutput.toJson(body) }

        when:
        def result = script.toolGetHubLogs([mode: 'scheduledJobs'])

        then:
        result.isError == true
        result.error.contains(expected)

        where:
        body                                               | expected
        [error: 'login required']                          | 'no jobs or stats tables'
        [uptime: '1d', jobs: 'nope']                       | "'jobs' is not an array"
        [uptime: '1d', jobs: [[id: 1], 'stray-string']]    | "'jobs' contains a non-object entry"
    }

    def "the snapshot keeps the page's tables and summary fields, without display copies or other top-level keys"() {
        given:
        hubGet.register('/logs/json') { params ->
            logsJsonStats(unusedTopLevel: 'SENTINEL-TOP', maxEvents: 11,
                          deviceStats: [[id: 1, name: 'D', pct: 3.5, formattedPct: 'SENTINEL-FORMATTED', junk: 'native-kept']])
        }

        when:
        script.toolGetHubLogs([mode: 'devices'])
        def cached = (scriptStaticField('LOGS_JSON_SNAPSHOT') as Map).snapshot as Map
        def json = JsonOutput.toJson(cached)

        then:
        cached.deviceStats == [[id: 1, name: 'D', pct: 3.5, junk: 'native-kept']]
        !json.contains('SENTINEL')
        !cached.containsKey('maxEvents')
        cached.keySet().containsAll(['uptime', 'devicesUptime', 'appsUptime', 'jobs', 'runningJobs', 'hubCommands'])
    }

    def "sorting a stats read never mutates the shared cached list"() {
        given:
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', appStats: [], jobs: [],
                deviceStats: [[id: 1, name: 'B', count: 1, pct: 9.0], [id: 2, name: 'A', count: 5, pct: 1.0]]])
        }

        when:
        def byPct = script.toolGetHubLogs([mode: 'devices'])
        def byName = script.toolGetHubLogs([mode: 'devices', sortBy: 'name'])
        def byCount = script.toolGetHubLogs([mode: 'devices', sortBy: 'count'])
        def cached = ((scriptStaticField('LOGS_JSON_SNAPSHOT') as Map).snapshot as Map).deviceStats as List

        then:
        byPct.entries*.id == [1, 2]
        byName.entries*.id == [2, 1]
        byCount.entries*.id == [2, 1]
        cached*.id == [1, 2]
    }

    // -------- hub_delete_logs: scheduled jobs --------

    def "hub_delete_logs deletes one scheduled job through the Logs page's own request and drops the cached page"() {
        given:
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(1) }
        def sent = []
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> sent << params; 'done' }
        script.toolGetHubLogs([mode: 'scheduledJobs'])

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app40Recur.5updateData', confirm: true])

        then:
        sent == [[id: 'app40Recur.5updateData']]
        result.success == true
        result.jobId == 'app40Recur.5updateData'
        result.owner == [type: 'app', id: 40]
        result.note.contains('Only this scheduled run is gone')
        !(scriptStaticField('LOGS_JSON_SNAPSHOT') as Map).containsKey('snapshot')
    }

    @Unroll
    def "hub_delete_logs refuses #label before sending anything"() {
        when:
        script.toolDeleteLogs(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(says)
        hubGet.calls.empty

        where:
        label                | args                                                                || says
        'no mode'            | [jobId: 'app1Once.run', confirm: true]                              || "mode must be 'mcp'"
        'no jobId'           | [mode: 'scheduledJobs', confirm: true]                              || 'jobId is required'
        'a non-string jobId' | [mode: 'scheduledJobs', jobId: 5, confirm: true]                    || 'jobId must be a string'
        'a malformed jobId'  | [mode: 'scheduledJobs', jobId: 'nodot', confirm: true]              || 'is not a scheduled-job id'
        'a system job'       | [mode: 'scheduledJobs', jobId: 'system.sunJob', confirm: true]      || 'System jobs cannot be deleted'
        'no confirm'         | [mode: 'scheduledJobs', jobId: 'app12Once.run']                     || 'needs confirm=true'
        'jobId on mcp'       | [mode: 'mcp', jobId: 'app1Once.run']                                || "Only mode='scheduledJobs' takes jobId"
        'confirm on mcp'     | [mode: 'mcp', confirm: true]                                        || "confirm does not apply to mode='mcp'"
        'past without confirm' | [mode: 'past']                                                    || "mode='past' needs confirm=true"
        'past with confirm=false' | [mode: 'past', confirm: false]                                 || 'hub_reboot(confirm=true, purgeLogs=true) clears them and keeps logging'
        'jobId on past'      | [mode: 'past', jobId: 'app1Once.run', confirm: true]                || "Only mode='scheduledJobs' takes jobId"
        'appId on past'      | [mode: 'past', appId: '5', confirm: true]                           || "Only mode='scheduledJobs' takes appId"
        'deviceId on device stats' | [mode: 'deviceRuntimeStats', deviceId: 5, confirm: true]      || "Only mode='scheduledJobs' takes deviceId"
        'device stats without confirm' | [mode: 'deviceRuntimeStats']                              || "mode='deviceRuntimeStats' needs confirm=true"
        'appId on app stats' | [mode: 'appRuntimeStats', appId: 5, confirm: true]                  || "Only mode='scheduledJobs' takes appId"
        'appId and jobId'    | [mode: 'scheduledJobs', jobId: 'app5Once.run', appId: 5, confirm: true] || 'Pass one of jobId, appId or deviceId, not jobId and appId'
        'appId and deviceId' | [mode: 'scheduledJobs', appId: '5', deviceId: '6', confirm: true]   || 'not appId and deviceId'
        'appId 0'            | [mode: 'scheduledJobs', appId: 0, confirm: true]                    || 'appId must be a positive whole number'
        'a negative appId'   | [mode: 'scheduledJobs', appId: '-3', confirm: true]                 || 'appId must be a positive whole number'
        'a fractional appId' | [mode: 'scheduledJobs', appId: 5.5, confirm: true]                  || 'appId must be a positive whole number'
        'a non-numeric deviceId' | [mode: 'scheduledJobs', deviceId: 'abc', confirm: true]          || 'deviceId must be a positive whole number'
        'a too-long deviceId' | [mode: 'scheduledJobs', deviceId: '1234567890', confirm: true]     || 'deviceId must be a positive whole number'
        'a boolean appId'    | [mode: 'scheduledJobs', appId: true, confirm: true]                 || 'appId must be a positive whole number'
        'appId without confirm' | [mode: 'scheduledJobs', appId: 40]                               || 'Deleting every scheduled job of app 40 needs confirm=true'
        'an owner id too long' | [mode: 'scheduledJobs', jobId: 'app99999999999Recur.x', confirm: true] || 'names no app or device on this hub'
    }

    def "hub_delete_logs refuses a protected app's job, and a client token the MCP app's own, before sending anything"() {
        given:
        settingsMap.protectedAppIds = ['42']
        atomicStateMap.protectedAppsPolicy = [ids: ['42']]

        when:
        script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app42Recur.poll', confirm: true])

        then:
        def protectedEx = thrown(IllegalArgumentException)
        protectedEx.message.contains('App 42 is protected')

        when:
        script.callerClient = [id: 'c1', label: 'client']
        script.toolDeleteLogs([mode: 'scheduledJobs', jobId: "app${script.app.id}Once.runLogsJsonFetch".toString(), confirm: true])

        then:
        def selfEx = thrown(IllegalArgumentException)
        selfEx.message.contains("own scheduled jobs")
        hubGet.calls.empty

        cleanup:
        script.callerClient = null
    }

    @Unroll
    def "hub_delete_logs drops the cached Logs page when the hub answers #label, so the read its note names is fresh"() {
        given:
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params -> deleted.get() ? NO_JOBS : logsJsonWithJobs(1) }
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> deleted.set(true); reply() }
        script.toolGetHubLogs([mode: 'scheduledJobs'])

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app40Recur.poll', confirm: true])
        def listed = script.toolGetHubLogs([mode: 'scheduledJobs'])

        then:
        result.success == false
        result.error.contains(says)
        result.note.contains("hub_get_logs(mode='scheduledJobs')")
        listed.entries == []

        where:
        label                | reply                                     || says
        'with an exception'  | { throw new RuntimeException('timeout') } || 'The delete request failed'
        'job does not exist' | { 'job does not exist' }                  || 'No scheduled job app40Recur.poll exists'
    }

    def "a delete fences off a Logs page fetch already in flight, so its pre-delete copy is never served"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def gone = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params -> gone.get() ? NO_JOBS : logsJsonWithJobs(1) }
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> gone.set(true); 'done' }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when: 'a read schedules a worker, which fetches before the delete and publishes after it'
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        Map inFlight = runInMillisCalls[0][2].data as Map
        def deleted = script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app40Recur.poll', confirm: true])
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(1) }
        script.runLogsJsonFetch(inFlight)
        hubGet.register('/logs/json') { params -> NO_JOBS }
        def next = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        Map replacement = runInMillisCalls[1][2].data as Map
        script.runLogsJsonFetch(replacement)
        def listed = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then: 'the in-flight copy is not published, and the next read schedules a fresh fetch at once'
        deleted.success == true
        next.status == 'in_progress'
        runInMillisCalls.size() == 2
        replacement.fetchId == (inFlight.fetchId as Long) + 2L
        listed.entries == []
    }

    def "a delete during an inline Logs page fetch keeps that fetch's pre-delete copy out of the cache"() {
        given:
        def gone = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> gone.set(true); 'done' }
        hubGet.register('/logs/json') { params ->
            if (gone.get()) return NO_JOBS
            script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app40Recur.poll', confirm: true])
            logsJsonWithJobs(1)
        }

        when: 'the delete lands while an unbudgeted read is fetching the page'
        def during = script.toolGetHubLogs([mode: 'scheduledJobs'])
        def next = script.toolGetHubLogs([mode: 'scheduledJobs'])

        then: 'that read answers from its own fetch, and the next read fetches again'
        during.count == 1
        next.entries == []
        runInMillisCalls.isEmpty()
    }

    def "a read waiting on a fetch that a delete fences off schedules the replacement within the same wait"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> NO_JOBS }
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> 'done' }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def pauses = new java.util.concurrent.atomic.AtomicInteger(0)
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            virtualNow.addAndGet(ms)
            if (pauses.incrementAndGet() == 1) script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'app40Recur.poll', confirm: true])
        })

        when:
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then:
        runInMillisCalls.size() == 2
        (runInMillisCalls[1][2].data as Map).fetchId == ((runInMillisCalls[0][2].data as Map).fetchId as Long) + 2L
    }

    def "hub_delete_logs refuses a job of a device outside the server's device access, and allows a selected one"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 5, name: 'Lamp', label: 'Lamp')]
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> 'done' }

        when:
        script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'dev615Once.off', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "Job dev615Once.off belongs to device 615, which is outside this server's device access, so it cannot be deleted here."
        hubGet.calls.empty

        when:
        def allowed = script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'dev5Once.off', confirm: true])

        then:
        allowed.success == true
        allowed.owner == [type: 'device', id: 5]
    }

    @Unroll
    def "hub_delete_logs reports the hub's #reply reply as an error"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 5, name: 'Lamp', label: 'Lamp')]
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> reply }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', jobId: 'dev5Once.poll', confirm: true])

        then:
        result.success == false
        result.isError == true
        result.error.contains(says)

        where:
        reply                || says
        'job does not exist' || 'No scheduled job dev5Once.poll exists'
        'invalid id'         || 'did not delete dev5Once.poll: invalid id'
    }

    @Unroll
    def "hub_delete_logs via dispatch is a write (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/advanced/deleteScheduledJob') { params -> 'done' }

        when:
        def allowed = mcpDriver.callTool('hub_delete_logs', [mode: 'scheduledJobs', jobId: 'app3Recur.poll', confirm: true])
        settingsMap.enableWrite = false
        def blocked = mcpDriver.callTool('hub_delete_logs', [mode: 'scheduledJobs', jobId: 'app3Recur.poll', confirm: true])

        then:
        mcpDriver.parseInner(allowed).success == true
        blocked.result.isError == true
        mcpDriver.parseInner(blocked).error.contains('Write tools are disabled')
        hubGet.calls.count { it.path == '/hub/advanced/deleteScheduledJob' } == 1

        where:
        useGateways << [true, false]
    }

    // -------- hub_delete_logs: every job of one app or device --------

    // Live shape (2.5.3.149): ids are (app|dev)<id>(Recur|Once).<name>; system jobs have an empty link.
    private static String jobsPage(List ids) {
        JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: ids.collect { String id ->
            def m = id =~ /^(app|dev)(\d+)/
            [id: id, name: 'x', link: m.find() ? (m.group(1) == 'app' ? "/installedapp/configure/${m.group(2)}" : "/device/edit/${m.group(2)}").toString() : '',
             recurring: id.contains('Recur'), methodName: id.tokenize('.')[-1], nextRun: '2026-12-13 03:00:00 EST', nextRunDt: '2026-12-13T08:00:00+0000']
        }])
    }

    @Unroll
    def "hub_delete_logs deletes every job of #label and reports which went (#idArg)"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 7, name: 'Lamp', label: 'Lamp')]
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        List all = ['app7Recur.checkForUpdate', 'app7Once.poll', 'app70Recur.other', 'dev7Once.logsOff', 'system.sunJob']
        hubGet.register('/logs/json') { params -> jobsPage(deleted.get() ? all - owned : all) }
        hubGet.register(path) { params -> deleted.set(true); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', (idKey): idArg, confirm: true])

        then:
        result.success == true
        result[idKey] == '7'
        result.reply == 'done, please reboot hub'
        result.deletedJobIds == owned
        result.remainingJobIds == []
        result.note.startsWith("The hub's reply asks for a reboot; the jobs list no longer shows the deleted jobs.")
        result.note.contains('only if its own code does')
        !result.containsKey('isError')
        hubGet.calls*.path == ['/logs/json', path, '/logs/json']

        where:
        label      | idKey      | idArg | path                                   || owned
        'an app'   | 'appId'    | '7'   | '/hub/advanced/deleteAppJobs/7'        || ['app7Recur.checkForUpdate', 'app7Once.poll']
        'an app'   | 'appId'    | 7     | '/hub/advanced/deleteAppJobs/7'        || ['app7Recur.checkForUpdate', 'app7Once.poll']
        'a device' | 'deviceId' | ' 7 ' | '/hub/advanced/deleteDeviceJobs/7'     || ['dev7Once.logsOff']
    }

    def "hub_delete_logs counts a job scheduled again under the same id as deleted, and an unchanged one as remaining"() {
        given: 'after the delete dev7Once.off is listed again with a later run, and dev7Recur.poll is unchanged'
        settingsMap.selectedDevices = [new TestDevice(id: 7, name: 'Lamp', label: 'Lamp')]
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        def job = { String id, String at -> [id: id, name: 'x', link: '/device/edit/7', recurring: id.contains('Recur'), methodName: id.tokenize('.')[-1], nextRunDt: at] }
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: deleted.get()
                ? [job('dev7Once.off', '2026-12-13T08:00:40+0000'), job('dev7Recur.poll', '2026-12-13T09:00:00+0000')]
                : [job('dev7Once.off', '2026-12-13T08:00:10+0000'), job('dev7Recur.poll', '2026-12-13T09:00:00+0000')]])
        }
        hubGet.register('/hub/advanced/deleteDeviceJobs/7') { params -> deleted.set(true); 'done, please reboot hub' }
        NOW_OVERRIDE.set({ -> Date.parse("yyyy-MM-dd'T'HH:mm:ssZ", '2026-12-13T08:00:00+0000').time })

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', deviceId: '7', confirm: true])

        then:
        result.deletedJobIds == ['dev7Once.off']
        result.remainingJobIds == ['dev7Recur.poll']
        result.success == false
    }

    @Unroll
    def "hub_delete_logs counts a job whose old run time passed and is listed with a later one as remaining (#sent)"() {
        given: 'the job was due 2 s after the first read; it is listed again for its next run'
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(Date.parse("yyyy-MM-dd'T'HH:mm:ssZ", '2026-12-13T08:00:00+0000').time)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def requested = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: [
                [id: 'app40Recur.update', name: 'x', link: '/installedapp/configure/40', recurring: true, methodName: 'update',
                 nextRunDt: requested.get() ? '2026-12-13T08:05:02+0000' : '2026-12-13T08:00:02+0000']]])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params ->
            requested.set(true)
            virtualNow.addAndGet(3000L)
            if (fails) throw new RuntimeException('timeout')
            'done, please reboot hub'
        }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.deletedJobIds == []
        result.remainingJobIds == ['app40Recur.update']
        result.error.endsWith("The hub still lists 1 of this app's jobs.")

        where:
        sent                  | fails
        'the request failed'  | true
        'the hub said done'   | false
    }

    @Unroll
    def "hub_delete_logs after a failed owner request: #label"() {
        given:
        NOW_OVERRIDE.set({ -> Date.parse("yyyy-MM-dd'T'HH:mm:ssZ", '2026-12-13T08:00:00+0000').time })
        def requested = new java.util.concurrent.atomic.AtomicBoolean(false)
        def job = { Map run -> [id: 'app40Once.off', name: 'x', link: '/installedapp/configure/40', recurring: false, methodName: 'off'] + run }
        hubGet.register('/logs/json') { params ->
            Map run = requested.get() ? later : first
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: run == null ? [] : [job(run)]])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> requested.set(true); throw new RuntimeException('timeout') }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.requestError == 'timeout'
        result.success == false
        result.deletedJobIds == []
        result.remainingJobIds == (later ? ['app40Once.off'] : [])
        result.unconfirmedJobIds == (later ? null : ['app40Once.off'])
        result.error.startsWith('The delete request failed: timeout.')
        result.note.contains('to see what is left')

        where:
        label                                          | first                                   | later
        'the job is gone'                              | [nextRunDt: '2026-12-13T08:00:10+0000'] | null
        'the owner scheduled it again before it ran'   | [nextRunDt: '2026-12-13T08:00:10+0000'] | [nextRunDt: '2026-12-13T08:00:40+0000']
        'a job with no readable time counts as left'   | [nextRun: 'soon']                       | [nextRun: 'later']
    }

    @Unroll
    def "hub_delete_logs after a failed owner request does not claim a job that is gone: #label"() {
        given:
        NOW_OVERRIDE.set({ -> Date.parse("yyyy-MM-dd'T'HH:mm:ssZ", '2026-12-13T08:00:00+0000').time })
        def requested = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params ->
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: requested.get() ? [] :
                [[id: jobId, name: 'x', link: '/installedapp/configure/40', methodName: 'off'] + run]])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params ->
            requested.set(true)
            if (fails) throw new RuntimeException('timeout')
            'done, please reboot hub'
        }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == !unsure
        result.deletedJobIds == (unsure ? [] : [jobId])
        result.remainingJobIds == []
        result.unconfirmedJobIds == (unsure ? [jobId] : null)
        !unsure || result.error == 'The delete request failed: timeout. The jobs list no longer shows the jobs in unconfirmedJobIds, but that does not prove this call deleted them.'

        where:
        label                                       | jobId              | run                                     | fails || unsure
        'its time had come'                         | 'app40Once.off'    | [nextRunDt: '2026-12-13T08:00:00+0000'] | true  || true
        'its time cannot be read'                   | 'app40Once.off'    | [nextRun: 'soon']                       | true  || true
        'its time was still ahead'                  | 'app40Once.off'    | [nextRunDt: '2026-12-13T08:00:10+0000'] | true  || true
        'a recurring job its owner may have removed' | 'app40Recur.poll' | [nextRunDt: '2026-12-13T08:00:00+0000'] | true  || true
        'the hub accepted the delete'               | 'app40Once.off'    | [nextRunDt: '2026-12-13T08:00:00+0000'] | false || false
    }

    def "hub_delete_logs logs why the jobs list could not be read, since its note sends the reader to the MCP log"() {
        given:
        stateMap.debugLogs = [entries: [], config: [logLevel: 'info', maxEntries: 100]]
        hubGet.register('/logs/json') { params -> throw new RuntimeException('logs page down') }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.note.contains("hub_get_logs(mode='mcp')")
        script.toolGetHubLogs([mode: 'mcp']).entries.any { it.message.contains("could not read the hub's Logs page") }
    }

    def "hub_delete_logs compares a job's old time with when the jobs list was read back, not with when it is judged"() {
        given: 'the list read back at 9 s shows the job scheduled again; its old time, 10 s, has passed once that is judged'
        long t = 1234567890000L
        def clock = [t]
        NOW_OVERRIDE.set({ -> clock.size() > 1 ? clock.remove(0) : clock[0] })
        def requested = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params ->
            if (requested.get()) clock = [t + 9000L, t + 11000L]
            JsonOutput.toJson([uptime: '1d', runningJobs: [], hubCommands: [], jobs: [[id: 'app40Once.off', name: 'x',
                link: '/installedapp/configure/40', methodName: 'off', nextRunDt: "${t + (requested.get() ? 40000L : 10000L)}".toString()]]])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> requested.set(true); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == true
        result.deletedJobIds == ['app40Once.off']
        result.remainingJobIds == []
        result.note.contains('scheduled them again: app40Once.off')
    }

    def "hub_delete_logs re-reads the jobs list when the cached Logs page is over about 5 s old, so it reports only what this delete removed"() {
        given: 'a 20 s old cached page lists app12Once.A, which has since run; the app scheduled app12Recur.B'
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def page = new java.util.concurrent.atomic.AtomicReference(['app12Once.A', 'system.sunJob'])
        hubGet.register('/logs/json') { params -> jobsPage(page.get()) }
        hubGet.register('/hub/advanced/deleteAppJobs/12') { params -> page.set(['system.sunJob']); 'done, please reboot hub' }
        script.toolGetHubLogs([mode: 'scheduledJobs'])
        page.set(['app12Recur.B', 'system.sunJob'])
        virtualNow.addAndGet(20000L)
        hubGet.calls.clear()

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 12, confirm: true])

        then:
        result.success == true
        result.deletedJobIds == ['app12Recur.B']
        result.remainingJobIds == []
        hubGet.calls*.path == ['/logs/json', '/hub/advanced/deleteAppJobs/12', '/logs/json']
    }

    def "hub_delete_logs never sends the owner delete when the hub lists no jobs for that owner"() {
        given: 'the hub would answer done for an owner with no jobs, so its reply proves nothing'
        settingsMap.selectedDevices = [new TestDevice(id: 9, name: 'Lamp', label: 'Lamp')]
        hubGet.register('/logs/json') { params -> jobsPage(['app9Recur.poll', 'dev90Once.off', 'system.sunJob']) }
        hubGet.register('/hub/advanced/deleteDeviceJobs/9') { params -> 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', deviceId: '9', confirm: true])

        then:
        result.success == false
        result.error == 'The hub lists no scheduled jobs for device 9, so nothing was deleted.'
        result.note == "A job scheduled in the last few seconds may not be listed yet: wait 5 seconds, then repeat this call or read hub_get_logs(mode='scheduledJobs', deviceId='9', fresh=true)."
        !result.containsKey('isError')
        hubGet.calls*.path == ['/logs/json']
    }

    def "hub_delete_logs reports the owner's jobs the hub still lists after the delete as a failure"() {
        given:
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params ->
            jobsPage(deleted.get() ? ['app40Once.poll'] : ['app40Recur.update', 'app40Once.poll'])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> deleted.set(true); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.deletedJobIds == ['app40Recur.update']
        result.remainingJobIds == ['app40Once.poll']
        result.error.contains('still lists 1')
    }

    def "hub_delete_logs reads the jobs list back even when the owner delete request fails"() {
        given:
        hubGet.register('/logs/json') { params -> jobsPage(['app40Recur.update']) }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> throw new RuntimeException('timeout') }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: '40', confirm: true])

        then: 'the error leads with the request failure, then what is left'
        result.success == false
        result.requestError == 'timeout'
        result.error == "The delete request failed: timeout. The hub still lists 1 of this app's jobs."
        result.remainingJobIds == ['app40Recur.update']
        hubGet.calls*.path == ['/logs/json', '/hub/advanced/deleteAppJobs/40', '/logs/json']
    }

    def "hub_delete_logs counts as remaining only jobs listed before the delete"() {
        given: 'the app schedules a new job while the delete runs'
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params ->
            jobsPage(deleted.get() ? ['app40Recur.b', 'app40Once.new'] : ['app40Recur.a', 'app40Recur.b'])
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> deleted.set(true); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.deletedJobIds == ['app40Recur.a']
        result.remainingJobIds == ['app40Recur.b']
        result.success == false
        result.error == "The hub still lists 1 of this app's jobs."
    }

    def "hub_delete_logs succeeds when only a job scheduled after the delete is listed, as the guide says"() {
        given:
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params -> jobsPage(deleted.get() ? ['app40Once.new'] : ['app40Recur.a']) }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> deleted.set(true); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == true
        result.deletedJobIds == ['app40Recur.a']
        result.remainingJobIds == []
        script.guideSubSectionLookup('performance_diagnostics').content.contains('Both cover only the jobs listed before the delete')
    }

    def "hub_delete_logs reads the jobs before the delete from a cached Logs page only while it is under 5 s old (#ageMs ms)"() {
        given:
        def deleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params -> jobsPage(deleted.get() ? [] : ['app40Recur.update']) }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> deleted.set(true); 'done, please reboot hub' }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        script.toolGetHubLogs([mode: 'scheduledJobs'])
        virtualNow.addAndGet(ageMs as Long)
        hubGet.calls.clear()

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == true
        result.deletedJobIds == ['app40Recur.update']
        hubGet.calls*.path == calls

        where:
        ageMs | calls
        4999L | ['/hub/advanced/deleteAppJobs/40', '/logs/json']
        5000L | ['/logs/json', '/hub/advanced/deleteAppJobs/40', '/logs/json']
    }

    def "hub_delete_logs sends nothing while the first Logs page read is still in progress, and asks for a prompt repeat"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> jobsPage(['app40Recur.update']) }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> 'done, please reboot hub' }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.error == 'Nothing was deleted: the Logs page read is still in progress.'
        result.note.contains('Repeat the identical call promptly (within a few seconds)')
        !result.containsKey('deletedJobIds')
        runInMillisCalls.size() == 1
        hubGet.calls.empty

        when: 'the read lands and the call is repeated'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        hubGet.register('/logs/json') { params -> jobsPage([]) }
        def repeat = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then: 'it is served by that read, and the delete goes out once'
        hubGet.calls*.path.count { it == '/hub/advanced/deleteAppJobs/40' } == 1
        repeat.error.startsWith('The delete request was sent')
    }

    def "hub_delete_logs sends nothing when the background Logs page read failed, with the shared failure wording"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> throw new RuntimeException('boom') }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.error == "Nothing was deleted: hub_delete_logs could not read the hub's Logs page: boom"
        result.note == script._logsJsonFailure('hub_delete_logs', 'boom').note
        !hubGet.calls*.path.any { it.startsWith('/hub/advanced/delete') }
    }

    @Unroll
    def "hub_delete_logs bounds an owner delete and its read back by the call's time budget (#label)"() {
        given:
        script.metaClass._isCloudRequest = { -> cloud }
        if (cloud) settingsMap.relayBudgetMs = 6000
        if (lan != null) settingsMap.lanBudgetMs = lan
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        long t0 = virtualNow.get()
        List windows = []
        script.metaClass._logsJsonSnapshot = { Map window ->
            windows << window
            if (windows.size() == 1) virtualNow.addAndGet(beforeMs)
            [state: 'ready', snapshot: [at: virtualNow.get(), jobs: windows.size() == 1 ? [[id: 'app40Recur.update']] : []]]
        }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> virtualNow.addAndGet(deleteMs); 'done, please reboot hub' }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == true
        windows[0].__reqT0 == t0
        hubGet.timeouts[hubGet.calls*.path.indexOf('/hub/advanced/deleteAppJobs/40')] == timeoutS
        windows[1].__reqT0 == t0 + afterT0

        where: 'the after read waits its own window (4.5 s over the cloud, 6 s on the LAN), ending no later than the budget'
        label                                  | cloud | lan  | beforeMs | deleteMs || timeoutS | afterT0
        'cloud, quick delete'                  | true  | null | 0L       | 1000L    || 6        | 1000L
        'cloud, slow delete'                   | true  | null | 0L       | 3000L    || 6        | 1500L
        'cloud, slow before read'              | true  | null | 5000L    | 0L       || 2        | 1500L
        'LAN, 8 s budget'                      | false | 8000 | 0L       | 3000L    || 8        | 2000L
        'LAN, no budget'                       | false | null | 0L       | 3000L    || 30       | 3000L
    }

    @Unroll
    def "hub_delete_logs gives mode=#mode what is left of the call's time budget (#label)"() {
        given:
        script.metaClass._isCloudRequest = { -> cloud }
        if (cloud) settingsMap.relayBudgetMs = 6000
        if (lan) settingsMap.lanBudgetMs = lan
        hubGet.register('/hub/advanced/deletePastLogs') { params -> 'done, reboot hub to restart logging' }
        hubGet.register('/hub/advanced/resetDeviceRuntimeStats') { params -> 'ok' }

        when:
        def result = script.toolDeleteLogs([mode: mode, confirm: true])

        then:
        result.success == true
        hubGet.timeouts == [timeoutS]

        where:
        mode                 | label        | cloud | lan   || timeoutS
        'past'               | 'cloud'      | true  | null  || 6
        'past'               | 'LAN, none'  | false | null  || 30
        'past'               | 'LAN, 8 s'   | false | 8000  || 8
        'past'               | 'LAN, 20 s'  | false | 20000 || 10
        'deviceRuntimeStats' | 'cloud'      | true  | null  || 6
        'deviceRuntimeStats' | 'LAN, none'  | false | null  || 30
        'deviceRuntimeStats' | 'LAN, 20 s'  | false | 20000 || 10
    }

    def "hub_delete_logs says the delete was sent when the jobs list cannot be read back, naming the jobs it targeted"() {
        given:
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> jobsPage(['app40Recur.update']) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        boolean deleted = false
        long waitedAfterDelete = 0
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> virtualNow.addAndGet(10000L); deleted = true; 'done, please reboot hub' }
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> if (deleted) waitedAfterDelete += ms; virtualNow.addAndGet(ms) })
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)

        when: 'the before read is cached; the delete takes 10 s; the read back schedules a worker that does not land in time'
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then: 'the delete got what was left of the 6 s budget, and the read back, past that budget, did not wait'
        hubGet.timeouts[hubGet.calls*.path.indexOf('/hub/advanced/deleteAppJobs/40')] == 6
        waitedAfterDelete == 0
        hubGet.calls*.path.count { it == '/hub/advanced/deleteAppJobs/40' } == 1
        result.jobIdsBefore == ['app40Recur.update']
        result.success == false
        result.error == "The delete request was sent (the hub replied 'done, please reboot hub'), but the jobs list could not be read back: the Logs page read is still in progress."
        result.note.startsWith('Do not repeat the delete.')
        result.note.contains("hub_get_logs(mode='scheduledJobs', appId='40') in a few seconds; an empty list means none is scheduled any more, though a one-time job may have run instead.")
        !result.containsKey('deletedJobIds')
        !result.containsKey('remainingJobIds')
    }

    def "hub_delete_logs does not call an empty jobs list proof when the delete request itself failed"() {
        given:
        boolean sent = false
        hubGet.register('/logs/json') { params -> if (sent) throw new RuntimeException('page down'); jobsPage(['app40Once.run']) }
        hubGet.register('/hub/advanced/deleteAppJobs/40') { params -> sent = true; throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: 40, confirm: true])

        then:
        result.success == false
        result.requestError == 'Read timed out'
        result.jobIdsBefore == ['app40Once.run']
        result.note == "Do not repeat the delete. Read hub_get_logs(mode='scheduledJobs', appId='40') in a few seconds; a job no longer listed may have run instead, so an empty list does not prove the delete worked."
    }

    def "hub_delete_logs sends no owner delete when the jobs list cannot be read first"() {
        given:
        hubGet.register('/logs/json') { params -> throw new RuntimeException('boom') }

        when:
        def result = script.toolDeleteLogs([mode: 'scheduledJobs', appId: '40', confirm: true])

        then:
        result.success == false
        result.error == "Nothing was deleted: hub_delete_logs could not read the hub's Logs page: boom"
        result.note.startsWith('Repeat the identical call once')
        hubGet.calls*.path == ['/logs/json']
    }

    def "hub_delete_logs guards an owner like a single job's owner, before anything is read"() {
        given:
        settingsMap.protectedAppIds = ['42']
        atomicStateMap.protectedAppsPolicy = [ids: ['42']]

        when:
        script.toolDeleteLogs([mode: 'scheduledJobs', appId: 42, confirm: true])

        then:
        def protectedEx = thrown(IllegalArgumentException)
        protectedEx.message.contains('App 42 is protected')

        when:
        script.toolDeleteLogs([mode: 'scheduledJobs', deviceId: '615', confirm: true])

        then:
        def deviceEx = thrown(IllegalArgumentException)
        deviceEx.message == "Device 615 is outside this server's device access, so its scheduled jobs cannot be deleted here."

        when:
        script.callerClient = [id: 'c1', label: 'client']
        script.toolDeleteLogs([mode: 'scheduledJobs', appId: script.app.id.toString(), confirm: true])

        then:
        def selfEx = thrown(IllegalArgumentException)
        selfEx.message.contains("own scheduled jobs")
        hubGet.calls.empty

        cleanup:
        script.callerClient = null
    }

    // -------- hub_delete_logs: past logs and device runtime statistics --------

    def "hub_delete_logs mode=past deletes the past logs and drops a kept past-log read"() {
        given:
        def sent = []
        hubGet.register('/hub/advanced/deletePastLogs') { params -> sent << params; 'done, reboot hub to restart logging' }
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        snapshots.put('1:all:', [at: 0L, pending: false, fetchId: 'f1', text: '[]', readers: 0])
        snapshots.put('1:device:5', [at: 0L, pending: false, fetchId: 'f2', text: '{}', scope: 's', readers: 0])
        snapshots.put('1:app:42', [at: 0L, pending: true, fetchId: 'f3', readers: 0])
        snapshots.put('1:app:43', [at: 0L, pending: true, fetchId: 'f4', readers: 1])

        when:
        def result = script.toolDeleteLogs([mode: 'past', confirm: true])

        then:
        sent == [null]
        result.success == true
        result.reply == 'done, reboot hub to restart logging'
        result.note.contains('no new past-log rows until it reboots')
        result.note.contains('hub_reboot(confirm=true)')
        result.note.contains('those from before the last app update or hub restart at its next read, if it has not been read since, and the rest at the next app update or hub restart')
        !result.note.contains('unaffected')

        and: 'a kept read and a pending one nobody waits on are dropped; one a caller waits on and a device read stay'
        snapshots.keySet() == ['1:device:5', '1:app:43'] as Set

        cleanup:
        snapshots.clear()
    }

    def "hub_delete_logs mode=past: a past-log read still in flight cannot publish the deleted rows"() {
        given: 'a budgeted past read whose background worker has not run yet'
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def deleted = false
        hubGet.register('/logs/past/json') { params -> deleted ? '[]' : JsonOutput.toJson(['2026-09-06 12:00:01.000\tinfo\tapp|1|A|old line']) }
        hubGet.register('/hub/advanced/deletePastLogs') { params -> deleted = true; 'done, reboot hub to restart logging' }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        def pending = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])
        assert pending.status == 'in_progress'
        Map staleWork = runInMillisCalls[0][2].data as Map

        when: 'the past logs are deleted, then the old worker runs with the rows it read before'
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(['2026-09-06 12:00:01.000\tinfo\tapp|1|A|old line']) }
        script.toolDeleteLogs([mode: 'past', confirm: true])
        script.runNativeLogFetch(staleWork)
        hubGet.register('/logs/past/json') { params -> '[]' }
        def next = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])
        if (next.status == 'in_progress') {
            script.runNativeLogFetch(runInMillisCalls[-1][2].data as Map)
            next = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])
        }

        then: 'the next read is a new one and shows none of the deleted rows'
        next.entries == []

        cleanup:
        snapshots.clear()
    }

    @Unroll
    def "hub_delete_logs mode=past during a read's fetch: the deleted rows reach only a caller already waiting (waiting: #waiting)"() {
        given: 'the hub reads the old row, and the delete lands before that answer arrives'
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def deletes = []
        hubGet.register('/hub/advanced/deletePastLogs') { params -> 'done, reboot hub to restart logging' }
        hubGet.register('/logs/past/json') { params ->
            if (deletes) return '[]'
            deletes << script.toolDeleteLogs([mode: 'past', confirm: true])
            JsonOutput.toJson(['2026-09-06 12:00:01.000\tinfo\tapp|1|A|old line'])
        }
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            virtualNow.addAndGet(ms)
            if (waiting && !deletes) script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        })
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map

        when:
        def reader = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])
        if (!waiting) script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)

        then:
        deletes*.success == [true]
        waiting ? reader.entries*.message == ['app|1|A|old line'] : reader.status == 'in_progress'

        when: 'a read that starts after the delete'
        def next = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])
        assert next.status == 'in_progress'
        script.runNativeLogFetch(runInMillisCalls[-1][2].data as Map)
        next = script.toolGetHubLogs([mode: 'past', __reqT0: virtualNow.get()])

        then: 'it is a new read without the deleted row'
        next.entries == []
        runInMillisCalls.size() == 2

        cleanup:
        snapshots.clear()

        where:
        waiting << [true, false]
    }

    def "hub_delete_logs mode=past drops the kept past-log reads even when the request throws"() {
        given:
        hubGet.register('/hub/advanced/deletePastLogs') { params -> throw new RuntimeException('timeout') }
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        snapshots.put('1:all:', [at: 0L, pending: false, fetchId: 'f1', text: '[]', readers: 0])
        snapshots.put('1:app:42', [at: 0L, pending: true, fetchId: 'f3', readers: 0])
        snapshots.put('1:device:5', [at: 0L, pending: true, fetchId: 'f2', work: [tool: 'hub_get_device'], scope: 's', readers: 0])
        snapshots.put('1:device:6', [at: 0L, pending: false, fetchId: 'f4', text: '{}', scope: 's', readers: 0])

        when:
        def result = script.toolDeleteLogs([mode: 'past', confirm: true])

        then: 'a device read stays replayable, pending or finished (a finished one no longer has work)'
        result.success == false
        snapshots.keySet() == ['1:device:5', '1:device:6'] as Set
        !snapshots.values().any { it.deleted }

        cleanup:
        snapshots.clear()
    }

    @Unroll
    def "hub_delete_logs mode=past reports #label as a failure"() {
        given:
        hubGet.register('/hub/advanced/deletePastLogs', reply)

        when:
        def result = script.toolDeleteLogs([mode: 'past', confirm: true])

        then:
        result.success == false
        result.error.contains(says)
        result.note == "The hub may still have applied it: read hub_get_logs(mode='past', limit=1) before repeating."
        !result.containsKey('isError')

        where:
        label           | reply                                     || says
        'another reply' | { params -> 'error' }                     || 'The hub did not accept /hub/advanced/deletePastLogs: error'
        'an exception'  | { params -> throw new RuntimeException('timeout') } || 'The request failed: timeout'
    }

    def "hub_delete_logs mode=deviceRuntimeStats resets the device stats and drops the cached Logs page"() {
        given:
        hubGet.register('/logs/json') { params -> NO_JOBS }
        hubGet.register('/hub/advanced/resetDeviceRuntimeStats') { params -> 'ok' }
        script.toolGetHubLogs([mode: 'scheduledJobs'])

        when:
        def result = script.toolDeleteLogs([mode: 'deviceRuntimeStats', confirm: true])

        then:
        result == [success: true, mode: 'deviceRuntimeStats', reply: 'ok']
        !(scriptStaticField('LOGS_JSON_SNAPSHOT') as Map).containsKey('snapshot')
    }

    @Unroll
    def "hub_delete_logs mode=deviceRuntimeStats reports #label as a failure"() {
        given:
        hubGet.register('/hub/advanced/resetDeviceRuntimeStats', reply)

        when:
        def result = script.toolDeleteLogs([mode: 'deviceRuntimeStats', confirm: true])

        then:
        result.success == false
        result.error.contains(says)
        result.note == "The hub may still have applied it: read hub_get_logs(mode='devices') before repeating."

        where:
        label           | reply                                              || says
        'another reply' | { params -> 'error' }                              || 'did not accept /hub/advanced/resetDeviceRuntimeStats: error'
        'an exception'  | { params -> throw new RuntimeException('timeout') } || 'The request failed: timeout'
    }

    @Unroll
    def "hub_delete_logs via dispatch: #label (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.selectedDevices = [new TestDevice(id: 3, name: 'Lamp', label: 'Lamp')]
        def ownerDeleted = new java.util.concurrent.atomic.AtomicBoolean(false)
        hubGet.register('/logs/json') { params -> jobsPage(ownerDeleted.get() ? ['app4Recur.poll'] : ['app3Recur.poll', 'app4Recur.poll']) }
        hubGet.register('/hub/advanced/deletePastLogs') { params -> 'done, reboot hub to restart logging' }
        hubGet.register('/hub/advanced/resetDeviceRuntimeStats') { params -> 'ok' }
        hubGet.register('/hub/advanced/deleteDeviceJobs/3') { params -> 'done, please reboot hub' }
        hubGet.register('/hub/advanced/deleteAppJobs/3') { params -> ownerDeleted.set(true); 'done, please reboot hub' }
        hubGet.register('/hub/advanced/deleteAppJobs/4') { params -> 'done, please reboot hub' }

        when:
        def response = useGateways
            ? mcpDriver.callTool('hub_manage_logs', [tool: 'hub_delete_logs', args: args])
            : mcpDriver.callTool('hub_delete_logs', args)
        def inner = mcpDriver.parseInner(response)

        then:
        (response.result.isError == true) == !ok
        !ok || inner.success == true
        ok || inner.error.toString().contains(says)
        path == null || hubGet.calls*.path.contains(path)
        !ok || keys.every { inner.containsKey(it) }

        where:
        [label, args, ok, says, path, keys, useGateways] << [
            ['past', [mode: 'past', confirm: true], true, '', '/hub/advanced/deletePastLogs', ['reply', 'note']],
            ['past without confirm', [mode: 'past'], false, "mode='past' needs confirm=true", null, []],
            ['device stats', [mode: 'deviceRuntimeStats', confirm: true], true, '', '/hub/advanced/resetDeviceRuntimeStats', ['reply']],
            ['app stats without confirm', [mode: 'appRuntimeStats'], false, "Resetting the hub's app runtime statistics needs confirm=true", null, []],
            ['every job of an app', [mode: 'scheduledJobs', appId: 3, confirm: true], true, '', '/hub/advanced/deleteAppJobs/3', ['deletedJobIds', 'remainingJobIds']],
            ['an app whose jobs remain', [mode: 'scheduledJobs', appId: 4, confirm: true], false, "still lists 1 of this app's jobs", '/hub/advanced/deleteAppJobs/4', []],
            ['an owner with no jobs', [mode: 'scheduledJobs', deviceId: 3, confirm: true], false, 'lists no scheduled jobs for device 3', null, []],
            ['appId and jobId', [mode: 'scheduledJobs', appId: 3, jobId: 'app3Recur.poll', confirm: true], false, 'not jobId and appId', null, []],
        ].collectMany { row -> [true, false].collect { g -> row + [g] } }
    }

    def "a hub_delete_logs error points at the performance_diagnostics guide section"() {
        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_logs', [mode: 'past']))

        then:
        script._guideSectionForTool('hub_delete_logs') == 'performance_diagnostics'
        inner.toString().contains('hub_get_tool_guide(section="performance_diagnostics")')
    }

    def "hub_get_logs takes fresh with a list of modes and no cursor"() {
        given:
        hubGet.register('/logs/json') { params -> jobsPage(['app3Recur.poll']) }

        when:
        def result = script.toolGetHubLogs([mode: ['scheduledJobs', 'apps'], fresh: true])

        then:
        result.modes.scheduledJobs.count == 1
        result.modes.apps.entries == []
    }

    def "fresh on one scope leaves the other scopes' kept past-log reads on the 30 s window"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long t = script.now()
        snapshots.put('1:all:', [at: t - 10000L, pending: false, fetchId: 'f1', text: '[]', readers: 0])
        snapshots.put('1:app:42', [at: t - 10000L, pending: false, fetchId: 'f2', text: '[]', readers: 0])

        when: 'a fresh read of app 42 whose observe window has already run out'
        def result = script._hubReadSnapshot([type: 'app', id: '42'], [fresh: true, __reqT0: t - 10000L], null)

        then: 'its own 10 s old slot is read again; the unscoped one is kept'
        result.state == 'pending'
        snapshots['1:app:42'].pending == true
        snapshots['1:app:42'].fetchId != 'f2'
        snapshots['1:all:'].fetchId == 'f1'
        runInMillisCalls.size() == 1

        cleanup:
        snapshots.clear()
    }

    def "a stale in-flight marker is replaced after 45 s, and the stale worker's late publish is ignored"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def served = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(served.incrementAndGet()) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when: 'the first worker is scheduled and never runs; 45 s pass; a call schedules a replacement'
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        Map staleJob = runInMillisCalls[0][2].data as Map
        virtualNow.addAndGet(45000L)
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        Map freshJob = runInMillisCalls[1][2].data as Map

        then:
        runInMillisCalls.size() == 2
        freshJob.fetchId == (staleJob.fetchId as Long) + 1L

        when: 'the fresh worker lands first, then the stale one finally runs'
        script.runLogsJsonFetch(freshJob)
        def afterFresh = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        script.runLogsJsonFetch(staleJob)
        def afterStale = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        def cache = scriptStaticField('LOGS_JSON_SNAPSHOT') as Map

        then: 'the stale worker fetched but did not overwrite the fresh snapshot or clear its marker state'
        served.get() == 2
        afterFresh.count == 1
        afterStale.count == 1
        !cache.containsKey('fetchStartedAt')
    }

    def "a stale worker that finishes while its replacement is still pending leaves the replacement's marker"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> logsJsonWithJobs(1) }
        def virtualNow = new java.util.concurrent.atomic.AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        virtualNow.addAndGet(45000L)
        script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])
        def cache = scriptStaticField('LOGS_JSON_SNAPSHOT') as Map
        def marker = cache.fetchStartedAt

        when: 'the stale worker runs first, then another call reads'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def waiting = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: virtualNow.get()])

        then: 'the marker stands, so no third worker is queued'
        marker != null
        cache.fetchStartedAt == marker
        waiting.status == 'in_progress'
        runInMillisCalls.size() == 2
    }

    def "a scheduler failure rolls back the in-flight marker and surfaces as the tool's error"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new java.util.concurrent.atomic.AtomicInteger(0)
        hubGet.register('/logs/json') { params -> fetches.incrementAndGet(); logsJsonWithJobs(1) }
        def throwOnce = new java.util.concurrent.atomic.AtomicBoolean(true)
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            if (throwOnce.getAndSet(false)) throw new IllegalStateException('scheduler saturated')
            runInMillisCalls << call
        })

        when:
        def failed = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: 1234567890000L])
        def cache = scriptStaticField('LOGS_JSON_SNAPSHOT') as Map

        then: 'the failure is reported and no phantom worker is left in flight'
        failed.isError == true
        failed.error.contains('scheduler saturated')
        !cache.containsKey('fetchStartedAt')

        when: 'the next call schedules normally'
        def next = script.toolGetHubLogs([mode: 'scheduledJobs', __reqT0: 1234567890000L])

        then:
        next.status == 'in_progress'
        runInMillisCalls.size() == 1
        runInMillisCalls[0][1] == 'runLogsJsonFetch'
    }

    // -------- toolGetDebugLogs --------

    def "hub_get_logs returns recent entries with metadata"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 1234567880000L, level: 'info',  component: 'server', message: 'old'],
                [timestamp: 1234567890000L, level: 'error', component: 'rules',  message: 'boom', ruleId: '5', stackTrace: 'trace']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetDebugLogs([:])

        then:
        result.count == 2
        result.totalStored == 2
        result.entries[-1].message == 'boom'
        result.entries[-1].ruleId == '5'
        result.entries[-1].stackTrace == 'trace'
        result.currentLogLevel != null
    }

    @spock.lang.Unroll
    def "the MCP log lists a running legacy rule's own rows only while the engine is shown (shown=#shown)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = shown
        seedDebugLogHistory([
            entries: [
                [timestamp: 1234567880000L, level: 'error', component: 'rule', message: 'rule failed', ruleId: '5', ruleName: 'Old rule'],
                [timestamp: 1234567890000L, level: 'error', component: 'rm-interop', message: 'native', ruleId: '7']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        expect:
        script.toolGetDebugLogs([:]).entries*.message == messages
        script.toolGetLoggingStatus([:]).totalEntries == messages.size()

        where:
        shown | messages
        false | ['native']
        true  | ['rule failed', 'native']
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch returns recent entries with metadata (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        seedDebugLogHistory([
            entries: [
                [timestamp: 1234567880000L, level: 'info',  component: 'server', message: 'old'],
                [timestamp: 1234567890000L, level: 'error', component: 'rules',  message: 'boom', ruleId: '5', stackTrace: 'trace']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'mcp'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.count == 2
        inner.totalStored == 2
        inner.entries[-1].message == 'boom'

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs filters by level"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'debug', component: 'c', message: 'd1'],
                [timestamp: 2L, level: 'info',  component: 'c', message: 'i1'],
                [timestamp: 3L, level: 'error', component: 'c', message: 'e1']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetDebugLogs([level: 'error'])

        then:
        result.count == 1
        result.entries[0].message == 'e1'
    }

    def "hub_get_logs mcp takes minLevel and summary"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'debug', component: 'server', message: 'd1'],
                [timestamp: 2L, level: 'warn',  component: 'rules',  message: 'w1'],
                [timestamp: 3L, level: 'error', component: 'rules',  message: 'e1'],
                [timestamp: 4L, level: 'error', component: 'server', message: 'e2']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def rows = script.toolGetHubLogs([mode: 'mcp', minLevel: 'warn'])
        def summary = script.toolGetHubLogs([mode: 'mcp', minLevel: 'warn', summary: true, limit: 1])

        then:
        rows.entries*.message == ['w1', 'e1', 'e2']
        summary.totalStored == 4
        summary.matched == 3
        summary.byLevel == [warn: 1, error: 2]
        summary.bySource == [rules: 2, server: 1]
        !summary.containsKey('entries')
    }

    @spock.lang.Unroll
    def "hub_get_logs via dispatch returns an mcp summary (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info',  component: 'server', message: 'i1'],
                [timestamp: 2L, level: 'error', component: 'rules',  message: 'e1']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_get_logs', [mode: 'mcp', summary: true]))

        then:
        inner.matched == 2
        inner.byLevel == [info: 1, error: 1]
        inner.bySource == [rules: 1, server: 1]

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs filters by ruleId"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info', component: 'rules', message: 'r42a', ruleId: '42'],
                [timestamp: 2L, level: 'info', component: 'rules', message: 'r99',  ruleId: '99'],
                [timestamp: 3L, level: 'info', component: 'rules', message: 'r42b', ruleId: '42']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetDebugLogs([ruleId: '42'])

        then:
        result.count == 2
        result.entries*.message == ['r42a', 'r42b']
    }

    def "hub_get_logs filters by component substring"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info', component: 'server',      message: 's1'],
                [timestamp: 2L, level: 'info', component: 'rules',       message: 'r1'],
                [timestamp: 3L, level: 'info', component: 'rules-eval',  message: 'r2']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetDebugLogs([component: 'Rules'])

        then:
        result.count == 2
        result.entries*.message == ['r1', 'r2']
    }

    def "hub_get_logs caps at limit argument (most recent)"() {
        given:
        seedDebugLogHistory([
            entries: (1..10).collect { i ->
                [timestamp: i as Long, level: 'info', component: 'c', message: "m${i}".toString()]
            },
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetDebugLogs([limit: 3])

        then:
        result.count == 3
        result.entries*.message == ['m8', 'm9', 'm10']
        result.totalStored == 10
    }

    // -------- mcpLog per-entry payload cap (Q6-reserialize) --------

    def "mcpLog caps stored message at 500 chars and stackTrace at 1000"() {
        given: 'logLevel=debug so an error entry is retained, and an oversized payload'
        settingsMap.mcpLogLevel = 'debug'
        seedDebugLogHistory([entries: [], config: [logLevel: 'debug', maxEntries: 100]])

        when:
        script.mcpLog('error', 'server', 'x' * 2000, null, [stackTrace: 'z' * 5000])

        then: 'the stored entry is bounded at store time'
        def stored = script.getDebugLogEntries()[-1]
        stored.message.length() == 500
        stored.stackTrace.length() == 1000
    }

    def "mcpLog leaves a short message and absent stackTrace untouched"() {
        given:
        settingsMap.mcpLogLevel = 'debug'
        seedDebugLogHistory([entries: [], config: [logLevel: 'debug', maxEntries: 100]])

        when:
        script.mcpLog('error', 'server', 'short message')

        then:
        def stored = script.getDebugLogEntries()[-1]
        stored.message == 'short message'
        !stored.containsKey('stackTrace')
    }

    // -------- hub_delete_logs: the MCP log --------

    def "hub_get_logs mode=mcp reads level in any case"() {
        given:
        script.mcpLog('error', 'server', 'an error')
        script.mcpLog('warn', 'server', 'a warning')

        when:
        def lower = script.toolGetHubLogs([mode: 'mcp', level: 'error', limit: 0])
        def upper = script.toolGetHubLogs([mode: 'mcp', level: 'ERROR', limit: 0])

        then:
        lower.entries*.message == ['an error']
        upper.entries*.message == ['an error']
    }

    def "hub_get_logs mode=mcp filters by regex over component and message"() {
        given:
        settingsMap.mcpLogLevel = 'debug'
        script.mcpLog('error', 'server', 'Validation error in hub_get_logs')
        script.mcpLog('warn', 'write', 'hub_set_variable started')
        script.mcpLog('info', 'server', 'settings saved')

        expect:
        script.toolGetHubLogs([mode: 'mcp', limit: 0] + args).entries*.message == messages

        where:
        args                                                       || messages
        [pattern: 'VALIDATION']                                    || ['Validation error in hub_get_logs']
        [pattern: '^write$']                                       || ['hub_set_variable started']
        [patterns: ['validation', 'saved']]                        || ['Validation error in hub_get_logs', 'settings saved']
        [patterns: ['server', 'saved'], patternMode: 'all']        || ['settings saved']
        [pattern: 'VALIDATION', patterns: ['saved']]               || ['Validation error in hub_get_logs', 'settings saved']
        [pattern: 'server', patterns: ['hub_'], patternMode: 'all']  || ['Validation error in hub_get_logs']
        [pattern: 'hub_', level: 'warn']                           || ['hub_set_variable started']
        [pattern: 'no such line']                                  || []
        [pattern: 'error in\\x20hub_|\\07']                       || ['Validation error in hub_get_logs']
    }

    def "hub_get_logs with a list of modes applies pattern to the MCP log too"() {
        given:
        settingsMap.mcpLogLevel = 'debug'
        script.mcpLog('error', 'server', 'first line')
        script.mcpLog('error', 'server', 'second line')

        when:
        def result = script.toolGetHubLogs([mode: ['mcp'], pattern: 'second'])

        then:
        result.modes.mcp.entries*.message == ['second line']
    }

    def "hub_get_logs mode=mcp with a cursor pages every stored entry, not the default 50"() {
        given:
        seedDebugLogHistory([
            entries: (1..60).collect { [timestamp: it as Long, level: 'info', component: 'c', message: "m${it}".toString()] },
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        expect:
        script.toolGetHubLogs([mode: 'mcp']).count == 50
        script.toolGetHubLogs([mode: 'mcp', cursor: '']).count == 60
        script.toolGetHubLogs([mode: ['mcp', 'status']]).modes.mcp.count == 50
    }

    def "hub_get_logs mode=mcp with limit 0 returns every stored entry"() {
        given:
        seedDebugLogHistory([
            entries: (1..60).collect { [timestamp: it as Long, level: 'info', component: 'c', message: "m${it}".toString()] },
            config: [logLevel: 'info', maxEntries: 100]
        ])

        when:
        def all = script.toolGetHubLogs([mode: 'mcp', limit: 0])
        def some = script.toolGetHubLogs([mode: 'mcp', limit: 5])

        then:
        all.count == 60
        some.count == 5
    }

    def "hub_delete_logs mode=mcp clears loaded MCP history and reports the count"() {
        given: 'logLevel=debug so the post-clear confirmation mcpLog write is retained'
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info', component: 'c', message: 'a'],
                [timestamp: 2L, level: 'info', component: 'c', message: 'b']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolDeleteLogs([mode: 'mcp'])

        then:
        result.success == true
        result.clearedCount == 2
        hubGet.calls.empty

        and: 'the confirmation line is the only entry after the clear'
        script.getDebugLogEntries().size() == 1
        script.getDebugLogEntries()[0].message.contains('MCP log cleared (2 entries)')
    }

    @spock.lang.Unroll
    def "hub_delete_logs mode=mcp via dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        seedDebugLogHistory([
            entries: [[timestamp: 1L, level: 'info', component: 'c', message: 'a']],
            config: [logLevel: 'error', maxEntries: 100]
        ])

        when:
        def response = mcpDriver.callTool('hub_delete_logs', [mode: 'mcp'])

        then:
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        // The seeded entry plus this call's own "write started" audit record; its "finished"
        // record lands after the clear, and the clear's own info line is below the error level.
        inner.clearedCount == 2
        def left = script.getDebugLogEntries()
        left*.component == ['write']
        left[0].details.phase == 'finished'

        where:
        useGateways << [true, false]
    }

    def "hub_delete_logs mode=mcp before history loads reads nothing and leaves old lines unrecoverable"() {
        given: 'a fresh JVM whose MCP history has not been read back from the native log yet'
        seedDebugLogHistory([entries: [], config: [logLevel: 'error', maxEntries: 100]])
        def buffer = script.initDebugLogs()
        String oldGeneration = buffer.generation
        buffer.hydrated = false
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(["2026-04-19 10:00:00.000\tinfo\tapp|1|MCP|[MCP1] " + JsonOutput.toJson(
                [appId: '1', generation: oldGeneration, id: 'old-1', entry: [timestamp: 1L, level: 'info', component: 'c', message: 'stale']])])
        }

        when:
        def result = script.toolDeleteLogs([mode: 'mcp'])
        def callsAtClear = hubGet.calls.size()

        then:
        result.success == true
        result.clearedCount == null
        callsAtClear == 0
        script.getDebugLogEntries() == []
    }

    // -------- toolSetLogLevel --------

    def "hub_set_log_level throws for an invalid level"() {
        when:
        script.toolSetLogLevel([level: 'trace'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Invalid log level')
    }

    @spock.lang.Unroll
    def "hub_set_log_level via dispatch maps invalid-level IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_set_log_level', [level: 'trace'])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Invalid log level')

        where:
        useGateways << [true, false]
    }

    def "hub_set_log_level updates state + setting and returns previous level"() {
        given: 'prior log level is info and app.updateSetting routes through the shared TestChildApp stub'
        seedDebugLogHistory([entries: [], config: [logLevel: 'info', maxEntries: 100]])

        when:
        def result = script.toolSetLogLevel([level: 'warn'])

        then:
        result.success == true
        result.previousLevel == 'info'
        result.newLevel == 'warn'
        stateMap.debugLogs.config.logLevel == 'warn'
        sharedAppStub.settingsStore['mcpLogLevel'] == [type: 'enum', value: 'warn']
    }

    @spock.lang.Unroll
    def "hub_set_log_level via dispatch updates state + setting (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        seedDebugLogHistory([entries: [], config: [logLevel: 'info', maxEntries: 100]])

        when:
        def response = mcpDriver.callTool('hub_set_log_level', [level: 'warn'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.previousLevel == 'info'
        inner.newLevel == 'warn'
        stateMap.debugLogs.config.logLevel == 'warn'

        where:
        useGateways << [true, false]
    }

    // -------- toolGetLoggingStatus --------

    def "hub_get_logs(mode:status) reports counts by level + current config"() {
        given:
        seedDebugLogHistory([
            entries: [
                [timestamp: 100L, level: 'debug', component: 'c', message: 'd'],
                [timestamp: 200L, level: 'info',  component: 'c', message: 'i'],
                [timestamp: 300L, level: 'warn',  component: 'c', message: 'w1'],
                [timestamp: 400L, level: 'warn',  component: 'c', message: 'w2'],
                [timestamp: 500L, level: 'error', component: 'c', message: 'e']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetLoggingStatus([:])

        then:
        result.totalEntries == 5
        result.entriesByLevel.debug == 1
        result.entriesByLevel.info == 1
        result.entriesByLevel.warn == 2
        result.entriesByLevel.error == 1
        result.currentLogLevel == 'debug'
        result.availableLevels == ['debug', 'info', 'warn', 'error']
        result.oldestEntry != null
        result.newestEntry != null
    }

    @spock.lang.Unroll
    def "hub_get_logs(mode:status) via dispatch reports counts by level + current config (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        seedDebugLogHistory([
            entries: [
                [timestamp: 100L, level: 'debug', component: 'c', message: 'd'],
                [timestamp: 200L, level: 'info',  component: 'c', message: 'i'],
                [timestamp: 300L, level: 'warn',  component: 'c', message: 'w1'],
                [timestamp: 400L, level: 'warn',  component: 'c', message: 'w2'],
                [timestamp: 500L, level: 'error', component: 'c', message: 'e']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def response = mcpDriver.callTool('hub_get_logs', [mode: 'status'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.totalEntries == 5
        inner.entriesByLevel.debug == 1
        inner.entriesByLevel.warn == 2
        inner.currentLogLevel == 'debug'

        where:
        useGateways << [true, false]
    }

    def "hub_get_logs(mode:status) handles empty buffer"() {
        when:
        def result = script.toolGetLoggingStatus([:])

        then:
        result.totalEntries == 0
        result.oldestEntry == null
        result.newestEntry == null
    }

    def "hub_get_logs(mode:status) omits updateAvailable when the stored flag is stale, surfaces it when a newer version is known"() {
        given:
        stateMap.updateCheck = [latestVersion: "0.0.1", updateAvailable: true]   // older than installed, stale true

        when:
        def result = script.toolGetLoggingStatus([:])

        then:
        !result.containsKey('updateAvailable')

        when: "the update check records a genuinely newer version"
        script.handleUpdateCheckResponse([status: 200, data: '{"version":"999.0.0"}'], null)
        def result2 = script.toolGetLoggingStatus([:])

        then:
        result2.updateAvailable == "999.0.0"
    }

    // get_rule_diagnostics is in the DIAGNOSTICS gateway, covered by
    // ToolManageDiagnosticsSpec rather than this spec.
}
