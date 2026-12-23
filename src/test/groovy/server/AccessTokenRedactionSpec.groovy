package server

import groovy.json.JsonOutput
import support.ToolSpecBase

/**
 * redactAccessTokens (Advanced page): _renderToolResult replaces OAuth access tokens in every
 * tool result. Off by default, so app pages come back exactly as the hub renders them.
 * Driven through hub_get_app_config, the read that returns app pages with their endpoint URLs.
 */
class AccessTokenRedactionSpec extends ToolSpecBase {

    private static final String TOKEN = '0f8e2c1a-1111-2222-3333-444455556666'
    private static final String MARKER = '***redacted (access token)***'
    private static final String PASSWORD_MARKER = '***redacted (password)***'

    // Every setting typed as free text, so of hub_get_app_config's own settings redaction only the
    // credential-name rule applies to them.
    private static String statusJson() {
        JsonOutput.toJson([installedApp: [id: 35], appState: [],
                           appSettings: ['accessToken', 'pinToken', 'exported'].collect { n -> [name: n, type: 'text'] }])
    }

    private static String appPageJson() {
        JsonOutput.toJson([
            app: [id: 35, trueLabel: 'MCP Rule Server', label: 'MCP Rule Server', name: 'MCP Rule Server',
                  installed: true, appType: [name: 'MCP Rule Server', namespace: 'mcp']],
            configPage: [name: 'mainPage', title: 'MCP Rule Server', install: true, sections: [[
                title: 'Endpoints',
                input: [[element: 'input', name: 'accessToken', type: 'text', title: 'Token', value: TOKEN]],
                body: [
                    [element: 'paragraph', description: "<code>http://192.168.1.2/apps/api/35/mcp?access_token=${TOKEN}&debug=1</code>"],
                    [element: 'paragraph', description: 'Version: 4.5.2']
                ]
            ]]],
            settings: [accessToken: TOKEN, pinToken: '1234',
                       exported: JsonOutput.toJson([access_token: TOKEN, name: 'kept'])],
            childApps: []
        ])
    }

    void cleanup() { script.callerClient = null }

    // Live: hub_get_source of an app holding "http://h/x?accessToken=${state.accessToken}&a=1" read the expression as
    // the marker, so writing that source back would have broken the app.
    def "a Groovy expression after an access-token parameter is source code, never a token, and stays"() {
        expect:
        script._redactAccessTokens(text) == expected

        where:
        text                                                              || expected
        'def u() { "http://h/x?accessToken=${state.accessToken}&a=1" }'   || 'def u() { "http://h/x?accessToken=${state.accessToken}&a=1" }'
        'def u() { "http://h/x?access_token=$token&a=1" }'                || 'def u() { "http://h/x?access_token=$token&a=1" }'
        'http://h/x?accessToken=TOK1&a=1'                                 || 'http://h/x?accessToken=' + MARKER + '&a=1'
    }

    // JSON inside a log line or another string carries its quotes escaped, once or twice.
    @spock.lang.Unroll
    def "an access token between escaped quotes is masked and its closing quote stays escaped: #text"() {
        expect:
        script._redactAccessTokens(text) == expected
        script._redactAccessTokens(expected) == expected

        where:
        text                                       | expected
        '/x?access_token=\\"TOK-1\\" next'         | '/x?access_token=\\"' + MARKER + '\\" next'
        '/x?access_token=\\\\\\"TOK-1\\\\\\" next' | '/x?access_token=\\\\\\"' + MARKER + '\\\\\\" next'
        '{\\"access_token\\":\\"TOK-1\\",\\"a\\":1}' | '{\\"access_token\\":\\"' + MARKER + '\\",\\"a\\":1}'
        '{\\"href\\":\\"/x?access_token=TOK-1\\"}'  | '{\\"href\\":\\"/x?access_token=' + MARKER + '\\"}'
        '/x?access_token=\\"<redacted>\\" next'     | '/x?access_token=\\"<redacted>\\" next'
        '/x?access_token=\\"${state.accessToken}\\"' | '/x?access_token=\\"${state.accessToken}\\"'
    }

    // A value that is exactly the marker stays; one that only starts with marker text is masked whole.
    def "an access token that only starts with a marker is masked whole"() {
        expect:
        script._redactAccessTokens(text) == expected

        where:
        text                                                          || expected
        'http://h/?access_token=' + MARKER + '&a=1'                    || 'http://h/?access_token=' + MARKER + '&a=1'
        'http://h/?access_token=' + MARKER                             || 'http://h/?access_token=' + MARKER
        'http://h/?access_token=***redactedSECRET&a=1'                 || 'http://h/?access_token=' + MARKER + '&a=1'
        'http://h/?access_token=' + MARKER + 'SECRET&a=1'              || 'http://h/?access_token=' + MARKER + '&a=1'
        'http://h/?access_token=' + PASSWORD_MARKER + 'SECRET&a=1'     || 'http://h/?access_token=' + MARKER + '&a=1'
        'http://h/?access_token=A' + MARKER + 'B c'                    || 'http://h/?access_token=' + MARKER + ' c'
        'http://h/?access_token=' + PASSWORD_MARKER + '&a=1'           || 'http://h/?access_token=' + MARKER + '&a=1'
    }

    // The URL-secret scan leaves an access token to the token pass, which masks it whole, a password marker in it included.
    @spock.lang.Unroll
    def "an access token holding a URL password reads whole as the token marker (Hide passwords #pw)"() {
        given:
        settingsMap.redactCredentials = pw
        settingsMap.redactAccessTokens = true
        String text = 'feed http://h/?access_token=x://u:SECRETPW@h2/rest&a=1 end'

        expect:
        script._redactAccessTokens(script._ruleSecretsMasked(text, [names: [], codes: []])) == 'feed http://h/?access_token=' + MARKER + '&a=1 end'

        where:
        pw << [true, false]
    }

    @spock.lang.Unroll
    def "tokens come back unchanged when redactAccessTokens is off (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/installedapp/configure/json/35') { params -> appPageJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> statusJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])
        def inner = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        inner.page.sections[0].paragraphs[0].contains("access_token=${TOKEN}&debug=1")
        inner.page.sections[0].inputs.find { it.name == 'accessToken' }.value == TOKEN
        inner.settings.accessToken == TOKEN
        inner.settings.exported.contains("\"access_token\":\"${TOKEN}\"")

        and: 'other credential-named settings are redacted whatever this toggle says'
        inner.settings.pinToken == PASSWORD_MARKER

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "every token shape is redacted when redactAccessTokens is on (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        hubGet.register('/installedapp/configure/json/35') { params -> appPageJson() }
        hubGet.register('/installedapp/statusJson/35') { params -> statusJson() }

        when:
        def response = mcpDriver.callTool('hub_get_app_config', [appId: 35, includeSettings: true])
        def inner = mcpDriver.parseInner(response)

        then:
        !response.result.isError
        !response.result.content[0].text.contains(TOKEN)
        inner.page.sections[0].paragraphs[0].contains("access_token=${MARKER}&debug=1")
        inner.page.sections[0].paragraphs[1] == 'Version: 4.5.2'
        inner.page.sections[0].inputs.find { it.name == 'accessToken' }.value == MARKER
        inner.settings.accessToken == MARKER
        inner.settings.pinToken == PASSWORD_MARKER
        inner.settings.exported.contains("\"access_token\":\"${MARKER}\"")
        inner.settings.exported.contains('"name":"kept"')

        where:
        useGateways << [true, false]
    }

    def "a client caller reads an accessToken page input redacted with the toggle off"() {
        given:
        script.callerClient = [id: 'c1']
        hubGet.register('/installedapp/configure/json/35') { params -> appPageJson() }

        when:
        def result = script.toolGetAppConfig([appId: 35])

        then:
        result.page.sections[0].inputs.find { it.name == 'accessToken' }.value == MARKER
    }

    // A rule's local named accessToken sits in allLocalVars as {type, value}: its value is the token, whatever it holds.
    def "a token key holding a {type, value} local has its value masked whole; any other structure is walked"() {
        when:
        def out = script._redactAccessTokens([accessToken: [type: 'string', value: "x?access_token=${TOKEN}"], list: ["a", 1, null],
                                              access_token: [[note: "x?access_token=${TOKEN}"]]])

        then:
        out == [accessToken: [type: 'string', value: MARKER], list: ["a", 1, null], access_token: [[note: "x?access_token=${MARKER}".toString()]]]
    }

    @spock.lang.Unroll
    def "an accessToken held as a {name, value} row inside a state value follows the toggle (redactAccessTokens=#on)"() {
        given:
        settingsMap.redactAccessTokens = on
        hubGet.register('/installedapp/statusJson/35') { params ->
            JsonOutput.toJson([installedApp: [id: 35], appSettings: [], eventSubscriptions: [], scheduledJobs: [],
                               appState: [[name: 'cache', value: [[name: 'accessToken', value: TOKEN], [name: 'room', value: 'den']]]]])
        }

        when:
        def rows = script._appStatusRead(35).appState.find { it.name == 'cache' }.value

        then:
        rows == [[name: 'accessToken', value: on ? MARKER : TOKEN], [name: 'room', value: 'den']]

        where:
        on << [true, false]
    }
}
