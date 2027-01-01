package server

import support.ToolSpecBase
import groovy.json.JsonSlurper

/**
 * Spec for the hub-DB (whole-hub database) backup surface added in issue #259 item #1
 * (McpItemBackupsLib): hub_create_backup (+ folded schedule and cloud=true), the hub-DB scopes of
 * hub_list_backups / hub_restore_backup, and hub_delete_backup. Source-code backup list, get and
 * restore are covered by ToolAppsDriversSpec and ToolAppDriverCodeSpec.
 *
 * GET endpoints are stubbed via hubGet.register (the mock keys on path; the query Map is
 * recorded, not matched). The schedule POST is captured via a hubInternalPostJson override.
 * The upload path's httpGet/httpPost are overridden on the metaClass (no real I/O). enableWrite()
 * + lastBackupTimestamp satisfies the destructive-confirm gate (24h backup).
 */
class ToolBackupSpec extends ToolSpecBase {

    private Map posted
    // asynchttpGet is an AppExecutor API method: a script.metaClass override never fires, so the
    // shared mock records the triggers. backupLands=false is a backup the hub never lists.
    @spock.lang.Shared List triggers = []
    @spock.lang.Shared boolean backupLands = true

    def setupSpec() {
        appExecutor.asynchttpGet(*_) >> { args -> triggers << args[1] }
        appExecutor.toDateTime(_ as String) >> { String value -> hubToDateTime(value) }
    }

    def setup() {
        posted = [:]
        // A triggered backup adds a list entry. The hub lists it while still writing; the idle statusJson stub means finished.
        triggers.clear()
        backupLands = true
        hubGet.register('/hub2/localBackups') { params ->
            '[{"name":"local-1.lzf","createTime":"2026-06-01","createTimeOrig":"2026-06-01T00:00:00+0000","fileSize":"1 MB"}' +
                (triggers && backupLands ? ',{"name":"local-2.lzf","createTimeOrig":"2026-06-02T00:00:00+0000","fileSize":"1 MB"}' : '') + ']'
        }
        hubGet.register('/hub2/cloudBackups') { params -> '{"backups":[{"path":"cloud/abc.lzf","createTime":"2026-06-02","fileSize":"24 MB","hubVersion":"2.5.0","hubName":"CrameHub"}]}' }
        ['/hub2/restoreLocalBackup', '/hub2/restoreCloudBackup', '/hub2/restoreUploadedBackup',
         '/hub2/deleteLocalBackup', '/hub2/deleteCloudBackup'].each { p ->
            hubGet.register(p) { params -> '{"success":true}' }
        }
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":false,"cloudBackupInProgress":false}' }
        // current schedule (read-merge source); cloud off, no stored password
        hubGet.register('/hub2/backup/json') { params -> '{"localBackupFrequency":1,"cloudBackupFrequency":0,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"backupPassword":null}' }
        // schedule POST capture
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            posted.path = path; posted.body = new JsonSlurper().parseText(body); return [success: true]
        }
        // create-backup plumbing: no real sleeps, no hub-security lookup
        script.metaClass.pauseExecution = { long ms -> null }
        script.metaClass.getHubSecurityCookie = { -> null }
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    // ---------- hub_list_backups scope ----------

    def "scope=hub_local fetches /hub2/localBackups into hubLocalBackups and folds in the schedule"() {
        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then:
        r.scope == 'hub_local'
        r.hubLocalBackups.size() == 1
        r.hubLocalBackups[0].name == 'local-1.lzf'
        r.hubCloudBackups == null

        and: 'the automatic-backup schedule is folded in (and never carries the password)'
        r.schedule.localBackupFrequency == 1
        r.schedule.cloudBackupFrequency == 0
        r.schedule.hour == 3                 // from databaseCleanupTimeHour
        r.schedule.minute == 0               // from databaseCleanupJobMinute
        r.schedule.localBackupEnabled == true
        r.schedule.cloudBackupEnabled == false
        !r.schedule.keySet().any { it.toLowerCase().contains('password') }
    }

    def "scope=hub_local reads the hub's fileSize and marks full local backups"() {
        given: "the 2.5.2 list shape: size as fileSize, plus the full-backup fields"
        hubGet.register('/hub2/localBackups') { params ->
            '[{"name":"db.lzf","fileSize":"3 MB","platformVersion":"2.5.2.129","fullBackup":false,"hasZWave":false,"hasZigbee":false,"createTime":"t1","createTimeOrig":"t1"},' +
            '{"name":"full_x.tar.gz","fileSize":"40 MB","platformVersion":"2.5.2.129","fullBackup":true,"hasZWave":true,"hasZigbee":true,"createTime":"t2","createTimeOrig":"t2"}]'
        }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then: 'the fileSize/full-backup marking holds AND the schedule still folds in'
        r.hubLocalBackups.collect { it['size'] } == ['3 MB', '40 MB']
        r.hubLocalBackups.collect { it.fullBackup } == [false, true]
        r.hubLocalBackups[1].hasZigbee == true
        r.hubLocalBackups[1].hasZWave == true
        r.hubLocalBackups[0].platformVersion == '2.5.2.129'
        r.schedule.localBackupFrequency == 1
        r.schedule.hour == 3
    }

    def "scope=hub_cloud fetches /hub2/cloudBackups into hubCloudBackups and folds in the schedule"() {
        when:
        def r = script.toolListItemBackups([scope: 'hub_cloud'])

        then:
        r.hubCloudBackups.size() == 1
        r.hubCloudBackups[0].path == 'cloud/abc.lzf'
        r.hubCloudBackups[0].size == '24 MB'
        hubGet.calls.find { it.path == '/hub2/cloudBackups' }.params == [reload: false]
        r.schedule.localBackupFrequency == 1
    }

    @spock.lang.Unroll
    def "the cloud list says which backups are this hub's own (#label)"() {
        given: 'the list holds every hub on the account, two with the same name'
        hubGet.register('/hub2/cloudBackups') { params ->
            '{"backups":[{"path":"a/uid-1_x","hubName":"Home","hubUID":"uid-1"},{"path":"a/uid-2_x","hubName":"Home","hubUID":"uid-2"},{"path":"a/old","hubName":"Home"}]}'
        }
        hubGet.register('/hub2/hubData') { params -> hubData }

        when:
        def r = script.toolListItemBackups([scope: 'hub_cloud'])

        then:
        r.hubCloudBackups.collect { it.path } == ['a/uid-1_x', 'a/uid-2_x', 'a/old']
        r.hubCloudBackups.collect { it.containsKey('thisHub') ? it.thisHub : 'absent' } == expected

        where:
        label             | hubData              || expected
        'hub id known'    | '{"hubId":"uid-1"}'  || [true, false, 'absent']
        'hub id unknown'  | '{}'                 || ['absent', 'absent', 'absent']
    }

    def "scope=all returns the source section AND both hub-DB sections AND the schedule"() {
        when:
        def r = script.toolListItemBackups([scope: 'all'])

        then:
        r.containsKey('backups')          // source-code section preserved
        r.hubLocalBackups != null
        r.hubCloudBackups != null
        r.schedule != null
        r.schedule.hour == 3
    }

    def "a non-numeric schedule field preserves the backups and reports partial (does not abort the listing)"() {
        given: 'the hub returns a malformed (non-numeric) frequency in /hub2/backup/json'
        hubGet.register('/hub2/backup/json') { params -> '{"localBackupFrequency":"oops","cloudBackupFrequency":0,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0}' }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then: 'the malformed schedule becomes a partial/error, not a thrown abort that loses the backups'
        noExceptionThrown()
        r.hubLocalBackups.size() == 1
        r.schedule == null
        r.partial == true
        r.hubBackupErrors.any { it.toLowerCase().contains('schedule') }
    }

    def "a failed schedule read folds into hubBackupErrors + partial, never failing the listing"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> throw new RuntimeException('boom') }

        when:
        def r = script.toolListItemBackups([scope: 'hub_local'])

        then: 'the listing still returns the hub-DB backups; the schedule failure is recorded as partial'
        r.hubLocalBackups.size() == 1
        !r.containsKey('schedule')
        r.partial == true
        r.hubBackupErrors.any { it.toLowerCase().contains('schedule') }
    }

    def "default scope=source does not touch the hub-DB endpoints (no schedule block)"() {
        when:
        def r = script.toolListItemBackups([:])

        then:
        r.containsKey('backups')
        r.hubLocalBackups == null
        !r.containsKey('schedule')
        hubGet.calls.every { !(it.path in ['/hub2/localBackups', '/hub2/cloudBackups', '/hub2/backup/json']) }
    }

    def "an invalid scope is rejected"() {
        when:
        script.toolListItemBackups([scope: 'bogus'])

        then:
        thrown(IllegalArgumentException)
    }

    // ---------- hub_create_backup + folded schedule ----------

    def "hub_create_backup catalog leaves confirm conditional for schedule-only calls"() {
        when:
        def toolDef = script.getAllToolDefinitions().find {
            it.name == 'hub_create_backup'
        }
        def required = script.requiredParamsByTool()

        then: 'the catalog and its derived prevalidation memo permit the documented shape'
        toolDef != null
        toolDef.inputSchema.properties?.containsKey('confirm')
        toolDef.inputSchema.properties?.containsKey('scheduleOnly')
        toolDef.inputSchema.properties?.containsKey('schedule')
        !(toolDef.inputSchema.required ?: []).contains('confirm')
        !required.containsKey('hub_create_backup')
    }

    def "scheduleOnly without confirm succeeds through the MCP dispatch surface"() {
        when:
        def response = mcpDriver.callTool('hub_create_backup', [
            schedule: [hour: 1, minute: 0], scheduleOnly: true
        ])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result?.isError != true
        inner.success == true
        inner.scheduleUpdated == true
        posted.path == '/hub2/updateBackupSchedule'
        posted.body.hour == 1
        posted.body.minute == 0
        triggers.isEmpty()
    }

    def "create with a schedule POSTs /hub2/updateBackupSchedule and reports scheduleUpdated"() {
        given:
        enableWrite()

        when:
        def r = script.toolCreateHubBackup([confirm: true, schedule: [hour: 3, minute: 30, localBackupFrequency: 1, cloudBackupFrequency: 0, cloudBackupPassword: 'pw']])

        then:
        r.success == true
        r.scheduleUpdated == true
        posted.path == '/hub2/updateBackupSchedule'
        posted.body.hour == 3
        posted.body.minute == 30
        posted.body.cloudBackupPassword == 'pw'
    }

    def "scheduleOnly sets the schedule WITHOUT creating a backup and needs no confirm"() {
        when:
        def r = script.toolCreateHubBackup([schedule: [hour: 1, minute: 0], scheduleOnly: true])

        then:
        r.success == true
        r.scheduleUpdated == true
        r.message.toLowerCase().contains('schedule')
        posted.path == '/hub2/updateBackupSchedule'
    }

    // ---------- folded schedule block on hub_list_backups (read-only) ----------

    def "the schedule block reports cloudBackupEnabled + entitlements when cloud is on, and never the password"() {
        given: 'a schedule with cloud backup enabled and entitlements present'
        hubGet.register('/hub2/backup/json') { params ->
            '{"localBackupFrequency":7,"cloudBackupFrequency":14,"databaseCleanupTimeHour":2,"databaseCleanupJobMinute":30,"backupPassword":"s3cret","hasCloudBackupEntitlements":true,"hasCloudRestoreEntitlements":true}'
        }

        when:
        def r = script.toolListItemBackups([scope: 'hub'])

        then:
        r.schedule.cloudBackupFrequency == 14
        r.schedule.cloudBackupEnabled == true
        r.schedule.hour == 2
        r.schedule.minute == 30
        r.schedule.hasCloudBackupEntitlements == true
        r.schedule.hasCloudRestoreEntitlements == true

        and: 'the cloud-backup password is never surfaced even when the hub returns one'
        !r.schedule.keySet().any { it.toLowerCase().contains('password') }
        !r.schedule.values().contains('s3cret')
    }

    def "the schedule block reaches the hub through the MCP dispatch surface"() {
        when:
        def response = mcpDriver.callTool('hub_list_backups', [scope: 'hub_local'])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result?.isError != true
        inner.schedule.localBackupFrequency == 1
        inner.schedule.hour == 3
        !inner.schedule.keySet().any { it.toLowerCase().contains('password') }
    }

    def "create without confirm throws"() {
        when:
        script.toolCreateHubBackup([:])

        then:
        thrown(IllegalArgumentException)
    }

    def "a schedule with confirm:false is rejected BEFORE the schedule is written (no partial side effect)"() {
        given:
        settingsMap.enableWrite = true

        when:
        script.toolCreateHubBackup([schedule: [hour: 5, minute: 0], confirm: false])

        then:
        thrown(IllegalArgumentException)
        posted.isEmpty()   // the /hub2/updateBackupSchedule POST never happened
    }

    @spock.lang.Unroll
    def "a bad schedule is refused before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolCreateHubBackup([confirm: true, schedule: schedule])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()
        posted.isEmpty()

        where:
        label                          | schedule                                      | expected
        'an out-of-range hour'         | [hour: 99, minute: 0]                         | 'schedule.hour must be a whole number 0-23'
        'a non-numeric hour'           | [hour: 'abc', minute: 0]                      | 'schedule.hour must be a whole number 0-23'
        'a fractional minute'          | [minute: 1.5]                                 | 'schedule.minute'
        'a frequency outside the enum' | [localBackupFrequency: 4]                     | 'schedule.localBackupFrequency must be one of 0, 1, 2, 3, 5, 7, 14, 21, 28'
        'a typo named before the rest' | [hourr: 3, minute: 99]                        | 'Unknown schedule field(s): hourr'
        'a non-object schedule'        | 'daily'                                       | 'schedule must be an object'
        'an empty schedule'            | [:]                                           | 'schedule must be an object with at least one of hour'
        'a negative hour'              | [hour: -1]                                    | 'schedule.hour must be a whole number 0-23'
        'a null minute'                | [minute: null]                                | 'schedule.minute must be a whole number 0-59'
        'a null frequency'             | [localBackupFrequency: null]                  | 'schedule.localBackupFrequency must be one of'
        'a non-string password'        | [cloudBackupPassword: 5]                      | 'cloudBackupPassword must be a string'
    }

    @spock.lang.Unroll
    def "schedule values given as #label are accepted and posted as whole numbers"() {
        when:
        def r = script.toolCreateHubBackup([schedule: schedule, scheduleOnly: true])

        then:
        r.success == true
        posted.body.subMap(expected.keySet()) == expected

        where:
        label            | schedule                                          | expected
        'digit strings'  | [hour: '3', minute: '07', localBackupFrequency: '7'] | [hour: 3, minute: 7, localBackupFrequency: 7]
        'whole decimals' | [hour: 3.0, minute: 5.0G]                         | [hour: 3, minute: 5]
        'the lower ends' | [hour: 0, minute: 0, localBackupFrequency: 0]     | [hour: 0, minute: 0, localBackupFrequency: 0]
        'the upper ends' | [hour: 23, minute: 59, localBackupFrequency: 28]  | [hour: 23, minute: 59, localBackupFrequency: 28]
    }

    @spock.lang.Unroll
    def "a schedule change is not posted when the hub's current schedule is #label"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> body }

        when:
        def r = script.toolCreateHubBackup([schedule: schedule, scheduleOnly: true])

        then:
        r.success == false
        r.error.contains('/hub2/backup/json')
        r.note.contains('Nothing was changed')
        posted.isEmpty()

        where:
        label              | schedule                  | body
        'an HTML page'     | [hour: 3, minute: 0]      | '<html>login</html>'
        'a JSON list'      | [hour: 3, minute: 0]      | '[]'
        'empty'            | [hour: 3, minute: 0]      | ''
        'missing its hour' | [localBackupFrequency: 2] | '{"localBackupFrequency":1,"cloudBackupFrequency":0,"databaseCleanupTimeHour":null,"databaseCleanupJobMinute":0}'
    }

    @spock.lang.Unroll
    def "a failed schedule save says what is known: #label"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> reply.call() }

        when:
        def r = script.toolCreateHubBackup([schedule: [hour: 3], confirm: true])

        then:
        r.success == false
        r.outcome == outcome
        r.error.contains(error)
        r.note.contains(note)
        r.note.contains('Nothing was changed') == (outcome == null)
        r.backupCreated == false
        r.note.startsWith('No backup was created.')
        triggers.isEmpty()

        where:
        label              | reply                                                                                    | outcome   | error                | note
        'no answer'        | { throw new SocketTimeoutException('Read timed out') }                                   | 'unknown' | 'Read timed out'     | "hub_list_backups(scope='hub_local')"
        'an HTTP refusal'  | { throw new support.HubHttpException(400, 'Bad Request', [message: 'bad frequency']) }   | null      | 'bad frequency'      | 'Nothing was changed'
        'an HTTP 500'      | { throw new support.HubHttpException(500, 'Server Error', [message: 'save broke']) }    | 'unknown' | 'save broke'         | "hub_list_backups(scope='hub_local')"
        'an HTML answer'   | { [_unparseable: true, message: 'hub returned a non-JSON body'] }                        | 'unknown' | 'not readable'       | "hub_list_backups(scope='hub_local')"
        'an empty answer'  | { null }                                                                                 | 'unknown' | 'not readable'       | "hub_list_backups(scope='hub_local')"
        'a reported failure' | { [success: false, message: 'no such hour'] }                                          | null      | 'no such hour'       | 'Nothing was changed'
    }

    def "a schedule typo through dispatch is named before any hub call"() {
        given:
        enableWrite()
        hubGet.register('/hub2/backup/json') { params -> '{"localBackupFrequency":1,"cloudBackupFrequency":7,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0}' }

        when:
        def resp = mcpDriver.callTool('hub_create_backup', [schedule: [hourr: 3], scheduleOnly: true])

        then:
        resp.result.isError == true
        resp.result.content[0].text.contains('Unknown schedule field(s): hourr')
        posted.isEmpty()
        hubGet.calls.isEmpty()
    }

    def "an unknown cloudDownload field is refused before any hub call"() {
        when:
        script.toolCreateHubBackup([cloudDownload: [path: 'cloud/abc.lzf', cloudBackupPassword: 'pw', parts: 'files'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Unknown cloudDownload field(s): parts')
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "cloudDownload is refused before any hub call: #label"() {
        when:
        script.toolCreateHubBackup([confirm: true, cloudDownload: spec] + extra)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label               | spec                                                  | extra                                      | expected
        'a missing path'    | [cloudBackupPassword: 'pw']                           | [:]                                        | 'cloudDownload needs a path'
        'a bad part'        | [path: 'p', cloudBackupPassword: 'pw', part: 'zwave'] | [:]                                        | "cloudDownload.part must be 'database' or 'files'"
        'a non-text path'   | [path: ['a']]                                         | [:]                                        | 'cloudDownload path must be a string'
        'a number password' | [path: 'p', cloudBackupPassword: 5]                   | [:]                                        | 'cloudDownload cloudBackupPassword must be a string'
        'a non-object'      | 'cloud/abc.lzf'                                       | [:]                                        | 'cloudDownload must be an object'
        'with mock'         | [path: 'p', cloudBackupPassword: 'pw']                | [mock: true]                               | 'cloudDownload runs on its own; send mock'
        'with scheduleOnly' | [path: 'p', cloudBackupPassword: 'pw']                | [scheduleOnly: true, schedule: [hour: 3]]  | 'cloudDownload runs on its own; send scheduleOnly, schedule'
    }

    @spock.lang.Unroll
    def "hub_create_backup refuses #label before any hub call"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = developerMode

        when:
        script.toolCreateHubBackup([confirm: true, schedule: [hour: 3]] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message == expected
        hubGet.calls.isEmpty()
        posted.isEmpty()

        where:
        label                          | args                                  | expected
        'a non-boolean full'           | [full: 'yes']                         | "full must be true or false (got 'yes')"
        'a non-boolean mock'           | [mock: 1]                             | "mock must be true or false (got '1')"
        'a non-boolean scheduleOnly'   | [scheduleOnly: 'true']                | "scheduleOnly must be true or false (got 'true')"
        'a non-boolean testNetworkBackup' | [testNetworkBackup: 'x']           | "testNetworkBackup must be true or false (got 'x')"
        'mockEpoch without mock'       | [mockEpoch: 1234000000000L]           | 'mockEpoch applies only with mock=true.'
        'a fractional mockEpoch'       | [mock: true, mockEpoch: 1.5]         | 'mockEpoch must be a whole number of epoch milliseconds.'
        'a mockEpoch that is no number' | [mock: true, mockEpoch: 'yesterday'] | 'mockEpoch must be a whole number of epoch milliseconds.'
        'a mock without Developer Mode' | [mock: true]                         | 'hub_create_backup mock=true requires Developer Mode (it satisfies the destructive-confirm gate WITHOUT a real backup -- test environments only).'

        developerMode = label != 'a mock without Developer Mode'
    }

    // ---------- hub_create_backup cloud=true ----------

    // Built from the hub's own page code (the fields it reads), not captured from a live run.
    static final String CLOUD_OK = '{"status":true,"zigbee":true,"database":true,"zwave":true,"fileManager":true,"upload":true,"degraded":false,"message":"Backup completed successfully."}'
    // The live answer of a hub without a cloud backup subscription.
    static final String CLOUD_FAIL = '{"status":false,"zigbee":false,"database":false,"zwave":false,"fileManager":false,"upload":false,"degraded":false,"message":"We couldn\'t create your backup. Please try again. If it fails again, contact Hubitat Support."}'

    def "cloud=true runs the cloud backup and reports its parts without stamping the local-backup gate"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        def timeouts = []
        script.metaClass.hubInternalGet = { String p, Map q = [:], Integer t = 30 ->
            if (p == '/hub/cloud/triggerBackupWithStatus') timeouts << t
            hubGet.call(p, q)
        }
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_OK }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then: 'the hub answers only when the upload ends'
        timeouts == [300]
        r.success == true
        r.cloud == true
        r.message == 'Backup completed successfully.'
        r.parts == [database: true, zigbee: true, zwave: true, fileManager: true, upload: true]
        !r.containsKey('degraded')
        hubGet.calls.find { it.path == '/hub/cloud/triggerBackupWithStatus' }.params == [migration: false]
        stateMap.lastBackupTimestamp == null
        !hubGet.calls.any { it.path == '/hub/backup/statusJson' }
    }

    def "a degraded cloud backup succeeds with the hub's message as a warning"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> '{"status":true,"degraded":true,"database":true,"zigbee":false,"message":"Zigbee data was skipped."}' }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == true
        r.degraded == true
        r.warning == 'Zigbee data was skipped.'
        r.parts == [database: true, zigbee: false]
    }

    def "a failed cloud backup returns the hub's message and says nothing was backed up"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_FAIL }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error.startsWith("We couldn't create your backup")
        r.note.contains('Nothing was backed up to the cloud')
        r.parts == [database: false, zigbee: false, zwave: false, fileManager: false, upload: false]
    }

    def "a failed cloud backup whose upload the hub reports done does not claim nothing was uploaded"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> '{"status":false,"database":true,"zwave":false,"upload":true,"message":"Z-Wave failed."}' }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error == 'Z-Wave failed.'
        r.parts == [database: true, zwave: false, upload: true]
        !r.note.contains('Nothing was backed up')
        r.note.contains("hub_list_backups(scope='hub_cloud')")
        script._writeOutcome(r).outcome == 'partial'
    }

    @spock.lang.Unroll
    def "an unreadable cloud backup answer (#label) is an unknown outcome"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> body }
        def warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warnings << message }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.error.contains('not readable')
        r.note.contains("hub_list_backups(scope='hub_cloud')")
        warnings.any { it.startsWith('cloud backup') }

        where:
        label       | body
        'empty'     | ''
        'HTML page' | '<html>login</html>'
    }

    def "a failed cloud backup without a message names the incomplete parts"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> '{"status":false,"database":true,"zigbee":false,"upload":false}' }
        def warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warnings << message }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error == 'Backup failed, incomplete tasks: Zigbee backup, backup upload.'
        script._writeOutcome(r).outcome == 'failed'
        warnings.any { it.startsWith('cloud backup failed: Backup failed, incomplete tasks') }
    }

    def "cloud=true on a hub without the cloud backup subscription is refused before anything is sent"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> '{"hasCloudBackupEntitlements":false}' }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error.contains('hasCloudBackupEntitlements')
        r.note.contains('Nothing was sent')
        !hubGet.calls.any { it.path == '/hub/cloud/triggerBackupWithStatus' }
    }

    def "cloud=true still sends the backup when the subscription read fails"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> throw new RuntimeException('HTTP 500') }
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_OK }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == true
    }

    def "a cloud backup request with no answer is reported as unknown, not as a failure to retry"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> throw new SocketTimeoutException('Read timed out') }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.note.contains("hub_list_backups(scope='hub_cloud')")
        r.note.contains('Do not resend')
    }

    def "a cloud backup the hub fails on with HTTP 500 is an unknown outcome"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> throw new support.HubHttpException(500, 'Server Error', [message: 'upload broke']) }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.error.contains('HTTP 500') && r.error.contains('upload broke')
        r.note.contains("hub_list_backups(scope='hub_cloud')")
        !r.note.contains('Nothing was backed up')
    }

    def "a cloud backup the hub refuses with an HTTP 4xx is a plain failure with the hub's reason"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> throw new support.HubHttpException(403, 'Forbidden', [message: 'not allowed here']) }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        !r.containsKey('outcome')
        r.error == 'The hub refused the cloud backup: not allowed here'
        r.note == 'Nothing was backed up to the cloud.'
    }

    @spock.lang.Unroll
    def "cloud=true is refused before any hub call: #label"() {
        when:
        script.toolCreateHubBackup(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                 | args                                                                            | expected
        'without confirm'     | [cloud: true]                                                                   | 'pass confirm=true'
        'with full'           | [cloud: true, full: true, confirm: true]                                        | 'cloud runs on its own; send full'
        'with cloudDownload'  | [cloud: true, cloudDownload: [path: 'p', cloudBackupPassword: 'x'], confirm: true] | 'send cloudDownload'
        'with mock'           | [cloud: true, mock: true, confirm: true]                                        | 'send mock'
        'with scheduleOnly'   | [cloud: true, scheduleOnly: true, schedule: [hour: 3]]                          | 'send scheduleOnly, schedule'
        'with networkBackup'  | [cloud: true, networkBackup: [enabled: false], confirm: true]                   | 'send networkBackup'
        'with mockEpoch'      | [cloud: true, mockEpoch: 5, confirm: true]                                      | 'mockEpoch applies only with mock=true'
        'a non-boolean cloud' | [cloud: 'yes', confirm: true]                                                   | 'cloud must be true or false'
    }

    def "cloud=true accepts its other options as an explicit false"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_OK }

        expect:
        script.toolCreateHubBackup([cloud: true, full: false, mock: false, scheduleOnly: false, testNetworkBackup: false, confirm: true]).success == true
    }

    def "cloud=true reaches the hub through dispatch and a refused combination sends nothing"() {
        given:
        enableWrite()
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_OK }

        when:
        def ok = mcpDriver.callTool('hub_create_backup', [cloud: true, confirm: true])
        def refused = mcpDriver.callTool('hub_create_backup', [cloud: true, full: true, confirm: true])

        then:
        mcpDriver.parseInner(ok).success == true
        mcpDriver.parseInner(ok).parts.upload == true
        refused.result.isError == true
        refused.result.content[0].text.contains('cloud runs on its own')
        hubGet.calls.count { it.path == '/hub/cloud/triggerBackupWithStatus' } == 1
    }

    // ---------- hub_restore_backup hub-DB scopes ----------

    def "scope=hub_local restores by fileName (confirm-gated; warns about the reboot)"() {
        given:
        enableWrite()

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        r.success == true
        r.type == 'hub-db'
        r.location == 'hub_local'
        r.message.toLowerCase().contains('reboot')
    }

    // A full local backup never reaches the database restore: it is read off the hub, uploaded to
    // the full-restore endpoint, and restored with the fullRestore choices (issue #490).
    private Map stubFullRestore() {
        def seen = [:]
        script.metaClass.hubInternalBytes = { String method, String path, Map query = null, Map form = null, int t = 300 ->
            seen.download = [method: method, path: path, query: query]; [status: 200, bytes: ([0x1f, 0x8b, 8, 0] as byte[])]
        }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes ->
            seen.upload = [path: path, field: field, fileName: fileName, size: bytes.length]; [success: true]
        }
        hubGet.register('/hub2/restoreFullLocalBackup') { params -> seen.restoreQuery = params; '{"success":true}' }
        return seen
    }

    def "scope=hub_local routes a full local backup through the full-restore flow"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"7 MB"}]' }
        def seen = stubFullRestore()

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true,
                                              fullRestore: [restoreZigbee: true, restoreFiles: true]])

        then: 'downloaded, uploaded to the full endpoint, restored with the choices; never the database restore'
        r.success == true
        r.type == 'hub-full'
        seen.download.path == '/hub2/downloadLocalBackup'
        seen.download.query == [fileName: 'full_x.tar.gz']
        seen.upload.path == '/hub2/uploadFullLocalBackup'
        seen.upload.field == 'uploadFile'
        hubGet.calls.find { it.path == '/hub2/restoreFullLocalBackup' }.params.subMap(['restoreZb', 'restoreZw', 'restoreFiles', 'deleteExistingFiles', 'suppressZWaveFirmwareMismatchHubNewer']) ==
            [restoreZb: true, restoreZw: false, restoreFiles: true, deleteExistingFiles: false, suppressZWaveFirmwareMismatchHubNewer: false]
        !hubGet.calls.any { it.path == '/hub2/restoreLocalBackup' }
    }

    def "a full backup listed at 16 MB but larger on download points to the web UI"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"16 MB"}]' }
        def seen = stubFullRestore()
        script.metaClass.hubInternalBytes = { String method, String path, Map query = null, Map form = null, int t = 300 ->
            [status: 200, bytes: null, oversize: true, error: 'it is 16.3 MB, over the 16 MB in-app limit']
        }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == false
        r.error == 'The full backup was not read: it is 16.3 MB, over the 16 MB in-app limit.'
        r.note.contains('Hubitat web UI')
        seen.upload == null
    }

    @spock.lang.Unroll
    def "scope=hub_local full-backup check: #label"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { params ->
            if (listBody == null) throw new RuntimeException("list unreadable")
            listBody
        }
        stubFullRestore()

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: fileName, confirm: true])

        then:
        r.success == ok
        (r.type == 'hub-full') == full
        hubGet.calls.any { it.path == '/hub2/restoreLocalBackup' } == !full
        // A full backup with no listed size is refused before it is downloaded.
        hubGet.calls.any { it.path == '/hub2/restoreFullLocalBackup' } == (full && ok)

        where:
        label                                     | fileName      | listBody                                                     | full  | ok
        'the list marks it full (any name)'       | 'odd.lzf'     | '[{"name":"odd.lzf","fullBackup":true,"fileSize":"7 MB"}]'  | true  | true
        'the list wins over a .tar.gz name'       | 'db.tar.gz'   | '[{"name":"db.tar.gz","fullBackup":false}]'                  | false | true
        'list unreadable, .tar.gz name'           | 'x.tar.gz'    | null                                                         | true  | false
        'list unreadable, .lzf name'              | 'x.lzf'       | null                                                         | false | true
        'list readable without it, .tar.gz name'  | 'gone.tar.gz' | '[]'                                                         | true  | false
    }

    def "fullRestore on a database backup is refused before anything is sent"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'local-1.lzf', confirm: true, fullRestore: [restoreFiles: true]])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fullRestore applies only to a full backup')
        !hubGet.calls.any { it.path == '/hub2/restoreLocalBackup' }
    }

    def "an unknown fullRestore field and deleteExistingFiles without restoreFiles are refused before anything is sent"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"7 MB"}]' }
        def seen = stubFullRestore()

        when:
        script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true, fullRestore: opts])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(msg)
        seen.download == null

        where:
        opts                          | msg
        [restoreRadios: true]         | 'Unknown fullRestore field'
        [deleteExistingFiles: true]   | 'deleteExistingFiles applies only with restoreFiles'
    }

    @spock.lang.Unroll
    def "a Z-Wave mismatch from the full restore is reported with its remedy: #flag"() {
        given:
        enableWrite()
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"7 MB"}]' }
        stubFullRestore()
        hubGet.register('/hub2/restoreFullLocalBackup') { params -> body }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == false
        r.note.contains(remedy)

        where:
        flag                                 | body                                                                                  | remedy
        'zwaveFirmwareMismatchHubNewer'      | '{"success":false,"zwaveFirmwareMismatchHubNewer":true}'                              | 'allowZwaveFirmwareMismatch=true'
        'zwaveFirmwareMismatchBackupNewer'   | '{"success":false,"zwaveFirmwareMismatchBackupNewer":true}'                           | 'Update the hub'
        'zwaveStackMismatch'                 | '{"success":false,"zwaveStackMismatch":true,"backupZWaveStack":"js","activeZWaveStack":"legacy"}' | 'hub_set_zwave(zwaveJs'
    }

    @spock.lang.Unroll
    def "the full-backup route reaches a client through the gateway and flat dispatch (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"7 MB"}]' }
        stubFullRestore()

        when:
        def r = useGateways ?
            script.handleGateway('hub_manage_backup', 'hub_restore_backup', [scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true]) :
            script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == true
        r.type == 'hub-full'
        !hubGet.calls.any { it.path == '/hub2/restoreLocalBackup' }

        where:
        useGateways << [true, false]
    }

    def "scope=hub_local without confirm throws the destructive gate"() {
        given:
        settingsMap.enableWrite = true   // Write master on, but NO recent backup -> confirm gate fails

        when:
        script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'x.lzf'])

        then:
        thrown(IllegalArgumentException)
    }

    def "scope=hub_local without fileName throws"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'hub_local', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    def "scope=hub_cloud requires path"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'hub_cloud', cloudBackupPassword: 'pw', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    def "scope=hub_cloud without a password sends an empty one, and a refusal names the password"() {
        given:
        enableWrite()
        def q = [:]
        hubGet.register('/hub2/restoreCloudBackup') { params -> q.putAll(params ?: [:]); '{"success":false,"message":"Wrong password"}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true])

        then:
        q.restorePassword == ''
        r.success == false
        r.error == 'Wrong password'
        r.note.contains('cloudBackupPassword if the backup has one')
        r.note.startsWith('Nothing was restored')
        !r.containsKey('restoredParts')
        script._writeOutcome(r).outcome == 'failed'
    }

    @spock.lang.Unroll
    def "a failed #kind restore names the parts the hub reports as restored"() {
        given:
        enableWrite()
        def answer = { params -> '{"success":false,"message":"Restore failed","database":true,"zigbee":false,"zwave":false,"fileManager":true}' }
        hubGet.register('/hub2/restoreCloudBackup', answer)
        hubGet.register('/hub2/restoreFullLocalBackup', answer)
        script.metaClass._probeUrl = { String u, long cap -> [size: 4L] }
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true] }

        when:
        def r = script.toolRestoreItemBackup(args + [confirm: true])

        then:
        r.success == false
        r.error == 'Restore failed'
        r.restoredParts == ['database', 'File Manager files']
        script._writeOutcome(r).outcome == 'partial'
        r.note.contains('database, File Manager files')
        !r.note.contains('Nothing was restored')

        where:
        kind    | args
        'cloud' | [scope: 'hub_cloud', path: 'cloud/abc.lzf']
        'full'  | [scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz']
    }

    def "scope=hub_cloud with path + password succeeds (sends fileName + restorePassword)"() {
        given:
        enableWrite()
        def q = [:]
        hubGet.register('/hub2/restoreCloudBackup') { params -> q.putAll(params ?: [:]); '{"success":true}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', cloudBackupPassword: 'pw', confirm: true])

        then:
        r.success == true
        r.location == 'hub_cloud'
        q.fileName == 'cloud/abc.lzf'        // the cloud backup is identified by its path, sent as fileName
        q.restorePassword == 'pw'            // NOT "p"
    }

    def "an invalid restore scope throws"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'bogus', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    // ---------- hub_restore_backup scope=hub_uploaded (upload-from-URL) ----------

    def "scope=hub_uploaded fetches the URL, uploads it, then restores"() {
        given:
        enableWrite()
        // The fetch + multipart helpers do real HTTP I/O the harness can't exercise (and the path
        // is unverifiable live anyway); mock them and assert the ORCHESTRATION (fetch -> upload ->
        // restoreUploaded GET -> success).
        def calls = [:]
        script.metaClass._probeUrl = { String url, long cap -> [size: 26L] }
        script.metaClass._fetchBytesFromUrl = { String url, long cap -> calls.fetched = url; '-- H2 0.5/B -- BACKUPBYTES'.getBytes('UTF-8') }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes ->
            calls.uploaded = path; calls.bytes = bytes.length; return [success: true]
        }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'https://host/b.lzf', confirm: true])

        then:
        r.success == true
        r.location == 'hub_uploaded'
        calls.fetched == 'https://host/b.lzf'
        calls.uploaded == '/hub2/uploadBackup'
        calls.bytes == 26
    }

    def "scope=hub_uploaded requires backupUrl"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'hub_uploaded', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    def "scope=hub_uploaded rejects a non-http(s) backupUrl"() {
        given:
        enableWrite()

        when:
        script.toolRestoreItemBackup([scope: 'hub_uploaded', backupUrl: 'ftp://x/y.lzf', confirm: true])

        then:
        thrown(IllegalArgumentException)
    }

    // ---------- hub_delete_backup ----------

    def "delete local removes by fileName"() {
        given:
        enableWrite()

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        r.success == true
        r.scope == 'hub_local'
        !r.containsKey('note')
        hubGet.calls.find { it.path == '/hub2/deleteLocalBackup' }.params == [fileName: 'local-1.lzf']
    }

    def "delete cloud removes by path"() {
        given:
        enableWrite()

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true])

        then:
        r.success == true
        r.scope == 'hub_cloud'
        hubGet.calls.find { it.path == '/hub2/deleteCloudBackup' }.params == [path: 'cloud/abc.lzf']
        r.note.contains('can still show it')
    }

    def "delete without confirm is refused for the missing confirm, not for the backup gate"() {
        given:
        enableWrite()

        when:
        script.toolDeleteHubBackup([scope: 'hub_local', fileName: 'x'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('You must set confirm=true to use this tool')
        hubGet.calls.isEmpty()
    }

    @spock.lang.Unroll
    def "a #scope delete with #label is an unknown outcome"() {
        given:
        enableWrite()
        ['/hub2/deleteLocalBackup', '/hub2/deleteCloudBackup'].each { p -> hubGet.register(p) { params -> reply.call() } }

        when:
        def r = script.toolDeleteHubBackup([scope: scope, fileName: 'local-1.lzf', path: 'cloud/abc.lzf', confirm: true])

        then:
        r.success == false
        r.outcome == 'unknown'
        r.note.contains("hub_list_backups(scope='${scope}')")
        r.note.contains('about five minutes') == (scope == 'hub_cloud')
        !r.note.contains('Nothing was deleted')

        where:
        [scope, label, reply] << [['hub_local', 'hub_cloud'], [
            ['no answer', { throw new SocketTimeoutException('Read timed out') }],
            ['an HTTP 500', { throw new support.HubHttpException(500, 'Server Error') }],
            ['an empty body', { '' }],
            ['an HTML page', { '<html>login</html>' }]
        ]].combinations().collect { [it[0], it[1][0], it[1][1]] }
    }

    def "a cloud delete the hub refuses with an HTTP error says nothing was deleted"() {
        given:
        enableWrite()
        hubGet.register('/hub2/deleteCloudBackup') { params -> throw new support.HubHttpException(403, 'Forbidden') }

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true])

        then:
        r.success == false
        !r.containsKey('outcome')
        r.note == 'Nothing was deleted.'
    }

    def "a bare delete refusal stays a generic failure when the backup list is unreadable"() {
        given:
        enableWrite()
        hubGet.register('/hub2/deleteLocalBackup') { params -> '{"success":false}' }
        hubGet.register('/hub2/localBackups') { params -> throw new RuntimeException('list unreadable') }

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_local', fileName: 'gone.lzf', confirm: true])

        then: 'it does not claim the name is missing from a list it could not read'
        r.success == false
        r.error == 'hub reported failure'
        r.note.contains('Nothing was deleted')
    }

    @spock.lang.Unroll
    def "delete is refused before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolDeleteHubBackup(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(expected)
        hubGet.calls.isEmpty()

        where:
        label                              | args                                              | expected
        'a bad scope before a missing name' | [scope: 'bogus', confirm: true]                  | "scope must be 'hub_local' or 'hub_cloud'"
        'the old location values'          | [scope: 'local', fileName: 'x', confirm: true]    | "scope must be 'hub_local' or 'hub_cloud'"
        'hub_local without fileName'       | [scope: 'hub_local', confirm: true]               | 'scope=hub_local requires fileName'
        'hub_cloud without path'           | [scope: 'hub_cloud', fileName: 'x', confirm: true] | 'scope=hub_cloud requires path'
    }

    @spock.lang.Unroll
    def "deleting a #scope backup the hub does not list says it is not in the list"() {
        given:
        enableWrite()
        hubGet.register(endpoint) { params -> '{"success":false}' }

        when:
        def r = script.toolDeleteHubBackup([scope: scope, fileName: 'gone.lzf', path: 'cloud/gone', confirm: true])

        then:
        r.success == false
        r.error == expected
        r.note.contains('Nothing was deleted')

        where:
        scope       | endpoint                    | expected
        'hub_local' | '/hub2/deleteLocalBackup'   | "No backup 'gone.lzf' is in the hub's local backup list."
        'hub_cloud' | '/hub2/deleteCloudBackup'   | "No backup 'cloud/gone' is in the hub's cloud backup list."
    }

    def "a bare delete refusal for a listed backup stays a generic hub failure"() {
        given:
        enableWrite()
        hubGet.register('/hub2/deleteLocalBackup') { params -> '{"success":false}' }

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        r.success == false
        r.error == 'hub reported failure'
    }

    // ---------- failure envelopes (structured, no throw) ----------

    def "a failing hub-DB restore returns the structured error envelope (does NOT throw)"() {
        given:
        enableWrite()
        hubGet.register('/hub2/restoreLocalBackup') { params -> '{"success":false,"message":"relay down"}' }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'x.lzf', confirm: true])

        then:
        r.success == false
        r.error.contains('relay down')
        r.note != null
    }

    def "a failing hub-DB delete returns the structured error envelope"() {
        given:
        enableWrite()
        hubGet.register('/hub2/deleteLocalBackup') { params -> '{"success":false,"message":"not found"}' }

        when:
        def r = script.toolDeleteHubBackup([scope: 'hub_local', fileName: 'x.lzf', confirm: true])

        then:
        r.success == false
        r.error.contains('not found')
        r.note != null
    }

    def "a list with a failing hub-DB source surfaces hubBackupErrors + partial (never silently complete)"() {
        given:
        hubGet.register('/hub2/cloudBackups') { params -> throw new RuntimeException('cloud unreachable') }

        when:
        def r = script.toolListItemBackups([scope: 'hub'])

        then:
        r.hubLocalBackups != null            // the local store still returned
        r.hubBackupErrors.any { it.contains('cloud') }
        r.partial == true
    }

    def "scope=hub lists BOTH DB stores and omits the source section"() {
        when:
        def r = script.toolListItemBackups([scope: 'hub'])

        then:
        r.hubLocalBackups != null
        r.hubCloudBackups != null
        !r.containsKey('backups')
    }

    def "a schedule omitting hour/minute read-merges them from the current schedule"() {
        given:
        enableWrite()

        when:
        def r = script.toolCreateHubBackup([confirm: true, schedule: [localBackupFrequency: 2]])

        then:
        r.success == true
        r.scheduleUpdated == true
        posted.body.hour == 3                  // merged from /hub2/backup/json databaseCleanupTimeHour
        posted.body.minute == 0                // merged from databaseCleanupJobMinute
        posted.body.localBackupFrequency == 2  // caller override
        posted.body.cloudBackupFrequency == 0  // merged from current (cloud disabled)
    }

    def "cloudBackupFrequency=0 with no stored password posts an empty one"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> '{"localBackupFrequency":1,"cloudBackupFrequency":7,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"backupPassword":null}' }

        when:
        def r = script.toolCreateHubBackup([schedule: [cloudBackupFrequency: 0], scheduleOnly: true])

        then:
        r.success == true
        posted.body == [localBackupFrequency: 1, cloudBackupFrequency: 0, hour: 3, minute: 0, cloudBackupPassword: '']
    }

    @spock.lang.Unroll
    def "a schedule change sends the right cloud password: #label"() {
        given:
        hubGet.register('/hub2/backup/json') { params ->
            groovy.json.JsonOutput.toJson([localBackupFrequency: 1, cloudBackupFrequency: cloudNow, databaseCleanupTimeHour: 3, databaseCleanupJobMinute: 0, backupPassword: stored])
        }

        when:
        def r = script.toolCreateHubBackup([schedule: change, scheduleOnly: true])

        then:
        r.success == true
        posted.body.cloudBackupFrequency == cloudSent
        posted.body.cloudBackupPassword == sent
        !r.toString().contains('s3cret')

        where:
        label                                 | cloudNow | stored    | change                                                 || cloudSent | sent
        'cloud on, stored password kept'      | 7        | 's3cret'  | [hour: 4]                                              || 7         | 's3cret'
        'cloud off, stored password kept'     | 0        | 's3cret'  | [hour: 4]                                              || 0         | 's3cret'
        'a null one does not replace it'      | 7        | 's3cret'  | [hour: 4, cloudBackupPassword: null]                   || 7         | 's3cret'
        'turning cloud off, password kept'    | 7        | 's3cret'  | [cloudBackupFrequency: 0]                              || 0         | 's3cret'
        'turning cloud off, none set'         | 7        | null      | [cloudBackupFrequency: 0]                              || 0         | ''
        'turning cloud on with the stored one'| 0        | 's3cret'  | [cloudBackupFrequency: 7]                              || 7         | 's3cret'
        'turning cloud on with a new one'     | 0        | null      | [cloudBackupFrequency: 7, cloudBackupPassword: 'new']  || 7         | 'new'
        'none set, cloud stays on'            | 7        | null      | [hour: 4]                                              || 7         | ''
        'none set, turning cloud on'          | 0        | null      | [cloudBackupFrequency: 7]                              || 7         | ''
        'a new one replaces the stored one'   | 7        | 's3cret'  | [cloudBackupPassword: 'new']                           || 7         | 'new'
    }

    def "a create that never confirms returns success:false and does NOT stamp the destructive-confirm gate"() {
        given:
        settingsMap.enableWrite = true            // Write master on, but NO prior backup stamp
        stateMap.remove('lastBackupTimestamp')
        // The hub lists the new entry while it is still writing the file, so it is not proof yet.
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":true,"cloudBackupInProgress":false}' }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == false
        r.confirmed == false
        r.outcome == 'unknown'                    // it may still be running, so the write log must not say failed
        stateMap.lastBackupTimestamp == null      // the 24h gate is NOT satisfied by an unverified backup
        r.note.toLowerCase().contains('not')
        triggers.size() == 1
    }

    def "a backup the hub failed to write is not a success, although the hub reports no backup in progress"() {
        given: 'an idle status and a list that gains nothing, as when the hub cannot write the file'
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        backupLands = false

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == false
        r.confirmed == false
        r.error.contains('no finished new entry')
        stateMap.lastBackupTimestamp == null
    }

    def "a blank cloud password is refused before any hub call"() {
        when:
        script.toolCreateHubBackup([schedule: [hour: 4, cloudBackupPassword: ' '], scheduleOnly: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('cloudBackupPassword is blank')
        posted.isEmpty()
        hubGet.calls.isEmpty()
    }

    // -------- issue #361: list-based completion + mockEpoch lever --------

    @spock.lang.Unroll
    def "a create confirms via a NEW entry in the hub's backup list during a cloud upload (issue #361, backupInProgress=#local)"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        // Hub Protect upload in progress: statusJson never settles (the pre-#361 wedge). The hub's own page
        // counts a local backup as running only when backupInProgress is true without cloudBackupInProgress.
        hubGet.register('/hub/backup/statusJson') { params -> "{\"backupInProgress\":${local},\"cloudBackupInProgress\":true}".toString() }
        // First read = pre-trigger snapshot (old entry only); later reads show the new backup file
        int listReads = 0
        hubGet.register('/hub2/localBackups') { params ->
            listReads++
            listReads == 1 ? '[{"name":"old.lzf","createTimeOrig":"2026-06-01T00:00:00+0000"}]'
                           : '[{"name":"old.lzf","createTimeOrig":"2026-06-01T00:00:00+0000"},{"name":"new.lzf","createTimeOrig":"2026-06-02T00:00:00+0000"}]'
        }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == true
        r.confirmed == true
        stateMap.lastBackupTimestamp != null      // the 24h gate IS satisfied: the backup file exists

        where:
        local << [false, true]
    }

    def "a create with an unsettled cloud upload and NO new list entry stays unconfirmed and unstamped"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":false,"cloudBackupInProgress":true}' }
        backupLands = false

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == false
        r.confirmed == false
        stateMap.lastBackupTimestamp == null
        r.error.toLowerCase().contains('did not confirm')
    }

    def "a listed new backup is not confirmed while statusJson is unreadable"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        hubGet.register('/hub/backup/statusJson') { params -> '<html>login</html>' }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == false
        r.confirmed == false
        stateMap.lastBackupTimestamp == null
        r.error.contains('statusJson was unreadable')
    }

    // Virtual clock (mirrors ToolPollComparatorStableSpec): pauseExecution advances the clock by
    // advanceMs (more than the requested pause = simulated slow rounds); now() reads it via the
    // base mock's NOW_OVERRIDE holder, which HarnessSpec.setup() resets.
    private List installVirtualClock(long start, long advanceMs) {
        def clock = [start]
        script.metaClass.pauseExecution = { long ms -> clock[0] = clock[0] + advanceMs }
        NOW_OVERRIDE.set({ clock[0] })
        return clock
    }

    @spock.lang.IgnoreIf({ System.getProperty('harnessStrictMetaClass') == 'true' })  // virtual clock needs the pauseExecution metaClass override + NOW_OVERRIDE, which the strict-metaClass groovy2x lane disallows; full coverage runs in the primary test lanes
    def "the confirm loop is wall-clock capped: slow rounds exit early instead of grinding all 20 iterations"() {
        given: 'a virtual clock where each round costs 30s (slow status/list reads on a loaded hub)'
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        installVirtualClock(1234567890000L, 30000L)
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":true,"cloudBackupInProgress":false}' }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then: 'the ~57s cap ends the loop on round 2 -- not the 20-iteration count'
        r.success == false
        r.confirmed == false
        stateMap.lastBackupTimestamp == null
        r.error.contains('did not confirm')
        hubGet.calls.count { it.path == '/hub/backup/statusJson' } == 2
    }

    @spock.lang.Unroll
    def "a create whose PRE-trigger list read failed only confirms on an entry newer than the trigger window (#label)"() {
        given: 'preEpoch is null (unreadable pre-trigger list), so only a fresh-looking entry may confirm'
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        hubGet.register('/hub/backup/statusJson') { params -> '{"backupInProgress":false,"cloudBackupInProgress":true}' }
        int listReads = 0
        hubGet.register('/hub2/localBackups') { params ->
            listReads++
            // fixed harness now() = 1234567890000 (2009-02-13T23:31:30Z); the window is confirmT0-60s
            listReads == 1 ? '<html>login</html>'
                           : """[{"name":"new.lzf","createTimeOrig":"${listedAt}"}]""".toString()
        }

        when:
        def r = script.toolCreateHubBackup([confirm: true])

        then:
        r.success == confirms
        r.confirmed == confirms
        (stateMap.lastBackupTimestamp != null) == confirms

        where:
        label          | listedAt                   || confirms
        '30 s old'     | '2009-02-13T23:31:00+0000' || true
        'an hour old'  | '2009-02-13T22:31:00+0000' || false
    }

    def "mock=true with mockEpoch stamps the given epoch (developer-mode test lever)"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableDeveloperMode = true

        when:
        def r = script.toolCreateHubBackup([confirm: true, mock: true, mockEpoch: 1234000000000L])

        then:
        r.success == true
        r.mocked == true
        r.backupTimestampEpoch == 1234000000000L
        stateMap.lastBackupTimestamp == 1234000000000L
    }

    // ---------- dispatch envelopes ----------

    def "hub_delete_backup via dispatch returns the success envelope"() {
        given:
        enableWrite()

        when:
        def resp = mcpDriver.callTool('hub_delete_backup', [scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        mcpDriver.parseInner(resp).success == true
    }

    def "hub_create_backup via dispatch returns the success envelope"() {
        given:
        enableWrite()

        when:
        def resp = mcpDriver.callTool('hub_create_backup', [confirm: true])

        then:
        mcpDriver.parseInner(resp).success == true
    }

    def "hub_delete_backup via dispatch refuses the removed location argument by name"() {
        given:
        enableWrite()

        when:
        def resp = mcpDriver.callTool('hub_delete_backup', [location: 'local', fileName: 'local-1.lzf', confirm: true])

        then:
        resp.error == null
        resp.result?.isError == true
        resp.result.content[0].text.contains('location')
        !hubGet.calls.any { it.path == '/hub2/deleteLocalBackup' }
    }

    def "scheduleOnly without a schedule object falls through to a normal create (scheduleOnly is a no-op)"() {
        given:
        enableWrite()

        when:
        def r = script.toolCreateHubBackup([confirm: true, scheduleOnly: true])

        then:
        r.success == true
        r.scheduleUpdated == false
    }

    // ---------- through the hub_manage_backup gateway (not just flat dispatch) ----------
    // The full-e2e break was a backup tool reached via the wrong gateway; flat-dispatch tests can't
    // catch gateway-membership drift, so route the backup tools THROUGH hub_manage_backup here too.

    def "the hub_manage_backup gateway catalog lists every backup sub-tool (membership)"() {
        when:
        def cat = script.handleGateway('hub_manage_backup', null, null)

        then:
        cat.tools*.name.containsAll(['hub_list_backups', 'hub_get_backup', 'hub_restore_backup', 'hub_delete_backup'])
    }

    def "hub_restore_backup routes THROUGH the hub_manage_backup gateway"() {
        given:
        enableWrite()

        when:
        def r = script.handleGateway('hub_manage_backup', 'hub_restore_backup', [scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        r.success == true
        r.location == 'hub_local'
    }

    def "hub_delete_backup takes its best-practice key from the backup guide section"() {
        expect:
        script._guideSectionForTool('hub_delete_backup') == 'backup'
    }

    def "hub_delete_backup routes THROUGH the hub_manage_backup gateway"() {
        given:
        enableWrite()

        when:
        def r = script.handleGateway('hub_manage_backup', 'hub_delete_backup', [scope: 'hub_local', fileName: 'local-1.lzf', confirm: true])

        then:
        r.success == true
    }
}
