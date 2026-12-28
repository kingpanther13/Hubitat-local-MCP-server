package server

import support.HubHttpException
import support.TestHub
import support.TestLocation
import support.ToolSpecBase
import spock.lang.Shared
import spock.lang.Unroll
import groovy.json.JsonSlurper

/**
 * Spec for the Hub Mesh tools in libraries/mcp-system-lib.groovy (issue #431 item 2):
 *   toolGetHubMesh    -> hub_get_hub_mesh    (read)
 *   toolUpdateHubMesh -> hub_update_hub_mesh (PATCH-like write)
 *
 * Hub Mesh is Hubitat's hub-to-hub device/variable sharing between hubs on the same LAN --
 * NOT the Z-Wave/Zigbee radio mesh. Wire format RE'd from the Vue Hub Mesh page in
 * resources/hub2-source/vue-hub2-hub-mesh.min.js, except the always-fetch routes, which are on no hub
 * page (all catalogued in that folder's README):
 *
 *   READ:  GET /hub2/hubMeshJson -> {hubList, hubMeshToken, hubMeshEnabled, fullRefreshInterval,
 *          sharedDevices, privateDevices, localLinkedDevices, availableLinkedDevices,
 *          localHubVariables, sharedHubVariables, localLinkedHubVariables,
 *          availableLinkedHubVariables, modeHubId, modeHubName, migrationSourceHubs, migrationDestinationHubs}
 *   WRITE: GET /hub/advanced/{enable,disable}HubMesh          (text: enabled|disabled, please reboot)
 *          GET /device/setHubMeshFullRefreshInterval/<seconds>
 *          GET /hub/advanced/{enable,disable}HubMeshAlwaysFetchOnFullRefresh  (text: enabled / disabled)
 *          GET /hub/advanced/isHubMeshAlwaysFetchOnFullRefreshEnabled         (text: true / false)
 *          GET /device/followModes/<hubId|none>
 *          POST /device/setHubMeshToken {"hubId": "<uuid>", "token": "..."}
 *          GET /device/hubMeshFullRefreshNow, /device/hubMeshReconnect  (text: ok)
 *          GET /device/generateHubMeshToken  (text: the new token itself)
 *          GET /device/migrateAllLinkedDevices?sourceHub=<id>&targetHub=<id>  (text: empty = done)
 *
 * The read goes through the main app's _meshJson(), which returns null for any unreadable answer.
 *
 * The GETs are stubbed via hubGet.register; the POST is captured via
 * script.metaClass.hubInternalPostJson (the dispatch cheat sheet in docs/testing.md).
 */
class ToolHubMeshSpec extends ToolSpecBase {

    // A /hub2/hubMeshJson payload in the live shape (current firmware): UUID hub ids and every
    // key the Vue populatePage() reads, with the row keys the hub really sends.
    private static final String HUB_A = '6f1c2b9e-0d4a-4f3e-9a51-2c7d8e9f0a1b'
    private static final String HUB_B = 'a3b4c5d6-e7f8-4a9b-8c0d-1e2f3a4b5c6d'
    private static final String ALWAYS_FETCH = '/hub/advanced/isHubMeshAlwaysFetchOnFullRefreshEnabled'
    private static final String MESH_JSON = """{
        "hubList": [
            {"active": true, "bootId": 7, "deviceIds": [401], "hubId": "${HUB_A}", "hubVarNames": ["loftMode"],
             "ipAddress": "192.168.1.42", "lastActive": 1765700000000, "name": "Loft Hub", "offline": false,
             "syncGeneration": 3, "uiSSLOnly": false, "uiSecurityEnabled": false, "warning": null},
            {"active": false, "bootId": 2, "deviceIds": [], "hubId": "${HUB_B}", "hubVarNames": [],
             "ipAddress": "192.168.1.43", "lastActive": 1765600000000, "name": "Garage Hub", "offline": true,
             "syncGeneration": 1, "uiSSLOnly": false, "uiSecurityEnabled": true, "warning": "Not connected"}
        ],
        "hubMeshToken": "tok-abc-123",
        "hubMeshEnabled": true,
        "fullRefreshInterval": 300,
        "sharedDevices": [{"appsUsing": ["Evening Rule"], "childCount": 0, "hubAvailable": true, "id": 101,
                           "name": "Porch Light", "sourceHubId": null}],
        "privateDevices": [
            {"id": 201, "name": "Private A", "childCount": 0},
            {"id": 202, "name": "Private B", "childCount": 0},
            {"id": 203, "name": "Private C", "childCount": 0}
        ],
        "localLinkedDevices": [{"id": 301, "name": "Loft Lamp", "childCount": 0, "appsUsing": ["Evening Rule"],
                                "sourceHubId": "${HUB_A}"}],
        "availableLinkedDevices": [
            {"childCount": 0, "childDevice": false, "deviceDisplayName": "Loft Fan", "deviceId": 401,
             "hubId": "${HUB_A}", "hubIpAddress": "192.168.1.42", "hubName": "Loft Hub", "linkedLocally": false}
        ],
        "localHubVariables": [{"name": "alpha", "type": "string"}, {"name": "beta", "type": "number"}],
        "sharedHubVariables": [{"name": "alpha", "type": "string"}],
        "localLinkedHubVariables": [{"name": "loftTemp on Loft Hub", "type": "number", "sourceVarName": "loftTemp",
                                     "sourceHubId": "${HUB_A}"}],
        "availableLinkedHubVariables": [{"name": "loftMode", "type": "string", "hubName": "Loft Hub", "hubId": "${HUB_A}",
                                         "linkedLocally": false}],
        "modeHubId": "${HUB_A}",
        "modeHubName": "Loft Hub",
        "migrationSourceHubs": [{"id": "${HUB_B}", "name": "Garage Hub"}],
        "migrationDestinationHubs": [{"id": "${HUB_A}", "name": "Loft Hub"}]
    }"""

    @Shared private TestLocation sharedLocation = new TestLocation()

    private Map posted   // captured POST: [path: ..., body: <parsed JSON map>, raw: <json text>]

    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    def setup() {
        sharedLocation.hub = new TestHub()
        posted = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            posted.path = path
            posted.raw = body
            posted.body = new JsonSlurper().parseText(body)
            return [:]   // the real endpoint answers 200 {} on success
        }
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    private void stubMeshLists(String json = MESH_JSON) {
        hubGet.register('/hub2/hubMeshJson') { params -> json }
    }

    // The hub holds 300 seconds until the write, then `stored`.
    private void stubInterval(int given, int stored) {
        boolean sent = false
        hubGet.register("/device/setHubMeshFullRefreshInterval/${given}".toString()) { params -> sent = true; 'ok' }
        hubGet.register('/hub2/hubMeshJson') { params -> sent ? MESH_JSON.replace('"fullRefreshInterval": 300', "\"fullRefreshInterval\": ${stored}") : MESH_JSON }
    }

    // The token is a new one once the regenerate call ran.
    private void stubTokenChange() {
        boolean changed = false
        hubGet.register('/device/generateHubMeshToken') { params -> changed = true; 'tok-new-456' }
        hubGet.register('/hub2/hubMeshJson') { params -> changed ? MESH_JSON.replace('tok-abc-123', 'tok-new-456') : MESH_JSON }
    }

    // -----------------------------------------------------------------------
    // hub_get_hub_mesh -- read
    // -----------------------------------------------------------------------

    def "hub_get_hub_mesh passes every hub key through under the hub's own names"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }
        def hub = new JsonSlurper().parseText(MESH_JSON)

        when:
        def result = script.toolGetHubMesh([:])

        then: 'every key but the token and the two long lists comes back unchanged, plus success and the counts'
        result.success == true
        result.keySet() == (hub.keySet() - ['hubMeshToken', 'privateDevices', 'localHubVariables']) +
                ['success', 'privateDeviceCount', 'localHubVariableCount', 'alwaysFetchOnFullRefresh'] as Set
        (hub.keySet() - ['hubMeshToken', 'privateDevices', 'localHubVariables']).every { result[it] == hub[it] }

        and: 'the peers are the hub\'s own hubList rows (no renamed copy)'
        !result.containsKey('peers')
        result.hubList*.hubId == [HUB_A, HUB_B]
        result.hubList[1].warning == 'Not connected'

        and: 'the migrate options come through for hub_update_hub_mesh(migrateLinkedDevices)'
        result.migrationSourceHubs == [[id: HUB_B, name: 'Garage Hub']]
        result.migrationDestinationHubs == [[id: HUB_A, name: 'Loft Hub']]

        and: 'no note while Hub Mesh is on'
        !result.containsKey('note')
    }

    def "cursor pages the shared and linked lists together and keeps the settings on every page"() {
        given: '120 available devices, 60 shared devices and 1 linked variable'
        def rows = { int n -> groovy.json.JsonOutput.toJson((0..<n).collect { [id: it] }) }
        stubMeshLists("""{"hubMeshEnabled": true, "fullRefreshInterval": 300, "hubList": [{"hubId": "${HUB_A}"}],
            "availableLinkedDevices": ${rows(120)}, "sharedDevices": ${rows(60)}, "localLinkedHubVariables": ${rows(1)}}""")

        when:
        def pages = ['', '50', '100'].collect { script.toolGetHubMesh([cursor: it]) }
        def whole = script.toolGetHubMesh([:])

        then:
        pages*.nextCursor == ['50', '100', null]
        pages.collectMany { it.availableLinkedDevices*.id } == (0..<120).toList()
        pages.collectMany { it.sharedDevices*.id } == (0..<60).toList()
        pages*.localLinkedHubVariables*.size() == [1, 0, 0]
        pages.every { it.hubList*.hubId == [HUB_A] && it.fullRefreshInterval == 300 }

        and: 'without a cursor everything comes back'
        whole.availableLinkedDevices.size() == 120
        !whole.containsKey('nextCursor')
    }

    @Unroll
    def "a list of #size rows gives nextCursor #next on the first page"() {
        given:
        stubMeshLists(groovy.json.JsonOutput.toJson([hubList: [], sharedDevices: (0..<size).collect { [id: it] }]))

        when:
        def page = script.toolGetHubMesh([cursor: ''])

        then:
        page.sharedDevices.size() == Math.min(size, 50)
        page.nextCursor == next

        where:
        size | next
        0    | null
        50   | null
        51   | '50'
    }

    @Unroll
    def "cursor '#bad' is refused"() {
        given:
        stubMeshLists()

        when:
        script.toolGetHubMesh([cursor: bad])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)

        where:
        bad   | needle
        'abc' | 'nextCursor'
        '999' | "Start again with cursor=''"
    }

    def "hub_get_hub_mesh returns privateDevices and localHubVariables as COUNTS only"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when:
        def result = script.toolGetHubMesh([:])

        then:
        result.privateDeviceCount == 3
        result.localHubVariableCount == 2
        !result.containsKey('privateDevices')
        !result.containsKey('localHubVariables')
    }

    def "hub_get_hub_mesh omits hubMeshToken by default and includes it only with includeToken=true"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when: 'no args at all'
        def bare = script.toolGetHubMesh(null)

        then: 'the credential key is absent entirely, not merely null'
        !bare.containsKey('hubMeshToken')

        when: 'the opt-in flag is set'
        def withToken = script.toolGetHubMesh([includeToken: true])

        then:
        withToken.hubMeshToken == 'tok-abc-123'
        !withToken.containsKey('tokenNote')
    }

    @Unroll
    def "hub_get_hub_mesh rejects a non-boolean includeToken (#bad) rather than silently withholding the token"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when:
        script.toolGetHubMesh([includeToken: bad])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('includeToken')
        hubGet.calls.isEmpty()   // rejected before the read

        where:
        bad << ['true', 1, 'yes']
    }

    @Unroll
    def "hub_get_hub_mesh maps a modeHubId of #raw to 'none' (local modes), as the hub page does"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params ->
            '{"hubMeshEnabled": true, "fullRefreshInterval": 3600, "hubList": [], "modeHubId": ' + raw + ', ' +
            '"privateDevices": [], "localHubVariables": []}'
        }

        when:
        def result = script.toolGetHubMesh([includeToken: true])

        then:
        result.success == true
        result.modeHubId == 'none'
        result.privateDeviceCount == 0
        result.localHubVariableCount == 0

        and: 'a hub with no token reports the key as null, with no note'
        result.containsKey('hubMeshToken')
        result.hubMeshToken == null
        !result.containsKey('note')

        where: 'the hub answers an empty id after /device/followModes/none'
        raw << ['null', '""']
    }

    def "hub_get_hub_mesh notes the disable state and how to turn Hub Mesh on"() {
        given:
        hubGet.register('/hub2/hubMeshJson') { params -> '{"hubMeshEnabled": false, "hubList": []}' }

        when:
        def result = script.toolGetHubMesh([:])

        then:
        result.success == true
        result.hubMeshEnabled == false
        result.note.contains('DISABLED')
        result.note.contains('hub_update_hub_mesh')
        result.note.toLowerCase().contains('reboot')
    }

    @Unroll
    def "hub_get_hub_mesh returns one runtime-error contract when the read yields #label"() {
        given:
        hubGet.register('/hub2/hubMeshJson', response)

        when:
        def result = script.toolGetHubMesh([:])

        then: 'structured error, NOT a throw, with a retry hint and the radio-mesh steer'
        result.success == false
        result.error.contains('/hub2/hubMeshJson')
        result.error.contains(cause)
        result.note.contains('Retry')
        result.note.contains('hub_get_radio_details')

        where:
        label                  | cause                  | response
        'an empty body'        | 'empty answer'         | { params -> '' }
        'null'                 | 'empty answer'         | { params -> null }
        'a JSON array'         | 'not a JSON object'    | { params -> '[1, 2, 3]' }
        'a non-JSON HTML page' | 'not valid JSON'       | { params -> '<html>Not Found</html>' }
        'a failed request'     | '404 Not Found'        | { params -> throw new RuntimeException('404 Not Found') }
    }

    def "a mesh answer that cannot be parsed never puts the hub's text, mesh token included, in the error"() {
        given: 'a cut-off answer: the parser quotes the text around where it stopped'
        hubGet.register('/hub2/hubMeshJson') { params -> '{"hubMeshEnabled":true,"hubMeshToken":"tok-SECRET-123","hubList":[{"name":"x",' }
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null -> logged << message }

        when:
        def result = script.toolGetHubMesh([:])

        then:
        result.success == false
        result.error.contains('not valid JSON')
        !result.toString().contains('tok-SECRET-123')
        logged.any { it.contains('not valid JSON') }
        !logged.any { it.contains('tok-SECRET-123') }
    }

    // -----------------------------------------------------------------------
    // hub_update_hub_mesh -- validation (all of it must fire before any change)
    // -----------------------------------------------------------------------

    def "no settable field provided throws IllegalArgumentException listing the fields"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([:])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('enabled')
        ex.message.contains('fullRefreshInterval')
        ex.message.contains('modeHubId')
        ex.message.contains('peerHubId')
        ['refreshNow', 'reconnect', 'regenerateToken', 'migrateLinkedDevices'].every { ex.message.contains(it) }
        hubGet.calls.isEmpty()
        posted.isEmpty()
    }

    def "confirm alone is not a field to change"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('at least one field')
        hubGet.calls.isEmpty()
    }

    def "a null args map throws rather than silently succeeding"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh(null)

        then:
        thrown(IllegalArgumentException)
        hubGet.calls.isEmpty()
    }

    @Unroll
    def "fullRefreshInterval=#bad is rejected before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([fullRefreshInterval: bad])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fullRefreshInterval')
        hubGet.calls.isEmpty()

        where:
        bad << [-1, 'soon', null, '', 2147483648L, 300.7]   // 300.7: a fractional Number must not silently truncate to 300
    }

    @Unroll
    def "enabled=#bad is rejected -- it must be an actual boolean"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([enabled: bad])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('enabled')
        hubGet.calls.isEmpty()

        where:
        bad << ['true', 'yes', 1, null]
    }

    def "a non-boolean alwaysFetchOnFullRefresh is rejected before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([alwaysFetchOnFullRefresh: 'true'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('alwaysFetchOnFullRefresh must be a boolean')
        hubGet.calls.isEmpty()
    }

    @Unroll
    def "peer token pair: #label is rejected"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('peerHubId and peerToken')
        hubGet.calls.isEmpty()
        posted.isEmpty()

        where:
        label                       | args
        'peerHubId without token' | [peerHubId: '12']
        'peerToken without id'     | [peerToken: 'tok']
        'an empty peerHubId'      | [peerHubId: '  ', peerToken: 'tok']
        'an empty peerToken'       | [peerHubId: '12', peerToken: '']
    }

    def "an empty modeHubId is rejected before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([modeHubId: '   '])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('modeHubId')
        hubGet.calls.isEmpty()
    }

    def "validation fires before ANY leg runs even when an earlier field is valid"() {
        given: 'a valid enabled leg paired with a bad interval'
        enableWrite()
        hubGet.register('/hub/advanced/enableHubMesh') { params -> 'enabled, please reboot' }

        when:
        script.toolUpdateHubMesh([enabled: true, fullRefreshInterval: -1])

        then: 'the validation throw fires first, so the enable leg never reached the hub (safe to retry)'
        thrown(IllegalArgumentException)
        hubGet.calls.isEmpty()
    }

    // -----------------------------------------------------------------------
    // hub_update_hub_mesh -- the legs
    // -----------------------------------------------------------------------

    def "enabled=true fires GET /hub/advanced/enableHubMesh and notes the reboot requirement"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/enableHubMesh') { params -> 'enabled, please reboot' }

        when:
        def result = script.toolUpdateHubMesh([enabled: true])

        then:
        result.success == true
        result.applied == ['enabled']
        hubGet.calls.any { it.path == '/hub/advanced/enableHubMesh' }
        result.note.contains('REBOOT')
        result.note.contains('hub_reboot')

        and: 'most replies carry no new value, so the note asks for a read-back'
        result.note.contains('does not prove a setting changed')
    }

    def "enabled=false fires GET /hub/advanced/disableHubMesh"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/disableHubMesh') { params -> 'disabled, please reboot' }

        when:
        def result = script.toolUpdateHubMesh([enabled: false])

        then:
        result.success == true
        result.applied == ['enabled']
        hubGet.calls.any { it.path == '/hub/advanced/disableHubMesh' }
        hubGet.calls.every { it.path != '/hub/advanced/enableHubMesh' }
        result.note.contains('REBOOT')
    }

    @Unroll
    def "fullRefreshInterval=#given fires GET /device/setHubMeshFullRefreshInterval/#expected"() {
        given:
        enableWrite()
        hubGet.register("/device/setHubMeshFullRefreshInterval/${expected}") { params -> 'ok' }
        stubMeshLists(MESH_JSON.replace('"fullRefreshInterval": 300', "\"fullRefreshInterval\": ${expected}"))

        when:
        def result = script.toolUpdateHubMesh([fullRefreshInterval: given])

        then:
        result.success == true
        result.applied == ['fullRefreshInterval']
        hubGet.calls.any { it.path == "/device/setHubMeshFullRefreshInterval/${expected}" }
        // an interval-only call must NOT touch enable/disable
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }

        where:
        given  | expected
        300    | 300
        0      | 0
        120    | 120
        3600   | 3600
        '300'  | 300     // a string-typed integer is coerced, not rejected
    }

    @Unroll
    def "fullRefreshInterval=#given that the hub stores as #stored is reported in the note"() {
        given:
        enableWrite()
        stubInterval(given, stored)

        when:
        def result = script.toolUpdateHubMesh([fullRefreshInterval: given])

        then:
        result.success == true
        result.applied == ['fullRefreshInterval']
        result.note.contains('The hub stored a fullRefreshInterval of') == adjusted
        !adjusted || result.note.contains("of ${stored} seconds, not ${given}.")

        where:
        given | stored | adjusted
        42    | 60     | true
        86400 | 3600   | true
        600   | 600    | false
    }

    def "an interval the hub moves to the one it already had is reported, not refused"() {
        given: 'the fixture holds 300, and the hub stores 300 again'
        enableWrite()
        stubInterval(7200, 300)
        hubGet.register('/device/hubMeshReconnect') { params -> 'ok' }

        when:
        def result = script.toolUpdateHubMesh([fullRefreshInterval: 7200, reconnect: true])

        then: 'the later step still runs'
        result.success == true
        result.applied == ['fullRefreshInterval', 'reconnect']
        result.note.contains('The hub stored a fullRefreshInterval of 300 seconds, not 7200.')
    }

    def "a later step's failure still reports the interval the hub stored"() {
        given:
        enableWrite()
        stubInterval(42, 60)
        hubGet.register('/device/hubMeshReconnect') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolUpdateHubMesh([fullRefreshInterval: 42, reconnect: true])

        then:
        result.success == false
        result.applied == ['fullRefreshInterval']
        result.note.contains('The hub stored a fullRefreshInterval of 60 seconds, not 42.')
    }

    def "a setting the tool read back is not called unproven"() {
        given:
        enableWrite()
        stubInterval(600, 600)
        hubGet.register('/device/hubMeshReconnect') { params -> 'ok' }

        expect:
        script.toolUpdateHubMesh([fullRefreshInterval: 600]).note == 'Read back from the hub.'
        script.toolUpdateHubMesh([fullRefreshInterval: 600, reconnect: true]).note.startsWith('The hub accepted reconnect, which does not prove')
    }

    def "fullRefreshInterval fails when the interval cannot be read back"() {
        given:
        enableWrite()
        hubGet.register('/device/setHubMeshFullRefreshInterval/300') { params -> 'ok' }
        stubMeshLists('')

        when:
        def result = script.toolUpdateHubMesh([fullRefreshInterval: 300])

        then:
        result.success == false
        result.applied == []
        result.error.contains('the interval could not be read back')
    }

    @Unroll
    def "alwaysFetchOnFullRefresh=#value read back as '#now' gives success=#ok"() {
        given:
        enableWrite()
        String path = "/hub/advanced/${verb}HubMeshAlwaysFetchOnFullRefresh"
        hubGet.register(path) { params -> "${verb}d".toString() }
        hubGet.register(ALWAYS_FETCH) { params -> now }

        when:
        def result = script.toolUpdateHubMesh([alwaysFetchOnFullRefresh: value])

        then:
        hubGet.calls*.path == [path, ALWAYS_FETCH]
        result.success == ok
        result.applied == (ok ? ['alwaysFetchOnFullRefresh'] : [])
        ok || result.error.contains(needle)

        where:
        value | verb      | now     | ok    | needle
        true  | 'enable'  | 'true'  | true  | null
        false | 'disable' | 'false' | true  | null
        true  | 'enable'  | 'false' | false | 'the setting did not change'
        false | 'disable' | null    | false | 'could not be read back'
    }

    @Unroll
    def "hub_get_hub_mesh returns alwaysFetchOnFullRefresh=#expected for a hub answer of '#answer'"() {
        given:
        stubMeshLists()
        hubGet.register(ALWAYS_FETCH) { params -> answer }

        when:
        def result = script.toolGetHubMesh([:])

        then:
        result.success == true
        result.containsKey('alwaysFetchOnFullRefresh')
        result.alwaysFetchOnFullRefresh == expected

        where:
        answer   | expected
        'true'   | true
        'false'  | false
        '<html>' | null
    }

    def "a failed always-fetch read does not cost the rest of hub_get_hub_mesh"() {
        given:
        stubMeshLists()
        hubGet.register(ALWAYS_FETCH) { params -> throw new RuntimeException('404 Not Found') }

        when:
        def result = script.toolGetHubMesh([:])

        then:
        result.success == true
        result.hubList.size() == 2
        result.alwaysFetchOnFullRefresh == null
    }

    def "a hub with no mesh token yet says how to make one"() {
        given:
        stubMeshLists(MESH_JSON.replace('tok-abc-123', 'No token defined yet'))

        expect:
        script.toolGetHubMesh([includeToken: true]).tokenNote.contains('regenerateToken=true')
        !script.toolGetHubMesh([:]).containsKey('tokenNote')
    }

    def "the no-token text is refused as a peerToken before any hub call"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([peerHubId: HUB_A, peerToken: 'No token defined yet'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('regenerateToken=true, confirm=true) on the peer')
        hubGet.calls.isEmpty()
        posted.isEmpty()
    }

    def "modeHubId='none' fires GET /device/followModes/none (back to local modes)"() {
        given:
        enableWrite()
        hubGet.register('/device/followModes/none') { params -> "" }

        when:
        def result = script.toolUpdateHubMesh([modeHubId: 'none'])

        then:
        result.success == true
        result.applied == ['modeHubId']
        hubGet.calls.any { it.path == '/device/followModes/none' }
    }

    def "modeHubId=<peer hubId> fires GET /device/followModes/<hubId>"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register("/device/followModes/${HUB_B}".toString()) { params -> "" }

        when:
        def result = script.toolUpdateHubMesh([modeHubId: HUB_B])

        then:
        result.success == true
        result.applied == ['modeHubId']
        hubGet.calls.any { it.path == "/device/followModes/${HUB_B}" }
    }

    def "the peer-token leg POSTs the peer's hubId and token"() {
        given:
        enableWrite()
        stubMeshLists()

        when:
        def result = script.toolUpdateHubMesh([peerHubId: HUB_A, peerToken: 'peer-tok-9'])

        then:
        result.success == true
        result.applied == ['peerToken']
        posted.path == '/device/setHubMeshToken'
        posted.body == [hubId: HUB_A, token: 'peer-tok-9']
    }

    @Unroll
    def "#label is refused before any change, because the hub answers success for a hub it does not know"() {
        given:
        enableWrite()
        stubMeshLists()

        when:
        script.toolUpdateHubMesh([refreshNow: true, confirm: true] + args)

        then: 'only the mesh lists are read'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        ex.message.contains('Nothing was changed')
        hubGet.calls*.path == ['/hub2/hubMeshJson']
        posted.isEmpty()

        where:
        label                        | args                                                              | needle
        'an unknown modeHubId'       | [modeHubId: 'nope']                                               | "modeHubId 'nope' is not in this hub's hubList"
        'an unknown peerHubId'       | [peerHubId: 'nope', peerToken: 'tok']                             | "peerHubId 'nope' is not in this hub's hubList"
        'an unknown migrate source'  | [migrateLinkedDevices: [sourceHubId: HUB_A, targetHubId: HUB_A]]  | "is not in this hub's migrationSourceHubs"
        'an unknown migrate target'  | [migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_B]]  | "is not in this hub's migrationDestinationHubs"
    }

    def "an unreadable mesh list fails the call before any change"() {
        given:
        enableWrite()
        stubMeshLists('')

        when:
        def result = script.toolUpdateHubMesh([refreshNow: true, modeHubId: HUB_A])

        then:
        result.success == false
        result.applied == []
        result.error.contains('nothing was changed')
        result.note.contains('Retry')
        hubGet.calls*.path == ['/hub2/hubMeshJson']
    }

    // -----------------------------------------------------------------------
    // hub_update_hub_mesh -- partial-apply failure contract
    // -----------------------------------------------------------------------

    def "a failing leg mid-way returns success=false with the already-committed legs in applied"() {
        given: 'the enable leg succeeds, the interval leg 404s'
        enableWrite()
        hubGet.register('/hub/advanced/enableHubMesh') { params -> 'enabled, please reboot' }
        hubGet.register('/device/setHubMeshFullRefreshInterval/300') { params -> throw new RuntimeException('404 Not Found') }
        hubGet.register('/device/followModes/none') { params -> "" }

        when:
        def result = script.toolUpdateHubMesh([enabled: true, fullRefreshInterval: 300, modeHubId: 'none'])

        then: 'structured error, not a throw -- these are independent GETs, so partial apply is real'
        result.success == false
        result.error.contains('404 Not Found')
        result.applied == ['enabled']

        and: 'the note names what already committed and how to read the truth back'
        result.note.contains('enabled')
        result.note.contains('hub_get_hub_mesh')

        and: 'the run short-circuits -- the later mode leg is never attempted'
        hubGet.calls.every { it.path != '/device/followModes/none' }
    }

    def "a failing first leg returns success=false with an empty applied"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/disableHubMesh') { params -> throw new RuntimeException('connection refused') }

        when:
        def result = script.toolUpdateHubMesh([enabled: false, fullRefreshInterval: 0])

        then:
        result.success == false
        result.applied == []
        result.error.contains('disable')
        hubGet.calls.every { !it.path.startsWith('/device/setHubMeshFullRefreshInterval') }
    }

    def "a failing peer-token POST reports the earlier legs in applied"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/followModes/none') { params -> "" }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false ->
            throw new RuntimeException('500 Server Error')
        }

        when:
        def result = script.toolUpdateHubMesh([modeHubId: 'none', peerHubId: HUB_A, peerToken: 'tok'])

        then:
        result.success == false
        result.applied == ['modeHubId']
        result.error.contains('500 Server Error')
        result.note.contains("on this hub, check the warning in that peer's hub_get_hub_mesh hubList[] row")
    }

    @Unroll
    def "a setHubMeshToken answer of #label is one unconfirmed-store failure -- peerToken is NOT applied"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/followModes/none') { params -> "" }
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> answer }

        when:
        def result = script.toolUpdateHubMesh([modeHubId: 'none', peerHubId: HUB_A, peerToken: 'tok'])

        then: 'fail-closed: only the 200 {} answer counts as stored'
        result.success == false
        result.applied == ['modeHubId']
        result.error.contains('Failed to store the peer hub')
        result.error.contains(detail)

        and: 'the note says the store is unconfirmed and where to look'
        result.note.contains('unconfirmed')
        result.note.contains("on this hub, check the warning in that peer's hub_get_hub_mesh hubList[] row")

        where:
        label              | answer                                              | detail
        'an empty body'    | null                                                | 'empty'
        'a non-JSON body'  | [_unparseable: true, message: 'non-JSON body']      | 'not JSON'
        'a JSON list'      | ['unexpected']                                      | 'unexpected'
        'success:false'    | [success: false]                                    | 'success:false'
        'an error object'  | [error: 'bad token']                                | 'bad token'
    }

    def "an empty-map setHubMeshToken body is SUCCESS (the endpoint answers 200 {} on success)"() {
        given: 'the real hub returns HTTP 200 with an empty {} JSON body -> hubInternalPostJson yields [:]'
        enableWrite()
        stubMeshLists()
        script.metaClass.hubInternalPostJson = { String path, String body, int t = 420, boolean r = false -> return [:] }

        when:
        def result = script.toolUpdateHubMesh([peerHubId: HUB_A, peerToken: 'tok'])

        then:
        result.success == true
        result.applied == ['peerToken']
    }

    // -----------------------------------------------------------------------
    // hub_update_hub_mesh -- maintenance actions (refresh, reconnect, regenerate, migrate)
    // -----------------------------------------------------------------------

    @Unroll
    def "#key=true fires GET #path"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register(path) { params -> 'ok' }

        when:
        def result = script.toolUpdateHubMesh([(key): true])

        then:
        result.success == true
        result.applied == [key]
        hubGet.calls*.path == ['/hub2/hubMeshJson', path]

        where:
        key          | path
        'refreshNow' | '/device/hubMeshFullRefreshNow'
        'reconnect'  | '/device/hubMeshReconnect'
    }

    @Unroll
    def "#args is refused before any change while Hub Mesh is off, because the hub answers ok even then"() {
        given:
        enableWrite()
        stubMeshLists(MESH_JSON.replace('"hubMeshEnabled": true', '"hubMeshEnabled": false'))

        when:
        script.toolUpdateHubMesh(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('while Hub Mesh is off. Nothing was changed.')
        hubGet.calls*.path == ['/hub2/hubMeshJson']

        where:
        args << [[refreshNow: true], [reconnect: true], [enabled: true, refreshNow: true]]
    }

    def "regenerateToken reads the token back, and its result tells the caller every peer needs the new one"() {
        given:
        enableWrite()
        stubTokenChange()
        def logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null -> logged << message }
        script.metaClass.mcpLogError = { String component, String message, Exception e = null, String ruleId = null -> logged << message }

        when:
        def result = script.toolUpdateHubMesh([regenerateToken: true, confirm: true])

        then:
        result.success == true
        result.applied == ['regenerateToken']
        hubGet.calls*.path == ['/hub2/hubMeshJson', '/device/generateHubMeshToken', '/hub2/hubMeshJson']
        result.note.contains('includeToken=true')
        result.note.contains('every peer')

        and: "the hub's reply is the new token: it reaches neither the result nor the log"
        !result.toString().contains('tok-')
        !logged.toString().contains('tok-')
    }

    @Unroll
    def "regenerateToken fails when the read-back shows #label"() {
        given:
        enableWrite()
        boolean called = false
        hubGet.register('/device/generateHubMeshToken') { params -> called = true; 'tok-new-456' }
        hubGet.register('/hub2/hubMeshJson') { params -> called ? after : MESH_JSON }
        def logged = []
        script.metaClass.mcpLogError = { String component, String message, Exception e = null, String ruleId = null -> logged << message }

        when:
        def result = script.toolUpdateHubMesh([regenerateToken: true, confirm: true])

        then:
        result.success == false
        result.applied == []
        result.error.contains(needle)
        result.note.contains('If the token did change')
        result.note.contains('Do not regenerate again to check')
        result.note.contains('includeToken=true')
        !result.toString().contains('tok-')
        logged.size() == 1 && !logged.toString().contains('tok-')

        where:
        label            | after     | needle
        'the same token' | MESH_JSON | 'the token did not change'
        'nothing'        | ''        | 'could not be read back'
    }

    @Unroll
    def "a step answered with HTTP #status reports the hub's answer, and is unconfirmed=#unconfirmed"() {
        given:
        enableWrite()
        hubGet.register('/hub/advanced/enableHubMesh') { params -> throw new HubHttpException(status) }

        when:
        def result = script.toolUpdateHubMesh([enabled: true])

        then:
        result.success == false
        result.error.contains(status.toString())
        result.note.contains('This step is unconfirmed') == unconfirmed
        result.note.contains('hub_reboot')

        where:
        status | unconfirmed
        403    | false
        500    | true
    }

    @Unroll
    def "#key=#bad is refused before any hub call (only true runs it)"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([(key): bad, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(key)
        ex.message.contains(needle)
        hubGet.calls.isEmpty()

        where:
        key               | bad    | needle
        'refreshNow'      | false  | 'does nothing'
        'reconnect'       | false  | 'does nothing'
        'regenerateToken' | false  | 'does nothing'
        'refreshNow'      | 'true' | 'must be true'
        'reconnect'       | 1      | 'must be true'
        'regenerateToken' | null   | 'must be true'
    }

    @Unroll
    def "#label without confirm=true is refused before any hub call, even after a valid earlier leg"() {
        given:
        enableWrite()
        hubGet.register('/device/hubMeshFullRefreshNow') { params -> 'ok' }

        when:
        script.toolUpdateHubMesh([refreshNow: true] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm=true')
        hubGet.calls.isEmpty()

        where:
        label                  | args
        'regenerateToken'      | [regenerateToken: true]
        'regenerateToken'      | [regenerateToken: true, confirm: false]
        'migrateLinkedDevices' | [migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A]]
    }

    def "a non-boolean confirm is refused"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([regenerateToken: true, confirm: 'true'])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('confirm must be a boolean')
        hubGet.calls.isEmpty()
    }

    def "migrateLinkedDevices fires GET /device/migrateAllLinkedDevices with sourceHub and targetHub as the query"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register("/device/migrateAllLinkedDevices?sourceHub=${HUB_B}&targetHub=${HUB_A}".toString()) { params -> "" }

        when:
        def result = script.toolUpdateHubMesh([migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A], confirm: true])

        then:
        result.success == true
        result.applied == ['migrateLinkedDevices']
        hubGet.calls*.path == ['/hub2/hubMeshJson', '/device/migrateAllLinkedDevices']
        hubGet.calls[1].params == [sourceHub: HUB_B, targetHub: HUB_A]
    }

    def "a non-empty migrate answer is the hub's own error: success=false with the earlier legs in applied"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/hubMeshFullRefreshNow') { params -> 'ok' }
        hubGet.register('/device/migrateAllLinkedDevices') { params -> "Invalid hub id\n" }

        when:
        def result = script.toolUpdateHubMesh([refreshNow: true, confirm: true,
                                               migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A]])

        then:
        result.success == false
        result.error.contains('Invalid hub id')
        result.applied == ['refreshNow']
        result.note.contains('Already applied: refreshNow')
    }

    @Unroll
    def "migrateLinkedDevices=#value is refused before any hub call (#needle)"() {
        given:
        enableWrite()

        when:
        script.toolUpdateHubMesh([migrateLinkedDevices: value, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(needle)
        hubGet.calls.isEmpty()

        where:
        value                                              | needle
        'abc'                                              | 'must be an object'
        [sourceHub: 'a', targetHub: 'b']                   | 'unknown key(s): sourceHub, targetHub'   // unknown keys named before missing ones
        [sourceHubId: 'a', targetHubId: 'b', force: true]  | 'unknown key(s): force'
        [sourceHubId: 'a']                                 | 'migrateLinkedDevices.targetHubId'
        [sourceHubId: '  ', targetHubId: 'b']              | 'migrateLinkedDevices.sourceHubId'
        [sourceHubId: 5, targetHubId: 'b']                 | 'migrateLinkedDevices.sourceHubId'
    }

    def "every leg applies in the tool's stable order, maintenance actions last"() {
        given:
        enableWrite()
        stubTokenChange()
        hubGet.register(ALWAYS_FETCH) { params -> 'true' }
        ['/hub/advanced/enableHubMesh', '/device/setHubMeshFullRefreshInterval/300', '/device/followModes/none',
         '/device/hubMeshFullRefreshNow', '/device/hubMeshReconnect', '/device/migrateAllLinkedDevices'].each { p -> hubGet.register(p) { params -> "" } }
        hubGet.register('/hub/advanced/enableHubMeshAlwaysFetchOnFullRefresh') { params -> "enabled" }

        when:
        def result = script.toolUpdateHubMesh([
            migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A], regenerateToken: true,
            reconnect: true, refreshNow: true, peerToken: 'tok', peerHubId: HUB_B,
            modeHubId: 'none', alwaysFetchOnFullRefresh: true, fullRefreshInterval: 300, enabled: true, confirm: true
        ])

        then:
        result.success == true
        result.applied == ['enabled', 'fullRefreshInterval', 'alwaysFetchOnFullRefresh', 'modeHubId', 'peerToken',
                           'refreshNow', 'reconnect', 'migrateLinkedDevices', 'regenerateToken']
        hubGet.calls*.path == ['/hub2/hubMeshJson', '/hub/advanced/enableHubMesh', '/device/setHubMeshFullRefreshInterval/300', '/hub2/hubMeshJson',
                               '/hub/advanced/enableHubMeshAlwaysFetchOnFullRefresh', ALWAYS_FETCH,
                               '/device/followModes/none', '/device/hubMeshFullRefreshNow',
                               '/device/hubMeshReconnect', '/device/migrateAllLinkedDevices',
                               '/device/generateHubMeshToken', '/hub2/hubMeshJson']
        posted.path == '/device/setHubMeshToken'
    }

    def "a failing maintenance leg returns success=false with the earlier legs in applied"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/hubMeshFullRefreshNow') { params -> 'ok' }
        hubGet.register('/device/hubMeshReconnect') { params -> throw new RuntimeException('connection reset') }

        when:
        def result = script.toolUpdateHubMesh([refreshNow: true, reconnect: true, regenerateToken: true, confirm: true])

        then:
        result.success == false
        result.applied == ['refreshNow']
        result.error.contains('connection reset')
        hubGet.calls.every { it.path != '/device/generateHubMeshToken' }
    }

    @Unroll
    def "#label with confirm but no backup in the last 24 hours is refused before the change"() {
        given:
        enableWrite()
        stateMap.lastBackupTimestamp = null
        hubGet.register('/hub2/localBackups') { params -> "[]" }

        when:
        script.toolUpdateHubMesh([refreshNow: true, confirm: true] + args)

        then: 'only the backup list is read'
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('BACKUP REQUIRED')
        hubGet.calls*.path == ['/hub2/localBackups']

        where:
        label                  | args
        'regenerateToken'      | [regenerateToken: true]
        'migrateLinkedDevices' | [migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A]]
    }

    def "a later failure still reports the always-fetch step as applied, and logs the failing step with its stack"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/hub/advanced/enableHubMeshAlwaysFetchOnFullRefresh') { params -> "enabled" }
        hubGet.register(ALWAYS_FETCH) { params -> 'true' }
        hubGet.register('/device/hubMeshReconnect') { params -> throw new RuntimeException('x' * 1000) }
        def logged = []
        script.metaClass.mcpLogError = { String component, String message, Exception e = null, String ruleId = null ->
            logged << [component, e]
        }

        when:
        def result = script.toolUpdateHubMesh([alwaysFetchOnFullRefresh: true, reconnect: true])

        then:
        result.success == false
        result.applied == ['alwaysFetchOnFullRefresh']

        and: 'a long hub answer is cut, so it cannot bury the note'
        result.error.length() < 400

        and:
        logged.size() == 1
        logged[0][0] == 'hub-admin'
        logged[0][1] instanceof RuntimeException
    }

    def "a migrate call that throws is unconfirmed, keeps the reboot warning and stops before the token changes"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/hub/advanced/enableHubMesh') { params -> 'enabled, please reboot' }
        hubGet.register('/device/migrateAllLinkedDevices') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolUpdateHubMesh([enabled: true, regenerateToken: true, confirm: true,
                                               migrateLinkedDevices: [sourceHubId: HUB_B, targetHubId: HUB_A]])

        then:
        result.success == false
        result.applied == ['enabled']
        result.error.contains('Read timed out')
        result.note.contains('unconfirmed')
        result.note.contains('REBOOT')
        hubGet.calls.every { it.path != '/device/generateHubMeshToken' }
    }

    def "a regenerateToken call that throws says the old token may already be dead"() {
        given:
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/generateHubMeshToken') { params -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolUpdateHubMesh([regenerateToken: true, confirm: true])

        then:
        result.success == false
        result.applied == []
        result.note.contains('unconfirmed')
        result.note.contains('lost access')
        result.note.contains('includeToken=true')
    }

    // -----------------------------------------------------------------------
    // dispatch envelope
    // -----------------------------------------------------------------------

    def "hub_get_hub_mesh via dispatch returns the read envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when:
        def response = mcpDriver.callTool('hub_get_hub_mesh', [:])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.hubMeshEnabled == true
        inner.fullRefreshInterval == 300
        inner.hubList.size() == 2
        !inner.containsKey('peers')
        inner.privateDeviceCount == 3
        !inner.containsKey('hubMeshToken')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "an unreadable mesh config and a half-applied update reach the client as errors (useGateways=#useGateways)"() {
        given:
        enableWrite()
        settingsMap.useGateways = useGateways
        boolean readable = false
        hubGet.register('/hub2/hubMeshJson') { params -> readable ? MESH_JSON : '' }
        hubGet.register('/device/hubMeshFullRefreshNow') { params -> 'ok' }
        hubGet.register('/device/hubMeshReconnect') { params -> throw new RuntimeException('connection reset') }

        when:
        def read = mcpDriver.callTool('hub_get_hub_mesh', [:])
        readable = true
        def update = mcpDriver.callTool('hub_update_hub_mesh', [refreshNow: true, reconnect: true])

        then:
        read.result.isError == true
        mcpDriver.parseInner(read).success == false
        update.result.isError == true
        mcpDriver.parseInner(update).applied == ['refreshNow']

        where:
        useGateways << [true, false]
    }

    def "hub_get_hub_mesh via dispatch pages with cursor and refuses a bad one (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        stubMeshLists(groovy.json.JsonOutput.toJson([hubList: [], sharedDevices: (0..<51).collect { [id: it] }]))

        when:
        def first = mcpDriver.parseInner(mcpDriver.callTool('hub_get_hub_mesh', [cursor: '']))
        def second = mcpDriver.parseInner(mcpDriver.callTool('hub_get_hub_mesh', [cursor: first.nextCursor]))
        def bad = mcpDriver.callTool('hub_get_hub_mesh', [cursor: 'abc'])

        then:
        first.sharedDevices*.id == (0..<50).toList()
        second.sharedDevices*.id == [50]
        !second.nextCursor
        bad.result?.isError == true || bad.error != null

        where:
        useGateways << [true, false]
    }

    def "hub_get_hub_mesh via dispatch honors includeToken (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when:
        def response = mcpDriver.callTool('hub_get_hub_mesh', [includeToken: true])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.hubMeshToken == 'tok-abc-123'

        where:
        useGateways << [true, false]
    }

    def "hub_update_hub_mesh via dispatch returns the success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        stubMeshLists()
        hubGet.register('/device/setHubMeshFullRefreshInterval/300') { params -> 'ok' }

        when:
        def response = mcpDriver.callTool('hub_update_hub_mesh', [fullRefreshInterval: 300])

        then:
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.applied == ['fullRefreshInterval']
        hubGet.calls.any { it.path == '/device/setHubMeshFullRefreshInterval/300' }

        where:
        useGateways << [true, false]
    }

    def "hub_update_hub_mesh with no args maps to an isError validation result through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_update_hub_mesh', [:])

        then: 'an IllegalArgumentException from validation becomes a caller-recoverable isError result'
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('at least one field')
        hubGet.calls.isEmpty()

        where:
        useGateways << [true, false]
    }

    def "hub_update_hub_mesh with a bad interval maps to an isError validation result through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_update_hub_mesh', [fullRefreshInterval: -1])

        then:
        response.error == null
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('fullRefreshInterval')
        hubGet.calls.isEmpty()

        where:
        useGateways << [true, false]
    }

    def "the Write master blocks hub_update_hub_mesh while the Read master still serves hub_get_hub_mesh"() {
        given:
        settingsMap.enableWrite = false
        settingsMap.enableRead = true
        hubGet.register('/hub2/hubMeshJson') { params -> MESH_JSON }

        when: 'the write is centrally gated at the executeTool chokepoint'
        def blocked = mcpDriver.callTool('hub_update_hub_mesh', [enabled: true])

        then:
        def blockedText = groovy.json.JsonOutput.toJson(mcpDriver.decodeToolCallResponse(blocked))
        blockedText.contains('Write tools are disabled')
        hubGet.calls.every { !it.path.startsWith('/hub/advanced/') }

        when: 'the read is unaffected'
        def allowed = mcpDriver.callTool('hub_get_hub_mesh', [:])

        then:
        mcpDriver.parseInner(allowed).success == true
    }
}
