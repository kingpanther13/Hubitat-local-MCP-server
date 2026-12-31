package server

import spock.lang.Shared
import support.TestChildApp
import support.ToolSpecBase

/**
 * Per-client MCP access tokens (issue #457, firmware 2.5.2 createAnotherAccessToken). Live probe on
 * 2.5.2.129: every token in the list authenticates (query and Bearer); state.accessToken becomes the
 * comma-joined list once a second token exists; resetSpecificAccessToken rotates one token in place;
 * createAccessToken() wipes every token. The token APIs are declared on AppExecutor, so they are
 * stubbed on the mock in setupSpec and route to per-test closures.
 */
class ClientTokensSpec extends ToolSpecBase {

    @Shared private TestChildApp sharedAppStub = new TestChildApp(id: 1L, label: 'MCP')
    @Shared List<String> calls = []
    @Shared int nextToken = 0
    @Shared boolean revokeSticks = true
    @Shared boolean createThrows = false
    @Shared String hubSays = null

    def setupSpec() {
        appExecutor.getApp() >> sharedAppStub
        appExecutor.createAccessToken() >> { calls << 'create'; stateMap.accessToken = 'main-new'; 'main-new' }
        appExecutor.createAnotherAccessToken() >> {
            if (createThrows) throw new MissingMethodException('createAnotherAccessToken', Object, [] as Object[])
            if (hubSays) throw new IllegalStateException("${hubSays} (create)".toString())
            def t = "client-${++nextToken}".toString()
            calls << "another:${t}"
            stateMap.accessToken = "${stateMap.accessToken},${t}".toString()
            t
        }
        appExecutor.resetSpecificAccessToken(_) >> { args ->
            calls << "reset:${args[0]}"
            if (hubSays) throw new IllegalStateException("${hubSays} (rotate)".toString())
            stateMap.accessToken = stateMap.accessToken.toString().replace(args[0].toString(), "${args[0]}-rotated")
        }
        appExecutor.revokeSpecificAccessToken(_) >> { args ->
            calls << "revoke:${args[0]}"
            if (hubSays) throw new IllegalStateException("${hubSays} (revoke)".toString())
            if (revokeSticks) {
                // The firmware's own edit: cut the token out of the string, collapse ",,".
                stateMap.accessToken = stateMap.accessToken.toString().replace(args[0].toString(), '').replace(',,', ',')
            }
        }
        appExecutor.getAccessTokens() >> { stateMap.accessToken.toString().split(',').toList() }
        appExecutor.getFullLocalApiServerUrl() >> 'http://hub/apps/api/1'
        appExecutor.getFullApiServerUrl() >> 'https://cloud/apps/1'
    }

    def setup() {
        calls.clear()
        nextToken = 0
        revokeSticks = true
        createThrows = false
        hubSays = null
        stateMap.accessToken = 'main'
        ['clientTokens', 'nextClientTokenId', 'retiredTokenHashes'].each { stateMap.remove(it) }
        script.metaClass.mcpLog = { String level, String component, String msg -> }
        sharedAppStub.settingsStore.clear()
    }

    def "creating a client token stores it under a new id and keeps the main token first"() {
        given:
        settingsMap.newClientTokenLabel = 'Claude Desktop'

        when:
        script.appButtonHandler('createClientTokenBtn')

        then:
        calls == ['another:client-1']
        stateMap.clientTokens == ['1': [label: 'Claude Desktop', token: 'client-1']]
        stateMap.nextClientTokenId == 2
        script._primaryAccessToken() == 'main'

        and: 'the new client starts with every grantable tool on, and no main-token-only tool'
        def written = sharedAppStub.settingsStore['clientTools_1'] as Map
        written.type == 'enum'
        def granted = written.value as List
        granted as Set == script._grantableToolOptions().keySet() as Set
        granted.contains('hub_list_modes')
        !granted.contains('hub_update_mcp_settings')
        !granted.contains('hub_update_package')
    }

    def "a legacy tool granted to a client stays a picker option while the engine is hidden, and Select all keeps it"() {
        given: 'the page saves only the values it offers'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        settingsMap.clientTools_1 = ['hub_get_custom_rule', 'hub_list_rules']

        when:
        def options = script._clientToolOptions('1')
        script.appButtonHandler('clientToolsAll_1')

        then:
        options.containsKey('hub_get_custom_rule')
        !options.containsKey('hub_test_custom_rule')
        def saved = (sharedAppStub.settingsStore['clientTools_1'] as Map).value
        saved.contains('hub_get_custom_rule')
        saved.contains('hub_list_modes')
    }

    @spock.lang.Unroll
    def "an API access change to #tools keeps a hidden legacy grant: #kept"() {
        given:
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        settingsMap.clientTools_1 = ['hub_get_custom_rule', 'hub_list_rules']

        when:
        manage([action: 'update', clientId: '1', access: [tools: tools]])

        then:
        def saved = (sharedAppStub.settingsStore['clientTools_1'] as Map).value as List
        saved.contains('hub_get_custom_rule') == kept
        saved.contains('hub_list_modes') == (tools as boolean)
        saved.size() == saved.toSet().size()

        where:
        tools                                     | kept
        ['hub_list_modes']                        | true
        ['hub_list_modes', 'hub_get_custom_rule'] | true
        'all'                                     | true
        []                                        | false
    }

    @spock.lang.Unroll
    def "a client's access says how many saved grants it cannot show (shown=#shown)"() {
        given:
        settingsMap.enableCustomRuleReadOnly = shown
        settingsMap.clientTools_1 = ['hub_get_custom_rule', 'hub_list_rules']

        when:
        def view = script._clientAccessView('1')

        then:
        view.tools == (shown ? ['hub_get_custom_rule', 'hub_list_rules'] : ['hub_list_rules'])
        shown ? view.note == null : view.note.startsWith('1 more saved grant')
        !(view.note ?: '').contains('custom')

        where:
        shown << [true, false]
    }

    def "with the legacy engine shown an API list without a legacy tool removes it"() {
        given:
        settingsMap.enableCustomRuleReadOnly = true
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        settingsMap.clientTools_1 = ['hub_get_custom_rule', 'hub_list_rules']

        when:
        manage([action: 'update', clientId: '1', access: [tools: ['hub_list_modes']]])

        then:
        (sharedAppStub.settingsStore['clientTools_1'] as Map).value == ['hub_list_modes']
    }

    def "Select all and Deselect all set or clear only that client's tools"() {
        given:
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a'], '2': [label: 'Beta', token: 'client-b']]
        sharedAppStub.settingsStore['clientTools_1'] = ['hub_list_modes']
        sharedAppStub.settingsStore['clientTools_2'] = ['hub_list_rooms']

        when:
        script.appButtonHandler('clientToolsAll_1')

        then:
        ((sharedAppStub.settingsStore['clientTools_1'] as Map).value as Set) == script._grantableToolOptions().keySet() as Set
        sharedAppStub.settingsStore['clientTools_2'] == ['hub_list_rooms']

        when:
        script.appButtonHandler('clientToolsNone_1')

        then:
        !sharedAppStub.settingsStore.containsKey('clientTools_1')
        sharedAppStub.settingsStore['clientTools_2'] == ['hub_list_rooms']

        when: 'a button for a client that no longer exists changes nothing'
        script.appButtonHandler('clientToolsAll_9')

        then:
        !sharedAppStub.settingsStore.containsKey('clientTools_9')
    }

    def "a hub that cannot issue a token creates no client and says so"() {
        given:
        createThrows = true
        settingsMap.newClientTokenLabel = 'Old Firmware'
        script.metaClass.mcpLogError = { String component, String msg, Exception e = null, String ruleId = null -> }

        when:
        script.appButtonHandler('createClientTokenBtn')

        then:
        !stateMap.clientTokens
        stateMap.nextClientTokenId == null
        stateMap.clientTokenNotice.contains('the hub did not issue one. Nothing changed')
    }

    def "a revoke leaves no empty entry in the hub's token list, wherever the token sat"() {
        given:
        stateMap.accessToken = tokens
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        script.appButtonHandler('revokeClientToken_1')

        then: 'a reader that takes the whole value as the main token still gets just the main token'
        stateMap.accessToken == expected

        where:
        tokens                  | expected
        'main,client-a'         | 'main'
        'main,client-a,client-b'| 'main,client-b'
    }

    def "a failed revoke or rotate is shown on the page"() {
        given:
        revokeSticks = false
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        script.appButtonHandler('revokeClientToken_1')

        then:
        stateMap.clientTokenNotice.contains("'Alpha' was not revoked")
    }

    def "ids are never reused after a revoke"() {
        given:
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        stateMap.nextClientTokenId = 2
        settingsMap.newClientTokenLabel = 'Beta'

        when:
        script.appButtonHandler('revokeClientToken_1')
        script.appButtonHandler('createClientTokenBtn')

        then:
        stateMap.clientTokens == ['2': [label: 'Beta', token: 'client-1']]
    }

    @spock.lang.Unroll
    def "an unusable client name creates nothing: '#label'"() {
        given:
        stateMap.clientTokens = ['1': [label: 'Phone', token: 'client-0']]
        settingsMap.newClientTokenLabel = label

        when:
        script.appButtonHandler('createClientTokenBtn')

        then: 'nothing is created and the page says why'
        calls.isEmpty()
        stateMap.clientTokens == ['1': [label: 'Phone', token: 'client-0']]
        stateMap.clientTokenNotice.startsWith('No token created')

        where:
        label << ['', 'a,b', 'x' * 41, 'Phone']
    }

    def "revoking a client token removes only that client, its access settings, and retires the token"() {
        given:
        stateMap.accessToken = 'main,client-a,client-b'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a'], '2': [label: 'Beta', token: 'client-b']]
        def accessKeys = ['clientTools', 'clientRead', 'clientWrite', 'clientLocal', 'clientCloud', 'clientToolNumber']
        accessKeys.each { sharedAppStub.settingsStore["${it}_2".toString()] = 'x' }
        sharedAppStub.settingsStore['clientTools_1'] = ['hub_list_rooms']

        when:
        script.appButtonHandler('revokeClientToken_2')

        then:
        calls == ['revoke:client-b']
        stateMap.clientTokens == ['1': [label: 'Alpha', token: 'client-a']]
        stateMap.accessToken == 'main,client-a'
        accessKeys.every { !sharedAppStub.settingsStore.containsKey("${it}_2".toString()) }
        sharedAppStub.settingsStore['clientTools_1'] == ['hub_list_rooms']
        script._isRetiredAccessToken('client-b')
        !script._isRetiredAccessToken('client-a')
    }

    def "a revoke the hub does not apply keeps the client listed (fails closed)"() {
        given:
        revokeSticks = false
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        script.appButtonHandler('revokeClientToken_1')

        then: 'the token is still in the list, so it must stay visible and revocable'
        calls == ['revoke:client-a']
        stateMap.clientTokens == ['1': [label: 'Alpha', token: 'client-a']]
        !script._isRetiredAccessToken('client-a')
    }

    def "rotating a client token swaps in the new token and retires the old one"() {
        given:
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        script.appButtonHandler('rotateClientToken_1')

        then:
        calls == ['reset:client-a']
        stateMap.clientTokens == ['1': [label: 'Alpha', token: 'client-a-rotated']]
        script._isRetiredAccessToken('client-a')
        script._primaryAccessToken() == 'main'
    }

    def "response redaction masks every per-client token and keeps the client names"() {
        given:
        settingsMap.redactAccessTokens = true

        expect:
        script._redactAccessTokens([state: [clientTokens: ['1': [label: 'Alpha', token: 'client-a']], accessToken: 'main,client-a']]) ==
            [state: [clientTokens: ['1': [label: 'Alpha', token: '***redacted (access token)***']],
                     accessToken: '***redacted (access token)***']]

        and: 'the same map serialized into a string'
        !script._redactAccessTokens('{"clientTokens":{"1":{"label":"Alpha","token":"client-a"}}}').contains('client-a')
    }

    def "regenerating the main token rotates only it while client tokens exist, and retires the old one"() {
        given:
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        script.appButtonHandler('regenerateTokenBtn')

        then: 'createAccessToken (which wipes every token) is not used'
        calls == ['reset:main']
        stateMap.accessToken == 'main-rotated,client-a'
        script._primaryAccessToken() == 'main-rotated'
        script._isRetiredAccessToken('main')
    }

    def "regenerating without client tokens keeps the original full re-issue"() {
        when:
        script.appButtonHandler('regenerateTokenBtn')

        then:
        calls == ['create']
        stateMap.accessToken == 'main-new'
        script._isRetiredAccessToken('main')
    }

    def "a retired token is forgotten after ten minutes"() {
        given:
        script._retireAccessToken('old')
        def at = stateMap.retiredTokenHashes.values().first() as Long
        stateMap.retiredTokenHashes = stateMap.retiredTokenHashes.collectEntries { h, t -> [(h): at - 600001L] }

        expect:
        !script._isRetiredAccessToken('old')
    }

    private Map manage(Map op) {
        settingsMap.enableDeveloperMode = true
        stateMap.lastBackupTimestamp = 1234567890000L  // HarnessSpec's fixed now()
        return script.toolUpdateMcpSettings([confirm: true, clientToken: op]) as Map
    }

    def "hub_update_mcp_settings clientToken: create with access, list, update, rotate, revoke"() {
        when:
        def created = manage([action: 'create', label: 'Agent', access: [tools: ['hub_list_modes', 'hub_get_tool_guide'], write: false]])

        then: 'the token comes back with its URLs, and access is applied (the always-on guide is dropped from the list)'
        created.success == true
        created.clientId == '1'
        created.token == 'client-1'
        created.localUrl == 'http://hub/apps/api/1/mcp?access_token=client-1'
        (sharedAppStub.settingsStore['clientTools_1'] as Map).value == ['hub_list_modes']
        (sharedAppStub.settingsStore['clientWrite_1'] as Map).value == false

        when:
        settingsMap['clientTools_1'] = ['hub_list_modes']
        settingsMap['clientWrite_1'] = false
        def listed = manage([action: 'list'])

        then:
        listed.clients == [[clientId: '1', label: 'Agent', token: 'client-1',
                            access: [tools: ['hub_list_modes'], read: true, write: false, local: true, cloud: true, toolNumber: 'main']]]

        when:
        def updated = manage([action: 'update', clientId: '1', access: [cloud: false, toolNumber: '7', tools: 'all']])

        then:
        updated.success == true
        (sharedAppStub.settingsStore['clientCloud_1'] as Map).value == false
        (sharedAppStub.settingsStore['clientToolNumber_1'] as Map).value == '7'
        ((sharedAppStub.settingsStore['clientTools_1'] as Map).value as Set) == script._grantableToolOptions().keySet() as Set

        when:
        def contextsField = script.class.getDeclaredField('NATIVE_FORM_CONTEXTS')
        contextsField.accessible = true
        Map contexts = contextsField.get(null) as Map
        contexts.clear()
        contexts.put(script._nfClientKey('1'), [appId: 42L, expires: Long.MAX_VALUE, bytes: 10])
        contexts.put(script._nfClientKey('2'), [appId: 42L, expires: Long.MAX_VALUE, bytes: 10])
        def recordsField = script.class.getDeclaredField('NATIVE_FORM_OVERSIZED')
        recordsField.accessible = true
        Map records = recordsField.get(null) as Map
        records.clear()
        records.put(script._nfClientKey('1'), [appId: 43L, page: 'big', expires: Long.MAX_VALUE])
        records.put(script._nfClientKey('2'), [appId: 43L, page: 'big', expires: Long.MAX_VALUE])
        def rotated = manage([action: 'rotate', clientId: '1'])
        boolean keptAfterRotate = contexts.containsKey(script._nfClientKey('1'))
        def revoked = manage([action: 'revoke', clientId: '1'])

        then:
        rotated.success == true
        rotated.token == 'client-1-rotated'
        script._isRetiredAccessToken('client-1')
        revoked.success == true
        !stateMap.clientTokens
        script._isRetiredAccessToken('client-1-rotated')
        and: 'the revoked client\'s kept form page goes with it; a rotation keeps it, and other callers keep theirs'
        keptAfterRotate
        new HashSet(contexts.keySet()) == [script._nfClientKey('2')] as Set
        new HashSet(records.keySet()) == [script._nfClientKey('2')] as Set

        cleanup:
        contexts?.clear()
        records?.clear()
    }

    @spock.lang.Unroll
    def "hub_update_mcp_settings clientToken refuses #reason before anything changes"() {
        given:
        stateMap.accessToken = 'main,client-a'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        manage(op)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(expected)
        calls.isEmpty()
        stateMap.clientTokens == ['1': [label: 'Alpha', token: 'client-a']]

        where:
        reason                   | op                                                                    | expected
        'a main-token-only tool' | [action: 'create', label: 'New', access: [tools: ['hub_update_package']]] | 'work only with the main token'
        'an unknown tool'        | [action: 'update', clientId: '1', access: [tools: ['hub_no_such']]]  | 'Unknown tool names'
        'a bad tool number'      | [action: 'update', clientId: '1', access: [toolNumber: '12']]        | 'toolNumber must be'
        'a non-boolean switch'   | [action: 'update', clientId: '1', access: [read: 'maybe']]           | 'access.read must be true or false'
        'an unknown access key'  | [action: 'update', clientId: '1', access: [devices: ['5']]]          | 'Unknown clientToken.access keys'
        'an unknown key'         | [action: 'list', clientID: '1']                                       | 'Unknown clientToken keys: [clientID]. Allowed: action, clientId, label, access. Nothing was changed.'
        'an unknown key first'   | [action: 'revoke', clientID: '1', label: 'x']                         | 'Unknown clientToken keys: [clientID]'
        'a label on update'      | [action: 'update', clientId: '1', access: [read: true], label: 'x']  | "clientToken action 'update' does not take: label. It takes: action, clientId, access. Nothing was changed."
        'a label on list'        | [action: 'list', label: 'x']                                          | "clientToken action 'list' does not take: label. It takes: action. Nothing was changed."
        'a clientId on create'   | [action: 'create', label: 'New', clientId: '1']                      | "clientToken action 'create' does not take: clientId. It takes: action, label, access. Nothing was changed."
        'access on rotate'       | [action: 'rotate', clientId: '1', access: [read: true]]              | "clientToken action 'rotate' does not take: access. It takes: action, clientId. Nothing was changed."
        'keys on revokeUntracked' | [action: 'revokeUntracked', label: 'x', clientId: '1']              | "clientToken action 'revokeUntracked' does not take: clientId, label. It takes: action. Nothing was changed."
        'an unused key first'    | [action: 'update', clientId: '9', access: [read: true], label: 'x']  | "clientToken action 'update' does not take: label."
        'a missing clientId'     | [action: 'revoke']                                                    | 'clientId is required'
        'an unknown clientId'    | [action: 'rotate', clientId: '9']                                     | 'No client token with clientId 9'
        'an unknown action'      | [action: 'delete', clientId: '1']                                     | 'clientToken.action must be one of list, create, update, rotate, revoke, revokeUntracked (got: delete).'
        'a missing action'       | [clientId: '1']                                                       | 'clientToken.action must be one of list, create, update, rotate, revoke, revokeUntracked (got: null).'
    }

    def "a clientToken #action the hub refuses returns the hub's own words"() {
        given:
        stateMap.accessToken = 'main,client-a,orphan-1'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]
        hubSays = 'OAuth is not enabled for this App'
        script.metaClass.mcpLogError = { String component, String msg, Exception e = null, String ruleId = null -> }

        when:
        def result = manage(op)

        then:
        result.success == false
        result.error.contains("The hub said: OAuth is not enabled for this App (${hubCall})")
        !result.error.contains('check the hub logs')
        stateMap.clientTokens.keySet() == ['1'] as Set

        where:
        action            | op                                     | hubCall
        'create'          | [action: 'create', label: 'New']       | 'create'
        'rotate'          | [action: 'rotate', clientId: '1']      | 'rotate'
        'revoke'          | [action: 'revoke', clientId: '1']      | 'revoke'
        'revokeUntracked' | [action: 'revokeUntracked']            | 'revoke'
    }

    def "clientToken changes leave audit lines at the default ERROR log level, and never the token"() {
        given:
        settingsMap.mcpLogLevel = 'error'
        seedDebugLogHistory([entries: [], config: [logLevel: 'error', maxEntries: 100]])
        stateMap.accessToken = 'main,orphan-1'

        when:
        def created = manage([action: 'create', label: 'Agent'])
        manage([action: 'update', clientId: '1', access: [cloud: false]])
        manage([action: 'rotate', clientId: '1'])
        manage([action: 'revoke', clientId: '1'])
        manage([action: 'revokeUntracked'])

        then:
        def lines = script.getDebugLogEntries().findAll { it.component == 'developer-mode' }
        lines*.level.unique() == ['warn']
        lines*.message == [
            "hub_update_mcp_settings clientToken: created client 'Agent' (id 1)",
            'hub_update_mcp_settings clientToken: updated access of client id 1: [clientCloud_1]',
            'hub_update_mcp_settings clientToken: rotated client id 1',
            'hub_update_mcp_settings clientToken: revoked client id 1',
            'hub_update_mcp_settings clientToken: revoked 1 untracked token(s)']
        !lines.any { it.message.contains(created.token as String) }
    }

    def "clientToken revokeUntracked revokes only the tokens that belong to no client, and redaction masks returned tokens"() {
        given:
        stateMap.accessToken = 'main,client-a,orphan-1'
        stateMap.clientTokens = ['1': [label: 'Alpha', token: 'client-a']]

        when:
        def listed = manage([action: 'list'])
        def cleaned = manage([action: 'revokeUntracked'])

        then:
        listed.untrackedTokens == 1
        cleaned == [success: true, revoked: 1]
        calls == ['revoke:orphan-1']
        stateMap.accessToken == 'main,client-a'
        script._isRetiredAccessToken('orphan-1')

        when:
        settingsMap.redactAccessTokens = true
        def masked = manage([action: 'list'])

        then:
        masked.clients*.token == ['***redacted (access token)***']
    }

    def "clientToken is refused alongside settings, and the tool still needs Developer Mode"() {
        when:
        settingsMap.enableDeveloperMode = true
        stateMap.lastBackupTimestamp = 1234567890000L
        script.toolUpdateMcpSettings([confirm: true, clientToken: [action: 'list'], settings: [mcpLogLevel: 'warn']])

        then:
        def both = thrown(IllegalArgumentException)
        both.message.contains('without settings')

        when:
        settingsMap.enableDeveloperMode = false
        script.toolUpdateMcpSettings([confirm: true, clientToken: [action: 'list']])

        then:
        def off = thrown(IllegalArgumentException)
        off.message.contains('Developer Mode tools are disabled')
    }

    def "_primaryAccessToken reads the first token of the comma-joined list"() {
        expect:
        script._primaryAccessToken() == 'main'

        when:
        stateMap.accessToken = 'p1, c1,c2'

        then:
        script._primaryAccessToken() == 'p1'
    }
}
