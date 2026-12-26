package server

import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Unroll
import support.NetworkUtilsMock
import support.TestChildApp
import support.TestDevice
import support.TestHub
import support.TestLocation
import support.ToolSpecBase

/**
 * Spec for the hub_manage_diagnostics gateway tools (libraries/mcp-diagnostics-lib.groovy):
 *
 * - toolGetHubPerformance   -> hub_get_metrics
 * - toolGetMemoryHistory    -> hub_get_memory_history
 * - toolForceGarbageCollection -> hub_call_gc
 * - toolDeviceHealthCheck   -> hub_get_device_health (incl. the Troubleshooting Center:
 *                              includeTroubleshooting, resolvedSinceHours; a call with no
 *                              option is refused, and the removed staleHours, includeHealthy
 *                              and cursor arguments are refused with a pointer)
 * - toolGetRuleDiagnostics  -> hub_get_custom_rule (detailed=true)
 * - toolGetZwaveDetails     -> hub_get_radio_details (radio=zwave)
 * - toolGetZigbeeDetails    -> hub_get_radio_details (radio=zigbee)
 * - toolListCapturedStates  -> hub_list_captured_states
 * - toolDeleteCapturedState -> hub_delete_captured_state (stateId omitted = delete ALL)
 *
 * Mocking strategy (see docs/testing.md):
 *   - hubInternalGet      -> HarnessSpec's hubGet.register(path) closures
 *   - hubInternalPost     -> stubbed per-test on script.metaClass
 *   - downloadHubFile /
 *     uploadHubFile       -> stubbed per-test on script.metaClass
 *   - location.hub        -> appExecutor.getLocation() returns sharedLocation;
 *                            individual tests set `sharedLocation.hub = new
 *                            TestHub(zwaveVersion: ..., uptime: ...)` to drive
 *                            location.hub reads. TestLocation's `hub` field
 *                            must be typed Hub (not Object) because
 *                            Location.getHub()'s declared return type is Hub —
 *                            Groovy's override check rejects `def hub`.
 *
 * NOTE on hub_delete_captured_state: the current server source
 * (hubitat-mcp-server.groovy) does not gate this on confirm=true — issue #74
 * lists it as "test confirm gating" but the dispatch is direct through
 * deleteCapturedState(stateId) when a stateId is supplied and
 * clearAllCapturedStates() when it is omitted (no-ID = delete all, per the
 * verb vocabulary). Tests here pin the existing no-confirm behaviour; adding
 * a confirm gate would be a separate design change.
 */
class ToolManageDiagnosticsSpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()
    @Shared private TestChildApp captureApp = new TestChildApp(id: 402L)

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
        appExecutor.getApp() >> captureApp
    }

    def cleanup() {
        sharedLocation.hub = null
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches fixed now()
    }

    // -------- toolGetHubPerformance (hub_get_metrics) --------

    def "hub_get_metrics throws when the Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_metrics', [:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    def "hub_get_metrics snapshots memory/temp/db and records a CSV row"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 172800G)  // 2 days
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '123456' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '45.5' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '20' }

        and: 'no existing CSV history on disk'
        script.metaClass.downloadHubFile = { String fileName -> null }

        and: 'uploadHubFile captures what we would have written'
        def uploaded = [:]
        script.metaClass.uploadHubFile = { String fileName, byte[] content ->
            uploaded[fileName] = new String(content, 'UTF-8')
        }

        when: 'recordSnapshot=true exercises the CSV-recording path (default is read-only now)'
        def result = script.toolGetHubPerformance([recordSnapshot: true])

        then:
        result.current.freeMemoryKB == 123456L
        result.current.internalTempC == 45.5
        result.current.databaseSizeMB == 20L
        result.current.uptimeSeconds == 172800G
        result.current.uptimeFormatted == '2d 0h 0m'
        result.historyFile == 'mcp-performance-history.csv'
        result.trendPointsAvailable == 1

        and: 'the CSV snapshot was written to File Manager'
        uploaded['mcp-performance-history.csv']?.readLines()?.first() == 'timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds'
        uploaded['mcp-performance-history.csv']?.contains('123456')
    }

    @spock.lang.Unroll
    def "hub_get_metrics via dispatch snapshots memory/temp/db (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 172800G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '123456' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '45.5' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '20' }
        hubGet.register('/hub/advanced/databaseAlertThreshold') { params -> '300' }
        hubGet.register('/hub/cpuInfo') { params -> 'Processors 2\nLoad Average 0.71923828125\n' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params -> 'Name,Size,Rows\nFINGERPRINT,112243,1385\nHUB_VAR,0,0\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when: 'recordSnapshot=true exercises the CSV-recording dispatch path (default is read-only now)'
        def response = mcpDriver.callTool('hub_get_metrics', [recordSnapshot: true, includeTableRowCounts: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.current.freeMemoryKB == 123456L
        inner.current.internalTempC == 45.5
        inner.current.uptimeFormatted == '2d 0h 0m'
        inner.current.cpuLoad1min == 0.71923828125
        inner.current.cpuCount == 2
        inner.current.databaseAlertThresholdMB == 300
        inner.tableRowCounts == [[name: 'FINGERPRINT', sizeBytes: 112243, rows: 1385]]
        inner.tablesEmpty == 1
        inner.trendPointsAvailable == 1

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_metrics via dispatch maps Read-master-disabled IAE to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = false

        when:
        def response = mcpDriver.callTool('hub_get_metrics', [:])

        then:
        response.error == null
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Read tools are disabled')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_get_metrics warns on a database over the hub's own alert threshold: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> size }
        if (threshold != null) hubGet.register('/hub/advanced/databaseAlertThreshold') { params -> threshold }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: false])

        then:
        result.current.databaseAlertThresholdMB == thresholdMB
        (result.current.databaseWarning ?: '').contains(warning)
        result.current.containsKey('databaseWarning') == (warning != '')

        where:
        label                     | size  | threshold || thresholdMB   | warning
        'above the threshold'     | '301' | '300'     || 300L          | "LARGE DATABASE: 301 MB, over the hub's 300 MB alert threshold"
        'at the threshold'        | '300' | '300'     || 300L          | ''
        'below the threshold'     | '11'  | '300'     || 300L          | ''
        'threshold unreadable'    | '900' | null      || 'unavailable' | ''
        'empty threshold reply'   | '900' | ''        || 'unavailable' | ''
        'zero threshold'          | '900' | '0'       || 'unavailable' | ''
        'non-numeric threshold'   | '900' | 'n/a'     || 'unavailable' | ''
    }

    def "hub_get_metrics reports the hub's CPU load averages and processor count"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/cpu5min') { params -> '1.02' }
        hubGet.register('/hub/cpuInfo') { params -> 'Processors 2\nLoad Average 0.71923828125\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when: 'cpu15min is left unstubbed, standing in for a failed read'
        def result = script.toolGetHubPerformance([:])

        then:
        result.current.cpuLoad1min == 0.71923828125G
        result.current.cpuLoad5min == 1.02G
        result.current.cpuLoad15min == 'unavailable'
        result.current.cpuCount == 2L
        !hubGet.calls*.path.contains('/hub/advanced/cpu1min')

        and: 'the table row counts are opt-in'
        !result.containsKey('tableRowCounts')
        !result.containsKey('tablesEmpty')
    }

    def "includeTableRowCounts lists the tables with rows in the hub's order and counts the empty ones"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params ->
            'Name,Size,Rows\nFINGERPRINT,112243,1385\nCOMMAND,94415,1217\nbroken line\nDEVICE_ATTR,0,0\nHUB_VAR,0,0\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then:
        result.tableRowCounts == [[name: 'FINGERPRINT', sizeBytes: 112243L, rows: 1385L], [name: 'COMMAND', sizeBytes: 94415L, rows: 1217L]]
        result.tablesEmpty == 2
        result.tableRowsSkipped == 1
    }

    def "an unreadable table list reads unavailable"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then: 'with the reason'
        result.tableRowCounts == 'unavailable'
        !result.containsKey('tablesEmpty')
        result.tableRowCountsNote.startsWith("The hub's table list could not be read: Unstubbed hubInternalGet: /hub/advanced/getTableRowCounts")
    }

    @spock.lang.Unroll
    def "hub_get_metrics refuses a non-boolean #flag before reading the hub"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetHubPerformance([(flag): value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "${flag} must be true or false (got '${value}')."
        hubGet.calls.empty

        where:
        flag                    | value
        'includeTableRowCounts' | 'true'
        'recordSnapshot'        | 1
    }

    def "a table list whose every line is unreadable reads unavailable, counting the skipped lines"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params -> 'Name,Size,Rows\nFINGERPRINT,big,many\nCOMMAND\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then:
        result.tableRowCounts == 'unavailable'
        result.tableRowsSkipped == 2
        result.tableRowCountsNote == "None of the 2 lines of the hub's table list could be read as a table with a size and a row count."
        !result.containsKey('tablesEmpty')
    }

    @spock.lang.Unroll
    def "an empty or tableless getTableRowCounts reply reads unavailable: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params -> body }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then:
        result.tableRowCounts == 'unavailable'
        !result.containsKey('tablesEmpty')
        !result.containsKey('tableRowsSkipped')
        result.tableRowCountsNote.contains(note)

        where:
        label         | body                    || note
        'empty body'  | ''                      || "its first line was: ''"
        'header only' | 'Name,Size,Rows\n'      || 'names no tables'
        'no tables'   | '<html>error</html>\n'  || "its first line was: '<html>error</html>'"
    }

    def "getTableRowCounts columns are found by header name, in any order and case"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params -> 'name, ROWS ,Size\nFINGERPRINT,1385,112243\n\nHUB_VAR,0,0\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then:
        result.tableRowCounts == [[name: 'FINGERPRINT', sizeBytes: 112243L, rows: 1385L]]
        result.tablesEmpty == 1
        !result.containsKey('tableRowsSkipped')
        !result.containsKey('tableRowCountsNote')
    }

    def "an unrecognised getTableRowCounts header reads unavailable and names its first line, cut at 80 characters"() {
        given:
        String header = 'Table,Bytes,Count,' + ('x' * 100)
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '11' }
        hubGet.register('/hub/advanced/getTableRowCounts') { params -> header + '\nFINGERPRINT,112243,1385\n' }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([includeTableRowCounts: true])

        then:
        result.tableRowCounts == 'unavailable'
        result.tableRowCountsNote == "The hub's table list did not start with a Name, Size, Rows header; its first line was: '${header.take(80)}...'"
    }

    @spock.lang.Unroll
    def "empty CPU replies read unavailable: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '200000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '40' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '' }
        hubGet.register('/hub/advanced/cpu5min') { params -> '' }
        hubGet.register('/hub/cpuInfo') { params -> cpuInfo }
        script.metaClass.downloadHubFile = { String fileName -> null }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([:])

        then:
        result.current.cpuCount == count
        result.current.cpuLoad1min == load
        result.current.cpuLoad5min == 'unavailable'
        result.current.databaseSizeMB == 'unavailable'
        !result.current.containsKey('databaseWarning')

        where:
        label                  | cpuInfo               || count         | load
        'empty cpuInfo'        | ''                    || 'unavailable' | 'unavailable'
        'no Processors line'   | 'Load Average 0.12\n' || 'unavailable' | 0.12G
        'no Load Average line' | 'Processors 4\n'      || 4L            | 'unavailable'
    }

    def "the memory and temperature readings carry no locally picked limit; the hub's own alerts come with them"() {
        given: 'a hub low on memory and hot, with its own low-memory alert firing'
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 3600G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '40000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '75' }
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> 'Date/time,Free OS,5m CPU avg\n2026-04-19 10:00,40000,0.5\n' }
        def alerts = [alertItems: [[key: 'HUB_LOW_MEMORY', message: '<b>Hub is low on memory</b>', dismissible: false]]]
        hubGet.register('/hub2/hubData') { params -> groovy.json.JsonOutput.toJson([version: '2.5.3.161', alerts: alerts]) }
        hubGet.register('/hub/alertsJson') { params -> groovy.json.JsonOutput.toJson(alerts) }
        script.metaClass.downloadHubFile = { String fileName -> null }

        when:
        def metrics = script.toolGetHubPerformance([:])
        def info = script.toolGetHubInfo([:])
        def history = script.toolGetMemoryHistory([:])

        then:
        [metrics.current, info, history.summary].every { Map part -> !part.keySet().any { it ==~ /(memory|temperature)(Warning|Note)/ } }
        metrics.current.internalTempC == 75L
        metrics.healthAlerts.active == ['HUB_LOW_MEMORY']
        info.activeAlerts == [[key: 'HUB_LOW_MEMORY', message: 'Hub is low on memory']]
        history.activeAlerts == info.activeAlerts
    }

    def "activeAlerts is empty when nothing fires and unavailable when the hub's alerts cannot be read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> 'Date/time,Free OS,5m CPU avg\n2026-04-19 10:00,40000,0.5\n' }

        expect: 'no reply from /hub/alertsJson'
        script.toolGetMemoryHistory([:]).activeAlerts == 'unavailable'
        script._activeHubAlerts([alertItems: []]) == []
        script._activeHubAlerts([alertItems: [[key: 'A', message: 'x'], [message: 'no key'], [key: 'A', message: 'x']]]) == [[key: 'A', message: 'x']]
    }

    def "hub_get_metrics respects recordSnapshot=false (no CSV write)"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '50' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '100' }
        def downloadCalled = false
        script.metaClass.downloadHubFile = { String fileName -> downloadCalled = true; null }
        def uploadCalled = false
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> uploadCalled = true }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: false])

        then: 'the CSV read still runs (trend points come from prior runs), but no write'
        downloadCalled
        !uploadCalled
        result.trendPointsAvailable == 0
        result.trendNote.contains('recordSnapshot=true')
    }

    @spock.lang.Unroll
    def "the trend note reads the history file: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '50' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '100' }
        script.metaClass.downloadHubFile = { String fileName -> (['timestamp,freeMemoryKB,internalTempC,databaseSizeKB,uptimeSeconds'] + rows).join('\n').getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: false])

        then:
        result.trends.size() == points
        (result.trendNote ?: '').contains(note)
        result.trendRowsSkipped == skipped

        where:
        label                     | rows                                                        || points | note                             | skipped
        'a fresh point'           | ["${1234567890000L - 60000L},100000,50.0,30,600"]            || 1      | ''                               | null
        'a point over a day old'  | ["${1234567890000L - 90000000L},100000,50,30,600"]           || 1      | 'The newest trend point is from' | null
        'only unreadable rows'    | ['notatime,1,2,3,4', 'short,row']                           || 0      | 'could not be read'              | 2
        'a bad row among good'    | ['notatime,1,2,3,4', "${1234567890000L - 60000L},1,2,3,4"]   || 1      | ''                               | 1
    }

    def "unreadable history rows do not use up trendPoints"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '50' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '100' }
        def rows = (1..4).collect { "${1234567890000L - (5 - it) * 1000L},${it},2,3,4".toString() } + ['junk', 'more junk']
        script.metaClass.downloadHubFile = { String fileName -> (['timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds'] + rows).join('\n').getBytes('UTF-8') }

        when:
        def result = script.toolGetHubPerformance([trendPoints: 2])

        then:
        result.trends*.freeMemoryKB == [3, 4]
        result.trendRowsSkipped == 2
        result.trendPointsAvailable == 6
    }

    @Unroll
    def "hub_get_metrics never overwrites a file that is not its trend history: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '50' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '100' }
        def uploads = 0
        script.metaClass.downloadHubFile = { String fileName -> text.getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> uploads++ }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: true])

        then:
        uploads == written
        (result.success == false) == (written == 0)
        (result.error ?: '').contains('does not start with the trend history header') == (written == 0)

        where:
        label             | text                || written
        'one line'        | 'my notes'          || 0
        'several lines'   | 'my notes\nline two' || 0
        'an empty file'   | ''                  || 1
        'a blank file'    | '\n'               || 1
    }

    def "a full trend history drops its oldest row for the new point"() {
        given: '500 rows on file'
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        long t = 1234567890000L
        List rows = (1..500).collect { "${t - (501 - it) * 1000L},${it},2,3,4".toString() }
        String saved = null
        script.metaClass.downloadHubFile = { String fileName -> (['timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds'] + rows).join('\n').getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> saved = new String(content, 'UTF-8') }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: true])

        then:
        List kept = saved.readLines().drop(1)
        kept.size() == 500
        kept[0] == rows[1]
        kept[-1].startsWith("${t},100000,")
        result.trendPointsAvailable == 500
        result.trends[-1].freeMemoryKB == 100000
    }

    @Unroll
    def "hub_get_metrics says when a snapshot was not saved and keeps the history on file: #label"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        def uploads = 0
        script.metaClass.downloadHubFile = { String fileName ->
            if (readFailure) throw readFailure
            "timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds\n${1234567890000L - 60000L},1,2,3,4\n".toString().getBytes('UTF-8')
        }
        script.metaClass.uploadHubFile = { String fileName, byte[] content ->
            uploads++
            if (writeFails) throw new java.nio.file.FileSystemException('disk full')
        }

        when:
        def response = mcpDriver.callTool('hub_get_metrics', [recordSnapshot: true])
        def inner = mcpDriver.parseInner(response)

        then: 'a missing file is an empty history; an unreadable one is left alone'
        (response.result.isError == true) == (error != null)
        inner.current.freeMemoryKB == 100000
        inner.trendPointsAvailable == available
        uploads == written
        error == null ? !inner.containsKey('error') : (inner.success == false && inner.error.contains(error) && inner.note.contains('recordSnapshot=true'))
        (inner.trendNote ?: '').contains('could not be read') == (available == null)

        where:
        label                 | readFailure                                                   | writeFails || written | available | error
        'the write fails'     | null                                                          | true       || 1       | 1         | 'disk full'
        'the read fails'      | new java.nio.file.FileSystemException('denied')               | false      || 0       | null      | 'history file is unchanged'
        'there is no file yet' | new java.nio.file.NoSuchFileException('mcp-performance-history.csv') | false || 1  | 1         | null
    }

    def "a plain hub_get_metrics read succeeds when the trend history cannot be read"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        script.metaClass.downloadHubFile = { String fileName -> throw new java.nio.file.FileSystemException('denied') }

        when:
        def response = mcpDriver.callTool('hub_get_metrics', [:])
        def inner = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        !inner.containsKey('success')
        !inner.containsKey('error')
        inner.current.freeMemoryKB == 100000
        inner.trendNote.contains('could not be read')
    }

    @Unroll
    def "hub_get_metrics refuses trendPoints=#value before reading anything"() {
        given:
        settingsMap.enableRead = true

        when:
        script.toolGetHubPerformance([trendPoints: value])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('trendPoints must be a whole number of 1 or more')
        hubGet.calls.empty

        where:
        value << ['5', 'abc', 0, -5, 2.5G]
    }

    def "a trend point recorded while a reading failed is marked incomplete"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(uptime: 0G)
        hubGet.register('/hub/advanced/freeOSMemory') { params -> '100000' }
        hubGet.register('/hub/advanced/internalTempCelsius') { params -> '50' }
        hubGet.register('/hub/advanced/databaseSize') { params -> '100' }
        script.metaClass.downloadHubFile = { String fileName -> (['timestamp,freeMemoryKB,internalTempC,databaseSizeMB,uptimeSeconds',
            "${1234567890000L - 60000L},unavailable,50,30,600", "${1234567890000L - 30000L},1,2,3,4"]).join('\n').getBytes('UTF-8') }
        script.metaClass.uploadHubFile = { String fileName, byte[] content -> }

        when:
        def result = script.toolGetHubPerformance([recordSnapshot: false])

        then:
        result.trends*.incomplete == [true, null]
    }

    def "a hub reading is a number when it is one, else its text"() {
        expect:
        script._hubNumber(raw) == value

        where:
        raw       || value
        '42'      || 42L
        ' 42.5 '  || 42.5G
        ''        || ''
        null      || null
        'abc'     || 'abc'
    }

    // -------- toolGetMemoryHistory --------

    def "hub_get_memory_history throws when the Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_memory_history', [:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    def "hub_get_memory_history parses CSV rows and computes summary"() {
        given:
        settingsMap.enableRead = true
        def csv = [
            'Date/time,Free OS,5m CPU avg,Total Java,Free Java,Direct Java',
            '2026-04-19 10:00,200000,0.5,500000,100000,2000',
            '2026-04-19 10:05,150000,0.6,500000, 90000,2100',
            '2026-04-19 10:10,100000,0.9,500000, 80000,2200'
        ].join('\n')
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> csv }

        when:
        def result = script.toolGetMemoryHistory([:])

        then:
        result.entries.size() == 3
        result.entries[0] == [timestamp: '2026-04-19 10:00', freeMemoryKB: 200000L, cpuLoad5min: 0.5G, totalJavaKB: 500000L, freeJavaKB: 100000L, directJavaKB: 2000L]
        result.summary.totalEntries == 3
        result.summary.currentMemoryKB == 100000
        result.summary.minMemoryKB == 100000
        result.summary.maxMemoryKB == 200000
        result.summary.avgMemoryKB == 150000
        result.summary.totalJavaKB == 500000
        result.summary.freeJavaKB == 80000
        result.summary.directJavaKB == 2200
        result.summary.directJavaMinKB == 2000
        result.summary.directJavaMaxKB == 2200
    }

    @spock.lang.Unroll
    def "hub_get_memory_history via dispatch parses CSV + summary (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        def csv = [
            'Date/time,Free OS,5m CPU avg,Total Java,Free Java,Direct Java',
            '2026-04-19 10:00,200000,0.5,500000,100000,2000',
            '2026-04-19 10:10,100000,0.9,500000, 80000,2200'
        ].join('\n')
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> csv }

        when:
        def response = mcpDriver.callTool('hub_get_memory_history', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.entries.size() == 2
        inner.summary.totalEntries == 2
        inner.summary.currentMemoryKB == 100000

        where:
        useGateways << [true, false]
    }

    def "hub_get_memory_history finds its columns by header name, in any order"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params ->
            'Date/time,5m CPU avg,Added column,Free Java,Free OS\n2026-04-19 10:00,1.35,7,900,30000\n'
        }

        expect:
        script.toolGetMemoryHistory([:]).entries == [[timestamp: '2026-04-19 10:00', freeMemoryKB: 30000L, cpuLoad5min: 1.35G, freeJavaKB: 900L]]
    }

    def "via dispatch hub_get_memory_history fails, naming the first line, when the hub's header is not recognised"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> '2026-04-19 10:00,30000,0.5\n2026-04-19 10:05,30000,0.5\n' }

        when:
        def response = mcpDriver.callTool('hub_get_memory_history', [:])
        def inner = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        inner.success == false
        inner.error.contains("its first line was: '2026-04-19 10:00,30000,0.5'")
    }

    def "hub_get_memory_history applies limit to entries but keeps summary on full set"() {
        given:
        settingsMap.enableRead = true
        def rows = (1..10).collect { i -> "2026-04-19 10:0${i},${100000 + i * 1000},0.${i}".toString() }
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params ->
            (['Date/time,Free OS,5m CPU avg'] + rows).join('\n')
        }

        when:
        def result = script.toolGetMemoryHistory([limit: 3])

        then:
        result.entries.size() == 3
        result.summary.totalEntries == 10
        result.summary.truncated == true
        result.summary.showing.contains('3 of 10')
    }

    @Unroll
    def "via dispatch hub_get_memory_history refuses limit=#value before reading anything"() {
        given:
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_memory_history', [limit: value])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('limit must be a whole number of 0 or more')
        hubGet.calls.empty

        where:
        value << ['5', 'abc', -1, 1.5G]
    }

    def "hub_get_memory_history limit 0 returns every entry"() {
        given:
        settingsMap.enableRead = true
        def rows = (1..120).collect { i -> "2026-04-19 10:0${i},${100000 + i},0.1".toString() }
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> (['Date/time,Free OS,5m CPU avg'] + rows).join('\n') }

        expect:
        script.toolGetMemoryHistory([limit: 0]).entries.size() == 120
        script.toolGetMemoryHistory([:]).entries.size() == 100
    }

    def "hub_get_memory_history handles empty response"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/advanced/freeOSMemoryHistory') { params -> null }
        hubGet.register('/hub/alertsJson') { params -> groovy.json.JsonOutput.toJson([alertItems: [[key: 'HUB_LOW_MEMORY', message: 'Hub is low on memory']]]) }

        when:
        def result = script.toolGetMemoryHistory([:])

        then:
        result.entries == []
        result.summary.message.contains('No memory history')
        result.activeAlerts == [[key: 'HUB_LOW_MEMORY', message: 'Hub is low on memory']]
    }

    // -------- toolForceGarbageCollection --------

    def "hub_call_gc throws when the Write master is disabled"() {
        given: 'hub_call_gc is a write (not in getReadOnlyToolNames), so the Write master gates it'
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_call_gc', [:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_call_gc returns the hub's answer and reads no operating-system memory"() {
        given:
        hubGet.register('/hub/forceGC') { params -> '{"message":"DONE"}' }

        when:
        def result = script.toolForceGarbageCollection([:])

        then:
        hubGet.calls*.path == ['/hub/forceGC']
        result.keySet() == ['success', 'reply', 'timestamp', 'note'] as Set
        result.success == true
        result.reply == 'DONE'
        result.note.contains('freeJavaKB in hub_get_memory_history')
    }

    @spock.lang.Unroll
    def "hub_call_gc via dispatch returns the hub's answer (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/forceGC') { params -> '{"message":"DONE"}' }

        when:
        def response = mcpDriver.callTool('hub_call_gc', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.reply == 'DONE'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_call_gc reports a failure when the hub answers '#body'"() {
        given:
        hubGet.register('/hub/forceGC') { params -> body }

        when:
        def result = script.toolForceGarbageCollection([:])

        then:
        result.success == false
        result.reply == reply
        result.error == "The hub did not confirm the garbage collection: ${shown}"

        where:
        body                  || reply            | shown
        ''                    || ''               | 'empty reply'
        '{"message":"BUSY"}'  || 'BUSY'           | 'BUSY'
        '<html>Login</html>'  || '<html>Login</html>' | '<html>Login</html>'
    }

    def "hub_call_gc is an error result when the request fails"() {
        given:
        hubGet.register('/hub/forceGC') { params -> throw new RuntimeException('Read timed out') }

        when:
        def response = mcpDriver.callTool('hub_call_gc', [:])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error == 'The garbage collection request failed: Read timed out'
        inner.note.contains('Calling again is safe')
    }

    // -------- toolDeviceHealthCheck --------

    @Unroll
    def "hub_get_device_health with no option is refused with the stale-device routes, with no hub read: #label"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 1, name: 'Fresh', label: 'Fresh Sensor')]

        when:
        script.toolDeviceHealthCheck(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.startsWith('No check was requested.')
        ex.message.contains('hub_list_devices(staleHours=')
        ex.message.contains('includeTroubleshooting: true')
        ex.message.contains('pingGateway')
        hubGet.calls.isEmpty()

        where:
        label            | args
        'no arguments'   | [:]
        'every option off' | [pingHosts: [], pingGateway: false, speedtest: false, identifyHub: false, includeTroubleshooting: false]
        'pingCount only' | [pingCount: 2]
    }

    @Unroll
    def "hub_get_device_health via dispatch with no option is an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_get_device_health', [:])

        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.error.contains('No check was requested')
        inner.error.contains('hub_list_devices(staleHours=')
        hubGet.calls.isEmpty()

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_get_device_health refuses the removed #name argument before any hub call, with its pointer (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub/advanced/blinkLED') { params -> 'true' }

        when: 'a probe rides along, so a call that got through would have blinked the LED'
        def response = mcpDriver.callTool('hub_get_device_health', [(name): value, identifyHub: true])

        then:
        response.result.isError == true
        def error = mcpDriver.parseInner(response).error
        error.contains("Unknown hub_get_device_health argument: ${name}")
        error.contains('hub_list_devices(staleHours=N)') == staleHint
        error.contains('troubleshootingCursor (with includeTroubleshooting: true)') == !staleHint
        hubGet.calls.isEmpty()

        where:
        name             | value | useGateways || staleHint
        'staleHours'     | 24    | true        || true
        'includeHealthy' | true  | true        || true
        'cursor'         | ''    | true        || false
        'staleHours'     | 24    | false       || true
        'includeHealthy' | true  | false       || true
        'cursor'         | ''    | false       || false
    }

    def "staleHours and cursor together get both pointers"() {
        when:
        script.executeTool('hub_get_device_health', [staleHours: 24, cursor: '', identifyHub: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Unknown hub_get_device_health arguments: cursor, staleHours')
        ex.message.contains('hub_list_devices(staleHours=N)')
        ex.message.contains('troubleshootingCursor')
        hubGet.calls.isEmpty()
    }

    def "an unrelated unknown hub_get_device_health argument is refused without the stale-device note"() {
        when:
        script.executeTool('hub_get_device_health', [pingHost: '10.0.0.1'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Unknown hub_get_device_health argument: pingHost')
        !ex.message.contains('hub_list_devices')
        hubGet.calls.isEmpty()
    }

    def "hub_get_device_health pingHosts: happy + failure paths populate pingResults"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['192.168.1.1'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0, rttAvg: 1.2, rttMin: 1.0, rttMax: 1.5]
        network.pingResponses['192.0.2.1'] = [packetsTransmitted: 3, packetsReceived: 0, packetLoss: 100, rttAvg: 0.0, rttMin: 0.0, rttMax: 0.0]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['192.168.1.1', '192.0.2.1']])

        then:
        network.pingCalls == [[ipAddress: '192.168.1.1', count: 3], [ipAddress: '192.0.2.1', count: 3]]
        result.pingResults.size() == 2
        result.pingResults[0].ipAddress == '192.168.1.1'
        result.pingResults[0].reachable == true
        result.pingResults[0].rttAvg == 1.2
        result.pingResults[0].packetLoss == 0
        result.pingResults[1].ipAddress == '192.0.2.1'
        result.pingResults[1].reachable == false
        result.pingResults[1].packetLoss == 100

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: invalid IPv4 strings short-circuit without calling NetworkUtils"() {
        given:
        def network = new NetworkUtilsMock()
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['not-an-ip', '1.2.3', '999.999.999.999.x', '999.999.999.999', '256.0.0.1']])

        then:
        network.pingCalls.isEmpty()
        result.pingResults.size() == 5
        result.pingResults.every { it.reachable == false }
        result.pingResults.every { it.error.contains('dotted-quad') && it.error.contains('hostnames not supported') }

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: trims whitespace before validation and echo"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['  10.0.0.1  ', '  bad host  ']])

        then:
        network.pingCalls*.ipAddress == ['10.0.0.1']
        result.pingResults*.ipAddress == ['10.0.0.1', 'bad host']

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: null and non-string entries report a distinct error"() {
        given:
        def network = new NetworkUtilsMock()
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: [null, 12345, ['nested']]])

        then:
        network.pingCalls.isEmpty()
        result.pingResults.size() == 3
        result.pingResults.every { it.reachable == false && it.error == 'missing or non-string host' }

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: pingCount is forwarded to NetworkUtils"() {
        given:
        def network = new NetworkUtilsMock()
        network.install()

        when:
        script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1'], pingCount: 5])

        then:
        network.pingCalls == [[ipAddress: '10.0.0.1', count: 5]]

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: NetworkUtils exception is captured in pingResults"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = new RuntimeException('boom')
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1']])

        then:
        result.pingResults.size() == 1
        result.pingResults[0].reachable == false
        result.pingResults[0].error == 'boom'
        result.pingResults[0].errorType == 'other'

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: errorType discriminates UnknownHostException, SocketException, SecurityException"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = new java.net.UnknownHostException('no dns')
        network.pingResponses['10.0.0.2'] = new java.net.SocketException('Network is unreachable')
        network.pingResponses['10.0.0.3'] = new SecurityException('blocked')
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1', '10.0.0.2', '10.0.0.3']])

        then:
        result.pingResults*.errorType == ['unknown_host', 'socket', 'security']
        result.pingResults.every { it.reachable == false }

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: omitted pingCount forwards 3 to NetworkUtils"() {
        given:
        def network = new NetworkUtilsMock()
        network.install()

        when:
        script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1']])

        then:
        network.pingCalls == [[ipAddress: '10.0.0.1', count: 3]]

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: mixed valid and invalid hosts preserve input order"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0, rttAvg: 1.0, rttMin: 1.0, rttMax: 1.0]
        network.pingResponses['10.0.0.2'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0, rttAvg: 2.0, rttMin: 2.0, rttMax: 2.0]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1', 'garbage', '10.0.0.2']])

        then:
        network.pingCalls*.ipAddress == ['10.0.0.1', '10.0.0.2']
        result.pingResults*.ipAddress == ['10.0.0.1', 'garbage', '10.0.0.2']
        result.pingResults[0].reachable == true
        result.pingResults[1].reachable == false
        result.pingResults[1].error.contains('dotted-quad')
        result.pingResults[2].reachable == true

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: null PingData is treated as unreachable with transmitted defaulted to count"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = { ip, n -> null }
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1'], pingCount: 4])

        then:
        result.pingResults.size() == 1
        result.pingResults[0].reachable == false
        result.pingResults[0].packetsTransmitted == 4
        result.pingResults[0].packetsReceived == 0

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: zero packetsTransmitted from platform is preserved (not coerced to count)"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = [packetsTransmitted: 0, packetsReceived: 0, packetLoss: 100]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['10.0.0.1'], pingCount: 5])

        then:
        result.pingResults[0].packetsTransmitted == 0
        result.pingResults[0].reachable == false

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: rejects more than 5 hosts and pingCount out of range"() {
        when:
        script.toolDeviceHealthCheck([pingHosts: ['1.1.1.1','2.2.2.2','3.3.3.3','4.4.4.4','5.5.5.5','6.6.6.6']])

        then:
        def tooMany = thrown(IllegalArgumentException)
        tooMany.message.contains('5 entries')

        // Locks in the null-vs-0 distinction: with the prior `?: 3` bug, 0 would silently
        // become 3 and skip this check.
        when:
        script.toolDeviceHealthCheck([pingHosts: ['1.1.1.1'], pingCount: 0])

        then:
        def low = thrown(IllegalArgumentException)
        low.message.contains('between 1 and 5')
        low.message.contains('got 0')

        when:
        script.toolDeviceHealthCheck([pingHosts: ['1.1.1.1'], pingCount: 6])

        then:
        def high = thrown(IllegalArgumentException)
        high.message.contains('between 1 and 5')
    }

    // -------- hub_get_device_health identifyHub --------

    def "hub_get_device_health identifyHub=true fires /hub/advanced/blinkLED and surfaces identifyHubTriggered=true"() {
        given:
        hubGet.register('/hub/advanced/blinkLED') { params -> 'true' }

        when:
        def result = script.toolDeviceHealthCheck([identifyHub: true])

        then:
        result.identifyHubTriggered == true
        !result.containsKey('identifyHubError')
        hubGet.calls.any { it.path == '/hub/advanced/blinkLED' }
    }

    def "hub_get_device_health without identifyHub does not hit the blinkLED endpoint or emit the field"() {
        given:
        hubGet.register('/hub/networkTest/ping/gateway') { params -> '3 packets transmitted, 3 received' }

        when:
        def result = script.toolDeviceHealthCheck([pingGateway: true])

        then:
        !result.containsKey('identifyHubTriggered')
        !result.containsKey('identifyHubError')
        !hubGet.calls.any { it.path == '/hub/advanced/blinkLED' }
    }

    def "hub_get_device_health identifyHub=true with endpoint failure surfaces identifyHubTriggered=false plus identifyHubError"() {
        given:
        hubGet.register('/hub/advanced/blinkLED') { params -> throw new RuntimeException('LED unavailable') }

        when:
        def result = script.toolDeviceHealthCheck([identifyHub: true])

        then: 'the only requested check failed, so the call fails and keeps the section'
        result.success == false
        result.error == 'Every requested check failed: identifyHub.'
        result.identifyHubTriggered == false
        result.identifyHubError == 'LED unavailable'
    }

    def "hub_get_device_health identifyHub=true with null-message exception falls back to e.toString()"() {
        given:
        hubGet.register('/hub/advanced/blinkLED') { params -> throw new IOException() }

        when:
        def result = script.toolDeviceHealthCheck([identifyHub: true])

        then:
        result.identifyHubTriggered == false
        result.identifyHubError != null
        result.identifyHubError.toLowerCase().contains('ioexception')
    }

    def "hub_get_device_health identifyHub=true and pingHosts together both surface in one response"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['10.0.0.1'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0, rttAvg: 1.0, rttMin: 1.0, rttMax: 1.0]
        network.install()
        hubGet.register('/hub/advanced/blinkLED') { params -> 'true' }

        when:
        def result = script.toolDeviceHealthCheck([identifyHub: true, pingHosts: ['10.0.0.1']])

        then:
        result.identifyHubTriggered == true
        result.pingResults.size() == 1
        result.pingResults[0].reachable == true
        hubGet.calls.findAll { it.path == '/hub/advanced/blinkLED' }.size() == 1

        cleanup:
        network.uninstall()
    }

    def "hub_get_device_health pingHosts: non-numeric pingCount surfaces friendly IllegalArgumentException"() {
        when:
        script.toolDeviceHealthCheck([pingHosts: ['1.1.1.1'], pingCount: 'three'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('integer between 1 and 5')
        ex.message.contains('three')
    }

    def "hub_get_device_health pingHosts alone returns pingResults without the no-option note"() {
        given:
        def network = new NetworkUtilsMock()
        network.pingResponses['192.168.1.1'] = [packetsTransmitted: 3, packetsReceived: 3, packetLoss: 0, rttAvg: 1.0, rttMin: 1.0, rttMax: 1.0]
        network.install()

        when:
        def result = script.toolDeviceHealthCheck([pingHosts: ['192.168.1.1']])

        then:
        !result.containsKey('note')
        result.pingResults.size() == 1
        result.pingResults[0].reachable == true

        cleanup:
        network.uninstall()
    }

    // -------- toolGetRuleDiagnostics (hub_get_custom_rule detailed=true) --------

    def "hub_get_custom_rule detailed throws when the ruleId is not found"() {
        when:
        script.toolGetRuleDiagnostics([ruleId: 'nope'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Rule not found')
    }

    @spock.lang.Unroll
    def "hub_get_custom_rule detailed via dispatch maps ruleId-not-found IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        // The tool name in executeTool dispatch is hub_get_custom_rule (detailed=true routes
        // to toolGetRuleDiagnostics). The executeTool custom_* engine gate only fires for
        // names that startWith("custom_"), so the renamed hub_get_custom_rule reaches the
        // tool body unconditionally; enableCustomRuleEngine is set here defensively but is
        // no longer required for the dispatch to land in the tool's own validation.
        settingsMap.enableCustomRuleEngine = true

        when:
        def response = mcpDriver.callTool('hub_get_custom_rule', [ruleId: 'nope', detailed: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Rule not found')

        where:
        useGateways << [true, false]
    }

    def "hub_get_custom_rule detailed returns rule structure + recent logs + errors"() {
        given: 'a MCP rule child app with 2 triggers / 1 condition / 3 actions'
        def rule = new TestChildApp(id: 42L, label: 'My Rule')
        rule.ruleData = [
            id: 42L, name: 'My Rule', description: 'desc',
            enabled: true, createdAt: 1000L, updatedAt: 2000L,
            executionCount: 5, lastTriggered: 3000L,
            triggers: [[type: 'device'], [type: 'time']],
            conditions: [[op: '>']],
            actions: [[cmd: 'on'], [cmd: 'off'], [cmd: 'setLevel']],
            conditionLogic: 'all',
            localVariables: [counter: 3]
        ]
        childAppsList << rule

        and: 'some recent + error debug logs for this rule'
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info',  component: 'rules', message: 'ran', ruleId: '42'],
                [timestamp: 2L, level: 'error', component: 'rules', message: 'boom', ruleId: '42', stackTrace: 't1'],
                [timestamp: 3L, level: 'info',  component: 'rules', message: 'other', ruleId: '99']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def result = script.toolGetRuleDiagnostics([ruleId: '42'])

        then:
        result.rule.id == 42L
        result.rule.name == 'My Rule'
        result.execution.count == 5
        result.structure.triggerCount == 2
        result.structure.conditionCount == 1
        result.structure.actionCount == 3
        result.structure.conditionLogic == 'all'
        result.logs.recentCount == 2
        result.logs.errorCount == 1
        result.logs.errors[0].message == 'boom'
    }

    @spock.lang.Unroll
    def "hub_get_custom_rule detailed via dispatch returns rule structure + recent logs + errors (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        // hub_get_custom_rule no longer trips the custom_* dispatch gate (name doesn't
        // startWith "custom_"); set defensively only.
        settingsMap.enableCustomRuleEngine = true
        def rule = new TestChildApp(id: 42L, label: 'My Rule')
        rule.ruleData = [
            id: 42L, name: 'My Rule', description: 'desc',
            enabled: true, createdAt: 1000L, updatedAt: 2000L,
            executionCount: 5, lastTriggered: 3000L,
            triggers: [[type: 'device'], [type: 'time']],
            conditions: [[op: '>']],
            actions: [[cmd: 'on'], [cmd: 'off'], [cmd: 'setLevel']],
            conditionLogic: 'all',
            localVariables: [counter: 3]
        ]
        childAppsList << rule
        seedDebugLogHistory([
            entries: [
                [timestamp: 1L, level: 'info',  component: 'rules', message: 'ran', ruleId: '42'],
                [timestamp: 2L, level: 'error', component: 'rules', message: 'boom', ruleId: '42', stackTrace: 't1']
            ],
            config: [logLevel: 'debug', maxEntries: 100]
        ])

        when:
        def response = mcpDriver.callTool('hub_get_custom_rule', [ruleId: '42', detailed: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.rule.id == 42L
        inner.rule.name == 'My Rule'
        inner.structure.triggerCount == 2
        inner.structure.conditionCount == 1
        inner.structure.actionCount == 3
        inner.logs.errorCount == 1

        where:
        useGateways << [true, false]
    }

    // -------- toolGetZwaveDetails (hub_get_radio_details radio=zwave) --------

    def "hub_get_radio_details zwave throws when the Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_radio_details', [radio: 'zwave'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    def "hub_get_radio_details zwave combines hub-SDK zwaveVersion with parsed /hub/zwaveDetails/json"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zwaveVersion: '7.17.1')
        hubGet.register('/hub/zwaveDetails/json') { params ->
            JsonOutput.toJson([firmware: '7.17.1', sdkVersion: '6.82', deviceCount: 12])
        }

        when:
        def result = script.toolGetZwaveDetails([:])

        then:
        result.zwaveVersion == '7.17.1'
        result.source == 'hub_api'
        result.endpoint == '/hub/zwaveDetails/json'
        result.zwaveData.firmware == '7.17.1'
        result.zwaveData.deviceCount == 12
    }

    @spock.lang.Unroll
    def "hub_get_radio_details zwave via dispatch returns combined zwaveVersion + zwaveData (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zwaveVersion: '7.17.1')
        hubGet.register('/hub/zwaveDetails/json') { params ->
            JsonOutput.toJson([firmware: '7.17.1', sdkVersion: '6.82', deviceCount: 12])
        }

        when:
        def response = mcpDriver.callTool('hub_get_radio_details', [radio: 'zwave'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.zwaveVersion == '7.17.1'
        inner.source == 'hub_api'
        inner.zwaveData.firmware == '7.17.1'

        where:
        useGateways << [true, false]
    }

    def "hub_get_radio_details zwave reports a failed details read as an error, with no older-firmware retry"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zwaveVersion: '7.0.0')
        def legacyCalls = 0
        hubGet.register('/hub/zwaveDetails/json') { params -> throw new RuntimeException('Read timed out') }
        hubGet.register('/hub2/zwaveInfo')        { params -> legacyCalls++; '<html></html>' }

        when:
        def result = script.toolGetZwaveDetails([:])

        then:
        result.success == false
        result.source == 'sdk_only'
        result.error == 'Z-Wave query failed: Read timed out'
        result.note.contains('not a missing or disabled radio')
        result.zwaveVersion == '7.0.0'
        legacyCalls == 0
    }

    def "hub_get_radio_details zwave with an empty details reply is sdk_only with no error"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zwaveVersion: '7.0.0')
        hubGet.register('/hub/zwaveDetails/json') { params -> '' }

        when:
        def result = script.toolGetZwaveDetails([:])

        then:
        result.source == 'sdk_only'
        !result.containsKey('error')
        result.note.contains('returned no Z-Wave details')
    }

    def "hub_get_radio_details zwave captures raw response when endpoint returns non-JSON"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zwaveVersion: '7.0.0')
        hubGet.register('/hub/zwaveDetails/json') { params -> '<html>not json</html>' }

        when:
        def result = script.toolGetZwaveDetails([:])

        then:
        result.source == 'hub_api_raw'
        result.rawResponse.contains('not json')
        result.note.contains('not JSON')
    }

    // -------- toolGetZigbeeDetails (hub_get_radio_details radio=zigbee) --------

    def "hub_get_radio_details zigbee throws when the Read master is disabled"() {
        given:
        settingsMap.enableRead = false

        when:
        script.executeTool('hub_get_radio_details', [radio: 'zigbee'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Read tools are disabled')
    }

    def "hub_get_radio_details takes the radio fields from the details JSON when the Hub object lacks them"() {
        given: "a hub like firmware 2.5.2, whose Hub object has no zigbeeChannel or zwaveVersion"
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub()
        hubGet.register('/hub/zigbeeDetails/json') { params -> JsonOutput.toJson([channel: 25, panId: 'C341']) }
        hubGet.register('/hub/zwaveDetails/json') { params -> JsonOutput.toJson([firmwareVersion: '7.22.1', enabled: true]) }

        expect:
        script.toolGetZigbeeDetails([:]).zigbeeChannel == 25
        script.toolGetZwaveDetails([:]).zwaveVersion == '7.22.1'
    }

    def "hub_get_radio_details reports unavailable for a zero native Zigbee channel"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub()
        hubGet.register('/hub/zigbeeDetails/json') { params -> JsonOutput.toJson([channel: 0]) }

        when:
        def result = script.toolGetZigbeeDetails([:])

        then:
        result.zigbeeData.channel == 0
        result.zigbeeChannel == 'unavailable'
        result.source == 'hub_api'
    }

    def "hub_get_radio_details zigbee returns channel + zigbeeId + parsed details"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zigbeeChannel: 25, zigbeeId: '0x1234')
        hubGet.register('/hub/zigbeeDetails/json') { params ->
            JsonOutput.toJson([panId: '0xABCD', channel: 25, deviceCount: 7])
        }

        when:
        def result = script.toolGetZigbeeDetails([:])

        then:
        result.zigbeeChannel == 25
        result.zigbeeId == '0x1234'
        result.source == 'hub_api'
        result.zigbeeData.panId == '0xABCD'
        result.zigbeeData.deviceCount == 7
    }

    @spock.lang.Unroll
    def "hub_get_radio_details zigbee via dispatch returns channel + zigbeeId + parsed details (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zigbeeChannel: 25, zigbeeId: '0x1234')
        hubGet.register('/hub/zigbeeDetails/json') { params ->
            JsonOutput.toJson([panId: '0xABCD', channel: 25, deviceCount: 7])
        }

        when:
        def response = mcpDriver.callTool('hub_get_radio_details', [radio: 'zigbee'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.zigbeeChannel == 25
        inner.zigbeeId == '0x1234'
        inner.source == 'hub_api'
        inner.zigbeeData.panId == '0xABCD'

        where:
        useGateways << [true, false]
    }

    def "hub_get_radio_details zigbee reports a failed details read as an error, with no older-firmware retry"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zigbeeChannel: 20, zigbeeId: '0xAAAA')
        def legacyCalls = 0
        hubGet.register('/hub/zigbeeDetails/json') { params -> throw new RuntimeException('500 Internal Server Error') }
        hubGet.register('/hub2/zigbeeInfo')        { params -> legacyCalls++; '<html></html>' }

        when:
        def result = script.toolGetZigbeeDetails([:])

        then:
        result.success == false
        result.source == 'sdk_only'
        result.error == 'Zigbee query failed: 500 Internal Server Error'
        result.zigbeeChannel == 20
        legacyCalls == 0
    }

    def "hub_get_radio_details zigbee captures raw response when endpoint returns non-JSON"() {
        given:
        settingsMap.enableRead = true
        sharedLocation.hub = new TestHub(zigbeeChannel: 25, zigbeeId: '0x1234')
        hubGet.register('/hub/zigbeeDetails/json') { params -> '<html>not json</html>' }

        when:
        def result = script.toolGetZigbeeDetails([:])

        then:
        result.source == 'hub_api_raw'
        result.rawResponse.contains('not json')
        result.note.contains('not JSON')
    }

    // -------- saved capture memory storage and retention --------

    def "saveCapturedState keeps the device payload only in memory"() {
        when:
        def result = script.saveCapturedState('snap1', [dev1: [switch: 'on']])

        then: 'neither payload nor index lands in atomicState'
        !atomicStateMap.containsKey('captureIndex')
        !atomicStateMap.capturedDeviceStates

        and: 'and NOT in the race-prone state store'
        !stateMap.containsKey('capturedDeviceStates')

        and: 'the complete capture remains restorable'
        script.getCapturedState('snap1') == [dev1: [switch: 'on']]
        result.stateId == 'snap1'
        result.totalStored == 1
    }

    def "saveCapturedState enforces the size cap, evicting the oldest"() {
        given:
        settingsMap.maxCapturedStates = 2

        when:
        script.saveCapturedState('a', [d: [switch: 'on']])
        script.saveCapturedState('b', [d: [switch: 'on']])
        script.saveCapturedState('c', [d: [switch: 'on']])   // over cap -> evicts oldest 'a'

        then:
        script.listCapturedStates()*.stateId.toSet() == ['b', 'c'].toSet()
        script.getCapturedState('a') == null
    }

    def "getCapturedState imports the atomic legacy value ahead of its stale state shadow"() {
        given: 'a capture in the atomic store, plus a decoy under the same key in non-atomic state'
        atomicStateMap.capturedDeviceStates = [snap: [devices: [dev1: [switch: 'on']], timestamp: 1000L, deviceCount: 1]]
        stateMap.capturedDeviceStates = [snap: [devices: [dev1: [switch: 'DECOY']], timestamp: 1L, deviceCount: 1]]

        expect: 'the one-time import preserves the authoritative value'
        script.getCapturedState('snap') == [dev1: [switch: 'on']]
    }

    // -------- toolListCapturedStates --------

    def "hub_list_captured_states returns an empty list with count when state is empty"() {
        when: 'no confirm arg — pins the current no-gate behaviour; a future confirm gate would flip this'
        def result = script.toolListCapturedStates()

        then:
        result.capturedStates == []
        result.count == 0
        result.maxLimit != null
    }

    def "hub_list_captured_states returns entries sorted newest-first"() {
        given:
        atomicStateMap.capturedDeviceStates = [
            older: [devices: [[id: '1', name: 'D1']], timestamp: 1000L, deviceCount: 1],
            newer: [devices: [[id: '2', name: 'D2'], [id: '3', name: 'D3']], timestamp: 5000L, deviceCount: 2]
        ]

        when:
        def result = script.toolListCapturedStates()

        then:
        result.count == 2
        result.capturedStates[0].stateId == 'newer'
        result.capturedStates[0].deviceCount == 2
        result.capturedStates[1].stateId == 'older'
    }

    @spock.lang.Unroll
    def "hub_list_captured_states via dispatch returns entries sorted newest-first (useGateways=#useGateways)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.useGateways = useGateways
        atomicStateMap.capturedDeviceStates = [
            older: [devices: [[id: '1', name: 'D1']], timestamp: 1000L, deviceCount: 1],
            newer: [devices: [[id: '2', name: 'D2'], [id: '3', name: 'D3']], timestamp: 5000L, deviceCount: 2]
        ]

        when:
        def response = mcpDriver.callTool('hub_list_captured_states', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.count == 2
        inner.capturedStates[0].stateId == 'newer'
        inner.capturedStates[1].stateId == 'older'

        where:
        useGateways << [true, false]
    }

    def "hub_list_captured_states surfaces an at-capacity warning"() {
        given: 'override the cap to 5 so filling capacity only takes 5 seed entries'
        settingsMap.maxCapturedStates = 5
        atomicStateMap.capturedDeviceStates = (1..5).collectEntries { i ->
            ["s${i}".toString(), [devices: [], timestamp: (i * 1000L), deviceCount: 0]]
        }

        when:
        def result = script.toolListCapturedStates()

        then:
        result.count == 5
        result.warning.contains('maximum capacity')
    }

    def "hub_list_captured_states surfaces the approaching-limit warning at max-4 slots"() {
        given: 'max=10, 7 entries → count >= max-4 branch (source libraries/mcp-diagnostics-lib.groovy)'
        settingsMap.maxCapturedStates = 10
        atomicStateMap.capturedDeviceStates = (1..7).collectEntries { i ->
            ["s${i}".toString(), [devices: [], timestamp: (i * 1000L), deviceCount: 0]]
        }

        when:
        def result = script.toolListCapturedStates()

        then:
        result.count == 7
        result.warning.contains('Approaching limit')
        result.warning.contains('7/10')
    }

    def "hub_list_captured_states formats a missing/zero timestamp as 'Never' via formatTimestamp"() {
        given: 'one entry with no timestamp and one with a zero timestamp'
        atomicStateMap.capturedDeviceStates = [
            no_ts:   [devices: [], deviceCount: 0],
            zero_ts: [devices: [], timestamp: 0L, deviceCount: 0]
        ]

        when:
        def result = script.toolListCapturedStates()

        then: 'both render capturedAt via the shared formatTimestamp null-label, not "unknown" and not a throw'
        result.capturedStates.every { it.capturedAt == 'Never' }
        noExceptionThrown()
    }

    // -------- toolDeleteCapturedState --------

    def "hub_delete_captured_state with no stateId clears ALL captured states (no-ID = delete all)"() {
        given:
        atomicStateMap.capturedDeviceStates = [
            a: [devices: [], timestamp: 1000L, deviceCount: 0],
            b: [devices: [], timestamp: 2000L, deviceCount: 0]
        ]

        when: 'stateId omitted routes through clearAllCapturedStates() per the merged verb vocabulary'
        def result = script.toolDeleteCapturedState([:])

        then:
        result.success == true
        result.cleared == 2
        !atomicStateMap.capturedDeviceStates
        script.listCapturedStates() == []
    }

    def "hub_delete_captured_state removes the specified entry"() {
        given:
        atomicStateMap.capturedDeviceStates = [
            keep: [devices: [], timestamp: 1000L, deviceCount: 0],
            gone: [devices: [], timestamp: 2000L, deviceCount: 0]
        ]

        when:
        def result = script.toolDeleteCapturedState('gone')

        then:
        result.success == true
        result.remaining == 1
        script.listCapturedStates()*.stateId == ['keep']
        script.getCapturedState('gone') == null
    }

    @spock.lang.Unroll
    def "hub_delete_captured_state via dispatch removes the specified entry (useGateways=#useGateways)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.useGateways = useGateways
        atomicStateMap.capturedDeviceStates = [
            keep: [devices: [], timestamp: 1000L, deviceCount: 0],
            gone: [devices: [], timestamp: 2000L, deviceCount: 0]
        ]

        when:
        def response = mcpDriver.callTool('hub_delete_captured_state', [stateId: 'gone'])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.remaining == 1
        script.listCapturedStates()*.stateId == ['keep']
        script.getCapturedState('gone') == null

        where:
        useGateways << [true, false]
    }

    def "hub_delete_captured_state reports not-found without throwing"() {
        given:
        atomicStateMap.capturedDeviceStates = [keep: [devices: [], timestamp: 1000L, deviceCount: 0]]

        when:
        def result = script.toolDeleteCapturedState('absent')

        then:
        result.success == false
        result.message.contains("'absent' not found")
    }

    // -------- toolDeleteCapturedState delete-all (clear) path --------

    def "hub_delete_captured_state delete-all empties atomicState.capturedDeviceStates and returns count"() {
        given:
        atomicStateMap.capturedDeviceStates = [
            a: [devices: [], timestamp: 1000L, deviceCount: 0],
            b: [devices: [], timestamp: 2000L, deviceCount: 0],
            c: [devices: [], timestamp: 3000L, deviceCount: 0]
        ]

        when:
        def result = script.toolDeleteCapturedState([:])

        then:
        result.success == true
        result.cleared == 3
        !atomicStateMap.capturedDeviceStates
        script.listCapturedStates() == []
    }

    @spock.lang.Unroll
    def "hub_delete_captured_state delete-all via dispatch empties state and returns count (useGateways=#useGateways)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.useGateways = useGateways
        atomicStateMap.capturedDeviceStates = [
            a: [devices: [], timestamp: 1000L, deviceCount: 0],
            b: [devices: [], timestamp: 2000L, deviceCount: 0],
            c: [devices: [], timestamp: 3000L, deviceCount: 0]
        ]

        when: 'stateId omitted = delete ALL'
        def response = mcpDriver.callTool('hub_delete_captured_state', [:])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.cleared == 3
        !atomicStateMap.capturedDeviceStates
        script.listCapturedStates() == []

        where:
        useGateways << [true, false]
    }

    def "hub_delete_captured_state delete-all is idempotent on empty state"() {
        when:
        def result = script.toolDeleteCapturedState([:])

        then:
        result.success == true
        result.cleared == 0
    }

    // -------- mcpLog unknown-level fail-open (log-unknown-level-silent-drop) --------

    def "mcpLog fails open on an unknown level and retains the entry instead of silently dropping it"() {
        given: 'threshold error (default) and an empty buffer'
        settingsMap.mcpLogLevel = 'error'
        seedDebugLogHistory([entries: [], config: [logLevel: 'error', maxEntries: 100]])

        when: 'a typo level is logged (would normally be below the error threshold)'
        script.mcpLog('warning', 'server', 'typo')

        then: 'unknown level is not silently dropped -- it fails open and is retained'
        script.getDebugLogEntries().size() == 1
        script.getDebugLogEntries()[-1].level == 'warning'
        script.getDebugLogEntries()[-1].message == 'typo'
    }

    // -------- mcpLogError structured stackTrace capture (log-mcplogerror-low-adoption) --------

    def "a Logs-page read failure captures a structured stackTrace via mcpLogError"() {
        given: 'logLevel=debug so the error entry is retained, and the hub fetch throws'
        settingsMap.mcpLogLevel = 'debug'
        seedDebugLogHistory([entries: [], config: [logLevel: 'debug', maxEntries: 100]])
        script.metaClass._logsJsonFetchAndPublish = { -> throw new IllegalStateException('boom-logs-page') }

        when:
        def result = script.toolGetHubLogs([mode: mode])

        then: 'the tool returns its structured error map'
        result.error?.contains('boom-logs-page')

        and: 'the newest debug-log entry carries a class-qualified stackTrace from mcpLogError'
        def entry = script.getDebugLogEntries()[-1]
        entry.level == 'error'
        entry.component == 'monitoring'
        entry.stackTrace.startsWith('java.lang.IllegalStateException: boom-logs-page')

        where:
        mode << ['devices', 'scheduledJobs']
    }

    // hub_get_device_health Troubleshooting Center (includeTroubleshooting, resolvedSinceHours).

    static final String CHECKINS = '/hub/reliability/checkins'

    // Shaped like a live 2.5.3 reply: device findings carry no id/title/metrics, app findings carry no
    // id, general findings do; device ids are numbers; snooze keys are device:/app:<kind>:<id> or a
    // general finding's id, whose middle part need not equal its findingType (device:network:<id>).
    // History times are epoch ms; the harness clock (now()) is 2009-02-13T23:31:30Z.
    private static Map checkins() {
        [
            generatedAt: '2026-11-17T17:35:35+0000', thresholdHours: 24, monitoredDeviceCount: 3,
            backgroundMonitoringEnabled: true, backgroundScanIntervalHours: 1,
            lastBackgroundScanAt: '2026-11-17T17:18:57+0000', scanDurationMillis: 4748,
            findings: [
                deviceFinding(1, 'Kitchen Motion'),
                deviceFinding(7, 'Garage Contact')
            ],
            appFindings: [[appId: 55, appName: 'Porch Lights', appType: 'Rule-5.1', findingType: 'missingSubscriptions',
                title: 'Porch Lights has no automatic trigger evidence', severity: 'warning',
                explanation: 'This enabled rule has no event subscriptions, pending schedules, or recognized endpoint triggers.',
                metrics: [[label: 'Event subscriptions', value: 'None'], [label: 'Pending schedules', value: 'None']],
                recommendations: ['Review whether the rule should have an automatic trigger.']]],
            generalFindings: [
                [id: 'radio:zwaveUnhealthy', findingType: 'zwaveRadioUnhealthy', deviceId: null,
                    title: 'Z-Wave radio is not healthy', severity: 'critical',
                    explanation: 'The Z-Wave controller health check is reporting a problem.', subtitle: 'Z-Wave radio',
                    observedAt: '2026-11-17T17:35:35+0000', metrics: [[label: 'Status', value: 'Unhealthy']],
                    recommendations: ['Review Z-Wave Details and hub logs before restarting or resetting the radio.'], affectedApps: []],
                [id: 'device:network:7', findingType: 'missingIp', deviceId: 7, title: 'Garage Contact has no known IP address',
                    severity: 'critical', explanation: 'The integration currently has no address for this device.',
                    subtitle: 'Generic Matter Contact · Matter', observedAt: '2026-11-17T17:35:35+0000',
                    metrics: [[label: 'IP address', value: 'Not available']],
                    recommendations: ['Check device power and network connectivity.'],
                    affectedApps: [[disabled: false, id: 55, label: 'Porch Lights']]],
                [id: ZIGBEE_ID, findingType: 'zigbeePossibleInterference', deviceId: null,
                    title: 'Another Zigbee network is nearby', severity: 'warning', subtitle: 'Zigbee radio',
                    explanation: 'A nearby Zigbee network shares this channel.', observedAt: '2026-11-19T05:57:00+0000',
                    metrics: [[label: 'Channel', value: '25'], [label: 'Received signal', value: '-45 dBm']],
                    recommendations: ['Consider moving the hub to a different Zigbee channel.'], affectedApps: []]
            ],
            history: [
                history('radio:zwaveUnhealthy', 'zwaveRadioUnhealthy', 1234519200000L, null),
                history('device:silentDevice:1', 'silentDevice', 1234224000000L, 1234555200000L),
                history('device:silentDevice:1', 'silentDevice', 1234558800000L, null),
                history('app:missingSubscriptions:55', 'missingSubscriptions', 1230768000000L, 1230854400000L),
                history('app:missingSubscriptions:55', 'missingSubscriptions', 1231113600000L, 1234396800000L),
                history('device:lowBattery:8', 'lowBattery', 1233446400000L, 1234560690000L),
                history(ZIGBEE_ID, 'zigbeePossibleInterference', 1234501200000L, null),
                history('cloud:offline', 'cloudOffline', 1234486800000L, 'not a time')
            ],
            settings: [backgroundMonitoringEnabled: true, checkinThresholdHours: 24, lowBatteryWarningPercent: 20,
                lowBatteryCriticalPercent: 10, zWaveWeakRssiThreshold: -95, zWaveRouteChangesThreshold: 10,
                zigbeeWeakRssiThreshold: -85, zigbeeWeakLqiThreshold: 80, excludedDeviceIds: [1, 7],
                ignoredRuleTriggerAppIds: [55], onDemandDeviceIds: [7],
                snoozedUntil: ['device:silentDevice:1': 1894934626181L, 'device:silentDevice:7': 1894934626181L,
                               'device:network:7': 1894934626181L, 'app:missingSubscriptions:55': 1894934626181L,
                               (ZIGBEE_ID): 1894934626181L]]
        ]
    }

    static final String ZIGBEE_ID = 'radio:zigbeeNearby:25:00124B0001ABCDEF'

    private static Map history(String findingId, String type, firstSeenAt, resolvedAt) {
        [id: "${findingId}:${firstSeenAt}".toString(), findingId: findingId, findingType: type, title: "${type} title".toString(),
            firstSeenAt: firstSeenAt, lastSeenAt: resolvedAt ?: 1234566000000L, resolvedAt: resolvedAt]
    }

    private static Map deviceFinding(int id, String name) {
        [deviceId: id, deviceName: name, deviceType: 'Generic Zigbee Motion Sensor', protocol: 'Zigbee',
            findingType: 'silentDevice', severity: 'warning', hoursSilent: 2583, thresholdHours: 24,
            lastCommunicationAt: '2026-08-02T01:35:56+0000', evidenceSource: 'Last device activity',
            expectedWakeupIntervalSeconds: null, missedWakeups: null,
            recommendations: ['Wake the device manually and verify or replace its battery.'],
            affectedApps: [[disabled: false, id: 55, label: 'Porch Lights']]]
    }

    private void devices(boolean bypass) {
        settingsMap.bypassDeviceAllowlist = bypass
        settingsMap.selectedDevices = [new TestDevice(id: 1, name: 'Kitchen Motion')]
    }

    @Unroll
    def 'includeTroubleshooting #label does not read the Troubleshooting Center'() {
        given:
        devices(false)
        hubGet.register('/hub/networkTest/ping/gateway') { '0% packet loss' }

        when:
        def result = script.toolDeviceHealthCheck(args + [pingGateway: true])

        then:
        !hubGet.calls.any { it.path == CHECKINS }
        !result.containsKey('troubleshootingCenter')
        hubGet.calls*.path == ['/hub/networkTest/ping/gateway']

        where:
        label     | args
        'omitted' | [:]
        'false'   | [includeTroubleshooting: false]
    }

    def 'with bypass ON every finding passes through and history and keys outside the projection are dropped'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])
        def tc = result.troubleshootingCenter

        then:
        hubGet.calls.count { it.path == CHECKINS } == 1
        tc.keySet() == ['findingsWithheld', 'generatedAt', 'thresholdHours', 'monitoredDeviceCount', 'findings', 'appFindings',
                        'generalFindings', 'settings', 'backgroundScanIntervalHours', 'lastBackgroundScanAt'] as Set
        tc.findings*.deviceId == [1, 7]
        tc.findings[0].deviceName == 'Kitchen Motion'
        tc.appFindings*.appId == [55]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy', 'device:network:7', ZIGBEE_ID]
        tc.settings.excludedDeviceIds == [1, 7]
        tc.settings.snoozedUntil.size() == 5
        tc.findingsWithheld == 0
        !tc.containsKey('recentlyResolved')
        !result.containsKey('note')
    }

    def 'a finding snoozed now carries snoozedUntil, matched by its own snooze key; an expired snooze is not shown'() {
        given:
        devices(true)
        def reply = checkins()
        reply.settings.snoozedUntil['device:silentDevice:7'] = 1000L
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].snoozedUntil == 1894934626181L
        !tc.findings[1].containsKey('snoozedUntil')
        tc.appFindings[0].snoozedUntil == 1894934626181L
        !tc.generalFindings[0].containsKey('snoozedUntil')
        tc.generalFindings[1].snoozedUntil == 1894934626181L
        tc.generalFindings[2].snoozedUntil == 1894934626181L
    }

    def 'each finding carries firstSeenAt from its history entry: the open one for a reopened finding, else the latest'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].firstSeenAt == 1234558800000L
        !tc.findings[1].containsKey('firstSeenAt')
        tc.appFindings[0].firstSeenAt == 1231113600000L
        tc.generalFindings[0].firstSeenAt == 1234519200000L
        !tc.generalFindings[1].containsKey('firstSeenAt')
        tc.generalFindings[2].firstSeenAt == 1234501200000L
    }

    def 'the open history entry wins even when a resolved one started later'() {
        given:
        devices(true)
        def reply = checkins()
        reply.history = [history('device:silentDevice:1', 'silentDevice', 1234562400000L, 1234564200000L),
                         history('device:silentDevice:1', 'silentDevice', 1234558800000L, null)]
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings[0].firstSeenAt == 1234558800000L
    }

    @Unroll
    def 'with #label no finding carries firstSeenAt and recentlyResolved is empty'() {
        given:
        devices(true)
        def reply = checkins()
        if (history == null) reply.remove('history') else reply.history = history
        hubGet.register(CHECKINS) { JsonOutput.toJson(reply) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 24]).troubleshootingCenter

        then:
        (tc.findings + tc.appFindings + tc.generalFindings).every { !it.containsKey('firstSeenAt') }
        tc.recentlyResolved == []
        tc.findingsWithheld == 0

        where:
        label           | history
        'no history'    | null
        'empty history' | []
    }

    @Unroll
    def 'resolvedSinceHours=#hours lists entries resolved in the window, newest first, skipping unparseable times'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: hours]).troubleshootingCenter

        then:
        tc.recentlyResolved*.findingId == expected
        tc.recentlyResolved.every { it.keySet() == ['findingId', 'findingType', 'title', 'firstSeenAt', 'resolvedAt'] as Set }
        tc.findingsWithheld == 0

        where:
        hours | expected
        1     | []
        2.5   | ['device:lowBattery:8']
        24    | ['device:lowBattery:8', 'device:silentDevice:1']
        48    | ['device:lowBattery:8', 'device:silentDevice:1', 'app:missingSubscriptions:55']
    }

    def 'with bypass OFF out-of-scope device findings and their settings entries are withheld'() {
        given:
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings*.deviceId == [1]
        tc.generalFindings*.id == ['radio:zwaveUnhealthy', ZIGBEE_ID]
        tc.generalFindings[1].snoozedUntil == 1894934626181L
        tc.findingsWithheld == 2
        tc.appFindings*.appId == [55]
        tc.settings.excludedDeviceIds == [1]
        tc.settings.onDemandDeviceIds == []
        tc.settings.ignoredRuleTriggerAppIds == [55]
        tc.settings.snoozedUntil.keySet() == ['device:silentDevice:1', 'app:missingSubscriptions:55', ZIGBEE_ID] as Set
        tc.settings.lowBatteryWarningPercent == 20
        !tc.containsKey('history')
    }

    def 'with bypass OFF recentlyResolved entries for out-of-scope devices are withheld and counted'() {
        given:
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 48]).troubleshootingCenter

        then:
        tc.recentlyResolved*.findingId == ['device:silentDevice:1', 'app:missingSubscriptions:55']
        tc.findingsWithheld == 3
    }

    def 'an MCP-owned child is in scope with bypass OFF'() {
        given:
        devices(false)
        childDevicesList << new TestDevice(id: 7, name: 'Garage Contact')
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true]).troubleshootingCenter

        then:
        tc.findings*.deviceId == [1, 7]
        tc.findingsWithheld == 0
        tc.settings.onDemandDeviceIds == [7]
    }

    @Unroll
    def 'an unreadable Troubleshooting Center (#label) leaves the rest of the result intact'() {
        given:
        devices(false)
        hubGet.register(CHECKINS, handler)
        hubGet.register('/hub/advanced/blinkLED') { 'true' }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true, identifyHub: true])

        then:
        result.checkedAt instanceof String
        result.troubleshootingCenter.keySet() == ['error', 'note'] as Set
        result.troubleshootingCenter.note.contains('2.5.3')
        result.identifyHubTriggered == true
        !result.containsKey('success')

        when: 'the Troubleshooting Center was the only check'
        def alone = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        alone.success == false
        alone.error == 'Every requested check failed: includeTroubleshooting.'
        alone.troubleshootingCenter.keySet() == ['error', 'note'] as Set

        where:
        label         | handler
        'HTTP 404'    | { throw new IOException('Not Found') }
        'non-JSON'    | { '<html>Not Found</html>' }
        'JSON array'  | { '[]' }
        'no findings' | { '{"settings":{}}' }
    }

    def 'with no device selected and bypass OFF every device finding is withheld'() {
        given:
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        def result = script.toolDeviceHealthCheck([includeTroubleshooting: true])

        then:
        result.troubleshootingCenter.findings == []
        result.troubleshootingCenter.findingsWithheld == 3
        result.troubleshootingCenter.appFindings.size() == 1
    }

    @Unroll
    def 'includeTroubleshooting=#value is refused before any hub read'() {
        given:
        devices(true)

        when:
        script.toolDeviceHealthCheck([includeTroubleshooting: value, identifyHub: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains("includeTroubleshooting must be a boolean (got ${value})")
        hubGet.calls.isEmpty()

        where:
        value << ['true', 1]
    }

    @Unroll
    def 'resolvedSinceHours #label is refused before any hub read'() {
        given:
        devices(true)

        when:
        script.toolDeviceHealthCheck(args + [identifyHub: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(message)
        hubGet.calls.isEmpty()

        where:
        label                               | args                                                     | message
        'without includeTroubleshooting'    | [resolvedSinceHours: 24]                                 | 'needs includeTroubleshooting=true'
        'with includeTroubleshooting=false' | [resolvedSinceHours: 24, includeTroubleshooting: false]  | 'needs includeTroubleshooting=true'
        '0'                                 | [resolvedSinceHours: 0, includeTroubleshooting: true]    | 'above 0 and at most 168'
        'negative'                          | [resolvedSinceHours: -1, includeTroubleshooting: true]   | 'above 0 and at most 168'
        '200'                               | [resolvedSinceHours: 200, includeTroubleshooting: true]  | 'above 0 and at most 168'
        'a string'                          | [resolvedSinceHours: '24', includeTroubleshooting: true] | 'above 0 and at most 168'
    }

    private static Map longCheckins() {
        def reply = checkins()
        reply.findings = (1..3).collect { deviceFinding(it, "Device ${it}") }
        reply.appFindings = (1..77).collect { [appId: it, findingType: 'missingSubscriptions', title: "Rule ${it}".toString()] }
        return reply
    }

    private static List rowIds(Map tc) {
        tc.findings*.deviceId + tc.appFindings*.appId + tc.generalFindings*.id + (tc.recentlyResolved ?: [])*.findingId
    }

    def 'troubleshootingCursor pages every findings list as one sequence of 50'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(longCheckins()) }
        def read = { Map extra -> script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 48] + extra).troubleshootingCenter }

        when:
        def whole = read([:])
        def page1 = read([troubleshootingCursor: ''])
        def page2 = read([troubleshootingCursor: page1.nextCursor])

        then: 'without a cursor every list is whole'
        rowIds(whole).size() == 86
        !whole.containsKey('total')
        !whole.containsKey('nextCursor')

        and: 'the pages carry every row once, in order'
        page1.findings.size() == 3
        page1.appFindings.size() == 47
        page1.generalFindings == []
        page1.recentlyResolved == []
        page1.total == 86
        page1.nextCursor == '50'
        rowIds(page1) + rowIds(page2) == rowIds(whole)
        page2.total == 86
        !page2.containsKey('nextCursor')
    }

    @Unroll
    def 'troubleshootingCursor #label is refused before the hub LED blinks'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        when:
        script.toolDeviceHealthCheck(args + [identifyHub: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('troubleshootingCursor ')
        e.message.contains(message)
        !hubGet.calls.any { it.path != CHECKINS }

        where:
        label                            | args                                                        | message
        'without includeTroubleshooting' | [troubleshootingCursor: '']                                 | 'needs includeTroubleshooting=true'
        'that is not a number'           | [includeTroubleshooting: true, troubleshootingCursor: 'x']  | 'must be ""'
        'sent as a number'               | [includeTroubleshooting: true, troubleshootingCursor: 50]   | 'must be ""'
        'past the end'                   | [includeTroubleshooting: true, troubleshootingCursor: '50'] | 'out of range (size=6)'
    }

    def 'troubleshootingCursor on a hub with no findings returns an empty page'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson([findings: [], appFindings: [], generalFindings: []]) }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, troubleshootingCursor: '']).troubleshootingCenter

        then:
        tc.total == 0
        !tc.containsKey('nextCursor')
    }

    def 'a failed Troubleshooting Center read logs its error class, not the hub text'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { throw new IOException('Front Door Lock settings') }
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String message -> logged << message }

        when:
        def tc = script.toolDeviceHealthCheck([includeTroubleshooting: true, troubleshootingCursor: '50']).troubleshootingCenter

        then:
        tc.error.contains('IOException')
        logged.any { it.contains('Troubleshooting Center read failed (IOException)') }
        !logged.any { it.contains('Front Door Lock') }
    }

    def 'resolvedSinceHours=168 is accepted'() {
        given:
        devices(true)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }

        expect:
        script.toolDeviceHealthCheck([includeTroubleshooting: true, resolvedSinceHours: 168]).troubleshootingCenter.recentlyResolved.size() == 3
    }

    @Unroll
    def 'dispatch through #outer returns the Troubleshooting Center section'() {
        given:
        settingsMap.useGateways = outer != 'hub_get_device_health'
        devices(false)
        hubGet.register(CHECKINS) { JsonOutput.toJson(checkins()) }
        Map args = outer == 'hub_get_device_health' ? [includeTroubleshooting: true] :
            [tool: 'hub_get_device_health', args: [includeTroubleshooting: true]]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.troubleshootingCenter.findings*.deviceId == [1]
        inner.troubleshootingCenter.findingsWithheld == 2

        where:
        outer << ['hub_get_device_health', 'hub_read_diagnostics', 'hub_manage_diagnostics']
    }

    def 'dispatch refuses a non-boolean includeTroubleshooting as a tool error'() {
        given:
        settingsMap.useGateways = true

        when:
        def response = mcpDriver.callTool('hub_read_diagnostics',
            [tool: 'hub_get_device_health', args: [includeTroubleshooting: 'yes']])

        then:
        response.result.isError == true
        response.toString().contains('includeTroubleshooting must be a boolean (got yes)')
        !hubGet.calls.any { it.path == CHECKINS }
    }

    @Unroll
    def 'dispatch through #outer refuses #inner as a tool error'() {
        given:
        settingsMap.useGateways = outer != 'hub_get_device_health'
        Map args = outer == 'hub_get_device_health' ? inner : [tool: 'hub_get_device_health', args: inner]

        when:
        def response = mcpDriver.callTool(outer, args)

        then:
        response.error == null
        response.result.isError == true
        response.toString().contains(message)
        !hubGet.calls.any { it.path == CHECKINS }

        where:
        outer                    | inner                                                   | message
        'hub_get_device_health'  | [resolvedSinceHours: 24]                                | 'needs includeTroubleshooting=true'
        'hub_get_device_health'  | [resolvedSinceHours: 0, includeTroubleshooting: true]   | 'above 0 and at most 168'
        'hub_read_diagnostics'   | [resolvedSinceHours: 24]                                | 'needs includeTroubleshooting=true'
        'hub_read_diagnostics'   | [resolvedSinceHours: 200, includeTroubleshooting: true] | 'above 0 and at most 168'
        'hub_get_device_health'  | [troubleshootingCursor: '']                             | 'needs includeTroubleshooting=true'
        'hub_read_diagnostics'   | [troubleshootingCursor: '']                             | 'needs includeTroubleshooting=true'
    }
}
