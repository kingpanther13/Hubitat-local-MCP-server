package server

import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.ToolSpecBase

/**
 * Spec for the hub_manage_mcp gateway tool in hubitat-mcp-server.groovy:
 *
 * - toolUpdateMcpSettings -> hub_update_mcp_settings
 *
 * Validation gates fire before any app.updateSetting() call (all-or-nothing):
 *   1. settings.enableDeveloperMode must be true                  -> IllegalArgumentException
 *   2. requireDestructiveConfirm(args.confirm) — 2 sub-checks     -> IllegalArgumentException
 *      (args.confirm, 24h backup). The universal Write master is enforced
 *      centrally in executeTool, not inside this tool.
 *   3. settings map must be a non-empty Map                       -> IllegalArgumentException
 *   4. a key must be a setting on the app's pages and not UI-only -> IllegalArgumentException
 *   5. the value must fit the type, range and options the page gives that setting -> IllegalArgumentException
 *
 * All gates throw IllegalArgumentException so handleToolsCall routes through the clean
 * isError validation result Invalid params branch (vs. the broad Exception catch that would generate ERROR
 * + stack trace for what is fundamentally a config refusal).
 *
 * Mocking strategy (see docs/testing.md):
 *   - app.updateSetting -> sharedAppStub (TestChildApp) provides settingsStore.
 *     getApp() is layered onto the @Shared appExecutor mock once in setupSpec
 *     so every call resolves through the same instance. cleanup() clears the
 *     settingsStore between tests.
 *   - mcpLogLevel updates delegate to toolSetLogLevel which also touches
 *     state.debugLogs.config.logLevel — the spec asserts on both.
 */
class ToolUpdateMcpSettingsSpec extends ToolSpecBase {

    @Shared private TestChildApp sharedAppStub = new TestChildApp(id: 1L, label: 'MCP')

    def setupSpec() {
        // Layer getApp() onto the already-built @Shared mock so toolUpdateMcpSettings'
        // app.updateSetting(...) call has a non-null target. Same additive-stub
        // pattern as ToolManageLogsSpec.setupSpec.
        appExecutor.getApp() >> sharedAppStub
    }

    def setup() {
        // Validation assertions isolate settings writes from the one-time installation migration.
        atomicStateMap.protectedAppsPolicy = [ids: [sharedAppStub.id.toString()]]
        settingsMap.protectedAppIds = [sharedAppStub.id.toString()]
    }

    def cleanup() {
        sharedAppStub.settingsStore.clear()
    }

    private void enableDeveloperModeAndAdminWrite() {
        settingsMap.enableDeveloperMode = true
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // matches HarnessSpec's fixed now()
    }

    // -------- Gate: enableDeveloperMode toggle --------

    def "throws IllegalArgumentException when enableDeveloperMode is off (routes through the validation channel, not the generic ERROR catch)"() {
        given: 'Hub Admin Write is enabled but Developer Mode is not'
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Developer Mode tools are disabled')
        ex.message.contains("'Developer Mode Tools'")

        and: 'no settings were written'
        sharedAppStub.settingsStore.isEmpty()
    }

    // -------- Gate: requireDestructiveConfirm (confirm + 24h backup) --------

    def "throws when confirm is not provided"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true]])

        then:
        thrown(IllegalArgumentException)
        sharedAppStub.settingsStore.isEmpty()
    }

    def "throws when no recent backup exists (24h gate)"() {
        given:
        settingsMap.enableDeveloperMode = true
        settingsMap.enableWrite = true
        // No stateMap.lastBackupTimestamp seeded

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true], confirm: true])

        then:
        thrown(IllegalArgumentException)
        sharedAppStub.settingsStore.isEmpty()
    }

    def "throws when no recent backup exists (requireDestructiveConfirm)"() {
        given:
        settingsMap.enableDeveloperMode = true
        // confirm=true passes, but no state.lastBackupTimestamp -> the 24h-backup
        // sub-check of requireDestructiveConfirm refuses (the toggle check is gone --
        // the universal Write master is enforced centrally in executeTool).

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true], confirm: true])

        then:
        thrown(IllegalArgumentException)
        sharedAppStub.settingsStore.isEmpty()
    }

    // -------- Validation: settings shape --------

    def "throws when settings arg is missing"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('settings must be a non-empty map')
    }

    def "throws when settings arg is empty map"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [:], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('settings must be a non-empty map')
    }

    def "throws when settings arg is not a Map"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: 'enableDeveloperMode=true', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('settings must be a non-empty map')
    }

    // -------- UI-only settings and unknown keys --------

    def "refuses a UI-only setting and names every UI-only setting"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [enableWrite: false], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'enableWrite'")
        ex.message.contains('can only be changed on the MCP Rule Server app page')
        ['additionalAllowedOrigins', 'disabled_gateways', 'disabled_tools', 'enableDeveloperMode', 'enableWrite',
         'protectedAppIds'].every { ex.message.contains(it) }

        and: 'no settings were written when validation fails'
        sharedAppStub.settingsStore.isEmpty()
    }

    @Unroll
    def "refuses the UI-only setting #key and writes nothing"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true, (key): value], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'${key}' can only be changed on the MCP Rule Server app page")
        sharedAppStub.settingsStore.isEmpty()

        where:
        key                        | value
        'enableWrite'              | false
        'enableDeveloperMode'      | false
        'disabled_tools'           | ['hub_call_destructive_ops']
        'disabled_gateways'        | ['hub_manage_backup']
        'protectedAppIds'          | []
        'additionalAllowedOrigins' | 'https://evil.example'
    }

    def "writes a setting from the Advanced page with the type and range the page gives it"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [lanBudgetMs: '6000', retainReportErrors: 'true'], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore['lanBudgetMs'] == [type: 'number', value: 6000]
        sharedAppStub.settingsStore['retainReportErrors'] == [type: 'bool', value: true]
    }

    @Unroll
    def "refuses #key=#value outside what the page offers and writes nothing"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true, (key): value], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        sharedAppStub.settingsStore.isEmpty()

        where:
        key                 | value     | message
        'lanBudgetMs'       | 300001    | "'lanBudgetMs' must be from 0 to 300000"
        'backupBudgetMb'    | 0         | "'backupBudgetMb' must be from 1 to 1000000"
        'mcpLogLevel'       | 'verbose' | "'mcpLogLevel' must be one of: debug, info, warn, error"
        'mcpLogLevel'       | ['warn']  | "'mcpLogLevel' must be one of"
    }

    @Unroll
    def "an enum's options are read from #shape"() {
        given:
        def input = [name: 'x', type: 'enum', multiple: false, options: options]

        expect:
        script.coerceSettingValue('x', 'b', input) == 'b'

        when:
        script.coerceSettingValue('x', 'B label', input)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'x' must be one of: a, b; got:")

        where:
        shape                        | options
        'a map'                      | [a: 'A label', b: 'B label']
        'a list of values'           | ['a', 'b']
        'a list of one-entry maps'   | [[a: 'A label'], [b: 'B label']]
    }

    @Unroll
    def "refuses #key, which is not a setting on the app's pages, and lists the settings"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [(key): true], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'${key}' is not a setting on the MCP Rule Server app's pages")
        def listed = ex.message.split('Settings: ')[1]
        listed.contains('lanBudgetMs')
        !listed.contains('resetOverridesBtn')
        !listed.contains('protectedAppIds')
        sharedAppStub.settingsStore.isEmpty()

        where:
        key << ['notASetting', 'resetOverridesBtn', 'hubToolNumber']
    }

    def "refuses a password input, whose value would land in the result and the audit log"() {
        given:
        enableDeveloperModeAndAdminWrite()
        script.metaClass.mainPage = { [sections: [[input: [[name: 'apiPassword', type: 'password', multiple: false]]]]] }

        when:
        script.toolUpdateMcpSettings([settings: [apiPassword: 'hunter2'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'apiPassword' is a password input, which this tool cannot write")
        sharedAppStub.settingsStore.isEmpty()
    }

    def "the settings come from the app's own page methods, never from a hub request"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when: 'one key from each page'
        script.toolUpdateMcpSettings([settings: [debugLogging: true, lanBudgetMs: 6000], confirm: true])

        then: 'not even the app list the Advanced page fills its Protected apps picker from'
        sharedAppStub.settingsStore.keySet() == ['debugLogging', 'lanBudgetMs'] as Set
        hubGet.calls.isEmpty()
    }

    def "every picker the tool renders without its options is a setting the tool refuses"() {
        when:
        Map inputs = script._mcpSettingInputs(script._advancedPage([options: [:]], [gateways: [:], tools: [:]]))
        Set unfilled = inputs.findAll { name, input -> input.type == 'enum' && !input.options }.keySet()

        then:
        unfilled == ['protectedAppIds', 'disabled_gateways', 'disabled_tools'] as Set
        script._mcpSettingsBlocked().containsAll(unfilled)
    }

    def "the watchdog's hub_update_mcp_settings writes only settings this tool writes too"() {
        given: "every input on the two settings pages except the UI-only ones, with the legacy engine's shown"
        settingsMap.enableCustomRuleEngine = true
        def watchdog = new File('e2e-deadman-watchdog-v3-1.groovy').getText('UTF-8') =~ /(?s)Map types = \[(.*?)\]\n/
        assert watchdog.find()
        Set watchdogKeys = (watchdog.group(1) =~ /(\w+): "/).collect { it[1] } as Set
        Map inputs = script._mcpSettingInputs(script.mainPage()) +
            script._mcpSettingInputs(script._advancedPage([options: [:]], [gateways: [:], tools: [:]]))

        expect:
        watchdogKeys.contains('backupBeforeRuleEdits')
        inputs.keySet().containsAll(watchdogKeys)
        !watchdogKeys.any { script._mcpSettingsBlocked().contains(it) }
    }

    @Unroll
    def "retainReportErrors=#value through the tool #outcome the kept errors, as the page's Done does"() {
        given:
        enableDeveloperModeAndAdminWrite()
        atomicStateMap.reportErrors = [[timestamp: 1L, level: 'error', message: 'kept']]

        when:
        script.toolUpdateMcpSettings([settings: [retainReportErrors: value], confirm: true])

        then:
        (atomicStateMap.reportErrors != null) == kept

        where:
        value | kept  | outcome
        false | false | 'discards'
        true  | true  | 'keeps'
    }

    def "says the tool list changes when the tool-name digit is switched on"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [enableHubToolNumber: true], confirm: true])

        then:
        result.success == true
        result.message.contains('reshapes the tool list')
    }

    def "rejects enableDeveloperMode itself (lockout protection — must remain UI-only to disable)"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [enableDeveloperMode: false], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'enableDeveloperMode'")
    }

    def "accepts selectedDevices as an allowlisted key (the device-access scope routes to _validateMcpDeviceScope)"() {
        // selectedDevices is now an ALLOWED settings key -- it routes to the device-scope path
        // (atomic id validation + lockout guard + capability.* write), NOT the generic scalar
        // coerce path, so it is NOT rejected as a disallowed key. Full device-scope behavior is
        // covered by McpSettingsDeviceScopeSpec; this spec only pins that it isn't allowlist-rejected.
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.selectedDevices = []
        // A real id on the hub's Devices page so atomic validation passes.
        hubGet.register('/hub2/devicesList') { params ->
            groovy.json.JsonOutput.toJson([devices: [[key: 'DEV-81', data: [id: 81, name: 'D81'], children: []]]])
        }

        when:
        def result = script.toolUpdateMcpSettings([settings: [selectedDevices: ['81']], confirm: true])

        then: 'NOT rejected as a disallowed key -- it applied via the device-scope path'
        result.success == true
        result.selectedDevices?.authorizedDeviceIds == ['81']
        sharedAppStub.settingsStore['selectedDevices'] == [type: 'capability.*', value: ['81']]
    }

    def "rejects all-or-nothing — one bad key blocks the entire batch (no partial writes)"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when: 'first key is allowed, second is not'
        script.toolUpdateMcpSettings([
            settings: [debugLogging: true, enableWrite: false],
            confirm: true
        ])

        then: 'validation rejects the batch BEFORE any updateSetting fires'
        thrown(IllegalArgumentException)
        sharedAppStub.settingsStore.isEmpty()
    }

    // A map value used to make the error formatter itself throw ("Cannot get property 'simpleName'
    // on null object"): Groovy reads value.class on a Map as the key "class".
    @Unroll
    def "a malformed #kind setting names the setting and expected type, and a valid sibling is not applied"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true, (key): bad], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Setting '${key}' expects ${expected}")
        ex.message.contains(rendered)
        sharedAppStub.settingsStore.isEmpty()

        where:
        kind      | key                      | bad          || expected               | rendered
        'number'  | 'backupBudgetMb'         | [:]          || 'a number'             | '(object)'
        'number'  | 'backupBudgetMb'         | 'lots'       || 'a number'             | '"lots" (string)'
        'boolean' | 'enableCustomRuleEngine' | [a: 1]       || 'a boolean'            | '(object)'
        'boolean' | 'enableCustomRuleEngine' | ['x']        || 'a boolean'            | '(list)'
    }

    // -------- Golden path: boolean settings --------

    def "writing the legacy engine's read-only toggle warns about reconnecting"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [enableCustomRuleReadOnly: true], confirm: true])

        then:
        result.updated == [enableCustomRuleReadOnly: true]
        result.message.contains('may need to reconnect')
    }

    def "writes a single boolean setting via app.updateSetting and returns success"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [enableCustomRuleEngine: false],
            confirm: true
        ])

        then:
        result.success == true
        result.updated == [enableCustomRuleEngine: false]
        sharedAppStub.settingsStore['enableCustomRuleEngine'] == [type: 'bool', value: false]

        and: 'the user-facing message warns about reconnecting to refresh schemas'
        // Pin the sentence-period to distinguish "Updated 1 setting." (singular)
        // from "Updated 1 setting (multi)..." (which would not exist with the count-aware
        // ternary but a naive match would tolerate). Mirrors the multi-setting spec below.
        result.message.contains('Updated 1 setting.')
        !result.message.contains('Updated 1 settings')
        result.message.contains('reconnect')
    }

    def "the audit lines name each changed setting and its value at the default ERROR log level"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.mcpLogLevel = 'error'
        seedDebugLogHistory([entries: [], config: [logLevel: 'error', maxEntries: 100]])

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true, maxConcurrentWrites: 3], confirm: true])

        then:
        def lines = script.getDebugLogEntries().findAll { it.component == 'developer-mode' }
        lines*.level.unique() == ['warn']
        lines*.message == ['hub_update_mcp_settings settings attempted: [debugLogging:true, maxConcurrentWrites:3]',
                           'hub_update_mcp_settings settings applied: [debugLogging:true, maxConcurrentWrites:3]']
    }

    def "writes multiple settings in one call"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [
                enableRead: true,
                debugLogging: false
            ],
            confirm: true
        ])

        then:
        result.success == true
        result.updated.size() == 2
        sharedAppStub.settingsStore['enableRead'] == [type: 'bool', value: true]
        sharedAppStub.settingsStore['debugLogging'] == [type: 'bool', value: false]
        // Pin the plural form with sentence-period to make singular vs plural
        // discrimination explicit (W-spec-updateMcpSettings).
        result.message.contains('Updated 2 settings.')
        !result.message.contains('Updated 2 setting.')
    }

    def "enableWrite is rejected (not allowlisted -- footgun)"() {
        // enableWrite is deliberately excluded from the self-admin allowlist: a write tool
        // disabling its own write path mid-session would lock the client out (#113).
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [enableWrite: false], confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('enableWrite')

        and: 'nothing was written'
        sharedAppStub.settingsStore.isEmpty()
    }

    def "writes a number setting with the correct type hint"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.enableCustomRuleReadOnly = true

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [maxCapturedStates: 50],
            confirm: true
        ])

        then:
        result.success == true
        sharedAppStub.settingsStore['maxCapturedStates'] == [type: 'number', value: 50]
    }

    // -------- Golden path: useGateways (gateway-mode self-switch) --------

    def "writes useGateways toggle — gateway-mode self-switch is allowlisted (dev-mode gated)"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when: 'the agent switches the server into gateway mode via its own self-admin tool'
        def result = script.toolUpdateMcpSettings([
            settings: [useGateways: true],
            confirm: true
        ])

        then:
        result.success == true
        result.updated == [useGateways: true]
        sharedAppStub.settingsStore['useGateways'] == [type: 'bool', value: true]

        and: 'message still steers the client to reconnect — the tools/list shape just changed'
        result.message.contains('reconnect')
    }

    def "coerces useGateways string 'false' to native false — turning gateway mode OFF must not stay truthy"() {
        given: 'a CI/curl client sends the string "false" to flatten the tool surface'
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [useGateways: 'false'],
            confirm: true
        ])

        then: 'string "false" coerces to native false, not Groovy-truthy "false"'
        result.success == true
        sharedAppStub.settingsStore['useGateways'] == [type: 'bool', value: false]
    }

    def "the retired publication toggle is rejected before any settings are written"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([
            settings: [useGateways: false, publishOutputSchemas: true],
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('publishOutputSchemas')
        sharedAppStub.settingsStore.isEmpty()
    }

    // -------- Golden path: mcpLogLevel delegates to toolSetLogLevel --------

    def "mcpLogLevel updates state.debugLogs.config AND settings (via toolSetLogLevel delegation)"() {
        given:
        enableDeveloperModeAndAdminWrite()
        seedDebugLogHistory([entries: [], config: [logLevel: 'info', maxEntries: 100]])

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [mcpLogLevel: 'warn'],
            confirm: true
        ])

        then:
        result.success == true

        and: 'the runtime log threshold cache is updated'
        stateMap.debugLogs.config.logLevel == 'warn'

        and: 'the persisted setting is updated so the UI stays in sync'
        sharedAppStub.settingsStore['mcpLogLevel'] == [type: 'enum', value: 'warn']
    }

    // -------- Type coercion (string-encoded values from non-Claude clients) --------

    def "coerces string-encoded boolean #stringValue to native #expected for bool settings"() {
        given: 'a CI script (e.g. curl) sends a string instead of a JSON bool'
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [debugLogging: stringValue],
            confirm: true
        ])

        then: 'the value is coerced to the right native type before app.updateSetting fires'
        result.success == true
        sharedAppStub.settingsStore['debugLogging'] == [type: 'bool', value: expected]

        where:
        stringValue | expected
        'true'      | true
        'TRUE'      | true
        'True'      | true
        'false'     | false
        'FALSE'     | false
        'False'     | false
    }

    def "rejects #badValue as a boolean (no silent truthiness)"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: badValue], confirm: true])

        then: 'a string like "yes" would silently become truthy if not validated — fail loudly instead'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'debugLogging'")
        ex.message.contains('boolean')

        and: 'no setting was written'
        sharedAppStub.settingsStore.isEmpty()

        where:
        badValue << ['yes', 'no', '1', '0', 'maybe', '']
    }

    def "coerces string-encoded number #stringValue to native int"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.enableCustomRuleReadOnly = true

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [maxCapturedStates: stringValue],
            confirm: true
        ])

        then:
        result.success == true
        sharedAppStub.settingsStore['maxCapturedStates'] == [type: 'number', value: expected]

        where:
        stringValue | expected
        '50'        | 50
        '1'         | 1
        '100'       | 100
    }

    def "rejects non-numeric strings for number settings"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.enableCustomRuleReadOnly = true

        when:
        script.toolUpdateMcpSettings([settings: [maxCapturedStates: 'abc'], confirm: true])

        then: 'better to fail loudly than silently substitute 0'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'maxCapturedStates'")
        ex.message.contains('number')

        and:
        sharedAppStub.settingsStore.isEmpty()
    }

    def "rejects null setting values"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: null], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("'debugLogging'")
        ex.message.contains('cannot be null')
    }

    def "native Number is preserved when passed for a number setting"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.enableCustomRuleReadOnly = true

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [loopGuardMax: 25],
            confirm: true
        ])

        then:
        result.success == true
        sharedAppStub.settingsStore['loopGuardMax'] == [type: 'number', value: 25]
    }

    // -------- Per-key sub-validation (catches errors that would otherwise leak into apply phase) --------

    def "rejects mcpLogLevel='blarg' during validation (no apply-phase leakage)"() {
        // Without per-key pre-validation, this would only fail INSIDE toolSetLogLevel
        // during apply — by which time prior keys in the batch had already been written
        // by app.updateSetting(). Asserts validation now happens up front.
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [mcpLogLevel: 'blarg'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('mcpLogLevel')
        ex.message.contains('blarg')

        and: 'no settings were written — validation rejected the batch up front'
        sharedAppStub.settingsStore.isEmpty()
    }

    @spock.lang.Unroll
    def "rejects maxConcurrentWrites=#badValue with the range the page gives it"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [maxConcurrentWrites: badValue], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('maxConcurrentWrites')
        ex.message.contains(message)
        sharedAppStub.settingsStore.isEmpty()

        where:
        badValue | message
        -1       | 'from 0 to 100'
        101      | 'from 0 to 100'
        2.5      | 'whole number'

    }

    @spock.lang.Unroll
    def "accepts maxConcurrentWrites=#okValue at the range boundaries"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [maxConcurrentWrites: okValue], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore['maxConcurrentWrites'] == [type: 'number', value: okValue]

        where:
        okValue << [0, 100]
    }

    def "coerces a string-encoded maxConcurrentWrites to a native Integer"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [maxConcurrentWrites: '2'], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore['maxConcurrentWrites'] == [type: 'number', value: 2]
        sharedAppStub.settingsStore['maxConcurrentWrites'].value instanceof Integer
    }

    @spock.lang.Unroll
    def "the result carries each key's value from before the call, so a caller can restore it"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.backupBeforeRuleEdits = false

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [backupBeforeRuleEdits: true, backupEveryRuleWrite: false],
            confirm: true
        ])

        then: "an unset key reads back as null"
        result.success == true
        result.previous == [backupBeforeRuleEdits: false, backupEveryRuleWrite: null]
        result.updated == [backupBeforeRuleEdits: true, backupEveryRuleWrite: false]
    }

    def "writes native rule backup setting #key=#value"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [(key): value],
            confirm: true
        ])

        then:
        result.success == true
        result.updated == [(key): value]
        sharedAppStub.settingsStore[key] == [type: 'bool', value: value]

        where:
        [key, value] << [['backupBeforeRuleEdits', true], ['backupBeforeRuleEdits', false],
                        ['backupEveryRuleWrite', true], ['backupEveryRuleWrite', false]]
    }

    @spock.lang.Unroll
    def "writes backupBudgetMb=#value as the backup storage budget and the listing reports it"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([settings: [backupBudgetMb: value], confirm: true])

        then:
        result.success == true
        result.updated == [backupBudgetMb: expected]
        sharedAppStub.settingsStore['backupBudgetMb'] == [type: 'number', value: expected]

        when: 'the hub applies the written setting'
        settingsMap.backupBudgetMb = sharedAppStub.settingsStore['backupBudgetMb'].value
        def listing = script.toolListItemBackups([:])

        then:
        listing.storageBudget.limitBytes == (expected as long) * 1024L * 1024L

        where:
        value   | expected
        1       | 1
        25      | 25
        '3'     | 3
        5000    | 5000
        1000000 | 1000000
    }

    @spock.lang.Unroll
    def "rejects backupBudgetMb=#badValue and writes nothing"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([settings: [backupBudgetMb: badValue, debugLogging: true], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('backupBudgetMb')
        ex.message.contains(message)
        sharedAppStub.settingsStore.isEmpty()

        and: 'the budget stays at its default'
        script.toolListItemBackups([:]).storageBudget.limitBytes == 10L * 1024L * 1024L

        where:
        badValue          | message
        0                 | 'from 1 to 1000000'
        -4                | 'from 1 to 1000000'
        1000001           | 'from 1 to 1000000'
        99999999999999    | 'from 1 to 1000000'
        2.5               | 'whole number'
        'lots'            | 'expects a number'
    }

    @spock.lang.Unroll
    def "writes #key=#value as a response redaction toggle"() {
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [(key): value],
            confirm: true
        ])

        then:
        result.success == true
        result.updated == [(key): value]
        sharedAppStub.settingsStore[key] == [type: 'bool', value: value]

        where:
        [key, value] << [['redactAccessTokens', 'redactCredentials'], [true, false]].combinations()
    }

    def "mixed batch with bad mcpLogLevel rejects ALL keys (atomic validation)"() {
        // The critical safety property — without per-key validation, debugLogging would
        // have landed before mcpLogLevel's enum check fired inside toolSetLogLevel.
        given:
        enableDeveloperModeAndAdminWrite()

        when:
        script.toolUpdateMcpSettings([
            settings: [debugLogging: true, mcpLogLevel: 'blarg'],
            confirm: true
        ])

        then:
        thrown(IllegalArgumentException)

        and: 'critical: debugLogging is NOT in the settingsStore — no partial write'
        !sharedAppStub.settingsStore.containsKey('debugLogging')
        sharedAppStub.settingsStore.isEmpty()
    }

    // -------- Apply-phase failure handling --------

    def "apply order is sequential — non-mcpLogLevel keys before mcpLogLevel last"() {
        // Documents the apply-phase ordering contract. mcpLogLevel goes through
        // toolSetLogLevel (which has its own state.debugLogs.config side-effect),
        // and is intentionally applied LAST so any prior app.updateSetting() writes
        // have landed before the log-level cache flip. With the per-key validation
        // upstream of apply, mcpLogLevel='blarg' can no longer partially apply (see
        // the "rejects mcpLogLevel='blarg'" + "mixed batch" specs above) — this spec
        // captures the behavioral contract that makes the apply phase safe even if
        // Hubitat itself rejects a write later.
        //
        // Apply-time failure interception (e.g. Hubitat rejecting at apply for a value
        // the MCP allowlist permits) is documented behavior: sequential apply with no
        // rollback, audit log captures attempted= before apply and applied= after.
        // Not unit-testable in the @Shared mock harness without modifying TestChildApp;
        // covered by the live-hub BAT scenarios in tests/BAT-v2.md Section 12.
        given:
        enableDeveloperModeAndAdminWrite()
        seedDebugLogHistory([entries: [], config: [logLevel: 'info', maxEntries: 100]])

        when:
        def result = script.toolUpdateMcpSettings([
            settings: [
                debugLogging: true,
                mcpLogLevel: 'warn'
            ],
            confirm: true
        ])

        then: 'both keys applied via their respective paths'
        result.success == true
        sharedAppStub.settingsStore['debugLogging'] == [type: 'bool', value: true]
        sharedAppStub.settingsStore['mcpLogLevel'] == [type: 'enum', value: 'warn']
        stateMap.debugLogs.config.logLevel == 'warn'
    }

    // -------- Dispatcher-level LogWrapper regression guard --------

    // -------- Dispatch-envelope counterparts (#187, #121) --------
    // Parallel coverage exercising callTool() so the JSON-RPC envelope, gateway
    // routing toggles, and error mapping (IAE -> isError validation result, generic -> isError) are
    // verified end-to-end alongside the direct-call golden paths above.

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch writes setting (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [enableCustomRuleEngine: false],
            confirm: true
        ])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.updated == [enableCustomRuleEngine: false]
        sharedAppStub.settingsStore['enableCustomRuleEngine'] == [type: 'bool', value: false]

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps developer-mode-off to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [debugLogging: true], confirm: true
        ])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Developer Mode tools are disabled')
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps missing-confirm to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [debugLogging: true]
        ])

        then:
        response.result?.isError == true
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps empty-settings to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [:], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('settings must be a non-empty map')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps disallowed-key to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [enableWrite: false], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains("'enableWrite'")
        mcpDriver.parseInner(response).error.contains('can only be changed on the MCP Rule Server app page')
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps an unknown clientToken key to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            clientToken: [action: 'list', clientID: '1'], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('Unknown clientToken keys: [clientID]')
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps clientToken #op to an isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [clientToken: op, confirm: true])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains(expected)
        sharedAppStub.settingsStore.isEmpty()

        where:
        [useGateways, op, expected] << [[true, false], [
            [[action: 'update', clientId: '999999', access: [read: true], label: 'x'], "clientToken action 'update' does not take: label. It takes: action, clientId, access. Nothing was changed."],
            [[action: 'list', label: 'x'], "clientToken action 'list' does not take: label. It takes: action."],
            [[action: 'create', label: 'New', clientId: '1'], "clientToken action 'create' does not take: clientId. It takes: action, label, access."],
            [[action: 'rotate', clientId: '1', access: [read: true]], "clientToken action 'rotate' does not take: access. It takes: action, clientId."]
        ]].combinations().collect { gw, c -> [gw, c[0], c[1]] }
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps null-value to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [debugLogging: null], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains("'debugLogging'")
        mcpDriver.parseInner(response).error.contains('cannot be null')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch coerces string-bool 'true' (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [debugLogging: 'true'], confirm: true
        ])

        then:
        response.error == null
        !response.result.isError
        sharedAppStub.settingsStore['debugLogging'] == [type: 'bool', value: true]

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch rejects bad-bool 'yes' to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [debugLogging: 'yes'], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains("'debugLogging'")
        mcpDriver.parseInner(response).error.contains('boolean')
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch applies mcpLogLevel to state cache (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()
        seedDebugLogHistory([entries: [], config: [logLevel: 'info', maxEntries: 100]])

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [mcpLogLevel: 'warn'], confirm: true
        ])

        then:
        response.error == null
        !response.result.isError
        stateMap.debugLogs.config.logLevel == 'warn'
        sharedAppStub.settingsStore['mcpLogLevel'] == [type: 'enum', value: 'warn']

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings via dispatch maps bad mcpLogLevel enum to isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableDeveloperModeAndAdminWrite()

        when:
        def response = mcpDriver.callTool('hub_update_mcp_settings', [
            settings: [mcpLogLevel: 'blarg'], confirm: true
        ])

        then:
        response.result?.isError == true
        mcpDriver.parseInner(response).error.contains('mcpLogLevel')
        mcpDriver.parseInner(response).error.contains('blarg')
        sharedAppStub.settingsStore.isEmpty()

        where:
        useGateways << [true, false]
    }

    def "toggle-off path through handleToolsCall returns a clean isError validation result, never cascades"() {
        // Regression guard for the LogWrapper bug: previously, the dispatcher's broad
        // Exception catch called `log.error "msg", throwable`, which Hubitat's
        // LogWrapper.error(String) doesn't accept — triggered MissingMethodException
        // cascade and produced a generic "An unexpected error occurred" response,
        // hiding the real exception's message. Two failure modes locked in here:
        //   (1) gate exception is IllegalArgumentException (routes through the validation
        //       channel, not the broad catch that hosted the cascade), AND
        //   (2) IF anything ever does fall into the broad catch, the log.error call is
        //       single-string form so no MissingMethodException re-emerges.
        // This spec exercises (1) directly via handleToolsCall. (2) is locked in by
        // sandbox lint + the source-line itself.
        given: 'Hub Admin Write enabled but Developer Mode toggle is off'
        settingsMap.useGateways = true  // calling hub_manage_mcp requires gateway mode on
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L

        def msg = [
            jsonrpc: '2.0',
            id: 99,
            method: 'tools/call',
            params: [
                name: 'hub_manage_mcp',
                arguments: [tool: 'hub_update_mcp_settings', args: [settings: [debugLogging: true], confirm: true]]
            ]
        ]

        when:
        def response = mcpDriver.decodeToolCallResponse(script.handleToolsCall(msg))

        then: 'a validation result envelope, NOT generic "An unexpected error occurred"'
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Developer Mode tools are disabled')

        and: 'verbatim message reaches the caller — proves the broad-catch cascade is not in the path'
        mcpDriver.parseInner(response).error.contains("'Developer Mode Tools'")
    }

    @Unroll
    def "protected apps remain UI-only with Developer Mode #developerMode"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.enableDeveloperMode = developerMode
        settingsMap.protectedAppIds = ['1']
        atomicStateMap.protectedAppsPolicy = [ids: ['1']]

        when:
        script.executeTool('hub_update_mcp_settings', [settings: [debugLogging: true, protectedAppIds: []], confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(developerMode ? "'protectedAppIds'" : 'Developer Mode')
        sharedAppStub.settingsStore.isEmpty()
        settingsMap.protectedAppIds == ['1']

        where:
        developerMode << [false, true]
    }

    def "protecting self does not block authorized allowlisted Developer Mode settings"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.protectedAppIds = ['1']
        atomicStateMap.protectedAppsPolicy = [ids: ['1']]

        when:
        def result = script.executeTool('hub_update_mcp_settings', [settings: [debugLogging: true], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore == [debugLogging: [type: 'bool', value: true]]
        settingsMap.protectedAppIds == ['1']
    }

    @Unroll
    def "protecting self does not bypass dedicated Developer Mode #gate gate"() {
        given:
        enableDeveloperModeAndAdminWrite()
        settingsMap.protectedAppIds = ['1']
        atomicStateMap.protectedAppsPolicy = [ids: ['1']]
        if (gate == 'write') settingsMap.enableWrite = false
        if (gate == 'backup') stateMap.remove('lastBackupTimestamp')

        when:
        script.executeTool('hub_update_mcp_settings', [settings: [debugLogging: true], confirm: gate != 'confirmation'])

        then:
        thrown(IllegalArgumentException)
        sharedAppStub.settingsStore.isEmpty()

        where:
        gate << ['write', 'backup', 'confirmation']
    }

    // -------- issue #453: endpoint access toggles --------

    @spock.lang.Unroll
    def "a #source request may switch off #key"() {
        given:
        enableDeveloperModeAndAdminWrite()
        mcpDriver.requestSource = source

        when:
        def result = script.toolUpdateMcpSettings([settings: [(key): false], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore[key] == [type: 'bool', value: false]

        where:
        source  | key
        'cloud' | 'enableLocalAccess'
        'local' | 'enableCloudAccess'
        null    | 'enableCloudAccess'
    }

    @spock.lang.Unroll
    def "a #source request cannot switch off its own connection (#key)"() {
        given:
        enableDeveloperModeAndAdminWrite()
        mcpDriver.requestSource = source

        when:
        script.toolUpdateMcpSettings([settings: [debugLogging: true, (key): 'false'], confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(key)
        ex.message.contains('lock this client out')

        and: 'the whole batch is refused before any write'
        sharedAppStub.settingsStore.isEmpty()

        where:
        source  | key
        'local' | 'enableLocalAccess'
        null    | 'enableLocalAccess'
        'cloud' | 'enableCloudAccess'
    }

    def "turning the request's own connection on is allowed"() {
        given:
        enableDeveloperModeAndAdminWrite()
        mcpDriver.requestSource = 'cloud'

        when:
        def result = script.toolUpdateMcpSettings([settings: [enableCloudAccess: true, enableLocalAccess: true], confirm: true])

        then:
        result.success == true
        sharedAppStub.settingsStore.enableCloudAccess == [type: 'bool', value: true]
        sharedAppStub.settingsStore.enableLocalAccess == [type: 'bool', value: true]
    }
}
