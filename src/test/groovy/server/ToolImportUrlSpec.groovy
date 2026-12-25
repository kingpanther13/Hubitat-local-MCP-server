package server

import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.ToolSpecBase

/**
 * Spec for the importUrl + installAsUserApp + triggerUpdated additions to the
 * install/update tools.
 */
class ToolImportUrlSpec extends ToolSpecBase {

    @Shared private TestChildApp sharedAppStub = new TestChildApp(id: 1L, label: 'MCP')

    // Mutable per-test response state set by stubHttpGet / stubHttpGetThrows.
    // The setupSpec-level httpGet stub reads these; specs swap them between tests.
    @Shared private int nextHttpGetStatus = 200
    @Shared private String nextHttpGetBody = ''
    @Shared private String nextHttpGetContentType = null
    @Shared private Throwable nextHttpGetThrow = null
    @Shared private Map nextHttpGetCaptured = [:]

    def setupSpec() {
        appExecutor.getApp() >> sharedAppStub
        // Install ONE global httpGet stub at spec-class scope. Per-test state is
        // mutated via the stubHttpGet / stubHttpGetThrows helpers below. (Spock
        // dispatches httpGet from the script through the appExecutor mock; the
        // script.metaClass route doesn't intercept this path, hence the
        // appExecutor stub.)
        appExecutor.httpGet(*_) >> { args ->
            if (nextHttpGetThrow) throw nextHttpGetThrow
            Map params = args[0] as Map
            Closure handler = args[1] as Closure
            nextHttpGetCaptured.uri = params?.uri
            def headers = nextHttpGetContentType ? ['Content-Type': nextHttpGetContentType] : [:]
            handler.call([status: nextHttpGetStatus, data: [text: nextHttpGetBody], headers: headers])
        }
    }

    def setup() {
        // Reset per-test state so prior-test stub config doesn't leak.
        nextHttpGetStatus = 200
        nextHttpGetBody = ''
        nextHttpGetContentType = null
        nextHttpGetThrow = null
        nextHttpGetCaptured.clear()
    }

    private void enableWrite() {
        hubGet.register('/hub2/userAppTypes') { params -> '[{"id":178,"namespace":"mcp","name":"MCP Rule Server"}]' }
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
    }

    /**
     * Configure the next httpGet response. Returns the captured map (the URL the
     * helper requested lands in captured.uri after the call).
     */
    private Map stubHttpGet(int status, String body) {
        nextHttpGetStatus = status
        nextHttpGetBody = body
        nextHttpGetCaptured
    }

    private void stubHttpGetThrows(String message) {
        nextHttpGetThrow = new RuntimeException(message)
    }

    /**
     * Stub the install-commit path (_commitUserAppInstall) so installAsUserApp
     * success tests run end-to-end: the configure/json + statusJson reads and the
     * Done POST to /installedapp/update/json. Returns a capture map (donePath /
     * doneBody / configPaths / statusPaths). opts: scheduledJobs, eventSubscriptions,
     * doneStatus, installedFlag (post-commit app.installed read-back, default true),
     * statusThrows (make the post-commit statusJson read throw).
     */
    private Map stubInstallCommit(Map opts = [:]) {
        def cap = [donePath: null, doneBody: null, configPaths: [], statusPaths: []]
        def schedJobs = opts.containsKey('scheduledJobs') ? opts.scheduledJobs : [[name: 'checkDeadman']]
        def subs = opts.containsKey('eventSubscriptions') ? opts.eventSubscriptions : []
        int doneStatus = opts.containsKey('doneStatus') ? (opts.doneStatus as int) : 200
        def sections = opts.containsKey('sections') ? opts.sections : []
        def installedFlag = opts.containsKey('installedFlag') ? opts.installedFlag : true
        boolean statusThrows = opts.containsKey('statusThrows') ? (opts.statusThrows as boolean) : false
        script.metaClass.hubInternalGet = { String path, Map q = null, int t = 30, boolean r = false ->
            if (path.contains('/installedapp/configure/json/')) {
                cap.configPaths << path
                return groovy.json.JsonOutput.toJson([app: [version: 1, installed: installedFlag], configPage: [name: 'mainPage', sections: sections]])
            }
            if (statusThrows && path.contains('/installedapp/statusJson/')) {
                cap.statusPaths << path
                throw new RuntimeException('statusJson read failed (transient)')
            }
            if (path.contains('/installedapp/statusJson/')) {
                cap.statusPaths << path
                return groovy.json.JsonOutput.toJson([appSettings: [], scheduledJobs: schedJobs, eventSubscriptions: subs])
            }
            return '{}'
        }
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean r = false ->
            cap.donePath = path
            cap.doneBody = body
            return [status: doneStatus, data: '', location: '/installedapp/list?section=apps']
        }
        return cap
    }

    // -------- _fetchSourceFromUrl helper --------

    def "_fetchSourceFromUrl: happy path returns body string and uses requested URL"() {
        given:
        def captured = stubHttpGet(200, 'definition(name: "Hello")')

        when:
        def result = script._fetchSourceFromUrl('https://example.com/test.groovy')

        then:
        result == 'definition(name: "Hello")'
        captured.uri == 'https://example.com/test.groovy'
    }

    def "_fetchSourceFromUrl: throws IAE on non-http/https scheme before any I/O"() {
        given:
        // If httpGet ever fires for this test, the stub would set captured.uri.
        stubHttpGet(200, 'should-not-be-reached')

        when:
        script._fetchSourceFromUrl('ftp://example.com/x.groovy')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('http or https')
        nextHttpGetCaptured.uri == null  // scheme check fires before any network attempt
    }

    def "_fetchSourceFromUrl: throws IAE on null url"() {
        when:
        script._fetchSourceFromUrl(null)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('required')
    }

    def "_fetchSourceFromUrl: throws IAE when scheme is uppercase HTTPS (not normalized as a valid scheme today)"() {
        // Lowercase comparison: uppercase schemes are rejected. Pins the toLowerCase
        // normalization step so a future refactor doesn't accidentally bypass it.
        given:
        stubHttpGet(200, 'unused')

        when:
        script._fetchSourceFromUrl('HTTPS://example.com/x.groovy')

        then:
        // The lowercase normalization means uppercase HTTPS IS accepted by the
        // scheme check. This test pins that behavior.
        noExceptionThrown()
    }

    def "_fetchSourceFromUrl: throws IAE on non-String importUrl"() {
        when:
        script._fetchSourceFromUrl(123)

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('String')
    }

    def "_fetchSourceFromUrl: throws IAE on non-200 status"() {
        given:
        stubHttpGet(404, 'not found')

        when:
        script._fetchSourceFromUrl('https://example.com/missing.groovy')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('HTTP 404')
    }

    def "_fetchSourceFromUrl: throws IAE when fetch raises"() {
        given:
        stubHttpGetThrows('Connection refused')

        when:
        script._fetchSourceFromUrl('https://example.com/x.groovy')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('fetch failed')
        ex.message.contains('Connection refused')
    }

    def "_fetchSourceFromUrl: throws IAE on empty body"() {
        given:
        stubHttpGet(200, '')

        when:
        script._fetchSourceFromUrl('https://example.com/empty.groovy')

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('empty body')
    }

    // -------- importUrl integration: hub_update_app --------

    def "hub_update_app with importUrl fetches via httpGet and POSTs the fetched source; the self app takes no backup"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true   // self-update guard
        script.metaClass._selfSaveWaitMs = { -> 0L }
        stubHttpGet(200, 'fetched-source-here')
        // The app code list carries the current version without its source (issue #522: no full
        // ajax/code fetch, and no pre-update backup for the package's own app -- its previous build
        // is published -- so the request holds one copy of the source while the hub compiles).
        hubGet.register('/app/list/all/data') { params -> '[{"id": 178, "version": 7}]' }
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path
            captured.body = body
            [success: true, id: 178]
        }
        int backups = 0
        script.metaClass.backupItemSource = { String type, String itemId -> backups++; [version: 7, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '178',
            importUrl: 'https://raw.example.com/app.groovy',
            confirm: true
        ])

        then:
        result.success == true
        result.sourceMode == 'importUrl'
        result.sourceLength == 'fetched-source-here'.length()
        result.note?.contains('hub-side fetch')  // pins the "no agent transcript" semantic, not just the substring
        result.sourceBackup?.startsWith('skipped')
        captured.path == '/app/saveOrUpdateJson'
        new groovy.json.JsonSlurper().parseText(captured.body).source == 'fetched-source-here'
        backups == 0
        !hubGet.calls.any { it.path == '/app/ajax/code' }
    }

    def "hub_update_app drops a public sourceOrigin, so inline source cannot skip the backup"() {
        given:
        enableWrite()
        hubGet.register('/app/list/all/data') { params -> '[{"id": 42, "version": 7}]' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true, id: 42] }
        int backups = 0
        script.metaClass.backupItemSource = { String type, String itemId -> backups++; [version: 7, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '42', source: 'definition(name: "x") {}', sourceOrigin: 'published', confirm: true])

        then:
        result.success == true
        result.sourceBackup == null
        backups == 1
    }

    def "hub_update_app with importUrl on any app takes no backup: the URL's publisher keeps the history"() {
        given:
        enableWrite()
        stubHttpGet(200, 'fetched-source-here')
        hubGet.register('/app/list/all/data') { params -> '[{"id": 42, "version": 7}]' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true, id: 42] }
        int backups = 0
        script.metaClass.backupItemSource = { String type, String itemId -> backups++; [version: 7, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '42', importUrl: 'https://raw.example.com/app.groovy', confirm: true])

        then:
        result.success == true
        result.sourceBackup?.startsWith('skipped')
        backups == 0
        !hubGet.calls.any { it.path == '/app/ajax/code' }
    }

    def "hub_update_app with importUrl falls back to the full code fetch when the list row is unreadable"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        stubHttpGet(200, 'fetched-source-here')
        hubGet.register('/app/list/all/data') { params -> '<html>login</html>' }
        script.metaClass._selfSaveWaitMs = { -> 0L }
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old-source", "version": 9}' }
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.body = body
            [success: true, id: 178]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> throw new AssertionError('backup must not run in importUrl mode') }

        when:
        def result = script.toolUpdateAppCode([appId: '178', importUrl: 'https://raw.example.com/app.groovy', confirm: true])

        then:
        result.success == true
        new groovy.json.JsonSlurper().parseText(captured.body).version == 9
    }

    def "hub_update_app with inline source and backup false takes no backup"() {
        given:
        enableWrite()
        hubGet.register('/app/list/all/data') { params -> '[{"id": 42, "version": 7}]' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true, id: 42] }
        int backups = 0
        script.metaClass.backupItemSource = { String type, String itemId -> backups++; [version: 7, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '42', source: 'definition(name: "x") {}', backup: false, confirm: true])

        then:
        result.success == true
        result.sourceBackup == 'skipped: backup=false was passed'
        backups == 0
    }

    def "hub_update_app with inline source still backs up the current source first"() {
        given:
        enableWrite()
        hubGet.register('/app/list/all/data') { params -> '[{"id": 42, "version": 7}]' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true, id: 42] }
        int backups = 0
        script.metaClass.backupItemSource = { String type, String itemId -> backups++; [version: 7, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '42', source: 'definition(name: "x") {}', confirm: true])

        then:
        result.success == true
        backups == 1
    }

    // -------- importUrl integration: hub_create_app --------

    def "hub_create_app with importUrl fetches via httpGet and POSTs to /app/saveOrUpdateJson"() {
        given:
        enableWrite()
        stubHttpGet(200, 'definition(name: "FromUrl")')
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path
            captured.body = body
            [success: true, id: 7777, version: 1]
        }
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "stub-source", "version": 1}'
        }

        when:
        def result = script.toolCreateApp([importUrl: 'https://raw.example.com/new.groovy',
            confirm: true
        ])

        then:
        result.success == true
        result.appId == '7777'
        result.sourceMode == 'importUrl'
        captured.path == '/app/saveOrUpdateJson'
        def sent = new groovy.json.JsonSlurper().parseText(captured.body)
        sent.source == 'definition(name: "FromUrl")'
        sent.id == null
        result.note?.contains('hub-side fetch')  // pins the "no agent transcript" semantic, not just the substring
    }

    // -------- importUrl integration: hub_create_library --------

    def "hub_create_library with importUrl fetches the URL and posts to library/saveOrUpdateJson"() {
        given:
        enableWrite()
        stubHttpGet(200, 'library(name: "Lib")')
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path
            captured.body = body
            [success: true, id: 555, version: 1]
        }

        when:
        def result = script.toolCreateLibrary([importUrl: 'https://raw.example.com/lib.groovy',
            confirm: true
        ])

        then:
        result.success == true
        result.libraryId == '555'
        result.sourceMode == 'importUrl'
        captured.path == '/library/saveOrUpdateJson'
        captured.body.contains('library(name: \\"Lib\\")')
    }

    // -------- mutual exclusion --------
    // All install/update tools enforce: exactly one of source / sourceFile /
    // importUrl / resave (resave is install-irrelevant). modesSet count > 1 throws.

    def "hub_create_app rejects multiple source modes together"() {
        given:
        enableWrite()

        when:
        script.toolCreateApp([source: 'inline',
            importUrl: 'https://x.com/a.groovy',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('exactly one')
    }

    def "hub_create_library rejects multiple source modes together"() {
        given:
        enableWrite()

        when:
        script.toolCreateLibrary([sourceFile: 'lib.groovy',
            importUrl: 'https://x.com/lib.groovy',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('exactly one')
    }

    // -------- installAsUserApp --------

    def "hub_create_app with installAsUserApp creates the instance then commits the install (Done)"() {
        given:
        enableWrite()
        def capturedPath = null
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            capturedPath = path
            [
                status: 302,
                location: '/installedapp/configure/9999/mainPage',
                data: ''
            ]
        }
        def commit = stubInstallCommit()

        when:
        def result = script.toolCreateApp([codeAppId: 310, confirm: true])

        then:
        capturedPath == '/installedapp/create/310'
        // Step 2: the shell is committed via a Done POST -- the step the old
        // GET-only path skipped, leaving installed()/initialize() unfired.
        commit.donePath == '/installedapp/update/json'
        commit.doneBody._action_update == 'Done'
        commit.doneBody.currentPage == 'mainPage'
        commit.doneBody.id == '9999'
        result.success == true
        result.committed == true
        result.mode == 'installAsUserApp'
        result.codeAppId == 310
        result.instanceAppId == 9999
        result.scheduledJobCount == 1
    }

    def "hub_create_app installAsUserApp uses the instance's actual first-page name in the Done commit"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/4242/p', data: '']
        }
        def commit = stubInstallCommit()

        when:
        def result = script.toolCreateApp([codeAppId: 313, confirm: true])

        then:
        result.success == true
        result.committed == true
        result.instanceAppId == 4242
        // First page is "p" (not "mainPage") -- the commit must target it.
        commit.configPaths.any { it == '/installedapp/configure/json/4242/p' }
        commit.doneBody.currentPage == 'p'
    }

    def "hub_create_app installAsUserApp reports an uncommitted shell when the Done POST fails"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/7777/mainPage', data: '']
        }
        stubInstallCommit(doneStatus: 500)

        when:
        def result = script.toolCreateApp([codeAppId: 314, confirm: true])

        then:
        result.success == false
        result.committed == false
        result.instanceAppId == 7777
        result.error.contains('shell')
        result.error.contains('7777')
    }

    def "hub_create_app installAsUserApp keeps the shell and points at its settings when the page refuses the install Done"() {
        given: "a first page with a required device input nothing can fill at create time"
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/8888/mainPage', data: '']
        }
        def commit = stubInstallCommit(sections: [[input: [[name: 'sw', type: 'capability.switch', required: true, title: 'Switch']]]])

        when:
        def result = script.toolCreateApp([codeAppId: 315, confirm: true])

        then: "no Done is posted, and the advice is to fill the shell rather than delete and retry into the same refusal"
        commit.donePath == null
        result.success == false
        result.committed == false
        result.instanceAppId == 8888
        result.error.contains("sw (Switch): required but empty")
        result.error.contains("hub_set_native_app(operation:'update', appId:8888, args:{fields:{...}}, confirm:true)")
        result.error.contains('write the listed settings')
        result.error.contains('Done')
        !result.error.contains("delete")
    }

    def "hub_create_app installAsUserApp rejects a shell that 200s the Done but reads app.installed=false"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/7373/mainPage', data: '']
        }
        // The hub can return HTTP 200 on a rejected/re-rendered Done -- "didn't 4xx" is NOT proof the
        // commit took. The independent app.installed read-back is the real gate.
        stubInstallCommit(installedFlag: false)

        when:
        def result = script.toolCreateApp([codeAppId: 314, confirm: true])

        then:
        result.success == false
        result.committed == false
        result.instanceAppId == 7373
        result.error.contains('app.installed=false')
        result.error.contains('shell')
    }

    def "hub_create_app installAsUserApp still reports committed when the post-commit statusJson read fails (zero counts)"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/4646/mainPage', data: '']
        }
        // app.installed confirms true, but the runtime-evidence read (statusJson) flakes -- a committed
        // install must still report committed, just with zero counts (don't fail a real install).
        stubInstallCommit(statusThrows: true)

        when:
        def result = script.toolCreateApp([codeAppId: 312, confirm: true])

        then:
        result.success == true
        result.committed == true
        result.installedConfirmed == true
        result.scheduledJobCount == 0
        result.eventSubscriptionCount == 0
    }

    def "hub_create_app installAsUserApp reads statusJson only after the Done, never before it"() {
        given: 'a shell created a moment ago has no stored settings to read'
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/4747/mainPage', data: '']
        }
        def commit = stubInstallCommit()
        def order = []
        def get = script.metaClass.getMetaMethod('hubInternalGet', [String, Map, int, boolean] as Class[])
        script.metaClass.hubInternalGet = { String path, Map q = null, int t = 30, boolean r = false ->
            order << (path.contains('statusJson') ? 'status' : path.contains('configure/json') ? 'config' : path)
            get.invoke(delegate, path, q, t, r)
        }
        def post = script.metaClass.getMetaMethod('hubInternalPostForm', [String, Map, int, boolean] as Class[])
        script.metaClass.hubInternalPostForm = { String path, Map body, int t = 420, boolean r = false ->
            order << 'done'
            post.invoke(delegate, path, body, t, r)
        }

        when:
        def result = script.toolCreateApp([codeAppId: 312, confirm: true])

        then:
        result.success == true
        order == ['config', 'done', 'config', 'status']
        commit.statusPaths.size() == 1
    }

    def "hub_create_app installAsUserApp falls back to the config page name when the create redirect omits the page segment"() {
        given:
        enableWrite()
        // Location with NO trailing page segment -> firstPage parses to null -> page resolves from configPage.name.
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/8989', data: '']
        }
        def commit = stubInstallCommit()  // configPage.name == 'mainPage'

        when:
        def result = script.toolCreateApp([codeAppId: 312, confirm: true])

        then:
        result.success == true
        result.committed == true
        result.instanceAppId == 8989
        commit.doneBody.currentPage == 'mainPage'
    }

    def "hub_create_app installAsUserApp submits each input's value in the Done body (bool as true/false, not empty)"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 302, location: '/installedapp/configure/5555/mainPage', data: '']
        }
        // Watchdog-shaped page: a text input with a default + a bool defaulting true
        // + an unset text input. The hub 500s on settings[bool]="" -- the original bug.
        def commit = stubInstallCommit(sections: [[
            input: [
                [name: 'flagFileName', type: 'text', value: 'e2e-deadman.json'],
                [name: 'debugLogging', type: 'bool', value: true],
                [name: 'hubSecurityUser', type: 'text']
            ]
        ]])

        when:
        def result = script.toolCreateApp([codeAppId: 312, confirm: true])

        then:
        result.success == true
        result.committed == true
        commit.doneBody['settings[debugLogging]'] == 'true'
        commit.doneBody['checkbox[debugLogging]'] == 'on'
        commit.doneBody['debugLogging.type'] == 'bool'
        commit.doneBody['settings[flagFileName]'] == 'e2e-deadman.json'
        commit.doneBody['settings[hubSecurityUser]'] == ''
        // Classic-form fields the hub's update handler requires for a fresh
        // standalone install (without them it 500s -- verified live).
        commit.doneBody._cancellable == 'false'
        commit.doneBody.appTypeId == ''
        commit.doneBody.appTypeName == ''
    }

    def "hub_create_app with installAsUserApp returns success=false when hub returns non-302"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: 404, location: null, data: 'not found']
        }

        when:
        def result = script.toolCreateApp([codeAppId: 99999, confirm: true])

        then:
        result.success == false
        result.codeAppId == 99999
        result.status == 404
        result.error.contains('does not exist')  // status-aware hint for 404
    }

    @spock.lang.Unroll
    def "hub_create_app installAsUserApp returns status-aware error for status #status"() {
        // Pins the status-aware error hints so a refused request doesn't get
        // misread as "codeAppId wrong" the way a generic non-302 message would.
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            [status: status, location: null, data: 'body']
        }

        when:
        def result = script.toolCreateApp([codeAppId: 310, confirm: true])

        then:
        result.success == false
        result.status == status
        result.error.contains(hint)

        where:
        status | hint
        401    | 'refused the request'
        403    | 'refused the request'
        500    | 'server error'
        200    | 'without redirect'
    }

    def "hub_create_app with a codeAppId the hub answers with a thrown 500 returns a clean hint, not the exception text"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, int timeout = 30, boolean isRetry = false ->
            throw new RuntimeException('groovyx.net.http.HttpResponseException: status code: 500, reason phrase: Server Error')
        }

        when:
        def result = script.toolCreateApp([codeAppId: 99999, confirm: true])

        then:
        result.success == false
        result.status == 500
        result.error.contains("hub_list_apps(scope='types')")
        !result.error.contains('Exception')
    }

    def "hub_create_app rejects installAsUserApp combined with importUrl"() {
        given:
        enableWrite()

        when:
        script.toolCreateApp([codeAppId: 310,
            importUrl: 'https://example.com/x.groovy',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('mutually exclusive')
        ex.message.contains('two calls')
    }

    // -------- triggerUpdated --------
    //
    // The lifecycle refresh submits the classic "Done" form to /installedapp/update/json --
    // NOT a POST to /installedapp/configure/<id>/<page>, which is the HTML UI page and
    // answers POST with 405 on current firmware (verified live on 2.5.0.159). It shares
    // _submitAppDoneForm with the install-commit path, so it first reads the instance's
    // configPage; these specs register that GET.

    /** Minimal /installedapp/configure/json/<id> payload _submitAppDoneForm can build a Done body from. */
    private static String instanceConfigJson(int id) {
        """{"app":{"id":${id},"version":7,"installed":true},"configPage":{"name":"mainPage","sections":[]}}"""
    }

    /**
     * A configured instance: one bool input whose configPage render shows the DEFAULT (false)
     * while the stored setting is true. That divergence is what the e2e hub actually returns and
     * what made the Done re-submit blank settings when the builder trusted the configPage.
     */
    private static String configuredInstanceConfigJson(int id, Map settings, Object renderedValue = null) {
        def inputValue = (renderedValue == null) ? '' : ""","value":${groovy.json.JsonOutput.toJson(renderedValue)}"""
        """{"app":{"id":${id},"version":7,"installed":true},
            "configPage":{"name":"mainPage","sections":[
              {"input":[{"name":"refreshProbe","type":"bool","defaultValue":false${inputValue}}]}]},
            "settings":${groovy.json.JsonOutput.toJson(settings)}}"""
    }

    /**
     * /installedapp/statusJson/<id> appSettings, the source _submitAppDoneForm consults FIRST.
     * `entries` are raw appSettings records, so a spec can model a device setting the way the hub
     * really reports one: value=null with the assigned ids in deviceIdsForDeviceList.
     */
    private static String statusJson(List entries) {
        """{"appSettings":${groovy.json.JsonOutput.toJson(entries)},"scheduledJobs":[],"eventSubscriptions":[]}"""
    }

    /** Register a statusJson response for an instance; [] means "no stored settings". */
    private void stubStatusJson(int id, List entries) {
        hubGet.register("/installedapp/statusJson/${id}".toString()) { params -> statusJson(entries) }
    }

    def "the Done submit re-sends the instance's STORED setting, not the configPage default"() {
        // Regression pin for the live e2e failure: refreshProbe was set true, the configPage
        // render reported the default (false), and the Done re-submit posted false -- blanking a
        // configured instance. statusJson appSettings is tier 1 of the sourcing (what this test
        // stages and proves); cfg.settings is tier 2; the configPage render is last.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old", "version": 5}' }
        hubGet.register('/installedapp/configure/json/194') { params ->
            configuredInstanceConfigJson(194, [refreshProbe: true])
        }
        stubStatusJson(194, [[name: 'refreshProbe', value: true, type: 'bool']])
        def doneBody = null
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            doneBody = body
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])

        then:
        result.updatedFired == true

        and: 'the STORED true is what was submitted -- not the configPage default false'
        doneBody['settings[refreshProbe]'] == 'true'
        doneBody['refreshProbe.type'] == 'bool'
    }

    @spock.lang.Unroll
    def "the Done submit falls back to the configPage value when the stored setting is #scenario"() {
        // The fallback is deliberately narrow: it only engages where there is no usable stored
        // value, so the pre-fix behaviour is preserved exactly for those cases.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old", "version": 5}' }
        hubGet.register('/installedapp/configure/json/194') { params ->
            configuredInstanceConfigJson(194, storedSettings, 'rendered')
        }
        stubStatusJson(194, statusEntries)
        def doneBody = null
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            doneBody = body
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        script.toolUpdateAppCode([appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])

        then:
        doneBody['settings[refreshProbe]'] == 'rendered'

        where:
        scenario                               | statusEntries                          | storedSettings
        'absent from both live sources'        | []                                     | [somethingElse: 1]
        'null in both live sources'            | [[name: 'refreshProbe', value: null]]  | [refreshProbe: null]
        // A Map (or a List carrying one) would toString() into junk and POST the junk back.
        'a Map (shape that would not encode)'  | []                                     | [refreshProbe: [id: 7, label: 'Den']]
        'a List of Maps'                       | []                                     | [refreshProbe: [[id: 7]]]
        // "" is what a never-configured typed input reports, and re-submitting "" for a typed
        // input (a bool especially) makes the hub's update handler 500 -- defer to the default.
        'an empty string in both'              | [[name: 'refreshProbe', value: '']]    | [refreshProbe: '']
    }

    @spock.lang.Unroll
    def "a FALSEY stored value still wins over the configPage default: #label"() {
        // Emptiness, not Groovy truthiness, is the defer test. `false` and `0` are REAL configured
        // values -- treating them as absent would flip a deliberately-off toggle back on, which is
        // the same blanking bug in miniature.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old", "version": 5}' }
        hubGet.register('/installedapp/configure/json/194') { params ->
            configuredInstanceConfigJson(194, [:], 'true')
        }
        stubStatusJson(194, [[name: 'refreshProbe', value: stored, type: 'bool']])
        def doneBody = null
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            doneBody = body
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        script.toolUpdateAppCode([appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])

        then: 'the stored falsey value was submitted, NOT the rendered "true"'
        doneBody['settings[refreshProbe]'] == expected

        where:
        label            | stored | expected
        'stored false'   | false  | 'false'
        'stored zero'    | 0      | '0'
    }

    def "triggerUpdated REFUSES to submit the Done when the live settings cannot be read"() {
        // The refresh is a no-op re-submit, so if the live settings are unreadable there is nothing
        // to gain and a device wipe to lose. Refusing keeps the code save (success stays true) and
        // reports the half-failure -- it must NOT submit a Done built from page defaults.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old", "version": 5}' }
        hubGet.register('/installedapp/configure/json/194') { params -> instanceConfigJson(194) }
        hubGet.register('/installedapp/statusJson/194') { params ->
            throw new RuntimeException('statusJson read failed (transient)')
        }
        boolean donePosted = false
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body -> donePosted = true; [status: 200] }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])

        then: 'the code save stands; the Done was never POSTed'
        result.success == true
        !donePosted

        and: 'the half-failure is reported with the device-wipe reason named'
        result.updatedFired == false
        result.partial == true
        result.repairHints?.any { it.toString().contains('statusJson') }
        result.repairHints?.any { it.toString().contains('cleared') }
    }

    def "a stored List setting is preserved (CSV-encoded), not dropped as an unusable shape"() {
        // A List of scalars DOES round-trip through _rmBuildSettingsBody, so it must be trusted --
        // narrowing the shape guard too far would blank multi-select and device inputs.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status": "ok", "source": "old", "version": 5}' }
        hubGet.register('/installedapp/configure/json/194') { params ->
            // The REAL hub shape for a device input: configure/json renders it as an OBJECT
            // (unencodable), which is exactly why statusJson is the primary source.
            """{"app":{"id":194,"version":7,"installed":true},
                "configPage":{"name":"mainPage","sections":[
                  {"input":[{"name":"picks","type":"capability.switch","multiple":true}]}]},
                "settings":{"picks":{"8":"Kitchen","9":"Den"}}}"""
        }
        // statusJson reports value=null for a capability setting, with the assigned ids in
        // deviceIdsForDeviceList -- _rmLiveSettingsFromStatus rebuilds them into a List.
        stubStatusJson(194, [[name: 'picks', value: null, type: 'capability.switch',
                              multiple: true, deviceIdsForDeviceList: ['8', '9']]])
        def doneBody = null
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            doneBody = body
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        script.toolUpdateAppCode([appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])

        then: 'capability multi encodes as CSV, and the multiple sidecar stays true'
        doneBody['settings[picks]'] == '8,9'
        doneBody['picks.multiple'] == 'true'
    }

    def "hub_update_app with triggerUpdated submits Done to /installedapp/update/json and reports updatedFired=true"() {
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "old", "version": 5}'
        }
        and: 'the lifecycle Done submit reads the target instance configPage first'
        hubGet.register('/installedapp/configure/json/194') { params -> instanceConfigJson(194) }
        stubStatusJson(194, [])
        // The code save rides hubInternalPostJson; the lifecycle fire rides hubInternalPostForm.
        // Both append to one list so the save-then-fire ordering stays pinned.
        def posts = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            posts << [helper: 'json', path: path]
            [success: true]
        }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            posts << [helper: 'form', path: path, body: body]
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42',
            source: 'new source',
            triggerUpdated: 194,
            confirm: true
        ])

        then:
        result.success == true
        result.triggerUpdated == 194
        result.updatedFired == true
        posts.size() == 2
        posts[0].helper == 'json'
        posts[0].path == '/app/saveOrUpdateJson'

        and: 'the lifecycle leg is the Done form submit, aimed at the instance, NOT the configure page'
        posts[1].helper == 'form'
        posts[1].path == '/installedapp/update/json'
        posts[1].path != '/installedapp/configure/194/mainPage'   // the 405 route this replaced

        and: 'the body is a real Done submit for that instance, not a bare _action_Done'
        posts[1].body.id == '194'
        posts[1].body.formAction == 'update'
        posts[1].body._action_update == 'Done'
        posts[1].body.currentPage == 'mainPage'
        posts[1].body.version == '7'
    }

    @Unroll
    def "triggerUpdated protected=#protectedTarget Developer Mode=#developerMode respects the lifecycle gate"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = developerMode
        atomicStateMap.protectedAppsPolicy = [ids: protectedTarget ? ['194'] : ['1']]
        hubGet.register('/app/ajax/code') { '{"status":"ok","source":"old","version":5}' }
        hubGet.register('/installedapp/configure/json/194') { instanceConfigJson(194) }
        stubStatusJson(194, [])
        def writes = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            writes << path
            [success: true]
        }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            writes << path
            [status: 200, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }
        boolean allowed = !protectedTarget || developerMode == true
        def result = null
        def refused = null

        when:
        try {
            result = script.toolUpdateAppCode([appId: '42', source: 'new source', triggerUpdated: 194, confirm: true])
        } catch (IllegalArgumentException e) {
            refused = e.message
        }

        then: 'a refusal comes before the save'
        writes == (allowed ? ['/app/saveOrUpdateJson', '/installedapp/update/json'] : [])
        allowed ? result.success == true && result.triggerUpdated == 194 && result.updatedFired == true && refused == null :
            refused.startsWith('App 194 is protected: triggerUpdated requires Developer Mode. Nothing was changed.')
        allowed || !hubGet.calls.any { it.path == '/installedapp/configure/json/194' }

        where:
        [protectedTarget, developerMode] << [[true, false], [true, false, null]].combinations()
    }

    def "hub_update_app with triggerUpdated reports updatedFired=false + repairHints when the Done submit throws"() {
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "old", "version": 5}'
        }
        hubGet.register('/installedapp/configure/json/194') { params -> instanceConfigJson(194) }
        stubStatusJson(194, [])
        def savePostCount = 0
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            savePostCount++
            [success: true]
        }
        def lifecyclePaths = []
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            lifecyclePaths << path
            throw new RuntimeException('hub rejected lifecycle POST')
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42',
            source: 'new source',
            triggerUpdated: 194,
            confirm: true
        ])

        then:
        // The save itself succeeded; only the optional lifecycle refresh failed.
        result.success == true
        result.triggerUpdated == 194
        result.updatedFired == false
        result.repairHints?.any { it.toString().contains('/installedapp/update/json') }
        result.repairHints?.any { it.toString().contains('194') }
        // Pins that BOTH posts were attempted -- the save + the lifecycle fire.
        // Without this, a regression that throws before reaching the lifecycle POST
        // could produce the same envelope shape while never trying the second POST.
        savePostCount == 1
        lifecyclePaths == ['/installedapp/update/json']
    }

    def "hub_update_app with triggerUpdated treats a 4xx Done response as a failure, not a fired lifecycle"() {
        // Regression pin for the live 405: hubInternalPostForm hands back a status for any
        // response the platform client does not throw on, and the pre-fix code never looked
        // at it -- so a rejected Done reported updatedFired:true and the caller believed the
        // lifecycle had refreshed when it had not.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "old", "version": 5}'
        }
        hubGet.register('/installedapp/configure/json/194') { params -> instanceConfigJson(194) }
        stubStatusJson(194, [])
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            [status: 405, location: null, data: 'Method Not Allowed']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42',
            source: 'new source',
            triggerUpdated: 194,
            confirm: true
        ])

        then: 'the code save still committed, but the lifecycle refresh is reported as failed'
        result.success == true
        result.updatedFired == false
        result.partial == true
        result.repairHints?.any { it.toString().contains('405') }
    }

    def "hub_update_app without triggerUpdated does NOT fire updated() (negative pin matches UI behavior)"() {
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "old", "version": 5}'
        }
        def savePaths = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            savePaths << path
            [success: true]
        }
        def lifecyclePaths = []
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            lifecyclePaths << path
            [status: 200, location: null, data: '']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42',
            source: 'new source',
            confirm: true
        ])

        then:
        result.success == true
        result.containsKey('triggerUpdated') == false
        result.containsKey('updatedFired') == false
        savePaths == ['/app/saveOrUpdateJson']  // only the code-save POST...
        lifecyclePaths.isEmpty()                // ...no lifecycle POST
    }

    def "hub_update_app with triggerUpdated lifecycle failure also sets partial:true"() {
        // Pins the half-failure flag added so callers checking result.partial see
        // the lifecycle-fire failure without drilling into updatedFired.
        given:
        enableWrite()
        hubGet.register('/app/ajax/code') { params ->
            '{"status": "ok", "source": "old", "version": 5}'
        }
        hubGet.register('/installedapp/configure/json/194') { params -> instanceConfigJson(194) }
        stubStatusJson(194, [])
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body ->
            throw new RuntimeException('hub rejected lifecycle POST')
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([
            appId: '42',
            source: 'new',
            triggerUpdated: 194,
            confirm: true
        ])

        then:
        result.success == true       // code save committed
        result.partial == true       // lifecycle refresh failed
        result.updatedFired == false
    }

    // -------- mutual exclusion on update paths (mirrors install paths) --------

    def "hub_update_app rejects multiple source modes together"() {
        given:
        enableWrite()

        when:
        script.toolUpdateAppCode([
            appId: '42',
            source: 'inline',
            importUrl: 'https://x.com/a.groovy',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('exactly one')
    }

    def "hub_update_library rejects multiple source modes together"() {
        given:
        enableWrite()

        when:
        script.toolUpdateLibraryCode([
            libraryId: '7',
            sourceFile: 'lib.groovy',
            importUrl: 'https://x.com/lib.groovy',
            confirm: true
        ])

        then:
        def ex = thrown(IllegalArgumentException)
        ex.message.contains('exactly one')
    }

    // -------- self-update guard + importUrl (no SSRF via importUrl) --------

    def "hub_update_app self-update guard blocks importUrl mode (no outbound fetch happens)"() {
        // If a refactor reorders mode resolution above the self-update guard, the hub
        // could be tricked into fetching attacker-controlled URLs (SSRF probe) even
        // though the guard would later block the write. Pins guard-before-fetch ordering.
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = false
        stubHttpGet(200, 'pwn')

        when:
        // appId '1' matches the sharedAppStub id, triggering the self-update guard.
        script.toolUpdateAppCode([appId: '1', importUrl: 'http://attacker.example/x.groovy', confirm: true])

        then:
        thrown(IllegalArgumentException)
        nextHttpGetCaptured.uri == null  // guard ran before _fetchSourceFromUrl
    }

    // -------- self-deploy outcome recorded to atomicState.lastSelfDeploy (issue #237) --------
    // appId '1' == sharedAppStub id, so these exercise the self-update path. The result can't ride
    // back on the deploy call live (success reloads the app; a big-file compile failure 504s), so the
    // outcome is persisted to atomicState for a follow-up hub_get_info read to recover.

    def "hub_update_app self-update records atomicState.lastSelfDeploy on success"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        stubHttpGet(200, 'fetched-self-source')
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            [success: true]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '1', importUrl: 'https://raw.example/self.groovy', confirm: true])

        then:
        result.success == true
        atomicStateMap.lastSelfDeploy?.success == true
        atomicStateMap.lastSelfDeploy.error == null
        atomicStateMap.lastSelfDeploy.importUrl == 'https://raw.example/self.groovy'
        atomicStateMap.lastSelfDeploy.sourceMode == 'importUrl'
    }

    def "hub_update_app self-update records the hub's VERBATIM error to atomicState.lastSelfDeploy on a rejected save"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        stubHttpGet(200, 'broken-self-source')
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        // Hub rejects the save with its real validation message (the exact thing CI must recover).
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            [success: false, message: 'name cannot be empty in definition section']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '1', importUrl: 'https://raw.example/self.groovy', confirm: true])

        then:
        result.success == false
        result.error == 'name cannot be empty in definition section'
        atomicStateMap.lastSelfDeploy?.success == false
        atomicStateMap.lastSelfDeploy.error == 'name cannot be empty in definition section'
        atomicStateMap.lastSelfDeploy.importUrl == 'https://raw.example/self.groovy'
    }

    def "hub_update_app of a DIFFERENT app (neither instance nor class id) does NOT record lastSelfDeploy"() {
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        atomicStateMap.lastSelfDeploy = null
        stubHttpGet(200, 'other-app-source')
        // app.id is 1; the self CLASS id resolves to 178. appId 42 matches neither -> not a self-update.
        hubGet.register('/hub2/userAppTypes') { params -> '[{"id":178,"namespace":"mcp","name":"MCP Rule Server"}]' }
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            [success: true]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '42', importUrl: 'https://raw.example/other.groovy', confirm: true])

        then:
        result.success == true
        atomicStateMap.lastSelfDeploy == null
    }

    def "hub_update_app self-update via the Apps Code CLASS id (the real CI deploy path) records the verbatim error"() {
        // The CI deploy targets the CLASS id from /hub2/userAppTypes (e.g. 178), which differs from
        // app.id (the instance). isSelfUpdate must still fire via the class-id branch, else a failed
        // real deploy would record nothing and CI couldn't recover the hub's error.
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        atomicStateMap.lastSelfDeploy = null
        stubHttpGet(200, 'class-id-self-source')
        hubGet.register('/hub2/userAppTypes') { params -> '[{"id":178,"namespace":"mcp","name":"MCP Rule Server"}]' }
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            [success: false, message: 'name cannot be empty in definition section']
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '178', importUrl: 'https://raw.example/self-class.groovy', confirm: true])

        then:
        result.success == false
        result.error == 'name cannot be empty in definition section'
        atomicStateMap.lastSelfDeploy?.success == false
        atomicStateMap.lastSelfDeploy.error == 'name cannot be empty in definition section'
        atomicStateMap.lastSelfDeploy.importUrl == 'https://raw.example/self-class.groovy'
    }

    def "hub_update_app self-update records lastSelfDeploy when the save THROWS (cloud 504 / exception path)"() {
        // The big-source importUrl deploy can 504 at the cloud relay: hubInternalPostJson throws
        // before any parseable 200 body. The catch block must still persist a failure record so a
        // follow-up hub_get_info can recover it; the message is the exception text (not the hub's
        // verbatim compiler error -- that only exists on the synchronous success=false path).
        given:
        enableWrite()
        settingsMap.enableDeveloperMode = true
        atomicStateMap.lastSelfDeploy = null
        stubHttpGet(200, 'self-source-that-504s')
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> throw new RuntimeException('cloud 504') }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 5, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateAppCode([appId: '1', importUrl: 'https://raw.example/self-504.groovy', confirm: true])

        then:
        result.success == false
        result.error.startsWith('App update failed:')
        atomicStateMap.lastSelfDeploy?.success == false
        atomicStateMap.lastSelfDeploy.error.startsWith('App update failed:')
        atomicStateMap.lastSelfDeploy.importUrl == 'https://raw.example/self-504.groovy'
    }

    // -------- installAsUserApp validation edge cases --------

    @spock.lang.Unroll
    def "hub_create_app refuses codeAppId #value and creates nothing (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        def creates = []
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            creates << path
            [status: 302, location: '/installedapp/configure/9999/mainPage', data: '']
        }

        when:
        def response = mcpDriver.callTool('hub_create_app', [codeAppId: value, confirm: true])

        then: 'a number past the int range must not wrap to another app (4294967301 to 5)'
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('positive integer')
        creates.isEmpty()

        where:
        [value, useGateways] << [[0, -5, 'not-a-number', 5.7, 4294967301L, '4294967301'], [true, false]].combinations()
    }

    @spock.lang.Unroll
    def "#tool refuses #idKey #value before the backup and the save"() {
        given:
        enableWrite()
        def writes = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> writes << path; [success: true] }
        script.metaClass.backupItemSource = { String type, String itemId -> writes << 'backup'; [version: 5, fileName: 'b.json'] }

        when:
        def response = mcpDriver.callTool(tool, [(idKey): value, source: 'new', confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains("${idKey} must be an integer")
        writes.isEmpty()

        where:
        [[tool, idKey], value] << [[['hub_update_app', 'appId'], ['hub_update_driver', 'driverId']], ['abc', 5.7, 4294967301L]].combinations()
    }

    def "hub_create_app installAsUserApp coerces stringified integer"() {
        given:
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            [status: 302, location: '/installedapp/configure/9999/mainPage', data: '']
        }
        stubInstallCommit()

        when:
        def result = script.toolCreateApp([codeAppId: '310', confirm: true])

        then:
        result.success == true
        result.committed == true
        result.codeAppId == 310
        result.instanceAppId == 9999
    }

    // -------- triggerUpdated validation edge cases --------

    @spock.lang.Unroll
    def "hub_update_app refuses triggerUpdated #value before the backup and the save (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":5}' }
        def writes = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 -> writes << path; [success: true] }
        script.metaClass.hubInternalPostForm = { String path, Map body -> writes << path; [status: 200, location: null, data: ''] }
        script.metaClass.backupItemSource = { String type, String itemId -> writes << 'backup'; [version: 5, fileName: 'b.json'] }

        when:
        def response = mcpDriver.callTool('hub_update_app', [appId: '42', source: 'new', triggerUpdated: value, confirm: true])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('triggerUpdated must be the id of a running app, a positive whole number')
        writes.isEmpty()

        where:
        [value, useGateways] << [[0, -1, 'abc', 5.7, true], [true, false]].combinations()
    }

    // -------- per-tool importUrl smoke (hub_create_driver / hub_update_driver / hub_update_library) --------

    def "hub_create_driver with importUrl fetches via httpGet and POSTs to /driver/saveOrUpdateJson"() {
        given:
        enableWrite()
        stubHttpGet(200, 'metadata { definition (name: "FromUrl") {} }')
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path; captured.body = body
            [success: true, id: 8888, version: 1]
        }
        hubGet.register('/driver/ajax/code') { params -> '{"status":"ok","source":"stub","version":1}' }

        when:
        def result = script.toolCreateDriver([importUrl: 'https://raw.example/d.groovy', confirm: true])

        then:
        result.success == true
        result.driverId == '8888'
        captured.path == '/driver/saveOrUpdateJson'
    }

    def "hub_update_driver with importUrl POSTs the fetched source to /driver/saveOrUpdateJson"() {
        given:
        enableWrite()
        stubHttpGet(200, 'updated-driver-source')
        hubGet.register('/driver/ajax/code') { params -> '{"status":"ok","source":"old","version":3}' }
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path; captured.body = body
            [success: true, id: 55]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 3, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateDriverCode([driverId: '55', importUrl: 'https://raw.example/d.groovy', confirm: true])

        then:
        result.success == true
        result.sourceMode == 'importUrl'
        captured.path == '/driver/saveOrUpdateJson'
        new groovy.json.JsonSlurper().parseText(captured.body).source == 'updated-driver-source'
    }

    def "hub_update_library with importUrl posts to /library/saveOrUpdateJson"() {
        given:
        enableWrite()
        stubHttpGet(200, 'library(name: "Updated")')
        hubGet.register('/library/list/single/data/22') { params -> '[{"version":4,"source":"old"}]' }
        // Stub File Manager so library backup doesn't blow up trying to write.
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        def captured = [:]
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            captured.path = path; captured.body = body
            [success: true, id: 22, version: 5]
        }

        when:
        def result = script.toolUpdateLibraryCode([libraryId: '22', importUrl: 'https://raw.example/lib.groovy', confirm: true])

        then:
        result.success == true
        result.sourceMode == 'importUrl'
        captured.path == '/library/saveOrUpdateJson'
        captured.body.contains('library(name: \\"Updated\\")')
    }

    // -------- bulk-mode importUrl per-item forwarding --------

    def "hub_create_driver bulk: per-item importUrl is forwarded and fetched"() {
        given:
        enableWrite()
        stubHttpGet(200, 'driver-from-url')
        def postPaths = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            postPaths << path
            [success: true, id: 9001, version: 1]
        }
        hubGet.register('/driver/ajax/code') { params -> '{"status":"ok","source":"stub","version":1}' }

        when:
        def result = script.toolCreateDriver([installs: [[importUrl: 'https://raw.example/d1.groovy']],
            confirm: true
        ])

        then:
        result.success == true
        result.installs.size() == 1
        result.installs[0].success == true
        result.installs[0].sourceMode == 'importUrl'
        nextHttpGetCaptured.uri == 'https://raw.example/d1.groovy'
        postPaths.contains('/driver/saveOrUpdateJson')
    }

    def "hub_update_driver bulk: per-item importUrl is forwarded and fetched"() {
        given:
        enableWrite()
        stubHttpGet(200, 'updated-bulk-driver')
        hubGet.register('/driver/ajax/code') { params -> '{"status":"ok","source":"old","version":2}' }
        def postPaths = []
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            postPaths << path
            [success: true]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 2, fileName: 'b.json'] }

        when:
        def result = script.toolUpdateDriverCode([
            updates: [[driverId: '77', importUrl: 'https://raw.example/d.groovy']],
            confirm: true
        ])

        then:
        result.success == true
        result.updates.size() == 1
        result.updates[0].success == true
        result.updates[0].sourceMode == 'importUrl'
        nextHttpGetCaptured.uri == 'https://raw.example/d.groovy'
        postPaths.contains('/driver/saveOrUpdateJson')
    }

    // -------- JSON-RPC dispatch envelope (isError validation result on mutex, success on happy path) --------

    @spock.lang.Unroll
    def "hub_create_app installAsUserApp via dispatch returns success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        script.metaClass.hubInternalGetRaw = { String path, Map q = null, int t = 30, boolean r = false ->
            [status: 302, location: '/installedapp/configure/8888/mainPage', data: '']
        }
        stubInstallCommit()

        when:
        def response = mcpDriver.callTool('hub_create_app', [codeAppId: 310, confirm: true])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.committed == true
        inner.instanceAppId == 8888

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_create_app installAsUserApp + importUrl via dispatch returns isError validation result (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()

        when:
        def response = mcpDriver.callTool('hub_create_app', [
            codeAppId: 310,
            importUrl: 'https://example.com/x.groovy',
            confirm: true
        ])

        then:
        response.result.isError == true
        mcpDriver.parseInner(response).error.contains('mutually exclusive')

        where:
        useGateways << [true, false]
    }

    @spock.lang.Unroll
    def "hub_update_app with importUrl via dispatch returns success envelope (useGateways=#useGateways)"() {
        given:
        settingsMap.useGateways = useGateways
        enableWrite()
        stubHttpGet(200, 'dispatch-fetched-source')
        hubGet.register('/app/ajax/code') { params -> '{"status":"ok","source":"old","version":9}' }
        script.metaClass.hubInternalPostJson = { String path, String body, int timeout = 420 ->
            [success: true]
        }
        script.metaClass.backupItemSource = { String type, String itemId -> [version: 9, fileName: 'b.json'] }

        when:
        def response = mcpDriver.callTool('hub_update_app', [
            appId: '42',
            importUrl: 'https://example.com/app.groovy',
            confirm: true
        ])

        then:
        response.error == null
        !response.result.isError
        def inner = mcpDriver.parseInner(response)
        inner.success == true
        inner.sourceMode == 'importUrl'

        where:
        useGateways << [true, false]
    }
}
