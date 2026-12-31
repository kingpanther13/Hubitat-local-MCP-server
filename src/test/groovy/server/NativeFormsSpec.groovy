package server

import groovy.json.JsonOutput
import spock.lang.Shared
import spock.lang.Unroll
import support.TestChildApp
import support.ToolSpecBase

class NativeFormsSpec extends ToolSpecBase {
    @Shared TestChildApp serverApp = new TestChildApp(id: 1L, label: 'MCP')
    Map model
    List calls
    List replies
    List statusReads
    def statusSettings
    List devices

    void setupSpec() {
        appExecutor.getApp() >> serverApp
    }

    void setup() {
        script.callerClient = null
        calls = []
        replies = []
        statusReads = []
        statusSettings = []
        devices = [[id: 7, label: 'Fixture one'], [id: 8, label: 'Fixture two']]
        model = [
            app: [id: 42, version: 4], formAction: 'update', pageBreadcrumbs: '%5B%22main%22%5D',
            paramsForPage: [row: 3, text: 'a+b & c'], cancelButton: true, doneButton: true,
            settings: [enabled: false, count: 0, credential: 'private-password', devices: ['7': 'Fixture one']],
            configPage: [name: 'edit', title: 'Edit', sections: [[input: [
                [element: 'input', name: 'enabled', type: 'bool', title: 'Enabled'],
                [element: 'input', name: 'count', type: 'number', title: 'Count', range: '0..10'],
                [element: 'input', name: 'credential', type: 'password'],
                [element: 'input', name: 'selection', type: 'enum', multiple: true, options: [['a': 'Alpha'], ['b': 'Beta']]],
                [element: 'input', name: 'devices', type: 'capability.switch', multiple: true, ignoreDevices: ['8']],
                [element: 'input', name: 'sensor', type: 'capability.temperatureMeasurement', multiple: false],
                [element: 'input', name: 'text', type: 'text'],
                [element: 'input', name: 'apply', type: 'button', title: 'Apply', state: 'clicked', submitOnChange: true],
                [element: 'href', name: 'advance', page: 'next', title: 'Next page', params: [row: 5, operation: 'edit']]
            ]]]]
        ]
        settingsMap.enableMandatoryBPS = false
        // Snapshot behavior has dedicated NativeRuleEditBackupSpec coverage.
        settingsMap.backupBeforeRuleEdits = false
        stateMap.lastBackupTimestamp = 1234567890000L
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat'], disabled: false] }
        ['NATIVE_FORM_CONTEXTS', 'NATIVE_FORM_BUSY', 'NATIVE_FORM_OVERSIZED'].each { name ->
            def field = script.class.getDeclaredField(name)
            field.accessible = true
            field.get(null).clear()
        }
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path, query: query]
            if (path == '/installedapp/statusJson/42') return JsonOutput.toJson([installedApp: statusReads ? statusReads.remove(0) : model.app, appSettings: statusSettings instanceof Closure ? statusSettings() : statusSettings])
            JsonOutput.toJson(path == '/device/listJson' ? devices : model)
        }
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, int timeout = 420, boolean retry = false ->
            calls << [path: path, body: decodeForm(encoded)]
            if (!replies.empty) { def reply = replies.remove(0); return reply instanceof Closure ? reply.call() : reply }
            [status: 200, data: JsonOutput.toJson(path == '/installedapp/btn' ? [status: 'success'] : model)]
        }
    }

    void cleanup() { script.callerClient = null }

    private Map cachedContexts() {
        def field = script.class.getDeclaredField('NATIVE_FORM_CONTEXTS')
        field.accessible = true
        field.get(null) as Map
    }

    private Map busyContexts() {
        def field = script.class.getDeclaredField('NATIVE_FORM_BUSY')
        field.accessible = true
        field.get(null) as Map
    }

    private static Map decodeForm(String encoded) {
        encoded.split('&').collectEntries { part ->
            List pair = part.split('=', 2).toList()
            [(URLDecoder.decode(pair[0], 'UTF-8')): URLDecoder.decode(pair.size() > 1 ? pair[1] : '', 'UTF-8')]
        }
    }

    private Map open() {
        script.toolCallAppForm([appId: 42, steps: [[kind: 'open']], confirm: true])
    }

    private Map submit(Map fields = [:], String activate = null, String page = 'edit') {
        Map step = [kind: 'submit', expectPage: page, fields: fields]
        if (activate != null) step.activate = activate
        script.toolCallAppForm([appId: 42, steps: [step], confirm: true])
    }

    def 'open returns native metadata and false zero values without exposing passwords or fetching devices'() {
        when:
        def result = open()
        then:
        result.success
        result.page.name == 'edit'
        result.fields.find { it.name == 'enabled' }.value == false
        result.fields.find { it.name == 'count' }.value == 0
        result.fields.find { it.name == 'devices' }.value == ['7']
        result.fields.find { it.name == 'selection' }.options == [[value: 'a', label: 'Alpha'], [value: 'b', label: 'Beta']]
        result.fields.find { it.name == 'credential' }.redacted
        !JsonOutput.toJson(result).contains('private-password')
        calls*.path == ['/installedapp/configure/json/42']
        atomicStateMap.values().every { !it?.toString()?.contains('private-password') }
    }

    // The hub's own rows: ids and names of deleted devices, by the picker that still stores them.
    private void missing(String... ids) {
        if (ids) model.missingDeviceSelections = ids.collect { [deviceId: it, inputName: 'devices', displayName: "Gone &amp; ${it}".toString()] }
        else model.remove('missingDeviceSelections')
    }

    private Map removal(Map removals, String activate = null, Map fields = null) {
        script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'edit', removeMissingDevices: removals] +
            (activate ? [activate: activate] : [:]) + (fields ? [fields: fields] : [:])]])
    }

    def 'a device field lists the deleted devices it still holds, and only then'() {
        given:
        missing('552', '553')
        model.missingDeviceSelections << [deviceId: '9', inputName: 'onAnotherPage', displayName: 'Elsewhere']
        when:
        def result = open()
        then:
        result.fields.find { it.name == 'devices' }.missingDevices == [[id: '552', label: 'Gone & 552'], [id: '553', label: 'Gone & 553']]
        result.fields.findAll { it.containsKey('missingDevices') }*.name == ['devices']
        when:
        missing()
        then:
        !open().fields.any { it.containsKey('missingDevices') }
    }

    def 'removing a missing device posts its id beside the devices that stay'() {
        given:
        missing('552', '553')
        open()
        replies << { -> missing('553'); [status: 200, data: JsonOutput.toJson(model)] }
        when:
        def result = removal([devices: ['552']])
        def body = calls.findAll { it.body }.last().body
        then:
        result.success
        body['removeMissingDevices[devices]'] == '552'
        body['settings[devices]'] == '7'
        body['devices.type'] == 'capability.switch'
        body['devices.multiple'] == 'true'
        result.fields.find { it.name == 'devices' }.missingDevices*.id == ['553']
    }

    def 'a value given for the same field is posted instead of the stored devices'() {
        given:
        missing('552', '553')
        open()
        replies << { -> missing(); [status: 200, data: JsonOutput.toJson(model)] }
        when:
        def result = removal([devices: [552, '553']], null, [devices: []])
        def body = calls.findAll { it.body }.last().body
        then:
        result.success
        body['removeMissingDevices[devices]'] == '552,553'
        body['settings[devices]'] == ''
    }

    def 'a removal the hub did not keep is a failure, also when the submit closed the form'() {
        given:
        missing('552')
        open()
        if (closes) replies << [status: 200, data: JsonOutput.toJson([location: '/installedapp/list'])]
        when:
        def result = removal([devices: ['552']], closes ? '_action_update|Done|' : null)
        then:
        !result.success
        result.error.contains('552 in devices')
        where:
        closes << [false, true]
    }

    def 'a removal submitted with Done is checked by reading the app again'() {
        given:
        missing('552')
        open()
        replies << { -> missing(); [status: 200, data: JsonOutput.toJson([location: '/installedapp/list'])] }
        when:
        def result = removal([devices: ['552']], '_action_update|Done|')
        then:
        result.success
        calls.last().path == '/installedapp/configure/json/42'
    }

    def 'a removal the page does not offer is refused before anything is posted'() {
        given:
        missing('552')
        open()
        when:
        def result = null
        String message
        try { result = removal(removals, activate); message = result.error } catch (IllegalArgumentException refused) { message = refused.message }
        then:
        !result?.success
        message.contains(expected)
        !calls.any { it.body }
        where:
        removals              | activate                    || expected
        [devices: ['7']]      | null                        || 'does not list 7'
        [sensor: ['552']]     | null                        || 'sensor is not a field with missingDevices'
        [absent: ['552']]     | null                        || 'absent is not a field with missingDevices'
        [devices: ['552']]    | '_action_update|Cancel|'    || 'does not save the page'
        [devices: []]         | null                        || 'maps a field name'
        [devices: '552']      | null                        || 'maps a field name'
        [devices: ['x']]      | null                        || 'maps a field name'
        [:]                   | null                        || 'maps a field name'
    }

    def 'batched field submission uses native wire encoding and keeps navigation parameters'() {
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'open'],
            [kind: 'submit', expectPage: 'edit', fields: [enabled: false, count: 0, selection: ['a', 'b'], devices: ['7'], text: 'a+b & <b>text</b>']]
        ]])
        then:
        result.success
        calls*.path == ['/installedapp/configure/json/42', '/device/listJson', '/installedapp/update/json']
        calls[1].query == [capability: 'capability.switch']
        calls[2].body['settings[enabled]'] == 'false'
        calls[2].body['settings[count]'] == '0'
        calls[2].body['settings[selection]'] == '["a","b"]'
        calls[2].body['settings[devices]'] == '7'
        calls[2].body['settings[text]'] == 'a+b & text'
        calls[2].body['devices.multiple'] == 'true'
        calls[2].body['devices.type'] == 'capability.switch'
        calls[2].body.currentPage == 'edit'
        calls[2].body.pageBreadcrumbs == '%5B%22main%22%5D'
        calls[2].body.paramsForPage == URLEncoder.encode(JsonOutput.toJson(model.paramsForPage), 'UTF-8')
        !calls[2].body.containsKey('settings[credential]')
    }

    def 'every type the page declares is a field; the page treats menu, file-text and download-text specially'() {
        given:
        model.configPage.sections[0].input += [
            [element: 'input', name: 'onDate', type: 'date'],
            [element: 'input', name: 'mail', type: 'email'],
            [element: 'input', name: 'phone', type: 'phone'],
            [element: 'input', name: 'hubPick', type: 'hub'],
            [element: 'input', name: 'pick', type: 'menu', options: [['x': 'Ex'], ['y': 'Why']]],
            [element: 'input', name: 'import', type: 'file-text'],
            [element: 'input', name: 'export', type: 'download-text', title: 'Download', filename: 'rule.json', filecontent: '{"a":1}']
        ]
        when:
        def opened = open()
        then:
        opened.success
        opened.unsupported.every { !it.startsWith('Input type') }
        ['onDate', 'mail', 'phone', 'hubPick', 'pick', 'import'].every { name -> opened.fields.find { it.name == name }.supported }
        opened.fields.find { it.name == 'pick' }.submitOnChange
        def exportField = opened.fields.find { it.name == 'export' }
        !exportField.supported
        exportField.filename == 'rule.json'
        exportField.value == '{"a":1}'

        when:
        calls.clear()
        def result = submit([onDate: '2026-11-10', mail: 'a@b.c', phone: '555', hubPick: 'Main', import: '<x>keep</x>'])
        then:
        result.success
        calls*.path == ['/installedapp/update/json']
        calls[0].body['settings[onDate]'] == '2026-11-10'
        calls[0].body['onDate.type'] == 'date'
        calls[0].body['settings[mail]'] == 'a@b.c'
        calls[0].body['settings[hubPick]'] == 'Main'
        calls[0].body['settings[import]'] == '<x>keep</x>'
        !calls[0].body.containsKey('settings[export]')

        when:
        assert open().success
        calls.clear()
        result = submit([pick: 'y'])
        then:
        result.success
        calls[0].body['settings[pick]'] == 'y'
    }

    def 'navigation runs the page form checks on posted and stored values; a plain submit does not'() {
        given:
        model.settings.count = 11
        model.configPage.sections[0].input += [
            [element: 'input', name: 'zip', type: 'text', pattern: '[0-9]{5}'],
            [element: 'input', name: 'pick', type: 'menu', required: true, options: [['x': 'Ex']]],
            [element: 'input', name: 'import', type: 'file-text', required: true]
        ]
        assert open().success
        calls.clear()

        when: 'a field submit saves a value the page would not navigate with, as the browser does'
        def saved = submit([zip: 'abc'])
        then:
        saved.success
        calls*.path == ['/installedapp/update/json']

        when: 'Done is refused for the posted pattern miss and the stored number out of range; hidden menu and file-text inputs are not checked'
        assert open().success
        calls.clear()
        def done = submit([zip: 'abc'], '_action_update|Done|')
        then:
        !done.success
        done.error.contains("zip: 'abc' does not match the required format")
        done.error.contains("count: 11 is above the maximum 10")
        !done.error.contains('pick') && !done.error.contains('import')
        calls.empty

        when: 'valid values navigate'
        model.settings.count = 10
        assert open().success
        calls.clear()
        def fixed = submit([zip: '12345'], '_action_update|Done|')
        then:
        fixed.success
        calls.find { it.path == '/installedapp/update/json' }.body._action_update == 'Done'
    }

    def 'navigation re-checks stored values whatever the redaction setting, keeps only the verdict, and ignores a textarea pattern'() {
        given:
        settingsMap.redactCredentials = redact
        model.settings.count = 11
        model.settings.alarmCodeMail = 'stored-secret'
        model.settings.notes = 'abc'
        model.configPage.sections[0].input += [
            [element: 'input', name: 'alarmCodeMail', type: 'text', pattern: '[0-9]+'],
            [element: 'input', name: 'notes', type: 'textarea', pattern: '[0-9]+']
        ]
        assert open().success
        def cached = JsonOutput.toJson(cachedContexts())
        calls.clear()

        when:
        def done = submit([:], '_action_update|Done|')

        then:
        !done.success
        done.error.contains('count: 11 is above the maximum 10')
        done.error.contains('alarmCodeMail: \'***redacted (password)***\' does not match the required format')
        !done.error.contains('stored-secret') && !done.error.contains('notes')
        !cached.contains('stored-secret') && !cached.contains('"abc"')
        calls.empty

        where:
        redact << [true, false]
    }

    @Unroll
    def 'native #type value #value is refused before the request'() {
        given:
        model.configPage.sections[0].input += [
            [element: 'input', name: 'onDate', type: 'date'],
            [element: 'input', name: 'pick', type: 'menu', options: [['x': 'Ex']]],
            [element: 'input', name: 'export', type: 'download-text', filename: 'rule.json', filecontent: 'data']
        ]
        assert open().success
        calls.clear()
        when:
        def result = submit([(name): value])
        then:
        !result.success
        calls.empty
        where:
        type            | name     | value
        'date'          | 'onDate' | '2026-13-01'
        'date'          | 'onDate' | '10/11/2026'
        'date'          | 'onDate' | 20261110
        'menu'          | 'pick'   | 'z'
        'download-text' | 'export' | 'other'
    }

    @Unroll
    def 'invalid field patch #fields is rejected before mutation'() {
        given:
        assert open().success
        calls.clear()
        when:
        def result = submit(fields)
        then:
        !result.success
        !result.partial
        !calls.any { it.path == '/installedapp/update/json' || it.path == '/installedapp/btn' }
        where:
        fields << [[selection: ['invalid']], [selection: 'a'], [sensor: ['7']], [enabled: 'true'], [count: 'not numeric'], [unknown: 'value'], [devices: ['8']]]
    }

    // Live (C-7): Rule Machine's action editor draws Cancel and Done as two buttons both named actionDone.
    def 'buttons that differ only in title are one control carrying both titles, and pressing it posts once'() {
        given:
        ['Cancel editing Action', 'Done editing Action'].each { model.configPage.sections[0].input << [element: 'input', name: 'actionDone', type: 'button', title: it] }
        2.times { model.configPage.sections[0].input << [element: 'input', name: 'toggle', type: 'button', title: 'On / Off'] }
        when:
        def opened = open()
        def control = allControls(opened).findAll { it.name == 'actionDone' }
        calls.clear()
        def pressed = submit([:], control[0].controlId)
        then:
        opened.success
        control*.title == ['Cancel editing Action / Done editing Action']
        allControls(opened).findAll { it.name == 'toggle' }*.title == ['On / Off']
        pressed.success
        calls.count { it.path == '/installedapp/btn' } == 1
    }

    def 'two buttons of one name that do different things are still refused as ambiguous'() {
        given:
        model.configPage.sections[0].input << [element: 'input', name: 'apply', type: 'button', title: 'Apply', state: 'clicked', submitOnChange: false]
        when:
        def result = open()
        then:
        !result.success
        result.error.contains('ambiguous controls')
    }

    def 'page guard and incomplete control ID fail before callbacks'() {
        given:
        assert open().success
        calls.clear()
        when:
        def mismatch = submit([count: 1], null, 'other')
        def ambiguous = submit([:], '_action_update')
        then:
        !mismatch.success
        !mismatch.partial
        !ambiguous.success
        !ambiguous.partial
        calls.empty
    }

    def 'structured button uses native state attribute then posts current field patch'() {
        given:
        assert open().success
        calls.clear()
        when:
        def result = submit([count: 3], 'apply||clicked')
        then:
        result.success
        calls*.path == ['/installedapp/btn', '/installedapp/update/json']
        calls[0].body == [id: '42', name: 'apply', stateAttribute: 'clicked', 'settings[apply]': 'clicked', 'apply.type': 'button']
        !calls[0].body.containsKey('settings[count]')
        calls[1].body['settings[count]'] == '3'
    }

    def 'one button shown under two titles is one control, and pressing it posts the one request both send'() {
        given: 'Rule Machine shows actionDone as both Cancel and Done editing an action, listed in input and again in body'
        List done = [[element: 'input', name: 'actionDone', type: 'button', title: 'Cancel editing Action'],
                     [element: 'input', name: 'actionDone', type: 'button', title: 'Done editing Action'],
                     [element: 'input', name: 'toggleIt', type: 'button', title: 'On / Off']]
        model.configPage.sections[0].input += done
        model.configPage.sections[0].body = done.collect { it.clone() }
        when:
        def opened = open()
        calls.clear()
        def result = submit([:], 'actionDone||')
        then:
        opened.success
        allControls(opened).findAll { it.name == 'actionDone' }*.title == ['Cancel editing Action / Done editing Action']
        allControls(opened).findAll { it.name == 'toggleIt' }*.title == ['On / Off']
        result.success
        calls*.path == ['/installedapp/btn', '/installedapp/configure/json/42/main/edit']
        calls[0].body == [id: '42', name: 'actionDone', 'settings[actionDone]': 'clicked', 'actionDone.type': 'button']
    }

    def 'one button name whose copies post different requests is still refused as ambiguous'() {
        given:
        model.configPage.sections[0].input += [[element: 'input', name: 'actionDone', type: 'button', title: 'Cancel'],
                                               [element: 'input', name: 'actionDone', type: 'button', title: 'Done', submitOnChange: true]]
        when:
        def opened = open()
        then:
        !opened.success
        opened.toString().contains('ambiguous controls')
    }

    def 'native paragraph buttonLink is discoverable and preserves hidden native name and state attribute'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: """<div class='form-group'><input type='hidden' name='choose42.type' value='button'></div><div><a href='#' class='submitOnChange' onclick='buttonClick(this); return false;' data-stateAttribute='choice' aria-label='Choose &amp; continue'>Choose</a><input type='hidden' name='settings[choose42]' value=''></div>"""]
        when:
        def opened = open()
        def result = submit([:], 'choose42||choice')
        then:
        opened.success
        allControls(opened).find { it.name == 'choose42' }.title == 'Choose & continue'
        result.success
        calls[-2].path == '/installedapp/btn'
        calls[-2].body.name == 'choose42'
        calls[-2].body.stateAttribute == 'choice'
        calls[-1].path == '/installedapp/update/json'
    }

    def 'href uses returned native name encoded params and current breadcrumbs'() {
        given:
        def opened = open()
        def href = allControls(opened).find { it.kind == 'href' }
        calls.clear()
        when:
        def result = submit([count: 2], href.controlId)
        then:
        result.success
        calls.size() == 1
        calls[0].body.containsKey('_action_href_advance|next|9')
        calls[0].body['params_for_action_href_advance|next|9'] == URLEncoder.encode(JsonOutput.toJson([row: 5, operation: 'edit']), 'UTF-8')
        calls[0].body.pageBreadcrumbs == '%5B%22main%22%5D'
    }

    def 'same native button name with different state attributes has distinct executable control IDs'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title:
            "<div><input type='hidden' name='Counter.type' value='button'></div><div><a href='#' class='submitOnChange' onclick='buttonClick(this); return false;' data-stateAttribute='editGV' title='Edit Counter'><i>edit</i></a><input type='hidden' name='settings[Counter]' value=''></div>" +
            "<div><input type='hidden' name='Counter.type' value='button'></div><div><a href='#' class='submitOnChange' onclick='buttonClick(this); return false;' data-stateAttribute='deleteGV' title='Delete Counter'><i>delete</i></a><input type='hidden' name='settings[Counter]' value=''></div>"]
        when:
        def opened = open()
        def controls = allControls(opened).findAll { it.name == 'Counter' }
        def result = submit([:], controls.find { it.title == 'Edit Counter' }.controlId)
        then:
        opened.success
        controls.size() == 2
        controls*.controlId.unique().size() == 2
        result.success
        calls[-2].body.name == 'Counter'
        calls[-2].body.stateAttribute == 'editGV'
    }

    def 'device options expand only on request with native capability and ignored IDs'() {
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'open']], optionsFor: ['devices'], confirm: true])
        then:
        result.success
        result.fields.find { it.name == 'devices' }.options == [[value: '7', label: 'Fixture one']]
        calls*.path == ['/installedapp/configure/json/42', '/device/listJson']
        calls[1].query.capability == 'capability.switch'
    }

    def 'unsupported browser behavior is explicit and cannot activate arbitrary controls'() {
        given:
        model.configPage.sections[0].input += [
            [element: 'href', title: 'External', url: 'https://example.invalid/setup'],
            [element: 'paragraph', title: '<script>custom()</script><button onclick="custom()">Custom</button>'],
            [element: 'input', name: 'export', type: 'download-text', title: 'Download', filename: 'rule.json', filecontent: '{"a":1}']
        ]
        when:
        def opened = open()
        calls.clear()
        def result = submit([:], 'custom')
        then:
        opened.success
        opened.unsupported.contains([label: 'External', reason: 'This link opens in a browser.'])
        opened.unsupported*.reason.contains('The page has a script that only runs in a browser.')
        opened.fields.find { it.name == 'export' }.supported == false
        !result.success
        !result.partial
        calls.empty
    }

    def 'lost callback response is uncertain and invalidates context without replay'() {
        given:
        assert open().success
        calls.clear()
        replies << [status: 200, data: null]
        when:
        def result = submit([:], 'apply||clicked')
        def retry = submit([:], 'apply||clicked')
        then:
        !result.success
        result.partial
        result.reopenRequired
        !retry.success
        !retry.partial
        calls*.path == ['/installedapp/btn']
    }

    def 'batch stops at unavailable future fields and reports completed steps truthfully'() {
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'open'], [kind: 'submit', expectPage: 'edit', fields: [count: 2]],
            [kind: 'submit', expectPage: 'edit', fields: [future: 'unknown']],
            [kind: 'submit', expectPage: 'edit', activate: 'apply||clicked']
        ]])
        then:
        !result.success
        result.partial
        result.completed.size() == 2
        result.remainingSteps == 2
        calls*.path == ['/installedapp/configure/json/42', '/installedapp/update/json']
    }

    def 'a closed reply that fits comes back as is, and one over the limit keeps its label and navigation keys with the defaults as counts'() {
        given:
        Map small = [success: true, appId: 42, completed: [[kind: 'submit', navigationEnded: true]], closed: true]
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        Map large = [success: false, appId: 42, completed: [[kind: 'submit', navigationEnded: true]], closed: true, createdAppId: 77,
            labelRestored: true, note: 'label put back', fieldsNotLanded: ['label'], error: 'label lost',
            defaultsNotPosted: rejected]
        when:
        def fitted = script._nfFitPageless(large, 'appId')
        then:
        script._nfFitPageless(small, 'appId').is(small)
        fitted.defaultsNotPostedCount == 400 && !fitted.containsKey('defaultsNotPosted') && !fitted.containsKey('responseLimitNote')
        fitted.subMap(['createdAppId', 'labelRestored', 'note', 'fieldsNotLanded', 'error']) ==
            [createdAppId: 77, labelRestored: true, note: 'label put back', fieldsNotLanded: ['label'], error: 'label lost']
    }

    def 'the last-resort reply keeps the label result and the defaults counts'() {
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, completed: [[kind: 'submit', navigationEnded: true]], closed: true,
            labelRestored: true, fieldsNotLanded: ['label'], error: 'label lost', defaultsNotPosted: [[name: 'x', reason: 'r']],
            backup: [backupKey: 'k', detail: 'B' * 150000]], 'appId')
        then:
        reply.responseLimitNote.contains('only the kind of each step')
        reply.fieldsNotLanded == ['label'] && reply.labelRestored == true && reply.defaultsNotPostedCount == 1
    }

    def 'a kept page whose reply would pass the limit is fitted, and its kept context still takes the next submit'() {
        given:
        script.metaClass._toolResultEnvelopeBytes = { Map r -> r.containsKey('responseLimitNote') ? 100 : 200000 }
        when:
        def opened = open()
        then:
        opened.success
        opened.containsKey('responseLimitNote') && !opened.containsKey('oversizedNote') && !opened.containsKey('closed')
        opened.page.name == 'edit'
        when:
        script.metaClass._toolResultEnvelopeBytes = { Map r -> 100 }
        def next = submit([count: 3])
        then:
        next.success
        next.completed == [[kind: 'submit', page: 'edit']]
    }

    def 'an ordinary kept-page reply that cannot be measured is returned unchanged, not turned into an error'() {
        given:
        script.metaClass._toolResultEnvelopeBytes = { Map r -> throw new IllegalStateException('unmeasurable') }
        when:
        def opened = open()
        then:
        opened.success
        opened.page.name == 'edit' && !opened.containsKey('responseLimitNote')
    }

    def 'a kept page reply counts its defaults first, then compacts the page, keeping fields and controls'() {
        given:
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        Map page = [success: true, appId: 42, completed: [[kind: 'submit', page: 'edit']], page: [name: 'edit', title: 'Edit'],
            fields: [[name: 'f1', title: 'F1', type: 'text', description: 'd']], controls: [[controlId: 'b||', title: 'B', kind: 'button', submitOnChange: true]],
            messages: ['m'], unsupported: []]
        Map described = page + [fields: (0..<300).collect { [name: "f${it}".toString(), title: 'F', type: 'text', description: 'D' * 400] }]
        when:
        def counted = script._nfFitRetained(page + [defaultsNotPosted: rejected], 'appId', [])
        def compacted = script._nfFitRetained(described, 'appId', [])
        then:
        script._nfFitRetained(page, 'appId', []).is(page)
        counted.defaultsNotPostedCount == 400 && counted.fields == page.fields && counted.controls == page.controls
        counted.responseLimitNote.contains('defaults reports as counts') && !counted.containsKey('oversizedNote')
        compacted.compact == true && compacted.fields.size() == 300 && compacted.fields.every { !it.containsKey('description') }
        compacted.responseLimitNote.contains('compact form')
    }

    def 'a kept page whose messages alone overflow drops just the messages, keeping its fields whole'() {
        when:
        def reply = script._nfFitRetained([success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit', title: 'Edit'],
            fields: [[name: 'devices', title: 'Devices', type: 'capability.switch', description: 'd', options: (1..40).collect { [value: "${it}".toString(), label: "D${it}".toString()] }]],
            controls: [[controlId: 'b||', title: 'B', kind: 'button', submitOnChange: true]], messages: ['"' * 30000], unsupported: []], 'appId', ['devices'])
        then:
        !reply.containsKey('messages') && !reply.containsKey('compact')
        reply.fields[0].options.size() == 40 && reply.fields[0].description == 'd'
        reply.controls == [[controlId: 'b||', title: 'B', kind: 'button', submitOnChange: true]]
        reply.responseLimitNote.endsWith("leaves out the page's messages.")
    }

    def 'an oversized page reply that cannot be measured gives the last-resort reply, which reaches the client'() {
        given:
        addButtons(260)
        script.metaClass._toolResultEnvelopeBytes = { Map r -> throw new IllegalStateException('unmeasurable') }
        when:
        def result = open()
        def received = rendered(result)
        then:
        result.success && result.completed == [[kind: 'open', retained: false]] && result.page == [name: 'edit']
        result.compact == true && result.notRetained && result.responseLimitNote.contains('in one call')
        !result.containsKey('controls') && result.responseLimitNote.startsWith('This reply could not be fitted')
        !received.responseTooLarge && received.completed.size() == 1
    }

    def 'the last-resort reply keeps the page name, and leaves out a page name or backup key too long to use'() {
        given:
        Map reply = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], fields: [], messages: [], unsupported: [], oversizedNote: 'N', controls: [[controlId: 'c', title: 'T']]]
        when:
        def named = script._nfFitReply(reply + [page: [name: 'edit'], backup: [backupKey: 'k', detail: 'B' * 150000]], 'appId')
        def unnamed = script._nfFitReply(reply + [page: [name: 'p' * 201], backup: [backupKey: 'k' * 201, detail: 'B' * 150000]], 'appId')
        then:
        named.page == [name: 'edit'] && named.backup == [backupKey: 'k']
        named.responseLimitNote.contains('the kind of each step that ran, the page name and backup key when short')
        !unnamed.containsKey('page') && !unnamed.containsKey('backup')
        unnamed.completed == [[kind: 'open', retained: false]]
    }

    def 'a kept-page reply that fails while being fitted, after it measured too large, gives the last-resort reply'() {
        given:
        int calls = 0
        script.metaClass._toolResultEnvelopeBytes = { Map r -> if (calls++ == 0) return 200000; throw new IllegalStateException('unmeasurable') }
        Map page = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit'], fields: [], controls: [],
            messages: ['m'], unsupported: []]
        when:
        def reply = script._nfFitRetained(page, 'appId', [])
        then:
        reply.responseLimitNote.startsWith('This reply could not be fitted') && reply.page == [name: 'edit'] && reply.completed == [[kind: 'open']]
    }

    def 'with access tokens hidden, a kept-page reply that fits comes back with the same content and no extra keys'() {
        given:
        settingsMap.redactAccessTokens = true
        Map page = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit'], fields: [], controls: [], messages: ['m'], unsupported: []]
        expect:
        script._nfFitRetained(page, 'appId', []) == page
    }

    def 'a kept page too large even in compact form takes the oversized steps with responseLimitNote and no one-call advice'() {
        when:
        def reply = script._nfFitRetained([success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit', title: 'Edit'],
            fields: [], messages: [], unsupported: [],
            controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: 'T' * 400, kind: 'button', submitOnChange: true] }], 'appId', [])
        then:
        reply.controls.size() == 300 && allControls(reply).every { it.title.length() == 63 }
        reply.responseLimitNote.startsWith('This page is kept for the next call.')
        !reply.containsKey('oversizedNote') && !reply.responseLimitNote.contains('in one call')
    }

    def 'a fitter measures after hiding access tokens, so short tokens that grow when hidden cannot push the reply over'() {
        given:
        settingsMap.redactAccessTokens = true
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], fields: [], unsupported: [], oversizedNote: 'N',
            messages: ['access_token=x ' * 2000], controls: (0..<300).collect { [controlId: "c${it}||".toString(), title: 'T' * 60, kind: 'href'] }]
        expect:
        script._toolResultEnvelopeBytes(result) < script._responseSizeLimitBytes() - 2048
        when:
        def reply = script._nfFitReply(result, 'appId')
        then:
        reply.messages.size() == 1 && reply.messages[0].contains('characters cut to fit the response limit')
        script._toolResultEnvelopeBytes(script._redactAccessTokens(reply)) <= script._responseSizeLimitBytes() - 2048
    }

    @Unroll
    def 'arbitrary browser script remains unsupported: #html'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', description: html]
        when:
        def result = open()
        then:
        result.success
        !result.closed
        result.unsupported*.reason.contains('The page has a script that only runs in a browser.')
        calls*.path == ['/installedapp/configure/json/42']
        where:
        html << [
            "<script>{window.open('https://example.invalid/installedapp/configure/43/selectActions?resetScroll=true', '_self')}</script>",
            "<script>{window.open('/installedapp/configure/43/selectActions?resetScroll=true', '_blank')}</script>",
            "<script>{window.open('/installedapp/configure/43/selectActions?resetScroll=true', '_self');custom()}</script>",
            "<script>{window.open('/installedapp/configure/43/selectActions?other=true', '_self')}</script>"
        ]
    }

    def 'native terminal response closes context and never follows its redirect'() {
        given:
        assert open().success
        calls.clear()
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', location: '/installedapp/list'])]
        when:
        def result = submit([:], '_action_update|Done|')
        then:
        result.success
        result.closed
        calls*.path == ['/installedapp/update/json']
        calls[0].body._action_update == 'Done'
    }

    def 'native child creation uses the returned parent control and verifies child identity'() {
        given:
        model.configPage.sections[0].input << [element: 'app', name: 'children', namespace: 'hubitat',
                                               appName: 'Example Child', appId: 42, title: 'Create child']
        def opened = open()
        def control = allControls(opened).find { it.kind == 'create_child' }
        calls.clear()
        script.metaClass.hubInternalGetRaw = { String path ->
            calls << [path: path]
            [status: 302, location: 'Location: http://127.0.0.1:8080/installedapp/configure/43']
        }
        script.metaClass.getAppByAppId = { Long id ->
            [id: id, parentAppId: id == 43L ? 42 : null, disabled: false,
             appType: [namespace: 'hubitat', name: id == 43L ? 'Example Child' : 'Example Parent']]
        }
        when:
        def result = submit([:], control.controlId)
        then:
        result.success
        result.closed
        result.appId == 42L
        result.createdAppId == 43L
        calls*.path == ['/installedapp/createchild/hubitat/Example Child/parent/42']
    }

    def 'a created child that is not the requested type fails the form and still reports its id'() {
        given:
        model.configPage.sections[0].input << [element: 'app', name: 'children', namespace: 'hubitat',
                                               appName: 'Example Child', appId: 42, title: 'Create child']
        def control = allControls(open()).find { it.kind == 'create_child' }
        calls.clear()
        script.metaClass.hubInternalGetRaw = { String path ->
            calls << [path: path]
            [status: 302, location: '/installedapp/configure/43']
        }
        script.metaClass.getAppByAppId = { Long id ->
            [id: id, parentAppId: id == 43L ? 42 : null, disabled: false, appType: [namespace: 'hubitat', name: 'Other Child']]
        }
        when:
        def result = submit([:], control.controlId)
        then:
        !result.success
        result.partial
        result.createdAppId == 43L
        result.error == 'Created app 43 did not match the native parent and child type'
        calls*.path == ['/installedapp/createchild/hubitat/Example Child/parent/42']
    }

    def 'child creation refuses accompanying fields before the native request'() {
        given:
        model.configPage.sections[0].input << [element: 'app', name: 'children', namespace: 'hubitat',
                                               appName: 'Example Child', appId: 42]
        def opened = open()
        calls.clear()
        when:
        def result = submit([count: 1], allControls(opened).find { it.kind == 'create_child' }.controlId)
        then:
        !result.success
        !result.partial
        calls.empty
    }

    def 'native required field blocks Done until supplied including through cached context'() {
        given:
        model.configPage.sections[0].input << [element: 'input', name: 'requiredDevice', type: 'capability.switch', required: true]
        assert open().success
        calls.clear()
        when:
        def missing = submit([:], '_action_update|Done|')
        def supplied = submit([requiredDevice: '7'], '_action_update|Done|')
        then:
        !missing.success
        !missing.partial
        missing.error.contains('requiredDevice')
        supplied.success
        calls*.path == ['/device/listJson', '/installedapp/update/json']
    }

    def 'a submit posts the page default of every unset input, as the browser does, and that default satisfies a required check'() {
        given:
        model.configPage.sections[0].input << [element: 'input', name: 'defaultChoice', type: 'enum', required: true, options: ['a', 'b'], defaultValue: 'a']
        model.configPage.sections[0].input << [element: 'input', name: 'luxOff', type: 'number', defaultValue: 100]
        model.configPage.sections[0].input << [element: 'input', name: 'secret', type: 'password', defaultValue: 'never-posted']
        model.configPage.sections[0].input << [element: 'input', name: 'storedNumber', type: 'number', defaultValue: 5]
        model.settings.storedNumber = 9
        model.configPage.sections[0].input << [element: 'input', name: 'lockedNumber', type: 'number', defaultValue: 4, disabled: true]
        model.configPage.sections[0].input << [element: 'input', name: 'tint', type: 'color', defaultValue: '#ff0000']
        model.configPage.sections[0].input << [element: 'input', name: 'staleChoice', type: 'enum', options: ['a', 'b'], defaultValue: 'z']
        model.configPage.sections[0].input << [element: 'input', name: 'flagged', type: 'capability.switch', defaultValue: true]
        model.configPage.sections[0].input << [element: 'input', name: 'pickOne', type: 'menu', options: [['x': 'Ex']], defaultValue: 'x']
        def opened = open()
        calls.clear()
        when:
        def result = submit([:], '_action_update|Done|')
        def body = calls.find { it.path == '/installedapp/update/json' }.body
        then:
        opened.fields.find { it.name == 'defaultChoice' }.valueSource == 'default'
        result.success
        body['settings[defaultChoice]'] == 'a'
        body['defaultChoice.type'] == 'enum'
        body['settings[luxOff]'] == '100'
        !body.containsKey('settings[secret]')
        !body.containsKey('settings[storedNumber]')
        !body.containsKey('settings[lockedNumber]')
        body['settings[tint]'] == '#ff0000'
        body['tint.type'] == 'color'
        !body.containsKey('settings[staleChoice]')
        !body.containsKey('settings[flagged]') && !body.containsKey('settings[pickOne]')
        result.defaultsPosted as Set == ['defaultChoice', 'luxOff', 'tint'] as Set
        result.defaultsNotPosted*.name == ['staleChoice']
        result.defaultsNotPosted[0].reason.contains('staleChoice')
        when: 'a supplied value wins over the default'
        calls.clear()
        assert open().success
        calls.clear()
        submit([luxOff: 20])
        then:
        calls.find { it.path == '/installedapp/update/json' }.body['settings[luxOff]'] == '20'
        when: 'a later step of the same batch still posts the default'
        assert open().success
        calls.clear()
        def batch = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'submit', expectPage: 'edit', fields: [text: 'typed']],
            [kind: 'submit', expectPage: 'edit', activate: '_action_update|Done|']]])
        def posts = calls.findAll { it.path == '/installedapp/update/json' }*.body
        then:
        batch.success
        posts.size() == 2
        posts[1]._action_update == 'Done'
        posts[1]['settings[luxOff]'] == '100'
        posts[1]['settings[defaultChoice]'] == 'a'
        !batch.fields.any { it.containsKey('defaultValue') }
    }

    def 'opening a page the app does not have is a failure that names it'() {
        given: 'the hub answers an unknown page with one that has no name'
        model.configPage = [name: null, sections: []]
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'open', page: 'nosuch']], confirm: true])
        then:
        result.success == false
        result.error == "App 42 has no page named 'nosuch'"
        result.completed == []
    }

    def 'a sub-page opened directly with from offers its Done back to that parent'() {
        given: 'a direct render carries an empty breadcrumb trail and no Done of its own'
        model.pageBreadcrumbs = '%5B%5D'
        model.doneButton = false
        model.cancelButton = false
        when:
        def plain = script.toolCallAppForm([appId: 42, steps: [[kind: 'open', page: 'onMeansPage']], confirm: true])
        def opened = script.toolCallAppForm([appId: 42, steps: [[kind: 'open', page: 'onMeansPage', from: 'mainPage']], confirm: true])
        calls.clear()
        def done = submit([:], '_action_previous|Done|')
        then:
        !allControls(plain)*.controlId.contains('_action_previous|Done|')
        allControls(opened)*.controlId.contains('_action_previous|Done|')
        done.success
        def body = calls.find { it.path == '/installedapp/update/json' }.body
        body._action_previous == 'Done'
        body.pageBreadcrumbs == '%5B%22mainPage%22%5D'
        when:
        script.toolCallAppForm([appId: 42, steps: [[kind: 'open', from: 'mainPage']], confirm: true])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('requires page')
    }

    // The Periodic Schedule page of a trigger, on which Rule Machine's Done saves whatever is there.
    private void periodicPage(List checks, String type = 'Rule-5.1') {
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: type], disabled: false] }
        script.metaClass._nrHandle = { Long id -> [periodicScheduleError: { Object n -> calls << [check: n]; checks.remove(0) }] }
        model.doneButton = false
        model.settings = [whichPeriod2: 'Minutes']
        model.configPage = [name: 'periodic', sections: [[input: [
            [element: 'input', name: 'whichPeriod2', type: 'enum', options: ['Minutes', 'Hourly'], submitOnChange: true],
            [element: 'input', name: 'everyNC2', type: 'number']
        ]]]]
    }

    def 'Done on an unfinished Periodic Schedule is refused with the rule own message before anything is sent'() {
        given:
        periodicPage(['Select the number of minutes.', null])
        def opened = open()
        calls.clear()
        when:
        def refused = submit([:], '_action_previous|Done|', 'periodic')
        then:
        refused.success == false && refused.partial == false && refused.reopenRequired == false
        refused.error == 'Done was not pressed, because the Periodic Schedule is not complete: Select the number of minutes.'
        calls == [[check: '2']]
        when: 'the page is still held, so the same caller can finish it: the fields are saved, checked, then Done'
        calls.clear()
        model.app.version = 5
        def done = submit([everyNC2: 5], '_action_previous|Done|', 'periodic')
        then:
        done.success
        calls.collect { it.path ?: 'check' } == ['/installedapp/update/json', 'check', '/installedapp/update/json']
        calls[0].body['settings[everyNC2]'] == '5' && !calls[0].body.containsKey('_action_previous')
        calls[2].body._action_previous == 'Done' && calls[2].body.version == '5'
    }

    def 'fields sent with Done are saved, and Done is not, when they leave the Periodic Schedule unfinished'() {
        given:
        periodicPage(['Select the number of minutes.'])
        model.configPage.sections[0].input << [element: 'input', name: 'startNC2', type: 'number', defaultValue: 1]
        open()
        calls.clear()
        when:
        def result = submit([everyNC2: 0], '_action_previous|Done|', 'periodic')
        then:
        result.success == false && result.partial && result.reopenRequired
        result.error.endsWith('not complete: Select the number of minutes.')
        result.defaultsPosted == ['startNC2']
        calls.collect { it.path ?: 'check' } == ['/installedapp/update/json', 'check']
        !calls[0].body.containsKey('_action_previous')
    }

    @Unroll
    def 'the Periodic Schedule check is not run for #label'() {
        given:
        periodicPage([], type)
        open()
        calls.clear()
        when:
        def result = submit([:], control, 'periodic')
        then:
        result.success
        calls*.path == ['/installedapp/update/json']
        where:
        label                | type       | control
        'Cancel'             | 'Rule-5.1' | '_action_update|Cancel|'
        'another app type'   | 'Other'    | '_action_previous|Done|'
    }

    def 'a page with a next and a done page offers _action_done, posted like the other navigation after the required check'() {
        given: 'the firmware renders _action_done instead of Next when the page names both'
        model.doneButton = false
        model.cancelButton = false
        model.configPage = [name: 'pageTwo', title: 'Step two', nextPage: 'pageThree', donePage: 'pageThree',
                            sections: [[input: [[element: 'input', name: 'second', type: 'text', required: true]]]]]
        model.settings = [:]
        def opened = script.toolCallAppForm([appId: 42, steps: [[kind: 'open']], confirm: true])
        calls.clear()
        when:
        def missing = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'pageTwo', activate: '_action_done|Done|']]])
        then:
        allControls(opened)*.controlId == ['_action_done|Done|']
        opened.controls[0].kind == 'navigation'
        opened.unsupported.isEmpty()
        !missing.success
        missing.error.contains('second')
        calls.empty
        when:
        assert open().success
        calls.clear()
        def done = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'pageTwo', fields: [second: 'two'], activate: '_action_done|Done|']]])
        then:
        done.success
        calls*.path == ['/installedapp/update/json']
        calls[0].body._action_done == 'Done'
        calls[0].body['settings[second]'] == 'two'
        calls[0].body.nextPage == 'pageThree'
        calls[0].body.donePage == 'pageThree'
        !calls[0].body.containsKey('_action_next')
    }

    def 'the hub default fields are the app label and mode restriction, posted as label and mode[mode]'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day', '2': 'Night']
        model.app.label = 'Porch'
        model.app.restrictedModes = [2]
        when:
        def opened = open()
        def label = opened.fields.find { it.name == 'label' }
        def modes = opened.fields.find { it.name == 'mode[mode]' }
        then:
        label.type == 'text'
        label.title == 'Assign a name'
        label.value == 'Porch'
        !label.containsKey('appField') && !label.containsKey('sidecars')
        modes.type == 'mode'
        modes.multiple
        modes.value == ['2']
        modes.options == [[value: '1', label: 'Day'], [value: '2', label: 'Night']]
        opened.unsupported.every { !it.contains('label') }
        when: 'the hub answers with the posted label, so nothing is posted again'
        calls.clear()
        model.app.label = 'Back porch'
        def saved = submit([label: 'Back <b>porch</b>', 'mode[mode]': ['1', '2']])
        def body = calls.find { it.path == '/installedapp/update/json' }.body
        then:
        saved.success
        calls.count { it.path == '/installedapp/update/json' } == 1
        !saved.containsKey('labelRestored')
        body.label == 'Back porch'
        body['mode[mode]'] == '["1","2"]'
        body['mode[mode].multiple'] == 'true'
        !body.keySet().any { it in ['settings[label]', 'settings[mode[mode]]', 'label.type', 'mode[mode].type'] }
        when: 'an unset default field is not posted, and a mode outside the options is refused before any request'
        assert open().success
        calls.clear()
        submit([count: 1])
        def plain = calls.find { it.path == '/installedapp/update/json' }.body
        assert open().success
        calls.clear()
        def refused = submit(['mode[mode]': ['9']])
        then:
        !plain.containsKey('label') && !plain.containsKey('mode[mode]')
        !refused.success
        !refused.partial
        calls.empty
    }

    def 'a mode[mode] write posts the current label with it, as the browser does, and a label write posts no mode[mode]'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day', '2': 'Night']
        model.app.label = "<span style='color:green'>Porch</span>"
        model.app.trueLabel = 'Porch'
        when:
        assert open().success
        calls.clear()
        def modes = submit(['mode[mode]': ['1']])
        def modeBody = calls.find { it.path == '/installedapp/update/json' }.body
        assert open().success
        calls.clear()
        def label = submit([label: 'Back porch'])
        def labelBody = calls.find { it.path == '/installedapp/update/json' }.body
        then:
        modes.success
        modeBody['mode[mode]'] == '["1"]'
        modeBody.label == 'Porch'
        label.success
        labelBody.label == 'Back porch'
        !labelBody.keySet().any { it.startsWith('mode[mode]') }
    }

    private Map renderedWithLabel(String label, int version, int count = 0) {
        Map copy = new groovy.json.JsonSlurper().parseText(JsonOutput.toJson(model)) as Map
        copy.app.label = label
        copy.app.version = version
        copy.settings.count = count
        [status: 200, data: JsonOutput.toJson(copy)]
    }

    // As live: the hub's answer to a post always shows the label posted, and only a read shows the one it stored.
    private void labelStored(String posted, List stored) {
        stored.eachWithIndex { label, index ->
            replies << renderedWithLabel(posted, 5 + index, index)
            statusReads << [label: label, version: 5 + index]
        }
    }

    private void ownNameFields() {
        model.modeMap = ['1': 'Day']
        model.app.label = 'Porch'
        model.configPage.sections[0].input.addAll([[element: 'label', name: 'label', type: 'text', title: 'Name'], [element: 'mode', title: 'Modes']])
    }

    def 'a mode write that stored an older label posts the label once more on its own and reports labelRestored'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day', '2': 'Night']
        model.app.label = 'Porch'
        assert open().success
        calls.clear()
        labelStored('Porch', ['Old porch', 'Porch'])
        when:
        def result = submit(['mode[mode]': ['1']])
        def posts = calls.findAll { it.path == '/installedapp/update/json' }
        then:
        result.success
        result.labelRestored == true
        result.note == "The hub's mode write put back an older label, so the label was posted again on its own."
        posts.size() == 2
        posts[0].body['mode[mode]'] == '["1"]'
        posts[0].body.label == 'Porch'
        posts[1].body.label == 'Porch'
        posts[1].body.version == '5'
        !posts[1].body.keySet().any { it.startsWith('mode[mode]') }
        result.fields.find { it.name == 'label' }.value == 'Porch'
        result.fields.find { it.name == 'count' }.value == 1
    }

    // Live: an app page with its own label and mode fields lost its name on a mode write, and nothing said so.
    @Unroll
    def 'a page that declares its own name and mode fields gets the same label check and repair: #outcome #supplied'() {
        given:
        ownNameFields()
        assert open().success
        calls.clear()
        labelStored(posted, stored)
        when:
        def result = submit(supplied)
        def posts = calls.findAll { it.path == '/installedapp/update/json' }*.body
        then:
        result.success == (outcome != 'lost')
        result.labelRestored == (outcome == 'restored' ? true : null)
        result.fieldsNotLanded == (outcome == 'lost' ? ['label'] : null)
        posts.size() == stored.size()
        posts[0]['mode[mode]'] == '["1"]'
        posts*.label.unique() == [posted]
        posts.drop(1).every { body -> !body.keySet().any { it.startsWith('mode[mode]') } }
        where:
        outcome    | supplied                                    | posted       | stored
        'kept'     | ['mode[mode]': ['1']]                       | 'Porch'      | ['Porch']
        'restored' | ['mode[mode]': ['1']]                       | 'Porch'      | ['My App', 'Porch']
        'restored' | [label: 'Back porch', 'mode[mode]': ['1']]  | 'Back porch' | ['My App', 'Back porch']
        'lost'     | ['mode[mode]': ['1']]                       | 'Porch'      | ['My App', 'My App', 'My App']
    }

    // The link is followed after the repair, so the repair's answer, the page the caller left, never replaces it.
    @Unroll
    def 'a mode write with a link posts the fields, checks the label, then follows the link: #label'() {
        given:
        ownNameFields()
        String link = allControls(open()).find { it.kind == 'href' }.controlId
        calls.clear()
        labelStored('Porch', stored)
        Map next = new groovy.json.JsonSlurper().parseText(renderedWithLabel('Porch', 9).data) as Map
        next.configPage.name = 'next'
        replies << [status: 200, data: JsonOutput.toJson(next)]
        when:
        def result = submit(['mode[mode]': ['1'], count: 3], link)
        def posts = calls.findAll { it.path == '/installedapp/update/json' }*.body
        then:
        result.success == landed
        result.labelRestored == (landed && stored.size() > 1 ? true : null)
        result.fieldsNotLanded == (landed ? null : ['label'])
        result.page.name == 'next'
        posts.size() == stored.size() + 1
        posts[0]['settings[count]'] == '3' && posts[0]['mode[mode]'] == '["1"]'
        posts.dropRight(1).every { body -> !body.keySet().any { it.startsWith('_action_') } }
        posts.last().keySet().any { it.startsWith('_action_href') }
        posts.last().version == (4 + stored.size()).toString()
        !posts.last().containsKey('label') && !posts.last().containsKey('mode[mode]') && !posts.last().containsKey('settings[count]')
        when: 'the next step goes on from that page'
        calls.clear()
        def onward = submit([count: 3], null, 'next')
        then:
        onward.success
        calls.find { it.path == '/installedapp/update/json' }.body.version == '9'
        where:
        label      | stored                         | landed
        'kept'     | ['Porch']                      | true
        'restored' | ['My App', 'Porch']            | true
        'lost'     | ['My App', 'My App', 'My App'] | false
    }

    @Unroll
    def 'a link that fails after a #outcome label still reports the label: #error'() {
        given:
        ownNameFields()
        String link = allControls(open()).find { it.kind == 'href' }.controlId
        labelStored('Porch', stored)
        replies << failure
        when:
        def result = submit(['mode[mode]': ['1']], link)
        then:
        !result.success
        result.error.contains(error)
        result.error.contains("put back an older label") == (outcome == 'lost')
        result.error.count("put back an older label") == (outcome == 'lost' ? 1 : 0)
        result.fieldsNotLanded == (outcome == 'lost' ? ['label'] : null)
        result.labelRestored == (outcome == 'restored' ? true : null)
        (result.note?.contains('the label was posted again on its own') == true) == (outcome == 'restored')
        where:
        outcome    | error                              | stored                         | failure
        'lost'     | 'Native form rejected the request' | ['My App', 'My App', 'My App'] | [status: 200, data: JsonOutput.toJson([status: 'error'])]
        'lost'     | 'Read timed out'                   | ['My App', 'My App', 'My App'] | { -> throw new SocketTimeoutException('Read timed out') }
        'restored' | 'Native form rejected the request' | ['My App', 'Porch']            | [status: 200, data: JsonOutput.toJson([status: 'error'])]
        'restored' | 'Read timed out'                   | ['My App', 'Porch']            | { -> throw new SocketTimeoutException('Read timed out') }
    }

    @Unroll
    def 'a step that fails after an earlier mode write keeps its label outcome: #outcome'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'Porch'
        assert open().success
        labelStored('Porch', stored)
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]], [kind: 'submit', expectPage: 'elsewhere']], confirm: true])
        then:
        !result.success
        result.completed.size() == 1
        result.error.startsWith('expectPage does not match the last returned native page')
        result.error.contains("put back an older label") == (outcome == 'lost')
        result.fieldsNotLanded == (outcome == 'lost' ? ['label'] : null)
        result.labelRestored == (outcome == 'restored' ? true : null)
        (result.note?.contains('the label was posted again on its own') == true) == (outcome == 'restored')
        where:
        outcome    | stored
        'lost'     | ['Old porch', 'Old porch', 'Old porch']
        'restored' | ['Old porch', 'Porch']
    }

    // After a loss the page shows the older label, so a mode write that names none posts and confirms that one.
    @Unroll
    def 'a lost label stays reported until a later step confirms it or a new one: #second, then #last'() {
        given:
        ownNameFields()
        assert open().success
        labelStored('Porch', ['My App', 'My App', 'My App'])
        labelStored(second.label ?: 'My App', stored)
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]],
            [kind: 'submit', expectPage: 'edit', fields: (modeToo ? ['mode[mode]': ['1']] : [:]) + second]] +
            (last == 'a failed step' ? [[kind: 'submit', expectPage: 'elsewhere']] : []), confirm: true])
        then:
        result.completed.size() == 2
        result.success == (!lost && last == 'the end')
        result.fieldsNotLanded == (lost ? ['label'] : null)
        (result.error?.contains("posting '${second.label ?: 'Porch'}' again on its own did not change it".toString()) == true) == lost
        result.labelRestored == (!lost && stored.size() > 1 ? true : null)
        where:
        second               | modeToo | stored                           | lost  | last
        [label: 'Porch']     | true    | ['Porch']                        | false | 'the end'
        [label: 'Porch']     | true    | ['Porch']                        | false | 'a failed step'
        [label: 'Back door'] | true    | ['Back door']                    | false | 'the end'
        [label: 'Back door'] | true    | ['My App', 'My App', 'My App']   | true  | 'the end'
        [label: 'Porch']     | true    | ['My App', 'Porch']              | false | 'the end'
        [label: 'Porch']     | false   | ['Porch']                        | false | 'the end'
        [label: 'Porch']     | false   | ['My App', 'My App', 'My App']   | true  | 'the end'
        [:]                  | true    | ['My App']                       | true  | 'the end'
        [:]                  | true    | ['My App']                       | true  | 'a failed step'
        [:]                  | true    | ['Other', 'My App']              | true  | 'the end'
    }

    // Both labels read the same once masked. A lock code can be the whole label.
    @Unroll
    def 'a lost label is not settled by the older one that differs only in a masked #secret'() {
        given:
        ownNameFields()
        model.app.label = older
        model.settings.putAll(['cCmd.3': 'setCode', 'cpVal1.3': '735102', 'cCmd.4': 'setCode', 'cpVal1.4': '482913'])
        assert open().success
        labelStored(newer, [older, older, older])
        labelStored(older, [older])
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1'], label: newer]],
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]]], confirm: true])
        then:
        result.completed.size() == 2
        !result.success
        result.fieldsNotLanded == ['label']
        result.error.contains('***redacted (password)***')
        !(JsonOutput.toJson(result) =~ /old1|new1|735102|482913/)
        where:
        secret      | older                 | newer
        'password'  | 'Cam http://u:old1@h' | 'Cam http://u:new1@h'
        'lock code' | '735102'              | '482913'
    }

    // The app's older name is a lock code that a save has just replaced.
    @Unroll
    def 'a lock code replaced by #when stays masked in the name check, its log and the page'() {
        given:
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << message }
        ownNameFields()
        model.app.label = '735102'
        model.settings.putAll(['cCmd.3': 'setCode', 'cpVal1.3': '735102'])
        assert open().success
        model.settings['cpVal1.3'] = '482913'
        if (earlierStep) replies << renderedWithLabel('735102', 4)
        labelStored('Porch', ['735102', '735102', '735102'])
        when:
        def result = script.toolCallAppForm([appId: 42, steps:
            (earlierStep ? [[kind: 'submit', expectPage: 'edit', fields: [count: 3]]] : []) +
            [[kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1'], label: 'Porch']]], confirm: true])
        then:
        result.fieldsNotLanded == ['label']
        result.error.contains("put back an older label")
        records.any { it.contains("the hub's mode write left an older label; posting the label again") }
        !JsonOutput.toJson(result).contains('735102') && !records.toString().contains('735102')
        where:
        when                   | earlierStep
        'the mode write'       | false
        'the step before it'   | true
    }

    @Unroll
    def 'a password in the app name is masked in the name check, its log and the page (#secret)'() {
        given:
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << message }
        ownNameFields()
        model.app.label = 'Cam R18OLDPW'
        if (secret == 'of another page') statusSettings = [[name: 'brokerPw', type: 'password', value: 'R18OLDPW'], [name: 'otherPw', type: 'password', value: 'R18NEWPW']]
        else {
            model.configPage.sections[0].input << [element: 'input', name: 'brokerPw', type: 'password', title: 'Password']
            model.settings.brokerPw = 'R18OLDPW'
            statusSettings = [[name: 'brokerPw', type: 'password', value: 'R18NEWPW']]
        }
        if (sameCall) statusReads.clear()
        else assert open().success
        labelStored('Cam R18NEWPW', ['Cam R18OLDPW', 'Cam R18OLDPW', 'Cam R18OLDPW'])
        Map fields = ['mode[mode]': ['1'], label: 'Cam R18NEWPW'] + (secret == 'of another page' ? [:] : [brokerPw: 'R18NEWPW'])
        when:
        def result = script.toolCallAppForm([appId: 42, steps: (sameCall ? [[kind: 'open']] : []) +
            [[kind: 'submit', expectPage: 'edit', fields: fields]], confirm: true])
        then:
        result.fieldsNotLanded == ['label']
        result.error.contains("put back an older label, and posting 'Cam ***redacted (password)***'")
        records.any { it.contains("left an older label; posting the label again") }
        !(JsonOutput.toJson(result.error) + records).contains('R18OLDPW')
        !(JsonOutput.toJson(result.error) + records).contains('R18NEWPW')
        where:
        secret             | sameCall
        'of another page'  | false
        'the save replaces' | false
        'the save replaces' | true
    }

    @Unroll
    def 'a password replaced in a later call than the open stays masked in #where'() {
        given:
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [message, extra] }
        ownNameFields()
        model.configPage.sections[0].input << [element: 'input', name: 'brokerPw', type: 'password', title: 'Password']
        model.settings.brokerPw = 'R18OLDPW'
        assert open().success
        Map after = new groovy.json.JsonSlurper().parseText(JsonOutput.toJson(model))
        after.settings.brokerPw = 'R18NEWPW'
        if (where == 'a page error') after.configPage.error = 'login R18OLDPW was replaced by R18NEWPW'
        else after.configPage.sections[0].input << [element: 'paragraph', description: 'login R18OLDPW was replaced by R18NEWPW']
        replies << [status: 200, data: JsonOutput.toJson(after)]
        calls.clear()
        // App Status holds the old password until the save.
        statusSettings = { [[name: 'brokerPw', type: 'password', value: calls.any { it.path == '/installedapp/update/json' } ? 'R18NEWPW' : 'R18OLDPW']] }
        assert !JsonOutput.toJson(cachedContexts()).contains('R18OLDPW')
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'submit', expectPage: 'edit', fields: [brokerPw: 'R18NEWPW']]], confirm: true])
        then:
        JsonOutput.toJson(result).contains('login ***redacted (password)*** was replaced by ***redacted (password)***')
        !(JsonOutput.toJson(result) + records).contains('R18OLDPW')
        !(JsonOutput.toJson(result) + records).contains('R18NEWPW')
        where:
        where << ['a page error', 'the page text']
    }

    def 'a password sent with a Done that fails the page check is in neither the error nor the log: #field, #call'() {
        given:
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [message, extra] }
        model.settings.count = 1
        model.configPage.sections[0].input << [element: 'input', name: field, type: type, pattern: '[0-9]{6}']
        Map submitted = [kind: 'submit', expectPage: 'edit', fields: [(field): 'R19BADPW'], activate: '_action_update|Done|']
        if (call == 'a later call') assert open().success
        when:
        def result = script.toolCallAppForm([appId: 42, steps: (call == 'a later call' ? [] : [[kind: 'open']]) + [submitted], confirm: true])
        then:
        result.error.contains("${field}: '***redacted (password)***' does not match the required format")
        !(JsonOutput.toJson(result) + records).contains('R19BADPW')
        !calls.any { it.path == '/installedapp/update/json' }
        where:
        field      | type       | call
        'brokerPw' | 'password' | 'the same call'
        'brokerPw' | 'password' | 'a later call'
        'apiKey'   | 'text'     | 'the same call'
        'apiKey'   | 'text'     | 'a later call'
    }

    def 'a later call that replaces a password is refused before it writes while App Status is unreadable'() {
        given:
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [message, extra] }
        model.configPage.sections[0].input << [element: 'input', name: 'brokerPw', type: 'password']
        model.settings.brokerPw = 'R19OLDPW'
        assert open().success
        calls.clear()
        // The read before the save fails; one after it would hold the new password only.
        statusSettings = {
            if (!calls.any { it.path == '/installedapp/update/json' }) throw new IllegalStateException('statusJson timed out')
            [[name: 'brokerPw', type: 'password', value: 'R19NEWPW']]
        }
        Map after = new groovy.json.JsonSlurper().parseText(JsonOutput.toJson(model))
        after.configPage.error = 'login R19OLDPW was replaced by R19NEWPW'
        replies << [status: 200, data: JsonOutput.toJson(after)]
        when:
        def result = submit([brokerPw: 'R19NEWPW'])
        then:
        !(JsonOutput.toJson(result) + records).contains('R19OLDPW')
        !result.success
        result.partial == false
        result.error.contains('App Status unreadable: statusJson timed out')
        !calls.any { it.path == '/installedapp/update/json' }
        when: 'the kept page still works once App Status is readable'
        replies.clear()
        statusSettings = [[name: 'brokerPw', type: 'password', value: 'R19OLDPW']]
        def again = submit([brokerPw: 'R19NEWPW'])
        then:
        again.success
    }

    def 'a first password sent in a later call needs no App Status read, as it replaces none'() {
        given:
        model.configPage.sections[0].input << [element: 'input', name: 'brokerPw', type: 'password']
        assert open().success
        calls.clear()
        statusSettings = { throw new IllegalStateException('statusJson timed out') }
        when:
        def result = submit([brokerPw: 'R19FIRST'])
        then:
        result.success
        calls*.path == ['/installedapp/update/json']
        !JsonOutput.toJson(result).contains('R19FIRST')
    }

    def 'a label the hub could not read back is no failure once a later mode write finds it right'() {
        given:
        ownNameFields()
        assert open().success
        replies << renderedWithLabel('Porch', 5)
        statusReads << null
        labelStored('Porch', ['Porch'])
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]]] + later, confirm: true])
        then:
        result.success == !later.isEmpty()
        (result.error?.contains('could not be checked after its mode write') == true) == later.isEmpty()
        result.fieldsNotLanded == (later ? null : ['label'])
        !result.containsKey('labelRestored')
        where:
        later << [[], [[kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]]]]
    }

    def 'a restored label is still reported after a later mode write that finds it right'() {
        given:
        ownNameFields()
        assert open().success
        labelStored('Porch', ['My App', 'Porch', 'Porch'])
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]],
            [kind: 'submit', expectPage: 'edit', fields: ['mode[mode]': ['1']]]], confirm: true])
        then:
        result.success && result.labelRestored == true
    }

    def 'a mode write sent with Cancel is one post with no label check'() {
        given:
        ownNameFields()
        model.cancelButton = true
        String cancel = allControls(open()).find { it.value == 'Cancel' || it.controlId.contains('Cancel') }.controlId
        calls.clear()
        when:
        def result = submit(['mode[mode]': ['1']], cancel)
        then:
        result.success
        calls*.path == ['/installedapp/update/json']
        calls[0].body.find { it.key.startsWith('_action_') }?.value == 'Cancel'
    }

    def 'a mode write whose label the hub stored posts nothing more'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'Porch'
        assert open().success
        calls.clear()
        when:
        def result = submit(['mode[mode]': ['1']])
        then:
        result.success
        !result.containsKey('labelRestored')
        calls*.path == ['/installedapp/update/json', '/installedapp/statusJson/42']
    }

    def 'a label the hub keeps putting back after both re-posts is reported not landed with both labels'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'Porch'
        assert open().success
        calls.clear()
        labelStored('Porch', ['Old porch', 'Old porch', 'Old porch'])
        when:
        def result = submit(['mode[mode]': ['1']])
        then:
        !result.success
        result.fieldsNotLanded == ['label']
        !result.containsKey('labelRestored')
        result.error == "The hub's mode write put back an older label, and posting 'Porch' again on its own did not change it."
        calls.count { it.path == '/installedapp/update/json' } == 3
        result.fields.find { it.name == 'label' }.value == 'Old porch'
        result.fields.find { it.name == 'count' }.value == 2
    }

    def 'the label field reads trueLabel, the label without the HTML an app decorates it with'() {
        given:
        model.defaultFields = true
        model.app.label = "<span style='color:green'>Porch</span>"
        model.app.trueLabel = 'Porch'
        when:
        def opened = open()
        then:
        opened.fields.find { it.name == 'label' }.value == 'Porch'
    }

    def 'a credential-named text input reads the password marker in form fields'() {
        given:
        model.settings.apiKey = 'ak-live-123'
        model.settings.disarmPin = '4321'
        model.settings.zipCode = '02134'
        model.configPage.sections[0].input << [element: 'input', name: 'apiKey', type: 'text']
        model.configPage.sections[0].input << [element: 'input', name: 'disarmPin', type: 'text']
        model.configPage.sections[0].input << [element: 'input', name: 'zipCode', type: 'text']
        when:
        def fields = open().fields
        then:
        fields.find { it.name == 'apiKey' }.value == '***redacted (password)***'
        fields.find { it.name == 'apiKey' }.redacted == true
        fields.find { it.name == 'disarmPin' }.value == '***redacted (password)***'
        fields.find { it.name == 'zipCode' }.value == '02134'
        !fields.find { it.name == 'zipCode' }.containsKey('redacted')
    }

    // Live: a rule's selectActions page printed an HTTP action's URL secrets, a credential-named local's value and an
    // accessToken local in clear, in control titles, messages and the variable editor's field, which hub_get_app_config
    // masks for the same page.
    private void rulePageWithSecrets() {
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: 'Rule-5.1'], disabled: false] }
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> [apiKey: [type: 'string', value: 'SECRETVAL77'], 'valToken.1': [type: 'string', value: 'VTLOCAL55'], accessToken: [type: 'string', value: 'TOKVAL1234'], note: [type: 'string', value: 'plain-note']] }] as Expando }
        model.configPage.sections[0].input << [element: 'input', name: 'editAct', type: 'button', title: 'Send GET to: http://bob:SECRETPASS@example.invalid/api?apikey=SECRETKEY&x=1']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Edit value of apiKey: SECRETVAL77']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Edit value of valToken.1: VTLOCAL55']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Edit value of hookUrl: http://x/h?token=SECRET9&x=1']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Edit value of accessToken: TOKVAL1234']
        model.configPage.sections[0].input << [element: 'input', name: 'varV', type: 'textarea', title: 'Value of apiKey', defaultValue: 'SECRETVAL77', options: ['true', 'false']]
        model.configPage.sections[0].input << [element: 'input', name: 'noteV', type: 'textarea', defaultValue: 'plain-note']
    }

    def 'a rule form masks URL secrets, credential-named locals and access tokens as hub_get_app_config does'() {
        given:
        settingsMap.redactAccessTokens = true
        rulePageWithSecrets()
        when:
        def result = open()
        String text = JsonOutput.toJson(result)
        then:
        result.success
        ['SECRETPASS', 'SECRETKEY', 'SECRETVAL77', 'SECRET9', 'TOKVAL1234'].every { !text.contains(it) }
        allControls(result).find { it.name == 'editAct' }.title == 'Send GET to: http://bob:***redacted (password)***@example.invalid/api?apikey=***redacted (password)***&x=1'
        result.messages.contains('Edit value of apiKey: ***redacted (password)***')
        result.messages.contains('Edit value of valToken.1: ***redacted (password)***')
        result.messages.contains('Edit value of hookUrl: http://x/h?token=***redacted (password)***&x=1')
        result.messages.contains('Edit value of accessToken: ***redacted (access token)***')
        result.fields.find { it.name == 'varV' }.value == '***redacted (password)***'
        result.fields.find { it.name == 'varV' }.redacted == true
        result.fields.find { it.name == 'noteV' }.value == 'plain-note'
        !result.fields.find { it.name == 'noteV' }.containsKey('redacted')
        allControls(result).find { it.name == 'editAct' }.controlId.startsWith('editAct')
    }

    def 'a masked form field value sent back is refused before anything is posted'() {
        given:
        rulePageWithSecrets()
        String masked = open().fields.find { it.name == 'varV' }.value
        calls.clear()
        when:
        submit([varV: masked])
        then:
        def failure = thrown(IllegalArgumentException)
        failure.message.contains('varV contains a redaction marker')
        calls.empty
    }

    def 'with Hide passwords and credentials off, a rule form still masks an accessToken local under Hide access tokens'() {
        given:
        settingsMap.redactCredentials = false
        settingsMap.redactAccessTokens = true
        rulePageWithSecrets()
        when:
        def result = open()
        then:
        result.messages.contains('Edit value of accessToken: ***redacted (access token)***')
        result.messages.contains('Edit value of apiKey: SECRETVAL77')
        result.fields.find { it.name == 'varV' }.value == 'SECRETVAL77'
    }

    def 'a form on an app that is not a rule masks URL secrets without reading local variables'() {
        given:
        script.metaClass._nrHandle = { Long id -> throw new AssertionError('locals read for an app that is not a rule') }
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Endpoint: http://x/h?apikey=SECRETKEY&x=1']
        when:
        def result = open()
        then:
        result.messages.contains('Endpoint: http://x/h?apikey=***redacted (password)***&x=1')
    }

    def 'hub_set_rule form via dispatch returns the masked page (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        settingsMap.redactAccessTokens = true
        rulePageWithSecrets()
        when:
        def response = mcpDriver.callTool('hub_set_rule', [operation: 'form', ruleId: 42, args: [steps: [[kind: 'open']]], confirm: true])
        def inner = mcpDriver.parseInner(response)
        then:
        response.result.isError != true
        inner.success == true
        inner.fields.find { it.name == 'varV' }.redacted == true
        ['SECRETPASS', 'SECRETKEY', 'SECRETVAL77', 'SECRET9', 'TOKVAL1234'].every { !response.toString().contains(it) }
        where:
        useGateways << [true, false]
    }

    // Live: an integer local holding a URL made the rule's page fail with For input string: "<the URL>", returned in
    // clear while hub_get_app_config's configPageError masked it.
    def "a failed step's error text is masked as the page would be"() {
        given:
        rulePageWithSecrets()
        model.configPage.error = 'For input string: "http://u:PW77@h.example/?token=Q123" near SECRETVAL77'
        when:
        def result = open()
        then:
        !result.success
        result.error == 'Native form reported an error: For input string: "http://u:***redacted (password)***@h.example/?token=***redacted (password)***" near ***redacted (password)***; inspect the native editor and logs'
    }

    // Live: the logged message was masked while its stackTrace, which opens with the raw failure message, was not.
    def "a failed step's log entry is masked in its message and its stack"() {
        given:
        rulePageWithSecrets()
        model.configPage.error = 'For input string: "http://u:PW77@h.example/?token=Q123" near SECRETVAL77'
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        open()
        Map entry = records.find { it.level == 'error' }
        then:
        entry.message.contains('token=***redacted (password)***')
        entry.extra.stackTrace.contains('token=***redacted (password)***')
        ['PW77', 'Q123', 'SECRETVAL77'].every { !entry.toString().contains(it) }
    }

    def "a failure whose text cannot be masked is logged without its message or stack"() {
        given:
        rulePageWithSecrets()
        model.configPage.error = 'For input string: "http://u:PW77@h.example/?token=Q123"'
        script.metaClass._appStatusSecrets = { Integer id, Map fetched, Map hidden, Map known -> throw new IllegalStateException('mask broke') }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def result = open()
        Map entry = records.find { it.level == 'error' }
        then:
        result.error.contains('could not be masked (java.lang.IllegalStateException)') && !result.error.contains('mask broke')
        entry.extra.stackTrace.startsWith('java.lang.IllegalStateException (message withheld: masking failed)\n')
        entry.extra.stackTrace.readLines().size() > 1
        !entry.toString().contains('PW77') && !entry.toString().contains('Q123')
    }

    def "a stack whose masking fails is withheld, saying so, while the masked message stays"() {
        given:
        rulePageWithSecrets()
        model.configPage.error = 'For input string: "http://u:PW77@h.example/"'
        script.metaClass._exceptionWithLine = { Throwable t -> throw new IllegalStateException('no line') }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        open()
        Map entry = records.find { it.level == 'error' }
        then:
        entry.message.contains('http://u:***redacted (password)***@h.example/')
        entry.extra.stackTrace == 'stack withheld: masking failed'
    }

    def "a stack is masked whole before it is cut, so a secret across the cut leaves no prefix"() {
        given:
        model.settings.credential = 'R18SECRETPW'
        model.configPage.error = 'For input string: "R18SECRETPW"'
        String trace = ('x' * 1995) + 'R18SECRETPW tail'
        script.metaClass.getStackTrace = { Throwable t -> trace }
        statusRows([[name: 'credential', type: 'password', value: 'R18SECRETPW']])
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        open()
        Map entry = records.find { it.level == 'error' }
        then:
        entry.extra.stackTrace.size() <= 2000
        !entry.extra.stackTrace.contains('R18S')
    }

    def "a form whose first page fails masks a stored lock code its error quotes"() {
        given:
        model.configPage.error = 'For input string: "739182"'
        statusRows([[name: 'cCmd.1', type: 'enum', value: 'setCode'], [name: 'cpVal1.1', type: 'string', value: '739182']])
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [message: message, extra: extra] }
        when:
        def result = open()
        then:
        result.error == 'Native form reported an error: For input string: "***redacted (password)***"; inspect the native editor and logs'
        !records.toString().contains('739182')
    }

    // Live: a form page quoting a password another page declares printed it in clear.
    @spock.lang.Unroll
    def "a form masks a password another page declares (#label)"() {
        given:
        settingsMap.redactCredentials = hide
        model.settings.broker = 'OFFPAGE77'
        model.configPage.sections[0].input << [element: 'paragraph', description: 'login OFFPAGE77']
        model.configPage.sections[0].input << [element: 'input', name: 'mirror', type: 'text', options: ['1', '2'], defaultValue: 'OFFPAGE77']
        statusRows(rows)
        when:
        def result = open()
        then:
        result.success
        result.messages.contains("login ${shown}".toString())
        result.fields.find { it.name == 'mirror' }.value == shown
        result.containsKey('pageTextNote') == noted
        calls*.path.count('/installedapp/statusJson/42') == reads
        where:
        label                  | hide  | rows                                                          | shown                       | noted | reads
        'typed by App Status'  | true  | [[name: 'broker', type: 'password', value: 'OFFPAGE77']]      | '***redacted (password)***' | false | 1
        'App Status unread'    | true  | null                                                          | 'OFFPAGE77'                 | true  | 1
        'Hide is off'          | false | [[name: 'broker', type: 'password', value: 'OFFPAGE77']]      | 'OFFPAGE77'                 | false | 0
    }

    // App Status as the hub lists it: each setting with its type and stored value.
    private void statusRows(List rows) {
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path, query: query]
            JsonOutput.toJson(path.startsWith('/installedapp/statusJson/') ? [appSettings: rows, appState: [], eventSubscriptions: [], scheduledJobs: []] :
                path == '/device/listJson' ? devices : model)
        }
    }

    // Live: a page that throws on a stored password (Integer.parseInt of it) quoted the password in its error, and no
    // rendered input said it was one: a fresh open, a submit in a later call (whose cached context keeps no values),
    // and the log all carried it in clear.
    def "a page error quoting a stored password is masked by its App Status type (#label)"() {
        given:
        model.settings = [brokerPw: 'R18SECRETPW']
        model.configPage.sections[0].input << [element: 'input', name: 'boom', type: 'bool', submitOnChange: true]
        statusRows([[name: 'brokerPw', type: 'password', value: 'R18SECRETPW'], [name: 'lockCodeDevices', type: 'capability.lock', value: null]])
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        if (later) assert open().success
        model.configPage.error = 'For input string: "R18SECRETPW"'
        when:
        def result = later ? submit([boom: true]) : open()
        then:
        !result.success
        result.error == 'Native form reported an error: For input string: "***redacted (password)***"; inspect the native editor and logs'
        !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.message.contains('***redacted (password)***') }
        where:
        label                   | later
        'a fresh open'          | false
        'a submit in a later call' | true
    }

    def "a page error is still masked as far as it can be when App Status cannot be read, and the log says so"() {
        given:
        model.configPage.error = 'For input string: "http://u:PW77@h.example/"'
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            if (path.startsWith('/installedapp/statusJson/')) throw new IllegalStateException('hub busy')
            JsonOutput.toJson(model)
        }
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message] }
        when:
        def result = open()
        then:
        result.error.contains('http://u:***redacted (password)***@h.example/')
        result.note.startsWith('Stored secrets could not be checked against this error text (App Status unreadable: hub busy)')
        records.any { it.level == 'warn' && it.message.contains('stored secrets could not be checked') && it.message.contains('hub busy') }
    }

    // Live: a password field carries no value in the form, so a paragraph quoting its stored value was returned in clear.
    def "a page printing a password field's stored value has it masked"() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Broker login: private-password']
        when:
        def result = open()
        then:
        result.success
        result.messages.contains('Broker login: ***redacted (password)***')
        !JsonOutput.toJson(result).contains('private-password')
    }

    // Live: a password temp rewrote the id temperatureSensor, and a 3-character pw1 came back in clear.
    def "a stored password is masked in display text only, a short one as a whole word (#password)"() {
        given:
        model.settings.credential = password
        model.configPage.sections[0].input << [element: 'input', name: 'temperatureSensor', type: 'button', title: "Read ${password}".toString()]
        model.configPage.sections[0].input << [element: 'input', name: 'temperatureNote', type: 'text', title: 'Note']
        model.configPage.sections[0].input << [element: 'paragraph', description: "Broker login: ${password} (saved); ${password}2 and x${password} stay".toString()]
        when:
        def result = open()
        then:
        result.success
        result.messages.contains('Broker login: ***redacted (password)*** (saved); ' + kept)
        allControls(result).find { it.name == 'temperatureSensor' }.title == 'Read ***redacted (password)***'
        result.fields*.name.contains('temperatureNote')
        where:
        password | kept
        'temp'   | '***redacted (password)***2 and x***redacted (password)*** stay'
        'pw1'    | 'pw12 and xpw1 stay'
    }

    def "a choice field's value equal to a short secret, and a picked device id equal to one, are kept"() {
        given: 'the password and the enum value are both pw1; pinCode and the picked device id are both 13'
        devices = [[id: 13, label: 'Porch'], [id: 8, label: 'Fixture two']]
        model.settings.credential = 'pw1'
        model.settings.pinCode = '13'
        model.settings.selection = ['pw1']
        model.settings.devices = ['13': 'Porch']
        model.configPage.sections[0].input.find { it.name == 'selection' }.options = [['pw1': 'Alpha'], ['b': 'Beta']]
        model.configPage.sections[0].input << [element: 'input', name: 'pinCode', type: 'text', title: 'PIN']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'PIN 13 and pw1 set']
        when:
        def result = open()
        def fields = result.fields.collectEntries { [(it.name): it] }
        then:
        result.success
        result.messages.contains('PIN ***redacted (password)*** and ***redacted (password)*** set')
        fields.selection.value == ['pw1'] && !fields.selection.redacted
        fields.devices.value == ['13'] && !fields.devices.redacted
        fields.pinCode.value == '***redacted (password)***' && fields.pinCode.redacted
    }

    // Live: a Set Variable "Token" action's position (2) read as a secret, and masked the 2 in unrelated page text.
    // The page's own app type decides, as hub_get_app_config does; another app's valToken.<n> can hold a real token.
    @Unroll
    def "a valToken field on a #label page reads #shown"() {
        given:
        model.app.appType = appType
        model.settings['valToken.1'] = '2'
        model.configPage.sections[0].input << [element: 'input', name: 'valToken.1', type: 'number', title: 'Token']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'step 2 of 12']
        when:
        def result = open()
        def field = result.fields.find { it.name == 'valToken.1' }
        then:
        result.success
        field.value == (rule ? '2' : '***redacted (password)***')
        field.containsKey('redacted') == !rule
        result.messages.contains(rule ? 'step 2 of 12' : 'step ***redacted (password)*** of 12')
        where:
        label          | appType                                  | rule
        'Rule-5.1'     | [namespace: 'hubitat', name: 'Rule-5.1'] | true
        'user app'     | [namespace: 'user', name: 'My App']      | false
        shown = rule ? 'as stored' : 'masked'
    }

    // Live: a toggle beside a credential holding the same word read as the marker.
    def "a toggle reads as stored beside a text PIN holding the same word, which stays masked"() {
        given:
        model.settings.usePassword = 'true'
        model.settings.lockPin = 'true'
        model.configPage.sections[0].input << [element: 'input', name: 'usePassword', type: 'bool', title: 'Use']
        model.configPage.sections[0].input << [element: 'input', name: 'lockPin', type: 'text', title: 'PIN']
        when:
        def fields = open().fields.collectEntries { [(it.name): it] }
        then:
        fields.usePassword.value == 'true' && !fields.usePassword.containsKey('redacted')
        fields.lockPin.value == '***redacted (password)***' && fields.lockPin.redacted == true
    }

    def 'a rule whose local variables cannot be read still returns its form, URL secrets masked, with localVariablesError'() {
        given:
        rulePageWithSecrets()
        script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> throw new IllegalStateException('locals gone') }] as Expando }
        when:
        def result = open()
        then:
        result.success
        result.localVariablesError.contains('locals gone')
        allControls(result).find { it.name == 'editAct' }.title == 'Send GET to: http://bob:***redacted (password)***@example.invalid/api?apikey=***redacted (password)***&x=1'
    }

    def 'a field named accessToken reads the access-token marker with redacted:true under Hide access tokens'() {
        given:
        settingsMap.redactAccessTokens = true
        model.settings.accessToken = 'FORMTOK123'
        model.configPage.sections[0].input << [element: 'input', name: 'accessToken', type: 'text']
        when:
        def field = open().fields.find { it.name == 'accessToken' }
        then:
        field.value == '***redacted (access token)***'
        field.redacted == true
    }

    // Live: optionsFor listed a device labelled with an apikey= URL in clear, which hub_get_app_config masks.
    def "device and option labels, unsupported entries and a credential-named field's value printed elsewhere are masked"() {
        given:
        devices = [[id: 7, label: 'cam http://192.0.2.1/?apikey=DEVKEY1'], [id: 8, label: 'Fixture two']]
        model.settings.apiKey = 'FIELDKEY99'
        model.configPage.sections[0].input << [element: 'input', name: 'apiKey', type: 'text']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Current key: FIELDKEY99']
        model.configPage.sections[0].input << [element: 'input', name: 'pickUrl', type: 'enum', options: [['u1': 'http://h/?token=OPTKEY1']]]
        model.settings.pickKey = 'http://h/?token=KEPT1'
        model.configPage.sections[0].input << [element: 'input', name: 'pickKey', type: 'enum', options: [['http://h/?token=KEPT1': 'Front']]]
        model.configPage.sections[0].input << [element: 'href', name: 'ext', url: 'http://h/', title: 'Open http://h/?apikey=NAVKEY1']
        when:
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'open']], optionsFor: ['devices'], confirm: true])
        String text = JsonOutput.toJson(result)
        then:
        result.success
        ['DEVKEY1', 'FIELDKEY99', 'OPTKEY1', 'NAVKEY1'].every { !text.contains(it) }
        result.fields.find { it.name == 'devices' }.options.find { it.value == '7' }.label == 'cam http://192.0.2.1/?apikey=***redacted (password)***'
        result.fields.find { it.name == 'pickUrl' }.options == [[value: 'u1', label: 'http://h/?token=***redacted (password)***']]
        and: "a choice's option key is sent back as it is, so it stays"
        result.fields.find { it.name == 'pickKey' }.value == 'http://h/?token=KEPT1'
        result.messages.contains('Current key: ***redacted (password)***')
        result.unsupported*.label.contains('Open http://h/?apikey=***redacted (password)***')
    }

    def 'a form on a page whose settings hold a setCode PIN masks it in titles, paragraphs, option labels and its field'() {
        given:
        model.settings['cCmd.3'] = 'setCode'
        model.settings['cpVal2.3'] = '482913'
        model.configPage.sections[0].input << [element: 'input', name: 'cpVal2.3', type: 'text', title: 'Code']
        model.configPage.sections[0].input << [element: 'input', name: 'editAct3', type: 'button', title: 'Lock: setCode(1, 482913, Guest)']
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Action 3 sets code 482913 on the lock']
        ['editParam': 'Edit parameter', 'delParam': 'Delete parameter'].each { name, title ->
            model.configPage.sections[0].input << [element: 'input', name: name, type: 'enum', title: title, options: [['1': '1'], ['2': '482913']]]
        }
        // While the code is edited the page still prints the one it replaces, which no setting holds any more.
        model.configPage.sections[0].input << [element: 'paragraph', description: "setCode(1, '735102', 'Guest') on Front door"]
        model.configPage.sections[0].input << [element: 'paragraph', description: "Parameters: 1, '735102', 'Guest'"]
        when:
        def result = open()
        then:
        result.success
        !JsonOutput.toJson(result).contains('482913')
        result.fields.find { it.name == 'cpVal2.3' }.value == '***redacted (password)***'
        result.fields.find { it.name == 'cpVal2.3' }.redacted == true
        allControls(result).find { it.name == 'editAct3' }.title == 'Lock: setCode(1, ***redacted (password)***, Guest)'
        result.messages.contains('Action 3 sets code ***redacted (password)*** on the lock')
        ['editParam', 'delParam'].every { name ->
            result.fields.find { it.name == name }.options == [[value: '1', label: '1'], [value: '2', label: '***redacted (password)***']]
        }
        result.messages.contains("setCode(1, '***redacted (password)***', 'Guest') on Front door")
        result.messages.contains("Parameters: 1, '***redacted (password)***', 'Guest'")
    }

    @spock.lang.Unroll
    def 'a lock action on #command hides a code its settings no longer hold'() {
        given:
        model.settings['myCapab.3'] = 'Lock'
        model.settings['cCmd.3'] = command
        model.settings['cpVal2.3'] = '12'
        model.configPage.sections[0].input << [element: 'paragraph', description: "${shown}(3, '735102') on Front door".toString()]
        model.configPage.sections[0].input << [element: 'paragraph', description: "Parameters: 3, '735102'"]
        model.configPage.sections[0].input << [element: 'paragraph', description: 'setColorTemperature(2700) on Lamp']
        expect:
        open().messages.containsAll(["${shown}(3, '***redacted (password)***') on Front door".toString(), "Parameters: 3, '***redacted (password)***'", 'setColorTemperature(2700) on Lamp'])
        where:
        command      | shown
        'deleteCode' | 'deleteCode'
        'lock'       | 'lock'
        'lock'       | 'deleteCode'
    }

    // The pattern must try a command name once, not from each of its letters: that is quadratic on a long word.
    @spock.lang.Timeout(10)
    def 'a long word in a rule with a lock action is masked without rescanning it from every letter'() {
        given:
        Map lock = [names: [], codes: [], commands: ['deleteCode']]
        expect:
        script._ruleSecretsMasked([word], lock) == [word]
        script._ruleSecretsMasked(["${word}(3, 735102) on Front door".toString()], lock) == ["${word}(3, ***redacted (password)***) on Front door".toString()]
        script._ruleSecretsMasked(["\u00e9Code(735102)"], lock) == ["\u00e9Code(***redacted (password)***)"]
        where:
        word << ['Code' * 8000, 'a' * 32000 + 'Code']
    }

    def 'the Parameters line of an action that is on no lock stays readable'() {
        given:
        model.settings['myCapab.3'] = 'SwitchLevel'
        model.settings['cCmd.3'] = 'setColorTemperature'
        model.settings['cpVal1.3'] = '2700'
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Parameters: 2700']
        expect:
        open().messages.contains('Parameters: 2700')
    }

    @spock.lang.Unroll
    def 'in a rule with a lock action, the Parameters line of #what'() {
        given:
        model.settings.putAll(['myCapab.5': 'Lock', 'cCmd.5': 'deleteCode', 'myCapab.3': 'SwitchLevel', 'cCmd.3': 'setLevel'])
        model.configPage.sections[0].input << [element: 'input', name: "cCmd.${open}".toString(), type: 'text', title: 'Command']
        if (editing) model.configPage.sections[0].input << [element: 'paragraph', description: "Editing: ${editing}(2700) on Lamp".toString()]
        model.configPage.sections[0].input << [element: 'paragraph', description: 'Parameters: 2700']
        expect:
        this.open().messages.contains('Parameters: 2700') == readable
        where:
        what                                                         | open | editing      | readable
        'another action stays readable'                              | 3    | 'setLevel'   | true
        'the lock action is masked'                                  | 5    | 'deleteCode' | false
        'an action whose text still prints a code command is masked' | 3    | 'setCode'    | false
        "an action whose text prints the lock's command is masked"   | 3    | 'deleteCode' | false
        'an action the page does not name is masked'                 | 3    | null         | false
    }

    def 'with Hide passwords and credentials off, a stored password reads as stored'() {
        given:
        settingsMap.redactCredentials = false
        when:
        def field = open().fields.find { it.name == 'credential' }
        then:
        field.value == 'private-password'
        field.valueSource == 'stored'
        !field.containsKey('redacted')
    }

    @Unroll
    def 'an accessToken input reads #shown when the toggle is #toggle and the caller is #caller'() {
        given:
        settingsMap.redactAccessTokens = toggle
        if (caller == 'a client') script.callerClient = [id: 'c1']
        model.settings.accessToken = '0f8e2c1a-token'
        model.configPage.sections[0].input << [element: 'input', name: 'accessToken', type: 'text']
        when:
        def field = open().fields.find { it.name == 'accessToken' }
        then:
        field.value == (shown == 'redacted' ? '***redacted (access token)***' : '0f8e2c1a-token')
        field.valueSource == 'stored'
        where:
        toggle | caller       | shown
        false  | 'the main'   | 'its value'
        true   | 'the main'   | 'redacted'
        false  | 'a client'   | 'redacted'
    }

    def 'a page own label and mode elements are the same fields, the label posted with its type and checked when required'() {
        given:
        model.modeMap = ['1': 'Day']
        model.app.label = ''
        model.configPage.sections[0].input += [[element: 'label', name: 'label', type: 'text', title: 'Name this app', required: true],
                                               [element: 'mode', title: 'Only in modes']]
        when:
        def opened = open()
        calls.clear()
        def missing = submit([:], '_action_update|Done|')
        then:
        opened.fields.find { it.name == 'label' }.title == 'Name this app'
        opened.fields.find { it.name == 'label' }.required
        opened.fields.find { it.name == 'mode[mode]' }.title == 'Set for specific mode(s)'
        opened.unsupported.every { !it.contains('mode') }
        !missing.success
        missing.error.contains('label')
        calls.empty
        when:
        def done = submit([label: 'Kitchen'], '_action_update|Done|')
        def body = calls.find { it.path == '/installedapp/update/json' }.body
        then:
        done.success
        body.label == 'Kitchen'
        body['label.type'] == 'text'
        body._action_update == 'Done'
    }

    def 'button reload after native href uses the current page and breadcrumbs'() {
        given:
        def opened = open()
        def href = allControls(opened).find { it.kind == 'href' }
        model.configPage = [name: 'next', sections: [[input: [[element: 'input', name: 'reload', type: 'button', submitOnChange: false]]]]]
        model.pageBreadcrumbs = '%5B%22main%22%2C%22edit%22%5D'
        assert submit([:], href.controlId).success
        calls.clear()
        when:
        def result = submit([:], 'reload||', 'next')
        then:
        result.success
        // The new page types none of the stored settings, so App Status is read for the secrets its text may print.
        calls*.path == ['/installedapp/btn', '/installedapp/configure/json/42/main/edit/next', '/installedapp/statusJson/42']
    }

    def 'HTTP 200 with native configPage error is not successful navigation'() {
        given:
        assert open().success
        calls.clear()
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', app: [id: 42], configPage: [name: 'edit', error: 'native failure']])]
        when:
        def result = submit([count: 1])
        then:
        !result.success
        result.partial
        result.error.contains('Native form reported an error')
        // No navigation follows; the one read after it is App Status, for the stored secrets the error text may quote.
        calls*.path == ['/installedapp/update/json', '/installedapp/statusJson/42']
    }

    def 'engine failures carry the hub own error text, HTTP status and parse failure'() {
        given:
        assert open().success
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', app: [id: 42], configPage: [name: 'edit', error: 'Value out of range']])]
        when:
        def reported = submit([count: 1])
        then:
        !reported.success
        reported.error == 'Native form reported an error: Value out of range; inspect the native editor and logs'
        when:
        assert open().success
        replies << [status: 500, data: '']
        def failed = submit([count: 1])
        then:
        failed.error == 'Native form request returned HTTP 500; inspect the app before retrying'
        when:
        assert open().success
        replies << [status: 200, data: '<html>not json</html>']
        def unreadable = submit([count: 1])
        then:
        unreadable.error.startsWith('Native form returned unreadable JSON (')
        unreadable.error.endsWith('); inspect the app before retrying')
    }

    def 'an error the hub reports at the top level is carried too'() {
        given:
        assert open().success
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', errorMessage: 'Rule is busy'])]
        when:
        def result = submit([count: 1])
        then:
        result.error == 'Native form reported an error: Rule is busy; inspect the native editor and logs'
    }

    def 'transient context retains execution descriptors without field values messages or option labels'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: 'Native help text']
        when:
        def result = open()
        def field = script.class.getDeclaredField('NATIVE_FORM_CONTEXTS')
        field.accessible = true
        def cached = field.get(null).values().first()
        then:
        result.success
        cached.fields.selection.optionKeys == ['a', 'b']
        !cached.fields.values().any { it.containsKey('value') || it.containsKey('title') || it.containsKey('options') }
        !cached.containsKey('messages')
        cached.bytes <= 24576
        !JsonOutput.toJson(cached).contains('Alpha')
        !JsonOutput.toJson(cached).contains('private-password')
    }

    private void addButtons(int count, String prefix = 'b') {
        (0..<count).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "${prefix}${i}".toString(), type: 'button', title: "Button ${i}".toString(), submitOnChange: true]
        }
    }

    def 'a page past the control bound runs within the call, is not kept, and returns its fields compactly'() {
        given:
        addButtons(260)
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'open'],
            [kind: 'submit', expectPage: 'edit', activate: 'b5||']
        ]])
        then:
        result.success
        result.completed == [[kind: 'open', page: 'edit', retained: false], [kind: 'submit', page: 'edit', retained: false]]
        calls.find { it.path == '/installedapp/btn' }.body.name == 'b5'
        !result.containsKey('closed')
        result.compact == true
        result.oversizedNote.contains('in one call') && result.oversizedNote.contains('16 steps')
        !result.containsKey('note')
        result.notRetained.reason == 'more than 256 fields or controls'
        result.notRetained.controls > 256
        !result.notRetained.containsKey('bytes')
        result.buttons['Button 5'] == ['b5||']
        result.controls.every { (it.keySet() - ['controlId', 'title', 'kind', 'page', 'confirmation', 'submitOnChange', 'disabled']).empty }
        allControls(result).find { it.controlId.startsWith('_action_update') }.kind == 'navigation'
        allControls(result).find { it.kind == 'href' }.page == 'next'
        result.fields.find { it.name == 'selection' }.options == [[value: 'a', label: 'Alpha'], [value: 'b', label: 'Beta']]
        cachedContexts().isEmpty()
    }

    def 'a page past the field bound returns its fields compactly, long option lists as a count'() {
        given:
        (0..<260).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "f${i}".toString(), type: 'enum', title: "Field ${i}".toString(),
                description: 'A long description that the compact reply leaves out ' * 4, options: (0..<40).collect { [("o${it}".toString()): "Option ${it}".toString()] }]
        }
        when:
        def result = open()
        then:
        result.success
        result.notRetained.fields > 256
        result.compact == true
        def field = result.fields.find { it.name == 'f7' }
        field.optionCount == 40
        !field.containsKey('options') && !field.containsKey('description')
        field.title == 'Field 7' && field.type == 'enum'
        result.fields.find { it.name == 'selection' }.options.size() == 2
    }

    def 'a compact page keeps what a submit is checked against, hides a download-only file, and keeps requested device choices'() {
        given:
        addButtons(260)
        devices = (1..40).collect { [id: it + 100, label: "Device ${it}".toString()] }
        model.configPage.sections[0].input << [element: 'input', name: 'export', type: 'download-text', filename: 'rules.json', filecontent: 'x' * 500]
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open']], optionsFor: ['devices']])
        then:
        result.compact == true
        result.fields.find { it.name == 'count' }.range == '0..10'
        result.fields.find { it.name == 'credential' }.redacted == true
        def export = result.fields.find { it.name == 'export' }
        export.supported == false && export.valueLength == 500 && !export.containsKey('value') && export.filename == 'rules.json'
        result.fields.find { it.name == 'devices' }.options.size() > 32
        !result.fields.find { it.name == 'devices' }.containsKey('optionCount')
    }

    // What a client receives once the server renders a tool result: the result itself, or the server's replacement
    // for one that passes the response limit.
    private Map rendered(Map result) {
        def response = script._renderToolResult(1, 'hub_set_native_app', 'hub_set_native_app', [:], result)
        String json = response instanceof Map && response.__preserialized ? response.__preserialized : JsonOutput.toJson(response)
        def parsed = new groovy.json.JsonSlurper().parseText(json)
        new groovy.json.JsonSlurper().parseText(parsed.result.content[0].text) as Map
    }

    def 'a compact reply too large to send shortens the control titles, keeping the state at their end, and reaches the client whole'() {
        given:
        (0..<300).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "b${i}".toString(), type: 'button', title: "\"B${i}\" ".toString() + ('"q" ' * 60) + 'Will Be Activated', submitOnChange: true]
            model.configPage.sections[0].input << [element: 'paragraph', title: "Message ${i}".toString()]
        }
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'open'], [kind: 'submit', expectPage: 'edit', activate: 'b5||']]])
        def received = rendered(result)
        then:
        calls.find { it.path == '/installedapp/btn' }.body.name == 'b5'
        result.success
        result.completed == [[kind: 'open', page: 'edit', retained: false], [kind: 'submit', page: 'edit', retained: false]]
        result.backup.skipped == true
        !result.containsKey('closed') && result.notRetained.controls > 256
        result.page.name == 'edit'
        def b5 = allControls(result).find { it.controlId == 'b5||' }
        b5.title.startsWith('"B5" ') && b5.title.endsWith('Will Be Activated') && b5.title.length() == 63
        allControls(result).any { it.controlId.startsWith('_action_update') }
        !result.containsKey('controlIds')
        and: 'the fields, in compact form, and the messages are kept'
        result.fields*.name.containsAll(['count', 'selection'])
        result.fields.find { it.name == 'count' }.range == '0..10'
        result.fields.every { !it.containsKey('description') }
        result.messages.contains('Message 5') && result.messages.contains('Message 299')
        result.oversizedNote.contains('shortens each control title')
        result.compact == true
        !received.responseTooLarge
        received.completed.size() == 2
    }

    def 'a page whose controlIds alone are too large to send returns the outcome alone, which reaches the client whole'() {
        given:
        (0..<300).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "b${i}_".toString() + ('n' * 400), type: 'button', title: "B${i}".toString(), submitOnChange: true]
        }
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open'], [kind: 'submit', expectPage: 'edit', fields: [count: 1]]]])
        def received = rendered(result)
        then:
        result.success
        result.completed.size() == 2
        result.containsKey('backup') && !result.containsKey('closed') && result.notRetained
        result.page.name == 'edit'
        !result.containsKey('controlIds') && !result.containsKey('controls') && !result.containsKey('fields') && !result.containsKey('unsupported')
        result.oversizedNote.contains('its controls, its controlIds and unsupported')
        result.compact == true
        !received.responseTooLarge
        received.completed.size() == 2
    }

    def 'the outcome keeps the defaults a submit posted'() {
        when:
        def reply = script._nfFitReply([success: true, appId: 42, completed: [[kind: 'submit', page: 'edit', retained: false]], backup: [skipped: true],
            defaultsPosted: ['text'], defaultsNotPosted: [[name: 'x', reason: 'r']], notRetained: [reason: 'r'], page: [name: 'edit'],
            controls: (0..<1500).collect { [controlId: "c${it}_".toString() + ('n' * 20), title: it.toString().padRight(60, 'T')] }, fields: [], messages: [], oversizedNote: 'N'], 'appId')
        then:
        reply.defaultsPosted == ['text']
        reply.defaultsNotPosted == [[name: 'x', reason: 'r']]
        reply.controlIds.size() == 1500
    }

    def 'a failed call whose reply would pass the response limit still reaches the client with completed and remainingSteps'() {
        given:
        Map base = [success: false, appId: 42, partial: true, completed: [[kind: 'open', page: 'edit']], reopenRequired: true, remainingSteps: 1, backup: [skipped: true]]
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def small = script._nfFitPageless(base + [error: 'boom'], 'appId')
        def counted = script._nfFitPageless(base + [error: 'boom', defaultsPosted: ['a'], defaultsNotPosted: rejected], 'appId')
        def cut = script._nfFitPageless(base + [error: 'H' * 3000 + 'E' * 144000 + 'T' * 3000, defaultsNotPosted: rejected], 'appId')
        def received = rendered(cut)
        then:
        small == base + [error: 'boom']
        !counted.containsKey('defaultsNotPosted') && counted.defaultsNotPostedCount == 400 && counted.defaultsPostedCount == 1
        counted.error == 'boom'
        cut.error.startsWith('H' * 3000) && cut.error.endsWith('T' * 500)
        cut.error.contains('[... 146500 characters cut to fit the response limit ...]')
        cut.defaultsNotPostedCount == 400 && !cut.containsKey('defaultsPostedCount')
        [counted, cut].every { script._toolResultEnvelopeBytes(it) <= script._responseSizeLimitBytes() - 2048 }
        !received.responseTooLarge
        received.completed == [[kind: 'open', page: 'edit']] && received.remainingSteps == 1 && received.reopenRequired == true
    }

    def 'a failure reply counts the defaults before it cuts an error that would then fit'() {
        given:
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, completed: [], remainingSteps: 1, error: 'E' * 10000, defaultsNotPosted: rejected], 'appId')
        then:
        reply.error == 'E' * 10000
        reply.defaultsNotPostedCount == 400
    }

    def 'a failure reply whose note alone passes the limit cuts the note and keeps a short error'() {
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, partial: true, completed: [[kind: 'open', page: 'edit']], reopenRequired: true,
            remainingSteps: 1, backup: [skipped: true], error: 'short', note: 'H' * 3000 + 'N' * 144000 + 'T' * 500, createdAppId: 77], 'appId')
        then:
        reply.error == 'short'
        reply.note.startsWith('H' * 3000) && reply.note.endsWith('T' * 500) && reply.note.contains('characters cut to fit the response limit')
        reply.createdAppId == 77 && !reply.containsKey('responseLimitNote')
        !rendered(reply).responseTooLarge
    }

    def 'a reply whose kept text still passes the limit becomes the minimal reply, with the error cut and the one-call advice'() {
        given:
        Map success = [success: false, ruleId: 42, completed: [[kind: 'submit', page: 'edit', retained: false]], backup: [skipped: true],
            compact: true, notRetained: [reason: 'r'], fieldsNotLanded: ['label'], error: 'L' * 150000, page: [name: 'edit'],
            controls: [[controlId: 'c', title: 'T']], oversizedNote: 'Too large to keep; send its steps in one call.']
        Map failure = [success: false, appId: 42, partial: true, completed: [[kind: 'open', page: 'edit']], reopenRequired: true, remainingSteps: 1,
            backup: [skipped: true], error: 'short', localVariablesError: 'X' * 150000, createdAppId: 77, defaultsNotPosted: [[name: 'x', reason: 'r']]]
        when:
        def done = script._nfFitReply(success, 'ruleId')
        def failed = script._nfFitPageless(failure, 'appId')
        then:
        done.keySet() == ['success', 'ruleId', 'completed', 'page', 'backup', 'notRetained', 'compact', 'fieldsNotLanded', 'error', 'responseLimitNote'] as Set
        done.page == [name: 'edit']
        done.error.length() < 1100 && done.error.endsWith('L' * 300)
        done.responseLimitNote.endsWith(' Too large to keep; send its steps in one call.')
        failed.keySet() == ['success', 'appId', 'partial', 'completed', 'remainingSteps', 'reopenRequired', 'backup', 'createdAppId', 'defaultsNotPostedCount', 'error', 'responseLimitNote'] as Set
        failed.error == 'short' && !failed.responseLimitNote.contains('in one call')
        [done, failed].every { !rendered(it).responseTooLarge && rendered(it).completed.size() == 1 }
    }

    def 'a minimal reply that still passes the limit keeps each step kind, the backup key and the short status keys'() {
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, partial: true, reopenRequired: true, completed: [[kind: 'open', page: 'edit']], remainingSteps: 1,
            createdAppId: 77, backup: [backupKey: 'rm-rule_42_x', detail: 'B' * 150000], error: 'boom'], 'appId')
        then:
        reply == [success: false, appId: 42, partial: true, reopenRequired: true, remainingSteps: 1, createdAppId: 77, completed: [[kind: 'open']],
                  backup: [backupKey: 'rm-rule_42_x'], error: 'boom', responseLimitNote: reply.responseLimitNote]
        reply.responseLimitNote.startsWith('Even the minimal reply is too long for the response limit, so this reply keeps only the kind of each step')
        !rendered(reply).responseTooLarge
    }

    def 'the minimal failure reply keeps the note that says the error is only partly masked'() {
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, completed: [], remainingSteps: 1, error: 'E' * 3000,
            note: 'App Status could not be read' + 'n' * 3000, localVariablesError: 'X' * 150000], 'appId')
        then:
        reply.containsKey('responseLimitNote')
        reply.note.startsWith('App Status could not be read') && reply.note.length() < 1100
        reply.error.length() < 1100
    }

    def 'a failure reply whose note overflows cuts only the note when that fits, keeping a long error whole'() {
        when:
        def reply = script._nfFitPageless([success: false, appId: 42, completed: [], remainingSteps: 1, error: 'E' * 10000, note: 'N' * 150000], 'appId')
        then:
        reply.error == 'E' * 10000
        reply.note.contains('characters cut to fit the response limit')
    }

    def 'shortened titles with the defaults reports as counts come back when both overflow together'() {
        given:
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def reply = script._nfFitReply([success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], defaultsNotPosted: rejected, unsupported: [],
            controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: 'H' * 22 + 'q' * 200 + 'Will Be Activated' + 'x' * 23] }, fields: [], oversizedNote: 'N'], 'appId')
        then:
        reply.controls.size() == 300 && allControls(reply).every { it.title.length() == 63 && it.title.endsWith('Will Be Activated' + 'x' * 23) }
        reply.defaultsNotPostedCount == 400 && !reply.containsKey('controlIds')
        reply.oversizedNote.contains('shortens each control title') && reply.oversizedNote.contains('defaults reports as counts')
    }

    def 'a middle cut hides an access token before cutting, so a cut cannot strip the label and keep the token'() {
        given:
        String token = 'a1b2c3d4-e5f6-7890-abcd-ef1234567890'
        String text = 'X' * 1000 + ' http://h/apps/api/1/x?access_token=' + token + '&pad=' + 'p' * 59
        when:
        settingsMap.redactAccessTokens = on
        String cut = script._cutTextMiddle(text, 400, 100, 0, null)
        then:
        cut.contains(token) == !on
        cut.contains('characters cut to fit the response limit')
        where:
        on << [true, false]
    }

    def 'a middle cut hides a client token even when the cut drops the clientTokens name that marks it'() {
        given:
        String token = 'c0ffee00-1111-2222-3333-444455556666'
        String text = 'H' * 500 + ' clientTokens ' + 'X' * 1000 + ' {"token":"' + token + '"} ' + 'p' * 40
        settingsMap.redactAccessTokens = true
        expect:
        !script._cutTextMiddle(text, 400, 100, 0, null).contains(token)
    }

    def 'the minimal reply cuts a long error in the middle, marking the cut in the text even after an earlier quoted cut'() {
        given:
        String marker = 'characters cut to fit the response limit ...]'
        String error = 'quoted: [... 5 ' + marker + ' ' + 'E' * 3000
        Closure fits = { Map reply -> script._toolResultEnvelopeBytes(reply) <= script._responseSizeLimitBytes() - 2048 }
        when:
        def reply = script._nfMinimalReply([success: false, appId: 42, completed: [], remainingSteps: 1, error: error], 'appId', fits, null)
        then:
        reply.error.count(marker) == 2
        reply.responseLimitNote.contains('cuts a long error or note in the middle')
    }

    def 'the minimal reply leaves an error whole when redaction alone made it short enough'() {
        given:
        settingsMap.redactAccessTokens = true
        String error = 'E' * 960 + ' access_token=c0ffee00-1111-2222-3333-444455556666'
        Closure fits = { Map reply -> script._toolResultEnvelopeBytes(reply) <= script._responseSizeLimitBytes() - 2048 }
        when:
        def reply = script._nfMinimalReply([success: false, appId: 42, completed: [], remainingSteps: 1, error: error], 'appId', fits, null)
        then:
        !reply.error.contains('characters cut')
        !reply.error.contains('c0ffee00')
    }

    def 'a middle cut never splits a character at either end, and never makes text longer'() {
        given:
        String emoji = new String(Character.toChars(0x1F4A1))
        expect: 'a pair straddling the tail boundary is dropped whole'
        script._cutTextMiddle('x' * 30 + emoji + 'y' * 39, 20, 40, 4, '...') == 'x' * 20 + '...' + 'y' * 39
        and: 'a pair straddling the head boundary is dropped whole'
        script._cutTextMiddle('x' * 19 + emoji + 'y' * 50, 20, 40, 4, '...') == 'x' * 19 + '...' + 'y' * 40
        and: 'a cut that would save no more than its marker adds leaves the text whole'
        script._cutTextMiddle('E' * 1030, 700, 300, 0, null) == 'E' * 1030
        and: 'no room cuts as soon as the saving is real'
        script._cutTextMiddle('E' * 1200, 700, 300, 0, null) =='E' * 700 + ' [... 200 characters cut to fit the response limit ...] ' + 'E' * 300
    }

    def 'the minimal reply cuts an error just over 1000 characters, keeps labelRestored and leaves a short note whole'() {
        when:
        def reply = script._nfFitReply([success: true, ruleId: 42, completed: [[kind: 'submit', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], labelRestored: true, note: 'label put back', error: 'E' * 1200, localVariablesError: 'X' * 150000,
            page: [name: 'edit'], controls: [], oversizedNote: 'O'], 'ruleId')
        then:
        reply.containsKey('responseLimitNote')
        reply.error.contains('[... 200 characters cut')
        reply.note == 'label put back' && reply.labelRestored == true
        reply.responseLimitNote.startsWith('Even the outcome is too long for the response limit')
        !reply.containsKey('localVariablesError') && reply.responseLimitNote.contains('leaves out the page\'s title and content and localVariablesError, if any, and cuts')
        reply.responseLimitNote.endsWith('Inspect the app before acting again. O')
        and: 'it says it counts the defaults only when there are defaults reports, and never that a controlsFor id is missing'
        def counted = script._nfFitReply([success: true, ruleId: 42, completed: [[kind: 'submit', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], localVariablesError: 'X' * 150000, defaultsPosted: ['a', 'b'],
            page: [name: 'edit'], controls: [], oversizedNote: 'O'], 'ruleId', ['absent'])
        counted.defaultsPostedCount == 2 && !counted.containsKey('defaultsPosted')
        counted.responseLimitNote.contains('localVariablesError, if any, gives the defaults reports as counts, and cuts')
        !counted.responseLimitNote.contains('controlsFor')
    }

    def 'a failure cuts the note before the vendor error, and the last-resort reply says it was cut'() {
        when:
        def noteFirst = script._nfFitPageless([success: false, appId: 42, completed: [], remainingSteps: 1, error: 'E' * 40000, note: 'N' * 80000], 'appId')
        def lastResort = script._nfFitPageless([success: false, appId: 42, completed: [[kind: 'submit', page: 'edit']], remainingSteps: 0, closed: true,
            backup: [detail: 'B' * 150000], error: 'boom'], 'appId')
        then:
        noteFirst.error == 'E' * 40000 && noteFirst.note.contains('characters cut to fit the response limit')
        lastResort.error == 'boom' && lastResort.containsKey('responseLimitNote')
    }

    def 'a title is shortened only past 64 characters, never splits a character, and a missing or non-text title is left alone'() {
        given:
        String emoji = new String(Character.toChars(0x1F4A1))
        when:
        def reply = script._nfFitReply([success: true, appId: 42, completed: [], compact: true, notRetained: [reason: 'r'], page: [name: 'edit'], oversizedNote: 'N',
            controls: [[controlId: 'a||', title: 'A' * 64], [controlId: 'b||', title: 'B' * 65], [controlId: 'c||'], [controlId: 'd||', title: 7],
                       [controlId: 'e||', title: 'E' * 19 + emoji + 'e' * 100]] + (0..<300).collect { [controlId: "x${it}||".toString(), title: it.toString().padRight(400, 'X')] }], 'appId')
        Map byId = reply.controls.collectEntries { [(it.controlId): it] }
        then:
        byId['a||'].title == 'A' * 64
        byId['b||'].title == 'B' * 20 + '...' + 'B' * 40
        !byId['c||'].containsKey('title')
        byId['d||'].title == 7
        byId['e||'].title == 'E' * 19 + '...' + 'e' * 40
    }

    def 'a shortened oversized reply keeps each compact field, with a long text value as its length, and cuts a long message in the middle'() {
        given:
        List fields = [[name: 'note1', type: 'text', title: 'Note', value: 'hello', required: false, submitOnChange: true],
                       [name: 'edge', type: 'text', title: 'Edge', value: 'e' * 200],
                       [name: 'body', type: 'textarea', title: 'T' * 100, value: 'v' * 201, multiple: false],
                       [name: 'export', type: 'download-text', supported: false, valueLength: 500],
                       [name: 'pick', type: 'enum', title: 'Pick', value: 'a', optionCount: 40],
                       [name: 'devs', type: 'capability.switch', title: 'Devs', value: ['1', '2'], multiple: true, options: (1..32).collect { [value: "${it}".toString(), label: 'L'] }]]
        when:
        def reply = script._nfFitReply([success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], oversizedNote: 'N', unsupported: [], fields: fields,
            messages: ['pressed: none', 'N' * 360, 'P' * 361, 'M' * 1000],
            controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: it.toString().padRight(400, 'T')] }], 'appId')
        Map byName = reply.fields.collectEntries { [(it.name): it] }
        then:
        reply.fields*.name == fields*.name
        [byName.note1, byName.edge, byName.export, byName.pick, byName.devs] == [fields[0], fields[1], fields[3], fields[4], fields[5]]
        byName.body == [name: 'body', type: 'textarea', title: 'T' * 100, multiple: false, valueLength: 201]
        reply.messages[0] == 'pressed: none' && reply.messages[1] == 'N' * 360
        reply.messages[2].contains('[... 61 characters cut')
        reply.messages[3].startsWith('M' * 200) && reply.messages[3].endsWith('M' * 100) && reply.messages[3].contains('[... 700 characters cut')
        reply.controls.size() == 300
    }

    def 'when the fields are what overflows, the shortened controls come back without fields or messages, and then the controlIds alone'() {
        given:
        Map base = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], oversizedNote: 'N', unsupported: [], messages: ['m'],
            fields: (0..<600).collect { [name: "f${it}".toString(), type: 'text', value: 'v' * 190] }]
        when:
        def titled = script._nfFitReply(base + [controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: it.toString().padRight(400, 'T')] }], 'appId')
        def ids = script._nfFitReply(base + [controls: (0..<1500).collect { [controlId: "c${it}".toString(), title: it.toString().padRight(60, 'T')] }], 'appId')
        then:
        !titled.containsKey('fields') && !titled.containsKey('messages') && !titled.containsKey('controlIds')
        titled.controls.size() == 300 && allControls(titled).every { it.title.length() == 63 }
        titled.oversizedNote.contains('its fields and messages and shortens each control title')
        !ids.containsKey('fields') && !ids.containsKey('messages') && !ids.containsKey('controls')
        ids.controlIds.size() == 1500
        ids.oversizedNote.contains('its fields, its messages and') && ids.oversizedNote.contains('lists only its controlIds')
    }

    def 'controlsFor keeps the named controls whole beside the controlIds, and alone when even the controlIds cannot fit'() {
        given:
        Map base = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], oversizedNote: 'N', unsupported: [], messages: [], fields: []]
        List longIds = (0..<300).collect { "b${it}_".toString() + ('n' * 400) }
        when:
        def ids = script._nfFitReply(base + [controls: (0..<1500).collect { [controlId: "c${it}".toString(), title: 'T' * 60, kind: 'link', page: 'p'] }], 'appId', ['c7', 'c9', 'absent'])
        def alone = script._nfFitReply(base + [controls: longIds.collect { [controlId: it, title: 'B'] }], 'appId', [longIds[1]])
        def many = script._nfFitReply(base + [controls: longIds.collect { [controlId: it, title: 'B'] }], 'appId', longIds.take(32))
        def unmatched = script._nfFitReply(base + [controls: (0..<1500).collect { [controlId: "c${it}".toString(), title: it.toString().padRight(60, 'T')] }], 'appId', ['absent'])
        then:
        ids.controlIds.size() == 1500
        ids.controls == [[controlId: 'c7', title: 'T' * 60, kind: 'link', page: 'p'], [controlId: 'c9', title: 'T' * 60, kind: 'link', page: 'p']]
        ids.oversizedNote.contains('lists only its controlIds (except the controls named in controlsFor, which come back whole)')
        alone.controls == [[controlId: longIds[1], title: 'B']] && !alone.containsKey('controlIds')
        alone.oversizedNote.contains('every control except those named in controlsFor')
        many.controls == longIds.take(32).collect { [controlId: it, title: 'B'] } && !many.containsKey('controlIds') && !many.containsKey('unsupported')
        many.oversizedNote.contains('its fields, its messages, its controlIds, unsupported and every control except those named in controlsFor;')
        !unmatched.containsKey('controls') && unmatched.controlIds.size() == 1500
        unmatched.oversizedNote.contains('lists only its controlIds (no controlId in controlsFor is on this page)')
        and: 'an unmatched controlsFor says so where titles are shortened and where nothing fits but the outcome'
        def unmatchedTitles = script._nfFitReply(base + [controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: it.toString().padRight(400, 'T')] }], 'appId', ['absent'])
        allControls(unmatchedTitles).every { it.title.length() == 63 }
        unmatchedTitles.oversizedNote.contains('first 20 and last 40 (no controlId in controlsFor is on this page)')
        def unmatchedOutcome = script._nfFitReply(base + [controls: longIds.collect { [controlId: it, title: 'B'] }], 'appId', ['absent'])
        !unmatchedOutcome.containsKey('controls') && !unmatchedOutcome.containsKey('controlIds')
        unmatchedOutcome.oversizedNote.contains("no controlId in controlsFor is on this page, so name ones that are, or change this page in the hub's own UI)")
        and: 'named controls too large to list are dropped with the rest, and the note says to name fewer or use the hub UI'
        def huge = script._nfFitReply(base + [controls: longIds.collect { [controlId: it, title: 'B' * 6000] }], 'appId', longIds.take(32))
        !huge.containsKey('controls') && !huge.containsKey('controlIds')
        huge.oversizedNote.contains("the controls named in controlsFor too, so name fewer, or change this page in the hub's own UI)")
    }

    def 'controlsFor keeps a named control whole on a page kept for the next call whose reply is shortened'() {
        given:
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit'], unsupported: [], messages: [],
            fields: (0..<200).collect { [name: "f${it}".toString(), type: 'text', value: 'v' * 190, description: 'D' * 300] },
            controls: (0..<200).collect { [controlId: "b${it}||".toString(), title: "H${it} ".toString() + 'q' * 400 + ' Will Be Activated', kind: 'button'] }]
        when:
        def reply = script._nfFitRetained(result, 'appId', [], ['b3||'])
        then:
        !reply.containsKey('oversizedNote')
        reply.responseLimitNote.startsWith('This page is kept for the next call.')
        reply.responseLimitNote.contains('shortens each control title over 64 characters to its first 20 and last 40 (except the controls named in controlsFor, which come back whole)')
        reply.controls.contains(result.controls[3])
        allControls(reply).find { it.controlId == 'b4||' }.title.length() == 63
    }

    def 'a long page title is cut in the middle, so the page\'s fields and controls still come back'() {
        given:
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit', title: 'T' * 120000], unsupported: [], messages: [],
            fields: [[name: 'f1', type: 'text', value: 'v']],
            controls: [[controlId: 'b1||', title: 'One', kind: 'button', submitOnChange: true], [controlId: 'b2||', title: 'Two', kind: 'button', submitOnChange: true]]]
        when:
        def named = script._nfFitRetained(result, 'appId', [], ['b1||'])
        def unnamed = script._nfFitRetained(result, 'appId', [], [])
        then:
        [named, unnamed].every { reply ->
            reply.page.name == 'edit' && reply.page.title.length() < 1000 && reply.page.title.startsWith('T' * 200) && reply.page.title.contains('characters cut') &&
                reply.fields == result.fields && reply.controls == result.controls && !reply.containsKey('compact') &&
                reply.responseLimitNote.contains('cuts the middle of the page title') && !reply.containsKey('oversizedNote')
        }
    }

    def 'a long page title is cut before the controls named in controlsFor are dropped, and then left out before them'() {
        given: 'a named control whose title leaves room for the outcome and the page name, but not for a cut page title'
        int room = script._responseSizeLimitBytes() - 2048
        Map control = [controlId: 'b1||', title: '', kind: 'button', submitOnChange: true]
        Map bare = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit'], compact: true, controls: [control],
            responseLimitNote: "This page is kept for the next call. The page is too large to show within the response limit, so this reply leaves out its fields, its messages, its controlIds, unsupported, the page's title and every control except those named in controlsFor; the steps listed in completed ran."]
        control.title = 'B' * (room - (script._toolResultEnvelopeBytes(bare) as int) - 50)
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit', title: 'T' * 120000], unsupported: [], messages: [],
            fields: [], controls: [control]]
        when:
        def reply = script._nfFitRetained(result, 'appId', [], ['b1||'])
        then:
        reply.page == [name: 'edit']
        reply.controls == result.controls
        reply.responseLimitNote.contains("its fields, its messages, its controlIds, unsupported, the page's title and every control except those named in controlsFor")
    }

    def 'a page that would take the shared cache past 96 KiB comes back whole and unkept, and one that brings it to exactly 96 KiB is kept'() {
        given: 'the page\'s own kept size, then four other callers whose pages, each within the per-page bound, leave exactly room for it'
        assert open().success
        int size = cachedContexts().values().first().bytes as int
        Closure seed = { int extra ->
            cachedContexts().clear()
            cachedContexts().putAll((1..3).collectEntries { n -> [("other${n}".toString()): [appId: 99L, expires: Long.MAX_VALUE, bytes: 24576]] })
            cachedContexts().put('other4', [appId: 99L, expires: Long.MAX_VALUE, bytes: 98304 - 3 * 24576 - size + extra])
        }
        when:
        seed(0)
        def fitting = open()
        seed(1)
        def result = open()
        then:
        fitting.success && fitting.completed == [[kind: 'open', page: 'edit']] && !fitting.containsKey('notRetained')
        result.success && result.completed == [[kind: 'open', page: 'edit', retained: false]]
        result.notRetained.full == true && result.notRetained.reason.startsWith('the shared form cache is full: it would pass 96 KiB with this page')
        result.notRetained.cachedBytes == 98304 - size + 1 && result.notRetained.cachedCallers == 4 && result.notRetained.bytes == size
        !result.containsKey('compact') && result.buttons.Apply == ['apply||clicked']
        result.oversizedNote.startsWith('The shared form cache is full, so this page is not kept between calls and ran within this call only.')
        cachedContexts().keySet() == ['other1', 'other2', 'other3', 'other4'] as Set
    }

    def 'a page left out of a full shared cache whose reply passes the limit is shortened under oversizedNote, keeping why it was not kept'() {
        given:
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], page: [name: 'edit'], unsupported: [],
            notRetained: [reason: 'the shared form cache is full', full: true], oversizedNote: 'The shared form cache is full, so this page is not kept.',
            messages: ['M' * 120000], fields: [], controls: [[controlId: 'b1||', title: 'One', kind: 'button', submitOnChange: true]]]
        when:
        def reply = script._nfFitRetained(result, 'appId', [], [])
        then:
        !reply.containsKey('messages') && reply.controls == result.controls && !reply.containsKey('responseLimitNote')
        reply.oversizedNote.startsWith(result.oversizedNote) && reply.oversizedNote.contains("leaves out the page's messages")
    }

    def 'a call whose page is left out of a full shared cache and whose reply passes the limit drops what it must, not the page\'s controls'() {
        given:
        cachedContexts().putAll((1..8).collectEntries { n -> [("other${n}".toString()): [appId: 99L, expires: Long.MAX_VALUE, bytes: 10]] })
        model.configPage.sections[0].input << [element: 'paragraph', title: 'P' * 120000]
        when:
        def result = open()
        then:
        result.success && result.notRetained.full == true && !result.containsKey('messages')
        result.buttons.Apply == ['apply||clicked']
        result.oversizedNote.endsWith("This reply would pass the response limit, so it leaves out the page's messages.")
    }

    def 'a full shared cache gives up the kept pages of apps deleted since, and keeps one whose app cannot be checked, saying so'() {
        given: 'eight other callers: two keep pages of an app since deleted, one of an app that cannot be looked up'
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message] }
        cachedContexts().putAll((1..8).collectEntries { n -> [("other${n}".toString()): [appId: n <= 2 ? 77L : n == 3 ? 78L : 99L, expires: Long.MAX_VALUE, bytes: 10]] })
        script.metaClass.getAppByAppId = { Long id -> id == 77L ? null : id == 78L ? { throw new IllegalStateException('lookup failed') }() : [id: id, appType: [namespace: 'hubitat'], disabled: false] }
        when:
        def result = open()
        then:
        result.success && result.completed == [[kind: 'open', page: 'edit']] && !result.containsKey('notRetained')
        cachedContexts().keySet() == ((3..8).collect { "other${it}".toString() } + [script._nfCallerKey()]) as Set
        records.any { it.level == 'warn' && it.message.contains('Could not check whether app 78 of a kept form page still exists: java.lang.IllegalStateException') }
    }

    def 'a page too large to keep whose reply passes the limit only for its title gets the title cut and nothing else'() {
        given:
        Map result = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], page: [name: 'edit', title: 'T' * 120000], unsupported: [],
            notRetained: [reason: 'more than 256 fields or controls'], compact: true, oversizedNote: 'This page is too large to keep.', messages: ['m'], fields: [],
            controls: [[controlId: 'b1||', title: 'B' * 100]]]
        when:
        def reply = script._nfFitReply(result, 'appId')
        then:
        reply.page.title.length() < 1000 && reply.page.title.contains('characters cut')
        reply.controls == result.controls && reply.messages == ['m']
        reply.oversizedNote.startsWith(result.oversizedNote) && reply.oversizedNote.contains('cuts the middle of the page title')
    }

    def 'controlsFor keeps a named control\'s whole title where the others are shortened, through dispatch (#tool, useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        if (tool == 'hub_set_rule') {
            script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'hubitat', name: 'Rule-5.1'], disabled: false] }
            script.metaClass._nrHandle = { Long id -> [getAllLocalVars: { -> [:] }] as Expando }
        }
        String title = '"B5" ' + ('"q" ' * 60) + 'Will Be Activated'
        (0..<300).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "b${i}".toString(), type: 'button', title: "\"B${i}\" ".toString() + ('"q" ' * 60) + 'Will Be Activated', submitOnChange: true]
            model.configPage.sections[0].input << [element: 'paragraph', title: "Message ${i}".toString()]
        }
        Map payload = [operation: 'form', (idKey): 42, confirm: true, args: [steps: [[kind: 'open']], controlsFor: ['b5||']]]
        when:
        def response = useGateways ? mcpDriver.callTool('hub_manage_native_rules_and_apps', [tool: tool, args: payload]) : mcpDriver.callTool(tool, payload)
        def inner = mcpDriver.parseInner(response)
        then:
        response.result.isError != true
        inner.success && inner.notRetained && inner.compact == true
        allControls(inner).find { it.controlId == 'b5||' }.title == title
        allControls(inner).find { it.controlId == 'b6||' }.title.length() == 63
        inner.oversizedNote.contains('(except the controls named in controlsFor, which come back whole)')
        where:
        tool                 | idKey    | useGateways
        'hub_set_native_app' | 'appId'  | true
        'hub_set_native_app' | 'appId'  | false
        'hub_set_rule'       | 'ruleId' | true
        'hub_set_rule'       | 'ruleId' | false
    }

    def 'controlsFor must be a list of at most 32 controlIds, checked before anything is sent'() {
        when:
        script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open']], controlsFor: value])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'controlsFor must contain at most 32 controlIds'
        calls.isEmpty()
        where:
        value << [['x'] * 33, [5]]
    }

    def 'a kept rule page whose fields and messages overflow takes the shortened-controls step with its own lead, and counts the defaults when they overflow too'() {
        given: 'a page within the bounds a kept page has (no more than 256 fields or controls)'
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def reply = script._nfFitRetained([success: true, ruleId: 42, completed: [[kind: 'submit', page: 'edit']], page: [name: 'edit'],
            unsupported: [], messages: (0..<300).collect { 'M' * 350 }, defaultsNotPosted: rejected,
            fields: (0..<200).collect { [name: "f${it}".toString(), type: 'text', value: 'v' * 190] },
            controls: (0..<200).collect { [controlId: "b${it}||".toString(), title: 'H' * 22 + 'q' * 300 + 'Will Be Activated', kind: 'button', submitOnChange: true] }], 'ruleId', [])
        then:
        reply.ruleId == 42 && reply.controls.size() == 200 && !reply.containsKey('fields') && !reply.containsKey('messages')
        reply.controls.every { it.title == 'H' * 20 + '...' + 'q' * 23 + 'Will Be Activated' }
        reply.compact == true
        reply.defaultsNotPostedCount == 400 && !reply.containsKey('defaultsNotPosted')
        reply.responseLimitNote.startsWith('This page is kept for the next call.')
        reply.responseLimitNote.contains('its fields and messages and shortens each control title') && reply.responseLimitNote.contains('defaults reports as counts')
        !reply.containsKey('oversizedNote')
    }

    def 'measuring a failure reply that cannot be measured returns it unchanged'() {
        given:
        Map failure = [success: false, appId: 42, completed: [], remainingSteps: 1, error: 'E' * 150000]
        int measured = 0
        script.metaClass._toolResultEnvelopeBytes = { Map result -> measured++; throw new IllegalStateException('unmeasurable') }
        when:
        def reply = script._nfFitPageless(failure, 'appId')
        then:
        reply.is(failure)
        measured > 0
    }

    def 'a page error too long for the response limit is cut, and the failure reply still reaches the client'() {
        given:
        model.configPage.error = 'X' * 150000
        when:
        def result = open()
        def received = rendered(result)
        then:
        !result.success
        result.error.contains('characters cut to fit the response limit')
        result.error.startsWith('Native form reported an error: XXX') && result.error.endsWith('; inspect the native editor and logs')
        !received.responseTooLarge
        received.completed == [] && received.remainingSteps == 1
    }

    def 'both fallbacks keep a rule id, a lost label, the locals warning and the page title'() {
        given:
        Map base = [success: false, ruleId: 42, completed: [[kind: 'submit', page: 'edit', retained: false]], backup: [skipped: true],
            fieldsNotLanded: ['label'], error: 'label lost', localVariablesError: 'locals unread', compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit', title: 'Edit'], fields: [], messages: ['m'], unsupported: ['u'], oversizedNote: 'N']
        when:
        def withIds = script._nfFitReply(base + [controls: (0..<1500).collect { [controlId: "c${it}".toString(), title: it.toString().padRight(60, 'T')] }], 'ruleId')
        def alone = script._nfFitReply(base + [controls: (0..<1500).collect { [controlId: "c${it}_".toString() + ('n' * 80), title: 'T'] }], 'ruleId')
        then:
        [withIds, alone].every { Map r ->
            r.success == false && r.ruleId == 42 && r.fieldsNotLanded == ['label'] && r.error == 'label lost' &&
                r.localVariablesError == 'locals unread' && r.page == [name: 'edit', title: 'Edit'] && r.compact == true
        }
        withIds.controlIds.size() == 1500 && withIds.unsupported == ['u']
        and: 'the control titles go before the fields and messages do'
        withIds.messages == ['m'] && withIds.fields == []
        withIds.oversizedNote.contains("any field's text value over 200 characters") && withIds.oversizedNote.contains('lists only its controlIds')
        !alone.containsKey('controlIds') && !alone.containsKey('messages') && !alone.containsKey('fields')
    }

    def 'when the defaults reports are what overflows, they become counts and the controlIds stay; repeated rejections appear once'() {
        given:
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def report = script._nfDefaultsReport(['a', 'a'], rejected + rejected)
        def reply = script._nfFitReply([success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit'], controls: (0..<1500).collect { [controlId: "c${it}".toString(), title: 'T' * 60] }, fields: [], oversizedNote: 'N'] + report, 'appId')
        then:
        report.defaultsPosted == ['a']
        report.defaultsNotPosted.size() == 400
        !reply.containsKey('defaultsNotPosted') && !reply.containsKey('defaultsPosted')
        reply.defaultsPostedCount == 1 && reply.defaultsNotPostedCount == 400
        reply.completed.size() == 1
        reply.controlIds.size() == 1500
        reply.oversizedNote.contains('lists only its controlIds (name a control in controlsFor to get it whole), and gives the defaults reports as counts')
        script._toolResultEnvelopeBytes(reply) <= script._responseSizeLimitBytes() - 2048
    }

    def 'a rejected default repeated with the same reason appears once, one field rejected for two reasons keeps both, and two fields with one reason keep both'() {
        given:
        List posted = ['a', 'b', 'a']
        List rejected = [[name: 'limit', reason: 'not a number'], [name: 'limit', reason: 'not a number'],
            [name: 'limit', reason: 'not true or false'], [name: 'count', reason: 'not a number']]
        when:
        def report = script._nfDefaultsReport(posted, rejected)
        then:
        report.defaultsPosted == ['a', 'b']
        report.defaultsNotPosted == [[name: 'limit', reason: 'not a number'], [name: 'limit', reason: 'not true or false'],
            [name: 'count', reason: 'not a number']]
        and: 'the lists passed in are left as they were'
        posted == ['a', 'b', 'a'] && rejected.size() == 4
    }

    def 'when the controlIds and the defaults reports both overflow, the outcome comes back alone with the counts'() {
        given:
        List rejected = (0..<400).collect { [name: "field${it}_".toString() + ('n' * 100), reason: 'R' * 200] }
        when:
        def reply = script._nfFitReply([success: true, appId: 42, completed: [[kind: 'open', page: 'edit', retained: false]], compact: true,
            notRetained: [reason: 'r'], page: [name: 'edit', title: 'Edit'], error: null, unsupported: ['u'], defaultsNotPosted: rejected,
            controls: (0..<1500).collect { [controlId: "c${it}_".toString() + ('n' * 80), title: 'T'] }, fields: [], oversizedNote: 'N'], 'appId')
        then:
        reply.defaultsNotPostedCount == 400 && !reply.containsKey('defaultsNotPosted')
        !reply.containsKey('controlIds') && !reply.containsKey('controls') && !reply.containsKey('unsupported')
        reply.page == [name: 'edit', title: 'Edit']
        reply.oversizedNote.contains("its controlIds and unsupported (name the controls you need in controlsFor to get them, or change this page in the hub's own UI), and gives the defaults reports as counts")
        script._toolResultEnvelopeBytes(reply) <= script._responseSizeLimitBytes() - 2048
    }

    def 'a compact reply within the response limit keeps every control'() {
        given:
        addButtons(260)
        when:
        def result = open()
        then:
        !result.containsKey('controlIds')
        !result.oversizedNote.contains('response limit')
        (0..<260).every { i -> allControls(result).find { it.controlId == "b${i}||".toString() } }
    }

    // Live (#693): Sonos Advanced Controller 0.22.0's Presets page draws its Create button without a name.
    def 'a button with no name that runs its own script is listed as unsupported, and the buttons beside it still work'() {
        given:
        Closure link = { String name, String label, String click ->
            "<div class='form-group'><input type='hidden' name='${name}.type' value='button'></div><div style='display:inline-block'><div class='submitOnChange' role='button' tabindex='0' aria-label='${label}' onclick=\"${click}\" style='cursor:pointer'>x</div></div><input type='hidden' name='settings[${name}]' value=''>"
        }
        model.configPage.sections[0].input << [element: 'paragraph', title:
            (link('', 'Create a Sonos preset', "event.preventDefault();document.getElementById('x').onclick()") + link('presetDelete|abc', 'Delete preset', 'buttonClick(this)')).toString()]
        when:
        def opened = open()
        def pressed = submit([:], 'presetDelete%7Cabc||')
        then:
        opened.success
        opened.unsupported.find { it.label == 'Create a Sonos preset' }.reason.startsWith("This button only runs the page's own script")
        opened.buttons['Delete preset'] == ['presetDelete%7Cabc||']
        pressed.success
        calls.find { it.path == '/installedapp/btn' }.body.name == 'presetDelete|abc'
    }

    def 'a button the hub asks the user about needs its exact confirmation text before it is pressed'() {
        given: "the hub's own confirm button"
        model.configPage.sections[0].input << [element: 'paragraph', title: script.buttonLinkWithConfirm('wipe', 'Wipe', 'Erase everything?')]
        when:
        def opened = open()
        calls.clear()
        def silent = submit([:], 'wipe||')
        then:
        opened.controls.find { it.controlId == 'wipe||' }.confirmation == 'Erase everything?'
        opened.confirmationNote.contains('You MUST show the user')
        !silent.success && silent.error.contains('Erase everything?')
        calls.empty
        when:
        assert open().success
        calls.clear()
        def pressed = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'edit', activate: 'wipe||', confirmation: 'Erase everything?']]])
        then:
        pressed.success
        calls[0].path == '/installedapp/btn' && calls[0].body.name == 'wipe'
    }

    def 'a confirmation sent with a control that asks for none, or with no control, is refused: #activate'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: script.buttonLink('plain', 'Plain', '', '', '', '15px')]
        assert open().success
        calls.clear()
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'edit', activate: activate, confirmation: 'Erase everything?']]])
        then:
        !result.success && result.error.contains('so nothing was sent') && result.error.contains(named)
        calls.empty
        where:
        activate  | named
        'plain||' | 'plain|| asks for no confirmation'
        null      | 'A confirmation needs activate'
    }

    def 'a page whose plain buttons fit once they are listed by title is returned whole'() {
        given:
        Map page = [success: true, appId: 42, completed: [[kind: 'open', page: 'edit']], page: [name: 'edit'], fields: [], messages: ['m'], unsupported: [],
                    controls: (0..<2500).collect { [controlId: "b${it}||".toString(), title: 'Edit this row'] }]
        when:
        def reply = script._nfFitRetained(page, 'appId', [])
        then:
        reply.buttons['Edit this row'].size() == 2500 && reply.controls == [] && reply.messages == ['m']
        !reply.containsKey('responseLimitNote')
    }

    def "a button drawn without the submitOnChange class reloads the page after the press, as the browser does"() {
        given: "HvacScheduler's buttons"
        model.configPage.sections[0].input << [element: 'paragraph', title: "<div class='form-group'><input type='hidden' name='bare.type' value='button'></div><div><div class='app-button-link' onclick='buttonClick(this); return false;'>Bare</div></div><input type='hidden' name='settings[bare]' value=''>"]
        when:
        def opened = open()
        calls.clear()
        def result = submit([:], 'bare||')
        then:
        opened.controls.find { it.controlId == 'bare||' } == [controlId: 'bare||', title: 'Bare', submitOnChange: false]
        result.success
        calls*.path == ['/installedapp/btn', '/installedapp/configure/json/42/main/edit']
    }

    def "a button is pressed only when its onclick starts with the hub's own call: #label"() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: "<div class='form-group'><input type='hidden' name='own.type' value='button'></div><div><div class='submitOnChange' onclick=${onclick} style='cursor:pointer'>Own</div></div><input type='hidden' name='settings[own]' value=''>".toString()]
        when:
        def opened = open()
        then:
        (opened.buttons?.Own == ['own||']) == pressable
        opened.unsupported*.label == (pressable ? [] : ['Own'])
        opened.unsupported.every { it.reason }
        where:
        label                                | onclick                                                                                  | pressable
        'as the hub draws it'                | "'buttonClick(this); return false;'"                                                     | true
        'with double quotes'                 | '"buttonClick(this)"'                                                                    | true
        "the app's own question around it"   | '"if (confirm(\'Erase?\')) buttonClick(this); return false;"'                            | false
        "the app's own function"             | '"event.preventDefault(); confirmButtonClick(this, \'Change type\', \'Continue?\');"'    | false
    }

    def "a button written in double quotes throughout is pressed as the hub's own is, between two of the hub's"() {
        given: "live: the hub's own markup in double quotes, which a browser presses"
        model.configPage.sections[0].input << [element: 'paragraph', title: (script.buttonLink('one', 'One', '', 'r1', '', '15px') +
            '<div class="form-group"><input type="hidden" name="dq.type" value="button"></div><div><div class="submitOnChange" onclick="buttonClick(this)" data-stateAttribute="r9">It\'s DQ</div></div><input type="hidden" name="settings[dq]" value="">' +
            script.buttonLink('two', 'Two', '', 'r2', '', '15px')).toString()]
        when:
        def opened = open()
        calls.clear()
        def pressed = submit([:], 'dq||r9')
        then:
        opened.buttons.subMap(['One', "It's DQ", 'Two']) == [One: ['one||r1'], "It's DQ": ['dq||r9'], Two: ['two||r2']]
        !opened.unsupported
        pressed.success
        calls.find { it.path == '/installedapp/btn' }.body.name == 'dq'
    }

    def "a button the hub cannot press is named by its text when it has no name"() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: script.buttonLink('', 'Empty name', '', '', '', '15px')]
        expect:
        open().unsupported*.label.contains('Empty name')
    }

    def "a confirm button without a question asks the page's own, and is not pressed silently"() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: script.buttonLinkWithConfirm('wipe', 'Wipe', '')]
        when:
        def opened = open()
        calls.clear()
        def silent = submit([:], 'wipe||')
        then:
        opened.controls.find { it.controlId == 'wipe||' }.confirmation == 'Are you sure?'
        !silent.success && silent.error.contains('Are you sure?')
        calls.empty
    }

    def "a link and an input box an app writes into its text show as text, as the guide says"() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: "<a href='https://example.invalid/authorize'>Click to connect</a> <input type='text' name='code'>"]
        when:
        def opened = open()
        then:
        opened.messages.any { it.contains('Click to connect') }
        opened.unsupported.empty
        script.toolGetToolGuide('set_rule_reference').content.contains('shows only as text in messages')
    }

    def "a submit without the hub's page rules posts the values and says they went unchecked"() {
        given:
        script.metaClass._uiPageRules = { -> [:] }
        assert open().success
        calls.clear()
        when:
        def result = submit([selection: ['not offered']])
        then:
        result.success
        result.pageChecksNote.contains('could not be read')
        calls.last().body['settings[selection]'] == '["not offered"]'
    }

    def "a shortened reply keeps the new app's id and the unchecked note"() {
        given:
        Map page = [success: true, appId: 42, completed: [[kind: 'submit', page: 'edit']], page: [name: 'edit'], createdAppId: 51, pageChecksNote: 'N', fields: [],
            messages: (0..<300).collect { 'M' * 400 }, unsupported: [], controls: (0..<300).collect { [controlId: "b${it}||".toString(), title: 'T' * 400] }]
        when:
        def reply = script._nfFitRetained(page, 'appId', [])
        then:
        reply.compact == true && reply.createdAppId == 51 && reply.pageChecksNote == 'N'
    }

    def 'a confirmation that prints a stored password is shown, refused and accepted with the password masked'() {
        given:
        model.configPage.sections[0].input << [element: 'paragraph', title: script.buttonLinkWithConfirm('wipe', 'Wipe', 'Forget private-password?')]
        when:
        String shown = open().controls.find { it.controlId == 'wipe||' }.confirmation
        String kept = JsonOutput.toJson(cachedContexts())
        def silent = submit([:], 'wipe||')
        assert open().success
        def pressed = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'submit', expectPage: 'edit', activate: 'wipe||', confirmation: shown]]])
        then:
        shown == 'Forget ***redacted (password)***?'
        !kept.contains('private-password')
        !silent.success && silent.error.contains(shown) && !silent.error.contains('private-password')
        pressed.success
        calls.count { it.path == '/installedapp/btn' } == 1
    }

    def 'a child app made by a press is named in createdAppId, and the page stays open for the next step'() {
        given:
        model.childApps = [[id: 50, label: 'Old child']]
        assert open().childApps*.appId*.toString() == ['50']
        calls.clear()
        replies << [status: 200, data: '{"status":"success"}'] << { ->
            model.childApps << [id: 51, label: 'New child']
            [status: 200, data: JsonOutput.toJson(model)]
        }
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'submit', expectPage: 'edit', activate: 'apply||clicked'], [kind: 'submit', expectPage: 'edit', fields: [count: 3]]]])
        then:
        result.success
        result.completed == [[kind: 'submit', page: 'edit'], [kind: 'submit', page: 'edit']]
        result.createdAppId == 51
        result.childApps*.appId*.toString() == ['50', '51']
        calls.last().body['settings[count]'] == '3'
    }

    def 'a write outside the form workflow clears every caller\'s kept page and too-large record for the app'() {
        given:
        addButtons(260)
        assert open().notRetained
        script.callerClient = [id: 'second']
        model.configPage.sections[0].input.removeAll { it.name ==~ /b\d+/ }
        assert open().success
        when:
        script._nfForgetApp(42L, true)
        def second = submit([count: 1])
        script.callerClient = null
        def first = submit([:], 'b5||')
        then:
        second.error == 'Open the native form first; its context has expired or is unavailable'
        first.error == 'Open the native form first; its context has expired or is unavailable'
        [first, second].every { it.reopenRequired == true && it.partial == false && it.completed == [] }
        cachedContexts().isEmpty()
    }

    def 'a submit drops every other caller\'s kept page of the app, a refused submit drops none, and the submitting caller keeps the page it gets back'() {
        given:
        assert open().success
        script.callerClient = [id: 'second']
        assert open().success
        when:
        def refused = submit([noSuchField: 1])
        script.callerClient = null
        def first = submit([count: 1])
        script.callerClient = [id: 'second']
        def second = submit([count: 2])
        script.callerClient = null
        def firstAgain = submit([count: 3])
        then:
        refused.error == 'Field is not present on the current native page: noSuchField'
        first.success && firstAgain.success
        second.success == false && second.error == 'Open the native form first; its context has expired or is unavailable'
        second.reopenRequired == true && second.partial == false && second.completed == []
        calls.findAll { it.path == '/installedapp/update/json' }*.body*.get('settings[count]') == ['1', '3']
    }

    def 'a full shared cache leaves a page unkept instead of failing a step the hub already took, and a later submit says why'() {
        given: 'eight other callers each keep a page of another app, which a submit to this app leaves alone'
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path, query: query]
            JsonOutput.toJson(path.contains('/43') ? model + [app: [id: 43, version: 4]] : model)
        }
        (1..8).each { n ->
            script.callerClient = [id: "other${n}".toString()]
            assert script.toolCallAppForm([appId: 43, steps: [[kind: 'open']], confirm: true]).success
        }
        assert cachedContexts().size() == 8
        script.callerClient = [id: 'ninth']
        when: 'a ninth caller opens and submits in one call'
        def result = script.toolCallAppForm([appId: 42, steps: [[kind: 'open'], [kind: 'submit', expectPage: 'edit', fields: [count: 1]]], confirm: true])
        def later = submit([count: 2])
        script.callerClient = null
        then:
        result.success && result.completed == [[kind: 'open', page: 'edit', retained: false], [kind: 'submit', page: 'edit', retained: false]]
        result.notRetained.full == true && result.notRetained.reason.startsWith('the shared form cache is full: it holds eight other caller workflows')
        result.notRetained.cachedCallers == 8 && !result.containsKey('compact')
        result.oversizedNote.startsWith('The shared form cache is full, so this page is not kept between calls and ran within this call only.')
        calls.findAll { it.path == '/installedapp/update/json' }*.body*.get('settings[count]') == ['1']
        !later.success && later.reopenRequired == true && later.partial == false
        later.error.startsWith('The last page returned for this app (edit) was not kept between calls because the shared form cache was full')
    }

    def 'a failed form submit reports its defaults only when the hub took the post: #label'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'G'
        model.configPage.sections[0].input << [element: 'input', name: 'luxOff', type: 'number', defaultValue: 100]
        assert open().success
        replies.addAll(answers)
        statusReads.addAll([[id: 42, version: 4, label: 'Old']] * stale + (stale == 1 ? [[id: 42, version: 5, label: 'G']] : []))
        when:
        def result = submit(['mode[mode]': ['1']])
        then:
        !result.success
        // A failed label repair still returns the saved page, with the unchecked name as its error.
        result.partial == (stale == 3 ? null : true)
        stale != 3 || (result.fieldsNotLanded == ['label'] && result.error.startsWith("The app's name could not be checked after its mode write"))
        result.defaultsPosted == posted
        calls.count { it.body?.label == 'G' && !it.body?.containsKey('mode[mode]') } == reposts
        and: 'the hub took the write whose answer reports an app error, so the name was checked and put back'
        result.labelRestored == (stale == 1 ? true : null)
        stale != 1 || (result.error.contains('Rule is busy') && result.note.contains('the label was posted again on its own'))
        where:
        label                                  | posted     | stale | reposts | answers
        'its answer reports an app error'      | ['luxOff'] | 1     | 1       | [[status: 200, data: JsonOutput.toJson([status: 'success', errorMessage: 'Rule is busy'])]]
        'the label repair after it fails'      | ['luxOff'] | 3     | 1       | [[status: 200, data: JsonOutput.toJson([app: [id: 42, version: 4, label: 'G'], configPage: [name: 'edit', sections: []]])], [status: 500, data: '']]
        'the hub rejects the request'          | null       | 0     | 0       | [[status: 200, data: JsonOutput.toJson([status: 'failure'])]]
        'the answer is unreadable'             | null       | 0     | 0       | [[status: 200, data: '<html>login</html>']]
        'the post fails'                       | null       | 0     | 0       | [[status: 500, data: '']]
    }

    def 'a Done submitted with a mode write is still sent when the label cannot be read back'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'G'
        assert open().success
        def served = script.metaClass.getMetaMethod('hubInternalGet', [String, Map, int, boolean] as Class[])
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            if (path == '/installedapp/statusJson/42') throw new IllegalStateException('Hub timed out')
            served.invoke(delegate, path, query, timeout, retry)
        }
        when:
        def result = submit(['mode[mode]': ['1'], label: 'New'], '_action_update|Done|')
        then:
        calls.count { it.path == '/installedapp/update/json' && it.body?.containsKey('mode[mode]') } == 1
        calls.findAll { it.path == '/installedapp/update/json' }.last().body._action_update == 'Done'
        !result.success && result.fieldsNotLanded == ['label']
        result.error.contains("could not be checked after its mode write (Hub timed out)")
    }

    def 'a label repair the hub saved with a page error is read back like any other'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'G'
        assert open().success
        replies.addAll([[status: 200, data: JsonOutput.toJson([app: [id: 42, version: 4, label: 'G'], configPage: [name: 'edit', sections: []]])],
            [status: 200, data: JsonOutput.toJson([status: 'success', errorMessage: 'page boom'])]])
        statusReads.addAll([[id: 42, version: 4, label: 'Old'], [id: 42, version: 5, label: 'G']])
        when:
        def result = submit(['mode[mode]': ['1']])
        then:
        result.success && result.labelRestored == true
    }

    def 'a Done submitted with a mode write follows fields the hub saved with a page error, and no others: #label'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'G'
        assert open().success
        replies.addAll(answers)
        statusReads.addAll((1..3).collect { [id: 42, version: 5, label: 'New'] })
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << message }
        when:
        def result = submit(['mode[mode]': ['1'], label: 'New'], '_action_update|Done|')
        List posts = calls.findAll { it.path == '/installedapp/update/json' }
        then:
        posts*.body*._action_update == sent
        result.success == (sent.size() == 2)
        result.closed == (sent.size() == 2 ? true : null)
        and: 'the page error is in the reply and the log, masked'
        (result.note?.contains("the app's page then failed: Native form reported an error: page boom at http://u:***redacted (password)***@h.example/") ?: false) == (sent.size() == 2)
        records.any { it.contains('the page failed after its fields were saved') && it.contains('page boom') } == (sent.size() == 2)
        !(JsonOutput.toJson(result) + records).contains('PW77')
        where:
        label                             | sent           | answers
        'saved, then the page threw'      | [null, 'Done'] | [[status: 200, data: JsonOutput.toJson([status: 'success', errorMessage: 'page boom at http://u:PW77@h.example/'])], [status: 200, data: JsonOutput.toJson([location: '/installedapp/list'])]]
        'the hub rejects the request'     | [null]         | [[status: 200, data: JsonOutput.toJson([status: 'failure'])]]
        'the post fails'                  | [null]         | [[status: 500, data: '']]
    }

    // The read after a label repair can fail with an error that quotes a stored password, as a failed step's can.
    def 'a failed read after a label repair that quotes a stored password is masked in the result and the log'() {
        given:
        model.defaultFields = true
        model.modeMap = ['1': 'Day']
        model.app.label = 'G'
        assert open().success
        boolean failed = false
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path, query: query]
            if (path == '/installedapp/statusJson/42' && calls.any { it.body?.label == 'G' && !it.body.containsKey('mode[mode]') } && !failed) {
                failed = true
                throw new IllegalStateException('For input string: "R18SECRETPW"')
            }
            JsonOutput.toJson(path == '/installedapp/statusJson/42' ? [installedApp: [id: 42, version: 4, label: 'Old'],
                appSettings: [[name: 'brokerPw', type: 'password', value: 'R18SECRETPW']], appState: [], eventSubscriptions: [], scheduledJobs: []] :
                path == '/device/listJson' ? devices : model)
        }
        replies.addAll([[status: 200, data: JsonOutput.toJson([app: [id: 42, version: 4, label: 'G'], configPage: [name: 'edit', sections: []]])],
            [status: 200, data: JsonOutput.toJson([app: [id: 42, version: 4, label: 'G'], configPage: [name: 'edit', sections: []]])]])
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message, extra: extra] }
        when:
        def result = submit(['mode[mode]': ['1']])
        then:
        !result.success && result.fieldsNotLanded == ['label']
        result.error.contains('For input string: "***redacted (password)***"')
        !result.toString().contains('R18SECRETPW') && !records.toString().contains('R18SECRETPW')
        records.any { it.level == 'error' && it.message.contains('***redacted (password)***') }
    }

    def 'a kept page is stored compactly and restored as the page it was read from'() {
        given:
        model.defaultFields = true
        model.configPage.sections[0].input.addAll([
            [element: 'input', name: 'flag', type: 'bool', defaultValue: false],
            [element: 'input', name: 'level', type: 'number', min: 0, step: 0, range: '0..5'],
            [element: 'input', name: 'dl', type: 'download-text', filename: 'f.txt', filecontent: 'x'],
            [element: 'input', name: 'locked', type: 'button', title: 'Locked', disabled: true],
            [element: 'input', name: 'room|a b', type: 'button', title: 'Odd name', state: 'st|1']])
        Map context = script._nfContext(42L, model)
        when:
        script._nfCache('k', context)
        Map cached = cachedContexts().k
        Map kept = script._nfKept(cached)
        then:
        cached.controls['apply||clicked'] == [submitOnChange: true]
        cached.controls.values().every { c -> !c.containsKey('name') && !c.containsValue(false) && !c.containsValue(null) }
        cached.fields.values().every { d -> !d.containsKey('name') && d.every { k, v -> v != null && (v != false || k in ['supported', 'defaultValue']) } || d.containsKey('value') }
        cached.fields.flag.defaultValue == false
        kept.fields.keySet() == context.fields.keySet()
        context.fields.every { name, field ->
            Map back = kept.fields[name]
            ['multiple', 'required', 'supported', 'device', 'disabled', 'present', 'appField'].every { (back[it] == true) == (field[it] == true) } &&
                ['name', 'type', 'capability', 'ignore', 'range', 'min', 'max', 'step', 'pattern', 'sidecars', 'navProblem'].every { back[it] == field[it] } &&
                back.containsKey('defaultValue') == field.containsKey('defaultValue') && back.defaultValue == field.defaultValue &&
                back.optionKeys == field.options?.collect { it.value }
        }
        kept.fields.dl.supported == false && kept.fields.enabled.supported == true
        kept.controls.keySet() == context.controls.keySet()
        context.controls.every { id, control ->
            Map back = kept.controls[id]
            ['name', 'kind', 'params', 'page'].every { back[it] == control[it] } && ['value', 'stateAttribute'].every { (back[it] ?: '') == (control[it] ?: '') } &&
                back.submitOnChange == (control.submitOnChange == true) && back.disabled == (control.disabled == true)
        }
    }

    def 'a page whose full descriptors would pass the byte bound is kept in compact form and submitted against in a later call'() {
        given: 'Room Lighting sized: 240 per-mode buttons'
        addButtons(240, 'capDevs_activation_toggle_')
        Map context = script._nfContext(42L, model)
        int full = JsonOutput.toJson(context.controls.collectEntries { id, c -> [(id): c.findAll { k, v -> k in ['name', 'value', 'kind', 'stateAttribute', 'submitOnChange', 'params', 'disabled', 'page'] }] }).getBytes('UTF-8').length
        when:
        def opened = open()
        def pressed = submit([:], 'capDevs_activation_toggle_17||')
        then:
        full > 24576
        opened.success && !opened.notRetained && opened.completed == [[kind: 'open', page: 'edit']]
        cachedContexts().values().first().bytes <= 24576
        pressed.success
        calls.find { it.path == '/installedapp/btn' }.body == [id: '42', name: 'capDevs_activation_toggle_17', 'settings[capDevs_activation_toggle_17]': 'clicked', 'capDevs_activation_toggle_17.type': 'button']
    }

    def 'a field the kept page does not have is refused without asking for a reopen, and the page is still submitted against after'() {
        given:
        assert open().success
        when:
        def refused = submit([noSuchField: 1])
        def wrongPage = submit([count: 1], null, 'other')
        def submitted = submit([count: 1])
        then:
        refused.success == false && refused.error == 'Field is not present on the current native page: noSuchField'
        refused.reopenRequired == false && refused.partial == false
        wrongPage.error == 'expectPage does not match the last returned native page'
        wrongPage.reopenRequired == false && wrongPage.partial == false
        submitted.success
    }

    def 'a kept page is still submitted against after another caller\'s own drop, or every caller\'s drop for another app'() {
        given:
        assert open().success
        script.callerClient = [id: 'second']
        script._nfForgetApp(42L, false)
        script._nfForgetApp(43L, true)
        script.callerClient = null
        when:
        def submitted = submit([count: 1])
        then:
        submitted.success
        calls*.path.contains('/installedapp/update/json')
    }

    def 'a reply with no page that measured too large and then fails while being fitted gets the last-resort reply, and the status keys and step kinds when that fails too'() {
        given:
        int measured = 0
        List records = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> records << [level: level, message: message] }
        Map failure = [success: false, appId: 42, partial: true, completed: [[kind: 'open', page: 'edit']], reopenRequired: true, remainingSteps: 1, error: 'boom',
            backup: [backupKey: 'rm-rule_42_x', detail: 'B'], defaultsNotPosted: [[name: 'x', reason: 'r']]]
        script.metaClass._toolResultEnvelopeBytes = { Map r -> if (measured++ == 0) return 10000000; throw new IllegalStateException('unmeasurable') }
        when:
        def lastResort = script._nfFitPageless(failure, 'appId')
        measured = 0
        script.metaClass._cutTextMiddle = { Object t, a, b, c, String m -> throw new IllegalStateException('broken') }
        def bare = script._nfFitPageless(failure, 'appId')
        then:
        lastResort.responseLimitNote.startsWith('This reply could not be fitted to the response limit, so it keeps only')
        lastResort.completed == [[kind: 'open']] && lastResort.remainingSteps == 1 && lastResort.error == 'boom'
        bare.findAll { it.key != 'responseLimitNote' } == [success: false, appId: 42, partial: true, reopenRequired: true, remainingSteps: 1, completed: [[kind: 'open']], backup: [backupKey: 'rm-rule_42_x'], error: 'boom']
        bare.responseLimitNote.contains('keeps only the status keys') && bare.responseLimitNote.endsWith('Inspect the app before acting again.')
        lastResort.responseLimitNote.endsWith('Inspect the app before acting again.')
        records.findAll { it.level == 'warn' }*.message == ['Fitting a form reply to the response limit failed: java.lang.IllegalStateException',
            'Fitting a form reply to the response limit failed: java.lang.IllegalStateException; the last-resort reply failed too: java.lang.IllegalStateException']
    }

    def 'a call that fails after a page too large to keep clears its record, so the next submit gets the ordinary refusal'() {
        given:
        addButtons(260)
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', errorMessage: 'Rule is busy'])]
        when:
        def failed = script.toolCallAppForm([appId: 42, confirm: true, steps: [
            [kind: 'open'], [kind: 'submit', expectPage: 'edit', fields: [count: 1]]]])
        def later = submit([:], 'b5||')
        then:
        !failed.success
        failed.error.contains('Rule is busy')
        failed.completed == [[kind: 'open', page: 'edit', retained: false]]
        later.error == 'Open the native form first; its context has expired or is unavailable'
    }

    def 'a page past the byte bound runs within the call and is not kept'() {
        given:
        addButtons(150, 'a_long_button_name_that_makes_each_kept_descriptor_large_enough_to_pass_the_per_page_bound_' * 2)
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open']]])
        then:
        result.success
        result.completed == [[kind: 'open', page: 'edit', retained: false]]
        result.notRetained.reason == 'execution descriptors over 24 KiB'
        result.notRetained.controls < 256
        result.notRetained.bytes > 24576
        result.compact == true
        cachedContexts().isEmpty()
    }

    def 'a later submit against a page too large to keep is refused before anything is sent, and says why'() {
        given:
        addButtons(260)
        assert open().notRetained
        int before = calls.size()
        when:
        def result = submit([:], 'b5||')
        then:
        !result.success
        result.partial == false && result.reopenRequired == true
        result.error.contains('too large to keep between calls')
        result.error.contains('in one call')
        result.error.contains('16 steps')
        calls.size() == before
    }

    def 'a kept page that grows past the bounds on a later submit is no longer kept, and the next submit is refused before anything is sent'() {
        given:
        assert !open().containsKey('notRetained') && cachedContexts().size() == 1
        addButtons(260)
        when:
        def grown = submit([count: 1])
        int before = calls.size()
        def next = submit([:], 'b5||')
        then:
        grown.success
        grown.completed == [[kind: 'submit', page: 'edit', retained: false]]
        grown.compact == true && grown.notRetained.controls > 256 && !grown.containsKey('closed')
        grown.oversizedNote.contains('in one call')
        cachedContexts().isEmpty()
        !next.success
        next.partial == false && next.reopenRequired == true
        next.error.contains('too large to keep between calls')
        calls.size() == before
    }

    def 'opening a page within the bounds after one too large to keep returns the ordinary reply and keeps it'() {
        given:
        addButtons(260)
        assert open().notRetained
        model.configPage.sections[0].input.removeAll { it.name ==~ /b\d+/ }
        when:
        def reopened = open()
        def later = submit([count: 1])
        then:
        !reopened.containsKey('notRetained')
        !reopened.containsKey('compact')
        reopened.completed == [[kind: 'open', page: 'edit']]
        reopened.buttons.Apply == ['apply||clicked']
        later.success
    }

    def 'once the context of a kept page expires, a submit gets the ordinary refusal, not the too-large one'() {
        given:
        addButtons(260)
        assert open().notRetained
        model.configPage.sections[0].input.removeAll { it.name ==~ /b\d+/ }
        assert open().success
        cachedContexts().values().each { it.expires = 0L }
        when:
        def result = submit([count: 1])
        then:
        !result.success
        result.error == 'Open the native form first; its context has expired or is unavailable'
        result.reopenRequired == true && result.partial == false
    }

    def 'a page too large to keep followed in the same call by one within the bounds returns that page whole and keeps it'() {
        given:
        String small = JsonOutput.toJson(model)
        addButtons(260)
        replies << [status: 200, data: small]
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open'], [kind: 'submit', expectPage: 'edit', fields: [count: 1]]]])
        int kept = cachedContexts().size()
        model.configPage.sections[0].input.removeAll { it.name ==~ /b\d+/ }
        def later = submit([count: 2])
        then:
        result.success
        result.completed == [[kind: 'open', page: 'edit', retained: false], [kind: 'submit', page: 'edit']]
        !result.containsKey('notRetained') && !result.containsKey('compact') && !result.containsKey('oversizedNote')
        result.buttons.Apply == ['apply||clicked']
        kept == 1
        later.success && later.completed == [[kind: 'submit', page: 'edit']]
    }

    def 'a page too large to keep followed in the same call by a close returns closed, and a later submit gets the ordinary refusal'() {
        given:
        addButtons(260)
        replies << [status: 200, data: JsonOutput.toJson([status: 'success', location: '/installedapp/list'])]
        when:
        def result = script.toolCallAppForm([appId: 42, confirm: true, steps: [[kind: 'open'], [kind: 'submit', expectPage: 'edit', activate: '_action_update|Done|']]])
        def later = submit([count: 1])
        then:
        result.success && result.closed == true
        result.completed == [[kind: 'open', page: 'edit', retained: false], [kind: 'submit', navigationEnded: true]]
        !result.containsKey('notRetained') && !result.containsKey('compact') && !result.containsKey('oversizedNote')
        later.error == 'Open the native form first; its context has expired or is unavailable'
    }

    def 'a too-large record that expires without a reopen gives the ordinary refusal'() {
        given:
        addButtons(260)
        assert open().notRetained
        def field = script.class.getDeclaredField('NATIVE_FORM_OVERSIZED')
        field.accessible = true
        (field.get(null) as Map).values().each { it.expires = 0L }
        when:
        def result = submit([:], 'b5||')
        then:
        !result.success
        result.error == 'Open the native form first; its context has expired or is unavailable'
        result.reopenRequired == true && result.partial == false
    }

    def 'a submit to another app after a page too large to keep gets the ordinary refusal'() {
        given:
        addButtons(260)
        assert open().notRetained
        when:
        def result = script.toolCallAppForm([appId: 43, confirm: true, steps: [[kind: 'submit', expectPage: 'edit', activate: 'b5||']]])
        then:
        !result.success
        result.error == 'Open the native form first; its context has expired or is unavailable'
        result.reopenRequired == true && result.partial == false
    }

    def 'a kept page whose reply is shortened keeps the controls named in controlsFor whole, through dispatch (useGateways=#useGateways)'() {
        given: 'a page within the bounds a kept page has, whose titles alone pass the response limit'
        settingsMap.useGateways = useGateways
        String title = 'B5 ' + 'q' * 800 + ' Will Be Activated'
        (0..<200).each { i ->
            model.configPage.sections[0].input << [element: 'input', name: "b${i}".toString(), type: 'button', title: "B${i} ".toString() + 'q' * 800 + ' Will Be Activated', submitOnChange: true]
        }
        Map payload = [operation: 'form', appId: 42, confirm: true, args: [steps: [[kind: 'open']], controlsFor: ['b5||']]]
        when:
        def response = useGateways ? mcpDriver.callTool('hub_manage_native_rules_and_apps', [tool: 'hub_set_native_app', args: payload]) : mcpDriver.callTool('hub_set_native_app', payload)
        def inner = mcpDriver.parseInner(response)
        then:
        response.result.isError != true
        inner.success && inner.completed == [[kind: 'open', page: 'edit']]
        !inner.containsKey('notRetained') && cachedContexts().size() == 1
        inner.responseLimitNote.startsWith('This page is kept for the next call.')
        allControls(inner).find { it.controlId == 'b5||' }.title == title
        allControls(inner).find { it.controlId == 'b6||' }.title.length() == 63
        where:
        useGateways << [true, false]
    }

    def 'a submit against a page too large to keep is refused through dispatch, before anything is sent (useGateways=#useGateways)'() {
        given:
        settingsMap.useGateways = useGateways
        addButtons(260)
        Closure call = { Map formArgs ->
            Map payload = [operation: 'form', appId: 42, confirm: true, args: formArgs]
            useGateways ? mcpDriver.callTool('hub_manage_native_rules_and_apps', [tool: 'hub_set_native_app', args: payload]) : mcpDriver.callTool('hub_set_native_app', payload)
        }
        when:
        def opened = mcpDriver.parseInner(call([steps: [[kind: 'open']]]))
        int before = calls.size()
        def response = call([steps: [[kind: 'submit', expectPage: 'edit', activate: 'b5||']]])
        def inner = mcpDriver.parseInner(response)
        then:
        opened.success && opened.notRetained && opened.compact == true
        response.result.isError == true
        inner.success == false && inner.partial == false && inner.reopenRequired == true && inner.completed == []
        inner.error.contains('too large to keep between calls')
        calls.size() == before
        where:
        useGateways << [true, false]
    }

    def 'an open that fails before its page is read still asks for a reopen, since it discarded the kept page'() {
        given:
        assert open().success
        settingsMap.backupBeforeRuleEdits = true
        script.metaClass._rmBackupBeforeEdit = { Integer appId, String reason, String page -> throw new IllegalStateException('backup failed') }
        when:
        def failed = open()
        def later = submit([count: 1])
        then:
        failed.success == false && failed.error == 'backup failed'
        failed.partial == false && failed.reopenRequired == true && failed.completed == []
        later.error == 'Open the native form first; its context has expired or is unavailable'
    }

    @Unroll
    def 'a missing or disabled app #appDescriptor is refused before rendering'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> appDescriptor }
        when:
        open()
        then:
        thrown(IllegalArgumentException)
        // Only the hub's own message for a missing app is read.
        calls*.path.every { it == '/installedapp/statusJson/42' }
        where:
        appDescriptor << [null, [id: 99, appType: [namespace: 'hubitat']], [id: 42, appType: [namespace: 'hubitat'], disabled: true]]
    }

    def 'a user or community app is opened like a built-in one, and hub_set_native_app names itself in the failure log'() {
        given:
        script.metaClass.getAppByAppId = { Long id -> [id: id, appType: [namespace: 'someDeveloper', name: 'Community App'], disabled: false] }
        List logged = []
        script.metaClass.mcpLog = { String level, String component, String message, String ruleId = null, Map extra = null -> if (level == 'error') logged << message }
        when:
        def opened = open()
        def failed = script.toolSetNativeApp([operation: 'form', appId: 42, args: [steps: [[kind: 'submit', expectPage: 'nowhere']]], confirm: true])
        then:
        opened.success
        opened.page.name == 'edit'
        opened.backup.skipped
        !failed.success
        // The context for this app is still live, so a corrected submit needs no reopen.
        failed.reopenRequired == false
        failed.partial == false
        logged.any { it.contains('hub_set_native_app form failed for app 42') && it.contains('expectPage does not match') }
    }

    def 'a submit whose caller context belongs to another app asks for a reopen and sends nothing'() {
        given:
        assert open().success
        calls.clear()
        when:
        def result = script.toolCallAppForm([appId: 43, steps: [[kind: 'submit', expectPage: 'edit']], confirm: true])
        then:
        !result.success
        result.reopenRequired == true
        result.partial == false
        result.error.contains('Open the native form first')
        calls.empty
        cachedContexts().values()*.appId == [42L]
    }

    def 'a submit after the caller context expired asks for a reopen and sends nothing'() {
        given:
        assert open().success
        cachedContexts().values().first().expires = 0L
        calls.clear()
        when:
        def result = submit()
        then:
        !result.success
        result.reopenRequired == true
        result.partial == false
        result.error.contains('Open the native form first')
        calls.empty
        cachedContexts().isEmpty()
    }

    def 'native Remove is reported unsupported and is never a form control'() {
        given:
        model.removeButton = true
        when:
        def opened = open()
        calls.clear()
        def result = submit([:], '_action_remove|Remove|')
        then:
        opened.unsupported.contains([label: 'Remove', reason: 'Use hub_delete_native_app.'])
        !allControls(opened).any { it.name == '_action_remove' }
        !result.success
        !result.partial
        calls.empty
    }

    @Unroll
    def 'invalid public step #step fails before rendering'() {
        when:
        script.toolCallAppForm([appId: 42, confirm: true, steps: [step]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.startsWith(expected)
        calls.empty
        where:
        step                                                                                                   | expected
        [kind: 'open', page: '../settings']                                                                    | 'A registered native page name is required'
        [kind: 'open', url: '/anything']                                                                       | 'Unknown form step property: url. Valid for open: kind, page, from.'
        [kind: 'submit', fields: [:]]                                                                          | 'Submit requires expectPage and an optional fields object'
        [kind: 'submit', expect_page: 'edit', fields: [:]]                                                     | 'Unknown form step property: expect_page. Valid for submit: kind, expectPage, fields, activate, confirmation, removeMissingDevices.'
        [kind: 'invoke', method: 'updated']                                                                    | 'Unknown form step'
        [kind: 'submit', expectPage: 'edit', fields: [text: '***redacted (password)***']]                      | 'text contains a redaction marker'
        [kind: 'submit', expectPage: 'edit', fields: [text: 'http://x/api?apikey=***redacted (password)***&mode=on']] | 'text contains a redaction marker'
        [kind: 'submit', expectPage: 'edit', fields: [text: 'cb?accessToken=***redacted (access token)***']]   | 'text contains a redaction marker'
    }

    @Unroll
    def 'appId #appId is refused before rendering, through the id check every rule tool shares'() {
        when:
        script.toolCallAppForm([appId: appId, confirm: true, steps: [[kind: 'open']]])
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == 'A positive appId is required'
        calls.empty
        where:
        appId << [4294967338L, '4294967338', 42.5, 0]
    }

    @Unroll
    def 'an unknown argument is named before the id is checked (#label)'() {
        when:
        script.toolCallAppForm(args, tool)
        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == expected
        calls.empty
        where:
        label                       | tool                  | args                                                                      | expected
        'valid id'                  | 'hub_set_native_app'  | [appId: 42, confirm: true, steps: [[kind: 'open']], page: 'x']             | 'Unknown args property: page. Valid: appId, steps, optionsFor, controlsFor, confirm, bestPracticeKey.'
        'bad id too'                | 'hub_set_native_app'  | [appId: 0, confirm: true, steps: [[kind: 'open']], foo: 1, bar: 2]         | 'Unknown args property: foo, bar. Valid: appId, steps, optionsFor, controlsFor, confirm, bestPracticeKey.'
        'the other tool id key'     | 'hub_set_rule'        | [appId: 42, confirm: true, steps: [[kind: 'open']]]                        | 'Unknown args property: appId. Valid: ruleId, steps, optionsFor, controlsFor, confirm, bestPracticeKey.'
    }

    def 'sequential explicit opens reuse one caller workflow beyond eight apps'() {
        given:
        List outcomes = []
        when:
        (42L..65L).each { id ->
            model.app.id = id
            outcomes << script.toolCallAppForm([appId: id, steps: [[kind: 'open']], confirm: true])
        }
        calls.clear()
        def stale = script.toolCallAppForm([appId: 42, steps: [[kind: 'submit', expectPage: 'edit', fields: [count: 3]]], confirm: true])
        def current = script.toolCallAppForm([appId: 65, steps: [[kind: 'submit', expectPage: 'edit', fields: [count: 3]]], confirm: true])
        then:
        outcomes.every { it.success }
        cachedContexts().size() == 1
        cachedContexts().values().first().appId == 65L
        !stale.success
        stale.partial == false && stale.reopenRequired == true
        current.success
        calls*.path == ['/installedapp/update/json']
    }

    def 'caller contexts remain isolated when another caller opens another app'() {
        given:
        assert open().success
        script.callerClient = [id: 'a']
        model.app.id = 43
        assert script.toolCallAppForm([appId: 43, steps: [[kind: 'open']], confirm: true]).success
        calls.clear()
        when:
        script.callerClient = [id: 'b']
        def unbound = script.toolCallAppForm([appId: 43, steps: [[kind: 'submit', expectPage: 'edit']], confirm: true])
        script.callerClient = [id: 'a']
        def wrongApp = submit()
        def bound = script.toolCallAppForm([appId: 43, steps: [[kind: 'submit', expectPage: 'edit']], confirm: true])
        script.callerClient = null
        model.app.id = 42
        def original = submit()
        then:
        !unbound.success && unbound.reopenRequired == true && unbound.partial == false
        !wrongApp.success && wrongApp.reopenRequired == true && wrongApp.partial == false
        bound.success
        original.success
        cachedContexts().size() == 2
        calls*.path == ['/installedapp/update/json', '/installedapp/update/json']
    }

    def 'full caller capacity leaves a new caller\'s page unkept without evicting existing workflows'() {
        given:
        (1..8).each { id ->
            script.callerClient = [id: id.toString()]
            assert open().success
        }
        def before = new LinkedHashMap(cachedContexts())
        when:
        script.callerClient = [id: '9']
        def full = open()
        Set afterOpen = new LinkedHashSet(cachedContexts().keySet())
        script.callerClient = [id: '1']
        def retained = submit()
        then:
        full.success && full.completed == [[kind: 'open', page: 'edit', retained: false]]
        full.notRetained.full == true
        afterOpen == before.keySet()
        retained.success
    }

    def 'one caller cannot replace a workflow while its native render is active'() {
        given:
        List errors = []
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path]
            def nestedResult = script.toolCallAppForm([appId: 43, steps: [[kind: 'open']], confirm: true])
            if (nestedResult.success == false) errors << nestedResult.error
            JsonOutput.toJson(model)
        }
        when:
        def result = open()
        then:
        result.success
        errors.size() == 1
        errors[0].contains('active form operation')
        calls*.path == ['/installedapp/configure/json/42']
        busyContexts().isEmpty()
    }

    def 'per app contention releases the rejected caller lock and keeps the owner active'() {
        given:
        List errors = []
        boolean nested = false
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            calls << [path: path]
            if (!nested) {
                nested = true
                script.callerClient = [id: 'other']
                try {
                    def nestedResult = script.toolCallAppForm([appId: 42, steps: [[kind: 'open']], confirm: true])
                    if (nestedResult.success == false && !nestedResult.containsKey('partial') && !nestedResult.containsKey('reopenRequired')) errors << nestedResult.error
                } finally { script.callerClient = null }
            }
            JsonOutput.toJson(model)
        }
        when:
        def owner = open()
        script.callerClient = [id: 'other']
        model.app.id = 43
        def later = script.toolCallAppForm([appId: 43, steps: [[kind: 'open']], confirm: true])
        then:
        owner.success
        errors == ['This app already has an active form operation']
        later.success
        busyContexts().isEmpty()
        calls*.path == ['/installedapp/configure/json/42', '/installedapp/configure/json/43']
    }

    def 'failed explicit open discards only that callers stale workflow and releases locks'() {
        given:
        assert open().success
        script.metaClass.hubInternalGet = { String path, Map query = null, int timeout = 30, boolean retry = false ->
            throw new IOException('native render unavailable')
        }
        when:
        def failure = script.toolCallAppForm([appId: 43, steps: [[kind: 'open']], confirm: true])
        def stale = submit()
        then:
        !failure.success
        failure.partial
        !stale.success
        stale.partial == false && stale.reopenRequired == true
        cachedContexts().isEmpty()
        busyContexts().isEmpty()
    }

    def 'tool catalog exposes one bounded mutating form surface'() {
        when:
        def definitions = script._getAllToolDefinitions_partNativeDocuments()
        then:
        definitions*.name == ['hub_set_rule']
        script._ndOperationSchema('form').properties.steps.maxItems == 16
        script._naOperationSchema('form') == script._ndOperationSchema('form')
        script._ndOperationSchema('form').properties.keySet() == ['steps', 'optionsFor', 'controlsFor'] as Set
        script._ndOperationSchema('form').properties.controlsFor.maxItems == 32
        script._ndOperationSchema('form').properties.steps.items.properties.containsKey('expectPage')
        !definitions[0].inputSchema.required?.contains('confirm')
        script._ndGuide().contains('Even open renders execute app code')
    }
    def 'shared validation preserves optional form clearing and native wire encodings'() {
        given:
        assert open().success
        calls.clear()
        when:
        def result = submit([count: '', selection: [], devices: [], text: ''])
        then:
        result.success
        calls.find { it.path == '/installedapp/update/json' }.body.subMap([
            'settings[count]', 'settings[selection]', 'settings[devices]', 'settings[text]']) == [
            'settings[count]': '', 'settings[selection]': '[]', 'settings[devices]': '', 'settings[text]': '']
    }

}
