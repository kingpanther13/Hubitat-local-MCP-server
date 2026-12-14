package server

import java.util.concurrent.atomic.AtomicLong
import support.NativeInventoryFixture
import support.ToolSpecBase
import support.TestDevice

class DeviceMrtrSpec extends ToolSpecBase {
    AtomicLong clock

    def setup() {
        clock = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> clock.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> clock.addAndGet(ms) })
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> true }
    }

    private Map call(String name, Map args, String continuation = null) {
        def params = [name: name, arguments: args]
        if (continuation != null) params.requestState = continuation
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call', 'Mcp-Name': name])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId,
            method: 'tools/call', params: params])
        script.handleMcpRequest()
        mcpDriver.parseResponseJson() as Map
    }

    private void finish(List scheduled) {
        script."${scheduled[1]}"(new LinkedHashMap(scheduled[2].data as Map))
    }

    def "pending #leaf read gives device-specific recovery advice at the continuation cap"() {
        given:
        Map args = [tool: leaf, args: leafArgs]
        String token = call('hub_read_devices', args).result.requestState
        int cap = script._mrtrMaxContinuationSlices() as Integer

        when:
        def legs = (1..cap).collect { this.call('hub_read_devices', args, token) }
        def result = mcpDriver.parseInner(legs[-1])

        then:
        legs[-1].result.resultType == 'complete'
        result.status == 'slow_read_timeout'
        result.error.contains(leaf)
        !result.error.contains('Logs')
        !result.note.contains('Logs')
        result.note.contains('fresh')
        result.note.contains('No hub state was changed')
        runInMillisCalls.size() == 1

        where:
        leaf               | leafArgs
        'hub_get_device'   | [deviceId: '88', mode: 'details']
        'hub_list_devices' | [scope: 'all']
    }

    def "slow #leaf completes outside the relay and retries never repeat the write"() {
        given:
        int writes = 0
        script.metaClass.toolManageVirtualDevice = { actual ->
            writes++; clock.addAndGet(12000L); [success: true, deviceId: '88']
        }
        script.metaClass.toolUpdateDevice = { actual ->
            writes++; clock.addAndGet(12000L); [success: true, deviceId: '88']
        }
        String outer = leaf == 'hub_update_device' ? 'hub_manage_devices' : leaf
        Map args = outer == leaf ? leafArgs : [tool: leaf, args: leafArgs]
        long started = clock.get()

        when:
        def first = call(outer, args)
        String token = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        writes == 0
        clock.get() - started < 10000L

        when:
        def pending = call(outer, args, token)

        then:
        pending.result.resultType == 'input_required'
        writes == 0
        runInMillisCalls.size() == 1

        when:
        finish(runInMillisCalls[0])
        finish(runInMillisCalls[0])
        def completed = call(outer, args, token)
        def replay = call(outer, args, token)

        then:
        completed.result.resultType == 'complete'
        mcpDriver.parseInner(completed).deviceId == '88'
        mcpDriver.parseInner(replay).deviceId == '88'
        writes == 1
        script._activeWrites().isEmpty()

        where:
        leaf                        | leafArgs
        'hub_manage_virtual_device' | [action: 'create', deviceType: 'Virtual Switch', confirm: true]
        'hub_manage_virtual_device' | [action: 'delete', deviceNetworkId: 'test-dni', confirm: true]
        'hub_update_device'         | [deviceId: '88', fields: [label: 'Changed']]
    }

    def "slow #leaf reads continue without Write permission and each new call is fresh"() {
        given:
        settingsMap.enableWrite = false
        settingsMap.enableMandatoryBPS = true
        int reads = 0
        String label = 'Before'
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor ->
            reads++; clock.addAndGet(12000L)
            [id: '88', label: label, nextCursor: 'unchanged-cursor', preferences: [token: 'private-pref']]
        }
        script.metaClass.toolListDevices = { Map listArgs ->
            reads++; clock.addAndGet(12000L); [devices: [[id: '88', label: label]]]
        }
        Map args = [tool: leaf, args: leafArgs]
        long started = clock.get()

        when:
        def first = call('hub_read_devices', args)
        String token = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        clock.get() - started < 10000L
        reads == 0
        runInMillisCalls.size() == 1
        script._activeWrites().isEmpty()

        when:
        finish(runInMillisCalls[0])
        def complete = call('hub_read_devices', args, token)
        def replay = call('hub_read_devices', args, token)

        then:
        complete.result.resultType == 'complete'
        def result = mcpDriver.parseInner(complete)
        (leaf == 'hub_get_device' ? result.label : result.devices[0].label) == 'Before'
        def replayed = mcpDriver.parseInner(replay)
        (leaf == 'hub_get_device' ? replayed.label : replayed.devices[0].label) == 'Before'
        leaf != 'hub_get_device' || replayed.nextCursor == result.nextCursor
        reads == 1
        !groovy.json.JsonOutput.toJson(atomicStateMap).contains('private-pref')
        !groovy.json.JsonOutput.toJson(runInMillisCalls).contains('private-pref')
        script._activeWrites().isEmpty()

        when: 'an independent call after an external change must not reuse the old state'
        label = 'After'
        def next = call('hub_read_devices', args)
        finish(runInMillisCalls.last())
        def fresh = mcpDriver.parseInner(call('hub_read_devices', args, next.result.requestState))

        then:
        (leaf == 'hub_get_device' ? fresh.label : fresh.devices[0].label) == 'After'
        reads == 2

        where:
        leaf               | leafArgs
        'hub_get_device'   | [deviceId: '88', mode: 'configuration']
        'hub_list_devices' | [labelFilter: 'Before']
        'hub_list_devices' | [scope: 'owned']
    }

    def "a slow hub_list_rules read continues from its background snapshot and the next call is fresh"() {
        given:
        int reads = 0
        String label = 'Before'
        script.metaClass.toolListRmRules = { args ->
            reads++; clock.addAndGet(12000L); [rules: [[id: 7, label: label]], count: 1]
        }
        Map args = [tool: 'hub_list_rules', args: [:]]
        long started = clock.get()

        when:
        def first = call('hub_read_rules', args)

        then:
        first.result.resultType == 'input_required'
        clock.get() - started < 10000L
        reads == 0
        runInMillisCalls.size() == 1

        when:
        finish(runInMillisCalls[0])
        def complete = call('hub_read_rules', args, first.result.requestState)

        then:
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).rules[0].label == 'Before'
        reads == 1

        when: 'an independent call after a change reads again'
        label = 'After'
        def next = call('hub_read_rules', args)
        finish(runInMillisCalls.last())
        def fresh = mcpDriver.parseInner(call('hub_read_rules', args, next.result.requestState))

        then:
        fresh.rules[0].label == 'After'
        reads == 2
    }

    // Live: a rule with twelve 10 KB string locals took about 39 s to read over the cloud relay and the call 504ed.
    def "a slow hub_get_rule read continues from its background snapshot with its paging arguments, and the next call is fresh"() {
        given:
        int reads = 0
        String value = 'Before'
        List seenArgs = []
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            reads++; seenArgs << ruleArgs; clock.addAndGet(12000L)
            [health: [ok: true], ruleId: 7, localVariables: [[name: 'big', type: 'string', value: value]], nextCursor: 'c2']
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7, sections: ['localVariables'], cursor: '', limit: 5]]
        long started = clock.get()

        when:
        def first = call('hub_read_rules', args)

        then:
        first.result.resultType == 'input_required'
        clock.get() - started < 10000L
        reads == 0
        runInMillisCalls.size() == 1

        when:
        finish(runInMillisCalls[0])
        def complete = call('hub_read_rules', args, first.result.requestState)
        def replay = call('hub_read_rules', args, first.result.requestState)

        then:
        complete.result.resultType == 'complete'
        mcpDriver.parseInner(complete).localVariables[0].value == 'Before'
        mcpDriver.parseInner(complete).nextCursor == 'c2'
        mcpDriver.parseInner(replay).localVariables[0].value == 'Before'
        reads == 1
        seenArgs[0].subMap(['ruleId', 'sections', 'cursor', 'limit']) == [ruleId: 7, sections: ['localVariables'], cursor: '', limit: 5]
        !seenArgs[0].containsKey('__reqT0')
        script._activeWrites().isEmpty()

        when: 'an independent call after a change reads again'
        value = 'After'
        def next = call('hub_read_rules', args)
        finish(runInMillisCalls.last())
        def fresh = mcpDriver.parseInner(call('hub_read_rules', args, next.result.requestState))

        then:
        fresh.localVariables[0].value == 'After'
        reads == 2
    }

    // Live: the first page of a continued read came back with actions first; the hub's JSON parser sorts keys.
    def "a continued hub_get_rule result keeps health first, and a sorted parse is put back in the leaf's order"() {
        given:
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            [health: [ok: true], ruleId: 7, localVariables: [], actions: [:], conditions: [:], pagedSection: 'localVariables', nextCursor: 'c2']
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when:
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        def inner = mcpDriver.parseInner(call('hub_read_rules', args, token))
        def restored = script._snapshotKeyOrder(new TreeMap([actions: [:], health: [ok: true], ruleId: 7, extra: 1]), ['health', 'ruleId', 'actions'])

        then:
        inner.keySet().first() == 'health'
        restored.keySet() as List == ['health', 'ruleId', 'actions', 'extra']
    }

    // Live: over the cloud a long rule read whole in the worker (no request there, so it took the LAN's cap) and the
    // relay's smaller cap then refused it as responseTooLarge, with no health and no page. One cap on every transport.
    def "a continued hub_get_rule pages against the one result cap, whatever the transport (#source)"() {
        given:
        boolean inRequest = true
        settingsMap.lanBudgetMs = 6000
        script.metaClass._isCloudRequest = { -> inRequest && source == 'cloud' }
        mcpDriver.requestSource = source
        List limits = []
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            limits << (script._responseSizeLimitBytes() as int)
            // The leaf pages under the cap, as hub_get_rule's own paging does.
            [health: [ok: true], ruleId: 7, actions: ['1': 'x' * 1000], pagedSection: 'actions', nextCursor: 'c2']
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when: 'the worker runs as a scheduled job, with no request'
        String token = call('hub_read_rules', args).result.requestState
        inRequest = false
        mcpDriver.requestSource = null
        finish(runInMillisCalls[0])
        inRequest = true
        mcpDriver.requestSource = source
        def done = call('hub_read_rules', args, token)
        def inner = mcpDriver.parseInner(done)

        then: 'the leaf pages under the 99,000-byte cap over either transport'
        limits == [99000]
        done.result.isError != true
        inner.keySet().first() == 'health'
        inner.pagedSection == 'actions' && inner.nextCursor == 'c2'
        !inner.responseTooLarge

        where:
        source << ['cloud', 'local']
    }

    def "an oversized background read comes back as the too-large envelope with its outcome and read advice (success=#success)"() {
        given:
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            [success: success, health: [ok: true], ruleId: 7, actions: ['1': 'x' * 120000]]
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when:
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        def done = call('hub_read_rules', args, token)
        def inner = mcpDriver.parseInner(done)

        then:
        (done.result.isError == true) == !success
        inner.responseTooLarge == true
        inner.tool == 'hub_get_rule'
        inner.success == success
        inner.ruleId == 7
        !inner.containsKey('actions')
        inner.suggestion == script._responseTooLargeSuggestion('hub_get_rule')

        where:
        success << [true, false]
    }

    def "an oversized background read is cut from the token-redacted result, so a token split by the cut never leaks"() {
        given:
        settingsMap.redactAccessTokens = true
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            [success: false, ruleId: 7, actions: ['1': 'x' * 120000],
             error: 'E' * 270 + '{"accessToken":"' + 'S' * 40 + '"}']
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when:
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        def done = call('hub_read_rules', args, token)
        def inner = mcpDriver.parseInner(done)

        then:
        done.result.isError == true
        inner.responseTooLarge == true
        inner.error.length() == 300
        inner.error.contains('***redacted')
        !groovy.json.JsonOutput.toJson(done).contains('SSS')
    }

    def "an oversized background read carries isError from a result that set only isError"() {
        given:
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            [isError: true, ruleId: 7, actions: ['1': 'x' * 120000]]
        }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when:
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        def done = call('hub_read_rules', args, token)
        def inner = mcpDriver.parseInner(done)

        then:
        done.result.isError == true
        inner.responseTooLarge == true
        inner.isError == true
        !inner.containsKey('success')
    }

    def "a hub_get_rule continuation from one client cannot be continued by another"() {
        given:
        script.metaClass.toolGetNativeRule = { Map ruleArgs -> clock.addAndGet(12000L); [health: [ok: true], ruleId: 7, localVariables: []] }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]
        script.metaClass._resolveCaller = { -> script.callerClient = [id: '1', label: 'Alpha']; null }
        script.metaClass._clientToolDenial = { String tool, Object toolArgs = null -> null }
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        script.metaClass._resolveCaller = { -> script.callerClient = [id: '2', label: 'Beta']; null }

        when:
        def other = call('hub_read_rules', args, token)

        then:
        token != null
        other.error == [code: -32602, message: "Invalid params: requestState does not match this tool and its original arguments"]
        !groovy.json.JsonOutput.toJson(other).contains('"localVariables"')
    }

    // The worker is a scheduled execution with no caller of its own: hub_get_rule masks every credential for a client
    // whatever the main settings say, so the read must run as the client that asked.
    def "the background read runs as the client that started it, and the worker's caller is restored afterwards"() {
        given:
        List seen = []
        script.metaClass.toolGetNativeRule = { Map ruleArgs -> seen << script.callerClient; [health: [ok: true], ruleId: 7] }
        script.metaClass._clientToolDenial = { String tool, Object toolArgs = null -> null }
        script.callerClient = [id: '1', label: 'Alpha']

        when: 'the worker execution has a caller of its own'
        def pending = script._deviceReadSnapshot('hub_get_rule', [ruleId: 7], [id: 'snap-1', fresh: true, outerTool: 'hub_get_rule'])
        script.callerClient = [id: '9', label: 'Other']
        finish(runInMillisCalls[0])

        then:
        pending.status == 'in_progress'
        seen == [[id: '1', label: 'Alpha']]
        script.callerClient == [id: '9', label: 'Other']
    }

    // A client token always reads credentials and access tokens masked; with the main settings off, only the
    // worker running as that client keeps them masked.
    def "a client's #leaf read through a continuation comes back masked with Hide passwords and access tokens off"() {
        given:
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = false
        script.metaClass.toolGetNativeRule = { Map ruleArgs ->
            clock.addAndGet(12000L)
            [health: [ok: true], ruleId: 7, localVariables: [[name: 'apiKey', type: 'string', value: script._redactsCredentials() ? '***redacted (password)***' : 'R14SECRET']]]
        }
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor ->
            clock.addAndGet(12000L); [id: '88', label: 'Lock', attributes: [token: script._redactsAccessTokens() ? '***redacted (access token)***' : 'R14SECRET']]
        }
        script.metaClass._resolveCaller = { -> script.callerClient = [id: '1', label: 'Alpha']; null }
        script.metaClass._clientToolDenial = { String tool, Object toolArgs = null -> null }
        Map args = [tool: leaf, args: leafArgs]

        when: 'the worker runs as a scheduled execution, with no caller of its own'
        String token = call(gateway, args).result.requestState
        script.callerClient = null
        finish(runInMillisCalls[0])
        def complete = call(gateway, args, token)

        then:
        token != null
        complete.result.resultType == 'complete'
        !groovy.json.JsonOutput.toJson(complete).contains('R14SECRET')
        groovy.json.JsonOutput.toJson(complete).contains('redacted')

        where:
        leaf             | gateway            | leafArgs
        'hub_get_rule'   | 'hub_read_rules'   | [ruleId: 7]
        'hub_get_device' | 'hub_read_devices' | [deviceId: '88', mode: 'details']
    }

    def "a background hub_get_rule failure is named with its tool and exception class only, and a validation failure keeps its own"() {
        given:
        List logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'error') logged << message }
        script.metaClass.toolGetNativeRule = { Map ruleArgs -> clock.addAndGet(12000L); throw failure }
        Map args = [tool: 'hub_get_rule', args: [ruleId: 7]]

        when:
        String token = call('hub_read_rules', args).result.requestState
        finish(runInMillisCalls[0])
        def done = call('hub_read_rules', args, token)
        def inner = mcpDriver.parseInner(done)

        then:
        done.result.isError == true
        inner.error.contains(expected)
        !groovy.json.JsonOutput.toJson(done).contains('Q14KEY')
        !logged.any { it.contains('Q14KEY') }
        logged.any { it.contains('hub_get_rule background read failed') } == !(failure instanceof IllegalArgumentException)

        where:
        failure                                                              | expected
        new IllegalArgumentException('No app with id 7 is installed')        | 'No app with id 7 is installed'
        new IllegalStateException('fetch http://h/x?apikey=Q14KEY timed out') | 'hub_get_rule read failed (IllegalStateException); call it again.'
    }

    // Rule reads never consult the device selection, so a selection change must not refuse them.
    def "a #leaf continuation completes when the device selection changes #when"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88, label: 'Private')]
        script.metaClass.toolListRmRules = { ruleArgs -> clock.addAndGet(12000L); [rules: [[id: 7, label: 'Rule']], count: 1] }
        script.metaClass.toolGetNativeRule = { Map ruleArgs -> clock.addAndGet(12000L); [health: [ok: true], ruleId: 7, localVariables: []] }
        Map args = [tool: leaf, args: leafArgs]
        String token = call('hub_read_rules', args).result.requestState
        assert token != null

        when:
        if (beforeWorker) settingsMap.selectedDevices = []
        finish(runInMillisCalls[0])
        if (!beforeWorker) settingsMap.selectedDevices = []
        def done = call('hub_read_rules', args, token)

        then:
        done.error == null
        done.result.resultType == 'complete'
        done.result.isError != true
        mcpDriver.parseInner(done).toString().contains(expected)

        where:
        leaf             | leafArgs     | beforeWorker | expected
        'hub_list_rules' | [:]          | true         | 'Rule'
        'hub_list_rules' | [:]          | false        | 'Rule'
        'hub_get_rule'   | [ruleId: 7]  | true         | 'health'
        'hub_get_rule'   | [ruleId: 7]  | false        | 'health'
        when = beforeWorker ? 'before the background read runs' : 'after the background read lands'
    }

    def "a device read is still refused when the device selection changes before the background read runs (#tool)"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88, label: 'Private')]
        int reads = 0
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0 ->
            reads++; [id: '88', label: 'private-device-profile']
        }
        script.metaClass.toolListDevices = { Map listArgs -> reads++; [devices: [[id: '88', label: 'private-device-profile']]] }
        script.metaClass.toolDeviceHealthCheck = { Map healthArgs -> reads++; [staleDevices: [[id: '88', label: 'private-device-profile']]] }
        String token = call(tool, args).result.requestState
        assert token != null

        when:
        settingsMap.selectedDevices = []
        finish(runInMillisCalls[0])
        def denied = call(tool, args, token)

        then:
        reads == 0
        denied.error == null
        denied.result.isError == true
        mcpDriver.parseInner(denied).error.contains('Device access changed during this read')
        !groovy.json.JsonOutput.toJson(denied).contains('private-device-profile')

        where:
        tool                    | args
        'hub_get_device'        | [deviceId: '88']
        'hub_list_devices'      | [:]
        'hub_get_device_health' | [:]
    }

    def "device read cannot replay a cached profile after scope is revoked"() {
        given:
        settingsMap.selectedDevices = [new TestDevice(id: 88, label: 'Private')]
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor ->
            [id: '88', label: 'private-device-profile']
        }
        Map args = [deviceId: '88']
        String token = call('hub_get_device', args).result.requestState
        assert token != null
        finish(runInMillisCalls[0])
        settingsMap.selectedDevices = []

        when:
        def denied = call('hub_get_device', args, token)

        then:
        denied.error == null
        denied.result.isError == true
        !groovy.json.JsonOutput.toJson(denied).contains('private-device-profile')
    }

    def "a quickly completed device read needs one HTTP call but the next call is fresh"() {
        given:
        int reads = 0
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor ->
            [id: '88', label: "Read ${++reads}".toString()]
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            finish(scheduled)
        })

        when:
        def first = call('hub_get_device', [deviceId: '88'])
        def second = call('hub_get_device', [deviceId: '88'])

        then:
        first.result.resultType == 'complete'
        second.result.resultType == 'complete'
        mcpDriver.parseInner(first).label == 'Read 1'
        mcpDriver.parseInner(second).label == 'Read 2'
        reads == 2
        runInMillisCalls.size() == 2
    }

    def "device read scheduler failure is an error with no inline fallback"() {
        given:
        int reads = 0
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor ->
            reads++; [id: '88']
        }
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled -> throw new IllegalStateException('scheduler unavailable') })

        when:
        def failed = call('hub_get_device', [deviceId: '88'])

        then:
        failed.error == null
        failed.result.isError == true
        reads == 0
        script._activeWrites().isEmpty()
    }

    def "a lost device snapshot fails its continuation without starting another fetch"() {
        given:
        int reads = 0
        script.metaClass.toolGetDevice = { id, mode, sections, fields, cursor, waitFor, reqT0, dependentsCursor -> reads++; [id: '88'] }
        String token = call('hub_get_device', [deviceId: '88']).result.requestState
        assert token != null
        (scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map).clear()

        when:
        def failed = call('hub_get_device', [deviceId: '88'], token)
        finish(runInMillisCalls[0])

        then:
        failed.error == null
        failed.result.isError == true
        reads == 0
        runInMillisCalls.size() == 1
    }

    def "device worker validation retains the JSON RPC error and guide hint on replay"() {
        given:
        settingsMap.enableMandatoryBPS = false
        Map args = [action: 'delete', deviceNetworkId: 'unknown', confirm: true]
        int attempts = 0
        script.metaClass.toolManageVirtualDevice = { actual ->
            attempts++
            throw new IllegalArgumentException('No MCP-managed virtual device found')
        }
        String token = call('hub_manage_virtual_device', args).result.requestState
        call('hub_manage_virtual_device', args, token)
        finish(runInMillisCalls[0])

        when:
        def failed = call('hub_manage_virtual_device', args, token)
        def replay = call('hub_manage_virtual_device', args, token)

        then:
        failed.error == null
        failed.result.isError == true
        mcpDriver.parseInner(failed).error.contains('No MCP-managed virtual device found')
        mcpDriver.parseInner(failed).error.contains('virtual_devices')
        replay.error == failed.error
        attempts == 1
        script.getDebugLogEntries().any {
            it.level == 'error' && it.details?.tool == 'hub_manage_virtual_device' &&
                it.details.error == 'No MCP-managed virtual device found'
        }
    }

    def "a legacy client's hub_list_devices page ends at the relay budget with a cursor to continue"() {
        given: 'each detail read costs 2500 ms of the request clock'
        settingsMap.selectedDevices = (1..10).collect { i ->
            def d = new TestDevice(id: i, name: "D${i}", label: "Device-${i}")
            NativeInventoryFixture.register(hubGet, i.toString()) { clock.addAndGet(2500L); d }
            d
        }
        NativeInventoryFixture.registerDevicesPage(hubGet) { -> settingsMap.selectedDevices }

        when: 'a 2025-11-25 client lists every device in detail in one request'
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2025-11-25'])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId, method: 'tools/call',
            params: [name: 'hub_read_devices', arguments: [tool: 'hub_list_devices', args: [format: 'detailed']]]])
        script.handleMcpRequest()
        def response = mcpDriver.parseResponseJson() as Map
        def page = mcpDriver.parseInner(response)

        then: 'the page stops once the 6000 ms budget is spent instead of outlasting the relay'
        !response.result.containsKey('requestState')
        page.devices*.id == ['1', '2', '3']
        page.total == 10
        page.budgetLimited == true
        page.hasMore == true
        page.nextCursor == '3'
    }

    def "a modern hub_list_devices background read runs without the request clock"() {
        given:
        def clocks = []
        script.metaClass.toolListDevices = { Map listArgs ->
            clocks << listArgs.__reqT0; clock.addAndGet(12000L); [devices: [], count: 0, total: 0]
        }
        Map args = [tool: 'hub_list_devices', args: [:]]

        when:
        String token = call('hub_read_devices', args).result.requestState
        finish(runInMillisCalls[0])
        def completed = call('hub_read_devices', args, token)

        then: 'the worker gets no request clock, so continuation, not a cut, carries it past the budget'
        completed.result.resultType == 'complete'
        clocks == [null]
    }

    // A waitFor runs inline on the request clock, never in the background read worker: on a budgeted
    // transport it must end by the deadline and say so, for modern and legacy clients alike.
    private Map waitCall(String era, boolean gateway, String leaf, Map leafArgs) {
        settingsMap.useGateways = gateway
        String name = gateway ? 'hub_read_devices' : leaf
        Map args = gateway ? [tool: leaf, args: leafArgs] : leafArgs
        if (era == 'modern') return call(name, args)
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2025-11-25'])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId, method: 'tools/call',
            params: [name: name, arguments: args]])
        script.handleMcpRequest()
        mcpDriver.parseResponseJson() as Map
    }

    private TestDevice waitFixture(Closure switchValue) {
        def device = Spy(TestDevice)
        device.id = 88
        device.label = 'Budgeted Switch'
        device.getCurrentStates() >> { [[name: 'switch', value: switchValue()]] }
        childDevicesList << device
        NativeInventoryFixture.register(hubGet, '88') { device }
        NativeInventoryFixture.registerDevicesPage(hubGet) { -> childDevicesList }
        device
    }

    def "a #era #route #leaf waitFor ends at the relay budget and says so"() {
        given:
        waitFixture { 'off' }
        long started = clock.get()

        when:
        def response = waitCall(era, route == 'gateway', leaf, leafArgs + [waitFor: [attribute: 'switch', expectedValue: 'on', timeoutMs: 15000]])
        def waited = mcpDriver.parseInner(response).waitFor

        then: 'answered in this request, inline: no background worker, no continuation'
        !response.result.containsKey('requestState')
        !response.result.isError
        runInMillisCalls.isEmpty()

        and: 'the wait stopped by the 6000 ms deadline and reports the cut'
        waited.converged == false
        waited.timedOut == true
        waited.budgetLimited == true
        waited.requestedTimeoutMs == 15000
        waited.timeoutMs <= 6000
        waited.budgetNote
        clock.get() - started <= 6000L

        where:
        [era, route, leaf, leafArgs] << [['modern', 'legacy'], ['gateway', 'flat'],
            [['hub_get_device', [deviceId: '88']], ['hub_list_devices', [deviceIds: ['88']]]]].combinations().collect { it[0..1] + it[2] }
    }

    def "a #era #leaf waitFor that converges inside the budget reports converged without budget fields"() {
        given: 'the switch turns on at its third read'
        int reads = 0
        waitFixture { ++reads >= 3 ? 'on' : 'off' }

        when:
        def response = waitCall(era, true, leaf, leafArgs + [waitFor: [attribute: 'switch', expectedValue: 'on', timeoutMs: 15000]])
        def waited = mcpDriver.parseInner(response).waitFor

        then:
        !response.result.containsKey('requestState')
        waited.converged == true
        (leaf == 'hub_get_device' ? waited.finalValue : waited.devices[0].finalValue) == 'on'
        !waited.containsKey('budgetLimited')
        runInMillisCalls.isEmpty()

        where:
        [era, leaf, leafArgs] << [['modern', 'legacy'],
            [['hub_get_device', [deviceId: '88']], ['hub_list_devices', [deviceIds: ['88']]]]].combinations().collect { [it[0]] + it[1] }
    }

    def "a #era waitFor whose stableForMs cannot settle in the budget is refused before any read"() {
        given:
        waitFixture { 'on' }

        when:
        def response = waitCall(era, true, 'hub_get_device', [deviceId: '88',
            waitFor: [attribute: 'switch', expectedValue: 'on', stableForMs: 7000, timeoutMs: 15000]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('cannot settle')
        !hubGet.calls.any { it.path.startsWith('/device/fullJson/') }
        runInMillisCalls.isEmpty()

        where:
        era << ['modern', 'legacy']
    }

    def "a modern hub_get_device read without waitFor still goes to the background snapshot"() {
        given:
        waitFixture { 'off' }

        when:
        def first = call('hub_read_devices', [tool: 'hub_get_device', args: [deviceId: '88']])

        then:
        first.result.resultType == 'input_required'
        first.result.requestState
        runInMillisCalls.size() == 1
    }
}
