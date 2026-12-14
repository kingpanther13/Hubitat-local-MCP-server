package server

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import support.ToolSpecBase

/**
 * Pre-write snapshots land in File Manager, so password-typed settings are dropped from them:
 * the value leaves configJson.settings, the typed rows keep their name and type with a null
 * value, and redactedSettings names them for restore.
 */
class SnapshotPasswordRedactionSpec extends ToolSpecBase {

    def "a classic app snapshot stores no password value and names the redacted setting"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/76') { params ->
            JsonOutput.toJson([
                app: [id: 76, name: 'Notifier', label: 'Alerts', trueLabel: 'Alerts', installed: true, appType: [name: 'Notifier', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: [[input: [[name: 'apiKey', type: 'password', value: 'live-secret'], [name: 'msg', type: 'text']]]]],
                settings: [apiKey: 'live-secret', msg: 'hello'],
                childApps: []])
        }
        hubGet.register('/installedapp/statusJson/76') { params ->
            JsonOutput.toJson([installedApp: [id: 76], appState: [],
                appSettings: [[name: 'apiKey', type: 'password', multiple: false, value: 'live-secret'], [name: 'msg', type: 'text', value: 'hello']]])
        }

        when:
        script._rmBackupRuleSnapshot(76, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        !uploads[0].contains('live-secret')
        snap.redactedSettings == ['apiKey']
        snap.configJson.settings == [msg: 'hello']
        snap.statusJson.appSettings.find { it.name == 'apiKey' } == [name: 'apiKey', type: 'password', multiple: false, value: null]
        snap.configJson.configPage.sections[0].input[0].value == null
    }

    @spock.lang.Unroll
    def "a snapshot drops a credential-named text setting whatever Hide passwords and credentials is (#toggle)"() {
        given:
        settingsMap.redactCredentials = toggle
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/78') { params ->
            JsonOutput.toJson([
                app: [id: 78, name: 'Bridge', label: 'Bridge', trueLabel: 'Bridge', installed: true, appType: [name: 'Bridge', namespace: 'someDeveloper']],
                configPage: [name: 'mainPage', sections: [[input: [[name: 'apiKey', type: 'text', value: 'ak-live-1'], [name: 'disarmPin', type: 'text', value: '4321'], [name: 'zipCode', type: 'text', value: '02134'],
                    [name: 'valToken.1', type: 'text', value: 'vt-live-1']]]]],
                settings: [apiKey: 'ak-live-1', disarmPin: '4321', zipCode: '02134', 'valToken.1': 'vt-live-1'],
                childApps: []])
        }
        hubGet.register('/installedapp/statusJson/78') { params ->
            JsonOutput.toJson([installedApp: [id: 78], appState: [],
                appSettings: [[name: 'apiKey', type: 'text', value: 'ak-live-1'], [name: 'disarmPin', type: 'text', value: '4321'], [name: 'zipCode', type: 'text', value: '02134'],
                    [name: 'valToken.1', type: 'text', value: 'vt-live-1']]])
        }

        when:
        script._rmBackupRuleSnapshot(78, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        !uploads[0].contains('ak-live-1')
        !uploads[0].contains('4321')
        // Only a Rule Machine rule's valToken.<n> is a token position; this app's is a credential.
        !uploads[0].contains('vt-live-1')
        snap.redactedSettings == ['apiKey', 'disarmPin', 'valToken.1']
        snap.configJson.settings == [zipCode: '02134']

        where:
        toggle << [null, false]
    }

    // A Set Variable "Token" action's position is no credential, so the pre-delete copy a restore uses keeps it.
    def "a Rule Machine pre-delete snapshot keeps a token position in its settings and export"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        String export = JsonOutput.toJson([
            appReplacements: ['42': [appTypeNamespace: 'hubitat', appTypeName: 'Rule-5.1', parentAppInstalledAppId: '28', appLabel: 'Hall']],
            deviceReplacements: [:],
            appData: ['42': [state: [actionList: []], subscriptions: [], appSettings: [[name: 'valToken.1', type: 'number', value: '2']]]]])
        script.metaClass._rmNativeExportForBackup = { Integer id -> [json: export] }
        hubGet.register('/installedapp/configure/json/42') { params ->
            JsonOutput.toJson([app: [id: 42, name: 'Rule-5.1', label: 'Hall', trueLabel: 'Hall', installed: true, appType: [name: 'Rule-5.1', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: [[input: [[name: 'valToken.1', type: 'number', value: '2']]]]],
                settings: ['valToken.1': '2'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/42') { params ->
            JsonOutput.toJson([installedApp: [id: 42], appState: [], appSettings: [[name: 'valToken.1', type: 'number', value: '2']]])
        }

        when:
        script._rmBackupRuleSnapshot(42, 'pre-delete')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        !(snap.redactedSettings ?: []).contains('valToken.1')
        snap.configJson.settings['valToken.1'] == '2'
        new JsonSlurper().parseText(snap.nativeExport).appData['42'].appSettings.find { it.name == 'valToken.1' }.value == '2'
    }

    @spock.lang.Unroll
    def "a password the page prints is masked in the snapshot's page text and the app's state, not in what restore replays (Hide #toggle)"() {
        given:
        settingsMap.redactCredentials = toggle
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/81') { params ->
            JsonOutput.toJson([
                app: [id: 81, name: 'Broker', label: 'Broker', trueLabel: 'Broker', installed: true, appType: [name: 'Broker', namespace: 'someDeveloper']],
                configPage: [name: 'p', sections: [[title: 'Login hunter42x', input: [
                    [name: 'brokerPw', type: 'password', title: 'Password', value: 'hunter42x'],
                    [name: 'note', type: 'text', title: 'Note', description: 'was hunter42x', value: 'plain hunter42x'],
                    [name: 'mode', type: 'enum', options: ['hunter42x', 'b'], value: 'hunter42x']],
                    body: [[element: 'paragraph', description: 'Broker login: hunter42x'], [element: 'href', name: 'hunter42x', url: 'http://h.invalid/?u=hunter42x'],
                        [element: 'label', text: 'Saved hunter42x']]]]],
                settings: [brokerPw: 'hunter42x', note: 'plain hunter42x', mode: 'hunter42x'],
                childApps: []])
        }
        hubGet.register('/installedapp/statusJson/81') { params ->
            JsonOutput.toJson([installedApp: [id: 81], appState: [[name: 'lastLogin', value: 'sent hunter42x'], [name: 'url', value: 'http://u:pw9@h.invalid/?token=t1']],
                eventSubscriptions: [[name: 'login', handler: 'onLogin', data: 'hunter42x']], scheduledJobs: [[handler: 'poll', data: [msg: 'hunter42x']]],
                appSettings: [[name: 'brokerPw', type: 'password', value: 'hunter42x'], [name: 'note', type: 'text', value: 'plain hunter42x'], [name: 'mode', type: 'enum', value: 'hunter42x']]])
        }

        when:
        script._rmBackupRuleSnapshot(81, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])
        def page = snap.configJson.configPage
        String marker = '***redacted (password)***'

        then: "the page's display text reads the marker"
        snap.redactedSettings == ['brokerPw']
        page.sections[0].title == "Login ${marker}".toString()
        page.sections[0].body[0].description == "Broker login: ${marker}".toString()
        page.sections[0].body[1].url == "http://h.invalid/?u=${marker}".toString()
        page.sections[0].body[2].text == "Saved ${marker}".toString()
        page.sections[0].input[1].description == "was ${marker}".toString()

        and: "names, types and choices stay, and so does every setting value restore replays"
        page.sections[0].body[1].name == 'hunter42x'
        page.sections[0].input[2].value == 'hunter42x'
        page.sections[0].input*.name == ['brokerPw', 'note', 'mode']
        snap.configJson.settings == [note: 'plain hunter42x', mode: 'hunter42x']
        snap.statusJson.appSettings.find { it.name == 'note' }.value == 'plain hunter42x'

        and: "another app's stored state is masked too, and only by the dropped value whatever the Hide setting"
        snap.statusJson.appState.find { it.name == 'lastLogin' }.value == "sent ${marker}".toString()
        snap.statusJson.appState.find { it.name == 'url' }.value == 'http://u:pw9@h.invalid/?token=t1'
        snap.statusJson.scheduledJobs[0].data.msg == marker
        snap.statusJson.eventSubscriptions[0] == [name: 'login', handler: 'onLogin', data: marker]

        where:
        toggle << [null, false]
    }

    def "another app's state stored as a map of name to value is masked by the dropped value, under any key"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/87') { params ->
            JsonOutput.toJson([app: [id: 87, name: 'Broker', label: 'Broker', trueLabel: 'Broker', installed: true, appType: [name: 'Broker', namespace: 'someDeveloper']],
                configPage: [name: 'p', sections: [[input: [[name: 'brokerPw', type: 'password', value: 'hunter43y']]]]],
                settings: [brokerPw: 'hunter43y'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/87') { params ->
            JsonOutput.toJson([installedApp: [id: 87], appState: [lastLogin: 'sent hunter43y', session: [user: 'u', pw: 'hunter43y', name: 'hunter43y', id: 'hunter43y'], count: 3],
                appSettings: [[name: 'brokerPw', type: 'password', value: 'hunter43y']]])
        }

        when:
        script._rmBackupRuleSnapshot(87, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        !uploads[0].contains('hunter43y')
        snap.statusJson.appState == [lastLogin: 'sent ***redacted (password)***', session: [user: 'u', pw: '***redacted (password)***', name: '***redacted (password)***', id: '***redacted (password)***'], count: 3]
    }

    def "a Rule Machine rule's stored state is kept as restore replays it"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        script.metaClass._rmNativeExportForBackup = { Integer id -> [skipped: 'not under test'] }
        hubGet.register('/installedapp/configure/json/82') { params ->
            JsonOutput.toJson([app: [id: 82, name: 'Rule-5.1', label: 'R', trueLabel: 'R', installed: true, appType: [name: 'Rule-5.1', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: [[input: [[name: 'apiKey', type: 'text', value: 'ak-live-9']], body: [[element: 'paragraph', description: 'key ak-live-9']]]]],
                settings: [apiKey: 'ak-live-9'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/82') { params ->
            JsonOutput.toJson([installedApp: [id: 82], appState: [[name: 'actions', value: [1: [text: 'GET ak-live-9']]]], appSettings: [[name: 'apiKey', type: 'text', value: 'ak-live-9']]])
        }

        when:
        script._rmBackupRuleSnapshot(82, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        snap.configJson.configPage.sections[0].body[0].description == 'key ***redacted (password)***'
        snap.statusJson.appState[0].value == ['1': [text: 'GET ak-live-9']]
    }

    def "a Button Rule's stored state is kept as restore replays it"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/83') { params ->
            JsonOutput.toJson([app: [id: 83, name: 'Button Rule-5.1', label: 'B', trueLabel: 'B', installed: true, appType: [name: 'Button Rule-5.1', namespace: 'hubitat']],
                configPage: [name: 'selectActions', sections: [[input: [[name: 'apiKey', type: 'text', value: 'ak-live-8']], body: [[element: 'paragraph', description: 'key ak-live-8']]]]],
                settings: [apiKey: 'ak-live-8'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/83') { params ->
            JsonOutput.toJson([installedApp: [id: 83], appState: [[name: 'actions', value: [1: [text: 'GET ak-live-8']]]],
                eventSubscriptions: [[name: 'pushed', data: 'ak-live-8']], appSettings: [[name: 'apiKey', type: 'text', value: 'ak-live-8']]])
        }

        when:
        script._rmBackupRuleSnapshot(83, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        snap.configJson.configPage.sections[0].body[0].description == 'key ***redacted (password)***'
        snap.statusJson.appState[0].value == ['1': [text: 'GET ak-live-8']]
        snap.statusJson.eventSubscriptions[0].data == 'ak-live-8'
    }

    def "a short password is masked as a word in page text, never in an input's schema"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/84') { params ->
            JsonOutput.toJson([app: [id: 84, name: 'Pad', label: 'Pad', trueLabel: 'Pad', installed: true, appType: [name: 'Pad', namespace: 'someDeveloper']],
                configPage: [name: 'mainPage', title: 'Zone 1 of 10', sections: [[input: [
                    [name: 'pw', type: 'password', value: '1'],
                    [name: 'level', type: 'number', title: 'Level', range: '1..100', pattern: '1', defaultValue: '1', multiple: false, required: true],
                    [name: 'zone', type: 'enum', options: ['1', '2'], defaultValue: '1']],
                    body: [[element: 'paragraph', description: 'code 1 set; zone 10 stays']]]]],
                settings: [pw: '1', level: '5'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/84') { params ->
            JsonOutput.toJson([installedApp: [id: 84], appState: [], appSettings: [[name: 'pw', type: 'password', value: '1'], [name: 'level', type: 'number', value: '5']]])
        }

        when:
        script._rmBackupRuleSnapshot(84, 'pre-update')
        def page = new JsonSlurper().parseText(uploads[0]).configJson.configPage

        then:
        page.title == 'Zone ***redacted (password)*** of 10'
        page.sections[0].body[0].description == 'code ***redacted (password)*** set; zone 10 stays'
        page.sections[0].input[1] == [name: 'level', type: 'number', title: 'Level', range: '1..100', pattern: '1', defaultValue: '1', multiple: false, required: true]
        page.sections[0].input[2] == [name: 'zone', type: 'enum', options: ['1', '2'], defaultValue: '1']
    }

    def "a password set on another page, or only defaulted, is masked where this page prints it"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/85') { params ->
            JsonOutput.toJson([app: [id: 85, name: 'Hub', label: 'Hub', trueLabel: 'Hub', installed: true, appType: [name: 'Hub', namespace: 'someDeveloper']],
                configPage: [name: 'mainPage', sections: [[input: [[name: 'pin', type: 'password', defaultValue: 'dflt-77x']],
                    body: [[element: 'paragraph', description: 'sub: subpw-55x, default: dflt-77x']]]]],
                settings: [subPw: 'subpw-55x'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/85') { params ->
            JsonOutput.toJson([installedApp: [id: 85], appState: [], appSettings: [[name: 'subPw', type: 'password', value: 'subpw-55x']]])
        }

        when:
        script._rmBackupRuleSnapshot(85, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        !uploads[0].contains('subpw-55x')
        !uploads[0].contains('dflt-77x')
        snap.redactedSettings == ['pin', 'subPw']
        snap.configJson.configPage.sections[0].body[0].description == 'sub: ***redacted (password)***, default: ***redacted (password)***'
    }

    def "a restore from a masked snapshot replays the same settings and types as one whose page text was not masked"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        Map rawPage = [name: 'mainPage', sections: [[input: [[name: 'brokerPw', type: 'password', value: 'hunter42x'],
                [name: 'note', type: 'text', title: 'Note hunter42x', value: 'plain'], [name: 'level', type: 'number', range: '1..100', defaultValue: '5']],
            body: [[element: 'paragraph', description: 'Broker login: hunter42x']]]]]
        hubGet.register('/installedapp/configure/json/86') { params ->
            JsonOutput.toJson([app: [id: 86, name: 'Broker', label: 'Broker', trueLabel: 'Broker', installed: true, appType: [name: 'Broker', namespace: 'someDeveloper']],
                configPage: rawPage, settings: [brokerPw: 'hunter42x', note: 'plain', level: 7], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/86') { params ->
            JsonOutput.toJson([installedApp: [id: 86], appState: [], appSettings: [[name: 'brokerPw', type: 'password', value: 'hunter42x'],
                [name: 'note', type: 'text', value: 'plain'], [name: 'level', type: 'number', value: 7]]])
        }
        List replays = []
        script.metaClass._rmRejectDisabledAppEdit = { Integer id, String what -> }
        script.metaClass._rmUpdateAppSettings = { Integer id, Map st, Map schema -> replays << [settings: st, schema: schema] }
        script.metaClass._rmSubmitMainPageDone = { Integer id -> [done: true] }

        when:
        script._rmBackupRuleSnapshot(86, 'pre-update')
        Map masked = new JsonSlurper().parseText(uploads[0]) as Map
        Map plain = new JsonSlurper().parseText(uploads[0]) as Map
        Map plainConfig = [configPage: new JsonSlurper().parseText(JsonOutput.toJson(rawPage)), settings: [:]]
        script._rmRedactSnapshotPasswords(plainConfig, null)
        plain.configJson.configPage = plainConfig.configPage
        script._rmRestoreFromBackup([fileName: 'a.json'], masked, true)
        script._rmRestoreFromBackup([fileName: 'b.json'], plain, true)

        then:
        JsonOutput.toJson(masked.configJson.configPage).contains('***redacted (password)***')
        !JsonOutput.toJson(plain.configJson.configPage).contains('***redacted (password)***')
        replays.size() == 2
        replays[0].settings == [note: 'plain', level: 7]
        replays[0].settings == replays[1].settings
        replays[0].schema.collectEntries { k, v -> [(k): v.findAll { key, val -> key != 'title' }] } ==
            replays[1].schema.collectEntries { k, v -> [(k): v.findAll { key, val -> key != 'title' }] }
    }

    def "a snapshot without password settings carries no redactedSettings"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/77') { params ->
            JsonOutput.toJson([app: [id: 77, name: 'Notifier', label: 'A', installed: true, appType: [name: 'Notifier', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: []], settings: [msg: 'hello'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/77') { params -> JsonOutput.toJson([installedApp: [id: 77], appState: [], appSettings: [[name: 'msg', type: 'text', value: 'hello']]]) }

        when:
        script._rmBackupRuleSnapshot(77, 'pre-update')

        then:
        !new JsonSlurper().parseText(uploads[0]).containsKey('redactedSettings')
    }

    def "a native rule export is stored with its password rows nulled"() {
        given:
        String export = JsonOutput.toJson([
            appReplacements: ['42': [appTypeNamespace: 'hubitat', appTypeName: 'Rule-5.1', parentAppInstalledAppId: '28', appLabel: 'Hall']],
            deviceReplacements: [:],
            appData: ['42': [state: [actionList: []], subscriptions: [], appSettings: [
                [name: 'origLabel', type: 'text', value: 'Hall'], [name: 'token', type: 'password', value: 'live-secret'],
                [name: 'apiKey', type: 'text', value: 'ak-live-2'], [name: 'valToken.1', type: 'number', value: '2']]]]])

        when:
        def built = script._rmBuildNativeEditSnapshot(42, 'pre-native-form', export)
        def snap = built.snapshot

        then:
        !snap.nativeExport.contains('live-secret')
        !snap.nativeExport.contains('ak-live-2')
        new JsonSlurper().parseText(snap.nativeExport).appData['42'].appSettings.find { it.name == 'token' }.value == null
        new JsonSlurper().parseText(snap.nativeExport).appData['42'].appSettings.find { it.name == 'apiKey' }.value == null
        snap.redactedSettings.sort() == ['apiKey', 'token']
        !snap.configJson.settings.containsKey('token')
        snap.configJson.settings.origLabel == 'Hall'

        and: "a Set Variable token position is kept, so a restore brings it back"
        new JsonSlurper().parseText(snap.nativeExport).appData['42'].appSettings.find { it.name == 'valToken.1' }.value == '2'

        and: "an export without secrets is stored byte for byte"
        String plain = export.replace('"password"', '"text"').replace('"token"', '"note"').replace('"apiKey"', '"memo"')
        script._rmRedactExportSecrets(plain, [] as Set).is(plain)
    }

    def "a snapshot whose statusJson cannot be read fails closed instead of storing unclassified settings"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << fn }
        hubGet.register('/installedapp/configure/json/78') { params ->
            JsonOutput.toJson([app: [id: 78, name: 'Notifier', label: 'A', installed: true, appType: [name: 'Notifier', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: []], settings: [subPagePassword: 'live-secret'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/78') { params -> throw new RuntimeException('statusJson timed out') }

        when:
        script._rmBackupRuleSnapshot(78, 'pre-update')

        then:
        def failure = thrown(IllegalStateException)
        failure.message == "App 78: its settings could not be read (statusJson timed out), so no snapshot was taken; nothing was changed. " +
            "Retry; or delete it from the hub's Apps page; or turn off pre-edit backups for edits."
        uploads.isEmpty()
    }

    def "a snapshot whose status read returns no settings list says so instead of naming a failure"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << fn }
        hubGet.register('/installedapp/configure/json/78') { params ->
            JsonOutput.toJson([app: [id: 78, name: 'Notifier', label: 'A', installed: true, appType: [name: 'Notifier', namespace: 'hubitat']],
                configPage: [name: 'mainPage', sections: []], settings: [subPagePassword: 'live-secret'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/78') { params -> JsonOutput.toJson([installedApp: [id: 78]]) }

        when:
        script._rmBackupRuleSnapshot(78, 'pre-update')

        then:
        def failure = thrown(IllegalStateException)
        failure.message == "App 78: its settings could not be read (its status read returned no settings list), so no snapshot was taken; nothing was changed. " +
            "Retry; or delete it from the hub's Apps page; or turn off pre-edit backups for edits."
        uploads.isEmpty()
    }

    def "a user or community app is snapshotted under its own type, not as a Rule Machine rule"() {
        given:
        List uploads = []
        script.metaClass.uploadHubFile = { String fn, byte[] b -> uploads << new String(b, 'UTF-8') }
        hubGet.register('/installedapp/configure/json/79') { params ->
            JsonOutput.toJson([app: [id: 79, name: 'BAT555 Stateful Wizard', label: 'W', installed: true, appType: [name: 'BAT555 Stateful Wizard', namespace: 'someDeveloper']],
                configPage: [name: 'mainPage', sections: []], settings: [count: '1'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/79') { params -> JsonOutput.toJson([installedApp: [id: 79], appState: [], appSettings: [[name: 'count', type: 'number', value: '1']]]) }

        when:
        script._rmBackupRuleSnapshot(79, 'pre-update')
        def snap = new JsonSlurper().parseText(uploads[0])

        then:
        snap.appType == 'app'
        snap.appTypeName == 'BAT555 Stateful Wizard'
        !snap.containsKey('nativeExport')
    }

    def "a snapshot taken for a page renders that page, not the app's main page"() {
        given:
        script.metaClass.uploadHubFile = { String fn, byte[] b -> }
        hubGet.register('/installedapp/configure/json/80/subPage') { params ->
            JsonOutput.toJson([app: [id: 80, name: 'Wizard', label: 'W', installed: true, appType: [name: 'Wizard', namespace: 'someDeveloper']],
                configPage: [name: 'subPage', sections: []], settings: [step: '3'], childApps: []])
        }
        hubGet.register('/installedapp/statusJson/80') { params -> JsonOutput.toJson([installedApp: [id: 80], appState: [], appSettings: [[name: 'step', type: 'number', value: '3']]]) }

        when:
        def backup = script._rmBackupBeforeEdit(80, 'pre-native-form', 'subPage')

        then:
        backup.backupKey
        hubGet.calls*.path.contains('/installedapp/configure/json/80/subPage')
        !hubGet.calls*.path.contains('/installedapp/configure/json/80')
    }
}
