package server

import groovy.json.JsonOutput
import spock.lang.Unroll
import support.FakeAppCloner
import support.ToolSpecBase

import static support.FakeAppCloner.COPY

class AppClonerDiscoverySafetySpec extends ToolSpecBase {

    private FakeAppCloner cloner

    def setup() {
        settingsMap.enableWrite = true
        stateMap.lastBackupTimestamp = 1234567890000L
        cloner = new FakeAppCloner(script, hubGet)
    }

    private Map argsFor(String operation, Map extra = [:]) {
        (operation == 'clone' ? [appId: 100] : [jsonContent: FakeAppCloner.exportOf(100, 'Source Rule')]) + [confirm: true] + extra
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
        cloner.tree = {
            if (answer == null) throw new IOException('app list unavailable')
            answer
        }

        when:
        Map result = start(era, operation, argsFor(operation, [stageDisabled: true]))

        then:
        result.success == false
        !result.containsKey('newAppId')
        !result.containsKey('clonerAppId')
        !result.containsKey('__mrtrContinue')
        result.error.contains('installed apps could not be read')
        result.note.contains('No copy was created')
        cloner.opened.isEmpty()
        cloner.posts.isEmpty()
        cloner.disabled.isEmpty()

        where:
        [era, operation, [failure, answer]] << [['legacy', 'modern'], ['clone', 'import'],
            [['unavailable', null], ['not JSON', '<html>login</html>'], ['missing its apps', '{}'], ['not a list', '{"apps":{}}']]].combinations()
    }

    @Unroll
    def "#operation picks the new app when the hub created #scenario"() {
        given:
        cloner.creates = created

        when:
        Map result = start('legacy', operation, argsFor(operation, newName ? [newName: newName] : [:]))

        then:
        result.newAppId == expected
        result.success == (expected != null)
        result.newParentAppId == parent
        expected != null || result.error.contains('could not be identified')
        expected != null || result.note.contains('Check hub_list_apps')
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        [operation, [scenario, created, newName, expected, parent]] << [['clone', 'import'], [
            ['one copy', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], null, 4250, null],
            ['one copy that kept its old name', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], 'Copy', 4250, null],
            ['a new parent for it', [4250: [name: 'Rule Machine', type: 'Rule Machine', parentId: null], 4251: [name: 'Source Rule', type: 'Rule-5.1', parentId: 4250]], null, 4251, 4250],
            ['one copy with a child of its own type', [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21], 4251: [name: 'Child', type: 'Rule-5.1', parentId: 4250]], null, 4250, null],
            ['another type meanwhile', [4250: [name: 'Other', type: 'Basic Rule-1.0', parentId: 21], 4251: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]], null, 4251, null],
            ['two, one with the requested name', [4250: [name: 'Other', type: 'Rule-5.1', parentId: 21], 4251: [name: 'Copy', type: 'Rule-5.1', parentId: 21]], 'Copy', 4251, null],
            ['two with the requested name', [4250: [name: 'Copy', type: 'Rule-5.1', parentId: 21], 4251: [name: 'Copy', type: 'Rule-5.1', parentId: 21]], 'Copy', null, null],
            ['two and no name was asked for', [4250: [name: 'A', type: 'Rule-5.1', parentId: 21], 4251: [name: 'B', type: 'Rule-5.1', parentId: 21]], null, null, null],
            ['nothing', [:], null, null, null]]].combinations()
    }

    @Unroll
    def "#era #operation passes on what the hub's page says when nothing was created"() {
        given:
        cloner.creates = [:]
        cloner.answer = 'Error importing: App type not found for namespace: hubitat and name: Rule-9.9'

        when:
        Map result = finish(era, operation, argsFor(operation))

        then:
        result.success == false
        result.error.contains('could not be identified (the page says: Error importing: App type not found for namespace: hubitat and name: Rule-9.9)')

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    def "a clone the cloner's page fails on names an app that has no name yet"() {
        given: 'a Basic Rule before its first Done'
        script.metaClass.getAppByAppId = { id -> [id: id, label: named ? 'Source Rule' : null] }
        script.metaClass.hubInternalPostFormRaw = { String path, String body, Integer timeout = 420 -> [status: 200, data: '{"configPage":{"error":"null object"}}'] }

        when:
        Map result = start('legacy', 'clone', argsFor('clone'))

        then:
        result.success == false
        result.error.startsWith('The clone did not start: ')
        result.error.contains('App 100 has no name yet') == !named

        where:
        named << [true, false]
    }

    @Unroll
    def "a copy that keeps its name in a setting is renamed there (#operation, #outcome)"() {
        given: 'a Scene, whose label comes from its name setting'
        cloner.creates = [4250: [name: 'Source Rule', type: 'Rule-5.1', parentId: 21]]
        hubGet.register('/installedapp/configure/json/4250') { params -> JsonOutput.toJson([app: [id: 4250], configPage: [name: 'mainPage', sections: []], settings: stored]) }
        List updates = []
        script.metaClass.toolSetNativeApp = { Map args -> updates << args; answer }

        when:
        Map result = start('legacy', operation, argsFor(operation, [newName: 'Copy']))

        then:
        result.success == true
        updates == (updated ? [[operation: 'update', appId: 4250, args: ['fields': [name: 'Copy']], confirm: true]] : [])
        (result.partial == true) == result.note.contains("could not be changed to 'Copy': page busy")
        result.note.contains("(renamed to 'Copy')") == (outcome != 'refused')

        where:
        [operation, [outcome, stored, updated, answer]] << [['clone', 'import'], [
            ['renamed', [name: 'Source Rule'], true, [success: true]],
            ['refused', [name: 'Source Rule'], true, [success: false, error: 'page busy']],
            ['already named', [name: 'Copy'], false, null],
            ['no name setting', [origLabel: 'Copy'], false, null]]].combinations()
    }

    def "an undiscovered copy names the apps that appeared, so the caller can look before a retry"() {
        given:
        cloner.creates = [4250: [name: 'A', type: 'Rule-5.1', parentId: 21], 4251: [name: 'B', type: 'Rule-5.1', parentId: 21]]

        when:
        Map result = start('legacy', 'clone', argsFor('clone'))

        then:
        result.note.contains('4250, 4251')
        result.note.contains('duplicate')
    }

    @Unroll
    def "a create click whose answer is lost reports the copy (#scenario)"() {
        given:
        if (created) cloner.afterCommit = { throw new IOException('Read timed out') }
        else cloner.onCommit = { throw new IOException('Read timed out') }

        when:
        Map result = start('legacy', 'clone', argsFor('clone'))

        then:
        result.success == false
        result.error.contains('Read timed out')
        result.newAppId == (created ? COPY : null)
        (result.partial == true) == created
        result.note.contains(created ? 'delete it before trying again' : 'Check hub_list_apps')
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        scenario               | created
        'it exists'            | true
        'it was never created' | false
    }

    @Unroll
    def "#era #operation says so when the app list cannot be read after the create"() {
        given:
        cloner.tree = { if (cloner.treeReads > 1) throw new IOException('app list unavailable'); cloner.treeJson() }

        when:
        Map result = finish(era, operation, argsFor(operation, [stageDisabled: true]))

        then: 'a restore reads clonerAppId as: a copy may exist'
        result.success == false
        result.clonerAppId == FakeAppCloner.CLONER
        result.newAppId == null
        result.error.contains("app list could not be read to find the new app")
        result.error.contains('ENABLED and live')
        result.note.contains('may create a duplicate')
        cloner.clicks('importNow').size() == 1
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    @Unroll
    def "#era staging after a lost create answer keeps the cause (disable works: #works)"() {
        given:
        cloner.afterCommit = { throw new IOException('Read timed out') }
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
    def "a temporary cloner that cannot be removed is named in the #era #operation result"() {
        given:
        cloner.deleteFails = true
        cloner.export = FakeAppCloner.exportOf(100, 'Source Rule')
        cloner.hiddenButtons = hidden

        when:
        Map result = operation == 'export' ? script.toolExportNativeApp([appId: 100]) : finish(era, operation, argsFor(operation))

        then:
        result.success == hidden.isEmpty()
        result.note.contains("hub_delete_native_app(appId=${FakeAppCloner.CLONER}, force=true)")
        operation == 'export' || result.leftoverClonerId == FakeAppCloner.CLONER

        where:
        [era, operation, hidden] << [['legacy', 'modern'], ['clone', 'import', 'export'], [[], ['importNow', 'exportRuleButton']]].combinations()
    }

    @Unroll
    def "a #era #operation that never started names the temporary cloner it could not remove"() {
        given:
        cloner.deleteFails = true
        script.metaClass.hubInternalPostFormRaw = { String path, String encoded, Integer timeout = 420 -> throw new IOException('hub busy') }

        when:
        Map result = start(era, operation, argsFor(operation))

        then:
        result.success == false
        !result.containsKey('clonerAppId')
        result.leftoverClonerId == FakeAppCloner.CLONER
        result.note.startsWith('No copy was created')
        result.note.contains("hub_delete_native_app(appId=${FakeAppCloner.CLONER}, force=true)")

        where:
        [era, operation] << [['legacy', 'modern'], ['clone', 'import']].combinations()
    }

    def "a copy waits minutes for the hub, an ordinary button does not"() {
        given:
        def waits = [:]
        script.metaClass.hubInternalGet = { String path, Map query = null, Integer timeout = 30 -> waits[path] = timeout; hubGet.call(path, query) }

        when:
        start('legacy', 'clone', argsFor('clone'))

        then:
        waits["/installedapp/configure/json/${FakeAppCloner.CLONER}/main/importRule".toString()] == 420
        waits['/hub2/appsList'] == 30
    }

    @Unroll
    def "#era #operation refuses before creating when the cloner #scenario"() {
        given:
        cloner.offersImport = offersImport
        cloner.hiddenButtons = hidden

        when:
        Map result = finish(era, operation, argsFor(operation))

        then: 'no clonerAppId: a restore reads that as nothing created'
        result.success == false
        !result.containsKey('clonerAppId')
        result.error.contains(message)
        result.error.contains('Button Controller') == (hidden == ['cloneRuleButton'])
        result.note.startsWith('No copy was created')
        cloner.clicks('importNow').isEmpty()
        cloner.apps.keySet() == [21, 100] as Set
        cloner.deleted == [FakeAppCloner.CLONER]

        where:
        [era, [operation, scenario, offersImport, hidden, message]] << [['legacy', 'modern'], [
            ['clone', 'does not offer to clone', true, ['cloneRuleButton'], 'has no cloneRuleButton'],
            ['clone', 'offers no confirmation page', false, [], 'does not offer to clone app 100'],
            ['import', 'does not accept the file', false, [], 'does not accept this file'],
            ['import', 'never shows the create button', true, ['importNow'], 'has no importNow']]].combinations()
    }

    @Unroll
    def "a cloner that #scenario reports no token"() {
        given:
        def cleaned = []
        script.metaClass.hubInternalGetRaw = { String path, Map query = null, Integer timeout = 30 ->
            if (path.contains('forcedelete')) { cleaned << path; return [status: 302] }
            [status: 302, location: location]
        }
        hubGet.register('/apps/api/4242/app/100') { throw new IOException('HTTP 500') }

        when:
        Map result = start('legacy', 'clone', argsFor('clone'))

        then:
        result.success == false
        result.error.contains(message)
        !JsonOutput.toJson(result).contains('cloner-secret')
        cleaned == removed

        where:
        scenario              | location                                            || message        | removed
        'does not open'       | '/login?access_token=cloner-secret'                 || 'did not open' | []
        'fails as it opens'   | '/apps/api/4242/app/100?access_token=cloner-secret' || 'HTTP 500'     | ['/installedapp/forcedelete/4242/quiet']
    }
}
