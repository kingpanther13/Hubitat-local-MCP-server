package server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.PermissiveLog
import support.ToolSpecBase

class MrtrCleanupSpec extends ToolSpecBase {
    @Shared private TestChildApp cleanupApp = new TestChildApp(id: 1L, label: 'MCP')

    def setupSpec() { appExecutor.getApp() >> cleanupApp }

    private Map terminal(long expiry, boolean legacy = false) {
        Map rec = [status: 'terminal', leafTool: 'hub_call_rule', outerTool: 'hub_call_rule',
            expiresAt: expiry, updatedAt: 1L,
            terminalResult: [success: false, aggregate: [results: [[success: true]]]],
            terminalIsError: true]
        if (legacy) rec.put('aggregate', [results: [[success: true]]])
        return rec
    }

    private List jobs() { runInCalls.findAll { it[1] == 'runMrtrCleanup' } }

    def 'stored records arm one expiry job and earlier read expiry moves it forward'() {
        given:
        long at = script.now()

        when:
        script._mrtrPutLocked('write', terminal(at + 600000L))
        script._mrtrPutLocked('later', terminal(at + 610000L))
        Map read = terminal(at + 30000L)
        read.leafTool = 'hub_get_logs'
        read.terminalResult = [__slowReadReplay: true, tool: 'hub_get_logs']
        script._mrtrPutLocked('read', read)

        then:
        jobs()*.getAt(0) == [600, 30]
        jobs().every { it[2].overwrite == true }
        mrtrRecords().read.terminalResult.__slowReadReplay

        when: 'only the scheduled callback runs after the read expiry'
        NOW_OVERRIDE.set({ at + 30000L })
        script.runMrtrCleanup()

        then:
        mrtrRecords().keySet() == ['write', 'later'] as Set
        jobs().last()[0] == 570

        when: 'the remaining expiries pass with no requests'
        NOW_OVERRIDE.set({ at + 610000L })
        script.runMrtrCleanup()
        int scheduled = jobs().size()
        script._mrtrEnsureCleanupScheduled()

        then:
        mrtrRecords().isEmpty()
        jobs().size() == scheduled
    }

    def 'unchanged fractional expiry does not repeatedly replace its rounded cleanup job'() {
        given:
        long at = script.now()

        when:
        script._mrtrPutLocked('write', terminal(at + 1501L))
        NOW_OVERRIDE.set({ at + 100L })
        script._mrtrPutLocked('write', terminal(at + 1501L))
        script._mrtrPutLocked('later', terminal(at + 1601L))

        then:
        jobs()*.getAt(0) == [2]

        when: 'a deadline needing an earlier actual callback arrives'
        script._mrtrPutLocked('earlier', terminal(at + 500L))

        then:
        jobs()*.getAt(0) == [2, 1]
    }

    def 'ping bootstrap and lifecycle reset rearm held records without repeated scheduling'() {
        given:
        Map seededMrtr = [old: terminal(script.now() - 1L)]
        seedMrtrRecords(seededMrtr)

        when:
        mcpDriver.pushBody([jsonrpc: '2.0', id: 1, method: 'ping'])
        script.handleMcpRequest()
        20.times { script._mrtrEnsureCleanupScheduled() }

        then:
        mcpDriver.parseResponseJson().error == null
        mcpDriver.parseResponseJson().result instanceof Map
        jobs().size() == 1
        jobs().first()[0] == 1
        mrtrRecords().containsKey('old')

        when: 'initialize has unscheduled the prior job'
        script._mrtrEnsureCleanupScheduled(true)

        then:
        jobs().size() == 2

        when: 'the scheduling metadata is lost while the records are still held'
        (scriptStaticField('MRTR_CLEANUP_SCHEDULES') as Map).clear()
        (scriptStaticField('MRTR_CLEANUP_CHECK_AT') as Map).clear()
        script._mrtrEnsureCleanupScheduled()

        then:
        jobs().size() == 3
    }

    def 'an empty cold store stays idle without creating stored state'() {
        when:
        20.times { script._mrtrEnsureCleanupScheduled() }

        then:
        jobs().isEmpty()
        !atomicStateMap.containsKey('mrtrRequests')
    }

    def 'expired live workers retain checkpoints and work items until their owner stops'() {
        given:
        long at = script.now()
        Map active = [status: 'active', leafTool: 'hub_clone_native_app', expiresAt: at - 1L,
            claimId: 'live', checkpoint: [clonerAppId: 77]]
        Map seededMrtr = [active: active]
        seedMrtrRecords(seededMrtr)
        (scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).add('live')
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).put('live', [stateId: 'active', started: true])
        List paths = []
        script.metaClass.hubInternalGetRaw = { String path, Map params = null, Integer timeout = 30 ->
            paths << path
            [status: 302, data: '']
        }

        when:
        script.runMrtrCleanup()

        then:
        mrtrRecords().active == active
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).containsKey('live')
        paths.isEmpty()
        jobs().isEmpty()

        when: 'read traffic does not restart a timer for a stranded owner'
        NOW_OVERRIDE.set({ at + 3600000L })
        20.times { script._mrtrEnsureCleanupScheduled() }

        then:
        jobs().isEmpty()

        when: 'the owner release path rearms cleanup without further traffic'
        script._mrtrReleaseExecutionLocked('live')

        then:
        jobs().last()[0] == 1

        when:
        NOW_OVERRIDE.set({ at + 3601000L })
        script.runMrtrCleanup()

        then:
        mrtrRecords().isEmpty()
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).isEmpty()
        paths == ['/installedapp/forcedelete/77/quiet']
    }

    def 'a detached worker that dies on an Error settles its record at once and removes its cloner app'() {
        given:
        settingsMap.enableWrite = true
        long at = script.now()
        Map seededMrtr = [active: [status: 'active', leafTool: 'hub_set_rule',
            outerTool: 'hub_set_rule', expiresAt: at + 1000L, claimId: 'worker', generation: 1, claimedGeneration: 1,
            checkpoint: [clonerAppId: 77]]]
        seedMrtrRecords(seededMrtr)
        (scriptStaticField('MRTR_WORK_ITEMS') as Map).put('worker',
            [stateId: 'active', generation: 1, started: false, arguments: [operation: 'update', ruleId: 77, confirm: true, args: [changes: [[part: 'order', value: [ids: []]]]]]])
        List paths = []
        script.metaClass.hubInternalGetRaw = { String path, Map params = null, Integer timeout = 30 ->
            paths << path
            [status: 302, data: '']
        }
        script.metaClass.executeTool = { String tool, Map args, boolean bpsChecked = false ->
            throw new AssertionError('injected worker failure' as Object)
        }

        when: 'no request is left to settle it, so the worker does'
        script.runMrtrSlice([stateId: 'active', claimId: 'worker', generation: 1])

        then:
        thrown(AssertionError)
        !(scriptStaticField('LIVE_WRITE_EXECUTIONS') as Set).contains('worker')
        !(scriptStaticField('MRTR_WORK_ITEMS') as Map).containsKey('worker')
        paths == ['/installedapp/forcedelete/77/quiet']
        mrtrRecords().active.status == 'terminal'
        mrtrRecords().active.terminalResult.outcomeUnknown == true
    }

    def 'scheduler failure is visible at the default log level and backs off without failing publication'() {
        given:
        long at = script.now()
        int attempts = 0
        def nativeLog = new PermissiveLog()
        def peer = newCompiledScriptInstance(app: cleanupApp, state: stateMap,
            atomicState: atomicStateMap, log: nativeLog)
        def buffer = peer.initDebugLogs()
        List errors = buffer.entries
        RUN_IN_OVERRIDE.set({ List call ->
            attempts++
            throw new IllegalStateException('scheduler unavailable')
        })

        when:
        peer._mrtrPutLocked('saved', terminal(at + 600000L))
        20.times { peer._mrtrEnsureCleanupScheduled() }

        then:
        peer.getConfiguredLogLevel() == 'error'
        attempts == 1
        mrtrRecords().containsKey('saved')
        errors.size() == 1
        errors.first().entry.level == 'error'
        errors.first().entry.component == 'mrtr'
        nativeLog.messages.count { it.startsWith('error:') && it.contains('scheduler unavailable') } == 1

        when:
        NOW_OVERRIDE.set({ at + 60000L })
        RUN_IN_OVERRIDE.set(null)
        peer._mrtrEnsureCleanupScheduled()

        then:
        jobs().size() == 1
        jobs().last()[0] == 540
    }

    def 'an accepted callback rearms survivors after a failed replacement during backoff'() {
        given:
        long at = script.now()
        script._mrtrPutLocked('soon', terminal(at + 30000L))
        script._mrtrPutLocked('later', terminal(at + 600000L))
        NOW_OVERRIDE.set({ at + 10000L })
        RUN_IN_OVERRIDE.set({ List call -> throw new IllegalStateException('replacement rejected') })
        script._mrtrPutLocked('earlier', terminal(at + 20000L))

        when: 'the original accepted job fires while requests are backing off'
        NOW_OVERRIDE.set({ at + 30000L })
        RUN_IN_OVERRIDE.set(null)
        script.runMrtrCleanup()

        then:
        mrtrRecords().keySet() == ['later'] as Set
        jobs().last()[0] == 570

        when: 'the rearmed callback runs without intervening request traffic'
        NOW_OVERRIDE.set({ at + 600000L })
        script.runMrtrCleanup()

        then:
        mrtrRecords().isEmpty()
    }

    def 'a missed expiry callback is rearmed by read traffic after its grace interval'() {
        given:
        long at = script.now()
        script._mrtrPutLocked('saved', terminal(at + 1000L))

        when:
        NOW_OVERRIDE.set({ at + 62000L })
        script._mrtrEnsureCleanupScheduled()

        then:
        jobs().size() == 2
        jobs().last()[0] == 1
    }

    @Unroll
    def '#operation survives unavailable storage even when MCP logging is cold'() {
        given:
        def nativeLog = new PermissiveLog()
        def peer = newCompiledScriptInstance(app: cleanupApp, state: stateMap, log: nativeLog,
            atomicState: { throw new IllegalStateException('storage unavailable') })
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()
        peer._writeStateCacheInvalidate()

        when:
        peer."$operation"(*arguments)

        then:
        noExceptionThrown()
        nativeLog.messages.any { it.startsWith('error:') && it.contains('storage unavailable') }
        if (operation == 'runMrtrCleanup') assert jobs().last()[0] == 60

        where:
        operation                       | arguments
        '_cleanupRetiredToolState'       | []
        '_mrtrEnsureCleanupScheduled'    | []
        'runMrtrCleanup'                 | []
        '_mrtrCleanupRecord'             | [[checkpoint: [clonerAppId: 'invalid']]]
    }

    @Unroll
    def 'warm cleanup check bypasses a busy write mutex with records=#hasRecords'() {
        given:
        if (hasRecords) script._mrtrPutLocked('saved', terminal(script.now() + 600000L))
        script._mrtrEnsureCleanupScheduled()
        def peer = newCompiledScriptInstance(app: cleanupApp, state: stateMap, atomicState: atomicStateMap)
        def done = new CountDownLatch(1)
        List failures = []
        Thread reader
        boolean completed

        when:
        synchronized (scriptStaticField('WRITE_RESERVATION_LOCK')) {
            reader = Thread.start {
                try { peer._mrtrEnsureCleanupScheduled() }
                catch (Throwable failure) { failures << failure }
                finally { done.countDown() }
            }
            completed = done.await(2, TimeUnit.SECONDS)
        }
        reader.join(5000)

        then:
        completed
        failures.isEmpty()
        !reader.alive

        where:
        hasRecords << [false, true]
    }

}
