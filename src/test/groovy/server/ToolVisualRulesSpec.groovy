package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Unroll
import support.ToolSpecBase

/**
 * Spec for the Visual Rules Builder tools whose impls live in the McpVisualRulesLib
 * #include library: hub_get_visual_rule (read), hub_set_visual_rule (write/destructive),
 * hub_delete_visual_rule (write/destructive).
 *
 * Hub API contracts exercised here (all live-verified on fw 2.5.x):
 *   GET  /hub2/appsList                          -> {apps:[{data:{id,name,type,disabled},children:[...]}]}
 *   GET  /app/ruleBuilder20Json/<id>             -> graph rule {name,rulePaused,ruleJson:<JSON STRING>,validationErrors}
 *                                                   or {"success":false,...} for EVERY non-graph id
 *   GET  /app/ruleBuilderJson/<id>               -> raw state of ANY app ({} when nonexistent); only the
 *                                                   whenNodes+thenNodes shape identifies a classic VRB rule
 *   GET  /app/createVisualRuleBuilderRule        -> builder page; new appId rides in a window global
 *                                                   (HubitatRuleBuilder20AppId = graph, HubitatRuleBuilderAppId = classic)
 *   POST /app/ruleBuilder20Json/<id>             -> {name, ruleJson:<JSON STRING>} (double-encoded graph)
 *   POST /app/ruleBuilderJson/<id>               -> {name, rulePaused, whenNodes, thenNodes, elseNodes} (real arrays)
 *   GET  /app/ruleBuilderPause/<id>/<bool>       -> {success}
 *   GET  /installedapp/forcedelete/<id>/quiet    -> delete (verified via /installedapp/json)
 *   GET  /installedapp/json/<id>                 -> {id,name,type,disabled,user} (existence + type check)
 *   GET  /installedapp/statusJson/<id>           -> {appState:[{name,value}], eventSubscriptions, scheduledJobs}
 *
 * Mocking: hubInternalGet routes through the harness hubGet.register; hubInternalGetRaw and
 * hubInternalPostJson are purely dynamic main-file methods, stubbed per-test on script.metaClass
 * (the harness wipes metaClass between tests). Dispatch-envelope counterparts ride mcpDriver.
 */
class ToolVisualRulesSpec extends ToolSpecBase {

    def setup() {
        // The hub resolves every installed app; Visual Rules are built-in apps.
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat']] }
    }

    def "a paused classic rule keeps its literal pause suffix in the dedicated read"() {
        given:
        settingsMap.enableRead = true
        hubGet.register('/app/ruleBuilder20Json/100') { '{"success":false}' }
        hubGet.register('/app/ruleBuilderJson/100') {
            json(classicDefinition() + [name: 'Literal (Paused)', rulePaused: true])
        }

        when:
        def result = script.toolGetVisualRule([appId: 100])

        then:
        result.success == true
        result.name == 'Literal (Paused)'
        result.rulePaused == true
    }

    private static final String GRAPH_NOT_FOUND = '{"success":false,"message":"Rule builder instance not found"}'

    // The per-version child-create routes the VRB parent (id 700 in registerAppsList) exposes.
    private static final String CREATE_1_0 = '/installedapp/createchild/hubitat/Visual Rule Builder 1.0/parent/700'
    private static final String CREATE_2_0 = '/installedapp/createchild/hubitat/Visual Rule Builder 2.0/parent/700'

    // Fresh per feature (Spock builds a new spec instance per feature method).
    List rawPaths = []
    List posts = []

    private void enableWrite() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L  // == the fixed harness now(), so "within 24h"
    }

    private static String json(Object o) { JsonOutput.toJson(o) }

    private static Map classicDefinition() {
        [whenNodes: [[result: true, deviceIds: [59], switches: [59], switchEvent: 'Turns off',
                      index: 0, triggerType: 'switch', type: 'when']],
         thenNodes: [[actionType: 'turnOff', deviceIds: [122], switches: [122], index: 0, type: 'then']],
         elseNodes: []]
    }

    // The Rule Builder 2.0 node shape ({id, kind, type, config}; ports on edges), as the platform
    // 2.5.1.177 validator accepts it -- the tool passes the graph through untouched, so the fixture
    // carries the real shape rather than the retired {id, type, deviceIds} one. It also carries the
    // mandatory triggerMerge + decision structure nodes: a graph without them is refused by the
    // pre-flight before any hub call.
    private static Map graphDefinition() {
        [version: 1,
         nodes: [[id: 'n1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns off']],
                 [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                 [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                 [id: 'n2', kind: 'action', type: 'turnOff', config: [switches: [59]]]],
         edges: [[from: 'n1', to: 'trigger-merge', port: 'next'],
                 [from: 'trigger-merge', to: 'decision', port: 'next'],
                 [from: 'decision', to: 'n2', port: 'true']]]
    }

    private static final List GRAPH_IDS = ['n1', 'trigger-merge', 'decision', 'n2']

    def "graph validation preserves arbitrary node ids through classification and edge checks"() {
        given:
        def graph = graphDefinition()
        def names = ['n1': 'fields', 'trigger-merge': 'class', 'decision': 'metaClass', 'n2': 'Fields']
        graph.nodes.each { it.id = names.get(it.id) }
        graph.edges.each { it.from = names.get(it.from); it.to = names.get(it.to) }

        expect:
        script._vrb2Validate(graph) == []
        script._vrb2Decompose(graph).thenActions*.id == ['Fields']

        when: 'the same graph has an invalid outgoing port'
        graph.edges.last().port = 'next'

        then:
        script._vrb2Validate(graph).any { it.contains("invalid port 'next'") }
    }

    private void registerAppsList(List children) {
        hubGet.register('/hub2/appsList') { params ->
            json([apps: [
                [key: 5, data: [id: 5, appTypeId: 1, name: 'Rule Machine', type: 'Rule Machine 5.1', disabled: false], children: []],
                [key: 700, data: [id: 700, appTypeId: 99, name: 'Visual Rules Builder', type: 'Visual Rules Builder', disabled: false],
                 children: children]
            ]])
        }
    }

    /** hubInternalGetRaw stub for the VERSIONED child-create route: records every path and answers
     *  createchild with the hub's 302 to the new child's configure page. Other raw paths (forcedelete)
     *  get the live delete shape. */
    private void stubCreateChild(int newId) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (path.startsWith('/installedapp/createchild/')) {
                return [status: 302, location: "/installedapp/configure/${newId}", data: null]
            }
            [status: 302, location: '/installedapp/list', data: null]
        }
    }

    /** An exception carrying an HTTP status the way HttpResponseException does (duck-typed via
     *  .response.status). hubInternalGetRaw's transport THROWS every non-2xx/non-3xx -- the reader
     *  closure only runs for a 2xx and only a 3xx is converted into a struct -- so a firmware that
     *  has NO SUCH child route answers 404 and reaches the caller as one of these, never as a struct
     *  map. Mirrors HubInternalRetrySpec.FakeHttpException. */
    private static class FakeHttpException extends RuntimeException {
        final def response
        FakeHttpException(int status, String body) {
            super("status code: ${status}, reason phrase: refused, body: ${body}".toString())
            this.response = [status: status]
        }
    }

    /** hubInternalGetRaw stub for firmware WITHOUT the versioned child types: createchild is REFUSED
     *  (the transport throws the status), so the legacy builder-page route creates the child. */
    private void stubLegacyCreateOnly(String html, int status = 404) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (path.startsWith('/installedapp/createchild/')) {
                throw new FakeHttpException(status, 'No such app type')
            }
            [status: 200, location: null, data: html]
        }
    }

    /** hubInternalGetRaw stub for delete paths: records, fires onDelete, answers like the live 302. */
    private void stubRawDelete(Closure onDelete = null) {
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            if (onDelete) onDelete.call(path)
            [status: 302, location: '/installedapp/list', data: null]
        }
    }

    /** hubInternalPostJson stub: records {path, body}; responder's return is the parsed-Map response. */
    private void stubPostJson(Closure responder = null) {
        def captured = posts
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            captured << [path: path, body: jsonBody]
            responder ? responder.call(path, jsonBody) : null
        }
    }

    // ==================== hub_get_visual_rule: list mode ====================

    def "list mode returns appId/name/disabled/paused for every child of the Visual Rules Builder parent"() {
        given:
        registerAppsList([
            [key: 701, data: [id: 701, appTypeId: 100, name: 'Hall light', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 702, data: [id: 702, appTypeId: 100, name: 'Door alert', type: 'Visual Rule Builder', disabled: true], children: []]
        ])

        when:
        def result = script.toolGetVisualRule([:])

        then:
        result.success == true
        result.count == 2
        result.rules == [[appId: 701, name: 'Hall light', disabled: false, paused: false],
                         [appId: 702, name: 'Door alert', disabled: true, paused: false]]
        result.note.contains('Pass appId')
    }

    def "list mode reads paused from the hub's span decoration only, and keeps the rest of the name as typed"() {
        given: 'paused rules carry the hub decoration (one the user also named "(Paused)"); a plain "(Paused)" or typed markup is the name'
        registerAppsList([
            [key: 703, data: [id: 703, name: "Porch light <span class='text-red'>(Paused)</span>", type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 707, data: [id: 707, name: 'Hall &amp; <span>(Paused)</span>', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 704, data: [id: 704, name: 'Night mode (Paused)', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 705, data: [id: 705, name: 'Garage watch', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 706, data: [id: 706, name: "Lamp (Paused) <span class='text-red'>(Paused)</span>", type: 'Visual Rule Builder', disabled: false], children: []]
        ])

        when:
        def result = script.toolGetVisualRule([:])

        then:
        result.success == true
        result.rules as Set == [[appId: 703, name: 'Porch light', disabled: false, paused: true],
                                [appId: 704, name: 'Night mode (Paused)', disabled: false, paused: false],
                                [appId: 705, name: 'Garage watch', disabled: false, paused: false],
                                [appId: 706, name: 'Lamp (Paused)', disabled: false, paused: true],
                                [appId: 707, name: 'Hall &amp; <span>(Paused)</span>', disabled: false, paused: false]] as Set
    }

    def "list mode omits paused (null name) and disabled (absent key) when the node data can't support them"() {
        given: 'one child has a null name, another has no disabled key at all'
        registerAppsList([
            [key: 710, data: [id: 710, name: null, type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 711, data: [id: 711, name: 'Kitchen', type: 'Visual Rule Builder'], children: []]
        ])

        when:
        def result = script.toolGetVisualRule([:])

        then: 'null name -> name null + paused omitted (never asserted false)'
        def r710 = result.rules.find { it.appId == 710 }
        r710.name == null
        !r710.containsKey('paused')
        r710.disabled == false

        and: 'absent disabled key -> disabled omitted, present name still yields paused'
        def r711 = result.rules.find { it.appId == 711 }
        r711.name == 'Kitchen'
        r711.paused == false
        !r711.containsKey('disabled')
    }

    def "list mode returns an actionable error when the Visual Rules Builder parent app is not installed"() {
        given:
        hubGet.register('/hub2/appsList') { params ->
            json([apps: [[key: 5, data: [id: 5, name: 'Rule Machine', type: 'Rule Machine 5.1', disabled: false], children: []]]])
        }

        when:
        def result = script.toolGetVisualRule([:])

        then:
        result.success == false
        result.error.contains('Visual Rules Builder parent app is not installed')
        result.error.contains('Add Built-In App')
    }

    def "list mode with an installed parent but zero children notes how to create one"() {
        given:
        registerAppsList([])

        when:
        def result = script.toolGetVisualRule([:])

        then:
        result.success == true
        result.count == 0
        result.rules == []
        result.note.contains('Create one with hub_set_visual_rule')
    }

    // ==================== hub_get_visual_rule: by id ====================

    def "get by id returns a graph rule with the double-encoded ruleJson parsed into definition"() {
        given:
        def ruleJsonStr = json(graphDefinition())
        hubGet.register('/app/ruleBuilder20Json/12') { params ->
            json([name: 'Graph rule', rulePaused: true, ruleJson: ruleJsonStr, validationErrors: ['edge n1->n2 dangling']])
        }

        when:
        def result = script.toolGetVisualRule([appId: 12])

        then:
        result.success == true
        result.appId == 12
        result.format == 'graph'
        result.name == 'Graph rule'
        result.rulePaused == true
        result.validationErrors == ['edge n1->n2 dangling']
        result.definition.nodes*.id == GRAPH_IDS
        result.definition.edges[0].from == 'n1'
    }

    def "get by id falls through to classic when 20Json says not-found and ruleBuilderJson has when/then nodes"() {
        given:
        hubGet.register('/app/ruleBuilder20Json/31') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/31') { params ->
            json(classicDefinition() + [name: 'Door alert', rulePaused: true, waitTable: [:], promptHistory: []])
        }

        when:
        def result = script.toolGetVisualRule([appId: 31])

        then:
        result.success == true
        result.format == 'classic'
        result.name == 'Door alert'
        result.rulePaused == true
        result.whenNodes[0].triggerType == 'switch'
        result.thenNodes[0].actionType == 'turnOff'
        result.elseNodes == []
    }

    def "get by id does NOT leak a foreign app's state map -- ruleBuilderJson serializes ANY app"() {
        given: 'a non-VRB app: ruleBuilderJson answers with its raw state (no whenNodes/thenNodes)'
        hubGet.register('/app/ruleBuilder20Json/88') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/88') { params ->
            json([label: 'Thermostat Scheduler', schedule: [wake: '06:30'], secretSetting: 'leaky'])
        }
        hubGet.register('/installedapp/json/88') { params ->
            json([id: 88, name: 'Thermostat Scheduler', type: 'Thermostat Scheduler', disabled: false, user: false])
        }

        when:
        def result = script.toolGetVisualRule([appId: 88])

        then:
        result.success == false
        result.appType == 'Thermostat Scheduler'
        result.error.contains('not a Visual Rules Builder rule')

        and: 'none of the foreign state surfaced'
        !result.containsKey('secretSetting')
        !result.containsKey('schedule')
        !result.containsKey('whenNodes')
    }

    def "get by id for a nonexistent app returns a No-installed-app error"() {
        given: 'live shapes: 20Json says not-found, ruleBuilderJson answers {}, installedapp/json is empty'
        hubGet.register('/app/ruleBuilder20Json/999') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/999') { params -> '{}' }
        hubGet.register('/installedapp/json/999') { params -> '' }

        when:
        def result = script.toolGetVisualRule([appId: 999])

        then:
        result.success == false
        result.error.contains('No installed app with appId 999')
        result.note.contains('hub_get_visual_rule')
    }

    def "get by id reports could-not-be-determined (not No-installed-app) when the existence probe throws"() {
        given: 'neither rule endpoint matches, and the /installedapp/json existence read dies mid-flight'
        hubGet.register('/app/ruleBuilder20Json/910') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/910') { params -> '{}' }
        hubGet.register('/installedapp/json/910') { params -> throw new RuntimeException('connection reset') }

        when:
        def result = script.toolGetVisualRule([appId: 910])

        then: 'no fabricated certainty: a failed probe must not be reported as a confirmed absence'
        result.success == false
        result.error.contains('could not be determined')
        result.error.contains('connection reset')
        !result.error.contains('No installed app')
        result.note.contains('retry')
    }

    // ==================== hub_set_visual_rule: create ====================

    def "create golden path (classic definition): creates a 1.0 child, saves nodes, verifies via read-back"() {
        given:
        enableWrite()
        registerAppsList([])
        stubCreateChild(1234)
        def savedState = [:]
        stubPostJson { path, body -> savedState.putAll(new JsonSlurper().parseText(body) as Map); null }
        hubGet.register('/app/ruleBuilder20Json/1234') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/1234') { params -> json(savedState) }

        when:
        def result = script.toolSetVisualRule([name: 'Hall light', definition: classicDefinition(), confirm: true])

        then: 'a Visual Rule Builder 1.0 child was created and the save POSTed to the classic endpoint'
        rawPaths == [CREATE_1_0]
        posts.size() == 1
        posts[0].path == '/app/ruleBuilderJson/1234'

        and: 'POST body carries the full classic envelope with rulePaused defaulting to false'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == 'Hall light'
        body.rulePaused == false
        body.whenNodes[0].switchEvent == 'Turns off'
        body.thenNodes[0].actionType == 'turnOff'
        body.elseNodes == []

        and: 'result is the verified created rule with the read-back definition echoed'
        result.success == true
        result.created == true
        result.format == 'classic'
        result.version == '1.0'
        result.verified == true
        result.appId == 1234
        result.name == 'Hall light'
        result.rulePaused == false
        result.definition.whenNodes[0].triggerType == 'switch'
    }

    def "create golden path (graph definition): creates a 2.0 child, ruleJson POSTed as a JSON STRING"() {
        given:
        enableWrite()
        registerAppsList([])
        stubCreateChild(777)
        def savedGraph = [:]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            savedGraph.name = b.name
            savedGraph.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }
        hubGet.register('/app/ruleBuilder20Json/777') { params ->
            json([name: savedGraph.name, rulePaused: false, ruleJson: savedGraph.ruleJson, validationErrors: []])
        }

        when:
        def result = script.toolSetVisualRule([name: 'Graph rule', definition: graphDefinition(), confirm: true])

        then: 'a 2.0 child was created and POSTed to the graph endpoint with ruleJson double-encoded'
        rawPaths == [CREATE_2_0]
        posts[0].path == '/app/ruleBuilder20Json/777'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == 'Graph rule'
        body.ruleJson instanceof String
        def innerGraph = new JsonSlurper().parseText(body.ruleJson as String)
        innerGraph.nodes*.id == GRAPH_IDS
        innerGraph.version == 1

        and:
        result.success == true
        result.created == true
        result.format == 'graph'
        result.version == '2.0'
        result.verified == true
        result.appId == 777
        result.definition.nodes*.id == GRAPH_IDS
        result.activated == true
    }

    def "create (graph) echoes hub-side validationErrors with a saved-but note"() {
        given:
        enableWrite()
        registerAppsList([])
        stubCreateChild(778)
        def savedGraph = [:]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            savedGraph.name = b.name
            savedGraph.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: ['node n2 has no device']]
        }
        hubGet.register('/app/ruleBuilder20Json/778') { params ->
            json([name: savedGraph.name, rulePaused: false, ruleJson: savedGraph.ruleJson, validationErrors: ['node n2 has no device']])
        }

        when:
        def result = script.toolSetVisualRule([name: 'Half-built', definition: graphDefinition(), confirm: true])

        then: 'saved + verified, but the validation problems surface'
        result.success == true
        result.verified == true
        result.validationErrors == ['node n2 has no device']
        result.activated == false
        result.note.contains('validation errors')
        result.note.contains('INACTIVE DRAFT')
    }

    def "create adopts the child a builder-page redirect names, without a second create"() {
        given: 'createchild answers the same 302 the builder page does: the id is on the wire'
        enableWrite()
        registerAppsList([])
        def paths = rawPaths
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            paths << path
            [status: 302, location: 'http://127.0.0.1:8080/app/ruleBuilder/1234', data: null]
        }
        hubGet.register('/app/ruleBuilder/1234') { params -> '<html>window.HubitatRuleBuilderAppId = 1234</html>' }
        def savedState = [:]
        stubPostJson { path, body -> savedState.putAll(new JsonSlurper().parseText(body) as Map); null }
        hubGet.register('/app/ruleBuilder20Json/1234') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/1234') { params -> json(savedState) }

        when:
        def result = script.toolSetVisualRule([name: 'Redirected', definition: classicDefinition(), confirm: true])

        then: 'the versioned route alone: the redirect named the child, so no second create was issued'
        rawPaths == [CREATE_1_0]
        result.success == true
        result.appId == 1234
        result.createRoute == 'createchild'

        and: 'the label stays honest: the id came off a builder-page redirect, not the configure Location'
        result.createRouteNote.contains('builder page')
        result.createRouteNote.contains('read from that URL')
    }

    def "definitive createchild status #status falls back once without duplicating the child"() {
        given:
        enableWrite()
        registerAppsList([])
        stubLegacyCreateOnly('<html>window.HubitatRuleBuilderAppId = 1235</html>', status)
        def savedState = [:]
        stubPostJson { path, body -> savedState.putAll(new JsonSlurper().parseText(body) as Map); null }
        hubGet.register('/app/ruleBuilder20Json/1235') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/1235') { params -> json(savedState) }

        when:
        def result = script.toolSetVisualRule([name: 'Legacy fallback', definition: classicDefinition(), confirm: true])

        then:
        result.success == true
        result.appId == 1235
        rawPaths == [CREATE_1_0, '/app/createVisualRuleBuilderRule']
        posts.size() == 1

        where:
        status << [404, 405, 501]
    }

    def "a graph definition on a hub that can only create 1.0 children is refused and the orphan shell force-deleted"() {
        given: 'no versioned child type, and the legacy route creates a classic child'
        enableWrite()
        registerAppsList([])
        stubLegacyCreateOnly('<html>window.HubitatRuleBuilderAppId = 555</html>')
        hubGet.register('/installedapp/json/555') { params -> '' }  // post-cleanup existence probe: gone

        when:
        def result = script.toolSetVisualRule([name: 'Mismatch', definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.hubNativeFormat == 'classic'
        result.error.contains('Visual Rule Builder 1.0')
        result.error.contains('graph-format')
        result.note.contains('appId 555')
        result.note.contains('cleaned up')

        and: 'the empty child created during the attempt was force-deleted'
        rawPaths == [CREATE_2_0, '/app/createVisualRuleBuilderRule', '/installedapp/forcedelete/555/quiet']
    }

    def "create (graph) with paused=true pauses via the dedicated endpoint and verifies the pause state"() {
        given: 'graph hub; the pause endpoint succeeds and the read-back reflects the pause'
        enableWrite()
        registerAppsList([])
        stubCreateChild(800)
        def state800 = [name: null, rulePaused: false, ruleJson: null]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state800.name = b.name
            state800.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }
        hubGet.register('/app/ruleBuilderPause/800/true') { params -> state800.rulePaused = true; '{"success":true}' }
        hubGet.register('/app/ruleBuilder20Json/800') { params ->
            json([name: state800.name, rulePaused: state800.rulePaused, ruleJson: state800.ruleJson, validationErrors: []])
        }

        when:
        def result = script.toolSetVisualRule([name: 'Paused from birth', definition: graphDefinition(), paused: true, confirm: true])

        then: 'the graph save body carries no rulePaused -- the pause rides its own endpoint'
        !new JsonSlurper().parseText(posts[0].body as String).containsKey('rulePaused')
        hubGet.calls*.path.contains('/app/ruleBuilderPause/800/true')

        and:
        result.success == true
        result.verified == true
        result.rulePaused == true
    }

    def "create (graph) with paused=true surfaces a pause-endpoint failure through the verification"() {
        given: 'the save succeeds but the pause endpoint reports failure and the rule reads back unpaused'
        enableWrite()
        registerAppsList([])
        stubCreateChild(802)
        def state802 = [name: null, rulePaused: false, ruleJson: null]
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state802.name = b.name
            state802.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }
        hubGet.register('/app/ruleBuilderPause/802/true') { params -> '{"success":false}' }
        hubGet.register('/app/ruleBuilder20Json/802') { params ->
            json([name: state802.name, rulePaused: state802.rulePaused, ruleJson: state802.ruleJson, validationErrors: []])
        }

        when:
        def result = script.toolSetVisualRule([name: 'Stuck running', definition: graphDefinition(), paused: true, confirm: true])

        then: 'verified covers the requested pause state, and the note names the failing endpoint'
        result.success == false
        result.verified == false
        result.error.contains('pause ok: false')
        result.note.contains('pause endpoint reported failure')
    }

    def "create (graph) whose save the hub rejects cleans up the shell and names the orphan appId"() {
        given:
        enableWrite()
        registerAppsList([])
        stubCreateChild(801)
        stubPostJson { path, body -> [success: false, errorMessage: 'bad graph'] }
        hubGet.register('/installedapp/json/801') { params -> '' }  // post-cleanup existence probe: gone

        when:
        def result = script.toolSetVisualRule([name: 'Rejected', definition: graphDefinition(), confirm: true])

        then: 'structured rejection naming the orphan, with the forcedelete actually issued'
        result.success == false
        result.error.contains('Hub rejected the graph save')
        result.error.contains('bad graph')
        result.note.contains('appId 801')
        rawPaths == [CREATE_2_0, '/installedapp/forcedelete/801/quiet']
    }

    def "create returns a structured error when neither the versioned route nor the builder page yields an appId"() {
        given: 'firmware-shape drift: no versioned child type, and the create page has neither window global'
        enableWrite()
        registerAppsList([])
        stubLegacyCreateOnly('<html><body>maintenance mode</body></html>')

        when:
        def result = script.toolSetVisualRule([name: 'X', definition: classicDefinition(), confirm: true])

        then: 'an envelope, not an uncaught exception'
        noExceptionThrown()
        result.success == false
        result.error.contains('Creating the Visual Rule child app failed')
        result.error.contains('HubitatRuleBuilderAppId')
    }

    def "create accepts the definition as a JSON string and round-trips it end-to-end"() {
        given:
        enableWrite()
        registerAppsList([])
        stubCreateChild(1300)
        def savedState = [:]
        stubPostJson { path, body -> savedState.putAll(new JsonSlurper().parseText(body) as Map); null }
        hubGet.register('/app/ruleBuilder20Json/1300') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/1300') { params -> json(savedState) }

        when:
        def result = script.toolSetVisualRule([name: 'Stringly', definition: json(classicDefinition()), confirm: true])

        then:
        posts[0].path == '/app/ruleBuilderJson/1300'
        new JsonSlurper().parseText(posts[0].body as String).whenNodes[0].triggerType == 'switch'
        result.success == true
        result.verified == true
        result.format == 'classic'
    }

    def "create rejects a definition string that encodes a JSON array"() {
        given:
        enableWrite()

        when:
        script.toolSetVisualRule([name: 'X', definition: '[1,2,3]', confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('JSON object')
    }

    @Unroll
    def "create argument validation throws IllegalArgumentException: #label"() {
        given:
        enableWrite()

        when:
        script.toolSetVisualRule(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(fragment)

        where:
        label                                  | args                                                                                    | fragment
        'missing name'                         | [definition: [whenNodes: [], thenNodes: [], elseNodes: []], confirm: true]             | 'name is required'
        'missing definition'                   | [name: 'X', confirm: true]                                                              | 'definition is required'
        'definition mixes graph+classic keys'  | [name: 'X', definition: [nodes: [], whenNodes: []], confirm: true]                     | 'mixes graph keys'
        'definition has neither format'        | [name: 'X', definition: [foo: 'bar'], confirm: true]                                   | 'must be the editor form'
        'definition string is invalid JSON'    | [name: 'X', definition: 'not json {{{', confirm: true]                                 | 'not valid JSON'
    }

    // ==================== hub_set_visual_rule: edit ====================

    def "a classic definition edit preserves literal markup in its own name"() {
        given: 'a paused classic rule whose own name contains literal span markup'
        enableWrite()
        def state43 = [name: "Door alert <span class='text-red'>(Paused)</span>", rulePaused: true, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/43') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/43') { params -> json(state43) }
        stubPostJson { path, body -> state43.putAll(new JsonSlurper().parseText(body) as Map); null }
        def newDefinition = [whenNodes: [[result: true, deviceIds: [60], switches: [60], switchEvent: 'Turns on',
                                          index: 0, triggerType: 'switch', type: 'when']],
                             thenNodes: [[actionType: 'turnOn', deviceIds: [123], switches: [123], index: 0, type: 'then']],
                             elseNodes: []]

        when:
        def result = script.toolSetVisualRule([appId: 43, definition: newDefinition, confirm: true])

        then: 'the classic JSON name is already the own name'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == "Door alert <span class='text-red'>(Paused)</span>"
        result.success == true
        result.verified == true
        result.name == "Door alert <span class='text-red'>(Paused)</span>"
        result.rulePaused == true
    }

    def "edit full replacement (classic) preserves the rule's CURRENT rulePaused=true when paused is not passed"() {
        given: 'an existing paused classic rule'
        enableWrite()
        def state42 = [name: 'Door alert', rulePaused: true, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/42') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/42') { params -> json(state42) }
        stubPostJson { path, body -> state42.putAll(new JsonSlurper().parseText(body) as Map); null }
        def newDefinition = [whenNodes: [[result: true, deviceIds: [60], switches: [60], switchEvent: 'Turns on',
                                          index: 0, triggerType: 'switch', type: 'when']],
                             thenNodes: [[actionType: 'turnOn', deviceIds: [123], switches: [123], index: 0, type: 'then']],
                             elseNodes: []]

        when:
        def result = script.toolSetVisualRule([appId: 42, definition: newDefinition, confirm: true])

        then: 'regression-sensitive: the classic POST body always carries rulePaused, so it must echo the CURRENT paused state'
        posts[0].path == '/app/ruleBuilderJson/42'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.rulePaused == true
        body.name == 'Door alert'
        body.whenNodes[0].switchEvent == 'Turns on'

        and: 'verified replacement, with the prior definition returned as a recovery aid'
        result.success == true
        result.created == false
        result.verified == true
        result.rulePaused == true
        result.definition.thenNodes[0].actionType == 'turnOn'
        result.previousDefinition.whenNodes[0].switchEvent == 'Turns off'
    }

    def "edit full replacement (graph) re-double-encodes ruleJson and returns the previous definition"() {
        given: 'an existing graph rule storing the old graph as its ruleJson string'
        enableWrite()
        def state900 = [name: 'Graph rule', rulePaused: false, ruleJson: json(graphDefinition())]
        hubGet.register('/app/ruleBuilder20Json/900') { params ->
            json([name: state900.name, rulePaused: state900.rulePaused, ruleJson: state900.ruleJson, validationErrors: []])
        }
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state900.name = b.name
            state900.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }
        def newDefinition = [version: 1,
                             nodes: [[id: 'n1', kind: 'trigger', type: 'switch', config: [switches: [60], switchEvent: 'Turns on']],
                                     [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                                     [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                                     [id: 'n2', kind: 'action', type: 'turnOn', config: [switches: [60]]],
                                     [id: 'n3', kind: 'action', type: 'turnOff', config: [switches: [60]]]],
                             edges: [[from: 'n1', to: 'trigger-merge', port: 'next'],
                                     [from: 'trigger-merge', to: 'decision', port: 'next'],
                                     [from: 'decision', to: 'n2', port: 'true'],
                                     [from: 'n2', to: 'n3', port: 'next']]]
        def newIds = ['n1', 'trigger-merge', 'decision', 'n2', 'n3']

        when:
        def result = script.toolSetVisualRule([appId: 900, definition: newDefinition, confirm: true])

        then: 'the replacement graph rides the wire double-encoded: ruleJson is a JSON STRING in the POST body'
        posts[0].path == '/app/ruleBuilder20Json/900'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.ruleJson instanceof String
        new JsonSlurper().parseText(body.ruleJson as String).nodes*.id == newIds

        and: 'verified replacement with the prior graph returned as a recovery aid'
        result.success == true
        result.verified == true
        result.created == false
        result.format == 'graph'
        result.definition.nodes*.id == newIds
        result.previousDefinition.nodes*.id == GRAPH_IDS
    }

    def "edit of a never-saved graph omits the unavailable previousDefinition"() {
        given:
        enableWrite()
        def state = [name: 'Blank graph', rulePaused: false, ruleJson: '', validationErrors: []]
        hubGet.register('/app/ruleBuilder20Json/901') { params -> json(state) }
        stubPostJson { path, body ->
            def parsed = new JsonSlurper().parseText(body)
            state.name = parsed.name
            state.ruleJson = parsed.ruleJson
            [name: parsed.name, ruleJson: parsed.ruleJson, validationErrors: []]
        }

        when:
        def result = script.toolSetVisualRule([
            appId: 901, definition: graphDefinition(), confirm: true
        ])

        then:
        result.success == true
        result.verified == true
        !result.containsKey('previousDefinition')
    }

    def "edit full replacement reports success=false when the read-back does not confirm the rename"() {
        given: 'rule 42 answers every read with its OLD state -- the save never sticks'
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/42') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/42') { params ->
            json([name: 'Old name', rulePaused: false] + classicDefinition())
        }
        stubPostJson()  // accepts the POST, but the read-back state above never changes

        when:
        def result = script.toolSetVisualRule([appId: 42, name: 'New name', definition: classicDefinition(), confirm: true])

        then:
        posts.size() == 1
        result.success == false
        result.verified == false
        result.error.contains('did not confirm')
        result.error.contains('name ok: false')
        result.note.contains('hub_get_visual_rule')
    }

    def "classic rename+pause verifies the undecorated JSON name"() {
        given:
        enableWrite()
        def state44 = [name: 'Old name', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/44') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/44') { params -> json(state44) }
        stubPostJson { path, body ->
            // Classic builder JSON echoes the own name without display decoration.
            state44.name = 'New name'
            state44.rulePaused = true
            null
        }

        when:
        def result = script.toolSetVisualRule([appId: 44, name: 'New name', paused: true, confirm: true])

        then: 'the own name and requested pause state both verify'
        result.success == true
        result.verified == true
        result.rulePaused == true
    }

    @Unroll
    def "rename preserves builder name strings (#format, paused=#paused, #requested)"() {
        given:
        enableWrite()
        def wireState = [name: 'Old name', rulePaused: paused, promptHistory: []]
        hubGet.register('/app/ruleBuilder20Json/46') {
            format == 'classic' ? GRAPH_NOT_FOUND : json(wireState + [
                name: wireState.name + (paused ? " <span class='text-red'>(Paused)</span>" : ''),
                ruleJson: json(graphDefinition()), validationErrors: []])
        }
        hubGet.register('/app/ruleBuilderJson/46') { json(wireState + classicDefinition()) }
        stubPostJson { path, body ->
            wireState.name = new JsonSlurper().parseText(body).name
            null
        }

        when:
        def result = script.toolSetVisualRule([appId: 46, name: requested, confirm: true])

        then:
        result.success == true
        result.verified == true
        result.name == requested

        where:
        [format, paused, requested] << [
            ['classic', 'graph'], [false, true],
            ['Literal <span>(Paused)</span>', 'Literal &amp; (Paused)',
             "Literal <span class='text-red'>(Paused)</span> inside name"]
        ].combinations()
    }

    def "rename-only on an already-paused classic rule preserves its pause state"() {
        given: 'the classic name remains undecorated while paused'
        enableWrite()
        def state46 = [name: 'Old name', rulePaused: true,
                       promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/46') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/46') { params -> json(state46) }
        stubPostJson { path, body ->
            state46.name = 'New name'
            null
        }

        when: 'no paused flag is passed -- this call only renames'
        def result = script.toolSetVisualRule([appId: 46, name: 'New name', confirm: true])

        then:
        result.success == true
        result.verified == true
    }

    def "resume of a classic rule preserves a literal pause suffix"() {
        given: 'the paused rule has a literal suffix in its own name'
        enableWrite()
        def state48 = [name: 'BAT_E2E_VisualRuleRenamed (Paused)',
                       rulePaused: true, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/48') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/48') { params -> json(state48) }
        // Resume changes only the pause state; classic JSON keeps the same own name.
        hubGet.register('/app/ruleBuilderPause/48/false') { params ->
            state48.name = 'BAT_E2E_VisualRuleRenamed (Paused)'
            state48.rulePaused = false
            '{"success":true}'
        }

        when: 'resume only -- no name is passed, so requestedName falls back to the pre-write name'
        def result = script.toolSetVisualRule([appId: 48, paused: false, confirm: true])

        then: 'the own name survives the pause-state transition'
        result.success == true
        result.verified == true
        result.rulePaused == false
        result.name == 'BAT_E2E_VisualRuleRenamed (Paused)'

        and: 'and it went through the dedicated pause endpoint, not the save POST'
        hubGet.calls*.path.contains('/app/ruleBuilderPause/48/false')
    }

    def "classic full replacement with paused=true verifies the own name"() {
        given:
        enableWrite()
        def state47 = [name: 'Old name', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/47') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/47') { params ->
            json(state47) }
        stubPostJson { path, body ->
            def sent = new JsonSlurper().parseText(body) as Map
            state47.putAll(sent)
            state47.name = 'New name'
            state47.rulePaused = true
            null
        }

        when: 'the save path (_vrbApplySave), not the rename-only path'
        def result = script.toolSetVisualRule([appId: 47, name: 'New name',
                                               definition: classicDefinition(), paused: true, confirm: true])

        then:
        result.success == true
        result.verified == true
    }

    def "rename+pause still fails when the read-back name differs beyond the decoration"() {
        given:
        enableWrite()
        def state45 = [name: 'Old name', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/45') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/45') { params -> json(state45) }
        stubPostJson { path, body ->
            state45.name = "Something else <span class='text-red'>(Paused)</span>"
            state45.rulePaused = true
            null
        }

        when:
        def result = script.toolSetVisualRule([appId: 45, name: 'New name', paused: true, confirm: true])

        then: 'stripping the decoration must not turn a genuinely wrong name into a pass'
        result.success == false
        result.verified == false
    }

    def "edit full replacement (classic) with paused=true commits the pause inside the save POST body"() {
        given:
        enableWrite()
        def state43 = [name: 'Door alert', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/43') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/43') { params -> json(state43) }
        stubPostJson { path, body -> state43.putAll(new JsonSlurper().parseText(body) as Map); null }

        when:
        def result = script.toolSetVisualRule([appId: 43, definition: classicDefinition(), paused: true, confirm: true])

        then: 'the classic body always carries rulePaused, so the requested pause commits with the save'
        new JsonSlurper().parseText(posts[0].body as String).rulePaused == true

        and: 'no separate pause-endpoint call was needed'
        !hubGet.calls*.path.any { it.toString().startsWith('/app/ruleBuilderPause/') }
        result.success == true
        result.verified == true
        result.rulePaused == true
    }

    def "rename-only on a never-saved graph rule POSTs the default empty template, not a blank ruleJson"() {
        given: 'a freshly-created graph rule: stored ruleJson is blank'
        enableWrite()
        def state901 = [name: 'Unnamed rule', rulePaused: false, ruleJson: '']
        hubGet.register('/app/ruleBuilder20Json/901') { params ->
            json([name: state901.name, rulePaused: state901.rulePaused, ruleJson: state901.ruleJson, validationErrors: []])
        }
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state901.name = b.name
            state901.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }

        when:
        def result = script.toolSetVisualRule([appId: 901, name: 'Now named', confirm: true])

        then: 'the graph the 2.0 builder saves for an empty rule rode the rename instead of an empty string'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.ruleJson instanceof String
        def blank = new JsonSlurper().parseText(body.ruleJson as String)
        blank.nodes*.kind == ['merge', 'decision']
        blank.nodes.find { it.kind == 'decision' }.config.conditions == []
        blank.edges == [[from: 'trigger-merge', to: 'decision', port: 'next']]
        !body.ruleJson.contains('sampleTrigger')

        and:
        result.success == true
        result.verified == true
        result.name == 'Now named'
    }

    def "pause-only reports success=false verified=false when the read-back pause state does not match"() {
        given: 'the pause endpoint claims success but the rule reads back unpaused'
        enableWrite()
        def state902 = [name: 'Hall light', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/902') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/902') { params -> json(state902) }
        hubGet.register('/app/ruleBuilderPause/902/true') { params -> '{"success":true}' }  // lies: state never flips

        when:
        def result = script.toolSetVisualRule([appId: 902, paused: true, confirm: true])

        then:
        result.success == false
        result.verified == false
        result.error.contains('did not confirm')
        result.note.contains('hub_get_visual_rule')
    }

    @Unroll
    def "pause-only surfaces the pause endpoint's clean-JSON failure detail: #label"() {
        given: 'the pause endpoint answers a clean JSON failure'
        enableWrite()
        def state904 = [name: 'Hall light', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/904') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/904') { params -> json(state904) }
        hubGet.register('/app/ruleBuilderPause/904/true') { params -> pauseResponse }

        when:
        def result = script.toolSetVisualRule([appId: 904, paused: true, confirm: true])

        then: 'the hub-reported detail rides the note instead of being swallowed'
        result.success == false
        result.error.contains('Pause/resume failed')
        result.note.contains(noteFragment)

        where:
        label                    | pauseResponse                          | noteFragment
        'message carried'        | '{"success":false,"message":"nope"}'   | 'pause endpoint reported: nope'
        'bare success=false'     | '{"success":false}'                    | 'pause endpoint returned success=false'
    }

    def "pause-only refusal whose read-back already shows the requested state says so"() {
        given: 'the rule is running; the hub refuses the pause, but the read-back reads paused'
        enableWrite()
        def state905 = [name: 'Hall light', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/905') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/905') { params -> json(state905) }
        hubGet.register('/app/ruleBuilderPause/905/true') { params -> state905.rulePaused = true; '{"success":false,"message":"nope"}' }

        when:
        def result = script.toolSetVisualRule([appId: 905, paused: true, confirm: true])

        then: 'the failure is reported, and so is the state the hub now shows'
        result.success == false
        result.rulePaused == true
        result.error.contains('refused the pause request (pause endpoint reported: nope), although the read-back shows the requested state')
        result.note.contains('hub_get_visual_rule')
    }

    def "pause-only surfaces a non-JSON pause-endpoint response as a structured failure"() {
        given: 'hub answers the pause GET with a login page instead of {success}'
        enableWrite()
        def state903 = [name: 'Hall light', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/903') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/903') { params -> json(state903) }
        hubGet.register('/app/ruleBuilderPause/903/true') { params -> 'Please log in' }

        when:
        def result = script.toolSetVisualRule([appId: 903, paused: true, confirm: true])

        then:
        result.success == false
        result.error.contains('Pause/resume failed')
        result.note.contains('non-JSON')
    }

    def "edit rename-only (graph) re-POSTs the existing ruleJson string under the new name"() {
        given:
        enableWrite()
        def ruleJsonStr = json(graphDefinition())
        def state77 = [name: 'Old name', rulePaused: false, ruleJson: ruleJsonStr]
        hubGet.register('/app/ruleBuilder20Json/77') { params ->
            json([name: state77.name, rulePaused: state77.rulePaused, ruleJson: state77.ruleJson, validationErrors: []])
        }
        stubPostJson { path, body ->
            def b = new JsonSlurper().parseText(body)
            state77.name = b.name
            state77.ruleJson = b.ruleJson
            [name: b.name, ruleJson: b.ruleJson, validationErrors: []]
        }

        when:
        def result = script.toolSetVisualRule([appId: 77, name: 'New name', confirm: true])

        then: 'the save endpoint has no rename-only verb, so the existing graph string rides along unchanged'
        posts[0].path == '/app/ruleBuilder20Json/77'
        def body = new JsonSlurper().parseText(posts[0].body as String)
        body.name == 'New name'
        body.ruleJson == ruleJsonStr

        and: 'success only via the read-back confirming the new name'
        result.success == true
        result.verified == true
        result.format == 'graph'
        result.name == 'New name'
    }

    def "edit pause-only calls /app/ruleBuilderPause/<id>/true and verifies via read-back"() {
        given:
        enableWrite()
        def state9 = [name: 'Hall light', rulePaused: false, promptHistory: []] + classicDefinition()
        hubGet.register('/app/ruleBuilder20Json/9') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/9') { params -> json(state9) }
        hubGet.register('/app/ruleBuilderPause/9/true') { params -> state9.rulePaused = true; '{"success":true}' }
        stubPostJson()  // must NOT be hit; recorded for the assert below

        when:
        def result = script.toolSetVisualRule([appId: 9, paused: true, confirm: true])

        then:
        hubGet.calls*.path.contains('/app/ruleBuilderPause/9/true')
        posts.isEmpty()  // pause-only never re-saves the nodes
        result.success == true
        result.verified == true
        result.format == 'classic'
        result.rulePaused == true
    }

    def "edit with appId but nothing to change throws IllegalArgumentException"() {
        given:
        enableWrite()

        when:
        script.toolSetVisualRule([appId: 5, confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Nothing to change')
    }

    def "set attaches the unified rule-health report (graph rule: validationErrors drive health.broken) -- issue #254"() {
        given:
        enableWrite()
        def graphState = [name: 'Hall light', rulePaused: false, ruleJson: '{"version":1,"nodes":[],"edges":[]}',
                          validationErrors: ['Trigger device missing']]
        // _vrbDetect + read-back read the graph endpoint; the health wrapper reads ruleBuilderJson
        // first (a graph app answers with non-rule state) and then falls through to the graph endpoint.
        hubGet.register('/app/ruleBuilder20Json/9') { params -> json(graphState) }
        hubGet.register('/app/ruleBuilderJson/9') { params -> json([graphAppState: true]) }
        hubGet.register('/app/ruleBuilderPause/9/true') { params -> graphState.rulePaused = true; '{"success":true}' }

        when:
        def result = script.toolSetVisualRule([appId: 9, paused: true, confirm: true])

        then:
        result.success == true
        result.format == 'graph'
        result.health != null
        result.health.ruleFormat == 'vrb-graph'
        result.health.broken == true
        result.health.validationErrors == ['Trigger device missing']
        result.health.ok == false
    }

    def "set attaches an ok health report for a graph rule the hub identifies, with no validation errors"() {
        given: 'the hub names the app type, so health reads the Visual Rule without rendering a classic page'
        enableWrite()
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: 'Visual Rule Builder 2.0']] }
        def graphState = [name: 'Hall light', rulePaused: false, ruleJson: '{"version":1,"nodes":[],"edges":[]}',
                          validationErrors: []]
        hubGet.register('/app/ruleBuilder20Json/9') { params -> json(graphState) }
        hubGet.register('/app/ruleBuilderJson/9') { params -> json([graphAppState: true]) }
        hubGet.register('/app/ruleBuilderPause/9/true') { params -> graphState.rulePaused = true; '{"success":true}' }
        // A Visual Rule's paused flag is read from the rule's own JSON, never from the status page,
        // so the status page says the opposite here: health reading it would report false.
        hubGet.register('/installedapp/statusJson/9') { params ->
            json([appState: [[name: 'paused', value: false]], eventSubscriptions: [[name: 'switch']], scheduledJobs: []])
        }

        when:
        def result = script.toolSetVisualRule([appId: 9, paused: true, confirm: true])

        then:
        result.success == true
        result.health.ruleFormat == 'vrb-graph'
        result.health.broken == false
        result.health.paused == true
        result.health.label == 'Hall light'
        result.health.eventSubscriptionCount == 1
        result.health.scheduledJobCount == 0
        result.health.issues == []
        result.health.checkErrors == []
        result.health.unreadable == false
        result.health.ok == true
        !hubGet.calls*.path.any { it.startsWith('/installedapp/configure/json') }
    }

    def "an edit whose definition fails pre-flight throws isError validation result before any hub write"() {
        given:
        enableWrite()
        def graphState = [name: 'Hall light', rulePaused: false, ruleJson: '{"version":1,"nodes":[],"edges":[]}',
                          validationErrors: []]
        hubGet.register('/app/ruleBuilder20Json/9') { params -> json(graphState) }
        hubGet.register('/app/ruleBuilderJson/9') { params -> json([graphAppState: true]) }
        stubPostJson()

        when: "editing a graph rule with a structurally invalid graph -> nothing was written, so it is an argument error"
        script.toolSetVisualRule([appId: 9, definition: [version: 1, nodes: [], edges: []], confirm: true])

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains('pre-flight validation')
        e.message.contains('at least one trigger')
        posts.isEmpty()                  // refused before any hub write
    }

    def "set attaches health to a graph-save rejection, which names the rule it failed on"() {
        given:
        enableWrite()
        def graphState = [name: 'Hall light', rulePaused: false, ruleJson: '{"version":1,"nodes":[],"edges":[]}',
                          validationErrors: []]
        hubGet.register('/app/ruleBuilder20Json/9') { params -> json(graphState) }
        hubGet.register('/app/ruleBuilderJson/9') { params -> json([graphAppState: true]) }
        stubPostJson { path, body -> [success: false, errorMessage: "hub rejected", validationErrors: ["bad node"]] }

        when:
        def result = script.toolSetVisualRule([appId: 9, definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.appId == 9                // the shared tail's rejection carries the id a batch caller attributes by
        result.health != null
        result.health.ruleFormat == 'vrb-graph'
    }

    def "a create-time save failure omits appId and, with no caller id to fall back on, attaches no health"() {
        given: 'the child is made, then the save POST throws'
        enableWrite()
        registerAppsList([])
        stubCreateChild(19)
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false -> throw new RuntimeException('socket timeout') }
        hubGet.register('/installedapp/json/19') { params -> '' }

        when:
        def result = script.toolSetVisualRule([name: 'Never saved', definition: graphDefinition(), confirm: true])

        then: 'the one case the health attach legitimately leaves bare (see toolSetVisualRule)'
        result.success == false
        result.error.contains('Saving the new Visual Rule failed')
        !result.containsKey('appId')
        !result.containsKey('health')
    }

    def "edit with a definition format that mismatches the rule's format returns success=false without saving"() {
        given: 'rule 42 is classic; caller supplies a graph definition'
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/42') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/42') { params ->
            json([name: 'Door alert', rulePaused: false] + classicDefinition())
        }
        stubPostJson()

        when:
        def result = script.toolSetVisualRule([appId: 42, definition: graphDefinition(), confirm: true])

        then:
        result.success == false
        result.format == 'classic'
        result.error.startsWith('Rule 42 is a Visual Rule Builder 1.0 rule')
        result.error.contains('graph-format')
        !result.containsKey('hubNativeFormat')   // an edit measured THIS rule, not the hub's builders
        result.note.contains('hub_get_visual_rule')
        posts.isEmpty()
    }

    // ==================== hub_delete_visual_rule ====================

    def "delete golden path: type-gates, force-deletes, verifies gone, returns the pre-delete definition"() {
        given:
        enableWrite()
        def deleted = false
        hubGet.register('/app/ruleBuilder20Json/31') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/31') { params ->
            json([name: 'Door alert', rulePaused: false] + classicDefinition())
        }
        hubGet.register('/installedapp/json/31') { params ->
            deleted ? '' : json([id: 31, name: 'Door alert', type: 'Visual Rule Builder', disabled: false, user: true])
        }
        stubRawDelete { path -> deleted = true }

        when:
        def result = script.toolDeleteVisualRule([appId: 31, confirm: true])

        then:
        rawPaths == ['/installedapp/forcedelete/31/quiet']
        result.success == true
        result.verified == true
        result.appId == 31
        result.name == 'Door alert'
        result.format == 'classic'
        result.predeleteDefinition.whenNodes[0].triggerType == 'switch'
        result.note.contains('predeleteDefinition')
    }

    def "delete of a never-saved graph omits the unavailable predeleteDefinition"() {
        given:
        enableWrite()
        def deleted = false
        hubGet.register('/app/ruleBuilder20Json/32') { params ->
            json([name: 'Blank graph', rulePaused: false, ruleJson: '', validationErrors: []])
        }
        hubGet.register('/installedapp/json/32') { params ->
            deleted ? '' : json([id: 32, name: 'Blank graph', type: 'Visual Rule Builder', user: true])
        }
        stubRawDelete { path -> deleted = true }

        when:
        def result = script.toolDeleteVisualRule([appId: 32, confirm: true])

        then:
        result.success == true
        result.verified == true
        !result.containsKey('predeleteDefinition')
        result.note.contains('nothing to recreate')
    }

    def "delete of a graph whose ruleJson is an array never advertises a predeleteDefinition it omits"() {
        // _vrbFetchGraph parses ruleJson with no Map check, so an array-encoded graph reaches
        // the delete tail as a non-null List. The field guard drops it; the note must agree.
        given:
        enableWrite()
        def deleted = false
        hubGet.register('/app/ruleBuilder20Json/33') { params ->
            json([name: 'Array graph', rulePaused: false, ruleJson: '[{"id":1}]', validationErrors: []])
        }
        hubGet.register('/installedapp/json/33') { params ->
            deleted ? '' : json([id: 33, name: 'Array graph', type: 'Visual Rule Builder', user: true])
        }
        stubRawDelete { path -> deleted = true }

        when:
        def result = script.toolDeleteVisualRule([appId: 33, confirm: true])

        then:
        result.verified == true
        !result.containsKey('predeleteDefinition')
        result.note.contains('nothing to recreate')
    }

    def "delete reports success=false verified=false when the hub still answers for the app afterwards"() {
        given:
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/31') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/31') { params ->
            json([name: 'Sticky', rulePaused: false] + classicDefinition())
        }
        hubGet.register('/installedapp/json/31') { params ->
            json([id: 31, name: 'Sticky', type: 'Visual Rule Builder', disabled: false, user: true])
        }
        stubRawDelete()  // hub accepted the request but the app survives

        when:
        def result = script.toolDeleteVisualRule([appId: 31, confirm: true])

        then:
        result.success == false
        result.verified == false
        result.note.contains('still reports')
    }

    def "delete whose post-delete existence probe throws reports verified=false, not a confirmed delete"() {
        given: 'the rule type-gates fine, the delete is accepted, but the verification read dies'
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/911') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/911') { params ->
            json([name: 'Flaky', rulePaused: false] + classicDefinition())
        }
        hubGet.register('/installedapp/json/911') { params -> throw new RuntimeException('socket timeout') }
        stubRawDelete()

        when:
        def result = script.toolDeleteVisualRule([appId: 911, confirm: true])

        then: 'an unknown read-back must not be reported as a confirmed delete'
        result.success == false
        result.verified == false
        result.note.contains('verification read-back failed')

        and: 'the recovery aid still rides along'
        result.predeleteDefinition.whenNodes[0].triggerType == 'switch'
    }

    def "delete refuses a non-VRB appId and names its real type"() {
        given:
        enableWrite()
        hubGet.register('/app/ruleBuilder20Json/88') { params -> GRAPH_NOT_FOUND }
        hubGet.register('/app/ruleBuilderJson/88') { params -> json([label: 'some RM rule state']) }
        hubGet.register('/installedapp/json/88') { params ->
            json([id: 88, name: 'My RM Rule', type: 'Rule-5.1', disabled: false, user: true])
        }
        stubRawDelete()

        when:
        def result = script.toolDeleteVisualRule([appId: 88, confirm: true])

        then:
        result.success == false
        result.appType == 'Rule-5.1'
        result.error.contains('not a Visual Rules Builder rule')

        and: 'forcedelete was never reached for the foreign app'
        rawPaths.isEmpty()
    }

    def "delete without appId throws IllegalArgumentException"() {
        given:
        enableWrite()

        when:
        script.toolDeleteVisualRule([confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('appId is required')
    }

    // ==================== safety gates ====================

    def "hub_set_visual_rule throws SAFETY CHECK FAILED when confirm is not provided"() {
        when:
        script.toolSetVisualRule([name: 'X', definition: classicDefinition()])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_delete_visual_rule throws SAFETY CHECK FAILED when confirm is not provided"() {
        when:
        script.toolDeleteVisualRule([appId: 31])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('SAFETY CHECK FAILED')
    }

    def "hub_set_visual_rule is blocked by the Write master via executeTool"() {
        given:
        settingsMap.enableWrite = false

        when:
        script.executeTool('hub_set_visual_rule', [name: 'X', definition: classicDefinition(), confirm: true])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('Write tools are disabled')
    }


    def "hub_get_visual_rule via dispatch returns the VRB rule list with paused + the decoration removed (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        registerAppsList([
            [key: 701, data: [id: 701, appTypeId: 100, name: 'Hall light', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 702, data: [id: 702, appTypeId: 100, name: "Porch light <span class='text-red'>(Paused)</span>", type: 'Visual Rule Builder', disabled: false], children: []]
        ])

        when:
        def response = mcpDriver.callTool('hub_get_visual_rule', [:])

        then:
        response.error == null
        response.id == mcpDriver.lastSentId
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.count == 2
        inner.rules[0].appId == 701
        inner.rules[0].name == 'Hall light'
        inner.rules[0].paused == false

        and: 'the paused rule survives JSON with the decoration removed and paused:true'
        inner.rules[1].appId == 702
        inner.rules[1].name == 'Porch light'
        inner.rules[1].paused == true

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_set_visual_rule via dispatch returns isError validation result when confirm is not provided (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_set_visual_rule', [name: 'X', definition: [whenNodes: [], thenNodes: [], elseNodes: []]])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('SAFETY CHECK FAILED')

        where:
        useGateways << [true, false]
    }

    @Unroll
    def "hub_delete_visual_rule via dispatch returns isError validation result when confirm is not provided (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_delete_visual_rule', [appId: 31])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('SAFETY CHECK FAILED')

        where:
        useGateways << [true, false]
    }

    def "hub_get_visual_rule dispatches as a hub_manage_rule_machine gateway sub-tool"() {
        given:
        settingsMap.useGateways = true
        registerAppsList([
            [key: 701, data: [id: 701, appTypeId: 100, name: 'Hall light', type: 'Visual Rule Builder', disabled: false], children: []],
            [key: 702, data: [id: 702, appTypeId: 100, name: 'Door alert', type: 'Visual Rule Builder', disabled: true], children: []]
        ])
        mcpDriver.pushBody([
            jsonrpc: '2.0', id: 215, method: 'tools/call',
            params: [name: 'hub_manage_rule_machine', arguments: [tool: 'hub_get_visual_rule', args: [:]]]
        ])

        when:
        script.handleMcpRequest()
        def response = mcpDriver.parseResponseJson()

        then:
        response.error == null
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.rules*.name == ['Hall light', 'Door alert']
    }

    def "hub_get_visual_rule also dispatches through the hub_read_rules gateway (multi-gateway membership)"() {
        given:
        settingsMap.useGateways = true
        registerAppsList([
            [key: 701, data: [id: 701, appTypeId: 100, name: 'Hall light', type: 'Visual Rule Builder', disabled: false], children: []]
        ])
        mcpDriver.pushBody([
            jsonrpc: '2.0', id: 216, method: 'tools/call',
            params: [name: 'hub_read_rules', arguments: [tool: 'hub_get_visual_rule', args: [:]]]
        ])

        when:
        script.handleMcpRequest()
        def response = mcpDriver.parseResponseJson()

        then:
        response.error == null
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.rules*.appId == [701]
    }
}
