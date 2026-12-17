package server

import groovy.json.JsonOutput
import java.util.concurrent.atomic.AtomicLong
import spock.lang.Shared
import support.TestChildApp
import support.ToolSpecBase

class LogMrtrContinuationSpec extends ToolSpecBase {
    @Shared private TestChildApp loggingApp = new TestChildApp(id: 402L)

    def setupSpec() { appExecutor.getApp() >> loggingApp }

    def setup() {
        settingsMap.enableRead = true
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        settingsMap.relayBudgetMs = 6000
        settingsMap.mcpLogLevel = 'error'
        script.metaClass._isCloudRequest = { -> true }
        def clock = new AtomicLong(1234567890000L)
        NOW_OVERRIDE.set({ -> clock.get() })
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms -> clock.addAndGet(ms) })
    }

    private Map call(String outer, Map args, String stateId = null) {
        def params = [name: outer, arguments: args]
        if (stateId != null) params.requestState = stateId
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call', 'Mcp-Name': outer])
        mcpDriver.pushBody([jsonrpc: '2.0', id: ++mcpDriver.lastSentId,
            method: 'tools/call', params: params])
        script.handleMcpRequest()
        mcpDriver.parseResponseJson() as Map
    }

    def 'queued device log worker and continuation remain available when bypass is revoked'() {
        given:
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/logs/past/json') { '[]' }
        def args = [tool: 'hub_get_logs', args: [deviceId: '42']]
        def first = call('hub_read_diagnostics', args)
        assert first.result.resultType == 'input_required'
        assert runInMillisCalls.size() == 1
        settingsMap.bypassDeviceAllowlist = false

        when:
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        def completed = call('hub_read_diagnostics', args, first.result.requestState)

        then: 'the scoped read plus its identity probe (empty result); revoking bypass gates neither'
        completed.result.resultType == 'complete'
        completed.result.isError != true
        mcpDriver.parseInner(completed).count == 0
        mcpDriver.parseInner(completed).deviceIdResolved == false
        hubGet.calls*.path == ['/logs/past/json', '/device/fullJson/42']
    }

    def "native log reads continue without foreground HTTP and preserve scoped full messages"() {
        given:
        settingsMap.enableWrite = false
        def text = 'diagnostic ' + ('x' * 12000)
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(["2026-09-06 12:00:00.000\tERROR\tapp|42|Example|${text}".toString()])
        }
        def args = [tool: 'hub_get_logs', args: [appId: '42']]

        when:
        def first = call('hub_read_diagnostics', args)
        String stateId = first.result.requestState

        then:
        first.result.resultType == 'input_required'
        stateId
        hubGet.calls.empty
        script._activeWrites().empty
        runInMillisCalls.size() == 1
        runInMillisCalls[0][1] == 'runNativeLogFetch'
        runInMillisCalls[0][2].data.query == [type: 'app', id: '42']

        when:
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        long fetchedAt = script.now()
        NOW_OVERRIDE.set({ -> fetchedAt + 29000L })
        def result = call('hub_read_diagnostics', args, stateId)

        then:
        result.result.resultType == 'complete'
        mcpDriver.parseInner(result).entries[0].message == "app|42|Example|${text}"
        atomicStateMap.mrtrRequests[stateId].terminalResult == [__slowReadReplay: true, tool: 'hub_get_logs']
        atomicStateMap.mrtrRequests[stateId].expiresAt == fetchedAt + 30000L

        when:
        def replay = call('hub_read_diagnostics', args, stateId)

        then:
        mcpDriver.parseInner(replay).entries[0].message == "app|42|Example|${text}"
        hubGet.calls.size() == 1
    }

    def "a terminal replay of a fresh read serves the finished read for the whole replay window (useGateways: #gateways)"() {
        given:
        settingsMap.useGateways = gateways
        String outer = gateways ? 'hub_read_diagnostics' : 'hub_get_logs'
        def reads = new AtomicLong(0)
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(["2026-09-06 12:00:00.000\tINFO\tapp|42|Example|read ${reads.incrementAndGet()}".toString()])
        }
        def args = gateways ? [tool: 'hub_get_logs', args: [appId: '42', fresh: true]] : [appId: '42', fresh: true]
        def first = call(outer, args)
        String stateId = first.result.requestState
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        long fetchedAt = script.now()
        def done = call(outer, args, stateId)
        assert done.result.resultType == 'complete'
        assert mcpDriver.parseInner(done).entries[0].message.endsWith('read 1')

        when: 'the client replays the finished requestState after the 5 s fresh limit, inside the 30 s replay window'
        NOW_OVERRIDE.set({ -> fetchedAt + 29000L })
        def replay = call(outer, args, stateId)

        then: 'the same rows, with no new read'
        replay.result.resultType == 'complete'
        replay.result.isError != true
        mcpDriver.parseInner(replay).entries[0].message.endsWith('read 1')
        runInMillisCalls.size() == 1
        hubGet.calls.size() == 1

        where:
        gateways << [true, false]
    }

    def "a terminal replay serves the read it finished with after another fresh read of the same scope (landed: #landed)"() {
        given:
        def reads = new AtomicLong(0)
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(["2026-09-06 12:00:00.000\tINFO\tapp|42|Example|read ${reads.incrementAndGet()}".toString()])
        }
        def args = [tool: 'hub_get_logs', args: [appId: '42', fresh: true]]
        String stateId = call('hub_read_diagnostics', args).result.requestState
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        long fetchedAt = script.now()
        assert mcpDriver.parseInner(call('hub_read_diagnostics', args, stateId)).entries[0].message.endsWith('read 1')

        when: 'another caller reads fresh 10 s later, then the first client replays its finished requestState'
        NOW_OVERRIDE.set({ -> fetchedAt + 10000L })
        def other = call('hub_read_diagnostics', args)
        if (landed) script.runNativeLogFetch(runInMillisCalls[1][2].data as Map)
        NOW_OVERRIDE.set({ -> fetchedAt + 29000L })
        def replay = call('hub_read_diagnostics', args, stateId)

        then:
        other.result.resultType == 'input_required'
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).entries[0].message.endsWith('read 1')
        runInMillisCalls.size() == 2

        where:
        landed << [false, true]
    }

    def "a terminal replay does not serve a read that a past-log delete marked deleted"() {
        given:
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(["2026-09-06 12:00:00.000\tINFO\tapp|42|Example|read 1"]) }
        hubGet.register('/hub/advanced/deletePastLogs') { params -> 'done, reboot hub to restart logging' }
        def args = [tool: 'hub_get_logs', args: [appId: '42', fresh: true]]
        String stateId = call('hub_read_diagnostics', args).result.requestState
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        assert mcpDriver.parseInner(call('hub_read_diagnostics', args, stateId)).entries[0].message.endsWith('read 1')

        when: 'another caller still waits on that read when the past logs are deleted, then the first client replays'
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        String key = snapshots.keySet().find { it.endsWith(':app:42') }
        (snapshots[key] as Map).readers = 1
        assert script.toolDeleteLogs([mode: 'past', confirm: true]).success == true
        assert (snapshots[key] as Map).deleted == true
        def replay = call('hub_read_diagnostics', args, stateId)

        then: 'the deleted read is not served again'
        !JsonOutput.toJson(replay).contains('read 1')

        cleanup:
        snapshots.clear()
    }

    def "a terminal replay serves the read it answered from when a newer read landed before its record was stored"() {
        given:
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(["2026-09-06 12:00:00.000\tINFO\tapp|42|Example|read 1"]) }
        def args = [tool: 'hub_get_logs', args: [appId: '42', fresh: true]]
        String stateId = call('hub_read_diagnostics', args).result.requestState
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        long readAt = script.now()
        NOW_OVERRIDE.set({ -> readAt + 4000L })
        assert mcpDriver.parseInner(call('hub_read_diagnostics', args, stateId)).entries[0].message.endsWith('read 1')

        when: 'another fresh read had replaced that read just before the record was stored'
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        String key = snapshots.keySet().find { it.endsWith(':app:42') }
        Map first = snapshots[key] as Map
        snapshots.put("${key}@${first.at}".toString(), first)
        snapshots.put(key, first + [at: readAt + 4000L, fetchId: 'newer', text: (first.text as String).replace('read 1', 'read 2')])
        def replay = call('hub_read_diagnostics', args, stateId)

        then:
        atomicStateMap.mrtrRequests[stateId].finishedAt == readAt + 4000L
        mcpDriver.parseInner(replay).entries[0].message.endsWith('read 1')
        hubGet.calls.size() == 1
    }

    def "a kept read that another fresh read replaced gives up its slot when all are in use"() {
        given: 'one kept read beside its replacement, and six reads still running'
        long at = script.now()
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        hubGet.register('/logs/past/json') { params -> '[]' }
        def args = [tool: 'hub_get_logs', args: [appId: '42', fresh: true]]
        call('hub_read_diagnostics', args)
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        NOW_OVERRIDE.set({ -> at + 10000L })
        call('hub_read_diagnostics', args)
        List kept = snapshots.keySet().findAll { it.contains('@') } as List
        (0..<6).each { snapshots.put("pending-${it}".toString(), [at: at + 10000L, pending: true]) }

        when:
        def other = script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: at + 10000L])

        then:
        kept.size() == 1
        other.state == 'pending'
        snapshots.size() == 8
        !snapshots.containsKey(kept[0])
    }

    def "a fresh past read uses the background read only while it is at most 5 s old"() {
        given:
        def reads = new AtomicLong(0)
        hubGet.register('/logs/past/json') { params ->
            JsonOutput.toJson(["2026-09-06 12:00:00.000\tINFO\tapp|42|Example|read ${reads.incrementAndGet()}".toString()])
        }
        def plain = [tool: 'hub_get_logs', args: [appId: '42']]
        def fresh = [tool: 'hub_get_logs', args: [appId: '42', fresh: true]]
        def first = call('hub_read_diagnostics', plain)
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        assert mcpDriver.parseInner(call('hub_read_diagnostics', plain, first.result.requestState)).entries[0].message.endsWith('read 1')

        when: 'a fresh call while the read is young'
        def young = call('hub_read_diagnostics', fresh)

        then: 'served from it, no new read'
        young.result.resultType == 'complete'
        mcpDriver.parseInner(young).entries[0].message.endsWith('read 1')
        runInMillisCalls.size() == 1

        when: 'a fresh call 5 s later, and its continuation before the new read lands'
        long at = script.now()
        NOW_OVERRIDE.set({ -> at + 5000L })
        def pending = call('hub_read_diagnostics', fresh)
        def waiting = call('hub_read_diagnostics', fresh, pending.result.requestState)

        then: 'one new read in the same slot, which the continuation waits on'
        pending.result.resultType == 'input_required'
        waiting.result.resultType == 'input_required'
        runInMillisCalls.size() == 2
        runInMillisCalls[1][2].data.key == '402:app:42'

        when:
        script.runNativeLogFetch(runInMillisCalls[1][2].data as Map)
        def served = call('hub_read_diagnostics', fresh, waiting.result.requestState ?: pending.result.requestState)

        then:
        served.result.resultType == 'complete'
        mcpDriver.parseInner(served).entries[0].message.endsWith('read 2')
        reads.get() == 2
    }

    def "failed native workers do not repeat and the next call can recover"() {
        given:
        hubGet.register('/logs/past/json') { params -> throw new IllegalStateException('503 unavailable') }
        script._nativeLogSnapshot(null, [__reqT0: 1234567880000L])
        def job = runInMillisCalls[0][2].data as Map

        when:
        script.runNativeLogFetch(job)
        script.runNativeLogFetch(job)

        then:
        hubGet.calls.size() == 1

        when:
        script._nativeLogSnapshot(null, [__reqT0: 1234567880000L])

        then:
        def failure = thrown(IllegalStateException)
        failure.message.contains('503 unavailable')

        when:
        hubGet.register('/logs/past/json') { params -> '[]' }
        script._nativeLogSnapshot(null, [__reqT0: 1234567880000L])
        script.runNativeLogFetch(runInMillisCalls[1][2].data as Map)
        def recovered = script._nativeLogSnapshot(null, [:])

        then:
        recovered.state == 'ready'
        recovered.text == '[]'
        hubGet.calls.size() == 2
    }

    def "native log reads evict completed one-round snapshots without disturbing pending workers"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        (0..<6).each { index ->
            snapshots.put("pending-${index}".toString(), [at: timestamp - 20000L, pending: true])
        }
        snapshots.put('old-ready', [at: timestamp - 10000L, pending: false, text: '[]'])
        snapshots.put('new-ready', [at: timestamp - 1000L, pending: false, text: '[]'])
        hubGet.register('/logs/past/json') { params -> '[]' }

        when:
        def first = script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp - 10000L])

        then:
        first.state == 'pending'
        runInMillisCalls.size() == 1
        !snapshots.containsKey('old-ready')
        snapshots.containsKey('new-ready')
        (0..<6).every { index -> snapshots.get("pending-${index}".toString()).pending == true }
        snapshots.size() == 8
        hubGet.calls.empty

        when:
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        def ready = script._nativeLogSnapshot([type: 'app', id: '42'], [:])

        then:
        ready.state == 'ready'
        ready.text == '[]'
        hubGet.calls.size() == 1
        runInMillisCalls.size() == 1
    }

    def "a worker result cannot be evicted before its foreground caller observes it"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        (0..<7).each { index ->
            snapshots.put("pending-${index}".toString(), [at: timestamp, pending: true])
        }
        hubGet.register('/logs/past/json') { params -> '[]' }
        Exception capacityFailure = null
        Map sharedResult = null
        RUN_IN_MILLIS_OVERRIDE.set({ List scheduled ->
            runInMillisCalls << scheduled
            if (scheduled[2].data.query.id == '42') {
                script.runNativeLogFetch(scheduled[2].data as Map)
                sharedResult = script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])
                try {
                    script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp - 10000L])
                } catch (IllegalStateException error) {
                    capacityFailure = error
                }
            }
        })

        when:
        def result = script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])

        then:
        capacityFailure?.message?.contains('Background read capacity is full')
        sharedResult.state == 'ready'
        result.state == 'ready'
        result.text == '[]'
        runInMillisCalls.size() == 1
        hubGet.calls.size() == 1

        when:
        def next = script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp - 10000L])

        then:
        next.state == 'pending'
        runInMillisCalls.size() == 2
        hubGet.calls.size() == 1
        snapshots.size() == 8
    }

    def "TTL cleanup retains an observed snapshot until its reader returns pending=#pending"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        long ttl = pending ? 90000L : 30000L
        String key = '402:app:42'
        snapshots.put(key, [at: timestamp - ttl + 1L, pending: pending,
            fetchId: 'original', text: '[]', readers: 0])
        Map observed = null
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            NOW_OVERRIDE.set({ -> timestamp + 1L })
            script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp - 10000L])
            observed = snapshots.get(key)
            if (observed != null) {
                observed.pending = false
                observed.text = 'original result'
            }
        })
        // A pending entry reaches TTL inside its wait; a ready entry is observed
        // by an already active caller while another request sweeps the pool.
        if (!pending) snapshots.get(key).readers = 1

        when:
        Map result
        if (pending) {
            result = script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])
        } else {
            NOW_OVERRIDE.set({ -> timestamp + 1L })
            script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp - 10000L])
            result = script._observeHubReadSnapshot(key, 'original', null, [:])
            snapshots.get(key).readers = 0
        }

        then:
        result.state == 'ready'
        result.text == (pending ? 'original result' : '[]')
        snapshots.get(key).fetchId == 'original'
        snapshots.get(key).readers == 0
        runInMillisCalls.size() == 1
        runInMillisCalls[0][2].data.query.id == '99'

        when:
        script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp - 10000L])

        then:
        !snapshots.containsKey(key)
        runInMillisCalls.size() == 1

        where:
        pending << [true, false]
    }

    def "leaked reader retention is bounded for #phase snapshots"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        snapshots.put('stale', [at: timestamp, pending: phase != 'ready', readers: 1,
            replayProtected: true, work: [tool: phase == 'health' ? 'hub_get_device_health' : 'hub_get_logs']])

        when:
        NOW_OVERRIDE.set({ -> timestamp + ttl })
        script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp])

        then:
        snapshots.get('stale').readers == 1

        when:
        NOW_OVERRIDE.set({ -> timestamp + 599999L })
        script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp])

        then:
        snapshots.get('stale').readers == 1

        when:
        NOW_OVERRIDE.set({ -> timestamp + 600000L })
        script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: timestamp])

        then:
        !snapshots.containsKey('stale')

        where:
        phase    | ttl
        'logs'   | 90000L
        'health' | 240000L
        'ready'  | 30000L
    }

    def "hard expiry recovers all eight leaked slots and fences an old queued worker"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        (0..<8).each { index ->
            snapshots.put("402:app:${index}".toString(), [at: timestamp - 600000L,
                pending: true, readers: 1, fetchId: 'old'])
        }
        Map oldJob = [key: '402:app:0', owner: '402', fetchId: 'old', query: [type: 'app', id: '0']]
        hubGet.register('/logs/past/json') { params -> 'new result' }

        when:
        def result = script._nativeLogSnapshot([type: 'app', id: '0'], [__reqT0: timestamp - 10000L])
        script.runNativeLogFetch(oldJob)

        then:
        result.state == 'pending'
        snapshots.size() == 1
        snapshots.get('402:app:0').fetchId != 'old'
        runInMillisCalls.size() == 1
        hubGet.calls.empty

        when:
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)

        then:
        snapshots.get('402:app:0').text == 'new result'
        hubGet.calls.size() == 1
    }

    def "an in-flight worker cannot publish across hard expiry"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp - 10000L])
        Map oldJob = runInMillisCalls[0][2].data as Map
        snapshots.get(oldJob.key).readers = 1
        hubGet.register('/logs/past/json') { params ->
            NOW_OVERRIDE.set({ -> timestamp + 600000L })
            script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])
            'old result'
        }

        when:
        script.runNativeLogFetch(oldJob)

        then:
        runInMillisCalls.size() == 2
        snapshots.get(oldJob.key).fetchId == runInMillisCalls[1][2].data.fetchId
        snapshots.get(oldJob.key).pending == true
        !snapshots.get(oldJob.key).containsKey('text')
        hubGet.calls.size() == 1
    }

    def "hard expiry during observation leaves replacement reader accounting intact"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            NOW_OVERRIDE.set({ -> timestamp + 600000L })
            script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])
            snapshots.get('402:app:42').readers = 2
        })

        when:
        script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])

        then:
        def failure = thrown(IllegalStateException)
        failure.message.contains('snapshot expired or was lost')
        runInMillisCalls.size() == 2
        snapshots.get('402:app:42').readers == 2
        hubGet.calls.empty
    }

    def "a lost or replaced foreground snapshot fails without claiming replacement readers replacement=#replacement"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        PAUSE_EXECUTION_OVERRIDE.set({ Long ms ->
            String key = runInMillisCalls[0][2].data.key
            snapshots.remove(key)
            if (replacement) snapshots.put(key, [at: timestamp, fetchId: 'replacement',
                pending: false, text: 'newer data', readers: 2])
        })

        when:
        script._nativeLogSnapshot([type: 'app', id: '42'], [__reqT0: timestamp])

        then:
        def failure = thrown(IllegalStateException)
        failure.message.contains('snapshot expired or was lost')
        runInMillisCalls.size() == 1
        hubGet.calls.empty
        !replacement || snapshots.values().first().readers == 2

        where:
        replacement << [false, true]
    }

    def "terminal native log replay retains its original snapshot under capacity pressure until expiry"() {
        given:
        def rows = ['2026-09-06 12:00:00.000\tERROR\tapp|42|Example|original']
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(rows) }
        def args = [tool: 'hub_get_logs', args: [appId: '42']]
        def first = call('hub_read_diagnostics', args)
        String stateId = first.result.requestState
        script.runNativeLogFetch(runInMillisCalls[0][2].data as Map)
        long fetchedAt = script.now()
        def completed = call('hub_read_diagnostics', args, stateId)
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        (0..<7).each { index ->
            snapshots.put("pending-${index}".toString(), [at: fetchedAt, pending: true])
        }
        rows = ['2026-09-06 12:00:01.000\tERROR\tapp|42|Example|newer']
        NOW_OVERRIDE.set({ -> fetchedAt + 29000L })

        when:
        def rejected = call('hub_read_diagnostics', [tool: 'hub_get_logs', args: [appId: '99']])
        def replay = call('hub_read_diagnostics', args, stateId)

        then:
        completed.result.resultType == 'complete'
        rejected.error != null || rejected.result?.isError == true
        JsonOutput.toJson(rejected).contains('Background read capacity is full')
        replay.result.resultType == 'complete'
        mcpDriver.parseInner(replay).entries == mcpDriver.parseInner(completed).entries
        mcpDriver.parseInner(replay).entries[0].message == 'app|42|Example|original'
        hubGet.calls.size() == 1
        runInMillisCalls.size() == 1
        snapshots.size() == 8
        atomicStateMap.mrtrRequests[stateId].expiresAt == fetchedAt + 30000L

        when:
        NOW_OVERRIDE.set({ -> fetchedAt + 30000L })
        def expired = call('hub_read_diagnostics', args, stateId)
        def next = script._nativeLogSnapshot([type: 'app', id: '99'], [__reqT0: fetchedAt])

        then:
        expired.error != null
        JsonOutput.toJson(expired).contains('Invalid or expired requestState')
        next.state == 'pending'
        runInMillisCalls.size() == 2
        snapshots.size() == 8
        hubGet.calls.size() == 1
    }

    def "a full pool of pending reads rejects a native log call without empty continuation rounds"() {
        given:
        Map snapshots = scriptStaticField('NATIVE_LOG_SNAPSHOTS') as Map
        long timestamp = script.now()
        (0..<8).each { index ->
            snapshots.put("pending-${index}".toString(), [at: timestamp, pending: true])
        }

        when:
        def response = call('hub_read_diagnostics', [tool: 'hub_get_logs', args: [appId: '42']])

        then:
        response.error != null || response.result?.isError == true
        JsonOutput.toJson(response).contains('Background read capacity is full')
        response.result?.resultType != 'input_required'
        runInMillisCalls.empty
        hubGet.calls.empty
        snapshots.size() == 8
        script.now() == timestamp
    }

    def "MCP log history uses requestState, and a clear finishes at once and fences the pending recovery"() {
        given:
        script.mcpLog('error', 'server', 'retained error')
        def nativeLine = script.log.messages.last()
        def rows = ["2026-09-06 12:00:00.000\tERROR\tapp|402|MCP|${nativeLine.substring(nativeLine.indexOf(':') + 1)}".toString()]
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(rows) }
        def args = [tool: 'hub_get_logs', args: [mode: 'mcp']]

        when:
        def first = call('hub_read_diagnostics', args)

        then:
        first.result.resultType == 'input_required'
        hubGet.calls.empty

        when: 'the clear arrives while recovery is still queued'
        def generation = atomicStateMap.debugLogGeneration
        def cleared = call('hub_manage_logs', [tool: 'hub_delete_logs', args: [mode: 'mcp']])

        then: 'it completes in one request without reading the history'
        cleared.result.resultType != 'input_required'
        mcpDriver.parseInner(cleared).success == true
        mcpDriver.parseInner(cleared).clearedCount == null
        atomicStateMap.debugLogGeneration != generation
        hubGet.calls.empty

        when: 'the queued recovery worker runs late and the read continues'
        script.runDebugLogHistoryFetch(runInMillisCalls.find { it[1] == 'runDebugLogHistoryFetch' }[2].data as Map)
        def recovered = call('hub_read_diagnostics', args, first.result.requestState as String)

        then: 'the old generation never comes back'
        mcpDriver.parseInner(recovered).entries.every { it.message != 'retained error' }
        hubGet.calls.empty
    }
}
