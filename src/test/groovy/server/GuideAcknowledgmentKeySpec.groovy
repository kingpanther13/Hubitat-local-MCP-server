package server

import support.TestChildApp
import support.ToolSpecBase

/**
 * Per-section acknowledgment keys (issue #476): which guide sections publish one, how
 * hub_get_tool_guide serves it, and the drift guard between best_practice_reference's static
 * tool list and _guideSectionForTool. The gate side lives in ExecuteToolMandatoryBpsGateSpec.
 */
class GuideAcknowledgmentKeySpec extends ToolSpecBase {

    static final String KEY_LINE = /^Acknowledgment key: I-HAVE-READ-THE-GUIDE-[a-z_]+-[0-9a-f]{8}$/
    static final String NOTE_PREFIX = 'Pass this exact value as the bestPracticeKey argument'
    static final String PLURAL_NOTE_PREFIX = 'Each labelled key unlocks the write tools of the section it names'

    def setup() {
        stateMap.lastBackupTimestamp = script.now()
    }

    private Set servedKeys() {
        (script._servedGuideSections().keySet() as Set) +
            (script.getToolGuideSubSections().values().collectMany { it.keySet().toList() } as Set)
    }

    /** write tool -> its dedicated section, for every write tool that has one. */
    private Map writeToolSections() {
        def readOnly = script.getReadOnlyToolNames()
        script.getAllToolDefinitions().collect { it.name as String }
            .findAll { !readOnly.contains(it) && script._guideSectionForTool(it) }
            .collectEntries { [(it): script._guideSectionForTool(it)] }
    }

    private String rawBody(String key) {
        script._servedGuideSections()[key] ?: script.guideSubSectionLookup(key).content
    }

    private String keyLine(String section, boolean named) {
        (named ? "Acknowledgment key (${section}): " : 'Acknowledgment key: ') + script.hubBpsGuideKey(section)
    }

    def "every write tool's section is a real section or sub-section, and publishes a key"() {
        given:
        def mapped = writeToolSections()

        expect:
        mapped.findAll { tool, section -> !(section in servedKeys()) } == [:]
        script._bpsGatedSections() == (mapped.values() as Set) + ['best_practice_reference']
    }

    def "best_practice_reference lists exactly the write tools with a dedicated section (drift guard)"() {
        given:
        def body = script._servedGuideSections()['best_practice_reference'] as String
        def pairs = body.readLines().collect { it =~ /^- (hub_\w+) -> ([a-z_]+)$/ }
            .findAll { it.matches() }
            .collect { [it.group(1), it.group(2)] }

        expect: 'the static list is the live map, one line per tool, sorted by section then tool'
        pairs.collectEntries { [(it[0]): it[1]] } == writeToolSections()
        pairs.size() == writeToolSections().size()
        pairs == pairs.sort(false) { a, b -> a[1] <=> b[1] ?: a[0] <=> b[0] }

        and: 'the list is introduced and closed as documented, and the body carries no key'
        body.contains("If you are calling one of these tools, you must read its section for that section's key:")
        body.contains("Every other write tool uses this section's key.")
        !body.contains('I-HAVE-READ-THE-GUIDE')
    }

    def "a sub-section that publishes a key documents only write tools that take it (drift guard)"() {
        given: 'each "### hub_*" heading names the tool(s) its block documents, e.g. "### hub_update_app / hub_update_driver"'
        def gated = script._bpsGatedSections()
        def readOnly = script.getReadOnlyToolNames()
        // hub_update_mcp_settings takes no key at all, so the gate can never lock the caller out.
        def writeTools = script.getAllToolDefinitions().collect { it.name as String }.findAll { !readOnly.contains(it) && it != 'hub_update_mcp_settings' } as Set
        def mismatches = [:]
        script.getToolGuideSubSections().each { parent, subs ->
            subs.keySet().each { sub ->
                def published = gated.contains(sub) ? sub : (gated.contains(parent) ? parent : null)
                if (!published) return
                rawBody(sub as String).readLines().findAll { it.startsWith('### ') }.each { heading ->
                    (heading =~ /\bhub_\w+/).collect { it }.findAll { it in writeTools }.each { tool ->
                        if (script._bpsSectionForTool(tool) != published) mismatches[tool] = "${sub} publishes ${published}".toString()
                    }
                }
            }
        }

        and: 'the radio tools have their own top-level section, held to the same rule'
        rawBody('hub_admin_write_radios').readLines().findAll { it.startsWith('### ') }.each { heading ->
            (heading =~ /\bhub_\w+/).collect { it }.findAll { it in writeTools }.each { tool ->
                if (script._bpsSectionForTool(tool) != 'hub_admin_write_radios') mismatches[tool] = 'hub_admin_write_radios publishes hub_admin_write_radios'
            }
        }

        and: 'the device write tools have their own top-level section, held to the same rule'
        rawBody('hub_admin_write_devices').readLines().findAll { it.startsWith('### ') }.each { heading ->
            (heading =~ /\bhub_\w+/).collect { it }.findAll { it in writeTools }.each { tool ->
                if (script._bpsSectionForTool(tool) != 'hub_admin_write_devices') mismatches[tool] = 'hub_admin_write_devices publishes hub_admin_write_devices'
            }
        }

        expect:
        mismatches == [:]
    }

    def "a write tool with its own heading takes the key of the section holding it -- #tool"() {
        expect:
        script._bpsSectionForTool(tool) == section
        rawBody(section).readLines().any { it.startsWith('### ') && (it =~ /\bhub_\w+/).collect { it }.contains(tool) }

        where:
        tool                   | section
        'hub_set_variable'     | 'variables'
        'hub_create_variable'  | 'variables'
        'hub_delete_variable'  | 'variables'
        'hub_create_connector' | 'variables'
        'hub_delete_connector' | 'variables'
        'hub_manage_mode'      | 'hub_admin_write_system'
        'hub_set_mode_manager' | 'hub_admin_write_system'
        'hub_update_hub_mesh'  | 'hub_admin_write_system'
    }

    def "every write tool's section holds a heading naming it, unless the guide documents it there without one"() {
        given: 'write tools the guide covers in prose, or under another section key than their heading'
        def noHeading = ['hub_set_rule', 'hub_set_native_app', 'hub_set_app_disabled', 'hub_set_rule_private_boolean',
                         'hub_update_device', 'hub_write_file', 'hub_delete_file', 'hub_delete_device', 'hub_delete_room',
                         'hub_delete_item', 'hub_reboot', 'hub_shutdown', 'hub_delete_custom_rule'] as Set
        def unmapped = ['hub_set_hsm', 'hub_update_mcp_settings', 'hub_call_gc', 'hub_set_log_level', 'hub_delete_backup'] as Set
        def readOnly = script.getReadOnlyToolNames()
        def writes = script.getAllToolDefinitions().collect { it.name as String }.findAll { !readOnly.contains(it) }
        def headed = { String tool, String section ->
            rawBody(section).readLines().any { it.startsWith('### ') && (it =~ /\bhub_\w+/).collect { it }.contains(tool) }
        }

        expect: 'a heading in its own section, or prose that names it there'
        writes.findAll { script._guideSectionForTool(it) && !(it in noHeading) && !headed(it, script._guideSectionForTool(it) as String) } == []
        writes.findAll { it in noHeading && !rawBody(script._guideSectionForTool(it) as String).contains(it) } == []

        and: 'the write tools that map to nothing are exactly the known ones'
        (writes.findAll { !script._guideSectionForTool(it) } as Set) == unmapped
    }

    def "a gated section or sub-section serves its key on top -- #section"() {
        when:
        def content = script.toolGetToolGuide(section).content as String
        def lines = content.readLines()

        then:
        lines[0] ==~ KEY_LINE
        lines[0] == keyLine(section, false)
        lines[1].startsWith(NOTE_PREFIX)
        lines[2] == ''
        content.endsWith(rawBody(section))

        where:
        section << ['best_practice_reference', 'set_rule_reference', 'hub_admin_write_devices',
                    'builtin_app_tools_crud', 'hub_admin_write_radios', 'rooms', 'performance_diagnostics', 'variables']
    }

    def "a parent serves one named key per gated sub-section -- #parent"() {
        when:
        def content = script.toolGetToolGuide(parent).content as String
        def lines = content.readLines()

        then:
        lines.take(subs.size()) == subs.collect { keyLine(it, true) }
        lines[subs.size()].startsWith(PLURAL_NOTE_PREFIX)
        lines[subs.size() + 1] == ''
        content.endsWith(rawBody(parent))

        where:
        parent              | subs
        'hub_admin_write'   | ['hub_admin_write_destructive', 'hub_admin_write_code', 'hub_admin_write_system']
        'builtin_app_tools' | ['builtin_app_tools_rules', 'builtin_app_tools_crud']
    }

    def "a parent with one gated sub-section serves that sub-section's named key with the single-key note"() {
        when:
        def lines = (script.toolGetToolGuide('performance').content as String).readLines()

        then:
        lines[0] == keyLine('performance_diagnostics', true)
        lines[1].startsWith(NOTE_PREFIX)
        lines[2] == ''
        (script.toolGetToolGuide('performance').content as String).endsWith(rawBody('performance'))
    }

    def "an ungated section is served verbatim -- #section"() {
        expect:
        script.toolGetToolGuide(section).content == rawBody(section)

        where:
        section << ['tool_access', 'performance_overview', 'device_authorization']
    }

    def "a gated admin sub-section serves its own key -- #section"() {
        when:
        def content = script.toolGetToolGuide(section).content as String
        def lines = content.readLines()

        then:
        lines[0] == keyLine(section, false)
        lines[1].startsWith(NOTE_PREFIX)
        lines[2] == ''
        content.endsWith(rawBody(section))

        where:
        section << ['hub_admin_write_code', 'hub_admin_write_destructive', 'hub_admin_write_system']
    }

    def "the full guide publishes no key and says where keys are"() {
        when:
        def content = script.toolGetToolGuide(null).content as String

        then:
        content.startsWith('Acknowledgment keys are published only when a single section is read.\n\n')
        !content.contains('I-HAVE-READ-THE-GUIDE')
    }

    def "a served key is the gate's current key for that section"() {
        given:
        settingsMap.enableMandatoryBPS = true
        settingsMap.enableWrite = true
        script.metaClass.toolUpdateRuleDocument = { Map m -> [success: true, stubbed: true] }
        def served = (script.toolGetToolGuide('set_rule_reference').content as String).readLines()[0] - 'Acknowledgment key: '

        expect:
        script.executeTool('hub_set_rule', [operation: 'update', ruleId: 5, confirm: true, bestPracticeKey: served, args: [changes: [[part: 'required', value: [tokens: ['1']]]]]]).stubbed == true
    }

    def "a labelled sub-section key read from its parent passes that sub-section's write tool"() {
        given:
        settingsMap.enableMandatoryBPS = true
        settingsMap.enableWrite = true
        script.metaClass.toolCloneNativeApp = { m -> [success: true, stubbed: true] }
        def label = 'Acknowledgment key (builtin_app_tools_crud): '
        def served = (script.toolGetToolGuide('builtin_app_tools').content as String).readLines()
            .find { it.startsWith(label) } - label

        expect:
        served == script.hubBpsGuideKey('builtin_app_tools_crud')
        script.executeTool('hub_clone_native_app', [appId: 42, confirm: true,
                                                  bestPracticeKey: served]).stubbed == true
    }

    def "keys are bound to the install: peers with different app ids publish different keys"() {
        given:
        def one = newCompiledScriptInstance([app: new TestChildApp(id: 1L)])
        def two = newCompiledScriptInstance([app: new TestChildApp(id: 2L)])

        expect:
        one.hubBpsGuideKey('backup') != two.hubBpsGuideKey('backup')
        one.hubBpsGuideKey('backup') != script.hubBpsGuideKey('backup')
        two.hubBpsGuideKey('backup') != script.hubBpsGuideKey('backup')
    }
}
