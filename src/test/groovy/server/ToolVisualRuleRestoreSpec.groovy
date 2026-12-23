package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Unroll
import support.HubHttpException
import support.ToolSpecBase

/**
 * Spec for the Visual Rules Builder arm of the unified rule backup/restore pipeline:
 *
 *   _rmBackupRuleSnapshot    -- VRB-aware capture: vrbFormat ("classic"|"graph"),
 *                              vrbRulePaused, vrbDefinition (classic) / vrbRuleJson (graph);
 *                              configure/json-throws fallback (Vue children may not serve it);
 *                              refusal when the rule cannot be read.
 *   _rmRestoreFromBackup     -- routes appType=="visual_rule" snapshots to
 *                              _vrbRestoreFromSnapshot before any registry/createchild logic.
 *   _vrbRestoreFromSnapshot  -- in-place vs recreate, format-mismatch contracts,
 *                              snapshot pause-state replay, undo of a restore that would
 *                              stop a working rule. The hub's save answer is the result.
 *
 * Mocking (docs/testing.md cheat sheet): hubInternalGet routes through hubGet.register;
 * hubInternalGetRaw / hubInternalPostJson / uploadHubFile / downloadHubFile are purely
 * dynamic main-file methods, stubbed per-test on script.metaClass.
 */
class ToolVisualRuleRestoreSpec extends ToolSpecBase {

    // The 2.0 child-create route the VRB parent (id 700) exposes.
    private static final String CREATE_2_0 = '/installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/700'

    private static final String GRAPH_NOT_FOUND = '{"success":false,"message":"Internal error occurred"}'

    // Fresh per feature (Spock builds a new spec instance per feature method).
    List rawPaths = []
    List posts = []
    List uploads = []

    private void enableWrite() {
        settingsMap.enableWrite = true
        settingsMap.enableRead = true
        stateMap.lastBackupTimestamp = 1234567890000L  // == the fixed harness now(), so "within 24h"
    }

    private static String json(Object o) { JsonOutput.toJson(o) }

    private static Map classicDefinition() {
        [whenNodes: [[result: true, deviceIds: [59], switches: [59], switchEvent: 'Turns off',
                      index: 0, triggerType: 'switch', type: 'when']],
         thenNodes: [[actionType: 'turnOff', deviceIds: [122], switches: [122], index: 0, type: 'then']],
         elseNodes: []]
    }

    private static Map graphDefinition() {
        [version: 1,
         nodes: [[id: 'n1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns off']],
                 [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                 [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                 [id: 'n2', kind: 'action', type: 'turnOff', config: [switches: [59]]]],
         edges: [[from: 'n1', to: 'trigger-merge', port: 'next'],
                 [from: 'trigger-merge', to: 'decision', port: 'next'],
                 [from: 'decision', to: 'n2', port: 'true']]]
    }

    /** configure/json body for a VRB child -- appType.name reverse-maps to "visual_rule" in
     *  _appTypeRegistry. The hub reports the child type VERSIONED ("Visual Rule Builder 1.0" /
     *  "... 2.0"), never the bare family name the registry stores, so that is the default here. */
    private static String vrbChildConfigJson(int appId, String label, String typeName = "Visual Rule Builder 1.0") {
        JsonOutput.toJson([
            app: [id: appId, name: typeName, label: label, trueLabel: label, installed: true,
                  appType: [name: typeName, namespace: "hubitat"]],
            configPage: [name: "mainPage", title: "", install: true, error: null, sections: []],
            settings: [:],
            childApps: []
        ])
    }

    private static String vrbStatusJson(int appId) {
        JsonOutput.toJson([installedApp: [id: appId], appSettings: [], eventSubscriptions: [],
                           scheduledJobs: [], appState: [:], childAppCount: 0, childDeviceCount: 0])
    }

    /** Base visual_rule snapshot shape as _rmBackupRuleSnapshot writes it; extend per test. */
    private static Map vrbSnapshot(int id, Map extra = [:]) {
        [schemaVersion: 1, ruleId: id, appId: id, appType: 'visual_rule', reason: 'pre-delete',
         timestamp: 1000, timestampIso: '2026-01-01T00:00:00Z', configJson: null, statusJson: [:]] + extra
    }

    private void stubUploads() {
        def captured = uploads
        script.metaClass.uploadHubFile = { String fn, byte[] b -> captured << [fileName: fn, bytes: b] }
    }

    private void stubDownload(byte[] bytes) {
        script.metaClass.downloadHubFile = { String fn -> bytes }
    }

    private Map parsedUpload(int idx = 0) {
        new JsonSlurper().parseText(new String(uploads[idx].bytes as byte[], 'UTF-8')) as Map
    }

    /** hubInternalGetRaw stub: records every raw GET and answers it with html. */
    private void stubRawPage(String html) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            [status: 200, location: null, data: html]
        }
    }

    /** The VRB parent node the per-version child-create routes hang off. */
    private void registerVrbParent() {
        hubGet.register('/hub2/appsList') { params ->
            JsonOutput.toJson([apps: [[key: 700, data: [id: 700, name: 'Visual Rules Builder',
                                                        type: 'Visual Rules Builder', disabled: false],
                                       children: []]]])
        }
    }

    /** hubInternalGetRaw stub for the VERSIONED child-create route: answers createchild with the
     *  hub's 302 to the new child's configure page. */
    private void stubCreateChild(int newId) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (path.startsWith('/installedapp/createchild/')) {
                return [status: 302, location: "/installedapp/configure/${newId}", data: null]
            }
            [status: 302, location: '/installedapp/list', data: null]
        }
    }

    /** An exception carrying an HTTP status the way HttpResponseException does (duck-typed via
     *  .response.status). hubInternalGetRaw's transport THROWS every non-2xx/non-3xx -- the reader
     *  closure only runs for a 2xx and only a 3xx is converted into a struct -- so a firmware that
     *  has NO SUCH child route answers 404 and reaches the caller as one of these, never as a struct
     *  map. Mirrors HubInternalRetrySpec.FakeHttpException. */
    private static class FakeHttpException extends RuntimeException {
        final def response
        FakeHttpException(int status, String body) {
            super("status code: ${status}, reason phrase: refused, body: ${body}".toString())
            this.response = [status: status]
        }
    }

    /** hubInternalGetRaw stub whose createchild is REFUSED (the transport throws the status). Any
     *  other raw GET is recorded, so a fallback create route would show in rawPaths. */
    private void stubCreateChildRefused() {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (path.startsWith('/installedapp/createchild/')) {
                throw new FakeHttpException(404, 'No such app type')
            }
            [status: 200, location: null, data: null]
        }
    }

    /** hubInternalPostJson stub: records {path, body}; responder's return is the parsed-Map response. */
    private void stubPostJson(Closure responder = null) {
        def captured = posts
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            assert !Thread.holdsLock(scriptStaticField('ITEM_BACKUP_MANIFESTS'))
            captured << [path: path, body: jsonBody]
            responder ? responder.call(path, jsonBody) : null
        }
    }

    // ==================== _rmBackupRuleSnapshot: VRB capture ====================

    // The registry holds the bare family name; the hub reports the child type with a version
    // suffix. An exact-only reverse map classified every real Visual Rule as rule_machine, so
    // the snapshot skipped the definition capture and a restore recreated it as an RM rule.
    def "backup capture maps a VERSIONED Visual Rule type name to visual_rule"() {
        given:
        stubUploads()
        hubGet.register('/installedapp/configure/json/711') { params ->
            vrbChildConfigJson(711, 'Versioned', typeName) }
        hubGet.register('/installedapp/statusJson/711') { params -> vrbStatusJson(711) }
        hubGet.register('/app/ruleBuilder20Json/711') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/711') { params ->
            json(classicDefinition() + [name: 'Versioned', rulePaused: false, promptHistory: []])
        }

        when:
        def result = script._rmBackupRuleSnapshot(711, 'pre-delete')

        then: 'the definition is captured, which only happens on the visual_rule branch'
        result.rollbackScope.startsWith('Once rule 711 is deleted, restoring this backup recreates it as a Visual Rule 2.0')
        def snap = parsedUpload()
        snap.appType == 'visual_rule'
        snap.vrbFormat == 'classic'
        snap.vrbDefinition != null

        where:
        typeName << ['Visual Rule Builder', 'Visual Rule Builder 1.0', 'Visual Rule Builder 2.0']
    }

    def "backup capture does NOT map the parent app or an unrelated suffix to visual_rule"() {
        given:
        stubUploads()
        hubGet.register('/installedapp/configure/json/712') { params ->
            vrbChildConfigJson(712, 'Impostor', typeName) }
        hubGet.register('/installedapp/statusJson/712') { params -> vrbStatusJson(712) }
        hubGet.register('/app/ruleBuilder20Json/712') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/712') { params -> GRAPH_NOT_FOUND }

        when:
        script._rmBackupRuleSnapshot(712, 'pre-delete')

        then: 'a plural parent name and a non-version suffix are neither visual_rule nor a rule: they keep their own type'
        parsedUpload().appType == 'app'
        parsedUpload().appTypeName == typeName

        where:
        typeName << ['Visual Rules Builder', 'Visual Rule Builder Deluxe']
    }

    def "backup capture (classic VRB child): snapshot carries appType, vrbFormat, vrbDefinition and vrbRulePaused"() {
        given: 'configure/json answers as a Visual Rule Builder child; rule endpoints speak classic'
        stubUploads()
        hubGet.register('/installedapp/configure/json/701') { params -> vrbChildConfigJson(701, 'Hall light') }
        hubGet.register('/installedapp/statusJson/701') { params -> vrbStatusJson(701) }
        hubGet.register('/app/ruleBuilder20Json/701') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/701') { params ->
            json(classicDefinition() + [name: 'Hall light', rulePaused: true, promptHistory: []])
        }

        when:
        def result = script._rmBackupRuleSnapshot(701, 'pre-delete')

        then: 'one snapshot file written and the manifest entry recorded under the rm-rule key'
        uploads.size() == 1
        result.backupKey.toString().startsWith('rm-rule_701_')
        uploads[0].fileName == result.fileName
        def manifestEntry = backupIndex.find { it.key.toString().startsWith('rm-rule_701_') }
        manifestEntry != null
        manifestEntry.value.type == 'rm-rule'
        manifestEntry.value.appLabel == 'Hall light'

        and: 'the snapshot JSON carries the full VRB capture'
        def snap = parsedUpload()
        snap.appType == 'visual_rule'
        snap.vrbFormat == 'classic'
        snap.vrbRulePaused == true
        snap.appLabel == 'Hall light'
        snap.configJson != null

        and: 'the classic definition round-tripped node-for-node'
        snap.vrbDefinition.whenNodes[0].triggerType == 'switch'
        snap.vrbDefinition.whenNodes[0].switchEvent == 'Turns off'
        snap.vrbDefinition.thenNodes[0].actionType == 'turnOff'
        snap.vrbDefinition.elseNodes == []
        !snap.containsKey('vrbRuleJson')
    }

    def "backup capture (graph VRB child): vrbRuleJson holds the rule's document as a JSON string"() {
        given: 'configure/json is unavailable (live VRB shape) but the graph endpoint answers'
        stubUploads()
        def ruleJsonStr = json(graphDefinition())
        hubGet.register('/installedapp/configure/json/702') { params -> throw new RuntimeException('Vue child -- no classic config page') }
        hubGet.register('/installedapp/statusJson/702') { params -> throw new RuntimeException('no statusJson either') }
        hubGet.register('/app/ruleBuilder20Json/702') { params ->
            json([name: 'Graph rule', rulePaused: false, ruleJson: ruleJsonStr, validationErrors: []])
        }

        when:
        def result = script._rmBackupRuleSnapshot(702, 'pre-delete')

        then:
        result.backupKey.toString().startsWith('rm-rule_702_')
        def snap = parsedUpload()
        snap.appType == 'visual_rule'
        snap.vrbFormat == 'graph'
        snap.vrbRulePaused == false
        snap.vrbRuleJson == ruleJsonStr
        !snap.containsKey('vrbDefinition')

        and: 'config absent, label from the VRB rule name, status failure recorded not fatal'
        snap.configJson == null
        snap.appLabel == 'Graph rule'
        snap.statusJson?.error?.contains('no statusJson')
    }

    def "backup capture (graph VRB child): an unreadable stored document refuses the snapshot instead of handing back a dead rollback handle"() {
        given: 'ruleJson is bytes that do not parse -- the read already knows the document is unreadable'
        stubUploads()
        hubGet.register('/installedapp/configure/json/703') { params -> throw new RuntimeException('Vue child -- no classic config page') }
        hubGet.register('/installedapp/statusJson/703') { params -> throw new RuntimeException('no statusJson either') }
        hubGet.register('/app/ruleBuilder20Json/703') { params ->
            json([name: 'Corrupt rule', rulePaused: false, ruleJson: '{not json at all', validationErrors: []])
        }

        when:
        script._rmBackupRuleSnapshot(703, 'pre-delete')

        then: 'the destructive op is refused at capture, and NOTHING was uploaded'
        def e = thrown(IllegalArgumentException)
        e.message.contains('unreadable')
        e.message.contains('703')
        uploads.isEmpty()
    }

    def "backup capture (graph VRB child): a rule with no stored graph is marked, so restore does not blame the snapshot's age"() {
        given: 'a shell rule -- no graphDocument, no ruleJson; deleting it must stay possible'
        stubUploads()
        hubGet.register('/installedapp/configure/json/704') { params -> throw new RuntimeException('Vue child -- no classic config page') }
        hubGet.register('/installedapp/statusJson/704') { params -> throw new RuntimeException('no statusJson either') }
        hubGet.register('/app/ruleBuilder20Json/704') { params ->
            json([name: 'Empty shell', rulePaused: false, ruleJson: null, validationErrors: []])
        }

        when:
        def result = script._rmBackupRuleSnapshot(704, 'pre-delete')

        then: 'the backup is taken and says why it carries no definition'
        result.backupKey.toString().startsWith('rm-rule_704_')
        def snap = parsedUpload()
        snap.vrbFormat == 'graph'
        snap.vrbGraphEmpty == true
        !snap.vrbRuleJson
    }

    def "backup fallback: configure/json throws but the id speaks classic VRB -- snapshot still written with configJson null"() {
        given:
        stubUploads()
        hubGet.register('/installedapp/configure/json/703') { params -> throw new RuntimeException('404 from configure/json') }
        hubGet.register('/installedapp/statusJson/703') { params -> throw new RuntimeException('404 from statusJson') }
        hubGet.register('/app/ruleBuilder20Json/703') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/703') { params ->
            json(classicDefinition() + [name: 'Door alert', rulePaused: false, promptHistory: []])
        }

        when:
        def result = script._rmBackupRuleSnapshot(703, 'pre-update')

        then: 'no throw; the VRB-flavored snapshot is the backup'
        noExceptionThrown()
        result.backupKey.toString().startsWith('rm-rule_703_')
        def snap = parsedUpload()
        snap.appType == 'visual_rule'
        snap.configJson == null
        snap.appLabel == 'Door alert'
        snap.vrbFormat == 'classic'
        snap.vrbRulePaused == false
        snap.vrbDefinition.whenNodes[0].triggerType == 'switch'
    }

    def "backup aborts with IllegalArgumentException when configure/json throws AND no VRB serialization answers"() {
        given:
        stubUploads()
        hubGet.register('/installedapp/configure/json/704') { params -> throw new RuntimeException('404 from configure/json') }
        hubGet.register('/app/ruleBuilder20Json/704') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/704') { params -> '{}' }

        when:
        script._rmBackupRuleSnapshot(704, 'pre-delete')

        then: 'backup-before-write stays a hard gate -- nothing written'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('No rule/app with id')
        uploads.isEmpty()
    }

    @Unroll
    def "backup of a Visual Rule that cannot be read (#why) is refused, so the delete never runs"() {
        given:
        enableWrite()
        stubUploads()
        hubGet.register('/installedapp/configure/json/705') { params -> vrbChildConfigJson(705, 'Hall light', 'Visual Rule Builder 2.0') }
        hubGet.register('/installedapp/statusJson/705') { params -> vrbStatusJson(705) }
        hubGet.register('/installedapp/json/705') { params -> json([id: 705, name: 'Hall light', type: 'Visual Rule Builder 2.0']) }
        hubGet.register('/app/ruleBuilder20Json/705') { params -> graphAnswer() }
        hubGet.register('/app/ruleBuilderJson/705') { params -> '{}' }
        def deletes = []
        hubGet.register('/installedapp/delete/705') { params -> deletes << 'soft'; '{"success":true}' }
        hubGet.register('/installedapp/forcedelete/705/quiet') { params -> deletes << 'force'; '' }

        when:
        def result = script.toolDeleteNativeApp([appId: 705, confirm: true, force: force])

        then:
        result.success == false
        result.error.contains('Visual Rule 705 could not be read')
        result.error.contains('nothing was changed')
        result.note.contains('Nothing was deleted')
        uploads.isEmpty()
        deletes.isEmpty()

        where:
        why            | force | graphAnswer
        'read throws'  | false | { throw new RuntimeException('Read timed out') }
        'read throws'  | true  | { throw new RuntimeException('Read timed out') }
        'empty answer' | false | { '' }
        'no rule'      | false | { GRAPH_NOT_FOUND }
    }

    @Unroll
    def "backup of a 1.0 rule whose builder answer is #why is refused, not taken as never saved"() {
        given:
        enableWrite()
        stubUploads()
        hubGet.register('/installedapp/configure/json/707') { params -> vrbChildConfigJson(707, 'Porch light') }
        hubGet.register('/installedapp/statusJson/707') { params -> vrbStatusJson(707) }
        hubGet.register('/installedapp/json/707') { params -> json([id: 707, name: 'Porch light', type: 'Visual Rule Builder 1.0']) }
        hubGet.register('/app/ruleBuilder20Json/707') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/707') { params -> answer }
        def deletes = []
        hubGet.register('/installedapp/delete/707') { params -> deletes << 'soft'; '{"success":true}' }

        when:
        def result = script.toolDeleteNativeApp([appId: 707, confirm: true])
        def read = script.toolGetVisualRule([ruleId: 707])

        then:
        result.success == false
        result.error.contains('Visual Rule 707 could not be read')
        result.note.contains('hub_get_visual_rule(ruleId=707)')
        uploads.isEmpty()
        deletes.isEmpty()

        and: 'the read reports the failure too, not an empty rule'
        read.success == false
        read.error.contains('Could not read Visual Rule 707')

        where:
        why        | answer
        'empty'    | ''
        'not JSON' | '<html>Login</html>'
    }

    def "a 2.0 Visual Rule is deleted only after its document is in the snapshot"() {
        given:
        enableWrite()
        stubUploads()
        hubGet.register('/installedapp/configure/json/708') { params -> vrbChildConfigJson(708, 'Hall light', 'Visual Rule Builder 2.0') }
        hubGet.register('/installedapp/statusJson/708') { params -> vrbStatusJson(708) }
        hubGet.register('/app/ruleBuilder20Json/708') { params -> json([name: 'Hall light', rulePaused: false, ruleJson: json(graphDefinition())]) }
        int uploadsAtDelete = -1
        hubGet.register('/installedapp/delete/708') { params -> uploadsAtDelete = uploads.size(); '{"success":true}' }

        when:
        def result = script.toolDeleteNativeApp([appId: 708, confirm: true])

        then:
        result.success == true
        result.backup.backupKey
        uploadsAtDelete == 1
        new JsonSlurper().parseText(parsedUpload().vrbRuleJson as String) == graphDefinition()
    }

    def "backup of a 1.0 rule that was never saved is marked empty, so it can still be deleted"() {
        given: 'the 1.0 endpoint answers {} until the first save'
        enableWrite()
        stubCreateChild(0)
        stubUploads()
        hubGet.register('/installedapp/configure/json/706') { params -> vrbChildConfigJson(706, 'New rule') }
        hubGet.register('/installedapp/statusJson/706') { params -> vrbStatusJson(706) }
        hubGet.register('/installedapp/json/706') { params -> json([id: 706, name: 'New rule', type: 'Visual Rule Builder 1.0']) }
        hubGet.register('/app/ruleBuilder20Json/706') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/706') { params -> '{}' }

        when:
        def forced = script.toolDeleteNativeApp([appId: 706, force: true, confirm: true])
        def result = forced.backup

        then: 'the note does not offer a restore that cannot work'
        forced.success == true
        rawPaths == ['/installedapp/forcedelete/706/quiet']
        forced.note == 'App force-deleted. This backup cannot restore rule 706: the rule had no document.'
        result.backupKey.toString().startsWith('rm-rule_706_')
        def snap = parsedUpload()
        snap.appType == 'visual_rule'
        snap.vrbGraphEmpty == true
        result.rollbackScope == 'This backup cannot restore rule 706: the rule had no document.'
        !snap.containsKey('vrbDefinition')
        !snap.containsKey('vrbRuleJson')
    }

    // ==================== restore: recreate golden path ====================

    /** Deleted VRB rule 500; the snapshot recreates a 2.0 child at id 510. */
    private void seedRecreateFixture() {
        def snapshot = vrbSnapshot(500, [appLabel: 'Hall light', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        def bytes = json(snapshot).getBytes('UTF-8')
        backupIndex = [
            'rm-rule_500_t': [type: 'rm-rule', id: 500, ruleId: 500, fileName: 'mcp-rm-backup-500-t.json',
                              reason: 'pre-delete', appLabel: 'Hall light', timestamp: 1000, sourceLength: bytes.length]
        ]
        stubDownload(bytes)
        hubGet.register('/installedapp/configure/json/500') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/app/ruleBuilder20Json/500') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/500') { params -> '{}' }
        hubGet.register('/installedapp/json/500') { params -> throw new HubHttpException(404) }  // existence probe: gone
        registerVrbParent()
        stubCreateChild(510)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }
    }

    def "hub_restore_backup recreates a deleted Visual Rule with a fresh id and replays the snapshot definition"() {
        given:
        enableWrite()
        seedRecreateFixture()

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'rm-rule_500_t', confirm: true])

        then: 'routed through _vrbRestoreFromSnapshot, recreated and saved'
        result.success == true
        result.type == 'visual-rule'
        result.recreated == true
        result.ruleId == 510
        result.originalRuleId == 500
        result.version == '2.0'
        result.name == 'Hall light'
        result.paused == false
        result.backupFile == 'mcp-rm-backup-500-t.json'
        result.note.contains('recreated as app 510')

        and: 'a Visual Rule Builder 2.0 child was created and the save POSTed to the NEW id'
        rawPaths == [CREATE_2_0]
        posts.size() == 1
        posts[0].path == '/app/ruleBuilder20Json/510'

        and: 'the POST body carried the snapshot name and document'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == 'Hall light'
        new JsonSlurper().parseText(body.ruleJson as String) == graphDefinition()
    }

    def "backup capture prefers the rule's own name over a pause-decorated installed-app label"() {
        given: 'a PAUSED rule: configure/json label carries the hub decoration, the VRB name is clean'
        stubUploads()
        hubGet.register('/installedapp/configure/json/702') { params -> vrbChildConfigJson(702, 'Hall light (Paused)') }
        hubGet.register('/installedapp/statusJson/702') { params -> vrbStatusJson(702) }
        hubGet.register('/app/ruleBuilder20Json/702') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/702') { params ->
            json(classicDefinition() + [name: 'Hall light', rulePaused: true, promptHistory: []])
        }

        when:
        script._rmBackupRuleSnapshot(702, 'pre-delete')

        then: 'the snapshot appLabel is the UNDECORATED rule name (live-verified hub behavior)'
        parsedUpload().appLabel == 'Hall light'
        parsedUpload().vrbRulePaused == true
    }

    @spock.lang.Unroll
    def "restore preserves the own name captured in a paused snapshot (#label)"() {
        given: 'snapshot appLabel already came from the dedicated own-name reader'
        enableWrite()
        def snapshot = vrbSnapshot(500, [appLabel: label, vrbFormat: 'graph',
                                         vrbRulePaused: true, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/app/ruleBuilder20Json/500') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/500') { params -> '{}' }
        hubGet.register('/installedapp/json/500') { params -> throw new HubHttpException(404) }  // existence probe: gone
        registerVrbParent()
        stubCreateChild(510)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }
        hubGet.register('/app/ruleBuilderPause/510/true') { params -> '{"success":true}' }

        when:
        def result = script._rmRestoreFromBackup([fileName: 'mcp-rm-backup-500-t.json'])

        then: 'the rule is paused first, so the save adds the one marker the hub puts on a paused name'
        result.success == true
        result.name == expected
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == expected + " <span class='text-red'>(Paused)</span>"
        result.paused == true

        where:
        label                                                   | expected
        'Hall light (Paused)'                                    | 'Hall light (Paused)'
        "Hall light <span class='text-red'>(Paused)</span>"       | "Hall light <span class='text-red'>(Paused)</span>"
        "Hall light (Paused) <span>(Paused)</span>"              | "Hall light (Paused) <span>(Paused)</span>"
        'Hall light &amp; (Paused)'                              | 'Hall light &amp; (Paused)'
    }

    @Unroll
    def "hub_restore_backup via dispatch recreates a deleted Visual Rule (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        seedRecreateFixture()

        when:
        def response = mcpDriver.callTool('hub_restore_backup', [backupKey: 'rm-rule_500_t', confirm: true])

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.type == 'visual-rule'
        inner.recreated == true
        inner.ruleId == 510
        inner.originalRuleId == 500
        inner.version == '2.0'

        where:
        useGateways << [true, false]
    }

    // ==================== restore: 1.0 snapshots ====================

    @Unroll
    def "a deleted 1.0 rule is recreated from its backup as a 2.0 rule (paused=#paused)"() {
        given:
        def snapshot = vrbSnapshot(600, [appLabel: 'Hall light', vrbFormat: 'classic',
                                         vrbRulePaused: paused, vrbDefinition: classicDefinition()])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/600') { params -> throw new RuntimeException('no classic config page') }
        hubGet.register('/installedapp/json/600') { params -> throw new HubHttpException(404) }
        hubGet.register('/app/ruleBuilderPause/601/true') { params -> '{"success":true}' }
        registerVrbParent()
        stubCreateChild(601)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-600-t.json'])

        then:
        result.success == true
        result.recreated == true
        result.ruleId == 601
        result.version == '2.0'
        result.convertedFrom == '1.0'
        result.paused == paused
        rawPaths == [CREATE_2_0]
        def doc = new JsonSlurper().parseText(new JsonSlurper().parseText(posts[0].body as String).ruleJson as String)
        doc.nodes.find { it.kind == 'trigger' }.config == [switches: [59], switchEvent: 'Turns off']
        doc.nodes.findAll { it.kind == 'action' }.size() == classicDefinition().thenNodes.size() + classicDefinition().elseNodes.size()

        where:
        paused << [false, true]
    }

    def "a 1.0 snapshot is not restored over the 1.0 rule while it still exists"() {
        given:
        def snapshot = vrbSnapshot(600, [appLabel: 'Hall light', vrbFormat: 'classic',
                                         vrbRulePaused: false, vrbDefinition: classicDefinition()])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/600') { params -> throw new RuntimeException('no classic config page') }
        hubGet.register('/installedapp/json/600') { params -> json([id: 600, name: 'r', type: 'Visual Rule Builder 1.0']) }
        hubGet.register('/app/ruleBuilder20Json/600') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/600') { params -> json(classicDefinition() + [name: 'r', rulePaused: false]) }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-600-t.json'])

        then:
        result.success == false
        result.error.contains('nothing was written')
        result.note.contains('it comes back as a 2.0 rule')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    // ==================== restore: error contracts ====================

    def "restore of a husk snapshot (no vrb fields) fails with a no-captured-definition error and points at hub_set_visual_rule"() {
        given: 'a visual_rule snapshot written when the rule endpoints were unreadable'
        def snapshot = vrbSnapshot(620, [appLabel: 'Husk rule'])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/620') { params -> throw new RuntimeException('410 -- rule gone') }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-620-t.json'])

        then:
        result.success == false
        result.originalRuleId == 620
        result.error.contains('carries no captured document')
        result.note.contains('hub_set_visual_rule')

        and: 'nothing was created or written'
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    def "restore format mismatch in-place: graph snapshot against a live classic rule fails without saving"() {
        given:
        def snapshot = vrbSnapshot(630, [appLabel: 'G', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/630') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/630') { params -> json([id: 630, name: 'r', type: 'Visual Rule Builder 1.0', disabled: false, user: false]) }
        hubGet.register('/app/ruleBuilder20Json/630') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/630') { params ->
            json(classicDefinition() + [name: 'Live classic', rulePaused: false, promptHistory: []])
        }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-630-t.json'])

        then:
        result.success == false
        result.originalRuleId == 630
        result.error.contains('still exists as a Visual Rule Builder 1.0 rule, which the hub keeps read-only; nothing was written')
        result.note.contains('hub_delete_native_app')
        posts.isEmpty()
        rawPaths.isEmpty()
    }

    def "restore recreate on a hub that refuses the child route fails, sends no save and tries no other route"() {
        given: 'rule 640 is gone and the parent refuses the create'
        def snapshot = vrbSnapshot(640, [appLabel: 'Old rule', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/640') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/640') { params -> throw new HubHttpException(404) }  // existence probe: gone
        registerVrbParent()
        stubCreateChildRefused()
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-640-t.json'])

        then: 'a failure naming the create, with no other create route'
        result.success == false
        result.originalRuleId == 640
        result.error.contains('refused the create route (HTTP 404); nothing was created')
        rawPaths == [CREATE_2_0]
        posts.isEmpty()
    }

    def "restore recreate whose activation threw on the hub reports activated=false and keeps the hub's activationError"() {
        given: 'rule 644 is gone; the 2.0 child stores the graph but activation raises'
        def graph = graphDefinition()
        def snapshot = vrbSnapshot(644, [appLabel: 'Graph rule', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graph)])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/644') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/app/ruleBuilder20Json/644') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/644') { params -> '{}' }
        hubGet.register('/installedapp/json/644') { params -> throw new HubHttpException(404) }  // existence probe: gone
        registerVrbParent()
        stubCreateChild(998)
        def state998 = [name: null, rulePaused: false, ruleJson: null]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state998.name = b.name
            state998.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, storedSuccessfully: true, activatedSuccessfully: false,
             activationError: 'scheduler unavailable', validationErrors: []]
        }
        hubGet.register('/app/ruleBuilder20Json/998') { params ->
            json([name: state998.name, rulePaused: state998.rulePaused, ruleJson: state998.ruleJson, validationErrors: [], runtimeGraph: null])
        }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-644-t.json'])

        then: 'the hub stored it, but the caller is told the automation is NOT running and why'
        result.success == true
        result.ruleId == 998
        result.activated == false
        result.activationError == 'scheduler unavailable'
        result.note.contains('recreated as app 998')
        result.note.contains('stored but NOT activated')
        result.note.contains(result.activationError)
        !result.note.contains('validationErrors')
    }

    def "restore recreate of a GRAPH snapshot asks for a 2.0 child and replays it untranslated"() {
        given: 'rule 643 is gone; the versioned route yields a graph child at 997'
        def graph = graphDefinition()
        def snapshot = vrbSnapshot(643, [appLabel: 'Graph rule', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graph)])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/643') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/app/ruleBuilder20Json/643') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/643') { params -> '{}' }
        hubGet.register('/installedapp/json/643') { params -> throw new HubHttpException(404) }  // existence probe: gone
        registerVrbParent()
        stubCreateChild(997)
        def state997 = [name: null, rulePaused: false, ruleJson: null]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state997.name = b.name
            state997.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }
        hubGet.register('/app/ruleBuilder20Json/997') { params ->
            json([name: state997.name, rulePaused: state997.rulePaused, ruleJson: state997.ruleJson, validationErrors: []])
        }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-643-t.json'])

        then: 'the 2.0 route was taken and the stored graph replayed node-for-node'
        rawPaths == [CREATE_2_0]
        result.success == true
        result.ruleId == 997
        result.recreated == true
        result.version == '2.0'
        posts.size() == 1
        posts[0].path == '/app/ruleBuilder20Json/997'

        and: 'the snapshot string is sent as captured, not re-serialized'
        new JsonSlurper().parseText(posts[0].body as String).ruleJson == json(graph)
    }

    def "restore writes NOTHING and reports failure when the existence read of the original throws"() {
        given: 'the snapshot is fine; whether app 660 still exists cannot be told'
        enableWrite()
        def snapshot = vrbSnapshot(660, [appLabel: 'Hall light', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/660') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/660') { params -> throw new RuntimeException('socket timeout') }
        registerVrbParent()
        stubCreateChild(661)
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-660-t.json'])

        then: 'no recreate (a second live copy is the failure this prevents), no save, a failure envelope'
        result.success == false
        result.originalRuleId == 660
        result.error.contains('Could not determine whether app 660 still exists')
        result.error.contains('nothing was written')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    def "restore reports failure, not a recreate, when the original is FOUND but its rule read throws"() {
        given:
        enableWrite()
        def snapshot = vrbSnapshot(662, [appLabel: 'Hall light', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/662') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/662') { params -> json([id: 662, name: 'r', type: 'Visual Rule Builder 2.0', disabled: false, user: false]) }
        hubGet.register('/app/ruleBuilder20Json/662') { params -> throw new RuntimeException('status code: 500') }
        registerVrbParent()
        stubCreateChild(663)
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-662-t.json'])

        then:
        result.success == false
        result.error.contains('still exists but could not be read')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    def "restore reports failure, not a recreate, when a VRB-typed original is FOUND but its rule read returns null"() {
        given: 'app 664 exists and is typed a Visual Rule, but neither rule endpoint answers a rule'
        enableWrite()
        def snapshot = vrbSnapshot(664, [appLabel: 'Hall light', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/664') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/664') { params -> json([id: 664, name: 'r', type: 'Visual Rule Builder 2.0', disabled: false, user: false]) }
        hubGet.register('/app/ruleBuilder20Json/664') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/664') { params -> '{}' }
        registerVrbParent()
        stubCreateChild(665)
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-664-t.json'])

        then: 'a read that RETURNED null is as inconclusive as one that threw -- no second live copy'
        result.success == false
        result.error.contains('still exists as a Visual Rule Builder 2.0')
        result.error.contains('nothing was written')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    def "backup capture (graph VRB child) snapshots the document the read resolved when ruleJson is blank beside a graphDocument"() {
        given:
        stubUploads()
        hubGet.register('/installedapp/configure/json/703') { params -> throw new RuntimeException('Vue child -- no classic config page') }
        hubGet.register('/installedapp/statusJson/703') { params -> throw new RuntimeException('no statusJson either') }
        hubGet.register('/app/ruleBuilder20Json/703') { params ->
            json([name: 'Doc first', rulePaused: false, ruleJson: '', graphDocument: graphDefinition(), validationErrors: []])
        }

        when:
        script._rmBackupRuleSnapshot(703, 'pre-delete')

        then: 'the snapshot restores the document, not a blank'
        def snap = parsedUpload()
        snap.vrbFormat == 'graph'
        new JsonSlurper().parseText(snap.vrbRuleJson as String).nodes.size() == graphDefinition().nodes.size()
    }

    def "restore of a graph snapshot whose vrbRuleJson is unparseable fails with a structured error"() {
        given:
        def snapshot = vrbSnapshot(650, [appLabel: 'Broken graph', vrbFormat: 'graph',
                                         vrbRulePaused: false, vrbRuleJson: 'not json {{{'])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/650') { params -> throw new RuntimeException('410 -- rule gone') }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-650-t.json'])

        then:
        result.success == false
        result.originalRuleId == 650
        result.error.contains('captured document is not a JSON object (')
        result.note.contains('hub_set_visual_rule')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    // ==================== restore: pause step and cleanup ====================

    @Unroll
    def "restore in place onto a paused 2.0 rule saves under the paused name, then resumes it (#label)"() {
        given: 'rule 670 is paused now; the snapshot was taken while it ran'
        def snapshot = vrbSnapshot(670, [appLabel: 'Hall light', vrbFormat: 'graph', vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/670') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/670') { params -> json([id: 670, name: 'r', type: 'Visual Rule Builder 2.0', disabled: false, user: false]) }
        def state = [paused: true]
        hubGet.register('/app/ruleBuilder20Json/670') { params ->
            if (state.saved && readFails) throw new RuntimeException('Read timed out')
            json([name: "Drifted <span class='text-red'>(Paused)</span>", rulePaused: state.paused, ruleJson: json(graphDefinition()), validationErrors: [], runtimeGraph: [nodes: []]])
        }
        hubGet.register('/app/ruleBuilderPause/670/false') { params ->
            if (lands) state.paused = false
            if (pauseAnswer == null) throw new RuntimeException('connection reset')
            pauseAnswer
        }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson { path, body -> state.saved = true; [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-670-t.json'])

        then: 'the save goes to the original id under the builder paused name, then the pause endpoint resumes it'
        rawPaths.isEmpty()
        posts.size() == 1
        posts[0].path == '/app/ruleBuilder20Json/670'
        new JsonSlurper().parseText(posts[0].body as String).name == "Hall light <span class='text-red'>(Paused)</span>"
        hubGet.calls.any { it.path == '/app/ruleBuilderPause/670/false' }
        result.recreated == false
        result.activated == true
        result.success == success
        result.paused == paused
        success || result.error.contains(fragment)
        success || result.note.contains("hub_call_rule(action:'resume')")

        where:
        label                     | pauseAnswer                          | lands | readFails | success | paused | fragment
        'confirmed'               | '{"success":true}'                   | true  | false     | true    | false  | null
        'refused'                 | '{"success":false,"message":"nope"}' | false | false     | false   | true   | 'nope'
        'request throws'          | null                                 | false | false     | false   | true   | 'connection reset'
        'unconfirmed, landed'     | '{}'                                 | true  | false     | true    | false  | null
        'unconfirmed, not landed' | '{}'                                 | false | false     | false   | true   | 'still paused'
        'unconfirmed, unreadable' | '{}'                                 | false | true      | false   | true   | 'could not be read: Read timed out'
    }

    @Unroll
    def "a paused backup restored over a running rule pauses it before the document is saved (#label)"() {
        given:
        def snapshot = vrbSnapshot(675, [appLabel: 'Hall light', vrbFormat: 'graph', vrbRulePaused: true, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/675') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/675') { params -> json([id: 675, name: 'r', type: 'Visual Rule Builder 2.0']) }
        hubGet.register('/app/ruleBuilder20Json/675') { params ->
            json([name: 'Drifted', rulePaused: false, ruleJson: json(graphDefinition()), runtimeGraph: [nodes: []]])
        }
        def order = []
        hubGet.register('/app/ruleBuilderPause/675/true') { params -> order << 'pause'; pauseAnswer }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson { path, body -> order << 'save'; [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-675-t.json'])

        then:
        order == expected
        result.success == success
        result.paused == (success ?: null)
        success || (result.error.contains('nope') && result.note.contains('keeps its document'))

        where:
        label     | pauseAnswer                          | success | expected
        'lands'   | '{"success":true}'                   | true    | ['pause', 'save']
        'refused' | '{"success":false,"message":"nope"}' | false   | ['pause']
    }

    @Unroll
    def "an in-place restore that would stop a working rule is undone (#label)"() {
        given: "the backup's document uses a device deleted since"
        def current = graphDefinition()
        current.nodes[3].config.switches = [77]
        def snapshot = vrbSnapshot(676, [appLabel: 'Hall light', vrbFormat: 'graph', vrbRulePaused: pausedBackup, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/676') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/676') { params -> json([id: 676, name: 'r', type: 'Visual Rule Builder 2.0']) }
        boolean pausedNow = false
        hubGet.register('/app/ruleBuilder20Json/676') { params ->
            json([name: 'Current', rulePaused: pausedNow, ruleJson: json(current), runtimeGraph: [nodes: []]])
        }
        def order = []
        hubGet.register('/app/ruleBuilderPause/676/true') { params -> order << 'pause'; pausedNow = true; '{"success":true}' }
        hubGet.register('/app/ruleBuilderPause/676/false') { params -> order << 'resume'; resumeAnswer }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson { path, body ->
            order << 'save'
            posts.size() == 1 ? [success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ["references missing device '59'"]] :
                [success: true, storedSuccessfully: true, activatedSuccessfully: true]
        }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-676-t.json'])

        then:
        order == expected
        result.success == false
        result.restored == true
        result.activated == true
        result.name == 'Current'
        result.previousDefinition == current
        result.error.contains("stored the backup's document but did not activate")
        result.error.contains('missing device')
        result.paused == paused
        result.note.contains('not confirmed running again') == paused
        with(new JsonSlurper().parseText(posts[1].body as String)) {
            name == storedName
            new JsonSlurper().parseText(ruleJson) == current
        }

        where:
        label                     | pausedBackup | resumeAnswer                         | paused | storedName                                       | expected
        'running backup'          | false        | null                                 | false  | 'Current'                                        | ['save', 'save']
        'paused backup'           | true         | '{"success":true}'                   | false  | "Current <span class='text-red'>(Paused)</span>" | ['pause', 'save', 'save', 'resume']
        'paused backup, no resume' | true        | '{"success":false,"message":"nope"}' | true   | "Current <span class='text-red'>(Paused)</span>" | ['pause', 'save', 'save', 'resume']
    }

    @Unroll
    def "a recreated 2.0 rule whose document no longer validates is kept and says why (from a #format backup)"() {
        given:
        def classic = classicDefinition()
        classic.whenNodes << [index: 1, type: 'when', triggerType: 'sampleTrigger']
        def snapshot = vrbSnapshot(677, [appLabel: 'Hall light', vrbFormat: format, vrbRulePaused: false] +
            (format == 'graph' ? [vrbRuleJson: json(graphDefinition())] : [vrbDefinition: classic]))
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/677') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/677') { params -> throw new HubHttpException(404) }
        registerVrbParent()
        stubCreateChild(678)
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: false, validationErrors: ["references missing device '59'"]] }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-677-t.json'])

        then:
        result.success == true
        result.ruleId == 678
        result.activated == false
        result.validationErrors == ["references missing device '59'"]
        result.note.contains('NOT activated: validationErrors names the problems')
        (result.conversionNotes ?: []).size() == notes

        where:
        format    | notes
        'graph'   | 0
        'classic' | 1
    }

    def "a 1.0 backup that cannot be converted writes nothing"() {
        given:
        def snapshot = vrbSnapshot(679, [appLabel: 'Hall light', vrbFormat: 'classic', vrbRulePaused: false,
                                         vrbDefinition: [whenNodes: [[switches: [59]]], thenNodes: []]])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/679') { params -> throw new RuntimeException('410 -- rule gone') }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson()

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-679-t.json'])

        then:
        result.success == false
        result.error.contains('could not be converted to 2.0')
        result.note.contains('Nothing was written')
        rawPaths.isEmpty()
        posts.isEmpty()
    }

    @Unroll
    def "a paused 2.0 rule recreated from its backup is paused before its document is saved (#label)"() {
        given:
        def snapshot = vrbSnapshot(672, [appLabel: 'Hall light', vrbFormat: 'graph', vrbRulePaused: true, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/672') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/672') { params -> '{}' }
        registerVrbParent()
        stubCreateChild(673)
        hubGet.register('/app/ruleBuilderPause/673/true') { params -> pauseAnswer() }
        stubPostJson { path, body -> [success: true, storedSuccessfully: true, activatedSuccessfully: true] }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-672-t.json'])

        then: 'it is paused before the save; a pause that does not take leaves no rule behind'
        hubGet.calls.count { it.path == '/app/ruleBuilderPause/673/true' } == 1
        result.success == success
        success ? (rawPaths == [CREATE_2_0] && result.ruleId == 673 && result.recreated == true && result.paused == true &&
                       new JsonSlurper().parseText(posts[0].body as String).name == "Hall light <span class='text-red'>(Paused)</span>") :
                  (rawPaths == [CREATE_2_0, '/installedapp/forcedelete/673/quiet'] && posts.isEmpty() && !result.containsKey('ruleId') &&
                       result.error.contains(fragment) && result.error.contains('its document was not saved'))

        where:
        label     | success | fragment              | pauseAnswer
        'lands'   | true    | null                  | { '{"success":true}' }
        'refused' | false   | 'nope'                | { '{"success":false,"message":"nope"}' }
        'throws'  | false   | 'Read timed out'      | { throw new RuntimeException('Read timed out') }
    }

    @Unroll
    def "an in-place 2.0 restore whose save #label says so and keeps the rule"() {
        given:
        def snapshot = vrbSnapshot(674, [appLabel: 'Hall light', vrbFormat: 'graph', vrbRulePaused: pausedBackup, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/674') { params -> throw new RuntimeException('Vue child') }
        hubGet.register('/installedapp/json/674') { params -> json([id: 674, name: 'r', type: 'Visual Rule Builder 2.0']) }
        def state = [paused: false]
        hubGet.register('/app/ruleBuilder20Json/674') { params ->
            json([name: 'Drifted', rulePaused: state.paused, ruleJson: json(graphDefinition()), runtimeGraph: [nodes: []]])
        }
        hubGet.register('/app/ruleBuilderPause/674/true') { params -> state.paused = true; '{"success":true}' }
        hubGet.register('/app/ruleBuilderPause/674/false') { params ->
            if (resumes) state.paused = false
            resumes ? '{"success":true}' : '{"success":false,"message":"nope"}'
        }
        stubRawPage('<html>should never be fetched</html>')
        stubPostJson { path, body -> answer() }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-674-t.json'])

        then:
        result.success == false
        result.recreated == false
        result.error.contains(fragment)
        result.note.contains(note)
        rawPaths.isEmpty()
        posts.size() == 1

        and: "a refusal reports the rule as it still is, not the backup's document"
        result.name == name
        !result.containsKey('activated')
        result.paused == paused
        state.paused == paused

        where:
        label                                      | pausedBackup | resumes | paused | name         | note                               | fragment                                                  | answer
        'is refused'                               | false        | true    | false  | 'Drifted'    | 'keeps its name and document'      | 'did not store the restored document: disk full'          | { [success: false, storedSuccessfully: false, activatedSuccessfully: false, storageError: 'disk full'] }
        'is refused after a pause'                 | true         | true    | false  | 'Drifted'    | 'keeps its name and document'      | 'did not store the restored document: document too big'   | { [success: false, storedSuccessfully: false, activatedSuccessfully: false, validationErrors: ['document too big']] }
        'is refused after a pause it cannot undo'  | true         | false   | true   | 'Drifted'    | 'not confirmed running again'      | 'did not store the restored document: disk full'         | { [success: false, storedSuccessfully: false, activatedSuccessfully: false, storageError: 'disk full'] }
        'is lost'                                  | false        | true    | false  | 'Hall light' | 'hub_get_visual_rule(ruleId=674)'  | 'Whether the hub stored the restored document is unknown' | { throw new RuntimeException('Read timed out') }
        'is lost after a pause'                    | true         | true    | true   | 'Hall light' | 'It was paused for the restore'    | 'Whether the hub stored the restored document is unknown' | { throw new RuntimeException('Read timed out') }
    }

    @Unroll
    def "a recreated rule whose restore save #label is deleted again"() {
        given:
        def snapshot = vrbSnapshot(680, [appLabel: 'Graph rule', vrbFormat: 'graph', vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/680') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/680') { params -> throw new HubHttpException(404) }
        hubGet.register('/installedapp/json/681') { params -> throw new HubHttpException(404) }
        registerVrbParent()
        stubCreateChild(681)
        stubPostJson { path, body -> answer() }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-680-t.json'])

        then:
        result.success == false
        result.recreated == false
        !result.containsKey('ruleId')
        result.error.contains(fragment)
        result.note.contains('app 681) was deleted again')
        result.note.contains('Check hub_list_rules before retrying')
        rawPaths == [CREATE_2_0, '/installedapp/forcedelete/681/quiet']

        where:
        label        | fragment                                                  | answer
        'is refused' | 'did not store the restored document: too large'          | { [success: false, storedSuccessfully: false, storageError: 'too large'] }
        'is lost'    | 'Whether the hub stored the restored document is unknown' | { throw new RuntimeException('Read timed out') }
    }

    def "a recreated rule whose cleanup does not delete it is named"() {
        given:
        def snapshot = vrbSnapshot(690, [appLabel: 'Old rule', vrbFormat: 'graph', vrbRulePaused: false, vrbRuleJson: json(graphDefinition())])
        stubDownload(json(snapshot).getBytes('UTF-8'))
        hubGet.register('/installedapp/configure/json/690') { params -> throw new RuntimeException('410 -- rule gone') }
        hubGet.register('/installedapp/json/690') { params -> throw new HubHttpException(404) }
        hubGet.register('/installedapp/json/691') { params -> json([id: 691, name: '', type: 'Visual Rule Builder 2.0']) }
        registerVrbParent()
        stubCreateChild(691)
        stubPostJson { path, body -> throw new RuntimeException('socket timeout') }

        when:
        def result = script._rmRestoreFromBackup([type: 'rm-rule', fileName: 'mcp-rm-backup-690-t.json'])

        then:
        result.success == false
        !result.containsKey('ruleId')
        result.error.contains('socket timeout')
        result.note.contains('app 691) still exists')
        result.note.contains('Check hub_list_rules before retrying')
        rawPaths == [CREATE_2_0, '/installedapp/forcedelete/691/quiet']
    }
}
