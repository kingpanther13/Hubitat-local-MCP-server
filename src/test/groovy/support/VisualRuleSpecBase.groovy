package support

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/**
 * The hub's Visual Rules Builder as the visual rule specs see it: the Visual Rules Builder app is 700 and a create
 * makes rule 801. Every write is recorded in {@code sent}, in order. The answers have the shapes seen live on
 * 2.5.3.158:
 *
 *   GET  /app/createVisualRuleBuilder20Rule -> 302, Location http://127.0.0.1:8080/app/ruleBuilder20/<id>
 *   the rule app's validateRuleJson(json)   -> {valid, validationErrors:[strings], validationIssues:[{nodeId,field,message}]},
 *                                              or null on a disabled rule
 *   POST /app/ruleBuilder20Json/<id>        -> {success, name, ruleJson, storedSuccessfully, activatedSuccessfully, ...}
 *   GET  /app/ruleBuilder20Json/<id>        -> the rule; {"success":false,...} for a disabled rule and any other id
 *   GET  /app/ruleBuilderJson/<id>          -> the stored state, {} when never saved: how a disabled rule is read
 *   GET  /app/ruleBuilderPause/<id>/<bool>  -> {"success":true}
 *   GET  /installedapp/json/<id>            -> {id, name, type, disabled, user}; 404 once the app is gone
 */
abstract class VisualRuleSpecBase extends ToolSpecBase {

    protected static final String CREATE = '/app/createVisualRuleBuilder20Rule'
    protected static final String NOT_READ = '{"success":false,"message":"Internal error occurred"}'
    protected static final String PAUSED_MARK = " <span class='text-red'>(Paused)</span>"
    protected static final String TYPE_2_0 = 'Visual Rule Builder 2.0'
    protected static final String TYPE_1_0 = 'Visual Rule Builder 1.0'

    /** What was sent to the hub: 'create', 'check 31', 'pause 31', 'resume 31', 'save 31', 'delete 31', 'disable 31'. */
    List<String> sent = []
    /** Each save's {name, ruleJson}. */
    List<Map> saves = []
    /** Each document given to validateRuleJson. */
    List<String> checked = []
    List<Map> logs = []
    List<Map> uploads = []

    /** validateRuleJson's answer; a Throwable is thrown. */
    Object verdict = [valid: true, validationErrors: [], validationIssues: []]
    /** Laid over the live save answer when a Map; else the whole answer, and a Throwable is thrown. */
    Object saveAnswer = [:]
    /** The create route's Location; null for an answer without one. */
    String createLocation = 'http://127.0.0.1:8080/app/ruleBuilder20/801'
    /** Whether a hard delete leaves the app in place. */
    boolean deleteFails = false
    /** Whether the hub ignores a disable. */
    boolean disableFails = false

    protected final Set<Integer> goneIds = []
    protected final Set<Integer> disabledIds = []

    def setup() {
        def paths = sent
        script.metaClass.getAppByAppId = { Long id ->
            if ((id as Integer) in goneIds) return null
            id == 700L ? [id: id, appType: [namespace: 'hubitat', name: 'Visual Rules Builder']] :
                    [id: id, parentAppId: 700L, appType: [namespace: 'hubitat', name: TYPE_2_0]]
        }
        script.metaClass.getChildAppsByParentId = { Long id -> id == 700L ? [700, 31, 801].collect { ruleApp(it) } : [] }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            if (path == CREATE) {
                paths << 'create'
                return [status: 302, location: createLocation, data: null]
            }
            def deletedId = (path =~ /^\/installedapp\/forcedelete\/(\d+)\/quiet$/)
            assert deletedId.matches(), "unexpected raw GET ${path}"
            paths << "delete ${deletedId.group(1)}".toString()
            if (!deleteFails) goneIds << (deletedId.group(1) as Integer)
            return [status: 302, location: '/installedapp/list', data: null]
        }
        script.metaClass.hubInternalPostJson = { String path, String jsonBody, int timeout = 420, boolean isRetry = false ->
            assert !Thread.holdsLock(scriptStaticField('ITEM_BACKUP_MANIFESTS'))
            def body = new JsonSlurper().parseText(jsonBody)
            if (path == '/installedapp/disable') {
                paths << "${body.disable ? 'disable' : 'enable'} ${body.id}".toString()
                if (!disableFails) body.disable ? disabledIds << body.id : disabledIds.remove(body.id)
                return [success: true]
            }
            paths << "save ${path - '/app/ruleBuilder20Json/'}".toString()
            saves << body
            if (saveAnswer instanceof Throwable) throw saveAnswer
            if (!(saveAnswer instanceof Map) || saveAnswer._unparseable) return saveAnswer
            return [success: true, name: body.name, ruleJson: body.ruleJson, validationErrors: [], storedSuccessfully: true,
                    activatedSuccessfully: true, storageError: null, activationError: null, validationIssues: [],
                    referencedDeviceIds: [59]] + saveAnswer
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << (new JsonSlurper().parse(b) as Map) }
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null ->
            logs << [level: level, component: component, message: message]
        }
        [31, 801].each { id -> [true, false].each { stubPause(id, it) } }
        registerApp(801, 'New rule', TYPE_2_0)
    }

    /** The rule's app as getChildAppsByParentId hands it out. */
    protected Expando ruleApp(int id) {
        new Expando(id: id as Long, validateRuleJson: { String ruleJson ->
            sent << "check ${id}".toString()
            checked << ruleJson
            if (verdict instanceof Throwable) throw verdict
            id in disabledIds ? null : verdict
        })
    }

    protected void enableWrite() {
        settingsMap.enableWrite = true
        settingsMap.enableRead = true
        stateMap.lastBackupTimestamp = 1234567890000L  // the harness's fixed now()
    }

    protected static String json(Object o) { JsonOutput.toJson(o) }

    protected static Object parsed(Object text) { new JsonSlurper().parseText(text.toString()) }

    protected static Map graph(String action = 'turnOff') {
        [version: 1,
         nodes: [[id: 't1', kind: 'trigger', type: 'switch', config: [switches: [59], switchEvent: 'Turns off']],
                 [id: 'trigger-merge', kind: 'merge', type: 'triggerMerge', config: [:]],
                 [id: 'decision', kind: 'decision', type: 'all', config: [conditions: []]],
                 [id: 'a1', kind: 'action', type: action, config: [switches: [59]]]],
         edges: [[from: 't1', to: 'trigger-merge', port: 'next'],
                 [from: 'trigger-merge', to: 'decision', port: 'next'],
                 [from: 'decision', to: 'a1', port: 'true']]]
    }

    protected static Map refusedVerdict() {
        [valid: false, validationErrors: ["Action node 'a1' has unsupported type 'bogus'"],
         validationIssues: [[nodeId: 'a1', field: 'type', message: "unsupported type 'bogus'"]]]
    }

    /** What the pause endpoint answers; a Throwable is thrown. */
    protected void stubPause(int id, boolean target, Object answer = '{"success":true}') {
        hubGet.register("/app/ruleBuilderPause/${id}/${target}") {
            sent << "${target ? 'pause' : 'resume'} ${id}".toString()
            if (answer instanceof Throwable) throw answer
            answer
        }
    }

    /** The hub's summary of an installed app, a 404 once it is deleted. */
    protected void registerApp(int id, String name, String type, boolean isDisabled = false) {
        if (isDisabled) disabledIds << id
        hubGet.register("/installedapp/json/${id}") {
            if (id in goneIds) throw new HubHttpException(404)
            json([id: id, name: name, type: type, disabled: id in disabledIds, user: false])
        }
    }

    protected void registerGone(int id) {
        goneIds << id
        registerApp(id, '', '')
        hubGet.register("/app/ruleBuilder20Json/${id}") { NOT_READ }
    }

    /** An enabled 2.0 rule. The builder read gives a paused rule's plain name; the app list's carries the marker. */
    protected void registerRule(int id, Map body = [:]) {
        def rule = [name: 'Hall', rulePaused: false, ruleJson: json(graph()), validationErrors: [], runtimeGraph: [nodes: []]] + body
        registerApp(id, "${rule.name}${rule.rulePaused ? PAUSED_MARK : ''}", TYPE_2_0)
        hubGet.register("/app/ruleBuilder20Json/${id}") { json(rule) }
    }

    /** A disabled 2.0 rule: only its stored state answers, and that holds no name. */
    protected void registerDisabledRule(int id, Map state = [:], String listedName = 'Hall') {
        registerApp(id, listedName, TYPE_2_0, true)
        hubGet.register("/app/ruleBuilder20Json/${id}") { NOT_READ }
        hubGet.register("/app/ruleBuilderJson/${id}") { json(state) }
    }

    protected static Map storedState(Map extra = [:]) {
        [ruleJson: json(graph()), graphDocument: graph(), validationErrors: [], rulePaused: false] + extra
    }

    protected void registerClassicRule(int id) {
        registerApp(id, 'Old hall', TYPE_1_0)
        hubGet.register("/app/ruleBuilder20Json/${id}") { NOT_READ }
        hubGet.register("/app/ruleBuilderJson/${id}") { json([name: 'Old hall', whenNodes: [], thenNodes: [], elseNodes: [], rulePaused: false]) }
    }

    /** The one refusal of a 1.0 rule. */
    protected static boolean isClassicRefusal(Object text, int id) {
        text.contains("${id} ") && text.contains('Visual Rule Builder 1.0 rule') && text.contains('Migrate a 1.0 rule page') &&
            text.contains("delete it on the hub's Apps page")
    }

    protected List<String> warnings() {
        logs.findAll { it.level == 'warn' && it.component == 'vrb' }*.message
    }
}
