package server

import support.ToolSpecBase

/**
 * Spec for the confirm-gated hub operations:
 *
 * - toolRebootHub      -> hub_reboot
 * - toolShutdownHub    -> hub_shutdown
 * - toolUpdateFirmware -> hub_update_firmware
 * - toolDeleteDevice   -> hub_delete_device
 * plus hub_create_backup. All but hub_create_backup (which needs only confirm, since it makes the
 * backup) run through requireDestructiveConfirm (confirm + 24h backup)
 * and are gated centrally on the Write master in executeTool, so every
 * golden-path test must seed:
 *   settingsMap.enableWrite      = true
 *   stateMap.lastBackupTimestamp = 1234567890000L  (matches HarnessSpec's fixed now())
 *   args.confirm                 = true
 *
 * Mocking strategy (see docs/testing.md "Which interception point to use"):
 *   - hubInternalGet       — routed by HarnessSpec via hubGet.register(path) closures.
 *   - hubInternalPost      — script-defined helper, stubbed per-test on script.metaClass.
 *                            (shutdown calls it directly; reboot goes through _hubReboot.)
 *   - Delete audit identity and activity/events use native HTTP fixtures; SDK lookup is trapped.
 */
class ToolDestructiveHubOpsSpec extends ToolSpecBase {

    // asynchttpGet/pauseExecution are AppExecutor API methods: metaClass stubbing silently
    // no-ops for those, and the shared per-spec-class mock only honors interactions declared
    // in setupSpec (the additive-stub pattern; see HarnessSpec's buildAppExecutorMock note).
    @spock.lang.Shared
    List asyncCalls = []
    @spock.lang.Shared
    Closure httpPostHandler = null

    def setupSpec() {
        appExecutor.asynchttpGet(*_) >> { args -> asyncCalls << [cb: args[0], params: args[1]] }
        appExecutor.pauseExecution(_) >> null
        appExecutor.httpPost(_, _) >> { args -> if (httpPostHandler) httpPostHandler.call(args[0], args[1]) }
    }

    def cleanup() {
        httpPostHandler = null
    }

    /** Records each reboot's (rebuildDatabase, purgeLogs) pair instead of sending it. */
    private List stubReboots() {
        def reboots = []
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> reboots << [rebuild, purge]; 'ok' }
        reboots
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches fixed now()
    }

    // -------- toolRebootHub --------

    def "hub_reboot throws when confirm is not provided"() {
        given:
        enableWrite()

        when:
        script.toolRebootHub([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
    }

    def "hub_reboot throws when Write tools are disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_reboot', [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_reboot throws when no recent backup is available"() {
        given:
        settingsMap.enableWrite = true
        // No stateMap.lastBackupTimestamp — requireDestructiveConfirm's 24h window fails
        // (and /hub2/localBackups is unstubbed, so the list fallback degrades to null)

        when:
        script.toolRebootHub([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
        ex.message.contains('hub_create_backup')
    }

    def "hub_reboot passes the Reboot dialog's rebuild-database and purge-logs options"() {
        given:
        enableWrite()
        def reboots = stubReboots()

        when:
        def plain = script.toolRebootHub([confirm: true])
        def both = script.toolRebootHub([confirm: true, rebuildDatabase: true, purgeLogs: true])

        then:
        reboots == [[false, false], [true, true]]
        !plain.containsKey('rebuildDatabase') && !plain.containsKey('purgeLogs')
        both.rebuildDatabase == true
        both.purgeLogs == true
    }

    def "hub_reboot sends the Reboot dialog's own request: POST /hub/reboot with the two options as JSON"() {
        given:
        enableWrite()
        def sent = []
        httpPostHandler = { Map params, Closure cb ->
            sent << [path: params.path, type: params.requestContentType, body: new groovy.json.JsonSlurper().parseText(params.body as String)]
            cb.call([status: 200, data: '{"message":"Hub rebooting"}'])
        }

        when:
        script.toolRebootHub([confirm: true])
        script.toolRebootHub([confirm: true, purgeLogs: true])

        then:
        sent == [[path: '/hub/reboot', type: 'application/json', body: [rebuildDatabase: false, purgeLogs: false]],
                 [path: '/hub/reboot', type: 'application/json', body: [rebuildDatabase: false, purgeLogs: true]]]
    }

    @spock.lang.Unroll
    def "hub_reboot refuses #opt=#value before rebooting, since a non-boolean would reboot without it"() {
        given:
        enableWrite()
        def reboots = stubReboots()

        when:
        script.toolRebootHub([confirm: true, (opt): value])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("${opt} must be true or false")
        reboots.empty

        where:
        opt               | value
        'purgeLogs'       | 'true'
        'rebuildDatabase' | 1
    }

    @spock.lang.Unroll
    def "hub_reboot via dispatch passes purgeLogs through (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def reboots = stubReboots()

        when:
        def response = mcpDriver.callTool('hub_reboot', [confirm: true, purgeLogs: true])

        then:
        !response.result.isError
        mcpDriver.parseInner(response).purgeLogs == true
        reboots == [[false, true]]

        where:
        useGateways << [true, false]
    }

    // -------- requireDestructiveConfirm backup-list fallback (issue #361) --------
    // The gate's private stamp goes stale whenever a backup exists that this app never
    // confirmed (scheduled/UI backups, or a create whose completion check missed). The
    // fallback reads the hub's own local backup list -- ground truth for recovery points.

    def "gate accepts a fresh backup from the hub's local backup list when the app stamp is missing (issue #361)"() {
        given:
        settingsMap.enableWrite = true
        // No stateMap.lastBackupTimestamp. Fixed harness now() = 1234567890000 (2009-02-13T23:31:30Z);
        // this entry is ~3.5h old -- within the 24h window.
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"2009-02-13~2.5.0.159.lzf","createTimeOrig":"2009-02-13T20:00:00+0000"}]' }
        def reboots = stubReboots()

        when:
        def result = script.toolRebootHub([confirm: true])

        then:
        reboots == [[false, false]]
        result.success == true
        stateMap.lastBackupTimestamp == 1234555200000L   // the list's epoch is cached into the stamp
    }

    def "gate caches the list find, so a second gated call skips the list read"() {
        given:
        settingsMap.enableWrite = true
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"a.lzf","createTimeOrig":"2009-02-13T20:00:00+0000"}]' }
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> 'ok' }

        when:
        script.toolRebootHub([confirm: true])
        script.toolRebootHub([confirm: true])

        then:
        hubGet.calls.count { it.path == '/hub2/localBackups' } == 1
    }

    def "the backup-list fallback ignores backups older than 24h"() {
        given:
        settingsMap.enableWrite = true
        // ~3.98 days before the fixed harness now() -- outside the 24h window.
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"old.lzf","createTimeOrig":"2009-02-10T00:00:00+0000"}]' }

        when:
        script.toolRebootHub([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
        ex.message.contains('backup list')
        stateMap.lastBackupTimestamp == null      // a stale list entry must NOT stamp the gate
    }

    def "the fallback parses an offset-less createTimeOrig as UTC and skips entries without one"() {
        given:
        settingsMap.enableWrite = true
        // First entry has no createTimeOrig (skipped); the second is suffix-less -- the
        // SimpleDateFormat UTC fallback must resolve it to the same epoch as the +0000 form.
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"junk.lzf"},{"name":"a.lzf","createTimeOrig":"2009-02-13T20:00:00"}]' }
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> 'ok' }

        when:
        def result = script.toolRebootHub([confirm: true])

        then:
        result.success == true
        stateMap.lastBackupTimestamp == 1234555200000L   // == the +0000 parse of the same instant
    }

    def "a malformed backup list leaves the gate closed"() {
        given:
        settingsMap.enableWrite = true
        hubGet.register('/hub2/localBackups') { params -> '<html>login required</html>' }

        when:
        script.toolRebootHub([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
    }

    // -------- toolCreateHubBackup (async trigger; never slurps the .lzf) --------

    def "hub_create_backup triggers /hub/backupDB asynchronously and confirms via statusJson"() {
        given:
        settingsMap.enableWrite = true
        asyncCalls.clear()
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":false,"cloudBackupInProgress":false}' }

        when:
        def result = script.toolCreateHubBackup([confirm: true])

        then:
        asyncCalls.size() == 1
        asyncCalls[0].params.path == '/hub/backupDB'    // the hub creates the backup...
        asyncCalls[0].params.query == [fileName: 'latest']
        asyncCalls[0].cb == 'backupResponseSink'        // ...and the .lzf body is discarded, never read here
        result.success == true
        result.confirmed == true
        stateMap.lastBackupTimestamp != null
    }

    def "hub_create_backup does NOT satisfy the destructive-confirm gate when completion is unconfirmed"() {
        given:
        settingsMap.enableWrite = true
        asyncCalls.clear()
        stateMap.remove('lastBackupTimestamp')
        // No statusJson registration -> hubInternalGet returns null -> never confirmed. An unverified
        // backup must report failure and leave the 24h gate UNSTAMPED (else destructive ops could run
        // believing a recovery point exists when it may not -- a silent failure).

        when:
        def result = script.toolCreateHubBackup([confirm: true])

        then:
        result.success == false
        result.confirmed == false
        stateMap.lastBackupTimestamp == null
        result.error.toLowerCase().contains('could not be confirmed')
    }

    def "hub_create_backup mock=true stamps the gate record without any backup work (developer mode)"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableDeveloperMode = true
        asyncCalls.clear()

        when:
        def result = script.toolCreateHubBackup([confirm: true, mock: true])

        then:
        asyncCalls.isEmpty()                       // no /hub/backupDB trigger at all
        result.success == true
        result.mocked == true
        result.message.contains('MOCK')
        stateMap.lastBackupTimestamp != null
    }

    def "hub_create_backup mock=true is refused without Developer Mode"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableDeveloperMode = false

        when:
        script.toolCreateHubBackup([confirm: true, mock: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Developer Mode')
    }

    def "hub_create_backup still requires confirm"() {
        given:
        settingsMap.enableWrite = true

        when:
        script.toolCreateHubBackup([:])

        then:
        thrown(IllegalArgumentException)
    }

    def "hub_reboot posts to /hub/reboot and reports success"() {
        given:
        enableWrite()
        def reboots = stubReboots()

        when:
        def result = script.toolRebootHub([confirm: true])

        then:
        reboots == [[false, false]]
        result.success == true
        result.message.contains('reboot')
        result.warning.contains('automations')
        !result.containsKey('response')
    }

    // Shapes from the hub's Settings > Check for Updates page (vue-hub2-software-update, fw 2.5.3.149):
    // checkUpdateStatus {"status":"IDLE"} (live), RUNNING_LATEST also idle; checkForUpdate {version, upgrade,
    // status (UPDATE_AVAILABLE, NO_UPDATE_AVAILABLE, ...), releaseNotesUrl, beta, hubCount, accountEmails};
    // updatePlatform?allHubs&purgeLogs&version answers {success: true or "true", message}.
    private static final String FW_PENDING = '{"version":"2.5.0.157","upgrade":true,"status":"UPDATE_AVAILABLE","releaseNotesUrl":"https://docs.hubitat.com/rn","beta":false,"hubCount":1,"accountEmails":["secret@example.com"]}'

    private List stubFirmware(Map o = [:]) {
        def gets = []
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> gets << 'checkUpdateStatus'; o.status != null ? o.status : '{"status":"IDLE"}' }
        hubGet.register('/hub/cloud/checkForUpdate') { params -> gets << 'checkForUpdate'; o.check != null ? o.check : FW_PENDING }
        hubGet.register('/hub/cloud/updatePlatform') { params -> gets << "updatePlatform:${params}".toString(); o.update != null ? o.update : '{"success":"true"}' }
        return gets
    }

    def "hub_update_firmware checks status and the pending version, then installs that version on this hub only"() {
        given:
        enableWrite()
        def gets = stubFirmware()
        def rebooted = false
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> rebooted = true; 'ok' }

        when:
        def result = script.toolUpdateFirmware([confirm: true, version: '2.5.0.157'])

        then:
        gets == ['checkUpdateStatus', 'checkForUpdate', 'updatePlatform:[allHubs:false, purgeLogs:false, version:2.5.0.157]']
        !rebooted                                  // the hub reboots itself; no plain reboot
        result.success == true
        result.version == '2.5.0.157'
        result.releaseNotesUrl == 'https://docs.hubitat.com/rn'
        result.beta == false
        result.note.contains('includeUpdateStatus=true')
        !result.toString().contains('secret@example.com')
        !result.containsKey('available')
    }

    @spock.lang.Unroll
    def "hub_update_firmware refuses with nothing sent when #why"() {
        given:
        enableWrite()
        def gets = stubFirmware(stub)

        when:
        def result = script.toolUpdateFirmware([confirm: true] + extra)

        then:
        result.success == false
        result.error.contains(errorText)
        result.note.contains('Nothing was sent')
        !gets.any { it.startsWith('updatePlatform') }
        !result.toString().contains('secret@example.com')

        where:
        why                              | stub                                                                   | extra                  | errorText
        'an install is running'          | [status: '{"status":"DOWNLOAD_IN_PROGRESS","percent":40}']             | [:]                    | "install status is DOWNLOAD_IN_PROGRESS, not idle, so an install may already be running"
        'the status reply is not JSON'   | [status: 'UPDATING']                                                   | [:]                    | 'had no status'
        'no update is pending'           | [check: '{"status":"NO_UPDATE_AVAILABLE"}']            | [:]                    | 'No firmware update is pending'
        'the hub runs the latest'        | [check: '{"status":"RUNNING_LATEST"}']                                 | [:]                    | 'no usable answer (status RUNNING_LATEST), so whether an update is pending is unknown'
        'upgrade is the string false'    | [check: '{"version":"2.4.0.1","upgrade":"false","status":"UPDATE_AVAILABLE"}'] | [:]            | 'not newer than the running firmware'
        'the offered version is older'   | [check: '{"version":"2.4.0.1","upgrade":false,"status":"UPDATE_AVAILABLE"}'] | [:]              | 'not newer than the running firmware'
        'the check omits upgrade'        | [check: '{"version":"2.5.0.157","status":"UPDATE_AVAILABLE"}'] | [:]                            | "did not say whether 2.5.0.157 is newer than the running firmware"
        'the check is not JSON'          | [check: '<html>login</html>']                                          | [:]                    | 'could not be parsed'
        'version differs from pending'   | [:]                                                                    | [version: '2.5.0.200'] | 'The pending update is 2.5.0.157, not the requested 2.5.0.200'
    }

    @spock.lang.Unroll
    def "hub_update_firmware starts when the install status is #status and upgrade is #upgrade"() {
        given: 'the statuses the hub page treats as idle or finished, and upgrade as a boolean or a string'
        enableWrite()
        def gets = stubFirmware(status: "{\"status\":\"${status}\"}".toString(),
            check: "{\"version\":\"2.5.0.157\",\"upgrade\":${upgrade},\"status\":\"UPDATE_AVAILABLE\"}".toString(),
            update: reply)

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == true
        gets.any { it.startsWith('updatePlatform') }

        where:
        status            | upgrade  | reply
        'IDLE'            | 'true'   | '{"success":true}'
        'RUNNING_LATEST'  | 'true'   | '{"success":"true"}'
        'RUNNING_LATEST'  | '"true"' | '{"success":true}'
        'UPDATE_FAILED'   | 'true'   | '{"success":"true"}'
        'DOWNLOAD_FAILED' | '"true"' | '{"success":"true"}'
        'UPDATE_CANCELED' | 'true'   | '{"success":true}'
    }

    def "hub_update_firmware reports a refused install from the hub's reply instead of false-greening"() {
        given:
        enableWrite()
        stubFirmware(update: '{"success":false,"message":"download server busy"}')

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == false
        result.error.contains('download server busy')
        result.note.contains('includeUpdateStatus=true')
    }

    @spock.lang.Unroll
    def "hub_update_firmware says to check before retrying when the install reply is #shown"() {
        given:
        enableWrite()
        stubFirmware(update: reply)

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == false
        result.error.contains('could not be read; the install of 2.5.0.157 may have started')
        result.note.contains('includeUpdateStatus=true')

        where:
        shown      | reply
        'empty'    | ''
        'not JSON' | '<html>login</html>'
    }

    def "hub_update_firmware surfaces a failed update check, and says none is pending only for NO_UPDATE_AVAILABLE"() {
        given:
        enableWrite()
        def gets = stubFirmware(check: '{"status":"NO_UPDATE_AVAILABLE"}')

        when:
        def none = script.toolUpdateFirmware([confirm: true])
        stubFirmware(check: '{"status":"CHECKING"}')
        def unknown = script.toolUpdateFirmware([confirm: true])
        hubGet.register('/hub/cloud/checkForUpdate') { params -> throw new RuntimeException('cloud down') }
        def failed = script.toolUpdateFirmware([confirm: true])

        then:
        none.error.contains('No firmware update is pending')
        none.note.contains('without internet access')
        !unknown.note.contains('without internet access')
        !unknown.error.contains('No firmware update is pending')
        unknown.note.contains('Retry')
        failed.success == false
        failed.error.contains('checkForUpdate) failed: cloud down')
        failed.note.contains('Nothing was sent')
        !gets.any { it.startsWith('updatePlatform') }
    }

    def "hub_update_firmware surfaces a failed install request"() {
        given:
        enableWrite()
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> '{"status":"IDLE"}' }
        hubGet.register('/hub/cloud/checkForUpdate') { params -> FW_PENDING }
        hubGet.register('/hub/cloud/updatePlatform') { params -> throw new RuntimeException('boom') }

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == false
        result.error.contains('updatePlatform) failed: boom')
        result.note.contains('includeUpdateStatus=true')
    }

    def "hub_update_firmware surfaces a failed status read with nothing sent"() {
        given:
        enableWrite()
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> throw new RuntimeException('boom') }

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == false
        result.error.contains('checkUpdateStatus): boom')
        result.note.contains('Nothing was sent')
    }

    def "hub_update_firmware requires the destructive confirm gate before any hub read"() {
        given:
        enableWrite()

        when:
        script.toolUpdateFirmware([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_update_firmware refuses a bad #field before anything else"() {
        given:
        enableWrite()

        when:
        script.toolUpdateFirmware(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(text)
        hubGet.calls.isEmpty()

        where:
        field     | args                               | text
        'confirm' | [confirm: 'yes']                   | 'confirm must be true or false'
        'version' | [confirm: true, version: 2.5]      | 'version must be a firmware version string'
        'version' | [confirm: true, version: '  ']     | 'version must be a firmware version string'
    }

    @spock.lang.Unroll
    def "hub_update_firmware via dispatch installs the pending update (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        stubFirmware()

        when:
        def response = mcpDriver.callTool('hub_update_firmware', [confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.version == '2.5.0.157'

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_firmware via dispatch refuses the removed statusOnly argument (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_update_firmware', [statusOnly: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('statusOnly')
        hubGet.calls.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_firmware via dispatch returns success:false with nothing sent when no update is pending (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def gets = stubFirmware(check: '{"status":"NO_UPDATE_AVAILABLE"}')

        when:
        def response = mcpDriver.callTool('hub_update_firmware', [confirm: true])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('No firmware update is pending')
        !gets.any { it.startsWith('updatePlatform') }

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_reboot via dispatch posts and reports success (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def reboots = stubReboots()

        when:
        def response = mcpDriver.callTool('hub_reboot', [confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        reboots == [[false, false]]
        inner.success == true
        inner.message.contains('reboot')
        inner.warning.contains('automations')
        !inner.containsKey('response')

        where:
        useGateways << [true, false]
    }

    def "hub_reboot reports failure when the hub POST throws"() {
        given:
        enableWrite()
        script.metaClass._hubReboot = { boolean rebuild, boolean purge ->
            throw new RuntimeException('Connection refused')
        }

        when:
        def result = script.toolRebootHub([confirm: true])

        then:
        result.success == false
        !result.containsKey('isError')             // the result envelope adds isError
        result.error.contains('Reboot failed')
        result.error.contains('Connection refused')
        result.note.contains('hub_get_info')
        !result.note.contains('Hub Security')
    }

    @spock.lang.Unroll
    def "hub_reboot via dispatch maps missing-confirm IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_reboot', [:])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('SAFETY CHECK FAILED')
        mcpDriver.parseInner(response).error.contains('confirm=true')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_reboot via dispatch returns an isError result when hub POST throws (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        script.metaClass._hubReboot = { boolean rebuild, boolean purge ->
            throw new RuntimeException('Connection refused')
        }

        when:
        def response = mcpDriver.callTool('hub_reboot', [confirm: true])

        then: 'tool catches the exception internally and reports it as an isError result'
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('Reboot failed')
        inner.error.contains('Connection refused')

        where:
        useGateways << [true, false]
    }

    // -------- toolShutdownHub --------

    def "hub_shutdown throws when confirm is not provided"() {
        given:
        enableWrite()

        when:
        script.toolShutdownHub([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
    }

    def "hub_shutdown throws when Write tools are disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_shutdown', [confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_shutdown posts to /hub/shutdown and warns about manual restart"() {
        given:
        enableWrite()
        def postedPath = null
        script.metaClass.hubInternalPost = { String path, Map body = null ->
            postedPath = path
            return 'shutdown initiated'
        }

        when:
        def result = script.toolShutdownHub([confirm: true])

        then:
        postedPath == '/hub/shutdown'
        result.success == true
        result.message.contains('shutdown initiated')
        result.warning.contains('unplug')
        !result.containsKey('response')
    }

    @spock.lang.Unroll
    def "hub_shutdown via dispatch posts and reports success (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def postedPath = null
        script.metaClass.hubInternalPost = { String path, Map body = null ->
            postedPath = path
            return 'shutdown initiated'
        }

        when:
        def response = mcpDriver.callTool('hub_shutdown', [confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        postedPath == '/hub/shutdown'
        inner.success == true
        inner.message.contains('shutdown initiated')
        inner.warning.contains('unplug')

        where:
        useGateways << [true, false]
    }

    def "hub_shutdown reports failure when the hub POST throws"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPost = { String path, Map body = null ->
            throw new RuntimeException('Timeout')
        }

        when:
        def result = script.toolShutdownHub([confirm: true])

        then:
        result.success == false
        result.error.contains('Shutdown failed')
        result.error.contains('Timeout')
        result.note.contains('may already be shutting down')
        result.note.contains('hub_get_info')
    }

    @spock.lang.Unroll
    def "hub_shutdown via dispatch maps Write-disabled IAE to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = false

        when:
        def response = mcpDriver.callTool('hub_shutdown', [confirm: true])

        then:
        response.error == null
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Write tools are disabled')

        where:
        useGateways << [true, false]
    }

    // A confirm that is not a real boolean is refused before anything is sent: Groovy truth would take
    // the text "false" as true and pass the gate.
    @spock.lang.Unroll
    def "#tool refuses confirm=#confirm before any hub call (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def posted = []
        script.metaClass.hubInternalPost = { String path, Map body = null -> posted << path; 'x' }
        script.metaClass._hubReboot = { boolean r, boolean p -> posted << 'reboot'; 'ok' }
        // The deletes, clones and imports write through other helpers; the refusal text guards those rows.

        when:
        def response = useGateways && gateway ?
            mcpDriver.callTool(gateway, [tool: tool, args: extra + [confirm: confirm]]) :
            mcpDriver.callTool(tool, extra + [confirm: confirm])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("confirm must be true or false (got '${confirm}')")
        posted.isEmpty()

        where:
        [tool, gateway, extra, confirm, useGateways] << [
            ['hub_shutdown', 'hub_manage_destructive_ops', [:]],
            ['hub_reboot', 'hub_manage_destructive_ops', [:]],
            ['hub_delete_variable', 'hub_manage_variables', [name: 'zz_nope']],
            ['hub_delete_native_app', 'hub_manage_native_rules_and_apps', [appId: '999999']],
            ['hub_delete_connector', 'hub_manage_variables', [name: 'zz_nope']],
            ['hub_clone_native_app', 'hub_manage_native_rules_and_apps', [sourceAppId: '999999', newName: 'zz']],
            ['hub_import_native_app', 'hub_manage_native_rules_and_apps', [parentHintAppId: '999999']],
            ['hub_set_visual_rule', 'hub_manage_rule_machine', [ruleId: '999999']]
        ].collectMany { t -> ['false', 'true', 'yes', 1].collectMany { c -> [true, false].collect { g -> t + [c, g] } } }
    }

    // -------- toolDeleteDevice --------

    def "hub_delete_device throws when confirm is not provided"() {
        given:
        enableWrite()

        when:
        script.toolDeleteDevice([deviceId: '42'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
        ex.message.contains('confirm=true')
    }

    def "hub_delete_device throws when Write tools are disabled"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_delete_device', [deviceId: '42', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }

    def "hub_delete_device throws when deviceId is missing"() {
        given:
        enableWrite()

        when:
        script.toolDeleteDevice([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('deviceId is required')
    }

    def "hub_delete_device throws when the device is not found on the hub"() {
        given:
        enableWrite()
        hubGet.register('/device/fullJson/999') { params -> null }

        when:
        script.toolDeleteDevice([deviceId: '999', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('not found on hub')
        ex.message.contains('999')
    }

    def "hub_delete_device force-deletes the device and verifies the deletion"() {
        given:
        enableWrite()

        and: 'lookup returns the device first, then an explicit empty native device model'
        def lookupCalls = 0
        hubGet.register('/device/fullJson/42') { params ->
            lookupCalls++
            // Non-radio DNI (not 2 hex digits) + no zigbeeId so isRadioDevice=false,
            // skipping the Z-Wave/Zigbee endpoint probes entirely.
            lookupCalls == 1
                ? '{"device":{"id":42,"label":"Old Switch","name":"Generic Switch","deviceTypeName":"Virtual Switch","deviceTypeNamespace":"hubitat","deviceNetworkId":"mcp-virtual-123"},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then: 'reports success with audit info, post-delete verify saw the device gone'
        lookupCalls == 2
        result.success == true
        result.deviceId == '42'
        result.deviceName == 'Old Switch'
        result.message.contains('permanently deleted')
        result.auditInfo.deviceType == 'Virtual Switch'
        result.auditInfo.deviceNetworkId == 'mcp-virtual-123'
        result.auditInfo.driverName == 'Virtual Switch'
        result.auditInfo.deletedAt
        result.auditInfo.lastHubBackup
        result.warnings instanceof List
    }

    @spock.lang.Unroll
    def "hub_delete_device warns about a legacy rule only while the legacy engine is shown (shown=#shown)"() {
        given:
        enableWrite()
        settingsMap.enableCustomRuleReadOnly = shown
        def rule = new support.TestChildApp(id: 5L, label: 'Uses 42')
        rule.ruleData = [id: '5', name: 'Uses 42', actions: [[type: 'device_command', deviceId: '42']]]
        childAppsList << rule
        def lookupCalls = 0
        hubGet.register('/device/fullJson/42') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":42,"label":"Old Switch","name":"Generic Switch","deviceTypeName":"Virtual Switch","deviceTypeNamespace":"hubitat","deviceNetworkId":"mcp-virtual-123"},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.warnings.any { it.contains('MCP RULE') } == shown

        where:
        shown << [false, true]
    }

    @spock.lang.Unroll
    def "hub_delete_device via dispatch force-deletes and verifies (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def lookupCalls = 0
        hubGet.register('/device/fullJson/42') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":42,"label":"Old Switch","name":"Generic Switch","deviceTypeName":"Virtual Switch","deviceTypeNamespace":"hubitat","deviceNetworkId":"mcp-virtual-123"},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def response = mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        lookupCalls == 2
        inner.success == true
        inner.deviceId == '42'
        inner.deviceName == 'Old Switch'
        inner.message.contains('permanently deleted')
        inner.auditInfo.deviceType == 'Virtual Switch'

        where:
        useGateways << [true, false]
    }

    def "hub_delete_device reports force-delete failure without throwing"() {
        given:
        enableWrite()
        hubGet.register('/device/fullJson/77') { params ->
            '{"device":{"id":77,"label":"Unlucky Device","name":"Bulb","deviceTypeName":"Virtual Bulb","deviceTypeNamespace":"hubitat","deviceNetworkId":"mcp-virtual-77"},"commands":[]}'
        }
        hubGet.register('/device/forceDelete/77/yes') { params ->
            throw new RuntimeException('Hub API returned 500')
        }

        when:
        def result = script.toolDeleteDevice([deviceId: '77', confirm: true])

        then:
        result.success == false
        result.error.contains('Force delete failed')
        result.deviceId == '77'
        result.deviceName == 'Unlucky Device'
    }

    def "hub_delete_device on a Hub Mesh linked device warns it unlinks locally and surfaces appsUsing"() {
        given:
        enableWrite()
        def lookupCalls = 0
        hubGet.register('/device/fullJson/55') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":55,"label":"Linked Bulb","name":"Generic Bulb","deviceTypeName":"Generic Bulb","deviceNetworkId":"mesh-linked-55","linkedDevice":true},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/hub2/hubMeshJson') { params ->
            '{"localLinkedDevices":[{"id":55,"name":"Linked Bulb","appsUsing":["Kitchen Rule","Away Lights"]}]}'
        }
        hubGet.register('/device/forceDelete/55/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true])

        then: 'success, plus the linked-mesh and appsUsing warnings'
        result.success == true
        result.deviceId == '55'
        result.warnings.any { it.contains('LINKED MESH DEVICE') && it.contains('peer hub is untouched') }
        result.warnings.any { it.contains('IN USE BY 2 APP(S)') && it.contains('Kitchen Rule') && it.contains('Away Lights') }
    }

    // Item: a linked device whose mesh read FAILS is not "no apps use it" -- the appsUsing check simply
    // did not run, so warn distinctly rather than let an unchecked destructive delete look safe.
    def "hub_delete_device on a linked device warns it could not check appsUsing when the mesh read fails"() {
        given:
        enableWrite()
        def lookupCalls = 0
        hubGet.register('/device/fullJson/55') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":55,"label":"Linked Bulb","name":"Generic Bulb","deviceTypeName":"Generic Bulb","deviceNetworkId":"mesh-linked-55","linkedDevice":true},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/hub2/hubMeshJson') { params -> throw new RuntimeException('mesh JSON unreachable') }
        hubGet.register('/device/forceDelete/55/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true])

        then: 'still deletes, but surfaces the could-not-check warning alongside the linked-mesh warning'
        result.success == true
        result.warnings.any { it.contains('LINKED MESH DEVICE') }
        result.warnings.any { it.contains('COULD NOT CHECK') }
    }

    // Item: mesh readable but the row for this device is MISSING -> also could-not-check, not "no apps".
    def "hub_delete_device on a linked device warns could-not-check when its row is missing from the mesh read"() {
        given:
        enableWrite()
        def lookupCalls = 0
        hubGet.register('/device/fullJson/55') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":55,"label":"Linked Bulb","name":"Generic Bulb","deviceTypeName":"Generic Bulb","deviceNetworkId":"mesh-linked-55","linkedDevice":true},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/hub2/hubMeshJson') { params -> '{"localLinkedDevices":[{"id":99,"name":"Other","appsUsing":[]}]}' }
        hubGet.register('/device/forceDelete/55/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true])

        then:
        result.success == true
        result.warnings.any { it.contains('COULD NOT CHECK') }
    }

    def "hub_delete_device does NOT read Hub Mesh for an ordinary (non-linked) device"() {
        given:
        enableWrite()
        def lookupCalls = 0
        hubGet.register('/device/fullJson/56') { params ->
            lookupCalls++
            lookupCalls == 1
                ? '{"device":{"id":56,"label":"Plain Switch","name":"Generic Switch","deviceTypeName":"Virtual Switch","deviceNetworkId":"mcp-virtual-56"},"commands":[]}'
                : '{"device":null}'
        }
        hubGet.register('/device/forceDelete/56/yes') { params -> 'ok' }
        // Note: /hub2/hubMeshJson is deliberately NOT registered -- an unregistered call throws in the
        // mock, so this test proves the mesh read is gated behind linkedDevice.

        when:
        def result = script.toolDeleteDevice([deviceId: '56', confirm: true])

        then:
        result.success == true
        !hubGet.calls.any { it.path == '/hub2/hubMeshJson' }
        !result.warnings.any { it.contains('LINKED MESH DEVICE') }
    }

    @spock.lang.Unroll
    def "hub_delete_device rejects malformed identity before force delete: #body"() {
        given:
        enableWrite()
        hubGet.register('/device/fullJson/42') { params -> body }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        thrown(IllegalArgumentException)
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        where:
        body << ['[]', '"unexpected"', '{}', '{"device":null}', '{"device":[]}',
                 '{"device":"unexpected"}', '{"device":{}}', '{"device":{"id":77}}',
                 '{"id":42,"label":"Flat legacy shape"}']
    }

    def "hub_delete_device does not verify deletion when native device still exists"() {
        given:
        enableWrite()
        hubGet.register('/device/fullJson/42') { params ->
            '{"device":{"id":42,"name":"Remaining Device","deviceTypeName":"Virtual Switch","deviceNetworkId":"scratch-42"}}'
        }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        !result.success
        result.deviceName == 'Remaining Device'
        result.message.contains('may still exist')
        result.auditInfo.deviceType == 'Virtual Switch'
    }

    @spock.lang.Unroll
    def "hub_delete_device audits native activity and #radio warnings without selected SDK access (bypass=#bypass)"() {
        given:
        enableWrite()
        settingsMap.bypassDeviceAllowlist = bypass
        settingsMap.selectedDevices = []
        script.metaClass.findDevice = { Object id -> throw new AssertionError('Delete audit must not read SDK device state') }
        def auditLogs = []
        script.metaClass.mcpLog = { String level, String category, String message -> auditLogs << message }
        def lookupCalls = 0
        hubGet.register('/device/fullJson/42') { params ->
            lookupCalls++
            lookupCalls == 1 ? groovy.json.JsonOutput.toJson([
                device: [id: 42, name: 'Native Name', label: null, deviceNetworkId: dni,
                         deviceTypeName: 'Native Driver', deviceTypeNamespace: 'hubitat', zigbeeId: zigbeeId,
                         lastActivityTime: '2009-02-13T22:31:30+0000'], commands: []]) : '{"device":null}'
        }
        hubGet.register('/device/eventsJson/42') { params ->
            '[{"name":"switch","value":"on","date":"2009-02-13T22:31:30+0000","descriptionText":"Native Name is on","isStateChange":true}]'
        }
        hubGet.register('/hub/zwaveDetails/json') { params -> '{"nodes":[]}' }
        hubGet.register('/hub/zigbeeDetails/json') { params -> '{"devices":[]}' }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success
        result.deviceName == 'Native Name'
        result.auditInfo.deviceType == 'Native Driver'
        result.auditInfo.deviceNetworkId == dni
        result.warnings.any { it.contains('ACTIVE DEVICE:') && it.contains('1.0 hours ago') }
        result.warnings.any { it.contains('HAS RECENT EVENTS:') && it.contains('switch=on') && it.contains('2009-02-13T22:31:30') }
        result.warnings.any { it.startsWith(radio + ' DEVICE:') }
        auditLogs.any { it.contains('DELETE DEVICE AUDIT:') && it.contains("'Native Name'") && it.contains('Type: Native Driver') && it.contains('DNI: ' + dni) }
        hubGet.calls.any { it.path == '/device/eventsJson/42' }

        where:
        bypass | radio    | dni            | zigbeeId
        false  | 'Z-WAVE' | '2A'           | null
        true   | 'ZIGBEE' | 'zigbee-node'  | '00124B0001234567'
    }

    def "hub_delete_device names a last credential-named event with its value hidden, in the warning and the audit log"() {
        given:
        enableWrite()
        settingsMap.bypassDeviceAllowlist = true
        def auditLogs = []
        script.metaClass.mcpLog = { String level, String category, String message -> auditLogs << message }
        def lookupCalls = 0
        hubGet.register('/device/fullJson/42') { params ->
            lookupCalls++
            lookupCalls == 1 ? groovy.json.JsonOutput.toJson([device: [id: 42, name: 'Door Lock', deviceNetworkId: 'lock-42',
                deviceTypeName: 'Virtual Lock', deviceTypeNamespace: 'hubitat'], commands: []]) : '{"device":null}'
        }
        hubGet.register('/device/eventsJson/42') { params ->
            '[{"name":"lockCodes","value":"{\\"1\\":{\\"code\\":\\"4321\\"}}","date":"2009-02-13T22:31:30+0000","descriptionText":"codes 4321"}]'
        }
        hubGet.register('/hub/zwaveDetails/json') { params -> '{"nodes":[]}' }
        hubGet.register('/hub/zigbeeDetails/json') { params -> '{"devices":[]}' }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success
        result.warnings.any { it.contains('HAS RECENT EVENTS: Last event was lockCodes=' + script._appConfigRedactedMarker()) }
        !groovy.json.JsonOutput.toJson(result).contains('4321')
        !auditLogs.any { it.contains('4321') }
    }

    private static class DeleteHttpException extends RuntimeException {
        final Map response
        DeleteHttpException(int status) {
            super("HTTP ${status}")
            response = [status: status]
        }
    }

    @spock.lang.Unroll
    def "hub_delete_device verification only accepts explicit absence: #scenario"() {
        given:
        enableWrite()
        def lookups = 0
        hubGet.register('/device/fullJson/42') { params ->
            if (++lookups == 1) {
                return '{"device":{"id":42,"name":"Audit Device","deviceTypeName":"Virtual Switch","deviceNetworkId":"scratch-42"}}'
            }
            if (failure != null) throw failure
            return body
        }
        hubGet.register('/device/eventsJson/42') { params -> '[]' }
        hubGet.register('/device/forceDelete/42/yes') { params -> 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == verified
        result.deviceId == '42'
        result.deviceName == 'Audit Device'
        result.message.contains('permanently deleted') == verified
        result.warnings.any { it.contains('UNVERIFIED') } == !verified
        hubGet.calls.count { it.path == '/device/forceDelete/42/yes' } == 1

        where:
        scenario          | body                      | failure                                       | verified
        'timeout'         | null                      | new RuntimeException('Read timed out')         | false
        'HTTP 500'        | null                      | new DeleteHttpException(500)                   | false
        'malformed JSON'  | '<html>Unavailable</html>' | null                                          | false
        'blank response'  | ''                        | null                                          | false
        'wrong root'      | '[]'                      | null                                          | false
        'missing device'  | '{}'                      | null                                          | false
        'invalid device'  | '{"device":[]}'           | null                                          | false
        'explicit null'   | '{"device":null}'         | null                                          | true
        'empty device'    | '{"device":{}}'           | null                                          | true
        'HTTP 404'        | null                      | new DeleteHttpException(404)                   | true
    }

    @spock.lang.Unroll
    def "hub_delete_device via dispatch maps deviceId-missing IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_delete_device', [confirm: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('deviceId is required')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_device via dispatch maps device-not-found IAE to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/device/fullJson/999') { params -> null }

        when:
        def response = mcpDriver.callTool('hub_delete_device', [deviceId: '999', confirm: true])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('not found on hub')
        mcpDriver.parseInner(response).error.contains('999')

        where:
        useGateways << [true, false]
    }
    @spock.lang.Unroll
    def 'delete distinguishes unavailable activity history from a quiet device with events=#events'() {
        given:
        enableWrite()
        def reads = 0
        hubGet.register('/device/fullJson/42') {
            ++reads == 1 ? '{"device":{"id":42,"name":"Audit Device","deviceNetworkId":"scratch-42","lastActivityTime":"unparseable"}}' : '{"device":null}'
        }
        hubGet.register('/device/eventsJson/42') { events }
        hubGet.register('/device/forceDelete/42/yes') { 'ok' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.warnings.any { it.contains('ACTIVITY UNAVAILABLE') }
        result.warnings.any { it.contains('EVENT HISTORY UNAVAILABLE') } == (events != '[]')
        !result.warnings.any { it.contains('HAS RECENT EVENTS') }

        where:
        events << ['[]', null, '<html>offline</html>']
    }

}
