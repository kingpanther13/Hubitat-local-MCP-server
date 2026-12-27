package server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import spock.lang.Shared
import support.TestChildApp
import support.ToolSpecBase

/**
 * Dispatch-level contract for MCP 2026-07-28 request-to-request continuation.
 *
 * A modern slow write reserves its state and runs its first slice in the same
 * request; only work still running at the budget returns an InputRequiredResult.
 * The client echoes requestState with the unchanged original arguments. Each
 * resumed request runs a slice or observes a worker; a terminal response is retained under
 * the same state briefly so a dropped final HTTP response can be replayed without
 * running the write again.
 */
class MrtrContinuationSpec extends ToolSpecBase {

    @Shared private TestChildApp lifecycleApp = new TestChildApp(id: 1L, label: 'MCP')

    def setupSpec() {
        appExecutor.getApp() >> lifecycleApp
    }

    def setup() {
        lifecycleApp.settingsStore.clear()
        stateMap.lastBackupTimestamp = script.now()
        runBackgroundWorkersAtOnce()
    }

    // The compiled script is shared across specs, and a server-side resume sets the field.
    def cleanup() {
        script.callerClient = null
    }

    private List<Map> race(int count, Closure<Map> action) {
        def ready = new CountDownLatch(count)
        def start = new CountDownLatch(1)
        def results = java.util.Collections.synchronizedList([])
        def failures = java.util.Collections.synchronizedList([])
        def threads = (0..<count).collect { int index ->
            Thread.start("mrtr-race-${index}") {
                ready.countDown()
                start.await()
                try { results << action.call(index) }
                catch (Throwable t) { failures << t }
            }
        }
        assert ready.await(5, TimeUnit.SECONDS)
        start.countDown()
        threads*.join(5000)
        assert !threads.any { it.alive }
        assert failures.isEmpty()
        return results as List<Map>
    }

    /** Run these tools in their request, to exercise the in-request slice path the excepted tools take. */
    private void inRequest(List tools) {
        Set base = script._mrtrInRequestTools() as Set
        script.metaClass._mrtrInRequestTools = { -> base + (tools as Set) }
    }

    private Map modernCall(String toolName, Map args, String requestState = null) {
        int id = ++mcpDriver.lastSentId
        def params = [name: toolName, arguments: args]
        if (requestState != null) params.requestState = requestState
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': toolName
        ])
        mcpDriver.pushBody([jsonrpc: '2.0', id: id, method: 'tools/call', params: params])
        script.handleMcpRequest()
        return mcpDriver.parseResponseJson() as Map
    }

    private Map directCall(Object target, int id, String toolName, Map args,
                           String requestState = null) {
        def params = [name: toolName, arguments: args]
        if (requestState != null) params.requestState = requestState
        Map response = target.handleToolsCall([jsonrpc: '2.0', id: id,
            method: 'tools/call', params: params]) as Map
        return mcpDriver.decodeToolCallResponse(response)
    }

    /** First slice succeeds on rule one and pauses with the rest as remainder. */
    private Closure pausingMultiRuleWrite(Closure onCall = null) {
        return { Map a ->
            onCall?.call(a)
            [success: false, partial: true, ruleIds: a.ruleId,
             results: [[success: true, ruleId: a.ruleId[0]]], remainingRuleIds: a.ruleId.drop(1)]
        }
    }

    /** The single retained record's state id, for calls that returned terminal with no wire state. */
    private String onlyStateId() {
        Map records = mrtrRecords() as Map
        assert records.size() == 1
        return records.keySet().first()
    }

    private Map documentArgs(int ruleId, String message = 'worker edit') {
        [operation: 'update', ruleId: ruleId, confirm: true, args: [changes: [[part: 'action', value: [type: 'messageActs',
            subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'textarea', value: message]]]]]]]
    }

    private Map documentResult(Map args) {
        [success: true, ruleId: args.ruleId, results: args.changes.collect { [part: it.part, result: [success: true]] }]
    }

    def "argument canonicalization preserves collision-named data and value types"() {
        given:
        def input = [z: null, fields: ['id', 'label'], nested: [fields: false, class: 0, getClass: []]]

        when:
        def canonical = script._mrtrCanonicalArgs(input)

        then:
        canonical == input
        canonical.keySet().toList() == ['fields', 'nested', 'z']
        canonical.nested.keySet().toList() == ['class', 'fields', 'getClass']
        !canonical.is(input)
        !canonical.nested.is(input.nested)
        input.keySet().toList() == ['z', 'fields', 'nested']
    }

    private String nativeRuleConfig(int appId, String label, int parentAppId, Map settings = [:]) {
        return groovy.json.JsonOutput.toJson([
            app: [id: appId, name: 'Rule-5.1', label: label, trueLabel: label,
                  installed: true, parentAppId: parentAppId,
                  appType: [name: 'Rule-5.1', namespace: 'hubitat']],
            configPage: [name: 'mainPage', title: 'Edit Rule', install: true,
                         error: null, sections: [[title: '', input: []]]],
            settings: settings, childApps: []
        ])
    }

    private String nativeParentConfig(int parentAppId, List<Map> children) {
        return groovy.json.JsonOutput.toJson([
            app: [id: parentAppId, label: 'Rule Machine'],
            configPage: [name: 'mainPage', title: 'RM', install: true,
                         error: null, sections: []],
            settings: [:], childApps: children
        ])
    }

    private String clonerPageState(String action, int index) {
        return groovy.json.JsonOutput.toJson([configPage: [name: 'main', sections: [
            [input: [], body: [[description:
                "<button name='_action_href_name|${action}|${index}'>Go</button>".toString()]]]
        ]]])
    }

    private Map decodeForm(String encoded) {
        if (!encoded) return [:]
        Map decoded = [:]
        encoded.split('&').each { pair ->
            int equalsAt = pair.indexOf('=')
            String key = equalsAt < 0 ? pair : pair.substring(0, equalsAt)
            String value = equalsAt < 0 ? '' : pair.substring(equalsAt + 1)
            decoded[java.net.URLDecoder.decode(key, 'UTF-8')] =
                java.net.URLDecoder.decode(value, 'UTF-8')
        }
        return decoded
    }

    def "round zero dispatches #caseName to the canonical worker"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.useGateways = useGateways
        stateMap.lastBackupTimestamp = 1234567890000L
        def leafArgs = [operation: 'update', ruleId: 782, confirm: true, args: [changes: editShape]]
        def wireArgs = outer == leaf
            ? leafArgs
            : [tool: leaf, args: leafArgs]

        when:
        def response = modernCall(outer, wireArgs)
        String requestState = response.result.requestState

        then: 'round zero schedules the canonical worker without replacing bulk or gateway routing semantics'
        response.error == null
        response.result.resultType == 'input_required'
        requestState instanceof String
        mrtrRecords()[requestState].leafTool == leaf
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']

        where:
        caseName                  | useGateways | outer                     | leaf           | editShape
        'document trigger change' | true        | 'hub_set_rule'            | 'hub_set_rule' | [[part: 'trigger', value: [capability: 'Switch', fields: [[name: 'tDev#', type: 'capability.switch', value: ['11']], [name: 'tstate#', type: 'enum', value: 'on']]]]]
        'document action change'  | true        | 'hub_set_rule'            | 'hub_set_rule' | [[part: 'action', value: [type: 'messageActs', subtype: 'getLogMsg', fields: [[name: 'logmsg.#', type: 'textarea', value: 'worker edit']]]]]
    }

    def "native access cannot outrank the #gateName gate"() {
        given:
        settingsMap.enableWrite = enableWrite
        // This feature exercises the owning gateway's access gates explicitly.
        // Pin it on so the flat CI matrix default cannot turn the request into
        // the distinct disabled-gateway routing case covered above.
        settingsMap.useGateways = true
        settingsMap.enableMandatoryBPS = mandatoryBps
        stateMap.lastBackupTimestamp = backupEpoch
        def leafArgs = documentArgs(778) + [confirm: confirm]
        if (bestPracticeKey != null) leafArgs.bestPracticeKey = bestPracticeKey
        if (backupEpoch == null) {
            hubGet.register('/hub2/localBackups') { params -> '[]' }
        }
        def args = [tool: 'hub_set_rule', args: leafArgs]

        when:
        def response = modernCall('hub_manage_rule_machine', args)

        then:
        response.result != null
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(expected)
        !mcpDriver.parseInner(response).error.toLowerCase().contains('periodic')
        mrtrRecords().isEmpty()
        runInMillisCalls.isEmpty()

        where:
        gateName        | enableWrite | mandatoryBps | backupEpoch    | confirm | bestPracticeKey || expected
        'Write master'  | false       | false        | 1234567890000L | true    | null            || 'Write tools are disabled'
        'mandatory BPS' | true        | true         | 1234567890000L | true    | 'wrong'         || 'Mandatory best-practice acknowledgment'
        'backup freshness' | true     | false        | null           | true    | null            || 'BACKUP REQUIRED'
    }

    def "hub_create_backup without confirm is refused before a write slot is reserved: #label"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = false

        when:
        def response = modernCall('hub_create_backup', leafArgs)

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.startsWith(expected)
        mrtrRecords().isEmpty()
        runInMillisCalls.isEmpty()

        where:
        label           | leafArgs                       || expected
        'a backup'      | [:]                            || 'You must set confirm=true to create a backup'
        'cloudDownload' | [cloudDownload: [path: 'x']]   || 'cloudDownload writes the backup to File Manager'
    }

    def "#leaf returns schema without confirmation or a detached worker"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = false
        when:
        def response = modernCall(leaf, args)
        then:
        response.result.isError != true
        mcpDriver.parseInner(response).confirmRequired == true
        mrtrRecords().isEmpty()
        runInMillisCalls.empty
        where:
        leaf                       | args
        'hub_set_rule' | [operation: 'create', args: [parentId: 28, name: 'Unconfirmed', changes: [[part: 'variable', value: [operation: 'create', name: 'Counter', type: 'integer', value: 0]]]], confirm: false]
        'hub_set_rule'         | [operation: 'form', ruleId: 42, args: [steps: [[kind: 'open']]], confirm: false]
        'hub_set_native_app'   | [operation: 'update', appId: 42, args: [fields: [comments: 'x']]]
        'hub_set_native_app'   | [operation: 'form', appId: 42, args: [steps: [[kind: 'open']]], confirm: false]
    }

    def "hub_set_native_app help is answered inline without a request record or worker"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = false
        when:
        def response = modernCall('hub_set_native_app', [:])
        then:
        response.result.isError != true
        mcpDriver.parseInner(response).operations == ['create', 'update', 'form']
        mrtrRecords().isEmpty()
        runInMillisCalls.empty
    }

    def "a confirmed hub_set_native_app write through its gateway schedules its worker"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = false
        settingsMap.useGateways = true
        stateMap.lastBackupTimestamp = 1234567890000L

        when:
        def response = modernCall('hub_manage_native_rules_and_apps', [tool: 'hub_set_native_app',
            args: [operation: 'update', appId: 779, args: [fields: [comments: 'worker']], confirm: true]])
        String requestState = response.result.requestState

        then:
        response.error == null
        response.result.resultType == 'input_required'
        requestState instanceof String
        mrtrRecords()[requestState].leafTool == 'hub_set_native_app'
        runInMillisCalls.size() == 1
    }

    def "valid #leaf document write schedules its worker"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        stateMap.lastBackupTimestamp = 1234567890000L
        def leafArgs = documentArgs(779, 'document worker')
        def args = (outer == leaf) ? leafArgs : [tool: leaf, args: leafArgs]

        when:
        def response = modernCall(outer, args)
        String requestState = response.result.requestState

        then:
        response.error == null
        response.result.resultType == 'input_required'
        requestState instanceof String
        mrtrRecords()[requestState].leafTool == leaf
        runInMillisCalls.size() == 1

        where:
        outer                              | leaf
        'hub_set_rule'                     | 'hub_set_rule'
        'hub_manage_rule_machine' | 'hub_set_rule'
    }

    def "a multiple-change document remains one detached work item"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        def args = documentArgs(780)
        args.args.changes << [part: 'variable', value: [operation: 'create', name: 'Counter', type: 'integer', value: 0]]

        when:
        def response = modernCall('hub_set_rule', args)
        String requestState = response.result.requestState

        then: 'round zero retains the whole change batch for its worker'
        response.error == null
        response.result.resultType == 'input_required'
        requestState instanceof String
        mrtrRecords()[requestState].leafTool == 'hub_set_rule'
        runInMillisCalls.size() == 1
    }

    def "modern slow write runs its first slice, continues across bounded slices, and replays its terminal result"() {
        given:
        settingsMap.enableWrite = true
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [
                    success: false,
                    partial: true,
                    ruleIds: [11, 12],
                    rmAction: 'stopRule toggle x1',
                    results: [[success: true, ruleId: 11]],
                    remainingRuleIds: [12]
                ]
            }
            return [
                success: true,
                partial: false,
                ruleIds: [12],
                rmAction: 'stopRule toggle x1',
                results: [[success: true, ruleId: 12]]
            ]
        }
        def original = [ruleId: [11, 12], action: 'stop']

        when: 'the first request executes one bounded slice and pauses with a remainder'
        def first = modernCall('hub_call_rule', original)
        String requestState = first.result.requestState

        then:
        first.error == null
        first.result.resultType == 'input_required'
        requestState instanceof String
        requestState.size() >= 24
        !first.result.containsKey('content')
        ranWith.size() == 1
        ranWith[0].ruleId == [11, 12]
        !ranWith[0].containsKey('__mrtr')

        when: 'the resumed request executes only the stored remainder'
        def third = modernCall('hub_call_rule', original, requestState)
        def finalInner = mcpDriver.parseInner(third)

        then:
        third.error == null
        third.result.resultType == 'complete'
        third.result.isError != true
        ranWith.size() == 2
        ranWith[1].ruleId == [12]
        finalInner.success == true
        finalInner.ruleIds == [11, 12]
        finalInner.results*.ruleId == [11, 12]
        finalInner.mrtr.rounds == 2

        when: 'a lost terminal response is retried with the same requestState'
        def replay = modernCall('hub_call_rule', original, requestState)

        then: 'the cached terminal result is returned and the write is not run again'
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).results*.ruleId == [11, 12]
        ranWith.size() == 2
    }

    def "a call_rule continuation sends the un-reached rules ahead of the failed ones"() {
        given: 'slice one fails 11 and pauses before 12'
        settingsMap.enableWrite = true
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [success: false, partial: true, ruleIds: [11, 12], rmAction: 'stopRule toggle x1',
                        results: [[success: false, ruleId: 11, error: 'state read timed out']],
                        failedRuleIds: [11], remainingRuleIds: [12]]
            }
            return [success: true, partial: false, ruleIds: a.ruleId, rmAction: 'stopRule toggle x2',
                    results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        def original = [ruleId: [11, 12], action: 'stop']

        when:
        def first = modernCall('hub_call_rule', original)
        def second = modernCall('hub_call_rule', original, first.result.requestState)

        then: 'a failed rule that eats the next slice too cannot keep 12 from running'
        ranWith[1].ruleId == [12, 11]
        mcpDriver.parseInner(second).success == true
    }

    def "a hub_call_rule run batch continues through requestState and never runs a failed rule again"() {
        given: 'slice one runs 11 (it fails) and pauses before 12 and 13'
        settingsMap.enableWrite = true
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [success: false, partial: false, ruleIds: a.ruleId, rmAction: 'actions x1',
                        results: [[success: false, ruleId: 11, error: 'answer lost']],
                        failedRuleIds: [11], remainingRuleIds: [12, 13],
                        note: 'Budget checkpoint -- re-issue with ruleId=[12, 13] to run the rules not yet reached']
            }
            return [success: true, partial: false, ruleIds: a.ruleId, rmAction: 'actions x2',
                    results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        def original = [ruleId: [11, 12, 13], action: 'actions']

        when:
        def first = modernCall('hub_call_rule', original)
        def terminal = modernCall('hub_call_rule', original, first.result.requestState as String)
        def inner = mcpDriver.parseInner(terminal)

        then: 'the modern client continues instead of being told to re-issue anything'
        first.result.resultType == 'input_required'
        ranWith[1].ruleId == [12, 13]
        inner.results*.ruleId as Set == [11, 12, 13] as Set
        inner.failedRuleIds == [11]
        !inner.containsKey('remainingRuleIds')
        !String.valueOf(inner.note).contains('re-issue')
    }

    def "a device command batch the budget stops continues with only its untried tail"() {
        given: 'the first slice sends one entry and stops before the rest'
        settingsMap.enableWrite = true
        def sent = []
        script.metaClass.toolSendCommand = { deviceId, command, parameters, waitFor = null, commands = null, reqT0 = null, includeState = true ->
            List batch = commands as List
            if (sent.isEmpty()) {
                sent << batch
                return [success: false, count: 1, sentCount: 1, failedCount: 0, stoppedEarly: true,
                        results: [[success: true, deviceId: batch[0].deviceId, command: batch[0].command]],
                        remainingCommands: batch.drop(1),
                        error: 'Stopped after attempting 1 of 3 entries, nearing the relay time budget; the remaining 2 were NOT sent.',
                        note: 'The 1 attempted entries were already dispatched (see results[]); re-send ONLY remainingCommands in a new call.']
            }
            sent << batch
            return [success: true, count: batch.size(), sentCount: batch.size(), failedCount: 0,
                    results: batch.collect { [success: true, deviceId: it.deviceId, command: it.command] }]
        }
        def original = [commands: [[deviceId: '1', command: 'on'], [deviceId: '2', command: 'on'], [deviceId: '3', command: 'on']]]

        when:
        def first = modernCall('hub_call_device_command', original)
        def terminal = modernCall('hub_call_device_command', original, first.result.requestState as String)
        def inner = mcpDriver.parseInner(terminal)

        then: 'only the unsent entries run again, and the result reports the whole batch'
        first.result.resultType == 'input_required'
        sent[1]*.deviceId == ['2', '3']
        inner.success == true
        inner.count == 3 && inner.sentCount == 3 && inner.failedCount == 0
        inner.results*.deviceId == ['1', '2', '3']
        !inner.containsKey('remainingCommands') && !inner.containsKey('stoppedEarly') && !inner.containsKey('note')
    }

    def "a device command that failed in an earlier slice is not sent again and the batch keeps its recovery note"() {
        given: 'entry 1 fails in the first slice, which then stops before the rest'
        settingsMap.enableWrite = true
        def sent = []
        script.metaClass.toolSendCommand = { deviceId, command, parameters, waitFor = null, commands = null, reqT0 = null, includeState = true ->
            List batch = commands as List
            sent << batch
            if (sent.size() == 1) {
                return [success: false, count: 1, sentCount: 0, failedCount: 1, stoppedEarly: true,
                        results: [[success: false, deviceId: batch[0].deviceId, command: batch[0].command, error: 'not found']],
                        remainingCommands: batch.drop(1)]
            }
            return [success: true, count: batch.size(), sentCount: batch.size(), failedCount: 0,
                    results: batch.collect { [success: true, deviceId: it.deviceId, command: it.command] }]
        }
        def original = [commands: [[deviceId: '1', command: 'on'], [deviceId: '2', command: 'on'], [deviceId: '3', command: 'on']]]

        when:
        def first = modernCall('hub_call_device_command', original)
        def inner = mcpDriver.parseInner(modernCall('hub_call_device_command', original, first.result.requestState as String))

        then: 'only the untried entries run again'
        sent[1]*.deviceId == ['2', '3']

        and: 'the merged result reports the failure with the same recovery note a one-request batch gets'
        inner.success == false
        inner.count == 3 && inner.sentCount == 2 && inner.failedCount == 1
        inner.failedDeviceIds == ['1']
        inner.partial == true
        inner.error.startsWith('1 of 3 device command(s) failed')
        inner.note == script._deviceBatchFailureNote()
        !inner.containsKey('remainingCommands')
    }

    def "a legacy device command batch keeps its frozen remainder envelope"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolSendCommand = { deviceId, command, parameters, waitFor = null, commands = null, reqT0 = null, includeState = true ->
            [success: false, stoppedEarly: true, results: [[success: true, deviceId: '1', command: 'on']],
             remainingCommands: (commands as List).drop(1), note: 're-send ONLY remainingCommands in a new call.']
        }

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [commands: [[deviceId: '1', command: 'on'], [deviceId: '2', command: 'on']]])
        def inner = mcpDriver.parseInner(response)

        then: 'no continuation envelope ever reaches a 2025-11-25 client'
        response.result.resultType == null
        !response.result.containsKey('requestState')
        inner.remainingCommands == [[deviceId: '2', command: 'on']]
        !inner.containsKey('mrtr')
    }

    def "a read that runs in its request continues while its fetch is pending"() {
        given: 'with no transport budget hub_get_logs runs in its request and answers in_progress while its Logs page fetch runs'
        int calls = 0
        script.metaClass.toolGetHubLogs = { args ->
            calls++
            calls == 1 ? [status: 'in_progress', tool: 'hub_get_logs', retryable: true,
                          note: 'Some tabs are still loading on the hub. Continue with requestState, or repeat the same call on a legacy client.']
                       : [logs: [[message: 'L']], count: 1]
        }

        when:
        def first = modernCall('hub_get_logs', [mode: 'hub'])
        def done = modernCall('hub_get_logs', [mode: 'hub'], first.result.requestState as String)

        then:
        !script._mrtrReadContinuationActive()
        first.result.resultType == 'input_required'
        mcpDriver.parseInner(done).logs*.message == ['L']
        mcpDriver.parseInner(done).mrtr.continued == true
    }

    def "MRTR records never touch atomicState, and a copy an earlier version stored is dropped"() {
        given: 'an earlier version left records in atomicState; a rule batch pauses once after its first rule'
        settingsMap.enableWrite = true
        atomicStateMap.mrtrRequests = ['mrtr-from-earlier-version-0000000001': [status: 'active', leafTool: 'hub_call_rule',
                                       claimId: 'gone', expiresAt: script.now() + 60000L]]
        script._writeStateCacheInvalidate()
        boolean paused = false
        script.metaClass.toolRunRmRule = { Map a ->
            if (!paused && a.ruleId.size() > 1) {
                paused = true
                return [success: false, partial: true, ruleIds: a.ruleId, results: [[success: true, ruleId: a.ruleId[0]]],
                        remainingRuleIds: a.ruleId.drop(1)]
            }
            [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }]
        }

        when: 'a one-request write and a write that pauses'
        def fast = modernCall('hub_call_rule', [ruleId: [5], action: 'stop'])
        def pausedCall = modernCall('hub_call_rule', [ruleId: [1, 2], action: 'stop'])
        String stateId = pausedCall.result.requestState

        then: 'both are held in memory, the earlier stored copy is gone and nothing new was stored'
        fast.result.resultType == 'complete'
        !mcpDriver.parseInner(fast).containsKey('mrtr')
        mrtrRecords().values().any { it.leafTool == 'hub_call_rule' && it.status == 'terminal' }
        mrtrRecords()[stateId].status == 'active'
        !mrtrRecords().containsKey('mrtr-from-earlier-version-0000000001')
        !atomicStateMap.containsKey('mrtrRequests')

        when: 'the class is reloaded'
        script._writeStateCacheInvalidate()
        def afterReload = modernCall('hub_call_rule', [ruleId: [1, 2], action: 'stop'], stateId)

        then: 'its requestState is refused as expired, not rejoined to a dead record'
        afterReload.error.code == -32602
        afterReload.error.message.contains('Invalid or expired requestState')
    }

    def "a re-queued rule refused before dispatch in a later slice keeps its earlier row, whose click may have landed"() {
        given: "slice one's pause click on 11 lands but its read-back fails; in slice two 11 cannot be looked up, so 12 and 11 are refused unrun"
        settingsMap.enableWrite = true
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [success: false, partial: false, ruleIds: [11, 12], rmAction: 'pause x1',
                        results: [[success: false, ruleId: 11, error: 'the pausRule click was accepted, but the rule\'s paused state then read timed out, not true']],
                        failedRuleIds: [11], remainingRuleIds: [12]]
            }
            return script._rmRunGuardFailure([12, 11], [failure: script._rmLookupFailure([11: 'hub busy']), unreadable: [11: 'hub busy']])
        }
        def original = [ruleId: [11, 12], action: 'pause']

        when:
        def first = modernCall('hub_call_rule', original)
        def terminal = modernCall('hub_call_rule', original, first.result.requestState)
        def inner = mcpDriver.parseInner(terminal)

        then:
        ranWith[1].ruleId == [12, 11]
        inner.success == false
        inner.results*.ruleId == [11, 12]
        inner.results.find { it.ruleId == 11 }.error.contains('click was accepted')
        inner.results.find { it.ruleId == 12 }.dispatched == false
        inner.failedRuleIds as Set == [11, 12] as Set
    }

    def "a re-queued rule that succeeds on retry replaces its earlier failed row"() {
        expect:
        script._mrtrCollapseRuleResults([[success: false, ruleId: 11, error: 'read-back failed'], [success: true, ruleId: 11]]) ==
            [[success: true, ruleId: 11]]
        script._mrtrCollapseRuleResults([[success: false, ruleId: 11, error: 'read-back failed'], [success: false, ruleId: 11, dispatched: false, error: 'Not run']]) ==
            [[success: false, ruleId: 11, error: 'read-back failed']]
    }

    def "a target refusal in a later call_rule slice keeps every rule in the terminal result"() {
        given: 'slice one stops 11; in slice two 13 cannot be looked up, so 12 and 13 are refused unrun'
        settingsMap.enableWrite = true
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [success: false, partial: true, ruleIds: [11, 12, 13], rmAction: 'stopRule toggle x1',
                        results: [[success: true, ruleId: 11]], remainingRuleIds: [12, 13]]
            }
            return script._rmRunGuardFailure([12, 13], [failure: script._rmLookupFailure([13: 'hub busy']), unreadable: [13: 'hub busy']])
        }
        def original = [ruleId: [11, 12, 13], action: 'stop']

        when:
        def first = modernCall('hub_call_rule', original)
        def terminal = modernCall('hub_call_rule', original, first.result.requestState)
        def inner = mcpDriver.parseInner(terminal)

        then:
        terminal.result.isError == true
        inner.success == false
        inner.results*.ruleId == [11, 12, 13]
        inner.results[0].success == true
        inner.failedRuleIds as Set == [12, 13] as Set
        inner.results.find { it.ruleId == 13 }.error.contains('hub busy')
        inner.results.find { it.ruleId == 12 }.error.contains('Not run')
        inner.error
        !String.valueOf(inner.note).contains('Nothing was changed')
    }

    @spock.lang.Unroll
    def "a paused hub_call_rule action=#action continues with #next"() {
        expect: 'every action continues; a failed run may have run, so actions re-queues only the rules never reached'
        def rec = [outerTool: 'hub_call_rule', leafTool: 'hub_call_rule']
        def cont = script._mrtrContinuation('hub_call_rule', [ruleId: [1, 2, 3], action: action],
            [remainingRuleIds: [3], failedRuleIds: [1]], rec)
        cont.kind == 'call_rule'
        cont.nextArguments.ruleId == next

        where:
        action    | next
        'actions' | [3]
        'stop'    | [3, 1]
        'pause'   | [3, 1]
        'resume'  | [3, 1]
    }

    def "a continuation is not re-gated after its key rotates, while an initial call still is"() {
        given: 'the gate ON; one second before an hour boundary, a paused bulk write starts with the key of the PREVIOUS hour (still in grace)'
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = true
        long hourEnd = (1234567890000L.intdiv(3600000L) + 1L) * 3600000L
        def virtualNow = new AtomicLong(hourEnd - 1000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            if (ranWith.size() == 1) {
                return [success: false, partial: true, ruleIds: [51, 52],
                        rmAction: 'stopRule toggle x1',
                        results: [[success: true, ruleId: 51]], remainingRuleIds: [52]]
            }
            return [success: true, partial: false, ruleIds: [52],
                    rmAction: 'stopRule toggle x1', results: [[success: true, ruleId: 52]]]
        }
        def original = [ruleId: [51, 52], action: 'stop',
                        bestPracticeKey: script.hubBpsGuideKey('builtin_app_tools_rules', hourEnd - 3600000L - 1000L)]

        when:
        def first = modernCall('hub_call_rule', original)
        String requestState = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        ranWith.size() == 1

        when: 'two seconds later the hour has rolled, the key is two hours old, and the client resumes with the unchanged args'
        virtualNow.addAndGet(2000L)
        assert !script.hubBpsKeyAccepted('builtin_app_tools_rules', original.bestPracticeKey)
        def resumed = modernCall('hub_call_rule', original, requestState)

        then: 'the remainder runs to completion'
        resumed.error == null
        resumed.result.resultType == 'complete'
        resumed.result.isError != true
        !resumed.toString().contains('Mandatory best-practice')
        ranWith.size() == 2
        ranWith[1].ruleId == [52]
        mcpDriver.parseInner(resumed).success == true

        when: 'a new initial call carrying another section\'s current key'
        def refused = modernCall('hub_call_rule', [ruleId: [53], action: 'stop',
                                                   bestPracticeKey: script.hubBpsGuideKey('set_rule_reference')])
        def refusal = mcpDriver.parseInner(refused).error as String

        then: 'the gate refuses it before anything runs'
        refused.result.isError == true
        refusal.startsWith('Mandatory best-practice acknowledgment')
        refusal.contains("section='builtin_app_tools_rules'")
        ranWith.size() == 2

        cleanup:
        NOW_OVERRIDE.set(null)
    }

    def "an invalid gateway route (#caseName) refuses through ordinary dispatch without reserving state"() {
        given: 'an MRTR-eligible leaf on a route the canonical dispatcher will refuse'
        settingsMap.enableWrite = true
        settingsMap.useGateways = useGateways

        when:
        def response = modernCall(outer,
            [tool: 'hub_set_rule', args: documentArgs(777)])

        then: 'the canonical route error arrives at round zero, and no requestState record pins a cap slot'
        response.result?.resultType != 'input_required'
        !(response.result?.containsKey('requestState'))
        mrtrRecords().isEmpty()

        where:
        caseName           | useGateways | outer
        'wrong gateway'    | true        | 'hub_manage_devices'
        'gateways disabled'| false       | 'hub_manage_rule_machine'
    }

    def "a gateway-routed continuation round runs on its own fresh worker clock"() {
        given: 'a paused bulk call routed through the gateway, with real time passing between rounds'
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << (new LinkedHashMap(a) + [workerClock: script.mrtrWorkerSliceStartedAt])
            if (ranWith.size() == 1) {
                return [success: false, partial: true, ruleIds: [31, 32],
                        rmAction: 'stopRule toggle x1',
                        results: [[success: true, ruleId: 31]], remainingRuleIds: [32]]
            }
            return [success: true, partial: false, ruleIds: [32],
                    rmAction: 'stopRule toggle x1', results: [[success: true, ruleId: 32]]]
        }
        def wire = [tool: 'hub_call_rule', args: [ruleId: [31, 32], action: 'stop']]

        when: 'the first request executes one slice and pauses with a remainder'
        def first = modernCall('hub_manage_rule_machine', wire)
        String requestState = first.result.requestState

        then: 'the persisted next-round arguments carry no budget stamp'
        first.result.resultType == 'input_required'
        ranWith.size() == 1
        mrtrRecords()[requestState].nextArguments.args.__reqT0 == null

        when: 'a later round arrives after round 1\'s budget would be long exhausted'
        virtualNow.addAndGet(60_000L)
        def third = modernCall('hub_manage_rule_machine', wire, requestState)

        then: 'the remainder runs in a worker on the NEW round\'s clock, not round 1\'s, and sees no request clock'
        third.result.resultType == 'complete'
        ranWith.size() == 2
        ranWith[1].ruleId == [32]
        ranWith[1].workerClock == 1234567890000L + 60_000L
        !ranWith[1].containsKey('__reqT0')

        cleanup:
        NOW_OVERRIDE.set(null)
    }

    def "a native write returns requestState before its blocked worker leaf finishes"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        def args = documentArgs(321, 'slow edit')
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def workerDone = new CountDownLatch(1)
        def leafCalls = new AtomicInteger(0)
        def observedWaitMs = new AtomicLong(0L)
        def failure = new AtomicReference()
        def virtualNow = new AtomicLong(1234567890000L)
        long schedulerElapsedMs = 1000L
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long delayMs ->
            observedWaitMs.addAndGet(delayMs)
            virtualNow.addAndGet(delayMs)
        })
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            virtualNow.addAndGet(schedulerElapsedMs)
        })
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            leafCalls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            documentResult(actual)
        }

        when: 'the first HTTP leg reserves, claims and schedules the generation'
        def scheduled = modernCall('hub_set_rule', args)
        String stateId = scheduled.result.requestState

        then: 'the mapped request is already free and the Hubitat leaf has not run inline'
        scheduled.error == null
        scheduled.result.resultType == 'input_required'
        stateId instanceof String
        leafCalls.get() == 0
        observedWaitMs.get() ==
            (script._mrtrScheduleObserveWaitMs() as Long) - schedulerElapsedMs
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']
        runInMillisCalls[0][2].overwrite == false
        runInMillisCalls[0][2].data.stateId == stateId
        runInMillisCalls[0][2].data.claimId instanceof String
        !runInMillisCalls[0][2].data.containsKey('arguments')

        when: 'another write arrives while the claimed worker is only queued'
        def capped = modernCall('hub_call_rule', [ruleId: [401, 402], action: 'stop'])
        def cappedInner = mcpDriver.parseInner(capped)

        then: 'queued work still occupies the all-write concurrency slot'
        capped.result.isError == true
        cappedInner.status == 'too_many_writes_in_flight'
        cappedInner.active == [[tool: 'hub_set_rule', startedAt: 1234567890000L, transport: 'mrtr']]

        when: 'Hubitat invokes the scheduled worker and its real leaf remains blocked'
        Map workerData = new LinkedHashMap(runInMillisCalls[0][2].data as Map)
        Thread worker = Thread.start {
            try {
                script.runMrtrSlice(workerData)
            } catch (Throwable t) {
                failure.set(t)
            } finally {
                workerDone.countDown()
            }
        }
        assert entered.await(5, TimeUnit.SECONDS)
        def whileRunning = (1..12).collect { modernCall('hub_set_rule', args, stateId) }

        then: 'more polls than the SDK default and server slice cap do not release the owner'
        whileRunning.every { it.error == null && it.result.resultType == 'input_required' }
        whileRunning.every { it.result.requestState == stateId }
        mrtrRecords()[stateId].rounds == 0
        leafCalls.get() == 1

        when: 'the client stops polling past TTL while the worker remains alive'
        virtualNow.addAndGet((script._mrtrActiveTtlMs() as Long) + 1L)
        def stillCapped = modernCall('hub_call_rule', [ruleId: [403, 404], action: 'stop'])

        then: 'client exhaustion is not worker cancellation or permission for another write'
        mcpDriver.parseInner(stillCapped).status == 'too_many_writes_in_flight'
        leafCalls.get() == 1
        runInMillisCalls.size() == 1

        when: 'the worker finishes and the client advances once more'
        release.countDown()
        assert workerDone.await(5, TimeUnit.SECONDS)
        worker.join(5000)
        def complete = modernCall('hub_set_rule', args, stateId)
        def inner = mcpDriver.parseInner(complete)
        script.runMrtrSlice(workerData)

        then: 'the retained terminal result replays and a stale worker cannot repeat the write'
        !worker.alive
        failure.get() == null
        complete.error == null
        complete.result.resultType == 'complete'
        complete.result.isError != true
        inner.success == true
        inner.ruleId == 321
        inner.mrtr?.continued == true
        inner.mrtr.rounds == 1
        leafCalls.get() == 1

        cleanup:
        release.countDown()
        worker?.join(5000)
    }

    def "the first request observes a fast detached terminal result and its state replays it exactly once"() {
        given:
        settingsMap.enableWrite = true
        def args = documentArgs(322, 'fast edit')
        def leafCalls = new AtomicInteger(0)
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            leafCalls.incrementAndGet()
            documentResult(actual)
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            script.runMrtrSlice(new LinkedHashMap(call[2].data as Map))
        })

        when:
        def complete = modernCall('hub_set_rule', args)
        String stateId = onlyStateId()
        def replay = modernCall('hub_set_rule', args, stateId)

        then:
        complete.result.resultType == 'complete'
        complete.result.isError != true
        !complete.result.containsKey('requestState')
        mcpDriver.parseInner(complete).ruleId == 322
        !mcpDriver.parseInner(complete).containsKey('mrtr')
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).results == [[part: 'action', result: [success: true]]]
        leafCalls.get() == 1
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']
        runInMillisCalls[0][2].overwrite == false
        runInMillisCalls[0][2].data.keySet() == ['stateId', 'claimId', 'generation'] as Set
    }

    // Synthetic native-app walk checkpoints exercise transport generation ownership.
    def "the scheduling request observes and replays a fast detached worker error"() {
        given:
        settingsMap.enableWrite = true
        def args = documentArgs(324, 'worker error')
        def leafCalls = new AtomicInteger(0)
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            leafCalls.incrementAndGet()
            throw new IllegalStateException('detached leaf failed')
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            script.runMrtrSlice(new LinkedHashMap(call[2].data as Map))
        })

        when:
        def failed = modernCall('hub_set_rule', args)
        String stateId = onlyStateId()
        def replay = modernCall('hub_set_rule', args, stateId)

        then:
        failed.result.resultType == 'complete'
        failed.result.isError == true
        mcpDriver.parseInner(failed).error.contains('detached leaf failed')
        replay.result.resultType == 'complete'
        replay.result.isError == true
        mcpDriver.parseInner(replay).error.contains('detached leaf failed')
        leafCalls.get() == 1
        runInMillisCalls.size() == 1
    }

    def "an exact first-request replay rejoins the active MRTR operation without running a second write"() {
        given: 'the original leaf is still executing when the identical call arrives'
        settingsMap.enableWrite = true
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': 'hub_call_rule'
        ])
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def ran = new AtomicInteger(0)
        script.metaClass.toolRunRmRule = { Map a ->
            ran.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        def original = [ruleId: [21, 22], action: 'stop']
        def winner = new AtomicReference()
        def failure = new AtomicReference()
        Thread first = Thread.start {
            try {
                winner.set(directCall(script, 2101, 'hub_call_rule', original))
            } catch (Throwable t) {
                failure.set(t)
            }
        }

        when:
        assert entered.await(5, TimeUnit.SECONDS)
        def duplicate = directCall(script, 2102, 'hub_call_rule', original)
        String activeState = onlyStateId()
        release.countDown()
        first.join(5000)

        then:
        !first.alive
        failure.get() == null
        duplicate.result.resultType == 'input_required'
        duplicate.result.requestState == activeState
        duplicate.result.rejoined == true
        !duplicate.result.containsKey('opToken')
        !duplicate.result.containsKey('content')
        winner.get().result.resultType == 'complete'
        !winner.get().result.containsKey('rejoined')
        ran.get() == 1

        cleanup:
        release.countDown()
        first?.join(5000)
    }

    def "parallel writes are capped by active requestState records without exposing their ids"() {
        given: 'a first write whose slice pauses with a remainder, holding its record active'
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()

        when:
        def first = modernCall('hub_call_rule', [ruleId: [21, 22], action: 'stop'])
        def second = modernCall('hub_call_rule', [ruleId: [31, 32], action: 'stop'])
        def inner = mcpDriver.parseInner(second)

        then:
        first.result.resultType == 'input_required'
        second.result.resultType == 'complete'
        second.result.isError == true
        inner.status == 'too_many_writes_in_flight'
        inner.limit == 1
        inner.active == [[tool: 'hub_call_rule', startedAt: 1234567890000L, transport: 'mrtr']]
        !inner.toString().contains(first.result.requestState.toString())
    }

    def "two compiled app instances keep a blocked ordinary write counted past lease TTL"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        def peer = newCompiledScriptInstance()
        assert !peer.is(script)
        assert peer.getClass().is(script.getClass())
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def calls = new AtomicInteger(0)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        Closure leaf = { deviceId, command, parameters, waitFor = null, commands = null, reqT0 = null, includeState = true ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            [success: true, deviceId: deviceId, command: command]
        }
        script.metaClass.toolSendCommand = leaf
        peer.metaClass.toolSendCommand = leaf
        def winner = new AtomicReference()
        def failure = new AtomicReference()
        Thread first = Thread.start {
            try {
                winner.set(directCall(script, 1701, 'hub_call_device_command',
                    [deviceId: '17', command: 'on']))
            } catch (Throwable t) {
                failure.set(t)
            }
        }

        when:
        assert entered.await(5, TimeUnit.SECONDS)
        virtualNow.addAndGet((script._mrtrActiveTtlMs() as Long) + 1L)
        def contender = directCall(peer, 1702, 'hub_call_device_command',
            [deviceId: '18', command: 'off'])
        def contenderInner = mcpDriver.parseInner(contender)
        release.countDown()
        first.join(5000)

        then:
        !first.alive
        failure.get() == null
        calls.get() == 1
        contender.result.isError == true
        contenderInner.status == 'too_many_writes_in_flight'
        winner.get().result.isError != true

        cleanup:
        release.countDown()
        first?.join(5000)
    }

    def "simultaneous cap-one device calls on two compiled instances dispatch one leaf"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        def peer = newCompiledScriptInstance()
        def ready = new CountDownLatch(2)
        def start = new CountDownLatch(1)
        def entered = new CountDownLatch(1)
        def oneFinished = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def calls = new AtomicInteger(0)
        def results = java.util.Collections.synchronizedList([])
        def failures = java.util.Collections.synchronizedList([])
        Closure leaf = { deviceId, command, parameters, waitFor = null, commands = null, reqT0 = null, includeState = true ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            [success: true, deviceId: deviceId, command: command]
        }
        script.metaClass.toolSendCommand = leaf
        peer.metaClass.toolSendCommand = leaf
        def targets = [script, peer]
        def threads = (0..<2).collect { int index ->
            Thread.start("device-dispatch-race-${index}") {
                ready.countDown()
                start.await()
                try {
                    results << directCall(targets[index], 1750 + index,
                        'hub_call_device_command',
                        [deviceId: "${20 + index}".toString(), command: 'on'])
                } catch (Throwable t) {
                    failures << t
                } finally {
                    oneFinished.countDown()
                }
            }
        }

        when:
        assert ready.await(5, TimeUnit.SECONDS)
        start.countDown()
        assert entered.await(5, TimeUnit.SECONDS)
        assert oneFinished.await(5, TimeUnit.SECONDS)

        then: 'the loser was refused while the winner remains blocked in its leaf'
        calls.get() == 1
        results.size() == 1
        mcpDriver.parseInner(results[0]).status == 'too_many_writes_in_flight'

        when:
        release.countDown()
        threads*.join(5000)

        then:
        !threads.any { it.alive }
        failures.isEmpty()
        calls.get() == 1
        results.size() == 2
        results.count { it.result.isError == true } == 1
        results.count { it.result.isError != true } == 1

        cleanup:
        release.countDown()
        threads*.join(5000)
    }

    def "two compiled app instances serialize identical first requests onto one execution"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 0
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': 'hub_call_rule'
        ])
        def peer = newCompiledScriptInstance()
        def args = [ruleId: [901, 902], action: 'stop']
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def calls = new AtomicInteger(0)
        Closure leaf = { Map a ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            [success: true, partial: false, ruleIds: a.ruleId,
             results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        script.metaClass.toolRunRmRule = leaf
        peer.metaClass.toolRunRmRule = leaf
        def results = java.util.Collections.synchronizedList([])
        def failures = java.util.Collections.synchronizedList([])
        def ready = new CountDownLatch(24)
        def start = new CountDownLatch(1)
        def coalesced = new CountDownLatch(23)
        def threads = (0..<24).collect { int index ->
            Thread.start("mrtr-identical-${index}") {
                ready.countDown()
                start.await()
                try {
                    def response = directCall(index % 2 == 0 ? script : peer, 1800 + index,
                        'hub_call_rule', args)
                    results << response
                    if (response.result?.resultType == 'input_required') coalesced.countDown()
                } catch (Throwable t) {
                    failures << t
                }
            }
        }

        when: 'every identical call arrives while the single execution is still blocked'
        assert ready.await(5, TimeUnit.SECONDS)
        start.countDown()
        assert entered.await(5, TimeUnit.SECONDS)
        assert coalesced.await(10, TimeUnit.SECONDS)
        release.countDown()
        threads*.join(5000)

        then: 'one leaf ran; every other caller got a state-only continuation naming that record'
        !threads.any { it.alive }
        failures.isEmpty()
        calls.get() == 1
        results.size() == 24
        results.count { it.result?.resultType == 'complete' } == 1
        results.count { it.result?.resultType == 'input_required' } == 23
        results.findAll { it.result?.resultType == 'input_required' }
            .collect { it.result.requestState }.unique().size() == 1
        (mrtrRecords() as Map).size() == 1

        cleanup:
        release.countDown()
        threads*.join(5000)
    }

    def "a blocked MRTR generation stays counted past TTL and contention remains a continuation"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': 'hub_call_rule'
        ])
        def peer = newCompiledScriptInstance()
        def args = [ruleId: [911, 912], action: 'stop']
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def calls = new AtomicInteger(0)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        Closure leaf = { Map a ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            [success: true, partial: false, ruleIds: a.ruleId,
             results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        script.metaClass.toolRunRmRule = leaf
        peer.metaClass.toolRunRmRule = leaf
        def winner = new AtomicReference()
        def failure = new AtomicReference()
        Thread first = Thread.start {
            try {
                winner.set(directCall(script, 1901, 'hub_call_rule', args))
            } catch (Throwable t) {
                failure.set(t)
            }
        }

        when:
        assert entered.await(5, TimeUnit.SECONDS)
        String stateId = onlyStateId()
        virtualNow.addAndGet((script._mrtrActiveTtlMs() as Long) + 1L)
        def sameState = directCall(peer, 1902, 'hub_call_rule', args, stateId)
        def competingFresh = directCall(peer, 1903, 'hub_call_rule',
            [ruleId: [913, 914], action: 'stop'])
        def competingInner = mcpDriver.parseInner(competingFresh)
        release.countDown()
        first.join(5000)

        then:
        !first.alive
        failure.get() == null
        calls.get() == 1
        sameState.error == null
        sameState.result.resultType == 'input_required'
        sameState.result.requestState == stateId
        !sameState.result.containsKey('content')
        competingFresh.result.isError == true
        competingInner.status == 'too_many_writes_in_flight'
        winner.get().result.resultType == 'complete'

        cleanup:
        release.countDown()
        first?.join(5000)
    }

    def "repeated contention waits preserve the logical call until the winner finishes"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': 'hub_call_rule'
        ])
        def peer = newCompiledScriptInstance()
        def args = [ruleId: [921, 922], action: 'stop']
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def ownerDone = new CountDownLatch(1)
        def calls = new AtomicInteger(0)
        def pauses = new AtomicInteger(0)
        def releaseOnPause = new AtomicInteger(0)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        Closure pause = { Long delayMs ->
            pauses.incrementAndGet()
            virtualNow.addAndGet(delayMs)
            if (releaseOnPause.compareAndSet(1, 0)) {
                release.countDown()
                ownerDone.await(5, TimeUnit.SECONDS)
            }
        }
        PAUSE_EXECUTION_OVERRIDE.set(pause)
        Closure leaf = { Map a ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            [success: true, partial: false, ruleIds: a.ruleId,
             results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        script.metaClass.toolRunRmRule = leaf
        peer.metaClass.toolRunRmRule = leaf
        def winner = new AtomicReference()
        def failure = new AtomicReference()
        Thread first = Thread.start {
            try {
                winner.set(directCall(script, 1951, 'hub_call_rule', args))
            } catch (Throwable t) {
                failure.set(t)
            } finally {
                ownerDone.countDown()
            }
        }

        when: 'three complete continuation legs wait while the original leaf remains blocked'
        assert entered.await(5, TimeUnit.SECONDS)
        String stateId = onlyStateId()
        def contention = (0..<3).collect { int index ->
            directCall(peer, 1952 + index, 'hub_call_rule', args, stateId)
        }

        then:
        contention.every { it.error == null && it.result.resultType == 'input_required' }
        contention.every { it.result.requestState == stateId }
        calls.get() == 1
        pauses.get() >= 3
        virtualNow.get() >= 1234567890000L +
            3L * (script._mrtrContentionWaitMs(false) as Long)

        when: 'the next leg observes owner completion during its bounded wait'
        releaseOnPause.set(1)
        def replay = directCall(peer, 1955, 'hub_call_rule', args, stateId)
        first.join(5000)

        then:
        !first.alive
        failure.get() == null
        winner.get().result.resultType == 'complete'
        replay.error == null
        replay.result.resultType == 'complete'
        calls.get() == 1

        cleanup:
        release.countDown()
        first?.join(5000)
    }

    def "cloud contention wait leaves half the relay budget for reclaimed slice work"() {
        given:
        script.metaClass._isCloudRequest = { -> true }

        expect: 'half of the 6000ms default'
        script._mrtrContentionWaitMs() == 3000L

        when: 'a sub-minimum budget is floored to 6000'
        settingsMap.relayBudgetMs = 3000

        then:
        script._mrtrContentionWaitMs() == 3000L
    }

    def "cloud worker contention waits within safe relay headroom"() {
        given:
        script.metaClass._isCloudRequest = { -> true }

        expect: 'detached writes wait in-leg but preserve measured cloud-relay jitter headroom'
        // budget - 2000ms headroom = 4000, now under the 4500 detached cap
        script._mrtrContentionWaitMs(true) == 4000L

        and: 'the scheduling observer uses a lower cloud wait cap'
        script._mrtrScheduleObserveWaitMs() == 3500L

        and: 'synchronous slices retain half their request budget for actual leaf work'
        script._mrtrContentionWaitMs(false) == 3000L

        when: 'a budget large enough that the caps, not the budget, bind'
        settingsMap.relayBudgetMs = 12000

        then: 'the detached 4500 and synchronous 4000 caps are the ceiling -- nothing at the default reaches them'
        script._mrtrContentionWaitMs(true) == 4500L
        script._mrtrContentionWaitMs(false) == 4000L
        script._mrtrScheduleObserveWaitMs() == 3500L

        when: 'an operator configures a cloud budget below the supported minimum'
        settingsMap.relayBudgetMs = 5000

        then: 'the effective minimum preserves 2000ms for parsing, scheduling, and rendering'
        script._mrtrContentionWaitMs(true) == 4000L
        script._mrtrScheduleObserveWaitMs() == 3500L
        script._mrtrContentionWaitMs(false) == 3000L

        when: 'the same explicit budget is applied to a LAN request'
        script.metaClass._isCloudRequest = { -> false }
        settingsMap.lanBudgetMs = 5000

        then: 'LAN retains its prior 1500ms reserve because the measured defect is cloud-only'
        script._mrtrContentionWaitMs(true) == 4500L
        script._mrtrScheduleObserveWaitMs() == 4500L
    }

    def "a gateway first request observes the resolved leaf terminal result"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def gateway = 'hub_manage_rule_machine'
        def args = [tool: 'hub_set_rule', args: documentArgs(654, 'gateway worker')]
        def seen = []
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            seen << new LinkedHashMap(actual)
            documentResult(actual)
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            script.runMrtrSlice(new LinkedHashMap(call[2].data as Map))
        })

        when:
        def complete = modernCall(gateway, args)
        def inner = mcpDriver.parseInner(complete)

        then:
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']
        seen == [documentArgs(654, 'gateway worker').args + [ruleId: 654, confirm: true]]
        complete.result.resultType == 'complete'
        complete.result.isError != true
        inner.ruleId == 654
        inner.success == true
    }

    def "modern driver-code lifecycle leaf #leaf schedules its worker without dispatching inline"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def dispatched = []
        script.metaClass.toolCreateDriver = { Map actual ->
            dispatched << [leaf: 'hub_create_driver', arguments: new LinkedHashMap(actual)]
            [success: true]
        }
        script.metaClass.toolUpdateDriverCode = { Map actual ->
            dispatched << [leaf: 'hub_update_driver', arguments: new LinkedHashMap(actual)]
            [success: true]
        }
        script.metaClass.toolDeleteItem = { Map actual ->
            dispatched << [leaf: 'hub_delete_item', arguments: new LinkedHashMap(actual)]
            [success: true]
        }
        def gatewayArgs = [tool: leaf, args: leafArgs]

        when:
        def first = modernCall('hub_manage_code', gatewayArgs)

        then: 'round zero schedules the detached worker; nothing mutates Hubitat code inline'
        first.error == null
        first.result.resultType == 'input_required'
        first.result.requestState instanceof String
        dispatched.isEmpty()
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']

        where:
        leaf                | leafArgs
        'hub_create_driver' | [source: 'metadata { }', confirm: true]
        'hub_update_driver' | [driverId: '55', source: 'metadata { }', confirm: true]
        'hub_delete_item'   | [type: 'driver', itemId: '55', confirm: true]
    }

    def "modern hub_delete_item runs #itemType deletion #place"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def dispatched = []
        script.metaClass.toolDeleteItem = { Map actual ->
            dispatched << new LinkedHashMap(actual)
            [success: true, itemType: actual.type]
        }
        def args = [tool: 'hub_delete_item', args: [
            type: itemType, itemId: '55', confirm: true
        ]]

        when:
        def response = modernCall('hub_manage_code', args)

        then: 'an app delete can target this server, so it stays in its request'
        response.error == null
        response.result.resultType == 'complete'
        mcpDriver.parseInner(response).success == true
        dispatched == [args.args]
        runInMillisCalls*.getAt(1) == workers

        where:
        itemType  | place                | workers
        'app'     | 'in its request'     | []
        'library' | 'in the background'  | ['runMrtrSlice']
    }

    def "a rule restore from #source runs once in a detached worker and replays its terminal result"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def args = [tool: 'hub_restore_backup', args: [scope: 'source', confirm: true] + restoreSource]
        def dispatched = []
        script.metaClass.toolRestoreItemBackup = { Map actual ->
            dispatched << new LinkedHashMap(actual)
            [success: true, type: 'rm-rule', ruleId: 56, restoredVia: 'nativeImport']
        }

        when: 'the first HTTP leg schedules the restore instead of running it inline'
        def scheduled = modernCall('hub_manage_backup', args)
        String stateId = scheduled.result.requestState

        then:
        scheduled.result.resultType == 'input_required'
        dispatched.isEmpty()
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']

        when:
        script.runMrtrSlice(new LinkedHashMap(runInMillisCalls[0][2].data as Map))
        def complete = modernCall('hub_manage_backup', args, stateId)
        def replay = modernCall('hub_manage_backup', args, stateId)

        then:
        dispatched == [args.args]
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).ruleId == 56
        mcpDriver.parseInner(replay).ruleId == 56
        dispatched.size() == 1
        where:
        source       | restoreSource
        'backup key' | [backupKey: 'rm-rule_55_20261007-000000-000']
        'edited file'| [sourceFile: 'edited-rule.json']
    }

    def "modern hub_restore_backup keeps #label on the synchronous path"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        def dispatched = []
        script.metaClass.toolRestoreItemBackup = { Map actual ->
            dispatched << new LinkedHashMap(actual)
            [success: true]
        }
        def args = [tool: 'hub_restore_backup', args: restoreArgs + [confirm: true]]

        when:
        def response = modernCall('hub_manage_backup', args)

        then: 'only a rule snapshot restore runs in the background'
        response.result.resultType == 'complete'
        dispatched.size() == 1
        runInMillisCalls.isEmpty()

        where:
        label               | restoreArgs
        'an app code restore' | [scope: 'source', backupKey: 'app_228_20261007-000000-000']
        'a hub DB restore'    | [scope: 'hub_local', fileName: 'backup.lzf']
    }

    def "gateway driver update runs once in a detached worker and replays its terminal result"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        settingsMap.maxConcurrentWrites = 1
        def gateway = 'hub_manage_code'
        def args = [tool: 'hub_update_driver', args: [
            driverId: '55', source: 'metadata { }', confirm: true
        ]]
        def dispatched = []
        script.metaClass.toolUpdateDriverCode = { Map actual ->
            dispatched << new LinkedHashMap(actual)
            [success: true, driverId: '55', previousVersion: 7]
        }

        when: 'the first HTTP leg reserves, claims and schedules the generation'
        def scheduled = modernCall(gateway, args)
        String stateId = scheduled.result.requestState

        then:
        stateId instanceof String
        scheduled.error == null
        scheduled.result.resultType == 'input_required'
        scheduled.result.requestState == stateId
        dispatched.isEmpty()
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runMrtrSlice']

        when: 'another slow code write arrives while the worker is queued'
        def capped = modernCall(gateway, [tool: 'hub_create_driver', args: [
            source: 'metadata { }', confirm: true
        ]])
        def cappedInner = mcpDriver.parseInner(capped)

        then: 'the queued code update owns the global write slot'
        capped.result.resultType == 'complete'
        capped.result.isError == true
        cappedInner.status == 'too_many_writes_in_flight'
        cappedInner.active*.tool == ['hub_update_driver']
        cappedInner.active*.transport == ['mrtr']

        when: 'the worker executes once and later calls observe its retained terminal result'
        Map workerData = new LinkedHashMap(runInMillisCalls[0][2].data as Map)
        script.runMrtrSlice(workerData)
        def complete = modernCall(gateway, args, stateId)
        def replay = modernCall(gateway, args, stateId)

        then:
        dispatched == [args.args]
        complete.result.resultType == 'complete'
        complete.result.isError != true
        mcpDriver.parseInner(complete).success == true
        mcpDriver.parseInner(complete).mrtr.rounds == 1
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).previousVersion == 7
        dispatched.size() == 1
    }

    def "installed clears old request visibility and a late queued callback cannot execute"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        def args = documentArgs(654, 'append action')
        int calls = 0
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            calls++
            documentResult(actual)
        }
        String completedId = modernCall('hub_set_rule', args).result.requestState
        script.runMrtrSlice(new LinkedHashMap(runInMillisCalls.last()[2].data as Map))
        String queuedId = modernCall('hub_set_rule', args).result.requestState
        Map lateCallback = new LinkedHashMap(runInMillisCalls.last()[2].data as Map)

        when: 'a new installation has empty durable state but the class statics are retained'
        // Exercise installed(), not a cache-only test seam. Platform initialization is unrelated.
        atomicStateMap.clear()
        stateMap.clear()
        script.metaClass.initialize = { -> }
        script.installed()
        def oldTerminal = modernCall('hub_set_rule', args, completedId)
        def oldQueued = modernCall('hub_set_rule', args, queuedId)
        script.runMrtrSlice(lateCallback)
        stateMap.lastBackupTimestamp = script.now()
        def fresh = modernCall('hub_set_rule', args)

        then: 'neither stale evidence nor queued arguments resurrects a removed request'
        oldTerminal.error.code == -32602
        oldQueued.error.code == -32602
        calls == 1
        fresh.result.resultType == 'input_required'
        !(fresh.result.requestState in [completedId, queuedId])
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).values().every {
            it.stateId == fresh.result.requestState
        }
    }

    def "after #boundary the terminal requestState #outcome, and the write never repeats"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        def args = documentArgs(654, 'append action')
        int calls = 0
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            calls++
            documentResult(actual)
        }
        String stateId = modernCall('hub_set_rule', args).result.requestState
        script.runMrtrSlice(new LinkedHashMap(runInMillisCalls.last()[2].data as Map))

        when:
        if (boundary == 'updated') {
            script.metaClass.initialize = { -> }
            script.updated()
        } else {
            // Model loss of all coordination statics, not the platform's disable/enable behavior.
            ['MRTR_TERMINAL_EVIDENCE', 'MRTR_WORK_ITEMS', 'WRITE_REQUEST_LEASES'].each {
                (scriptStaticField(it) as Map).clear()
            }
            (scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).clear()
            script._writeStateCacheInvalidate()
        }
        def replay = modernCall('hub_set_rule', args, stateId)

        then: 'records live in the class memory: updated() keeps them, a class reload drops them'
        replays ? replay.result.resultType == 'complete' && mcpDriver.parseInner(replay).ruleId == 654
                : replay.error.code == -32602 && replay.error.message.contains('Invalid or expired requestState')
        calls == 1
        runInMillisCalls.size() == 1

        where:
        boundary                    | replays
        'updated'                   | true
        'modeled class-static loss' | false
        outcome = replays ? 'replays its result' : 'is refused as expired'
    }

    def "clone continuation checkpoints clicks then commits exactly once"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, "Source Rule <span class='text-hubitat-danger'>(Paused)</span>", 21, [origLabel: 'Source Rule'])
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 0)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            parentReads == 1
                ? nativeParentConfig(21, [[id: 100, label: 'Source Rule']])
                : nativeParentConfig(21, [[id: 100, label: 'Source Rule'],
                                          [id: 250, label: 'Source Rule clone']])
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        def args = [sourceAppId: 100, confirm: true]

        when: 'the first request initializes and checkpoints the click phase'
        def initialized = modernCall('hub_clone_native_app', args)
        String requestState = initialized.result.requestState

        then:
        initialized.result.resultType == 'input_required'
        requestState instanceof String
        autoContinueJobs().size() == 1
        mrtrRecords()[requestState].checkpoint.phase == 'clone_clicks'
        mrtrRecords()[requestState].checkpoint.clonerAppId == 4242
        posts.isEmpty()

        when: 'the next resume performs the click phase and checkpoints the commit'
        def clicked = modernCall('hub_clone_native_app', args, requestState)
        def cloneClicks = posts.findAll {
            it.path == '/installedapp/btn' && it.body.name == 'cloneRuleButton'
        }

        then:
        clicked.result.resultType == 'input_required'
        clicked.result.requestState == requestState
        mrtrRecords()[requestState].checkpoint.phase == 'clone_commit'
        cloneClicks.size() == 2
        !posts.any { it.path == '/installedapp/btn' && it.body.name == 'importNow' }

        when: 'the final resume commits and a replay observes the retained terminal result'
        def completed = modernCall('hub_clone_native_app', args, requestState)
        def completedInner = mcpDriver.parseInner(completed)
        int postsAfterCommit = posts.size()
        def replay = modernCall('hub_clone_native_app', args, requestState)
        def importNowClicks = posts.findAll {
            it.path == '/installedapp/btn' && it.body.name == 'importNow'
        }
        def commitNavigations = posts.findAll {
            it.path == '/installedapp/update/json' &&
                it.body.containsKey('_action_href_name|importRule|0')
        }

        then:
        completed.result.resultType == 'complete'
        completed.result.isError != true
        completedInner.success == true
        completedInner.newAppId == 250
        posts.any { it.body['settings[newName100]'] == 'Source Rule' }
        completedInner.note.contains("A copy of a stopped rule runs: stop it with hub_call_rule(action='stop').")
        completedInner.mrtr.rounds == 3
        commitNavigations.size() == 1
        importNowClicks.size() == 2
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).newAppId == 250
        posts.size() == postsAfterCommit
    }

    def "import continuation uploads once then commits exactly once"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        String importJson = groovy.json.JsonOutput.toJson([deviceReplacements: [:], appReplacements: ["42": [appLabel: "Source Rule <span class='text-hubitat-danger'>(Paused)</span>", appTypeName: "Rule-5.1"]],
            appData: ["42": [appSettings: [[name: 'origLabel', type: 'text', value: 'Source Rule']]]]])
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, 'Existing Rule', 21)
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 55)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            parentReads == 1
                ? nativeParentConfig(21, [[id: 100, label: 'Existing Rule']])
                : nativeParentConfig(21, [[id: 100, label: 'Existing Rule'],
                                          [id: 700, label: 'Source Rule import']])
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        def args = [jsonContent: importJson, parentHintAppId: 100, confirm: true]

        when: 'the first request uploads once and checkpoints import_commit'
        def uploaded = modernCall('hub_import_native_app', args)
        String requestState = uploaded.result.requestState
        def uploads = posts.findAll {
            it.path == '/installedapp/update/json' &&
                it.body['settings[ruleUpload]'] == importJson
        }

        then:
        uploaded.result.resultType == 'input_required'
        requestState instanceof String
        autoContinueJobs().size() == 1
        !(mrtrRecords()[requestState].nextArguments.toString().contains('appData'))
        mrtrRecords()[requestState].checkpoint.phase == 'import_commit'
        mrtrRecords()[requestState].checkpoint.clonerAppId == 4242
        uploads.size() == 1
        !posts.any { it.path == '/installedapp/btn' && it.body.name == 'importNow' }

        when: 'the next resume commits and a replay cannot upload or commit again'
        def completed = modernCall('hub_import_native_app', args, requestState)
        def completedInner = mcpDriver.parseInner(completed)
        int postsAfterCommit = posts.size()
        def replay = modernCall('hub_import_native_app', args, requestState)
        def importNowClicks = posts.findAll {
            it.path == '/installedapp/btn' && it.body.name == 'importNow'
        }
        def commitNavigations = posts.findAll {
            it.path == '/installedapp/update/json' &&
                it.body.containsKey('_action_href_name|importRule|55')
        }

        then:
        completed.result.resultType == 'complete'
        completed.result.isError != true
        completedInner.success == true
        completedInner.newAppId == 700
        posts.any { it.body['settings[newName42]'] == 'Source Rule' }
        completedInner.note.startsWith("Imported 'Source Rule' as new app 700.")
        completedInner.originalSourceId == 42
        completedInner.mrtr.rounds == 2
        uploads.size() == 1
        commitNavigations.size() == 1
        importNowClicks.size() == 2
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).newAppId == 700
        posts.size() == postsAfterCommit
    }

    def "a first slice the hub refuses to schedule runs in its request"() {
        given:
        settingsMap.enableWrite = true
        def args = documentArgs(777, 'no scheduler')
        def leafCalls = new AtomicInteger(0)
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            leafCalls.incrementAndGet()
            documentResult(actual)
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call -> throw new IllegalStateException('app 1 has 76 scheduled jobs already') })

        when:
        def done = modernCall('hub_set_rule', args)

        then: 'nothing had run, so the write ran once in the request instead of failing'
        done.result.resultType == 'complete'
        done.result.isError != true
        mcpDriver.parseInner(done).success == true
        leafCalls.get() == 1
        script._activeWrites().isEmpty()
    }

    def "a later slice the hub refuses to schedule runs in #where"() {
        given: 'a rule batch whose first slice pauses, and a scheduler that then refuses'
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [91, 92], action: 'stop']
        def first = modernCall('hub_call_rule', args)
        String stateId = first.result.requestState
        Map job = autoContinueJobs()[-1][2].data as Map
        List ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << a.ruleId
            [success: true, partial: false, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call -> throw new IllegalStateException('app 1 has 76 scheduled jobs already') })

        when:
        if (serverResumes) script.runMrtrAutoContinue(job)
        def done = modernCall('hub_call_rule', args, stateId)
        def inner = mcpDriver.parseInner(done)

        then: 'only the rule left over ran, once'
        ranWith == [[92]]
        first.result.resultType == 'input_required'
        done.result.resultType == 'complete'
        done.result.isError != true
        inner.success == true
        inner.results*.ruleId == [91, 92]
        !inner.containsKey('remainingRuleIds')
        script._activeWrites().isEmpty()

        where:
        where                               | serverResumes
        'its request'                       | false
        "the server's own continuation"     | true
    }

    def "a queued clone slice re-checks access when its worker starts, so turning Write off stops it"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, "Source Rule <span class='text-hubitat-danger'>(Paused)</span>", 21, [origLabel: 'Source Rule'])
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 0)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            parentReads == 1
                ? nativeParentConfig(21, [[id: 100, label: 'Source Rule']])
                : nativeParentConfig(21, [[id: 100, label: 'Source Rule'],
                                          [id: 250, label: 'Source Rule clone']])
        }
        int clonerOpens = 0
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            clonerOpens++
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        def args = [sourceAppId: 100, confirm: true]

        when: 'the first slice is queued, then Write is turned off before its worker starts'
        def queued = modernCall('hub_clone_native_app', args)
        settingsMap.enableWrite = false
        script.runMrtrSlice(new LinkedHashMap(runInMillisCalls.find { it[1] == 'runMrtrSlice' }[2].data as Map))
        def refused = modernCall('hub_clone_native_app', args, queued.result.requestState as String)

        then: 'the worker ran nothing on the hub and the caller is told why'
        queued.result.resultType == 'input_required'
        posts.isEmpty()
        clonerOpens == 0
        mrtrRecords()[queued.result.requestState]?.checkpoint == null
        refused.result.isError == true
        mcpDriver.parseInner(refused).error.toString().contains('Write')
    }

    def "maxConcurrentWrites zero disables the write cap"() {
        given: 'each first slice pauses with a remainder, so both records stay active'
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 0
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()

        expect:
        modernCall('hub_call_rule', [ruleId: [41, 42], action: 'stop']).result.resultType == 'input_required'
        modernCall('hub_call_rule', [ruleId: [51, 52], action: 'stop']).result.resultType == 'input_required'
    }

    def "a terminal MRTR call releases its write slot"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        script.metaClass.toolRunRmRule = { Map a ->
            [success: true, partial: false, ruleIds: a.ruleId,
             rmAction: 'stopRule toggle x1', results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        def args = [ruleId: [61, 62], action: 'stop']

        when:
        def complete = modernCall('hub_call_rule', args)
        def next = modernCall('hub_call_rule', [ruleId: [71, 72], action: 'stop'])

        then:
        complete.result.resultType == 'complete'
        next.result.resultType == 'complete'
        next.result.isError != true
    }

    // Issue 584: a terminal whose top-level success is false is a tool execution error on
    // every path that hands it back, and the record says so for recentWrites.
    def "a success:false terminal is flagged isError on its first return and on replay"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = { Map a ->
            [success: false, ruleIds: a.ruleId, error: 'One or more rule operations failed; inspect results[].',
             results: a.ruleId.collect { [success: false, ruleId: it, error: 'rule not found'] }]
        }
        def args = [ruleId: [81, 82], action: 'stop']

        when:
        def first = modernCall('hub_call_rule', args)
        String stateId = onlyStateId()
        def replay = modernCall('hub_call_rule', args, stateId)

        then:
        first.error == null
        first.result.resultType == 'complete'
        first.result.isError == true
        !mcpDriver.parseInner(first).containsKey('isError')
        (mrtrRecords() as Map)[stateId].terminalIsError == true
        script._mrtrRecentOperations()[0].status == 'finished_with_error'

        and:
        replay.error == null
        replay.result.resultType == 'complete'
        replay.result.isError == true
        mcpDriver.parseInner(replay) == mcpDriver.parseInner(first)

        where:
        useGateways << [true, false]
    }

    def "a success:false terminal reached by the server-side continuation is logged and replayed as an error"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = true
        settingsMap.mcpLogLevel = 'info'
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [91, 92], action: 'stop']

        when: 'the first slice pauses; the server finishes the remainder, which fails'
        String stateId = modernCall('hub_call_rule', args).result.requestState
        script.metaClass.toolRunRmRule = { Map a ->
            [success: false, ruleIds: a.ruleId, results: a.ruleId.collect { [success: false, ruleId: it, error: 'rule not found'] }]
        }
        script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[0][2].data as Map))
        def replay = modernCall('hub_call_rule', args, stateId)

        then:
        script.getDebugLogEntries().any {
            it.message?.toString()?.contains('hub_call_rule: finished in the background (with an error)') }
        (mrtrRecords() as Map)[stateId].terminalIsError == true
        replay.result.resultType == 'complete'
        replay.result.isError == true
        mcpDriver.parseInner(replay).success == false

        where:
        useGateways << [true, false]
    }

    def "ordinary write-request leases share the same cap and release in finally"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        def activeDuring = []
        script.metaClass.toolRunRmRule = { Map a ->
            activeDuring.addAll(script._activeWrites())
            [success: true, ruleIds: a.ruleId, results: []]
        }

        when:
        def response = mcpDriver.callTool('hub_call_rule', [ruleId: [81, 82], action: 'stop'])

        then:
        response.error == null
        activeDuring*.tool == ['hub_call_rule']
        script._activeWrites().isEmpty()
    }

    def "an ordinary write lease is memory-only and ages out when its execution is gone"() {
        given: 'a lease from a hard-killed execution, past the TTL AND the live-grace ceiling'
        settingsMap.maxConcurrentWrites = 1
        (scriptStaticField('WRITE_REQUEST_LEASES') as Map)['write-abandoned'] = [
            tool: 'hub_set_variable', transport: 'modern',
            startedAt: 1234567500000L,
            expiresAt: 1234567890000L - (script._writeLeaseMs() as Long) - 1L
        ]
        // A hard kill strands the id in the live set too, looking forever "live".
        // Past the hard ceiling (expiry + one further TTL) eviction must be
        // unconditional or two strandings wedge the cap until recompile.
        (scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).add('write-abandoned')

        when: 'a lease is taken through the ordinary reservation path'
        Map reservation = script._writeReserveRequest('hub_call_device_command', 'legacy') as Map

        then: 'the expired one is swept, live-set entry included, so a hard-killed execution cannot jam the cap'
        reservation.accepted == true
        script._activeWrites()*.tool == ['hub_call_device_command']
        !(scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).contains('write-abandoned')

        and: 'the cap costs no hub DB round trips -- nothing about it reaches atomicState'
        atomicStateMap.writeRequestLeases == null

        when:
        script._writeReleaseRequest(reservation.leaseId as String)

        then:
        script._activeWrites().isEmpty()
    }

    def "an active write lease refuses a parallel device command before dispatch"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = false
        settingsMap.maxConcurrentWrites = 1
        script._writeReserveRequest('hub_set_variable', 'modern')
        def ran = 0
        script.metaClass.toolCallDeviceCommand = { Map a -> ran++; [success: true] }

        when:
        def response = mcpDriver.callTool('hub_call_device_command', [deviceId: '1', command: 'on'])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result.isError == true
        inner.status == 'too_many_writes_in_flight'
        inner.active*.tool == ['hub_set_variable']
        ran == 0
    }

    def "the hub LED identify read ignores the write cap"() {
        given:
        settingsMap.enableRead = true
        settingsMap.maxConcurrentWrites = 1
        script._writeReserveRequest('hub_call_device_command', 'legacy')
        def seen = null
        script.metaClass.toolGetHubInfo = { Map a -> seen = new LinkedHashMap(a); [identifyHubTriggered: true] }

        when:
        def response = mcpDriver.callTool('hub_get_info', [identifyHub: true])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result.isError != true
        inner.identifyHubTriggered == true
        seen == [identifyHub: true, __reqT0: 1234567890000L]
    }

    def "mixed-mode metrics count only snapshot writes and firmware status polls stay read-shaped"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 1
        script._writeReserveRequest('hub_call_device_command', 'legacy')
        def metricsArgs = []
        def firmwareArgs = []
        script.metaClass.toolGetHubPerformance = { Map a -> metricsArgs << new LinkedHashMap(a); [success: true] }
        script.metaClass.toolUpdateFirmware = { Map a -> firmwareArgs << new LinkedHashMap(a); [success: true, statusOnly: a.statusOnly == true] }

        when:
        def metricsRead = mcpDriver.callTool('hub_get_metrics', [recordSnapshot: false])
        def metricsWrite = mcpDriver.callTool('hub_get_metrics', [recordSnapshot: true])
        def firmwareRead = mcpDriver.callTool('hub_update_firmware', [statusOnly: true])
        def firmwareWrite = mcpDriver.callTool('hub_update_firmware', [confirm: true])

        then:
        metricsRead.result.isError != true
        metricsArgs == [[recordSnapshot: false]]
        mcpDriver.parseInner(metricsWrite).status == 'too_many_writes_in_flight'
        firmwareRead.result.isError != true
        firmwareArgs == [[statusOnly: true]]
        mcpDriver.parseInner(firmwareWrite).status == 'too_many_writes_in_flight'
    }

    def "turning the key gate off needs no key in either protocol era"() {
        given: 'the gate on and Developer Mode off, so the call reaches the tool\'s own Developer Mode refusal'
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = true
        Map args = [settings: [enableMandatoryBPS: false], confirm: true]

        when:
        def modern = mcpDriver.parseInner(modernCall('hub_update_mcp_settings', args))
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2025-11-25'])
        def legacyResponse = mcpDriver.callTool('hub_update_mcp_settings', args)
        def legacy = mcpDriver.parseInner(legacyResponse)

        then:
        legacyResponse.result.resultType == null
        [modern, legacy].every { (it.error as String).contains('Developer Mode') && !(it.error as String).startsWith('Mandatory best-practice') }
    }

    def "a metrics snapshot is served under the Read master in either protocol era"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        settingsMap.enableMandatoryBPS = true
        def calls = []
        script.metaClass.toolGetHubPerformance = { Map a -> calls << new LinkedHashMap(a); [success: true] }

        when:
        def modern = modernCall('hub_get_metrics', [recordSnapshot: true])
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2025-11-25'])
        def legacy = mcpDriver.callTool('hub_get_metrics', [recordSnapshot: true])

        then:
        legacy.result.resultType == null
        [modern, legacy].every { it.result.isError != true && mcpDriver.parseInner(it).success == true }
        calls*.recordSnapshot == [true, true]
    }

    def "a nonexpired package marker with unrelated terminal evidence keeps its write slot"() {
        given:
        settingsMap.maxConcurrentWrites = 1
        atomicStateMap.packageDeployInFlight = [
            requestId: 'pkg-live', ref: 'feat/live', startedAt: 1234567800000L,
            phase: 'queued', expiresAt: 1234567920000L, args: [ref: 'feat/live']
        ]
        script._writeStateCacheInvalidate()
        atomicStateMap.lastSelfDeploy = [
            success: true, sourceMode: 'importUrl', at: 1234567889000L
        ]

        when:
        Map reservation = script._writeReserveRequest('hub_call_device_command', 'legacy') as Map

        then:
        reservation.accepted == false
        reservation.refusal.status == 'too_many_writes_in_flight'
        reservation.refusal.active == [[
            tool: 'hub_update_package', startedAt: 1234567800000L, transport: 'background'
        ]]
    }

    def "an expired inactive package marker is removed before ordinary write admission"() {
        given:
        settingsMap.maxConcurrentWrites = 1
        atomicStateMap.packageDeployInFlight = [
            requestId: 'pkg-dead', ref: 'feat/dead', startedAt: 1234567200000L,
            phase: 'queued', expiresAt: 1234567889999L, args: [ref: 'feat/dead']
        ]
        script._writeStateCacheInvalidate()

        when:
        Map reservation = script._writeReserveRequest('hub_call_device_command', 'legacy') as Map

        then:
        reservation.accepted == true
        atomicStateMap.packageDeployInFlight == null
        script._activeWrites()*.tool == ['hub_call_device_command']

        cleanup:
        if (reservation?.leaseId) script._writeReleaseRequest(reservation.leaseId as String)
    }

    def "matching package terminal evidence releases an orphaned write slot"() {
        given:
        settingsMap.maxConcurrentWrites = 1
        atomicStateMap.packageDeployInFlight = [
            requestId: 'pkg-finished', ref: 'feat/finished',
            startedAt: 1234567880000L, args: [ref: 'feat/finished']
        ]
        script._writeStateCacheInvalidate()
        atomicStateMap.lastSelfDeploy = [
            success: true, sourceMode: 'package', requestId: 'pkg-finished',
            ref: 'feat/finished', at: 1234567889000L
        ]

        when:
        Map reservation = script._writeReserveRequest('hub_call_device_command', 'legacy') as Map

        then:
        reservation.accepted == true
        script._activeWrites()*.tool == ['hub_call_device_command']
    }

    def "active request-state storage saturation refuses admission without evicting live work"() {
        given:
        settingsMap.maxConcurrentWrites = 0
        Map targetBinding = script._mrtrBinding('hub_call_rule', 'hub_call_rule',
            [ruleId: [921, 922], action: 'stop']) as Map
        Map seededMrtr = (0..<16).collectEntries { int index ->
            Map b = script._mrtrBinding('hub_call_rule', 'hub_call_rule',
                [ruleId: [1000 + index, 2000 + index], action: 'stop']) as Map
            [("mrtr-seeded-active-${index}".toString()): [
                schemaVersion: 1, status: 'active', outerTool: 'hub_call_rule', leafTool: 'hub_call_rule',
                argDigest: b.argDigest,
                startedAt: 1234567880000L + index, updatedAt: 1234567880000L + index,
                expiresAt: 1234567990000L, rounds: 0, generation: 0
            ]]
        }
        seedMrtrRecords(seededMrtr)
        def before = mrtrRecords().keySet() as Set

        when:
        Map result = script._mrtrReserve('hub_call_rule', 'hub_call_rule', targetBinding, false) as Map

        then:
        result.accepted == false
        result.refusal.status == 'request_state_capacity'
        mrtrRecords().size() == 16
        mrtrRecords().keySet() as Set == before
        mrtrRecords().values().every { it.status == 'active' }
    }

    def "terminal request-state records are evicted before a new active reservation"() {
        given:
        settingsMap.maxConcurrentWrites = 0
        Map targetBinding = script._mrtrBinding('hub_call_rule', 'hub_call_rule',
            [ruleId: [931, 932], action: 'stop']) as Map
        Map seededMrtr = (0..<15).collectEntries { int index ->
            [("mrtr-live-${index}".toString()): [
                schemaVersion: 1, status: 'active', outerTool: 'hub_call_rule', leafTool: 'hub_call_rule',
                argDigest: "seed-digest-${index}".toString(),
                startedAt: 1234567880000L + index, updatedAt: 1234567880000L + index,
                expiresAt: 1234567990000L, rounds: 0, generation: 0
            ]]
        }
        seededMrtr['mrtr-old-terminal'] = [
            schemaVersion: 1, status: 'terminal', outerTool: 'hub_call_rule', leafTool: 'hub_call_rule',
            startedAt: 1234567800000L, updatedAt: 1234567800000L,
            expiresAt: 1234567990000L, terminalResult: [success: true]
        ]
        seedMrtrRecords(seededMrtr)

        when:
        Map result = script._mrtrReserve('hub_call_rule', 'hub_call_rule', targetBinding, false) as Map

        then:
        result.accepted == true
        mrtrRecords().size() == 16
        !mrtrRecords().containsKey('mrtr-old-terminal')
        mrtrRecords()[result.stateId].status == 'active'
    }

    def "expired active request-state cleanup runs before its storage slot is reused"() {
        given:
        settingsMap.maxConcurrentWrites = 0
        def cleanupPaths = []
        script.metaClass.hubInternalGetRaw = { String path, Map params = null, Integer timeout = 30 ->
            cleanupPaths << path
            [status: 302, data: '']
        }
        Map seededMrtr = ['mrtr-expired-with-helper': [
            schemaVersion: 1, status: 'active', outerTool: 'hub_clone_native_app',
            leafTool: 'hub_clone_native_app', startedAt: 1L, updatedAt: 1L, expiresAt: 2L,
            rounds: 0, generation: 0, checkpoint: [clonerAppId: 77]
        ]]
        seedMrtrRecords(seededMrtr)
        Map binding = script._mrtrBinding('hub_call_rule', 'hub_call_rule',
            [ruleId: [941, 942], action: 'stop']) as Map

        when:
        Map result = script._mrtrReserve('hub_call_rule', 'hub_call_rule', binding, false) as Map

        then:
        result.accepted == true
        cleanupPaths == ['/installedapp/forcedelete/77/quiet']
        !mrtrRecords().containsKey('mrtr-expired-with-helper')
    }

    def "requestState is bound to the exact leaf tool and original arguments"() {
        given:
        settingsMap.enableWrite = true
        def ran = 0
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite { ran++ }
        def first = modernCall('hub_call_rule', [ruleId: [31, 32], action: 'stop'])
        String requestState = first.result.requestState

        when: 'the client changes the original arguments'
        def mismatchedArgs = modernCall('hub_call_rule', [ruleId: [31, 99], action: 'stop'], requestState)

        then:
        mismatchedArgs.error.code == -32602
        mismatchedArgs.error.message.contains('requestState')
        ran == 1

        when: 'the client changes the leaf tool'
        def mismatchedTool = modernCall('hub_set_rule', documentArgs(31), requestState)

        then:
        mismatchedTool.error.code == -32602
        mismatchedTool.error.message.contains('requestState')
        ran == 1
    }

    def "requestState binding includes a changed best-practice acknowledgment"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def original = [ruleId: [81, 82], action: 'stop', bestPracticeKey: 'original-key']
        def first = modernCall('hub_call_rule', original)

        when:
        def changed = modernCall('hub_call_rule',
            [ruleId: [81, 82], action: 'stop', bestPracticeKey: 'different-key'],
            first.result.requestState as String)

        then:
        changed.error.code == -32602
        changed.error.message.contains('requestState')
    }

    def "SHA-256 request binding separates payloads that collide under the legacy compact tuple"() {
        given: 'two equal-length payloads with identical 48-char edges and both Java hashes equal'
        String payloadA = 'PPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPP' +
            'AaBBAaAaBBBBAaBBBBBBAaAaBBBBBBAaBBAaBBBBAaAaBBBBAaBBAaAaAaBBBBAaBBAaAaBBBBBBBBBBAaAaAaBBBBBBAaAaBBBBBBBBBBBBBBAaBBAaBBBBAaBBAaBB' +
            'SSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSS'
        String payloadB = 'PPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPPP' +
            'BBAaBBAaBBBBBBAaBBBBAaBBBBAaAaBBAaAaBBAaBBBBAaBBBBAaAaBBAaAaBBBBBBAaBBBBBBBBBBBBAaAaBBAaBBAaBBBBAaAaBBBBBBBBAaBBAaBBBBBBAaAaAaBB' +
            'SSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSSS'
        String oldA = groovy.json.JsonOutput.toJson([importJson: payloadA])
        String oldB = groovy.json.JsonOutput.toJson([importJson: payloadB])

        expect:
        oldA != oldB
        oldA.length() == oldB.length()
        oldA.substring(0, 48) == oldB.substring(0, 48)
        oldA.substring(oldA.length() - 48) == oldB.substring(oldB.length() - 48)
        oldA.hashCode() == oldB.hashCode()
        oldA.reverse().hashCode() == oldB.reverse().hashCode()
        script._mrtrSha256('abc') ==
            'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'
        script._mrtrBinding('hub_import_native_app', 'hub_import_native_app',
            [importJson: payloadA]).argDigest !=
            script._mrtrBinding('hub_import_native_app', 'hub_import_native_app',
                [importJson: payloadB]).argDigest
    }

    def "large import binding persists only a fixed-size digest"() {
        given:
        settingsMap.maxConcurrentWrites = 0
        String importJson = '{"apps":[' + ('x' * 200000) + ']}'
        Map binding = script._mrtrBinding('hub_import_native_app',
            'hub_import_native_app', [importJson: importJson]) as Map

        when:
        Map admitted = script._mrtrReserve('hub_import_native_app',
            'hub_import_native_app', binding, false) as Map
        Map stored = mrtrRecords()[admitted.stateId] as Map

        then:
        admitted.accepted == true
        binding.argDigest ==~ /[0-9a-f]{64}/
        stored.argDigest == binding.argDigest
        !stored.toString().contains(importJson.substring(0, 100))
        stored.keySet().intersect(['canonicalArgs', 'originalArgs', 'importJson']).isEmpty()
    }

    def "a 2025-11-25 request that carries requestState is refused before any tool runs"() {
        given:
        settingsMap.enableWrite = true
        def ran = 0
        script.metaClass.toolRunRmRule = { Map a -> ran++; [success: true] }

        when:
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2025-11-25'])
        mcpDriver.pushBody([jsonrpc: '2.0', id: 31, method: 'tools/call', params: [name: 'hub_call_rule',
            arguments: [ruleId: [41, 42], action: 'stop'], requestState: 'mrtr-anything-1234567890']])
        script.handleMcpRequest()
        def refused = mcpDriver.parseResponseJson() as Map

        then:
        refused.error.code == -32602
        refused.error.message.contains('requestState requires MCP-Protocol-Version 2026-07-28 or later')
        ran == 0
    }

    def "unknown and expired requestState fail without dispatching a write"() {
        given:
        settingsMap.enableWrite = true
        def ran = 0
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite { ran++ }
        def original = [ruleId: [41, 42], action: 'stop']

        when:
        def unknown = modernCall('hub_call_rule', original, 'mrtr-does-not-exist-1234567890')

        then:
        unknown.error.code == -32602
        unknown.error.message.contains('Invalid or expired requestState')
        ran == 0

        when:
        def first = modernCall('hub_call_rule', original)
        String stateId = first.result.requestState
        mrtrRecords()[stateId].expiresAt = 1L
        boolean heldBeforeExpiry = mrtrRecords().containsKey(stateId)
        def expired = modernCall('hub_call_rule', original, stateId)

        then: 'the first slice ran once; the expired state dispatches nothing more'
        heldBeforeExpiry
        expired.error.code == -32602
        expired.error.message.contains('Invalid or expired requestState')
        ran == 1
    }

    def "legacy slow write keeps its ordinary remainder result and creates no MRTR state"() {
        given:
        settingsMap.enableWrite = true
        def ran = 0
        script.metaClass.toolRunRmRule = { Map a ->
            ran++
            [success: false, partial: true, ruleIds: [51, 52], results: [[success: true, ruleId: 51]], remainingRuleIds: [52]]
        }

        when:
        def response = mcpDriver.callTool('hub_call_rule', [ruleId: [51, 52], action: 'stop'])
        def inner = mcpDriver.parseInner(response)

        then:
        response.result.resultType == null
        inner.remainingRuleIds == [52]
        ran == 1
        mrtrRecords().isEmpty()
    }


    def "a call_rule rule that failed in an earlier slice and then succeeded on retry does not poison the terminal verdict"() {
        given: 'slice 1 banked a failure for rule 12; the continuation re-queued it and the retry succeeded'
        Map rec = [aggregate: [kind: 'call_rule',
                               results: [[ruleId: 11, success: true], [ruleId: 12, success: false]],
                               ruleIds: [11, 12]]]
        Map lastSlice = [success: true, ruleIds: [12, 13, 14],
                         results: [[ruleId: 12, success: true], [ruleId: 13, success: true],
                                   [ruleId: 14, success: true]]]

        when:
        def out = script._mrtrAggregateTerminal(rec, lastSlice)

        then: 'the retry outcome replaces the banked failure -- one row per rule, none failed'
        out.results.size() == 4
        out.results.count { it.ruleId == 12 } == 1
        out.results.every { it.success == true }

        and: 'so the operation reports the truth: every rule was actioned'
        out.success == true
        out.partial == false
        out.failedRuleIds == null
    }

    def "a driver batch that installed some entries across slices ends partial; an all-failed one does not"() {
        when:
        def mixed = script._mrtrAggregateTerminal(
            [aggregate: [kind: 'driver_installs', installs: [[success: true, driverId: '1']]]],
            [success: false, installs: [[success: false, error: 'bad source']]])
        def allFailed = script._mrtrAggregateTerminal(
            [aggregate: [kind: 'driver_installs', installs: [[success: false, error: 'x']]]],
            [success: false, installs: [[success: false, error: 'y']]])

        then:
        mixed.success == false
        mixed.partial == true
        script._writeOutcome(mixed).outcome == 'partial'
        !allFailed.containsKey('partial')
        script._writeOutcome(allFailed).outcome == 'failed'
    }

    def "a call_rule rule still failing after its retry keeps the terminal verdict failed"() {
        given: 'the negative pin -- collapsing to the LAST outcome must not hide a real failure'
        Map rec = [aggregate: [kind: 'call_rule', results: [[ruleId: 12, success: false]], ruleIds: [12]]]
        Map lastSlice = [success: true, ruleIds: [12], results: [[ruleId: 12, success: false]]]

        when:
        def out = script._mrtrAggregateTerminal(rec, lastSlice)

        then:
        out.results.size() == 1
        out.success == false
        out.failedRuleIds == [12]

        and: 'but NOT partial: every rule failed, so nothing was actioned. partial means some-actioned-some-not -- reporting an all-failed batch as partial would tell a client some rules landed when none did'
        out.partial == false
    }

    def "a call_rule batch with a mix of outcomes IS partial"() {
        given: 'the positive counterpart -- without this, partial:false everywhere would satisfy the pin above'
        Map rec = [aggregate: [kind: 'call_rule', results: [[ruleId: 12, success: true]], ruleIds: [12]]]
        Map lastSlice = [success: true, ruleIds: [13], results: [[ruleId: 13, success: false]]]

        when:
        def out = script._mrtrAggregateTerminal(rec, lastSlice)

        then: 'one actioned, one failed'
        out.results.size() == 2
        out.success == false
        out.partial == true
        out.failedRuleIds == [13]

        and: 'and the id ledger merges both rounds -- results[] and ruleIds are separate merges, so a dedupe that fixed only one would still ship a self-contradicting envelope'
        out.ruleIds.collect { it.toString() } == ['12', '13']
    }

    def "a continuation tail that narrows to one rule still contributes its row"() {
        given: 'the leaf takes its SCALAR path for a single id -- outcome reported top-level, no results[] -- which is the natural tail of any paginated batch'
        Map rec = [aggregate: [kind: 'call_rule', results: [[ruleId: 12, success: true]], ruleIds: [12]]]
        Map scalarTail = [success: false, ruleId: 13, ruleIds: [13], rmAction: 'stopRule button -> state.stopped=true',
                          error: 'rule 13 is broken']

        when:
        def out = script._mrtrAggregateTerminal(rec, scalarTail)

        then: 'the tail rule appears in the ledger rather than vanishing from it'
        out.results.size() == 2
        out.results*.ruleId.collect { it.toString() } == ['12', '13']

        and: 'the id ledger agrees with the rows -- these are separate merges and must not drift'
        out.ruleIds.collect { it.toString() } == ['12', '13']

        and: 'and its failure is attributable -- success:false with an empty failedRuleIds would name no culprit'
        out.success == false
        out.failedRuleIds == [13]
        out.partial == true

        and: 'the scalar tail\'s top-level ruleId is dropped: leaving it would name the tail rule as if it were the whole batch'
        !out.containsKey('ruleId')

        and: 'the note the leaf attaches to a row survives the synthesizer -- an allowlist silently drops whatever the leaf adds next'
        script._mrtrRuleResultRows([success: false, ruleId: 13, rmAction: 'noop',
                                    note: 'Rule was already stopped'])[0].note == 'Rule was already stopped'
    }

    def "a single-rule terminal keeps its top-level ruleId"() {
        given: 'the negative pin -- the field is legitimate when exactly one rule was asked for, so the strip must be conditional rather than unconditional'
        Map rec = [aggregate: [kind: 'call_rule', results: [], ruleIds: []]]
        Map lastSlice = [success: true, ruleId: 12, ruleIds: [12],
                         results: [[ruleId: 12, success: true]]]

        when:
        def out = script._mrtrAggregateTerminal(rec, lastSlice)

        then:
        out.ruleIds.collect { it.toString() } == ['12']
        out.ruleId == 12
    }

    def "the work-item sweep reaps by claim identity and never under a live worker"() {
        given: 'three items: no record, a record that has moved on to a LATER claim, and a genuinely executing one'
        Map workItems = scriptStaticField('MRTR_WORK_ITEMS') as Map
        Set live = scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set
        workItems['orphan'] = [stateId: 'gone', claimId: 'orphan', started: false,
                               arguments: [driverSource: 'x' * 64]]
        // Freshly queued AND its record is active, so nothing about its age marks it dead --
        // only the claimId mismatch does. This is the item an age ceiling would have held for
        // a full window while its record was already serving a different claim.
        workItems['superseded'] = [stateId: 'moved', claimId: 'superseded', started: true,
                                   arguments: [driverSource: 'z' * 64]]
        // Its record has ALSO moved on to a later claim, so claim identity alone would reap it.
        // The live marker is the only thing that can spare it -- delete the liveness line and
        // this item is gone, which is what makes the assertion below a guard rather than a
        // restatement of the superseded case.
        workItems['running'] = [stateId: 'alive', claimId: 'running', started: true,
                                arguments: [driverSource: 'y' * 64]]
        live.add('running')
        Map seededMrtr = [
            'moved': [status: 'active', claimId: 'claim-2', generation: 2, claimedGeneration: 2,
                      expiresAt: script.now() + 60000L],
            'alive': [status: 'active', claimId: 'claim-9', generation: 2, claimedGeneration: 2,
                      expiresAt: script.now() + 60000L]
        ]
        seedMrtrRecords(seededMrtr)

        when: 'a sweep runs'
        script._activeWrites()

        then: 'the orphan (a full copy of its call arguments) is released'
        workItems['orphan'] == null

        and: 'so is the superseded one, which no age ceiling could have seen'
        workItems['superseded'] == null

        and: 'the executing worker keeps its item even though its record moved on -- reaping under a live worker would break the slice mid-write'
        workItems['running'] != null
    }

    def "modern #operation staging cap preserves the latest recovery ledger and replays without writes"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        String tool = "hub_${operation}_native_app".toString()
        String importJson = '{"appReplacements":{"42":{"appLabel":"Source Rule"}}}'
        Map args = [confirm: true, stageDisabled: true] + (operation == 'clone'
            ? [sourceAppId: 100]
            : [parentHintAppId: 100, jsonContent: importJson])
        int cap = script._mrtrMaxContinuationSlices() as Integer
        int setupSlices = operation == 'clone' ? 3 : 2
        List targets = (250..(250 + cap)).toList()
        List expectedAttempted = targets.take(cap - setupSlices)
        List expectedStaged = expectedAttempted.findAll { it != 251 }
        List expectedRemaining = targets.drop(expectedAttempted.size())
        def disabled = []
        def posts = []
        def cleaned = []
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, 'Source Rule', 21)
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 0)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            nativeParentConfig(21, parentReads == 1
                ? [[id: 100, label: 'Source Rule']]
                : [[id: 100, label: 'Source Rule'], [id: 250, label: 'Source Rule clone']])
        }
        hubGet.register('/hub2/appsList') { params ->
            groovy.json.JsonOutput.toJson([apps: [[data: [id: 250],
                children: targets.drop(1).collect { [data: [id: it]] }]]])
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            if (path.startsWith('/installedapp/forcedelete/')) cleaned << path
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, data: '{"status":"success"}']
        }
        script.metaClass._timeBudgetExceeded = { Long start -> true }
        script.metaClass.toolSetAppDisabled = { Map disableArgs ->
            disabled << disableArgs.appId
            disableArgs.appId == 251 ? [success: false, error: 'denied'] : [success: true]
        }

        when: 'the first request runs the initialize slice'
        def first = modernCall(tool, args)
        String requestState = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        disabled.isEmpty()

        when: 'ordinary continuations commit and stage one target per slice'
        for (int round = 2; round < cap; round++) {
            def continued = modernCall(tool, args, requestState)
            assert continued.result.resultType == 'input_required'
        }

        then: 'the pre-cap checkpoint contains the earlier failure and has not attempted the final slice yet'
        mrtrRecords()[requestState].checkpoint.newAppId == 250
        mrtrRecords()[requestState].checkpoint.stageFailures*.appId == [251]
        disabled == expectedAttempted.take(expectedAttempted.size() - 1)
        cleaned.isEmpty()

        when: 'the actual MRTR cap finalizes the last staging continuation'
        def completed = modernCall(tool, args, requestState)
        def terminal = mcpDriver.parseInner(completed)
        int postsAfterCap = posts.size()

        then:
        completed.result.resultType == 'complete'
        completed.result.isError == true
        terminal.status == 'continuation_limit'
        terminal.success == false
        terminal.partial == true
        terminal.newAppId == 250
        terminal.stagedDisabled == expectedStaged
        terminal.stageFailures == [[appId: 251, kind: 'disable', error: 'denied']]
        terminal.stageRemaining == expectedRemaining
        terminal.error.contains('do NOT re-issue')
        terminal.error.contains('hub_set_app_disabled')
        terminal.error.contains('newAppId=250')
        terminal.mrtr.rounds == cap
        disabled == expectedAttempted
        cleaned == ['/installedapp/forcedelete/4242/quiet']
        parentReads == 2
        posts.count { it.path == '/installedapp/btn' && it.body.name == 'importNow' } == 2
        !mrtrRecords()[requestState].containsKey('checkpoint')

        when: 'a dropped cap response is replayed using the same requestState'
        def replay = modernCall(tool, args, requestState)

        then:
        replay.result.resultType == 'complete'
        replay.result.isError == true
        mcpDriver.parseInner(replay) == terminal
        posts.size() == postsAfterCap
        disabled == expectedAttempted
        cleaned == ['/installedapp/forcedelete/4242/quiet']

        where:
        operation << ['clone', 'import']
    }

    def "the continuation cap returns the per-rule ledger it is holding"() {
        given: 'a call_rule request one round below the cap, with two rules already banked and a third round still pausing'
        Map claim = [claimId: 'cap1', generation: 1]
        Map rec = [status: 'active', claimId: 'cap1', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule',
                               results: [[ruleId: 11, success: true], [ruleId: 12, success: false]],
                               ruleIds: [11, 12]]]
        Map seededMrtr = ['cap': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [13, 14], action: 'stop']]
        // ruleIds is the FULL list this slice was asked for and remainingRuleIds is a
        // subList of it -- the leaf derives one from the other, so a paused slice can never
        // report [13] with [14] remaining.
        Map slice = [success: true, ruleIds: [13, 14], results: [[ruleId: 13, success: true]],
                     remainingRuleIds: [14], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap', rec, claim, execArgs, slice)

        then: 'the request ends terminally at the cap rather than continuing'
        outcome.outcome == 'terminal'
        outcome.isError == true
        outcome.result.status == 'continuation_limit'

        and: 'the ledger it was already holding is handed back, not discarded for a go-look-at-the-hub note'
        outcome.result.results*.ruleId.collect { it.toString() } == ['11', '12', '13']
        outcome.result.ruleIds.collect { it.toString() } == ['11', '12', '13', '14']
        outcome.result.failedRuleIds == [12]

        and: 'the rules never reached are named -- failed and not-yet-reached are different sets'
        outcome.result.remainingRuleIds == [14]

        and: 'partial means some rules were actioned, the same definition the ordinary terminal uses'
        outcome.result.partial == true

        and: 'and it carries the provenance block consumers read'
        outcome.result.mrtr?.continued == true
    }

    def "a failed rule re-queued into the capped slice stays out of the never-reached list"() {
        given: 'rule 22 failed in an earlier slice and was re-queued behind the un-reached rule 23; the final slice ran out of budget after 23'
        Map claim = [claimId: 'cap4', generation: 1]
        Map rec = [status: 'active', claimId: 'cap4', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule',
                               results: [[ruleId: 21, success: true], [ruleId: 22, success: false]],
                               ruleIds: [21, 22]]]
        Map seededMrtr = ['cap4': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [23, 22], action: 'stop']]
        Map slice = [success: true, ruleIds: [23, 22], results: [[ruleId: 23, success: true]],
                     remainingRuleIds: [22], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap4', rec, claim, execArgs, slice)

        then: 'rule 22 was attempted, so it is a failed rule and not one never reached'
        outcome.result.status == 'continuation_limit'
        outcome.result.failedRuleIds == [22]
        !outcome.result.containsKey('remainingRuleIds')
        outcome.result.partial == true

        and: 'the re-issue set still carries it'
        outcome.result.note.contains('Re-issue [22]')
    }

    def "a run batch at the continuation cap re-issues only the rules never reached"() {
        given: 'rule 42 failed to run in an earlier slice; a failed run may still have run its actions'
        Map claim = [claimId: 'cap5', generation: 1]
        Map rec = [status: 'active', claimId: 'cap5', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule',
                               results: [[ruleId: 41, success: true], [ruleId: 42, success: false]],
                               ruleIds: [41, 42]]]
        Map seededMrtr = ['cap5': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [43, 44], action: 'actions']]
        Map slice = [success: true, ruleIds: [43, 44], results: [[ruleId: 43, success: true]],
                     remainingRuleIds: [44], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap5', rec, claim, execArgs, slice)

        then:
        outcome.result.status == 'continuation_limit'
        outcome.result.failedRuleIds == [42]
        outcome.result.note.contains('Re-issue [44] to run the rules never reached')
        !outcome.result.note.contains('42')
    }

    def "a device command batch at the continuation cap hands back its unsent entries"() {
        given: 'one slice below the cap, with one entry already sent'
        Map claim = [claimId: 'cap6', generation: 1]
        Map rec = [status: 'active', claimId: 'cap6', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_call_device_command', leafTool: 'hub_call_device_command',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'device_commands', results: [[success: true, deviceId: '1', command: 'on']]]]
        Map seededMrtr = ['cap6': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [commands: [[deviceId: '2', command: 'on'], [deviceId: '3', command: 'on']]]
        Map slice = [success: false, stoppedEarly: true, results: [[success: true, deviceId: '2', command: 'on']],
                     remainingCommands: [[deviceId: '3', command: 'on']]]

        when:
        def outcome = script._mrtrCommitSlice('cap6', rec, claim, execArgs, slice)

        then: 'the request ends terminally and names exactly the entries never sent'
        outcome.outcome == 'terminal'
        outcome.result.status == 'continuation_limit'
        outcome.result.remainingCommands == [[deviceId: '3', command: 'on']]
        outcome.result.note.contains('remainder')
        outcome.result.mrtr?.continued == true

        and: 'entries were sent, so the write is partial and its record must not read as safe to repeat'
        outcome.result.partial == true
        script._writeOutcome(outcome.result).outcome == 'partial'
    }

    def "an all-SUCCESS batch at the continuation cap is still partial"() {
        given: 'the case the two siblings leave open. The cap formula deliberately differs from the ordinary terminal, and unifying them on the terminal formula would silently report this batch as complete with rules still un-actioned'
        Map claim = [claimId: 'cap3', generation: 1]
        Map rec = [status: 'active', claimId: 'cap3', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule',
                               results: [[ruleId: 31, success: true]], ruleIds: [31]]]
        Map seededMrtr = ['cap3': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [32, 33], action: 'stop']]
        Map slice = [success: true, ruleIds: [32, 33], results: [[ruleId: 32, success: true]],
                     remainingRuleIds: [33], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap3', rec, claim, execArgs, slice)

        then: 'every banked rule succeeded, but rule 33 was never reached -- that is partial'
        outcome.result.status == 'continuation_limit'
        outcome.result.partial == true
        !outcome.result.failedRuleIds
        outcome.result.remainingRuleIds == [33]

        and: 'and the note names the re-issue set rather than sending the caller to the hub'
        outcome.result.note.contains('33')
    }

    def "an all-failed batch at the continuation cap is a failure, not a partial one"() {
        given: 'the negative pin -- keying partial on "anything banked" would be structurally always true here, since reaching the cap requires a banked row'
        Map claim = [claimId: 'cap2', generation: 1]
        Map rec = [status: 'active', claimId: 'cap2', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule',
                               results: [[ruleId: 21, success: false]], ruleIds: [21]]]
        Map seededMrtr = ['cap2': rec]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [22, 23], action: 'stop']]
        Map slice = [success: false, ruleIds: [22, 23], results: [[ruleId: 22, success: false]],
                     remainingRuleIds: [23], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap2', rec, claim, execArgs, slice)

        then: 'every rule failed, so nothing was actioned'
        outcome.result.status == 'continuation_limit'
        outcome.result.partial == false
        outcome.result.failedRuleIds.collect { it.toString() } == ['21', '22']
    }

    def "abandoning a claimed request releases its queued work item on the next sweep"() {
        given: 'a claimed active record with a queued slice payload'
        Map workItems = scriptStaticField('MRTR_WORK_ITEMS') as Map
        Map claim = [claimId: 'c1', generation: 1]
        Map rec = [status: 'active', claimId: 'c1', claimedGeneration: 1, generation: 1,
                   outerTool: 'hub_set_rule', leafTool: 'hub_set_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L]
        Map seededMrtr = ['s1': rec]
        seedMrtrRecords(seededMrtr)
        workItems['c1'] = [stateId: 's1', claimId: 'c1', started: false,
                           arguments: documentArgs(31)]

        when: 'the request is abandoned and any later write sweeps'
        script._mrtrAbandon('s1', rec, claim, 'test-abandon')
        script._activeWrites()

        then: 'the item is released. Abandon both ends the claim and drops the record out of active, so this pins the OUTCOME rather than isolating which of the two the sweep noticed -- deleting the sweep is what turns it red'
        workItems['c1'] == null
    }


    // -------- slow reads --------

    private void registerLogsJson(AtomicInteger fetches, int jobCount) {
        hubGet.register('/logs/json') { params ->
            fetches.incrementAndGet()
            groovy.json.JsonOutput.toJson([
                uptime: '2d',
                jobs: (1..jobCount).collect { [id: "app${it}Once.run".toString(), name: "Job${it}".toString(), link: "/installedapp/configure/${it}".toString(), recurring: false, methodName: 'run', nextRun: 'soon'] },
                runningJobs: [], hubCommands: []
            ])
        }
    }

    @spock.lang.Unroll
    def "cold gateway hub_get_logs #mode with #argumentForm inner args continues until the read is complete"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 3)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        Map args = [tool: 'hub_get_logs', args: argumentForm == 'map' ? [mode: mode] : groovy.json.JsonOutput.toJson([mode: mode])]

        when: 'the cold fetch is queued but cannot complete during the request'
        def first = modernCall('hub_manage_logs', args)
        String stateId = first.result.requestState

        then: 'a pending read is a protocol continuation, never a complete in_progress payload'
        first.error == null
        first.result.resultType == 'input_required'
        stateId?.startsWith('mrtr-')
        !first.result.containsKey('content')
        fetches.get() == 0
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runLogsJsonFetch']
        script._activeWrites().isEmpty()

        when: 'the client echoes its original arguments while the fetch remains queued'
        def waiting = modernCall('hub_manage_logs', args, stateId)

        then:
        waiting.error == null
        waiting.result.resultType == 'input_required'
        waiting.result.requestState == stateId
        fetches.get() == 0
        runInMillisCalls.size() == 1

        when: 'the worker publishes and the same call resumes'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def completed = modernCall('hub_manage_logs', args, stateId)
        def inner = mcpDriver.parseInner(completed)

        then:
        completed.error == null
        completed.result.resultType == 'complete'
        completed.result.isError != true
        inner.status != 'in_progress'
        mode == 'devices' ? inner.uptime == '2d' : inner.count == 3
        inner.snapshot.background == true
        inner.mrtr.continued == true
        fetches.get() == 1
        runInMillisCalls.size() == 1
        script._activeWrites().isEmpty()

        where:
        [mode, argumentForm] << [['devices', 'scheduledJobs'], ['map', 'encoded object']].combinations()
    }

    @spock.lang.Unroll
    def "malformed gateway inner args #innerArgs remain rejected before any read or continuation"() {
        given:
        settingsMap.enableRead = true
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 3)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })

        when:
        def refused = modernCall('hub_manage_logs', [tool: 'hub_get_logs', args: innerArgs])

        then:
        refused.error.code == -32602
        refused.error.message.contains("Gateway arg 'args'")
        refused.result == null
        fetches.get() == 0
        runInMillisCalls.isEmpty()
        mrtrRecords().isEmpty()
        script._activeWrites().isEmpty()

        where:
        innerArgs << ['not JSON', '[]', 'null', 'true', '42']
    }

    def "a budgeted hub_get_logs list of modes continues through requestState and its replay is bounded by the tab snapshot"() {
        given:
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 3)
        hubGet.register('/logs/eventsJson') { params -> '[{"name":"mode","value":"Day","unit":null,"date":"2009-02-13T23:00:00.000+0000"}]' }
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [tool: 'hub_get_logs', args: [mode: ['scheduledJobs', 'runningJobs', 'locationEvents']]]

        when: 'round zero schedules the one Logs page fetch and is still pending'
        def preflight = modernCall('hub_read_diagnostics', args)
        String stateId = preflight.result.requestState

        then:
        preflight.result.resultType == 'input_required'
        runInMillisCalls.size() == 1
        fetches.get() == 0

        when: 'the worker lands and the client continues'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def done = modernCall('hub_read_diagnostics', args, stateId)
        def inner = mcpDriver.parseInner(done)
        def rec = (mrtrRecords() as Map)[stateId] as Map

        then: 'every tab answers from the one fetch, and the terminal record expires with that snapshot'
        done.result.resultType == 'complete'
        fetches.get() == 1
        inner.modes.scheduledJobs.count == 3
        inner.modes.runningJobs.count == 0
        inner.modes.locationEvents.entries == [[name: 'mode', value: 'Day', date: '2009-02-13T23:00:00.000+0000']]
        inner.modes.locationEvents.nullFields == ['unit']
        !inner.modes.scheduledJobs.containsKey('snapshot')
        rec.expiresAt == (inner.snapshot.fetchedAt as Long) + 30000L
    }

    def "a hub_get_logs list whose tabs were fetched at different times bounds its replay by the older fetch"() {
        given:
        RUN_IN_MILLIS_OVERRIDE.set(null) // the worker stays queued until the spec runs it
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 2)
        hubGet.register('/logs/past/json') { params -> groovy.json.JsonOutput.toJson(['2026-09-06 12:00:00.000\tINFO\tapp|1|A|hello']) }
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [tool: 'hub_get_logs', args: [mode: ['past', 'scheduledJobs']]]

        when: 'both background reads are started in the first leg'
        String stateId = modernCall('hub_read_diagnostics', args).result.requestState
        def pastJob = runInMillisCalls.find { it[1] == 'runNativeLogFetch' }
        def jobsJob = runInMillisCalls.find { it[1] == 'runLogsJsonFetch' }

        then:
        stateId
        pastJob && jobsJob

        when: 'the past read lands first, the Logs page 10 s later'
        script.runNativeLogFetch(pastJob[2].data as Map)
        long pastAt = virtualNow.get()
        virtualNow.addAndGet(10000L)
        script.runLogsJsonFetch(jobsJob[2].data as Map)
        def done = modernCall('hub_read_diagnostics', args, stateId)
        def inner = mcpDriver.parseInner(done)
        def rec = (mrtrRecords() as Map)[stateId] as Map

        then:
        done.result.resultType == 'complete'
        inner.modes.past.count == 1
        inner.modes.scheduledJobs.count == 2
        rec.expiresAt == pastAt + script._logsJsonSnapshotTtlMs()
    }

    def "a budgeted hub_get_logs job read continues through requestState while its background fetch runs, holding no write slot"() {
        given: 'the Write master is OFF (a read must not need it) and the write cap is already full'
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        settingsMap.useGateways = true
        settingsMap.maxConcurrentWrites = 1
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 120)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        assert script._writeReserveRequest('hub_set_rule', 'legacy').accepted == true
        def args = [tool: 'hub_get_logs', args: [mode: 'scheduledJobs', cursor: '']]

        when: 'round zero runs the read: the fetch is scheduled and observed, and is still pending'
        def preflight = modernCall('hub_read_diagnostics', args)
        String stateId = preflight.result.requestState

        then: 'a requestState is reserved despite the full write cap; nothing ran on the request thread'
        preflight.error == null
        preflight.result.resultType == 'input_required'
        stateId?.startsWith('mrtr-')
        fetches.get() == 0
        runInMillisCalls.size() == 1
        runInMillisCalls[0][0..1] == [10, 'runLogsJsonFetch']
        script._activeWrites()*.tool == ['hub_set_rule']

        when: 'the client continues while the worker is still queued'
        def leg1 = modernCall('hub_read_diagnostics', args, stateId)

        then: 'same state, no second worker, still not an active write'
        leg1.error == null
        leg1.result.resultType == 'input_required'
        leg1.result.requestState == stateId
        fetches.get() == 0
        runInMillisCalls.size() == 1
        script._activeWrites()*.tool == ['hub_set_rule']

        when: 'the worker lands the snapshot; five seconds later the client continues'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        virtualNow.addAndGet(5000L)
        def leg2 = modernCall('hub_read_diagnostics', args, stateId)
        def inner = mcpDriver.parseInner(leg2)

        then: 'one normal complete result, paged, carrying the continuation and snapshot provenance'
        leg2.error == null
        leg2.result.resultType == 'complete'
        !leg2.result.isError
        fetches.get() == 1
        inner.count == 100
        inner.total == 120
        inner.nextCursor == "100@${inner.snapshot.fetchedAt}".toString()
        inner.snapshot.background == true
        inner.snapshot.ageMs == 5000
        inner.mrtr.continued == true
        inner.mrtr.rounds == 2

        when: 'the final response is replayed under the same state'
        def replay = mcpDriver.parseInner(modernCall('hub_read_diagnostics', args, stateId))
        def rec = (mrtrRecords() as Map)[stateId] as Map

        then: 'the terminal record holds a marker, not the payload; the replay re-reads the cached snapshot; the record expires with that snapshot, clocked from its fetch'
        replay.total == 120
        replay.nextCursor == "100@${inner.snapshot.fetchedAt}".toString()
        fetches.get() == 1
        rec.status == 'terminal'
        rec.terminalResult == [__slowReadReplay: true, tool: 'hub_get_logs']
        rec.expiresAt == (inner.snapshot.fetchedAt as Long) + 30000L
        (rec.expiresAt as Long) < (rec.finishedAt as Long) + 30000L

        when: 'the snapshot ages out and the same state is replayed'
        virtualNow.set((inner.snapshot.fetchedAt as Long) + 30000L)
        def late = modernCall('hub_read_diagnostics', args, stateId)

        then: 'an expired state, never a refetch or an in_progress inside a completed envelope'
        late.error.code == -32602
        late.error.message.contains('expired requestState')
        fetches.get() == 1
    }

    def "the sweep caps read and write records separately, so read traffic never evicts a write terminal"() {
        given: 'sixteen write terminals still inside their replay window, and the read pool full'
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 1)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def pool = [:]
        int writeCap = script._mrtrMaxRecords() as Integer
        int readCap = script._mrtrMaxReadRecords() as Integer
        (1..writeCap).each {
            pool["mrtr-wterm-${it}".toString()] = fakeRecord('hub_set_rule', 1234567890000L - 100000L - it) +
                [status: 'terminal', terminalResult: [success: true], terminalIsError: false]
        }
        (1..readCap).each { pool["mrtr-read-${it}".toString()] = fakeRecord('hub_get_logs', 1234567890000L - it) }
        Map seededMrtr = pool
        seedMrtrRecords(seededMrtr)

        when: 'a read arrives (its reserve runs the sweep) and is refused on the read cap'
        def refused = mcpDriver.parseInner(modernCall('hub_get_logs', [mode: 'devices', limit: 1]))
        def after = mrtrRecords() as Map

        then: 'every write terminal survived; the combined count is over 16 by design'
        refused.status == 'request_state_capacity'
        after.keySet().count { it.startsWith('mrtr-wterm-') } == writeCap
        after.size() == writeCap + readCap
    }

    def "a budgeted read whose snapshot is already cached answers in one round trip with no request state"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 3)
        script._logsJsonFetchAndPublish()

        when:
        def only = modernCall('hub_get_logs', [mode: 'scheduledJobs', cursor: ''])
        def inner = mcpDriver.parseInner(only)

        then:
        only.result.resultType == 'complete'
        inner.count == 3
        inner.snapshot.background == false
        inner.mrtr == null
        fetches.get() == 1
        runInMillisCalls.isEmpty()
        mrtrRecords().isEmpty()
    }

    def "a budgeted read whose fetch lands inside round zero's observe window answers in one round trip"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 2)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            // The platform runs the worker while round zero is still observing.
            script.runLogsJsonFetch(call[2].data as Map)
        })

        when:
        def only = modernCall('hub_get_logs', [mode: 'devices', limit: 1])
        def inner = mcpDriver.parseInner(only)

        then:
        only.result.resultType == 'complete'
        inner.uptime == '2d'
        inner.snapshot.background == true
        fetches.get() == 1
        mrtrRecords().isEmpty()
    }

    private Map fakeRecord(String leaf, long at) {
        Map rec = [schemaVersion: 1, status: 'active', outerTool: leaf, leafTool: leaf, argDigest: "d-${at}".toString(),
         startedAt: at, updatedAt: at, expiresAt: at + 600000L, rounds: 1, generation: 1]
        if ((script.getReadOnlyToolNames() as Set).contains(leaf)) rec.read = true
        return rec
    }

    def "read and write request-state records are capped separately, so neither class can starve the other"() {
        given: 'the write pool is full and the read pool is full'
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.maxConcurrentWrites = 0
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 1)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def pool = [:]
        int writeCap = script._mrtrMaxRecords() as Integer
        int readCap = script._mrtrMaxReadRecords() as Integer
        (1..writeCap).each { pool["mrtr-write-${it}".toString()] = fakeRecord('hub_set_rule', 1234567890000L - it) }
        (1..readCap).each { pool["mrtr-read-${it}".toString()] = fakeRecord('hub_get_logs', 1234567890000L - it) }
        Map seededMrtr = pool
        seedMrtrRecords(seededMrtr)

        when: 'a new read arrives with every read slot active'
        def readRefused = mcpDriver.parseInner(modernCall('hub_get_logs', [mode: 'scheduledJobs', cursor: '']))

        then: 'it is refused on the READ cap, and the write records were untouched'
        readRefused.status == 'request_state_capacity'
        readRefused.limit == readCap
        (mrtrRecords() as Map).keySet().count { it.startsWith('mrtr-write-') } == writeCap

        when: 'one read record finishes and a read arrives again'
        def finished = [:] + (mrtrRecords() as Map)
        finished['mrtr-read-1'] = [:] + (finished['mrtr-read-1'] as Map) + [status: 'terminal']
        seededMrtr = finished
        seedMrtrRecords(seededMrtr)
        def readOk = modernCall('hub_get_logs', [mode: 'scheduledJobs', cursor: ''])

        then: 'the read pool made room among reads only; the full write pool did not block it'
        readOk.result.resultType == 'input_required'
        (mrtrRecords() as Map).keySet().count { it.startsWith('mrtr-write-') } == writeCap

        when: 'a write arrives with every write slot active but read slots available'
        def freed = [:] + (mrtrRecords() as Map)
        freed.remove('mrtr-read-2')
        seededMrtr = freed
        seedMrtrRecords(seededMrtr)
        def writeRefused = mcpDriver.parseInner(modernCall('hub_call_rule', [ruleId: [401, 402], action: 'stop']))

        then: 'it is refused on the WRITE cap; free read slots do not count for it'
        writeRefused.status == 'request_state_capacity'
        writeRefused.limit == writeCap
    }

    def "a budgeted read whose fetch fails is a terminal isError result, not a successful envelope"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        hubGet.register('/logs/json') { params -> throw new RuntimeException('logs page 500') }
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [mode: 'apps', limit: 1]

        when:
        String stateId = modernCall('hub_get_logs', args).result.requestState
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        def terminal = modernCall('hub_get_logs', args, stateId)
        def rec = (mrtrRecords() as Map)[stateId] as Map

        then:
        terminal.result.resultType == 'complete'
        terminal.result.isError == true
        mcpDriver.parseInner(terminal).error.contains('logs page 500')
        rec.terminalIsError == true
        rec.terminalResult.isError == true
    }

    // Issue 584: success:false alone (no isError in the payload) decides the stored terminal.
    def "a slow read that ends success:false without isError is stored and replayed as that failure"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def calls = new AtomicInteger(0)
        script.metaClass.toolGetHubInfo = { a ->
            calls.incrementAndGet() == 1 ? [status: 'in_progress', tool: 'hub_get_info', retryable: true]
                : [success: false, error: 'hub info unavailable']
        }

        when:
        String stateId = modernCall('hub_get_info', [:]).result.requestState
        def terminal = modernCall('hub_get_info', [:], stateId)
        def rec = (mrtrRecords() as Map)[stateId] as Map
        def replay = modernCall('hub_get_info', [:], stateId)

        then: 'the failure itself is retained, not the re-run marker'
        stateId != null
        terminal.result.resultType == 'complete'
        terminal.result.isError == true
        rec.terminalIsError == true
        rec.terminalResult.success == false
        !rec.terminalResult.containsKey('__slowReadReplay')
        !rec.terminalResult.containsKey('isError')

        and: 'the replay returns it without running the read again'
        replay.result.isError == true
        mcpDriver.parseInner(replay) == mcpDriver.parseInner(terminal)
        calls.get() == 2

        where:
        useGateways << [true, false]
    }

    def "a budgeted read answered in round zero with success:false is sent as isError"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        script.metaClass.toolGetHubInfo = { a -> [success: false, error: 'hub info unavailable'] }

        when:
        def only = modernCall('hub_get_info', [:])

        then:
        only.error == null
        only.result.resultType == 'complete'
        only.result.isError == true
        mcpDriver.parseInner(only).error == 'hub info unavailable'
        mrtrRecords().isEmpty()

        where:
        useGateways << [true, false]
    }

    def "a read whose worker never lands ends with a read-specific timeout terminal, never the write cap text"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 1)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [mode: 'scheduledJobs', cursor: '']

        when: 'the client keeps continuing while the worker stays queued'
        String stateId = modernCall('hub_get_logs', args).result.requestState
        def legs = []
        int cap = script._mrtrMaxContinuationSlices() as Integer
        (1..cap).each { legs << modernCall('hub_get_logs', args, stateId) }
        def last = legs[-1]
        def inner = mcpDriver.parseInner(last)

        then: 'every leg but the last continued; round zero plus the legs observed well past the fetch timeout'
        legs[0..-2].every { it.result.resultType == 'input_required' }
        last.result.resultType == 'complete'
        last.result.isError == true
        inner.status == 'slow_read_timeout'
        inner.note.contains('No hub state was changed')
        !inner.note.contains('committed')
        inner.mrtr.rounds == cap
        virtualNow.get() - 1234567890000L >= 30000L
        fetches.get() == 0
        runInMillisCalls.size() == 1

        when: 'the worker finally lands and the client starts a fresh identical call'
        script.runLogsJsonFetch(runInMillisCalls[0][2].data as Map)
        String fresh = modernCall('hub_get_logs', args).result.requestState
        def served = mcpDriver.parseInner(modernCall('hub_get_logs', args, fresh))

        then:
        served.count == 1
        fetches.get() == 1
    }

    def "a read preflight is refused when the Read master is off and reserves no request state"() {
        given:
        settingsMap.enableRead = false
        settingsMap.enableWrite = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }

        when:
        def refused = modernCall('hub_get_logs', [mode: 'devices', limit: 5])

        then:
        refused.error == null
        refused.result.isError == true
        mcpDriver.parseInner(refused).error.contains('Read tools are disabled')
        mrtrRecords().isEmpty()
    }

    def "an unbudgeted read is not continuation-eligible: one modern call, inline fetch, no worker"() {
        given:
        settingsMap.enableRead = true
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 2)

        when:
        def only = modernCall('hub_get_logs', [mode: 'apps', limit: 1])

        then:
        only.result.resultType == 'complete'
        fetches.get() == 1
        runInMillisCalls.isEmpty()
        mcpDriver.parseInner(only).uptime == '2d'
        mrtrRecords().isEmpty()
    }

    def "the mandatory best-practice gate never blocks a read preflight, and still blocks a write one"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }

        when: 'a read with no bestPracticeKey'
        def read = modernCall('hub_get_logs', [mode: 'scheduledJobs', cursor: ''])

        then:
        read.error == null
        read.result.resultType in ['input_required', 'complete']
        !read.result.isError

        when: 'a write with no bestPracticeKey'
        def write = modernCall('hub_call_rule', [ruleId: [401, 402], action: 'stop'])

        then:
        write.result.isError == true
        mcpDriver.parseInner(write).error.contains('Mandatory best-practice acknowledgment')
    }

    def "modern gateway preflight validation refusal is error logged without reserving or executing"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.enableMandatoryBPS = true
        settingsMap.useGateways = true
        def executions = []
        script.metaClass.toolRunRmRule = { a -> executions << new LinkedHashMap(a); [success: true] }
        def args = [tool: 'hub_call_rule', args: [ruleId: [401, 402], action: 'stop']]
        def observations = [:]

        when:
        ['error', 'debug'].each { threshold ->
            settingsMap.mcpLogLevel = threshold
            def buffer = script.initDebugLogs()
            buffer.entries.clear()
            script.log.messages.clear()
            def response = modernCall('hub_manage_native_rules_and_apps', args)
            def visible = script.toolGetHubLogs([mode: 'mcp', level: 'error', component: 'server'])
            observations[threshold] = [response: response, visible: visible,
                                       nativeLines: new ArrayList(script.log.messages)]
        }

        then:
        observations.error.response.result.isError == true
        mcpDriver.parseInner(observations.error.response).error == mcpDriver.parseInner(observations.debug.response).error
        mcpDriver.parseInner(observations.error.response).error.contains('Mandatory best-practice acknowledgment')
        observations.values().every { observation ->
            observation.visible.entries.size() == 1 &&
                observation.visible.entries[0].level == 'error' &&
                observation.visible.entries[0].details.tool == 'hub_call_rule' &&
                observation.visible.entries[0].details.gateway == 'hub_manage_native_rules_and_apps' &&
                observation.nativeLines.any { it.startsWith('error:') }
        }
        executions.isEmpty()
        mrtrRecords().isEmpty()
    }

    def "continuation-eligible write surfaces and the server instructions carry the client-error hint in #mode mode"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.useGateways = gateways
        // No request context here, so the catalog is built for a legacy-era caller.
        String hint = script._writeRecoveryHint(false) as String

        when:
        def tools = script.getToolDefinitions() as List
        def byName = tools.collectEntries { [(it.name): it] }

        Set writeLeaves = (script.getAllToolDefinitions()*.name as Set) - (script.getReadOnlyToolNames() as Set) -
            (script._mrtrInRequestTools() as Set)
        Map gatewayConfig = script.getGatewayConfig() as Map
        // Every advertised surface that IS a continuation write, or a gateway that exposes one.
        List expectedHinted = gateways
            ? tools*.name.findAll { String n ->
                writeLeaves.contains(n) || (gatewayConfig[n]?.tools ?: []).any { writeLeaves.contains(it) } }
            : []

        then: 'the instructions always carry the hint; gateway surfaces carry it exactly once, the size-capped flat catalog does not'
        hint.contains('then read the target itself')
        !hint.contains('joins')
        (script.serverInstructions(false) as String).count(hint) == 1
        !expectedHinted.isEmpty() == gateways
        expectedHinted.every { (byName[it].description as String).count(hint) == 1 &&
            (byName[it].description as String).endsWith(hint) }
        (tools*.name - expectedHinted).every { !(byName[it].description as String).contains(hint) }
        unhinted.every { byName[it] != null && !(byName[it].description as String).contains(hint) }
        tools.findAll { (it.description as String).contains(hint) }.every {
            it.annotations?.readOnlyHint != true
        }

        where:
        mode      | gateways | unhinted
        'gateway' | true     | ['hub_read_devices', 'hub_read_rules', 'hub_get_info', 'hub_update_firmware']
        'flat'    | false    | ['hub_manage_virtual_device', 'hub_update_device', 'hub_set_rule',
                               'hub_get_info', 'hub_list_devices', 'hub_call_device_command']
    }

    def "an identical call after the write completed is a new operation, not a replay"() {
        given:
        settingsMap.enableWrite = true
        def ran = new AtomicInteger(0)
        script.metaClass.toolRunRmRule = { Map a ->
            ran.incrementAndGet()
            [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        def args = [ruleId: [61, 62], action: 'stop']

        when:
        def first = modernCall('hub_call_rule', args)
        def repeat = modernCall('hub_call_rule', args)

        then: 'the terminal record is not a coalescing target; the client-error hint tells models to read first'
        first.result.resultType == 'complete'
        repeat.result.resultType == 'complete'
        !repeat.result.containsKey('rejoined')
        ran.get() == 2
        (mrtrRecords() as Map).size() == 2
    }

    def "a coalescing slow read carries the rejoined marker on its state-only reply"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 2)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [mode: 'scheduledJobs', cursor: '']

        when: 'the fetch is queued but not landed, and an identical read arrives'
        def first = modernCall('hub_get_logs', args)
        def duplicate = modernCall('hub_get_logs', args)

        then:
        first.result.resultType == 'input_required'
        !first.result.containsKey('rejoined')
        duplicate.result.resultType == 'input_required'
        duplicate.result.requestState == first.result.requestState
        duplicate.result.rejoined == true
        runInMillisCalls.size() == 1
    }

    def "a rejoined call that observes the original finishing gets its result marked rejoined"() {
        given:
        settingsMap.enableWrite = true
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': 'hub_call_rule'
        ])
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def ran = new AtomicInteger(0)
        script.metaClass.toolRunRmRule = { Map a ->
            ran.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }]
        }
        // The duplicate's contention wait releases the owner on its first pause and waits
        // for it to finish, so the next claim observes the retained terminal result.
        def ownerDone = new CountDownLatch(1)
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            release.countDown()
            assert ownerDone.await(5, TimeUnit.SECONDS) : 'Owner completion wait timed out inside the mock callback'
        })
        def args = [ruleId: [71, 72], action: 'stop']
        def winner = new AtomicReference()
        def failure = new AtomicReference()
        Thread first = Thread.start {
            try { winner.set(directCall(script, 2201, 'hub_call_rule', args)) }
            catch (Throwable t) { failure.set(t) }
            finally { ownerDone.countDown() }
        }

        when:
        assert entered.await(5, TimeUnit.SECONDS)
        def duplicate = directCall(script, 2202, 'hub_call_rule', args)
        first.join(5000)
        def duplicateInner = mcpDriver.parseInner(duplicate)

        then: 'one execution; the duplicate receives the retained outcome and knows it did not run'
        !first.alive
        failure.get() == null
        ran.get() == 1
        winner.get().result.resultType == 'complete'
        duplicate.result.resultType == 'complete'
        duplicateInner.rejoined == true
        duplicateInner.success == true

        and: 'the marker is on the duplicate\'s copy only: the owner and the retained terminal stay unmarked'
        mcpDriver.parseInner(winner.get()).rejoined == null
        ((mrtrRecords() as Map).values().first() as Map).terminalResult.rejoined == null

        cleanup:
        release.countDown()
        first?.join(5000)
    }


    private List autoContinueJobs() { runInCalls.findAll { it[1] == 'runMrtrAutoContinue' } }

    @spock.lang.Unroll
    def "the server resumes a paused synchronous multi-rule write inline (#shape call)"() {
        given:
        settingsMap.enableWrite = true
        settingsMap.useGateways = (shape == 'gateway')
        def ranWith = []
        script.metaClass.toolRunRmRule = { Map a ->
            ranWith << new LinkedHashMap(a)
            ranWith.size() == 1
                ? [success: false, partial: true, ruleIds: [81, 82], results: [[success: true, ruleId: 81]], remainingRuleIds: [82]]
                : [success: true, partial: false, ruleIds: [82], results: [[success: true, ruleId: 82]]]
        }
        String tool = shape == 'gateway' ? 'hub_manage_rule_machine' : 'hub_call_rule'
        def leaf = [ruleId: [81, 82], action: 'stop']
        def args = shape == 'gateway' ? [tool: 'hub_call_rule', args: leaf] : leaf

        when:
        def first = modernCall(tool, args)
        String stateId = first.result.requestState
        Map stored = new LinkedHashMap(mrtrRecords()[stateId].nextArguments as Map)
        def jobs = autoContinueJobs()
        script.runMrtrAutoContinue(new LinkedHashMap(jobs[0][2].data as Map))
        def replay = modernCall(tool, args, stateId)
        def inner = mcpDriver.parseInner(replay)

        then: 'no slice inherits round 1 budget clock, at the gateway level or the leaf level'
        first.result.resultType == 'input_required'
        jobs.size() == 1
        !stored.containsKey('__reqT0')
        ranWith.size() == 2
        ranWith[1].ruleId == [82]
        !ranWith[1].containsKey('__reqT0')
        replay.result.resultType == 'complete'
        inner.success == true
        inner.results*.ruleId == [81, 82]
        inner.mrtr.rounds == 2

        where:
        shape << ['flat', 'gateway']
    }

    def "a settings save schedules the server's resume of a paused write again"() {
        given: 'a paused write whose resume job initialize() is about to cancel, and a paused read the server never resumes'
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        String stateId = modernCall('hub_call_rule', [ruleId: [93, 94], action: 'stop']).result.requestState
        mrtrRecords().put('mrtr-paused-read-0000000001', [status: 'active', read: true, generation: 1,
            outerTool: 'hub_get_logs', leafTool: 'hub_get_logs', nextArguments: [mode: 'jobs'],
            startedAt: script.now(), expiresAt: script.now() + 60000L])
        runInCalls.clear()

        when:
        script.initialize()

        then:
        autoContinueJobs()*.getAt(2)*.data*.stateId == [stateId]
    }

    def "an expired or already-terminal record is not resumed by the server"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [91, 92], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState
        Map job = new LinkedHashMap(autoContinueJobs()[0][2].data as Map)
        int ranBefore = 0
        script.metaClass.toolRunRmRule = { Map a -> ranBefore++; [success: true] }

        when: 'the record expired while nobody resumed it'
        mrtrRecords()[stateId].expiresAt = 1L
        boolean heldBeforeExpiry = mrtrRecords().containsKey(stateId)
        script.runMrtrAutoContinue(job)

        then:
        heldBeforeExpiry
        ranBefore == 0
    }

    def "a continuation refused before it runs names what did not run, on both continuation paths"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def slurp = { Map r -> new groovy.json.JsonSlurper().parseText(r.result.content[0].text as String) as Map }

        when: 'the client continues after Write was turned off'
        String clientState = modernCall('hub_call_rule', [ruleId: [61, 62, 63], action: 'stop']).result.requestState
        settingsMap.enableWrite = false
        Map client = slurp(modernCall('hub_call_rule', [ruleId: [61, 62, 63], action: 'stop'], clientState))

        then:
        client.remainingRuleIds == [62, 63]
        client.aggregate != null
        client.note.contains('ran nothing')

        when: "the server's own continuation is refused the same way"
        settingsMap.enableWrite = true
        runInCalls.clear()
        String serverState = modernCall('hub_call_rule', [ruleId: [71, 72], action: 'stop']).result.requestState
        settingsMap.enableWrite = false
        script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[0][2].data as Map))
        Map stored = mrtrRecords()[serverState].terminalResult as Map

        then:
        stored.remainingRuleIds == [72]
        stored.note.contains('ran nothing')
    }

    def "a validation refusal keeps the rejoined marker on both rendering paths"() {
        given: 'the marker is set by the reservation, then a post-claim gate refuses the call'
        settingsMap.enableWrite = true

        when: 'the shared validation renderer is told the call had coalesced'
        def refusal = mcpDriver.decodeToolCallResponse(script._renderValidationError(
            41, 'hub_call_rule', 'hub_call_rule', [ruleId: [95, 96], action: 'stop'],
            'Write tools are disabled.', true) as Map)

        then: 'it is a validation result that still identifies itself as a rejoin'
        refusal.error == null
        refusal.result.isError == true
        mcpDriver.parseInner(refusal).rejoined == true
        mcpDriver.parseInner(refusal).error.contains('Write tools are disabled')

        when: 'a terminal device-validation result carrying the marker is re-rendered'
        def device = mcpDriver.decodeToolCallResponse(script._renderToolResult(
            42, 'hub_manage_virtual_device', 'hub_manage_virtual_device', [confirm: true],
            [__workerValidation: 'Device not found: 999', rejoined: true], true) as Map)

        then: 'the recursive render preserves it too'
        device.error == null
        device.result.isError == true
        mcpDriver.parseInner(device).rejoined == true
        mcpDriver.parseInner(device).error.contains('Device not found: 999')

        and: 'a protocol fault is unaffected by the marker and stays a JSON-RPC error'
        script._renderValidationError(43, 'hub_call_rule', 'hub_call_rule', [:],
            'Unknown tool: nope', true).error.code == -32602
    }

    def "a capped terminal that cannot be stored says it is not replayable"() {
        given: 'a bulk edit one slice below the cap whose record vanishes before storage'
        settingsMap.enableWrite = true
        Map claim = [claimId: 'cap-unstorable', generation: 1]
        Map rec = [status: 'active', claimId: 'cap-unstorable', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_manage_rule_machine', leafTool: 'hub_call_rule',
                   startedAt: script.now(), expiresAt: script.now() + 60000L,
                   aggregate: [kind: 'call_rule', results: [[ruleId: 11, success: true]], ruleIds: [11]]]
        Map seededMrtr = ['cap-unstorable': rec]
        seedMrtrRecords(seededMrtr)
        // The durable record is gone by the time the cap tries to retain its outcome, so the
        // real _mrtrStoreTerminal cannot own it. Stubbing is not an option: it is private, and
        // Groovy dispatches an internal call to a private method without the metaClass.
        seededMrtr = [:]
        seedMrtrRecords(seededMrtr)
        Map execArgs = [tool: 'hub_call_rule', args: [ruleId: [13, 14], action: 'stop']]
        Map slice = [success: true, ruleIds: [13, 14], results: [[ruleId: 13, success: true]],
                     remainingRuleIds: [14], partial: true]

        when:
        def outcome = script._mrtrCommitSlice('cap-unstorable', rec, claim, execArgs, slice)

        then: 'the ledger still comes back, and the caller is told the state will not replay it'
        outcome.outcome == 'terminal'
        outcome.result.status == 'continuation_limit'
        outcome.result.results*.ruleId.collect { it.toString() } == ['11', '13']
        outcome.result.note.contains('could not be retained for replay')
    }

    def "a failed auto-continue schedule retries once before giving up"() {
        given:
        settingsMap.enableWrite = true
        def attempts = []
        RUN_IN_OVERRIDE.set({ List call -> attempts << call; throw new IllegalStateException('scheduler saturated') })

        when:
        script._mrtrScheduleAutoContinue('mrtr-sched-retry-0001',
            [leafTool: 'hub_set_rule', generation: 2, nextArguments: documentArgs(1)])

        then: 'two bounded attempts at increasing delays, then it stops'
        attempts.size() == 2
        attempts*.getAt(1) == ['runMrtrAutoContinue', 'runMrtrAutoContinue']
        attempts[0][0] == script._mrtrAutoContinueDelaySeconds()
        attempts[1][0] == script._mrtrAutoContinueDelaySeconds() * 2
        attempts.every { it[2].data == [stateId: 'mrtr-sched-retry-0001', generation: 2] }

        cleanup:
        RUN_IN_OVERRIDE.set(null)
    }

    def "a paused slow read schedules no server-side continuation"() {
        given:
        settingsMap.enableRead = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
        def fetches = new AtomicInteger(0)
        registerLogsJson(fetches, 3)
        def virtualNow = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> virtualNow.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> virtualNow.addAndGet(ms) })
        def args = [mode: 'scheduledJobs', cursor: '']

        when: 'the fetch is still pending, so the read pauses with a checkpoint'
        def first = modernCall('hub_get_logs', args)
        def paused = modernCall('hub_get_logs', args, first.result.requestState as String)

        then: 'the read waits for its own background fetch, not for a resumption job'
        paused.result.resultType == 'input_required'
        autoContinueJobs().isEmpty()
        runInMillisCalls.count { it[1] == 'runLogsJsonFetch' } == 1
    }

    def "every call runs in the background but the tools that fetch in their own worker, a waitFor read and the self, reboot and radio exceptions"() {
        expect: 'reads, any tool'
        script._deviceSnapshotRead('hub_list_libraries', [:])
        !script._deviceSnapshotRead('hub_get_logs', [mode: 'past'])
        !script._deviceSnapshotRead('hub_get_info', [:])
        !script._deviceSnapshotRead('hub_report_issue', [:])
        !script._deviceSnapshotRead('hub_get_device', [deviceId: '1', waitFor: [attribute: 'switch', value: 'on']])

        and: 'writes, any tool, except those that can reboot the hub, restart a radio or recompile this server'
        script._mrtrBackgroundWrite('hub_set_variable', [name: 'x', value: 1])
        script._mrtrBackgroundWrite('hub_call_device_command', [deviceId: '1', command: 'on'])
        script._mrtrBackgroundWrite('hub_delete_item', [type: 'library', itemId: '1'])
        script._mrtrBackgroundWrite('hub_restore_backup', [backupKey: 'rm-rule_5_x'])
        !script._mrtrBackgroundWrite('hub_delete_item', [type: 'app', itemId: '1'])
        !script._mrtrBackgroundWrite('hub_restore_backup', [scope: 'hub_local'])
        ['hub_reboot', 'hub_shutdown', 'hub_update_firmware', 'hub_update_package', 'hub_update_app',
         'hub_set_zwave', 'hub_set_zigbee', 'hub_call_zwave', 'hub_call_zigbee', 'hub_call_matter'].every {
            !script._mrtrBackgroundWrite(it, [confirm: true])
        }
    }


    /** First call pauses with a remainder; the second throws whatever the caller hands in. */
    private Closure pauseThenThrow(Throwable failure) {
        int calls = 0
        return { Map a ->
            if (++calls == 1) {
                return [success: false, partial: true, ruleIds: a.ruleId,
                        results: [[success: true, ruleId: a.ruleId[0]]], remainingRuleIds: a.ruleId.drop(1)]
            }
            throw failure
        }
    }

    def "a first slice whose record vanishes before commit reports its real result, not a failure"() {
        given: 'a multi-rule write whose leaf sweeps the durable record while it runs'
        inRequest(['hub_call_rule', 'hub_clone_native_app'])
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = { Map a ->
            Map seededMrtr = [:]
            seedMrtrRecords(seededMrtr)
            [success: false, partial: true, ruleIds: a.ruleId,
             results: [[success: true, ruleId: a.ruleId[0]]], remainingRuleIds: a.ruleId.drop(1)]
        }

        when:
        def response = modernCall('hub_call_rule', [ruleId: [61, 62], action: 'stop'])
        def inner = mcpDriver.parseInner(response)

        then: 'the slice outcome comes back with the loss stated, instead of a generic failure'
        response.error == null
        response.result.resultType == 'complete'
        inner.results*.ruleId == [61]
        inner.note.contains('continuation record was lost')
        !inner.containsKey('rejoined')
        !(inner.error?.toString()?.startsWith('Tool error'))

        and: 'the paused remainder never ran, so the operation is reported unfinished, not done'
        response.result.isError == true
        inner.success == false
        inner.remainingRuleIds == [62]
        inner.note.contains('Do not repeat the whole operation')
    }

    def "a final slice that fails and loses its record before the terminal store is still sent as isError"() {
        given: 'a write with no remainder whose leaf sweeps the durable record and reports failure'
        inRequest(['hub_call_rule', 'hub_clone_native_app'])
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = { Map a ->
            Map seededMrtr = [:]
            seedMrtrRecords(seededMrtr)
            [success: false, ruleIds: a.ruleId, results: a.ruleId.collect { [success: false, ruleId: it, error: 'rule not found'] }]
        }

        when:
        def response = modernCall('hub_call_rule', [ruleId: [63, 64], action: 'stop'])
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result.resultType == 'complete'
        response.result.isError == true
        inner.success == false
        !inner.containsKey('isError')
        !inner.containsKey('remainingRuleIds')
        inner.results*.ruleId == [63, 64]
        inner.note.contains('continuation record was lost')
        !inner.note.contains('Do not repeat the whole operation')

        where:
        useGateways << [true, false]
    }

    def "a validation refusal on a later slice hands back the committed ledger"() {
        given:
        inRequest(['hub_call_rule'])
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pauseThenThrow(new IllegalArgumentException('Rule 72 is locked by another editor'))
        def args = [ruleId: [71, 72], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState

        when:
        def response = modernCall('hub_call_rule', args, stateId)
        def inner = mcpDriver.parseInner(response)

        then: 'the refusal is a validation result that still carries what already committed'
        response.error == null
        response.result.isError == true
        inner.error.contains('Rule 72 is locked')
        inner.aggregate.results*.ruleId == [71]
        inner.remainingRuleIds == [72]
        inner.note.contains('this refusal ran nothing')
        (mrtrRecords() as Map)[stateId].status == 'abandoned'
    }

    def "a runtime failure on a later request-path slice hands back the committed ledger"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pauseThenThrow(new RuntimeException('hub timed out'))
        def args = [ruleId: [75, 76], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState

        when:
        def response = modernCall('hub_call_rule', args, stateId)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        response.result.isError == true
        inner.error.contains('Tool error: hub timed out')
        inner.aggregate.results*.ruleId == [75]
        inner.note.contains('Do not repeat the whole operation')
    }

    def "a server-side continuation the leaf refuses stores the refusal with its ledger for the client"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pauseThenThrow(new IllegalArgumentException('Rule 74 is locked by another editor'))
        def args = [ruleId: [73, 74], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState
        Map job = new LinkedHashMap(autoContinueJobs()[0][2].data as Map)

        when: 'nobody has a request in flight, so the stored terminal is the only channel'
        script.runMrtrAutoContinue(job)
        def stored = new LinkedHashMap((mrtrRecords() as Map)[stateId] as Map)
        def replay = modernCall('hub_call_rule', args, stateId)
        def inner = mcpDriver.parseInner(replay)

        then:
        stored.status == 'terminal'
        stored.terminalIsError == true
        replay.error == null
        replay.result.isError == true
        inner.error.contains('Rule 74 is locked')
        inner.aggregate.results*.ruleId == [73]
        inner.remainingRuleIds == [74]
        inner.note.contains('this refusal ran nothing')
    }

    def "a server-side continuation that fails at runtime stores the failure with its ledger"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pauseThenThrow(new RuntimeException('hub timed out'))
        def args = [ruleId: [77, 78], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState
        Map job = new LinkedHashMap(autoContinueJobs()[0][2].data as Map)

        when:
        script.runMrtrAutoContinue(job)
        def replay = modernCall('hub_call_rule', args, stateId)
        def inner = mcpDriver.parseInner(replay)

        then:
        (mrtrRecords() as Map)[stateId].status == 'terminal'
        replay.result.isError == true
        inner.error.contains('Tool error: hub timed out')
        inner.aggregate.results*.ruleId == [77]
        inner.note.contains('Do not repeat the whole operation')
    }

    def "a stale server-side continuation job does not run a slice the client has already advanced past"() {
        given: 'a three-rule write paused at generation 1, then resumed by the client to generation 2'
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [51, 52, 53], action: 'stop']
        String stateId = modernCall('hub_call_rule', args).result.requestState
        Map staleJob = new LinkedHashMap(autoContinueJobs()[0][2].data as Map)
        def second = modernCall('hub_call_rule', args, stateId)
        int ranAfter = 0
        Closure pausing = pausingMultiRuleWrite()
        script.metaClass.toolRunRmRule = { Map a -> ranAfter++; pausing(a) }

        when: 'the generation-1 job fires late'
        script.runMrtrAutoContinue(staleJob)

        then: 'it runs nothing: the record is at generation 2 and a stale job may not claim it'
        second.result.resultType == 'input_required'
        ranAfter == 0
        (mrtrRecords() as Map)[stateId].status == 'active'
        autoContinueJobs().size() == 2

        when: 'the generation-2 job is the one entitled to resume'
        script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[1][2].data as Map))

        then:
        ranAfter == 1
    }

    def "a gateway whose continuation writes are all hidden advertises no client-error hint"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        Set writeLeaves = (script.getAllToolDefinitions()*.name as Set) - (script.getReadOnlyToolNames() as Set)
        List gatewayWrites = ((script.getGatewayConfig() as Map)['hub_manage_devices'].tools as List)
            .findAll { writeLeaves.contains(it) }
        script.metaClass.getHiddenToolNames = { -> gatewayWrites as Set }
        String hint = script._writeRecoveryHint(false) as String

        when:
        def byName = (script.getToolDefinitions() as List).collectEntries { [(it.name): it] }
        def gateway = byName['hub_manage_devices']

        then: 'the gateway is still advertised for its reads but exposes no write surface to hint about'
        !gatewayWrites.isEmpty()
        gateway != null
        !(gateway.inputSchema.properties.tool.enum as List).any { writeLeaves.contains(it) }
        !(gateway.description as String).contains(hint)
    }

    def "a capped slow read that cannot be stored says it is not replayable"() {
        given: 'a slow read one slice below the cap whose record vanishes before storage'
        settingsMap.enableRead = true
        Map claim = [claimId: 'read-cap-unstorable', generation: 1]
        Map rec = [status: 'active', claimId: 'read-cap-unstorable', claimedGeneration: 1, generation: 1,
                   rounds: script._mrtrMaxContinuationSlices() - 1,
                   outerTool: 'hub_get_logs', leafTool: 'hub_get_logs', read: true,
                   startedAt: script.now(), expiresAt: script.now() + 60000L]
        Map seededMrtr = ['read-cap-unstorable': rec]
        seedMrtrRecords(seededMrtr)
        // Same technique as the write cap: the durable record is gone before the cap stores it.
        seededMrtr = [:]
        seedMrtrRecords(seededMrtr)

        when:
        def outcome = script._mrtrCommitSlice('read-cap-unstorable', rec, claim, [:],
            [status: 'in_progress', tool: 'hub_get_logs'])

        then: 'the timeout still comes back, and the caller is told the state will not replay it'
        outcome.outcome == 'terminal'
        outcome.result.status == 'slow_read_timeout'
        outcome.result.note.contains('could not be retained for replay')
    }

    def "a clone whose record vanishes at its first checkpoint returns a clean error, never the checkpoint"() {
        given:
        inRequest(['hub_call_rule', 'hub_clone_native_app'])
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, 'Source Rule', 21)
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 0)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            parentReads == 1
                ? nativeParentConfig(21, [[id: 100, label: 'Source Rule']])
                : nativeParentConfig(21, [[id: 100, label: 'Source Rule'],
                                          [id: 250, label: 'Source Rule clone']])
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            // The cloner is being initialized, i.e. the first slice is mid-flight: sweep the
            // durable record so the checkpoint has nowhere to go.
            Map seededMrtr = [:]
            seedMrtrRecords(seededMrtr)
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        def args = [sourceAppId: 100, confirm: true]

        when:
        def response = modernCall('hub_clone_native_app', args)
        String wire = groovy.json.JsonOutput.toJson(response)
        def inner = mcpDriver.parseInner(response)

        then: 'an unfinished operation, reported as such'
        response.error == null
        response.result.resultType == 'complete'
        response.result.isError == true
        inner.success == false
        inner.tool == 'hub_clone_native_app'
        inner.error.contains('clone_native_app checkpoint')
        inner.note.contains('continuation record was lost')

        and: 'no control sentinel or checkpoint internals reach the client'
        !inner.containsKey('__mrtrContinue')
        !wire.contains('__mrtrContinue')
        !wire.contains('clonerAppId')
        !wire.contains('preIds')
    }

    def "a state-only reply and an unresumed expiry are visible in the MCP log without debug logging"() {
        given: 'the default operator level, not debug'
        inRequest(['hub_call_rule'])
        settingsMap.enableWrite = true
        settingsMap.mcpLogLevel = 'info'
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [95, 96], action: 'stop']

        when: 'the first slice pauses'
        String stateId = modernCall('hub_call_rule', args).result.requestState
        def pendingLine = script.getDebugLogEntries().find {
            it.message?.toString()?.contains("returned requestState ${stateId}") }

        then: 'an info line names the tool, the state and what a client should do'
        pendingLine != null
        pendingLine.level == 'info'
        pendingLine.message.toString().startsWith('hub_call_rule:')
        pendingLine.message.toString().contains('this slice finished with work remaining')
        pendingLine.message.toString().contains('read the target before repeating')

        when: 'nobody resumes it and the record expires'
        mrtrRecords()[stateId].expiresAt = 1L
        script.runMrtrCleanup()
        def expiredLine = script.getDebugLogEntries().find {
            it.message?.toString()?.contains("requestState ${stateId} expired without being resumed") }

        then: 'a warn line says the remainder never ran'
        expiredLine != null
        expiredLine.level == 'warn'
        expiredLine.message.toString().startsWith('hub_call_rule:')
        expiredLine.message.toString().contains('1 slice(s) had committed')
    }

    def "a clone that no client ever resumes is finished by the server's own continuation"() {
        given:
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        hubGet.register('/installedapp/configure/json/100') { params ->
            nativeRuleConfig(100, 'Source Rule', 21)
        }
        hubGet.register('/apps/api/4242/app/100') { params -> '<html>source-context</html>' }
        hubGet.register('/installedapp/configure/json/4242/main') { params ->
            clonerPageState('importRule', 0)
        }
        int parentReads = 0
        hubGet.register('/installedapp/configure/json/21') { params ->
            parentReads++
            parentReads == 1
                ? nativeParentConfig(21, [[id: 100, label: 'Source Rule']])
                : nativeParentConfig(21, [[id: 100, label: 'Source Rule'],
                                          [id: 250, label: 'Source Rule clone']])
        }
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            [status: 302, location: '/apps/api/4242/app/100', data: '']
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            posts << [path: path, body: new LinkedHashMap(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 ->
            posts << [path: path, body: decodeForm(body)]
            [status: 200, location: null, data: '{"status":"success"}']
        }
        def args = [sourceAppId: 100, confirm: true]

        when: 'the first request checkpoints; each server-side job runs the next phase'
        def initialized = modernCall('hub_clone_native_app', args)
        String requestState = initialized.result.requestState
        int fired = 0
        while (fired < 6 && autoContinueJobs().size() > fired) {
            script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[fired][2].data as Map))
            fired++
        }
        def cloneClicks = posts.findAll { it.path == '/installedapp/btn' && it.body.name == 'cloneRuleButton' }
        def replay = modernCall('hub_clone_native_app', args, requestState)
        def inner = mcpDriver.parseInner(replay)

        then: 'the clone landed without a single state-bearing client request'
        initialized.result.resultType == 'input_required'
        fired >= 2
        cloneClicks.size() == 2
        posts.any { it.path == '/installedapp/btn' && it.body.name == 'importNow' }
        mrtrRecords()[requestState].status == 'terminal'
        replay.result.resultType == 'complete'
        inner.success == true
        inner.newAppId == 250
    }

    def "hub_get_info recentWrites reports a paused, then finished, continuation write"() {
        given:
        settingsMap.enableWrite = true
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()
        def args = [ruleId: [97, 98], action: 'stop']

        when: 'the first slice pauses'
        String stateId = modernCall('hub_call_rule', args).result.requestState
        List paused = script._mrtrRecentOperations() as List

        then:
        paused.size() == 1
        paused[0].tool == 'hub_call_rule'
        paused[0].status == 'paused_resuming'
        paused[0].slices == 1

        when: 'the server finishes it'
        script.metaClass.toolRunRmRule = { Map a -> [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }] }
        script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[0][2].data as Map))
        List done = script._mrtrRecentOperations() as List

        then:
        done.size() == 1
        done[0].status == 'finished'
        done[0].success == true
        (mrtrRecords() as Map)[stateId].status == 'terminal'
    }

    def "recentWrites shows a write that only accepted background work as accepted, not finished"() {
        given:
        long t = System.currentTimeMillis()
        seedMrtrRecords(['mrtr-accepted-0000000001': [status: 'terminal', outerTool: 'hub_update_package',
            leafTool: 'hub_update_package', terminalIsError: false, terminalResult: [success: true, status: 'in_progress'],
            startedAt: t, updatedAt: t, expiresAt: t + 600000L, rounds: 0]])

        expect:
        (script._mrtrRecentOperations() as List)*.status == ['accepted']
    }

    def "recentWrites drops a finished write once its record has expired, swept or not"() {
        given: 'a fast write is swept only by the next write, so its expired record can still be in memory'
        long t = script.now()
        seedMrtrRecords([
            'mrtr-expired-0000000001': [status: 'terminal', outerTool: 'hub_set_variable', leafTool: 'hub_set_variable',
                terminalIsError: false, terminalResult: [success: true], startedAt: t - 900000L, updatedAt: t - 900000L,
                expiresAt: t - 300000L, rounds: 0],
            'mrtr-fresh-00000000001': [status: 'terminal', outerTool: 'hub_create_variable', leafTool: 'hub_create_variable',
                terminalIsError: false, terminalResult: [success: true], startedAt: t, updatedAt: t,
                expiresAt: t + 600000L, rounds: 0]])

        expect:
        (script._mrtrRecentOperations() as List)*.tool == ['hub_create_variable']
    }

    def "recentWrites cuts a long error so ten finished writes cannot push hub_get_info past the response limit"() {
        given:
        String longError = 'H' * 400 + '"' * 30000 + 'T' * 100
        Map seededMrtr = (1..10).collectEntries { i ->
            ["s${i}".toString(), [leafTool: 'hub_set_native_app', status: 'terminal', terminalIsError: true, startedAt: 1000L + i, updatedAt: 2000L + i,
                                  terminalResult: [success: false, appId: 42, error: longError]]]
        }
        seedMrtrRecords(seededMrtr)
        when:
        List rows = script._mrtrRecentOperations() as List
        then:
        rows.size() == 10
        rows.every { it.error.startsWith('H' * 400) && it.error.endsWith('T' * 100) && it.error.contains('[... 30000 characters cut to fit the response limit ...]') && it.error.length() < 600 }
        script._toolResultEnvelopeBytes([recentWrites: rows]) < script._responseSizeLimitBytes()
    }

    def "recentWrites says why a refused write failed, for a worker refusal and an in-request one"() {
        given:
        long t = script.now()
        seedMrtrRecords([
            'mrtr-worker-refused-01': [status: 'terminal', leafTool: 'hub_call_device_command', terminalIsError: true,
                terminalResult: [__workerValidation: 'command is required'], startedAt: t, updatedAt: t + 2L, expiresAt: t + 600000L],
            'mrtr-abandoned-000001': [status: 'abandoned', leafTool: 'hub_update_app', reason: 'appId must be numeric',
                startedAt: t, updatedAt: t + 1L, expiresAt: t + 60000L]])

        when:
        List rows = script._mrtrRecentOperations() as List

        then: 'both read as a listed status, with success false and the refusal text'
        rows*.tool == ['hub_call_device_command', 'hub_update_app']
        rows*.status == ['finished_with_error', 'finished_with_error']
        rows*.success == [false, false]
        rows*.error == ['command is required', 'appId must be numeric']
    }

    def "recentWrites marks a write refused after slices had run as partial, and one refused before any as not"() {
        given:
        long t = script.now()
        seedMrtrRecords([
            'mrtr-abandoned-late-01': [status: 'abandoned', leafTool: 'hub_call_rule', rounds: 2, reason: 'hub_call_rule is disabled in Advanced settings',
                startedAt: t, updatedAt: t + 2L, expiresAt: t + 60000L],
            'mrtr-abandoned-noreason': [status: 'abandoned', leafTool: 'hub_update_app', rounds: 1,
                startedAt: t, updatedAt: t + 1L, expiresAt: t + 60000L],
            'mrtr-abandoned-early-01': [status: 'abandoned', leafTool: 'hub_set_native_app', reason: 'appId must be numeric',
                startedAt: t, updatedAt: t, expiresAt: t + 60000L]])

        when:
        List rows = script._mrtrRecentOperations() as List

        then:
        rows*.tool == ['hub_call_rule', 'hub_update_app', 'hub_set_native_app']
        rows*.status == ['finished_with_error'] * 3
        rows*.partial == [true, true, null]
        rows*.slices == [2, 1, 0]
        rows*.error == ['hub_call_rule is disabled in Advanced settings', 'refused after 1 slice(s) had run', 'appId must be numeric']
    }

    def "a refusal stored after committed slices is partial in recentWrites and the write log, and one before any slice is not"() {
        given:
        long t = script.now()
        Map late = [__workerValidation: 'hub_call_rule is disabled in Advanced settings']
        script._mrtrAttachLedger(late, [rounds: 2, leafTool: 'hub_call_rule', aggregate: [results: [[ruleId: 97]]]], true)
        Map early = [__workerValidation: 'ruleId must be numeric']
        script._mrtrAttachLedger(early, [rounds: 0, leafTool: 'hub_call_rule'], true)
        Map resumed = script._mrtrFailureWithLedger([rounds: 1, leafTool: 'hub_call_rule', aggregate: [results: [[ruleId: 97]]]],
            'hub_call_rule', 'hub_call_rule is disabled in Advanced settings', true) as Map
        seedMrtrRecords([
            'mrtr-term-late-01': [status: 'terminal', terminalIsError: true, leafTool: 'hub_call_rule', rounds: 2,
                terminalResult: late, startedAt: t, updatedAt: t + 2L, expiresAt: t + 60000L],
            'mrtr-term-early-1': [status: 'terminal', terminalIsError: true, leafTool: 'hub_call_rule', rounds: 0,
                terminalResult: early, startedAt: t, updatedAt: t + 1L, expiresAt: t + 60000L]])

        when:
        List rows = script._mrtrRecentOperations() as List

        then:
        rows*.partial == [true, null]
        rows*.error == ['hub_call_rule is disabled in Advanced settings', 'ruleId must be numeric']
        script._writeOutcome(late).outcome == 'partial'
        script._writeOutcome(early).outcome == 'failed'
        resumed.partial == true
        script._writeOutcome(resumed).outcome == 'partial'
    }

    def "slices whose items all failed are not partial; one success, or a committed clone or import slice, is; a read never is"() {
        expect:
        script._mrtrAppliedSome(rec) == applied
        script._mrtrFailureWithLedger(rec, 'hub_create_driver', 'refused', true).partial == (applied ?: null)

        where:
        rec                                                                                                     | applied
        [rounds: 1, aggregate: [kind: 'driver_installs', installs: [[driverId: null, success: false]]]]         | false
        [rounds: 2, aggregate: [kind: 'driver_installs', installs: [[success: false], [driverId: 7, success: true]]]] | true
        [rounds: 1]                                                                                             | true
        [rounds: 1, aggregate: [kind: 'device_commands', results: [[success: false]]]]                          | false
        [rounds: 1, aggregate: [kind: 'call_rule', results: [[ruleId: 9, success: true]]]]                       | true
        [rounds: 1, aggregate: [kind: 'clone_native_app', anyPartial: false]]                                    | true
        [rounds: 1, aggregate: [kind: 'import_native_app', anyPartial: false]]                                   | true
        [rounds: 1, read: true, aggregate: [kind: 'slow_read', anyPartial: false]]                               | false
        [rounds: 0, aggregate: [kind: 'driver_installs', installs: [[success: true]]]]                          | false
    }

    def "recentWrites keeps a short error whole"() {
        given:
        seedMrtrRecords([s1: [leafTool: 'hub_set_native_app', status: 'terminal', terminalIsError: true, startedAt: 1L, updatedAt: 2L,
                                            terminalResult: [success: false, appId: 42, error: 'E' * 500]]])
        expect:
        (script._mrtrRecentOperations() as List)[0].error == 'E' * 500
    }

    def "a per-client token's paused write resumes server-side as that client, and recentWrites shows it only to that client and the main token (#457)"() {
        given:
        settingsMap.enableWrite = true
        stateMap.accessToken = 'main,client-a,client-b'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a'], '2': [label: 'Beta', token: 'client-b']]
        settingsMap['clientTools_1'] = ['hub_call_rule']
        script.metaClass._requestAccessToken = { -> 'client-a' }
        script.metaClass.toolRunRmRule = pausingMultiRuleWrite()

        when: 'Alpha starts a write that pauses, then the server finishes it from a schedule'
        String stateId = modernCall('hub_call_rule', [ruleId: [97, 98], action: 'stop']).result.requestState
        script.callerClient = null
        script.metaClass.toolRunRmRule = { Map a -> [success: true, ruleIds: a.ruleId, results: a.ruleId.collect { [success: true, ruleId: it] }] }
        script.runMrtrAutoContinue(new LinkedHashMap(autoContinueJobs()[0][2].data as Map))

        then: 'the resume claimed the record under Alpha, so it completed'
        stateId != null
        (mrtrRecords() as Map)[stateId].status == 'terminal'
        (mrtrRecords() as Map)[stateId].client == '1'

        when:
        script.callerClient = null
        List seenByMain = script._mrtrRecentOperations() as List
        script.callerClient = [id: '2', label: 'Beta']
        List seenByBeta = script._mrtrRecentOperations() as List
        script.callerClient = [id: '1', label: 'Alpha']
        List seenByAlpha = script._mrtrRecentOperations() as List
        script.callerClient = null

        then:
        seenByMain*.client == ['Alpha']
        seenByBeta.isEmpty()
        seenByAlpha.size() == 1
        !seenByAlpha[0].containsKey('client')
    }

    def "a per-client token is gated before a detached write reserves anything, and the worker runs as that client (#457)"() {
        given:
        settingsMap.enableWrite = true
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        settingsMap['clientTools_1'] = ['hub_set_rule']
        settingsMap['clientWrite_1'] = false
        script.metaClass._requestAccessToken = { -> 'client-a' }
        List seenByLeaf = []
        List workerClocks = []
        // .@ reads the fields themselves: script.callerClient would read the script binding first.
        script.metaClass.toolUpdateRuleDocument = { Map actual ->
            seenByLeaf << script.@callerClient?.id
            workerClocks << script.@mrtrWorkerSliceStartedAt
            documentResult(actual)
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List call ->
            runInMillisCalls << call
            // A scheduled worker is a fresh execution: nothing carries over from the request.
            script.@callerClient = null
            script.runMrtrSlice(new LinkedHashMap(call[2].data as Map))
        })
        def args = documentArgs(331, 'client write')

        when: 'the client has Write off'
        def refused = modernCall('hub_set_rule', args)

        then: 'the refusal names the client and nothing was reserved or scheduled'
        refused.result.isError == true
        mcpDriver.parseInner(refused).error.contains("Write tools are disabled for client 'Alpha'")
        mrtrRecords().isEmpty()
        runInMillisCalls.isEmpty()
        seenByLeaf.isEmpty()

        when: 'Write is turned back on'
        settingsMap['clientWrite_1'] = true
        def done = modernCall('hub_set_rule', args)

        then: 'the detached worker ran the leaf as Alpha, on its own worker clock'
        done.error == null
        runInMillisCalls.size() == 1
        seenByLeaf == ['1']
        workerClocks.size() == 1 && workerClocks[0] != null
        script.@mrtrWorkerSliceStartedAt == null
    }


}
