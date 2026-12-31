package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.FakeAppCopies
import support.ToolSpecBase

import static support.FakeAppCopies.COPY

class AppCopyDiscoverySpec extends ToolSpecBase {

    private FakeAppCopies hub

    def setup() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        hub = new FakeAppCopies(script, hubGet)
    }

    private Map argsFor(String operation, Map extra = [:]) {
        (operation == 'clone' ? [appId: 100] : [jsonContent: FakeAppCopies.exportOf(100, 'Source Rule')]) + [confirm: true] + extra
    }

    private Map start(String era, String operation, Map args) {
        String tool = "hub_${operation}_native_app".toString()
        if (era == 'modern') return script._mrtrAppClonerSlice(operation, [outerTool: tool, leafTool: tool], args)
        operation == 'clone' ? script.toolCloneNativeApp(args) : script.toolImportNativeApp(args)
    }

    // Runs a call to its last result: the modern era takes one slice after another.
    private Map finish(String era, String operation, Map args) {
        Map result = start(era, operation, args)
        String tool = "hub_${operation}_native_app".toString()
        for (int slice = 0; slice < 5 && result.containsKey('__mrtrContinue'); slice++) {
            result = script._mrtrAppClonerSlice(operation, [outerTool: tool, leafTool: tool, checkpoint: result.__mrtrContinue.checkpoint], args)
        }
        result
    }

    @Unroll
    def "#era #operation creates nothing when the app list is #failure"() {
        given:
        hub.tree = {
            if (answer == null) throw new IOException('app list unavailable')
            answer
        }

        when:
        Map result = start(era, operation, argsFor(operation, [stageDisabled: true]))

        then:
        result.success == false
        !result.containsKey('newAppId')
        !result.containsKey('partial')
        !result.containsKey('__mrtrContinue')
        result.error.contains('installed apps could not be read')
        result.note.contains('No copy was created')
        hub.handles.isEmpty()
        hub.disabled.isEmpty()

        where:
        [era, operation, [failure, answer]] << [['legacy', 'modern'], ['clone', 'import'],
            [['unavailable', null], ['not JSON', '<html>login</html>'], ['missing its apps', '{}'], ['not a list', '{"apps":{}}']]].combinations()
    }

    @Unroll
    def "#operation picks the new app when the hub created #scenario"() {
        given:
        hub.creates = created
        if (lost) hub.afterImport = { throw new IOException('Read timed out') }

        when:
        Map result = start('legacy', operation, argsFor(operation, newName ? [newName: newName] : [:]))

        then: 'the answer of the import names the copy; without one the app list does'
        result.newAppId == expected
        result.success == !lost
        hub.treeReads == (lost ? 2 : 1)
        result.newParentAppId == parent
        (result.partial == true) == (lost || newName != null)
        expected != null || result.error.contains('could not be identified')
        expected != null || result.note.contains("Apps created since it started: ${created.keySet().join(', ')}. Check hub_list_apps")
        expected == null || !newName || result.note.contains("The hub named it 'Source Rule', not 'Copy'")
        hub.imports.size() == 1

        where:
        [operation, [scenario, created, newName, expected, parent, lost]] << [['clone', 'import'], [
            ['one copy', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], null, 4250, null, false],
            ['one copy that kept its old name', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], 'Copy', 4250, null, false],
            ['a new parent for it', [4250: [name: 'Rule Machine', type: 'Rule Machine', parentId: null], 4251: [name: 'Source Rule', type: 'Rule-5.1', parentId: 4250]], null, 4251, 4250, false],
            ['a new parent for it, and its answer was lost', [4250: [name: 'Rule Machine', type: 'Rule Machine', parentId: null], 4251: [name: 'Source Rule', type: 'Rule-5.1', parentId: 4250]], null, 4251, 4250, true],
            ['one copy with a child of its own type', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21], 4251: [name: 'Child', type: 'Rule-5.1', parentId: 4250]], null, 4250, null, false],
            ['another type meanwhile', [4250: [name: 'Other', type: 'Basic Rule-1.0', parentId: 21], 4251: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], null, 4251, null, true],
            ['two of its type', [4250: [name: 'A', type: 'Rule-5.1', parentId: 21], 4251: [name: 'B', type: 'Rule-5.1', parentId: 21]], null, null, null, true]]].combinations()
    }

    @Unroll
    def "#era #operation says nothing was created when the hub adds no app"() {
        given:
        hub.creates = [:]
        hubGet.register('/logs/past/json?type=app&id=100') { params -> '[]' }

        when:
        Map result = finish(era, operation, argsFor(operation, [stageDisabled: true]))

        then: 'a restore reads a missing partial as: nothing was created'
        result.success == false
        !result.containsKey('outcomeUnknown')
        result.error.contains('created no app')
        result.error.endsWith("(type 'Rule-5.1') and logged no reason")
        result.note.startsWith('Nothing was created')
        !result.containsKey('partial')
        !result.containsKey('stagedDisabled')

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    @Unroll
    def "a #operation whose import call fails reports the copy (#scenario)"() {
        given:
        if (created) hub.afterImport = { throw new IOException('Read timed out') }
        else hub.onImport = { throw new IOException('Read timed out') }

        when:
        Map result = start('legacy', operation, argsFor(operation))

        then:
        result.success == false
        result.error.contains('Read timed out')
        result.newAppId == (created ? COPY : null)
        (result.partial == true) == created
        result.note.contains(created ? 'delete it before trying again' : 'Nothing was created')

        where:
        [operation, [scenario, created]] << [['clone', 'import'], [['it exists', true], ['it was never created', false]]].combinations()
    }

    @Unroll
    def "#operation gives the reason the hub logged when it adds no app: #label"() {
        given: 'the import answers null, and the hub logs why under the app the call ran from'
        hub.creates = [:]
        hubGet.register('/logs/past/json?type=app&id=100') { params -> if (rows == null) throw new IOException('log unavailable'); JsonOutput.toJson(rows) }

        when:
        Map result = start('legacy', operation, argsFor(operation))

        then:
        !result.success && !result.containsKey('partial')
        result.error == "The hub created no app from this ${operation == 'import' ? 'file' : 'export'}${reason}".toString()

        where:
        [operation, [label, rows, reason]] << [['clone', 'import'], [
            ['logged', ['2001-01-01 00:00:00.000\tERROR\tapp|100|Source Rule|an older error', NOT_FOUND, '2999-01-01 00:00:00.000\tINFO\tapp|100|Source Rule|not an error'],
                ': java.lang.Exception: hubitat.exception.NotFoundException: App type not found for namespace: hubitat and name: No Such App on line 20474 (method importAppData)'],
            ['only an older error', ['2001-01-01 00:00:00.000\tERROR\tapp|100|Source Rule|an older error'], " (type 'Rule-5.1') and logged no reason"],
            ['unreadable log', null, ": the reason could not be read from the hub's log"]]].combinations()
    }

    private static final String NOT_FOUND = '2998-01-01 00:00:00.000\tERROR\tapp|100|Source Rule|java.lang.Exception: hubitat.exception.NotFoundException: ' +
        'App type not found for namespace: hubitat and name: No Such App on line 20474 (method importAppData)'

    @Unroll
    def "a clone is renamed whatever status the hub shows after the name kept in #setting (#status)"() {
        given:
        hub.apps[100] = [name: 'Movie' + status, type: 'Scene-1.2', parentId: 21, settings: [(setting): 'Movie', other: 'Movie']]

        when:
        Map result = start('legacy', 'clone', argsFor('clone', [newName: 'Film']))

        then:
        result.success && !result.containsKey('partial')
        hub.imported(100) == [(setting): 'Film', other: 'Movie']

        where:
        [setting, status] << [['name', 'origLabel'], ['', " <span class='text-hubitat-success'>(On)</span>", " <span style='color:red'>(Not Captured)</span> <span>(On)</span>"]].combinations()
    }

    def "a copied app that has no parent is the new app, not the child app under it"() {
        given:
        hub.apps[100].putAll([type: 'Weather Station', parentId: null, single: false])
        hub.apps[101] = [name: 'Other', type: 'Rule-5.1', parentId: 21]
        hub.creates = [4250: [name: 'Copy', type: 'Weather Station', parentId: null], 4251: [name: 'Child', type: 'Sensor', parentId: 4250]]

        when:
        Map result = start('legacy', 'clone', argsFor('clone', [newName: 'Copy', stageDisabled: true]))

        then:
        result.success && !result.partial
        result.newAppId == 4250
        !result.containsKey('newParentAppId')
        result.stagedDisabled as Set == [4250, 4251] as Set
    }

    @Unroll
    def "#operation of a missing app gives the hub's own answer"() {
        given:
        hubGet.register('/installedapp/statusJson/999') { params -> throw new support.HubHttpException(404, 'Not Found', '{"userMessage":"This app could not be found. Refresh the Apps list and try again."}') }

        when:
        operation == 'export' ? script.toolExportNativeApp([appId: 999]) : script.toolCloneNativeApp([appId: 999, confirm: true])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message == "App 999 not found: This app could not be found. Refresh the Apps list and try again. List the installed apps with hub_list_apps(scope='instances')."

        where:
        operation << ['clone', 'export']
    }

    @Unroll
    def "#era #operation says so when the app list cannot be read after an unanswered create"() {
        given:
        hub.afterImport = { throw new IOException('Read timed out') }
        hub.tree = { if (hub.treeReads > 1) throw new IOException('app list unavailable'); hub.treeJson() }

        when:
        Map result = finish(era, operation, argsFor(operation, [stageDisabled: true]))

        then: 'a restore reads partial as: a copy may exist'
        result.success == false
        result.partial == true
        result.newAppId == null
        result.outcomeUnknown == true
        result.stagedDisabled == []
        result.error.contains("app list could not be read to find the new app")
        result.error.contains('ENABLED and live')
        result.note.contains('may create a duplicate')
        hub.imports.size() == 1

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    @Unroll
    def "#era staging after a lost create answer keeps the cause (disable works: #works)"() {
        given:
        hub.afterImport = { throw new IOException('Read timed out') }
        script.metaClass.toolSetAppDisabled = { Map args -> works ? [success: true] : [success: false, error: 'still enabled'] }

        when:
        Map result = finish(era, 'clone', argsFor('clone', [stageDisabled: true]))

        then:
        result.success == false
        result.partial == true
        result.newAppId == COPY
        result.error.contains('Read timed out')
        result.error.contains('stageDisabled did NOT fully land') == !works
        result.note.contains('may still have been adding child apps')

        where:
        [era, works] << [['legacy', 'modern'], [true, false]].combinations()
    }

    @Unroll
    def "#operation runs from #scenario"() {
        given:
        hub.apps.putAll(others)
        hub.apps[100].disabled = sourceDisabled

        when:
        Map result = start('legacy', operation, argsFor(operation))

        then:
        result.success == true
        hub.handles.unique() == [handle]

        where: "a user app may define methods of its own by the hub's names"
        [operation, [scenario, others, sourceDisabled, handle]] << [['clone', 'import'], [
            ['the source rule', [:], false, 100],
            ['another app when the source is disabled', [101: [name: 'Other', type: 'Rule-5.1', parentId: 21]], true, 101],
            ['a built-in app before a user app', [50: [name: 'P', type: 'P', parentId: null, user: true], 51: [name: 'C', type: 'C', parentId: 50, user: true], 60: [name: 'N', type: 'N', parentId: null], 61: [name: 'N1', type: 'N1', parentId: 60]], true, 61],
            ['a user app when there is no other', [50: [name: 'P', type: 'P', parentId: null, user: true], 51: [name: 'C', type: 'C', parentId: 50, user: true]], true, 51]]].combinations()
    }

    def "a hub with no enabled child app gets one for the call, and it is removed (#scenario)"() {
        given:
        hub.apps[100].disabled = true
        hubGet.register('/installedapp/configure/json/21') { params -> JsonOutput.toJson([app: [id: 21], configPage: [sections: []], childApps: []]) }
        if (fails) hub.onImport = { throw new IOException('Read timed out') }

        when:
        Map result = start('legacy', 'import', argsFor('import'))

        then:
        result.success == !fails
        result.newAppId == (fails ? null : COPY)
        hub.handles == [900]
        hub.deleted == [900]

        where:
        scenario           | fails
        'import works'     | false
        'the import fails' | true
    }

    @Unroll
    def "a parent the hub would not install for the temporary app is removed, and the hub's reason is the error (removable: #removable)"() {
        given:
        hub.apps.clear()
        hub.tree = { JsonOutput.toJson([apps: [], systemAppTypes: [[id: 731, name: 'Rule Machine', namespace: 'hubitat']]]) }
        hub.adds = [id: 50, name: 'Rule Machine']
        ['', '/mainPage'].each { page -> hubGet.register("/installedapp/configure/json/50${page}".toString()) { params ->
            '{"app":{"id":50,"installed":false,"version":1},"configPage":{"name":"mainPage","sections":[]},"settings":{}}' } }
        hubGet.register('/installedapp/statusJson/50') { params -> '{"appSettings":[],"appState":[]}' }
        script.metaClass.hubInternalPostForm = { String path, Map body, Integer t = 420 -> [status: 200, data: '{"status":"success"}'] }
        hub.keepsHelper = !removable

        when:
        Map result = start('legacy', 'import', argsFor('import'))

        then:
        !result.success
        result.error.contains('the hub did not install Rule Machine, which its export and import calls need here: ')
        result.error.contains('still reads app.installed=false')
        result.error.contains('App 50 could not be removed: ') == !removable
        hub.deleted == [50]
        hub.imports.isEmpty()

        where:
        removable << [true, false]
    }

    @Unroll
    def "#operation names the temporary app the hub would not remove, and never takes it for the copy"() {
        given: 'two Rule Machine parents: either one will do for the temporary app'
        hub.apps[100].disabled = true
        hub.apps[22] = [name: 'Rule Machine', type: 'Rule Machine', parentId: null]
        hubGet.register('/installedapp/configure/json/21') { params -> JsonOutput.toJson([app: [id: 21], configPage: [sections: []], childApps: []]) }
        hub.keepsHelper = true

        when:
        Map result = operation == 'export' ? script.toolExportNativeApp([appId: 100]) : finish(era, operation, argsFor(operation, [stageDisabled: true]))

        then:
        result.success
        result.newAppId == (operation == 'export' ? null : COPY)
        hub.disabled == (operation == 'export' ? [] : [COPY])
        result.note.contains("Temporary app 900, made to run the hub's own call, could not be removed: delete it with hub_delete_native_app(appId=900, force=true).")
        result.note.count('Temporary app') == 1
        result.temporaryApps == [900]

        where:
        [era, operation] << [['legacy', 'export'], ['legacy', 'clone'], ['legacy', 'import'], ['modern', 'clone'], ['modern', 'import']]
    }

    @Unroll
    def "a backup without a parent is settings only, unless it is a room app that names its room (#type, #state)"() {
        given:
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> }

        expect:
        (script._rmWriteRuleSnapshotLocked(100, 'test', [schemaVersion: 1, ruleId: 100, appType: 'app', appTypeName: type, reason: 'test',
            timestamp: 1234567890000L, statusJson: [appState: state]]).settingsOnly == true) == settingsOnly

        where:
        type                      | state                        || settingsOnly
        'Room Occupancy Lighting' | [[name: 'roomId', value: 3]] || false
        'Room Occupancy Lighting' | []                           || true
        'Maker API'               | [[name: 'roomId', value: 3]] || true
    }

    @Unroll
    def "the export for a backup names the disabled child apps, and is not made for an app under a child app (#appId)"() {
        given:
        hub.apps.putAll([101: [name: 'Kid', type: 'Button Rule-5.1', parentId: 100, disabled: true], 102: [name: 'Kid 2', type: 'Button Rule-5.1', parentId: 100]])

        when:
        // The harness replaces this method on the metaClass; reflection reaches the script's own.
        Map nat = script.class.getMethod('_rmNativeExportForBackup', Integer).invoke(script, appId) as Map

        then:
        (nat.json != null) == works
        nat.disabledChildren == (works ? ['101'] : null)
        (nat.error == null) == works
        works || nat.error.contains("does not export it alone, because it belongs to a 'Rule-5.1' app")

        where:
        appId || works
        100   || true
        101   || false
    }

    @Unroll
    def "a backup's reply names the temporary app its export left, and its file does not (export works: #works)"() {
        given:
        hub.apps[100].disabled = true
        hub.keepsHelper = true
        if (!works) hub.export = { -> null }
        String stored = null
        script.metaClass.uploadHubFile = { String name, byte[] bytes -> stored = new String(bytes, 'UTF-8') }

        when:
        // The harness replaces this method on the metaClass; reflection reaches the script's own.
        Map nat = script.class.getMethod('_rmNativeExportForBackup', Integer).invoke(script, 100) as Map
        Map reply = script._rmWriteRuleSnapshotLocked(100, 'test', [schemaVersion: 1, ruleId: 100, appType: 'rule_machine', reason: 'test', timestamp: 1234567890000L, exportNote: nat.note])

        then:
        (nat.json != null) == works
        (nat.error == null) == works
        reply.note.contains('could not be removed: delete it with hub_delete_native_app(appId=900, force=true)')
        !stored.contains('exportNote')

        where:
        works << [true, false]
    }

    @Unroll
    def "#operation makes no temporary app under #scenario"() {
        given:
        hub.apps[100].disabled = true
        if (userApp) hub.apps.putAll([21: [name: 'Mine', type: 'Mine', parentId: null, user: true], 100: [name: 'Kid', type: 'Kid', parentId: 21, user: true, disabled: true]])
        else atomicStateMap.protectedAppsPolicy = [ids: ['21']]

        when:
        String said
        try { said = (operation == 'export' ? script.toolExportNativeApp([appId: 100]) : start('legacy', operation, argsFor(operation))).error }
        catch (IllegalArgumentException refused) { said = refused.message }

        then:
        said.contains(message)
        !hub.apps.containsKey(900) && hub.deleted.isEmpty()

        where:
        operation | scenario                      | userApp || message
        'export'  | 'a protected parent'          | false   || 'App 21 is protected'
        'clone'   | 'a protected parent'          | false   || 'App 21 is protected'
        'import'  | 'a protected parent'          | false   || 'App 21 is protected'
        'export'  | "a user app's parent"         | true    || 'no enabled child app to run its own export and import calls from: enable or create one first'
    }

    @Unroll
    def "#era #operation is refused when any app the copy may land under is protected (#parents)"() {
        given: 'which app of the type the hub takes is not known'
        hub.apps.putAll([20: [name: 'Rule Machine', type: 'Rule Machine', parentId: null], 22: [name: 'Rule Machine', type: 'Rule Machine', parentId: null]])
        atomicStateMap.protectedAppsPolicy = [ids: [parents]]

        when:
        finish(era, operation, argsFor(operation))

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains("App ${parents} is protected")
        hub.imports.isEmpty()

        where:
        [era, operation, parents] << [['legacy', 'modern'], ['clone', 'import'], ['20', '22']].combinations()
    }

    @Unroll
    def "a protected app of the parent's type name counts only in the same namespace (#exported)"() {
        given:
        script.metaClass.getAppByAppId = { id -> [id: id, appType: [namespace: 'hubitat', name: 'Rule Machine']] }
        atomicStateMap.protectedAppsPolicy = [ids: ['21']]

        when:
        String refused = null
        try { finish('legacy', 'import', [jsonContent: FakeAppCopies.exportOf(7, 'Source', [parentAppTypeNamespace: exported]), confirm: true]) }
        catch (IllegalArgumentException e) { refused = e.message }

        then:
        (refused?.contains('App 21 is protected') ?: false) == refuses
        hub.imports.isEmpty() == refuses

        where:
        exported  || refuses
        'hubitat' || true
        null      || true
        'mine'    || false
    }

    def "a protected parent is found when the file escapes the ® of its type name"() {
        given: 'the hub writes each backslash of an export as two'
        hub.apps[21] = [name: 'Hubitat\u00ae Dashboard', type: 'Hubitat\u00ae Dashboard', parentId: null]
        atomicStateMap.protectedAppsPolicy = [ids: ['21']]
        String file = FakeAppCopies.exportOf(7, 'Porch', [appTypeName: 'Dashboard', parentAppTypeName: 'Hubitat(R) Dashboard']).replace('(R)', '\\\\u00ae')

        when:
        finish('legacy', 'import', [jsonContent: file, confirm: true])

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains('App 21 is protected')
        hub.imports.isEmpty()
    }

    @Unroll
    def "an import is renamed by its label input, not by an unrelated input called name (#stored)"() {
        given:
        hub.apps[100].settings = [name: stored]

        when:
        start('legacy', 'import', [confirm: true, newName: 'New', jsonContent: hub.exportJson([100])])

        then:
        hub.imported(100).name == kept

        where:
        stored        || kept
        'Source Rule' || 'New'
        'Bob'         || 'Bob'
    }

    def "an import names the devices this hub knows by another name"() {
        given:
        hub.devices = ['8': [deviceName: 'Virtual Switch', deviceLabel: 'Lamp'], '9': [deviceName: 'Fan', deviceLabel: null]]
        hubGet.register('/device/fullJson/8') { params -> JsonOutput.toJson([device: [id: 8, name: 'Virtual Switch', label: 'Front Door']]) }
        hubGet.register('/device/fullJson/9') { params -> JsonOutput.toJson([device: [id: 9, name: 'Fan', label: null]]) }

        when:
        Map result = start('legacy', 'import', [confirm: true, jsonContent: hub.exportJson([100])])

        then:
        result.success
        result.devicesDiffer == [[id: '8', inFile: 'Lamp', here: 'Front Door']]
        result.note.contains('if the file came from another hub, they are other devices')
    }

    @Unroll
    def "#operation refuses #scenario and creates nothing"() {
        given:
        hub.apps.putAll([67: [name: 'BCs', type: 'Button Controllers', parentId: null], 70: [name: 'BC', type: 'Button Controller-5.1', parentId: 67], 71: [name: 'BR', type: 'Button Rule-5.1', parentId: 70]])

        when:
        operation == 'export' ? script.toolExportNativeApp([appId: appId]) : start('legacy', operation, argsFor(operation) + (operation == 'clone' ? [appId: appId] : [jsonContent: FakeAppCopies.exportOf(5, 'X', row)]))

        then:
        def refused = thrown(IllegalArgumentException)
        refused.message.contains(message)
        hub.imports.isEmpty()

        where:
        operation | scenario                              | appId || message
        'import'  | "a Button Rule's own file"            | null  || "belongs to a 'Button Controller-5.1' app: export that app and import its file instead"
        'clone'   | 'a Button Rule'                       | 71    || "belongs to a 'Button Controller-5.1' app: clone app 70 instead"
        'export'  | 'a Button Rule'                       | 71    || "belongs to a 'Button Controller-5.1' app: export app 70 instead"
        'clone'   | 'a parent app the hub holds once'     | 21    || "only one 'Rule Machine' app and has it already. Clone its child apps"
        'import'  | 'a parent app the hub already holds'  | null  || "only one 'Rule Machine' app and has it already. Export and import its child apps"
        row = scenario.startsWith('a Button') ? [appTypeName: 'Button Rule-5.1', parentAppInstalledAppId: '4', parentAppTypeName: 'Button Controller-5.1', parentAppTypeNamespace: 'hubitat'] :
            [appTypeName: 'Rule Machine', parentAppInstalledAppId: null, parentAppTypeName: null, singleInstance: true]
    }

    @Unroll
    def "#operation keeps the devices the hub has and refuses the ones it has not (#scenario)"() {
        given:
        hub.devices = ['8': [deviceLabel: 'Lamp'], '9': [deviceLabel: 'Fan']]
        [8, 9].each { id -> hubGet.register("/device/fullJson/${id}".toString()) { params -> gone.contains(id) ? '{}' : JsonOutput.toJson([device: [id: id]]) } }
        Map args = operation == 'clone' ? argsFor('clone') : [confirm: true, jsonContent: hub.exportJson([100])]

        when:
        String refusal = null
        try { start('legacy', operation, args) } catch (IllegalArgumentException refused) { refusal = refused.message }

        then: "without an id to keep, the hub makes a new virtual device"
        gone ? refusal.contains('does not have: 9 (Fan). Nothing was created') : refusal == null
        hub.imports*.deviceReplacements*.collectEntries { id, device -> [id, device.useThisDeviceId] } == (gone ? [] : [['8': 8, '9': 9]])

        where:
        [operation, [scenario, gone]] << [['clone', 'import'], [['all there', []], ['one deleted', [9]]]].combinations()
    }
}
