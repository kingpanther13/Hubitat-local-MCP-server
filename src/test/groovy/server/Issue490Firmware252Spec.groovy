package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared
import spock.lang.Unroll
import support.TestHub
import support.TestLocation
import support.ToolSpecBase

/**
 * Firmware 2.5.2 adoption (issue #490): alert feed + dismissal, pending-update detection,
 * subscriptions, cloud calls, Zigbee last-message, Z-Wave JS reads and writes, Z-Wave network
 * backup, the 2.5.2 Matter pairing request, firmware-service and batch flashes, full local
 * backups, network-share backups, cloud backup downloads, File Manager folders, deprecated
 * apps, platform app-usage lookup, bounded event windows, typed variable listing, and the
 * on-hub API documentation served through hub_get_tool_guide. Variable increments are covered
 * in NativeHubVariablesSpec.
 */
class Issue490Firmware252Spec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()
    // asynchttpGet and httpPost are AppExecutor API methods: a script.metaClass override never
    // intercepts them, so record them through the shared mock seam instead.
    @Shared List asyncPaths = []
    @Shared Closure httpPostHook = null
    @Shared Closure asyncHook = null
    @Shared Closure exceptionLineHook = null
    @Shared Closure httpGetHook = null
    @Shared Closure stackTraceHook = null

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
        appExecutor.toDateTime(_ as String) >> { String value -> hubToDateTime(value) }
        appExecutor.asynchttpGet(*_) >> { args -> asyncPaths << args[1]?.path; asyncHook?.call(args) }
        appExecutor.httpPost(*_) >> { args -> httpPostHook?.call(args[0], args[1]) }
        appExecutor.getExceptionMessageWithLine(_) >> { args -> exceptionLineHook?.call(args[0]) }
        appExecutor.getStackTrace(_) >> { args -> stackTraceHook?.call(args[0]) }
        appExecutor.httpGet(*_) >> { args -> httpGetHook?.call(args[0], args[1]) }
    }

    def setup() {
        asyncPaths.clear()
        httpPostHook = null
        asyncHook = null
        script.getClass().BACKUP_REFUSED_AT = null   // class-level, and the harness clock repeats across tests
        exceptionLineHook = null
        stackTraceHook = null
        // A ranged size probe answers with a small total, so the fetch-path specs reach their fetch stub.
        httpGetHook = { Map params, Closure c -> if (params.headers?.Range) c([status: 206, headers: ['Content-Range': 'bytes 0-0/4']]) }
    }

    def cleanup() {
        sharedLocation.hub = null
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    /** Carries an HTTP status the way HttpResponseException does (duck-typed e.response.status). */
    private static class FakeHttpException extends RuntimeException {
        final Map response
        FakeHttpException(int status) {
            super("status code: ${status}")
            this.response = [status: status]
        }
    }

    private static byte[] bigGzip() {
        def b = new byte[16 * 1024 * 1024 + 2]
        b[0] = (byte) 0x1f
        b[1] = (byte) 0x8b
        return b
    }

    private TestHub hubOnFirmware(String fw) {
        def h = new TestHub()
        h.firmwareVersionString = fw
        return h
    }

    // The Z-Wave details the node actions read first: the stack and the listed nodes.
    private void zwaveDetails(boolean js = true) {
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([zwaveJS: js, nodes: [[nodeId: 12]]]) }
    }

        private List<Map> jsonPosts() {
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << [path: path, body: new JsonSlurper().parseText(body)]
            return [success: true, jobId: 'job-1', importId: 'imp-1', nodeId: 7, report: [missingKeys: []]]
        }
        return posts
    }

    // ---------------- alerts, pending update, subscriptions ----------------

    static final String HUB_DATA_252 = JsonOutput.toJson([version: '2.5.2.129', safeMode: false,
        alerts: [alertItems: [[key: 'PLATFORM_UPDATE_AVAILABLE', version: '2.5.2.134', dismissible: true, message: 'Platform update 2.5.2.134 available.']],
                 alertMessages: [:], headerMessages: [], databaseSize: 24]])

    def "platformUpdate on 2.5.2.129 comes from the PLATFORM_UPDATE_AVAILABLE alert item"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }

        when:
        def r = script.toolGetHubInfo([:])

        then:
        r.platformUpdate.available == true
        r.platformUpdate.availableVersion == '2.5.2.134'
        !r.platformUpdate.containsKey('currentVersion')
    }

    @Unroll
    def "without the alert item platformUpdate asks the platform's latest-version check (latest=#latest)"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> JsonOutput.toJson([version: '2.5.2.129', alerts: [alertItems: []]]) }
        script.metaClass.getLatestAvailablePlatformVersion = { -> latest }

        when:
        def r = script.toolGetHubInfo([:])

        then:
        r.platformUpdate.available == available
        r.platformUpdate.availableVersion == version

        where:
        latest      | available | version
        '2.5.2.134' | true      | '2.5.2.134'
        '2.5.2.129' | false     | null
        '2.5.2.120' | false     | null
        '2.5.10.1'  | true      | '2.5.10.1'
    }

    def "an unparseable latest version leaves platformUpdate unknown rather than guessing"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> JsonOutput.toJson([version: '2.5.2.129', alerts: [alertItems: []]]) }
        script.metaClass.getLatestAvailablePlatformVersion = { -> '2.5.2.134-beta' }

        when:
        def r = script.toolGetHubInfo([:])

        then:
        r.platformUpdate.available == null
        r.platformUpdate.note.contains('Check for Updates')
    }

    def "platformUpdate stays null with a note when neither the alert nor the platform check answers"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> JsonOutput.toJson([version: '2.5.2.129', alerts: [alertItems: []]]) }
        script.metaClass.getLatestAvailablePlatformVersion = { -> throw new RuntimeException('cloud down') }

        when:
        def r = script.toolGetHubInfo([:])

        then:
        r.platformUpdate.available == null
        r.platformUpdate.note.contains('Check for Updates')
    }

    def "healthAlerts skip the alert feed on firmware before 2.5.2.129"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.120')

        when:
        def out = script._healthAlertsFromHub2([safeMode: false, alerts: [hubLoadElevated: true]])

        then:
        !hubGet.calls.any { it.path == '/hub/alertsJson' }
        !out.toString().contains('unavailable')
    }

    def "healthAlerts prefer the /hub/alertsJson feed: items with dismissal handles and spammyDeviceDetails"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }
        hubGet.register('/hub/alertsJson') { p ->
            JsonOutput.toJson([alertItems: [[key: 'SPAMMY_DEVICES', message: "Too many <a href='/device/list'>events</a>", dismissible: true, version: '3']],
                               spammyDeviceDetails: [[id: 12, name: 'Chatty', count: '900']], maxEvents: 11, maxStates: '20'])
        }

        when:
        def r = script.toolGetHubInfo([includeHealthAlerts: true])

        then:
        r.healthAlerts.active == ['SPAMMY_DEVICES']
        r.healthAlerts.items == [[key: 'SPAMMY_DEVICES', message: 'Too many events', version: '3', dismissible: true]]
        r.healthAlerts.details.spammyDeviceDetails[0].name == 'Chatty'
        r.healthAlerts.details.maxEvents == 11
    }

    def "healthAlerts fall back to the hub data alert block when the feed is unreadable"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }

        when:
        def r = script.toolGetHubInfo([includeHealthAlerts: true])

        then:
        r.healthAlerts.active == ['PLATFORM_UPDATE_AVAILABLE']
        r.healthAlerts.items[0].version == '2.5.2.134'
    }

    def "includeSubscriptions reports every service the hub lists, known or new"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }
        hubGet.register('/hub/subscriptions/json') { p ->
            JsonOutput.toJson([loaded: true, updatedAt: 1791442961968L,
                hubProtect: [isActive: true, pendingCancellation: false, end_ts: '2027-08-13T20:51:56.000Z', trialAvailable: false],
                remoteAdmin: [isActive: true, pendingCancellation: false, end_ts: '2027-08-13T20:51:56.000Z', trialAvailable: false],
                cloudExtend: [isActive: false, pendingCancellation: false, end_ts: null, trialAvailable: true],
                fullLocalBackup: [isActive: true, pendingCancellation: true, end_ts: '2027-08-13T20:51:56.000Z', trialAvailable: false],
                remoteAccessOwner: false,
                someFutureService: [isActive: true, pendingCancellation: false, end_ts: null, trialAvailable: false],
                notAService: [colour: 'blue'],
                hasAvailableTrial: true, fullLocalBackupSupported: false])
        }

        when:
        def r = script.toolGetHubInfo([includeSubscriptions: true])

        then:
        r.subscriptions.hubProtect == [active: true, pendingCancellation: false, endsAt: '2027-08-13T20:51:56.000Z', trialAvailable: false]
        r.subscriptions.cloudExtend == [active: false, pendingCancellation: false, endsAt: null, trialAvailable: true]
        r.subscriptions.fullLocalBackup.pendingCancellation == true
        r.subscriptions.keySet() == ['hubProtect', 'remoteAdmin', 'cloudExtend', 'fullLocalBackup', 'someFutureService',
            'fullLocalBackupSupported', 'hasAvailableTrial', 'loaded', 'updatedAt'] as Set
        r.subscriptions.fullLocalBackupSupported == false
        r.subscriptions.hasAvailableTrial == true
    }

    def "hub_get_info leaves subscriptions out unless asked"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }

        when:
        def r = script.toolGetHubInfo([:])

        then:
        !r.containsKey('subscriptions')
        !hubGet.calls.any { it.path == '/hub/subscriptions/json' }
    }

    @spock.lang.Unroll
    def "dismissAlert sends key and version #version to /hub/dismissAlert"() {
        given:
        hubGet.register('/hub/dismissAlert') { p -> '' }

        when:
        def r = script.toolSetSystemSettings([dismissAlert: [key: 'PLATFORM_UPDATE_AVAILABLE', version: version]])

        then:
        r.success == true
        r.applied == ['dismissAlert']
        hubGet.calls.find { it.path == '/hub/dismissAlert' }.params == [key: 'PLATFORM_UPDATE_AVAILABLE', version: version.toString()]

        where:
        version << ['2.5.2.134', 0]
    }

    def "a failed dismissal says the network leg in the same call was not sent"() {
        given:
        enableWrite()
        hubGet.register('/hub/dismissAlert') { p -> throw new FakeHttpException(400) }

        when:
        def r = script.toolSetSystemSettings([dismissAlert: [key: 'NOPE'], network: [ethernetAutoneg: 'AUTONEG'], confirm: true])

        then:
        r.success == false
        r.note.contains('Not sent: network')
    }

    def "healthAlerts mark an unreadable 2.5.2.129 alert feed"() {
        given:
        sharedLocation.hub = hubOnFirmware('2.5.2.129')
        hubGet.register('/hub2/hubData') { p -> HUB_DATA_252 }

        when:
        def r = script.toolGetHubInfo([includeHealthAlerts: true])

        then:
        r.healthAlerts.details.feed == 'unavailable'
    }

    def "dismissAlert without a key is refused before any hub call"() {
        when:
        script.toolSetSystemSettings([dismissAlert: [version: '1']])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('dismissAlert must be {key')
        hubGet.calls.isEmpty()
    }

    @Unroll
    def "dismissAlert reaches the hub through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/hub/dismissAlert') { p -> '' }

        when:
        def response = mcpDriver.callTool('hub_set_system_settings', [dismissAlert: [key: 'POWER_LOSS_RECOVERED']])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.applied == ['dismissAlert']
        hubGet.calls.find { it.path == '/hub/dismissAlert' }.params == [key: 'POWER_LOSS_RECOVERED']

        where:
        useGateways << [true, false]
    }

    def "hub_update_firmware drops the owner's account email from the check payload"() {
        expect:
        !script._parseFirmwareCheck('{"version":"2.5.2.134","accountEmails":["a@b.c"]}').containsKey('accountEmails')
        script._parseFirmwareCheck('{"version":"2.5.2.134","accountEmails":["a@b.c"]}').version == '2.5.2.134'
    }

    def "hub_update_firmware never returns an update-check answer it cannot redact"() {
        when:
        def r = script._parseFirmwareCheck(raw)

        then:
        r.parseError
        !r.toString().contains('a@b.c')

        where:
        raw << ['["accountEmails","a@b.c"]', '{"accountEmails":["a@b.c"]', 'accountEmails=a@b.c']
    }

    // ---------------- Logs page: cloud calls ----------------

    def "cloudCalls lists each app's calls with its hourly series newest first, busiest app first"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/cloudCalls/json') { p ->
            JsonOutput.toJson([apps: [[id: 72, name: 'Google Home', installed: true, total: 57, currentHour: 2],
                                      [id: 194, name: 'MCP Rule Server', installed: true, total: 159, currentHour: 0]],
                               hours: [[appId: 72, hourStart: 1000L, count: 2], [appId: 72, hourStart: 2000L, count: 3], [appId: 194, hourStart: 1000L, count: 4]],
                               timeZone: 'US/Eastern', startedAt: 500L])
        }

        when:
        def r = script.toolGetHubLogs([mode: 'cloudCalls'])
        def one = script.toolGetHubLogs([mode: 'cloudCalls', appId: '72'])

        then:
        r.entries*.name == ['MCP Rule Server', 'Google Home']
        r.entries[1].hours*.count == [3, 2]
        r.entries[1].installed == true
        r.entries[1].currentHour == 2
        r.timeZone == 'US/Eastern'
        r.countingSince != null
        one.entries*.id == [72]
    }

    def "cloudCalls keeps the newest 48 hours of an app's series"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/cloudCalls/json') { p ->
            JsonOutput.toJson([apps: [[id: 1, name: 'A', total: 99]], hours: (1..60).collect { [appId: 1, hourStart: it * 3600000L, count: 1] }])
        }

        expect:
        script.toolGetHubLogs([mode: 'cloudCalls']).entries[0].hours.size() == 48
    }

    def "stats rows carry each device's own cloud-call count"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/json') { p -> JsonOutput.toJson([uptime: '1d', deviceStats: [[id: 1, name: 'D', pct: 1.0, cloudCallCount: 4]], appStats: []]) }

        expect:
        script.toolGetHubLogs([mode: 'devices']).entries[0].cloudCallCount == 4
    }

    // ---------------- radio reads ----------------

    def "includeDevices is gone: dispatch refuses it as an unknown argument before any hub call"() {
        given:
        settingsMap.enableRead = true

        when:
        def response = mcpDriver.callTool('hub_get_radio_details', [radio: 'zigbee', includeDevices: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.startsWith('Unknown hub_get_radio_details argument: includeDevices.')
        hubGet.calls.isEmpty()
    }

    def "includeStatus adds the Z-Wave JS, Z-Wave local backup and batch firmware pollers"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: false]) }
        hubGet.register('/hub/zwave2/updateStatus') { p -> JsonOutput.toJson([updateInProgress: false, zwaveJSReady: false]) }
        hubGet.register('/hub/zwave/localBackup/status') { p -> JsonOutput.toJson([available: false, entitled: true, firmwareVersion: '7.18']) }
        hubGet.register('/hub/zwave/deviceFirmware/batchProgress') { p -> JsonOutput.toJson([success: false, message: 'Batch firmware updates require Z-Wave JS']) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeStatus: true])

        then:
        r.status.zwaveJs.zwaveJSReady == false
        r.status.zwaveLocalBackup.entitled == true
        r.status.zwaveFirmwareBatch.message.contains('Z-Wave JS')
    }

    @Unroll
    def "nodeId adds Z-Wave JS node details only on a Z-Wave JS hub (zwaveJS=#js)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true, zwaveJS: js]) }
        hubGet.register('/hub/zwave2/getNodeState') { p -> 'Done' }
        hubGet.register('/hub/zwave2/nodeDetails') { p -> JsonOutput.toJson([nodeId: 5, commandClasses: []]) }
        hubGet.register('/hub/zwave2/linkReliability/status') { p -> JsonOutput.toJson([running: false]) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', nodeId: '5'])

        then:
        r.containsKey('nodeDetails') == js
        r.containsKey('linkReliability') == js
        r.containsKey('nodeDetailsNote') == !js

        where:
        js << [true, false]
    }

    def "includeFirmware with nodeId reads the node's targets, offered updates, progress and batch candidates"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        ['/hub/zwave/deviceFirmware/devices', '/hub/zwave/deviceFirmware/files', '/hub/zwave/deviceFirmware/details',
         '/hub/zwave/deviceFirmware/available', '/hub/zwave/deviceFirmware/progress', '/hub/zwave/deviceFirmware/batchCandidates'].each { ep ->
            hubGet.register(ep) { p -> JsonOutput.toJson([success: true, path: ep]) }
        }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', includeFirmware: true, nodeId: '9'])

        then:
        r.firmware.node.keySet() == ['details', 'available', 'progress', 'batchCandidates'] as Set
        hubGet.calls.findAll { it.path == '/hub/zwave/deviceFirmware/available' }*.params == [[nodeId: '9']]
    }

    def "radio='matter' attaches the hub's Matter Wi-Fi credentials (never a password)"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/matterDetails/json') { p -> JsonOutput.toJson([enabled: true]) }
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: 'Home', storedSsid: 'Home', hasStoredPassword: true, passwordPlaceholder: '********', availableNetworks: ['Home']]) }

        when:
        def r = script.toolGetRadioDetails([radio: 'matter'])

        then:
        r.wifiCredentials.storedSsid == 'Home'
        !JsonOutput.toJson(r).contains('"password"')
    }

    def "backupJobId reads the Z-Wave backup job"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/zwaveDetails/json') { p -> '{}' }
        hubGet.register('/hub/zwave/localBackup/job/job-1') { p -> JsonOutput.toJson([stage: 'DONE', percent: 100]) }

        when:
        def r = script.toolGetRadioDetails([radio: 'zwave', backupJobId: 'job-1'])

        then:
        r.zwaveBackupJob.stage == 'DONE'
    }

    // ---------------- Z-Wave writes ----------------

    def "hub_set_zwave zwaveJs switches the stack and is confirm-gated and sent alone"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> '{"zwaveJS":false}' }
        hubGet.register('/hub/zwave2/enable') { p -> '{"success":true}' }

        when:
        def r = script.toolSetZwave([zwaveJs: true, confirm: true])

        then:
        r.success == true
        r.changed == true
        r.rebooting == true
        hubGet.calls*.path == ['/hub/zwaveDetails/json', '/hub/zwave2/enable']
    }

    def "hub_set_zwave zwaveJs does nothing when the hub already runs that stack"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> '{"zwaveJS":true}' }

        when:
        def r = script.toolSetZwave([zwaveJs: true, confirm: true])

        then:
        r.success == true
        r.changed == false
        !hubGet.calls.any { it.path == '/hub/zwave2/enable' }
    }

    @Unroll
    def "hub_set_zwave zwaveJs reports #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> details }
        hubGet.register('/hub/zwave2/enable') { p -> if (failure != null) throw failure; answer }

        when:
        def r = script.toolSetZwave([zwaveJs: true, confirm: true])

        then:
        r.success == false
        (r.outcome == 'unknown') == unknown
        r.error.contains(expected)

        where:
        label                           | details             | answer                | failure                            | unknown | expected
        'an unreadable stack'           | '<html>'            | null                  | null                               | false   | 'Could not read'
        'a non-JSON answer as refused'  | '{"zwaveJS":false}' | 'ok'                  | null                               | false   | 'refused'
        'an HTTP error as a refusal'    | '{"zwaveJS":false}' | null                  | new FakeHttpException(404)         | false   | 'refused'
        'no answer as unknown'          | '{"zwaveJS":false}' | null                  | new RuntimeException('Read timed out') | true | 'no answer'
    }

    @Unroll
    def "hub_set_zwave zwaveJs is refused before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolSetZwave(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                 | args                                         | expected
        'no confirm'          | [zwaveJs: false]                             | 'You must set confirm=true'
        'combined with enabled' | [zwaveJs: true, enabled: true, confirm: true] | 'send it on its own call'
        'not a boolean'       | [zwaveJs: 'yes', confirm: true]              | 'zwaveJs must be true'
    }

    def "hub_set_zwave reports the hub's refusal of the stack switch"() {
        given:
        enableWrite()
        hubGet.register('/hub/zwaveDetails/json') { p -> '{"zwaveJS":true}' }
        hubGet.register('/hub/zwave2/disable') { p -> '{"success":false,"message":"not available"}' }

        when:
        def r = script.toolSetZwave([zwaveJs: false, confirm: true])

        then:
        r.success == false
        r.error.contains('not available')
    }

    // The enable call is also what makes the hub download Z-Wave JS, so a refusal carries the hub's own state after it.
    def "hub_set_zwave zwaveJs refusal returns the hub's message, its stack state and the interview progress"() {
        given:
        enableWrite()
        int reads = 0
        hubGet.register('/hub/zwaveDetails/json') { p ->
            ++reads == 1 ? '{"zwaveJS":false}' :
                '{"zwaveJS":false,"zwaveJSInstallationValid":false,"stackSelectionInProgress":true,"updateInProgress":true}'
        }
        hubGet.register('/hub/zwave2/enable') { p -> '{"success":false,"message":"Z-Wave JS is downloading"}' }
        hubGet.register('/hub/zwave2/updateStatus') { p ->
            '{"updateInProgress":true,"zwaveJSReady":false,"zwaveJSVersion":null,"interviewStatus":{"totalNodes":3,"completedNodes":1,"pendingNodes":2,"nodes":[{"nodeId":2,"interviewComplete":true}]}}'
        }

        when:
        def r = script.toolSetZwave([zwaveJs: true, confirm: true])

        then:
        r.success == false
        r.error == 'The hub refused the Z-Wave stack switch: Z-Wave JS is downloading'
        r.zwaveJSInstallationValid == false
        r.stackSelectionInProgress == true
        r.updateInProgress == true
        r.interviewStatus == [totalNodes: 3, completedNodes: 1, pendingNodes: 2]
        !(r.note ?: '').contains('downloaded on the hub')
        hubGet.calls*.path == ['/hub/zwaveDetails/json', '/hub/zwave2/enable', '/hub/zwaveDetails/json', '/hub/zwave2/updateStatus']
    }

    def "reinterview, link test and cc_command send the node-state requests"() {
        given:
        enableWrite()
        zwaveDetails()
        def posts = jsonPosts()
        hubGet.register('/hub/zwave2/reinterview') { p -> 'ok' }

        when:
        def re = script.toolCallZwave([action: 'reinterview', nodeId: '12'])
        def lt = script.toolCallZwave([action: 'link_test_start', nodeId: '12', linkTest: [rounds: 5], confirm: true])
        def ls = script.toolCallZwave([action: 'link_test_stop', nodeId: '12'])
        def cc = script.toolCallZwave([action: 'cc_command', nodeId: '12', cc: [commandClass: 37, methodName: 'set', args: [true]], confirm: true])

        then:
        re.success && lt.success && ls.success && cc.success
        hubGet.calls.find { it.path == '/hub/zwave2/reinterview' }.params == [node: '12']
        posts[0] == [path: '/hub/zwave2/linkReliability/start', body: [nodeId: 12, rounds: 5, intervalMs: 1000]]
        posts[1] == [path: '/hub/zwave2/linkReliability/abort', body: [nodeId: 12]]
        posts[2] == [path: '/hub/zwave2/ccCommand', body: [nodeId: 12, endpoint: 0, commandClass: 37, methodName: 'set', args: [true]]]
    }

    def "cc_command takes a 0x hex command class"() {
        given:
        enableWrite()
        zwaveDetails()
        def posts = jsonPosts()

        when:
        def r = script.toolCallZwave([action: 'cc_command', nodeId: '12', cc: [commandClass: '0x25', methodName: 'get', endpoint: '1'], confirm: true])

        then:
        r.success == true
        posts[0].body.commandClass == 37
        posts[0].body.endpoint == 1
    }

    def "an unreadable radio answer is not reported as success"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [_unparseable: true, message: '<html>login</html>'] }

        when:
        def cc = script.toolCallZwave([action: 'cc_command', nodeId: '12', cc: [commandClass: 37, methodName: 'get'], confirm: true])
        def fw = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start_available', nodeId: '4', updateId: 'u-1', confirm: true])

        then:
        cc.success == false
        fw.success == false
    }

    def "link_test_start is refused without confirm, before anything is sent"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallZwave([action: 'link_test_start', nodeId: '12'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm')
        posts.isEmpty()
    }

    @Unroll
    def "cc_command is refused before anything is sent: #label"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallZwave([action: 'cc_command', nodeId: node] + extra)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        posts.isEmpty()

        where:
        label               | node  | extra                                                                   | expected
        'no confirm'        | '12'  | [cc: [commandClass: 37, methodName: 'get']]                             | 'You must set confirm=true'
        'no method'         | '12'  | [cc: [commandClass: 37], confirm: true]                                 | 'cc_command requires cc='
        'node not a number' | 'abc' | [cc: [commandClass: 37, methodName: 'get'], confirm: true]              | "nodeId must be a decimal Z-Wave node number, got 'abc'"
        'node checked first'| 'abc' | [cc: [commandClass: 37, methodName: 'get']]                             | "nodeId must be a decimal Z-Wave node number, got 'abc'"
        'args not a list'   | '12'  | [cc: [commandClass: 37, methodName: 'get', args: 'x'], confirm: true]   | 'cc.args must be an array'
        'class not a number'| '12'  | [cc: [commandClass: 'zz', methodName: 'get'], confirm: true]            | "cc.commandClass must be a whole number of 0 or more (decimal or 0x hex), got 'zz'"
    }

    def "local_backup_create starts a job and local_backup_keys normalizes the keys"() {
        given:
        enableWrite()
        def posts = jsonPosts()
        script.metaClass.hubInternalPost = { String path, Map body = null, int t = 30, boolean r = false -> '{"success":true,"jobId":"job-9"}' }

        when:
        def c = script.toolCallZwave([action: 'local_backup_create'])
        def k = script.toolCallZwave([action: 'local_backup_keys', importId: 'imp-1',
                                      securityKeys: [S0_Legacy: ' 0xAABBCCDDEEFF00112233445566778899 ', S2_Unauthenticated: 'c' * 32, S2_Authenticated: 'd' * 32,
                                                      S2_AccessControl: 'e' * 32, longRange: [S2_Authenticated: '0x' + '1' * 32]]])

        then:
        c.success == true
        c.jobId == 'job-9'
        k.success == true
        posts[0].path == '/hub/zwave/localBackup/securityKeys/imp-1'
        posts[0].body.securityKeys.S0_Legacy == 'AABBCCDDEEFF00112233445566778899'
        posts[0].body.securityKeysLongRange == [S2_Authenticated: '1' * 32]
        !posts[0].body.securityKeys.containsKey('longRange')
    }

    @Unroll
    def "Z-Wave argument objects refuse unknown keys and bad numbers: #label"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallZwave([nodeId: '12', confirm: true] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == expected
        posts.isEmpty()

        where:
        label                      | args                                                                              | expected
        'snake_case linkTest key'  | [action: 'link_test_start', linkTest: [interval_ms: 5000]]                       | 'Unknown linkTest field(s): interval_ms. Valid: rounds, intervalMs.'
        'snake_case cc key'        | [action: 'cc_command', cc: [command_class: 37, methodName: 'get']]               | 'Unknown cc field(s): command_class. Valid: commandClass, methodName, endpoint, args.'
        'negative endpoint'        | [action: 'cc_command', cc: [commandClass: 37, methodName: 'get', endpoint: -1]]  | "cc.endpoint must be a whole number of 0 or more (decimal or 0x hex), got -1."
        'oversized command class'  | [action: 'cc_command', cc: [commandClass: '99999999999', methodName: 'get']]     | "cc.commandClass must be a whole number of 0 or more (decimal or 0x hex), got '99999999999'."
        'unknown cc key'           | [action: 'cc_command', cc: [commandClass: 37, methodName: 'get', cmd: 'x']]      | 'Unknown cc field(s): cmd. Valid: commandClass, methodName, endpoint, args.'
    }

    def "a firmware batch refuses its old snake_case node list before anything is sent"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_batch_start', nodeId: '4',
                                       batch: [node_ids: ['5']], fileName: 'fw.otz', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == 'Unknown batch field(s): node_ids. Valid: nodeIds, inactivityTimeoutSeconds.'
        posts.isEmpty()
    }

    def "local_backup_download without confirm is refused, and the hub's own error is kept"() {
        given:
        enableWrite()
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> [status: 200, error: 'Job not complete'] }

        when:
        script.toolCallZwave([action: 'local_backup_download', jobId: 'job-9'])

        then:
        thrown(IllegalArgumentException)

        when:
        def r = script.toolCallZwave([action: 'local_backup_download', jobId: 'job-9', confirm: true])

        then:
        r.success == false
        r.error.contains('Job not complete')
    }

    @Unroll
    def "#action refuses a confirm that is not a JSON boolean (#confirm) before touching the hub"() {
        given:
        enableWrite()
        def calls = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> calls << path; [status: 200, bytes: new byte[1]] }
        script.metaClass._fetchCappedBackup = { String u, long cap -> calls << u; [bytes: new byte[1]] }

        when:
        script.toolCallZwave([action: action, confirm: confirm] + extra)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == "confirm must be true or false (got ${shown}): send the JSON boolean, not text or a number."
        calls.isEmpty()

        where: 'text is quoted, a number is not'
        action                  | extra                                          | confirm | shown
        'local_backup_download' | [jobId: 'job-9']                               | 'false' | "'false'"
        'local_backup_download' | [jobId: 'job-9']                               | 1       | '1'
        'local_backup_import'   | [backupUrl: 'https://example.com/z.tar.gz']   | 'false' | "'false'"
        'local_backup_import'   | [backupUrl: 'https://example.com/z.tar.gz']   | 'true'  | "'true'"
    }

    @Unroll
    def "#action refuses confirm=false before touching the hub"() {
        given:
        enableWrite()
        def calls = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> calls << path; [status: 200, bytes: new byte[1]] }
        script.metaClass._fetchCappedBackup = { String u, long cap -> calls << u; [bytes: new byte[1]] }

        when:
        script.toolCallZwave([action: action, confirm: false] + extra)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('pass confirm=true')
        calls.isEmpty()

        where:
        action                  | extra
        'local_backup_download' | [jobId: 'job-9']
        'local_backup_import'   | [backupUrl: 'https://example.com/z.tar.gz']
    }

    def "a single-device firmware start reports the hub's refusal and defaults the target to 0"() {
        given:
        enableWrite()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << new JsonSlurper().parseText(body); [success: false, message: 'Node busy']
        }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start', nodeId: '12', fileName: 'fw.otz', confirm: true])

        then:
        r.success == false
        r.error.contains('Node busy')
        posts[0].target == 0
    }

    @Unroll
    def "local_backup_keys refuses keys that are not network keys: #label"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallZwave([action: 'local_backup_keys', importId: 'imp-1', securityKeys: keys])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == expected
        posts.isEmpty()

        where:
        label            | keys                                                    | expected
        'grant booleans' | [S2_Authenticated: true]                                | 'securityKeys.S2_Authenticated must be a 32-hex-digit network key.'
        'short hex'      | [S0_Legacy: 'aabb']                                     | 'securityKeys.S0_Legacy must be a 32-hex-digit network key.'
        'unknown name'   | [S2Authenticated: 'a' * 32]                             | 'Unknown securityKeys key(s): S2Authenticated. Valid: S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl, longRange.'
        'old long range' | [S0_Legacy: 'a' * 32, long_range: [S2_Authenticated: 'b' * 32]] | 'Unknown securityKeys key(s): long_range. Valid: S0_Legacy, S2_Unauthenticated, S2_Authenticated, S2_AccessControl, longRange.'
        'bad long range' | [S0_Legacy: 'a' * 32, longRange: [S0_Legacy: 'a' * 32]] | 'Unknown securityKeys.longRange key(s): S0_Legacy. Valid: S2_Authenticated, S2_AccessControl.'
        'long range text'| [S0_Legacy: 'a' * 32, longRange: 'b' * 32]              | 'securityKeys.longRange must be an object: {S2_Authenticated, S2_AccessControl}.'
    }

    def "local_backup_download saves the finished archive to File Manager"() {
        given:
        enableWrite()
        def saved = [:]
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> saved.path = path; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> saved.name = name; saved.size = bytes.length }

        when:
        def r = script.toolCallZwave([action: 'local_backup_download', jobId: 'job-9', confirm: true])

        then:
        r.success == true
        saved.path == '/hub/zwave/localBackup/download/job-9'
        saved.name == 'zwave-backup-job-9.tar.gz'
        saved.size == 4
        r.note.contains('security keys') && r.note.contains('hub_delete_file')
    }

    def "local_backup_download refuses a reply that is not an archive"() {
        given:
        enableWrite()
        def saved = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> [status: 200, bytes: '<html>Login</html>'.getBytes('UTF-8')] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> saved << name }

        when:
        def r = script.toolCallZwave([action: 'local_backup_download', jobId: 'job-9', confirm: true])

        then:
        r.success == false
        r.error.contains('Login')
        saved.isEmpty()
    }

    def "local_backup_import uploads the fetched backup and returns the importId"() {
        given:
        enableWrite()
        def up = [:]
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> 'NVM'.getBytes('UTF-8') }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> up.path = path; up.fileName = fileName; [success: true, importId: 'imp-7'] }

        when:
        def r = script.toolCallZwave([action: 'local_backup_import', backupUrl: 'https://files.example.com/dir/net.tar.gz?dl=1', confirm: true])

        then:
        r.success == true
        r.importId == 'imp-7'
        up == [path: '/hub/zwave/localBackup/upload', fileName: 'net.tar.gz']
    }

    @Unroll
    def "local_backup_import names #label"() {
        given:
        enableWrite()
        def up = [:]
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> body }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> up.fileName = fileName; [success: true, importId: 'imp-8'] }

        when:
        script.toolCallZwave([action: 'local_backup_import', backupUrl: url, confirm: true])

        then:
        up.fileName == expected

        where:
        label                      | url                          | body                                     | expected
        'a gzip by its content'          | 'https://h/x/download.php'   | ([0x1f, 0x8b, 8, 0] as byte[])           | 'zwave-backup.tar.gz'
        'a zip by its content'           | 'https://h/dl?id=5'          | ([0x50, 0x4b, 3, 4] as byte[])           | 'zwave-backup.zip'
        'another file by its link'       | 'https://h/x/net.bkp'        | 'NVM'.getBytes('UTF-8')                  | 'net.bkp'
        'another file with no extension' | 'https://h/dl?id=6'          | 'NVM'.getBytes('UTF-8')                  | 'zwave-backup.bin'
    }

    def "local_backup_import fails when the hub accepts the upload but returns no importId"() {
        given:
        enableWrite()
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> 'NVM'.getBytes('UTF-8') }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true] }

        when:
        def r = script.toolCallZwave([action: 'local_backup_import', backupUrl: 'https://h/x/net.tar.gz', confirm: true])

        then:
        r.success == false
        r.error == 'The hub accepted the upload but returned no importId, so it cannot be inspected or restored.'
        r.importId == null
    }

    def "local_backup_restore, firmware-service and batch flashes go through the destructive tool"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        def rs = script.toolCallDestructiveOps([target: 'zwave', action: 'local_backup_restore', importId: 'imp-1', confirm: true])
        def sa = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start_available', nodeId: '4', updateId: 'u-1', confirm: true])
        def sb = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_batch_start', nodeId: '4', batch: [nodeIds: ['5', '6']], fileName: 'fw.otz', confirm: true])
        def sba = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_batch_start_available', nodeId: '4', batch: [nodeIds: ['5'], inactivityTimeoutSeconds: 120], updateId: 'u-1', confirm: true])
        def ab = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_batch_abort', confirm: true])

        then:
        [rs, sa, sb, sba, ab].every { it.success == true }
        posts*.path == ['/hub/zwave/localBackup/restore/imp-1', '/hub/zwave/deviceFirmware/startAvailable',
                        '/hub/zwave/deviceFirmware/startBatch', '/hub/zwave/deviceFirmware/startAvailableBatch', '/hub/zwave/deviceFirmware/abortBatch']
        posts[0].body == [confirmation: 'RESTORE']
        posts[1].body == [nodeId: 4, updateId: 'u-1']
        posts[2].body == [sourceNodeId: 4, nodeIds: [5, 6], inactivityTimeoutSeconds: 600, target: 0, fileName: 'fw.otz']
        posts[3].body == [sourceNodeId: 4, nodeIds: [5], inactivityTimeoutSeconds: 120, updateId: 'u-1']
        posts[4].body == [:]
    }

    // The hub's answer on 2.5.3.158 (legacy stack, no batch running).
    def "a refused batch abort is success:false with the hub's message"() {
        given:
        enableWrite()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << [path: path, body: new JsonSlurper().parseText(body)]
            [success: false, message: 'Failed to abort batch firmware update: Batch firmware updates require Z-Wave JS']
        }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_batch_abort', confirm: true])

        then:
        posts*.path == ['/hub/zwave/deviceFirmware/abortBatch']
        r.success == false
        r.error == 'The hub did not abort the firmware update: Failed to abort batch firmware update: Batch firmware updates require Z-Wave JS'
        r.response.success == false
    }

    def "a refused firmware start surfaces the hub's message"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [success: false, message: 'Not allowed over Remote Admin'] }

        when:
        def r = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_start_available', nodeId: '4', updateId: 'u-1', confirm: true])

        then:
        r.success == false
        r.error.contains('Remote Admin')
    }

    // Answers hubs gave on 2.5.3.161: an abort with no update running, and a hub that does not
    // support the Zigbee firmware update.
    def "a refused firmware abort and a refused Zigbee firmware update surface the hub's message"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [success: false, message: 'Failed to abort firmware update: Cannot invoke method getDataValue() on null object'] }
        hubGet.register('/hub/zigbeeDetails/json') { p -> '{"enabled":true,"firmwareUpdateAvailable":true,"firmwareUpdateInProgress":false}' }
        hubGet.register('/hub/zigbee/enable/false') { p -> '{"success":true}' }
        hubGet.register('/hub/zigbee/updateFirmware/latest') { p -> '{"message":"Zigbee firmware updates are supported on C-8 Pro hubs only","success":false}' }

        when:
        def ab = script.toolCallDestructiveOps([target: 'zwave', action: 'device_firmware_abort', nodeId: '5', confirm: true])
        def zf = script.toolCallDestructiveOps([target: 'zigbee', action: 'zigbee_firmware', confirm: true])

        then:
        ab.success == false
        ab.error == 'Abort failed: Failed to abort firmware update: Cannot invoke method getDataValue() on null object'
        ab.note == "hub_get_radio_details(radio='zwave', includeFirmware=true, nodeId='5') shows the radio's state and the node's firmware progress."
        zf.success == false
        zf.error == 'The hub did not update the Zigbee firmware: Zigbee firmware updates are supported on C-8 Pro hubs only'
        zf.note.startsWith('Zigbee was stopped for the update. Turn it back on with hub_set_zigbee(enabled=true)')
        zf.response.success == false
    }

    // ---------------- Matter ----------------

    def "pair sends the 2.5.2 network-credentials request with the hub's stored Wi-Fi by default"() {
        given:
        enableWrite()
        def posts = jsonPosts()
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: 'Home', storedSsid: 'Home', hasStoredPassword: true, passwordPlaceholder: '********']) }

        when:
        def r = script.toolCallMatter([action: 'pair', setupCode: ' 12345678901 '])

        then:
        r.success == true
        r.nodeId == '7'
        posts == [[path: '/hub/matter/pairWithNetworkCredentials', body: [setupCode: '12345678901', ssid: 'Home', password: '********']]]
        !hubGet.calls.any { it.path == '/hub/matter/pair' }
    }

    def "pair is refused when the hub's Wi-Fi network cannot be read"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        def r = script.toolCallMatter([action: 'pair', setupCode: '1'])

        then:
        r.success == false
        r.error.contains('Wi-Fi')
        posts.isEmpty()
    }

    def "pair on a network without a stored password needs wifiPassword"() {
        given:
        enableWrite()
        def posts = jsonPosts()
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: 'Guest', storedSsid: 'Home', hasStoredPassword: true, passwordPlaceholder: '********']) }

        when:
        script.toolCallMatter([action: 'pair', setupCode: '1'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('wifiPassword')
        posts.isEmpty()
    }

    // Only current stable firmware is supported: no setup-code-only fallback for an older version string.
    def "pair always sends the network-credentials request, whatever firmware the hub reports"() {
        given:
        enableWrite()
        sharedLocation.hub = hubOnFirmware('2.5.1.181')
        def posts = jsonPosts()
        hubGet.register('/hub/matter/pair') { p -> '7' }
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: '', storedSsid: '', hasStoredPassword: false]) }

        when:
        script.toolCallMatter([action: 'pair', setupCode: '123'])

        then:
        posts*.path == ['/hub/matter/pairWithNetworkCredentials']
        !hubGet.calls.any { it.path == '/hub/matter/pair' }
    }

    def "pair with an explicit network sends it and skips the stored credentials"() {
        given:
        enableWrite()
        def posts = jsonPosts()

        when:
        script.toolCallMatter([action: 'pair', setupCode: '1', wifiSsid: 'Guest', wifiPassword: 'pw'])

        then:
        posts[0].body == [setupCode: '1', ssid: 'Guest', password: 'pw']
        !hubGet.calls.any { it.path == '/hub/matter/wifiCredentials' }
    }

    @Unroll
    def "pair fails when the hub returns #label"() {
        given:
        enableWrite()
        hubGet.register('/hub/matter/wifiCredentials') { p -> '{}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> answer }

        when:
        def r = script.toolCallMatter([action: 'pair', setupCode: '1'])

        then:
        r.success == false

        where:
        label         | answer
        'nodeId 0'    | [nodeId: 0]
        'no node'     | [:]
    }

    def "pair with the stored network's SSID and no password sends the placeholder"() {
        given:
        enableWrite()
        def posts = jsonPosts()
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: 'Guest', storedSsid: 'Home', hasStoredPassword: true, passwordPlaceholder: '********']) }

        when:
        script.toolCallMatter([action: 'pair', setupCode: '1', wifiSsid: 'Home'])

        then:
        posts[0].body == [setupCode: '1', ssid: 'Home', password: '********']
    }

    def "wifiPassword without wifiSsid is refused"() {
        when:
        script.toolCallMatter([action: 'pair', setupCode: '1', wifiPassword: 'pw'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('wifiSsid')
    }

    def "a nodeId of 0 is a failed pairing; cancel_pair calls cancelPair"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [nodeId: '0', error: 'bad code'] }
        hubGet.register('/hub/matter/wifiCredentials') { p -> '{}' }
        hubGet.register('/hub/matter/cancelPair') { p -> '{"success":true}' }

        when:
        def failed = script.toolCallMatter([action: 'pair', setupCode: '1'])
        def cancel = script.toolCallMatter([action: 'cancel_pair', nodeId: '42'])

        then:
        failed.success == false
        failed.error.contains('bad code')
        cancel.success == true
        hubGet.calls.find { it.path == '/hub/matter/cancelPair' }.params == [nodeId: '42']
    }

    // ---------------- backups ----------------

    private void backupStubs() {
        hubGet.register('/hub2/backup/json') { p -> '{"localBackupFrequency":1,"cloudBackupFrequency":0,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"hasFullLocalBackup":true,"fullLocalBackupSupported":false,"fileManagerBackupExcludedCount":0,"lastNetworkBackupMessage":"","zwaveJsEnabled":false}' }
        hubGet.register('/hub2/networkBackup/settings') { p -> '{"enabled":true,"networkPath":"//nas/b","username":"u","password":"secret"}' }
        hubGet.register('/hub/backup/statusJson') { p -> '{"backupInProgress":false,"cloudBackupInProgress":false,"fullLocalBackupInProgress":false}' }
        script.metaClass.pauseExecution = { long ms -> null }
        script.metaClass.getHubSecurityCookie = { -> null }
    }

    def "hub_list_backups surfaces the 2.5.2 schedule fields and the network share without its password"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then:
        r.schedule.hasFullLocalBackup == true
        r.schedule.fileManagerBackupExcludedCount == 0
        r.networkBackup == [enabled: true, networkPath: '//nas/b', username: 'u', passwordSet: true]
        !JsonOutput.toJson(r).contains('secret')
        !r.partial
    }

    def "a hub without full local backups lists network backups as unavailable without asking"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }
        hubGet.register('/hub2/backup/json') { p -> '{"localBackupFrequency":1,"cloudBackupFrequency":0,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"hasFullLocalBackup":false}' }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then:
        r.networkBackup.available == false
        !hubGet.calls.any { it.path == '/hub2/networkBackup/settings' }
        !r.partial
    }

    def "an unreadable network-share block does not mark the backup listing partial"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }
        hubGet.register('/hub2/networkBackup/settings') { p -> throw new RuntimeException('HTTP 500') }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then:
        r.networkBackup.error.contains('network backup settings')
        !r.partial
        !r.containsKey('hubBackupErrors')
    }

    def "full=true creates a full backup and confirms it by a NEW full entry"() {
        given:
        backupStubs()
        int reads = 0
        hubGet.register('/hub2/localBackups') { p ->
            reads++
            reads == 1 ? '[{"name":"full_old.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-01T07:00:00+0000"}]' :
                         '[{"name":"full_new.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-08T07:00:00+0000"}]'
        }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == true
        r.full == true
        r.confirmed == true
        stateMap.lastBackupTimestamp != null
        asyncPaths == ['/hub2/createFullLocalBackup']
    }

    // A C-7 lists the archive about 8 s before it is complete; fullLocalBackupInProgress stays true until then.
    def "full=true waits until the hub has finished writing the listed archive"() {
        given:
        backupStubs()
        int statusReads = 0, listReads = 0
        hubGet.register('/hub/backup/statusJson') { p -> """{"backupInProgress":false,"cloudBackupInProgress":false,"fullLocalBackupInProgress":${++statusReads < 5}}""".toString() }
        hubGet.register('/hub2/localBackups') { p ->
            ++listReads == 1 ? '[]' : '[{"name":"full_new.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-08T07:00:00+0000"}]'
        }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == true
        statusReads == 5
    }

    @spock.lang.Unroll
    def "a listed full backup is not reported done while #label"() {
        given:
        backupStubs()
        int listReads = 0
        hubGet.register('/hub/backup/statusJson') { p -> status }
        hubGet.register('/hub2/localBackups') { p ->
            ++listReads == 1 ? '[]' : '[{"name":"full_new.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-08T07:00:00+0000"}]'
        }
        if (background) script.@mrtrWorkerSliceStartedAt = 1L

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.error.contains(error)
        r.note.contains('once its size stops changing')
        stateMap.lastBackupTimestamp == null

        cleanup:
        script.@mrtrWorkerSliceStartedAt = null

        where:
        label                                    | status                                | background | error
        'the hub is still writing it'            | '{"fullLocalBackupInProgress":true}'  | false      | 'did not finish within 57s'
        'the hub is still writing it, in a worker' | '{"fullLocalBackupInProgress":true}' | true       | 'did not finish within 150s'
        'the status cannot be read'              | '<html>login</html>'                  | false      | 'status was unreadable'
    }

    @spock.lang.Unroll
    def "a full backup that takes 25 status reads is #label"() {
        given: 'a hub making its first full backup, whose first three status reads fail'
        backupStubs()
        int statusReads = 0
        hubGet.register('/hub/backup/statusJson') { p -> ++statusReads <= 3 ? '<html>login</html>' : """{"fullLocalBackupInProgress":${statusReads < 25}}""".toString() }
        hubGet.register('/hub2/localBackups') { p -> statusReads < 24 ? '[]' : '[{"name":"full_new.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-08T07:00:00+0000"}]' }
        if (background) script.@mrtrWorkerSliceStartedAt = 1L

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == background
        r.outcome == (background ? null : 'unknown')
        statusReads == reads

        cleanup:
        script.@mrtrWorkerSliceStartedAt = null

        where:
        label                                 | background | reads
        'waited for in a worker'              | true       | 25
        'unknown to a 2025-11-25 client'      | false      | 20
    }

    // Captured on a C-7 with too little free disk space: HTTP 500 and this alert.
    private static final String DISK_ALERT = '{"alertItems":[{"key":"FULL_LOCAL_BACKUP_FAILED","message":"At least 1170722503 bytes of free disk space are required to start a full local backup. Available: 1150869504 bytes."}]}'

    def "a full backup the hub refuses returns the hub's own reason"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }
        hubGet.register('/hub/alertsJson') { p -> DISK_ALERT }
        asyncHook = { args -> script.invokeMethod(args[0] as String, [[status: 500], args[2]] as Object[]) }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.full == true
        r.scheduleUpdated == false
        !r.containsKey('outcome')
        r.error == 'The hub refused the full backup: At least 1170722503 bytes of free disk space are required to start a full local backup. Available: 1150869504 bytes.'
        r.note.startsWith('No full backup was made')
        stateMap.lastBackupTimestamp == null
        hubGet.calls.count { it.path == '/hub/backup/statusJson' } == 1
    }

    @spock.lang.Unroll
    def "a full backup the hub refuses after #label is logged as #outcome"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }
        hubGet.register('/hub/alertsJson') { p -> DISK_ALERT }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [success: true] }
        asyncHook = { args -> script.backupResponseSink([status: 500], args[2]) }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true] + settings)

        then:
        r.success == false
        r.error.startsWith('The hub refused the full backup')
        r.partial == (outcome == 'partial' ? true : null)
        script._writeOutcome(r).outcome == outcome

        where:
        label                            | settings                                  | outcome
        'the schedule was saved'         | [schedule: [hour: 3]]                     | 'partial'
        'the share settings were saved'  | [networkBackup: [networkPath: '//n/b']]   | 'partial'
        'the share was only tested'      | [testNetworkBackup: true]                 | 'failed'
        'no settings'                    | [:]                                       | 'failed'
    }

    def "a refused backup request is logged where a default log level keeps it"() {
        given:
        def levels = []
        script.metaClass.mcpLog = { String level, String component, String msg -> levels << level }

        when:
        script.backupResponseSink([status: 500], [at: 1L])

        then:
        levels == ['error']
    }

    @spock.lang.Unroll
    def "a full backup stays unknown when #label"() {
        given: 'an alert list, and the hub answering this request or an earlier one'
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[]' }
        hubGet.register('/hub/alertsJson') { p -> alerts }
        asyncHook = { args -> script.backupResponseSink([status: status], earlier ? [at: (args[2].at as Long) - 1000L] : args[2]) }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        !r.error.contains('refused')

        where:
        label                                                 | status | earlier | alerts
        'the alert is left over and the hub accepted this one' | 200    | false   | DISK_ALERT
        'an earlier request was the one refused'              | 500    | true    | DISK_ALERT
        'the request timed out'                               | 408    | false   | DISK_ALERT
        'the hub refused it without giving a reason'          | 500    | false   | '{"alertItems":[]}'
        'the hub refused it and the alerts cannot be read'    | 500    | false   | '<html>login</html>'
        'another alert is showing'                            | 500    | false   | '{"alertItems":[{"key":"HUB_LOW_MEMORY","message":"Low memory"}]}'
    }

    def "a finished backup wins over a server error on its download"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> asyncPaths ? '[{"name":"full_new.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-08T07:00:00+0000"}]' : '[]' }
        hubGet.register('/hub/alertsJson') { p -> DISK_ALERT }
        asyncHook = { args -> script.backupResponseSink([status: 500], args[2]) }

        expect:
        script.toolCreateHubBackup([full: true, confirm: true]).success == true
    }

    def "a full backup request that cannot be sent keeps the settings result"() {
        given:
        backupStubs()
        script.metaClass.getHubSecurityCookie = { -> throw new RuntimeException('no cookie') }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.scheduleUpdated == false
        script._writeOutcome(r).outcome == 'failed'
        r.error.contains('no cookie')
    }

    def "mock=true with full=true stamps the gate without a real backup"() {
        given:
        backupStubs()
        settingsMap.enableDeveloperMode = true

        when:
        def r = script.toolCreateHubBackup([full: true, mock: true, confirm: true])

        then:
        r.success == true
        asyncPaths.isEmpty()
        stateMap.lastBackupTimestamp != null
    }

    def "an unconfirmed full backup does not stamp the destructive-op gate"() {
        given:
        backupStubs()
        hubGet.register('/hub2/localBackups') { p -> '[{"name":"full_old.tar.gz","fullBackup":true,"createTimeOrig":"2026-10-01T07:00:00+0000"}]' }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.confirmed == false
        stateMap.lastBackupTimestamp == null
    }

    def "full=true on a hub without full backups is refused before the schedule is written"() {
        given:
        backupStubs()
        hubGet.register('/hub2/backup/json') { p -> '{"hasFullLocalBackup":false}' }
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posts << path; [success: true] }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true, schedule: [hour: 3]])

        then:
        r.success == false
        r.scheduleUpdated == false
        posts.isEmpty()
        asyncPaths.isEmpty()
    }

    def "full=true is refused when the hub does not offer full local backups"() {
        given:
        backupStubs()
        hubGet.register('/hub2/backup/json') { p -> '{"hasFullLocalBackup":false}' }

        when:
        def r = script.toolCreateHubBackup([full: true, confirm: true])

        then:
        r.success == false
        r.error.contains('hasFullLocalBackup')
        !hubGet.calls.any { it.path == '/hub2/localBackups' }
    }

    def "a database backup is not confirmed by a full backup that lands meanwhile"() {
        given:
        backupStubs()
        stateMap.remove('lastBackupTimestamp')
        int reads = 0
        hubGet.register('/hub2/localBackups') { p ->
            reads++
            reads == 1 ? '[{"name":"db.lzf","fullBackup":false,"createTimeOrig":"2026-10-01T07:00:00+0000"}]' :
                         '[{"name":"db.lzf","fullBackup":false,"createTimeOrig":"2026-10-01T07:00:00+0000"},{"name":"full.tar.gz","fullBackup":true,"createTimeOrig":"2099-01-01T00:00:00+0000"}]'
        }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == false
        r.confirmed == false
        stateMap.lastBackupTimestamp == null
    }

    def "networkBackup read-merges and keeps the saved password; testNetworkBackup tests the share"() {
        given:
        backupStubs()
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << [path: path, body: new JsonSlurper().parseText(body)]; [success: true, message: 'Connection successful']
        }

        when:
        def r = script.toolCreateHubBackup([networkBackup: [networkPath: '//nas/new'], testNetworkBackup: true, scheduleOnly: true])

        then:
        r.success == true
        posts*.path == ['/hub2/networkBackup/settings', '/hub2/networkBackup/test']
        posts[0].body == [enabled: true, networkPath: '//nas/new', username: 'u', password: 'secret']
        r.networkBackup.passwordSet == true
        !r.networkBackup.containsKey('password')
        !hubGet.calls.any { it.path == '/hub2/localBackups' }
    }

    def "enabling the network share with no path is refused before the schedule is written"() {
        given:
        backupStubs()
        hubGet.register('/hub2/networkBackup/settings') { p -> '{"enabled":false,"networkPath":"","username":"","password":""}' }
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> posts << path; [success: true] }

        when:
        script.toolCreateHubBackup([schedule: [hour: 3], networkBackup: [enabled: true], scheduleOnly: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('networkPath')
        posts.isEmpty()
    }

    @Unroll
    def "a failed network-share step says what was saved: #label"() {
        given:
        backupStubs()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            path.endsWith('updateBackupSchedule') ? [success: true] :
                path.endsWith('/settings') ? [success: saveOk, message: 'denied'] : [success: false, message: 'share unreachable']
        }

        when:
        def r = script.toolCreateHubBackup(args)

        then:
        r.success == false
        r.note.startsWith(saved)
        script._writeOutcome(r).outcome == (saved.startsWith('Saved: ') ? 'partial' : 'failed')
        (r.backupCreated == false) == noBackup
        asyncPaths.isEmpty()

        where:
        label                                 | args                                                                                      | saveOk | saved                                                         | noBackup
        'schedule saved, share refused'       | [schedule: [hour: 3], networkBackup: [networkPath: '//n/b'], scheduleOnly: true]          | false  | 'Saved: the backup schedule.'                                 | false
        'settings saved, test failed'         | [networkBackup: [networkPath: '//n/b'], testNetworkBackup: true, scheduleOnly: true]      | true   | 'Saved: the network share settings.'                          | false
        'backup asked for, test failed'       | [testNetworkBackup: true, confirm: true]                                                  | true   | 'Nothing was saved. No backup was created.'                   | true
    }

    @Unroll
    def "a network-share save answered with #label has outcome #outcome"() {
        given:
        backupStubs()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            path.endsWith('updateBackupSchedule') ? [success: true] : reply.call()
        }

        when:
        def r = script.toolCreateHubBackup([schedule: [hour: 3], networkBackup: [networkPath: '//n/b'], confirm: true])

        then:
        r.success == false
        r.outcome == outcome
        script._writeOutcome(r).outcome == (outcome ?: 'partial')
        r.note.startsWith('Saved: the backup schedule. No backup was created.')
        r.note.contains('share settings may have been saved') == (outcome == 'unknown')
        !r.toString().contains('secret')

        where:
        label              | reply                                                   | outcome
        'no answer'        | { throw new SocketTimeoutException('Read timed out') }  | 'unknown'
        'an HTTP 500'      | { throw new FakeHttpException(500) }                    | 'unknown'
        'an HTML page'     | { [_unparseable: true] }                                | 'unknown'
        'an empty body'    | { null }                                                | 'unknown'
        'an HTTP 403'      | { throw new FakeHttpException(403) }                    | null
        'a hub refusal'    | { [success: false, message: 'denied'] }                 | null
    }

    @Unroll
    def "a network-share test that gets no answer never puts the settings in doubt: #label"() {
        given:
        backupStubs()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            if (path.endsWith('/test')) throw new SocketTimeoutException('Read timed out')
            [success: true]
        }

        when:
        def r = script.toolCreateHubBackup(args + [testNetworkBackup: true, scheduleOnly: true])

        then:
        r.success == false
        !r.containsKey('outcome')
        r.settingsSaved == saved
        r.note.startsWith(note)

        where:
        label                      | args                                     | saved | note
        'saved, then the test'     | [networkBackup: [networkPath: '//n/b']]  | true  | 'Saved: the network share settings.'
        'the test alone'           | [:]                                      | false | 'Nothing was saved.'
    }

    def "a database backup on the same call still reports the share settings and test"() {
        given:
        backupStubs()
        settingsMap.enableDeveloperMode = true
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [success: true, message: 'Connection successful'] }

        when:
        def r = script.toolCreateHubBackup([testNetworkBackup: true, mock: true, confirm: true])

        then:
        r.success == true
        r.networkBackup.test == [success: true, message: 'Connection successful']
        !r.networkBackup.containsKey('password')
    }

    def "a database backup that cannot start still says which settings were saved"() {
        given:
        backupStubs()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> [success: true] }
        script.metaClass.getHubSecurityCookie = { -> throw new RuntimeException('no async') }

        when:
        def r = script.toolCreateHubBackup([schedule: [hour: 3], networkBackup: [networkPath: '//n/b'], confirm: true])

        then:
        r.success == false
        r.error.contains('no async')
        r.scheduleUpdated == true
        r.networkBackup.networkPath == '//n/b'
        script._writeOutcome(r).outcome == 'partial'
    }

    def "a networkBackup text field of another type is refused before any hub call"() {
        given:
        backupStubs()

        when:
        script.toolCreateHubBackup([networkBackup: [networkPath: [a: 1], password: 5], scheduleOnly: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == 'networkBackup networkPath, password must be a string.'
        hubGet.calls.isEmpty()
    }

    def "an unknown networkBackup field is refused before anything is written"() {
        given:
        backupStubs()

        when:
        script.toolCreateHubBackup([networkBackup: [share: 'x'], scheduleOnly: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Unknown networkBackup field')
    }

    @Unroll
    def "cloudDownload copies a cloud backup with #label into File Manager without creating a backup"() {
        given:
        backupStubs()
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc.lzf","fileSize":"7 MB"}]}' }
        def seen = [:]
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> seen.req = [m: m, path: path, form: form]; [status: 200, bytes: '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8')] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> seen.name = name }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc.lzf'] + password, confirm: true])

        then:
        r.success == true
        seen.req == [m: 'POST', path: '/hub2/downloadCloudDatabaseBackup', form: [fileName: 'cloud/abc.lzf', password: sent]]
        seen.name ==~ /cloud-backup-database-\d{8}-\d{6}\.lzf/
        asyncPaths.isEmpty()

        where:
        label         | password                     || sent
        'a password'  | [cloudBackupPassword: 'pw']  || 'pw'
        'no password' | [:]                          || ''
    }

    def "cloudDownload refuses to save a reply that is not a backup"() {
        given:
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc","fileSize":"7 MB"}]}' }
        def saved = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> [status: 200, error: 'Invalid password'] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> saved << name }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw'], confirm: true])

        then:
        r.success == false
        r.error.contains('Invalid password')
        saved.isEmpty()
    }

    def "cloudDownload saves nothing when the hub declares the archive over the limit"() {
        given: 'a listed size inside the limit, so only the download itself shows the real size'
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc","fileSize":"7 MB"}]}' }
        def saved = []
        httpPostHook = { Map params, Closure c -> c([status: 200, data: [1, 2] as byte[], headers: ['Content-Length': '20971520']]) }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> saved << name }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw'], confirm: true])

        then:
        r.success == false
        r.error == "That cloud backup's database part was not copied: it is 20 MB, over the 16 MB in-app limit."
        r.note.contains('Nothing was saved')
        saved.isEmpty()
    }

    @Unroll
    def "cloudDownload refuses a reply that is not a #part backup"() {
        given:
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc","fileSize":"7 MB"}]}' }
        def saved = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> [status: 200, bytes: '<html>Sign in</html>'.getBytes('UTF-8')] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> saved << name }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw', part: part], confirm: true])

        then:
        r.success == false
        r.error.contains('Sign in')
        saved.isEmpty()

        where:
        part << ['database', 'files']
    }

    def "cloudDownload part=files saves the archive as .tar.gz"() {
        given:
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc","fileSize":"7 MB"}]}' }
        def seen = [:]
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> seen.path = path; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> seen.name = name }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw', part: 'files'], confirm: true])

        then:
        r.success == true
        seen.path == '/hub2/downloadCloudFilesBackup'
        seen.name ==~ /cloud-backup-files-\d{8}-\d{6}\.tar\.gz/
    }

    def "cloudDownload without confirm is refused"() {
        when:
        script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw']])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm=true')
    }

    def "a missing cloud backup is named as missing, not as having no size"() {
        given:
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[]}' }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/nope', cloudBackupPassword: 'pw'], confirm: true])

        then:
        r.success == false
        r.error.contains('No backup')
    }

    @Unroll
    def "a 24 MB cloud backup's database part is judged by the local database backups (#label)"() {
        given: 'a cloud backup that is mostly File Manager files, as on a C-7 whose database part was 1.8 MB'
        backupStubs()
        hubGet.register('/hub2/cloudBackups') { p -> '{"backups":[{"path":"cloud/abc","fileSize":"24 MB","hubUID":"hub-1"}]}' }
        hubGet.register('/hub2/hubData') { p -> """{"hubId":"${hubId}"}""".toString() }
        hubGet.register('/hub2/localBackups') { p -> local }
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> [status: 200, bytes: '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8')] }
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> null }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc'], confirm: true])

        then:
        r.success == saved
        saved || r.error.contains("database part is estimated at up to ${limit}")

        where:
        label                     | hubId   | local                                                                                             || saved | limit
        'small'                   | 'hub-1' | '[{"name":"a.lzf","fileSize":"2 MB"},{"name":"b.tar.gz","fullBackup":true,"fileSize":"24 MB"}]'   || true  | null
        "another hub's backup"    | 'hub-2' | '[{"name":"a.lzf","fileSize":"2 MB"}]'                                                             || false | '24 MB'
        'the largest is too big'  | 'hub-1' | '[{"name":"a.lzf","fileSize":"2 MB"},{"name":"b.lzf","fileSize":"20 MB"}]'                        || false | '20 MB'
        'none listed'             | 'hub-1' | '[]'                                                                                              || false | '24 MB'
        'the list is unreadable'  | 'hub-1' | '<html>login</html>'                                                                              || false | '24 MB'
    }

    @Unroll
    def "cloudDownload is refused before downloading when the cloud list gives #label"() {
        given:
        hubGet.register('/hub2/cloudBackups') { p -> listBody }
        hubGet.register('/hub2/localBackups') { p -> '[{"name":"a.lzf","fileSize":"2 MB"}]' }
        hubGet.register('/hub2/hubData') { p -> '{"hubId":"hub-1"}' }
        def downloads = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map form = null, int t = 300 -> downloads << path; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }

        when:
        def r = script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc', cloudBackupPassword: 'pw', part: part], confirm: true])

        then:
        r.success == false
        r.error.contains(expected)
        downloads.isEmpty()

        where:
        label                                | part       | listBody                                                                  | expected
        'a large backup, for the files part' | 'files'    | '{"backups":[{"path":"cloud/abc","fileSize":"40 MB","hubUID":"hub-1"}]}'  | '16 MB'
        'no size, for the files part'        | 'files'    | '{"backups":[{"path":"cloud/abc","hubUID":"hub-1"}]}'                     | 'no size'
        'no size, for the database part'     | 'database' | '{"backups":[{"path":"cloud/abc","hubUID":"hub-1"}]}'                     | 'no size'
    }

    def "cloudDownload refuses to combine with other backup settings"() {
        when:
        script.toolCreateHubBackup([cloudDownload: [path: 'p', cloudBackupPassword: 'x'], full: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('cloudDownload runs on its own')
    }

    def "scope=hub_uploaded with a .tar.gz URL runs the full-restore flow"() {
        given:
        enableWrite()
        def up = [:]
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> up.path = path; up.fileName = fileName; [success: true] }
        hubGet.register('/hub2/restoreFullLocalBackup') { p -> '{"success":true}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://host/x/full_backup.tar.gz?dl=1', confirm: true])

        then:
        r.success == true
        r.type == 'hub-full'
        up == [path: '/hub2/uploadFullLocalBackup', fileName: 'full_backup.tar.gz']
        !hubGet.calls.any { it.path == '/hub2/restoreUploadedBackup' }
    }

    @Unroll
    def "fullRestore is refused before anything is fetched: #label"() {
        given:
        enableWrite()
        def fetched = []
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; ([0x1f, 0x8b, 8, 0] as byte[]) }

        when:
        script.toolRestoreItemBackup([confirm: true] + args)

        then:
        thrown(IllegalArgumentException)
        fetched.isEmpty()
        hubGet.calls.isEmpty()

        where:
        label              | args
        'cloud scope'      | [scope: 'hub_cloud', path: 'c/1', cloudBackupPassword: 'pw', fullRestore: [restoreZwave: true]]
        'database URL'     | [scope: 'hub_uploaded', backupUrl: 'https://h/x/db.lzf', fullRestore: [:]]
        'not a boolean'    | [scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', fullRestore: [restoreZwave: 'true']]
    }

    def "a full local backup over the in-app limit is refused before it is downloaded"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { p -> '[{"name":"full_big.tar.gz","fullBackup":true,"fileSize":"40 MB"}]' }
        def downloads = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> downloads << path; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_big.tar.gz', confirm: true])

        then:
        r.success == false
        r.error.contains('16 MB')
        downloads.isEmpty()
    }

    def "a full restore request the hub never answers is an unknown outcome, not a failure"() {
        given:
        enableWrite()
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true] }
        hubGet.register('/hub2/restoreFullLocalBackup') { p -> throw new RuntimeException('Read timed out') }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.note.contains('Do not resend')
    }

    def "_postMultipartBackup sends the file between the multipart header and trailer"() {
        given:
        def sent = [:]
        httpPostHook = { Map params, Closure c -> sent.params = params; c([status: 200, data: [success: true]]) }

        when:
        script._postMultipartBackup('/hub2/uploadBackup', 'uploadFile', 'x.lzf', [1, 2, 3] as byte[])

        then:
        def body = new String(sent.params.body as byte[], 'ISO-8859-1')
        def boundary = (sent.params.requestContentType =~ /boundary=(.+)$/)[0][1]
        body.startsWith("--${boundary}\r\nContent-Disposition: form-data; name=\"uploadFile\"; filename=\"x.lzf\"\r\n")
        body.endsWith("\r\n\u0001\u0002\u0003\r\n--${boundary}--\r\n")
    }

    // ---------------- files ----------------

    def "hub_list_files lists a folder with entry types, backup flags and free space"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/fileManager/json') { p ->
            JsonOutput.toJson([backupSelection: [excludedFiles: 1],
                               files: [[id: '-8042247494160655236', type: 'dir', name: 'sub', size: '0'],
                                       [id: '676497121135832461', type: 'file', name: 'a.js', size: '10', date: '1794719017781', backupIncluded: false]],
                               path: 'webcore', freeSpace: 991530715])
        }

        when:
        def r = script.toolListFiles([folder: '/webcore/'])

        then:
        hubGet.calls[0].params == [folder: 'webcore']
        r.folder == 'webcore'
        r.freeSpaceBytes == 991530715
        r.filesExcludedFromFullBackup == 1
        r.files.find { it.name == 'sub' } == [name: 'sub', type: 'dir']
        r.files.find { it.name == 'a.js' }.size == 10L
        !r.files.find { it.name == 'a.js' }.containsKey('directDownload')
        r.downloadUrlBase.endsWith('/local/webcore/')
        r.files.find { it.name == 'a.js' }.backupIncluded == false
    }

    def "an empty or missing folder lists no files, not the response's other fields"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/fileManager/json') { p -> JsonOutput.toJson([backupSelection: [excludedFiles: 0], files: [], path: 'nope', freeSpace: 5]) }

        when:
        def r = script.toolListFiles([folder: 'nope'])

        then:
        r.files == []
        r.total == 0
    }

    def "an empty folder listing says the folder may not exist"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub/fileManager/json') { p -> JsonOutput.toJson([backupSelection: [excludedFiles: 0], files: [], path: 'webcoer', freeSpace: 5]) }

        when:
        def r = script.toolListFiles([folder: 'webcoer'])

        then:
        r.note.contains('does not exist')
    }

    @Unroll
    def "hub_list_files refuses an unsafe folder: #folder"() {
        when:
        script.toolListFiles([folder: folder])

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.isEmpty()

        where:
        folder << ['../etc', 'a/../b', 'a//b', 'x;rm', 'a b', 'a.b']
    }

    // ---------------- apps, dependents, events ----------------

    def "hub_list_apps instances carry the hub's deprecated flag"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { p ->
            JsonOutput.toJson([apps: [[data: [id: 5, name: 'Sonos Integration', type: 'Sonos', disabled: false, user: false, hidden: false, deprecated: true], children: []],
                                      [data: [id: 6, name: 'Rule Machine', type: 'RM', disabled: false, user: false, hidden: false], children: []]]])
        }

        when:
        def r = script.toolListInstalledApps([:])

        then:
        r.apps.find { it.id == 5 }.deprecated == true
        r.apps.find { it.id == 6 }.deprecated == false
    }

    def "hub_list_apps instances take a nameFilter that ignores case"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { p ->
            JsonOutput.toJson([apps: [[data: [id: 5, name: 'Porch Lights', type: 'Room Lights', disabled: false, user: false, hidden: false], children: []],
                                      [data: [id: 6, name: 'Rule Machine', type: 'RM', disabled: false, user: false, hidden: false], children: []]]])
        }

        when:
        def r = script.toolListInstalledApps([nameFilter: 'porch'])

        then:
        r.apps*.id == [5]
        r.totalOnHub == 2
    }

    @spock.lang.Unroll
    def "hub_list_apps instances match nameFilter '#filter' against the app type as well as the name"() {
        given: 'a Button Rule is named after its button, so only its type says what it is'
        settingsMap.enableRead = true
        hubGet.register('/hub2/appsList') { p ->
            JsonOutput.toJson([apps: [[data: [id: 7, name: 'Button Rules', type: 'Button Rules', disabled: false, user: false, hidden: false],
                                       children: [[data: [id: 8, name: 'Hall Pico: button 1 pushed', type: 'Button Rule-5.1', disabled: false, user: false, hidden: false], children: []]]],
                                      [data: [id: 9, name: '<b>Porch</b>', type: 'Room Lights', disabled: false, user: false, hidden: false], children: []]]])
        }

        when:
        def r = script.toolListInstalledApps([nameFilter: filter])

        then:
        r.apps*.id == ids

        where:
        filter              | ids
        'Button Rule-5.1'   | [8]
        'button rule'       | [7, 8]
        'button 1 pushed'   | [8]
        'room lights'       | [9]
        'porch'             | [9]
    }

    def "until bounds the location events window"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/eventsJson') { p ->
            JsonOutput.toJson([[name: 'mode', value: 'Night', date: '2026-10-08T03:00:00.000+0000'],
                               [name: 'mode', value: 'Day', date: '2026-10-08T02:10:00.000+0000'],
                               [name: 'mode', value: 'Away', date: '2026-10-08T01:00:00.000+0000']])
        }

        when:
        def r = script.toolGetHubLogs([mode: 'locationEvents', since: '2026-10-08T02:00:00.000+0000', until: '2026-10-08T02:15:00.000+0000'])

        then:
        r.entries*.value == ['Day']
    }

    def "until on its own routes a device read to the bounded history, not the latest events"() {
        given:
        settingsMap.enableRead = true
        def routed = []
        script.metaClass.toolGetDeviceEvents = { Object id, Object limit -> routed << 'recent'; [events: []] }
        script.metaClass.toolGetDeviceHistory = { Map a -> routed << 'history'; [events: [], untilTimestamp: 'x'] }

        when:
        def r = mcpDriver.callTool('hub_list_device_events', [deviceId: '42', until: '2026-10-08T02:15:00.000+0000'])

        then:
        r.error == null
        routed == ['history']
    }

    def "until earlier than the window start is refused"() {
        when:
        script.toolGetDeviceHistory([since: '2026-10-08T02:00:00.000+0000', until: '2026-10-08T01:00:00.000+0000'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('until must be later')
    }

    // ---------------- variables ----------------

    @Unroll
    def "hub_list_variables type filter keeps one hub type and drops rule-engine variables (type=#type)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = true
        stateMap.ruleVariables = [r: 1]
        script.metaClass.getAllGlobalVars = { -> [n: [type: 'integer', value: 1], s: [type: 'string', value: 'x']] }

        when:
        def r = script.toolListVariables([type: type])

        then:
        r.hubVariables*.name == ['n']
        r.ruleVariables == []

        where:
        type << ['Number', 'integer']
    }

    def "the type filter maps Decimal and refuses an unknown type"() {
        given:
        settingsMap.enableRead = true
        script.metaClass.getAllGlobalVars = { -> [d: [type: 'bigdecimal', value: 1.5], n: [type: 'integer', value: 1]] }

        when:
        def r = script.toolListVariables([type: 'Decimal'])

        then:
        r.hubVariables*.name == ['d']

        when:
        script.toolListVariables([type: 'Float'])

        then:
        thrown(IllegalArgumentException)
    }

    // ---------------- platform API docs ----------------

    static final String DOCS_INDEX = JsonOutput.toJson([schemaVersion: 1, contentRevision: '64', guides: [[id: 'allowed-imports', title: 'Allowed imports', summary: 'Check which external imports are available.', url: 'https://docs2.hubitat.com/x']],
        pages: [[id: 'api-com-hubitat-app-devicewrapper', className: 'com.hubitat.app.DeviceWrapper', label: 'Device wrapper', section: 'shared', topic: 'Device wrapper',
                 methods: [[kind: 'method', name: 'eventsBetween', signature: 'List<Event> eventsBetween(Date startDate, Date endDate, Map options = null)', summary: 'Read recent events within a date range.'],
                           [kind: 'method', name: 'eventsSince', signature: 'List<Event> eventsSince(Date startDate, Map options = null)', summary: 'Read recent events after a date.']]],
                [id: 'api-hubitat-zwave-x', className: 'hubitat.zwave.X', label: 'X', section: 'protocols', topic: 'Z-Wave',
                 methods: [[kind: 'method', name: 'events', signature: 'void events()', summary: 'protocol events between frames']]]]])

    def "platformApiSearch pages 25 matches at a time"() {
        given:
        hubGet.register('/developer-docs/index.json') { p ->
            JsonOutput.toJson([contentRevision: '1', guides: [], pages: [[id: 'api-x', className: 'X', label: 'X', section: 'shared',
                methods: (1..30).collect { [kind: 'method', name: "events${it}", signature: "void events${it}()", summary: 'events'] }]]])
        }

        when:
        def first = script.toolGetToolGuide(null, null, [platformApiSearch: 'events'])
        def second = script.toolGetToolGuide(null, first.nextCursor, [platformApiSearch: 'events'])

        then:
        first.total == 30
        first.matches.size() == 25
        second.matches.size() == 5
        !second.containsKey('nextCursor')
    }

    def "platformApiSearch finds a method on its class page"() {
        given:
        hubGet.register('/developer-docs/index.json') { p -> DOCS_INDEX }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiSearch: 'eventsBetween'])

        then:
        r.success == true
        r.total == 1
        r.matches[0].name == 'eventsBetween'
        r.matches[0].pageId == 'api-com-hubitat-app-devicewrapper'
        !r.containsKey('nextCursor')
    }

    def "platformApiSearch matches a class name and a method name together"() {
        given:
        hubGet.register('/developer-docs/index.json') { p -> DOCS_INDEX }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiSearch: 'DeviceWrapper eventsBetween'])

        then:
        r.total == 1
        r.matches[0].name == 'eventsBetween'
    }

    def "a broad platformApiSearch puts shared-API hits ahead of protocol pages"() {
        given:
        hubGet.register('/developer-docs/index.json') { p -> DOCS_INDEX }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiSearch: 'events'])

        then:
        r.matches.findIndexOf { it.section == 'shared' } < r.matches.findIndexOf { it.section == 'protocols' }
    }

    def "platformApiPage returns a class's methods with full descriptions"() {
        given:
        hubGet.register('/developer-docs/api-com-hubitat-app-devicewrapper.json') { p ->
            JsonOutput.toJson([id: 'api-com-hubitat-app-devicewrapper', className: 'com.hubitat.app.DeviceWrapper', label: 'Device wrapper', section: 'shared',
                               methods: (1..45).collect { [kind: 'method', name: "m${it}", signature: "void m${it}()", descriptionMarkdown: "Does ${it}."] }])
        }

        when:
        def first = script.toolGetToolGuide(null, null, [platformApiPage: 'api-com-hubitat-app-devicewrapper'])
        def second = script.toolGetToolGuide(null, first.nextCursor, [platformApiPage: 'api-com-hubitat-app-devicewrapper'])

        then:
        first.totalMethods == 45
        first.methods.size() == 40
        first.methods[0].description == 'Does 1.'
        second.methods.size() == 5
        !second.containsKey('nextCursor')
    }

    def "platformApiPage shortens a page whose descriptions would run past ~60 KB"() {
        given:
        hubGet.register('/developer-docs/api-big.json') { p ->
            JsonOutput.toJson([id: 'api-big', className: 'Big', label: 'Big', section: 'shared',
                               methods: (1..40).collect { [kind: 'method', name: "m${it}", signature: "void m${it}()", descriptionMarkdown: 'x' * 3000] }])
        }

        when:
        def first = script.toolGetToolGuide(null, null, [platformApiPage: 'api-big'])

        then:
        first.methods.size() < 40
        JsonOutput.toJson(first.methods).length() <= 60000
        first.nextCursor == first.methods.size().toString()
    }

    def "platformApiPage cuts a single oversized description and flags it"() {
        given:
        hubGet.register('/developer-docs/api-huge.json') { p ->
            JsonOutput.toJson([id: 'api-huge', className: 'Huge', label: 'Huge', section: 'shared',
                               methods: [[kind: 'method', name: 'm', signature: 'void m()', descriptionMarkdown: 'y' * 150000]]])
        }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiPage: 'api-huge'])

        then:
        r.methods[0].description.length() == 20000
        r.methods[0].descriptionTruncated == true
    }

    // Shapes from a live /developer-docs/index.json and its installed-app and app-utilities pages.
    static final String DOCS_INDEX_PROPS = JsonOutput.toJson([schemaVersion: 1, contentRevision: '23c6', guides: [],
        pages: [[id: 'installed-app', className: 'com.hubitat.app.InstalledAppWrapper', label: 'Installed app wrapper', section: 'apps', topic: 'Installed app wrapper',
                 flattenMembers: false, extendsClass: null, extendsPageId: null, extendsPageIds: null,
                 methods: [[id: 'installed-app--clearSetting-String', kind: 'method', name: 'clearSetting', signature: 'void clearSetting(String name)', summary: 'Clears and saves a setting value.']],
                 properties: [[id: 'installed-app--property-atomicState', name: 'atomicState', kind: 'property', type: 'AppAtomicState', summary: ''],
                              [id: 'installed-app--property-dashboardDeviceCount', name: 'dashboardDeviceCount', kind: 'property', type: 'int', summary: '']]]]])

    def "platformApiSearch finds a class property, with its type"() {
        given:
        hubGet.register('/developer-docs/index.json') { p -> DOCS_INDEX_PROPS }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiSearch: 'dashboardDeviceCount'])

        then:
        r.success == true
        r.total == 1
        r.matches[0] == [pageId: 'installed-app', className: 'com.hubitat.app.InstalledAppWrapper', label: 'Installed app wrapper', section: 'apps',
                         kind: 'property', name: 'dashboardDeviceCount', type: 'int', summary: '']
    }

    def "platformApiPage returns a class's properties and the pages it inherits from"() {
        given:
        hubGet.register('/developer-docs/installed-app.json') { p ->
            JsonOutput.toJson([id: 'installed-app', className: 'com.hubitat.app.InstalledAppWrapper', label: 'Installed app wrapper', section: 'apps',
                               extendsClass: null, extendsPageIds: ['shared-scheduling', 'shared-utilities'], extendsPageId: 'shared-scheduling',
                               methods: [[id: 'installed-app--clearSetting-String', kind: 'method', name: 'clearSetting', signature: 'void clearSetting(String name)',
                                          descriptionHtml: '<p>x</p>', descriptionMarkdown: 'Clears a setting.', summary: 'Clears a setting.']],
                               properties: [[id: 'installed-app--property-state', name: 'state', kind: 'property', type: 'Map',
                                             descriptionHtml: '<ul>..</ul>', descriptionMarkdown: 'App-persisted state map.', summary: 'App-persisted state'],
                                            [id: 'installed-app--property-dashboardVersion', name: 'dashboardVersion', kind: 'property', type: 'String',
                                             descriptionHtml: '', descriptionMarkdown: '', summary: '']]])
        }

        when:
        def r = script.toolGetToolGuide(null, null, [platformApiPage: 'installed-app'])

        then:
        r.success == true
        r.totalProperties == 2
        r.totalMethods == 1
        r.properties == [[kind: 'property', name: 'state', type: 'Map', description: 'App-persisted state map.'],
                         [kind: 'property', name: 'dashboardVersion', type: 'String', description: '']]
        r.methods == [[kind: 'method', name: 'clearSetting', signature: 'void clearSetting(String name)', description: 'Clears a setting.']]
        r.extendsPageIds == ['shared-scheduling', 'shared-utilities']
        r.extendsPageId == 'shared-scheduling'
    }

    def "platformApiPage counts properties in its page budget and pages them before methods"() {
        given:
        hubGet.register('/developer-docs/api-props.json') { p ->
            JsonOutput.toJson([id: 'api-props', className: 'P', label: 'P', section: 'shared',
                               methods: (1..5).collect { [kind: 'method', name: "m${it}", signature: "void m${it}()", descriptionMarkdown: 'm'] },
                               properties: (1..40).collect { [kind: 'property', name: "p${it}", type: 'String', descriptionMarkdown: 'x' * 3000] }])
        }

        when:
        def first = script.toolGetToolGuide(null, null, [platformApiPage: 'api-props'])
        def pages = [first]
        while (pages[-1].nextCursor) pages << script.toolGetToolGuide(null, pages[-1].nextCursor, [platformApiPage: 'api-props'])

        then:
        first.methods == []
        first.properties.size() < 40
        JsonOutput.toJson(first.properties).length() <= 60000
        pages.collectMany { it.properties*.name } == (1..40).collect { "p${it}" }
        pages.collectMany { it.methods*.name } == (1..5).collect { "m${it}" }
    }

    @Unroll
    def "a backup URL over the in-app limit is refused before it is fetched: #label"() {
        given:
        enableWrite()
        def fetched = []
        script.metaClass._probeUrl = { String url, long cap -> [size: size] }
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; ([0x1f, 0x8b, 8, 0] as byte[]) }

        when:
        def r = invoke.call(script)

        then:
        r.success == false
        r.error.contains('MB')
        fetched.isEmpty()

        where:
        label            | size              | invoke
        'full restore'   | 40L * 1024 * 1024 | { s -> s.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', confirm: true]) }
        'database'       | 9L * 1024 * 1024  | { s -> s.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/db.lzf', confirm: true]) }
        'Z-Wave import'  | 9L * 1024 * 1024  | { s -> s.toolCallZwave([action: 'local_backup_import', backupUrl: 'https://h/x/net.tar.gz', confirm: true]) }
    }

    def "_probeUrl reads the total from a ranged answer"() {
        given:
        def sent = [:]
        httpGetHook = { Map params, Closure c -> sent.range = params.headers?.Range; c([status: 206, headers: ['Content-Range': 'bytes 0-0/12345']]) }

        expect:
        script._probeUrl('https://h/x/full.tar.gz', 16L * 1024 * 1024) == [size: 12345L]
        sent.range == 'bytes=0-0'
    }

    def "_probeUrl keeps the whole body from a host that ignores the range"() {
        given:
        httpGetHook = { Map params, Closure c -> c([status: 200, headers: ['Content-Length': '3'], data: [1, 2, 3] as byte[]]) }

        when:
        def p = script._probeUrl('https://h/x/db.lzf', 16L * 1024 * 1024)

        then:
        p.size == 3L
        p.bytes == ([1, 2, 3] as byte[])
    }

    def "_fetchBytesFromUrl asks for no more than the cap plus one byte"() {
        given:
        def sent = [:]
        httpGetHook = { Map params, Closure c -> sent.range = params.headers?.Range; c([status: 206, headers: ['Content-Length': '2'], data: [1, 2] as byte[]]) }

        expect:
        script._fetchBytesFromUrl('https://h/x/db.lzf', 4L) == ([1, 2] as byte[])
        sent.range == 'bytes=0-4'
    }

    def "_fetchBytesFromUrl drops an answer that does not declare a body within the cap: #status"() {
        given:
        httpGetHook = { Map params, Closure c -> c([status: status, headers: headers, data: [1, 2, 3, 4, 5, 6] as byte[]]) }

        expect:
        script._fetchBytesFromUrl('https://h/x/db.lzf', 4L) == null

        where:
        status | headers
        200    | [:]
        200    | ['Content-Length': '6']
        206    | [:]
        206    | ['Content-Length': '6']
    }

    def "_probeUrl carries the reason when the request fails or the host answers neither 200 nor 206: #error"() {
        given:
        httpGetHook = hook

        expect:
        script._probeUrl('https://h/x/db.lzf', 16L * 1024 * 1024) == [error: error]

        where:
        hook << [{ Map params, Closure c -> throw new RuntimeException('connection refused') },
                 { Map params, Closure c -> c([status: 302, headers: [:]]) }]
        error << ['connection refused', 'the host answered HTTP 302']
    }

    def "a failed size check names its reason instead of reading as an unreported size"() {
        given:
        enableWrite()
        def fetched = []
        script.metaClass._probeUrl = { String url, long cap -> [error: 'status code: 404, reason phrase: Not Found'] }
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; ([0x1f, 0x8b, 8, 0] as byte[]) }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/db.lzf', confirm: true])

        then:
        r.success == false
        r.error.contains('404')
        !r.error.contains('did not report')
        fetched.isEmpty()
    }

    def "an over-limit size prints one decimal rounded up, never the limit itself: #bytes"() {
        expect:
        script._mbText(bytes) == text

        where:
        bytes                 || text
        8L * 1024 * 1024      || '8 MB'
        8L * 1024 * 1024 + 1  || '8.1 MB'
        8912896L              || '8.5 MB'
        16L * 1024 * 1024 + 2 || '16.1 MB'
    }

    def "a File Manager file on this hub is read through the File Manager, not over HTTP"() {
        given:
        def hub = new TestHub()
        hub.localIP = '192.168.1.50'
        sharedLocation.hub = hub
        byte[] body = '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8')
        def probed = []
        script.metaClass._probeUrl = { String url, long cap -> probed << url; [:] }
        script.metaClass._fileManagerRootFiles = { -> [[name: 'my backup.lzf', size: (long) body.length, date: null]] }
        script.metaClass.downloadHubFile = { String name -> name == 'my backup.lzf' ? body : null }

        expect:
        script._fetchCappedBackup('http://192.168.1.50/local/my%20backup.lzf', 8L * 1024 * 1024) == [bytes: body]
        script._fetchCappedBackup('http://127.0.0.1:8080/local/missing.lzf', 8L * 1024 * 1024).error.contains("no file named 'missing.lzf'")
        probed.isEmpty()
    }

    def "_probeUrl keeps only the size of a range-ignoring answer over the cap"() {
        given:
        httpGetHook = { Map params, Closure c -> c([status: 200, headers: headers, data: [1, 2, 3, 4, 5, 6] as byte[]]) }

        expect:
        script._probeUrl('https://h/x/full.tar.gz', 4L) == probe

        where:
        headers                      || probe
        ['Content-Length': '99999'] || [size: 99999L]
        ['Content-Length': '6']     || [size: 6L]
        [:]                          || [:]
    }

    def "a backup URL whose size the host does not report is not fetched"() {
        given:
        enableWrite()
        def fetched = []
        script.metaClass._probeUrl = { String url, long cap -> [:] }
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; ([0x1f, 0x8b, 8, 0] as byte[]) }

        when:
        def r = call(script)

        then:
        r.success == false
        r.error.contains('did not report')
        fetched.isEmpty()

        where:
        call << [{ s -> s.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', confirm: true]) },
                 { s -> s.toolCallZwave([action: 'local_backup_import', backupUrl: 'https://h/x/net.tar.gz', confirm: true]) }]
    }

    def "a backup URL pointing at the hub itself is refused unless it is a File Manager file: #url"() {
        given:
        def hub = new TestHub()
        hub.localIP = '192.168.1.50'
        sharedLocation.hub = hub

        when:
        script._requireBackupUrl(url, 'backupUrl')

        then:
        thrown(IllegalArgumentException)

        where:
        url << ['http://127.0.0.1:8080/hub/zwave2/enable', 'http://localhost/hub/reboot', 'http://[::1]:8080/x', 'http://192.168.1.50/hub/zwave2/enable',
                'http://127.1:8080/hub/x', 'http://0x7f.0.0.1/hub/x', 'http://2130706433/hub/x', 'http://[::ffff:127.0.0.1]/hub/x',
                'http://evil.com@127.0.0.1/hub/x', 'http://127.0.0.1\\@evil.com/hub/x', 'http://0.0.0.0:8080/hub/x', 'http://localhost./hub/x',
                'http://api.localhost/hub/x', 'http://192.168.1.50./hub/x',
                'http://127.0.0.1:8080/local/../hub/zwave2/enable', 'http://127.0.0.1/local/%2e%2e/hub/x', 'http://127.0.0.1/local/..',
                'http://127.0.0.1:9090/local/x.lzf', 'http://192.168.1.50:39501/local/x.lzf', 'http://127.0.0.1/local/a%2Fb',
                'http://127.0.0.1/local/a%5Cb', 'http://127.0.0.1/local/%2e%2e', 'http://127.0.0.1/local/', 'http://127.0.0.1/local/sub/x',
                'http://127.0.0.1/local/%zz.lzf']
    }

    def "a backup URL to the hub's File Manager or another host is allowed: #url"() {
        given:
        def hub = new TestHub()
        hub.localIP = '192.168.1.50'
        sharedLocation.hub = hub

        when:
        script._requireBackupUrl(url, 'backupUrl')

        then:
        noExceptionThrown()

        where:
        url << ['http://192.168.1.50/local/db.lzf', 'http://127.0.0.1:8080/local/full.tar.gz', 'https://backups.example.com/b.lzf', 'http://192.168.1.60/hub/x',
                'http://0.backups.example.com/b.lzf', 'https://127.example.com/b.lzf', 'http://127.0.0.1/local/my%20backup.lzf',
                'http://127.0.0.1:80/local/x.lzf', 'https://127.0.0.1:443/local/x.lzf']
    }

    def "hub_create_backup takes only the boolean true as confirm: #confirm"() {
        when:
        script.toolCreateHubBackup([confirm: confirm])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('confirm=true')

        where:
        confirm << ['false', 'true', 1]
    }

    def "the File Manager name a backup URL on this hub names: #url"() {
        expect:
        script._backupUrlTarget(url)?.fileName == name

        where:
        url                                        || name
        'http://127.0.0.1/local/a+b.lzf'           || 'a+b.lzf'
        'http://127.0.0.1/local/my%20backup.lzf'   || 'my backup.lzf'
        'http://127.0.0.1:8080/local/x.lzf'        || 'x.lzf'
        'http://127.0.0.1:9090/local/x.lzf'        || null
        'http://127.0.0.1/local/a%2Fb'             || null
        'http://127.0.0.1/local/%zz'               || null
    }

    def "a File Manager name that is not valid percent-encoding is refused as such"() {
        when:
        script._requireBackupUrl('http://127.0.0.1/local/BAT%zz.lzf', 'backupUrl')

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('not valid percent-encoding')
    }

    def "a File Manager backup read refuses what it cannot vouch for: #label"() {
        given:
        script.metaClass._fileManagerRootFiles = { -> if (listingThrows) throw new IOException('down'); listing }
        script.metaClass.downloadHubFile = { String name -> if (downloadThrows) throw new IOException('gone'); body }

        expect:
        (script._fetchCappedLocalFile('b.lzf', 8L * 1048576L).error as String).contains(says)

        where:
        label                   | listingThrows | listing                                        | downloadThrows | body                || says
        'listing unreadable'    | true          | null                                           | false          | null                || 'could not read the File Manager listing'
        'no size listed'        | false         | [[name: 'b.lzf', size: null]]                  | false          | null                || 'gives no size'
        'over the limit'        | false         | [[name: 'b.lzf', size: 8912896L]]              | false          | null                || '8.5 MB (8912896 bytes)'
        'download fails'        | false         | [[name: 'b.lzf', size: 4L]]                    | true           | null                || "could not read 'b.lzf'"
        'empty file'            | false         | [[name: 'b.lzf', size: 4L]]                    | false          | new byte[0]         || 'is empty'
        'short read'            | false         | [[name: 'b.lzf', size: 4L]]                    | false          | ([1, 2] as byte[])  || 'incomplete file'
    }

    @spock.lang.Unroll
    def "#args.action needs a real confirm before anything is fetched (confirm=#confirm)"() {
        given:
        def fetched = []
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; 'NVM'.getBytes('UTF-8') }

        when:
        script.toolCallZwave(args + [confirm: confirm])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('confirm')
        fetched.isEmpty()

        where:
        [args, confirm] << [[[action: 'local_backup_import', backupUrl: 'https://h/x/net.tar.gz'],
                             [action: 'local_backup_download', jobId: 'job-9']], [null, 'false']].combinations()
    }

    def "Matter pair reads the hub's node answer: #label"() {
        given:
        enableWrite()
        sharedLocation.hub = hubOnFirmware('2.5.3.152')
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null -> new JsonSlurper().parseText(answer) }
        hubGet.register('/hub/matter/wifiCredentials') { p -> JsonOutput.toJson([selectedSsid: '', storedSsid: '', hasStoredPassword: false]) }

        when:
        def r = script.toolCallMatter([action: 'pair', setupCode: '12345678901'])

        then:
        r.success == ok
        r.nodeId == (ok ? '7' : null)

        where:
        label                 | answer                        | ok
        'an object'           | '{"nodeId":7,"error":""}'     | true
        'a bare node id'      | '7'                           | true
        'a bare refusal'      | '0'                           | false
        'a refusal with error' | '{"nodeId":0,"error":"busy"}' | false
    }

    def "a backup URL's whole body from a range-ignoring host is restored without a second fetch"() {
        given:
        enableWrite()
        def fetched = []
        script.metaClass._probeUrl = { String url, long cap -> [size: 4L, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> fetched << url; null }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true] }
        hubGet.register('/hub2/restoreFullLocalBackup') { p -> '{"success":true}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', confirm: true])

        then:
        r.success == true
        fetched.isEmpty()
    }

    @Unroll
    def "hub_uploaded routes on the fetched bytes: #label"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> body }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> uploads << path; [success: true] }
        hubGet.register('/hub2/restoreFullLocalBackup') { p -> '{"success":true}' }
        hubGet.register('/hub2/restoreUploadedBackup') { p -> '{"success":true}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: url, confirm: true] + extra)

        then:
        r.success == ok
        uploads == expected

        where:
        label                                  | url                     | body                                     | extra                           | ok    | expected
        'an extension-less gzip is a full one' | 'https://h/dl?id=5'     | ([0x1f, 0x8b, 8, 0] as byte[])                         | [:]                             | true  | ['/hub2/uploadFullLocalBackup']
        'an H2 file is a database backup'      | 'https://h/dl?id=6'     | '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8') | [:]                             | true  | ['/hub2/uploadBackup']
        'anything else is refused'             | 'https://h/x/b.lzf'     | '<html>login</html>'.getBytes('UTF-8')   | [:]                             | false | []
        'fullRestore on a database file'       | 'https://h/dl?id=7'     | '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8') | [fullRestore: [restoreZwave: true]] | false | []
    }

    def "a full backup from a URL with no path is uploaded under a file name, not the host"() {
        given:
        enableWrite()
        def up = [:]
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> up.fileName = fileName; [success: true] }
        hubGet.register('/hub2/restoreFullLocalBackup') { p -> '{"success":true}' }

        when:
        script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://backups.example.com', confirm: true])

        then:
        up.fileName == 'full-backup.tar.gz'
    }

    def "an uploaded database restore whose upload throws is a failure, not an unknown outcome"() {
        given:
        enableWrite()
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8') }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> throw new RuntimeException('Read timed out') }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/b.lzf', confirm: true])

        then:
        r.success == false
        r.outcome == null
        r.note.contains('Nothing was restored')
        !hubGet.calls.any { it.path == '/hub2/restoreUploadedBackup' }
    }

    @Unroll
    def "a whole-hub restore of #route answered with #label has outcome #outcome"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { p -> '[{"name":"db.lzf","fullBackup":false}]' }
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> route == 'a full backup URL' ? ([0x1f, 0x8b, 8, 0] as byte[]) : '-- H2 0.5/B -- \nDATA'.getBytes('UTF-8') }
        def uploads = []
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> uploads << path; [success: true] }
        String restorePath = [
            'a local database backup': '/hub2/restoreLocalBackup', 'a database backup URL': '/hub2/restoreUploadedBackup', 'a full backup URL': '/hub2/restoreFullLocalBackup',
            'a cloud backup': '/hub2/restoreCloudBackup'
        ][route]
        hubGet.register(restorePath) { p -> reply.call() }

        when:
        def r = script.toolRestoreItemBackup(route == 'a local database backup' ? [scope: 'hub_local', fileName: 'db.lzf', confirm: true] :
                route == 'a cloud backup' ? [scope: 'hub_cloud', path: 'cloud/abc', confirm: true] :
                [scope: 'hub_uploaded', backupUrl: route == 'a full backup URL' ? 'https://h/x/full.tar.gz' : 'https://h/x/b.lzf', confirm: true])

        then:
        hubGet.calls.count { it.path == restorePath } == 1
        uploads.size() == (route.endsWith('URL') ? 1 : 0)
        r.success == false
        r.outcome == outcome
        r.error.contains(error)
        r.note.contains('Nothing was restored') == (outcome == null)
        r.note.contains('Do not resend') == (outcome == 'unknown')

        where:
        route                     | label          | reply                                     | outcome   | error
        'a local database backup' | 'an HTTP 403'  | { throw new FakeHttpException(403) }      | null      | 'refused'
        'a local database backup' | 'an HTTP 500'  | { throw new FakeHttpException(500) }      | 'unknown' | 'not confirmed'
        'a local database backup' | 'no body'      | { '' }                                    | 'unknown' | 'not readable'
        'a local database backup' | 'an HTML page' | { '<html>login</html>' }                  | 'unknown' | 'not readable'
        'a cloud backup'          | 'an HTTP 403'  | { throw new FakeHttpException(403) }      | null      | 'refused'
        'a cloud backup'          | 'an HTTP 500'  | { throw new FakeHttpException(500) }      | 'unknown' | 'not confirmed'
        'a database backup URL'   | 'an HTTP 403'  | { throw new FakeHttpException(403) }      | null      | 'refused'
        'a database backup URL'   | 'an HTTP 500'  | { throw new FakeHttpException(500) }      | 'unknown' | 'not confirmed'
        'a database backup URL'   | 'no body'      | { '' }                                    | 'unknown' | 'not readable'
        'a database backup URL'   | 'an HTML page' | { '<html>login</html>' }                  | 'unknown' | 'not readable'
        'a full backup URL'       | 'an HTTP 403'  | { throw new FakeHttpException(403) }      | null      | 'refused'
        'a full backup URL'       | 'an HTTP 500'  | { throw new FakeHttpException(500) }      | 'unknown' | 'not confirmed'
        'a full backup URL'       | 'no body'      | { '' }                                    | 'unknown' | 'not readable'
        'a full backup URL'       | 'an HTML page' | { '<html>login</html>' }                  | 'unknown' | 'not readable'
    }

    @Unroll
    def "full-restore guards after the fetch: #label"() {
        given:
        enableWrite()
        def uploads = []
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> body }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> uploads << path; answer }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz', confirm: true])

        then:
        r.success == false
        r.error.contains(expected)
        !hubGet.calls.any { it.path == '/hub2/restoreFullLocalBackup' }

        where:
        label               | body                                                              | answer                      | expected
        'over 16 MB'        | bigGzip()                                                         | [success: true]             | '16 MB'
        'upload rejected'   | ([0x1f, 0x8b, 8, 0] as byte[])                                                  | [success: false, message: 'disk full'] | 'disk full'
    }

    def "a Z-Wave backup import over 8 MB after the fetch is refused"() {
        given:
        enableWrite()
        def ups = []
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> new byte[8 * 1024 * 1024 + 1] }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> ups << path; [success: true] }

        when:
        def r = script.toolCallZwave([action: 'local_backup_import', backupUrl: 'https://h/x/net.tar.gz', confirm: true])

        then:
        r.success == false
        r.error.contains('8 MB')
        ups.isEmpty()
    }

    def "a full local backup with no listed size is not downloaded"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { p -> '[{"name":"full_x.tar.gz","fullBackup":true}]' }
        def downloads = []
        script.metaClass.hubInternalBytes = { String m, String path, Map q = null, Map f = null, int t = 300 -> downloads << path; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])] }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == false
        r.error.contains('no size')
        downloads.isEmpty()
    }

    @Unroll
    def "API docs arguments are validated: #label"() {
        when:
        script.toolGetToolGuide(section, null, extra)

        then:
        thrown(IllegalArgumentException)

        where:
        label                 | section  | extra
        'with a section'      | 'rules'  | [platformApiSearch: 'x']
        'both lookups'        | null     | [platformApiSearch: 'x', platformApiPage: 'y']
        'bad page id'         | null     | [platformApiPage: '../etc']
        'empty search'        | null     | [platformApiSearch: '   ']
        'a map search'        | null     | [platformApiSearch: [:]]
        'a false search'      | null     | [platformApiSearch: false]
        'a list search'       | null     | [platformApiSearch: ['x']]
        'a number page'       | null     | [platformApiPage: 5]
    }

    @Unroll
    def "platformApiSearch reaches a client through hub_get_tool_guide dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/developer-docs/index.json') { p -> DOCS_INDEX }

        when:
        def response = mcpDriver.callTool('hub_get_tool_guide', [platformApiSearch: 'eventsBetween'])

        then:
        response.error == null
        response.result.isError != true
        mcpDriver.parseInner(response).matches[0].name == 'eventsBetween'

        where:
        useGateways << [true, false]
    }

    // ---------------- diagnostics helpers ----------------

    def "_typeName and _exceptionWithLine fall back without the 2.5.2 platform helpers"() {
        expect:
        script._typeName([a: 1]) == 'Map'
        script._typeName(null) == 'null'
        script._exceptionWithLine(new IllegalStateException('boom')) == 'java.lang.IllegalStateException: boom'
    }

    def "_exceptionWithLine and _exceptionStack use the 2.5.2 platform helpers when present"() {
        given:
        exceptionLineHook = { Throwable t -> 'IllegalStateException: boom on line 42' }
        stackTraceHook = { Throwable t -> 'at app.method(app:42)\n' + ('x' * 3000) }

        expect:
        script._exceptionWithLine(new IllegalStateException('boom')) == 'IllegalStateException: boom on line 42'
        script._exceptionStack(new IllegalStateException('boom')).length() == 2000
    }

    def "an error record keeps the failing line and the stack frames"() {
        given:
        def records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << extra }

        when:
        script.mcpLogError('test', 'failed', new IllegalStateException('boom'))

        then:
        records[0].stackTrace.startsWith('java.lang.IllegalStateException: boom')
        records[0].stackTrace.contains('\n')
    }

    @Unroll
    def "hubInternalBytes keeps only a byte body as bytes: #label"() {
        given:
        httpGetHook = { Map params, Closure c -> c([status: 200, data: data]) }

        when:
        def got = script.hubInternalBytes('GET', '/x')

        then:
        (got.bytes != null) == isBytes
        (got.error != null) == !isBytes

        where:
        label         | data                                  | isBytes
        'byte array'  | [1, 2] as byte[]                      | true
        'JSON map'    | [message: 'Invalid password']         | false
        'HTML text'   | '<html>Sign in</html>'                | false
        'empty bytes' | new byte[0]                           | false
    }

    @Unroll
    def "hubInternalBytes does not read an archive the hub declares over 16 MB: #declared"() {
        given:
        def read = false
        def body = [getBytes: { -> read = true; [1, 2] as byte[] }] as BodyStub
        httpGetHook = { Map params, Closure c -> c([status: 200, data: body, headers: ['Content-Length': declared]]) }

        when:
        def got = script.hubInternalBytes('GET', '/x')

        then:
        read == !oversize
        (got.oversize == true) == oversize
        (got.bytes == null) == oversize
        (got.error?.contains('over the 16 MB in-app limit') == true) == oversize

        where:
        declared   | oversize
        '16777217' | true
        '16777216' | false
        null       | false
    }

    static interface BodyStub { byte[] getBytes() }

    def "hubInternalBytes turns an HTTP error into its status and the hub's message"() {
        given:
        httpGetHook = { Map params, Closure c ->
            def e = new FakeHttpException(403)
            e.response.data = '{"message":"Forbidden"}'
            throw e
        }

        when:
        script.hubInternalBytes('GET', '/x')

        then:
        def ex = thrown(RuntimeException)
        ex.message == 'HTTP 403: Forbidden'
    }

    @Unroll
    def "_parseSizeBytes reads the hub's size strings: #text"() {
        expect:
        script._parseSizeBytes(text) == bytes

        where:
        text      | bytes
        '7 MB'    | 7L * 1024 * 1024
        '512 KB'  | 512L * 1024
        '1.5 GB'  | (long) (1.5 * 1024 * 1024 * 1024)
        '2048'    | 2048L
        '7 MiB'   | null
        '7,340 KB'| null
    }

    def "_typeName uses getObjectClassName when the platform has it"() {
        given:
        script.metaClass.getObjectClassName = { Object o -> 'java.util.LinkedHashMap' }

        expect:
        script._typeName([a: 1]) == 'LinkedHashMap'
    }

    def "until bounds the location history window"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/logs/eventsJson') { p ->
            JsonOutput.toJson([[name: 'mode', value: 'Night', date: '2026-10-08T03:00:00.000+0000'],
                               [name: 'mode', value: 'Day', date: '2026-10-08T02:10:00.000+0000'],
                               [name: 'mode', value: 'Away', date: '2026-10-08T01:00:00.000+0000']])
        }

        when:
        def r = script.toolGetDeviceHistory([since: '2026-10-08T02:00:00.000+0000', until: '2026-10-08T02:15:00.000+0000'])

        then:
        r.events*.value == ['Day']
        r.untilTimestamp != null
    }
}
