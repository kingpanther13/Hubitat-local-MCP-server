package server

import spock.lang.Unroll
import support.HubHttpException
import support.VisualRuleSpecBase

/**
 * Backup, delete and restore of a Visual Rule: _rmBackupRuleSnapshot keeps its document (vrbRuleJson, or
 * vrbGraphEmpty for a rule never saved) and pause state, hub_delete_native_app deletes only after that, and
 * _rmRestoreFromBackup routes the snapshot to _vrbRestoreFromSnapshot, which saves it in place or into a new rule
 * through the same check and save as hub_set_visual_rule. The hub's answers are in VisualRuleSpecBase.
 */
class ToolVisualRuleRestoreSpec extends VisualRuleSpecBase {

    private static final String FILE = 'mcp-rm-backup-31-t.json'

    def setup() { enableWrite() }

    /** The rule's configure/json and statusJson, which the backup reads beside its document. */
    private void registerConfig(int id, String label = 'Hall', String typeName = TYPE_2_0, Map app = [:]) {
        hubGet.register("/installedapp/configure/json/${id}") {
            json([app: [id: id, name: typeName, label: label, trueLabel: label, installed: true, disabled: false,
                        appType: [name: typeName, namespace: 'hubitat']] + app,
                  configPage: [name: 'mainPage', title: '', install: true, error: null, sections: []],
                  settings: [:], childApps: [], childDevices: []])
        }
        hubGet.register("/installedapp/statusJson/${id}") {
            json([installedApp: [id: id], appSettings: [], eventSubscriptions: [], scheduledJobs: [], appState: [:],
                  childAppCount: 0, childDeviceCount: 0])
        }
    }

    private void registerNoConfig(int id) {
        hubGet.register("/installedapp/configure/json/${id}") { throw new RuntimeException('no config page') }
        hubGet.register("/installedapp/statusJson/${id}") { throw new RuntimeException('no statusJson either') }
    }

    private void registerSoftDelete(int id) {
        hubGet.register("/installedapp/delete/${id}") {
            sent << "soft delete ${id}, ${uploads.size()} backed up".toString()
            goneIds << id
            '{"success":true}'
        }
    }

    private static Map snapshot(Map extra = [:]) {
        [schemaVersion: 1, ruleId: 31, appId: 31, appType: 'visual_rule', reason: 'pre-delete', timestamp: 1000,
         timestampIso: '2026-01-01T00:00:00Z', appLabel: 'Hall', configJson: null, statusJson: [:],
         vrbRulePaused: false, vrbRuleJson: json(graph())] + extra
    }

    private Map restore(Map snap) {
        script.metaClass.downloadHubFile = { String fn -> json(snap).getBytes('UTF-8') }
        script._rmRestoreFromBackup([type: 'rm-rule', fileName: FILE])
    }

    // ==================== backup ====================

    @Unroll
    def "a rule is backed up with its document, own name and pause state (disabled=#disabled, paused=#paused)"() {
        given: "a paused rule's app label carries the hub's marker"
        String label = "Hall${paused ? PAUSED_MARK : ''}"
        registerConfig(31, label, TYPE_2_0, [disabled: disabled])
        if (disabled) registerDisabledRule(31, storedState(rulePaused: paused), label)
        else registerRule(31, [rulePaused: paused])

        when:
        def result = script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        result.backupKey.startsWith('rm-rule_31_')
        result.rollbackScope.startsWith('Restoring this baseline returns rule 31 to its state at')
        result.rollbackScope.contains('The hub could not check its document (it checks none on a disabled rule)') == disabled
        backupIndex[result.backupKey].type == 'rm-rule'
        backupIndex[result.backupKey].appLabel == 'Hall'
        with(uploads[0]) {
            appType == 'visual_rule'
            appLabel == 'Hall'
            vrbRulePaused == paused
            parsed(vrbRuleJson) == graph()
            configJson.app.disabled == disabled
            !containsKey('vrbGraphEmpty')
        }

        where:
        [disabled, paused] << [[false, true], [false, true]].combinations()
    }

    @Unroll
    def "a rule's recent backup is recognised, so the next edit within the hour reuses it (saved=#saved)"() {
        given:
        registerConfig(31)
        registerRule(31, saved ? [:] : [ruleJson: '', runtimeGraph: null])
        script._rmBackupRuleSnapshot(31, 'pre-native-update')
        script.metaClass.downloadHubFile = { String fn -> json(uploads[0]).getBytes('UTF-8') }

        expect:
        script._rmReusableBackupFileMatches([fileName: FILE], 31)
        !script._rmReusableBackupFileMatches([fileName: FILE], 32)

        where:
        saved << [true, false]
    }

    // The hub reports the child type with a version suffix.
    @Unroll
    def "the app type '#typeName' of #namespace is backed up as #expected"() {
        given:
        registerConfig(31, 'Hall', typeName, [appType: [name: typeName, namespace: namespace]])
        registerRule(31)

        when:
        script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        uploads[0].appType == expected
        uploads[0].containsKey('vrbRuleJson') == (expected == 'visual_rule')
        uploads[0].appTypeName == (expected == 'app' ? typeName : null)

        where:
        typeName                  | namespace       || expected
        'Visual Rule Builder'     | 'hubitat'       || 'visual_rule'
        'Visual Rule Builder 2.0' | 'hubitat'       || 'visual_rule'
        'Visual Rules Builder'    | 'hubitat'       || 'app'
        'Visual Rule Builder 2.0' | 'someDeveloper' || 'app'
    }

    def "a rule whose config page and status do not answer is still backed up from its builder read"() {
        given:
        registerNoConfig(31)
        registerRule(31)

        when:
        script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        with(uploads[0]) {
            appType == 'visual_rule'
            configJson == null
            appLabel == 'Hall'
            parsed(vrbRuleJson) == graph()
            statusJson.error.contains('no statusJson')
        }
    }

    def "an id whose config page fails and which is no Visual Rule is not backed up"() {
        given:
        registerGone(31)
        hubGet.register('/installedapp/configure/json/31') { throw new HubHttpException(404) }

        when:
        script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('No rule/app with id')
        uploads.isEmpty()
    }

    def "the backup holds the hub's graphDocument when the stored text is blank"() {
        given:
        registerConfig(31)
        registerRule(31, [ruleJson: '', graphDocument: graph()])

        when:
        script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        parsed(uploads[0].vrbRuleJson) == graph()
    }

    def "a stored document that does not parse refuses the backup"() {
        given:
        registerConfig(31)
        registerRule(31, [ruleJson: '{not json at all'])

        when:
        script._rmBackupRuleSnapshot(31, 'pre-delete')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Cannot back up Visual Rule 31')
        ex.message.contains('unreadable')
        uploads.isEmpty()
    }

    // ==================== delete ====================

    @Unroll
    def "a rule is deleted only after its document is backed up (disabled=#disabled)"() {
        given:
        registerConfig(31, 'Hall', TYPE_2_0, [disabled: disabled])
        disabled ? registerDisabledRule(31, storedState()) : registerRule(31)
        registerSoftDelete(31)

        when:
        def result = script.toolDeleteNativeApp([appId: 31, confirm: true])

        then:
        result.success == true
        result.backup.backupKey
        sent == ['check 31', 'soft delete 31, 1 backed up']
        parsed(uploads[0].vrbRuleJson) == graph()

        where:
        disabled << [false, true]
    }

    @Unroll
    def "a never-saved rule can be deleted, and nothing offers a restore that cannot work (disabled=#disabled)"() {
        given:
        registerConfig(31, 'New rule', TYPE_2_0, [disabled: disabled])
        disabled ? registerDisabledRule(31, [:], 'New rule') : registerRule(31, [name: 'New rule', ruleJson: '', runtimeGraph: null])

        when:
        def result = script.toolDeleteNativeApp([appId: 31, force: true, confirm: true])

        then:
        result.success == true
        sent == ['delete 31']
        result.note == 'App force-deleted. This backup cannot restore rule 31: the rule had no document.'
        result.backup.rollbackScope == 'This backup cannot restore rule 31: the rule had no document.'
        uploads[0].vrbGraphEmpty == true
        !uploads[0].vrbRuleJson

        where:
        disabled << [false, true]
    }

    @Unroll
    def "stateOnly keeps a rule whose backup might not restore (#why)"() {
        given:
        registerConfig(31, 'Rule', TYPE_2_0, [disabled: why == 'disabled'])
        why == 'disabled' ? registerDisabledRule(31, storedState()) : registerRule(31, why == 'no document' ? [ruleJson: '', runtimeGraph: null] : [:])
        verdict = why == 'refused' ? [valid: false, validationErrors: ['config.switches references missing device'], validationIssues: []] : null

        when:
        def result = script.toolDeleteNativeApp([appId: 31, stateOnly: true, confirm: true])

        then:
        result.success == false
        result.mode == 'clearState'
        result.error.startsWith('Visual Rule 31 was not cleared')
        result.error.contains(reason)
        result.note.startsWith('Nothing was cleared')
        result.note.contains(step)
        result.backup.backupKey
        sent - 'check 31' == []
        !hubGet.calls.any { it.path.contains('deleteState') }

        where:
        why           | reason                                     | step
        'no document' | 'the rule had no document'                 | 'hub_get_visual_rule(ruleId=31)'
        'refused'     | 'config.switches references missing device' | 'hub_get_visual_rule(ruleId=31)'
        'disabled'    | 'could not check its document'             | 'hub_set_app_disabled(disabled=false)'
    }

    @Unroll
    def "a rule whose document the hub already refuses is deleted, and the reply says to correct the backup first (force=#force)"() {
        given:
        registerConfig(31)
        registerRule(31)
        registerSoftDelete(31)
        verdict = [valid: false, validationErrors: ['config.switches references missing device'], validationIssues: []]

        when:
        def result = script.toolDeleteNativeApp([appId: 31, confirm: true, force: force])

        then:
        result.success == true
        checked == [json(graph())]
        parsed(uploads[0].vrbRuleJson) == graph()
        with(result.backup.rollbackScope) {
            startsWith('This backup cannot restore rule 31 as it is')
            contains('config.switches references missing device')
            contains(result.backup.fileName)
            contains('hub_set_visual_rule')
        }
        result.note == "App ${force ? 'force-' : ''}deleted. ${result.backup.rollbackScope}"

        where:
        force << [false, true]
    }

    @Unroll
    def "a rule that cannot be read (#why, force=#force) is not backed up and not deleted"() {
        given:
        registerConfig(31)
        registerApp(31, 'Hall', TYPE_2_0)
        hubGet.register('/app/ruleBuilder20Json/31') { answer() }
        registerSoftDelete(31)

        when:
        def result = script.toolDeleteNativeApp([appId: 31, confirm: true, force: force])

        then:
        result.success == false
        result.error.contains('Visual Rule 31 could not be read')
        result.error.contains('No snapshot was taken')
        result.note.contains('Nothing was deleted')
        result.note.contains('hub_get_visual_rule(ruleId=31)')
        uploads.isEmpty()
        sent.isEmpty()

        where:
        why            | force | answer
        'read throws'  | false | { throw new RuntimeException('Read timed out') }
        'read throws'  | true  | { throw new RuntimeException('Read timed out') }
        'empty answer' | false | { '' }
        'no rule'      | false | { NOT_READ }
    }

    def "a disabled rule whose stored state cannot be read is not taken as never saved, and not deleted"() {
        given:
        registerConfig(31, 'Hall', TYPE_2_0, [disabled: true])
        registerDisabledRule(31)
        hubGet.register('/app/ruleBuilderJson/31') { '<html>Login</html>' }
        registerSoftDelete(31)

        when:
        def result = script.toolDeleteNativeApp([appId: 31, confirm: true])

        then:
        result.success == false
        result.error.contains('Visual Rule 31 could not be read')
        uploads.isEmpty()
        sent.isEmpty()
    }

    @Unroll
    def "a 1.0 rule is not backed up and not deleted or cleared (#flags)"() {
        given:
        registerConfig(31, 'Old hall', TYPE_1_0)
        registerClassicRule(31)
        registerSoftDelete(31)

        when:
        script.toolDeleteNativeApp([appId: 31, confirm: true] + flags)

        then:
        def ex = thrown(IllegalArgumentException)
        isClassicRefusal(ex.message, 31)
        uploads.isEmpty()
        sent.isEmpty()

        where:
        flags << [[:], [force: true], [stateOnly: true]]
    }

    @Unroll
    def "hub_delete_native_app via dispatch deletes a disabled rule and refuses a 1.0 one (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        registerConfig(31, 'Hall', TYPE_2_0, [disabled: true])
        registerDisabledRule(31, storedState())
        registerSoftDelete(31)
        registerConfig(100, 'Old hall', TYPE_1_0)
        registerClassicRule(100)

        when:
        def response = mcpDriver.callTool('hub_delete_native_app', [appId: 31, confirm: true])

        then:
        response.error == null
        !response.result.isError
        mcpDriver.parseInner(response).success == true
        sent == ['check 31', 'soft delete 31, 1 backed up']

        when:
        response = mcpDriver.callTool('hub_delete_native_app', [appId: 100, confirm: true])

        then:
        response.result.isError == true
        isClassicRefusal(mcpDriver.parseInner(response).error, 100)
        sent.size() == 2

        where:
        useGateways << [true, false]
    }

    // ==================== restore: the rule was deleted ====================

    @Unroll
    def "a deleted rule is recreated under a new id, checked, and paused before its save when the backup was (paused=#paused)"() {
        given:
        registerGone(31)

        when:
        def result = restore(snapshot(vrbRulePaused: paused))

        then:
        sent == expected
        saves == [[name: 'Hall', ruleJson: json(graph())]]
        result.success == true
        result.type == 'visual-rule'
        result.recreated == true
        result.ruleId == 801
        result.originalRuleId == 31
        result.version == '2.0'
        result.name == 'Hall'
        result.paused == paused
        result.activated == true
        result.backupFile == FILE
        result.note.contains('recreated as app 801')
        !result.containsKey('created')
        !result.containsKey('disabled')

        where:
        paused | expected
        false  | ['create', 'check 801', 'save 801']
        true   | ['create', 'check 801', 'pause 801', 'save 801']
    }

    @Unroll
    def "the backed-up name is restored as it is (#label)"() {
        given:
        registerGone(31)

        when:
        def result = restore(snapshot(appLabel: label, vrbRulePaused: true))

        then:
        result.success == true
        result.name == label
        saves[0].name == label

        where:
        label << ['Hall light (Paused)', "Hall light <span class='text-red'>(Paused)</span>", 'Hall light &amp; (Paused)']
    }

    def "an id now used by another kind of app is left alone and the rule recreated"() {
        given:
        registerApp(31, 'Porch', 'Rule-5.1')

        when:
        def result = restore(snapshot())

        then:
        result.success == true
        result.recreated == true
        sent == ['create', 'check 801', 'save 801']
    }

    @Unroll
    def "a recreated rule that was disabled when backed up is disabled again (paused=#paused)"() {
        given:
        registerGone(31)

        when:
        def result = restore(snapshot(vrbRulePaused: paused, configJson: [app: [id: 31, disabled: true], settings: [:]]))

        then:
        sent == ['create', 'check 801'] + (paused ? ['pause 801'] : []) + ['save 801', 'disable 801']
        result.success == true
        result.recreated == true
        result.disabled == true
        result.note.contains('It is disabled again')

        where:
        paused << [false, true]
    }

    def "a recreated rule the hub does not disable again is a failure that names it"() {
        given:
        registerGone(31)
        disableFails = true

        when:
        def result = restore(snapshot(configJson: [app: [id: 31, disabled: true], settings: [:]]))

        then:
        result.success == false
        result.ruleId == 801
        result.recreated == true
        result.disabled == false
        result.error.contains('could not be disabled again')
        result.error.contains('it may run')
        result.note.contains('Disable app 801 with hub_set_app_disabled')
    }

    def "a recreated rule the hub stores but does not activate is kept and says why"() {
        given:
        registerGone(31)
        saveAnswer = [activatedSuccessfully: false, activationError: 'scheduler unavailable']

        when:
        def result = restore(snapshot())

        then:
        result.success == true
        result.ruleId == 801
        result.activated == false
        result.activationError == 'scheduler unavailable'
        result.note.contains('recreated as app 801')
        result.note.contains('NOT activated: scheduler unavailable')
        !sent.contains('delete 801')
    }

    @Unroll
    def "a recreate that fails (#label) leaves no rule behind"() {
        given:
        registerGone(31)
        verdict = checkAnswer
        stubPause(801, true, pauseAnswer)
        saveAnswer = answer

        when:
        def result = restore(snapshot(vrbRulePaused: true))

        then:
        sent == expected
        result.success == false
        result.recreated == false
        !result.containsKey('ruleId')
        result.originalRuleId == 31
        result.error.contains(error)
        result.note.contains('app 801) was deleted again')
        result.note.contains('vrbRuleJson in its backup file') == (label == 'check')

        where:
        label    | checkAnswer      | pauseAnswer                          | answer                                                                    | expected                                                       | error
        'check'  | refusedVerdict() | '{"success":true}'                   | [:]                                                                       | ['create', 'check 801', 'delete 801']                          | "unsupported type 'bogus'"
        'pause'  | [valid: true]    | '{"success":false,"message":"nope"}' | [:]                                                                       | ['create', 'check 801', 'pause 801', 'delete 801']             | 'could not be paused'
        'store'  | [valid: true]    | '{"success":true}'                   | [success: false, storedSuccessfully: false, storageError: 'too large']     | ['create', 'check 801', 'pause 801', 'save 801', 'delete 801'] | 'did not store it (too large)'
        'answer' | [valid: true]    | '{"success":true}'                   | new RuntimeException('Read timed out')                                    | ['create', 'check 801', 'pause 801', 'save 801', 'delete 801'] | "the hub's answer could not be read"
    }

    def "a create route that answers no new rule fails the restore without another write"() {
        given:
        registerGone(31)
        createLocation = null

        when:
        def result = restore(snapshot())

        then:
        result.success == false
        result.originalRuleId == 31
        result.recreated == false
        result.error.contains("did not return the new rule's id")
        sent == ['create']
    }

    // ==================== restore: the rule still exists ====================

    @Unroll
    def "a restore in place checks, saves once and leaves the rule as backed up (paused #pausedNow -> #pausedBackup)"() {
        given:
        registerRule(31, [name: 'Drifted', rulePaused: pausedNow, ruleJson: json(graph('turnOn'))])

        when:
        def result = restore(snapshot(vrbRulePaused: pausedBackup))

        then: 'a rule to be paused is paused before the save, so the document never runs'
        sent == expected
        saves == [[name: 'Hall', ruleJson: json(graph())]]
        result.success == true
        result.recreated == false
        result.ruleId == 31
        result.name == 'Hall'
        result.paused == pausedBackup
        result.activated == true
        result.note.contains('restored in place')
        !result.containsKey('stored')

        where:
        pausedNow | pausedBackup | expected
        false     | false        | ['check 31', 'save 31']
        false     | true         | ['check 31', 'pause 31', 'save 31']
        true      | false        | ['check 31', 'save 31', 'resume 31']
        true      | true         | ['check 31', 'save 31']
    }

    def "an enabled rule that was disabled when backed up is restored in place and disabled again"() {
        given:
        registerRule(31)

        when:
        def result = restore(snapshot(configJson: [app: [id: 31, disabled: true], settings: [:]]))

        then:
        sent == ['check 31', 'save 31', 'disable 31']
        result.success == true
        result.disabled == true
        result.recreated == false
    }

    def "a restore in place whose document the hub's check refuses changes nothing and says where the document is"() {
        given: "the backup's document uses a device deleted since"
        registerRule(31, [name: 'Current'])
        verdict = [valid: false, validationErrors: ["references missing device '59'"], validationIssues: []]

        when:
        def result = restore(snapshot(vrbRulePaused: true))

        then:
        sent == ['check 31']
        result.success == false
        result.recreated == false
        result.name == 'Current'
        result.validationErrors == ["references missing device '59'"]
        result.note.contains('keeps its name and document')
        result.note.contains('vrbRuleJson in its backup file')
        !result.containsKey('stored')
        !result.containsKey('paused')
        warnings()[-1].contains("references missing device '59'")
    }

    @Unroll
    def "a restore in place whose save fails after a pause (#label) says so and resumes the rule"() {
        given:
        registerRule(31, [name: 'Current'])
        stubPause(31, false, resumeAnswer)
        saveAnswer = answer

        when:
        def result = restore(snapshot(vrbRulePaused: true))

        then:
        sent == ['check 31', 'pause 31', 'save 31'] + (name ? ['resume 31'] : [])
        result.success == false
        result.recreated == false
        result.name == name
        result.error.contains(error)
        result.note.contains(note)
        !result.containsKey('activated')

        where:
        label                   | resumeAnswer         | name      | error                            | note                                         | answer
        'refused'               | '{"success":true}'   | 'Current' | 'did not store the rule: full'   | 'It was paused for this and is running again' | [success: false, storedSuccessfully: false, activatedSuccessfully: false, storageError: 'full']
        'refused, stays paused' | '{"success":false}'  | 'Current' | 'did not store the rule: full'   | 'It was paused first and is still paused'    | [success: false, storedSuccessfully: false, activatedSuccessfully: false, storageError: 'full']
        'lost'                  | '{"success":true}'   | null      | 'Whether the hub stored the rule is unknown' | 'is still paused (its document is unknown)'  | new RuntimeException('Read timed out')
    }

    def "a restore in place that cannot pause the rule first saves nothing"() {
        given:
        registerRule(31, [name: 'Current'])
        stubPause(31, true, '{"success":false,"message":"nope"}')

        when:
        def result = restore(snapshot(vrbRulePaused: true))

        then:
        sent == ['check 31', 'pause 31']
        result.success == false
        result.name == 'Current'
        result.error.contains('could not be paused (pause endpoint reported: nope), so nothing was saved')
        result.note.contains('keeps its name and document')
    }

    @Unroll
    def "a restored document whose rule cannot be resumed (#label) is a failure that says how to resume it"() {
        given:
        registerRule(31, [rulePaused: true])
        stubPause(31, false, answer)

        when:
        def result = restore(snapshot())

        then:
        sent == ['check 31', 'save 31', 'resume 31']
        result.success == false
        result.error.contains('was saved but the rule could not be resumed')
        result.error.contains(error)
        result.note.contains("hub_call_rule(action:'resume')")

        where:
        label        | error                | answer
        'refused'    | 'nope'               | '{"success":false,"message":"nope"}'
        'no verdict' | 'no success verdict' | '{}'
        'throws'     | 'connection reset'   | new RuntimeException('connection reset')
    }

    def "a restore over a disabled rule is refused before any write"() {
        given:
        registerDisabledRule(31, storedState())

        when:
        def result = restore(snapshot())

        then:
        result.success == false
        result.recreated == false
        result.disabled == true
        result.error.contains('Visual Rule 31 is disabled')
        result.note.contains('hub_set_app_disabled(appId=31, disabled=false)')
        sent.isEmpty()
    }

    def "a 2.0 backup is not restored over a live 1.0 rule"() {
        given:
        registerClassicRule(31)

        when:
        restore(snapshot())

        then:
        def ex = thrown(IllegalArgumentException)
        isClassicRefusal(ex.message, 31)
        sent.isEmpty()
    }

    @Unroll
    def "a rule that still exists but cannot be read (#label) is never recreated"() {
        given:
        registerApp(31, 'Hall', TYPE_2_0)
        hubGet.register('/app/ruleBuilder20Json/31') { answer() }

        when:
        def result = restore(snapshot())

        then:
        result.success == false
        result.originalRuleId == 31
        result.error.contains(error)
        sent.isEmpty()

        where:
        label     | error                  | answer
        'throws'  | 'status code: 500'     | { throw new HubHttpException(500) }
        'no rule' | 'could not be read'    | { NOT_READ }
    }

    def "a restore writes nothing when whether the rule still exists cannot be told"() {
        given:
        hubGet.register('/installedapp/json/31') { throw new RuntimeException('socket timeout') }

        when:
        def result = restore(snapshot())

        then:
        result.success == false
        result.originalRuleId == 31
        result.error.contains('Could not determine whether app 31 still exists')
        result.error.contains('nothing was written')
        sent.isEmpty()
    }

    // ==================== restore: backups that hold no 2.0 document ====================

    @Unroll
    def "the backup of a never-saved rule restores nothing and says so (rule #state)"() {
        given: 'the snapshot the backup itself takes of such a rule'
        registerConfig(31, 'New rule')
        registerRule(31, [name: 'New rule', ruleJson: '', runtimeGraph: null])
        script._rmBackupRuleSnapshot(31, 'pre-delete')
        if (state == 'deleted') registerGone(31)

        when:
        def result = restore(uploads[0])

        then:
        result.success == false
        result.originalRuleId == 31
        result.error == 'This Visual Rule had no stored document when the backup was taken, so there is nothing to restore.'
        result.note.contains('hub_set_visual_rule')
        sent.isEmpty()

        where:
        state << ['still there', 'deleted']
    }

    def "a backup without a document or the never-saved mark fails without a write"() {
        given:
        registerGone(31)

        when:
        def result = restore(snapshot(vrbRuleJson: null))

        then:
        result.success == false
        result.error.contains('carries no captured document')
        result.note.contains('hub_set_visual_rule')
        sent.isEmpty()
    }

    @Unroll
    def "a 1.0 backup is refused without a write (rule #state)"() {
        given:
        state == 'deleted' ? registerGone(31) : registerClassicRule(31)

        when:
        def result = restore(snapshot(vrbRuleJson: null, vrbFormat: 'classic', vrbDefinition: [whenNodes: [], thenNodes: [], elseNodes: []]))

        then:
        result.success == false
        result.originalRuleId == 31
        result.error.contains('holds a Visual Rule Builder 1.0 rule')
        result.error.contains('nothing was written')
        result.note.contains('Migrate a 1.0 rule page')
        sent.isEmpty()

        where:
        state << ['still there', 'deleted']
    }

    // ==================== hub_restore_backup ====================

    private void indexBackup(Map snap) {
        def bytes = json(snap).getBytes('UTF-8')
        script.metaClass.downloadHubFile = { String fn -> bytes }
        backupIndex = ['rm-rule_31_t': [type: 'rm-rule', id: 31, ruleId: 31, fileName: FILE, reason: 'pre-delete',
                                        appLabel: 'Hall', timestamp: 1000, sourceLength: bytes.length]]
    }

    def "hub_restore_backup recreates a deleted rule from its backup key"() {
        given:
        registerGone(31)
        indexBackup(snapshot())

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'rm-rule_31_t', confirm: true])

        then:
        result.success == true
        result.type == 'visual-rule'
        result.ruleId == 801
        sent == ['create', 'check 801', 'save 801']
    }

    @Unroll
    def "hub_restore_backup via dispatch recreates a rule, and returns a never-saved rule's backup as isError (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        registerGone(31)
        indexBackup(snapshot())

        when:
        def response = mcpDriver.callTool('hub_restore_backup', [backupKey: 'rm-rule_31_t', confirm: true])

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        with(mcpDriver.parseInner(response)) {
            success == true
            type == 'visual-rule'
            recreated == true
            ruleId == 801
            originalRuleId == 31
        }

        when:
        indexBackup(snapshot(vrbRuleJson: null, vrbGraphEmpty: true))
        response = mcpDriver.callTool('hub_restore_backup', [backupKey: 'rm-rule_31_t', confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('nothing to restore')
        sent.size() == 3

        where:
        useGateways << [true, false]
    }
}
