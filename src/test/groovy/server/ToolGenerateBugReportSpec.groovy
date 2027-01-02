package server

import spock.lang.Shared
import spock.lang.Unroll
import support.RMUtilsMock
import support.TestChildApp
import support.TestHub
import support.TestLocation
import support.ToolSpecBase

/**
 * Spec for toolGenerateBugReport (libraries/mcp-debug-logging-lib.groovy), served as hub_report_issue:
 * the report it builds, and its privacy filter _bugReportScrubSecrets.
 */
class ToolGenerateBugReportSpec extends ToolSpecBase {

    @Shared private TestLocation sharedLocation = new TestLocation()

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def setup() {
        // Retained-error reporting is an opt-in advanced setting; these specs cover it switched on.
        settingsMap.retainReportErrors = true
    }

    def cleanup() {
        sharedLocation.hub = null
    }

    // ---------- helpers ----------

    private void seedLogs(List entries) {
        seedDebugLogHistory([entries: entries, config: [logLevel: 'error', maxEntries: 100]])
    }

    private Map baseArgs(Map overrides = [:]) {
        return [
            title    : 'Trigger schema rejected my native rule',
            expected : 'Trigger was created',
            actual   : 'addTrigger errored',
        ] + overrides
    }

    private Map logEntry(Map fields) {
        Map details = (fields.details ?: [:]) + (fields.nativeAppId ? [appId: fields.nativeAppId] : [:])
        Map entry = [
            timestamp: fields.timestamp ?: 1_700_000_000_000L,
            level    : fields.level ?: 'error',
            component: fields.component ?: 'server',
            message  : fields.message ?: 'boom',
            details  : details,
        ]
        if (fields.ruleId) entry.ruleId = fields.ruleId
        return entry
    }


    /**
     * One identity as {@code mcpClientIdentity()} derives it from the request in hand. The
     * wrapper verdict comes from production so this fixture cannot drift from the bridge list.
     */
    private Map clientRecord(Map overrides = [:]) {
        Map record = [
            name                     : 'claude-ai',
            version                  : '1.4.2',
            title                    : 'Claude',
            protocolVersion          : '2025-11-25',
            requestedProtocolVersion : '2025-11-25',
            era                      : 'legacy',
            source                   : 'cloud',
        ] + overrides
        if (!record.containsKey('wrapper')) {
            record.wrapper = script._mcpClientIsWrapper(record.name as String, record.version as String)
        }
        return record
    }

    /** Nothing is stored, so the caller's identity is stubbed at the seam the tool reads. */
    private void seedClient(Map record) {
        script.metaClass.mcpClientIdentity = { boolean forReport = false -> [client: record] }
    }

    private void seedClientReadFailure(String error) {
        script.metaClass.mcpClientIdentity = { boolean forReport = false -> [client: null, error: error] }
    }

    def "retained errors survive missing native history and supply explicit tool context"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'retained failure access_token=private-token', null,
            [details: [tool: 'hub_set_rule']])
        (scriptStaticField('DEBUG_LOG_BUFFERS') as Map).clear()
        script.metaClass.getDebugLogReadResult = { Map args ->
            [entries: null, error: 'native history unavailable', retryable: true]
        }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.success
        result.failingTool == 'hub_set_rule'
        result.failingToolSource == 'retained_error'
        result.report.contains('**Failing tool:** hub_set_rule (inferred from the newest retained error')
        result.logs.retainedErrorCount == 1
        result.logs.relevantCount == null
        result.report.contains('retained failure access_token=<redacted>')
        !result.report.contains('private-token')
        result.report.indexOf('Retained Server Errors') < result.report.indexOf('Recent Error/Warning Logs')
        result.submitUrl.contains('failing_tool=hub_set_rule')
    }

    def "retained errors can produce a report while native history is loading"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'retained loading evidence')
        script.metaClass.getDebugLogReadResult = { Map args -> [status: 'in_progress'] }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.success
        result.logs.retainedErrorCount == 1
        result.logs.error.contains('still loading')
        result.report.contains('still loading when this report was generated')
        !result.report.contains('MCP log history unavailable')
        result.report.contains('retained loading evidence')
        !result.containsKey('failingTool')
    }

    def "loading native history with nothing retained still hands back the continuation"() {
        given:
        seedLogs([])
        script.metaClass.getDebugLogReadResult = { Map args -> [status: 'in_progress', requestState: [id: 'r1']] }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.status == 'in_progress'
        result.tool == 'hub_report_issue'
        result.requestState == [id: 'r1']
    }

    def "an unscoped report keeps every retained error and the full recent-log window"() {
        given: 'a tool-less error, a tool error, and native history with both'
        script.mcpLog('error', 'hub-admin', 'backup manifest write failed')
        script.mcpLog('error', 'server', 'Tool hub_set_rule returned a failure result', null,
            [details: [tool: 'hub_set_rule']])
        seedLogs([logEntry(timestamp: 1_700_000_000_000L, message: 'older unrelated warning', level: 'warn'),
                  logEntry(timestamp: 1_700_000_050_000L, message: 'Tool hub_set_rule returned a failure result',
                           details: [tool: 'hub_set_rule'])])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the inferred tool labels the report without narrowing it'
        result.failingTool == 'hub_set_rule'
        result.failingToolSource == 'retained_error'
        result.suggestedTitle.startsWith('[bug] hub_set_rule:')
        result.logs.retainedErrorCount == 2
        result.logs.scoped == false
        result.logs.relevantCount == 2
        result.report.contains('backup manifest write failed')
        result.report.contains('older unrelated warning')
    }

    @Unroll
    def "no failing tool is inferred #label"() {
        given:
        seedLogs([])
        if (retained) script.mcpLog('error', 'server', 'retained tool failure', null, [details: [tool: retained]])
        if (ageMs) atomicStateMap.reportErrors = atomicStateMap.reportErrors.collect { it + [timestamp: it.timestamp - ageMs] }
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        def result = script.toolGenerateBugReport(baseArgs(extra))

        then:
        !result.containsKey('failingTool')
        !result.containsKey('failingToolSource')
        !result.suggestedTitle.contains(':')

        where:
        label                                        | retained            | ageMs      | extra
        'from the report tool\'s own validation error' | 'hub_report_issue'  | 0L         | [:]
        'from an error older than the log window'      | 'hub_set_rule'      | 121_000L   | [:]
        'on an enhancement request'                    | 'hub_set_rule'      | 0L         | [issueType: 'enhancement']
        'on an agent-behavior report'                  | 'hub_set_rule'      | 0L         | [issueType: 'agent_behavior']
    }

    def "the newest retained tool error wins the inferred label"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'older', null, [details: [tool: 'hub_update_app']])
        script.mcpLog('error', 'server', 'newer', null, [details: [tool: 'hub_set_rule']])
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.failingTool == 'hub_set_rule'
        result.logs.retainedErrorCount == 2
    }

    def "two scope keys keep a retained error that matches either one"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'tool failure without an app', null, [details: [tool: 'hub_set_rule']])
        script.mcpLog('error', 'server', 'app failure under another tool', null, [details: [tool: 'hub_update_app', appId: '123']])
        script.mcpLog('error', 'server', 'unrelated', null, [details: [tool: 'hub_get_logs', appId: '456']])
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'hub_set_rule', nativeAppId: '123']))

        then:
        result.logs.retainedErrorCount == 2
        result.report.contains('tool failure without an app')
        result.report.contains('app failure under another tool')
        !result.report.contains('unrelated')
    }

    @Unroll
    def "a dispatch-level tool error is retained with the failing call's app id (#label)"() {
        given: 'a native-rule write that throws, dispatched through handleToolsCall'
        seedLogs([])
        settingsMap.enableWrite = true
        settingsMap.useGateways = true
        script.metaClass.executeTool = { String name, Map args, boolean bpsChecked = false -> throw new IllegalArgumentException('bad trigger') }
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        script.handleToolsCall([id: 1, params: [name: toolName, arguments: arguments]])
        def result = script.toolGenerateBugReport(baseArgs([nativeAppId: '777']))

        then:
        result.logs.retainedErrorCount == 1

        where:
        label            | toolName                   | arguments
        'flat call'      | 'hub_set_rule'             | [ruleId: 777, operation: 'update', confirm: true, args: [changes: [[part: 'trigger', value: [:]]]]]
        'gateway call'   | 'hub_manage_rule_machine'  | [tool: 'hub_set_rule', args: [ruleId: 777, operation: 'update', confirm: true, args: [changes: [[part: 'trigger', value: [:]]]]]]
    }

    @Unroll
    def "retained errors honor explicit caller scope #scope"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'matching retained failure', '42',
            [details: [tool: 'hub_set_rule', appId: '123']])
        script.mcpLog('error', 'server', 'unrelated retained failure', '99',
            [details: [tool: 'hub_update_app', appId: '456']])
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        def result = script.toolGenerateBugReport(baseArgs(scope))

        then:
        result.failingTool == 'hub_set_rule'
        result.logs.retainedErrorCount == 1
        result.report.contains('matching retained failure')
        !result.report.contains('unrelated retained failure')

        where:
        scope << [[failingTool: 'hub_set_rule'], [ruleId: '42'], [nativeAppId: '123']]
    }

    def "unmatched explicit scope cannot borrow an unrelated retained tool"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'unrelated failure', null, [details: [tool: 'hub_update_app', appId: '456']])
        script.metaClass.getDebugLogReadResult = { Map args -> [entries: []] }

        when:
        def result = script.toolGenerateBugReport(baseArgs([nativeAppId: '123']))

        then:
        !result.containsKey('failingTool')
        result.logs.retainedErrorCount == 0
        !result.report.contains('unrelated failure')
    }

    @Unroll
    def "retained raw evidence is withheld with #privacy"() {
        given:
        seedLogs([])
        script.mcpLog('error', 'server', 'retained private evidence', null, [details: [tool: 'hub_set_rule']])

        when:
        def result = script.toolGenerateBugReport(baseArgs(privacy))

        then:
        result.logs.retainedErrorCount == 1
        result.report.contains('Retained Server Errors')
        !result.report.contains('retained private evidence')
        result.report.contains('omitted')

        where:
        privacy << [[privacyMode: 'public'], [includeRawLogs: false]]
    }

    // ---------- default invocation ----------

    def "default invocation returns success with split env counts and a [bug] title"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub(hardwareID: '000D')
        hubGet.register('/hub/details/json') { params -> '{"hardwareVersion":"C-8 Pro"}' }
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.success == true
        result.issueType == 'bug'
        result.privacyMode == 'private'
        result.suggestedTitle.startsWith('[bug] ')
        result.submitUrl.contains('?template=bug_report.yml')
        result.submitUrl.contains('&title=')
        result.report.contains('## Environment')
        result.report.contains('**Hub model:** C-8 Pro')
        result.report.contains('**Rules in legacy custom rule engine:** 0')
        result.report.contains('**Native Rule Machine rules:** 0')
        result.report.contains('**Devices exposed to MCP:** 0')
        result.logs.scoped == false
        result.logs.relevantCount == 0
        result.logs.otherRecentLogCount == 0
        result.logs.hint == null
    }

    def "env summary reports gateway tool-mode by default (useGateways unset)"() {
        given: 'a genuinely-unset useGateways (the flat CI matrix presets it false in setup)'
        settingsMap.remove('useGateways')
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('**Tool mode:** gateway')
        !result.report.contains('outputSchemas advertised')
    }

    def "env summary reports flat tool-mode when useGateways=false"() {
        given:
        sharedLocation.hub = new TestHub()
        settingsMap.useGateways = false
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('**Tool mode:** flat')
    }

    def "_stripLibraryMarkers removes HPM include-library line markers that a multi-line string literal captures"() {
        expect:
        script._stripLibraryMarkers(input) == expected

        where:
        input                                                                      | expected
        'foo // library marker mcp.McpDebugLoggingLib, line 417'                    | 'foo'
        '# Bug Report: x // library marker mcp.McpDebugLoggingLib, line 419\nnext'  | '# Bug Report: x\nnext'
        'no markers here'                                                           | 'no markers here'
        null                                                                       | null
    }

    def "generated report never contains a leaked library marker"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs(ruleId: '99'))

        then:
        !result.report.contains('library marker')
    }

    def "env summary uses 'Rules in legacy custom rule engine' (not 'Custom MCP rules') so users don't read it as 'MCP can't see my RM rules'"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the label clarifies this is the legacy custom rule engine, not the full MCP-visible rule set'
        result.report.contains('**Rules in legacy custom rule engine:**')
        !result.report.contains('**Custom MCP rules:**')
    }

    def "env summary shows non-zero customMcpRuleCount when child apps are present"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        childAppsList << new TestChildApp(id: 1L, label: 'Rule A')
        childAppsList << new TestChildApp(id: 2L, label: 'Rule B')
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('**Rules in legacy custom rule engine:** 2')
    }

    def "the report says nothing about the legacy rule engine while both its toggles are off"() {
        given:
        sharedLocation.hub = new TestHub()
        childAppsList << new TestChildApp(id: 1L, label: 'Rule A')
        settingsMap.enableWrite = false
        settingsMap.disabled_tools = ['hub_get_custom_rule', 'hub_call_gc']
        seedLogs([])

        when:
        def report = script.toolGenerateBugReport(baseArgs()).report

        then:
        !['custom rule', 'custom_rule', 'captured', 'Loop guard'].any { report.toLowerCase().contains(it.toLowerCase()) }
        report.contains('- **Disabled tools:** hub_call_gc')
        report.contains('**Native Rule Machine')
    }

    // ---------- native RM status (F1/F4 — installed vs not, count distinction) ----------

    def "env summary renders 'Native Rule Machine: not installed' when RMUtils throws the class-missing absence pattern"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def rmMock = new RMUtilsMock(
            throwOnGetRuleList5: new NoClassDefFoundError('hubitat.helper.RMUtils'),
        )
        rmMock.install()

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('**Native Rule Machine:** not installed')
        !result.report.contains('**Native Rule Machine rules:** 0')

        cleanup:
        rmMock.uninstall()
    }

    def "env summary renders 'Native Rule Machine rules: N' when RMUtils returns N rules"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def rmMock = new RMUtilsMock(
            stubRuleList5: [[101: 'A'], ['102': 'B'], [103: 'C']],
        )
        rmMock.install()

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('**Native Rule Machine rules:** 3')
        !result.report.contains('not installed')

        cleanup:
        rmMock.uninstall()
    }

    def "env summary marks a failure when RMUtils throws a non-absence error"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def rmMock = new RMUtilsMock(
            throwOnGetRuleList5: new RuntimeException('RMUtils internal error'),
        )
        rmMock.install()

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'Rule Machine reads as installed, with the count flagged as inaccurate'
        result.report.contains('**Native Rule Machine rules:** 0')
        result.report.contains('RMUtils failure')
        !result.report.contains('not installed')

        cleanup:
        rmMock.uninstall()
    }

    // ---------- issueType routing ----------

    def "issueType=enhancement uses [feature] prefix and enhancement.yml template"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'enhancement']))

        then:
        result.issueType == 'enhancement'
        result.suggestedTitle.startsWith('[feature] ')
        result.submitUrl.contains('?template=enhancement.yml')
    }

    def "issueType=agent_behavior uses [agent-behavior] prefix and agent_behavior.yml template"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'agent_behavior']))

        then:
        result.issueType == 'agent_behavior'
        result.suggestedTitle.startsWith('[agent-behavior] ')
        result.submitUrl.contains('?template=agent_behavior.yml')
    }

    @Unroll
    def "issueType '#raw' normalizes to '#expected' (template=#template)"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: raw]))

        then:
        result.issueType == expected
        result.submitUrl.contains("?template=${template}")

        where:
        raw                 || expected         | template
        'feature'           || 'enhancement'    | 'enhancement.yml'
        'feat'              || 'enhancement'    | 'enhancement.yml'
        'feature_request'   || 'enhancement'    | 'enhancement.yml'
        'agent-behavior'    || 'agent_behavior' | 'agent_behavior.yml'
        'tool_description'  || 'agent_behavior' | 'agent_behavior.yml'
        'BUG'               || 'bug'            | 'bug_report.yml'
        null                || 'bug'            | 'bug_report.yml'
    }

    @Unroll
    def "a bad #arg is refused before anything is gathered: #value"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        boolean gathered = false
        script.metaClass.getDebugLogReadResult = { Map a -> gathered = true; [entries: []] }

        when:
        script.toolGenerateBugReport(baseArgs([(arg): value]))

        then: 'the message names the argument and what it takes'
        def e = thrown(IllegalArgumentException)
        e.message.startsWith("${arg} must be")
        e.message.contains(valid)
        !gathered

        where:
        arg                          | value     | valid
        // A misspelt mode once fell back to private, which includes the raw logs.
        'privacyMode'                | 'publik'  | "'private' or 'public'"
        'privacyMode'                | ''        | "'private' or 'public'"
        'issueType'                  | 'bogus'   | 'bug, enhancement or agent_behavior'
        'issueType'                  | 'garbage' | 'bug, enhancement or agent_behavior'
        'issueType'                  | ''        | 'bug, enhancement or agent_behavior'
        'includeRawLogs'             | 'false'   | "the JSON boolean true or false."
        'includeRawLogs'             | 'yes'     | "the JSON boolean true or false."
        'includeRawLogs'             | 0         | "the JSON boolean true or false."
        'includeUnrelatedRecentLogs' | 'true'    | "the JSON boolean true or false."
        'logWindowSeconds'           | 'abc'     | 'whole number of seconds, 0 or more'
        'logWindowSeconds'           | '30'      | 'whole number of seconds, 0 or more'
        'logWindowSeconds'           | -5        | 'whole number of seconds, 0 or more'
        'logWindowSeconds'           | 30.5      | 'whole number of seconds, 0 or more'
        'logWindowSeconds'           | 30.0      | 'whole number of seconds, 0 or more'
        'logWindowSeconds'           | 2147483648L | 'whole number of seconds, 0 or more'
    }

    @Unroll
    def "a refusal does not repeat the bad #arg value"() {
        given: 'the dispatcher writes a refusal to the hub log, and a bare password has no label to scrub by'
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        script.toolGenerateBugReport(baseArgs([(arg): 'hunter2']))

        then:
        def e = thrown(IllegalArgumentException)
        !e.message.contains('hunter2')

        where:
        arg << ['privacyMode', 'issueType', 'includeRawLogs', 'includeUnrelatedRecentLogs', 'logWindowSeconds']
    }

    @Unroll
    def "a valid #arg is accepted: #value"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([(arg): value]))

        then:
        result.success

        where:
        arg                          | value
        'privacyMode'                | 'PUBLIC'
        'privacyMode'                | 'Private'
        'includeRawLogs'             | false
        'includeUnrelatedRecentLogs' | true
        'logWindowSeconds'           | 30
        'logWindowSeconds'           | 86400L
        'logWindowSeconds'           | 1
        'logWindowSeconds'           | 0
        'logWindowSeconds'           | Integer.MAX_VALUE
        'privacyMode'                | ' public '
        'issueType'                  | ' bug '
    }

    def "privacyMode in any case selects the matching mode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        expect:
        script.toolGenerateBugReport(baseArgs([privacyMode: 'PUBLIC'])).privacyMode == 'public'
        script.toolGenerateBugReport(baseArgs([privacyMode: null])).privacyMode == 'private'
        script.toolGenerateBugReport(baseArgs([privacyMode: ' public'])).privacyMode == 'public'
    }

    // ---------- URL encoding ----------

    def "submitUrl URL-encodes the suggested title (no raw spaces or ampersands)"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([title: 'spaces & ampersands need encoding']))

        then:
        result.submitUrl.contains('&title=')
        // The title is one query value among several now, so isolate it before checking the encoding.
        def titleQuery = result.submitUrl.substring(result.submitUrl.indexOf('&title=') + '&title='.length()).split('&')[0]
        !titleQuery.contains(' ')
        titleQuery.contains('%26')
    }

    def "submitUrl prefills the issue-form field ids and the diag-prefilled label"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord())

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            failingTool : 'hub manage rules',
            llmClient   : 'Claude Code 2.1',
        ]))

        then: 'the template label rides along, because a labels= query replaces the form default'
        result.submitUrl.contains('&labels=diag-prefilled,bug&')
        result.submitUrl.contains('&mcp_version=')
        result.submitUrl.contains('&hub_firmware=')
        result.submitUrl.contains('&mcp_client=')
        result.submitUrl.contains('&failing_tool=hub+manage+rules')
        !result.submitUrl.contains(' ')
    }

    def "submitUrl omits failing_tool when no failing tool was supplied"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.submitUrl.contains('&labels=diag-prefilled,bug&')
        !result.submitUrl.contains('failing_tool=')
    }

    def "agent-supplied fields are scrubbed where they are rendered and still scope the logs raw"() {
        given:
        sharedLocation.hub = new TestHub()
        String tool = 'hub_set_rule token=fakeTool9x1'
        seedLogs([
            logEntry(level: 'error', details: [tool: tool], nativeAppId: 'clientSecret=fakeApp99', message: 'the_real_failure'),
            logEntry(level: 'error', details: [tool: 'other_tool'], message: 'unrelated_failure'),
        ])
        seedClientReadFailure('boom')

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            failingTool : tool,
            nativeAppId : 'clientSecret=fakeApp99',
            llmClient   : 'Claude password=fakeClient77',
            llmModel    : 'opus token=fakeModel88',
        ]))
        String url = URLDecoder.decode(result.submitUrl as String, 'UTF-8')

        then: 'the raw values still pick out the matching log line'
        result.report.contains('the_real_failure')
        !result.report.contains('unrelated_failure')

        and: 'the tag keeps its bracket and colon around the scrubbed tool name'
        result.report.contains('[tool=hub_set_rule token=<redacted>]: the_real_failure')

        and: 'no rendered copy carries the credential'
        [result.report, result.suggestedTitle, url, result.failingTool, result.missingContext.toString()].every { !it.contains('fake') }
        result.failingTool == 'hub_set_rule token=<redacted>'
        result.missingContext.find { it.field == 'llmClient' }.ask.contains("'Claude password=<redacted>'")
    }

    @Unroll
    def "an agent-supplied field is scrubbed before it is flattened and cut: #field"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([(field): value]))
        String url = URLDecoder.decode(result.submitUrl as String, 'UTF-8')

        then:
        [result.report, result.suggestedTitle, url, result.failingTool, result.missingContext.toString()].every { !it?.contains(secret) }

        and: 'the field is still rendered, not dropped'
        [result.report, url].any { it.contains(value.take(8)) }

        where:
        field         | value                                                      | secret
        // Flattening turned the backtick into a space, and token= then a space is not a value.
        'llmClient'   | 'Claude token=`fakeTick63`'                                | 'fakeTick63'
        'llmModel'    | 'opus token=`fakeTick64`'                                  | 'fakeTick64'
        'failingTool' | 'hub_set_rule token=`fakeTick65`'                          | 'fakeTick65'
        'nativeAppId' | '12 token=`fakeTick66`'                                    | 'fakeTick66'
        // Cutting before the scrub left a head shorter than the colon rule's 16 characters.
        'llmClient'   | ('c' * 92) + ' clientSecret: fakeCut67aB3dE6gH9jK2mN5'    | 'fakeCut67'
        // Flattening joins a value on the next line to its key, so the result is scrubbed again.
        'llmClient'   | 'Claude password:\nfakeNext73x'                           | 'fakeNext73x'
        'llmModel'    | 'opus X-Client-Secret:\r\nabc123fakeNext74'               | 'fakeNext74'
        'failingTool' | 'hub_set_rule Authorization:\nBearer fakeNext75'          | 'fakeNext75'
        // A bare scheme word is not the value, so the credential on the next line is still caught.
        'llmModel'    | 'opus X-Client-Secret: Bearer\nfakeNext88'               | 'fakeNext88'
        'failingTool' | 'hub_set_rule X-Api-Key: Basic\r\nfakeNext89'            | 'fakeNext89'
        // A next-line value near the cut: the cut comes after the last scrub, not before it.
        'llmClient'   | ('c' * 92) + ' clientSecret:\nfakeNxCut79aB3dE6gH9jK2mN5' | 'fakeNxCut79'
        'llmModel'    | ('m' * 107) + ' password:\nfakeP80xyz'                  | 'fakeP'
    }

    def "an agent-supplied field scrubbed twice keeps its scheme word"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'X-API-Key: Bearer fakeBr90']))

        then:
        result.failingTool == 'X-API-Key: Bearer <redacted>'
    }

    def "an agent-supplied field longer than 1000 characters is replaced whole"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        // A cut would end this quoted value early, and the unclosed-quote rule then redacts only
        // its first word.
        String quoted = 'hub_set_rule password="fakeQ93 fakeQ94' + ('q' * 1000) + '"'
        String big = 'f' * 1_000_000

        when:
        long started = System.currentTimeMillis()
        def result = script.toolGenerateBugReport(baseArgs([
            nativeAppId: '12 token=fakeBig86 ' + big, failingTool: quoted,
            llmModel: ('m' * 983) + ' token=fakeAt1000']))
        long elapsed = System.currentTimeMillis() - started
        String url = URLDecoder.decode(result.submitUrl as String, 'UTF-8')

        then: 'over 1000 characters, the value is replaced in every place it renders'
        result.failingTool == "<${quoted.length()} characters omitted>"
        result.report.contains("<${'12 token=fakeBig86 '.length() + big.length()} characters omitted>")
        url.contains("<${quoted.length()} characters omitted>")
        [result.report, result.suggestedTitle, url, result.failingTool].every {
            !it.contains('fakeBig86') && !it.contains('fakeQ9') }

        and: 'at exactly 1000 characters it is still shown, not replaced'
        result.report.contains('m' * 100)

        and: 'two 1 MB fields cost about what two short ones do'
        elapsed < 5000
    }

    def "the report reads the client identity in its scrubbing mode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        List modes = []
        script.metaClass.mcpClientIdentity = { boolean forReport = false -> modes << forReport; [client: clientRecord()] }

        when:
        script.toolGenerateBugReport(baseArgs())

        then: 'a plain read flattens before any scrub, which a backtick in the name gets through'
        modes == [true]
    }

    @Unroll
    def "scrubbing twice changes nothing: #payload"() {
        expect: 'a field is scrubbed before and after flattening, so a placeholder must survive a second pass'
        String once = script._bugReportScrubSecrets(payload)
        script._bugReportScrubSecrets(once) == once

        where:
        payload << [
            'token=abc123', 'password: hunter22', 'clientSecret: fakeAbcdef1234567890', 'X-Client-Secret: abc123)def',
            'Authorization: Bearer abc', 'Cookie: a=b; c=d', 'password="abc next', '{\\"clientSecret\\":\\"ab\\"}',
            'secret: \'abc\'', 'clientSecret: true,YWJjZGVmZ2hpamtsbW5vcA==', 'api_key=<redacted>x',
            'password = hunter2', 'https://u:p4ss@h/x', 'pin: 1234', '"pinCode":"1234"', 'token=abc1,deviceId=5',
            'lockCodes: {"1":{"code":"1234"}}', '"lockCodes":"{\\"1\\":{}}"', 'https://:p4ss@h',
            '{"name":"lockCodes","dataType":"JSON_OBJECT","value":"{\\"1\\":{\\"code\\":\\"1234\\"}}"}',
            'lockCodes=[1234, 5678] next', 'rtsp://admin:P@ss/w0rd@cam/x', 'rtsp://admin:abc#123@192.0.2.5/s',
            '"userPin":"1234"', 'alarmCode=1234', 'master_pin: 4321', '{"name":"userCode","value":"5521"}',
            '{"command":"setCode","parameters":[1,"4821","Guest"]}', 'setCode(1, 4821, Guest)',
            '{"parameters":["2","4823","Bob"],"command":"setCode"}',
            'lockCodes: {"1":{"name":"}}","code":"1234"}} tail', '{"value":"1358",\n "name":"pin"}',
            '{"name":"pin","value":\n"1357"}', 'q=what?&password=P@ss#1&x=1', 'https://h/x?token=abc1#frag', '(token=abc1) next',
            '/x?key=status#details', '/x?token=abc1#key=a-b', 'setCode(1, "48, 21", "Guest")', 'setCode(1, "48,21',
            '{token=abc1}', '[password=abc1]', 'password=abc1. Next', 'password=<redacted>tail', '<a href=/x?token=abc1>go</a>',
        ]
    }

    def "a credential in the client's self-reported name is redacted"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: 'claude-ai token=fakeSelf55'))

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('token=<redacted>')
        !result.report.contains('fakeSelf55')
        !URLDecoder.decode(result.submitUrl as String, 'UTF-8').contains('fakeSelf55')
    }

    // ---------- title truncation ----------

    def "suggested title truncates to 140 chars with ellipsis when prefix+tool+title overflows"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def longTitle = 'x' * 200

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            title       : longTitle,
            failingTool : 'hub_manage_native_rules_and_apps',
        ]))

        then:
        result.suggestedTitle.length() == 140
        result.suggestedTitle.endsWith('...')
        result.suggestedTitle.startsWith('[bug] hub_manage_native_rules_and_apps:')
    }

    def "suggested title left untouched when under 140 chars"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([title: 'short title']))

        then:
        result.suggestedTitle == '[bug] short title'
        !result.suggestedTitle.endsWith('...')
    }

    @Unroll
    def "a line break in the title becomes one space everywhere it is used: #label"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([title: title]))
        String url = URLDecoder.decode(result.submitUrl as String, 'UTF-8')

        then:
        result.report.startsWith('# Bug Report: line one line two\n')
        result.suggestedTitle == '[bug] line one line two'
        url.contains('title=[bug] line one line two&')

        where:
        label  | title
        'LF'   | 'line one\nline two'
        'CRLF' | 'line one\r\nline two'
        'run'  | 'line one\r\n\n\rline two'
    }

    def "a title credential split across lines is still redacted once joined"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([title: 'login fails password:\nfakeTitle42x']))

        then:
        result.suggestedTitle == '[bug] login fails password: <redacted>'
        !result.report.contains('fakeTitle42x')
    }

    // ---------- log scoping ----------

    def "log scoping with failingTool keeps matching entries and exposes hint for omitted ones"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor - 500_000, level: 'error', details: [tool: 'other_tool'],                       message: 'unrelated_old_log'),
            logEntry(timestamp: anchor,           level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'],     message: 'the_real_failure'),
            logEntry(timestamp: anchor + 5_000,   level: 'warn',  details: [tool: 'hub_manage_native_rules_and_apps'],     message: 'followup_warn'),
            logEntry(timestamp: anchor + 10_000,  level: 'error', details: [tool: 'different_tool'],                   message: 'noise_after'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'hub_manage_native_rules_and_apps']))

        then:
        result.logs.scoped == true
        result.logs.relevantCount == 2
        result.logs.otherRecentLogCount == 2
        result.logs.hint != null
        result.logs.hint.contains('includeUnrelatedRecentLogs=true')
        result.report.contains('the_real_failure')
        result.report.contains('followup_warn')
        !result.report.contains('unrelated_old_log')
        !result.report.contains('noise_after')
    }

    def "log scoping anchored on ruleId keeps entries whose ruleId matches"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,         level: 'error', ruleId: '42',     message: 'rule_42_failure'),
            logEntry(timestamp: anchor + 1_000, level: 'warn',  ruleId: '42',     message: 'rule_42_warn'),
            logEntry(timestamp: anchor + 5_000, level: 'error', ruleId: '999',    message: 'unrelated_rule_999'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([ruleId: '42']))

        then:
        result.logs.scoped == true
        result.logs.relevantCount == 2
        result.report.contains('rule_42_failure')
        result.report.contains('rule_42_warn')
        !result.report.contains('unrelated_rule_999')
    }

    def "log scoping anchored on nativeAppId keeps entries whose details.appId matches"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,         level: 'error', nativeAppId: '1234', message: 'native_app_1234_failure'),
            logEntry(timestamp: anchor + 1_000, level: 'warn',  nativeAppId: '1234', message: 'native_app_1234_warn'),
            logEntry(timestamp: anchor + 5_000, level: 'error', nativeAppId: '5678', message: 'unrelated_app_5678'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([nativeAppId: '1234']))

        then:
        result.logs.scoped == true
        result.logs.relevantCount == 2
        result.report.contains('native_app_1234_failure')
        result.report.contains('native_app_1234_warn')
        !result.report.contains('unrelated_app_5678')
    }

    def "failingTool with no matching log entries falls through to unscoped (lastN) output"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,         level: 'error', details: [tool: 'tool_a'], message: 'unrelated_a'),
            logEntry(timestamp: anchor + 1_000, level: 'warn',  details: [tool: 'tool_b'], message: 'unrelated_b'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'tool_that_never_logged']))

        then: 'no anchor → unscoped path; both lastN entries returned, no hint'
        result.logs.scoped == false
        result.logs.relevantCount == 2
        result.logs.otherRecentLogCount == 0
        result.logs.hint == null
        result.report.contains('unrelated_a')
        result.report.contains('unrelated_b')
    }

    def "no failingTool / ruleId / nativeAppId means no scoping (all entries returned)"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,        level: 'error', details: [tool: 'tool_a'], message: 'aaa'),
            logEntry(timestamp: anchor + 1000, level: 'warn',  details: [tool: 'tool_b'], message: 'bbb'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.logs.scoped == false
        result.logs.otherRecentLogCount == 0
        result.logs.hint == null
        result.report.contains('aaa')
        result.report.contains('bbb')
    }

    def "empty log buffer with scoping requested returns scoped=false, no crash"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'hub_manage_native_rules_and_apps']))

        then: 'anchor is null (empty buffer), so fallback path is the unscoped lastN (which is also empty)'
        result.success == true
        result.logs.scoped == false
        result.logs.relevantCount == 0
        result.logs.otherRecentLogCount == 0
        result.logs.hint == null
    }

    def "includeUnrelatedRecentLogs=true folds the omitted entries into the report and drops the hint"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,         level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'], message: 'real_failure'),
            logEntry(timestamp: anchor + 5_000, level: 'error', details: [tool: 'different_tool'],               message: 'noise_after_real'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            failingTool                : 'hub_manage_native_rules_and_apps',
            includeUnrelatedRecentLogs : true,
        ]))

        then:
        result.report.contains('real_failure')
        result.report.contains('noise_after_real')
        result.logs.hint == null
    }

    def "logWindowSeconds window boundary — entries at the edge are in, just past are out"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        // The most-recent matching entry becomes the anchor (resolveAnchor returns the first
        // hit from the reversed list). With anchor = the latest entry, the window extends
        // backwards ±logWindowSeconds. windowStart = anchor - 30s, windowEnd = anchor + 30s.
        seedLogs([
            logEntry(timestamp: anchor - 30_001, level: 'warn',  details: [tool: 'X'], message: 'just_before'),  // out of window
            logEntry(timestamp: anchor - 30_000, level: 'warn',  details: [tool: 'X'], message: 'edge_in'),       // exactly at window start
            logEntry(timestamp: anchor,           level: 'error', details: [tool: 'X'], message: 'anchor_entry'), // anchor itself
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'X', logWindowSeconds: 30]))

        then:
        result.logs.scoped == true
        result.logs.relevantCount == 2
        result.report.contains('anchor_entry')
        result.report.contains('edge_in')
        !result.report.contains('just_before')
    }

    def "logWindowSeconds 0 keeps only the entries at the anchor's own timestamp"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor - 1, level: 'warn',  details: [tool: 'X'], message: 'just_before'),
            logEntry(timestamp: anchor,     level: 'error', details: [tool: 'X'], message: 'anchor_entry'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'X', logWindowSeconds: 0]))

        then:
        result.logs.relevantCount == 1
        result.report.contains('anchor_entry')
        !result.report.contains('just_before')
    }

    def "hint singular grammar fires when exactly one unrelated entry is omitted"() {
        given:
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor,         level: 'error', details: [tool: 'X'], message: 'matched'),
            logEntry(timestamp: anchor + 1_000, level: 'error', details: [tool: 'Y'], message: 'unrelated_single'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'X']))

        then:
        result.logs.otherRecentLogCount == 1
        result.logs.hint.endsWith('entry.')
        !result.logs.hint.endsWith('entries.')
    }

    // ---------- ruleId rule-info section ----------

    def "ruleId pointing at a real custom MCP rule renders the related-rule section"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def child = new TestChildApp(id: 42L, label: 'My Test Rule')
        child.ruleData = [
            name: 'My Test Rule', enabled: true,
            triggers: [[type: 'time']], conditions: [], actions: [[type: 'on']],
            lastTriggered: 1_700_000_000_000L, executionCount: 7,
        ]
        childAppsList << child

        when:
        def result = script.toolGenerateBugReport(baseArgs([ruleId: '42']))

        then:
        result.report.contains('## Related Custom MCP Rule')
        result.report.contains('**Rule ID:** 42')
        result.report.contains('**Rule Name:** My Test Rule')
        result.report.contains('**Enabled:** true')
        result.report.contains('**Triggers:** 1')
        result.report.contains('**Actions:** 1')
        result.report.contains('**Execution Count:** 7')
        !result.report.contains('**Last Triggered:** Never')
    }

    def "ruleId with no matching child app is named in a lookup-failed section"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([ruleId: '999']))

        then:
        !result.report.contains('## Related Custom MCP Rule')
        result.report.contains('## Related Rule (lookup failed)')
        result.report.contains('**Rule ID:** 999')
        result.report.contains('no custom MCP rule has this id')
        result.success == true
    }

    def "ruleId matching a child whose getRuleData throws renders a 'lookup failed' section instead of nulls"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def child = new TestChildApp(id: 77L, label: 'Native-RM-style child')
        child.metaClass.getRuleData = { throw new MissingMethodException('getRuleData', child.getClass(), [] as Object[]) }
        childAppsList << child

        when:
        def result = script.toolGenerateBugReport(baseArgs([ruleId: '77']))

        then:
        result.report.contains('## Related Rule (lookup failed)')
        result.report.contains('**Rule ID:** 77')
        result.report.contains('**Lookup error:**')
        result.report.contains('pass it as `nativeAppId` instead')
        !result.report.contains('**Rule Name:** Unknown')
    }

    // ---------- privacy / public-safe mode ----------

    def "privacyMode=public suppresses raw log text, placeholders hub name, and instructs LLM + user"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([
            logEntry(timestamp: 1_700_000_000_000L, level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'], message: 'secret_message_in_log'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            failingTool : 'hub_manage_native_rules_and_apps',
            privacyMode : 'public',
        ]))

        then:
        result.privacyMode == 'public'
        result.report.contains('<hub-name>')
        result.report.contains('<time-zone>')
        !result.report.contains('secret_message_in_log')
        result.report.contains('public mode')
        result.instructions.toLowerCase().contains('if you are an llm')
        result.instructions.toLowerCase().contains('review')
    }

    def "public mode withholds the raw log text and both pasted sections even with includeRawLogs=true"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([
            logEntry(timestamp: 1_700_000_000_000L, level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'], message: 'secret_message_in_log'),
        ])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            failingTool       : 'hub_manage_native_rules_and_apps',
            privacyMode       : 'public',
            includeRawLogs    : true,
            verbatimToolCalls : 'call A\ncall B',
            clientLogs        : 'a single log line',
        ]))

        then: 'public mode is a hard withhold -- includeRawLogs cannot opt the content back in'
        result.report.contains('<hub-name>')
        !result.report.contains('secret_message_in_log')
        result.report.contains('raw text omitted in public mode')
        result.report.contains('## Verbatim Tool Calls\n_2 line(s) omitted in public mode')
        result.report.contains('## Client-Side Logs\n_1 line(s) omitted in public mode')
        !result.report.contains('call A')
        !result.report.contains('a single log line')
        !result.report.contains('includeRawLogs=true')
    }


    // ---------- client identity + connection ----------

    def "environment renders the client self-report and protocol version from the recorded identity"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord())

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Client (MCP self-report):** claude-ai 1.4.2 (Claude)')
        result.report.contains('- **Protocol version:** 2025-11-25 (legacy)')
    }

    def "environment omits the parenthesised title when the client reported none"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(title: null, version: '3.0', name: 'cursor', era: 'modern', protocolVersion: '2026-07-28'))

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Client (MCP self-report):** cursor 3.0')
        !result.report.contains('cursor 3.0 (')
        result.report.contains('- **Protocol version:** 2026-07-28 (modern)')
    }

    def "environment falls back to a not-reported marker when no identity was recorded"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Client (MCP self-report):** not reported on this request')
        result.report.contains('- **Protocol version:** not reported by client')
    }

    def "environment reports a local connection by default"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Connection:** local')
    }

    def "environment reports a cloud connection when the request arrived over the relay"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        script.metaClass._isCloudRequest = { -> true }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Connection:** cloud')
    }

    // ---------- MCP Server Settings section ----------

    def "the automatic reset line says it is inactive while Write tools are off"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.enableWrite = false

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Reset app runtime statistics automatically:** true (default) (inactive: Write tools are off)')
    }

    def "settings section renders configured values and marks unset ones as default"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.enableDeveloperMode = true
        settingsMap.relayBudgetMs = 9000
        settingsMap.bypassDeviceAllowlist = true

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('## MCP Server Settings')
        result.report.contains('- **Developer mode:** true')
        result.report.contains('- **Bypass device allowlist:** true')
        result.report.contains('- **Cloud-relay budget (ms):** 9000')

        and: 'unset settings show their shipped default'
        result.report.contains('- **Read tools:** true (default)')
        result.report.contains('- **Max concurrent writes:** 2 (default)')
        result.report.contains('- **LAN budget (ms):** 0 (default)')
        result.report.contains('- **Reset app runtime statistics automatically:** true (default)')
        result.report.contains('- **Loop guard max executions:** 30 (default)')
        result.report.contains('- **Loop guard window (sec):** 60 (default)')
        result.report.contains('- **Max captured states:** 20 (default)')
        result.report.contains('- **Disabled tools:** none (default)')
        result.report.contains('- **Disabled gateways:** none (default)')
    }

    def "the settings name access, the tool-name digit and how many apps are protected, not which"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.enableCloudAccess = false
        settingsMap.enableHubToolNumber = true
        settingsMap.hubToolNumber = '3'
        atomicStateMap.protectedAppsPolicy = [ids: ['901', '902']]
        settingsMap.protectedAppIds = ['901', '902']

        when:
        def report = script.toolGenerateBugReport(baseArgs()).report

        then:
        report.contains('- **Local access:** true (default)')
        report.contains('- **Cloud access:** false')
        report.contains('- **Tool-name digit:** 3')
        report.contains('- **Protected apps:** 2')
        report.contains('- **Client token limits:** none (main token)')
        !report.contains('901')
    }

    @Unroll
    def "a client token's own limits are listed, its name only in private mode: #privacyMode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        script.callerClient = [id: '1', label: 'Kitchen tablet']
        settingsMap['clientTools_1'] = ['hub_list_modes', 'hub_report_issue']
        settingsMap["client${off[0]}_1".toString()] = false
        settingsMap["client${off[1]}_1".toString()] = false

        when:
        def report = script.toolGenerateBugReport(baseArgs([privacyMode: privacyMode])).report

        then:
        report.contains("- **Client token limits:** ${limits}")
        report.contains('Kitchen tablet') == named

        cleanup:
        script.callerClient = null

        where:
        privacyMode | off                | named | limits
        'private'   | ['Write', 'Cloud'] | true  | 'read on, write off, local on, cloud off'
        'public'    | ['Read', 'Cloud']  | false | 'read off, write on, local on, cloud off'
    }

    def "the hub state is one line, and a reading that fails costs only itself"() {
        given:
        sharedLocation.hub = new TestHub(uptime: 183720L)
        seedLogs([])
        hubGet.register('/hub/advanced/freeOSMemory') { p -> memory.call() }
        hubGet.register('/hub/advanced/databaseSize') { p -> '25' }
        hubGet.register('/hub2/hubData') { p -> '{"safeMode":true}' }

        expect:
        script.toolGenerateBugReport(baseArgs()).report.contains(line)

        where:
        memory                              | line
        ({ -> '456232\n' })                 | '- **Hub state:** uptime 2d 3h 2m, free memory 456232 KB, database 25 MB, safe mode on, app setup '
        ({ -> throw new IOException('x') }) | '- **Hub state:** uptime 2d 3h 2m, free memory unavailable, database 25 MB, safe mode on, app setup'
        ({ -> '' })                         | 'free memory unavailable, database 25 MB'
        ({ -> '<html>login</html>' })       | 'free memory unavailable, database 25 MB'
    }

    @Unroll
    def "the hub state says whether the app setup is current: #current"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def field = script.getClass().getDeclaredField('SETUP_CURRENT')
        field.accessible = true
        def before = field.get(script)
        field.set(script, current)

        expect:
        script.toolGenerateBugReport(baseArgs()).report.contains(line)

        cleanup:
        field.set(script, before)

        where:
        current | line
        true    | ', app setup matches the installed version\n'
        false   | ', app setup does not match the installed version\n'
    }

    def "the device count is the one hub_get_info gives with the allowlist bypassed"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.bypassDeviceAllowlist = true
        hubGet.register('/hub2/devicesList') { p -> devices.call() }

        expect:
        script.toolGenerateBugReport(baseArgs()).report.contains('- **Devices exposed to MCP:** ' + line + '\n')

        where:
        devices                                                     | line
        ({ -> '{"devices":[{"data":{"id":1}},{"data":{"id":3}}]}' }) | '2 (allowlist bypassed)'
        ({ -> throw new IOException('down') })                      | "0 (allowlist bypassed) (selected and MCP-managed devices only; the hub's device list could not be read)"
    }

    def "a failingTool carrying the hub's tool-name digit matches its log entries"() {
        given: 'the log keeps the name without the digit'
        sharedLocation.hub = new TestHub()
        settingsMap.enableHubToolNumber = true
        settingsMap.hubToolNumber = '3'
        seedLogs([logEntry(message: 'info broke', details: [tool: 'hub_get_info']), logEntry(message: 'unrelated', details: [tool: 'hub_list_rooms'])])

        when:
        def result = script.toolGenerateBugReport(baseArgs([failingTool: 'hub3_get_info']))

        then:
        result.logs.scoped == true
        result.logs.relevantCount == 1
        result.report.contains('info broke')
        result.failingTool == 'hub_get_info'
    }

    def "the UI log-level line says not set when mcpLogLevel is unset"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.remove('mcpLogLevel')

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the effective level already has its own line, so naming a default here would mislead'
        result.report.contains('- **MCP log level (UI setting):** not set (effective level above)')
    }

    def "the UI log-level line reports the configured level when mcpLogLevel is set"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.mcpLogLevel = 'debug'

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **MCP log level (UI setting):** debug')
    }

    def "settings section reports hub security as a boolean and never leaks the credentials"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.hubSecurityEnabled = true
        settingsMap.hubSecurityUser = 'hubadminlogin'
        settingsMap.hubSecurityPassword = 'correcthorsebatterystaple'

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Hub security enabled:** true')
        !result.report.contains('hubadminlogin')
        !result.report.contains('correcthorsebatterystaple')
        !result.report.toLowerCase().contains('password')
    }

    def "settings section names the disabled tools and gateways"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.disabled_tools = ['hub_list_devices', 'hub_get_info']
        settingsMap.disabled_gateways = ['hub_manage_rooms']

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Disabled tools:** hub_list_devices, hub_get_info')
        result.report.contains('- **Disabled gateways:** hub_manage_rooms')
    }

    def "settings section lists extra allowed origin hostnames in private mode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.additionalAllowedOrigins = 'mcp.example.com, proxy.internal'

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('- **Extra allowed origins:** mcp.example.com, proxy.internal')
    }

    def "settings section reduces extra allowed origins to a count in public mode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.additionalAllowedOrigins = 'mcp.example.com, proxy.internal'

        when:
        def result = script.toolGenerateBugReport(baseArgs([privacyMode: 'public']))

        then:
        result.report.contains('- **Extra allowed origins:** 2 configured')
        !result.report.contains('mcp.example.com')
        !result.report.contains('proxy.internal')
    }

    def "public mode keeps the client name and version"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord())

        when:
        def result = script.toolGenerateBugReport(baseArgs([privacyMode: 'public']))

        then: 'a client product name is not PII, so it survives the public-mode scrub'
        result.report.contains('- **Client (MCP self-report):** claude-ai 1.4.2 (Claude)')
        result.report.contains('<hub-name>')
    }

    // ---------- model / verbatim tool calls / client logs ----------

    def "llmModel, verbatimToolCalls and clientLogs render in their own sections"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord())

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            llmClient         : 'Claude Code 2.1',
            llmModel          : 'Claude Opus 5',
            stepsToReproduce  : '1. call hub_set_rule',
            verbatimToolCalls : 'hub_set_rule({"ruleId":"7"}) -> HTTP 500 Internal error',
            clientLogs        : '2026-09-18T10:00:01 ERROR mcp-server-hubitat: transport closed',
        ]))

        then:
        result.report.contains('- **LLM / client:** Claude Code 2.1')
        result.report.contains('- **Model:** Claude Opus 5')
        result.report.contains('## Verbatim Tool Calls')
        result.report.contains('hub_set_rule({"ruleId":"7"}) -> HTTP 500 Internal error')
        result.report.contains('## Client-Side Logs')
        result.report.contains('2026-09-18T10:00:01 ERROR mcp-server-hubitat: transport closed')
        result.report.contains('```text')
        result.missingContext*.field == []
    }

    def "a bug report marks the missing verbatim and client-log sections as not provided"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.report.contains('## Verbatim Tool Calls')
        result.report.contains('## Client-Side Logs')
        result.report.count('_Not provided_') == 2
        result.report.contains('- **Model:** Not provided')
    }

    def "a verbatim paste carrying its own fence opens the block on a longer backtick run"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            verbatimToolCalls: 'hub_set_rule(...) ->\n```\nHTTP 500\n```',
        ]))

        then: 'a three-backtick opener would be closed early by the paste\'s own fence'
        result.report.contains('## Verbatim Tool Calls\n````text\n')
        result.report.contains('\nHTTP 500\n')
    }

    def "an enhancement omits the verbatim and client-log sections entirely"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'enhancement']))

        then:
        !result.report.contains('## Verbatim Tool Calls')
        !result.report.contains('## Client-Side Logs')
        !result.report.contains('_Not provided_')
    }

    // ---------- word wrap ----------

    def "_bugReportWrap breaks a long line at word boundaries without exceeding the width"() {
        given:
        def line = ('word ' * 60).trim()

        when:
        def wrapped = script._bugReportWrap(line)

        then:
        line.length() > 290
        wrapped.split('\n').size() > 2
        wrapped.split('\n').every { it.length() <= 100 }

        and: 'wrapping only replaces the chosen spaces, so no text is lost'
        wrapped.replaceAll('\n', ' ') == line
    }

    def "_bugReportWrap preserves blank lines and existing line breaks"() {
        expect:
        script._bugReportWrap('first\n\nsecond') == 'first\n\nsecond'
        script._bugReportWrap('  indented short line') == '  indented short line'
        script._bugReportWrap(null) == null
    }

    def "_bugReportWrap never breaks a single word longer than the width"() {
        given:
        def word = 'z' * 150

        expect:
        script._bugReportWrap(word) == word
    }

    def "_bugReportWrap leaves lines inside a fenced block untouched"() {
        given:
        def fenced = '```\n' + ('x' * 300) + '\n```'

        expect:
        script._bugReportWrap(fenced) == fenced
    }

    def "an indented preformatted line is left unwrapped"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def indented = '    ' + ('alpha ' * 24) + 'ab'

        when:
        def result = script.toolGenerateBugReport(baseArgs([actual: indented]))

        then: 'the words would wrap on their own; the leading indent is what marks it preformatted'
        indented.length() == 150
        result.report.contains(indented)
    }

    def "report wraps expected, actual and stepsToReproduce but not the title"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def longTitle = 'T' * 130
        def longProse = ('alpha ' * 60).trim()

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            title            : longTitle,
            expected         : longProse,
            actual           : longProse,
            stepsToReproduce : longProse,
        ]))

        then: 'the title stays on one line; the prose fields are wrapped'
        result.report.contains('# Bug Report: ' + longTitle)
        !result.report.contains(longProse)
        result.report.split('\n').findAll { it.startsWith('alpha ') }.every { it.length() <= 100 }
    }

    // ---------- missingContext / preflight ----------

    def "missingContext asks for every absent field on a bug report"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.missingContext*.field == ['llmClient', 'llmModel', 'stepsToReproduce', 'verbatimToolCalls', 'clientLogs']
        result.missingContext.every { it.ask?.trim() }
        result.missingContext.find { it.field == 'llmClient' }.ask.contains('llmClient')
        result.missingContext.find { it.field == 'llmModel' }.ask.endsWith('-- do not guess.')
    }

    def "an unidentified client turns the blank llmClient ask into an explicit do-not-guess"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        def ask = result.missingContext.find { it.field == 'llmClient' }.ask
        ask.contains('do NOT guess or infer it')
        ask.contains('the client sent no self-report on this request')
    }

    def "a transport wrapper self-report asks the user to confirm the supplied llmClient"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: 'mcp-remote', version: '0.1.29', title: null))

        when:
        def result = script.toolGenerateBugReport(baseArgs([llmClient: 'Claude Desktop']))

        then:
        def entry = result.missingContext.find { it.field == 'llmClient' }
        entry != null
        entry.ask.startsWith("Confirm with the user that 'Claude Desktop' is the host app")
        entry.ask.contains('transport wrapper')

        and: 'the environment line marks the wrapper so a maintainer does not read it as the host app'
        result.report.contains('- **Client (MCP self-report):** mcp-remote 0.1.29 (transport wrapper -- host app unknown)')
    }

    def "the Python SDK default identity mcp 0.1.0 is treated as a bridge, a real mcp version is not"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: 'mcp', version: version, title: null))

        when:
        def result = script.toolGenerateBugReport(baseArgs([llmClient: 'Claude Desktop']))

        then:
        (result.missingContext.find { it.field == 'llmClient' } != null) == bridge
        result.report.contains('(transport wrapper -- host app unknown)') == bridge

        where:
        version | bridge
        '0.1.0' | true
        '1.2.0' | false
    }

    @Unroll
    def "a client named '#clientName' is #verdict as a transport wrapper"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: clientName, version: '1.0', title: null))

        when:
        def result = script.toolGenerateBugReport(baseArgs([llmClient: 'Claude Desktop']))

        then:
        (result.missingContext.find { it.field == 'llmClient' } != null) == wrapper
        result.report.contains('(transport wrapper -- host app unknown)') == wrapper

        where:
        clientName       || wrapper
        'mcp-proxy'      || true
        'fastmcp-remote' || true
        'supergateway'   || true
        'MCP-Remote'     || true
        'claude-ai'      || false

        verdict = wrapper ? 'detected' : 'not detected'
    }

    def "a blank llmClient with an identified non-wrapper client gets the plain ask"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: 'claude-ai', version: '1.4.0', title: null))

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the server knows who it is talking to, so the do-not-guess escalation does not apply'
        def ask = result.missingContext.find { it.field == 'llmClient' }.ask
        ask == 'Ask the user which app they run (Claude Code, Claude Desktop, Claude.ai web, ChatGPT desktop, Cursor, ...) and pass it as llmClient.'
        !ask.contains('do NOT guess or infer')
    }

    def "a named non-wrapper client leaves a supplied llmClient unquestioned"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord(name: 'claude-ai', version: '1.4.0', title: null))

        when:
        def result = script.toolGenerateBugReport(baseArgs([llmClient: 'Claude.ai web']))

        then:
        result.missingContext.every { it.field != 'llmClient' }
    }

    def "missingContext on an enhancement asks only for the client and model"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'enhancement']))

        then:
        result.missingContext*.field == ['llmClient', 'llmModel']
    }

    def "missingContext drops a supplied field and still flags a blank one"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClient(clientRecord())

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            llmClient        : 'Claude Desktop',
            llmModel         : '   ',
            stepsToReproduce : 'Call hub_set_rule twice.',
        ]))

        then:
        result.missingContext*.field == ['llmModel', 'verbatimToolCalls', 'clientLogs']
    }

    def "preflight tells the agent to raise the log level when it is not debug"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.preflight.size() == 3
        result.preflight[0].startsWith('MCP log level is error.')
        result.preflight[0].contains("hub_set_log_level(level='debug')")
        result.preflight[0].contains("hub_get_logs(mode='mcp')")
        result.preflight[0].contains('clientLogs')
        result.preflight[1].contains("hub_get_logs(mode='past')")
        result.preflight[1].contains('clientLogs')
        result.preflight[2].contains('verbatimToolCalls')
    }

    def "preflight omits the log-level step when the configured level is already debug"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.mcpLogLevel = 'debug'

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.preflight.size() == 2
        !result.preflight.any { it.startsWith('MCP log level is') }
    }

    def "an agent_behavior report asks for the same evidence and renders the same gaps as a bug"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'agent_behavior']))

        then:
        result.missingContext*.field == ['llmClient', 'llmModel', 'stepsToReproduce', 'verbatimToolCalls', 'clientLogs']

        and: 'the transcript is the whole evidence, so the server-side log-level step does not apply'
        result.preflight == ['Paste the exact tool calls and raw responses in verbatimToolCalls -- do not paraphrase.']

        and:
        result.report.contains('## Verbatim Tool Calls')
        result.report.contains('## Client-Side Logs')
        result.report.count('_Not provided_') == 2
    }

    def "preflight is empty for a non-bug report"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([issueType: 'enhancement']))

        then:
        result.preflight == []
    }

    def "instructions lead with the preflight checklist and keep the privacy caveat"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        result.instructions.startsWith('1. Work through preflight and missingContext')
        result.instructions.contains('ask them rather than guessing')
        result.instructions.contains('submitUrl')
        result.instructions.contains("'What happened'")
        result.instructions.contains("'Agent report output'")
        result.instructions.toLowerCase().contains('if you are an llm')
        result.instructions.contains('MUST review')
    }

    // ---------------------------------------------------------------------------
    // Dispatch-envelope counterparts (issue #187)
    //
    // hub_report_issue is routed through the executeTool switch (no gateway
    // group), so useGateways doesn't change tool resolution — the parameter is
    // varied to assert envelope behaviour is identical in both modes. The
    // counterparts below cover the distinct envelope shapes:
    //   - default invocation (bug template, success envelope with inner result)
    //   - issueType routing (enhancement -> [feature] prefix + template)
    //   - log scoping (relevantCount + hint surfaces through the envelope)
    //   - privacy mode (public-safe report body suppresses raw logs)
    //   - ruleId related-rule section
    //   - a refused argument (a blank required field, an unknown value) as an isError result
    // ---------------------------------------------------------------------------

    @Unroll
    def "hub_report_issue via dispatch returns success envelope with bug report fields (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs())

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.issueType == 'bug'
        inner.privacyMode == 'private'
        inner.suggestedTitle.startsWith('[bug] ')
        inner.submitUrl.contains('?template=bug_report.yml')
        inner.report.contains('## Environment')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch routes issueType=enhancement to [feature] + enhancement.yml template (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([issueType: 'enhancement']))

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.issueType == 'enhancement'
        inner.suggestedTitle.startsWith('[feature] ')
        inner.submitUrl.contains('?template=enhancement.yml')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch surfaces log scoping fields on the envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        long anchor = 1_700_000_000_000L
        seedLogs([
            logEntry(timestamp: anchor - 500_000, level: 'error', details: [tool: 'other_tool'],                       message: 'unrelated_old_log'),
            logEntry(timestamp: anchor,           level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'],     message: 'the_real_failure'),
            logEntry(timestamp: anchor + 5_000,   level: 'warn',  details: [tool: 'hub_manage_native_rules_and_apps'],     message: 'followup_warn'),
            logEntry(timestamp: anchor + 10_000,  level: 'error', details: [tool: 'different_tool'],                   message: 'noise_after'),
        ])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([failingTool: 'hub_manage_native_rules_and_apps']))

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.logs.scoped == true
        inner.logs.relevantCount == 2
        inner.logs.otherRecentLogCount == 2
        inner.logs.hint != null
        inner.logs.hint.contains('includeUnrelatedRecentLogs=true')
        inner.report.contains('the_real_failure')
        inner.report.contains('followup_warn')
        !inner.report.contains('unrelated_old_log')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch in privacyMode=public suppresses raw log text in the report body (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([
            logEntry(timestamp: 1_700_000_000_000L, level: 'error', details: [tool: 'hub_manage_native_rules_and_apps'], message: 'secret_message_in_log'),
        ])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([
            failingTool : 'hub_manage_native_rules_and_apps',
            privacyMode : 'public',
        ]))

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.privacyMode == 'public'
        inner.report.contains('<hub-name>')
        !inner.report.contains('secret_message_in_log')
        inner.instructions.toLowerCase().contains('if you are an llm')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch renders Related Custom MCP Rule section when ruleId resolves (useGateways=#useGateways)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def child = new TestChildApp(id: 42L, label: 'My Test Rule')
        child.ruleData = [
            name: 'My Test Rule', enabled: true,
            triggers: [[type: 'time']], conditions: [], actions: [[type: 'on']],
            lastTriggered: 1_700_000_000_000L, executionCount: 7,
        ]
        childAppsList << child

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([ruleId: '42']))

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.report.contains('## Related Custom MCP Rule')
        inner.report.contains('**Rule ID:** 42')
        inner.report.contains('**Rule Name:** My Test Rule')
        inner.report.contains('**Execution Count:** 7')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch carries preflight, missingContext and the settings section (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([llmClient: 'Claude Code 2.1']))

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.preflight.size() == 3
        inner.missingContext*.field == ['llmClient', 'llmModel', 'stepsToReproduce', 'verbatimToolCalls', 'clientLogs']

        and: 'the dispatched call itself declared no clientInfo, so the supplied llmClient must be confirmed, not trusted'
        inner.missingContext[0].ask.startsWith("Confirm with the user that 'Claude Code 2.1' is the host app")
        inner.report.contains('## MCP Server Settings')
        inner.report.contains('- **Client (MCP self-report):** not reported on this request')
        inner.report.contains('- **Connection:** ')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch answers a blank required field with an isError result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([expected: '  ']))

        then: 'input validation is a tool-execution error the caller can correct and retry'
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.tool == 'hub_report_issue'
        inner.error.contains('title, expected and actual are required')

        and: 'the refusal points at the section that documents what the tool wants'
        inner.error.contains("hub_get_tool_guide(section=\"performance_diagnostics\")")

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_report_issue via dispatch refuses a misspelt privacyMode with an isError result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def response = mcpDriver.callTool('hub_report_issue', baseArgs([privacyMode: 'publik']))

        then: 'a typo must not fall back to private mode, which includes the raw logs'
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        inner.success == false
        inner.error.contains("privacyMode must be 'private' or 'public'.")
        !inner.containsKey('report')

        where:
        useGateways << [true, false]
    }

    // ---------- secret scrubbing + withheld raw sections ----------

    def "access tokens and Authorization values are redacted out of the pasted sections"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            verbatimToolCalls : 'GET /apps/api/228/mcp?access_token=abc&limit=1',
            clientLogs        : 'Authorization: Bearer x',
        ]))

        then: 'the report is headed for a public tracker, so private mode scrubs too'
        result.report.contains('access_token=<redacted>')
        result.report.contains('Authorization: Bearer <redacted>')
        !result.report.contains('access_token=abc')
        !result.report.contains('Bearer x')
    }

    @Unroll
    def "the redaction covers the common credential shape: #label"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(expected)
        !result.report.contains(secret)

        where:
        label                 | payload                                        | secret     | expected
        'quoted JSON token'   | '{"authToken":"s3cretA","x":1}'                | 's3cretA'  | '"authToken":"<redacted>"'
        'quoted JSON password'| '{"password": "s3cretB"}'                      | 's3cretB'  | '"password": "<redacted>"'
        'form password'       | 'user=bob&password=s3cretC&x=1'                | 's3cretC'  | 'password=<redacted>'
        'api key'             | 'api_key=s3cretD'                              | 's3cretD'  | 'api_key=<redacted>'
        'client secret'       | 'client_secret=s3cretE'                        | 's3cretE'  | 'client_secret=<redacted>'
        'yaml token'          | "token: 's3cretF'"                             | 's3cretF'  | "token: '<redacted>'"
        'basic scheme'        | 'Proxy: Basic dXNlcjpzM2NyZXRH'                | 'dXNlcjpzM2NyZXRH' | 'Basic <redacted>'
        'cookie header'       | 'Cookie: HUBSESSION=s3cretH; other=1'          | 's3cretH'  | 'Cookie: <redacted>'
    }

    def "the redaction ends at the credential, leaving the neighbouring evidence intact"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def pasted = [
            '2026-01-01T00:00:01 WARN mcp-server-hubitat: retry scheduled with token',
            '2026-01-01T00:00:02 INFO mcp-server-hubitat: reconnected on attempt 2',
            "curl -H 'Authorization: Bearer AAAAAAAAAAAAAAAA1' http://h/x",
        ].join('\n')

        when:
        def result = script.toolGenerateBugReport(baseArgs([clientLogs: pasted]))

        then: 'a redaction that ran to end-of-line would swallow all three'
        result.report.contains('retry scheduled with token')
        result.report.contains('reconnected on attempt 2')
        result.report.contains("curl -H 'Authorization: Bearer <redacted>' http://h/x")
        !result.report.contains('AAAAAAAAAAAAAAAA1')
    }

    @Unroll
    def "prose that merely names a scheme is left alone: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(payload)

        where:
        payload << [
            'Token expired at midnight',
            'Bearer token missing from request',
            'Digest mismatch detected in payload',
        ]
    }

    @Unroll
    def "an unquoted credential is redacted: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(expected)
        !result.report.contains(secret)

        where:
        payload                        | secret               | expected
        'token: abc123def4567890'      | 'abc123def4567890'   | 'token: <redacted>'
        'X-Api-Key: sk-live-0123456789'| 'sk-live-0123456789' | 'X-Api-Key: <redacted>'
        'X-API-Key: sk-ab12'           | 'sk-ab12'            | 'X-API-Key: <redacted>'
        'X-Client-Secret: true,abcHDR1'| 'abcHDR1'            | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: null;abcHDR2'| 'abcHDR2'            | 'X-Client-Secret: <redacted>'
        'X-Auth-Token: ab,cdHDR3'      | 'cdHDR3'             | 'X-Auth-Token: <redacted>'
        'X-Client-Secret: abcdefghijklmnop' | 'abcdefghijklmnop' | 'X-Client-Secret: <redacted>'
        'X-Auth-Token: ab_cd'          | 'ab_cd'              | 'X-Auth-Token: <redacted>'
        'X-Auth-Token: abc.def'        | 'abc.def'            | 'X-Auth-Token: <redacted>'
        'Api-Key: sk-ab34'             | 'sk-ab34'            | 'Api-Key: <redacted>'
        'password: true,hunter2'       | 'hunter2'            | 'password: <redacted>'
        'clientSecret=true,abcLEAK5'   | 'abcLEAK5'           | 'clientSecret=<redacted>'
        'token=null;abcLEAK6'          | 'abcLEAK6'           | 'token=<redacted>'
        'token: true,abcdefghij0123456789'        | 'abcdefghij0123456789' | 'token: <redacted>'
        'clientSecret: true,abcdef0123456789'     | 'abcdef0123456789'     | 'clientSecret: <redacted>'
        '"clientSecret": true,s3cretVALUE12345'   | 's3cretVALUE12345'     | '"clientSecret": <redacted>'
        'access_token: true;eyJhbGciOiJIUzI1NiJ9xx' | 'eyJhbGciOiJIUzI1NiJ9xx' | 'access_token: <redacted>'
        // Base64 padding after a flag lead-in is the value's end, not the next field's `=`, even
        // when a space and a digit or a quote follow it.
        'clientSecret: true,YWJjZGVmZ2hpamtsbW5vcA=='  | 'YWJjZGVmZ2hpamtsbW5vcA' | 'clientSecret: <redacted>'
        'clientSecret=true,YWJjZGVmZ2hpamtsbW5vcA=='   | 'YWJjZGVmZ2hpamtsbW5vcA' | 'clientSecret=<redacted>'
        'password: true,aGVsbG8x='                     | 'aGVsbG8x'               | 'password: <redacted>'
        'X-Client-Secret: true,YWJjZGVm=='             | 'YWJjZGVm'               | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: ab1,YWJjZGVm=='              | 'YWJjZGVm'               | 'X-Client-Secret: <redacted>'
        'password: true,aGVsbG8x= then retried'        | 'aGVsbG8x'               | 'password: <redacted> then retried'
        'password: true,aGVsbG8= 401 Unauthorized'     | 'aGVsbG8'                | 'password: <redacted> 401 Unauthorized'
        'X-Client-Secret: abc123,YWJjZGVmZ2g= 401 Unauthorized' | 'YWJjZGVmZ2g'    | 'X-Client-Secret: <redacted> 401 Unauthorized'
        'password: true,aGVsbG8= "retry"'              | 'aGVsbG8'                | 'password: <redacted> "retry"'
        // Accepted cost: a spaced value after a flag cannot be told from padding, so it goes too.
        '{includeToken:true,responseStatusCode= 401}'  | 'responseStatusCode'     | '{includeToken:<redacted> 401}'
        'X-Auth-Token: Bearer abc'     | 'Bearer abc'         | 'X-Auth-Token: Bearer <redacted>'
        // A bracket followed by more value is part of the credential, leading or inside it.
        'X-Client-Secret: )fakeHdrLead68'      | 'fakeHdrLead68'  | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123)fakeTail69'   | 'fakeTail69'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123]fakeTail70'   | 'fakeTail70'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123}fakeTail71 x' | 'fakeTail71'     | 'X-Client-Secret: <redacted> x'
        'X-Client-Secret: abc)def).fakeTail72' | 'fakeTail72'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: ))fakeHdrLead76'     | 'fakeHdrLead76'  | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123]]fakeTail77'  | 'fakeTail77'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123)}fakeTail78'  | 'fakeTail78'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123),fakeTail84'  | 'fakeTail84'     | 'X-Client-Secret: <redacted>'
        'X-Client-Secret: abc123];fakeTail85 x' | 'fakeTail85'    | 'X-Client-Secret: <redacted> x'
        // A header name of any length before the key.
        'X-' + 'a' * 64 + '-Secret: fakeLongName81' | 'fakeLongName81' | 'X-' + 'a' * 64 + '-Secret: <redacted>'
        'X-' + 'a' * 65 + '-Secret: fakeLongName82' | 'fakeLongName82' | 'X-' + 'a' * 65 + '-Secret: <redacted>'
        'X-' + 'a' * 200 + '-Api-Key: fakeLongName83' | 'fakeLongName83' | 'X-' + 'a' * 200 + '-Api-Key: <redacted>'
        // An X- header named for a secret, password or two-word key loses any value but a flag.
        'X-Client-Secret: fakeShort!'          | 'fakeShort!'     | 'X-Client-Secret: <redacted>'
        'x-api-key: fakeKeyAb'                 | 'fakeKeyAb'      | 'x-api-key: <redacted>'
        'X-API-Key: Bearer fakeBrAb'           | 'fakeBrAb'       | 'X-API-Key: Bearer <redacted>'
        'X-Client-Password: fakePw'            | 'fakePw'         | 'X-Client-Password: <redacted>'
        'X-ClientSecret: fakeCmAb'             | 'fakeCmAb'       | 'X-ClientSecret: <redacted>'
        '{X-Client-Secret: fakeObj},status:401' | 'fakeObj'       | '{X-Client-Secret: <redacted>},status:401'
        'X-Secret-Key: fakeSkAb'               | 'fakeSkAb'       | 'X-Secret-Key: <redacted>'
        'X-Access-Key: fakeAkAb'               | 'fakeAkAb'       | 'X-Access-Key: <redacted>'
        'X-Client-Pwd: fakePwdAb'              | 'fakePwdAb'      | 'X-Client-Pwd: <redacted>'
        'X-Client_Secret: fakeUsAb'            | 'fakeUsAb'       | 'X-Client_Secret: <redacted>'
        'X-Api-Key-Secret: fakeKsAb'           | 'fakeKsAb'       | 'X-Api-Key-Secret: <redacted>'
        // A scheme word with more value glued on is the value, not a scheme.
        'X-Client-Secret: Bearer!fakeGlAb'     | 'fakeGlAb'       | 'X-Client-Secret: <redacted>'
        'X-API-Key: Token@fakeGlCd'            | 'fakeGlCd'       | 'X-API-Key: <redacted>'
        // The cost: prose after one loses its next word.
        'X-Client-Secret: notyet setup'        | 'notyet'         | 'X-Client-Secret: <redacted> setup'
        // A short value with a digit, and any 16+ character value, is credential-shaped.
        'token: 401 then'                      | 'token: 401'     | 'token: <redacted> then'
        'token: abcdefghijklmnopq'             | 'abcdefghijklmnopq' | 'token: <redacted>'
        'pin: 5 then'                          | 'pin: 5'         | 'pin: <redacted> then'
    }

    @Unroll
    def "prose that merely names a credential key is left alone: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then: 'a report that redacts its own error messages hides the diagnosis it was filed for'
        result.report.contains(payload)
        !result.report.contains('<redacted>')

        where:
        payload << [
            'secret: rotated at midnight',
            'The signature: deviceId, command, args',
            'Missing required key: failingTool',
            'Unknown key: deviceId in args',
            'auth: failed for user bob',
            "Token expired-at-midnight-rotation so the call 401'd",
            'Basic authentication failed for user',
            'password reset requested by the user',
            'the api_key was missing from the request',
            'Bearer token missing',
            'the one-time-token: expired yesterday',
            'X-Request-Token: missing',
            'non-secret: rotated',
            // Only a name that starts at X- loses a value of any shape.
            'linux-secret: rotated',
            'max-password: short',
            'the api-key: missing from the request',
            'X-Request-Token: notconfiguredxx',
            'X-Request-Token: missing.',
            "auth: 'failed' for user bob",
            'def key = "deviceId"',
            'map.put(key = "name")',
            'auth = "none"',
            'sort_key="label"',
            'primary.key="id"',
            'data-key="row1"',
            '<div data-auth="admin">',
            // A short value after a colon must look like a credential to go.
            'token: expired',
            'clientSecret: rotated',
            // A generic key in the = form needs a credential-shaped value.
            '/devices?key=status&limit=5',
            'set key=status.',
            '(key=status)',
            'is it key=status?',
            '| key=status| on |',
            '*key=status*',
            '`key=status`',
            '{\\"url\\":\\"/x?key=status\\"}',
            '/x?key=on&auth=none',
            'sort by key=label, then',
            '/x?auth=none&key=status',
            'signature=none',
            // A quoted flag word holds no credential.
            '"signature":"none"',
            '{"password": "null"}',
            "{'token':'true'}",
            '{\\"signature\\":\\"none\\"}',
            // A PIN needs a digit or a marker; a URL with no password has none to hide.
            'pin: high',
            'devicePasscode: unset',
            // Short letters-only values after a colon, and flag words, can stay.
            'password=none',
            'token: "true"',
            'secret: abcdefghijklmno',
            'password: abcde',
            'key: abc123def',
            'auth: abc123def',
            'sig: "abc123def"',
            'spin=3',
            'hairpin: 2',
            // A code key with a head other than a lock or alarm word is no credential.
            'statusCode: 404',
            'errorCode=E42',
            'zipCode: 90210',
            'status code: 404',
            'lock code: unset',
            'lock codes: missing after a reboot',
            'lockCodes:\nnothing was returned',
            'lock codes:\nnothing was returned',
            'lock codes:\n1. Open the lock page',
            'lockCodes:\n2) Reboot the hub',
            'pin:\n1. Open the lock page',
            'user codes: missing after a reboot',
            'user codes:\n1. Open the lock page',
            'lock code:\n2026-12-15 08:00 jammed',
            'lockCodes:\n2026-12-15 08:00 jammed',
            'lock codes:\n08:00 jammed',
            'lock codes:\n12/15/2026 jammed',
            'lock codes:\r08:00 jammed',
            'lockCodes:\rnothing was returned',
            'status  code: 404',
            '{"countryCode":"44"}',
            '{"code": 404}',
            '{"command":"setLevel","parameters":[1,"50"]}',
            'lock.setLevel(1, 50)',
            'ssh://git@host:22/repo',
            'http://host:8080/x?id=5',
            'GPIO pin=input',
            'lockCode: unset',
            'https://user@host/x',
            'http://host:8080/x',
            'token = getToken()',
            // A comparison is not an assignment; a null lockCodes holds no code.
            'if (token == null)',
            'password == hunter2',
            '{"lockCodes":null,"battery":90}',
            '{\\"lockCodes\\":null,\\"battery\\":90}',
            'setCode to update, 4821',
            '{"name":"switch","value":"on"}',
            '{\\"name\\":\\"switch\\",\\"dataType\\":\\"ENUM\\",\\"value\\":\\"on\\"}',
        ]
    }

    @Unroll
    def "a real credential is redacted: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(expected)
        !result.report.contains(secret)

        where:
        payload                                    | secret               | expected
        'MCP_ACCESS_TOKEN=ghp_ABC123DEF456'        | 'ghp_ABC123DEF456'   | 'MCP_ACCESS_TOKEN=<redacted>'
        'HUB_API_KEY=sk-live-9f8e7d6c5b4a'         | 'sk-live-9f8e7d6c5b4a' | 'HUB_API_KEY=<redacted>'
        '{"Authorization": "e7f3a91c55d2b8f0"}'    | 'e7f3a91c55d2b8f0'   | '{"Authorization": "<redacted>"}'
        '{"Cookie":"JSESSIONID=abc123DEF"}'        | 'JSESSIONID=abc123DEF' | '{"Cookie":"<redacted>"}'
        '"password": "don\'t-tell-anyone-9f8e7d"' | "don\'t-tell-anyone" | '"password": "<redacted>"'
        'clientSecret=s3cretI'                     | 's3cretI'            | 'clientSecret=<redacted>'
        '{"clientSecret":"s3cretJ"}'               | 's3cretJ'            | '{"clientSecret":"<redacted>"}'
        'refreshSecret=s3cretK'                    | 's3cretK'            | 'refreshSecret=<redacted>'
        '{"refreshSecret": "s3cretL"}'             | 's3cretL'            | '{"refreshSecret": "<redacted>"}'
        'peerToken=s3cretM'                        | 's3cretM'            | 'peerToken=<redacted>'
        '{"peerToken":"s3cretN"}'                  | 's3cretN'            | '{"peerToken":"<redacted>"}'
        'hubMeshToken=s3cretO'                     | 's3cretO'            | 'hubMeshToken=<redacted>'
        '{"hubMeshToken":"s3cretP"}'               | 's3cretP'            | '{"hubMeshToken":"<redacted>"}'
        'wifiPassword=s3cretQ'                     | 's3cretQ'            | 'wifiPassword=<redacted>'
        '{"wifiPassword":"s3cretR"}'               | 's3cretR'            | '{"wifiPassword":"<redacted>"}'
        'wifiPassword: hunter22'                   | 'hunter22'           | 'wifiPassword: <redacted>'
        'accessToken=s3cretS'                      | 's3cretS'            | 'accessToken=<redacted>'
        '{"accessToken":"s3cretT"}'                | 's3cretT'            | '{"accessToken":"<redacted>"}'
        'accessToken: abc123def4567890'            | 'abc123def4567890'   | 'accessToken: <redacted>'
        '{"hubApiKey":"s3cretU"}'                  | 's3cretU'            | '{"hubApiKey":"<redacted>"}'
        'ClientSecret=s3cretV'                     | 's3cretV'            | 'ClientSecret=<redacted>'
        '{"ClientSecret":"s3cretW"}'               | 's3cretW'            | '{"ClientSecret":"<redacted>"}'
        '{"SecretAccessKey":"s3cretX","x":1}'      | 's3cretX'            | '{"SecretAccessKey":"<redacted>","x":1}'
        '{"SessionToken":"s3cretY","x":1}'         | 's3cretY'            | '{"SessionToken":"<redacted>","x":1}'
        'WifiPassword: hunter23'                   | 'hunter23'           | 'WifiPassword: <redacted>'
        'privateKey=s3cretZ'                       | 's3cretZ'            | 'privateKey=<redacted>'
        '{"accessKey":"AKIA0123456789"}'           | 'AKIA0123456789'     | '{"accessKey":"<redacted>"}'
        '{\\"clientSecret\\":\\"s3cretA1\\"}'      | 's3cretA1'           | '{\\"clientSecret\\":\\"<redacted>\\"}'
        '{"clientSecret":"ab\\"cdLEAK"}'           | 'cdLEAK'             | '{"clientSecret":"<redacted>"}'
        '{\\"clientSecret\\":\\"ab\\\\\\"cdLEAK\\",\\"next\\":\\"keep\\"}' | 'cdLEAK' | '{\\"clientSecret\\":\\"<redacted>\\",\\"next\\":\\"keep\\"}'
        '{\\"peerToken\\":\\"a\\\\\\\\b\\\\nLEAK2\\",\\"n\\":1}' | 'LEAK2' | '{\\"peerToken\\":\\"<redacted>\\",\\"n\\":1}'
        '{\\"peerToken\\":\\"ab\\ncdLEAK3\\"}'      | 'LEAK3'              | '{\\"peerToken\\":\\"<redacted>\\"}'
        'x-client-secret: s3cretB1'                | 's3cretB1'           | 'x-client-secret: <redacted>'
        'curl -H "X-Client-Secret: s3cretC1" http://h/x' | 's3cretC1'     | 'curl -H "X-Client-Secret: <redacted>" http://h/x'
        'X-Auth-Token: Bearer s3cretD1'            | 's3cretD1'           | 'X-Auth-Token: Bearer <redacted>'
        '"x-client-secret": "s3cretE1"'            | 's3cretE1'           | '"x-client-secret": "<redacted>"'
        '{X-Client-Secret: abc123,status:401}'     | 'abc123'             | '{X-Client-Secret: <redacted>,status:401}'
        '{X-Client-Secret: abc123,status=401}'     | 'abc123'             | '{X-Client-Secret: <redacted>,status=401}'
        // A bracket that closes a structure still ends the value.
        '{X-Client-Secret: abc123}, next'          | 'abc123'             | '{X-Client-Secret: <redacted>}, next'
        '(see X-Client-Secret: abc123). Then'      | 'abc123'             | '(see X-Client-Secret: <redacted>). Then'
        '[X-Auth-Token: abc123])'                  | 'abc123'             | '[X-Auth-Token: <redacted>])'
        '{a:{X-Client-Secret: abc123}}'            | 'abc123'             | '{a:{X-Client-Secret: <redacted>}}'
        '{X-Client-Secret: abc123},status:401'     | 'abc123'             | '{X-Client-Secret: <redacted>},status:401'
        'password="abcLEAK4\\"  next'              | 'abcLEAK4'           | 'password="<redacted>  next'
        'password="abcLEAK7 next'                  | 'abcLEAK7'           | 'password="<redacted> next'
        'password=" abcLEAK8 next'                 | 'abcLEAK8'           | 'password="<redacted> next'
        "secret: '\tabcLEAK9 next"                 | 'abcLEAK9'           | "secret: '<redacted> next"
        'clientSecret=\\"s3cretF1\\"'              | 's3cretF1'           | 'clientSecret=\\"<redacted>\\"'
        'MY_APP_MCP_ACCESS_TOKEN=s3cretZ9'         | 's3cretZ9'           | 'MY_APP_MCP_ACCESS_TOKEN=<redacted>'
        'wifiPassword: abc12x'                     | 'abc12x'             | 'wifiPassword: <redacted>'
        'HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_ACCESS_TOKEN=s3cretLong1' | 's3cretLong1' | 'HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_ACCESS_TOKEN=<redacted>'
        'HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_CLIENT_SECRET: "s3cretLong2"' | 's3cretLong2' | 'HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_CLIENT_SECRET: "<redacted>"'
        'X-Hubitat-Maker-Api-Integration-For-Home-Assistant-Production-Client-Secret: s3cretLong3' | 's3cretLong3' | 'X-Hubitat-Maker-Api-Integration-For-Home-Assistant-Production-Client-Secret: <redacted>'
        '{\\"HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_CLIENT_SECRET\\":\\"ab\\\\\\"cdLong5\\"}' | 'cdLong5' | '{\\"HUBITAT_MAKER_API_INTEGRATION_FOR_HOME_ASSISTANT_PRODUCTION_ENVIRONMENT_CLIENT_SECRET\\":\\"<redacted>\\"}'
        'auth=\\"s3cretAB12\\"'                     | 's3cretAB12'         | 'auth=\\"<redacted>\\"'
        "key=\\'abcKEY12\\'"                        | 'abcKEY12'           | "key=\\'<redacted>\\'"
        'auth="s3cretAB13"'                        | 's3cretAB13'         | 'auth="<redacted>"'
        'key="abc123xyz"'                          | 'abc123xyz'          | 'key="<redacted>"'
        'sig="abc456xyz"'                          | 'abc456xyz'          | 'sig="<redacted>"'
        '{\\"clientSecret\\":\\"abcLEAK8'           | 'abcLEAK8'           | '{\\"clientSecret\\":\\"<redacted>'
        'clientSecret=\\"abcUNCLOSED9'              | 'abcUNCLOSED9'       | 'clientSecret=\\"<redacted>'
        '{\\"clientSecret\\":\\"ab\\\\\\"cdLEAKT'      | 'cdLEAKT'            | '{\\"clientSecret\\":\\"<redacted>'
        '"api-key": "s3cretAK1"'                   | 's3cretAK1'          | '"api-key": "<redacted>"'
        // Spaces around the separator after a named key.
        'password = fakeSp1x'                      | 'fakeSp1x'           | 'password = <redacted>'
        'password= hunterSp'                       | 'hunterSp'           | 'password= <redacted>'
        'clientSecret : fakeSp2'                   | 'fakeSp2'            | 'clientSecret : <redacted>'
        'token = fakeSp3'                          | 'fakeSp3'            | 'token = <redacted>'
        // A short value after a colon, once it is credential-shaped.
        'token: ab1Lk'                             | 'ab1Lk'              | 'token: <redacted>'
        'clientSecret: fake_x'                     | 'fake_x'             | 'clientSecret: <redacted>'
        // URL userinfo loses only the password.
        'https://user:fakeUrlPw1@host/x'           | 'fakeUrlPw1'         | 'https://user:<redacted>@host/x'
        'ftp://bob:fake:Pw2@h.example:21/f'        | 'fake:Pw2'           | 'ftp://bob:<redacted>@h.example:21/f'
        'see (https://u:fakeUrlPw3@h/x) now'       | 'fakeUrlPw3'         | 'see (https://u:<redacted>@h/x) now'
        // A PIN, lock code or passcode is often four digits.
        'pin: 9753'                                | '9753'               | 'pin: <redacted>'
        'PIN=8642'                                 | '8642'               | 'PIN=<redacted>'
        'lockCode=7314&slot=2'                     | '7314'               | 'lockCode=<redacted>&slot=2'
        'lock_code: 5190'                          | '5190'               | 'lock_code: <redacted>'
        'lockcode = 6284'                          | '6284'               | 'lockcode = <redacted>'
        '{"pinCode":"3916"}'                       | '3916'               | '{"pinCode":"<redacted>"}'
        'pin_code: 4073'                           | '4073'               | 'pin_code: <redacted>'
        'passcode: 2468'                           | '2468'               | 'passcode: <redacted>'
        'passCode=fake+Pc'                         | 'fake+Pc'            | 'passCode=<redacted>'
        'pass_code: 1357'                          | '1357'               | 'pass_code: <redacted>'
        '{\\"pin\\":\\"8024\\"}'                 | '8024'               | '{\\"pin\\":\\"<redacted>\\"}'
        // An unquoted = value runs to a space, a quote or the next &.
        'password=hunter2;x9'                      | ';x9'                | 'password=<redacted>'
        'password=P@ss#123'                        | '#123'               | 'password=<redacted>'
        'DB_PASSWORD=Ab3#kd9!x'                    | 'kd9!x'              | 'DB_PASSWORD=<redacted>'
        'token=abc1,secondHalf9'                   | 'secondHalf9'        | 'token=<redacted>'
        // A URL with an empty user name still loses its password.
        'https://:fakeEmptyU1@host/x'              | 'fakeEmptyU1'        | 'https://:<redacted>@host/x'
        'redis://:fakeEmptyU2@h:6379'              | 'fakeEmptyU2'        | 'redis://:<redacted>@h:6379'
        'https://u:fake<Lt1@h/x'                   | 'fake<Lt1'           | 'https://u:<redacted>@h/x'
        'https://u:fake>Gt2@h/x'                   | 'fake>Gt2'           | 'https://u:<redacted>@h/x'
        'https://u<b:fakeLt3@h/x'                  | 'fakeLt3'            | 'https://u<b:<redacted>@h/x'
        'see <https://u:fakeLt4@h/x> now'          | 'fakeLt4'            | 'see <https://u:<redacted>@h/x> now'
        // A password holding # / ? or @ runs to the last @ before whitespace or a quote.
        'rtsp://admin:abc#123@192.0.2.5/stream'    | 'abc#123'            | 'rtsp://admin:<redacted>@192.0.2.5/stream'
        // The cost: a URL with a port and an @ further on loses both, as nothing marks a user there.
        'http://host:8080/x/a@b'                   | '8080/x'             | 'http://host:<redacted>@b'
        // An @ inside a query or fragment value: it could be a password's, so everything to the next space or quote goes.
        'http://host:8080/x?mail=a@b.example'      | 'b.example'          | 'http://host:<redacted>'
        'http://host:8080/x?token=abc@fakeQa1'     | 'fakeQa1'            | 'http://host:<redacted>'
        'http://host:8080/x?a=1&key=b@fakeQa2&c=3' | 'fakeQa2'            | 'http://host:<redacted>'
        'http://host:8080/x?token=abc@fakeQa3#top' | 'fakeQa3'            | 'http://host:<redacted>'
        'http://host:8080/x#access_token=a@fakeQa4' | 'fakeQa4'           | 'http://host:<redacted>'
        'https://u:pw1@h/x?token=abc@fakeQa5 end'  | 'fakeQa5'            | 'https://u:<redacted> end'
        'https://u:fakeEq=@h/x'                    | 'fakeEq'             | 'https://u:<redacted>'
        'rtsp://admin:P@ss/w0rd@cam/x'             | 'w0rd'               | 'rtsp://admin:<redacted>@cam/x'
        '"https://u:fake?Pw/5@h/x" next'           | 'fake?Pw'            | '"https://u:<redacted>@h/x" next'
        // A compound PIN or lock/alarm code key.
        '{"userPin":"8813"}'                       | '8813'               | '{"userPin":"<redacted>"}'
        'masterPin: 4321'                          | '4321'               | 'masterPin: <redacted>'
        'alarmCode=7719'                           | '7719'               | 'alarmCode=<redacted>'
        '{"userCode":"6624"}'                      | '6624'               | '{"userCode":"<redacted>"}'
        'user_pin: 3391'                           | '3391'               | 'user_pin: <redacted>'
        'door_code=5502'                           | '5502'               | 'door_code=<redacted>'
        'doorPin=1234'                             | '1234'               | 'doorPin=<redacted>'
        '{"userPIN":"8814"}'                       | '8814'               | '{"userPIN":"<redacted>"}'
        'HSMPIN=8815'                              | '8815'               | 'HSMPIN=<redacted>'
        'userpin: 8816'                            | '8816'               | 'userpin: <redacted>'
        'userPins: 8817'                           | '8817'               | 'userPins: <redacted>'
        'userPinCode: 8818'                        | '8818'               | 'userPinCode: <redacted>'
        '{"lockUserCode":"8819"}'                  | '8819'               | '{"lockUserCode":"<redacted>"}'
        'Cookie: true'                             | 'Cookie: true'       | 'Cookie: <redacted>'
        'Authorization: none'                      | 'Authorization: none' | 'Authorization: <redacted>'
        'X-Client-Secret: notyet setup'            | 'notyet'             | 'X-Client-Secret: <redacted> setup'
        'secret: abcdefghijklmnop'                 | 'abcdefghijklmnop'   | 'secret: <redacted>'
        'password: abcdef'                         | 'abcdef'             | 'password: <redacted>'
        'auth=abc123def'                           | 'abc123def'          | 'auth=<redacted>'
        'devicePasscode=8820'                      | '8820'               | 'devicePasscode=<redacted>'
        'accessPasscode: 8821'                     | '8821'               | 'accessPasscode: <redacted>'
        '{"doorPassCode":"8822"}'                  | '8822'               | '{"doorPassCode":"<redacted>"}'
        'devicepasscodes: 8823'                    | '8823'               | 'devicepasscodes: <redacted>'
        // Punctuation inside a PIN or passcode, and a space inside a quoted one.
        'passcode=ab#1234'                         | '#1234'              | 'passcode=<redacted>'
        'passcode: 12#34ab'                        | '34ab'               | 'passcode: <redacted>'
        '"passcode":"hunter#22"'                   | '#22'                | '"passcode":"<redacted>"'
        '"passcode":"Ab1,9&xyz"'                   | '9&xyz'              | '"passcode":"<redacted>"'
        '"passcode":"12 3456"'                     | '3456'               | '"passcode":"<redacted>"'
        // A # in a form body is part of the password; a password crosses what looks like a next field.
        "curl -d 'user=bob&password=P@ss#124'"     | '#124'               | "curl -d 'user=bob&password=<redacted>'"
        'password=;abc9'                           | 'abc9'               | 'password=<redacted>'
        'password=foo,bar=baz7'                    | 'baz7'               | 'password=<redacted>'
        'password=foo;bar:baz8'                    | 'baz8'               | 'password=<redacted>'
        // setCode's second argument is the code.
        '{"command":"setCode","parameters":[1,"4821","Guest"]}' | '4821' | '{"command":"setCode","parameters":[1,"<redacted>","Guest"]}'
        '{"parameters":["2","4823","Bob"],"command":"setCode"}' | '4823' | '{"parameters":["2","<redacted>","Bob"],"command":"setCode"}'
        '{\\"command\\":\\"setCode\\",\\"parameters\\":[3,\\"4824\\"]}' | '4824' | '{\\"command\\":\\"setCode\\",\\"parameters\\":[3,\\"<redacted>\\"]}'
        '{"command": "setCode",\n  "parameters": [\n    1,\n    "4826",\n    "Guest"\n  ]}' | '4826' | '    1,\n    "<redacted>",\n    "Guest"\n  ]}'
        '{"parameters": [\n    1,\n    "4827"\n  ],\n  "command": "setCode"}' | '4827' | '    1,\n    "<redacted>"\n  ],\n  "command": "setCode"}'
        '{"command":"setCode","parameters":"[1,\\"4831\\",\\"Guest\\"]"}' | '4831' | '{"command":"setCode","parameters":"[1,\\"<redacted>\\",\\"Guest\\"]"}'
        '{"parameters":"[1,\\"4832\\"]","command":"setCode"}' | '4832'    | '{"parameters":"[1,\\"<redacted>\\"]","command":"setCode"}'
        '{"command":"setCode","parameters":\n [1,"4833"]}' | '4833'       | ' [1,"<redacted>"]}'
        // JSON may break the line on either side of a colon.
        '{"command":\n"setCode","parameters"\n:[1,"4851"]}' | '4851'      | '[1,"<redacted>"]}'
        '{"parameters":[1,"4852"],"command"\n:\n"setCode"}' | '4852'      | '[1,"<redacted>"]'
        '{"name":"pin","value":\n"4853"}'         | '4853'               | '"value":\n"<redacted>"}'
        '{"value"\n:\n"4854","name":\n"pin"}'     | '4854'               | '"value"\n:\n"<redacted>"'
        '{"password":\n"fakeNl1"}'                | 'fakeNl1'            | '{"password":\n"<redacted>"}'
        '{\\"clientSecret\\":\n\\"fakeNl2\\"}'    | 'fakeNl2'            | '\\"clientSecret\\":\n\\"<redacted>\\"'
        // More value glued to the digits by a mark goes with them.
        '{"passcode":1234#fakeGl1}'               | 'fakeGl1'            | '{"passcode":<redacted>}'
        '"pin": 1234@fakeGl2'                     | 'fakeGl2'            | '"pin": <redacted>'
        '"pin":\n1234#fakeGl3'                    | 'fakeGl3'            | '"pin":\n<redacted>'
        'PIN:\n1234#fakeGl4 next'                 | 'fakeGl4'            | 'PIN:\n<redacted> next'
        'lock codes: 1234#a, 5678#fakeGl5 next'   | 'fakeGl5'            | 'lock codes: <redacted> next'
        'PIN:\n4857! Then'                        | '4857'               | 'PIN:\n<redacted> Then'
        '{"pinCode":\n"4855"}'                    | '4855'               | '{"pinCode":\n"<redacted>"}'
        '{"lockCodes"\n:\n{"1":{"code":"4856"}}}' | '4856'               | '{"lockCodes"\n:\n<redacted>}'
        'setCode [1, 4834, Guest]'                 | '4834'               | 'setCode [1, <redacted>, Guest]'
        'setCode(1, 4822, Guest)'                  | '4822'               | 'setCode(1, <redacted>, Guest)'
        'lock.setCode(2,"4825","Bob")'             | '4825'               | 'lock.setCode(2,"<redacted>","Bob")'
        'setCode(1, \\"4835\\")'                   | '4835'               | 'setCode(1, \\"<redacted>\\")'
        'setCode(1, \\\\\\"4836\\\\\\", Bob)'      | '4836'               | 'setCode(1, \\\\\\"<redacted>\\\\\\", Bob)'
        'setCode [\\"1\\", \\"4837\\"]'            | '4837'               | 'setCode [\\"1\\", \\"<redacted>\\"]'
        // A quoted code goes whole, up to its own closing quote, whatever it holds.
        '{"command":"setCode","parameters":[1,"48,fakeSc1","Guest"]}' | 'fakeSc1' | '[1,"<redacted>","Guest"]'
        '{"parameters":[1,"48,fakeSc2","Guest"],"command":"setCode"}' | 'fakeSc2' | '[1,"<redacted>","Guest"]'
        '{"command":"setCode","parameters":"[1,\\"48,fakeSc3\\",\\"Guest\\"]"}' | 'fakeSc3' | '[1,\\"<redacted>\\",\\"Guest\\"]'
        '{"command":"setCode","parameters":[1,"48\\",fakeSc4","Guest"]}' | 'fakeSc4' | '[1,"<redacted>","Guest"]'
        'setCode(1, "48, fakeSc5)", "Guest")'      | 'fakeSc5'            | 'setCode(1, "<redacted>", "Guest")'
        'setCode(1, \'48 fakeSc6\', Guest)'        | 'fakeSc6'            | 'setCode(1, \'<redacted>\', Guest)'
        'setCode(1, \\"48,fakeSc7\\", Bob)'        | 'fakeSc7'            | 'setCode(1, \\"<redacted>\\", Bob)'
        'setCode(1, "48,fakeSc8'                   | 'fakeSc8'            | 'setCode(1, "<redacted>'
        // A # between letters is a mark inside the value.
        'key=abc#fakeHsx tail'                     | 'fakeHsx'            | 'key=<redacted> tail'
        '/x?token=fakeHsq#access_token=fakeHsf'    | 'fakeHsf'            | '/x?token=<redacted>'
        // A code key written as words.
        'lock code: 4838 now'                      | '4838'               | 'lock code: <redacted> now'
        'lock  code=4839 now'                      | '4839'               | 'lock  code=<redacted> now'
        'user \t pin: 4840 now'                    | '4840'               | 'user \t pin: <redacted> now'
        'pin  code: 4841 now'                      | '4841'               | 'pin  code: <redacted> now'
        'lock code:\n  4842 now'                   | '4842'               | 'lock code:\n  <redacted> now'
        'PIN:\r\n4843.'                            | '4843'               | '<redacted>'
        'The front door code = 4839'               | '4839'               | 'The front door code = <redacted>'
        'pin code: 4840'                           | '4840'               | 'pin code: <redacted>'
        'alarm-code: 4841'                         | '4841'               | 'alarm-code: <redacted>'
        'pass code: 4842'                          | '4842'               | 'pass code: <redacted>'
        // A digit far into a quoted PIN.
        'pin="' + 'a' * 65 + ' 4843"'              | '4843'               | 'pin="<redacted>"'
    }

    @Unroll
    def "an unquoted = value runs to a space, a quote or the next & (#payload)"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then: 'a comma, semicolon or # may be part of the credential, so what follows one goes too'
        result.report.contains(expected)
        !result.report.contains(secret)

        where:
        payload                          | secret     | expected
        'token=abc1,deviceId=5'          | 'abc1'     | 'token=<redacted>'
        '/x?token=abc1#frag'             | 'abc1'     | '/x?token=<redacted>'
        '/x?my_token=abc1#frag'          | 'abc1'     | '/x?my_token=<redacted>'
        'token=abc1,\\"deviceId\\":5'    | 'abc1'     | 'token=<redacted>"deviceId\\":5'
        '/x?a=1&token=abc1#frag'         | 'abc1'     | '&token=<redacted>'
        'token=abc1; next'               | 'abc1'     | 'token=<redacted> next'
        'token=abc1;next=1'              | 'abc1'     | 'token=<redacted>'
        '/x?key=abc123#frag'             | 'abc123'   | '/x?key=<redacted>'
        'token=abc1&limit=5'             | 'abc1'     | 'token=<redacted>&limit=5'
        'key=abc123,deviceId=5'          | 'abc123'   | 'key=<redacted>'
        // A flag word with more value glued on still crosses the comma: it is one credential.
        'clientSecret=true,fakeGlued1'   | 'fakeGlued1' | 'clientSecret=<redacted>'
        'token=none;fakeGlued2'          | 'fakeGlued2' | 'token=<redacted>'
        // A `?` inside an earlier form value starts no URL, so a later `#` is part of the password.
        'q=what?&password=P@ss#fakeH1'   | 'fakeH1'   | 'q=what?&password=<redacted>'
        'a=b&q=c/d?&password=P#fakeH2&x=1' | 'fakeH2' | '&password=<redacted>&x=1'
        // Text that starts with the placeholder is still a value.
        'password=<redacted>fakeTail1'   | 'fakeTail1' | 'password=<redacted>'
        'password=<redacted>,fakeTail2'  | 'fakeTail2' | 'password=<redacted>'
    }

    @Unroll
    def "no part of a credential is left behind: #payload"() {
        expect:
        script._bugReportScrubSecrets(payload) == expected

        where:
        payload                                                          | expected
        'http://192.168.1.50/snap.cgi?user=admin&password=Ab#fakeR1'     | 'http://192.168.1.50/snap.cgi?user=admin&password=<redacted>'
        'cookie=JSESSIONID=fakeR2;HUBSESSION=fakeR3'                     | 'cookie=<redacted>'
        'encryption_key=swordfish'                                       | 'encryption_key=<redacted>'
        '?access_token=\\"abc123-fakeR4\\"'                              | '?access_token=\\"<redacted>\\"'
        '{\\\\\\"password\\\\\\":\\\\\\"hunter22\\\\\\"}'            | '{\\\\\\"password\\\\\\":\\\\\\"<redacted>\\\\\\"}'
        'lockCodes:{"1":{"name":"A","code":"4857"},"2":{"code":"1357",'  | 'lockCodes:<redacted>'
        'token=fakeR5,deviceId=5'                                        | 'token=<redacted>'
        'key=status'                                                     | 'key=status'
        'token=<redacted>,deviceId=5'                                    | 'token=<redacted>'
        '/x?APIkey=swordfish12&b=1'                                      | '/x?APIkey=<redacted>&b=1'
        '"PASSwd":"swordfish"'                                           | '"PASSwd":"<redacted>"'
        'proxyAuthorization: Basic dXNlcjpwYXNz'                         | 'proxyAuthorization: Basic <redacted>'
        'basicAuth: dXNlcjpwYXNz'                                        | 'basicAuth: <redacted>'
        'hub_key=swordfish'                                              | 'hub_key=<redacted>'
        '{"apiKeys":["swordfish","hunter"],"battery":90}'                | '{"apiKeys":<redacted>,"battery":90}'
        '{"clientTokens":{"1":"swordfish"},"battery":90}'                | '{"clientTokens":<redacted>,"battery":90}'
        '{"password":["swordfish"],"battery":90}'                        | '{"password":<redacted>,"battery":90}'
        '[username:bob, password:admin]'                                 | '[username:bob, password:<redacted>]'
        '{user: bob, password: apple}'                                   | '{user: bob, password: <redacted>}'
        'failed with password: admin, then retried'                      | 'failed with password: <redacted>, then retried'
        '{"name":"userCode","password":"swordfish","value":"4857"}'      | '{"name":"userCode","password":"<redacted>","value":"<redacted>"}'
        // A setting row printed as a Groovy map or with single quotes, either way round.
        '[[name:wifiPassword, type:password, value:fakeRow1x]]'          | '[[name:wifiPassword, type:password, value:<redacted>]]'
        '[name:apiKey, value:fakeRow2key]'                               | '[name:apiKey, value:<redacted>]'
        "{'name': 'password', 'value': 'fakeRow3x'}"                     | "{'name': 'password', 'value': '<redacted>'}"
        "[{'name':'apiKey','dataType':'STRING','value':'fakeRow4key'}]"  | "[{'name':'apiKey','dataType':'STRING','value':'<redacted>'}]"
        '[value:fakeRow5x, name:password]'                               | '[value:<redacted>, name:password]'
        // A Groovy map's value is the whole entry, letters only or with spaces.
        '[name:wifiKey, type:text, value:sunshinehouse]'                 | '[name:wifiKey, type:text, value:<redacted>]'
        '[name:wifiPassword, value:correct horse battery]'               | '[name:wifiPassword, value:<redacted>]'
        '[value:my secret phrase, name:password]'                        | '[value:<redacted>, name:password]'
        '[name:apiKey, currentValue:abc, unit:null]'                     | '[name:apiKey, currentValue:<redacted>, unit:null]'
        '[[name:color, value:blue], [name:wifiKey, value:abcdefgh]]'     | '[[name:color, value:blue], [name:wifiKey, value:<redacted>]]'
        'pw: swordfish'                                                  | 'pw: <redacted>'
        'wifiKey: sunshinehouse'                                         | 'wifiKey: <redacted>'
        'wi_fi_key: sunshinehouse'                                       | 'wi_fi_key: <redacted>'
        'wi.fi.key: sunshinehouse'                                       | 'wi.fi.key: <redacted>'
        'wi__fi_key: sunshinehouse'                                      | 'wi__fi_key: <redacted>'
        'wifi__key: sunshinehouse'                                       | 'wifi__key: <redacted>'
        'basic__auth: dXNlcjpwYXNz'                                      | 'basic__auth: <redacted>'
        "[name:wifiKey, values:[a, b], value:abcdefgh]"                  | "[name:wifiKey, values:[a, b], value:<redacted>]"
        'password:'                                                      | 'password:'
        "{'name':'apiKey','values':['a','b'],'value':'fakeRow6key'}"     | "{'name':'apiKey','values':['a','b'],'value':'<redacted>'}"
        "{'name':'pin','value':1234,'unit':'keep'} after retry"          | "{'name':'pin','value':<redacted>,'unit':'keep'} after retry"
        "{'name':'wifiKey','value':correct horse,'unit':'keep'}"          | "{'name':'wifiKey','value':<redacted>,'unit':'keep'}"
        "{'name':'pin','value':1234} after retry"                         | "{'name':'pin','value':<redacted>} after retry"
        '[name:wifiPassword, value:ab}cd9] after'                        | '[name:wifiPassword, value:<redacted>] after'
        '[value:ab}cd9, name:wifiKey] after'                             | '[value:<redacted>, name:wifiKey] after'
        '[name:wifiPassword, value:ab]cd9] after'                        | '[name:wifiPassword, value:<redacted>] after'
        '[name:pin, value:1234]) after'                                  | '[name:pin, value:<redacted>]) after'
        // Only the row's own bracket closes it, so a } in a [ ] row (or a ] in a { } row) is part of the value.
        '[name:wifiPassword, value:correct} horse] after'                | '[name:wifiPassword, value:<redacted>] after'
        '[name:wifiPassword, value:correct[ bracket] horse] after'      | '[name:wifiPassword, value:<redacted>] after'
        '{name:wifiPassword, value:correct{ bracket} horse} after'      | '{name:wifiPassword, value:<redacted>} after'
        '[value:correct[ bracket] horse, name:wifiPassword] after'      | '[value:<redacted>, name:wifiPassword] after'
        // A loose row's value is not quoted, so a quote that closes before the entry ends is part of it.
        "[name:wifiPassword, value:'correct' horse] after"              | '[name:wifiPassword, value:<redacted>] after'
        "[value:'correct' horse, name:wifiPassword] after"              | '[value:<redacted>, name:wifiPassword] after'
        '[value:correct} horse, name:wifiPassword] after'                | '[value:<redacted>, name:wifiPassword] after'
        "{'name':'wifiKey','value':ab] cd} after"                        | "{'name':'wifiKey','value':<redacted>} after"
        '[label:Kitchen } sensor, value:correct} horse, name:wifiPassword]' | '[label:Kitchen } sensor, value:<redacted>, name:wifiPassword]'
        '[label:Kitchen ] sensor, value:correct} horse, name:wifiPassword]' | '[label:Kitchen ] sensor, value:<redacted>, name:wifiPassword]'
        '{name:pin, value:1234} after [ok]'                              | '{name:pin, value:<redacted>} after [ok]'
        // A next key in the other quote style still ends the value.
        '{\'value\':1234,"name":"pin"} after'                              | '{\'value\':<redacted>,"name":"pin"} after'
        '{\'value\':correct horse,"name":"wifiPassword"} after'             | '{\'value\':<redacted>,"name":"wifiPassword"} after'
        // A value may itself hold what looks like a next field; it is hidden with the rest.
        '[name:wifiPassword, value:correct,"unit":hunter2]'               | '[name:wifiPassword, value:<redacted>]'
        '{\'value\':correct,"unit":hunter2,"name":"wifiPassword"} after'    | '{\'value\':<redacted>,"name":"wifiPassword"} after'
        // A JSON row's unquoted value is a number, so the fields after it stay.
        '{"value":1234,"unit":"keep","name":"pin"} after'               | '{"value":<redacted>,"unit":"keep","name":"pin"} after'
        "{'value':correct horse battery, 'name':'wifiPassword'} after"   | "{'value':<redacted>, 'name':'wifiPassword'} after"
        // A value glued to a scheme word does not take the word and leave the token.
        'password:fakeGlue1]Bearer abcdefghijklmnop123'                  | 'password:<redacted> <redacted>'
        // A map value takes a ] it cannot tell from its own close (ab]cd), so the scheme word goes with it.
        '[name:wifiPassword, value:fakeGlue2]Bearer abcdefghijklmnop123' | '[name:wifiPassword, value:<redacted>'
        'Token abc=ABCDEFGHIJKLMNOP0123=Bearer abcdefghijklmnop123'      | 'Token <redacted> <redacted>'
    }

    @Unroll
    def "names go through the shared secret-name check: #name"() {
        expect:
        script._bugReportScrubSecrets("{\"${name}\":\"swordfish\"}") == (hidden ? "{\"${name}\":\"<redacted>\"}" : "{\"${name}\":\"swordfish\"}").toString()
        script._deviceConfigurationSecretKey(name) == hidden

        where:
        name              | hidden
        'gateCode'        | true
        'alarmResetCode'  | true
        'wifiPassphrase'  | true
        'mqttPass'        | true
        'encryption_key'  | true
        'access_token'    | true
        'wifiKey'         | true
        'zwaveS2Key'      | true
        'authHeader'      | true
        'pw'              | true
        'jwt'             | true
        'wiFiKey'         | true
        'mqttPw'          | true
        'basicAuthUsername' | false
        'ledPin'          | false
        'statusCode'      | false
        'deviceKey'       | false
    }

    @Unroll
    def "a row whose name is no secret stays readable: #text"() {
        expect:
        script._bugReportScrubSecrets(text) == text

        where:
        text << ['[[name:color, value:blue], [name:level, value:50]]', '[name:switch, value:on, unit:null]', "{'name':'battery','value':'90'}",
                 '{"name":"lock","dataType":"ENUM","values":["locked","unlocked"],"currentValue":"locked"}', 'the name: battery has value: 90',
                 '[name:switch, value:on] authMode=away']
    }

    @Unroll
    def "a comparison is not a value: #text"() {
        expect:
        script._bugReportScrubSecrets(text) == text

        where:
        text << ['if (pin == 1234)', 'lockCodes == null', 'lockCodes==null', 'pin != 1234', 'token === null', 'password == saved']
    }

    @Unroll
    def "a lock's lockCodes value is redacted whole (#label)"() {
        given: 'each user code sits under a bare "code" key, which no other rule takes'
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then: 'the key and the text after the value survive'
        result.report.contains(expected)
        secrets.every { !result.report.contains(it) }

        where:
        label            | payload                                                                                                   | secrets                  | expected
        'raw'            | 'lockCodes: {"1":{"name":"Front door","code":"1234"},"2":{"name":"Guest","code":"5678"}} then it jammed' | ['1234', '5678', 'Guest'] | 'lockCodes: <redacted> then it jammed'
        'JSON object'    | '{"lockCodes":{"1":{"name":"Front","code":"2345"}},"battery":90}'                                       | ['2345']                 | '{"lockCodes":<redacted>,"battery":90}'
        'quoted JSON'    | '"lockCodes":"{\\"1\\":{\\"name\\":\\"Front\\",\\"code\\":\\"3456\\"}}", "lock":"locked"'           | ['3456']                 | '"lockCodes":"<redacted>", "lock":"locked"'
        'escaped twice'  | '{\\"lockCodes\\":\\"{\\\\\\"1\\\\\\":{\\\\\\"code\\\\\\":\\\\\\"4567\\\\\\"}}\\",\\"lock\\":\\"locked\\"}' | ['4567']        | '{\\"lockCodes\\":\\"<redacted>\\",\\"lock\\":\\"locked\\"}'
        '= over lines'   | 'lockCodes={\n  "1": {"code": "5678"}\n}\nnext line'                                                     | ['5678']                 | 'lockCodes=<redacted>\nnext line'
        'open object'    | 'lockCodes: {"1":{"code":"6789"\n"2":{"code":"6790"'                                                    | ['6789', '6790']         | 'lockCodes: <redacted>'
        'nested deeper'  | 'lockCodes: {"a":{"b":{"c":{"code":"1111"}}},\n"2":{"code":"2222"}}\ntail'                               | ['1111', '2222']         | 'lockCodes: <redacted>\ntail'
        'a list'         | 'lockCodes=[1234,5678] next'                                                                              | ['1234', '5678']         | 'lockCodes=<redacted> next'
        'a spaced list'  | 'lockCodes=[1234, 5678] next'                                                                             | ['1234', '5678']         | 'lockCodes=<redacted> next'
        'a Groovy map'   | 'lockCodes: [1:[name:Front Door, code:1234], 2:[name:Guest, code:5678]] tail'                            | ['1234', '5678', 'Door'] | 'lockCodes: <redacted> tail'
        'list of objects'| 'lockCodes: [{"code":"1234"}, {"code":"5678"}] tail'                                                     | ['1234', '5678']         | 'lockCodes: <redacted> tail'
        'list nested deeper' | 'lockCodes: [[[[1234]]], 5678] tail'                                                                  | ['1234', '5678']         | 'lockCodes: <redacted> tail'
        'brace in a name'    | 'lockCodes: {"1":{"name":"}}","code":"1234"}} tail'                                                   | ['1234']                 | 'lockCodes: <redacted> tail'
        'bracket in a name'  | 'lockCodes: [{"name":"a]b","code":"5678"}] tail'                                                      | ['5678']                 | 'lockCodes: <redacted> tail'
        'escaped brace in a name' | '{\\"lockCodes\\":{\\"1\\":{\\"name\\":\\"}}\\",\\"code\\":\\"1234\\"}}} tail'                 | ['1234']                 | '{\\"lockCodes\\":<redacted>} tail'
        'escaped quote in an escaped name' | 'lockCodes: {\\"1\\":{\\"name\\":\\"x\\\\\\"}}y\\",\\"code\\":\\"1234\\"}} tail' | ['1234'] | 'lockCodes: <redacted> tail'
        'escaped quote, escaped twice' | 'lockCodes: {\\\\\\"1\\\\\\":{\\\\\\"name\\\\\\":\\\\\\"x\\\\\\\\\\\\\\"}}y\\\\\\",\\\\\\"code\\\\\\":\\\\\\"1234\\\\\\"}} tail' | ['1234'] | 'lockCodes: <redacted> tail'
        'two escaped quotes in a name' | 'lockCodes: {\\"1\\":{\\"name\\":\\"x\\\\\\"}}y\\\\\\"}}\\",\\"code\\":\\"1234\\"}} tail' | ['1234'] | 'lockCodes: <redacted> tail'
        'name ending in a backslash' | 'lockCodes: {\\"1\\":{\\"name\\":\\"}}x\\\\\\\\\\",\\"code\\":\\"1234\\"}} and {"code": 404}' | ['1234'] | 'lockCodes: <redacted> and {"code": 404}'
        'single-quoted brace' | "lockCodes: {'1':{'name':'}}','code':'1234'}} tail"                                               | ['1234']                 | 'lockCodes: <redacted> tail'
        'apostrophes in names' | "lockCodes: {1={name=O'Brien, code=1234}, 2={name=D'Arcy, code=5678}} tail"                      | ['1234', '5678']         | 'lockCodes: <redacted> tail'
        'a bare value'   | 'lockCodes: abc123 next'                                                                                  | ['abc123']               | 'lockCodes: <redacted> next'
        'object on the next line' | 'lockCodes:\n{"1":{"name":"Front","code":"1234"}} tail'                                  | ['1234', 'Front']        | 'lockCodes:\n<redacted> tail'
        'string on the next line' | '"lockCodes":\r\n  "{\\"1\\":{\\"code\\":\\"1234\\"}}", "lock":"locked"'                | ['1234']                 | '  "<redacted>", "lock":"locked"'
        'value on the next line' | 'lockCodes:\n  1234,5678 tail'                                                           | ['1234', '5678']         | 'lockCodes:\n  <redacted> tail'
        'value under a spaced key'    | 'lock codes:\n  1234,5678 tail'                              | ['1234', '5678']         | 'lock codes:\n  <redacted> tail'
        'value under a hyphened key'  | 'lock-codes:\n  1234,5678 tail'                              | ['1234', '5678']         | 'lock-codes:\n  <redacted> tail'
        'value after a lone CR'       | 'lockCodes:\r1234 tail'                                     | ['1234']                 | 'lockCodes:\r<redacted> tail'
        'spaced key, lone CR'         | 'lock codes:\r1234,5678 tail'                               | ['1234', '5678']         | 'lock codes:\r<redacted> tail'
        'hyphened key, lone CR'       | 'lock-codes:\r1234,5678 tail'                               | ['1234', '5678']         | 'lock-codes:\r<redacted> tail'
        'open setCode call, lone CR'  | 'setCode(1, "48,fakeCr1\rnext line, kept'                    | ['fakeCr1']              | 'setCode(1, "<redacted>\rnext line, kept'
        'open setCode JSON, lone CR'  | '{"command":"setCode","parameters":[1,"48,fakeCr2\rnext line' | ['fakeCr2']             | '[1,"<redacted>\rnext line'
        'open lockCodes, lone CR'     | 'lockCodes:"12,fakeCr3\rnext line'                          | ['fakeCr3']              | 'lockCodes:"<redacted>\rnext line'
        'open device row, lone CR'    | '{"name":"pin","value":"12 fakeCr4\rnext line'              | ['fakeCr4']              | '"value":"<redacted>\rnext line'
        'two spaces in the key'       | 'lock  codes: {"1":{"code":"1234"}} tail'                    | ['1234']                 | 'lock  codes: <redacted> tail'
        'key as words'   | 'lock codes: {"1":{"name":"Front","code":"1234"}} tail'                                           | ['1234', 'Front']        | 'lock codes: <redacted> tail'
        'code elsewhere' | 'lockCodes: {"1":{"code":"7890"}} and the reply {"code": 404}'                                         | ['7890']                 | 'lockCodes: <redacted> and the reply {"code": 404}'
    }

    @Unroll
    def "every code in a pasted list is redacted: #payload"() {
        expect: 'the key, the words after the list and a number that is no code survive'
        script._bugReportScrubSecrets(payload) == expected

        where:
        payload                                              | expected
        'lock codes:\n  1234, 5678 tail'                     | 'lock codes:\n  <redacted> tail'
        'lockCodes: 1234, 5678; 9012 tail'                   | 'lockCodes: <redacted> tail'
        'lock codes: 1234 5678 and 9012 tail'                | 'lock codes: <redacted> tail'
        'lock codes:\n1234\n5678\ntail'                      | 'lock codes:\n<redacted>\ntail'
        'lock codes:\n- 1234\n- 5678\ntail'                  | 'lock codes:\n<redacted>\ntail'
        'lock codes:\n1. 1234\n2. 5678\n3. Reboot'           | 'lock codes:\n<redacted>\n3. Reboot'
        'lock codes:\r1234\r5678\rtail'                      | 'lock codes:\r<redacted>\rtail'
        'pin: 1234,\r5678 tail'                              | 'pin: <redacted> tail'
        'lockCodes: 1: 1234, 2: 5678 tail'                   | 'lockCodes: <redacted> tail'
        'user codes: 1=1234, 2=5678 tail'                    | 'user codes: <redacted> tail'
        'pin:\n1234, 5678 tail'                              | 'pin:\n<redacted> tail'
        'PIN: 1234, 5678 and 9012 tail'                      | 'PIN: <redacted> tail'
        'pins: 1234 5678 tail'                               | 'pins: <redacted> tail'
        'passcodes: 1234, 5678 tail'                         | 'passcodes: <redacted> tail'
        '{"pins":["1234","5678"],"battery":90}'              | '{"pins":<redacted>,"battery":90}'
        '{"userCodes":{"1":{"code":"1234"}},"battery":90}'   | '{"userCodes":<redacted>,"battery":90}'
        'PIN: 1234 500 errors, then 404'                     | 'PIN: <redacted> errors, then 404'
        'PIN: 1234, 2026-12-15 08:00'                        | 'PIN: <redacted>, 2026-12-15 08:00'
        'lock codes: 1234\n2026-12-15 08:00 jammed'          | 'lock codes: <redacted>\n2026-12-15 08:00 jammed'
        'lock codes: 1234, then 404'                         | 'lock codes: <redacted>, then 404'
    }

    @Unroll
    def "a lock code or PIN in a device attribute row is redacted (#label)"() {
        given: 'a pasted device read prints each attribute as a {name, dataType, value} row'
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(expected)
        secrets.every { !result.report.contains(it) }

        where:
        label               | payload                                                                                                                  | secrets  | expected
        'plain'             | '{"name":"lockCodes","dataType":"JSON_OBJECT","value":"{\\"1\\":{\\"name\\":\\"Front\\",\\"code\\":\\"1234\\"}}"}'      | ['1234'] | '{"name":"lockCodes","dataType":"JSON_OBJECT","value":"<redacted>"}'
        'escaped'           | '{\\"name\\":\\"lockCodes\\",\\"dataType\\":\\"JSON_OBJECT\\",\\"value\\":\\"{\\\\\\"1\\\\\\":{\\\\\\"code\\\\\\":\\\\\\"2345\\\\\\"}}\\"}' | ['2345'] | '{\\"name\\":\\"lockCodes\\",\\"dataType\\":\\"JSON_OBJECT\\",\\"value\\":\\"<redacted>\\"}'
        'pin'               | '{"name":"pin","value":"1357"}'                                                                                          | ['1357'] | '{"name":"pin","value":"<redacted>"}'
        'value before name' | '{"value":"{\\"1\\":{\\"code\\":\\"4567\\"}}","dataType":"JSON_OBJECT","name":"lockCodes"}'                               | ['4567'] | '{"value":"<redacted>","dataType":"JSON_OBJECT","name":"lockCodes"}'
        'numeric current'   | '{"name":"lockCode","currentValue":5678}'                                                                                | ['5678'] | '{"name":"lockCode","currentValue":<redacted>}'
        'next to a switch'  | '{"name":"switch","value":"on"},{"name":"passcode","value":"2468"}'                                                     | ['2468'] | '{"name":"switch","value":"on"},{"name":"passcode","value":"<redacted>"}'
        'compound code'     | '{"name":"userCode","value":"5521"}'                                                                                     | ['5521'] | '{"name":"userCode","value":"<redacted>"}'
        'snake pin'         | '{"name":"master_pin","value":"5522"}'                                                                                   | ['5522'] | '{"name":"master_pin","value":"<redacted>"}'
        'name, newline, value' | '{"name":"pin",\n"value":"1357"}'                                                                                    | ['1357'] | '{"name":"pin",\n"value":"<redacted>"}'
        'value, newline, name' | '{"value":"1358",\n "name":"pin"}'                                                                                   | ['1358'] | '{"value":"<redacted>",\n "name":"pin"}'
        'ends in a backslash'  | '{"name":"pin","value":"ab\\\\"},{"name":"lockCode","value":"1359"}'                                                 | ['1359'] | '{"name":"pin","value":"<redacted>"},{"name":"lockCode","value":"<redacted>"}'
        'escaped, backslash'   | '{\\"name\\":\\"pin\\",\\"value\\":\\"ab\\\\\\\\\\"},{\\"name\\":\\"lockCode\\",\\"value\\":\\"1360\\"}' | ['1360'] | '{\\"name\\":\\"lockCode\\",\\"value\\":\\"<redacted>\\"}'
        'backslash, value first' | '{"name":"pin","value":"ab\\\\"},{"value":"1361","name":"lockCode"}'                                               | ['1361'] | '{"value":"<redacted>","name":"lockCode"}'
    }

    @Unroll
    def "a plain key=word stays, while auth and sig take any value: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then:
        result.report.contains(expected)
        !result.report.contains(secret)

        where:
        payload                          | secret          | expected
        'key=abc123'                     | 'abc123'        | 'key=<redacted>'
        'sig=Zx9fakeSig'                 | 'Zx9fakeSig'    | 'sig=<redacted>'
        'auth=fakebob'                   | 'fakebob'       | 'auth=<redacted>'
        'sig=fakesig tail'               | 'fakesig'       | 'sig=<redacted> tail'
        'signature=fakesign,mode=on'     | 'fakesign'      | 'signature=<redacted>'
        'auth=fake.Auth'                 | 'fake.Auth'     | 'auth=<redacted>'
        'signature=fake_Sig'             | 'fake_Sig'      | 'signature=<redacted>'
        'key=abcdefghijklmnopq'          | 'abcdefghijklmnopq' | 'key=<redacted>'
        '/x?key=fakeK1&mode=on'          | 'fakeK1'        | '/x?key=<redacted>&mode=on'
        // A short value with a mark inside it is no plain word.
        'key=fakeK-wd tail'              | 'fakeK-wd'      | 'key=<redacted> tail'
        '/x?key=ab!cd&mode=on'           | 'ab!cd'         | '/x?key=<redacted>&mode=on'
        'key=me@x'                       | 'me@x'          | 'key=<redacted>'
        // Nor is one that ends in a mark no sentence or markup puts there.
        'key=fakepwa@ tail'              | 'fakepwa'       | 'key=<redacted> tail'
        '/x?key=fakepwb$&mode=on'        | 'fakepwb'       | '/x?key=<redacted>&mode=on'
        'key=fakepwc%,deviceId=5'        | 'fakepwc'       | 'key=<redacted>'
        'key=fakepwd-'                   | 'fakepwd'       | 'key=<redacted>'
        // Nor is a plain word with more value glued on by a comma or semicolon.
        'key=status,def123 tail'         | 'def123'        | 'key=<redacted> tail'
        'key=status;def124&mode=on'      | 'def124'        | 'key=<redacted>&mode=on'
        'key=status.,def125'             | 'def125'        | 'key=<redacted>'
        // auth and the signature names take any value; a plain key=word stays.
        '/x?auth=secretword&mode=on'     | 'secretword'    | '/x?auth=<redacted>&mode=on'
        '/x?mode=on&sig=secretword'      | 'secretword'    | '/x?mode=on&sig=<redacted>'
    }

    @Unroll
    def "a camelCase key that is not a credential is left alone: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then: 'only a secret name redacts; a key, a word ending in one, or prose naming one survives'
        result.report.contains(payload)
        !result.report.contains('<redacted>')

        where:
        payload << [
            'deviceKey=abc123',
            '{"sortKey":"label"}',
            'monkey=banana',
            'the accessToken was missing from the request',
            'Unknown argument(s): clientSecret, peerToken',
            'tokenizer=fast',
            'includeToken=true',
            'refreshSecret=true&x=1',
            'hasStoredPassword:false, wifiPassword: null',
            'X-Client-Secret: false',
        ]
    }

    @Unroll
    def "a flag, a null field or a password under six characters is left alone: #payload"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: payload]))

        then: 'a flag or null field holds no credential, and hiding it hides what the call asked for'
        result.report.contains(payload)
        !result.report.contains('<redacted>')

        where:
        payload << [
            // Every row but `wifiPassword: short` is kept only by the flag exemption.
            'wifi_password=null',
            'client_secret=false',
            '{wifiPassword:null,status:401}',
            '{includeToken=true, status=401}',
            'called with includeToken=true, got 401',
            // Its counterpart `password: true, hunter2` (comma then space) leaks hunter2 by the same
            // rule; that is accepted, so do not "fix" one side without the other.
            'hasStoredPassword: false, then retried',
            'includeToken=true,',
            'flags includeToken=true; next',
            '{includeToken: true,responseStatusCode=401}',
            '{includeToken: true,responseStatusCode:4011}',
            // A next field's value may be quoted; only bare padding ends a credential.
            'includeToken=true,status="401"',
            "includeToken=true,status='ok'",
            'wifiPassword: short',
            'X-Client-Secret: true',
        ]
    }

    @Unroll
    def "a loose row with no key to end it is scrubbed on a small stack: #shape"() {
        given: 'the hub runs a request on a small thread stack, and a debug log line scrubs the whole response'
        String text = head + ('x; ' * 85) + ' then token=s3cretQ9 here'
        String out = null
        Throwable failed = null

        when: 'a lazy gap read as a group recursed once per character and overflowed a hub tool guide section'
        def worker = new Thread(null, { try { out = script._bugReportScrubSecrets(text) } catch (Throwable t) { failed = t } } as Runnable, 'small-stack', 128L * 1024)
        worker.start()
        worker.join()

        then:
        failed == null
        out.endsWith('token=<redacted> here')

        where:
        shape                 | head
        'name first'          | 'name:.'
        'value first'         | "value:a, 'name'"
    }

    @Unroll
    def "a long run of key-like characters is scrubbed in linear time: #shape"() {
        given:
        String text = (unit * (60000 / unit.size())) + tail + ' then token=s3cretQ9 here'

        // Warm up class loading and the JIT first, so elapsed measures the scan, not start-up.
        script._bugReportScrubSecrets('warm-up token=abc')

        when: 'an unbounded prefix rescanned a dotted run from every dot (tens of seconds), a repeated hyphen group overflowed the stack, and each failed test at one spot scanned the rest of the text'
        long started = System.currentTimeMillis()
        String out = script._bugReportScrubSecrets(text)
        long elapsed = System.currentTimeMillis() - started

        then:
        elapsed < 5000
        out.endsWith('token=<redacted> here')

        where:
        shape                         | unit                              | tail
        'dotted'                      | 'a.'                              | ''
        'hyphenated'                  | 'a-'                              | ''
        'underscore (already fast)'   | 'x_'                              | ''
        'one X- header name'          | 'X-a-'                            | ''
        'many X- header names'        | ' X-a'                            | ''
        'dotted scheme to a URL'      | 'a.'                              | '://u:p@h'
        'plus scheme to a URL'        | 'a+'                              | '://u:p@h'
        'pin= repeats'                | 'pin='                            | ''
        'token = repeats'             | 'token = '                        | ''
        'device rows'                 | '{"name":"switch","value":"on"},' | ''
        'row names with no value'     | '"name":"pin",'                   | ''
        'row values with no name'     | '"value":"1",'                    | ''
        'lockCodes lists'             | 'lockCodes:[1],'                  | ''
        'setCode calls'               | 'setCode(1,'                      | ''
        'setCode commands'            | '"command":"setCode",'            | ''
        'setCode parameters'          | '"parameters":[1,'                | ''
        'compound Pin heads'          | 'aP'                              | ''
        'code keys'                   | 'userCode='                       | ''
        'passcode fragments'          | 'passcode=#'                      | ''
        'unquoted map values'         | 'value:x '                        | ''
        'unquoted map values, tight'  | 'value:'                          | 'x'
        'nested names with a colon'   | 'pw:'                             | ''
        'form passwords'              | 'user=b&password='                | ''
        'setCode lists'               | 'setCode [1,'                     | ''
        'quoted setCode calls'        | 'setCode(1,"4,'                   | '\n'
        'quoted setCode parameters'   | '"parameters":[1,"4,'             | '\n'
        'quoted setCode apostrophes'  | '"parameters":[1,\'4,'            | '\n'
        'query fragments'             | '/x?key=a#b '                     | ''
        'queries'                     | '?a=1&token='                     | ''
        'code words'                  | 'userpin'                         | ''
        'URL passwords'               | 'a://u:p@'                        | ''
        'nested short passwords'      | 'pw='                             | ''
        'one password each'           | 'pw=x '                           | ''
        'password colons'             | 'password: '                      | ''
        'unclosed quoted passwords'   | 'password="'                      | ''
        'setCode backslashes'         | '\\'                            | 'setCode(1,' + ('\\' * 10000) + 'x)'
        'lockCodes over lines'        | 'lockCodes:\n'                   | ''
        'spaced lock codes'           | 'lock codes:'                     | ''
        'spaces in a lock code key'   | 'lock   '                         | ''
        'one run of spaces'           | ' '                               | ''
        'pins over lines'             | 'pin:\n'                          | ''
        'a list of lock codes'        | 'lock codes: 1234, '                | ''
        'one long list of codes'      | '1234, '                            | 'lock codes: ' + ('1234, ' * 8000) + 'x'
        'lock codes on their own lines' | '1. 1234\n'                       | 'lock codes:\n' + ('1. 1234\n' * 6000)
        'pin lists'                   | 'pins:["a"],'                     | ''
        'open quoted PINs'            | 'pin="a'                          | ''
        'query signatures'            | '?sig=a&auth='                    | ''
        'placeholders'                | 'password=<redacted>'             | ''
        'codes with a tail'           | '1234#a, '                        | 'lock codes: ' + ('1234#a, ' * 6000) + 'x'
        'pins with a tail'            | 'pin:\n1234#'                     | ''
        'question marks'              | 'q=?'                             | ''
        'keys before line breaks'     | '"password"\n'                    | ''
        'one run of line breaks'      | '\n'                              | ''
        'a key before line breaks'    | '\n'                              | '"password"' + ('\n' * 20000) + 'x'
    }

    @Unroll
    def "a long quoted value is scrubbed without exhausting the stack: #shape"() {
        when:
        String out = script._bugReportScrubSecrets(text)

        then:
        out == expected

        where:
        shape          | text                                                       | expected
        'quoted'       | 'password="' + ('a' * 20000) + '" here'                    | 'password="<redacted>" here'
        'escaped JSON' | '{\\"clientSecret\\":\\"' + ('a' * 20000) + '\\"}'          | '{\\"clientSecret\\":\\"<redacted>\\"}'
        'lockCodes'    | 'lockCodes:"' + ('a' * 20000) + '" next'                   | 'lockCodes:"<redacted>" next'
        'lockCodes object' | 'lockCodes: {"1":{"code":"' + ('a' * 20000) + '"}}'    | 'lockCodes: <redacted>'
        'device row'   | '{"name":"lockCodes","value":"' + ('a' * 20000) + '"}'     | '{"name":"lockCodes","value":"<redacted>"}'
        'lockCodes escaped name' | 'lockCodes: {\\"1\\":\\"' + ('a' * 20000) + '\\"} next' | 'lockCodes: <redacted> next'
        'lockCodes escaped quotes' | 'lockCodes: {' + ('\\"x\\\\\\"y\\",' * 4000) + '} next'  | 'lockCodes: <redacted> next'
        'lockCodes list' | 'lockCodes: ["' + ('a' * 20000) + '"] next'             | 'lockCodes: <redacted> next'
        'lockCodes bare list' | 'lockCodes: [' + ('a' * 20000) + '] next'           | 'lockCodes: <redacted> next'
        'setCode code' | '{"command":"setCode","parameters":[1,"' + ('a' * 20000) + '"]}' | '{"command":"setCode","parameters":[1,"<redacted>"]}'
        'setCode call' | 'setCode(1, "' + ('4,\\"' * 5000) + '", Bob)'            | 'setCode(1, "<redacted>", Bob)'
        'row name'     | '{"name":"' + ('a_' * 10000) + 'b","value":"on"}'          | '{"name":"' + ('a_' * 10000) + 'b","value":"on"}'
        'PIN'          | 'pin="1' + ('a' * 20000) + '" here'                        | 'pin="<redacted>" here'
        'PIN digit last' | 'pin="' + ('a ' * 10000) + '1" here'                    | 'pin="<redacted>" here'
        'URL password' | 'https://u:' + ('a' * 20000) + '@h/x'                      | 'https://u:<redacted>@h/x'
    }

    def "a cookie header ends at the closing quote, so the command around it survives"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def pasted = "curl -H 'Cookie: HUBSESSION=abc123DEF456' http://h/x?limit=1"

        when:
        def result = script.toolGenerateBugReport(baseArgs([clientLogs: pasted]))

        then: 'a redaction running to end-of-line would swallow the URL that shows what was called'
        result.report.contains("curl -H 'Cookie: <redacted>' http://h/x?limit=1")
        !result.report.contains('HUBSESSION')
    }

    def "a credential pasted into a prose field is redacted too"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([actual: 'the call to ?access_token=abc 401d']))

        then: 'the prose fields reach the same public tracker as the pasted sections'
        result.report.contains('access_token=<redacted>')
        !result.report.contains('access_token=abc')
    }

    def "title, expected and actual are required"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        script.toolGenerateBugReport(baseArgs([expected: '  ']))

        then:
        def e = thrown(IllegalArgumentException)
        e.message == 'title, expected and actual are required'
    }

    def "a library marker pasted into a prose field survives while the template carries none"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def pasted = 'it printed // library marker mcp.McpDebugLoggingLib, line 9'

        when:
        def result = script.toolGenerateBugReport(baseArgs([actual: pasted]))

        then: 'the marker strip runs over the server-authored halves only'
        result.report.contains(pasted)
        result.report.count('library marker') == 1
    }

    def "a library marker inside an embedded log entry survives into the report"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([logEntry(message: 'boom // library marker mcp.McpDebugLoggingLib, line 417')])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the log block is hub evidence, so it is concatenated unstripped'
        result.report.contains('boom // library marker mcp.McpDebugLoggingLib, line 417')
        result.report.count('library marker') == 1
    }

    def "an agent-supplied llmClient carrying a heading is flattened onto one line"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([llmClient: 'Claude Code\n## Environment']))

        then: 'an agent-supplied field lands in a markdown bullet, so it cannot open a section'
        result.report.contains('- **LLM / client:** Claude Code ## Environment')
        result.report.readLines().count { it == '## Environment' } == 1
    }

    @Unroll
    def "a ruleId whose lookup fails is flattened and scrubbed (#label)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        String ruleId = '42\n## Forged token=fakeRule1'
        if (thrown) childAppsList << new Expando(id: ruleId, getRuleData: { -> throw new IllegalStateException("no rule: ${ruleId}") })

        when:
        def result = script.toolGenerateBugReport(baseArgs([ruleId: ruleId, privacyMode: 'public']))

        then:
        result.report.contains('- **Rule ID:** 42 ## Forged token=<redacted>\n')
        !result.report.contains('\n## Forged')
        !result.report.contains('fakeRule1')

        where:
        label       | thrown
        'not found' | false
        'throws'    | true
    }

    def "a settings snapshot that throws renders one unavailable line instead of failing the report"() {
        given: 'log level debug keeps preflight off the same getter, so only the snapshot sees it fail'
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.mcpLogLevel = 'debug'
        script.metaClass.getHiddenToolNames = { -> throw new IllegalStateException('boom') }

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'a report that loses the toggle snapshot is still worth filing'
        result.success == true
        result.report.contains('- **Settings:** unavailable (IllegalStateException: boom)')
        !result.report.contains('- **Read tools:**')
    }

    def "preflight names the withheld error/warn block when raw logs are off"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([includeRawLogs: false]))

        then:
        result.preflight.any { it.contains('error/warn withheld: includeRawLogs=false') }
        !result.preflight.any { it.contains('error/warn already attached') }
    }

    def "preflight names public mode when that is what withheld the error/warn block"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when: 'public mode is what turned raw logs off, so includeRawLogs=false is not the lever'
        def result = script.toolGenerateBugReport(baseArgs([privacyMode: 'public']))

        then:
        result.preflight.any { it.contains('error/warn withheld in public mode') }
        !result.preflight.any { it.contains('includeRawLogs=false') }
    }

    def "a private-mode withheld section steers at includeRawLogs, not privacyMode"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            includeRawLogs    : false,
            verbatimToolCalls : 'call A\ncall B',
        ]))

        then: "privacyMode='private' is advice this caller already took"
        result.report.contains('## Verbatim Tool Calls\n_2 line(s) omitted -- pass includeRawLogs=true._')
        result.report.contains('## Recent Error/Warning Logs\n_No relevant errors logged (raw text omitted)._')
        !result.report.contains("privacyMode='private'")
    }

    def "a sentinel pasted into verbatimToolCalls is not treated as the client-log slot"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            verbatimToolCalls : 'payload mentions @@MCP_CLIENTLOGS@@ literally',
            clientLogs        : 'real client log line',
        ]))

        then: 'the two sections land once each, in order, and the pasted text survives verbatim'
        result.report.contains('payload mentions @@MCP_CLIENTLOGS@@ literally')
        result.report.count('## Client-Side Logs') == 1
        result.report.count('real client log line') == 1
        result.report.indexOf('## Verbatim Tool Calls') < result.report.indexOf('## Client-Side Logs')
    }

    def "public mode withholds both pasted sections and names how much was held back"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs([
            privacyMode       : 'public',
            verbatimToolCalls : 'call A\ncall B',
            clientLogs        : 'a single log line',
        ]))

        then:
        result.report.contains('## Verbatim Tool Calls\n_2 line(s) omitted in public mode')
        result.report.contains('## Client-Side Logs\n_1 line(s) omitted in public mode')
        !result.report.contains('call A')
        !result.report.contains('a single log line')
        result.report.contains("re-run with privacyMode='private'")
        !result.report.contains('includeRawLogs=true')
    }

    def "a library marker pasted into verbatimToolCalls survives into the report"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        def pasted = 'ERROR: foo // library marker mcp.McpDebugLoggingLib, line 417'

        when:
        def result = script.toolGenerateBugReport(baseArgs([verbatimToolCalls: pasted]))

        then: 'the marker strip cleans the template, never the evidence pasted into it'
        result.report.contains(pasted)
    }

    // ---------- identity read failure ----------

    def "a credential quoted by the identity read error never reaches the report or the asks"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClientReadFailure('IllegalStateException: parse failed near access_token=SECRETX1 in body')

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        !result.report.contains('SECRETX1')
        result.report.contains('access_token=<redacted>')
        result.missingContext.every { !it.ask.contains('SECRETX1') }
        result.missingContext.find { it.field == 'llmClient' }.ask.contains('access_token=<redacted>')
    }

    def "an unreadable identity is reported as unavailable rather than as an unnamed client"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        seedClientReadFailure('IllegalStateException: boom')

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'a read failure and a silent client are different diagnoses'
        result.report.contains('- **Client (MCP self-report):** unavailable (server-side identity read failed: IllegalStateException')
        result.report.contains('- **Protocol version:** unavailable (server-side identity read failed: IllegalStateException')

        and:
        def ask = result.missingContext.find { it.field == 'llmClient' }.ask
        ask.contains('the server could not read the client identity (IllegalStateException')
    }

    // ---------- effective settings ----------

    def "a numeric setting the accessor overrides prints the effective value and names the raw one"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.loopGuardMax = 0

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'a report showing only the raw 0 would explain the wrong behaviour'
        result.report.contains('- **Loop guard max executions:** 30 (configured 0)')
        result.report.contains('- **Cloud-relay budget (ms):** 6000 (default)')
    }

    def "the engine line reports the resolved mode alongside the raw toggle"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the toggle is off by default yet the read custom_* tools are still served'
        result.report.contains('- **Legacy custom rule engine:** readonly (toggle unset)')
    }

    def "the settings section names the tools actually hidden from this client"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.disabled_tools = ['hub_list_devices']

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the deny list is the input; what the client cannot see is the symptom'
        def line = result.report.readLines().find { it.startsWith('- **Tools hidden from this client:**') }
        line != null
        line.contains('hub_list_devices')
    }

    def "preflight points at the app settings when hub_set_log_level is hidden from the client"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.disabled_tools = ['hub_set_log_level']

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'telling an agent to call a tool it cannot see is a dead end'
        result.preflight[0].contains('hub_set_log_level is not available to this client')
        result.preflight[0].contains("ask the user to raise it in the app's settings")
        !result.preflight[0].contains("hub_set_log_level(level='debug')")
    }

    // ---------- wrap edge cases ----------

    def "_bugReportWrap collapses a space run straddling the break into one line break"() {
        given: 'the run spans the wrap column, so both halves of it sit at a boundary'
        def line = ('x' * 98) + (' ' * 5) + ('y' * 20)

        when:
        def wrapped = script._bugReportWrap(line)

        then: 'one break, no blank line, no trailing space, no leading space'
        wrapped == ('x' * 98) + '\n' + ('y' * 20)
    }

    def "_bugReportWrap wraps CRLF input at the same column as LF"() {
        given:
        def body = ('alpha ' * 30).trim()

        expect:
        script._bugReportWrap(body + '\r\n' + body) == script._bugReportWrap(body + '\n' + body)
        !script._bugReportWrap(body + '\r\n' + body).contains('\r')
    }

    def "_bugReportWrap leaves a markdown table row unwrapped"() {
        given:
        def row = '| ' + ('cell | ' * 30)

        expect:
        row.length() > 100
        script._bugReportWrap(row) == row
    }

    def "the settings snapshot prints the capped captured-state limit next to the configured one"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        sharedLocation.hub = new TestHub()
        seedLogs([])
        settingsMap.maxCapturedStates = 500

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then: 'the engine caps at 100, so the raw value alone would explain the wrong behaviour'
        result.report.contains('- **Max captured states:** 100 (configured 500)')
    }

    // ---------- response-size recovery hint ----------

    def "the response-too-large hint for hub_report_issue names the fields to shrink"() {
        expect:
        def hint = script._responseTooLargeSuggestion('hub_report_issue')
        hint.contains('includeRawLogs')
        hint.contains('verbatimToolCalls')
        hint.contains('clientLogs')
        // logWindowSeconds only narrows a SCOPED report, so it is no lever on an oversized one.
        !hint.contains('logWindowSeconds')
    }

    // ---------- app-update flag is derived live, never the stored boolean ----------

    def "bug report omits updateAvailable when the stored flag is stale, surfaces it when a newer version is known"() {
        given:
        sharedLocation.hub = new TestHub()
        seedLogs([])
        stateMap.updateCheck = [latestVersion: "0.0.1", updateAvailable: true]   // older than installed, stale true

        when:
        def result = script.toolGenerateBugReport(baseArgs())

        then:
        !result.containsKey('updateAvailable')

        when: "the update check records a genuinely newer version"
        script.handleUpdateCheckResponse([status: 200, data: '{"version":"999.0.0"}'], null)
        def result2 = script.toolGenerateBugReport(baseArgs())

        then:
        result2.updateAvailable == "999.0.0"
    }

}
