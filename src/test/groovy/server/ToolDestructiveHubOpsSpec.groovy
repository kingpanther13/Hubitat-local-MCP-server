package server

import support.ToolSpecBase

/**
 * Spec for the hub_manage_destructive_ops gateway tools: hub_reboot and hub_shutdown in
 * libraries/mcp-system-lib.groovy, hub_delete_device in libraries/mcp-devices-lib.groovy:
 *
 * - toolRebootHub    -> hub_reboot
 * - toolShutdownHub  -> hub_shutdown
 * - toolDeleteDevice -> hub_delete_device (review mode, appsUsing acknowledgement, parent-app delete)
 *
 * All three tools run through requireDestructiveConfirm (confirm + 24h backup), except hub_delete_device's review mode,
 * and are gated centrally on the Write master in executeTool, so every
 * golden-path test must seed:
 *   settingsMap.enableWrite      = true
 *   stateMap.lastBackupTimestamp = 1234567890000L  (matches HarnessSpec's fixed now())
 *   args.confirm                 = true
 *
 * Mocking strategy (see docs/testing.md "Which interception point to use"):
 *   - hubInternalGet       — routed by HarnessSpec via hubGet.register(path) closures.
 *   - hubInternalPost      — script-defined helper, stubbed per-test on script.metaClass.
 *                            (Shutdown calls it directly; reboot goes through _hubReboot,
 *                            stubbed by stubReboots().)
 *   - Delete audit identity and activity/events use native HTTP fixtures; SDK lookup is trapped.
 *     A deleted device reads back as a 404 (DeleteHttpException), as the hub answers.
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
        appExecutor.getApp() >> new support.TestChildApp(id: 1L, label: 'MCP')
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
        result.response == 'ok'
    }

    def "hub_update_firmware fires checkForUpdate then updatePlatform (no plain-reboot POST)"() {
        given:
        enableWrite()
        def gets = []
        hubGet.register('/hub/cloud/checkForUpdate') { params -> gets << '/hub/cloud/checkForUpdate'; '{"version":"2.5.0.157","upgrade":true,"status":"UPDATE_AVAILABLE","accountEmails":["secret@example.com"]}' }
        hubGet.register('/hub/cloud/updatePlatform') { params -> gets << '/hub/cloud/updatePlatform'; '{"success":"true"}' }
        def postedPath = null
        script.metaClass.hubInternalPost = { String path, Map body = null -> postedPath = path; 'ok' }
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> postedPath = '/hub/reboot'; 'ok' }

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        gets == ['/hub/cloud/checkForUpdate', '/hub/cloud/updatePlatform']
        postedPath == null                       // firmware install must NOT plain-reboot
        result.success == true
        result.message.contains('Firmware update')
        // available is the checkForUpdate payload minus the owner's account email.
        result.available.version == '2.5.0.157'
        result.available.upgrade == true
        result.available.status == 'UPDATE_AVAILABLE'
        !result.available.containsKey('accountEmails')
        result.warning.contains('hub_get_info')
    }

    def "hub_update_firmware available reports a parse error, not raw text, when checkForUpdate is not JSON"() {
        given:
        enableWrite()
        hubGet.register('/hub/cloud/checkForUpdate') { params -> '<html>login</html>' }   // non-JSON
        hubGet.register('/hub/cloud/updatePlatform') { params -> 'ok' }

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == true                      // a malformed check never fails the apply
        result.available.parseError
        !result.available.containsKey('raw')
    }

    def "hub_update_firmware requires the destructive confirm gate to apply"() {
        given:
        enableWrite()

        when:
        script.toolUpdateFirmware([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_update_firmware statusOnly polls checkUpdateStatus without applying or a confirm gate"() {
        given:
        def gets = []
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> gets << '/hub/cloud/checkUpdateStatus'; '{"status":"IDLE"}' }
        def postedPath = null
        script.metaClass.hubInternalPost = { String path, Map body = null -> postedPath = path; 'ok' }
        script.metaClass._hubReboot = { boolean rebuild, boolean purge -> postedPath = '/hub/reboot'; 'ok' }

        when:
        def result = script.toolUpdateFirmware([statusOnly: true])   // no confirm needed

        then:
        gets == ['/hub/cloud/checkUpdateStatus']
        postedPath == null
        result.success == true
        result.statusOnly == true
        result.status.status == 'IDLE'
    }

    def "hub_update_firmware statusOnly returns the raw string when checkUpdateStatus is not JSON"() {
        given:
        // The hub returns a non-JSON body mid-reboot; the poll must degrade to the truncated string,
        // not throw. (status is documented as Map-or-String.)
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> 'UPDATING' }

        when:
        def result = script.toolUpdateFirmware([statusOnly: true])

        then:
        result.success == true
        result.statusOnly == true
        result.status == 'UPDATING'
    }

    def "hub_update_firmware statusOnly surfaces a poll failure instead of false-greening"() {
        given:
        hubGet.register('/hub/cloud/checkUpdateStatus') { params -> throw new RuntimeException('boom') }

        when:
        def result = script.toolUpdateFirmware([statusOnly: true])

        then:
        result.success == false
        result.error.contains('Update status poll failed')
    }

    def "hub_update_firmware surfaces an install failure instead of false-greening"() {
        given:
        enableWrite()
        hubGet.register('/hub/cloud/checkForUpdate') { params -> '{"upgrade":true}' }
        hubGet.register('/hub/cloud/updatePlatform') { params -> throw new RuntimeException('boom') }

        when:
        def result = script.toolUpdateFirmware([confirm: true])

        then:
        result.success == false
        result.error.contains('Firmware update failed')
    }

    @spock.lang.Unroll
    def "hub_update_firmware via dispatch applies the platform update (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/hub/cloud/checkForUpdate') { params -> '{"upgrade":true}' }
        hubGet.register('/hub/cloud/updatePlatform') { params -> '{"success":"true"}' }

        when:
        def response = mcpDriver.callTool('hub_update_firmware', [confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.message.contains('Firmware update')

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
        inner.response == 'ok'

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
        result.isError == true
        result.error.contains('Reboot failed')
        result.error.contains('Connection refused')
        result.note.contains('hub_get_info')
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
        result.response == 'shutdown initiated'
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

    // -------- toolDeleteDevice --------
    // Live shapes (fw 2.5.3.149): /device/fullJson/<id> carries appsUsing [{trueLabel,name,disabled,id,label}],
    // appsUsingCount as a STRING, device.parentAppId and device.controllerType ("ZWV"/"ZGB", absent on
    // virtual devices) and parentApp (with an oauthClientSecret that must never be returned). A missing
    // device is a 404 with {userMessage}. /device/forceDelete/<id>/json answers {"status":"success"} even
    // for an id that does not exist; /installedapp/deleteDevice/<app>/<device> answers {"error":false}.

    private static class DeleteHttpException extends RuntimeException {
        final Map response
        DeleteHttpException(int status) {
            super("HTTP ${status}")
            response = [status: status]
        }
    }

    private static String deviceJson(Map device, Map extra = [:]) {
        groovy.json.JsonOutput.toJson([device: device, appsUsing: [], appsUsingCount: '0', commands: []] + extra)
    }

    /** The device reads back once, then 404s like a deleted device. */
    private void deviceThenGone(String id, Map device, Map extra = [:]) {
        platformApps()
        hubGet.register("/device/fullJson/${id}") { params ->
            def sent = hubGet.calls.any { it.path.startsWith('/device/forceDelete/') || it.path.startsWith('/installedapp/deleteDevice/') }
            if (!sent) return deviceJson(device, extra)
            throw new DeleteHttpException(404)
        }
    }

    /** The platform lookup's rows, as getAppsUsingDevice returns them. */
    private void platformApps(List rows = []) {
        script.metaClass.getAppsUsingDevice = { Long id -> rows }
    }

    private static Map plainDevice(int id, String label = 'Old Switch') {
        [id: id, label: label, name: 'Generic Switch', deviceTypeName: 'Virtual Switch', deviceTypeNamespace: 'hubitat',
         deviceNetworkId: "mcp-virtual-${id}", parentAppId: null, parentDeviceId: null]
    }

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

    @spock.lang.Unroll
    def "hub_delete_device refuses a non-Boolean #key and deletes nothing"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42))

        when:
        script.toolDeleteDevice([deviceId: '42', confirm: true, (key): 'true'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("${key} must be true or false")
        hubGet.calls.isEmpty()

        where:
        key << ['review', 'acknowledgeAppsUsing']
    }

    def "hub_delete_device names an app by its plain label, not the hub's status markup"() {
        given:
        enableWrite()
        def label = "Owner <span style='color:red'>(Paused)</span>"
        deviceThenGone('42', plainDevice(42) + [parentAppId: 301], [appsUsingCount: '1', appsUsing: [
            [id: 301, trueLabel: label, label: label, name: 'Rule-5.1']], parentApp: [id: 301, label: label]])

        when:
        def result = script.toolDeleteDevice([deviceId: '42', review: true])

        then:
        result.appsUsing == [[id: '301', label: 'Owner (Paused)']]
        result.parentApp == [id: '301', label: 'Owner (Paused)']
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

    @spock.lang.Unroll
    def "hub_delete_device of a missing device fails before any delete (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/device/fullJson/999') { params -> throw new DeleteHttpException(404) }

        when:
        def response = mcpDriver.callTool('hub_delete_device', [deviceId: '999', confirm: true])

        then:
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains('Device 999 does not exist on the hub; nothing was deleted.')
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') || it.path.startsWith('/installedapp/') }

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_device does not delete when the first read fails or is malformed: #scenario"() {
        given:
        enableWrite()
        hubGet.register('/device/fullJson/42') { params -> if (failure) throw failure; body }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == false
        result.error.contains('Could not read device 42')
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        where:
        scenario         | body                                  | failure
        'HTTP 500'       | null                                  | new DeleteHttpException(500)
        'timeout'        | null                                  | new RuntimeException('Read timed out')
        'blank'          | null                                  | null
        'list'           | '[]'                                  | null
        'no device'      | '{}'                                  | null
        'null device'    | '{"device":null}'                     | null
        'other id'       | '{"device":{"id":77}}'                | null
        'flat legacy'    | '{"id":42,"label":"Flat legacy shape"}' | null
        'html'           | '<html>login</html>'                  | null
    }

    def "hub_delete_device force-deletes through the json endpoint and verifies the 404"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42))
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.deviceId == '42'
        result.deviceName == 'Old Switch'
        result.deletedVia == 'forceDelete'
        result.deleteStatus == 'success'
        result.message.contains('permanently deleted')
        result.auditInfo.deviceType == 'Virtual Switch'
        result.auditInfo.deviceNetworkId == 'mcp-virtual-42'
        result.auditInfo.driverName == 'Virtual Switch'
        result.auditInfo.deletedAt
        result.auditInfo.lastHubBackup
        !hubGet.calls.any { it.path.endsWith('/yes') }
    }

    @spock.lang.Unroll
    def "hub_delete_device warns about a legacy rule only while the legacy engine is shown (shown=#shown)"() {
        given:
        enableWrite()
        settingsMap.enableCustomRuleReadOnly = shown
        def rule = new support.TestChildApp(id: 5L, label: 'Uses 42')
        rule.ruleData = [id: '5', name: 'Uses 42', actions: [[type: 'device_command', deviceId: '42']]]
        childAppsList << rule
        deviceThenGone('42', plainDevice(42))
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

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
        deviceThenGone('42', plainDevice(42))
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def response = mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.deletedVia == 'forceDelete'
        inner.message.contains('permanently deleted')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_delete_device never reports success unless the hub said success and the device 404s: #scenario"() {
        given:
        enableWrite()
        def reads = 0
        hubGet.register('/device/fullJson/42') { params ->
            if (++reads == 1) return deviceJson(plainDevice(42))
            if (stillThere) return deviceJson(plainDevice(42))
            throw new DeleteHttpException(scenario.contains('re-read failed') ? 500 : 404)
        }
        platformApps()
        hubGet.register('/device/forceDelete/42/json') { params -> if (reply == null) throw new RuntimeException('Hub API returned 500'); reply }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == false
        result.deleteStatus == status
        result.error.contains(errorText)
        (result.outcomeUnknown == true) == scenario.contains('re-read failed')
        (result.partial == true) == (scenario == 'partial')
        result.note.contains('do not retry the delete') == (scenario in ['partial', 'failed, yet gone'])

        where:
        scenario               | reply                   | stillThere || status    | errorText
        'partial'              | '{"status":"partial"}'  | false      || 'partial' | "reported 'partial'"
        'failed'               | '{"status":"failed"}'   | true       || 'failed'  | 'still exists'
        'failed, yet gone'     | '{"status":"failed"}'   | false      || 'failed'  | "reported 'failed'"
        'success, still there' | '{"status":"success"}'  | true       || 'success' | 'still exists'
        'no answer'            | null                    | true       || 'unknown' | 'Hub API returned 500'
        're-read failed'       | '{"status":"success"}'  | false      || 'success' | 'could not be read back'
        'no answer, re-read failed' | null               | false      || 'unknown' | 'could not be read back'
        'empty body, still there' | ''                     | true       || 'unknown' | 'still exists'
        'no status, still there'  | '{}'                   | true       || 'unknown' | "still exists after the delete (hub status 'unknown': {})"
    }

    @spock.lang.Unroll
    def "hub_delete_device whose reply carries no #field succeeds with a warning when the device is gone"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: []]
        deviceThenGone('42', plainDevice(42) + (parentAppId ? [parentAppId: parentAppId] : [:]))
        hubGet.register(path) { params -> reply }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then: 'a reply without the field the route reports says nothing; the 404 re-read decides'
        result.success == true
        result.deleteStatus == 'unknown'
        result.warnings.any { it.contains("reply to the delete was lost or did not confirm it (${shown})") }

        where:
        field    | parentAppId | path                                  | reply || shown
        'status' | null        | '/device/forceDelete/42/json'         | ''    || 'empty reply'
        'status' | null        | '/device/forceDelete/42/json'         | ' {} ' || '{}'
        'error'  | 300         | '/installedapp/deleteDevice/300/42'   | ''    || 'empty reply'
        'error'  | 300         | '/installedapp/deleteDevice/300/42'   | '{"ok":1}' || '{"ok":1}'
    }

    @spock.lang.Unroll
    def "hub_delete_device refuses a device apps use unless acknowledgeAppsUsing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        deviceThenGone('42', plainDevice(42), [appsUsingCount: '2', appsUsing: [
            [trueLabel: 'Kitchen Rule', name: 'Rule-5.1', disabled: false, id: 301, label: 'Kitchen Rule'],
            [trueLabel: 'MCP', name: 'MCP Rule Server', disabled: false, id: 1, label: 'MCP']]])
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def refused = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true]))

        then: 'the refusal names the apps and the argument, and nothing is deleted'
        refused.success == false
        refused.error.contains('used by 1 app(s): Kitchen Rule (app 301).')
        refused.note.contains('acknowledgeAppsUsing=true')
        refused.appsUsing == [[id: '301', label: 'Kitchen Rule']]
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        when:
        def deleted = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true, acknowledgeAppsUsing: true]))

        then:
        deleted.success == true
        deleted.warnings.any { it.contains('IN USE BY 1 APP(S)') }

        where:
        useGateways << [true, false]
    }

    def "hub_delete_device does not count this server's own device selection as an app using the device"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42), [appsUsingCount: '1', appsUsing: [
            [trueLabel: 'MCP', name: 'MCP Rule Server', disabled: false, id: 1, label: 'MCP']]])
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        !result.warnings.any { it.contains('IN USE BY') }
    }

    def "hub_delete_device whose reply is lost succeeds with a warning when the device is gone"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42))
        hubGet.register('/device/forceDelete/42/json') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.deleteStatus == 'unknown'
        result.warnings.any { it.contains('reply to the delete was lost') && it.contains('Read timed out') }
    }

    @spock.lang.Unroll
    def "hub_delete_device review returns the warnings and deletes nothing, without a backup (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: []]
        stateMap.lastBackupTimestamp = null
        platformApps()
        hubGet.register('/device/fullJson/42') { params ->
            deviceJson(plainDevice(42) + [controllerType: 'ZWV', parentAppId: 300],
                [appsUsingCount: '1', appsUsing: [[id: 301, label: 'Kitchen Rule', name: 'Rule-5.1']],
                 parentApp: [id: 300, label: 'Bond Integration', name: 'Bond', oauthClientSecret: 'SECRET-xyz']])
        }

        when:
        def response = mcpDriver.callTool('hub_delete_device', [deviceId: '42', review: true])

        then:
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.review == true
        inner.radio == 'zwave'
        inner.appsUsingCount == 1
        inner.appsUsing == [[id: '301', label: 'Kitchen Rule']]
        inner.parentApp == [id: '300', label: 'Bond Integration']
        inner.warnings.any { it.startsWith('Z-WAVE DEVICE:') }
        inner.blocked == null
        inner.note.contains('acknowledgeAppsUsing=true')
        !groovy.json.JsonOutput.toJson(inner).contains('SECRET-xyz')
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') || it.path.startsWith('/installedapp/') }

        where:
        useGateways << [true, false]
    }

    def "hub_delete_device review refuses confirm or acknowledgeAppsUsing"() {
        when:
        script.toolDeleteDevice([deviceId: '42', review: true, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('review deletes nothing')
    }

    def "hub_delete_device review needs the Write master, because it reads devices outside the selection"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_delete_device', [deviceId: '42', review: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "hub_delete_device refuses a device a protected app uses, acknowledged or not, and review says so (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['301']]
        platformApps()
        hubGet.register('/device/fullJson/42') { params ->
            deviceJson(plainDevice(42), [appsUsingCount: '1', appsUsing: [[id: 301, label: 'Kitchen Rule', name: 'Rule-5.1']]])
        }

        when:
        def refused = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true, acknowledgeAppsUsing: true]))
        def review = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_device', [deviceId: '42', review: true]))

        then:
        refused.success == false
        refused.error.contains('used by Kitchen Rule (app 301), on Protected apps')
        review.blocked == refused.error
        !review.note.contains('confirm=true')
        !hubGet.calls.any { it.path.startsWith('/installedapp/') || it.path.startsWith('/device/forceDelete/') }

        where:
        useGateways << [true, false]
    }

    def "hub_delete_device deletes an app's child through its parent app, with the parent id from the hub"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: []]
        deviceThenGone('42', plainDevice(42) + [parentAppId: 300], [parentApp: [id: 300, label: 'Bond', oauthClientSecret: 'SECRET-xyz']])
        hubGet.register('/installedapp/deleteDevice/300/42') { params -> '{"error":false}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.deletedVia == 'parentApp'
        result.deleteStatus == 'success'
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
        !groovy.json.JsonOutput.toJson(result).contains('SECRET-xyz')
    }

    def "hub_delete_device reports the parent app's error"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: []]
        platformApps()
        hubGet.register('/device/fullJson/42') { params -> deviceJson(plainDevice(42) + [parentAppId: 300]) }
        hubGet.register('/installedapp/deleteDevice/300/42') { params -> '{"error":true,"errorMessage":"device 42 not found"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == false
        result.deleteStatus == 'failed'
        result.error.contains('device 42 not found')
    }

    def "hub_delete_device refuses this server's own child device and names the tool that deletes it"() {
        given:
        enableWrite()
        platformApps()
        hubGet.register('/device/fullJson/42') { params ->
            deviceJson(plainDevice(42) + [parentAppId: 1], [parentApp: [id: 1, label: 'MCP']])
        }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == false
        result.error.contains('belongs to this MCP server')
        result.note.contains('hub_manage_virtual_device')
        !hubGet.calls.any { it.path.startsWith('/installedapp/') || it.path.startsWith('/device/forceDelete/') }
    }

    @spock.lang.Unroll
    def "hub_delete_device refuses the child of a protected app with no override (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['300']]
        platformApps()
        hubGet.register('/device/fullJson/42') { params ->
            deviceJson(plainDevice(42) + [parentAppId: 300], [parentApp: [id: 300, label: 'Bond']])
        }

        when:
        def inner = mcpDriver.parseInner(mcpDriver.callTool('hub_delete_device', [deviceId: '42', confirm: true, acknowledgeAppsUsing: true]))

        then:
        inner.success == false
        inner.error.contains('belongs to app 300 (Bond), which is on Protected apps')
        !hubGet.calls.any { it.path.startsWith('/installedapp/') || it.path.startsWith('/device/forceDelete/') }

        where:
        useGateways << [true, false]
    }

    def "hub_delete_device on a Hub Mesh linked device counts the mesh list's apps and asks for acknowledgeAppsUsing"() {
        given:
        enableWrite()
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceTypeName: 'Generic Bulb',
                              deviceNetworkId: 'mesh-linked-55', linkedDevice: true])
        hubGet.register('/hub2/hubMeshJson') { params ->
            '{"localLinkedDevices":[{"id":55,"name":"Linked Bulb","appsUsing":["Kitchen Rule","Away Lights"]}]}'
        }
        hubGet.register('/device/forceDelete/55/json') { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: '55', confirm: true])
        boolean sent = hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true, acknowledgeAppsUsing: true])

        then: 'refused first, then deleted with the linked-mesh and appsUsing warnings'
        refused.success == false
        refused.error.contains('used by 2 app(s): Kitchen Rule, Away Lights')
        !sent
        result.success == true
        result.deviceId == '55'
        result.warnings.any { it.contains('LINKED MESH DEVICE') && it.contains('peer hub is untouched') }
        result.warnings.any { it.contains('IN USE BY 2 APP(S)') && it.contains('Kitchen Rule') && it.contains('Away Lights') }
    }

    // A linked device whose mesh read FAILS is not "no apps use it": the appsUsing check did not run.
    def "hub_delete_device on a linked device asks for acknowledgeAppsUsing when the mesh read fails"() {
        given:
        enableWrite()
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceNetworkId: 'mesh-linked-55', linkedDevice: true])
        hubGet.register('/hub2/hubMeshJson') { params -> throw new RuntimeException('mesh JSON unreachable') }
        hubGet.register('/device/forceDelete/55/json') { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: '55', confirm: true])
        boolean sent = hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true, acknowledgeAppsUsing: true])

        then: 'not knowing who uses it needs the same acknowledgement as a known user'
        refused.success == false
        refused.error.contains('Could not check which apps use device 55')
        refused.note.contains('acknowledgeAppsUsing=true')
        !sent
        result.success == true
        result.warnings.any { it.contains('LINKED MESH DEVICE') }
        result.warnings.any { it.contains('COULD NOT CHECK') }
    }

    def "hub_delete_device tells the caller not to retry a partial Z-Wave delete and where the node stays"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42) + [controllerType: 'ZWV'])
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"partial"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == false
        result.partial == true
        result.note.contains('do not retry the delete')
        result.note.contains('Z-Wave details')
        result.note.contains('hub_call_zwave')
    }

    def "hub_delete_device counts an app only the platform lookup reports, and refuses it when protected"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: protectedIds]
        deviceThenGone('42', plainDevice(42))
        platformApps([[id: 415L, name: 'Easy Mobile Dashboard', label: 'Lobby'], [id: 3L, name: 'Easy Mobile Dashboard', label: 'All Devices']])
        hubGet.register('/hub2/appsList') { p ->
            groovy.json.JsonOutput.toJson([apps: [[data: [id: 415, name: 'Lobby', hidden: false], children: []],
                                                  [data: [id: 3, name: 'All Devices', hidden: true], children: []]]])
        }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true] + ack)

        then: 'a dashboard the hub made itself is listed but never needs the acknowledgement'
        result.success == false
        result.error.contains(error)
        result.appsUsing == [[id: '415', label: 'Lobby'], [id: '3', label: 'All Devices', notAddedByUser: true]]
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        where:
        protectedIds | ack                          || error
        []           | [:]                          || 'used by 1 app(s): Lobby (app 415).'
        ['415']      | [acknowledgeAppsUsing: true] || 'used by Lobby (app 415), on Protected apps'
        ['3']        | [acknowledgeAppsUsing: true] || 'used by All Devices (app 3), on Protected apps'
    }

    def "hub_delete_device needs no acknowledgement when only the hub's own dashboards use the device"() {
        given:
        enableWrite()
        deviceThenGone('42', plainDevice(42))
        platformApps([[id: 3L, name: 'Easy Mobile Dashboard', label: 'All Devices']])
        hubGet.register('/hub2/appsList') { p -> '{"apps":[{"data":{"id":3,"name":"All Devices","hidden":true},"children":[]}]}' }
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        !result.warnings.any { it.contains('IN USE BY') }
    }

    def "hub_delete_device matches a linked device's mesh-listed app to Protected apps by name"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['301']]
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceNetworkId: 'mesh-linked-55', linkedDevice: true])
        hubGet.register('/hub2/hubMeshJson') { params -> '{"localLinkedDevices":[{"id":55,"name":"Linked Bulb","appsUsing":["Kitchen Rule"]}]}' }
        hubGet.register('/hub2/appsList') { p -> '{"apps":[{"data":{"id":301,"name":"Kitchen Rule"},"children":[]}]}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true, acknowledgeAppsUsing: true])

        then:
        result.success == false
        result.error.contains('used by Kitchen Rule, on Protected apps')
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
    }

    def "hub_delete_device on a linked device whose own page lists apps uses those, with their ids"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['301']]
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceNetworkId: 'mesh-linked-55', linkedDevice: true],
            [appsUsingCount: '1', appsUsing: [[id: 301, label: 'Kitchen Rule', name: 'Rule-5.1']]])

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true, acknowledgeAppsUsing: true])

        then:
        result.success == false
        result.error.contains('used by Kitchen Rule (app 301), on Protected apps')
        !hubGet.calls.any { it.path == '/hub2/hubMeshJson' }
    }

    def "hub_delete_device on a linked device asks for acknowledgeAppsUsing when its row is missing from the mesh read"() {
        given:
        enableWrite()
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceNetworkId: 'mesh-linked-55', linkedDevice: true])
        hubGet.register('/hub2/hubMeshJson') { params -> '{"localLinkedDevices":[{"id":99,"name":"Other","appsUsing":[]}]}' }
        hubGet.register('/device/forceDelete/55/json') { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: '55', confirm: true])
        boolean sent = hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true, acknowledgeAppsUsing: true])

        then: 'not knowing who uses it needs the same acknowledgement as a known user'
        refused.success == false
        refused.error.contains('Could not check which apps use device 55')
        refused.note.contains('acknowledgeAppsUsing=true')
        !sent
        result.success == true
        result.warnings.any { it.contains('COULD NOT CHECK') }
    }

    def "hub_delete_device reads the Hub Mesh list for a linked device whose page lists only this server"() {
        given:
        enableWrite()
        deviceThenGone('55', [id: 55, label: 'Linked Bulb', name: 'Generic Bulb', deviceNetworkId: 'mesh-linked-55', linkedDevice: true],
            [appsUsingCount: '1', appsUsing: [[id: 1, label: 'MCP', name: 'MCP Rule Server']]])
        hubGet.register('/hub2/hubMeshJson') { params -> '{"localLinkedDevices":[{"id":55,"name":"Linked Bulb","appsUsing":["MCP","Kitchen Rule"]}]}' }
        hubGet.register('/device/forceDelete/55/json') { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: '55', confirm: true])

        then:
        refused.success == false
        refused.error.contains('used by 1 app(s): Kitchen Rule.')
        refused.appsUsing == [[id: null, label: 'Kitchen Rule']]
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
    }

    def "hub_delete_device review of a device no app uses needs no acknowledgement and checked every app"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['1', '500']]
        deviceThenGone('42', plainDevice(42))

        when:
        def review = script.toolDeleteDevice([deviceId: '42', review: true])

        then:
        review.success == true
        review.blocked == null
        review.note == 'Nothing was deleted. To delete, call again with confirm=true.'
        !review.warnings.any { it.contains('COULD NOT CHECK') }
    }

    @spock.lang.Unroll
    def "hub_delete_device deletes without acknowledgement when only this server uses the #kind device, though it is on Protected apps"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['1']]
        deviceThenGone('55', [id: 55, label: 'Bulb', name: 'Generic Bulb', deviceNetworkId: 'dni-55', linkedDevice: linked], page)
        hubGet.register('/hub2/hubMeshJson') { params -> '{"localLinkedDevices":[{"id":55,"name":"Bulb","appsUsing":["MCP"]}]}' }
        hubGet.register('/device/forceDelete/55/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '55', confirm: true])

        then:
        result.success == true
        !result.warnings.any { it.contains('IN USE BY') || it.contains('COULD NOT CHECK') }

        where:
        kind     | linked | page
        'plain'  | false  | [appsUsingCount: '1', appsUsing: [[id: 1, label: 'MCP', name: 'MCP Rule Server']]]
        'linked' | true   | [:]
    }

    @spock.lang.Unroll
    def "hub_delete_device fails closed when #failure and another app is on Protected apps"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['1', '500']]
        deviceThenGone(id, device, page)
        if (failure == 'the platform lookup throws') script.metaClass.getAppsUsingDevice = { Long d -> throw new RuntimeException('lookup down') }
        hubGet.register('/hub2/hubMeshJson') { params -> if (mesh == null) throw new RuntimeException('mesh down'); mesh }
        hubGet.register('/hub2/appsList') { params -> throw new RuntimeException('apps list down') }
        hubGet.register("/device/forceDelete/${id}/json") { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: id, confirm: true, acknowledgeAppsUsing: true])
        def review = script.toolDeleteDevice([deviceId: id, review: true])

        then: 'no argument gets past it'
        refused.success == false
        refused.error == "Could not check whether an app on Protected apps uses device ${id} (${reason}); nothing was deleted."
        refused.note == "Retry; if it keeps failing, remove the device from those apps by hand, or take them off Protected apps on the MCP app's Advanced page."
        review.blocked == refused.error
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        where:
        failure                       | id   | device                                     | page                       | mesh                                                                                   || reason
        'the platform lookup throws'  | '42' | plainDevice(42)                            | [:]                        | null                                                                                   || "the hub's app lookup failed"
        'appsUsing is malformed'      | '42' | plainDevice(42)                            | [appsUsing: [id: 301]]     | null                                                                                   || "the hub's app lookup failed"
        'the mesh read fails'         | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | null                                                                                   || 'the Hub Mesh read failed'
        'the mesh row is missing'     | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | '{"localLinkedDevices":[{"id":99,"appsUsing":[]}]}'                                    || 'the Hub Mesh read did not list this device or its apps'
        'the apps list is unreadable' | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | '{"localLinkedDevices":[{"id":55,"appsUsing":["Kitchen Rule"]}]}'                     || "the hub's app list could not be read"
        'two lookups fail'            | '55' | plainDevice(55) + [linkedDevice: true]     | [appsUsing: [id: 301]]     | null                                                                                   || "the hub's app lookup failed; the Hub Mesh read failed"
    }

    @spock.lang.Unroll
    def "hub_delete_device still only asks for acknowledgement when #failure and no other app is on Protected apps"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: ['1']]
        deviceThenGone(id, device, page)
        if (failure == 'the platform lookup throws') script.metaClass.getAppsUsingDevice = { Long d -> throw new RuntimeException('lookup down') }
        hubGet.register('/hub2/hubMeshJson') { params -> if (mesh == null) throw new RuntimeException('mesh down'); mesh }
        hubGet.register('/hub2/appsList') { params -> throw new RuntimeException('apps list down') }
        hubGet.register("/device/forceDelete/${id}/json") { params -> '{"status":"success"}' }

        when:
        def refused = script.toolDeleteDevice([deviceId: id, confirm: true])
        boolean sent = hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }
        def deleted = script.toolDeleteDevice([deviceId: id, confirm: true, acknowledgeAppsUsing: true])

        then:
        refused.success == false
        refused.error.contains(error)
        refused.note == 'Check the apps with the user, then call again with acknowledgeAppsUsing=true.'
        !sent
        deleted.success == true

        where:
        failure                       | id   | device                                     | page                       | mesh                                                                || error
        'the platform lookup throws'  | '42' | plainDevice(42)                            | [:]                        | null                                                                || "Could not check which apps use device 42 (the hub's app lookup failed)."
        'appsUsing is malformed'      | '42' | plainDevice(42)                            | [appsUsing: [id: 301]]     | null                                                                || "Could not check which apps use device 42 (the hub's app lookup failed)."
        'the mesh read fails'         | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | null                                                                || 'Could not check which apps use device 55 (the Hub Mesh read failed).'
        'the mesh row is missing'     | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | '{"localLinkedDevices":[{"id":99,"appsUsing":[]}]}'                 || 'Could not check which apps use device 55 (the Hub Mesh read did not list this device or its apps).'
        'the apps list is unreadable' | '55' | plainDevice(55) + [linkedDevice: true]     | [:]                        | '{"localLinkedDevices":[{"id":55,"appsUsing":["Kitchen Rule"]}]}'  || 'used by 1 app(s): Kitchen Rule.'
    }

    // The hub deletes a device's children with it (read live: the parent's own appsUsing does not name their apps).
    private void parentWithChild(Map childPage) {
        deviceThenGone('42', plainDevice(42), [childDevices: ['42': [[id: 43, label: 'Outlet 1', name: 'Virtual Switch', parentDeviceId: 42]]], hasChildren: true])
        hubGet.register('/device/fullJson/43') { p ->
            if (childPage == null) throw new RuntimeException('offline')
            groovy.json.JsonOutput.toJson([device: plainDevice(43)] + childPage)
        }
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }
    }

    @spock.lang.Unroll
    def "hub_delete_device refuses a parent whose child device #scenario"() {
        given:
        enableWrite()
        atomicStateMap.protectedAppsPolicy = [ids: protectedIds]
        parentWithChild(childPage)

        when:
        def review = script.toolDeleteDevice([deviceId: '42', review: true])
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true] + ack)

        then:
        review.childDevices == [[id: '43', label: 'Outlet 1']]
        review.warnings.any { it == 'HAS 1 CHILD DEVICE(S): Outlet 1 (43). The hub deletes them with this device.' }
        result.success == false
        result.error.contains(error)
        !hubGet.calls.any { it.path.startsWith('/device/forceDelete/') }

        where:
        scenario                      | childPage                                                  | protectedIds | ack                          || error
        'an app uses'                 | [appsUsing: [[id: 301, name: 'Porch']], appsUsingCount: 1] | []           | [:]                          || 'used by 1 app(s): Porch (app 301), through child device 43.'
        'a protected app uses'        | [appsUsing: [[id: 301, name: 'Porch']], appsUsingCount: 1] | ['301']      | [acknowledgeAppsUsing: true] || 'used by Porch (app 301), through child device 43, on Protected apps'
        'cannot be read'              | null                                                       | []           | [:]                          || 'the apps using child device(s) 43 could not be read'
        'cannot be read, one protected' | null                                                     | ['301']      | [acknowledgeAppsUsing: true] || 'Could not check whether an app on Protected apps uses device 42'
    }

    def "hub_delete_device deletes a parent with an unused child without an acknowledgement, naming the child"() {
        given:
        enableWrite()
        parentWithChild([appsUsing: [], appsUsingCount: 0])

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.warnings.any { it.contains('HAS 1 CHILD DEVICE(S): Outlet 1 (43)') }
    }

    def "hub_delete_device names the MCP rules that reference the device"() {
        given:
        enableWrite()
        settingsMap.enableCustomRuleReadOnly = true
        deviceThenGone('42', plainDevice(42))
        def rule = new support.TestChildApp() {
            @Override Map getRuleData() { [id: 9, name: 'Porch Rule', actions: [[type: 'device_command', deviceId: '42']]] }
        }
        rule.id = 9L
        childAppsList << new support.TestChildApp(id: 7L, label: 'Fine Rule') << rule

        when:
        def result = script.toolDeleteDevice([deviceId: '42', review: true])

        then:
        result.review == true
        result.warnings.any { it == 'REFERENCED BY 1 MCP RULE(S): Porch Rule (ID: 9). These rules WILL BREAK after deletion.' }
    }

    def "hub_delete_device warns when the MCP rule check fails as a whole"() {
        given:
        enableWrite()
        settingsMap.enableCustomRuleReadOnly = true
        deviceThenGone('42', plainDevice(42))
        childAppsList << new support.TestChildApp() {
            @Override Map getRuleData() { throw new IllegalStateException('offline') }
            @Override Long getId() { throw new IllegalStateException('offline') }
        }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', review: true])

        then:
        result.warnings.any { it == 'COULD NOT CHECK the MCP rule(s) for references to this device.' }
    }

    def "hub_delete_device warns when an MCP rule could not be checked for references"() {
        given:
        enableWrite()
        settingsMap.enableCustomRuleReadOnly = true
        deviceThenGone('42', plainDevice(42))
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }
        childAppsList << new support.TestChildApp(id: 7L, label: 'Fine Rule')
        def broken = new support.TestChildApp() {
            @Override Map getRuleData() { throw new IllegalStateException('rule state unreadable') }
        }
        broken.id = 8L
        childAppsList << broken

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success == true
        result.warnings.any { it == 'COULD NOT CHECK 1 MCP rule(s) for references to this device.' }
    }

    def "hub_delete_device does NOT read Hub Mesh for an ordinary (non-linked) device"() {
        given:
        enableWrite()
        deviceThenGone('56', plainDevice(56, 'Plain Switch'))
        hubGet.register('/device/forceDelete/56/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '56', confirm: true])

        then:
        result.success == true
        !hubGet.calls.any { it.path == '/hub2/hubMeshJson' }
        !result.warnings.any { it.contains('LINKED MESH DEVICE') }
    }

    @spock.lang.Unroll
    def "hub_delete_device audits native activity and the #radio warning from controllerType (bypass=#bypass)"() {
        given:
        enableWrite()
        settingsMap.bypassDeviceAllowlist = bypass
        settingsMap.selectedDevices = []
        script.metaClass.findDevice = { Object id -> throw new AssertionError('Delete audit must not read SDK device state') }
        def auditLogs = []
        script.metaClass.mcpLog = { String level, String category, String message -> auditLogs << message }
        deviceThenGone('42', [id: 42, name: 'Native Name', label: null, deviceNetworkId: dni,
                              deviceTypeName: 'Native Driver', deviceTypeNamespace: 'hubitat', controllerType: controllerType,
                              lastActivityTime: '2009-02-13T22:31:30+0000'])
        hubGet.register('/device/eventsJson/42') { params ->
            '[{"name":"switch","value":"on","date":"2009-02-13T22:31:30+0000","descriptionText":"Native Name is on","isStateChange":true}]'
        }
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success
        result.deviceName == 'Native Name'
        result.auditInfo.deviceType == 'Native Driver'
        result.auditInfo.deviceNetworkId == dni
        result.warnings.any { it.contains('ACTIVE DEVICE:') && it.contains('1.0 hours ago') }
        result.warnings.any { it.contains('HAS RECENT EVENTS:') && it.contains('switch=on') && it.contains('2009-02-13T22:31:30') }
        result.warnings.count { it.contains('Z-WAVE DEVICE:') || it.contains('ZIGBEE DEVICE:') } == (radio ? 1 : 0)
        !radio || result.warnings.any { it.startsWith(radio + ' DEVICE:') }
        auditLogs.any { it.contains('DELETE DEVICE AUDIT:') && it.contains("'Native Name'") && it.contains('Type: Native Driver') && it.contains('DNI: ' + dni) }
        !hubGet.calls.any { it.path.contains('zwaveDetails') || it.path.contains('zigbeeDetails') || it.path.contains('zwaveInfo') || it.path.contains('zigbeeInfo') }

        where: 'the DNI no longer decides: a 2-hex DNI on a virtual device is not Z-Wave'
        bypass | radio    | dni           | controllerType
        false  | 'Z-WAVE' | 'node-7'      | 'ZWV'
        true   | 'ZIGBEE' | 'zigbee-node' | 'ZGB'
        true   | null     | '2A'          | null
    }

    def "hub_delete_device names a last credential-named event with its value hidden, in the warning and the audit log"() {
        given:
        enableWrite()
        settingsMap.bypassDeviceAllowlist = true
        def auditLogs = []
        script.metaClass.mcpLog = { String level, String category, String message -> auditLogs << message }
        deviceThenGone('42', [id: 42, name: 'Door Lock', deviceNetworkId: 'lock-42', deviceTypeName: 'Virtual Lock', deviceTypeNamespace: 'hubitat'])
        hubGet.register('/device/eventsJson/42') { params ->
            '[{"name":"lockCodes","value":"{\\"1\\":{\\"code\\":\\"4321\\"}}","date":"2009-02-13T22:31:30+0000","descriptionText":"codes 4321"}]'
        }
        hubGet.register('/device/forceDelete/42/json') { params -> '{"status":"success"}' }

        when:
        def result = script.toolDeleteDevice([deviceId: '42', confirm: true])

        then:
        result.success
        result.warnings.any { it.contains('HAS RECENT EVENTS: Last event was lockCodes=' + script._appConfigRedactedMarker()) }
        !groovy.json.JsonOutput.toJson(result).contains('4321')
        !auditLogs.any { it.contains('4321') }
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
    def 'delete distinguishes unavailable activity history from a quiet device with events=#events'() {
        given:
        enableWrite()
        deviceThenGone('42', [id: 42, name: 'Audit Device', deviceNetworkId: 'scratch-42', lastActivityTime: 'unparseable'])
        hubGet.register('/device/eventsJson/42') { events }
        hubGet.register('/device/forceDelete/42/json') { '{"status":"success"}' }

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
