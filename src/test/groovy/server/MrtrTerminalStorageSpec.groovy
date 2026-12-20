package server

import groovy.json.JsonOutput

import spock.lang.Shared
import support.TestChildApp
import support.ToolSpecBase

/**
 * Durable-shape contract for terminal MCP request-state records.
 *
 * Active records retain their continuation inputs. Once a result is terminal,
 * terminalResult is the replay source and the working aggregate is redundant.
 */
class MrtrTerminalStorageSpec extends ToolSpecBase {

    @Shared private TestChildApp lifecycleApp = new TestChildApp(id: 1L, label: 'MCP')

    private static class FailOnceAtomicState extends LinkedHashMap {
        int failuresRemaining
        int mrtrWrites
        Object put(Object key, Object value) {
            if (key?.toString() == 'mrtrRequests') {
                mrtrWrites++
                if (failuresRemaining > 0) {
                    failuresRemaining--
                    throw new IllegalStateException('injected state write failure')
                }
            }
            return super.put(key, value)
        }
    }

    def setupSpec() {
        appExecutor.getApp() >> lifecycleApp
    }

    def setup() {
        lifecycleApp.settingsStore.clear()
        settingsMap.enableWrite = true
    }

    private Map modernCall(String toolName, Map args, String requestState) {
        int id = ++mcpDriver.lastSentId
        mcpDriver.pushHeaders([
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': 'tools/call',
            'Mcp-Name': toolName
        ])
        mcpDriver.pushBody([
            jsonrpc: '2.0', id: id, method: 'tools/call',
            params: [name: toolName, arguments: args, requestState: requestState]
        ])
        script.handleMcpRequest()
        return mcpDriver.parseResponseJson() as Map
    }

    private Map claimedRecord(String outerTool, String leafTool, Map args,
                              String claimId, int generation, Map extra = [:]) {
        long at = script.now() as Long
        Map rec = [
            schemaVersion: 1,
            status: 'active',
            outerTool: outerTool,
            leafTool: leafTool,
            argDigest: script._mrtrBinding(outerTool, leafTool, args).argDigest,
            startedAt: at - 1000L,
            updatedAt: at,
            expiresAt: at + 60000L,
            rounds: 1,
            generation: generation,
            claimId: claimId,
            claimedGeneration: generation,
            claimedAt: at
        ]
        rec.putAll(extra)
        return rec
    }

    private void installRecord(String stateId, Map rec) {
        Map seededMrtr = [(stateId): rec]
        seedMrtrRecords(seededMrtr)
    }

    def "successful terminal publication removes the working aggregate and replays without running the leaf"() {
        given: 'a claimed multi-rule request whose final result already contains every slice outcome'
        String stateId = 'mrtr-terminal-success-0001'
        Map args = [ruleId: [11, 12], action: 'stop']
        Map workingAggregate = [
            kind: 'call_rule',
            results: [[ruleId: 11, success: true], [ruleId: 12, success: true]],
            ruleIds: [11, 12],
            anyPartial: false
        ]
        Map result = [
            success: true,
            results: [[ruleId: 11, success: true], [ruleId: 12, success: true]],
            ruleIds: [11, 12],
            mrtr: [continued: true, rounds: 2, startedAt: script.now() - 1000L]
        ]
        Map rec = claimedRecord('hub_call_rule', 'hub_call_rule', args,
            'claim-terminal-success', 2, [aggregate: workingAggregate])
        installRecord(stateId, rec)

        when:
        boolean stored = script._mrtrStoreTerminal(stateId, rec,
            [claimId: 'claim-terminal-success', generation: 2], result, false)
        Map terminal = (mrtrRecords() as Map)[stateId] as Map

        then: 'terminalResult is the sole copy of the assembled outcome'
        stored
        terminal.status == 'terminal'
        !terminal.containsKey('aggregate')
        terminal.terminalResult == result

        when: 'the class-live terminal evidence is cleared'
        (scriptStaticField('MRTR_TERMINAL_EVIDENCE') as Map).clear()
        Map replay = modernCall('hub_call_rule', args, stateId)

        then: 'the public requestState path replays the complete result without leaf execution'
        replay.result.resultType == 'complete'
        !replay.result.isError
        mcpDriver.parseInner(replay) == result
    }

    def "terminal publication keeps an error's embedded aggregate while removing the record aggregate"() {
        given:
        String stateId = 'mrtr-terminal-error-00001'
        Map args = [ruleId: [21, 22], action: 'start']
        Map completed = [
            kind: 'call_rule',
            results: [[ruleId: 21, success: true]],
            ruleIds: [21, 22]
        ]
        Map failure = [
            success: false,
            isError: true,
            error: 'The final worker failed after earlier committed work.',
            aggregate: completed,
            note: 'Inspect the aggregate before retrying.'
        ]
        Map rec = claimedRecord('hub_call_rule', 'hub_call_rule', args,
            'claim-terminal-error', 3, [
                aggregate: completed,
                nextArguments: [ruleId: [22], action: 'start'],
                checkpoint: [phase: 'second-slice']
            ])
        installRecord(stateId, rec)

        when:
        boolean stored = script._mrtrStoreTerminal(stateId, rec,
            [claimId: 'claim-terminal-error', generation: 3], failure, true)
        Map terminal = (mrtrRecords() as Map)[stateId] as Map

        then:
        stored
        !terminal.containsKey('aggregate')
        !terminal.containsKey('nextArguments')
        !terminal.containsKey('checkpoint')
        terminal.terminalIsError == true
        terminal.terminalResult == failure
        terminal.terminalResult.aggregate == completed
    }

    def "continuation cap keeps its merged outcome inside terminalResult without a second record copy"() {
        given: 'a driver-install ledger fixture at the final owner slice'
        String stateId = 'mrtr-terminal-capped-0001'
        Map originalArgs = [installs: [[name: 'one'], [name: 'two'], [name: 'three']], confirm: true]
        Map prior = [
            kind: 'driver_installs',
            installs: [[name: 'one', success: true]],
            anyPartial: true
        ]
        Map rec = claimedRecord('hub_create_driver', 'hub_create_driver', originalArgs,
            'claim-terminal-capped', 4, [
                rounds: (script._mrtrMaxContinuationSlices() as Integer) - 1,
                aggregate: prior,
                nextArguments: [installs: [[name: 'two'], [name: 'three']], confirm: true],
                checkpoint: [cursor: 1]
            ])
        installRecord(stateId, rec)
        Map slice = [
            success: true,
            status: 'in_progress',
            installs: [[name: 'two', success: true]],
            installsRemaining: [[name: 'three']],
            partial: true,
            resume: [operation: 'installs']
        ]

        when:
        Map outcome = script._mrtrCommitSlice(stateId, rec,
            [claimId: 'claim-terminal-capped', generation: 4], originalArgs, slice) as Map
        Map terminal = (mrtrRecords() as Map)[stateId] as Map

        then: 'the cap response retains committed outcomes and exact remaining work'
        outcome.outcome == 'terminal'
        outcome.isError == true
        outcome.result.status == 'continuation_limit'
        outcome.result.aggregate.installs*.name == ['one', 'two']
        outcome.result.installsRemaining*.name == ['three']

        and: 'only active-only fields and the redundant record aggregate are discarded'
        !terminal.containsKey('aggregate')
        !terminal.containsKey('nextArguments')
        !terminal.containsKey('checkpoint')
        terminal.terminalResult == outcome.result
        terminal.outerTool == 'hub_create_driver'
        terminal.leafTool == 'hub_create_driver'
        terminal.argDigest == script._mrtrBinding('hub_create_driver', 'hub_create_driver', originalArgs).argDigest
    }

}
