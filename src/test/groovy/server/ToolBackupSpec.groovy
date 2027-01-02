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
 * recorded, not matched). POSTs go through a hubInternalPostJson override: `posts` records them and
 * `postReplies` holds the answers, as a live 2.5.3.161 hub gives them.
 * The upload path's httpGet/httpPost are overridden on the metaClass (no real I/O). enableWrite()
 * + lastBackupTimestamp satisfies the destructive-confirm gate (24h backup).
 */
class ToolBackupSpec extends ToolSpecBase {

    private Map posted
    private List posts
    private List sessionGets = []
    private Map postReplies

    def setupSpec() {
        appExecutor.toDateTime(_ as String) >> { String value -> hubToDateTime(value) }
    }

    def setup() {
        posted = [:]
        posts = []
        postReplies = [
            '/hub2/createLocalBackup': { [success: true, message: null] },
            '/hub2/prepareCloudRestore': { PREPARED },
            '/hub2/discardPreparedCloudRestore': { [success: true, message: null] },
        ]
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"local-1.lzf","createTime":"2026-06-01","createTimeOrig":"2026-06-01T00:00:00+0000","fileSize":"1 MB"}]' }
        hubGet.register('/hub2/cloudBackups') { params -> '{"backups":[{"path":"cloud/abc.lzf","createTime":"2026-06-02","fileSize":"24 MB","hubVersion":"2.5.0","hubName":"CrameHub"}]}' }
        ['/hub2/restoreLocalBackup', '/hub2/restoreCloudBackup', '/hub2/restoreUploadedBackup',
         '/hub2/deleteLocalBackup', '/hub2/deleteCloudBackup'].each { p ->
            hubGet.register(p) { params -> '{"success":true}' }
        }
        // current schedule (read-merge source); cloud off, no stored password
        hubGet.register('/hub2/backup/json') { params -> '{"localBackupFrequency":1,"cloudBackupFrequency":0,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"backupPassword":null}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false, Map q = null ->
            posts << [path: path, body: body, timeout: t, query: q]
            if (body != null) { posted.path = path; posted.body = new JsonSlurper().parseText(body) }
            return postReplies.containsKey(path) ? postReplies[path].call() : [success: true]
        }
        // The hub opens a session for a POST sent without one and keeps the prepared restore in it.
        script.metaClass.hubInternalPostInSession = { String path, Map q, String session = null, int t = 30 ->
            posts << [path: path, query: q, session: session, timeout: t]
            def answer = postReplies[path].call()
            return [status: 200, data: answer instanceof Map ? groovy.json.JsonOutput.toJson(answer) : answer] + (session ? [:] : [setCookie: 'HUBSESSION=prep-1'])
        }
        script.metaClass.hubInternalGetInSession = { String path, Map q, String session, int t = 30 ->
            sessionGets << [path: path, session: session]
            return hubGet.call(path, q)
        }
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

    def "the cloud list passes on what the hub says about each backup, except the owner's email address"() {
        given: 'the list holds every hub on the account'
        def entry = [path: 'a/uid-1_x', createTime: '2026-06-02', createTimeOrig: '2026-06-02T00:00:00+0000', hubVersion: '2.5.3.161', hubName: 'Home', hubUID: 'uid-1',
                     hasZigbee: false, hasZWave: true, hasFiles: true, thisHub: true]
        def other = [path: 'a/uid-2_x', hubName: 'Home', hubUID: 'uid-2', thisHub: false]
        hubGet.register('/hub2/cloudBackups') { params ->
            groovy.json.JsonOutput.toJson([backups: [entry + [fileSize: '24 MB', account: 'owner@example.com'], other + [fileSize: '2 MB']]])
        }

        when:
        def r = script.toolListItemBackups([scope: 'hub_cloud'])

        then:
        r.hubCloudBackups == [entry + [size: '24 MB'], other + [size: '2 MB']]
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
        posts.every { it.path == '/hub2/updateBackupSchedule' }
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
        postReplies['/hub2/updateBackupSchedule'] = reply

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
        posts.every { it.path == '/hub2/updateBackupSchedule' }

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

    // Both captured on a C-7.
    static final String CLOUD_OK = '{"status":true,"zigbee":true,"database":true,"zwave":true,"fileManager":true,"upload":true,"degraded":false,"message":"Cloud backup successful"}'
    // Refused while a local backup ran: the part flags are left over from the cloud backup before it.
    static final String CLOUD_FAIL = '{"status":false,"zigbee":true,"database":true,"zwave":true,"fileManager":true,"upload":true,"degraded":false,"message":"We couldn\'t create your backup. Please try again. If it fails again, contact Hubitat Support."}'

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
        r.message == 'Cloud backup successful'
        r.parts == [database: true, zigbee: true, zwave: true, fileManager: true, upload: true]
        !r.containsKey('degraded')
        hubGet.calls.find { it.path == '/hub/cloud/triggerBackupWithStatus' }.params == [migration: false]
        stateMap.lastBackupTimestamp == null
        posts.isEmpty()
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

    def "a failed cloud backup returns the hub's message and the one it stored, and passes on no part flags"() {
        given: 'flags that all read done, left over from the backup before'
        hubGet.register('/hub2/backup/json') { params -> '{"hasCloudBackupEntitlements":true,"backupPassword":"s3cret","lastCloudBackupMessage":"Cloud is unreachable, skipping cloud backup"}' }
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_FAIL }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error.startsWith("We couldn't create your backup")
        r.note.contains("hub_list_backups(scope='hub_cloud')")
        r.lastCloudBackupMessage == 'Cloud is unreachable, skipping cloud backup'
        !r.toString().contains('s3cret')
        !r.containsKey('hasCloudBackupEntitlements')
        !r.containsKey('parts')
        !r.containsKey('partial')
        script._writeOutcome(r).outcome == 'failed'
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

    def "a failed cloud backup without a message says only that the hub reported no success"() {
        given:
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> '{"status":false,"database":true,"zigbee":false,"upload":false}' }
        def warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warnings << message }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error == 'The hub did not report success.'
        warnings == ['cloud backup failed: The hub did not report success.']
    }

    def "cloud=true on a hub without the cloud backup subscription returns the hub's own refusal"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> '{"hasCloudBackupEntitlements":false}' }
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> '{"status":false,"message":"Cloud backup is not available on this hub."}' }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error == 'Cloud backup is not available on this hub.'
        r.hasCloudBackupEntitlements == false
        r.note.contains('no cloud backup subscription')
    }

    def "a failed cloud backup keeps the hub's message when the stored one cannot be read"() {
        given:
        hubGet.register('/hub2/backup/json') { params -> throw new RuntimeException('HTTP 500') }
        hubGet.register('/hub/cloud/triggerBackupWithStatus') { params -> CLOUD_FAIL }

        when:
        def r = script.toolCreateHubBackup([cloud: true, confirm: true])

        then:
        r.success == false
        r.error.startsWith("We couldn't create your backup")
        !r.containsKey('lastCloudBackupMessage')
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

    // Live 2.5.3.161 answers.
    private static final Map FULL_HELD = [type: 'fullLocal', hubUID: 'uid-1', hubVersion: 'C-8', platformVersion: '2.5.3.161', createTime: 't', createTimeOrig: 't', hasZWave: true,
                                          zWaveBackupFormat: 'zwave-js-v1', hasZigbee: true, hasThreadSettings: false, hasFiles: true, fileManagerStatus: 'included', fileManagerDegraded: false,
                                          fileManagerExcludedCount: 0, zWaveDetails: [hasZWave: true, zWaveBackupFormat: 'zwave-js-v1', sameHub: true, activeZWaveFormat: 'zwave-js-v1']]
    private static final Map PREPARED = [success: true, message: null, restoreToken: 'tok-1', zWaveDetails: [hasZWave: true, zWaveBackupFormat: 'zwave-js-v1', sameHub: true, activeZWaveFormat: 'zwave-js-v1'],
                                         fileManagerDetails: [hasFiles: true, fileManagerStatus: 'included', fileManagerDegraded: false, fileManagerExcludedCount: 0], passwordProtected: false]
    private static final String RESTORED = '{"success":true,"message":null,"download":true,"zwaveFirmwareMismatchBackupNewer":false,"zwaveFirmwareMismatchHubNewer":false,"zwaveStackMismatch":false,"database":true,"zigbee":true,"zwave":true,"fileManager":true}'

    // A hub with one full local backup, full_x.tar.gz, holding `held`.
    private void stubFullRestore(Map held = FULL_HELD, String answer = RESTORED) {
        enableWrite()
        hubGet.register('/hub2/localBackups') { params -> '[{"name":"full_x.tar.gz","fullBackup":true,"fileSize":"20 MB"}]' }
        hubGet.register('/hub2/inspectSavedFullLocalBackup') { params ->
            params.fileName == 'full_x.tar.gz' ? groovy.json.JsonOutput.toJson([success: true, message: null, backup: held + [localBackupName: params.fileName]]) :
                                                 '{"success":false,"message":"The selected full local backup is no longer available."}'
        }
        hubGet.register('/hub2/restoreFullLocalBackup') { params -> answer }
    }

    private Map restoreQuery(String path) { hubGet.calls.find { it.path == path }?.params }

    def "scope=hub_local restores a full backup from the hub's own storage, whatever its size"() {
        given: 'a 20 MB backup, over the in-app limit'
        stubFullRestore()

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true,
                                              fullRestore: [restoreZigbee: true, restoreFiles: true]])

        then: 'checked, then restored by name; no download, upload or database restore'
        r.success == true
        r.type == 'hub-full'
        r.location == 'hub_local'
        r.hubAnswer == new JsonSlurper().parseText(RESTORED)
        r.backup == FULL_HELD + [localBackupName: 'full_x.tar.gz']
        !r.containsKey('restored')
        restoreQuery('/hub2/inspectSavedFullLocalBackup') == [fileName: 'full_x.tar.gz']
        restoreQuery('/hub2/restoreFullLocalBackup').findAll { it.key != 't' } ==
            [fileName: 'full_x.tar.gz', restoreZb: true, restoreZw: false, restoreFiles: true, deleteExistingFiles: false, suppressZWaveFirmwareMismatchHubNewer: false]
        hubGet.calls*.path == ['/hub2/localBackups', '/hub2/inspectSavedFullLocalBackup', '/hub2/restoreFullLocalBackup']
    }

    @spock.lang.Unroll
    def "a full local backup the hub cannot check is not restored: #label"() {
        given:
        stubFullRestore()
        if (!listed) hubGet.register('/hub2/localBackups') { params -> '[]' }
        hubGet.register('/hub2/inspectSavedFullLocalBackup') { params -> answer.call() }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == false
        r.error == error
        r.note == "Nothing was restored. ${advice}"
        !hubGet.calls.any { it.path == '/hub2/restoreFullLocalBackup' }

        where:
        label            | listed | answer                                                                                                    | error                                                     | advice
        "the hub's no"   | false  | { '{"success":false,"message":"The selected full local backup is no longer available."}' }               | 'The selected full local backup is no longer available.' | "The hub's list does not show this backup: see hub_list_backups(scope='hub_local')."
        'it is busy'     | true   | { '{"success":false,"message":"Backup or restore is already in progress."}' }                            | 'Backup or restore is already in progress.'              | "Retry once the cause in the hub's message is gone."
        'no answer'      | true   | { throw new SocketTimeoutException('Read timed out') }                                                    | 'Read timed out'                                          | 'The hub may still be reading the backup: wait a few minutes before retrying.'
        'an HTTP error'  | true   | { throw new support.HubHttpException(500, 'Server Error', [message: 'archive unreadable']) }             | 'archive unreadable'                                      | "Retry once the cause in the hub's message is gone."
        'an HTML page'   | true   | { '<html>login</html>' }                                                                                  | 'The hub did not check the saved backup.'                 | "Retry once the cause in the hub's message is gone."
    }

    // The hub replaces the database before it finds a part missing, so these never reach a restore.
    @spock.lang.Unroll
    def "a part the #source backup does not hold is refused before the restore: #option"() {
        given:
        boolean has = held
        def zwave = [zWaveDetails: [hasZWave: has, zWaveBackupFormat: has ? 'zwave-js-v1' : null, sameHub: true, activeZWaveFormat: 'zwave-js-v1']]
        hubGet.register('/hub2/cloudBackups') { params -> groovy.json.JsonOutput.toJson([backups: [[path: 'cloud/abc.lzf', hasZigbee: has]]]) }
        def full = FULL_HELD + [hasZigbee: has, hasFiles: has] + zwave
        stubFullRestore(full)
        postReplies['/hub2/prepareCloudRestore'] = { PREPARED + zwave + [fileManagerDetails: [hasFiles: has]] }
        script.metaClass._probeUrl = { String u, long cap -> [size: 4L] }
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true, message: null, backup: full] }
        hubGet.register('/hub2/restoreCloudBackup') { params -> RESTORED }

        when:
        def r = script.toolRestoreItemBackup(args + [confirm: true, fullRestore: [(option): true]])

        then:
        r.success == held
        held || r.error == "The hub does not report this backup as holding: ${part}."
        held || r.note == 'Nothing was restored. Retry without the option the error names.'
        hubGet.calls.any { it.path == endpoint } == held

        where:
        [[source, args, endpoint], [option, part], held] << [
            [['saved', [scope: 'hub_local', fileName: 'full_x.tar.gz'], '/hub2/restoreFullLocalBackup'],
             ['uploaded', [scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz'], '/hub2/restoreFullLocalBackup'],
             ['cloud', [scope: 'hub_cloud', path: 'cloud/abc.lzf'], '/hub2/restoreCloudBackup']],
            [['restoreZigbee', 'Zigbee data (restoreZigbee)'], ['restoreZwave', 'Z-Wave data (restoreZwave)'], ['restoreFiles', 'File Manager files (restoreFiles)']],
            [true, false]
        ].combinations()
    }

    // The hub leaves such Z-Wave data out and still answers success, so only the check can tell.
    @spock.lang.Unroll
    def "Z-Wave data this hub's page would leave out is refused before a #source restore: #label"() {
        given:
        def zwave = [zWaveDetails: [hasZWave: true, zWaveBackupFormat: had, sameHub: same, activeZWaveFormat: runs]]
        stubFullRestore(FULL_HELD + zwave)
        postReplies['/hub2/prepareCloudRestore'] = { PREPARED + zwave }
        hubGet.register('/hub2/restoreCloudBackup') { params -> RESTORED }

        when:
        def r = script.toolRestoreItemBackup(args + [confirm: true, fullRestore: [restoreZwave: true]])

        then:
        r.success == (reason == null)
        reason == null || (r.error.contains(reason) && r.error.contains("backup: ${had}, this hub: ${runs}") && r.note.startsWith('Nothing was restored.'))
        hubGet.calls.any { it.path == endpoint } == (reason == null)

        where:
        source  | label                            | had             | same  | runs            || reason
        'saved' | 'Z-Wave JS on another hub'       | 'zwave-js-v1'   | false | 'zwave-js-v1'   || null
        'saved' | "another hub's, on ZIP Gateway"  | 'zwave-js-v1'   | false | 'zipgateway-v1' || 'from another hub'
        'saved' | "another hub's, both on ZIP"     | 'zipgateway-v1' | false | 'zipgateway-v1' || 'from another hub'
        'saved' | 'a different format'             | 'zipgateway-v1' | true  | 'zwave-js-v1'   || 'different Z-Wave software'
        'saved' | 'an unnamed format'              | null            | true  | 'zwave-js-v1'   || 'does not name both'
        'saved' | 'legacy data'                    | 'serialapi-v1'  | true  | 'serialapi-v1'  || 'legacy Z-Wave data'
        'cloud' | 'legacy data'                    | 'serialapi-v1'  | true  | 'serialapi-v1'  || null
        'cloud' | 'a different format'             | 'zwave-js-v1'   | true  | 'zipgateway-v1' || 'different Z-Wave software'

        args = source == 'cloud' ? [scope: 'hub_cloud', path: 'cloud/abc.lzf'] : [scope: 'hub_local', fileName: 'full_x.tar.gz']
        endpoint = source == 'cloud' ? '/hub2/restoreCloudBackup' : '/hub2/restoreFullLocalBackup'
    }

    @spock.lang.Unroll
    def "files the hub left out of the #source backup are counted, and never traded for a delete: #label"() {
        given:
        def files = [hasFiles: true, fileManagerStatus: 'included', fileManagerDegraded: left > 0, fileManagerExcludedCount: left]
        stubFullRestore(FULL_HELD + files)
        postReplies['/hub2/prepareCloudRestore'] = { PREPARED + [fileManagerDetails: files] }
        script.metaClass._probeUrl = { String u, long cap -> [size: 4L] }
        script.metaClass._fetchBytesFromUrl = { String u, long cap -> ([0x1f, 0x8b, 8, 0] as byte[]) }
        script.metaClass._postMultipartBackup = { String path, String field, String fileName, byte[] bytes -> [success: true, message: null, backup: FULL_HELD + files] }
        hubGet.register('/hub2/restoreCloudBackup') { params -> RESTORED }

        when:
        def r = script.toolRestoreItemBackup(args + [confirm: true, fullRestore: options])

        then:
        r.success == (error == null)
        r.error == error
        r.filesNotInBackup == counted
        hubGet.calls.any { it.path == endpoint } == (error == null)

        where:
        [[source, args, endpoint], [label, left, options, counted, error]] << [
            [['saved', [scope: 'hub_local', fileName: 'full_x.tar.gz'], '/hub2/restoreFullLocalBackup'],
             ['uploaded', [scope: 'hub_uploaded', backupUrl: 'https://h/x/full.tar.gz'], '/hub2/restoreFullLocalBackup'],
             ['cloud', [scope: 'hub_cloud', path: 'cloud/abc.lzf'], '/hub2/restoreCloudBackup']],
            [['files only', 3, [restoreFiles: true], 3, null],
             ['files not asked for', 3, [:], null, null],
             ['delete first', 3, [restoreFiles: true, deleteExistingFiles: true], null,
              'The hub left 3 File Manager file(s) out of this backup, so deleteExistingFiles could delete files it cannot bring back.'],
             ['delete first, none left out', 0, [restoreFiles: true, deleteExistingFiles: true], null, null]]
        ].combinations()
    }

    def "a full backup lacking a part that was not asked for is restored"() {
        given:
        stubFullRestore(FULL_HELD + [hasZigbee: false, hasFiles: false, zWaveDetails: [hasZWave: false]])

        expect:
        script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true]).success == true
    }

    @spock.lang.Unroll
    def "scope=hub_local full-backup check: #label"() {
        given:
        stubFullRestore()
        hubGet.register('/hub2/localBackups') { params ->
            if (listBody == null) throw new RuntimeException("list unreadable")
            listBody
        }
        hubGet.register('/hub2/inspectSavedFullLocalBackup') { params -> groovy.json.JsonOutput.toJson([success: true, message: null, backup: FULL_HELD]) }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: fileName, confirm: true])

        then:
        r.success == true
        r.type == (full ? 'hub-full' : 'hub-db')
        hubGet.calls.any { it.path == '/hub2/restoreLocalBackup' } == !full
        hubGet.calls.any { it.path == '/hub2/restoreFullLocalBackup' } == full

        where:
        label                                     | fileName      | listBody                                                     | full
        'the list marks it full (any name)'       | 'odd.lzf'     | '[{"name":"odd.lzf","fullBackup":true,"fileSize":"7 MB"}]'  | true
        'the list wins over a .tar.gz name'       | 'db.tar.gz'   | '[{"name":"db.tar.gz","fullBackup":false}]'                  | false
        'list unreadable, .tar.gz name'           | 'x.tar.gz'    | null                                                         | true
        'list unreadable, .lzf name'              | 'x.lzf'       | null                                                         | false
        'list readable without it, .tar.gz name'  | 'gone.tar.gz' | '[]'                                                         | true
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
        stubFullRestore()

        when:
        script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true, fullRestore: opts])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(msg)
        !hubGet.calls.any { it.path in ['/hub2/inspectSavedFullLocalBackup', '/hub2/restoreFullLocalBackup'] }

        where:
        opts                          | msg
        [restoreRadios: true]         | 'Unknown fullRestore field'
        [deleteExistingFiles: true]   | 'deleteExistingFiles applies only with restoreFiles'
    }

    @spock.lang.Unroll
    def "a Z-Wave mismatch from the full restore is reported with its remedy: #flag"() {
        given:
        stubFullRestore(FULL_HELD, body)

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_local', fileName: 'full_x.tar.gz', confirm: true])

        then:
        r.success == false
        r.note.startsWith('Nothing was restored.')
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
        settingsMap.useGateways = useGateways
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

    def "scope=hub_cloud prepares the backup, then restores it with the hub's token and the fullRestore choices"() {
        given:
        enableWrite()
        def entry = [path: 'cloud/abc.lzf', hasZigbee: true, thisHub: true]
        hubGet.register('/hub2/cloudBackups') { params -> groovy.json.JsonOutput.toJson([backups: [entry + [account: 'owner@example.com']]]) }
        hubGet.register('/hub2/restoreCloudBackup') { params -> RESTORED }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true, fullRestore: opts])

        then:
        r.success == true
        r.type == 'hub-db'
        r.location == 'hub_cloud'
        r.hubAnswer == new JsonSlurper().parseText(RESTORED)
        r.backup == PREPARED.findAll { it.key != 'restoreToken' }
        r.listedBackup == entry
        !r.toString().contains('tok-1')

        and: 'the hub downloads the whole backup to prepare it, and keeps it for the session that asked'
        posts == [[path: '/hub2/prepareCloudRestore', query: [fileName: 'cloud/abc.lzf'], session: null, timeout: 300]]
        sessionGets == [[path: '/hub2/restoreCloudBackup', session: 'HUBSESSION=prep-1']]
        restoreQuery('/hub2/restoreCloudBackup').findAll { it.key != 't' } ==
            [fileName: 'cloud/abc.lzf', restorePassword: '', restoreToken: 'tok-1', restoreZb: opts != null, restoreZw: opts != null, restoreFiles: opts != null,
             deleteExistingFiles: opts != null, suppressZWaveFirmwareMismatchHubNewer: opts != null]

        where:
        opts << [null, [restoreZigbee: true, restoreZwave: true, restoreFiles: true, deleteExistingFiles: true, allowZwaveFirmwareMismatch: true]]
    }

    @spock.lang.Unroll
    def "the cloud password is sent only for a protected backup (protected=#locked, given=#given)"() {
        given:
        enableWrite()
        postReplies['/hub2/prepareCloudRestore'] = { PREPARED + [passwordProtected: locked] }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true] + (given ? [cloudBackupPassword: given] : [:]))

        then: 'a protected backup without a password is refused, and its prepared restore dropped'
        r.success == (sent != null)
        restoreQuery('/hub2/restoreCloudBackup')?.restorePassword == sent
        posts.findAll { it.path == '/hub2/discardPreparedCloudRestore' }*.subMap(['query', 'session']) ==
            (sent == null ? [[query: [restoreToken: 'tok-1'], session: 'HUBSESSION=prep-1']] : [])
        !r.toString().contains('tok-1')
        sent != null || (r.error == 'This cloud backup is password-protected.' && r.note == 'Nothing was restored. Retry with cloudBackupPassword.')

        where:
        locked | given || sent
        true   | 'pw'  || 'pw'
        true   | null  || null
        false  | 'pw'  || ''
    }

    @spock.lang.Unroll
    def "a cloud backup the hub cannot prepare is not restored: #label"() {
        given:
        enableWrite()
        postReplies['/hub2/prepareCloudRestore'] = reply

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: path, confirm: true])

        then:
        r.success == false
        r.error == error
        r.note == "Nothing was restored. ${advice}"
        script._writeOutcome(r).outcome == 'failed'
        posts*.path == ['/hub2/prepareCloudRestore']
        !hubGet.calls.any { it.path == '/hub2/restoreCloudBackup' }

        where:
        label             | path            | reply                                                                                       | error                                                         | advice
        'an unknown path' | 'cloud/nope'    | { [success: false, message: 'Could not determine the size of the selected cloud backup.'] } | 'Could not determine the size of the selected cloud backup.' | "The hub's list does not show this backup: see hub_list_backups(scope='hub_cloud')."
        'a slow download' | 'cloud/abc.lzf' | { throw new SocketTimeoutException('Read timed out') }                                      | 'Read timed out'                                              | 'The hub may still be reading the backup: wait a few minutes before retrying.'
        'a busy hub'      | 'cloud/abc.lzf' | { [success: false, message: 'Backup or restore is already in progress.'] }                  | 'Backup or restore is already in progress.'                   | "Retry once the cause in the hub's message is gone."
        'no entitlement'  | 'cloud/abc.lzf' | { [success: false, message: 'This hub does not have cloud restore entitlements.'] }         | 'This hub does not have cloud restore entitlements.'          | "Retry once the cause in the hub's message is gone."
        'an HTTP error'   | 'cloud/abc.lzf' | { throw new support.HubHttpException(500, 'Server Error', [message: 'cloud down']) }        | 'cloud down'                                                  | "Retry once the cause in the hub's message is gone."
        'no token'        | 'cloud/abc.lzf' | { [success: true, message: null, passwordProtected: false] }                                | 'The hub did not check the cloud backup.'                     | "Retry once the cause in the hub's message is gone."
        'an empty answer' | 'cloud/abc.lzf' | { null }                                                                                    | 'The hub did not check the cloud backup.'                     | "Retry once the cause in the hub's message is gone."
    }

    def "a prepared cloud restore the hub will not drop does not hide why it was refused"() {
        given:
        enableWrite()
        postReplies['/hub2/prepareCloudRestore'] = { PREPARED + [passwordProtected: true] }
        postReplies['/hub2/discardPreparedCloudRestore'] = { throw new SocketTimeoutException('Read timed out') }
        def warnings = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'warn') warnings << message }

        when:
        def r = script.toolRestoreItemBackup([scope: 'hub_cloud', path: 'cloud/abc.lzf', confirm: true])

        then:
        r.error == 'This cloud backup is password-protected.'
        warnings == ['prepared cloud restore not discarded: Read timed out']
    }

    @spock.lang.Unroll
    def "a failed #kind restore gives the hub's message and none of its part flags"() {
        given: 'the database was replaced although success is false; the flags can also be left over from an earlier restore'
        stubFullRestore()
        String message = 'The hub database was restored and the hub will reboot. Missing Zigbee backup property: zb.channel'
        def answer = { params -> groovy.json.JsonOutput.toJson([success: false, message: message, database: true, zigbee: false, zwave: true, fileManager: true]) }
        hubGet.register('/hub2/restoreCloudBackup', answer)
        hubGet.register('/hub2/restoreFullLocalBackup', answer)

        when:
        def r = script.toolRestoreItemBackup(args + [confirm: true])

        then:
        r.success == false
        r.error == message
        r.keySet() == ['success', 'type', 'location', 'error', 'note'] as Set
        r.note.contains('check the hub before retrying')
        !r.note.contains('Nothing was restored')

        where:
        kind    | args
        'cloud' | [scope: 'hub_cloud', path: 'cloud/abc.lzf']
        'full'  | [scope: 'hub_local', fileName: 'full_x.tar.gz']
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

    @spock.lang.Unroll
    def "a list with a failing hub-DB source surfaces hubBackupErrors + partial: #label"() {
        given:
        hubGet.register(path) { params -> answer.call() }

        when:
        def r = script.toolListItemBackups([scope: 'hub'])

        then: 'the other store is still listed, and the failed one is not shown as empty'
        r.hubBackupErrors == [error]
        r.partial == true
        r.hubLocalBackups?.size() == (error.startsWith('local') ? null : 1)
        r.hubCloudBackups?.size() == (error.startsWith('cloud') ? null : 1)

        where:
        label                       | path                 | answer                                                                                   | error
        'the cloud read throws'     | '/hub2/cloudBackups' | { throw new support.HubHttpException(500, 'Server Error', [message: 'cloud down']) }     | 'cloud: cloud down'
        'the cloud answers a reason' | '/hub2/cloudBackups' | { '{"message":"Cloud is unreachable.","backups":[]}' }                                 | 'cloud: Cloud is unreachable.'
        'no cloud list'             | '/hub2/cloudBackups' | { '<html>login</html>' }                                                                 | 'cloud: the hub did not return its cloud backup list'
        'a null cloud list'         | '/hub2/cloudBackups' | { '{"message":null}' }                                                                   | 'cloud: the hub did not return its cloud backup list'
        'no local list'             | '/hub2/localBackups' | { '<html>login</html>' }                                                                 | 'local: the hub did not return its local backup list'
    }

    @spock.lang.Unroll
    def "a cloud list answering message #message is read"() {
        given:
        hubGet.register('/hub2/cloudBackups') { params -> groovy.json.JsonOutput.toJson([message: message, backups: []]) }

        when:
        def r = script.toolListItemBackups([scope: 'hub_cloud'])

        then:
        r.hubCloudBackups == []
        !r.containsKey('hubBackupErrors')

        where:
        message << [null, '', ' ']
    }

    def "the schedule block says how the last cloud backup ended"() {
        given:
        hubGet.register('/hub2/backup/json') { params ->
            '{"localBackupFrequency":1,"cloudBackupFrequency":7,"databaseCleanupTimeHour":3,"databaseCleanupJobMinute":0,"lastCloudBackupSuccess":true,"lastCloudBackupDegraded":false,"lastCloudBackupMessage":"Cloud backup successful"}'
        }

        expect:
        script.toolListItemBackups([scope: 'hub_cloud']).schedule.subMap(['lastCloudBackupSuccess', 'lastCloudBackupDegraded', 'lastCloudBackupMessage']) ==
            [lastCloudBackupSuccess: true, lastCloudBackupDegraded: false, lastCloudBackupMessage: 'Cloud backup successful']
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

    @spock.lang.Unroll
    def "a backup (full=#full, background=#background) waits for the hub's answer and stamps the gate"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        if (background) script.@mrtrWorkerSliceStartedAt = 1L

        when:
        def r = script.toolCreateHubBackup([confirm: true] + (full ? [full: true] : [:]))

        then:
        posts == [[path: '/hub2/createLocalBackup', body: null, timeout: timeout, query: [full: full]]]
        hubGet.calls.isEmpty()
        r.success == true
        r.full == (full ?: null)
        r.scheduleUpdated == false
        r.message == (full ? 'Full local backup created.' : 'Hub backup created successfully')
        stateMap.lastBackupTimestamp == 1234567890000L

        cleanup:
        script.@mrtrWorkerSliceStartedAt = null

        where:
        full  | background || timeout
        false | false      || 57
        true  | false      || 57
        false | true       || 150
        true  | true       || 150
    }

    private static final String ALERTS = '{"alertItems":[{"key":"OTHER","message":"x"},{"key":"FULL_LOCAL_BACKUP_FAILED","message":"Not enough free space: 60 MB required, 12 MB available."}]}'

    @spock.lang.Unroll
    def "a full backup that ends in #label #shows the hub's alert"() {
        given: 'the alert may be left from an earlier failure, and a backup nobody heard back from may still be running'
        settingsMap.enableWrite = true
        postReplies['/hub2/createLocalBackup'] = { throw failure }
        hubGet.register('/hub/alertsJson') { params -> ALERTS }

        when:
        def r = script.toolCreateHubBackup([confirm: true, full: true])

        then:
        r.outcome == 'unknown'
        (r.hubAlert != null) == (shows == 'returns')

        where:
        label         | failure                                                                     | shows
        'an HTTP 500' | new support.HubHttpException(500, 'Server Error', [message: 'disk broke'])  | 'returns'
        'no answer'   | new SocketTimeoutException('Read timed out')                                | 'leaves out'
    }

    @spock.lang.Unroll
    def "a backup the hub refuses gives the hub's reason and leaves the gate unstamped: #label"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        postReplies['/hub2/createLocalBackup'] = reply
        hubGet.register('/hub/backup/statusJson') { params -> groovy.json.JsonOutput.toJson([backupInProgress: false, cloudBackupInProgress: error.contains('in progress')]) }
        hubGet.register('/hub/alertsJson') { params -> ALERTS }
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'error') logged << message }
        script.metaClass.mcpLogError = { String component, String message, Throwable t -> logged << message + ': ' + t.message }

        when:
        def r = script.toolCreateHubBackup([confirm: true] + args)

        then:
        r.success == false
        !r.containsKey('outcome')
        r.error == error
        r.note.startsWith('Nothing was backed up')
        r.note.contains('Without full') == (args.full == true)
        r.note.contains('when the hub is free') == error.contains('in progress')
        r.hubAlert == (args.full && !error.contains('in progress') ? 'Not enough free space: 60 MB required, 12 MB available.' : null)
        r.scheduleUpdated == (args.schedule != null)
        script._writeOutcome(r).outcome == (args.schedule ? 'partial' : 'failed')
        stateMap.lastBackupTimestamp == null

        and: 'logged at the level a default install keeps'
        logged.size() == 1

        where:
        label                          | args                            | reply                                                                                                              | error
        'another one is running'       | [:]                             | { [success: false, message: 'Backup or restore is already in progress. Please wait and try again.'] }             | 'Backup or restore is already in progress. Please wait and try again.'
        'no subscription'              | [full: true]                    | { [success: false, message: 'Full local backup is not available on this hub.'] }                                  | 'Full local backup is not available on this hub.'
        'after the schedule was saved' | [schedule: [hour: 3]]           | { [success: false, message: 'Backup or restore is already in progress. Please wait and try again.'] }             | 'Backup or restore is already in progress. Please wait and try again.'
        'a full one while it is busy'  | [full: true]                    | { [success: false, message: 'Backup or restore is already in progress. Please wait and try again.'] }             | 'Backup or restore is already in progress. Please wait and try again.'
        'a full one it cannot write'   | [full: true]                    | { [success: false, message: "We couldn't create your backup. Please try again."] }                                | "We couldn't create your backup. Please try again."
        'no reason'                    | [:]                             | { [success: false, message: null] }                                                                                | 'The hub did not report success.'
        'an HTTP 403'                  | [:]                             | { throw new support.HubHttpException(403, 'Forbidden', [message: 'not allowed']) }                                 | 'The hub refused the backup: not allowed'
        'a 403 after a saved schedule' | [full: true, schedule: [hour: 3]] | { throw new support.HubHttpException(403, 'Forbidden', [message: 'not allowed']) }                              | 'The hub refused the backup: not allowed'
    }

    @spock.lang.Unroll
    def "a backup the hub does not confirm is an unknown outcome and leaves the gate unstamped: #label"() {
        given:
        settingsMap.enableWrite = true
        stateMap.remove('lastBackupTimestamp')
        postReplies['/hub2/createLocalBackup'] = reply

        when:
        def r = script.toolCreateHubBackup([confirm: true, schedule: [hour: 3]])

        then:
        r.success == false
        r.error == error
        r.scheduleUpdated == true
        script._writeOutcome(r).outcome == 'unknown'
        r.note.contains("hub_list_backups(scope='hub_local')")
        r.note.contains('before retrying')
        r.note.contains('only once its size stops changing')
        stateMap.lastBackupTimestamp == null

        where:
        label           | reply                                                                                   | error
        'no answer'     | { throw new SocketTimeoutException('Read timed out') }                                  | 'The hub did not confirm the backup: Read timed out'
        'an HTTP 500'   | { throw new support.HubHttpException(500, 'Server Error', [message: 'disk broke']) }    | 'The hub did not confirm the backup: disk broke'
        'an HTML page'  | { [_unparseable: true, message: 'hub returned a non-JSON body'] }                       | "The hub did not confirm the backup: the hub's answer was not readable"
        'an empty body' | { null }                                                                                | "The hub did not confirm the backup: the hub's answer was not readable"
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
        posts*.path == ['/hub2/createLocalBackup']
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
