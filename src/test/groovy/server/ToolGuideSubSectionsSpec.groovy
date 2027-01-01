package server

import support.ToolSpecBase

/**
 * Each parent block must belong to exactly one discoverable sub-section. Also covers the section
 * argument checks (non-string and unknown sections are refused, direct and through dispatch) and the
 * order of the section enum.
 */
class ToolGuideSubSectionsSpec extends ToolSpecBase {

    private String headingOf(String block) {
        return block.split('\n', -1)[0].substring(4)
    }

    /** Sub-keys that own the parent's preamble -- declared with an empty prefix list. */
    private List preambleOwners(Map subs) {
        return subs.findAll { k, prefixes -> !prefixes }.keySet().toList()
    }

    def "every sub-section parent is a real section, and no sub-key collides with a section name"() {
        given:
        def sections = script._servedGuideSections()
        def subSections = script.getToolGuideSubSections()
        def allSubKeys = subSections.values().collectMany { it.keySet().toList() }

        expect: 'each parent key is served by getToolGuideSections()'
        (subSections.keySet() - sections.keySet()).isEmpty()

        and: 'sub-keys never shadow a section name -- toolGetToolGuide tries sections first, so a collision would make the sub-section unreachable'
        allSubKeys.findAll { sections.containsKey(it) } == []

        and: 'sub-keys are globally unique across parents (they share one flat namespace on the `section` parameter)'
        allSubKeys.size() == (allSubKeys as Set).size()
    }

    def "the split is lossless: every block of every parent is claimed by exactly one sub-key"() {
        given:
        def sections = script._servedGuideSections()
        def subSections = script.getToolGuideSubSections()

        when: 'walk each parent block-by-block and record every ownership defect'
        def problems = []
        subSections.each { parentKey, subs ->
            def owners = preambleOwners(subs)
            if (owners.size() != 1) {
                problems << "'${parentKey}' declares ${owners.size()} preamble sub-keys (empty prefix list) ${owners}; expected exactly 1"
                return
            }
            def claimed = subs.collectEntries { k, v -> [(k): 0] }
            script.guideSectionBlocks(sections[parentKey]).eachWithIndex { block, idx ->
                def label = idx == 0 ? 'preamble' : headingOf(block as String)
                def blockOwners = idx == 0
                    ? owners
                    : subs.findAll { k, prefixes -> prefixes.any { label.startsWith(it) } }.keySet().toList()
                if (blockOwners.size() != 1) {
                    problems << "'${parentKey}' block ${idx} (${label}) is claimed by ${blockOwners.size()} sub-keys ${blockOwners}; expected exactly 1"
                }
                blockOwners.each { claimed[it] = claimed[it] + 1 }
            }
            claimed.findAll { k, n -> n == 0 }.each { k, n ->
                problems << "sub-key '${k}' of '${parentKey}' claims no blocks -- stale prefixes after a heading rename?"
            }
        }

        then: 'no orphaned block, no double-claimed block, no dead sub-key'
        problems == []
    }

    def "each sub-section is materially smaller than its parent and stays well under the response cap"() {
        given:
        def sections = script._servedGuideSections()
        def subSections = script.getToolGuideSubSections()

        when:
        def problems = []
        subSections.each { parentKey, subs ->
            def parentLen = (sections[parentKey] as String).length()
            subs.keySet().each { subKey ->
                def len = (script.toolGetToolGuide(subKey).content as String).length()
                if (len >= parentLen) problems << "'${subKey}' (${len}) is not smaller than parent '${parentKey}' (${parentLen})"
                // The point of the split: the hub's JSON-RPC response cap is 128 KiB, and the
                // largest sub-section today is ~14 KB. Well before one nears the cap it should
                // be split again rather than paginated.
                if (len >= 40000) problems << "'${subKey}' is ${len} chars -- split it further before it nears the hub response cap"
            }
        }

        then:
        problems == []
    }

    def "each sub-key serves the block it is named for, and not a sibling's -- #subKey"() {
        // The losslessness test proves every block has exactly ONE owner; it cannot prove the owner
        // is the RIGHT one. Moving hub_update_app from _code to _system would keep
        // every structural assertion green while the library
        // pointers send callers to a sub-key that does not answer them. This is that check: one
        // sentinel it MUST carry, one a sibling owns that it MUST NOT.
        given:
        def content = script.toolGetToolGuide(subKey).content as String

        expect:
        content.contains(present)
        !content.contains(absent)

        where:
        subKey                          | present                                                       | absent
        'hub_admin_write_overview'      | '## Admin, System & Destructive Write Tools'                  | '### hub_list_modes'
        'hub_admin_write_destructive'   | '### Destructive Write Tools - Pre-Flight Checklist'          | '### hub_call_zwave'
        'hub_admin_write_code'          | '### hub_create_app'                                          | '### hub_update_firmware'
        'hub_admin_write_system'        | '### hub_update_mcp_settings'                                 | '### hub_update_package'
        'performance_overview'          | '## Performance Tips'                                         | '### hub_get_radio_details'
        'performance_devices'           | '### hub_list_devices'                                        | '### hub_get_metrics'
        'performance_diagnostics'       | '### hub_get_radio_details'                                      | '### hub_list_devices'
        'builtin_app_tools_overview'    | '## Installed-App & Native-Rule Tools'                        | '### hub_call_rule'
        'builtin_app_tools_apps'        | '### hub_list_hpm_packages'                                   | '### hub_set_rule'
        'builtin_app_tools_rules'       | '### hub_get_rule'                                     | '### hub_list_drivers'
        'builtin_app_tools_crud'        | '### Safety model for native CRUD'                            | '### hub_get_rule'
    }

    def "hub_admin_settings serves hub_get_info and hub_set_system_settings, which hub_admin_write no longer holds"() {
        given:
        def sections = script.getToolGuideSections()
        def settings = script.toolGetToolGuide('hub_admin_settings')

        expect:
        settings.success == true
        settings.parentSection == null
        (settings.content as String).contains('### hub_get_info')
        (settings.content as String).contains('### hub_set_system_settings')
        !(sections.hub_admin_write as String).contains('### hub_get_info')
        !(sections.hub_admin_write as String).contains('### hub_set_system_settings')
    }

    def "every guide section fits one class-file string constant"() {
        // writeUTF applies the class file's own limit: 65,535 bytes of modified UTF-8.
        when:
        def tooLarge = script.getToolGuideSections().findAll { key, text ->
            try { new DataOutputStream(new ByteArrayOutputStream()).writeUTF(text as String); false }
            catch (UTFDataFormatException ignored) { true }
        }.keySet()

        then:
        tooLarge.isEmpty()
    }

    def "native authoring guides describe the public document and form surfaces"() {
        expect:
        (script.toolGetToolGuide('set_rule_reference').content as String).contains('hub_set_rule')
    }

    def "toolGetToolGuide serves a sub-section with its parent named, and the parent still serves the whole section"() {
        when: 'a sub-key goes through the live dispatcher'
        def sub = script.toolGetToolGuide('hub_admin_write_code')

        then: 'success envelope carries the parent pointer and the code tools only'
        sub.success == true
        sub.section == 'hub_admin_write_code'
        sub.parentSection == 'hub_admin_write'
        (sub.note as String).contains("section='hub_admin_write'")
        (sub.content as String).contains('### hub_create_app')
        (sub.content as String).contains('### hub_update_package')
        !(sub.content as String).contains('### hub_update_firmware')

        when: 'the parent key goes through the same dispatcher'
        def parent = script.toolGetToolGuide('hub_admin_write')

        then: 'whole section behind its acknowledgment key, no parentSection -- and it advertises its sub-keys'
        parent.success == true
        parent.section == 'hub_admin_write'
        parent.parentSection == null
        (parent.content as String) == script._guideSectionServed('hub_admin_write', script._servedGuideSections()['hub_admin_write'] as String)
        (parent.content as String).endsWith(script._servedGuideSections()['hub_admin_write'] as String)
        (parent.subSections as List).contains('hub_admin_write_code')

        and: 'every block of the sub-section body is verbatim parent text (the served key header is not body), and the sub-section costs under half of it'
        script.guideSectionBlocks(script.guideSubSectionLookup('hub_admin_write_code').content).every { (parent.content as String).contains(it as String) }
        (sub.content as String).length() < (parent.content as String).length() / 2
    }

    def "the rule diagnostics sub-section names its parent, holds only the rule reads and costs under two thirds of the parent"() {
        when:
        def parent = script.toolGetToolGuide('builtin_app_tools')
        def sub = script.toolGetToolGuide('builtin_app_tools_rules')

        then:
        parent.success == true
        'builtin_app_tools_rules' in parent.subSections
        sub.success == true
        sub.parentSection == 'builtin_app_tools'
        (sub.content as String).contains('### hub_get_rule')
        !(sub.content as String).contains('### Safety model for native CRUD')
        (sub.content as String).length() < (parent.content as String).length() * 2 / 3
    }

    def "section normalization reaches a sub-key through the dotted form used in issue 392 too"() {
        // toolGetToolGuide folds case and maps every non [a-z_] char to '_', so the
        // `hub_admin_write.devices` spelling lands on the same key.
        expect:
        script.toolGetToolGuide('hub_admin_write.devices').section == 'hub_admin_write_devices'
        script.toolGetToolGuide('HUB_ADMIN_WRITE_CODE').section == 'hub_admin_write_code'
    }

    def "the radio tools have their own top-level section, and hub_admin_write keeps none of their blocks"() {
        // One Groovy string constant is capped at 65,535 UTF-8 bytes; hub_admin_write outgrew it with the radio blocks.
        given:
        def sections = script.getToolGuideSections()
        def radios = script.toolGetToolGuide('hub_admin_write_radios')

        expect:
        radios.success == true
        radios.parentSection == null
        ['### hub_call_zwave', '### hub_set_zwave', '### hub_call_zigbee', '### hub_set_zigbee',
         '### hub_call_matter', '**Thread actions**'].every { (radios.content as String).contains(it) && !(sections['hub_admin_write'] as String).contains(it) }
        sections.keySet().toList().indexOf('hub_admin_write_radios') == sections.keySet().toList().indexOf('hub_admin_write') + 1
        sections.every { k, v -> (v as String).getBytes('UTF-8').length < 60000 }
    }

    def "#key is its own top-level section, and hub_admin_write keeps none of its blocks"() {
        // One Groovy string constant is capped at 65,535 UTF-8 bytes; hub_admin_write outgrew it with these blocks.
        given:
        def sections = script.getToolGuideSections()
        def own = script.toolGetToolGuide(key)

        expect:
        own.success == true
        own.parentSection == null
        tools.every { (own.content as String).contains("### ${it}\n") && !(sections['hub_admin_write'] as String).contains("### ${it}\n") }
        sections.keySet().toList().indexOf(key) == sections.keySet().toList().indexOf('hub_admin_write') + offset
        sections.every { k, v -> (v as String).getBytes('UTF-8').length < 60000 }

        where:
        key                       | offset | tools
        'hub_admin_write_devices' | 2      | ['hub_call_device_command', 'hub_call_device_swap', 'hub_call_device_replace', 'hub_create_device']
        'hub_admin_write_modes'   | 3      | ['hub_list_modes', 'hub_manage_mode', 'hub_set_mode_manager', 'hub_get_hsm_status', 'hub_set_hsm']
    }

    @spock.lang.Unroll
    def "a non-string section #section is refused as a bad argument, never served as the whole guide"() {
        when:
        script.toolGetToolGuide(section)

        then:
        def e = thrown(IllegalArgumentException)
        e.message == "section must be a string, e.g. 'hub_admin_write_system'."

        where:
        section << [5, 0, false, [], [:]]
    }

    def "a falsy non-string section is refused before the separate-lookups check for platformApiSearch"() {
        when:
        script.toolGetToolGuide(false, null, [platformApiSearch: 'x', platformApiPage: null])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('section must be a string')
    }

    def "an empty section string still reads as omitted and serves the full guide"() {
        expect:
        script.toolGetToolGuide('').section == 'full'
    }

    @spock.lang.Unroll
    def "hub_get_tool_guide via dispatch maps section #section to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_get_tool_guide', [section: section])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('section must be a string')

        where:
        [useGateways, section] << [[true, false], [0, false, [], [:]]].combinations()
    }

    def "an unknown section is refused, naming it and listing the sections and sub-sections"() {
        when:
        script.toolGetToolGuide('hub_admin_write_nope')

        then: 'the refusal hands the caller both levels of the key space'
        def e = thrown(IllegalArgumentException)
        e.message.startsWith('Unknown section: hub_admin_write_nope. Sections: set_rule_reference, ')
        e.message.contains('hub_admin_write, ')
        e.message.contains('Sub-sections: hub_admin_write_overview, ')
        e.message.contains('hub_admin_write_code')
        e.message.contains('builtin_app_tools_crud')
    }

    @spock.lang.Unroll
    def "hub_get_tool_guide via dispatch maps an unknown section to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways

        when:
        def response = mcpDriver.callTool('hub_get_tool_guide', [section: 'no_such_section'])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('Unknown section: no_such_section. Sections: ')

        where:
        useGateways << [true, false]
    }

    def "the section enum is every section key in order, each split parent followed by its sub-keys"() {
        given:
        def subs = script.getToolGuideSubSections()
        def expected = script._servedGuideSections().keySet().collectMany { k -> [k] + (subs[k]?.keySet() ?: []) }

        def enumKeys = script.getAllToolDefinitions().find { it.name == 'hub_get_tool_guide' }.inputSchema.properties.section.enum

        expect:
        enumKeys == expected
        enumKeys[0] == 'set_rule_reference'
        enumKeys.indexOf('hub_admin_write_overview') == enumKeys.indexOf('hub_admin_write') + 1
        enumKeys.indexOf('hub_admin_write_radios') == enumKeys.indexOf('hub_admin_write_system') + 1
        enumKeys.indexOf('hub_admin_write_devices') == enumKeys.indexOf('hub_admin_write_radios') + 1
        enumKeys.indexOf('hub_admin_write_modes') == enumKeys.indexOf('hub_admin_write_devices') + 1
        enumKeys.indexOf('hub_admin_settings') == enumKeys.indexOf('hub_admin_write_modes') + 1
        enumKeys.indexOf('builtin_app_tools_overview') == enumKeys.indexOf('builtin_app_tools') + 1
        enumKeys.last() == 'slow_ops'
    }

    def "the preamble sub-key serves the section intro and none of the ### blocks"() {
        when:
        def overview = script.toolGetToolGuide('performance_overview')

        then:
        overview.success == true
        (overview.content as String).startsWith('## Performance Tips')
        !(overview.content as String).contains('### hub_get_radio_details')
    }
}
