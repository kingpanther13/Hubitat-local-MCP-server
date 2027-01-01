package server

import spock.lang.Shared
import support.TestChildApp
import support.ToolSpecBase

/**
 * A rule restore puts back RM's state-held structure as far as RM's own paths allow. Triggers
 * (capabstrue), actions (actionList) and the condition pool (capabsfalse) live in app state, which
 * the settings replay cannot write: what the live rule has beyond the snapshot is removed, what it
 * lacks is named, and the restore never reports success over either. A device deleted since the
 * backup is left out of the replay, since RM's pages stop rendering on a null device.
 */
class RestoreRuleStructureSpec extends ToolSpecBase {

    @Shared TestChildApp serverApp = new TestChildApp(id: 7L, label: 'MCP')
    private List calls

    def setupSpec() { appExecutor.getApp() >> serverApp }

    def setup() {
        settingsMap.enableWrite = true
        calls = []
        script.metaClass._rmRemoveTrigger = { Integer appId, Integer idx -> calls << "trigger ${idx}".toString(); [success: true] }
        script.metaClass._rmDeleteAction = { Integer appId, Integer idx -> calls << "action ${idx}".toString(); [success: true] }
        script.metaClass._rmDeleteExpressionConditions = { Integer appId, Collection ids -> calls << "conditions ${ids}".toString(); ids as List }
        script.metaClass._rmClickAppButton = { Integer appId, String btn, String attr = null, String page = null, Map cache = null -> calls << btn; [status: 200] }
        // A settings-replay restore finishes with the app's page Done.
        script.metaClass._rmSubmitMainPageDone = { Integer appId -> calls << "Done"; [done: true] }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":100,"name":"r"},"children":[]}]}' }
        hubGet.register('/installedapp/configure/json/100/selectActions') { params -> '{"app":{"id":100},"configPage":{"name":"selectActions"},"settings":{}}' }
    }

    private Map snapshotState(Map st) {
        [statusJson: [appSettings: [], appState: st.collect { k, v -> [name: k, value: v] }]]
    }

    private void liveStates(List<Map> states) {
        def queue = new ArrayList(states)
        script.metaClass._rmReadRuleState = { Integer appId -> queue.size() > 1 ? queue.remove(0) : queue[0] }
    }

    def "triggers, actions and conditions the backup did not have are removed"() {
        given:
        def snap = snapshotState(capabstrue: ["1": "A turns on"], actionList: ["1"], capabsfalse: ["1": "Mode is Night"], eval: ["0": [1]])
        liveStates([
            [capabstrue: ["1": "A turns on", "2": "B turns on"], actionList: ["1", "2", "3"], capabsfalse: ["1": "Mode is Night", "4": "X"], eval: ["0": [1]]],
            [capabstrue: ["1": "A turns on"], actionList: ["1"], capabsfalse: ["1": "Mode is Night"], eval: ["0": [1]]]
        ])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        out.removedTriggers == ["2"]
        out.removedActions == ["3", "2"]
        out.removedConditionIds == [4]
        calls == ["trigger 2", "action 3", "action 2", "conditions [4]", "updateRule"]
    }

    def "actions the backup also has go back to its order"() {
        given:
        def moves = []
        def orders = [[2, 1], [1, 2]]
        script.metaClass._rmOrderedActionIndices = { Integer appId -> orders.size() > 1 ? orders.remove(0) : orders[0] }
        script.metaClass._rmMoveAction = { Integer appId, Integer idx, String dir -> moves << [idx, dir]; [success: true] }
        def snap = snapshotState(actionList: ["1", "2"])
        liveStates([[actionList: ["2", "1"]], [actionList: ["1", "2"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        moves == [[1, "up"]]
        calls == ["updateRule"]
    }

    def "an order the moves cannot restore is reported, never as restored"() {
        given:
        script.metaClass._rmOrderedActionIndices = { Integer appId -> [2, 1] }
        script.metaClass._rmMoveAction = { Integer appId, Integer idx, String dir -> [success: false, verifyHint: "not confirmed"] }
        def snap = snapshotState(actionList: ["1", "2"])
        liveStates([[actionList: ["2", "1"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.actionOrder == [live: ["2", "1"], backup: ["1", "2"]]
        out.structureError.contains("not the backup's")
    }

    // Drives the real _rmMoveAction: action 2 of [1, 2, 3] moves up, and each order read runs the next step.
    private Map moveSecondActionUp(Closure readOrder) {
        int reads = 0
        script.metaClass._rmOrderedActionIndices = { Integer appId -> readOrder(++reads) }
        hubGet.register('/installedapp/statusJson/100') { params -> '{"appSettings":[],"appState":[]}' }
        def out = script._rmMoveAction(100, 2, "up")
        return [out: out, reads: reads]
    }

    def "a move whose order changes on a later read is confirmed without a second click"() {
        when: "the read right after the click and the first re-check still show the old order"
        def move = moveSecondActionUp { int read -> read <= 3 ? [1, 2, 3] : [2, 1, 3] }

        then:
        move.out.success == true
        move.out.beforePosition == 1
        move.out.afterPosition == 0
        move.reads == 4
        calls == ["2"]
    }

    @spock.lang.Unroll
    def "a move that cannot be confirmed returns a soft result after one click: #why"() {
        when:
        def move = moveSecondActionUp { int read ->
            if (throwsOnRecheck && read == 3) throw new IOException("relay 504")
            [1, 2, 3]
        }

        then: "at most 8 re-check reads after the ones before and right after the click"
        noExceptionThrown()
        move.out.success == false
        move.out.asyncCommitLikely == true
        move.out.partial == true
        move.out.verifyHint.contains("VERIFY before retrying")
        move.reads == reads
        calls == ["2"]

        where:
        why                        | throwsOnRecheck || reads
        "the order never changes"  | false           || 10
        "a re-check read throws"   | true            || 3
    }

    def "a failed closing updateRule is reported even when nothing extra remains"() {
        given:
        script.metaClass._rmClickAppButton = { Integer appId, String btn, String attr = null, String page = null, Map cache = null ->
            throw new RuntimeException("500")
        }
        def snap = snapshotState(actionList: ["1"], capabsfalse: [:])
        liveStates([[actionList: ["1", "2"], capabsfalse: [:]], [actionList: ["1"], capabsfalse: [:]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.updateRuleFailed == true
        out.removedActions == ["2"]
    }

    def "an extra IF/END-IF pair is removed, last row first"() {
        given: "rows 2 (IF) and 3 (END-IF) were added after the backup"
        script.metaClass._rmOrderedActionIndices = { Integer appId -> [1, 2, 3] }
        def snap = snapshotState(actionList: ["1"])
        liveStates([[actionList: ["1", "2", "3"]], [actionList: ["1"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        calls.findAll { it.startsWith('action') } == ['action 3', 'action 2']
    }

    @spock.lang.Unroll
    def "removing an extra action keeps the condition of the Conditional Trigger with the same number (written back: #lands, delete throws: #fails)"() {
        given: "Rule Machine's delete of action 2 drops trigger 2's condition settings (live)"
        Map stored = ['isCondTrig.2': [name: 'isCondTrig.2', type: 'bool', value: 'true', multiple: false], 'condTrig.2': [name: 'condTrig.2', type: 'enum', value: '1', multiple: false]]
        hubGet.register('/installedapp/settings/100') { params -> groovy.json.JsonOutput.toJson([settings: stored.values()]) }
        and: 'the delete stays pending, so the next render of the Actions page drops them again (live)'
        Integer pending = null
        Closure drop = { if (pending == 2) stored.clear() }
        script.metaClass._rmDeleteAction = { Integer appId, Integer idx -> pending = idx; drop(); if (fails && idx == 2) throw new IllegalStateException('relay 504'); [success: true] }
        Closure actionsPage = { params -> drop(); pending = null; '{"app":{"id":100},"configPage":{"name":"selectActions"},"settings":{}}' }
        hubGet.register('/installedapp/configure/json/100/selectActions', actionsPage)
        List written = []
        script.metaClass._nrWriteSettings = { Long id, List rows ->
            written.addAll(rows*.name)
            if (!lands) return [success: false, error: 'setting rejected']
            rows.each { stored.put(it.name, [name: it.name, type: it.type, value: it.value, multiple: false]) }
            [success: true]
        }
        script.metaClass._rmOrderedActionIndices = { Integer appId -> [1, 2, 3] }
        hubGet.register('/installedapp/statusJson/100') { params -> '{"appSettings":[],"appState":[]}' }
        Map triggers = ['2': 'Switch A turns on']
        def snap = snapshotState(actionList: ["1"], capabstrue: triggers)
        liveStates([[actionList: ["1", "2", "3"], capabstrue: triggers], [actionList: ["1"], capabstrue: triggers]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)
        actionsPage([:])

        then: "action 3 shares no trigger's number, so nothing is written for it"
        stored.keySet() == (lands ? ['isCondTrig.2', 'condTrig.2'] : []) as Set
        written == ['isCondTrig.2', 'condTrig.2']
        out.removedActions == (fails ? ["3"] : ["3", "2"])
        out.structureRestored == lands
        lands || out.structureError.contains("removing action 2 also removed the condition of trigger 2, which has the same number, and it could not be put back: setting rejected (isCondTrig.2, condTrig.2)")

        where:
        lands | fails
        true  | false
        false | false
        true  | true
    }

    @spock.lang.Unroll
    def "an Actions page that does not open after a removal is a problem only for a trigger's condition (shared number: #shared)"() {
        given:
        hubGet.register('/installedapp/settings/100') { params ->
            groovy.json.JsonOutput.toJson([settings: [[name: 'isCondTrig.2', type: 'bool', value: 'true', multiple: false]]])
        }
        hubGet.register('/installedapp/configure/json/100/selectActions') { params -> throw new RuntimeException('page 500') }
        Map triggers = [(shared ? '2' : '5'): 'Switch A turns on']
        liveStates([[actionList: ["1", "2"], capabstrue: triggers], [actionList: ["1"], capabstrue: triggers]])

        when:
        def out = script._rmReconcileRuleStructure(100, snapshotState(actionList: ["1"], capabstrue: triggers))

        then:
        out.removedActions == ["2"]
        out.structureRestored == !shared
        !shared || out.structureError.contains('it could not be put back: page 500')

        where:
        shared << [true, false]
    }

    def "a set removed part way reports the block Rule Machine shows open"() {
        given: "rows 2 (IF) and 3 (END-IF) are extra, and the IF's delete fails after the END-IF went"
        script.metaClass._rmDeleteAction = { Integer appId, Integer idx ->
            if (idx == 2) throw new IllegalStateException("click not accepted")
            [success: true]
        }
        def snap = snapshotState(actionList: ["1"])
        liveStates([[actionList: ["1", "2", "3"]], [actionList: ["1", "2"], inIf: true]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.structuralIssues.any { it.contains('needs END-IF') }
        out.structureError.contains("unbalanced")
    }

    def "a condition the live expression uses is never removed, even when the backup's pool lacks its id"() {
        given: "the expression restore rebuilt the backup's condition 1 in slot 6"
        def snap = snapshotState(capabsfalse: ["1": "Mode is Night"], eval: ["0": [1]])
        liveStates([[capabsfalse: ["6": "Mode is Night"], eval: ["0": [6]]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        calls.isEmpty()
    }

    def "a condition an action's IF uses is never removed"() {
        given:
        def snap = snapshotState(capabsfalse: ["1": "Mode is Night"], eval: ["0": [1]])
        liveStates([[capabsfalse: ["1": "Mode is Night", "5": "Switch A is on"], eval: ["0": [1], "3": [5]]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        !calls.any { it.startsWith("conditions") }
    }

    def "two extra triggers are both removed"() {
        given:
        def snap = snapshotState(capabstrue: ["1": "A turns on"], capabsfalse: [:])
        liveStates([
            [capabstrue: ["1": "A turns on", "2": "B turns on", "3": "C turns on"], capabsfalse: [:]],
            [capabstrue: ["1": "A turns on"], capabsfalse: [:]]
        ])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == true
        out.removedTriggers as Set == ["2", "3"] as Set
        calls.count { it.startsWith("trigger") } == 2
    }

    def "an extra action RM refuses to remove is reported, never as restored"() {
        given:
        script.metaClass._rmDeleteAction = { Integer appId, Integer idx ->
            calls << "action ${idx}".toString()
            throw new IllegalStateException("removeAction(${idx}) blocked: rule ${appId} has state.editAct=1. RM is not touched.")
        }
        def snap = snapshotState(actionList: ["1"], capabsfalse: [:])
        liveStates([[actionList: ["1", "2"], capabsfalse: [:]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        !out.removedActions
        out.structureError
    }

    def "a trigger or action the backup had and the rule lacks is named, never reported as restored"() {
        given:
        def snap = snapshotState(capabstrue: ["1": "A turns on", "2": "A turns off"], actionList: ["1", "2"])
        liveStates([[capabstrue: ["1": "A turns on"], actionList: ["1"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.missingTriggers == [[index: "2", text: "A turns off"]]
        out.missingActions == ["2"]
        out.structureError.contains("A turns off")
    }

    def "an extra trigger RM refuses to remove is reported"() {
        given:
        script.metaClass._rmRemoveTrigger = { Integer appId, Integer idx -> throw new IllegalStateException("delete did not take") }
        def snap = snapshotState(capabstrue: ["1": "A turns on"])
        liveStates([[capabstrue: ["1": "A turns on", "2": "B turns on"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.extraRemaining == [triggers: ["2"]]
        out.structureError.contains("delete did not take")
    }

    def "a rule type whose trigger and condition ids are not whole numbers names what could not be removed"() {
        given: 'the keys a Rule 4.x app holds, where the next trigger is an empty placeholder'
        def snap = snapshotState(capabstrue: ["1.true": "A turns on"], capabsfalse: ["1.false": "A is on"])
        liveStates([[capabstrue: ["1.true": "A turns on", "2.true": "B turns on", "3.true": [:]], capabsfalse: ["1.false": "A is on", "3.false": "C is on"]]])

        when:
        def out = script._rmReconcileRuleStructure(100, snap)

        then:
        out.structureRestored == false
        out.extraRemaining == [triggers: ["2.true", "3.true"], conditions: ["3.false"]]
        out.structureError.contains("trigger 2.true, 3.true: this rule type's triggers and conditions cannot be removed by this tool")
        out.structureError.contains("condition 3.false: this rule type's")
        !out.structureError.contains("For input string")
        calls == []
    }

    def "an unreadable live rule is not reported as matching"() {
        given:
        script.metaClass._rmReadRuleState = { Integer appId -> null }

        expect:
        script._rmReconcileRuleStructure(100, snapshotState(capabstrue: ["1": "A"])).structureRestored == false
    }

    def "a snapshot without app state is not second-guessed"() {
        expect:
        script._rmReconcileRuleStructure(100, [statusJson: [appSettings: []]]) == [:]
    }

    def "expression texts compare without the device's current value"() {
        expect:
        script._rmConditionTexts([capabsfalse: ["1": "Switch A(<span style='color:black'>off</span>) is on"]]) ==
            script._rmConditionTexts([capabsfalse: ["1": "Switch A is on"]])
    }

    def "expression texts keep RM's raw comparators while dropping markup"() {
        expect:
        script._rmConditionTexts([capabsfalse: ["1": "Temp(<b>71</b>) < 70", "2": "Temp <= 80"]]) == ["1": "Temp < 70", "2": "Temp <= 80"]
        script._rmConditionTexts([capabsfalse: ["1": "Temp < 70"]]) != script._rmConditionTexts([capabsfalse: ["1": "Temp > 70"]])
    }

    def "expression texts come from the condition pool only, never the same-numbered trigger"() {
        expect:
        script._rmConditionTexts([capabstrue: ["1": "A turns on"], capabsfalse: ["1": "Mode is Night"]]) == ["1": "Mode is Night"]
    }

    def "_rmDeviceGone: #label"() {
        given:
        hubGet.register('/device/fullJson/55') { params -> if (body instanceof Exception) throw body; body }

        expect:
        script._rmDeviceGone('55', [:]) == gone

        where:
        label                        | body                                      || gone
        'empty object = deleted'     | '{}'                                      || true
        '404 = deleted'              | new RuntimeException('status code: 404, reason phrase: Not Found') || true
        '404 in other text = kept'   | new RuntimeException('read timed out on port 4040, id 404') || false
        'a device = present'         | '{"device":{"id":55}}'                    || false
        'empty answer = kept'        | ''                                        || false
        'other failure = kept'       | new RuntimeException('read timed out')   || false
    }

    def "a rule restore leaves a deleted device out of the replay and says so"() {
        given:
        def written = [:]
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map s, Map schema -> written.putAll(s) }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> [:] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> [:] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        hubGet.register('/device/fullJson/8') { params -> '{"device":{"id":8}}' }
        hubGet.register('/device/fullJson/9') { params -> '{}' }
        def snapshot = [ruleId: 100, appType: "rule_machine",
                        configJson: [configPage: [sections: []], settings: [tDev1: ["8": "A", "9": "B"], rDev_1: ["9": "B"], tstate1: "on"]],
                        statusJson: [appSettings: [[name: "tDev1", type: "capability.switch", multiple: true],
                                                   [name: "rDev_1", type: "capability.switch", multiple: true],
                                                   [name: "tstate1", type: "enum"]]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "mcp-rm-backup-100-x.json"], snapshot)

        then:
        written == [tDev1: ["8"], tstate1: "on"]
        out.partial == true
        out.settingsSkipped.findAll { it.reason.contains("no longer exist") }*.key.sort() == ["rDev_1", "tDev1"]
        out.note.contains("deleted since the backup")
    }

    def "a Basic Rule restore empties the settings it gained after the backup and finishes with Done, never updateRule"() {
        given: "a Basic Rule whose trigger was set after the backup"
        def replays = []
        def posts = []
        def done = []
        def rmPaths = []
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> replays << st }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> posts << body; [status: 200, location: null, data: ''] }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> done << id; [done: true] }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> rmPaths << "expression"; [:] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> rmPaths << "reconcile"; [:] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"name":"mainPage","sections":[]},"settings":{}}' }
        hubGet.register('/installedapp/statusJson/100') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [
                [name: "trigCapab", type: "enum", value: ""], [name: "comments", type: "textarea", value: ""],
                [name: "btnDefault", type: "button", value: ""], [name: "action1", type: "enum", value: ""],
                [name: "trigger", type: "enum", value: "Turns on"],
                [name: "switchDev", type: "capability.switch", multiple: true, value: null, deviceIdsForDeviceList: ["796"]]]])
        }
        def snapshot = [ruleId: 100, appType: "app", appTypeName: "Basic Rule-1.0",
                        configJson: [app: [id: 100, appType: [name: "Basic Rule-1.0"]], configPage: [sections: []], settings: [trigCapab: "", comments: ""]],
                        statusJson: [appSettings: [[name: "trigCapab", type: "enum"], [name: "comments", type: "textarea"]]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then: "the newer keys are emptied, and the empty and button keys are left alone"
        out.settingsCleared == ["switchDev", "trigger"]
        posts.size() == 1
        posts[0]["settings[trigger]"] == ""
        posts[0]["settings[switchDev]"] == ""
        posts[0]["switchDev.multiple"] == "true"
        !posts[0].containsKey("settings[action1]")

        and: "the app is finished with its Done, and no Rule Machine-only step runs"
        done == [100]
        !calls.contains("updateRule")
        rmPaths.isEmpty()
        out.success == true
    }

    def "a Rule Machine restore finishes with its page Done, as every app type does, and keeps its Rule Machine steps"() {
        given:
        def rmPaths = []
        def done = []
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> done << id; [done: true] }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> rmPaths << "expression"; [:] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> rmPaths << "reconcile"; [:] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        def snapshot = [ruleId: 100, appType: "rule_machine", configJson: [configPage: [sections: []], settings: [tstate1: "on"]],
                        statusJson: [appSettings: [[name: "tstate1", type: "enum"]]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        done == [100]
        !calls.contains("updateRule")
        rmPaths == ["expression", "reconcile"]
        !out.containsKey("settingsCleared")
    }

    def "a rule restore whose triggers do not match the backup is NOT reported as success"() {
        given:
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map s, Map schema -> }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> [:] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap ->
            [structureRestored: false, missingTriggers: [[index: "2", text: "A turns off"]], structureError: "the backup's trigger(s) A turns off are not on the rule"]
        }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        def snapshot = [ruleId: 100, appType: "rule_machine", configJson: [configPage: [sections: []], settings: [tstate1: "on"]],
                        statusJson: [appSettings: [[name: "tstate1", type: "enum"]]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "mcp-rm-backup-100-x.json"], snapshot)

        then:
        out.success == false
        out.partial == true
        out.error.contains("triggers/actions do not match the backup")
        out.missingTriggers*.text == ["A turns off"]
    }

    // -------- the hub's export in a backup, and its restore --------

    private Map nativeSnapshot(Map extra = [:]) {
        [ruleId: 100, appType: "rule_machine",
         nativeExport: '{"deviceReplacements":{"8":{"deviceLabel":"A"}},"appReplacements":{"100":{"appLabel":"r"}},"appData":{}}',
         configJson: [app: [id: 100], configPage: [sections: []], settings: [tstate1: "on"]],
         statusJson: [appSettings: [[name: "tstate1", type: "enum"]]]] + extra
    }

    private Map nativeStubs(Map opts = [:]) {
        def rec = [imports: [], deletes: [], keptBackups: [], enables: [], replays: [], recorded: []]
        script.metaClass.toolImportNativeApp = { Map a -> rec.imports << a; opts.importResult ?: [success: true, newAppId: 200, stagedDisabled: [200]] }
        script.metaClass.toolDeleteNativeApp = { Map a -> rec.deletes << a.appId; rec.keptBackups << a.protectedBackupKey; opts.deleteResult ?: [success: true, backup: [backupKey: "rm-rule_100_pre"]] }
        script.metaClass.toolSetAppDisabled = { Map a -> rec.enables << a.appId; opts.disableResult ?: [success: true] }
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> rec.replays << st }
        script.metaClass._rmNativeCopyMismatch = { Integer id, Map snap -> opts.mismatch }
        script.metaClass._rmIsAppDisabled = { Integer id -> opts.liveDisabled == true }
        script.metaClass._rmRecordNativeRestore = { String key, Integer id, boolean keep = false, boolean stopped = false, String left = null -> rec.recorded << [key, id, keep]; rec.recordedStopped = stopped; rec.recordedLeft = left }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> [:] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> [:] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        [100, 200].each { id -> hubGet.register("/installedapp/statusJson/${id}".toString()) { params -> '{"appSettings":[],"appState":[]}' } }
        hubGet.register('/device/fullJson/8') { params -> opts.deviceGone ? '{}' : '{"device":{"id":8}}' }
        return rec
    }

    def "a restore through the hub's import hints at a row left without its block"() {
        given:
        nativeStubs()
        String export = '{"deviceReplacements":{},"appReplacements":{"100":{"appLabel":"r"}},"appData":{"100":{"state":{"actionList":["1"],"actions":{"1":{"method":"getEndRepeat"}}},"appSettings":[]}}}'

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: export), false)

        then:
        out.success == true
        out.restoredVia == "nativeImport"
        out.note.contains("action 1 (END-REP) has no open repeat")
    }

    def "a Button Rule made again keeps the hint its replay gave"() {
        expect:
        script._rmButtonRuleResult([create: [controllerId: '28'], ownReferences: [], stopped: false], [:], [appId: 43], [success: true, note: 'Hint: action 3'], 42, 'k').note.contains('Update anything that referenced rule 42. Hint: action 3')
    }

    def "a restored edit backup says its settings were compared too"() {
        given:
        nativeStubs()
        String export = groovy.json.JsonOutput.toJson([deviceReplacements: [:], appReplacements: ['100': [appTypeNamespace: 'hubitat', appTypeName: 'Rule-5.1', appLabel: 'r', parentAppInstalledAppId: 21]],
            appData: ['100': [state: [actions: [:], actionList: []], appSettings: [], subscriptions: []]]])

        when:
        def out = script._rmRestoreFromBackup([fileName: "mcp-rm-backup-100-x.json"], nativeSnapshot(captureFormat: 'native-rule-edit-v1', nativeExport: export), false, "key")

        then:
        out.success == true
        out.note.contains("Compared with the backup: its triggers, actions, settings and local variables match")
    }

    def "a backup with the hub's export restores as a new app and the old rule is deleted"() {
        given:
        def rec = nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "mcp-rm-backup-100-x.json"], nativeSnapshot(), false, "key")

        then:
        out.success == true
        out.restoredVia == "nativeImport"
        out.ruleId == 200
        out.originalRuleId == 100
        out.recreated == true
        out.replacedRuleBackup == "rm-rule_100_pre"
        out.note.contains("NEW app 200, from the export in the backup")
        out.note.contains("the same triggers and actions, by number; their settings were not compared")
        rec.imports.size() == 1
        rec.imports[0].stageDisabled == true
        rec.imports[0].keySet() == ['jsonContent', 'stageDisabled', 'confirm', '__restoring'] as Set
        rec.deletes == [100]
        rec.keptBackups == ["key"]
        rec.enables == [200]
        rec.replays.isEmpty()
    }

    @spock.lang.Unroll
    def "a restore names each temporary app the hub would not remove (#scenario)"() {
        given: "one left by the import, and one by the backup made before a delete"
        def rec = nativeStubs(importResult: [temporaryApps: [900], note: 'Temporary app 900 ...'] + imported, mismatch: mismatch,
            deleteResult: [success: !deleteFails, backup: [backupKey: 'k', note: 'Temporary app 901 ...']])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == success
        out.note.contains("Temporary app 900, made to run the hub's own call, could not be removed: delete it with hub_delete_native_app(appId=900, force=true).")
        out.note.count('Temporary app 900') == 1
        out.note.contains('Temporary app 901') == (rec.deletes as boolean)

        where:
        scenario           | imported                                                | mismatch  | deleteFails || success
        "restored"         | [success: true, newAppId: 200, stagedDisabled: [200]]   | null      | false       || true
        "old rule kept"    | [success: true, newAppId: 200, stagedDisabled: [200]]   | null      | true        || false
        "copy differs"     | [success: true, newAppId: 200, stagedDisabled: [200]]   | "differs" | false       || false
        "import unclean"   | [success: false, newAppId: 200, error: 'lost']          | null      | false       || false
        "nothing created"  | [success: false, error: 'no app']                       | null      | false       || false
        "copy not found"   | [success: false, partial: true, error: 'not found']     | null      | false       || false
    }

    @spock.lang.Unroll
    def "a rule stopped at backup time is stopped again once its copy is enabled (#scenario)"() {
        given: "the import starts a stopped rule, and a disabled rule cannot be stopped"
        def rec = nativeStubs(liveDisabled: liveOff, deleteResult: [success: !deleteFails, backup: [backupKey: "k"]])
        def order = []
        script.metaClass.toolSetAppDisabled = { Map a -> order << "enable"; [success: !enableFails] }
        script.metaClass._rmToggleStopped = { Integer id, String action ->
            order << action + id
            if (stopError == "threw") throw new IllegalStateException("threw")
            stopError ? [success: false, error: stopError] : [success: true]
        }
        def snapshot = nativeSnapshot(
            nativeExport: groovy.json.JsonOutput.toJson([deviceReplacements: [:], appReplacements: ["100": [appLabel: "r"]], appData: ["100": [state: [stopped: stopped]]]]),
            configJson: [app: [id: 100, disabled: disabled], configPage: [sections: []], settings: [:]])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, false)

        then:
        rec.imports.size() == 1
        order == steps
        out.success == success
        out.partial == (success ? null : true)
        !stopError || out.error.contains("could not be stopped: ${stopError}")
        out.note.contains("may be running: stop it now with hub_call_rule(action='stop')") == (told == "now")
        out.note.contains("once app 200 is enabled, stop it with hub_call_rule(action='stop')") == (told == "later")
        rec.recordedStopped == stopped

        where:
        scenario              | stopped | disabled | liveOff | deleteFails | enableFails | stopError      || steps                 | success | told
        "stopped"             | true    | false    | false   | false       | false       | null           || ["enable", "stop200"] | true    | null
        "not stopped"         | false   | false    | false   | false       | false       | null           || ["enable"]            | true    | null
        "stop failed"         | true    | false    | false   | false       | false       | "click failed" || ["enable", "stop200"] | false   | "now"
        "stop threw"          | true    | false    | false   | false       | false       | "threw"        || ["enable", "stop200"] | false   | "now"
        "was disabled"        | true    | true     | false   | false       | false       | null           || []                    | true    | "later"
        "is disabled now"     | true    | false    | true    | false       | false       | null           || []                    | true    | "later"
        "enable failed"       | true    | false    | false   | false       | true        | null           || ["enable"]            | false   | "later"
        "old rule not deleted" | true   | false    | false   | true        | false       | null           || []                    | false   | "later"
    }

    def "a stopped rule's copy is still stopped when only a child app fails to re-enable"() {
        given:
        def rec = nativeStubs(importResult: [success: true, newAppId: 200, stagedDisabled: [200, 201]])
        def order = []
        script.metaClass.toolSetAppDisabled = { Map a -> order << "enable" + a.appId; [success: a.appId != 201] }
        script.metaClass._rmToggleStopped = { Integer id, String action -> order << action + id; [success: true] }
        def snapshot = nativeSnapshot(
            nativeExport: groovy.json.JsonOutput.toJson([deviceReplacements: [:], appReplacements: ["100": [appLabel: "r"]], appData: ["100": [state: [stopped: true]]]]))

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, false)

        then:
        order == ["enable200", "enable201", "stop200"]
        out.partial == true
        out.note.contains("Re-enable app(s) [201]")
        !out.note.contains("once app 200 is enabled")
    }

    def "an app that was disabled at backup time comes back disabled"() {
        given:
        def rec = nativeStubs()

        when:
        script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(configJson: [app: [id: 100, disabled: true], configPage: [sections: []], settings: [:]]), false)

        then:
        rec.deletes == [100]
        rec.enables.isEmpty()
    }

    def "preserveRuleId restores in place by settings replay"() {
        given:
        def rec = nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), true)

        then:
        out.ruleId == 100
        out.restoredVia == "settingsReplay"
        !out.containsKey("nativeImportSkipped")
        rec.imports.isEmpty()
        rec.deletes.isEmpty()
        rec.replays == [[tstate1: "on"]]
    }

    def "an in-place replay of a backup with an open IF says the block is still open"() {
        given:
        nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"],
            nativeSnapshot(statusJson: [appSettings: [[name: "tstate1", type: "enum"]], appState: [[name: "inIf", value: true]]]), true)

        then:
        out.restoredVia == "settingsReplay"
        out.structuralIssues == ['Rule Machine shows an IF block still open: it needs END-IF']
        out.note.contains('repair what structuralIssues lists')
    }

    def "an in-place replay keeps what the live rule shows beside the backup's open block, and hints at a leftover row in its note"() {
        given:
        nativeStubs()
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap ->
            [structureRestored: false, structureError: 'x', structuralIssues: ['Rule Machine shows a repeat still open: it needs END-REP'], blockHint: 'Hint: action 3']
        }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"],
            nativeSnapshot(statusJson: [appSettings: [[name: "tstate1", type: "enum"]], appState: [[name: "inIf", value: true]]]), true)

        then:
        out.structuralIssues == ['Rule Machine shows a repeat still open: it needs END-REP', 'Rule Machine shows an IF block still open: it needs END-IF']
        out.note.contains('Hint: action 3')
        !out.containsKey('blockHint')
    }

    def "removing an IF the backup lacks hints at the END-IF it leaves"() {
        given:
        def snap = snapshotState(actionList: ["2"])
        liveStates([[actionList: ["1", "2"]], [actionList: ["2"], actions: ['2': [method: 'getEndIf']]]])

        expect:
        script._rmReconcileRuleStructure(100, snap).blockHint.contains('action 2 (END-IF)')
    }

    def "an in-place replay of a password-redacted backup never posts the password and reports it from the live app: #label"() {
        given:
        def rec = nativeStubs()
        def snap = nativeSnapshot(redactedSettings: ['apiKey'],
            statusJson: [appSettings: [[name: "tstate1", type: "enum"], [name: "apiKey", type: "password", value: null]]])
        hubGet.register('/installedapp/statusJson/100') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [[name: "apiKey", type: "password", value: liveValue]]])
        }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snap, true)

        then:
        out.restoredVia == "settingsReplay"
        out.passwordsKept == kept
        out.passwordsToReenter == reenter
        (out.note?.contains("enter them again") ?: false) == (reenter != null)
        rec.replays == [[tstate1: "on"]]

        where:
        label                          | liveValue     | kept       | reenter
        'the app still holds a value'  | 'live-secret' | ['apiKey'] | null
        'the app holds no value'       | ''            | null       | ['apiKey']
    }

    def "a recreate from a password-redacted backup asks for the passwords to be entered again"() {
        given:
        nativeStubs()

        hubGet.register('/installedapp/statusJson/200') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [[name: "apiKey", type: "password", value: null]]])
        }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(redactedSettings: ['apiKey']), false)

        then:
        out.restoredVia == "nativeImport"
        out.passwordsToReenter == ['apiKey']
        !out.containsKey('passwordsKept')
        out.note.contains("Password settings apiKey are not stored in backups")
    }

    def "a password report whose settings cannot be read lists them unverified, never to re-enter: #label"() {
        given:
        hubGet.register('/installedapp/statusJson/100', responder)
        def out = [note: "Restored."]

        when:
        script._rmReportPasswords(out, [redactedSettings: ['apiKey']], 100)

        then:
        out.passwordsUnverified == ['apiKey']
        !out.containsKey('passwordsToReenter')
        !out.containsKey('passwordsKept')
        out.note == "Restored. Password settings apiKey are not stored in backups, and the app's settings could not be read to confirm them (${why}); check them in the app's native page."

        where:
        label                     | responder                                                            | why
        'the status read throws'  | { params -> throw new RuntimeException('statusJson timed out') }      | 'statusJson timed out'
        'it has no settings list' | { params -> '{"appState":[]}' }                                       | 'the read returned no settings list'
    }

    def "clearing settings the backup lacks leaves a redacted password alone"() {
        given:
        hubGet.register('/installedapp/statusJson/100') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [[name: "apiKey", type: "password", value: "live-secret"], [name: "extra", type: "text", value: "x"]]])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> posts << body; [status: 200, data: '{"status":"success"}'] }

        when:
        def cleared = script._rmClearSettingsNotInBackup(100, [msg: "kept"], ['apiKey'])

        then:
        cleared == ['extra']
        !posts.any { it.containsKey('settings[apiKey]') }
    }

    private Map communitySnapshot(Map extra = [:]) {
        [ruleId: 100, appType: "app", appTypeName: "BAT555 Stateful Wizard",
         configJson: [app: [id: 100, appType: [name: "BAT555 Stateful Wizard", namespace: "someDeveloper"]], configPage: [sections: [[input: [[name: "count", type: "number"]]]]], settings: [count: "3"]],
         statusJson: [appSettings: [[name: "count", type: "number", value: "3"]]]] + extra
    }

    private void appGone() {
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("status code: 404, reason phrase: Not Found") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine"},"children":[]},{"data":{"id":22,"type":"Notifications"},"children":[]}]}' }
    }

    def "a deleted user or community app is never recreated as another type: #label"() {
        given:
        nativeStubs()
        appGone()
        def created = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> created << path; [status: 302, location: "/installedapp/configure/200"] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success == false
        out.error.contains("is not one a restore can add")
        out.error.contains("BAT555 Stateful Wizard")
        out.note.contains("a user app with hub_create_app")
        created.isEmpty()

        where:
        label                                  | snapshot
        'snapshot marked as an app'            | communitySnapshot()
        'older snapshot recorded as an RM rule' | communitySnapshot(appType: "rule_machine", appTypeName: null)
    }

    def "a user or community app still restores in place, committing through its Done"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100,"appType":{"name":"BAT555 Stateful Wizard"}},"configPage":{"name":"mainPage","sections":[]},"settings":{}}' }
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map saved, Collection keep = [] -> [] }
        def done = [fail: false]
        script.metaClass._rmSubmitMainPageDone = { Integer id -> if (done.fail) throw new RuntimeException("status code: 500"); [done: true] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], communitySnapshot(), true)

        then:
        out.success == true
        out.restoredVia == "settingsReplay"
        rec.replays == [[count: "3"]]
        !calls.contains("updateRule")

        when: "its closing Done fails"
        done.fail = true
        def failed = script._rmRestoreFromBackup([fileName: "f.json"], communitySnapshot(), true)

        then: "the note points at the app's own form, not hub_set_rule"
        failed.failedStep == "the closing Done"
        failed.note.contains('hub_set_native_app(operation:"form", appId:100')
        !failed.note.contains("hub_set_rule(")
    }

    @spock.lang.Unroll
    def "a classic app's restore is not a success when its closing Done does not commit (page named: #named)"() {
        given:
        nativeStubs()
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map saved, Collection keep = [] -> [] }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: false, reason: "the page kept an error"] }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> [committed: false] }
        hubGet.register('/installedapp/configure/json/100') { params -> groovy.json.JsonOutput.toJson(appPage([label: "x"], named ? "mainPage" : null)) }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], communitySnapshot(), true)

        then:
        out.success == false
        out.partial == true
        out.error.contains(reason)

        where:
        named || reason
        true  || "the page kept an error"
        false || "the hub did not accept the page's Done"
    }

    private List pauserRows() {
        [[name: "actType.1", type: "enum", value: "rulesActs"], [name: "pauseRule.1", type: "enum", multiple: true, value: '["100","55"]'],
         [name: "actType.2", type: "enum", value: "rulesActs"], [name: "stopAct.2", type: "enum", value: "100"],
         [name: "actType.3", type: "enum", value: "delayActs"], [name: "delay.3", type: "enum", value: "100"],
         [name: "logmsg.4", type: "text", value: "100"], [name: "ruleAct.1", type: "enum", value: '["1001"]']]
    }

    def "only the settings of actions on rules that hold the rule's own id are its own references"() {
        expect:
        script._rmOwnIdSettings(pauserRows(), ['100': 200]) == ["pauseRule.1": ["200", "55"], "stopAct.2": "200"]
        script._rmOwnIdSettings([], ['100': 200]) == [:]
    }

    @spock.lang.Unroll
    def "a rule that names itself names its copy after the restore, and a miss stops before the original goes (#scenario)"() {
        given:
        def rec = nativeStubs(liveDisabled: off)
        if (gone) appGone()
        def order = []
        def live = pauserRows()
        script.metaClass._nrHandle = { Long id -> [updateSetting: { String n, Map v -> if (throwsText) throw new IllegalStateException(throwsText); order << [id, n, v]; if (lands) live.find { it.name == n }.value = v.value }] }
        hubGet.register('/installedapp/settings/200') { params -> groovy.json.JsonOutput.toJson([settings: live]) }
        script.metaClass.toolSetAppDisabled = { Map a -> order << "enabled"; [success: true] }
        script.metaClass.toolDeleteNativeApp = { Map a -> order << "deleted ${a.appId}".toString(); [success: true] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(statusJson: [appSettings: pauserRows()]), false)

        then: "the copy is changed while it is still disabled"
        order == (throwsText ? [] : [[200L, "pauseRule.1", [type: "enum", value: ["200", "55"]]], [200L, "stopAct.2", [type: "enum", value: "200"]]]) + after
        out.success == lands
        out.ruleId == (lands ? 200 : 100)
        rec.recorded*.getAt(1) == (lands ? [200] : [])
        out.ownReferencesUpdated == (lands ? ["pauseRule.1", "stopAct.2"] : null)
        lands || (out.partial && out.importedAppId == 200 && out.error.contains(throwsText ?: "the hub kept the old id in pauseRule.1, stopAct.2") && out.note.contains("App 200 is left DISABLED"))
        lands || out.note.contains("rule 100 was not changed") == !gone
        lands || out.note.contains("disable rule 100 so the two never run together") == !gone
        lands || out.note.contains("so disable app 200 again afterwards") == off

        where:
        scenario                      | lands | gone  | off   | throwsText    | after
        'landed'                      | true  | false | false | null          | ["deleted 100", "enabled"]
        'did not land'                | false | false | false | null          | []
        'did not land, disabled now'  | false | false | true  | null          | []
        'did not land, original gone' | false | true  | false | null          | []
        'the write failed'            | false | false | false | "write failed" | []
    }

    // The page of an app that shows the hub's own name and mode fields; it names no page when its preferences hold only sections.
    private Map appPage(Map app, String page = null) {
        [app: [id: 100, version: 1, appType: [name: "BAT555 Stateful Wizard"]] + app, defaultFields: true, modeMap: ["1": "Day", "2": "Evening"],
         configPage: [name: page, install: true, sections: []], settings: [:]]
    }

    @spock.lang.Unroll
    def "an in-place restore of a classic app puts back its name and mode restriction (#scenario)"() {
        given:
        nativeStubs()
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map kept, Collection keep = [] -> [] }
        def live = [label: "Changed", restrictedModes: ["2": "Evening"]]
        def saves = []
        hubGet.register('/installedapp/configure/json/100') { params -> groovy.json.JsonOutput.toJson(appPage(live)) }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen ->
            saves << supplied
            if (lands) { if (supplied.label) live.label = supplied.label; if (supplied.containsKey('mode[mode]')) live.restrictedModes = supplied['mode[mode]'].collectEntries { [(it): it] } }
            [committed: true]
        }
        def snapshot = communitySnapshot()
        snapshot.configJson.app.putAll(saved)

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success == (left == null)
        saves == [posted]
        left == null ? out.note.contains("Put back from the backup: ${restored}.") : (out.partial && out.error.contains(left))

        where:
        scenario               | saved                                              | lands | posted                                        | restored                    | left
        'both'                 | [label: "First", restrictedModes: ["1": "Day"]]    | true  | [label: "First", 'mode[mode]': ["1"]]         | "name and mode restriction" | null
        'no restriction saved' | [label: "Changed"]                                 | true  | ['mode[mode]': []]                            | "mode restriction"          | null
        'a mode is gone'       | [label: "First", restrictedModes: ["9": "Guests"]] | true  | [label: "First"]                              | "name"                      | "mode restriction (backup: mode ids 9; no longer on the hub: 9)"
        'the hub kept its own' | [label: "First", restrictedModes: ["2": "Evening"]] | false | [label: "First"]                            | null                        | "name (backup: 'First')"
    }

    // A classic app whose state says whether it is paused, and whose page may hold the hub's Pause button.
    private Map pausable(Map now, Map opts = [:]) {
        nativeStubs()
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map kept, Collection keep = [] -> [] }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> now.done = true; [done: true] }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> now.saves << supplied; [committed: true] }
        Map button = [element: 'input', name: 'btnDefault', type: 'button', title: 'Pause']
        ['', '/mainPage'].each { sub -> hubGet.register("/installedapp/configure/json/100${sub}".toString()) { params ->
            Map page = appPage([label: now.label + (now.paused ? " <span  class='text-hubitat-danger'>Paused</span>" : '')], 'mainPage')
            if (opts.button) page.configPage.sections = [[input: [button]]]
            groovy.json.JsonOutput.toJson(page)
        } }
        hubGet.register('/installedapp/statusJson/100') { params ->
            if (opts.unread || opts.lostAfterPress && now.presses) throw new IOException('status lost')
            groovy.json.JsonOutput.toJson([appSettings: [], appState: [[name: 'appName', value: now.label], [name: 'paused', value: now.paused]]])
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, int timeout = 420, boolean retry = false ->
            assert path == '/installedapp/btn' && encoded.contains('btnDefault')
            now.presses++
            if (opts.fails) throw new IOException('no answer')
            if (!opts.ignored) now.paused = !now.paused
            [status: 200, data: '{"status":"success"}']
        }
        now
    }

    @spock.lang.Unroll
    def "a classic app comes back paused or running as it was backed up (#scenario)"() {
        given:
        Map now = pausable([label: name, paused: live, saves: [], presses: 0], opts)
        def snapshot = communitySnapshot()
        snapshot.configJson.app.label = name + (was ? " <span  class='text-hubitat-danger'>Paused</span>" : '')
        snapshot.statusJson = (snapshot.statusJson ?: [:]) + [appState: [[name: 'appName', value: name], [name: 'paused', value: was]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then: "the status in the saved name is never put back as part of it"
        out.success == (left == null)
        out.error == (left == null ? null : "Not put back from the backup: ${left}.")
        now.done && now.saves.every { !it }
        now.presses == presses
        (out.partial == true) == (left != null)
        out.note.contains(left ? 'Set what was not put back' : (presses ? "Put back from the backup: ${was ? 'paused' : 'running'} state." : 'Settings restored in place.'))

        where:
        scenario                | name    | was   | live  | opts                          || presses | left
        'paused again'          | 'First' | true  | false | [button: true]                || 1       | null
        'resumed'               | 'First' | false | true  | [button: true]                || 1       | null
        'already paused'        | 'First' | true  | true  | [button: true]                || 0       | null
        'not named yet'         | ''      | true  | false | [button: true]                || 1       | null
        'no Pause button'       | 'First' | true  | false | [:]                           || 0       | 'paused state (the app is running now)'
        'the press did nothing' | 'First' | true  | false | [button: true, ignored: true] || 1       | 'paused state (the app is running now)'
        'the press failed'      | 'First' | false | true  | [button: true, fails: true]   || 1       | 'running state (the app is paused now)'
    }

    @spock.lang.Unroll
    def "a paused state that cannot be read is reported as unread, not guessed (#scenario)"() {
        given:
        Map now = pausable([label: 'First', paused: false, saves: [], presses: 0], [button: true] + opts)
        def snapshot = communitySnapshot()
        snapshot.configJson.app.label = 'First'
        snapshot.statusJson = (snapshot.statusJson ?: [:]) + [appState: was == null ? [] : [[name: 'paused', value: was]]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success == true && !out.error
        now.done && now.presses == presses
        (out.partial == true) == (was != null)
        out.note.contains('whether it is paused now could not be read') == (was != null)
        !out.note.contains('Put back')
        was == null || out.note.contains("was ${was ? 'paused' : 'running'} when it was backed up")

        where:
        scenario                 | was   | opts                   || presses
        'paused in the backup'   | true  | [unread: true]         || 0
        'running in the backup'  | false | [unread: true]         || 0
        'lost after the press'   | true  | [lostAfterPress: true] || 1
        'an app with no Pause'   | null  | [unread: true]         || 0
    }

    private Map roomSnapshot(Map extra = [:]) {
        communitySnapshot([appTypeName: 'Room Occupancy Lighting'] + extra).with { snap ->
            snap.configJson.app.appType = [namespace: 'hubitat', name: 'Room Occupancy Lighting']
            snap.configJson.settings = [offDelayMinutes: '7']
            snap.statusJson = [appSettings: [[name: 'offDelayMinutes', type: 'number', value: '7']], appState: extra.roomless ? [] : [[name: 'roomId', value: 3]]]
            snap
        }
    }

    @spock.lang.Unroll
    def "a deleted room app comes back by turning its room on, then its settings are replayed (#scenario)"() {
        given:
        def rec = nativeStubs()
        appGone()
        List order = []
        script.metaClass._naRoomSwitch = { Object room, Map config -> order << [room, config]; turned }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> order << [id, st]; [:] }
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map kept, Collection keep = [] -> order << [id, 'cleared']; [] }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> [committed: true] }
        hubGet.register('/installedapp/configure/json/200') { params -> order << 'page'; if (unread) throw new IOException('page lost'); '{"app":{"id":200},"configPage":{"sections":[]},"settings":{}}' }

        when:
        Map out
        try { out = script._rmRestoreFromBackup([fileName: "f.json"], roomSnapshot(roomless: roomless), true) }
        catch (IllegalArgumentException refused) { out = [error: refused.message] }

        then: "the page is read first: its first render writes the defaults over anything saved before it"
        (out.success == true) == (error == null)
        order.take(steps.size()) == steps
        order.any { it instanceof List && it[0] == 200 } == (error == null)
        error == null ? out.ruleId == 200 && out.recreated : out.error.contains(error)
        error != 'still off' || out.note.startsWith('The settings in the backup were not restored. Repeat the restore;')

        where:
        scenario               | turned                                     | roomless | unread || steps                                                              | error
        'room was off'         | [success: true, appId: 200]                | false    | false  || [[3, [enabled: true]], 'page', [200, [offDelayMinutes: '7']], [200, 'cleared']] | null
        'room is on already'   | [success: true, changed: false, appId: 50] | false    | false  || [[3, [enabled: true]]]                                             | 'is on in room 3 already, as app 50. Nothing was restored.'
        'the hub refused'      | [success: false, error: 'still off', note: 'Call config again'] | false    | false  || [[3, [enabled: true]]]                                             | 'still off'
        'its page is lost'     | [success: true, appId: 200]                | false    | true   || [[3, [enabled: true]], 'page']                                     | 'its settings were not restored: page lost'
        'the room is not known' | null                                      | true     | false  || []                                                                 | 'does not name its room, so it cannot recreate it. Nothing was created.'
    }

    private Map buttonRuleSnapshot(Map extra = [:]) {
        [ruleId: 100, appType: "button_rule",
         configJson: [app: [id: 100, parentAppId: 90, label: "Btn", appType: [name: "Button Rule-5.1", namespace: "hubitat"]], configPage: [sections: []], settings: [:]],
         statusJson: [installedApp: [id: 100], eventSubscriptions: [], appState: [[name: "actions", value: [:]], [name: "stopped", value: false]],
                      appSettings: [[name: "ButtontDev1", type: "enum", value: "1"], [name: "tstate1", type: "enum", value: "pushed"],
                                    [name: "actType.1", type: "enum", value: "rulesActs"], [name: "stopAct.1", type: "enum", multiple: true, value: '["100"]']]]] + extra
    }

    private Map buttonStubs(Map opts = [:]) {
        def rec = nativeStubs(opts) + [created: [], replayed: []]
        appGone()
        script.metaClass.getAppByAppId = { Long id -> id == 90L && !opts.noController || id == 200L && opts.stays ? [id: id] : null }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 -> rec.deletes << (path =~ /forcedelete\/(\d+)\/quiet/)[0][1].toInteger(); [status: 302] }
        script.metaClass._naCreateButtonRule = { Map a -> rec.created << a; opts.make ?: [success: true, appId: 200L] }
        script.metaClass._rmRestoreNativeEdit = { Map snap, String key ->
            rec.replayed << snap
            if (opts.refuse) throw new IllegalArgumentException(opts.refuse)
            [success: true, type: "rm-rule", ruleId: snap.ruleId as Long, originalRuleId: snap.ruleId as Long, restoredVia: "nativeStateReplay", backup: [backupKey: "x"]]
        }
        rec
    }

    // As hub_restore_backup runs it: the creation and the replay are called from its own method.
    private Map restoreButton(Map snapshot) {
        Map asked = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true, "key")
        assert asked == [recreateButtonRule: 100]
        script._rmRecreateButtonRule(snapshot, 100, "f.json", "key")
    }

    def "a deleted Button Rule is created again by its controller and gets its saved state back"() {
        given:
        def rec = buttonStubs()

        when:
        def out = restoreButton(buttonRuleSnapshot())

        then:
        out.success == true
        out.recreated == true
        out.ruleId == 200L
        out.originalRuleId == 100
        out.controllerId == 90L
        !out.containsKey("backup")
        rec.created == [[controllerId: 90L, buttonNumber: 1, event: "pushed", protectedBackupKey: "key"]]
        rec.recorded == [["key", 200, false]]
        rec.imports.isEmpty()

        and: "the state is replayed into the new rule, whose own reference names it"
        def payload = new groovy.json.JsonSlurper().parseText(rec.replayed[0].nativeExport)
        payload.appData.keySet() == ["200"] as Set
        payload.appReplacements["200"].parentAppInstalledAppId == "90"
        payload.appData["200"].appSettings.find { it.name == "stopAct.1" }.value == '["200"]'
        out.ownReferencesUpdated == ["stopAct.1"]
    }

    @spock.lang.Unroll
    def "a deleted Button Rule that cannot come back leaves nothing behind (#scenario)"() {
        given:
        def rec = buttonStubs(opts)

        when:
        def out = restoreButton(buttonRuleSnapshot())

        then:
        out.success == false
        out.error.contains(error)
        rec.created.size() == created
        rec.deletes == deleted
        rec.recorded.isEmpty()
        !out.containsKey("ruleId")

        where:
        scenario               | opts                                             | error                      | created | deleted
        'controller gone'      | [noController: true]                             | "which no longer exists"   | 0       | []
        'controller refuses'   | [make: [success: false, error: "is disabled"]]   | "is disabled"              | 1       | []
        'state replay refused' | [refuse: "unfinished native rule model"]         | "unfinished native rule"   | 1       | [200]
    }

    @spock.lang.Unroll
    def "a Button Rule restore that leaves something behind says what and how to finish (#scenario)"() {
        given:
        def rec = buttonStubs(opts)
        def snapshot = buttonRuleSnapshot()
        snapshot.configJson.app.disabled = true

        when:
        def out = restoreButton(snapshot)

        then:
        out.success == false
        out.partial == true
        out.error.contains(error)
        out.note.contains(note)
        out.ruleId == ruleId
        rec.recorded.size() == recorded

        where:
        scenario                 | opts                                                                                   | error                   | note                                              | ruleId | recorded
        'unfinished rule stays'  | [refuse: "unfinished native rule model", stays: true]                                  | "unfinished native"     | "200, is still there (the hub accepted the delete, but the rule still exists): delete it"                | 200    | 0
        'cannot be disabled'     | [disableResult: [success: false, error: "still enabled"]]                              | "could not be disabled: still enabled" | "hub_set_app_disabled(appId=200, disabled=true)" | 200 | 1
        'controller half done'   | [make: [success: false, partial: true, error: "event not set", note: "Rule 201 was opened"]] | "event not set"   | "Rule 201 was opened"                             | null   | 0
    }

    def "a Button Rule disabled at backup time comes back disabled"() {
        given:
        def rec = buttonStubs()
        def snapshot = buttonRuleSnapshot()
        snapshot.configJson.app.disabled = true

        when:
        def out = restoreButton(snapshot)

        then:
        out.success == true
        rec.enables == [200]
        rec.recorded == [["key", 200, true]]
        out.note.contains("so it is disabled again")
    }

    def "a rule recreated by settings replay is disabled only after its pages were driven"() {
        given: 'a rule that was paused and disabled when it was backed up'
        nativeStubs()
        appGone()
        List order = []
        hubGet.register('/installedapp/configure/json/200') { params -> '{"app":{"id":200},"configPage":{"sections":[{"input":[{"name":"origLabel","type":"text"}]}]},"settings":{}}' }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> [status: 302, location: "/installedapp/configure/200"] }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: '{"status":"success"}'] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> order << 'structure'; [:] }
        script.metaClass._rmTogglePaused = { Integer id, String action -> order << action; [success: true] }
        script.metaClass.toolSetAppDisabled = { Map args -> order << 'disable'; [success: true] }
        def snapshot = nativeSnapshot(nativeExport: null)
        snapshot.configJson.app = (snapshot.configJson.app ?: [:]) + [disabled: true]
        snapshot.statusJson.appState = [[name: 'paused', value: true]]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        order.last() == 'disable'
        order.contains('pause')
        out.note.contains('so it is disabled again')
    }

    def "a settings-replay recreate of a password-redacted backup asks for the passwords again"() {
        given:
        def rec = nativeStubs()
        appGone()
        hubGet.register('/installedapp/configure/json/200') { params -> '{"app":{"id":200},"configPage":{"sections":[{"input":[{"name":"origLabel","type":"text"}]}]},"settings":{}}' }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> [status: 302, location: "/installedapp/configure/200"] }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: '{"status":"success"}'] }
        hubGet.register('/installedapp/statusJson/200') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [[name: "origLabel", type: "text", value: "r"]]])
        }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: null, redactedSettings: ['apiKey']), true)

        then:
        out.restoredVia == "settingsReplay"
        out.recreated == true
        out.ruleId == 200
        out.passwordsToReenter == ['apiKey']
        !out.containsKey('passwordsKept')
        rec.replays == [[tstate1: "on"]]
    }

    @spock.lang.Unroll
    def "a settings-replay recreate names the parent app it had to add (#scenario)"() {
        given: 'a hub that adds the missing parent as app 88, or already has it as app 21'
        def rec = nativeStubs()
        appGone()
        def removed = [], added = false
        if (!there) hubGet.register('/hub2/appsList') { params -> groovy.json.JsonOutput.toJson(added ? [apps: [[data: [id: 88, type: 'Rule Machine'], children: []]]] :
            [apps: [], systemAppTypes: [[id: 731, name: 'Rule Machine', namespace: 'hubitat']]]) }
        ['', '/mainPage'].each { page -> hubGet.register("/installedapp/configure/json/88${page}".toString()) { params ->
            groovy.json.JsonOutput.toJson([app: [id: 88, installed: installs, version: 1], configPage: [name: 'mainPage', sections: []], settings: [:]]) } }
        hubGet.register('/installedapp/statusJson/88') { params -> '{"appSettings":[],"appState":[]}' }
        script.metaClass.getAppByAppId = { Long id -> breaks == 'page, and the delete does nothing' && id == 200L ? [id: 200] : null }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            if (path.contains('forcedelete')) { removed << (path =~ /(\d+)\/quiet/)[0][1]; return stuck ? [status: 500] : [status: 302, location: '/installedapp/list'] }
            if (path == '/installedapp/create/731') { added = true; return [status: 302, location: '/installedapp/configure/88'] }
            fails ? [status: 500, data: 'no child'] : [status: 302, location: "/installedapp/configure/200"]
        }
        hubGet.register('/installedapp/configure/json/200') { params -> if (breaks?.startsWith('page')) throw new IOException('page lost'); '{"app":{"id":200},"configPage":{"sections":[{"input":[{"name":"origLabel","type":"text"}]}]},"settings":{}}' }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: '{"status":"success"}'] }
        hubGet.register('/installedapp/statusJson/200') { params -> groovy.json.JsonOutput.toJson([appSettings: [[name: "origLabel", type: "text", value: "r"]]]) }
        if (breaks == 'replay') script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> throw new IOException('replay lost') }

        when:
        Map out
        try { out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: null), true) }
        catch (IllegalArgumentException refused) { out = [success: false, error: refused.message] }

        then:
        out.success == !error
        out.newParentAppId == named
        !named || breaks || out.note.contains("so the hub has a new one, app ${named}.")
        !error || error.every { out.error.contains(it) }
        out.error?.contains('could not be removed') == (error ? stuck || taken == ['200'] : null)
        removed == taken
        rec.replays.isEmpty() == (error != null)
        !taken.equals(['200']) || (out.partial && out.ruleId == 200 && out.note.startsWith('Delete app 200 with hub_delete_native_app before restoring again.'))

        where:
        scenario                         | there | installs | fails | stuck | breaks   || named | taken         | error
        'added'                          | false | true     | false | false | null     || 88    | []            | null
        'already there'                  | true  | true     | false | false | null     || null  | []            | null
        'refused by the hub'             | false | false    | false | false | null     || null  | ['88']        | ['which the restored app needs: ', 'app.installed=false']
        'refused, and not removed'       | false | false    | false | true  | null     || null  | ['88']        | ['Its new parent app 88 could not be removed: ']
        'the child could not be created' | false | true     | true  | false | null     || null  | ['88']        | ['no child']
        'an old parent is kept'          | true  | true     | true  | false | null     || null  | []            | ['no child']
        "the child's page is lost"       | false | true     | false | false | 'page'   || null  | ['200', '88'] | ['Restore failed during app recreate', 'page lost']
        'its page is lost, and it stays' | false | true     | false | true  | 'page'   || 88    | ['200']       | ['page lost', 'app 200 could not be removed']
        'its page is lost, and it is still there' | true | true | false | false | 'page, and the delete does nothing' || null | ['200'] | ['page lost', 'the app still exists']
        'the settings replay fails'      | false | true     | false | false | 'replay' || 88    | []            | ['Restore applied partially', 'replay lost']
    }

    def "a native restore names the parent app its import added"() {
        given:
        nativeStubs(importResult: [success: true, newAppId: 200, newParentAppId: 88, stagedDisabled: [200]])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success && out.newParentAppId == 88
        out.note.contains('Its parent app was gone too, so the hub has a new one, app 88.')
    }

    @spock.lang.Unroll
    def "an in-place restore compares the name without the status the hub shows after it (now #now)"() {
        given: 'a Scene keeps its name in its name setting, and its label also says what state it is in'
        nativeStubs()
        def saves = []
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map kept, Collection keep = [] -> [] }
        hubGet.register('/installedapp/configure/json/100') { params ->
            groovy.json.JsonOutput.toJson(appPage([label: "Movie${now}".toString()]) + [settings: [name: 'Movie']])
        }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> saves << supplied; [committed: true] }
        def snapshot = communitySnapshot()
        snapshot.configJson.app.label = "Movie <span class='text-hubitat-success'>(On)</span>"
        snapshot.configJson.settings = [name: 'Movie']

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success && !out.partial
        saves == [[:]]

        where:
        now << ['', " <span class='text-hubitat-warning'>(Not Set)</span>"]
    }

    def "by default a native backup restores in place"() {
        given:
        def rec = nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot())

        then:
        out.ruleId == 100
        out.restoredVia == "settingsReplay"
        rec.imports.isEmpty()
    }

    def "a copy that does not match the backup is deleted and the old rule kept"() {
        given:
        def rec = nativeStubs(mismatch: "actions [1] vs the backup's [1, 2]")

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false, "key")

        then:
        out.success == false
        out.ruleId == 100
        out.error.contains("does not match")
        rec.deletes == [200]
        rec.keptBackups == ["key"]
        rec.recorded.isEmpty()
        !out.containsKey("importedAppId")
    }

    def "a copy that does not match and cannot be deleted says why"() {
        given:
        nativeStubs(mismatch: "actions [1] vs the backup's [1, 2]", deleteResult: [success: false, hubMessage: "has children"])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.importedAppId == 200
        out.note.contains("left disabled (it could not be deleted: has children); delete it with hub_delete_native_app")
    }

    // Live: a deleted rule's backup from before the Token position was kept restored as a broken copy, deleted with no cause given.
    @spock.lang.Unroll
    def "a mismatched copy of a backup that left a setting out names the setting (#label)"() {
        given:
        def rec = nativeStubs(mismatch: mismatch)
        if (!exists) {
            hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
            hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[{"data":{"id":300,"type":"Rule-5.1","installed":true},"children":[]}]}]}' }
            hubGet.register('/installedapp/configure/json/21') { params -> '{"app":{"id":21},"configPage":{"sections":[]},"childApps":[{"id":300}]}' }
        }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot([redactedSettings: redacted] + (unfinished ? [nativeExport: unfinishedExport()] : [:])), false)

        then:
        out.success == false
        out.error == "The copy made from the backup does not match it: ${mismatch}." + cause
        rec.deletes == deletes
        rec.enables.isEmpty()
        rec.recorded.isEmpty()
        out.partial == partial
        out.importedAppId == kept
        out.note.contains(next)
        and: 'a copy that is gone has nothing left to finish'
        !out.containsKey('structuralIssues') && !out.note.contains('unfinished')

        where:
        label                          | mismatch                  | exists | unfinished | redacted       | cause                                                                                | deletes | partial | kept | next
        'the rule is gone'             | 'app 200 reads as broken' | false  | false      | ['valToken.1'] | ' The backup does not hold the value of valToken.1, which can be why.'               | []      | true    | 200  | 'lets its triggers run, set valToken.1 (a setting'
        'the rule still exists'        | 'app 200 reads as broken' | true   | false      | ['valToken.1'] | ' The backup does not hold the value of valToken.1, which can be why.'               | [200]   | null    | null | 'rule 100 was not changed. Pass preserveRuleId:true'
        'nothing was left out'         | 'app 200 reads as broken' | false  | false      | null           | ''                                                                                   | [200]   | null    | null | 'The copy was deleted.'
        'the copy is not broken'       | 'triggers [] vs [1]'      | false  | false      | ['valToken.1'] | ' The backup does not hold the value of valToken.1, which can be why.'               | [200]   | null    | null | 'The copy was deleted.'
        'the backup was unfinished'    | 'triggers [] vs [1]'      | false  | true       | null           | ''                                                                                   | [200]   | null    | null | 'The copy was deleted.'
    }

    def "the copy is recorded on the backup before the old rule is deleted"() {
        given:
        def rec = nativeStubs()

        when:
        script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false, "rm-rule_100_x")

        then:
        rec.recorded == [["rm-rule_100_x", 200, false]]
        rec.deletes == [100]
    }

    def "a backup already restored returns its copy instead of importing again"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], nativeSnapshot(), false)

        then:
        out.success == true
        out.alreadyRestored == true
        out.ruleId == 200
        rec.imports.isEmpty()
    }

    @spock.lang.Unroll
    def "a retry checks that the copy is disabled only when the backed-up rule was: kept #keep, now #now"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }
        script.metaClass._rmIsAppDisabled = { Integer id -> now }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredKeepDisabled: keep], nativeSnapshot(), false)

        then:
        out.alreadyRestored == true
        out.success == ok
        (out.partial == true) == !ok
        ok || out.note.contains("hub_set_app_disabled(disabled=${keep})")
        rec.imports.isEmpty()

        where:
        keep  | now   || ok
        true  | true  || true
        true  | false || false
        true  | null  || false
        false | false || true
        false | true  || false
        false | null  || false
    }

    def "a retry while the old rule still exists says the backed-up rule was stopped"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"],"actions":{"1":{"method":"getElse"}}}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredKeepStopped: true], nativeSnapshot(), false)

        then:
        out.success == false
        out.error.contains("still exists")
        out.note.contains("once app 200 is enabled, stop it with hub_call_rule(action='stop')")
        !out.note.contains('has no open IF')
        rec.imports.isEmpty()
    }

    def "a deleted rule restores through the hub's import by default"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[{"data":{"id":300,"type":"Rule-5.1","installed":true},"children":[]}]}]}' }
        hubGet.register('/installedapp/configure/json/21') { params -> '{"app":{"id":21},"configPage":{"sections":[]},"childApps":[{"id":300}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot())

        then:
        out.restoredVia == "nativeImport"
        out.ruleId == 200
        !out.note.contains("preserveRuleId")
        rec.imports.size() == 1
        rec.deletes.isEmpty()
        rec.replays.isEmpty()
    }

    // A backup whose Required Expression was left ending in AND.
    private String unfinishedExport(List tokens = ["4", "AND"], Map devices = [:]) {
        groovy.json.JsonOutput.toJson([deviceReplacements: devices, appReplacements: ["100": [appLabel: "r"]], appData: ["100": [
            state: [capabsfalse: ["4": "A is on"], eval: ["0": tokens]], appSettings: [[name: "useST", type: "bool", value: "true"]]]]])
    }

    // With the device gone an older backup would go on to the settings replay.
    @spock.lang.Unroll
    def "an unfinished backup does not replace a rule that is still there (device gone: #deviceGone)"() {
        given:
        def rec = nativeStubs(deviceGone: deviceGone)

        when:
        script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: unfinishedExport(["4", "AND"], ["8": [:]])), false)

        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains("unfinished native rule model (Native expression 0: ")
        refusal.message.contains("nothing was restored")
        rec.imports.isEmpty()
        rec.deletes.isEmpty()
        rec.replays.isEmpty()

        where:
        deviceGone << [false, true]
    }

    // Without a usable export the backup's own App Status state is checked before the settings replay.
    private Map unfinishedStatus(List tokens = ["4", "AND"], boolean rows = false) {
        Map state = [capabsfalse: ["4": "A is on"], eval: ["0": tokens]]
        [nativeExport: null, nativeExportSkipped: "the rule has a Required Expression",
         statusJson: [appState: rows ? state.collect { k, v -> [name: k, value: v] } : state,
                      appSettings: [[name: "useST", type: "bool", value: "true"], [name: "tstate1", type: "enum"]]]]
    }

    @spock.lang.Unroll
    def "an unfinished backup with no export does not overwrite a rule that is still there (#appType, state rows: #rows)"() {
        given:
        def rec = nativeStubs()

        when:
        script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(unfinishedStatus(["4", "AND"], rows) + [appType: appType]), false)

        then:
        def refusal = thrown(IllegalArgumentException)
        refusal.message.contains("unfinished native rule model (Native expression 0: ")
        refusal.message.contains("nothing was restored")
        rec.imports.isEmpty()
        rec.deletes.isEmpty()
        rec.replays.isEmpty()

        where:
        appType        | rows
        "rule_machine" | false
        "rule_machine" | true
        "button_rule"  | false
    }

    def "a finished backup with no export is replayed"() {
        given:
        def rec = nativeStubs()
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(unfinishedStatus(["4"])), false)

        then:
        out.success == true
        out.restoredVia == "settingsReplay"
        !out.containsKey("structuralIssues")
        rec.replays.size() == 1
    }

    def "a finished Required Expression does not stop the replacement"() {
        given:
        def rec = nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: unfinishedExport(tokens)), false)

        then:
        out.success == true
        !out.containsKey("structuralIssues")
        rec.imports.size() == 1

        where:
        tokens << [["4"], []]
    }

    def "a retry hints at a row the copy an earlier restore made still has without its block (stopped when backed up, started since: #started)"() {
        given:
        nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"],"actions":{"1":{"method":"getElse"}},"capabsfalse":{},"eval":{}}' }
        hubGet.register('/installedapp/settings/200') { params -> '{"settings":[]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredKeepStopped: started], nativeSnapshot())

        then:
        out.success == !started && out.alreadyRestored == true
        out.note.contains("If app 200 should not run") == started
        out.note.contains("action 1 (ELSE) has no open IF")
        !out.containsKey("structuralIssues")

        where:
        started << [false, true]
    }

    def "a retry says the copy an earlier restore made is still unfinished"() {
        given:
        def rec = nativeStubs()
        def state = [actionList: [], capabsfalse: ["4": "A is on"], eval: ["0": tokens]]
        hubGet.register('/app/ruleBuilderJson/200') { params -> groovy.json.JsonOutput.toJson(state) }
        hubGet.register('/installedapp/settings/200') { params ->
            if (unread) throw new IllegalStateException("HTTP 500")
            '{"settings":[{"name":"useST","type":"bool","multiple":false,"value":"true"}]}'
        }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], nativeSnapshot(nativeExport: unfinishedExport(), appType: type))

        then:
        out.success == true && out.alreadyRestored == true
        rec.imports.isEmpty()
        out.structuralIssues?.size() == issues
        out.note.contains("repair what structuralIssues lists") == (issues == 1)
        out.note.contains("Whether it is finished could not be read (HTTP 500): check its health with hub_get_rule.") == unread

        where:
        type           | tokens       | unread | issues
        'rule_machine' | ["4", "AND"] | false  | 1
        'rule_machine' | ["4"]        | false  | null
        'rule_machine' | ["4", "AND"] | true   | null
        'button_rule'  | ["4", "AND"] | false  | 1
    }

    def "a deleted rule that was unfinished is recreated and says what to repair"() {
        given:
        nativeStubs()
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[{"data":{"id":300,"type":"Rule-5.1","installed":true},"children":[]}]}]}' }
        hubGet.register('/installedapp/configure/json/21') { params -> '{"app":{"id":21},"configPage":{"sections":[]},"childApps":[{"id":300}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: unfinishedExport()))

        then:
        out.success == true
        out.ruleId == 200
        out.structuralIssues.size() == 1
        out.structuralIssues[0].startsWith("Native expression 0: ")
        out.note.contains("repair what structuralIssues lists")
    }

    def "a deleted rule whose backup already has a copy returns it even when restoring in place"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], nativeSnapshot(), true)

        then:
        out.alreadyRestored == true
        out.ruleId == 200
        rec.imports.isEmpty()
        rec.replays.isEmpty()
    }

    def "a recorded copy that was deleted since is not returned"() {
        given: "the hub answers {} for the deleted copy's id"
        def rec = nativeStubs()
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], nativeSnapshot())

        then:
        !out.alreadyRestored
        out.ruleId == 100
        out.restoredVia == "settingsReplay"
    }

    def "an earlier copy whose enabled state cannot be read is reported, not returned as done"() {
        given:
        def rec = nativeStubs()
        script.metaClass._rmIsAppDisabled = { Integer id -> null }
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], nativeSnapshot())

        then:
        out.success == false
        out.error.contains("not confirmed enabled")
        rec.imports.isEmpty()
    }

    def "an earlier copy left disabled that was meant to run is reported, not returned as done"() {
        given:
        def rec = nativeStubs(liveDisabled: true)
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredKeepDisabled: keep], nativeSnapshot())

        then:
        out.success == success
        out.ruleId == 200
        rec.imports.isEmpty()

        where:
        keep  || success
        false || false
        true  || true
    }

    def "a retry reports a copy of a stopped rule that is not stopped (#scenario)"() {
        given:
        def rec = nativeStubs(liveDisabled: disabled)
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{"actionList":["1"]}' }
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[{"data":{"id":21,"type":"Rule Machine","installed":true},"children":[]}]}' }
        hubGet.register('/installedapp/statusJson/200') { params -> groovy.json.JsonOutput.toJson([appState: appState]) }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredKeepDisabled: keepDisabled, restoredKeepStopped: true], nativeSnapshot())

        then:
        out.success == success
        out.partial == (success ? null : true)
        success || out.error.contains("not confirmed stopped")
        out.note.contains("hub_call_rule(action='stop')") == (disabled || !success)
        rec.imports.isEmpty()

        where:
        scenario           | disabled | keepDisabled | appState                          || success
        "stopped"          | false    | false        | [[name: "stopped", value: true]]  || true
        "running"          | false    | false        | [[name: "stopped", value: false]] || false
        "unreadable"       | false    | false        | null                              || false
        "kept disabled"    | true     | true         | [[name: "stopped", value: false]] || true
        "enabled since"    | false    | true         | [[name: "stopped", value: false]] || false
    }

    @spock.lang.Unroll
    def "a rule disabled before the restore leaves its copy disabled (deleted since: #deleted)"() {
        given: 'a deleted rule was disabled when it was backed up'
        def rec = nativeStubs(liveDisabled: !deleted)
        if (deleted) appGone()
        def snapshot = nativeSnapshot()
        snapshot.configJson.app = (snapshot.configJson.app ?: [:]) + [disabled: deleted]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, deleted)

        then:
        out.success == true
        out.leftDisabled == true
        out.note.contains('It was disabled when it was backed up') == deleted
        rec.enables.isEmpty()
        rec.deletes == (deleted ? [] : [100])

        where:
        deleted << [false, true]
    }

    def "the copy check compares trigger and action ids with the backup"() {
        given:
        hubGet.register('/app/ruleBuilderJson/200') { params -> body }
        def snap = [statusJson: [appState: [[name: "capabstrue", value: ["1": "A on"]], [name: "actionList", value: ["1", "2"]]]]]

        expect:
        (script._rmNativeCopyMismatch(200, snap) == null) == matches

        where:
        body                                                                  || matches
        '{"capabstrue":{"1":"A on"},"actionList":["1","2"],"broken":false}'  || true
        '{"capabstrue":{"1":"A on"},"actionList":["2","1"],"broken":false}'  || false
        '{"capabstrue":{},"actionList":["1","2"]}'                            || false
        '{"capabstrue":{"1":"A on"},"actionList":["1","2"],"broken":true}'   || false
    }

    def "an export that names a deleted device falls back to the settings replay"() {
        given:
        def rec = nativeStubs(deviceGone: true)

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.ruleId == 100
        out.restoredVia == "settingsReplay"
        out.nativeImportSkipped.contains("no longer exist")
        out.note.contains("export in the backup was not used")
        rec.imports.isEmpty()
        rec.replays.size() == 1
    }

    @spock.lang.Unroll
    def "a settings replay of a rule stopped or paused at backup time puts that state back (#scenario)"() {
        given: "the export names a deleted device, so the restore replays settings"
        def rec = nativeStubs(deviceGone: true)
        def toggles = []
        def toggle = { Integer id, String action ->
            toggles << action + id
            if (toggleError == "threw") throw new IllegalStateException("threw")
            toggleError ? [success: false, error: toggleError] : [success: true]
        }
        script.metaClass._rmToggleStopped = toggle
        script.metaClass._rmTogglePaused = toggle
        def snapshot = nativeSnapshot(statusJson: [appSettings: [[name: "tstate1", type: "enum"]], appState: appState])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, false)

        then:
        out.restoredVia == "settingsReplay"
        rec.replays.size() == 1
        toggles == expected
        out.success == !(toggleError && expected)
        out.partial == (toggleError && expected ? true : null)
        expected.every { String t ->
            String action = t - "100", flag = action == "stop" ? "stopped" : "paused"
            !toggleError || (out.error.contains("The rule was ${flag} when it was backed up, and rule 100 could not be ${flag}: ${toggleError}") &&
                out.note.contains("Rule 100 may be running: ${action} it now with hub_call_rule(action='${action}')."))
        }
        toggleError || !out.note.contains("may be running")

        where:
        scenario             | appState                                                          | toggleError    || expected
        "stopped"            | [[name: "stopped", value: true]]                                  | null           || ["stop100"]
        "stopped as text"    | [stopped: "true"]                                                 | null           || ["stop100"]
        "paused"             | [[name: "paused", value: true], [name: "stopped", value: false]]  | null           || ["pause100"]
        "paused as text"     | [paused: "true"]                                                  | null           || ["pause100"]
        "stopped and paused" | [stopped: true, paused: true]                                     | null           || ["stop100", "pause100"]
        "running"            | [[name: "stopped", value: false], [name: "paused", value: false]] | null           || []
        "never stopped"      | []                                                                | null           || []
        "running, toggle off"| []                                                                | "click failed" || []
        "stop failed"        | [[name: "stopped", value: true]]                                  | "click failed" || ["stop100"]
        "stop threw"         | [[name: "stopped", value: true]]                                  | "threw"        || ["stop100"]
        "pause failed"       | [[name: "paused", value: true]]                                   | "click failed" || ["pause100"]
    }

    def "a restore from a backup without an export says why the export was not used"() {
        given:
        def rec = nativeStubs()
        def snapshot = nativeSnapshot(nativeExport: null, nativeExportSkipped: "Hubitat exports nothing for app 100")

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, false)

        then:
        out.restoredVia == "settingsReplay"
        out.nativeImportSkipped == "the backup holds none (Hubitat exports nothing for app 100)"
        out.note.contains("The hub's export in the backup was not used: the backup holds none (Hubitat exports nothing")
        rec.imports.isEmpty()
        rec.replays.size() == 1
    }

    def "an in-place restore asked for by preserveRuleId does not report the missing export"() {
        given:
        nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: null, nativeExportSkipped: "export failed"), true)

        then:
        out.restoredVia == "settingsReplay"
        !out.containsKey("nativeImportSkipped")
    }

    // A backup of a Room Lights app (or, with children, of an app that has some) that holds the hub's export, in an export file's form.
    private Map appSnapshot(Map appData, Map extra = [:]) {
        def types = appData.collectEntries { id, data -> [(id): [appLabel: "App ${id}".toString(), appTypeNamespace: 'hubitat', appTypeName: id == '100' ? 'Room Lights' : 'Button Rule-5.1']] }
        nativeSnapshot([appType: 'app', appTypeName: 'Room Lights', nativeExport: groovy.json.JsonOutput.toJson([deviceReplacements: [:], appReplacements: types, appData: appData]).replace('\\', '\\\\'),
            configJson: [app: [id: 100, appType: [name: 'Room Lights', namespace: 'hubitat']], configPage: [sections: []], settings: [:]]] + extra)
    }

    @spock.lang.Unroll
    def "a Room Lights app comes back by an import of its export, unchanged (deleted: #deleted, keep the id: #keep)"() {
        given:
        def rec = nativeStubs()
        if (deleted) appGone()
        List presses = []
        script.metaClass._nfExecute = { Object[] args -> presses << args }
        def snapshot = appSnapshot(['100': [state: [paused: true, capDevs0: ['8': [dimVal: 20]]], appSettings: [[name: 'roomDevsL', type: 'text', value: '8']]]])
        hubGet.register('/installedapp/statusJson/200') { params -> '{"appSettings":[{"name":"roomDevsL","value":"8"}],"appState":[]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, keep)

        then:
        out.success == true
        !out.containsKey('partial')
        out.ruleId == 200
        out.restoredVia == "nativeImport"
        out.note.contains('every setting is there, with the same devices; other values and the stored state were not compared')
        !out.note.contains('exact copy')
        !out.note.contains('Run Rule actions')
        rec.imports*.jsonContent == [snapshot.nativeExport]
        rec.imports[0].stageDisabled == true
        rec.enables == [200]
        rec.deletes == (deleted ? [] : [100])
        rec.replays.isEmpty()
        presses.isEmpty()

        where:
        deleted | keep
        true    | true
        true    | false
        false   | false
    }

    @spock.lang.Unroll
    def "a deleted app whose copy #scenario gets its settings replayed instead, and the result says so"() {
        given:
        def rec = nativeStubs()
        appGone()
        script.metaClass.getAppByAppId = { Object id -> null }
        hubGet.register('/installedapp/statusJson/200') { params -> if (copy == null) throw new IOException('Read timed out'); copy }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], appSnapshot(['100': [state: [:], appSettings: [[name: 'roomDevsL', type: 'capability.switch', value: null, deviceList: ['8': 'Lamp']], [name: 'unset', type: 'text', value: null]]]]), true)

        then: 'no parent is stubbed, so the replay names why the export was not used'
        rec.imports.size() == 1
        rec.deletes == [200]
        out.success == false
        out.error.contains('its export was not used')
        out.error.contains(why)

        where:
        scenario               | copy                                 || why
        'lost its light'       | '{"appSettings":[{"name":"roomDevsL","deviceList":{"9":"x"}}]}' || "does not have the backup's settings roomDevsL"
        'lacks a setting'      | '{"appSettings":[],"appState":[]}'   || "does not have the backup's settings roomDevsL"
        'cannot be read'       | null                                 || 'could not be read (Read timed out)'
        'has no settings list' | '{}'                                 || 'could not be read'
    }

    @spock.lang.Unroll
    def "child apps that were #scenario come back that way, found by their settings"() {
        given:
        def rec = nativeStubs(importResult: [success: true, newAppId: 200, stagedDisabled: [200, 201, 202, 203]])
        appGone()
        List stops = []
        script.metaClass._rmToggleStopped = { Integer id, String action -> stops << [id, action]; stopWorks ? [success: true] : [success: false, error: 'hub busy'] }
        def rows = { Map values -> values.collect { k, v -> v instanceof Map ? [name: k, type: 'capability.switch', value: null, deviceList: v] : [name: k, type: 'text', value: v] } }
        Map data = ['100': [state: [:], appSettings: []], '99': [state: [stopped: stopped], appSettings: rows(button: '1')],
                    '102': [state: [:], appSettings: rows(button: '1', lamp: ['8': 'Lamp'])], '1000': [state: [:], appSettings: rows(button: '1', notes: 'two\nlines', lamp: ['9': 'Fan'])]]
        boolean twin = scenario == 'with a twin'
        if (twin) data['102'].appSettings = data['1000'].appSettings
        def live = { id, values -> hubGet.register("/installedapp/statusJson/${id}".toString()) { params -> groovy.json.JsonOutput.toJson([appSettings: rows(values) + [name: 'extra', type: 'text', value: 'x']]) } }
        live(201, [button: '1', notes: 'two\nlines', lamp: ['9': 'Fan']])
        live(202, [button: '1', lamp: ['8': 'Lamp']] + (twin ? [notes: 'two\nlines', lamp: ['9': 'Fan']] : [:]))
        live(203, [button: button203])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], appSnapshot(data, [disabledChildApps: disabled]), true)

        then: 'the hub made them in another order: 1000 is 201, 102 is 202 and 99 is 203'
        rec.enables as Set == enabled as Set
        stops == stopCalls
        (rec.recordedLeft ?: '').contains(said) == partial
        out.success == success
        (out.partial == true) == partial
        (out.note + (out.error ?: '')).contains(said)

        where:
        scenario               | disabled | stopped | stopWorks | button203 || enabled              | stopCalls       | success | partial | said
        'running'              | []       | false   | true      | '1'       || [200, 201, 202, 203] | []              | true    | false   | 'as a NEW app 200'
        'disabled'             | ['1000'] | false   | true      | '1'       || [200, 202, 203]      | []              | true    | false   | 'Child app(s) 201 were disabled'
        'stopped'              | []       | true    | true      | '1'       || [200, 201, 202, 203] | [[203, 'stop']] | true    | false   | 'as a NEW app 200'
        'stopped, and will not'| []       | true    | false     | '1'       || [200, 201, 202, 203] | [[203, 'stop']] | false   | true    | 'Child rule(s) 203 (hub busy) were stopped'
        'disabled and stopped' | ['99']   | true    | true      | '1'       || [200, 201, 202]      | []              | true    | false   | "Child rule(s) 203 were stopped: once enabled, stop them with hub_call_rule(action='stop')"
        'with a twin'          | ['1000'] | false   | true      | '1'       || [200]                | []              | true    | true    | "these were disabled or stopped: 'App 1000'"
        'not told apart'       | ['1000'] | true    | true      | '2'       || [200]                | []              | true    | true    | "these were disabled or stopped: 'App 1000', 'App 99'"
    }

    @spock.lang.Unroll
    def "child rules that name each other or their controller name the new ids after a restore (#scenario)"() {
        given:
        def rec = nativeStubs(importResult: [success: true, newAppId: 200, stagedDisabled: [200, 201, 202]])
        appGone()
        List writes = []
        List steps = []
        script.metaClass.toolSetAppDisabled = { Map a -> steps << 'enable'; rec.enables << a.appId; [success: true] }
        def rows = { String n, Map acts -> [[name: 'button', type: 'text', value: n]] + acts.collectMany { k, v -> [[name: "actType.${k.tokenize('.')[1]}".toString(), type: 'enum', value: 'rulesActs'], [name: k, type: 'enum', value: v]] } }
        Map data = ['100': [state: [:], appSettings: []], '101': [state: [:], appSettings: rows('1', ['stopAct.1': '["101","102","7"]'])],
                    '102': [state: [:], appSettings: rows('2', ['pauseRule.1': '["100"]', 'ruleAct.2': '["7"]'])]]
        Map live = ['201': rows(button, ['pauseRule.1': '["100"]', 'ruleAct.2': '["7"]']), '202': rows('1', ['stopAct.1': '["101","102","7"]'])]
        live.each { id, held ->
            hubGet.register("/installedapp/statusJson/${id}".toString()) { params -> groovy.json.JsonOutput.toJson([appSettings: held]) }
            hubGet.register("/installedapp/settings/${id}".toString()) { params -> steps << 'read'; groovy.json.JsonOutput.toJson([settings: held]) }
        }
        script.metaClass._nrHandle = { Long id -> [updateSetting: { String name, Map v -> steps << 'write'; writes << [id, name, v.value]; if (lands) live[id.toString()].find { it.name == name }.value = groovy.json.JsonOutput.toJson(v.value) }] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], appSnapshot(data), true)

        then: 'the hub made them in another order: 101 is 202 and 102 is 201; rule 7 is not in the backup'
        writes as Set == (button == '2' ? [[202L, 'stopAct.1', ['202', '201', '7']], [201L, 'pauseRule.1', ['200']]] : []) as Set
        rec.enables as Set == [200, 201, 202] as Set
        steps.drop(steps.indexOf('enable')).unique() == ['enable']
        out.success == !partial
        (out.partial == true) == partial
        out.note.contains(said)
        (rec.recordedLeft ?: '').contains('may still name its old id') == partial

        where:
        scenario          | button | lands || partial | said
        'told apart'      | '2'    | true  || false   | 'now name its new id, in child rule(s) 202 (stopAct.1), 201 (pauseRule.1).'
        'the hub refuses' | '2'    | false || true    | 'may still name its old id, in child rule(s) 202 (stopAct.1: the hub kept the old id in stopAct.1)'
        'not told apart'  | '3'    | true  || true    | "may still name its old id, in child rule(s) 'App 101', 'App 102'"
    }

    def "a repeat of a restore whose child rule would not stop says so again"() {
        given:
        nativeStubs()
        appGone()
        script.metaClass.getAppByAppId = { Object id -> id.toString() == '200' ? [id: 200] : null }
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{}' }

        when:
        def again = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200, restoredChildrenLeft: ' Stop child rule 203.'], appSnapshot(['100': [state: [:], appSettings: []]]), true)

        then:
        again.alreadyRestored == true
        again.partial == true
        again.note.endsWith('if it is not done yet: Stop child rule 203.')
    }

    @spock.lang.Unroll
    def "an app that still exists is replaced only when the copy has all its children (#scenario)"() {
        given:
        def rec = nativeStubs(importResult: [success: true, newAppId: 200, stagedDisabled: [200, 201]])
        int seen = 0
        List deletes = []
        script.metaClass.toolDeleteNativeApp = { Map args -> deletes << args; deleteWorks ? [success: true, backup: [backupKey: 'k2']] : [success: false, error: 'hub busy'] }
        script.metaClass._rmToggleStopped = { Integer id, String action -> [success: true] }
        if (page == null) hubGet.register('/installedapp/configure/json/100') { params -> if (seen++) throw new IOException('hub busy'); '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        else hubGet.register('/installedapp/configure/json/100') { params -> groovy.json.JsonOutput.toJson([app: [id: 100, label: 'Lights'], configPage: [sections: []], settings: [:]] + page) }
        [101, 105].each { id -> hubGet.register("/installedapp/configure/json/${id}".toString()) { params -> '{"app":{"id":101},"configPage":{"sections":[]},"settings":{}}' } }
        hubGet.register('/installedapp/configure/json/102') { params -> '{"app":{"id":102},"configPage":{"sections":[]},"settings":{},"childDevices":[{"id":46,"name":"Den lamp"}]}' }
        hubGet.register('/installedapp/statusJson/201') { params -> '{"appSettings":[{"name":"button","type":"text","value":"1"}]}' }

        // The copy lacks this action, so its child rule is not told apart.
        List acts = scenario == 'an old id may stay' ? [[name: 'actType.1', type: 'enum', value: 'rulesActs'], [name: 'stopAct.1', type: 'enum', value: '["101"]']] : []

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"],
            appSnapshot(['100': [state: [:], appSettings: []], '101': [state: [stopped: true], appSettings: [[name: 'button', type: 'text', value: '1']] + acts]] + (scenario.contains('device') && page.childApps ? ['102': [state: [:], appSettings: []]] : [:])), false)

        then:
        rec.imports.size() == (imported ? 1 : 0)
        deletes*.appId == (deleted ? [100] : [])
        deletes*.force == (deleted ? [true] : [])
        acts.isEmpty() || (rec.enables == [] && rec.recorded == [] && out.partial && out.importedAppId == 200)
        out.success == (deleted && deleteWorks)
        ((out.error ?: '') + out.note).contains(said)

        where:
        scenario                 | page                                        | deleteWorks || imported | deleted | said
        'it has them'            | [childApps: [[id: 101, label: 'Desk']]]     | true        || true     | true    | 'the old app 100 was deleted'
        'a newer child app'      | [childApps: [[id: 105, label: 'New']]]      | true        || false    | false   | "does not hold: 1 child app(s): 105 'New'"
        'a child device'         | [childDevices: [[id: 45, name: 'Movie']]]   | true        || false    | false   | "does not hold: 1 child device(s): 45 'Movie'"
        "its child app's device" | [childApps: [[id: 102, label: 'Den']]]      | true        || false    | false   | "does not hold: 1 child device(s): 46 'Den lamp'"
        'children unread'        | null                                        | true        || false    | false   | 'child apps or devices that could not be read'
        'the delete fails'       | [childApps: [[id: 101, label: 'Desk']]]     | false       || true     | true    | "Then enable its child app(s) 201 too. Child rule(s) 201 were stopped"
        'an old id may stay'     | [childApps: [[id: 101, label: 'Desk']]]     | true        || true     | false   | "are left DISABLED, and app 100 was not changed"
    }

    @spock.lang.Unroll
    def "a deleted app whose import #scenario"() {
        given:
        def rec = nativeStubs()
        appGone()
        script.metaClass.getAppByAppId = { Object id -> null }
        script.metaClass.toolImportNativeApp = { Map args -> if (thrown) throw new IllegalArgumentException("The hub holds only one 'Room Lights' app. Nothing was created."); [success: false, error: 'Read timed out'] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], appSnapshot(['100': [state: [:], appSettings: []]]), true)

        then: 'no parent is stubbed, so the settings replay stops there and names why the export was not used'
        out.success == false
        out.error.contains(error)
        out.note.contains(note)

        where:
        scenario                                      | thrown || error                                                                            | note
        'is refused gets its settings replayed'       | true   || "(its export was not used: The hub holds only one 'Room Lights' app)"            | 'Add the app again'
        'the hub did not finish is not replayed'      | false  || 'The import of the backup created nothing: Read timed out'                       | 'If it fails again, add the app again'
    }

    @spock.lang.Unroll
    def "an app restored by a settings replay because its light is gone is partial (deleted: #deleted)"() {
        given:
        nativeStubs(deviceGone: true)
        if (deleted) appGone()
        else hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> [status: 302, location: "/installedapp/configure/200"] }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map values, Map schema = null, Map cache = null -> [:] }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> [committed: true] }
        hubGet.register('/installedapp/configure/json/200') { params -> '{"app":{"id":200},"configPage":{"sections":[]},"settings":{}}' }
        def snapshot = appSnapshot(['100': [state: [:], appSettings: []]], [parentTypeName: 'Notifications', nativeExport: '{"deviceReplacements":{"8":{}},"appData":{"100":{}}}'])
        snapshot.configJson.childApps = [[id: 251, label: 'Desk']]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, false)

        then:
        out.restoredVia == 'settingsReplay'
        out.partial == true
        out.nativeImportSkipped.contains('device(s) 8')
        out.note.contains('Only its settings were replayed')
        out.note.contains("which were not restored: 251 'Desk'") == deleted

        where:
        deleted << [true, false]
    }

    def "a restore names child devices and the child apps' secrets the backup lacks, and a repeat makes no second copy"() {
        given:
        def rec = nativeStubs()
        appGone()
        def snapshot = appSnapshot(['100': [state: [:], appSettings: []]], [redactedChildSettings: ['pin (Desk)']])
        snapshot.configJson.childDevices = [[id: 45, name: 'Movie scene']]

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success == true
        out.note.contains("child devices: 45 'Movie scene'")
        out.note.contains("enter them again on those apps' pages: pin (Desk)")

        when: 'the app keeps no state, which reads as {}'
        script.metaClass.getAppByAppId = { Object id -> id.toString() == '200' ? [id: 200] : null }
        hubGet.register('/app/ruleBuilderJson/200') { params -> '{}' }
        def again = script._rmRestoreFromBackup([fileName: "f.json", restoredAppId: 200], snapshot, true)

        then:
        again.success == true
        again.alreadyRestored == true
        again.ruleId == 200
        rec.imports.size() == 1
    }

    @spock.lang.Unroll
    def "a recreated classic app that was #saved.keySet() is reported as it comes back (disable works: #works)"() {
        given:
        nativeStubs()
        appGone()
        Map body = null
        List toggles = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> [status: 302, location: "/installedapp/configure/200"] }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map values, Map schema = null, Map cache = null -> body = script._rmBuildSettingsBody(id, values, schema); [:] }
        script.metaClass._naSave = { Long id, Map context, Map supplied, String from, boolean existing, List ok, List refused, Map seen -> [committed: true] }
        script.metaClass.toolSetAppDisabled = { Map args -> toggles << args; works ? [success: true] : [success: false, error: 'hub busy'] }
        hubGet.register('/installedapp/configure/json/200') { params -> '{"app":{"id":200},"configPage":{"sections":[{"input":[{"name":"origLabel","type":"text"}]}]},"settings":{}}' }
        script.metaClass.hubInternalPostForm = { String path, Map posted, Integer t = 420 -> [status: 200, data: '{"status":"success"}'] }
        def snapshot = nativeSnapshot(appType: "app", appTypeName: "Notifier", parentTypeName: "Notifications", nativeExport: null)
        snapshot.configJson.settings = [modes: ["2"]]
        snapshot.statusJson = [appSettings: [[name: "modes", type: "mode", multiple: true, value: '["2"]']]]
        snapshot.configJson.app = [appType: [name: "Notifier"]] + (saved.disabled ? [disabled: true] : [:])
        ['childApps', 'childDevices'].each { if (saved[it]) snapshot.configJson[it] = saved[it] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        out.success == works
        (out.error == null) == works
        works || out.error == 'App 200 was restored, but it was disabled when it was backed up and could not be disabled: hub busy'
        body['settings[modes]'] == '["2"]'
        toggles == (saved.disabled ? [[appId: 200, disabled: true]] : [])
        (out.partial == true) == partial
        out.note.contains(note)

        where:
        saved                                                      | works | partial | note
        [disabled: true]                                           | true  | true    | 'so it is disabled again'
        [disabled: true]                                           | false | true    | 'hub_set_app_disabled(appId=200, disabled=true). Do not repeat the restore'
        [childApps: [[id: 251, label: "Desk <b>1</b> pushed"]]]    | true  | true    | "were not restored: 251 'Desk 1 pushed'"
        [childDevices: [[id: 45, name: "Movie scene"]]]            | true  | true    | "child devices: 45 'Movie scene'"
        [:]                                                        | true  | true    | "App was deleted; recreated with new id 200 and replayed settings. Only its settings were replayed"
    }

    @spock.lang.Unroll
    def "a deleted app comes back under the parent #how, or is refused (#parent)"() {
        given:
        nativeStubs()
        appGone()
        List created = []
        script.metaClass.getAppByAppId = { Object id -> id?.toString() == '22' && installed ? [id: 22, appType: [name: 'Notifications', namespace: 'hubitat']] : null }
        hubGet.register('/installedapp/configure/json/22') { params -> groovy.json.JsonOutput.toJson([app: [id: 22, label: 'Notifications'], settings: [:], configPage: [name: 'mainPage', title: '', sections: [[title: '',
            body: [[element: 'app', namespace: 'hubitat', appName: 'Notifier', name: 'notifierChild', appId: 22, title: 'Create New Notifier']], input: []]]]]) }
        hubGet.register('/installedapp/configure/json/21') { params -> groovy.json.JsonOutput.toJson([app: [id: 21, label: 'Rule Machine'], settings: [:], configPage: [name: 'mainPage', title: '', sections: []]]) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> created << path; throw new IllegalStateException('stop here') }
        def snapshot = nativeSnapshot(appType: 'app', nativeExport: null)
        snapshot.configJson.app = [id: 100] + app

        when:
        def out = null
        String thrownText = null
        try { out = script._rmRestoreFromBackup([fileName: 'f.json'], snapshot, true) }
        catch (IllegalStateException | IllegalArgumentException e) { thrownText = e.message }

        then:
        (thrownText ?: out.error).contains(said)
        created == (parent ? ["/installedapp/createchild/hubitat/Notifier/parent/${parent}".toString()] : [])

        where:
        how                       | installed | app                                                                              || parent | said
        'its backup names'        | true      | [parentAppId: 22, appType: [name: 'Notifier', namespace: 'hubitat']]             || 22     | 'stop here'
        'whose page offers it'    | false     | [parentAppId: 9, appType: [name: 'Notifier', namespace: 'hubitat']]              || 22     | 'stop here'
        'nothing offers'          | false     | [parentAppId: 9, appType: [name: 'Unknown App', namespace: 'hubitat']]           || null   | "its type 'Unknown App' is not one a restore can add"
        'of a user app'           | true      | [parentAppId: 22, appType: [name: 'Notifier', namespace: 'someDeveloper']]       || null   | "its type 'Notifier' is not one a restore can add"
        'of a backup with no type' | true     | [parentAppId: 22]                                                                || null   | 'does not say what type of app it was'
    }

    def "a deleted app's restore says which parent pages it could not read"() {
        given:
        nativeStubs()
        appGone()
        script.metaClass.getAppByAppId = { Object id -> null }
        hubGet.register('/installedapp/configure/json/22') { params -> throw new IOException('Read timed out') }
        def snapshot = nativeSnapshot(appType: 'app', nativeExport: null)
        snapshot.configJson.app = [id: 100, parentAppId: 9, appType: [name: 'Notifier', namespace: 'hubitat']]

        when:
        def out = script._rmRestoreFromBackup([fileName: 'f.json'], snapshot, true)

        then:
        out.success == false
        out.error.contains("the app that creates 'Notifier' apps was not found")
        out.error.contains('Notifications (Read timed out)')
        out.note.startsWith('Retry the restore')
    }

    def "a rule whose deletion cannot be cleared is refused before anything is imported, pointing at preserveRuleId"() {
        given: "a protected app exists elsewhere, and the app tree that clears the delete cannot be read"
        def rec = nativeStubs()
        atomicStateMap.protectedAppsPolicy = [ids: ['999']]
        hubGet.register('/hub2/appsList') { params -> throw new RuntimeException("timeout") }

        when:
        script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("as a new copy")
        ex.message.contains("preserveRuleId:true")
        rec.imports.isEmpty()
        rec.deletes.isEmpty()
    }

    def "an import that created a copy but failed staging keeps the old rule and never advises a retry over it"() {
        given:
        def rec = nativeStubs(importResult: [success: false, newAppId: 200, error: "could not disable 200", stageFailures: [[appId: 200]]])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: '{"appReplacements":{"100":{"appLabel":"r"}},"appData":{"100":{"state":{"stopped":true}}}}'), false)

        then:
        out.success == false
        out.partial == true
        out.note.contains("The backed-up rule was stopped")
        out.importedAppId == 200
        out.ruleId == 100
        out.stageFailures == [[appId: 200]]
        out.note.contains("NOT deleted")
        out.note.contains("Do not retry")
        rec.deletes.isEmpty()
        rec.enables.isEmpty()
    }

    def "an old-rule delete that throws is reported as a partial restore, never an exception"() {
        given:
        def rec = nativeStubs()
        script.metaClass.toolDeleteNativeApp = { Map a -> throw new RuntimeException("snapshot failed") }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.partial == true
        out.ruleId == 200
        out.error.contains("snapshot failed")
        rec.enables.isEmpty()
    }

    def "a restored copy that will not re-enable says how to re-enable it"() {
        given:
        def rec = nativeStubs()
        script.metaClass.toolSetAppDisabled = { Map a -> [success: false, error: "the hub said no"] }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.partial == true
        out.error.endsWith("could not be re-enabled (200: the hub said no).")
        out.note.contains("hub_set_app_disabled(disabled=false)")
    }

    @spock.lang.Unroll
    def "an import that #how deletes and creates nothing"() {
        given:
        def rec = nativeStubs(importResult: result)

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.error.contains("created nothing")
        out.note.contains("Nothing was created or deleted")
        !out.partial
        rec.deletes.isEmpty()
        rec.replays.isEmpty()

        where:
        how                | result
        "never started"    | [success: false, error: "The installed apps could not be read"]
        "the hub rejected" | [success: false, newAppId: null, error: "The hub created no app from this file: App type not found"]
    }

    def "an import that ran but whose copy was not found never advises a retry"() {
        given:
        def rec = nativeStubs(importResult: [success: false, partial: true, newAppId: null, error: "the new app could not be identified"])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(appLabel: "Porch"), false)

        then:
        out.success == false
        out.partial == true
        out.note.contains("'Porch' may now exist")
        out.note.contains("Do not retry")
        !out.note.contains("Retry,")
        rec.deletes.isEmpty()
    }

    def "an import that throws is treated as possibly having created a copy"() {
        given:
        def rec = nativeStubs()
        script.metaClass.toolImportNativeApp = { Map a -> throw new RuntimeException("import rejected") }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.partial == true
        out.error.contains("import rejected")
        out.note.contains("Do not retry")
        rec.deletes.isEmpty()
    }

    def "a rule that was deleted restores as a copy, with nothing to delete"() {
        given:
        def rec = nativeStubs()
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[]}' }
        hubGet.register('/installedapp/configure/json/21') { params -> '{"app":{"id":21},"configPage":{"sections":[]},"settings":{},"childApps":[{"id":50}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == true
        out.restoredVia == "nativeImport"
        out.ruleId == 200
        rec.deletes.isEmpty()
        !out.note.contains("was deleted")
    }

    def "an import refused before it started says nothing was created"() {
        given: "such as a protected Rule Machine parent"
        def rec = nativeStubs()
        script.metaClass.toolImportNativeApp = { Map a -> throw new IllegalArgumentException("App 21 is protected") }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        !out.containsKey('partial')
        out.error.contains("created nothing: App 21 is protected")
        out.note.contains("Nothing was created or deleted")
        rec.deletes.isEmpty()
    }

    def "a deleted rule whose copy failed staging is told not to retry, never to delete the missing rule"() {
        given:
        def rec = nativeStubs(importResult: [success: false, newAppId: 200, error: "could not disable 200"])
        hubGet.register('/installedapp/configure/json/100') { params -> throw new RuntimeException("404") }
        hubGet.register('/hub2/appsList') { params -> '{"apps":[]}' }
        hubGet.register('/installedapp/configure/json/21') { params -> '{"app":{"id":21},"configPage":{"sections":[]},"settings":{},"childApps":[{"id":50}]}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.partial == true
        out.importedAppId == 200
        out.note.contains("App 200 is the restored rule")
        !out.note.contains("was NOT deleted")
        rec.deletes.isEmpty()
    }

    def "an export that does not parse falls back to the settings replay and says why"() {
        given:
        def rec = nativeStubs()

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(nativeExport: "{not json"), false)

        then:
        rec.imports.isEmpty()
        out.restoredVia == "settingsReplay"
        out.nativeImportSkipped.contains("could not be parsed")
    }

    def "a re-enable that throws after the old rule is gone still names the restored copy"() {
        given:
        def rec = nativeStubs()
        script.metaClass.toolSetAppDisabled = { Map a -> throw new RuntimeException("hub busy") }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.partial == true
        out.ruleId == 200
        rec.deletes == [100]
        out.note.contains("hub_set_app_disabled(disabled=false)")
    }

    def "a condition reconcile removed is not also reported as left over"() {
        given:
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map s, Map schema -> }
        script.metaClass._rmRestoreRequiredExpression = { Integer id, Map snap -> [requiredExpressionRestored: false, requiredExpressionError: "x", leftoverConditionIds: [7, 8]] }
        script.metaClass._rmReconcileRuleStructure = { Integer id, Map snap -> [structureRestored: true, removedConditionIds: [7]] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100},"configPage":{"sections":[]},"settings":{}}' }

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], [ruleId: 100, appType: "rule_machine",
            configJson: [configPage: [sections: []], settings: [:]], statusJson: [appSettings: []]], true)

        then:
        out.leftoverConditionIds == [8]
        out.removedConditionIds == [7]
    }

    def "an old rule that will not delete leaves the copy disabled and says so"() {
        given:
        def rec = nativeStubs(deleteResult: [success: false, hubMessage: "has children"])

        when:
        def out = script._rmRestoreFromBackup([fileName: "f.json"], nativeSnapshot(), false)

        then:
        out.success == false
        out.partial == true
        out.ruleId == 200
        out.error.contains("has children")
        out.note.contains("DISABLED")
        rec.enables.isEmpty()
    }

    def "a rule backup carries the hub's export, with or without a Required Expression"() {
        given:
        def uploads = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads[fn] = new String(b, "UTF-8") }
        def exportCalls = []
        script.metaClass._rmNativeExportForBackup = { Integer id -> exportCalls << id; [json: '{"appReplacements":{}}'] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100,"label":"r","appType":{"namespace":"hubitat","name":"Rule-5.1"}},"configPage":{"sections":[]},"settings":{}}' }
        hubGet.register('/installedapp/statusJson/100') { params ->
            groovy.json.JsonOutput.toJson([appSettings: [], appState: [[name: "eval", value: tokens ? ["0": tokens] : [:]]]])
        }

        when:
        def backup = script._rmBackupRuleSnapshot(100, "pre-test")
        def snap = new groovy.json.JsonSlurper().parseText(uploads.values().first())

        then:
        snap.nativeExport != null
        !backup.containsKey("inPlaceOnly")
        snap.nativeExportSkipped == null
        exportCalls == [100]

        where:
        tokens << [[], [1]]
    }

    def "a rule whose export fails is still backed up, with the reason"() {
        given:
        def uploads = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads[fn] = new String(b, "UTF-8") }
        script.metaClass._rmNativeExportForBackup = { Integer id -> [error: "export failed"] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100,"label":"r","appType":{"namespace":"hubitat","name":"Rule-5.1"}},"configPage":{"sections":[]},"settings":{}}' }
        hubGet.register('/installedapp/statusJson/100') { params -> '{"appSettings":[],"appState":[]}' }

        when:
        def backup = script._rmBackupRuleSnapshot(100, "pre-test")
        def snap = new groovy.json.JsonSlurper().parseText(uploads.values().first())

        then:
        !snap.containsKey("nativeExport")
        snap.nativeExportSkipped == "export failed"
        backup.inPlaceOnly == true
        backup.nativeExportSkipped == "export failed"
    }

    @spock.lang.Unroll
    def "a backup of a #type app holds the hub's export: #exported"() {
        given:
        def uploads = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads[fn] = new String(b, "UTF-8") }
        script.metaClass._rmNativeExportForBackup = { Integer id -> [json: groovy.json.JsonOutput.toJson(export), disabledChildren: ['101']] }
        hubGet.register('/installedapp/configure/json/100') { params -> groovy.json.JsonOutput.toJson([app: [id: 100, label: "r", appType: [name: type, namespace: namespace]], configPage: [sections: []], settings: [:]]) }
        hubGet.register('/installedapp/statusJson/100') { params -> '{"appSettings":[],"appState":[{"name":"roomId","value":3}]}' }

        when:
        def backup = script._rmBackupRuleSnapshot(100, "pre-test")
        def snap = new groovy.json.JsonSlurper().parseText(uploads.values().first())

        then:
        snap.containsKey('nativeExport') == exported
        snap.disabledChildApps == (exported ? ['101'] : null)
        backup.childAppsHeld == (exported ? ['101'] : null)
        !backup.containsKey('settingsOnly')

        where:
        type                      | namespace || exported
        'Room Lights'             | 'hubitat' || true
        'Some Community App'      | 'x'       || true
        'Room Occupancy Lighting' | 'hubitat' || false
        'Button Rule-5.1'         | 'hubitat' || false

        export = [appReplacements: ['100': [:], '101': [:]], appData: ['100': [appSettings: []], '101': [appSettings: []]]]
    }

    @spock.lang.Unroll
    def "an app's export is stored without its secrets, or not at all when one is also #where"() {
        given:
        def uploads = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads[fn] = new String(b, "UTF-8") }
        Map export = [appReplacements: ['100': [appTypeName: 'Broker', appTypeNamespace: 'x'], '101': [appTypeName: 'Kid', appTypeNamespace: 'x', appLabel: 'Desk']],
            appData: ['100': [state: state, appSettings: [[name: 'brokerPw', type: 'password', value: 'hunter42x'], [name: 'note', type: 'text', value: 'hi']]],
                      '101': [state: childState, appSettings: [[name: 'apiKey', type: 'text', value: 'ak-live-2']]]]]
        script.metaClass._rmNativeExportForBackup = { Integer id -> [json: groovy.json.JsonOutput.toJson(export)] }
        hubGet.register('/installedapp/configure/json/100') { params -> '{"app":{"id":100,"label":"r","appType":{"name":"Broker","namespace":"x"}},"configPage":{"sections":[]},"settings":{}}' }
        hubGet.register('/installedapp/statusJson/100') { params -> '{"appSettings":[{"name":"brokerPw","type":"password","value":"hunter42x"}],"appState":[]}' }

        when:
        def backup = script._rmBackupRuleSnapshot(100, "pre-test")
        String text = uploads.values().first()
        def snap = new groovy.json.JsonSlurper().parseText(text)

        then:
        !text.contains('hunter42x')
        !text.contains('ak-live-2')
        (snap.nativeExport != null) == stored
        snap.redactedChildSettings == (stored ? ['apiKey (Desk)'] : null)
        snap.redactedSettings == ['brokerPw']
        (backup.nativeExportSkipped?.contains('keeps a password or other secret outside its settings too') == true) == !stored
        backup.settingsOnly == (stored ? null : true)

        where:
        where                      | state                     | childState                || stored
        'nowhere else'             | [x: 'y']                  | [:]                       || true
        'in its state'             | [login: 'sent hunter42x'] | [:]                       || false
        "in a child app's state"   | [:]                       | [login: 'sent hunter42x'] || false
        "a child's, in its state"  | [login: 'ak-live-2']      | [:]                       || false
        "a child's, in the child's"| [:]                       | [login: 'ak-live-2']      || false
    }
}
