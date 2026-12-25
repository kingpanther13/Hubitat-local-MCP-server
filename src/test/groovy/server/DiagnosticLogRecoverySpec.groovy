package server

import groovy.json.JsonOutput
import spock.lang.Shared
import support.TestChildApp
import support.TestHub
import support.TestLocation
import support.ToolSpecBase

class DiagnosticLogRecoverySpec extends ToolSpecBase {
    @Shared private TestChildApp loggingApp = new TestChildApp(id: 402L)
    @Shared private TestLocation loggingLocation = new TestLocation(hub: new TestHub())

    def setupSpec() {
        appExecutor.getApp() >> loggingApp
        appExecutor.getLocation() >> loggingLocation
    }

    def setup() {
        settingsMap.mcpLogLevel = 'error'
    }

    private void failColdHistory() {
        script.initDebugLogs()
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()
        hubGet.register('/logs/past/json') { params -> throw new IllegalStateException('503 history unavailable') }
    }

    def "hub info never loads the log history: it counts entries only once hub_get_logs has loaded them"() {
        given:
        failColdHistory()

        when:
        def result = script.toolGetHubInfo([:])

        then:
        result.mcpServerVersion == script.currentVersion()
        result.mcpDeviceCount == 0
        result.mcpLogEntries == null
        !result.containsKey('mcpLogReadError')
        result.readEnabled == true
        !hubGet.calls.any { it.path == '/logs/past/json' }

        when:
        hubGet.register('/logs/past/json') { params -> '[]' }
        script.getDebugLogReadResult([:])
        def loaded = script.toolGetHubInfo([:])
        script.mcpLog('error', 'server', 'first')
        script.mcpLog('error', 'server', 'second')

        then:
        loaded.mcpLogEntries == 0
        script.toolGetHubInfo([:]).mcpLogEntries == 2
    }

    def "bug report retains environment and issue context while marking unavailable logs"() {
        given:
        failColdHistory()

        when:
        def result = script.toolGenerateBugReport([title: 'Device command failed', expected: 'Light turns on', actual: 'Light stayed off'])

        then:
        result.success
        result.suggestedTitle.contains('Device command failed')
        result.report.contains('## Environment')
        result.report.contains('Light turns on')
        result.report.contains('MCP log history unavailable')
        !result.report.contains('No relevant errors logged')
        result.logs.error.contains('503 history unavailable')
        result.logs.relevantCount == null
    }

    def "malformed native history remains retryable for diagnostic readers"() {
        given:
        failColdHistory()
        hubGet.register('/logs/past/json') { params -> '{"unexpected":"object"}' }

        when:
        def failed = script.getDebugLogReadResult()

        then:
        failed.entries == null
        failed.error.contains('Unexpected native log history response')

        when:
        hubGet.register('/logs/past/json') { params -> '[]' }
        def retried = script.getDebugLogReadResult()

        then:
        retried.entries == []
        !retried.error
    }

    def "custom rule diagnostics retain rule and execution data when native logs fail"() {
        given:
        def child = new TestChildApp(id: 42L, label: 'Test rule')
        child.ruleData = [id: 42L, name: 'Test rule', enabled: true, executionCount: 9,
                          triggers: [[type: 'device']], conditions: [], actions: [[cmd: 'on']]]
        childAppsList << child
        failColdHistory()

        when:
        def result = script.toolGetRuleDiagnostics([ruleId: '42'])

        then:
        result.rule.name == 'Test rule'
        result.execution.count == 9
        result.structure.triggerCount == 1
        result.logReadError.contains('503 history unavailable')
        result.logs.recentCount == null
        result.logs.errorCount == null
    }

    def "clear needs no history read, so a failing cold recovery cannot block it, and old rows never return"() {
        given:
        script.log.messages.clear()
        script.mcpLog('error', 'server', 'old error')
        def line = script.log.messages.last()
        def nativeRows = ["2026-09-06 12:00:00.000\tERROR\tapp|402|MCP|${line.substring(line.indexOf(':') + 1)}".toString()]
        failColdHistory()
        def oldGeneration = atomicStateMap.debugLogGeneration

        when:
        def result = script.toolDeleteLogs([mode: 'mcp'])

        then:
        result.success
        result.clearedCount == null
        atomicStateMap.debugLogGeneration != oldGeneration

        when:
        hubGet.register('/logs/past/json') { params -> JsonOutput.toJson(nativeRows) }
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()

        then:
        script.getDebugLogEntries() == []
    }

}
