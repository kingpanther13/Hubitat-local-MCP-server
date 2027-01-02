package server

import support.FakeAppCopies
import support.RMUtilsMock
import support.TestLocation
import support.ToolSpecBase
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared
import spock.lang.Unroll

class ToolRmNativeCrudSpec extends ToolSpecBase {

    // Apps the fake hub has deleted.
    private final Set<Integer> gone = []

    // Apps are RM rules unless a test says otherwise.
    def setup() {
        Set<Integer> deleted = gone
        script.metaClass.getAppByAppId = { id -> (id as Integer) in deleted ? null : [appType: [name: 'Rule-5.1', namespace: 'hubitat']] }
    }

    private RMUtilsMock rmUtils
    @Shared private TestLocation sharedLocation = new TestLocation()
    def setupSpec() {
        appExecutor.getLocation() >> sharedLocation
    }

    private void enableWrite() {
        settingsMap.enableWrite = true
        settingsMap.enableRead = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    private void enableReadOnly() {
        settingsMap.enableRead = true
    }

    private static String _settingKeyOf(Object k) {
        def matcher = (k?.toString() ?: "") =~ /^settings\[(.+)\]$/
        return matcher.matches() ? matcher.group(1) : null
    }

    private String appsListJson(int rmId = 21) {
        JsonOutput.toJson([apps: [
            [data: [id: rmId, name: "Rule Machine", type: "Rule Machine", user: false, hidden: false], children: []]
        ]])
    }

    private String ruleConfigJson(int ruleId, String label = "BAT-RM-test", List inputs = [], Integer parentAppId = null, Map settings = [:]) {
        def app = [id: ruleId, name: "Rule-5.1", label: label, trueLabel: label, installed: true,
                   appType: [name: "Rule-5.1", namespace: "hubitat"]]
        if (parentAppId != null) app.parentAppId = parentAppId
        JsonOutput.toJson([
            app: app,
            configPage: [name: "mainPage", title: "Edit Rule", install: true, error: null, sections: [
                [title: "", input: inputs]
            ]],
            settings: settings,
            childApps: []
        ])
    }

    private String statusJson(int ruleId, List appSettings = [], int subs = 1) {
        JsonOutput.toJson([
            installedApp: [id: ruleId],
            appSettings: appSettings,
            eventSubscriptions: (1..subs).collect { [name: "evt${it}"] },
            scheduledJobs: [],
            appState: [:],
            childAppCount: 0,
            childDeviceCount: 0
        ])
    }

    def "_settingKeyOf extracts the inner field name and is null for non-settings keys"() {
        // Pins the single source of truth every POST interceptor in this spec routes
        // through, so the stateful-matcher double-coercion shape cannot recur.
        expect:
        _settingKeyOf("settings[ReltDev1]") == "ReltDev1"
        _settingKeyOf("settings[state_1]") == "state_1"
        _settingKeyOf("settings[isCondTrig.1]") == "isCondTrig.1"
        _settingKeyOf("_action_previous") == null
        _settingKeyOf("currentPage") == null
        _settingKeyOf(null) == null
    }

    def "_settingKeyOf is repeat-call stable -- the matcher-exhaustion bug the helper exists to prevent"() {
        // The legacy idiom `def m = k =~ /.../; m[0][1]; m[0][1]` re-reads a STATEFUL
        // Matcher; under Groovy 3.0 the second read can return null because the prior
        // read advanced the matcher past its match. _settingKeyOf builds a fresh matcher
        // and reads group(1) exactly once per call, so it returns the SAME value across
        // repeated calls on the same key -- this is the property that lets every
        // interceptor read the key as many times as it needs without exhaustion.
        when:
        def first  = _settingKeyOf("settings[RelrDev_1]")
        def second = _settingKeyOf("settings[RelrDev_1]")
        def third  = _settingKeyOf("settings[RelrDev_1]")

        then:
        first == "RelrDev_1"
        second == "RelrDev_1"
        third == "RelrDev_1"
    }

    def "parent bootstrap uses native catalog entries without namespace and verifies Done"() {
        given:
        hubGet.register('/hub2/appsList') { params -> JsonOutput.toJson([apps: [], systemAppTypes: [
            [id: 731, name: 'Thermostat Controllers', allowNewInstances: true]]]) }
        def rawCalls = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            rawCalls << path
            [status: 302, location: '/installedapp/configure/88']
        }
        hubGet.register('/installedapp/configure/json/88') { params ->
            JsonOutput.toJson([app: [id: 88, installed: true, version: 1],
                              configPage: [name: 'mainPage', sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/configure/json/88/mainPage') { params ->
            JsonOutput.toJson([app: [id: 88, installed: true, version: 1],
                              configPage: [name: 'mainPage', sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/statusJson/88') { params -> statusJson(88) }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        expect:
        script._discoverParentAppId('Thermostat Controllers') == [id: 88, added: true]
        rawCalls == ['/installedapp/create/731']
        posts.any { it.path == '/installedapp/update/json' && it.body._action_update == 'Done' }
    }

    @Unroll
    def "parent bootstrap refuses unusable built-in catalog #catalog"() {
        given:
        hubGet.register('/hub2/appsList') { params -> JsonOutput.toJson([apps: [], systemAppTypes: catalog,
            userAppTypes: [[id: 999, name: 'Thermostat Controllers', namespace: 'hubitat']]]) }
        def rawCalls = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            rawCalls << path
            [status: 200, location: null, data: '']
        }

        when:
        script._discoverParentAppId('Thermostat Controllers')

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(message)
        rawCalls.isEmpty()

        where:
        catalog                                                                                        | message
        []                                                                                             | "no built-in app named 'Thermostat Controllers'"
        [[id: 731, name: 'Another App'], [id: 5, name: 'Hidden One', allowNewInstances: false]]        | 'Use a name from its app list: Another App'
        [[id: 0, name: 'Thermostat Controllers']]                                                      | "does not let 'Thermostat Controllers' be added"
        [[id: 731, name: 'Thermostat Controllers', allowNewInstances: false]]                          | "does not let 'Thermostat Controllers' be added"
        [[id: 731, name: 'Thermostat Controllers'], [id: 732, name: 'Thermostat Controllers']]         | "does not let 'Thermostat Controllers' be added"
    }

    @Unroll
    def "parent bootstrap refuses an answer that names no app: #response"() {
        given:
        hubGet.register('/hub2/appsList') { params -> JsonOutput.toJson([apps: [], systemAppTypes: [
            [id: 731, name: 'Thermostat Controllers', namespace: 'hubitat']]]) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> response }

        when:
        script._discoverParentAppId('Thermostat Controllers')

        then:
        def error = thrown(IllegalArgumentException)
        error.message.contains(message)

        where:
        response                                             | message
        null                                                 | "Adding 'Thermostat Controllers' returned null response"
        [status: 500, data: 'busy']                          | "Adding 'Thermostat Controllers' response had no Location header (status=500). Body: busy"
        [status: 302, location: '/installedapp/list']        | 'Could not extract new app id from Location: /installedapp/list'
    }

    @Unroll
    def "an installed parent avoids installation, and a user app or a child of the same type is not one (#label)"() {
        given:
        hubGet.register('/hub2/appsList') { params -> JsonOutput.toJson([apps: apps]) }

        when:
        def found = null
        try { found = script._discoverParentAppId('Rule Machine', preferred) } catch (IllegalArgumentException ignored) { }

        then:
        found?.id == id && !found?.added
        found?.installed == listed

        where:
        label                  | preferred | id   | listed       | apps
        'top level'            | null      | 88   | ['88']       | [[data: [id: 88, type: 'Rule Machine'], children: []]]
        'inside a group'       | null      | 88   | ['88']       | [[children: [[data: [id: 88, type: 'Rule Machine']]]]]
        'chosen of two'        | 89L       | 89   | null         | [[data: [id: 88, type: 'Rule Machine']], [data: [id: 89, type: 'Rule Machine']]]
        'saved parent is gone' | 7L        | 88   | ['88', '89'] | [[data: [id: 88, type: 'Rule Machine']], [data: [id: 89, type: 'Rule Machine']]]
        'two and no choice'    | null      | 88   | ['88', '89'] | [[data: [id: 88, type: 'Rule Machine']], [data: [id: 89, type: 'Rule Machine']]]
        'a user app'           | null      | null | null         | [[data: [id: 88, type: 'Rule Machine', user: true]]]
        'a child app'          | null      | null | null         | [[data: [id: 5, type: 'Other'], children: [[data: [id: 88, type: 'Rule Machine']]]]]
    }

    def "_discoverParentAppId names why the hub did not install the parent it added (app.installed reads false)"() {
        given:
        // PENDING parent that gets committed via Done, but the post-commit
        // confirmation read (_commitUserAppInstall re-reads configure/json and
        // checks app.installed) comes back false -- an inert shell. The caller learns
        // the id and the reason, so it can remove the app. configure/json/88 reports installed:false so
        // _commitUserAppInstall returns success:false.
        boolean created = false
        hubGet.register('/hub2/appsList') { params ->
            created
                ? JsonOutput.toJson([apps: [[data: [id: 88, name: "Button Controllers", type: "Button Controllers", user: false, installed: null, hidden: false], children: []]]])
                : JsonOutput.toJson([apps: [], systemAppTypes: [[id: 731, name: "Button Controllers", namespace: "hubitat"]]])
        }
        hubGet.register('/installedapp/configure/json/88') { params ->
            JsonOutput.toJson([app: [id: 88, installed: false, version: 1], configPage: [name: "mainPage", sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/configure/json/88/mainPage') { params ->
            JsonOutput.toJson([app: [id: 88, installed: false, version: 1], configPage: [name: "mainPage", sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/statusJson/88') { params -> statusJson(88) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            created = true
            [status: 302, location: '/installedapp/configure/88']
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        Map found = script._discoverParentAppId("Button Controllers")

        then:
        found.id == 88
        found.added
        found.refused.contains("app.installed=false")
    }

    def "_discoverParentAppId still returns the parent when its install commit threw"() {
        given:
        // The Done POST is the only POST in this flow, so failing every POST fails exactly the commit.
        boolean created = false
        hubGet.register('/hub2/appsList') { params ->
            created
                ? JsonOutput.toJson([apps: [[data: [id: 88, name: "Button Controllers", type: "Button Controllers", user: false, installed: null, hidden: false], children: []]]])
                : JsonOutput.toJson([apps: [], systemAppTypes: [[id: 731, name: "Button Controllers", namespace: "hubitat"]]])
        }
        hubGet.register('/installedapp/configure/json/88') { params ->
            JsonOutput.toJson([app: [id: 88, installed: true, version: 1], configPage: [name: "mainPage", sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/configure/json/88/mainPage') { params ->
            JsonOutput.toJson([app: [id: 88, installed: true, version: 1], configPage: [name: "mainPage", sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/statusJson/88') { params -> statusJson(88) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            created = true
            [status: 302, location: '/installedapp/configure/88']
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            throw new RuntimeException("transient commit failure")
        }

        when:
        def id = script._discoverParentAppId("Button Controllers")

        then: "createchild may still work"
        id == [id: 88, added: true]
    }

    def "_rmSubmitMainPageDone reports a Done the hub answers by rendering the page again as not done"() {
        given:
        hubGet.register('/installedapp/configure/json/601') { params ->
            JsonOutput.toJson([app: [id: 601, name: "Notifier", label: "N", installed: true, version: 2, appType: [name: "Notifier", namespace: "hubitat"]],
                configPage: [name: "mainPage", install: true, error: null, sections: []], settings: [:], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/601') { params ->
            JsonOutput.toJson([installedApp: [id: 601], appSettings: [], eventSubscriptions: [], scheduledJobs: [], appState: [:], childAppCount: 0, childDeviceCount: 0])
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 200, location: null, data: JsonOutput.toJson([app: [id: 601], configPage: [name: "mainPage", sections: []]])]
        }

        when:
        def outcome = script._rmSubmitMainPageDone(601)

        then:
        outcome.done == false
        outcome.reason == "the hub rendered page 'mainPage' again instead of accepting its Done"
    }

    def "_rmSubmitMainPageDone fails closed on a reply that names no location: #label"() {
        given:
        hubGet.register('/installedapp/configure/json/602') { JsonOutput.toJson([app: [id: 602], configPage: [name: 'mainPage', sections: []]]) }
        hubGet.register('/installedapp/statusJson/602') { JsonOutput.toJson([appSettings: []]) }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: reply] }

        when:
        def outcome = script._rmSubmitMainPageDone(602)

        then:
        outcome == [done: false, reason: "the hub's reply to the Done named no location"]

        where:
        label            | reply
        'no location'    | '{"status":"success"}'
        'not JSON'       | '<html>error</html>'
        'an empty reply' | ''
        'a null location' | '{"status":"success","location":null}'
    }

    def "_rmSubmitMainPageDone commits only on a top-level location, not on a re-rendered page that names one: #label"() {
        given:
        hubGet.register('/installedapp/configure/json/603') { JsonOutput.toJson([app: [id: 603], configPage: [name: 'mainPage', sections: []]]) }
        hubGet.register('/installedapp/statusJson/603') { JsonOutput.toJson([appSettings: []]) }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: reply] }

        when:
        def outcome = script._rmSubmitMainPageDone(603)

        then:
        outcome.done == done

        where:
        label                        | reply                                                                                      | done
        'an accepted Done'           | '{"status":"success","location":"/installedapp/list?section=apps"}'                        | true
        'an accepted Done as a Map'  | [status: 'success', location: '/installedapp/list?section=apps']                           | true
        'a page with a location input' | JsonOutput.toJson([configPage: [name: 'mainPage', sections: [[input: [[name: 'location', type: 'text']]]]]]) | false
        'a page with a location setting' | JsonOutput.toJson([configPage: [name: 'mainPage', sections: []], settings: [location: 'Kitchen']]) | false
    }

    def "_rmSubmitMainPageDone re-submits capability device ids from statusJson #idsField (value is null for device settings)"() {
        given:
        // Button Controller-5.1 keeps its device picker ON mainPage (unlike RM,
        // whose pickers live on sub-pages), and statusJson reports capability
        // settings with value=null -- the assigned ids live in
        // deviceIdsForDeviceList (with a deviceList id->label map alongside).
        // Rebuilding the Done form from `value` alone posts settings[buttonDev]=""
        // with _action_update=Done, which actively CLEARS the assignment
        // (verified live on fw 2.5.0.143 -- the button-rule e2e buttonDev wipe).
        hubGet.register('/installedapp/configure/json/600') { params ->
            JsonOutput.toJson([
                app: [id: 600, name: "Button Controller-5.1", label: "BC", installed: true, version: 3,
                      appType: [name: "Button Controller-5.1", namespace: "hubitat"]],
                configPage: [name: "mainPage", install: true, error: null, sections: [
                    [title: "", input: [[name: "buttonDev", type: "capability.pushableButton", multiple: true, required: true, submitOnChange: true]]]
                ]],
                settings: [buttonDev: ["479": "BtnDev"]],
                childApps: []
            ])
        }
        hubGet.register('/installedapp/statusJson/600') { params ->
            JsonOutput.toJson([
                installedApp: [id: 600],
                appSettings: [[name: "buttonDev", type: "capability.pushableButton", multiple: true, value: null] + [(idsField): idsValue]],
                eventSubscriptions: [], scheduledJobs: [], appState: [:], childAppCount: 0, childDeviceCount: 0
            ])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        script._rmSubmitMainPageDone(600)

        then: "the Done submit carries the live device id -- NOT an empty value that wipes it"
        def done = posts.find { it.path == "/installedapp/update/json" && it.body._action_update == "Done" }
        done != null
        done.body["settings[buttonDev]"] == "479"
        done.body["buttonDev.type"] == "capability.pushableButton"
        done.body["buttonDev.multiple"] == "true"
        done.body.version == "3"

        and: "the classic Done form always carries the appTypeId/appTypeName/_cancellable trio (hub 500s without them on standalone classic apps)"
        done.body.appTypeId == ""
        done.body.appTypeName == ""
        done.body._cancellable == "false"

        where:
        idsField                 | idsValue
        "deviceIdsForDeviceList" | [479]
        "deviceList"             | ["479": "BtnDev"]
    }

    def "_rmSubmitSubPageDone reconstructs device-id settings from statusJson when rebuilding the sub-page Done form"() {
        given:
        // The sub-page Done form is rebuilt via _rmLiveSettingsFromStatus, the same
        // null-value device reconstruction _rmSubmitMainPageDone uses: a capability
        // setting reports value=null with the live ids in deviceIdsForDeviceList.
        // Rebuilding from `value` alone would post settings[tDev1]="" and WIPE the
        // assignment on the Done. With hrefParams=null and a non-JSON POST response,
        // _rmNavigateToPage returns null so the helper falls back to the plain page
        // fetch (registered below) -- that fallback path is the one under test (a
        // metaClass stub on the private _rmNavigateToPage is NOT honored on the
        // intra-class call, so we steer the real helper to return null instead).
        hubGet.register('/installedapp/configure/json/650/STPage') { params ->
            JsonOutput.toJson([
                app: [id: 650, name: "Rule-5.1", label: "r", installed: true, version: 5,
                      appType: [name: "Rule-5.1", namespace: "hubitat"]],
                configPage: [name: "STPage", install: true, error: null, sections: [
                    [title: "", input: [[name: "tDev1", type: "capability.switch", multiple: true]]]
                ]],
                settings: [:], childApps: []
            ])
        }
        hubGet.register('/installedapp/statusJson/650') { params ->
            JsonOutput.toJson([
                installedApp: [id: 650],
                appSettings: [[name: "tDev1", type: "capability.switch", multiple: true, value: null, deviceIdsForDeviceList: [8]]],
                eventSubscriptions: [], scheduledJobs: [], appState: [:], childAppCount: 0, childDeviceCount: 0
            ])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            // Empty data so _rmNavigateToPage's nav POST yields no parseable JSON ->
            // navResp == null -> _rmSubmitSubPageDone falls back to the plain page fetch.
            [status: 200, location: null, data: '']
        }

        when:
        script._rmSubmitSubPageDone(650, "STPage", "mainPage", "name", null)

        then: "the back-nav Done carries the live device id -- NOT an empty value that wipes it"
        def done = posts.find { it.path == "/installedapp/update/json" && it.body._action_previous == "Done" }
        done != null
        done.body["settings[tDev1]"] == "8"
        done.body["tDev1.multiple"] == "true"
    }

    def "_rmSubmitMainPageDone returns done:false with the failure reason when the Done POST throws -- no exception propagates"() {
        given:
        // The session-end Done is best-effort: a thrown POST must degrade to a
        // structured [done:false, reason:...] signal (so a restore can surface
        // the miss) rather than bubbling an exception up to its caller.
        hubGet.register('/installedapp/configure/json/660') { params ->
            JsonOutput.toJson([
                app: [id: 660, name: "Rule-5.1", label: "r", installed: true, version: 2,
                      appType: [name: "Rule-5.1", namespace: "hubitat"]],
                configPage: [name: "mainPage", install: true, error: null, sections: [
                    [title: "", input: [[name: "origLabel", type: "text"]]]
                ]],
                settings: [:], childApps: []
            ])
        }
        hubGet.register('/installedapp/statusJson/660') { params -> statusJson(660) }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            throw new RuntimeException("boom 500")
        }

        when:
        def r = script._rmSubmitMainPageDone(660)

        then:
        noExceptionThrown()
        r.done == false
        r.reason.contains("boom 500")
    }

    def "_rmSubmitMainPageDone skips the Done click when statusJson carries no appSettings list -- no blanking POST fires"() {
        given:
        // Anomalous-shape guard: if statusJson parses but has no appSettings LIST,
        // rebuilding the form would submit EVERY input as "" (the all-fields variant
        // of the capability wipe). The helper must skip the Done entirely -- NOT POST
        // a form that blanks the page's inputs.
        hubGet.register('/installedapp/configure/json/670') { params ->
            JsonOutput.toJson([
                app: [id: 670, name: "Rule-5.1", label: "r", installed: true, version: 2,
                      appType: [name: "Rule-5.1", namespace: "hubitat"]],
                configPage: [name: "mainPage", install: true, error: null, sections: [
                    [title: "", input: [[name: "origLabel", type: "text"]]]
                ]],
                settings: [:], childApps: []
            ])
        }
        hubGet.register('/installedapp/statusJson/670') { params ->
            JsonOutput.toJson([installedApp: [id: 670]])   // NO appSettings key at all
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def r = script._rmSubmitMainPageDone(670)

        then: "the Done is skipped with an appSettings reason -- no update/json POST blanks the inputs"
        r.done == false
        r.reason.contains("appSettings")
        !posts.any { it.path == "/installedapp/update/json" }
    }

    def "_rmSubmitMainPageDone commits on the selectActions page for Button Rule-5.1 (NOT mainPage)"() {
        given:
        // Button Rule-5.1's root/commit page is named selectActions (playing
        // mainPage's role). The trailing Done renders the root page once and
        // posts the Done to the page it names; a hardcoded mainPage would miss.
        def fetched = []
        hubGet.register('/installedapp/configure/json/710') { params ->
            fetched << "root"
            JsonOutput.toJson([app: [id: 710, installed: true, version: 3, appType: [name: "Button Rule-5.1", namespace: "hubitat"]],
                               configPage: [name: "selectActions", sections: []], settings: [:]])
        }
        hubGet.register('/installedapp/configure/json/710/selectActions') { params ->
            fetched << "selectActions"
            JsonOutput.toJson([app: [id: 710, name: "Button Rule-5.1", label: "r", installed: true, version: 3,
                                     appType: [name: "Button Rule-5.1", namespace: "hubitat"]],
                               configPage: [name: "selectActions", install: true, error: null, sections: [
                                   [title: "", input: [[name: "origLabel", type: "text"]]]
                               ]],
                               settings: [:], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/710') { statusJson(710) }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def r = script._rmSubmitMainPageDone(710)

        then: "the root render names the commit page (selectActions), which is posted -- and the Done succeeds"
        fetched == ["root"]
        def done = posts.find { it.path == "/installedapp/update/json" }
        done != null
        done.body.currentPage == "selectActions"
        r.done == true
    }

    def "native document reference is available through the read guide without write gates"() {
        when:
        def result = script.toolGetToolGuide('set_rule_reference')
        then:
        result.success
        result.section == 'set_rule_reference'
        result.content.contains('changes')
        result.content.contains('native names')
    }

    def "a native-app delete whose request fails says it may have landed and keeps the backup"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/200') { params -> ruleConfigJson(200, "to-delete") }
        hubGet.register('/installedapp/statusJson/200') { params -> statusJson(200) }
        def files = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> files.put(fn, b) }
        script.metaClass.downloadHubFile = { String fn -> files.get(fn) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> throw new RuntimeException('Read timed out') }

        when:
        def result = script.toolDeleteNativeApp([appId: 200, force: true, confirm: true])

        then:
        result.success == false
        result.error.contains('Read timed out')
        result.note.contains('may have landed')
        result.backup?.backupKey?.startsWith('rm-rule_200_')
    }

    def "delete_rm_rule snapshots, then force-deletes when force=true"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/200') { params -> ruleConfigJson(200, "to-delete") }
        hubGet.register('/installedapp/statusJson/200') { params -> statusJson(200) }
        def files = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] b -> files.put(fn, b) }
        script.metaClass.downloadHubFile = { String fn -> files.get(fn) }

        def rawCalls = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            rawCalls << path
            gone << 200
            [status: 302, location: "/installedapps", data: ""]
        }

        when:
        def result = script.toolDeleteNativeApp([appId: 200, force: true, confirm: true])

        then:
        rawCalls.any { it == "/installedapp/forcedelete/200/quiet" }
        result.success == true
        result.mode == "forcedelete"
        result.backup?.backupKey?.startsWith("rm-rule_200_")
        result.backup?.type == "rm-rule"

        and: "the children check and the snapshot share one read of the page"
        hubGet.calls.count { it.path == '/installedapp/configure/json/200' } == 1

        and: "the snapshot is registered in the unified item-backup manifest so hub_list_backups picks it up"
        backupIndex?.values()?.any { it.type == "rm-rule" && it.ruleId == 200 }

        when: "a client reads the generated handle as a JSON String"
        def backup = script.toolGetItemBackup([backupKey: result.backup.backupKey.toString()])

        then:
        backup.error == null
        backup.type == 'rm-rule'
        backup.howToRestore.contains('hub_restore_backup')
        backup.howToRestore.contains(result.backup.backupKey.toString())
        !backup.howToRestore.contains('Drivers Code')
        def snapshot = new JsonSlurper().parseText(backup.source)
        snapshot.appId == 200
        snapshot.appLabel == 'to-delete'
    }

    @spock.lang.Unroll
    def "a delete's backup in full storage pushes out the oldest one unless a restore is reading it (protected #kept)"() {
        given: 'the oldest backup fills the 1 MB budget but for a few bytes'
        enableWrite()
        settingsMap.backupBudgetMb = 1
        String oldest = 'rm-rule_100_20260101-000000-000'
        backupIndex = [(oldest): [type: 'rm-rule', id: 100, ruleId: 100, fileName: 'old.json', timestamp: 1L, sizeBytes: 1024 * 1024 - 5]]
        hubGet.register('/installedapp/configure/json/200') { params -> ruleConfigJson(200, "copy") }
        hubGet.register('/installedapp/statusJson/200') { params -> statusJson(200) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        script.metaClass.deleteHubFile = { String fn -> }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> gone << 200; [status: 302, location: "/installedapps", data: ""] }

        when:
        def result = script.toolDeleteNativeApp([appId: 200, force: true, confirm: true] + (kept ? [protectedBackupKey: oldest] : [:]))

        then:
        result.success == true
        backupIndex.containsKey(oldest) == kept
        backupIndex.containsKey(result.backup.backupKey.toString())

        where:
        kept << [true, false]
    }

    @spock.lang.Unroll
    def "a delete's backup of a #typeName names it as #noun"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/200') { params ->
            Map page = new JsonSlurper().parseText(ruleConfigJson(200, "to-delete"))
            page.app.name = typeName
            page.app.appType.name = typeName
            JsonOutput.toJson(page)
        }
        hubGet.register('/installedapp/statusJson/200') { params -> statusJson(200) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> gone << 200; [status: 302, location: "/installedapps", data: ""] }

        when:
        def backup = script.toolDeleteNativeApp([appId: 200, force: true, confirm: true]).backup

        then: "the stored key and type stay rm-rule, which restore and listing go by"
        backup.backupKey.startsWith('rm-rule_200_') && backup.type == 'rm-rule'
        backup.rollbackScope.startsWith("Restoring this baseline returns ${noun} 200 to its state at ")
        (backup.ruleId == 200) == (noun == 'rule')
        (backup.appId == 200) == (noun == 'app')
        backupIndex.values().find { it.type == 'rm-rule' }.ruleId == 200

        where:
        typeName          | noun
        'Rule-5.1'        | 'rule'
        'Button Rule-5.1' | 'rule'
        'Group-2.1'       | 'app'
        'Some User App'   | 'app'
    }

    def "delete_rm_rule reports a structured refusal when the pre-delete snapshot cannot be taken"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String key = null, activePage = null ->
            throw new IllegalStateException("the app's settings could not be read, so no snapshot was taken; nothing was changed")
        }
        def rawCalls = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> rawCalls << path; [status: 302, location: "/installedapps", data: ""] }

        when:
        def result = script.toolDeleteNativeApp([appId: 202, force: true, confirm: true])

        then:
        result.success == false
        result.appId == 202
        result.error.contains("no snapshot was taken")
        result.note.contains("Nothing was deleted")
        rawCalls.isEmpty()
    }

    def "_rmSubmitMainPageDone on a root page that carries no name returns done:false and posts nothing"() {
        given:
        hubGet.register('/installedapp/configure/json/682') { params ->
            JsonOutput.toJson([app: [id: 682, name: "BAT user app", label: "u", installed: true, version: 1, appType: [name: "BAT user app", namespace: "mcptest"]],
                configPage: [install: true, error: null, sections: [[title: "", input: [[name: "note", type: "text"]]]]],
                settings: [note: "root"], childApps: []])
        }
        def bodies = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> bodies << body; [status: 200, data: '{"location":"/installedapp/list"}'] }

        when:
        def r = script._rmSubmitMainPageDone(682)

        then:
        r.done == false
        r.reason == "the app's root page carries no name"
        bodies.isEmpty()
        !hubGet.calls.any { it.path == '/installedapp/statusJson/682' }
    }

    def "_rmSubmitMainPageDone presses the Done of the app's own root page, whatever it is named"() {
        given:
        hubGet.register('/installedapp/configure/json/681') { params ->
            JsonOutput.toJson([app: [id: 681, name: "BAT user app", label: "u", installed: true, version: 1, appType: [name: "BAT user app", namespace: "mcptest"]],
                configPage: [name: "pageMain", install: true, error: null, sections: [[title: "", input: [[name: "note", type: "text"]]]]],
                settings: [note: "root"], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/681') { params ->
            JsonOutput.toJson([installedApp: [id: 681], appSettings: [[name: "note", type: "text", value: "root", multiple: false]]])
        }
        def bodies = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> bodies << body; [status: 200, data: '{"location":"/installedapp/list"}'] }

        when:
        def r = script._rmSubmitMainPageDone(681)

        then:
        r.done == true
        bodies.size() == 1
        bodies[0].currentPage == "pageMain"
        bodies[0]._action_update == "Done"
        bodies[0]["settings[note]"] == "root"
    }

    @Unroll
    def "deleting an app with children names them and needs force (force #force)"() {
        given:
        enableWrite()
        def config = new groovy.json.JsonSlurper().parseText(ruleConfigJson(201, "parent"))
        config.childApps = [[id: 251, label: "Desk <span>(Not Installed)</span>"]]
        config.childDevices = [[id: 42, name: "Scene switch"]]
        hubGet.register('/installedapp/configure/json/201') { params -> JsonOutput.toJson(config) }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        List deletes = [], uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << fn }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> deletes << path; gone << 201; [status: 302, location: '/installedapps', data: ''] }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, force: force, confirm: true])

        then:
        result.success == force
        (force ? result.note : result.error).contains("1 child app(s): 251 'Desk (Not Installed)'; 1 child device(s): 42 'Scene switch'")
        force || result.note.contains('force=true')
        deletes.any { it.contains('forcedelete/201') } == force
        uploads.isEmpty() == !force

        where:
        force << [false, true]
    }

    @spock.lang.Unroll
    def "a forced delete tells the child apps its backup holds from what it does not hold (one unread: #unread)"() {
        given:
        enableWrite()
        def config = new groovy.json.JsonSlurper().parseText(ruleConfigJson(201, "parent"))
        config.childApps = [[id: 251, label: "Desk"], [id: 252, label: "Lamp"]]
        config.childDevices = [[id: 42, name: "Scene switch"]]
        hubGet.register('/installedapp/configure/json/201') { params -> JsonOutput.toJson(config) }
        hubGet.register('/installedapp/configure/json/251') { params -> JsonOutput.toJson([app: [id: 251], configPage: [sections: []], childApps: [[id: 253, label: 'Shelf']], childDevices: [[id: 43, name: 'Desk scene']]]) }
        hubGet.register('/installedapp/configure/json/252') { params -> if (unread) throw new IOException('hub busy'); JsonOutput.toJson([app: [id: 252], configPage: [sections: []]]) }
        hubGet.register('/installedapp/configure/json/253') { params -> JsonOutput.toJson([app: [id: 253], configPage: [sections: []]]) }
        def saved = null
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> saved = readPage; [backupKey: 'k', childAppsHeld: ['251']] }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> gone << 201; [status: 302, location: '/installedapps', data: ''] }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, force: true, confirm: true])

        then:
        result.success == true
        result.note.contains("held by this backup: 251 'Desk'. ")
        result.note.contains("not in this backup: ${lost}. ")
        result.note.contains('could not all be listed first (') == unread
        saved.childDevices*.id == (unread ? [42] : [42, 43])

        where:
        unread | lost
        false  | "2 child app(s): 252 'Lamp', 253 'Shelf'; 2 child device(s): 42 'Scene switch', 43 'Desk scene'"
        true   | "1 child app(s): 252 'Lamp'; 1 child device(s): 42 'Scene switch'"
    }

    @Unroll
    def "a delete whose child apps cannot be read is refused without force (force #force)"() {
        given: 'the first read of the page fails and the backup that follows works'
        enableWrite()
        int reads = 0
        hubGet.register('/installedapp/configure/json/201') { params ->
            if (reads++ == 0) throw new IOException('read timed out')
            ruleConfigJson(201, "parent")
        }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        List deletes = []
        hubGet.register('/installedapp/delete/201') { params -> deletes << 'soft'; JsonOutput.toJson([success: true]) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> if (path.contains('forcedelete')) { deletes << 'force'; gone << 201 }; [status: 302, location: '/installedapps', data: ''] }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, force: force, confirm: true])

        then:
        result.success == force
        result.backup != null
        deletes == (force ? ['force'] : [])
        (force ? result.note : result.error).contains('read timed out')
        force || result.note.contains('pass force=true')

        where:
        force << [false, true]
    }

    @Unroll
    def "hub_delete_native_app via dispatch refuses an app with only #children and offers force (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def config = new groovy.json.JsonSlurper().parseText(ruleConfigJson(201, "parent")) + rows
        hubGet.register('/installedapp/configure/json/201') { params -> JsonOutput.toJson(config) }
        List deletes = []
        hubGet.register('/installedapp/delete/201') { params -> deletes << 'soft'; JsonOutput.toJson([success: true]) }
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << fn }

        when:
        def response = mcpDriver.callTool('hub_delete_native_app', [appId: 201, confirm: true])
        def inner = mcpDriver.parseInner(response)

        then:
        response.result.isError == true
        inner.error.contains("App 201 has ${children}. The hub would delete them with it")
        inner.note.contains('Nothing was deleted')
        inner.note.contains('force=true')
        deletes.isEmpty()
        uploads.isEmpty()

        where:
        useGateways | children                         | rows
        true        | "1 child app(s): 251 'Desk'"     | [childApps: [[id: 251, label: 'Desk']], childDevices: []]
        false       | "1 child device(s): 42 'Switch'" | [childApps: [], childDevices: [[id: 42, name: 'Switch']]]
    }

    def "delete_rm_rule soft-delete surfaces hubMessage on refusal"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/201') { params -> ruleConfigJson(201, "blocked") }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        hubGet.register('/installedapp/delete/201') { params ->
            JsonOutput.toJson([success: false, message: "Cannot delete: rule has child devices"])
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, confirm: true])

        then:
        result.success == false
        result.hubMessage?.contains("child devices")
        result.error.contains("The hub refused to delete app") && result.error.contains("child devices")
        result.note?.contains("force=true")
        result.backup != null
    }

    @Unroll
    def "a delete is judged by whether the app is gone, not by the hub's answer (force #force, answer #answer, gone #lands)"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/201') { params -> ruleConfigJson(201, "kept") }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        hubGet.register('/installedapp/delete/201') { params -> if (lands) gone << 201; answer }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> if (lands) gone << 201; answer }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, force: force, confirm: true])

        then:
        result.success == lands
        result.mode == (force ? 'forcedelete' : 'delete')
        result.backup.backupKey.startsWith('rm-rule_201_')
        lands || result.error == 'The hub accepted the delete of app 201, but the app still exists'
        lands || result.note.startsWith('Check it with hub_get_app_config(appId=201) before retrying')
        lands || result.note.contains('force=true deletes the app regardless') == !force

        where:
        force | answer                                 | lands
        false | '<html>Login</html>'                   | false
        false | '{}'                                   | false
        false | '{"success":true}'                     | false
        false | '<html>Apps</html>'                    | true
        true  | [status: 302, location: '/login']      | false
        true  | [:]                                    | false
        true  | [status: 302, location: '/installedapps'] | true
    }

    def "a delete that cannot be checked afterwards says it may have landed"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/201') { params -> ruleConfigJson(201, "unknown") }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        boolean sent = false
        script.metaClass.getAppByAppId = { id ->
            if (sent) throw new IllegalStateException('lookup failed')
            [appType: [name: 'Rule-5.1', namespace: 'hubitat']]
        }
        hubGet.register('/installedapp/delete/201') { params -> sent = true; '{"success":true}' }

        when:
        def result = script.toolDeleteNativeApp([appId: 201, confirm: true])

        then:
        result.success == false
        result.error == 'lookup failed'
        result.note.startsWith('The delete may have landed')
        result.backup != null
    }

    @Unroll
    def "hub_delete_native_app via dispatch reports an app that is still there as an error (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/installedapp/configure/json/201') { params -> ruleConfigJson(201, "kept") }
        hubGet.register('/installedapp/statusJson/201') { params -> statusJson(201) }
        hubGet.register('/installedapp/delete/201') { params -> '<html>Login</html>' }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def response = mcpDriver.callTool('hub_delete_native_app', [appId: 201, confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('the app still exists')

        where:
        useGateways << [true, false]
    }

    private List editBackupRule504(String label, boolean everyWrite) {
        enableWrite()
        settingsMap.backupEveryRuleWrite = everyWrite
        def clock = [1234567890000L]
        NOW_OVERRIDE.set({ -> clock[0] })
        hubGet.register('/installedapp/configure/json/504') { params -> ruleConfigJson(504, label) }
        hubGet.register('/installedapp/statusJson/504') { params -> statusJson(504) }
        Map files = [:]
        List deleted = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> files[fn] = b }
        script.metaClass.downloadHubFile = { String fn -> files[fn] }
        script.metaClass.deleteHubFile = { String fn -> deleted << fn; files.remove(fn) }
        return [clock, files, deleted]
    }

    def "backupEveryRuleWrite takes a fresh snapshot before every edit and keeps each while the budget has room"() {
        given:
        def (clock, files, deleted) = editBackupRule504("strict", true)
        backupIndex = ["rm-rule_77_other": [type: "rm-rule", id: 77, ruleId: 77, fileName: "mcp-rm-backup-77-other.json",
                                             timestamp: clock[0] - 120_000L, sourceLength: 10, sizeBytes: 10]]

        when: 'eight edits a second apart'
        List backups = (1..8).collect {
            clock[0] += 1000L
            script._rmBackupBeforeEdit(504, "pre-native-form")
        }

        then: 'each edit has its own snapshot file and key'
        backups*.backupKey.collect { it.toString() }.unique().size() == 8
        files.size() == 8
        backups.every { it.baselineReused == false }
        backupIndex.findAll { k, v -> v.ruleId == 504 }.keySet() == backups.collect { it.backupKey.toString() } as Set
        deleted.isEmpty()
        backupIndex.containsKey("rm-rule_77_other")

        and: 'no retention kind, only the one eviction rule'
        backups.every { !it.containsKey('retention') && it.retentionNote == script._itemBackupRetentionNote() }
        backupIndex.values().every { !it.containsKey('retention') }
    }

    def "without backupEveryRuleWrite an edit within the hour reuses the rule's snapshot"() {
        given:
        def (clock, files, deleted) = editBackupRule504("reuse", false)

        when:
        def first = script._rmBackupBeforeEdit(504, "pre-native-form")
        clock[0] += 1000L
        def second = script._rmBackupBeforeEdit(504, "pre-native-update")
        clock[0] += 61 * 60 * 1000L
        def later = script._rmBackupBeforeEdit(504, "pre-native-update")

        then: 'the second edit reuses the first snapshot; an edit an hour later takes a new one'
        second.backupKey == first.backupKey
        second.baselineReused == true
        later.backupKey != first.backupKey
        later.baselineReused == false
        files.size() == 2
        !second.containsKey('retention')

        and: 'a reused baseline keeps the reason it was first taken under'
        first.reason == 'pre-native-form'
        second.reason == 'pre-native-form'
        later.reason == 'pre-native-update'

        and: 'the reply names the app, while the stored entry keeps the rm-rule key and type that restore and listing go by'
        [first, second, later].every { it.appId == 504 && !it.containsKey('ruleId') && !it.rollbackScope.contains('rule') }
        first.rollbackScope == "Restoring this baseline returns app 504 to its state at ${script.formatTimestamp(first.timestamp as Long)}.".toString()
        second.rollbackScope == "Restoring this baseline reverts every edit to app 504 since ${script.formatTimestamp(first.timestamp as Long)}.".toString()
        first.backupKey.startsWith('rm-rule_504_')
        backupIndex[first.backupKey].type == 'rm-rule' && backupIndex[first.backupKey].ruleId == 504
    }

    @spock.lang.Unroll
    def "a baseline taken during a restore keeps the backup being restored in full storage (baseline reused: #reused, named: #key)"() {
        given:
        def (clock, files, deleted) = editBackupRule504("keep", false)
        backupIndex = ["rm-rule_9_source": [type: "rm-rule", id: 9, ruleId: 9, fileName: "source.json", timestamp: 1L, sizeBytes: 10L * 1024 * 1024]]
        if (reused) {
            script._rmBackupBeforeEdit(504, "pre-native-form", null, "rm-rule_9_source")
            clock[0] += 1000L
            assert backupIndex.containsKey("rm-rule_9_source")
        }

        when:
        def backup = script._rmBackupBeforeEdit(504, "pre-native-create", null, key)

        then:
        backup.baselineReused == reused
        backupIndex.containsKey("rm-rule_9_source") == (key != null)

        where:
        [reused, key] << [[false, true], ["rm-rule_9_source", null]].combinations()
    }

    def "a reused baseline refuses a rule that no longer exists, without rendering its page"() {
        given:
        def (clock, files, deleted) = editBackupRule504("gone", false)
        script._rmBackupBeforeEdit(504, "pre-native-form")
        clock[0] += 1000L
        hubGet.calls.clear()
        script.metaClass.getAppByAppId = { id -> null }

        when:
        script._rmBackupBeforeEdit(504, "pre-native-form")

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('App 504 not found. Nothing was changed.')
        !hubGet.calls*.path.any { it.startsWith('/installedapp/configure/json') }
        files.size() == 1
    }

    def "hub_list_backups surfaces rm-rule entries with rule-specific metadata alongside app/driver entries"() {
        given:
        enableReadOnly()
        backupIndex = [
            "app_50": [type: "app", id: "50", fileName: "mcp-backup-app-50.groovy", version: 12, timestamp: 1000, sourceLength: 100],
            "rm-rule_100_20260101-000001": [type: "rm-rule", id: 100, ruleId: 100, fileName: "mcp-rm-backup-100-20260101-000001.json",
                                            reason: "pre-update", appLabel: "rule A", timestamp: 2000, sourceLength: 500],
            "rm-rule_200_20260102-000001": [type: "rm-rule", id: 200, ruleId: 200, fileName: "mcp-rm-backup-200-20260102-000001.json",
                                            reason: "pre-delete", appLabel: "rule B", timestamp: 3000, sourceLength: 600]
        ]

        when:
        def result = script.toolListItemBackups()

        then: "all three entries returned, newest first"
        result.total == 3
        result.backups[0].type == "rm-rule"
        result.backups[0].ruleId == 200
        result.backups[1].type == "rm-rule"
        result.backups[1].appLabel == "rule A"
        result.backups[2].type == "app"

        and: "type-specific fields surface only on the matching entry shape"
        result.backups[0].reason == "pre-delete"
        !result.backups[0].containsKey("version")
        result.backups[2].version == 12
        !result.backups[2].containsKey("ruleId")
    }

    def "hub_restore_backup dispatches rm-rule entries through the rule restore path (in-place when rule exists)"() {
        given:
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1,
            ruleId: 300,
            reason: "pre-update",
            timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z",
            appLabel: "restored",
            configJson: [
                app: [id: 300, label: "restored"],
                configPage: [sections: [[title: "", input: [
                    [name: "tDev0", type: "capability.switch", multiple: true]
                ]]]],
                settings: [tDev0: [8, 9]]
            ],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_300_x": [type: "rm-rule", id: 300, ruleId: 300,
                              fileName: "mcp-rm-backup-300-x.json", reason: "pre-update",
                              appLabel: "restored", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn ->
            assert Thread.holdsLock(scriptStaticField('ITEM_BACKUP_MANIFESTS'))
            fn == "mcp-rm-backup-300-x.json" ? snapshotBytes : null
        }
        hubGet.register('/installedapp/configure/json/300') { params ->
            ruleConfigJson(300, "restored", [[name: "tDev0", type: "capability.switch", multiple: true]])
        }
        hubGet.register('/installedapp/statusJson/300') { params ->
            statusJson(300, [[name: "tDev0", type: "capability.switch", multiple: true, value: "8,9"]])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            assert !Thread.holdsLock(scriptStaticField('ITEM_BACKUP_MANIFESTS'))
            posts << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_300_x", confirm: true])

        then: "rule id preserved, settings replayed, multiple contract honored"
        result.success == true
        result.type == "rm-rule"
        result.ruleId == 300
        result.originalRuleId == 300
        result.recreated == false
        def settingsPost = posts.find { it.path == "/installedapp/update/json" }
        settingsPost.body["settings[tDev0]"] == "8,9"
        settingsPost.body["tDev0.multiple"] == "true"
    }

    @Unroll
    def "restore refuses recreation after a failed config read with #inventoryCase inventory"() {
        given:
        enableWrite()
        def snapshot = [schemaVersion: 1, ruleId: 400, appLabel: 'existing rule',
                        configJson: [settings: [origLabel: 'existing rule']], statusJson: [:]]
        backupIndex = [
            'rm-rule_400_x': [type: 'rm-rule', id: 400, ruleId: 400, fileName: 'snapshot.json']
        ]
        script.metaClass.downloadHubFile = { String name -> JsonOutput.toJson(snapshot).getBytes('UTF-8') }
        hubGet.register('/installedapp/configure/json/400') { params -> throw new IOException('temporary config failure') }
        hubGet.register('/hub2/appsList') { params -> inventory }
        hubGet.register('/installedapp/configure/json/401') { params -> ruleConfigJson(401) }
        hubGet.register('/installedapp/statusJson/401') { params -> statusJson(401) }
        def mutations = []
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            mutations << path
            [status: 302, location: '/installedapp/configure/401', data: '']
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer timeout = 420 ->
            mutations << path
            [status: 200, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'rm-rule_400_x', confirm: true])

        then:
        result.success == false
        result.error.contains('400')
        result.note.contains('No replacement')
        mutations.isEmpty()

        where:
        inventoryCase        | inventory
        'existing target'    | '{"apps":[{"data":{"id":21},"children":[{"data":{"id":400}}]}]}'
        'nested target'      | '{"apps":[{"children":[{"data":{"id":21},"children":[{"data":{"id":400}}]}]}]}'
        'empty response'     | ''
        'invalid JSON'       | 'not JSON'
        'missing apps'       | '{}'
        'non-list apps'      | '{"apps":{}}'
        'malformed node'     | '{"apps":[{"data":{"id":21},"children":[null]}]}'
        'missing node id'    | '{"apps":[{"data":{"id":21},"children":[{"data":{"name":"unknown"}}]}]}'
        'invalid node id'    | '{"apps":[{"data":{"id":21},"children":[{"data":{"id":"unknown"}}]}]}'
        'non-list children'  | '{"apps":[{"data":{"id":21},"children":{}}]}'
    }

    @Unroll
    def "hub_restore_backup recreates a deleted rule with a fresh id (structuralContainer=#structuralContainer)"() {
        given:
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1,
            ruleId: 400,
            reason: "pre-delete",
            timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z",
            appLabel: "gone-rule",
            configJson: [
                app: [id: 400, label: "gone-rule"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]],
                settings: [origLabel: "gone-rule"]
            ],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_400_y": [type: "rm-rule", id: 400, ruleId: 400,
                              fileName: "mcp-rm-backup-400-y.json", reason: "pre-delete",
                              appLabel: "gone-rule", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/hub2/appsList') { params ->
            structuralContainer ? JsonOutput.toJson([apps: [[children: new JsonSlurper().parseText(appsListJson(21)).apps]]]) : appsListJson(21)
        }
        hubGet.register('/installedapp/configure/json/400') { params ->
            throw new RuntimeException("404 — rule gone")
        }
        hubGet.register('/installedapp/configure/json/401') { params ->
            ruleConfigJson(401, "gone-rule", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/401') { params -> statusJson(401) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            [status: 302, location: "/installedapp/configure/401", data: ""]
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_400_y", confirm: true])

        then:
        result.success == true
        result.type == "rm-rule"
        result.recreated == true
        result.ruleId == 401
        result.originalRuleId == 400

        where:
        structuralContainer << [false, true]
    }

    def "hub_restore_backup uses rule_machine default when snapshot has no appType field (legacy snapshot)"() {
        given: 'a legacy rm-rule snapshot captured before the appType field was added'
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1,
            ruleId: 350,
            reason: "pre-delete",
            timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z",
            appLabel: "legacy-rule",
            // no appType field: _rmRestoreFromBackup must default to "rule_machine"
            configJson: [
                app: [id: 350, label: "legacy-rule"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]],
                settings: [origLabel: "legacy-rule"]
            ],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_350_z": [type: "rm-rule", id: 350, ruleId: 350,
                              fileName: "mcp-rm-backup-350-z.json", reason: "pre-delete",
                              appLabel: "legacy-rule", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/hub2/appsList') { params -> appsListJson(21) }
        hubGet.register('/installedapp/configure/json/350') { params ->
            throw new RuntimeException("404 -- rule gone")
        }
        hubGet.register('/installedapp/configure/json/351') { params ->
            ruleConfigJson(351, "legacy-rule", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/351') { params -> statusJson(351) }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            [status: 302, location: "/installedapp/configure/351", data: ""]
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_350_z", confirm: true])

        then: 'succeeds -- the missing appType field defaults to a Rule Machine rule'
        result.success == true
        result.type == "rm-rule"
        result.recreated == true
        result.ruleId == 351
        result.originalRuleId == 350
    }

    def "hub_restore_backup surfaces success:false when settings replay throws mid-flow"() {
        given: 'rule still exists in-place; _rmUpdateAppSettings will throw mid-replay'
        enableWrite()
        def snapshot = [
            schemaVersion: 1,
            ruleId: 360,
            reason: "pre-update",
            timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z",
            appLabel: "replay-err",
            configJson: [
                app: [id: 360, label: "replay-err"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]],
                settings: [origLabel: "replay-err"]
            ],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_360_w": [type: "rm-rule", id: 360, ruleId: 360,
                              fileName: "mcp-rm-backup-360-w.json", reason: "pre-update",
                              appLabel: "replay-err", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/360') { params ->
            ruleConfigJson(360, "replay-err", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/360') { params -> statusJson(360) }
        // hubInternalPostForm throws on the settings replay POST
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            if (path == "/installedapp/update/json")
                throw new RuntimeException("hub returned 500 during settings replay")
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_360_w", confirm: true])

        then: 'success is false with a message that includes the restore-partially-applied note'
        result.success == false
        result.type == "rm-rule"
        result.ruleId == 360
        result.error?.contains("failed during settings replay")
        result.note?.contains("incomplete settings")
    }

    def "a restore whose settings replay commits but whose closing Done fails says so"() {
        given: "the rule exists in place; the replay POST lands, the closing Done does not"
        enableWrite()
        def snapshot = [
            schemaVersion: 1, ruleId: 361, reason: "pre-test", timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z", appLabel: "click-err",
            configJson: [
                app: [id: 361, label: "click-err"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]],
                settings: [origLabel: "click-err"]
            ],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_361_w": [type: "rm-rule", id: 361, ruleId: 361,
                              fileName: "mcp-rm-backup-361-w.json", reason: "pre-test",
                              appLabel: "click-err", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/361') { params ->
            ruleConfigJson(361, "click-err", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/361') { params -> statusJson(361) }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posted << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> throw new RuntimeException("status code: 500, reason phrase: Server Error") }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_361_w", confirm: true])

        then: "the envelope names the step and the recovery, instead of blaming the replay"
        result.success == false
        result.failedStep == "the closing Done"
        posted.any { it.path == "/installedapp/update/json" && it.body.containsKey("settings[origLabel]") }
        result.error?.contains("failed during the closing Done")
        result.note?.contains("press Done")
        result.note?.contains('hub_set_rule(operation:"form", ruleId:361, args:{steps:[{kind:"open"},{kind:"submit",expectPage:"<returned page>",activate:"_action_update|Done|"}]}, confirm:true)')
        !posted.any { it.path == "/installedapp/btn" }
        !result.note?.contains("button=")
    }

    def "a non-RM restore whose closing Done fails points at the Done control of a form"() {
        given: "a Basic Rule replays in place, then its Done POST throws"
        enableWrite()
        def snapshot = [schemaVersion: 1, ruleId: 362, appType: "app", appTypeName: "Basic Rule-1.0", reason: "pre-test", timestamp: 1000, appLabel: "br",
            configJson: [app: [id: 362, label: "br", appType: [name: "Basic Rule-1.0", namespace: "hubitat"]],
                         configPage: [sections: [[title: "", input: [[name: "comments", type: "text"]]]]], settings: [comments: "x"]],
            statusJson: [:]]
        hubGet.register('/installedapp/configure/json/362') { params ->
            JsonOutput.toJson([app: [id: 362, label: "br", appType: [name: "Basic Rule-1.0", namespace: "hubitat"]],
                configPage: [name: "mainPage", sections: [[title: "", input: [[name: "comments", type: "text"]]]]], settings: [:], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/362') { params -> statusJson(362) }
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmClearSettingsNotInBackup = { Integer id, Map saved, Collection keep = [] -> [] }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> throw new RuntimeException("status code: 500") }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}'] }

        when:
        def result = script._rmRestoreFromBackup([fileName: "f.json"], snapshot, true)

        then:
        result.failedStep == "the closing Done"
        result.note.contains('activate:"_action_update|Done|"')
        result.note.contains('hub_set_native_app(operation:"form", appId:362')
        !result.note.contains("button=")
    }

    def "a restore replays value-bearing inputs only -- RM's button rows are never re-posted"() {
        given: "a snapshot whose settings carry RM's row buttons alongside real inputs"
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1, ruleId: 362, reason: "pre-test", timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z", appLabel: "btn-skip",
            configJson: [
                app: [id: 362, label: "btn-skip"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"], [name: "tstate3", type: "decimal"]]]]],
                settings: [origLabel: "btn-skip", tstate3: "72.5", "3": "", cut1: "", trashAll: ""]
            ],
            statusJson: [appSettings: [
                [name: "3", type: "button", multiple: false, value: ""],
                [name: "cut1", type: "button", multiple: false, value: ""],
                [name: "trashAll", type: "button", multiple: false, value: ""]
            ]]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_362_w": [type: "rm-rule", id: 362, ruleId: 362,
                              fileName: "mcp-rm-backup-362-w.json", reason: "pre-test",
                              appLabel: "btn-skip", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/362') { params ->
            ruleConfigJson(362, "btn-skip", [[name: "origLabel", type: "text"], [name: "tstate3", type: "decimal"]])
        }
        hubGet.register('/installedapp/statusJson/362') { params -> statusJson(362) }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posted << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_362_w", confirm: true])

        then: "the real inputs are replayed and every button row is skipped and reported"
        result.success == true
        def replay = posted.find { it.path == "/installedapp/update/json" }?.body
        replay != null
        replay.containsKey("settings[origLabel]")
        replay.containsKey("settings[tstate3]")
        !replay.containsKey("settings[3]")
        !replay.containsKey("settings[cut1]")
        !replay.containsKey("settings[trashAll]")
        result.settingsSkipped*.key == ["3", "cut1", "trashAll"]
        result.settingsSkipped.every { it.reason }
    }

    def "a restore replays a device picker as its ids, not as the snapshot's id-to-label map"() {
        given: "a snapshot whose switch picker is the {id: label} map configure/json renders"
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1, ruleId: 363, reason: "pre-test", timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z", appLabel: "picker",
            configJson: [
                app: [id: 363, label: "picker"],
                configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]],
                settings: [origLabel: "picker", "onOffSwitch.2": ["9": "MSHeatMode"], "tDev3": ["54": "T&H Sensor"],
                           "rDev_1": ["9": "MSHeatMode"], "notAPicker": ["k": "v"]]
            ],
            statusJson: [appSettings: [
                [name: "onOffSwitch.2", type: "capability.switch", multiple: true, value: null, deviceIdsForDeviceList: [9]],
                [name: "tDev3", type: "capability.temperatureMeasurement", multiple: true, value: null, deviceIdsForDeviceList: [54, 55]],
                [name: "rDev_1", type: "capability.switch", multiple: true, value: null, deviceIdsForDeviceList: []],
                [name: "notAPicker", type: "text", multiple: false, value: null]
            ]]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_363_w": [type: "rm-rule", id: 363, ruleId: 363,
                              fileName: "mcp-rm-backup-363-w.json", reason: "pre-test",
                              appLabel: "picker", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/363') { params ->
            ruleConfigJson(363, "picker", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/363') { params ->
            statusJson(363, [
                [name: "onOffSwitch.2", type: "capability.switch", multiple: true, value: null, deviceIdsForDeviceList: [9]],
                [name: "tDev3", type: "capability.temperatureMeasurement", multiple: true, value: null, deviceIdsForDeviceList: [54, 55]]
            ])
        }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posted << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_363_w", confirm: true])

        then: "the pickers post as id lists (statusJson's live ids win over the map's keys)"
        result.success == true
        def replay = posted.find { it.path == "/installedapp/update/json" }?.body
        replay["settings[onOffSwitch.2]"] == "9"
        replay["settings[tDev3]"] == "54,55"
        replay["onOffSwitch.2.multiple"] == "true"
        !replay.values().any { it?.toString()?.contains("MSHeatMode") }

        and: "an EMPTY live id list is not authoritative -- the map's keys are used, so the picker is not wiped"
        replay["settings[rDev_1]"] == "9"

        and: "a Map that is not a device picker is skipped with a reason, never rewritten as its keys"
        !replay.containsKey("settings[notAPicker]")
        result.settingsSkipped.find { it.key == "notAPicker" }?.reason?.contains("device-picker schema")
    }

    def "a restore replays a driver-specific device.* picker as ids, from its map or its list text"() {
        // Issue 489: only capability.* counted as a device picker, so a device.<Driver> selection was
        // skipped as a non-picker map (or posted as "[728]" and 500ed) and lost on restore.
        given:
        enableWrite()
        // The replay finishes with the rule page's Done; its own wire format has dedicated tests.
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }
        def snapshot = [
            schemaVersion: 1, ruleId: 364, reason: "pre-test", timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z", appLabel: "diag",
            configJson: [
                app: [id: 364, label: "diag"],
                configPage: [sections: [[title: "", input: [[name: "probeDevices", type: "device.VirtualSwitch", multiple: true],
                                                            [name: "seeded", type: "device.VirtualSwitch", multiple: true]]]]],
                settings: [probeDevices: ["555": "BAT-Sw-A"], seeded: "[728, 730]"]
            ],
            statusJson: [appSettings: [
                [name: "probeDevices", type: "device.VirtualSwitch", multiple: true, value: null, deviceIdsForDeviceList: []],
                [name: "seeded", type: "device.VirtualSwitch", multiple: true, value: "[728, 730]", deviceIdsForDeviceList: []]
            ]]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_364_w": [type: "rm-rule", id: 364, ruleId: 364,
                              fileName: "mcp-rm-backup-364-w.json", reason: "pre-test",
                              appLabel: "diag", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/364') { params -> ruleConfigJson(364, "diag", []) }
        hubGet.register('/installedapp/statusJson/364') { params -> statusJson(364, []) }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posted << [path: path, body: body]
            [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_364_w", confirm: true])

        then:
        result.success == true
        !result.settingsSkipped?.any { it.key in ["probeDevices", "seeded"] }
        def replay = posted.find { it.path == "/installedapp/update/json" }?.body
        replay["settings[probeDevices]"] == "555"
        replay["settings[seeded]"] == "728,730"
        replay["deviceList"] in ["probeDevices", "seeded"]
    }

    def "a restore into a DISABLED rule is refused before any write, like an edit"() {
        given:
        enableWrite()
        def snapshot = [
            schemaVersion: 1, ruleId: 364, reason: "pre-test", timestamp: 1000,
            timestampIso: "2026-01-01T00:00:00Z", appLabel: "parked",
            configJson: [app: [id: 364, label: "parked"], configPage: [sections: [[title: "", input: [[name: "origLabel", type: "text"]]]]], settings: [origLabel: "parked"]],
            statusJson: [:]
        ]
        def snapshotBytes = JsonOutput.toJson(snapshot).getBytes("UTF-8")
        backupIndex = [
            "rm-rule_364_w": [type: "rm-rule", id: 364, ruleId: 364, fileName: "mcp-rm-backup-364-w.json",
                              reason: "pre-test", appLabel: "parked", timestamp: 1000, sourceLength: snapshotBytes.length]
        ]
        script.metaClass.downloadHubFile = { String fn -> snapshotBytes }
        hubGet.register('/installedapp/configure/json/364') { params -> ruleConfigJson(364, "parked", [[name: "origLabel", type: "text"]]) }
        hubGet.register('/installedapp/statusJson/364') { params -> statusJson(364) }
        hubGet.register('/installedapp/json/364') { params -> JsonOutput.toJson([id: 364, name: "Rule-5.1", type: "Rule-5.1", disabled: true]) }
        def posted = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> posted << path; [status: 200, location: null, data: ''] }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }

        when:
        def result = script.toolRestoreItemBackup([backupKey: "rm-rule_364_w", confirm: true])

        then: "refused naming the disabled app, and nothing was posted"
        result.success == false
        result.error.toUpperCase().contains("DISABLED")
        result.note.contains('hub_get_rule')
        posted.isEmpty()
    }

    def "a rule restore whose backup file is gone says where to look for another"() {
        given:
        enableWrite()
        backupIndex = ['rm-rule_364_w': [type: 'rm-rule', id: 364, ruleId: 364, fileName: 'mcp-rm-backup-364-w.json', timestamp: 1000, sourceLength: 9]]
        script.metaClass.downloadHubFile = { String fn -> null }

        when:
        def result = script.toolRestoreItemBackup([backupKey: 'rm-rule_364_w', confirm: true])

        then:
        result.success == false
        result.note.startsWith('Nothing was restored.')
        result.note.contains('hub_list_backups') && result.note.contains('hub_list_files')
    }

    @spock.lang.Unroll
    def "native input schema preserves data key #inputName and serializes false zero and null"() {
        given:
        def schema = script._rmCollectInputSchema([sections: [[input: [
            [name: inputName, type: 'bool', multiple: false, required: true]
        ]]]])

        expect:
        schema.get(inputName) == [name: inputName, type: 'bool', multiple: false, required: true,
                                  title: null, range: null, pattern: null, disabled: false, defaultValue: null]
        script._rmBuildSettingsBody(100, [(inputName): false], schema).get("settings[${inputName}]".toString()) == 'false'
        script._rmBuildSettingsBody(100, [(inputName): 0], schema).get("settings[${inputName}]".toString()) == '0'
        script._rmBuildSettingsBody(100, [(inputName): null], schema).get("settings[${inputName}]".toString()) == ''
        script._rmBuildSettingsBody(100, [(inputName): false], schema).get("${inputName}.multiple".toString()) == 'false'

        where:
        inputName << ['fields', 'class', 'metaClass', 'Fields', 'getClass']
    }

    def "_rmUpdateAppSettings throws when the hub rejects the settings write (status >= 400) rather than reporting success (issue #105 PR2a #4)"() {
        given: 'a rule whose settings POST the hub will reject with a 4xx (e.g. a stale version token)'
        enableWrite()
        hubGet.register('/installedapp/configure/json/100') { params ->
            ruleConfigJson(100, "r", [[name: "origLabel", type: "text"]])
        }
        hubGet.register('/installedapp/statusJson/100') { params -> statusJson(100) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        // hubInternalPostForm returns a status Map and does NOT throw on 4xx (its real contract --
        // _rmClickAppButton already guards resp.status >= 400 and throws).
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 409, location: null, data: 'stale version token']
        }

        when: 'the central settings writer posts and the hub rejects it'
        script._rmUpdateAppSettings(100, [origLabel: "newlabel"], null)

        then: 'the rejection surfaces as a thrown error -- a rejected write must never be reported as success'
        def ex = thrown(IllegalStateException)
        ex.message.contains("409")
        ex.message.contains("100")
    }

    def "STPage cond/oper picker writes always emit their enum type sidecar, so a lagged cached echo can't no-op them (multi-condition + sub-expression RE regression)"() {
        // Regression gate for the multi-condition / sub-expression Required Expression failures
        // (live-root-caused 2026-06-21 via the native RM wizard + claude-in-chrome). The request-
        // scoped page cache consumes each write's inline POST echo with NO verify-GET -- that is the
        // round-trip win that keeps a multi-condition build under the relay budget. But a
        // submitOnChange echo for the `cond`/`oper` pickers LAGS one render behind: a gap-operator
        // (and the close-sub-expression operator) echoes a page that OMITS the very field the NEXT
        // picker write needs. Reading that cached schema, _rmBuildSettingsBody would find no
        // `cond`/`oper` entry and DROP the `<key>.type=enum` sidecar, which RM silently no-ops -- the
        // walker then throws "rCapab_<N> not in STPage schema after cond=a". The fix emits the
        // picker's KNOWN enum type explicitly, so the write lands against the hub's real page
        // regardless of the cached schema -- no invalidation, no extra re-fetch (the alternative,
        // re-fetching the settled page after every operator, is exactly the round-trip cost this PR
        // exists to remove). This stub primes the cache with a lagged oper echo that omits `cond`.
        given:
        // The page the oper write caches LACKS `cond` (its echo lags -- still the oper page).
        def operPage = [[name: "oper", type: "enum", options: ["": "Click to set", "AND": "AND"]], [name: "doneST", type: "button"]]
        int getCount = 0
        hubGet.register('/installedapp/configure/json/100/STPage') { params ->
            getCount++
            ruleConfigJson(100, "r", operPage)
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            // Lagged echo: still the oper page (omits `cond`) -- this is what the cache stores.
            [status: 200, location: null, data: ruleConfigJson(100, "r", operPage)]
        }

        when: "an oper write caches its lagged echo, then a cond=a write builds its body from that cache"
        def cache = [:]
        script._rmWriteSubPageField(100, "STPage", "mainPage", "name", 0, [unUsed: null], "oper", "AND", cache)
        int getsAfterOper = getCount
        script._rmWriteSubPageField(100, "STPage", "mainPage", "name", 0, [unUsed: null], "cond", "a", cache)

        then: "the cond=a body carries cond.type=enum despite the cached schema lacking `cond` (forced, not schema-derived)"
        def condWrite = posts.reverse().find { it.body["settings[cond]"] == "a" }
        condWrite != null
        condWrite.body["cond.type"] == "enum"
        condWrite.body["cond.multiple"] == "false"

        and: "the oper write likewise forces its enum type"
        def operWrite = posts.find { it.body["settings[oper]"] == "AND" }
        operWrite.body["oper.type"] == "enum"

        and: "no extra re-fetch: the cond=a write read the cached page (no STPage GET beyond the oper write's own)"
        getCount == getsAfterOper
    }

    def "cached cond=a echo: the rCapab discovery read HITs the request cache, no extra STPage GET"() {
        // TEST E (fuller walker variant). Guards lib ~10105: after the walker writes cond=a via
        // _rmWriteSubPageField (plain-params path), the POST's inline page echo -- which carries the
        // freshly-allocated rCapab_<N> slot -- is stored in the request cache via _rmCacheStore. The
        // very next _rmFetchConfigJson(appId, "STPage", rmCache) that discovers the condition slot
        // index (cIdx) MUST resolve off that cached echo, issuing NO additional live STPage GET. This
        // is the round-trip win the PR depends on; a regression that invalidated the cond=a echo would
        // re-fetch here and re-introduce a round-trip per condition.
        //
        // This is the FULLER walker variant requested: it drives the real cond=a write primitive
        // (_rmWriteSubPageField, exactly as the STPage walker's writeST closure does) plus the real
        // discovery read (_rmFetchConfigJson), so the cache contract is exercised end-to-end through
        // production code rather than asserted directly on _rmCacheStore.
        given:
        enableWrite()
        int getCount = 0
        // The live STPage GET (cache MISS path). If the discovery read ever issues a live GET, this
        // increments -- the negative assertion below catches it. rCapab_7 to prove cIdx parses off the echo.
        hubGet.register('/installedapp/configure/json/100/STPage') { params ->
            getCount++
            ruleConfigJson(100, "r", [
                [name: "cond", type: "enum", options: ["a": "New condition", "b": "( sub-expression"]],
                [name: "rCapab_7", type: "enum", options: ["Switch", "Contact", "Motion"]],
                [name: "doneST", type: "button"]
            ])
        }
        // The cond=a write's inline POST echo: the SETTLED new-condition page carrying the allocated
        // rCapab_7 slot. _rmWriteSubPageField stores this in the cache via _rmCacheStore, so the
        // discovery read that follows is a HIT. (Same echo-construction idiom as the ~1573 sidecar test.)
        def condAEchoPage = [
            [name: "cond", type: "enum", options: ["a": "New condition", "b": "( sub-expression"]],
            [name: "rCapab_7", type: "enum", options: ["Switch", "Contact", "Motion"]],
            [name: "rDev_7", type: "capability.sensor", multiple: true],
            [name: "doneST", type: "button"]
        ]
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]
            // Inline page echo = the post-write re-rendered STPage carrying rCapab_7.
            [status: 200, location: null, data: ruleConfigJson(100, "r", condAEchoPage)]
        }

        when: "the walker writes cond=a (plain-params STPage write, exactly as writeST does), then discovers cIdx"
        def rmCache = [:]
        // _rmWriteSubPageField with all-null hrefParams takes the plain-GET path and consumes the
        // inline echo into the cache -- this is the production cond=a write primitive.
        script._rmWriteSubPageField(100, "STPage", "mainPage", "name", 0, [unUsed: null], "cond", "a", rmCache)
        int getsAfterCondWrite = getCount
        // The discovery read (lib ~10105): resolves the rCapab_<N> slot off the cached cond=a echo.
        def navResp = script._rmFetchConfigJson(100, "STPage", rmCache)
        def stInputs = (navResp?.configPage?.sections ?: []).collectMany { it?.input ?: [] }
        def rCapabInput = stInputs.find { it?.name?.toString()?.startsWith("rCapab_") }
        def m = rCapabInput?.name?.toString() =~ /rCapab_(\d+)/
        def cIdx = m ? ((m[0] as List)[1] as Integer) : null

        then: "the discovery read did NOT issue an additional STPage GET (it HIT the cached cond=a echo)"
        getCount == getsAfterCondWrite

        and: "the cond=a write itself emitted its enum-type sidecar (forced, regardless of cached schema)"
        def condWrite = posts.find { it.body["settings[cond]"] == "a" }
        condWrite != null
        condWrite.body["cond.type"] == "enum"

        and: "the slot index resolved correctly off the cached echo (rCapab_7 -> cIdx 7)"
        cIdx == 7
    }

    def "_rmSendActionErrorNote says a load-limiter refusal changed nothing and a reset then a retry clears it"() {
        expect: "a limiter refusal is not blamed on the ids, and names the reset"
        def limited = script._rmSendActionErrorNote([100], "App 100 generates excessive hub load")
        limited.contains("load limiter refused the dispatch, so nothing was changed")
        limited.contains("hub_delete_logs(mode='appRuntimeStats', confirm=true)")
        !limited.contains("Verify the ruleId")

        and: "the refusal ran nothing, so a LIST dispatch carries no partial-dispatch warning"
        def multi = script._rmSendActionErrorNote([100, 101], "App 100 generates excessive hub load")
        multi == limited

        and: "a LIST dispatch that failed otherwise may have set part of the set"
        def partial = script._rmSendActionErrorNote([100, 101], "timeout")
        partial.contains("100, 101")
        partial.contains("part of the set may already have been set")

        and: "any other failure points at the id and Rule Machine"
        def plain = script._rmSendActionErrorNote([100], "some other error")
        plain.contains("Verify the ruleId")
        !plain.contains("load limiter")
    }

    private List ifStructureSettings(List<Map> rows) {
        // rows = [[idx: N, actType: "condActs", actSubType: "getIfThen"], ...]
        // A row that OMITS a key emits no setting for it — that is the UI-built
        // shape, where RM 5.1 persists actSubType alone on ELSE / ELSE-IF /
        // END-IF rows. An explicit "" emits the key with an empty value.
        def out = []
        rows.each { r ->
            if (r.containsKey("actType")) out << [name: "actType.${r.idx}".toString(), value: r.actType]
            if (r.containsKey("actSubType")) out << [name: "actSubType.${r.idx}".toString(), value: r.actSubType]
        }
        out
    }

    private void deletePreflight(List<Map> rows, List<Integer> ordered, List clicks) {
        def removedIdx = null
        hubGet.register('/app/ruleBuilderJson/100') { params ->
            JsonOutput.toJson([broken: false, actionList: ordered.collect { it.toString() }])
        }
        hubGet.register('/installedapp/statusJson/100') { params ->
            statusJson(100, ifStructureSettings(rows.findAll { it.idx != removedIdx }))
        }
        script.metaClass._rmClickAppButton = { Integer appId, String btn, String attr = null, String page = null, Map cache = null ->
            clicks << btn; removedIdx = btn as Integer; [status: 200]
        }
    }

    def "removing a Stop Repeating leaf inside a Repeat block is allowed"() {
        given:
        def clicks = []
        deletePreflight([
            [idx: 1, actType: "repeatActs", actSubType: "getRepeat"],
            [idx: 2, actType: "repeatActs", actSubType: "getStopRepeat"],
            [idx: 3,                        actSubType: "getEndRepeat"]
        ], [1, 2, 3], clicks)

        when:
        def out = script._rmDeleteAction(100, 2)

        then:
        out.success == true
        out.removedIndex == 2
        clicks == ["2"]
    }

    private FakeAppCopies fakeCopies() {
        enableWrite()
        new FakeAppCopies(script, hubGet)
    }

    def "hub_clone_native_app and hub_import_native_app require confirm=true"() {
        given: enableWrite()

        when: tool == 'clone' ? script.toolCloneNativeApp(args) : script.toolImportNativeApp(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("SAFETY CHECK FAILED")

        where:
        tool     | args
        'clone'  | [appId: 100]
        'import' | [jsonContent: '{"appReplacements":{"100":{}}}']
    }

    @spock.lang.Unroll
    def "clone, import and export refuse a bad argument before asking the hub for a copy: #problem"() {
        given:
        def hub = fakeCopies()
        script.metaClass.downloadHubFile = { String name -> throw new java.nio.file.NoSuchFileException(name) }

        when:
        script."tool${tool}NativeApp"(args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        hub.handles.isEmpty()

        where:
        problem                     | tool     | args                                                  || message
        'clone without an app'      | 'Clone'  | [confirm: true]                                       || 'appId is required'
        'clone of an unknown app'   | 'Clone'  | [appId: 999, confirm: true]                           || 'App 999 not found'
        'a name with markup'        | 'Clone'  | [appId: 100, newName: 'Study <b>X</b>', confirm: true] || "'Study X'"
        'a name of only markup'     | 'Import' | [jsonContent: FakeAppCopies.exportOf(100, 'X'), newName: '<b></b>', confirm: true] || 'cannot hold HTML markup'
        'import without an export'  | 'Import' | [confirm: true]                                       || 'jsonContent or fromFile'
        'import of a missing file'  | 'Import' | [fromFile: 'gone.json', confirm: true]                || "Cannot read fromFile 'gone.json': File Manager has no file of that name"
        'import from two sources'   | 'Import' | [jsonContent: FakeAppCopies.exportOf(100, 'X'), fromFile: 'gone.json', confirm: true] || 'not both'
        'import of non-JSON'        | 'Import' | [jsonContent: 'not-json', confirm: true]              || 'not valid JSON'
        'import of other JSON'      | 'Import' | [jsonContent: '{"foo":"bar"}', confirm: true]         || 'appReplacements'
        'import with no app id'     | 'Import' | [jsonContent: '{"appReplacements":{"x":{}}}', confirm: true] || "exported app's id"
        'import of a hidden token'  | 'Import' | [jsonContent: FakeAppCopies.exportOf(100, 'x?access_token=***redacted (access token)***'), confirm: true] || 'jsonContent contains a redaction marker'
        'import of a hidden secret' | 'Import' | [jsonContent: FakeAppCopies.exportOf(100, '***redacted (password)***'), confirm: true] || 'saveAs'
        'export without an app'     | 'Export' | [:]                                                   || 'appId is required'
        'export of an unknown app'  | 'Export' | [appId: 999]                                          || 'App 999 not found'
        'export to a subfolder'     | 'Export' | [appId: 100, saveAs: 'a/b.json']                      || 'subfolder'
        'export to a bad file name' | 'Export' | [appId: 100, saveAs: 'my file.json']                  || 'Invalid file name'
    }

    def "hub_clone_native_app imports the hub's own export of the app once"() {
        given:
        def hub = fakeCopies()

        when:
        def result = script.toolCloneNativeApp([appId: 100, confirm: true])

        then:
        result == [success: true, newAppId: 4250, sourceAppId: 100, note: result.note]
        result.note.contains('Cloned app 100 as new app 4250')
        hub.exports == [[100L]]
        hub.imports.size() == 1
        hub.imports[0].appReplacements['100'].appLabel == 'Source Rule'
    }

    def "hub_import_native_app gives the hub each value as the app held it (from a file: #fromFile)"() {
        given:
        def hub = fakeCopies()
        // An export file holds every backslash twice, and the value here is JSON inside JSON.
        String json = '{"appReplacements":{"42":{"appLabel":"Source Rule","appTypeName":"Rule-5.1","parentAppTypeName":"Rule Machine"}},"appData":{"42":{"appSettings":[{"name":"logging","value":"[\\"Events\\"]"}]}}}'
        script.metaClass.downloadHubFile = { String name -> name == 'x.json' ? json.getBytes('UTF-8') : null }

        when:
        def result = script.toolImportNativeApp((fromFile ? [fromFile: 'x.json'] : [jsonContent: json]) + [confirm: true])

        then:
        result.success == true
        result.newAppId == 4250
        result.originalSourceId == 42
        result.originalLabel == 'Source Rule'
        result.contentLength == json.length()
        hub.exports.isEmpty()
        hub.imports.size() == 1
        hub.imported(42) == [logging: '["Events"]']

        where:
        fromFile << [false, true]
    }

    @spock.lang.Unroll
    def "#tool names the copy #kept: newName #newName"() {
        given: "Rule Machine takes its label from origLabel, a Group or Scene from name"
        def hub = fakeCopies()
        hub.apps[100].putAll([name: label, settings: [origLabel: 'Src', name: 'Src', comments: 'Src']])
        String file = hub.exportJson([100])

        when:
        def result = tool == 'clone' ? script.toolCloneNativeApp([appId: 100, newName: newName, confirm: true]) :
            script.toolImportNativeApp([jsonContent: file, newName: newName, confirm: true])

        then:
        result.success == true
        !result.partial
        result.note.contains("renamed to '${newName}'") == (newName != null)
        hub.imports[0].appReplacements['100'].appLabel == kept
        hub.imported(100) == [origLabel: newName ? kept : 'Src', name: newName ? kept : 'Src', comments: 'Src']

        where: "a '<' is stored as the hub's own editor stores it, and shown back as typed"
        [tool, [newName, label, kept]] << [['clone', 'import'], [
            ["My Renamed", "Src" + FakeAppCopies.PAUSED, "My Renamed"],
            ["a <3 b", "Src", "a &lt;3 b"],
            [null, "Src" + FakeAppCopies.PAUSED, "Src" + FakeAppCopies.PAUSED]]].combinations()
    }

    @spock.lang.Unroll
    def "#tool gives the hub the plain name of an app that keeps it in its state (#scenario)"() {
        given: "the hub shows a Simple Automation Rule's name from appName, which the import fills from the label"
        def hub = fakeCopies()
        hub.apps[100].putAll([name: label, state: state])
        hub.apps[101] = [name: label, type: 'C', parentId: 100, state: state]
        hub.copyFamily(script, hubGet)
        String file = hub.exportJson([100, 101])

        when:
        def result = tool == 'clone' ? script.toolCloneNativeApp([appId: 100, confirm: true]) : script.toolImportNativeApp([jsonContent: file, confirm: true])

        then:
        result.success == true
        hub.imports[0].appReplacements['100'].appLabel == name
        hub.imports[0].appReplacements['101'].appLabel == name

        where:
        [tool, [scenario, label, state, name]] << [['clone', 'import'], [
            ['paused', 'Lamp on Motion' + FakeAppCopies.PAUSED, [appName: 'Lamp on Motion'], 'Lamp on Motion'],
            ['not paused', 'Lamp on Motion', [appName: 'Lamp on Motion'], 'Lamp on Motion'],
            ['another name in its state', 'Lamp' + FakeAppCopies.PAUSED, [appName: 'Old'], 'Lamp' + FakeAppCopies.PAUSED],
            ['no name in its state', 'Lamp' + FakeAppCopies.PAUSED, [:], 'Lamp' + FakeAppCopies.PAUSED]]].combinations()
    }

    // Button Controller 100 with a disabled rule 101 and a rule 102 that stops it; twins: 102 has the settings of 101, and 103 stops 101.
    private FakeAppCopies controllerHub(Map opts = [:]) {
        def hub = fakeCopies()
        hub.apps[100].disabled = opts.off
        hub.apps.putAll([101: [name: 'one', type: 'Button Rule-5.1', parentId: 100, disabled: !opts.enabled, settings: [button: '1'], state: [stopped: opts.stopped == true]]])
        if (opts.twins) hub.apps[102] = [name: 'two', type: 'Button Rule-5.1', parentId: 100, settings: [button: '1']]
        hub.apps[opts.twins ? 103 : 102] = [name: opts.twins ? 'three' : 'two', type: 'Button Rule-5.1', parentId: 100,
            settings: [button: '2', 'actType.1': [type: 'enum', value: 'rulesActs'], 'stopAct.1': [type: 'enum', value: '["101"]', multiple: true]]]
        hub
    }

    @spock.lang.Unroll
    def "a clone names its child apps, points their actions at the copies and keeps a disabled one disabled (#scenario)"() {
        given:
        def hub = controllerHub(opts)
        def updates = []
        hub.copyFamily(script, hubGet, updates)
        if (opts.stuck) script.metaClass.toolSetAppDisabled = { Map a -> [success: false, error: 'still enabled'] }
        if (opts.refuses) script.metaClass._nrHandle = { Long id -> [updateSetting: { String n, Map v -> throw new IllegalStateException('write failed') }] }
        if (opts.unread) hubGet.register('/installedapp/statusJson/4252') { throw new IllegalStateException('Read timed out') }

        when:
        def result = script.toolCloneNativeApp([appId: 100, confirm: true] + (opts.staged ? [stageDisabled: true] : [:]))

        then:
        result.newAppId == 4250
        result.childAppIds == (opts.twins ? [4251, 4252, 4253] : [4251, 4252])
        updates == (lost || opts.refuses ? [] : [[4252, 'stopAct.1', ['4251']]])
        hub.disabled == disabled
        result.success == !(opts.stuck || lost && !opts.staged)
        (result.partial == true) == (opts.stuck || lost || opts.refuses ? true : false)
        result.success ? result.error == null : result.error.contains('The copy was made: do not repeat this call.')
        !opts.stuck || result.error.contains('App(s) 4251 are copies of disabled apps and could not be disabled, so they may be running (still enabled)')
        said.every { result.note.contains(it) }

        where:
        scenario                 | opts            | disabled           || said
        'plain'                  | [:]             | [4251]             || ['now name its copy, in app(s) 4252 (stopAct.1).', 'App(s) 4251 are copies of disabled apps, so they were disabled right after']
        'staged'                 | [staged: true]  | [4250, 4251, 4252] || ['now name its copy, in app(s) 4252 (stopAct.1).', 'App(s) 4251 are copies of disabled apps: leave those disabled']
        'source disabled too'    | [off: true]     | [4251, 4250]       || ['App(s) 4251, 4250 are copies of disabled apps']
        'the disabled one stopped' | [stopped: true] | [4251]           || ['Child rule(s) 4251 are copies of stopped rules, and run once enabled']
        'an enabled one stopped' | [stopped: true, enabled: true] | [] || ['Child rule(s) 4251 are copies of stopped rules, and are running now']
        'an enabled one stopped, staged' | [stopped: true, enabled: true, staged: true] | [4250, 4251, 4252] || ['Child rule(s) 4251 are copies of stopped rules, and run once enabled']
        'disable fails'          | [stuck: true]   | []                 || ['now name its copy, in app(s) 4252']
        'the write fails'        | [refuses: true] | [4251]             || ['may still name it instead of its copy, in app(s) 4252 (stopAct.1: write failed)']
        'disabled and stopped, disable fails' | [stopped: true, stuck: true] | [] || ['Child rule(s) 4251 are copies of stopped rules, and are running now']
        'rules with equal settings' | [twins: true] | []                || ["could not be told apart, and these were disabled or stopped in the source: 'one'", 'Their copies are enabled', "in app(s) the copies of 'three': pick"]
        'equal settings, staged' | [twins: true, staged: true] | [4250, 4251, 4252, 4253] || ['Their copies are disabled like the rest']
        'a child is not readable' | [unread: true] | []                || ["could not be told apart (reading them failed: Read timed out), and these were disabled or stopped in the source: 'one'"]
        lost = opts.twins || opts.unread
    }

    def "a clone whose answer was lost before the hub listed its child apps says the disabled one was not disabled"() {
        given:
        def hub = controllerHub()
        hub.creates = [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]]
        hub.afterImport = { throw new IllegalStateException('Read timed out') }

        when:
        def result = script.toolCloneNativeApp([appId: 100, confirm: true])

        then:
        !result.success && result.partial == true
        result.newAppId == 4250 && !result.containsKey('childAppIds')
        result.error.contains('Read timed out. The copy of a disabled child app is enabled and may be running')
        result.note.contains("these were disabled or stopped in the source: 'one'")
    }

    def "a clone that runs out of time before every copy of a disabled app is disabled names the rest"() {
        given:
        def hub = controllerHub(off: true)
        hub.copyFamily(script, hubGet)
        settingsMap.lanBudgetMs = 6000

        when:
        def result = script.toolCloneNativeApp([appId: 100, confirm: true, __reqT0: 1L])

        then:
        !result.success && result.partial == true
        hub.disabled == [4251]
        result.error.contains('App(s) 4250 are copies of disabled apps and could not be disabled, so they may be running (the time for this call ran out before app(s) 4250)')
    }

    @spock.lang.Unroll
    def "an import names its child apps, points their actions at the copies and says the file holds no disabled flag (staged=#staged)"() {
        given:
        def hub = controllerHub(stopped: true)
        def updates = []
        hub.copyFamily(script, hubGet, updates)

        when:
        def result = script.toolImportNativeApp([jsonContent: hub.exportJson([100, 101, 102]), confirm: true] + (staged ? [stageDisabled: true] : [:]))

        then:
        result.success == true && !result.partial
        result.childAppIds == [4251, 4252]
        updates == [[4252, 'stopAct.1', ['4251']]]
        hub.disabled == (staged ? [4250, 4251, 4252] : [])
        result.note.contains(staged ? 'The file does not say which apps were disabled.' : 'The file does not say which apps were disabled, so every new app is enabled.')
        result.note.contains("Child rule(s) 4251 are copies of stopped rules, and ${staged ? 'run once enabled' : 'are running now'}")

        where:
        staged << [false, true]
    }

    def "the import of a restore leaves the child apps to the restore"() {
        given:
        def hub = controllerHub()
        def updates = []
        hub.copyFamily(script, hubGet, updates)

        when:
        def result = script.toolImportNativeApp([jsonContent: hub.exportJson([100, 101, 102]), confirm: true, __restoring: true])

        then:
        result.success == true && result.childAppIds == [4251, 4252]
        updates == []
        !result.note.contains('The file does not say')
    }

    @spock.lang.Unroll
    def "a clone of a rule that acts on itself acts on the copy, or says it does not (refused=#refused)"() {
        given:
        def hub = fakeCopies()
        def updates = []
        hub.apps[100].settings = ['actType.1': [type: 'enum', value: 'rulesActs'], 'pauseRule.1': [type: 'enum', value: '["100","55"]', multiple: true]]
        hub.copyFamily(script, hubGet, updates)
        if (refused) script.metaClass._nrHandle = { Long id -> [updateSetting: { String n, Map v -> throw new IllegalStateException('write failed') }] }

        when:
        def result = script.toolCloneNativeApp([appId: 100, confirm: true])

        then:
        result.success == true
        (result.partial == true) == refused
        !result.containsKey('childAppIds')
        updates == (refused ? [] : [[4250, 'pauseRule.1', ['4250', '55']]])
        result.note.contains(refused ? 'may still name it instead of its copy, in app(s) 4250 (pauseRule.1: write failed)' : 'now name its copy, in app(s) 4250 (pauseRule.1).')

        where:
        refused << [false, true]
    }

    def "a clone takes the app with every app below it, parents first"() {
        given:
        def hub = fakeCopies()
        hub.apps.putAll([101: [name: 'child', type: 'C', parentId: 100], 102: [name: 'grandchild', type: 'G', parentId: 101], 103: [name: 'other', type: 'Rule-5.1', parentId: 21]])

        when:
        script.toolCloneNativeApp([appId: 100, confirm: true])

        then:
        hub.exports == [[100L, 101L, 102L]]
    }

    def "an import of an app with children takes the app itself as the source, not a child"() {
        given:
        def hub = fakeCopies()
        hub.creates = [4250: [name: 'BC', type: 'Button Controller-5.1', parentId: 21], 4251: [name: 'BR', type: 'Button Rule-5.1', parentId: 4250]]
        String json = JsonOutput.toJson([appReplacements: [
            "43": [appLabel: 'BR', appTypeName: 'Button Rule-5.1', parentAppInstalledAppId: '42', parentAppTypeName: 'Button Controller-5.1'],
            "42": [appLabel: 'BC', appTypeName: 'Button Controller-5.1', parentAppInstalledAppId: '9', parentAppTypeName: 'Button Controllers']]])

        when:
        def result = script.toolImportNativeApp([jsonContent: json, stageDisabled: true, confirm: true])

        then:
        result.success == true
        result.originalSourceId == 42
        result.newAppId == 4250
        result.stagedDisabled == [4250, 4251]
    }

    @spock.lang.Unroll
    def "an import of a file that holds two separate apps is refused before the hub is asked, the second with parent #parent"() {
        given:
        def hub = fakeCopies()
        String json = JsonOutput.toJson([appReplacements: [
            "42": [appLabel: 'BC', appTypeName: 'Button Controller-5.1', parentAppInstalledAppId: '9', parentAppTypeName: 'Button Controllers'],
            "43": [appLabel: 'BR', appTypeName: 'Button Rule-5.1', parentAppInstalledAppId: '42', parentAppTypeName: 'Button Controller-5.1'],
            "44": [appLabel: 'R', appTypeName: 'Rule-5.1', parentAppInstalledAppId: parent, parentAppTypeName: 'Rule Machine']]])

        when:
        script.toolImportNativeApp([jsonContent: json, confirm: true])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('jsonContent holds 2 separate apps (42, 44)')
        hub.imports.isEmpty()

        where: "the hub does not find a parent whose id is a number, not text"
        parent << ['21', 42]
    }

    @spock.lang.Unroll
    def "stageDisabled #scenario"() {
        given: "a copy with a child and a grandchild"
        def hub = fakeCopies()
        hub.creates = [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21], 4251: [name: 'child', type: 'C', parentId: 4250], 4252: [name: 'grandchild', type: 'G', parentId: 4251]]
        if (overBudget) settingsMap.lanBudgetMs = 6000
        script.metaClass.toolSetAppDisabled = { Map a -> a.appId in refuses ? [success: false, error: 'still enabled'] : [success: true] }

        when:
        def result = script.toolCloneNativeApp([appId: 100, stageDisabled: true, confirm: true] + (overBudget ? [__reqT0: 1L] : [:]))

        then:
        result.newAppId == 4250
        result.success == ok
        result.stagedDisabled == staged
        (result.stageFailures ?: [])*.appId == refuses
        result.stageRemaining == remaining
        ok ? result.note.contains('Staged inactive') : result.error.contains('do NOT re-issue')

        and: "the hub's answer names the copy and every app below it, so the app list is read only before the copy"
        hub.treeReads == 1

        where:
        scenario                                               | refuses | overBudget || ok    | staged             | remaining
        'disables the copy and every descendant'               | []      | false      || true  | [4250, 4251, 4252] | null
        'names the descendant that did not disable'            | [4252]  | false      || false | [4250, 4251]       | null
        'hands back what the response budget left unattempted' | []      | true       || false | [4250]             | [4251, 4252]
    }

    def "hub_export_native_app returns the export and saves it on request"() {
        given:
        def hub = fakeCopies()
        String file = hub.exportJson([100])
        def uploaded = [:]
        script.metaClass.uploadHubFile = { String fn, byte[] bytes ->
            if (saveFails) throw new IOException('File Manager is full')
            uploaded[fn] = new String(bytes, 'UTF-8')
        }

        when:
        def result = script.toolExportNativeApp([appId: 100] + (saveAs ? [saveAs: saveAs] : [:]))

        then: "a failed save keeps the export in the response"
        result.success == !saveFails
        result.sourceAppId == 100
        result.sourceLabel == 'Source Rule'
        result.jsonContent == file
        result.contentLength == file.length()
        result.savedAs == (saveFails ? null : saveAs)
        uploaded == (saveAs && !saveFails ? [(saveAs): file] : [:])
        (result.partial == true) == saveFails
        !saveFails || result.error.contains('File Manager is full')

        where:
        saveAs   | saveFails
        null     | false
        'x.json' | false
        'x.json' | true
    }

    def "an export too large for a response comes back as its saved file, or as lost when the save fails"() {
        given:
        def hub = fakeCopies()
        hub.apps[100].name = 'x' * 100000
        String file = hub.exportJson([100])
        def uploaded = [:]
        def lost = null
        script.metaClass.uploadHubFile = { String fn, byte[] bytes ->
            if (lost) throw lost
            uploaded[fn] = new String(bytes, 'UTF-8')
        }

        when:
        def result = script.toolExportNativeApp([appId: 100, saveAs: 'x.json'])

        then:
        result.success == true
        result.savedAs == 'x.json'
        uploaded == ['x.json': file]
        !result.containsKey('jsonContent')
        result.contentLength == file.length()
        result.note.contains("only in 'x.json'")
        result.note.contains('fromFile')

        when:
        lost = new IOException('File Manager is full')
        result = script.toolExportNativeApp([appId: 100, saveAs: 'x.json'])

        then:
        result.success == false
        !result.partial
        !result.containsKey('jsonContent')
        !result.containsKey('savedAs')
        result.error.contains('File Manager is full')
        !(result.error + result.note).contains('jsonContent')

        when:
        result = script.toolExportNativeApp([appId: 100])

        then:
        result.note.contains('too large')
        result.note.contains('saveAs')
    }

    @spock.lang.Unroll
    def "hub_export_native_app fails without an export: #scenario"() {
        given:
        def hub = fakeCopies()
        hub.export = { answer instanceof Exception ? { throw answer }() : answer }

        when:
        def result = script.toolExportNativeApp([appId: 100])

        then:
        result.success == false
        result.sourceAppId == 100
        result.error.contains(message)
        result.note.startsWith('The app was not changed')
        !result.containsKey('jsonContent')

        where:
        scenario                      | answer                                                        || message
        'the hub gives nothing'       | null                                                          || 'exports nothing for app 100'
        'the export holds no app'     | '{"deviceReplacements":{},"appReplacements":{},"appData":{}}' || 'exports nothing for app 100'
        'the call fails'              | new IOException('hub busy')                                   || 'hub busy'
    }

    def "hub_export_native_app returns JSON from which the hub's import reads every value back"() {
        given: 'an export file holds every backslash twice, and the import halves them'
        def values = ['m "q" one', 'C:\\dir\\', 'a","b', 'end"', '\\"', 'tab\tnl\nz', '{"k":"v\\\\"}', '["Events","Actions"]', 'plain']
        def hub = fakeCopies()
        hub.apps[100].settings = values.withIndex().collectEntries { value, i -> ["s${i}".toString(), value] }

        when:
        def result = script.toolExportNativeApp([appId: 100])

        then:
        result.success == true
        new groovy.json.JsonSlurper().parseText(result.jsonContent).appData['100'].appSettings.size() == values.size()
        new groovy.json.JsonSlurper().parseText(result.jsonContent.replace('\\\\', '\\')).appData['100'].appSettings*.value == values

        when: 'the file goes back in'
        script.toolImportNativeApp([jsonContent: result.jsonContent, confirm: true])

        then:
        hub.imported(100).values() as List == values
    }

    def "an export whose access token the reply hides says to import the saved file"() {
        given:
        def hub = fakeCopies()
        settingsMap.redactAccessTokens = hide
        hub.apps[100].settings = [url: 'http://x/?access_token=abc']
        script.metaClass.uploadHubFile = { String fn, byte[] bytes -> }

        when:
        def result = script.toolExportNativeApp([appId: 100] + args)

        then:
        result.success == true
        result.note.contains(expected)

        where:
        hide  | args               || expected
        true  | [:]                || 'Export again with saveAs'
        true  | [saveAs: 'x.json'] || 'Pass the saved file'
        false | [:]                || 'Pass jsonContent'
    }

    def "a failed save of an export whose token the reply hides does not point at a file"() {
        given:
        def hub = fakeCopies()
        settingsMap.redactAccessTokens = true
        hub.apps[100].settings = [url: 'http://x/?access_token=abc']
        script.metaClass.uploadHubFile = { String fn, byte[] bytes -> throw new IOException('File Manager is full') }

        when:
        def result = script.toolExportNativeApp([appId: 100, saveAs: 'x.json'])

        then:
        result.success == false
        !result.containsKey('savedAs')
        result.note.startsWith('No file was saved')
        !result.note.contains('Pass the saved file')
    }

    @spock.lang.Unroll
    def "hub_delete_native_app stateOnly clears the state and keeps the app (hub answers '#answer')"() {
        given:
        enableWrite()
        def reasons = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> reasons << reason; [backupKey: 'rm-rule_100_x'] }
        script.metaClass.getAppByAppId = { id -> [id: id, appType: [namespace: 'hubitat', name: 'Rule-5.1']] }
        hubGet.register('/installedapp/deleteState/100') { if (answer == 'throws') throw new IOException('Read timed out'); answer }
        def field = script.class.getDeclaredField('NATIVE_FORM_CONTEXTS')
        field.accessible = true
        Map kept = field.get(null) as Map
        kept.clear()
        kept['other:caller'] = [appId: 100L, page: [name: 'mainPage']]
        kept['another:caller'] = [appId: 101L, page: [name: 'mainPage']]

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.success == ok
        result.mode == 'clearState'
        result.backup.backupKey == 'rm-rule_100_x'
        reasons == ['pre-clear-state']
        kept.keySet() == ['another:caller'] as Set
        ok ? result.note.contains('settings were kept') : result.error.contains('did not confirm')
        ok || result.note.contains('may or may not be cleared')
        result.error?.contains('Read timed out') == (ok ? null : answer == 'throws')

        cleanup:
        kept?.clear()

        where: "the hub answers an unknown id with HTTP 200 too"
        answer               || ok
        'state deleted'      || true
        'app 100 not found}' || false
        null                 || false
        'throws'             || false
    }

    @spock.lang.Unroll
    def "stateOnly promises the state back only where a restore replays it: #namespace #type"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k'] }
        script.metaClass.getAppByAppId = { id -> [id: id, disabled: disabled, appType: [namespace: namespace, name: type]] }
        hubGet.register('/installedapp/deleteState/100') { 'state deleted' }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.note.contains(restores)
        // An in-place restore refuses a disabled rule, so the note names the step.
        result.note.contains('enable it with hub_set_app_disabled') == enableFirst
        result.note.contains('preserveRuleId:false brings both back') == (restores == 'settings only' && type != 'Room Occupancy Lighting')

        where:
        namespace | type                  | disabled || restores                            | enableFirst
        'hubitat' | 'Rule-5.1'            | false    || 'brings the state back'             | false
        'hubitat' | 'Button Rule-5.1'     | false    || 'brings the state back'             | false
        'hubitat' | 'Button Rule-5.1'     | true     || 'brings the state back'             | true
        'hubitat' | 'Visual Rule Builder 2.0' | false || "brings the rule's definition back" | false
        'hubitat' | 'Notifier'            | true     || 'settings only'                     | false
        'hubitat' | 'Room Occupancy Lighting' | false || ''                                 | false
        'someone' | 'Rule-5.1'            | false    || 'settings only'                     | false
    }

    def "stateOnly clears nothing when the backup says it cannot restore the Visual Rule"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k', rollbackScope: 'This backup cannot restore rule 100: the rule had no document.'] }
        script.metaClass.getAppByAppId = { id -> [id: id, appType: [namespace: 'hubitat', name: 'Visual Rule Builder 2.0']] }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.success == false
        result.error.contains('the rule had no document')
        result.note.startsWith('Nothing was cleared')
        !hubGet.calls.any { it.path.contains('deleteState') }
    }

    @spock.lang.Unroll
    def "stateOnly clears a rule with an unfinished expression only when its backup holds the hub's export (#flags, #state)"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k'] + flags }
        script.metaClass.getAppByAppId = { id -> [id: id, appType: [namespace: 'hubitat', name: 'Button Rule-5.1']] }
        script.metaClass._nrState = { Long id -> state }
        script.metaClass._nrHandle = { Long id -> [getSetting: { String name -> null }] }
        hubGet.register('/installedapp/deleteState/100') { 'state deleted' }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.success == ok
        hubGet.calls.any { it.path.contains('deleteState') } == ok
        !ok || result.note.contains('delete the rule and restore again') == !flags.inPlaceOnly
        ok || (result.error.contains('Native expression 1') && result.note.startsWith('Nothing was cleared'))

        where:
        flags               | state || ok
        [inPlaceOnly: true] | [actionList: ['1'], actions: ['1': [method: 'getIfThen', rule: '1']], capabsfalse: ['1': 'x'], eval: ['1': ['1', 'AND']]] || false
        [inPlaceOnly: true] | [actionList: [], actions: [:]] || true
        // A backup with an open block is put back as it was.
        [inPlaceOnly: true] | [actionList: ['1'], actions: ['1': [method: 'getIfThen']]] || true
        [:]                 | [actionList: ['1'], actions: ['1': [method: 'getIfThen', rule: '1']], capabsfalse: ['1': 'x'], eval: ['1': ['1', 'AND']]] || true
    }

    @spock.lang.Unroll
    def "a delete promises a restore only where one works (#flags, force #force)"() {
        given:
        enableWrite()
        hubGet.register('/installedapp/configure/json/100') { params -> ruleConfigJson(100, 'plain') }
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k'] + flags }
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 -> gone << 100; [status: 302, location: '/installedapps', data: ''] }
        hubGet.register('/installedapp/delete/100') { params -> gone << 100; '{"success":true}' }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, force: force, confirm: true])

        then:
        result.success == true
        result.mode == (force ? 'forcedelete' : 'delete')
        result.note.startsWith(force ? 'App force-deleted. ' : 'App deleted. ')
        result.note.contains(expected)
        result.note.contains('comes back under a new id') == returns
        result.note.contains('check the triggers and actions') == (flags.containsKey('nativeExportSkipped') && flags.containsKey('ruleId'))

        where:
        [force, [flags, expected, returns]] << [[true, false], [
            [[:], "backupKey='k'", true],
            [[inPlaceOnly: true], "backupKey='k'", true],
            [[ruleId: 100, inPlaceOnly: true, nativeExportSkipped: 'export failed'], 'no full copy (export failed)', true],
            [[appId: 100, nativeExportSkipped: 'export failed'], 'what the app keeps outside them does not come back', true],
            [[settingsOnly: true], "add it again (a built-in app with hub_set_native_app(operation:'create', args:{appType}), a user app with hub_create_app)", false],
            [[rollbackScope: 'This backup cannot restore rule 100: the rule had no document.'], 'cannot restore rule 100', false]]].combinations()
    }

    def "stateOnly says nothing was cleared when its check of the rule fails"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k', inPlaceOnly: true] }
        script.metaClass.getAppByAppId = { id -> [id: id, appType: [namespace: 'hubitat', name: 'Button Rule-5.1']] }
        script.metaClass._nrState = { Long id -> throw new java.net.SocketTimeoutException('Read timed out') }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.success == false
        result.mode == 'clearState'
        result.error == 'Read timed out'
        result.note.startsWith('Nothing was cleared')
        !hubGet.calls.any { it.path.contains('deleteState') }
    }

    def "stateOnly clears nothing when its backup fails"() {
        given:
        enableWrite()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> throw new IllegalStateException('settings unreadable') }

        when:
        def result = script.toolDeleteNativeApp([appId: 100, stateOnly: true, confirm: true])

        then:
        result.success == false
        result.error == 'settings unreadable'
        result.note.startsWith('Nothing was cleared')
        !hubGet.calls.any { it.path.contains('deleteState') }
    }

    @spock.lang.Unroll
    def "#tool refuses #args before it touches the app"() {
        given:
        def hub = fakeCopies()
        def backups = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> backups << id; [:] }

        when:
        script."$tool"([appId: 100, jsonContent: FakeAppCopies.exportOf(100, 'X'), confirm: true] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("${args.keySet()[0]} must be true or false")
        backups.isEmpty()
        hub.handles.isEmpty()

        where: "a flag sent as text must not fall back to a delete or to an enabled copy"
        tool                  | args
        'toolDeleteNativeApp' | [stateOnly: 'true']
        'toolDeleteNativeApp' | [stateOnly: null]
        'toolDeleteNativeApp' | [force: 1]
        'toolCloneNativeApp'  | [stageDisabled: 'true']
        'toolImportNativeApp' | [stageDisabled: 'true']
    }

    @spock.lang.Unroll
    def "hub_delete_native_app stateOnly refuses #problem before the backup"() {
        given:
        enableWrite()
        if (isProtected) atomicStateMap.protectedAppsPolicy = [ids: ['100']]
        def backups = []
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> backups << id; [:] }

        when:
        script.toolDeleteNativeApp([appId: 100, stateOnly: true] + args)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.toLowerCase().contains(message)
        backups.isEmpty()

        where:
        problem              | isProtected | args                         || message
        'force'              | false       | [force: true, confirm: true] || 'cannot be combined with force'
        'a protected app'    | true        | [confirm: true]              || 'protected'
        'a missing confirm'  | false       | [:]                          || 'safety check failed'
    }

    def "custom_* dispatch — every renamed tool name is routable (no Unknown tool error)"() {
        given:
        settingsMap.enableCustomRuleEngine = true

        // All 8 custom_* renames split across dispatch paths:
        //   - executeTool top-level switch: every custom_* has a case there
        //   - hub_manage_custom_rules gateway:    delete/test/export/import/clone
        // (list + diagnostics folded into hub_get_custom_rule; diagnostics now
        //  ride hub_get_custom_rule with detailed=true, not a hub_manage_diagnostics
        //  sub-tool.)
        // The point of this test is the dispatch wiring: a regression that
        // typos a case label or drops a tool from a gateway tools[] list
        // would surface as "Unknown tool" — that's the failure we're guarding.
        // We don't exercise the full underlying tool* impls; their behaviour
        // is covered elsewhere and would require setting up child apps,
        // requireDestructiveConfirm, and the rule-engine state machine.

        when: "every renamed tool name is dispatched"
        // Top-level executeTool has cases for all 8 renames.
        def topLevel = ["hub_get_custom_rule", "hub_create_custom_rule",
                        "hub_update_custom_rule", "hub_delete_custom_rule", "hub_test_custom_rule",
                        "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"]
        def topLevelErrors = topLevel.collect { name ->
            try { script.executeTool(name, [:]); return null }
            catch (IllegalArgumentException e) { return e.message }
            catch (Exception ignored) { return null }
        }

        // hub_manage_custom_rules gateway lists 5 tools — verify gateway routes them.
        def rulesAdminTools = ["hub_delete_custom_rule", "hub_test_custom_rule",
                               "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"]
        def rulesAdminErrors = rulesAdminTools.collect { name ->
            try { script.handleGateway("hub_manage_custom_rules", name, [:]); return null }
            catch (IllegalArgumentException e) { return e.message }
            catch (Exception ignored) { return null }
        }

        then: "no top-level dispatch returns 'Unknown tool: custom_*' for any of the 8 renames"
        topLevelErrors.every { msg -> msg == null || !msg.contains("Unknown tool") }

        and: "no hub_manage_custom_rules gateway dispatch returns 'Unknown tool ... in hub_manage_custom_rules'"
        rulesAdminErrors.every { msg -> msg == null || !(msg.contains("Unknown tool") && msg.contains("hub_manage_custom_rules")) }
    }

    def "_rmWriteSubPageField: a write into a hidden field with a STABLE render verifies as NOT persisted (no renderShifted mask)"() {
        // S2 genuine-rejection-not-masked pin, direct on _rmWriteSubPageField. When a
        // write targets a field absent from the page AND the page's render is stable
        // across the write (schema unchanged, value absent, render hash identical,
        // settings absent), persisted MUST be false so the caller records a genuine
        // silent_rejection. This is the contract the Site B neither-rendered integration
        // spec depends on (it deliberately uses a state-driven, NOT per-fetch, paragraph
        // so renderShifted stays false across the rejected write). renderShifted remains a
        // coarse signal that CAN mask on an unrelated paragraph delta -- that known
        // limitation is documented at the renderShifted assignment; this spec pins the
        // honest no-mask baseline so a regression that always-credits persisted is caught.
        // Both-ways pending (orchestrator).
        given:
        enableWrite()
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            [status: 200, location: null, data: '']
        }
        // STPage schema is byte-stable across the write: RelrDev_1 is NEVER present
        // (the hidden-field case) and the paragraph text does not change.
        hubGet.register('/installedapp/configure/json/100/STPage') { params ->
            JsonOutput.toJson([
                app: [id: 100, name: "Rule-5.1", label: "r", trueLabel: "r", installed: true,
                      appType: [name: "Rule-5.1", namespace: "hubitat"]],
                configPage: [name: "STPage", title: "RE", install: false, error: null,
                             sections: [[title: "", input: [
                                 [name: "cond",     type: "enum", options: ["a": "New condition"]],
                                 [name: "rCapab_1", type: "enum", options: ["Temperature"]],
                                 [name: "hasAll",   type: "button"]
                                 // RelrDev_1 intentionally absent -- the hidden-field case.
                             ], paragraphs: ["stable"]]]],
                settings: [:], childApps: []
            ])
        }

        when:
        def wr = script._rmWriteSubPageField(100, "STPage", "mainPage", "name", 0, [unUsed: null], "RelrDev_1", ">")

        then: "the write is NOT credited persisted -- a genuine silent rejection, not masked"
        wr.persisted == false

        and: "every persistence signal is honestly false (no value landed, no schema/render/settings shift)"
        wr.valueLanded == false
        wr.schemaShifted == false
        wr.renderShifted == false
        wr.settingsLanded == false
        wr.verifyFetchFailed == false
    }

    def "public native writer documents verification instead of old wizard self-bake promises"() {
        when:
        def guide = script.toolGetToolGuide('set_rule_reference').content
        then:
        guide.contains('typed readback')
        guide.contains('independently verify device behavior')
        !script._ndOperationSchema('create').properties.containsKey('buttonRule')
    }

    def "custom_* visibility: full mode (engine ON) shows all 8 custom_* tools"() {
        // When enableCustomRuleEngine=true, all 8 custom_* tools must be present
        // in getToolDefinitions() regardless of the Read master state.
        // (list + diagnostics folded into hub_get_custom_rule.)
        given:
        settingsMap.enableCustomRuleEngine = true
        settingsMap.useGateways = false     // flat mode -- all tools visible by individual name

        when:
        def tools = script.getToolDefinitions()
        def names = tools*.name as Set

        then: "all 8 custom_* tools are visible"
        ["hub_get_custom_rule", "hub_create_custom_rule", "hub_update_custom_rule",
         "hub_delete_custom_rule", "hub_test_custom_rule",
         "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"].every { names.contains(it) }
    }

    def "custom_* visibility: read-only mode (engine OFF + Read master ON) shows read subset only"() {
        // When enableCustomRuleEngine=false AND the Read master is ON, only the 3 read
        // tools should be visible; the 5 write/structural tools must be hidden.
        // (list + diagnostics folded into hub_get_custom_rule, which stays visible.)
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = true
        settingsMap.useGateways = false

        when:
        def tools = script.getToolDefinitions()
        def names = tools*.name as Set

        then: "read subset is visible"
        ["hub_get_custom_rule", "hub_update_custom_rule",
         "hub_test_custom_rule"].every { names.contains(it) }

        and: "write/structural subset is hidden"
        ["hub_create_custom_rule", "hub_delete_custom_rule", "hub_export_custom_rule",
         "hub_import_custom_rule", "hub_clone_custom_rule"].every { !names.contains(it) }
    }

    def "custom_* visibility: full-hide mode (engine OFF + Read master OFF) hides all 8 custom_* tools"() {
        // When the engine is OFF and the Read master is OFF (customEngineMode=off),
        // no custom_* tools should appear.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = false
        settingsMap.useGateways = false

        when:
        def tools = script.getToolDefinitions()
        def names = tools*.name as Set

        then: "all 8 custom_* tools are hidden"
        ["hub_get_custom_rule", "hub_create_custom_rule", "hub_update_custom_rule",
         "hub_delete_custom_rule", "hub_test_custom_rule",
         "hub_export_custom_rule", "hub_import_custom_rule", "hub_clone_custom_rule"].every { !names.contains(it) }
    }

    def "hub_get_custom_rule (list mode) includes source: mcp_custom_engine on every rule"() {
        // The source marker lets LLMs distinguish MCP-managed rules from
        // native RM rules (hub_list_rules / hub_manage_native_rules_and_apps).
        given:
        settingsMap.enableCustomRuleEngine = true
        def app1 = new support.TestChildApp(id: 11L, label: "Rule One")
        app1.ruleData = [id: "11", name: "Rule One", enabled: true, triggers: [], conditions: [], actions: []]
        def app2 = new support.TestChildApp(id: 22L, label: "Rule Two")
        app2.ruleData = [id: "22", name: "Rule Two", enabled: false, triggers: [], conditions: [], actions: []]
        childAppsList << app1 << app2

        when:
        def result = script.toolListRules()

        then: "source marker present on every rule entry"
        result.rules?.size() == 2
        result.rules.every { it.source == "mcp_custom_engine" }
    }

    def "hub_get_custom_rule includes source: mcp_custom_engine in response"() {
        // get_rule must also carry the source marker so callers can identify
        // the rule type from a single-rule fetch.
        given:
        settingsMap.enableCustomRuleEngine = true
        def app = new support.TestChildApp(id: 42L, label: "My Rule")
        app.ruleData = [id: "42", name: "My Rule", enabled: true, triggers: [], conditions: [], actions: []]
        childAppsList << app

        when:
        def result = script.toolGetRule("42")

        then: "source marker injected into the response"
        result.source == "mcp_custom_engine"
        result.name == "My Rule"
    }

    def "hub_update_custom_rule read-only mode: enabled field allowed"() {
        // In read-only mode, updating only the 'enabled' field must succeed.
        // The gate allows 'enabled' (and nothing else structural).
        given:
        def app = new support.TestChildApp(id: 55L, label: "Toggle Me")
        app.ruleData = [id: "55", name: "Toggle Me", enabled: true, triggers: [], conditions: [], actions: []]
        childAppsList << app

        when:
        def result = script.toolUpdateRule("55", [enabled: false], "readonly")

        then: "update succeeds with only the enabled field"
        result.success == true
        result.ruleId == "55"
    }

    def "hub_update_custom_rule read-only mode: structural field rejected with legacy hint"() {
        // In read-only mode, passing triggers (or any non-enabled structural field)
        // must throw IllegalArgumentException that names the offending fields
        // and includes the legacy/redirect hint.
        given:
        def app = new support.TestChildApp(id: 55L, label: "Toggle Me")
        app.ruleData = [id: "55", name: "Toggle Me", enabled: true, triggers: [], conditions: [], actions: []]
        childAppsList << app

        when:
        script.toolUpdateRule("55", [triggers: [[type: "device_event"]]], "readonly")

        then: "structural change rejected in read-only mode"
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("read-only mode")
        ex.message.contains("triggers")
        ex.message.contains("hub_manage_rule_machine")
    }

    def "executeTool rejects write tool hub_create_custom_rule when customEngineMode is readonly"() {
        // Engine OFF + Read master ON => readonly mode. Write tools (create/delete/
        // export/import/clone) must be blocked at the executeTool dispatch gate,
        // not just inside toolCreateRule. This ensures the gate fires even when
        // the tool is reached via the top-level switch directly.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = true

        when:
        script.executeTool("hub_create_custom_rule", [name: "x",
            triggers: [[type: "time", time: "00:00"]],
            actions: [[type: "log", message: "y"]]])

        then: "write tool blocked with read-only mode message"
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("read-only mode")
        ex.message.contains("hub_manage_native_rules_and_apps")
    }

    def "hub_search_tools filters write custom_* tools in readonly mode"() {
        // Engine OFF + Read master ON => readonly mode. hub_search_tools must not
        // surface write/structural custom_* tools (create/delete/export/import/clone)
        // even though they live in the cached full corpus. Read-subset tools
        // (hub_get_custom_rule, hub_update_custom_rule, hub_test_custom_rule) must
        // still appear in results.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = true
        // stateMap is cleared by setup() so corpus rebuilds fresh this test

        when:
        def result = script.toolSearchTools([query: "custom create rule", maxResults: 10])
        def resultNames = result.results*.tool as Set

        then: "write tools are filtered out of search results"
        !resultNames.contains("hub_create_custom_rule")
        !resultNames.contains("hub_delete_custom_rule")
        !resultNames.contains("hub_export_custom_rule")
        !resultNames.contains("hub_import_custom_rule")
        !resultNames.contains("hub_clone_custom_rule")

        and: "only tools from the visible count are searched"
        result.totalToolsSearched < script.buildToolSearchCorpus().size()
    }

    def "hub_search_tools filters all custom_* tools in off mode"() {
        // Engine OFF + Read master OFF => off mode. hub_search_tools must not surface
        // ANY custom_* tools -- the full set of 8 must be excluded from scoring.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = false

        when: "searching for a query that would normally surface hub_get_custom_rule (list mode)"
        def result = script.toolSearchTools([query: "custom list rules", maxResults: 10])
        def resultNames = result.results*.tool as Set

        then: "no custom_* tools appear in off-mode search results"
        resultNames.every { !it.contains("custom_rule") }

        and: "visible corpus is smaller than full corpus by at least 8 (the hidden custom_* set)"
        def fullCorpusSize = script.buildToolSearchCorpus().size()
        result.totalToolsSearched <= fullCorpusSize - 8
    }

    def "executeTool rejects hub_create_custom_rule when customEngineMode is off"() {
        // Engine OFF + Read master OFF => off mode. All custom_* tools must be
        // blocked at the executeTool gate with a message that names both the engine
        // and the Read master and points to the native Rule Machine alternative.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = false

        when:
        script.executeTool("hub_create_custom_rule", [name: "x",
            triggers: [[type: "time", time: "00:00"]],
            actions: [[type: "log", message: "y"]]])

        then: "off-mode gate fires naming the engine + Read master and the native alternative"
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Custom Rule Engine")
        ex.message.contains("Read master")
        ex.message.contains("hub_manage_native_rules_and_apps")
    }

    def "executeTool rejects hub_get_custom_rule in off mode (read tools also blocked)"() {
        // In off mode (engine OFF + Read master OFF) even read-only custom_* tools are
        // blocked -- the entire engine is off. This is different from readonly mode where
        // the read subset is allowed. With Read OFF, hub_get_custom_rule (a read tool) is
        // stopped at the central master gate before the custom-engine gate is reached.
        given:
        settingsMap.enableCustomRuleEngine = false
        settingsMap.enableCustomRuleReadOnly = true
        settingsMap.enableRead = false

        when:
        script.executeTool("hub_get_custom_rule", [:])

        then: "read tool blocked by the Read master in full-off mode"
        def ex = thrown(IllegalArgumentException)
        ex.message.contains("Read tools are disabled")
    }

    @spock.lang.Unroll
    def "native create without confirmation returns schema through public dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'create', args: [parentId: 21, name: 'BAT-RM-demo', changes: [[part:'required', value:[tokens:['1']]]]]])
        then:
        response.result.isError != true
        mcpDriver.parseInner(response).confirmRequired == true
        where:
        useGateways << [true, false]
    }

    def "hub_set_native_app help without an operation returns its operations through public dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        when:
        def response = mcpDriver.callTool('hub_set_native_app', [:])
        then:
        response.result.isError != true
        mcpDriver.parseInner(response).operations == ['create', 'update', 'form', 'group', 'set_type', 'config']
        where:
        useGateways << [true, false]
    }

    def "hub_set_native_app refuses a retired property through public dispatch, naming the accepted ones (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        when:
        def response = mcpDriver.callTool('hub_set_native_app', [app_id: 100, settings: [origLabel: 'x'], confirm: true])
        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Unknown hub_set_native_app arguments: app_id, settings. Nothing was changed. Valid arguments: operation, appId, args, confirm, bestPracticeKey.')
        where:
        useGateways << [true, false]
    }

    def "native create requires a name through public dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'create', confirm: true, args: [parentId: 21, changes: [[part:'required', value:[tokens:['1']]]]]])
        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('Missing required args.name property')
        where:
        useGateways << [true, false]
    }

    def "native create dispatcher preserves verified native rule identity (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        Map received
        script.metaClass.toolCreateRuleDocument = { Map args -> received = args; [success: true, created: true, ruleId: 974] }
        def args = [operation: 'create', args: [parentId: 21, name: 'BAT-RM-demo', changes: [[part:'required', value:[tokens:['1']]]]], confirm:true]
        when:
        def response = mcpDriver.callTool('hub_set_rule', args)
        then:
        response.error == null
        !response.result.isError
        mcpDriver.parseInner(response).ruleId == 974
        received == args.args + [confirm: true]
        where:
        useGateways << [true, false]
    }

    def "hub_set_rule public update schema returns a successful envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 100, args: [changes: [[part:'required', value:[tokens:['1']]]]]])
        then:
        response.result.isError != true
        mcpDriver.parseInner(response).confirmRequired == true
        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "native write partial rejection remains failure through the public envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        script.metaClass.toolUpdateRuleDocument = { Map args -> [success: false, partial: true, ruleId: args.ruleId, error: 'Native typed readback rejected'] }
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'update', ruleId: 100, confirm: true, args: [changes: [[part:'required', value:[tokens:['1']]]]]])
        then:
        response.error == null
        response.result.isError == true
        def inner = mcpDriver.parseInner(response)
        !inner.success
        inner.partial
        inner.ruleId == 100
        inner.error.contains('readback rejected')
        where:
        useGateways << [true, false]
    }

    def "hub_delete_native_app via dispatch force-deletes with snapshot when force=true (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/installedapp/configure/json/200') { params -> ruleConfigJson(200, "to-delete") }
        hubGet.register('/installedapp/statusJson/200') { params -> statusJson(200) }
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        def rawCalls = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, Integer t = 30 ->
            rawCalls << path
            gone << 200
            [status: 302, location: "/installedapps", data: ""]
        }

        when:
        def response = mcpDriver.callTool('hub_delete_native_app', [appId: 200, force: true, confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.mode == "forcedelete"
        inner.backup?.backupKey?.startsWith("rm-rule_200_")
        rawCalls.any { it == "/installedapp/forcedelete/200/quiet" }

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "clone, import, export and stateOnly run through dispatch (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        fakeCopies()
        script.metaClass._rmBackupRuleSnapshot = { Integer id, String reason, boolean exact = false, String protectedKey = null, readPage = null -> [backupKey: 'k'] }
        hubGet.register('/installedapp/deleteState/100') { 'state deleted' }

        when:
        def response = mcpDriver.callTool(tool, args)
        def inner = mcpDriver.parseInner(response)

        then:
        response.error == null
        !response.result.isError
        inner.success == true
        inner[key] == value

        where:
        [useGateways, [tool, args, key, value]] << [[true, false], [
            ['hub_clone_native_app', [appId: 100, confirm: true], 'newAppId', 4250],
            ['hub_import_native_app', [jsonContent: FakeAppCopies.exportOf(42, 'Imported'), confirm: true], 'originalSourceId', 42],
            ['hub_export_native_app', [appId: 100], 'sourceLabel', 'Source Rule'],
            ['hub_delete_native_app', [appId: 100, stateOnly: true, confirm: true], 'mode', 'clearState']]].combinations()
    }

    @spock.lang.Unroll
    def "#tool via dispatch reports #problem as an error result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        fakeCopies()

        when:
        def response = mcpDriver.callTool(tool, args)

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains(message)

        where:
        [useGateways, [tool, problem, args, message]] << [[true, false], [
            ['hub_clone_native_app', 'a missing appId', [confirm: true], 'appId'],
            ['hub_clone_native_app', 'an unknown app', [appId: 999, confirm: true], 'App 999 not found'],
            ['hub_clone_native_app', 'the removed sourceAppId', [sourceAppId: 100, confirm: true], 'sourceAppId'],
            ['hub_import_native_app', 'the removed parentHintAppId', [jsonContent: '{}', parentHintAppId: 100, confirm: true], 'parentHintAppId'],
            ['hub_import_native_app', 'non-JSON content', [jsonContent: 'not-json', confirm: true], 'not valid JSON'],
            ['hub_export_native_app', 'the removed sourceAppId', [sourceAppId: 100], 'sourceAppId'],
            ['hub_delete_native_app', 'a stateOnly sent as text', [appId: 100, stateOnly: 'true', confirm: true], 'stateOnly must be true or false'],
            ['hub_export_native_app', 'a missing appId', [:], 'appId']]].combinations()
    }

    def "native authoring reference requires native field contracts without inventing enum values"() {
        expect:
        script.toolGetToolGuide('set_rule_reference').content.contains('exact native names')
        script.toolGetToolGuide('set_rule_reference').content.contains("A value the page's own control cannot hold")
    }

    def "native Rule create has no controller alias while the native app create takes a button_rule controller"() {
        expect:
        !script._ndOperationSchema('create').properties.containsKey('controllerId')
        script._naOperationSchema('create').properties.keySet().containsAll(['controllerId', 'buttonNumber', 'event'])
    }

    def "native create gateway preserves explicit parent and ordered changes"() {
        given:
        enableWrite()
        Map received
        script.metaClass.toolCreateRuleDocument = { Map args -> received = args; [success:true, ruleId: 974] }
        def args = [operation: 'create', args: [parentId:21, name:'BAT-gw-rule', changes:[[part:'required', value:[tokens:['1']]]]], confirm:true]
        when:
        def result = script.handleGateway('hub_manage_rule_machine', 'hub_set_rule', args)
        then:
        result.ruleId == 974
        received == args.args + [confirm: true]
    }

    def "_rmBuildSettingsBody sends a device picker's {id: label} map as its id list"() {
        given:
        def schema = [roomDevsL: [name: "roomDevsL", type: "capability.switch", multiple: true]]

        when:
        def body = script._rmBuildSettingsBody(100, [roomDevsL: ["11": "Lamp", "386": "Night 1"]], schema)

        then: "the hub 500s on the map's text form; the id list is what the UI posts"
        body["settings[roomDevsL]"] == "11,386"
        body["roomDevsL.multiple"] == "true"
        body["deviceList"] == "roomDevsL"
    }

    @spock.lang.Unroll
    def "_rmBuildSettingsBody sends a device.* picker as its id list: #label"() {
        given:
        def schema = [probeDevices: [name: "probeDevices", type: "device.VirtualSwitch", multiple: true]]

        when:
        def body = script._rmBuildSettingsBody(100, [probeDevices: value], schema)

        then:
        body["settings[probeDevices]"] == expected
        body["probeDevices.type"] == "device.VirtualSwitch"
        body["deviceList"] == "probeDevices"

        where:
        label                    | value                              | expected
        'the configure/json map' | ["555": "BAT-Sw-A", "556": "B"]    | "555,556"
        'a list'                 | ["555"]                            | "555"
        "statusJson's list text" | "[728, 730]"                       | "728,730"
    }

    @spock.lang.Unroll
    def "_uiNavigationViolations mirrors the UI's page checks: #label"() {
        expect:
        script._uiNavigationViolations([f: meta], [f: value])*.problem == expected

        where:
        label                                        | meta                                                         | value   | expected
        'required device picker, no devices'         | [type: 'capability.switch', multiple: true, required: true] | [:]     | ['required but empty']
        'required enum, "[]" as statusJson stores it' | [type: 'enum', multiple: true, required: true]             | '[]'    | ['required but empty']
        'required text, zero length'                 | [type: 'text', required: true]                              | ''      | ['required but empty']
        'required text, whitespace (browser keeps)'  | [type: 'text', required: true]                              | '  '    | []
        'required text, the word null'               | [type: 'text', required: true]                              | 'null'  | []
        'required text, the text []'                 | [type: 'text', required: true]                              | '[]'    | []
        'required number, whitespace'                | [type: 'number', required: true]                            | '  '    | ['required but empty']
        'required device.* picker, no devices'       | [type: 'device.VirtualSwitch', multiple: true, required: true] | '[]' | ['required but empty']
        'required number, unset, has a default'      | [type: 'number', required: true, defaultValue: 7]           | null    | []
        'required text, filled'                      | [type: 'text', required: true]                              | 'x'     | []
        'optional empty number passes'               | [type: 'number']                                            | ''      | []
        'number below the implicit min 0'            | [type: 'number']                                            | '-1'    | ['-1 is below the minimum 0']
        'number with a fraction'                     | [type: 'number']                                            | '1.5'   | ['1.5 is not a step of 1']
        'number inside its range'                    | [type: 'number', range: '-60..60']                          | '-5'    | []
        'number above its range'                     | [type: 'number', range: '1..10']                            | '11'    | ['11 is above the maximum 10']
        'number below a negative range'              | [type: 'number', range: '-5..10']                           | '-6'    | ['-6 is below the minimum -5']
        'number on the edge of its range'            | [type: 'number', range: '-5..10']                           | '-5'    | []
        'number below a one-sided range'             | [type: 'number', range: '1..*']                             | '0'     | ['0 is below the minimum 1']
        'decimal above its range'                    | [type: 'decimal', range: '0..1']                            | '2'     | ['2 is above the maximum 1']
        'a switch is never empty'                    | [type: 'bool', required: true]                              | ''      | []
        'range side "*" is unbounded'                | [type: 'number', range: '*..10']                            | '-500'  | []
        'decimal with two places'                    | [type: 'decimal']                                           | '2.55'  | []
        'decimal with three places'                  | [type: 'decimal']                                           | '2.555' | ['2.555 is not a step of 0.01']
        'decimal may be negative without a range'    | [type: 'decimal']                                           | '-3.5'  | []
        'not a number'                               | [type: 'number']                                            | 'abc'   | ["'abc' is not a number"]
        'pattern mismatch'                           | [type: 'text', pattern: '[0-9]{3}']                         | '12a'   | ["'12a' does not match the required format"]
        'a password is not quoted'                   | [type: 'password', pattern: '[0-9]{3}']                     | '12a'   | ["'***redacted (password)***' does not match the required format"]
        'email syntax, which only the browser knows'  | [type: 'email']                                            | 'nope'  | []
        'disabled input is skipped'                  | [type: 'text', required: true, disabled: true]              | ''      | []
        'buttons are never checked'                  | [type: 'button', required: true]                            | ''      | []
        'required mode, "[]" is empty'               | [type: 'mode', multiple: true, required: true]              | '[]'    | ['required but empty']
        'hidden menu input is skipped'               | [type: 'menu', required: true]                              | ''      | []
        'hidden file-text input is skipped'          | [type: 'file-text', required: true]                         | ''      | []
        'download-text posts nothing to check'       | [type: 'download-text', required: true]                     | ''      | []
        'a textarea renders no pattern'              | [type: 'textarea', pattern: '[0-9]+']                       | 'abc'   | []
        'a date input ignores a pattern'             | [type: 'date', pattern: '[0-9]+']                           | '2026-11-10' | []
        'a menu is never filled from its default'    | [type: 'menu', defaultValue: 'x']                           | null    | []
        'a picker is never filled from its default'  | [type: 'capability.switch', required: true, defaultValue: true] | null | ['required but empty']
        'an uncompilable pattern is left unchecked'  | [type: 'text', pattern: '[']                                | 'x'     | []
    }

    def "_rmSubmitSubPageDone refuses a Done the UI would block (required input empty) and posts no Done"() {
        given:
        hubGet.register('/installedapp/configure/json/650/offMeansPage') { params ->
            JsonOutput.toJson([app: [id: 650, name: "Room Lights", version: 3, appType: [name: "Room Lights", namespace: "hubitat"]],
                configPage: [name: "offMeansPage", install: false, error: null, sections: [[title: "", input: [
                    [name: "offMeans", type: "enum", multiple: true],
                    [name: "illumsOff", type: "capability.illuminanceMeasurement", multiple: true, required: true, title: "Illuminance Sensors that rise"]
                ]]]], settings: [offMeans: ["illuminance rises"]], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/650') { params ->
            statusJson(650, [[name: "offMeans", type: "enum", multiple: true, value: '["illuminance rises"]'],
                             [name: "illumsOff", type: "capability.illuminanceMeasurement", multiple: true, value: null]])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]; [status: 200, location: null, data: '']
        }

        when:
        script._rmSubmitSubPageDone(650, "offMeansPage", "mainPage", "name", null)

        then:
        def e = thrown(IllegalStateException)
        e.message.contains("illumsOff (Illuminance Sensors that rise): required but empty")
        !posts.any { it.body?._action_previous == "Done" }
    }

    def "_rmSubmitMainPageDone returns done:false uiBlocked instead of posting a Done the UI would refuse"() {
        given:
        hubGet.register('/installedapp/configure/json/653') { params ->
            JsonOutput.toJson([app: [id: 653, name: "Group-2.1", version: 1, appType: [name: "Group-2.1", namespace: "hubitat"]],
                configPage: [name: "mainPage", install: true, error: null, sections: [[title: "", input: [[name: "name", type: "text", required: true, title: "Select name for Group"]]]]],
                settings: [:], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/653') { params -> statusJson(653, []) }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]; [status: 200, location: null, data: '{"status":"success","location":"/installedapp/list?section=automations"}']
        }

        when:
        def r = script._rmSubmitMainPageDone(653)

        then:
        r.done == false
        r.uiBlocked == true
        r.reason.contains("name (Select name for Group): required but empty")
        posts.isEmpty()
    }

    def "pageBreadcrumbs carry forward: the trail the hub returned for a page is reused when submitting from that page"() {
        given: "an update/json answer rendering offMeansPage, trail as the hub encodes it"
        def answer = '{"status":"success","pageBreadcrumbs":"%5B%22mainPage%22%5D","cancelButton":false,' +
                     '"configPage":{"popToAncestor":null,"onUpdate":null,"name":"offMeansPage","sections":[{"input":[{"name":"offMeans"}]}]}}'

        when:
        script._rmNoteHubBreadcrumbs("2518", [status: 200, data: answer])

        then: "same app + same page -> the hub's own trail, byte for byte"
        script._rmPageBreadcrumbs(2518, "offMeansPage", '["mainPage","mainPage"]') == '%5B%22mainPage%22%5D'

        and: "another page or another app -> the caller's default"
        script._rmPageBreadcrumbs(2518, "mainPage", '[]') == '[]'
        script._rmPageBreadcrumbs(2519, "offMeansPage", 'X') == 'X'

        when: "the recorded trail is older than the TTL"
        script.HUB_PAGE_BREADCRUMBS.get("2518").at = 0L

        then:
        script._rmPageBreadcrumbs(2518, "offMeansPage", 'X') == 'X'
    }

    def "pageBreadcrumbs carry forward unescapes a JSON-escaped trail (RM back-navigation to mainPage)"() {
        given: "the hub answers a selectTriggers -> mainPage navigation with an escaped, not URL-encoded, trail"
        def answer = '{"status":"success","pageBreadcrumbs":"[\\"mainPage\\"]","cancelButton":false,' +
                     '"configPage":{"name":"mainPage","sections":[]}}'

        when:
        script._rmNoteHubBreadcrumbs("2524", [status: 200, data: answer])

        then: "the whole trail is kept, unescaped -- not cut at the first escaped quote"
        script._rmPageBreadcrumbs(2524, "mainPage", 'X') == '["mainPage"]'
    }

    def "pageBreadcrumbs carry forward ignores answers without a rendered page and never throws"() {
        when:
        script._rmNoteHubBreadcrumbs("2518", [status: 200, data: '{"status":"success","location":"/installedapp/list?section=automations"}'])
        script._rmNoteHubBreadcrumbs("2518", [status: 500, data: null])
        script._rmNoteHubBreadcrumbs(null, [status: 200, data: '{"pageBreadcrumbs":"%5B%5D","configPage":{"name":"x"}}'])

        then:
        script.HUB_PAGE_BREADCRUMBS.isEmpty()
        script._rmPageBreadcrumbs(2518, "offMeansPage", 'X') == 'X'
    }

    def "a sub-page Done submits an unset input's defaultValue, as the page does (lux 100, not null)"() {
        given: "Room Lighting's 'illuminance rises' fields: sensor chosen, lux never touched (default 100)"
        hubGet.register('/installedapp/configure/json/654/offMeansPage') { params ->
            JsonOutput.toJson([app: [id: 654, name: "Room Lights", version: 3, appType: [name: "Room Lights", namespace: "hubitat"]],
                configPage: [name: "offMeansPage", install: false, error: null, sections: [[title: "", input: [
                    [name: "offMeans", type: "enum", multiple: true],
                    [name: "illumsOff", type: "capability.illuminanceMeasurement", multiple: true, required: true],
                    [name: "luxOff", type: "number", defaultValue: 100]
                ]]]], settings: [:], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/654') { params ->
            statusJson(654, [[name: "offMeans", type: "enum", multiple: true, value: '["illuminance rises"]'],
                             [name: "illumsOff", type: "capability.illuminanceMeasurement", multiple: true, value: null, deviceIdsForDeviceList: [696]]])
        }
        def posts = []
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 ->
            posts << [path: path, body: body]; [status: 200, location: null, data: '']
        }

        when:
        script._rmSubmitSubPageDone(654, "offMeansPage", "mainPage", "name", null)

        then:
        def done = posts.find { it.body?._action_previous == "Done" }
        done.body["settings[luxOff]"] == "100"
        done.body["settings[illumsOff]"] == "696"
    }
    def cleanup() {
        // Reset modes and timezone after each test to prevent inter-test leaks.
        // sharedLocation.modes: a test that assigns modes cannot leak into unrelated tests.
        // sharedLocation.timeZone: TZ-sensitive tests (e.g. Between two times) set a specific
        // zone; resetting to UTC keeps all other tests deterministic.
        sharedLocation.modes = []
        sharedLocation.timeZone = TimeZone.getTimeZone("UTC")
        // Undo any RMUtils metaclass mutation from a rule-target existence spec.
        rmUtils?.uninstall()
        rmUtils = null
    }

    // Helper: pull the value of a genuine per-field write off the POST list.
    // The Done-submit POST (carries _action_previous) echoes EVERY periodic
    // schema field as an empty string; it is not a real write, so it is
    // excluded here. Returns the value written by the field-write POST, or null
    // if the field was never written by one.
    private static String periodicWrite(List posts, String field) {
        def hit = posts.find {
            it.path == "/installedapp/update/json" &&
            !it.body?.containsKey("_action_previous") &&
            it.body?.containsKey("settings[${field}]".toString())
        }
        return hit?.body?."settings[${field}]"?.toString()
    }

    // Helper for negative pins: true when the field was written with a
    // NON-EMPTY value by a genuine field-write POST (not the Done-clear). A
    // negative pin asserting "this field was never written with a value" uses
    // !periodicWroteValue(...) so the empty-string Done echo cannot satisfy it.
    private static boolean periodicWroteValue(List posts, String field) {
        def v = periodicWrite(posts, field)
        return v != null && !v.isEmpty()
    }

    // Helper for the href-absent skip path: true when the field appears in ANY
    // /installedapp/update/json POST (field-write OR Done-clear). When the whole
    // periodic dance is skipped there is no nav, no write, and no Done, so
    // !periodicWriteAny(...) proves the field was never touched at all.
    private static boolean periodicWriteAny(List posts, String field) {
        return posts.any {
            it.path == "/installedapp/update/json" &&
            it.body?.containsKey("settings[${field}]".toString())
        }
    }

    def "hub_set_native_app without an operation returns its help, and a write without confirm returns that operation's schema"() {
        given:
        enableWrite()
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> throw new AssertionError('no write expected') }

        hubGet.register('/hub2/appsList') { params -> JsonOutput.toJson([
            apps: [[data: [id: 9, type: 'Old Machine', user: false]], [data: [id: 10, type: 'My App', user: true]]],
            systemAppTypes: [[id: 1, name: 'Rule Machine', allowNewInstances: true], [id: 2, name: 'Notifications', allowNewInstances: true], [id: 3, name: 'Settings', allowNewInstances: false]]]) }

        when:
        def help = script.toolSetNativeApp([:])
        def schema = script.toolSetNativeApp([operation: 'update', appId: 100, args: [fields: [origLabel: 'x']]])
        def createSchema = script.toolSetNativeApp([operation: 'create'])

        then:
        help.operations == ['create', 'update', 'form', 'group', 'set_type', 'config']
        help.usage.contains('set_native_app_reference')
        schema.confirmRequired == true
        schema.inputSchema.required == ['operation', 'args', 'confirm', 'appId']
        schema.inputSchema.properties.args.required == ['fields']
        !createSchema.inputSchema.properties.containsKey('appId')
        createSchema.appTypes == ['Notifications', 'Old Machine', 'Rule Machine']
        hubGet.calls*.path == ['/hub2/appsList']
    }

    @Unroll
    def "hub_set_native_app refuses a malformed request before any hub call: #label"() {
        given:
        enableWrite()

        when:
        script.toolSetNativeApp(request)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains(message)
        hubGet.calls.isEmpty()

        where:
        label                         | request                                                                                       | message
        'args without an operation'   | [args: [fields: [a: 1]]]                                                                      | 'Choose an operation'
        'unknown operation'           | [operation: 'walk']                                                                           | 'Unknown native app operation'
        'unknown args key'            | [operation: 'create', args: [appType: 'Notifications', name: 'n', walkStep: [:]], confirm: true]  | 'Unknown args property'
        'visual rule create'          | [operation: 'create', args: [appType: 'Visual Rules Builder', name: 'x'], confirm: true]     | 'hub_set_visual_rule'
        'create with appId'          | [operation: 'create', appId: 5, args: [appType: 'Notifications', name: 'x'], confirm: true]      | 'create takes no appId'
        'update without appId'       | [operation: 'update', args: [fields: [a: 1]], confirm: true]                                  | 'appId is required'
        'blank name'                  | [operation: 'create', args: [appType: 'Notifications', name: '  '], confirm: true]                | 'Invalid args.name'
        'button keys on another type' | [operation: 'create', args: [appType: 'Notifications', controllerId: 7, buttonNumber: 1, event: 'held'], confirm: true] | 'A Button Rule takes no appType'
        'no appType'                  | [operation: 'create', args: [name: 'n'], confirm: true]                                       | 'create requires appType'
        'button rule with a name'     | [operation: 'create', args: [name: 'n', controllerId: 7, buttonNumber: 1, event: 'pushed'], confirm: true] | 'A Button Rule takes no name'
        'button rule without event'   | [operation: 'create', args: [controllerId: 7, buttonNumber: 1], confirm: true] | 'A Button Rule requires event'
        'invalid button event'        | [operation: 'create', args: [controllerId: 7, buttonNumber: 1, event: ''], confirm: true] | 'Invalid args.event'
    }

    def "hub_set_native_app schema is the operation envelope shared with hub_set_rule"() {
        when:
        def def_ = script.getAllToolDefinitions().find { it.name == 'hub_set_native_app' }

        then:
        def_.inputSchema.properties.keySet() == (['operation', 'appId', 'args', 'confirm', 'bestPracticeKey'] as Set)
        def_.inputSchema.properties.operation.enum == ['create', 'update', 'form', 'group', 'set_type', 'config']
        def_.inputSchema.additionalProperties == false
        !def_.inputSchema.containsKey('required')
        def_.description.contains('set_native_app_reference')
        !def_.description.contains('[[FLAT_TRIM]]')
    }
}
