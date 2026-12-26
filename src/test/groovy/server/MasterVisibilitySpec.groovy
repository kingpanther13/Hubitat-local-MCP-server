package server

import support.ToolSpecBase

/**
 * The two universal masters (issue #113) feed getHiddenToolNames(), which drives
 * the gateway catalog: a master turned OFF removes its whole class of tools, drops
 * pure-class gateways entirely, and flips a mixed gateway's read-only annotation.
 */
class MasterVisibilitySpec extends ToolSpecBase {

    def "Read master OFF hides every read tool from the gateway catalog and collapses pure-read gateways"() {
        given:
        settingsMap.enableRead = false
        settingsMap.enableWrite = true
        settingsMap.useGateways = true

        when:
        def tools = script.getToolDefinitions()
        def names = tools*.name

        then: "pure-read gateways drop entirely; a read base tool is gone"
        !names.contains("hub_read_devices")
        !names.contains("hub_list_modes")
        and: "a write-bearing gateway remains"
        names.contains("hub_manage_destructive_ops")
    }

    def "Write master OFF hides every write tool and flips a mixed gateway to read-only annotation"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = false
        settingsMap.useGateways = true

        when:
        def tools = script.getToolDefinitions()
        def rooms = tools.find { it.name == "hub_manage_rooms" }

        then: "the mixed rooms gateway still shows (it has reads) and is now read-only"
        rooms != null
        rooms.annotations.readOnlyHint == true
        and: "a write-only gateway drops"
        !(tools*.name.contains("hub_manage_destructive_ops"))
    }

    def "Write master OFF hides hub_set_native_app like every write tool, and keeps hub_set_rule for its read operation"() {
        given:
        settingsMap.enableRead = true
        settingsMap.enableWrite = false

        expect:
        script.getHiddenToolNames().contains('hub_set_native_app')
        !script.getHiddenToolNames().contains('hub_set_rule')
        script.getHiddenToolNames().contains('hub_delete_native_app')
    }

    def "both masters ON (default) -- full catalog of 35 in the default config"() {
        given:
        settingsMap.remove('enableRead')
        settingsMap.remove('enableWrite')
        settingsMap.useGateways = true

        expect:
        script.getToolDefinitions().size() == 35
    }

    // Any of these words on a served surface means the legacy engine leaked into its hidden state.
    private static final List LEGACY_WORDS = ['custom_rule', 'custom rule', 'custom-rule', 'custom-engine', 'captured_state',
                                              'rule-engine', 'rule_engine', 'ruleVariables', 'maxCapturedStates', 'CustomRule', 'LEGACY]]']

    private static List legacyWordsIn(String text) { LEGACY_WORDS.findAll { text.toLowerCase().contains(it.toLowerCase()) } }

    @spock.lang.Unroll
    def "both legacy toggles off: tools/list, gateway catalogs, search and overrides leave the engine out (useGateways=#useGateways, read=#read)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableRead = read
        settingsMap.enableDeveloperMode = true

        when:
        def listed = groovy.json.JsonOutput.toJson(script.getToolDefinitions())
        def catalogs = groovy.json.JsonOutput.toJson(script.getGatewayConfig().keySet().collect { script.handleGateway(it, null, null) })
        def corpus = groovy.json.JsonOutput.toJson(script.buildToolSearchCorpus())
        def overrides = groovy.json.JsonOutput.toJson(script.buildOverrideOptions())

        then:
        legacyWordsIn(listed) == []
        legacyWordsIn(catalogs) == []
        legacyWordsIn(corpus) == []
        legacyWordsIn(overrides) == []
        !script.getHiddenToolNames().any { script._isLegacyEngineTool(it) }

        where:
        useGateways | read
        true        | true
        false       | true
        true        | false
    }

    def "both legacy toggles off: the guide leaves out the rules section and every legacy line"() {
        when:
        def served = script._servedGuideSections()

        then:
        !served.containsKey('rules')
        served.collectEntries { key, text -> [(key): legacyWordsIn(text)] }.findAll { it.value } == [:]
        !script._resourceCatalog()*.uri.contains('hubitat://guide/rules')
        script.guideSubSectionLookup('performance_diagnostics').content.contains('**hub_call_gc (force JVM garbage collection):**\n')

        when: 'the hidden section is asked for by name'
        script.toolGetToolGuide('rules')

        then: 'it is an unknown section, refused like any other'
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('Unknown section: rules.')
    }

    @spock.lang.Unroll
    def "with #setting on, the guide serves the legacy text without its markers"() {
        given:
        settingsMap[setting] = true

        when:
        def served = script._servedGuideSections()

        then:
        served.rules.contains('hub_get_custom_rule')
        served.variables.contains('rule-engine variables')
        !served.values().any { it.contains('LEGACY]]') }

        where:
        setting << ['enableCustomRuleEngine', 'enableCustomRuleReadOnly']
    }

    @spock.lang.Unroll
    def "both legacy toggles off: #tool answers as an unknown tool (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool(tool, args)

        then:
        response.error.code == -32602
        response.error.message.contains("Unknown tool: ${tool}")

        where:
        [tool, args, useGateways] << [
            [['hub_get_custom_rule', [:]], ['hub_update_custom_rule', [ruleId: '1', enabled: false]],
             ['hub_create_custom_rule', [name: 'x']], ['hub_list_captured_states', [:]], ['hub_delete_captured_state', [:]],
             ['hub_manage_custom_rules', [tool: 'hub_get_custom_rule', args: [:]]]], [true, false]
        ].combinations().collect { it[0] + [it[1]] }
    }

    @spock.lang.Unroll
    def "#gateway does not know the hidden legacy tool #tool"() {
        given:
        settingsMap.useGateways = true

        when:
        def response = mcpDriver.callTool(gateway, [tool: tool, args: [:]])

        then:
        response.error.code == -32602
        response.error.message.contains("Unknown tool '${tool}' in ${gateway}")

        where:
        gateway                  | tool
        'hub_read_rules'         | 'hub_get_custom_rule'
        'hub_read_diagnostics'   | 'hub_list_captured_states'
        'hub_manage_diagnostics' | 'hub_delete_captured_state'
    }

    @spock.lang.Unroll
    def "#tool refuses the legacy ruleId argument while the engine is hidden (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool(tool, args + [ruleId: '5'])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("Unknown ${tool} argument: ruleId")

        where:
        tool               | args          | useGateways
        'hub_get_logs'     | [mode: 'mcp'] | true
        'hub_get_logs'     | [mode: 'mcp'] | false
        'hub_report_issue' | [title: 'x']  | true
        'hub_report_issue' | [title: 'x']  | false
    }

    @spock.lang.Unroll
    def "a 2026-07-28 client gets the unknown-tool answer for #tool before any gate (write=#write)"() {
        given: 'the best-practice gate as an install has it'
        settingsMap.enableMandatoryBPS = true
        settingsMap.enableWrite = write
        mcpDriver.pushHeaders(['MCP-Protocol-Version': '2026-07-28', 'Mcp-Method': 'tools/call', 'Mcp-Name': tool])
        mcpDriver.pushBody([jsonrpc: '2.0', id: 7, method: 'tools/call', params: [name: tool, arguments: [:]]])

        when:
        script.handleMcpRequest()
        def response = mcpDriver.parseResponseJson()

        then:
        response.error.code == -32602
        response.error.message.contains("Unknown tool: ${tool}")

        where:
        tool                       | write
        'hub_get_custom_rule'      | true
        'hub_get_custom_rule'      | false
        'hub_update_custom_rule'   | true
        'hub_manage_custom_rules'  | true
        'hub_list_captured_states' | true
        'hub_no_such_tool'         | true
    }

    def "a deny saved on a legacy name stays a picker option while the engine is hidden"() {
        given: 'the page saves only values it offers'
        settingsMap.disabled_tools = ['hub_delete_custom_rule', 'hub_call_gc']
        settingsMap.disabled_gateways = ['hub_manage_custom_rules']

        when:
        def options = script.buildOverrideOptions()

        then:
        options.tools.containsKey('hub_delete_custom_rule')
        !options.tools.containsKey('hub_create_custom_rule')
        options.gateways.containsKey('hub_manage_custom_rules')
    }

    def "flipping the read-only toggle switches the cached catalog both ways"() {
        given:
        settingsMap.useGateways = true
        def gateways = { script.getToolDefinitions()*.name as Set }

        expect:
        !gateways().contains('hub_manage_custom_rules')

        when:
        settingsMap.enableCustomRuleReadOnly = true
        def readOnly = script.getToolDefinitions().find { it.name == 'hub_manage_custom_rules' }

        then: 'the read-only mode this server had with the engine toggle off'
        readOnly.inputSchema.properties.tool.enum as Set == ['hub_get_custom_rule', 'hub_update_custom_rule', 'hub_test_custom_rule'] as Set
        script.toolSearchTools([query: 'dry run custom rule', maxResults: 5]).results*.tool.contains('hub_test_custom_rule')

        when:
        settingsMap.remove('enableCustomRuleReadOnly')

        then:
        !gateways().contains('hub_manage_custom_rules')
        !script.toolSearchTools([query: 'dry run custom rule', maxResults: 5]).results*.tool.contains('hub_test_custom_rule')
    }

    def "a client token granted a legacy tool does not list it while the engine is hidden"() {
        given:
        settingsMap.clientTools_1 = ['hub_get_custom_rule', 'hub_list_rules']

        expect:
        !script._clientAllowedTools('1').contains('hub_get_custom_rule')
        script._clientAllowedTools('1').contains('hub_list_rules')

        when:
        settingsMap.enableCustomRuleReadOnly = true

        then:
        script._clientAllowedTools('1').contains('hub_get_custom_rule')
    }

    @spock.lang.Unroll
    def "getCustomEngineMode is '#expected' for engine=#engine readOnly=#readOnly read=#read"() {
        given:
        settingsMap.enableCustomRuleReadOnly = readOnly
        if (engine == null) settingsMap.remove('enableCustomRuleEngine') else settingsMap.enableCustomRuleEngine = engine
        if (read == null) settingsMap.remove('enableRead') else settingsMap.enableRead = read

        expect: "engine ON => full; both toggles off => hidden; else readonly or off by the Read master"
        script.getCustomEngineMode() == expected

        where:
        engine | readOnly | read  || expected
        true   | false    | true  || "full"
        true   | true     | false || "full"
        false  | true     | true  || "readonly"
        null   | true     | null  || "readonly"
        false  | true     | false || "off"
        false  | false    | true  || "hidden"
        null   | null     | null  || "hidden"
        false  | false    | false || "hidden"
    }
}
